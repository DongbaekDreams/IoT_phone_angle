package edu.iot.phoneangle.collection

import edu.iot.phoneangle.data.ClientRole
import edu.iot.phoneangle.data.SensorSample
import edu.iot.phoneangle.data.TouchLabel
import edu.iot.phoneangle.data.Trial
import edu.iot.phoneangle.data.TrialTask
import java.util.UUID
import java.util.Collections

/*
 * TrialRecorder.kt  (BEGINNER GUIDE)
 * ------------------------------------------------------------------
 * A simple "tape recorder" for sensor data.
 *   start(...)  -> begin a new labeled recording
 *   offer(...)  -> feed it each SensorSample (and offerTouch for key presses)
 *   stop()      -> finish and get back a finished Trial (to be saved elsewhere)
 *   cancel()    -> throw the recording away
 * Only one recording can run at a time.
 *
 * Kotlin notes:
 *  - `active?.samples?.add(x)` = "if active isn't null, add x"; otherwise do nothing.
 *  - `?: 0` = "or 0 if null".
 *  - `check(cond) { msg }` throws an error with msg if cond is false.
 *    `checkNotNull(x) { msg }` throws if x is null, otherwise returns x (now non-null).
 *  - `@Volatile` = changes made on one thread are immediately visible to other threads
 *    (sensor callbacks may run on a background thread while the UI reads this).
 *  - `private data class` = a data holder only visible inside this class.
 */

/**
 * Starts/stops a labeled recording session and accumulates sensor samples.
 */
class TrialRecorder {

    // The in-progress recording, or null when idle.
    @Volatile
    private var active: ActiveTrial? = null

    /** True while a trial is being recorded. */
    val isRecording: Boolean
        get() = active != null

    /** Number of samples collected so far (0 if idle). Good for a live UI counter. */
    val sampleCount: Int
        get() = active?.samples?.size ?: 0

    /**
     * Begin recording. Throws if a recording is already in progress.
     * @param label the correct answer for this data (e.g. a pose shortId or a word).
     * @param task what kind of trial this is.
     * @param clientRole which phone is recording.
     * @param notes optional free text; @param sessionTag optional grouping tag.
     */
    fun start(
        label: String,
        task: TrialTask,
        clientRole: ClientRole,
        notes: String = "",
        sessionTag: String = "",
    ) {
        check(active == null) { "Already recording a trial" }
        active = ActiveTrial(
            id = UUID.randomUUID().toString(), // unique random ID for this trial
            label = label,
            task = task,
            clientRole = clientRole,
            startedAtEpochMs = System.currentTimeMillis(), // wall-clock start time
            notes = notes,
            sessionTag = sessionTag,
            // Synchronized lists, not copy-on-write: at 200 Hz COW would copy the whole trial per sample.
            // ("Synchronized" = safe to add to from several threads at once.)
            samples = Collections.synchronizedList(ArrayList()),
            touches = Collections.synchronizedList(ArrayList()),
        )
    }

    /** Add one sensor reading to the current recording. Ignored if not recording. */
    fun offer(sample: SensorSample) {
        active?.samples?.add(sample)
    }

    /** Add one ground-truth key press to the current recording. Ignored if not recording. */
    fun offerTouch(touch: TouchLabel) {
        active?.touches?.add(touch)
    }

    /**
     * Finish recording and return the completed [Trial]. Throws if nothing was recording.
     * The recorder becomes idle again. The caller is responsible for saving the Trial.
     */
    fun stop(): Trial {
        val current = checkNotNull(active) { "No active trial" }
        active = null // go idle first so late samples from other threads are dropped
        return Trial(
            id = current.id,
            label = current.label,
            task = current.task,
            clientRole = current.clientRole,
            startedAtEpochMs = current.startedAtEpochMs,
            endedAtEpochMs = System.currentTimeMillis(),
            // `.toList()` makes an immutable snapshot copy; `synchronized` blocks other
            // threads from modifying the list while we copy it.
            samples = synchronized(current.samples) { current.samples.toList() },
            notes = current.notes,
            sessionTag = current.sessionTag,
            touches = synchronized(current.touches) { current.touches.toList() },
        )
    }

    /** Discard the current recording without producing a Trial. */
    fun cancel() {
        active = null
    }

    /** Internal scratch record of a trial in progress (like [Trial] but with growable lists). */
    private data class ActiveTrial(
        val id: String,
        val label: String,
        val task: TrialTask,
        val clientRole: ClientRole,
        val startedAtEpochMs: Long,
        val notes: String,
        val sessionTag: String,
        val samples: MutableList<SensorSample>,
        val touches: MutableList<TouchLabel>,
    )
}
