package edu.iot.phoneangle.ml

import android.content.Context
import edu.iot.phoneangle.ProjectSettings
import edu.iot.phoneangle.data.ClientRole
import edu.iot.phoneangle.data.PhonePose
import edu.iot.phoneangle.data.Trial
import edu.iot.phoneangle.data.TrialTask
import edu.iot.phoneangle.store.LocalDatasetStore

// =====================================================================================
// FILE OVERVIEW (PoseWorkflow.kt)
// -------------------------------------------------------------------------------------
// The "glue" that ties everything together: load recorded trials -> split into
// train/test -> convert to features (Preprocessor) -> train (LocalTrainer) -> evaluate
// (Evaluator) -> save (ModelStore). UI screens call this class instead of repeating the
// steps. The tunable constants (minimum trial counts, training hyperparameters) are in
// the `companion object` at the bottom of the file.
// =====================================================================================

/**
 * One place for "collect -> train -> evaluate" so every screen uses identical logic.
 *
 * - Baseline: from scratch, local data only, saved to [ModelSlot.LOCAL_BASELINE].
 * - Round-local: warm-started from the global model, saved to [ModelSlot.ROUND_LOCAL].
 * - Evaluation always uses this phone's stable held-out trials ([StableSplit]).
 *
 * Non-IID rule: a phone trains only on its [ProjectSettings.trainingPoses] — Peru phones
 * (flat up/down + upright) and Canada phones (upside-down + both side poses). A Canada+Peru
 * pair covers all six. Anything else a phone records is evaluation-only, so each phone's
 * local model never sees half the problem and federation has something to add. Trials
 * recorded under the other role (e.g. before the phone's identity was switched) are ignored.
 * ("Non-IID" = each phone's data is NOT a fair sample of all poses; that is the point of
 * the federated-learning experiment.)
 *
 * @param context Android Context, needed to open settings and file storage.
 */
class PoseWorkflow(context: Context) {

    /** The app's saved settings (client id, role, which poses this phone trains on). */
    private val settings = ProjectSettings(context)

    /** Storage of recorded trials (raw sensor recordings). Public so screens can use it. */
    val dataset = LocalDatasetStore(context)

    /** Storage of trained models (see [ModelStore]). Public so screens can use it. */
    val models = ModelStore(context)

    /**
     * Summary of how much data is recorded.
     *
     * @property totalTrials all recorded pose trials for the role.
     * @property perPose number of trials per pose.
     * @property needed list of (pose, how many more trials needed) for training poses still
     *   below [MIN_PRIMARY]. Empty means collection guidance is satisfied.
     * @property trainable number of examples that would land in the training set.
     */
    data class DataStatus(
        val totalTrials: Int,
        val perPose: Map<PhonePose, Int>,
        val needed: List<Pair<PhonePose, Int>>,
        val trainable: Int,
    ) {
        /** Enough data to train (at least [MIN_TOTAL_EXAMPLES] training examples). */
        val ready: Boolean get() = trainable >= MIN_TOTAL_EXAMPLES

        /** True when no training pose needs more recordings. */
        val guidanceComplete: Boolean get() = needed.isEmpty()
    }

    /**
     * Result of a training run.
     *
     * @property bundle the trained model with metadata (already saved to disk).
     * @property trainCount number of training examples used.
     * @property testCount number of test examples.
     * @property report evaluation scores, or null if there was no test data.
     */
    data class TrainOutcome(
        val bundle: PoseModelBundle,
        val trainCount: Int,
        val testCount: Int,
        val report: EvaluationReport?,
    )

    /**
     * Computes the current [DataStatus] (what's recorded, what's still needed).
     *
     * @param role which client role's trials to count; defaults to this phone's role
     *   (`settings.clientRole` is evaluated when the function is called).
     */
    fun status(role: ClientRole = settings.clientRole): DataStatus {
        val counts = dataset.countByPose(role)
        val training = settings.trainingPoses()
        // For each training pose with too few trials, record (pose, shortfall); skip others (null).
        val needed = training.mapNotNull { pose ->
            val have = counts[pose] ?: 0     // `?: 0` = 0 if the pose has no entry
            if (have < MIN_PRIMARY) pose to (MIN_PRIMARY - have) else null
        }
        // Sum, over training poses, of how many trials end up on the train side of the split.
        val trainable = training.sumOf { StableSplit.trainCount(counts[it] ?: 0) }
        return DataStatus(counts.values.sum(), counts, needed, trainable)
    }

    /**
     * ALL pose trials on this phone (any role) converted to labelled examples using
     * the given sensor [config]. No train/test split is applied here.
     */
    fun examples(config: SensorConfig): List<LabeledExample> =
        Preprocessor(config).examplesFromTrials(dataset.loadAll(TrialTask.POSE))

    /**
     * Train = this role's primary-pose trials not in the stable holdout.
     * Test = held-out primary trials + every cover (non-primary) trial, so all six poses are scored.
     *
     * @param config sensor selection used when computing features.
     * @param role whose trials to use (default: this phone's role).
     * @param own pre-loaded trials; pass them in to avoid re-reading from disk
     *   (default value is computed by calling [ownTrials]).
     * @return Pair(train examples, test examples). Callers unpack with `val (train, test) = ...`.
     */
    fun split(
        config: SensorConfig,
        role: ClientRole = settings.clientRole,
        own: List<Trial> = ownTrials(role),
    ): Pair<List<LabeledExample>, List<LabeledExample>> {
        val holdout = StableSplit.holdoutIds(own)
        // `partition` splits a list into (items where the test is true, items where false).
        // A trial goes to TRAIN only if: its pose is known, the pose is one of this phone's
        // training poses, and it is not in the held-out set. Everything else is TEST.
        val (train, test) = own.partition { t ->
            val pose = PhonePose.fromShortId(t.label)
            pose != null && pose in settings.trainingPoses() && t.id !in holdout
        }
        val prep = Preprocessor(config)
        return prep.examplesFromTrials(train) to prep.examplesFromTrials(test)
    }

    /**
     * Trains a LOCAL BASELINE model from scratch on this phone's data only, evaluates it
     * on the held-out set and (optionally) saves it to [ModelSlot.LOCAL_BASELINE].
     *
     * @param config which sensors to use.
     * @param save if false, trains/evaluates but does not write to disk.
     * @return a [TrainOutcome].
     * Throws (`check`) if there are fewer than [MIN_TOTAL_EXAMPLES] training examples.
     */
    fun trainBaseline(config: SensorConfig, save: Boolean = true): TrainOutcome {
        val (train, test) = split(config)
        check(train.size >= MIN_TOTAL_EXAMPLES) {
            "Need at least $MIN_TOTAL_EXAMPLES primary-pose training trials (have ${train.size}). Record more primary poses."
        }
        val result = LocalTrainer(BASELINE_TRAIN).train(train)
        // Evaluate only if there is a test set (`if` is an expression returning a value).
        val report = if (test.isNotEmpty()) Evaluator().evaluate(result.model, test) else null
        val bundle = PoseModelBundle(
            sensorConfig = config,
            model = result.model,
            trainedAtEpochMs = System.currentTimeMillis(),
            trainAccuracy = result.trainAccuracy,
            trainSampleCount = result.sampleCount,
            testAccuracy = report?.accuracy,   // `?.` = null if report is null
            epochs = result.epochsRun,
            round = 0,                         // 0 = not part of a federated round
            sourceClientId = settings.clientId,
        )
        if (save) models.save(ModelSlot.LOCAL_BASELINE, bundle)
        return TrainOutcome(bundle, train.size, test.size, report)
    }

    /**
     * Warm start from [global] (or from scratch if no global exists yet) and train on local data.
     * The result is saved as the round-local update for round `global.round + 1`.
     *
     * @param global the latest global model, or null if none exists yet.
     * @param fallbackConfig sensor selection used only when [global] is null (otherwise the
     *   global model's own sensor config is used so features stay compatible).
     * @return a [TrainOutcome] (the model is always saved to [ModelSlot.ROUND_LOCAL]).
     */
    fun trainRoundLocal(global: PoseModelBundle?, fallbackConfig: SensorConfig): TrainOutcome {
        val config = global?.sensorConfig ?: fallbackConfig
        val (train, test) = split(config)
        check(train.size >= MIN_TOTAL_EXAMPLES) {
            "Need at least $MIN_TOTAL_EXAMPLES training trials (have ${train.size}). Record more poses."
        }
        // `base = global?.model` starts training from the global weights (null = from scratch).
        val result = LocalTrainer(ROUND_TRAIN).train(train, base = global?.model)
        val report = if (test.isNotEmpty()) Evaluator().evaluate(result.model, test) else null
        val bundle = PoseModelBundle(
            sensorConfig = config,
            model = result.model,
            trainedAtEpochMs = System.currentTimeMillis(),
            trainAccuracy = result.trainAccuracy,
            trainSampleCount = result.sampleCount,
            testAccuracy = report?.accuracy,
            epochs = result.epochsRun,
            round = (global?.round ?: 0) + 1,   // next federated round number
            sourceClientId = settings.clientId,
        )
        models.save(ModelSlot.ROUND_LOCAL, bundle)
        return TrainOutcome(bundle, train.size, test.size, report)
    }

    /** This role's pose trials (parses sample arrays — call off the UI thread, reuse when evaluating several models). */
    fun ownTrials(role: ClientRole = settings.clientRole): List<Trial> =
        dataset.loadAll(TrialTask.POSE).filter { it.clientRole == role }

    /**
     * Evaluate [bundle] on this phone's held-out trials. Null if there are none.
     *
     * @param bundle the model to score (its own sensor config is used).
     * @param own pre-loaded trials (optional, saves re-reading from disk).
     */
    fun evaluateHoldout(bundle: PoseModelBundle, own: List<Trial> = ownTrials()): EvaluationReport? {
        val (_, test) = split(bundle.sensorConfig, own = own)   // `_` = ignore the train half
        if (test.isEmpty()) return null
        return Evaluator().evaluate(bundle.model, test)
    }

    /**
     * Constants shared by the class (accessed like `PoseWorkflow.MIN_PRIMARY`).
     * This is the SAFE PLACE to tune data requirements and training hyperparameters.
     */
    companion object {
        /**
         * Phase 1: ≥3 per ★ pose; other poses are not collected on this phone (max 0).
         * Minimum number of training examples (after the holdout split) required to train.
         */
        const val MIN_TOTAL_EXAMPLES = 6

        /** Trials to record per training ("★ primary") pose before guidance says "done". */
        const val MIN_PRIMARY = 3

        /** Max extra "cover" (non-training) trials to collect; 0 = none. */
        const val MAX_COVER = 0

        /** Sensor selection used when none is chosen. */
        val DEFAULT_SENSOR_CONFIG = SensorConfig.ALL

        /** Hyperparameters for the from-scratch local baseline (epochs, learning rate). */
        val BASELINE_TRAIN = TrainConfig(epochs = 80, learningRate = 0.15f)

        /** Fewer local epochs per round limits client drift on non-IID data. */
        val ROUND_TRAIN = TrainConfig(epochs = 40, learningRate = 0.1f)
    }
}
