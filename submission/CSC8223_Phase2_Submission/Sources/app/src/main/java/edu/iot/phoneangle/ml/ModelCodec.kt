package edu.iot.phoneangle.ml

import edu.iot.phoneangle.data.PhonePose
import org.json.JSONArray
import org.json.JSONObject

// =====================================================================================
// FILE OVERVIEW (ModelCodec.kt)
// -------------------------------------------------------------------------------------
// A "codec" converts between formats. This one converts models <-> JSON text, used both
// for saving to disk (ModelStore) and for sending models between phones.
//
// JSON field names (e.g. "featureDim", "weights") are written AND read in this file, so
// if you rename one, change both the writing and reading code or old files won't load.
// =====================================================================================

/**
 * JSON shapes for on-device model storage. Weights/metadata only.
 *
 * Kotlin: `object` = a singleton (exactly one instance, no `new`). Call its functions
 * directly, e.g. `ModelCodec.bundleToJson(...)`.
 */
object ModelCodec {

    /**
     * Converts a [PoseModelBundle] (model + metadata) into a JSON object.
     *
     * `JSONObject().apply { ... }` creates an object and runs the block on it, where
     * `put("name", value)` adds fields; the finished object is returned.
     * `.toDouble()` converts Float to Double because JSON stores decimals as doubles.
     * `x?.toDouble() ?: JSONObject.NULL` = number if x is set, otherwise JSON null.
     */
    fun bundleToJson(bundle: PoseModelBundle): JSONObject = JSONObject().apply {
        put("version", bundle.version)
        put("task", "pose")
        put("sensorConfig", bundle.sensorConfig.id)
        put("preprocessingVersion", Preprocessor.VERSION)
        put("trainedAtEpochMs", bundle.trainedAtEpochMs)
        put("trainAccuracy", bundle.trainAccuracy.toDouble())
        put("trainSampleCount", bundle.trainSampleCount)
        put("testAccuracy", bundle.testAccuracy?.toDouble() ?: JSONObject.NULL)
        put("epochs", bundle.epochs)
        put("round", bundle.round)
        put("sourceClientId", bundle.sourceClientId)
        put("contributors", JSONArray(bundle.contributors))
        putModel(bundle.model)   // adds featureDim/classes/bias/weights
    }

    /**
     * Rebuilds a [PoseModelBundle] from JSON. Lenient: `optInt/optString/...("name", default)`
     * return the default when a field is missing, so older files still load. The model
     * part uses `getXxx`, which throws if required fields are missing/malformed.
     */
    fun bundleFromJson(obj: JSONObject): PoseModelBundle = PoseModelBundle(
        version = obj.optInt("version", 1),
        sensorConfig = SensorConfig.fromId(obj.optString("sensorConfig", SensorConfig.ALL.id)),
        model = modelFromJson(obj),
        trainedAtEpochMs = obj.optLong("trainedAtEpochMs", 0L),
        trainAccuracy = obj.optDouble("trainAccuracy", 0.0).toFloat(),
        trainSampleCount = obj.optInt("trainSampleCount", 0),
        // testAccuracy may be absent or JSON null -> keep as Kotlin null.
        testAccuracy = if (!obj.has("testAccuracy") || obj.isNull("testAccuracy")) null else obj.getDouble("testAccuracy").toFloat(),
        epochs = obj.optInt("epochs", 0),
        round = obj.optInt("round", 0),
        sourceClientId = obj.optString("sourceClientId", ""),
        contributors = stringList(obj.optJSONArray("contributors")),
    )

    /**
     * Writes featureDim/classes/bias/weights into the JSON object this is called on.
     *
     * Kotlin: `fun JSONObject.putModel(...)` is an "extension function": it adds a new
     * function to the existing JSONObject type. Inside, `this` is the JSONObject, so
     * `put(...)` means `this.put(...)`.
     * Classes are stored by their `shortId` text (e.g. a short pose name).
     */
    fun JSONObject.putModel(model: SoftmaxClassifier) {
        put("featureDim", model.featureDim)
        put("classes", JSONArray(model.classes.map { it.shortId }))
        put("bias", JSONArray(model.bias.map { it.toDouble() }))
        put("weights", weightsToJson(model.weights))
    }

    /**
     * Rebuilds a [SoftmaxClassifier] from JSON produced by [putModel].
     * Throws an error (so the caller can discard the file) if a class name is unknown
     * or a required field is missing. `error("msg")` throws an exception.
     */
    fun modelFromJson(obj: JSONObject): SoftmaxClassifier {
        // `buildList { add(...) }` builds a read-only list by adding items inside the block.
        val classes = buildList {
            val arr = obj.getJSONArray("classes")
            for (i in 0 until arr.length()) {
                add(PhonePose.fromShortId(arr.getString(i)) ?: error("Unknown class ${arr.getString(i)}"))
            }
        }
        val biasArr = obj.getJSONArray("bias")
        return SoftmaxClassifier(
            featureDim = obj.getInt("featureDim"),
            classes = classes,
            weights = weightsFromJson(obj.getJSONArray("weights")),
            bias = FloatArray(biasArr.length()) { biasArr.getDouble(it).toFloat() },
        )
    }

    /** Converts a JSON array of strings to a Kotlin list. A null array gives an empty list. */
    fun stringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return List(arr.length()) { arr.getString(it) }
    }

    /** 2D weight table -> JSON array of arrays (one inner array per class). */
    private fun weightsToJson(weights: Array<FloatArray>): JSONArray =
        JSONArray().also { rows ->
            weights.forEach { row -> rows.put(JSONArray(row.map { it.toDouble() })) }
        }

    /** JSON array of arrays -> 2D weight table (`weights[class][feature]`). */
    private fun weightsFromJson(arr: JSONArray): Array<FloatArray> =
        Array(arr.length()) { r ->
            val row = arr.getJSONArray(r)
            FloatArray(row.length()) { c -> row.getDouble(c).toFloat() }
        }
}
