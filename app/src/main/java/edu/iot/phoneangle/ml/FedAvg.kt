package edu.iot.phoneangle.ml

// =====================================================================================
// FILE OVERVIEW (FedAvg.kt)
// -------------------------------------------------------------------------------------
// Federated learning idea: each phone trains on its own private data and only shares the
// model's weights (never the raw sensor data). A server/aggregator then combines the
// weights into one "global" model. "FedAvg" (Federated Averaging) is the simplest way:
// a weighted average of all models' weights.
//
//   global_weight = sum over phones of ( phone_samples / total_samples ) * phone_weight
//
// A phone that trained on more examples gets a proportionally bigger say.
// =====================================================================================

/**
 * Federated Averaging over compatible softmax models (weighted by sample counts).
 *
 * Kotlin: `object` = singleton; call as `FedAvg.aggregate(...)`.
 */
object FedAvg {

    /**
     * Combines several client models into one averaged model.
     *
     * @param updates one entry per phone ([ClientUpdate]); must not be empty.
     * @return a NEW [SoftmaxClassifier] holding the weighted-average weights and biases.
     *   The inputs are not modified.
     * Throws (via `require`) if the models do not have identical shape/classes, since they
     * cannot be meaningfully averaged.
     */
    fun aggregate(updates: List<ClientUpdate>): SoftmaxClassifier {
        require(updates.isNotEmpty()) { "Need at least one client update" }
        val first = updates.first().model
        // Total sample count across phones (the divisor for weighting). `coerceAtLeast(1)`
        // prevents division by zero if every count is 0.
        val totalN = updates.sumOf { it.sampleCount }.coerceAtLeast(1)
        val featureDim = first.featureDim
        val numClasses = first.numClasses
        val classes = first.classes

        // Every model must match the first one exactly (same feature count, same poses in same order).
        updates.forEach { u ->
            require(u.model.featureDim == featureDim)
            require(u.model.numClasses == numClasses)
            require(u.model.classes == classes)
        }

        // Accumulators start at zero; each phone adds its weighted share below.
        val weights = Array(numClasses) { FloatArray(featureDim) }
        val bias = FloatArray(numClasses)

        for (update in updates) {
            val w = update.sampleCount.toFloat() / totalN   // this phone's share, between 0 and 1
            for (c in 0 until numClasses) {
                bias[c] += w * update.model.bias[c]
                for (f in 0 until featureDim) {
                    weights[c][f] += w * update.model.weights[c][f]
                }
            }
        }
        return SoftmaxClassifier(featureDim, classes, weights, bias)
    }

    /**
     * One phone's contribution to a federated round.
     *
     * @property clientId which phone/client sent this.
     * @property sampleCount how many training examples it used (its averaging weight).
     * @property model the phone's locally trained model.
     */
    data class ClientUpdate(
        val clientId: String,
        val sampleCount: Int,
        val model: SoftmaxClassifier,
    )
}
