package com.farid.websitebuilder.net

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
 *    429 parks max(65 s, Retry-After), other failures park 60 s (key) /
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
        var usesToday: Int = 0
        var dayBucket: String = "" // Pacific yyyy-MM-dd the counter belongs to
        var lastUsedMs: Long = 0L
        val recentUsesMs: ArrayDeque<Long> = ArrayDeque() // RPM window
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    fun entry(id: String): Entry = entries.getOrPut(id) { Entry() }

    fun isParked(id: String, nowMs: Long): Boolean {
        val e = entries[id] ?: return false
        return e.disabled || e.cooldownUntilMs > nowMs
    }

    /** User re-enabled a 401-disabled key (or a key test succeeded). */
    fun reEnable(id: String) {
        entries[id]?.let {
            it.disabled = false
            it.cooldownUntilMs = 0L
        }
    }

    /** Plain-data snapshot for DataStore/Room persistence by the caller. */
    fun snapshot(): Map<String, Map<String, Any>> = entries.mapValues { (_, e) ->
        mapOf(
            "disabled" to e.disabled,
            "cooldownUntilMs" to e.cooldownUntilMs,
            "usesToday" to e.usesToday,
            "dayBucket" to e.dayBucket,
            "lastUsedMs" to e.lastUsedMs,
        )
    }

    fun restore(snapshot: Map<String, Map<String, Any>>) {
        snapshot.forEach { (id, fields) ->
            val e = entry(id)
            e.disabled = fields["disabled"] as? Boolean ?: false
            e.cooldownUntilMs = (fields["cooldownUntilMs"] as? Number)?.toLong() ?: 0L
            e.usesToday = (fields["usesToday"] as? Number)?.toInt() ?: 0
            e.dayBucket = fields["dayBucket"] as? String ?: ""
            e.lastUsedMs = (fields["lastUsedMs"] as? Number)?.toLong() ?: 0L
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
            if (cooldowns.isParked(modelParkId(candidate), clock())) continue

            val model = resolveModel(provider, candidate) ?: continue
            val keys: List<KeyEntry?> = if (provider.keyless) {
                listOf(null)
            } else {
                orderedKeys(provider.id)
            }
            if (keys.isEmpty()) continue

            for (key in keys) {
                if (attempts >= maxAttempts || clock() >= deadline) break
                val now = clock()
                val stateId = key?.id ?: laneId(provider.id)
                if (cooldowns.isParked(stateId, now)) continue
                if (key != null && !withinBudgets(provider, key, now)) continue

                attempts++
                onAttempt(provider.id, model)
                var emitted = false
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
                            throw ApiException(
                                provider.id, model, 502,
                                "empty reply (finish=${result.finishReason})",
                            )
                        }
                        recordSuccess(provider, key, stateId)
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
                        throw e // Stop pressed: no cooldown, no fallback
                    } catch (e: ApiException) {
                        lastError = e
                        if (e.mentionsTools && sendTools.isNotEmpty() && !toolRetryUsed && !emitted) {
                            toolRetryUsed = true
                            sendTools = emptyList()
                            continue
                        }
                        recordFailure(provider, candidate, key, stateId, e)
                        if (emitted) throw PartialStreamException(e)
                        // Request-fault 400: every model would reject it.
                        if (e.httpStatus == 400 && !e.isModelFault) throw e
                        break // next key (same model) or next candidate
                    }
                }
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
        val byGroup = keys.groupBy { it.group ?: it.id }
            .values
            .map { group ->
                group.sortedWith(
                    compareBy(
                        { cooldowns.entry(it.id).usesToday },
                        { cooldowns.entry(it.id).lastUsedMs },
                    ),
                )
            }
            .sortedBy { group -> group.minOf { cooldowns.entry(it.id).usesToday } }
        val out = mutableListOf<KeyEntry>()
        var round = 0
        while (out.size < keys.size) {
            for (group in byGroup) group.getOrNull(round)?.let(out::add)
            round++
        }
        return out
    }

    // --------------------------------------------------------------- budgets

    /**
     * Pre-send pacing: per-key RPM (default 15) + daily budgets
     * (Gemini 500/project, Groq 1000 shared, OpenRouter 50 shared).
     * Counters roll over on the Pacific day.
     */
    private fun withinBudgets(provider: ProviderConfig, key: KeyEntry, nowMs: Long): Boolean {
        val entry = cooldowns.entry(key.id)
        synchronized(entry) {
            while (entry.recentUsesMs.isNotEmpty() &&
                entry.recentUsesMs.first() <= nowMs - 60_000L
            ) {
                entry.recentUsesMs.removeFirst()
            }
            if (entry.recentUsesMs.size >= RPM_PER_KEY) return false
        }
        val budgetId = when (provider.id) {
            Providers.GEMINI.id -> "budget:gemini:${key.projectId ?: key.id}"
            Providers.GROQ.id -> "budget:groq"
            Providers.OPENROUTER.id -> "budget:openrouter"
            else -> return true
        }
        val cap = when (provider.id) {
            Providers.GEMINI.id -> 500
            Providers.GROQ.id -> 1000
            else -> 50
        }
        val budget = cooldowns.entry(budgetId)
        synchronized(budget) {
            rollDay(budget, nowMs)
            return budget.usesToday < cap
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

    private fun recordSuccess(provider: ProviderConfig, key: KeyEntry?, stateId: String) {
        val now = clock()
        val entry = cooldowns.entry(stateId)
        synchronized(entry) {
            entry.cooldownUntilMs = 0L // clears parks; never clears 401-disable
            entry.lastUsedMs = now
            entry.recentUsesMs.addLast(now)
            rollDay(entry, now)
            entry.usesToday++
        }
        if (key != null) countServed(provider, key, now)
    }

    private fun recordFailure(
        provider: ProviderConfig,
        candidate: ModelRef,
        key: KeyEntry?,
        stateId: String,
        error: ApiException,
    ) {
        val now = clock()
        // Only real provider HTTP responses count against daily budgets;
        // timeouts/transport failures do not (R3 §4.4).
        if (key != null && error.httpStatus != null) countServed(provider, key, now)
        val entry = cooldowns.entry(stateId)
        synchronized(entry) { entry.lastUsedMs = now }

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
                val retryAfterMs = (error.retryAfterSeconds ?: 0L) * 1000L
                val parkMs = if (provider.keyless) {
                    retryAfterMs.coerceIn(KEYLESS_429_MIN_MS, KEYLESS_429_MAX_MS)
                } else {
                    maxOf(65_000L, retryAfterMs)
                }
                park(stateId, now + parkMs)
            }
            error.httpStatus == 402 -> park(stateId, now + 60 * 60_000L)
            error.isModelFault -> park(modelParkId(candidate), nextPacificMidnightMs(now))
            error.httpStatus == 400 -> park(stateId, now + 60_000L) // request fault
            else -> park(stateId, now + if (provider.keyless) LANE_5XX_PARK_MS else 60_000L)
        }
    }

    private fun countServed(provider: ProviderConfig, key: KeyEntry, nowMs: Long) {
        val budgetId = when (provider.id) {
            Providers.GEMINI.id -> "budget:gemini:${key.projectId ?: key.id}"
            Providers.GROQ.id -> "budget:groq"
            Providers.OPENROUTER.id -> "budget:openrouter"
            else -> return
        }
        val budget = cooldowns.entry(budgetId)
        synchronized(budget) {
            rollDay(budget, nowMs)
            budget.usesToday++
        }
    }

    private fun park(id: String, untilMs: Long) {
        val entry = cooldowns.entry(id)
        synchronized(entry) {
            if (untilMs > entry.cooldownUntilMs) entry.cooldownUntilMs = untilMs
        }
    }

    private fun laneId(providerId: String) = "lane:$providerId"
    private fun modelParkId(candidate: ModelRef) =
        "model:${candidate.providerId}:${candidate.model}"

    companion object {
        private const val RPM_PER_KEY = 15
        private const val LANE_5XX_PARK_MS = 30_000L
        private const val KEYLESS_AUTH_PARK_MS = 15 * 60_000L
        private const val KEYLESS_429_MIN_MS = 5 * 60_000L
        private const val KEYLESS_429_MAX_MS = 60 * 60_000L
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
