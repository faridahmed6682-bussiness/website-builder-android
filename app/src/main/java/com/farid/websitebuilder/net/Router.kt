package com.farid.websitebuilder.net

import com.farid.websitebuilder.health.HealthGate
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Provider/model/key selection with fallback + cooldown (R8 §6, R3 §4.4).
 *
 * Rules ported from the site:
 *  - same model, next key first (Gemini quota is per project); only when
 *    every key for a model is parked does the chain drop to the next model;
 *  - keys are least-used first, interleaved across account/Gmail groups;
 *  - 401 disables a key permanently (until the user re-enables it);
 *  - daily 429 parks until midnight **Pacific** (RPD reset), per-minute
 *    429 parks max(65 s, Retry-After) capped at 1 h (a buggy/hostile
 *    Retry-After must not park a key for days), other failures park 60 s (key) /
 *    30 s (keyless lane), keyless 401/403 parks 15 min, 402 parks 1 h;
 *  - Groq/OpenRouter daily budgets are account-wide — rotating keys does
 *    not multiply them; Gemini's is per project;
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
        snapshot.forEach { (id, fields) ->
            val e = entry(id)
            synchronized(e) {
                e.disabled = fields["disabled"] as? Boolean ?: false
                e.cooldownUntilMs = (fields["cooldownUntilMs"] as? Number)?.toLong() ?: 0L
                e.cooldownSetMs = 0L
                e.usesToday = (fields["usesToday"] as? Number)?.toInt() ?: 0
                e.dayBucket = fields["dayBucket"] as? String ?: ""
                e.lastUsedMs = (fields["lastUsedMs"] as? Number)?.toLong() ?: 0L
            }
        }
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
    /** Discovery cache: providerId -> (expiresAtMs, modelIds). */
    private val discoveryCache = ConcurrentHashMap<String, Pair<Long, List<String>>>()

    /**
     * Run one turn. Candidates: own-key chain (only providers the user has
     * keys for) then keyless lanes — or keyless first when [preferFree] or
     * no own keys exist. [explicit] (user's model pick) is tried first and
     * still falls back. Deltas stream via [onDelta] as they arrive.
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
        val deadline = clock() + deadlineMs
        val candidates = buildCandidates(task, explicit, preferFree, allowKeyless)
        var attempts = 0
        var lastError: ApiException? = null

        for (candidate in candidates) {
            if (attempts >= maxAttempts || clock() >= deadline) break
            val provider = Providers.byId(candidate.providerId) ?: continue
            // A tool-needing turn must not land on a chat-only lane/model.
            if (tools.isNotEmpty() && (!provider.supportsTools || !candidate.supportsTools)) continue
            // Health auto-skip: a lane the checker recently found dead /
            // quota-parked is not retried until its skip window lapses.
            if (HealthGate.isLaneSkipped(provider.id, clock())) continue
            // Discovery lanes carry a blank model until resolved: parking
            // must key on the RESOLVED id, never the blank placeholder
            // (that would block the whole lane until midnight even after
            // the catalog rotates to a healthy model).
            if (candidate.model.isNotBlank() &&
                cooldowns.isParked(modelParkId(provider.id, candidate.model), clock())
            ) continue

            val model = resolveModel(provider, candidate) ?: continue
            if (cooldowns.isParked(modelParkId(provider.id, model), clock())) continue
            val keys: List<KeyEntry?> = if (provider.keyless) {
                listOf(null)
            } else {
                orderedKeys(provider.id)
            }
            if (keys.isEmpty()) continue

            for (key in keys) {
                if (attempts >= maxAttempts || clock() >= deadline) break
                val attemptStartMs = clock()
                val stateId = key?.id ?: laneId(provider.id)
                if (cooldowns.isParked(stateId, attemptStartMs)) continue
                // Reserve RPM + daily budget atomically BEFORE sending:
                // a check-then-count-afterwards split lets concurrent
                // turns all pass the check and overshoot both caps.
                var reservedAtMs = attemptStartMs
                if (key != null && !tryReserve(provider, key, attemptStartMs)) continue

                attempts++
                onAttempt(provider.id, model)
                var emitted = false
                var reasoningOnly = false
                var skipCandidate = false
                var sendTools = tools
                // At most two sends per key: the second only if the first
                // 400s specifically about tools (retry bare, same key).
                var toolRetryUsed = false
                while (true) {
                    try {
                        val result = withTimeoutOrNull((deadline - clock()).coerceAtLeast(1)) {
                            clientFor(provider).streamSuspend(
                                ChatRequest(
                                    model = model,
                                    messages = messages,
                                    tools = sendTools,
                                    toolChoice = toolChoice,
                                    maxTokens = maxTokens,
                                    temperature = temperature,
                                    reasoningEffort = reasoningEffort
                                        ?: if (task == TaskClass.PLANNING) "high" else null,
                                ),
                                apiKey = key?.secret,
                                onDelta = { emitted = true; onDelta(it) },
                                onReasoningDelta = onReasoningDelta,
                            )
                        } ?: throw ApiException(provider.id, model, null, "deadline exceeded")

                        if (result.content.isBlank() && result.toolCalls.isEmpty()) {
                            // Reasoning-only is still an empty reply: callers
                            // consume content/toolCalls, so returning it
                            // would hand the UI an empty assistant turn.
                            // Fall back instead. Unlike a plain empty reply
                            // (park + next key, as before), reasoning-only
                            // is model/request-shaped (effort/token budget),
                            // so the catch below does not park the innocent
                            // key/lane and skips this model's other keys.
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
                        recordSuccess(stateId, attemptStartMs, provider.keyless)
                        return RoutedResult(
                            result = result,
                            providerId = provider.id,
                            model = model,
                            keyId = key?.id,
                            attempts = attempts,
                            usedKeylessLane = provider.keyless,
                            trainsOnPrompts = provider.trainsOnPrompts,
                        )
                    } catch (e: CancellationException) {
                        // Stop pressed: no cooldown, no fallback. The daily
                        // reservation is refunded (no response was counted
                        // before); the RPM slot stays spent — a request
                        // really was sent.
                        if (key != null) refundDaily(provider, key, reservedAtMs)
                        throw e
                    } catch (e: ApiException) {
                        lastError = e
                        if (e.mentionsTools && sendTools.isNotEmpty() && !toolRetryUsed && !emitted) {
                            // The bare retry is a second real request:
                            // reserve for it too, or it bypasses the caps.
                            val retryNow = clock()
                            if (key == null || tryReserve(provider, key, retryNow)) {
                                reservedAtMs = retryNow
                                toolRetryUsed = true
                                sendTools = emptyList()
                                continue
                            }
                            // No budget for the retry: fall through and
                            // record the original failure.
                        }
                        // Transport/timeout (no HTTP response) does not
                        // consume the daily budget; refund the reservation.
                        // The synthetic empty-reply 502 keeps its count —
                        // the provider did serve a response.
                        if (key != null && e.httpStatus == null) {
                            refundDaily(provider, key, reservedAtMs)
                        }
                        recordFailure(
                            provider, candidate, model, stateId, e,
                            park = !reasoningOnly,
                        )
                        if (emitted) throw PartialStreamException(e)
                        // Non-model 400: often lane/model-shaped in
                        // practice (strict parameter validation, context
                        // caps, unsupported fields) even when the body
                        // does not name the model, so do NOT abort the
                        // whole chain — skip this candidate's other keys
                        // (same model would reject identically) and let
                        // the next candidate try.
                        if (e.httpStatus == 400 && !e.isModelFault) skipCandidate = true
                        // Reasoning-only is model-shaped: the same model
                        // on the next key would likely repeat it.
                        if (reasoningOnly) skipCandidate = true
                        break // next key (same model) or next candidate
                    }
                }
                if (skipCandidate) break
            }
        }
        throw NoProviderAvailableException(attempts, lastError)
    }

    // ------------------------------------------------------------ candidates

    private fun buildCandidates(
        task: TaskClass,
        explicit: ModelRef?,
        preferFree: Boolean,
        allowKeyless: Boolean,
    ): List<ModelRef> {
        val own = Providers.chainFor(task)
            .filter { keySource.keysFor(it.providerId).isNotEmpty() }
        val free = if (allowKeyless) Providers.freeChain(task) else emptyList()
        val ordered = when {
            preferFree -> free + own
            own.isEmpty() -> free
            else -> own + free
        }
        val withExplicit = if (explicit != null) listOf(explicit) + ordered else ordered
        return withExplicit.distinctBy { it.providerId to it.model }
    }

    /** Resolve a discovery lane's rotating model id (cached 1 h / 5 min). */
    private suspend fun resolveModel(provider: ProviderConfig, candidate: ModelRef): String? {
        if (candidate.model.isNotBlank()) return candidate.model
        val now = clock()
        discoveryCache[provider.id]?.let { (expiresAt, models) ->
            if (expiresAt > now) return models.firstOrNull()
        }
        val models = try {
            withContext(Dispatchers.IO) { clientFor(provider).listModels(null) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            discoveryCache[provider.id] = (now + DISCOVERY_FAIL_CACHE_MS) to emptyList()
            park(laneId(provider.id), now + LANE_5XX_PARK_MS)
            return null
        }
        // Prefer a free-marked id when the catalog marks them; else first.
        val picked = models.firstOrNull { it.endsWith(":free") } ?: models.firstOrNull()
        discoveryCache[provider.id] =
            (now + DISCOVERY_OK_CACHE_MS) to listOfNotNull(picked)
        return picked
    }

    /**
     * Least-used first, interleaved across account groups so one Gmail's
     * quota is not drained first: G1-K1, G2-K1, G1-K2, G2-K2, …
     */
    private fun orderedKeys(providerId: String): List<KeyEntry> {
        val keys = keySource.keysFor(providerId)
        // Snapshot counters under each entry's lock (concurrent turns
        // mutate them in tryReserve); sorting on live fields races.
        val stats = keys.associate { key ->
            val e = cooldowns.entry(key.id)
            key.id to synchronized(e) { e.usesToday to e.lastUsedMs }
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
     * Give back one daily-budget count reserved at [reservedAtMs] (no HTTP
     * response / cancelled). No-op if the Pacific day has rolled over
     * since — decrementing the new day's counter would under-count it.
     * The RPM slot is never refunded.
     */
    private fun refundDaily(provider: ProviderConfig, key: KeyEntry, reservedAtMs: Long) {
        val (budgetId, _) = budgetFor(provider, key) ?: return
        val budget = cooldowns.entry(budgetId)
        synchronized(budget) {
            if (budget.dayBucket == pacificDay(reservedAtMs) && budget.usesToday > 0) {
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

    private fun recordSuccess(stateId: String, attemptStartMs: Long, keyless: Boolean) {
        // Keyed RPM/daily counters were already spent in tryReserve;
        // keyless lanes have no reservation, so count the use here.
        val now = clock()
        val entry = cooldowns.entry(stateId)
        synchronized(entry) {
            if (keyless) {
                while (entry.recentUsesMs.isNotEmpty() &&
                    entry.recentUsesMs.first() <= now - 60_000L
                ) {
                    entry.recentUsesMs.removeFirst()
                }
                entry.recentUsesMs.addLast(now)
                rollDay(entry, now)
                entry.usesToday++
            }
            // Clear only parks that predate this attempt: a park set by a
            // concurrent turn while this request was in flight is newer
            // information and must survive. Never clears 401-disable.
            if (entry.cooldownSetMs <= attemptStartMs) {
                entry.cooldownUntilMs = 0L
                entry.cooldownSetMs = 0L
            }
            entry.lastUsedMs = now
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
        // Reasoning-only reply: no park (see chat()).
        if (!park) return

        when {
            error.httpStatus == 401 -> {
                if (provider.keyless) park(stateId, now + KEYLESS_AUTH_PARK_MS)
                else synchronized(entry) { entry.disabled = true } // permanent
            }
            error.httpStatus == 403 -> {
                if (provider.keyless) park(stateId, now + KEYLESS_AUTH_PARK_MS)
                else park(stateId, now + 60 * 60_000L)
            }
            error.isDailyQuota -> park(stateId, nextPacificMidnightMs(now))
            error.isRateLimited -> {
                // Cap BEFORE multiplying: an absurd Retry-After (years, or
                // a value that overflows Long when scaled to ms) must not
                // park a key/lane indefinitely. Daily quota is handled
                // above; a per-minute 429 never needs more than 1 h.
                val retryAfterMs = (error.retryAfterSeconds ?: 0L)
                    .coerceIn(0L, MAX_RETRY_AFTER_MS / 1000L) * 1000L
                val parkMs = if (provider.keyless) {
                    retryAfterMs.coerceIn(KEYLESS_429_MIN_MS, KEYLESS_429_MAX_MS)
                } else {
                    retryAfterMs.coerceIn(65_000L, MAX_RETRY_AFTER_MS)
                }
                park(stateId, now + parkMs)
            }
            error.httpStatus == 402 -> park(stateId, now + 60 * 60_000L)
            error.isModelFault -> {
                // Park the resolved model, not candidate.model (blank on
                // discovery lanes). Evict the discovery cache so the lane
                // re-resolves instead of serving the dead id from cache;
                // the post-resolve park check still blocks the dead id.
                park(modelParkId(provider.id, resolvedModel), nextPacificMidnightMs(now))
                if (candidate.model.isBlank()) discoveryCache.remove(provider.id)
            }
            error.httpStatus == 400 -> park(stateId, now + 60_000L) // request fault
            else -> park(stateId, now + if (provider.keyless) LANE_5XX_PARK_MS else 60_000L)
        }
    }

    private fun park(id: String, untilMs: Long) {
        val entry = cooldowns.entry(id)
        synchronized(entry) {
            if (untilMs > entry.cooldownUntilMs) {
                entry.cooldownUntilMs = untilMs
                entry.cooldownSetMs = clock()
            }
        }
    }

    private fun laneId(providerId: String) = "lane:$providerId"
    private fun modelParkId(providerId: String, model: String) =
        "model:$providerId:$model"

    companion object {
        private const val RPM_PER_KEY = 15
        private const val LANE_5XX_PARK_MS = 30_000L
        private const val KEYLESS_AUTH_PARK_MS = 15 * 60_000L
        private const val KEYLESS_429_MIN_MS = 5 * 60_000L
        private const val KEYLESS_429_MAX_MS = 60 * 60_000L
        private const val MAX_RETRY_AFTER_MS = 60 * 60_000L
        private const val DISCOVERY_OK_CACHE_MS = 60 * 60_000L
        private const val DISCOVERY_FAIL_CACHE_MS = 5 * 60_000L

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
