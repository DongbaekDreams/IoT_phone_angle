package edu.iot.phoneangle.data

import edu.iot.phoneangle.store.LocalDatasetStore
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import java.util.UUID

/*
 * SyntheticPoseData.kt  (BEGINNER GUIDE)
 * ------------------------------------------------------------------
 * Generates FAKE sensor recordings so the app can be tested on an emulator
 * (which has no real sensors) or in automated tests. Each fake trial is the ideal
 * gravity direction for a pose plus a little random noise.
 *
 * Kotlin notes:
 *  - `object X { ... }` = a singleton: exactly one instance, used as SyntheticPoseData.foo().
 *  - `private` = only usable inside this file/object.
 *  - Parameters with `= value` are optional defaults.
 *  - Lambdas `{ ... }` are small inline functions.
 *
 * Safe things to tweak: default sample counts, noise sizes (0.35f, 0.2f, 0.05f),
 * and the note strings.
 */

/**
 * Synthetic pose trials for emulator / CI before real collection.
 * Gravity directions match the six required poses (device frame).
 */
object SyntheticPoseData {

    /** Standard Earth gravity in m/s^2. Real gravity sensors report ~9.8 total. */
    private const val G = 9.80665f

    /** Ideal gravity vector for a pose, scaled from unit length (1) up to real units (m/s^2). */
    fun gravityFor(pose: PhonePose): FloatArray3 {
        val e = pose.expectedGravity()
        return FloatArray3(e.x * G, e.y * G, e.z * G)
    }

    /**
     * Makes one fake [Trial] for [pose].
     * @param pose which pose to imitate (also becomes the trial's label).
     * @param clientRole which phone this pretends to be.
     * @param sampleCount number of readings; 80 readings x 10 ms = 0.8 s of data.
     * @param seed random seed. Same seed => identical output (reproducible tests).
     *             Default picks a fresh random seed each time.
     * @param notes / sessionTag free-text tags stored in the trial.
     * @return a complete Trial (not saved anywhere yet).
     */
    fun generateTrial(
        pose: PhonePose,
        clientRole: ClientRole,
        sampleCount: Int = 80,
        seed: Long = Random.nextLong(),
        notes: String = "synthetic",
        sessionTag: String = "synthetic",
    ): Trial {
        val rng = Random(seed)
        val baseG = gravityFor(pose)
        val started = System.currentTimeMillis()
        // `List(n) { i -> ... }` builds a list of n items; the block runs once per item
        // with i = 0,1,2,... and its last expression is the item.
        val samples = List(sampleCount) { i ->
            val t = i * 10_000_000L // 10 ms in nanoseconds => 100 samples/second ( `_` is just a digit separator)
            // `jitter` is a mini function returning random noise in -0.175..+0.175.
            val jitter = { rng.nextFloat() * 0.35f - 0.175f }
            val gx = baseG.x + jitter()
            val gy = baseG.y + jitter()
            val gz = baseG.z + jitter()
            SensorSample(
                timestampNs = t,
                // Accelerometer ~ gravity plus a little extra shake (noise scaled down by 0.2).
                accel = FloatArray3(gx + jitter() * 0.2f, gy + jitter() * 0.2f, gz + jitter() * 0.2f),
                // Gyroscope: tiny noise around zero (phone is basically not rotating).
                gyro = FloatArray3(jitter() * 0.05f, jitter() * 0.05f, jitter() * 0.05f),
                gravity = FloatArray3(gx, gy, gz),
                // Near-identity quaternion with a slow wobble; not meaningful for pose, just plausible.
                rotationVector = FloatArray4(
                    sin(i * 0.01f) * 0.02f,
                    cos(i * 0.01f) * 0.02f,
                    0.01f,
                    0.99f,
                ),
            )
        }
        return Trial(
            id = UUID.randomUUID().toString(), // unique random ID
            label = pose.shortId,
            task = TrialTask.POSE,
            clientRole = clientRole,
            startedAtEpochMs = started,
            endedAtEpochMs = started + 2_000, // pretends the trial lasted 2 seconds
            samples = samples,
            notes = notes,
            sessionTag = sessionTag,
        )
    }

    /**
     * Fills a [LocalDatasetStore] with fake trials for every pose.
     * Poses in [trainingPoses] (this phone's main poses) get [primaryPerPose] trials; all other
     * poses get fewer ([coverPerPose]) so the model still sees every class.
     * @param seed fixed default (42) so the seeded data is the same every run.
     * @return total number of trials saved.
     */
    fun seedStore(
        store: LocalDatasetStore,
        clientRole: ClientRole,
        trainingPoses: Set<PhonePose>,
        primaryPerPose: Int = 12,
        coverPerPose: Int = 4,
        seed: Long = 42L,
    ): Int {
        val rng = Random(seed)
        var count = 0 // `var` = changeable counter
        for (pose in PhonePose.entries) {
            // if/else is an expression in Kotlin: it produces a value.
            val n = if (pose in trainingPoses) primaryPerPose else coverPerPose
            repeat(n) { // run the block n times
                store.save(
                    generateTrial(
                        pose = pose,
                        clientRole = clientRole,
                        seed = rng.nextLong(),
                        notes = if (pose in trainingPoses) "synthetic_primary" else "synthetic_cover",
                    ),
                )
                count++
            }
        }
        return count
    }
}
