package edu.iot.phoneangle

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
// "Binding" classes are auto-generated from the XML layouts (res/layout/*.xml).
// They give typed access to every view by id, e.g. binding.settingSmooth.
import edu.iot.phoneangle.databinding.ActivitySettingsBinding
import edu.iot.phoneangle.databinding.ViewSettingSwitchBinding

/**
 * SETTINGS SCREEN: a list of on/off switches for the angle display (HUD).
 *
 * Each row = title + summary + a switch. Flipping a switch immediately saves the new value
 * through [AppSettings] (which stores it persistently on the phone), so there is no "Save" button.
 * Layout: res/layout/activity_settings.xml. Row layout: res/layout/view_setting_switch.xml.
 * Row text lives in res/values/strings.xml (R.string.setting_*).
 */
class SettingsActivity : AppCompatActivity() {

    // `lateinit var` = "I promise to assign this later (in onCreate), before using it."
    // Needed because Android objects like layouts can't be built when the class is constructed.
    // Using it before assignment crashes the app.
    private lateinit var binding: ActivitySettingsBinding
    private lateinit var settings: AppSettings

    // LIFECYCLE: onCreate runs once when this screen is first built.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Turn the XML layout into real views, then show it.
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        settings = AppSettings(this) // `this` = this Activity (gives access to phone storage)

        // Toolbar back arrow: finish() closes this screen and returns to the previous one.
        // `{ ... }` is a lambda = a little block of code run when the arrow is tapped.
        binding.settingsToolbar.setNavigationOnClickListener { finish() }

        // ---- One bindSwitch call per switch row. ----
        // Arguments: (row view, title text, summary text, current saved value, what to do on change).
        // The trailing `{ settings.x = it }` is the "on change" lambda; `it` is the new true/false.
        // SAFE EDIT POINTS: change the R.string.* names to use different labels (define them in
        // strings.xml). To add a new switch: add a row in activity_settings.xml, add a property in
        // AppSettings, then copy one of these blocks.
        bindSwitch(
            binding.settingSmooth,
            R.string.setting_smooth_title,
            R.string.setting_smooth_summary,
            settings.smoothNumbers,
        ) { settings.smoothNumbers = it }

        bindSwitch(
            binding.settingDeadZone,
            R.string.setting_dead_zone_title,
            R.string.setting_dead_zone_summary,
            settings.deadZone,
        ) { settings.deadZone = it }

        bindSwitch(
            binding.settingSparklines,
            R.string.setting_sparklines_title,
            R.string.setting_sparklines_summary,
            settings.showSparklines,
        ) { settings.showSparklines = it }

        bindSwitch(
            binding.settingHints,
            R.string.setting_hints_title,
            R.string.setting_hints_summary,
            settings.showHints,
        ) { settings.showHints = it }

        bindSwitch(
            binding.settingDetails,
            R.string.setting_details_title,
            R.string.setting_details_summary,
            settings.showDetails,
        ) { settings.showDetails = it }

        bindSwitch(
            binding.settingHaptic,
            R.string.setting_haptic_title,
            R.string.setting_haptic_summary,
            settings.hapticFeedback,
        ) { settings.hapticFeedback = it }

        bindSwitch(
            binding.settingKeepAwake,
            R.string.setting_keep_awake_title,
            R.string.setting_keep_awake_summary,
            settings.keepScreenOn,
        ) { settings.keepScreenOn = it }
    }

    /**
     * Fills in one switch row and wires it up.
     * - row: the row's views (title, summary, switch)
     * - titleRes / summaryRes: ids of text in strings.xml (Int because R.string.* are numeric ids)
     * - initial: starting position of the switch (the saved value)
     * - onChanged: a function taking Boolean and returning nothing `(Boolean) -> Unit`;
     *   it's called every time the user flips the switch (this is where the value is saved).
     * The trailing commas in the parameter list are legal Kotlin; they just make diffs tidier.
     */
    private fun bindSwitch(
        row: ViewSettingSwitchBinding,
        titleRes: Int,
        summaryRes: Int,
        initial: Boolean,
        onChanged: (Boolean) -> Unit,
    ) {
        row.settingTitle.setText(titleRes)
        row.settingSummary.setText(summaryRes)
        row.settingSwitch.isChecked = initial // set BEFORE adding the listener below
        // `{ _, checked -> ... }`: `_` means "ignore this parameter" (the switch itself).
        row.settingSwitch.setOnCheckedChangeListener { _, checked ->
            onChanged(checked)
        }
    }
}
