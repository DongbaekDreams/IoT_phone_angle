// ---------------------------------------------------------------------------------------------
// AppSettings.kt  --  the on/off switches shown on the app's Settings screen.
//
// BEGINNER OVERVIEW
//   * Android lets an app save small values (true/false, text, numbers) in a private file
//     called "SharedPreferences". Think of it as a tiny dictionary: key (text) -> value.
//   * This file wraps that dictionary so the rest of the app can write simply:
//         settings.smoothNumbers = true      // saves it
//         if (settings.smoothNumbers) { ... } // reads it
//     without knowing anything about SharedPreferences.
//
// SAFE THINGS TO EDIT
//   * The DEFAULT_* values at the bottom: what a switch is set to on a fresh install.
//   * DEAD_ZONE_DEG: how many degrees of tiny movement are ignored when "dead zone" is on.
//
// THINGS TO LEAVE ALONE
//   * The KEY_* strings and PREFS_NAME: they are the "names" already stored on users' phones.
//     Changing one makes the app forget that saved setting (it falls back to the default).
// ---------------------------------------------------------------------------------------------

// `package` = the folder-like namespace this file belongs to. Every file in the app uses the same one.
package edu.iot.phoneangle

// `import` pulls in code from Android or other libraries so we can use it by short name.
import android.content.Context
import android.content.SharedPreferences
// `edit` is a Kotlin helper that lets us write `prefs.edit { ... }` and saves automatically.
import androidx.core.content.edit

/**
 * Reads and writes the user's toggle settings.
 *
 * Kotlin note: `class AppSettings(context: Context)` declares a class AND its constructor in one line.
 * To use it: `val s = AppSettings(someContext)`. `context` is Android's handle to the app
 * (needed to open the preferences file). It is NOT stored as a property (no `val`/`var` in front),
 * it is only used while the object is being built.
 */
class AppSettings(context: Context) {

    // `private` = only code inside this class can touch it.
    // `val` = a value that is assigned once and never reassigned (like `final`).
    // `: SharedPreferences` = the type. Kotlin usually figures types out, but this states it.
    // MODE_PRIVATE means no other app can read this file.
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ------------------------------------------------------------------------------------
    // PATTERN USED BY EVERY SETTING BELOW (read it once, the rest are copies):
    //
    //   var smoothNumbers: Boolean          <- a property named smoothNumbers holding true/false
    //       get() = ...                     <- code that runs when someone READS the property
    //       set(v) = ...                    <- code that runs when someone ASSIGNS it; `v` is the new value
    //
    // `getBoolean(KEY, DEFAULT)` = "look up KEY; if nothing saved yet, give DEFAULT".
    // `prefs.edit { putBoolean(KEY, v) }` = "save v under KEY".
    //
    // TO ADD A NEW SETTING: copy one block, give it a new name, add a new KEY_ and DEFAULT_
    // constant in the companion object below, and use those two constants in the get/set.
    // ------------------------------------------------------------------------------------

    /** Smooth the displayed angle numbers so they jitter less. */
    var smoothNumbers: Boolean
        get() = prefs.getBoolean(KEY_SMOOTH, DEFAULT_SMOOTH)
        set(v) = prefs.edit { putBoolean(KEY_SMOOTH, v) }

    /** Ignore very small movements (see DEAD_ZONE_DEG) so the number stays still when the phone is still. */
    var deadZone: Boolean
        get() = prefs.getBoolean(KEY_DEAD_ZONE, DEFAULT_DEAD_ZONE)
        set(v) = prefs.edit { putBoolean(KEY_DEAD_ZONE, v) }

    /** Show the small history graphs ("sparklines") of recent angles. */
    var showSparklines: Boolean
        get() = prefs.getBoolean(KEY_SPARKLINES, DEFAULT_SPARKLINES)
        set(v) = prefs.edit { putBoolean(KEY_SPARKLINES, v) }

    /** Show extra technical detail (e.g. raw gravity values) on screen. */
    var showDetails: Boolean
        get() = prefs.getBoolean(KEY_DETAILS, DEFAULT_DETAILS)
        set(v) = prefs.edit { putBoolean(KEY_DETAILS, v) }

    /** Show hint / help text in the UI. */
    var showHints: Boolean
        get() = prefs.getBoolean(KEY_HINTS, DEFAULT_HINTS)
        set(v) = prefs.edit { putBoolean(KEY_HINTS, v) }

    /** Vibrate the phone briefly on certain actions. */
    var hapticFeedback: Boolean
        get() = prefs.getBoolean(KEY_HAPTIC, DEFAULT_HAPTIC)
        set(v) = prefs.edit { putBoolean(KEY_HAPTIC, v) }

    /** Stop the screen from turning off while the app is open. */
    var keepScreenOn: Boolean
        get() = prefs.getBoolean(KEY_KEEP_AWAKE, DEFAULT_KEEP_AWAKE)
        set(v) = prefs.edit { putBoolean(KEY_KEEP_AWAKE, v) }

    // `companion object` = Kotlin's version of "static": things here belong to the class itself,
    // not to one instance. Reach them from outside as `AppSettings.DEFAULT_HAPTIC`.
    companion object {
        // `const val` = a fixed constant known at compile time.
        // `private` ones are internal storage names; `const val` without private is usable by other files.

        // Name of the preferences file on the phone. DO NOT CHANGE (would lose all saved settings).
        private const val PREFS_NAME = "phone_angle_settings"

        // Dictionary KEYS (the "labels" values are saved under). DO NOT CHANGE existing ones.
        private const val KEY_SMOOTH = "smooth_numbers"
        private const val KEY_DEAD_ZONE = "dead_zone"
        private const val KEY_SPARKLINES = "sparklines"
        private const val KEY_DETAILS = "details"
        private const val KEY_HINTS = "hints"
        private const val KEY_HAPTIC = "haptic"
        private const val KEY_KEEP_AWAKE = "keep_awake"

        // DEFAULTS: value used until the user changes a switch. SAFE TO EDIT (true / false).
        // Only affects people who have never touched that setting.
        const val DEFAULT_SMOOTH = false
        const val DEFAULT_DEAD_ZONE = false
        const val DEFAULT_SPARKLINES = false
        const val DEFAULT_DETAILS = false
        const val DEFAULT_HINTS = false
        const val DEFAULT_HAPTIC = true
        const val DEFAULT_KEEP_AWAKE = false

        // Dead-zone size in degrees. The trailing `f` means "Float" (a decimal number type).
        // SAFE TO EDIT: larger = more movement ignored.
        const val DEAD_ZONE_DEG = 0.8f
    }
}
