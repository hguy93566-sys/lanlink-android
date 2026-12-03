package com.supermanh.lanlink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

data class QualityPreset(
    val label: String,
    val q: Int,
    val scale: Int,
    val fps: Int,
    val fitViewport: Boolean = true
)

/**
 * Nhân phiên điều khiển độc lập cho từng máy tính (cho phép chạy 1 máy hoặc 2 máy song song 60fps trên màn 12.7"):
 *  - Tách rời 3 luồng: InputSender (1000Hz Zero-GC) + NetReader (hút TCP liên tục không nghẽn) + FrameCompositor (giải mã đa nhân)
 *  - Bộ đệm đôi theo dõi vùng bẩn (Delta-Tracked Double Buffering): chỉ chép đúng vùng thay đổi của khung trước thay vì chép 33MB toàn khung!
 *  - Tự khớp độ phân giải khung nhìn (Viewport Adaptive Scaling) khi chia đôi màn hình hoặc thu phóng.
 */
class RemoteSessionPane(
    private val context: Context,
    val slotIndex: Int, // 0 = Máy 1, 1 = Máy 2
    val host: String,
    val port: Int,
    var password: String,
    var displayName: String,
    var viewOnly: Boolean,
    private val prefs: AppPrefs
) {
    companion object {
        val PRESETS = listOf(
            QualityPreset("⚡ Siêu nét 1Gbps (95 · Tự khớp khung · 60fps)", 95, 100, 60, fitViewport = true),
            QualityPreset("✨ Siêu mượt Chia đôi 2 máy (85 · Tự khớp khung · 60fps)", 85, 100, 60, fitViewport = true),
            QualityPreset("🔍 Độ phân giải gốc 1:1 (92 · Gốc 100% · 60fps)", 92, 100, 60, fitViewport = false),
            QualityPreset("⚖ Cân bằng (68 · 75% · 30fps)", 68, 75, 30, fitViewport = true),
            QualityPreset("📶 Tiết kiệm 4G (42 · 50% · 20fps)", 42, 50, 20, fitViewport = true)
        )

        private const val NO_MOVE = Long.MIN_VALUE

        // ThreadPool giải mã JPEG dùng chung cho toàn ứng dụng (tránh tranh chấp nhân CPU khi mở 2 máy cùng lúc)
        private val poolThreads = Runtime.getRuntime().availableProcessors().coerceIn(4, 8)
        private val workerCounter = AtomicInteger(1)
        val sharedDecodePool = Executors.newFixedThreadPool(poolThreads, ThreadFactory { r ->
            Thread({
                try { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) } catch (_: Exception) {}
                r.run()
            }, "LanLink-JpegWorker-${workerCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        })
    }

    val containerView: FrameLayout
    val canvasView: RemoteCanvasView
    private val badgeBox: LinearLayout
    private val badgeDot: View
    private val badgeDotBg: GradientDrawable
    private val badgeText: TextView

    var onFocusRequested: ((RemoteSessionPane) -> Unit)? = null
    var onBadgeTapped: ((RemoteSessionPane) -> Unit)? = null
    var onEdgeCrossToOther: ((RemoteSessionPane, Float) -> Unit)? = null
    var onRemoteImeRequest: ((RemoteSessionPane, Boolean) -> Unit)? = null
    var onConnectionChanged: ((RemoteSessionPane, Boolean) -> Unit)? = null
    var onStatsUpdated: ((RemoteSessionPane, String) -> Unit)? = null
    var onAuthFailed: ((RemoteSessionPane, String) -> Unit)? = null
    var onFatalError: ((RemoteSessionPane, String) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val alive = AtomicBoolean(true)
    val connected = AtomicBoolean(false)
    @Volatile
    private var client: LanClient? = null
    @Volatile
    var latestStatsText: String = "Đang kết nối…"
        private set

    // Hàng đợi ngoại vi siêu tốc Zero-GC
    private val pendingMovePacked = AtomicLong(NO_MOVE)
    private val pendingWheelV = AtomicInteger(0)
    private val pendingWheelH = AtomicInteger(0)
    private val rawQueue = ConcurrentLinkedQueue<String>()
    private val cmdQueue = LinkedBlockingQueue<JSONObject>(512)
    private val sendWake = Object()

    // Phím vật lý & phím tổ hợp đang giữ riêng trên máy này
    private val hwPressedVks = LinkedHashSet<Int>()
    val activeModVks = LinkedHashSet<Int>()

    // Kích thước khung nhìn thực tế để báo về máy chủ tối ưu băng thông
    @Volatile
    private var viewportMaxW: Int = 0
    @Volatile
    private var viewportMaxH: Int = 0
    private var lastSentMaxW: Int = 0
    private var lastSentMaxH: Int = 0

    // Pipeline truyền khung hình bất đồng bộ NetReader -> FrameCompositor
    private class FrameJob {
        var data = ByteArray(1536 * 1024)
        var dataLen = 0
        var rectsFlat = IntArray(120) // [x0, y0, x1, y1, byteLen] * count
        var rectCount = 0
        var sw = 1920
        var sh = 1080
        var w = 1920
        var h = 1080
        var srvCx = Int.MIN_VALUE
        var srvCy = Int.MIN_VALUE
        var srvCt = "a"
        var srvMb = 0
        var srvKb = ""
        var poison = false

        fun ensureCapacity(needBytes: Int, needRects: Int) {
            if (data.size < needBytes) {
                data = ByteArray(maxOf(needBytes, data.size * 3 / 2))
            }
            if (rectsFlat.size < needRects * 5) {
                rectsFlat = IntArray(maxOf(needRects * 5, rectsFlat.size * 2))
            }
        }
    }

    private val freeJobs = ConcurrentLinkedQueue<FrameJob>().apply {
        repeat(4) { add(FrameJob()) }
    }
    private val decodeQueue = LinkedBlockingQueue<FrameJob>(4)

    private class DecodeSlot {
        val tempBuf = ByteArray(64 * 1024)
        var reusableBmp: Bitmap? = null
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
            inTempStorage = tempBuf
        }

        fun decode(raw: ByteArray, offset: Int, length: Int): Bitmap? {
            opts.inBitmap = reusableBmp
            return try {
                val b = BitmapFactory.decodeByteArray(raw, offset, length, opts)
                if (b != null && (reusableBmp == null || b.allocationByteCount >= (reusableBmp?.allocationByteCount ?: 0))) {
                    reusableBmp = b
                }
                b
            } catch (_: IllegalArgumentException) {
                opts.inBitmap = null
                val b = BitmapFactory.decodeByteArray(raw, offset, length, opts)
                if (b != null) reusableBmp = b
                b
            }
        }
    }

    private val sliceSlots = Array(20) { DecodeSlot() }

    private fun dp(v: Float): Int = (v * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun packMove(x: Int, y: Int): Long = (x.toLong() shl 32) or (y.toLong() and 0xFFFFFFFFL)
    private fun unpackX(packed: Long): Int = (packed shr 32).toInt()
    private fun unpackY(packed: Long): Int = packed.toInt()

    init {
        containerView = FrameLayout(context).apply {
            setBackgroundColor(Color.rgb(10, 12, 16))
        }

        canvasView = RemoteCanvasView(context).apply {
            isTouchpad = prefs.isTouchpad
            mouseSpeed = prefs.mouseSpeed
            hwMouseSpeed = prefs.hwMouseSpeed
            hwMouseAccel = prefs.hwMouseAccel
            scrollSpeed = prefs.scrollSpeed
            isolatePeripherals = prefs.isolatePeripherals
            this.viewOnly = this@RemoteSessionPane.viewOnly
            setStatusOverlay("⚡ Đang kết nối ${displayName}...", host)

            onActivated = {
                onFocusRequested?.invoke(this@RemoteSessionPane)
            }
            onEdgeCross = { normPos ->
                onEdgeCrossToOther?.invoke(this@RemoteSessionPane, normPos)
            }
            onViewportChanged = { effW, effH, _ ->
                viewportMaxW = effW
                viewportMaxH = effH
                maybeSendViewportCfg()
            }
            onMouseMove = { x, y ->
                pendingMovePacked.set(packMove(x, y))
                synchronized(sendWake) { sendWake.notify() }
            }
            onMouseBtn = { b, down, x, y, fromHwMouse ->
                val mv = pendingMovePacked.getAndSet(NO_MOVE)
                if (mv != NO_MOVE) {
                    enqueueRaw("{\"t\":\"mm\",\"x\":${unpackX(mv)},\"y\":${unpackY(mv)}}")
                }
                val sb = StringBuilder(64)
                sb.append("{\"t\":\"").append(if (down) "md" else "mu").append("\",\"b\":\"").append(b).append('"')
                if (x != null && y != null) {
                    sb.append(",\"x\":").append(x).append(",\"y\":").append(y)
                }
                if (fromHwMouse) {
                    sb.append(",\"hw\":1")
                }
                sb.append('}')
                enqueueRaw(sb.toString())
            }
            onWheel = { delta, horiz ->
                if (horiz) {
                    pendingWheelH.addAndGet(delta)
                } else {
                    pendingWheelV.addAndGet(delta)
                }
                synchronized(sendWake) { sendWake.notify() }
            }
        }
        containerView.addView(canvasView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // Nhãn góc siêu gọn khi chạy chế độ Chia đôi 2 máy (chạm để chuyển focus / bật thanh công cụ)
        badgeDotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#FF5252"))
        }
        badgeDot = View(context).apply {
            background = badgeDotBg
            val lp = LinearLayout.LayoutParams(dp(7.5f), dp(7.5f))
            lp.marginEnd = dp(5f)
            layoutParams = lp
        }
        badgeText = TextView(context).apply {
            text = "${slotIndex + 1} · $displayName"
            setTextColor(Color.WHITE)
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
        }
        badgeBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(3.5f), dp(9f), dp(3.5f))
            visibility = View.GONE
            elevation = dp(4f).toFloat()
            addView(badgeDot)
            addView(badgeText)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onFocusRequested?.invoke(this@RemoteSessionPane)
                onBadgeTapped?.invoke(this@RemoteSessionPane)
            }
        }
        val badgeLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        ).apply {
            setMargins(dp(8f), dp(8f), dp(8f), dp(8f))
        }
        containerView.addView(badgeBox, badgeLp)
        styleBadge(isActive = true)
    }

    fun start() {
        startSenderThread()
        startCompositorThread()
        startNetworkThread()
    }

    fun updateDualDecor(isDualMode: Boolean, isActive: Boolean, neighborDir: Int, splitVertical: Boolean, allowEdgeCross: Boolean) {
        canvasView.isActiveSession = isActive
        canvasView.showActiveBorder = isDualMode && isActive
        canvasView.edgeCrossNeighborDir = if (isDualMode && allowEdgeCross && !viewOnly) neighborDir else 0
        canvasView.edgeCrossVertical = splitVertical
        badgeBox.visibility = if (isDualMode) View.VISIBLE else View.GONE
        if (isDualMode) {
            styleBadge(isActive)
        }
    }

    private fun styleBadge(isActive: Boolean) {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10f).toFloat()
            setColor(if (isActive) Color.argb(205, 15, 23, 42) else Color.argb(135, 15, 23, 42))
            setStroke(
                dp(1f).coerceAtLeast(1),
                if (isActive) Color.parseColor("#38BDF8") else Color.argb(65, 255, 255, 255)
            )
        }
        badgeBox.background = bg
        badgeBox.alpha = if (isActive) 0.96f else 0.68f
        badgeText.text = "${slotIndex + 1} · $displayName"
    }

    fun syncPrefsToCanvas(isolateLocked: Boolean) {
        canvasView.isTouchpad = prefs.isTouchpad
        canvasView.mouseSpeed = prefs.mouseSpeed
        canvasView.hwMouseSpeed = prefs.hwMouseSpeed
        canvasView.hwMouseAccel = prefs.hwMouseAccel
        canvasView.scrollSpeed = prefs.scrollSpeed
        canvasView.isolatePeripherals = isolateLocked && canvasView.isActiveSession
    }

    fun applyPreset(preset: QualityPreset) {
        val (mw, mh) = computeTargetViewport(preset)
        lastSentMaxW = mw
        lastSentMaxH = mh
        enqueueCmd(JSONObject().apply {
            put("t", "cfg")
            put("quality", preset.q)
            put("scale", preset.scale)
            put("fps", preset.fps)
            put("max_w", mw)
            put("max_h", mh)
            put("explicit", true)
        })
    }

    private fun computeTargetViewport(preset: QualityPreset): Pair<Int, Int> {
        if (!preset.fitViewport) return Pair(0, 0)
        val vw = viewportMaxW.takeIf { it > 64 } ?: canvasView.width.takeIf { it > 64 } ?: 0
        val vh = viewportMaxH.takeIf { it > 64 } ?: canvasView.height.takeIf { it > 64 } ?: 0
        return Pair(vw, vh)
    }

    private fun maybeSendViewportCfg() {
        if (!connected.get()) return
        val pr = PRESETS[prefs.presetIdx.coerceIn(0, PRESETS.lastIndex)]
        val (mw, mh) = computeTargetViewport(pr)
        if (mw <= 0 || mh <= 0) return
        val diffW = abs(mw - lastSentMaxW)
        val diffH = abs(mh - lastSentMaxH)
        if (lastSentMaxW == 0 || diffW > maxOf(96, lastSentMaxW / 8) || diffH > maxOf(96, lastSentMaxH / 8)) {
            lastSentMaxW = mw
            lastSentMaxH = mh
            enqueueCmd(JSONObject().apply {
                put("t", "cfg")
                put("quality", pr.q)
                put("scale", pr.scale)
                put("fps", pr.fps)
                put("max_w", mw)
                put("max_h", mh)
                put("explicit", true)
            })
        }
    }

    fun enqueueRaw(asciiJson: String) {
        rawQueue.offer(asciiJson)
        synchronized(sendWake) { sendWake.notify() }
    }

    fun enqueueCmd(obj: JSONObject) {
        if (!cmdQueue.offer(obj)) {
            cmdQueue.poll()
            cmdQueue.offer(obj)
        }
        synchronized(sendWake) { sendWake.notify() }
    }

    fun addWheelDelta(delta: Int, horiz: Boolean = false) {
        if (horiz) pendingWheelH.addAndGet(delta) else pendingWheelV.addAndGet(delta)
        synchronized(sendWake) { sendWake.notify() }
    }

    fun sendHwKey(vk: Int, down: Boolean, repeatCount: Int) {
        if (viewOnly) return
        if (down) {
            val isMod = vk in 0x10..0x12 || vk in 0xA0..0xA5 || vk == 0x5B || vk == 0x5C
            if (!isMod || repeatCount == 0) {
                hwPressedVks.add(vk)
                enqueueRaw("{\"t\":\"kd\",\"vk\":$vk}")
            }
        } else {
            hwPressedVks.remove(vk)
            enqueueRaw("{\"t\":\"ku\",\"vk\":$vk}")
        }
    }

    fun toggleLatchedMod(vk: Int): Boolean {
        return if (activeModVks.contains(vk)) {
            activeModVks.remove(vk)
            enqueueRaw("{\"t\":\"ku\",\"vk\":$vk}")
            false
        } else {
            activeModVks.add(vk)
            enqueueRaw("{\"t\":\"kd\",\"vk\":$vk}")
            true
        }
    }

    fun sendKeyTapWithMods(vk: Int, onModsReleased: (() -> Unit)? = null) {
        enqueueRaw("{\"t\":\"kd\",\"vk\":$vk}")
        enqueueRaw("{\"t\":\"ku\",\"vk\":$vk}")
        releaseLatchedMods(onModsReleased)
    }

    fun releaseLatchedMods(onModsReleased: (() -> Unit)? = null) {
        if (activeModVks.isEmpty()) return
        val copy = activeModVks.toList()
        activeModVks.clear()
        for (vk in copy) {
            enqueueRaw("{\"t\":\"ku\",\"vk\":$vk}")
        }
        onModsReleased?.invoke()
    }

    fun releaseHwKeysOnly() {
        if (hwPressedVks.isEmpty()) return
        val copy = hwPressedVks.toList()
        hwPressedVks.clear()
        for (vk in copy) {
            enqueueRaw("{\"t\":\"ku\",\"vk\":$vk}")
        }
    }

    fun releaseAllHeldInputs(onModsReleased: (() -> Unit)? = null) {
        releaseHwKeysOnly()
        releaseLatchedMods(onModsReleased)
    }

    private fun setConnectedState(isOnline: Boolean) {
        connected.set(isOnline)
        mainHandler.post {
            badgeDotBg.setColor(if (isOnline) Color.parseColor("#00E676") else Color.parseColor("#FF5252"))
            onConnectionChanged?.invoke(this, isOnline)
        }
    }

    private fun startSenderThread() {
        Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) } catch (_: Exception) {}
            val scratch = ByteArray(256)
            while (alive.get()) {
                val c = client
                if (c?.sock == null) {
                    synchronized(sendWake) {
                        try { sendWake.wait(50) } catch (_: InterruptedException) {}
                    }
                    continue
                }
                var sentAny = false
                try {
                    while (true) {
                        val raw = rawQueue.poll() ?: break
                        LanLinkProto.sendRawJson(c.out, raw, scratch)
                        sentAny = true
                    }
                    while (true) {
                        val cmd = cmdQueue.poll() ?: break
                        LanLinkProto.sendMsg(c.out, cmd)
                        sentAny = true
                    }
                    val mv = pendingMovePacked.getAndSet(NO_MOVE)
                    if (mv != NO_MOVE) {
                        LanLinkProto.sendRawJson(
                            c.out,
                            "{\"t\":\"mm\",\"x\":${unpackX(mv)},\"y\":${unpackY(mv)}}",
                            scratch
                        )
                        sentAny = true
                    }
                    val wv = pendingWheelV.getAndSet(0)
                    if (wv != 0) {
                        LanLinkProto.sendRawJson(c.out, "{\"t\":\"wh\",\"d\":$wv}", scratch)
                        sentAny = true
                    }
                    val wh = pendingWheelH.getAndSet(0)
                    if (wh != 0) {
                        LanLinkProto.sendRawJson(c.out, "{\"t\":\"wh\",\"d\":$wh,\"h\":1}", scratch)
                        sentAny = true
                    }
                } catch (_: Exception) {
                    c.close()
                }
                if (!sentAny) {
                    synchronized(sendWake) {
                        if (alive.get() &&
                            rawQueue.isEmpty() &&
                            cmdQueue.isEmpty() &&
                            pendingMovePacked.get() == NO_MOVE &&
                            pendingWheelV.get() == 0 &&
                            pendingWheelH.get() == 0
                        ) {
                            try { sendWake.wait(40) } catch (_: InterruptedException) {}
                        }
                    }
                }
            }
        }, "LanLink-Sender-${slotIndex + 1}").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
    }

    /**
     * Luồng giải mã JPEG đa nhân & ghép ảnh bộ đệm đôi Delta-Tracked (Zero-Copy toàn khung).
     */
    private fun startCompositorThread() {
        Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) } catch (_: Exception) {}
            var bmpA: Bitmap? = null
            var bmpB: Bitmap? = null
            var canvasA: Canvas? = null
            var canvasB: Canvas? = null
            var usingAAsFront = true
            var backInitialized = false
            var prevRects = ArrayList<Rect>(16)
            var curRects = ArrayList<Rect>(16)
            val dstRect = Rect()

            while (alive.get()) {
                val job = try {
                    decodeQueue.take()
                } catch (_: InterruptedException) {
                    break
                }
                if (job.poison || !alive.get()) break

                try {
                    val w = job.w
                    val hPx = job.h
                    val count = job.rectCount
                    if (count > 0 && w > 0 && hPx > 0) {
                        if (bmpA == null || bmpA.width != w || bmpA.height != hPx) {
                            bmpA?.recycle()
                            bmpB?.recycle()
                            bmpA = Bitmap.createBitmap(w, hPx, Bitmap.Config.ARGB_8888)
                            bmpB = Bitmap.createBitmap(w, hPx, Bitmap.Config.ARGB_8888)
                            canvasA = Canvas(bmpA)
                            canvasB = Canvas(bmpB)
                            usingAAsFront = true
                            backInitialized = false
                            prevRects.clear()
                        }

                        val frontBmp = if (usingAAsFront) bmpA!! else bmpB!!
                        val backBmp = if (usingAAsFront) bmpB!! else bmpA!!
                        val backCanvas = if (usingAAsFront) canvasB!! else canvasA!!

                        val rf = job.rectsFlat
                        val isFullFrame = (count == 1 && rf[0] <= 0 && rf[1] <= 0 && rf[2] >= w && rf[3] >= hPx)

                        if (!isFullFrame) {
                            if (!backInitialized) {
                                backCanvas.drawBitmap(frontBmp, 0f, 0f, null)
                                backInitialized = true
                            } else {
                                // Chỉ chép đúng các hình chữ nhật vừa đổi ở khung trước (nhanh gấp 20-100 lần chép toàn bộ 4K!)
                                for (i in 0 until prevRects.size) {
                                    val pr = prevRects[i]
                                    backCanvas.drawBitmap(frontBmp, pr, pr, null)
                                }
                            }
                        }

                        curRects.clear()
                        val raw = job.data
                        if (count == 1) {
                            val x0 = rf[0]; val y0 = rf[1]; val x1 = rf[2]; val y1 = rf[3]; val len = rf[4]
                            val patch = sliceSlots[0].decode(raw, 0, len)
                            if (patch != null) {
                                dstRect.set(x0, y0, x1, y1)
                                backCanvas.drawBitmap(patch, null, dstRect, null)
                                curRects.add(Rect(x0, y0, x1, y1))
                            }
                        } else {
                            val tasks = ArrayList<Callable<Pair<Int, Bitmap?>>>(count)
                            var pos = 0
                            for (i in 0 until count) {
                                val base = i * 5
                                val len = rf[base + 4]
                                val sliceOff = pos
                                val slotIdx = i % sliceSlots.size
                                pos += len
                                val idxCopy = i
                                tasks.add(Callable {
                                    Pair(idxCopy, sliceSlots[slotIdx].decode(raw, sliceOff, len))
                                })
                            }
                            val futures = sharedDecodePool.invokeAll(tasks)
                            for (f in futures) {
                                val (idx, patch) = f.get()
                                if (patch != null) {
                                    val base = idx * 5
                                    val r = Rect(rf[base], rf[base + 1], rf[base + 2], rf[base + 3])
                                    backCanvas.drawBitmap(patch, null, r, null)
                                    curRects.add(r)
                                }
                            }
                        }

                        // Đảo front <-> back nguyên tử Zero-Tearing
                        usingAAsFront = !usingAAsFront
                        val newFront = if (usingAAsFront) bmpA!! else bmpB!!
                        if (isFullFrame) {
                            backInitialized = false
                            prevRects.clear()
                        } else {
                            val tmpList = prevRects
                            prevRects = curRects
                            curRects = tmpList
                        }

                        val cx = if (job.srvCx != Int.MIN_VALUE) job.srvCx else null
                        val cy = if (job.srvCy != Int.MIN_VALUE) job.srvCy else null
                        canvasView.updateFrame(newFront, job.sw, job.sh, cx, cy, job.srvCt, job.srvMb, job.srvKb)
                    }
                } catch (_: Exception) {
                } finally {
                    if (freeJobs.size < 6) {
                        freeJobs.offer(job)
                    }
                }
            }
            bmpA?.recycle()
            bmpB?.recycle()
        }, "LanLink-Compositor-${slotIndex + 1}").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
    }

    private fun startNetworkThread() {
        Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) } catch (_: Exception) {}
            val hdr8 = ByteArray(8)
            val hdrJsonBuf = ByteArray(16 * 1024)
            var payloadBuf = ByteArray(4 * 1024 * 1024)
            val isLanTarget = !LanLinkProto.isRelayHost(host)

            while (alive.get()) {
                var c: LanClient? = null
                try {
                    setConnectedState(false)
                    if (!canvasView.hasRenderedFrame()) {
                        canvasView.setStatusOverlay("⚡ Đang kết nối $displayName...", host)
                    }
                    val pr = PRESETS[prefs.presetIdx.coerceIn(0, PRESETS.lastIndex)]
                    val (mw, mh) = computeTargetViewport(pr)
                    lastSentMaxW = mw
                    lastSentMaxH = mh

                    c = LanClient(
                        host = host,
                        port = port,
                        password = password,
                        myName = prefs.myName,
                        relayAddr = prefs.relayAddr,
                        relayKey = prefs.relayKey
                    ).connect(if (isLanTarget) 2600 else 6500)

                    val req = JSONObject().apply {
                        put("op", "screen")
                        put("quality", pr.q)
                        put("scale", pr.scale)
                        put("fps", pr.fps)
                        put("max_w", mw)
                        put("max_h", mh)
                        put("explicit", true)
                        put("view_only", viewOnly)
                        put("clip_auto", false)
                    }
                    LanLinkProto.sendMsg(c.out, req)
                    val okResp = LanLinkProto.recvMsg(c.inp, hdr8, null, hdrJsonBuf).header
                    if (!okResp.optBoolean("ok")) {
                        val err = okResp.optString("err", "Máy tính từ chối phiên màn hình")
                        mainHandler.post { onFatalError?.invoke(this, err) }
                        return@Thread
                    }

                    // Lưu ngay tên máy & địa chỉ MAC từ gói bắt tay mà không cần mở kết nối phụ thứ 2
                    val remoteMac = okResp.optString("mac", "")
                    val remoteNm = okResp.optString("name", c.remoteName).ifBlank { displayName }
                    if (remoteNm.isNotBlank() && remoteNm != host) {
                        displayName = remoteNm
                    }
                    val saved = prefs.getHosts()[host] ?: SavedHost(host = host, name = displayName, port = port, password = password)
                    saved.name = displayName
                    if (remoteMac.isNotEmpty()) saved.mac = remoteMac
                    saved.lastUsed = System.currentTimeMillis()
                    prefs.upsertHost(saved)

                    client = c
                    setConnectedState(true)
                    mainHandler.post {
                        badgeText.text = "${slotIndex + 1} · $displayName"
                        maybeSendViewportCfg()
                    }

                    var frames = 0
                    var bytesAcc = 0L
                    var statT0 = System.currentTimeMillis()
                    var lastPing = 0L
                    var rttMs = -1

                    while (alive.get()) {
                        val now = System.currentTimeMillis()
                        if (now - lastPing > 2000L) {
                            lastPing = now
                            enqueueCmd(JSONObject().put("t", "ping").put("ts", now / 1000.0))
                        }

                        val msg = LanLinkProto.recvMsg(c.inp, hdr8, payloadBuf, hdrJsonBuf)
                        if (msg.payload.size > payloadBuf.size) {
                            payloadBuf = msg.payload
                        }
                        val h = msg.header
                        when (h.optString("t")) {
                            "pong" -> {
                                val ts = h.optDouble("ts", 0.0)
                                if (ts > 0.0) {
                                    rttMs = ((System.currentTimeMillis() / 1000.0 - ts) * 1000.0).toInt().coerceAtLeast(1)
                                }
                            }
                            "ime" -> {
                                val wantShow = h.optBoolean("show", false)
                                if (prefs.autoIme && !viewOnly) {
                                    mainHandler.post { onRemoteImeRequest?.invoke(this, wantShow) }
                                }
                            }
                            "p" -> {
                                val sw = h.optInt("sw", 1920)
                                val sh = h.optInt("sh", 1080)
                                val w = h.optInt("W", sw)
                                val hPx = h.optInt("H", sh)
                                val curArr = h.optJSONArray("cur")
                                val srvCx = if (curArr != null && curArr.length() >= 2) curArr.optInt(0) else Int.MIN_VALUE
                                val srvCy = if (curArr != null && curArr.length() >= 2) curArr.optInt(1) else Int.MIN_VALUE
                                val srvCt = h.optString("ct", "a")
                                val srvMb = h.optInt("mb", 0)
                                val srvKb = h.optString("kb", "")

                                val rects = h.optJSONArray("r")
                                val count = rects?.length() ?: 0
                                if (count > 0 && msg.payloadLen > 0) {
                                    val job = freeJobs.poll() ?: FrameJob()
                                    job.poison = false
                                    job.ensureCapacity(msg.payloadLen, count)
                                    System.arraycopy(msg.payload, 0, job.data, 0, msg.payloadLen)
                                    job.dataLen = msg.payloadLen
                                    job.rectCount = count
                                    job.sw = sw
                                    job.sh = sh
                                    job.w = w
                                    job.h = hPx
                                    job.srvCx = srvCx
                                    job.srvCy = srvCy
                                    job.srvCt = srvCt
                                    job.srvMb = srvMb
                                    job.srvKb = srvKb
                                    val rf = job.rectsFlat
                                    for (i in 0 until count) {
                                        val r = rects!!.getJSONArray(i)
                                        val base = i * 5
                                        rf[base] = r.getInt(0)
                                        rf[base + 1] = r.getInt(1)
                                        rf[base + 2] = r.getInt(2)
                                        rf[base + 3] = r.getInt(3)
                                        rf[base + 4] = r.getInt(4)
                                    }
                                    decodeQueue.put(job)
                                    frames++
                                    bytesAcc += msg.payloadLen
                                } else if (decodeQueue.isEmpty() && canvasView.hasRenderedFrame()) {
                                    // Gói chỉ cập nhật vị trí con trỏ / HUD phím PC -> cập nhật thẳng 0.01ms
                                    val cx = if (srvCx != Int.MIN_VALUE) srvCx else null
                                    val cy = if (srvCy != Int.MIN_VALUE) srvCy else null
                                    canvasView.updateRemoteStateOnly(sw, sh, cx, cy, srvCt, srvMb, srvKb)
                                }

                                val dt = System.currentTimeMillis() - statT0
                                if (dt >= 1000L) {
                                    val fpsVal = (frames * 1000f / dt).toInt()
                                    val bps = bytesAcc * 1000L / dt
                                    val pingStr = if (rttMs >= 0) "${rttMs}ms" else "…"
                                    val lockTag = if (canvasView.pointerCaptured) " · 🔒1kHz" else ""
                                    val txt = "${fpsVal}fps · ${LanLinkProto.fmtSize(bps)}/s · $pingStr$lockTag"
                                    latestStatsText = txt
                                    frames = 0
                                    bytesAcc = 0L
                                    statT0 = System.currentTimeMillis()
                                    mainHandler.post {
                                        badgeText.text = "${slotIndex + 1} · $displayName · ${fpsVal}fps"
                                        onStatsUpdated?.invoke(this, txt)
                                    }
                                }
                            }
                        }
                    }
                } catch (ae: AuthException) {
                    setConnectedState(false)
                    mainHandler.post { onAuthFailed?.invoke(this, ae.message ?: "Sai mật khẩu") }
                    return@Thread
                } catch (_: Exception) {
                    setConnectedState(false)
                    if (!canvasView.hasRenderedFrame()) {
                        canvasView.setStatusOverlay("⏳ Đang thử kết nối lại $displayName...", host)
                    }
                } finally {
                    hwPressedVks.clear()
                    client = null
                    c?.close()
                }
                if (alive.get()) {
                    try { Thread.sleep(if (isLanTarget) 300L else 850L) } catch (_: InterruptedException) {}
                }
            }
        }, "LanLink-NetReader-${slotIndex + 1}").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!alive.getAndSet(false)) return
        releaseAllHeldInputs()
        canvasView.releaseHwPointerLock()
        synchronized(sendWake) { sendWake.notifyAll() }
        decodeQueue.clear()
        decodeQueue.offer(FrameJob().apply { poison = true })
        client?.close()
    }
}
