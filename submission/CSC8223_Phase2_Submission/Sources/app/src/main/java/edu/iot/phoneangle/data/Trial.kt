package edu.iot.phoneangle.data

/*
 * Trial.kt  (BEGINNER GUIDE)
 * ------------------------------------------------------------------
 * Plain data containers describing recorded sensor data:
 *   SensorSample -> one reading of all sensors at one instant
 *   FloatArray3/4 -> small vectors (x,y,z) / (x,y,z,w)
 *   Trial        -> one whole labeled recording (many samples)
 *   TouchLabel   -> one key press on the in-app training keyboard
 *   TrialTask    -> what kind of recording a Trial is
 *
 * Kotlin notes:
 *  - `data class` = a class whose job is just holding values. Kotlin auto-generates
 *    equals/toString/copy for it. Constructor parameters in parentheses ARE the fields.
 *  - `val name: Type` = a read-only field. `Type?` = may be null (missing).
 *  - `= something` after a field is a DEFAULT value, so callers may omit it.
 *  - `List<T>` = an ordered, read-only list of T.
 *
 * These classes hold no logic worth editing; changing fields affects saving/loading
 * code elsewhere (store/LocalDatasetStore etc.), so add fields with defaults only.
 */

/**
 * One timestamped multi-sensor snapshot.
 * Missing channels stay null so ablations and device differences are explicit.
 *
 *  - timestampNs: time in nanoseconds on the sensor clock (not wall-clock time).
 *  - accel: accelerometer (includes gravity), m/s^2.
 *  - gyro: gyroscope rotation speed, rad/s.
 *  - gravity: gravity-only direction/strength, m/s^2 (~9.8 total).
 *  - rotationVector: orientation as a quaternion (x, y, z, w).
 * A channel is null if the phone has no such sensor or hasn't reported yet.
 */
data class SensorSample(
    val timestampNs: Long,
    val accel: FloatArray3? = null,
    val gyro: FloatArray3? = null,
    val gravity: FloatArray3? = null,
    val rotationVector: FloatArray4? = null,
)

/** A 3D vector (x, y, z). Axes follow the Android device frame: X right, Y up screen, Z out of screen. */
data class FloatArray3(val x: Float, val y: Float, val z: Float) {
    /** Returns [x, y, z] as a list, handy for feeding into the ML code. */
    fun toList(): List<Float> = listOf(x, y, z)

    // `companion object` = static-style helpers, called as FloatArray3.from(...).
    companion object {
        /**
         * Builds a vector from the raw array Android hands us. `getOrElse(2) { 0f }` means
         * "element 2, or 0 if the array is too short" (some sensors report only 2 values).
         */
        fun from(values: FloatArray): FloatArray3 =
            FloatArray3(values[0], values[1], values.getOrElse(2) { 0f })
    }
}

/** A 4D vector (x, y, z, w), used for rotation quaternions. */
data class FloatArray4(val x: Float, val y: Float, val z: Float, val w: Float) {
    /** Returns [x, y, z, w] as a list. */
    fun toList(): List<Float> = listOf(x, y, z, w)

    companion object {
        /** Builds from Android's raw array; missing 3rd/4th values default to 0. */
        fun from(values: FloatArray): FloatArray4 =
            FloatArray4(
                values[0],
                values[1],
                values.getOrElse(2) { 0f },
                values.getOrElse(3) { 0f },
            )
    }
}

/**
 * One labeled recording session (pose hold or typed-word trial).
 * Raw samples stay on-device; never sent to the federated server.
 *
 *  - id: unique random ID (UUID string).
 *  - label: the answer for ML training, e.g. a PhonePose.shortId or the typed word.
 *  - task: which kind of trial this is (see [TrialTask]).
 *  - clientRole: which phone recorded it.
 *  - startedAtEpochMs / endedAtEpochMs: wall-clock start/end in milliseconds since 1970.
 *  - samples: the sensor readings, in time order.
 *  - notes: free text (some tasks store extra info here).
 *  - sessionTag: grouping tag; defaults to "" (empty).
 *  - touches: ground-truth key presses; defaults to an empty list.
 */
data class Trial(
    val id: String,
    val label: String,
    val task: TrialTask,
    val clientRole: ClientRole,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long,
    val samples: List<SensorSample>,
    val notes: String = "",
    /** Legacy field for poses; typed-tap trials store the grip (e.g. "two_thumbs"). */
    val sessionTag: String = "",
    /** Ground-truth key presses from the in-app training keyboard (labels only, never model input). */
    val touches: List<TouchLabel> = emptyList(),
)

/**
 * One key press on the training keyboard.
 * @param timestampNs touch-down on the sensor clock (elapsedRealtimeNanos), so it lines up with samples.
 * @param x,y touch position normalized to the keyboard area: 0..1 left→right, 0..1 top→bottom.
 * @param key the key's label (letter, '.', or [KEY_SPACE] / [KEY_BACKSPACE] / [KEY_ENTER]).
 */
data class TouchLabel(
    val timestampNs: Long,
    val x: Float,
    val y: Float,
    val key: String,
) {
    companion object {
        // Special key names stored in `key` for non-letter keys. Saved in data files,
        // so changing these strings makes old recordings unreadable.
        const val KEY_SPACE = "space"
        const val KEY_BACKSPACE = "back"
        const val KEY_ENTER = "enter"
    }
}

/**
 * The kind of recording a [Trial] is. `id` is the string saved to disk (do not change).
 */
enum class TrialTask(val id: String) {
    POSE("pose"),
    TYPED_WORD("typed_word"),
    /** One continuous scrolling-feed typing session; per-word timeline lives in [Trial.notes]. */
    TYPED_FEED("typed_feed"),
    /** Search-bar query typed on the in-app keyboard at 200 Hz, with per-key [TouchLabel]s. */
    TYPED_TAP("typed_tap");

    companion object {
        /**
         * Converts a saved id string back to a task. `?:` is the "elvis operator":
         * if the left side is null (no match), use the right side instead — so unknown
         * ids fall back to POSE.
         */
        fun fromId(id: String): TrialTask =
            entries.find { it.id == id } ?: POSE
    }
}
