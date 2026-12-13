package com.farid.websitebuilder.net

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * One OpenAI-compatible streaming client for Gemini-compat, Groq,
 * OpenRouter and every keyless lane (R8 §0.1/§3).
 *
 * JSON is a small pure-Kotlin parser/writer ([MiniJson] below), NOT
 * org.json: org.json is a stub on the JVM unit-test classpath and throws
 * "Stub!" (standing lesson, CI #291), and no serialization dependency is
 * in the build yet. If core/Json.kt lands later, swap MiniJson for it —
 * nothing outside this file depends on it.
 */

// ---------------------------------------------------------------- models

data class ToolCall(
    val id: String,
    val name: String,
    /** Raw JSON object string, exactly as accumulated from fragments. */
    val argumentsJson: String,
)

data class ChatMessage(
    val role: String, // system | user | assistant | tool
    val content: String? = null,
    /** For role="tool": the [ToolCall.id] this result answers. */
    val toolCallId: String? = null,
    /** For role="assistant": calls being echoed back verbatim. */
    val toolCalls: List<ToolCall> = emptyList(),
    val name: String? = null,
) {
    companion object {
        fun system(text: String) = ChatMessage("system", text)
        fun user(text: String) = ChatMessage("user", text)
        fun assistant(text: String?, toolCalls: List<ToolCall> = emptyList()) =
            ChatMessage("assistant", text, toolCalls = toolCalls)
        fun toolResult(toolCallId: String, content: String) =
            ChatMessage("tool", content, toolCallId = toolCallId)
    }
}

data class ToolDef(
    val name: String,
    val description: String,
    /** JSON Schema object as a raw JSON string (lowercase types). */
    val parametersJson: String = """{"type":"object","properties":{}}""",
)

data class ChatRequest(
    val model: String,
    val messages: List<ChatMessage>,
    val tools: List<ToolDef> = emptyList(),
    /** auto | none | required */
    val toolChoice: String = "auto",
    val maxTokens: Int? = null,
    val temperature: Double? = null,
    /** low | medium | high | xhigh (xhigh is capped to high, R8 §2). */
    val reasoningEffort: String? = null,
)

data class Usage(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val totalTokens: Int? = null,
)

data class ChatResult(
    val content: String,
    val reasoning: String,
    val toolCalls: List<ToolCall>,
    val finishReason: String?,
    val usage: Usage?,
    val model: String?,
)

/**
 * Provider/transport failure. [httpStatus] is null for network/timeout.
 * [body] is already scrubbed of the API key and truncated — safe to show.
 */
class ApiException(
    val providerId: String,
    val model: String,
    val httpStatus: Int?,
    val body: String,
    val retryAfterSeconds: Long? = null,
    cause: Throwable? = null,
) : Exception(
    buildString {
        append(providerId).append('/').append(model)
        append(" failed")
        if (httpStatus != null) append(" HTTP ").append(httpStatus)
        if (body.isNotBlank()) append(": ").append(body.take(200))
    },
    cause,
) {
    val isRateLimited: Boolean get() = httpStatus == 429
    val isAuthFailure: Boolean get() = httpStatus == 401 || httpStatus == 403
    val isServerError: Boolean get() = httpStatus != null && httpStatus >= 500
    val isTransport: Boolean get() = httpStatus == null

    /** Daily-quota 429 (park to midnight Pacific) vs per-minute (R8 §6). */
    val isDailyQuota: Boolean
        get() = isRateLimited && DAILY_MARKERS.any { body.contains(it, ignoreCase = true) }

    /** 404 / model-shaped 400: this model id is dead, not the request. */
    val isModelFault: Boolean
        get() = httpStatus == 404 ||
            (httpStatus == 400 && MODEL_MARKERS.any { body.contains(it, ignoreCase = true) })

    val mentionsTools: Boolean
        get() = httpStatus == 400 && body.contains("tool", ignoreCase = true)

    private companion object {
        val DAILY_MARKERS = listOf(
            "per_day", "per day", "daily", "requests per day", "rpd", "quota exceeded for metric",
        )
        val MODEL_MARKERS = listOf(
            "model not found", "no such model", "unknown model", "invalid model",
            "model_not_found", "does not exist", "not a valid model",
        )
    }
}

/** Callbacks fire on OkHttp dispatcher threads — hop to Main in the UI layer. */
interface StreamCallback {
    fun onDelta(text: String) {}
    fun onReasoningDelta(text: String) {}
    /** Raw tool-call fragment, keyed by [index] (see R8 §3.2). */
    fun onToolCallDelta(index: Int, id: String?, name: String?, argumentsFragment: String) {}
    fun onComplete(result: ChatResult) {}
    fun onError(error: ApiException) {}
    /** User pressed Stop. Not a failure: never record a key/lane cooldown. */
    fun onCancelled() {}
}

/** Handle for cancelling an in-flight stream (Stop button). */
class CallHandle internal constructor(private val call: Call) {
    private val cancelled = AtomicBoolean(false)
    val isCancelled: Boolean get() = cancelled.get()
    fun cancel() {
        cancelled.set(true)
        call.cancel()
    }
    internal fun markCancelled(): Boolean = cancelled.get()
}

// ---------------------------------------------------------------- client

class OpenAiCompatClient(
    val provider: ProviderConfig,
    private val http: OkHttpClient = Http.streaming,
    private val discoveryHttp: OkHttpClient = Http.discovery,
) {

    /**
     * Stream one chat completion. [apiKey] is the user's own key, or null
     * for keyless lanes (AI Horde's public anon key is added automatically).
     * Tools are omitted (not an error) when the provider has no native tool
     * calling, so a chat fallback lane can still answer.
     */
    fun stream(request: ChatRequest, apiKey: String?, callback: StreamCallback): CallHandle {
        val model = Providers.bareModelId(provider.id, request.model)
        val httpRequest = buildRequest(request, model, apiKey)
        val call = http.newCall(httpRequest)
        val handle = CallHandle(call)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (handle.markCancelled()) callback.onCancelled()
                else callback.onError(
                    ApiException(provider.id, model, null, scrub(e.message ?: "network error", apiKey), cause = e),
                )
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    try {
                        if (!response.isSuccessful) {
                            callback.onError(errorFrom(response, model, apiKey))
                            return
                        }
                        val body = response.body
                            ?: throw IOException("empty response body")
                        callback.onComplete(readStream(body.source(), model, apiKey, callback, handle))
                    } catch (e: ApiException) {
                        if (handle.markCancelled()) callback.onCancelled() else callback.onError(e)
                    } catch (e: IOException) {
                        if (handle.markCancelled()) callback.onCancelled()
                        else callback.onError(
                            ApiException(provider.id, model, null, scrub(e.message ?: "stream error", apiKey), cause = e),
                        )
                    }
                }
            }
        })
        return handle
    }

    /** Coroutine form of [stream]; cancelling the coroutine cancels the call. */
    suspend fun streamSuspend(
        request: ChatRequest,
        apiKey: String?,
        onDelta: (String) -> Unit = {},
        onReasoningDelta: (String) -> Unit = {},
    ): ChatResult = suspendCancellableCoroutine { cont ->
        val handle = stream(request, apiKey, object : StreamCallback {
            override fun onDelta(text: String) = onDelta(text)
            override fun onReasoningDelta(text: String) = onReasoningDelta(text)
            override fun onComplete(result: ChatResult) {
                if (cont.isActive) cont.resume(result)
            }
            override fun onError(error: ApiException) {
                if (cont.isActive) cont.resumeWithException(error)
            }
            override fun onCancelled() {
                if (cont.isActive) cont.resumeWithException(CancellationException("cancelled"))
            }
        })
        cont.invokeOnCancellation { handle.cancel() }
    }

    /**
     * `GET {base}/models` → model ids. Blocking; call on Dispatchers.IO.
     * Used for discovery lanes and OpenRouter/Kilo free-model refresh.
     */
    fun listModels(apiKey: String?): List<String> {
        val builder = Request.Builder().url(provider.modelsUrl).get()
        authHeader(apiKey)?.let { builder.header("Authorization", it) }
        provider.extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        discoveryHttp.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) throw errorFrom(response, "", apiKey)
            val text = response.body?.string().orEmpty()
            val root = MiniJson.parse(text) as? Map<*, *> ?: return emptyList()
            val data = root["data"] as? List<*> ?: return emptyList()
            return data.mapNotNull { (it as? Map<*, *>)?.get("id") as? String }
        }
    }

    // ------------------------------------------------------------ internals

    private fun authHeader(apiKey: String?): String? {
        val key = apiKey?.takeIf { it.isNotBlank() } ?: provider.anonKey
        return key?.let { "Bearer $it" }
    }

    private fun buildRequest(request: ChatRequest, model: String, apiKey: String?): Request {
        val sendTools = request.tools.isNotEmpty() && provider.supportsTools
        val maxTokens = listOfNotNull(request.maxTokens, provider.maxTokensCap).minOrNull()
        val payload = linkedMapOf<String, Any?>(
            "model" to model,
            "messages" to request.messages.map { msg ->
                linkedMapOf<String, Any?>(
                    "role" to msg.role,
                    "content" to msg.content,
                    "name" to msg.name,
                    "tool_call_id" to msg.toolCallId,
                    "tool_calls" to msg.toolCalls.takeIf { it.isNotEmpty() }?.map { tc ->
                        linkedMapOf<String, Any?>(
                            "id" to tc.id,
                            "type" to "function",
                            "function" to linkedMapOf(
                                "name" to tc.name,
                                "arguments" to tc.argumentsJson,
                            ),
                        )
                    },
                )
            },
            "stream" to true,
            "stream_options" to if (provider.supportsStreamUsage) {
                linkedMapOf("include_usage" to true)
            } else {
                null
            },
            "tools" to if (sendTools) {
                request.tools.map { tool ->
                    linkedMapOf<String, Any?>(
                        "type" to "function",
                        "function" to linkedMapOf<String, Any?>(
                            "name" to tool.name,
                            "description" to tool.description,
                            // Validated + embedded raw; never string-escaped.
                            "parameters" to MiniJson.Raw(
                                MiniJson.stringify(MiniJson.parse(tool.parametersJson)),
                            ),
                        ),
                    )
                }
            } else {
                null
            },
            "tool_choice" to if (sendTools) request.toolChoice else null,
            "max_tokens" to maxTokens,
            "temperature" to request.temperature,
            "reasoning_effort" to request.reasoningEffort?.let {
                if (it == "xhigh") "high" else it // compat cap is high (R8 §2)
            },
        )
        val builder = Request.Builder()
            .url(provider.chatUrl)
            .header("Accept", "text/event-stream")
            .post(MiniJson.stringify(payload).toRequestBody(JSON_MEDIA))
        authHeader(apiKey)?.let { builder.header("Authorization", it) }
        provider.extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        return builder.build()
    }

    private class ToolAccumulator {
        var id: String = ""
        var name: String = ""
        val arguments = StringBuilder()
    }

    private fun readStream(
        source: okio.BufferedSource,
        model: String,
        apiKey: String?,
        callback: StreamCallback,
        handle: CallHandle,
    ): ChatResult {
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val tools = sortedMapOf<Int, ToolAccumulator>()
        var finishReason: String? = null
        var usage: Usage? = null
        var responseModel: String? = null

        readSseEvents(source, isCancelled = { handle.markCancelled() }) { event ->
            val chunk = try {
                MiniJson.parse(event.data) as? Map<*, *>
            } catch (e: IllegalArgumentException) {
                null // tolerate a malformed keepalive chunk, keep streaming
            } ?: return@readSseEvents true

            // Mid-stream error: HTTP 200 already sent (OpenRouter, R8 §3.1).
            (chunk["error"] as? Map<*, *>)?.let { err ->
                val code = (err["code"] as? Number)?.toInt()
                val message = err["message"] as? String ?: "mid-stream error"
                throw ApiException(provider.id, model, code ?: 502, scrub(message, apiKey))
            }
            (chunk["model"] as? String)?.let { responseModel = it }
            (chunk["usage"] as? Map<*, *>)?.let { u ->
                usage = Usage(
                    promptTokens = (u["prompt_tokens"] as? Number)?.toInt(),
                    completionTokens = (u["completion_tokens"] as? Number)?.toInt(),
                    totalTokens = (u["total_tokens"] as? Number)?.toInt(),
                )
            }
            val choices = chunk["choices"] as? List<*> ?: return@readSseEvents true
            val choice = choices.firstOrNull() as? Map<*, *> ?: return@readSseEvents true
            (choice["finish_reason"] as? String)?.let { finishReason = it }
            // Streaming delta, or a whole message on non-streaming-shaped lanes.
            val delta = (choice["delta"] as? Map<*, *>)
                ?: (choice["message"] as? Map<*, *>)
                ?: return@readSseEvents true

            (delta["content"] as? String)?.takeIf { it.isNotEmpty() }?.let {
                content.append(it)
                callback.onDelta(it)
            }
            val reasoningText = (delta["reasoning"] as? String)
                ?: (delta["reasoning_content"] as? String)
            reasoningText?.takeIf { it.isNotEmpty() }?.let {
                reasoning.append(it)
                callback.onReasoningDelta(it)
            }
            (delta["tool_calls"] as? List<*>)?.forEach { raw ->
                val fragment = raw as? Map<*, *> ?: return@forEach
                // Keyed by index, NOT id: id/name arrive in the first
                // fragment only; arguments arrive in pieces (R8 §3.2).
                val index = (fragment["index"] as? Number)?.toInt() ?: tools.size
                val acc = tools.getOrPut(index) { ToolAccumulator() }
                val id = fragment["id"] as? String
                val function = fragment["function"] as? Map<*, *>
                val name = function?.get("name") as? String
                val args = function?.get("arguments") as? String ?: ""
                if (!id.isNullOrEmpty()) acc.id = id
                if (!name.isNullOrEmpty()) acc.name = name
                if (args.isNotEmpty()) acc.arguments.append(args)
                callback.onToolCallDelta(index, id, name, args)
            }
            true
        }

        if (handle.markCancelled()) throw IOException("cancelled")
        return ChatResult(
            content = content.toString(),
            reasoning = reasoning.toString(),
            toolCalls = tools.values
                .filter { it.name.isNotEmpty() }
                .mapIndexed { i, acc ->
                    ToolCall(
                        id = acc.id.ifEmpty { "call_$i" },
                        name = acc.name,
                        argumentsJson = acc.arguments.toString().ifBlank { "{}" },
                    )
                },
            finishReason = finishReason,
            usage = usage,
            model = responseModel,
        )
    }

    private fun errorFrom(response: Response, model: String, apiKey: String?): ApiException {
        val raw = try {
            response.body?.string().orEmpty()
        } catch (e: IOException) {
            ""
        }
        // Prefer the provider's error.message over the raw envelope.
        val message = try {
            val root = MiniJson.parse(raw) as? Map<*, *>
            ((root?.get("error") as? Map<*, *>)?.get("message") as? String) ?: raw
        } catch (e: IllegalArgumentException) {
            raw
        }
        return ApiException(
            providerId = provider.id,
            model = model,
            httpStatus = response.code,
            body = scrub(message, apiKey).take(500),
            retryAfterSeconds = response.header("Retry-After")?.toLongOrNull(),
        )
    }

    private fun scrub(text: String, apiKey: String?): String {
        var out = text
        if (!apiKey.isNullOrBlank()) out = out.replace(apiKey, "***")
        out = out.replace(BEARER_REGEX, "Bearer ***")
        // A provider error may echo a key without the Bearer prefix, or a
        // different key than the one sent: scrub known key shapes too.
        return out.replace(KEY_SHAPE_REGEX, "***")
    }

    private companion object {
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        val BEARER_REGEX = Regex("""Bearer\s+[A-Za-z0-9._\-]{8,}""")
        val KEY_SHAPE_REGEX = Regex(
            """(AIza[0-9A-Za-z_\-]{10,}|AQ\.[0-9A-Za-z_\-]{10,}|gsk_[0-9A-Za-z]{10,}|""" +
                """sk-(or-v1-)?[0-9A-Za-z_\-]{10,}|gh[pousr]_[0-9A-Za-z]{10,}|""" +
                """github_pat_[0-9A-Za-z_]{10,})""",
        )
    }
}

// ---------------------------------------------------------------- MiniJson

/**
 * Minimal pure-Kotlin JSON parse/write. Values: Map<String,Any?>,
 * List<Any?>, String, Long, Double, Boolean, null. Null map entries are
 * omitted on write (providers reject some explicit nulls).
 */
internal object MiniJson {

    /** Pre-validated JSON embedded verbatim on write. */
    class Raw(val json: String)

    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.value()
        parser.skipWs()
        require(parser.atEnd()) { "trailing characters in JSON" }
        return value
    }

    fun stringify(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    private fun write(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is Raw -> out.append(value.json)
            is String -> writeString(out, value)
            is Boolean, is Number -> out.append(value.toString())
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((k, v) in value) {
                    if (v == null) continue
                    if (!first) out.append(',')
                    first = false
                    writeString(out, k.toString())
                    out.append(':')
                    write(out, v)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    write(out, item)
                }
                out.append(']')
            }
            else -> writeString(out, value.toString())
        }
    }

    private fun writeString(out: StringBuilder, s: String) {
        out.append('"')
        for (c in s) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
            }
        }
        out.append('"')
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos >= text.length

        fun skipWs() {
            while (pos < text.length && text[pos] in " \t\n\r") pos++
        }

        fun value(): Any? {
            skipWs()
            require(pos < text.length) { "unexpected end of JSON" }
            return when (text[pos]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> number()
            }
        }

        private fun literal(word: String, result: Any?): Any? {
            require(text.startsWith(word, pos)) { "invalid literal at $pos" }
            pos += word.length
            return result
        }

        private fun obj(): Map<String, Any?> {
            pos++ // {
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                val key = string()
                skipWs()
                require(pos < text.length && text[pos] == ':') { "expected ':' at $pos" }
                pos++
                map[key] = value()
                skipWs()
                require(pos < text.length) { "unterminated object" }
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("expected ',' or '}' at $pos")
                }
            }
        }

        private fun arr(): List<Any?> {
            pos++ // [
            val list = mutableListOf<Any?>()
            skipWs()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(value())
                skipWs()
                require(pos < text.length) { "unterminated array" }
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("expected ',' or ']' at $pos")
                }
            }
        }

        private fun string(): String {
            require(pos < text.length && text[pos] == '"') { "expected string at $pos" }
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                when (val c = text[pos++]) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(pos < text.length) { "unterminated escape" }
                        when (val e = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(pos + 4 <= text.length) { "bad \\u escape" }
                                val code = text.substring(pos, pos + 4).toIntOrNull(16)
                                    ?: throw IllegalArgumentException("bad \\u escape")
                                pos += 4
                                // Combine a surrogate pair when present.
                                if (code in 0xD800..0xDBFF &&
                                    text.startsWith("\\u", pos) && pos + 6 <= text.length
                                ) {
                                    val low = text.substring(pos + 2, pos + 6).toIntOrNull(16)
                                    if (low != null && low in 0xDC00..0xDFFF) {
                                        pos += 6
                                        sb.appendCodePoint(
                                            0x10000 + ((code - 0xD800) shl 10) + (low - 0xDC00),
                                        )
                                    } else {
                                        sb.append(code.toChar())
                                    }
                                } else {
                                    sb.append(code.toChar())
                                }
                            }
                            else -> throw IllegalArgumentException("bad escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("unterminated string")
        }

        private fun number(): Any {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            while (pos < text.length && text[pos] in "0123456789.eE+-") pos++
            val raw = text.substring(start, pos)
            require(raw.isNotEmpty() && raw != "-") { "invalid number at $start" }
            return raw.toLongOrNull() ?: raw.toDoubleOrNull()
                ?: throw IllegalArgumentException("invalid number '$raw'")
        }
    }
}
