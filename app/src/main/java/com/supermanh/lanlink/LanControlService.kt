package com.supermanh.lanlink

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Dịch vụ Trợ năng (AccessibilityService) cho phép dùng CHUỘT & BÀN PHÍM trên PC
 * điều khiển trực tiếp Máy tính bảng Android qua LAN Link mà KHÔNG CẦN gắn chuột/phím vào MTB,
 * kèm hiển thị con trỏ chuột sắc nét + HUD bàn phím trực tiếp trên màn hình MTB.
 */
class LanControlService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: LanControlService? = null

        fun isEnabled(ctx: Context): Boolean {
            if (instance != null) return true
            return try {
                val enabled = Settings.Secure.getString(
                    ctx.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                enabled.contains("${ctx.packageName}/${LanControlService::class.java.name}") ||
                    enabled.contains("${ctx.packageName}/.LanControlService")
            } catch (_: Exception) {
                false
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var hudView: PcHudOverlayView? = null

    private var curX = 540f
    private var curY = 960f
    private var leftDown = false
    private var downX = 0f
    private var downY = 0f
    private var lastDragX = 0f
    private var lastDragY = 0f
    private var downTime = 0L
    private var dragging = false
    private var ctrlHeld = false
    private var shiftHeld = false

    private val hideOverlayRun = Runnable {
        hudView?.setVisibleState(false)
    }
    private val clearKeyBadgeRun = Runnable {
        hudView?.setKeyBadge("")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        LanServer.ensureStarted(applicationContext)
        setupOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        removeOverlay()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun setupOverlay() {
        mainHandler.post {
            if (hudView != null) return@post
            try {
                val wmgr = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm = wmgr
                val v = PcHudOverlayView(this)
                val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    flags,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
                wmgr.addView(v, lp)
                hudView = v
            } catch (_: Exception) {}
        }
    }

    private fun removeOverlay() {
        mainHandler.post {
            val v = hudView ?: return@post
            hudView = null
            try { wm?.removeView(v) } catch (_: Exception) {}
        }
    }

    fun screenSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        var w = dm.widthPixels.coerceAtLeast(1)
        var h = dm.heightPixels.coerceAtLeast(1)
        try {
            val wmgr = (wm ?: getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
            if (wmgr != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val b = wmgr.currentWindowMetrics.bounds
                    if (b.width() > 0 && b.height() > 0) {
                        w = b.width()
                        h = b.height()
                    }
                } else {
                    val pt = android.graphics.Point()
                    @Suppress("DEPRECATION")
                    wmgr.defaultDisplay.getRealSize(pt)
                    if (pt.x > 0 && pt.y > 0) {
                        w = pt.x
                        h = pt.y
                    }
                }
            }
        } catch (_: Exception) {}
        return Pair(w, h)
    }

    fun cursorPos(): Pair<Int, Int> = Pair(curX.toInt(), curY.toInt())

    private fun touchHud(pulse: Boolean = false, keyText: String? = null) {
        mainHandler.post {
            if (hudView == null) setupOverlay()
            hudView?.updateCursor(curX, curY, leftDown, pulse)
            if (keyText != null) {
                hudView?.setKeyBadge(keyText)
                mainHandler.removeCallbacks(clearKeyBadgeRun)
                mainHandler.postDelayed(clearKeyBadgeRun, 2200L)
            }
            mainHandler.removeCallbacks(hideOverlayRun)
            mainHandler.postDelayed(hideOverlayRun, 8000L)
        }
    }

    fun hideSessionHud() {
        leftDown = false
        ctrlHeld = false
        shiftHeld = false
        mainHandler.post {
            hudView?.setKeyBadge("")
            hudView?.setVisibleState(false)
        }
    }

    fun onPcMouseMove(x: Int, y: Int) {
        val (sw, sh) = screenSize()
        val nx = x.toFloat().coerceIn(0f, (sw - 1).toFloat())
        val ny = y.toFloat().coerceIn(0f, (sh - 1).toFloat())
        curX = nx
        curY = ny
        if (leftDown) {
            val distFromDown = hypot(nx - downX, ny - downY)
            if (!dragging && distFromDown > 14f * resources.displayMetrics.density.coerceAtLeast(1f)) {
                dragging = true
                lastDragX = downX
                lastDragY = downY
            }
        }
        touchHud(pulse = false)
    }

    fun onPcMouseBtn(btn: String, isDown: Boolean, x: Int?, y: Int?) {
        if (x != null && y != null) {
            val (sw, sh) = screenSize()
            curX = x.toFloat().coerceIn(0f, (sw - 1).toFloat())
            curY = y.toFloat().coerceIn(0f, (sh - 1).toFloat())
        }
        when (btn) {
            "l" -> {
                if (isDown) {
                    leftDown = true
                    dragging = false
                    downX = curX
                    downY = curY
                    lastDragX = curX
                    lastDragY = curY
                    downTime = System.currentTimeMillis()
                    touchHud(pulse = true, keyText = "🖱 Chuột trái")
                } else if (leftDown) {
                    leftDown = false
                    val dt = (System.currentTimeMillis() - downTime).coerceIn(25L, 1200L)
                    if (dragging || hypot(curX - downX, curY - downY) > 18f) {
                        dispatchSwipe(downX, downY, curX, curY, dt.coerceIn(90L, 480L))
                    } else {
                        val tapDur = if (dt >= 460L) 520L else 42L
                        dispatchTap(curX, curY, tapDur)
                    }
                    dragging = false
                    touchHud(pulse = true)
                }
            }
            "r", "x1" -> {
                if (isDown) {
                    touchHud(pulse = true, keyText = "🖱 Chuột phải ➔ Back")
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
            }
            "m" -> {
                if (isDown) {
                    touchHud(pulse = true, keyText = "🖱 Chuột giữa ➔ Home")
                    performGlobalAction(GLOBAL_ACTION_HOME)
                }
            }
            "x2" -> {
                if (isDown) {
                    touchHud(pulse = true, keyText = "🖱 Nút hông ➔ Đa nhiệm")
                    performGlobalAction(GLOBAL_ACTION_RECENTS)
                }
            }
        }
    }

    fun onPcWheel(delta: Int, horiz: Boolean) {
        if (delta == 0) return
        val (sw, sh) = screenSize()
        val dens = resources.displayMetrics.density.coerceAtLeast(1f)
        val dist = ((abs(delta) / 120f).coerceIn(0.6f, 3.2f)) * 135f * dens
        val sx = curX.coerceIn(40f, (sw - 40).toFloat().coerceAtLeast(40f))
        val sy = curY.coerceIn(60f, (sh - 60).toFloat().coerceAtLeast(60f))
        val ex: Float
        val ey: Float
        if (horiz) {
            // Cuộn ngang
            ex = (sx + (if (delta > 0) -dist else dist)).coerceIn(10f, (sw - 10).toFloat())
            ey = sy
        } else {
            // Cuộn lên (delta > 0) = kéo nội dung xuống (vuốt xuống), Cuộn xuống (delta < 0) = vuốt lên
            ex = sx
            ey = (sy + (if (delta > 0) dist else -dist)).coerceIn(10f, (sh - 10).toFloat())
        }
        touchHud(pulse = false, keyText = if (delta > 0) "⇅ Cuộn lên" else "⇅ Cuộn xuống")
        dispatchSwipe(sx, sy, ex, ey, 115L)
    }

    fun onPcText(text: String) {
        if (text.isEmpty()) return
        val preview = if (text.length > 18) text.take(18) + "…" else text
        touchHud(keyText = "⌨ $preview")
        mainHandler.post {
            val node = findEditableNode()
            if (node != null) {
                val existing = readNodeActualText(node)
                val selStart = node.textSelectionStart.let { if (it >= 0) it else existing.length }.coerceIn(0, existing.length)
                val selEnd = node.textSelectionEnd.let { if (it >= 0) it else selStart }.coerceIn(selStart, existing.length)
                val updated = existing.substring(0, selStart) + text + existing.substring(selEnd)
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
                }
                if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    val newPos = (selStart + text.length).coerceIn(0, updated.length)
                    val selArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newPos)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newPos)
                    }
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                    return@post
                }
                // Dự phòng cho WebView / khung soạn thảo đặc biệt: dán qua Clipboard
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("lanlink", text))
                node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
        }
    }

    fun onPcKey(vk: Int, isDown: Boolean) {
        when (vk) {
            0x11, 0xA2, 0xA3 -> { ctrlHeld = isDown; return }
            0x10, 0xA0, 0xA1 -> { shiftHeld = isDown; return }
        }
        if (!isDown) return

        // Lệnh điều hướng Android đặc biệt từ thanh công cụ PC
        when (vk) {
            0x1001 -> { touchHud(keyText = "◁ Back"); performGlobalAction(GLOBAL_ACTION_BACK); return }
            0x1002 -> { touchHud(keyText = "○ Home"); performGlobalAction(GLOBAL_ACTION_HOME); return }
            0x1003 -> { touchHud(keyText = "▢ Đa nhiệm"); performGlobalAction(GLOBAL_ACTION_RECENTS); return }
            0x1004 -> { touchHud(keyText = "🔔 Thông báo"); performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS); return }
            0x1005 -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    touchHud(keyText = "🔒 Khóa màn hình")
                    performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                }
                return
            }
        }

        if (ctrlHeld) {
            mainHandler.post {
                val node = findEditableNode()
                when (vk) {
                    0x41 -> { // Ctrl+A
                        touchHud(keyText = "⌨ Ctrl + A")
                        if (node != null) {
                            val len = readNodeActualText(node).length
                            val b = Bundle().apply {
                                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                            }
                            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, b)
                        }
                    }
                    0x43 -> { // Ctrl+C
                        touchHud(keyText = "⌨ Ctrl + C")
                        node?.performAction(AccessibilityNodeInfo.ACTION_COPY)
                    }
                    0x58 -> { // Ctrl+X
                        touchHud(keyText = "⌨ Ctrl + X")
                        node?.performAction(AccessibilityNodeInfo.ACTION_CUT)
                    }
                    0x56 -> { // Ctrl+V
                        touchHud(keyText = "⌨ Ctrl + V")
                        node?.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                    }
                }
            }
            return
        }

        mainHandler.post {
            when (vk) {
                0x1B -> { // Esc -> Back
                    touchHud(keyText = "⌨ Esc (Back)")
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                0x5B, 0x5C -> { // Phím Win -> Home
                    touchHud(keyText = "⌨ Win (Home)")
                    performGlobalAction(GLOBAL_ACTION_HOME)
                }
                0x08 -> { // Backspace
                    touchHud(keyText = "⌨ ⌫ Xóa")
                    val node = findEditableNode() ?: return@post
                    val txt = readNodeActualText(node)
                    if (txt.isEmpty()) return@post
                    val s0 = node.textSelectionStart.let { if (it >= 0) it else txt.length }.coerceIn(0, txt.length)
                    val s1 = node.textSelectionEnd.let { if (it >= 0) it else s0 }.coerceIn(s0, txt.length)
                    val (delFrom, delTo) = if (s1 > s0) {
                        Pair(s0, s1)
                    } else if (s0 > 0) {
                        val step = if (s0 >= 2 && Character.isSurrogatePair(txt[s0 - 2], txt[s0 - 1])) 2 else 1
                        Pair(s0 - step, s0)
                    } else {
                        return@post
                    }
                    val updated = txt.substring(0, delFrom) + txt.substring(delTo)
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
                    }
                    if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                        val b = Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, delFrom)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, delFrom)
                        }
                        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, b)
                    }
                }
                0x2E -> { // Delete
                    touchHud(keyText = "⌨ Del")
                    val node = findEditableNode() ?: return@post
                    val txt = readNodeActualText(node)
                    val s0 = node.textSelectionStart.let { if (it >= 0) it else txt.length }.coerceIn(0, txt.length)
                    val s1 = node.textSelectionEnd.let { if (it >= 0) it else s0 }.coerceIn(s0, txt.length)
                    val (delFrom, delTo) = if (s1 > s0) Pair(s0, s1) else if (s0 < txt.length) Pair(s0, s0 + 1) else return@post
                    val updated = txt.substring(0, delFrom) + txt.substring(delTo)
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
                    }
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                }
                0x0D -> { // Enter
                    touchHud(keyText = "⌨ Enter ↵")
                    val node = findEditableNode()
                    if (node != null) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !node.isMultiLine) {
                            if (node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                                return@post
                            }
                        }
                        if (node.isMultiLine) {
                            onPcText("\n")
                            return@post
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                        }
                    }
                }
                0x21 -> onPcWheel(+320, false) // PgUp
                0x22 -> onPcWheel(-320, false) // PgDn
                0x25, 0x27, 0x24, 0x23 -> { // Left / Right / Home / End trong ô nhập chữ
                    val node = findEditableNode() ?: return@post
                    val txt = readNodeActualText(node)
                    val cur = node.textSelectionEnd.let { if (it >= 0) it else txt.length }.coerceIn(0, txt.length)
                    val next = when (vk) {
                        0x25 -> (cur - 1).coerceAtLeast(0)
                        0x27 -> (cur + 1).coerceAtMost(txt.length)
                        0x24 -> 0
                        else -> txt.length
                    }
                    val b = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, if (shiftHeld) node.textSelectionStart.coerceIn(0, txt.length) else next)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, next)
                    }
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, b)
                }
                0x26 -> onPcWheel(+150, false) // Up
                0x28 -> onPcWheel(-150, false) // Down
            }
        }
    }

    fun onPcCombo(vks: List<Int>) {
        if (vks.size == 2 && (vks[0] == 0x11 || vks[0] == 0xA2)) {
            ctrlHeld = true
            onPcKey(vks[1], true)
            ctrlHeld = false
            return
        }
        for (vk in vks) onPcKey(vk, true)
        for (vk in vks.reversed()) onPcKey(vk, false)
    }

    private fun readNodeActualText(node: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) {
            return ""
        }
        return node.text?.toString().orEmpty()
    }

    private fun findEditableNode(): AccessibilityNodeInfo? {
        try {
            val f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (f != null && f.isEditable) return f
            val root = rootInActiveWindow ?: return f
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.add(root)
            while (stack.isNotEmpty()) {
                val n = stack.removeFirst()
                if (n.isEditable && n.isFocused) return n
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { stack.add(it) }
                }
            }
            return f
        } catch (_: Exception) {
            return null
        }
    }

    private fun dispatchTap(x: Float, y: Float, durationMs: Long) {
        mainHandler.post {
            try {
                val p = Path().apply { moveTo(x, y) }
                val g = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(p, 0L, durationMs))
                    .build()
                dispatchGesture(g, null, null)
            } catch (_: Exception) {}
        }
    }

    private fun dispatchSwipe(x0: Float, y0: Float, x1: Float, y1: Float, durationMs: Long) {
        mainHandler.post {
            try {
                val p = Path().apply {
                    moveTo(x0, y0)
                    lineTo(x1, y1)
                }
                val g = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(p, 0L, durationMs))
                    .build()
                dispatchGesture(g, null, null)
            } catch (_: Exception) {}
        }
    }

    /**
     * Lớp vẽ Con trỏ chuột PC siêu nét + Vòng sáng Click + Nhãn phím trực tiếp trên màn hình Máy tính bảng.
     */
    private class PcHudOverlayView(ctx: Context) : View(ctx) {
        private val density = resources.displayMetrics.density.coerceAtLeast(1f)
        private var cx = 300f
        private var cy = 300f
        private var activeVisible = false
        private var btnPressed = false
        private var pulseUntil = 0L
        private var keyBadge = ""

        private val cursorPath = Path()
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            setShadowLayer(4f * density, 1f * density, 1.5f * density, Color.argb(170, 0, 0, 0))
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(12, 16, 24)
            style = Paint.Style.STROKE
            strokeWidth = 2.1f * density
            strokeJoin = Paint.Join.ROUND
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * density
        }
        private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 17, 24, 39)
            style = Paint.Style.FILL
        }
        private val pillStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(110, 56, 189, 248)
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13f * density
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        private val rectTmp = RectF()

        fun updateCursor(x: Float, y: Float, down: Boolean, pulse: Boolean) {
            cx = x
            cy = y
            activeVisible = true
            btnPressed = down
            if (pulse) {
                pulseUntil = System.currentTimeMillis() + 180L
                postDelayed({ postInvalidateOnAnimation() }, 190L)
            }
            postInvalidateOnAnimation()
        }

        fun setKeyBadge(txt: String) {
            keyBadge = txt
            if (txt.isNotEmpty()) activeVisible = true
            postInvalidateOnAnimation()
        }

        fun setVisibleState(vis: Boolean) {
            activeVisible = vis
            postInvalidateOnAnimation()
        }

        override fun onDraw(canvas: Canvas) {
            if (!activeVisible) return

            // 1. Vòng sáng phản hồi khi bấm chuột PC
            val now = System.currentTimeMillis()
            if (btnPressed || now < pulseUntil) {
                ringPaint.color = if (btnPressed) Color.parseColor("#FFD600") else Color.parseColor("#00E5FF")
                canvas.drawCircle(cx, cy, 13f * density, ringPaint)
            }

            // 2. Mũi tên con trỏ chuột PC độ phân giải cao (sắc nét trên màn 2K/4K)
            val s = 6.8f * density
            cursorPath.reset()
            cursorPath.moveTo(cx, cy)
            cursorPath.lineTo(cx, cy + s * 3.15f)
            cursorPath.lineTo(cx + s * 0.88f, cy + s * 2.38f)
            cursorPath.lineTo(cx + s * 1.48f, cy + s * 3.65f)
            cursorPath.lineTo(cx + s * 2.02f, cy + s * 3.38f)
            cursorPath.lineTo(cx + s * 1.40f, cy + s * 2.16f)
            cursorPath.lineTo(cx + s * 2.42f, cy + s * 2.16f)
            cursorPath.close()
            canvas.drawPath(cursorPath, fillPaint)
            canvas.drawPath(cursorPath, strokePaint)

            // 3. HUD hiển thị phím/chuột PC đang gõ (gọn phía trên giữa màn hình)
            if (keyBadge.isNotEmpty()) {
                val tw = textPaint.measureText(keyBadge)
                val padX = 14f * density
                val padY = 8f * density
                val bw = tw + padX * 2f
                val bh = textPaint.textSize + padY * 2f
                val bx = (width - bw) * 0.5f
                val by = 18f * density
                rectTmp.set(bx, by, bx + bw, by + bh)
                canvas.drawRoundRect(rectTmp, 14f * density, 14f * density, pillPaint)
                canvas.drawRoundRect(rectTmp, 14f * density, 14f * density, pillStroke)
                val fm = textPaint.fontMetrics
                val ty = by + (bh - (fm.descent - fm.ascent)) * 0.5f - fm.ascent
                canvas.drawText(keyBadge, bx + padX, ty, textPaint)
            }
        }
    }
}
