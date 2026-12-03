package edu.iot.phoneangle.ml

import edu.iot.phoneangle.data.PhonePose
import edu.iot.phoneangle.data.SensorSample

// =====================================================================================
// FILE OVERVIEW (InferenceEngine.kt)
// -------------------------------------------------------------------------------------
// "Inference" = using an already-trained model to make a prediction.
// This file contains:
//   * InferenceEngine - live predictions from a rolling window of recent sensor readings.
//   * Evaluator       - scores a model on a labelled test set (accuracy, precision,
//                       recall, F1, confusion matrix).
//   * ClassMetrics / EvaluationReport - data holders for those scores.
//   * splitTrainTest  - a generic random stratified train/test split helper.
//
// Kotlin notes: `?` after a type means it can be null; `?:` ("elvis") means "otherwise
// use this"; `return null` inside `?: return null` exits the function early.
// =====================================================================================

/**
 * Live predictions from a rolling sample buffer + saved model.
 *
 * Usage: call [offer] for every new sensor sample, then call [predict] whenever you want
 * the current best guess of the phone's pose.
 *
 * @param bundle the currently loaded model (weights + sensor config); null = no model yet.
 *   `private var` = a private field that can be reassigned later (see [setModel]).
 */
class InferenceEngine(
    private var bundle: PoseModelBundle?,
) {
    /** Queue of the most recent sensor samples (oldest first). `ArrayDeque` = double-ended list. */
    private val buffer = ArrayDeque<SensorSample>()

    /** Max samples kept in the rolling window. Older ones are dropped. Safe to tune. */
    private val maxBuffer = 80

    /** True when a model is loaded. `get() = ...` makes this a computed property (no storage). */
    val hasModel: Boolean get() = bundle != null

    /** Swaps in a new model (or null to unload). Does not clear the sample buffer. */
    fun setModel(bundle: PoseModelBundle?) {
        this.bundle = bundle
    }

    /** Empties the sample buffer (e.g. when the user restarts live prediction). */
    fun clearBuffer() = buffer.clear()

    /**
     * Adds one new sensor sample to the window, dropping the oldest ones beyond [maxBuffer].
     */
    fun offer(sample: SensorSample) {
        buffer.addLast(sample)
        while (buffer.size > maxBuffer) buffer.removeFirst()
    }

    /**
     * Predicts the pose from the current buffer.
     *
     * @return a [PosePrediction], or null if there is no model, fewer than 10 samples
     *   collected so far (the `10` below is the minimum; safe to tune), or the features
     *   could not be computed.
     */
    fun predict(): PosePrediction? {
        val current = bundle ?: return null   // no model -> nothing to do
        if (buffer.size < 10) return null     // not enough data yet
        // Use the same sensor selection the model was trained with.
        val preprocessor = Preprocessor(current.sensorConfig)
        val features = preprocessor.featuresFromSamples(buffer.toList()) ?: return null
        return current.model.predict(features)
    }
}

/**
 * Metrics for held-out evaluation.
 *
 * "Held-out" = test data the model never saw during training, so scores are honest.
 */
class Evaluator {
    /**
     * Runs the model on every test example and builds a full report.
     *
     * Terms (per class): TP = true positives (correctly said "this pose"), FP = false
     * positives (said this pose, was another), FN = false negatives (missed this pose).
     *   precision = TP / (TP+FP)   "when it says X, how often is it right?"
     *   recall    = TP / (TP+FN)   "of all real X, how many did it find?"
     *   F1        = harmonic mean of precision and recall (single 0..1 score)
     *
     * @param model the classifier to test.
     * @param examples labelled test examples.
     * @return an [EvaluationReport]. (Empty `examples` gives accuracy 0, not a crash.)
     */
    fun evaluate(model: SoftmaxClassifier, examples: List<LabeledExample>): EvaluationReport {
        val classes = model.classes
        // Confusion matrix: confusion[trueClass][predictedClass] = how many times.
        // `IntArray` = array of whole numbers.
        val confusion = Array(classes.size) { IntArray(classes.size) }
        var correct = 0
        for (ex in examples) {
            val pred = model.predict(ex.features).pose
            val ti = classes.indexOf(ex.label)  // true class index (-1 if not found)
            val pi = classes.indexOf(pred)      // predicted class index
            if (ti >= 0 && pi >= 0) {
                confusion[ti][pi]++             // `++` adds 1
                if (ti == pi) correct++
            }
        }
        // `coerceAtLeast(1)` forces n >= 1 so we never divide by zero.
        val n = examples.size.coerceAtLeast(1)
        val perClass = classes.mapIndexed { i, pose ->
            val support = confusion[i].sum()   // number of test examples whose TRUE class is i
            val tp = confusion[i][i]
            val acc = if (support == 0) 0f else tp.toFloat() / support
            // FP: examples of other classes (rows r != i) predicted as class i (column i).
            val fp = classes.indices.sumOf { r -> if (r == i) 0 else confusion[r][i] }
            val fn = support - tp
            val precision = if (tp + fp == 0) 0f else tp.toFloat() / (tp + fp)
            val recall = if (tp + fn == 0) 0f else tp.toFloat() / (tp + fn)
            val f1 = if (precision + recall == 0f) 0f else 2f * precision * recall / (precision + recall)
            // The last expression in a lambda is its result (no `return` needed).
            ClassMetrics(pose, accuracy = acc, precision = precision, recall = recall, f1 = f1, support = support)
        }
        // Macro-F1 = plain average of per-class F1 (every class counts equally).
        val macroF1 = perClass.map { it.f1 }.average().toFloat()
        return EvaluationReport(
            sampleCount = examples.size,
            accuracy = correct.toFloat() / n,
            macroF1 = macroF1,
            perClass = perClass,
            confusion = confusion,
            classes = classes,
        )
    }
}

/**
 * Scores for ONE pose.
 *
 * @property pose which pose these numbers describe.
 * @property accuracy for this pose: fraction of its test examples classified correctly
 *   (this equals recall).
 * @property precision see [Evaluator.evaluate].
 * @property recall see [Evaluator.evaluate].
 * @property f1 combined precision/recall score.
 * @property support how many test examples truly belong to this pose.
 */
data class ClassMetrics(
    val pose: PhonePose,
    val accuracy: Float,
    val precision: Float,
    val recall: Float,
    val f1: Float,
    val support: Int,
)

/**
 * Whole-model evaluation results.
 *
 * @property sampleCount number of test examples.
 * @property accuracy overall fraction correct (0..1).
 * @property macroF1 average F1 over ALL model classes.
 * @property perClass per-pose [ClassMetrics], same order as [classes].
 * @property confusion matrix `[true][predicted]` of counts.
 * @property classes the poses, in row/column order of [confusion].
 */
data class EvaluationReport(
    val sampleCount: Int,
    val accuracy: Float,
    val macroF1: Float,
    val perClass: List<ClassMetrics>,
    val confusion: Array<IntArray>,
    val classes: List<PhonePose>,
) {
    /**
     * Macro-F1 only over poses that appear in the eval set.
     * Full [macroF1] averages all model classes (zeros for poses this phone never held out),
     * which is why a phone with only its 3 ★ poses can show ~100% accuracy and ~50% F1.
     */
    val supportedMacroF1: Float
        get() {
            // Keep only poses with at least one test example.
            val present = perClass.filter { it.support > 0 }
            if (present.isEmpty()) return 0f
            return present.map { it.f1 }.average().toFloat()
        }

    /**
     * Macro-F1 over a pose subset (missing classes count as 0).
     *
     * @param poses the poses to average over.
     */
    fun meanF1(poses: Set<PhonePose>): Float {
        if (poses.isEmpty()) return 0f
        // `?.f1 ?: 0f` = the pose's F1 if found, otherwise 0.
        return poses.map { pose -> perClass.find { it.pose == pose }?.f1 ?: 0f }.average().toFloat()
    }

    /**
     * Renders the confusion matrix as tab-separated text (rows = true pose, columns =
     * predicted pose), using the first 6 characters of each pose's short id as labels.
     * `"$x"` inside a string inserts the value of x (string template).
     */
    fun formatConfusion(): String {
        val header = classes.joinToString("\t") { it.shortId.take(6) }
        val rows = confusion.mapIndexed { i, row ->
            "${classes[i].shortId.take(6)}\t" + row.joinToString("\t")
        }
        return "true\\pred\t$header\n" + rows.joinToString("\n")
    }
}

/**
 * Stratified train/test split by pose label (random version).
 * "Stratified" = each pose is split separately so every pose keeps roughly the same
 * train/test ratio. (The app's actual per-phone split uses the deterministic
 * `StableSplit` in Splits.kt instead.)
 *
 * @param examples all labelled examples.
 * @param testFraction share put in the test set per pose (0.25 = 25%). Safe to tune.
 * @param seed random seed for reproducible shuffling.
 * @return a Pair: `first` = training list, `second` = test list. (`train to test` builds
 *   a Pair; callers can unpack it with `val (a, b) = ...`.)
 *
 * Any pose with 2+ examples gets at least 1 test example.
 */
fun splitTrainTest(
    examples: List<LabeledExample>,
    testFraction: Float = 0.25f,
    seed: Long = 42L,
): Pair<List<LabeledExample>, List<LabeledExample>> {
    val rng = kotlin.random.Random(seed)
    val train = mutableListOf<LabeledExample>()
    val test = mutableListOf<LabeledExample>()
    // groupBy makes a Map<label, list of examples>. `(_, group)` ignores the key.
    examples.groupBy { it.label }.forEach { (_, group) ->
        val shuffled = group.shuffled(rng)
        val testCount = (shuffled.size * testFraction).toInt().coerceAtLeast(
            if (shuffled.size >= 2) 1 else 0,
        )
        test += shuffled.take(testCount)   // first testCount items -> test
        train += shuffled.drop(testCount)  // the rest -> train
    }
    return train to test
}
