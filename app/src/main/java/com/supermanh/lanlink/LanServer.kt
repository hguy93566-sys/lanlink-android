package com.supermanh.lanlink

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Giữ phiên chụp màn hình Android (MediaProjection) ở dịch vụ nền chuẩn Android 10-15
 * để truyền hình ảnh Máy tính bảng sang cửa sổ điều khiển trên PC.
 * Tối ưu vòng đệm 3 Bitmap tái sử dụng (Zero-GC) & ngủ 0% CPU khi PC không mở xem hình!
 */
object ScreenCaptureHolder {
    @Volatile
    var mediaProjection: MediaProjection? = null

    val activeViewers = AtomicInteger(0)
    private val latestFrame = AtomicReference<Bitmap?>(null)
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var strideRing = arrayOfNulls<Bitmap>(3)
    private var cropRing = arrayOfNulls<Bitmap>(3)
    private var ringIdx = 0
    private var capW = 0
    private var capH = 0
    private val capLock = Any()
    private val bgHandler = Handler(Looper.getMainLooper())

    fun hasProjection(): Boolean = mediaProjection != null

    fun attachProjection(ctx: Context, mp: MediaProjection) {
        synchronized(capLock) {
            stopCaptureLocked()
            mediaProjection = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    synchronized(capLock) {
                        stopCaptureLocked()
                        mediaProjection = null
                    }
                }
            }, bgHandler)
            setupVirtualDisplayLocked(ctx, mp)
        }
    }

    fun ensureDisplayMatches(ctx: Context) {
        val mp = mediaProjection ?: return
        val dm = ctx.resources.displayMetrics
        val (fullW, fullH) = LanControlService.instance?.screenSize()
            ?: Pair(dm.widthPixels.coerceAtLeast(720), dm.heightPixels.coerceAtLeast(1280))
        // Giữ độ phân giải truyền sang PC sắc nét (tối đa cạnh dài ~1600px để mượt 60fps & siêu nét)
        val maxSide = maxOf(fullW, fullH)
        val scale = if (maxSide > 1600) 1600f / maxSide else 1f
        val wantW = ((fullW * scale).toInt() and 0xFFFE).coerceAtLeast(320)
        val wantH = ((fullH * scale).toInt() and 0xFFFE).coerceAtLeast(320)
        if (wantW != capW || wantH != capH || virtualDisplay == null) {
            synchronized(capLock) {
                val curMp = mediaProjection ?: return
                setupVirtualDisplayLocked(ctx, curMp, wantW, wantH, dm.densityDpi.coerceAtLeast(160))
            }
        }
    }

    private fun setupVirtualDisplayLocked(
        ctx: Context,
        mp: MediaProjection,
        forceW: Int = 0,
        forceH: Int = 0,
        dpi: Int = ctx.resources.displayMetrics.densityDpi.coerceAtLeast(160)
    ) {
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        val dm = ctx.resources.displayMetrics
        val (fullW, fullH) = LanControlService.instance?.screenSize()
            ?: Pair(dm.widthPixels.coerceAtLeast(720), dm.heightPixels.coerceAtLeast(1280))
        val maxSide = maxOf(fullW, fullH)
        val sc = if (maxSide > 1600) 1600f / maxSide else 1f
        val w = if (forceW > 0) forceW else ((fullW * sc).toInt() and 0xFFFE).coerceAtLeast(320)
        val h = if (forceH > 0) forceH else ((fullH * sc).toInt() and 0xFFFE).coerceAtLeast(320)
        capW = w
        capH = h

        val ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        strideRing = arrayOfNulls(3)
        cropRing = arrayOfNulls(3)
        ringIdx = 0
        ir.setOnImageAvailableListener({ reader ->
            val img = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                // Nếu PC đang không mở cửa sổ xem màn hình -> đóng ngay 0.001ms, tốn 0% CPU & 0 MB RAM!
                if (activeViewers.get() <= 0) return@setOnImageAvailableListener
                val plane = img.planes[0]
                val buf = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * w
                val strideWidth = w + rowPadding / pixelStride
                val slot = ringIdx % 3
                ringIdx = (ringIdx + 1) % 3
                var sbmp = strideRing[slot]
                if (sbmp == null || sbmp.isRecycled || sbmp.width != strideWidth || sbmp.height != h) {
                    sbmp = Bitmap.createBitmap(strideWidth, h, Bitmap.Config.ARGB_8888)
                    strideRing[slot] = sbmp
                }
                buf.rewind()
                sbmp.copyPixelsFromBuffer(buf)
                val cleanBmp = if (strideWidth == w) {
                    sbmp
                } else {
                    var cbmp = cropRing[slot]
                    if (cbmp == null || cbmp.isRecycled || cbmp.width != w || cbmp.height != h) {
                        cbmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        cropRing[slot] = cbmp
                    }
                    Canvas(cbmp).drawBitmap(sbmp, 0f, 0f, null)
                    cbmp
                }
                latestFrame.set(cleanBmp)
            } catch (_: Exception) {
            } finally {
                try { img.close() } catch (_: Exception) {}
            }
        }, bgHandler)
        imageReader = ir
        virtualDisplay = mp.createVirtualDisplay(
            "LanLinkTabletMirror",
            w,
            h,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            ir.surface,
            null,
            bgHandler
        )
    }

    fun latestSnapshot(): Bitmap? = latestFrame.get()

    private fun stopCaptureLocked() {
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        latestFrame.set(null)
    }
}

class ScreenProjectionService : Service() {
    companion object {
        private const val CH_ID = "lanlink_screen_share"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CH_ID, "Truyền màn hình sang PC", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = NotificationCompat.Builder(this, CH_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("LAN Link · Đang truyền màn hình sang PC")
            .setContentText("Bạn có thể dùng chuột & phím PC thao tác trực tiếp trên máy này")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1088, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1088, notif)
        }

        val resCode = intent?.getIntExtra("res_code", 0) ?: 0
        @Suppress("DEPRECATION")
        val resData = intent?.getParcelableExtra<Intent>("res_data")
        if (resCode == Activity.RESULT_OK && resData != null) {
            try {
                val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val mp = mgr.getMediaProjection(resCode, resData)
                if (mp != null) {
                    ScreenCaptureHolder.attachProjection(applicationContext, mp)
                }
            } catch (_: Exception) {}
        }
        LanServer.ensureStarted(applicationContext)
        return START_STICKY
    }
}

class ScreenGrantActivity : AppCompatActivity() {
    companion object {
        private const val REQ_CAPTURE = 9102
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ScreenCaptureHolder.hasProjection()) {
            finish()
            return
        }
        try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(mgr.createScreenCaptureIntent(), REQ_CAPTURE)
        } catch (_: Exception) {
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == Activity.RESULT_OK && data != null) {
            val svc = Intent(this, ScreenProjectionService::class.java).apply {
                putExtra("res_code", resultCode)
                putExtra("res_data", data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            Toast.makeText(this, "✔ Đã bật truyền màn hình sang PC!", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}

/**
 * Máy chủ LAN Link 2.2 chạy ngay trên Máy tính bảng Android:
 *  - Phản hồi quét LAN UDP 50506 để PC tự nhận thấy Máy tính bảng
 *  - Nhận điều khiển Chuột & Bàn phím từ PC (TCP 50505 `op: screen`)
 *  - Nhận cài đặt thẳng file `.apk` từ PC (`op: install_apk` hoặc gửi nhanh `.apk`)
 *  - Hỗ trợ duyệt/chép file, tin nhắn & đồng bộ Clipboard 2 chiều với PC
 */
object LanServer {
    private val running = AtomicBoolean(false)
    private var tcpSrv: ServerSocket? = null
    private var udpSrv: DatagramSocket? = null
    private lateinit var appCtx: Context
    private val mainHandler = Handler(Looper.getMainLooper())

    fun isRunning(): Boolean = running.get()

    fun ensureStarted(ctx: Context) {
        appCtx = ctx.applicationContext
        if (!running.compareAndSet(false, true)) return

        Thread({ runUdpResponder() }, "LanLink-AndroidUDP").apply {
            isDaemon = true
            start()
        }
        Thread({ runTcpServer() }, "LanLink-AndroidTCP").apply {
            isDaemon = true
            start()
        }
    }

    private fun inboxDir(): File {
        val dl = appCtx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: appCtx.filesDir
        val dir = File(dl, "LANLink_Inbox")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun runUdpResponder() {
        while (running.get()) {
            var ds: DatagramSocket? = null
            try {
                ds = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(LanLinkProto.DISC_PORT))
                }
                udpSrv = ds
                val buf = ByteArray(1024)
                while (running.get()) {
                    val pkt = DatagramPacket(buf, buf.size)
                    ds.receive(pkt)
                    val s = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                    if (s.startsWith("LANLINK_DISCOVER")) {
                        val prefs = AppPrefs(appCtx)
                        val rep = JSONObject().apply {
                            put("app", "lanlink")
                            put("name", "📱 " + prefs.myName)
                            put("proto", LanLinkProto.PROTO)
                            put("port", LanLinkProto.PORT)
                            put("ver", LanLinkProto.VERSION)
                            put("android", true)
                        }.toString().toByteArray(Charsets.UTF_8)
                        ds.send(DatagramPacket(rep, rep.size, pkt.address, pkt.port))
                    }
                }
            } catch (_: Exception) {
                try { ds?.close() } catch (_: Exception) {}
                try { Thread.sleep(1500L) } catch (_: InterruptedException) {}
            }
        }
    }

    private fun runTcpServer() {
        while (running.get()) {
            var ss: ServerSocket? = null
            try {
                ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(LanLinkProto.PORT))
                }
                tcpSrv = ss
                while (running.get()) {
                    val client = ss.accept()
                    LanLinkProto.tuneSocket(client)
                    Thread({ handleClient(client) }, "LanLink-AndroidSession").apply {
                        isDaemon = true
                        start()
                    }
                }
            } catch (_: Exception) {
                try { ss?.close() } catch (_: Exception) {}
                try { Thread.sleep(1500L) } catch (_: InterruptedException) {}
            }
        }
    }

    private fun handleClient(sock: Socket) {
        try {
            sock.soTimeout = 15000
            val inp = sock.getInputStream()
            val out = sock.getOutputStream()
            val prefs = AppPrefs(appCtx)
            val nsHex = LanLinkProto.randomHex(16)
            val ns = with(LanLinkProto) { nsHex.hexToBytes() }

            val hello = JSONObject().apply {
                put("app", "lanlink")
                put("proto", LanLinkProto.PROTO)
                put("ver", LanLinkProto.VERSION)
                put("name", "📱 " + prefs.myName)
                put("nonce", nsHex)
                put("pub", "")
                put("want_enc", false)
                put("nopass", true)
                put("android", true)
            }
            LanLinkProto.sendMsg(out, hello)

            val ch = LanLinkProto.recvMsg(inp).header
            val who = ch.optString("name", "PC")
            val nc = with(LanLinkProto) { ch.optString("nonce").hexToBytes() }
            val pc = with(LanLinkProto) { ch.optString("pub").hexToBytes() }
            val tr = ByteArray(ns.size + nc.size + pc.size)
            System.arraycopy(ns, 0, tr, 0, ns.size)
            System.arraycopy(nc, 0, tr, ns.size, nc.size)
            System.arraycopy(pc, 0, tr, ns.size + nc.size, pc.size)

            val expectAuth = LanLinkProto.calcMac("", 'C'.code.toByte(), tr)
            if (!MessageDigest.isEqual(
                    ch.optString("auth").toByteArray(Charsets.UTF_8),
                    expectAuth.toByteArray(Charsets.UTF_8)
                )
            ) {
                LanLinkProto.sendMsg(out, JSONObject().put("ok", false).put("err", "Xác thực thất bại"))
                return
            }

            LanLinkProto.sendMsg(out, JSONObject().apply {
                put("ok", true)
                put("name", "📱 " + prefs.myName)
                put("proof", LanLinkProto.calcMac("", 'S'.code.toByte(), tr))
                put("enc", false)
            })
            sock.soTimeout = 0

            val hdr8 = ByteArray(8)
            var lastUploadedApk: File? = null

            while (running.get() && !sock.isClosed) {
                val req = LanLinkProto.recvMsg(inp, hdr8).header
                when (val op = req.optString("op")) {
                    "ping" -> LanLinkProto.sendMsg(out, JSONObject().put("ok", true))
                    "info" -> {
                        val ib = inboxDir()
                        LanLinkProto.sendMsg(out, JSONObject().apply {
                            put("ok", true)
                            put("name", "📱 " + prefs.myName)
                            put("host", Build.MODEL ?: "Android")
                            put("os", "Android ${Build.VERSION.RELEASE}")
                            put("sep", "/")
                            put("win", false)
                            put("mac", false)
                            put("android", true)
                            put("access_ok", LanControlService.isEnabled(appCtx))
                            put("screen_ok", ScreenCaptureHolder.hasProjection())
                            put("monitors", JSONArray())
                            put("allow_control", true)
                            put("allow_files", true)
                            put("home", ib.absolutePath)
                            put("inbox", ib.absolutePath)
                        })
                    }
                    "msg" -> {
                        val txt = req.optString("text", "")
                        mainHandler.post {
                            Toast.makeText(appCtx, "💬 $who: $txt", Toast.LENGTH_LONG).show()
                        }
                        LanLinkProto.sendMsg(out, JSONObject().put("ok", true))
                    }
                    "power" -> {
                        val act = req.optString("action")
                        if (act == "lock" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            LanControlService.instance?.onPcKey(0x1005, true)
                        }
                        LanLinkProto.sendMsg(out, JSONObject().put("ok", true))
                    }
                    "inbox" -> {
                        LanLinkProto.sendMsg(out, JSONObject().put("ok", true).put("path", inboxDir().absolutePath))
                    }
                    "install_apk" -> {
                        val fname = req.optString("name", "app_from_pc.apk")
                            .substringAfterLast('/').substringAfterLast('\\')
                            .ifEmpty { "app_from_pc.apk" }
                        val size = req.optLong("size", 0L)
                        if (size <= 0L) {
                            LanLinkProto.sendMsg(out, JSONObject().put("ok", false).put("err", "File APK rỗng"))
                            continue
                        }
                        val cacheRoot = appCtx.externalCacheDir ?: appCtx.cacheDir
                        val apkDir = File(cacheRoot, "pc_apks").apply { mkdirs() }
                        // Dọn file APK tạm cũ để tiết kiệm bộ nhớ MTB
                        apkDir.listFiles()?.forEach { old -> try { old.delete() } catch (_: Exception) {} }
                        val dst = File(apkDir, fname)
                        LanLinkProto.sendMsg(out, JSONObject().put("ok", true))

                        val buf = ByteArray(minOf(LanLinkProto.CHUNK.toLong(), maxOf(65536L, size)).toInt())
                        var left = size
                        BufferedOutputStream(FileOutputStream(dst), 512 * 1024).use { fos ->
                            while (left > 0L) {
                                val want = minOf(buf.size.toLong(), left).toInt()
                                val k = inp.read(buf, 0, want)
                                if (k <= 0) throw EOFException("Mất kết nối khi nhận APK")
                                fos.write(buf, 0, k)
                                left -= k
                            }
                            fos.flush()
                        }
                        LanLinkProto.sendMsg(out, JSONObject().put("ok", true))
                        ApkInstaller.promptInstall(appCtx, dst, fname)
                    }
                    "put" -> {
                        val p = req.optString("path")
                        val size = req.optLong("size", 0L)
                        val dst = if (p.isNotEmpty()) File(p) else File(inboxDir(), "file_${System.currentTimeMillis()}")
                        dst.parentFile?.mkdirs()
                        LanLinkProto.sendMsg(out, JSONObject().put("ok", true).put("offset", 0))
                        val buf = ByteArray(minOf(LanLinkProto.CHUNK.toLong(), maxOf(65536L, size)).toInt())
                        var left = size
                        BufferedOutputStream(FileOutputStream(dst), 512 * 1024).use { fos ->
                            while (left > 0L) {
                                val want = minOf(buf.size.toLong(), left).toInt()
                                val k = inp.read(buf, 0, want)
                                if (k <= 0) throw EOFException("Mất kết nối khi nhận file")
                                fos.write(buf, 0, k)
                                left -= k
                            }
                            fos.flush()
                        }
                        LanLinkProto.sendMsg(out, JSONObject().put("ok", true))
                        if (dst.name.endsWith(".apk", ignoreCase = true)) {
                            lastUploadedApk = dst
                        }
                    }
                    "notify_done" -> {
                        val msg = req.optString("msg", "")
                        LanLinkProto.sendMsg(out, JSONObject().put("ok", true))
                        val apk = lastUploadedApk
                        lastUploadedApk = null
                        if (apk != null && apk.exists()) {
                            ApkInstaller.promptInstall(appCtx, apk, apk.name)
                        } else {
                            mainHandler.post {
                                Toast.makeText(appCtx, "📥 $who $msg", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    "list" -> {
                        val reqPath = req.optString("path", "").ifEmpty { inboxDir().absolutePath }
                        val dir = File(reqPath)
                        val arr = JSONArray()
                        dir.listFiles()?.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })?.forEach { f ->
                            arr.put(JSONObject().apply {
                                put("n", f.name)
                                put("d", f.isDirectory)
                                put("s", if (f.isDirectory) JSONObject.NULL else f.length())
                                put("m", f.lastModified() / 1000.0)
                            })
                        }
                        LanLinkProto.sendMsg(out, JSONObject().put("ok", true).put("items", arr))
                    }
                    "mkdir" -> {
                        File(req.optString("path")).mkdirs()
                        LanLinkProto.sendMsg(out, JSONObject().put("ok", true))
                    }
                    "delete" -> {
                        val paths = req.optJSONArray("paths")
                        if (paths != null) {
                            for (i in 0 until paths.length()) {
                                try { File(paths.getString(i)).deleteRecursively() } catch (_: Exception) {}
                            }
                        }
                        LanLinkProto.sendMsg(out, JSONObject().put("ok", true))
                    }
                    "rename" -> {
                        val src = File(req.optString("path"))
                        val dst = File(src.parentFile, req.optString("new"))
                        src.renameTo(dst)
                        LanLinkProto.sendMsg(out, JSONObject().put("ok", true))
                    }
                    "get" -> {
                        val f = File(req.optString("path"))
                        if (!f.exists() || !f.isFile) {
                            LanLinkProto.sendMsg(out, JSONObject().put("ok", false).put("err", "Không tìm thấy file"))
                            continue
                        }
                        val size = f.length()
                        val off = req.optLong("offset", 0L).coerceIn(0L, size)
                        LanLinkProto.sendMsg(out, JSONObject().apply {
                            put("ok", true)
                            put("size", size)
                            put("mtime", f.lastModified() / 1000.0)
                            put("offset", off)
                        })
                        FileInputStream(f).use { fis ->
                            if (off > 0L) fis.skip(off)
                            val buf = ByteArray(256 * 1024)
                            var left = size - off
                            while (left > 0L) {
                                val k = fis.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                                if (k <= 0) break
                                out.write(buf, 0, k)
                                left -= k
                            }
                            out.flush()
                        }
                    }
                    "screen" -> {
                        handleScreenControlSession(sock, inp, out, req, who)
                        break
                    }
                    else -> {
                        LanLinkProto.sendMsg(out, JSONObject().put("ok", false).put("err", "Chưa hỗ trợ lệnh: $op"))
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun handleScreenControlSession(
        sock: Socket,
        inp: java.io.InputStream,
        out: java.io.OutputStream,
        req: JSONObject,
        who: String
    ) {
        LanLinkProto.sendMsg(out, JSONObject().put("ok", true))
        val sessionAlive = AtomicBoolean(true)
        val sendLock = Any()
        var quality = req.optInt("quality", 85).coerceIn(30, 95)
        var targetFps = req.optInt("fps", 45).coerceIn(5, 60)
        var viewOnly = req.optBoolean("view_only", false)
        val forceDirty = AtomicBoolean(true)
        ScreenCaptureHolder.activeViewers.incrementAndGet()

        // Nếu chưa bật quyền truyền màn hình, mở bảng xin phép 1 chạm trên MTB (trong lúc đó chuột/phím PC vẫn điều khiển được ngay!)
        if (!ScreenCaptureHolder.hasProjection()) {
            mainHandler.post {
                try {
                    val launchCtx = LanControlService.instance ?: appCtx
                    launchCtx.startActivity(Intent(appCtx, ScreenGrantActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                } catch (_: Exception) {}
            }
        }
        if (!LanControlService.isEnabled(appCtx) && !viewOnly) {
            mainHandler.post {
                Toast.makeText(
                    appCtx,
                    "💡 Bật 'LAN Link' trong Cài đặt ➔ Trợ năng để chuột & phím PC thao tác được trên MTB!",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        // Luồng đọc thao tác Chuột & Phím từ PC gửi sang Máy tính bảng
        val readerThread = Thread({
            val hdr8 = ByteArray(8)
            try {
                while (sessionAlive.get()) {
                    val m = LanLinkProto.recvMsg(inp, hdr8).header
                    when (val t = m.optString("t")) {
                        "ping" -> {
                            synchronized(sendLock) {
                                LanLinkProto.sendMsg(out, JSONObject().put("t", "pong").put("ts", m.optDouble("ts", 0.0)))
                            }
                        }
                        "cfg" -> {
                            if (m.has("quality")) quality = m.optInt("quality", quality).coerceIn(30, 95)
                            if (m.has("fps")) targetFps = m.optInt("fps", targetFps).coerceIn(5, 60)
                            if (m.has("view_only")) viewOnly = m.optBoolean("view_only", viewOnly)
                            forceDirty.set(true)
                        }
                        "refresh" -> forceDirty.set(true)
                        "request_screen" -> {
                            mainHandler.post {
                                try {
                                    val launchCtx = LanControlService.instance ?: appCtx
                                    launchCtx.startActivity(Intent(appCtx, ScreenGrantActivity::class.java).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    })
                                } catch (_: Exception) {}
                            }
                            forceDirty.set(true)
                        }
                        "clip_set" -> {
                            val txt = m.optString("s", "")
                            mainHandler.post {
                                val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("lanlink", txt))
                            }
                        }
                        "clip_get" -> {
                            mainHandler.post {
                                val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val txt = cm?.primaryClip?.getItemAt(0)?.coerceToText(appCtx)?.toString().orEmpty()
                                Thread {
                                    try {
                                        synchronized(sendLock) {
                                            LanLinkProto.sendMsg(out, JSONObject().put("t", "clip").put("s", txt))
                                        }
                                    } catch (_: Exception) {}
                                }.start()
                            }
                        }
                        "mm" -> if (!viewOnly) {
                            LanControlService.instance?.onPcMouseMove(m.optInt("x", 0), m.optInt("y", 0))
                        }
                        "md", "mu" -> if (!viewOnly) {
                            val bx = if (m.has("x")) m.optInt("x") else null
                            val by = if (m.has("y")) m.optInt("y") else null
                            LanControlService.instance?.onPcMouseBtn(m.optString("b", "l"), t == "md", bx, by)
                        }
                        "wh" -> if (!viewOnly) {
                            LanControlService.instance?.onPcWheel(m.optInt("d", 0), m.optInt("h", 0) != 0)
                        }
                        "tx" -> if (!viewOnly) {
                            LanControlService.instance?.onPcText(m.optString("s", ""))
                        }
                        "kd", "ku" -> if (!viewOnly) {
                            LanControlService.instance?.onPcKey(m.optInt("vk", 0), t == "kd")
                        }
                        "combo" -> if (!viewOnly) {
                            val arr = m.optJSONArray("vks")
                            if (arr != null) {
                                val list = ArrayList<Int>(arr.length())
                                for (i in 0 until arr.length()) list.add(arr.optInt(i))
                                LanControlService.instance?.onPcCombo(list)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                sessionAlive.set(false)
                LanControlService.instance?.hideSessionHud()
            }
        }, "LanLink-PcInputReader").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }

        // Luồng gửi hình ảnh Máy tính bảng (hoặc Bảng KVM trực quan nếu chưa bật truyền hình) về PC
        val baos = ByteArrayOutputStream(512 * 1024)
        var lastSentBmp: Bitmap? = null
        var lastKvmDraw = 0L
        var lastAccState = false

        try {
            while (sessionAlive.get() && !sock.isClosed) {
                val t0 = System.currentTimeMillis()
                val dm = appCtx.resources.displayMetrics
                val (realW, realH) = LanControlService.instance?.screenSize()
                    ?: Pair(dm.widthPixels.coerceAtLeast(800), dm.heightPixels.coerceAtLeast(1280))
                val (cx, cy) = LanControlService.instance?.cursorPos() ?: Pair(realW / 2, realH / 2)

                if (ScreenCaptureHolder.hasProjection()) {
                    ScreenCaptureHolder.ensureDisplayMatches(appCtx)
                    val snap = ScreenCaptureHolder.latestSnapshot()
                    if (snap != null && !snap.isRecycled && (forceDirty.getAndSet(false) || snap !== lastSentBmp)) {
                        lastSentBmp = snap
                        baos.reset()
                        snap.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                        val jpg = baos.toByteArray()
                        val w = snap.width
                        val h = snap.height
                        val meta = JSONArray().put(JSONArray().put(0).put(0).put(w).put(h).put(jpg.size))
                        val hdr = JSONObject().apply {
                            put("t", "p")
                            put("sw", realW)
                            put("sh", realH)
                            put("W", w)
                            put("H", h)
                            put("r", meta)
                            put("cur", JSONArray().put(cx).put(cy))
                        }
                        synchronized(sendLock) {
                            LanLinkProto.sendMsg(out, hdr, jpg)
                        }
                    }
                } else {
                    // Chế độ KVM trực tiếp: di chuột & gõ phím trên khung này sẽ chạy trực tiếp con trỏ trên màn hình vật lý của MTB!
                    val accOk = LanControlService.isEnabled(appCtx)
                    if (forceDirty.getAndSet(false) || accOk != lastAccState || (t0 - lastKvmDraw) >= 1200L) {
                        lastAccState = accOk
                        lastKvmDraw = t0
                        val kw = (realW / 2).coerceIn(640, 1280)
                        val kh = (realH / 2).coerceIn(400, 900)
                        val bmp = renderKvmPadBitmap(kw, kh, realW, realH, accOk, who)
                        baos.reset()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 88, baos)
                        bmp.recycle()
                        val jpg = baos.toByteArray()
                        val meta = JSONArray().put(JSONArray().put(0).put(0).put(kw).put(kh).put(jpg.size))
                        val hdr = JSONObject().apply {
                            put("t", "p")
                            put("sw", realW)
                            put("sh", realH)
                            put("W", kw)
                            put("H", kh)
                            put("r", meta)
                            put("cur", JSONArray().put(cx).put(cy))
                        }
                        synchronized(sendLock) {
                            LanLinkProto.sendMsg(out, hdr, jpg)
                        }
                    }
                }

                val frameMs = (1000L / targetFps.coerceIn(5, 60)).coerceAtLeast(16L)
                val wait = frameMs - (System.currentTimeMillis() - t0)
                if (wait > 1L) {
                    try { Thread.sleep(wait) } catch (_: InterruptedException) { break }
                }
            }
        } catch (_: Exception) {
        } finally {
            sessionAlive.set(false)
            ScreenCaptureHolder.activeViewers.decrementAndGet()
            LanControlService.instance?.hideSessionHud()
            try { readerThread.interrupt() } catch (_: Exception) {}
        }
    }

    private fun renderKvmPadBitmap(w: Int, h: Int, realW: Int, realH: Int, accOk: Boolean, pcName: String): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.parseColor("#0F172A"))
        val pGrid = Paint().apply {
            color = Color.parseColor("#1E293B")
            strokeWidth = 1.5f
        }
        val step = 64
        var gx = step
        while (gx < w) { c.drawLine(gx.toFloat(), 0f, gx.toFloat(), h.toFloat(), pGrid); gx += step }
        var gy = step
        while (gy < h) { c.drawLine(0f, gy.toFloat(), w.toFloat(), gy.toFloat(), pGrid); gy += step }

        val card = RectF(w * 0.08f, h * 0.14f, w * 0.92f, h * 0.86f)
        val pCard = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(225, 30, 41, 59)
            style = Paint.Style.FILL
        }
        val pBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (accOk) Color.parseColor("#22C55E") else Color.parseColor("#F59E0B")
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        c.drawRoundRect(card, 24f, 24f, pCard)
        c.drawRoundRect(card, 24f, 24f, pBorder)

        val pTitle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (w * 0.032f).coerceIn(20f, 32f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val pSub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CBD5E1")
            textSize = (w * 0.022f).coerceIn(14f, 22f)
            textAlign = Paint.Align.CENTER
        }
        val cx = w * 0.5f
        c.drawText("🖱⌨ BÀN DI CHUỘT & BÀN PHÍM PC ➔ MÁY TÍNH BẢNG ($realW×$realH)", cx, h * 0.30f, pTitle)
        if (accOk) {
            pSub.color = Color.parseColor("#4ADE80")
            c.drawText("● ĐANG HOẠT ĐỘNG: Di chuột, lăn con lăn & gõ phím ngay trên cửa sổ PC này!", cx, h * 0.42f, pSub)
            pSub.color = Color.parseColor("#E2E8F0")
            c.drawText("Con trỏ sắc nét đang chạy trực tiếp trên màn hình Máy tính bảng (Chuột phải = Back · Chuột giữa = Home)", cx, h * 0.52f, pSub)
            pSub.color = Color.parseColor("#94A3B8")
            c.drawText("💡 Muốn xem cả hình ảnh màn hình MTB trên PC ($pcName)? Chạm 'Bắt đầu ngay' trên thông báo MTB!", cx, h * 0.66f, pSub)
        } else {
            pSub.color = Color.parseColor("#FBBF24")
            c.drawText("⚠ Hãy mở app LAN Link trên Máy tính bảng ➔ bấm '🖱 Bật quyền Điều khiển từ PC (1 lần)'", cx, h * 0.46f, pSub)
            pSub.color = Color.parseColor("#CBD5E1")
            c.drawText("Sau khi bật 1 lần, bạn dùng chuột & bàn phím PC thao tác trực tiếp mọi app trên MTB không cần dây cáp!", cx, h * 0.58f, pSub)
        }
        return bmp
    }
}
