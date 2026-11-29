package com.supermanh.lanlink

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
    }

    private lateinit var prefs: AppPrefs
    private lateinit var canvasView: RemoteCanvasView
    private lateinit var imeEdit: ImeCatcherEditText
    private lateinit var statusDot: View
    private lateinit var dotBg: GradientDrawable
    private lateinit var controlOverlay: LinearLayout
    private lateinit var modeBtn: TextView
    private lateinit var statsTxt: TextView

    private var host = ""
    private var port = LanLinkProto.PORT
    private var password = ""
    private var viewOnly = false

    private val alive = AtomicBoolean(true)
    private val connected = AtomicBoolean(false)
    private var client: LanClient? = null
    private var manualKeyboardPinned = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val decodeThreads = Runtime.getRuntime().availableProcessors().coerceIn(4, 8)
    private val decodePool = Executors.newFixedThreadPool(decodeThreads)

    // Hàng đợi gửi lệnh không trễ: gộp tọa độ di chuột (mm) mới nhất để không bao giờ bị trễ đuôi trên màn 120Hz
    private val pendingMove = AtomicReference<Pair<Int, Int>?>(null)
    private val cmdQueue = LinkedBlockingQueue<JSONObject>(512)
    private val sendWake = Object()

    // Phím giữ tổ hợp (Ctrl, Alt, Shift, Win)
    private val latchedMods = LinkedHashMap<Int, TextView>()
    private val activeModVks = LinkedHashSet<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = AppPrefs(this)

        host = intent.getStringExtra("host") ?: ""
        port = intent.getIntExtra("port", LanLinkProto.PORT)
        password = intent.getStringExtra("password") ?: ""
        viewOnly = intent.getBooleanExtra("view_only", false)
        if (host.isEmpty()) {
            finish()
            return
        }

        buildUi()
        enterImmersive()
        startSenderThread()
        startStreamThread()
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
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(10, 10, 12))
        }

        // 1. Ô bắt bàn phím ảo tiếng Việt ẩn (1x1px trong suốt để Android IME gắn vào không che màn hình)
        imeEdit = ImeCatcherEditText(this).apply {
            alpha = 0.01f
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.TRANSPARENT)
            isCursorVisible = false
            onSendText = { txt ->
                releaseLatchedModsIfNeeded(sendWithCombo = false)
                enqueueCmd(JSONObject().put("t", "tx").put("s", txt))
            }
            onSendVk = { vk ->
                sendKeyTapWithMods(vk)
            }
        }
        root.addView(imeEdit, FrameLayout.LayoutParams(dp(2f), dp(2f), Gravity.TOP or Gravity.START))

        // 2. Màn hình điều khiển chính (toàn màn hình, KHÔNG có thanh tiêu đề đỏ/xanh)
        canvasView = RemoteCanvasView(this).apply {
            isTouchpad = prefs.isTouchpad
            mouseSpeed = prefs.mouseSpeed
            this.viewOnly = this@ScreenActivity.viewOnly
            onMouseMove = { x, y ->
                pendingMove.set(Pair(x, y))
                synchronized(sendWake) { sendWake.notify() }
            }
            onMouseBtn = { b, down, x, y ->
                // Đẩy tọa độ di chuột đang chờ trước khi bấm chuột
                pendingMove.getAndSet(null)?.let { (mx, my) ->
                    enqueueCmd(JSONObject().put("t", "mm").put("x", mx).put("y", my))
                }
                val j = JSONObject().put("t", if (down) "md" else "mu").put("b", b)
                if (x != null && y != null) {
                    j.put("x", x).put("y", y)
                }
                enqueueCmd(j)
            }
            onWheel = { delta, horiz ->
                val j = JSONObject().put("t", "wh").put("d", delta)
                if (horiz) j.put("h", 1)
                enqueueCmd(j)
            }
        }
        root.addView(canvasView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 3. Khung phím cảm ứng & công cụ nổi bán trong suốt (có thể ẩn hoàn toàn chỉ chừa lại chấm tròn)
        controlOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(Color.argb(196, 18, 20, 26), 14f, Color.argb(70, 255, 255, 255), 1f)
            setPadding(dp(6f), dp(5f), dp(6f), dp(5f))
            visibility = View.GONE // Mặc định ẩn gọn để màn hình thoáng 100%, chạm chấm tròn để bật/tắt!
        }

        // Hàng 1: Công cụ nhanh
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val kbBtn = makeActionChip("⌨ Phím") {
            manualKeyboardPinned = true
            showSoftKeyboard(true)
        }
        topRow.addView(kbBtn)

        modeBtn = makeActionChip(if (prefs.isTouchpad) "🖱 Touchpad" else "👆 Chạm") {
            val next = !canvasView.isTouchpad
            canvasView.isTouchpad = next
            prefs.isTouchpad = next
            modeBtn.text = if (next) "🖱 Touchpad" else "👆 Chạm"
            Toast.makeText(
                this,
                if (next) "Chế độ Touchpad gia tốc (di như chuột laptop)" else "Chế độ Chạm trực tiếp",
                Toast.LENGTH_SHORT
            ).show()
        }
        topRow.addView(modeBtn)

        topRow.addView(makeActionChip("⚙ Chuột & Hình") { showQuickSettings() })
        topRow.addView(makeActionChip("🔄 Xoay") { toggleOrientation() })

        statsTxt = TextView(this).apply {
            text = "…"
            setTextColor(Color.argb(190, 210, 220, 235))
            textSize = 11f
            setPadding(dp(8f), 0, dp(8f), 0)
        }
        topRow.addView(statsTxt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        topRow.addView(makeActionChip("Ẩn") {
            controlOverlay.visibility = View.GONE
        })
        topRow.addView(makeActionChip("✕", bgColor = Color.argb(200, 180, 45, 45)) {
            finish()
        })
        controlOverlay.addView(topRow)

        // Hàng 2: Dải phím cảm ứng nhạy (hỗ trợ nhấn giữ lặp phím & giữ tổ hợp Ctrl/Alt/Shift/Win)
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
        root.addView(controlOverlay, overlayLp)

        // 4. CHẤM TRÒN NHỎ BÁO KẾT NỐI (Xanh lá = đang kết nối mượt, Đỏ = đang nối lại / mất kết nối)
        // Kéo thả tự do đến bất kỳ vị trí nào, chạm nhẹ = bật/tắt thanh phím nổi, giữ lâu = mở bàn phím ảo ngay!
        dotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#FF5252")) // Mới mở chưa xong bắt tay = Đỏ
            setStroke(dp(1.5f), Color.argb(190, 255, 255, 255))
        }
        statusDot = View(this).apply {
            background = dotBg
            elevation = dp(8f).toFloat()
        }
        setupDraggableDot(statusDot, root)
        val dotSize = dp(15f)
        val dotLp = FrameLayout.LayoutParams(dotSize, dotSize, Gravity.TOP or Gravity.END).apply {
            setMargins(dp(10f), dp(12f), dp(10f), dp(10f))
        }
        root.addView(statusDot, dotLp)

        setContentView(root)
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
                        controlOverlay.visibility =
                            if (controlOverlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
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
            textSize = 12f
            gravity = Gravity.CENTER
            background = roundBg(bgColor, 8f)
            setPadding(dp(9f), dp(5f), dp(9f), dp(5f))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = dp(5f)
            layoutParams = lp
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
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
                        mainHandler.postDelayed(this, 42L)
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
                            mainHandler.postDelayed(repeatRun, 300L)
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
                    enqueueCmd(JSONObject().put("t", "ku").put("vk", vk))
                } else {
                    activeModVks.add(vk)
                    background = onBg
                    enqueueCmd(JSONObject().put("t", "kd").put("vk", vk))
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
                        releaseLatchedModsIfNeeded(sendWithCombo = false)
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
        enqueueCmd(JSONObject().put("t", "kd").put("vk", vk))
        enqueueCmd(JSONObject().put("t", "ku").put("vk", vk))
        releaseLatchedModsIfNeeded(sendWithCombo = true)
    }

    private fun releaseLatchedModsIfNeeded(sendWithCombo: Boolean) {
        if (activeModVks.isEmpty()) return
        val copy = activeModVks.toList()
        activeModVks.clear()
        for (vk in copy) {
            enqueueCmd(JSONObject().put("t", "ku").put("vk", vk))
        }
        mainHandler.post {
            for ((_, tv) in latchedMods) {
                tv.background = roundBg(Color.argb(185, 50, 56, 72), 7f)
            }
        }
    }

    private fun showSoftKeyboard(show: Boolean) {
        mainHandler.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return@post
            if (show) {
                imeEdit.requestFocus()
                imeEdit.resetBuffer()
                imm.showSoftInput(imeEdit, InputMethodManager.SHOW_IMPLICIT)
                WindowInsetsControllerCompat(window, imeEdit).show(WindowInsetsCompat.Type.ime())
            } else {
                imm.hideSoftInputFromWindow(imeEdit.windowToken, 0)
                WindowInsetsControllerCompat(window, imeEdit).hide(WindowInsetsCompat.Type.ime())
                enterImmersive()
            }
        }
    }

    private fun showQuickSettings() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(14f), dp(20f), dp(8f))
        }

        val speedLbl = TextView(this).apply {
            text = String.format("Tốc độ chuột Touchpad: %.1fx", canvasView.mouseSpeed)
            textSize = 14f
        }
        box.addView(speedLbl)

        val seek = SeekBar(this).apply {
            max = 31 // 0.5x .. 3.6x
            progress = ((canvasView.mouseSpeed - 0.5f) * 10f).toInt().coerceIn(0, 31)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val sp = 0.5f + p * 0.1f
                    canvasView.mouseSpeed = sp
                    prefs.mouseSpeed = sp
                    speedLbl.text = String.format("Tốc độ chuột Touchpad: %.1fx", sp)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(seek)

        val swAutoIme = Switch(this).apply {
            text = "Tự bật bàn phím ảo khi chạm ô gõ chữ trên PC"
            isChecked = prefs.autoIme
            setPadding(0, dp(12f), 0, dp(8f))
            setOnCheckedChangeListener { _, chk -> prefs.autoIme = chk }
        }
        box.addView(swAutoIme)

        val swTouchpad = Switch(this).apply {
            text = "Dùng màn hình như Touchpad laptop"
            isChecked = canvasView.isTouchpad
            setPadding(0, dp(4f), 0, dp(12f))
            setOnCheckedChangeListener { _, chk ->
                canvasView.isTouchpad = chk
                prefs.isTouchpad = chk
                modeBtn.text = if (chk) "🖱 Touchpad" else "👆 Chạm"
            }
        }
        box.addView(swTouchpad)

        val presetHeader = TextView(this).apply {
            text = "Chất lượng hình ảnh & tốc độ khung:"
            textSize = 13.5f
            setPadding(0, dp(4f), 0, dp(4f))
        }
        box.addView(presetHeader)

        var dlg: AlertDialog? = null
        val curPreset = prefs.presetIdx.coerceIn(0, PRESETS.lastIndex)
        for (i in PRESETS.indices) {
            val pr = PRESETS[i]
            val btn = TextView(this).apply {
                text = (if (i == curPreset) "●  " else "○  ") + pr.label
                textSize = 13.5f
                setPadding(dp(8f), dp(9f), dp(8f), dp(9f))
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

        val resetZoomBtn = TextView(this).apply {
            text = "🔍 Đặt lại thu phóng 100% & làm mới hình"
            setTextColor(Color.parseColor("#1F6FEB"))
            textSize = 13.5f
            setPadding(dp(8f), dp(12f), dp(8f), dp(6f))
            setOnClickListener {
                canvasView.resetZoom()
                enqueueCmd(JSONObject().put("t", "refresh"))
                dlg?.dismiss()
            }
        }
        box.addView(resetZoomBtn)

        dlg = AlertDialog.Builder(this)
            .setTitle("Chuột, Phím & Hình ảnh (1Gbps)")
            .setView(box)
            .setPositiveButton("Đóng", null)
            .create()
        dlg.show()
    }

    private fun toggleOrientation() {
        requestedOrientation = if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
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
            while (alive.get()) {
                val c = client
                if (c?.sock == null) {
                    synchronized(sendWake) {
                        try { sendWake.wait(100) } catch (_: InterruptedException) {}
                    }
                    continue
                }
                var sentAny = false
                try {
                    while (true) {
                        val cmd = cmdQueue.poll() ?: break
                        LanLinkProto.sendMsg(c.out, cmd)
                        sentAny = true
                    }
                    val mv = pendingMove.getAndSet(null)
                    if (mv != null) {
                        LanLinkProto.sendMsg(c.out, JSONObject().put("t", "mm").put("x", mv.first).put("y", mv.second))
                        sentAny = true
                    }
                } catch (_: Exception) {
                    c.close()
                }
                if (!sentAny) {
                    synchronized(sendWake) {
                        if (cmdQueue.isEmpty() && pendingMove.get() == null) {
                            try { sendWake.wait(50) } catch (_: InterruptedException) {}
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

    private fun startStreamThread() {
        Thread({
            val hdr8 = ByteArray(8)
            var payloadBuf = ByteArray(4 * 1024 * 1024)
            var fullBmp: Bitmap? = null
            var fullCanvas: Canvas? = null
            val dstRect = Rect()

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
                    ).connect(7000)

                    val req = JSONObject().apply {
                        put("op", "screen")
                        put("quality", pr.q)
                        put("scale", pr.scale)
                        put("fps", pr.fps)
                        put("view_only", viewOnly)
                        put("clip_auto", false)
                    }
                    LanLinkProto.sendMsg(c.out, req)
                    val okResp = LanLinkProto.recvMsg(c.inp, hdr8).header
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

                        val msg = LanLinkProto.recvMsg(c.inp, hdr8, payloadBuf)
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
                                    if (wantShow) {
                                        manualKeyboardPinned = false
                                        showSoftKeyboard(true)
                                    } else if (!manualKeyboardPinned) {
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

                                val rects = h.optJSONArray("r")
                                if (rects != null && rects.length() > 0) {
                                    if (fullBmp == null || fullBmp.width != w || fullBmp.height != hPx) {
                                        fullBmp?.recycle()
                                        fullBmp = Bitmap.createBitmap(w, hPx, Bitmap.Config.ARGB_8888)
                                        fullCanvas = Canvas(fullBmp!!)
                                    }
                                    val count = rects.length()
                                    val raw = msg.payload
                                    if (count == 1) {
                                        val r = rects.getJSONArray(0)
                                        val len = r.getInt(4)
                                        val opts = BitmapFactory.Options().apply {
                                            inPreferredConfig = Bitmap.Config.ARGB_8888
                                        }
                                        val patch = BitmapFactory.decodeByteArray(raw, 0, len, opts)
                                        if (patch != null) {
                                            dstRect.set(r.getInt(0), r.getInt(1), r.getInt(2), r.getInt(3))
                                            fullCanvas!!.drawBitmap(patch, null, dstRect, null)
                                            patch.recycle()
                                        }
                                    } else {
                                        // Giải mã song song nhiều dải ảnh 4K trên tất cả nhân CPU điện thoại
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
                                            pos += len
                                            tasks.add(Callable {
                                                val opts = BitmapFactory.Options().apply {
                                                    inPreferredConfig = Bitmap.Config.ARGB_8888
                                                }
                                                val b = BitmapFactory.decodeByteArray(raw, sliceOff, len, opts)
                                                Pair(intArrayOf(x0, y0, x1, y1), b)
                                            })
                                        }
                                        val futures = decodePool.invokeAll(tasks)
                                        for (f in futures) {
                                            val (coords, patch) = f.get()
                                            if (patch != null) {
                                                dstRect.set(coords[0], coords[1], coords[2], coords[3])
                                                fullCanvas!!.drawBitmap(patch, null, dstRect, null)
                                                patch.recycle()
                                            }
                                        }
                                    }
                                    frames++
                                    bytesAcc += msg.payloadLen
                                }
                                if (fullBmp != null) {
                                    canvasView.updateFrame(fullBmp!!, sw, sh, srvCx, srvCy)
                                }

                                val dt = System.currentTimeMillis() - statT0
                                if (dt >= 1000L) {
                                    val fpsVal = (frames * 1000f / dt).toInt()
                                    val bps = bytesAcc * 1000L / dt
                                    val pingStr = if (rttMs >= 0) "${rttMs}ms" else "…"
                                    val txt = "${fpsVal}fps · ${LanLinkProto.fmtSize(bps)}/s · $pingStr"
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
                    client = null
                    c?.close()
                }
                if (alive.get()) {
                    try { Thread.sleep(1000L) } catch (_: InterruptedException) {}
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
        if (hasFocus) enterImmersive()
    }

    override fun onDestroy() {
        alive.set(false)
        synchronized(sendWake) { sendWake.notifyAll() }
        client?.close()
        decodePool.shutdownNow()
        try { decodePool.awaitTermination(200, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        super.onDestroy()
    }
}
