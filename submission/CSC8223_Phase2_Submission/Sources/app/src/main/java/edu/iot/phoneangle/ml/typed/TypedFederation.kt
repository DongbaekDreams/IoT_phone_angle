package edu.iot.phoneangle.ml.typed

import edu.iot.phoneangle.federation.PrivacyGuard
import org.json.JSONArray
import org.json.JSONObject

/**
 * Federated averaging for the typed-word tap model (pure; transport lives in [TapWorkflow]).
 *
 * Phones share their locally trained model JSON (weights and summary statistics only — never
 * recordings, touches or text). The global model is the tap-count-weighted average of every
 * numeric field. A phone with its own data then keeps its local feature scaling, calibration and
 * thresholds (FedBN-style: they absorb that phone's hand / hold), using the averaged weights.
 * A phone with no data uses the averaged model as-is.
 *
 * PLAIN ENGLISH: several phones each train a model. Instead of sending private data, they send
 * only the model's numbers. This file averages those numbers (phones that trained on more taps
 * count for more). Models are handled as JSON (a text format of nested key/value data) here.
 *
 * KOTLIN NOTES: `JSONObject` = a dictionary of named values; `JSONArray` = a list of values.
 * `setOf(...)`/`listOf(...)` make fixed collections. `Any` = a value of any type; `Any?` may be null.
 * `when { cond -> result ... else -> ... }` = chain of if/else-if checks that returns a value.
 */
object TypedFederation {

    /** Not averaged: identity / bookkeeping. */
    private val SKIP = setOf("kind", "featureVersion", "featureNames", "trainedAtEpochMs", "report")

    /** Kept from the phone's own model when it has one (local adaptation). */
    private val LOCAL_KEYS = listOf(
        "scalerMu", "scalerSigma", "featureMean", "calX", "calY", "sigmaX", "sigmaY",
        "threshold", "sensitivity", "thumbWeight", "timingWeight", "movementWeight",
    )

    /**
     * Every key an uploaded typed model may contain (weights and summary statistics only).
     * PRIVACY: this is an allow-list. If you add a new field to the saved model, it will be
     * REJECTED on upload until you add its name here (deliberate safety net).
     */
    val SHARE_KEYS = setOf(
        "kind", "featureVersion", "featureNames", "trainedAtEpochMs", "trainTaps", "sensitivity", "threshold",
        "thumbWeight", "timingWeight", "movementWeight", "featureMean", "detector",
        "wx", "bx", "wy", "by", "wt", "bt", "move",
        "scalerMu", "scalerSigma", "sigmaX", "sigmaY", "calX", "calY", "sameKey", "diffKey",
    )
    // Allowed keys inside the nested "detector" and "move" sub-objects.
    private val DETECTOR_KEYS = setOf("w", "b", "threshold")
    private val MOVE_KEYS = setOf("wdx", "bdx", "wdy", "bdy", "sigmaDx", "sigmaDy", "calDx", "calDy")

    /** JSON safe to upload: the model without its evaluation report, checked against an allowlist. */
    fun shareable(bundle: TapModelBundle): JSONObject {
        val o = TapModelStore.toJson(bundle)
        o.remove("report")
        // PrivacyGuard throws an error if any unexpected key is present.
        PrivacyGuard.check(o, SHARE_KEYS)
        o.optJSONObject("detector")?.let { PrivacyGuard.check(it, DETECTOR_KEYS) }
        o.optJSONObject("move")?.let { PrivacyGuard.check(it, MOVE_KEYS) }
        return o
    }

    /** Weighted (by training taps) average of compatible models. */
    fun average(models: List<JSONObject>): TapModelBundle {
        require(models.isNotEmpty()) { "No models to average" }
        // All phones must use the same feature definition or their numbers are not comparable.
        val version = models.first().getInt("featureVersion")
        require(models.all { it.getInt("featureVersion") == version }) { "Phones run different app versions — update both" }
        // Each model's vote weight = its number of training taps (at least 1).
        val weights = models.map { it.optInt("trainTaps", 1).coerceAtLeast(1).toDouble() }
        val out = avgObject(models, weights)
        val first = models.first()
        // Copy the non-averaged bookkeeping fields from the first model.
        for (k in SKIP) if (first.has(k) && k != "report") out.put(k, first.get(k))
        out.put("trainTaps", models.sumOf { it.optInt("trainTaps") })
        out.put("trainedAtEpochMs", System.currentTimeMillis())
        return TapModelStore.fromJson(out)
    }

    /** Averaged weights with this phone's own scaling / calibration / thresholds. */
    fun localize(global: TapModelBundle, local: TapModelBundle?): TapModelBundle {
        if (local == null) return global
        val g = TapModelStore.toJson(global)
        val l = TapModelStore.toJson(local)
        // Overwrite the averaged values with this phone's own for every "local" key.
        for (k in LOCAL_KEYS) if (l.has(k)) g.put(k, l.get(k))
        // Detector and movement weights are shared; their thresholds / calibration stay local.
        l.optJSONObject("detector")?.let { ld -> g.optJSONObject("detector")?.put("threshold", ld.get("threshold")) }
        val lm = l.optJSONObject("move")
        val gm = g.optJSONObject("move")
        if (lm != null && gm != null) for (k in listOf("sigmaDx", "sigmaDy", "calDx", "calDy")) gm.put(k, lm.get(k))
        // Do not copy local.report — caller must re-score the averaged weights on this phone's data.
        return TapModelStore.fromJson(g).copy(report = null)
    }

    /** Average every field of several same-shaped JSON objects (recursing into nested ones). */
    private fun avgObject(objs: List<JSONObject>, w: List<Double>): JSONObject {
        val out = JSONObject()
        val keys = objs.first().keys().asSequence().toList()
        for (k in keys) {
            if (k in SKIP) continue
            // Which models actually contain this key (non-missing, non-null)?
            val present = objs.indices.filter { objs[it].has(k) && !objs[it].isNull(k) }
            if (present.isEmpty()) continue
            val vals = present.map { objs[it].get(k) }
            val ws = present.map { w[it] }
            out.put(k, avgValue(vals, ws) ?: vals.first())
        }
        return out
    }

    /**
     * Average one value across models: numbers -> weighted mean; arrays -> element by element;
     * nested objects -> recurse; anything else (text, etc.) -> just take the first one.
     */
    private fun avgValue(vals: List<Any>, w: List<Double>): Any? {
        val first = vals.first()
        val total = w.sum()
        return when {
            vals.all { it is Number } -> vals.indices.sumOf { (vals[it] as Number).toDouble() * w[it] } / total
            vals.all { it is JSONArray } -> {
                val arrs = vals.map { it as JSONArray }
                val n = arrs.first().length()
                if (arrs.any { it.length() != n }) error("Model shapes differ between phones")
                JSONArray().also { out ->
                    for (i in 0 until n) out.put(avgValue(arrs.map { it.get(i) }, w) ?: arrs.first().get(i))
                }
            }
            vals.all { it is JSONObject } -> avgObject(vals.map { it as JSONObject }, w)
            else -> first
        }
    }
}
