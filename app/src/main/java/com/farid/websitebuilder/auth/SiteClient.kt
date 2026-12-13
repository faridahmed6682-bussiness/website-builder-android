package com.farid.websitebuilder.auth

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.farid.websitebuilder.net.Http
import com.farid.websitebuilder.net.readSseEvents
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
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
    /** "admin" or "user", decided server-side from the verified token. */
    val role: String?,
    /** True when this device now holds a stored pairing id. */
    val pairingStored: Boolean,
)

/** Answer of `GET /api/auth/me`: this device's own pairing + owner state. */
data class SiteMe(
    val pairingId: String?,
    val isOwner: Boolean,
)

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

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var activeTurnId: String? = null

    /** True when a pairing id from a previous sign-in is stored. */
    val hasPairing: Boolean get() = pairingId() != null

    /**
     * Stored pairing id, or null. For header presentation and auth/me
     * comparison only — never log or display it.
     */
    fun pairingId(): String? =
        runCatching { pairingPrefs.getString(KEY_PAIRING_ID, null) }
            .getOrNull()
            ?.takeIf { PAIRING_ID_RE.matches(it) }

    /** Forget the pairing (sign-out). The site keeps its own records. */
    fun clearPairing() {
        runCatching { pairingPrefs.edit().remove(KEY_PAIRING_ID).apply() }
    }

    private fun storePairingId(id: String) {
        if (!PAIRING_ID_RE.matches(id)) return
        runCatching { pairingPrefs.edit().putString(KEY_PAIRING_ID, id).apply() }
    }

    /**
     * Hand the Firebase ID token to the site: `POST /api/google/signin`
     * with `Authorization: Bearer <idToken>` and the token also in the
     * JSON body (`idToken`), which is what the server verifies with the
     * Admin SDK. Any stored pairing is presented so an existing pairing
     * (and its owner state / slots) is kept; the response `Set-Cookie`
     * pairing id is captured and stored encrypted either way.
     */
    suspend fun signIn(idToken: String): SiteIdentity = withContext(Dispatchers.IO) {
        val body = SiteJson.stringify(mapOf("idToken" to idToken))
        val request = requestBuilder("/api/google/signin")
            .header("Authorization", "Bearer $idToken")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        executeJson(request) { response, json ->
            // The pairing id arrives as a cookie, not in the JSON body.
            val fromCookie = response.headers("Set-Cookie")
                .firstNotNullOfOrNull { header -> parsePairingCookie(header) }
            val fromBody = (json["pairingId"] as? String)?.takeIf { PAIRING_ID_RE.matches(it) }
            (fromCookie ?: fromBody)?.let { storePairingId(it) }
            SiteIdentity(
                uid = json["uid"] as? String,
                email = json["email"] as? String,
                name = json["name"] as? String,
                picture = json["picture"] as? String,
                role = json["role"] as? String,
                pairingStored = hasPairing,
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
        activeCall = call
        activeSessionId = request.sessionId
        activeTurnId = null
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
                        trySendBlocking(SiteChatEvent.Error(message))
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
                            if (parsed is SiteChatEvent.TurnStarted) {
                                activeTurnId = parsed.turnId
                                if (parsed.sessionId != null) {
                                    activeSessionId = parsed.sessionId
                                }
                            }
                            trySendBlocking(parsed)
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
            if (activeCall === call) {
                activeCall = null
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
        val sessionId = activeSessionId
        val turnId = activeTurnId
        activeCall?.cancel()
        if (sessionId != null) {
            cancelTurn(sessionId, turnId)
        }
    }

    // -- internals ---------------------------------------------------------

    private fun requestBuilder(path: String): Request.Builder {
        val builder = Request.Builder()
            .url(base + path)
            .header("Accept", "application/json")
        pairingId()?.let { builder.header(PAIRING_HEADER, it) }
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
        response.use {
            val text = runCatching { it.body?.string() }.getOrNull().orEmpty()
            val json = SiteJson.parseObject(text)
            if (!it.isSuccessful || json["success"] == false) {
                val message = (json["error"] as? String)?.takeIf { msg -> msg.isNotBlank() }
                    ?: "Server error (${it.code})."
                throw SiteException(it.code, message)
            }
            return map(it, json)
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
                message = str("error") ?: "The turn failed.",
                isAuthError = json["isAuthError"] as? Boolean ?: false,
                isExhausted = json["isExhausted"] as? Boolean ?: false,
            )
            else -> SiteChatEvent.Unknown(type = type, rawJson = data)
        }
    }

    private fun errorMessageOf(body: String): String? =
        (SiteJson.parseObject(body)["error"] as? String)?.takeIf { it.isNotBlank() }

    companion object {
        /** The owner's deployed site (same default as core Prefs). */
        const val DEFAULT_BASE_URL: String =
            "https://website-builder-agent-1vp3.onrender.com"

        const val PAIRING_HEADER: String = "x-nexus-pairing"

        private const val PAIRING_PREFS_FILE = "site_pairing_store"

        @Volatile
        private var cachedPairingPrefs: SharedPreferences? = null

        private fun pairingPrefs(context: Context): SharedPreferences {
            cachedPairingPrefs?.let { return it }
            return synchronized(this) {
                cachedPairingPrefs ?: run {
                    val masterKey = MasterKey.Builder(context)
                        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                        .build()
                    EncryptedSharedPreferences.create(
                        context,
                        PAIRING_PREFS_FILE,
                        masterKey,
                        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                    )
                }.also { cachedPairingPrefs = it }
            }
        }

        private const val KEY_PAIRING_ID = "pairing_id"
        private const val PAIRING_COOKIE = "nexus_pair_id"

        /** Server-side shape: 128-bit random hex (server/auth.ts). */
        private val PAIRING_ID_RE = Regex("^[0-9a-f]{32}$")

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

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

    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.readValue()
        parser.skipWhitespace()
        return if (parser.atEnd()) value else null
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
