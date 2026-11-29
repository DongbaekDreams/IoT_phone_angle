package edu.iot.phoneangle.ml.typed

import kotlin.random.Random

/**
 * Search-bar prompts for Play collection.
 *
 * Base mix is ~⅓ google / ~⅓ yahoo / ~⅓ other. When one class lags the current max count,
 * its draw weight rises (old trials stay; we just catch up). No class is ever the only
 * prompt (capped share). Consecutive identical words are avoided.
 */
object TypedWordBank {

    const val GOOGLE = "google"
    const val YAHOO = "yahoo"

    /** Extra weight per missing trial vs the leading class. */
    const val DEFICIT_BOOST = 1.25f
    /** Even a far-behind class never exceeds this share of prompts. */
    const val MAX_CLASS_SHARE = 0.55f
    /** Lookalikes as a fraction of the `other` bucket. */
    const val HARD_WITHIN_OTHER = 0.35f

    /** Words the spotter must not confuse with a target ([WordSpotter.COMPETITORS] plus more). */
    val HARD_NEGATIVES: List<String> = WordSpotter.COMPETITORS + listOf(
        "goal", "gobble", "gold", "yahtzee", "yoyo", "yahoot", "yellow", "yoohoo",
    ).filter { it !in WordSpotter.COMPETITORS }

    /** Typical short search queries — the realistic `other` class. */
    val SEARCHES: List<String> = listOf(
        "weather", "news", "maps", "amazon", "netflix", "reddit", "twitch", "spotify", "discord",
        "facebook", "instagram", "tiktok", "wikipedia", "translate", "calculator", "recipes",
        "pizza near me", "movie times", "nba scores", "bus schedule", "flights", "hotels",
        "homework help", "math games", "minecraft", "roblox", "fortnite", "pokemon", "lego",
        "cats", "dogs", "dinosaurs", "space facts", "volcano", "ocean animals", "music",
        "piano lessons", "drawing ideas", "science fair", "library", "school lunch", "bing",
        "duckduckgo", "github", "outlook", "zoom", "canvas", "khan academy", "quizlet", "kahoot",
    )

    data class Prompt(
        /** Exact string the user should type. */
        val word: String,
        /** Trial label stored with the recording (maps to TypedLabel). */
        val label: String,
    )

    /**
     * @param classCounts saved query counts per snipped label (existing data is kept; used only to bias)
     * @param avoidWord previous prompt text — never returned again immediately
     */
    fun next(
        rng: Random = Random.Default,
        classCounts: Map<TypedLabel, Int> = emptyMap(),
        avoidWord: String? = null,
    ): Prompt {
        val avoid = avoidWord?.trim()?.lowercase().orEmpty()
        repeat(24) {
            val prompt = drawOnce(rng, classCounts)
            if (avoid.isEmpty() || !prompt.word.equals(avoid, ignoreCase = true)) return prompt
        }
        // Exhausted retries (tiny word lists) — force a different other-word if possible.
        val fallback = (HARD_NEGATIVES + SEARCHES).filter { !it.equals(avoid, ignoreCase = true) }
        if (fallback.isNotEmpty()) {
            val w = fallback[rng.nextInt(fallback.size)]
            return Prompt(w, w)
        }
        return drawOnce(rng, classCounts)
    }

    fun classWeights(classCounts: Map<TypedLabel, Int>): Map<TypedLabel, Float> {
        val labels = TypedLabel.SNIPPED
        val maxC = labels.maxOf { classCounts[it] ?: 0 }
        val raw = labels.associateWith { lab ->
            val deficit = (maxC - (classCounts[lab] ?: 0)).coerceAtLeast(0)
            1f + DEFICIT_BOOST * deficit
        }
        return cappedNormalize(raw, MAX_CLASS_SHARE)
    }

    private fun drawOnce(rng: Random, classCounts: Map<TypedLabel, Int>): Prompt {
        val weights = classWeights(classCounts)
        val label = sampleLabel(rng, weights)
        fun target(w: String) = if (rng.nextFloat() < 1f / 3f) "$w.com" else w
        val word = when (label) {
            TypedLabel.GOOGLE -> target(GOOGLE)
            TypedLabel.YAHOO -> target(YAHOO)
            else -> {
                if (rng.nextFloat() < HARD_WITHIN_OTHER) {
                    HARD_NEGATIVES[rng.nextInt(HARD_NEGATIVES.size)]
                } else {
                    SEARCHES[rng.nextInt(SEARCHES.size)]
                }
            }
        }
        return Prompt(word, word)
    }

    private fun sampleLabel(rng: Random, weights: Map<TypedLabel, Float>): TypedLabel {
        var r = rng.nextFloat()
        for (lab in TypedLabel.SNIPPED) {
            r -= weights.getValue(lab)
            if (r <= 0f) return lab
        }
        return TypedLabel.OTHER
    }

    /** Normalize [raw] to sum 1, then repeatedly clip any mass above [maxShare]. */
    private fun cappedNormalize(raw: Map<TypedLabel, Float>, maxShare: Float): Map<TypedLabel, Float> {
        val out = raw.mapValues { it.value.coerceAtLeast(1e-3f) }.toMutableMap()
        repeat(8) {
            val sum = out.values.sum()
            for (k in out.keys) out[k] = out.getValue(k) / sum
            val over = out.filter { it.value > maxShare + 1e-4f }
            if (over.isEmpty()) return out
            var spill = 0f
            for ((k, v) in over) {
                spill += v - maxShare
                out[k] = maxShare
            }
            val receivers = out.filter { it.value < maxShare - 1e-4f }
            val recvSum = receivers.values.sum().coerceAtLeast(1e-3f)
            for (k in receivers.keys) {
                out[k] = out.getValue(k) + spill * (out.getValue(k) / recvSum)
            }
        }
        val sum = out.values.sum()
        return out.mapValues { it.value / sum }
    }

    fun matches(typed: CharSequence, target: String): Boolean =
        typed.toString().trim().equals(target, ignoreCase = true)
}
