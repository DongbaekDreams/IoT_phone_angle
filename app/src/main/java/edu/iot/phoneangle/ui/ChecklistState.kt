package edu.iot.phoneangle.ui

import android.content.Context
import edu.iot.phoneangle.IdentityRegistry
import edu.iot.phoneangle.ProjectSettings
import edu.iot.phoneangle.R
import edu.iot.phoneangle.TransportMode
import edu.iot.phoneangle.ml.ModelSlot
import edu.iot.phoneangle.ml.ModelStore
import edu.iot.phoneangle.ml.PoseWorkflow
import edu.iot.phoneangle.store.ExperimentStore

// ---------------------------------------------------------------------------------------
// FILE PURPOSE
//   Pure logic (no screen drawing). Decides what rows the Home tab's checklist shows,
//   whether each is DONE / TODO / BLOCKED, and which one is "next". HomeFragment just
//   displays what this file computes.
//
// SAFE EDIT POINTS
//   - Row wording: edit the strings in res/values/strings.xml (names like home_step_claim).
//     Do NOT edit the app.getString(...) calls unless you add/rename a string resource.
//   - Reorder rows: move a whole ChecklistStep(...) block inside listOf(...).
//   - Change when a step unlocks: edit its `status = when { ... }` conditions.
//     Conditions are checked top to bottom; the first true one wins.
// ---------------------------------------------------------------------------------------

/**
 * The state of one checklist row.
 * `enum class` = a fixed set of named choices.
 *   TODO    = available, user should do it
 *   DONE    = finished
 *   BLOCKED = can't start yet (an earlier prerequisite is missing)
 *   PREVIEW = shown as informational only
 */
enum class StepStatus { TODO, DONE, BLOCKED, PREVIEW }

/**
 * One row of the checklist.
 * `data class` = a simple record type: Kotlin auto-generates equals/toString/copy for it.
 * `val` properties are read-only after creation.
 */
data class ChecklistStep(
    val id: String,        // short internal name, e.g. "claim" (HomeFragment checks it)
    val title: String,     // bold line shown to the user
    val detail: String,    // smaller explanatory line
    val status: StepStatus,
    /** Bottom-nav destination, or 0 for identity dialog. */
    val navId: Int,
)

/** Reads local prefs/stores and builds the Home checklist. */
// Constructor parameter `context` has no val/var, so it's only usable during construction
// (in the property initializers below), not inside the functions.
class ChecklistState(context: Context) {

    // applicationContext lives as long as the app, so it's safe to keep in a field.
    private val app = context.applicationContext
    // Helpers that read saved data (settings, identity, trained models, trial counts...).
    private val settings = ProjectSettings(app)
    private val registry = IdentityRegistry(app)
    private val workflow = PoseWorkflow(app)
    private val models = ModelStore(app)

    /** Builds the full ordered list of checklist rows from the current saved state. */
    fun steps(): List<ChecklistStep> {
        // Gather the facts once, then use them in the rules below.
        val claimed = registry.isLocked                                   // identity claimed?
        val status = workflow.status()                                    // data-collection progress
        val hasBaseline = models.has(ModelSlot.LOCAL_BASELINE)            // trained on-phone model exists?
        val hasGlobal = models.has(ModelSlot.GLOBAL)                      // federated global model downloaded?
        val hasAblation = ExperimentStore(app).loadAll().isNotEmpty()     // any experiment results saved?
        // Does sync look configured? Depends on transport: GitHub needs a token, LAN needs a URL.
        // `when` on an enum must cover all cases, so adding a new TransportMode forces an update here.
        val syncLooksSet = when (settings.transportMode) {
            TransportMode.GIT -> settings.githubToken.isNotBlank()
            TransportMode.LAN -> settings.serverBaseUrl.isNotBlank()
        }

        // listOf(...) makes the read-only list that is returned. The rows appear in this order.
        // `name = value` is a "named argument", clearer than relying on position.
        return listOf(
            // ROW 1: claim an identity. Always available.
            ChecklistStep(
                id = "claim",
                title = app.getString(R.string.home_step_claim),
                // Using `if` as an expression to choose text.
                detail = if (claimed) {
                    app.getString(R.string.home_step_claim_done, settings.displayLabel())
                } else {
                    app.getString(R.string.home_step_claim_todo)
                },
                status = if (claimed) StepStatus.DONE else StepStatus.TODO,
                navId = 0, // 0 = no tab; HomeFragment opens the identity dialog instead
            ),
            // ROW 2: configure sync (needs identity first).
            ChecklistStep(
                id = "sync",
                title = app.getString(R.string.home_step_sync),
                detail = if (syncLooksSet) {
                    app.getString(R.string.home_step_sync_done, settings.transportMode.label)
                } else {
                    app.getString(R.string.home_step_sync_todo)
                },
                // `when { cond -> result }` with no subject = chain of if / else-if checks.
                status = when {
                    !claimed -> StepStatus.BLOCKED
                    syncLooksSet -> StepStatus.DONE
                    else -> StepStatus.TODO
                },
                navId = R.id.nav_sync,
            ),
            // ROW 3: collect pose data (needs identity).
            ChecklistStep(
                id = "collect_pose",
                title = app.getString(R.string.home_step_collect),
                detail = if (status.guidanceComplete && status.ready) {
                    app.getString(R.string.home_step_collect_done, status.totalTrials)
                } else {
                    app.getString(R.string.home_step_collect_todo, status.totalTrials)
                },
                status = when {
                    !claimed -> StepStatus.BLOCKED
                    status.guidanceComplete && status.ready -> StepStatus.DONE
                    else -> StepStatus.TODO
                },
                navId = R.id.nav_collect,
            ),
            // ROW 4: train the local model (needs enough collected data).
            ChecklistStep(
                id = "train",
                title = app.getString(R.string.home_step_train),
                detail = if (hasBaseline) {
                    app.getString(R.string.home_step_train_done)
                } else {
                    app.getString(R.string.home_step_train_todo)
                },
                status = when {
                    !status.ready -> StepStatus.BLOCKED
                    hasBaseline -> StepStatus.DONE
                    else -> StepStatus.TODO
                },
                navId = R.id.nav_model,
            ),
            // ROW 5: federated round (needs a trained baseline AND sync configured).
            ChecklistStep(
                id = "round",
                title = app.getString(R.string.home_step_round),
                detail = if (hasGlobal) {
                    app.getString(R.string.home_step_round_done)
                } else {
                    app.getString(R.string.home_step_round_todo)
                },
                status = when {
                    !hasBaseline || !syncLooksSet -> StepStatus.BLOCKED
                    hasGlobal -> StepStatus.DONE
                    else -> StepStatus.TODO
                },
                navId = R.id.nav_sync,
            ),
            // ROW 6: ablation experiments (needs a trained baseline).
            ChecklistStep(
                id = "ablations",
                title = app.getString(R.string.home_step_ablations),
                detail = if (hasAblation) {
                    app.getString(R.string.home_step_ablations_done)
                } else {
                    app.getString(R.string.home_step_ablations_todo)
                },
                status = when {
                    !hasBaseline -> StepStatus.BLOCKED
                    hasAblation -> StepStatus.DONE
                    else -> StepStatus.TODO
                },
                navId = R.id.nav_ablations,
            ),
        )
    }

    /**
     * The first step still marked TODO, or null (`ChecklistStep?`) when nothing is left.
     * `firstOrNull { ... }` returns the first list item matching the condition in braces,
     * where `it` means "the current item".
     */
    fun nextAction(): ChecklistStep? =
        steps().firstOrNull { it.status == StepStatus.TODO }
}
