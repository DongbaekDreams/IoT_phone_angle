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
// Auto-generated from res/layout/fragment_collect.xml and item_pose_card.xml
// (every android:id in the XML becomes a property on these "Binding" classes).
import edu.iot.phoneangle.databinding.FragmentCollectBinding
import edu.iot.phoneangle.databinding.ItemPoseCardBinding
import edu.iot.phoneangle.ml.PoseWorkflow
import edu.iot.phoneangle.sensors.SensorCollector

// ---------------------------------------------------------------------------------------
// FILE PURPOSE
//   The "Collect" tab. It shows one card per phone pose (e.g. "flat on table", "upright").
//   Tapping a card records a short sensor trial for that pose: optional 4 s "get ready"
//   countdown, then 2 s of recording. Trials are saved to the phone and later used to train
//   the model on the Model tab. Long-pressing a card deletes that pose's saved trials.
//
// STATE MACHINE (the `phase` variable):
//   Idle -> (tap card) -> GetReady -> Recording -> Idle
//   Idle -> (tap card, pose needs no countdown) -> Recording -> Idle
//   Any phase -> cancel button / leaving the tab -> Idle
//
// FRAGMENT LIFECYCLE USED HERE:
//   onCreateView   inflate XML layout
//   onViewCreated  create helpers, build the pose cards
//   onResume       tab visible: refresh text, START sensors + 250 ms highlight timer
//   onPause        tab hidden: STOP timer, cancel any capture, STOP sensors (saves battery)
//   onDestroyView  drop view references
//
// SAFE EDIT POINTS
//   - Countdown / recording lengths: GET_READY_MS and RECORD_MS in `companion object` (bottom).
//   - All visible wording: res/values/strings.xml (collect_* strings).
//   - Layout, colors, card look: res/layout/fragment_collect.xml, item_pose_card.xml.
//   - Highlight colors for "this pose matches right now": R.color.accent / R.color.line
//     and the stroke widths (2 and 1) in updateMatchHighlights().
//   - Highlight refresh rate: 250L in `ticker` (milliseconds).
//   - The poses themselves (names, how-to-hold text): data/PhonePose.kt.
//   - AVOID editing the recorder/workflow calls or the phase logic unless you understand them.
// ---------------------------------------------------------------------------------------

/**
 * Collect tab: pose holds (class project).
 */
class CollectFragment : Fragment(), Refreshable {

    // Safe view-binding pair: `_binding` is nullable and only valid between onCreateView and
    // onDestroyView; `binding` is a getter that asserts non-null (`!!`).
    private var _binding: FragmentCollectBinding? = null
    private val binding get() = _binding!!

    // `lateinit var` = assigned later (in onViewCreated) because they need a Context.
    private lateinit var settings: ProjectSettings      // saved user preferences
    private lateinit var workflow: PoseWorkflow         // dataset + model helper functions
    private lateinit var collector: SensorCollector     // listens to the phone's motion sensors

    // Records sensor samples into a Trial while a capture is in progress.
    private val recorder = TrialRecorder()
    // Android timer used for countdown and recording; `?` = null when none is running.
    private var countdown: CountDownTimer? = null
    // Current stage of the capture state machine (see header comment).
    private var phase: Phase = Phase.Idle
    // Pose being captured right now (null when idle).
    private var pendingPose: PhonePose? = null
    // Latest gravity vector (3 numbers x,y,z) from the sensors, used to tell if the phone is
    // currently held in a given pose. Null until the first sensor reading arrives.
    private var latestGravity: FloatArray3? = null
    // Map from each pose to the bindings of its card view, so we can update cards later.
    // `mutableMapOf` = a dictionary that can be changed.
    private val cards = mutableMapOf<PhonePose, ItemPoseCardBinding>()
    // A Handler on the main (UI) thread lets us schedule code to run later.
    private val handler = Handler(Looper.getMainLooper())

    // The three stages of capture. Nested `private enum class` = a closed set of named values.
    private enum class Phase { Idle, GetReady, Recording }

    // A repeating job. `object : Runnable { ... }` creates an anonymous object implementing
    // Runnable (something with a run() method). Every 250 ms it updates the card highlights
    // and re-schedules itself with postDelayed.
    private val ticker = object : Runnable {
        override fun run() {
            updateMatchHighlights()
            handler.postDelayed(this, 250L) // `this` = this same Runnable; L = Long number
        }
    }

    // LIFECYCLE 1: inflate the XML layout into Views.
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        _binding = FragmentCollectBinding.inflate(inflater, container, false)
        return binding.root
    }

    // LIFECYCLE 2: views exist; set up helpers and listeners.
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ctx = requireContext()
        settings = ProjectSettings(ctx)
        workflow = PoseWorkflow(ctx)
        // SensorCollector takes a lambda `{ sample -> ... }` that runs for every sensor reading.
        collector = SensorCollector(ctx) { sample ->
            // `?:` (Elvis) = "use the left value unless it is null, then try the next".
            // So: prefer gravity, else raw accelerometer, else keep the previous value.
            latestGravity = sample.gravity ?: sample.accel ?: latestGravity
            // Only feed samples into the recorder while a recording is in progress.
            if (recorder.isRecording) recorder.offer(sample)
        }

        // Cancel button on the recording card.
        binding.cancelRecordButton.setOnClickListener { cancelCapture() }

        buildPoseCards()
    }

    // LIFECYCLE 3: visible again. Start sensors and the highlight timer.
    override fun onResume() {
        super.onResume()
        refresh()
        collector.start()
        handler.post(ticker)
    }

    // LIFECYCLE 4: leaving the tab. Stop everything that uses battery / timers.
    override fun onPause() {
        handler.removeCallbacks(ticker)
        cancelCapture()
        collector.stop()
        super.onPause()
    }

    // LIFECYCLE 5: the views are going away. Clear references to avoid leaks.
    override fun onDestroyView() {
        cards.clear()
        _binding = null
        super.onDestroyView()
    }

    /** Re-reads saved trial counts and updates all the text on screen. */
    override fun refresh() {
        // Skip if the views don't currently exist.
        if (_binding == null) return

        val role = settings.clientRole
        val status = workflow.status(role)
        // "Primary" poses are the ones used to train; others are extra "cover" poses for testing.
        val primaryPoses = settings.trainingPoses()
        // `sumOf { ... }` adds up a number computed per item; `?: 0` = 0 if the pose has no entry.
        val primaryTotal = primaryPoses.sumOf { status.perPose[it] ?: 0 }
        val coverTotal = status.totalTrials - primaryTotal
        // getString(id, a, b...) fills %s / %d placeholders in strings.xml.
        binding.collectStatus.text = getString(R.string.collect_status, settings.displayLabel(), status.totalTrials)
        binding.collectStatusDetail.text = getString(
            R.string.collect_status_detail,
            primaryTotal,
            coverTotal,
            status.trainable,
        )
        // Guidance text: "all done" or a list like "Flat x3, Upright x2" of what is still needed.
        binding.collectGuidance.text = if (status.needed.isEmpty()) {
            getString(R.string.collect_guidance_done)
        } else {
            getString(
                R.string.collect_guidance_need,
                // `{ (pose, n) -> ... }` unpacks each pair into two names. "${...}" inserts values into text.
                status.needed.joinToString(", ") { (pose, n) -> "${pose.displayName} x$n" },
            )
        }
        // Update the "count / limit" text on every pose card.
        for (pose in PhonePose.entries) {
            // `?: continue` = if there is no card for this pose, skip to the next pose.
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

    /** Creates one tappable card per pose inside the grid (called once). */
    private fun buildPoseCards() {
        binding.poseGrid.removeAllViews()
        cards.clear()
        // 6dp converted to pixels using the screen density. Edit the 6 for tighter/looser cards.
        val margin = (6 * resources.displayMetrics.density).toInt()
        for (pose in PhonePose.entries) {
            // Inflate one card layout (item_pose_card.xml) and fill in its text.
            val card = ItemPoseCardBinding.inflate(layoutInflater, binding.poseGrid, false)
            card.poseTitle.text = pose.displayName
            card.poseHow.text = pose.howToHold
            // Grid placement: any row, and one column that stretches equally (weight 1f).
            // `.apply { ... }` then adjusts size and margins on the new object.
            val lp = GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED),
                GridLayout.spec(GridLayout.UNDEFINED, 1f),
            ).apply {
                width = 0 // 0 + weight = share the row's width evenly
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                setMargins(margin, margin, margin, margin)
            }
            card.root.layoutParams = lp
            // Tap = start capture. `{ ... }` after setOnClickListener is the lambda run on tap.
            card.root.setOnClickListener { onPoseTapped(pose) }
            // Long-press = offer to delete this pose's data (only when not capturing).
            card.root.setOnLongClickListener {
                if (phase == Phase.Idle) promptDeletePose(pose)
                true // `true` = "I handled it" (last expression of a lambda is its result)
            }
            binding.poseGrid.addView(card.root)
            cards[pose] = card // remember the card so refresh() can update it
        }
    }

    /** Long-press a pose card → clear that pose's trials on this device (one identity per phone). */
    private fun promptDeletePose(pose: PhonePose) {
        val count = workflow.dataset.countByPose(null)[pose] ?: 0
        // Nothing saved: just show an informational popup and stop.
        if (count == 0) {
            // AlertDialog.Builder uses "method chaining": each .setX() returns the builder.
            AlertDialog.Builder(requireContext())
                .setTitle(pose.displayName)
                .setMessage(R.string.collect_delete_none)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        // Otherwise ask for confirmation, then delete.
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.collect_delete_title, pose.displayName))
            .setMessage(getString(R.string.collect_delete_confirm, count, pose.displayName))
            // Trailing lambda = runs when OK is pressed. `_, _` ignores its two unused parameters.
            .setPositiveButton(R.string.collect_delete_confirm_action) { _, _ ->
                val n = workflow.dataset.deletePoseTrials(pose, clientRole = null)
                // Toast = small temporary message at the bottom of the screen.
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

    /**
     * Runs every 250 ms: outlines the card(s) that match how the phone is currently held,
     * and prints "matches now" on them. Does nothing while a capture is in progress.
     */
    private fun updateMatchHighlights() {
        if (_binding == null || phase != Phase.Idle) return
        val g = latestGravity // local copy so it can't change between our null-check and use
        val accent = ContextCompat.getColor(requireContext(), R.color.accent)
        val line = ContextCompat.getColor(requireContext(), R.color.line)
        val density = resources.displayMetrics.density
        // `for ((pose, card) in cards)` loops over a map, unpacking key and value.
        for ((pose, card) in cards) {
            // `g != null && ...`: Kotlin knows g is non-null on the right of &&.
            val matches = g != null && pose.matchScore(g) >= PhonePose.MATCH_THRESHOLD
            card.root.strokeColor = if (matches) accent else line
            card.root.strokeWidth = ((if (matches) 2 else 1) * density).toInt()
            card.poseMatch.text = if (matches) getString(R.string.collect_matches_now) else ""
        }
    }

    /** User tapped a pose card. Ignored if a capture is already running. */
    private fun onPoseTapped(pose: PhonePose) {
        if (phase != Phase.Idle) return
        // Some poses show a countdown first so the user has time to position the phone.
        if (pose.needsGetReady) startGetReady(pose) else maybeWarnThenRecord(pose)
    }

    /** Phase GetReady: show a countdown so the user can place the phone. */
    private fun startGetReady(pose: PhonePose) {
        pendingPose = pose
        phase = Phase.GetReady
        setBusyUi(true) // disable the cards
        binding.recordingCard.isVisible = true
        binding.recordingTitle.text = getString(R.string.collect_ready_title, pose.displayName)
        binding.cancelRecordButton.isVisible = true
        // Anonymous CountDownTimer subclass: (total ms, tick interval ms). onTick runs every
        // 200 ms, onFinish at the end. `.start()` begins counting.
        countdown = object : CountDownTimer(GET_READY_MS, 200) {
            override fun onTick(remaining: Long) {
                if (_binding == null) return
                // Round remaining time up to whole seconds, never showing less than 1.
                val secs = ((remaining + 999) / 1000).toInt().coerceAtLeast(1)
                binding.recordingDetail.text = getString(R.string.collect_ready_detail, secs)
                // Progress bar 0..100 = fraction of the countdown elapsed.
                binding.recordProgress.progress = ((GET_READY_MS - remaining) * 100 / GET_READY_MS).toInt()
            }

            override fun onFinish() {
                // `?: return cancelCapture()`: if somehow no pose is pending, cancel and leave.
                val target = pendingPose ?: return cancelCapture()
                maybeWarnThenRecord(target)
            }
        }.start()
    }

    /**
     * Before recording, check the phone really is in the requested pose. If not, warn and let
     * the user choose "record anyway" or cancel. If it matches, start recording straight away.
     */
    private fun maybeWarnThenRecord(pose: PhonePose) {
        val g = latestGravity
        if (g != null && pose.matchScore(g) < PhonePose.MATCH_THRESHOLD) {
            // Mismatch: go back to idle and show a confirmation popup.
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

    /** Phase Recording: capture sensor samples for RECORD_MS, then save the trial. */
    private fun beginRecording(pose: PhonePose) {
        val role = settings.clientRole
        phase = Phase.Recording
        pendingPose = pose
        setBusyUi(true)
        binding.recordingCard.isVisible = true
        binding.cancelRecordButton.isVisible = true
        // Tell the recorder what we're recording. `name = value` are named arguments.
        // notes tags whether this pose is used for training ("primary") or only testing.
        recorder.start(
            label = pose.shortId,
            task = TrialTask.POSE,
            clientRole = role,
            notes = if (settings.isTrainingPose(pose)) "primary" else "eval_cover",
        )
        binding.recordingTitle.text = getString(R.string.collect_recording_title, pose.displayName)
        // Same timer pattern as above, ticking every 50 ms for a smooth progress bar.
        countdown = object : CountDownTimer(RECORD_MS, 50) {
            override fun onTick(remaining: Long) {
                if (_binding == null) return
                binding.recordProgress.progress = ((RECORD_MS - remaining) * 100 / RECORD_MS).toInt()
                binding.recordingDetail.text = getString(R.string.collect_recording_samples, recorder.sampleCount)
            }

            override fun onFinish() {
                // Time is up: stop recording, store the trial on disk, reset UI, update counts.
                val trial = recorder.stop()
                workflow.dataset.save(trial)
                finishCapture()
                refresh()
            }
        }.start()
    }

    /** Abort any countdown/recording and discard unsaved data. */
    private fun cancelCapture() {
        // `?.` = safe call: only runs if `countdown` is not null.
        countdown?.cancel()
        countdown = null
        if (recorder.isRecording) recorder.cancel()
        finishCapture()
    }

    /** Return to the Idle state and hide the recording card. */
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

    /** While capturing, disable all pose cards so a second capture can't start. */
    private fun setBusyUi(busy: Boolean) {
        if (_binding == null) return
        for (card in cards.values) card.root.isEnabled = !busy
    }

    // Constants shared by the class (like Java `static final`). `4_000L` = 4000 as a Long;
    // underscores are just for readability. Values are in milliseconds.
    companion object {
        private const val GET_READY_MS = 4_000L // length of the "get ready" countdown
        private const val RECORD_MS = 2_000L    // length of each recording
    }
}
