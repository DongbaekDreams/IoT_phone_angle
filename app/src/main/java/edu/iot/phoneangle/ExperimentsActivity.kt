package edu.iot.phoneangle

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import edu.iot.phoneangle.ui.ExperimentsFragment

/** Standalone host for sensor ablations (Dev Tools). Bottom nav uses [ExperimentsFragment] directly. */
class ExperimentsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(android.R.id.content, ExperimentsFragment())
                .commit()
        }
    }
}
