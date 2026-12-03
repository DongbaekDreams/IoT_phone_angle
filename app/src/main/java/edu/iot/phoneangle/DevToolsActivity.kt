package edu.iot.phoneangle

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import edu.iot.phoneangle.databinding.ActivityDevToolsBinding
import edu.iot.phoneangle.federation.FederationTransport
import edu.iot.phoneangle.ml.ModelStore
import edu.iot.phoneangle.store.LocalDatasetStore
import java.util.concurrent.Executors

/**
 * Rarely needed things: connection settings, HUD, experiments, and destructive resets.
 * Routine work lives on Home / Collect / Model / Sync / Results. Typed-word work is under Extra credit.
 *
 * WHAT THIS SCREEN DOES (for beginners)
 * - Text boxes for client id, server URL and GitHub repo/branch/token (saved via [ProjectSettings]).
 * - "Save" and "Test connection" buttons.
 * - Buttons that open other screens (HUD, Experiments, HUD settings).
 * - Buttons that DELETE data (trials, models) after a confirmation dialog.
 * Layout file: res/layout/activity_dev_tools.xml. Label text: res/values/strings.xml.
 */
class DevToolsActivity : AppCompatActivity() {

    // `lateinit` = assigned later in onCreate (can't be built before the screen exists).
    private lateinit var binding: ActivityDevToolsBinding // typed handle to every view in the XML layout
    private lateinit var settings: ProjectSettings        // persistent saved settings on the phone

    // A background worker thread. Network calls must NOT run on the main (UI) thread or the app
    // freezes / Android throws an error. `val` = fixed reference (can't be reassigned).
    private val executor = Executors.newSingleThreadExecutor()

    // LIFECYCLE: onCreate runs once when the screen is first created. Set up everything here.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDevToolsBinding.inflate(layoutInflater) // build views from XML
        setContentView(binding.root)                               // show them
        settings = ProjectSettings(this)

        // Back arrow in the toolbar: finish() closes this screen.
        binding.toolbar.setNavigationOnClickListener { finish() }

        // Fill each text box with the currently saved value.
        binding.clientIdInput.setText(settings.clientId)
        binding.serverUrlInput.setText(settings.serverBaseUrl)
        binding.githubRepoInput.setText(settings.githubRepo)
        binding.githubBranchInput.setText(settings.githubBranch)
        binding.githubTokenInput.setText(settings.githubToken)

        // BUTTON: Save -> write the text boxes to storage, then show a short popup message ("Toast").
        // `{ ... }` after setOnClickListener is a lambda: code that runs when the button is tapped.
        binding.saveButton.setOnClickListener {
            save()
            Toast.makeText(this, R.string.dev_saved, Toast.LENGTH_SHORT).show()
        }
        // BUTTON: Test connection -> pings the server (see testConnection below).
        binding.testButton.setOnClickListener { testConnection() }

        // NAVIGATION BUTTONS. `Foo::class.java` = "the Foo screen". open() launches it.
        // SAFE EDIT POINT: change the target class to send the button to a different screen.
        binding.openHudButton.setOnClickListener { open(MainActivity::class.java) }
        binding.openExperimentsButton.setOnClickListener { open(ExperimentsActivity::class.java) }
        binding.openHudSettingsButton.setOnClickListener { open(SettingsActivity::class.java) }

        // DESTRUCTIVE BUTTONS: ask "are you sure?" first; only if yes, run the code in the braces.
        // Message text: R.string.dev_clear_*_confirm in strings.xml.
        binding.clearTrialsButton.setOnClickListener {
            confirm(R.string.dev_clear_trials_confirm) { LocalDatasetStore(this).deleteAll() }
        }
        binding.clearModelsButton.setOnClickListener {
            confirm(R.string.dev_clear_models_confirm) { ModelStore(this).clearAll() }
        }
    }

    // LIFECYCLE: onPause runs when the screen leaves the foreground (user switches app, presses
    // Home, or opens another screen). Good place to auto-save, so typed text isn't lost.
    override fun onPause() {
        save()
        super.onPause()
    }

    // LIFECYCLE: onDestroy runs when the screen is permanently closed. Clean up the background
    // thread so it doesn't leak.
    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    /** Copies what's typed in the text boxes into persistent settings. */
    private fun save() {
        // `.ifBlank { ... }` = if the box is empty/spaces, use the fallback value in braces instead.
        // So an empty client id becomes the default id for this phone's role.
        settings.clientId = binding.clientIdInput.text.toString().ifBlank {
            ProjectSettings.defaultClientId(settings.clientRole) // static-like call: see "companion object" in ProjectSettings
        }
        settings.serverBaseUrl = binding.serverUrlInput.text.toString()
        settings.githubRepo = binding.githubRepoInput.text.toString()
        settings.githubBranch = binding.githubBranchInput.text.toString()
        settings.githubToken = binding.githubTokenInput.text.toString()
    }

    /** Saves, then contacts the server on a background thread and shows the result text. */
    private fun testConnection() {
        save()
        binding.testButton.isEnabled = false          // grey out the button so it can't be double-tapped
        binding.testResult.setText(R.string.dev_testing) // "Testing..." message
        // Everything inside executor.execute { } runs on the background thread.
        executor.execute {
            // runCatching = try/catch in one line: captures an exception instead of crashing.
            // .fold(onSuccess, onFailure) turns either outcome into a text message.
            // `?:` (Elvis) = "use the left value, unless it is null, then use the right".
            val message = runCatching { FederationTransport.create(settings).ping() }
                .fold(
                    onSuccess = { getString(R.string.dev_test_ok, it) },
                    onFailure = { getString(R.string.dev_test_failed, it.message ?: it.javaClass.simpleName) },
                )
            // Only the main thread may touch views, so hop back to it to show the result.
            runOnUiThread {
                binding.testButton.isEnabled = true
                binding.testResult.text = message
            }
        }
    }

    /**
     * Opens another screen. `cls: Class<*>` = "any Activity class".
     * `= startActivity(...)` is a one-line function body. Intent = Android's "please open X" message.
     */
    private fun open(cls: Class<*>) = startActivity(Intent(this, cls))

    /**
     * Shows a Yes/Cancel dialog. If Yes: runs [action] and shows a "Done" toast.
     * `action: () -> Unit` = a function you pass in that takes nothing and returns nothing.
     * `null` for the negative button listener means "just close the dialog".
     */
    private fun confirm(messageRes: Int, action: () -> Unit) {
        AlertDialog.Builder(this)
            .setMessage(messageRes)
            .setPositiveButton(R.string.dev_confirm_yes) { _, _ ->
                action()
                Toast.makeText(this, R.string.dev_done, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
