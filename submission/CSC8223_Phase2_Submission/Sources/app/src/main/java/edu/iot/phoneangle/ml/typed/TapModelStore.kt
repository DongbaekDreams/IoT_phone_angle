package edu.iot.phoneangle.ml.typed

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// BEGINNER NOTES
//  - This file saves a trained model to a text (JSON) file on the phone and reads it back.
//  - JSON = text made of nested key/value pairs ({...}) and lists ([...]).
//  - `put("name", value)` writes a field; `getDouble("name")` reads one (error if missing);
//    `optDouble("name", default)` reads one but uses a default if missing.
//  - `x?.let { ... }` = run the block only if x is not null. `a ?: b` = a, or b if a is null.
//  - IMPORTANT when editing: every field written in `toJson` must be read in `fromJson`, and any
//    new field that is shared between phones must also be added to TypedFederation.SHARE_KEYS.

/** Everything the live listener needs, plus the held-out report from training. */
data class TapModelBundle(
    /** The learned "where on the keyboard was this tap" model. */
    val position: TapPositionModel,
    /** Tap-onset sensitivity picked on this device's train trials. */
    val sensitivity: Float,
    /** Word-spotting margin picked on validation trials. */
    val threshold: Float,
    /** When training finished (milliseconds since 1970). */
    val trainedAtEpochMs: Long,
    /** How many taps the model was trained on. */
    val trainTaps: Int,
    /** Accuracy results from testing (null if not evaluated). */
    val report: TapEvalReport? = null,
    /** Version of the feature definition; a mismatch means the model is too old and must be retrained. */
    val featureVersion: Int = TapStream.FEATURE_VERSION,
    /** Thumb-side / double-key-timing evidence weights picked on validation. */
    val weights: WordSpotter.Weights = WordSpotter.Weights(),
    /** Learned tap-onset detector; null = energy fallback with [sensitivity]. */
    val detector: TapDetector? = null,
    /** Mean raw tap features: the [TapCentering] center until a session has enough taps. */
    val featureMean: FloatArray? = null,
)

/** Reads/writes one model file inside the app's private "models" folder. */
class TapModelStore(context: Context, fileName: String = FILE_NAME) {
    // Folder "<app files>/models" (created if missing) + the chosen file name.
    private val file = File(File(context.filesDir, "models").also { it.mkdirs() }, fileName)

    /** Write the model as indented JSON text (`toString(2)` = 2-space indentation). */
    fun save(bundle: TapModelBundle) = file.writeText(toJson(bundle).toString(2))

    /** Read the model back; returns null if there is no file or it cannot be understood. */
    fun load(): TapModelBundle? {
        if (!file.exists()) return null
        return runCatching { fromJson(JSONObject(file.readText())) }.getOrNull()
    }

    /** Is there a saved model file? */
    fun has(): Boolean = file.exists()

    companion object {
        /** File name of the active model. */
        const val FILE_NAME = "typed_tap_local.json"
        /** This phone's own model (what it shares), separate from the active, possibly federated one. */
        const val LOCAL_ONLY_FILE_NAME = "typed_tap_local_only.json"
        // Marker text proving a file really is a tap-spotter model.
        private const val KIND = "typed_tap_spotter"

        // Helpers that convert between Kotlin FloatArray and JSON arrays.
        // `private fun FloatArray.json()` is an "extension function": adds `.json()` to FloatArray.
        private fun FloatArray.json() = JSONArray().also { a -> forEach { a.put(it.toDouble()) } }
        private fun JSONObject.floats(key: String): FloatArray {
            val a = getJSONArray(key)
            return FloatArray(a.length()) { a.getDouble(it).toFloat() }
        }

        /** Convert a model into JSON (the writing side). */
        fun toJson(b: TapModelBundle): JSONObject = JSONObject().apply {
            val p = b.position
            put("kind", KIND)
            put("featureVersion", b.featureVersion)
            put("featureNames", JSONArray(TapStream.FEATURE_NAMES))
            put("trainedAtEpochMs", b.trainedAtEpochMs)
            put("trainTaps", b.trainTaps)
            put("sensitivity", b.sensitivity.toDouble())
            put("threshold", b.threshold.toDouble())
            put("thumbWeight", b.weights.thumb.toDouble())
            put("timingWeight", b.weights.doubleKeyTiming.toDouble())
            put("movementWeight", b.weights.movement.toDouble())
            b.featureMean?.let { put("featureMean", it.json()) }
            b.detector?.let { d ->
                put("detector", JSONObject().apply {
                    put("w", d.w.json())
                    put("b", d.b.toDouble())
                    put("threshold", d.threshold.toDouble())
                })
            }
            // Shareable (FedAvg) weights.
            put("wx", p.wx.json())
            put("bx", p.bx.toDouble())
            put("wy", p.wy.json())
            put("by", p.by.toDouble())
            put("wt", p.wt.json())
            put("bt", p.bt.toDouble())
            p.move?.let { m ->
                put("move", JSONObject().apply {
                    put("wdx", m.wdx.json())
                    put("bdx", m.bdx.toDouble())
                    put("wdy", m.wdy.json())
                    put("bdy", m.bdy.toDouble())
                    put("sigmaDx", m.sigmaDx.toDouble())
                    put("sigmaDy", m.sigmaDy.toDouble())
                    put("calDx", JSONArray(listOf(m.alphaDx.toDouble(), m.betaDx.toDouble())))
                    put("calDy", JSONArray(listOf(m.alphaDy.toDouble(), m.betaDy.toDouble())))
                })
            }
            // Device-local calibration.
            put("scalerMu", p.scaler.mu.json())
            put("scalerSigma", p.scaler.sigma.json())
            put("sigmaX", p.sigmaX.toDouble())
            put("sigmaY", p.sigmaY.toDouble())
            put("calX", JSONArray(listOf(p.alphaX.toDouble(), p.betaX.toDouble())))
            put("calY", JSONArray(listOf(p.alphaY.toDouble(), p.betaY.toDouble())))
            put("sameKey", JSONArray(listOf(p.sameKey.mean.toDouble(), p.sameKey.std.toDouble())))
            put("diffKey", JSONArray(listOf(p.diffKey.mean.toDouble(), p.diffKey.std.toDouble())))
            b.report?.let { put("report", it.toJson()) }
        }

        /** (alpha, beta) calibration pair; identity when absent (older models). */
        private fun cal(o: JSONObject, key: String): Pair<Float, Float> =
            o.optJSONArray(key)?.let { it.getDouble(0).toFloat() to it.getDouble(1).toFloat() } ?: (1f to 0f)

        /** Rebuild a model from JSON (the reading side). Throws an error if it is incompatible. */
        fun fromJson(o: JSONObject): TapModelBundle {
            // Reject files that are not models, or that were made with a different feature version.
            require(o.optString("kind") == KIND) { "Not a tap-spotter model — retrain" }
            require(o.getInt("featureVersion") == TapStream.FEATURE_VERSION) { "Tap feature version changed — retrain" }
            val wx = o.floats("wx")
            require(wx.size == TapPositionModel.EXPANDED_DIM || wx.size == TapStream.FEATURE_DIM) { "Feature dim mismatch — retrain" }
            // Local helper: read a [mean, std] pair as a Gauss (bell-curve summary).
            fun gauss(key: String) = o.getJSONArray(key).let {
                TapPositionModel.Gauss(it.getDouble(0).toFloat(), it.getDouble(1).toFloat())
            }
            val position = TapPositionModel(
                scaler = TapScaler().also { it.load(o.floats("scalerMu"), o.floats("scalerSigma")) },
                wx = wx,
                bx = o.getDouble("bx").toFloat(),
                wy = o.floats("wy"),
                by = o.getDouble("by").toFloat(),
                sigmaX = o.getDouble("sigmaX").toFloat(),
                sigmaY = o.getDouble("sigmaY").toFloat(),
                sameKey = gauss("sameKey"),
                diffKey = gauss("diffKey"),
                wt = if (o.has("wt")) o.floats("wt") else FloatArray(0),
                bt = o.optDouble("bt", 0.0).toFloat(),
                alphaX = cal(o, "calX").first,
                betaX = cal(o, "calX").second,
                alphaY = cal(o, "calY").first,
                betaY = cal(o, "calY").second,
                move = o.optJSONObject("move")?.let { m ->
                    TapPositionModel.MoveModel(
                        m.floats("wdx"), m.getDouble("bdx").toFloat(),
                        m.floats("wdy"), m.getDouble("bdy").toFloat(),
                        m.getDouble("sigmaDx").toFloat(), m.getDouble("sigmaDy").toFloat(),
                        cal(m, "calDx").first, cal(m, "calDx").second,
                        cal(m, "calDy").first, cal(m, "calDy").second,
                    )
                },
            )
            return TapModelBundle(
                position = position,
                sensitivity = o.getDouble("sensitivity").toFloat(),
                threshold = o.getDouble("threshold").toFloat(),
                trainedAtEpochMs = o.getLong("trainedAtEpochMs"),
                trainTaps = o.getInt("trainTaps"),
                report = o.optJSONObject("report")?.let { TapEvalReport.fromJson(it) },
                weights = WordSpotter.Weights(
                    thumb = o.optDouble("thumbWeight", 0.0).toFloat(),
                    doubleKeyTiming = o.optDouble("timingWeight", 0.0).toFloat(),
                    movement = o.optDouble("movementWeight", 0.0).toFloat(),
                ),
                featureMean = if (o.has("featureMean")) o.floats("featureMean") else null,
                detector = o.optJSONObject("detector")?.let { d ->
                    TapDetector(d.floats("w"), d.getDouble("b").toFloat(), d.getDouble("threshold").toFloat())
                },
            )
        }
    }
}
