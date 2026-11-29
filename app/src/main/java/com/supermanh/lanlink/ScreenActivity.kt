package com.supermanh.lanlink

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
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
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot

class ScreenActivity : AppCompatActivity() {

    data class QualityPreset(val label: String, val q: Int, val scale: Int, val fps: Int)

    companion object {
        val PRESETS = listOf(
            QualityPreset("⚡ Siêu nét 1Gbps (95 · 100% · 60fps)", 95, 100, 60),
            QualityPreset("✨ Nét mượt (88 · 100% · 60fps)", 88, 100, 60),
            QualityPreset("⚖ Cân bằng (68 · 75% · 30fps)", 68, 75, 30),
            QualityPreset("📶 Tiết kiệm 4G (42 · 50% · 15fps)", 42, 50, 15)
        )
        private const val NO_MOVE = Long.MIN_VALUE
    }

    private lateinit var prefs: AppPrefs
    private lateinit var rootLayout: FrameLayout
    private lateinit var canvasView: RemoteCanvasView
    private lateinit var imeEdit: ImeCatcherEditText
    private lateinit var statusDot: View
    private lateinit var dotBg: GradientDrawable
    private lateinit var controlOverlay: LinearLayout
    private var scrollPad: LinearLayout? = null
    private lateinit var modeBtn: TextView
    private lateinit var lockChip: TextView
    private lateinit var scrollChip: TextView
    private lateinit var statsTxt: TextView

    private var host = ""
    private var port = LanLinkProto.PORT
    private var password = ""
    private var viewOnly = false

    private val alive = AtomicBoolean(true)
    private val connected = AtomicBoolean(false)
    private var client: LanClient? = null
    private var manualKeyboardPinned = false
    private var softKeyboardVisible = false
    private var hwKeyboardSeen = false
    private var tempPointerUnlocked = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val decodeThreads = Runtime.getRuntime().availableProcessors().coerceIn(4, 8)
    private val decodePool = Executors.newFixedThreadPool(decodeThreads)

    // Đường truyền ngoại vi siêu tốc Zero-GC (1000Hz chuột vật lý + con lăn + bàn phím rời)
    private val pendingMovePacked = AtomicLong(NO_MOVE)
    private val pendingWheelV = AtomicInteger(0)
    private val pendingWheelH = AtomicInteger(0)
    private val rawQueue = ConcurrentLinkedQueue<String>()
    private val cmdQueue = LinkedBlockingQueue<JSONObject>(512)
    private val sendWake = Object()

    // Phím giữ tổ hợp trên thanh phím ảo & các phím vật lý đang nhấn giữ
    private val latchedMods = LinkedHashMap<Int, TextView>()
    private val activeModVks = LinkedHashSet<Int>()
    private val hwPressedVks = LinkedHashSet<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = AppPrefs(this)
        LanServer.ensureStarted(this)

        host = intent.getStringExtra("host") ?: ""
        port = intent.getIntExtra("port", LanLinkProto.PORT)
        password = intent.getStringExtra("password") ?: ""
        viewOnly = intent.getBooleanExtra("view_only", false)
        if (host.isEmpty()) {
            finish()
            return
        }

        // Chặn thao tác Back của máy tính bảng Android (chuột phải / vuốt cạnh / phím Esc) không làm văng phiên điều khiển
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
                if (prefs.isolatePeripherals && !viewOnly) {
                    enqueueRaw("{\"t\":\"kd\",\"vk\":27}")
                    enqueueRaw("{\"t\":\"ku\",\"vk\":27}")
                    return
                }
                finish()
            }
        })

        buildUi()
        enterImmersive()
        startSenderThread()
        startStreamThread()
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun packMove(x: Int, y: Int): Long = (x.toLong() shl 32) or (y.toLong() and 0xFFFFFFFFL)
    private fun unpackX(packed: Long): Int = (packed shr 32).toInt()
    private fun unpackY(packed: Long): Int = packed.toInt()

    private fun roundBg(fillColor: Int, radiusDp: Float, strokeColor: Int = 0, strokeDp: Float = 0f): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            if (strokeDp > 0f) setStroke(dp(strokeDp).coerceAtLeast(1), strokeColor)
        }
    }

    private fun buildUi() {
        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(10, 10, 12))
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

        // 1. Ô bắt bàn phím ảo tiếng Việt ẩn (1x1px trong suốt để Android IME gắn vào không che màn hình)
        imeEdit = ImeCatcherEditText(this).apply {
            alpha = 0.01f
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.TRANSPARENT)
            isCursorVisible = false
            onSendText = { txt ->
                releaseLatchedModsIfNeeded()
                enqueueCmd(JSONObject().put("t", "tx").put("s", txt))
            }
            onSendVk = { vk ->
                sendKeyTapWithMods(vk)
            }
        }
        rootLayout.addView(imeEdit, FrameLayout.LayoutParams(dp(2f), dp(2f), Gravity.TOP or Gravity.START))

        // 2. Màn hình điều khiển chính (toàn màn hình + Pointer Capture 1000Hz cô lập chuột rời)
        canvasView = RemoteCanvasView(this).apply {
            isTouchpad = prefs.isTouchpad
            mouseSpeed = prefs.mouseSpeed
            hwMouseSpeed = prefs.hwMouseSpeed
            hwMouseAccel = prefs.hwMouseAccel
            scrollSpeed = prefs.scrollSpeed
            isolatePeripherals = prefs.isolatePeripherals && !tempPointerUnlocked
            this.viewOnly = this@ScreenActivity.viewOnly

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
        rootLayout.addView(canvasView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 3. Cụm NÚT CUỘN NỔI chuyên dụng trên App (▲ cuộn lên · dải vuốt con lăn + bấm chuột giữa · ▼ cuộn xuống)
        if (!viewOnly) {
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
        }

        // 4. Khung phím cảm ứng & công cụ nổi bán trong suốt (mặc định ẩn gọn, chạm chấm tròn để bật/tắt)
        controlOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(Color.argb(206, 16, 18, 24), 14f, Color.argb(75, 255, 255, 255), 1f)
            setPadding(dp(6f), dp(5f), dp(6f), dp(5f))
            visibility = View.GONE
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
            val next = !canvasView.isTouchpad
            canvasView.isTouchpad = next
            prefs.isTouchpad = next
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

        if (!viewOnly) {
            scrollChip = makeActionChip(if (prefs.showScrollPad) "⇅ Cuộn: Bật" else "⇅ Cuộn: Tắt") {
                val next = !prefs.showScrollPad
                prefs.showScrollPad = next
                scrollPad?.visibility = if (next) View.VISIBLE else View.GONE
                scrollChip.text = if (next) "⇅ Cuộn: Bật" else "⇅ Cuộn: Tắt"
            }
            topRow.addView(scrollChip)
        }

        topRow.addView(makeActionChip("⚙ Tốc độ & Hình") { showQuickSettings() })
        topRow.addView(makeActionChip("🔄") { toggleOrientation() })

        statsTxt = TextView(this).apply {
            text = "…"
            setTextColor(Color.argb(195, 210, 222, 240))
            textSize = 11f
            setPadding(dp(6f), 0, dp(6f), 0)
        }
        topRow.addView(statsTxt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        topRow.addView(makeActionChip("Ẩn") {
            setOverlayVisible(false)
        })
        topRow.addView(makeActionChip("✕", bgColor = Color.argb(210, 185, 45, 45)) {
            releaseAllHeldInputs()
            finish()
        })
        controlOverlay.addView(topRow)

        // Hàng 2: Dải phím cảm ứng nhạy + nút cuộn trang & chuột giữa
        if (!viewOnly) {
            val scroll = HorizontalScrollView(this).apply {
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

            scroll.addView(keyRow)
            controlOverlay.addView(scroll)
        }

        val overlayLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ).apply {
            setMargins(dp(8f), dp(8f), dp(34f), 0)
        }
        rootLayout.addView(controlOverlay, overlayLp)

        // 5. CHẤM TRÒN NHỎ BÁO KẾT NỐI (Xanh = kết nối 1Gbps mượt, Đỏ = đang nối lại)
        dotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#FF5252"))
            setStroke(dp(1.5f), Color.argb(190, 255, 255, 255))
        }
        statusDot = View(this).apply {
            background = dotBg
            elevation = dp(8f).toFloat()
        }
        setupDraggableDot(statusDot, rootLayout)
        val dotSize = dp(15f)
        val dotLp = FrameLayout.LayoutParams(dotSize, dotSize, Gravity.TOP or Gravity.END).apply {
            setMargins(dp(10f), dp(12f), dp(10f), dp(10f))
        }
        rootLayout.addView(statusDot, dotLp)

        setContentView(rootLayout)
        canvasView.requestFocus()
        canvasView.requestHwPointerLock()
    }

    /**
     * Thanh nút cuộn nổi chuyên dụng ngay trên màn hình App:
     *  - Giữ tay cầm `⠿` để kéo tới vị trí thuận tay nhất
     *  - Nút `▲` / `▼`: bấm cuộn từng nấc, nhấn giữ để cuộn liên tục siêu mượt
     *  - Dải cảm ứng `⇅` ở giữa: vuốt dọc/ngang như con lăn chuột thật, chạm nhanh = Click chuột giữa (`m`)
     */
    private fun buildFloatingScrollPad(parent: FrameLayout): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = roundBg(Color.argb(168, 18, 22, 30), 18f, Color.argb(68, 255, 255, 255), 1f)
            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
            elevation = dp(6f).toFloat()
        }

        // Tay nắm kéo vị trí thanh cuộn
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
                            val step = (baseDelta * prefs.scrollSpeed).toInt()
                            pendingWheelV.addAndGet(step)
                            synchronized(sendWake) { sendWake.notify() }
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
                            val step = (baseDelta * prefs.scrollSpeed).toInt()
                            pendingWheelV.addAndGet(step)
                            synchronized(sendWake) { sendWake.notify() }
                            mainHandler.removeCallbacks(repeatScroll)
                            mainHandler.postDelayed(repeatScroll, 220L)
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            v.isPressed = false
                            v.background = normalBg
                            mainHandler.removeCallbacks(repeatScroll)
                            if (prefs.isolatePeripherals && !tempPointerUnlocked && controlOverlay.visibility != View.VISIBLE) {
                                canvasView.requestHwPointerLock()
                            }
                            true
                        }
                        else -> false
                    }
                }
            }
        }

        box.addView(makeScrollArrow("▲", +140))

        // Dải vuốt con lăn mượt ở giữa + Chạm nhanh = Chuột giữa (Middle Click)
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
                        if (scrolled) {
                            // Kéo xuống trên thanh cuộn = cuộn nội dung xuống (-delta), kéo lên = cuộn nội dung lên (+delta)
                            val pxPerNotch = (13f / prefs.scrollSpeed.coerceAtLeast(0.4f)) * resources.displayMetrics.density
                            accY += -dy * 120f / pxPerNotch
                            val stepsY = accY.toInt()
                            if (abs(stepsY) >= 24) {
                                accY -= stepsY
                                pendingWheelV.addAndGet(stepsY)
                                synchronized(sendWake) { sendWake.notify() }
                                if (abs(stepsY) >= 90) {
                                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                }
                            }
                            accX += dx * 120f / (pxPerNotch * 1.4f)
                            val stepsX = accX.toInt()
                            if (abs(stepsX) >= 36) {
                                accX -= stepsX
                                pendingWheelH.addAndGet(stepsX)
                                synchronized(sendWake) { sendWake.notify() }
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        v.background = stripNormalBg
                        if (!scrolled && (ev.eventTime - downAt) < 260L) {
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            val (cx, cy) = canvasView.currentCursor()
                            enqueueRaw("{\"t\":\"md\",\"b\":\"m\",\"x\":$cx,\"y\":$cy}")
                            enqueueRaw("{\"t\":\"mu\",\"b\":\"m\",\"x\":$cx,\"y\":$cy}")
                        }
                        if (prefs.isolatePeripherals && !tempPointerUnlocked && controlOverlay.visibility != View.VISIBLE) {
                            canvasView.requestHwPointerLock()
                        }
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

    /**
     * CÔ LẬP BÀN PHÍM & CHUỘT VẬT LÝ 100% CHO PC:
     *  - Chặn toàn bộ phím rời (Esc, Tab, Alt+Tab, Win/Meta, F1..F12, Mũi tên, Chữ, Số, Chuột phải Back...)
     *    trước khi hệ điều hành Android của máy tính bảng kịp xử lý.
     *  - Tổ hợp khẩn cấp `Ctrl + Alt + Esc` trên phím rời: bật/tắt tạm thời khóa trỏ chuột nếu cần bấm sang thanh công cụ.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode

        // Cho phép nút Tăng/Giảm âm lượng cứng bên hông máy tính bảng chỉnh loa máy tính bảng
        if (code == KeyEvent.KEYCODE_VOLUME_UP ||
            code == KeyEvent.KEYCODE_VOLUME_DOWN ||
            code == KeyEvent.KEYCODE_VOLUME_MUTE
        ) {
            return super.dispatchKeyEvent(event)
        }

        // Chặn tuyệt đối sự kiện chuột phải / nút phụ biến thành nút Back trên một số ROM máy tính bảng Android
        if (code == KeyEvent.KEYCODE_BACK && (event.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE) {
            return true
        }

        if (HwKeyMap.isHardwareKey(event)) {
            hwKeyboardSeen = true
            if (viewOnly) {
                return if (prefs.isolatePeripherals) true else super.dispatchKeyEvent(event)
            }

            // Phím tắt mở/khóa nhanh con trỏ chuột trên phím rời: Ctrl + Alt + Esc
            if (code == KeyEvent.KEYCODE_ESCAPE && event.isCtrlPressed && event.isAltPressed) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    releaseHwKeysOnly()
                    tempPointerUnlocked = !tempPointerUnlocked
                    if (tempPointerUnlocked) {
                        canvasView.isolatePeripherals = false
                        canvasView.releaseHwPointerLock()
                        setOverlayVisible(true)
                        Toast.makeText(
                            this,
                            "🔓 Tạm mở khóa trỏ chuột (bấm lại Ctrl+Alt+Esc hoặc click vào màn hình PC để khóa lại)",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        setOverlayVisible(false)
                        applyPeripheralIsolationState(showToast = true)
                    }
                }
                return true
            }

            // Nếu bàn phím ảo đang lỡ bật khi người dùng bắt đầu gõ phím vật lý -> cất bàn phím ảo ngay để rộng màn hình
            if (softKeyboardVisible && !manualKeyboardPinned && event.action == KeyEvent.ACTION_DOWN) {
                showSoftKeyboard(false)
            }

            val vk = if (code == KeyEvent.KEYCODE_BACK) 0x1B else HwKeyMap.toWindowsVk(code)
            if (vk != 0) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> {
                        val isMod = vk in 0x10..0x12 || vk in 0xA0..0xA5 || vk == 0x5B || vk == 0x5C
                        if (!isMod || event.repeatCount == 0) {
                            hwPressedVks.add(vk)
                            enqueueRaw("{\"t\":\"kd\",\"vk\":$vk}")
                        }
                    }
                    KeyEvent.ACTION_UP -> {
                        hwPressedVks.remove(vk)
                        enqueueRaw("{\"t\":\"ku\",\"vk\":$vk}")
                    }
                }
                return true
            }

            // Ký tự đặc biệt ngoài bảng VK chuẩn trên một số bàn phím quốc tế
            if (event.action == KeyEvent.ACTION_DOWN) {
                val uni = event.unicodeChar
                if (uni >= 32) {
                    enqueueCmd(JSONObject().put("t", "tx").put("s", String(Character.toChars(uni))))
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

    private fun applyPeripheralIsolationState(showToast: Boolean) {
        val activeLock = prefs.isolatePeripherals && !tempPointerUnlocked && controlOverlay.visibility != View.VISIBLE
        canvasView.isolatePeripherals = activeLock
        lockChip.text = lockChipLabel()
        if (activeLock) {
            canvasView.requestFocus()
            canvasView.requestHwPointerLock()
            if (showToast) {
                Toast.makeText(this, "🔒 Đã cô lập chuột & bàn phím riêng cho PC", Toast.LENGTH_SHORT).show()
            }
        } else {
            canvasView.releaseHwPointerLock()
            if (showToast && !prefs.isolatePeripherals) {
                Toast.makeText(this, "🔓 Đã tắt chế độ cô lập ngoại vi", Toast.LENGTH_SHORT).show()
            }
        }
        enterImmersive()
    }

    private fun setOverlayVisible(visible: Boolean) {
        controlOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            canvasView.releaseHwPointerLock()
        } else {
            tempPointerUnlocked = false
            if (prefs.isolatePeripherals && !softKeyboardVisible) {
                canvasView.isolatePeripherals = true
                canvasView.requestFocus()
                canvasView.requestHwPointerLock()
            }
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

    private fun setDotConnected(isOnline: Boolean) {
        connected.set(isOnline)
        mainHandler.post {
            dotBg.setColor(if (isOnline) Color.parseColor("#00E676") else Color.parseColor("#FF5252"))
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
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.background = pressedBg
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        val (cx, cy) = canvasView.currentCursor()
                        enqueueRaw("{\"t\":\"md\",\"b\":\"$btnCode\",\"x\":$cx,\"y\":$cy}")
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.background = normalBg
                        val (cx, cy) = canvasView.currentCursor()
                        enqueueRaw("{\"t\":\"mu\",\"b\":\"$btnCode\",\"x\":$cx,\"y\":$cy}")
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
                        sendKeyTapWithMods(vk)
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
                        sendKeyTapWithMods(vk)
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
        val offBg = roundBg(Color.argb(185, 50, 56, 72), 7f)
        val onBg = roundBg(Color.parseColor("#1F6FEB"), 7f, Color.WHITE, 1f)
        val tv = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12.5f
            gravity = Gravity.CENTER
            minWidth = dp(44f)
            background = offBg
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = dp(4f)
            layoutParams = lp
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                if (activeModVks.contains(vk)) {
                    activeModVks.remove(vk)
                    background = offBg
                    enqueueRaw("{\"t\":\"ku\",\"vk\":$vk}")
                } else {
                    activeModVks.add(vk)
                    background = onBg
                    enqueueRaw("{\"t\":\"kd\",\"vk\":$vk}")
                }
            }
        }
        latchedMods[vk] = tv
        return tv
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
                        releaseLatchedModsIfNeeded()
                        val arr = JSONArray()
                        for (k in vks) arr.put(k)
                        enqueueCmd(JSONObject().put("t", "combo").put("vks", arr))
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

    private fun sendKeyTapWithMods(vk: Int) {
        enqueueRaw("{\"t\":\"kd\",\"vk\":$vk}")
        enqueueRaw("{\"t\":\"ku\",\"vk\":$vk}")
        releaseLatchedModsIfNeeded()
    }

    private fun releaseLatchedModsIfNeeded() {
        if (activeModVks.isEmpty()) return
        val copy = activeModVks.toList()
        activeModVks.clear()
        for (vk in copy) {
            enqueueRaw("{\"t\":\"ku\",\"vk\":$vk}")
        }
        mainHandler.post {
            for ((_, tv) in latchedMods) {
                tv.background = roundBg(Color.argb(185, 50, 56, 72), 7f)
            }
        }
    }

    private fun releaseHwKeysOnly() {
        if (hwPressedVks.isEmpty()) return
        val copy = hwPressedVks.toList()
        hwPressedVks.clear()
        for (vk in copy) {
            enqueueRaw("{\"t\":\"ku\",\"vk\":$vk}")
        }
    }

    private fun releaseAllHeldInputs() {
        releaseHwKeysOnly()
        releaseLatchedModsIfNeeded()
    }

    private fun showSoftKeyboard(show: Boolean) {
        mainHandler.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return@post
            if (show) {
                softKeyboardVisible = true
                canvasView.releaseHwPointerLock()
                imeEdit.requestFocus()
                imeEdit.resetBuffer()
                imm.showSoftInput(imeEdit, InputMethodManager.SHOW_IMPLICIT)
                WindowInsetsControllerCompat(window, imeEdit).show(WindowInsetsCompat.Type.ime())
            } else {
                softKeyboardVisible = false
                manualKeyboardPinned = false
                imm.hideSoftInputFromWindow(imeEdit.windowToken, 0)
                WindowInsetsControllerCompat(window, imeEdit).hide(WindowInsetsCompat.Type.ime())
                canvasView.requestFocus()
                if (prefs.isolatePeripherals && !tempPointerUnlocked && controlOverlay.visibility != View.VISIBLE) {
                    canvasView.isolatePeripherals = true
                    canvasView.requestHwPointerLock()
                }
                enterImmersive()
            }
        }
    }

    private fun showQuickSettings() {
        canvasView.releaseHwPointerLock()
        val scrollWrap = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(12f), dp(20f), dp(8f))
        }
        scrollWrap.addView(box)

        // 1. Tốc độ chuột vật lý gắn ngoài (USB / Bluetooth)
        val hwSpeedLbl = TextView(this).apply {
            text = String.format("🖱 Tốc độ chuột gắn ngoài (USB/Bluetooth): %.1fx", canvasView.hwMouseSpeed)
            textSize = 13.5f
        }
        box.addView(hwSpeedLbl)
        box.addView(SeekBar(this).apply {
            max = 30 // 0.4x .. 3.4x
            progress = ((canvasView.hwMouseSpeed - 0.4f) * 10f).toInt().coerceIn(0, 30)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val sp = 0.4f + p * 0.1f
                    canvasView.hwMouseSpeed = sp
                    prefs.hwMouseSpeed = sp
                    hwSpeedLbl.text = String.format("🖱 Tốc độ chuột gắn ngoài (USB/Bluetooth): %.1fx", sp)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        // 2. Tốc độ con lăn cuộn trang
        val scrollLbl = TextView(this).apply {
            text = String.format("⇅ Tốc độ cuộn chuột & thanh cuộn: %.2fx", canvasView.scrollSpeed)
            textSize = 13.5f
            setPadding(0, dp(8f), 0, 0)
        }
        box.addView(scrollLbl)
        box.addView(SeekBar(this).apply {
            max = 30 // 0.5x .. 3.5x
            progress = ((canvasView.scrollSpeed - 0.5f) * 10f).toInt().coerceIn(0, 30)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val sp = 0.5f + p * 0.1f
                    canvasView.scrollSpeed = sp
                    prefs.scrollSpeed = sp
                    scrollLbl.text = String.format("⇅ Tốc độ cuộn chuột & thanh cuộn: %.2fx", sp)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        // 3. Tốc độ Touchpad cảm ứng
        val tpSpeedLbl = TextView(this).apply {
            text = String.format("👆 Tốc độ chuột cảm ứng Touchpad: %.1fx", canvasView.mouseSpeed)
            textSize = 13.5f
            setPadding(0, dp(8f), 0, 0)
        }
        box.addView(tpSpeedLbl)
        box.addView(SeekBar(this).apply {
            max = 31 // 0.5x .. 3.6x
            progress = ((canvasView.mouseSpeed - 0.5f) * 10f).toInt().coerceIn(0, 31)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val sp = 0.5f + p * 0.1f
                    canvasView.mouseSpeed = sp
                    prefs.mouseSpeed = sp
                    tpSpeedLbl.text = String.format("👆 Tốc độ chuột cảm ứng Touchpad: %.1fx", sp)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        // Công tắc cô lập ngoại vi
        box.addView(Switch(this).apply {
            text = "🔒 Cô lập chuột & bàn phím rời (khóa gọn trong PC, chặn ảnh hưởng máy tính bảng)"
            isChecked = prefs.isolatePeripherals
            setPadding(0, dp(10f), 0, dp(6f))
            setOnCheckedChangeListener { _, chk ->
                prefs.isolatePeripherals = chk
                tempPointerUnlocked = false
                lockChip.text = lockChipLabel()
            }
        })

        // Gia tốc chuột gắn ngoài
        box.addView(Switch(this).apply {
            text = "Gia tốc thông minh cho chuột rời trên màn 4K"
            isChecked = prefs.hwMouseAccel
            setPadding(0, dp(4f), 0, dp(6f))
            setOnCheckedChangeListener { _, chk ->
                prefs.hwMouseAccel = chk
                canvasView.hwMouseAccel = chk
            }
        })

        // Thanh cuộn nổi trên màn hình
        if (!viewOnly) {
            box.addView(Switch(this).apply {
                text = "Hiện cụm nút cuộn nổi (▲ ⇅ ▼ + chuột giữa) trên màn hình"
                isChecked = prefs.showScrollPad
                setPadding(0, dp(4f), 0, dp(6f))
                setOnCheckedChangeListener { _, chk ->
                    prefs.showScrollPad = chk
                    scrollPad?.visibility = if (chk) View.VISIBLE else View.GONE
                    if (::scrollChip.isInitialized) {
                        scrollChip.text = if (chk) "⇅ Cuộn: Bật" else "⇅ Cuộn: Tắt"
                    }
                }
            })
        }

        box.addView(Switch(this).apply {
            text = "Tự bật bàn phím ảo khi chạm ô chữ (tự ẩn nếu đã gắn phím rời)"
            isChecked = prefs.autoIme
            setPadding(0, dp(4f), 0, dp(6f))
            setOnCheckedChangeListener { _, chk -> prefs.autoIme = chk }
        })

        box.addView(Switch(this).apply {
            text = "Dùng màn hình cảm ứng như Touchpad laptop"
            isChecked = canvasView.isTouchpad
            setPadding(0, dp(4f), 0, dp(10f))
            setOnCheckedChangeListener { _, chk ->
                canvasView.isTouchpad = chk
                prefs.isTouchpad = chk
                modeBtn.text = if (chk) "🖱 Touchpad" else "👆 Chạm"
            }
        })

        box.addView(TextView(this).apply {
            text = "Chất lượng hình ảnh & tốc độ khung:"
            textSize = 13.5f
            setPadding(0, dp(4f), 0, dp(4f))
        })

        var dlg: AlertDialog? = null
        val curPreset = prefs.presetIdx.coerceIn(0, PRESETS.lastIndex)
        for (i in PRESETS.indices) {
            val pr = PRESETS[i]
            val btn = TextView(this).apply {
                text = (if (i == curPreset) "●  " else "○  ") + pr.label
                textSize = 13.5f
                setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                setOnClickListener {
                    prefs.presetIdx = i
                    enqueueCmd(JSONObject().apply {
                        put("t", "cfg")
                        put("quality", pr.q)
                        put("scale", pr.scale)
                        put("fps", pr.fps)
                    })
                    dlg?.dismiss()
                }
            }
            box.addView(btn)
        }

        box.addView(TextView(this).apply {
            text = "🔍 Đặt lại thu phóng 100% & làm mới hình"
            setTextColor(Color.parseColor("#1F6FEB"))
            textSize = 13.5f
            setPadding(dp(8f), dp(10f), dp(8f), dp(6f))
            setOnClickListener {
                canvasView.resetZoom()
                enqueueCmd(JSONObject().put("t", "refresh"))
                dlg?.dismiss()
            }
        })

        dlg = AlertDialog.Builder(this)
            .setTitle("Ngoại vi tốc độ cao, Cuộn & Hình ảnh")
            .setView(scrollWrap)
            .setPositiveButton("Đóng", null)
            .setOnDismissListener {
                if (controlOverlay.visibility != View.VISIBLE && prefs.isolatePeripherals && !tempPointerUnlocked) {
                    canvasView.isolatePeripherals = true
                    canvasView.requestFocus()
                    canvasView.requestHwPointerLock()
                }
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

    private fun enqueueRaw(asciiJson: String) {
        rawQueue.offer(asciiJson)
        synchronized(sendWake) { sendWake.notify() }
    }

    private fun enqueueCmd(obj: JSONObject) {
        if (!cmdQueue.offer(obj)) {
            cmdQueue.poll()
            cmdQueue.offer(obj)
        }
        synchronized(sendWake) { sendWake.notify() }
    }

    private fun startSenderThread() {
        Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) } catch (_: Exception) {}
            val scratch = ByteArray(256)
            while (alive.get()) {
                val c = client
                if (c?.sock == null) {
                    synchronized(sendWake) {
                        try { sendWake.wait(60) } catch (_: InterruptedException) {}
                    }
                    continue
                }
                var sentAny = false
                try {
                    // 1. Đẩy toàn bộ phím cơ & nút bấm chuột độ trễ 0ms (Zero-GC)
                    while (true) {
                        val raw = rawQueue.poll() ?: break
                        LanLinkProto.sendRawJson(c.out, raw, scratch)
                        sentAny = true
                    }
                    // 2. Đẩy các lệnh JSON phức tạp (gõ chữ tiếng Việt, cấu hình, ping)
                    while (true) {
                        val cmd = cmdQueue.poll() ?: break
                        LanLinkProto.sendMsg(c.out, cmd)
                        sentAny = true
                    }
                    // 3. Gộp và đẩy tọa độ chuột mới nhất (không trễ đuôi dù chuột polling 1000Hz)
                    val mv = pendingMovePacked.getAndSet(NO_MOVE)
                    if (mv != NO_MOVE) {
                        LanLinkProto.sendRawJson(
                            c.out,
                            "{\"t\":\"mm\",\"x\":${unpackX(mv)},\"y\":${unpackY(mv)}}",
                            scratch
                        )
                        sentAny = true
                    }
                    // 4. Gộp xung con lăn dọc & ngang cực mượt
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
                        if (rawQueue.isEmpty() &&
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
        }, "LanLink-InputSender").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
    }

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

    private val sliceSlots = Array(24) { DecodeSlot() }

    private fun startStreamThread() {
        Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) } catch (_: Exception) {}
            val hdr8 = ByteArray(8)
            val hdrJsonBuf = ByteArray(16 * 1024)
            var payloadBuf = ByteArray(6 * 1024 * 1024)
            var frontBmp: Bitmap? = null
            var backBmp: Bitmap? = null
            var backCanvas: Canvas? = null
            val dstRect = Rect()
            val isLanTarget = !LanLinkProto.isRelayHost(host)

            while (alive.get()) {
                var c: LanClient? = null
                try {
                    setDotConnected(false)
                    val pr = PRESETS[prefs.presetIdx.coerceIn(0, PRESETS.lastIndex)]
                    c = LanClient(
                        host = host,
                        port = port,
                        password = password,
                        myName = prefs.myName,
                        relayAddr = prefs.relayAddr,
                        relayKey = prefs.relayKey
                    ).connect(if (isLanTarget) 2800 else 6500)

                    val req = JSONObject().apply {
                        put("op", "screen")
                        put("quality", pr.q)
                        put("scale", pr.scale)
                        put("fps", pr.fps)
                        put("view_only", viewOnly)
                        put("clip_auto", false)
                    }
                    LanLinkProto.sendMsg(c.out, req)
                    val okResp = LanLinkProto.recvMsg(c.inp, hdr8, null, hdrJsonBuf).header
                    if (!okResp.optBoolean("ok")) {
                        val err = okResp.optString("err", "Máy tính từ chối phiên màn hình")
                        mainHandler.post {
                            Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                            finish()
                        }
                        return@Thread
                    }

                    client = c
                    setDotConnected(true)
                    mainHandler.post {
                        if (prefs.isolatePeripherals && !tempPointerUnlocked && controlOverlay.visibility != View.VISIBLE) {
                            canvasView.isolatePeripherals = true
                            canvasView.requestFocus()
                            canvasView.requestHwPointerLock()
                        }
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
                                    // Khi đã gắn bàn phím vật lý vào máy tính bảng: KHÔNG tự bung bàn phím ảo che màn hình!
                                    if (wantShow && !hasPhysicalKeyboardAttached()) {
                                        manualKeyboardPinned = false
                                        showSoftKeyboard(true)
                                    } else if (!wantShow && !manualKeyboardPinned && softKeyboardVisible) {
                                        showSoftKeyboard(false)
                                    }
                                }
                            }
                            "p" -> {
                                val sw = h.optInt("sw", 1920)
                                val sh = h.optInt("sh", 1080)
                                val w = h.optInt("W", sw)
                                val hPx = h.optInt("H", sh)
                                val curArr = h.optJSONArray("cur")
                                val srvCx = if (curArr != null && curArr.length() >= 2) curArr.optInt(0) else null
                                val srvCy = if (curArr != null && curArr.length() >= 2) curArr.optInt(1) else null
                                val srvCt = h.optString("ct", "a")
                                val srvMb = h.optInt("mb", 0)
                                val srvKb = h.optString("kb", "")

                                val rects = h.optJSONArray("r")
                                if (rects != null && rects.length() > 0) {
                                    if (frontBmp == null || frontBmp.width != w || frontBmp.height != hPx) {
                                        frontBmp?.recycle()
                                        backBmp?.recycle()
                                        frontBmp = Bitmap.createBitmap(w, hPx, Bitmap.Config.ARGB_8888)
                                        backBmp = Bitmap.createBitmap(w, hPx, Bitmap.Config.ARGB_8888)
                                        backCanvas = Canvas(backBmp!!)
                                    } else {
                                        // Chép nền trước sang bộ đệm sau để UI 120Hz đọc frontBmp không bao giờ bị xé hình (Zero-Tearing)
                                        backCanvas!!.drawBitmap(frontBmp!!, 0f, 0f, null)
                                    }
                                    val count = rects.length()
                                    val raw = msg.payload
                                    if (count == 1) {
                                        val r = rects.getJSONArray(0)
                                        val len = r.getInt(4)
                                        val patch = sliceSlots[0].decode(raw, 0, len)
                                        if (patch != null) {
                                            dstRect.set(r.getInt(0), r.getInt(1), r.getInt(2), r.getInt(3))
                                            backCanvas!!.drawBitmap(patch, null, dstRect, null)
                                        }
                                    } else {
                                        val tasks = ArrayList<Callable<Pair<IntArray, Bitmap?>>>(count)
                                        var pos = 0
                                        for (i in 0 until count) {
                                            val r = rects.getJSONArray(i)
                                            val x0 = r.getInt(0)
                                            val y0 = r.getInt(1)
                                            val x1 = r.getInt(2)
                                            val y1 = r.getInt(3)
                                            val len = r.getInt(4)
                                            val sliceOff = pos
                                            val slotIdx = i % sliceSlots.size
                                            pos += len
                                            tasks.add(Callable {
                                                val b = sliceSlots[slotIdx].decode(raw, sliceOff, len)
                                                Pair(intArrayOf(x0, y0, x1, y1), b)
                                            })
                                        }
                                        val futures = decodePool.invokeAll(tasks)
                                        for (f in futures) {
                                            val (coords, patch) = f.get()
                                            if (patch != null) {
                                                dstRect.set(coords[0], coords[1], coords[2], coords[3])
                                                backCanvas!!.drawBitmap(patch, null, dstRect, null)
                                            }
                                        }
                                    }
                                    // Đảo buffer nguyên tử (Swap front <-> back)
                                    val tmp = frontBmp
                                    frontBmp = backBmp
                                    backBmp = tmp
                                    backCanvas = Canvas(backBmp!!)
                                    frames++
                                    bytesAcc += msg.payloadLen
                                }
                                if (frontBmp != null) {
                                    canvasView.updateFrame(frontBmp!!, sw, sh, srvCx, srvCy, srvCt, srvMb, srvKb)
                                }

                                val dt = System.currentTimeMillis() - statT0
                                if (dt >= 1000L) {
                                    val fpsVal = (frames * 1000f / dt).toInt()
                                    val bps = bytesAcc * 1000L / dt
                                    val pingStr = if (rttMs >= 0) "${rttMs}ms" else "…"
                                    val lockTag = if (canvasView.pointerCaptured) " · 🔒1000Hz" else ""
                                    val txt = "${fpsVal}fps · ${LanLinkProto.fmtSize(bps)}/s · $pingStr$lockTag"
                                    frames = 0
                                    bytesAcc = 0L
                                    statT0 = System.currentTimeMillis()
                                    mainHandler.post {
                                        if (controlOverlay.visibility == View.VISIBLE) {
                                            statsTxt.text = txt
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (ae: AuthException) {
                    setDotConnected(false)
                    mainHandler.post {
                        Toast.makeText(this, ae.message ?: "Sai mật khẩu", Toast.LENGTH_LONG).show()
                        finish()
                    }
                    return@Thread
                } catch (_: Exception) {
                    setDotConnected(false)
                } finally {
                    hwPressedVks.clear()
                    client = null
                    c?.close()
                }
                if (alive.get()) {
                    try { Thread.sleep(if (isLanTarget) 350L else 900L) } catch (_: InterruptedException) {}
                }
            }
        }, "LanLink-StreamReceiver").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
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
            if (prefs.isolatePeripherals && !tempPointerUnlocked && controlOverlay.visibility != View.VISIBLE && !softKeyboardVisible) {
                canvasView.isolatePeripherals = true
                canvasView.requestFocus()
                canvasView.requestHwPointerLock()
            }
        } else {
            releaseHwKeysOnly()
        }
    }

    override fun onStop() {
        releaseAllHeldInputs()
        super.onStop()
    }

    override fun onDestroy() {
        alive.set(false)
        canvasView.releaseHwPointerLock()
        synchronized(sendWake) { sendWake.notifyAll() }
        client?.close()
        decodePool.shutdownNow()
        try { decodePool.awaitTermination(200, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        super.onDestroy()
    }
}
