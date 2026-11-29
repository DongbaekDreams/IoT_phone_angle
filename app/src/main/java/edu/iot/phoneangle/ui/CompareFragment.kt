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
import edu.iot.phoneangle.databinding.FragmentCompareBinding
import edu.iot.phoneangle.databinding.ItemMetricRowBinding
import edu.iot.phoneangle.federation.FederationOps
import edu.iot.phoneangle.federation.ModelPayload
import edu.iot.phoneangle.ml.EvaluationReport
import edu.iot.phoneangle.ml.ModelSlot
import edu.iot.phoneangle.ml.PoseModelBundle
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tab 4 — local-only baseline (this phone's 3 primary poses) vs peer baseline vs federated global,
 * all scored on THIS phone's held-out trials.
 */
class CompareFragment : Fragment(), Refreshable {

    private var _binding: FragmentCompareBinding? = null
    private val binding get() = _binding!!

    private lateinit var settings: ProjectSettings
    private lateinit var ops: FederationOps
    private val executor = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)

    private data class Entry(
        val slot: ModelSlot,
        val bundle: PoseModelBundle?,
        val report: EvaluationReport?,
        val error: String? = null,
    )

    private var entries: List<Entry> = emptyList()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        _binding = FragmentCompareBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        settings = ProjectSettings(requireContext())
        ops = FederationOps(requireContext())
        binding.compareToggle.check(R.id.showGlobal)
        binding.compareToggle.addOnButtonCheckedListener { _, _, checked -> if (checked) renderConfusion() }
        binding.pullButton.setOnClickListener { pull() }
        binding.publishButton.setOnClickListener { publish() }
        val primary = settings.trainingPoses().joinToString(", ") { it.displayName }
        binding.compareExplain.text = getString(R.string.compare_explain_poses, settings.clientId, primary)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun refresh() {
        if (_binding == null) return
        binding.pullButton.isEnabled = !busy.get()
        binding.publishButton.isEnabled = !busy.get()
        executor.execute {
            val own = runCatching { ops.workflow.ownTrials() }.getOrDefault(emptyList())
            val loaded = listOf(ModelSlot.LOCAL_BASELINE, ModelSlot.PEER_BASELINE, ModelSlot.GLOBAL).map { slot ->
                val bundle = ops.workflow.models.load(slot)
                if (bundle == null) {
                    Entry(slot, null, null)
                } else {
                    val outcome = runCatching { ops.workflow.evaluateHoldout(bundle, own) }
                    Entry(slot, bundle, outcome.getOrNull(), outcome.exceptionOrNull()?.message)
                }
            }
            activity?.runOnUiThread {
                if (_binding == null) return@runOnUiThread
                entries = loaded
                renderEntries()
            }
        }
    }

    private fun renderEntries() {
        binding.compareRows.removeAllViews()
        for (e in entries) {
            val row = ItemMetricRowBinding.inflate(layoutInflater, binding.compareRows, false)
            row.metricName.text = nameFor(e)
            val acc = e.report?.accuracy
            setBar(row.metricBar, ((acc ?: 0f) * 100).toInt())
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
        val local = entries.firstOrNull { it.slot == ModelSlot.LOCAL_BASELINE }?.report
        val global = entries.firstOrNull { it.slot == ModelSlot.GLOBAL }?.report
        if (local == null && global == null) return

        val header = ItemMetricRowBinding.inflate(layoutInflater, binding.compareRows, false)
        header.metricName.text = getString(R.string.compare_per_pose_header)
        header.metricBar.isVisible = false
        header.metricValue.text = ""
        binding.compareRows.addView(header.root)

        val primary = settings.trainingPoses()
        for (pose in PhonePose.entries) {
            val localF1 = local?.perClass?.find { it.pose == pose }?.f1
            val globalF1 = global?.perClass?.find { it.pose == pose }?.f1
            val row = ItemMetricRowBinding.inflate(layoutInflater, binding.compareRows, false)
            val star = if (pose in primary) "★ " else ""
            row.metricName.text = "$star${pose.displayName}"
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

    private fun nameFor(e: Entry): String = when (e.slot) {
        ModelSlot.LOCAL_BASELINE -> {
            val id = e.bundle?.sourceClientId?.takeIf { it.isNotBlank() } ?: settings.clientId
            getString(R.string.compare_local_named, id)
        }
        ModelSlot.PEER_BASELINE -> e.bundle?.sourceClientId?.takeIf { it.isNotBlank() }
            ?.let { getString(R.string.compare_peer_named, it) }
            ?: getString(R.string.compare_peer)
        else -> {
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

    private fun verdict(): String {
        val localEntry = entries.firstOrNull { it.slot == ModelSlot.LOCAL_BASELINE }
        val peerEntry = entries.firstOrNull { it.slot == ModelSlot.PEER_BASELINE }
        val globalEntry = entries.firstOrNull { it.slot == ModelSlot.GLOBAL }
        val local = localEntry?.report
        val peer = peerEntry?.report
        val global = globalEntry?.report
        if (local == null && global == null && peer == null) {
            return getString(R.string.compare_verdict_none)
        }
        val primary = settings.trainingPoses()
        val other = PhonePose.entries.filterNot { it in primary }.toSet()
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
        return parts.joinToString("\n")
    }

    private fun renderConfusion() {
        if (_binding == null) return
        val slot = when (binding.compareToggle.checkedButtonId) {
            R.id.showLocal -> ModelSlot.LOCAL_BASELINE
            R.id.showPeer -> ModelSlot.PEER_BASELINE
            else -> ModelSlot.GLOBAL
        }
        val report = entries.firstOrNull { it.slot == slot }?.report
        binding.compareConfusion.isVisible = report != null
        binding.compareLegend.isVisible = report != null
        if (report == null) return
        binding.compareConfusion.setMatrix(report.confusion)
        binding.compareLegend.text = report.classes.withIndex()
            .joinToString("   ") { (i, pose) -> "${i + 1} = ${pose.displayName}" }
    }

    private var peerChoices: List<ModelPayload> = emptyList()

    private fun pull() {
        peerChoices = emptyList()
        runTask(R.string.compare_pulling, afterSuccess = ::choosePeer) {
            val t = ops.transport()
            val global = ops.getGlobal(t)
            peerChoices = ops.peerCandidates(t)
            val globalText = when (global) {
                is FederationOps.GlobalResult.Updated -> getString(R.string.compare_pulled_global, global.bundle.round)
                is FederationOps.GlobalResult.Waiting -> getString(R.string.compare_global_current)
            }
            if (peerChoices.isEmpty()) "$globalText ${getString(R.string.compare_no_peer)}" else globalText
        }
    }

    /** One candidate: use it. Several phones: let the user pick which peer to compare against. */
    private fun choosePeer() {
        if (_binding == null) return
        val choices = peerChoices
        when {
            choices.isEmpty() -> Unit
            choices.size == 1 -> applyPeer(choices.first())
            else -> {
                val labels = choices.map { p ->
                    val poses = peerTrainingLabel(p.clientId)
                    getString(
                        R.string.compare_peer_choice_poses,
                        p.clientId,
                        p.clientRole.ifBlank { "?" },
                        p.sampleCount,
                        poses,
                    )
                }.toTypedArray()
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.compare_peer_pick_title)
                    .setItems(labels) { _, which ->
                        if (_binding != null) applyPeer(choices[which])
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun peerTrainingLabel(clientId: String): String {
        val pair = PhoneIdentity.fromLegacyClientId(clientId) ?: return "?"
        return PhoneIdentity.trainingPoses(pair.first, pair.second)
            .joinToString(", ") { it.displayName }
    }

    private fun applyPeer(peer: ModelPayload) {
        if (_binding == null) return
        val bundle = ops.usePeer(peer)
        binding.compareStatus.text = getString(R.string.compare_pulled_peer, bundle.sourceClientId)
        refresh()
    }

    private fun publish() {
        runTask(R.string.compare_publishing) {
            val n = ops.publishResults(ops.transport())
            getString(R.string.compare_published, n)
        }
    }

    private fun runTask(progressMessage: Int, afterSuccess: (() -> Unit)? = null, block: () -> String) {
        if (!busy.compareAndSet(false, true)) return
        binding.compareProgress.isVisible = true
        binding.compareStatus.setText(progressMessage)
        binding.pullButton.isEnabled = false
        binding.publishButton.isEnabled = false
        executor.execute {
            val result = runCatching(block)
            activity?.runOnUiThread {
                busy.set(false)
                if (_binding == null) return@runOnUiThread
                binding.compareProgress.isVisible = false
                binding.pullButton.isEnabled = true
                binding.publishButton.isEnabled = true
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

    private fun setBar(bar: LinearProgressIndicator, value: Int) {
        bar.isIndeterminate = false
        bar.setProgressCompat(value.coerceIn(0, 100), false)
    }
}
