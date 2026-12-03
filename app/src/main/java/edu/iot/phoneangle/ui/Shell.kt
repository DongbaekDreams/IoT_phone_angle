// Kotlin note: "package" is like a folder name for code. Every file in the same package can
// see each other's public things without importing them.
package edu.iot.phoneangle.ui

// ---------------------------------------------------------------------------------------
// FILE PURPOSE
//   This file holds two tiny "contracts" (called `interface`s in Kotlin). An interface is a
//   list of function names with NO bodies. Any class that says "I implement this interface"
//   promises to provide those functions. This lets the tab screens and the main shell
//   screen talk to each other without knowing each other's concrete class.
//
//   There is no UI layout or logic here, so there is nothing to edit for visual changes.
//   Only touch this file if you add a NEW function that tabs and the shell must share
//   (then every implementer must also be updated, or the app will not compile).
// ---------------------------------------------------------------------------------------

/**
 * Implemented by tab fragments so the shell can ask them to re-read state.
 *
 * Beginner notes:
 *  - A "Fragment" is one screen/tab inside the main Activity (window).
 *  - The shell (MainShellActivity) calls `refresh()` on the visible tab when something
 *    changed elsewhere (e.g. identity claimed, model trained) so the tab redraws itself.
 */
interface Refreshable {
    // `fun name()` declares a function. No `{ }` body here because interfaces only declare it.
    // Implementers write the real body (look for `override fun refresh()` in each Fragment).
    fun refresh()
}

/**
 * Implemented by the shell so tabs can update chips and navigate.
 *
 * Beginner notes:
 *  - "Shell" = the outer Activity that owns the top status chips and bottom navigation bar.
 *  - Tabs obtain it with `activity as? ShellHost` (a "safe cast": result is null, not a
 *    crash, if the activity is not a ShellHost).
 */
interface ShellHost {
    /** Re-read and redraw the small status chips in the shell header. */
    fun refreshChips()

    /** Switch to another bottom-nav tab. `menuItemId` is an Android resource id (R.id.xxx). */
    fun openTab(menuItemId: Int)

    /** Open the developer tools screen. */
    fun openDevTools()

    /** Show the "claim your identity" popup dialog. */
    fun openIdentityDialog()

    /** Hide bottom nav while the soft keyboard is up (typed collect). */
    fun setBottomNavVisible(visible: Boolean)
}
