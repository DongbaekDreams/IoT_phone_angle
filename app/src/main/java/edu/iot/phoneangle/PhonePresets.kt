// ---------------------------------------------------------------------------------------------
// PhonePresets.kt  --  the built-in "phone identities": the two countries and which
// orientation poses each one trains on. (Despite the file name, this is where PRESETS live.)
//
// BEGINNER OVERVIEW
//   * Nationality  = fixed list of countries (Canada, Peru), each with an id, flag and name.
//   * PhoneIdentity = helper functions that turn (nationality + role) into:
//         - a client id text like "canada-class"        (clientId)
//         - a display label like "🇨🇦 Class"            (displayLabel)
//         - the set of poses that phone trains on        (trainingPoses)
//
// SAFE EDIT POINTS (presets)
//   * Add a country: add a line in the Nationality list, e.g.  BRAZIL("brazil", "🇧🇷", "Brazil").
//     Then also add matching entries in fromLegacyClientId's map if you want old-style ids,
//     and note IdentityBinding.kt builds the claimable slots from this list automatically.
//   * Change which poses each country trains on: edit the two setOf(...) lines in trainingPoses.
//     Valid poses are the PhonePose values (SCREEN_UP, SCREEN_DOWN, PORTRAIT_UP,
//     PORTRAIT_DOWN, LANDSCAPE_LEFT, LANDSCAPE_RIGHT).
//
// LEAVE ALONE
//   * The `id` text of an existing country ("canada", "peru"): it is saved on phones and in
//     shared files, so changing it breaks matching with existing data.
// ---------------------------------------------------------------------------------------------
package edu.iot.phoneangle

import edu.iot.phoneangle.data.ClientRole
import edu.iot.phoneangle.data.PhonePose

/**
 * Nationality labels for distinguishing who owns which phone, without putting real names
 * in the UI or federation files. Not a physical location — use Collect's room tag for that.
 *
 * Kotlin note: this enum's entries each carry THREE pieces of data, declared in the
 * parentheses after the class name: `id` (machine text), `flag` (emoji) and `displayName` (shown in UI).
 */
enum class Nationality(
    val id: String,
    val flag: String,
    val displayName: String,
) {
    // PRESETS. Format: NAME("id", "flag emoji", "Name shown to users"). Entries are separated by
    // commas and the LAST one ends with a semicolon (required because code follows below).
    CANADA("canada", "🇨🇦", "Canada"),
    PERU("peru", "🇵🇪", "Peru");

    // Static-style helpers belonging to the enum itself: `Nationality.fromId("peru")`.
    companion object {
        /**
         * Find a country by its id text. Returns null if there is no match (the `?` after the
         * return type means "may be null"). `entries` is the list of all enum choices; `find`
         * returns the first one where the test `it.id == ...` is true (`it` = the current item).
         * The input is cleaned first so "Peru " or "PERU" still match.
         */
        fun fromId(id: String): Nationality? =
            entries.find { it.id == ProjectSettings.sanitizeId(id) }
    }
}

/**
 * Maps a nationality + Class/Personal role to the stable federation client id.
 *
 * Kotlin note: `object` (instead of `class`) means exactly ONE shared instance exists,
 * so you call `PhoneIdentity.clientId(...)` directly with no `PhoneIdentity(...)` constructor.
 */
object PhoneIdentity {
    /**
     * Poses this phone trains on (non-IID design): split by nationality, not Class/Personal.
     * Peru → flat up/down + upright; Canada → upside-down + both side poses. A Canada+Peru
     * pair covers all six. Class vs Personal is only whose device slot it is. Everything else
     * recorded is evaluation-only.
     */
    // Silences a compiler warning: `role` is accepted but intentionally unused (kept for a stable signature).
    @Suppress("UNUSED_PARAMETER")
    fun trainingPoses(nationality: Nationality, role: ClientRole): Set<PhonePose> =
        // `if (...) A else B` is an expression: it produces a value, which the function returns.
        if (nationality == Nationality.PERU) {
            // PRESET: poses Peru phones train on. SAFE TO EDIT.
            setOf(PhonePose.SCREEN_UP, PhonePose.SCREEN_DOWN, PhonePose.PORTRAIT_UP)
        } else {
            // PRESET: poses every non-Peru (i.e. Canada) phone trains on. SAFE TO EDIT.
            setOf(PhonePose.PORTRAIT_DOWN, PhonePose.LANDSCAPE_LEFT, PhonePose.LANDSCAPE_RIGHT)
        }

    /**
     * Builds the client id text, e.g. "canada-class" or "peru-personal".
     * String templates: `"${expression}"` inserts a computed value into text.
     * CLIENT_A is the "Class" device slot; anything else (CLIENT_B) is "personal".
     * DO NOT CHANGE the words "class"/"personal": they appear in file names already shared.
     */
    fun clientId(nationality: Nationality, role: ClientRole): String =
        "${nationality.id}-${if (role == ClientRole.CLIENT_A) "class" else "personal"}"

    /** Human-friendly label like "🇨🇦 Class" (flag + the role's own label text). */
    fun displayLabel(nationality: Nationality, role: ClientRole): String =
        "${nationality.flag} ${role.label}"

    /**
     * Older client ids from earlier naming schemes.
     * Turns an id text back into (nationality, role), or null if it isn't a known id.
     * `Pair<A, B>` is a two-item bundle; `x to y` creates one.
     */
    fun fromLegacyClientId(id: String): Pair<Nationality, ClientRole>? {
        val clean = ProjectSettings.sanitizeId(id)
        // A lookup table (Map): left text -> right Pair. Add a line here for any extra id spelling.
        // The first four are the current ids; the "-a"/"-b" ones are older spellings.
        val map = mapOf(
            "canada-class" to (Nationality.CANADA to ClientRole.CLIENT_A),
            "canada-personal" to (Nationality.CANADA to ClientRole.CLIENT_B),
            "peru-class" to (Nationality.PERU to ClientRole.CLIENT_A),
            "peru-personal" to (Nationality.PERU to ClientRole.CLIENT_B),
            "canada-a" to (Nationality.CANADA to ClientRole.CLIENT_A),
            "canada-b" to (Nationality.CANADA to ClientRole.CLIENT_B),
            "peru-a" to (Nationality.PERU to ClientRole.CLIENT_A),
            "peru-b" to (Nationality.PERU to ClientRole.CLIENT_B),
        )
        // `map[key]` returns the matching value, or null when the key is absent.
        return map[clean]
    }
}
