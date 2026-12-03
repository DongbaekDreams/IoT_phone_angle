package edu.iot.phoneangle

import kotlin.math.abs

// ---------------------------------------------------------------------------------------
// FILE PURPOSE
//   Takes raw pitch/roll/yaw angles (degrees) from the phone sensors and makes them
//   pleasant to DISPLAY: optionally snaps tiny values to 0 ("dead zone") and optionally
//   smooths jitter (low-pass filter). It only affects what the user sees, not recorded data.
//
// SYNTAX: `class AngleDisplay(private val smoothFactor: Float = 0.22f)`
//   The text in parentheses is the CONSTRUCTOR. `private val` makes it a hidden read-only
//   field. `= 0.22f` is a default value, so `AngleDisplay()` works without arguments.
//   Larger smoothFactor (closer to 1) = follows sensor faster but jitters more.
//
// SAFE EDIT POINTS
//   - Smoothness: change 0.22f (try 0.1f = very smooth/laggy, 0.5f = responsive/noisy).
//   - Dead-zone size lives in AppSettings.DEAD_ZONE_DEG, not here.
//   - Avoid changing the math in lerp/lerpAngle unless you know what you're doing.
// ---------------------------------------------------------------------------------------
class AngleDisplay(private val smoothFactor: Float = 0.22f) {
    // Currently displayed (already smoothed) values. `private var` = changeable, internal only.
    // Kotlin `Float` literals end in `f` (0f = 0.0 as a Float).
    private var dispPitch = 0f
    private var dispRoll = 0f
    private var dispYaw = 0f
    // False until the first sample arrives, so we can jump straight to it instead of
    // slowly sliding up from 0.
    private var initialized = false

    /** Forget history; the next sample will be shown immediately without smoothing. */
    fun reset() {
        initialized = false
    }

    /**
     * Main entry point. Feed in raw angles, get back the angles to display.
     * `smooth` and `deadZone` are on/off switches (from user settings).
     * Returns a Triple = a bundle of exactly three values (pitch, roll, yaw).
     */
    fun process(
        pitch: Float,
        roll: Float,
        yaw: Float,
        smooth: Boolean,
        deadZone: Boolean,
    ): Triple<Float, Float, Float> {
        // Local working copies. Function parameters are read-only in Kotlin, hence new vars.
        var p = pitch
        var r = roll
        var y = yaw
        // Dead zone: tiny angles (e.g. 0.3 degrees of hand shake) become exactly 0.
        if (deadZone) {
            p = applyDeadZone(p)
            r = applyDeadZone(r)
            y = applyDeadZone(y)
        }
        // First sample ever (or after reset): show as-is and remember it.
        if (!initialized) {
            dispPitch = p
            dispRoll = r
            dispYaw = y
            initialized = true
            return Triple(p, r, y)
        }
        // Smoothing: move a fraction of the way from the old shown value toward the new one.
        if (smooth) {
            dispPitch = lerp(dispPitch, p)
            dispRoll = lerp(dispRoll, r)
            // Yaw wraps around at +/-180, so it needs a special "shortest way round" version.
            dispYaw = lerpAngle(dispYaw, y)
            return Triple(dispPitch, dispRoll, dispYaw)
        }
        // No smoothing: pass through, but still store so toggling smoothing on is seamless.
        dispPitch = p
        dispRoll = r
        dispYaw = y
        return Triple(p, r, y)
    }

    // "lerp" = linear interpolation. Result = current + fraction * (distance to target).
    // `= expression` after a function signature is a one-line function body.
    private fun lerp(current: Float, target: Float): Float =
        current + (target - current) * smoothFactor

    // Same idea for compass-like angles. Example: going from 179 to -179 is only a 2 degree
    // step, not 358. We normalise the difference into the range -180..180 first.
    private fun lerpAngle(current: Float, target: Float): Float {
        var delta = target - current
        while (delta > 180f) delta -= 360f
        while (delta < -180f) delta += 360f
        return current + delta * smoothFactor
    }

    // abs() = absolute value (drops the minus sign). Values within +/-DEAD_ZONE_DEG become 0.
    private fun applyDeadZone(v: Float): Float =
        if (abs(v) < AppSettings.DEAD_ZONE_DEG) 0f else v
}
