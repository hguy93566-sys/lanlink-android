package com.supermanh.lanlink

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

class ShareActivity : AppCompatActivity() {

    private lateinit var prefs: AppPrefs
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AppPrefs(this)
        val uris = collectSharedUris()
        if (uris.isEmpty()) {
            finish()
            return
        }
        Thread {
            val lan = LanLinkProto.discoverLan(900)
            val targets = LinkedHashMap<String, SavedHost>()
            for (d in lan) {
                targets[d.ip] = SavedHost(d.ip, d.name, d.port, prefs.getHosts()[d.ip]?.password ?: "")
            }
            for ((k, s) in prefs.getHosts()) {
                if (!targets.containsKey(k)) targets[k] = s
            }
            mainHandler.post {
                val list = targets.values.toList()
                if (list.isEmpty()) {
                    Toast.makeText(this, "Chưa thấy máy tính LAN Link nào", Toast.LENGTH_LONG).show()
                    finish()
                    return@post
                }
                AlertDialog.Builder(this)
                    .setTitle("⚡ Gửi ${uris.size} file tới máy tính:")
                    .setItems(list.map { "${it.name} (${it.host})" }.toTypedArray()) { _, idx ->
                        sendToHost(list[idx], uris)
                    }
                    .setOnCancelListener { finish() }
                    .show()
            }
        }.start()
    }

    @Suppress("DEPRECATION")
    private fun collectSharedUris(): List<Uri> {
        val out = ArrayList<Uri>()
        when (intent?.action) {
            Intent.ACTION_SEND -> {
                val u = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (u != null) out.add(u)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (list != null) out.addAll(list)
            }
        }
        return out
    }

    private fun sendToHost(target: SavedHost, uris: List<Uri>) {
        val tv = TextView(this).apply {
            text = "Đang kết nối ${target.name}..."
            setPadding(56, 48, 56, 48)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Đang gửi sang ${target.name}")
            .setView(tv)
            .setCancelable(false)
            .create()
        dlg.show()

        Thread {
            val t0 = System.currentTimeMillis()
            var totalBytes = 0L
            try {
                val c = LanClient(target.host, target.port, target.password, prefs.myName, prefs.relayAddr, prefs.relayKey).connect()
                val info = c.request("info")
                val sep = info.optString("sep", "\\")
                val inbox = c.request("inbox").getString("path")
                for ((i, u) in uris.withIndex()) {
                    var fname = "shared_${System.currentTimeMillis()}"
                    var fsize = 0L
                    contentResolver.query(u, null, null, null, null)?.use { cur ->
                        if (cur.moveToFirst()) {
                            val ni = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val si = cur.getColumnIndex(OpenableColumns.SIZE)
                            if (ni >= 0 && !cur.isNull(ni)) fname = cur.getString(ni)
                            if (si >= 0 && !cur.isNull(si)) fsize = cur.getLong(si)
                        }
                    }
                    val rpath = if (inbox.endsWith(sep)) inbox + fname else inbox + sep + fname
                    contentResolver.openInputStream(u)?.use { ins ->
                        c.uploadStream(ins, fsize, System.currentTimeMillis() / 1000.0, rpath) { done, tot ->
                            val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            val sp = (totalBytes + done) * 1000L / dt
                            mainHandler.post {
                                tv.text = "File ${i + 1}/${uris.size}: $fname\n${LanLinkProto.fmtSize(done)} / ${LanLinkProto.fmtSize(tot)}  ·  ↑ ${LanLinkProto.fmtSize(sp)}/s"
                            }
                        }
                    }
                    totalBytes += fsize
                }
                c.request("notify_done") {
                    put("msg", "đã gửi ${uris.size} file (${LanLinkProto.fmtSize(totalBytes)})")
                    put("quick", true)
                }
                c.close()
                mainHandler.post {
                    dlg.dismiss()
                    Toast.makeText(this, "✔ Đã gửi sang Hộp thư đến của ${target.name}", Toast.LENGTH_LONG).show()
                    finish()
                }
            } catch (e: Exception) {
                mainHandler.post {
                    dlg.dismiss()
                    Toast.makeText(this, "Lỗi: ${e.message}", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }.start()
    }
}
