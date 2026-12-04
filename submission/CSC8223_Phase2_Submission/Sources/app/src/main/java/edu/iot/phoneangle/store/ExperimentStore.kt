package edu.iot.phoneangle.store

import android.content.Context
import edu.iot.phoneangle.ml.EvaluationReport
import edu.iot.phoneangle.ml.SensorConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Saves repeatable local experiment metadata (ablations, metrics, confusion matrices).
 *
 * Storage: one JSON file per experiment in the app's private folder `files/experiments/`,
 * named `<id>.json`. These stay on the phone (they hold metrics, not sensor data).
 *
 * KOTLIN NOTE: `class ExperimentStore(context: Context)` has a constructor parameter. `context`
 * is Android's handle to the app (used to find its private folder). `private val` = a field only
 * this class can see.
 *
 * SAFE EDIT POINTS: to add a saved field, add it to [ExperimentRecord] (bottom of file), to
 * `toJson`, to `fromJson` (use `optX(key, default)` so old files still load), and to `fromEval`.
 */
class ExperimentStore(context: Context) {

    // The folder; `.also { it.mkdirs() }` creates it if missing, then keeps the File object.
    private val rootDir = File(context.filesDir, "experiments").also { it.mkdirs() }

    /** Writes one record to disk (overwriting a file with the same id) and returns the file. */
    fun save(record: ExperimentRecord): File {
        val file = File(rootDir, "${record.id}.json")
        // toString(2) = pretty JSON with 2-space indent.
        file.writeText(toJson(record).toString(2))
        return file
    }

    /** Loads all saved records, newest first. Unreadable/corrupt files are silently skipped. */
    fun loadAll(): List<ExperimentRecord> =
        // The lambda after listFiles filters to *.json. `?.` skips everything if listing returned null.
        rootDir.listFiles { f -> f.extension == "json" }
            // runCatching{}.getOrNull() = "try to parse; if it throws, give null" and mapNotNull drops nulls.
            ?.mapNotNull { runCatching { fromJson(JSONObject(it.readText())) }.getOrNull() }
            ?.sortedByDescending { it.createdAtEpochMs }
            // `.orEmpty()` turns a null list into an empty list.
            .orEmpty()

    /** Deletes every experiment file. */
    fun deleteAll() {
        rootDir.listFiles()?.forEach { it.delete() }
    }

    /** Record -> JSON. Key names here must match `fromJson` below. */
    private fun toJson(r: ExperimentRecord): JSONObject = JSONObject().apply {
        put("id", r.id)
        put("createdAtEpochMs", r.createdAtEpochMs)
        put("modelKind", r.modelKind)
        put("sensorConfig", r.sensorConfig.id)
        put("trainCount", r.trainCount)
        put("testCount", r.testCount)
        // JSON numbers are doubles, so Float is converted with toDouble().
        put("trainAccuracy", r.trainAccuracy.toDouble())
        put("testAccuracy", r.testAccuracy.toDouble())
        put("macroF1", r.macroF1.toDouble())
        put("supportedMacroF1", r.supportedMacroF1.toDouble())
        put("epochs", r.epochs)
        put("notes", r.notes)
        put("perClassSummary", r.perClassSummary)
        put("confusionText", r.confusionText)
        put("classes", JSONArray(r.classes))
        // Confusion matrix saved as an array of row arrays.
        put(
            "confusion",
            JSONArray().also { rows ->
                r.confusion.forEach { row -> rows.put(JSONArray(row.toList())) }
            },
        )
    }

    /** JSON -> Record. `getX` throws if the key is missing (field required); `optX` uses a default. */
    private fun fromJson(obj: JSONObject): ExperimentRecord {
        // Read the "classes" string array (if present) into a Kotlin list.
        val classes = buildList {
            val arr = obj.optJSONArray("classes")
            if (arr != null) for (i in 0 until arr.length()) add(arr.getString(i))
        }
        // Rebuild the 2-D confusion matrix; empty if absent.
        val confusionArr = obj.optJSONArray("confusion")
        val confusion = if (confusionArr != null && confusionArr.length() > 0) {
            Array(confusionArr.length()) { r ->
                val row = confusionArr.getJSONArray(r)
                IntArray(row.length()) { c -> row.getInt(c) }
            }
        } else {
            emptyArray()
        }
        return ExperimentRecord(
            id = obj.getString("id"),
            createdAtEpochMs = obj.getLong("createdAtEpochMs"),
            modelKind = obj.optString("modelKind", KIND_LOCAL),
            sensorConfig = SensorConfig.fromId(obj.getString("sensorConfig")),
            trainCount = obj.getInt("trainCount"),
            testCount = obj.getInt("testCount"),
            trainAccuracy = obj.getDouble("trainAccuracy").toFloat(),
            testAccuracy = obj.getDouble("testAccuracy").toFloat(),
            macroF1 = obj.getDouble("macroF1").toFloat(),
            // Older files lack supportedMacroF1: fall back to macroF1.
            supportedMacroF1 = obj.optDouble("supportedMacroF1", obj.getDouble("macroF1")).toFloat(),
            epochs = obj.getInt("epochs"),
            notes = obj.optString("notes", ""),
            perClassSummary = obj.optString("perClassSummary", ""),
            confusionText = obj.optString("confusionText", ""),
            classes = classes,
            confusion = confusion,
        )
    }

    // `companion object` = static-like members: ExperimentStore.KIND_LOCAL, ExperimentStore.fromEval(...)
    companion object {
        // `const val` = compile-time constant. Values stored in the file's "modelKind" field.
        const val KIND_LOCAL = "local"
        const val KIND_GLOBAL = "global"

        /**
         * Builds a new [ExperimentRecord] from a finished evaluation. Assigns a fresh random id
         * and the current time. Parameters with `= value` are optional.
         */
        fun fromEval(
            sensorConfig: SensorConfig,
            trainCount: Int,
            testCount: Int,
            trainAccuracy: Float,
            report: EvaluationReport,
            epochs: Int,
            modelKind: String = KIND_LOCAL,
            notes: String = "",
        ): ExperimentRecord = ExperimentRecord(
            id = UUID.randomUUID().toString(),
            createdAtEpochMs = System.currentTimeMillis(),
            modelKind = modelKind,
            sensorConfig = sensorConfig,
            trainCount = trainCount,
            testCount = testCount,
            trainAccuracy = trainAccuracy,
            testAccuracy = report.accuracy,
            macroF1 = report.macroF1,
            supportedMacroF1 = report.supportedMacroF1,
            epochs = epochs,
            notes = notes,
            // One line per pose, e.g. "pose: F1=0.85 holdout n=12". "%.2f" = 2 decimal places.
            perClassSummary = report.perClass.joinToString("\n") {
                "${it.pose.shortId}: F1=${"%.2f".format(it.f1)} holdout n=${it.support}"
            },
            confusionText = report.formatConfusion(),
            classes = report.classes.map { it.shortId },
            // Deep copy each row so later changes to the report can't alter this record.
            confusion = report.confusion.map { it.copyOf() }.toTypedArray(),
        )
    }
}

/**
 * One saved experiment. `data class` = plain record; fields with `= value` are optional
 * when constructing.
 */
data class ExperimentRecord(
    /** Unique id (also the file name). */
    val id: String,
    val createdAtEpochMs: Long,
    /** [ExperimentStore.KIND_LOCAL] or [ExperimentStore.KIND_GLOBAL]. */
    val modelKind: String = ExperimentStore.KIND_LOCAL,
    val sensorConfig: SensorConfig,
    val trainCount: Int,
    val testCount: Int,
    val trainAccuracy: Float,
    val testAccuracy: Float,
    val macroF1: Float,
    val supportedMacroF1: Float = macroF1,
    val epochs: Int,
    val notes: String = "",
    val perClassSummary: String = "",
    val confusionText: String = "",
    val classes: List<String> = emptyList(),
    val confusion: Array<IntArray> = emptyArray(),
) {
    /** One-line label for lists in the UI, e.g. "12-02 21:30 · fed · All sensors · test=87%". */
    fun titleLine(): String {
        val whenStr = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(createdAtEpochMs))
        val kind = if (modelKind == ExperimentStore.KIND_GLOBAL) "fed" else "local"
        return "$whenStr · $kind · ${sensorConfig.displayName} · test=${"%.0f".format(testAccuracy * 100)}%"
    }
}
