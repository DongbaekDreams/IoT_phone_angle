package edu.iot.phoneangle.ui

// Kotlin note: `import` lines just bring in classes from libraries/other files so we can use
// their short names. Unused imports are harmless; missing ones cause "Unresolved reference".
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import edu.iot.phoneangle.IdentityRegistry
import edu.iot.phoneangle.ProjectSettings
import edu.iot.phoneangle.R
// "Binding" classes are auto-generated from XML layouts (res/layout/fragment_home.xml etc.).
// Each view with an android:id in the XML becomes a property, e.g. binding.nextStepButton.
import edu.iot.phoneangle.databinding.FragmentHomeBinding
import edu.iot.phoneangle.databinding.ItemChecklistRowBinding

// ---------------------------------------------------------------------------------------
// FILE PURPOSE
//   The "Home" tab: greets the user and shows the project CHECKLIST (claim identity,
//   collect data, train, federate, ...) plus one big "next step" button.
//
// SYNTAX: `class HomeFragment : Fragment(), Refreshable`
//   The colon means "extends / implements". We extend Android's Fragment (a screen piece)
//   and promise to implement Refreshable (see Shell.kt), so we must define `refresh()`.
//
// FRAGMENT LIFECYCLE (order Android calls things, simplified):
//   onCreateView   -> build/inflate the layout (XML -> real Views)
//   onViewCreated  -> views exist; wire up buttons and create helper objects
//   onResume       -> screen is visible and interactive (runs every time you come back)
//   onDestroyView  -> views are being thrown away; drop references to avoid memory leaks
//
// SAFE EDIT POINTS
//   - Text wording: edit res/values/strings.xml (home_greeting_named, home_next_cta ...).
//   - Layout/colors/sizes: edit res/layout/fragment_home.xml and item_checklist_row.xml.
//   - Checkmark symbol: the "✓" string inside refresh().
//   - Dimmed look of blocked rows: the 0.45f numbers (0 = invisible, 1 = fully opaque).
//   - Which steps exist and their order: ChecklistState.kt, not this file.
// ---------------------------------------------------------------------------------------
class HomeFragment : Fragment(), Refreshable {

    // VIEW BINDING PATTERN (used in every Fragment in this app):
    //   `_binding` is nullable (the `?`) because views only exist between onCreateView and
    //   onDestroyView. `binding` is a convenience getter that asserts non-null with `!!`
    //   ("trust me, it's not null"). Using `binding` outside that window would crash.
    //   `var` = can be reassigned; `val` = fixed after set.
    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    // `lateinit` = "I promise to assign this before using it" (done in onViewCreated).
    // It avoids needing a nullable type for things that need a Context to be created.
    private lateinit var checklist: ChecklistState
    private lateinit var settings: ProjectSettings

    // Step 1 of lifecycle: turn the XML layout into live View objects.
    // `inflater`, `container`: supplied by Android. `ViewGroup?` -> the `?` means may be null.
    // `: View` after the parentheses is the return type.
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        // `false` = do not attach to the parent yet; Android attaches it for us.
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root // `root` = outermost view of the layout
    }

    // Step 2: views exist now. Safe place to create helpers and attach click handlers.
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // requireContext() = the Android Context (access to storage, resources...);
        // throws if the fragment is not attached, which should not happen here.
        checklist = ChecklistState(requireContext())
        settings = ProjectSettings(requireContext())
        // `{ runNext() }` is a lambda (a tiny anonymous function) run when the button is tapped.
        binding.nextStepButton.setOnClickListener { runNext() }
        binding.extraCreditButton.setOnClickListener {
            // An Intent asks Android to open another screen (Activity). `::class.java` is
            // how Kotlin names the Java class object that Intent needs.
            startActivity(android.content.Intent(requireContext(), edu.iot.phoneangle.ExtraCreditActivity::class.java))
        }
    }

    // Step 3: runs each time the tab becomes visible, so the checklist is always up to date
    // after the user did work on another tab.
    override fun onResume() {
        super.onResume() // always call the parent version first
        refresh()
    }

    // Final step: release the binding. Fragments outlive their views, so holding the old
    // binding would leak memory.
    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    /** Re-reads saved state and redraws greeting, next-step button, and checklist rows. */
    override fun refresh() {
        // Guard: refresh can be called by the shell when our views are gone. `return` exits early.
        if (_binding == null) return
        // Has the user claimed an identity (a locked name/ID for this phone)?
        val claimed = IdentityRegistry(requireContext()).isLocked
        // `if ... else ...` is an EXPRESSION in Kotlin: it produces a value we assign to .text.
        binding.homeGreeting.text = if (claimed) {
            // getString(id, arg) fills the %s placeholder in strings.xml.
            getString(R.string.home_greeting_named, settings.displayLabel())
        } else {
            getString(R.string.home_greeting_new)
        }

        val steps = checklist.steps()        // list of every step with its status
        val next = checklist.nextAction()    // the first actionable step, or null if all done
        // Hide the big button when there is nothing left to do.
        binding.nextStepButton.isVisible = next != null
        if (next != null) {
            // Inside this `if`, Kotlin "smart-casts" `next` to non-null, so `.title` is safe.
            binding.nextStepButton.text = getString(R.string.home_next_cta, next.title)
        }

        // Rebuild the checklist from scratch each time: clear old rows, then add one per step.
        binding.checklistContainer.removeAllViews()
        for (step in steps) {
            // Inflate one row layout (item_checklist_row.xml) for this step.
            val row = ItemChecklistRowBinding.inflate(layoutInflater, binding.checklistContainer, false)
            // Show a check mark only when the step is complete.
            row.stepStatus.text = if (step.status == StepStatus.DONE) "✓" else ""
            // `when` is Kotlin's switch statement. Here it picks the circle background image.
            row.stepStatus.setBackgroundResource(
                when (step.status) {
                    StepStatus.DONE -> R.drawable.bg_step_done
                    // Two cases can share one result by separating them with a comma.
                    StepStatus.TODO, StepStatus.PREVIEW -> R.drawable.bg_step_todo
                    StepStatus.BLOCKED -> R.drawable.bg_step_blocked
                },
            )
            row.stepTitle.text = step.title
            row.stepDetail.text = step.detail
            // Blocked steps are drawn faded (alpha 0.45) to look disabled. `f` marks a Float.
            row.stepTitle.alpha = if (step.status == StepStatus.BLOCKED) 0.45f else 1f
            row.stepDetail.alpha = if (step.status == StepStatus.BLOCKED) 0.45f else 1f
            // Tapping a row behaves like pressing the big button for that step.
            row.root.setOnClickListener { openStep(step) }
            binding.checklistContainer.addView(row.root)
        }
    }

    /** Runs the next pending step (same as tapping the big button). */
    private fun runNext() {
        // `?: return` (Elvis operator): if nextAction() is null, leave the function now.
        val next = checklist.nextAction() ?: return
        openStep(next)
    }

    /** Sends the user to wherever a given checklist step is done. */
    private fun openStep(step: ChecklistStep) {
        // `as?` = safe cast; if our activity isn't a ShellHost we silently do nothing.
        val host = activity as? ShellHost ?: return
        when (step.id) {
            // The "claim" step opens the identity popup instead of switching tabs.
            "claim" -> host.openIdentityDialog()
            // Every other step carries the id of the tab to jump to (0 means "none").
            else -> if (step.navId != 0) host.openTab(step.navId)
        }
    }
}
