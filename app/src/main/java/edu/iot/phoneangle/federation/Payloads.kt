package edu.iot.phoneangle.federation

import edu.iot.phoneangle.ml.ModelCodec
import edu.iot.phoneangle.ml.Preprocessor
import edu.iot.phoneangle.ml.SensorConfig
import edu.iot.phoneangle.ml.SoftmaxClassifier
import org.json.JSONArray
import org.json.JSONObject

/*
 * Everything that leaves the phone is one of these two types. They can only hold model
 * weights, counts, and metrics - there is deliberately no field that could carry a Trial
 * or SensorSample. PrivacyGuard re-checks every serialized payload against an allowlist.
 *
 * FILE MAP:
 *   PayloadType   - the kinds of model payload (update / global / baseline)
 *   ModelPayload  - a model + metadata (what gets uploaded for training)
 *   ResultPayload - evaluation metrics (what gets uploaded after testing)
 *   PrivacyGuard  - allowlist check run on every outgoing JSON object
 *   PayloadCodec  - converts payload objects <-> JSON text
 *   Compat        - checks two models can be averaged together
 *
 * PAYLOAD FIELD CHECKLIST: to add a new field you must (1) add it to the data class,
 * (2) write it in PayloadCodec.toJson, (3) read it in PayloadCodec.modelFromJson (with a
 * default for old files), and (4) add its key name to the matching PrivacyGuard key set,
 * otherwise PrivacyGuard will reject the upload. Server code (fedavg_server.py) may need it too.
 */

/**
 * The role a [ModelPayload] plays. `enum class` = a fixed set of named choices.
 * Each has a text `id` that is what actually appears in the JSON ("update", "global", ...).
 */
enum class PayloadType(val id: String) {
    /** A client's round-local model for round N. */
    UPDATE("update"),

    /** The aggregated model for round N. */
    GLOBAL("global"),

    /** A client's independent local-only model (never warm-started from global). */
    BASELINE("baseline");

    companion object {
        /** Look up a type by its JSON text id; fails loudly on unknown text. */
        fun fromId(id: String): PayloadType =
            // `entries` = all enum values; `find { }` returns the first match or null; `?: error(...)` throws if null.
            entries.find { it.id == id } ?: error("Unknown payload type: $id")
    }
}

/**
 * A trained model plus metadata. This is the thing that is uploaded/downloaded for training.
 * `data class`: fields listed in the parentheses; fields with `= value` are optional on construction.
 */
data class ModelPayload(
    val type: PayloadType,
    /** Which phone made it ("global" for aggregates). */
    val clientId: String,
    /** Role name (e.g. data-distribution group); empty for global. */
    val clientRole: String,
    /** Federation round number this model belongs to. */
    val round: Int,
    /** Number of trials trained on. Used as the FedAvg weight when averaging. */
    val sampleCount: Int,
    /** Number of trials per pose id (counts only, no data). */
    val poseCounts: Map<String, Int>,
    /** Which sensors (accel/gyro/...) the model uses. All clients in a round must match. */
    val sensorConfig: SensorConfig,
    /** Version of the feature-extraction code; must match across clients. */
    val preprocessingVersion: Int = Preprocessor.VERSION,
    /** The actual weights (softmax classifier). */
    val model: SoftmaxClassifier,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    /** Client ids that were averaged to make a GLOBAL model (empty otherwise). */
    val contributors: List<String> = emptyList(),
    /** Held-out accuracy if known. `Float?` = may be null. */
    val testAccuracy: Float? = null,
)

/** Per-pose scores inside a [ResultPayload]. */
data class ClassScore(
    val pose: String,
    val accuracy: Float,
    val f1: Float,
    val support: Int,
)

/** Evaluation metrics for one model on one phone's held-out trials. */
data class ResultPayload(
    val clientId: String,
    val clientRole: String,
    /** "local_baseline", "round_local", "global", or "peer_baseline". */
    val modelKind: String,
    val round: Int,
    val sensorConfig: SensorConfig,
    /** How many held-out trials were scored. */
    val evalCount: Int,
    val accuracy: Float,
    val macroF1: Float,
    val perClass: List<ClassScore>,
    /** Pose names, in the same order as the rows/columns of [confusion]. */
    val classes: List<String>,
    /** Confusion matrix of counts: row = true pose, column = predicted pose. */
    val confusion: Array<IntArray>,
    val sessionTags: List<String> = emptyList(),
    val createdAtEpochMs: Long = System.currentTimeMillis(),
)

/**
 * Privacy allowlist. Every outgoing JSON object is checked: each key must be in the allowed set
 * and must not look like raw sensor data. If you add a payload field, add its key here too.
 */
object PrivacyGuard {
    // Keys allowed in a model JSON (ModelPayload). Includes keys written by ModelCodec.putModel
    // (featureDim, classes, bias, weights).
    val MODEL_KEYS = setOf(
        "schema", "type", "clientId", "clientRole", "round", "sampleCount", "poseCounts",
        "sensorConfig", "preprocessingVersion", "featureDim", "classes", "bias", "weights",
        "createdAtEpochMs", "contributors", "testAccuracy",
    )
    // Keys allowed in a results JSON (ResultPayload).
    val RESULT_KEYS = setOf(
        "schema", "type", "clientId", "clientRole", "modelKind", "round", "sensorConfig",
        "evalCount", "accuracy", "macroF1", "perClass", "classes", "confusion", "sessionTags",
        "createdAtEpochMs",
    )
    // Keys allowed inside each entry of "perClass".
    val PER_CLASS_KEYS = setOf("pose", "accuracy", "f1", "support")

    /** Keys that identify raw sensor data or recorded trials; never allowed in an upload. */
    val FORBIDDEN_KEYS = setOf(
        "samples", "sample", "trial", "trials", "timestampns",
        "accel", "gyro", "gravity", "rotationvector", "features", "examples",
    )

    /** Throws (IllegalArgumentException) if [obj] has any key outside [allowed] or any forbidden key. */
    fun check(obj: JSONObject, allowed: Set<String>) {
        val keys = obj.keys().asSequence().toList()
        val unexpected = keys.filter { it !in allowed }
        // `require(cond) { msg }` throws if cond is false.
        require(unexpected.isEmpty()) { "Payload has non-allowlisted keys: $unexpected" }
        // Compared in lowercase so "Accel" and "accel" are both caught.
        val forbidden = keys.filter { it.lowercase() in FORBIDDEN_KEYS }
        require(forbidden.isEmpty()) { "Payload has keys that look like raw sensor data: $forbidden" }
    }
}

/**
 * Converts payload objects to/from JSON. The JSON field names written here ARE the wire format;
 * the LAN server and the GitHub files both rely on them, so rename them with care.
 */
object PayloadCodec {
    /** Wire-format version number written into every upload. */
    const val SCHEMA = 1

    /** ModelPayload -> JSON (and privacy-checked before returning). */
    // `JSONObject().apply { ... }` creates an object, then runs the block on it; `put(k, v)` adds a field.
    fun toJson(p: ModelPayload): JSONObject = JSONObject().apply {
        put("schema", SCHEMA)
        put("type", p.type.id)
        put("clientId", p.clientId)
        put("clientRole", p.clientRole)
        put("round", p.round)
        put("sampleCount", p.sampleCount)
        // Map -> JSON object: for each (key, value) pair copy it into a new JSONObject.
        put("poseCounts", JSONObject().also { o -> p.poseCounts.forEach { (k, v) -> o.put(k, v) } })
        put("sensorConfig", p.sensorConfig.id)
        put("preprocessingVersion", p.preprocessingVersion)
        put("createdAtEpochMs", p.createdAtEpochMs)
        put("contributors", JSONArray(p.contributors))
        // Only written when not null (`?.let { }` runs only for non-null values).
        p.testAccuracy?.let { put("testAccuracy", it.toDouble()) }
        // Adds featureDim/classes/bias/weights from the model (see ml.ModelCodec).
        ModelCodec.run { putModel(p.model) }
        // Final safety net: throws if anything unexpected slipped in.
        PrivacyGuard.check(this, PrivacyGuard.MODEL_KEYS)
    }

    /** JSON -> ModelPayload. `optX(key, default)` returns the default if the key is missing (old files). */
    fun modelFromJson(obj: JSONObject): ModelPayload {
        val counts = buildMap {
            val c = obj.optJSONObject("poseCounts")
            c?.keys()?.forEach { k -> put(k, c.getInt(k)) }
        }
        return ModelPayload(
            type = PayloadType.fromId(obj.getString("type")),
            // getX(...) throws if the key is missing, so these fields are REQUIRED in the JSON.
            clientId = obj.getString("clientId"),
            clientRole = obj.optString("clientRole", ""),
            round = obj.getInt("round"),
            sampleCount = obj.getInt("sampleCount"),
            poseCounts = counts,
            sensorConfig = SensorConfig.fromId(obj.optString("sensorConfig", SensorConfig.ALL.id)),
            preprocessingVersion = obj.optInt("preprocessingVersion", 1),
            model = ModelCodec.modelFromJson(obj),
            createdAtEpochMs = obj.optLong("createdAtEpochMs", 0L),
            contributors = ModelCodec.stringList(obj.optJSONArray("contributors")),
            // testAccuracy may be absent or explicitly null in the JSON -> keep it null.
            testAccuracy = if (obj.has("testAccuracy") && !obj.isNull("testAccuracy")) {
                obj.getDouble("testAccuracy").toFloat()
            } else {
                null
            },
        )
    }

    /** ResultPayload -> JSON (privacy-checked, including each perClass entry). */
    fun toJson(r: ResultPayload): JSONObject = JSONObject().apply {
        put("schema", SCHEMA)
        put("type", "result")
        put("clientId", r.clientId)
        put("clientRole", r.clientRole)
        put("modelKind", r.modelKind)
        put("round", r.round)
        put("sensorConfig", r.sensorConfig.id)
        put("evalCount", r.evalCount)
        // JSON has only doubles, so Float values are converted with toDouble().
        put("accuracy", r.accuracy.toDouble())
        put("macroF1", r.macroF1.toDouble())
        put("classes", JSONArray(r.classes))
        put("sessionTags", JSONArray(r.sessionTags))
        put("createdAtEpochMs", r.createdAtEpochMs)
        put(
            "perClass",
            JSONArray().also { arr ->
                r.perClass.forEach { c ->
                    val o = JSONObject()
                        .put("pose", c.pose)
                        .put("accuracy", c.accuracy.toDouble())
                        .put("f1", c.f1.toDouble())
                        .put("support", c.support)
                    PrivacyGuard.check(o, PrivacyGuard.PER_CLASS_KEYS)
                    arr.put(o)
                }
            },
        )
        // Confusion matrix: one JSON array per row.
        put("confusion", JSONArray().also { rows -> r.confusion.forEach { row -> rows.put(JSONArray(row.toList())) } })
        PrivacyGuard.check(this, PrivacyGuard.RESULT_KEYS)
    }
}

/**
 * Updates in the same round must be mutually compatible or averaging is meaningless.
 * To require another property to match, add a `when` branch below.
 */
object Compat {
    /** Returns null if [other] can be averaged with [reference], otherwise a text reason why not. */
    fun problem(reference: ModelPayload, other: ModelPayload): String? = when {
        // `when { cond -> result ... else -> result }` = if / else-if chain that returns a value.
        reference.model.featureDim != other.model.featureDim ->
            "featureDim ${other.model.featureDim} != ${reference.model.featureDim}"
        reference.model.classes != other.model.classes -> "class list differs"
        reference.sensorConfig != other.sensorConfig ->
            "sensorConfig ${other.sensorConfig.id} != ${reference.sensorConfig.id}"
        reference.preprocessingVersion != other.preprocessingVersion ->
            "preprocessingVersion ${other.preprocessingVersion} != ${reference.preprocessingVersion}"
        else -> null
    }
}
