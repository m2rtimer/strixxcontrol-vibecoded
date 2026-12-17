package com.strixx.gamepad

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import java.util.Locale
import kotlin.math.abs

/** Типы элементов управления, которые умеет рисовать и обрабатывать GamepadCanvasView. */
enum class ControlType {
    /** Обычная кнопка: KEY:LMB:1 / XBTN:A:1. */
    BUTTON,

    /** Виртуальный стик: WASD (KEY:W:1 ...) или оси Xbox (XAXIS:LX:0.75). */
    STICK,

    /** Тачпад: свайп -> MOUSE:<dx>:<dy>. */
    TAPZONE,

    /** Триггер/бампер: аналоговый (XAXIS:RT:1.000) или цифровой (XBTN:RB:1). */
    TRIGGER,

    /** Индикатор состояния гироскопа (только отображение). */
    GYRO_INDICATOR
}

/** Режим работы виртуального стика. */
enum class StickMode {
    /** Клавиатура: 8 направлений с порогом 22.5°. */
    KEYBOARD,

    /** Оси геймпада: XAXIS:<axisXName> и XAXIS:<axisYName>. */
    AXIS
}

/**
 * Короткое имя команды протокола для подписи на экране.
 * "KEY:SPACE" -> "SPACE", "XBTN:A" -> "A", "XAXIS:LX" -> "LX".
 */
fun protocolShort(command: String): String {
    val trimmed = command.trim()
    if (trimmed.isEmpty()) return ""
    val parts = trimmed.split(":")
    if (parts.size >= 2) {
        val head = parts[0].uppercase(Locale.US)
        if (head == "KEY" || head == "XBTN" || head == "XAXIS" || head == "MOUSE") {
            val second = parts[1].trim()
            if (second.isNotEmpty()) return second
        }
    }
    return trimmed
}

/**
 * Элемент раскладки.
 *
 * Координаты [xPercent]/[yPercent] — центр элемента в процентах от ширины/высоты экрана.
 * [radiusPercent] — радиус (для TAPZONE/TRIGGER — полувысота) в процентах от меньшей стороны экрана.
 * [alpha] — прозрачность заливки, 0.05..1.0.
 *
 * Для BUTTON/TRIGGER команда задаётся в [command] ("KEY:LMB", "XBTN:RB", "KEY:SHIFT"),
 * во время нажатия к ней добавляется ":1" / ":0".
 * Для STICK в режиме KEYBOARD используются [upCommand]/[downCommand]/[leftCommand]/[rightCommand],
 * в режиме AXIS — [axisXName]/[axisYName] ("LX"/"LY").
 * Для TRIGGER с [axisCommand] ("RT"/"LT") отправляется XAXIS:<axisCommand>:<value>,
 * иначе используется цифровая [command].
 */
data class ControlElement(
    var id: String = "",
    var type: ControlType = ControlType.BUTTON,
    var label: String = "",
    var xPercent: Float = 50f,
    var yPercent: Float = 50f,
    var radiusPercent: Float = 7f,
    var alpha: Float = 0.35f,
    var command: String = "",
    var upCommand: String = "",
    var downCommand: String = "",
    var leftCommand: String = "",
    var rightCommand: String = "",
    var axisCommand: String = "",
    var axisXName: String = "",
    var axisYName: String = "",
    var stickMode: StickMode = StickMode.KEYBOARD,
    var tapSensitivity: Float = 1f,
    var deadZonePercent: Float = 12f,
    var invertX: Boolean = false,
    var invertY: Boolean = false,
    var locked: Boolean = false
) {

    /** Приводит числовые поля в допустимые диапазоны. Вызывать после загрузки/редактирования. */
    fun normalize() {
        xPercent = safe(xPercent, 50f).coerceIn(0f, 100f)
        yPercent = safe(yPercent, 50f).coerceIn(0f, 100f)
        radiusPercent = safe(radiusPercent, 7f).coerceIn(2f, 40f)
        alpha = safe(alpha, 0.35f).coerceIn(0.05f, 1f)
        tapSensitivity = safe(tapSensitivity, 1f).coerceIn(0.05f, 5f)
        deadZonePercent = safe(deadZonePercent, 12f).coerceIn(0f, 60f)
        command = command.trim()
        upCommand = upCommand.trim()
        downCommand = downCommand.trim()
        leftCommand = leftCommand.trim()
        rightCommand = rightCommand.trim()
        axisCommand = axisCommand.trim()
        axisXName = axisXName.trim()
        axisYName = axisYName.trim()
        id = id.trim()
        label = label.trim()
    }

    /** Подпись для отрисовки: либо заданная вручную, либо выведенная из команд. */
    fun displayLabel(): String {
        val manual = label.trim()
        if (manual.isNotEmpty()) return manual

        return when (type) {
            ControlType.BUTTON -> {
                val short = protocolShort(command)
                if (short.isEmpty()) "BTN" else short
            }
            ControlType.TRIGGER -> {
                val axis = protocolShort(axisCommand)
                if (axis.isNotEmpty()) return axis
                val short = protocolShort(command)
                if (short.isEmpty()) "TRG" else short
            }
            ControlType.STICK -> {
                if (stickMode == StickMode.AXIS) {
                    val x = protocolShort(axisXName)
                    val y = protocolShort(axisYName)
                    when {
                        x.isNotEmpty() && y.isNotEmpty() -> "$x/$y"
                        x.isNotEmpty() -> x
                        y.isNotEmpty() -> y
                        else -> "STICK"
                    }
                } else {
                    val joined = protocolShort(upCommand) +
                        protocolShort(leftCommand) +
                        protocolShort(downCommand) +
                        protocolShort(rightCommand)
                    if (joined.isEmpty()) "STICK" else joined
                }
            }
            ControlType.TAPZONE -> "LOOK"
            ControlType.GYRO_INDICATOR -> "GYRO"
        }
    }

    /** Аналоговый ли это триггер (XAXIS:RT:...). */
    fun isAnalogTrigger(): Boolean = type == ControlType.TRIGGER && axisCommand.isNotBlank()

    private fun safe(value: Float, fallback: Float): Float {
        return if (value.isNaN() || value.isInfinite() || abs(value) > 1.0e6f) fallback else value
    }
}

/** Профиль раскладки: набор элементов + общие настройки. */
data class LayoutProfile(
    var name: String = "Shooter (WASD)",
    var version: Int = 1,
    var touchSensitivity: Float = 1.0f,
    var gyroEnabled: Boolean = false,
    var gyroMouseSensitivity: Float = 1.0f,
    var elements: MutableList<ControlElement> = ArrayList(),
    var updatedAt: Long = 0L
) {

    fun normalize() {
        if (touchSensitivity.isNaN() || touchSensitivity.isInfinite() || touchSensitivity <= 0f) {
            touchSensitivity = 1.0f
        }
        touchSensitivity = touchSensitivity.coerceIn(0.1f, 5f)

        if (gyroMouseSensitivity.isNaN() || gyroMouseSensitivity.isInfinite() ||
            gyroMouseSensitivity <= 0f
        ) {
            gyroMouseSensitivity = 1.0f
        }
        gyroMouseSensitivity = gyroMouseSensitivity.coerceIn(0.1f, 5f)

        if (version <= 0) version = 1
        for (element in elements) element.normalize()
    }

    fun findById(id: String?): ControlElement? {
        if (id == null) return null
        for (element in elements) {
            if (element.id == id) return element
        }
        return null
    }

    /** Глубокая копия (для отмены правок и переключения профилей без общих ссылок). */
    fun copyDeep(): LayoutProfile {
        val list = ArrayList<ControlElement>(elements.size)
        for (element in elements) list.add(element.copy())
        return copy(elements = list)
    }
}

/** Сериализация профилей в JSON и обратно. */
object ProfileJson {

    private val gson: Gson = GsonBuilder()
        .setPrettyPrinting()
        .disableHtmlEscaping()
        .create()

    fun toJson(profile: LayoutProfile): String {
        profile.normalize()
        return gson.toJson(profile)
    }

    fun fromJson(json: String?): LayoutProfile? {
        if (json == null || json.isBlank()) return null
        return try {
            val parsed: LayoutProfile? = gson.fromJson(json, LayoutProfile::class.java)
            if (parsed == null) null else LayoutFactory.sanitize(parsed)
        } catch (e: JsonParseException) {
            null
        } catch (e: RuntimeException) {
            null
        }
    }
}

/** Фабрика профилей и «лечение» профилей после Gson. */
object LayoutFactory {

    const val NAME_SHOOTER: String = "Shooter (WASD)"
    const val NAME_XBOX: String = "Xbox 360"
    const val NAME_EMPTY: String = "Пустой"

    fun defaultProfile(): LayoutProfile = shooterProfile()

    /** Стартовая раскладка для шутеров: стик WASD, LMB, RMB, SPACE, R, SHIFT + зона обзора и индикатор гиро. */
    fun shooterProfile(): LayoutProfile {
        val elements = ArrayList<ControlElement>()

        // 1. Зона обзора (тачпад) — первой в списке, чтобы кнопки рисовались и нажимались поверх неё.
        elements.add(
            ControlElement(
                id = "tap_1",
                type = ControlType.TAPZONE,
                label = "LOOK",
                xPercent = 45f,
                yPercent = 40f,
                radiusPercent = 15f,
                alpha = 0.12f,
                tapSensitivity = 1.0f
            )
        )

        // 2. Индикатор гироскопа.
        elements.add(
            ControlElement(
                id = "gyro_1",
                type = ControlType.GYRO_INDICATOR,
                label = "GYRO",
                xPercent = 8f,
                yPercent = 12f,
                radiusPercent = 5f,
                alpha = 0.55f
            )
        )

        // 3. Стик WASD.
        elements.add(
            ControlElement(
                id = "stick_1",
                type = ControlType.STICK,
                label = "WASD",
                xPercent = 13f,
                yPercent = 62f,
                radiusPercent = 13f,
                alpha = 0.32f,
                stickMode = StickMode.KEYBOARD,
                upCommand = "KEY:W",
                downCommand = "KEY:S",
                leftCommand = "KEY:A",
                rightCommand = "KEY:D",
                deadZonePercent = 12f
            )
        )

        // 4. Кнопки.
        elements.add(button("btn_1", "LMB", 88f, 68f, 8.5f, 0.40f, "KEY:LMB"))
        elements.add(button("btn_2", "RMB", 76f, 34f, 7.5f, 0.35f, "KEY:RMB"))
        elements.add(button("btn_3", "SPACE", 92f, 30f, 7f, 0.35f, "KEY:SPACE"))
        elements.add(button("btn_4", "R", 68f, 78f, 6f, 0.32f, "KEY:R"))
        elements.add(button("btn_5", "SHIFT", 86f, 88f, 6f, 0.32f, "KEY:SHIFT"))

        val profile = LayoutProfile(
            name = NAME_SHOOTER,
            elements = elements,
            touchSensitivity = 1.0f,
            gyroEnabled = false,
            gyroMouseSensitivity = 1.0f
        )
        profile.normalize()
        return profile
    }

    /** Альтернативная раскладка под режим 2 сервера (Xbox 360): 2 стика, триггеры, бамперы, A/B/X/Y. */
    fun xboxProfile(): LayoutProfile {
        val elements = ArrayList<ControlElement>()

        elements.add(
            ControlElement(
                id = "gyro_1",
                type = ControlType.GYRO_INDICATOR,
                label = "GYRO",
                xPercent = 6f,
                yPercent = 34f,
                radiusPercent = 4.5f,
                alpha = 0.55f
            )
        )

        // Левый стик -> LX/LY.
        elements.add(
            ControlElement(
                id = "stick_1",
                type = ControlType.STICK,
                label = "LX/LY",
                xPercent = 13f,
                yPercent = 64f,
                radiusPercent = 12f,
                alpha = 0.32f,
                stickMode = StickMode.AXIS,
                axisXName = "LX",
                axisYName = "LY",
                deadZonePercent = 14f
            )
        )

        // Правый стик -> RX/RY.
        elements.add(
            ControlElement(
                id = "stick_2",
                type = ControlType.STICK,
                label = "RX/RY",
                xPercent = 70f,
                yPercent = 74f,
                radiusPercent = 9.5f,
                alpha = 0.28f,
                stickMode = StickMode.AXIS,
                axisXName = "RX",
                axisYName = "RY",
                deadZonePercent = 14f
            )
        )

        // Триггеры (аналоговые).
        elements.add(trigger("trg_1", "LT", 8f, 12f, 6.5f, "LT"))
        elements.add(trigger("trg_2", "RT", 92f, 12f, 6.5f, "RT"))

        // Бамперы.
        elements.add(button("btn_1", "LB", 21f, 12f, 5.5f, 0.38f, "XBTN:LB"))
        elements.add(button("btn_2", "RB", 79f, 12f, 5.5f, 0.38f, "XBTN:RB"))

        // START / BACK.
        elements.add(button("btn_3", "START", 50f, 9f, 4.5f, 0.38f, "XBTN:START"))
        elements.add(button("btn_4", "BACK", 41f, 9f, 4.5f, 0.38f, "XBTN:BACK"))

        // A / B / X / Y.
        elements.add(button("btn_5", "A", 89f, 70f, 6f, 0.40f, "XBTN:A"))
        elements.add(button("btn_6", "B", 82f, 60f, 6f, 0.40f, "XBTN:B"))
        elements.add(button("btn_7", "X", 94f, 60f, 5.5f, 0.40f, "XBTN:X"))
        elements.add(button("btn_8", "Y", 88f, 50f, 6f, 0.40f, "XBTN:Y"))

        val profile = LayoutProfile(name = NAME_XBOX, elements = elements)
        profile.normalize()
        return profile
    }

    fun emptyProfile(): LayoutProfile {
        val profile = LayoutProfile(name = NAME_EMPTY, elements = ArrayList())
        profile.normalize()
        return profile
    }

    private fun button(
        id: String,
        label: String,
        x: Float,
        y: Float,
        radius: Float,
        alpha: Float,
        command: String
    ): ControlElement {
        return ControlElement(
            id = id,
            type = ControlType.BUTTON,
            label = label,
            xPercent = x,
            yPercent = y,
            radiusPercent = radius,
            alpha = alpha,
            command = command
        )
    }

    private fun trigger(
        id: String,
        label: String,
        x: Float,
        y: Float,
        radius: Float,
        axisName: String
    ): ControlElement {
        return ControlElement(
            id = id,
            type = ControlType.TRIGGER,
            label = label,
            xPercent = x,
            yPercent = y,
            radiusPercent = radius,
            alpha = 0.42f,
            axisCommand = axisName,
            command = ""
        )
    }

    /**
     * Приводит профиль, полученный из Gson (который обходит null-безопасность Kotlin),
     * в гарантированно корректное состояние: убирает null-элементы, чинит строки,
     * выставляет уникальные id, нормализует числа.
     */
    fun sanitize(profile: LayoutProfile): LayoutProfile {
        val rawName: String? = profile.name
        profile.name = if (rawName == null || rawName.isBlank()) "Profile" else rawName.trim()

        val rawElements: MutableList<ControlElement>? = profile.elements
        val cleaned = ArrayList<ControlElement>()
        val used = HashSet<String>()

        if (rawElements != null) {
            for (raw in rawElements) {
                val element: ControlElement? = raw
                if (element == null) continue

                val type: ControlType? = element.type
                if (type == null) element.type = ControlType.BUTTON

                val mode: StickMode? = element.stickMode
                if (mode == null) element.stickMode = StickMode.KEYBOARD

                element.id = str(element.id).trim()
                element.label = str(element.label)
                element.command = str(element.command)
                element.upCommand = str(element.upCommand)
                element.downCommand = str(element.downCommand)
                element.leftCommand = str(element.leftCommand)
                element.rightCommand = str(element.rightCommand)
                element.axisCommand = str(element.axisCommand)
                element.axisXName = str(element.axisXName)
                element.axisYName = str(element.axisYName)

                if (element.id.isNotEmpty()) {
                    if (used.contains(element.id)) {
                        element.id = ""
                    } else {
                        used.add(element.id)
                    }
                }

                cleaned.add(element)
            }
        }

        for (element in cleaned) {
            if (element.id.isBlank()) element.id = uniqueId(element.type, used)
            element.normalize()
        }

        profile.elements = cleaned
        profile.normalize()
        return profile
    }

    private fun str(value: String?): String = value ?: ""

    private fun typePrefix(type: ControlType): String {
        return when (type) {
            ControlType.BUTTON -> "btn"
            ControlType.STICK -> "stick"
            ControlType.TAPZONE -> "tap"
            ControlType.TRIGGER -> "trg"
            ControlType.GYRO_INDICATOR -> "gyro"
        }
    }

    private fun uniqueId(type: ControlType, used: MutableSet<String>): String {
        val prefix = typePrefix(type)
        var index = 1
        while (true) {
            val candidate = prefix + "_" + index
            if (used.add(candidate)) return candidate
            index++
        }
    }
}
