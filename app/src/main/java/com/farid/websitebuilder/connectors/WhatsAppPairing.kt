package com.farid.websitebuilder.connectors

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatButton
import com.farid.websitebuilder.auth.SiteClient
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.net.Http
import com.google.firebase.auth.FirebaseAuth
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * One-click WhatsApp pairing connect (Channels row + Connectors card).
 *
 * Honesty contract: this app has NO WhatsApp session of its own and
 * never pretends otherwise. Pairing (a linked-device session the agent
 * can receive/send through) can only live on the server worker, so the
 * flow asks the site server:
 *
 *   GET  /api/whatsapp/pairing/status
 *   POST /api/whatsapp/pairing/start       {"phone":"8801…"}
 *   POST /api/whatsapp/pairing/disconnect  {}
 *
 * EVERY /api/whatsapp/… call (pairing + the whatsapp_* tools in
 * WhatsAppTools.kt) is authenticated the same way: the signed-in
 * account's Firebase ID token as `Authorization: Bearer …`,
 * plus the site pairing id as `x-nexus-pairing` when this device
 * has one. The Bearer token proves the Firebase account and is
 * REQUIRED; the pairing id binds the call to this device's site
 * session when present. Audit pass-2 Bearer-only fallback: a
 * signed-in account whose pairing was never minted (or was
 * cleared) no longer fails every WhatsApp call locally — like
 * /api/free, the site accepts the Bearer token alone. Signed
 * out or token-unavailable = no network call at all (fail
 * closed), never an anonymous request the server might
 * attribute to a shared slot. The token is fetched fresh per
 * call, never logged/stored, and a 401 retries once with a
 * force-refreshed token and the pairing dropped (stale pairing
 * or cached near-expiry token, same uid only).
 *
 * Expected JSON (any of the alias fields is accepted):
 *   {"success":true,"state":"connected","phone":"8801…"}
 *   {"success":true,"state":"awaiting_code","pairingCode":"ABCD-1234"}
 *   {"success":true,"state":"not_connected"}
 *
 * The pairing CODE (WhatsApp → Linked devices → Link with phone
 * number) is the primary path: the user is on the phone, so they
 * cannot scan a QR shown on the same screen. A QR-only reply is
 * reported as exactly that, never rendered as a fake code.
 *
 * As of 2026-12-14 the deployed server has NO such endpoint (checked
 * in the website-builder-agent repo: no whatsapp route), so the probe
 * answers 404 and the UI says plainly that server pairing is not set
 * up yet, stays NOT connected, and offers the working wa.me hand-off
 * (open WhatsApp / send a message yourself) instead. The moment the
 * server ships the endpoint, this same button pairs for real with no
 * app change. Only a server-confirmed "connected" is ever persisted
 * or shown as connected.
 */

/** Server-confirmed WhatsApp pairing state. Never guessed locally. */
sealed interface WhatsAppPairingState {
    data object NotConnected : WhatsAppPairingState

    /** Server started pairing; [code] is null only for a QR-only reply. */
    data class AwaitingCode(val code: String?, val qrOnly: Boolean) :
        WhatsAppPairingState

    /** Server confirmed a live linked-device session. */
    data class Connected(val label: String?) : WhatsAppPairingState

    /** No pairing endpoint on the server (404/501) — wa.me fallback. */
    data class ServerUnavailable(val reason: String) : WhatsAppPairingState

    /** Reachable server / network failure with a plain-words reason. */
    data class Failed(val message: String) : WhatsAppPairingState
}

/**
 * Normalise a user-typed number to bare country-code digits for
 * pairing / wa.me. Returns "" for blank, null for unusable input
 * (letters, local format starting with 0, outside 7–15 digits).
 * Same rules [whatsAppShareUrl] has always applied. Pure.
 */
internal fun normalizeWhatsAppPhone(raw: String?): String? {
    val trimmed = raw.orEmpty().trim()
    if (trimmed.any { it !in '0'..'9' && it !in "+ -()." }) return null
    // A '+' is only the international prefix: "880+123…" or "++880…"
    // is a typo, not a number — silently extracting its digits
    // would pair/message a different number than the user typed.
    if (trimmed.count { it == '+' } > 1 ||
        ('+' in trimmed && !trimmed.startsWith("+"))
    ) {
        return null
    }
    var digits = trimmed.filter { it in '0'..'9' }
    if (digits.startsWith("00")) digits = digits.removePrefix("00")
    if (digits.startsWith("0")) return null
    if (digits.isNotEmpty() && digits.length !in 7..15) return null
    return digits
}

private fun cleanServerText(raw: String?, maxLen: Int): String? =
    raw?.filter {
        it >= ' ' && it != '\u007F' &&
            // Bidi overrides/isolates + BOM in a server-supplied
            // code/label/error can visually reorder the dialog text.
            it !in '\u202A'..'\u202E' && it !in '\u2066'..'\u2069' &&
            it != '\u200E' && it != '\u200F' && it != '\uFEFF'
    }
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        ?.take(maxLen)
        ?.takeIf { it.isNotBlank() }

/**
 * Map one pairing-endpoint reply to a state. Pure; unit-tested.
 * A 404/501 (endpoint not deployed) is [WhatsAppPairingState.ServerUnavailable],
 * never "connected" and never a generic crash. An unrecognised
 * success body is [WhatsAppPairingState.Failed] — unknown is not
 * connected.
 */
internal fun parseWhatsAppPairingResponse(
    httpCode: Int,
    json: Map<String, Any?>?,
): WhatsAppPairingState {
    if (httpCode == 404 || httpCode == 501) {
        return WhatsAppPairingState.ServerUnavailable(
            "Server pairing is not set up yet",
        )
    }
    fun str(vararg keys: String): String? {
        for (key in keys) {
            val value = json?.get(key) as? String
            if (!value.isNullOrBlank()) return value
        }
        return null
    }
    if (httpCode !in 200..299 || json == null || json["success"] == false) {
        val serverError = cleanServerText(str("error", "message"), 200)
        return when {
            httpCode == 401 || httpCode == 403 -> WhatsAppPairingState.Failed(
                serverError
                    ?: "Sign in to the site first, then connect WhatsApp.",
            )
            serverError != null -> WhatsAppPairingState.Failed(serverError)
            json == null && httpCode in 200..299 -> WhatsAppPairingState.Failed(
                "The server sent an unreadable reply.",
            )
            else -> WhatsAppPairingState.Failed("Server error ($httpCode).")
        }
    }
    val state = str("state", "status")?.trim()?.lowercase()
    val code = cleanServerText(str("pairingCode", "code", "pairing_code"), 32)
    val qr = str("qr", "qrCode", "qr_code")
    val label = cleanServerText(
        str("phone", "accountLabel", "account", "jid"), 64,
    )?.substringBefore('@')?.trim()
        // The status line renders "+<label>"; a server label that
        // already carries the '+' must not render as "++880…".
        ?.let { if (it.startsWith("+") && it.drop(1).all { c -> c.isDigit() }) it.drop(1) else it }
    return when (state) {
        "connected", "open", "ready", "linked" ->
            WhatsAppPairingState.Connected(label)
        "awaiting_code", "pairing", "pending", "qr", "awaiting_qr",
        "connecting" ->
            WhatsAppPairingState.AwaitingCode(code, qrOnly = code == null && qr != null)
        "not_connected", "disconnected", "logged_out", "closed", "none" ->
            WhatsAppPairingState.NotConnected
        // No state field but a code came back: pairing clearly started.
        null -> when {
            code != null || qr != null ->
                WhatsAppPairingState.AwaitingCode(code, qrOnly = code == null)
            json["connected"] == true -> WhatsAppPairingState.Connected(label)
            json["connected"] == false -> WhatsAppPairingState.NotConnected
            else -> WhatsAppPairingState.Failed(
                "The server reply did not say whether WhatsApp is connected.",
            )
        }
        else -> WhatsAppPairingState.Failed(
            "The server sent an unknown WhatsApp state.",
        )
    }
}

/** One-line honest status for the Connectors card / Channels row. Pure. */
internal fun whatsAppPairingStatusLine(state: WhatsAppPairingState): String =
    when (state) {
        is WhatsAppPairingState.Connected ->
            "✓ Connected" + (state.label?.let { " (+$it)" } ?: "") +
                " — paired on the server"
        is WhatsAppPairingState.AwaitingCode ->
            "Pairing started — enter the code in WhatsApp to finish"
        is WhatsAppPairingState.ServerUnavailable ->
            "Not connected — server pairing is not set up yet; " +
                "tap Connect WhatsApp for the wa.me shortcut"
        is WhatsAppPairingState.Failed ->
            "Not connected — ${state.message}"
        WhatsAppPairingState.NotConnected ->
            "Not connected — tap Connect WhatsApp to pair"
    }

/**
 * Slice I: polling must ride THROUGH a transient NotConnected —
 * while a pairing code is being entered the server can report
 * not_connected before the linked session opens, and stopping
 * there stranded a pairing that completed seconds later. Only a
 * confirmed Connected (or a missing endpoint) ends the poll;
 * NotConnected/AwaitingCode/Failed keep waiting until timeout.
 * Pure; unit-tested.
 */
internal fun whatsAppPollTerminal(state: WhatsAppPairingState): Boolean =
    state is WhatsAppPairingState.Connected ||
        state is WhatsAppPairingState.ServerUnavailable

/**
 * Slice I: a pairing result may only be applied/saved when the
 * signed-in uid still matches the uid captured when the request
 * started — stamping the CURRENT uid at save time let the previous
 * account's Connected record land under the new account after a
 * mid-request switch. Pure; unit-tested.
 */
internal fun whatsAppUidMatches(capturedUid: String?, currentUid: String?): Boolean =
    capturedUid == currentUid

/** Slice I: start/disconnect mutate a per-account server session. */
internal fun whatsAppSignInRequired(uid: String?): Boolean = uid.isNullOrBlank()

/** Current Firebase uid, or null when signed out/unavailable. */
internal fun whatsAppCurrentUid(): String? = runCatching {
    FirebaseAuth.getInstance().currentUser?.uid
}.getOrNull()?.takeIf { it.isNotBlank() }

/**
 * Per-account prefs slot (slice I): each uid keeps its own
 * confirmed record, so a status check under another account (or
 * signed out) can never overwrite/erase this account's record.
 * Pure; unit-tested.
 */
internal fun whatsAppPairingSlotKey(base: String, uid: String?): String =
    base + ":" + (uid?.takeIf { it.isNotBlank() } ?: "signed-out")

/**
 * Last server-confirmed state, persisted so the Channels row and the
 * Connectors card can show it without a network call. Only
 * Connected / NotConnected / ServerUnavailable are stored; a pairing
 * code is short-lived and is NEVER persisted.
 */
class WhatsAppPairingStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    internal fun currentUid(): String? = whatsAppCurrentUid()

    fun load(): WhatsAppPairingState {
        // The pairing belongs to the account that confirmed it:
        // after a sign-out / account switch the previous account's
        // "Connected (+phone)" must not show for the new account
        // (same quarantine rule as ConnectorStore). Slice I: the
        // record lives in a per-uid slot, so another account's
        // checks cannot overwrite it and signing back restores it.
        val uid = currentUid()
        val slotState = prefs.getString(
            whatsAppPairingSlotKey(KEY_STATE, uid), null,
        )
        if (slotState != null) {
            return stateFromStored(
                slotState,
                prefs.getString(whatsAppPairingSlotKey(KEY_LABEL, uid), null),
            )
        }
        // Legacy single-slot record: honoured only when its uid
        // stamp matches the current uid exactly.
        if (prefs.getString(KEY_UID, null) != uid) {
            return WhatsAppPairingState.NotConnected
        }
        return stateFromStored(
            prefs.getString(KEY_STATE, null),
            prefs.getString(KEY_LABEL, null),
        )
    }

    private fun stateFromStored(
        stored: String?,
        label: String?,
    ): WhatsAppPairingState = when (stored) {
        "connected" -> WhatsAppPairingState.Connected(
            label?.takeIf { it.isNotBlank() },
        )
        "unavailable" -> WhatsAppPairingState.ServerUnavailable(
            "Server pairing is not set up yet",
        )
        else -> WhatsAppPairingState.NotConnected
    }

    /**
     * Persist a confirmed state for [expectedUid] (the uid captured
     * when the request started). Slice I: if the signed-in uid no
     * longer matches, nothing is saved — the result belongs to the
     * previous account and must not be stamped as this one's.
     * Returns whether the record was written.
     */
    fun save(state: WhatsAppPairingState, expectedUid: String?): Boolean {
        if (!whatsAppUidMatches(expectedUid, currentUid())) return false
        val editor = prefs.edit()
        val stateKey = whatsAppPairingSlotKey(KEY_STATE, expectedUid)
        val labelKey = whatsAppPairingSlotKey(KEY_LABEL, expectedUid)
        when (state) {
            is WhatsAppPairingState.Connected -> editor
                .putString(stateKey, "connected")
                .putString(labelKey, state.label)
            is WhatsAppPairingState.ServerUnavailable -> editor
                .putString(stateKey, "unavailable")
                .remove(labelKey)
            WhatsAppPairingState.NotConnected -> editor
                .putString(stateKey, "not_connected")
                .remove(labelKey)
            // Transient states never overwrite the confirmed record.
            is WhatsAppPairingState.AwaitingCode,
            is WhatsAppPairingState.Failed -> return false
        }
        // Migrated: a legacy record stamped for this same uid is
        // superseded by the per-uid slot. Another uid's legacy
        // record is left untouched for their return.
        if (prefs.getString(KEY_UID, null) == expectedUid) {
            editor.remove(KEY_STATE).remove(KEY_LABEL).remove(KEY_UID)
        }
        editor.putLong(
            whatsAppPairingSlotKey(KEY_CHECKED_AT, expectedUid),
            System.currentTimeMillis(),
        ).apply()
        return true
    }

    private companion object {
        const val PREFS_FILE = "whatsapp_pairing"
        const val KEY_STATE = "state"
        const val KEY_LABEL = "label"
        const val KEY_CHECKED_AT = "checked_at"
        const val KEY_UID = "uid"
    }
}

/**
 * Auth headers for one /api/whatsapp/… call, or null when the
 * call must not be made. The Firebase Bearer token is required
 * and must be header-safe (a whitespace/control-bearing value
 * would be header injection or an OkHttp exception echoing the
 * value). The pairing id is optional (Bearer-only fallback,
 * audit pass-2): absent/blank simply omits the header, while a
 * present-but-unsafe pairing still fails closed rather than
 * being silently dropped. Pure; unit-tested.
 */
internal fun whatsAppAuthHeaders(
    idToken: String?,
    pairingId: String?,
): Map<String, String>? {
    val token = idToken?.trim().orEmpty()
    val pairing = pairingId?.trim().orEmpty()
    fun headerSafe(value: String): Boolean =
        value.isNotEmpty() && value.length <= 8_192 &&
            value.none { it.code < 0x21 || it.code == 0x7F }
    if (!headerSafe(token) || token.length < 20 ||
        !token.all { it.isLetterOrDigit() || it in "._~+/=-" }
    ) {
        return null
    }
    if (pairing.isEmpty()) {
        return mapOf("Authorization" to "Bearer $token")
    }
    if (!headerSafe(pairing)) return null
    return mapOf(
        "Authorization" to "Bearer $token",
        SiteClient.PAIRING_HEADER to pairing,
    )
}

/**
 * Fresh Firebase ID token for the signed-in user, or null when
 * signed out / unavailable / the account switched while the
 * token was being fetched (a token for account B must never
 * ride with account A's pairing id). Never log the value.
 */
internal suspend fun whatsAppFirebaseIdToken(
    forceRefresh: Boolean = false,
): String? {
    val user = runCatching {
        FirebaseAuth.getInstance().currentUser
    }.getOrNull() ?: return null
    val uid = user.uid.takeIf { it.isNotBlank() } ?: return null
    val token = try {
        suspendCancellableCoroutine<String?> { cont ->
            user.getIdToken(forceRefresh)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result.token)
                }
                .addOnFailureListener { error ->
                    if (cont.isActive) cont.resumeWithException(error)
                }
                .addOnCanceledListener {
                    if (cont.isActive) cont.resume(null)
                }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
    if (whatsAppCurrentUid() != uid) return null
    return token?.takeIf { it.isNotBlank() }
}

/** Plain-words failure of an authed /api/whatsapp/… call. */
internal class WhatsAppServerException(message: String) :
    Exception(message)

/** One authed server reply: HTTP code + parsed JSON object. */
internal data class WhatsAppServerReply(
    val httpCode: Int,
    val json: Map<String, Any?>?,
)

/**
 * Shared authenticated transport for every /api/whatsapp/…
 * endpoint (pairing + chats/messages/send). Same origin
 * discipline as [SiteClient]; see [whatsAppAuthHeaders] for the
 * Bearer-required / pairing-optional rule. Throws [WhatsAppServerException]
 * with a plain-words message when the call must not / could
 * not be made; HTTP error replies are returned, not thrown, so
 * callers can map 404 (endpoint absent) / 401 / not-connected
 * honestly. [request]'s expectedUid is the account the call
 * was checked under; a switch before/mid-call discards the
 * reply (and, for a send, prevents it going out under the
 * wrong account at all).
 */
internal class WhatsAppAuthedClient(
    private val context: Context,
    baseUrl: String = SiteClient.DEFAULT_BASE_URL,
) {
    private val base: String = baseUrl.trim().trimEnd('/')

    init {
        require(Http.isAllowedUrl(base)) { "Site base URL must be https" }
        require('?' !in base && '#' !in base && base.none { it.isWhitespace() }) {
            "Site base URL must not contain a query or fragment"
        }
    }

    suspend fun request(
        method: String,
        path: String,
        jsonBody: String?,
        expectedUid: String? = null,
    ): WhatsAppServerReply {
        val uid = whatsAppCurrentUid()
        if (expectedUid != null && !whatsAppUidMatches(expectedUid, uid)) {
            // Checked as one account, signed in as another by
            // dispatch time: no network call under either —
            // the reply (or a send) would belong to an account
            // whose Connected record was never verified.
            throw WhatsAppServerException(
                "The signed-in account changed during the " +
                    "WhatsApp request, so its result was " +
                    "discarded. Try again.",
            )
        }
        if (whatsAppSignInRequired(uid)) {
            throw WhatsAppServerException(
                "Sign in first, then connect WhatsApp.",
            )
        }
        // Bearer-only fallback (audit pass-2): no pairing on this
        // device is NOT a local failure while signed in — the
        // Bearer token alone authenticates, as on /api/free.
        val pairingId = uid?.let {
            runCatching { SiteClient(context).pairingIdFor(it) }
                .getOrNull()
        }?.takeIf { it.isNotBlank() }
        var reply = requestOnce(method, path, jsonBody, pairingId, uid)
        if (reply.httpCode == 401) {
            // One retry, same account only: force-refreshed token
            // (cached near-expiry) AND pairing dropped (stale/
            // revoked pairing must not 401 every call forever).
            // A 401 means the server did not process the call,
            // so retrying a send cannot duplicate it.
            if (whatsAppCurrentUid() == uid) {
                reply = requestOnce(
                    method, path, jsonBody, null, uid,
                    forceRefreshToken = true,
                )
            }
        }
        if (whatsAppCurrentUid() != uid) {
            throw WhatsAppServerException(
                "The signed-in account changed during the " +
                    "WhatsApp request, so its result was " +
                    "discarded. Try again.",
            )
        }
        return reply
    }

    private suspend fun requestOnce(
        method: String,
        path: String,
        jsonBody: String?,
        pairingId: String?,
        uid: String?,
        forceRefreshToken: Boolean = false,
    ): WhatsAppServerReply {
        val headers = whatsAppAuthHeaders(
            whatsAppFirebaseIdToken(forceRefreshToken),
            pairingId,
        ) ?: throw WhatsAppServerException(
            "Sign in first, then connect WhatsApp.",
        )
        if (whatsAppCurrentUid() != uid) {
            throw WhatsAppServerException(
                "The signed-in account changed during the " +
                    "WhatsApp request, so its result was " +
                    "discarded. Try again.",
            )
        }
        return withContext(Dispatchers.IO) {
            val builder = Request.Builder()
                .url(base + path)
                .header("Accept", "application/json")
            for ((name, value) in headers) builder.header(name, value)
            if (method == "POST") {
                builder.post(
                    (jsonBody ?: "{}").toRequestBody(JSON_MEDIA_TYPE),
                )
            }
            try {
                Http.standard.newCall(builder.build()).execute()
                    .use { resp ->
                        // Capped read, same guard as SiteClient.
                        val text = runCatching {
                            resp.peekBody(MAX_JSON_BYTES).string()
                        }.getOrNull().orEmpty()
                        WhatsAppServerReply(
                            resp.code,
                            Json.parseObjectOrNull(text),
                        )
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                throw WhatsAppServerException(
                    "Could not reach the server — check the " +
                        "internet and try again.",
                )
            } catch (e: WhatsAppServerException) {
                throw e
            } catch (e: Exception) {
                // A malformed reply/URL must surface as a plain
                // failure, never crash the caller's coroutine.
                // (No exception text: it can echo header values.)
                throw WhatsAppServerException(
                    "Could not reach WhatsApp on the server — " +
                        "please try again.",
                )
            }
        }
    }

    private companion object {
        val JSON_MEDIA_TYPE =
            "application/json; charset=utf-8".toMediaType()
        const val MAX_JSON_BYTES = 512L * 1024
    }
}

/**
 * Pairing-endpoint client. Every call carries the Firebase
 * Bearer token (plus the site pairing header when present) via
 * [WhatsAppAuthedClient] — status included: pairing state is
 * per-account, so a
 * signed-out status probe would be meaningless (and must never
 * read another account's session).
 */
class WhatsAppPairingClient(
    context: Context,
    baseUrl: String = SiteClient.DEFAULT_BASE_URL,
) {
    private val client = WhatsAppAuthedClient(context, baseUrl)

    suspend fun status(): WhatsAppPairingState =
        call("GET", "/api/whatsapp/pairing/status", null)

    suspend fun start(phoneDigits: String): WhatsAppPairingState {
        // Slice I: pairing is a per-account server session —
        // starting it signed out would pair into an anonymous/
        // shared server slot. Sign-in is required, no network call.
        if (whatsAppSignInRequired(whatsAppCurrentUid())) {
            return WhatsAppPairingState.Failed(
                "Sign in first, then connect WhatsApp.",
            )
        }
        // Direct callers get the same validation as the dialog: an
        // unnormalised/oversized string must never reach the server
        // as a "phone".
        if (phoneDigits.isEmpty() ||
            normalizeWhatsAppPhone(phoneDigits) != phoneDigits
        ) {
            return WhatsAppPairingState.Failed(
                "Enter your WhatsApp number with country code " +
                    "(not starting with 01).",
            )
        }
        return call(
            "POST",
            "/api/whatsapp/pairing/start",
            Json.stringify(mapOf("phone" to phoneDigits)),
        )
    }

    suspend fun disconnect(): WhatsAppPairingState {
        // Slice I: same as start — a signed-out disconnect must
        // never reach the server, where it could tear down a
        // session that is not this (anonymous) caller's.
        if (whatsAppSignInRequired(whatsAppCurrentUid())) {
            return WhatsAppPairingState.Failed(
                "Sign in first, then disconnect WhatsApp.",
            )
        }
        return call(
            "POST", "/api/whatsapp/pairing/disconnect", "{}",
        )
    }

    private suspend fun call(
        method: String,
        path: String,
        jsonBody: String?,
    ): WhatsAppPairingState = try {
        val reply = client.request(method, path, jsonBody)
        parseWhatsAppPairingResponse(reply.httpCode, reply.json)
    } catch (e: CancellationException) {
        throw e
    } catch (e: WhatsAppServerException) {
        WhatsAppPairingState.Failed(
            e.message ?: "Could not check WhatsApp pairing.",
        )
    }
}

private fun waDp(context: Context, value: Int): Int =
    (value * context.resources.displayMetrics.density).toInt()

private fun openWhatsAppUrl(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (e: RuntimeException) {
        // ActivityNotFoundException, plus AndroidRuntimeException
        // when called from a non-Activity context.
        Toast.makeText(
            context,
            "WhatsApp is not installed on this phone.",
            Toast.LENGTH_LONG,
        ).show()
    }
}

/**
 * The one-click connect dialog, shared by the Channels row and the
 * Connectors card. Opens by checking the server state; the Connect
 * button starts pairing and polls until the server confirms. When
 * the server has no pairing endpoint, it says so plainly and offers
 * the wa.me hand-off — the state stays NOT connected.
 *
 * [onSendMessage] opens the existing wa.me share dialog (Connectors
 * card); null hides that button (Channels row).
 * [onStateChanged] fires on the main thread after every
 * server-confirmed state so the host can refresh its row/card.
 */
fun showWhatsAppPairingDialog(
    context: Context,
    scope: CoroutineScope,
    onSendMessage: (() -> Unit)? = null,
    onStateChanged: () -> Unit = {},
) {
    val store = WhatsAppPairingStore(context)
    val client = WhatsAppPairingClient(context)
    var state: WhatsAppPairingState = store.load()
    var busy = false
    var pollJob: Job? = null

    val statusText = TextView(context).apply { textSize = 14f }
    val codeText = TextView(context).apply {
        textSize = 30f
        setTypeface(typeface, Typeface.BOLD)
        visibility = View.GONE
        setPadding(0, waDp(context, 8), 0, waDp(context, 4))
    }
    val phoneInput = EditText(context).apply {
        hint = "Your WhatsApp number with country code (e.g. +8801…)"
        inputType = InputType.TYPE_CLASS_PHONE
        setSingleLine(true)
    }
    val connectButton = AppCompatButton(context).apply {
        text = "Connect WhatsApp"
        minHeight = waDp(context, 48)
    }
    val openButton = AppCompatButton(context).apply {
        text = "Open WhatsApp (wa.me)"
        minHeight = waDp(context, 48)
    }
    val sendButton = AppCompatButton(context).apply {
        text = "Send a message via WhatsApp"
        minHeight = waDp(context, 48)
        visibility = if (onSendMessage == null) View.GONE else View.VISIBLE
    }
    val disconnectButton = AppCompatButton(context).apply {
        text = "Disconnect"
        minHeight = waDp(context, 48)
        visibility = View.GONE
    }
    val container = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(waDp(context, 20), waDp(context, 8), waDp(context, 20), 0)
        addView(statusText)
        addView(codeText)
        addView(phoneInput)
        addView(connectButton)
        addView(openButton)
        addView(sendButton)
        addView(disconnectButton)
    }

    fun render() {
        val connected = state is WhatsAppPairingState.Connected
        val awaiting = state as? WhatsAppPairingState.AwaitingCode
        statusText.text = when {
            busy && state is WhatsAppPairingState.NotConnected ->
                "Checking the server… (it may take a while to wake up)"
            busy && awaiting == null && !connected ->
                "Working… (the server may take a while to wake up)"
            connected -> whatsAppPairingStatusLine(state) +
                "\nWhatsApp is paired on the server as a linked device."
            awaiting != null && awaiting.code != null ->
                "In WhatsApp: Settings → Linked devices → Link a device → " +
                    "Link with phone number instead, then enter this code:"
            awaiting != null && awaiting.qrOnly ->
                "The server sent a QR code only. This phone cannot scan " +
                    "its own screen — pairing needs the phone-number code. " +
                    "Not connected yet."
            awaiting != null ->
                "Pairing started on the server — waiting for WhatsApp…"
            state is WhatsAppPairingState.ServerUnavailable ->
                "Not connected. One-click pairing needs a WhatsApp " +
                    "session on the server, and that is not set up yet — " +
                    "so the agent cannot receive WhatsApp messages.\n\n" +
                    "What works now: open WhatsApp below and send " +
                    "yourself. Once server pairing is set up, this same " +
                    "Connect button will pair with a code."
            state is WhatsAppPairingState.Failed ->
                whatsAppPairingStatusLine(state)
            else ->
                "Not connected. Tap Connect WhatsApp: the server will " +
                    "give a pairing code to enter in WhatsApp " +
                    "(Linked devices → Link with phone number)."
        }
        codeText.visibility =
            if (awaiting?.code != null) View.VISIBLE else View.GONE
        codeText.text = awaiting?.code.orEmpty()
        phoneInput.visibility = if (connected) View.GONE else View.VISIBLE
        connectButton.visibility = if (connected) View.GONE else View.VISIBLE
        connectButton.isEnabled = !busy
        connectButton.text = when {
            busy && awaiting != null -> "Waiting for pairing…"
            busy -> "Please wait…"
            awaiting != null -> "Get a new code"
            state is WhatsAppPairingState.ServerUnavailable -> "Try connect again"
            else -> "Connect WhatsApp"
        }
        disconnectButton.visibility = if (connected) View.VISIBLE else View.GONE
        disconnectButton.isEnabled = !busy
        // Open/send stay enabled while pairing polls: entering the
        // code requires opening WhatsApp, which is exactly when
        // busy=true for up to three minutes.
        openButton.isEnabled = true
        sendButton.isEnabled = true
    }

    // Slice I: [expectedUid] is captured when the request started.
    // A result arriving after an account switch is discarded and
    // the new account's own stored state is shown instead.
    fun applyState(
        next: WhatsAppPairingState,
        expectedUid: String?,
    ): Boolean {
        if (!whatsAppUidMatches(expectedUid, store.currentUid())) {
            state = store.load()
            busy = false
            onStateChanged()
            render()
            return false
        }
        state = next
        store.save(next, expectedUid)
        onStateChanged()
        render()
        return true
    }

    fun pollUntilConnected(dialog: AlertDialog) {
        val expectedUid = store.currentUid()
        pollJob?.cancel()
        pollJob = scope.launch {
            // Pairing codes live a few minutes; poll ~3 minutes max.
            repeat(36) {
                delay(5_000)
                if (!isActive || !dialog.isShowing) return@launch
                val next = client.status()
                if (!dialog.isShowing) return@launch
                if (!whatsAppUidMatches(expectedUid, store.currentUid())) {
                    // Account switched mid-poll: stop; the new
                    // account must not inherit this pairing result.
                    applyState(next, expectedUid)
                    return@launch
                }
                when {
                    whatsAppPollTerminal(next) -> {
                        busy = false
                        applyState(next, expectedUid)
                        return@launch
                    }
                    next is WhatsAppPairingState.AwaitingCode -> {
                        // Server rotated the code: show the fresh
                        // one, not the stale first code.
                        if (next.code != null &&
                            next != state
                        ) {
                            applyState(next, expectedUid)
                        }
                    }
                    // Slice I: NotConnected (pairing not open yet)
                    // and transient failures keep polling, code
                    // stays on screen, until the timeout below.
                    else -> Unit
                }
            }
            if (dialog.isShowing) {
                busy = false
                applyState(
                    WhatsAppPairingState.Failed(
                        "Pairing did not finish in time — tap Connect " +
                            "WhatsApp to get a fresh code.",
                    ),
                    expectedUid,
                )
            }
        }
    }

    val dialog = AlertDialog.Builder(context)
        .setTitle("WhatsApp")
        .setView(container)
        .setNegativeButton("Close", null)
        .create()
    dialog.setOnDismissListener { pollJob?.cancel() }

    connectButton.setOnClickListener {
        if (busy) return@setOnClickListener
        val phone = normalizeWhatsAppPhone(phoneInput.text?.toString())
        if (phone.isNullOrEmpty()) {
            Toast.makeText(
                context,
                "Enter your WhatsApp number with country code " +
                    "(not starting with 01).",
                Toast.LENGTH_LONG,
            ).show()
            return@setOnClickListener
        }
        busy = true
        render()
        val expectedUid = store.currentUid()
        scope.launch {
            val next = client.start(phone)
            if (!dialog.isShowing) return@launch
            when (next) {
                is WhatsAppPairingState.AwaitingCode -> {
                    if (!applyState(next, expectedUid)) return@launch
                    // Code stays visible while polling; busy only
                    // blocks a second start.
                    pollUntilConnected(dialog)
                }
                else -> {
                    busy = false
                    applyState(next, expectedUid)
                }
            }
        }
    }
    disconnectButton.setOnClickListener {
        if (busy) return@setOnClickListener
        busy = true
        render()
        val expectedUid = store.currentUid()
        scope.launch {
            val next = client.disconnect()
            if (!dialog.isShowing) return@launch
            busy = false
            // Only a server-confirmed NotConnected clears the
            // record. A disconnect reply that still says Connected
            // (or AwaitingCode) means the session is still live —
            // clearing it locally would lie about the pairing.
            when (next) {
                WhatsAppPairingState.NotConnected ->
                    applyState(WhatsAppPairingState.NotConnected, expectedUid)
                is WhatsAppPairingState.Connected,
                is WhatsAppPairingState.AwaitingCode -> {
                    if (!applyState(next, expectedUid)) return@launch
                    Toast.makeText(
                        context,
                        "WhatsApp is still connected on the server — " +
                            "disconnect did not finish.",
                        Toast.LENGTH_LONG,
                    ).show()
                    if (next is WhatsAppPairingState.AwaitingCode) {
                        busy = true
                        render()
                        pollUntilConnected(dialog)
                    }
                }
                is WhatsAppPairingState.Failed -> {
                    applyState(state, expectedUid)
                    Toast.makeText(context, next.message, Toast.LENGTH_LONG).show()
                }
                is WhatsAppPairingState.ServerUnavailable ->
                    applyState(state, expectedUid)
            }
        }
    }
    openButton.setOnClickListener {
        val phone = normalizeWhatsAppPhone(phoneInput.text?.toString())
        val url = whatsAppShareUrl(
            phoneInput.text?.toString(),
            if (phone.isNullOrEmpty()) "Hello" else "",
        )
        if (url == null) {
            Toast.makeText(
                context,
                "Invalid number — enter it with country code " +
                    "(not starting with 01), or leave it blank.",
                Toast.LENGTH_LONG,
            ).show()
        } else {
            openWhatsAppUrl(context, url)
        }
    }
    sendButton.setOnClickListener {
        dialog.dismiss()
        onSendMessage?.invoke()
    }

    render()
    val activity = context as? Activity
    if (activity?.isFinishing == true || activity?.isDestroyed == true) return
    dialog.show()

    // Fresh server truth on open (also wakes the Render instance).
    // A stored Connected is re-verified, never trusted forever.
    busy = true
    render()
    val initialUid = store.currentUid()
    scope.launch {
        val next = client.status()
        if (!dialog.isShowing) return@launch
        // A transient failure must not erase a confirmed connection
        // from the screen; everything else replaces it.
        if (next is WhatsAppPairingState.Failed &&
            state is WhatsAppPairingState.Connected
        ) {
            busy = false
            render()
        } else {
            if (!applyState(next, initialUid)) return@launch
            if (next is WhatsAppPairingState.AwaitingCode) {
                // Pairing was already in progress (started in an
                // earlier dialog): keep polling or the code screen
                // would never advance to Connected.
                busy = true
                render()
                pollUntilConnected(dialog)
            } else {
                busy = false
                render()
            }
        }
    }
}
