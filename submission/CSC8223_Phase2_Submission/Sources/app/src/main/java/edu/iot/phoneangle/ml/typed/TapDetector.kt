package edu.iot.phoneangle.ml.typed

import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Learned per-frame "a tap starts here" detector. On real two-thumb data a hand-tuned energy
 * threshold reached F1 ≈ 0.44–0.62; this reached ≈ 0.92 (5-fold CV by query), because it
 * learns the phone's own tap shape (screen-normal accel dip + rebound, gyro swing) and
 * ignores finger-lift and hand-motion bumps.
 *
 * Input: a [WINDOW_FRAMES]-frame window (5 ms grid, −40…+70 ms around the frame) of 6
 * high-passed channels (ax, ay, az, gx, gy, gz), plus their absolute values — [DIM] numbers.
 * Logistic regression; standardization is folded into [w] and [b]. ~264 multiply-adds a frame.
 *
 * PLAIN ENGLISH: the phone's motion sensors (accelerometer "a", gyroscope "g", axes x/y/z) are
 * sampled continuously. For each tiny time slice ("frame") this class looks at the motion around
 * it and outputs a probability (0..1) that a finger tap just began. Above the threshold = tap.
 *
 * KOTLIN NOTES: `class TapDetector(val w..., val b...)` declares the class AND its stored fields
 * in one line (the "primary constructor"). `FloatArray` = array of decimals. `init { }` runs once
 * when an object is created; `require(cond)` crashes early with an error if cond is false.
 */
class TapDetector(
    /** Learned weights: one number per input value (how much each input pushes toward "tap"). */
    val w: FloatArray,
    /** Learned bias: the baseline score before looking at any input. */
    val b: Float,
    /** Probability a frame must exceed to become a tap candidate; picked on validation. */
    val threshold: Float = DEFAULT_THRESHOLD,
) {
    init {
        // Safety check: the weights must have exactly DIM entries.
        require(w.size == DIM)
    }

    /**
     * Probability (0..1) that a tap starts at the frame described by [window].
     * Computes score = b + sum(w[i] * window[i]), then squashes it with the sigmoid function
     * 1/(1+e^-score) so the answer is between 0 and 1.
     */
    fun probability(window: FloatArray): Float {
        var s = b
        for (i in 0 until DIM) s += w[i] * window[i]
        return (1.0 / (1.0 + exp(-s.toDouble()))).toFloat()
    }

    /** Make a copy of this detector with a different threshold (same learned weights). */
    fun withThreshold(t: Float) = TapDetector(w, b, t)

    // `companion object` = constants and helper functions that belong to the class itself.
    companion object {
        /** Six sensor channels: accel x/y/z and gyro x/y/z. */
        const val CHANNELS = 6
        /** Frames of history looked at before the candidate frame (8 * 5 ms = 40 ms). */
        const val PRE_FRAMES = 8
        /** Frames looked at after the candidate frame (14 * 5 ms = 70 ms). */
        const val POST_FRAMES = 14
        /** Total frames in one window. */
        const val WINDOW_FRAMES = PRE_FRAMES + POST_FRAMES
        /** Total numbers fed to the model: frames * channels * 2 (signed value + absolute value). */
        const val DIM = WINDOW_FRAMES * CHANNELS * 2
        /** Length of one frame in nanoseconds (5,000,000 ns = 5 ms). */
        const val FRAME_NS = 5_000_000L
        /** High-pass filter time constant in seconds: removes slow drift (e.g. gravity, hand sway). */
        const val HP_TAU_S = 0.15f
        /** Two candidates closer than this are one tap (keeps the stronger). */
        const val MIN_GAP_FRAMES = 12
        /** SAFE TO EDIT: default tap threshold. Lower = catches more taps but more false alarms. */
        const val DEFAULT_THRESHOLD = 0.7f
        /** Low values matter: real-keyboard taps are softer than training-keyboard taps. */
        // SAFE TO EDIT: the candidate thresholds that training tries and chooses the best from.
        val THRESHOLD_GRID = floatArrayOf(0.2f, 0.3f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 0.9f)
        /** A frame within ±this of a touch-down is a positive example. */
        const val LABEL_TOLERANCE_NS = 7_500_000L
        /** Training refuses to run with fewer recorded touches than this. */
        const val MIN_TRAIN_TOUCHES = 60

        /**
         * Class-balanced, L2-regularized logistic regression by batch gradient descent with
         * Nesterov momentum (converges in far fewer passes — training runs on the phone).
         * Rows are standardized internally and the scaling folded into the returned weights.
         *
         * [rows] = training examples (each a window of DIM numbers); [labels] = true if that
         * example is a real tap. [iters] = number of training passes (SAFE TO EDIT: more = slower
         * but possibly more accurate). Do not alter the maths unless you know the algorithm.
         */
        fun fit(rows: List<FloatArray>, labels: BooleanArray, iters: Int = 60): TapDetector {
            val n = rows.size
            // Step 1: compute the mean (mu) and standard deviation (sd) of every input column.
            val mu = DoubleArray(DIM)
            val sd = DoubleArray(DIM)
            for (r in rows) for (i in 0 until DIM) mu[i] += r[i].toDouble()
            for (i in 0 until DIM) mu[i] /= n
            for (r in rows) for (i in 0 until DIM) { val d = r[i] - mu[i]; sd[i] += d * d }
            for (i in 0 until DIM) sd[i] = sqrt(sd[i] / n) + 1e-6
            // Step 2: standardize ("z-score") every row so all inputs have a similar scale.
            val z = Array(n) { r -> FloatArray(DIM) { i -> ((rows[r][i] - mu[i]) / sd[i]).toFloat() } }

            // Class balancing: taps are rare, so give positives and negatives equal total weight.
            val pos = labels.count { it }.coerceAtLeast(1)
            val wPos = 0.5 / pos * n
            val wNeg = 0.5 / (n - pos).coerceAtLeast(1) * n
            // Step 3: set up the learning variables (weights, bias, momentum "velocity", gradient).
            val w = DoubleArray(DIM)
            var b = 0.0
            val vw = DoubleArray(DIM)
            var vb = 0.0
            val look = DoubleArray(DIM)
            val grad = DoubleArray(DIM)
            // Learning hyper-parameters. SAFE TO EDIT with care:
            //  lr = step size, mom = momentum, l2 = regularization (stops over-fitting).
            val lr = 0.5
            val mom = 0.9
            val l2 = 1e-2
            // Step 4: repeat `iters` times: measure the error gradient, then nudge weights downhill.
            repeat(iters) {
                for (i in 0 until DIM) look[i] = w[i] + mom * vw[i]
                val lookB = b + mom * vb
                grad.fill(0.0)
                var gb = 0.0
                for (r in 0 until n) {
                    val row = z[r]
                    var s = lookB
                    for (i in 0 until DIM) s += look[i] * row[i]
                    val p = 1.0 / (1.0 + exp(-s))
                    val e = (p - if (labels[r]) 1.0 else 0.0) * if (labels[r]) wPos else wNeg
                    for (i in 0 until DIM) grad[i] += e * row[i]
                    gb += e
                }
                for (i in 0 until DIM) {
                    vw[i] = mom * vw[i] - lr * (grad[i] / n + l2 * look[i])
                    w[i] += vw[i]
                }
                vb = mom * vb - lr * gb / n
                b += vb
            }
            // Fold standardization: w·(x−μ)/σ + b = (w/σ)·x + (b − Σ wμ/σ).
            // (So the detector can take raw, un-standardized inputs at run time.)
            var bias = b
            val wf = FloatArray(DIM) { i ->
                bias -= w[i] * mu[i] / sd[i]
                (w[i] / sd[i]).toFloat()
            }
            return TapDetector(wf, bias.toFloat())
        }

        /** Deterministic negative subsampling so training stays small on the phone. */
        // Returns true for ~15% of calls: keeps only some of the many "no tap" examples.
        fun keepNegative(rng: Random): Boolean = rng.nextFloat() < NEGATIVE_KEEP

        /** Fraction of non-tap examples kept. SAFE TO EDIT: higher = more data, slower training. */
        private const val NEGATIVE_KEEP = 0.15f
    }
}
