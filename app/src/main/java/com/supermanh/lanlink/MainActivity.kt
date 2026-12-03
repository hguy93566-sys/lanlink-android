package com.supermanh.lanlink

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    data class DeviceRow(
        val host: String,
        val name: String,
        val port: Int,
        val online: Boolean,
        val pingMs: Int?,
        val isInternet: Boolean,
        val mac: String
    )

    private lateinit var prefs: AppPrefs
    private lateinit var subHeader: TextView
    private lateinit var permBox: LinearLayout
    private lateinit var scanStatus: TextView
    private lateinit var listBox: LinearLayout
    private lateinit var dualBtn: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var alive = true
    private var scanning = false
    private var discoveredMap = LinkedHashMap<String, LanLinkProto.DiscoveredHost>()
    private var pendingQuickUploadTarget: DeviceRow? = null
    private var dualSelectMode = false
    private var dualFirstHost: String? = null

    private val quickFilePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = pendingQuickUploadTarget ?: return@registerForActivityResult
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        uploadUrisToInbox(target, uris)
    }

    private val autoScanRunnable = object : Runnable {
        override fun run() {
            if (!alive) return
            scanLan(silent = true)
            mainHandler.postDelayed(this, 8000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AppPrefs(this)
        LanServer.ensureStarted(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
        buildUi()
        refreshPermBanner()
        renderList()
        mainHandler.postDelayed(autoScanRunnable, 200L)
    }

    override fun onResume() {
        super.onResume()
        LanServer.ensureStarted(this)
        refreshPermBanner()
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun roundBg(fillColor: Int, radiusDp: Float, strokeColor: Int = 0, strokeDp: Float = 0f): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            if (strokeDp > 0f) setStroke(dp(strokeDp).coerceAtLeast(1), strokeColor)
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F4F6FA"))
        }

        // Thanh đầu xanh gọn gàng (chỉ ở màn danh sách chính, vào điều khiển sẽ ẩn hoàn toàn!)
        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1F6FEB"))
            setPadding(dp(18f), dp(18f), dp(18f), dp(14f))
        }
        val title = TextView(this).apply {
            text = "⇄  LAN Link 2.2 Turbo"
            setTextColor(Color.WHITE)
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
        }
        hdr.addView(title)

        subHeader = TextView(this).apply {
            val myIp = LanLinkProto.localIpv4()
            text = "Máy này: ${prefs.myName}" + (if (myIp.isNotEmpty()) "  ·  $myIp" else "")
            setTextColor(Color.parseColor("#DBE7FF"))
            textSize = 13f
            setPadding(0, dp(3f), 0, 0)
        }
        hdr.addView(subHeader)
        root.addView(hdr)

        // Hàng nút thao tác (cuộn ngang mượt trên màn nhỏ, trải rộng đẹp trên màn 12.7")
        val barScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(14f), dp(12f), dp(14f), dp(6f))
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bar.addView(makeBtn("⟳ Quét", primary = false) { scanLan(silent = false) })
        bar.addView(makeBtn("+ Thêm máy", primary = true) { showAddDialog() })
        dualBtn = makeBtn("◫ Chia đôi 2 máy", primary = false) { onDualButtonClicked() }.apply {
            background = roundBg(Color.parseColor("#E0F2FE"), 9f, Color.parseColor("#38BDF8"), 1f)
            setTextColor(Color.parseColor("#0369A1"))
        }
        bar.addView(dualBtn)
        bar.addView(makeBtn("⚙ Cài đặt", primary = false) { showSettingsDialog() })
        barScroll.addView(bar)
        root.addView(barScroll)

        // Khung quyền kết nối ngược từ PC -> Máy tính bảng (dùng Chuột/Phím PC thao tác trên MTB + nhấn APK trên PC cài thẳng vào MTB)
        permBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(Color.WHITE, 11f, Color.parseColor("#CBD5E1"), 1f)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(dp(12f), dp(4f), dp(12f), dp(4f))
            layoutParams = lp
        }
        root.addView(permBox)

        scanStatus = TextView(this).apply {
            text = "Đang quét tìm máy tính chung Wi-Fi..."
            setTextColor(Color.parseColor("#6E7785"))
            textSize = 12.5f
            setPadding(dp(16f), dp(2f), dp(16f), dp(8f))
        }
        root.addView(scanStatus)

        val scroll = ScrollView(this)
        listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(2f), dp(12f), dp(20f))
        }
        scroll.addView(listBox)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
    }

    private fun refreshPermBanner() {
        permBox.removeAllViews()
        val accOk = LanControlService.isEnabled(this)
        val scrOk = ScreenCaptureHolder.hasProjection()
        val apkOk = ApkInstaller.canInstallPackages(this)

        val head = TextView(this).apply {
            text = "🖥 Điều khiển từ PC & Nhận cài APK (máy tính tự thấy MTB này trong LAN)"
            setTextColor(Color.parseColor("#0F172A"))
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
        }
        permBox.addView(head)

        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(6f), 0, 0)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun makePermChip(label: String, ok: Boolean, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = (if (ok) "✔ " else "⚡ ") + label
                setTextColor(if (ok) Color.parseColor("#166534") else Color.parseColor("#9A3412"))
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                background = roundBg(
                    if (ok) Color.parseColor("#DCFCE7") else Color.parseColor("#FFEDD5"),
                    8f,
                    if (ok) Color.parseColor("#86EFAC") else Color.parseColor("#FDBA74"),
                    1f
                )
                setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                lp.marginEnd = dp(6f)
                layoutParams = lp
                setOnClickListener { onClick() }
            }
        }

        row.addView(makePermChip(if (accOk) "Chuột & Phím PC: Bật" else "Bật Chuột & Phím từ PC", accOk) {
            Toast.makeText(
                this,
                "Tìm 'LAN Link · Điều khiển từ chuột & phím PC' rồi gạt BẬT 1 lần!",
                Toast.LENGTH_LONG
            ).show()
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {}
        })

        row.addView(makePermChip(if (scrOk) "Truyền màn sang PC: Bật" else "Bật Truyền màn sang PC", scrOk) {
            try {
                startActivity(Intent(this, ScreenGrantActivity::class.java))
            } catch (_: Exception) {}
        })

        row.addView(makePermChip(if (apkOk) "Nhận cài APK từ PC: Bật" else "Cấp quyền Cài APK từ PC", apkOk) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                } catch (_: Exception) {}
            } else {
                Toast.makeText(this, "Máy đã hỗ trợ cài APK trực tiếp!", Toast.LENGTH_SHORT).show()
            }
        })

        chipScroll.addView(row)
        permBox.addView(chipScroll)
    }

    private fun makeBtn(label: String, primary: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(if (primary) Color.WHITE else Color.parseColor("#1F2937"))
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            background = if (primary) {
                roundBg(Color.parseColor("#1F6FEB"), 9f)
            } else {
                roundBg(Color.WHITE, 9f, Color.parseColor("#D0D7DE"), 1f)
            }
            setPadding(dp(14f), dp(9f), dp(14f), dp(9f))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = dp(8f)
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun scanLan(silent: Boolean) {
        if (scanning) return
        scanning = true
        if (!silent) scanStatus.text = "⏳ Đang quét nhanh mạng LAN..."
        val known = prefs.getHosts().keys.toList()
        Thread {
            val found = LanLinkProto.discoverLan(
                timeoutMs = 650,
                knownIps = known,
                onFastHit = { fastHost ->
                    mainHandler.post {
                        if (!alive) return@post
                        discoveredMap[fastHost.ip] = fastHost
                        renderList()
                    }
                }
            )
            val myIp = LanLinkProto.localIpv4()
            mainHandler.post {
                scanning = false
                if (!alive) return@post
                subHeader.text = "Máy này: ${prefs.myName}" + (if (myIp.isNotEmpty()) "  ·  $myIp" else "")
                discoveredMap.clear()
                for (d in found) {
                    discoveredMap[d.ip] = d
                    prefs.upsertHost(SavedHost(host = d.ip, name = d.name, port = d.port))
                }
                scanStatus.text = "Tìm thấy ${found.size} máy trong LAN  ·  Chạm 1 phát vào thẳng 0ms"
                renderList()
            }
        }.start()
    }

    private fun buildRows(): List<DeviceRow> {
        val saved = prefs.getHosts()
        val allKeys = LinkedHashSet<String>()
        allKeys.addAll(discoveredMap.keys)
        allKeys.addAll(saved.keys)
        val rows = ArrayList<DeviceRow>()
        for (k in allKeys) {
            val d = discoveredMap[k]
            val s = saved[k]
            val isInet = LanLinkProto.isRelayHost(k) || (!k.startsWith("192.168.") && !k.startsWith("10.") && !k.startsWith("172.") && !k.startsWith("100."))
            rows.add(
                DeviceRow(
                    host = k,
                    name = d?.name ?: s?.name ?: k,
                    port = d?.port ?: s?.port ?: LanLinkProto.PORT,
                    online = d != null,
                    pingMs = d?.pingMs,
                    isInternet = isInet,
                    mac = s?.mac ?: ""
                )
            )
        }
        // Ưu tiên máy đang Online + máy vừa kết nối gần nhất lên đầu danh sách ("càng dùng càng nhanh")
        return rows.sortedWith(
            compareByDescending<DeviceRow> { it.online }
                .thenByDescending { saved[it.host]?.lastUsed ?: 0L }
                .thenBy { it.name.lowercase() }
        )
    }

    private fun onDualButtonClicked() {
        val rows = buildRows()
        if (rows.size < 2) {
            Toast.makeText(
                this,
                "Cần ít nhất 2 máy trong danh sách để Chia đôi màn hình (bấm '+ Thêm máy' hoặc mở LAN Link trên máy thứ 2)!",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        // Nếu danh sách có đúng 2 máy -> vào thẳng Chia đôi cả 2 máy ngay lập tức 0ms!
        if (rows.size == 2 && !dualSelectMode) {
            openDualControl(rows[0], rows[1])
            return
        }
        dualSelectMode = !dualSelectMode
        dualFirstHost = null
        updateDualBtnStyle()
        renderList()
    }

    private fun updateDualBtnStyle() {
        if (!::dualBtn.isInitialized) return
        if (dualSelectMode) {
            dualBtn.text = "✕ Hủy chọn đôi"
            dualBtn.background = roundBg(Color.parseColor("#0284C7"), 9f)
            dualBtn.setTextColor(Color.WHITE)
        } else {
            dualBtn.text = "◫ Chia đôi 2 máy"
            dualBtn.background = roundBg(Color.parseColor("#E0F2FE"), 9f, Color.parseColor("#38BDF8"), 1f)
            dualBtn.setTextColor(Color.parseColor("#0369A1"))
        }
    }

    private fun renderList() {
        listBox.removeAllViews()
        val rows = buildRows()
        if (rows.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Chưa thấy máy tính nào.\n\n• Hãy mở LAN Link 2.2 trên PC chung Wi-Fi\n• Hoặc bấm '+ Thêm máy' để nhập IP (vd 192.168.1.4) hay ID 9 số."
                setTextColor(Color.parseColor("#6E7785"))
                textSize = 14f
                setPadding(dp(12f), dp(24f), dp(12f), dp(12f))
            }
            listBox.addView(empty)
            return
        }

        val rowByHost = rows.associateBy { it.host }

        // Hiển thị thanh mở nhanh cặp 2 máy vừa dùng (1 chạm vào thẳng màn hình chia đôi 12.7")
        val lastPair = prefs.getLastDualPair()
        if (lastPair != null) {
            val r1 = rowByHost[lastPair.first]
            val r2 = rowByHost[lastPair.second]
            if (r1 != null && r2 != null) {
                val pairBanner = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundBg(Color.parseColor("#EFF6FF"), 11f, Color.parseColor("#93C5FD"), 1f)
                    setPadding(dp(13f), dp(10f), dp(13f), dp(10f))
                    val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    lp.bottomMargin = dp(9f)
                    layoutParams = lp
                    setOnClickListener { openDualControl(r1, r2) }
                }
                val pairInfo = TextView(this).apply {
                    text = "◫  Mở nhanh Chia đôi 12.7\":  ${r1.name}  |  ${r2.name}"
                    setTextColor(Color.parseColor("#1E3A8A"))
                    textSize = 13.5f
                    setTypeface(typeface, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val goTag = TextView(this).apply {
                    text = "Vào ngay ➔"
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    background = roundBg(Color.parseColor("#1F6FEB"), 7f)
                    setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
                }
                pairBanner.addView(pairInfo)
                pairBanner.addView(goTag)
                listBox.addView(pairBanner)
            }
        }

        if (dualSelectMode) {
            val firstRow = dualFirstHost?.let { rowByHost[it] }
            val stepHint = TextView(this).apply {
                text = if (firstRow == null) {
                    "👆 Bước 1/2: Chạm chọn Máy số [1] bên dưới..."
                } else {
                    "👆 Bước 2/2: Đã chọn [1] ${firstRow.name}  ➔  Chạm chọn tiếp Máy số [2]!"
                }
                setTextColor(Color.parseColor("#0369A1"))
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                background = roundBg(Color.parseColor("#E0F2FE"), 10f, Color.parseColor("#38BDF8"), 1f)
                setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                lp.bottomMargin = dp(9f)
                layoutParams = lp
            }
            listBox.addView(stepHint)
        }

        for (row in rows) {
            val isPickedFirst = dualSelectMode && (row.host == dualFirstHost)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = if (isPickedFirst) {
                    roundBg(Color.parseColor("#E0F2FE"), 12f, Color.parseColor("#0284C7"), 2f)
                } else {
                    roundBg(Color.WHITE, 12f, Color.parseColor("#E2E8F0"), 1f)
                }
                setPadding(dp(14f), dp(13f), dp(14f), dp(13f))
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                lp.bottomMargin = dp(9f)
                layoutParams = lp
                setOnClickListener {
                    if (dualSelectMode) {
                        val fHost = dualFirstHost
                        if (fHost == null) {
                            dualFirstHost = row.host
                            renderList()
                        } else if (fHost == row.host) {
                            dualFirstHost = null
                            renderList()
                        } else {
                            val first = rowByHost[fHost]
                            dualSelectMode = false
                            dualFirstHost = null
                            updateDualBtnStyle()
                            renderList()
                            if (first != null) {
                                openDualControl(first, row)
                            }
                        }
                    } else {
                        openControl(row, viewOnly = false)
                    }
                }
                setOnLongClickListener {
                    showDeviceMenu(row)
                    true
                }
            }

            // Chấm tròn xanh / đỏ báo trạng thái máy
            val dot = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(
                        when {
                            row.online -> Color.parseColor("#00C853")
                            row.isInternet -> Color.parseColor("#0B7A75")
                            else -> Color.parseColor("#EF5350")
                        }
                    )
                }
                val lp = LinearLayout.LayoutParams(dp(11f), dp(11f))
                lp.marginEnd = dp(12f)
                layoutParams = lp
            }
            card.addView(dot)

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val nameTv = TextView(this).apply {
                text = (if (isPickedFirst) "[Máy 1]  " else "") + row.name
                setTextColor(if (isPickedFirst) Color.parseColor("#0369A1") else Color.parseColor("#111827"))
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
            }
            infoCol.addView(nameTv)

            val dispHost = if (LanLinkProto.isRelayHost(row.host)) "ID ${LanLinkProto.fmtId(row.host.drop(1))}" else row.host
            val statusPart = when {
                row.online && row.pingMs != null -> "Online · ${row.pingMs} ms"
                row.isInternet -> "Qua Internet"
                else -> "Chạm để kết nối"
            }
            val subTv = TextView(this).apply {
                text = "$dispHost  ·  $statusPart"
                setTextColor(if (row.online) Color.parseColor("#15803D") else Color.parseColor("#6B7280"))
                textSize = 13f
                setPadding(0, dp(2f), 0, 0)
            }
            infoCol.addView(subTv)
            card.addView(infoCol)

            // Nút ghép đôi nhanh ngay trên từng thẻ máy khi có từ 2 máy trở lên
            if (!dualSelectMode && rows.size >= 2) {
                val splitQuickBtn = TextView(this).apply {
                    text = "◫"
                    setTextColor(Color.parseColor("#0369A1"))
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    background = roundBg(Color.parseColor("#E0F2FE"), 8f, Color.parseColor("#BAE6FD"), 1f)
                    setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
                    val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    lp.marginEnd = dp(4f)
                    layoutParams = lp
                    setOnClickListener { quickSplitFromRow(row, rows) }
                }
                card.addView(splitQuickBtn)
            }

            val moreBtn = TextView(this).apply {
                text = "⋯"
                setTextColor(Color.parseColor("#374151"))
                textSize = 20f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(10f), dp(4f), dp(6f), dp(4f))
                setOnClickListener { showDeviceMenu(row) }
            }
            card.addView(moreBtn)

            listBox.addView(card)
        }
    }

    private fun quickSplitFromRow(first: DeviceRow, allRows: List<DeviceRow>) {
        val others = allRows.filter { it.host != first.host }
        if (others.isEmpty()) {
            Toast.makeText(this, "Chưa có máy thứ 2 để chia đôi màn hình!", Toast.LENGTH_SHORT).show()
            return
        }
        if (others.size == 1) {
            openDualControl(first, others[0])
            return
        }
        val labels = others.map { r ->
            val disp = if (LanLinkProto.isRelayHost(r.host)) "ID ${LanLinkProto.fmtId(r.host.drop(1))}" else r.host
            "🖥  ${r.name}  ($disp)" + (if (r.online) "  · Online" else "")
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("◫ Ghép '${first.name}' cùng máy thứ 2:")
            .setItems(labels) { _, idx ->
                openDualControl(first, others[idx])
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun showDeviceMenu(row: DeviceRow) {
        val disp = if (LanLinkProto.isRelayHost(row.host)) "ID ${LanLinkProto.fmtId(row.host.drop(1))}" else row.host
        val items = arrayOf(
            "🖥  Điều khiển màn hình (60 FPS)",
            "◫  Chia đôi màn 12.7\" cùng máy khác...",
            "👁  Chỉ xem màn hình",
            "📁  Duyệt & tải file máy tính",
            "⚡  Gửi file nhanh vào Hộp thư đến",
            "💬  Nhắn tin lên màn hình PC",
            "⏻  Nguồn (Khóa / Ngủ / Tắt máy...)",
            "🔌  Bật máy từ xa (Wake-on-LAN)",
            "🔑  Đặt / đổi mật khẩu đã lưu",
            "🗑  Quên máy này"
        )
        AlertDialog.Builder(this)
            .setTitle("${row.name} ($disp)")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> openControl(row, viewOnly = false)
                    1 -> quickSplitFromRow(row, buildRows())
                    2 -> openControl(row, viewOnly = true)
                    3 -> openFiles(row)
                    4 -> {
                        pendingQuickUploadTarget = row
                        quickFilePicker.launch(arrayOf("*/*"))
                    }
                    5 -> showSendMessageDialog(row)
                    6 -> showPowerMenu(row)
                    7 -> triggerWakeOnLan(row)
                    8 -> askPasswordAndSave(row) {}
                    9 -> {
                        prefs.removeHost(row.host)
                        discoveredMap.remove(row.host)
                        renderList()
                    }
                }
            }
            .show()
    }

    private fun withVerifiedConn(row: DeviceRow, onReady: (SavedHost, JSONObject) -> Unit) {
        val saved = prefs.getHosts()[row.host] ?: SavedHost(host = row.host, name = row.name, port = row.port)
        if (row.isInternet && saved.password.isEmpty()) {
            askPasswordAndSave(row) { withVerifiedConn(row, onReady) }
            return
        }
        Thread {
            try {
                val c = LanClient(
                    host = saved.host,
                    port = saved.port,
                    password = saved.password,
                    myName = prefs.myName,
                    relayAddr = prefs.relayAddr,
                    relayKey = prefs.relayKey
                ).connect(6000)
                val info = c.request("info")
                c.close()
                saved.name = info.optString("name", saved.name)
                val mac = info.optString("mac", "")
                if (mac.isNotEmpty()) saved.mac = mac
                saved.sep = info.optString("sep", saved.sep)
                saved.lastUsed = System.currentTimeMillis()
                prefs.upsertHost(saved)
                mainHandler.post {
                    renderList()
                    onReady(saved, info)
                }
            } catch (ae: AuthException) {
                mainHandler.post {
                    askPasswordAndSave(row) { withVerifiedConn(row, onReady) }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    Toast.makeText(this, "Không kết nối được ${row.host}: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun openControl(row: DeviceRow, viewOnly: Boolean) {
        val saved = prefs.getHosts()[row.host] ?: SavedHost(host = row.host, name = row.name, port = row.port)
        // Vào thẳng 0ms (không tạo kết nối phụ tranh chấp băng thông; MAC & tên máy được trả thẳng trong gói bắt tay màn hình!)
        if (!row.isInternet || saved.password.isNotEmpty()) {
            saved.lastUsed = System.currentTimeMillis()
            prefs.upsertHost(saved)
            startActivity(Intent(this, ScreenActivity::class.java).apply {
                putExtra("host", saved.host)
                putExtra("port", saved.port)
                putExtra("password", saved.password)
                putExtra("name", row.name)
                putExtra("view_only", viewOnly)
            })
            return
        }
        withVerifiedConn(row) { s, _ ->
            startActivity(Intent(this, ScreenActivity::class.java).apply {
                putExtra("host", s.host)
                putExtra("port", s.port)
                putExtra("password", s.password)
                putExtra("name", s.name)
                putExtra("view_only", viewOnly)
            })
        }
    }

    private fun openDualControl(row1: DeviceRow, row2: DeviceRow) {
        val s1 = prefs.getHosts()[row1.host] ?: SavedHost(host = row1.host, name = row1.name, port = row1.port)
        val s2 = prefs.getHosts()[row2.host] ?: SavedHost(host = row2.host, name = row2.name, port = row2.port)
        if (row1.isInternet && s1.password.isEmpty()) {
            askPasswordAndSave(row1) { openDualControl(row1, row2) }
            return
        }
        if (row2.isInternet && s2.password.isEmpty()) {
            askPasswordAndSave(row2) { openDualControl(row1, row2) }
            return
        }
        val now = System.currentTimeMillis()
        s1.lastUsed = now
        s2.lastUsed = now - 1
        prefs.upsertHost(s1)
        prefs.upsertHost(s2)
        prefs.setLastDualPair(s1.host, s2.host)
        startActivity(Intent(this, ScreenActivity::class.java).apply {
            putExtra("host", s1.host)
            putExtra("port", s1.port)
            putExtra("password", s1.password)
            putExtra("name", row1.name)
            putExtra("view_only", false)
            putExtra("host2", s2.host)
            putExtra("port2", s2.port)
            putExtra("password2", s2.password)
            putExtra("name2", row2.name)
            putExtra("view_only2", false)
        })
    }

    private fun openFiles(row: DeviceRow) {
        withVerifiedConn(row) { saved, info ->
            startActivity(Intent(this, FileBrowserActivity::class.java).apply {
                putExtra("host", saved.host)
                putExtra("port", saved.port)
                putExtra("password", saved.password)
                putExtra("name", saved.name)
                putExtra("sep", info.optString("sep", "\\"))
            })
        }
    }

    private fun askPasswordAndSave(row: DeviceRow, afterSave: () -> Unit) {
        val inp = EditText(this).apply {
            hint = "Nhập mật khẩu hiện trên cửa sổ LAN Link PC"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(prefs.getHosts()[row.host]?.password ?: "")
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(12f), dp(20f), dp(4f))
            addView(inp)
        }
        AlertDialog.Builder(this)
            .setTitle("Mật khẩu của ${row.name}")
            .setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                val saved = prefs.getHosts()[row.host] ?: SavedHost(host = row.host, name = row.name, port = row.port)
                saved.password = inp.text.toString().trim()
                prefs.upsertHost(saved)
                afterSave()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun showAddDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(12f), dp(20f), dp(4f))
        }
        val addrEd = EditText(this).apply {
            hint = "IP (vd 192.168.1.4), tên miền hoặc ID 9 số"
        }
        val pwEd = EditText(this).apply {
            hint = "Mật khẩu (trong LAN để trống được)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val nameEd = EditText(this).apply {
            hint = "Tên gợi nhớ (tùy chọn)"
        }
        box.addView(addrEd)
        box.addView(pwEd)
        box.addView(nameEd)

        AlertDialog.Builder(this)
            .setTitle("+ Thêm máy tính")
            .setView(box)
            .setPositiveButton("Kết nối & Lưu") { _, _ ->
                val raw = addrEd.text.toString().trim()
                if (raw.isEmpty()) return@setPositiveButton
                val (h, p) = LanLinkProto.parseAddr(raw, LanLinkProto.PORT)
                val label = nameEd.text.toString().trim().ifEmpty {
                    if (LanLinkProto.isRelayHost(h)) "ID ${LanLinkProto.fmtId(h.drop(1))}" else h
                }
                val sh = SavedHost(host = h, name = label, port = p, password = pwEd.text.toString().trim())
                prefs.upsertHost(sh)
                renderList()
                openControl(
                    DeviceRow(h, label, p, false, null, LanLinkProto.isRelayHost(h), ""),
                    viewOnly = false
                )
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun showSettingsDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(12f), dp(20f), dp(4f))
        }
        val myNameEd = EditText(this).apply {
            hint = "Tên điện thoại này"
            setText(prefs.myName)
        }
        val relayEd = EditText(this).apply {
            hint = "Máy chủ trung gian (vd vps.supermanh.com:50507)"
            setText(prefs.relayAddr)
        }
        val relayKeyEd = EditText(this).apply {
            hint = "Khóa máy chủ trung gian (nếu có)"
            setText(prefs.relayKey)
        }
        box.addView(TextView(this).apply { text = "Tên điện thoại hiển thị trên PC:" })
        box.addView(myNameEd)
        box.addView(TextView(this).apply {
            text = "Máy chủ trung gian (khi dùng ID 9 số qua Internet):"
            setPadding(0, dp(10f), 0, 0)
        })
        box.addView(relayEd)
        box.addView(relayKeyEd)

        AlertDialog.Builder(this)
            .setTitle("⚙ Cài đặt LAN Link")
            .setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                prefs.myName = myNameEd.text.toString().trim().ifEmpty { "Android" }
                prefs.relayAddr = relayEd.text.toString().trim()
                prefs.relayKey = relayKeyEd.text.toString().trim()
                subHeader.text = "Máy này: ${prefs.myName}  ·  ${LanLinkProto.localIpv4()}"
                Toast.makeText(this, "Đã lưu cài đặt", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun showSendMessageDialog(row: DeviceRow) {
        val ed = EditText(this).apply { hint = "Nhập nội dung tin nhắn..." }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(12f), dp(20f), dp(4f))
            addView(ed)
        }
        AlertDialog.Builder(this)
            .setTitle("💬 Nhắn tin tới ${row.name}")
            .setView(box)
            .setPositiveButton("Gửi") { _, _ ->
                val txt = ed.text.toString().trim()
                if (txt.isEmpty()) return@setPositiveButton
                withVerifiedConn(row) { saved, _ ->
                    Thread {
                        try {
                            val c = LanClient(saved.host, saved.port, saved.password, prefs.myName, prefs.relayAddr, prefs.relayKey).connect()
                            c.request("msg") { put("text", txt) }
                            c.close()
                            mainHandler.post { Toast.makeText(this, "✔ Đã gửi tin nhắn", Toast.LENGTH_SHORT).show() }
                        } catch (e: Exception) {
                            mainHandler.post { Toast.makeText(this, "Lỗi: ${e.message}", Toast.LENGTH_LONG).show() }
                        }
                    }.start()
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun showPowerMenu(row: DeviceRow) {
        val acts = listOf(
            "🔒 Khóa màn hình" to "lock",
            "🌙 Ngủ (Sleep)" to "sleep",
            "🔄 Khởi động lại (sau 10 giây)" to "restart",
            "⏻ Tắt máy (sau 10 giây)" to "shutdown",
            "🚪 Đăng xuất" to "logoff",
            "↩ Hủy lệnh tắt / khởi động lại" to "cancel"
        )
        AlertDialog.Builder(this)
            .setTitle("⏻ Lệnh nguồn · ${row.name}")
            .setItems(acts.map { it.first }.toTypedArray()) { _, idx ->
                val code = acts[idx].second
                withVerifiedConn(row) { saved, _ ->
                    Thread {
                        try {
                            val c = LanClient(saved.host, saved.port, saved.password, prefs.myName, prefs.relayAddr, prefs.relayKey).connect()
                            c.request("power") { put("action", code) }
                            c.close()
                            mainHandler.post { Toast.makeText(this, "✔ Đã gửi lệnh: ${acts[idx].first}", Toast.LENGTH_SHORT).show() }
                        } catch (e: Exception) {
                            mainHandler.post { Toast.makeText(this, "Lỗi: ${e.message}", Toast.LENGTH_LONG).show() }
                        }
                    }.start()
                }
            }
            .show()
    }

    private fun triggerWakeOnLan(row: DeviceRow) {
        val saved = prefs.getHosts()[row.host]
        val mac = saved?.mac ?: ""
        if (mac.isEmpty()) {
            Toast.makeText(this, "Chưa có địa chỉ MAC của máy này (kết nối vào máy 1 lần lúc đang bật để tự nhớ MAC)", Toast.LENGTH_LONG).show()
            return
        }
        Thread {
            try {
                LanLinkProto.wakeOnLan(mac)
                mainHandler.post { Toast.makeText(this, "⚡ Đã gửi gói Wake-on-LAN tới $mac", Toast.LENGTH_SHORT).show() }
            } catch (e: Exception) {
                mainHandler.post { Toast.makeText(this, "Lỗi WoL: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun queryUriMeta(uri: Uri): Pair<String, Long> {
        var name = "file_${System.currentTimeMillis()}"
        var size = 0L
        contentResolver.query(uri, null, null, null, null)?.use { cur ->
            if (cur.moveToFirst()) {
                val ni = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = cur.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0 && !cur.isNull(ni)) name = cur.getString(ni)
                if (si >= 0 && !cur.isNull(si)) size = cur.getLong(si)
            }
        }
        return Pair(name, size)
    }

    private fun uploadUrisToInbox(row: DeviceRow, uris: List<Uri>) {
        withVerifiedConn(row) { saved, info ->
            val sep = info.optString("sep", "\\")
            val progressTv = TextView(this).apply {
                text = "Đang chuẩn bị gửi ${uris.size} file..."
                setPadding(dp(20f), dp(18f), dp(20f), dp(18f))
            }
            val dlg = AlertDialog.Builder(this)
                .setTitle("⚡ Đang gửi tới ${saved.name}")
                .setView(progressTv)
                .setCancelable(false)
                .create()
            dlg.show()

            Thread {
                var totalBytes = 0L
                val t0 = System.currentTimeMillis()
                try {
                    val c = LanClient(saved.host, saved.port, saved.password, prefs.myName, prefs.relayAddr, prefs.relayKey).connect()
                    val inbox = c.request("inbox").getString("path")
                    for ((i, u) in uris.withIndex()) {
                        val (fname, fsize) = queryUriMeta(u)
                        val rpath = if (inbox.endsWith(sep)) inbox + fname else inbox + sep + fname
                        contentResolver.openInputStream(u)?.use { ins ->
                            c.uploadStream(ins, fsize, System.currentTimeMillis() / 1000.0, rpath) { done, tot ->
                                val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                                val sp = (totalBytes + done) * 1000L / dt
                                mainHandler.post {
                                    progressTv.text = "File ${i + 1}/${uris.size}: $fname\n${LanLinkProto.fmtSize(done)} / ${LanLinkProto.fmtSize(tot)}  ·  ↑ ${LanLinkProto.fmtSize(sp)}/s"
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
                        Toast.makeText(this, "✔ Đã gửi ${uris.size} file vào Hộp thư đến của ${saved.name}", Toast.LENGTH_LONG).show()
                    }
                } catch (e: Exception) {
                    mainHandler.post {
                        dlg.dismiss()
                        Toast.makeText(this, "Lỗi gửi file: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }
    }

    override fun onDestroy() {
        alive = false
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
