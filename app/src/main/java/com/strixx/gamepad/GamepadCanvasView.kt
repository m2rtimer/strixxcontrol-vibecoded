package com.strixx.gamepad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Канвасный контроллер с мультитачем, сеткой, формами кнопок и магнитным склеиванием.

 * Режимы:
 *  - игровой ([isEditMode] == false): обычные кнопки, toggle-кнопки, свайп-кнопки,
 *    виртуальный стик (WASD / оси Xbox), тачпад (MOUSE:dx:dy), триггеры, индикатор гиро;
 *  - редакторский ([isEditMode] == true): выбор элемента, перетаскивание, привязка к сетке,
 *    магнитное склеивание квадратных кнопок.
 */
class GamepadCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        /** Шаг сетки и привязки в долях экрана. */
        private const val GRID_STEP = 0.025f

        /** Порог срабатывания свайпа на кнопке (dp). */
        private const val SWIPE_THRESHOLD_DP = 35f

        /** Порог магнитного склеивания квадратных кнопок (dp). */
        private const val MAGNET_THRESHOLD_DP = 15f

        /** Дополнительный запас для попадания пальцем (dp). */
        private const val TOUCH_PADDING_DP = 10f

        /** Порог для перевода стика в нажатие клавиши WASD. */
        private const val STICK_KEY_THRESHOLD = 0.35f

        /** Минимальное изменение оси стика для отправки пакета. */
        private const val STICK_AXIS_EPSILON = 0.01f

        /** Время удержания короткого клика (свайп-команда), мс. */
        private const val CLICK_HOLD_MS = 40L

        private const val COLOR_GRID = 0x22FFFFFF
        private const val COLOR_ACCENT = 0xFF00E5FF.toInt()
        private const val COLOR_ACCENT_FILL = 0x4400E5FF
        private const val COLOR_SELECT = 0xFFFFFF00.toInt()
    }

    // ------------------------------------------------------------ свойства --

    /** Клиент отправки пакетов (тот же, что использует MainActivity). */
    var udpClient: UdpClient? = null

    /** Текущий профиль раскладки. */
    var profile: LayoutProfile = DefaultProfiles.createDefaultShooterProfile()
        set(value) {
            field = value
            pressedIds.clear()
            toggledIds.clear()
            stickPositions.clear()
            activePointers.clear()
            selectedElement = null
            lastAimState = false
            invalidate()
        }

    /** Режим редактирования раскладки. */
    var isEditMode: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            releaseAllPointers()
            invalidate()
        }

    /** Привязка координат к сетке в режиме редактирования. */
    var snapToGrid: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    /** Виброотклик при нажатии кнопок. */
    var hapticEnabled: Boolean = true

    /** Чувствительность тачпада (множитель дельты перемещения). */
    var touchpadSensitivity: Float = 1.5f

    /** Выделенный в редакторе элемент. */
    var selectedElement: ControlElement? = null
        set(value) {
            if (field === value) return
            field = value
            onElementSelected?.invoke(value)
            invalidate()
        }

    /** Колбэк при смене выделенного элемента. */
    var onElementSelected: ((ControlElement?) -> Unit)? = null

    /** Колбэк изменения состояния прицеливания (KEY:RMB или XBTN:LT). */
    var onAimStateChanged: ((Boolean) -> Unit)? = null

    // ------------------------------------------------------------- рисовка --

    private val density: Float = resources.displayMetrics.density

    private val fillPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val selectPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dashPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val tmpRect: RectF = RectF()

    // -------------------------------------------------------------- состояние --

    /** Состояние активного пальца. */
    private class PointerState(
        val elementId: String,
        var downX: Float,
        var downY: Float,
        var lastX: Float,
        var lastY: Float
    ) {
        var dragOffsetX: Float = 0f
        var dragOffsetY: Float = 0f
        var pressSent: Boolean = false
        val heldKeys: MutableSet<String> = HashSet()
        var lastAxisX: Float = 0f
        var lastAxisY: Float = 0f
        var remX: Float = 0f
        var remY: Float = 0f
    }

    private val activePointers: MutableMap<Int, PointerState> = HashMap()
    private val pressedIds: MutableSet<String> = HashSet()
    private val toggledIds: MutableSet<String> = HashSet()
    private val stickPositions: MutableMap<String, PointF> = HashMap()
    private var lastAimState: Boolean = false
    private val mainHandler: Handler = Handler(Looper.getMainLooper())

    init {
        isClickable = true
        setBackgroundColor(Color.BLACK)

        fillPaint.style = Paint.Style.FILL

        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeWidth = 2f * density

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.color = Color.WHITE

        gridPaint.style = Paint.Style.STROKE
        gridPaint.color = COLOR_GRID
        gridPaint.strokeWidth = 1f

        selectPaint.style = Paint.Style.STROKE
        selectPaint.color = COLOR_SELECT
        selectPaint.strokeWidth = 2f * density

        dashPaint.style = Paint.Style.STROKE
        dashPaint.pathEffect = DashPathEffect(floatArrayOf(8f * density, 6f * density), 0f)
        dashPaint.strokeWidth = 1.5f * density
    }

    // ---------------------------------------------------------- публичные методы --

    /** Добавляет новый элемент в профиль и выделяет его. */
    fun addElement(
        type: ControlType,
        shape: ButtonShape,
        command: String,
        label: String,
        xPct: Float = 0.5f,
        yPct: Float = 0.5f
    ): ControlElement {
        val isStick = type == ControlType.STICK
        val element = ControlElement(
            type = type,
            shape = shape,
            label = label,
            xPct = xPct,
            yPct = yPct,
            widthPct = if (isStick) 0.17f else 0.10f,
            heightPct = if (isStick) 0.38f else 0.22f,
            alpha = if (isStick) 0.35f else 0.6f,
            command = command
        )
        element.normalize()
        profile.elements.add(element)
        selectedElement = element
        invalidate()
        return element
    }

    /** Удаляет выделенный элемент. */
    fun deleteSelected(): Boolean {
        val sel = selectedElement ?: return false
        val removed = profile.elements.removeAll { it.id == sel.id }
        if (!removed) return false

        pressedIds.remove(sel.id)
        toggledIds.remove(sel.id)
        stickPositions.remove(sel.id)
        selectedElement = null
        updateAimState()
        invalidate()
        return true
    }

    /** Копирует выделенный элемент со смещением и выделяет копию. */
    fun duplicateSelected(): ControlElement? {
        val sel = selectedElement ?: return null
        val copyEl = sel.duplicateWithOffset(0.03f, 0.03f)
        profile.elements.add(copyEl)
        selectedElement = copyEl
        invalidate()
        return copyEl
    }

    /** Принудительно отпускает все пальцы и сбрасывает игровое состояние. */
    fun releaseAllPointers() {
        val states = ArrayList(activePointers.values)
        activePointers.clear()
        for (state in states) {
            val el = profile.findById(state.elementId)
            if (el == null) continue
            when (el.type) {
                ControlType.STICK -> releaseStick(el, state)
                ControlType.BUTTON, ControlType.TRIGGER -> releaseElement(el, state)
                else -> { }
            }
        }
        invalidate()
    }

    // ------------------------------------------------------------- геометрия --

    private fun elementRect(element: ControlElement, out: RectF) {
        val w = element.widthPct * width
        val h = element.heightPct * height
        val cx = element.xPct * width
        val cy = element.yPct * height
        out.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
    }

    private fun hitTest(x: Float, y: Float): ControlElement? {
        val pad = TOUCH_PADDING_DP * density
        for (i in profile.elements.indices.reversed()) {
            val element = profile.elements[i]
            elementRect(element, tmpRect)
            val left = tmpRect.left - pad
            val top = tmpRect.top - pad
            val right = tmpRect.right + pad
            val bottom = tmpRect.bottom + pad
            if (x >= left && x <= right && y >= top && y <= bottom) {
                return element
            }
        }
        return null
    }

    // ------------------------------------------------------------- отрисовка --

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)

        if (width <= 0 || height <= 0) return

        if (isEditMode && snapToGrid) {
            drawGrid(canvas)
        }

        for (element in profile.elements) {
            drawElement(canvas, element)
        }

        if (isEditMode) {
            val sel = selectedElement
            if (sel != null) {
                drawSelection(canvas, sel)
            }
        }
    }

    private fun drawGrid(canvas: Canvas) {
        val stepX = GRID_STEP * width
        val stepY = GRID_STEP * height
        if (stepX <= 0f || stepY <= 0f) return

        var x = stepX
        while (x < width) {
            canvas.drawLine(x, 0f, x, height.toFloat(), gridPaint)
            x += stepX
        }

        var y = stepY
        while (y < height) {
            canvas.drawLine(0f, y, width.toFloat(), y, gridPaint)
            y += stepY
        }
    }

    private fun drawElement(canvas: Canvas, element: ControlElement) {
        val rect = RectF()
        elementRect(element, rect)
        if (rect.width() <= 0f || rect.height() <= 0f) return

        val alpha = (element.alpha.coerceIn(0.05f, 1f) * 255f).toInt()
        val active = pressedIds.contains(element.id) || toggledIds.contains(element.id)

        if (active) {
            fillPaint.color = COLOR_ACCENT_FILL
            strokePaint.color = COLOR_ACCENT
        } else {
            fillPaint.color = Color.argb((alpha * 0.45f).toInt().coerceIn(8, 255), 255, 255, 255)
            strokePaint.color = Color.argb(alpha, 255, 255, 255)
        }
        strokePaint.strokeWidth = 2f * density

        when (element.shape) {
            ButtonShape.CIRCLE -> {
                canvas.drawOval(rect, fillPaint)
                canvas.drawOval(rect, strokePaint)
            }
            ButtonShape.SQUARE -> {
                canvas.drawRoundRect(rect, 16f, 16f, fillPaint)
                canvas.drawRoundRect(rect, 16f, 16f, strokePaint)
            }
        }

        val cx = (rect.left + rect.right) / 2f
        val cy = (rect.top + rect.bottom) / 2f

        when (element.type) {
            ControlType.STICK -> {
                val pos = stickPositions[element.id]
                val kx = pos?.x ?: 0f
                val ky = pos?.y ?: 0f
                val radius = min(rect.width(), rect.height()) / 2f
                val knobRadius = radius * 0.4f
                val travel = max(0f, radius - knobRadius)
                val knobCx = cx + kx * travel
                val knobCy = cy + ky * travel

                if (active) {
                    fillPaint.color = Color.argb(230, 255, 255, 255)
                } else {
                    fillPaint.color = Color.argb(alpha, 236, 240, 245)
                }
                canvas.drawCircle(knobCx, knobCy, knobRadius, fillPaint)

                strokePaint.color = if (active) COLOR_ACCENT else Color.argb(alpha, 40, 44, 48)
                canvas.drawCircle(knobCx, knobCy, knobRadius, strokePaint)

                textPaint.color = Color.argb(alpha, 255, 255, 255)
                drawLabel(
                    canvas,
                    element.displayLabel(),
                    cx,
                    cy + radius * 0.74f,
                    rect.width() * 0.9f,
                    13f * density
                )
            }

            ControlType.TOUCHPAD -> {
                dashPaint.color = Color.argb(alpha, 255, 255, 255)
                canvas.drawRoundRect(rect, 12f, 12f, dashPaint)
                textPaint.color = Color.argb(alpha, 255, 255, 255)
                drawLabel(
                    canvas,
                    element.displayLabel(),
                    cx,
                    cy,
                    rect.width() * 0.8f,
                    min(rect.height() * 0.35f, 16f * density)
                )
            }

            ControlType.GYRO_INDICATOR -> {
                textPaint.color = Color.argb(255, 0, 229, 255)
                drawLabel(
                    canvas,
                    if (element.displayLabel().isBlank()) "GYRO" else element.displayLabel(),
                    cx,
                    cy,
                    rect.width() * 0.8f,
                    min(rect.height() * 0.4f, 14f * density)
                )
            }

            ControlType.BUTTON, ControlType.TRIGGER -> {
                textPaint.color = Color.WHITE
                drawLabel(
                    canvas,
                    element.displayLabel(),
                    cx,
                    cy,
                    rect.width() * 0.86f,
                    min(rect.height() * 0.45f, 18f * density)
                )
            }
        }
    }

    private fun drawSelection(canvas: Canvas, element: ControlElement) {
        val rect = RectF()
        elementRect(element, rect)
        val inflate = 6f * density
        rect.inset(-inflate, -inflate)
        selectPaint.strokeWidth = 2f * density
        canvas.drawRoundRect(rect, 8f, 8f, selectPaint)
    }

    private fun drawLabel(
        canvas: Canvas,
        text: String,
        cx: Float,
        cy: Float,
        maxWidth: Float,
        maxTextSize: Float
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || maxWidth <= 0f || maxTextSize <= 0f) return

        var size = maxTextSize
        textPaint.textSize = size
        val widthPx = textPaint.measureText(trimmed)
        if (widthPx > maxWidth && widthPx > 0f) {
            size = maxTextSize * (maxWidth / widthPx)
            if (size < 8f) size = 8f
            textPaint.textSize = size
        }

        val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(trimmed, cx, baseline, textPaint)
    }

    // ------------------------------------------------------------- мультитач --

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> handlePointerDown(event, event.actionIndex)
            MotionEvent.ACTION_POINTER_DOWN -> handlePointerDown(event, event.actionIndex)
            MotionEvent.ACTION_MOVE -> handleMove(event)
            MotionEvent.ACTION_POINTER_UP -> handlePointerUp(event, event.actionIndex)
            MotionEvent.ACTION_UP -> handlePointerUp(event, event.actionIndex)
            MotionEvent.ACTION_CANCEL -> releaseAllPointers()
            else -> { }
        }
        return true
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun onDetachedFromWindow() {
        releaseAllPointers()
        super.onDetachedFromWindow()
    }

    private fun handlePointerDown(event: MotionEvent, index: Int) {
        val pointerId = event.getPointerId(index)
        val x = event.getX(index)
        val y = event.getY(index)

        val element = hitTest(x, y)
        if (element == null) {
            if (isEditMode) {
                selectedElement = null
            }
            return
        }

        if (isEditMode) {
            selectedElement = element
            val rect = RectF()
            elementRect(element, rect)
            val cx = (rect.left + rect.right) / 2f
            val cy = (rect.top + rect.bottom) / 2f

            val state = PointerState(element.id, x, y, x, y)
            state.dragOffsetX = cx - x
            state.dragOffsetY = cy - y
            activePointers[pointerId] = state
            invalidate()
            return
        }

        // Один палец на элемент.
        for (otherState in activePointers.values) {
            if (otherState.elementId == element.id) return
        }

        val state = PointerState(element.id, x, y, x, y)
        activePointers[pointerId] = state

        when (element.type) {
            ControlType.BUTTON, ControlType.TRIGGER -> {
                performHaptic()
                if (!element.hasSwipeCommands()) {
                    pressElement(element, state)
                }
            }

            ControlType.STICK -> {
                updateStick(element, state, x, y)
            }

            ControlType.TOUCHPAD -> {
                state.remX = 0f
                state.remY = 0f
            }

            ControlType.GYRO_INDICATOR -> { }
        }

        invalidate()
    }

    private fun handleMove(event: MotionEvent) {
        val count = event.pointerCount
        for (i in 0 until count) {
            val pointerId = event.getPointerId(i)
            val state = activePointers[pointerId] ?: continue
            val x = event.getX(i)
            val y = event.getY(i)

            val element = profile.findById(state.elementId) ?: continue

            if (isEditMode) {
                dragElement(element, x + state.dragOffsetX, y + state.dragOffsetY)
                state.lastX = x
                state.lastY = y
                continue
            }

            when (element.type) {
                ControlType.STICK -> updateStick(element, state, x, y)
                ControlType.TOUCHPAD -> updateTouchpad(state, x, y)
                else -> { }
            }

            state.lastX = x
            state.lastY = y
        }
    }

    private fun handlePointerUp(event: MotionEvent, index: Int) {
        val pointerId = event.getPointerId(index)
        val state = activePointers.remove(pointerId) ?: return

        val x = event.getX(index)
        val y = event.getY(index)

        val element = profile.findById(state.elementId)
        if (element == null) {
            invalidate()
            return
        }

        if (isEditMode) {
            invalidate()
            return
        }

        when (element.type) {
            ControlType.BUTTON, ControlType.TRIGGER -> {
                if (element.hasSwipeCommands()) {
                    val dx = x - state.downX
                    val dy = y - state.downY
                    val dist = hypot(dx, dy)
                    val threshold = SWIPE_THRESHOLD_DP * density

                    if (dist > threshold) {
                        val swipeCmd = pickSwipeCommand(element, dx, dy)
                        if (swipeCmd.isNotBlank()) {
                            clickCommand(swipeCmd)
                            invalidate()
                            return
                        }
                    }

                    // Обычный тап по кнопке со свайпами.
                    if (element.isToggle) {
                        pressElement(element, state)
                    } else {
                        clickCommand(element.command)
                    }
                } else {
                    releaseElement(element, state)
                }
            }

            ControlType.STICK -> releaseStick(element, state)
            ControlType.TOUCHPAD -> { }
            ControlType.GYRO_INDICATOR -> { }
        }

        invalidate()
    }

    // ---------------------------------------------------- игровая логика --

    private fun performHaptic() {
        if (!hapticEnabled) return
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun pressElement(element: ControlElement, state: PointerState) {
        val cmd = element.command.trim()

        if (element.isToggle) {
            if (toggledIds.contains(element.id)) {
                toggledIds.remove(element.id)
                if (cmd.isNotEmpty()) sendCommand(cmd, false)
            } else {
                toggledIds.add(element.id)
                if (cmd.isNotEmpty()) sendCommand(cmd, true)
            }
            updateAimState()
            return
        }

        pressedIds.add(element.id)
        state.pressSent = true
        if (cmd.isNotEmpty()) sendCommand(cmd, true)
        updateAimState()
    }

    private fun releaseElement(element: ControlElement, state: PointerState) {
        if (element.isToggle) return
        if (!state.pressSent) return

        state.pressSent = false
        pressedIds.remove(element.id)
        val cmd = element.command.trim()
        if (cmd.isNotEmpty()) sendCommand(cmd, false)
        updateAimState()
    }

    private fun pickSwipeCommand(element: ControlElement, dx: Float, dy: Float): String {
        return if (abs(dx) >= abs(dy)) {
            if (dx > 0f) element.swipeRightCmd else element.swipeLeftCmd
        } else {
            if (dy > 0f) element.swipeDownCmd else element.swipeUpCmd
        }
    }

    private fun isAimCommand(cmd: String): Boolean {
        val c = cmd.trim().uppercase(Locale.US)
        return c == "KEY:RMB" || c == "XBTN:LT"
    }

    private fun updateAimState() {
        var aiming = false
        for (element in profile.elements) {
            if (!isAimCommand(element.command)) continue
            if (pressedIds.contains(element.id) || toggledIds.contains(element.id)) {
                aiming = true
                break
            }
        }

        if (aiming != lastAimState) {
            lastAimState = aiming
            onAimStateChanged?.invoke(aiming)
        }
    }

    private fun updateStick(element: ControlElement, state: PointerState, x: Float, y: Float) {
        val rect = RectF()
        elementRect(element, rect)
        val cx = (rect.left + rect.right) / 2f
        val cy = (rect.top + rect.bottom) / 2f
        val radius = min(rect.width(), rect.height()) / 2f
        if (radius <= 0f) return

        var nx = (x - cx) / radius
        var ny = (y - cy) / radius
        val mag = hypot(nx, ny)
        if (mag > 1f) {
            nx /= mag
            ny /= mag
        }

        val pos = stickPositions[element.id] ?: PointF(0f, 0f)
        pos.x = nx
        pos.y = ny
        stickPositions[element.id] = pos

        val cmd = element.command.trim().uppercase(Locale.US)
        val isAxis = cmd.startsWith("XAXIS") || cmd.contains("XBOX") ||
            cmd.contains("LX") || cmd.contains("RX")

        if (isAxis) {
            val axisXName = if (cmd.contains("RX")) "RX" else "LX"
            val axisYName = if (cmd.contains("RX")) "RY" else "LY"

            val axisXValue = round3(nx)
            val axisYValue = round3(-ny) // экран: вверх = -Y, стик: вверх = +Y

            if (abs(axisXValue - state.lastAxisX) >= STICK_AXIS_EPSILON ||
                (axisXValue == 0f && state.lastAxisX != 0f)
            ) {
                state.lastAxisX = axisXValue
                sendRaw("XAXIS:$axisXName:" + format3(axisXValue))
            }

            if (abs(axisYValue - state.lastAxisY) >= STICK_AXIS_EPSILON ||
                (axisYValue == 0f && state.lastAxisY != 0f)
            ) {
                state.lastAxisY = axisYValue
                sendRaw("XAXIS:$axisYName:" + format3(axisYValue))
            }
        } else {
            emitWasd(state, nx, ny)
        }

        invalidate()
    }

    private fun emitWasd(state: PointerState, nx: Float, ny: Float) {
        val desired = ArrayList<String>(4)

        if (ny < -STICK_KEY_THRESHOLD) desired.add("KEY:W")
        if (ny > STICK_KEY_THRESHOLD) desired.add("KEY:S")
        if (nx < -STICK_KEY_THRESHOLD) desired.add("KEY:A")
        if (nx > STICK_KEY_THRESHOLD) desired.add("KEY:D")

        val iterator = state.heldKeys.iterator()
        while (iterator.hasNext()) {
            val held = iterator.next()
            if (!desired.contains(held)) {
                sendRaw("$held:0")
                iterator.remove()
            }
        }

        for (cmd in desired) {
            if (!state.heldKeys.contains(cmd)) {
                sendRaw("$cmd:1")
                state.heldKeys.add(cmd)
            }
        }
    }

    private fun releaseStick(element: ControlElement, state: PointerState) {
        for (cmd in state.heldKeys.toList()) {
            sendRaw("$cmd:0")
        }
        state.heldKeys.clear()

        val cmd = element.command.trim().uppercase(Locale.US)
        val isAxis = cmd.startsWith("XAXIS") || cmd.contains("XBOX") ||
            cmd.contains("LX") || cmd.contains("RX")

        if (isAxis) {
            val axisXName = if (cmd.contains("RX")) "RX" else "LX"
            val axisYName = if (cmd.contains("RX")) "RY" else "LY"

            if (state.lastAxisX != 0f) {
                sendRaw("XAXIS:$axisXName:0.000")
                state.lastAxisX = 0f
            }
            if (state.lastAxisY != 0f) {
                sendRaw("XAXIS:$axisYName:0.000")
                state.lastAxisY = 0f
            }
        }

        stickPositions.remove(element.id)
    }

    private fun updateTouchpad(state: PointerState, x: Float, y: Float) {
        val dx = x - state.lastX
        val dy = y - state.lastY

        state.remX += dx * touchpadSensitivity
        state.remY += dy * touchpadSensitivity

        val ix = state.remX.toInt()
        val iy = state.remY.toInt()
        state.remX -= ix
        state.remY -= iy

        if (ix != 0 || iy != 0) {
            sendRaw("MOUSE:$ix:$iy")
        }
    }

    // --------------------------------------------------- редактирование --

    private fun dragElement(element: ControlElement, cxPx: Float, cyPx: Float) {
        if (width <= 0 || height <= 0) return

        var x = cxPx / width
        var y = cyPx / height

        if (snapToGrid) {
            x = (x / GRID_STEP).roundToInt() * GRID_STEP
            y = (y / GRID_STEP).roundToInt() * GRID_STEP
        }

        val halfW = element.widthPct / 2f
        val halfH = element.heightPct / 2f
        x = x.coerceIn(halfW, 1f - halfW)
        y = y.coerceIn(halfH, 1f - halfH)

        if (element.shape == ButtonShape.SQUARE) {
            applyMagneticSnap(element, x, y)
        } else {
            element.xPct = x
            element.yPct = y
        }

        invalidate()
    }

    /**
     * Магнитное склеивание квадратных кнопок: если зазор между гранями меньше
     * MAGNET_THRESHOLD_DP, кнопка притягивается стык в стык и выравнивается по смежной оси.
     */
    private fun applyMagneticSnap(element: ControlElement, x: Float, y: Float) {
        val threshold = MAGNET_THRESHOLD_DP * density

        val w = element.widthPct * width
        val h = element.heightPct * height

        var bestX = x
        var bestY = y

        val cx = x * width
        val cy = y * height
        val left = cx - w / 2f
        val right = cx + w / 2f
        val top = cy - h / 2f
        val bottom = cy + h / 2f

        for (other in profile.elements) {
            if (other.id == element.id) continue
            if (other.shape != ButtonShape.SQUARE) continue

            val ow = other.widthPct * width
            val oh = other.heightPct * height
            val ocx = other.xPct * width
            val ocy = other.yPct * height
            val oLeft = ocx - ow / 2f
            val oRight = ocx + ow / 2f
            val oTop = ocy - oh / 2f
            val oBottom = ocy + oh / 2f

            // Горизонтальное соседство (перекрытие по вертикали).
            if (min(bottom, oBottom) - max(top, oTop) > 0f) {
                if (abs(right - oLeft) < threshold) {
                    bestX = (oLeft - w / 2f) / width
                    if (abs(top - oTop) < threshold) {
                        bestY = (oTop + h / 2f) / height
                    } else if (abs(bottom - oBottom) < threshold) {
                        bestY = (oBottom - h / 2f) / height
                    }
                } else if (abs(left - oRight) < threshold) {
                    bestX = (oRight + w / 2f) / width
                    if (abs(top - oTop) < threshold) {
                        bestY = (oTop + h / 2f) / height
                    } else if (abs(bottom - oBottom) < threshold) {
                        bestY = (oBottom - h / 2f) / height
                    }
                }
            }

            // Вертикальное соседство (перекрытие по горизонтали).
            if (min(right, oRight) - max(left, oLeft) > 0f) {
                if (abs(bottom - oTop) < threshold) {
                    bestY = (oTop - h / 2f) / height
                    if (abs(left - oLeft) < threshold) {
                        bestX = (oLeft + w / 2f) / width
                    } else if (abs(right - oRight) < threshold) {
                        bestX = (oRight - w / 2f) / width
                    }
                } else if (abs(top - oBottom) < threshold) {
                    bestY = (oBottom + h / 2f) / height
                    if (abs(left - oLeft) < threshold) {
                        bestX = (oLeft + w / 2f) / width
                    } else if (abs(right - oRight) < threshold) {
                        bestX = (oRight - w / 2f) / width
                    }
                }
            }
        }

        val halfW = element.widthPct / 2f
        val halfH = element.heightPct / 2f
        element.xPct = bestX.coerceIn(halfW, 1f - halfW)
        element.yPct = bestY.coerceIn(halfH, 1f - halfH)
    }

    // ---------------------------------------------------------- отправка --

    private fun sendCommand(cmd: String, pressed: Boolean) {
        val c = cmd.trim()
        if (c.isEmpty()) return

        if (c.contains(';')) {
            if (pressed) sendRaw(c)
            return
        }

        sendRaw(c + if (pressed) ":1" else ":0")
    }

    private fun clickCommand(cmd: String) {
        val c = cmd.trim()
        if (c.isEmpty()) return

        if (c.contains(';')) {
            sendRaw(c)
            return
        }

        sendRaw("$c:1")
        mainHandler.postDelayed({ sendRaw("$c:0") }, CLICK_HOLD_MS)
    }

    private fun sendRaw(packet: String) {
        val p = packet.trim()
        if (p.isEmpty()) return
        udpClient?.send(p)
    }

    private fun round3(value: Float): Float {
        return (value * 1000f).roundToInt() / 1000f
    }

    private fun format3(value: Float): String {
        return String.format(Locale.US, "%.3f", value)
    }
}
