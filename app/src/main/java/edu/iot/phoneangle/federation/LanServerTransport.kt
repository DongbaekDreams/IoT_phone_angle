package edu.iot.phoneangle.federation

import edu.iot.phoneangle.BindingCodec
import edu.iot.phoneangle.SlotBinding
import edu.iot.phoneangle.ml.ModelCodec
import org.json.JSONArray
import org.json.JSONObject

/**
 * Talks to `server/fedavg_server.py` on the same Wi-Fi. The server aggregates;
 * clients only ever send weights, counts, and metrics.
 *
 * KOTLIN NOTES:
 *  - `class X(baseUrl: String) : FederationTransport` = class with a constructor parameter that
 *    implements (`:`) the [FederationTransport] interface, so it must provide every function there.
 *  - `override` marks a function/property that fulfils the interface's declaration.
 *
 * ENDPOINTS (all relative to the server base URL; change a path here AND in fedavg_server.py):
 *   GET  /status      -> {latestGlobalRound, pendingRound, pendingClients[]}
 *   GET  /global      -> latest global model JSON, or {"empty": true}
 *   POST /update      -> submit a client's round update
 *   POST /aggregate   -> server averages pending updates, returns the global model
 *   POST /baseline    -> store a client's local-only baseline
 *   GET  /baselines   -> {"baselines": [...]}
 *   POST /results     -> store evaluation metrics
 *   GET  /bindings    -> {"bindings": [...]}
 *   POST /binding     -> claim an identity slot
 */
class LanServerTransport(baseUrl: String) : FederationTransport {

    // Server address with whitespace and any trailing "/" removed, so `base + "/status"` is clean.
    private val base = baseUrl.trim().trimEnd('/')

    // Text shown in the UI to say which transport is active.
    override val label: String get() = "LAN server ($base)"

    /** Connectivity check: simply asks for /status and summarises it. */
    override fun ping(): String {
        val s = status()
        return "Server reachable. Latest global round ${s.latestGlobalRound}; " +
            "${s.pendingClients.size} update(s) waiting for round ${s.pendingRound}."
    }

    /** Reads federation progress. Field names ("latestGlobalRound" etc.) must match the server's JSON. */
    override fun status(): RemoteStatus {
        val obj = getJson("/status") ?: throw TransportException("Server returned no status")
        return RemoteStatus(
            latestGlobalRound = obj.getInt("latestGlobalRound"),
            pendingRound = obj.getInt("pendingRound"),
            pendingClients = ModelCodec.stringList(obj.optJSONArray("pendingClients")),
        )
    }

    /** Returns the newest global model, or null if the server has none yet. */
    override fun fetchGlobal(): ModelPayload? {
        // `?: return null` = if the server answered 404/nothing, give up with null.
        val obj = getJson("/global") ?: return null
        if (obj.optBoolean("empty", false)) return null
        return PayloadCodec.modelFromJson(obj)
    }

    /** Uploads this phone's round-local weights. */
    override fun submitUpdate(update: ModelPayload) {
        postJson("/update", PayloadCodec.toJson(update))
    }

    /** Asks the server to aggregate; the server replies with the new global model. */
    override fun aggregate(): ModelPayload {
        val obj = postJson("/aggregate", JSONObject())
        return PayloadCodec.modelFromJson(obj)
    }

    /** Uploads the local-only baseline model. */
    override fun putBaseline(baseline: ModelPayload) {
        postJson("/baseline", PayloadCodec.toJson(baseline))
    }

    /** Downloads all phones' baselines. `List(n) { i -> ... }` builds a list by running the block n times. */
    override fun fetchBaselines(): List<ModelPayload> {
        val obj = getJson("/baselines") ?: return emptyList()
        val arr = obj.optJSONArray("baselines") ?: JSONArray()
        return List(arr.length()) { PayloadCodec.modelFromJson(arr.getJSONObject(it)) }
    }

    /** Uploads evaluation metrics (never raw data). */
    override fun putResult(result: ResultPayload) {
        postJson("/results", PayloadCodec.toJson(result))
    }

    /** Downloads which phone owns which identity slot. */
    override fun fetchBindings(): List<SlotBinding> {
        val obj = getJson("/bindings") ?: return emptyList()
        val arr = obj.optJSONArray("bindings") ?: JSONArray()
        return List(arr.length()) { BindingCodec.fromJson(arr.getJSONObject(it)) }
    }

    /** Claims an identity slot for this phone. */
    override fun putBinding(binding: SlotBinding) {
        postJson("/binding", BindingCodec.toJson(binding))
    }

    /** HTTP GET [path] on the server and parse the body as JSON. Returns null on 404. */
    private fun getJson(path: String): JSONObject? {
        val r = Http.request("GET", base + path)
        if (r.code == 404) return null
        if (!r.ok) throw TransportException("GET $path failed (${r.code}): ${errorText(r)}")
        return JSONObject(r.body)
    }

    /** HTTP POST [body] as JSON to [path]; returns the parsed reply (empty object if no body). */
    private fun postJson(path: String, body: JSONObject): JSONObject {
        val r = Http.request("POST", base + path, body = body.toString())
        if (!r.ok) throw TransportException("POST $path failed (${r.code}): ${errorText(r)}")
        return if (r.body.isBlank()) JSONObject() else JSONObject(r.body)
    }

    /** Pulls the server's {"error": "..."} message out of a failed reply, else uses the raw body. */
    private fun errorText(r: HttpResponse): String =
        // runCatching { } turns an exception (e.g. body isn't JSON) into a fallback value instead of crashing.
        runCatching { JSONObject(r.body).optString("error", r.body) }.getOrDefault(r.body)
}
