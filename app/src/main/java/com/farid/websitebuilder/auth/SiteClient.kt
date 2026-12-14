package com.farid.websitebuilder.auth

import android.content.Context
import android.content.SharedPreferences
import com.farid.websitebuilder.keys.encryptedPrefs
import com.farid.websitebuilder.keys.encryptedPrefsIsMemoryOnly
import com.farid.websitebuilder.keys.encryptedPrefsWasReset
import com.google.firebase.auth.FirebaseAuth
import com.farid.websitebuilder.net.Http
import com.farid.websitebuilder.net.readSseEvents
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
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
class SiteClient(
    context: Context,
    baseUrl: String = DEFAULT_BASE_URL,
) {
    private val base: String = baseUrl.trim().trimEnd('/')

    init {
        // signIn() sends the Firebase ID token and every call sends the
        // pairing id: the destination must be https (loopback http only
        // for a local dev server). Audit A5.
        require(Http.isAllowedUrl(base)) { "Site base URL must be https" }
    }

    private val appContext: Context = context.applicationContext

    // Process-wide cached instance (see companion): several SiteClient
    // instances creating EncryptedSharedPreferences for the same file
    // concurrently races its keyset initialisation.
    private val pairingPrefs: SharedPreferences
        get() = pairingPrefs(appContext)

    // Active-chat state lives in the companion (audit L9): several
    // SiteClient instances exist, and per-instance single-flight let
    // two instances stream concurrently while cancelActiveChat on
    // the wrong instance no-opped.

    /** True when a pairing id from a previous sign-in is stored. */
    val hasPairing: Boolean get() = pairingId() != null

    /** True when a pairing bound to [uid] (or legacy unbound) exists. */
    fun hasPairingFor(uid: String): Boolean = pairingIdFor(uid) != null

    /** True when pairing storage had to be reset (audit M3). */
    val pairingStorageWasReset: Boolean
        get() = encryptedPrefsWasReset(PAIRING_PREFS_FILE)

    /** True when the pairing would vanish on process death (M3). */
    val pairingStorageIsMemoryOnly: Boolean
        get() = encryptedPrefsIsMemoryOnly(PAIRING_PREFS_FILE)

    /** Signed-in Firebase uid, or null. The ONLY uid trusted here. */
    private fun currentUid(): String? =
        runCatching { FirebaseAuth.getInstance().currentUser?.uid }
            .getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * Stored pairing id, or null. For header presentation and auth/me
     * comparison only — never log or display it. Prefer
     * [pairingIdFor] when the signed-in uid is known.
     */
    fun pairingId(): String? =
        runCatching { pairingPrefs.getString(KEY_PAIRING_ID, null) }
            .getOrNull()
            ?.takeIf { PAIRING_ID_RE.matches(it) }

    /** Account uid the stored pairing is bound to, or null (legacy). */
    fun pairingOwnerUid(): String? =
        runCatching { pairingPrefs.getString(KEY_PAIRING_OWNER, null) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }

    /**
     * Pairing id only if it belongs to [uid]. A legacy pairing with
     * no recorded owner is treated as belonging to the first account
     * that claims it (it was minted on this device before scoping).
     */
    fun pairingIdFor(uid: String): String? {
        val owner = pairingOwnerUid()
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
    fun clearPairingIfOwnerMismatch(uid: String): PairingScopeResult {
        val owner = pairingOwnerUid()
        return when {
            owner == null -> {
                if (pairingId() == null) {
                    PairingScopeResult.BOUND
                } else {
                    val ok = runCatching {
                        pairingPrefs.edit()
                            .putString(KEY_PAIRING_OWNER, uid)
                            .commit()
                    }.getOrDefault(false)
                    if (ok) PairingScopeResult.BOUND else PairingScopeResult.FAILED
                }
            }
            owner != uid ->
                if (clearPairing()) {
                    PairingScopeResult.CLEARED_MISMATCH
                } else {
                    PairingScopeResult.FAILED
                }
            else -> PairingScopeResult.BOUND
        }
    }

    /**
     * Forget the pairing (sign-out). Committed synchronously (audit
     * M4): process death right after sign-out must not resurrect it.
     * Returns commit success. The site keeps its own records.
     */
    fun clearPairing(): Boolean = runCatching {
        pairingPrefs.edit()
            .remove(KEY_PAIRING_ID)
            .remove(KEY_PAIRING_OWNER)
            .commit()
    }.getOrDefault(false)

    private fun storePairingId(id: String, ownerUid: String?): Boolean {
        if (!PAIRING_ID_RE.matches(id)) return false
        return runCatching {
            val editor = pairingPrefs.edit().putString(KEY_PAIRING_ID, id)
            // Owner stamp always written/removed atomically with the
            // id (audit M2): a null-uid response must not leave the
            // previous account's stamp on the new pairing.
            if (ownerUid.isNullOrBlank()) {
                editor.remove(KEY_PAIRING_OWNER)
            } else {
                editor.putString(KEY_PAIRING_OWNER, ownerUid)
            }
            editor.commit()
        }.getOrDefault(false)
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
            val expected = expectedUid ?: currentUid()
            if (expected != null) clearPairingIfOwnerMismatch(expected)
            val body = SiteJson.stringify(mapOf("idToken" to idToken))
            val request = requestBuilder("/api/google/signin", expected)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            executeJson(request) { response, json ->
                val uid = json["uid"] as? String
                if (expected != null && uid != null && uid != expected) {
                    // Server verified a different account than the one
                    // signed in locally: keep no pairing from it.
                    clearPairing()
                    return@executeJson SiteIdentity(
                        uid = uid,
                        email = json["email"] as? String,
                        name = json["name"] as? String,
                        picture = json["picture"] as? String,
                        role = json["role"] as? String,
                        pairingStored = false,
                    )
                }
                // The pairing id arrives as a cookie, not in the body.
                val fromCookie = response.headers("Set-Cookie")
                    .firstNotNullOfOrNull { header -> parsePairingCookie(header) }
                val fromBody = (json["pairingId"] as? String)
                    ?.takeIf { PAIRING_ID_RE.matches(it) }
                val storedOk = (fromCookie ?: fromBody)
                    ?.let { storePairingId(it, uid ?: expected) } ?: false
                SiteIdentity(
                    uid = uid,
                    email = json["email"] as? String,
                    name = json["name"] as? String,
                    picture = json["picture"] as? String,
                    role = json["role"] as? String,
                    pairingStored = storedOk &&
                        (uid ?: expected)?.let { hasPairingFor(it) } == true,
                )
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
        val mine = ActiveChat(call, request.sessionId)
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
                    "আগের উত্তর এখনো চলছে — শেষ হলে আবার পাঠান।",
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
                        val message = runCatching { it.body?.string() }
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
                            // thread. Overflow closes the stream
                            // instead of silently dropping text.
                            if (trySend(parsed).isFailure) {
                                close(
                                    SiteException(
                                        null,
                                        "The reply arrived too fast to show.",
                                    ),
                                )
                                return@readSseEvents false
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
            synchronized(sharedActiveChatLock) {
                if (sharedActiveChat === mine) sharedActiveChat = null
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
            sharedActiveChat.also { sharedActiveChat = null }
        } ?: return
        active.call.cancel()
        active.sessionId?.let { cancelTurn(it, active.turnId) }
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
        map: (Response, Map<String, Any?>) -> T,
    ): T {
        val response = try {
            Http.standard.newCall(request).execute()
        } catch (e: IOException) {
            throw SiteException(null, "Could not reach the server: ${e.message}", e)
        }
        response.use { resp ->
            val text = runCatching { resp.body?.string() }.getOrNull().orEmpty()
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
        )

        @Volatile
        private var sharedActiveChat: ActiveChat? = null
        private val sharedActiveChatLock = Any()

        /** The owner's deployed site (same default as core Prefs). */
        const val DEFAULT_BASE_URL: String =
            "https://website-builder-agent-1vp3.onrender.com"

        const val PAIRING_HEADER: String = "x-nexus-pairing"

        private const val PAIRING_PREFS_FILE = "site_pairing_store"

        // Shared ESP factory with corrupt-file recovery (audit M3);
        // it caches per file for the process.
        private fun pairingPrefs(context: Context): SharedPreferences =
            encryptedPrefs(context, PAIRING_PREFS_FILE)

        private const val KEY_PAIRING_ID = "pairing_id"
        private const val KEY_PAIRING_OWNER = "pairing_owner_uid"
        private const val PAIRING_COOKIE = "nexus_pair_id"

        /** Server-side shape: 128-bit random hex (server/auth.ts). */
        private val PAIRING_ID_RE = Regex("^[0-9a-f]{32}$")

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * Server error text is untrusted: strip control characters
         * and cap length before it reaches a toast (audit L5).
         */
        internal fun sanitizeServerError(raw: String?): String? {
            val cleaned = raw
                ?.filter { it >= ' ' || it == '\n' }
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

    fun parseObject(text: String): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        return parse(text) as? Map<String, Any?> ?: emptyMap()
    }

    fun parse(text: String): Any? = try {
        val parser = Parser(text)
        val value = parser.readValue()
        parser.skipWhitespace()
        if (parser.atEnd()) value else null
    } catch (e: IllegalArgumentException) {
        // Nesting deeper than MAX_DEPTH: malformed for our purposes,
        // degrade to null instead of throwing (audit L5).
        null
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
            is Number -> out.append(value.toString())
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
            if (atEnd()) return null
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

        private fun readObject(depth: Int): Map<String, Any?>? {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || text[pos] != '"') return null
                val key = readString() ?: return null
                skipWhitespace()
                if (atEnd() || text[pos] != ':') return null
                pos++
                // A JSON null value and a parse failure both read as null;
                // the key is kept either way so presence checks still work.
                map[key] = readValue(depth + 1)
                skipWhitespace()
                if (atEnd()) return null
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> return null
                }
            }
        }

        private fun readArray(depth: Int): List<Any?>? {
            pos++ // '['
            val list = mutableListOf<Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(readValue(depth + 1))
                skipWhitespace()
                if (atEnd()) return null
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> return null
                }
            }
        }

        private fun readString(): String? {
            pos++ // opening quote
            val out = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (pos >= text.length) return null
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
                                if (pos + 4 > text.length) return null
                                val hex = text.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: return null
                                out.append(code.toChar())
                                pos += 4
                            }
                            else -> return null
                        }
                    }
                    else -> out.append(ch)
                }
            }
            return null
        }

        private fun readLiteral(word: String, value: Any?): Any? {
            return if (text.startsWith(word, pos)) {
                pos += word.length
                value
            } else {
                pos = text.length // force overall parse failure
                null
            }
        }

        private fun readNumber(): Double? {
            val start = pos
            while (pos < text.length && text[pos] in "-+0123456789.eE") pos++
            if (pos == start) {
                pos = text.length
                return null
            }
            return text.substring(start, pos).toDoubleOrNull()
        }
    }
}
