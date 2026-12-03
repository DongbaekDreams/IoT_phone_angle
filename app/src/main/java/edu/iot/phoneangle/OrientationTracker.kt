// ---------------------------------------------------------------------------------------------
// OrientationTracker.kt  --  turns raw phone sensor data into pitch / roll / yaw angles.
//
// BEGINNER OVERVIEW
//   1. start() asks Android to send us sensor readings (gravity, rotation, etc.).
//   2. Each reading arrives in onSensorChanged(). We update raw pitch/roll/yaw.
//   3. publish() subtracts the calibration offset, wraps angles into -180..180 degrees,
//      packs them into a PhoneAngles object, and calls `onAngles` so the UI can display them.
//   4. calibrate() records the current pose as "zero"; resetCalibration() clears that.
//
// SAFE TO EDIT
//   * lowPass alpha (default 0.18f): smaller = smoother but laggier readings.
//   * The 45f values in updateYawFromMatrix: pitch range over which yaw blends upright -> flat.
//   * SENSOR_DELAY_GAME in start(): how fast sensor updates arrive.
//   * Comments.
// LEAVE ALONE (math, easy to break): the atan2 formulas, matrix indices like rotationMatrix[5],
//   and the sign conventions. If angles look flipped, ask someone who knows the math first.
//
// Math words: "degrees" = 0..360 circle units. atan2(y, x) = angle of a point (x, y).
// A "matrix" here is just a FloatArray of 9 numbers describing the phone's 3D rotation.
// ---------------------------------------------------------------------------------------------
package edu.iot.phoneangle

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Screen-relative orientation with ground (gravity) as down.
 *
 * Holding the phone upright, screen toward you → pitch ≈ 0°, roll ≈ 0°.
 * - **Pitch**: tip top toward you (−) / away from you (+) — about screen X
 * - **Roll**:  tip left (−) / right (+) — about the vertical in the screen plane
 * - **Yaw**:   twist of the phone around vertical (ground normal); calibrate to zero
 *
 * Pitch/roll are from gravity (stable when upright — no getOrientation gimbal lock).
 * Yaw is from the fused rotation matrix projected onto the ground plane.
 *
 * Kotlin notes on the class header below:
 *  - `context` is a plain constructor parameter (only usable during setup).
 *  - `private val onAngles: (PhoneAngles) -> Unit` is a stored FUNCTION: "something that takes a
 *    PhoneAngles and returns nothing". The creator passes in code to run with each new reading,
 *    e.g. `OrientationTracker(ctx) { angles -> show(angles) }`.
 *  - `: SensorEventListener` means this class promises to implement Android's listener methods
 *    (onSensorChanged / onAccuracyChanged), marked with `override` below.
 */
class OrientationTracker(
    context: Context,
    private val onAngles: (PhoneAngles) -> Unit,
) : SensorEventListener {

    // Android's sensor service. `as SensorManager` converts the generic result to the right type.
    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    // Sensors the phone might have. `Sensor?` = may be null if the phone lacks it.
    // `a ?: b` = use a, but if a is null use b. So: prefer the game rotation vector
    // (no magnetic-compass drift), else the regular rotation vector.
    private val rotationVector: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    // Dedicated gravity sensor (already has motion removed).
    private val gravitySensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)

    // Fallback: accelerometer (gravity + shaking mixed together; we smooth it with lowPass).
    private val accelerometer: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    // Compass sensor, only used when no rotation vector sensor exists.
    private val magnetometer: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

    // Latest readings. `FloatArray(3)` = 3 decimal numbers [x, y, z], all starting at 0.
    private val gravity = FloatArray(3)
    private val geomagnetic = FloatArray(3)
    // Flags remembering which kinds of data have arrived at least once.
    private var hasGravity = false
    private var hasGeomagnetic = false
    private var hasRotation = false

    // Scratch arrays reused for math (avoids creating new ones on every sensor update).
    private val rotationMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)
    private val orientation = FloatArray(3)

    // Calibration: the raw angle at the moment the user pressed calibrate. Subtracted from output.
    private var offsetPitch = 0f
    private var offsetRoll = 0f
    private var offsetYaw = 0f
    private var calibrated = false

    // Latest angles straight from the sensors, before calibration. `0f` = Float zero.
    private var rawPitch = 0f
    private var rawRoll = 0f
    private var rawYaw = 0f

    /** True if the phone has at least one sensor we can use. (Property with a getter: recalculated on read.) */
    val isAvailable: Boolean
        get() = gravitySensor != null || accelerometer != null || rotationVector != null

    /** True after calibrate() has been called (until resetCalibration()). */
    val isCalibrated: Boolean
        get() = calibrated

    /** Begin listening to sensors. Call when the screen appears; pair with stop(). */
    fun start() {
        // How often readings arrive; GAME = fast (about 50 per second).
        val delay = SensorManager.SENSOR_DELAY_GAME
        // `x?.let { ... }` = "if x is not null, run the block with `it` = x".
        rotationVector?.let { sensorManager.registerListener(this, it, delay) }
        // `when` = if / else-if chain. Prefer the gravity sensor; otherwise the accelerometer.
        when {
            gravitySensor != null ->
                sensorManager.registerListener(this, gravitySensor, delay)
            accelerometer != null ->
                sensorManager.registerListener(this, accelerometer, delay)
        }
        // With no rotation sensor, build orientation ourselves from accelerometer + compass.
        if (rotationVector == null && magnetometer != null && accelerometer != null) {
            sensorManager.registerListener(this, magnetometer, delay)
        }
    }

    /** Stop listening (saves battery). Always call when the screen goes away. */
    fun stop() {
        sensorManager.unregisterListener(this)
    }

    /** Make the CURRENT pose the zero point for all three angles, then notify listeners. */
    fun calibrate() {
        offsetPitch = rawPitch
        offsetRoll = rawRoll
        offsetYaw = rawYaw
        calibrated = true
        publish()
    }

    /** Remove calibration so angles are shown as measured. */
    fun resetCalibration() {
        offsetPitch = 0f
        offsetRoll = 0f
        offsetYaw = 0f
        calibrated = false
        publish()
    }

    // Required by SensorEventListener but we don't need it. `= Unit` means "do nothing"
    // (Unit is Kotlin's "no value", like void). `override` = fulfills the interface's method.
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** Android calls this every time a sensor has a new reading in `event.values`. */
    override fun onSensorChanged(event: SensorEvent) {
        // Branch on which sensor produced this reading.
        when (event.sensor.type) {
            // Two sensor types share one branch (comma). Gives a full 3D rotation.
            Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_ROTATION_VECTOR -> {
                // Converts the sensor's values into a 3x3 rotation matrix (stored in rotationMatrix).
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                hasRotation = true
                updateYawFromMatrix()
                // If no gravity data exists, derive pitch/roll from the matrix instead.
                if (!hasGravity) updatePitchRollFromMatrixUp()
                publish()
            }
            Sensor.TYPE_GRAVITY -> {
                // Copy the x, y, z values. Arrays are indexed from 0.
                gravity[0] = event.values[0]
                gravity[1] = event.values[1]
                gravity[2] = event.values[2]
                hasGravity = true
                updatePitchRollFromGravity()
                publish()
            }
            Sensor.TYPE_ACCELEROMETER -> {
                // Smooth the noisy accelerometer into the `gravity` array.
                lowPass(event.values, gravity)
                hasGravity = true
                updatePitchRollFromGravity()
                if (!hasRotation && hasGeomagnetic) tryBuildMatrixFromAccelMag()
                publish()
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                lowPass(event.values, geomagnetic)
                hasGeomagnetic = true
                if (!hasRotation && hasGravity) {
                    tryBuildMatrixFromAccelMag()
                    publish()
                }
            }
        }
    }

    // Fallback path: build the rotation matrix from accelerometer + compass.
    // getRotationMatrix returns true on success (false if the readings are unusable).
    private fun tryBuildMatrixFromAccelMag() {
        if (SensorManager.getRotationMatrix(rotationMatrix, null, gravity, geomagnetic)) {
            hasRotation = true
            updateYawFromMatrix()
        }
    }

    /**
     * Gravity in device frame (X right, Y up the screen, Z toward user).
     * Upright ≈ (0, +g, 0); flat face-up ≈ (0, 0, +g).
     */
    private fun updatePitchRollFromGravity() {
        // `.toDouble()` converts Float -> Double (more precise number type; the math functions use Double).
        val gx = gravity[0].toDouble()
        val gy = gravity[1].toDouble()
        val gz = gravity[2].toDouble()

        // Pitch about X: 0 upright, −90° flat face-up, +90° flat-ish face toward you
        // atan2 gives radians; Math.toDegrees converts; `.toFloat()` converts back to Float.
        rawPitch = Math.toDegrees(atan2(-gz, gy)).toFloat()

        // Roll about the screen's vertical plane: 0 upright/flat, + when right edge down
        rawRoll = Math.toDegrees(
            atan2(gx, sqrt(gy * gy + gz * gz))
        ).toFloat()
    }

    /** world-up expressed in device axes = third column of R (device→world). */
    private fun updatePitchRollFromMatrixUp() {
        // Matrix entries 2, 5, 8 = "up" direction in phone axes; multiplied by g (~9.8) to act like gravity.
        gravity[0] = rotationMatrix[2] * SensorManager.GRAVITY_EARTH
        gravity[1] = rotationMatrix[5] * SensorManager.GRAVITY_EARTH
        gravity[2] = rotationMatrix[8] * SensorManager.GRAVITY_EARTH
        hasGravity = true
        updatePitchRollFromGravity()
    }

    /**
     * Twist about vertical (ground normal), continuous across upright ↔ flat.
     *
     * Upright: Android azimuth (device Y projected on horizontal).
     * Flat: heading of the top edge (+Y) on the ground plane.
     * Between: blend those horizontal unit vectors — never hard-switch axes (that caused 0↔180 jumps).
     */
    private fun updateYawFromMatrix() {
        // Re-express the matrix for the screen's axes. Returns false on failure -> stop (`return` exits).
        if (!SensorManager.remapCoordinateSystem(
                rotationMatrix,
                SensorManager.AXIS_X,
                SensorManager.AXIS_Y,
                remappedMatrix,
            )
        ) {
            return
        }
        // Fills `orientation` with [azimuth, pitch, roll] in radians; index 0 = azimuth (compass-style heading).
        SensorManager.getOrientation(remappedMatrix, orientation)
        val az = orientation[0].toDouble()
        // (ux, uy) = unit-length direction of the upright heading (sin/cos turn an angle into x/y).
        var ux = sin(az).toFloat()
        var uy = cos(az).toFloat()

        // Top of phone (+Y) on the ground plane — best when nearly flat
        val topEast = rotationMatrix[1]
        val topNorth = rotationMatrix[4]
        // Length of that east/north vector (Pythagoras); tiny when the phone points straight up/down.
        val topLen = sqrt(topEast * topEast + topNorth * topNorth)

        // 0 when upright, 1 when flat (|pitch| grows toward 90°)
        // coerceIn(0f, 1f) clamps the value into the range 0..1.
        val flatness = ((kotlin.math.abs(rawPitch) - 45f) / 45f).coerceIn(0f, 1f)

        // Only blend if the flat-heading is reliable (topLen) and we're at all flat.
        if (topLen > 0.05f && flatness > 0.001f) {
            // Normalize the flat heading to length 1.
            val tx = topEast / topLen
            val ty = topNorth / topLen
            // Weighted mix: upright heading when flatness=0, flat heading when flatness=1.
            val bx = (1f - flatness) * ux + flatness * tx
            val by = (1f - flatness) * uy + flatness * ty
            val bLen = sqrt(bx * bx + by * by)
            if (bLen > 0.01f) {
                // Convert the blended direction back into an angle in degrees.
                rawYaw = Math.toDegrees(
                    atan2((bx / bLen).toDouble(), (by / bLen).toDouble())
                ).toFloat()
                return
            }
        }
        // Fallback: plain azimuth in degrees.
        rawYaw = Math.toDegrees(az).toFloat()
    }

    // Send the newest angles to whoever created this tracker (the `onAngles` function).
    // Named arguments (`pitchDeg = ...`) say which PhoneAngles field each value fills.
    private fun publish() {
        onAngles(
            PhoneAngles(
                pitchDeg = wrap180(rawPitch - offsetPitch),
                rollDeg = wrap180(rawRoll - offsetRoll),
                yawDeg = wrap180(rawYaw - offsetYaw),
                gravityX = gravity[0],
                gravityY = gravity[1],
                gravityZ = gravity[2],
                isCalibrated = calibrated,
            )
        )
    }

    // Wraps any angle into the range (-180, 180]. Example: 190 -> -170, -200 -> 160.
    // `%` is remainder; the extra "+ 360 % 360" trick makes negative numbers behave.
    private fun wrap180(deg: Float): Float {
        var d = ((deg + 180f) % 360f + 360f) % 360f - 180f
        if (d <= -180f) d += 360f
        return d
    }

    // Simple smoothing filter: nudge `output` a fraction (`alpha`) of the way toward each new `input`.
    // alpha is a default parameter (0.18f): small = smooth/slow, near 1 = fast/noisy. SAFE TO TUNE.
    // `output.indices` = 0 until output.size, i.e. each position in the array.
    private fun lowPass(input: FloatArray, output: FloatArray, alpha: Float = 0.18f) {
        for (i in output.indices) {
            output[i] = output[i] + alpha * (input[i] - output[i])
        }
    }
}
