package edu.iot.phoneangle.data

/*
 * PhonePose.kt  (BEGINNER GUIDE)
 * ------------------------------------------------------------------
 * Defines the fixed list of phone poses the app learns to recognize, plus the
 * two "client roles" (which phone is collecting data).
 *
 * Kotlin notes for non-Kotlin readers:
 *  - `package ...` is just the folder-like namespace of this file.
 *  - `val` = a read-only variable (cannot be reassigned). `var` = changeable.
 *  - `enum class` = a closed list of named options (like a dropdown that can
 *    never have other values). Each entry here also carries extra data.
 *  - `X?` means "X or null (nothing)". Types without `?` can never be null.
 *  - `/** ... */` is a documentation comment; `//` is a one-line comment.
 *
 * Safe things to edit: the text inside quotes ("displayName", "howToHold").
 * DO NOT casually change `shortId` strings: they are saved in datasets, model
 * files and federation payloads, so changing them breaks existing data.
 */

/**
 * Six phone poses from the CSC 8223 brief.
 * [shortId] is stable for storage/models; [displayName] / [howToHold] are for humans.
 *
 * The three values in parentheses after the enum class name are the "constructor
 * parameters": every pose below must supply all three.
 *  - displayName: label shown in the UI (safe to reword).
 *  - howToHold:   instruction sentence shown to the user (safe to reword).
 *  - shortId:     machine-readable ID used in files/models (do NOT change).
 */
enum class PhonePose(
    val displayName: String,
    val howToHold: String,
    val shortId: String,
) {
    // Each entry below is one pose. `name = value` inside parentheses is Kotlin's
    // "named argument" syntax, so order does not matter.
    SCREEN_UP(
        displayName = "Flat, face up",
        howToHold = "Lay the phone flat on a table with the screen facing the ceiling.",
        shortId = "screen_up",
    ),
    SCREEN_DOWN(
        displayName = "Flat, face down",
        howToHold = "Lay the phone flat on a table with the screen facing the table.",
        shortId = "screen_down",
    ),
    PORTRAIT_UP(
        displayName = "Upright (normal)",
        howToHold = "Hold the phone vertically like reading — top edge toward the ceiling.",
        shortId = "portrait_up",
    ),
    PORTRAIT_DOWN(
        displayName = "Upright, upside-down",
        howToHold = "Hold the phone vertically but flipped — top edge (speaker/camera) toward the floor.",
        shortId = "portrait_down",
    ),
    // Display uses everyday “lying on … side” (which edge is down). shortId / gravity
    // still follow the brief: landscape_left = left edge up, landscape_right = right edge up.
    // NOTE: the displayName looks "swapped" relative to the enum name on purpose:
    // the name says which edge points UP, the display text says which side it rests ON.
    LANDSCAPE_LEFT(
        displayName = "On right side",
        howToHold = "Stand the phone on its right long edge so the left edge points at the ceiling.",
        shortId = "landscape_left",
    ),
    LANDSCAPE_RIGHT(
        displayName = "On left side",
        howToHold = "Stand the phone on its left long edge so the right edge points at the ceiling.",
        shortId = "landscape_right",
    );
    // The `;` above ends the list of entries so that functions can follow.

    /**
     * Expected gravity-sensor reading in the device frame (X right, Y up the screen, Z out of the screen).
     * The sensor reports the direction of "up", so a phone lying face up reads +Z.
     *
     * Returns a unit vector (length 1) pointing "up" in the phone's own coordinates.
     * Only one axis is +/-1 per pose; the others are 0.
     *
     * `when (this) { ... }` is Kotlin's switch statement: it picks the branch matching
     * the current pose. As an expression it must cover every pose (compiler enforces it),
     * so if you add a new pose you must add a line here too.
     */
    fun expectedGravity(): FloatArray3 = when (this) {
        SCREEN_UP -> FloatArray3(0f, 0f, 1f)   // `1f` = the number 1 as a Float (decimal)
        SCREEN_DOWN -> FloatArray3(0f, 0f, -1f)
        PORTRAIT_UP -> FloatArray3(0f, 1f, 0f)
        PORTRAIT_DOWN -> FloatArray3(0f, -1f, 0f)
        LANDSCAPE_LEFT -> FloatArray3(-1f, 0f, 0f) // left edge up => up is -X
        LANDSCAPE_RIGHT -> FloatArray3(1f, 0f, 0f)
    }

    /**
     * Cosine similarity between a live gravity reading and this pose's expected direction.
     *
     * Math: cos(angle) = (a · b) / (|a| |b|). Here |b| (expected vector) is already 1,
     * so we only divide by the live reading's length `len`.
     * Result range: 1.0 = pointing exactly the expected way, 0 = perpendicular,
     * -1.0 = exactly opposite. Compare against [MATCH_THRESHOLD] to decide "close enough".
     *
     * Returns 0 for a near-zero reading (e.g. free fall / bad data) to avoid dividing by ~0.
     */
    fun matchScore(gravity: FloatArray3): Float {
        // Length (magnitude) of the live vector via Pythagoras in 3D.
        val len = kotlin.math.sqrt(gravity.x * gravity.x + gravity.y * gravity.y + gravity.z * gravity.z)
        if (len < 1e-3f) return 0f // 1e-3f = 0.001
        val e = expectedGravity()
        // Dot product divided by length = cosine of the angle between the vectors.
        return (gravity.x * e.x + gravity.y * e.y + gravity.z * e.z) / len
    }

    /**
     * True when you must flip the phone after tapping (can't press the screen in that pose).
     * Used by the UI to show a "get ready" countdown. `get() = ...` makes this a computed
     * property: it is re-evaluated every time it is read. `==` compares values; `||` is "or".
     */
    val needsGetReady: Boolean
        get() = this == SCREEN_DOWN || this == PORTRAIT_DOWN

    /**
     * `companion object` = the Kotlin equivalent of "static" members: things you call on the
     * class itself (PhonePose.MATCH_THRESHOLD) rather than on one pose.
     */
    companion object {
        /**
         * Minimum [matchScore] (cosine similarity) to count as "holding this pose".
         * 0.9 is roughly within 25 degrees. Raise toward 1.0 to be stricter, lower to be looser.
         * `const val` = a compile-time constant.
         */
        const val MATCH_THRESHOLD = 0.9f

        /**
         * Looks up a pose by its [shortId] string. Returns null (`PhonePose?`) if no pose matches,
         * so callers must handle "not found". `entries` is the list of all poses;
         * `{ it.shortId == id }` is a tiny inline function where `it` is each pose being tested.
         */
        fun fromShortId(id: String): PhonePose? = entries.find { it.shortId == id }
    }
}

/**
 * Class phone / Personal phone (the brief's Client A / Client B). The role alone does not
 * determine which poses a phone trains on — see PhoneIdentity.trainingPoses.
 * [label] is the human-readable text for the UI (safe to reword).
 */
enum class ClientRole(val label: String) {
    CLIENT_A("Class phone"),
    CLIENT_B("Personal phone");
}
