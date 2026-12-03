package edu.iot.phoneangle

import android.content.Intent
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.view.animation.AnimationUtils
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import edu.iot.phoneangle.databinding.ActivityMainBinding
import edu.iot.phoneangle.databinding.ViewAngleRowBinding

/**
 * THE "HUD" / LIVE ANGLE SCREEN.
 *
 * Shows the phone's tilt live as three numbers: pitch, roll, yaw (in degrees), a small 3D
 * orientation picture, optional sparkline graphs, and a gravity read-out.
 *   - pitch = tilting forward/back, roll = tilting left/right, yaw = turning like a compass.
 * Buttons: Calibrate (set "zero" to current pose), Reset (undo calibration), Settings (open
 * [SettingsActivity]).
 *
 * Where things live:
 *   - Layout (what's on screen): res/layout/activity_main.xml
 *   - Text/labels: res/values/strings.xml (R.string.xxx)
 *   - Sensor reading: OrientationTracker.kt; smoothing math: AngleDisplay.kt
 *   - User toggles: AppSettings.kt
 * Opened from Dev Tools (see DevToolsActivity).
 */
class MainActivity : AppCompatActivity() {

    // `lateinit var` = "will be assigned later (in onCreate); don't use before then."
    private lateinit var binding: ActivityMainBinding // typed access to every view in activity_main.xml
    private lateinit var settings: AppSettings         // saved on/off switches

    // `Type?` = "nullable": may hold null (nothing). Starts null; created in onCreate.
    // To use a nullable you must write `tracker?.start()` (the `?.` means "only call if not null").
    private var tracker: OrientationTracker? = null

    // `val` = cannot be reassigned; `var` = can be. This object does smoothing/dead-zone math.
    private val angleDisplay = AngleDisplay()

    // Most recent sensor reading (null until the first reading arrives).
    private var latestAngles: PhoneAngles? = null
    // True while the "smooth numbers" animation loop is running.
    private var animating = false

    // Lets us open Settings and be told when the user comes back, so we can re-apply their
    // choices right away. The lambda `{ applySettings() }` runs when Settings closes.
    private val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        applySettings()
    }

    // LIFECYCLE: onCreate runs ONCE when this screen is first created. Build UI + wire buttons here.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater) // turn XML into real views
        setContentView(binding.root)                           // show them
        settings = AppSettings(this)

        // Give each of the three rows its label and hint text.
        // SAFE EDIT POINT: change which strings are used (edit text itself in strings.xml).
        setupRow(binding.pitchRow, R.string.pitch_label, R.string.pitch_hint)
        setupRow(binding.rollRow, R.string.roll_label, R.string.roll_hint)
        setupRow(binding.yawRow, R.string.yaw_label, R.string.yaw_hint)

        // Create the sensor reader. The `{ angles -> ... }` block is a callback: it runs EVERY time
        // the sensor reports new angles (many times per second), on a background thread.
        tracker = OrientationTracker(this) { angles ->
            latestAngles = angles // remember it for the smooth loop
            if (!settings.smoothNumbers) {
                // Only the main (UI) thread may change views, hence runOnUiThread.
                runOnUiThread { renderAngles(angles) }
            }
            // If smoothing is ON, the smoothTick loop below draws instead.
        }

        // BUTTON: Settings -> open the Settings screen. `SettingsActivity::class.java` = that screen.
        // SAFE EDIT POINT: change the target class to navigate elsewhere.
        binding.settingsButton.setOnClickListener {
            settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
        }

        // BUTTON: Calibrate -> treat the current phone pose as "0, 0, 0".
        binding.calibrateButton.setOnClickListener {
            tracker?.calibrate()   // `?.` = skip safely if tracker is null
            angleDisplay.reset()
            updateStatusChip(calibrated = true, available = tracker?.isAvailable == true)
            pulseStatusChip()      // small animation on the status label
            if (settings.hapticFeedback) {
                binding.calibrateButton.performHapticFeedback(HapticFeedbackConstants.CONFIRM) // vibrate
            }
            // Toast = brief popup. Length: LENGTH_SHORT (~2s) or LENGTH_LONG (~3.5s).
            Toast.makeText(this, R.string.calibrated_toast, Toast.LENGTH_SHORT).show()
        }

        // BUTTON: Reset -> undo calibration, back to raw angles.
        binding.resetButton.setOnClickListener {
            tracker?.resetCalibration()
            angleDisplay.reset()
            updateStatusChip(calibrated = false, available = tracker?.isAvailable == true)
            if (settings.hapticFeedback) {
                binding.resetButton.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            Toast.makeText(this, R.string.reset_toast, Toast.LENGTH_SHORT).show()
        }

        applySettings() // apply the saved switches to the screen for the first time
    }

    // LIFECYCLE: onResume runs every time the screen becomes visible AND interactive
    // (first open, returning from another app/screen). Start sensors here.
    override fun onResume() {
        super.onResume()
        tracker?.start()          // begin listening to the phone's sensors
        startSmoothLoopIfNeeded()
    }

    // LIFECYCLE: onPause runs when the screen is leaving the foreground. ALWAYS stop sensors and
    // loops here, otherwise they drain the battery in the background.
    override fun onPause() {
        stopSmoothLoop()
        tracker?.stop()
        super.onPause()
    }

    /**
     * Reads the saved switches in [AppSettings] and updates the screen to match.
     * Called at startup and after returning from Settings.
     */
    private fun applySettings() {
        updateStatusChip(
            calibrated = tracker?.isCalibrated == true, // `== true` turns "Boolean?" into plain Boolean
            available = tracker?.isAvailable == true,
        )

        // Show/hide the gravity details block. (`isVisible` is a handy property from androidx.core.)
        binding.detailsSection.isVisible = settings.showDetails

        // VISIBLE = shown; GONE = hidden and takes no space (INVISIBLE would hide but keep space).
        val hintVis = if (settings.showHints) View.VISIBLE else View.GONE
        binding.pitchRow.hint.visibility = hintVis
        binding.rollRow.hint.visibility = hintVis
        binding.yawRow.hint.visibility = hintVis

        val sparkVis = if (settings.showSparklines) View.VISIBLE else View.GONE
        binding.pitchRow.sparkline.visibility = sparkVis
        binding.rollRow.sparkline.visibility = sparkVis
        binding.yawRow.sparkline.visibility = sparkVis
        if (!settings.showSparklines) {
            // wipe old graph history so it starts fresh next time
            binding.pitchRow.sparkline.clear()
            binding.rollRow.sparkline.clear()
            binding.yawRow.sparkline.clear()
        }

        // Keep the screen from dimming/sleeping while this is open (if the user chose that).
        if (settings.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        angleDisplay.reset()
        // `x?.let { ... }` = "if x is not null, run this block with x as `it`".
        latestAngles?.let { renderAngles(it) }
        startSmoothLoopIfNeeded()
    }

    /** Starts the per-frame redraw loop, but only when "smooth numbers" is enabled. */
    private fun startSmoothLoopIfNeeded() {
        if (!settings.smoothNumbers) {
            stopSmoothLoop()
            return
        }
        if (animating) return // already running; don't start a second copy
        animating = true
        binding.root.post(smoothTick) // schedule the first tick
    }

    private fun stopSmoothLoop() {
        animating = false
        binding.root.removeCallbacks(smoothTick) // cancel any pending tick
    }

    // A "Runnable" = a chunk of code that can be scheduled to run later.
    // `object : Runnable { ... }` creates one inline. Each run() redraws, then re-schedules itself
    // for the next screen frame (~60 times/sec) while smoothing is on.
    private val smoothTick = object : Runnable {
        override fun run() {
            latestAngles?.let { renderAngles(it) }
            if (animating && settings.smoothNumbers) {
                binding.root.postOnAnimation(this)
            }
        }
    }

    /** Sets the static label + hint text of one angle row. */
    private fun setupRow(row: ViewAngleRowBinding, labelRes: Int, hintRes: Int) {
        row.label.setText(labelRes)
        row.hint.setText(hintRes)
    }

    /** Plays a small grow/shrink animation (res/anim/chip_pulse.xml) on the status label. */
    private fun pulseStatusChip() {
        val pulse = AnimationUtils.loadAnimation(this, R.anim.chip_pulse)
        binding.sensorStatus.startAnimation(pulse)
    }

    /**
     * Updates the status label text and color.
     * `when { ... }` is Kotlin's if / else-if chain; the first true condition wins.
     * SAFE EDIT POINTS: label text is in strings.xml; colors are in res/values/colors.xml.
     */
    private fun updateStatusChip(calibrated: Boolean, available: Boolean) {
        when {
            !available -> { // no usable sensor on this phone
                binding.sensorStatus.text = getString(R.string.sensor_status_missing)
                binding.sensorStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
            }
            calibrated -> {
                binding.sensorStatus.text = getString(R.string.status_calibrated)
                binding.sensorStatus.setTextColor(ContextCompat.getColor(this, R.color.accent))
            }
            else -> {
                binding.sensorStatus.text = getString(R.string.sensor_status_ok)
                binding.sensorStatus.setTextColor(ContextCompat.getColor(this, R.color.accent))
            }
        }
    }

    /** Takes raw angles, applies smoothing/dead-zone, and writes everything to the screen. */
    private fun renderAngles(angles: PhoneAngles) {
        // Destructuring: process() returns three values, unpacked into pitch, roll, yaw at once.
        val (pitch, roll, yaw) = angleDisplay.process(
            angles.pitchDeg,
            angles.rollDeg,
            angles.yawDeg,
            smooth = settings.smoothNumbers,   // named arguments: "smooth = ..." is clearer than position
            deadZone = settings.deadZone,      // ignore tiny jitters near zero
        )

        // degrees_format in strings.xml controls number formatting (e.g. "%.1f°"). Edit it there.
        binding.pitchRow.value.text = getString(R.string.degrees_format, pitch)
        binding.rollRow.value.text = getString(R.string.degrees_format, roll)
        binding.yawRow.value.text = getString(R.string.degrees_format, yaw)

        if (settings.showSparklines) {
            // add newest value to the mini line graphs
            binding.pitchRow.sparkline.push(pitch)
            binding.rollRow.sparkline.push(roll)
            binding.yawRow.sparkline.push(yaw)
        }

        binding.orientationView.setAngles(pitch, roll, yaw) // redraw the 3D phone picture

        if (settings.showDetails) {
            binding.gravityReadout.text = getString(
                R.string.gravity_format,
                angles.gravityX,
                angles.gravityY,
                angles.gravityZ,
            )
        }

        // If calibration happened elsewhere, make the status label catch up.
        if (angles.isCalibrated &&
            binding.sensorStatus.text != getString(R.string.status_calibrated)
        ) {
            updateStatusChip(calibrated = true, available = true)
        }
    }
}
