package com.strixx.gamepad
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.File
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.roundToInt
import androidx.core.view.doOnLayout

/**
 * Главная (и единственная) Activity приложения.
 *
 * UI строится программно, без XML-разметок.
 * Слои:
 *   GamepadCanvasView -> оверлей подключения -> плавающая кнопка Edit + 👁 -> нижняя панель редактора.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val PREFS = "strixx_prefs"
        private const val PORT = 5555

        private const val KEY_IP = "ip"
        private const val KEY_ACTIVE_PROFILE = "active_profile"
        private const val KEY_GYRO_ON = "gyro_on"
        private const val KEY_GYRO_HZ = "gyro_hz"
        private const val KEY_GYRO_SMOOTH = "gyro_smooth"
        private const val KEY_GYRO_SENS = "gyro_sens"
        private const val KEY_GYRO_INV_X = "gyro_inv_x"
        private const val KEY_GYRO_INV_Y = "gyro_inv_y"
        private const val KEY_GYRO_ADS = "gyro_ads"
        private const val KEY_HAPTIC = "haptic"
        private const val KEY_OVERLAY_ON = "overlay_on"
        private const val KEY_OVERLAY_ALPHA = "overlay_alpha"
        private const val KEY_OVERLAY_MODE = "overlay_mode"
        private const val KEY_EDIT_X = "edit_x"
        private const val KEY_EDIT_Y = "edit_y"

        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        private const val COLOR_ACCENT = 0xFF0A84FF.toInt()
        private const val COLOR_TEXT = 0xFFFFFFFF.toInt()
        private const val COLOR_HINT = 0xFF9AA4B2.toInt()

        private const val USB_HOST = "127.0.0.1"
    }

    // ------------------------------------------------------------- поля --

    private lateinit var prefs: SharedPreferences
    private lateinit var gson: Gson

    private lateinit var root: FrameLayout
    private lateinit var canvasView: GamepadCanvasView
    private lateinit var udpClient: UdpClient
    private lateinit var gyroController: GyroController

    private lateinit var overlay: FrameLayout
    private lateinit var ipField: EditText
    private lateinit var profileSpinner: Spinner
    private lateinit var gyroSwitchView: Switch

    private lateinit var editButton: Button
    private lateinit var eyeButton: Button
    private lateinit var bottomBar: HorizontalScrollView
    private lateinit var gridToggleButton: Button

    private val configDir: File by lazy {
        File(filesDir, "configs").apply { mkdirs() }
    }

    private val profiles: ArrayList<LayoutProfile> = ArrayList()
    private var profileIndex: Int = 0

    private var connected: Boolean = false
    private var editorHidden: Boolean = false
    private var suppressSpinner: Boolean = false

    private var gyroOn: Boolean = false
    private var gyroHz: Int = 0
    private var gyroSmooth: Float = 0.35f
    private var gyroSens: Float = 15f
    private var gyroInvX: Boolean = false
    private var gyroInvY: Boolean = false
    private var gyroAds: Boolean = false
    private var hapticEnabled: Boolean = true
    private var overlayOn: Boolean = false
    private var overlayAlpha: Float = 0.5f
    private var overlayMode: String = "PC"

    private val commandItems: ArrayList<Pair<String, String>> = ArrayList()

    // ---------------------------------------------------------- launchers --

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val json = gson.toJson(currentProfile())
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
            }
            toast("Экспорт выполнен")
        } catch (e: Exception) {
            toast("Ошибка экспорта: ${e.message}")
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val text = contentResolver.openInputStream(uri)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
            if (text == null) {
                toast("Не удалось прочитать файл")
                return@registerForActivityResult
            }
            val loaded = gson.fromJson(text, LayoutProfile::class.java)
            if (loaded == null) {
                toast("Некорректный JSON профиля")
                return@registerForActivityResult
            }
            loaded.normalize()
            if (loaded.name.isBlank()) loaded.name = "Imported"
            loaded.name = uniqueName(loaded.name)

            profiles.add(loaded)
            saveProfile(loaded)
            profileIndex = profiles.size - 1
            refreshProfileSpinner()
            canvasView.profile = loaded
            prefs.edit().putInt(KEY_ACTIVE_PROFILE, profileIndex).apply()
            toast("Импортирован профиль: ${loaded.name}")
        } catch (e: Exception) {
            toast("Ошибка импорта: ${e.message}")
        }
    }

    // ------------------------------------------------------------- lifecycle --

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        applyImmersive()
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        gson = GsonBuilder().disableHtmlEscaping().create()

        buildCommandItems()
        loadSettings()
        loadProfiles()

        val initialHost = prefs.getString(KEY_IP, USB_HOST) ?: USB_HOST
        udpClient = UdpClient(initialHost, PORT)

        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        setContentView(root)

        canvasView = GamepadCanvasView(this)
        canvasView.udpClient = udpClient
        canvasView.profile = currentProfile()
        canvasView.hapticEnabled = hapticEnabled
        canvasView.onAimStateChanged = { aiming ->
            if (::gyroController.isInitialized) {
                gyroController.isAimingActive = aiming
            }
        }
        root.addView(canvasView, FrameLayout.LayoutParams(MATCH, MATCH))

        gyroController = GyroController(this, udpClient)
        applySettings()

        buildConnectOverlay()
        buildEditButton()
        buildEyeButton()
        buildBottomBar()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (editorHidden) {
                    toggleEditorHidden()
                    return
                }
                if (canvasView.isEditMode) {
                    setEditMode(false)
                    return
                }
                finish()
            }
        })

     // «Vibe-coded» дисклеймер (показывается поверх оверлея подключения)
        Disclaimer.showIfNeeded(this)
    }

    override fun onResume() {
        super.onResume()
        applyImmersive()
        refreshGyro()
    }

       override fun onPause() {
        if (::gyroController.isInitialized) {
            gyroController.stop()
        }
        if (::canvasView.isInitialized) {
            canvasView.releaseAllPointers()
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (::gyroController.isInitialized) {
            gyroController.release()
        }
        if (::udpClient.isInitialized) {
            udpClient.close()
        }
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    private fun applyImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    // ------------------------------------------------------------ настройки --

    private fun loadSettings() {
        gyroOn = prefs.getBoolean(KEY_GYRO_ON, false)
        gyroHz = prefs.getInt(KEY_GYRO_HZ, 0)
        gyroSmooth = prefs.getFloat(KEY_GYRO_SMOOTH, 0.35f).coerceIn(0.10f, 1.0f)
        gyroSens = prefs.getFloat(KEY_GYRO_SENS, 15f).coerceIn(1f, 30f)
        gyroInvX = prefs.getBoolean(KEY_GYRO_INV_X, false)
        gyroInvY = prefs.getBoolean(KEY_GYRO_INV_Y, false)
        gyroAds = prefs.getBoolean(KEY_GYRO_ADS, false)
        hapticEnabled = prefs.getBoolean(KEY_HAPTIC, true)
        overlayOn = prefs.getBoolean(KEY_OVERLAY_ON, false)
        overlayAlpha = prefs.getFloat(KEY_OVERLAY_ALPHA, 0.5f).coerceIn(0.10f, 0.90f)
        overlayMode = prefs.getString(KEY_OVERLAY_MODE, "PC") ?: "PC"
    }

    private fun saveSettings() {
        prefs.edit()
            .putBoolean(KEY_GYRO_ON, gyroOn)
            .putInt(KEY_GYRO_HZ, gyroHz)
            .putFloat(KEY_GYRO_SMOOTH, gyroSmooth)
            .putFloat(KEY_GYRO_SENS, gyroSens)
            .putBoolean(KEY_GYRO_INV_X, gyroInvX)
            .putBoolean(KEY_GYRO_INV_Y, gyroInvY)
            .putBoolean(KEY_GYRO_ADS, gyroAds)
            .putBoolean(KEY_HAPTIC, hapticEnabled)
            .putBoolean(KEY_OVERLAY_ON, overlayOn)
            .putFloat(KEY_OVERLAY_ALPHA, overlayAlpha)
            .putString(KEY_OVERLAY_MODE, overlayMode)
            .apply()
    }

    private fun applySettings() {
        if (!::gyroController.isInitialized) return

        gyroController.sensitivityX = gyroSens
        gyroController.sensitivityY = gyroSens
        gyroController.invertX = gyroInvX
        gyroController.invertY = gyroInvY
        gyroController.smoothingAlpha = gyroSmooth
        gyroController.adsOnly = gyroAds
        gyroController.setPollingRateHz(gyroHz)

        if (::canvasView.isInitialized) {
            canvasView.hapticEnabled = hapticEnabled
        }
    }

    private fun refreshGyro() {
        if (!::gyroController.isInitialized) return

        if (!connected) {
            gyroController.isEnabled = false
            return
        }

        gyroController.isEnabled = gyroOn
        if (gyroOn) {
            gyroController.start()
        } else {
            gyroController.stop()
        }
    }

    // ------------------------------------------------------------- профили --

    private fun loadProfiles() {
        profiles.clear()
        if (!configDir.exists()) configDir.mkdirs()

        val files = configDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
        if (files != null) {
            for (file in files.sortedBy { it.name }) {
                try {
                    val text = file.readText()
                    val p = gson.fromJson(text, LayoutProfile::class.java)
                    if (p != null) {
                        p.normalize()
                        profiles.add(p)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Ошибка чтения ${file.name}: ${e.message}")
                }
            }
        }

        if (profiles.isEmpty()) {
            val def = DefaultProfiles.createDefaultShooterProfile()
            profiles.add(def)
            saveProfile(def)
        }

        profileIndex = prefs.getInt(KEY_ACTIVE_PROFILE, 0)
            .coerceIn(0, profiles.size - 1)
    }

    private fun saveProfile(profile: LayoutProfile) {
        if (!configDir.exists()) configDir.mkdirs()
        val file = File(configDir, fileNameFor(profile.name))
        file.writeText(gson.toJson(profile))
    }

    private fun saveCurrentProfile() {
        if (profiles.isEmpty()) return
        saveProfile(currentProfile())
    }

    private fun currentProfile(): LayoutProfile {
        if (profiles.isEmpty()) {
            profiles.add(DefaultProfiles.createDefaultShooterProfile())
        }
        profileIndex = profileIndex.coerceIn(0, profiles.size - 1)
        return profiles[profileIndex]
    }

    private fun fileNameFor(name: String): String {
        val base = name.trim().lowercase(Locale.US)
            .replace(Regex("[^a-z0-9_\\-]+"), "_")
            .trim('_')
        val safe = if (base.isEmpty()) "profile" else base
        return "$safe.json"
    }

    private fun uniqueName(desired: String): String {
        val base = desired.trim().ifEmpty { "Profile" }
        var candidate = base
        var n = 2
        while (profiles.any { it.name.equals(candidate, ignoreCase = true) }) {
            candidate = "$base $n"
            n++
        }
        return candidate
    }

    private fun refreshProfileSpinner() {
        if (!::profileSpinner.isInitialized) return

        val names = ArrayList<String>()
        for (p in profiles) names.add(p.name)

        suppressSpinner = true
        profileSpinner.adapter = darkAdapter(names)
        profileSpinner.setSelection(profileIndex.coerceIn(0, profiles.size - 1), false)
        profileSpinner.post { suppressSpinner = false }
    }

    private fun setupProfileSpinnerListener() {
        profileSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                if (suppressSpinner) return
                if (position < 0 || position >= profiles.size) return
                if (position == profileIndex) return
                profileIndex = position
                prefs.edit().putInt(KEY_ACTIVE_PROFILE, profileIndex).apply()
                canvasView.profile = profiles[profileIndex]
                sendLayoutToPc()
                toast("Профиль: ${profiles[profileIndex].name}")
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // Не используется.
            }
        }
    }

    private fun createNewProfile() {
        val name = uniqueName("Profile")
        val p = DefaultProfiles.createDefaultShooterProfile()
        p.name = name
        profiles.add(p)
        profileIndex = profiles.size - 1
        saveProfile(p)
        prefs.edit().putInt(KEY_ACTIVE_PROFILE, profileIndex).apply()
        refreshProfileSpinner()
        canvasView.profile = p
        toast("Создан профиль: $name")
    }

    // ---------------------------------------------------- отправка на ПК --

    private fun sendLayoutToPc() {
        if (!connected) return
        udpClient.send("LAYOUT:" + gson.toJson(currentProfile()))
    }

    private fun sendOverlaySettings() {
        if (!connected) return
        udpClient.send("OVERLAY:" + if (overlayOn) "ON" else "OFF")
        udpClient.send("OVERLAY_ALPHA:" + String.format(Locale.US, "%.2f", overlayAlpha))
        udpClient.send("OVERLAY_MODE:" + overlayMode)
    }

    // ---------------------------------------------------------- UI-хелперы --

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun panelBackground(): GradientDrawable {
        val bg = GradientDrawable()
        bg.cornerRadius = dp(16f).toFloat()
        bg.setColor(Color.argb(228, 12, 14, 18))
        bg.setStroke(dp(1f), Color.argb(80, 255, 255, 255))
        return bg
    }

    private fun fieldBackground(): GradientDrawable {
        val bg = GradientDrawable()
        bg.cornerRadius = dp(8f).toFloat()
        bg.setColor(Color.argb(255, 24, 28, 34))
        bg.setStroke(dp(1f), Color.argb(120, 255, 255, 255))
        return bg
    }

    private fun styleButton(button: Button, primary: Boolean) {
        button.isAllCaps = false
        button.textSize = 15f
        button.setTextColor(Color.WHITE)
        button.minimumHeight = dp(40f)
        button.stateListAnimator = null

        val bg = GradientDrawable()
        bg.cornerRadius = dp(10f).toFloat()
        if (primary) {
            bg.setColor(COLOR_ACCENT)
        } else {
            bg.setColor(Color.argb(190, 32, 38, 46))
            bg.setStroke(dp(1f), Color.argb(110, 255, 255, 255))
        }
        button.background = bg
        button.setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
    }

    private fun smallButton(text: String): Button {
        val b = Button(this)
        b.text = text
        styleButton(b, false)
        b.textSize = 12f
        b.minimumHeight = dp(36f)
        b.setPadding(dp(6f), dp(4f), dp(6f), dp(4f))
        return b
    }

    private fun dialogLabel(text: String): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.setTextColor(COLOR_TEXT)
        tv.textSize = 14f
        tv.setPadding(0, dp(10f), 0, dp(4f))
        return tv
    }

    private fun editField(hintText: String): EditText {
        val edit = EditText(this)
        edit.setTextColor(COLOR_TEXT)
        edit.setHintTextColor(COLOR_HINT)
        edit.hint = hintText
        edit.background = fieldBackground()
        edit.setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        return edit
    }

    private fun darkAdapter(items: List<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            items
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent)
                if (v is TextView) {
                    v.setTextColor(COLOR_TEXT)
                    v.textSize = 15f
                }
                return v
            }

            override fun getDropDownView(
                position: Int,
                convertView: View?,
                parent: ViewGroup
            ): View {
                val v = super.getDropDownView(position, convertView, parent)
                if (v is TextView) {
                    v.setTextColor(Color.BLACK)
                    v.textSize = 15f
                }
                return v
            }
        }
    }

    private fun sliderBlock(
        title: String,
        min: Float,
        max: Float,
        initial: Float,
        onChanged: (Float) -> Unit
    ): LinearLayout {
        val clamped = initial.coerceIn(min, max)
        onChanged(clamped)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.VERTICAL
        row.setPadding(0, dp(6f), 0, 0)

        val label = TextView(this)
        label.setTextColor(COLOR_TEXT)
        label.textSize = 14f
        label.text = String.format(Locale.US, "%s: %.2f", title, clamped)
        row.addView(label)

        val steps = 100
        val seek = SeekBar(this)
        seek.max = steps
        seek.progress = (((clamped - min) / (max - min)) * steps)
            .roundToInt()
            .coerceIn(0, steps)

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = min + (max - min) * (progress.toFloat() / steps)
                label.text = String.format(Locale.US, "%s: %.2f", title, value)
                onChanged(value)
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

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // -------------------------------------------------- список команд --

    private fun buildCommandItems() {
        if (commandItems.isNotEmpty()) return

        commandItems.add("Мышь: ЛКМ" to "KEY:LMB")
        commandItems.add("Мышь: ПКМ" to "KEY:RMB")
        commandItems.add("Мышь: СКМ" to "KEY:MMB")
        commandItems.add("Мышь: Боковая 1" to "KEY:MB4")
        commandItems.add("Мышь: Боковая 2" to "KEY:MB5")
        commandItems.add("Мышь: Колесо вверх" to "WHEEL:1")
        commandItems.add("Мышь: Колесо вниз" to "WHEEL:-1")

        for (ch in 'A'..'Z') {
            commandItems.add("Клавиша: $ch" to "KEY:$ch")
        }

        for (d in '0'..'9') {
            commandItems.add("Клавиша: $d" to "KEY:$d")
        }

        for (i in 1..12) {
            commandItems.add("F-клавиша: F$i" to "KEY:F$i")
        }

        commandItems.add("Стрелка: Вверх" to "KEY:UP")
        commandItems.add("Стрелка: Вниз" to "KEY:DOWN")
        commandItems.add("Стрелка: Влево" to "KEY:LEFT")
        commandItems.add("Стрелка: Вправо" to "KEY:RIGHT")

        commandItems.add("Клавиша: SPACE" to "KEY:SPACE")
        commandItems.add("Клавиша: ENTER" to "KEY:ENTER")
        commandItems.add("Клавиша: TAB" to "KEY:TAB")
        commandItems.add("Клавиша: ESC" to "KEY:ESC")
        commandItems.add("Клавиша: BACKSPACE" to "KEY:BACKSPACE")
        commandItems.add("Клавиша: LSHIFT" to "KEY:LSHIFT")
        commandItems.add("Клавиша: LCTRL" to "KEY:LCTRL")
        commandItems.add("Клавиша: LALT" to "KEY:LALT")
        commandItems.add("Клавиша: INSERT" to "KEY:INSERT")
        commandItems.add("Клавиша: DELETE" to "KEY:DELETE")
        commandItems.add("Клавиша: HOME" to "KEY:HOME")
        commandItems.add("Клавиша: END" to "KEY:END")
        commandItems.add("Клавиша: PAGEUP" to "KEY:PAGEUP")
        commandItems.add("Клавиша: PAGEDOWN" to "KEY:PAGEDOWN")

        for (i in 0..9) {
            commandItems.add("Numpad: Num$i" to "KEY:NUM$i")
        }
        commandItems.add("Numpad: Add" to "KEY:NUM_ADD")
        commandItems.add("Numpad: Sub" to "KEY:NUM_SUB")
        commandItems.add("Numpad: Mul" to "KEY:NUM_MUL")
        commandItems.add("Numpad: Div" to "KEY:NUM_DIV")
        commandItems.add("Numpad: Enter" to "KEY:NUM_ENTER")
        commandItems.add("Numpad: Dot" to "KEY:NUM_DOT")

        commandItems.add("Xbox: A" to "XBTN:A")
        commandItems.add("Xbox: B" to "XBTN:B")
        commandItems.add("Xbox: X" to "XBTN:X")
        commandItems.add("Xbox: Y" to "XBTN:Y")
        commandItems.add("Xbox: LB" to "XBTN:LB")
        commandItems.add("Xbox: RB" to "XBTN:RB")
        commandItems.add("Xbox: LT" to "XBTN:LT")
        commandItems.add("Xbox: RT" to "XBTN:RT")
        commandItems.add("Xbox: LS" to "XBTN:LS")
        commandItems.add("Xbox: RS" to "XBTN:RS")
        commandItems.add("Xbox: START" to "XBTN:START")
        commandItems.add("Xbox: BACK" to "XBTN:BACK")

        commandItems.add("Стик: WASD" to "WASD")
        commandItems.add("Стик: Xbox LX" to "XBOX_LX")
        commandItems.add("Стик: Xbox RX" to "XBOX_RX")
    }

    // ----------------------------------------------- оверлей подключения --

    private fun buildConnectOverlay() {
        val ov = FrameLayout(this)
        ov.setBackgroundColor(Color.argb(200, 0, 0, 0))

        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.background = panelBackground()
        panel.setPadding(dp(18f), dp(14f), dp(18f), dp(14f))

        val title = TextView(this)
        title.text = "STRIXX GAMEPAD"
        title.setTextColor(COLOR_TEXT)
        title.textSize = 20f
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        title.gravity = Gravity.CENTER
        panel.addView(title)

        val subtitle = TextView(this)
        subtitle.text = "UDP 5555 / TCP 5555 (USB, adb reverse)"
        subtitle.setTextColor(COLOR_HINT)
        subtitle.textSize = 12f
        subtitle.gravity = Gravity.CENTER
        subtitle.setPadding(0, dp(2f), 0, dp(8f))
        panel.addView(subtitle)

        panel.addView(dialogLabel("IP-адрес ПК"))

        val ip = EditText(this)
        ip.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        ip.isSingleLine = true
        ip.setTextColor(COLOR_TEXT)
        ip.setHintTextColor(COLOR_HINT)
        ip.hint = "192.168.1.50"
        ip.background = fieldBackground()
        ip.setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
        ip.setText(prefs.getString(KEY_IP, USB_HOST) ?: USB_HOST)
        panel.addView(ip)
        ipField = ip

        val ipRow = LinearLayout(this)
        ipRow.orientation = LinearLayout.HORIZONTAL

        val usbBtn = smallButton("USB (127.0.0.1)")
        usbBtn.setOnClickListener {
            ipField.setText(USB_HOST)
            ipField.setSelection(ipField.text.length)
            toast("USB-адрес установлен: $USB_HOST")
        }

        val findBtn = smallButton("Поиск ПК")
        findBtn.setOnClickListener { startDiscovery() }

        val lpUsb = LinearLayout.LayoutParams(0, WRAP, 1f)
        lpUsb.setMargins(0, dp(8f), dp(4f), 0)
        ipRow.addView(usbBtn, lpUsb)

        val lpFind = LinearLayout.LayoutParams(0, WRAP, 1f)
        lpFind.setMargins(dp(4f), dp(8f), 0, 0)
        ipRow.addView(findBtn, lpFind)

        panel.addView(ipRow)

        panel.addView(dialogLabel("Профиль раскладки"))

        val spinner = Spinner(this)
        spinner.background = fieldBackground()
        panel.addView(spinner)
        profileSpinner = spinner

        val profRow = LinearLayout(this)
        profRow.orientation = LinearLayout.HORIZONTAL

        val newBtn = smallButton("Новый")
        val exportBtn = smallButton("Экспорт .json")
        val importBtn = smallButton("Импорт .json")

        newBtn.setOnClickListener { createNewProfile() }
        exportBtn.setOnClickListener { exportLauncher.launch("strixx_profile.json") }
        importBtn.setOnClickListener { importLauncher.launch(arrayOf("application/json")) }

        val lpNew = LinearLayout.LayoutParams(0, WRAP, 1f)
        lpNew.setMargins(0, dp(6f), dp(3f), 0)
        profRow.addView(newBtn, lpNew)

        val lpExp = LinearLayout.LayoutParams(0, WRAP, 1f)
        lpExp.setMargins(dp(3f), dp(6f), dp(3f), 0)
        profRow.addView(exportBtn, lpExp)

        val lpImp = LinearLayout.LayoutParams(0, WRAP, 1f)
        lpImp.setMargins(dp(3f), dp(6f), 0, 0)
        profRow.addView(importBtn, lpImp)

        panel.addView(profRow)

        val gyroSwitch = Switch(this)
        gyroSwitch.text = "Включить гироскоп"
        gyroSwitch.setTextColor(COLOR_TEXT)
        gyroSwitch.textSize = 14f
        gyroSwitch.isChecked = gyroOn
        gyroSwitch.setPadding(0, dp(10f), 0, dp(2f))
        gyroSwitch.setOnCheckedChangeListener { _, checked ->
            gyroOn = checked
            prefs.edit().putBoolean(KEY_GYRO_ON, checked).apply()
            refreshGyro()
        }
        panel.addView(gyroSwitch)
        gyroSwitchView = gyroSwitch

        val connect = Button(this)
        connect.text = "Connect"
        styleButton(connect, true)
        connect.textSize = 18f
        connect.minimumHeight = dp(56f)
        connect.setOnClickListener { doConnect() }
        panel.addView(
            connect,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12f) }
        )

        val status = TextView(this)
        status.setTextColor(COLOR_HINT)
        status.textSize = 12f
        status.gravity = Gravity.CENTER
        status.text = "Введите IP-адрес ПК и нажмите Connect"
        status.setPadding(0, dp(8f), 0, 0)
        panel.addView(status)

        val scroll = ScrollView(this)
        scroll.isFillViewport = true
        scroll.addView(panel)

        val lp = FrameLayout.LayoutParams(dp(480f), MATCH)
        lp.gravity = Gravity.CENTER
        lp.setMargins(0, dp(10f), 0, dp(10f))
        ov.addView(scroll, lp)

        root.addView(ov, FrameLayout.LayoutParams(MATCH, MATCH))
        overlay = ov

        refreshProfileSpinner()
        setupProfileSpinnerListener()
    }

    private fun startDiscovery() {
        toast("Поиск ПК в сети...")
        Thread {
            val found: String? = try {
                udpClient.discoverServer(2000L)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                if (found == null) {
                    toast("ПК не найден")
                } else {
                    ipField.setText(found)
                    ipField.setSelection(ipField.text.length)
                    toast("Найден ПК: $found")
                }
            }
        }.start()
    }

    private fun doConnect() {
        val host = ipField.text.toString().trim()
        if (host.isEmpty()) {
            toast("Введите IP-адрес ПК")
            return
        }

        prefs.edit().putString(KEY_IP, host).apply()
        udpClient.setTarget(host, PORT)
        connected = true

        saveSettings()
        applySettings()

        overlay.visibility = View.GONE
        editButton.visibility = View.VISIBLE
        eyeButton.visibility = View.VISIBLE

        sendLayoutToPc()
        sendOverlaySettings()
        refreshGyro()

        toast("Подключено: $host:$PORT")
    }

    // ------------------------------------------- плавающие Edit и 👁 --

      private fun buildEditButton() {
        val btn = Button(this)
        btn.text = "Edit"
        styleButton(btn, false)
        btn.textSize = 14f
        btn.visibility = View.GONE
        btn.setOnClickListener { toggleEditMode() }

        val lp = FrameLayout.LayoutParams(WRAP, WRAP)
        lp.gravity = Gravity.TOP or Gravity.END
        lp.setMargins(0, dp(12f), dp(12f), 0)
        root.addView(btn, lp)
        editButton = btn

        btn.doOnLayout { v ->
            val maxX = (root.width - v.width).coerceAtLeast(0)
            val maxY = (root.height - v.height).coerceAtLeast(0)
            val sx = prefs.getInt(KEY_EDIT_X, -1)
            val sy = prefs.getInt(KEY_EDIT_Y, -1)
            if (sx in 0..maxX && sy in 0..maxY) {
                v.x = sx.toFloat()
                v.y = sy.toFloat()
            }
        }

        btn.setOnTouchListener(object : View.OnTouchListener {
            private var downRawX = 0f
            private var downRawY = 0f
            private var startX = 0f
            private var startY = 0f
            private var moved = false

            override fun onTouch(v: View?, event: MotionEvent): Boolean {
                if (v == null) return false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = v.x
                        startY = v.y
                        moved = false
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!moved && hypot(dx, dy) > 10f) moved = true
                        if (moved) {
                            val maxX = (root.width - v.width).coerceAtLeast(0).toFloat()
                            val maxY = (root.height - v.height).coerceAtLeast(0).toFloat()
                            v.x = (startX + dx).coerceIn(0f, maxX)
                            v.y = (startY + dy).coerceIn(0f, maxY)
                        }
                        return true
                    }

                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            v.performClick()
                        } else {
                            prefs.edit()
                                .putInt(KEY_EDIT_X, v.x.toInt())
                                .putInt(KEY_EDIT_Y, v.y.toInt())
                                .apply()
                        }
                        return true
                    }

                    MotionEvent.ACTION_CANCEL -> return true
                    else -> return false
                }
            }
        })
    }

      
    private fun buildEyeButton() {
        val btn = Button(this)
        btn.text = "👁"
        btn.textSize = 16f
        btn.isAllCaps = false
        btn.setBackgroundColor(Color.TRANSPARENT)
        btn.setTextColor(Color.WHITE)
        btn.alpha = 0.55f
        btn.visibility = View.GONE
        btn.setOnClickListener { toggleEditorHidden() }

        val lp = FrameLayout.LayoutParams(dp(48f), dp(48f))
        lp.gravity = Gravity.TOP or Gravity.START
        lp.setMargins(dp(8f), dp(8f), 0, 0)
        root.addView(btn, lp)
        eyeButton = btn
    }

    private fun toggleEditorHidden() {
        editorHidden = !editorHidden
        if (editorHidden) {
            editButton.visibility = View.GONE
            bottomBar.visibility = View.GONE
            if (canvasView.isEditMode) {
                canvasView.isEditMode = false
                editButton.text = "Edit"
                sendLayoutToPc()
            }
        } else {
            editButton.visibility = View.VISIBLE
            if (canvasView.isEditMode) {
                bottomBar.visibility = View.VISIBLE
            } else {
                bottomBar.visibility = View.GONE
            }
        }
    }

    private fun toggleEditMode() {
        setEditMode(!canvasView.isEditMode)
    }

    private fun setEditMode(on: Boolean) {
        if (canvasView.isEditMode == on) return

        canvasView.isEditMode = on
        if (on) {
            editButton.text = "Done"
            bottomBar.visibility = View.VISIBLE
        } else {
            editButton.text = "Edit"
            bottomBar.visibility = View.GONE
            canvasView.selectedElement = null
            saveCurrentProfile()
            sendLayoutToPc()
        }
    }

    // -------------------------------------------- нижняя панель редактора --

    private fun buildBottomBar() {
        val contents = LinearLayout(this)
        contents.orientation = LinearLayout.HORIZONTAL
        contents.setBackgroundColor(Color.argb(220, 10, 12, 16))
        contents.setPadding(dp(6f), dp(6f), dp(6f), dp(6f))

        val addBtn = smallButton("Add")
        addBtn.setOnClickListener { showAddDialog() }

        val editBtn = smallButton("Edit")
        editBtn.setOnClickListener { showEditDialog() }

        val copyBtn = smallButton("Copy")
        copyBtn.setOnClickListener {
            val copyEl = canvasView.duplicateSelected()
            if (copyEl == null) {
                toast("Сначала выделите элемент")
            } else {
                saveCurrentProfile()
                toast("Создана копия")
            }
        }

        val gridBtn = smallButton("Grid: ON")
        gridBtn.setOnClickListener {
            canvasView.snapToGrid = !canvasView.snapToGrid
            updateGridButtonText()
        }
        gridToggleButton = gridBtn

        val delBtn = smallButton("Delete")
        delBtn.setOnClickListener {
            if (canvasView.deleteSelected()) {
                saveCurrentProfile()
                toast("Элемент удалён")
            } else {
                toast("Сначала выделите элемент")
            }
        }

        val settingsBtn = smallButton("Settings")
        settingsBtn.setOnClickListener { showSettingsDialog() }

        val margin = dp(3f)
        val lp = LinearLayout.LayoutParams(WRAP, WRAP)
        lp.setMargins(margin, 0, margin, 0)

        val all = listOf(addBtn, editBtn, copyBtn, gridBtn, delBtn, settingsBtn)
        for (b in all) {
            contents.addView(b, lp)
        }

        val scroll = HorizontalScrollView(this)
        scroll.setHorizontalScrollBarEnabled(false)
        scroll.addView(contents, ViewGroup.LayoutParams(WRAP, WRAP))

        val lpBar = FrameLayout.LayoutParams(MATCH, WRAP)
        lpBar.gravity = Gravity.BOTTOM
        root.addView(scroll, lpBar)

        bottomBar = scroll
        bottomBar.visibility = View.GONE
    }

    private fun updateGridButtonText() {
        if (!::gridToggleButton.isInitialized) return
        gridToggleButton.text = if (canvasView.snapToGrid) "Grid: ON" else "Grid: OFF"
    }

    // ------------------------------------------------------------- диалоги --

    private fun showAddDialog() {
        val types = arrayOf(
            "Кнопка",
            "Стик",
            "Тачпад",
            "Триггер",
            "Индикатор гироскопа"
        )

        AlertDialog.Builder(this)
            .setTitle("Добавить элемент")
            .setItems(types) { _, which ->
                val added: ControlElement = when (which) {
                    0 -> canvasView.addElement(
                        ControlType.BUTTON,
                        ButtonShape.CIRCLE,
                        "KEY:SPACE",
                        "BTN",
                        0.5f,
                        0.5f
                    )
                    1 -> canvasView.addElement(
                        ControlType.STICK,
                        ButtonShape.CIRCLE,
                        "WASD",
                        "STICK",
                        0.20f,
                        0.60f
                    )
                    2 -> canvasView.addElement(
                        ControlType.TOUCHPAD,
                        ButtonShape.SQUARE,
                        "TOUCHPAD",
                        "TOUCH",
                        0.40f,
                        0.40f
                    )
                    3 -> canvasView.addElement(
                        ControlType.TRIGGER,
                        ButtonShape.CIRCLE,
                        "KEY:LMB",
                        "TRG",
                        0.80f,
                        0.30f
                    )
                    else -> canvasView.addElement(
                        ControlType.GYRO_INDICATOR,
                        ButtonShape.CIRCLE,
                        "GYRO",
                        "GYRO",
                        0.08f,
                        0.10f
                    )
                }

                saveCurrentProfile()
                toast("Добавлен: ${added.displayLabel()}")
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showEditDialog() {
        val el = canvasView.selectedElement
        if (el == null) {
            toast("Сначала выделите элемент")
            return
        }

        val scroll = ScrollView(this)
        val content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(18f), dp(10f), dp(18f), dp(10f))
        scroll.addView(content)

        content.addView(dialogLabel("Форма"))

        val shapeSpinner = Spinner(this)
        shapeSpinner.background = fieldBackground()
        shapeSpinner.adapter = darkAdapter(listOf("Круг", "Квадрат"))
        shapeSpinner.setSelection(if (el.shape == ButtonShape.CIRCLE) 0 else 1)
        content.addView(shapeSpinner)

        var newWidth = el.widthPct
        content.addView(
            sliderBlock("Ширина", 0.02f, 0.80f, el.widthPct) { newWidth = it }
        )

        var newHeight = el.heightPct
        content.addView(
            sliderBlock("Высота", 0.02f, 0.80f, el.heightPct) { newHeight = it }
        )

        var newAlpha = el.alpha
        content.addView(
            sliderBlock("Прозрачность", 0.05f, 1.0f, el.alpha) { newAlpha = it }
        )

        content.addView(dialogLabel("Подпись"))
        val labelEdit = editField("Например: LMB")
        labelEdit.setText(el.label)
        content.addView(labelEdit)

        val toggleSwitch = Switch(this)
        toggleSwitch.text = "Режим переключателя (Toggle)"
        toggleSwitch.setTextColor(COLOR_TEXT)
        toggleSwitch.textSize = 14f
        toggleSwitch.isChecked = el.isToggle
        content.addView(toggleSwitch)

        content.addView(dialogLabel("Команда / макрос"))
        val commandEdit = editField("KEY:SPACE или KEY:SPACE;DELAY:30;KEY:LCTRL")
        commandEdit.setText(el.command)
        content.addView(commandEdit)

        content.addView(dialogLabel("Выбрать из списка"))
        val cmdSpinner = Spinner(this)
        cmdSpinner.background = fieldBackground()

        val labels = ArrayList<String>()
        val values = ArrayList<String>()
        labels.add("— выбрать из списка —")
        values.add("")
        for (item in commandItems) {
            labels.add(item.first)
            values.add(item.second)
        }
        cmdSpinner.adapter = darkAdapter(labels)
        cmdSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                if (position in values.indices) {
                    val v = values[position]
                    if (v.isNotEmpty()) commandEdit.setText(v)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // Не используется.
            }
        }
        content.addView(cmdSpinner)

        content.addView(dialogLabel("Свайп-команды (необязательно)"))

        val swipeUp = editField("Свайп вверх: KEY:...")
        swipeUp.setText(el.swipeUpCmd)
        content.addView(swipeUp)

        val swipeDown = editField("Свайп вниз: KEY:...")
        swipeDown.setText(el.swipeDownCmd)
        content.addView(swipeDown)

        val swipeLeft = editField("Свайп влево: KEY:...")
        swipeLeft.setText(el.swipeLeftCmd)
        content.addView(swipeLeft)

        val swipeRight = editField("Свайп вправо: KEY:...")
        swipeRight.setText(el.swipeRightCmd)
        content.addView(swipeRight)

        AlertDialog.Builder(this)
            .setTitle("Настройка элемента")
            .setView(scroll)
            .setPositiveButton("Сохранить") { _, _ ->
                el.shape = if (shapeSpinner.selectedItemPosition == 0) {
                    ButtonShape.CIRCLE
                } else {
                    ButtonShape.SQUARE
                }
                el.widthPct = newWidth
                el.heightPct = newHeight
                el.alpha = newAlpha
                el.label = labelEdit.text.toString().trim()
                el.isToggle = toggleSwitch.isChecked
                el.command = commandEdit.text.toString().trim()
                el.swipeUpCmd = swipeUp.text.toString().trim()
                el.swipeDownCmd = swipeDown.text.toString().trim()
                el.swipeLeftCmd = swipeLeft.text.toString().trim()
                el.swipeRightCmd = swipeRight.text.toString().trim()
                el.normalize()

                canvasView.invalidate()
                saveCurrentProfile()
                toast("Элемент обновлён")
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showSettingsDialog() {
        val scroll = ScrollView(this)
        val content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(18f), dp(10f), dp(18f), dp(10f))
        scroll.addView(content)

        content.addView(dialogLabel("Частота опроса гироскопа"))

        val hzLabels = arrayOf("60 Гц", "120 Гц", "200 Гц", "Макс / GAME")
        val hzValues = intArrayOf(60, 120, 200, 0)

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
        hzSpinner.setSelection(hzIndex)
        content.addView(hzSpinner)

        var newSmooth = gyroSmooth
        content.addView(
            sliderBlock(
                "Плавность EMA (0.1 — плавно, 1.0 — резко)",
                0.10f,
                1.0f,
                gyroSmooth
            ) { newSmooth = it }
        )

        var newSens = gyroSens
        content.addView(
            sliderBlock("Чувствительность X/Y", 1f, 30f, gyroSens) { newSens = it }
        )

        val invXCheck = CheckBox(this)
        invXCheck.text = "Инверсия X"
        invXCheck.setTextColor(COLOR_TEXT)
        invXCheck.isChecked = gyroInvX
        content.addView(invXCheck)

        val invYCheck = CheckBox(this)
        invYCheck.text = "Инверсия Y"
        invYCheck.setTextColor(COLOR_TEXT)
        invYCheck.isChecked = gyroInvY
        content.addView(invYCheck)

        val adsSwitch = Switch(this)
        adsSwitch.text = "Гироскоп только при прицеливании (ADS)"
        adsSwitch.setTextColor(COLOR_TEXT)
        adsSwitch.isChecked = gyroAds
        content.addView(adsSwitch)

        val hapticSwitch = Switch(this)
        hapticSwitch.text = "Виброотклик"
        hapticSwitch.setTextColor(COLOR_TEXT)
        hapticSwitch.isChecked = hapticEnabled
        content.addView(hapticSwitch)

        content.addView(dialogLabel("Оверлей на ПК"))

        val overlaySwitch = Switch(this)
        overlaySwitch.text = "Оверлей на ПК"
        overlaySwitch.setTextColor(COLOR_TEXT)
        overlaySwitch.isChecked = overlayOn
        content.addView(overlaySwitch)

        var newAlpha = overlayAlpha
        content.addView(
            sliderBlock("Прозрачность оверлея", 0.10f, 0.90f, overlayAlpha) {
                newAlpha = it
            }
        )

        val modeSpinner = Spinner(this)
        modeSpinner.background = fieldBackground()
        modeSpinner.adapter = darkAdapter(listOf("Под экран ПК", "Под экран телефона"))
        modeSpinner.setSelection(if (overlayMode == "PHONE") 1 else 0)
        content.addView(modeSpinner)

        AlertDialog.Builder(this)
            .setTitle("Настройки")
            .setView(scroll)
            .setPositiveButton("Сохранить") { _, _ ->
                gyroHz = hzValues[hzSpinner.selectedItemPosition.coerceIn(0, hzValues.size - 1)]
                gyroSmooth = newSmooth
                gyroSens = newSens
                gyroInvX = invXCheck.isChecked
                gyroInvY = invYCheck.isChecked
                gyroAds = adsSwitch.isChecked
                hapticEnabled = hapticSwitch.isChecked
                overlayOn = overlaySwitch.isChecked
                overlayAlpha = newAlpha
                overlayMode = if (modeSpinner.selectedItemPosition == 1) "PHONE" else "PC"

                applySettings()
                saveSettings()
                refreshGyro()
                sendOverlaySettings()
                toast("Настройки сохранены")
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
