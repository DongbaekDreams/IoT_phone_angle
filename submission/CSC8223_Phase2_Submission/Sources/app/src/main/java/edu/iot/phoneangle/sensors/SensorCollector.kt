package edu.iot.phoneangle.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import edu.iot.phoneangle.data.FloatArray3
import edu.iot.phoneangle.data.FloatArray4
import edu.iot.phoneangle.data.SensorSample

/*
 * SensorCollector.kt  (BEGINNER GUIDE)
 * ------------------------------------------------------------------
 * Wraps Android's sensor API. Android calls us whenever the accelerometer,
 * gyroscope, gravity sensor or rotation sensor has a new reading. We remember the
 * newest value from each, and every time the "clock" sensor ticks we bundle
 * everything into one SensorSample and hand it to whoever created us.
 *
 * Usage pattern: create it, call start() when the screen is visible, stop() when
 * it is hidden (Android lifecycle: sensors drain battery, so always stop them).
 *
 * Kotlin notes:
 *  - `?.` = "safe call": do it only if the thing is not null.
 *  - `?.let { ... }` = run the block only if not null; `it` is the non-null value.
 *  - `?:` (elvis) = use right side if left is null.
 *  - `x as T` = treat x as type T (cast).
 *  - `override` = implementing a function required by an Android interface.
 *  - `(SensorSample) -> Unit` = a function taking a SensorSample and returning nothing
 *    ("Unit" = nothing). It is a callback.
 *  - `Unit` as a function body = "do nothing".
 */

/**
 * Subscribes to motion/orientation sensors and emits timestamped samples.
 * Shared by pose collection and (later) typed-word trials.
 *
 * @param context any Android Context, used to find the system sensor service.
 * @param onSample callback invoked with each new [SensorSample]. `private val` in the
 *                 constructor makes it a stored field usable inside the class.
 */
class SensorCollector(
    context: Context,
    private val onSample: (SensorSample) -> Unit,
) : SensorEventListener { // ": SensorEventListener" = "this class can receive sensor events"

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    // getDefaultSensor returns null if the phone lacks that sensor (so these are nullable).
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
    // Prefer the "game" rotation vector (no magnetometer, less jumpy); if missing (`?:`),
    // fall back to the regular rotation vector.
    private val rotationVector =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    // Most recent reading from each sensor. null = nothing received yet.
    // Sensors fire at different moments, so we cache the last value of each.
    private var latestAccel: FloatArray3? = null
    private var latestGyro: FloatArray3? = null
    private var latestGravity: FloatArray3? = null
    private var latestRotation: FloatArray4? = null
    private var running = false

    /** Which sensors this phone actually has (true = present). Useful for UI warnings. */
    val availableSensors: AvailableSensors
        get() = AvailableSensors(
            accelerometer = accelerometer != null,
            gyroscope = gyroscope != null,
            gravity = gravitySensor != null,
            rotationVector = rotationVector != null,
        )

    /**
     * Begin listening. Safe to call twice (second call is ignored).
     * @param samplingPeriodUs requested time between readings in microseconds
     *   (or an Android SENSOR_DELAY_* preset). Smaller = faster. Android treats it as a hint.
     * @param handler deliver callbacks on this thread (null = main thread). Typed-word
     * screens pass a background [android.os.HandlerThread] so 200 Hz sampling never
     * competes with the keyboard for the UI thread.
     */
    fun start(samplingPeriodUs: Int = SensorManager.SENSOR_DELAY_GAME, handler: Handler? = null) {
        if (running) return
        running = true
        // Register only the sensors that exist (`?.let` skips nulls).
        accelerometer?.let { sensorManager.registerListener(this, it, samplingPeriodUs, handler) }
        gyroscope?.let { sensorManager.registerListener(this, it, samplingPeriodUs, handler) }
        gravitySensor?.let { sensorManager.registerListener(this, it, samplingPeriodUs, handler) }
        rotationVector?.let { sensorManager.registerListener(this, it, samplingPeriodUs, handler) }
    }

    /** Stop listening (call from onPause/onStop to save battery). Safe to call twice. */
    fun stop() {
        if (!running) return
        running = false
        sensorManager.unregisterListener(this)
    }

    // Required by the interface; we don't care about accuracy changes, so do nothing.
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** Android calls this for EVERY reading from EVERY registered sensor. */
    override fun onSensorChanged(event: SensorEvent) {
        // `when` = switch statement: remember the new value in the matching cache.
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> latestAccel = FloatArray3.from(event.values)
            Sensor.TYPE_GYROSCOPE -> latestGyro = FloatArray3.from(event.values)
            Sensor.TYPE_GRAVITY -> latestGravity = FloatArray3.from(event.values)
            // Two sensor types share one branch (comma = "either").
            Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_ROTATION_VECTOR -> latestRotation = FloatArray4.from(event.values)
        }
        // Publish on one clock only — firing on every sensor was ~4× sample spam and UI jank.
        // The accelerometer is the clock if it exists; otherwise the gyroscope is.
        val clock = if (accelerometer != null) {
            event.sensor.type == Sensor.TYPE_ACCELEROMETER
        } else {
            event.sensor.type == Sensor.TYPE_GYROSCOPE
        }
        if (!clock) return // this event only updated a cache; don't emit a sample
        onSample(
            SensorSample(
                timestampNs = event.timestamp, // sensor clock in nanoseconds
                accel = latestAccel,
                gyro = latestGyro,
                gravity = latestGravity,
                rotationVector = latestRotation,
            )
        )
    }

    companion object {
        /** 200 Hz — keystroke taps last 20–60 ms, so 50 Hz (SENSOR_DELAY_GAME) aliases them. */
        // 1,000,000 µs per second / 5,000 µs = 200 readings per second. Edit to change rate.
        const val TAP_SAMPLING_US = 5_000
    }

    /** Simple yes/no report of which sensors exist on this device. */
    data class AvailableSensors(
        val accelerometer: Boolean,
        val gyroscope: Boolean,
        val gravity: Boolean,
        val rotationVector: Boolean,
    )
}
