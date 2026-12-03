package edu.iot.phoneangle

import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.HandlerThread
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import edu.iot.phoneangle.collection.TrialRecorder
import edu.iot.phoneangle.data.TrialTask
import edu.iot.phoneangle.databinding.ActivityTypedWordBinding
import edu.iot.phoneangle.sensors.SensorCollector
import edu.iot.phoneangle.store.LocalDatasetStore

/**
 * Idle recording for the extra credit: handle the phone without typing. Recorded at the same
 * 200 Hz as Play so held-out idle time measures false taps per minute.
 *
 * BEGINNER OVERVIEW
 * Screen with a dropdown (currently only "idle"), Start / Stop / Cancel buttons, a status line,
 * and a count of saved recordings. Start records motion-sensor data; Stop saves it;
 * Cancel discards it. A countdown auto-stops long recordings.
 * Layout: res/layout/activity_typed_word.xml. Text: strings.xml (typed_*).
 */
class TypedWordActivity : AppCompatActivity() {

    // `lateinit` = assigned later in onCreate.
    private lateinit var binding: ActivityTypedWordBinding // typed access to views in the XML
    private lateinit var store: LocalDatasetStore           // saves finished recordings
    private lateinit var settings: ProjectSettings
    private lateinit var collector: SensorCollector         // reads the motion sensors
    private val recorder = TrialRecorder()                  // buffers samples while recording
    // `CountDownTimer?` = may be null (no timer running). `?.` is used later to call it safely.
    private var countdown: CountDownTimer? = null
    private lateinit var sensorThread: HandlerThread        // background thread for sensor callbacks

    // LIFECYCLE: onCreate runs once when the screen is first created.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTypedWordBinding.inflate(layoutInflater)
        setContentView(binding.root)

        store = LocalDatasetStore(this)
        settings = ProjectSettings(this)
        // Called for every sensor sample; stored only while a recording is active.
        collector = SensorCollector(this) { sample ->
            if (recorder.isRecording) recorder.offer(sample)
        }

        sensorThread = HandlerThread("typed-idle-sensors").also { it.start() }
        binding.toolbar.setNavigationOnClickListener { finish() } // back arrow closes screen

        // Fill the dropdown (Spinner) with the choices in TARGETS (see companion object below).
        binding.targetSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            TARGETS,
        )

        // If another screen opened this one with a "target" extra (a note attached to the Intent),
        // pre-select it. `?.let { }` runs only if the extra exists (isn't null).
        intent.getStringExtra(EXTRA_TARGET)?.let { want ->
            val idx = TARGETS.indexOf(want)
            if (idx >= 0) binding.targetSpinner.setSelection(idx)
        }

        // BUTTONS. `save = true/false` is a named argument: save the recording or throw it away.
        binding.startButton.setOnClickListener { startTrial() }
        binding.stopButton.setOnClickListener { stopTrial(save = true) }
        binding.cancelButton.setOnClickListener { stopTrial(save = false) }

        refreshCounts()
        setRecordingUi(false) // start in "not recording" state
    }

    // LIFECYCLE: onResume = screen visible & active. Begin listening to sensors.
    override fun onResume() {
        super.onResume()
        collector.start(SensorCollector.TAP_SAMPLING_US, Handler(sensorThread.looper))
    }

    // LIFECYCLE: onPause = screen leaving foreground. Abort any unfinished recording (it would be
    // incomplete/invalid) and stop the sensors.
    override fun onPause() {
        countdown?.cancel()
        if (recorder.isRecording) recorder.cancel()
        collector.stop()
        super.onPause()
    }

    // LIFECYCLE: onDestroy = screen permanently closed. Stop the sensor thread.
    override fun onDestroy() {
        sensorThread.quitSafely()
        super.onDestroy()
    }

    /** Start button: begins recording and a countdown that auto-stops it. */
    private fun startTrial() {
        if (recorder.isRecording) return // ignore double taps
        val label = TARGETS[binding.targetSpinner.selectedItemPosition]
        recorder.start(
            label = label,
            task = TrialTask.TYPED_TAP,
            clientRole = settings.clientRole,
            notes = "typed_word_shell", // free-text tag saved with the data
        )
        setRecordingUi(true)
        binding.statusText.text = getString(R.string.typed_recording, label)

        // Soft auto-stop so trials don't run forever if user forgets Stop (idle sessions are longer).
        // SAFE EDIT POINT: change these durations. `20_000L` = 20,000 ms = 20 s (underscores are
        // just for readability; "L" means Long number).
        val limitMs = if (label == "idle") 20_000L else 12_000L
        // CountDownTimer(total ms, tick interval ms): onTick runs every 200 ms, onFinish at the end.
        // `object : CountDownTimer(...) { ... }` = an anonymous subclass defined on the spot.
        countdown = object : CountDownTimer(limitMs, 200L) {
            override fun onTick(ms: Long) {
                // Update the status line with sample count and seconds left (ms / 1000).
                binding.statusText.text = getString(
                    R.string.typed_recording_count,
                    label,
                    recorder.sampleCount,
                    ms / 1000,
                )
            }

            override fun onFinish() {
                stopTrial(save = true) // time's up: save automatically
            }
        }.start()
    }

    /** Stop (save = true) or Cancel (save = false). Also used by the countdown. */
    private fun stopTrial(save: Boolean) {
        countdown?.cancel()
        countdown = null
        if (!recorder.isRecording) { // nothing to stop; just fix the buttons
            setRecordingUi(false)
            return
        }
        if (!save) {
            recorder.cancel() // discard
            setRecordingUi(false)
            binding.statusText.text = getString(R.string.typed_cancelled)
            return
        }
        val trial = recorder.stop() // finished recording object
        store.save(trial)            // write to phone storage
        setRecordingUi(false)
        refreshCounts()
        Toast.makeText(this, getString(R.string.typed_saved, trial.samples.size), Toast.LENGTH_SHORT).show()
        binding.statusText.text = getString(R.string.typed_idle)
    }

    /** Enables/disables controls: while recording only Stop/Cancel work, and the hint shows. */
    private fun setRecordingUi(recording: Boolean) {
        binding.startButton.isEnabled = !recording
        binding.stopButton.isEnabled = recording
        binding.cancelButton.isEnabled = recording
        binding.targetSpinner.isEnabled = !recording
        // VISIBLE = shown; GONE = hidden and takes no space.
        binding.hintText.visibility = if (recording) View.VISIBLE else View.GONE
    }

    /** Shows "label: count" lines for saved recordings (or an "empty" message). */
    private fun refreshCounts() {
        // filterKeys { it in TARGETS } keeps only labels listed in TARGETS.
        val byLabel = store.countByLabel(TrialTask.TYPED_TAP).filterKeys { it in TARGETS }
        binding.countsText.text = if (byLabel.isEmpty()) {
            getString(R.string.typed_counts_empty)
        } else {
            // joinToString("\n") glues the lines together; "${...}" inserts values into text.
            byLabel.entries.joinToString("\n") { "${it.key}: ${it.value}" }
        }
    }

    // `companion object` = Kotlin's version of Java "static": shared by the class, no instance
    // needed. Other code can use TypedWordActivity.TARGETS or .EXTRA_TARGET.
    companion object {
        // Key name used when passing the preselected target between screens (via Intent extras).
        const val EXTRA_TARGET = "target"
        // SAFE EDIT POINT: options in the dropdown. Add names here to record more categories
        // (note: the 20 s / 12 s timer choice above only special-cases "idle").
        val TARGETS = listOf("idle")
    }
}
