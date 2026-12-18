package com.strixx.gamepad

import java.util.UUID

/** Форма кнопки: круг или прямоугольник (квадрат). */
enum class ButtonShape {
    CIRCLE,
    SQUARE
}

/** Тип элемента управления на холсте. */
enum class ControlType {
    BUTTON,
    STICK,
    TOUCHPAD,
    TRIGGER,
    GYRO_INDICATOR
}

/**
 * Элемент раскладки.

 * Координаты и размеры заданы в долях экрана:
 *  - [xPct], [yPct] — центр элемента (0..1) от ширины/высоты экрана;
 *  - [widthPct] — ширина элемента в долях ширины экрана;
 *  - [heightPct] — высота элемента в долях высоты экрана;
 *  - [alpha] — прозрачность заливки (0.05..1.0).

 * [command] — основная команда протокола: "KEY:LMB", "KEY:SPACE", "WASD",
 * "XBOX_LX", "XBOX_RX", "KEY:MMB" и т.п.
 * [isToggle] — режим переключателя: первое нажатие зажимает команду, второе — отпускает.
 * [swipeUpCmd] ... [swipeRightCmd] — опциональные бинды свайпа от центра кнопки.
 */
data class ControlElement(
    val id: String = UUID.randomUUID().toString(),
    var type: ControlType = ControlType.BUTTON,
    var shape: ButtonShape = ButtonShape.CIRCLE,
    var label: String = "BTN",
    var xPct: Float = 0.5f,
    var yPct: Float = 0.5f,
    var widthPct: Float = 0.08f,
    var heightPct: Float = 0.14f,
    var alpha: Float = 0.7f,
    var command: String = "KEY:SPACE",
    var isToggle: Boolean = false,
    var swipeUpCmd: String = "",
    var swipeDownCmd: String = "",
    var swipeLeftCmd: String = "",
    var swipeRightCmd: String = ""
) {

    /** Приводит координаты, размеры и прозрачность в допустимые диапазоны. */
    fun normalize() {
        xPct = safeFloat(xPct, 0.5f, 0f, 1f)
        yPct = safeFloat(yPct, 0.5f, 0f, 1f)
        widthPct = safeFloat(widthPct, 0.08f, 0.02f, 0.8f)
        heightPct = safeFloat(heightPct, 0.14f, 0.02f, 0.8f)
        alpha = safeFloat(alpha, 0.7f, 0.05f, 1f)
        label = label.trim()
        command = command.trim()
        swipeUpCmd = swipeUpCmd.trim()
        swipeDownCmd = swipeDownCmd.trim()
        swipeLeftCmd = swipeLeftCmd.trim()
        swipeRightCmd = swipeRightCmd.trim()
    }

    /** Подпись для отрисовки: из [label], а если пусто — из [command]. */
    fun displayLabel(): String {
        val manual = label.trim()
        if (manual.isNotEmpty()) return manual

        val cmd = command.trim()
        if (cmd.isEmpty()) return ""

        val parts = cmd.split(":")
        if (parts.size >= 2) {
            val short = parts[1].trim()
            if (short.isNotEmpty()) return short
        }
        return cmd
    }

    /** Есть ли хотя бы один свайп-бинд. */
    fun hasSwipeCommands(): Boolean {
        return swipeUpCmd.isNotBlank() ||
            swipeDownCmd.isNotBlank() ||
            swipeLeftCmd.isNotBlank() ||
            swipeRightCmd.isNotBlank()
    }

    /** Является ли элемент аналоговым триггером. */
    fun isTriggerType(): Boolean = type == ControlType.TRIGGER

    /** Дубликат элемента с новым id и смещением, но с полным сохранением настроек. */
    fun duplicateWithOffset(dx: Float, dy: Float): ControlElement {
        val copyElement = copy(
            id = UUID.randomUUID().toString(),
            xPct = (xPct + dx).coerceIn(0f, 1f),
            yPct = (yPct + dy).coerceIn(0f, 1f)
        )
        copyElement.normalize()
        return copyElement
    }

    private fun safeFloat(value: Float, fallback: Float, min: Float, max: Float): Float {
        if (value.isNaN() || value.isInfinite()) return fallback
        return value.coerceIn(min, max)
    }
}

/** Профиль раскладки: имя, соотношение сторон экрана и список элементов. */
data class LayoutProfile(
    var name: String = "Default",
    var aspectRatio: Float = 2.22f,
    var elements: MutableList<ControlElement> = mutableListOf()
) {

    /** Нормализует все элементы и общие параметры профиля. */
    fun normalize() {
        if (name.isBlank()) name = "Default"
        if (aspectRatio.isNaN() || aspectRatio.isInfinite() || aspectRatio <= 0f) {
            aspectRatio = 2.22f
        }
        for (element in elements) {
            element.normalize()
        }
    }

    /** Поиск элемента по id. */
    fun findById(id: String?): ControlElement? {
        if (id == null) return null
        for (element in elements) {
            if (element.id == id) return element
        }
        return null
    }

    /** Глубокая копия профиля (элементы тоже копируются). */
    fun copyDeep(): LayoutProfile {
        val copyElements = ArrayList<ControlElement>(elements.size)
        for (element in elements) {
            copyElements.add(element.copy())
        }
        return LayoutProfile(
            name = name,
            aspectRatio = aspectRatio,
            elements = copyElements
        )
    }
}

/** Готовые стартовые раскладки. */
object DefaultProfiles {

    /**
     * Базовый профиль для шутера:
     * левый стик (WASD), кнопки LMB, RMB, SPACE, R, LSHIFT, C.
     */
    fun createDefaultShooterProfile(): LayoutProfile {
        val elements = ArrayList<ControlElement>()

        elements.add(
            ControlElement(
                id = "stick_left",
                type = ControlType.STICK,
                shape = ButtonShape.CIRCLE,
                label = "STICK",
                xPct = 0.16f,
                yPct = 0.62f,
                widthPct = 0.17f,
                heightPct = 0.38f,
                alpha = 0.35f,
                command = "WASD"
            )
        )

        elements.add(button("btn_lmb", "LMB", "KEY:LMB", 0.84f, 0.68f, 0.10f, 0.22f, 0.55f))
        elements.add(button("btn_rmb", "RMB", "KEY:RMB", 0.76f, 0.26f, 0.085f, 0.19f, 0.50f))
        elements.add(button("btn_space", "SPACE", "KEY:SPACE", 0.90f, 0.26f, 0.08f, 0.18f, 0.50f))
        elements.add(button("btn_r", "R", "KEY:R", 0.62f, 0.86f, 0.065f, 0.145f, 0.45f))
        elements.add(button("btn_shift", "LSHIFT", "KEY:LSHIFT", 0.38f, 0.86f, 0.09f, 0.20f, 0.45f))
        elements.add(button("btn_c", "C", "KEY:C", 0.50f, 0.86f, 0.06f, 0.135f, 0.45f))

        val profile = LayoutProfile(
            name = "Default Shooter",
            aspectRatio = 2.22f,
            elements = elements
        )
        profile.normalize()
        return profile
    }

    private fun button(
        id: String,
        label: String,
        command: String,
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        alpha: Float
    ): ControlElement {
        return ControlElement(
            id = id,
            type = ControlType.BUTTON,
            shape = ButtonShape.CIRCLE,
            label = label,
            xPct = x,
            yPct = y,
            widthPct = width,
            heightPct = height,
            alpha = alpha,
            command = command
        )
    }
}
