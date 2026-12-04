package edu.iot.phoneangle.ml

import edu.iot.phoneangle.data.PhonePose
import kotlin.math.exp
import kotlin.random.Random

// =====================================================================================
// FILE OVERVIEW (SoftmaxClassifier.kt)
// -------------------------------------------------------------------------------------
// This file holds the actual "machine learning model" of the app and the code that trains
// it. The model is "multiclass logistic regression", also called a "softmax classifier".
//
// Plain-English idea:
//   * Input: a list of numbers (the "features", e.g. 22 numbers summarizing phone sensors).
//   * For EACH possible pose (class) the model keeps one list of "weights" (one weight per
//     feature) plus one "bias" number.
//   * score(class) = bias + sum(weight[i] * feature[i])    <- called the "logit"
//   * The scores are turned into probabilities that add up to 1 using "softmax".
//   * The pose with the highest probability is the prediction.
//
// Training = nudging the weights a little bit, many times, so predictions on known
// (labelled) examples get better. This is "stochastic gradient descent" (SGD).
//
// The weights are plain arrays of numbers, which makes them easy to save as JSON and easy
// to average across phones (see FedAvg.kt).
//
// Kotlin notes used in this file:
//   * `val`  = read-only variable (cannot be reassigned).  `var` = changeable variable.
//   * `Float` = 32-bit decimal number. Literals like `0.15f` have an `f` suffix = Float.
//   * `FloatArray` = fixed-size array of Floats. `Array<FloatArray>` = array of arrays
//     (a 2D table / matrix).
//   * `Type?` (e.g. `Array<FloatArray>?`) = "nullable": the value may be `null` (nothing).
//   * `data class` = a class whose main job is to hold data; Kotlin auto-generates
//     equals(), toString(), copy(), etc.
//   * `companion object` = a place for "static" members (functions you call on the class
//     name itself, like `SoftmaxClassifier.softmax(...)`, without creating an instance).
//   * `0 until n` = the numbers 0,1,...,n-1 (n is excluded).
// =====================================================================================

/**
 * Multiclass logistic regression (softmax). Lightweight, FedAvg-friendly weights.
 *
 * Constructor parameters (the things in parentheses after the class name are the
 * "primary constructor"; the `= value` parts are DEFAULTS used when you omit them):
 *
 * @param featureDim how many numbers are in each feature vector. Defaults to
 *   [Preprocessor.FEATURE_DIM] (22). Must match what the Preprocessor produces.
 * @param classes the list of poses the model can output. Default = every value of the
 *   `PhonePose` enum (`PhonePose.entries.toList()`).
 * @param weights optional starting weights, shape [numClasses][featureDim]. If null, all zeros.
 * @param bias optional starting biases, one per class. If null, all zeros.
 *
 * Note: `weights` and `bias` here (constructor params, no `val`) are only inputs. The real
 * stored fields are the `val weights` / `val bias` declared inside the class body.
 */
class SoftmaxClassifier(
    val featureDim: Int = Preprocessor.FEATURE_DIM,
    val classes: List<PhonePose> = PhonePose.entries.toList(),
    weights: Array<FloatArray>? = null,
    bias: FloatArray? = null,
) {
    /** Number of output classes (poses). Computed once from the class list. */
    val numClasses: Int = classes.size

    /**
     * The learned weight table: `weights[class][feature]`.
     *
     * Kotlin syntax: `weights?.map { it.copyOf() }?.toTypedArray()` means
     * "if a starting `weights` was given (`?.` = only continue if not null), copy every
     * row so we never share/modify the caller's arrays; otherwise (`?:` 'elvis operator'
     * = 'else use this') create a fresh all-zero table".
     * `it` is the implicit name of the single lambda argument (here: each row).
     */
    val weights: Array<FloatArray> = weights?.map { it.copyOf() }?.toTypedArray()
        ?: Array(numClasses) { FloatArray(featureDim) }

    /** One bias (constant offset) per class. Copied if given, else zeros. */
    val bias: FloatArray = bias?.copyOf() ?: FloatArray(numClasses)

    /**
     * `init` block: runs right after construction. `require(cond) { msg }` throws an error
     * with `msg` if `cond` is false. These are sanity checks that the shapes agree, so a
     * bad/corrupt model fails loudly instead of producing garbage.
     * `this.bias` is used (instead of `bias`) to refer to the class field, not the
     * constructor parameter of the same name.
     */
    init {
        require(classes.isNotEmpty()) { "Softmax needs at least one class" }
        require(featureDim > 0) { "featureDim must be positive" }
        require(this.bias.size == numClasses) {
            "bias size ${this.bias.size} != class count $numClasses"
        }
        require(this.weights.size == numClasses) {
            "weight rows ${this.weights.size} != class count $numClasses"
        }
        require(this.weights.all { it.size == featureDim }) {
            "every weight row must have featureDim=$featureDim"
        }
    }

    /**
     * Computes the probability of each class for one feature vector.
     *
     * @param features the input numbers; length must equal [featureDim].
     * @return array of length [numClasses]; entry i is the probability of `classes[i]`.
     *   All entries are between 0 and 1 and sum to 1.
     *
     * Math: logit[c] = bias[c] + sum_i weights[c][i] * features[i], then softmax(logits).
     */
    fun predictProba(features: FloatArray): FloatArray {
        require(features.size == featureDim) {
            "feature length ${features.size} != model featureDim $featureDim"
        }
        val logits = FloatArray(numClasses)
        for (c in 0 until numClasses) {
            var sum = bias[c]          // start from the class's bias
            val w = weights[c]         // this class's row of weights
            for (i in 0 until featureDim) sum += w[i] * features[i]  // dot product
            logits[c] = sum
        }
        return softmax(logits)
    }

    /**
     * Picks the single most likely pose for one feature vector.
     *
     * @return a [PosePrediction] with the best pose, its confidence (probability 0..1)
     *   and the full probability for every pose.
     */
    fun predict(features: FloatArray): PosePrediction {
        val proba = predictProba(features)
        // Linear scan for the index of the largest probability ("argmax").
        var best = 0
        for (i in 1 until proba.size) if (proba[i] > proba[best]) best = i
        return PosePrediction(
            pose = classes[best],
            confidence = proba[best],
            // mapIndexed pairs each class with its probability (`a to b` makes a Pair);
            // toMap() turns the list of pairs into a Map<PhonePose, Float>.
            probabilities = classes.mapIndexed { i, pose -> pose to proba[i] }.toMap(),
        )
    }

    /**
     * Returns an independent deep copy of this model. Training modifies weights in place,
     * so we copy first when we want to keep the original (e.g. the global model) unchanged.
     * (The constructor already copies the arrays, so this is a real deep copy.)
     */
    fun copy(): SoftmaxClassifier =
        SoftmaxClassifier(featureDim, classes, weights, bias)

    companion object {
        /**
         * Softmax: turns arbitrary scores ("logits") into probabilities that sum to 1.
         *   p[i] = exp(logit[i]) / sum_j exp(logit[j])
         *
         * Numerical-stability trick: we subtract the largest logit from all logits first.
         * That does not change the result mathematically but prevents exp() from
         * overflowing to infinity for large scores. Sums are done in `Double`
         * (higher precision) and converted back to `Float` at the end.
         *
         * @param logits raw scores, must be non-empty.
         */
        fun softmax(logits: FloatArray): FloatArray {
            var max = logits[0]
            for (i in 1 until logits.size) if (logits[i] > max) max = logits[i]
            var sum = 0.0
            val exps = DoubleArray(logits.size)
            for (i in logits.indices) {   // `indices` = 0..size-1
                exps[i] = exp((logits[i] - max).toDouble())
                sum += exps[i]
            }
            // `FloatArray(n) { ... }` builds an array of size n; `it` is the index.
            return FloatArray(logits.size) { (exps[it] / sum).toFloat() }
        }
    }
}

/**
 * Result of one prediction.
 *
 * @property pose the winning (most probable) pose.
 * @property confidence probability (0..1) of the winning pose.
 * @property probabilities probability of every pose (for showing bars/percentages).
 */
data class PosePrediction(
    val pose: PhonePose,
    val confidence: Float,
    val probabilities: Map<PhonePose, Float>,
)

/**
 * Training hyperparameters ("knobs" you can tune). SAFE PLACE TO EDIT for non-Kotlin users:
 * just change the numbers after `=`. (The actual values used by the app are set in
 * PoseWorkflow.kt via BASELINE_TRAIN / ROUND_TRAIN; these are only the defaults.)
 *
 * @property epochs how many full passes over the training data. More = learns more but
 *   slower and can overfit.
 * @property learningRate step size for each weight update. Too big = unstable/jumpy;
 *   too small = learns slowly.
 * @property l2 "L2 regularization" strength: gently pulls weights toward 0 to avoid
 *   overly extreme weights (reduces overfitting). 0 = off.
 * @property seed random seed. Same seed = same shuffle order = reproducible results.
 */
data class TrainConfig(
    val epochs: Int = 80,
    val learningRate: Float = 0.15f,
    val l2: Float = 1e-3f,   // 1e-3 means 0.001
    val seed: Long = 42L,    // `L` suffix = Long (big integer)
)

/**
 * What training returns.
 *
 * @property model the trained classifier.
 * @property trainAccuracy fraction (0..1) of training examples the final model gets right.
 * @property epochsRun number of epochs actually performed.
 * @property sampleCount number of training examples used (also the FedAvg weight).
 */
data class TrainResult(
    val model: SoftmaxClassifier,
    val trainAccuracy: Float,
    val epochsRun: Int,
    val sampleCount: Int,
)

/**
 * Trains a [SoftmaxClassifier] on this phone using stochastic gradient descent (SGD).
 *
 * @param config hyperparameters (epochs, learning rate, ...). Has a default.
 * `private val config` in the constructor both receives the argument and stores it as a
 * private field of the class.
 */
class LocalTrainer(
    private val config: TrainConfig = TrainConfig(),
) {
    /**
     * Runs the training loop.
     *
     * @param examples labelled training data (feature vector + correct pose). Must not be empty.
     * @param base optional model to START from ("warm start", used for federated rounds).
     *   If null, a fresh all-zero model is created. The base is copied, never modified.
     * @return a [TrainResult] with the trained model and its training accuracy.
     *
     * Algorithm (per epoch): shuffle the examples; for each example, compute predicted
     * probabilities, compare to the true answer, and move every weight slightly in the
     * direction that reduces the error.
     */
    fun train(examples: List<LabeledExample>, base: SoftmaxClassifier? = null): TrainResult {
        require(examples.isNotEmpty()) { "Need labeled examples to train" }
        // `base?.copy() ?: SoftmaxClassifier()` = copy of base if given, else new blank model.
        val model = base?.copy() ?: SoftmaxClassifier()
        // Map from pose -> its row index, so we can find the "true class number" of a label.
        val classIndex = model.classes.withIndex().associate { it.value to it.index }
        val rng = Random(config.seed)  // seeded random generator => reproducible shuffles
        val order = examples.indices.toMutableList()  // list of example positions 0..n-1

        repeat(config.epochs) {  // run the block `epochs` times
            order.shuffle(rng)   // visit examples in a new random order each epoch
            for (idx in order) {
                val ex = examples[idx]
                // getValue throws if the label is missing from the model's classes.
                val y = classIndex.getValue(ex.label)  // index of the correct class
                val proba = model.predictProba(ex.features)
                for (c in 0 until model.numClasses) {
                    // Gradient of the cross-entropy loss w.r.t. the logit of class c:
                    //   (predicted probability) - (1 if c is the true class else 0).
                    // `if (...) a else b` is an expression in Kotlin (returns a value).
                    val err = proba[c] - if (c == y) 1f else 0f
                    // Update bias: step against the error, plus L2 shrink toward 0.
                    // `-=` subtracts and assigns.
                    model.bias[c] -= config.learningRate * (err + config.l2 * model.bias[c])
                    val w = model.weights[c]
                    for (f in 0 until model.featureDim) {
                        // Same update for each weight; the gradient also scales with the
                        // feature value (features that were large matter more).
                        w[f] -= config.learningRate * (err * ex.features[f] + config.l2 * w[f])
                    }
                }
            }
        }

        // Training accuracy: how many training examples the final model labels correctly.
        val correct = examples.count { model.predict(it.features).pose == it.label }
        return TrainResult(
            model = model,
            trainAccuracy = correct.toFloat() / examples.size,
            epochsRun = config.epochs,
            sampleCount = examples.size,
        )
    }
}
