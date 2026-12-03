// ---------------------------------------------------------------------------------------------
// IdentityBinding.kt  --  "claiming" one of the four phone slots and locking this phone to it.
//
// BEGINNER OVERVIEW
//   The campaign has four slots: {Canada, Peru} x {Class, Personal}. A phone claims one slot
//   once, and is then locked to it permanently. To stop two phones claiming the same slot, the
//   claim is also written to the shared sync location (Git repo or LAN server) as a small JSON
//   file ("binding"). Other phones read those files to see which slots are taken.
//
// Pieces in this file:
//   IdentitySlot    - one slot (nationality + role). IdentitySlot.ALL lists all four.
//   SlotBinding     - "this device owns this slot", plus device fingerprints.
//   SlotStatus      - EMPTY / MINE / TAKEN, used by the UI.
//   IdentityRegistry- the logic: claim, publish, check statuses, remember lock on the phone.
//   BindingCodec    - converts a SlotBinding to/from JSON for the shared file.
//
// PHONE IDs: slots/ids come from PhonePresets.kt (Nationality list + PhoneIdentity.clientId),
// e.g. "canada-class". Add a country there and a new slot appears here automatically.
//
// LEAVE ALONE
//   * Preference names (PREFS, KEY_*), the hash "salt" strings ("phone-angle|", "phone-angle-model|"),
//     the JSON field names in BindingCodec, and the text "already filled" (checked in claim()).
//     Changing them breaks recognition of existing claimed phones and files already shared.
// ---------------------------------------------------------------------------------------------
package edu.iot.phoneangle

import android.content.Context
import android.os.Build
import android.provider.Settings
import edu.iot.phoneangle.data.ClientRole
import edu.iot.phoneangle.federation.FederationTransport
import edu.iot.phoneangle.federation.TransportException
import org.json.JSONObject
import java.security.MessageDigest

/**
 * One of the four campaign slots a phone can claim. Claiming binds this device forever
 * (no manual override). Other phones can still claim the remaining empty slots.
 *
 * Kotlin note: `data class` = a class that mostly holds data (auto equality, printing, copy()).
 */
data class IdentitySlot(
    val nationality: Nationality,
    val role: ClientRole,
) {
    // A "computed property": no stored value; `get()` recalculates each time it is read.
    // `val x: T get() = ...` is shorthand for a read-only property with a getter.
    val clientId: String get() = PhoneIdentity.clientId(nationality, role)
    val displayName: String get() = PhoneIdentity.displayLabel(nationality, role)

    // Static-style members (call as `IdentitySlot.ALL`).
    companion object {
        // Builds every combination: for each nationality, for each role, make a slot.
        // `flatMap` merges the inner lists into one flat list; `map` transforms each item;
        // `nat ->` / `role ->` name the current item inside the { } block (like a loop variable).
        // `entries` = all values of an enum. Result: 2 countries x 2 roles = 4 slots.
        val ALL: List<IdentitySlot> = Nationality.entries.flatMap { nat ->
            ClientRole.entries.map { role -> IdentitySlot(nat, role) }
        }
    }
}

/**
 * A record that a specific device owns a slot.
 * Parameters with `= value` have defaults, so callers may omit them.
 */
data class SlotBinding(
    val slot: IdentitySlot,
    /** Opaque key identifying this app install (see IdentityRegistry.deviceKey). */
    val deviceKey: String,
    // When the claim happened, as milliseconds since 1970 (the usual computer timestamp).
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    /** Hash of the hardware model; survives reinstalls and differently signed builds, unlike [deviceKey]. */
    val deviceModel: String = "",
) {
    // Shortcut to the slot's id text, e.g. "peru-personal".
    val clientId: String get() = slot.clientId

    /** Same physical phone: same install key, or same hardware model (after a reinstall / other build). */
    // `||` = OR, `&&` = AND. Model only counts when it is not blank (older bindings had none).
    fun sameDeviceAs(other: SlotBinding): Boolean =
        deviceKey == other.deviceKey || (deviceModel.isNotBlank() && deviceModel == other.deviceModel)
}

/** What the UI shows for each slot. An enum = fixed list of choices. */
enum class SlotStatus {
    /** Nobody has claimed this slot yet (as far as we know). */
    EMPTY,
    /** This phone is locked to this slot. */
    MINE,
    /** Another phone already claimed it. */
    TAKEN,
}

/**
 * Device ↔ slot binding. Local lock is permanent. Optional sync through Git/LAN marks the
 * slot filled for the other phones.
 */
class IdentityRegistry(context: Context) {

    // `applicationContext` is a long-lived handle to the app (safe to keep around).
    private val app = context.applicationContext
    private val settings = ProjectSettings(app)
    // Private preferences file holding the lock (see PREFS below).
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Stable opaque key for this install (not the raw ANDROID_ID). */
    // `by lazy { ... }` = compute on first use only, then remember the result.
    val deviceKey: String by lazy {
        // Use the saved key if present and non-blank; otherwise (`?: run { ... }`) build and save a new one.
        prefs.getString(KEY_DEVICE, null)?.takeIf { it.isNotBlank() } ?: run {
            // ANDROID_ID is a per-device id from Android; "unknown" if unavailable.
            val androidId = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
            // Hash it (one-way scramble) and keep the first 16 characters so the raw id is never shared.
            val key = sha256("phone-angle|$androidId").take(16)
            prefs.edit().putString(KEY_DEVICE, key).apply()
            // The last expression in a block is its result, so `key` becomes the value of deviceKey.
            key
        }
    }

    // Fingerprint of the phone MODEL (maker + model + board). Same for the same hardware even
    // after reinstall; `$` / `${}` in text inserts values.
    val deviceModel: String = sha256("phone-angle-model|${Build.MANUFACTURER}|${Build.MODEL}|${Build.BOARD}").take(16)

    /** True once this phone has claimed a slot. */
    val isLocked: Boolean get() = prefs.getBoolean(KEY_LOCKED, false)

    /** This phone's claim, or null (`?` in the type = may be null) if it hasn't claimed one. */
    fun myBinding(): SlotBinding? {
        // `return null` exits early. Pattern `x ?: return null` = "if x is null, leave the function with null".
        if (!isLocked) return null
        val nat = Nationality.fromId(prefs.getString(KEY_NAT, "") ?: "") ?: return null
        // Role is saved as its enum name; convert back safely (bad text -> null -> return null).
        val role = prefs.getString(KEY_ROLE, null)?.let { runCatching { ClientRole.valueOf(it) }.getOrNull() }
            ?: return null
        // Named arguments (`slot = ...`) make long constructor calls readable.
        return SlotBinding(
            slot = IdentitySlot(nat, role),
            deviceKey = deviceKey,
            createdAtEpochMs = prefs.getLong(KEY_CLAIMED_AT, 0L),
            deviceModel = deviceModel,
        )
    }

    /**
     * Claim [slot] for this phone and lock the identity forever (no override).
     * @return pair of binding + optional note (e.g. offline sync warning)
     * @throws IllegalStateException if this phone is already locked to a different slot
     * @throws TransportException if the remote says another device already owns the slot
     */
    // `transport: FederationTransport?` may be null = no Git/LAN configured (offline claim).
    // Returns a Pair: (the binding, an optional warning text or null).
    fun claim(slot: IdentitySlot, transport: FederationTransport?): Pair<SlotBinding, String?> {
        val existing = myBinding()
        if (existing != null) {
            // Already locked to this very slot: nothing to do. `a to b` makes a Pair.
            if (existing.clientId == slot.clientId) return existing to null
            // `error(msg)` throws an IllegalStateException (stops the function with an error).
            error("This phone is already bound to ${existing.slot.displayName}")
        }

        val binding = SlotBinding(slot, deviceKey, deviceModel = deviceModel)
        // `var` = reassignable. `String?` = text or null.
        var note: String? = null
        if (transport != null) {
            // try/catch: run the risky network call; if it fails with a TransportException, handle it.
            try {
                remoteClaim(transport, binding)
            } catch (e: TransportException) {
                // Slot truly taken by someone else: rethrow (abort the claim). `?.` is null-safe.
                // DO NOT CHANGE the text "already filled" without also changing slotTaken() below.
                if (e.message?.contains("already filled") == true) throw e
                // Any other network problem: still claim locally, but keep the message as a warning.
                note = e.message
            }
        } else {
            note = "offline"
        }

        // Save the permanent lock on this phone (only reached if no fatal error above).
        prefs.edit()
            .putBoolean(KEY_LOCKED, true)
            .putString(KEY_NAT, slot.nationality.id)
            .putString(KEY_ROLE, slot.role.name)
            .putLong(KEY_CLAIMED_AT, binding.createdAtEpochMs)
            .apply()
        // Also update the general identity settings so the rest of the app uses this slot.
        settings.applyIdentity(slot.nationality, slot.role)
        return binding to note
    }

    /** Re-publish our lock (e.g. after Git/LAN is configured) so other phones see the slot filled. */
    fun publish(transport: FederationTransport) {
        val mine = myBinding() ?: error("This phone has not claimed a slot yet")
        remoteClaim(transport, mine)
    }

    /**
     * Works out EMPTY / MINE / TAKEN for each of the four slots.
     * [remote] = bindings found on the shared Git/LAN location.
     */
    fun statuses(remote: List<SlotBinding>): Map<IdentitySlot, SlotStatus> {
        val mine = myBinding()
        // A stand-in binding describing THIS device, used only to compare device identity.
        // (Its slot is irrelevant here; only deviceKey / deviceModel are compared.)
        val me = SlotBinding(IdentitySlot.ALL.first(), deviceKey, deviceModel = deviceModel)
        // Turn the list into a lookup table keyed by clientId.
        val byId = remote.associateBy { it.clientId }
        // For every slot, compute its status. `when { cond -> result ... }` is Kotlin's if/else-if chain
        // (first true condition wins). `?.` and `== true` safely handle null.
        return IdentitySlot.ALL.associateWith { slot ->
            when {
                // Locally locked to this slot.
                mine?.clientId == slot.clientId -> SlotStatus.MINE
                // Not locked locally, but the shared record says this same device owns it (e.g. after reinstall).
                mine == null && byId[slot.clientId]?.sameDeviceAs(me) == true -> SlotStatus.MINE
                // Someone else's claim exists.
                byId.containsKey(slot.clientId) -> SlotStatus.TAKEN
                else -> SlotStatus.EMPTY
            }
        }
    }

    // Writes our claim to the shared location unless a DIFFERENT device already holds that slot.
    private fun remoteClaim(transport: FederationTransport, binding: SlotBinding) {
        val existing = transport.fetchBindings().find { it.clientId == binding.clientId }
        if (existing != null && !existing.sameDeviceAs(binding)) throw slotTaken(binding)
        transport.putBinding(binding)
    }

    companion object {
        // Preference file name + keys for the local lock. DO NOT CHANGE (would unlock existing phones).
        private const val PREFS = "identity_lock"
        private const val KEY_DEVICE = "device_key"
        private const val KEY_LOCKED = "locked"
        private const val KEY_NAT = "nationality"
        private const val KEY_ROLE = "role"
        private const val KEY_CLAIMED_AT = "claimed_at"

        /** Builds the "slot already taken" error. The words "already filled" are checked in claim(). */
        fun slotTaken(binding: SlotBinding) = TransportException(
            "${binding.slot.displayName} is already filled by another phone. If that is really this phone " +
                "(claimed before an update that added device recognition), delete results/bindings/${binding.clientId}.json " +
                "from the sync repo (or LAN server folder) and claim again.",
        )

        /** Returns the SHA-256 hash of [text] as lowercase hex (a fixed one-way fingerprint). */
        fun sha256(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            // Each byte -> two hex characters ("%02x"), joined with no separator.
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * Converts a SlotBinding to and from JSON (the format of the shared "binding" files).
 * `object` = single shared instance; call `BindingCodec.toJson(...)`.
 * DO NOT CHANGE the field names or SCHEMA: other phones read these same files.
 */
object BindingCodec {
    const val SCHEMA = 1
    // The set of JSON field names this format uses.
    val KEYS = setOf("schema", "type", "clientId", "nationality", "role", "deviceKey", "createdAtEpochMs", "deviceModel")

    /** Binding -> JSON. `JSONObject().apply { ... }` creates an object and fills it inside the braces. */
    fun toJson(b: SlotBinding): JSONObject = JSONObject().apply {
        put("schema", SCHEMA)
        put("type", "binding")
        put("clientId", b.clientId)
        put("nationality", b.slot.nationality.id)
        put("role", b.slot.role.name)
        put("deviceKey", b.deviceKey)
        put("createdAtEpochMs", b.createdAtEpochMs)
        // deviceModel is optional: only written when present.
        if (b.deviceModel.isNotBlank()) put("deviceModel", b.deviceModel)
    }

    /** JSON -> binding. Throws if required fields are missing (getString) or invalid; optional ones use defaults (opt...). */
    fun fromJson(obj: JSONObject): SlotBinding {
        val nat = Nationality.fromId(obj.getString("nationality"))
            ?: error("unknown nationality")
        val role = ClientRole.valueOf(obj.getString("role"))
        return SlotBinding(
            slot = IdentitySlot(nat, role),
            deviceKey = obj.getString("deviceKey"),
            createdAtEpochMs = obj.optLong("createdAtEpochMs", 0L),
            deviceModel = obj.optString("deviceModel", ""),
        )
    }
}
