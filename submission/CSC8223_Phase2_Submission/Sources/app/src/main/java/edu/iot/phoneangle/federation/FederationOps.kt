package edu.iot.phoneangle.federation

import android.content.Context
import edu.iot.phoneangle.ProjectSettings
import edu.iot.phoneangle.ml.EvaluationReport
import edu.iot.phoneangle.ml.ModelSlot
import edu.iot.phoneangle.ml.PoseModelBundle
import edu.iot.phoneangle.ml.PoseWorkflow

/**
 * The federation round, step by step. Everything here is blocking; call from a background thread.
 *
 *  1. [trainFromGlobal]   pull newest global (if any), warm-start, train on local data
 *  2. [sendUpdate]        upload the round-local weights (+ this phone's baseline)
 *  3. [getGlobal]         pull the aggregated model, or [aggregate] it first if every update is in
 *
 * [runMyTurn] chains all of these into the single "one button" flow.
 *
 * KOTLIN NOTES:
 *  - `class FederationOps(context: Context)`: `context` is Android's app handle, passed to helpers.
 *  - `val x get() = ...` is a property computed each time it's read (no stored value).
 *  - `T?` can be null; `?.` skips if null; `?:` supplies a fallback; `?: throw ...` fails if null.
 *  - Functions that talk to the network may throw [TransportException]; the UI shows its message.
 *
 * SAFE EDIT POINTS: user-facing message strings; `MIN_CLIENTS_TO_AGGREGATE`, `TURN_POLL_MS`,
 * `TURN_WAIT_MS` in the companion object at the bottom of the class's top section; the
 * `kinds` list in [publishResults]; fields in [toPayload]/[fromPayload]/[resultPayload].
 */
class FederationOps(context: Context) {

    // Saved settings (client id, role, transport choice, GitHub token, ...).
    val settings = ProjectSettings(context)
    // Does the local ML work (training/evaluation) and owns the on-device data.
    val workflow = PoseWorkflow(context)
    // Shortcut to the saved-model store: `get() =` re-reads workflow.models each time.
    private val models get() = workflow.models

    /** Builds the transport (LAN server or GitHub) that the user picked on the Sync tab. */
    fun transport(): FederationTransport = FederationTransport.create(settings)

    /** Local view of the federation, for display. */
    // `?.round ?: 0` = this phone's global-model round, or 0 if it has no global model yet.
    fun localGlobalRound(): Int = models.load(ModelSlot.GLOBAL)?.round ?: 0

    // --- step 1 ------------------------------------------------------------------------

    /**
     * Step 1: fetch the newest global model if the remote has one we lack, then train locally
     * starting from it (warm start). Result is saved in the ROUND_LOCAL slot by the workflow.
     */
    fun trainFromGlobal(t: FederationTransport): PoseWorkflow.TrainOutcome {
        val status = t.status()
        syncGlobalIfNewer(t, status)
        val global = models.load(ModelSlot.GLOBAL)
        return workflow.trainRoundLocal(global, PoseWorkflow.DEFAULT_SENSOR_CONFIG)
    }

    // --- step 2 ------------------------------------------------------------------------

    /**
     * What an upload produced. `val preview` is a computed property: on-screen demo text of
     * exactly what left the phone.
     */
    data class SendResult(
        val summary: String,
        val update: ModelPayload,
        val baseline: ModelPayload?,
    ) {
        val preview: String get() = PayloadPreview.combinedText(PayloadPreview.forUpload(update, baseline))
    }

    /** @return what was uploaded (for the activity log + on-screen payload demo). */
    fun sendUpdate(t: FederationTransport): SendResult {
        // `?: throw ...` = if there is no round-local model, stop with this error.
        val local = models.load(ModelSlot.ROUND_LOCAL)
            ?: throw TransportException("Nothing to send yet. Run step 1 first.")
        val status = t.status()
        // Guard: our model must be for the round the federation is currently collecting.
        if (local.round != status.pendingRound) {
            throw TransportException(
                "Your update is for round ${local.round}, but the federation is waiting for round " +
                    "${status.pendingRound}. Run step 1 again.",
            )
        }
        // Convert the saved model to an upload payload and send it. (PayloadType.UPDATE = round update.)
        val update = toPayload(PayloadType.UPDATE, local)
        t.submitUpdate(update)
        // Also share the local-only baseline, if this phone has trained one.
        // `?.let { b -> ... }` runs the block only when the baseline exists; its last line is the result.
        val baseline = models.load(ModelSlot.LOCAL_BASELINE)?.let { b ->
            val payload = toPayload(PayloadType.BASELINE, b)
            t.putBaseline(payload)
            payload
        }
        val baselineNote = if (baseline != null) {
            " Baseline shared too."
        } else {
            " (No local baseline yet - train one in the Model tab to compare later.)"
        }
        return SendResult(
            summary = "Sent round ${local.round} update (${local.trainSampleCount} trials).$baselineNote",
            update = update,
            baseline = baseline,
        )
    }

    // --- step 3 ------------------------------------------------------------------------

    /**
     * Outcome of [getGlobal]. A `sealed interface` has a fixed list of variants (here exactly two),
     * so a `when` over it must handle both.
     */
    sealed interface GlobalResult {
        /** A global model is now on this phone. */
        data class Updated(val bundle: PoseModelBundle, val accuracy: Float?) : GlobalResult
        /** No new global yet; [status] says who we're waiting for. */
        data class Waiting(val status: RemoteStatus) : GlobalResult
    }

    /** Step 3: download the newest global model if there is one newer than ours. */
    fun getGlobal(t: FederationTransport): GlobalResult {
        val status = t.status()
        val bundle = syncGlobalIfNewer(t, status)
        // `if` is an expression here: its value is what the function returns.
        return if (bundle != null) {
            GlobalResult.Updated(bundle, bundle.testAccuracy)
        } else {
            GlobalResult.Waiting(status)
        }
    }

    /** Aggregate the pending round (any client may do this) and store the result as the global model. */
    fun aggregate(t: FederationTransport): PoseModelBundle {
        val payload = t.aggregate()
        return saveGlobal(payload)
    }

    /**
     * One press per phone: ensure a local baseline, train a round update, upload it, then wait
     * until enough peer updates exist to aggregate (or until a newer global appears) and pull it.
     *
     * @param onProgress UI status lines (already localized by the caller if needed)
     * @param cancelled return true to stop waiting early
     *
     * KOTLIN NOTE: `onProgress: (String) -> Unit = {}` is a callback parameter: a function that
     * takes a String and returns nothing, defaulting to "do nothing". The caller passes a lambda.
     */
    fun runMyTurn(
        t: FederationTransport = transport(),
        onProgress: (String) -> Unit = {},
        onUploaded: (SendResult) -> Unit = {},
        cancelled: () -> Boolean = { false },
    ): String {
        // Need enough recorded poses before any training can happen.
        if (!workflow.status().ready) {
            throw TransportException(
                "Not enough pose trials yet. Collect your ★ poses first.",
            )
        }
        // Train the local-only baseline once, if missing (for the Compare tab).
        if (models.load(ModelSlot.LOCAL_BASELINE) == null) {
            onProgress("Training local-only baseline…")
            workflow.trainBaseline(PoseWorkflow.DEFAULT_SENSOR_CONFIG)
        }
        onProgress("Training federated update from global…")
        val trained = trainFromGlobal(t)
        onProgress("Sending round ${trained.bundle.round} update…")
        val sent = sendUpdate(t)
        onUploaded(sent)

        // Polling loop: every TURN_POLL_MS, check the remote, until done, cancelled, or timed out.
        val started = System.currentTimeMillis()
        var lastNote = ""
        while (!cancelled() && System.currentTimeMillis() - started < TURN_WAIT_MS) {
            val status = t.status()
            // Progress text listing who has submitted (or "nobody yet").
            val note = "Waiting for peers… round ${status.pendingRound}: ${
                status.pendingClients.joinToString(", ").ifBlank { "nobody yet" }
            }"
            // Only report when the text changed, to avoid spamming the UI.
            if (note != lastNote) {
                onProgress(note)
                lastNote = note
            }

            // Someone else already aggregated — just pull.
            if (status.latestGlobalRound >= trained.bundle.round) {
                // `when (val r = ...)` matches on the result type; `return` exits runMyTurn with a message.
                when (val r = getGlobal(t)) {
                    is GlobalResult.Updated -> return "Done. Global round ${r.bundle.round} is on this phone."
                    is GlobalResult.Waiting -> Unit
                }
            }

            // AGGREGATION TRIGGER: once enough phones have submitted, this phone aggregates.
            if (status.pendingClients.size >= MIN_CLIENTS_TO_AGGREGATE) {
                onProgress("Aggregating ${status.pendingClients.size} updates…")
                try {
                    val bundle = aggregate(t)
                    return "Done. Aggregated global round ${bundle.round} from ${bundle.contributors.joinToString(", ")}."
                } catch (e: TransportException) {
                    // Peer likely won the GitHub write race — pull whatever global they published.
                    when (val r = getGlobal(t)) {
                        is GlobalResult.Updated ->
                            return "Done. Global round ${r.bundle.round} is on this phone (peer finished the aggregate)."
                        // Nothing published either: it's a real failure, rethrow the original error.
                        is GlobalResult.Waiting -> throw e
                    }
                }
            }

            Thread.sleep(TURN_POLL_MS)
        }
        // Loop ended without a result: either the user cancelled or we timed out.
        if (cancelled()) return "Stopped waiting. Your update is uploaded — tap again later to finish."
        return "Your update is uploaded. Waiting for the other phone — open Sync there and tap the same button."
    }

    // Static-like constants for the class.
    companion object {
        /** How many submitted updates are needed before aggregating (2 = both phones). */
        const val MIN_CLIENTS_TO_AGGREGATE = 2
        /** Pause between status checks while waiting: 4_000 ms = 4 seconds (`L` = Long number). */
        private const val TURN_POLL_MS = 4_000L
        /** Give up waiting after 3 minutes. */
        private const val TURN_WAIT_MS = 3 * 60_000L
    }

    // --- sharing for the Compare tab ---------------------------------------------------

    /**
     * Other clients' baselines, best comparison first: the opposite role (different data
     * distribution) before the same role, newest first within each group.
     */
    fun peerCandidates(t: FederationTransport): List<ModelPayload> =
        t.fetchBaselines()
            // Exclude this phone's own baseline.
            .filter { it.clientId != settings.clientId }
            // Sort key 1: different-role first (true sorts before false when descending). Key 2: newest.
            .sortedWith(
                compareByDescending<ModelPayload> { it.clientRole != settings.clientRole.name }
                    .thenByDescending { it.createdAtEpochMs },
            )

    /** Make [peer] the baseline shown in the Compare tab. */
    fun usePeer(peer: ModelPayload): PoseModelBundle {
        // `.copy(field = value)` clones a data class with one field changed.
        val bundle = fromPayload(peer).copy(sourceClientId = peer.clientId)
        models.save(ModelSlot.PEER_BASELINE, bundle)
        return bundle
    }

    /** Evaluate every saved model on this phone's held-out trials and upload only the metrics. */
    fun publishResults(t: FederationTransport): Int {
        val tags = workflow.dataset.sessionTags()
        val own = workflow.ownTrials()
        var count = 0
        // Which saved models to score, paired (`a to b`) with the name used in the upload ("modelKind").
        val kinds = listOf(
            ModelSlot.LOCAL_BASELINE to "local_baseline",
            ModelSlot.GLOBAL to "global",
            ModelSlot.PEER_BASELINE to "peer_baseline",
        )
        // `(slot, kind)` unpacks each pair. `?: continue` skips this model if it's missing/unscorable.
        for ((slot, kind) in kinds) {
            val bundle = models.load(slot) ?: continue
            val report = workflow.evaluateHoldout(bundle, own) ?: continue
            // Peer results get the peer's id appended so they stay distinguishable.
            val label = if (slot == ModelSlot.PEER_BASELINE && bundle.sourceClientId.isNotBlank()) {
                "$kind-${bundle.sourceClientId}"
            } else {
                kind
            }
            t.putResult(resultPayload(label, bundle, report, tags))
            count++
        }
        return count
    }

    // --- conversions -------------------------------------------------------------------

    /**
     * Downloads and stores the remote global if it is newer than ours.
     * @return the new global bundle, or null if nothing changed.
     */
    private fun syncGlobalIfNewer(t: FederationTransport, status: RemoteStatus): PoseModelBundle? {
        // Remote is behind us: the federation was reset. The remote is the source of truth.
        if (status.latestGlobalRound < localGlobalRound()) {
            models.delete(ModelSlot.GLOBAL)
            models.delete(ModelSlot.ROUND_LOCAL)
        }
        if (status.latestGlobalRound <= localGlobalRound()) return null
        val payload = t.fetchGlobal() ?: return null
        return saveGlobal(payload)
    }

    /** Stores a downloaded/aggregated global model, first scoring it on this phone's held-out data. */
    private fun saveGlobal(payload: ModelPayload): PoseModelBundle {
        val base = fromPayload(payload)
        val bundle = base.copy(testAccuracy = workflow.evaluateHoldout(base)?.accuracy)
        models.save(ModelSlot.GLOBAL, bundle)
        return bundle
    }

    /** Local trial counts per pose (counts only), keyed by short pose id. */
    private fun poseCounts(): Map<String, Int> =
        workflow.dataset.countByPose(settings.clientRole).mapKeys { it.key.shortId }

    /**
     * Local model bundle -> upload payload. UPLOAD FIELDS are chosen here: to add one, add it to
     * ModelPayload + PayloadCodec + PrivacyGuard (Payloads.kt), then set it below.
     * `coerceAtLeast(1)` makes sure sampleCount (the FedAvg weight) is never below 1.
     */
    fun toPayload(type: PayloadType, bundle: PoseModelBundle): ModelPayload = ModelPayload(
        type = type,
        clientId = settings.clientId,
        clientRole = settings.clientRole.name,
        round = bundle.round,
        sampleCount = bundle.trainSampleCount.coerceAtLeast(1),
        poseCounts = poseCounts(),
        sensorConfig = bundle.sensorConfig,
        model = bundle.model,
        testAccuracy = bundle.testAccuracy,
    )

    /** Downloaded payload -> local model bundle (the reverse of [toPayload]). */
    private fun fromPayload(p: ModelPayload) = PoseModelBundle(
        sensorConfig = p.sensorConfig,
        model = p.model,
        trainedAtEpochMs = p.createdAtEpochMs,
        // Train accuracy isn't transmitted, so 0 is a placeholder.
        trainAccuracy = 0f,
        trainSampleCount = p.sampleCount,
        testAccuracy = p.testAccuracy,
        round = p.round,
        sourceClientId = p.clientId,
        contributors = p.contributors,
    )

    /**
     * Builds the metrics-only upload for one model: accuracy, F1, per-pose scores, confusion matrix.
     * No trials or sensor data are included (see PrivacyGuard).
     */
    private fun resultPayload(
        kind: String,
        bundle: PoseModelBundle,
        report: EvaluationReport,
        tags: List<String>,
    ) = ResultPayload(
        clientId = settings.clientId,
        clientRole = settings.clientRole.name,
        modelKind = kind,
        round = bundle.round,
        sensorConfig = bundle.sensorConfig,
        evalCount = report.sampleCount,
        accuracy = report.accuracy,
        macroF1 = report.macroF1,
        perClass = report.perClass.map { ClassScore(it.pose.shortId, it.accuracy, it.f1, it.support) },
        classes = report.classes.map { it.shortId },
        confusion = report.confusion,
        sessionTags = tags,
    )
}
