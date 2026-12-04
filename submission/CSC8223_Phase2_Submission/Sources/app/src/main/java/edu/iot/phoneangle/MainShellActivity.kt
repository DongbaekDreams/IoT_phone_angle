package edu.iot.phoneangle

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import edu.iot.phoneangle.databinding.ActivityShellBinding
import edu.iot.phoneangle.databinding.DialogIdentitySlotsBinding
import edu.iot.phoneangle.federation.FederationTransport
import edu.iot.phoneangle.ml.ModelSlot
import edu.iot.phoneangle.ml.ModelStore
import edu.iot.phoneangle.ui.CollectFragment
import edu.iot.phoneangle.ui.ExperimentsFragment
import edu.iot.phoneangle.ui.FederateFragment
import edu.iot.phoneangle.ui.HomeFragment
import edu.iot.phoneangle.ui.ModelFragment
import edu.iot.phoneangle.ui.Refreshable
import edu.iot.phoneangle.ui.ShellHost
import java.util.concurrent.Executors

/**
 * App shell: Home checklist + Collect / Model / Sync / Ablations.
 * Rare tools live under the overflow menu.
 *
 * BEGINNER OVERVIEW
 * This is the MAIN screen of the app. It does not show content itself; it is a frame with:
 *   - a top toolbar (with a 3-dot overflow menu: res/menu/menu_shell.xml),
 *   - three small "chips" (tappable labels: who am I / mode / training round),
 *   - a bottom navigation bar (Home, Collect, Model, Sync, Ablations),
 *   - a container where the selected tab's Fragment is swapped in (R.id.fragmentContainer).
 * The actual tab content is in the files under ui/ (HomeFragment, CollectFragment, ...).
 * Layout: res/layout/activity_shell.xml. Bottom tabs: res/menu/ (bottom nav menu xml).
 *
 * Kotlin: `: AppCompatActivity(), ShellHost` = extends the Activity class AND promises to
 * implement the ShellHost interface (the functions marked `override` below). Fragments call those
 * functions to ask the shell to do things (open tab, refresh chips, hide the nav bar...).
 */
class MainShellActivity : AppCompatActivity(), ShellHost {

    // `lateinit` = assigned later in onCreate rather than at declaration time.
    private lateinit var binding: ActivityShellBinding // typed access to views in activity_shell.xml
    private lateinit var settings: ProjectSettings      // saved project settings (mode, role, ids...)
    private lateinit var registry: IdentityRegistry     // which of the 4 phone "identity slots" we own
    // One background thread for network work (never do network on the UI thread).
    private val executor = Executors.newSingleThreadExecutor()

    // LIFECYCLE: onCreate runs once when the screen is first created.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityShellBinding.inflate(layoutInflater)
        setContentView(binding.root)
        settings = ProjectSettings(this)
        registry = IdentityRegistry(this)

        // Locked phones always re-apply their bound identity (in case prefs drifted).
        // `?.let { }` = "if there is a binding (not null), run this block; `it` is the binding".
        registry.myBinding()?.let { settings.applyIdentity(it.slot.nationality, it.slot.role) }

        // Overflow (3-dot) menu: load items from XML, then react to taps.
        // `when (x) { a -> ...; b -> ... ; else -> ... }` is Kotlin's switch statement.
        // Returning `true` means "I handled this tap"; `false` means "not mine".
        // SAFE EDIT POINT: change navigation targets here (e.g. ExtraCreditActivity::class.java).
        // To add a menu item: add it to menu_shell.xml, then add a line here.
        binding.toolbar.inflateMenu(R.menu.menu_shell)
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_switch_client -> { openIdentityDialog(); true }
                R.id.action_extra_credit -> { startActivity(Intent(this, ExtraCreditActivity::class.java)); true }
                R.id.action_dev_tools -> { openDevTools(); true }
                else -> false
            }
        }

        // Bottom tab bar: whenever a tab is picked, swap in that tab's Fragment.
        binding.bottomNav.setOnItemSelectedListener { item ->
            showTab(item.itemId)
            true // true = highlight the tapped tab
        }

        // Chip taps: client chip opens the identity picker; mode/round chips jump to the Sync tab.
        // SAFE EDIT POINT: change R.id.nav_sync to send a chip to a different tab.
        binding.chipClient.setOnClickListener { openIdentityDialog() }
        binding.chipMode.setOnClickListener { openTab(R.id.nav_sync) }
        binding.chipRound.setOnClickListener { openTab(R.id.nav_sync) }

        // savedInstanceState == null => first launch (not a rotation). Start on Home.
        // SAFE EDIT POINT: change R.id.nav_home to start on another tab.
        if (savedInstanceState == null) {
            binding.bottomNav.selectedItemId = R.id.nav_home
        }
        refreshChips()
    }

    // LIFECYCLE: onResume = screen is visible and interactive again (e.g. back from Dev Tools).
    // We refresh chips because settings/model may have changed while we were away.
    override fun onResume() {
        super.onResume()
        refreshChips()
    }

    // LIFECYCLE: onDestroy = screen permanently closing; stop the background thread.
    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    /** Re-writes the three chip labels from current settings. (Part of the ShellHost promise.) */
    override fun refreshChips() {
        val global = ModelStore(this).load(ModelSlot.GLOBAL) // latest shared model, or null if none yet
        val label = settings.displayLabel()
        // `if ... else ...` can be used as an expression that produces a value.
        // SAFE EDIT POINT: chip wording lives in strings.xml (chip_*), not here.
        binding.chipClient.text = if (registry.isLocked) {
            getString(R.string.chip_identity_locked, label)
        } else {
            getString(R.string.chip_unclaimed)
        }
        binding.chipMode.text = getString(R.string.chip_mode, settings.transportMode.label)
        binding.chipRound.text = if (global == null) {
            getString(R.string.chip_round_none)
        } else {
            getString(R.string.chip_round, global.round)
        }
    }

    /** Programmatically select a bottom tab (same as the user tapping it). */
    override fun openTab(menuItemId: Int) {
        binding.bottomNav.selectedItemId = menuItemId
    }

    /** Opens the Dev Tools screen. An Intent is Android's "open this screen" request. */
    override fun openDevTools() {
        startActivity(Intent(this, DevToolsActivity::class.java))
    }

    /** Fragments call this to hide/show the bottom bar (e.g. for full-screen tasks). */
    override fun setBottomNavVisible(visible: Boolean) {
        binding.bottomNav.isVisible = visible
    }

    /**
     * Swaps the content area to the chosen tab's Fragment.
     * SAFE EDIT POINT: this mapping decides which screen each tab shows. Tab ids come from the
     * bottom nav menu XML. `else` is the fallback (Home).
     */
    private fun showTab(itemId: Int) {
        val fragment: Fragment = when (itemId) {
            R.id.nav_home -> HomeFragment()
            R.id.nav_model -> ModelFragment()
            R.id.nav_sync -> FederateFragment()
            R.id.nav_ablations -> ExperimentsFragment()
            R.id.nav_collect -> CollectFragment()
            else -> HomeFragment()
        }
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
    }

    /**
     * Four slots (🇨🇦/🇵🇪 × Class/Personal). Claim one to bind this phone forever.
     * Filled slots stay filled; empty ones remain available for the other phones.
     *
     * Flow: show dialog immediately (with a spinner) -> ask the server on a background thread
     * which slots are taken -> draw one button per slot on the main thread.
     */
    override fun openIdentityDialog() {
        val form = DialogIdentitySlotsBinding.inflate(LayoutInflater.from(this))
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.dialog_slots_title)
            .setView(form.root)
            .setNegativeButton(android.R.string.cancel, null) // null = just close on Cancel
            .create()

        // A function declared INSIDE another function ("local function"). It redraws the slot
        // buttons. `Map<IdentitySlot, SlotStatus>` = lookup table from slot -> its status.
        fun render(statuses: Map<IdentitySlot, SlotStatus>, syncHint: String, allowClaim: Boolean) {
            form.slotsSyncHint.text = syncHint
            form.slotsList.removeAllViews() // clear old buttons
            form.slotsProgress.isVisible = false // hide spinner
            for (slot in IdentitySlot.ALL) {
                // `?:` (Elvis) = use the left value unless it's null, then use the right one.
                val status = statuses[slot] ?: SlotStatus.EMPTY
                val button = LayoutInflater.from(this)
                    .inflate(R.layout.item_identity_slot, form.slotsList, false) as MaterialButton
                // Button text depends on whether the slot is free, mine, or taken by another phone.
                button.text = when (status) {
                    SlotStatus.EMPTY -> getString(R.string.slot_empty, slot.displayName)
                    SlotStatus.MINE -> getString(R.string.slot_mine, slot.displayName)
                    SlotStatus.TAKEN -> getString(R.string.slot_taken, slot.displayName)
                }
                // MINE on an unlocked phone = this phone's own earlier claim (reinstall): claiming it again restores the lock.
                // Buttons are disabled if someone else has it, or this phone is already locked.
                button.isEnabled = allowClaim && !registry.isLocked && status != SlotStatus.TAKEN
                button.setOnClickListener {
                    confirmClaim(slot, dialog) // ask "are you sure?" before binding
                }
                form.slotsList.addView(button)
            }
            // "Publish" button only makes sense once this phone owns a slot.
            form.publishBindingButton.isVisible = registry.isLocked
            form.publishBindingButton.setOnClickListener { publishBinding(dialog) }
            if (registry.isLocked) {
                form.slotsMessage.setText(R.string.dialog_slots_locked_message)
            }
        }

        // Initial state: spinner showing, then pop up the dialog.
        form.slotsProgress.isVisible = true
        form.slotsMessage.setText(R.string.dialog_slots_message)
        dialog.show()

        // Background work: fetch the server's slot list.
        executor.execute {
            // runCatching captures a failure (e.g. offline) instead of crashing.
            val remote = runCatching {
                FederationTransport.create(settings).fetchBindings()
            }
            // getOrDefault(emptyList()) = if the request failed, pretend nobody has claimed anything.
            val statuses = registry.statuses(remote.getOrDefault(emptyList()))
            val hint = when {
                registry.isLocked -> getString(R.string.slots_hint_locked)
                remote.isSuccess -> getString(R.string.slots_hint_synced, remote.getOrNull()!!.size)
                else -> getString(R.string.slots_hint_offline)
            }
            // Back to the main thread to touch views.
            runOnUiThread {
                // If the user already closed the dialog, do nothing (`return@label` exits the lambda).
                if (!dialog.isShowing) return@runOnUiThread
                render(statuses, hint, allowClaim = !registry.isLocked)
            }
        }
    }

    /** "Are you sure?" dialog before permanently binding this phone to a slot. */
    private fun confirmClaim(slot: IdentitySlot, parent: AlertDialog) {
        AlertDialog.Builder(this)
            .setTitle(R.string.slot_claim_title)
            .setMessage(getString(R.string.slot_claim_message, slot.displayName))
            .setPositiveButton(R.string.slot_claim_confirm) { _, _ ->
                parent.dismiss() // close the slot picker
                doClaim(slot)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Claims the slot on a background thread (it may contact the server), then reports the result. */
    private fun doClaim(slot: IdentitySlot) {
        Toast.makeText(this, R.string.slot_claiming, Toast.LENGTH_SHORT).show()
        executor.execute {
            val result = runCatching {
                // `.getOrNull()` = the transport, or null if it couldn't be created (offline mode).
                val transport = runCatching { FederationTransport.create(settings) }.getOrNull()
                registry.claim(slot, transport)
            }
            runOnUiThread {
                // onSuccess/onFailure run depending on whether runCatching caught an error.
                // `(binding, note)` unpacks a pair of two returned values.
                result.onSuccess { (binding, note) ->
                    val msg = when (note) {
                        null -> getString(R.string.slot_claimed, binding.slot.displayName)
                        "offline" -> getString(R.string.slot_claimed_offline, binding.slot.displayName)
                        else -> getString(R.string.slot_claimed_offline, binding.slot.displayName)
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    refreshChips()
                    // `as?` = "treat as this type if it is, otherwise null". Asks the current tab to reload.
                    (supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? Refreshable)?.refresh()
                }.onFailure { e ->
                    // Show the error text; if there is none, show the error's class name.
                    Toast.makeText(this, e.message ?: e.javaClass.simpleName, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Uploads this phone's claimed identity to the server so other phones see the slot as taken. */
    private fun publishBinding(dialog: AlertDialog) {
        executor.execute {
            val result = runCatching {
                registry.publish(FederationTransport.create(settings))
            }
            runOnUiThread {
                result.onSuccess {
                    Toast.makeText(this, R.string.slot_published, Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                }.onFailure { e ->
                    Toast.makeText(this, e.message ?: e.javaClass.simpleName, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
