package edu.iot.phoneangle.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import com.google.android.material.progressindicator.LinearProgressIndicator
import edu.iot.phoneangle.PhoneIdentity
import edu.iot.phoneangle.ProjectSettings
import edu.iot.phoneangle.R
import edu.iot.phoneangle.data.PhonePose
// Auto-generated from res/layout/fragment_compare.xml and item_metric_row.xml.
import edu.iot.phoneangle.databinding.FragmentCompareBinding
import edu.iot.phoneangle.databinding.ItemMetricRowBinding
import edu.iot.phoneangle.federation.FederationOps
import edu.iot.phoneangle.federation.ModelPayload
import edu.iot.phoneangle.ml.EvaluationReport
import edu.iot.phoneangle.ml.ModelSlot
import edu.iot.phoneangle.ml.PoseModelBundle
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// ---------------------------------------------------------------------------------------
// FILE PURPOSE
//   The "Compare" tab. It scores up to three saved models on THIS phone's held-out trials:
//     LOCAL_BASELINE = trained only on this phone's data,
//     PEER_BASELINE  = another phone's local model,
//     GLOBAL         = the federated model combined from several phones.
//   It shows an accuracy bar for each, a per-pose breakdown, a written "verdict", and a
//   confusion matrix for whichever model the toggle selects. Buttons "pull" models from the
//   server and "publish" results back.
//
// THREADING: scoring and network calls run on `executor` (background thread); screen
//   updates happen via `activity?.runOnUiThread { }`. `busy` stops overlapping jobs.
//
// FRAGMENT LIFECYCLE USED HERE:
//   onCreateView -> onViewCreated (wire buttons) -> onResume (refresh: score models)
//   onDestroyView (drop views) -> onDestroy (stop background thread)
//
// SAFE EDIT POINTS
//   - Wording: res/values/strings.xml (compare_* strings). Layout: res/layout/fragment_compare.xml.
//   - Model row names: nameFor(). The "★ " marker (training poses): renderPerPoseSplit().
//   - Verdict sentences' wording lives in strings.xml; the order they appear is in verdict().
//   - Default toggle selection: `R.id.showGlobal` in onViewCreated.
//   - AVOID editing the executor/runOnUiThread/`_binding == null` plumbing.
// ---------------------------------------------------------------------------------------

/**
 * Tab 4 — local-only baseline (this phone's 3 primary poses) vs peer baseline vs federated global,
 * all scored on THIS phone's held-out trials.
 */
class CompareFragment : Fragment(), Refreshable {

    // View-binding pair (see HomeFragment): views exist only between onCreateView and onDestroyView.
    private var _binding: FragmentCompareBinding? = null
    private val binding get() = _binding!!

    private lateinit var settings: ProjectSettings   // user preferences / identity
    private lateinit var ops: FederationOps          // model store, transport, evaluation helpers
    private val executor = Executors.newSingleThreadExecutor()   // background thread
    private val busy = AtomicBoolean(false)                      // a pull/publish is running

    // One model's evaluation result. `data class` = simple record. `?` fields may be null:
    //   bundle null = no model saved in that slot; report null = could not score it.
    //   `error: String? = null` has a default value, so callers may omit it.
    private data class Entry(
        val slot: ModelSlot,
        val bundle: PoseModelBundle?,
        val report: EvaluationReport?,
        val error: String? = null,
    )

    // Latest evaluation results, drawn by renderEntries(). Starts empty.
    private var entries: List<Entry> = emptyList()

    // LIFECYCLE 1: inflate layout.
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        _binding = FragmentCompareBinding.inflate(inflater, container, false)
        return binding.root
    }

    // LIFECYCLE 2: wire up widgets.
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        settings = ProjectSettings(requireContext())
        ops = FederationOps(requireContext())
        // Default confusion-matrix model: the global one.
        binding.compareToggle.check(R.id.showGlobal)
        // `_, _, checked` ignores the first two lambda arguments. Redraw when a button is selected.
        binding.compareToggle.addOnButtonCheckedListener { _, _, checked -> if (checked) renderConfusion() }
        binding.pullButton.setOnClickListener { pull() }
        binding.publishButton.setOnClickListener { publish() }
        // Explanation sentence mentioning this phone's id and training poses.
        val primary = settings.trainingPoses().joinToString(", ") { it.displayName }
        binding.compareExplain.text = getString(R.string.compare_explain_poses, settings.clientId, primary)
    }

    // LIFECYCLE 3: visible; re-score models in case something changed.
    override fun onResume() {
        super.onResume()
        refresh()
    }

    // LIFECYCLE 4: views destroyed; drop references.
    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    // LIFECYCLE 5: fragment finished; stop the worker thread.
    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    /** Score all three model slots on a background thread, then redraw. */
    override fun refresh() {
        if (_binding == null) return
        binding.pullButton.isEnabled = !busy.get()
        binding.publishButton.isEnabled = !busy.get()
        executor.execute {
            // This phone's own trials; if loading fails, use an empty list.
            val own = runCatching { ops.workflow.ownTrials() }.getOrDefault(emptyList())
            // Turn the list of slots into a list of Entry results using `.map { slot -> ... }`.
            // The last expression in the lambda (the if/else) becomes that item's result.
            val loaded = listOf(ModelSlot.LOCAL_BASELINE, ModelSlot.PEER_BASELINE, ModelSlot.GLOBAL).map { slot ->
                val bundle = ops.workflow.models.load(slot)
                if (bundle == null) {
                    Entry(slot, null, null)   // nothing saved here
                } else {
                    val outcome = runCatching { ops.workflow.evaluateHoldout(bundle, own) }
                    // getOrNull = result or null; exceptionOrNull()?.message = error text if it failed.
                    Entry(slot, bundle, outcome.getOrNull(), outcome.exceptionOrNull()?.message)
                }
            }
            // Return to the UI thread to publish results.
            activity?.runOnUiThread {
                if (_binding == null) return@runOnUiThread
                entries = loaded
                renderEntries()
            }
        }
    }

    /** Rebuild the accuracy rows, per-pose rows, verdict and confusion matrix. */
    private fun renderEntries() {
        binding.compareRows.removeAllViews()
        for (e in entries) {
            // One bar-row per model.
            val row = ItemMetricRowBinding.inflate(layoutInflater, binding.compareRows, false)
            row.metricName.text = nameFor(e)
            val acc = e.report?.accuracy   // `?.` -> null if there's no report
            setBar(row.metricBar, ((acc ?: 0f) * 100).toInt())
            // Text depends on what's available. `when { cond -> ... }` is an if/else-if chain.
            row.metricValue.text = when {
                e.bundle == null -> getString(R.string.compare_missing)
                e.error != null -> getString(R.string.compare_eval_failed)
                acc == null -> getString(R.string.compare_no_holdout)
                else -> getString(R.string.compare_value, acc * 100f, e.report?.sampleCount ?: 0)
            }
            binding.compareRows.addView(row.root)
        }
        renderPerPoseSplit()
        binding.compareVerdict.text = verdict()
        renderConfusion()
    }

    /** Per-pose local vs federated bars — shows local strong on ★ poses, global recovering the rest. */
    private fun renderPerPoseSplit() {
        // `firstOrNull { ... }?.report` = find the matching entry, then its report (or null).
        val local = entries.firstOrNull { it.slot == ModelSlot.LOCAL_BASELINE }?.report
        val global = entries.firstOrNull { it.slot == ModelSlot.GLOBAL }?.report
        // Nothing to compare: skip.
        if (local == null && global == null) return

        // Section header row (text only, bar hidden).
        val header = ItemMetricRowBinding.inflate(layoutInflater, binding.compareRows, false)
        header.metricName.text = getString(R.string.compare_per_pose_header)
        header.metricBar.isVisible = false
        header.metricValue.text = ""
        binding.compareRows.addView(header.root)

        val primary = settings.trainingPoses()
        for (pose in PhonePose.entries) {
            // F1 score (0..1 quality number) for this pose in each model; null if unavailable.
            val localF1 = local?.perClass?.find { it.pose == pose }?.f1
            val globalF1 = global?.perClass?.find { it.pose == pose }?.f1
            val row = ItemMetricRowBinding.inflate(layoutInflater, binding.compareRows, false)
            val star = if (pose in primary) "★ " else ""
            row.metricName.text = "$star${pose.displayName}"
            // Bar shows the global score if we have it, else the local one, else 0.
            val show = globalF1 ?: localF1 ?: 0f
            setBar(row.metricBar, (show * 100).toInt())
            row.metricValue.text = getString(
                R.string.compare_per_pose_value,
                (localF1 ?: 0f) * 100f,
                (globalF1 ?: 0f) * 100f,
            )
            binding.compareRows.addView(row.root)
        }
    }

    // Display name of a model row, e.g. "Local (phone-A)" or "Global round 3 (A, B)".
    // `= when (...) { ... }` is a one-expression function. `takeIf { cond }` returns the value
    // only if the condition holds (else null); `?.let { ... }` runs only if non-null.
    private fun nameFor(e: Entry): String = when (e.slot) {
        ModelSlot.LOCAL_BASELINE -> {
            val id = e.bundle?.sourceClientId?.takeIf { it.isNotBlank() } ?: settings.clientId
            getString(R.string.compare_local_named, id)
        }
        ModelSlot.PEER_BASELINE -> e.bundle?.sourceClientId?.takeIf { it.isNotBlank() }
            ?.let { getString(R.string.compare_peer_named, it) }
            ?: getString(R.string.compare_peer)
        else -> {
            // GLOBAL: name it with round number and contributor list when known.
            val round = e.bundle?.round
            val who = e.bundle?.contributors?.takeIf { it.isNotEmpty() }?.joinToString(", ")
                ?: e.bundle?.sourceClientId?.takeIf { it.isNotBlank() }
            when {
                round != null && who != null -> getString(R.string.compare_global_named, round, who)
                round != null -> getString(R.string.compare_global_round, round)
                else -> getString(R.string.compare_global)
            }
        }
    }

    /** Builds the multi-line written summary comparing the models. */
    private fun verdict(): String {
        val localEntry = entries.firstOrNull { it.slot == ModelSlot.LOCAL_BASELINE }
        val peerEntry = entries.firstOrNull { it.slot == ModelSlot.PEER_BASELINE }
        val globalEntry = entries.firstOrNull { it.slot == ModelSlot.GLOBAL }
        val local = localEntry?.report
        val peer = peerEntry?.report
        val global = globalEntry?.report
        // No models scored at all.
        if (local == null && global == null && peer == null) {
            return getString(R.string.compare_verdict_none)
        }
        val primary = settings.trainingPoses()
        // "other" = every pose that is not a training pose (`filterNot`), as a Set.
        val other = PhonePose.entries.filterNot { it in primary }.toSet()
        // Growable list of sentences; `+=` appends.
        val parts = mutableListOf<String>()
        if (local != null) {
            parts += getString(
                R.string.compare_verdict_local_split,
                local.meanF1(primary) * 100f,
                local.meanF1(other) * 100f,
            )
        }
        if (global != null) {
            parts += getString(
                R.string.compare_verdict_global_split,
                global.meanF1(primary) * 100f,
                global.meanF1(other) * 100f,
            )
        }
        // Accuracy difference in percentage points (positive = global better).
        if (global != null && local != null) {
            parts += getString(R.string.compare_verdict_global_vs_local, (global.accuracy - local.accuracy) * 100f)
        }
        if (global != null && peer != null) {
            val peerName = peerEntry?.bundle?.sourceClientId?.takeIf { it.isNotBlank() } ?: "peer"
            parts += getString(
                R.string.compare_verdict_global_vs_peer_named,
                peerName,
                (global.accuracy - peer.accuracy) * 100f,
            )
        }
        if (parts.isEmpty()) return getString(R.string.compare_verdict_need_more)
        return parts.joinToString("\n") // one sentence per line
    }

    /** Draw the confusion matrix for the model chosen by the toggle (local / peer / global). */
    private fun renderConfusion() {
        if (_binding == null) return
        // Map the selected toggle button to a model slot.
        val slot = when (binding.compareToggle.checkedButtonId) {
            R.id.showLocal -> ModelSlot.LOCAL_BASELINE
            R.id.showPeer -> ModelSlot.PEER_BASELINE
            else -> ModelSlot.GLOBAL
        }
        val report = entries.firstOrNull { it.slot == slot }?.report
        // Hide the matrix and legend when there's nothing to show.
        binding.compareConfusion.isVisible = report != null
        binding.compareLegend.isVisible = report != null
        if (report == null) return
        binding.compareConfusion.setMatrix(report.confusion)
        // Legend like "1 = Flat   2 = Upright". `withIndex()` gives (position, item) pairs.
        binding.compareLegend.text = report.classes.withIndex()
            .joinToString("   ") { (i, pose) -> "${i + 1} = ${pose.displayName}" }
    }

    // Peer models available to choose from after a pull.
    private var peerChoices: List<ModelPayload> = emptyList()

    /** "Pull" button: download the global model and discover peers' models. */
    private fun pull() {
        peerChoices = emptyList()
        // `::choosePeer` = reference to that function, called after success.
        // The trailing `{ ... }` block runs on the background thread and returns the status text.
        runTask(R.string.compare_pulling, afterSuccess = ::choosePeer) {
            val t = ops.transport()
            val global = ops.getGlobal(t)
            peerChoices = ops.peerCandidates(t)
            // `when` on a sealed result type: `is X` checks which kind of result it is.
            val globalText = when (global) {
                is FederationOps.GlobalResult.Updated -> getString(R.string.compare_pulled_global, global.bundle.round)
                is FederationOps.GlobalResult.Waiting -> getString(R.string.compare_global_current)
            }
            // Last expression = the lambda's result (a status message string).
            if (peerChoices.isEmpty()) "$globalText ${getString(R.string.compare_no_peer)}" else globalText
        }
    }

    /** One candidate: use it. Several phones: let the user pick which peer to compare against. */
    private fun choosePeer() {
        if (_binding == null) return
        val choices = peerChoices
        when {
            choices.isEmpty() -> Unit   // `Unit` = "do nothing"
            choices.size == 1 -> applyPeer(choices.first())
            else -> {
                // Build one text line per peer for the picker dialog.
                val labels = choices.map { p ->
                    val poses = peerTrainingLabel(p.clientId)
                    getString(
                        R.string.compare_peer_choice_poses,
                        p.clientId,
                        p.clientRole.ifBlank { "?" },
                        p.sampleCount,
                        poses,
                    )
                }.toTypedArray()   // the dialog wants an Array, not a List
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.compare_peer_pick_title)
                    // `which` = index of the tapped item.
                    .setItems(labels) { _, which ->
                        if (_binding != null) applyPeer(choices[which])
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    // Names the poses a peer trained on, decoded from its client id. "?" if the id can't be decoded.
    // `?: return "?"` = if left side is null, return "?" from the function immediately.
    private fun peerTrainingLabel(clientId: String): String {
        val pair = PhoneIdentity.fromLegacyClientId(clientId) ?: return "?"
        return PhoneIdentity.trainingPoses(pair.first, pair.second)
            .joinToString(", ") { it.displayName }
    }

    /** Make the chosen peer's model the PEER_BASELINE and rescore everything. */
    private fun applyPeer(peer: ModelPayload) {
        if (_binding == null) return
        val bundle = ops.usePeer(peer)
        binding.compareStatus.text = getString(R.string.compare_pulled_peer, bundle.sourceClientId)
        refresh()
    }

    /** "Publish" button: upload this phone's results to the server. */
    private fun publish() {
        runTask(R.string.compare_publishing) {
            val n = ops.publishResults(ops.transport())
            getString(R.string.compare_published, n)
        }
    }

    /**
     * Shared helper: runs `block` in the background, shows a progress message and bar, disables
     * buttons meanwhile, then shows the string `block` returned (or the error) and refreshes.
     * `progressMessage: Int` is a string-resource id. `afterSuccess` is optional.
     */
    private fun runTask(progressMessage: Int, afterSuccess: (() -> Unit)? = null, block: () -> String) {
        // Refuse to start a second job.
        if (!busy.compareAndSet(false, true)) return
        binding.compareProgress.isVisible = true
        binding.compareStatus.setText(progressMessage)
        binding.pullButton.isEnabled = false
        binding.publishButton.isEnabled = false
        executor.execute {
            val result = runCatching(block)   // captures any exception
            activity?.runOnUiThread {
                busy.set(false)
                if (_binding == null) return@runOnUiThread
                binding.compareProgress.isVisible = false
                binding.pullButton.isEnabled = true
                binding.publishButton.isEnabled = true
                // fold: choose text for success (the message itself) or failure (error text).
                binding.compareStatus.text = result.fold(
                    onSuccess = { it },
                    onFailure = { getString(R.string.fed_log_error, it.message ?: it.javaClass.simpleName) },
                )
                (activity as? ShellHost)?.refreshChips()
                refresh()
                if (result.isSuccess) afterSuccess?.invoke()
            }
        }
    }

    /** Set a progress bar to 0..100 without animation. */
    private fun setBar(bar: LinearProgressIndicator, value: Int) {
        bar.isIndeterminate = false
        bar.setProgressCompat(value.coerceIn(0, 100), false)
    }
}
