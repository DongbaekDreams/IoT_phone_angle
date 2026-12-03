package edu.iot.phoneangle.ml.typed

import android.content.Context
import edu.iot.phoneangle.data.TrialTask
import edu.iot.phoneangle.store.LocalDatasetStore

// ---------------------------------------------------------------------------------------------
// BEGINNER NOTES
//  - `class X(context: Context)` : a class whose constructor takes a `context` (Android's handle
//    to the app: files, settings, etc.).
//  - `val` = value that is assigned once; `var` = variable that can change.
//  - `Type?` = may be null. `a ?: b` = "use a, but if it is null use b". `a?.b` = "only if a not null".
//  - `"text ${expr}"` = string template: the expression is inserted into the text.
//  - `data class` = simple record of fields; `.copy(field = x)` makes a changed duplicate.
// ---------------------------------------------------------------------------------------------

/**
 * Android glue for the extra-credit tap pipeline: counts, train + save, load.
 *
 * PLAIN ENGLISH: this is the "controller" the app screens call to (1) see how much data has been
 * collected, (2) train the model from that data, (3) share/average models with other phones
 * (federated learning), and (4) re-score a shared model on this phone's data.
 */
class TapWorkflow(context: Context) {
    // Application-wide context (safe to keep around; will not leak a screen).
    private val app = context.applicationContext
    /** Recorded typing trials stored on this phone. */
    val dataset = LocalDatasetStore(context)
    /** The ACTIVE model (could be this phone's own, or the shared/averaged one). */
    val models = TapModelStore(context)
    /** This phone's own trained model, kept separately so it can be shared. */
    val localOnly = TapModelStore(context, TapModelStore.LOCAL_ONLY_FILE_NAME)
    // Small key/value settings file (used here to remember whether a federated model is active).
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** How many recorded queries exist for each [TypedLabel]. */
    data class Status(val perClass: Map<TypedLabel, Int>) {
        /** Count for one label (0 if none). */
        fun count(label: TypedLabel): Int = perClass[label] ?: 0
        /** Total queries across google/yahoo/other. */
        val queries: Int get() = TypedLabel.SNIPPED.sumOf { count(it) }
        /** Need volume + class coverage so CV can pick thresholds without empty folds. */
        // `get() = ...` makes `ready` a computed property: re-evaluated each time it is read.
        // The minimums are the constants (MIN_QUERIES etc.) in the companion object below.
        val ready: Boolean
            get() = queries >= MIN_QUERIES &&
                count(TypedLabel.GOOGLE) >= MIN_PER_TARGET &&
                count(TypedLabel.YAHOO) >= MIN_PER_TARGET &&
                count(TypedLabel.OTHER) >= MIN_OTHER
    }

    /** Label counts from trial headers only (no sample parsing). */
    fun status(): Status {
        val raw = dataset.countByLabel(TrialTask.TYPED_TAP)
        // For each TypedLabel, add up the raw label counts that map to it (e.g. "google.com" -> GOOGLE).
        val per = TypedLabel.entries.associateWith { label ->
            raw.entries.sumOf { (k, n) -> if (TypedLabel.fromCollectLabel(k) == label) n else 0 }
        }
        return Status(per)
    }

    /**
     * Train a new model from all saved typing trials. If [save] is true the result is written to
     * disk as both the active and the local-only model. Returns the trained model.
     * (Slow: call from a background thread, not the screen/UI thread.)
     */
    fun train(save: Boolean = true): TapModelBundle {
        val bundle = TapTrainer.train(dataset.loadAll(TrialTask.TYPED_TAP))
        if (save) {
            models.save(bundle)
            localOnly.save(bundle)
            // Active model is local again until the next share-and-average.
            prefs.edit().putBoolean(KEY_HAS_FEDERATED, false).apply()
        }
        return bundle
    }

    /**
     * Share this phone's own model (weights only), average every phone's (FedAvg, weighted by
     * training taps), keep this phone's scaling / calibration / thresholds, and make that the
     * active model. Blocking — call off the UI thread. Returns a one-line summary.
     */
    fun federate(transport: edu.iot.phoneangle.federation.FederationTransport, clientId: String): String {
        // First sync on a phone trained before federation existed: its active model is still its own.
        val own = localOnly.load() ?: models.load()?.also { localOnly.save(it) }
        // Upload our model (only allow-listed, privacy-checked fields - see TypedFederation).
        if (own != null) transport.putTypedModel(clientId, TypedFederation.shareable(own).toString())
        // Download everyone's models, ignoring any that fail to parse as JSON.
        val all = transport.fetchTypedModels().mapNotNull { runCatching { org.json.JSONObject(it) }.getOrNull() }
        check(all.isNotEmpty()) { "No typed models shared yet — train on a phone first." }
        // Average them, then put this phone's own calibration back on top.
        val averaged = TypedFederation.localize(TypedFederation.average(all), own)
        val trials = dataset.loadAll(TrialTask.TYPED_TAP)
        // If we have local recordings, score the averaged model on them to produce a report.
        val global = if (trials.any { it.touches.isNotEmpty() }) {
            averaged.copy(report = TapTrainer.evaluateBundle(averaged, trials))
        } else {
            averaged
        }
        models.save(global)
        prefs.edit().putBoolean(KEY_HAS_FEDERATED, true).apply()
        // Build the human-readable summary text returned to the screen.
        val scored = global.report?.let {
            " · this phone score acc=${"%.0f".format(it.queryAccuracy * 100)}% F1=${"%.0f".format(it.queryMacroF1 * 100)}%"
        }.orEmpty()
        val cal = if (own == null) " (no local data: using the shared model as-is)." else " (kept this phone's own calibration)."
        return "Averaged ${all.size} phone(s), ${global.trainTaps} taps in total$cal$scored"
    }

    /** Re-score a saved federated model on this phone's trials if it still carries no/stale report. */
    fun ensureFederatedReport(active: TapModelBundle, local: TapModelBundle?): TapModelBundle {
        // Nothing to do unless the active model really is a federated one.
        if (!hasFederatedDistinctFromLocal()) return active
        val localReport = local?.report
        // Detect the case where the "federated" report is just a copy of the local one (stale).
        val sameAsLocal = localReport != null && active.report != null &&
            active.report.testQueries == localReport.testQueries &&
            active.report.queryMacroF1 == localReport.queryMacroF1 &&
            active.report.queryAccuracy == localReport.queryAccuracy
        if (active.report != null && active.report.cvFolds == 0 && !sameAsLocal) return active
        val trials = dataset.loadAll(TrialTask.TYPED_TAP)
        if (trials.none { it.touches.isNotEmpty() }) return active
        val scored = active.copy(report = TapTrainer.evaluateBundle(active, trials))
        models.save(scored)
        return scored
    }

    /**
     * True when Share & average has produced an active model distinct from this phone's last
     * local train (pref flag and/or file fingerprint).
     */
    fun hasFederatedDistinctFromLocal(): Boolean {
        if (prefs.getBoolean(KEY_HAS_FEDERATED, false) && models.has() && localOnly.has()) return true
        val local = localOnly.load() ?: return false
        val active = models.load() ?: return false
        return active.trainedAtEpochMs != local.trainedAtEpochMs || active.trainTaps != local.trainTaps
    }

    companion object {
        // Names used for the settings file and its single flag.
        private const val PREFS = "typed_workflow"
        private const val KEY_HAS_FEDERATED = "has_federated"

        // SAFE TO EDIT: minimum amounts of recorded data before "Train" is allowed (see Status.ready).
        /** Aim for ~40+ queries; docs show solid spotting nearer ~100. */
        const val MIN_QUERIES = 40
        /** With ~⅓ / ⅓ / ⅓ prompting, keep class floors even. */
        const val MIN_PER_TARGET = 12
        const val MIN_OTHER = 12
    }
}
