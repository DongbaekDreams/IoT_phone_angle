package edu.iot.phoneangle

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import edu.iot.phoneangle.collection.TrialRecorder
import edu.iot.phoneangle.data.TouchLabel
import edu.iot.phoneangle.data.TrialTask
import edu.iot.phoneangle.databinding.ActivityTypedPlayBinding
import edu.iot.phoneangle.ml.typed.TapWorkflow
import edu.iot.phoneangle.ml.typed.TypedLabel
import edu.iot.phoneangle.ml.typed.TypedWordBank
import edu.iot.phoneangle.sensors.SensorCollector
import edu.iot.phoneangle.store.LocalDatasetStore
import edu.iot.phoneangle.ui.TapKeyboardView
import kotlin.random.Random

/**
 * Search-bar collection round: prompt, fake search bar, in-app training keyboard.
 *
 * Records 200 Hz IMU plus every key press (position + time) as ground-truth labels. The query
 * is saved when the user taps search; its label is what was actually typed, so typos are
 * still correctly labeled data rather than thrown away.
 *
 * BEGINNER OVERVIEW (what the user sees)
 *   1. A word is shown ("prompt").
 *   2. The user types it on a custom on-screen keyboard (TapKeyboardView) into a fake search bar.
 *   3. While they type, the phone's motion sensors (IMU) are recorded.
 *   4. Pressing Enter saves the recording, waits a moment, then shows the next word.
 * A "Grip" button cycles how the phone is held (two thumbs / one thumb / on table); that choice
 * is stored with the data so models can be compared across grips.
 * Layout: res/layout/activity_typed_play.xml. Text: strings.xml (typed_*).
 */
class TypedPlayActivity : AppCompatActivity() {

    // `lateinit` = assigned later in onCreate (can't be created at declaration).
    private lateinit var binding: ActivityTypedPlayBinding // typed access to views in the XML layout
    private lateinit var settings: ProjectSettings          // saved app settings (e.g. client role)
    private lateinit var dataset: LocalDatasetStore         // where finished recordings are saved
    private lateinit var workflow: TapWorkflow              // knows how many examples exist per word
    private lateinit var collector: SensorCollector         // reads the motion sensors
    private lateinit var sensorThread: HandlerThread        // background thread the sensors report on

    private val recorder = TrialRecorder()                  // buffers samples between start/stop
    // Handler = "run this code later / on this thread". Main looper = the UI thread.
    private val handler = Handler(Looper.getMainLooper())
    private val rng = Random.Default                         // random number source for picking words
    private val typed = StringBuilder()                      // text typed so far (mutable string)

    private lateinit var prompt: TypedWordBank.Prompt        // the word currently being asked for
    private var completing = false      // true during the short pause after pressing Enter
    private var savedThisSession = 0    // counter shown on screen
    private var gripIndex = 0           // which entry of GRIPS is selected

    // A reusable chunk of code ("Runnable") that moves to the next word. Scheduled in submit().
    private val advanceRunnable = Runnable { nextWord() }

    // LIFECYCLE: onCreate runs ONCE when the screen is first created. Set everything up here.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTypedPlayBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settings = ProjectSettings(this)
        dataset = LocalDatasetStore(this)
        workflow = TapWorkflow(this)
        // This lambda runs for every sensor sample; it only stores it while a recording is active.
        collector = SensorCollector(this) { sample ->
            if (recorder.isRecording) recorder.offer(sample)
        }
        // `.also { it.start() }` = create the thread, then run start() on it, and keep the thread.
        sensorThread = HandlerThread("typed-play-sensors").also { it.start() }

        // SharedPreferences = tiny key/value storage on the phone. Remember the last grip.
        // `.coerceIn(0, GRIPS.lastIndex)` clamps the number into a valid list position.
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        gripIndex = prefs.getInt(KEY_GRIP, 0).coerceIn(0, GRIPS.lastIndex)

        // BUTTON: Grip -> cycle to the next grip (`%` wraps around to 0 at the end), save it,
        // update the label, and restart the recording so each recording has one grip tag.
        binding.gripButton.setOnClickListener {
            gripIndex = (gripIndex + 1) % GRIPS.size
            prefs.edit().putInt(KEY_GRIP, gripIndex).apply()
            showGrip()
            restartRecording()
        }
        showGrip()

        // Toolbar back arrow closes this screen.
        binding.toolbar.setNavigationOnClickListener { finish() }
        // `::onKey` = "a reference to the function onKey". The keyboard calls it on every key press.
        binding.keyboard.onKey = ::onKey
        prompt = nextPrompt(avoid = null)
        showWord()
    }

    // LIFECYCLE: onResume = screen is visible and active (also after returning from another app).
    // Start listening to sensors and begin recording.
    override fun onResume() {
        super.onResume()
        collector.start(SensorCollector.TAP_SAMPLING_US, Handler(sensorThread.looper))
        if (!completing && !recorder.isRecording) startRecording()
    }

    // LIFECYCLE: onPause = screen is leaving the foreground. Cancel pending timers, throw away any
    // unfinished recording, and stop the sensors (saves battery; avoids saving junk).
    override fun onPause() {
        handler.removeCallbacksAndMessages(null) // cancel ALL scheduled delayed actions
        if (recorder.isRecording) recorder.cancel()
        completing = false
        collector.stop()
        super.onPause()
    }

    // LIFECYCLE: onDestroy = screen permanently closed. Shut down the sensor thread.
    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        sensorThread.quitSafely()
        super.onDestroy()
    }

    /** Shows the current grip's name on the Grip button. GRIPS[i].second is a string resource id. */
    private fun showGrip() {
        binding.gripButton.text = getString(GRIPS[gripIndex].second)
    }

    /** Resets the screen for the current prompt word: clears typed text, feedback, search bar. */
    private fun showWord() {
        typed.clear()
        binding.promptWord.text = prompt.word
        binding.feedback.text = ""
        binding.searchBar.text = ""
        binding.sessionCount.text = getString(R.string.typed_play_session_count, savedThisSession)
    }

    /** Begins buffering sensor samples for the current word. Does nothing if already recording. */
    private fun startRecording() {
        if (recorder.isRecording) return
        // Named arguments (label = ...) make the call self-explanatory.
        recorder.start(
            label = prompt.label,
            task = TrialTask.TYPED_TAP,
            clientRole = settings.clientRole,
            notes = "typed_play_v2",              // free-text tag stored with the data
            sessionTag = GRIPS[gripIndex].first,  // `.first` = the grip id (e.g. "two_thumbs")
        )
    }

    /** Throws away the current recording and starts a fresh one for the same word. */
    private fun restartRecording() {
        if (completing) return
        if (recorder.isRecording) recorder.cancel()
        showWord()
        startRecording()
    }

    /**
     * Called by the on-screen keyboard for EVERY key press.
     * [touch] has which key and where/when it was pressed (used as training labels).
     */
    private fun onKey(touch: TouchLabel) {
        if (completing) return // ignore keys during the pause after Enter
        if (!recorder.isRecording) startRecording()
        recorder.offerTouch(touch) // record the touch position/time alongside the motion data
        // `when` = Kotlin's switch. Each line: "if key is X -> do Y".
        when (touch.key) {
            TouchLabel.KEY_BACKSPACE -> if (typed.isNotEmpty()) typed.setLength(typed.length - 1) // delete last char
            TouchLabel.KEY_SPACE -> typed.append(' ')
            TouchLabel.KEY_ENTER -> {
                submit()
                return // leave early; don't update the search bar below
            }
            TapKeyboardView.SHIFT, TapKeyboardView.SYMBOLS -> Unit // `Unit` = do nothing
            else -> typed.append(touch.key) // any normal letter
        }
        binding.searchBar.text = typed
    }

    /** Called when Enter/search is pressed: saves the recording and schedules the next word. */
    private fun submit() {
        val text = typed.toString().trim().lowercase()
        if (text.isEmpty()) return
        completing = true
        val exact = TypedWordBank.matches(text, prompt.word) // did they type the asked word?
        // Show "matched" or "saved as typed" (typos are still saved, labeled with what was typed).
        binding.feedback.setText(if (exact) R.string.typed_matched_pause else R.string.typed_play_saved_as_typed)
        // Keep recording briefly so the search tap's motion window (150 ms) is complete.
        // postDelayed(code, ms) = run `code` after `ms` milliseconds.
        handler.postDelayed({
            if (recorder.isRecording) {
                val trial = recorder.stop()
                // `.copy(...)` = make a modified duplicate. Label = what was ACTUALLY typed; if it
                // differs from the prompt, the prompt is noted in `notes`. `"${...}"` = string template.
                dataset.save(trial.copy(label = text, notes = if (exact) trial.notes else "${trial.notes};prompt=${prompt.word}"))
                savedThisSession++
            }
            handler.postDelayed(advanceRunnable, NEXT_PAUSE_MS) // pause, then next word
        }, TAIL_MS)
    }

    /** Moves on: picks a new word, resets the UI, and starts recording again. */
    private fun nextWord() {
        completing = false
        prompt = nextPrompt(avoid = prompt.word)
        showWord()
        startRecording()
    }

    /** Bias toward classes that lag the current max; never drop old data, never repeat the last word. */
    private fun nextPrompt(avoid: String?): TypedWordBank.Prompt {
        val status = workflow.status()
        // associateWith = build a Map: each label -> how many recordings it already has.
        val counts = TypedLabel.SNIPPED.associateWith { status.count(it) }
        return TypedWordBank.next(rng, counts, avoidWord = avoid)
    }

    // `companion object` = Kotlin's replacement for Java "static": members here belong to the
    // class itself, not to one screen instance. Use as TypedPlayActivity.GRIPS from anywhere.
    companion object {
        // `const val` = compile-time constant; "L" suffix = Long number.
        // SAFE EDIT POINTS (timers, in milliseconds; 1000 ms = 1 second):
        private const val TAIL_MS = 400L        // extra recording time after Enter (keep >= 150)
        private const val NEXT_PAUSE_MS = 350L  // pause before next word appears
        private const val PREFS = "typed_play"  // storage file name (changing it forgets saved grip)
        private const val KEY_GRIP = "grip"     // storage key for the grip

        /** Grip currently selected in Play (session tag id), also used to tag live tuning searches. */
        fun currentGrip(context: Context): String {
            val i = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_GRIP, 0)
            return GRIPS[i.coerceIn(0, GRIPS.lastIndex)].first
        }

        /** Session tag id → button label. Used for cross-grip evaluation. */
        // `"a" to b` makes a (first, second) pair. SAFE EDIT POINT: add/rename grips here
        // (ids are stored in recorded data, so renaming ids splits old and new data).
        // The label text is in strings.xml.
        val GRIPS = listOf(
            "two_thumbs" to R.string.typed_grip_two_thumbs,
            "one_thumb" to R.string.typed_grip_one_thumb,
            "on_table" to R.string.typed_grip_on_table,
        )
    }
}
