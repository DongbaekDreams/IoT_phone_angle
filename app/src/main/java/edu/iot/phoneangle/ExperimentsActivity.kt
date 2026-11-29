package edu.iot.phoneangle

import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.chip.Chip
import edu.iot.phoneangle.data.PhonePose
import edu.iot.phoneangle.data.SyntheticPoseData
import edu.iot.phoneangle.databinding.ActivityExperimentsBinding
import edu.iot.phoneangle.ml.ModelSlot
import edu.iot.phoneangle.ml.PoseWorkflow
import edu.iot.phoneangle.ml.SensorConfig
import edu.iot.phoneangle.store.ExperimentRecord
import edu.iot.phoneangle.store.ExperimentStore
import edu.iot.phoneangle.store.LocalDatasetStore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Section 3 — sensor ablations with tabbed local / federated confusion matrices.
 */
class ExperimentsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityExperimentsBinding
    private lateinit var dataset: LocalDatasetStore
    private lateinit var experiments: ExperimentStore
    private lateinit var workflow: PoseWorkflow
    private lateinit var settings: ProjectSettings

    private val executor = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)

    /** Latest local ablation per sensor config (for the chip strip). */
    private var localByConfig: Map<SensorConfig, ExperimentRecord> = emptyMap()
    private var globalRecord: ExperimentRecord? = null
    private var selectedConfig: SensorConfig = PoseWorkflow.DEFAULT_SENSOR_CONFIG

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityExperimentsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        dataset = LocalDatasetStore(this)
        experiments = ExperimentStore(this)
        workflow = PoseWorkflow(this)
        settings = ProjectSettings(this)

        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.sensorConfigSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            SensorConfig.entries.map { it.displayName },
        )
        binding.sensorConfigSpinner.setSelection(
            SensorConfig.entries.indexOf(PoseWorkflow.DEFAULT_SENSOR_CONFIG),
        )

        binding.seedSyntheticButton.setOnClickListener {
            val n = SyntheticPoseData.seedStore(dataset, settings.clientRole, settings.trainingPoses())
            Toast.makeText(this, getString(R.string.exp_seeded, n), Toast.LENGTH_SHORT).show()
            refreshHistory()
        }

        binding.runExperimentButton.setOnClickListener { runExperiment() }
        binding.runAllAblationsButton.setOnClickListener { runAllAblations() }
        binding.clearExperimentsButton.setOnClickListener {
            experiments.deleteAll()
            localByConfig = emptyMap()
            globalRecord = null
            rebuildConfigChips()
            renderSelection()
            refreshHistory()
        }

        binding.modelToggle.addOnButtonCheckedListener { _, _, checked ->
            if (checked) renderSelection()
        }
        binding.modelToggle.check(R.id.showLocal)

        loadLatestIntoBrowser()
        refreshHistory()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun runExperiment() {
        if (!running.compareAndSet(false, true)) return
        val config = SensorConfig.entries[binding.sensorConfigSpinner.selectedItemPosition]
        setBusy(true)
        executor.execute {
            val error = runCatching {
                val local = trainLocal(config, saveModel = true)
                experiments.save(local)
                val global = evalGlobalOrNull()
                if (global != null) experiments.save(global)
                runOnUiThread {
                    mergeIntoBrowser(listOfNotNull(local, global))
                    selectedConfig = config
                    rebuildConfigChips()
                    binding.modelToggle.check(R.id.showLocal)
                    renderSelection()
                    refreshHistory()
                }
            }.exceptionOrNull()
            runOnUiThread {
                running.set(false)
                setBusy(false)
                if (error != null) {
                    binding.resultsText.text =
                        getString(R.string.exp_failed, error.message ?: error.javaClass.simpleName)
                }
            }
        }
    }

    private fun runAllAblations() {
        if (!running.compareAndSet(false, true)) return
        setBusy(true)
        executor.execute {
            val error = runCatching {
                val saved = mutableListOf<ExperimentRecord>()
                for (config in SensorConfig.entries) {
                    val local = trainLocal(config, saveModel = config == PoseWorkflow.DEFAULT_SENSOR_CONFIG)
                    experiments.save(local)
                    saved += local
                }
                val global = evalGlobalOrNull()
                if (global != null) {
                    experiments.save(global)
                    saved += global
                }
                runOnUiThread {
                    mergeIntoBrowser(saved)
                    selectedConfig = PoseWorkflow.DEFAULT_SENSOR_CONFIG
                    rebuildConfigChips()
                    binding.modelToggle.check(R.id.showLocal)
                    renderSelection()
                    refreshHistory()
                }
            }.exceptionOrNull()
            runOnUiThread {
                running.set(false)
                setBusy(false)
                if (error != null) {
                    binding.resultsText.text =
                        getString(R.string.exp_failed, error.message ?: error.javaClass.simpleName)
                }
            }
        }
    }

    private fun trainLocal(config: SensorConfig, saveModel: Boolean): ExperimentRecord {
        val outcome = workflow.trainBaseline(config, save = saveModel)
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

    /** Score the federated global already on this phone (does not retrain). */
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

    private fun mergeIntoBrowser(records: List<ExperimentRecord>) {
        val locals = localByConfig.toMutableMap()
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

    private fun loadLatestIntoBrowser() {
        val all = experiments.loadAll()
        val locals = linkedMapOf<SensorConfig, ExperimentRecord>()
        var global: ExperimentRecord? = null
        // Newest first — keep first seen per key.
        for (r in all) {
            when (r.modelKind) {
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

    private fun rebuildConfigChips() {
        binding.configChips.setOnCheckedStateChangeListener(null)
        binding.configChips.removeAllViews()
        val configs = SensorConfig.entries.filter { it in localByConfig }
        if (configs.isEmpty()) {
            renderSelection()
            return
        }
        if (selectedConfig !in configs) selectedConfig = configs.first()
        var checkedId = View.NO_ID
        for (config in configs) {
            val chip = Chip(this).apply {
                id = View.generateViewId()
                text = shortConfigName(config)
                isCheckable = true
                tag = config
            }
            binding.configChips.addView(chip)
            if (config == selectedConfig) checkedId = chip.id
        }
        binding.configChips.setOnCheckedStateChangeListener { group, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val chip = group.findViewById<Chip>(id) ?: return@setOnCheckedStateChangeListener
            selectedConfig = chip.tag as? SensorConfig ?: return@setOnCheckedStateChangeListener
            renderSelection()
        }
        if (checkedId != View.NO_ID) binding.configChips.check(checkedId)
    }

    private fun shortConfigName(config: SensorConfig): String = when (config) {
        SensorConfig.ALL -> "All"
        SensorConfig.GRAVITY_ONLY -> "Gravity"
        SensorConfig.ACCEL_ONLY -> "Accel"
        SensorConfig.GYRO_ONLY -> "Gyro"
        SensorConfig.ACCEL_GYRO -> "Accel+gyro"
        SensorConfig.GRAVITY_ORIENTATION -> "Grav+rot"
    }

    private fun renderSelection() {
        val wantGlobal = binding.modelToggle.checkedButtonId == R.id.showGlobal
        val record = if (wantGlobal) {
            globalRecord
        } else {
            localByConfig[selectedConfig]
        }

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

        val kindLabel = if (record.modelKind == ExperimentStore.KIND_GLOBAL) {
            getString(R.string.exp_model_global)
        } else {
            getString(R.string.exp_model_local)
        }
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
        val note = if (record.modelKind == ExperimentStore.KIND_GLOBAL) {
            "\n" + getString(R.string.exp_global_note, record.sensorConfig.displayName)
        } else {
            ""
        }
        val perClass = if (record.perClassSummary.isBlank()) "" else "\n\n${record.perClassSummary}"
        binding.resultsText.text = header + note + perClass

        if (record.confusion.isNotEmpty()) {
            binding.confusionView.isVisible = true
            binding.confusionLegend.isVisible = true
            binding.confusionView.setMatrix(record.confusion)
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

    private fun refreshHistory() {
        val rows = experiments.loadAll()
        binding.historyText.text = if (rows.isEmpty()) {
            getString(R.string.exp_history_empty)
        } else {
            rows.joinToString("\n") { it.titleLine() }
        }
        val trials = dataset.countByPose().values.sum()
        binding.datasetLine.text = getString(R.string.exp_dataset_line, trials, settings.displayLabel())
    }

    private fun setBusy(busy: Boolean) {
        binding.runExperimentButton.isEnabled = !busy
        binding.runAllAblationsButton.isEnabled = !busy
        binding.seedSyntheticButton.isEnabled = !busy
        binding.expProgress.isVisible = busy
        binding.expProgress.visibility = if (busy) View.VISIBLE else View.GONE
    }
}
