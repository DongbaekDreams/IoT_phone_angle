package edu.iot.phoneangle.ml.typed

/**
 * Label-free adaptation to whoever is typing and however they hold the phone.
 *
 * Each hand / hold adds a roughly constant offset to every tap's motion features. Subtracting
 * the running average of the last [WINDOW] taps removes it and keeps what differs between keys.
 * The gravity direction (features 18–20) is left absolute so the model still sees the hold angle.
 *
 * Off by default: it raised one-typist-to-another position R² (0.21 / 0.02 → 0.27 / 0.24) in a
 * quick test, but leave-one-session-out query results did not improve (6 vs 9 of 37 caught).
 *
 * The center is fixed when a query starts (from taps before it), identically in training and live.
 *
 * PLAIN ENGLISH: "centering" = subtract the typical (average) tap from each new tap, so that
 * differences caused by the person's grip cancel out. It is an experimental switch, off by default.
 *
 * KOTLIN NOTES: `FloatArray` is a fixed-size array of decimal numbers (a "feature vector" = the
 * list of measurements describing one tap). `i in 18..20` means i is 18, 19 or 20.
 */
object TapCentering {
    /**
     * Switch for evaluation (centering on vs off). SAFE TO EDIT: set to true to turn centering on
     * (models must be retrained afterwards). `@Volatile` just makes it safe to flip from any thread.
     */
    @Volatile
    var enabled = false
    /** How many most-recent taps are averaged to find the "center". Larger = smoother. */
    const val WINDOW = 40
    /** Need at least this many taps before using the live average; before that, use the fallback. */
    const val MIN_TAPS = 10
    /** A pause this long starts a fresh session (new person / new hold possible). */
    // 120_000_000_000 nanoseconds = 120 seconds. The underscores are only for readability; `L` = Long.
    const val SESSION_GAP_NS = 120_000_000_000L

    /** Feature numbers 18, 19, 20 (gravity direction) are never centered. */
    private fun keepsAbsolute(i: Int) = i in 18..20

    /**
     * Return a copy of [features] with [center] subtracted from each entry
     * (except the gravity entries, which are copied unchanged).
     * `FloatArray(size) { i -> ... }` builds a new array by running the block for each index i.
     */
    fun apply(features: FloatArray, center: FloatArray): FloatArray =
        FloatArray(features.size) { i -> if (keepsAbsolute(i)) features[i] else features[i] - center[i] }

    /** Rolling buffer of raw tap features. */
    class Rolling {
        // A queue of recent taps (oldest at the front, newest at the back).
        private val buf = ArrayDeque<FloatArray>()
        // Time of the most recent tap; starts very negative meaning "no tap yet".
        private var lastNs = Long.MIN_VALUE / 2

        /** Center for a query starting at [startNs]; [fallback] (training mean) until enough taps. */
        fun center(startNs: Long, fallback: FloatArray): FloatArray {
            // Long pause => probably a different person/hold, so forget old taps.
            if (startNs - lastNs > SESSION_GAP_NS) buf.clear()
            if (buf.size < MIN_TAPS) return fallback
            // Average: add up every stored tap, then divide by how many there are.
            val c = FloatArray(fallback.size)
            for (f in buf) for (i in c.indices) c[i] += f[i]
            for (i in c.indices) c[i] /= buf.size
            return c
        }

        /** Remember a new tap's raw features and its time, dropping the oldest beyond [WINDOW]. */
        fun add(features: FloatArray, tNs: Long) {
            buf.addLast(features)
            while (buf.size > WINDOW) buf.removeFirst()
            lastNs = tNs
        }

        /** Forget everything. */
        fun clear() = buf.clear()
    }
}
