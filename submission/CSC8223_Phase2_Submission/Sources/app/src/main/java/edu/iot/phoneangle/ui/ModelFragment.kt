package edu.iot.phoneangle.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import com.google.android.material.progressindicator.LinearProgressIndicator
import edu.iot.phoneangle.ProjectSettings
import edu.iot.phoneangle.R
import edu.iot.phoneangle.data.PhonePose
// Auto-generated from res/layout/fragment_model.xml and item_metric_row.xml.
import edu.iot.phoneangle.databinding.FragmentModelBinding
import edu.iot.phoneangle.databinding.ItemMetricRowBinding
import edu.iot.phoneangle.ml.EvaluationReport
import edu.iot.phoneangle.ml.InferenceEngine
import edu.iot.phoneangle.ml.ModelSlot
import edu.iot.phoneangle.ml.PoseModelBundle
import edu.iot.phoneangle.ml.PoseWorkflow
import edu.iot.phoneangle.ml.SensorConfig
import edu.iot.phoneangle.sensors.SensorCollector
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// ---------------------------------------------------------------------------------------
// FILE PURPOSE
//   The "Model" tab. Three jobs:
//     1. TRAIN a local pose-classifier from the trials collected on the Collect tab.
//     2. SHOW how good it is on held-out data (accuracy, per-pose F1 bars, confusion matrix).
//     3. LIVE TEST: turn on the sensors and show what pose the model predicts right now.
//
// THREADING (important for beginners):
//   Android only lets the UI thread touch views, and the UI thread must never do slow work
//   (it would freeze the screen). So training/evaluation runs on `executor` (a background
//   thread), and results are posted back with `activity?.runOnUiThread { ... }`.
//
// FRAGMENT LIFECYCLE USED HERE:
//   onCreateView -> onViewCreated (wire widgets) -> onResume (refresh)
//   onPause (turn live test off) -> onDestroyView (stop timers/sensors, drop views)
//   onDestroy (final: shut down the background thread)
//
// SAFE EDIT POINTS
//   - Wording: res/values/strings.xml (model_* strings).
//   - Layout/colors: res/layout/fragment_model.xml, item_metric_row.xml.
//   - Live update speed: 200L in `liveTicker` (milliseconds).
//   - "★ " marker for training poses in renderPoseResults().
//   - Percent formatting: `* 100` conversions to display fractions as percentages.
//   - AVOID editing the executor / AtomicBoolean / runOnUiThread plumbing, or the
//     `if (_binding == null) return` guards: they prevent crashes after leaving the screen.
// ---------------------------------------------------------------------------------------

/**
 * Train the local pose baseline, show held-out metrics, and run a live test (class project).
 */
class ModelFragment : Fragment(), Refreshable {

    // View-binding pair (see HomeFragment): valid only between onCreateView and onDestroyView.
    private var _binding: FragmentModelBinding? = null
    private val binding get() = _binding!!

    private lateinit var settings: ProjectSettings      // user preferences
    private lateinit var workflow: PoseWorkflow         // training/evaluation/model storage
    private lateinit var collector: SensorCollector     // live sensor feed for the live test
    // Runs the trained model on sensor windows. `null` = no model loaded yet.
    private val engine = InferenceEngine(null)

    // Single background thread for slow work (training, evaluating).
    private val executor = Executors.newSingleThreadExecutor()
    // Thread-safe true/false flag: is training running? Stops double-starting training.
    private val training = AtomicBoolean(false)
    // Posts work to the UI thread on a schedule (used for the live-update timer).
    private val handler = Handler(Looper.getMainLooper())
    // Map from pose to its live probability-bar row, so renderPoseLive() can update them.
    private val poseLiveRows = mutableMapOf<PhonePose, ItemMetricRowBinding>()
    // Is the live test switched on?
    private var liveOn = false

    // Repeating job: updates live prediction display every 200 ms while the live test is on.
    // `object : Runnable` = anonymous object with a run() function; it re-posts itself.
    private val liveTicker = object : Runnable {
        override fun run() {
            renderPoseLive()
            handler.postDelayed(this, 200L)
        }
    }

    // LIFECYCLE 1: turn XML into views.
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        _binding = FragmentModelBinding.inflate(inflater, container, false)
        return binding.root
    }

    // LIFECYCLE 2: wire everything up once the views exist.
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ctx = requireContext()
        settings = ProjectSettings(ctx)
        workflow = PoseWorkflow(ctx)
        // Lambda `{ sample -> ... }` receives each sensor reading; only feed the model if live test is on.
        collector = SensorCollector(ctx) { sample ->
            if (liveOn) engine.offer(sample)
        }

        // Dropdown (spinner) of sensor-configuration choices. `.map { it.displayName }`
        // turns each SensorConfig into its display text (`it` = current item).
        binding.sensorConfigSpinner.adapter = ArrayAdapter(
            ctx,
            android.R.layout.simple_spinner_dropdown_item,
            SensorConfig.entries.map { it.displayName },
        )
        // Pre-select the default configuration.
        binding.sensorConfigSpinner.setSelection(
            SensorConfig.entries.indexOf(PoseWorkflow.DEFAULT_SENSOR_CONFIG),
        )
        // "Advanced" button shows/hides an extra section and flips its own label.
        binding.advancedToggle.setOnClickListener {
            val show = !binding.advancedSection.isVisible
            binding.advancedSection.isVisible = show
            binding.advancedToggle.setText(if (show) R.string.model_advanced_hide else R.string.model_advanced_show)
        }
        binding.trainButton.setOnClickListener { runTraining() }
        binding.trainButton.setText(R.string.model_train)

        // Explanation text listing which poses the model trains on. joinToString glues items
        // together with ", " between them.
        val primary = settings.trainingPoses().joinToString(", ") { it.displayName }
        binding.modelExplain.text = getString(R.string.model_explain_poses, primary)

        // Create one live probability-bar row per pose and remember it in the map.
        for (pose in PhonePose.entries) {
            val row = ItemMetricRowBinding.inflate(layoutInflater, binding.liveBars, false)
            row.metricName.text = pose.displayName
            binding.liveBars.addView(row.root)
            poseLiveRows[pose] = row
        }
        // Toggle between "baseline" (trained here) and "global" (federated) model for the
        // live test; default to global if one exists.
        binding.liveModelToggle.check(
            if (workflow.models.has(ModelSlot.GLOBAL)) R.id.liveUseGlobal else R.id.liveUseBaseline,
        )
        // `_, _, isChecked` = ignore the first two lambda parameters, use only the third.
        binding.liveModelToggle.addOnButtonCheckedListener { _, _, isChecked ->
            if (isChecked) loadLiveModel()
        }
        // `{ _, on -> ... }`: `on` is true when the user flips the switch on.
        binding.liveSwitch.setOnCheckedChangeListener { _, on -> setLive(on) }
    }

    // LIFECYCLE 3: tab visible again; recompute everything shown.
    override fun onResume() {
        super.onResume()
        refresh()
    }

    // LIFECYCLE 4: leaving the tab; switch the live test off (also stops sensors).
    // `_binding?.liveSwitch?.isChecked = false`: safe-call chain, does nothing if views are gone.
    override fun onPause() {
        _binding?.liveSwitch?.isChecked = false
        super.onPause()
    }

    // LIFECYCLE 5: views destroyed. Stop timers/sensors and drop references.
    override fun onDestroyView() {
        handler.removeCallbacks(liveTicker)
        collector.stop()
        poseLiveRows.clear()
        _binding = null
        super.onDestroyView()
    }

    // LIFECYCLE 6: the whole fragment is finished. Stop the background thread.
    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    /** Recompute data status text, held-out results (in background), and live model. */
    override fun refresh() {
        if (_binding == null) return
        // Can't press Train while it is already running.
        binding.trainButton.isEnabled = !training.get()
        val role = settings.clientRole
        val status = workflow.status(role)
        val primary = settings.trainingPoses()
        val primaryTotal = primary.sumOf { status.perPose[it] ?: 0 }
        val coverTotal = status.totalTrials - primaryTotal
        // Build a line like "Flat 12 · Upright 10". "$x" and "${expr}" insert values in text.
        val perPoseLine = primary.joinToString(" · ") { pose ->
            "${pose.displayName} ${status.perPose[pose] ?: 0}"
        }
        // Choose a status message: `when { condition -> value }` = if / else-if chain.
        binding.modelDataStatus.text = when {
            status.totalTrials == 0 -> getString(R.string.model_status_none)
            !status.ready -> getString(R.string.model_status_few_pose, status.trainable, PoseWorkflow.MIN_TOTAL_EXAMPLES)
            else -> getString(R.string.model_status_ready, status.totalTrials)
        }
        if (status.totalTrials > 0) {
            // Two strings joined with "+"; "\n\n" is a blank line between them.
            binding.modelExplain.text = getString(
                R.string.model_status_detail,
                primaryTotal,
                perPoseLine,
                coverTotal,
                status.trainable,
            ) + "\n\n" + getString(
                R.string.model_explain_poses,
                primary.joinToString(", ") { it.displayName },
            )
        }
        // Load the saved trained model (or null if none yet).
        val baseline = workflow.models.load(ModelSlot.LOCAL_BASELINE)
        if (baseline == null) {
            showEmptyResults()
        } else {
            // Evaluating can be slow, so do it on the background thread.
            executor.execute {
                // runCatching captures any exception into a result instead of crashing.
                val outcome = runCatching { workflow.evaluateHoldout(baseline) }
                // Jump back to the UI thread to touch views.
                activity?.runOnUiThread {
                    // `return@runOnUiThread` leaves just this lambda; fragment may be gone already.
                    if (_binding == null) return@runOnUiThread
                    outcome.onSuccess { report ->
                        renderPoseResults(baseline, report, baseline.trainSampleCount, report?.sampleCount ?: 0)
                    }.onFailure { e ->
                        // Show the error message (or its class name) and hide chart widgets.
                        binding.resultSummary.text = getString(
                            R.string.model_results_eval_failed,
                            e.message ?: e.javaClass.simpleName,
                        )
                        binding.perClassContainer.removeAllViews()
                        binding.confusionTitle.isVisible = false
                        binding.confusionView.isVisible = false
                        binding.confusionLegend.isVisible = false
                    }
                }
            }
        }
        loadLiveModel()
    }

    /** Start training on a background thread. */
    private fun runTraining() {
        // compareAndSet(false, true): atomically flip to "training"; if it was already true, quit.
        if (!training.compareAndSet(false, true)) return
        // Read the chosen sensor configuration; fall back to default if the index is invalid.
        val config = SensorConfig.entries.getOrElse(binding.sensorConfigSpinner.selectedItemPosition) {
            PoseWorkflow.DEFAULT_SENSOR_CONFIG
        }
        binding.trainButton.isEnabled = false
        binding.trainProgress.isVisible = true   // show the spinner/progress bar
        executor.execute {
            // Slow part, off the UI thread.
            val outcome = runCatching { workflow.trainBaseline(config) }
            activity?.runOnUiThread {
                training.set(false)
                if (_binding == null) return@runOnUiThread
                binding.trainButton.isEnabled = true
                binding.trainProgress.isVisible = false
                outcome.onSuccess {
                    refresh() // re-evaluate and redraw with the new model
                }.onFailure { e ->
                    binding.resultSummary.text = getString(R.string.model_train_failed, e.message ?: "unknown error")
                }
            }
        }
    }

    /** No trained model yet: show the placeholder text and hide chart widgets. */
    private fun showEmptyResults() {
        binding.resultSummary.setText(R.string.model_results_empty)
        binding.perClassContainer.removeAllViews()
        binding.confusionTitle.isVisible = false
        binding.confusionView.isVisible = false
        binding.confusionLegend.isVisible = false
    }

    /** Draw summary text, per-pose F1 bars and confusion matrix from an evaluation report. */
    private fun renderPoseResults(bundle: PoseModelBundle, report: EvaluationReport?, trainN: Int, testN: Int) {
        binding.perClassContainer.removeAllViews()
        // `report` is nullable (`?`): null means there was no held-out test data.
        if (report == null) {
            binding.resultSummary.text = getString(R.string.model_results_no_test, trainN, bundle.sensorConfig.displayName)
            binding.confusionTitle.isVisible = false
            binding.confusionView.isVisible = false
            binding.confusionLegend.isVisible = false
            return // after the null check Kotlin treats `report` as non-null below
        }
        val primary = settings.trainingPoses()
        // Mean F1 score (a 0..1 quality number) for training poses vs the remaining poses.
        val primaryF1 = report.meanF1(primary)
        val otherF1 = report.meanF1(PhonePose.entries.filterNot { it in primary }.toSet())
        binding.resultSummary.text = getString(
            R.string.model_results_summary_split,
            trainN,
            testN,
            bundle.sensorConfig.displayName,
            report.accuracy * 100f,   // fractions -> percentages for display
            report.macroF1 * 100f,
            primaryF1 * 100f,
            otherF1 * 100f,
            settings.clientId,
        )
        // One row per pose: name (with ★ if it's a training pose), a bar, and a number.
        for (m in report.perClass) {
            val row = ItemMetricRowBinding.inflate(layoutInflater, binding.perClassContainer, false)
            val star = if (m.pose in primary) "★ " else ""
            row.metricName.text = "$star${m.pose.displayName}"
            setBar(row.metricBar, (m.f1 * 100).toInt())
            row.metricValue.text = getString(R.string.model_class_value, m.f1 * 100f, m.support)
            binding.perClassContainer.addView(row.root)
        }
        // Show the confusion matrix and a legend such as "1 = Flat   2 = Upright".
        binding.confusionTitle.isVisible = true
        binding.confusionView.isVisible = true
        binding.confusionLegend.isVisible = true
        binding.confusionView.setMatrix(report.confusion)
        binding.confusionLegend.text = report.classes.withIndex()
            .joinToString("   ") { (i, pose) -> "${i + 1} = ${pose.displayName}" }
    }

    /** Pick baseline or global model per the toggle and hand it to the live inference engine. */
    private fun loadLiveModel() {
        if (_binding == null) return
        val slot = if (binding.liveModelToggle.checkedButtonId == R.id.liveUseGlobal) {
            ModelSlot.GLOBAL
        } else {
            ModelSlot.LOCAL_BASELINE
        }
        engine.setModel(workflow.models.load(slot))
        engine.clearBuffer() // forget old sensor samples
        if (!engine.hasModel) {
            // No model in that slot: say so and zero the bars.
            binding.livePose.text = getString(R.string.model_live_no_model)
            binding.liveConfidence.text = ""
            poseLiveRows.values.forEach {
                setBar(it.metricBar, 0)
                it.metricValue.text = ""
            }
        }
    }

    /** Turn the live test on or off (called by the switch). */
    private fun setLive(on: Boolean) {
        if (_binding == null || on == liveOn) return
        liveOn = on
        if (on) {
            loadLiveModel()
            collector.start()
            handler.post(liveTicker)
        } else {
            handler.removeCallbacks(liveTicker)
            collector.stop()
            engine.clearBuffer()
            if (engine.hasModel) {
                binding.livePose.text = getString(R.string.model_live_off)
                binding.liveConfidence.text = ""
            }
        }
    }

    /** Ask the model for its current prediction and update the live bars and labels. */
    private fun renderPoseLive() {
        if (_binding == null || !engine.hasModel) return
        // `.getOrNull()` converts a failed prediction into null instead of crashing.
        val pred = runCatching { engine.predict() }.getOrNull()
        if (pred == null) {
            // Not enough sensor data collected yet.
            binding.livePose.text = getString(R.string.model_live_warming)
            binding.liveConfidence.text = ""
            return
        }
        binding.livePose.text = pred.pose.displayName
        binding.liveConfidence.text = getString(R.string.model_live_confidence, pred.confidence * 100f)
        // Update each pose's bar with its predicted probability (0..1 -> 0..100).
        for ((pose, row) in poseLiveRows) {
            val p = pred.probabilities[pose] ?: 0f
            setBar(row.metricBar, (p * 100).toInt())
            row.metricValue.text = getString(R.string.percent_format, p * 100f)
        }
    }

    /** Set a progress bar to a 0..100 value without animation. */
    private fun setBar(bar: LinearProgressIndicator, value: Int) {
        bar.isIndeterminate = false
        // coerceIn clamps the number into 0..100.
        bar.setProgressCompat(value.coerceIn(0, 100), false)
    }
}
