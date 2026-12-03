package com.supermanh.lanlink

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Màn hình điều khiển 1 máy hoặc Chia đôi 2 máy song song (60–144Hz) tối ưu cho máy tính bảng 12.7":
 *  - Chạy đồng thời 2 luồng máy tính độc lập (Trái | Phải hoặc Trên / Dưới), kéo thanh chia tỉ lệ 25%..75%, nhấp đúp về 50:50
 *  - Chuột rời 1000Hz đi xuyên qua vạch chia sang máy bên cạnh như 2 màn hình thật (hoặc bấm Ctrl+Alt+Tab chuyển nhanh KVM)
 *  - Chạm trực tiếp lên bên nào là điều khiển & chuyển bàn phím/cuộn sang bên đó ngay 0ms.
 */
class ScreenActivity : AppCompatActivity() {

    private lateinit var prefs: AppPrefs
    private lateinit var rootLayout: FrameLayout
    private lateinit var stageLayout: FrameLayout
    private lateinit var dividerTouchView: View
    private lateinit var dividerLineView: View
    private lateinit var dividerHandleView: View
    private lateinit var imeEdit: ImeCatcherEditText
    private lateinit var statusDot: View
    private lateinit var dotBg: GradientDrawable
    private lateinit var controlOverlay: LinearLayout
    private lateinit var dualToolbarRow: HorizontalScrollView
    private lateinit var dualRowInner: LinearLayout
    private var scrollPad: LinearLayout? = null

    private lateinit var modeBtn: TextView
    private lateinit var lockChip: TextView
    private lateinit var scrollChip: TextView
    private lateinit var addDualBtn: TextView
    private lateinit var statsTxt: TextView

    // Các nút trên thanh điều khiển Chia đôi 2 máy
    private lateinit var focus1Chip: TextView
    private lateinit var focus2Chip: TextView
    private lateinit var splitOrientChip: TextView
    private lateinit var maxSplitChip: TextView

    private val panes = ArrayList<RemoteSessionPane>(2)
    private var activeIdx: Int = 0
    private var swappedOrder: Boolean = false
    private var maximizedIdx: Int = -1 // -1 = hiện cả 2 máy, 0 hoặc 1 = tạm phóng to 1 máy giữ nền máy kia

    private var manualKeyboardPinned = false
    private var softKeyboardVisible = false
    private var hwKeyboardSeen = false
    private var tempPointerUnlocked = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val latchedMods = LinkedHashMap<Int, TextView>()

    private val activePane: RemoteSessionPane?
        get() = panes.getOrNull(activeIdx) ?: panes.firstOrNull()

    private val isDualMode: Boolean
        get() = panes.size >= 2

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        unlockHighRefreshRateDisplay()
        prefs = AppPrefs(this)
        LanServer.ensureStarted(this)

        val host1 = intent.getStringExtra("host") ?: ""
        val port1 = intent.getIntExtra("port", LanLinkProto.PORT)
        val pw1 = intent.getStringExtra("password") ?: ""
        val viewOnly1 = intent.getBooleanExtra("view_only", false)
        val name1 = intent.getStringExtra("name")?.takeIf { it.isNotBlank() }
            ?: prefs.getHosts()[host1]?.name
            ?: host1

        if (host1.isEmpty()) {
            finish()
            return
        }

        val host2 = intent.getStringExtra("host2") ?: ""
        val port2 = intent.getIntExtra("port2", LanLinkProto.PORT)
        val pw2 = intent.getStringExtra("password2") ?: ""
        val viewOnly2 = intent.getBooleanExtra("view_only2", false)
        val name2 = intent.getStringExtra("name2")?.takeIf { it.isNotBlank() }
            ?: prefs.getHosts()[host2]?.name
            ?: host2

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (controlOverlay.visibility == View.VISIBLE) {
                    setOverlayVisible(false)
                    return
                }
                if (softKeyboardVisible) {
                    showSoftKeyboard(false)
                    return
                }
                val ap = activePane
                if (prefs.isolatePeripherals && ap != null && !ap.viewOnly) {
                    ap.enqueueRaw("{\"t\":\"kd\",\"vk\":27}")
                    ap.enqueueRaw("{\"t\":\"ku\",\"vk\":27}")
                    return
                }
                finish()
            }
        })

        buildUi()
        enterImmersive()

        // Khởi chạy Máy 1 (và Máy 2 song song nếu vào chế độ Chia đôi ngay từ đầu)
        val p1 = createAndAttachPane(0, host1, port1, pw1, name1, viewOnly1)
        panes.add(p1)
        if (host2.isNotBlank() && host2 != host1) {
            val p2 = createAndAttachPane(1, host2, port2, pw2, name2, viewOnly2)
            panes.add(p2)
            prefs.setLastDualPair(host1, host2)
        }

        refreshSplitLayout()
        setActivePane(0, requestPointerLock = true)
        for (p in panes) p.start()
    }

    /**
     * Bật tần số quét cao nhất của màn hình máy tính bảng (120Hz / 144Hz trên Lenovo Xiaoxin Pad Pro 12.7).
     */
    private fun unlockHighRefreshRateDisplay() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                @Suppress("DEPRECATION")
                val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else windowManager.defaultDisplay
                val modes = disp?.supportedModes ?: return
                val cur = disp.mode ?: return
                val best = modes
                    .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                    .maxByOrNull { it.refreshRate }
                if (best != null && best.modeId != cur.modeId) {
                    val lp = window.attributes
                    lp.preferredDisplayModeId = best.modeId
                    window.attributes = lp
                }
            } catch (_: Exception) {}
        }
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

    private fun createAndAttachPane(
        slot: Int,
        host: String,
        port: Int,
        password: String,
        name: String,
        viewOnly: Boolean
    ): RemoteSessionPane {
        return RemoteSessionPane(
            context = this,
            slotIndex = slot,
            host = host,
            port = port,
            password = password,
            displayName = name,
            viewOnly = viewOnly,
            prefs = prefs
        ).apply {
            onFocusRequested = { pane ->
                val idx = panes.indexOf(pane)
                if (idx >= 0 && idx != activeIdx) {
                    setActivePane(idx, requestPointerLock = prefs.isolatePeripherals && !tempPointerUnlocked && controlOverlay.visibility != View.VISIBLE)
                }
            }
            onBadgeTapped = {
                setOverlayVisible(controlOverlay.visibility != View.VISIBLE)
            }
            onEdgeCrossToOther = { fromPane, normPos ->
                handleMouseEdgeCross(fromPane, normPos)
            }
            onRemoteImeRequest = { pane, wantShow ->
                if (pane == activePane && prefs.autoIme && !pane.viewOnly) {
                    if (wantShow && !hasPhysicalKeyboardAttached()) {
                        manualKeyboardPinned = false
                        showSoftKeyboard(true)
                    } else if (!wantShow && !manualKeyboardPinned && softKeyboardVisible) {
                        showSoftKeyboard(false)
                    }
                }
            }
            onConnectionChanged = { _, _ ->
                updateGlobalDotColor()
                refreshDualToolbarLabels()
            }
            onStatsUpdated = { _, _ ->
                updateOverlayStatsText()
            }
            onAuthFailed = { pane, msg ->
                Toast.makeText(this@ScreenActivity, "${pane.displayName}: $msg", Toast.LENGTH_LONG).show()
                if (isDualMode) {
                    closePane(pane)
                } else {
                    finish()
                }
            }
            onFatalError = { pane, err ->
                Toast.makeText(this@ScreenActivity, "${pane.displayName}: $err", Toast.LENGTH_LONG).show()
                if (isDualMode) {
                    closePane(pane)
                } else {
                    finish()
                }
            }
            stageLayout.addView(containerView, 0)
        }
    }

    private fun buildUi() {
        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(10, 12, 16))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
                    val w = r - l
                    val h = b - t
                    if (w > 0 && h > 0 && prefs.isolatePeripherals) {
                        val band = dp(48f)
                        v.systemGestureExclusionRects = listOf(
                            Rect(0, (h * 0.2f).toInt(), band, (h * 0.95f).toInt()),
                            Rect((w - band).coerceAtLeast(0), (h * 0.2f).toInt(), w, (h * 0.95f).toInt())
                        )
                    }
                }
            }
        }

        // 1. Ô bắt bàn phím ảo tiếng Việt ẩn
        imeEdit = ImeCatcherEditText(this).apply {
            alpha = 0.01f
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.TRANSPARENT)
            isCursorVisible = false
            onSendText = { txt ->
                val ap = activePane
                if (ap != null && !ap.viewOnly) {
                    ap.releaseLatchedMods { syncModifierChipsUi() }
                    ap.enqueueCmd(JSONObject().put("t", "tx").put("s", txt))
                }
            }
            onSendVk = { vk ->
                val ap = activePane
                if (ap != null && !ap.viewOnly) {
                    ap.sendKeyTapWithMods(vk) { syncModifierChipsUi() }
                }
            }
        }
        rootLayout.addView(imeEdit, FrameLayout.LayoutParams(dp(2f), dp(2f), Gravity.TOP or Gravity.START))

        // 2. Sân khấu hiển thị 1 máy hoặc Chia đôi 2 máy (có thanh kéo chia tỉ lệ mượt cho màn 12.7")
        stageLayout = object : FrameLayout(this) {
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                layoutPanesAndDivider(right - left, bottom - top)
            }
        }.apply {
            setBackgroundColor(Color.rgb(8, 10, 14))
        }
        buildSplitterHandle()
        stageLayout.addView(dividerTouchView)
        rootLayout.addView(stageLayout, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 3. Cụm NÚT CUỘN NỔI chuyên dụng (tự gửi vào máy đang Active)
        val sp = buildFloatingScrollPad(rootLayout)
        scrollPad = sp
        sp.visibility = if (prefs.showScrollPad) View.VISIBLE else View.GONE
        val spLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_VERTICAL or Gravity.END
        ).apply {
            setMargins(dp(8f), dp(48f), dp(10f), dp(24f))
        }
        rootLayout.addView(sp, spLp)

        // 4. Khung công cụ nổi bán trong suốt
        controlOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(Color.argb(214, 15, 18, 26), 14f, Color.argb(80, 255, 255, 255), 1f)
            setPadding(dp(6f), dp(5f), dp(6f), dp(5f))
            visibility = View.GONE
            elevation = dp(10f).toFloat()
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        topRow.addView(makeActionChip("⌨ Phím") {
            manualKeyboardPinned = true
            setOverlayVisible(false)
            showSoftKeyboard(true)
        })

        modeBtn = makeActionChip(if (prefs.isTouchpad) "🖱 Touchpad" else "👆 Chạm") {
            val next = !prefs.isTouchpad
            prefs.isTouchpad = next
            syncAllPanesPrefs()
            modeBtn.text = if (next) "🖱 Touchpad" else "👆 Chạm"
            Toast.makeText(
                this,
                if (next) "Chế độ Touchpad gia tốc" else "Chế độ Chạm trực tiếp",
                Toast.LENGTH_SHORT
            ).show()
        }
        topRow.addView(modeBtn)

        lockChip = makeActionChip(lockChipLabel()) {
            val next = !prefs.isolatePeripherals
            prefs.isolatePeripherals = next
            tempPointerUnlocked = false
            applyPeripheralIsolationState(showToast = true)
        }
        topRow.addView(lockChip)

        scrollChip = makeActionChip(if (prefs.showScrollPad) "⇅ Cuộn: Bật" else "⇅ Cuộn: Tắt") {
            val next = !prefs.showScrollPad
            prefs.showScrollPad = next
            scrollPad?.visibility = if (next) View.VISIBLE else View.GONE
            scrollChip.text = if (next) "⇅ Cuộn: Bật" else "⇅ Cuộn: Tắt"
        }
        topRow.addView(scrollChip)

        // Nút bật nhanh chế độ Chia đôi 2 máy ngay trong phiên
        addDualBtn = makeActionChip("◫ +Máy 2", bgColor = Color.argb(215, 14, 116, 144)) {
            showPickSecondMachineDialog()
        }
        topRow.addView(addDualBtn)

        topRow.addView(makeActionChip("⚙ Tốc độ & Hình") { showQuickSettings() })
        topRow.addView(makeActionChip("🔄") { toggleOrientation() })

        statsTxt = TextView(this).apply {
            text = "…"
            setTextColor(Color.argb(205, 210, 224, 245))
            textSize = 11f
            maxLines = 1
            setPadding(dp(6f), 0, dp(6f), 0)
        }
        topRow.addView(statsTxt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        topRow.addView(makeActionChip("Ẩn") {
            setOverlayVisible(false)
        })
        topRow.addView(makeActionChip("✕", bgColor = Color.argb(215, 185, 45, 45)) {
            releaseAllHeldInputs()
            finish()
        })
        controlOverlay.addView(topRow)

        // Hàng chuyên dụng khi đang Chia đôi 2 máy trên màn 12.7"
        dualToolbarRow = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(4f), 0, 0)
            visibility = View.GONE
        }
        dualRowInner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        focus1Chip = makeActionChip("1 · Máy 1") {
            setActivePane(0, requestPointerLock = false)
        }
        focus2Chip = makeActionChip("2 · Máy 2") {
            setActivePane(1, requestPointerLock = false)
        }
        splitOrientChip = makeActionChip(splitOrientLabel()) {
            prefs.splitVertical = !prefs.splitVertical
            maximizedIdx = -1
            refreshSplitLayout()
        }
        val swapChip = makeActionChip("⇄ Đổi chỗ") {
            swappedOrder = !swappedOrder
            refreshSplitLayout()
        }
        val resetHalfChip = makeActionChip("50:50") {
            prefs.splitRatio = 0.5f
            maximizedIdx = -1
            refreshSplitLayout()
        }
        maxSplitChip = makeActionChip("⛶ Phóng 1 máy") {
            maximizedIdx = if (maximizedIdx >= 0) -1 else activeIdx
            refreshSplitLayout()
        }
        val closeSecondChip = makeActionChip("✕ Đóng máy phụ", bgColor = Color.argb(195, 153, 27, 27)) {
            if (panes.size >= 2) {
                // Đóng máy không active (hoặc đóng Máy 2 nếu muốn giữ Máy 1)
                val targetClose = panes.getOrNull(1) ?: return@makeActionChip
                closePane(targetClose)
            }
        }
        dualRowInner.addView(focus1Chip)
        dualRowInner.addView(focus2Chip)
        dualRowInner.addView(splitOrientChip)
        dualRowInner.addView(swapChip)
        dualRowInner.addView(resetHalfChip)
        dualRowInner.addView(maxSplitChip)
        dualRowInner.addView(closeSecondChip)
        dualToolbarRow.addView(dualRowInner)
        controlOverlay.addView(dualToolbarRow)

        // Hàng phím cảm ứng nhanh (gửi vào máy đang Active)
        val keyScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(4f), 0, 0)
        }
        val keyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        keyRow.addView(makeKeyBtn("Esc", vk = 0x1B))
        keyRow.addView(makeKeyBtn("Tab", vk = 0x09))
        keyRow.addView(makeModifierBtn("Ctrl", 0x11))
        keyRow.addView(makeModifierBtn("Alt", 0x12))
        keyRow.addView(makeModifierBtn("Shift", 0x10))
        keyRow.addView(makeModifierBtn("⊞ Win", 0x5B))
        keyRow.addView(makeMouseTapBtn("🖱 Giữa", "m"))
        keyRow.addView(makeKeyBtn("PgUp", vk = 0x21, repeatable = true))
        keyRow.addView(makeKeyBtn("PgDn", vk = 0x22, repeatable = true))
        keyRow.addView(makeKeyBtn("⌫", vk = 0x08, repeatable = true))
        keyRow.addView(makeKeyBtn("↵", vk = 0x0D, repeatable = true))
        keyRow.addView(makeKeyBtn("Space", vk = 0x20, repeatable = true))
        keyRow.addView(makeKeyBtn("←", vk = 0x25, repeatable = true))
        keyRow.addView(makeKeyBtn("↑", vk = 0x26, repeatable = true))
        keyRow.addView(makeKeyBtn("↓", vk = 0x28, repeatable = true))
        keyRow.addView(makeKeyBtn("→", vk = 0x27, repeatable = true))
        keyRow.addView(makeKeyBtn("Del", vk = 0x2E, repeatable = true))
        keyRow.addView(makeComboBtn("Copy", intArrayOf(0x11, 0x43)))
        keyRow.addView(makeComboBtn("Paste", intArrayOf(0x11, 0x56)))
        keyRow.addView(makeComboBtn("Undo", intArrayOf(0x11, 0x5A)))
        keyRow.addView(makeComboBtn("Ctrl+A", intArrayOf(0x11, 0x41)))
        keyRow.addView(makeComboBtn("Alt+Tab", intArrayOf(0x12, 0x09)))
        keyRow.addView(makeComboBtn("Alt+F4", intArrayOf(0x12, 0x73)))
        keyRow.addView(makeKeyBtn("F5", vk = 0x74))
        keyScroll.addView(keyRow)
        controlOverlay.addView(keyScroll)

        val overlayLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ).apply {
            setMargins(dp(8f), dp(8f), dp(34f), 0)
        }
        rootLayout.addView(controlOverlay, overlayLp)

        // 5. Chấm tròn nổi báo kết nối tổng (Xanh = đủ máy mượt, Vàng = 1/2 máy đang nối, Đỏ = mất mạng)
        dotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#FF5252"))
            setStroke(dp(1.5f), Color.argb(195, 255, 255, 255))
        }
        statusDot = View(this).apply {
            background = dotBg
            elevation = dp(11f).toFloat()
        }
        setupDraggableDot(statusDot, rootLayout)
        val dotSize = dp(15f)
        val dotLp = FrameLayout.LayoutParams(dotSize, dotSize, Gravity.TOP or Gravity.END).apply {
            setMargins(dp(10f), dp(12f), dp(10f), dp(10f))
        }
        rootLayout.addView(statusDot, dotLp)

        setContentView(rootLayout)
    }

    /**
     * Thanh phân cách kéo thả mượt ở giữa 2 máy (kéo để chỉnh tỉ lệ 25%..75%, chạm đúp để cân 50:50).
     */
    private fun buildSplitterHandle() {
        dividerLineView = View(this).apply {
            setBackgroundColor(Color.parseColor("#1E293B"))
        }
        dividerHandleView = View(this).apply {
            background = roundBg(Color.parseColor("#64748B"), 4f)
        }
        dividerTouchView = object : FrameLayout(this) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                val w = r - l
                val h = b - t
                val verticalSplit = prefs.splitVertical
                if (!verticalSplit) {
                    val lineW = dp(5f)
                    val lx = (w - lineW) / 2
                    dividerLineView.layout(lx, 0, lx + lineW, h)
                    val hw = dp(3f)
                    val hh = dp(42f)
                    dividerHandleView.layout((w - hw) / 2, (h - hh) / 2, (w + hw) / 2, (h + hh) / 2)
                } else {
                    val lineH = dp(5f)
                    val ly = (h - lineH) / 2
                    dividerLineView.layout(0, ly, w, ly + lineH)
                    val hw = dp(42f)
                    val hh = dp(3f)
                    dividerHandleView.layout((w - hw) / 2, (h - hh) / 2, (w + hw) / 2, (h + hh) / 2)
                }
            }
        }.apply {
            visibility = View.GONE
            elevation = dp(6f).toFloat()
            addView(dividerLineView)
            addView(dividerHandleView)

            var lastTapMs = 0L
            var dragging = false
            val activeHandleBg = roundBg(Color.parseColor("#38BDF8"), 4f)
            val idleHandleBg = roundBg(Color.parseColor("#94A3B8"), 4f)
            dividerHandleView.background = idleHandleBg

            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val now = ev.eventTime
                        if (now - lastTapMs < 300L) {
                            // Nhấp đúp thanh chia -> đưa ngay về chính giữa 50:50
                            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            prefs.splitRatio = 0.5f
                            stageLayout.requestLayout()
                            lastTapMs = 0L
                            dragging = false
                            return@setOnTouchListener true
                        }
                        lastTapMs = now
                        dragging = true
                        dividerHandleView.background = activeHandleBg
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (dragging && stageLayout.width > 0 && stageLayout.height > 0) {
                            val loc = IntArray(2)
                            stageLayout.getLocationOnScreen(loc)
                            val relX = ev.rawX - loc[0]
                            val relY = ev.rawY - loc[1]
                            val rawRatio = if (!prefs.splitVertical) {
                                relX / stageLayout.width.toFloat()
                            } else {
                                relY / stageLayout.height.toFloat()
                            }
                            val snapped = if (abs(rawRatio - 0.5f) < 0.022f) 0.5f else rawRatio.coerceIn(0.25f, 0.75f)
                            if (snapped == 0.5f && prefs.splitRatio != 0.5f) {
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            if (abs(snapped - prefs.splitRatio) > 0.003f) {
                                prefs.splitRatio = snapped
                                stageLayout.requestLayout()
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                        dividerHandleView.background = idleHandleBg
                        if (prefs.isolatePeripherals && !tempPointerUnlocked && controlOverlay.visibility != View.VISIBLE) {
                            activePane?.canvasView?.requestHwPointerLock()
                        }
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun layoutPanesAndDivider(totalW: Int, totalH: Int) {
        if (totalW <= 0 || totalH <= 0 || panes.isEmpty()) return

        if (panes.size == 1) {
            dividerTouchView.visibility = View.GONE
            val p0 = panes[0].containerView
            p0.visibility = View.VISIBLE
            p0.measure(
                View.MeasureSpec.makeMeasureSpec(totalW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(totalH, View.MeasureSpec.EXACTLY)
            )
            p0.layout(0, 0, totalW, totalH)
            return
        }

        // Đang có 2 máy: kiểm tra nếu người dùng đang bật "Tạm phóng to 1 máy"
        if (maximizedIdx in 0..1) {
            dividerTouchView.visibility = View.GONE
            for (i in panes.indices) {
                val cv = panes[i].containerView
                if (i == maximizedIdx) {
                    cv.visibility = View.VISIBLE
                    cv.measure(
                        View.MeasureSpec.makeMeasureSpec(totalW, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(totalH, View.MeasureSpec.EXACTLY)
                    )
                    cv.layout(0, 0, totalW, totalH)
                } else {
                    cv.visibility = View.INVISIBLE
                    cv.layout(0, 0, 1, 1)
                }
            }
            return
        }

        // Chia đôi 2 máy trực tiếp trên màn hình 12.7"
        val firstPane = if (!swappedOrder) panes[0] else panes[1]
        val secondPane = if (!swappedOrder) panes[1] else panes[0]
        firstPane.containerView.visibility = View.VISIBLE
        secondPane.containerView.visibility = View.VISIBLE
        dividerTouchView.visibility = View.VISIBLE

        val ratio = prefs.splitRatio.coerceIn(0.25f, 0.75f)
        val visualGap = dp(5f)
        val touchZone = dp(26f)

        if (!prefs.splitVertical) {
            // Chia Trái | Phải
            val w1 = ((totalW - visualGap) * ratio).toInt().coerceIn(dp(120f), totalW - dp(120f))
            val w2 = (totalW - visualGap - w1).coerceAtLeast(dp(120f))
            firstPane.containerView.measure(
                View.MeasureSpec.makeMeasureSpec(w1, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(totalH, View.MeasureSpec.EXACTLY)
            )
            firstPane.containerView.layout(0, 0, w1, totalH)

            val x2 = w1 + visualGap
            secondPane.containerView.measure(
                View.MeasureSpec.makeMeasureSpec(w2, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(totalH, View.MeasureSpec.EXACTLY)
            )
            secondPane.containerView.layout(x2, 0, totalW, totalH)

            val cx = w1 + visualGap / 2
            dividerTouchView.measure(
                View.MeasureSpec.makeMeasureSpec(touchZone, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(totalH, View.MeasureSpec.EXACTLY)
            )
            dividerTouchView.layout(cx - touchZone / 2, 0, cx + touchZone / 2, totalH)
        } else {
            // Chia Trên / Dưới
            val h1 = ((totalH - visualGap) * ratio).toInt().coerceIn(dp(100f), totalH - dp(100f))
            val h2 = (totalH - visualGap - h1).coerceAtLeast(dp(100f))
            firstPane.containerView.measure(
                View.MeasureSpec.makeMeasureSpec(totalW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h1, View.MeasureSpec.EXACTLY)
            )
            firstPane.containerView.layout(0, 0, totalW, h1)

            val y2 = h1 + visualGap
            secondPane.containerView.measure(
                View.MeasureSpec.makeMeasureSpec(totalW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h2, View.MeasureSpec.EXACTLY)
            )
            secondPane.containerView.layout(0, y2, totalW, totalH)

            val cy = h1 + visualGap / 2
            dividerTouchView.measure(
                View.MeasureSpec.makeMeasureSpec(totalW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(touchZone, View.MeasureSpec.EXACTLY)
            )
            dividerTouchView.layout(0, cy - touchZone / 2, totalW, cy + touchZone / 2)
        }
        dividerTouchView.bringToFront()
    }

    private fun refreshSplitLayout() {
        val dual = isDualMode
        addDualBtn.visibility = if (dual) View.GONE else View.VISIBLE
        dualToolbarRow.visibility = if (dual) View.VISIBLE else View.GONE
        dividerTouchView.visibility = if (dual && maximizedIdx < 0) View.VISIBLE else View.GONE
        updatePaneDecorsAndIsolation()
        refreshDualToolbarLabels()
        stageLayout.requestLayout()
    }

    private fun splitOrientLabel(): String {
        return if (!prefs.splitVertical) "◫ Chia: Trái | Phải" else "⊟ Chia: Trên / Dưới"
    }

    private fun refreshDualToolbarLabels() {
        if (!isDualMode) return
        val p0 = panes[0]
        val p1 = panes[1]
        val active0 = (activeIdx == 0)
        focus1Chip.text = (if (active0) "● " else "○ ") + "1: ${p0.displayName}"
        focus1Chip.background = roundBg(
            if (active0) Color.parseColor("#0284C7") else Color.argb(175, 42, 48, 62),
            8f,
            if (active0) Color.WHITE else 0,
            if (active0) 1f else 0f
        )
        focus2Chip.text = (if (!active0) "● " else "○ ") + "2: ${p1.displayName}"
        focus2Chip.background = roundBg(
            if (!active0) Color.parseColor("#0284C7") else Color.argb(175, 42, 48, 62),
            8f,
            if (!active0) Color.WHITE else 0,
            if (!active0) 1f else 0f
        )
        splitOrientChip.text = splitOrientLabel()
        maxSplitChip.text = if (maximizedIdx >= 0) "⊞ Hiện cả 2 máy" else "⛶ Phóng 1 máy"
        updateOverlayStatsText()
    }

    private fun updateOverlayStatsText() {
        if (controlOverlay.visibility != View.VISIBLE) return
        statsTxt.text = if (!isDualMode) {
            activePane?.latestStatsText ?: "…"
        } else {
            val s1 = panes.getOrNull(0)?.latestStatsText?.substringBefore(" · 🔒") ?: "…"
            val s2 = panes.getOrNull(1)?.latestStatsText?.substringBefore(" · 🔒") ?: "…"
            "[1] $s1   |   [2] $s2"
        }
    }

    private fun updateGlobalDotColor() {
        if (panes.isEmpty()) return
        val onlineCount = panes.count { it.connected.get() }
        val color = when {
            onlineCount == panes.size -> Color.parseColor("#00E676")
            onlineCount > 0 -> Color.parseColor("#FFB300")
            else -> Color.parseColor("#FF5252")
        }
        dotBg.setColor(color)
    }

    private fun setActivePane(newIdx: Int, requestPointerLock: Boolean) {
        if (panes.isEmpty()) return
        val clamped = newIdx.coerceIn(0, panes.lastIndex)
        if (clamped != activeIdx) {
            panes.getOrNull(activeIdx)?.let { prev ->
                prev.releaseHwKeysOnly()
                prev.canvasView.releaseHwPointerLock()
            }
            activeIdx = clamped
            if (maximizedIdx >= 0) {
                maximizedIdx = activeIdx
                stageLayout.requestLayout()
            }
        }
        syncModifierChipsUi()
        updatePaneDecorsAndIsolation()
        refreshDualToolbarLabels()
        val ap = activePane ?: return
        if (!softKeyboardVisible) {
            ap.canvasView.requestFocus()
        }
        if (requestPointerLock && prefs.isolatePeripherals && !tempPointerUnlocked && controlOverlay.visibility != View.VISIBLE && !softKeyboardVisible) {
            ap.canvasView.requestHwPointerLock()
        }
    }

    /**
     * Xử lý kéo chuột rời 1000Hz đi xuyên qua vạch chia sang máy bên cạnh như Dual-Monitor thực thụ.
     */
    private fun handleMouseEdgeCross(fromPane: RemoteSessionPane, normPos: Float) {
        if (!isDualMode || maximizedIdx >= 0) return
        val otherIdx = if (panes.indexOf(fromPane) == 0) 1 else 0
        val toPane = panes.getOrNull(otherIdx) ?: return
        val firstPane = if (!swappedOrder) panes[0] else panes[1]
        // Nếu từ máy bên Trái/Trên bay sang máy bên Phải/Dưới -> đáp vào mép Trái/Trên (-1) của máy đích
        val entryEdgeDir = if (fromPane === firstPane) -1 else +1
        mainHandler.post {
            setActivePane(otherIdx, requestPointerLock = true)
            toPane.canvasView.placeCursorFromEdgeCross(entryEdgeDir, prefs.splitVertical, normPos)
        }
    }

    private fun updatePaneDecorsAndIsolation() {
        val dual = isDualMode
        val allowLock = prefs.isolatePeripherals && !tempPointerUnlocked && controlOverlay.visibility != View.VISIBLE && !softKeyboardVisible
        val allowCross = dual && maximizedIdx < 0 && prefs.edgeCrossMouse
        val firstPane = if (!swappedOrder) panes.getOrNull(0) else panes.getOrNull(1)

        for (i in panes.indices) {
            val p = panes[i]
            val isAct = (i == activeIdx)
            val neighborDir = if (!dual || maximizedIdx >= 0) {
                0
            } else if (p === firstPane) {
                +1 // Máy kia nằm bên Phải (hoặc bên Dưới)
            } else {
                -1 // Máy kia nằm bên Trái (hoặc bên Trên)
            }
            p.updateDualDecor(
                isDualMode = dual,
                isActive = isAct,
                neighborDir = neighborDir,
                splitVertical = prefs.splitVertical,
                allowEdgeCross = allowCross
            )
            p.syncPrefsToCanvas(isolateLocked = allowLock)
            if (!isAct || !allowLock) {
                p.canvasView.releaseHwPointerLock()
            }
        }
    }

    private fun syncAllPanesPrefs() {
        val allowLock = prefs.isolatePeripherals && !tempPointerUnlocked && controlOverlay.visibility != View.VISIBLE && !softKeyboardVisible
        for (p in panes) {
            p.syncPrefsToCanvas(isolateLocked = allowLock)
        }
    }

    /**
     * Thêm máy thứ 2 ngay khi đang điều khiển Máy 1 (không ngắt luồng Máy 1).
     */
    private fun showPickSecondMachineDialog() {
        if (isDualMode) return
        canvasViewReleaseAllLocks()
        val curHost = panes.firstOrNull()?.host ?: ""
        val savedMap = prefs.getHosts()
        val candidates = savedMap.values
            .filter { it.host != curHost }
            .sortedByDescending { it.lastUsed }

        val labels = ArrayList<String>()
        for (c in candidates) {
            val disp = if (LanLinkProto.isRelayHost(c.host)) "ID ${LanLinkProto.fmtId(c.host.drop(1))}" else c.host
            labels.add("🖥  ${c.name}  ($disp)")
        }
        labels.add("➕  Nhập IP hoặc ID máy thứ 2 mới...")

        AlertDialog.Builder(this)
            .setTitle("◫ Chọn máy thứ 2 để Chia đôi màn 12.7\"")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < candidates.size) {
                    val picked = candidates[which]
                    attachSecondMachine(picked.host, picked.port, picked.password, picked.name, viewOnly = false)
                } else {
                    showManualSecondHostDialog()
                }
            }
            .setNegativeButton("Hủy") { _, _ -> restorePointerLockIfNeeded() }
            .show()
    }

    private fun showManualSecondHostDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(12f), dp(20f), dp(4f))
        }
        val addrEd = EditText(this).apply { hint = "IP máy 2 (vd 192.168.1.5) hoặc ID 9 số" }
        val pwEd = EditText(this).apply {
            hint = "Mật khẩu (trong LAN để trống được)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        box.addView(addrEd)
        box.addView(pwEd)
        AlertDialog.Builder(this)
            .setTitle("➕ Kết nối thêm Máy thứ 2")
            .setView(box)
            .setPositiveButton("Ghép đôi ngay") { _, _ ->
                val raw = addrEd.text.toString().trim()
                if (raw.isNotEmpty()) {
                    val (h, p) = LanLinkProto.parseAddr(raw, LanLinkProto.PORT)
                    if (h == panes.firstOrNull()?.host) {
                        Toast.makeText(this, "Máy này đang mở ở khung 1 rồi!", Toast.LENGTH_SHORT).show()
                    } else {
                        val pw = pwEd.text.toString().trim()
                        val nm = prefs.getHosts()[h]?.name ?: h
                        prefs.upsertHost(SavedHost(host = h, name = nm, port = p, password = pw, lastUsed = System.currentTimeMillis()))
                        attachSecondMachine(h, p, pw, nm, viewOnly = false)
                    }
                }
            }
            .setNegativeButton("Hủy") { _, _ -> restorePointerLockIfNeeded() }
            .show()
    }

    private fun attachSecondMachine(host2: String, port2: Int, pw2: String, name2: String, viewOnly: Boolean) {
        if (isDualMode || host2.isBlank()) return
        val p2 = createAndAttachPane(1, host2, port2, pw2, name2, viewOnly)
        panes.add(p2)
        swappedOrder = false
        maximizedIdx = -1
        panes.firstOrNull()?.host?.let { h1 -> prefs.setLastDualPair(h1, host2) }
        refreshSplitLayout()
        setActivePane(1, requestPointerLock = false)
        p2.start()
        setOverlayVisible(false)
        Toast.makeText(this, "◫ Đã chia đôi: ${panes[0].displayName}  |  $name2", Toast.LENGTH_SHORT).show()
    }

    private fun closePane(target: RemoteSessionPane) {
        val idx = panes.indexOf(target)
        if (idx < 0) return
        target.stop()
        stageLayout.removeView(target.containerView)
        panes.removeAt(idx)
        if (panes.isEmpty()) {
            finish()
            return
        }
        swappedOrder = false
        maximizedIdx = -1
        activeIdx = 0
        refreshSplitLayout()
        setActivePane(0, requestPointerLock = true)
        updateGlobalDotColor()
    }

    private fun buildFloatingScrollPad(parent: FrameLayout): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = roundBg(Color.argb(168, 18, 22, 30), 18f, Color.argb(68, 255, 255, 255), 1f)
            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
            elevation = dp(8f).toFloat()
        }

        val grip = TextView(this).apply {
            text = "⠿"
            setTextColor(Color.argb(165, 200, 210, 230))
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
        }
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var dX = 0f
        var dY = 0f
        var downRawX = 0f
        var downRawY = 0f
        var dragging = false
        grip.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = false
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    dX = box.x - ev.rawX
                    dY = box.y - ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && hypot(ev.rawX - downRawX, ev.rawY - downRawY) > slop * 0.6f) {
                        dragging = true
                    }
                    if (dragging) {
                        box.x = (ev.rawX + dX).coerceIn(0f, (parent.width - box.width).toFloat().coerceAtLeast(0f))
                        box.y = (ev.rawY + dY).coerceIn(0f, (parent.height - box.height).toFloat().coerceAtLeast(0f))
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
        box.addView(grip)

        fun makeScrollArrow(symbol: String, baseDelta: Int): TextView {
            val normalBg = roundBg(Color.argb(175, 42, 50, 66), 12f)
            val pressedBg = roundBg(Color.parseColor("#1F6FEB"), 12f)
            return TextView(this).apply {
                text = symbol
                setTextColor(Color.WHITE)
                textSize = 13.5f
                gravity = Gravity.CENTER
                width = dp(36f)
                height = dp(36f)
                background = normalBg

                val repeatScroll = object : Runnable {
                    override fun run() {
                        if (isPressed) {
                            val ap = activePane
                            if (ap != null && !ap.viewOnly) {
                                ap.addWheelDelta((baseDelta * prefs.scrollSpeed).toInt(), horiz = false)
                            }
                            mainHandler.postDelayed(this, 32L)
                        }
                    }
                }

                setOnTouchListener { v, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            v.isPressed = true
                            v.background = pressedBg
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            val ap = activePane
                            if (ap != null && !ap.viewOnly) {
                                ap.addWheelDelta((baseDelta * prefs.scrollSpeed).toInt(), horiz = false)
                            }
                            mainHandler.removeCallbacks(repeatScroll)
                            mainHandler.postDelayed(repeatScroll, 220L)
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            v.isPressed = false
                            v.background = normalBg
                            mainHandler.removeCallbacks(repeatScroll)
                            restorePointerLockIfNeeded()
                            true
                        }
                        else -> false
                    }
                }
            }
        }

        box.addView(makeScrollArrow("▲", +140))

        val stripNormalBg = roundBg(Color.argb(150, 32, 38, 52), 11f, Color.argb(55, 255, 255, 255), 1f)
        val stripActiveBg = roundBg(Color.argb(210, 31, 111, 235), 11f, Color.WHITE, 1f)
        val wheelStrip = TextView(this).apply {
            text = "⇅\n•\n•"
            setTextColor(Color.argb(220, 225, 235, 255))
            textSize = 11f
            gravity = Gravity.CENTER
            width = dp(36f)
            height = dp(74f)
            background = stripNormalBg
            val lp = LinearLayout.LayoutParams(dp(36f), dp(74f))
            lp.topMargin = dp(4f)
            lp.bottomMargin = dp(4f)
            layoutParams = lp

            var lastY = 0f
            var lastX = 0f
            var startY = 0f
            var startX = 0f
            var downAt = 0L
            var accY = 0f
            var accX = 0f
            var scrolled = false

            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.background = stripActiveBg
                        startX = ev.rawX
                        startY = ev.rawY
                        lastX = ev.rawX
                        lastY = ev.rawY
                        downAt = ev.eventTime
                        accY = 0f
                        accX = 0f
                        scrolled = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = ev.rawY - lastY
                        val dx = ev.rawX - lastX
                        lastY = ev.rawY
                        lastX = ev.rawX
                        if (!scrolled && hypot(ev.rawX - startX, ev.rawY - startY) > slop * 0.45f) {
                            scrolled = true
                        }
                        val ap = activePane
                        if (scrolled && ap != null && !ap.viewOnly) {
                            val pxPerNotch = (13f / prefs.scrollSpeed.coerceAtLeast(0.4f)) * resources.displayMetrics.density
                            accY += -dy * 120f / pxPerNotch
                            val stepsY = accY.toInt()
                            if (abs(stepsY) >= 24) {
                                accY -= stepsY
                                ap.addWheelDelta(stepsY, horiz = false)
                                if (abs(stepsY) >= 90) {
                                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                }
                            }
                            accX += dx * 120f / (pxPerNotch * 1.4f)
                            val stepsX = accX.toInt()
                            if (abs(stepsX) >= 36) {
                                accX -= stepsX
                                ap.addWheelDelta(stepsX, horiz = true)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        v.background = stripNormalBg
                        val ap = activePane
                        if (!scrolled && (ev.eventTime - downAt) < 260L && ap != null && !ap.viewOnly) {
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            val (cx, cy) = ap.canvasView.currentCursor()
                            ap.enqueueRaw("{\"t\":\"md\",\"b\":\"m\",\"x\":$cx,\"y\":$cy}")
                            ap.enqueueRaw("{\"t\":\"mu\",\"b\":\"m\",\"x\":$cx,\"y\":$cy}")
                        }
                        restorePointerLockIfNeeded()
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        v.background = stripNormalBg
                        true
                    }
                    else -> false
                }
            }
        }
        box.addView(wheelStrip)
        box.addView(makeScrollArrow("▼", -140))
        return box
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP ||
            code == KeyEvent.KEYCODE_VOLUME_DOWN ||
            code == KeyEvent.KEYCODE_VOLUME_MUTE
        ) {
            return super.dispatchKeyEvent(event)
        }

        if (code == KeyEvent.KEYCODE_BACK && (event.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE) {
            return true
        }

        if (HwKeyMap.isHardwareKey(event)) {
            hwKeyboardSeen = true
            val ap = activePane ?: return super.dispatchKeyEvent(event)

            // Phím tắt chuyển nhanh KVM giữa Máy 1 <-> Máy 2 trên bàn phím vật lý: Ctrl + Alt + Tab (hoặc Ctrl + Alt + ` )
            if (isDualMode && event.isCtrlPressed && event.isAltPressed &&
                (code == KeyEvent.KEYCODE_TAB || code == KeyEvent.KEYCODE_GRAVE)
            ) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    val nextIdx = if (activeIdx == 0) 1 else 0
                    setActivePane(nextIdx, requestPointerLock = true)
                    Toast.makeText(this, "⇄ Đang điều khiển [${nextIdx + 1}] ${panes[nextIdx].displayName}", Toast.LENGTH_SHORT).show()
                }
                return true
            }

            // Phím tắt mở/khóa nhanh con trỏ chuột trên phím rời: Ctrl + Alt + Esc
            if (code == KeyEvent.KEYCODE_ESCAPE && event.isCtrlPressed && event.isAltPressed) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    for (p in panes) p.releaseHwKeysOnly()
                    tempPointerUnlocked = !tempPointerUnlocked
                    if (tempPointerUnlocked) {
                        canvasViewReleaseAllLocks()
                        setOverlayVisible(true)
                        Toast.makeText(
                            this,
                            "🔓 Tạm mở khóa chuột rời (Ctrl+Alt+Esc khóa lại · Ctrl+Alt+Tab đổi máy)",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        setOverlayVisible(false)
                        applyPeripheralIsolationState(showToast = true)
                    }
                }
                return true
            }

            if (ap.viewOnly) {
                return if (prefs.isolatePeripherals) true else super.dispatchKeyEvent(event)
            }

            if (softKeyboardVisible && !manualKeyboardPinned && event.action == KeyEvent.ACTION_DOWN) {
                showSoftKeyboard(false)
            }

            val vk = if (code == KeyEvent.KEYCODE_BACK) 0x1B else HwKeyMap.toWindowsVk(code)
            if (vk != 0) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> ap.sendHwKey(vk, true, event.repeatCount)
                    KeyEvent.ACTION_UP -> ap.sendHwKey(vk, false, event.repeatCount)
                }
                return true
            }

            if (event.action == KeyEvent.ACTION_DOWN) {
                val uni = event.unicodeChar
                if (uni >= 32) {
                    ap.enqueueCmd(JSONObject().put("t", "tx").put("s", String(Character.toChars(uni))))
                    return true
                }
            }

            if (prefs.isolatePeripherals) {
                return true
            }
        }

        return super.dispatchKeyEvent(event)
    }

    private fun hasPhysicalKeyboardAttached(): Boolean {
        if (hwKeyboardSeen) return true
        val cfg = resources.configuration
        if (cfg.keyboard == Configuration.KEYBOARD_QWERTY &&
            cfg.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
        ) {
            return true
        }
        try {
            for (id in InputDevice.getDeviceIds()) {
                val dev = InputDevice.getDevice(id) ?: continue
                if (dev.isVirtual) continue
                if ((dev.sources and InputDevice.SOURCE_KEYBOARD) != 0 &&
                    dev.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
                ) {
                    return true
                }
            }
        } catch (_: Exception) {}
        return false
    }

    private fun lockChipLabel(): String {
        return if (prefs.isolatePeripherals) "🔒 Cô lập: Bật" else "🔓 Cô lập: Tắt"
    }

    private fun canvasViewReleaseAllLocks() {
        for (p in panes) {
            p.canvasView.isolatePeripherals = false
            p.canvasView.releaseHwPointerLock()
        }
    }

    private fun restorePointerLockIfNeeded() {
        if (prefs.isolatePeripherals && !tempPointerUnlocked && controlOverlay.visibility != View.VISIBLE && !softKeyboardVisible) {
            updatePaneDecorsAndIsolation()
            activePane?.canvasView?.requestFocus()
            activePane?.canvasView?.requestHwPointerLock()
        }
    }

    private fun applyPeripheralIsolationState(showToast: Boolean) {
        lockChip.text = lockChipLabel()
        updatePaneDecorsAndIsolation()
        val activeLock = prefs.isolatePeripherals && !tempPointerUnlocked && controlOverlay.visibility != View.VISIBLE && !softKeyboardVisible
        if (activeLock) {
            activePane?.canvasView?.requestFocus()
            activePane?.canvasView?.requestHwPointerLock()
            if (showToast) {
                Toast.makeText(this, "🔒 Đã cô lập chuột & phím rời cho PC", Toast.LENGTH_SHORT).show()
            }
        } else if (showToast && !prefs.isolatePeripherals) {
            Toast.makeText(this, "🔓 Đã tắt chế độ cô lập ngoại vi", Toast.LENGTH_SHORT).show()
        }
        enterImmersive()
    }

    private fun setOverlayVisible(visible: Boolean) {
        controlOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            canvasViewReleaseAllLocks()
            refreshDualToolbarLabels()
            updateOverlayStatsText()
        } else {
            tempPointerUnlocked = false
            updatePaneDecorsAndIsolation()
            restorePointerLockIfNeeded()
            enterImmersive()
        }
    }

    private fun setupDraggableDot(dot: View, parent: FrameLayout) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var dX = 0f
        var dY = 0f
        var downRawX = 0f
        var downRawY = 0f
        var dragging = false
        val lpKb = Runnable {
            if (!dragging) {
                dot.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                manualKeyboardPinned = true
                showSoftKeyboard(true)
            }
        }
        dot.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = false
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    dX = v.x - ev.rawX
                    dY = v.y - ev.rawY
                    mainHandler.postDelayed(lpKb, 380L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && hypot(ev.rawX - downRawX, ev.rawY - downRawY) > slop) {
                        dragging = true
                        mainHandler.removeCallbacks(lpKb)
                    }
                    if (dragging) {
                        v.x = (ev.rawX + dX).coerceIn(0f, (parent.width - v.width).toFloat().coerceAtLeast(0f))
                        v.y = (ev.rawY + dY).coerceIn(0f, (parent.height - v.height).toFloat().coerceAtLeast(0f))
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(lpKb)
                    if (!dragging) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        setOverlayVisible(controlOverlay.visibility != View.VISIBLE)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(lpKb)
                    true
                }
                else -> false
            }
        }
    }

    private fun makeActionChip(label: String, bgColor: Int = Color.argb(175, 42, 48, 62), onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 11.5f
            gravity = Gravity.CENTER
            background = roundBg(bgColor, 8f)
            setPadding(dp(8f), dp(5f), dp(8f), dp(5f))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = dp(4f)
            layoutParams = lp
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }
    }

    private fun makeMouseTapBtn(label: String, btnCode: String): TextView {
        val normalBg = roundBg(Color.argb(185, 50, 56, 72), 7f)
        val pressedBg = roundBg(Color.parseColor("#1F6FEB"), 7f)
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            background = normalBg
            setPadding(dp(9f), dp(7f), dp(9f), dp(7f))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = dp(4f)
            layoutParams = lp
            setOnTouchListener { v, ev ->
                val ap = activePane
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.background = pressedBg
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        if (ap != null && !ap.viewOnly) {
                            val (cx, cy) = ap.canvasView.currentCursor()
                            ap.enqueueRaw("{\"t\":\"md\",\"b\":\"$btnCode\",\"x\":$cx,\"y\":$cy}")
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.background = normalBg
                        if (ap != null && !ap.viewOnly) {
                            val (cx, cy) = ap.canvasView.currentCursor()
                            ap.enqueueRaw("{\"t\":\"mu\",\"b\":\"$btnCode\",\"x\":$cx,\"y\":$cy}")
                        }
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun makeKeyBtn(label: String, vk: Int, repeatable: Boolean = false): TextView {
        val normalBg = roundBg(Color.argb(185, 50, 56, 72), 7f)
        val pressedBg = roundBg(Color.parseColor("#1F6FEB"), 7f)
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12.5f
            gravity = Gravity.CENTER
            minWidth = dp(40f)
            background = normalBg
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = dp(4f)
            layoutParams = lp

            val repeatRun = object : Runnable {
                override fun run() {
                    if (isPressed) {
                        val ap = activePane
                        if (ap != null && !ap.viewOnly) {
                            ap.sendKeyTapWithMods(vk) { syncModifierChipsUi() }
                        }
                        mainHandler.postDelayed(this, 38L)
                    }
                }
            }

            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        v.background = pressedBg
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        val ap = activePane
                        if (ap != null && !ap.viewOnly) {
                            ap.sendKeyTapWithMods(vk) { syncModifierChipsUi() }
                        }
                        if (repeatable) {
                            mainHandler.removeCallbacks(repeatRun)
                            mainHandler.postDelayed(repeatRun, 260L)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        v.background = normalBg
                        mainHandler.removeCallbacks(repeatRun)
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun makeModifierBtn(label: String, vk: Int): TextView {
        val tv = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12.5f
            gravity = Gravity.CENTER
            minWidth = dp(44f)
            background = roundBg(Color.argb(185, 50, 56, 72), 7f)
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = dp(4f)
            layoutParams = lp
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                val ap = activePane ?: return@setOnClickListener
                if (ap.viewOnly) return@setOnClickListener
                ap.toggleLatchedMod(vk)
                syncModifierChipsUi()
            }
        }
        latchedMods[vk] = tv
        return tv
    }

    private fun syncModifierChipsUi() {
        mainHandler.post {
            val activeSet = activePane?.activeModVks ?: emptySet()
            for ((vk, tv) in latchedMods) {
                tv.background = if (activeSet.contains(vk)) {
                    roundBg(Color.parseColor("#1F6FEB"), 7f, Color.WHITE, 1f)
                } else {
                    roundBg(Color.argb(185, 50, 56, 72), 7f)
                }
            }
        }
    }

    private fun makeComboBtn(label: String, vks: IntArray): TextView {
        val normalBg = roundBg(Color.argb(185, 50, 56, 72), 7f)
        val pressedBg = roundBg(Color.parseColor("#1F6FEB"), 7f)
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            background = normalBg
            setPadding(dp(9f), dp(7f), dp(9f), dp(7f))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = dp(4f)
            layoutParams = lp
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.background = pressedBg
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        val ap = activePane
                        if (ap != null && !ap.viewOnly) {
                            ap.releaseLatchedMods { syncModifierChipsUi() }
                            val arr = JSONArray()
                            for (k in vks) arr.put(k)
                            ap.enqueueCmd(JSONObject().put("t", "combo").put("vks", arr))
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.background = normalBg
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun releaseAllHeldInputs() {
        for (p in panes) {
            p.releaseAllHeldInputs()
        }
        syncModifierChipsUi()
    }

    private fun showSoftKeyboard(show: Boolean) {
        mainHandler.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return@post
            if (show) {
                softKeyboardVisible = true
                canvasViewReleaseAllLocks()
                imeEdit.requestFocus()
                imeEdit.resetBuffer()
                imm.showSoftInput(imeEdit, InputMethodManager.SHOW_IMPLICIT)
                WindowInsetsControllerCompat(window, imeEdit).show(WindowInsetsCompat.Type.ime())
            } else {
                softKeyboardVisible = false
                manualKeyboardPinned = false
                imm.hideSoftInputFromWindow(imeEdit.windowToken, 0)
                WindowInsetsControllerCompat(window, imeEdit).hide(WindowInsetsCompat.Type.ime())
                updatePaneDecorsAndIsolation()
                restorePointerLockIfNeeded()
                enterImmersive()
            }
        }
    }

    private fun showQuickSettings() {
        canvasViewReleaseAllLocks()
        val scrollWrap = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(12f), dp(20f), dp(8f))
        }
        scrollWrap.addView(box)

        // 1. Tốc độ chuột vật lý gắn ngoài
        val hwSpeedLbl = TextView(this).apply {
            text = String.format("🖱 Tốc độ chuột gắn ngoài (USB/Bluetooth): %.1fx", prefs.hwMouseSpeed)
            textSize = 13.5f
        }
        box.addView(hwSpeedLbl)
        box.addView(SeekBar(this).apply {
            max = 30
            progress = ((prefs.hwMouseSpeed - 0.4f) * 10f).toInt().coerceIn(0, 30)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val sp = 0.4f + p * 0.1f
                    prefs.hwMouseSpeed = sp
                    syncAllPanesPrefs()
                    hwSpeedLbl.text = String.format("🖱 Tốc độ chuột gắn ngoài (USB/Bluetooth): %.1fx", sp)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        // 2. Tốc độ con lăn cuộn trang
        val scrollLbl = TextView(this).apply {
            text = String.format("⇅ Tốc độ cuộn chuột & thanh cuộn: %.2fx", prefs.scrollSpeed)
            textSize = 13.5f
            setPadding(0, dp(8f), 0, 0)
        }
        box.addView(scrollLbl)
        box.addView(SeekBar(this).apply {
            max = 30
            progress = ((prefs.scrollSpeed - 0.5f) * 10f).toInt().coerceIn(0, 30)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val sp = 0.5f + p * 0.1f
                    prefs.scrollSpeed = sp
                    syncAllPanesPrefs()
                    scrollLbl.text = String.format("⇅ Tốc độ cuộn chuột & thanh cuộn: %.2fx", sp)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        // 3. Tốc độ Touchpad cảm ứng
        val tpSpeedLbl = TextView(this).apply {
            text = String.format("👆 Tốc độ chuột cảm ứng Touchpad: %.1fx", prefs.mouseSpeed)
            textSize = 13.5f
            setPadding(0, dp(8f), 0, 0)
        }
        box.addView(tpSpeedLbl)
        box.addView(SeekBar(this).apply {
            max = 31
            progress = ((prefs.mouseSpeed - 0.5f) * 10f).toInt().coerceIn(0, 31)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val sp = 0.5f + p * 0.1f
                    prefs.mouseSpeed = sp
                    syncAllPanesPrefs()
                    tpSpeedLbl.text = String.format("👆 Tốc độ chuột cảm ứng Touchpad: %.1fx", sp)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        box.addView(Switch(this).apply {
            text = "◫ Kéo chuột rời đi xuyên qua vạch chia sang máy thứ 2 (như 2 màn hình ghép cạnh)"
            isChecked = prefs.edgeCrossMouse
            setPadding(0, dp(10f), 0, dp(6f))
            setOnCheckedChangeListener { _, chk ->
                prefs.edgeCrossMouse = chk
                updatePaneDecorsAndIsolation()
            }
        })

        box.addView(Switch(this).apply {
            text = "🔒 Cô lập chuột & bàn phím rời (Ctrl+Alt+Esc mở khóa · Ctrl+Alt+Tab đổi máy)"
            isChecked = prefs.isolatePeripherals
            setPadding(0, dp(4f), 0, dp(6f))
            setOnCheckedChangeListener { _, chk ->
                prefs.isolatePeripherals = chk
                tempPointerUnlocked = false
                lockChip.text = lockChipLabel()
            }
        })

        box.addView(Switch(this).apply {
            text = "Gia tốc thông minh cho chuột rời trên màn 4K"
            isChecked = prefs.hwMouseAccel
            setPadding(0, dp(4f), 0, dp(6f))
            setOnCheckedChangeListener { _, chk ->
                prefs.hwMouseAccel = chk
                syncAllPanesPrefs()
            }
        })

        box.addView(Switch(this).apply {
            text = "Hiện cụm nút cuộn nổi (▲ ⇅ ▼ + chuột giữa)"
            isChecked = prefs.showScrollPad
            setPadding(0, dp(4f), 0, dp(6f))
            setOnCheckedChangeListener { _, chk ->
                prefs.showScrollPad = chk
                scrollPad?.visibility = if (chk) View.VISIBLE else View.GONE
                scrollChip.text = if (chk) "⇅ Cuộn: Bật" else "⇅ Cuộn: Tắt"
            }
        })

        box.addView(Switch(this).apply {
            text = "Tự bật bàn phím ảo khi chạm ô chữ (tự ẩn nếu đã gắn phím rời)"
            isChecked = prefs.autoIme
            setPadding(0, dp(4f), 0, dp(6f))
            setOnCheckedChangeListener { _, chk -> prefs.autoIme = chk }
        })

        box.addView(Switch(this).apply {
            text = "Dùng màn hình cảm ứng như Touchpad laptop"
            isChecked = prefs.isTouchpad
            setPadding(0, dp(4f), 0, dp(10f))
            setOnCheckedChangeListener { _, chk ->
                prefs.isTouchpad = chk
                syncAllPanesPrefs()
                modeBtn.text = if (chk) "🖱 Touchpad" else "👆 Chạm"
            }
        })

        box.addView(TextView(this).apply {
            text = "Chất lượng luồng hình ảnh (tự tối ưu độ phân giải khung nhìn màn 12.7\"):"
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(4f), 0, dp(4f))
        })

        var dlg: AlertDialog? = null
        val presets = RemoteSessionPane.PRESETS
        val curPreset = prefs.presetIdx.coerceIn(0, presets.lastIndex)
        for (i in presets.indices) {
            val pr = presets[i]
            box.addView(TextView(this).apply {
                text = (if (i == curPreset) "●  " else "○  ") + pr.label
                textSize = 13.5f
                setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                setOnClickListener {
                    prefs.presetIdx = i
                    for (p in panes) p.applyPreset(pr)
                    dlg?.dismiss()
                }
            })
        }

        box.addView(TextView(this).apply {
            text = "🔍 Đặt lại thu phóng 100% & làm mới tất cả khung hình"
            setTextColor(Color.parseColor("#1F6FEB"))
            textSize = 13.5f
            setPadding(dp(8f), dp(10f), dp(8f), dp(6f))
            setOnClickListener {
                for (p in panes) {
                    p.canvasView.resetZoom()
                    p.enqueueCmd(JSONObject().put("t", "refresh"))
                }
                dlg?.dismiss()
            }
        })

        dlg = AlertDialog.Builder(this)
            .setTitle("Ngoại vi 1000Hz, Chia đôi 12.7\" & Luồng hình")
            .setView(scrollWrap)
            .setPositiveButton("Đóng", null)
            .setOnDismissListener {
                updatePaneDecorsAndIsolation()
                restorePointerLockIfNeeded()
                enterImmersive()
            }
            .create()
        dlg.show()
    }

    private fun toggleOrientation() {
        requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    private fun enterImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val ctrl = WindowInsetsControllerCompat(window, window.decorView)
        ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctrl.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersive()
            updatePaneDecorsAndIsolation()
            restorePointerLockIfNeeded()
        } else {
            for (p in panes) p.releaseHwKeysOnly()
        }
    }

    override fun onStop() {
        releaseAllHeldInputs()
        super.onStop()
    }

    override fun onDestroy() {
        for (p in panes) {
            p.stop()
        }
        panes.clear()
        super.onDestroy()
    }
}
