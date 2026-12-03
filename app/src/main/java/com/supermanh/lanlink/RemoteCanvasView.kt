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
 * Khung hiển thị màn hình máy tính 60–144Hz phần cứng Zero-GC +
 *  - Chế độ cô lập chuột gắn ngoài (Pointer Capture 1000Hz + kéo chuột xuyên vạch chia sang máy thứ 2)
 *  - Chế độ Cảm ứng trực tiếp & Touchpad gia tốc mượt cho màn 12.7" độ phân giải cao.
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

    // Hỗ trợ chế độ Chia đôi 2 máy trên màn 12.7"
    var isActiveSession: Boolean = true
    var showActiveBorder: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                postInvalidateOnAnimation()
            }
        }
    // 0 = tắt, +1 = máy kia nằm bên Phải (hoặc Dưới), -1 = máy kia nằm bên Trái (hoặc Trên)
    var edgeCrossNeighborDir: Int = 0
    var edgeCrossVertical: Boolean = false

    var onActivated: (() -> Unit)? = null
    var onEdgeCross: ((Float) -> Unit)? = null
    var onViewportChanged: ((Int, Int, Float) -> Unit)? = null

    var onMouseMove: ((Int, Int) -> Unit)? = null
    // (btn, down, x, y, fromHwMouse)
    var onMouseBtn: ((String, Boolean, Int?, Int?, Boolean) -> Unit)? = null
    var onWheel: ((Int, Boolean) -> Unit)? = null
    var onTapCompleted: (() -> Unit)? = null

    private var frameBmp: Bitmap? = null
    private val bmpLock = Any()
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val drawMatrix = Matrix()

    @Volatile
    var statusTitle: String = "⚡ Đang kết nối..."
    @Volatile
    var statusSub: String = ""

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
    private var edgePushAcc: Float = 0f

    // Zoom & pan
    private var zoom = 1.0f
    private var panX = 0f
    private var panY = 0f

    // Toàn bộ Paint & Path được cấp phát sẵn 1 lần (Zero-GC 144Hz, không dùng setShadowLayer gây fallback CPU)
    private val density = resources.displayMetrics.density.coerceAtLeast(1f)
    private val cursorShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(145, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val cursorStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(12, 16, 24)
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val innerIPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
    }
    private val clickRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD600")
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
    }
    private val activeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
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
        textSize = 12.0f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val statusTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E2E8F0")
        textSize = 14.5f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val statusSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 12.0f * density
        textAlign = Paint.Align.CENTER
    }
    private val hudRect = RectF()
    private val borderRect = RectF()
    private val cursorPath = Path()
    private val shadowPath = Path()

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val viewportNotifyRunnable = Runnable {
        if (width > 0 && height > 0) {
            val effW = (width * zoom).toInt().coerceAtLeast(320)
            val effH = (height * zoom).toInt().coerceAtLeast(240)
            onViewportChanged?.invoke(effW, effH, zoom)
        }
    }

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

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && (w != oldw || h != oldh)) {
            scheduleViewportNotify(60L)
        }
    }

    private fun scheduleViewportNotify(delayMs: Long) {
        mainHandler.removeCallbacks(viewportNotifyRunnable)
        mainHandler.postDelayed(viewportNotifyRunnable, delayMs)
    }

    fun setStatusOverlay(title: String, sub: String = "") {
        statusTitle = title
        statusSub = sub
        postInvalidateOnAnimation()
    }

    fun hasRenderedFrame(): Boolean = synchronized(bmpLock) { frameBmp != null }

    fun requestHwPointerLock() {
        if (!isActiveSession || !isolatePeripherals || viewOnly) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            post {
                if (hasWindowFocus() && isActiveSession && isolatePeripherals && !viewOnly) {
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
        edgePushAcc = 0f
    }

    override fun onPointerCaptureChange(hasCapture: Boolean) {
        super.onPointerCaptureChange(hasCapture)
        pointerCaptured = hasCapture
        edgePushAcc = 0f
        if (!hasCapture && hwBtnMask != 0) {
            syncHwButtons(0)
        }
        postInvalidateOnAnimation()
    }

    /**
     * Nhận con trỏ chuột bay xuyên từ máy bên cạnh sang đúng vị trí mép tương ứng.
     */
    fun placeCursorFromEdgeCross(entryEdgeDir: Int, vertical: Boolean, normPos: Float) {
        val clamped = normPos.coerceIn(0.02f, 0.98f)
        if (!vertical) {
            curX = if (entryEdgeDir < 0) 6f else (remoteSw - 7).coerceAtLeast(0).toFloat()
            curY = clamped * (remoteSh - 1).coerceAtLeast(1)
        } else {
            curX = clamped * (remoteSw - 1).coerceAtLeast(1)
            curY = if (entryEdgeDir < 0) 6f else (remoteSh - 7).coerceAtLeast(0).toFloat()
        }
        cursorInitialized = true
        hwMouseSeen = true
        edgePushAcc = 0f
        lastLocalInputMs = System.currentTimeMillis()
        autoPanFollowCursor()
        onMouseMove?.invoke(curX.toInt(), curY.toInt())
        postInvalidateOnAnimation()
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
     * Xử lý chuột vật lý ở chế độ Pointer Capture (1000Hz Raw Relative Delta + đi xuyên mép chia đôi 2 máy).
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
                    val rawNextX = curX + dx * gain
                    val rawNextY = curY + dy * gain

                    // Kiểm tra kéo chuột rời đi xuyên qua vạch chia sang máy thứ 2 (khi không nhấn giữ nút kéo cửa sổ)
                    val neighborDir = edgeCrossNeighborDir
                    if (neighborDir != 0 && hwBtnMask == 0 && zoom <= 1.05f && onEdgeCross != null) {
                        if (!edgeCrossVertical) {
                            if (neighborDir > 0 && rawNextX > remoteSw - 1) {
                                edgePushAcc += (rawNextX - (remoteSw - 1))
                                if (edgePushAcc >= 16f) {
                                    edgePushAcc = 0f
                                    val normY = (curY / (remoteSh - 1).coerceAtLeast(1)).coerceIn(0f, 1f)
                                    onEdgeCross?.invoke(normY)
                                    return true
                                }
                            } else if (neighborDir < 0 && rawNextX < 0f) {
                                edgePushAcc += -rawNextX
                                if (edgePushAcc >= 16f) {
                                    edgePushAcc = 0f
                                    val normY = (curY / (remoteSh - 1).coerceAtLeast(1)).coerceIn(0f, 1f)
                                    onEdgeCross?.invoke(normY)
                                    return true
                                }
                            } else {
                                edgePushAcc = 0f
                            }
                        } else {
                            if (neighborDir > 0 && rawNextY > remoteSh - 1) {
                                edgePushAcc += (rawNextY - (remoteSh - 1))
                                if (edgePushAcc >= 16f) {
                                    edgePushAcc = 0f
                                    val normX = (curX / (remoteSw - 1).coerceAtLeast(1)).coerceIn(0f, 1f)
                                    onEdgeCross?.invoke(normX)
                                    return true
                                }
                            } else if (neighborDir < 0 && rawNextY < 0f) {
                                edgePushAcc += -rawNextY
                                if (edgePushAcc >= 16f) {
                                    edgePushAcc = 0f
                                    val normX = (curX / (remoteSw - 1).coerceAtLeast(1)).coerceIn(0f, 1f)
                                    onEdgeCross?.invoke(normX)
                                    return true
                                }
                            } else {
                                edgePushAcc = 0f
                            }
                        }
                    }

                    curX = rawNextX.coerceIn(0f, (remoteSw - 1).toFloat())
                    curY = rawNextY.coerceIn(0f, (remoteSh - 1).toFloat())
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
     * Dự phòng khi tạm mở khóa Pointer Capture (vd đang mở thanh công cụ hoặc di chuột tự do trên 2 khung).
     */
    override fun onGenericMotionEvent(ev: MotionEvent): Boolean {
        val isMouse = (ev.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (ev.source and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD
        if (isMouse && !viewOnly) {
            hwMouseSeen = true
            when (ev.actionMasked) {
                MotionEvent.ACTION_SCROLL -> {
                    onActivated?.invoke()
                    handleMouseScroll(ev)
                    return true
                }
                MotionEvent.ACTION_HOVER_MOVE -> {
                    onActivated?.invoke()
                    val (rx, ry) = viewToRemote(ev.x, ev.y)
                    curX = rx.toFloat()
                    curY = ry.toFloat()
                    onMouseMove?.invoke(rx, ry)
                    postInvalidateOnAnimation()
                    return true
                }
                MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                    onActivated?.invoke()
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
                postInvalidateOnAnimation()
                scheduleViewportNotify(180L)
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

    fun updateRemoteStateOnly(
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
        if (srvCurX != null && srvCurY != null) {
            val srvMoved = (srvCurX != lastSrvCurX || srvCurY != lastSrvCurY)
            lastSrvCurX = srvCurX
            lastSrvCurY = srvCurY
            if (srvMoved && (System.currentTimeMillis() - lastLocalInputMs) > 120L) {
                curX = srvCurX.toFloat()
                curY = srvCurY.toFloat()
            } else if (!isTouchpad && !pointerCaptured && !hwMouseSeen) {
                curX = srvCurX.toFloat()
                curY = srvCurY.toFloat()
            }
        }
        postInvalidateOnAnimation()
    }

    fun currentCursor(): Pair<Int, Int> = Pair(curX.toInt(), curY.toInt())

    fun resetZoom() {
        zoom = 1.0f
        panX = 0f
        panY = 0f
        postInvalidateOnAnimation()
        scheduleViewportNotify(80L)
    }

    private fun baseFit(bmpW: Int? = null, bmpH: Int? = null): FloatArray {
        val vw = width.toFloat().coerceAtLeast(1f)
        val vh = height.toFloat().coerceAtLeast(1f)
        val bw = (bmpW ?: frameBmp?.width ?: remoteSw).toFloat().coerceAtLeast(1f)
        val bh = (bmpH ?: frameBmp?.height ?: remoteSh).toFloat().coerceAtLeast(1f)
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
        canvas.drawColor(Color.rgb(10, 12, 16))
        var hasBmp = false
        synchronized(bmpLock) {
            val bmp = frameBmp
            if (bmp != null && !bmp.isRecycled) {
                hasBmp = true
                val f = baseFit(bmp.width, bmp.height)
                val s = f[0] * zoom
                val ox = f[1] * zoom + panX
                val oy = f[2] * zoom + panY
                drawMatrix.reset()
                drawMatrix.postScale(s, s)
                drawMatrix.postTranslate(ox, oy)
                canvas.drawBitmap(bmp, drawMatrix, bmpPaint)
            }
        }

        if (!hasBmp && statusTitle.isNotEmpty()) {
            val cx = width * 0.5f
            val cy = height * 0.5f
            canvas.drawText(statusTitle, cx, cy - 6f * density, statusTitlePaint)
            if (statusSub.isNotEmpty()) {
                canvas.drawText(statusSub, cx, cy + 16f * density, statusSubPaint)
            }
        }

        // Con trỏ chuột PC sắc nét GPU Zero-GC 144Hz
        if (hasBmp && cursorInitialized && srvCursorType != "hide") {
            val (vx, vy) = remoteToView(curX, curY)
            val anyBtn = hwBtnMask or srvMouseMask
            if (anyBtn != 0) {
                clickRingPaint.color = if ((anyBtn and 1) != 0) Color.parseColor("#FFD600") else Color.parseColor("#00E5FF")
                canvas.drawCircle(vx, vy, 12f * density, clickRingPaint)
            }
            val sz = 6.0f * density
            if (srvCursorType == "t") {
                val halfH = sz * 1.6f
                val barW = sz * 0.65f
                canvas.drawLine(vx - barW, vy - halfH, vx + barW, vy - halfH, cursorStroke)
                canvas.drawLine(vx - barW, vy + halfH, vx + barW, vy + halfH, cursorStroke)
                canvas.drawLine(vx, vy - halfH, vx, vy + halfH, cursorStroke)
                canvas.drawLine(vx - barW, vy - halfH, vx + barW, vy - halfH, innerIPaint)
                canvas.drawLine(vx - barW, vy + halfH, vx + barW, vy + halfH, innerIPaint)
                canvas.drawLine(vx, vy - halfH, vx, vy + halfH, innerIPaint)
            } else {
                cursorPath.reset()
                cursorPath.moveTo(vx, vy)
                cursorPath.lineTo(vx, vy + sz * 3.15f)
                cursorPath.lineTo(vx + sz * 0.88f, vy + sz * 2.38f)
                cursorPath.lineTo(vx + sz * 1.48f, vy + sz * 3.62f)
                cursorPath.lineTo(vx + sz * 2.0f, vy + sz * 3.36f)
                cursorPath.lineTo(vx + sz * 1.40f, vy + sz * 2.15f)
                cursorPath.lineTo(vx + sz * 2.40f, vy + sz * 2.15f)
                cursorPath.close()
                shadowPath.set(cursorPath)
                shadowPath.offset(1.2f * density, 1.8f * density)
                canvas.drawPath(shadowPath, cursorShadowPaint)
                canvas.drawPath(cursorPath, cursorFill)
                canvas.drawPath(cursorPath, cursorStroke)
            }
        }

        // Hiển thị HUD phím đang thao tác ở PC
        if (srvKeyBadge.isNotEmpty()) {
            val label = "⌨ PC: $srvKeyBadge"
            val tw = hudTextPaint.measureText(label)
            val px = 11f * density
            val py = 6f * density
            val bw = tw + px * 2f
            val bh = hudTextPaint.textSize + py * 2f
            val bx = (width - bw) * 0.5f
            val by = (height - bh - 12f * density).coerceAtLeast(8f * density)
            hudRect.set(bx, by, bx + bw, by + bh)
            canvas.drawRoundRect(hudRect, 11f * density, 11f * density, hudBgPaint)
            canvas.drawRoundRect(hudRect, 11f * density, 11f * density, hudBorderPaint)
            val fm = hudTextPaint.fontMetrics
            val ty = by + (bh - (fm.descent - fm.ascent)) * 0.5f - fm.ascent
            canvas.drawText(label, bx + px, ty, hudTextPaint)
        }

        // Viền sáng mảnh nhận diện máy đang Active khi Chia đôi 2 máy trên màn 12.7"
        if (showActiveBorder) {
            val half = activeBorderPaint.strokeWidth * 0.5f
            borderRect.set(half, half, width - half, height - half)
            canvas.drawRect(borderRect, activeBorderPaint)
        }
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        lastLocalInputMs = System.currentTimeMillis()
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            onActivated?.invoke()
        }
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
                            postInvalidateOnAnimation()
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
                        postInvalidateOnAnimation()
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
                if (isolatePeripherals && isActiveSession) requestHwPointerLock()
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
