package edu.iot.phoneangle.federation

import org.json.JSONArray
import org.json.JSONObject

/**
 * Human-readable view of what leaves the phone on a federated upload.
 * Full weight matrices are summarized so the demo stays readable.
 */
object PayloadPreview {

    data class Shot(
        val title: String,
        val summary: String,
        val json: String,
    )

    fun forUpload(update: ModelPayload, baseline: ModelPayload?): List<Shot> = buildList {
        add(shot(update, "Round update (what FedAvg averages)"))
        if (baseline != null) {
            add(shot(baseline, "Local baseline (for Results comparison only)"))
        }
    }

    fun combinedText(shots: List<Shot>): String = buildString {
        appendLine("LEAVE THE PHONE: model weights + counts only.")
        appendLine("NEVER LEAVE: raw trials, accel/gyro samples, timestamps.")
        appendLine()
        shots.forEachIndexed { i, s ->
            if (i > 0) appendLine()
            appendLine("── ${s.title} ──")
            appendLine(s.summary)
            appendLine()
            appendLine(s.json)
        }
    }

    private fun shot(p: ModelPayload, title: String): Shot {
        val full = PayloadCodec.toJson(p)
        val weightRows = p.model.weights.size
        val weightCols = p.model.weights.firstOrNull()?.size ?: 0
        val poseLine = p.poseCounts.entries.joinToString(", ") { "${it.key}=${it.value}" }
            .ifBlank { "(none)" }
        val summary = buildString {
            appendLine("type: ${p.type.id}")
            appendLine("clientId: ${p.clientId}")
            appendLine("clientRole: ${p.clientRole}")
            appendLine("round: ${p.round}")
            appendLine("sampleCount: ${p.sampleCount}  (trial counts, not the trials)")
            appendLine("poseCounts: $poseLine")
            appendLine("sensorConfig: ${p.sensorConfig.id}")
            appendLine("featureDim: ${p.model.featureDim}")
            appendLine("classes: ${p.model.classes.joinToString { it.shortId }}")
            appendLine("weights: $weightRows × $weightCols floats  (softmax parameters)")
            appendLine("bias: ${p.model.bias.size} floats")
            p.testAccuracy?.let { appendLine("testAccuracy: ${"%.3f".format(it)}") }
        }.trimEnd()
        return Shot(title = title, summary = summary, json = prettyTruncated(full))
    }

    /** Pretty JSON with long float arrays shortened for on-screen demo. */
    private fun prettyTruncated(obj: JSONObject): String {
        val copy = JSONObject(obj.toString())
        truncateFloatArray(copy, "bias", keep = 4)
        truncateWeightMatrix(copy.optJSONArray("weights"), keepPerRow = 3)
        return copy.toString(2)
    }

    private fun truncateFloatArray(obj: JSONObject, key: String, keep: Int) {
        val arr = obj.optJSONArray(key) ?: return
        if (arr.length() <= keep + 1) return
        val short = JSONArray()
        for (i in 0 until keep) short.put(arr.get(i))
        short.put("… +${arr.length() - keep} more")
        obj.put(key, short)
    }

    private fun truncateWeightMatrix(weights: JSONArray?, keepPerRow: Int) {
        if (weights == null) return
        for (r in 0 until weights.length()) {
            val row = weights.optJSONArray(r) ?: continue
            if (row.length() <= keepPerRow + 1) continue
            val short = JSONArray()
            for (i in 0 until keepPerRow) short.put(row.get(i))
            short.put("… +${row.length() - keepPerRow} more")
            weights.put(r, short)
        }
    }
}
