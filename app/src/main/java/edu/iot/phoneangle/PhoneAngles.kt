// ---------------------------------------------------------------------------------------------
// PhoneAngles.kt  --  a plain "bag of numbers" describing how the phone is tilted right now.
//
// BEGINNER OVERVIEW
//   OrientationTracker.kt calculates these values from the phone's sensors and hands one
//   PhoneAngles object to the rest of the app (UI, recording, etc.) every time they change.
//   There is no logic here, just the list of fields.
//
// SAFE TO EDIT: the comments. Adding a field requires also filling it in where PhoneAngles(...)
// is created (OrientationTracker.publish) and anywhere else it is constructed, or the build fails
// (unless the new field has a default value like `isCalibrated` does).
// ---------------------------------------------------------------------------------------------
package edu.iot.phoneangle

/**
 * Device orientation in a screen-relative frame with gravity defining "down".
 *
 * Android device axes (phone upright in portrait):
 * - +X: right edge of the screen
 * - +Y: top edge of the screen
 * - +Z: out of the screen toward the user
 *
 * Angles (degrees):
 * - [pitch]: rotation about screen X — tip top of phone toward / away from you
 * - [roll]:  rotation about screen Y — tip left / right edge toward ground
 * - [yaw]:   rotation about screen Z — twist while keeping the screen facing you
 *
 * Kotlin note: a `data class` is a class made mainly to hold data. Kotlin automatically gives it
 * equality checks, a readable printout and a `copy(...)` function. The fields are listed in the
 * parentheses; `val` means each is read-only after creation (to "change" one, make a new object
 * with `angles.copy(pitchDeg = 5f)`). Float = decimal number; the `f` suffix marks Float literals.
 */
data class PhoneAngles(
    // The three angles, in degrees, AFTER subtracting the calibration offset ("zero" point).
    val pitchDeg: Float,
    val rollDeg: Float,
    val yawDeg: Float,
    // Gravity direction in device axes, in m/s². Upright portrait is about (0, 9.8, 0).
    val gravityX: Float,
    val gravityY: Float,
    val gravityZ: Float,
    // `= false` is a default value: callers may leave this out and it becomes false.
    // True once the user has pressed "calibrate" (set current pose as zero).
    val isCalibrated: Boolean = false,
)
