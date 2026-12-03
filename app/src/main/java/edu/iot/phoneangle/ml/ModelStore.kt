package edu.iot.phoneangle.ml

import android.content.Context
import org.json.JSONObject
import java.io.File

// =====================================================================================
// FILE OVERVIEW (ModelStore.kt)
// -------------------------------------------------------------------------------------
// Saves and loads trained models as JSON files in the app's private storage on the phone.
// There are several named "slots" (files) so different kinds of models never overwrite
// each other. Also defines PoseModelBundle: a model plus its metadata.
// =====================================================================================

/**
 * Where a saved model lives. Slots are kept strictly separate so local-only baselines
 * are never contaminated by the federated global model.
 *
 * Kotlin: an `enum class` is a fixed set of named constants. Here each constant carries
 * two values: the file name on disk and a human-friendly label for the UI.
 */
enum class ModelSlot(val fileName: String, val label: String) {
    /** Trained only on this phone's data, from scratch. Never touches the global model. */
    LOCAL_BASELINE("local_pose_model.json", "Local baseline"),

    /** Warm-started from the global model, trained on local data, uploaded as a round update. */
    ROUND_LOCAL("round_local_pose_model.json", "Round-local update"),

    /** Latest aggregated global model pulled from the transport. */
    GLOBAL("global_pose_model.json", "Federated global"),

    /** The other client's baseline, pulled from the transport (for comparison only). */
    PEER_BASELINE("peer_baseline_pose_model.json", "Peer baseline"),
}

/**
 * Persists local/global model weights + preprocessing metadata on-device.
 *
 * @param context Android `Context` (gives access to the app's private files folder).
 *   Not stored as a field because it has no `val`/`var`; used only during construction.
 */
class ModelStore(context: Context) {

    /**
     * Folder `<app files dir>/models`. `.also { it.mkdirs() }` creates the folder if it
     * doesn't exist yet, then keeps the File object as the value.
     */
    private val rootDir = File(context.filesDir, "models").also { it.mkdirs() }

    /** Writes [bundle] to the file for [slot], as indented (pretty) JSON, replacing any old file. */
    fun save(slot: ModelSlot, bundle: PoseModelBundle) {
        File(rootDir, slot.fileName).writeText(ModelCodec.bundleToJson(bundle).toString(2))
    }

    /**
     * Reads the model saved in [slot].
     *
     * @return the bundle, or null if no file exists or the file can't be parsed. An
     *   unreadable file is deleted automatically.
     */
    fun load(slot: ModelSlot): PoseModelBundle? {
        val file = File(rootDir, slot.fileName)
        if (!file.exists()) return null
        // runCatching { } runs the code and captures any exception instead of crashing;
        // getOrNull() then gives the result, or null if an error occurred.
        val bundle = runCatching { ModelCodec.bundleFromJson(JSONObject(file.readText())) }.getOrNull()
        if (bundle == null) {
            // Corrupt / incompatible file — drop it so Model/Results tabs can open cleanly.
            file.delete()
        }
        return bundle
    }

    /** True if a valid model is stored in [slot]. (Note: this fully loads it to check.) */
    fun has(slot: ModelSlot): Boolean = load(slot) != null

    /** Deletes the saved file for [slot] (no error if absent). */
    fun delete(slot: ModelSlot) {
        File(rootDir, slot.fileName).delete()
    }

    /** Deletes every saved model in every slot. `entries` lists all enum values. */
    fun clearAll() {
        ModelSlot.entries.forEach { delete(it) }
    }
}

/**
 * A trained model bundled with the information about how it was made.
 * (`data class` = simple data holder; Kotlin auto-generates equals/toString/copy.)
 *
 * @property version format version of this bundle.
 * @property sensorConfig which sensors the model was trained with (must be used at prediction time too).
 * @property model the actual classifier (weights).
 * @property trainedAtEpochMs when it was trained, in milliseconds since 1970-01-01 (Unix time).
 * @property trainAccuracy accuracy (0..1) on the training data.
 * @property trainSampleCount how many training examples were used (also the FedAvg weight).
 * @property testAccuracy accuracy (0..1) on held-out data; null if there was no test data.
 * @property epochs number of training epochs run.
 */
data class PoseModelBundle(
    val version: Int = 1,
    val sensorConfig: SensorConfig,
    val model: SoftmaxClassifier,
    val trainedAtEpochMs: Long,
    val trainAccuracy: Float,
    val trainSampleCount: Int,
    val testAccuracy: Float? = null,
    val epochs: Int = 0,
    /** Federated round this model belongs to (0 = local-only baseline). */
    val round: Int = 0,
    /** Client that produced this model (peer baseline / global contributors use this). */
    val sourceClientId: String = "",
    /** Ids of the clients whose updates were averaged into this model (for global models). */
    val contributors: List<String> = emptyList(),
)
