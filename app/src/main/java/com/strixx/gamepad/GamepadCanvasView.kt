package com.strixx.gamepad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.Log
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Полностью канвасный контроллер с мультитачем.
 *
 * Возможности:
 *  - рисует чёрный фон #000000 и полупрозрачные серо-белые элементы в стиле мобильных шутеров;
 *  - поддерживает 5 типов элементов: BUTTON, STICK (WASD или оси Xbox), TAPZONE (свайпы),
 *    TRIGGER (аналоговый/цифровой), GYRO_INDICATOR (индикатор);
 *  - полноценный мультитач (ACTION_POINTER_DOWN / ACTION_POINTER_UP), один палец на элемент;
 *  - режим редактирования ([isEditMode]): перетаскивание элементов пальцем, выделение рамкой,
 *    удаление через [deleteSelected] / [deleteElement].
 *
 * Пакеты протокола отдаются наружу через [onPacket] (вызывается в UI-потоке, отправка в сеть
 * должна быть неблокирующей — см. UdpClient.send).
 */
class GamepadCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val TAG: String = "GamepadCanvasView"

        /** Порог направления для клавиатурного стика: sin(22.5°) ≈ 0.38. */
        private const val STICK_KEY_THRESHOLD: Float = 0.38f

        /** Минимальное изменение оси стика, отправляемое на сервер. */
        private const val STICK_AXIS_EPSILON: Float = 0.02f

        /** Ограничение размера одного пакета MOUSE за одно событие. */
        private const val MAX_TAP_PACKET: Int = 220

        /** Ограничение накопителя тачпада. */
        private const val MAX_TAP_ACCUM: Float = 6000f

        private const val COLOR_ACCENT: Int = 0xFF00E5FF.toInt()
    }

    // ----------------------------------------------------------------- поля ---

    private val density: Float = resources.displayMetrics.density

    private val scaledDensity: Float =
        resources.displayMetrics.density * resources.configuration.fontScale

    private val fillPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val crossPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridCenterPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val selectPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cornerPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dashPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bannerFillPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bannerTextPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hintPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val textFillPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textOutlinePaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val rect: RectF = RectF()
    private val scratch: RectF = RectF()
    private val selectRect: RectF = RectF()
    private val barRect: RectF = RectF()
    private val bannerRect: RectF = RectF()

    private var lastHalfW: Float = 0f
    private var lastHalfH: Float = 0f

    /** Профиль раскладки. null — элементов нет, показывается подсказка. */
    var profile: LayoutProfile? = null
        private set

    /** Куда уходят готовые пакеты протокола. Вызывается в UI-потоке. */
    var onPacket: ((String) -> Unit)? = null

    /** Профиль изменён в режиме редактирования (перетаскивание, удаление, добавление). */
    var onProfileChanged: ((LayoutProfile) -> Unit)? = null

    /** Изменилось выделение в режиме редактирования. */
    var onSelectionChanged: ((ControlElement?) -> Unit)? = null

    /** Шаг сетки привязки в процентах в режиме редактирования (0 — без привязки). */
    var snapStepPercent: Float = 1f

    /** Показывать сетку в режиме редактирования. */
    var showGridInEditMode: Boolean = true

    private var selectedId: String? = null

    /** Режим редактирования: элементы перетаскиваются, пакеты не отправляются. */
    var isEditMode: Boolean = false
        set(value) {
            if (field == value) return
            releaseAllTouches()
            field = value
            if (!value) {
                selectElement(null)
            }
            invalidate()
        }

    val selectedElementId: String?
        get() = selectedId

    val selectedElement: ControlElement?
        get() = findElement(selectedId)

    // --- мультитач ---

    private class TouchSlot(
        val elementId: String,
        val type: ControlType,
        var lastX: Float,
        var lastY: Float
    ) {
        var editDrag: Boolean = false
        var dragOffsetX: Float = 0f
        var dragOffsetY: Float = 0f
        val heldKeys: MutableSet<String> = HashSet()
        var axisXSent: Float = Float.NaN
        var axisYSent: Float = Float.NaN
        var accumX: Float = 0f
        var accumY: Float = 0f
    }

    private class RuntimeState {
        var pressed: Boolean = false
        var active: Boolean = false
        var value: Float = 0f
        var knobX: Float = 0f
        var knobY: Float = 0f
    }

    private val activePointers: HashMap<Int, TouchSlot> = HashMap()

    private val runtime: HashMap<String, RuntimeState> = HashMap()

    // --- гироскоп (для индикатора) ---

    private var gyroActive: Boolean = false
    private var gyroX: Float = 0f
    private var gyroY: Float = 0f

    init {
        isClickable = true
        setBackgroundColor(Color.BLACK)

        fillPaint.style = Paint.Style.FILL
        ringPaint.style = Paint.Style.STROKE
        crossPaint.style = Paint.Style.STROKE
        gridPaint.style = Paint.Style.STROKE
        gridPaint.strokeWidth = max(1f, 1f * density)
        gridPaint.color = Color.argb(26, 255, 255, 255)
        gridCenterPaint.style = Paint.Style.STROKE
        gridCenterPaint.strokeWidth = max(1f, 1.5f * density)
        gridCenterPaint.color = Color.argb(58, 0, 229, 255)

        selectPaint.style = Paint.Style.STROKE
        selectPaint.color = COLOR_ACCENT
        selectPaint.strokeWidth = 2f * density
        selectPaint.pathEffect = DashPathEffect(floatArrayOf(10f * density, 8f * density), 0f)

        cornerPaint.style = Paint.Style.STROKE
        cornerPaint.color = COLOR_ACCENT
        cornerPaint.strokeWidth = 3f * density

        dashPaint.style = Paint.Style.STROKE
        dashPaint.pathEffect = DashPathEffect(floatArrayOf(14f * density, 10f * density), 0f)

        bannerFillPaint.style = Paint.Style.FILL

        bannerTextPaint.textAlign = Paint.Align.LEFT
        bannerTextPaint.typeface = Typeface.DEFAULT_BOLD
        bannerTextPaint.style = Paint.Style.FILL

        hintPaint.textAlign = Paint.Align.CENTER
        hintPaint.style = Paint.Style.FILL
        hintPaint.typeface = Typeface.DEFAULT_BOLD

        textFillPaint.textAlign = Paint.Align.CENTER
        textFillPaint.typeface = Typeface.DEFAULT_BOLD
        textFillPaint.style = Paint.Style.FILL

        textOutlinePaint.textAlign = Paint.Align.CENTER
        textOutlinePaint.typeface = Typeface.DEFAULT_BOLD
        textOutlinePaint.style = Paint.Style.STROKE
    }

    // ------------------------------------------------------------ публичное ---

    fun setProfile(newProfile: LayoutProfile?) {
        releaseAllTouches()
        runtime.clear()
        profile = newProfile
        selectedId = null
        onSelectionChanged?.invoke(null)
        invalidate()
    }

    /** Обновить состояние индикатора гироскопа (вызывать из UI-потока). */
    fun setGyroState(active: Boolean, x: Float, y: Float) {
        val nx = if (x.isNaN() || x.isInfinite()) 0f else x.coerceIn(-1f, 1f)
        val ny = if (y.isNaN() || y.isInfinite()) 0f else y.coerceIn(-1f, 1f)
        if (active == gyroActive && nx == gyroX && ny == gyroY) return
        gyroActive = active
        gyroX = nx
        gyroY = ny
        invalidate()
    }

    fun hasGyroIndicator(): Boolean {
        val p = profile ?: return false
        for (element in p.elements) {
            if (element.type == ControlType.GYRO_INDICATOR) return true
        }
        return false
    }

    fun findElement(id: String?): ControlElement? {
        if (id == null) return null
        val p = profile ?: return null
        for (element in p.elements) {
            if (element.id == id) return element
        }
        return null
    }

    fun selectElement(id: String?) {
        if (selectedId == id) return
        selectedId = id
        onSelectionChanged?.invoke(findElement(id))
        invalidate()
    }

    /** Добавляет элемент в профиль (в конец = рисуется и ловится сверху). */
    fun addElement(element: ControlElement): ControlElement {
        val p = profile ?: return element
        element.normalize()
        if (element.id.isBlank()) {
            val used = HashSet<String>()
            for (existing in p.elements) used.add(existing.id)
            element.id = generateId(element.type, used)
        }
        p.elements.add(element)
        onProfileChanged?.invoke(p)
        invalidate()
        return element
    }

    fun deleteSelected(): Boolean {
        val id = selectedId ?: return false
        return deleteElement(id)
    }

    fun deleteElement(id: String): Boolean {
        val p = profile ?: return false
        releaseTouchesForElement(id)
        var index = -1
        for (i in p.elements.indices) {
            if (p.elements[i].id == id) {
                index = i
                break
            }
        }
        if (index < 0) return false

        p.elements.removeAt(index)
        runtime.remove(id)
        if (selectedId == id) {
            selectedId = null
            onSelectionChanged?.invoke(null)
        }
        onProfileChanged?.invoke(p)
        invalidate()
        return true
    }

    /** Отпускает все пальцы: отправляет ":0" для всех зажатых команд и обнуляет оси стиков. */
    fun releaseAllTouches() {
        if (activePointers.isEmpty()) return
        val slots = ArrayList<TouchSlot>(activePointers.values)
        activePointers.clear()
        for (slot in slots) {
            if (slot.editDrag) continue
            val element = findElement(slot.elementId) ?: continue
            endControl(element, slot)
        }
        invalidate()
    }

    fun resetRuntime() {
        runtime.clear()
        invalidate()
    }

    // -------------------------------------------------------------- геометрия ---

    private fun unitPx(): Float {
        if (width <= 0 || height <= 0) return 0f
        return min(width, height) / 100f
    }

    private fun radiusPx(element: ControlElement): Float {
        return element.radiusPercent.coerceIn(2f, 40f) * unitPx()
    }

    private fun halfExtentsPx(element: ControlElement) {
        val r = radiusPx(element)
        when (element.type) {
            ControlType.TAPZONE -> {
                lastHalfW = r * 1.85f
                lastHalfH = r * 1.05f
            }
            ControlType.TRIGGER -> {
                lastHalfW = r * 1.35f
                lastHalfH = r * 0.80f
            }
            else -> {
                lastHalfW = r
                lastHalfH = r
            }
        }
    }

    private fun boundsFor(element: ControlElement, out: RectF) {
        halfExtentsPx(element)
        val cx = element.xPercent / 100f * width
        val cy = element.yPercent / 100f * height
        out.set(cx - lastHalfW, cy - lastHalfH, cx + lastHalfW, cy + lastHalfH)
    }

    private fun hitTest(x: Float, y: Float): ControlElement? {
        val p = profile ?: return null
        val slop = 8f * density
        for (i in p.elements.size - 1 downTo 0) {
            val element = p.elements[i]
            boundsFor(element, scratch)
            val hit: Boolean = if (element.type == ControlType.TAPZONE ||
                element.type == ControlType.TRIGGER
            ) {
                val inflatedLeft = scratch.left - slop
                val inflatedTop = scratch.top - slop
                val inflatedRight = scratch.right + slop
                val inflatedBottom = scratch.bottom + slop
                x >= inflatedLeft && x <= inflatedRight &&
                    y >= inflatedTop && y <= inflatedBottom
            } else {
                val cx = (scratch.left + scratch.right) / 2f
                val cy = (scratch.top + scratch.bottom) / 2f
                val r = (scratch.right - scratch.left) / 2f + slop
                hypot(x - cx, y - cy) <= r
            }
            if (hit) return element
        }
        return null
    }

    // ---------------------------------------------------------------- touch ---

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (profile == null) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> handleDown(event, event.actionIndex)
            MotionEvent.ACTION_POINTER_DOWN -> handleDown(event, event.actionIndex)
            MotionEvent.ACTION_MOVE -> handleMove(event)
            MotionEvent.ACTION_POINTER_UP -> handleUp(event, event.actionIndex)
            MotionEvent.ACTION_UP -> handleUp(event, event.actionIndex)
            MotionEvent.ACTION_CANCEL -> releaseAllTouches()
            else -> {
                // прочие действия игнорируем
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun onDetachedFromWindow() {
        releaseAllTouches()
        super.onDetachedFromWindow()
    }

    private fun handleDown(event: MotionEvent, index: Int) {
        val p = profile ?: return

        val pointerId = event.getPointerId(index)
        if (activePointers.containsKey(pointerId)) return

        val x = event.getX(index)
        val y = event.getY(index)

        val element = hitTest(x, y)
        if (element == null) {
            if (isEditMode) selectElement(null)
            return
        }

        // Один палец на элемент.
        for (slot in activePointers.values) {
            if (slot.elementId == element.id) return
        }

        val slot = TouchSlot(element.id, element.type, x, y)

        if (isEditMode) {
            selectElement(element.id)
            if (element.locked) return

            halfExtentsPx(element)
            val cx = element.xPercent / 100f * width
            val cy = element.yPercent / 100f * height
            slot.editDrag = true
            slot.dragOffsetX = cx - x
            slot.dragOffsetY = cy - y
            activePointers[pointerId] = slot
            invalidate()
            return
        }

        activePointers[pointerId] = slot
        beginControl(element, slot, x, y, p)
        invalidate()
    }

    private fun handleMove(event: MotionEvent) {
        if (profile == null) return

        var changed = false
        val count = event.pointerCount

        for (i in 0 until count) {
            val pointerId = event.getPointerId(i)
            val slot = activePointers[pointerId] ?: continue
            val x = event.getX(i)
            val y = event.getY(i)

            if (slot.editDrag) {
                val element = findElement(slot.elementId) ?: continue
                moveElementTo(element, x + slot.dragOffsetX, y + slot.dragOffsetY)
                changed = true
                continue
            }

            val element = findElement(slot.elementId) ?: continue

            when (element.type) {
                ControlType.STICK -> {
                    updateStick(element, slot, x, y)
                    changed = true
                }
                ControlType.TAPZONE -> {
                    updateTapZone(element, slot, x, y)
                    changed = true
                }
                else -> {
                    slot.lastX = x
                    slot.lastY = y
                }
            }
        }

        if (changed) invalidate()
    }

    private fun handleUp(event: MotionEvent, index: Int) {
        val pointerId = event.getPointerId(index)
        val slot = activePointers.remove(pointerId) ?: return

        if (slot.editDrag) {
            val element = findElement(slot.elementId)
            if (element != null) {
                moveElementTo(element, event.getX(index) + slot.dragOffsetX,
                    event.getY(index) + slot.dragOffsetY)
                val p = profile
                if (p != null) onProfileChanged?.invoke(p)
            }
            invalidate()
            return
        }

        val element = findElement(slot.elementId)
        if (element != null) {
            endControl(element, slot)
        }
        invalidate()
    }

    // --------------------------------------------------------- логика ввода ---

    private fun beginControl(
        element: ControlElement,
        slot: TouchSlot,
        x: Float,
        y: Float,
        profileRef: LayoutProfile
    ) {
        slot.lastX = x
        slot.lastY = y
        slot.accumX = 0f
        slot.accumY = 0f

        val state = stateOf(element.id)
        state.active = true

        when (element.type) {
            ControlType.BUTTON -> {
                state.pressed = true
                emit(element.command, true)
            }
            ControlType.TRIGGER -> {
                state.pressed = true
                state.value = 1f
                emitTrigger(element, 1f)
            }
            ControlType.STICK -> {
                updateStick(element, slot, x, y)
            }
            ControlType.TAPZONE -> {
                state.pressed = true
            }
            ControlType.GYRO_INDICATOR -> {
                state.pressed = false
            }
        }

        // profileRef оставлен в сигнатуре для будущих глобальных настроек (touchSensitivity).
        if (profileRef.touchSensitivity <= 0f) {
            Log.w(TAG, "touchSensitivity <= 0, будет использовано значение 1.0")
        }
    }

    private fun endControl(element: ControlElement, slot: TouchSlot) {
        when (element.type) {
            ControlType.BUTTON -> {
                emit(element.command, false)
                val state = stateOf(element.id)
                state.pressed = false
                state.active = false
            }
            ControlType.TRIGGER -> {
                emitTrigger(element, 0f)
                val state = stateOf(element.id)
                state.value = 0f
                state.pressed = false
                state.active = false
            }
            ControlType.STICK -> {
                for (key in slot.heldKeys.toList()) {
                    emit(key, false)
                }
                slot.heldKeys.clear()

                if (!slot.axisXSent.isNaN() && slot.axisXSent != 0f) {
                    emitAxis(element.axisXName, 0f)
                }
                if (!slot.axisYSent.isNaN() && slot.axisYSent != 0f) {
                    emitAxis(element.axisYName, 0f)
                }
                slot.axisXSent = Float.NaN
                slot.axisYSent = Float.NaN

                val state = stateOf(element.id)
                state.knobX = 0f
                state.knobY = 0f
                state.pressed = false
                state.active = false
            }
            ControlType.TAPZONE -> {
                val state = stateOf(element.id)
                state.pressed = false
                state.active = false
                slot.accumX = 0f
                slot.accumY = 0f
            }
            ControlType.GYRO_INDICATOR -> {
                val state = stateOf(element.id)
                state.active = false
            }
        }
    }

    private fun updateStick(element: ControlElement, slot: TouchSlot, x: Float, y: Float) {
        if (width <= 0 || height <= 0) return

        val cx = element.xPercent / 100f * width
        val cy = element.yPercent / 100f * height
        val r = radiusPx(element)
        if (r <= 0f) return

        var dx = (x - cx) / r
        var dy = (y - cy) / r

        var magnitude = hypot(dx, dy)
        if (magnitude > 1f) {
            dx /= magnitude
            dy /= magnitude
            magnitude = 1f
        }

        val dead = element.deadZonePercent.coerceIn(0f, 90f) / 100f

        val state = stateOf(element.id)
        state.knobX = dx
        state.knobY = dy
        state.active = true
        state.pressed = magnitude > dead

        var nx = 0f
        var ny = 0f
        if (magnitude > dead) {
            val denom = magnitude * (1f - dead)
            if (denom > 0f) {
                val k = (magnitude - dead) / denom
                nx = dx * k
                ny = dy * k
            }
        }

        if (element.stickMode == StickMode.KEYBOARD) {
            emitStickKeys(element, slot, nx, ny)
        } else {
            emitStickAxes(element, slot, nx, ny)
        }
    }

    private fun emitStickKeys(
        element: ControlElement,
        slot: TouchSlot,
        nx: Float,
        ny: Float
    ) {
        val desired = ArrayList<String>(4)

        val magnitude = hypot(nx, ny)
        if (magnitude > 0f) {
            val ux = nx / magnitude
            val uy = ny / magnitude

            val upCommand = if (element.invertY) element.downCommand else element.upCommand
            val downCommand = if (element.invertY) element.upCommand else element.downCommand
            val leftCommand = if (element.invertX) element.rightCommand else element.leftCommand
            val rightCommand = if (element.invertX) element.leftCommand else element.rightCommand

            if (uy <= -STICK_KEY_THRESHOLD && upCommand.isNotBlank()) {
                desired.add(upCommand.trim())
            }
            if (uy >= STICK_KEY_THRESHOLD && downCommand.isNotBlank()) {
                desired.add(downCommand.trim())
            }
            if (ux <= -STICK_KEY_THRESHOLD && leftCommand.isNotBlank()) {
                desired.add(leftCommand.trim())
            }
            if (ux >= STICK_KEY_THRESHOLD && rightCommand.isNotBlank()) {
                desired.add(rightCommand.trim())
            }
        }

        val iterator = slot.heldKeys.iterator()
        while (iterator.hasNext()) {
            val held = iterator.next()
            if (!desired.contains(held)) {
                emit(held, false)
                iterator.remove()
            }
        }

        for (command in desired) {
            if (!slot.heldKeys.contains(command)) {
                emit(command, true)
                slot.heldKeys.add(command)
            }
        }
    }

    private fun emitStickAxes(
        element: ControlElement,
        slot: TouchSlot,
        nx: Float,
        ny: Float
    ) {
        // Экран: вверх = -Y. Стик Xbox: вверх = +Y.
        var vx = if (element.invertX) -nx else nx
        var vy = if (element.invertY) ny else -ny

        vx = vx.coerceIn(-1f, 1f)
        vy = vy.coerceIn(-1f, 1f)

        val rx = roundThree(vx)
        val ry = roundThree(vy)

        if (shouldSendAxis(rx, slot.axisXSent)) {
            slot.axisXSent = rx
            emitAxis(element.axisXName, rx)
        }
        if (shouldSendAxis(ry, slot.axisYSent)) {
            slot.axisYSent = ry
            emitAxis(element.axisYName, ry)
        }
    }

    private fun updateTapZone(element: ControlElement, slot: TouchSlot, x: Float, y: Float) {
        val profileRef = profile
        val globalScale = if (profileRef != null && profileRef.touchSensitivity > 0f) {
            profileRef.touchSensitivity.coerceIn(0.1f, 5f)
        } else {
            1f
        }
        val localScale = element.tapSensitivity.coerceIn(0.05f, 5f)
        val scale = globalScale * localScale

        slot.accumX += (x - slot.lastX) * scale
        slot.accumY += (y - slot.lastY) * scale
        slot.lastX = x
        slot.lastY = y

        slot.accumX = slot.accumX.coerceIn(-MAX_TAP_ACCUM, MAX_TAP_ACCUM)
        slot.accumY = slot.accumY.coerceIn(-MAX_TAP_ACCUM, MAX_TAP_ACCUM)

        var dx = slot.accumX.toInt()
        var dy = slot.accumY.toInt()
        if (dx == 0 && dy == 0) return

        if (dx > MAX_TAP_PACKET) dx = MAX_TAP_PACKET
        if (dx < -MAX_TAP_PACKET) dx = -MAX_TAP_PACKET
        if (dy > MAX_TAP_PACKET) dy = MAX_TAP_PACKET
        if (dy < -MAX_TAP_PACKET) dy = -MAX_TAP_PACKET

        slot.accumX -= dx
        slot.accumY -= dy

        val mouseX = if (element.invertX) -dx else dx
        val mouseY = if (element.invertY) -dy else dy

        emitMouse(mouseX, mouseY)
    }

    private fun shouldSendAxis(value: Float, last: Float): Boolean {
        if (last.isNaN()) return true
        if (value == 0f && last != 0f) return true
        if (last == 0f && value != 0f) return true
        return abs(value - last) >= STICK_AXIS_EPSILON
    }

    private fun roundThree(value: Float): Float {
        return (value * 1000f).roundToInt() / 1000f
    }

    private fun emitTrigger(element: ControlElement, value: Float) {
        if (element.axisCommand.isNotBlank()) {
            emitAxis(element.axisCommand, value.coerceIn(0f, 1f))
        } else {
            emit(element.command, value >= 0.5f)
        }
    }

    // ----------------------------------------------------------- протокол ---

    private fun emit(baseCommand: String, pressed: Boolean) {
        val base = baseCommand.trim()
        if (base.isEmpty()) return
        val packet = base + if (pressed) ":1" else ":0"
        deliver(packet)
    }

    private fun emitAxis(axisName: String, rawValue: Float) {
        val name = axisName.trim()
        if (name.isEmpty()) return
        val value = rawValue.coerceIn(-1f, 1f)
        val formatted = String.format(Locale.US, "%.3f", value)
        deliver("XAXIS:" + name + ":" + formatted)
    }

    private fun emitMouse(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        deliver("MOUSE:" + dx + ":" + dy)
    }

    private fun deliver(packet: String) {
        if (packet.isEmpty()) return
        try {
            onPacket?.invoke(packet)
        } catch (e: Exception) {
            Log.w(TAG, "onPacket: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // -------------------------------------------------- редактирование ---

    private fun moveElementTo(element: ControlElement, cxPx: Float, cyPx: Float) {
        if (width <= 0 || height <= 0) return

        halfExtentsPx(element)
        val hw = lastHalfW
        val hh = lastHalfH

        val minX = hw
        val maxX = width - hw
        val minY = hh
        val maxY = height - hh

        val px = if (maxX < minX) width / 2f else cxPx.coerceIn(minX, maxX)
        val py = if (maxY < minY) height / 2f else cyPx.coerceIn(minY, maxY)

        var xPercent = px / width * 100f
        var yPercent = py / height * 100f

        val step = snapStepPercent
        if (step > 0f) {
            xPercent = (xPercent / step).roundToInt() * step
            yPercent = (yPercent / step).roundToInt() * step
        }

        element.xPercent = xPercent.coerceIn(0f, 100f)
        element.yPercent = yPercent.coerceIn(0f, 100f)
    }

    private fun releaseTouchesForElement(id: String) {
        val iterator = activePointers.entries.iterator()
        val slots = ArrayList<TouchSlot>()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.elementId == id) {
                slots.add(entry.value)
                iterator.remove()
            }
        }
        for (slot in slots) {
            if (slot.editDrag) continue
            val element = findElement(slot.elementId) ?: continue
            endControl(element, slot)
        }
    }

    private fun generateId(type: ControlType, used: MutableSet<String>): String {
        val prefix = when (type) {
            ControlType.BUTTON -> "btn"
            ControlType.STICK -> "stick"
            ControlType.TAPZONE -> "tap"
            ControlType.TRIGGER -> "trg"
            ControlType.GYRO_INDICATOR -> "gyro"
        }
        var index = 1
        while (true) {
            val candidate = prefix + "_" + index
            if (used.add(candidate)) return candidate
            index++
        }
    }

    private fun stateOf(id: String): RuntimeState {
        var state = runtime[id]
        if (state == null) {
            state = RuntimeState()
            runtime[id] = state
        }
        return state
    }

    // ------------------------------------------------------------ отрисовка ---

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        canvas.drawColor(Color.BLACK)

        if (width <= 0 || height <= 0) return

        val p = profile
        if (p == null) {
            drawCenteredHint(canvas, "Профиль не загружен")
            return
        }

        if (isEditMode && showGridInEditMode) {
            drawGrid(canvas)
        }

        for (element in p.elements) {
            drawElement(canvas, element)
        }

        if (isEditMode) {
            val selected = findElement(selectedId)
            if (selected != null) {
                drawSelection(canvas, selected)
            }
            drawEditBanner(canvas)
        }
    }

    private fun drawGrid(canvas: Canvas) {
        val stepX = width / 10f
        val stepY = height / 10f

        for (i in 1..9) {
            val x = i * stepX
            val y = i * stepY
            canvas.drawLine(x, 0f, x, height.toFloat(), gridPaint)
            canvas.drawLine(0f, y, width.toFloat(), y, gridPaint)
        }

        canvas.drawLine(width / 2f, 0f, width / 2f, height.toFloat(), gridCenterPaint)
        canvas.drawLine(0f, height / 2f, width.toFloat(), height / 2f, gridCenterPaint)
    }

    private fun drawCenteredHint(canvas: Canvas, text: String) {
        hintPaint.textSize = 14f * scaledDensity
        hintPaint.color = Color.argb(170, 255, 255, 255)
        canvas.drawText(text, width / 2f, height / 2f, hintPaint)
    }

    private fun drawEditBanner(canvas: Canvas) {
        val text = "РЕЖИМ РЕДАКТИРОВАНИЯ"
        bannerTextPaint.textSize = 11f * scaledDensity
        val textWidth = bannerTextPaint.measureText(text)

        val padH = 10f * density
        val padV = 6f * density
        val left = 12f * density
        val top = 12f * density

        bannerRect.set(
            left,
            top,
            left + textWidth + padH * 2f,
            top + bannerTextPaint.textSize + padV * 2f
        )

        bannerFillPaint.color = Color.argb(160, 8, 18, 22)
        canvas.drawRoundRect(bannerRect, padV * 1.5f, padV * 1.5f, bannerFillPaint)

        bannerTextPaint.color = COLOR_ACCENT
        canvas.drawText(text, left + padH, top + padV + bannerTextPaint.textSize, bannerTextPaint)
    }

    private fun drawElement(canvas: Canvas, element: ControlElement) {
        val alpha = element.alpha.coerceIn(0.05f, 1f)
        val a = (alpha * 255f).toInt().coerceIn(13, 255)
        val state = runtime[element.id]

        boundsFor(element, rect)
        if (rect.width() <= 0f || rect.height() <= 0f) return

        val cx = (rect.left + rect.right) / 2f
        val cy = (rect.top + rect.bottom) / 2f

        when (element.type) {
            ControlType.BUTTON -> drawButton(canvas, element, state, a, cx, cy)
            ControlType.STICK -> drawStick(canvas, element, state, a, cx, cy)
            ControlType.TRIGGER -> drawTrigger(canvas, element, state, a, cx, cy)
            ControlType.TAPZONE -> drawTapZone(canvas, element, alpha, a, cx, cy)
            ControlType.GYRO_INDICATOR -> drawGyroIndicator(canvas, element, a, cx, cy)
        }
    }

    private fun drawButton(
        canvas: Canvas,
        element: ControlElement,
        state: RuntimeState?,
        a: Int,
        cx: Float,
        cy: Float
    ) {
        val pressed = state != null && state.pressed
        val r = rect.width() / 2f

        fillPaint.color = if (pressed) {
            Color.argb((a * 0.62f).toInt().coerceIn(0, 255), 255, 255, 255)
        } else {
            Color.argb((a * 0.28f).toInt().coerceIn(0, 255), 220, 226, 232)
        }
        canvas.drawCircle(cx, cy, r, fillPaint)

        ringPaint.color = if (pressed) {
            Color.argb(a, 0, 229, 255)
        } else {
            Color.argb((a * 0.85f).toInt().coerceIn(0, 255), 255, 255, 255)
        }
        ringPaint.strokeWidth = max(2f * density, r * 0.07f)
        canvas.drawCircle(cx, cy, r - ringPaint.strokeWidth / 2f, ringPaint)

        drawLabel(canvas, element.displayLabel(), cx, cy, r * 1.62f, r * 0.48f, 0.94f, Color.WHITE)
    }

    private fun drawStick(
        canvas: Canvas,
        element: ControlElement,
        state: RuntimeState?,
        a: Int,
        cx: Float,
        cy: Float
    ) {
        val r = rect.width() / 2f
        val knobX = if (state != null) state.knobX else 0f
        val knobY = if (state != null) state.knobY else 0f
        val active = state != null && state.active

        fillPaint.color = Color.argb(
            (a * (if (active) 0.44f else 0.26f)).toInt().coerceIn(0, 255),
            208, 214, 220
        )
        canvas.drawCircle(cx, cy, r, fillPaint)

        crossPaint.color = Color.argb((a * 0.30f).toInt().coerceIn(0, 255), 255, 255, 255)
        crossPaint.strokeWidth = max(1f * density, r * 0.02f)
        canvas.drawLine(cx - r * 0.82f, cy, cx + r * 0.82f, cy, crossPaint)
        canvas.drawLine(cx, cy - r * 0.82f, cx, cy + r * 0.82f, crossPaint)

        ringPaint.color = Color.argb((a * 0.9f).toInt().coerceIn(0, 255), 255, 255, 255)
        ringPaint.strokeWidth = max(2f * density, r * 0.07f)
        canvas.drawCircle(cx, cy, r - ringPaint.strokeWidth / 2f, ringPaint)

        val travel = r * 0.56f
        val knobRadius = r * 0.38f
        val knobCx = cx + knobX * travel
        val knobCy = cy + knobY * travel

        fillPaint.color = if (active) {
            Color.argb((a * 0.96f).toInt().coerceIn(0, 255), 255, 255, 255)
        } else {
            Color.argb((a * 0.62f).toInt().coerceIn(0, 255), 236, 240, 245)
        }
        canvas.drawCircle(knobCx, knobCy, knobRadius, fillPaint)

        ringPaint.color = if (active) {
            Color.argb(a, 0, 229, 255)
        } else {
            Color.argb((a * 0.7f).toInt().coerceIn(0, 255), 40, 44, 48)
        }
        ringPaint.strokeWidth = max(1.5f * density, r * 0.035f)
        canvas.drawCircle(knobCx, knobCy, knobRadius, ringPaint)

        if (r > 22f * density) {
            drawStickDirectionLabels(canvas, element, cx, cy, r, a)
        }
    }

    private fun drawStickDirectionLabels(
        canvas: Canvas,
        element: ControlElement,
        cx: Float,
        cy: Float,
        r: Float,
        a: Int
    ) {
        val labelSize = r * 0.30f
        val labelAlpha = (a * 0.02f).coerceIn(0.35f, 0.85f)
        val offset = r * 0.72f
        val maxWidth = r * 1.05f

        if (element.stickMode == StickMode.AXIS) {
            val vertical = protocolShort(element.axisYName)
            val horizontal = protocolShort(element.axisXName)

            if (vertical.isNotEmpty()) {
                drawLabel(canvas, vertical + "+", cx, cy - offset, maxWidth, labelSize,
                    labelAlpha, Color.WHITE)
                drawLabel(canvas, vertical + "-", cx, cy + offset, maxWidth, labelSize,
                    labelAlpha, Color.WHITE)
            }
            if (horizontal.isNotEmpty()) {
                drawLabel(canvas, horizontal + "-", cx - offset, cy, maxWidth, labelSize,
                    labelAlpha, Color.WHITE)
                drawLabel(canvas, horizontal + "+", cx + offset, cy, maxWidth, labelSize,
                    labelAlpha, Color.WHITE)
            }
        } else {
            val up = protocolShort(element.upCommand)
            val down = protocolShort(element.downCommand)
            val left = protocolShort(element.leftCommand)
            val right = protocolShort(element.rightCommand)

            if (up.isNotEmpty()) {
                drawLabel(canvas, up, cx, cy - offset, maxWidth, labelSize, labelAlpha, Color.WHITE)
            }
            if (down.isNotEmpty()) {
                drawLabel(canvas, down, cx, cy + offset, maxWidth, labelSize, labelAlpha,
                    Color.WHITE)
            }
            if (left.isNotEmpty()) {
                drawLabel(canvas, left, cx - offset, cy, maxWidth, labelSize, labelAlpha,
                    Color.WHITE)
            }
            if (right.isNotEmpty()) {
                drawLabel(canvas, right, cx + offset, cy, maxWidth, labelSize, labelAlpha,
                    Color.WHITE)
            }
        }
    }

    private fun drawTrigger(
        canvas: Canvas,
        element: ControlElement,
        state: RuntimeState?,
        a: Int,
        cx: Float,
        cy: Float
    ) {
        val value = if (state != null) state.value.coerceIn(0f, 1f) else 0f
        val radius = rect.height() * 0.42f

        fillPaint.color = Color.argb((a * 0.30f).toInt().coerceIn(0, 255), 220, 226, 232)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)

        if (value > 0.001f) {
            barRect.set(rect)
            val height = rect.height() * value
            barRect.top = rect.bottom - height
            val barRadius = min(radius, barRect.height() / 2f)
            fillPaint.color = Color.argb((a * 0.88f).toInt().coerceIn(0, 255), 0, 229, 255)
            canvas.drawRoundRect(barRect, barRadius, barRadius, fillPaint)
        }

        ringPaint.color = Color.argb((a * 0.90f).toInt().coerceIn(0, 255), 255, 255, 255)
        ringPaint.strokeWidth = max(1.8f * density, rect.height() * 0.055f)
        canvas.drawRoundRect(rect, radius, radius, ringPaint)

        drawLabel(canvas, element.displayLabel(), cx, cy, rect.width() * 0.80f,
            rect.height() * 0.62f, 0.95f, Color.WHITE)
    }

    private fun drawTapZone(
        canvas: Canvas,
        element: ControlElement,
        alpha: Float,
        a: Int,
        cx: Float,
        cy: Float
    ) {
        val radius = min(rect.width(), rect.height()) * 0.22f

        fillPaint.color = Color.argb((a * 0.45f).toInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)

        dashPaint.color = Color.argb(
            (alpha * 200f).toInt().coerceIn(30, 210),
            255, 255, 255
        )
        dashPaint.strokeWidth = max(1.5f * density, min(rect.width(), rect.height()) * 0.02f)
        canvas.drawRoundRect(rect, radius, radius, dashPaint)

        val tick = 16f * density
        cornerPaint.color = Color.argb((alpha * 255f).toInt().coerceIn(30, 255), 255, 255, 255)
        cornerPaint.strokeWidth = max(2f * density, min(rect.width(), rect.height()) * 0.025f)

        canvas.drawLine(rect.left, rect.top, rect.left + tick, rect.top, cornerPaint)
        canvas.drawLine(rect.left, rect.top, rect.left, rect.top + tick, cornerPaint)
        canvas.drawLine(rect.right, rect.top, rect.right - tick, rect.top, cornerPaint)
        canvas.drawLine(rect.right, rect.top, rect.right, rect.top + tick, cornerPaint)
        canvas.drawLine(rect.left, rect.bottom, rect.left + tick, rect.bottom, cornerPaint)
        canvas.drawLine(rect.left, rect.bottom, rect.left, rect.bottom - tick, cornerPaint)
        canvas.drawLine(rect.right, rect.bottom, rect.right - tick, rect.bottom, cornerPaint)
        canvas.drawLine(rect.right, rect.bottom, rect.right, rect.bottom - tick, cornerPaint)

        drawLabel(canvas, element.displayLabel(), cx, cy, rect.width() * 0.70f,
            min(rect.width(), rect.height()) * 0.20f, 0.58f, Color.WHITE)
    }

    private fun drawGyroIndicator(
        canvas: Canvas,
        element: ControlElement,
        a: Int,
        cx: Float,
        cy: Float
    ) {
        val r = rect.width() / 2f
        val active = gyroActive

        fillPaint.color = if (active) {
            Color.argb((a * 0.30f).toInt().coerceIn(0, 255), 0, 229, 255)
        } else {
            Color.argb((a * 0.22f).toInt().coerceIn(0, 255), 220, 224, 228)
        }
        canvas.drawCircle(cx, cy, r, fillPaint)

        ringPaint.color = if (active) {
            Color.argb((a * 0.95f).toInt().coerceIn(0, 255), 0, 229, 255)
        } else {
            Color.argb((a * 0.80f).toInt().coerceIn(0, 255), 255, 255, 255)
        }
        ringPaint.strokeWidth = max(1.5f * density, r * 0.08f)
        canvas.drawCircle(cx, cy, r - ringPaint.strokeWidth / 2f, ringPaint)

        if (active) {
            val dotRadius = r * 0.26f
            val travel = max(0f, r - dotRadius - ringPaint.strokeWidth)
            val dotCx = cx + gyroX.coerceIn(-1f, 1f) * travel
            val dotCy = cy + gyroY.coerceIn(-1f, 1f) * travel
            fillPaint.color = Color.argb(255, 0, 229, 255)
            canvas.drawCircle(dotCx, dotCy, dotRadius, fillPaint)
        }

        val caption = element.displayLabel() + if (active) " ON" else " OFF"
        drawLabel(canvas, caption, cx, cy + r + 12f * density, r * 2.6f,
            9.5f * scaledDensity, 0.86f, Color.WHITE)
    }

    private fun drawSelection(canvas: Canvas, element: ControlElement) {
        boundsFor(element, rect)
        selectRect.set(rect)
        val inflate = 7f * density
        selectRect.inset(-inflate, -inflate)

        selectPaint.strokeWidth = 2f * density
        canvas.drawRoundRect(selectRect, 10f * density, 10f * density, selectPaint)

        val tick = 16f * density
        cornerPaint.color = COLOR_ACCENT
        cornerPaint.strokeWidth = 3f * density

        canvas.drawLine(selectRect.left, selectRect.top, selectRect.left + tick, selectRect.top,
            cornerPaint)
        canvas.drawLine(selectRect.left, selectRect.top, selectRect.left, selectRect.top + tick,
            cornerPaint)

        canvas.drawLine(selectRect.right, selectRect.top, selectRect.right - tick, selectRect.top,
            cornerPaint)
        canvas.drawLine(selectRect.right, selectRect.top, selectRect.right, selectRect.top + tick,
            cornerPaint)

        canvas.drawLine(selectRect.left, selectRect.bottom, selectRect.left + tick,
            selectRect.bottom, cornerPaint)
        canvas.drawLine(selectRect.left, selectRect.bottom, selectRect.left,
            selectRect.bottom - tick, cornerPaint)

        canvas.drawLine(selectRect.right, selectRect.bottom, selectRect.right - tick,
            selectRect.bottom, cornerPaint)
        canvas.drawLine(selectRect.right, selectRect.bottom, selectRect.right,
            selectRect.bottom - tick, cornerPaint)

        val caption = element.displayLabel()
        val captionCy = if (selectRect.top > 34f * density) {
            selectRect.top - 12f * density
        } else {
            selectRect.bottom + 14f * density
        }
        drawLabel(canvas, caption, (selectRect.left + selectRect.right) / 2f, captionCy,
            selectRect.width() + 40f * density, 10f * scaledDensity, 1f, COLOR_ACCENT)
    }

    /**
     * Рисует текст по центру (cx, cy) с тёмной обводкой.
     * Размер шрифта автоматически уменьшается, если текст не влезает в maxWidth.
     */
    private fun drawLabel(
        canvas: Canvas,
        text: String,
        cx: Float,
        cy: Float,
        maxWidth: Float,
        desiredSize: Float,
        alpha01: Float,
        color: Int
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || maxWidth <= 0f) return

        val minSize = 8f * scaledDensity
        var size = desiredSize.coerceAtLeast(minSize)

        textFillPaint.textSize = size
        val width = textFillPaint.measureText(trimmed)
        if (width > maxWidth && width > 0f) {
            size *= maxWidth / width
            if (size < 4f) size = 4f
            textFillPaint.textSize = size
        }

        val clampedAlpha = alpha01.coerceIn(0f, 1f)
        val fillAlpha = (clampedAlpha * 255f).toInt().coerceIn(0, 255)
        val outlineAlpha = (clampedAlpha * 140f).toInt().coerceIn(0, 200)

        textFillPaint.color = Color.argb(
            fillAlpha,
            Color.red(color),
            Color.green(color),
            Color.blue(color)
        )
        textOutlinePaint.textSize = size
        textOutlinePaint.strokeWidth = max(2f, size * 0.16f)
        textOutlinePaint.color = Color.argb(outlineAlpha, 0, 0, 0)

        val baseline = cy - (textFillPaint.descent() + textFillPaint.ascent()) / 2f

        canvas.drawText(trimmed, cx, baseline, textOutlinePaint)
        canvas.drawText(trimmed, cx, baseline, textFillPaint)
    }
}
