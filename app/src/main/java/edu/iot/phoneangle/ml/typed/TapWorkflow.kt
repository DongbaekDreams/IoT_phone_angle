package edu.iot.phoneangle.ml.typed

import android.content.Context
import edu.iot.phoneangle.data.TrialTask
import edu.iot.phoneangle.store.LocalDatasetStore

/** Android glue for the extra-credit tap pipeline: counts, train + save, load. */
class TapWorkflow(context: Context) {
    private val app = context.applicationContext
    val dataset = LocalDatasetStore(context)
    val models = TapModelStore(context)
    val localOnly = TapModelStore(context, TapModelStore.LOCAL_ONLY_FILE_NAME)
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    data class Status(val perClass: Map<TypedLabel, Int>) {
        fun count(label: TypedLabel): Int = perClass[label] ?: 0
        val queries: Int get() = TypedLabel.SNIPPED.sumOf { count(it) }
        /** Need volume + class coverage so CV can pick thresholds without empty folds. */
        val ready: Boolean
            get() = queries >= MIN_QUERIES &&
                count(TypedLabel.GOOGLE) >= MIN_PER_TARGET &&
                count(TypedLabel.YAHOO) >= MIN_PER_TARGET &&
                count(TypedLabel.OTHER) >= MIN_OTHER
    }

    /** Label counts from trial headers only (no sample parsing). */
    fun status(): Status {
        val raw = dataset.countByLabel(TrialTask.TYPED_TAP)
        val per = TypedLabel.entries.associateWith { label ->
            raw.entries.sumOf { (k, n) -> if (TypedLabel.fromCollectLabel(k) == label) n else 0 }
        }
        return Status(per)
    }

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
        if (own != null) transport.putTypedModel(clientId, TypedFederation.shareable(own).toString())
        val all = transport.fetchTypedModels().mapNotNull { runCatching { org.json.JSONObject(it) }.getOrNull() }
        check(all.isNotEmpty()) { "No typed models shared yet — train on a phone first." }
        val averaged = TypedFederation.localize(TypedFederation.average(all), own)
        val trials = dataset.loadAll(TrialTask.TYPED_TAP)
        val global = if (trials.any { it.touches.isNotEmpty() }) {
            averaged.copy(report = TapTrainer.evaluateBundle(averaged, trials))
        } else {
            averaged
        }
        models.save(global)
        prefs.edit().putBoolean(KEY_HAS_FEDERATED, true).apply()
        val scored = global.report?.let {
            " · this phone score acc=${"%.0f".format(it.queryAccuracy * 100)}% F1=${"%.0f".format(it.queryMacroF1 * 100)}%"
        }.orEmpty()
        val cal = if (own == null) " (no local data: using the shared model as-is)." else " (kept this phone's own calibration)."
        return "Averaged ${all.size} phone(s), ${global.trainTaps} taps in total$cal$scored"
    }

    /** Re-score a saved federated model on this phone's trials if it still carries no/stale report. */
    fun ensureFederatedReport(active: TapModelBundle, local: TapModelBundle?): TapModelBundle {
        if (!hasFederatedDistinctFromLocal()) return active
        val localReport = local?.report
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
        private const val PREFS = "typed_workflow"
        private const val KEY_HAS_FEDERATED = "has_federated"

        /** Aim for ~40+ queries; docs show solid spotting nearer ~100. */
        const val MIN_QUERIES = 40
        /** With ~⅓ / ⅓ / ⅓ prompting, keep class floors even. */
        const val MIN_PER_TARGET = 12
        const val MIN_OTHER = 12
    }
}
