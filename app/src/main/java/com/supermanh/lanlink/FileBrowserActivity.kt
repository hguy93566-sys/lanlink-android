package com.supermanh.lanlink

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File

class FileBrowserActivity : AppCompatActivity() {

    data class RemoteItem(val name: String, val isDir: Boolean, val size: Long, val free: Long?)

    private lateinit var prefs: AppPrefs
    private lateinit var pathLabel: TextView
    private lateinit var listBox: LinearLayout

    private var host = ""
    private var port = LanLinkProto.PORT
    private var password = ""
    private var pcName = ""
    private var sep = "\\"
    private var curPath = ""

    private val mainHandler = Handler(Looper.getMainLooper())
    private var client: LanClient? = null

    private val uploadPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        if (curPath.isEmpty()) {
            Toast.makeText(this, "Hãy mở 1 ổ đĩa / thư mục trước khi gửi file vào", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        uploadHere(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AppPrefs(this)
        host = intent.getStringExtra("host") ?: ""
        port = intent.getIntExtra("port", LanLinkProto.PORT)
        password = intent.getStringExtra("password") ?: ""
        pcName = intent.getStringExtra("name") ?: host
        sep = intent.getStringExtra("sep") ?: "\\"

        buildUi()
        loadDir("")
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun roundBg(fillColor: Int, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F4F6FA"))
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1F6FEB"))
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
        }
        val backBtn = TextView(this).apply {
            text = "⬅ Lên"
            setTextColor(Color.WHITE)
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            background = roundBg(Color.argb(70, 255, 255, 255), 8f)
            setPadding(dp(11f), dp(7f), dp(11f), dp(7f))
            setOnClickListener { goUp() }
        }
        bar.addView(backBtn)

        val titleTv = TextView(this).apply {
            text = "📁 $pcName"
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10f), 0, dp(8f), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        bar.addView(titleTv)

        val upFileBtn = TextView(this).apply {
            text = "⬆ Gửi file vào đây"
            setTextColor(Color.parseColor("#1F6FEB"))
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            background = roundBg(Color.WHITE, 8f)
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            setOnClickListener { uploadPicker.launch(arrayOf("*/*")) }
        }
        bar.addView(upFileBtn)

        val newFolderBtn = TextView(this).apply {
            text = "📁+"
            setTextColor(Color.WHITE)
            textSize = 13f
            background = roundBg(Color.argb(70, 255, 255, 255), 8f)
            setPadding(dp(9f), dp(7f), dp(9f), dp(7f))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginStart = dp(6f)
            layoutParams = lp
            setOnClickListener { createNewFolder() }
        }
        bar.addView(newFolderBtn)
        root.addView(bar)

        pathLabel = TextView(this).apply {
            text = "Danh sách ổ đĩa"
            setTextColor(Color.parseColor("#374151"))
            textSize = 12.5f
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            setBackgroundColor(Color.parseColor("#E5E7EB"))
        }
        root.addView(pathLabel)

        val scroll = ScrollView(this)
        listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f), dp(8f), dp(10f), dp(20f))
        }
        scroll.addView(listBox)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
    }

    private fun ensureConn(): LanClient {
        val c = client
        if (c?.sock != null && c.sock!!.isConnected && !c.sock!!.isClosed) return c
        val nc = LanClient(host, port, password, prefs.myName, prefs.relayAddr, prefs.relayKey).connect()
        client = nc
        return nc
    }

    private fun joinRemote(base: String, name: String): String {
        if (base.isEmpty()) return name
        return if (base.endsWith("\\") || base.endsWith("/")) base + name else base + sep + name
    }

    private fun parentRemote(p: String): String {
        val t = p.trimEnd('\\', '/')
        if (t.isEmpty() || (t.length == 2 && t[1] == ':')) return ""
        val i = maxOf(t.lastIndexOf('\\'), t.lastIndexOf('/'))
        if (i < 0) return ""
        val sub = t.substring(0, i)
        return if (sub.length == 2 && sub[1] == ':') "$sub\\" else sub.ifEmpty { "/" }
    }

    private fun goUp() {
        if (curPath.isEmpty()) {
            finish()
        } else {
            loadDir(parentRemote(curPath))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (curPath.isNotEmpty()) {
            goUp()
        } else {
            super.onBackPressed()
        }
    }

    private fun loadDir(path: String) {
        pathLabel.text = if (path.isEmpty()) "⏳ Đang đọc danh sách ổ đĩa..." else "⏳ $path"
        Thread {
            try {
                val c = ensureConn()
                val r = c.request("list") { put("path", path) }
                val arr = r.getJSONArray("items")
                val items = ArrayList<RemoteItem>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    items.add(
                        RemoteItem(
                            name = o.getString("n"),
                            isDir = o.optBoolean("d", false),
                            size = if (o.isNull("s")) 0L else o.optLong("s", 0L),
                            free = if (o.isNull("free")) null else o.optLong("free", 0L)
                        )
                    )
                }
                items.sortWith(compareByDescending<RemoteItem> { it.isDir }.thenBy { it.name.lowercase() })
                mainHandler.post {
                    curPath = path
                    pathLabel.text = if (path.isEmpty()) "💽 Chọn ổ đĩa trên $pcName" else path
                    renderItems(items)
                }
            } catch (e: Exception) {
                client?.close()
                client = null
                mainHandler.post {
                    Toast.makeText(this, "Lỗi đọc thư mục: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun renderItems(items: List<RemoteItem>) {
        listBox.removeAllViews()
        for (item in items) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundBg(Color.WHITE, 10f)
                setPadding(dp(12f), dp(11f), dp(12f), dp(11f))
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                lp.bottomMargin = dp(6f)
                layoutParams = lp
                setOnClickListener {
                    val full = joinRemote(curPath, item.name)
                    if (item.isDir) {
                        loadDir(full)
                    } else {
                        confirmDownload(full, item.name, item.size)
                    }
                }
            }
            val icon = if (curPath.isEmpty()) "💽" else if (item.isDir) "📁" else "📄"
            val nameTv = TextView(this).apply {
                text = "$icon  ${item.name}"
                setTextColor(Color.parseColor("#111827"))
                textSize = 14.5f
                if (item.isDir) setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(nameTv)

            val meta = when {
                item.free != null -> "Trống ${LanLinkProto.fmtSize(item.free)}"
                !item.isDir -> LanLinkProto.fmtSize(item.size)
                else -> ""
            }
            if (meta.isNotEmpty()) {
                row.addView(TextView(this).apply {
                    text = meta
                    setTextColor(Color.parseColor("#6B7280"))
                    textSize = 12.5f
                })
            }
            listBox.addView(row)
        }
    }

    private fun confirmDownload(remotePath: String, fileName: String, size: Long) {
        AlertDialog.Builder(this)
            .setTitle("Tải file về điện thoại?")
            .setMessage("$fileName (${LanLinkProto.fmtSize(size)})\nLưu vào: Download/LanLink/")
            .setPositiveButton("Tải về") { _, _ -> downloadFile(remotePath, fileName, size) }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun downloadFile(remotePath: String, fileName: String, size: Long) {
        val statusTv = TextView(this).apply {
            text = "Đang tải $fileName..."
            setPadding(dp(20f), dp(18f), dp(20f), dp(18f))
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("⬇ Đang tải về (1Gbps)")
            .setView(statusTv)
            .setCancelable(false)
            .create()
        dlg.show()

        Thread {
            val t0 = System.currentTimeMillis()
            try {
                val dlDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LanLink")
                dlDir.mkdirs()
                val dst = File(dlDir, fileName)
                val dlClient = LanClient(host, port, password, prefs.myName, prefs.relayAddr, prefs.relayKey).connect()
                dlClient.downloadToFile(remotePath, dst, size) { done, tot ->
                    val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    val sp = done * 1000L / dt
                    mainHandler.post {
                        statusTv.text = "$fileName\n${LanLinkProto.fmtSize(done)} / ${LanLinkProto.fmtSize(tot)}  ·  ↓ ${LanLinkProto.fmtSize(sp)}/s"
                    }
                }
                dlClient.close()
                mainHandler.post {
                    dlg.dismiss()
                    Toast.makeText(this, "✔ Đã lưu vào Download/LanLink/$fileName", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                mainHandler.post {
                    dlg.dismiss()
                    Toast.makeText(this, "Lỗi tải file: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun uploadHere(uris: List<Uri>) {
        val statusTv = TextView(this).apply {
            text = "Đang gửi ${uris.size} file..."
            setPadding(dp(20f), dp(18f), dp(20f), dp(18f))
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("⬆ Đang gửi lên PC")
            .setView(statusTv)
            .setCancelable(false)
            .create()
        dlg.show()

        Thread {
            val t0 = System.currentTimeMillis()
            var sentTotal = 0L
            try {
                val upClient = LanClient(host, port, password, prefs.myName, prefs.relayAddr, prefs.relayKey).connect()
                for ((i, u) in uris.withIndex()) {
                    var fname = "file_${System.currentTimeMillis()}"
                    var fsize = 0L
                    contentResolver.query(u, null, null, null, null)?.use { cur ->
                        if (cur.moveToFirst()) {
                            val ni = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val si = cur.getColumnIndex(OpenableColumns.SIZE)
                            if (ni >= 0 && !cur.isNull(ni)) fname = cur.getString(ni)
                            if (si >= 0 && !cur.isNull(si)) fsize = cur.getLong(si)
                        }
                    }
                    val dst = joinRemote(curPath, fname)
                    contentResolver.openInputStream(u)?.use { ins ->
                        upClient.uploadStream(ins, fsize, System.currentTimeMillis() / 1000.0, dst) { done, tot ->
                            val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            val sp = (sentTotal + done) * 1000L / dt
                            mainHandler.post {
                                statusTv.text = "File ${i + 1}/${uris.size}: $fname\n${LanLinkProto.fmtSize(done)} / ${LanLinkProto.fmtSize(tot)}  ·  ↑ ${LanLinkProto.fmtSize(sp)}/s"
                            }
                        }
                    }
                    sentTotal += fsize
                }
                upClient.close()
                mainHandler.post {
                    dlg.dismiss()
                    Toast.makeText(this, "✔ Đã gửi xong ${uris.size} file", Toast.LENGTH_SHORT).show()
                    loadDir(curPath)
                }
            } catch (e: Exception) {
                mainHandler.post {
                    dlg.dismiss()
                    Toast.makeText(this, "Lỗi gửi file: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun createNewFolder() {
        if (curPath.isEmpty()) return
        val ed = EditText(this).apply { hint = "Tên thư mục mới" }
        AlertDialog.Builder(this)
            .setTitle("Tạo thư mục mới")
            .setView(ed)
            .setPositiveButton("Tạo") { _, _ ->
                val name = ed.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                Thread {
                    try {
                        ensureConn().request("mkdir") { put("path", joinRemote(curPath, name)) }
                        mainHandler.post { loadDir(curPath) }
                    } catch (e: Exception) {
                        mainHandler.post { Toast.makeText(this, "Lỗi: ${e.message}", Toast.LENGTH_LONG).show() }
                    }
                }.start()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    override fun onDestroy() {
        client?.close()
        super.onDestroy()
    }
}
