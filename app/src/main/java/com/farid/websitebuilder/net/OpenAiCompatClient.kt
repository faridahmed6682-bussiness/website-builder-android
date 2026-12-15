package com.farid.websitebuilder.net

import java.io.IOException
import java.io.InterruptedIOException
import java.net.URLEncoder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.ceil
import java.util.concurrent.TimeUnit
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
    /**
     * Provider opaque echo payload (`extra_content`, e.g. Gemini's
     * `google.thought_signature`) as a raw JSON object string.
     * Gemini 3+ tool calling rejects the NEXT round when the
     * signature is not echoed back verbatim on the assistant
     * tool_call, so it is captured, persisted and re-sent exactly
     * as received; null on lanes that never send one.
     */
    val extraContentJson: String? = null,
)

data class ChatMessage(
    val role: String, // system | user | assistant | tool
    val content: String? = null,
    /** For role="tool": the [ToolCall.id] this result answers. */
    val toolCallId: String? = null,
    /** For role="assistant": calls being echoed back verbatim. */
    val toolCalls: List<ToolCall> = emptyList(),
    val name: String? = null,
    /** Optional data-URL screenshots attached to user messages. */
    val imageDataUrls: List<String> = emptyList(),
) {
    companion object {
        fun system(text: String) = ChatMessage("system", text)
        fun user(text: String, imageDataUrls: List<String> = emptyList()) =
            ChatMessage("user", text, imageDataUrls = imageDataUrls)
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
    /**
     * Thought-signature repair retry (Router, once, after a 400
     * naming thought_signature): stored signatures are NOT echoed
     * — Gemini gets the bypass sentinel on the first call of each
     * assistant message and no google payload on siblings, every
     * other provider gets no extra_content at all. A real but
     * invalid/mismatched signature otherwise 400s every candidate
     * the history is replayed to, identically, forever.
     */
    val repairThoughtSignatures: Boolean = false,
)

data class Usage(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val totalTokens: Int? = null,
) {
    /** True when a positive count was actually reported. */
    val hasReportedTokens: Boolean
        get() = (promptTokens ?: 0) > 0 ||
            (completionTokens ?: 0) > 0 ||
            (totalTokens ?: 0) > 0
}

/**
 * Tolerant usage parsing (slice S10). Lanes disagree on field
 * names — OpenAI `prompt_tokens`, Anthropic-shaped
 * `input_tokens`, Gemini-native `usageMetadata.promptTokenCount`
 * — and on shape: usage rides the chunk top level, inside
 * `choices[0]`, in an error envelope, as numbers or numeric
 * strings, all at once in the final chunk or split across
 * chunks (prompt early, completion late). [fromChunk] finds it
 * wherever it rode; [merge] folds split reports field-wise so a
 * later partial chunk never wipes an earlier field, and a
 * zero placeholder never wipes a real count. Counts clamp to
 * 0..[Int.MAX_VALUE]: huge/negative provider numbers must not
 * wrap into token accounting. Pure; unit-tested.
 */
internal object UsageParser {

    private val PROMPT_ALIASES = listOf(
        "prompt_tokens", "input_tokens", "promptTokenCount",
        "prompt_token_count", "input_token_count",
    )
    private val COMPLETION_ALIASES = listOf(
        "completion_tokens", "output_tokens",
        "candidatesTokenCount", "completion_token_count",
        "output_token_count",
    )
    private val TOTAL_ALIASES = listOf(
        "total_tokens", "totalTokenCount", "total_token_count",
    )
    private val USAGE_KEYS = listOf(
        "usage", "usageMetadata", "usage_metadata", "token_usage",
    )

    /** One usage object (any alias shape), or null if not a map. */
    fun parse(value: Any?): Usage? {
        val map = value as? Map<*, *> ?: return null
        fun countOf(key: String): Int? = tokenCount(map[key])
        fun firstCount(keys: List<String>): Pair<String, Int>? =
            keys.firstNotNullOfOrNull { key ->
                countOf(key)?.let { key to it }
            }
        val promptHit = firstCount(PROMPT_ALIASES)
        var prompt = promptHit?.second
        // Anthropic-shaped input excludes cache tokens; they are
        // billed input too, so fold them in — only on that shape,
        // where prompt_tokens lanes already include them.
        if (promptHit?.first == "input_tokens") {
            val cache = listOf(
                "cache_creation_input_tokens",
                "cache_read_input_tokens",
            ).mapNotNull { countOf(it) }
            if (cache.isNotEmpty()) {
                prompt = clampSum(prompt ?: 0, cache)
            }
        }
        val completionHit = firstCount(COMPLETION_ALIASES)
        var completion = completionHit?.second
        // Gemini-native candidates exclude thought tokens, which
        // the total does include: fold them into completion so
        // prompt+completion can reconcile with the total. Only
        // on that shape — OpenAI completion already counts
        // reasoning tokens.
        val thoughts = countOf("thoughtsTokenCount")
            ?: countOf("thoughts_token_count")
        if (thoughts != null &&
            (completionHit == null ||
                completionHit.first == "candidatesTokenCount")
        ) {
            completion = clampSum(completion ?: 0, listOf(thoughts))
        }
        return Usage(
            promptTokens = prompt,
            completionTokens = completion,
            totalTokens = firstCount(TOTAL_ALIASES)?.second,
        )
    }

    /**
     * Usage from a whole chunk / error envelope: top-level
     * usage keys, `error.usage`, or `choices[0].usage`, merged
     * in that order (later, more specific shapes fill gaps).
     * Null when the chunk carried no usage object at all.
     */
    fun fromChunk(chunk: Map<*, *>): Usage? {
        var merged: Usage? = null
        fun absorb(value: Any?) {
            parse(value)?.let { merged = merge(merged, it) }
        }
        for (key in USAGE_KEYS) absorb(chunk[key])
        (chunk["error"] as? Map<*, *>)?.let { error ->
            for (key in USAGE_KEYS) absorb(error[key])
        }
        val choice = (chunk["choices"] as? List<*>)
            ?.firstOrNull() as? Map<*, *>
        if (choice != null) {
            for (key in USAGE_KEYS) absorb(choice[key])
        }
        return merged
    }

    /**
     * Field-wise merge of two reports for ONE attempt: a later
     * non-null field wins, except a zero placeholder never
     * overwrites a positive count already seen (lanes emit
     * `"usage":{...0}` early, then the real final chunk — and
     * some emit the real counts early, then a zeroed trailer).
     */
    fun merge(old: Usage?, new: Usage?): Usage? {
        if (old == null) return new
        if (new == null) return old
        fun field(a: Int?, b: Int?): Int? = when {
            b == null -> a
            b == 0 && (a ?: 0) > 0 -> a
            else -> b
        }
        return Usage(
            promptTokens = field(old.promptTokens, new.promptTokens),
            completionTokens = field(
                old.completionTokens, new.completionTokens,
            ),
            totalTokens = field(old.totalTokens, new.totalTokens),
        )
    }

    private fun clampSum(base: Int, parts: List<Int>): Int {
        var sum = base.toLong().coerceAtLeast(0L)
        for (part in parts) {
            sum += part.toLong().coerceAtLeast(0L)
            if (sum >= Int.MAX_VALUE) return Int.MAX_VALUE
        }
        return sum.toInt()
    }

    private fun tokenCount(value: Any?): Int? = when (value) {
        is Number -> value.toDouble()
            .takeIf { it.isFinite() }
            ?.let {
                it.coerceIn(0.0, Int.MAX_VALUE.toDouble()).toInt()
            }
        is String -> value.trim().toDoubleOrNull()
            ?.takeIf { it.isFinite() }
            ?.let {
                it.coerceIn(0.0, Int.MAX_VALUE.toDouble()).toInt()
            }
        else -> null
    }
}

data class ChatResult(
    val content: String,
    val reasoning: String,
    val toolCalls: List<ToolCall>,
    val finishReason: String?,
    val usage: Usage?,
    val model: String?,
    /**
     * Site-free only: the lane that actually served, from the
     * proxy's X-Free-Lane header (validated against the registry;
     * the server walk may land on a different lane than the
     * requested free:<lane>). Null on every other provider and
     * when the header is absent/invalid. Router credits this
     * lane (label + success) instead of the requested one.
     */
    val servedLane: String? = null,
    /**
     * Site-free only: X-Free-Model (upstream model id), retained
     * only when model-id-shaped and free of every credential this
     * client presents (key, anon key, pairing header value).
     */
    val servedModel: String? = null,
)

/**
 * The local key pool refused to lease the exact key about to be sent
 * (parked/over-budget between Router selection and send, or the
 * account changed). Thrown by the recording interceptor BEFORE any
 * network traffic: the prompt never left the phone and the provider
 * is blameless. Typed (not a plain [java.io.IOException]) so the
 * client can mark it [ApiException.isLocalKeyRefusal] and the Router
 * skips only that key instead of misclassifying it as a transport
 * failure and dropping the whole provider for the turn (net H1).
 */
class LocalKeyRefusalException(message: String) :
    java.io.IOException(message)

/**
 * Provider/transport failure. [httpStatus] is null for network/timeout.
 * [body] is already scrubbed of every presented credential
 * (key, anon key, pairing/extra-header values) and truncated
 * — safe to show.
 */
class ApiException(
    val providerId: String,
    val model: String,
    val httpStatus: Int?,
    val body: String,
    val retryAfterSeconds: Long? = null,
    cause: Throwable? = null,
    /** Local Router deadline, not a provider fault: never park for it (M3). */
    val isLocalDeadline: Boolean = false,
    /**
     * Local request-build failure (invalid tool schema, malformed
     * URL), not a provider fault (pass-3 M11): Router aborts the
     * turn immediately and parks nothing, instead of walking every
     * candidate into the same local bug.
     */
    val isLocalRequest: Boolean = false,
    /**
     * Local key-pool refusal ([LocalKeyRefusalException]): this one
     * key could not be leased, nothing was sent. Router skips only
     * this key — no park, no transport-provider mark, reservation
     * refunded (net H1).
     */
    val isLocalKeyRefusal: Boolean = false,
    /**
     * A trains-on-prompts lane was actually sent the prompt before
     * this failure (pass-5 L10). Router sets it on exit paths that
     * propagate the exception itself (local-request abort), where
     * no RoutedResult/Partial/NoProvider wrapper carries the label.
     */
    var trainsOnPrompts: Boolean = false,
    /**
     * Tokens the provider reported for this failed attempt
     * (slice S10): a mid-stream error after a usage chunk, or
     * an error envelope carrying usage, still consumed quota.
     * The Router records it at its usage seam; null when the
     * provider reported none.
     */
    val usage: Usage? = null,
    /**
     * Provider error code (`error.code`), retained verbatim when
     * it is a short token-shaped string (site-free exhaustion
     * codes FREE_TIER_* / rate_limit_exceeded / upstream_error /
     * upstream_bad_request decide Router's provider park — the
     * message alone cannot: a lane 429 and a post-walk 429 read
     * alike). Null when absent, non-string, or not token-shaped;
     * never an echoed credential (dropped if it contains the
     * key, the anon key, or any extra-header value — the
     * site-free pairing credential rides in extraHeaders while
     * Router passes a null key on keyless lanes).
     */
    val errorCode: String? = null,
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
    val isTransport: Boolean
        get() = httpStatus == null && !isLocalDeadline &&
            !isLocalKeyRefusal

    /**
     * Daily-quota 429 (park to midnight Pacific) vs per-minute (R8 §6).
     * Gemini uses "Quota exceeded for metric: ..." for BOTH, so that
     * phrase alone must never classify daily (H1): the quotaId retained
     * in [body] by errorFrom ("...PerDay..." / "...PerMinute...") and
     * explicit per-day wording decide, and any per-minute signal wins.
     */
    val isDailyQuota: Boolean
        get() = isRateLimited &&
            PER_MINUTE_MARKERS.none { body.contains(it, ignoreCase = true) } &&
            DAILY_MARKERS.any { body.contains(it, ignoreCase = true) }

    /** 404 / model-shaped 400: this model id is dead, not the request. */
    val isModelFault: Boolean
        get() = httpStatus == 404 ||
            (httpStatus == 400 && MODEL_MARKERS.any { body.contains(it, ignoreCase = true) })

    /**
     * Tool-support-shaped 400 only (M10): a bare "tool" substring also
     * matches context-length errors mentioning tool results, and the
     * bare retry would silently drop tool calling for the turn.
     */
    val mentionsTools: Boolean
        get() = httpStatus == 400 &&
            TOOL_MARKERS.any { body.contains(it, ignoreCase = true) }

    /**
     * Thought-signature-shaped 400: the echoed (or missing)
     * google.thought_signature was rejected. History-shaped, not
     * key/model/lane-shaped — Router retries once with signatures
     * stripped/sentinel ([ChatRequest.repairThoughtSignatures])
     * instead of walking every candidate into the same 400.
     */
    val mentionsThoughtSignature: Boolean
        get() = httpStatus == 400 &&
            THOUGHT_SIGNATURE_MARKERS.any {
                body.contains(it, ignoreCase = true)
            }

    /**
     * Invalid/expired key reported as 400/403, not 401 (M9).
     * Unrecognised, it read as a request fault: the candidate was
     * skipped, healthy keys on the same model were never tried,
     * and the dead key stayed first for every later model/turn.
     */
    val isInvalidKey: Boolean
        get() = (httpStatus == 400 || httpStatus == 403) &&
            INVALID_KEY_MARKERS.any { body.contains(it, ignoreCase = true) }

    /**
     * Multimodal/image-input rejection (400/415/422): allows Router
     * to retry once with text-only content when a candidate model
     * does not accept image_url parts.
     */
    val mentionsImage: Boolean
        get() = httpStatus in setOf(400, 415, 422) &&
            IMAGE_MARKERS.any { body.contains(it, ignoreCase = true) }

    private companion object {
        val DAILY_MARKERS = listOf(
            "per_day", "perday", "per day", "per-day", "daily",
            "requests per day", "rpd",
        )
        val PER_MINUTE_MARKERS = listOf(
            "per_minute", "perminute", "per minute", "per-minute",
            "requests per minute", "rpm",
        )
        val MODEL_MARKERS = listOf(
            "model not found", "no such model", "unknown model", "invalid model",
            "model_not_found", "not a valid model", "model does not exist",
            "model doesn't exist", "no endpoints found for",
            "unsupported model", "model unavailable", "model is not available",
        )
        val TOOL_MARKERS = listOf(
            "tools are not supported", "tool_choice", "unknown field: tools",
            "does not support tools", "tools not supported",
            "tool calling is not supported", "function calling is not supported",
            "unsupported parameter: tools", "tools is not supported",
            "tool use is not supported", "tools are unsupported",
            "doesn't support tool", "does not support tool",
            "function calling is unsupported",
            "unknown field: parallel_tool_calls",
        )
        val THOUGHT_SIGNATURE_MARKERS = listOf(
            "thought_signature", "thoughtsignature",
            "thought signature",
        )
        val IMAGE_MARKERS = listOf(
            "image_url", "multimodal", "vision", "image input",
            "does not support image", "images are not supported",
            "unsupported image", "image is not supported",
        )
        val INVALID_KEY_MARKERS = listOf(
            "api_key_invalid", "api key not valid", "invalid api key",
            "incorrect api key", "invalid_api_key", "api key invalid",
            "api key expired", "expired api key", "api key revoked",
            "api key disabled", "key is invalid", "invalid key",
            "key not valid", "invalid credentials",
            "credentials are invalid",
        )
    }
}

/** Callbacks fire on OkHttp dispatcher threads — hop to Main in the UI layer. */
interface StreamCallback {
    fun onDelta(text: String) {}
    fun onReasoningDelta(text: String) {}
    /** Raw tool-call fragment, keyed by [index] (see R8 §3.2). */
    fun onToolCallDelta(index: Int, id: String?, name: String?, argumentsFragment: String) {}
    /** Any wire activity incl. SSE keepalives (pass-3 M3 idle deadline). */
    fun onActivity() {}
    fun onComplete(result: ChatResult) {}
    fun onError(error: ApiException) {}
    /** User pressed Stop. Not a failure: never record a key/lane cooldown. */
    fun onCancelled() {}
}

/** Handle for cancelling an in-flight stream (Stop button). */
class CallHandle internal constructor(private val call: Call?) {
    private val cancelled = AtomicBoolean(false)
    val isCancelled: Boolean get() = cancelled.get()
    fun cancel() {
        cancelled.set(true)
        call?.cancel()
    }
    internal fun markCancelled(): Boolean = cancelled.get()
}

// ---------------------------------------------------------------- client

class OpenAiCompatClient(
    val provider: ProviderConfig,
    http: OkHttpClient = Http.streaming,
    private val discoveryHttp: OkHttpClient = Http.discovery,
) {
    /** Streaming client, with the provider's read-idle override (M4). */
    private val http: OkHttpClient = provider.readTimeoutSec?.let { sec ->
        http.newBuilder().readTimeout(sec.toLong(), TimeUnit.SECONDS).build()
    } ?: http

    /**
     * IOException -> ApiException, preserving the local key-refusal
     * shape (net H1): a pool refusal must never read as transport.
     */
    private fun ioError(
        model: String,
        apiKey: String?,
        e: java.io.IOException,
        fallback: String,
    ): ApiException = ApiException(
        provider.id, model, null,
        scrub(e.message ?: fallback, apiKey), cause = e,
        isLocalKeyRefusal = e is LocalKeyRefusalException,
    )

    /**
     * Stream one chat completion. [apiKey] is the user's own key, or null
     * for keyless lanes (AI Horde's public anon key is added automatically).
     * Tools are omitted (not an error) when the provider has no native tool
     * calling, so a chat fallback lane can still answer.
     */
    fun stream(request: ChatRequest, apiKey: String?, callback: StreamCallback): CallHandle {
        val model = Providers.bareModelId(provider.id, request.model)
        // Exactly one terminal callback, and a terminal callback that
        // itself throws must not escape onto OkHttp's dispatcher thread
        // (or, via streamSuspend, leave the continuation unresumed).
        val terminated = AtomicBoolean(false)
        fun deliverCancelled() {
            if (!terminated.compareAndSet(false, true)) return
            try {
                callback.onCancelled()
            } catch (e: RuntimeException) {
                // Nowhere left to report it: the stream is already over.
            }
        }
        fun deliverError(error: ApiException) {
            if (!terminated.compareAndSet(false, true)) return
            try {
                callback.onError(error)
            } catch (e: RuntimeException) {
                // As above: swallowing beats crashing the dispatcher.
            }
        }
        fun deliverComplete(result: ChatResult) {
            if (!terminated.compareAndSet(false, true)) return
            try {
                callback.onComplete(result)
            } catch (e: RuntimeException) {
                // Result was delivered; do not follow it with onError.
            }
        }
        // Request construction can throw (invalid tool schema JSON,
        // malformed provider URL): deliver via onError, never throw
        // synchronously out of stream() and escape Router fallback (M15).
        val call = try {
            http.newCall(buildRequest(request, model, apiKey))
        } catch (e: RuntimeException) {
            val error = ApiException(
                provider.id, model, 400,
                scrub("invalid request: ${e.message ?: e.javaClass.simpleName}", apiKey),
                cause = e,
                isLocalRequest = true,
            )
            val failedHandle = CallHandle(null)
            try {
                http.dispatcher.executorService.execute {
                    // Pass-3 L5: a handle cancelled before this runs
                    // must not receive onError after cancel.
                    if (!failedHandle.isCancelled) deliverError(error)
                }
            } catch (rejected: RuntimeException) {
                if (!failedHandle.isCancelled) deliverError(error)
            }
            return failedHandle
        }
        val handle = CallHandle(call)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                try {
                    if (handle.markCancelled()) deliverCancelled()
                    else deliverError(ioError(model, apiKey, e, "network error"))
                } catch (failure: RuntimeException) {
                    deliverError(
                        ApiException(provider.id, model, null, "network error", cause = failure),
                    )
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    try {
                        if (!response.isSuccessful) {
                            deliverError(errorFrom(response, model, apiKey))
                            return
                        }
                        val body = response.body
                            ?: throw IOException("empty response body")
                        deliverComplete(
                            readStream(
                                body.source(), model, apiKey, callback, handle,
                                response.header("Content-Type"),
                            ).copy(
                                servedLane = servedLaneFrom(response),
                                servedModel = servedModelFrom(
                                    response, apiKey,
                                ),
                            ),
                        )
                    } catch (e: ApiException) {
                        if (handle.markCancelled()) deliverCancelled() else deliverError(e)
                    } catch (e: IOException) {
                        if (handle.markCancelled()) deliverCancelled()
                        else deliverError(ioError(model, apiKey, e, "stream error"))
                    } catch (e: RuntimeException) {
                        // A delta/tool callback (or a malformed chunk shape
                        // the parser did not anticipate) threw. Without
                        // this, the exception escaped onResponse and no
                        // terminal callback ever fired: streamSuspend
                        // hung until its outer timeout. Abort the call
                        // and terminate with onError instead.
                        if (handle.markCancelled() || e is CancellationException) {
                            deliverCancelled()
                        } else {
                            call.cancel()
                            deliverError(
                                ApiException(
                                    provider.id,
                                    model,
                                    if (response.isSuccessful) null else response.code,
                                    scrub("stream failed: ${e.message ?: e.javaClass.simpleName}", apiKey),
                                    cause = e,
                                ),
                            )
                        }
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
        onToolCallDelta: (
            index: Int,
            id: String?,
            name: String?,
            argumentsFragment: String,
        ) -> Unit = { _, _, _, _ -> },
        onActivity: () -> Unit = {},
    ): ChatResult = suspendCancellableCoroutine { cont ->
        val handle = stream(request, apiKey, object : StreamCallback {
            override fun onDelta(text: String) = onDelta(text)
            override fun onReasoningDelta(text: String) = onReasoningDelta(text)
            override fun onToolCallDelta(
                index: Int,
                id: String?,
                name: String?,
                argumentsFragment: String,
            ) = onToolCallDelta(index, id, name, argumentsFragment)
            override fun onActivity() = onActivity()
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
     * `GET {base}/models` -> model ids. Blocking; call on Dispatchers.IO.
     * Used for discovery lanes and OpenRouter/Kilo free-model refresh.
     * Every failure leaves as [ApiException] (L10): transport as
     * httpStatus=null, a malformed provider URL as a local-request
     * 400 — never a raw IOException for callers to miss.
     */
    fun listModels(apiKey: String?): List<String> {
        val response = try {
            discoveryHttp.newCall(buildModelsRequest(apiKey)).execute()
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            throw ioError("", apiKey, e, "network error")
        } catch (e: RuntimeException) {
            // Pass-5 L10: contract is ApiException-only.
            throw ApiException(
                provider.id, "", null, "models list failed", cause = e,
            )
        }
        response.use { return parseModels(it, apiKey) }
    }

    /**
     * Cancellable [listModels] (pass-3 M8): coroutine cancellation
     * cancels the OkHttp call, so a Router deadline actually stops
     * the discovery fetch instead of suspending past it while a
     * blocking execute() runs to its own timeout.
     */
    suspend fun listModelsSuspend(apiKey: String?): List<String> =
        suspendCancellableCoroutine { cont ->
            val call = try {
                discoveryHttp.newCall(buildModelsRequest(apiKey))
            } catch (e: ApiException) {
                if (cont.isActive) cont.resumeWithException(e)
                return@suspendCancellableCoroutine
            } catch (e: RuntimeException) {
                if (cont.isActive) {
                    cont.resumeWithException(
                        ApiException(
                            provider.id, "", null,
                            "models list failed", cause = e,
                        ),
                    )
                }
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation { call.cancel() }
            try {
                call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(
                            ioError("", apiKey, e, "network error"),
                        )
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val models = response.use { parseModels(it, apiKey) }
                        if (cont.isActive) cont.resume(models)
                    } catch (e: ApiException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    } catch (e: IOException) {
                        // Pass-4 M8: an IOException escaping the
                        // OkHttp callback left the continuation
                        // unresumed forever.
                        if (cont.isActive) {
                            cont.resumeWithException(
                                ioError("", apiKey, e, "network error"),
                            )
                        }
                    } catch (e: RuntimeException) {
                        if (cont.isActive) {
                            cont.resumeWithException(
                                ApiException(
                                    provider.id, "", null,
                                    "models list failed", cause = e,
                                ),
                            )
                        }
                    }
                }
                })
            } catch (e: RuntimeException) {
                // Pass-5 L10: enqueue itself can throw Runtime.
                if (cont.isActive) {
                    cont.resumeWithException(
                        ApiException(
                            provider.id, "", null,
                            "models list failed", cause = e,
                        ),
                    )
                }
            }
        }

    private fun buildModelsRequest(apiKey: String?): Request = try {
        val builder = Request.Builder().url(provider.modelsUrl).get()
        authHeader(apiKey)?.let { builder.header("Authorization", it) }
        provider.extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        builder.build()
    } catch (e: IllegalArgumentException) {
        throw ApiException(
            provider.id, "", 400,
            scrub("invalid models URL: ${e.message}", apiKey), cause = e,
            isLocalRequest = true,
        )
    }

    private fun parseModels(response: Response, apiKey: String?): List<String> {
        if (!response.isSuccessful) throw errorFrom(response, "", apiKey)
        // Capped read: body.string() on a hostile/buggy lane buffers
        // without bound. peekBody reads at most cap+1 bytes, so an
        // oversized catalog is refused without ever holding it all.
        // Pass-4 M8: body-read IOException (drop after headers)
        // leaves as ApiException like every other failure (L10).
        val peeked = try {
            response.peekBody(MAX_MODELS_BODY_BYTES + 1L)
        } catch (e: IOException) {
            throw ApiException(
                provider.id, "", null,
                scrub(e.message ?: "network error", apiKey), cause = e,
            )
        }
        val bytes = try {
            peeked.bytes()
        } catch (e: IOException) {
            throw ApiException(
                provider.id, "", null,
                scrub(e.message ?: "network error", apiKey), cause = e,
            )
        }
        if (bytes.size > MAX_MODELS_BODY_BYTES) {
            throw ApiException(
                provider.id, "", 502,
                "models list exceeded $MAX_MODELS_BODY_BYTES bytes",
            )
        }
        // Pass-5 L10: a bogus charset label must not escape as a
        // raw RuntimeException; fall back to UTF-8.
        val charset = try {
            peeked.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        } catch (e: RuntimeException) {
            Charsets.UTF_8
        }
        val text = String(bytes, charset)
        // A 200 with a non-JSON body (HTML error/login page) is a
        // provider failure: ApiException 502, never MiniJson's
        // IllegalArgumentException (which crashed the health probe).
        val root = try {
            MiniJson.parse(text) as? Map<*, *> ?: return emptyList()
        } catch (e: IllegalArgumentException) {
            throw ApiException(
                provider.id, "", 502,
                scrub(
                    "models list returned HTTP ${response.code} with a non-JSON body",
                    apiKey,
                ),
                cause = e,
            )
        }
        val data = root["data"] as? List<*> ?: return emptyList()
        return data.asSequence()
            .mapNotNull { (it as? Map<*, *>)?.get("id") as? String }
            .filter {
                it.isNotBlank() && it.length <= MAX_MODEL_ID_CHARS &&
                    // Pass-4 L8: no control chars into park ids/UI.
                    it.none { c -> c.isISOControl() }
            }
            .take(MAX_MODELS)
            .toList()
    }

    // ------------------------------------------------------------ internals

    private fun authHeader(apiKey: String?): String? {
        // Keyless lanes never receive a caller-supplied key (L5): one
        // future caller mistake must not send a user key to Kilo etc.
        val key = if (provider.keyless) {
            provider.anonKey
        } else {
            apiKey?.takeIf { it.isNotBlank() }
        }
        return key?.let { "Bearer $it" }
    }

    /** Parsed stored extra_content object, or null when absent/corrupt/oversized. */
    private fun extraContentMap(tc: ToolCall): Map<*, *>? =
        tc.extraContentJson
            ?.takeIf { it.length <= MAX_EXTRA_CONTENT_CHARS }
            ?.let { raw ->
                runCatching { MiniJson.parse(raw) as? Map<*, *> }
                    .getOrNull()
            }

    /**
     * The signature where Gemini actually looks:
     * extra_content.google.thought_signature (camelCase tolerated).
     * A top-level thought_signature does NOT count — Gemini
     * ignores it there and still 400s.
     */
    private fun googleThoughtSignature(tc: ToolCall): String? {
        val extra = extraContentMap(tc) ?: return null
        val google = extra["google"] as? Map<*, *> ?: return null
        return listOf(
            google["thought_signature"] as? String,
            google["thoughtSignature"] as? String,
        ).firstOrNull { !it.isNullOrBlank() }
    }

    /** True when [tc] carries a usable Gemini thought_signature. */
    private fun hasThoughtSignature(tc: ToolCall): Boolean {
        val extra = extraContentMap(tc) ?: return false
        val google = extra["google"] as? Map<*, *>
        return listOf(
            google?.get("thought_signature") as? String,
            google?.get("thoughtSignature") as? String,
            extra["thought_signature"] as? String,
            extra["thoughtSignature"] as? String,
        ).any { !it.isNullOrBlank() }
    }

    /**
     * [extra] without the google payload / bare thought signature:
     * only Gemini validates (or understands) that shape, and strict
     * non-Gemini lanes 400 on the unknown google field or try to
     * validate a signature they never issued. Other opaque keys
     * echo verbatim; nothing left means no extra_content at all.
     */
    private fun strippedGoogleExtra(
        extra: Map<*, *>?,
    ): MiniJson.Raw? {
        if (extra == null) return null
        val kept = LinkedHashMap<String, Any?>()
        extra.forEach { (k, v) ->
            if (k is String && k != "google" &&
                k != "thought_signature" && k != "thoughtSignature"
            ) {
                kept[k] = v
            }
        }
        if (kept.isEmpty()) return null
        return MiniJson.Raw(
            MiniJson.stringify(kept, includeNulls = true),
        )
    }

    /**
     * extra_content to send for [tc]. Real signatures echo verbatim
     * to Gemini only; non-Gemini lanes get the google payload
     * stripped ([strippedGoogleExtra]), and a [repair] retry echoes
     * no stored signature at all (sentinel/stripped, see below).
     * When [injectSentinel] (Gemini, and the FIRST call of this
     * assistant message has no google.thought_signature — history
     * produced by another
     * lane, a sanitised/legacy row, or a dropped oversized echo),
     * Google's documented bypass sentinel rides on the FIRST call
     * only: Gemini 3 otherwise 400s the whole request ("Function
     * call is missing a thought_signature in functionCall parts"),
     * and parallel sibling calls arrive unsigned and must be
     * returned unsigned, so they are never given a signature here.
     */
    private fun extraContentFor(
        tc: ToolCall,
        injectSentinel: Boolean,
        repair: Boolean = false,
        isFirst: Boolean = false,
    ): MiniJson.Raw? {
        val extra = extraContentMap(tc)
        if (repair) {
            // One-shot repair after a thought_signature 400: the
            // stored echo is suspect, so none of it rides again.
            // Gemini still needs the first part signed — sentinel
            // only, siblings stripped; non-Gemini gets nothing.
            if (provider.id != Providers.GEMINI.id) return null
            if (!isFirst) return strippedGoogleExtra(extra)
            return MiniJson.Raw(
                MiniJson.stringify(
                    mapOf(
                        "google" to mapOf(
                            "thought_signature" to
                                THOUGHT_SIGNATURE_SENTINEL,
                        ),
                    ),
                ),
            )
        }
        if (provider.id != Providers.GEMINI.id) {
            // Never send google extra_content to a non-Gemini lane
            // (see strippedGoogleExtra), sentinel included.
            return strippedGoogleExtra(extra)
        }
        if (!injectSentinel) {
            if (extra == null) return null
            // Normalise a camelCase thoughtSignature (some lanes)
            // to the snake_case shape Gemini's OpenAI-compat
            // surface validates; everything else echoes verbatim.
            val google = extra["google"] as? Map<*, *>
            val camel = (google?.get("thoughtSignature") as? String)
                ?.takeIf { it.isNotBlank() }
            val snake = (google?.get("thought_signature") as? String)
                ?.takeIf { it.isNotBlank() }
            if (camel == null || snake != null) {
                return MiniJson.Raw(
                    MiniJson.stringify(extra, includeNulls = true),
                )
            }
            val merged = LinkedHashMap<String, Any?>()
            extra.forEach { (k, v) -> if (k is String) merged[k] = v }
            val mergedGoogle = LinkedHashMap<String, Any?>()
            google.forEach { (k, v) ->
                if (k is String && k != "thoughtSignature") {
                    mergedGoogle[k] = v
                }
            }
            mergedGoogle["thought_signature"] = camel
            merged["google"] = mergedGoogle
            return MiniJson.Raw(
                MiniJson.stringify(merged, includeNulls = true),
            )
        }
        val merged = LinkedHashMap<String, Any?>()
        extra?.forEach { (k, v) -> if (k is String) merged[k] = v }
        val google = LinkedHashMap<String, Any?>()
        (merged["google"] as? Map<*, *>)?.forEach { (k, v) ->
            if (k is String) google[k] = v
        }
        // Fold a top-level signature (some lanes) into google.*,
        // where Gemini validates it; sentinel only when the first
        // call has no real signature in any shape.
        google["thought_signature"] = listOf(
            extra?.get("thought_signature") as? String,
            extra?.get("thoughtSignature") as? String,
        ).firstOrNull { !it.isNullOrBlank() }
            ?: THOUGHT_SIGNATURE_SENTINEL
        google.remove("thoughtSignature")
        merged.remove("thought_signature")
        merged.remove("thoughtSignature")
        merged["google"] = google
        return MiniJson.Raw(
            MiniJson.stringify(merged, includeNulls = true),
        )
    }

    private fun buildRequest(request: ChatRequest, model: String, apiKey: String?): Request {
        val sendTools = request.tools.isNotEmpty() && provider.supportsTools
        // Always send a finite max_tokens: omitting it lets a lane
        // generate (and bill quota for) an unbounded reply, which the
        // accumulator caps then have to kill mid-stream. An explicit
        // caller value wins (clamped to a sane ceiling); the provider
        // cap still applies on top of either.
        val requestedMaxTokens = request.maxTokens
            ?.takeIf { it > 0 }
            ?.coerceAtMost(MAX_MAX_TOKENS)
            ?: DEFAULT_MAX_TOKENS
        val maxTokens = minOf(
            requestedMaxTokens,
            provider.maxTokensCap ?: requestedMaxTokens,
        )
        val payload = linkedMapOf<String, Any?>(
            "model" to model,
            "messages" to request.messages.map { msg ->
                // Gemini 400 guard (see extraContentFor): the
                // validator requires the FIRST functionCall part
                // signed, so a first call without
                // google.thought_signature gets the sentinel (or
                // its folded top-level signature) even when a
                // parallel sibling is signed. Other providers
                // never see it.
                val injectSentinel =
                    provider.id == Providers.GEMINI.id &&
                        msg.toolCalls.isNotEmpty() &&
                        googleThoughtSignature(msg.toolCalls.first()) == null
                val encodedContent: Any? =
                    if (msg.role == "user" && msg.imageDataUrls.isNotEmpty()) {
                        buildList {
                            add(
                                linkedMapOf<String, Any?>(
                                    "type" to "text",
                                    "text" to msg.content.orEmpty(),
                                ),
                            )
                            msg.imageDataUrls.forEach { url ->
                                add(
                                    linkedMapOf<String, Any?>(
                                        "type" to "image_url",
                                        "image_url" to linkedMapOf("url" to url),
                                    ),
                                )
                            }
                        }
                    } else {
                        msg.content
                    }
                linkedMapOf<String, Any?>(
                    "role" to msg.role,
                    "content" to encodedContent,
                    "name" to msg.name,
                    "tool_call_id" to msg.toolCallId,
                    "tool_calls" to msg.toolCalls.takeIf { it.isNotEmpty() }
                        ?.mapIndexed { index, tc ->
                            linkedMapOf<String, Any?>(
                                "id" to tc.id,
                                "type" to "function",
                                "function" to linkedMapOf(
                                    "name" to tc.name,
                                    "arguments" to tc.argumentsJson,
                                ),
                                // Opaque provider echo (Gemini
                                // thought_signature): re-validated
                                // as a JSON object before it rides
                                // again; a corrupt stored value is
                                // dropped, never sent as invalid
                                // JSON (sentinel path replaces it).
                                "extra_content" to extraContentFor(
                                    tc,
                                    injectSentinel = injectSentinel &&
                                        index == 0 &&
                                        !request.repairThoughtSignatures,
                                    repair =
                                        request.repairThoughtSignatures,
                                    isFirst = index == 0,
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
            "tool_choice" to if (sendTools) {
                request.toolChoice.takeIf { it in TOOL_CHOICES } ?: "auto"
            } else {
                null
            },
            "max_tokens" to maxTokens,
            // NaN/Infinity would be written verbatim as invalid JSON
            // (M15): drop non-finite, clamp to the sane range.
            "temperature" to request.temperature
                ?.takeIf { it.isFinite() }
                ?.coerceIn(0.0, 2.0),
            "reasoning_effort" to request.reasoningEffort
                ?.takeIf { it in REASONING_EFFORTS }
                ?.let {
                    when {
                        it == "xhigh" -> "high" // compat cap is high (R8 §2)
                        // Gemini compat rejects "minimal" (pass-5 L8
                        // residual); low is the nearest accepted.
                        it == "minimal" &&
                            provider.id == Providers.GEMINI.id -> "low"
                        else -> it
                    }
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

    /**
     * Tool-call argument accumulation without quadratic re-parsing
     * (M13): JSON completeness is tracked incrementally as fragments
     * append, and structured (object) arguments merge into a retained
     * map that is stringified once, on demand — not per fragment.
     */
    private class ToolAccumulator {
        var id: String = ""
        var name: String = ""
        var extraContentJson: String? = null
        private val arguments = StringBuilder()
        private var structured: LinkedHashMap<String, Any?>? = null
        // Per-key approximate serialized sizes (pass-3 M5): the
        // retained map's total is tracked incrementally, so many
        // small partial-object fragments cannot grow it past the
        // cap unseen, and cumulative snapshots only pay for the
        // keys they actually change.
        private val structuredKeySizes = mutableMapOf<String, Int>()
        private var structuredEstimate = 0

        // Incremental completeness scanner state. A stack of
        // expected closers (pass-3 L5): mismatched brackets like
        // `{]` are invalid, never "complete".
        private val closers = ArrayDeque<Char>()
        private var inString = false
        private var escaped = false
        private var topClosed = false
        private var invalid = false

        /** True once a whole top-level JSON value has closed. */
        val isComplete: Boolean
            get() = structured != null || (topClosed && !invalid)

        val lengthEstimate: Int
            get() = if (structured != null) structuredEstimate else arguments.length

        private fun feed(text: String) {
            for (c in text) {
                if (invalid) return
                if (topClosed) {
                    if (!c.isWhitespace()) invalid = true
                    continue
                }
                if (inString) {
                    when {
                        escaped -> escaped = false
                        c == '\\' -> escaped = true
                        c == '"' -> {
                            inString = false
                            if (closers.isEmpty()) topClosed = true
                        }
                    }
                    continue
                }
                when (c) {
                    '"' -> inString = true
                    '{' -> closers.addLast('}')
                    '[' -> closers.addLast(']')
                    '}', ']' -> {
                        if (closers.isEmpty() || closers.removeLast() != c) {
                            invalid = true
                        } else if (closers.isEmpty()) {
                            topClosed = true
                        }
                    }
                }
            }
        }

        private fun resetScanner() {
            closers.clear()
            inString = false
            escaped = false
            topClosed = false
            invalid = false
            feed(arguments.toString())
        }

        fun appendText(text: String) {
            materialize()
            arguments.append(text)
            feed(text)
        }

        fun replaceText(text: String) {
            structured = null
            structuredKeySizes.clear()
            structuredEstimate = 0
            arguments.setLength(0)
            arguments.append(text)
            resetScanner()
        }

        /**
         * Merge a structured object fragment into the retained map
         * (partial-object fragments / cumulative snapshots). Returns
         * the new length estimate, accumulated per key (M5); the
         * exact length is enforced when [materialize] runs.
         */
        fun mergeStructured(map: Map<*, *>): Int {
            val current = structured ?: run {
                if (arguments.isBlank()) {
                    LinkedHashMap()
                } else {
                    val existing = try {
                        MiniJson.parse(arguments.toString()) as? Map<*, *>
                    } catch (e: IllegalArgumentException) {
                        null
                    }
                    if (existing == null) {
                        // Existing partial string is not an object:
                        // the structured value replaces it.
                        replaceText(MiniJson.stringify(map, includeNulls = true))
                        return arguments.length
                    }
                    LinkedHashMap<String, Any?>().also { seeded ->
                        existing.forEach { (k, v) ->
                            val key = k.toString()
                            seeded[key] = v
                            val size = escapedLength(key) + approxSize(v) + 2
                            structuredKeySizes[key] = size
                            structuredEstimate += size
                        }
                    }
                }
            }
            map.forEach { (k, v) ->
                val key = k.toString()
                current[key] = v
                val size = escapedLength(key) + approxSize(v) + 2
                structuredEstimate += size - (structuredKeySizes[key] ?: 0)
                structuredKeySizes[key] = size
            }
            structured = current
            return structuredEstimate
        }

        /** Final arguments JSON, stringifying retained structured args. */
        fun materialize(): String {
            structured?.let {
                arguments.setLength(0)
                arguments.append(MiniJson.stringify(it, includeNulls = true))
                structured = null
                structuredKeySizes.clear()
                structuredEstimate = 0
                resetScanner()
            }
            return arguments.toString()
        }

        companion object {
            /**
             * Approximate serialized size without stringifying
             * (pass-3 M5). Traversal is O(fragment), capped early
             * past the argument cap so a hostile nest is cheap.
             */
            /** Serialized length incl. JSON escaping (pass-4 L2). */
            private fun escapedLength(text: String): Int {
                var total = 2 // quotes
                for (c in text) {
                    total += when {
                        c == '"' || c == '\\' || c == '\n' || c == '\r' ||
                            c == '\t' || c == '\b' || c == '\u000C' -> 2
                        c < ' ' -> 6 // \uXXXX
                        else -> 1
                    }
                    if (total > MAX_TOOL_ARGUMENT_CHARS) return total
                }
                return total
            }

            fun approxSize(value: Any?, depth: Int = 0): Int {
                // MiniJson caps parse depth at 128, so structured
                // args cannot nest deeper; small-but-deep args are
                // no longer rejected as oversize (pass-4 L2).
                if (depth > 128) return MAX_TOOL_ARGUMENT_CHARS + 1
                return when (value) {
                    null -> 4
                    is String -> escapedLength(value)
                    is Number, is Boolean -> value.toString().length
                    is Map<*, *> -> {
                        var total = 2
                        for ((k, v) in value) {
                            total += escapedLength(k.toString()) +
                                approxSize(v, depth + 1) + 2
                            if (total > MAX_TOOL_ARGUMENT_CHARS) return total
                        }
                        total
                    }
                    is List<*> -> {
                        var total = 2
                        for (item in value) {
                            total += approxSize(item, depth + 1) + 1
                            if (total > MAX_TOOL_ARGUMENT_CHARS) return total
                        }
                        total
                    }
                    else -> escapedLength(value.toString())
                }
            }
        }
    }

    /**
     * Text from a string or an OpenAI content-parts array (M11),
     * recursing into nested part content and thinking/reasoning
     * fields some lanes nest inside parts (pass-3 L6).
     */
    private fun textFrom(value: Any?, depth: Int = 0): String? {
        if (depth > 8) return null
        return when (value) {
            is String -> value
            is List<*> -> buildString {
                for (part in value) append(textFrom(part, depth + 1) ?: "")
            }.takeIf { it.isNotEmpty() }
            is Map<*, *> -> listOf("text", "content", "thinking", "reasoning")
                .firstNotNullOfOrNull { key ->
                    textFrom(value[key], depth + 1)?.takeIf { it.isNotEmpty() }
                }
            else -> null
        }
    }

    private fun readStream(
        source: okio.BufferedSource,
        model: String,
        apiKey: String?,
        callback: StreamCallback,
        handle: CallHandle,
        contentType: String? = null,
    ): ChatResult {
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val tools = sortedMapOf<Int, ToolAccumulator>()
        var totalToolArgumentChars = 0
        var lastToolIndex: Int? = null
        var finishReason: String? = null
        var usage: Usage? = null
        var responseModel: String? = null

        // Accumulator caps (audit HIGH): SSE line/event caps bound one
        // chunk, but a lane ignoring max_tokens could still drip
        // deltas forever and grow these builders without bound. Fail
        // the turn (502 -> Router fallback/park) rather than truncate:
        // silently shortened content/tool arguments are corrupt.
        // Pass-5 L1: activity from a cancelled attempt must not
        // refresh any clock (Router also generation-guards deltas).
        fun activity() {
            if (!handle.markCancelled()) callback.onActivity()
        }

        fun capExceeded(what: String): ApiException = ApiException(
            provider.id, model, 502,
            "provider response exceeded the $what size cap",
            usage = usage,
        )

        fun handleChunk(data: String) {
            // Pass-4 M9: no delta may fire after cancel/deadline —
            // Router may already be streaming the fallback attempt
            // into the same caller buffer.
            if (handle.markCancelled()) return
            val chunk = try {
                MiniJson.parse(data) as? Map<*, *>
            } catch (e: IllegalArgumentException) {
                null // tolerate a malformed keepalive chunk, keep streaming
            } ?: return

            // Usage first (S10): an error chunk may carry the
            // attempt's token counts, and split reports (prompt
            // early, completion late, alias shapes) merge
            // field-wise instead of overwriting.
            UsageParser.fromChunk(chunk)?.let { reported ->
                usage = UsageParser.merge(usage, reported)
            }
            // Mid-stream error: HTTP 200 already sent (OpenRouter, R8 §3.1).
            chunk["error"]?.let { err ->
                val isEmptyError = (err is String && err.isBlank()) ||
                    (err is Map<*, *> && err.isEmpty())
                if (!isEmptyError) {
                    throw midStreamError(err, model, apiKey, usage)
                }
            }
            (chunk["model"] as? String)
                ?.takeIf { it.length <= MAX_MODEL_ID_CHARS }
                ?.let { responseModel = it }
            val choices = chunk["choices"] as? List<*> ?: return
            val choice = choices.firstOrNull() as? Map<*, *> ?: return
            (choice["finish_reason"] as? String)
                ?.takeIf { it.length <= MAX_FINISH_REASON_CHARS }
                ?.let { finishReason = it }
            // Streaming delta, or a whole message on non-streaming-shaped lanes.
            val delta = (choice["delta"] as? Map<*, *>)
                ?: (choice["message"] as? Map<*, *>)
                ?: return

            textFrom(delta["content"])?.takeIf { it.isNotEmpty() }?.let {
                if (content.length + it.length > MAX_CONTENT_CHARS) {
                    throw capExceeded("content")
                }
                content.append(it)
                if (!handle.markCancelled()) callback.onDelta(it)
            }
            val reasoningText = textFrom(delta["reasoning"])
                ?: textFrom(delta["reasoning_content"])
                ?: textFrom(delta["thinking"])
            reasoningText?.takeIf { it.isNotEmpty() }?.let {
                if (reasoning.length + it.length > MAX_REASONING_CHARS) {
                    throw capExceeded("reasoning")
                }
                reasoning.append(it)
                if (!handle.markCancelled()) callback.onReasoningDelta(it)
            }
            (delta["tool_calls"] as? List<*>)?.forEachIndexed { positionInChunk, raw ->
                val fragment = raw as? Map<*, *> ?: return@forEachIndexed
                val function = fragment["function"] as? Map<*, *>
                val id = (fragment["id"] as? String)?.takeIf { it.isNotEmpty() }
                    ?: (fragment["id"] as? Number)?.toString()
                // Some lanes flatten name/arguments onto the fragment
                // instead of nesting them under "function".
                val name = (function?.get("name") as? String)
                    ?: (fragment["name"] as? String)
                val rawArgs = function?.get("arguments") ?: fragment["arguments"]
                // Arguments are specified as a JSON *string*, but several
                // lanes send the object itself. Stringify it back instead
                // of discarding it (includeNulls: {"x":null} must survive).
                val structuredArgs = rawArgs != null && rawArgs !is String
                // Structured object fragments are merged into the
                // retained map and stringified once at the end
                // (pass-3 M5): stringifying every fragment made
                // cumulative snapshots quadratic. The callback gets
                // an empty fragment for them; activity still fires.
                // Non-object structured values (list/primitive) are
                // size-checked approximately before stringifying.
                val args = when {
                    rawArgs == null -> ""
                    rawArgs is String -> rawArgs
                    rawArgs is Map<*, *> -> ""
                    else -> {
                        if (ToolAccumulator.approxSize(rawArgs) >
                            MAX_TOOL_ARGUMENT_CHARS
                        ) {
                            throw capExceeded("tool-call arguments")
                        }
                        MiniJson.stringify(rawArgs, includeNulls = true)
                    }
                }
                if ((id?.length ?: 0) > MAX_TOOL_ID_CHARS ||
                    (name?.length ?: 0) > MAX_TOOL_NAME_CHARS
                ) {
                    throw capExceeded("tool-call id/name")
                }
                // Keyed by index, NOT id: id/name arrive in the first
                // fragment only; arguments arrive in pieces (R8 §3.2).
                // But some lanes omit "index" entirely — defaulting each
                // such fragment to tools.size split one call's argument
                // pieces across phantom calls. Route index-less
                // fragments by id when known, else to the call already
                // in progress, opening a new slot only on a new-call
                // signal (fresh id, a different function name, another
                // named entry in the same list, or the same name again
                // after the previous arguments already form complete
                // JSON, i.e. a second call to the same function).
                val parsedIndex = when (val rawIndex = fragment["index"]) {
                    is Number -> rawIndex.toInt()
                    is String -> rawIndex.trim().toIntOrNull()
                    else -> null
                }
                // A numeric index outside any plausible parallel-call
                // range is a hostile/buggy lane, not a call to
                // accumulate under a phantom slot. (An unparseable
                // index keeps the index-less routing below.)
                if (parsedIndex != null && parsedIndex !in 0..MAX_TOOL_INDEX) {
                    throw capExceeded("tool-call index")
                }
                val explicitIndex = parsedIndex
                fun nextToolIndex(): Int = (tools.keys.maxOrNull() ?: -1) + 1
                val indexById = id?.let { wanted ->
                    tools.entries.firstOrNull { it.value.id == wanted }?.key
                }
                val lastAcc = lastToolIndex?.let { tools[it] }
                val index = explicitIndex ?: indexById ?: when {
                    tools.isEmpty() -> 0
                    lastAcc == null || lastToolIndex == null -> nextToolIndex()
                    // An id arriving late for the in-progress call (it had
                    // none yet, name agrees, arguments still incomplete).
                    !id.isNullOrEmpty() && lastAcc.id.isEmpty() &&
                        (name.isNullOrEmpty() || name == lastAcc.name) &&
                        !lastAcc.isComplete -> lastToolIndex!!
                    !id.isNullOrEmpty() -> nextToolIndex()
                    !name.isNullOrEmpty() && positionInChunk > 0 -> nextToolIndex()
                    !name.isNullOrEmpty() && lastAcc.name.isEmpty() -> lastToolIndex!!
                    !name.isNullOrEmpty() &&
                        (name != lastAcc.name || lastAcc.isComplete) ->
                        nextToolIndex()
                    // Argument-only (or same-name) continuation fragment.
                    else -> lastToolIndex!!
                }
                if (index !in tools && tools.size >= MAX_TOOL_CALLS) {
                    throw capExceeded("tool-call count")
                }
                val acc = tools.getOrPut(index) { ToolAccumulator() }
                lastToolIndex = index
                if (!id.isNullOrEmpty()) acc.id = id
                if (!name.isNullOrEmpty()) {
                    // Tolerate cumulative ("read_" then "read_file") and
                    // piecewise ("read_" then "file") name fragments on
                    // lanes that stream the name; a repeated whole name
                    // is a no-op under the first branch.
                    val mergedName = when {
                        acc.name.isEmpty() || name.startsWith(acc.name) -> name
                        acc.name.startsWith(name) -> acc.name
                        else -> acc.name + name
                    }
                    if (mergedName.length > MAX_TOOL_NAME_CHARS) {
                        throw capExceeded("tool-call name")
                    }
                    acc.name = mergedName
                }
                // Capture the opaque echo payload (Gemini
                // thought_signature under extra_content.google, or
                // a bare thought_signature / thoughtSignature on
                // some lanes, incl. inside the function object).
                // A signature-bearing fragment always wins over an
                // earlier signature-less extra_content (streaming
                // lanes may send the empty object first and the
                // signature in a later fragment — first-wins lost
                // it and Gemini 400ed the next round); oversized/
                // non-object values are ignored, never fatal.
                run {
                    val extra = fragment["extra_content"]
                    val fn = fragment["function"] as? Map<*, *>
                    val bareSig = listOf(
                        fragment["thought_signature"] as? String,
                        fragment["thoughtSignature"] as? String,
                        fn?.get("thought_signature") as? String,
                        fn?.get("thoughtSignature") as? String,
                    ).firstOrNull { !it.isNullOrBlank() }
                    val bareCandidate = bareSig
                        ?.takeIf {
                            it.isNotBlank() &&
                                it.length <= MAX_EXTRA_CONTENT_CHARS
                        }
                        ?.let {
                            MiniJson.stringify(
                                mapOf(
                                    "google" to mapOf(
                                        "thought_signature" to it,
                                    ),
                                ),
                            )
                        }
                    val extraCandidate = (extra as? Map<*, *>)?.let {
                        MiniJson.stringify(it, includeNulls = true)
                            .takeIf { json ->
                                json.length <= MAX_EXTRA_CONTENT_CHARS
                            }
                    }
                    // Same fragment: a sig-less/oversized
                    // extra_content must not shadow a bare
                    // signature riding beside it.
                    val candidate = when {
                        extraCandidate != null &&
                            hasThoughtSignature(
                                ToolCall("", "", "{}", extraCandidate),
                            ) -> extraCandidate
                        bareCandidate != null -> bareCandidate
                        else -> extraCandidate
                    }
                    if (candidate != null) {
                        val existing = acc.extraContentJson
                        val existingHasSig = existing != null &&
                            hasThoughtSignature(
                                ToolCall("", "", "{}", existing),
                            )
                        val candidateHasSig = hasThoughtSignature(
                            ToolCall("", "", "{}", candidate),
                        )
                        if (existing == null ||
                            (!existingHasSig && candidateHasSig)
                        ) {
                            acc.extraContentJson = candidate
                        }
                    }
                }
                if (args.isNotEmpty() || rawArgs is Map<*, *>) {
                    val oldLen = acc.lengthEstimate
                    val newLen = when {
                        structuredArgs && rawArgs is Map<*, *> ->
                            // Whole/partial object: merge into the
                            // retained map, stringified once later.
                            acc.mergeStructured(rawArgs)
                        structuredArgs -> {
                            acc.replaceText(args)
                            args.length
                        }
                        else -> {
                            if (oldLen + args.length >
                                MAX_TOOL_ARGUMENT_CHARS ||
                                totalToolArgumentChars + args.length >
                                MAX_TOTAL_TOOL_ARGUMENT_CHARS
                            ) {
                                throw capExceeded("tool-call arguments")
                            }
                            acc.appendText(args)
                            oldLen + args.length
                        }
                    }
                    if (newLen > MAX_TOOL_ARGUMENT_CHARS ||
                        totalToolArgumentChars - oldLen + newLen >
                        MAX_TOTAL_TOOL_ARGUMENT_CHARS
                    ) {
                        throw capExceeded("tool-call arguments")
                    }
                    totalToolArgumentChars =
                        totalToolArgumentChars - oldLen + newLen
                }
                if (!handle.markCancelled()) {
                    callback.onToolCallDelta(index, id, name, args)
                }
            }
        }

        if (looksLikeJsonBody(source) { activity() }) {
            // Lane ignored stream:true and returned a bare JSON
            // completion (M11) or NDJSON, one object per line
            // (pass-3 L6): parse each object as a chunk instead of
            // discarding the whole reply as zero SSE events.
            // Pass-4 M7: an NDJSON lane flushing one object per
            // packet must be read to EOF; buffered-only detection
            // truncated it to the first object. Bare JSON keeps
            // the early return for held-open lanes. A mislabelled
            // (application/json) NDJSON lane is recognised by
            // shape inside readCappedBody: a delta chunk with no
            // finish_reason is mid-stream by definition, however
            // long the gap before the next object.
            val isNdjson = contentType?.lowercase()?.let {
                it.contains("ndjson") || it.contains("jsonl")
            } ?: false
            val body = readCappedBody(
                source,
                capExceeded("response body"),
                readToEof = isNdjson,
                onActivity = { activity() },
            )
            val wholeParses = try {
                MiniJson.parse(body) is Map<*, *>
            } catch (e: IllegalArgumentException) {
                false
            }
            if (wholeParses) {
                handleChunk(body)
            } else {
                // Pass-5 M5: split into top-level objects, not
                // lines — whitespace-separated and pretty-printed
                // multi-line NDJSON objects survive.
                splitTopLevelObjects(body).forEach { handleChunk(it) }
            }
        } else {
            val sawDone = readSseEvents(
                source,
                isCancelled = { handle.markCancelled() },
                onActivity = { activity() },
            ) { event ->
                handleChunk(event.data)
                true
            }
            // Stream-end recovery: EOF with neither [DONE] nor a
            // finish_reason is a truncated stream (lane died
            // mid-reply), not a finished one. Returning the
            // partial plan as success ended build turns after
            // list_files/read_skill with no next round; a 502
            // here lets the Router fall through to the next
            // Gmail/key/model. Gemini's EOF terminator still
            // sends finish_reason first, so it is unaffected.
            // An entirely empty stream keeps the Router's
            // empty-reply handling.
            if (!sawDone && finishReason == null &&
                !handle.markCancelled() &&
                (content.isNotEmpty() || reasoning.isNotEmpty() ||
                    tools.values.any { it.name.isNotEmpty() })
            ) {
                throw ApiException(
                    provider.id, model, 502,
                    "stream ended without finish (truncated reply)",
                    usage = usage,
                )
            }
        }

        if (handle.markCancelled()) throw IOException("cancelled")
        // A named tool call whose arguments never formed complete
        // JSON is truncated/corrupt even if [DONE] arrived:
        // executing it would fail argument parsing in the engine
        // and burn a round; 502 routes to the next candidate.
        if (tools.values.any {
                it.name.isNotEmpty() && !it.isComplete &&
                    it.lengthEstimate > 0
            }
        ) {
            throw ApiException(
                provider.id, model, 502,
                "stream ended with incomplete tool-call arguments",
                usage = usage,
            )
        }
        return ChatResult(
            content = content.toString(),
            reasoning = reasoning.toString(),
            toolCalls = tools.values
                .filter { it.name.isNotEmpty() }
                .mapIndexed { i, acc ->
                    ToolCall(
                        id = acc.id.ifEmpty { "call_$i" },
                        name = acc.name,
                        argumentsJson = acc.materialize().also {
                            if (it.length > MAX_TOOL_ARGUMENT_CHARS) {
                                throw capExceeded("tool-call arguments")
                            }
                        }.ifBlank { "{}" },
                        extraContentJson = acc.extraContentJson,
                    )
                },
            finishReason = finishReason,
            usage = usage,
            model = responseModel,
        )
    }

    /** Top-level `{...}` objects in [body], ignoring inter-object ws. */
    private fun splitTopLevelObjects(body: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var start = -1
        var inString = false
        var escaped = false
        for (i in body.indices) {
            val c = body[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> if (depth > 0) inString = true
                '{' -> {
                    if (depth == 0) start = i
                    depth++
                }
                '}' -> if (depth > 0) {
                    depth--
                    if (depth == 0 && start >= 0) {
                        out.add(body.substring(start, i + 1))
                        start = -1
                    }
                }
            }
        }
        return out
    }

    /**
     * True when the body's first non-whitespace byte is `{` — a bare
     * JSON completion, not SSE. Peeks byte-by-byte so a slow SSE lane
     * is never held waiting for a fixed-size buffer to fill.
     */
    private fun looksLikeJsonBody(
        source: okio.BufferedSource,
        onActivity: () -> Unit = {},
    ): Boolean {
        val peek = source.peek()
        var i = 0L
        while (i < MAX_JSON_LEADING_WS_BYTES) {
            if (!peek.request(i + 1)) return false // EOF: nothing there
            // Pass-4 L8: bytes arriving are stream activity, or a
            // slow-dripping bare-JSON lane is idle-killed.
            onActivity()
            val b = peek.buffer[i]
            // Skip UTF-8 BOM bytes and whitespace.
            if (b == 0xEF.toByte() || b == 0xBB.toByte() || b == 0xBF.toByte() ||
                b == ' '.code.toByte() || b == '\t'.code.toByte() ||
                b == '\r'.code.toByte() || b == '\n'.code.toByte()
            ) {
                i++
                continue
            }
            return b == '{'.code.toByte()
        }
        return false
    }

    /**
     * True when a non-whitespace byte exists at/after [from] in the
     * buffer, waiting up to [NDJSON_GRACE_MS] for one to arrive
     * (pass-5 M5). False on EOF or grace expiry.
     */
    private fun awaitNextObjectByte(
        source: okio.BufferedSource,
        from: Long,
    ): Boolean {
        fun hasNonWs(): Boolean {
            var j = from
            while (j < source.buffer.size) {
                val rb = source.buffer[j]
                if (rb != ' '.code.toByte() && rb != '\t'.code.toByte() &&
                    rb != '\r'.code.toByte() && rb != '\n'.code.toByte()
                ) {
                    return true
                }
                j++
            }
            return false
        }
        if (hasNonWs()) return true
        val deadlineNs = System.nanoTime() +
            NDJSON_GRACE_MS * 1_000_000L
        try {
            while (System.nanoTime() < deadlineNs) {
                source.timeout().deadlineNanoTime(deadlineNs)
                // Force one more read past what is buffered.
                if (!source.request(source.buffer.size + 1)) {
                    return false // EOF: bare JSON complete
                }
                if (hasNonWs()) return true
                // Only whitespace arrived; keep waiting out grace.
            }
        } catch (e: InterruptedIOException) {
            return false // grace expired on a held-open lane
        } finally {
            source.timeout().clearDeadline()
        }
        return hasNonWs()
    }

    /**
     * True when [objectText] is a streaming chunk that cannot be
     * the end of the reply: `choices[0].delta` present and no
     * non-blank `finish_reason` (mirrors handleChunk's shape).
     * A bare-JSON completion carries `message` instead, and a
     * terminal chunk carries `finish_reason`; neither qualifies.
     * Unparseable objects do not qualify either — they keep the
     * grace behaviour below and handleChunk tolerates them.
     */
    private fun isStreamingDeltaObject(objectText: String): Boolean {
        val chunk = try {
            MiniJson.parse(objectText) as? Map<*, *>
        } catch (e: IllegalArgumentException) {
            null
        } ?: return false
        if (chunk["error"] != null) return false
        val choice = (chunk["choices"] as? List<*>)
            ?.firstOrNull() as? Map<*, *> ?: return false
        val finish = choice["finish_reason"] as? String
        if (!finish.isNullOrBlank()) return false
        return choice["delta"] is Map<*, *>
    }

    /**
     * Read a whole non-SSE body, capped; [tooBig] is thrown past it.
     * Returns as soon as one complete top-level JSON object has
     * arrived (pass-3 L6): a lane holding the connection open after
     * its bare-JSON reply must not stall the turn to read-timeout.
     * NDJSON bodies keep scanning while non-whitespace is already
     * buffered after a completed object, bounded by the cap.
     *
     * The one exception to the early return is shape, not timing:
     * a delta chunk with no finish_reason (see
     * [isStreamingDeltaObject]) is mid-stream, so the body is read
     * on to EOF or a terminal object even when the lane labelled
     * it application/json and flushes objects seconds apart. The
     * old grace-only wait truncated such a reply to its first
     * object whenever the inter-object gap exceeded
     * [NDJSON_GRACE_MS] — silently returning partial content as
     * success. A delta stream that then dies without finish/EOF
     * is bounded by the same read/idle timeouts as SSE and
     * labelled NDJSON, instead of succeeding truncated.
     */
    private fun readCappedBody(
        source: okio.BufferedSource,
        tooBig: ApiException,
        readToEof: Boolean = false,
        onActivity: () -> Unit = {},
    ): String {
        var scanned = 0L
        var depth = 0
        var started = false
        var objectStart = -1L
        var inString = false
        var escaped = false
        while (true) {
            if (scanned > MAX_NON_SSE_BODY_BYTES) throw tooBig
            if (!source.request(scanned + 1)) {
                // EOF: whatever arrived is the body.
                return source.readUtf8(source.buffer.size)
            }
            onActivity() // pass-4 L8: drip = activity
            // Scan only newly arrived bytes. ASCII structural bytes
            // never appear inside UTF-8 multibyte sequences.
            while (scanned < source.buffer.size) {
                val b = source.buffer[scanned]
                scanned++
                if (scanned > MAX_NON_SSE_BODY_BYTES + 1) throw tooBig
                if (inString) {
                    when {
                        escaped -> escaped = false
                        b == '\\'.code.toByte() -> escaped = true
                        b == '"'.code.toByte() -> inString = false
                    }
                    continue
                }
                when (b) {
                    '"'.code.toByte() -> inString = true
                    '{'.code.toByte(), '['.code.toByte() -> {
                        if (depth == 0) objectStart = scanned - 1
                        depth++
                        started = true
                    }
                    '}'.code.toByte(), ']'.code.toByte() -> {
                        depth--
                        if (started && depth == 0 && readToEof) {
                            // NDJSON (pass-4 M7): more objects may
                            // still be in flight; keep scanning.
                            started = false
                            objectStart = -1L
                        } else if (started && depth == 0) {
                            // One complete object. A delta chunk
                            // with no finish_reason is mid-stream
                            // NDJSON mislabelled application/json:
                            // keep reading to EOF/terminal however
                            // long the gap (the grace-only wait
                            // truncated it to "one " when the next
                            // object arrived 1s later). Any other
                            // object may be a complete bare-JSON
                            // reply, so grace-wait briefly for a
                            // next non-whitespace byte; EOF or
                            // grace expiry means bare JSON
                            // (held-open lanes pay at most the
                            // grace, and a trailing usage object
                            // flushed promptly is still captured).
                            val objectText = if (objectStart >= 0) {
                                source.buffer.clone().apply {
                                    skip(objectStart)
                                }.readUtf8(scanned - objectStart)
                            } else {
                                ""
                            }
                            started = false
                            objectStart = -1L
                            if (!isStreamingDeltaObject(objectText)) {
                                if (!awaitNextObjectByte(source, scanned)) {
                                    return source.readUtf8(scanned)
                                }
                                onActivity()
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * X-Free-Lane, trusted only from the site-free proxy and only
     * when it names a registered server lane (a spoofed/unknown
     * lane must not relabel the turn or clear another lane's park).
     */
    private fun servedLaneFrom(response: Response): String? {
        if (provider.id != Providers.SITE_FREE.id) return null
        val lane = response.header("X-Free-Lane")?.trim()
            ?: return null
        return lane.takeIf { candidate ->
            Providers.serverFreeLanes.any { it.first == candidate }
        }
    }

    /**
     * Every credential value this client may present: the
     * caller's key (own-key lanes), [ProviderConfig.anonKey]
     * (keyless lanes), and every extra-header value. The
     * site-free pairing credential rides in extraHeaders
     * (injected by Wiring) while Router passes a null key on
     * keyless lanes, so checking the key alone let a pairing
     * echo through `error.code` / X-Free-Model. Non-credential
     * header values (OpenRouter referer/title) are treated the
     * same: dropping/scrubbing a value that echoes one loses
     * only a label, never a turn.
     */
    private fun credentialValues(apiKey: String?): List<String> =
        (listOfNotNull(apiKey, provider.anonKey) +
            provider.extraHeaders.values)
            .filter { it.isNotBlank() }
            .distinct()

    private fun containsCredential(
        text: String,
        apiKey: String?,
    ): Boolean = credentialValues(apiKey).any {
        // Case-insensitive: the pairing id is hex, so an
        // upper-cased echo is the same credential.
        text.contains(it, ignoreCase = true)
    }

    /**
     * X-Free-Model, site-free only: bounded, model-id-shaped
     * (no whitespace/sentence punctuation), and dropped — not
     * merely scrubbed to "***" — when it echoes any credential
     * in [credentialValues] or scrubbing would change it
     * (encoded echo, known key shape).
     */
    private fun servedModelFrom(
        response: Response,
        apiKey: String?,
    ): String? {
        if (provider.id != Providers.SITE_FREE.id) return null
        val model = response.header("X-Free-Model")?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 200 }
            ?.takeIf {
                it.all { c ->
                    c.isLetterOrDigit() || c in "-._/:@+~"
                }
            }
            ?: return null
        if (containsCredential(model, apiKey)) return null
        return model.takeIf { scrub(it, apiKey) == it }
    }

    /**
     * Retained `error.code`: short token-shaped strings only
     * (letters/digits/underscore/dot/dash). Anything else — a
     * sentence, an overlong string, a nested shape, an echoed
     * credential (key, anon key, or pairing/extra-header
     * value) — is dropped, so the code is always safe to
     * compare and to show.
     */
    private fun errorCodeFrom(
        errMap: Map<*, *>?,
        root: Map<*, *>? = null,
        apiKey: String?,
    ): String? {
        val raw = (errMap?.get("code") as? String)
            ?: (root?.get("code") as? String)
            ?: return null
        val code = raw.trim()
        if (code.isEmpty() || code.length > 64) return null
        if (!code.all { it.isLetterOrDigit() || it in "_.-" }) {
            return null
        }
        if (containsCredential(code, apiKey)) return null
        return code
    }

    /** Numeric/string retry-after value, capped (see midStreamError). */
    private fun retryAfterValue(value: Any?): Long? = when (value) {
        is Number -> value.toDouble()
            .takeIf { it.isFinite() && it >= 0 }
            ?.let {
                ceil(it).toLong()
                    .coerceAtMost(MAX_RETRY_AFTER_SECONDS)
            }
        is String -> value.trim().toLongOrNull()
            ?.takeIf { it >= 0 }
            ?.coerceAtMost(MAX_RETRY_AFTER_SECONDS)
        else -> null
    }

    /**
     * Build an [ApiException] from a mid-stream `error` value. The code
     * is not always a number: lanes send `"429"`, `"429 Too Many
     * Requests"`, or a status word (`RESOURCE_EXHAUSTED`,
     * `rate_limit_exceeded`) instead — reading only Number silently
     * downgraded a 429 to 502, so no rate-limit cooldown was recorded.
     */
    private fun midStreamError(
        err: Any,
        model: String,
        apiKey: String?,
        usageSoFar: Usage? = null,
    ): ApiException {
        val errMap = err as? Map<*, *>
        val metadata = errMap?.get("metadata") as? Map<*, *>
        fun codeFrom(value: Any?): Int? = when (value) {
            is Number -> value.toInt().takeIf { it in 100..599 }
            is String -> {
                val text = value.trim()
                text.toIntOrNull()?.takeIf { it in 100..599 }
                    ?: Regex("""\b([1-5]\d\d)\b""").find(text)
                        ?.groupValues?.get(1)?.toInt()
                    ?: STATUS_CODE_WORDS[
                        text.uppercase().replace('-', '_').replace(' ', '_')
                    ]
            }
            else -> null
        }
        val code = listOf(
            errMap?.get("code"),
            errMap?.get("status_code"),
            errMap?.get("http_status"),
            errMap?.get("status"),
            errMap?.get("type"),
            errMap?.get("error_type"),
            metadata?.get("code"),
            metadata?.get("status_code"),
            metadata?.get("status"),
        ).firstNotNullOfOrNull { codeFrom(it) }
        val message = errorMessage(err) ?: "mid-stream error"
        // Cap before it rides in the exception (pass-3 L2): a
        // huge/NaN provider number must not saturate to
        // Long.MAX_VALUE (retryAfterValue caps).
        val retryAfter = listOf(
            errMap?.get("retry_after_seconds"),
            errMap?.get("retry_after"),
            errMap?.get("retryAfter"),
            metadata?.get("retry_after_seconds"),
            metadata?.get("retry_after"),
        ).firstNotNullOfOrNull { retryAfterValue(it) }
            ?: retryDelaySeconds(errMap)
        return ApiException(
            providerId = provider.id,
            model = model,
            httpStatus = code ?: 502,
            body = withQuotaMarkers(scrub(message, apiKey), errMap, apiKey),
            retryAfterSeconds = retryAfter,
            // Usage reported before / with the error still
            // consumed quota (S10).
            usage = UsageParser.merge(
                usageSoFar,
                errMap?.let { UsageParser.fromChunk(it) },
            ),
            // e.g. the site proxy's mid-stream upstream_error:
            // Router provider-parks on the code, not the prose.
            errorCode = errorCodeFrom(errMap, apiKey = apiKey),
        )
    }

    /**
     * Human message from an `error` value of any shape, or null.
     * Never stringifies the whole map (pass-3 M6): metadata and
     * echoed credentials must not ride into the shown body. A
     * nested message map/list is recursed into for a string leaf.
     */
    private fun errorMessage(err: Any?, depth: Int = 0): String? {
        if (depth > 4) return null
        return when (err) {
            null -> null
            is String -> err.takeIf { it.isNotBlank() }
            is Map<*, *> -> listOf(
                "message", "detail", "description", "error_message", "error",
            ).firstNotNullOfOrNull { key ->
                errorMessage(err[key], depth + 1)
            }
            is List<*> -> err.firstNotNullOfOrNull {
                errorMessage(it, depth + 1)
            }
            else -> null
        }
    }

    private fun errorFrom(response: Response, model: String, apiKey: String?): ApiException {
        // Capped peek, never body.string(): an error page can be
        // arbitrarily large and only the first bytes are ever shown
        // (message is truncated to 500 chars below).
        val raw = try {
            response.peekBody(MAX_ERROR_BODY_BYTES).string()
        } catch (e: IOException) {
            ""
        }
        // Prefer the provider's error message over the raw envelope
        // (error may be a bare string, not always an object).
        var errMap: Map<*, *>? = null
        var envelopeUsage: Usage? = null
        var rootMap: Map<*, *>? = null
        val message = try {
            val root = MiniJson.parse(raw) as? Map<*, *>
            rootMap = root
            errMap = root?.get("error") as? Map<*, *>
            // An error envelope may still report consumed tokens.
            envelopeUsage = root?.let { UsageParser.fromChunk(it) }
            // A parsed JSON envelope with no message leaf gets a
            // fixed placeholder, never the raw envelope (pass-3 M6).
            errorMessage(root?.get("error"))
                ?: if (root != null) {
                    "provider error (HTTP ${response.code})"
                } else {
                    raw
                }
        } catch (e: IllegalArgumentException) {
            raw
        }
        return ApiException(
            providerId = provider.id,
            model = model,
            httpStatus = response.code,
            body = withQuotaMarkers(scrub(message, apiKey), errMap, apiKey),
            retryAfterSeconds = parseRetryAfter(
                response.header("Retry-After"),
                response.header("Date"),
            ) ?: retryAfterValue(errMap?.get("retryAfterSeconds"))
                ?: retryAfterValue(errMap?.get("retry_after_seconds"))
                ?: retryDelaySeconds(errMap),
            usage = envelopeUsage,
            errorCode = errorCodeFrom(errMap, rootMap, apiKey),
        )
    }

    /**
     * Append Gemini quota identifiers from error.details to the body
     * (H1): the message alone ("Quota exceeded for metric: ...") does
     * not distinguish per-minute from per-day; quotaId does. Markers
     * are appended after truncation so they always survive.
     */
    private fun withQuotaMarkers(
        body: String,
        errMap: Map<*, *>?,
        apiKey: String?,
    ): String {
        // Markers are provider-controlled: scrub them like the body
        // and allow-list their shape (pass-3 M6), and keep the whole
        // body within the 500-char cap.
        // Pass-4 L3: keep markers incrementally (PerDay/PerMinute
        // signal first) instead of dropping ALL when the joined
        // form reaches the cap — daily quota then parked per-minute.
        val quotaIds = quotaIds(errMap).map { scrub(it, apiKey) }
            .sortedByDescending {
                it.contains("PerDay") || it.contains("PerMinute")
            }
        if (quotaIds.isEmpty()) return body.take(500)
        val kept = mutableListOf<String>()
        for (id in quotaIds) {
            val candidate = " [quotaId=" + (kept + id).joinToString(",") + "]"
            if (candidate.length < 500) kept.add(id)
        }
        if (kept.isEmpty()) return body.take(500)
        val markers = " [quotaId=" + kept.joinToString(",") + "]"
        return body.take(500 - markers.length) + markers
    }

    private fun quotaIds(errMap: Map<*, *>?): List<String> {
        val details = errMap?.get("details") as? List<*> ?: return emptyList()
        val out = mutableListOf<String>()
        fun add(value: Any?) {
            (value as? String)
                ?.takeIf { it.length <= 120 && QUOTA_ID_REGEX.matches(it) }
                ?.let(out::add)
        }
        for (detail in details) {
            val map = detail as? Map<*, *> ?: continue
            (map["violations"] as? List<*>)?.forEach { violation ->
                add((violation as? Map<*, *>)?.get("quotaId"))
            }
            add(map["quotaId"])
        }
        return out.distinct().take(4)
    }

    /** Gemini details[].retryDelay ("30s", "1.5s") in whole seconds (L2). */
    private fun retryDelaySeconds(errMap: Map<*, *>?): Long? {
        val details = errMap?.get("details") as? List<*> ?: return null
        for (detail in details) {
            val raw = (detail as? Map<*, *>)?.get("retryDelay") as? String
                ?: continue
            val seconds = raw.trim().removeSuffix("s").toDoubleOrNull() ?: continue
            // "Infinitys" must not saturate to Long.MAX_VALUE (L2).
            if (seconds.isFinite() && seconds >= 0) {
                return ceil(seconds).toLong()
                    .coerceAtMost(MAX_RETRY_AFTER_SECONDS)
            }
        }
        return null
    }

    /**
     * Retry-After in delta-seconds or HTTP-date form (L2), measured
     * against the response Date header when present, else now.
     */
    private fun parseRetryAfter(header: String?, dateHeader: String?): Long? {
        val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        value.toLongOrNull()?.let {
            return it.takeIf { seconds -> seconds >= 0 }
                ?.coerceAtMost(MAX_RETRY_AFTER_SECONDS)
        }
        val retryAt = try {
            ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
        } catch (e: RuntimeException) {
            return null
        }
        val base = dateHeader?.let {
            try {
                ZonedDateTime.parse(it.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
            } catch (e: RuntimeException) {
                null
            }
        }
        // A huge year overflows toEpochMilli (pass-3 L2): that is a
        // bad header, not a transport failure.
        val diffMs = try {
            if (base != null) {
                retryAt.toInstant().toEpochMilli() -
                    base.toInstant().toEpochMilli()
            } else {
                retryAt.toInstant().toEpochMilli() -
                    System.currentTimeMillis()
            }
        } catch (e: RuntimeException) {
            return null
        }
        return ceil(diffMs / 1000.0).toLong()
            .coerceIn(0L, MAX_RETRY_AFTER_SECONDS)
    }

    private fun scrub(text: String, apiKey: String?): String {
        var out = text
        // Scrub every presented credential, not just the key:
        // on keyless lanes the pairing/anon credential is the
        // secret and apiKey is null (see credentialValues).
        // Every variant is replaced case-insensitively: the
        // pairing id is hex, so an upper-cased echo in the
        // message body or a quota marker is the same credential
        // (containsCredential already drops it from code/model).
        for (credential in credentialValues(apiKey)) {
            out = out.replace(credential, "***", ignoreCase = true)
            // Pass-4 L3: JSON-escaped / URL-encoded echoes of the
            // same key must not survive scrubbing.
            val jsonEscaped = MiniJson.stringify(credential)
                .removeSurrounding("\"", "\"")
            if (jsonEscaped != credential) {
                out = out.replace(
                    jsonEscaped, "***", ignoreCase = true,
                )
            }
            val urlEncoded = URLEncoder.encode(credential, "UTF-8")
            if (urlEncoded != credential) {
                out = out.replace(
                    urlEncoded, "***", ignoreCase = true,
                )
                out = out.replace(
                    urlEncoded.replace("+", "%20"), "***",
                    ignoreCase = true,
                )
                // Pass-5 L7: lowercase %xx hex echoes.
                out = out.replace(
                    urlEncoded.lowercase(), "***",
                    ignoreCase = true,
                )
                out = out.replace(
                    urlEncoded.replace("+", "%20").lowercase(),
                    "***", ignoreCase = true,
                )
            }
            // Pass-5 L7: JSON \/ and \uXXXX escaped echoes.
            val slashEscaped = jsonEscaped.replace("/", "\\/")
            if (slashEscaped != jsonEscaped) {
                out = out.replace(
                    slashEscaped, "***", ignoreCase = true,
                )
            }
            for (hexFormat in listOf("\\u%04x", "\\u%04X")) {
                val unicodeEscaped = buildString {
                    for (c in credential) {
                        if (c.isLetterOrDigit() || c in "._~-") {
                            append(c)
                        } else {
                            append(hexFormat.format(c.code))
                        }
                    }
                }
                if (unicodeEscaped != credential) {
                    out = out.replace(
                        unicodeEscaped, "***", ignoreCase = true,
                    )
                }
            }
        }
        out = out.replace(BEARER_REGEX, "Bearer ***")
        // Generic credential echoes (M14): "x-api-key": "<value>",
        // authorization=<value>, api_key: <value>,
        // x-nexus-pairing: <value> in JSON/header form, whatever
        // shape the echoed token itself has.
        out = CREDENTIAL_ECHO_REGEX.replace(out) { match ->
            match.groupValues[1].ifEmpty { match.groupValues[2] } + "***"
        }
        // A provider error may echo a key without the Bearer prefix, or a
        // different key than the one sent: scrub known key shapes too.
        return out.replace(KEY_SHAPE_REGEX, "***")
    }

    private companion object {
        /*
         * Size caps for untrusted provider output (audit HIGH). Sized
         * far above the 8k-token default reply (~32k chars of text)
         * so legitimate coding turns never trip them, while a lane
         * ignoring max_tokens cannot grow memory without bound.
         */
        const val DEFAULT_MAX_TOKENS = 8_192
        const val MAX_MAX_TOKENS = 131_072
        const val MAX_CONTENT_CHARS = 1_048_576
        const val MAX_REASONING_CHARS = 1_048_576
        const val MAX_TOOL_CALLS = 64
        const val MAX_TOOL_INDEX = 1_024
        const val MAX_TOOL_ID_CHARS = 512
        const val MAX_TOOL_NAME_CHARS = 256
        const val MAX_EXTRA_CONTENT_CHARS = 16_384

        /**
         * Google's documented dummy thought_signature for history
         * whose real signature cannot be supplied (cross-lane
         * handoff, legacy/sanitised rows). Gemini-only, first call
         * of an unsigned assistant message only — see
         * extraContentFor.
         */
        const val THOUGHT_SIGNATURE_SENTINEL =
            "skip_thought_signature_validator"
        const val MAX_TOOL_ARGUMENT_CHARS = 1_048_576
        const val MAX_TOTAL_TOOL_ARGUMENT_CHARS = 2_097_152
        const val MAX_MODEL_ID_CHARS = 256
        const val MAX_FINISH_REASON_CHARS = 64
        const val MAX_MODELS = 10_000
        const val MAX_MODELS_BODY_BYTES = 2_097_152 // 2 MiB catalog
        const val MAX_ERROR_BODY_BYTES = 65_536L // 64 KiB error peek
        const val MAX_NON_SSE_BODY_BYTES = 4_194_304L // 4 MiB bare-JSON body
        const val MAX_JSON_LEADING_WS_BYTES = 65_536L
        const val NDJSON_GRACE_MS = 300L
        const val MAX_RETRY_AFTER_SECONDS = 7L * 24 * 60 * 60
        val QUOTA_ID_REGEX = Regex("[A-Za-z0-9._/-]+")

        /** Mid-stream error status words → HTTP status (see midStreamError). */
        val STATUS_CODE_WORDS = mapOf(
            "RESOURCE_EXHAUSTED" to 429,
            "RATE_LIMIT" to 429,
            "RATE_LIMITED" to 429,
            "RATE_LIMIT_EXCEEDED" to 429,
            "RATE_LIMIT_ERROR" to 429,
            "TOO_MANY_REQUESTS" to 429,
            "UNAUTHENTICATED" to 401,
            "AUTHENTICATION_ERROR" to 401,
            "INVALID_API_KEY" to 401,
            "PERMISSION_DENIED" to 403,
            "FORBIDDEN" to 403,
            "INVALID_ARGUMENT" to 400,
            "INVALID_REQUEST" to 400,
            "INVALID_REQUEST_ERROR" to 400,
            "BAD_REQUEST" to 400,
            "NOT_FOUND" to 404,
            "MODEL_NOT_FOUND" to 404,
            "CONFLICT" to 409,
            "PAYLOAD_TOO_LARGE" to 413,
            "UNAVAILABLE" to 503,
            "SERVICE_UNAVAILABLE" to 503,
            "OVERLOADED" to 503,
            "OVERLOADED_ERROR" to 503,
            "DEADLINE_EXCEEDED" to 504,
            "TIMEOUT" to 504,
            "INTERNAL" to 500,
            "INTERNAL_ERROR" to 500,
            "SERVER_ERROR" to 500,
            "API_ERROR" to 500,
        )
        val TOOL_CHOICES = setOf("auto", "none", "required")
        val REASONING_EFFORTS = setOf("minimal", "low", "medium", "high", "xhigh")
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        val BEARER_REGEX = Regex("""(?i)(?:Bearer|Basic|Token)\s+[A-Za-z0-9._\-+/=]{8,}""")
        val CREDENTIAL_ECHO_REGEX = Regex(
            """(?i)("(?:x-api-key|x-goog-api-key|x-nexus-pairing|""" +
                """authorization|api_key|apikey)"\s*:\s*")""" +
                """[^"]+""" +
                """|((?:x-api-key|x-goog-api-key|x-nexus-pairing|""" +
                """authorization|api_key|apikey)\s*[:=]\s*)""" +
                """(?:(?:Basic|Bearer|Token)\s+)?[^\s"',}]+""",
        )
        val KEY_SHAPE_REGEX = Regex(
            """(AIza[0-9A-Za-z_\-]{10,}|AQ\.[0-9A-Za-z_\-]{10,}|gsk_[0-9A-Za-z]{10,}|""" +
                """sk-(or-v1-)?[0-9A-Za-z_\-]{10,}|gh[pousr]_[0-9A-Za-z]{10,}|""" +
                // JWT shape: the site-free Bearer fallback's
                // Firebase ID token rides an interceptor, not
                // extraHeaders, so it is not in credentialValues
                // — a bare echo of it must still scrub.
                """github_pat_[0-9A-Za-z_]{10,}|jina_[0-9A-Za-z_-]{10,}|""" +
                """eyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\.""" +
                """[A-Za-z0-9_\-]{8,})""",
        )
    }
}

// ---------------------------------------------------------------- MiniJson

/**
 * Minimal pure-Kotlin JSON parse/write. Values: Map<String,Any?>,
 * List<Any?>, String, Long, Double, Boolean, null. Null map entries are
 * omitted on write by default (providers reject some explicit nulls);
 * pass includeNulls when re-serializing a value that must round-trip
 * faithfully, such as tool-call arguments sent as a JSON object.
 *
 * Nesting is capped at [MAX_DEPTH] in both directions: provider text is
 * untrusted, and unbounded recursion on `[[[[…` died with
 * StackOverflowError — an Error no caller catches — instead of a clean
 * IllegalArgumentException. The cap also stops cyclic maps/lists on
 * write. 128 is far deeper than any provider chunk or tool schema
 * (both <20) while keeping worst-case recursion to a few hundred
 * frames on a dispatcher thread's stack.
 */
internal object MiniJson {

    private const val MAX_DEPTH = 128

    /** Pre-validated JSON embedded verbatim on write. */
    class Raw(val json: String)

    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.value()
        parser.skipWs()
        require(parser.atEnd()) { "trailing characters in JSON" }
        return value
    }

    fun stringify(value: Any?, includeNulls: Boolean = false): String =
        StringBuilder().also { write(it, value, depth = 0, includeNulls = includeNulls) }.toString()

    private fun write(out: StringBuilder, value: Any?, depth: Int, includeNulls: Boolean) {
        require(depth <= MAX_DEPTH) { "JSON nesting deeper than $MAX_DEPTH" }
        when (value) {
            null -> out.append("null")
            is Raw -> out.append(value.json)
            is String -> writeString(out, value)
            is Boolean -> out.append(value.toString())
            is Number -> out.append(
                // NaN/Infinity are not JSON (M15).
                if ((value is Double && !value.isFinite()) ||
                    (value is Float && !value.isFinite())
                ) {
                    "null"
                } else {
                    value.toString()
                },
            )
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((k, v) in value) {
                    if (v == null && !includeNulls) continue
                    if (!first) out.append(',')
                    first = false
                    writeString(out, k.toString())
                    out.append(':')
                    write(out, v, depth + 1, includeNulls)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    write(out, item, depth + 1, includeNulls)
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

        fun value(depth: Int = 0): Any? {
            require(depth <= MAX_DEPTH) { "JSON nesting deeper than $MAX_DEPTH" }
            skipWs()
            require(pos < text.length) { "unexpected end of JSON" }
            return when (text[pos]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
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

        private fun obj(depth: Int): Map<String, Any?> {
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
                map[key] = value(depth + 1)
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

        private fun arr(depth: Int): List<Any?> {
            pos++ // [
            val list = mutableListOf<Any?>()
            skipWs()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(value(depth + 1))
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
