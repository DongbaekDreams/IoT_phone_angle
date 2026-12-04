package edu.iot.phoneangle.ml.typed

/**
 * Classes for search-query spotting.
 * - [SNIPPED] = google / yahoo / other: the per-query decision and its confusion matrix.
 * - [IDLE] labels idle recordings (handling the phone, no typing) used to count false taps.
 *
 * PLAIN ENGLISH: the app tries to guess whether the user typed "google", "yahoo" or something
 * else. This file lists those possible answers.
 *
 * KOTLIN NOTE: an `enum class` is a fixed list of named choices. Each choice here carries two
 * pieces of text: `id` (stable name used when saving files) and `displayName` (shown on screen).
 * Do not change an `id` string once data has been saved with it, or old data will not load.
 */
enum class TypedLabel(val id: String, val displayName: String) {
    GOOGLE("google", "google"),
    YAHOO("yahoo", "yahoo"),
    OTHER("other", "other"),
    IDLE("idle", "idle");

    // `companion object` = things that belong to the enum as a whole (like static members in Java).
    companion object {
        /** The three classes used for the per-query decision (idle is excluded). */
        val SNIPPED: List<TypedLabel> = listOf(GOOGLE, YAHOO, OTHER)
        /** All four classes, including idle, used during live recognition. */
        val LIVE: List<TypedLabel> = listOf(GOOGLE, YAHOO, OTHER, IDLE)

        /**
         * Turn a raw label string from collected data into a TypedLabel.
         * SAFE TO EDIT: add more spellings (e.g. "bing" -> OTHER is already the default) by adding
         * lines to the `when` block. `when` is Kotlin's version of switch/case; `else` is the default.
         */
        fun fromCollectLabel(raw: String): TypedLabel {
            val key = raw.trim().lowercase()
            return when (key) {
                "google", "google.com" -> GOOGLE
                "yahoo", "yahoo.com" -> YAHOO
                "idle" -> IDLE
                else -> OTHER
            }
        }

        /** Look up a label by its saved `id`; unknown ids fall back to OTHER (`?:` = "or else"). */
        fun fromId(id: String): TypedLabel =
            entries.find { it.id == id.lowercase() } ?: OTHER
    }
}
