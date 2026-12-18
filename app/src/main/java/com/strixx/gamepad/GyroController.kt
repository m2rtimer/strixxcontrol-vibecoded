package com.strixx.gamepad

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Гироскоп -> пакеты протокола.

 * Обработка сигнала:
 *  1) deadzone ([deadzone], рад/с) — мелкий шум обнуляется;
 *  2) экспоненциальное сглаживание EMA:
 *     smooth = smoothingAlpha * raw + (1 - smoothingAlpha) * smooth;
 *  3) инверсия осей ([invertX], [invertY]);
 *  4) в режиме мыши накапливаются дробные пиксели ([remX], [remY]) и отправляется
 *     MOUSE:<dx>:<dy> только когда накопился целый пиксель;
 *  5) в режиме стика Xbox отправляются XAXIS:RX:<v> и XAXIS:RY:<v>;
 *  6) если [adsOnly] == true, движения отправляются только при [isAimingActive].

 * Частота опроса задаётся [setPollingRateHz]: 60/120/200 Гц или 0 (SENSOR_DELAY_GAME).
 */
class GyroController(
    context: Context,
    private val udpClient: UdpClient
) : SensorEventListener {

    companion object {
        private const val TAG = "GyroController"

        /** Множитель перевода «рад/с * сек» в пиксели при sensitivity = 1. */
        private const val PIXEL_GAIN = 100f

        private const val MIN_DT = 0.001f
        private const val MAX_DT = 0.1f

        /** Ограничение накопления пикселей между кадрами. */
        private const val MAX_PIXELS_ACCUM = 400f

        /** Делитель чувствительности для режима стика Xbox. */
        private const val XBOX_STICK_DIVISOR = 20f

        /** Минимальное изменение значения стика, при котором отправляется пакет. */
        private const val AXIS_EPSILON = 0.01f
    }

    private val appContext: Context = context.applicationContext

    private val sensorManager: SensorManager? =
        appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val gyroscope: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    /** Доступен ли гироскоп на устройстве. */
    val isAvailable: Boolean
        get() = sensorManager != null && gyroscope != null

    // ------------------------------------------------------------ настройки --

    /** Включён ли гироскоп. При изменении сам запускает/останавливает слушатель. */
    var isEnabled: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) start() else stop()
        }

    var sensitivityX: Float = 15f

    var sensitivityY: Float = 15f

    var invertX: Boolean = false

    var invertY: Boolean = false

    /** Коэффициент EMA-фильтра (0.1 — максимальное сглаживание, 1.0 — выключен). */
    var smoothingAlpha: Float = 0.35f
        set(value) {
            field = value.coerceIn(0.1f, 1.0f)
        }

    /** Мёртвая зона в рад/с (0..0.5). */
    var deadzone: Float = 0.02f
        set(value) {
            field = value.coerceIn(0f, 0.5f)
        }

    /** Если true — гироскоп отправляет данные только при активном прицеливании. */
    var adsOnly: Boolean = false

    /** Зажата ли на экране кнопка прицеливания (RMB / LT). */
    var isAimingActive: Boolean = false

    /** Если true — вместо MOUSE отправляются XAXIS:RX / XAXIS:RY (правый стик Xbox). */
    var useXboxStick: Boolean = false

    // ------------------------------------------------------------- состояние --

    private var listening: Boolean = false

    private var pollingHz: Int = 0

    private var periodUs: Int = SensorManager.SENSOR_DELAY_GAME

    private var smoothX: Float = 0f
    private var smoothY: Float = 0f

    /** Накопители дробных пикселей между кадрами. */
    private var remX: Float = 0f
    private var remY: Float = 0f

    private var lastTimestampNs: Long = 0L

    private var lastAxisX: Float = 0f
    private var lastAxisY: Float = 0f

    // ----------------------------------------------------------- управление --

    /** Запускает слушатель гироскопа (вызывается автоматически при isEnabled = true). */
    fun start() {
        if (listening) return

        val manager = sensorManager
        val sensor = gyroscope
        if (manager == null || sensor == null) {
            Log.w(TAG, "Гироскоп недоступен на этом устройстве")
            return
        }

        listening = try {
            manager.registerListener(this, sensor, periodUs)
        } catch (e: Exception) {
            Log.w(TAG, "registerListener: ${e.message}")
            false
        }

        if (!listening) {
            Log.w(TAG, "Не удалось зарегистрировать слушатель гироскопа")
        }
    }

    /** Останавливает слушатель и сбрасывает фильтр/накопители. */
    fun stop() {
        if (listening) {
            listening = false
            try {
                sensorManager?.unregisterListener(this)
            } catch (e: Exception) {
                Log.w(TAG, "unregisterListener: ${e.message}")
            }
        }

        resetMotion()

        if (useXboxStick) {
            sendXboxStick(0f, 0f)
        }
    }

    /** Полный сброс ресурсов (вызывать в onDestroy). */
    fun release() {
        isEnabled = false
        stop()
    }

    /**
     * Устанавливает частоту опроса гироскопа (Гц).
     * 0 — использовать SensorManager.SENSOR_DELAY_GAME.
     * Если слушатель активен — перерегистрируется с новым периодом.
     */
    fun setPollingRateHz(hz: Int) {
        val normalized = if (hz <= 0) 0 else hz.coerceIn(10, 500)
        pollingHz = normalized

        val newPeriod = if (normalized > 0) {
            1_000_000 / normalized
        } else {
            SensorManager.SENSOR_DELAY_GAME
        }

        if (newPeriod == periodUs) return
        periodUs = newPeriod

        if (listening) {
            try {
                sensorManager?.unregisterListener(this)
            } catch (e: Exception) {
                Log.w(TAG, "unregisterListener при смене частоты: ${e.message}")
            }
            listening = false

            val manager = sensorManager
            val sensor = gyroscope
            if (manager != null && sensor != null && isEnabled) {
                listening = try {
                    manager.registerListener(this, sensor, periodUs)
                } catch (e: Exception) {
                    Log.w(TAG, "registerListener при смене частоты: ${e.message}")
                    false
                }
            }
        }

        Log.d(TAG, "Частота опроса: $pollingHz Гц, период $periodUs мкс")
    }

    /** Текущая выбранная частота опроса в Гц (0 = SENSOR_DELAY_GAME). */
    fun getPollingRateHz(): Int = pollingHz

    /** Текущий период опроса в микросекундах. */
    fun getPeriodUs(): Int = periodUs

    // ------------------------------------------------------ SensorEventListener --

    override fun onSensorChanged(event: SensorEvent?) {
        if (!isEnabled) return
        if (event == null) return

        val sensor = event.sensor ?: return
        if (sensor.type != Sensor.TYPE_GYROSCOPE) return

        val values = event.values ?: return
        if (values.size < 2) return

        if (adsOnly && !isAimingActive) {
            if (useXboxStick && (lastAxisX != 0f || lastAxisY != 0f)) {
                sendXboxStick(0f, 0f)
            }
            resetMotion()
            return
        }

        val nowNs = event.timestamp
        var dt = if (lastTimestampNs == 0L) {
            1f / 60f
        } else {
            (nowNs - lastTimestampNs) / 1_000_000_000f
        }
        lastTimestampNs = nowNs
        if (dt <= 0f) dt = 1f / 60f
        dt = dt.coerceIn(MIN_DT, MAX_DT)

        var rawX = values[0]
        var rawY = values[1]

        // Deadzone: мелкий шум обнуляется.
        if (abs(rawX) < deadzone) rawX = 0f
        if (abs(rawY) < deadzone) rawY = 0f

        // EMA: smooth = alpha * raw + (1 - alpha) * smooth.
        val alpha = smoothingAlpha
        smoothX = alpha * rawX + (1f - alpha) * smoothX
        smoothY = alpha * rawY + (1f - alpha) * smoothY

        var vx = smoothX
        var vy = smoothY

        if (invertX) vx = -vx
        if (invertY) vy = -vy

        if (useXboxStick) {
            val axisX = (vx * sensitivityX / XBOX_STICK_DIVISOR).coerceIn(-1f, 1f)
            val axisY = (vy * sensitivityY / XBOX_STICK_DIVISOR).coerceIn(-1f, 1f)
            sendXboxStick(axisX, axisY)
            return
        }

        val pxPerRadX = sensitivityX * PIXEL_GAIN
        val pxPerRadY = sensitivityY * PIXEL_GAIN

        remX += vx * pxPerRadX * dt
        remY += vy * pxPerRadY * dt

        remX = remX.coerceIn(-MAX_PIXELS_ACCUM, MAX_PIXELS_ACCUM)
        remY = remY.coerceIn(-MAX_PIXELS_ACCUM, MAX_PIXELS_ACCUM)

        val dx = remX.toInt()
        val dy = remY.toInt()
        remX -= dx
        remY -= dy

        if (dx != 0 || dy != 0) {
            udpClient.send("MOUSE:$dx:$dy")
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Не используется: для TYPE_GYROSCOPE изменение точности не требует реакции.
    }

    // ------------------------------------------------------------ внутреннее --

    private fun sendXboxStick(axisX: Float, axisY: Float) {
        val rx = roundTo3(axisX)
        val ry = roundTo3(axisY)

        val prevX = lastAxisX
        val prevY = lastAxisY

        if (rx != prevX && (abs(rx - prevX) >= AXIS_EPSILON || rx == 0f)) {
            lastAxisX = rx
            udpClient.send("XAXIS:RX:" + format3(rx))
        }

        if (ry != prevY && (abs(ry - prevY) >= AXIS_EPSILON || ry == 0f)) {
            lastAxisY = ry
            udpClient.send("XAXIS:RY:" + format3(ry))
        }
    }

    private fun resetMotion() {
        smoothX = 0f
        smoothY = 0f
        remX = 0f
        remY = 0f
        lastTimestampNs = 0L
    }

    private fun roundTo3(value: Float): Float {
        return (value * 1000f).roundToInt() / 1000f
    }

    private fun format3(value: Float): String {
        return String.format(Locale.US, "%.3f", value)
    }
}
