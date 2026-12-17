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
    }

    // ------------------------------------------------------------- команды ---

    private val commandValues = arrayOf(
        "KEY:LMB", "KEY:RMB", "KEY:MMB", "KEY:MB4", "KEY:MB5",
        "KEY:W", "KEY:A", "KEY:S", "KEY:D", "KEY:SPACE", "KEY:LSHIFT", "KEY:LCTRL",
        "KEY:C", "KEY:R", "KEY:E", "KEY:F", "KEY:G", "KEY:Q", "KEY:TAB", "KEY:ESC",
        "KEY:1", "KEY:2", "KEY:3", "KEY:4", "KEY:5",
        "XBTN:A", "XBTN:B", "XBTN:X", "XBTN:Y", "XBTN:LB", "XBTN:RB",
        "XBTN:LT", "XBTN:RT", "XBTN:LS", "XBTN:RS", "XBTN:START", "XBTN:BACK"
    )

    private val commandLabels = arrayOf(
        "Мышь: ЛКМ", "Мышь: ПКМ", "Мышь: Колесико", "Мышь: Боковая 1", "Мышь: Боковая 2",
        "Клавиша W", "Клавиша A", "Клавиша S", "Клавиша D",
        "Space / Прыжок", "Left Shift / Бег", "Left Ctrl / Присед",
        "Клавиша C", "Клавиша R", "Клавиша E", "Клавиша F", "Клавиша G", "Клавиша Q",
        "Tab", "Esc",
        "Цифра 1", "Цифра 2", "Цифра 3", "Цифра 4", "Цифра 5",
        "Xbox A", "Xbox B", "Xbox X", "Xbox Y", "Xbox LB", "Xbox RB",
        "Xbox LT", "Xbox RT", "Xbox LS", "Xbox RS", "Xbox Start", "Xbox Back"
    )

    private val triggerValues = arrayOf(
        "XAXIS:RT", "XAXIS:LT", "XBTN:RB", "XBTN:LB", "XBTN:RT", "XBTN:LT"
    )

    private val triggerLabels = arrayOf(
        "Xbox RT (аналоговый триггер)", "Xbox LT (аналоговый триггер)",
        "Xbox RB (бампер)", "Xbox LB (бампер)",
        "Xbox RT (как кнопка)", "Xbox LT (как кнопка)"
    )

    private val stickValues = arrayOf("WASD", "ARROWS", "LXLY", "RXRY")
    private val stickLabels = arrayOf(
        "WASD (KEY:W/A/S/D)", "Стрелки (KEY:UP/LEFT/DOWN/RIGHT)",
        "Xbox левый стик (XAXIS:LX/LY)", "Xbox правый стик (XAXIS:RX/RY)"
    )

    // --------------------------------------------------------------- поля ---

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

        gyro = GyroController(this) { packet -> udp.send(packet) }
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
        canvasView.onPacket = { packet -> udp.send(packet) }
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

    // ------------------------------------------------------------- настройки ---

    private fun loadSettings() {
        gyroEnabledActive = prefs.getBoolean(KEY_GYRO_ENABLED, false)
        gyroSens = prefs.getFloat(KEY_GYRO_SENS, 1.0f).coerceIn(0.2f, 4.0f)
        invertX = prefs.getBoolean(KEY_INVERT_X, false)
        invertY = prefs.getBoolean(KEY_INVERT_Y, false)
        gyroGamepadMode = prefs.getBoolean(KEY_GYRO_GAMEPAD, false)
    }

    private fun saveSettings() {
        prefs.edit()
            .putBoolean(KEY_GYRO_ENABLED, gyroEnabledActive)
            .putFloat(KEY_GYRO_SENS, gyroSens)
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
        gyro.mousePixelsPerRadian = BASE_PIXELS_PER_RADIAN * gyroSens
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
        canvasView.onPacket = { packet -> udp.send(packet) }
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

    private fun createCommandSpinner(
        labels: Array<String>,
        values: Array<String>,
        current: String,
        onPick: (String) -> Unit
    ): Spinner {
        val spinner = Spinner(this)
        spinner.background = fieldBackground()
        spinner.adapter = darkAdapter(labels.toList())

        var index = 0
        for (i in values.indices) {
            if (values[i] == current) {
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
        subtitle.text = "Клиент ввода для PC-сервера (UDP 5555)"
        subtitle.setTextColor(COLOR_HINT)
        subtitle.textSize = 12f
        subtitle.gravity = Gravity.CENTER
        subtitle.setPadding(0, dp(2f).toInt(), 0, dp(8f).toInt())
        panel.addView(subtitle)

        panel.addView(dialogLabel("IP-адрес ПК"))

        val ip = EditText(this)
        ip.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        ip.isSingleLine = true
        ip.setTextColor(COLOR_TEXT)
        ip.setHintTextColor(COLOR_HINT)
        ip.hint = "192.168.1.50"
        ip.background = fieldBackground()
        ip.setPadding(dp(10f).toInt(), dp(9f).toInt(), dp(10f).toInt(), dp(9f).toInt())
        ip.setText(prefs.getString(KEY_IP, ""))
        panel.addView(ip)
        ipEdit = ip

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

        toast("Подключение к " + ip + ":" + PORT)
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
                val options = commandOptions(element.command)
                content.addView(
                    createCommandSpinner(options.first, options.second, element.command) { v ->
                        pickedCommand = v
                    }
                )
            }

            ControlType.TRIGGER -> {
                content.addView(dialogLabel("Триггер / бампер"))
                val options = triggerOptions(pickedTrigger)
                content.addView(
                    createCommandSpinner(options.first, options.second, pickedTrigger) { v ->
                        pickedTrigger = v
                    }
                )
            }

            ControlType.STICK -> {
                content.addView(dialogLabel("Режим стика"))
                content.addView(
                    createCommandSpinner(
                        stickLabels,
                        stickValues,
                        detectStickPreset(element)
                    ) { v ->
                        pickedStick = v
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

    // ------------------------------------------------------ списки команд ---

    private fun commandOptions(current: String): Pair<Array<String>, Array<String>> {
        val labels = ArrayList<String>()
        val values = ArrayList<String>()

        labels.add("— Не назначено —")
        values.add("")

        labels.addAll(commandLabels.toList())
        values.addAll(commandValues.toList())

        if (current.isNotEmpty() && !values.contains(current)) {
            labels.add(current + " (текущая)")
            values.add(current)
        }

        return Pair(labels.toTypedArray(), values.toTypedArray())
    }

    private fun triggerOptions(current: String): Pair<Array<String>, Array<String>> {
        val labels = ArrayList<String>()
        val values = ArrayList<String>()

        labels.addAll(triggerLabels.toList())
        values.addAll(triggerValues.toList())

        if (current.isNotEmpty() && !values.contains(current)) {
            labels.add(current + " (текущая)")
            values.add(current)
        }

        return Pair(labels.toTypedArray(), values.toTypedArray())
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
