package edu.iot.phoneangle.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import com.google.android.material.chip.Chip
import edu.iot.phoneangle.MainShellActivity
import edu.iot.phoneangle.ProjectSettings
import edu.iot.phoneangle.R
import edu.iot.phoneangle.data.PhonePose
import edu.iot.phoneangle.data.SyntheticPoseData
// Auto-generated from res/layout/activity_experiments.xml (the layout file is shared with a
// standalone screen, hence the "Activity" in the name).
import edu.iot.phoneangle.databinding.ActivityExperimentsBinding
import edu.iot.phoneangle.ml.ModelSlot
import edu.iot.phoneangle.ml.PoseWorkflow
import edu.iot.phoneangle.ml.SensorConfig
import edu.iot.phoneangle.store.ExperimentRecord
import edu.iot.phoneangle.store.ExperimentStore
import edu.iot.phoneangle.store.LocalDatasetStore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// ---------------------------------------------------------------------------------------
// FILE PURPOSE
//   The "Ablations" tab. An "ablation" experiment = retrain while using only SOME sensors
//   (e.g. gravity only, gyro only) to see which sensors matter. For each sensor
//   configuration it trains a local model, records accuracy/F1 and a confusion matrix, and
//   saves it. It also scores the federated global model if one exists. The user browses
//   results with chips (one per sensor config) and a Local/Global toggle.
//
// Can run in two places: as a tab inside MainShellActivity, or standalone in its own screen
//   (then a toolbar with a back arrow is shown).
//
// THREADING: training is slow, so it runs on `executor` (background thread); views are
//   updated via `activity?.runOnUiThread { }`. `running` prevents overlapping runs.
//
// FRAGMENT LIFECYCLE USED HERE:
//   onCreateView -> onViewCreated (wire buttons, load saved results) -> onResume (refresh)
//   onDestroyView (drop views) -> onDestroy (stop background thread)
//
// SAFE EDIT POINTS
//   - Wording: res/values/strings.xml (exp_* strings). Layout: res/layout/activity_experiments.xml.
//   - Chip captions ("Gravity", "Accel+gyro"...): shortConfigName().
//   - Which sensor configs exist: ml/SensorConfig.kt (not here).
//   - Result text layout: header/note/perClass assembly in renderSelection().
//   - AVOID editing the executor/runOnUiThread/`_binding == null` plumbing.
// ---------------------------------------------------------------------------------------

/**
 * Sensor ablations tab — local / federated confusion matrices per sensor config.
 */
class ExperimentsFragment : Fragment(), Refreshable {

    // View-binding pair (see HomeFragment): views exist only between onCreateView and onDestroyView.
    private var _binding: ActivityExperimentsBinding? = null
    private val binding get() = _binding!!

    // `lateinit` helpers created in onViewCreated (they need a Context).
    private lateinit var dataset: LocalDatasetStore    // saved sensor trials
    private lateinit var experiments: ExperimentStore  // saved experiment results
    private lateinit var workflow: PoseWorkflow        // training / evaluation / models
    private lateinit var settings: ProjectSettings     // user preferences

    private val executor = Executors.newSingleThreadExecutor()   // background thread
    private val running = AtomicBoolean(false)                   // thread-safe "an experiment is running"

    // What the browser currently shows: latest local result per sensor config, and the global
    // result (null if none). `Map<K, V>` = dictionary from K to V.
    private var localByConfig: Map<SensorConfig, ExperimentRecord> = emptyMap()
    private var globalRecord: ExperimentRecord? = null
    // Which sensor config chip is selected.
    private var selectedConfig: SensorConfig = PoseWorkflow.DEFAULT_SENSOR_CONFIG

    // LIFECYCLE 1: inflate layout.
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        _binding = ActivityExperimentsBinding.inflate(inflater, container, false)
        return binding.root
    }

    // LIFECYCLE 2: set up helpers, widgets, and load saved results.
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        dataset = LocalDatasetStore(requireContext())
        experiments = ExperimentStore(requireContext())
        workflow = PoseWorkflow(requireContext())
        settings = ProjectSettings(requireContext())

        // Standalone = hosted by some activity other than the main shell. (`!is` = "is not a".)
        val standalone = activity !is MainShellActivity
        // Only show the toolbar (with back arrow) when standalone; the shell has its own header.
        binding.toolbar.isVisible = standalone
        if (standalone) {
            binding.toolbar.setNavigationOnClickListener {
                // Safe cast; if it's an AppCompatActivity, close it (go back).
                (activity as? AppCompatActivity)?.finish()
            }
        }

        // Sensor-config dropdown, filled with each config's display name.
        binding.sensorConfigSpinner.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            SensorConfig.entries.map { it.displayName },
        )
        binding.sensorConfigSpinner.setSelection(
            SensorConfig.entries.indexOf(PoseWorkflow.DEFAULT_SENSOR_CONFIG),
        )

        // "Seed synthetic data": add fake trials so experiments can run without real collection.
        binding.seedSyntheticButton.setOnClickListener {
            val n = SyntheticPoseData.seedStore(dataset, settings.clientRole, settings.trainingPoses())
            Toast.makeText(requireContext(), getString(R.string.exp_seeded, n), Toast.LENGTH_SHORT).show()
            refreshHistory()
        }

        binding.runExperimentButton.setOnClickListener { runExperiment() }
        binding.runAllAblationsButton.setOnClickListener { runAllAblations() }
        // "Clear": delete all saved experiments and reset what's displayed.
        binding.clearExperimentsButton.setOnClickListener {
            experiments.deleteAll()
            localByConfig = emptyMap()
            globalRecord = null
            rebuildConfigChips()
            renderSelection()
            refreshHistory()
        }

        // Re-render when the Local/Global toggle changes. `_, _, checked`: ignore first two args.
        binding.modelToggle.addOnButtonCheckedListener { _, _, checked ->
            if (checked) renderSelection()
        }
        binding.modelToggle.check(R.id.showLocal)

        loadLatestIntoBrowser()
        refreshHistory()
    }

    // LIFECYCLE 3: visible again.
    override fun onResume() {
        super.onResume()
        refresh()
    }

    // LIFECYCLE 4: drop view references.
    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    // LIFECYCLE 5: stop the background thread.
    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    /** Called by the shell to re-read state. Here that just refreshes the history list. */
    override fun refresh() {
        if (_binding == null) return
        refreshHistory()
    }

    /** "Run" button: train + evaluate ONE sensor config (the one in the dropdown). */
    private fun runExperiment() {
        // Atomically claim `running`; if already true, ignore the tap.
        if (!running.compareAndSet(false, true)) return
        val config = SensorConfig.entries[binding.sensorConfigSpinner.selectedItemPosition]
        setBusy(true)
        executor.execute {
            // runCatching{...}.exceptionOrNull() = null if all went fine, else the error.
            val error = runCatching {
                val local = trainLocal(config, saveModel = true)
                experiments.save(local)
                val global = evalGlobalOrNull()
                if (global != null) experiments.save(global)
                // Update the screen on the UI thread. `return@runOnUiThread` leaves only this lambda.
                activity?.runOnUiThread {
                    if (_binding == null) return@runOnUiThread
                    // listOfNotNull drops null entries (no global result = list of just `local`).
                    mergeIntoBrowser(listOfNotNull(local, global))
                    selectedConfig = config
                    rebuildConfigChips()
                    binding.modelToggle.check(R.id.showLocal)
                    renderSelection()
                    refreshHistory()
                }
            }.exceptionOrNull()
            // Always runs afterwards: reset busy state and show any error.
            activity?.runOnUiThread {
                running.set(false)
                if (_binding == null) return@runOnUiThread
                setBusy(false)
                if (error != null) {
                    binding.resultsText.text =
                        getString(R.string.exp_failed, error.message ?: error.javaClass.simpleName)
                }
            }
        }
    }

    /** "Run all" button: train + evaluate EVERY sensor config in turn. */
    private fun runAllAblations() {
        if (!running.compareAndSet(false, true)) return
        setBusy(true)
        executor.execute {
            val error = runCatching {
                val saved = mutableListOf<ExperimentRecord>()
                for (config in SensorConfig.entries) {
                    // Only the default config's model is stored as THE local model; the rest
                    // are trained just to measure (saveModel = false).
                    val local = trainLocal(config, saveModel = config == PoseWorkflow.DEFAULT_SENSOR_CONFIG)
                    experiments.save(local)
                    saved += local   // `+=` appends to the list
                }
                val global = evalGlobalOrNull()
                if (global != null) {
                    experiments.save(global)
                    saved += global
                }
                activity?.runOnUiThread {
                    if (_binding == null) return@runOnUiThread
                    mergeIntoBrowser(saved)
                    selectedConfig = PoseWorkflow.DEFAULT_SENSOR_CONFIG
                    rebuildConfigChips()
                    binding.modelToggle.check(R.id.showLocal)
                    renderSelection()
                    refreshHistory()
                }
            }.exceptionOrNull()
            activity?.runOnUiThread {
                running.set(false)
                if (_binding == null) return@runOnUiThread
                setBusy(false)
                if (error != null) {
                    binding.resultsText.text =
                        getString(R.string.exp_failed, error.message ?: error.javaClass.simpleName)
                }
            }
        }
    }

    /** Train a local model with the given sensor config; return its measured results. */
    private fun trainLocal(config: SensorConfig, saveModel: Boolean): ExperimentRecord {
        val outcome = workflow.trainBaseline(config, save = saveModel)
        // `?: error("...")` throws an exception with that message if the report is null.
        val report = outcome.report ?: error("No held-out trials yet; record more data")
        return ExperimentStore.fromEval(
            sensorConfig = config,
            trainCount = outcome.trainCount,
            testCount = outcome.testCount,
            trainAccuracy = outcome.bundle.trainAccuracy,
            report = report,
            epochs = outcome.bundle.epochs,
            modelKind = ExperimentStore.KIND_LOCAL,
            notes = "client=${settings.clientRole.name}",
        )
    }

    /** Score the saved global model on held-out data; null if there is none. */
    private fun evalGlobalOrNull(): ExperimentRecord? {
        val bundle = workflow.models.load(ModelSlot.GLOBAL) ?: return null
        val report = workflow.evaluateHoldout(bundle) ?: return null
        return ExperimentStore.fromEval(
            sensorConfig = bundle.sensorConfig,
            trainCount = bundle.trainSampleCount,
            testCount = report.sampleCount,
            trainAccuracy = bundle.trainAccuracy,
            report = report,
            epochs = bundle.epochs,
            modelKind = ExperimentStore.KIND_GLOBAL,
            notes = "round=${bundle.round} contributors=${bundle.contributors.joinToString(",")}",
        )
    }

    /** Add freshly computed records into the in-memory browser data (newest replaces old). */
    private fun mergeIntoBrowser(records: List<ExperimentRecord>) {
        val locals = localByConfig.toMutableMap()   // editable copy of the read-only map
        var global = globalRecord
        for (r in records) {
            when (r.modelKind) {
                ExperimentStore.KIND_GLOBAL -> global = r
                else -> locals[r.sensorConfig] = r
            }
        }
        localByConfig = locals
        globalRecord = global
    }

    /** On startup: load saved experiments and keep the newest of each kind. */
    private fun loadLatestIntoBrowser() {
        val all = experiments.loadAll()   // assumed newest first
        // linkedMapOf keeps insertion order, so chips show in a stable order.
        val locals = linkedMapOf<SensorConfig, ExperimentRecord>()
        var global: ExperimentRecord? = null
        for (r in all) {
            when (r.modelKind) {
                // Keep only the FIRST (newest) global; and the first local per sensor config.
                ExperimentStore.KIND_GLOBAL -> if (global == null) global = r
                else -> if (r.sensorConfig !in locals) locals[r.sensorConfig] = r
            }
        }
        localByConfig = locals
        globalRecord = global
        selectedConfig = locals.keys.firstOrNull() ?: PoseWorkflow.DEFAULT_SENSOR_CONFIG
        rebuildConfigChips()
        renderSelection()
    }

    /** Recreate the row of sensor-config chips (small selectable pills) from current results. */
    private fun rebuildConfigChips() {
        // Detach the listener while we rebuild so we don't trigger it ourselves.
        binding.configChips.setOnCheckedStateChangeListener(null)
        binding.configChips.removeAllViews()
        // Only configs we have results for.
        val configs = SensorConfig.entries.filter { it in localByConfig }
        if (configs.isEmpty()) {
            renderSelection()
            return
        }
        if (selectedConfig !in configs) selectedConfig = configs.first()
        var checkedId = View.NO_ID
        for (config in configs) {
            // Create a Chip view in code. `.apply { }` sets its properties.
            val chip = Chip(requireContext()).apply {
                id = View.generateViewId()          // chips need a unique id to be selectable
                text = shortConfigName(config)
                isCheckable = true
                tag = config                        // stash the config on the chip for later lookup
            }
            binding.configChips.addView(chip)
            if (config == selectedConfig) checkedId = chip.id
        }
        // When the user taps a chip: look up which config it stands for and show it.
        // Each `?: return@...` exits the lambda early if something is unexpectedly null.
        binding.configChips.setOnCheckedStateChangeListener { group, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val chip = group.findViewById<Chip>(id) ?: return@setOnCheckedStateChangeListener
            selectedConfig = chip.tag as? SensorConfig ?: return@setOnCheckedStateChangeListener
            renderSelection()
        }
        if (checkedId != View.NO_ID) binding.configChips.check(checkedId)
    }

    // Short chip captions. EDIT these strings to rename chips. `when` must cover every
    // SensorConfig value; a new config added in SensorConfig.kt needs a new line here.
    private fun shortConfigName(config: SensorConfig): String = when (config) {
        SensorConfig.ALL -> "All"
        SensorConfig.GRAVITY_ONLY -> "Gravity"
        SensorConfig.ACCEL_ONLY -> "Accel"
        SensorConfig.GYRO_ONLY -> "Gyro"
        SensorConfig.ACCEL_GYRO -> "Accel+gyro"
        SensorConfig.GRAVITY_ORIENTATION -> "Grav+rot"
    }

    /** Show the selected result (text + confusion matrix) according to the chip and toggle. */
    private fun renderSelection() {
        val wantGlobal = binding.modelToggle.checkedButtonId == R.id.showGlobal
        // Pick the record: the global one, or the local one for the selected chip (null if none).
        val record = if (wantGlobal) globalRecord else localByConfig[selectedConfig]

        // Nothing to show: print a hint and hide the matrix.
        if (record == null) {
            binding.resultsText.text = if (wantGlobal) {
                getString(R.string.exp_no_global)
            } else {
                getString(R.string.exp_no_selection)
            }
            binding.confusionView.setMatrix(emptyArray())
            binding.confusionLegend.text = ""
            binding.confusionView.isVisible = false
            binding.confusionLegend.isVisible = false
            return
        }

        // Label "Local" or "Global" for the metrics line.
        val kindLabel = if (record.modelKind == ExperimentStore.KIND_GLOBAL) {
            getString(R.string.exp_model_global)
        } else {
            getString(R.string.exp_model_local)
        }
        // Metrics line. Fractions (0..1) are multiplied by 100 to display as percent.
        val header = getString(
            R.string.exp_metrics_line,
            kindLabel,
            record.sensorConfig.displayName,
            record.testAccuracy * 100f,
            record.macroF1 * 100f,
            record.supportedMacroF1 * 100f,
            record.trainCount,
            record.testCount,
        )
        // Extra explanation shown only for global results.
        val note = if (record.modelKind == ExperimentStore.KIND_GLOBAL) {
            "\n" + getString(R.string.exp_global_note, record.sensorConfig.displayName)
        } else {
            ""
        }
        // Per-class lines after a blank line ("\n\n"), if any. "${...}" inserts the value.
        val perClass = if (record.perClassSummary.isBlank()) "" else "\n\n${record.perClassSummary}"
        // Strings can be joined with `+`.
        binding.resultsText.text = header + note + perClass

        // Show the confusion matrix and its legend ("1 = Flat 2 = ...") when data exists.
        if (record.confusion.isNotEmpty()) {
            binding.confusionView.isVisible = true
            binding.confusionLegend.isVisible = true
            binding.confusionView.setMatrix(record.confusion)
            // mapIndexed gives (position, item); fall back to the raw id if the pose is unknown.
            binding.confusionLegend.text = record.classes.mapIndexed { i, id ->
                val name = PhonePose.fromShortId(id)?.displayName ?: id
                "${i + 1} = $name"
            }.joinToString("   ")
        } else {
            binding.confusionView.setMatrix(emptyArray())
            binding.confusionView.isVisible = false
            binding.confusionLegend.isVisible = false
            binding.confusionLegend.text = ""
        }
    }

    /** Update the history list and the "N trials on this phone" line. */
    private fun refreshHistory() {
        val rows = experiments.loadAll()
        // One text line per saved experiment, or a placeholder.
        binding.historyText.text = if (rows.isEmpty()) {
            getString(R.string.exp_history_empty)
        } else {
            rows.joinToString("\n") { it.titleLine() }
        }
        // Total number of trials across all poses.
        val trials = dataset.countByPose().values.sum()
        binding.datasetLine.text = getString(R.string.exp_dataset_line, trials, settings.displayLabel())
    }

    /** Disable the buttons and show the progress bar while an experiment runs. */
    private fun setBusy(busy: Boolean) {
        binding.runExperimentButton.isEnabled = !busy
        binding.runAllAblationsButton.isEnabled = !busy
        binding.seedSyntheticButton.isEnabled = !busy
        binding.expProgress.isVisible = busy
    }
}
