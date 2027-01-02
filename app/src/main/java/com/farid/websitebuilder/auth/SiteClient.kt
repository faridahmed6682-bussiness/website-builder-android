package com.farid.websitebuilder.auth

import android.content.Context
import android.content.SharedPreferences
import com.farid.websitebuilder.keys.MemoryPrefs
import com.farid.websitebuilder.keys.encryptedPrefs
import com.farid.websitebuilder.keys.encryptedPrefsAcknowledgeReset
import com.farid.websitebuilder.keys.encryptedPrefsIsMemoryOnly
import com.farid.websitebuilder.keys.encryptedPrefsWasReset
import com.google.firebase.auth.FirebaseAuth
import com.farid.websitebuilder.net.Http
import com.farid.websitebuilder.net.readSseEvents
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Identity the site reports after `POST /api/google/signin`. */
data class SiteIdentity(
    val uid: String?,
    val email: String?,
    val name: String?,
    val picture: String?,
    /**
     * "admin" or "user", decided server-side from the verified token.
     * Display only: NEVER gate a feature on this client-held value —
     * the server decides on every call (audit L11).
     */
    val role: String?,
    /** True when this device now holds a stored pairing id. */
    val pairingStored: Boolean,
)

/** Answer of `GET /api/auth/me`: this device's own pairing + owner state. */
data class SiteMe(
    val pairingId: String?,
    /** Display only; never gate features on it client-side (L11). */
    val isOwner: Boolean,
)

/** Outcome of binding the stored pairing to an account (M1/M2). */
enum class PairingScopeResult {
    /** Pairing belongs to (or was claimed by) this account. */
    BOUND,

    /** Pairing belonged to another account and was forgotten. */
    CLEARED_MISMATCH,

    /** Storage commit failed; pairing must not be presented. */
    FAILED,
}

/** One chat message in the site's orchestrated-chat shape. */
data class SiteChatMessage(
    /** "user" or "model" (the site also accepts its stored {role, text}). */
    val role: String,
    val text: String,
)

/**
 * Request for `POST /api/gemini/chat`. Field names mirror the server's
 * parseOrchestratedChatRequest; unknown fields are dropped server-side,
 * so only send what is set. API keys are deliberately NOT a field: the
 * site loads the signed-in user's own key pool server-side.
 */
data class SiteChatRequest(
    val messages: List<SiteChatMessage>,
    val sessionId: String? = null,
    val mode: String? = null,
    val selectedModel: String? = null,
    val preferredProvider: String? = null,
    val multiAgent: Boolean? = null,
    val developerPersona: String? = null,
    val customSystemInstruction: String? = null,
    /** Base64 image attachment (client downscales first, like the website). */
    val imageBase64: String? = null,
    val imageMime: String? = null,
)

/** One event from the site chat SSE stream (`data: {json}` frames). */
sealed interface SiteChatEvent {
    data class TurnStarted(val turnId: String?, val sessionId: String?, val status: String?) :
        SiteChatEvent

    /** Committed assistant text so far (replace, do not append). */
    data class Text(val text: String) : SiteChatEvent

    /** Human-readable progress line. */
    data class Action(val action: String) : SiteChatEvent

    data class ActionStep(
        val id: String?,
        val kind: String?,
        val label: String?,
        val detail: String?,
        /** "running", "done" or "error". */
        val status: String?,
        val toolName: String?,
        val filePath: String?,
    ) : SiteChatEvent

    data class AgentStatus(val agent: String?, val status: String?, val detail: String?) :
        SiteChatEvent

    data class FileModified(val filePath: String?, val action: String?) : SiteChatEvent

    data class PreviewReady(val url: String?) : SiteChatEvent

    data class Image(val imageUrl: String?) : SiteChatEvent

    data class KeyActive(val keyName: String?, val model: String?, val provider: String?) :
        SiteChatEvent

    /** The turn paused to ask the user; [rawJson] carries the questions. */
    data class AskQuestion(val questionId: String?, val rawJson: String) : SiteChatEvent

    /** Token/request usage summary; shape evolves, so raw JSON is kept. */
    data class Usage(val rawJson: String) : SiteChatEvent

    /** Terminal success. [fullText] is the final assistant text when sent. */
    data class Done(val fullText: String?, val rawJson: String) : SiteChatEvent

    /** Terminal failure reported by the server inside the stream. */
    data class Error(
        val message: String,
        val isAuthError: Boolean = false,
        val isExhausted: Boolean = false,
    ) : SiteChatEvent

    /** Any event type this build does not model yet — never dropped. */
    data class Unknown(val type: String?, val rawJson: String) : SiteChatEvent
}

/** Site call failure. [statusCode] is null for transport failures. */
class SiteException(
    val statusCode: Int?,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Client for the deployed website-builder site (same backend as the
 * website). Responsibilities of this slice only: Google sign-in handoff,
 * pairing-id storage, auth/me, and the orchestrated chat SSE stream.
 *
 * Pairing: the site identifies a device/browser by a 32-hex pairing id.
 * Browsers carry it in the HttpOnly `nexus_pair_id` cookie; this app has
 * no cookie jar, so it stores the id in Keystore-backed
 * [EncryptedSharedPreferences] and presents it as the `x-nexus-pairing`
 * header (the server accepts the header as equivalent to the cookie).
 * The id is minted by the site during `POST /api/google/signin` and
 * delivered in the `Set-Cookie` response header (the JSON body does not
 * carry it), so [signIn] captures it from there. The id is a slot
 * selector, not a credential, but it is still never logged or displayed.
 *
 * Render free tier sleeps after idle: the first call can take ~30-60 s
 * while the instance wakes. Timeouts come from [Http] (120 s standard),
 * which covers the wake; the UI should show a "server waking" state
 * rather than treating a slow first response as a failure.
 */
class SiteClient internal constructor(
    private val prefsProvider: () -> SharedPreferences,
    private val currentUidProvider: () -> String?,
    baseUrl: String = DEFAULT_BASE_URL,
    /**
     * Fresh Firebase ID token for Bearer-authenticated bridge calls
     * (MCP). Null provider / null token = those calls fail closed;
     * the pairing-only calls never consult it. Never logged.
     */
    private val idTokenProvider: suspend () -> String? = { null },
    /** HTTP client seam (tests inject a fake transport). */
    private val httpClient: okhttp3.OkHttpClient = Http.standard,
) {

    /**
     * One MCP tool declaration in the site S3 shape (raw,
     * untrusted): a Gemini FunctionDeclaration — namespaced [name]
     * (`mcp_<server>_<tool>`, server/tool parts sanitised by the
     * site), optional [description], and [schemaJson] from
     * `parametersJsonSchema`. There are NO server/tool fields on
     * the wire; chat/McpBridge reverse-maps [name] through its
     * local classification allowlist, fail-closed.
     */
    data class McpDeclaration(
        val name: String,
        val description: String?,
        /** JSON Schema object text, or null when the site sent none. */
        val schemaJson: String?,
    )

    /**
     * One pending MCP control request awaiting the owner's
     * approve/deny on the site backend (GET
     * /api/mcp/control/pending). [preview] is server text for
     * display only, capped at parse time; [expiresAt] is the
     * server's expiry stamp verbatim (ISO text or epoch), or
     * null when the server sent none. Approving is always an
     * explicit user tap — nothing here auto-decides.
     */
    data class McpControlRequest(
        val requestId: String,
        val name: String,
        val preview: String,
        val expiresAt: String?,
    )

    /** One file shipped to the worker build verify. */
    data class WorkerVerifyFile(val path: String, val contentB64: String)

    /** Worker build verdict; [detail] is capped build output. */
    data class WorkerVerifyOutcome(val ok: Boolean, val detail: String)

    /** MCP bridge failure with a showable, value-free message. */
    class SiteMcpException(message: String, cause: Throwable? = null) :
        IOException(message, cause)
    constructor(
        context: Context,
        baseUrl: String = DEFAULT_BASE_URL,
    ) : this(
        { sharedPairingPrefs(context.applicationContext) },
        {
            kotlin.runCatching {
                FirebaseAuth.getInstance().currentUser?.uid
            }
                .getOrNull()?.takeIf { it.isNotBlank() }
        },
        baseUrl,
        idTokenProvider = { firebaseIdToken() },
    )

    private val base: String = baseUrl.trim().trimEnd('/')

    init {
        // signIn() sends the Firebase ID token and every call sends the
        // pairing id: the destination must be https (loopback http only
        // for a local dev server). Audit A5. A query/fragment in the
        // base would corrupt every `base + path` URL (audit L8).
        require(Http.isAllowedUrl(base)) { "Site base URL must be https" }
        require('?' !in base && '#' !in base && base.none { it.isWhitespace() }) {
            "Site base URL must not contain a query or fragment"
        }
    }

    // Process-wide cached instance (see companion): several SiteClient
    // instances creating EncryptedSharedPreferences for the same file
    // concurrently races its keyset initialisation. Resolved per
    // access so a recovered ESP replaces a broken fallback (M6).
    private val pairingPrefs: SharedPreferences
        get() = prefsProvider()

    // Active-chat state lives in the companion (audit L9): several
    // SiteClient instances exist, and per-instance single-flight let
    // two instances stream concurrently while cancelActiveChat on
    // the wrong instance no-opped.

    /** True when a pairing id from a previous sign-in is stored. */
    val hasPairing: Boolean get() = pairingId() != null

    /** True when a pairing bound to [uid] (or legacy unbound) exists. */
    fun hasPairingFor(uid: String): Boolean = pairingIdFor(uid) != null

    /**
     * True when a persisted session for [uid] has no usable stored
     * pairing (never minted, cleared on account mismatch, storage
     * reset, or scoping failed/blocked) and the caller should
     * restore it via the site sign-in handoff. False when a pairing
     * for [uid] (or a legacy unbound one scoping will claim) is
     * already stored, so app start makes no extra site call.
     * Reads encrypted prefs: call off the main thread.
     */
    fun needsPairingRestore(uid: String): Boolean =
        uid.isNotBlank() && !hasPairingFor(uid)

    /** True when pairing storage had to be reset (audit M3). */
    val pairingStorageWasReset: Boolean
        get() = encryptedPrefsWasReset(PAIRING_PREFS_FILE)

    /**
     * True when the pairing would vanish on process death (M3).
     * Resolves the prefs first so a due ESP recovery retry runs
     * (pass-5 M8); call off the main thread.
     */
    val pairingStorageIsMemoryOnly: Boolean
        get() = pairingPrefs is MemoryPrefs ||
            encryptedPrefsIsMemoryOnly(PAIRING_PREFS_FILE)

    /**
     * The reset warning was shown (pass-5 M2/M8): stop re-noticing
     * it on every scope. Recovery also clears the flag by itself.
     */
    fun acknowledgePairingStorageReset() =
        encryptedPrefsAcknowledgeReset(PAIRING_PREFS_FILE)

    /** Signed-in Firebase uid, or null. The ONLY uid trusted here. */
    private fun currentUid(): String? = currentUidProvider()

    /**
     * Stored pairing id, or null. For header presentation and auth/me
     * comparison only — never log or display it. Prefer
     * [pairingIdFor] when the signed-in uid is known.
     */
    fun pairingId(): String? = pairingIdResult().getOrNull()

    /**
     * Pairing read distinguishing FAILURE from absence (audit H2):
     * a decrypt throw reading as "no pairing / legacy unbound" let
     * the next account claim the previous account's pairing.
     */
    private fun pairingIdResult(): Result<String?> =
        runCatching { pairingPrefs.getString(KEY_PAIRING_ID, null) }
            .map { it?.takeIf { id -> PAIRING_ID_RE.matches(id) } }

    /** Account uid the stored pairing is bound to, or null (legacy). */
    fun pairingOwnerUid(): String? = pairingOwnerResult().getOrNull()

    private fun pairingOwnerResult(): Result<String?> =
        runCatching { pairingPrefs.getString(KEY_PAIRING_OWNER, null) }
            .map { it?.takeIf { uid -> uid.isNotBlank() } }

    /**
     * Pairing id only if it belongs to [uid]. A legacy pairing with
     * no recorded owner is treated as belonging to the first account
     * that claims it (it was minted on this device before scoping).
     */
    fun pairingIdFor(uid: String): String? {
        // Fail closed (H2/M1): unreadable owner, or a pairing whose
        // scoping FAILED for this uid, is never presented.
        if (pairingBlockedForUid == uid) return null
        val owner = pairingOwnerResult().getOrElse { return null }
        return if (owner == null || owner == uid) pairingId() else null
    }

    /**
     * If the stored pairing belongs to a different account than
     * [uid], forget it (committed). A legacy unbound pairing is
     * claimed by [uid] (entered/minted on this device before
     * scoping; documented claim, audit M1). Call on every sign-in /
     * app start with a persisted session. AuthManager passes only
     * the FirebaseAuth uid; commit failures are reported, never
     * swallowed (audit M1).
     */
    fun clearPairingIfOwnerMismatch(uid: String): PairingScopeResult =
        synchronized(pairingLock) {
            // Audit H2: claim only on a SUCCESSFUL owner read. A throw
            // reading as null ("legacy unbound") stamped the new uid
            // over the previous account's pairing.
            val owner = pairingOwnerResult().getOrElse {
                pairingBlockedForUid = uid
                return PairingScopeResult.FAILED
            }
            val result = when {
                owner == null -> {
                    val id = pairingIdResult().getOrElse {
                        pairingBlockedForUid = uid
                        return PairingScopeResult.FAILED
                    }
                    if (id == null) {
                        PairingScopeResult.BOUND
                    } else {
                        val ok = runCatching {
                            pairingPrefs.edit()
                                .putString(KEY_PAIRING_OWNER, uid)
                                .commit()
                        }.getOrDefault(false)
                        if (ok) {
                            PairingScopeResult.BOUND
                        } else {
                            PairingScopeResult.FAILED
                        }
                    }
                }
                owner != uid ->
                    if (clearPairingLocked()) {
                        PairingScopeResult.CLEARED_MISMATCH
                    } else {
                        PairingScopeResult.FAILED
                    }
                else -> PairingScopeResult.BOUND
            }
            // Audit M1/M3: a failed scope blocks presentation for this
            // uid until a scope succeeds — a failed legacy claim must
            // not present via the owner==null path.
            pairingBlockedForUid =
                if (result == PairingScopeResult.FAILED) uid else null
            result
        }

    /**
     * Forget the pairing (sign-out). Committed synchronously (audit
     * M4): process death right after sign-out must not resurrect it.
     * Returns commit success. The site keeps its own records.
     */
    fun clearPairing(): Boolean = synchronized(pairingLock) {
        clearPairingLocked()
    }

    /**
     * Forget the pairing only if it belongs to [expectedUid] (or is
     * legacy-unbound) — pass-5 M3: a late sign-out cleanup must not
     * clear a NEWER account's pairing that was stored while the old
     * sign-out was still awaiting push-unregister. Returns true
     * when no pairing for another account was harmed (cleared, or
     * kept because it is someone else's).
     */
    fun clearPairingIfOwner(expectedUid: String?): Boolean =
        synchronized(pairingLock) {
            val owner = pairingOwnerResult().getOrElse { return false }
            if (owner != null && owner != expectedUid) {
                true // newer account's pairing: leave it alone
            } else {
                clearPairingLocked()
            }
        }

    private fun clearPairingLocked(): Boolean {
        val ok = runCatching {
            pairingPrefs.edit()
                .remove(KEY_PAIRING_ID)
                .remove(KEY_PAIRING_OWNER)
                .commit()
        }.getOrDefault(false)
        if (ok) pairingBlockedForUid = null
        return ok
    }

    private fun storePairingId(id: String, ownerUid: String): Boolean =
        synchronized(pairingLock) {
            if (!PAIRING_ID_RE.matches(id) || ownerUid.isBlank()) {
                return false
            }
            // Owner stamp always written atomically with the id
            // (audits M2/M3): an unbound pairing anyone can claim is
            // never stored.
            val ok = runCatching {
                pairingPrefs.edit()
                    .putString(KEY_PAIRING_ID, id)
                    .putString(KEY_PAIRING_OWNER, ownerUid)
                    .commit()
            }.getOrDefault(false)
            if (ok && pairingBlockedForUid == ownerUid) {
                pairingBlockedForUid = null
            }
            ok
        }

    /**
     * Hand the Firebase ID token to the site: `POST /api/google/signin`
     * with the token in the JSON body (`idToken`) ONLY — sending it
     * also as an Authorization header doubled the server-log surface
     * (audit L5); the body is what the server verifies. A stored
     * pairing is presented so an existing pairing (and its owner
     * state / slots) is kept, but only when it belongs to
     * [expectedUid]: a previous account's pairing is cleared first
     * and never presented (audit M2). The response `Set-Cookie`
     * pairing id is captured, stored encrypted, and bound to the
     * identity uid the server verified.
     */
    suspend fun signIn(idToken: String, expectedUid: String? = null): SiteIdentity =
        withContext(Dispatchers.IO) {
            // Audit M3: a pairing is only ever stored bound to a
            // known uid. Signed out (or an account switch that left
            // no current user) fails instead of storing an unbound
            // pairing the next account would claim.
            val expected = expectedUid?.takeIf { it.isNotBlank() }
                ?: currentUid()
                ?: throw SiteException(
                    null,
                    "Not signed in — cannot link this device to the site.",
                )
            // Serialized (M3): concurrent sign-ins / a sign-in racing
            // sign-out's clear resolve in order, never interleaved.
            // Pass-5 L6: the lock is held across the network call
            // (up to the 120 s Http timeout, Render wake included),
            // so a second sign-in QUEUES behind a hung first instead
            // of racing it — deliberate: both then complete in order
            // and the pairing ends bound to the latest verified uid.
            // Sign-out is NOT blocked by this lock (it takes only
            // pairingLock via clearPairingIfOwner), which is the
            // right asymmetry: leaving must never wait on a hung
            // sign-in.
            synchronized(signInLock) {
                if (currentUid() != expected) {
                    throw SiteException(
                        null,
                        "The signed-in account changed — sign in again.",
                    )
                }
                val scope = clearPairingIfOwnerMismatch(expected)
                if (scope == PairingScopeResult.FAILED) {
                    throw SiteException(
                        null,
                        "The stored site link could not be checked for " +
                            "this account.",
                    )
                }
                val body = SiteJson.stringify(mapOf("idToken" to idToken))
                val request = requestBuilder("/api/google/signin", expected)
                    .post(body.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                executeJson(request) { response, json ->
                    val uid = json["uid"] as? String
                    if (uid == null || uid != expected) {
                        // Server verified a different (or no) account
                        // than the one signed in locally (M3): keep no
                        // pairing from it and FAIL loudly instead of
                        // returning a masked success. Pass-5 L6: clear
                        // only a pairing that is NOT the expected
                        // account's — a token mix-up race must not
                        // delete the expected account's own pairing.
                        clearPairingIfOwnerMismatch(expected)
                        throw SiteException(
                            null,
                            "The site verified a different account than " +
                                "the one signed in on this device.",
                        )
                    }
                    if (currentUid() != expected) {
                        // Account switched while the call was in flight:
                        // do not store this pairing over the new
                        // account's state.
                        throw SiteException(
                            null,
                            "The signed-in account changed — sign in again.",
                        )
                    }
                    // The pairing id arrives as a cookie, not in the
                    // body. Last valid Set-Cookie wins (audit L8).
                    val fromCookie = response.headers("Set-Cookie")
                        .asReversed()
                        .firstNotNullOfOrNull { header ->
                            parsePairingCookie(header)
                        }
                    val fromBody = (json["pairingId"] as? String)
                        ?.takeIf { PAIRING_ID_RE.matches(it) }
                    val storedOk = (fromCookie ?: fromBody)
                        ?.let { storePairingId(it, expected) } ?: false
                    SiteIdentity(
                        uid = uid,
                        email = json["email"] as? String,
                        name = json["name"] as? String,
                        picture = json["picture"] as? String,
                        role = json["role"] as? String,
                        // Memory-only storage vanishes on process death:
                        // never report it as stored (audit M6).
                        pairingStored = storedOk &&
                            !pairingStorageIsMemoryOnly &&
                            hasPairingFor(expected),
                    )
                }
            }
        }

    /** `GET /api/auth/me` — this device's pairing id and owner state. */
    suspend fun authMe(): SiteMe = withContext(Dispatchers.IO) {
        val request = requestBuilder("/api/auth/me").get().build()
        executeJson(request) { _, json ->
            SiteMe(
                pairingId = (json["pairingId"] as? String)
                    ?.takeIf { PAIRING_ID_RE.matches(it) },
                isOwner = json["isOwner"] as? Boolean ?: false,
            )
        }
    }

    /**
     * Stream one orchestrated chat turn: `POST /api/gemini/chat`, SSE
     * `data: {json}` frames (15 s `: ping` heartbeats are filtered by the
     * shared parser). The flow completes when the stream closes, after a
     * terminal [SiteChatEvent.Done] / [SiteChatEvent.Error] in the normal
     * case; transport failures close the flow with [SiteException].
     *
     * Cancelling collection only detaches this viewer — by site design
     * the server turn keeps running (background execution). To actually
     * stop the turn, call [cancelTurn] / [cancelActiveChat] (the Stop
     * button path), exactly like the website.
     */
    fun chatStream(request: SiteChatRequest): Flow<SiteChatEvent> = callbackFlow {
        val httpRequest = requestBuilder("/api/gemini/chat")
            .header("Accept", "text/event-stream")
            .post(chatRequestBody(request).toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val call = Http.streaming.newCall(httpRequest)
        val mine = ActiveChat(call, request.sessionId, uid = currentUid())
        val claimed = synchronized(sharedActiveChatLock) {
            if (sharedActiveChat == null) {
                sharedActiveChat = mine
                true
            } else {
                false
            }
        }
        if (!claimed) {
            // Single-flight: a second stream must not overwrite the
            // first stream's cancel target (audit M7).
            trySend(
                SiteChatEvent.Error(
                    "The previous reply is still running — send again when it finishes.",
                ),
            )
            close()
            return@callbackFlow
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (call.isCanceled()) {
                    close()
                } else {
                    close(SiteException(null, "Could not reach the server: ${e.message}", e))
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) {
                        val message = runCatching {
                            it.peekBody(MAX_ERROR_BYTES).string()
                        }
                            .getOrNull()
                            ?.let { body -> errorMessageOf(body) }
                            ?: "Server error (${it.code})."
                        trySend(SiteChatEvent.Error(message))
                        close()
                        return
                    }
                    val source = it.body?.source()
                    if (source == null) {
                        close(SiteException(it.code, "The server sent an empty stream."))
                        return
                    }
                    try {
                        readSseEvents(source, isCancelled = { call.isCanceled() }) { event ->
                            if (event.isDone) return@readSseEvents false
                            // Audit M8: account switch mid-stream — the
                            // old account's turn must not keep streaming
                            // into the new session.
                            if (currentUid() != mine.uid) {
                                close(
                                    SiteException(
                                        null,
                                        "The signed-in account changed.",
                                    ),
                                )
                                call.cancel()
                                return@readSseEvents false
                            }
                            val parsed = parseChatEvent(event.data)
                            if (parsed is SiteChatEvent.TurnStarted &&
                                sharedActiveChat === mine
                            ) {
                                mine.turnId = parsed.turnId
                                if (parsed.sessionId != null) {
                                    mine.sessionId = parsed.sessionId
                                }
                            }
                            // trySend, never blocking (L9): a slow
                            // collector must not stall the OkHttp
                            // thread. Overflow drops replace/progress
                            // events (Text replaces, never appends, so
                            // the next frame heals it) instead of
                            // closing locally while the server turn
                            // keeps running and freeing the single-
                            // flight slot (audit M8). Terminal events
                            // are never dropped silently: overflow
                            // there closes with an error.
                            if (trySend(parsed).isFailure) {
                                val droppable = parsed is SiteChatEvent.Text ||
                                    parsed is SiteChatEvent.Action ||
                                    parsed is SiteChatEvent.ActionStep ||
                                    parsed is SiteChatEvent.AgentStatus ||
                                    parsed is SiteChatEvent.Unknown
                                if (!droppable) {
                                    // Pass-5 L1: closing locally
                                    // alone freed the slot while the
                                    // server turn (paused
                                    // ask-question included) kept
                                    // running. Issue the server
                                    // cancel and hold the slot until
                                    // it acks/times out.
                                    requestServerCancel(mine)
                                    close(
                                        SiteException(
                                            null,
                                            "The reply arrived too fast to show.",
                                        ),
                                    )
                                    return@readSseEvents false
                                }
                            }
                            true
                        }
                        close()
                    } catch (e: IOException) {
                        if (call.isCanceled()) {
                            close()
                        } else {
                            close(
                                SiteException(
                                    null,
                                    "The stream was interrupted: ${e.message}",
                                    e,
                                ),
                            )
                        }
                    }
                }
            }
        })
        awaitClose {
            // Clear ALL active state, only if it is still this
            // stream's — a stale session/turn id must never let a
            // later Stop cancel an unrelated turn (audit M7).
            // Pass-5 L1: while a server cancel is pending the slot
            // stays claimed; requestServerCancel frees it after the
            // cancel acks/times out.
            synchronized(sharedActiveChatLock) {
                if (sharedActiveChat === mine && !mine.cancelPending) {
                    sharedActiveChat = null
                }
            }
            call.cancel()
        }
    }

    /**
     * Stop a running turn server-side: `POST /api/gemini/cancel`.
     * Returns true when the site accepted the cancel.
     */
    suspend fun cancelTurn(sessionId: String, turnId: String? = null): Boolean =
        withContext(Dispatchers.IO) {
            val payload = LinkedHashMap<String, Any?>()
            payload["sessionId"] = sessionId
            if (turnId != null) payload["turnId"] = turnId
            val request = requestBuilder("/api/gemini/cancel")
                .post(SiteJson.stringify(payload).toRequestBody(JSON_MEDIA_TYPE))
                .build()
            try {
                executeJson(request) { _, json -> json["success"] as? Boolean ?: true }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
        }

    /**
     * Stop-button path for the in-flight [chatStream]: cancel the local
     * stream AND tell the site to cancel the turn (detaching alone would
     * leave it running in the background by design).
     */
    suspend fun cancelActiveChat() {
        val active = synchronized(sharedActiveChatLock) {
            val current = sharedActiveChat
            // Audit M8: never cancel a previous account's turn from
            // the new session (its slot clears on stream end).
            if (current == null || current.uid != currentUid()) {
                return
            }
            // Pass-5 L1: keep the slot claimed until the server
            // cancel acks/times out — freeing it first let a new
            // stream start over a still-running server turn, and a
            // failed cancel was silently forgotten.
            current.cancelPending = true
            current
        }
        active.call.cancel()
        try {
            active.sessionId?.let { cancelTurn(it, active.turnId) }
        } finally {
            synchronized(sharedActiveChatLock) {
                if (sharedActiveChat === active) sharedActiveChat = null
            }
        }
    }

    /**
     * Fire-and-forget server cancel for terminal-overflow close
     * (pass-5 L1): holds the single-flight slot until the cancel
     * acks/times out, then frees it. No session id = nothing the
     * server can cancel; the slot frees on stream close as before.
     */
    private fun requestServerCancel(active: ActiveChat) {
        val sessionId = active.sessionId ?: return
        synchronized(sharedActiveChatLock) { active.cancelPending = true }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                cancelTurn(sessionId, active.turnId)
            } finally {
                synchronized(sharedActiveChatLock) {
                    if (sharedActiveChat === active) {
                        sharedActiveChat = null
                    }
                }
            }
        }
    }


    // -- MCP bridge (slice S7, site S3 contract) --------------------
    //
    // Contract with the site bridge endpoints (server/mcp/
    // bridgeRoutes.ts):
    //   POST /api/mcp/tools/list  { userMessage }
    //     -> 200 { tools: FunctionDeclaration[] }
    //        ({ name, description?, parametersJsonSchema,
    //           responseJsonSchema? })
    //   POST /api/mcp/tools/call
    //     { name, args, userMessage, requestId }
    //     -> 200 { content, structuredContent? } | { error }
    //   GET  /api/mcp/control/pending
    //     -> 200 { requests: [{ requestId, name, preview,
    //          expiresAt }] }
    //   POST /api/mcp/control/decide { requestId, decision }
    //     decision is "approve" or "deny" (owner tap only)
    // [userMessage] is the user's ORIGINAL words for the turn,
    // verbatim — never a model paraphrase, never truncated here
    // (the site 413s over MAX_MCP_USER_MESSAGE_CHARS rather than
    // truncating, because a cut could change an explicit-ask gate
    // verdict; this client mirrors that refusal locally). The
    // site's relevance + explicit-ask write gates judge those
    // words, so both calls must carry exactly the same text.
    // Both calls carry the account-scoped pairing header AND the
    // Firebase ID token as Authorization: Bearer — pairing alone
    // selects the slot and the token proves the account; either
    // missing fails closed locally, before any request leaves.
    // Both also take the caller's [expectedUid] (captured when the
    // turn/snapshot started): [mcpRequestBuilder] asserts it is
    // STILL the signed-in account before pairing/token are read
    // and again after the token fetch, so an account switch
    // mid-turn can never send the request under the new account.
    // The site re-checks owner/enabled/write gates at call time;
    // nothing here trusts a declaration (chat/McpBridge classifies
    // locally, fail-closed). A call is exactly ONE attempt: never
    // auto-retried, because a write may already have landed when
    // a failure surfaces.

    /**
     * Declarations for [expectedUid]'s enabled MCP servers,
     * relevance-narrowed by the site to [userMessage] (empty =
     * no narrowing, the Connectors status read). A declaration
     * that is not the exact S3 shape is dropped as unreadable
     * ([parseMcpDeclaration]); a non-empty list in which NO
     * declaration is readable (e.g. the pre-S3
     * `{server, tool, inputSchema}` shape) is an unreadable-list
     * error, never a silent "0 tools" success.
     */
    suspend fun mcpListTools(
        userMessage: String,
        expectedUid: String,
    ): List<McpDeclaration> = withContext(Dispatchers.IO) {
        requireMcpUserMessage(userMessage)
        val body = SiteJson.stringify(
            mapOf("userMessage" to userMessage),
        )
        val request = mcpRequestBuilder(
            "/api/mcp/tools/list", expectedUid,
        )
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        try {
            executeJson(request) { _, json ->
                val raw = json["tools"] as? List<*>
                    ?: throw SiteMcpException(
                        "The site sent an unreadable MCP tool list.",
                    )
                // Raw cap = the site's own 120/turn cap: read at
                // most that many declarations, never more.
                val capped = raw.take(MAX_MCP_DECLARATIONS)
                val declarations = capped
                    .mapNotNull { parseMcpDeclaration(it) }
                if (capped.isNotEmpty() && declarations.isEmpty()) {
                    throw SiteMcpException(
                        "The site sent an unreadable MCP tool list.",
                    )
                }
                declarations
            }
        } catch (e: SiteMcpException) {
            throw e
        } catch (e: SiteException) {
            throw SiteMcpException(
                e.message ?: "MCP list failed.", e,
            )
        }
    }

    /**
     * Run one MCP tool via the site. [name] is the namespaced
     * declaration name (`mcp_<server>_<tool>`), [argumentsJson] a
     * JSON object text (validated by the engine against the
     * declaration before dispatch), [userMessage] the user's
     * original words verbatim, [expectedUid] the account the
     * turn's snapshot was fetched under. Returns result text
     * (capped, with an explicit note when capped); throws
     * [SiteMcpException] on any failure. Single attempt, no retry.
     */
    suspend fun mcpCallTool(
        name: String,
        argumentsJson: String,
        userMessage: String,
        expectedUid: String,
    ): String = withContext(Dispatchers.IO) {
        requireMcpUserMessage(userMessage)
        if (name.isBlank() || name.length > MAX_MCP_TOOL_NAME_CHARS) {
            throw SiteMcpException(
                "MCP tool name is not one the site issued; " +
                    "the call was NOT run.",
            )
        }
        // Strict parse: malformed / non-object arguments refuse
        // here. The lenient parseObject turned every malformed
        // input into {} and ran the tool with empty arguments.
        val args = SiteJson.parseObjectStrict(argumentsJson)
            ?: throw SiteMcpException(
                "MCP arguments were not a JSON object; " +
                    "the call was NOT run.",
            )
        val body = SiteJson.stringify(
            mapOf(
                "name" to name,
                "args" to args,
                "userMessage" to userMessage,
                // Fresh UUID per attempt: the site can bind a
                // pending control/approval request to exactly
                // this call and dedupe a repeated delivery.
                // Never reused across calls, never a secret.
                "requestId" to UUID.randomUUID().toString(),
            ),
        )
        val request = mcpRequestBuilder(
            "/api/mcp/tools/call", expectedUid,
        )
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        try {
            executeJson(
                request,
                httpClient.newBuilder()
                    .callTimeout(
                        MCP_CALL_TIMEOUT_SECONDS,
                        java.util.concurrent.TimeUnit.SECONDS,
                    )
                    .build(),
            ) { _, json -> mcpCallResultText(json) }
        } catch (e: SiteMcpException) {
            throw e
        } catch (e: SiteException) {
            // Transport/HTTP failure after the POST may mean the
            // tool already ran: say so, never claim it did not.
            throw SiteMcpException(
                (e.message ?: "MCP call failed.") +
                    " The call may or may not have run on the " +
                    "server; verify before retrying. It was not " +
                    "retried automatically.",
                e,
            )
        }
    }

    /**
     * Pending MCP control requests for [expectedUid] (GET
     * /api/mcp/control/pending): calls the site is holding for
     * the owner's explicit approve/deny. Same account pinning
     * as every MCP call (pairing + Firebase Bearer, asserted
     * before and after the token fetch); signed out / account
     * switched / unlinked fails closed locally. The whole
     * list fails closed as unreadable when it holds more
     * than [MAX_MCP_CONTROL_REQUESTS] entries or ANY entry
     * is malformed — never a silent partial list that hides
     * a pending request from the owner.
     */
    suspend fun mcpControlPending(
        expectedUid: String,
    ): List<McpControlRequest> = withContext(Dispatchers.IO) {
        val request = mcpRequestBuilder(
            "/api/mcp/control/pending", expectedUid,
        ).get().build()
        try {
            executeJson(request) { _, json ->
                val raw = json["requests"] as? List<*>
                    ?: throw SiteMcpException(
                        "The site sent an unreadable MCP " +
                            "pending list.",
                    )
                if (raw.size > MAX_MCP_CONTROL_REQUESTS) {
                    throw SiteMcpException(
                        "The site sent an unreadable MCP " +
                            "pending list.",
                    )
                }
                val parsed = raw
                    .mapNotNull { parseMcpControlRequest(it) }
                if (parsed.size != raw.size) {
                    throw SiteMcpException(
                        "The site sent an unreadable MCP " +
                            "pending list.",
                    )
                }
                parsed
            }
        } catch (e: SiteMcpException) {
            throw e
        } catch (e: SiteException) {
            throw SiteMcpException(
                e.message ?: "MCP pending list failed.", e,
            )
        }
    }

    /**
     * Decide one pending MCP control request (POST
     * /api/mcp/control/decide { requestId, decision }, decision
     * "approve" when [approve] else "deny"). Owner-tap only:
     * callers must never invoke this from a model turn. Single
     * attempt, never auto-retried — a lost reply may mean the
     * decision already landed, so the caller re-reads the
     * pending list instead of re-deciding blind. A malformed
     * [requestId] refuses locally, before any request leaves.
     */
    suspend fun mcpControlDecide(
        requestId: String,
        approve: Boolean,
        expectedUid: String,
    ): Unit = withContext(Dispatchers.IO) {
        if (!MCP_CONTROL_REQUEST_ID_RE.matches(requestId)) {
            throw SiteMcpException(
                "That MCP request id is not one the site " +
                    "issued; no decision was sent.",
            )
        }
        val body = SiteJson.stringify(
            mapOf(
                "requestId" to requestId,
                "decision" to if (approve) "approve" else "deny",
            ),
        )
        val request = mcpRequestBuilder(
            "/api/mcp/control/decide", expectedUid,
        )
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        try {
            executeJson(request) { _, json ->
                // 200 { error } is a refusal, not a decision.
                (json["error"] as? String)?.let { error ->
                    throw SiteMcpException(
                        sanitizeServerError(error)
                            ?: "The site refused the decision.",
                    )
                }
                if (json.containsKey("error")) {
                    throw SiteMcpException(
                        "The site refused the decision.",
                    )
                }
                Unit
            }
        } catch (e: SiteMcpException) {
            throw e
        } catch (e: SiteException) {
            throw SiteMcpException(
                (e.message ?: "MCP decision failed.") +
                    " The decision may or may not have " +
                    "reached the server; check the pending " +
                    "list before deciding again. It was not " +
                    "retried automatically.",
                e,
            )
        }
    }

    /** One pending-control entry, strict; null = unreadable. */
    private fun parseMcpControlRequest(
        raw: Any?,
    ): McpControlRequest? {
        @Suppress("UNCHECKED_CAST")
        val obj = raw as? Map<String, Any?> ?: return null
        val requestId = (obj["requestId"] as? String)
            ?.takeIf { MCP_CONTROL_REQUEST_ID_RE.matches(it) }
            ?: return null
        val name = (obj["name"] as? String)
            ?.takeIf {
                it.isNotBlank() &&
                    it.length <= MAX_MCP_TOOL_NAME_CHARS
            }
            ?: return null
        // Preview is display text: absent reads as empty, a
        // non-string is unreadable (never stringified blind).
        // A blank-preview entry is KEPT, not dropped, so the
        // owner can still deny it; ConnectorsUi disables and
        // refuses approve for it (nothing was shown).
        val preview = when (val value = obj["preview"]) {
            null -> ""
            is String ->
                if (value.length <= MAX_MCP_CONTROL_PREVIEW_CHARS) {
                    value
                } else {
                    // Never truncate silently: the approver must
                    // know part of the payload is unseen.
                    value.take(MAX_MCP_CONTROL_PREVIEW_CHARS) +
                        "\n… (আরও আছে, পুরোটা দেখানো যায়নি — " +
                        "নিশ্চিত না হলে অনুমতি দেবেন না)"
                }
            else -> return null
        }
        val expiresAt = when (val value = obj["expiresAt"]) {
            null -> null
            is String -> value.take(MAX_MCP_CONTROL_EXPIRY_CHARS)
                .takeIf { it.isNotBlank() }
            is Number -> value.toString()
            else -> return null
        }
        return McpControlRequest(
            requestId = requestId,
            name = name,
            preview = preview,
            expiresAt = expiresAt,
        )
    }

    /**
     * Worker build verify (audit pass 4/5 parity): ship project
     * files to the site's owner-only POST /api/verify/build, which
     * runs the real build on the heavy worker. Returns null when
     * the worker path is unavailable for any honest reason (signed
     * out, non-owner, busy, worker down, network) — the caller then
     * reports the on-device static check, labelled as such. Single
     * attempt, account-pinned like the MCP bridge.
     */
    suspend fun workerVerifyBuild(
        files: List<WorkerVerifyFile>,
        expectedUid: String,
    ): WorkerVerifyOutcome? = withContext(Dispatchers.IO) {
        if (files.isEmpty() || expectedUid.isBlank()) {
            return@withContext null
        }
        val body = SiteJson.stringify(
            mapOf(
                "files" to files.map {
                    mapOf(
                        "path" to it.path,
                        "contentB64" to it.contentB64,
                    )
                },
            ),
        )
        val request = try {
            mcpRequestBuilder("/api/verify/build", expectedUid)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withContext null
        }
        try {
            executeJson(
                request,
                httpClient.newBuilder()
                    .callTimeout(
                        WORKER_VERIFY_TIMEOUT_SECONDS,
                        java.util.concurrent.TimeUnit.SECONDS,
                    )
                    .build(),
            ) { _, json ->
                val ok = json["ok"] as? Boolean
                    ?: throw SiteException(
                        null, "Unreadable worker verify reply.",
                    )
                val stdout = (json["stdout"] as? String).orEmpty()
                val stderr = (json["stderr"] as? String).orEmpty()
                val detail = listOf(stderr, stdout)
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
                    .take(MAX_WORKER_VERIFY_DETAIL_CHARS)
                WorkerVerifyOutcome(ok = ok, detail = detail)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 401/403/409/503/network: honest fallback, never a
            // fabricated worker verdict.
            null
        }
    }

    /** Site parity: over-cap is a refusal, never a truncation. */
    private fun requireMcpUserMessage(userMessage: String) {
        if (userMessage.length > MAX_MCP_USER_MESSAGE_CHARS) {
            throw SiteMcpException(
                "Your message is too long for MCP tools " +
                    "(${userMessage.length} chars, max " +
                    "$MAX_MCP_USER_MESSAGE_CHARS); it was NOT " +
                    "shortened or sent.",
            )
        }
    }

    /**
     * Build an MCP request ONLY for [expectedUid] — the account
     * the caller captured when the turn/snapshot started, never
     * whoever happens to be signed in by the time this runs.
     * Asserted before the pairing/token are read and again after
     * the (suspending) token fetch: an account switch at either
     * point refuses locally, so no request ever leaves under the
     * new account for the old account's turn. Once built, the
     * headers are frozen to [expectedUid]'s pairing + token.
     */
    private suspend fun mcpRequestBuilder(
        path: String,
        expectedUid: String,
    ): Request.Builder {
        if (expectedUid.isBlank() || currentUid() != expectedUid) {
            throw SiteMcpException(
                "The signed-in account changed — MCP was NOT " +
                    "run; try again.",
            )
        }
        if (pairingIdFor(expectedUid) == null) {
            throw SiteMcpException(
                "This device is not linked to the site yet — " +
                    "sign in again to use MCP tools.",
            )
        }
        val token = runCatching { idTokenProvider() }
            .getOrNull()?.takeIf { it.isNotBlank() }
            ?: throw SiteMcpException(
                "Could not get a sign-in token for MCP; " +
                    "sign in again.",
            )
        if (currentUid() != expectedUid) {
            throw SiteMcpException(
                "The signed-in account changed — MCP was NOT " +
                    "run; try again.",
            )
        }
        return requestBuilder(path, expectedUid)
            .header("Authorization", "Bearer $token")
    }

    /**
     * One S3 FunctionDeclaration, strict: ONLY the keys `name`,
     * `description`, `parametersJsonSchema` and
     * `responseJsonSchema` may be present — any extra key (the
     * pre-S3 `server` / `tool` / `inputSchema`, or anything else)
     * makes the declaration unreadable and it is dropped.
     * `name` must be a string of `[A-Za-z0-9_-]` only (the site's
     * sanitised/hyphenated spelling; no trim, no other
     * punctuation is folded or forgiven). `description`, when
     * present, must be a string (explicit null is not a string);
     * `parametersJsonSchema` / `responseJsonSchema`, when
     * present, must be JSON objects (explicit null / string /
     * array drops the declaration; `responseJsonSchema` is
     * type-checked then ignored — the app never advertises it).
     * chat/McpBridge then reverse-maps the name through its
     * allowlist and drops unclassified names.
     */
    private fun parseMcpDeclaration(raw: Any?): McpDeclaration? {
        @Suppress("UNCHECKED_CAST")
        val obj = raw as? Map<String, Any?> ?: return null
        if (!MCP_DECLARATION_KEYS.containsAll(obj.keys)) return null
        val name = (obj["name"] as? String)
            ?.takeIf {
                it.length <= MAX_MCP_TOOL_NAME_CHARS &&
                    MCP_TOOL_NAME_RE.matches(it)
            }
            ?: return null
        val description = if ("description" in obj) {
            obj["description"] as? String ?: return null
        } else {
            null
        }
        val schemaJson = if ("parametersJsonSchema" in obj) {
            val schemaRaw = obj["parametersJsonSchema"]
                as? Map<*, *> ?: return null
            SiteJson.stringify(schemaRaw)
        } else {
            null
        }
        if ("responseJsonSchema" in obj &&
            obj["responseJsonSchema"] !is Map<*, *>
        ) {
            return null
        }
        return McpDeclaration(
            name = name,
            description = description,
            schemaJson = schemaJson,
        )
    }

    /**
     * S3 call result: 200 `{ content, structuredContent? }` or a
     * tool-level refusal 200 `{ error }` (the site's gates speak
     * this shape — the call definitely did not run, so no
     * may-or-may-not wording). Any other shape is unreadable,
     * never guessed at. Empty content with no structured part is
     * a real (empty) result, reported as such instead of an
     * error the model would retry.
     */
    private fun mcpCallResultText(json: Map<String, Any?>): String {
        (json["error"] as? String)?.let { error ->
            throw SiteMcpException(
                sanitizeServerError(error)
                    ?: "The MCP tool reported an error.",
            )
        }
        if (json.containsKey("error")) {
            throw SiteMcpException("The MCP tool reported an error.")
        }
        val content = json["content"] as? String
            ?: throw SiteMcpException(
                "The site sent an unreadable MCP result.",
            )
        val structured = json["structuredContent"]
        val text = when {
            structured == null -> content
            content.isBlank() -> SiteJson.stringify(structured)
            else -> content + "\n[structuredContent]\n" +
                SiteJson.stringify(structured)
        }
        if (text.isBlank()) return "(MCP tool returned no text.)"
        if (text.length <= MAX_MCP_RESULT_CHARS) return text
        val note = "\n[MCP result truncated at " +
            "$MAX_MCP_RESULT_CHARS chars]"
        return text.take(MAX_MCP_RESULT_CHARS - note.length) + note
    }

    // -- internals ---------------------------------------------------------

    /**
     * Pairing presentation is account-scoped (audit M2): the stored
     * pairing is attached ONLY when a Firebase user is signed in and
     * the pairing belongs to them (legacy unbound counts as theirs
     * until claimed). Signed out / revoked / mismatched: no header,
     * so the device never acts as the previous account's pairing.
     */
    private fun requestBuilder(
        path: String,
        expectedUid: String? = currentUid(),
    ): Request.Builder {
        val builder = Request.Builder()
            .url(base + path)
            .header("Accept", "application/json")
        expectedUid?.let { uid ->
            pairingIdFor(uid)?.let { builder.header(PAIRING_HEADER, it) }
        }
        return builder
    }

    /**
     * Execute a JSON call, mapping failures to [SiteException] with the
     * server's plain-words `error` field when present. [map] runs while
     * the response is still open so headers (Set-Cookie) are readable.
     */
    private fun <T> executeJson(
        request: Request,
        client: okhttp3.OkHttpClient = httpClient,
        map: (Response, Map<String, Any?>) -> T,
    ): T {
        val response = try {
            client.newCall(request).execute()
        } catch (e: IOException) {
            throw SiteException(null, "Could not reach the server: ${e.message}", e)
        }
        response.use { resp ->
            // Capped read (audit M8): a hostile/broken server body
            // must not be read unbounded into memory. peekBody
            // truncates; truncated JSON fails parse cleanly below.
            val text = runCatching {
                resp.peekBody(MAX_JSON_BYTES).string()
            }.getOrNull().orEmpty()
            // Deep/malformed server JSON must surface as SiteException,
            // never a raw parser exception (audit L5).
            val json = runCatching { SiteJson.parseObject(text) }
                .getOrElse {
                    throw SiteException(resp.code, "Server sent an unreadable reply.")
                }
            if (!resp.isSuccessful || json["success"] == false) {
                val message = sanitizeServerError(json["error"] as? String)
                    ?: "Server error (${resp.code})."
                throw SiteException(resp.code, message)
            }
            return map(resp, json)
        }
    }

    private fun chatRequestBody(request: SiteChatRequest): String {
        val payload = LinkedHashMap<String, Any?>()
        payload["messages"] = request.messages.map { message ->
            mapOf(
                "role" to message.role,
                "parts" to listOf(mapOf("text" to message.text)),
            )
        }
        payload["origin"] = "android"
        request.sessionId?.let { payload["sessionId"] = it }
        request.mode?.let { payload["mode"] = it }
        request.selectedModel?.let { payload["selectedModel"] = it }
        request.preferredProvider?.let { payload["preferredProvider"] = it }
        request.multiAgent?.let { payload["multiAgent"] = it }
        request.developerPersona?.let { payload["developerPersona"] = it }
        request.customSystemInstruction?.let { payload["customSystemInstruction"] = it }
        request.imageBase64?.let { payload["imageBase64"] = it }
        request.imageMime?.let { payload["imageMime"] = it }
        return SiteJson.stringify(payload)
    }

    private fun parseChatEvent(data: String): SiteChatEvent {
        val json = runCatching { SiteJson.parseObject(data) }.getOrElse { return SiteChatEvent.Unknown(type = null, rawJson = data) }
        fun str(key: String): String? = json[key] as? String
        return when (val type = str("type")) {
            "turn_started" -> SiteChatEvent.TurnStarted(
                turnId = str("turnId"),
                sessionId = str("sessionId"),
                status = str("status"),
            )
            "text" -> SiteChatEvent.Text(str("text").orEmpty())
            "action" -> SiteChatEvent.Action(str("action").orEmpty())
            "action_step" -> {
                @Suppress("UNCHECKED_CAST")
                val step = json["step"] as? Map<String, Any?> ?: emptyMap()
                SiteChatEvent.ActionStep(
                    id = step["id"] as? String,
                    kind = step["kind"] as? String,
                    label = step["label"] as? String,
                    detail = (step["detail"] as? String) ?: (step["details"] as? String),
                    status = step["status"] as? String,
                    toolName = step["toolName"] as? String,
                    filePath = step["filePath"] as? String,
                )
            }
            "agent_status" -> SiteChatEvent.AgentStatus(
                agent = str("agent"),
                status = str("status"),
                detail = str("detail"),
            )
            "file_modified" -> SiteChatEvent.FileModified(
                filePath = str("filePath"),
                action = str("action"),
            )
            "preview_ready" -> SiteChatEvent.PreviewReady(url = str("url"))
            "image" -> SiteChatEvent.Image(imageUrl = str("imageUrl"))
            "key_active", "key_info" -> {
                @Suppress("UNCHECKED_CAST")
                val info = json["keyInfo"] as? Map<String, Any?> ?: json
                SiteChatEvent.KeyActive(
                    keyName = info["keyName"] as? String,
                    model = info["model"] as? String,
                    provider = info["provider"] as? String,
                )
            }
            "ask_question" -> SiteChatEvent.AskQuestion(
                questionId = str("questionId"),
                rawJson = data,
            )
            "usage", "usage_summary" -> SiteChatEvent.Usage(rawJson = data)
            "done" -> SiteChatEvent.Done(fullText = str("fullText"), rawJson = data)
            "error" -> SiteChatEvent.Error(
                message = sanitizeServerError(str("error")) ?: "The turn failed.",
                isAuthError = json["isAuthError"] as? Boolean ?: false,
                isExhausted = json["isExhausted"] as? Boolean ?: false,
            )
            else -> SiteChatEvent.Unknown(type = type, rawJson = data)
        }
    }

    private fun errorMessageOf(body: String): String? =
        sanitizeServerError(
            runCatching { SiteJson.parseObject(body)["error"] as? String }
                .getOrNull(),
        )

    companion object {
        /** One in-flight chat stream, shared by all instances (L9). */
        private class ActiveChat(
            val call: Call,
            @Volatile var sessionId: String?,
            @Volatile var turnId: String? = null,
            /** Account that started the turn (audit M8). */
            val uid: String? = null,
        ) {
            /**
             * Pass-5 L1: a server cancel is in flight; the
             * single-flight slot must stay claimed until it acks /
             * times out, or a new stream starts while the old
             * server turn still runs.
             */
            @Volatile
            var cancelPending: Boolean = false
        }

        @Volatile
        private var sharedActiveChat: ActiveChat? = null
        private val sharedActiveChatLock = Any()

        /**
         * Serializes pairing mutations across instances (audit M3):
         * a stale sign-in completing after a newer one (or after
         * sign-out's clear) must not overwrite/clear the current
         * pairing. Sign-in holds it across the network call via
         * [signInLock] ordering: signInLock -> pairingLock.
         */
        private val pairingLock = Any()
        private val signInLock = Any()

        /** Uid whose pairing scoping failed; never present (M1). */
        @Volatile
        private var pairingBlockedForUid: String? = null

        /** The owner's deployed site (same default as core Prefs). */
        const val DEFAULT_BASE_URL: String =
            "https://website-builder-agent-1vp3.onrender.com"

        const val PAIRING_HEADER: String = "x-nexus-pairing"


        private const val KEY_PAIRING_ID = "pairing_id"
        private const val KEY_PAIRING_OWNER = "pairing_owner_uid"
        private const val PAIRING_COOKIE = "nexus_pair_id"

        /** Server-side shape: 128-bit random hex (server/auth.ts). */
        private val PAIRING_ID_RE = Regex("^[0-9a-f]{32}$")

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private const val MAX_JSON_BYTES = 2L * 1024 * 1024
        private const val MAX_MCP_RESULT_CHARS = 64 * 1024

        /** Site parity: MCP_BRIDGE_MAX_USER_MESSAGE_CHARS. */
        const val MAX_MCP_USER_MESSAGE_CHARS = 32_768

        /** Site parity: MCP_BRIDGE_MAX_TOOL_NAME_CHARS. */
        private const val MAX_MCP_TOOL_NAME_CHARS = 256

        /** Raw declarations read per list: site cap parity. */
        private const val MAX_MCP_DECLARATIONS = 120

        /** Pending control requests read per list. */
        private const val MAX_MCP_CONTROL_REQUESTS = 50

        /**
         * Display cap for a pending request's preview. Deliberately
         * large: the approver must see the FULL payload before
         * deciding — a small cap silently hid the tail of a call
         * (the part that can differ from its innocent-looking
         * head). The UI shows it in a scrollable area; anything
         * beyond even this cap is marked, never silently cut.
         */
        private const val MAX_MCP_CONTROL_PREVIEW_CHARS = 100_000

        /** Display cap for a pending request's expiry stamp. */
        private const val MAX_MCP_CONTROL_EXPIRY_CHARS = 64

        /**
         * Control request id shape: the UUID this client sends
         * on a call (or a server id of the same safe alphabet).
         * Anything else is never sent back as a decision.
         */
        private val MCP_CONTROL_REQUEST_ID_RE =
            Regex("^[A-Za-z0-9._:-]{1,128}$")

        /** The only keys an S3 FunctionDeclaration may carry. */
        private val MCP_DECLARATION_KEYS = setOf(
            "name", "description",
            "parametersJsonSchema", "responseJsonSchema",
        )

        /**
         * Declaration name shape: sanitised `[A-Za-z0-9_]` plus
         * the hyphenated spelling — nothing else, no trim.
         */
        private val MCP_TOOL_NAME_RE = Regex("^[A-Za-z0-9_-]+$")

        /**
         * MCP call client: bounded well under the engine's 90 s
         * tool deadline so a hung site call surfaces as an honest
         * timeout instead of an engine kill mid-flight. Derived
         * from Http.standard (same dispatcher/interceptors).
         */
        private const val MCP_CALL_TIMEOUT_SECONDS = 75L

        /** Worker wake + install + build can take minutes. */
        private const val WORKER_VERIFY_TIMEOUT_SECONDS = 540L
        private const val MAX_WORKER_VERIFY_DETAIL_CHARS = 12_000
        private const val MAX_ERROR_BYTES = 64L * 1024

        /**
         * Server error text is untrusted: strip control characters
         * and cap length before it reaches a toast (audit L5).
         */
        internal fun sanitizeServerError(raw: String?): String? {
            // Audit L8: strip DEL, bidi overrides/isolates and
            // zero-width controls (toast spoofing), collapse
            // newlines — server text is one plain line here.
            val cleaned = raw
                ?.filter { ch ->
                    (ch >= ' ' || ch == '\n' || ch == '\t') &&
                        ch != '\u007F' &&
                        ch !in '\u200B'..'\u200F' &&
                        ch !in '\u202A'..'\u202E' &&
                        ch !in '\u2066'..'\u2069' &&
                        ch != '\uFEFF'
                }
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?.take(200)
                ?.trim()
            return cleaned?.takeIf { it.isNotBlank() }
        }

        /** Extract `nexus_pair_id=<32hex>` from one Set-Cookie header. */
        internal fun parsePairingCookie(header: String): String? {
            val first = header.substringBefore(';').trim()
            if (!first.startsWith("$PAIRING_COOKIE=")) return null
            val value = first.substringAfter('=').trim()
            return value.takeIf { PAIRING_ID_RE.matches(it) }
        }
    }
}

/** Fresh Firebase ID token, or null signed out / on failure. */
private suspend fun firebaseIdToken(): String? {
    val user = runCatching {
        FirebaseAuth.getInstance().currentUser
    }.getOrNull() ?: return null
    return suspendCancellableCoroutine { cont ->
        user.getIdToken(false)
            .addOnSuccessListener { result ->
                if (cont.isActive) {
                    cont.resume(
                        result.token?.takeIf { it.isNotBlank() },
                    )
                }
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume(null)
            }
    }
}

private const val PAIRING_PREFS_FILE = "site_pairing_store"

// Shared ESP factory with corrupt-file recovery (audit M3); it
// caches per file for the process. Top-level so the secondary
// constructor delegation can reference it.
private fun sharedPairingPrefs(context: Context): SharedPreferences =
    encryptedPrefs(context, PAIRING_PREFS_FILE)

/**
 * Minimal pure JSON reader/writer for this slice (no org.json — its JVM
 * unit-test stubs throw, and no JSON library is in the build). Parses to
 * Map<String, Any?> / List<Any?> / String / Double / Boolean / null;
 * malformed input parses to null instead of throwing, so a bad frame
 * degrades to [SiteChatEvent.Unknown] rather than killing the stream.
 * Nesting is capped at [MAX_DEPTH] in both directions: server text is
 * untrusted, and unbounded recursion on `[[[[…` (or a cyclic map/list
 * on write) died with StackOverflowError — an Error no caller catches —
 * instead of a clean IllegalArgumentException.
 */
internal object SiteJson {

    private const val MAX_DEPTH = 128
    private val JSON_NUMBER_RE =
        Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    /**
     * Parse-failure sentinel, distinct from a valid JSON `null`:
     * a malformed nested value (bad escape, duplicate key, etc.)
     * must fail the WHOLE document, never degrade to a null
     * member inside an otherwise-accepted object.
     */
    private val FAIL = Any()

    fun parseObject(text: String): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        return parse(text) as? Map<String, Any?> ?: emptyMap()
    }

    /**
     * Strict object parse for MCP call arguments: the map only
     * when [text] is exactly one well-formed JSON object
     * (duplicate keys, bad escapes, trailing content and every
     * non-object shape included in the refusal); null otherwise.
     * Unlike [parseObject], malformed input NEVER becomes `{}`.
     */
    fun parseObjectStrict(text: String): Map<String, Any?>? {
        @Suppress("UNCHECKED_CAST")
        return parseStrict(text) as? Map<String, Any?>
    }

    fun parse(text: String): Any? =
        parseStrict(text).takeIf { it !== FAIL }

    private fun parseStrict(text: String): Any? = try {
        val parser = Parser(text)
        val value = parser.readValue()
        parser.skipWhitespace()
        if (value !== FAIL && parser.atEnd()) value else FAIL
    } catch (e: IllegalArgumentException) {
        // Nesting deeper than MAX_DEPTH: malformed for our purposes,
        // degrade to failure instead of throwing (audit L5).
        FAIL
    }

    fun stringify(value: Any?): String {
        val out = StringBuilder()
        writeValue(out, value)
        return out.toString()
    }

    private fun writeValue(out: StringBuilder, value: Any?, depth: Int = 0) {
        require(depth <= MAX_DEPTH) { "JSON nesting deeper than $MAX_DEPTH" }
        when (value) {
            null -> out.append("null")
            is String -> writeString(out, value)
            is Boolean -> out.append(if (value) "true" else "false")
            is Number -> out.append(
                // NaN/Infinity are not JSON (audit L8).
                if (value is Double && !value.isFinite() ||
                    value is Float && !value.isFinite()
                ) {
                    "null"
                } else {
                    value.toString()
                },
            )
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((key, entryValue) in value) {
                    if (!first) out.append(',')
                    first = false
                    writeString(out, key.toString())
                    out.append(':')
                    writeValue(out, entryValue, depth + 1)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    writeValue(out, item, depth + 1)
                }
                out.append(']')
            }
            else -> writeString(out, value.toString())
        }
    }

    private fun writeString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> {
                    if (ch < ' ') {
                        out.append("\\u")
                        out.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        out.append('"')
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length && text[pos] in " \t\n\r") pos++
        }

        fun readValue(depth: Int = 0): Any? {
            require(depth <= MAX_DEPTH) { "JSON nesting deeper than $MAX_DEPTH" }
            skipWhitespace()
            if (atEnd()) return FAIL
            return when (text[pos]) {
                '{' -> readObject(depth)
                '[' -> readArray(depth)
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                else -> readNumber()
            }
        }

        private fun readObject(depth: Int): Any? {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || text[pos] != '"') return FAIL
                val key = readString() as? String ?: return FAIL
                skipWhitespace()
                if (atEnd() || text[pos] != ':') return FAIL
                pos++
                // Duplicate keys are malformed for our purposes
                // (audit L8): fail the object instead of silently
                // taking one of two values.
                if (key in map) return FAIL
                // A valid JSON null value is stored as null (the
                // key is kept so presence checks still work); a
                // parse FAILURE fails the whole object.
                val value = readValue(depth + 1)
                if (value === FAIL) return FAIL
                map[key] = value
                skipWhitespace()
                if (atEnd()) return FAIL
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> return FAIL
                }
            }
        }

        private fun readArray(depth: Int): Any? {
            pos++ // '['
            val list = mutableListOf<Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                val value = readValue(depth + 1)
                if (value === FAIL) return FAIL
                list.add(value)
                skipWhitespace()
                if (atEnd()) return FAIL
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> return FAIL
                }
            }
        }

        /** The string, or [FAIL] on any malformed escape/control. */
        private fun readString(): Any? {
            pos++ // opening quote
            val out = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (pos >= text.length) return FAIL
                        when (val esc = text[pos++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) return FAIL
                                val hex = text.substring(pos, pos + 4)
                                // Hex digits only, validated BEFORE
                                // parsing: toIntOrNull(16) accepts a
                                // leading sign, so "\u+123" and
                                // "\u-123" would otherwise slip
                                // through as valid escapes (F7c).
                                if (hex.any {
                                        it !in '0'..'9' &&
                                            it !in 'a'..'f' &&
                                            it !in 'A'..'F'
                                    }
                                ) {
                                    return FAIL
                                }
                                val code = hex.toIntOrNull(16) ?: return FAIL
                                out.append(code.toChar())
                                pos += 4
                            }
                            else -> return FAIL
                        }
                    }
                    else -> {
                        // Raw control chars are invalid in JSON strings.
                        if (ch < ' ') return FAIL
                        out.append(ch)
                    }
                }
            }
            return FAIL
        }

        private fun readLiteral(word: String, value: Any?): Any? {
            return if (text.startsWith(word, pos)) {
                pos += word.length
                value
            } else {
                FAIL
            }
        }

        private fun readNumber(): Any? {
            val start = pos
            while (pos < text.length && text[pos] in "-+0123456789.eE") pos++
            if (pos == start) return FAIL
            // Strict JSON number grammar (audit L8): no leading +,
            // no bare '.', no leading zeros, exponent needs digits.
            val raw = text.substring(start, pos)
            if (!JSON_NUMBER_RE.matches(raw)) return FAIL
            val value = raw.toDoubleOrNull() ?: return FAIL
            // Overflow (1e999) parses to Infinity, which
            // stringify would silently re-emit as null — in the
            // strict MCP-args path that changes the argument
            // instead of refusing it (F7c). Reject non-finite
            // only: legitimate large finite values (1e308, up
            // to Double.MAX_VALUE) still pass.
            if (!value.isFinite()) return FAIL
            return value
        }
    }
}
