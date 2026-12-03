package edu.iot.phoneangle.federation

import org.json.JSONArray
import org.json.JSONObject

/**
 * Human-readable view of what leaves the phone on a federated upload.
 * Full weight matrices are summarized so the demo stays readable.
 *
 * This is DISPLAY ONLY: nothing here is sent over the network. The real upload JSON is built by
 * [PayloadCodec]; this file re-uses it and shortens long number arrays for the screen.
 *
 * SAFE EDIT POINTS: the text lines in `combinedText` and `shot`'s `summary`, the titles in
 * `forUpload`, and the `keep`/`keepPerRow` numbers in `prettyTruncated` (how many numbers to show).
 */
object PayloadPreview {

    /** One displayable block: a heading, a short key/value summary, and (shortened) JSON text. */
    data class Shot(
        val title: String,
        val summary: String,
        val json: String,
    )

    /** Builds the list of blocks shown for an upload: always the update, plus the baseline if present. */
    fun forUpload(update: ModelPayload, baseline: ModelPayload?): List<Shot> = buildList {
        // `buildList { add(...) }` makes a list by adding items inside the block.
        add(shot(update, "Round update (what FedAvg averages)"))
        // `baseline` is nullable (`?`), so we must check it is not null before using it.
        if (baseline != null) {
            add(shot(baseline, "Local baseline (shared for peer phones)"))
        }
    }

    /** Joins all blocks into one multi-line string for a single on-screen text box. */
    fun combinedText(shots: List<Shot>): String = buildString {
        // `buildString { appendLine(...) }` accumulates lines into one String.
        appendLine("LEAVE THE PHONE: model weights + counts only.")
        appendLine("NEVER LEAVE: raw trials, accel/gyro samples, timestamps.")
        appendLine()
        // forEachIndexed gives both the position `i` and the item `s`.
        shots.forEachIndexed { i, s ->
            if (i > 0) appendLine()
            appendLine("── ${s.title} ──")
            appendLine(s.summary)
            appendLine()
            appendLine(s.json)
        }
    }

    /** Turns one payload into a [Shot]: a readable summary plus truncated JSON. */
    private fun shot(p: ModelPayload, title: String): Shot {
        // The exact JSON that would be uploaded (this also runs the PrivacyGuard check).
        val full = PayloadCodec.toJson(p)
        // weights is a 2-D array: rows x columns. `?.` / `?:` guard against an empty matrix.
        val weightRows = p.model.weights.size
        val weightCols = p.model.weights.firstOrNull()?.size ?: 0
        // e.g. "pose_a=5, pose_b=7"; falls back to "(none)" if there are no counts.
        val poseLine = p.poseCounts.entries.joinToString(", ") { "${it.key}=${it.value}" }
            .ifBlank { "(none)" }
        // Summary lines shown above the JSON. Add/remove appendLine(...) lines to change what's displayed.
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
            // testAccuracy is nullable; this line is only added when a value exists. "%.3f" = 3 decimals.
            p.testAccuracy?.let { appendLine("testAccuracy: ${"%.3f".format(it)}") }
        }.trimEnd()
        return Shot(title = title, summary = summary, json = prettyTruncated(full))
    }

    /** Pretty JSON with long float arrays shortened for on-screen demo. */
    private fun prettyTruncated(obj: JSONObject): String {
        // Copy first so we never alter the real payload object.
        val copy = JSONObject(obj.toString())
        // Show only the first 4 bias values and first 3 values of each weight row.
        truncateFloatArray(copy, "bias", keep = 4)
        truncateWeightMatrix(copy.optJSONArray("weights"), keepPerRow = 3)
        // toString(2) = pretty-print with 2-space indent.
        return copy.toString(2)
    }

    /** Replaces a long JSON array under [key] with its first [keep] items + a "… +N more" marker. */
    private fun truncateFloatArray(obj: JSONObject, key: String, keep: Int) {
        // `?: return` = if the key is missing (null), stop the function early.
        val arr = obj.optJSONArray(key) ?: return
        if (arr.length() <= keep + 1) return
        val short = JSONArray()
        // `0 until keep` is a range 0..keep-1.
        for (i in 0 until keep) short.put(arr.get(i))
        short.put("… +${arr.length() - keep} more")
        obj.put(key, short)
    }

    /** Same idea as above, applied to every row of the weight matrix. */
    private fun truncateWeightMatrix(weights: JSONArray?, keepPerRow: Int) {
        if (weights == null) return
        for (r in 0 until weights.length()) {
            // `continue` skips to the next loop iteration.
            val row = weights.optJSONArray(r) ?: continue
            if (row.length() <= keepPerRow + 1) continue
            val short = JSONArray()
            for (i in 0 until keepPerRow) short.put(row.get(i))
            short.put("… +${row.length() - keepPerRow} more")
            weights.put(r, short)
        }
    }
}
