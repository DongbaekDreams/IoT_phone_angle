package edu.iot.phoneangle

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import edu.iot.phoneangle.databinding.ActivityExtraCreditBinding
import edu.iot.phoneangle.databinding.ItemMetricRowBinding
import edu.iot.phoneangle.ml.typed.TapModelBundle
import edu.iot.phoneangle.ml.typed.TapWorkflow
import edu.iot.phoneangle.ml.typed.TypedLabel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Extra credit hub: search-query spotting from phone motion (IMU), separate from the
 * phone-angle class project. Collect (search queries, idle) -> train -> live flagging.
 *
 * BEGINNER OVERVIEW
 * This screen is a "hub": buttons that open the other extra-credit screens plus a results panel.
 *   Play button   -> TypedPlayActivity   (record typing)
 *   Idle button   -> TypedWordActivity   (record not-typing)
 *   Train button  -> trains a model on this phone (background thread)
 *   Federate btn  -> combines models through the server
 *   Listen button -> TypedListenActivity (live detection; disabled until a model exists)
 * A Local | Federated toggle chooses which trained model's metrics are displayed.
 * Layout: res/layout/activity_extra_credit.xml. Text: strings.xml (ec_*). Opened from the
 * overflow menu in MainShellActivity.
 */
class ExtraCreditActivity : AppCompatActivity() {

    // `lateinit` = assigned later in onCreate.
    private lateinit var binding: ActivityExtraCreditBinding
    private lateinit var workflow: TapWorkflow // does collection counts, training, federation
    // One background thread for slow work (training / network); the UI thread must stay free.
    private val executor = Executors.newSingleThreadExecutor()
    // AtomicBoolean = a true/false flag that is safe to use from several threads.
    // Here it means "training or federation is currently running" (prevents double starts).
    private val training = AtomicBoolean(false)
    // `String?` = nullable: null means "no error".
    private var trainError: String? = null
    private var localBundle: TapModelBundle? = null  // model trained only on this phone (or null)
    private var activeBundle: TapModelBundle? = null // model currently in use (maybe federated)
    private var hasFederated = false                  // true if a distinct federated model exists

    // LIFECYCLE: onCreate runs once when the screen is first created. Wire up buttons here.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityExtraCreditBinding.inflate(layoutInflater)
        setContentView(binding.root)
        workflow = TapWorkflow(this)

        binding.toolbar.setNavigationOnClickListener { finish() } // back arrow
        // NAVIGATION BUTTONS. `X::class.java` = "the X screen". SAFE EDIT POINT: change targets.
        binding.ecPlayButton.setOnClickListener { open(TypedPlayActivity::class.java) }
        binding.ecIdleButton.setOnClickListener {
            // putExtra attaches a note ("target" = "idle") that TypedWordActivity reads on launch.
            startActivity(
                Intent(this, TypedWordActivity::class.java)
                    .putExtra(TypedWordActivity.EXTRA_TARGET, "idle"),
            )
        }
        binding.ecTrainButton.setOnClickListener { runTraining() }
        binding.ecFederateButton.setOnClickListener { runFederation() }
        binding.ecListenButton.setOnClickListener { open(TypedListenActivity::class.java) }
        // Local/Federated toggle: when a button becomes selected, redraw the results.
        // `_` = a parameter we ignore.
        binding.ecModelToggle.addOnButtonCheckedListener { _, _, checked ->
            if (checked) renderSelected()
        }
        binding.ecModelToggle.check(R.id.ecShowLocal) // default: Local
    }

    // LIFECYCLE: onResume = screen is visible/active again (also when coming back from Play/Idle).
    // Refresh so new recording counts show immediately.
    override fun onResume() {
        super.onResume()
        refresh()
    }

    // LIFECYCLE: onDestroy = screen permanently closed; stop the background thread.
    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    /** Opens another screen. `Class<*>` = any Activity class. One-line body after `=`. */
    private fun open(cls: Class<*>) = startActivity(Intent(this, cls))

    /** Re-reads data counts and model files and updates the whole screen. */
    private fun refresh() {
        val status = workflow.status()
        // "Collected" counts per category (Google / Yahoo / other searches / idle).
        binding.ecCounts.text = getString(
            R.string.ec_counts,
            status.count(TypedLabel.GOOGLE),
            status.count(TypedLabel.YAHOO),
            status.count(TypedLabel.OTHER),
            status.count(TypedLabel.IDLE),
        )
        // Status message: no data / need more data / ready. First true branch in `when` wins.
        // SAFE EDIT POINT: the minimum amounts are constants in TapWorkflow (MIN_QUERIES etc.).
        binding.ecTrainStatus.text = when {
            status.queries == 0 -> getString(R.string.model_status_none)
            !status.ready -> getString(
                R.string.ec_train_need_more,
                status.queries,
                TapWorkflow.MIN_QUERIES,
                status.count(TypedLabel.GOOGLE),
                TapWorkflow.MIN_PER_TARGET,
                status.count(TypedLabel.YAHOO),
                TapWorkflow.MIN_PER_TARGET,
                status.count(TypedLabel.OTHER),
                TapWorkflow.MIN_OTHER,
            )
            else -> getString(R.string.ec_train_ready, status.queries)
        }
        binding.ecTrainButton.isEnabled = !training.get() // can't train while already training
        val hasModel = workflow.models.has()
        binding.ecListenButton.isEnabled = hasModel        // Listen needs a trained model
        binding.ecListenHint.setText(if (hasModel) R.string.ec_listen_ready else R.string.typed_listen_need_model)
        // Loading model files can be slow, so do it on the background thread.
        executor.execute {
            // Older installs may only have the active file — mirror it into localOnly for compare.
            var local = workflow.localOnly.load()
            var active = workflow.models.load()
            if (local == null && active != null) {
                workflow.localOnly.save(active)
                local = active
            }
            val fed = workflow.hasFederatedDistinctFromLocal()
            if (fed && active != null) {
                active = workflow.ensureFederatedReport(active, local)
            }
            // Return to the main thread to update views.
            runOnUiThread {
                // isFinishing = the screen was closed meanwhile; do nothing then.
                // (`return@runOnUiThread` exits just this lambda.)
                if (isFinishing) return@runOnUiThread
                localBundle = local
                activeBundle = active
                hasFederated = fed
                // Always offer Local | Federated once any typed model exists.
                binding.ecModelToggle.isVisible = local != null || active != null
                renderSelected()
            }
        }
    }

    /** Draws results for whichever toggle button (Local/Federated) is selected. */
    private fun renderSelected() {
        val wantGlobal = binding.ecModelToggle.checkedButtonId == R.id.ecShowGlobal
        if (wantGlobal && !hasFederated) {
            // User asked for federated results but none exist: clear panels and say so.
            renderCompareStrip()
            binding.ecPerClass.removeAllViews()
            binding.ecConfusion.isVisible = false
            binding.ecConfusionLegend.isVisible = false
            binding.ecLiveSummary.text = ""
            binding.ecResultSummary.text = getString(R.string.ec_federated_missing)
            return
        }
        val bundle = if (wantGlobal) activeBundle else localBundle
        renderCompareStrip()
        render(bundle, federatedView = wantGlobal && hasFederated)
    }

    /** One-line "local vs federated" score comparison at the top of the results. */
    private fun renderCompareStrip() {
        val local = localBundle
        binding.ecCompareStrip.isVisible = local != null
        if (local == null) return
        binding.ecCompareStrip.text = if (hasFederated) {
            val lr = local.report
            val fr = activeBundle?.report
            getString(
                R.string.ec_compare_strip,
                // `?:` (Elvis) = use the left value unless it's null, else the right one.
                // Float.NaN = "not a number", which pct() prints as "n/a".
                pct(lr?.queryMacroF1 ?: Float.NaN),
                pct(fr?.queryMacroF1 ?: Float.NaN),
                activeBundle?.trainTaps ?: 0,
            )
        } else {
            getString(R.string.ec_compare_local_only)
        }
    }

    /** Fills the results panel (summary text, metric bars, confusion matrix) from a model's report. */
    private fun render(bundle: TapModelBundle?, federatedView: Boolean) {
        binding.ecPerClass.removeAllViews()
        binding.ecConfusion.isVisible = false
        binding.ecConfusionLegend.isVisible = false
        // If the last training failed, prefix the text with the error. `.orEmpty()` turns null into "".
        val err = trainError?.let { getString(R.string.model_train_failed, it) + "\n" }.orEmpty()
        if (bundle == null) { // no model yet
            binding.ecResultSummary.text = err + getString(R.string.model_results_empty)
            binding.ecLiveSummary.text = ""
            return
        }
        val r = bundle.report // evaluation numbers; may be null (hence `r?.` below)
        // Build one text line per ablation (feature-removal experiment).
        val ablation = r?.ablation.orEmpty().joinToString("\n") {
            getString(R.string.ec_ablation_row, it.name, pct(it.testMacroF1), pct(it.testFalseFlagRate))
        }
        val banner = if (federatedView) {
            getString(R.string.ec_federated_banner, bundle.trainTaps) + "\n\n"
        } else {
            ""
        }
        // Join the non-empty detail blocks with blank lines between them.
        binding.ecLiveSummary.text = listOf(
            getString(
                R.string.ec_model_detail,
                bundle.trainTaps,
                bundle.sensitivity,
                bundle.threshold,
                r?.meanScoreMs ?: 0f,
            ),
            getString(
                R.string.ec_model_weights,
                bundle.weights.thumb,
                bundle.weights.doubleKeyTiming,
                bundle.weights.movement,
            ),
            if (ablation.isEmpty()) "" else getString(R.string.ec_ablation_title) + "\n" + ablation,
        ).filter { it.isNotEmpty() }.joinToString("\n\n")
        if (r == null || r.testQueries == 0) {
            binding.ecResultSummary.text = err + banner + getString(R.string.ec_results_no_test, bundle.trainTaps)
            return
        }
        // cvFolds > 0 means cross-validation was used; otherwise a fixed train/test split.
        binding.ecResultSummary.text = err + banner + if (r.cvFolds > 0) {
            getString(
                R.string.ec_results_summary,
                r.trainQueries,
                r.valQueries,
                r.testQueries,
                pct(r.queryAccuracy),
                pct(r.queryMacroF1),
                pct(r.falseFlagRate),
                r.cvFolds,
                pct(r.keyAccuracy),
            )
        } else {
            getString(
                R.string.ec_results_summary_fixed,
                r.testQueries,
                pct(r.queryAccuracy),
                pct(r.queryMacroF1),
                pct(r.falseFlagRate),
                pct(r.keyAccuracy),
            )
        }
        // Progress-bar rows. SAFE EDIT POINT: add/remove `metric(...)` lines to change which rows
        // show; names are in strings.xml (ec_metric_*).
        metric(R.string.ec_metric_query, r.queryMacroF1, pct(r.queryMacroF1))
        if (r.liveQueries > 0) {
            metric(
                R.string.ec_metric_live,
                r.liveCorrect.toFloat() / r.liveQueries,
                getString(R.string.ec_metric_live_value, r.liveCorrect, r.liveQueries, r.liveTargetsFlagged, r.liveTargets),
            )
        }
        metric(
            R.string.ec_metric_tap_detect,
            f1(r.tapPrecision, r.tapRecall),
            getString(R.string.ec_metric_tap_detect_value, pct(r.tapPrecision), pct(r.tapRecall), num(r.idleFalseTapsPerMin)),
        )
        metric(R.string.ec_metric_row, r.rowAccuracy, pct(r.rowAccuracy))
        metric(
            R.string.ec_metric_key,
            r.keyAccuracy,
            getString(R.string.ec_metric_key_value, pct(r.keyAccuracy), num(r.meanTapErrorKeys)),
        )
        if (r.thumbAccuracy.isFinite()) metric(R.string.ec_metric_thumb, r.thumbAccuracy, pct(r.thumbAccuracy))

        // Confusion matrix = grid showing what the model predicted vs. the truth.
        binding.ecConfusion.isVisible = true
        binding.ecConfusionLegend.isVisible = true
        binding.ecConfusion.setMatrix(r.confusion)
        // withIndex() gives (position, item) pairs, destructured as `(i, label)`.
        binding.ecConfusionLegend.text = TypedLabel.SNIPPED.withIndex()
            .joinToString("   ") { (i, label) -> "${i + 1} = ${label.displayName}" }
    }

    /** Adds one result row (name, progress bar 0-100, value text) to the results list. */
    private fun metric(nameRes: Int, value: Float, text: String) {
        val row = ItemMetricRowBinding.inflate(layoutInflater, binding.ecPerClass, false)
        row.metricName.setText(nameRes)
        // value is 0..1; bar wants 0..100. Non-finite (NaN/infinite) values show an empty bar.
        row.metricBar.progress = if (value.isFinite()) (value * 100).toInt() else 0
        row.metricValue.text = text
        binding.ecPerClass.addView(row.root)
    }

    // Small formatting helpers, written as one-line functions.
    // pct(0.853f) -> "85%"; num(1.2345f) -> "1.23"; both give "n/a" if the value is missing (NaN).
    // SAFE EDIT POINT: change "%.0f%%" / "%.2f" to alter decimal places (%% prints a literal %).
    private fun pct(v: Float): String = if (v.isFinite()) "%.0f%%".format(v * 100f) else "n/a"
    private fun num(v: Float): String = if (v.isFinite()) "%.2f".format(v) else "n/a"
    // F1 score = harmonic mean of precision p and recall r (0 if both are 0).
    private fun f1(p: Float, r: Float): Float = if (p + r <= 0f) 0f else 2 * p * r / (p + r)

    /** Federate button: shares/combines models through the server, on a background thread. */
    private fun runFederation() {
        // compareAndSet(false, true) = "if the flag is false, set it true and return true".
        // If something is already running it returns false and we bail out.
        if (!training.compareAndSet(false, true)) return
        binding.ecFederateButton.isEnabled = false
        binding.ecTrainProgress.isVisible = true // show spinner
        binding.ecFederateStatus.setText(R.string.ec_federate_running)
        executor.execute {
            // runCatching + getOrElse: if anything throws, produce an error message instead of crashing.
            val msg = runCatching {
                val settings = ProjectSettings(this)
                workflow.federate(edu.iot.phoneangle.federation.FederationTransport.create(settings), settings.clientId)
            }.getOrElse { getString(R.string.model_train_failed, it.message ?: it.javaClass.simpleName) }
            runOnUiThread {
                training.set(false)
                if (isFinishing) return@runOnUiThread
                binding.ecFederateButton.isEnabled = true
                binding.ecTrainProgress.isVisible = false
                binding.ecFederateStatus.text = msg
                refresh()
            }
        }
    }

    /** Train button: trains the local model on a background thread, then refreshes the screen. */
    private fun runTraining() {
        if (!training.compareAndSet(false, true)) return // already busy
        binding.ecTrainButton.isEnabled = false
        binding.ecTrainProgress.isVisible = true
        executor.execute {
            val result = runCatching { workflow.train() }
            // Remember the error text if training failed (null if it succeeded).
            trainError = result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
            runOnUiThread {
                training.set(false)
                if (isFinishing) return@runOnUiThread
                binding.ecTrainProgress.isVisible = false
                refresh()
            }
        }
    }
}
