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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
 *    30 s and skips the candidate's other keys (pass-3 H1: a
 *    model/provider-shaped failure must not walk every key);
 *    transport skips the provider for this turn, and transport
 *    failures across 3 distinct providers abort the chain (pass-3 M4);
 *  - keyless lanes are paced before sending (M12: min-interval +
 *    concurrency + hourly caps per lane);
 *  - idle and total deadlines are separate (pass-3 M2/M3): a
 *    caller-supplied total is never floored upward, and tool-call /
 *    keepalive activity counts as stream activity. A local deadline
 *    never parks anything;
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
        val recentUsesMs: ArrayDeque<Long> = ArrayDeque() // RPM/hourly window
        // Set by prune() under this entry's lock (pass-3 L4): a
        // concurrent reserver that grabbed the entry just before
        // eviction sees this and retries on the fresh entry instead
        // of recording parks/budgets on an orphan.
        var pruned: Boolean = false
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
     * Pass-4 H1: re-enabling a key must also clear its per-model
     * quota parks (`quota:<keyId>:<provider>:<model>`), or the key
     * stays unusable for every model it was quota-parked on.
     */
    fun reEnableKey(keyId: String) {
        reEnable(keyId)
        val prefix = "quota:$keyId:"
        for ((id, e) in entries) {
            if (!id.startsWith(prefix)) continue
            synchronized(e) {
                e.disabled = false
                e.cooldownUntilMs = 0L
                e.cooldownSetMs = 0L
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
                // lastUsedMs == 0 with a preset budget (restored
                // usesToday) is live state: keep. A bare entry
                // created by orderedKeys for a never-used key carries
                // nothing and is evicted (pass-3 L4).
                val idle = if (e.lastUsedMs > 0) {
                    nowMs - e.lastUsedMs > PRUNE_IDLE_MS
                } else {
                    e.usesToday == 0 && e.recentUsesMs.isEmpty()
                }
                val evict = !e.disabled && e.cooldownUntilMs <= nowMs && idle
                if (evict) e.pruned = true
                evict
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
                "cooldownSetMs" to e.cooldownSetMs,
                "recentUsesMs" to e.recentUsesMs.toList(),
            )
        }
    }

    fun restore(snapshot: Map<String, Map<String, Any>>) {
        // Clamp restored values (L7): a corrupt/hostile snapshot must
        // not park a key for years or poison the counters.
        val nowMs = System.currentTimeMillis()
        // Pass-4 L7: cap entry count / id length so a corrupt or
        // hostile snapshot cannot allocate unbounded state.
        snapshot.entries.take(MAX_RESTORED_ENTRIES).forEach { (id, fields) ->
            if (id.isBlank() || id.length > MAX_RESTORED_ID_CHARS) {
                return@forEach
            }
            val e = entry(id)
            synchronized(e) {
                e.disabled = fields["disabled"] as? Boolean ?: false
                e.cooldownUntilMs = ((fields["cooldownUntilMs"] as? Number)
                    ?.toLong() ?: 0L)
                    .coerceIn(0L, nowMs + MAX_RESTORED_PARK_MS)
                e.cooldownSetMs = ((fields["cooldownSetMs"] as? Number)
                    ?.toLong() ?: 0L).coerceIn(0L, nowMs)
                e.usesToday = ((fields["usesToday"] as? Number)?.toInt() ?: 0)
                    .coerceIn(0, MAX_RESTORED_USES)
                e.dayBucket = (fields["dayBucket"] as? String ?: "").take(32)
                e.lastUsedMs = ((fields["lastUsedMs"] as? Number)?.toLong() ?: 0L)
                    .coerceIn(0L, nowMs)
                e.recentUsesMs.clear()
                // Sorted (pass-4 L7): window pruning in
                // tryReserve/reserveLanePacing assumes head = oldest.
                (fields["recentUsesMs"] as? List<*>)?.asSequence()
                    ?.mapNotNull { (it as? Number)?.toLong() }
                    ?.filter { it in (nowMs - 60 * 60_000L)..nowMs }
                    ?.sorted()
                    ?.take(MAX_RESTORED_RECENT_USES)
                    ?.forEach { e.recentUsesMs.addLast(it) }
                e.pruned = false
            }
        }
    }

    private companion object {
        const val PRUNE_IDLE_MS = 24 * 60 * 60_000L
        const val MAX_RESTORED_PARK_MS = 7 * 24 * 60 * 60_000L
        const val MAX_RESTORED_USES = 1_000_000
        const val MAX_RESTORED_RECENT_USES = 1_000
        const val MAX_RESTORED_ENTRIES = 10_000
        const val MAX_RESTORED_ID_CHARS = 512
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
    /** A trains-on-prompts lane was actually sent the prompt. */
    val trainsOnPrompts: Boolean = false,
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
class PartialStreamException(
    val causeError: ApiException,
    /** A trains-on-prompts lane was actually sent the prompt. */
    val trainsOnPrompts: Boolean = false,
) : Exception("Stream failed mid-reply: ${causeError.message}", causeError)

// ----------------------------------------------------------------- router

class Router(
    private val keySource: KeySource,
    private val cooldowns: CooldownStore = CooldownStore(),
    private val clientFor: (ProviderConfig) -> OpenAiCompatClient = { OpenAiCompatClient(it) },
    private val clock: () -> Long = { System.currentTimeMillis() },
    /**
     * Pass-4 M4 persistence hook: invoked (with a fresh
     * [snapshotCooldowns]) after parks/budgets-visible state
     * changes — recordFailure/recordSuccess, discovery parks and
     * [reEnableKey]. The caller persists it (debounced/async on
     * its side); a throwing hook never breaks a turn. Reserve-time
     * counter bumps are visible in the next hook call / snapshot.
     */
    private val onCooldownsChanged:
        ((Map<String, Map<String, Any>>) -> Unit)? = null,
) {
    /**
     * Pass-4 H1: the user re-enabled a key in Keys UI (or a health
     * check / key test succeeded). Clears the key's disabled flag
     * and cooldown AND every `quota:<keyId>:*` per-model park, so
     * the pool offering the key again actually reaches a send.
     * Integration must call this from KeysUi re-enable and the
     * health auto re-enable path (App owns the Router singleton).
     */
    fun reEnableKey(keyId: String) {
        cooldowns.reEnableKey(keyId)
        notifyCooldownsChanged()
    }

    /**
     * Pass-4 M4: plain-data snapshot for caller persistence.
     * `disabled` is deliberately NOT persisted: KeyPool owns key
     * disable state, and restoring Router's copy without
     * reconciliation would resurrect re-enabled keys as dead
     * (H1 made permanent across restarts).
     */
    fun snapshotCooldowns(): Map<String, Map<String, Any>> {
        cooldowns.prune(clock())
        return cooldowns.snapshot().mapValues { (_, fields) ->
            fields - "disabled"
        }
    }

    /** Restore a [snapshotCooldowns] map (values are clamped). */
    fun restoreCooldowns(snapshot: Map<String, Map<String, Any>>) {
        cooldowns.restore(snapshot)
    }

    /** JSON form of [snapshotCooldowns] for DataStore/file storage. */
    fun snapshotCooldownsJson(): String =
        MiniJson.stringify(snapshotCooldowns())

    /**
     * Restore from [snapshotCooldownsJson]. A corrupt payload is
     * ignored (returns false) rather than crashing app start.
     */
    fun restoreCooldownsJson(json: String): Boolean {
        val root = try {
            MiniJson.parse(json) as? Map<*, *> ?: return false
        } catch (e: IllegalArgumentException) {
            return false
        }
        val snapshot = mutableMapOf<String, Map<String, Any>>()
        for ((id, fields) in root) {
            val fieldMap = fields as? Map<*, *> ?: continue
            val converted = mutableMapOf<String, Any>()
            for ((name, value) in fieldMap) {
                if (name is String && value != null) {
                    converted[name] = value
                }
            }
            if (id is String) snapshot[id] = converted
        }
        restoreCooldowns(snapshot)
        return true
    }

    private fun notifyCooldownsChanged() {
        val hook = onCooldownsChanged ?: return
        try {
            hook(snapshotCooldowns())
        } catch (e: Exception) {
            // Persistence must never break a chat turn.
        }
    }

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
     * Deadlines (pass-3 M2): [totalDeadlineMs] (or its legacy alias
     * [deadlineMs]) is the caller's TOTAL budget for the whole turn
     * and is never floored upward; [idleDeadlineMs] is the no-activity
     * budget for one stream. Only when the caller supplies neither
     * total does the task-scaled default apply (coding/planning
     * [CODING_TOTAL_DEADLINE_MS], else [DEFAULT_TOTAL_DEADLINE_MS]),
     * and only then may a queued lane's first-byte allowance extend
     * an attempt past that default (pass-3 M3, AI Horde).
     *
     * [onReasoningDelta] is nullable (pass-3 H2): pass null (the
     * default) when reasoning is not shown to the user, so a
     * reasoning-only reply falls back instead of being treated as
     * visible partial output. Pass a callback only when it renders.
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
        deadlineMs: Long? = null,
        idleDeadlineMs: Long = DEFAULT_IDLE_DEADLINE_MS,
        totalDeadlineMs: Long? = null,
        // Pass-4 M2: explicit opt-in to a queued lane's first-byte
        // allowance past [totalDeadlineMs] for ONE attempt (the
        // extension latches once activity arrives; see
        // streamWithDeadline). Default false preserves the caller
        // total as a hard cap; no-total callers keep the legacy
        // extension against the task default.
        allowFirstByteExtension: Boolean = false,
        onDelta: (String) -> Unit = {},
        onReasoningDelta: ((String) -> Unit)? = null,
        onAttempt: (providerId: String, model: String) -> Unit = { _, _ -> },
    ): RoutedResult {
        val callerTotalMs = totalDeadlineMs ?: deadlineMs
        val totalCapMs = callerTotalMs ?: when (task) {
            TaskClass.CODING, TaskClass.PLANNING -> CODING_TOTAL_DEADLINE_MS
            else -> DEFAULT_TOTAL_DEADLINE_MS
        }
        // Legacy single-budget callers get idle == min(default, total)
        // so their one number bounds both, as it did pre-M3.
        val idleMs = if (totalDeadlineMs == null && deadlineMs != null) {
            minOf(idleDeadlineMs, deadlineMs)
        } else {
            idleDeadlineMs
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
        // OR-accumulate across attempts: a trains lane that was sent
        // the prompt and failed still trained on it, even when a
        // non-trains fallback serves the turn. Set only at actual
        // send time — discovery/models-list sends no prompt.
        var trainsAttempted = false
        // Pass-3 M4: abort only when transport fails across several
        // DISTINCT providers (network down), never because one
        // provider's keys each hit its own DNS/TLS/edge fault.
        val transportFailedProviders = mutableSetOf<String>()
        fun transportAborted(): Boolean =
            transportFailedProviders.size >= MAX_TRANSPORT_PROVIDERS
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
                if (transportAborted()) break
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

                // Keys first (pass-3 L7): an explicit blank model on
                // an own-key provider discovers WITH a key and parks
                // that key on failure, instead of an unauthenticated
                // fetch parking a lane entry nobody checks. No keys =
                // no discovery call at all.
                val keys: List<KeyEntry?> = if (provider.keyless) {
                    listOf(null)
                } else {
                    orderedKeys(keysSnapshot(provider.id), clock())
                }
                if (keys.isEmpty()) continue
                // Pass-4 M6: do not discover for a lane/key set that
                // cannot send anyway, and never discover with a
                // parked/disabled key (its 401 would fail-cache the
                // lane for healthy keys too).
                val discoveryNow = clock()
                val usableKeys = keys.filter { key ->
                    key == null ||
                        !cooldowns.isParked(key.id, discoveryNow)
                }
                if (candidate.model.isBlank()) {
                    if (provider.keyless &&
                        cooldowns.isParked(laneId(provider.id), discoveryNow)
                    ) {
                        continue
                    }
                    if (!provider.keyless && usableKeys.isEmpty()) continue
                    // Pass-4 L8: a discovery fetch that would consume
                    // the last attempt leaves nothing to send with.
                    val cached = discoveryCache[provider.id]
                    val cacheLive = cached != null &&
                        cached.first > discoveryNow
                    if (!cacheLive && attempts + 2 > maxAttempts) continue
                }
                val discoveryKey = usableKeys.firstOrNull()
                    ?: keys.firstOrNull()
                val model = resolveModel(
                    provider = provider,
                    candidate = candidate,
                    deadlineMs = deadline,
                    apiKey = discoveryKey?.secret,
                    stateId = discoveryKey?.id ?: laneId(provider.id),
                    onTransportFailure = {
                        transportFailedProviders.add(provider.id)
                    },
                ) {
                    attempts++ // discovery is a real provider call (L12)
                } ?: continue
                if (cooldowns.isParked(modelParkId(provider.id, model), clock())) continue
                // Free-only re-check on the resolved id (M8): a
                // discovery catalog must not rotate in a paid model.
                if (!Providers.isFreeModel(provider.id, model)) continue

                for (key in keys) {
                    if (attempts >= maxAttempts || clock() >= deadline) break
                    if (transportAborted()) break
                    val attemptStartMs = clock()
                    val stateId = key?.id ?: laneId(provider.id)
                    if (cooldowns.isParked(
                            modelParkId(provider.id, model),
                            attemptStartMs,
                        )
                    ) {
                        break // model parked (H1): do not walk keys
                    }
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
                        var syntheticEmptyReply = false
                        var skipCandidate = false
                        var sendTools = tools
                        var toolsDropped = false
                        // At most two sends per key: the second only if
                        // the first 400s specifically about tool support
                        // (retry bare, same key).
                        var toolRetryUsed = false
                        while (true) {
                            attempts++
                            try {
                                onAttempt(provider.id, model)
                            } catch (e: Exception) {
                                // Pass-4 L8: a throwing caller
                                // callback must not leak the
                                // reservation it never used.
                                if (key != null) {
                                    refundDaily(provider, key, reservedAtMs)
                                    refundRpm(key, reservedAtMs)
                                }
                                throw e
                            }
                            trainsAttempted = trainsAttempted ||
                                provider.trainsOnPrompts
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
                                    idleMs = idleMs,
                                    totalDeadlineMs = deadline,
                                    allowFirstByteExtension =
                                        callerTotalMs == null ||
                                            allowFirstByteExtension,
                                    lastActivityMs = lastActivityMs,
                                    sawDelta = sawDelta,
                                    onDelta = {
                                        emitted = true
                                        lastActivityMs.set(clock())
                                        sawDelta.set(true)
                                        onDelta(it)
                                    },
                                    onReasoningDelta = {
                                        // Only reasoning the caller
                                        // actually renders counts as
                                        // emitted (pass-3 H2). With no
                                        // callback it is invisible, so
                                        // a reasoning-only reply must
                                        // still fall back.
                                        if (onReasoningDelta != null) {
                                            emitted = true
                                        }
                                        lastActivityMs.set(clock())
                                        sawDelta.set(true)
                                        onReasoningDelta?.invoke(it)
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
                                    syntheticEmptyReply = true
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
                                    trainsOnPrompts = trainsAttempted ||
                                        provider.trainsOnPrompts,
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
                                    // Pass-3 M10: the bare retry is a
                                    // second real send on keyless
                                    // lanes too — re-reserve pacing
                                    // (min-interval/hourly, counted in
                                    // lastUsedMs) without taking a
                                    // second concurrency slot.
                                    val retryReserved = if (key != null) {
                                        tryReserve(provider, key, retryNow)
                                    } else {
                                        tryReserveLaneRetry(provider, retryNow)
                                    }
                                    if (retryReserved) {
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
                                if (e.isLocalRequest) {
                                    // Pass-3 M11: a local build bug
                                    // fails identically on every
                                    // candidate. Abort now, park
                                    // nothing, refund the reservation
                                    // (pass-4 L8: RPM slot too, or 15
                                    // local failures RPM-block the key).
                                    if (key != null) {
                                        refundDaily(provider, key, reservedAtMs)
                                        refundRpm(key, reservedAtMs)
                                    }
                                    throw e
                                }
                                recordFailure(
                                    provider, candidate, model, stateId, e,
                                    park = !reasoningOnly,
                                )
                                val isTransport = e.httpStatus == null &&
                                    !e.isLocalDeadline
                                if (isTransport) {
                                    transportFailedProviders.add(provider.id)
                                }
                                // A reasoning-only/empty reply falls
                                // back even if reasoning was shown
                                // (pass-3 H2): no content was emitted,
                                // so the next candidate cannot
                                // duplicate visible text.
                                val emptyReply = syntheticEmptyReply
                                if (emitted && !emptyReply) {
                                    throw PartialStreamException(e, trainsAttempted)
                                }
                                // Pass-3 H1/M4/M9: model/provider/
                                // account-shaped failures skip this
                                // candidate's other keys — walking
                                // 20-30 keys on a doomed model burns
                                // attempts, latency and quota before
                                // fallback ever runs. Only key-shaped
                                // failures (401/invalid-key, Gemini
                                // per-key 403/429, keyless 429) try
                                // the next key/lane model.
                                skipCandidate = emptyReply ||
                                    isTransport ||
                                    // Pass-4 M1: an idle-deadline kill
                                    // is model/provider-shaped (the
                                    // stream stalled), not key-shaped:
                                    // do not walk this model's other
                                    // keys burning the remaining total.
                                    // No park (recordFailure already
                                    // skipped local deadlines).
                                    (e.isLocalDeadline &&
                                        clock() < deadline) ||
                                    e.isModelFault ||
                                    e.httpStatus == 402 ||
                                    e.httpStatus == 408 ||
                                    ((e.httpStatus ?: 0) >= 500) ||
                                    (e.httpStatus == 400 && !e.isInvalidKey) ||
                                    (e.httpStatus == 403 &&
                                        provider.id != Providers.GEMINI.id &&
                                        !provider.keyless) ||
                                    (e.isRateLimited &&
                                        provider.id != Providers.GEMINI.id &&
                                        !provider.keyless) ||
                                    // Other statuses (3xx/409/413...)
                                    // park the model in recordFailure;
                                    // do not walk keys on it either.
                                    (e.httpStatus != null &&
                                        e.httpStatus !in KEY_SHAPED_STATUSES &&
                                        !e.isRateLimited && !e.isInvalidKey)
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
        throw NoProviderAvailableException(attempts, lastError, trainsAttempted)
    }

    /**
     * Stream with an idle deadline: the attempt dies only when no
     * activity (content/reasoning/tool-call delta or SSE keepalive,
     * pass-3 M3) arrives for [idleMs] — first byte gets the
     * provider's read-timeout allowance — or the total cap passes.
     * [allowFirstByteExtension] lets a queued lane's first-byte
     * wait run past the total; if first activity lands inside that
     * extension the total latches to firstActivity + idle (pass-4
     * M2) instead of snapping back. A local deadline throws a
     * marked [ApiException] never parked for.
     */
    private suspend fun streamWithDeadline(
        provider: ProviderConfig,
        model: String,
        request: ChatRequest,
        apiKey: String?,
        idleMs: Long,
        totalDeadlineMs: Long,
        allowFirstByteExtension: Boolean,
        lastActivityMs: AtomicLong,
        sawDelta: AtomicBoolean,
        onDelta: (String) -> Unit,
        onReasoningDelta: (String) -> Unit,
    ): ChatResult = coroutineScope {
        val firstByteIdleMs = maxOf(
            idleMs,
            (provider.readTimeoutSec ?: 0) * 1000L,
        )
        val attemptStartMs = clock()
        fun markActivity() {
            lastActivityMs.set(clock())
            sawDelta.set(true)
        }
        val deferred = async {
            clientFor(provider).streamSuspend(
                request,
                apiKey = apiKey,
                onDelta = onDelta,
                onReasoningDelta = onReasoningDelta,
                onToolCallDelta = { _, _, _, _ -> markActivity() },
                onActivity = { markActivity() },
            )
        }
        // Pass-4 M2: once first activity arrives inside the
        // first-byte extension (past the total), latch an extended
        // total of firstActivity + idle instead of snapping back
        // to the already-passed total and killing the stream at
        // the next poll slice.
        var latchedTotalMs: Long? = null
        try {
            while (true) {
                val nowMs = clock()
                val idleLimit = if (sawDelta.get()) idleMs else firstByteIdleMs
                val effectiveTotalMs = when {
                    !allowFirstByteExtension -> totalDeadlineMs
                    !sawDelta.get() -> maxOf(
                        totalDeadlineMs,
                        attemptStartMs + firstByteIdleMs,
                    )
                    else -> latchedTotalMs ?: run {
                        val firstActivityMs = lastActivityMs.get()
                        val latched = if (firstActivityMs > totalDeadlineMs) {
                            firstActivityMs + idleMs
                        } else {
                            totalDeadlineMs
                        }
                        latchedTotalMs = latched
                        latched
                    }
                }
                val remaining = minOf(
                    effectiveTotalMs - nowMs,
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
        // Pass-4 L4: normalize Gemini ids so google/gemini-x and
        // gemini-x are ONE candidate with one park identity.
        return withExplicit
            .map { ref ->
                ref.copy(
                    model = Providers.bareModelId(ref.providerId, ref.model),
                )
            }
            .distinctBy { it.providerId to it.model }
    }

    /**
     * Resolve a discovery lane's rotating model id (cached 1 h).
     * The full ordered catalog is cached and the first non-parked,
     * non-embedding id wins (M6, pass-3 L7). Failures are cached
     * only as long as their park (pass-3 M8): auth/rate-limit 5 min,
     * transport/5xx 30 s, so a network blip does not pin the lane.
     * The fetch is cancellable ([OpenAiCompatClient.listModelsSuspend])
     * and bounded by min(remaining, discovery timeout) up front.
     * [stateId] is the lane (keyless) or the key used (own-key blank
     * model, pass-3 L7); [onFetch] counts the real request.
     */
    private suspend fun resolveModel(
        provider: ProviderConfig,
        candidate: ModelRef,
        deadlineMs: Long,
        apiKey: String?,
        stateId: String,
        onTransportFailure: () -> Unit = {},
        onFetch: () -> Unit,
    ): String? {
        if (candidate.model.isNotBlank()) return candidate.model
        val now = clock()
        discoveryCache[provider.id]?.let { (expiresAt, models) ->
            if (expiresAt > now) return pickDiscovered(provider, models)
        }
        val remainingMs = deadlineMs - clock()
        // Too little budget left to discover AND send: skip without
        // counting or caching anything (pass-3 M8).
        if (remainingMs < MIN_DISCOVERY_REMAINING_MS) return null
        // Pass-4 M6: keyless discovery takes a concurrency slot
        // (not pacing: min-interval would then block the send it
        // just resolved for) so parallel turns cannot stampede
        // GET /models on a 1-concurrent lane.
        val slotTaken = provider.keyless && tryAcquireLaneSlot(provider)
        if (provider.keyless && !slotTaken) return null
        onFetch()
        val models = try {
            withTimeoutOrNull(
                minOf(remainingMs, DISCOVERY_TIMEOUT_MS),
            ) {
                clientFor(provider).listModelsSuspend(apiKey)
            } ?: run {
                if (slotTaken) releaseLane(provider.id)
                return null // deadline: no park, no cache poisoning
            }
        } catch (e: CancellationException) {
            if (slotTaken) releaseLane(provider.id)
            throw e
        } catch (e: ApiException) {
            if (slotTaken) releaseLane(provider.id)
            if (e.httpStatus == null && !e.isLocalDeadline) {
                // Pass-4 M6: discovery transport failure counts
                // toward the distinct-provider abort, like a send.
                onTransportFailure()
            }
            if (e.isLocalRequest) return null // local config bug: no park
            val failNow = clock()
            val failCacheMs = when {
                e.httpStatus == 401 || e.httpStatus == 403 ||
                    e.httpStatus == 402 || e.isRateLimited ->
                    DISCOVERY_FAIL_CACHE_MS
                else -> LANE_5XX_PARK_MS
            }
            discoveryCache[provider.id] =
                (failNow + failCacheMs) to emptyList()
            when {
                e.httpStatus == 401 || e.httpStatus == 403 ->
                    park(stateId, failNow + KEYLESS_AUTH_PARK_MS)
                e.httpStatus == 402 ->
                    park(providerParkId(provider.id), failNow + 60 * 60_000L)
                e.isRateLimited -> {
                    val retryAfterMs = (e.retryAfterSeconds ?: 0L)
                        .coerceIn(0L, MAX_RETRY_AFTER_MS / 1000L) * 1000L
                    park(
                        stateId,
                        failNow + retryAfterMs.coerceIn(
                            KEYLESS_429_MIN_MS,
                            KEYLESS_429_MAX_MS,
                        ),
                    )
                }
                else -> park(stateId, failNow + LANE_5XX_PARK_MS)
            }
            notifyCooldownsChanged()
            return null
        } catch (e: Exception) {
            if (slotTaken) releaseLane(provider.id)
            onTransportFailure()
            discoveryCache[provider.id] =
                (clock() + LANE_5XX_PARK_MS) to emptyList()
            park(stateId, clock() + LANE_5XX_PARK_MS)
            notifyCooldownsChanged()
            return null
        }
        if (slotTaken) releaseLane(provider.id)
        // Prefer free-marked ids when the catalog marks them.
        // Embedding models are excluded in pickDiscovered (L7).
        val ordered = models.sortedBy { if (it.endsWith(":free")) 0 else 1 }
        // Pass-4 M5: an empty/unusable catalog is a short fail,
        // not a 1 h success — the lane may recover in seconds.
        val hasUsable = ordered.any { model ->
            !model.contains("embed", ignoreCase = true) &&
                Providers.isFreeModel(provider.id, model)
        }
        discoveryCache[provider.id] = if (hasUsable) {
            (clock() + DISCOVERY_OK_CACHE_MS) to ordered
        } else {
            (clock() + LANE_5XX_PARK_MS) to ordered
        }
        return pickDiscovered(provider, ordered)
    }

    /** First catalog id that is free and not model/quota parked (M6). */
    private fun pickDiscovered(
        provider: ProviderConfig,
        models: List<String>,
    ): String? {
        val now = clock()
        return models.firstOrNull { model ->
            // Embedding-only catalogs must not yield a chat model (L7).
            !model.contains("embed", ignoreCase = true) &&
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
            val e = freshEntry(key.id)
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
            if (entry.pruned) return tryReserve(provider, key, nowMs)
            while (entry.recentUsesMs.isNotEmpty() &&
                entry.recentUsesMs.first() <= nowMs - 60_000L
            ) {
                entry.recentUsesMs.removeFirst()
            }
            if (entry.recentUsesMs.size >= RPM_PER_KEY) return false
            if (budgetSpec != null) {
                val (budgetId, cap) = budgetSpec
                // Fresh-entry loop for the prune race (pass-3 L4).
                while (true) {
                    val budget = freshEntry(budgetId)
                    val reserved = synchronized(budget) {
                        if (budget.pruned) {
                            null
                        } else {
                            rollDay(budget, nowMs)
                            if (budget.usesToday >= cap) {
                                false
                            } else {
                                budget.usesToday++
                                budget.lastUsedMs = nowMs
                                true
                            }
                        }
                    }
                    if (reserved == null) continue
                    if (!reserved) return false
                    break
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
     * Keyless pacing reservation (M12, pass-3 M10): per-lane
     * min-interval, concurrency and hourly caps, checked and
     * recorded atomically before sending so parallel coders cannot
     * stampede a 1-req/45 s lane into a 429 park for everyone.
     * The use is counted here, success or failure.
     */
    private fun tryReserveLane(provider: ProviderConfig, nowMs: Long): Boolean =
        reserveLanePacing(provider, nowMs, takeSlot = true)

    /**
     * Bare-retry pacing (pass-3 M10): same min-interval/hourly
     * accounting as [tryReserveLane] but the concurrency slot from
     * the first send is still held, so no second slot is taken.
     */
    private fun tryReserveLaneRetry(
        provider: ProviderConfig,
        nowMs: Long,
    ): Boolean = reserveLanePacing(provider, nowMs, takeSlot = false)

    private fun reserveLanePacing(
        provider: ProviderConfig,
        nowMs: Long,
        takeSlot: Boolean,
    ): Boolean {
        val counter = laneInFlight.getOrPut(provider.id) { AtomicInteger(0) }
        synchronized(counter) {
            if (takeSlot && counter.get() >= provider.maxConcurrent) {
                return false
            }
            val entry = cooldowns.entry(laneId(provider.id))
            synchronized(entry) {
                if (entry.pruned) {
                    return reserveLanePacing(provider, nowMs, takeSlot)
                }
                if (provider.minIntervalMs > 0 && entry.lastUsedMs > 0 &&
                    nowMs - entry.lastUsedMs < provider.minIntervalMs
                ) {
                    return false
                }
                // Hourly-capped lanes (Kilo 200/h) keep an hour of
                // history; others only need the RPM minute.
                val windowMs = if (provider.maxPerHour != null) {
                    60 * 60_000L
                } else {
                    60_000L
                }
                while (entry.recentUsesMs.isNotEmpty() &&
                    entry.recentUsesMs.first() <= nowMs - windowMs
                ) {
                    entry.recentUsesMs.removeFirst()
                }
                val maxPerHour = provider.maxPerHour
                if (maxPerHour != null &&
                    entry.recentUsesMs.size >= maxPerHour
                ) {
                    return false
                }
                entry.recentUsesMs.addLast(nowMs)
                rollDay(entry, nowMs)
                entry.usesToday++
                entry.lastUsedMs = nowMs
            }
            if (takeSlot) counter.incrementAndGet()
            return true
        }
    }

    /** Concurrency slot only, no pacing accounting (pass-4 M6). */
    private fun tryAcquireLaneSlot(provider: ProviderConfig): Boolean {
        val counter = laneInFlight.getOrPut(provider.id) { AtomicInteger(0) }
        synchronized(counter) {
            if (counter.get() >= provider.maxConcurrent) return false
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
        val keyEntry = freshEntry(key.id)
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

    /** Give back one RPM slot reserved at [reservedAtMs] (pass-4 L8). */
    private fun refundRpm(key: KeyEntry, reservedAtMs: Long) {
        val entry = freshEntry(key.id)
        synchronized(entry) {
            entry.recentUsesMs.remove(reservedAtMs)
        }
    }

    /**
     * Entry that is not a prune orphan (pass-4 L7): if prune()
     * evicted the instance we grabbed, fetch the live replacement
     * instead of writing the update into the void.
     */
    private fun freshEntry(id: String): CooldownStore.Entry {
        var entry = cooldowns.entry(id)
        while (synchronized(entry) { entry.pruned }) {
            entry = cooldowns.entry(id)
        }
        return entry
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
            val entry = freshEntry(id)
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
        notifyCooldownsChanged()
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
        val entry = freshEntry(stateId)
        synchronized(entry) { entry.lastUsedMs = now }
        // Reasoning-only reply: no park (see chat()). A local
        // deadline/request is our own fault, not the provider's.
        if (!park || error.isLocalDeadline || error.isLocalRequest) return
        try {
            recordFailurePark(provider, candidate, resolvedModel, stateId, error, entry, now)
        } finally {
            notifyCooldownsChanged()
        }
    }

    private fun recordFailurePark(
        provider: ProviderConfig,
        candidate: ModelRef,
        resolvedModel: String,
        stateId: String,
        error: ApiException,
        entry: CooldownStore.Entry,
        now: Long,
    ) {

        when {
            error.httpStatus == 401 || error.isInvalidKey -> {
                if (provider.keyless) park(stateId, now + KEYLESS_AUTH_PARK_MS)
                else synchronized(entry) { entry.disabled = true } // permanent
            }
            error.httpStatus == 403 -> {
                when {
                    provider.keyless ->
                        park(stateId, now + KEYLESS_AUTH_PARK_MS)
                    // Pass-3 M9: Groq/OpenRouter 403 is account/
                    // moderation-shaped; park the provider once
                    // instead of parking every key for an hour.
                    provider.id != Providers.GEMINI.id ->
                        park(providerParkId(provider.id), now + 60 * 60_000L)
                    else -> park(stateId, now + 60 * 60_000L)
                }
            }
            error.isDailyQuota -> {
                // Gemini quota is per project+model and resets at
                // Pacific midnight; Groq/OpenRouter daily limits are
                // account-wide and reset at UTC midnight (pass-3 L7:
                // a Pacific park kept them out up to ~8 h extra).
                if (provider.id == Providers.GEMINI.id) {
                    park(
                        quotaParkId(stateId, provider.id, resolvedModel),
                        nextPacificMidnightMs(now),
                    )
                } else if (provider.keyless) {
                    // Pass-4 M3: keyless limits are per-IP/account,
                    // not per-model — park the LANE (stateId is the
                    // lane id) so its other models are not sent
                    // straight into the same limit.
                    park(stateId, nextUtcMidnightMs(now))
                } else {
                    park(providerParkId(provider.id), nextUtcMidnightMs(now))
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
                if (provider.keyless) {
                    // Pass-4 M3: as daily above — lane park, not
                    // per-model quota park (Kilo's second model
                    // must not be sent into the same 429).
                    park(stateId, now + parkMs)
                } else if (provider.id != Providers.GEMINI.id) {
                    // Pass-3 M9: Groq/OpenRouter per-minute limits
                    // are account-wide; park the provider for the
                    // window instead of walking its other models
                    // into the same 429.
                    park(providerParkId(provider.id), now + parkMs)
                } else {
                    park(
                        quotaParkId(stateId, provider.id, resolvedModel),
                        now + parkMs,
                    )
                }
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
            error.httpStatus == 400 -> {
                // Pass-3 M11: generic/context-length 400 is
                // request-shaped; the key/lane is innocent.
                // skipCandidate already protects this turn.
            }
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
            if (entry.pruned) {
                park(id, untilMs)
                return
            }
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
        private const val MAX_TRANSPORT_PROVIDERS = 3
        private const val CODING_TOTAL_DEADLINE_MS = 600_000L
        private const val DEFAULT_TOTAL_DEADLINE_MS = 180_000L
        private const val DEFAULT_IDLE_DEADLINE_MS = 180_000L
        private const val DISCOVERY_TIMEOUT_MS = 8_000L
        private const val MIN_DISCOVERY_REMAINING_MS = 1_000L
        // Statuses that may be key-shaped: try the next key.
        private val KEY_SHAPED_STATUSES = setOf(401, 403)

        private val PACIFIC: ZoneId = ZoneId.of("America/Los_Angeles")
        private val UTC: ZoneId = ZoneId.of("UTC")

        /** RPD resets at midnight Pacific, not device time (R8 §6). */
        fun nextPacificMidnightMs(nowMs: Long): Long =
            Instant.ofEpochMilli(nowMs).atZone(PACIFIC)
                .toLocalDate().plusDays(1).atStartOfDay(PACIFIC)
                .toInstant().toEpochMilli()

        fun pacificDay(nowMs: Long): String =
            Instant.ofEpochMilli(nowMs).atZone(PACIFIC).toLocalDate().toString()

        /** Groq/OpenRouter daily limits reset at UTC midnight (L7). */
        fun nextUtcMidnightMs(nowMs: Long): Long =
            Instant.ofEpochMilli(nowMs).atZone(UTC)
                .toLocalDate().plusDays(1).atStartOfDay(UTC)
                .toInstant().toEpochMilli()
    }
}
