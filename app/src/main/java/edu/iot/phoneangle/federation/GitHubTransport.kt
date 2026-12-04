package edu.iot.phoneangle.federation

import edu.iot.phoneangle.BindingCodec
import edu.iot.phoneangle.IdentityRegistry
import edu.iot.phoneangle.SlotBinding
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Base64

/**
 * Asynchronous federation through a GitHub repo (Contents API). Phones do not need to be online
 * at the same time or on the same network.
 *
 * Layout (small JSON files, weights/metrics only):
 *   federation/latest.json                       {"round": N}
 *   federation/rounds/NNNN/updates/<client>.json  one file per client per round
 *   federation/rounds/NNNN/global.json            aggregate of that round
 *   results/baselines/<client>-local.json         independent local-only models
 *   results/<client>/<timestamp>-<kind>.json      evaluation metrics
 *
 * Each client writes only its own paths, so concurrent clients do not conflict.
 *
 * KOTLIN NOTES:
 *  - Constructor parameters marked `private val` become private fields.
 *  - `: FederationTransport` = this class implements that interface; each `override fun` below
 *    fulfils one of its functions.
 *  - `apiBase: String = "https://..."` is an optional parameter with a default.
 *
 * SAFE EDIT POINTS: folder/file names in "repo layout" (bottom third: roundDir, updatesDir,
 * globalPath, TYPED_DIR) and the literal paths in putBaseline/fetchBaselines/putResult/bindings;
 * retry count and delay in [putFile]; error hint texts in [failIfBad].
 */
class GitHubTransport(
    private val repo: String,
    private val branch: String,
    private val token: String,
    /** Overridable so tests can point at a fake server. */
    private val apiBase: String = "https://api.github.com",
) : FederationTransport {

    // Text shown in the UI to say which transport is active.
    override val label: String get() = "GitHub ($repo@$branch)"

    // Base URL for file operations on this repo, e.g. https://api.github.com/repos/owner/repo/contents
    private val api = "$apiBase/repos/$repo/contents"

    /**
     * Connectivity + permission check. Verifies the token, then proves it can WRITE by saving a
     * tiny probe file, and finally summarises the federation status.
     */
    override fun ping(): String {
        requireConfigured()
        val r = Http.request("GET", "$apiBase/repos/$repo", headers())
        // `when { cond -> action }` = if / else-if chain.
        when {
            r.code == 401 -> throw TransportException("GitHub rejected the token (401). Check it on the Sync tab.")
            r.code == 404 -> throw TransportException("Repo $repo not found, or the token cannot see it.")
            !r.ok -> throw TransportException("GitHub error ${r.code}: ${apiMessage(r)}")
        }
        // permissions.push can be true for the account while a fine-grained token still has
        // Contents: read-only — prove Contents write by touching a tiny probe file.
        try {
            putFile(
                path = "federation/.write-probe.json",
                content = JSONObject()
                    .put("ok", true)
                    .put("at", System.currentTimeMillis())
                    .toString(2),
                message = "federation write probe",
            )
        } catch (e: TransportException) {
            // Re-throw with a friendlier, more specific explanation (original error kept as `cause`).
            throw TransportException(
                "Token can see $repo@$branch but cannot write files. " +
                    "Recreate the fine-grained token with Contents: Read and write " +
                    "(not read-only), for this exact repo. Detail: ${e.message}",
                e,
            )
        }
        val s = status()
        return "Connected to $repo@$branch (write access). Latest global round ${s.latestGlobalRound}; " +
            "${s.pendingClients.size} update(s) waiting for round ${s.pendingRound}."
    }

    /**
     * Federation progress, derived from the files: latest round from latest.json, and the
     * pending clients = names of files in the next round's updates folder.
     */
    override fun status(): RemoteStatus {
        requireConfigured()
        val latest = latestRound()
        val pending = listNames(updatesDir(latest + 1))
            .filter { it.endsWith(".json") }
            .map { it.removeSuffix(".json") }
            .sorted()
        return RemoteStatus(latest, latest + 1, pending)
    }

    /** Reads the newest round's global.json, or null if no global exists yet. */
    override fun fetchGlobal(): ModelPayload? {
        requireConfigured()
        val latest = latestRound()
        if (latest == 0) return null
        // `?.text ?: return null` = file's text, or give up with null if the file is missing.
        val text = getFile(globalPath(latest))?.text ?: return null
        return PayloadCodec.modelFromJson(JSONObject(text))
    }

    /** Writes this client's update to its own file in the pending round's updates folder. */
    override fun submitUpdate(update: ModelPayload) {
        requireConfigured()
        val pending = latestRound() + 1
        // Refuse stale updates (trained for an earlier/later round than the repo is collecting).
        if (update.round != pending) {
            throw TransportException(
                "Update is for round ${update.round} but the repo is waiting for round $pending. " +
                    "Fetch the latest global and train again.",
            )
        }
        putFile(
            path = "${updatesDir(pending)}/${update.clientId}.json",
            content = PayloadCodec.toJson(update).toString(2),
            message = "round $pending update from ${update.clientId}",
        )
    }

    /**
     * Aggregates ON THE PHONE (there is no server): reads every update file for the pending round,
     * averages them with [Aggregator], writes global.json, then advances latest.json.
     * Safe to call from both phones; whoever loses the race just reuses the winner's result.
     */
    override fun aggregate(): ModelPayload {
        requireConfigured()
        val round = latestRound() + 1

        // Another client may already have aggregated this round (common when both tap Sync).
        // `?.let { return it }` = if a global exists, return it immediately.
        readExistingGlobal(round)?.let { return it }

        val names = listNames(updatesDir(round)).filter { it.endsWith(".json") }
        if (names.isEmpty()) {
            // Peer may have finished aggregating between our status poll and now.
            readExistingGlobal(round)?.let { return it }
            val hint = if (round > 1) " (round ${round - 1} is already aggregated)" else ""
            throw TransportException("No updates for round $round yet$hint.")
        }
        // Download and parse every update file.
        val updates = names.map { name ->
            val text = getFile("${updatesDir(round)}/$name")?.text
                ?: throw TransportException("Could not read $name")
            PayloadCodec.modelFromJson(JSONObject(text))
        }
        // The averaging rules live in Aggregator.kt. Convert its validation errors to TransportException.
        val global = try {
            Aggregator.aggregate(round, updates)
        } catch (e: IllegalArgumentException) {
            throw TransportException(e.message ?: "Aggregation failed", e)
        }
        try {
            putFile(
                globalPath(round),
                PayloadCodec.toJson(global).toString(2),
                "round $round global (${updates.size} clients)",
            )
        } catch (e: TransportException) {
            // Peer won the write race — use their global if it landed.
            readExistingGlobal(round)?.let { return it }
            throw e
        }
        // Only after global.json is saved do we bump latest.json, which "publishes" the round.
        writeLatest(round)
        return global
    }

    /** If global.json for [round] already exists, parse it (and make sure latest.json is advanced). */
    private fun readExistingGlobal(round: Int): ModelPayload? {
        val existing = getFile(globalPath(round)) ?: return null
        val global = PayloadCodec.modelFromJson(JSONObject(existing.text))
        writeLatest(round)
        return global
    }

    /** Saves this phone's local-only model to results/baselines/<clientId>-local.json. */
    override fun putBaseline(baseline: ModelPayload) {
        requireConfigured()
        putFile(
            path = "results/baselines/${baseline.clientId}-local.json",
            content = PayloadCodec.toJson(baseline).toString(2),
            message = "baseline from ${baseline.clientId}",
        )
    }

    /** Reads every file in results/baselines ending in "-local.json". */
    override fun fetchBaselines(): List<ModelPayload> {
        requireConfigured()
        return listNames("results/baselines")
            .filter { it.endsWith("-local.json") }
            // mapNotNull = transform each item, dropping any that come out null (missing files).
            .mapNotNull { name ->
                getFile("results/baselines/$name")?.text?.let { PayloadCodec.modelFromJson(JSONObject(it)) }
            }
    }

    /** Saves evaluation metrics as results/<clientId>/<timestamp>-<kind>.json (a new file each time). */
    override fun putResult(result: ResultPayload) {
        requireConfigured()
        val stamp = result.createdAtEpochMs
        putFile(
            path = "results/${result.clientId}/$stamp-${result.modelKind}.json",
            content = PayloadCodec.toJson(result).toString(2),
            message = "${result.modelKind} results from ${result.clientId}",
        )
    }

    /** Reads all identity-slot claims (the .json files under results/bindings/). */
    override fun fetchBindings(): List<SlotBinding> {
        requireConfigured()
        return listNames("results/bindings")
            .filter { it.endsWith(".json") }
            .mapNotNull { name ->
                getFile("results/bindings/$name")?.text?.let { BindingCodec.fromJson(JSONObject(it)) }
            }
    }

    /**
     * Claims an identity slot (one file per client). If a file already exists and belongs to a
     * DIFFERENT device, refuses with an error instead of overwriting it.
     */
    override fun putBinding(binding: SlotBinding) {
        requireConfigured()
        val path = "results/bindings/${binding.clientId}.json"
        getFile(path)?.text?.let { text ->
            val existing = BindingCodec.fromJson(JSONObject(text))
            if (!existing.sameDeviceAs(binding)) throw IdentityRegistry.slotTaken(binding)
        }
        putFile(path, BindingCodec.toJson(binding).toString(2), "bind ${binding.clientId}")
    }

    // --- repo layout -------------------------------------------------------------------

    /** Stores a phone's typed-word model (already JSON text) in federation/typed/<clientId>.json. */
    override fun putTypedModel(clientId: String, json: String) {
        requireConfigured()
        putFile("$TYPED_DIR/$clientId.json", json, "typed-word model from $clientId")
    }

    /** Reads every typed-word model file as raw JSON text. */
    override fun fetchTypedModels(): List<String> {
        requireConfigured()
        return listNames(TYPED_DIR).filter { it.endsWith(".json") }.mapNotNull { getFile("$TYPED_DIR/$it")?.text }
    }

    // Folder for typed-word models.
    private val TYPED_DIR = "federation/typed"

    // Path builders. "%04d".format(3) -> "0003", so round folders sort correctly.
    // Single-expression functions use `= value` instead of `{ return value }`.
    private fun roundDir(round: Int) = "federation/rounds/%04d".format(round)
    private fun updatesDir(round: Int) = "${roundDir(round)}/updates"
    private fun globalPath(round: Int) = "${roundDir(round)}/global.json"

    /** Reads latest.json's "round" number; 0 if the file doesn't exist yet. */
    private fun latestRound(): Int {
        val text = getFile("federation/latest.json")?.text ?: return 0
        return JSONObject(text).optInt("round", 0)
    }

    /** Sets latest.json to [round] (never moves it backwards). */
    private fun writeLatest(round: Int) {
        if (latestRound() >= round) return
        val body = JSONObject().put("round", round).put("updatedAtEpochMs", System.currentTimeMillis())
        try {
            putFile("federation/latest.json", body.toString(2), "latest global round = $round")
        } catch (e: TransportException) {
            // Concurrent Sync: the other phone already advanced latest.json.
            if (latestRound() >= round) return
            throw e
        }
    }

    // --- Contents API ------------------------------------------------------------------
    // Low-level helpers for GitHub's "Contents" REST API: GET reads a file or lists a folder,
    // PUT creates/updates a file (file bytes are Base64 text; updates need the file's current `sha`).

    /** A file fetched from GitHub: its `sha` (version id needed for updates) and decoded text. */
    private class RemoteFile(val sha: String, val text: String)

    /** Fails early with a clear message if the token or repo name is not set up. */
    private fun requireConfigured() {
        if (token.isBlank()) throw TransportException("No GitHub token set. Add one on the Sync tab.")
        if (!repo.contains('/')) throw TransportException("GitHub repo must look like owner/repo.")
    }

    /** HTTP headers sent with every request (auth token, API version). `a to b` makes a key/value pair. */
    private fun headers() = mapOf(
        "Authorization" to "Bearer $token",
        "Accept" to "application/vnd.github+json",
        "X-GitHub-Api-Version" to "2022-11-28",
        "User-Agent" to "phone-angle-fl",
    )

    /** Full URL for a repo path, URL-encoding each path segment but keeping the "/" separators. */
    private fun url(path: String) =
        "$api/${path.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8") }}"

    /** Downloads one file (on [branch]). Returns null if it doesn't exist (404). */
    private fun getFile(path: String): RemoteFile? {
        val r = Http.request("GET", "${url(path)}?ref=${URLEncoder.encode(branch, "UTF-8")}", headers())
        if (r.code == 404) return null
        failIfBad(r, "read $path")
        val json = JSONObject(r.body)
        if (json.has("content")) {
            // GitHub returns file contents as Base64 (possibly with line breaks, hence the MIME decoder).
            val bytes = Base64.getMimeDecoder().decode(json.getString("content"))
            return RemoteFile(json.getString("sha"), String(bytes, Charsets.UTF_8))
        }
        throw TransportException("$path is not a file")
    }

    /** Lists file names (not sub-folders) in a repo folder; empty list if the folder doesn't exist. */
    private fun listNames(dir: String): List<String> {
        val r = Http.request("GET", "${url(dir)}?ref=${URLEncoder.encode(branch, "UTF-8")}", headers())
        if (r.code == 404) return emptyList()
        failIfBad(r, "list $dir")
        // If the reply isn't a JSON array, treat as empty rather than crash.
        val arr = runCatching { JSONArray(r.body) }.getOrNull() ?: return emptyList()
        return List(arr.length()) { arr.getJSONObject(it) }
            .filter { it.optString("type") == "file" }
            .map { it.getString("name") }
    }

    /**
     * Creates or updates a file with [content] and commit [message].
     * Updating requires the current sha; if someone else changes the file in between, GitHub
     * answers 409/422 and we retry (up to 8 tries, waiting longer each time).
     */
    private fun putFile(path: String, content: String, message: String) {
        var attempts = 0
        // `while (true)` loops until a `return` (success) or an exception (failure).
        while (true) {
            attempts++
            // Look up the file's current version (null if the file doesn't exist yet).
            val existingSha = getFile(path)?.sha
            val body = JSONObject()
                .put("message", message)
                .put("content", Base64.getEncoder().encodeToString(content.toByteArray(Charsets.UTF_8)))
                .put("branch", branch)
            if (existingSha != null) body.put("sha", existingSha)
            val r = Http.request("PUT", url(path), headers(), body.toString())
            if (r.ok) return
            // Only retry sha races. Other 422s (bad branch, validation) are permanent.
            val msg = apiMessage(r).lowercase()
            val shaRace = (r.code == 409 || r.code == 422) &&
                (msg.contains("sha") || msg.contains("conflict") || msg.contains("is at"))
            if (shaRace && attempts < 8) {
                Thread.sleep(150L * attempts)
                continue
            }
            failIfBad(r, "write $path")
            return
        }
    }

    /** Throws a [TransportException] with a friendly hint for the common HTTP error codes. */
    private fun failIfBad(r: HttpResponse, what: String) {
        if (r.ok) return
        val hint = when (r.code) {
            401 -> " (bad token)"
            403 -> " (token lacks Contents: write, or rate limited)"
            404 -> " (repo/branch '$branch' not found or no access)"
            422 -> " (validation failed — often wrong branch '$branch', or repo rules block API commits)"
            else -> ""
        }
        throw TransportException("GitHub: could not $what - ${r.code}$hint: ${apiMessage(r)}")
    }

    /** Extracts GitHub's "message" field from an error reply (first 200 chars), or the raw body. */
    private fun apiMessage(r: HttpResponse): String =
        runCatching { JSONObject(r.body).optString("message", r.body) }.getOrDefault(r.body).take(200)
}
