package edu.iot.phoneangle.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import edu.iot.phoneangle.R
import edu.iot.phoneangle.TransportMode
// Auto-generated from res/layout/fragment_federate.xml.
import edu.iot.phoneangle.databinding.FragmentFederateBinding
import edu.iot.phoneangle.federation.FederationOps
import edu.iot.phoneangle.federation.FederationTransport
import edu.iot.phoneangle.federation.RemoteStatus
import edu.iot.phoneangle.federation.TransportException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// ---------------------------------------------------------------------------------------
// FILE PURPOSE
//   The "Sync" tab: federated learning. Instead of uploading raw sensor data, each phone
//   trains locally and uploads only model updates; a server (GitHub repo or a LAN server)
//   combines them into a better "global" model that phones download.
//   Main button: "Run my turn" does the whole cycle (train -> send -> wait -> get global).
//   Optional sections: connection settings and manual single steps (train / send / get
//   global / aggregate).
//
// THREADING (important):
//   Network and training are slow, so they run on `executor` (background thread). Views may
//   only be touched on the UI thread, so results go back via `activity?.runOnUiThread { }`.
//   The `busy` flag prevents two jobs from running at once.
//
// FRAGMENT LIFECYCLE USED HERE:
//   onCreateView -> onViewCreated (fill fields, attach click handlers)
//   onResume (refresh + ask server for status)
//   onPause (save typed connection fields)
//   onDestroyView (cancel waiting, drop views) -> onDestroy (stop background thread)
//
// SAFE EDIT POINTS
//   - Wording: res/values/strings.xml (fed_* strings). Layout: res/layout/fragment_federate.xml.
//   - Activity-log length: the `12` in ActivityLog.add (lines kept). Timestamp format "HH:mm:ss".
//   - Payload dialog look: font size 12f, padding 16f, height 0.55f (55% of the screen) in
//     showPayloadDialog().
//   - GitHub token page URL in openTokenPage().
//   - AVOID editing runTask / runTurn threading plumbing or the `_binding == null` guards.
// ---------------------------------------------------------------------------------------

/** In-memory activity log that survives switching tabs. */
// `object` = a singleton: exactly one instance exists for the whole app. Call it directly as
// ActivityLog.add("..."). Being an object (not tied to the Fragment) is why the log persists
// while tab Fragments are destroyed and recreated.
object ActivityLog {
    // ArrayDeque = list efficient at adding to the front/removing from the back.
    private val lines = ArrayDeque<String>()
    // Formats a Date as hours:minutes:seconds.
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    // @Synchronized: only one thread at a time may run this (background tasks log too).
    @Synchronized
    fun add(message: String) {
        // "${...}" inserts a value into a string. Newest message goes first.
        lines.addFirst("${fmt.format(Date())}  $message")
        // Keep only the 12 newest lines (increase 12 to remember more).
        while (lines.size > 12) lines.removeLast()
    }

    // The whole log as text, one message per line.
    @Synchronized
    fun text(): String = lines.joinToString("\n")
}

/**
 * Sync tab — one-press federated turn (plus optional connection / manual steps).
 */
class FederateFragment : Fragment(), Refreshable {

    // View-binding pair (see HomeFragment): views exist only between onCreateView and onDestroyView.
    private var _binding: FragmentFederateBinding? = null
    private val binding get() = _binding!!

    // Helper object that implements federation actions (train, send, fetch, aggregate...).
    private lateinit var ops: FederationOps
    // Background thread for slow work.
    private val executor = Executors.newSingleThreadExecutor()
    // Thread-safe flags: `busy` = a job is running; `cancelWait` = user left, stop waiting.
    private val busy = AtomicBoolean(false)
    private val cancelWait = AtomicBoolean(false)
    // Last text describing the server's status (shown under the local status).
    private var remoteText: String = ""
    // Last uploaded payload as readable text (`String?` may be null); shown by "Show payload".
    private var lastPayloadPreview: String? = null

    // LIFECYCLE 1: inflate layout.
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        _binding = FragmentFederateBinding.inflate(inflater, container, false)
        return binding.root
    }

    // LIFECYCLE 2: views exist. Fill fields and wire buttons.
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        ops = FederationOps(requireContext())

        // Select the saved transport mode (GitHub vs LAN server) in the toggle.
        binding.modeToggle.check(if (ops.settings.transportMode == TransportMode.GIT) R.id.modeGit else R.id.modeLan)
        // Lambda args: `_` = ignored, `id` = which button, `checked` = now selected or not.
        binding.modeToggle.addOnButtonCheckedListener { _, id, checked ->
            // Ignore the "unchecked" half of a switch. `return@name` exits just this lambda.
            if (!checked) return@addOnButtonCheckedListener
            ops.settings.transportMode = if (id == R.id.modeGit) TransportMode.GIT else TransportMode.LAN
            // `?.` = only call if the cast succeeded (activity really is a ShellHost).
            (activity as? ShellHost)?.refreshChips()
            remoteText = ""
            refresh()
            refreshRemoteStatus()
        }

        // Pre-fill text boxes with saved connection settings.
        binding.serverUrlInput.setText(ops.settings.serverBaseUrl)
        binding.githubRepoInput.setText(ops.settings.githubRepo)
        binding.githubTokenInput.setText(ops.settings.githubToken)

        // "Connection" and "Manual" buttons expand/collapse their sections and flip their labels.
        binding.connectionToggle.setOnClickListener {
            val show = !binding.connectionSection.isVisible
            binding.connectionSection.isVisible = show
            binding.connectionToggle.setText(if (show) R.string.fed_connection_hide else R.string.fed_connection_show)
        }
        binding.manualToggle.setOnClickListener {
            val show = !binding.manualSection.isVisible
            binding.manualSection.isVisible = show
            binding.manualToggle.setText(if (show) R.string.fed_manual_hide else R.string.fed_manual_show)
        }

        // Button wiring: each `{ ... }` is the code run on tap.
        binding.runTurnButton.setOnClickListener { runTurn() }
        binding.showPayloadButton.setOnClickListener { showPayloadDialog(lastPayloadPreview) }
        binding.refreshStatusButton.setOnClickListener { refreshRemoteStatus() }
        binding.settingsButton.setOnClickListener { (activity as? ShellHost)?.openIdentityDialog() }
        binding.getTokenButton.setOnClickListener { openTokenPage() }
        binding.testConnectionButton.setOnClickListener { testConnection() }
        // Manual steps 1-3 plus the aggregator.
        binding.step1Button.setOnClickListener { stepTrain() }
        binding.step2Button.setOnClickListener { stepSend() }
        binding.step3Button.setOnClickListener { stepGetGlobal() }
        binding.aggregateButton.setOnClickListener { stepAggregate() }
    }

    // LIFECYCLE 3: leaving the tab; persist whatever the user typed.
    override fun onPause() {
        saveConnectionFields()
        super.onPause()
    }

    // LIFECYCLE 4: visible. Update local and remote status.
    override fun onResume() {
        super.onResume()
        refresh()
        refreshRemoteStatus()
    }

    // LIFECYCLE 5: views destroyed. Tell any waiting job to stop; drop binding.
    override fun onDestroyView() {
        cancelWait.set(true)
        _binding = null
        super.onDestroyView()
    }

    // LIFECYCLE 6: fragment finished; stop the worker thread.
    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    /** Redraw status text, hints and button enabled-state from saved settings. */
    override fun refresh() {
        if (_binding == null) return
        val s = ops.settings
        val git = s.transportMode == TransportMode.GIT
        // Show the hint that matches the selected mode.
        binding.modeHint.setText(if (git) R.string.fed_mode_git_hint else R.string.fed_mode_lan_hint)
        // GitHub fields vs LAN-URL field: show only the ones that apply.
        binding.gitFields.isVisible = git
        binding.serverUrlLayout.isVisible = !git
        val global = ops.localGlobalRound()  // which global model round this phone holds (0 = none)
        val local = getString(
            R.string.fed_status_local,
            s.displayLabel(),
            if (global == 0) getString(R.string.fed_no_global) else getString(R.string.fed_global_round, global),
        )
        // If we have remote info, add it after a blank line ("\n\n").
        binding.fedStatus.text = if (remoteText.isBlank()) local else "$local\n\n$remoteText"
        // `.ifBlank { ... }` = use the fallback text when the log is empty.
        binding.fedLog.text = ActivityLog.text().ifBlank { getString(R.string.fed_log_empty) }
        // Disable buttons while a job is running.
        setRoundButtonsEnabled(!busy.get())
        binding.runTurnButton.isEnabled = !busy.get()
    }

    /** Save the three text boxes into settings. `?.toString().orEmpty()` = text, or "" if null. */
    private fun saveConnectionFields() {
        if (_binding == null) return
        ops.settings.serverBaseUrl = binding.serverUrlInput.text?.toString().orEmpty()
        ops.settings.githubRepo = binding.githubRepoInput.text?.toString().orEmpty()
        ops.settings.githubToken = binding.githubTokenInput.text?.toString().orEmpty()
    }

    /** Open the browser at GitHub's "create access token" page. */
    private fun openTokenPage() {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/settings/personal-access-tokens/new")))
    }

    /** "Test connection": ping the server in the background and show the result. */
    private fun testConnection() {
        saveConnectionFields()
        binding.testConnectionButton.isEnabled = false
        binding.testConnectionResult.setText(R.string.dev_testing)
        executor.execute {
            // runCatching wraps errors into a result; fold() then maps success/failure to a message.
            val message = runCatching { FederationTransport.create(ops.settings).ping() }
                .fold(
                    onSuccess = { getString(R.string.dev_test_ok, it) },   // `it` = the ping result
                    onFailure = { getString(R.string.dev_test_failed, it.message ?: it.javaClass.simpleName) },
                )
            // Back on the UI thread to update views.
            activity?.runOnUiThread {
                if (_binding == null) return@runOnUiThread
                binding.testConnectionButton.isEnabled = true
                binding.testConnectionResult.text = message
                (activity as? ShellHost)?.refreshChips()
                refreshRemoteStatus()
            }
        }
    }

    /** The big "Run my turn" button: runs the whole federated cycle on the background thread. */
    private fun runTurn() {
        // Atomically claim the `busy` flag; if someone already holds it, do nothing.
        if (!busy.compareAndSet(false, true)) return
        saveConnectionFields()
        cancelWait.set(false)
        // Switch UI to "running" state.
        binding.fedProgress.isVisible = true
        binding.runTurnButton.isEnabled = false
        binding.runTurnButton.setText(R.string.fed_turn_running)
        setRoundButtonsEnabled(false)
        binding.turnStatus.setText(R.string.fed_turn_starting)
        executor.execute {
            val result = runCatching {
                // Three callbacks (lambdas) are passed in so the background job can report back:
                ops.runMyTurn(
                    // Called with a progress message ("training...", "uploading...").
                    onProgress = { line ->
                        ActivityLog.add(line)
                        activity?.runOnUiThread {
                            if (_binding != null) {
                                binding.turnStatus.text = line
                                binding.fedLog.text = ActivityLog.text()
                            }
                        }
                    },
                    // Called once our update has been uploaded; shows what was sent.
                    onUploaded = { sent ->
                        lastPayloadPreview = sent.preview
                        ActivityLog.add(sent.summary)
                        activity?.runOnUiThread {
                            if (_binding != null) {
                                binding.turnStatus.text = sent.summary
                                binding.fedLog.text = ActivityLog.text()
                                showPayloadDialog(sent.preview)
                            }
                        }
                    },
                    // Asked repeatedly while waiting; return true to abort.
                    cancelled = { cancelWait.get() },
                )
            }
            // Job finished (success or error): restore the UI on the UI thread.
            activity?.runOnUiThread {
                busy.set(false)
                if (_binding == null) return@runOnUiThread
                binding.fedProgress.isVisible = false
                binding.runTurnButton.isEnabled = true
                binding.runTurnButton.setText(R.string.fed_turn_button)
                setRoundButtonsEnabled(true)
                result.onSuccess { msg ->
                    ActivityLog.add(msg)
                    binding.turnStatus.text = msg
                }.onFailure { e ->
                    // Show the error text, or the exception's class name if there is none.
                    val msg = e.message ?: e.javaClass.simpleName
                    ActivityLog.add(getString(R.string.fed_log_error, msg))
                    binding.turnStatus.text = msg
                }
                (activity as? ShellHost)?.refreshChips()
                refresh()
            }
        }
    }

    /** Enable/disable the four manual-step buttons together. */
    private fun setRoundButtonsEnabled(enabled: Boolean) {
        binding.step1Button.isEnabled = enabled
        binding.step2Button.isEnabled = enabled
        binding.step3Button.isEnabled = enabled
        binding.aggregateButton.isEnabled = enabled
    }

    /** Ask the server who has submitted updates and show it. Runs in the background. */
    private fun refreshRemoteStatus() {
        val noneText = getString(R.string.fed_remote_nobody)
        val template = getString(R.string.fed_status_remote)
        // Trailing `{ ... }` is the `block` run on the background thread (see runTask below).
        // `onFailure = { ... }` is a named lambda argument run if it fails.
        runTask(showProgress = false, onFailure = { remoteText = getString(R.string.fed_remote_unreachable) }) {
            val t = ops.transport()
            val status = t.status()
            val waiting = status.pendingClients.joinToString(", ").ifBlank { noneText }
            // String.format fills the %s/%d placeholders in the template string.
            remoteText = String.format(
                template, t.label, status.latestGlobalRound, status.pendingRound, waiting,
            )
        }
    }

    // Format a 0..1 fraction as a percentage string, or "n/a" when missing (null).
    // `v?.let { ... }` runs the block only when v is not null; `?:` supplies the fallback.
    private fun percent(v: Float?): String =
        v?.let { getString(R.string.percent_format, it * 100f) } ?: "n/a"

    // MANUAL STEP 1: train locally starting from the current global model.
    // `= runTask { ... }`: the function body is just this one call; the braces are its block.
    private fun stepTrain() = runTask {
        val outcome = ops.trainFromGlobal(ops.transport())
        val b = outcome.bundle
        ActivityLog.add(
            getString(
                R.string.fed_log_trained,
                b.round,
                outcome.trainCount,
                percent(b.trainAccuracy),
                percent(b.testAccuracy),
            ),
        )
    }

    // MANUAL STEP 2: upload our model update, then show the user what was sent.
    private fun stepSend() = runTask {
        val sent = ops.sendUpdate(ops.transport())
        lastPayloadPreview = sent.preview
        ActivityLog.add(sent.summary)
        // We're on the background thread here, so dialogs must be shown via runOnUiThread.
        activity?.runOnUiThread { showPayloadDialog(sent.preview) }
    }

    /** Popup showing the exact data that was uploaded (privacy transparency). */
    private fun showPayloadDialog(preview: String?) {
        if (_binding == null) return
        val text = preview ?: getString(R.string.fed_payload_empty)
        // Convert 16 dp to pixels.
        val pad = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 16f, resources.displayMetrics,
        ).toInt()
        // Build views in code (no XML): a selectable monospace text box...
        val body = TextView(requireContext()).apply {
            setTextIsSelectable(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(pad, pad, pad, pad)
            this.text = text // `this.text` = the TextView's property; plain `text` = our local variable
        }
        // ...inside a scroll view that is 55% of the screen tall.
        val scroll = ScrollView(requireContext()).apply {
            addView(body)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.55f).toInt(),
            )
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.fed_payload_title)
            .setView(scroll)
            .setPositiveButton(R.string.fed_payload_continue, null)
            .show()
    }

    // MANUAL STEP 3: download the combined global model, or report that we must wait.
    private fun stepGetGlobal() = runTask {
        // `when (val r = ...)` stores the result in `r` and branches on its type (`is`).
        when (val r = ops.getGlobal(ops.transport())) {
            is FederationOps.GlobalResult.Updated -> ActivityLog.add(
                getString(
                    R.string.fed_log_global,
                    r.bundle.round,
                    r.bundle.contributors.joinToString(", ").ifBlank { "?" },
                    percent(r.accuracy),
                ),
            )
            is FederationOps.GlobalResult.Waiting -> ActivityLog.add(
                getString(R.string.fed_log_waiting, r.status.pendingRound, r.status.pendingClients.size),
            )
        }
    }

    // Snapshot of server status fetched in stepAggregate, read afterwards by confirmAggregate.
    private var statusForAggregate: RemoteStatus? = null

    // AGGREGATE: first fetch status in the background; on success `::confirmAggregate`
    // (a reference to that function) shows a confirmation dialog.
    private fun stepAggregate() = runTask(onSuccess = ::confirmAggregate) {
        statusForAggregate = ops.transport().status()
    }

    /** Ask "combine N updates now?" before aggregating. */
    private fun confirmAggregate() {
        val s = statusForAggregate ?: return
        // Nobody has sent anything: nothing to combine.
        if (s.pendingClients.isEmpty()) {
            ActivityLog.add(getString(R.string.fed_log_nothing_to_aggregate, s.pendingRound))
            refresh()
            return
        }
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.fed_aggregate_confirm_title, s.pendingRound))
            .setMessage(
                // Different wording when only one client has contributed.
                if (s.pendingClients.size < 2) {
                    getString(R.string.fed_aggregate_confirm_single, s.pendingClients.joinToString(", "))
                } else {
                    getString(R.string.fed_aggregate_confirm_message, s.pendingClients.size, s.pendingClients.joinToString(", "))
                },
            )
            .setPositiveButton(R.string.fed_aggregate_confirm_yes) { _, _ -> runAggregate() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Actually combine all pending updates into a new global model. */
    private fun runAggregate() = runTask {
        val bundle = ops.aggregate(ops.transport())
        ActivityLog.add(
            getString(
                R.string.fed_log_aggregated,
                bundle.round,
                bundle.contributors.joinToString(", "),
                percent(bundle.testAccuracy),
            ),
        )
    }

    /**
     * Shared helper for the manual steps: runs `block` on the background thread, shows/hides
     * the progress bar and buttons, logs errors, refreshes the screen, then calls onSuccess.
     * Parameters with `= value` are optional. `(() -> Unit)?` = optional "no-argument function".
     */
    private fun runTask(
        showProgress: Boolean = true,
        onFailure: (() -> Unit)? = null,
        onSuccess: (() -> Unit)? = null,
        block: () -> Unit,
    ) {
        // Refuse to start if something is already running.
        if (!busy.compareAndSet(false, true)) return
        binding.fedProgress.isVisible = showProgress
        setButtonsEnabled(false)
        executor.execute {
            // Run the caller's code; any exception is captured in `result`.
            val result = runCatching(block)
            activity?.runOnUiThread {
                busy.set(false)
                if (_binding == null) return@runOnUiThread
                binding.fedProgress.isVisible = false
                setButtonsEnabled(true)
                result.onFailure { e ->
                    onFailure?.invoke() // custom failure hook if supplied
                    // Log the error unless a custom handler already covers a network (Transport) error.
                    if (onFailure == null || e !is TransportException) {
                        val msg = e.message ?: e.javaClass.simpleName
                        ActivityLog.add(getString(R.string.fed_log_error, msg))
                    }
                }
                (activity as? ShellHost)?.refreshChips()
                refresh()
                if (result.isSuccess) onSuccess?.invoke()
            }
        }
    }

    /** Enable/disable every action button at once. */
    private fun setButtonsEnabled(enabled: Boolean) {
        setRoundButtonsEnabled(enabled)
        binding.runTurnButton.isEnabled = enabled
        binding.refreshStatusButton.isEnabled = enabled
        binding.testConnectionButton.isEnabled = enabled
    }
}
