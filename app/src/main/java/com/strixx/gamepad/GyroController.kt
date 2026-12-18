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
import kotlin.math.sign

/**
 * Гироскоп -> пакеты протокола.
 *
 * Два режима ([Mode]):
 *  - MOUSE   : интегрирует угловую скорость по времени и отправляет относительный сдвиг
 *              "MOUSE:<dx>:<dy>" (с накопителем дробных остатков, чтобы не терять мелкие
 *              движения и не «залипать» прицелу);
 *  - GAMEPAD : отправляет "XAXIS:RX:<float>" и "XAXIS:RY:<float>" (правый стик Xbox).
 *
 * Обработка сигнала:
 *  1) калибровка нуля (bias) по N сэмплам в покое — [startCalibration];
 *  2) экспоненциальное сглаживание EMA: smooth = alpha * raw + (1 - alpha) * smooth,
 *     коэффициент плавности [smoothingAlpha] (0.10 .. 1.00) задаётся ползунком в настройках;
 *  3) deadzone с ремасштабированием ([deadZone] в рад/с) — убирает дрожание, не съедая диапазон;
 *  4) чувствительность по осям ([sensitivityX], [sensitivityY]) и инверсия ([invertX], [invertY]);
 *  5) опциональная перестановка осей ([swapAxes]);
 *  6) частота опроса [setSamplingHz] (60/120/200 Гц или 0 = SENSOR_DELAY_GAME):
 *     период в микросекундах = 1_000_000 / hz.
 *
 * Потокобезопасность: [start], [stop], [setSamplingHz] вызываются с UI-потока;
 * [onSensorChanged] система вызывает в том же (основном) потоке, гонок нет.
 */
class GyroController(
    context: Context,
    private val sink: (String) -> Unit = {}
) : SensorEventListener {

    enum class Mode {
        MOUSE,
        GAMEPAD
    }

    companion object {
        private const val TAG: String = "GyroController"
        private const val MIN_DT: Float = 0.001f
        private const val MAX_DT: Float = 0.100f
        private const val DEFAULT_CALIBRATION_SAMPLES: Int = 60
        private const val MAX_ACCUMULATOR: Float = 4000f

        const val HZ_DEFAULT: Int = 0
        const val HZ_MIN: Int = 20
        const val HZ_MAX: Int = 1000

        fun periodMicrosFor(hz: Int): Int {
            if (hz <= 0) return SensorManager.SENSOR_DELAY_GAME
            val clamped = hz.coerceIn(HZ_MIN, HZ_MAX)
            return 1_000_000 / clamped
        }
    }

    private val appContext: Context = context.applicationContext

    private val sensorManager: SensorManager? =
        appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val gyroscope: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val calibrationLock = Any()

    val isAvailable: Boolean
        get() = sensorManager != null && gyroscope != null

    // ------------------------------------------------------------- настройки --

    var mode: Mode = Mode.MOUSE
        set(value) {
            if (field == value) return
            val wasGamepad = field == Mode.GAMEPAD
            field = value
            resetFilterState()
            if (wasGamepad) {
                sendNeutralGamepad()
            }
        }

    /** Множитель чувствительности по оси X гироскопа. */
    var sensitivityX: Float = 1.0f

    /** Множитель чувствительности по оси Y гироскопа. */
    var sensitivityY: Float = 1.0f

    var invertX: Boolean = false

    var invertY: Boolean = false

    /** Меняет оси местами (гироскоп Y -> горизонталь, гироскоп X -> вертикаль). */
    var swapAxes: Boolean = false

    /** Порог мёртвой зоны в рад/с (0..0.99). */
    var deadZone: Float = 0.020f
        set(value) {
            field = value.coerceIn(0f, 0.99f)
        }

    /**
     * Коэффициент EMA-фильтра (плавность):
     *   smooth = alpha * raw + (1 - alpha) * smooth
     * 1.0 — без сглаживания (максимальная отзывчивость),
     * 0.1 — сильное сглаживание (максимальная плавность).
     */
    var smoothingAlpha: Float = 0.35f
        set(value) {
            field = value.coerceIn(0.10f, 1.0f)
        }

    /** Псевдоним для обратной совместимости (то же, что [smoothingAlpha]). */
    var smoothing: Float
        get() = smoothingAlpha
        set(value) {
            smoothingAlpha = value
        }

    /** Пикселей на радиан для режима MOUSE. */
    var mousePixelsPerRadian: Float = 1100f
        set(value) {
            field = value.coerceIn(50f, 20000f)
        }

    /** Максимальный сдвиг мыши за один пакет, пикселей. */
    var maxMousePerPacket: Int = 90
        set(value) {
            field = value.coerceIn(1, 2000)
        }

    /** Множитель рад/с -> значение стика для режима GAMEPAD. */
    var gamepadScale: Float = 1.60f
        set(value) {
            field = value.coerceIn(0.1f, 10f)
        }

    /** Минимальное изменение значения стика, при котором отправляется XAXIS. */
    var gamepadEpsilon: Float = 0.015f
        set(value) {
            field = value.coerceIn(0.001f, 0.5f)
        }

    /** Запасной вариант частоты: SensorManager.SENSOR_DELAY_FASTEST / _GAME / _UI. */
    var sensorDelay: Int = SensorManager.SENSOR_DELAY_GAME

    /** Необязательный колбэк для отрисовки индикаторов в UI. */
    var onSample: ((Float, Float) -> Unit)? = null

    // --------------------------------------------------------- частота опроса --

    @Volatile
    private var samplingHz: Int = HZ_DEFAULT

    val samplingRateHz: Int
        get() = samplingHz

    /** Период регистрации сенсора в микросекундах: 1_000_000 / hz (0 => SENSOR_DELAY_GAME). */
    val samplingPeriodUs: Int
        get() = periodMicrosFor(samplingHz)

    /**
     * Устанавливает частоту опроса гироскопа в Гц.
     * 0 — использовать SENSOR_DELAY_GAME (максимально частая доставка).
     * Если слушатель уже запущен — регистрация пересоздаётся.
     */
    fun setSamplingHz(hz: Int) {
        val clamped = if (hz <= 0) HZ_DEFAULT else hz.coerceIn(HZ_MIN, HZ_MAX)
        if (clamped == samplingHz) return

        val wasRunning = running
        if (wasRunning) stop()
        samplingHz = clamped
        if (wasRunning) start()

        Log.d(TAG, "Частота опроса гироскопа: " + clamped + " Гц, период " +
            samplingPeriodUs + " мкс")
    }

    // --------------------------------------------------------------- state ---

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var calibrating: Boolean = false

    @Volatile
    private var biasX: Float = 0f

    @Volatile
    private var biasY: Float = 0f

    @Volatile
    private var lastOutputX: Float = 0f

    @Volatile
    private var lastOutputY: Float = 0f

    private var filteredX: Float = 0f
    private var filteredY: Float = 0f

    /** Накопители дробных остатков пикселя между кадрами (режим MOUSE). */
    private var remainderX: Float = 0f
    private var remainderY: Float = 0f

    private var lastTimestampNs: Long = 0L
    private var lastSentRX: Float = Float.NaN
    private var lastSentRY: Float = Float.NaN

    private var calibrationTarget: Int = DEFAULT_CALIBRATION_SAMPLES
    private var calibrationLeft: Int = 0
    private var calibrationSumX: Float = 0f
    private var calibrationSumY: Float = 0f

    val isRunning: Boolean
        get() = running

    val isCalibrating: Boolean
        get() = calibrating

    val outputX: Float
        get() = lastOutputX

    val outputY: Float
        get() = lastOutputY

    // ------------------------------------------------------------ управление --

    /** Регистрирует слушатель. Возвращает false, если гироскопа нет. */
    @Synchronized
    fun start(): Boolean {
        if (running) return true

        val manager = sensorManager
        val sensor = gyroscope
        if (manager == null || sensor == null) {
            Log.w(TAG, "Гироскоп недоступен на этом устройстве")
            return false
        }

        resetFilterState()
        val registered = manager.registerListener(this, sensor, samplingPeriodUs)
        running = registered

        if (!registered) {
            Log.w(TAG, "registerListener вернул false")
        } else {
            Log.d(TAG, "Гироскоп запущен, период " + samplingPeriodUs + " мкс")
        }
        return registered
    }

    /** Снимает регистрацию и обнуляет состояние стиков. */
    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        try {
            sensorManager?.unregisterListener(this)
        } catch (e: Exception) {
            Log.w(TAG, "unregisterListener: ${e.message}")
        }
        if (mode == Mode.GAMEPAD) {
            sendNeutralGamepad()
        }
        resetFilterState()
    }

    /**
     * Запускает оценку нуля. На время калибровки пакеты не отправляются:
     * устройство должно лежать неподвижно ~1–2 секунды.
     */
    fun startCalibration(samples: Int = DEFAULT_CALIBRATION_SAMPLES) {
        val count = if (samples < 10) 10 else samples
        synchronized(calibrationLock) {
            calibrationTarget = count
            calibrationLeft = count
            calibrationSumX = 0f
            calibrationSumY = 0f
            calibrating = true
        }
        Log.d(TAG, "Калибровка запущена: $count сэмплов")
    }

    fun cancelCalibration() {
        synchronized(calibrationLock) {
            calibrating = false
            calibrationLeft = 0
            calibrationSumX = 0f
            calibrationSumY = 0f
        }
    }

    fun resetBias() {
        biasX = 0f
        biasY = 0f
        Log.d(TAG, "Bias сброшен")
    }

    fun getBiasX(): Float = biasX

    fun getBiasY(): Float = biasY

    /** Принудительно отправляет нейтральное положение правого стика. */
    fun sendNeutralGamepad() {
        sink("XAXIS:RX:0.000")
        sink("XAXIS:RY:0.000")
        lastSentRX = 0f
        lastSentRY = 0f
        lastOutputX = 0f
        lastOutputY = 0f
    }

    fun release() {
        stop()
        cancelCalibration()
        onSample = null
    }

    // ------------------------------------------------------ SensorEventListener --

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null) return
        val sensor = event.sensor ?: return
        if (sensor.type != Sensor.TYPE_GYROSCOPE) return
        if (!running) return

        val values = event.values ?: return
        if (values.size < 2) return

        val rawX = values[0]
        val rawY = values[1]

        if (calibrating) {
            handleCalibrationSample(rawX, rawY)
            return
        }

        val nowNs = event.timestamp
        val dtSeconds: Float = if (lastTimestampNs == 0L) {
            MIN_DT
        } else {
            ((nowNs - lastTimestampNs) / 1_000_000_000.0).toFloat()
        }
        lastTimestampNs = nowNs
        val safeDt = dtSeconds.coerceIn(MIN_DT, MAX_DT)

        val gx = rawX - biasX
        val gy = rawY - biasY

        // Экспоненциальное сглаживание (EMA):
        // smooth = alpha * raw + (1 - alpha) * smooth
        val alpha = smoothingAlpha
        filteredX = alpha * gx + (1f - alpha) * filteredX
        filteredY = alpha * gy + (1f - alpha) * filteredY

        // Deadzone + ремасштабирование.
        var vx = applyDeadZone(filteredX, deadZone) * sensitivityX
        var vy = applyDeadZone(filteredY, deadZone) * sensitivityY

        if (invertX) vx = -vx
        if (invertY) vy = -vy

        if (swapAxes) {
            val tmp = vx
            vx = vy
            vy = tmp
        }

        lastOutputX = vx
        lastOutputY = vy
        onSample?.invoke(vx, vy)

        when (mode) {
            Mode.MOUSE -> emitMouse(vx, vy, safeDt)
            Mode.GAMEPAD -> emitGamepad(vx, vy)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Не используется: TYPE_GYROSCOPE не требует реакции на изменение точности.
    }

    // ------------------------------------------------------------- processing --

    private fun handleCalibrationSample(rawX: Float, rawY: Float) {
        val finished: Boolean
        val computedBiasX: Float
        val computedBiasY: Float

        synchronized(calibrationLock) {
            calibrationSumX += rawX
            calibrationSumY += rawY
            calibrationLeft -= 1

            if (calibrationLeft <= 0) {
                val divisor = calibrationTarget.coerceAtLeast(1).toFloat()
                computedBiasX = calibrationSumX / divisor
                computedBiasY = calibrationSumY / divisor
                biasX = computedBiasX
                biasY = computedBiasY
                calibrating = false
                finished = true
            } else {
                computedBiasX = biasX
                computedBiasY = biasY
                finished = false
            }
        }

        filteredX = 0f
        filteredY = 0f
        remainderX = 0f
        remainderY = 0f
        lastTimestampNs = 0L

        if (finished) {
            Log.d(
                TAG,
                String.format(
                    Locale.US,
                    "Калибровка завершена: biasX=%.5f biasY=%.5f",
                    computedBiasX,
                    computedBiasY
                )
            )
        }
    }

    private fun applyDeadZone(value: Float, threshold: Float): Float {
        val dz = threshold.coerceIn(0f, 0.99f)
        if (dz <= 0f) return value

        val magnitude = abs(value)
        if (magnitude <= dz) return 0f

        val rescaled = (magnitude - dz) / (1f - dz)
        return sign(value) * rescaled
    }

    /**
     * Режим MOUSE. Накопитель дробных остатков: remainderX/remainderY сохраняют дробную
     * часть пикселя между кадрами, пакет MOUSE:<intX>:<intY> отправляется только когда
     * накопилось целое число пикселей (abs >= 1). Это убирает «залипание» прицела при
     * медленных поворотах телефона и дрожание при высоких частотах опроса.
     */
    private fun emitMouse(vx: Float, vy: Float, dtSeconds: Float) {
        val limit = maxMousePerPacket.coerceAtLeast(1)

        remainderX += vx * mousePixelsPerRadian * dtSeconds
        remainderY += vy * mousePixelsPerRadian * dtSeconds

        remainderX = remainderX.coerceIn(-MAX_ACCUMULATOR, MAX_ACCUMULATOR)
        remainderY = remainderY.coerceIn(-MAX_ACCUMULATOR, MAX_ACCUMULATOR)

        var dx = remainderX.toInt()
        var dy = remainderY.toInt()

        if (dx > limit) dx = limit
        if (dx < -limit) dx = -limit
        if (dy > limit) dy = limit
        if (dy < -limit) dy = -limit

        remainderX -= dx
        remainderY -= dy

        if (dx != 0 || dy != 0) {
            sink("MOUSE:$dx:$dy")
        }
    }

    private fun emitGamepad(vx: Float, vy: Float) {
        val epsilon = gamepadEpsilon.coerceAtLeast(0.001f)

        val rx = roundToMilli((vx * gamepadScale).coerceIn(-1f, 1f))
        if (shouldEmit(rx, lastSentRX, epsilon)) {
            lastSentRX = rx
            sink("XAXIS:RX:" + formatAxis(rx))
        }

        val ry = roundToMilli((vy * gamepadScale).coerceIn(-1f, 1f))
        if (shouldEmit(ry, lastSentRY, epsilon)) {
            lastSentRY = ry
            sink("XAXIS:RY:" + formatAxis(ry))
        }
    }

    private fun shouldEmit(value: Float, last: Float, epsilon: Float): Boolean {
        if (last.isNaN()) return true
        if (value == 0f && last != 0f) return true
        if (last == 0f && value != 0f) return true
        return abs(value - last) >= epsilon
    }

    private fun roundToMilli(value: Float): Float {
        return (value * 1000f).roundToInt() / 1000f
    }

    private fun formatAxis(value: Float): String {
        return String.format(Locale.US, "%.3f", value)
    }

    private fun resetFilterState() {
        filteredX = 0f
        filteredY = 0f
        remainderX = 0f
        remainderY = 0f
        lastTimestampNs = 0L
        lastSentRX = Float.NaN
        lastSentRY = Float.NaN
        lastOutputX = 0f
        lastOutputY = 0f
    }
}
