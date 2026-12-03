package edu.iot.phoneangle.ml

import edu.iot.phoneangle.data.Trial

// =====================================================================================
// FILE OVERVIEW (Splits.kt)
// -------------------------------------------------------------------------------------
// Decides which recorded trials are used for TRAINING and which are held out for TESTING.
// The rule is fixed (no randomness): within each pose, sorted by recording time, every
// 4th trial is held out (positions 1, 5, 9, ... counting from 0).
// =====================================================================================

/**
 * Deterministic per-trial train/test assignment.
 *
 * Unlike a random shuffle, a trial's side of the split never changes as more data is collected
 * (earlier trials keep their index within their label), so a model trained earlier cannot "see"
 * trials that later land in the held-out set. Stratified by label, which guarantees every pose
 * with at least 2 trials has held-out data.
 *
 * Kotlin: `object` = singleton; call as `StableSplit.holdoutIds(...)`.
 */
object StableSplit {
    /**
     * Within each label, trials in recording order; every 4th (index 1, 5, 9, ...) is held out.
     *
     * To change the test share, edit the `i % 4 == 1` rule below (and keep [trainCount]
     * consistent with it, otherwise the "ready to train" counts will be wrong).
     *
     * @param trials all trials (any poses mixed).
     * @return the set of trial ids that belong to the TEST (held-out) side.
     */
    fun holdoutIds(trials: List<Trial>): Set<String> =
        // Group trials by pose label -> for each group: sort by start time (ties broken by id),
        // keep only positions where index % 4 == 1 (% = remainder), take their ids.
        // flatMap merges the per-group lists into one list; toSet() removes duplicates.
        trials.groupBy { it.label }.values.flatMap { group ->
            group.sortedWith(compareBy({ it.startedAtEpochMs }, { it.id }))
                .filterIndexed { i, _ -> i % 4 == 1 }
                .map { it.id }
        }.toSet()

    /**
     * How many of [n] trials of one label land in train: n minus the number held out.
     * (Integer division `/` drops the remainder. This formula equals the count of indices
     * 1, 5, 9, ... below n, i.e. `(n + 2) / 4`.) Examples: n=1 -> 1 train, 0 test; n=2 -> 1 train,
     * 1 test; n=3 -> 2 train, 1 test; n=5 -> 3 train, 2 test.
     */
    fun trainCount(n: Int): Int = n - (n + 2) / 4
}
