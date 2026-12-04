package edu.iot.phoneangle

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import edu.iot.phoneangle.collection.TrialRecorder
import edu.iot.phoneangle.data.TouchLabel
import edu.iot.phoneangle.data.TrialTask
import edu.iot.phoneangle.databinding.ActivityTypedListenBinding
import edu.iot.phoneangle.databinding.ItemMetricRowBinding
import edu.iot.phoneangle.ml.typed.KeyboardLayout
import edu.iot.phoneangle.ml.typed.QueryListener
import edu.iot.phoneangle.ml.typed.TapModelBundle
import edu.iot.phoneangle.ml.typed.TapTrainer
import edu.iot.phoneangle.ml.typed.TapWorkflow
import edu.iot.phoneangle.ml.typed.TypedLabel
import edu.iot.phoneangle.ml.typed.TypedWordBank
import edu.iot.phoneangle.ml.typed.WordSpotter
import edu.iot.phoneangle.sensors.SensorCollector
import edu.iot.phoneangle.store.LocalDatasetStore
import java.util.concurrent.Executors

/**
 * Live demo dressed as a pretend search engine. You type on the normal system keyboard; the
 * parental filter only sees IMU taps. While you type, the "What the filter thinks" card shows
 * each detected tap and the current google / yahoo / other leaning. When the query ends (typing
 * pause) a blocked stand-in shows a "Search blocked" card; anything else gets pretend results.
 *
 * The search box text is display-only. It is never model input; it is saved (with the motion)
 * only when the user turns on "Save my searches for tuning".
 *
 * BEGINNER OVERVIEW
 * The flow, in order:
 *   1. onCreate builds the screen and (on a background thread) loads the trained model(s).
 *   2. The sensor collector feeds motion samples to a "QueryListener" (the model wrapper).
 *   3. The listener sends Events (Typing / Scored / Idle) back; [apply] turns them into UI changes.
 *   4. [onSearch] runs when the user presses the keyboard's search key.
 * "Dual compare" = two models run at once (federated = shown on screen, local = silent) so the
 * screen can say which one caught the query.
 * Layout: res/layout/activity_typed_listen.xml. Text: strings.xml (search_*, typed_listen_*).
 *
 * THREADS: sensor data arrives on a background "sensor thread"; anything touching views must
 * run on the "main" thread, which is why you see `main.post { ... }` / `runOnUiThread`.
 */
class TypedListenActivity : AppCompatActivity() {

    // `lateinit` = assigned later (in onCreate) instead of at declaration.
    private lateinit var binding: ActivityTypedListenBinding // typed access to views in the XML
    private lateinit var collector: SensorCollector          // reads motion sensors
    private lateinit var dataset: LocalDatasetStore          // saves recordings (tuning mode only)
    private lateinit var settings: ProjectSettings
    // `.also { it.start() }` = create the thread and start it right away.
    private val sensorThread = HandlerThread("typed-listen-sensors").also { it.start() }
    // Handler on the main (UI) thread: lets background code schedule UI work, now or delayed.
    private val main = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor() // background worker for file loading/saving

    /** Active / federated model — drives the on-screen leaning bars. */
    // @Volatile = value written by one thread is immediately visible to others (sensor thread reads these).
    // `QueryListener?` = nullable: null until the model finishes loading.
    @Volatile
    private var listener: QueryListener? = null
    /** Local-only model when federated is distinct — scores silently for catch attribution. */
    @Volatile
    private var localListener: QueryListener? = null
    private var dualCompare = false // true when both listeners exist
    private var threshold = WordSpotter.DEFAULT_THRESHOLD // how confident the model must be to block
    // linkedMapOf = a lookup table that remembers insertion order: label -> its bar row on screen.
    private val guessRows = linkedMapOf<TypedLabel, ItemMetricRowBinding>()

    /** Text submitted with the search key, waiting for the filter's end-of-query verdict. */
    private var pendingSearch: String? = null
    private var lastFlag: TypedLabel? = null      // which target was blocked for this query (null = none)
    private var localCaught: TypedLabel? = null   // what the local model flagged
    private var globalCaught: TypedLabel? = null  // what the federated model flagged
    /** Session accuracy vs search-box text — only counted when the user hits Enter/search. */
    private var sessionTotal = 0
    private var sessionCorrect = 0
    private var sessionLocalFlags = 0
    private var sessionGlobalFlags = 0
    private var scoredThisQuery = false
    /** Last active-model score for the current tap burst (pause may fire before Enter). */
    private var lastActiveResult: WordSpotter.Result? = null
    private var lastActiveFlagged = false
    /** Set on Enter; session stats wait until this is set and a score exists. */
    private var submittedQuery: String? = null
    // A Runnable = a block of code scheduled to run later. This one shows fake results if no
    // verdict arrived in time. `?.let { }` runs only when pendingSearch isn't null.
    private val showPendingResults = Runnable {
        pendingSearch?.let { if (lastFlag == null) showResults(it) }
        pendingSearch = null
    }

    // Opt-in tuning capture (motion + typed text as labels, on this phone only).
    private val recorder = TrialRecorder()
    @Volatile
    private var saving = false      // is "Save my searches" switched on?
    private var savedCount = 0      // saved this visit
    private var previousText = ""   // text-box contents before the latest change
    private var lastTextChangeMs = 0L
    // Repeating timer (re-schedules itself every 5 s). `object : Runnable { ... }` = inline class.
    private val trimRecording = object : Runnable {
        override fun run() {
            // Don't let an idle page grow one huge recording: restart when nothing is being typed.
            val quiet = SystemClock.uptimeMillis() - lastTextChangeMs > 3_000L
            if (saving && recorder.isRecording && quiet && recorder.sampleCount > MAX_IDLE_SAMPLES) {
                recorder.cancel()
                startTuningRecording()
            }
            main.postDelayed(this, 5_000L) // run again in 5000 ms (5 s). SAFE EDIT POINT: interval.
        }
    }

    // LIFECYCLE: onCreate runs ONCE when the screen is first created. Build the UI here.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTypedListenBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // Keep the on-screen keyboard open, and shrink the layout so it isn't covered.
        // `or` combines two flag values (bitwise OR).
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
        )
        dataset = LocalDatasetStore(this)
        settings = ProjectSettings(this)
        binding.toolbar.setNavigationOnClickListener { finish() } // back arrow closes screen
        // Debug switch: show/hide the technical debug line. `_` = ignored parameter.
        binding.debugSwitch.setOnCheckedChangeListener { _, checked -> binding.debugLine.isVisible = checked }
        // Remembered across visits, so searches are not silently unsaved after reopening the page.
        // SharedPreferences = tiny key/value storage on the phone.
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        binding.saveSwitch.isChecked = prefs.getBoolean(KEY_SAVE, false)
        setSaving(binding.saveSwitch.isChecked)
        binding.saveSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(KEY_SAVE, checked).apply()
            setSaving(checked)
        }
        buildGuessRows()
        showGuess(null)

        // Search key on the keyboard -> onSearch(text). Returning true = "I handled it".
        // `?.` = safe call (skip if null); `.orEmpty()` = turn null into "".
        binding.typedInput.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                onSearch(v.text?.toString().orEmpty())
                true
            } else {
                false
            }
        }
        // Runs after EVERY text change in the search box.
        binding.typedInput.doAfterTextChanged { onTextChanged(it?.toString().orEmpty()) }

        // Callbacks arrive on the sensor thread; listeners do their work there.
        // Every motion sample goes to each model (if it exists) and, when tuning, to the recorder.
        collector = SensorCollector(this) { sample ->
            listener?.offer(sample)
            localListener?.offer(sample)
            if (saving) recorder.offer(sample)
        }

        // Load model files on a background thread (slow), then come back to the main thread.
        loader.execute {
            val workflow = TapWorkflow(this)
            val active = workflow.models.load()
            val local = workflow.localOnly.load()
            val dual = workflow.hasFederatedDistinctFromLocal() && local != null && active != null
            main.post {
                if (isFinishing) return@post // screen already closed; do nothing
                if (active == null) {
                    // No trained model yet: tell the user instead of running.
                    binding.filterChip.setText(R.string.search_filter_untrained)
                    binding.verdict.setText(R.string.search_verdict_untrained)
                    return@post
                }
                installListeners(active = active, local = if (dual) local else null)
            }
        }

        binding.typedInput.post { focusKeyboard() } // after layout, put the cursor in the box
    }

    // LIFECYCLE: onResume = screen visible and active (first open or coming back).
    // Start sensors and reset the models' internal state so old taps don't leak in.
    override fun onResume() {
        super.onResume()
        listener?.reset()
        localListener?.reset()
        collector.start(SensorCollector.TAP_SAMPLING_US, Handler(sensorThread.looper))
        if (saving) startTuningRecording()
        main.postDelayed(trimRecording, 5_000L)
        focusKeyboard()
    }

    /** Creates the QueryListener(s) once models are loaded. Events come back via [apply]. */
    private fun installListeners(active: TapModelBundle, local: TapModelBundle?) {
        threshold = active.threshold
        dualCompare = local != null
        // Listener callbacks happen on the sensor thread; main.post hops to the UI thread.
        listener = QueryListener(active) { event -> main.post { apply(event, fromLocal = false) } }
        // `local?.let { ... }` = build the second listener only if a local model exists.
        localListener = local?.let { bundle ->
            QueryListener(bundle) { event -> main.post { apply(event, fromLocal = true) } }
        }
        binding.filterChip.setText(
            if (dualCompare) R.string.search_filter_dual else R.string.search_filter_on,
        )
    }

    // LIFECYCLE: onPause = screen leaving the foreground. Cancel timers, stop sensors, and drop
    // any unfinished recording.
    override fun onPause() {
        main.removeCallbacks(showPendingResults)
        main.removeCallbacks(trimRecording)
        collector.stop()
        if (recorder.isRecording) recorder.cancel()
        super.onPause()
    }

    // LIFECYCLE: onDestroy = screen permanently closed. Shut down background threads.
    override fun onDestroy() {
        loader.shutdownNow()
        sensorThread.quitSafely()
        super.onDestroy()
    }

    // ---- Filter events -------------------------------------------------------------------

    /**
     * Handles one event from a model. Runs on the main thread.
     * Event kinds: Typing (a tap was seen), Idle (nothing), Scored (a typing burst ended and the
     * model produced a verdict: blocked or allowed).
     */
    private fun apply(event: QueryListener.Event, fromLocal: Boolean) {
        if (isFinishing) return
        // Local listener only contributes catch attribution; UI follows the active/federated model.
        if (fromLocal) {
            // `is X` = "is this event of type X?" (and then smart-casts so you can use its fields).
            if (event is QueryListener.Event.Scored && event.flagged) {
                localCaught = event.result.label
                if (lastFlag != null) refreshCaughtLabel(event.result.tapCount)
                tryRecordSession()
            }
            return
        }
        // `when (event)` = Kotlin's switch over event types.
        when (event) {
            is QueryListener.Event.Typing -> {
                if (event.taps == 1) {
                    // First tap of a new query: reset all per-query state and hide old cards.
                    lastFlag = null
                    localCaught = null
                    globalCaught = null
                    scoredThisQuery = false
                    lastActiveResult = null
                    lastActiveFlagged = false
                    submittedQuery = null
                    binding.blockedCard.isVisible = false
                    binding.resultsCard.isVisible = false
                }
                showTaps(event.taps)
                showGuess(event.guess)
                // Which of google/yahoo/other has the highest probability? `?:` = fallback if empty.
                val lean = event.guess.probabilities.maxByOrNull { it.value }?.key ?: TypedLabel.OTHER
                binding.verdict.text = getString(R.string.search_verdict_leaning, nameOf(lean))
            }
            QueryListener.Event.Idle -> Unit // `Unit` = do nothing
            is QueryListener.Event.Scored -> {
                showTaps(event.result.tapCount)
                showGuess(event.result)
                if (binding.debugSwitch.isChecked) showDebug(event)
                lastActiveResult = event.result
                lastActiveFlagged = event.flagged
                tryRecordSession()
                if (event.flagged) {
                    // BLOCKED: show the "Search blocked" card.
                    lastFlag = event.result.label
                    globalCaught = event.result.label
                    showBlocked(event.result.label, event.result.tapCount)
                    binding.verdict.text = getString(
                        R.string.search_verdict_blocked_by,
                        event.result.tapCount,
                        event.result.label.displayName,
                        caughtByLabel(),
                    )
                } else {
                    // Federated allowed; local may still have flagged — wait a beat for attribution.
                    if (dualCompare) {
                        // SAFE EDIT POINT: LOCAL_CATCH_WAIT_MS (bottom of file) = how long to wait.
                        main.postDelayed({
                            if (isFinishing || lastFlag != null) return@postDelayed
                            if (localCaught != null) {
                                // `!!` = "I'm sure this isn't null" (crashes if it is).
                                lastFlag = localCaught
                                showBlocked(localCaught!!, event.result.tapCount)
                                binding.verdict.text = getString(
                                    R.string.search_verdict_blocked_by,
                                    event.result.tapCount,
                                    localCaught!!.displayName,
                                    getString(R.string.search_caught_by_local),
                                )
                            } else {
                                // Nobody blocked it: show the pretend results.
                                binding.verdict.text =
                                    getString(R.string.search_verdict_allowed, event.result.tapCount)
                                pendingSearch?.let { showResults(it) }
                            }
                            pendingSearch = null
                        }, LOCAL_CATCH_WAIT_MS)
                    } else {
                        binding.verdict.text = getString(R.string.search_verdict_allowed, event.result.tapCount)
                        pendingSearch?.let { showResults(it) }
                        pendingSearch = null
                    }
                    main.removeCallbacks(showPendingResults)
                    return
                }
                pendingSearch = null
                main.removeCallbacks(showPendingResults)
            }
        }
    }

    /** Text saying which model(s) caught the query (local, federated/global, or both). */
    // `= when { ... }` is a function whose body is a single if/else-if chain (first true wins).
    private fun caughtByLabel(): String = when {
        !dualCompare -> getString(R.string.search_caught_by_local)
        localCaught != null && globalCaught != null -> getString(R.string.search_caught_by_both)
        localCaught != null && globalCaught == null -> getString(R.string.search_caught_by_local)
        localCaught == null && globalCaught != null -> getString(R.string.search_caught_by_global)
        else -> getString(R.string.search_caught_by_both)
    }

    /** Re-writes the blocked-card text after late info about who caught it. */
    private fun refreshCaughtLabel(taps: Int) {
        val label = lastFlag ?: return // `?: return` = "if null, exit this function"
        binding.blockedBody.text = getString(
            R.string.search_blocked_body_by,
            label.displayName,
            taps,
            caughtByLabel(),
        )
        binding.verdict.text = getString(
            R.string.search_verdict_blocked_by,
            taps,
            label.displayName,
            caughtByLabel(),
        )
    }

    /** User pressed the keyboard's search key. */
    private fun onSearch(text: String) {
        val query = text.trim()
        if (query.isEmpty()) return
        submittedQuery = query
        // The verdict comes when the IMU sees the typing pause (usually within half a second).
        if (lastFlag == null) {
            pendingSearch = query
            main.removeCallbacks(showPendingResults)
            // If no verdict arrives in RESULTS_FALLBACK_MS, show the pretend results anyway.
            main.postDelayed(showPendingResults, RESULTS_FALLBACK_MS)
        }
        binding.typedInput.selectAll() // next typing replaces the query, like a real search box
        if (saving) saveTuningSearch(query)
        // Session accuracy only on Enter — if pause already scored, count now; else wait for Scored.
        tryRecordSession()
        if (!scoredThisQuery && dualCompare) {
            main.postDelayed({ tryRecordSession() }, LOCAL_CATCH_WAIT_MS)
        }
    }

    /**
     * Count one session trial only after Enter/search. Pause-only IMU scores do not inflate this.
     * Saved tuning trials were already Enter-only via [saveTuningSearch].
     */
    private fun tryRecordSession() {
        if (scoredThisQuery) return // already counted
        val query = submittedQuery ?: return // Enter not pressed yet
        val pred = lastActiveResult?.label ?: return // no model verdict yet
        scoredThisQuery = true
        val truth = TypedLabel.fromCollectLabel(query) // what the typed text really was
        sessionTotal++
        if (truth == pred) sessionCorrect++
        if (localCaught != null) sessionLocalFlags++
        if (lastActiveFlagged || globalCaught != null) sessionGlobalFlags++
        refreshSessionStats()
    }

    /** Updates the "x/y correct (pct)" line; hidden until at least one query counted. */
    private fun refreshSessionStats() {
        if (sessionTotal == 0) {
            binding.sessionStats.isVisible = false
            return
        }
        // "%.0f%%" = number with no decimals followed by a literal % sign.
        val pct = "%.0f%%".format(100f * sessionCorrect / sessionTotal)
        val dual = if (dualCompare) {
            getString(R.string.search_session_dual, sessionLocalFlags, sessionGlobalFlags)
        } else {
            ""
        }
        binding.sessionStats.isVisible = true
        binding.sessionStats.text = getString(R.string.search_session_stats, sessionCorrect, sessionTotal, pct, dual)
    }

    /** Creates the three probability bars (google / yahoo / other) once at startup. */
    private fun buildGuessRows() {
        binding.guessRows.removeAllViews()
        // SAFE EDIT POINT: change which labels get a bar (order = display order).
        for (label in listOf(TypedLabel.GOOGLE, TypedLabel.YAHOO, TypedLabel.OTHER)) {
            val row = ItemMetricRowBinding.inflate(layoutInflater, binding.guessRows, false)
            row.metricName.text = nameOf(label)
            binding.guessRows.addView(row.root)
            guessRows[label] = row
        }
    }

    /** Display name for a label; OTHER is shown with its own string (search_other_label in strings.xml). */
    private fun nameOf(label: TypedLabel): String =
        if (label == TypedLabel.OTHER) getString(R.string.search_other_label) else label.displayName

    /** Fills each bar with the model's probability (0-100%). Null result = clear bars. */
    private fun showGuess(result: WordSpotter.Result?) {
        // `(label, row)` destructures each map entry into key and value.
        for ((label, row) in guessRows) {
            val p = result?.probabilities?.get(label) ?: 0f
            row.metricBar.progress = (p * 100).toInt()
            row.metricValue.text = if (result == null) "" else getString(R.string.percent_format, p * 100f)
        }
    }

    /** Shows "N taps" and one dot per tap (up to MAX_DOTS). */
    private fun showTaps(n: Int) {
        binding.tapCount.text = getString(R.string.search_tap_count, n)
        val dots = binding.tapDots
        // Convert dp (device-independent size) to real pixels. SAFE EDIT POINT: 10 = dot size, 5 = gap (dp).
        val size = (10 * resources.displayMetrics.density).toInt()
        val gap = (5 * resources.displayMetrics.density).toInt()
        // Add dots until there are n, then remove extras. `.apply { ... }` configures the object it's called on.
        while (dots.childCount < n && dots.childCount < MAX_DOTS) {
            dots.addView(
                View(this).apply { setBackgroundResource(R.drawable.bg_dot) },
                LinearLayout.LayoutParams(size, size).apply { marginEnd = gap },
            )
        }
        while (dots.childCount > n) dots.removeViewAt(dots.childCount - 1)
    }

    /** Shows the "Search blocked" card (hides the pretend results). Title: search_blocked_title in strings.xml. */
    private fun showBlocked(label: TypedLabel, taps: Int) {
        binding.resultsCard.isVisible = false
        binding.blockedTitle.setText(R.string.search_blocked_title)
        binding.blockedBody.text = getString(
            R.string.search_blocked_body_by,
            label.displayName,
            taps,
            caughtByLabel(),
        )
        binding.blockedCard.isVisible = true
    }

    /** Shows the pretend search-results card (unless the blocked card is already up). */
    private fun showResults(query: String) {
        if (binding.blockedCard.isVisible) return
        binding.resultsTitle.text = getString(R.string.search_results_title, query)
        binding.resultsCard.isVisible = true
    }

    /** Debug line (only when the Debug switch is on): raw scores, margin, threshold, timing. */
    private fun showDebug(e: QueryListener.Event.Scored) {
        val s = e.result.scores
        // Highest-scoring competitor of google/yahoo.
        val bestOther = WordSpotter.COMPETITORS.maxBy { s.getValue(it) }
        binding.debugLine.text = getString(
            R.string.typed_listen_debug_line,
            e.result.tapCount,
            s.getValue(TypedWordBank.GOOGLE),
            s.getValue(TypedWordBank.YAHOO),
            bestOther,
            s.getValue(bestOther),
            e.result.margin,
            threshold,
            e.scoreMs,
            // `"${...}"` inserts a value into text. Optional suffixes are added with if/else expressions.
        ) + (if (e.early) " · early" else "") + (if (e.carried) " · joined across pause" else "") +
            " · pause ${listener?.queryGapMs ?: 0} ms"
    }

    // ---- Opt-in tuning capture -----------------------------------------------------------

    /** Turns "Save my searches for tuning" on/off. On = start recording; off = discard recording. */
    private fun setSaving(on: Boolean) {
        saving = on
        if (on) startTuningRecording() else if (recorder.isRecording) recorder.cancel()
        showSaveStatus()
    }

    /** Updates the line under the switch: how many searches saved this visit and in total. */
    private fun showSaveStatus() {
        val total = getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_SAVED_TOTAL, 0)
        binding.saveStatus.text = if (saving) {
            getString(R.string.search_saved_count, savedCount, total)
        } else {
            getString(R.string.search_save_explain) + " " + getString(R.string.search_saved_total, total)
        }
    }

    /** Begins a new tuning recording tagged with the grip chosen in the Play screen. */
    private fun startTuningRecording() {
        if (recorder.isRecording) return
        recorder.start(
            label = "",
            task = TrialTask.TYPED_TAP,
            clientRole = settings.clientRole,
            notes = TapTrainer.LIVE_KEYBOARD_NOTE,
            sessionTag = TypedPlayActivity.currentGrip(this),
        )
    }

    /**
     * Text-change labels for tuning only: the system keyboard reports characters, not touches,
     * so each label is the key's centre at the time the text changed (tens of ms after the tap).
     */
    private fun onTextChanged(text: String) {
        lastTextChangeMs = SystemClock.uptimeMillis()
        val before = previousText
        previousText = text
        if (!saving || !recorder.isRecording) return
        val now = SystemClock.elapsedRealtimeNanos()
        // Work out what key was pressed by comparing old and new text:
        //  one char longer = that char typed; length 1 = typed over a selection;
        //  one char shorter = backspace; anything else (paste etc.) = ignore (null -> return).
        val key = when {
            text.length == before.length + 1 && text.startsWith(before) -> text.last().toString()
            text.length == 1 -> text // typed over a selected query
            text.length == before.length - 1 && before.startsWith(text) -> TouchLabel.KEY_BACKSPACE
            else -> null
        } ?: return
        val label = if (key == " ") TouchLabel.KEY_SPACE else key.lowercase()
        val k = KeyboardLayout.key(label) ?: return // unknown key: skip
        recorder.offerTouch(TouchLabel(now, k.cx, k.cy, k.label))
    }

    /** Called on search press while tuning: closes out and saves the current recording. */
    private fun saveTuningSearch(query: String) {
        if (!recorder.isRecording) return
        // `!!` = assert non-null (the Enter key always exists in the layout).
        val enter = KeyboardLayout.key(TouchLabel.KEY_ENTER)!!
        recorder.offerTouch(TouchLabel(SystemClock.elapsedRealtimeNanos(), enter.cx, enter.cy, enter.label))
        // Keep recording briefly so the search tap's motion window is complete.
        main.postDelayed({
            if (!saving || !recorder.isRecording) return@postDelayed
            val trial = recorder.stop()
            // Save on the background thread; `.copy(label = ...)` makes a duplicate with a new label.
            loader.execute { dataset.save(trial.copy(label = query.lowercase())) }
            savedCount++
            val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.edit().putInt(KEY_SAVED_TOTAL, prefs.getInt(KEY_SAVED_TOTAL, 0) + 1).apply()
            showSaveStatus()
            startTuningRecording() // begin the next recording right away
        }, TAIL_MS)
    }

    /** Puts the cursor in the search box and opens the system keyboard. */
    private fun focusKeyboard() {
        binding.typedInput.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager // `as` = cast to a type
        imm.showSoftInput(binding.typedInput, InputMethodManager.SHOW_IMPLICIT)
    }

    // `companion object` = Kotlin's version of Java "static": constants shared by the class.
    // `const val` = fixed at compile time; trailing "L" = Long number; `1_500` = 1500 (underscores
    // only help reading). All *_MS values are milliseconds (1000 ms = 1 second).
    companion object {
        private const val PREFS = "typed_listen"           // storage file name
        private const val KEY_SAVE = "save_for_tuning"     // remembers the save switch
        private const val KEY_SAVED_TOTAL = "saved_total"  // remembers lifetime saved count
        // SAFE EDIT POINT: how long to wait for a model verdict before showing results anyway.
        private const val RESULTS_FALLBACK_MS = 1_500L
        /** Wait for the silent local listener when federated allowed the query. */
        private const val LOCAL_CATCH_WAIT_MS = 400L
        // Extra recording after search press (keep >= 150 so the tap's motion window completes).
        private const val TAIL_MS = 400L
        private const val MAX_DOTS = 24 // max tap dots drawn
        /** ~30 s at 200 Hz. */
        private const val MAX_IDLE_SAMPLES = 6_000
    }
}
