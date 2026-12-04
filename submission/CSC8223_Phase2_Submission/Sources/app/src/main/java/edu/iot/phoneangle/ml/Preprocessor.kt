package edu.iot.phoneangle.ml

import edu.iot.phoneangle.data.PhonePose
import edu.iot.phoneangle.data.SensorSample
import edu.iot.phoneangle.data.Trial
import edu.iot.phoneangle.data.TrialTask
import kotlin.math.sqrt

// =====================================================================================
// FILE OVERVIEW (Preprocessor.kt)
// -------------------------------------------------------------------------------------
// Machine-learning models need a fixed-size list of numbers as input. A recording
// ("trial") contains a variable number of raw sensor samples. The Preprocessor turns
// either one into a fixed list of FEATURE_DIM = 22 numbers:
//
//   [ 0.. 2] gravity mean (x,y,z)      [ 3.. 5] gravity std-dev (x,y,z)
//   [ 6.. 8] accel   mean (x,y,z)      [ 9..11] accel   std-dev (x,y,z)
//   [12..14] gyro    mean (x,y,z)      [15..17] gyro    std-dev (x,y,z)
//   [18..21] rotation-vector mean (x,y,z,w)
//
// "mean" = average, "std" (standard deviation) = how much the signal wiggles.
// Gravity/accel are divided by G (9.80665 m/s^2) so they are roughly in the range -1..1.
//
// IMPORTANT: if you change the layout, scaling, or FEATURE_DIM, bump VERSION and expect
// old saved models to become incompatible (they will fail to load / federate).
// =====================================================================================

/**
 * Converts a trial (or live sample buffer) into a fixed-length feature vector.
 * Pose holds are summarized with mean/std over the window — good for static poses.
 *
 * @param sensorConfig which sensor groups are "switched on". Disabled groups are filled
 *   with zeros (the vector keeps the same length so models stay compatible).
 */
class Preprocessor(
    val sensorConfig: SensorConfig = SensorConfig.ALL,
) {

    /** Length of the feature vector this preprocessor produces. */
    fun featureDim(): Int = FEATURE_DIM

    /**
     * Turns one recorded [Trial] into one labelled training example.
     *
     * @return the example, or null (nothing) if the trial is not a pose trial, has an
     *   unknown label, or has no usable samples. (`?: return null` = "if the left side is
     *   null, stop and return null".)
     */
    fun exampleFromTrial(trial: Trial): LabeledExample? {
        if (trial.task != TrialTask.POSE) return null
        val pose = PhonePose.fromShortId(trial.label) ?: return null
        val features = featuresFromSamples(trial.samples) ?: return null
        return LabeledExample(
            features = features,
            label = pose,
            trialId = trial.id,
            sessionTag = trial.sessionTag,
        )
    }

    /** Converts many trials; trials that cannot be converted are skipped (`mapNotNull` drops nulls). */
    fun examplesFromTrials(trials: List<Trial>): List<LabeledExample> =
        trials.mapNotNull { exampleFromTrial(it) }

    /**
     * Core feature extraction: raw sensor samples -> 22 numbers.
     *
     * @param samples sensor readings in time order (from a trial or the live buffer).
     * @return the feature vector, or null if [samples] is empty.
     */
    fun featuresFromSamples(samples: List<SensorSample>): FloatArray? {
        if (samples.isEmpty()) return null
        // Shrink long recordings to at most TARGET_SAMPLES evenly spaced samples.
        val window = downsample(samples, TARGET_SAMPLES)
        val features = FloatArray(FEATURE_DIM)

        // Output holders that stats3()/mean4() fill in (3 = x,y,z; 4 = x,y,z,w).
        val gMean = FloatArray(3)
        val gStd = FloatArray(3)
        val aMean = FloatArray(3)
        val aStd = FloatArray(3)
        val yMean = FloatArray(3)
        val yStd = FloatArray(3)
        val rMean = FloatArray(4)

        // `mapNotNull { it.gravity }` collects each sample's gravity reading, skipping
        // samples where the phone had none (null).
        val gravity = window.mapNotNull { it.gravity }
        // If no gravity sensor data exists, fall back to the accelerometer as an
        // approximation of gravity (`ifEmpty { ... }` supplies the fallback list).
        stats3(gravity.ifEmpty { window.mapNotNull { it.accel } }, gMean, gStd)
        stats3(window.mapNotNull { it.accel }, aMean, aStd)
        stats3(window.mapNotNull { it.gyro }, yMean, yStd)
        mean4(window.mapNotNull { it.rotationVector }, rMean)

        // `i` is the write position in `features`; `features[i++] = x` stores x then adds 1.
        // For each group: if that sensor is enabled in sensorConfig use the value, else 0.
        var i = 0
        // gravity mean/std
        for (c in 0 until 3) {
            features[i++] = if (sensorConfig.useGravity()) gMean[c] / G else 0f
        }
        for (c in 0 until 3) {
            features[i++] = if (sensorConfig.useGravity()) gStd[c] / G else 0f
        }
        // accel mean/std
        for (c in 0 until 3) {
            features[i++] = if (sensorConfig.useAccel()) aMean[c] / G else 0f
        }
        for (c in 0 until 3) {
            features[i++] = if (sensorConfig.useAccel()) aStd[c] / G else 0f
        }
        // gyro mean/std
        for (c in 0 until 3) {
            features[i++] = if (sensorConfig.useGyro()) yMean[c] else 0f
        }
        for (c in 0 until 3) {
            features[i++] = if (sensorConfig.useGyro()) yStd[c] else 0f
        }
        // rotation vector mean (unitless)
        for (c in 0 until 4) {
            features[i++] = if (sensorConfig.useRotation()) rMean[c] else 0f
        }
        // Safety net: crashes if we wrote a different number of values than FEATURE_DIM.
        check(i == FEATURE_DIM)
        return features
    }

    /**
     * Picks [target] evenly spaced samples from a longer list (no averaging, just skipping).
     * If there are already <= [target] samples, returns them unchanged.
     */
    private fun downsample(samples: List<SensorSample>, target: Int): List<SensorSample> {
        if (samples.size <= target) return samples
        val step = samples.size.toFloat() / target
        // `coerceIn(a, b)` clamps the index into the valid range to avoid out-of-bounds.
        return List(target) { idx -> samples[(idx * step).toInt().coerceIn(0, samples.lastIndex)] }
    }

    /**
     * Computes per-axis mean and (population) standard deviation of 3-axis readings.
     *
     * @param values list of (x,y,z) readings. If empty, outputs are left at 0.
     * @param meanOut array of 3 that receives the means (written in place).
     * @param stdOut array of 3 that receives the std-devs (written in place).
     *
     * Math: mean = sum/n ; std = sqrt( sum((v-mean)^2) / n ). Sums use Double for precision.
     * (`private` = only usable inside this class.)
     */
    private fun stats3(
        values: List<edu.iot.phoneangle.data.FloatArray3>,
        meanOut: FloatArray,
        stdOut: FloatArray,
    ) {
        if (values.isEmpty()) return
        val n = values.size.toFloat()
        var sx = 0.0
        var sy = 0.0
        var sz = 0.0
        for (v in values) {
            sx += v.x
            sy += v.y
            sz += v.z
        }
        meanOut[0] = (sx / n).toFloat()
        meanOut[1] = (sy / n).toFloat()
        meanOut[2] = (sz / n).toFloat()
        var vx = 0.0
        var vy = 0.0
        var vz = 0.0
        for (v in values) {
            // `.let { it * it }` squares the difference (it = the value being processed).
            vx += (v.x - meanOut[0]).let { it * it }
            vy += (v.y - meanOut[1]).let { it * it }
            vz += (v.z - meanOut[2]).let { it * it }
        }
        stdOut[0] = sqrt(vx / n).toFloat()
        stdOut[1] = sqrt(vy / n).toFloat()
        stdOut[2] = sqrt(vz / n).toFloat()
    }

    /**
     * Per-component mean of 4-value readings (used for the rotation vector quaternion
     * x,y,z,w). Result is written into [meanOut] (size 4). Empty input leaves zeros.
     */
    private fun mean4(
        values: List<edu.iot.phoneangle.data.FloatArray4>,
        meanOut: FloatArray,
    ) {
        if (values.isEmpty()) return
        val n = values.size.toFloat()
        var sx = 0.0
        var sy = 0.0
        var sz = 0.0
        var sw = 0.0
        for (v in values) {
            sx += v.x
            sy += v.y
            sz += v.z
            sw += v.w
        }
        meanOut[0] = (sx / n).toFloat()
        meanOut[1] = (sy / n).toFloat()
        meanOut[2] = (sz / n).toFloat()
        meanOut[3] = (sw / n).toFloat()
    }

    /**
     * `companion object` = static-like constants/functions shared by the whole class,
     * accessed as `Preprocessor.FEATURE_DIM`. `const val` = compile-time constant.
     */
    companion object {
        /** Bump when feature layout/scaling changes; federation rejects mismatched versions. */
        const val VERSION = 1

        /** Number of features. Must equal the sum of the groups written above. Changing it breaks old models. */
        const val FEATURE_DIM = 22 // 6 gravity + 6 accel + 6 gyro + 4 rotation

        /** Max samples kept per recording window (longer recordings are downsampled). Safe to tune (retrain afterward). */
        const val TARGET_SAMPLES = 64

        /** Standard gravity in m/s^2; used to scale gravity/accel to ~[-1, 1]. Do not change. */
        private const val G = 9.80665f
    }
}

/**
 * One training/test example: the input numbers plus the correct answer.
 *
 * @property features the feature vector (length [Preprocessor.FEATURE_DIM]).
 * @property label the true pose.
 * @property trialId id of the recording it came from (empty if unknown).
 * @property sessionTag optional tag of the recording session.
 */
data class LabeledExample(
    val features: FloatArray,
    val label: PhonePose,
    val trialId: String = "",
    val sessionTag: String = "",
)
