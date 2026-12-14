package com.farid.websitebuilder.net

import com.farid.websitebuilder.health.HealthGate
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Provider/model/key selection with fallback + cooldown (R8 §6, R3 §4.4).
 *
 * Rules ported from the site:
 *  - same model, next key first (Gemini quota is per project); only when
 *    every key for a model is parked does the chain drop to the next model;
 *  - keys are least-used first, interleaved across account/Gmail groups;
 *  - 401 (or Gemini's invalid-key 400) disables a key permanently
 *    (until the user re-enables it);
 *  - quota parks are per key+model (H2): daily 429 parks that pair
 *    until midnight **Pacific** (RPD reset), per-minute 429 parks it
 *    max(65 s, Retry-After) capped at 1 h — other models on the same
 *    key stay usable. Account-wide faults park the provider instead:
 *    402 (credits) 1 h, Groq/OpenRouter daily 429 to midnight;
 *  - transport/5xx faults never park the key (M1): 5xx parks the model
 *    30 s, transport skips the provider for this turn and 3 in a row
 *    abort the chain (the network, not the keys, is down);
 *  - keyless lanes are paced before sending (M12: min-interval +
 *    concurrency cap per lane);
 *  - the turn deadline is idle-based with a task-scaled total cap
 *    (M3), and a local deadline never parks anything;
 *  - health auto-skip is fail-open (agents-health): lanes the checker
 *    skipped are retried in a second pass if nothing else served;
 *  - a cancelled stream records no failure;
 *  - NEVER falls back to a shared/server key: own keys, then keyless
 *    lanes, then a plain failure.
 */

// ------------------------------------------------------------------- keys

/**
 * One user-entered key. [id] is a stable fingerprint (never the value);
 * [group] is the Gmail/account label, [projectId] the Gemini project.
 * toString is redacted so a stray log line cannot leak the secret.
 */
class KeyEntry(
    val providerId: String,
    val secret: String,
    val group: String? = null,
    val projectId: String? = null,
    val id: String = fingerprint(providerId, secret),
) {
    override fun toString(): String = "KeyEntry($providerId, id=$id, secret=***)"

    companion object {
        fun fingerprint(providerId: String, secret: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$providerId:$secret".toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}

/** Supplied by the keys slice (Keystore-backed storage lives there). */
fun interface KeySource {
    fun keysFor(providerId: String): List<KeyEntry>

    /**
     * Cheap existence check for candidate filtering (M7): overrides
     * should answer without decrypting every secret. The default
     * falls back to [keysFor].
     */
    fun hasKeys(providerId: String): Boolean = keysFor(providerId).isNotEmpty()
}

// ------------------------------------------------------------------ state

/** Mutable per-key / per-lane / per-model health. Persist via [snapshot]. */
class CooldownStore {
    class Entry {
        var disabled: Boolean = false // 401: permanent until user re-enables
        var cooldownUntilMs: Long = 0L
        var cooldownSetMs: Long = 0L // when the park was set (race guard)
        var usesToday: Int = 0
        var dayBucket: String = "" // Pacific yyyy-MM-dd the counter belongs to
        var lastUsedMs: Long = 0L
        val recentUsesMs: ArrayDeque<Long> = ArrayDeque() // RPM window
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    fun entry(id: String): Entry = entries.getOrPut(id) { Entry() }

    fun isParked(id: String, nowMs: Long): Boolean {
        val e = entries[id] ?: return false
        return synchronized(e) { e.disabled || e.cooldownUntilMs > nowMs }
    }

    /** User re-enabled a 401-disabled key (or a key test succeeded). */
    fun reEnable(id: String) {
        entries[id]?.let {
            synchronized(it) {
                it.disabled = false
                it.cooldownUntilMs = 0L
                it.cooldownSetMs = 0L
            }
        }
    }

    /**
     * Evict entries that carry no live state (L7): not disabled, not
     * parked, and idle past a day. Deleted keys and rotated discovery
     * model ids must not accumulate for the process lifetime.
     */
    fun prune(nowMs: Long) {
        entries.entries.removeIf { (_, e) ->
            synchronized(e) {
                // lastUsedMs == 0 means "state preset, never used
                // through the Router" (e.g. a restored budget): keep.
                !e.disabled && e.cooldownUntilMs <= nowMs &&
                    e.lastUsedMs > 0 && nowMs - e.lastUsedMs > PRUNE_IDLE_MS
            }
        }
    }

    /** Plain-data snapshot for DataStore/Room persistence by the caller. */
    fun snapshot(): Map<String, Map<String, Any>> = entries.mapValues { (_, e) ->
        synchronized(e) {
            mapOf(
                "disabled" to e.disabled,
                "cooldownUntilMs" to e.cooldownUntilMs,
                "usesToday" to e.usesToday,
                "dayBucket" to e.dayBucket,
                "lastUsedMs" to e.lastUsedMs,
            )
        }
    }

    fun restore(snapshot: Map<String, Map<String, Any>>) {
        // Clamp restored values (L7): a corrupt/hostile snapshot must
        // not park a key for years or poison the counters.
        val nowMs = System.currentTimeMillis()
        snapshot.forEach { (id, fields) ->
            val e = entry(id)
            synchronized(e) {
                e.disabled = fields["disabled"] as? Boolean ?: false
                e.cooldownUntilMs = ((fields["cooldownUntilMs"] as? Number)
                    ?.toLong() ?: 0L)
                    .coerceIn(0L, nowMs + MAX_RESTORED_PARK_MS)
                e.cooldownSetMs = 0L
                e.usesToday = ((fields["usesToday"] as? Number)?.toInt() ?: 0)
                    .coerceIn(0, MAX_RESTORED_USES)
                e.dayBucket = fields["dayBucket"] as? String ?: ""
                e.lastUsedMs = ((fields["lastUsedMs"] as? Number)?.toLong() ?: 0L)
                    .coerceIn(0L, nowMs)
            }
        }
    }

    private companion object {
        const val PRUNE_IDLE_MS = 24 * 60 * 60_000L
        const val MAX_RESTORED_PARK_MS = 7 * 24 * 60 * 60_000L
        const val MAX_RESTORED_USES = 1_000_000
    }
}

// ----------------------------------------------------------------- result

data class RoutedResult(
    val result: ChatResult,
    val providerId: String,
    val model: String,
    /** Fingerprint of the key used; null on a keyless lane. */
    val keyId: String?,
    val attempts: Int,
    val usedKeylessLane: Boolean,
    /** True when the serving lane may train on prompts — UI must label it. */
    val trainsOnPrompts: Boolean,
    /**
     * True when a tool-support 400 forced a bare retry without tools
     * (M10): the text reply is NOT a tool round, callers must not
     * treat it as the agent loop's final answer without checking.
     */
    val toolsDropped: Boolean = false,
)

/** Every candidate failed/parked. [lastError] is scrubbed and showable. */
class NoProviderAvailableException(
    val attempts: Int,
    val lastError: ApiException?,
) : Exception(
    "No provider available after $attempts attempt(s)" +
        (lastError?.let { ": ${it.message}" } ?: " (all keys/lanes parked or none configured)"),
    lastError,
)

/**
 * A stream failed AFTER visible content was already emitted. The router
 * does not silently restart on another model (the UI would show the text
 * twice); the caller decides whether to retry the whole turn.
 */
class PartialStreamException(val causeError: ApiException) :
    Exception("Stream failed mid-reply: ${causeError.message}", causeError)

// ----------------------------------------------------------------- router

class Router(
    private val keySource: KeySource,
    private val cooldowns: CooldownStore = CooldownStore(),
    private val clientFor: (ProviderConfig) -> OpenAiCompatClient = { OpenAiCompatClient(it) },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /** Discovery cache: providerId -> (expiresAtMs, ordered modelIds). */
    private val discoveryCache = ConcurrentHashMap<String, Pair<Long, List<String>>>()

    /** In-flight keyless sends per provider, for the concurrency cap (M12). */
    private val laneInFlight = ConcurrentHashMap<String, AtomicInteger>()

    /**
     * Run one turn. Candidates: own-key chain (only providers the user has
     * keys for) then keyless lanes — or keyless first when [preferFree] or
     * no own keys exist. [explicit] (user's model pick) is tried first and
     * still falls back, subject to the keyless/free-only gates (M8).
     * Deltas stream via [onDelta] as they arrive.
     *
     * [deadlineMs] is the idle budget (no delta for this long = dead
     * stream, M3); the total cap is task-scaled (coding/planning get
     * at least [CODING_TOTAL_DEADLINE_MS]) so a long legitimate coding
     * stream is not killed mid-reply.
     */
    suspend fun chat(
        task: TaskClass,
        messages: List<ChatMessage>,
        tools: List<ToolDef> = emptyList(),
        toolChoice: String = "auto",
        maxTokens: Int? = null,
        temperature: Double? = null,
        reasoningEffort: String? = null,
        explicit: ModelRef? = null,
        preferFree: Boolean = false,
        allowKeyless: Boolean = true,
        maxAttempts: Int = 24,
        deadlineMs: Long = 180_000L,
        onDelta: (String) -> Unit = {},
        onReasoningDelta: (String) -> Unit = {},
        onAttempt: (providerId: String, model: String) -> Unit = { _, _ -> },
    ): RoutedResult {
        val totalCapMs = when {
            deadlineMs <= 0 -> deadlineMs // already expired: no floor
            task == TaskClass.CODING || task == TaskClass.PLANNING ->
                maxOf(deadlineMs, CODING_TOTAL_DEADLINE_MS)
            else -> deadlineMs
        }
        val deadline = clock() + totalCapMs
        cooldowns.prune(clock())

        // Snapshot keys once per provider per turn (M7): keysFor
        // decrypts every secret in the real wiring, so per-candidate
        // calls meant hundreds of Keystore decryptions per round.
        val keysCache = mutableMapOf<String, List<KeyEntry>>()
        fun keysSnapshot(providerId: String): List<KeyEntry> =
            keysCache.getOrPut(providerId) { keySource.keysFor(providerId) }
        val hasKeysCache = mutableMapOf<String, Boolean>()
        fun hasKeys(providerId: String): Boolean =
            hasKeysCache.getOrPut(providerId) { keySource.hasKeys(providerId) }

        val candidates = buildCandidates(task, explicit, preferFree, allowKeyless) {
            hasKeys(it)
        }
        var attempts = 0
        var lastError: ApiException? = null
        var consecutiveTransport = 0
        val transportFailedProviders = mutableSetOf<String>()
        val healthSkippedIndices = mutableListOf<Int>()

        // Pass 0 skips health-flagged lanes; pass 1 retries only those
        // (fail-open) when nothing else served the turn.
        for (pass in 0..1) {
            val indices = if (pass == 0) {
                candidates.indices.toList()
            } else {
                if (healthSkippedIndices.isEmpty()) break
                healthSkippedIndices.toList()
            }
            for (index in indices) {
                if (attempts >= maxAttempts || clock() >= deadline) break
                if (consecutiveTransport >= MAX_CONSECUTIVE_TRANSPORT) break
                val candidate = candidates[index]
                val provider = Providers.byId(candidate.providerId) ?: continue
                // A tool-needing turn must not land on a chat-only lane/model.
                if (tools.isNotEmpty() &&
                    (!provider.supportsTools || !candidate.supportsTools)
                ) {
                    continue
                }
                // Health auto-skip (pass 0 only): a lane the checker
                // recently found dead is deferred, never hard-blocked.
                if (pass == 0 && HealthGate.isLaneSkipped(provider.id, clock())) {
                    healthSkippedIndices.add(index)
                    continue
                }
                if (provider.id in transportFailedProviders) continue
                // Account-wide park (402 / Groq-OpenRouter daily quota).
                if (cooldowns.isParked(providerParkId(provider.id), clock())) continue
                // Discovery lanes carry a blank model until resolved:
                // parking must key on the RESOLVED id, never the blank
                // placeholder.
                if (candidate.model.isNotBlank() &&
                    cooldowns.isParked(modelParkId(provider.id, candidate.model), clock())
                ) {
                    continue
                }

                val model = resolveModel(provider, candidate, deadline) {
                    attempts++ // discovery is a real provider call (L12)
                } ?: continue
                if (cooldowns.isParked(modelParkId(provider.id, model), clock())) continue
                // Free-only re-check on the resolved id (M8): a
                // discovery catalog must not rotate in a paid model.
                if (!Providers.isFreeModel(provider.id, model)) continue
                val keys: List<KeyEntry?> = if (provider.keyless) {
                    listOf(null)
                } else {
                    orderedKeys(keysSnapshot(provider.id), clock())
                }
                if (keys.isEmpty()) continue

                for (key in keys) {
                    if (attempts >= maxAttempts || clock() >= deadline) break
                    if (consecutiveTransport >= MAX_CONSECUTIVE_TRANSPORT) break
                    val attemptStartMs = clock()
                    val stateId = key?.id ?: laneId(provider.id)
                    if (cooldowns.isParked(stateId, attemptStartMs)) continue
                    // Per key+model quota park (H2).
                    if (cooldowns.isParked(
                            quotaParkId(stateId, provider.id, model),
                            attemptStartMs,
                        )
                    ) {
                        continue
                    }
                    // Reserve RPM + daily budget atomically BEFORE
                    // sending; keyless lanes reserve pacing instead.
                    var reservedAtMs = attemptStartMs
                    var laneReserved = false
                    if (key != null) {
                        if (!tryReserve(provider, key, attemptStartMs)) continue
                    } else {
                        if (!tryReserveLane(provider, attemptStartMs)) continue
                        laneReserved = true
                    }

                    try {
                        var emitted = false
                        var reasoningOnly = false
                        var skipCandidate = false
                        var sendTools = tools
                        var toolsDropped = false
                        // At most two sends per key: the second only if
                        // the first 400s specifically about tool support
                        // (retry bare, same key).
                        var toolRetryUsed = false
                        while (true) {
                            attempts++
                            onAttempt(provider.id, model)
                            val lastActivityMs = AtomicLong(clock())
                            val sawDelta = AtomicBoolean(false)
                            try {
                                val result = streamWithDeadline(
                                    provider = provider,
                                    model = model,
                                    request = ChatRequest(
                                        model = model,
                                        messages = messages,
                                        tools = sendTools,
                                        toolChoice = toolChoice,
                                        maxTokens = maxTokens,
                                        temperature = temperature,
                                        reasoningEffort = reasoningEffort
                                            ?: if (task == TaskClass.PLANNING) {
                                                "high"
                                            } else {
                                                null
                                            },
                                    ),
                                    apiKey = key?.secret,
                                    idleMs = deadlineMs,
                                    totalDeadlineMs = deadline,
                                    lastActivityMs = lastActivityMs,
                                    sawDelta = sawDelta,
                                    onDelta = {
                                        emitted = true
                                        lastActivityMs.set(clock())
                                        sawDelta.set(true)
                                        onDelta(it)
                                    },
                                    onReasoningDelta = {
                                        // Reasoning shown to the UI counts
                                        // as emitted (L1): a fallback
                                        // would duplicate it.
                                        emitted = true
                                        lastActivityMs.set(clock())
                                        sawDelta.set(true)
                                        onReasoningDelta(it)
                                    },
                                )

                                if (result.content.isBlank() &&
                                    result.toolCalls.isEmpty()
                                ) {
                                    // Reasoning-only is still an empty
                                    // reply: callers consume
                                    // content/toolCalls. It is
                                    // model/request-shaped, so the catch
                                    // below does not park the innocent
                                    // key/lane and skips this model's
                                    // other keys.
                                    reasoningOnly = result.reasoning.isNotBlank()
                                    val kind = if (reasoningOnly) {
                                        "reasoning-only reply, no content"
                                    } else {
                                        "empty reply"
                                    }
                                    throw ApiException(
                                        provider.id, model, 502,
                                        "$kind (finish=${result.finishReason})",
                                    )
                                }
                                recordSuccess(
                                    stateId = stateId,
                                    quotaId = quotaParkId(stateId, provider.id, model),
                                    modelId = modelParkId(provider.id, model),
                                    attemptStartMs = attemptStartMs,
                                )
                                return RoutedResult(
                                    result = result,
                                    providerId = provider.id,
                                    model = model,
                                    keyId = key?.id,
                                    attempts = attempts,
                                    usedKeylessLane = provider.keyless,
                                    trainsOnPrompts = provider.trainsOnPrompts,
                                    toolsDropped = toolsDropped,
                                )
                            } catch (e: CancellationException) {
                                // Stop pressed: no cooldown, no fallback.
                                // The daily reservation is refunded; the
                                // RPM slot stays spent.
                                if (key != null) {
                                    refundDaily(provider, key, reservedAtMs)
                                }
                                throw e
                            } catch (e: ApiException) {
                                lastError = e
                                if (e.mentionsTools && sendTools.isNotEmpty() &&
                                    !toolRetryUsed && !emitted &&
                                    attempts < maxAttempts && clock() < deadline
                                ) {
                                    // The bare retry is a second real
                                    // request: reserve for it too, or it
                                    // bypasses the caps.
                                    val retryNow = clock()
                                    if (key == null ||
                                        tryReserve(provider, key, retryNow)
                                    ) {
                                        reservedAtMs = retryNow
                                        toolRetryUsed = true
                                        toolsDropped = true
                                        sendTools = emptyList()
                                        continue
                                    }
                                    // No budget for the retry: fall
                                    // through and record the failure.
                                }
                                // Transport/timeout (no HTTP response)
                                // does not consume the daily budget.
                                if (key != null && e.httpStatus == null) {
                                    refundDaily(provider, key, reservedAtMs)
                                }
                                recordFailure(
                                    provider, candidate, model, stateId, e,
                                    park = !reasoningOnly,
                                )
                                val isTransport = e.httpStatus == null &&
                                    !e.isLocalDeadline
                                if (isTransport) {
                                    consecutiveTransport++
                                    transportFailedProviders.add(provider.id)
                                } else if (e.httpStatus != null) {
                                    consecutiveTransport = 0
                                }
                                if (emitted) throw PartialStreamException(e)
                                // Transport: other keys on this model
                                // may still work; the provider is
                                // skipped for later candidates and 3
                                // in a row abort the chain (M1).
                                skipCandidate = reasoningOnly ||
                                    e.httpStatus == 402 ||
                                    (e.httpStatus == 400 && !e.isModelFault &&
                                        !e.isInvalidKey) ||
                                    // Account/org-wide quota: other keys
                                    // on this provider would fail the
                                    // same way this turn.
                                    (e.isDailyQuota &&
                                        provider.id != Providers.GEMINI.id &&
                                        !provider.keyless) ||
                                    (e.isRateLimited &&
                                        provider.id != Providers.GEMINI.id &&
                                        !provider.keyless)
                                break // next key or next candidate
                            }
                        }
                        if (skipCandidate) break
                    } finally {
                        if (laneReserved) releaseLane(provider.id)
                    }
                }
            }
        }
        throw NoProviderAvailableException(attempts, lastError)
    }

    /**
     * Stream with an idle deadline (M3): the attempt dies only when no
     * delta arrives for [idleMs] (first byte gets the provider's
     * read-timeout allowance, M4) or the task-scaled total cap passes.
     * A local deadline throws a marked [ApiException] that
     * [recordFailure] never parks for.
     */
    private suspend fun streamWithDeadline(
        provider: ProviderConfig,
        model: String,
        request: ChatRequest,
        apiKey: String?,
        idleMs: Long,
        totalDeadlineMs: Long,
        lastActivityMs: AtomicLong,
        sawDelta: AtomicBoolean,
        onDelta: (String) -> Unit,
        onReasoningDelta: (String) -> Unit,
    ): ChatResult = coroutineScope {
        val firstByteIdleMs = maxOf(
            idleMs,
            (provider.readTimeoutSec ?: 0) * 1000L,
        )
        val deferred = async {
            clientFor(provider).streamSuspend(
                request,
                apiKey = apiKey,
                onDelta = onDelta,
                onReasoningDelta = onReasoningDelta,
            )
        }
        try {
            while (true) {
                val nowMs = clock()
                val idleLimit = if (sawDelta.get()) idleMs else firstByteIdleMs
                val remaining = minOf(
                    totalDeadlineMs - nowMs,
                    lastActivityMs.get() + idleLimit - nowMs,
                )
                if (remaining <= 0) {
                    deferred.cancel()
                    throw ApiException(
                        provider.id, model, null, "deadline exceeded",
                        isLocalDeadline = true,
                    )
                }
                // Poll in slices so activity/clock movement is seen;
                // await returns as soon as the stream completes.
                val done = withTimeoutOrNull(remaining.coerceIn(1L, 5_000L)) {
                    deferred.await()
                }
                if (done != null) return@coroutineScope done
                if (deferred.isCompleted) return@coroutineScope deferred.await()
            }
            @Suppress("UNREACHABLE_CODE")
            throw IllegalStateException("unreachable")
        } catch (e: CancellationException) {
            deferred.cancel()
            throw e
        }
    }

    // ------------------------------------------------------------ candidates

    private fun buildCandidates(
        task: TaskClass,
        explicit: ModelRef?,
        preferFree: Boolean,
        allowKeyless: Boolean,
        hasKeys: (String) -> Boolean,
    ): List<ModelRef> {
        val own = Providers.chainFor(task).filter { hasKeys(it.providerId) }
        val free = if (allowKeyless) Providers.freeChain(task) else emptyList()
        val ordered = when {
            preferFree -> free + own
            own.isEmpty() -> free
            else -> own + free
        }
        // Explicit pick is gated like everything else (M8): no keyless
        // lane when keyless is off, no paid model on a free-only
        // provider. Unknown providers are dropped here too.
        val gatedExplicit = explicit?.takeIf { ref ->
            val provider = Providers.byId(ref.providerId)
            provider != null &&
                (allowKeyless || !provider.keyless) &&
                Providers.isFreeModel(ref.providerId, ref.model)
        }
        val withExplicit = if (gatedExplicit != null) {
            listOf(gatedExplicit) + ordered
        } else {
            ordered
        }
        return withExplicit.distinctBy { it.providerId to it.model }
    }

    /**
     * Resolve a discovery lane's rotating model id (cached 1 h / 5 min).
     * The full ordered catalog is cached and the first non-parked id
     * wins (M6): a dead first entry must not pin the lane for an hour.
     * Discovery is bounded by the turn deadline and its failures are
     * classified by status (L10). [onFetch] counts the real request.
     */
    private suspend fun resolveModel(
        provider: ProviderConfig,
        candidate: ModelRef,
        deadlineMs: Long,
        onFetch: () -> Unit,
    ): String? {
        if (candidate.model.isNotBlank()) return candidate.model
        val now = clock()
        discoveryCache[provider.id]?.let { (expiresAt, models) ->
            if (expiresAt > now) return pickDiscovered(provider, models)
        }
        val remainingMs = deadlineMs - clock()
        if (remainingMs <= 0) return null
        onFetch()
        val models = try {
            withTimeoutOrNull(remainingMs) {
                withContext(Dispatchers.IO) { clientFor(provider).listModels(null) }
            } ?: return null // deadline: no park, no cache poisoning
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            discoveryCache[provider.id] =
                (clock() + DISCOVERY_FAIL_CACHE_MS) to emptyList()
            val failNow = clock()
            when {
                e.httpStatus == 401 || e.httpStatus == 403 ->
                    park(laneId(provider.id), failNow + KEYLESS_AUTH_PARK_MS)
                e.httpStatus == 402 ->
                    park(providerParkId(provider.id), failNow + 60 * 60_000L)
                e.isRateLimited -> {
                    val retryAfterMs = (e.retryAfterSeconds ?: 0L)
                        .coerceIn(0L, MAX_RETRY_AFTER_MS / 1000L) * 1000L
                    park(
                        laneId(provider.id),
                        failNow + retryAfterMs.coerceIn(
                            KEYLESS_429_MIN_MS,
                            KEYLESS_429_MAX_MS,
                        ),
                    )
                }
                else -> park(laneId(provider.id), failNow + LANE_5XX_PARK_MS)
            }
            return null
        } catch (e: Exception) {
            discoveryCache[provider.id] =
                (clock() + DISCOVERY_FAIL_CACHE_MS) to emptyList()
            park(laneId(provider.id), clock() + LANE_5XX_PARK_MS)
            return null
        }
        // Prefer free-marked ids when the catalog marks them; embedding
        // models are not chat models and go last (M6).
        val ordered = models
            .sortedWith(
                compareBy(
                    { if (it.contains("embed", ignoreCase = true)) 1 else 0 },
                    { if (it.endsWith(":free")) 0 else 1 },
                ),
            )
        discoveryCache[provider.id] = (clock() + DISCOVERY_OK_CACHE_MS) to ordered
        return pickDiscovered(provider, ordered)
    }

    /** First catalog id that is free and not model/quota parked (M6). */
    private fun pickDiscovered(
        provider: ProviderConfig,
        models: List<String>,
    ): String? {
        val now = clock()
        return models.firstOrNull { model ->
            Providers.isFreeModel(provider.id, model) &&
                !cooldowns.isParked(modelParkId(provider.id, model), now) &&
                !cooldowns.isParked(
                    quotaParkId(laneId(provider.id), provider.id, model),
                    now,
                )
        }
    }

    /**
     * Least-used first, interleaved across account groups so one Gmail's
     * quota is not drained first: G1-K1, G2-K1, G1-K2, G2-K2, …
     */
    private fun orderedKeys(keys: List<KeyEntry>, nowMs: Long): List<KeyEntry> {
        // Snapshot counters under each entry's lock (concurrent turns
        // mutate them in tryReserve); sorting on live fields races.
        // Roll the Pacific day first (L12) or ordering is stale after
        // midnight until each key is next reserved.
        val stats = keys.associate { key ->
            val e = cooldowns.entry(key.id)
            key.id to synchronized(e) {
                rollDay(e, nowMs)
                e.usesToday to e.lastUsedMs
            }
        }
        val byGroup = keys.groupBy { it.group ?: it.id }
            .values
            .map { group ->
                group.sortedWith(
                    compareBy(
                        { stats.getValue(it.id).first },
                        { stats.getValue(it.id).second },
                    ),
                )
            }
            .sortedBy { group -> group.minOf { stats.getValue(it.id).first } }
        val out = mutableListOf<KeyEntry>()
        var round = 0
        while (out.size < keys.size) {
            for (group in byGroup) group.getOrNull(round)?.let(out::add)
            round++
        }
        return out
    }

    // --------------------------------------------------------------- budgets

    /** Daily budget entry id + cap, or null when the provider has none. */
    private fun budgetFor(provider: ProviderConfig, key: KeyEntry): Pair<String, Int>? =
        when (provider.id) {
            Providers.GEMINI.id -> "budget:gemini:${key.projectId ?: key.id}" to 500
            Providers.GROQ.id -> "budget:groq" to 1000
            Providers.OPENROUTER.id -> "budget:openrouter" to 50
            else -> null
        }

    /**
     * Pre-send pacing, reserved atomically: per-key RPM (default 15) +
     * daily budgets (Gemini 500/project, Groq 1000 shared, OpenRouter 50
     * shared). Check and increment happen under the same locks (key entry
     * first, then the shared budget — always in that order), so concurrent
     * turns cannot all pass the check and overshoot. Every sent request
     * spends an RPM slot, success or failure; the daily count is refunded
     * by [refundDaily] when no HTTP response came back. Counters roll over
     * on the Pacific day.
     */
    private fun tryReserve(provider: ProviderConfig, key: KeyEntry, nowMs: Long): Boolean {
        val entry = cooldowns.entry(key.id)
        val budgetSpec = budgetFor(provider, key)
        synchronized(entry) {
            while (entry.recentUsesMs.isNotEmpty() &&
                entry.recentUsesMs.first() <= nowMs - 60_000L
            ) {
                entry.recentUsesMs.removeFirst()
            }
            if (entry.recentUsesMs.size >= RPM_PER_KEY) return false
            if (budgetSpec != null) {
                val (budgetId, cap) = budgetSpec
                val budget = cooldowns.entry(budgetId)
                synchronized(budget) {
                    rollDay(budget, nowMs)
                    if (budget.usesToday >= cap) return false
                    budget.usesToday++
                    budget.lastUsedMs = nowMs
                }
            }
            entry.recentUsesMs.addLast(nowMs)
            rollDay(entry, nowMs)
            entry.usesToday++
            entry.lastUsedMs = nowMs
            return true
        }
    }

    /**
     * Keyless pacing reservation (M12): per-lane min-interval and
     * concurrency cap, checked and recorded atomically before sending
     * so parallel coders cannot stampede a 1-req/45 s lane into a 429
     * park for everyone. The use is counted here, success or failure.
     */
    private fun tryReserveLane(provider: ProviderConfig, nowMs: Long): Boolean {
        val counter = laneInFlight.getOrPut(provider.id) { AtomicInteger(0) }
        synchronized(counter) {
            if (counter.get() >= provider.maxConcurrent) return false
            val entry = cooldowns.entry(laneId(provider.id))
            synchronized(entry) {
                if (provider.minIntervalMs > 0 && entry.lastUsedMs > 0 &&
                    nowMs - entry.lastUsedMs < provider.minIntervalMs
                ) {
                    return false
                }
                while (entry.recentUsesMs.isNotEmpty() &&
                    entry.recentUsesMs.first() <= nowMs - 60_000L
                ) {
                    entry.recentUsesMs.removeFirst()
                }
                entry.recentUsesMs.addLast(nowMs)
                rollDay(entry, nowMs)
                entry.usesToday++
                entry.lastUsedMs = nowMs
            }
            counter.incrementAndGet()
            return true
        }
    }

    private fun releaseLane(providerId: String) {
        laneInFlight[providerId]?.let { counter ->
            synchronized(counter) {
                if (counter.get() > 0) counter.decrementAndGet()
            }
        }
    }

    /**
     * Give back one daily-budget count reserved at [reservedAtMs] (no HTTP
     * response / cancelled), including the per-key counter (L12). No-op
     * if the Pacific day has rolled over since — decrementing the new
     * day's counter would under-count it. The RPM slot is never refunded.
     */
    private fun refundDaily(provider: ProviderConfig, key: KeyEntry, reservedAtMs: Long) {
        val reservedDay = pacificDay(reservedAtMs)
        val keyEntry = cooldowns.entry(key.id)
        synchronized(keyEntry) {
            if (keyEntry.dayBucket == reservedDay && keyEntry.usesToday > 0) {
                keyEntry.usesToday--
            }
        }
        val (budgetId, _) = budgetFor(provider, key) ?: return
        val budget = cooldowns.entry(budgetId)
        synchronized(budget) {
            if (budget.dayBucket == reservedDay && budget.usesToday > 0) {
                budget.usesToday--
            }
        }
    }

    private fun rollDay(entry: CooldownStore.Entry, nowMs: Long) {
        val today = pacificDay(nowMs)
        if (entry.dayBucket != today) {
            entry.dayBucket = today
            entry.usesToday = 0
        }
    }

    // -------------------------------------------------------------- outcomes

    private fun recordSuccess(
        stateId: String,
        quotaId: String,
        modelId: String,
        attemptStartMs: Long,
    ) {
        // Keyed RPM/daily counters were spent in tryReserve, keyless
        // pacing in tryReserveLane; nothing left to count here.
        val now = clock()
        for (id in listOf(stateId, quotaId, modelId)) {
            val entry = cooldowns.entry(id)
            synchronized(entry) {
                // Clear only parks that predate this attempt: a park
                // set by a concurrent turn while this request was in
                // flight is newer information and must survive. Never
                // clears 401-disable.
                if (entry.cooldownSetMs <= attemptStartMs) {
                    entry.cooldownUntilMs = 0L
                    entry.cooldownSetMs = 0L
                }
                if (id == stateId) entry.lastUsedMs = now
            }
        }
    }

    private fun recordFailure(
        provider: ProviderConfig,
        candidate: ModelRef,
        resolvedModel: String,
        stateId: String,
        error: ApiException,
        park: Boolean = true,
    ) {
        val now = clock()
        val entry = cooldowns.entry(stateId)
        synchronized(entry) { entry.lastUsedMs = now }
        // Reasoning-only reply: no park (see chat()). A local deadline
        // is our own timeout, not a provider fault (M3).
        if (!park || error.isLocalDeadline) return

        when {
            error.httpStatus == 401 || error.isInvalidKey -> {
                if (provider.keyless) park(stateId, now + KEYLESS_AUTH_PARK_MS)
                else synchronized(entry) { entry.disabled = true } // permanent
            }
            error.httpStatus == 403 -> {
                if (provider.keyless) park(stateId, now + KEYLESS_AUTH_PARK_MS)
                else park(stateId, now + 60 * 60_000L)
            }
            error.isDailyQuota -> {
                // Gemini quota is per project+model; Groq/OpenRouter
                // daily limits are account-wide (M2/H2).
                if (provider.keyless || provider.id == Providers.GEMINI.id) {
                    park(
                        quotaParkId(stateId, provider.id, resolvedModel),
                        nextPacificMidnightMs(now),
                    )
                } else {
                    park(providerParkId(provider.id), nextPacificMidnightMs(now))
                }
            }
            error.isRateLimited -> {
                // Cap BEFORE multiplying: an absurd Retry-After (years,
                // or a value that overflows Long when scaled to ms)
                // must not park a key/lane indefinitely. Daily quota
                // is handled above; per-minute never needs > 1 h.
                val retryAfterMs = (error.retryAfterSeconds ?: 0L)
                    .coerceIn(0L, MAX_RETRY_AFTER_MS / 1000L) * 1000L
                val parkMs = if (provider.keyless) {
                    retryAfterMs.coerceIn(KEYLESS_429_MIN_MS, KEYLESS_429_MAX_MS)
                } else {
                    retryAfterMs.coerceIn(65_000L, MAX_RETRY_AFTER_MS)
                }
                park(quotaParkId(stateId, provider.id, resolvedModel), now + parkMs)
            }
            error.httpStatus == 402 -> {
                // Credits are account-wide (M2): park the provider,
                // not each key in turn.
                park(providerParkId(provider.id), now + 60 * 60_000L)
            }
            error.isModelFault -> {
                // Park the resolved model, not candidate.model (blank
                // on discovery lanes), for a bounded window (L3) — a
                // misclassified/transient fault must not kill the
                // model for the whole day. Evict the discovery cache
                // so the lane re-resolves; pickDiscovered also skips
                // parked ids in a cached catalog.
                park(modelParkId(provider.id, resolvedModel), now + MODEL_FAULT_PARK_MS)
                if (candidate.model.isBlank()) discoveryCache.remove(provider.id)
            }
            error.httpStatus == 400 -> park(stateId, now + 60_000L) // request fault
            error.httpStatus == null -> {
                // Transport: the network, not the key/lane (M1). No
                // park; chat() skips this provider for the turn.
            }
            else -> {
                // 5xx/408/3xx: provider/model-shaped, not key-shaped
                // (M1). Park the model briefly; the key stays usable
                // for other models and the next turn.
                park(modelParkId(provider.id, resolvedModel), now + LANE_5XX_PARK_MS)
            }
        }
    }

    private fun park(id: String, untilMs: Long) {
        val entry = cooldowns.entry(id)
        synchronized(entry) {
            if (untilMs > entry.cooldownUntilMs) {
                entry.cooldownUntilMs = untilMs
                entry.cooldownSetMs = clock()
                entry.lastUsedMs = entry.cooldownSetMs
            }
        }
    }

    private fun laneId(providerId: String) = "lane:$providerId"
    private fun modelParkId(providerId: String, model: String) =
        "model:$providerId:$model"
    private fun providerParkId(providerId: String) = "provider:$providerId"
    private fun quotaParkId(stateId: String, providerId: String, model: String) =
        "quota:$stateId:$providerId:$model"

    companion object {
        private const val RPM_PER_KEY = 15
        private const val LANE_5XX_PARK_MS = 30_000L
        private const val MODEL_FAULT_PARK_MS = 60 * 60_000L
        private const val KEYLESS_AUTH_PARK_MS = 15 * 60_000L
        private const val KEYLESS_429_MIN_MS = 5 * 60_000L
        private const val KEYLESS_429_MAX_MS = 60 * 60_000L
        private const val MAX_RETRY_AFTER_MS = 60 * 60_000L
        private const val DISCOVERY_OK_CACHE_MS = 60 * 60_000L
        private const val DISCOVERY_FAIL_CACHE_MS = 5 * 60_000L
        private const val MAX_CONSECUTIVE_TRANSPORT = 3
        private const val CODING_TOTAL_DEADLINE_MS = 600_000L

        private val PACIFIC: ZoneId = ZoneId.of("America/Los_Angeles")

        /** RPD resets at midnight Pacific, not device time (R8 §6). */
        fun nextPacificMidnightMs(nowMs: Long): Long =
            Instant.ofEpochMilli(nowMs).atZone(PACIFIC)
                .toLocalDate().plusDays(1).atStartOfDay(PACIFIC)
                .toInstant().toEpochMilli()

        fun pacificDay(nowMs: Long): String =
            Instant.ofEpochMilli(nowMs).atZone(PACIFIC).toLocalDate().toString()
    }
}
