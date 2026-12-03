// "package" = the folder-like namespace this file belongs to. Do not change it.
package edu.iot.phoneangle

// "import" pulls in classes from Android / other files so we can use them by short name.
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import edu.iot.phoneangle.ui.ExperimentsFragment

/**
 * Standalone host for sensor ablations (Dev Tools). Bottom nav uses [ExperimentsFragment] directly.
 *
 * BEGINNER NOTES
 * - An "Activity" is one full screen of an Android app.
 * - A "Fragment" is a reusable piece of screen. The real experiments UI lives in
 *   ExperimentsFragment (ui/ExperimentsFragment.kt). This Activity is only an empty
 *   container that shows that fragment full-screen, so it can be opened from Dev Tools.
 * - To change what the experiments screen shows/does, edit ExperimentsFragment, NOT this file.
 * - The class must also be registered in AndroidManifest.xml (already done) to be launchable.
 *
 * Kotlin: `class X : Y()` means "X extends Y" (inherits everything Y can do).
 */
class ExperimentsActivity : AppCompatActivity() {

    // onCreate = LIFECYCLE: Android calls this ONCE when the screen is first created.
    // Put one-time setup here. `override` means we replace the parent class's version.
    // `Bundle?` = saved state from before (e.g. after screen rotation); `?` means it may be null.
    override fun onCreate(savedInstanceState: Bundle?) {
        // Always call the parent first, otherwise Android throws an error.
        super.onCreate(savedInstanceState)

        // After a rotation Android re-creates the Activity AND restores fragments itself.
        // savedInstanceState == null means "fresh start", so only then do we add the fragment
        // (otherwise we'd stack a duplicate).
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                // android.R.id.content = the root area of the whole screen.
                // SAFE EDIT POINT: swap ExperimentsFragment() for another Fragment to show a different UI.
                .replace(android.R.id.content, ExperimentsFragment())
                .commit() // apply the change
        }
    }
}
