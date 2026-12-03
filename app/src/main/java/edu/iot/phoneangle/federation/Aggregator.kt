// KOTLIN PRIMER (beginner notes used across these files):
//  - `package` = the folder-like namespace this file belongs to. `import` pulls in code from elsewhere.
//  - `val x = ...`  is a read-only variable; `var x = ...` can be reassigned.
//  - `fun name(a: Int): String { ... }` declares a function taking Int `a` and returning String.
//  - `Type?` means "may be null". `x?.foo()` calls foo only if x is not null. `x ?: y` means "x, or y if x is null".
//  - `object Foo { ... }` is a singleton: one shared instance, call it as `Foo.method()`.
//  - `data class` is a plain record type (fields + auto equals/toString/copy).
//  - `{ u -> ... }` or `{ it ... }` is a lambda (small inline function); `it` is the implicit single argument.
//  - `"text $name"` / `"${expr}"` is string interpolation (inserts values into text).
package edu.iot.phoneangle.federation

import edu.iot.phoneangle.ml.FedAvg

/**
 * Combines compatible client updates for one round into the next global model.
 *
 * `object` = singleton; call as `Aggregator.aggregate(...)`. The actual weight averaging math
 * lives in [FedAvg] (in the `ml` package); this file only validates inputs and packages the
 * result as a [ModelPayload] of type GLOBAL.
 *
 * SAFE EDIT POINTS: the validation rules in the `require`/`Compat` loop, how `poseCounts` are
 * merged (summed), how `sampleCount` is totalled, and the `contributors` list.
 */
object Aggregator {

    /**
     * @param round the round being produced (updates must all carry this round)
     * @throws IllegalArgumentException on empty input, wrong round, or incompatible updates
     */
    fun aggregate(round: Int, updates: List<ModelPayload>): ModelPayload {
        // `require(cond) { msg }` throws IllegalArgumentException with msg if cond is false.
        require(updates.isNotEmpty()) { "No updates to aggregate for round $round" }
        // The first update is the "reference"; all others must be compatible with it.
        val ref = updates.first()
        // Validate every update: right type, right round, same shape/config as the reference.
        updates.forEach { u ->
            require(u.type == PayloadType.UPDATE) { "${u.clientId}: not an update payload" }
            require(u.round == round) { "${u.clientId}: update is for round ${u.round}, expected $round" }
            // Compat.problem returns null when fine, or a text reason. `?.let { }` runs only if non-null.
            Compat.problem(ref, u)?.let { throw IllegalArgumentException("${u.clientId}: incompatible update ($it)") }
        }
        // AGGREGATION RULE: weighted average of model weights (FedAvg). Each client's weight is
        // its sampleCount (min 1 via coerceAtLeast so nobody gets weight 0).
        val model = FedAvg.aggregate(
            updates.map { FedAvg.ClientUpdate(it.clientId, it.sampleCount.coerceAtLeast(1), it.model) },
        )
        // Sum per-pose trial counts across clients (counts only; used for display).
        // `buildMap { }` builds a read-only Map by running the block against a temporary mutable one.
        val poseCounts = buildMap<String, Int> {
            updates.forEach { u -> u.poseCounts.forEach { (k, v) -> put(k, (get(k) ?: 0) + v) } }
        }
        // Package the result. Named arguments (`type = ...`) make the call self-documenting.
        return ModelPayload(
            type = PayloadType.GLOBAL,
            clientId = "global",
            clientRole = "",
            round = round,
            // Total trials across all contributing clients.
            sampleCount = updates.sumOf { it.sampleCount },
            poseCounts = poseCounts,
            // Compatibility was verified above, so copying these from the reference is safe.
            sensorConfig = ref.sensorConfig,
            preprocessingVersion = ref.preprocessingVersion,
            model = model,
            // Sorted client ids that took part in this aggregate.
            contributors = updates.map { it.clientId }.sorted(),
        )
    }
}
