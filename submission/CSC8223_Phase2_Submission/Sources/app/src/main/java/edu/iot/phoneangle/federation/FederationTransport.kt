package edu.iot.phoneangle.federation

import edu.iot.phoneangle.ProjectSettings
import edu.iot.phoneangle.SlotBinding
import edu.iot.phoneangle.TransportMode
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Our own error type for anything that goes wrong talking to the remote side. The UI catches
 * this and shows `message` to the user, so write messages that a human can act on.
 * `cause: Throwable? = null` is an optional parameter (defaults to null = no underlying error).
 */
class TransportException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** What the remote side currently looks like. */
data class RemoteStatus(
    /** Latest aggregated round (0 = no global model yet). */
    val latestGlobalRound: Int,
    /** The round clients are currently submitting updates for (latest + 1). */
    val pendingRound: Int,
    /** Client ids that have already submitted an update for [pendingRound]. */
    val pendingClients: List<String>,
)

/**
 * One federation protocol, two carriers (laptop server on the LAN, or a GitHub repo).
 * Implementations are blocking; call from a background thread.
 *
 * KOTLIN NOTE: an `interface` lists functions without bodies; each carrier class
 * ([LanServerTransport], [GitHubTransport]) must implement them. Code elsewhere only talks to
 * this interface, so it does not care which carrier is in use. Adding a new function here means
 * adding it to BOTH classes (unless you give it a default body like the typed-model ones below).
 */
interface FederationTransport {
    /** Short text describing the active transport, for display. */
    val label: String

    /** Verify connectivity/credentials. Returns a short human-readable summary. */
    fun ping(): String

    /** Current round numbers and who has submitted. */
    fun status(): RemoteStatus

    /** Latest aggregated global model, or null if none exists yet. */
    fun fetchGlobal(): ModelPayload?

    /** Submit this client's round-local model. [ModelPayload.round] must equal `pendingRound`. */
    fun submitUpdate(update: ModelPayload)

    /** Aggregate all updates for the pending round into a new global model. Idempotent. */
    fun aggregate(): ModelPayload

    /** Share this phone's local-only (non-federated) model so peers can compare against it. */
    fun putBaseline(baseline: ModelPayload)

    /** Everyone's shared baselines. */
    fun fetchBaselines(): List<ModelPayload>

    /** Upload evaluation metrics (accuracy etc.), never raw data. */
    fun putResult(result: ResultPayload)

    /** Phone ↔ identity-slot claims (marks a Class/Personal slot filled). */
    fun fetchBindings(): List<SlotBinding>

    /** Claim an identity slot for this phone. */
    fun putBinding(binding: SlotBinding)

    /**
     * Typed-word tap model for one phone (weights / statistics only — see TypedFederation).
     * This has a DEFAULT body (`= throw ...`): carriers that don't override it (LAN) refuse
     * with an error. Only GitHubTransport overrides it.
     */
    fun putTypedModel(clientId: String, json: String): Unit = throw TransportException(TYPED_GIT_ONLY)

    /** Every phone's shared typed-word model JSON. */
    fun fetchTypedModels(): List<String> = throw TransportException(TYPED_GIT_ONLY)

    // `companion object` = static-like members, accessed as FederationTransport.create(...).
    companion object {
        const val TYPED_GIT_ONLY = "Typed-word federation uses the Git transport — switch to Git on the Sync tab."

        /**
         * Factory: picks the carrier based on the saved Sync-tab setting.
         * `when (x) { A -> ...; B -> ... }` is Kotlin's switch statement (and also returns a value).
         * SAFE EDIT POINT: add a new carrier by adding a TransportMode and a branch here.
         */
        fun create(settings: ProjectSettings): FederationTransport = when (settings.transportMode) {
            TransportMode.GIT -> GitHubTransport(
                repo = settings.githubRepo,
                branch = settings.githubBranch,
                token = settings.githubToken,
            )
            TransportMode.LAN -> LanServerTransport(settings.serverBaseUrl)
        }
    }
}

/** Minimal HTTP reply: status [code] and text [body]. `internal` = visible only inside this module. */
internal class HttpResponse(val code: Int, val body: String) {
    /** True for any 2xx success code. `200..299` is an inclusive range; `in` tests membership. */
    val ok: Boolean get() = code in 200..299
}

/**
 * Tiny HTTP client built on Android/Java's HttpURLConnection (no extra libraries).
 * Blocking: never call on the UI thread.
 */
internal object Http {
    /**
     * Sends one request and returns the reply.
     * @param method "GET", "POST", "PUT", ...
     * @param headers extra HTTP headers (default: none)
     * @param body JSON text to send, or null for no body
     * Throws [TransportException] for bad URLs and network failures.
     * SAFE EDIT POINTS: timeouts (milliseconds; `10_000` = 10 s, underscores are just readability).
     */
    fun request(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
    ): HttpResponse {
        val conn = try {
            // `apply { }` configures the new connection object; inside, names refer to its properties.
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10_000
                readTimeout = 25_000
                useCaches = false
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
        } catch (e: Exception) {
            throw TransportException("Bad URL: $url", e)
        }
        try {
            // `.use { }` automatically closes the stream when done.
            if (body != null) conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            // Success replies come from inputStream; error replies (4xx/5xx) from errorStream.
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let { s -> BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { it.readText() } }.orEmpty()
            return HttpResponse(code, text)
        } catch (e: java.io.IOException) {
            throw TransportException("Network error: ${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            // `finally` always runs, success or failure.
            conn.disconnect()
        }
    }
}
