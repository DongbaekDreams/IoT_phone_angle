// ---------------------------------------------------------------------------------------------
// ProjectSettings.kt  --  saved "who am I and where do I sync" settings for THIS phone.
//
// BEGINNER OVERVIEW
//   This wraps Android SharedPreferences (a tiny private key -> value
//   file on the phone). It stores:
//     * nationality (Canada / Peru)           -> which of the two countries owns this phone
//     * clientRole  (Class / Personal)         -> which of two device slots this phone is
//     * clientId    (e.g. "canada-class")      -> derived from the two above; used in file names
//     * transportMode (Git or LAN)             -> HOW results are shared with the other phones
//     * serverBaseUrl / githubRepo / githubBranch / githubToken -> WHERE they are shared
//
// SAFE THINGS TO EDIT
//   * DEFAULT_SERVER_URL and DEFAULT_GITHUB_REPO (companion object at the bottom).
//   * The default branch "main" (search for "main" below).
//   * Adding a new TransportMode entry in the enum just below (also needs code elsewhere to use it).
//
// LEAVE ALONE
//   * PREFS and every KEY_* string: they are the names already saved on devices.
//   * LEGACY_IDS and the migration logic: they upgrade data saved by older app versions.
// ---------------------------------------------------------------------------------------------
package edu.iot.phoneangle

import android.content.Context
import edu.iot.phoneangle.data.ClientRole

/**
 * How this phone reaches the federation.
 *
 * Kotlin note: an `enum class` is a fixed list of allowed choices (like a drop-down).
 * Each choice here also carries a `label` text, shown to humans in the UI.
 * `GIT("Git")` means: choice named GIT whose label is "Git".
 */
enum class TransportMode(val label: String) {
    GIT("Git"),
    LAN("LAN"),
}

/**
 * App-private prefs: nationality + Class/Personal identity, transport, room tag.
 * The GitHub token lives here (never in the repo); backups are disabled in the manifest.
 */
class ProjectSettings(context: Context) {

    // Opens (or creates) the private preferences file named PREFS. Type is inferred by Kotlin.
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 🇨🇦 / 🇵🇪 nationality label for this device (who owns the phone). Saved on-device.
     *
     * Kotlin note: a property with `get()` / `set(value)` runs code on every read / write,
     * so `settings.nationality = Nationality.PERU` actually saves to disk.
     */
    var nationality: Nationality
        get() {
            // `getString(key, null)` returns the saved text, or null if nothing is saved.
            // `?.let { ... }` = "only if not null, run this and use its result" (null-safe call).
            // The result `stored` is therefore a Nationality or null (type written `Nationality?`).
            val stored = prefs.getString(KEY_NATIONALITY, null)?.let { Nationality.fromId(it) }
            // `return` exits early with the saved value if we found one.
            if (stored != null) return stored
            // Migrate from older client ids / default to Canada.
            // `?: ""` (the "Elvis" operator) = "if the left side is null, use the right side instead".
            val fromId = PhoneIdentity.fromLegacyClientId(prefs.getString(KEY_CLIENT_ID, "") ?: "")
            // `.first` takes the first half of a Pair (nationality, role). If nothing matched, default to CANADA.
            return fromId?.first ?: Nationality.CANADA
        }
        set(value) {
            // `.apply()` saves in the background. `value.id` is the short text id, e.g. "canada".
            prefs.edit().putString(KEY_NATIONALITY, value.id).apply()
            // Keep the derived clientId in step with the new nationality.
            syncClientId()
        }

    /** Class (= Client A) or Personal (= Client B). Saved on-device. */
    var clientRole: ClientRole
        // We store the enum's NAME as text (e.g. "CLIENT_A") and convert it back with valueOf.
        // `runCatching { ... }.getOrNull()` = "try it; if it throws an error, give null instead".
        // The final `?: ClientRole.CLIENT_A` is the fallback when nothing/garbage was saved.
        get() = prefs.getString(KEY_CLIENT_ROLE, ClientRole.CLIENT_A.name)
            ?.let { runCatching { ClientRole.valueOf(it) }.getOrNull() }
            ?: ClientRole.CLIENT_A
        set(value) {
            prefs.edit().putString(KEY_CLIENT_ROLE, value.name).apply()
            syncClientId()
        }

    /**
     * Stable id used in federation file names. Derived from nationality + role, e.g. `canada-class`.
     * Writable for Dev tools overrides; prefer setting [nationality] / [clientRole].
     */
    var clientId: String
        get() {
            // What the id SHOULD be, based on nationality + role.
            val derived = PhoneIdentity.clientId(nationality, clientRole)
            // What is actually saved. `takeIf { cond }` keeps the value only if cond is true, else null.
            // Here: ignore blank text and the old placeholder ids in LEGACY_IDS ("it" = the text).
            val stored = prefs.getString(KEY_CLIENT_ID, null)?.takeIf { it.isNotBlank() && it !in LEGACY_IDS }
            // Nothing saved, or the saved id is one of the known standard ids: always use the derived one
            // (and quietly re-save it if it was different).
            if (stored == null || PhoneIdentity.fromLegacyClientId(stored) != null) {
                if (stored != derived) prefs.edit().putString(KEY_CLIENT_ID, derived).apply()
                return derived
            }
            // Otherwise it's a custom dev-tools override: keep it.
            return stored
        }
        set(value) {
            // Clean the text (lowercase, safe characters only) before saving.
            val clean = sanitizeId(value)
            // `ifBlank { ... }` = if the cleaned text is empty, use the block's result instead.
            prefs.edit().putString(KEY_CLIENT_ID, clean.ifBlank {
                PhoneIdentity.clientId(nationality, clientRole)
            }).apply()
        }

    // `fun name(): Type = expression` is a one-line function. Returns text like "🇨🇦 Class".
    fun displayLabel(): String = PhoneIdentity.displayLabel(nationality, clientRole)

    /** Set both identity toggles and refresh the derived client id. Does not touch the room tag. */
    fun applyIdentity(nationality: Nationality, role: ClientRole) {
        // Chained calls: edit() -> put... -> put... -> apply() saves everything in one go.
        prefs.edit()
            .putString(KEY_NATIONALITY, nationality.id)
            .putString(KEY_CLIENT_ROLE, role.name)
            .putString(KEY_CLIENT_ID, PhoneIdentity.clientId(nationality, role))
            .apply()
    }

    // Recomputes and saves clientId from the current nationality + role. `private` = internal helper.
    private fun syncClientId() {
        prefs.edit().putString(KEY_CLIENT_ID, PhoneIdentity.clientId(nationality, clientRole)).apply()
    }

    /** Git or LAN. Stored as the enum name ("GIT" / "LAN"); falls back to GIT if missing/invalid. */
    var transportMode: TransportMode
        get() = prefs.getString(KEY_MODE, TransportMode.GIT.name)
            ?.let { runCatching { TransportMode.valueOf(it) }.getOrNull() }
            ?: TransportMode.GIT
        set(value) {
            prefs.edit().putString(KEY_MODE, value.name).apply()
        }

    /** Base address of the LAN server (used in LAN mode). Spaces and a trailing "/" are removed on save. */
    var serverBaseUrl: String
        get() = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
        set(value) {
            prefs.edit().putString(KEY_SERVER_URL, value.trim().trimEnd('/')).apply()
        }

    /** GitHub repo in `owner/repo` form (used in Git mode). Pasted URLs are tidied by normalizeGithubRepo. */
    var githubRepo: String
        get() = prefs.getString(KEY_GH_REPO, DEFAULT_GITHUB_REPO) ?: DEFAULT_GITHUB_REPO
        set(value) {
            prefs.edit().putString(KEY_GH_REPO, normalizeGithubRepo(value)).apply()
        }

    /** Git branch to sync with. Defaults to "main" (edit both "main" spots to change the default). */
    var githubBranch: String
        get() = prefs.getString(KEY_GH_BRANCH, "main") ?: "main"
        set(value) {
            prefs.edit().putString(KEY_GH_BRANCH, value.trim().ifBlank { "main" }).apply()
        }

    /** GitHub access token (a secret password). Stored only on this phone; never commit it to the repo. */
    var githubToken: String
        get() = prefs.getString(KEY_GH_TOKEN, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_GH_TOKEN, value.trim()).apply()
        }

    // `companion object` = Kotlin's "static" area: shared by the whole class, reachable as
    // `ProjectSettings.sanitizeId(...)` without creating an instance.
    companion object {
        // Preferences file name and the keys inside it. DO NOT CHANGE (would orphan saved data).
        private const val PREFS = "project_settings"
        private const val KEY_NATIONALITY = "nationality"
        private const val KEY_CLIENT_ROLE = "client_role"
        private const val KEY_CLIENT_ID = "client_id_v2"
        private const val KEY_MODE = "transport_mode"
        private const val KEY_SERVER_URL = "server_base_url"
        private const val KEY_GH_REPO = "github_repo"
        private const val KEY_GH_BRANCH = "github_branch"
        private const val KEY_GH_TOKEN = "github_token"

        // SAFE TO EDIT: defaults for fresh installs.
        // "10.0.2.2" is how the Android EMULATOR reaches the host computer; on a real phone use the PC's LAN IP.
        const val DEFAULT_SERVER_URL = "http://10.0.2.2:8080"
        // Default sync repository, written `owner/repo`.
        // DUMMY VALUE: replace with your own private sync repository (see README, "GitHub sync
        // repository"), or leave it and enter the real `owner/repo` on the app's Sync tab.
        const val DEFAULT_GITHUB_REPO = "YOUR_GITHUB_USER/YOUR_SYNC_REPO"

        // Old placeholder ids from earlier app versions. `setOf(...)` builds a collection of unique items.
        private val LEGACY_IDS = setOf("client-a", "client-b")

        /** Default id for a role when the phone is Canadian, e.g. "canada-class". */
        fun defaultClientId(role: ClientRole): String =
            PhoneIdentity.clientId(Nationality.CANADA, role)

        /**
         * Make text safe for file names: trim, lowercase, replace any run of characters that
         * are not a-z, 0-9, "_" or "-" with a single "-", then strip leading/trailing "-".
         * `Regex("...")` is a pattern matcher; `[^a-z0-9_-]+` means "one or more disallowed characters".
         */
        fun sanitizeId(raw: String): String =
            raw.trim().lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-')

        /** Accepts `owner/repo` or a pasted github.com URL. */
        fun normalizeGithubRepo(raw: String): String {
            // `var` = a variable that CAN be reassigned (unlike `val`).
            var s = raw.trim().trim('/')
            // Strip common URL beginnings so only `owner/repo` remains.
            s = s.removePrefix("https://github.com/").removePrefix("http://github.com/")
            s = s.removePrefix("github.com/")
            // Strip a trailing ".git" (typical of clone URLs).
            if (s.endsWith(".git")) s = s.removeSuffix(".git")
            return s.trim('/')
        }
    }

    /**
     * Poses this phone trains on (see [PhoneIdentity.trainingPoses]).
     * Returns a `Set` (a collection with no duplicates). The long `edu.iot...PhonePose` is just
     * the full name of the type, written out instead of imported.
     */
    fun trainingPoses(): Set<edu.iot.phoneangle.data.PhonePose> = PhoneIdentity.trainingPoses(nationality, clientRole)

    /** True if [pose] is one of this phone's training poses. `in` means "is contained in". */
    fun isTrainingPose(pose: edu.iot.phoneangle.data.PhonePose): Boolean = pose in trainingPoses()
}
