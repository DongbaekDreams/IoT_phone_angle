package edu.iot.phoneangle.store

import android.content.Context
import edu.iot.phoneangle.data.ClientRole
import edu.iot.phoneangle.data.FloatArray3
import edu.iot.phoneangle.data.FloatArray4
import edu.iot.phoneangle.data.PhonePose
import edu.iot.phoneangle.data.SensorSample
import edu.iot.phoneangle.data.TouchLabel
import edu.iot.phoneangle.data.Trial
import edu.iot.phoneangle.data.TrialTask
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * On-device trial store. Raw samples never leave the phone.
 *
 * Storage: one JSON file per recorded [Trial] in `files/trials/<trialId>.json` (private app folder).
 * Each file begins with small metadata fields (id, label, task, clientRole, ...) and the big
 * `samples` array is written LAST. Several functions below exploit this by reading only the
 * first 1 KB of each file ([head]) and pulling fields out with regexes, which is much faster
 * than parsing every sensor sample.
 *
 * KOTLIN NOTES:
 *  - `class X(context: Context)`: constructor parameter; `context` is Android's app handle.
 *  - `?.` safe-call (skip if null), `?:` default-if-null, `continue` = next loop item.
 *  - `x.find(text)?.groupValues?.get(1)` = first regex capture group (the part in parentheses).
 *
 * SAFE EDIT POINTS: field names in `trialToJson` / `trialFromJson` (keep them in sync; if you
 * rename, the HEAD_* regexes at the bottom must match, and old files on the phone become unreadable).
 */
class LocalDatasetStore(context: Context) {

    // The folder; `.also { it.mkdirs() }` creates it if it doesn't exist yet.
    private val rootDir = File(context.filesDir, "trials").also { it.mkdirs() }

    /** Writes one trial to disk (overwrites same id) and returns the file. */
    fun save(trial: Trial): File {
        val file = File(rootDir, "${trial.id}.json")
        // toString(2) = pretty-printed JSON (2-space indent).
        file.writeText(trialToJson(trial).toString(2))
        return file
    }

    /**
     * Loads full trials (with samples), oldest first. Pass a [task] to load only that kind
     * (pose vs typed); null loads everything. Corrupt files are skipped silently.
     */
    fun loadAll(task: TrialTask? = null): List<Trial> {
        // Skip other tasks from the file header so large 200 Hz typed recordings are never parsed for pose work.
        // Filter step 1 (cheap): look at only the file header; keep file if task unknown or matching.
        return rootDir.listFiles { f ->
            f.extension == "json" && (task == null || HEAD_TASK.find(head(f))?.groupValues?.get(1).let { it == null || it == task.id })
        }
            // Step 2: fully parse each remaining file; `runCatching{}.getOrNull()` = null if parsing fails.
            ?.mapNotNull { file ->
                runCatching { trialFromJson(JSONObject(file.readText())) }.getOrNull()
            }
            ?.filter { task == null || it.task == task }
            ?.sortedBy { it.startedAtEpochMs }
            .orEmpty()
    }

    /**
     * Fast label/task counts without parsing sample arrays (trials store samples last).
     * Used by Home / Collect status so tab switches stay snappy.
     * @return map of label text -> number of trials with that label for [task]
     */
    fun countByLabel(task: TrialTask): Map<String, Int> {
        // linkedMapOf = mutable map that remembers insertion order.
        val counts = linkedMapOf<String, Int>()
        val files = rootDir.listFiles { f -> f.extension == "json" } ?: return emptyMap()
        for (file in files) {
            val head = head(file)
            val taskId = HEAD_TASK.find(head)?.groupValues?.getOrNull(1) ?: continue
            if (taskId != task.id) continue
            val label = HEAD_LABEL.find(head)?.groupValues?.getOrNull(1) ?: continue
            counts[label] = (counts[label] ?: 0) + 1
        }
        return counts
    }

    /**
     * Counts pose trials per [PhonePose] (every pose is present, with 0 if none).
     * When [clientRole] is given, only trials recorded under that role are counted.
     */
    fun countByPose(clientRole: ClientRole? = null): Map<PhonePose, Int> {
        // Start every pose at 0, as a mutable map we can update.
        val counts = PhonePose.entries.associateWith { 0 }.toMutableMap()
        val files = rootDir.listFiles { f -> f.extension == "json" } ?: return counts
        for (file in files) {
            val head = head(file)
            val taskId = HEAD_TASK.find(head)?.groupValues?.getOrNull(1) ?: continue
            if (taskId != TrialTask.POSE.id) continue
            if (clientRole != null) {
                val role = HEAD_ROLE.find(head)?.groupValues?.getOrNull(1) ?: continue
                if (role != clientRole.name) continue
            }
            val label = HEAD_LABEL.find(head)?.groupValues?.getOrNull(1) ?: continue
            val pose = PhonePose.fromShortId(label) ?: continue
            counts[pose] = (counts[pose] ?: 0) + 1
        }
        return counts
    }

    /** Distinct non-empty session tags among pose trials, sorted. */
    fun sessionTags(task: TrialTask = TrialTask.POSE): List<String> =
        loadAll(task).map { it.sessionTag }.filter { it.isNotBlank() }.distinct().sorted()

    /** First KB of a trial file (metadata is written before the sample array). */
    private fun head(file: File): String = runCatching {
        // `.use { }` closes the file automatically afterwards.
        file.inputStream().use { ins ->
            val buf = ByteArray(1024)
            val n = ins.read(buf)
            if (n <= 0) "" else String(buf, 0, n)
        }
    }.getOrDefault("") // if reading fails, treat as an empty header

    /** Deletes every stored trial file. */
    fun deleteAll() {
        rootDir.listFiles()?.forEach { it.delete() }
    }

    /**
     * Delete pose trials for [pose]. When [clientRole] is set, only that role's files go;
     * otherwise every role on this device for that pose is removed.
     * @return number of trial files deleted
     */
    fun deletePoseTrials(pose: PhonePose, clientRole: ClientRole? = null): Int {
        val files = rootDir.listFiles { f -> f.extension == "json" } ?: return 0
        var removed = 0
        for (file in files) {
            val head = head(file)
            val taskId = HEAD_TASK.find(head)?.groupValues?.getOrNull(1) ?: continue
            if (taskId != TrialTask.POSE.id) continue
            val label = HEAD_LABEL.find(head)?.groupValues?.getOrNull(1) ?: continue
            if (label != pose.shortId) continue
            if (clientRole != null) {
                val role = HEAD_ROLE.find(head)?.groupValues?.getOrNull(1) ?: continue
                if (role != clientRole.name) continue
            }
            if (file.delete()) removed++
        }
        return removed
    }

    /**
     * Trial -> JSON. Metadata first, `touches` (typed task only) next, `samples` LAST
     * (the head-reading functions above depend on that order).
     * `JSONObject().apply { put(key, value) }` builds a JSON object field by field.
     */
    private fun trialToJson(trial: Trial): JSONObject = JSONObject().apply {
        put("id", trial.id)
        put("label", trial.label)
        put("task", trial.task.id)
        put("clientRole", trial.clientRole.name)
        put("startedAtEpochMs", trial.startedAtEpochMs)
        put("endedAtEpochMs", trial.endedAtEpochMs)
        put("notes", trial.notes)
        put("sessionTag", trial.sessionTag)
        // Touch events are only written when there are some (typing recordings).
        if (trial.touches.isNotEmpty()) {
            put("touches", JSONArray().also { arr ->
                trial.touches.forEach { t ->
                    arr.put(JSONObject().apply {
                        put("t", t.timestampNs)
                        // Float -> Double because JSON numbers are doubles.
                        put("x", t.x.toDouble())
                        put("y", t.y.toDouble())
                        put("key", t.key)
                    })
                }
            })
        }
        // Sensor samples go last: they are the bulk of the file.
        put("samples", JSONArray().also { arr ->
            trial.samples.forEach { sample -> arr.put(sampleToJson(sample)) }
        })
    }

    /** One sensor reading -> JSON. Each sensor is optional (`?.let { }` writes it only if present). */
    private fun sampleToJson(sample: SensorSample): JSONObject = JSONObject().apply {
        put("timestampNs", sample.timestampNs)
        sample.accel?.let { put("accel", JSONArray(it.toList())) }
        sample.gyro?.let { put("gyro", JSONArray(it.toList())) }
        sample.gravity?.let { put("gravity", JSONArray(it.toList())) }
        sample.rotationVector?.let { put("rotationVector", JSONArray(it.toList())) }
    }

    /**
     * JSON -> Trial. `getX(key)` throws if the key is missing (field required);
     * `optX(key, default)` returns the default (used for fields added in later app versions).
     */
    private fun trialFromJson(obj: JSONObject): Trial = Trial(
        id = obj.getString("id"),
        label = obj.getString("label"),
        task = TrialTask.fromId(obj.getString("task")),
        clientRole = ClientRole.valueOf(obj.getString("clientRole")),
        startedAtEpochMs = obj.getLong("startedAtEpochMs"),
        endedAtEpochMs = obj.getLong("endedAtEpochMs"),
        samples = obj.getJSONArray("samples").let { arr ->
            buildList {
                for (i in 0 until arr.length()) {
                    add(sampleFromJson(arr.getJSONObject(i)))
                }
            }
        },
        notes = obj.optString("notes", ""),
        sessionTag = obj.optString("sessionTag", ""),
        // Older files have no "touches": `?.let` only runs if present, `.orEmpty()` gives an empty list otherwise.
        touches = obj.optJSONArray("touches")?.let { arr ->
            List(arr.length()) { i ->
                val t = arr.getJSONObject(i)
                TouchLabel(
                    timestampNs = t.getLong("t"),
                    x = t.getDouble("x").toFloat(),
                    y = t.getDouble("y").toFloat(),
                    key = t.getString("key"),
                )
            }
        }.orEmpty(),
    )

    // `companion object` = static-like members shared by the class.
    companion object {
        // Regexes that grab a JSON string value from the file header, e.g. "task": "pose".
        // Group 1 (the part in parentheses) is the value. If you rename a JSON field in
        // trialToJson, update the matching regex here.
        private val HEAD_TASK = Regex("\"task\"\\s*:\\s*\"([^\"]+)\"")
        private val HEAD_LABEL = Regex("\"label\"\\s*:\\s*\"([^\"]+)\"")
        private val HEAD_ROLE = Regex("\"clientRole\"\\s*:\\s*\"([^\"]+)\"")
    }

    /**
     * JSON -> one sensor reading. accel/gyro/gravity are 3 numbers (x,y,z); rotationVector is 4
     * (the 4th defaults to 0 if absent). Missing sensors stay null.
     */
    private fun sampleFromJson(obj: JSONObject): SensorSample = SensorSample(
        timestampNs = obj.getLong("timestampNs"),
        accel = obj.optJSONArray("accel")?.let { FloatArray3(it.getDouble(0).toFloat(), it.getDouble(1).toFloat(), it.getDouble(2).toFloat()) },
        gyro = obj.optJSONArray("gyro")?.let { FloatArray3(it.getDouble(0).toFloat(), it.getDouble(1).toFloat(), it.getDouble(2).toFloat()) },
        gravity = obj.optJSONArray("gravity")?.let { FloatArray3(it.getDouble(0).toFloat(), it.getDouble(1).toFloat(), it.getDouble(2).toFloat()) },
        rotationVector = obj.optJSONArray("rotationVector")?.let {
            FloatArray4(
                it.getDouble(0).toFloat(),
                it.getDouble(1).toFloat(),
                it.getDouble(2).toFloat(),
                if (it.length() > 3) it.getDouble(3).toFloat() else 0f,
            )
        },
    )
}
