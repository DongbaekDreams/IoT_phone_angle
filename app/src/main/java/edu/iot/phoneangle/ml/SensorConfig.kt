package edu.iot.phoneangle.ml

// =====================================================================================
// FILE OVERVIEW (SensorConfig.kt)
// -------------------------------------------------------------------------------------
// Lists the experiment options for WHICH phone sensors the model is allowed to use
// (e.g. gravity only, gyroscope only, everything). Used by Preprocessor to zero-out
// disabled sensors, and saved inside each model so it is used consistently later.
//
// To add a new option: add a new entry below (unique `id`), and update the four
// `useXxx()` functions at the bottom to say which sensors it enables.
// =====================================================================================

/**
 * Which sensor channels feed the feature vector.
 * Layout stays fixed (zeros for unused channels) so model shape stays stable for FedAvg.
 *
 * Kotlin: an `enum class` is a fixed list of named choices. Each entry here carries two
 * values: `id` (short stable text stored in files/network - don't change existing ones)
 * and `displayName` (shown in the UI - safe to reword).
 */
enum class SensorConfig(val id: String, val displayName: String) {
    ALL("all", "All motion sensors"),
    GRAVITY_ONLY("gravity", "Gravity only"),
    ACCEL_ONLY("accel", "Accelerometer only"),
    GYRO_ONLY("gyro", "Gyroscope only"),
    ACCEL_GYRO("accel_gyro", "Accel + gyro"),
    GRAVITY_ORIENTATION("gravity_orientation", "Gravity + rotation");  // `;` ends the entry list

    companion object {
        /**
         * Looks up a config by its saved `id` text. Falls back to [ALL] if the id is
         * unknown. (`entries` = all enum values; `find { ... }` returns the first match or
         * null; `?: ALL` = "otherwise ALL".)
         */
        fun fromId(id: String): SensorConfig =
            entries.find { it.id == id } ?: ALL
    }

    // `this == ALL || ...` : `this` is the enum entry the function is called on;
    // `||` means "or". Each returns true if that sensor group is enabled for this config.

    /** True if gravity features should be used (otherwise they are zeroed). */
    fun useGravity(): Boolean = this == ALL || this == GRAVITY_ONLY || this == GRAVITY_ORIENTATION

    /** True if accelerometer features should be used. */
    fun useAccel(): Boolean = this == ALL || this == ACCEL_ONLY || this == ACCEL_GYRO

    /** True if gyroscope features should be used. */
    fun useGyro(): Boolean = this == ALL || this == GYRO_ONLY || this == ACCEL_GYRO

    /** True if rotation-vector (orientation) features should be used. */
    fun useRotation(): Boolean = this == ALL || this == GRAVITY_ORIENTATION
}
