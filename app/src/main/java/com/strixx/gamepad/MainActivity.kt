package com.strixx.gamepad

import android.app.AlertDialog
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Главная и единственная Activity приложения.
 *
 * Вся разметка строится программно — классические View, без Jetpack Compose.
 * Слои:
 *   GamepadCanvasView (весь экран) -> оверлей подключения -> кнопка Edit -> панель правки.
 *
 * Транспорт:
 *   127.0.0.1  -> TCP (USB через "adb reverse tcp:5555 tcp:5555", tcpNoDelay=true);
 *   остальные  -> UDP (Wi-Fi).
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"

        private const val PREF_NAME = "strixx_prefs"
        private const val KEY_IP = "ip"
        private const val KEY_PROFILES = "profiles"
        private const val KEY_ACTIVE = "active_profile"
        private const val KEY_GYRO_ENABLED = "gyro_enabled"
        private const val KEY_GYRO_SENS = "gyro_sens"
        private const val KEY_GYRO_ALPHA = "gyro_alpha"
        private const val KEY_GYRO_HZ = "gyro_hz"
        private const val KEY_INVERT_X = "invert_x"
        private const val KEY_INVERT_Y = "invert_y"
        private const val KEY_GYRO_GAMEPAD = "gyro_gamepad"

        private const val PORT = 5555
        private const val BASE_PIXELS_PER_RADIAN = 1100f

        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        private const val COLOR_ACCENT = 0xFF0A84FF.toInt()
        private const val COLOR_TEXT = 0xFFFFFFFF.toInt()
        private const val COLOR_HINT = 0xFF9AA4B2.toInt()

        private const val USB_HOST = "127.0.0.1"
    }

    /** Пара «подпись в Spinner — значение команды протокола». */
    private data class CommandChoice(val label: String, val value: String)

    // ------------------------------------------------------------- поля ---

    private lateinit var prefs: SharedPreferences
    private lateinit var gson: Gson

    private lateinit var root: FrameLayout
    private lateinit var canvasView: GamepadCanvasView
    private lateinit var connectOverlay: FrameLayout
    private lateinit var editButton: Button
    private lateinit var editBar: LinearLayout

    private lateinit var ipEdit: EditText
    private lateinit var profileSpinner: Spinner
    private lateinit var gyroCheck: CheckBox
    private lateinit var connectButton: Button
    private lateinit var statusTextView: TextView

    private lateinit var udp: UdpClient
    private lateinit var gyro: GyroController

    private val profiles: ArrayList<LayoutProfile> = ArrayList()
    private var activeIndex: Int = 0

    private var editMode: Boolean = false
    private var connected: Boolean = false
    private var suppressSpinnerCallback: Boolean = false

    private var gyroEnabledActive: Boolean = false
    private var gyroSens: Float = 1.0f
    private var gyroAlpha: Float = 0.35f
    private var gyroHz: Int = 0
    private var invertX: Boolean = false
    private var invertY: Boolean = false
    private var gyroGamepadMode: Boolean = false

    // ------------------------------------------------------------- lifecycle ---

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
        gson = GsonBuilder().disableHtmlEscaping().create()

        applyImmersiveFlags()
        loadSettings()
        loadProfiles()

        val initialHost = prefs.getString(KEY_IP, "")?.trim().orEmpty()
        udp = UdpClient(
            if (initialHost.isEmpty()) UdpClient.DEFAULT_HOST else initialHost,
            PORT
        )

        gyro = GyroController(this) { packet -> sendPacket(packet) }
        gyro.onSample = { x, y ->
            if (canvasView.hasGyroIndicator()) {
                canvasView.setGyroState(gyro.isRunning, x, y)
            }
        }
        applyGyroSettings()

        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        setContentView(root)

        canvasView = GamepadCanvasView(this)
        canvasView.onPacket = { packet -> sendPacket(packet) }
        canvasView.onProfileChanged = { saveProfiles() }
        canvasView.onSelectionChanged = { _ -> }
        root.addView(canvasView, FrameLayout.LayoutParams(MATCH, MATCH))

        buildConnectOverlay()
        buildEditButton()
        buildEditBar()

        applyActiveProfileToCanvas()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (editMode) {
                    setEditMode(false)
                } else {
                    finish()
                }
            }
        })
        
        Disclaimer.showIfNeeded(this)
        
        Log.d(TAG, "MainActivity создана, профилей: ${profiles.size}")
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFlags()
        if (connected) {
            applyGyroSettings()
            applyGyroRunState()
        }
    }

    override fun onPause() {
        gyro.stop()
        canvasView.setGyroState(false, 0f, 0f)
        super.onPause()
    }

    override fun onDestroy() {
        gyro.release()
        udp.close()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFlags()
    }

    // -------------------------------------------------------------- immersive ---

    private fun applyImmersiveFlags() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    // -------------------------------------------------------- отправка пакетов ---

    /**
     * Шлёт пакет в сеть. Приводит пакеты колесика к формату протокола:
     * GamepadCanvasView для кнопки с командой "WHEEL:1" формирует "WHEEL:1:1"
     * (нажатие) и "WHEEL:1:0" (отпускание). На сервер должно уйти только "WHEEL:1"
     * и только по нажатию.
     */
    private fun sendPacket(raw: String) {
        val packet = normalizePacket(raw)
        if (packet.isEmpty()) return
        udp.send(packet)
    }

    private fun normalizePacket(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""

        if (trimmed.regionMatches(0, "WHEEL:", 0, 6, ignoreCase = true)) {
            val parts = trimmed.split(":")
            if (parts.size >= 3) {
                val direction = parts[1].trim()
                val pressed = parts[2].trim() == "1"
                if (!pressed) return ""
                return "WHEEL:$direction"
            }
            return trimmed
        }

        return trimmed
    }

    // ------------------------------------------------------------- настройки ---

    private fun loadSettings() {
        gyroEnabledActive = prefs.getBoolean(KEY_GYRO_ENABLED, false)
        gyroSens = prefs.getFloat(KEY_GYRO_SENS, 1.0f).coerceIn(0.2f, 4.0f)
        gyroAlpha = prefs.getFloat(KEY_GYRO_ALPHA, 0.35f).coerceIn(0.10f, 1.0f)
        gyroHz = prefs.getInt(KEY_GYRO_HZ, 0)
        invertX = prefs.getBoolean(KEY_INVERT_X, false)
        invertY = prefs.getBoolean(KEY_INVERT_Y, false)
        gyroGamepadMode = prefs.getBoolean(KEY_GYRO_GAMEPAD, false)
    }

    private fun saveSettings() {
        prefs.edit()
            .putBoolean(KEY_GYRO_ENABLED, gyroEnabledActive)
            .putFloat(KEY_GYRO_SENS, gyroSens)
            .putFloat(KEY_GYRO_ALPHA, gyroAlpha)
            .putInt(KEY_GYRO_HZ, gyroHz)
            .putBoolean(KEY_INVERT_X, invertX)
            .putBoolean(KEY_INVERT_Y, invertY)
            .putBoolean(KEY_GYRO_GAMEPAD, gyroGamepadMode)
            .apply()
    }

    private fun applyGyroSettings() {
        gyro.sensitivityX = gyroSens
        gyro.sensitivityY = gyroSens
        gyro.invertX = invertX
        gyro.invertY = invertY
        gyro.smoothingAlpha = gyroAlpha
        gyro.mousePixelsPerRadian = BASE_PIXELS_PER_RADIAN * gyroSens
        gyro.setSamplingHz(gyroHz)
        gyro.mode = if (gyroGamepadMode) {
            GyroController.Mode.GAMEPAD
        } else {
            GyroController.Mode.MOUSE
        }
    }

    private fun applyGyroRunState() {
        if (gyroEnabledActive && connected) {
            if (!gyro.isAvailable) {
                toast("Гироскоп недоступен на этом устройстве")
                canvasView.setGyroState(false, 0f, 0f)
                return
            }
            applyGyroSettings()
            gyro.start()
            canvasView.setGyroState(gyro.isRunning, gyro.outputX, gyro.outputY)
        } else {
            gyro.stop()
            canvasView.setGyroState(false, 0f, 0f)
        }
    }

    // ------------------------------------------------------------- профили ---

    private fun loadProfiles() {
        profiles.clear()
        val json = prefs.getString(KEY_PROFILES, null)
        if (!json.isNullOrBlank()) {
            try {
                val type = object : TypeToken<ArrayList<LayoutProfile?>>() {}.type
                val loaded: List<LayoutProfile?>? = gson.fromJson(json, type)
                if (loaded != null) {
                    for (item in loaded) {
                        val candidate: LayoutProfile? = item
                        if (candidate == null) continue
                        profiles.add(LayoutFactory.sanitize(candidate))
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Не удалось прочитать профили: ${e.message}")
            }
        }

        if (profiles.isEmpty()) {
            profiles.add(LayoutFactory.shooterProfile())
            profiles.add(LayoutFactory.xboxProfile())
        }

        activeIndex = prefs.getInt(KEY_ACTIVE, 0).coerceIn(0, profiles.size - 1)
    }

    private fun saveProfiles() {
        for (p in profiles) p.normalize()
        prefs.edit()
            .putString(KEY_PROFILES, gson.toJson(profiles))
            .putInt(KEY_ACTIVE, activeIndex)
            .apply()
    }

    private fun activeProfile(): LayoutProfile? {
        if (profiles.isEmpty()) return null
        activeIndex = activeIndex.coerceIn(0, profiles.size - 1)
        return profiles[activeIndex]
    }

    private fun applyActiveProfileToCanvas() {
        val profile = activeProfile() ?: return
        profile.normalize()
        canvasView.setProfile(profile)
        canvasView.onPacket = { packet -> sendPacket(packet) }
        canvasView.onProfileChanged = { saveProfiles() }
    }

    private fun refreshProfileSpinner() {
        val names = ArrayList<String>()
        for (p in profiles) names.add(p.name)

        suppressSpinnerCallback = true
        profileSpinner.adapter = darkAdapter(names)
        profileSpinner.setSelection(activeIndex.coerceIn(0, profiles.size - 1), false)
        suppressSpinnerCallback = false

        profileSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                if (suppressSpinnerCallback) return
                if (position !in profiles.indices) return
                if (position == activeIndex) return

                activeIndex = position
                prefs.edit().putInt(KEY_ACTIVE, activeIndex).apply()
                setEditMode(false)
                applyActiveProfileToCanvas()
                saveProfiles()
                toast("Профиль: " + profiles[activeIndex].name)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // Ничего не делаем.
            }
        }
    }

    // --------------------------------------------------- программная разметка ---

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun panelBackground(): GradientDrawable {
        val bg = GradientDrawable()
        bg.cornerRadius = dp(16f)
        bg.setColor(Color.argb(228, 12, 14, 18))
        bg.setStroke(dp(1f).toInt(), Color.argb(80, 255, 255, 255))
        return bg
    }

    private fun fieldBackground(): GradientDrawable {
        val bg = GradientDrawable()
        bg.cornerRadius = dp(8f)
        bg.setColor(Color.argb(255, 24, 28, 34))
        bg.setStroke(dp(1f).toInt(), Color.argb(120, 255, 255, 255))
        return bg
    }

    private fun styleButton(button: Button, filled: Boolean) {
        button.isAllCaps = false
        button.textSize = 15f
        button.setTextColor(Color.WHITE)
        button.minimumHeight = dp(48f).toInt()
        button.stateListAnimator = null

        val bg = GradientDrawable()
        bg.cornerRadius = dp(10f)
        if (filled) {
            bg.setColor(COLOR_ACCENT)
        } else {
            bg.setColor(Color.argb(190, 32, 38, 46))
            bg.setStroke(dp(1f).toInt(), Color.argb(110, 255, 255, 255))
        }
        button.background = bg
        button.setPadding(dp(12f).toInt(), dp(10f).toInt(), dp(12f).toInt(), dp(10f).toInt())
    }

    private fun dialogLabel(text: String): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.setTextColor(COLOR_TEXT)
        tv.textSize = 14f
        tv.setPadding(0, dp(10f).toInt(), 0, dp(4f).toInt())
        return tv
    }

    private fun darkAdapter(items: List<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            items
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                if (view is TextView) {
                    view.setTextColor(COLOR_TEXT)
                    view.textSize = 15f
                }
                return view
            }

            override fun getDropDownView(
                position: Int,
                convertView: View?,
                parent: ViewGroup
            ): View {
                val view = super.getDropDownView(position, convertView, parent)
                if (view is TextView) {
                    view.setTextColor(Color.BLACK)
                    view.textSize = 15f
                }
                return view
            }
        }
    }

    private fun buildSeekBlock(
        title: String,
        min: Float,
        max: Float,
        initial: Float,
        out: (Float) -> Unit
    ): LinearLayout {
        val clamped = initial.coerceIn(min, max)
        out(clamped)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.VERTICAL
        row.setPadding(0, dp(6f).toInt(), 0, 0)

        val label = TextView(this)
        label.setTextColor(COLOR_TEXT)
        label.textSize = 14f
        label.text = String.format(Locale.US, "%s: %.2f", title, clamped)
        row.addView(label)

        val steps = 100
        val seek = SeekBar(this)
        seek.max = steps
        val startProgress = (((clamped - min) / (max - min)) * steps).roundToInt()
            .coerceIn(0, steps)
        seek.progress = startProgress

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = min + (max - min) * (progress.toFloat() / steps.toFloat())
                label.text = String.format(Locale.US, "%s: %.2f", title, value)
                out(value)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                // Не используется.
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                // Не используется.
            }
        })

        row.addView(seek)
        return row
    }

    private fun buildCheckRow(text: String, checked: Boolean, out: (Boolean) -> Unit): CheckBox {
        val box = CheckBox(this)
        box.text = text
        box.setTextColor(COLOR_TEXT)
        box.textSize = 14f
        box.isChecked = checked
        out(checked)
        box.setOnCheckedChangeListener { _, isChecked -> out(isChecked) }
        return box
    }

    private fun createChoiceSpinner(
        choices: List<CommandChoice>,
        currentValue: String,
        onPick: (String) -> Unit
    ): Spinner {
        val labels = ArrayList<String>()
        val values = ArrayList<String>()
        for (choice in choices) {
            labels.add(choice.label)
            values.add(choice.value)
        }

        val spinner = Spinner(this)
        spinner.background = fieldBackground()
        spinner.adapter = darkAdapter(labels)

        var index = 0
        for (i in values.indices) {
            if (values[i] == currentValue) {
                index = i
                break
            }
        }
        spinner.setSelection(index, false)

        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                if (position in values.indices) onPick(values[position])
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // Не используется.
            }
        }
        return spinner
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------- списки команд (полный ввод) ---

    /**
     * Полный список привязываемых команд:
     *  - Мышь: ЛКМ/ПКМ/колесико/боковые/колесико вверх/вниз;
     *  - Клавиатура: A-Z, 0-9, управляющие, стрелки, знаки препинания;
     *  - F-клавиши F1-F12;
     *  - Numpad 0-9, Add/Sub/Mul/Div/Enter/Dot;
     *  - Xbox: A/B/X/Y, LB/RB, LT/RT, LS/RS, Start/Back.
     */
    private fun buildCommandChoices(): ArrayList<CommandChoice> {
        val items = ArrayList<CommandChoice>()

        // --- Мышь ---
        items.add(CommandChoice("Мышь: ЛКМ", "KEY:LMB"))
        items.add(CommandChoice("Мышь: ПКМ", "KEY:RMB"))
        items.add(CommandChoice("Мышь: Нажатие колесика", "KEY:MMB"))
        items.add(CommandChoice("Мышь: Боковая 1", "KEY:MB4"))
        items.add(CommandChoice("Мышь: Боковая 2", "KEY:MB5"))
        items.add(CommandChoice("Мышь: Колесико вверх", "WHEEL:1"))
        items.add(CommandChoice("Мышь: Колесико вниз", "WHEEL:-1"))

        // --- Клавиши: буквы A-Z ---
        for (ch in 'A'..'Z') {
            items.add(CommandChoice("Клавиша: $ch", "KEY:$ch"))
        }

        // --- Клавиши: цифры верхнего ряда 0-9 ---
        for (d in '0'..'9') {
            items.add(CommandChoice("Клавиша: $d", "KEY:$d"))
        }

        // --- Клавиши: управляющие и модификаторы ---
        val controlKeys = listOf(
            Pair("SPACE", "Пробел"),
            Pair("ENTER", "Enter"),
            Pair("TAB", "Tab"),
            Pair("ESC", "Esc"),
            Pair("BACKSPACE", "Backspace"),
            Pair("CAPSLOCK", "Caps Lock"),
            Pair("LSHIFT", "Left Shift"),
            Pair("RSHIFT", "Right Shift"),
            Pair("LCTRL", "Left Ctrl"),
            Pair("RCTRL", "Right Ctrl"),
            Pair("LALT", "Left Alt"),
            Pair("RALT", "Right Alt"),
            Pair("LWIN", "Left Win"),
            Pair("INSERT", "Insert"),
            Pair("DELETE", "Delete"),
            Pair("HOME", "Home"),
            Pair("END", "End"),
            Pair("PAGEUP", "Page Up"),
            Pair("PAGEDOWN", "Page Down"),
            Pair("PRINTSCREEN", "Print Screen"),
            Pair("PAUSE", "Pause"),
            Pair("NUMLOCK", "Num Lock"),
            Pair("SCROLLLOCK", "Scroll Lock")
        )
        for ((code, human) in controlKeys) {
            items.add(CommandChoice("Клавиша: $human", "KEY:$code"))
        }

        // --- Клавиши: стрелки ---
        items.add(CommandChoice("Стрелка: Вверх", "KEY:UP"))
        items.add(CommandChoice("Стрелка: Вниз", "KEY:DOWN"))
        items.add(CommandChoice("Стрелка: Влево", "KEY:LEFT"))
        items.add(CommandChoice("Стрелка: Вправо", "KEY:RIGHT"))

        // --- Клавиши: знаки препинания ---
        val punctuation = listOf(
            Pair("GRAVE", "Тильда / Ё (`)"),
            Pair("MINUS", "Минус (-)"),
            Pair("EQUALS", "Равно (=)"),
            Pair("LBRACKET", "Скобка ["),
            Pair("RBRACKET", "Скобка ]"),
            Pair("BACKSLASH", "Обратный слэш (\\)"),
            Pair("SEMICOLON", "Точка с запятой (;)"),
            Pair("APOSTROPHE", "Кавычка (')"),
            Pair("COMMA", "Запятая (,)"),
            Pair("PERIOD", "Точка (.)"),
            Pair("SLASH", "Слэш (/)")
        )
        for ((code, human) in punctuation) {
            items.add(CommandChoice("Клавиша: $human", "KEY:$code"))
        }

        // --- F-клавиши ---
        for (i in 1..12) {
            items.add(CommandChoice("F-клавиши: F$i", "KEY:F$i"))
        }

        // --- Numpad ---
        for (i in 0..9) {
            items.add(CommandChoice("Numpad: Num$i", "KEY:NUM$i"))
        }
        items.add(CommandChoice("Numpad: Add (+)", "KEY:NUM_ADD"))
        items.add(CommandChoice("Numpad: Sub (-)", "KEY:NUM_SUB"))
        items.add(CommandChoice("Numpad: Mul (*)", "KEY:NUM_MUL"))
        items.add(CommandChoice("Numpad: Div (/)", "KEY:NUM_DIV"))
        items.add(CommandChoice("Numpad: Enter", "KEY:NUM_ENTER"))
        items.add(CommandChoice("Numpad: Dot (.)", "KEY:NUM_DOT"))

        // --- Xbox ---
        items.add(CommandChoice("Xbox: A", "XBTN:A"))
        items.add(CommandChoice("Xbox: B", "XBTN:B"))
        items.add(CommandChoice("Xbox: X", "XBTN:X"))
        items.add(CommandChoice("Xbox: Y", "XBTN:Y"))
        items.add(CommandChoice("Xbox: LB", "XBTN:LB"))
        items.add(CommandChoice("Xbox: RB", "XBTN:RB"))
        items.add(CommandChoice("Xbox: LT", "XBTN:LT"))
        items.add(CommandChoice("Xbox: RT", "XBTN:RT"))
        items.add(CommandChoice("Xbox: LS", "XBTN:LS"))
        items.add(CommandChoice("Xbox: RS", "XBTN:RS"))
        items.add(CommandChoice("Xbox: Start", "XBTN:START"))
        items.add(CommandChoice("Xbox: Back", "XBTN:BACK"))

        return items
    }

    private fun commandChoicesFor(current: String): ArrayList<CommandChoice> {
        val list = ArrayList<CommandChoice>()
        list.add(CommandChoice("— Не назначено —", ""))
        list.addAll(buildCommandChoices())

        val trimmed = current.trim()
        if (trimmed.isNotEmpty()) {
            var exists = false
            for (item in list) {
                if (item.value == trimmed) {
                    exists = true
                    break
                }
            }
            if (!exists) {
                list.add(CommandChoice("$trimmed (текущая команда)", trimmed))
            }
        }
        return list
    }

    private fun triggerChoicesFor(current: String): ArrayList<CommandChoice> {
        val list = ArrayList<CommandChoice>()
        list.add(CommandChoice("Xbox RT (аналоговый триггер)", "XAXIS:RT"))
        list.add(CommandChoice("Xbox LT (аналоговый триггер)", "XAXIS:LT"))
        list.add(CommandChoice("Xbox RB (бампер)", "XBTN:RB"))
        list.add(CommandChoice("Xbox LB (бампер)", "XBTN:LB"))
        list.add(CommandChoice("Xbox RT (как кнопка)", "XBTN:RT"))
        list.add(CommandChoice("Xbox LT (как кнопка)", "XBTN:LT"))

        val trimmed = current.trim()
        if (trimmed.isNotEmpty()) {
            var exists = false
            for (item in list) {
                if (item.value == trimmed) {
                    exists = true
                    break
                }
            }
            if (!exists) {
                list.add(CommandChoice("$trimmed (текущая команда)", trimmed))
            }
        }
        return list
    }

    private fun stickChoices(): ArrayList<CommandChoice> {
        val list = ArrayList<CommandChoice>()
        list.add(CommandChoice("WASD (KEY:W/A/S/D)", "WASD"))
        list.add(CommandChoice("Стрелки (KEY:UP/LEFT/DOWN/RIGHT)", "ARROWS"))
        list.add(CommandChoice("Xbox левый стик (XAXIS:LX/LY)", "LXLY"))
        list.add(CommandChoice("Xbox правый стик (XAXIS:RX/RY)", "RXRY"))
        return list
    }

    // -------------------------------------------------- оверлей подключения ---

    private fun buildConnectOverlay() {
        val overlay = FrameLayout(this)
        overlay.setBackgroundColor(Color.argb(175, 0, 0, 0))

        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.background = panelBackground()
        panel.setPadding(dp(18f).toInt(), dp(14f).toInt(), dp(18f).toInt(), dp(14f).toInt())

        val title = TextView(this)
        title.text = "STRIXX GAMEPAD"
        title.setTextColor(COLOR_TEXT)
        title.textSize = 20f
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        title.gravity = Gravity.CENTER
        panel.addView(title)

        val subtitle = TextView(this)
        subtitle.text = "UDP 5555 (Wi-Fi) / TCP 5555 (USB, adb reverse)"
        subtitle.setTextColor(COLOR_HINT)
        subtitle.textSize = 12f
        subtitle.gravity = Gravity.CENTER
        subtitle.setPadding(0, dp(2f).toInt(), 0, dp(8f).toInt())
        panel.addView(subtitle)

        panel.addView(dialogLabel("IP-адрес ПК"))

        val ipRow = LinearLayout(this)
        ipRow.orientation = LinearLayout.HORIZONTAL

               val ip = EditText(this)
        ip.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        ip.setSingleLine(true)
        ip.setTextColor(COLOR_TEXT)
        ip.setHintTextColor(COLOR_HINT)
        ip.hint = "192.168.1.50"
        ip.background = fieldBackground()
        ip.setPadding(dp(10f).toInt(), dp(9f).toInt(), dp(10f).toInt(), dp(9f).toInt())
        ip.setText(prefs.getString(KEY_IP, ""))
        ipRow.addView(ip, LinearLayout.LayoutParams(0, WRAP, 1f))
        ipEdit = ip

        val usbButton = Button(this)
        usbButton.text = "USB (127.0.0.1)"
        styleButton(usbButton, filled = false)
        usbButton.textSize = 12f
        usbButton.setPadding(dp(10f).toInt(), dp(8f).toInt(), dp(10f).toInt(), dp(8f).toInt())
        usbButton.setOnClickListener {
            ipEdit.setText(USB_HOST)
            ipEdit.setSelection(ipEdit.text.length)
            statusTextView.text = "USB: TCP 127.0.0.1:5555 (adb reverse tcp:5555 tcp:5555)"
            toast("USB-адрес установлен: $USB_HOST")
        }
        val usbParams = LinearLayout.LayoutParams(WRAP, WRAP)
        usbParams.setMargins(dp(8f).toInt(), 0, 0, 0)
        ipRow.addView(usbButton, usbParams)

        panel.addView(ipRow)

        panel.addView(dialogLabel("Профиль раскладки"))

        val spinner = Spinner(this)
        spinner.background = fieldBackground()
        panel.addView(spinner)
        profileSpinner = spinner

        val gyroBox = CheckBox(this)
        gyroBox.text = "Включить гироскоп (обзор поворотом устройства)"
        gyroBox.setTextColor(COLOR_TEXT)
        gyroBox.textSize = 14f
        gyroBox.isChecked = gyroEnabledActive
        gyroBox.setPadding(0, dp(10f).toInt(), 0, dp(4f).toInt())
        gyroBox.setOnCheckedChangeListener { _, checked ->
            gyroEnabledActive = checked
            prefs.edit().putBoolean(KEY_GYRO_ENABLED, checked).apply()
            applyGyroRunState()
        }
        panel.addView(gyroBox)
        gyroCheck = gyroBox

        val connect = Button(this)
        connect.text = "Connect"
        styleButton(connect, filled = true)
        connect.textSize = 18f
        connect.minimumHeight = dp(56f).toInt()
        connect.setOnClickListener { doConnect() }
        panel.addView(
            connect,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12f).toInt() }
        )
        connectButton = connect

        val status = TextView(this)
        status.setTextColor(COLOR_HINT)
        status.textSize = 12f
        status.gravity = Gravity.CENTER
        status.text = "Введите IP-адрес ПК и нажмите Connect"
        panel.addView(
            status,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8f).toInt() }
        )
        statusTextView = status

        val scroll = ScrollView(this)
        scroll.isFillViewport = true
        scroll.addView(panel)

        val lp = FrameLayout.LayoutParams(dp(420f).toInt(), MATCH)
        lp.gravity = Gravity.CENTER
        lp.setMargins(0, dp(10f).toInt(), 0, dp(10f).toInt())
        overlay.addView(scroll, lp)

        root.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))
        connectOverlay = overlay

        refreshProfileSpinner()
    }

    // ------------------------------------------------------------ кнопка Edit ---

    private fun buildEditButton() {
        val button = Button(this)
        button.text = "Edit"
        styleButton(button, filled = false)
        button.visibility = View.GONE
        button.setOnClickListener { setEditMode(!editMode) }
        button.setOnLongClickListener {
            setEditMode(false)
            editButton.visibility = View.GONE
            connectOverlay.visibility = View.VISIBLE
            refreshProfileSpinner()
            true
        }

        val lp = FrameLayout.LayoutParams(WRAP, WRAP)
        lp.gravity = Gravity.TOP or Gravity.END
        lp.setMargins(0, dp(10f).toInt(), dp(10f).toInt(), 0)
        root.addView(button, lp)
        editButton = button
    }

    // ------------------------------------------------------------- панель правки ---

    private fun buildEditBar() {
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.setBackgroundColor(Color.argb(220, 10, 12, 16))
        bar.setPadding(dp(8f).toInt(), dp(8f).toInt(), dp(8f).toInt(), dp(8f).toInt())
        bar.visibility = View.GONE

        val addBtn = Button(this)
        addBtn.text = "Add"
        styleButton(addBtn, filled = false)
        addBtn.setOnClickListener { showAddDialog() }

        val editBtn = Button(this)
        editBtn.text = "Edit"
        styleButton(editBtn, filled = false)
        editBtn.setOnClickListener { showEditDialog() }

        val delBtn = Button(this)
        delBtn.text = "Delete"
        styleButton(delBtn, filled = false)
        delBtn.setOnClickListener {
            if (canvasView.deleteSelected()) {
                saveProfiles()
                toast("Элемент удалён")
            } else {
                toast("Сначала выделите элемент")
            }
        }

        val setBtn = Button(this)
        setBtn.text = "Settings"
        styleButton(setBtn, filled = false)
        setBtn.setOnClickListener { showSettingsDialog() }

        val btnParams = LinearLayout.LayoutParams(0, WRAP, 1f)
        val margin = dp(4f).toInt()
        btnParams.setMargins(margin, 0, margin, 0)

        bar.addView(addBtn, btnParams)
        bar.addView(editBtn, LinearLayout.LayoutParams(btnParams))
        bar.addView(delBtn, LinearLayout.LayoutParams(btnParams))
        bar.addView(setBtn, LinearLayout.LayoutParams(btnParams))

        val lp = FrameLayout.LayoutParams(MATCH, WRAP)
        lp.gravity = Gravity.BOTTOM
        root.addView(bar, lp)
        editBar = bar
    }

    private fun setEditMode(on: Boolean) {
        if (editMode == on) return
        editMode = on
        canvasView.isEditMode = on
        editButton.text = if (on) "Done" else "Edit"
        editBar.visibility = if (on) View.VISIBLE else View.GONE
        if (!on) {
            saveProfiles()
        }
    }

    // ----------------------------------------------------------- подключение ---

    private fun doConnect() {
        val ip = ipEdit.text.toString().trim()
        if (ip.isEmpty()) {
            statusTextView.text = "Укажите IP-адрес ПК"
            toast("Укажите IP-адрес ПК")
            return
        }

        prefs.edit().putString(KEY_IP, ip).apply()
        udp.setTarget(ip, PORT)

        saveSettings()
        saveProfiles()

        connected = true
        applyGyroSettings()
        applyActiveProfileToCanvas()
        applyGyroRunState()

        connectOverlay.visibility = View.GONE
        editButton.visibility = View.VISIBLE
        setEditMode(false)

        val transportName = if (UdpClient.isLocalHost(ip)) "TCP/USB" else "UDP/Wi-Fi"
        toast("Подключение к " + ip + ":" + PORT + " (" + transportName + ")")
    }

    // ------------------------------------------------------------- диалоги ---

    private fun showAddDialog() {
        if (canvasView.profile == null) {
            toast("Сначала подключитесь к ПК")
            return
        }

        val items = arrayOf(
            "Кнопка",
            "Стик (WASD / оси Xbox)",
            "Тачпад (обзор)",
            "Триггер / бампер"
        )

        AlertDialog.Builder(this)
            .setTitle("Добавить элемент")
            .setItems(items) { _, which ->
                val element: ControlElement = when (which) {
                    0 -> ControlElement(
                        type = ControlType.BUTTON,
                        label = "LMB",
                        xPercent = 50f,
                        yPercent = 50f,
                        radiusPercent = 8f,
                        alpha = 0.40f,
                        command = "KEY:LMB"
                    )
                    1 -> ControlElement(
                        type = ControlType.STICK,
                        label = "WASD",
                        xPercent = 22f,
                        yPercent = 62f,
                        radiusPercent = 13f,
                        alpha = 0.32f,
                        stickMode = StickMode.KEYBOARD,
                        upCommand = "KEY:W",
                        downCommand = "KEY:S",
                        leftCommand = "KEY:A",
                        rightCommand = "KEY:D"
                    )
                    2 -> ControlElement(
                        type = ControlType.TAPZONE,
                        label = "LOOK",
                        xPercent = 50f,
                        yPercent = 50f,
                        radiusPercent = 14f,
                        alpha = 0.12f,
                        tapSensitivity = 1.0f
                    )
                    else -> ControlElement(
                        type = ControlType.TRIGGER,
                        label = "RT",
                        xPercent = 88f,
                        yPercent = 15f,
                        radiusPercent = 6f,
                        alpha = 0.42f,
                        axisCommand = "RT"
                    )
                }

                val count = canvasView.profile?.elements?.size ?: 0
                val offset = (count % 5) * 4f
                element.xPercent = (element.xPercent + offset).coerceIn(6f, 94f)
                element.yPercent = (element.yPercent + offset).coerceIn(6f, 94f)

                val added = canvasView.addElement(element)
                canvasView.selectElement(added.id)
                setEditMode(true)
                saveProfiles()
                toast("Добавлен элемент: " + added.displayLabel())
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showEditDialog() {
        val element = canvasView.selectedElement
        if (element == null) {
            toast("Сначала выделите элемент на экране")
            return
        }

        val scroll = ScrollView(this)
        val content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(18f).toInt(), dp(10f).toInt(), dp(18f).toInt(), dp(10f).toInt())
        scroll.addView(content)

        content.addView(dialogLabel("Подпись элемента"))
        val labelEdit = EditText(this)
        labelEdit.setText(element.label)
        labelEdit.setTextColor(COLOR_TEXT)
        labelEdit.setHintTextColor(COLOR_HINT)
        labelEdit.hint = "Например: LMB"
        labelEdit.background = fieldBackground()
        labelEdit.setPadding(dp(10f).toInt(), dp(8f).toInt(), dp(10f).toInt(), dp(8f).toInt())
        content.addView(labelEdit)

        var newRadius = element.radiusPercent
        content.addView(
            buildSeekBlock("Размер (радиус, %)", 2f, 40f, element.radiusPercent) { v ->
                newRadius = v
            }
        )

        var newAlpha = element.alpha
        content.addView(
            buildSeekBlock("Прозрачность", 0.10f, 1.00f, element.alpha) { v ->
                newAlpha = v
            }
        )

        var pickedCommand = element.command
        var pickedTrigger = if (element.axisCommand.isNotBlank()) {
            "XAXIS:" + element.axisCommand
        } else {
            element.command
        }
        var pickedStick = detectStickPreset(element)

        when (element.type) {
            ControlType.BUTTON -> {
                content.addView(dialogLabel("Привязанная команда"))
                content.addView(
                    createChoiceSpinner(
                        commandChoicesFor(element.command),
                        element.command
                    ) { value ->
                        pickedCommand = value
                    }
                )
            }

            ControlType.TRIGGER -> {
                content.addView(dialogLabel("Триггер / бампер"))
                content.addView(
                    createChoiceSpinner(
                        triggerChoicesFor(pickedTrigger),
                        pickedTrigger
                    ) { value ->
                        pickedTrigger = value
                    }
                )
            }

            ControlType.STICK -> {
                content.addView(dialogLabel("Режим стика"))
                content.addView(
                    createChoiceSpinner(
                        stickChoices(),
                        detectStickPreset(element)
                    ) { value ->
                        pickedStick = value
                    }
                )
            }

            ControlType.TAPZONE -> {
                content.addView(
                    dialogLabel("Тачпад отправляет MOUSE:<dx>:<dy>. Скорость задаётся в Settings.")
                )
            }

            ControlType.GYRO_INDICATOR -> {
                content.addView(
                    dialogLabel("Индикатор гироскопа. Отображает состояние и вектор наклона.")
                )
            }
        }

        AlertDialog.Builder(this)
            .setTitle("Настройка элемента")
            .setView(scroll)
            .setPositiveButton("Сохранить") { _, _ ->
                element.label = labelEdit.text.toString().trim()
                element.radiusPercent = newRadius
                element.alpha = newAlpha

                when (element.type) {
                    ControlType.BUTTON -> {
                        element.command = pickedCommand
                    }

                    ControlType.TRIGGER -> {
                        if (pickedTrigger.startsWith("XAXIS:")) {
                            element.axisCommand = pickedTrigger
                                .substringAfter("XAXIS:")
                                .trim()
                            element.command = ""
                        } else {
                            element.axisCommand = ""
                            element.command = pickedTrigger
                        }
                    }

                    ControlType.STICK -> {
                        applyStickPreset(element, pickedStick)
                    }

                    ControlType.TAPZONE -> {
                        // Команда не требуется.
                    }

                    ControlType.GYRO_INDICATOR -> {
                        // Команда не требуется.
                    }
                }

                element.normalize()
                canvasView.invalidate()
                saveProfiles()
                toast("Элемент обновлён")
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showSettingsDialog() {
        val profile = activeProfile()
        if (profile == null) {
            toast("Профиль не загружен")
            return
        }

        val scroll = ScrollView(this)
        val content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(18f).toInt(), dp(10f).toInt(), dp(18f).toInt(), dp(10f).toInt())
        scroll.addView(content)

        content.addView(dialogLabel("Скорость тачпада (обзор)"))
        var newTouch = profile.touchSensitivity
        content.addView(
            buildSeekBlock("Тачпад", 0.20f, 4.00f, profile.touchSensitivity) { v ->
                newTouch = v
            }
        )

        content.addView(dialogLabel("Чувствительность гироскопа"))
        var newSens = gyroSens
        content.addView(
            buildSeekBlock("Гироскоп", 0.20f, 4.00f, gyroSens) { v ->
                newSens = v
            }
        )

        content.addView(dialogLabel("Плавность гироскопа (EMA alpha: 0.1 — плавно, 1.0 — резко)"))
        var newAlpha = gyroAlpha
        content.addView(
            buildSeekBlock("Плавность", 0.10f, 1.00f, gyroAlpha) { v ->
                newAlpha = v
            }
        )

        content.addView(dialogLabel("Частота опроса гироскопа"))

        val hzLabels = arrayOf("60 Гц", "120 Гц", "200 Гц", "Макс / GAME")
        val hzValues = intArrayOf(60, 120, 200, 0)

        var newHz = gyroHz
        val hzSpinner = Spinner(this)
        hzSpinner.background = fieldBackground()
        hzSpinner.adapter = darkAdapter(hzLabels.toList())

        var hzIndex = hzValues.size - 1
        for (i in hzValues.indices) {
            if (hzValues[i] == gyroHz) {
                hzIndex = i
                break
            }
        }
        hzSpinner.setSelection(hzIndex, false)
        hzSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                if (position in hzValues.indices) {
                    newHz = hzValues[position]
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // Не используется.
            }
        }
        content.addView(hzSpinner)

        var newInvertX = invertX
        content.addView(
            buildCheckRow("Инверсия оси X гироскопа", invertX) { v ->
                newInvertX = v
            }
        )

        var newInvertY = invertY
        content.addView(
            buildCheckRow("Инверсия оси Y гироскопа", invertY) { v ->
                newInvertY = v
            }
        )

        var newGamepad = gyroGamepadMode
        content.addView(
            buildCheckRow(
                "Гироскоп как правый стик Xbox (XAXIS:RX / XAXIS:RY)",
                gyroGamepadMode
            ) { v ->
                newGamepad = v
            }
        )

        AlertDialog.Builder(this)
            .setTitle("Настройки")
            .setView(scroll)
            .setPositiveButton("Сохранить") { _, _ ->
                profile.touchSensitivity = newTouch
                profile.normalize()

                gyroSens = newSens
                gyroAlpha = newAlpha
                gyroHz = newHz
                invertX = newInvertX
                invertY = newInvertY
                gyroGamepadMode = newGamepad

                applyGyroSettings()
                saveSettings()
                saveProfiles()
                applyGyroRunState()

                toast("Настройки сохранены")
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // --------------------------------------------------------- пресеты стика ---

    private fun detectStickPreset(element: ControlElement): String {
        if (element.stickMode == StickMode.AXIS) {
            val x = element.axisXName.uppercase(Locale.US)
            val y = element.axisYName.uppercase(Locale.US)
            if (x == "RX" || y == "RY") return "RXRY"
            return "LXLY"
        }
        val up = element.upCommand.uppercase(Locale.US)
        if (up.endsWith("UP")) return "ARROWS"
        return "WASD"
    }

    private fun applyStickPreset(element: ControlElement, preset: String) {
        when (preset) {
            "WASD" -> {
                element.stickMode = StickMode.KEYBOARD
                element.upCommand = "KEY:W"
                element.downCommand = "KEY:S"
                element.leftCommand = "KEY:A"
                element.rightCommand = "KEY:D"
                element.axisXName = ""
                element.axisYName = ""
            }

            "ARROWS" -> {
                element.stickMode = StickMode.KEYBOARD
                element.upCommand = "KEY:UP"
                element.downCommand = "KEY:DOWN"
                element.leftCommand = "KEY:LEFT"
                element.rightCommand = "KEY:RIGHT"
                element.axisXName = ""
                element.axisYName = ""
            }

            "LXLY" -> {
                element.stickMode = StickMode.AXIS
                element.axisXName = "LX"
                element.axisYName = "LY"
            }

            "RXRY" -> {
                element.stickMode = StickMode.AXIS
                element.axisXName = "RX"
                element.axisYName = "RY"
            }
        }
    }
}
