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
 */
class ExperimentStore(context: Context) {

    private val rootDir = File(context.filesDir, "experiments").also { it.mkdirs() }

    fun save(record: ExperimentRecord): File {
        val file = File(rootDir, "${record.id}.json")
        file.writeText(toJson(record).toString(2))
        return file
    }

    fun loadAll(): List<ExperimentRecord> =
        rootDir.listFiles { f -> f.extension == "json" }
            ?.mapNotNull { runCatching { fromJson(JSONObject(it.readText())) }.getOrNull() }
            ?.sortedByDescending { it.createdAtEpochMs }
            .orEmpty()

    fun deleteAll() {
        rootDir.listFiles()?.forEach { it.delete() }
    }

    private fun toJson(r: ExperimentRecord): JSONObject = JSONObject().apply {
        put("id", r.id)
        put("createdAtEpochMs", r.createdAtEpochMs)
        put("modelKind", r.modelKind)
        put("sensorConfig", r.sensorConfig.id)
        put("trainCount", r.trainCount)
        put("testCount", r.testCount)
        put("trainAccuracy", r.trainAccuracy.toDouble())
        put("testAccuracy", r.testAccuracy.toDouble())
        put("macroF1", r.macroF1.toDouble())
        put("supportedMacroF1", r.supportedMacroF1.toDouble())
        put("epochs", r.epochs)
        put("notes", r.notes)
        put("perClassSummary", r.perClassSummary)
        put("confusionText", r.confusionText)
        put("classes", JSONArray(r.classes))
        put(
            "confusion",
            JSONArray().also { rows ->
                r.confusion.forEach { row -> rows.put(JSONArray(row.toList())) }
            },
        )
    }

    private fun fromJson(obj: JSONObject): ExperimentRecord {
        val classes = buildList {
            val arr = obj.optJSONArray("classes")
            if (arr != null) for (i in 0 until arr.length()) add(arr.getString(i))
        }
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
            supportedMacroF1 = obj.optDouble("supportedMacroF1", obj.getDouble("macroF1")).toFloat(),
            epochs = obj.getInt("epochs"),
            notes = obj.optString("notes", ""),
            perClassSummary = obj.optString("perClassSummary", ""),
            confusionText = obj.optString("confusionText", ""),
            classes = classes,
            confusion = confusion,
        )
    }

    companion object {
        const val KIND_LOCAL = "local"
        const val KIND_GLOBAL = "global"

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
            perClassSummary = report.perClass.joinToString("\n") {
                "${it.pose.shortId}: F1=${"%.2f".format(it.f1)} holdout n=${it.support}"
            },
            confusionText = report.formatConfusion(),
            classes = report.classes.map { it.shortId },
            confusion = report.confusion.map { it.copyOf() }.toTypedArray(),
        )
    }
}

data class ExperimentRecord(
    val id: String,
    val createdAtEpochMs: Long,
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
    fun titleLine(): String {
        val whenStr = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(createdAtEpochMs))
        val kind = if (modelKind == ExperimentStore.KIND_GLOBAL) "fed" else "local"
        return "$whenStr · $kind · ${sensorConfig.displayName} · test=${"%.0f".format(testAccuracy * 100)}%"
    }
}
