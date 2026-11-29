package edu.iot.phoneangle.ui

import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import edu.iot.phoneangle.ProjectSettings
import edu.iot.phoneangle.R
import edu.iot.phoneangle.collection.TrialRecorder
import edu.iot.phoneangle.data.FloatArray3
import edu.iot.phoneangle.data.PhonePose
import edu.iot.phoneangle.data.TrialTask
import edu.iot.phoneangle.databinding.FragmentCollectBinding
import edu.iot.phoneangle.databinding.ItemPoseCardBinding
import edu.iot.phoneangle.ml.PoseWorkflow
import edu.iot.phoneangle.sensors.SensorCollector

/**
 * Collect tab: pose holds (class project).
 */
class CollectFragment : Fragment(), Refreshable {

    private var _binding: FragmentCollectBinding? = null
    private val binding get() = _binding!!

    private lateinit var settings: ProjectSettings
    private lateinit var workflow: PoseWorkflow
    private lateinit var collector: SensorCollector

    private val recorder = TrialRecorder()
    private var countdown: CountDownTimer? = null
    private var phase: Phase = Phase.Idle
    private var pendingPose: PhonePose? = null
    private var latestGravity: FloatArray3? = null
    private val cards = mutableMapOf<PhonePose, ItemPoseCardBinding>()
    private val handler = Handler(Looper.getMainLooper())

    private enum class Phase { Idle, GetReady, Recording }

    private val ticker = object : Runnable {
        override fun run() {
            updateMatchHighlights()
            handler.postDelayed(this, 250L)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        _binding = FragmentCollectBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ctx = requireContext()
        settings = ProjectSettings(ctx)
        workflow = PoseWorkflow(ctx)
        collector = SensorCollector(ctx) { sample ->
            latestGravity = sample.gravity ?: sample.accel ?: latestGravity
            if (recorder.isRecording) recorder.offer(sample)
        }

        binding.cancelRecordButton.setOnClickListener { cancelCapture() }

        buildPoseCards()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        collector.start()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        cancelCapture()
        collector.stop()
        super.onPause()
    }

    override fun onDestroyView() {
        cards.clear()
        _binding = null
        super.onDestroyView()
    }

    override fun refresh() {
        if (_binding == null) return

        val role = settings.clientRole
        val status = workflow.status(role)
        val primaryPoses = settings.trainingPoses()
        val primaryTotal = primaryPoses.sumOf { status.perPose[it] ?: 0 }
        val coverTotal = status.totalTrials - primaryTotal
        binding.collectStatus.text = getString(R.string.collect_status, settings.displayLabel(), status.totalTrials)
        binding.collectStatusDetail.text = getString(
            R.string.collect_status_detail,
            primaryTotal,
            coverTotal,
            status.trainable,
        )
        binding.collectGuidance.text = if (status.needed.isEmpty()) {
            getString(R.string.collect_guidance_done)
        } else {
            getString(
                R.string.collect_guidance_need,
                status.needed.joinToString(", ") { (pose, n) -> "${pose.displayName} x$n" },
            )
        }
        for (pose in PhonePose.entries) {
            val card = cards[pose] ?: continue
            val primary = pose in primaryPoses
            val n = status.perPose[pose] ?: 0
            val limit = if (primary) PoseWorkflow.MIN_PRIMARY else PoseWorkflow.MAX_COVER
            card.poseCount.text = getString(
                if (primary) R.string.collect_count_primary else R.string.collect_count_cover,
                n,
                limit,
            )
        }
    }

    private fun buildPoseCards() {
        binding.poseGrid.removeAllViews()
        cards.clear()
        val margin = (6 * resources.displayMetrics.density).toInt()
        for (pose in PhonePose.entries) {
            val card = ItemPoseCardBinding.inflate(layoutInflater, binding.poseGrid, false)
            card.poseTitle.text = pose.displayName
            card.poseHow.text = pose.howToHold
            val lp = GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED),
                GridLayout.spec(GridLayout.UNDEFINED, 1f),
            ).apply {
                width = 0
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                setMargins(margin, margin, margin, margin)
            }
            card.root.layoutParams = lp
            card.root.setOnClickListener { onPoseTapped(pose) }
            card.root.setOnLongClickListener {
                if (phase == Phase.Idle) promptDeletePose(pose)
                true
            }
            binding.poseGrid.addView(card.root)
            cards[pose] = card
        }
    }

    /** Long-press a pose card → clear that pose's trials on this device (one identity per phone). */
    private fun promptDeletePose(pose: PhonePose) {
        val count = workflow.dataset.countByPose(null)[pose] ?: 0
        if (count == 0) {
            AlertDialog.Builder(requireContext())
                .setTitle(pose.displayName)
                .setMessage(R.string.collect_delete_none)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.collect_delete_title, pose.displayName))
            .setMessage(getString(R.string.collect_delete_confirm, count, pose.displayName))
            .setPositiveButton(R.string.collect_delete_confirm_action) { _, _ ->
                val n = workflow.dataset.deletePoseTrials(pose, clientRole = null)
                Toast.makeText(
                    requireContext(),
                    getString(R.string.collect_deleted, n, pose.displayName),
                    Toast.LENGTH_SHORT,
                ).show()
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateMatchHighlights() {
        if (_binding == null || phase != Phase.Idle) return
        val g = latestGravity
        val accent = ContextCompat.getColor(requireContext(), R.color.accent)
        val line = ContextCompat.getColor(requireContext(), R.color.line)
        val density = resources.displayMetrics.density
        for ((pose, card) in cards) {
            val matches = g != null && pose.matchScore(g) >= PhonePose.MATCH_THRESHOLD
            card.root.strokeColor = if (matches) accent else line
            card.root.strokeWidth = ((if (matches) 2 else 1) * density).toInt()
            card.poseMatch.text = if (matches) getString(R.string.collect_matches_now) else ""
        }
    }

    private fun onPoseTapped(pose: PhonePose) {
        if (phase != Phase.Idle) return
        if (pose.needsGetReady) startGetReady(pose) else maybeWarnThenRecord(pose)
    }

    private fun startGetReady(pose: PhonePose) {
        pendingPose = pose
        phase = Phase.GetReady
        setBusyUi(true)
        binding.recordingCard.isVisible = true
        binding.recordingTitle.text = getString(R.string.collect_ready_title, pose.displayName)
        binding.cancelRecordButton.isVisible = true
        countdown = object : CountDownTimer(GET_READY_MS, 200) {
            override fun onTick(remaining: Long) {
                if (_binding == null) return
                val secs = ((remaining + 999) / 1000).toInt().coerceAtLeast(1)
                binding.recordingDetail.text = getString(R.string.collect_ready_detail, secs)
                binding.recordProgress.progress = ((GET_READY_MS - remaining) * 100 / GET_READY_MS).toInt()
            }

            override fun onFinish() {
                val target = pendingPose ?: return cancelCapture()
                maybeWarnThenRecord(target)
            }
        }.start()
    }

    private fun maybeWarnThenRecord(pose: PhonePose) {
        val g = latestGravity
        if (g != null && pose.matchScore(g) < PhonePose.MATCH_THRESHOLD) {
            phase = Phase.Idle
            setBusyUi(false)
            binding.recordingCard.isVisible = false
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.collect_mismatch_title)
                .setMessage(getString(R.string.collect_mismatch_after_ready, pose.displayName))
                .setPositiveButton(R.string.collect_record_anyway) { _, _ -> beginRecording(pose) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } else {
            beginRecording(pose)
        }
    }

    private fun beginRecording(pose: PhonePose) {
        val role = settings.clientRole
        phase = Phase.Recording
        pendingPose = pose
        setBusyUi(true)
        binding.recordingCard.isVisible = true
        binding.cancelRecordButton.isVisible = true
        recorder.start(
            label = pose.shortId,
            task = TrialTask.POSE,
            clientRole = role,
            notes = if (settings.isTrainingPose(pose)) "primary" else "eval_cover",
        )
        binding.recordingTitle.text = getString(R.string.collect_recording_title, pose.displayName)
        countdown = object : CountDownTimer(RECORD_MS, 50) {
            override fun onTick(remaining: Long) {
                if (_binding == null) return
                binding.recordProgress.progress = ((RECORD_MS - remaining) * 100 / RECORD_MS).toInt()
                binding.recordingDetail.text = getString(R.string.collect_recording_samples, recorder.sampleCount)
            }

            override fun onFinish() {
                val trial = recorder.stop()
                workflow.dataset.save(trial)
                finishCapture()
                refresh()
            }
        }.start()
    }

    private fun cancelCapture() {
        countdown?.cancel()
        countdown = null
        if (recorder.isRecording) recorder.cancel()
        finishCapture()
    }

    private fun finishCapture() {
        countdown?.cancel()
        countdown = null
        pendingPose = null
        phase = Phase.Idle
        if (_binding == null) return
        binding.recordingCard.isVisible = false
        binding.recordProgress.progress = 0
        setBusyUi(false)
    }

    private fun setBusyUi(busy: Boolean) {
        if (_binding == null) return
        for (card in cards.values) card.root.isEnabled = !busy
    }

    companion object {
        private const val GET_READY_MS = 4_000L
        private const val RECORD_MS = 2_000L
    }
}
