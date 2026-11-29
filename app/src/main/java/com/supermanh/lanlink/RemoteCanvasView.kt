package com.supermanh.lanlink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Khung hiển thị màn hình máy tính 60 FPS phần cứng +
 *  - Chế độ cô lập chuột gắn ngoài (Pointer Capture 1000Hz: khóa gọn trong app, chặn chuột phải thoát app, hỗ trợ đủ 5 nút + con lăn)
 *  - Chế độ Cảm ứng trực tiếp & Touchpad có gia tốc mượt cho màn 4K.
 */
class RemoteCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var isTouchpad: Boolean = false
    var viewOnly: Boolean = false
    var mouseSpeed: Float = 1.8f
    var hwMouseSpeed: Float = 1.3f
    var hwMouseAccel: Boolean = true
    var scrollSpeed: Float = 1.25f
    var isolatePeripherals: Boolean = true

    var onMouseMove: ((Int, Int) -> Unit)? = null
    // (btn, down, x, y, fromHwMouse)
    var onMouseBtn: ((String, Boolean, Int?, Int?, Boolean) -> Unit)? = null
    var onWheel: ((Int, Boolean) -> Unit)? = null
    var onTapCompleted: (() -> Unit)? = null

    private var frameBmp: Bitmap? = null
    private val bmpLock = Any()
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val drawMatrix = Matrix()

    var remoteSw: Int = 1920
    var remoteSh: Int = 1080
    private var curX: Float = 960f
    private var curY: Float = 540f
    private var cursorInitialized = false
    private var lastSrvCurX: Int = -1
    private var lastSrvCurY: Int = -1
    private var lastLocalInputMs: Long = 0L
    private var srvCursorType: String = "a"
    private var srvMouseMask: Int = 0
    private var srvKeyBadge: String = ""

    // Trạng thái chuột vật lý gắn ngoài
    var pointerCaptured: Boolean = false
        private set
    private var hwMouseSeen: Boolean = false
    private var hwBtnMask: Int = 0
    private var vWheelRem: Float = 0f
    private var hWheelRem: Float = 0f

    // Zoom & pan
    private var zoom = 1.0f
    private var panX = 0f
    private var panY = 0f

    // Vẽ con trỏ PC sắc nét 120Hz (hỗ trợ mũi tên, con trỏ chữ I, vòng sáng Click & HUD bàn phím PC)
    private val density = resources.displayMetrics.density.coerceAtLeast(1f)
    private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        setShadowLayer(3.5f * density, 1f * density, 1.5f * density, Color.argb(175, 0, 0, 0))
    }
    private val cursorStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(12, 16, 24)
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val clickRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD600")
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
    }
    private val hudBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 15, 23, 42)
        style = Paint.Style.FILL
    }
    private val hudBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12.5f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val hudRect = RectF()
    private val cursorPath = Path()

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val mainHandler = Handler(Looper.getMainLooper())

    // Gesture states (chạm ngón tay)
    private var multiTouch = false
    private var twoFingerTapCandidate = false
    private var twoFingerDownTime = 0L
    private var twoFingerScrollAccY = 0f
    private var twoFingerScrollAccX = 0f
    private var lastFocusX = 0f
    private var lastFocusY = 0f

    private var draggingLeft = false
    private var downViewX = 0f
    private var downViewY = 0f
    private var lastMoveX = 0f
    private var lastMoveY = 0f
    private var lastMoveTime = 0L
    private var movedBeyondSlop = false
    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var doubleTapDrag = false

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            defaultFocusHighlightEnabled = false
            setOnCapturedPointerListener { _, ev -> handleCapturedMouse(ev) }
        }
    }

    fun requestHwPointerLock() {
        if (!isolatePeripherals || viewOnly) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            post {
                if (hasWindowFocus() && isolatePeripherals && !viewOnly) {
                    requestFocus()
                    try { requestPointerCapture() } catch (_: Exception) {}
                }
            }
        }
    }

    fun releaseHwPointerLock() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && pointerCaptured) {
            try { releasePointerCapture() } catch (_: Exception) {}
        }
        pointerCaptured = false
    }

    override fun onPointerCaptureChange(hasCapture: Boolean) {
        super.onPointerCaptureChange(hasCapture)
        pointerCaptured = hasCapture
        if (!hasCapture && hwBtnMask != 0) {
            syncHwButtons(0)
        }
        invalidate()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && isolatePeripherals && !viewOnly) {
            requestHwPointerLock()
        }
    }

    private fun syncHwButtons(newMask: Int) {
        val diff = hwBtnMask xor newMask
        if (diff == 0) return
        hwBtnMask = newMask
        val x = curX.toInt()
        val y = curY.toInt()

        fun chk(bit: Int, name: String) {
            if ((diff and bit) != 0) {
                val isDown = (newMask and bit) != 0
                onMouseBtn?.invoke(name, isDown, x, y, true)
            }
        }

        chk(MotionEvent.BUTTON_PRIMARY, "l")
        chk(MotionEvent.BUTTON_SECONDARY, "r")
        chk(MotionEvent.BUTTON_TERTIARY, "m")
        // Nút hông chuột Back / Forward (hỗ trợ cả mã chuột chuẩn lẫn bút/chuột Bluetooth)
        val backBits = MotionEvent.BUTTON_BACK or MotionEvent.BUTTON_STYLUS_PRIMARY
        if ((diff and backBits) != 0) {
            onMouseBtn?.invoke("x1", (newMask and backBits) != 0, x, y, true)
        }
        val fwdBits = MotionEvent.BUTTON_FORWARD or MotionEvent.BUTTON_STYLUS_SECONDARY
        if ((diff and fwdBits) != 0) {
            onMouseBtn?.invoke("x2", (newMask and fwdBits) != 0, x, y, true)
        }
    }

    private fun handleMouseScroll(ev: MotionEvent) {
        val vs = ev.getAxisValue(MotionEvent.AXIS_VSCROLL)
        val hs = ev.getAxisValue(MotionEvent.AXIS_HSCROLL)
        if (vs != 0f) {
            vWheelRem += vs * 120f * scrollSpeed
            val steps = vWheelRem.toInt()
            if (steps != 0) {
                vWheelRem -= steps
                onWheel?.invoke(steps, false)
            }
        }
        if (hs != 0f) {
            hWheelRem += hs * 120f * scrollSpeed
            val steps = hWheelRem.toInt()
            if (steps != 0) {
                hWheelRem -= steps
                onWheel?.invoke(steps, true)
            }
        }
    }

    /**
     * Xử lý chuột vật lý ở chế độ Pointer Capture (1000Hz Raw Relative Delta - cô lập 100% khỏi máy tính bảng).
     */
    private fun handleCapturedMouse(ev: MotionEvent): Boolean {
        if (viewOnly) return true
        hwMouseSeen = true
        lastLocalInputMs = System.currentTimeMillis()
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                var dx = 0f
                var dy = 0f
                val hist = ev.historySize
                for (h in 0 until hist) {
                    dx += ev.getHistoricalX(h)
                    dy += ev.getHistoricalY(h)
                }
                dx += ev.x
                dy += ev.y
                if (dx != 0f || dy != 0f) {
                    val screenScale = (remoteSw / 1920f).coerceIn(1.0f, 2.1f)
                    val mag = hypot(dx, dy)
                    val accel = if (hwMouseAccel) (1.0f + 0.18f * min(mag / 12f, 2.5f)) else 1.0f
                    val gain = hwMouseSpeed * screenScale * accel
                    curX = (curX + dx * gain).coerceIn(0f, (remoteSw - 1).toFloat())
                    curY = (curY + dy * gain).coerceIn(0f, (remoteSh - 1).toFloat())
                    autoPanFollowCursor()
                    onMouseMove?.invoke(curX.toInt(), curY.toInt())
                    postInvalidateOnAnimation()
                }
                syncHwButtons(ev.buttonState)
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE,
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP -> {
                syncHwButtons(ev.buttonState)
            }
            MotionEvent.ACTION_SCROLL -> {
                handleMouseScroll(ev)
            }
        }
        return true
    }

    /**
     * Dự phòng khi tạm mở khóa Pointer Capture (vd đang mở thanh công cụ): vẫn bắt cuộn chuột, di chuột & chặn chuột phải thoát app.
     */
    override fun onGenericMotionEvent(ev: MotionEvent): Boolean {
        val isMouse = (ev.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (ev.source and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD
        if (isMouse && !viewOnly) {
            hwMouseSeen = true
            when (ev.actionMasked) {
                MotionEvent.ACTION_SCROLL -> {
                    handleMouseScroll(ev)
                    return true
                }
                MotionEvent.ACTION_HOVER_MOVE -> {
                    val (rx, ry) = viewToRemote(ev.x, ev.y)
                    curX = rx.toFloat()
                    curY = ry.toFloat()
                    onMouseMove?.invoke(rx, ry)
                    postInvalidateOnAnimation()
                    return true
                }
                MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                    val (rx, ry) = viewToRemote(ev.x, ev.y)
                    curX = rx.toFloat()
                    curY = ry.toFloat()
                    syncHwButtons(ev.buttonState)
                    if (isolatePeripherals && (ev.buttonState and MotionEvent.BUTTON_PRIMARY) != 0) {
                        requestHwPointerLock()
                    }
                    return true
                }
            }
        }
        return super.onGenericMotionEvent(ev)
    }

    private fun autoPanFollowCursor() {
        if (zoom <= 1.03f) return
        val (vx, vy) = remoteToView(curX, curY)
        val margin = 36f * density
        if (vx < margin) panX += (margin - vx)
        else if (vx > width - margin) panX -= (vx - (width - margin))
        if (vy < margin) panY += (margin - vy)
        else if (vy > height - margin) panY -= (vy - (height - margin))
        clampPan()
    }

    private val longPressRunnable = Runnable {
        if (!viewOnly && !multiTouch && !movedBeyondSlop && !draggingLeft) {
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            val (rx, ry) = if (isTouchpad) Pair(curX.toInt(), curY.toInt()) else viewToRemote(downViewX, downViewY)
            onMouseBtn?.invoke("r", true, rx, ry, false)
            onMouseBtn?.invoke("r", false, rx, ry, false)
            movedBeyondSlop = true
        }
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val factor = detector.scaleFactor
            if (abs(factor - 1f) < 0.008f) return false
            twoFingerTapCandidate = false
            val oldZoom = zoom
            zoom = (zoom * factor).coerceIn(1.0f, 6.0f)
            if (zoom != oldZoom) {
                val fx = detector.focusX
                val fy = detector.focusY
                val ratio = zoom / oldZoom
                panX = fx - (fx - panX) * ratio
                panY = fy - (fy - panY) * ratio
                clampPan()
                invalidate()
            }
            return true
        }
    })

    fun updateFrame(
        bmp: Bitmap,
        sw: Int,
        sh: Int,
        srvCurX: Int?,
        srvCurY: Int?,
        curType: String = "a",
        mouseMask: Int = 0,
        keyBadge: String = ""
    ) {
        remoteSw = sw.coerceAtLeast(1)
        remoteSh = sh.coerceAtLeast(1)
        srvCursorType = curType
        srvMouseMask = mouseMask
        srvKeyBadge = keyBadge
        if (!cursorInitialized) {
            curX = (srvCurX ?: (remoteSw / 2)).toFloat()
            curY = (srvCurY ?: (remoteSh / 2)).toFloat()
            lastSrvCurX = srvCurX ?: -1
            lastSrvCurY = srvCurY ?: -1
            cursorInitialized = true
        } else if (srvCurX != null && srvCurY != null) {
            val srvMoved = (srvCurX != lastSrvCurX || srvCurY != lastSrvCurY)
            lastSrvCurX = srvCurX
            lastSrvCurY = srvCurY
            // Đồng bộ tức thì khi người dùng cầm chuột cắm trực tiếp ở PC di chuyển
            if (srvMoved && (System.currentTimeMillis() - lastLocalInputMs) > 120L) {
                curX = srvCurX.toFloat()
                curY = srvCurY.toFloat()
            } else if (!isTouchpad && !pointerCaptured && !hwMouseSeen) {
                curX = srvCurX.toFloat()
                curY = srvCurY.toFloat()
            }
        }
        synchronized(bmpLock) {
            frameBmp = bmp
        }
        postInvalidateOnAnimation()
    }

    fun currentCursor(): Pair<Int, Int> = Pair(curX.toInt(), curY.toInt())

    fun resetZoom() {
        zoom = 1.0f
        panX = 0f
        panY = 0f
        invalidate()
    }

    private fun baseFit(): FloatArray {
        val vw = width.toFloat().coerceAtLeast(1f)
        val vh = height.toFloat().coerceAtLeast(1f)
        val bw = (frameBmp?.width ?: remoteSw).toFloat().coerceAtLeast(1f)
        val bh = (frameBmp?.height ?: remoteSh).toFloat().coerceAtLeast(1f)
        val s = min(vw / bw, vh / bh)
        val dw = bw * s
        val dh = bh * s
        val ox = (vw - dw) * 0.5f
        val oy = (vh - dh) * 0.5f
        return floatArrayOf(s, ox, oy, dw, dh, bw, bh)
    }

    private fun clampPan() {
        if (zoom <= 1.001f) {
            panX = 0f
            panY = 0f
            return
        }
        val vw = width.toFloat()
        val vh = height.toFloat()
        val minX = vw - vw * zoom
        val minY = vh - vh * zoom
        panX = panX.coerceIn(minX, 0f)
        panY = panY.coerceIn(minY, 0f)
    }

    private fun viewToRemote(vx: Float, vy: Float): Pair<Int, Int> {
        val f = baseFit()
        val s = f[0] * zoom
        val ox = f[1] * zoom + panX
        val oy = f[2] * zoom + panY
        val bw = f[5]
        val bh = f[6]
        val bx = ((vx - ox) / s).coerceIn(0f, bw - 1f)
        val by = ((vy - oy) / s).coerceIn(0f, bh - 1f)
        val rx = (bx / bw * remoteSw).toInt().coerceIn(0, remoteSw - 1)
        val ry = (by / bh * remoteSh).toInt().coerceIn(0, remoteSh - 1)
        return Pair(rx, ry)
    }

    private fun remoteToView(rx: Float, ry: Float): Pair<Float, Float> {
        val f = baseFit()
        val s = f[0] * zoom
        val ox = f[1] * zoom + panX
        val oy = f[2] * zoom + panY
        val bw = f[5]
        val bh = f[6]
        val vx = ox + (rx / remoteSw) * bw * s
        val vy = oy + (ry / remoteSh) * bh * s
        return Pair(vx, vy)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.rgb(10, 10, 12))
        synchronized(bmpLock) {
            val bmp = frameBmp
            if (bmp != null && !bmp.isRecycled) {
                val f = baseFit()
                val s = f[0] * zoom
                val ox = f[1] * zoom + panX
                val oy = f[2] * zoom + panY
                drawMatrix.reset()
                drawMatrix.postScale(s, s)
                drawMatrix.postTranslate(ox, oy)
                canvas.drawBitmap(bmp, drawMatrix, bmpPaint)
            }
        }
        // Luôn hiển thị rõ nét con trỏ chuột PC (kể cả khi dùng chuột cắm ở PC, không gắn vào MTB)
        if (cursorInitialized && srvCursorType != "hide") {
            val (vx, vy) = remoteToView(curX, curY)
            val anyBtn = hwBtnMask or srvMouseMask
            if (anyBtn != 0) {
                clickRingPaint.color = if ((anyBtn and 1) != 0) Color.parseColor("#FFD600") else Color.parseColor("#00E5FF")
                canvas.drawCircle(vx, vy, 12f * density, clickRingPaint)
            }
            val sz = 6.2f * density
            cursorPath.reset()
            if (srvCursorType == "t") {
                // Con trỏ chữ I rõ nét khi đặt ở ô nhập văn bản trên PC
                val halfH = sz * 1.6f
                val barW = sz * 0.65f
                canvas.drawLine(vx - barW, vy - halfH, vx + barW, vy - halfH, cursorStroke)
                canvas.drawLine(vx - barW, vy + halfH, vx + barW, vy + halfH, cursorStroke)
                canvas.drawLine(vx, vy - halfH, vx, vy + halfH, cursorStroke)
                val innerI = Paint(cursorFill).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 1.4f * density
                }
                canvas.drawLine(vx - barW, vy - halfH, vx + barW, vy - halfH, innerI)
                canvas.drawLine(vx - barW, vy + halfH, vx + barW, vy + halfH, innerI)
                canvas.drawLine(vx, vy - halfH, vx, vy + halfH, innerI)
            } else {
                // Mũi tên chuẩn sắc nét độ tương phản cao
                cursorPath.moveTo(vx, vy)
                cursorPath.lineTo(vx, vy + sz * 3.15f)
                cursorPath.lineTo(vx + sz * 0.88f, vy + sz * 2.38f)
                cursorPath.lineTo(vx + sz * 1.48f, vy + sz * 3.62f)
                cursorPath.lineTo(vx + sz * 2.0f, vy + sz * 3.36f)
                cursorPath.lineTo(vx + sz * 1.40f, vy + sz * 2.15f)
                cursorPath.lineTo(vx + sz * 2.40f, vy + sz * 2.15f)
                cursorPath.close()
                canvas.drawPath(cursorPath, cursorFill)
                canvas.drawPath(cursorPath, cursorStroke)
            }
        }

        // Hiển thị rõ nét HUD phím & chuột đang thao tác ở PC
        if (srvKeyBadge.isNotEmpty()) {
            val label = "⌨ PC: $srvKeyBadge"
            val tw = hudTextPaint.measureText(label)
            val px = 12f * density
            val py = 7f * density
            val bw = tw + px * 2f
            val bh = hudTextPaint.textSize + py * 2f
            val bx = (width - bw) * 0.5f
            val by = (height - bh - 14f * density).coerceAtLeast(8f * density)
            hudRect.set(bx, by, bx + bw, by + bh)
            canvas.drawRoundRect(hudRect, 12f * density, 12f * density, hudBgPaint)
            canvas.drawRoundRect(hudRect, 12f * density, 12f * density, hudBorderPaint)
            val fm = hudTextPaint.fontMetrics
            val ty = by + (bh - (fm.descent - fm.ascent)) * 0.5f - fm.ascent
            canvas.drawText(label, bx + px, ty, hudTextPaint)
        }
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        lastLocalInputMs = System.currentTimeMillis()
        // Nếu sự kiện đến từ chuột vật lý khi chưa khóa Pointer Capture -> xử lý chuẩn chuột, khóa lại ngay và không gây Back!
        if (ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE ||
            (ev.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
        ) {
            if (viewOnly) return true
            hwMouseSeen = true
            val (rx, ry) = viewToRemote(ev.x, ev.y)
            curX = rx.toFloat()
            curY = ry.toFloat()
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_MOVE -> {
                    onMouseMove?.invoke(rx, ry)
                    syncHwButtons(ev.buttonState)
                    postInvalidateOnAnimation()
                    if (ev.actionMasked == MotionEvent.ACTION_UP && isolatePeripherals) {
                        requestHwPointerLock()
                    }
                }
            }
            return true
        }

        scaleDetector.onTouchEvent(ev)
        val now = ev.eventTime

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                multiTouch = false
                twoFingerTapCandidate = false
                movedBeyondSlop = false
                downViewX = ev.x
                downViewY = ev.y
                lastMoveX = ev.x
                lastMoveY = ev.y
                lastMoveTime = now

                if (!viewOnly) {
                    val dtTap = now - lastTapTime
                    val nearLastTap = hypot(ev.x - lastTapX, ev.y - lastTapY) < touchSlop * 2.5f
                    if (isTouchpad && dtTap < 280L && nearLastTap) {
                        doubleTapDrag = true
                        draggingLeft = true
                        onMouseBtn?.invoke("l", true, curX.toInt(), curY.toInt(), false)
                    } else {
                        doubleTapDrag = false
                        mainHandler.postDelayed(longPressRunnable, 310L)
                    }
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (draggingLeft) {
                    draggingLeft = false
                    doubleTapDrag = false
                    onMouseBtn?.invoke("l", false, curX.toInt(), curY.toInt(), false)
                }
                multiTouch = true
                if (ev.pointerCount == 2) {
                    twoFingerTapCandidate = true
                    twoFingerDownTime = now
                    twoFingerScrollAccY = 0f
                    twoFingerScrollAccX = 0f
                    lastFocusX = (ev.getX(0) + ev.getX(1)) * 0.5f
                    lastFocusY = (ev.getY(0) + ev.getY(1)) * 0.5f
                } else {
                    twoFingerTapCandidate = false
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (multiTouch && ev.pointerCount >= 2) {
                    val fx = (ev.getX(0) + ev.getX(1)) * 0.5f
                    val fy = (ev.getY(0) + ev.getY(1)) * 0.5f
                    val dx = fx - lastFocusX
                    val dy = fy - lastFocusY
                    lastFocusX = fx
                    lastFocusY = fy
                    if (hypot(dx, dy) > touchSlop * 0.6f) {
                        twoFingerTapCandidate = false
                    }
                    if (!scaleDetector.isInProgress) {
                        if (zoom > 1.03f && !isTouchpad) {
                            panX += dx
                            panY += dy
                            clampPan()
                            invalidate()
                        } else if (!viewOnly) {
                            val stepPx = (18f / scrollSpeed.coerceAtLeast(0.5f)) * density
                            twoFingerScrollAccY += dy
                            twoFingerScrollAccX += dx
                            while (abs(twoFingerScrollAccY) >= stepPx) {
                                val dir = if (twoFingerScrollAccY > 0) 120 else -120
                                onWheel?.invoke(dir, false)
                                twoFingerScrollAccY -= if (twoFingerScrollAccY > 0) stepPx else -stepPx
                            }
                            while (abs(twoFingerScrollAccX) >= stepPx * 1.3f) {
                                val dir = if (twoFingerScrollAccX > 0) -120 else 120
                                onWheel?.invoke(dir, true)
                                twoFingerScrollAccX -= if (twoFingerScrollAccX > 0) stepPx * 1.3f else -stepPx * 1.3f
                            }
                        }
                    }
                    return true
                }

                if (multiTouch || viewOnly) return true

                val dxTotal = ev.x - downViewX
                val dyTotal = ev.y - downViewY
                if (!movedBeyondSlop && hypot(dxTotal, dyTotal) > touchSlop * 0.75f) {
                    movedBeyondSlop = true
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!isTouchpad && !draggingLeft) {
                        val (sx, sy) = viewToRemote(downViewX, downViewY)
                        curX = sx.toFloat()
                        curY = sy.toFloat()
                        draggingLeft = true
                        onMouseBtn?.invoke("l", true, sx, sy, false)
                    }
                }

                if (movedBeyondSlop || doubleTapDrag) {
                    if (isTouchpad) {
                        val ddx = ev.x - lastMoveX
                        val ddy = ev.y - lastMoveY
                        val dt = (now - lastMoveTime).coerceAtLeast(1L).toFloat()
                        val velDpMs = (hypot(ddx, ddy) / density) / dt
                        val screenScale = (remoteSw / 1920f).coerceIn(1.0f, 2.2f)
                        val accel = 1.0f + 0.55f * min(velDpMs, 4.2f)
                        val gain = (mouseSpeed * screenScale * accel) / density * 1.45f
                        curX = (curX + ddx * gain).coerceIn(0f, (remoteSw - 1).toFloat())
                        curY = (curY + ddy * gain).coerceIn(0f, (remoteSh - 1).toFloat())
                        autoPanFollowCursor()
                        onMouseMove?.invoke(curX.toInt(), curY.toInt())
                        invalidate()
                    } else {
                        val (rx, ry) = viewToRemote(ev.x, ev.y)
                        curX = rx.toFloat()
                        curY = ry.toFloat()
                        onMouseMove?.invoke(rx, ry)
                    }
                    lastMoveX = ev.x
                    lastMoveY = ev.y
                    lastMoveTime = now
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (ev.pointerCount == 2 && twoFingerTapCandidate && !viewOnly && (now - twoFingerDownTime) < 280L) {
                    twoFingerTapCandidate = false
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    val (rx, ry) = if (isTouchpad) Pair(curX.toInt(), curY.toInt()) else viewToRemote(lastFocusX, lastFocusY)
                    onMouseBtn?.invoke("r", true, rx, ry, false)
                    onMouseBtn?.invoke("r", false, rx, ry, false)
                }
            }

            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (!multiTouch && !viewOnly) {
                    if (draggingLeft) {
                        draggingLeft = false
                        doubleTapDrag = false
                        val (rx, ry) = if (isTouchpad) Pair(curX.toInt(), curY.toInt()) else viewToRemote(ev.x, ev.y)
                        onMouseBtn?.invoke("l", false, rx, ry, false)
                    } else if (!movedBeyondSlop) {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        val (rx, ry) = if (isTouchpad) {
                            Pair(curX.toInt(), curY.toInt())
                        } else {
                            viewToRemote(ev.x, ev.y).also {
                                curX = it.first.toFloat()
                                curY = it.second.toFloat()
                            }
                        }
                        onMouseBtn?.invoke("l", true, rx, ry, false)
                        onMouseBtn?.invoke("l", false, rx, ry, false)
                        lastTapTime = now
                        lastTapX = ev.x
                        lastTapY = ev.y
                        onTapCompleted?.invoke()
                    }
                }
                if (isolatePeripherals) requestHwPointerLock()
                multiTouch = false
            }

            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (draggingLeft) {
                    draggingLeft = false
                    doubleTapDrag = false
                    onMouseBtn?.invoke("l", false, curX.toInt(), curY.toInt(), false)
                }
                multiTouch = false
            }
        }
        return true
    }
}
