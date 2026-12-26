package com.farid.websitebuilder.net

import com.farid.websitebuilder.health.HealthGate
import com.farid.websitebuilder.usage.UsageAttempt
import com.farid.websitebuilder.usage.UsageRecorder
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
 *  - site-free is 23 upstream lanes behind one proxy provider id:
 *    lane faults (403/402/lane-429/daily/other-5xx/stall) park/skip
 *    only that free:<lane>, never all 23. Proxy-wide faults park
 *    the PROVIDER, honouring Retry-After (no 5-minute floor):
 *    401 (pairing/token rejected — same for every lane), 429-busy
 *    (proxy concurrency cap), 503 (all lanes down/busy), a
 *    404/400 whose BODY is proxy-shaped (route missing/rejecting),
 *    413 (payload too large for the proxy — same for every lane),
 *    and any post-walk exhaustion error.code (FREE_TIER_* /
 *    rate_limit_exceeded / upstream_error / upstream_bad_request:
 *    the server already walked every lane, so re-asking per lane
 *    repeats the full walk up to 23 times), so the turn does not
 *    walk all 23 lanes into the same fault.
 *    A model / invalid / context-length 400/404 is an upstream
 *    lane fault and falls through to the next free:<lane>;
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

    /**
     * Raw lookup for tests/diagnostics. Production mutation must go
     * through [withEntry]: a bare entry can be pruned between this
     * return and the caller's lock (pass-5 M3).
     */
    fun entry(id: String): Entry {
        while (true) {
            val e = entries.getOrPut(id) { Entry() }
            if (!synchronized(e) { e.pruned }) return e
            entries.remove(id, e)
        }
    }

    /**
     * Atomic check-and-mutate (pass-5 M3): [block] runs under the
     * entry lock only if the entry is still the live map value.
     * prune() marks + removes under the same lock, so a pruned
     * instance is never still mapped when observed here — the retry
     * fetches the fresh replacement instead of spinning on (or
     * writing into) an orphan. Nested calls for a second id are
     * allowed; callers keep a consistent lock order.
     */
    fun <T> withEntry(id: String, block: (Entry) -> T): T {
        while (true) {
            val e = entries.getOrPut(id) { Entry() }
            var live = false
            val result = synchronized(e) {
                if (e.pruned) {
                    null
                } else {
                    live = true
                    block(e)
                }
            }
            if (live) {
                @Suppress("UNCHECKED_CAST")
                return result as T
            }
            entries.remove(id, e)
        }
    }

    fun isParked(id: String, nowMs: Long): Boolean {
        val e = entries[id] ?: return false
        return synchronized(e) {
            !e.pruned && (e.disabled || e.cooldownUntilMs > nowMs)
        }
    }

    /** User re-enabled a 401-disabled key (or a key test succeeded). */
    fun reEnable(id: String) {
        entries[id]?.let {
            synchronized(it) {
                if (!it.pruned) {
                    it.disabled = false
                    it.cooldownUntilMs = 0L
                    it.cooldownSetMs = 0L
                }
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
                if (!e.pruned) {
                    e.disabled = false
                    e.cooldownUntilMs = 0L
                    e.cooldownSetMs = 0L
                }
            }
        }
    }

    /**
     * Pass-5 M4 (auth/keys): test/health success verdict. Clears
     * the key's disabled flag and its key-level (non-quota) park,
     * but NEVER `quota:<keyId>:*` parks: KeyPool.recordTestSuccess
     * deliberately preserves an unexpired daily (RPD) park — a
     * models-endpoint 200 does not prove daily quota is back — and
     * the full [reEnableKey] here undid that, re-sending a
     * daily-exhausted key. Quota entries carry no park kind, so
     * per-minute quota parks are preserved too (bounded, <=1 h);
     * manual re-enable ([reEnableKey]) still clears everything.
     */
    fun clearDisabledOnly(keyId: String) {
        reEnable(keyId)
        val prefix = "quota:$keyId:"
        for ((id, e) in entries) {
            if (!id.startsWith(prefix)) continue
            synchronized(e) {
                if (!e.pruned) e.disabled = false
            }
        }
    }

    /**
     * Evict entries that carry no live state (L7): not disabled, not
     * parked, and idle past a day. Deleted keys and rotated discovery
     * model ids must not accumulate for the process lifetime.
     */
    fun prune(nowMs: Long) {
        // Mark + remove atomically under the entry lock (pass-5
        // M3): removeIf evaluated the predicate and removed as
        // separate steps, so a concurrent lookup could grab a
        // marked-but-still-mapped entry and spin/write into it.
        for ((id, e) in entries.entries.toList()) {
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
                if (evict) {
                    e.pruned = true
                    entries.remove(id, e)
                }
            }
        }
    }

    /** Plain-data snapshot for DataStore/Room persistence by the caller. */
    fun snapshot(): Map<String, Map<String, Any>> {
        val out = mutableMapOf<String, Map<String, Any>>()
        for ((id, e) in entries) {
            synchronized(e) {
                if (!e.pruned) {
                    out[id] = mapOf(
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
        }
        return out
    }

    fun restore(
        snapshot: Map<String, Map<String, Any>>,
        // Pass-5 L2: clamp against the Router clock, not wall time,
        // so restore semantics match the parks they feed.
        nowMs: Long = System.currentTimeMillis(),
    ) {
        // Clamp restored values (L7): a corrupt/hostile snapshot must
        // not park a key for years or poison the counters.
        // Pass-4 L7: cap entry count / id length so a corrupt or
        // hostile snapshot cannot allocate unbounded state.
        // Pass-5 L2: filter invalid ids BEFORE the cap, or corrupt
        // entries crowd legitimate ones out of the 10k.
        snapshot.entries
            .filter { (id, _) ->
                id.isNotBlank() && id.length <= MAX_RESTORED_ID_CHARS
            }
            .take(MAX_RESTORED_ENTRIES)
            .forEach { (id, fields) ->
            withEntry(id) { e ->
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
                    ?.toList()
                    // Pass-5 L2: keep the NEWEST uses; take() kept
                    // the oldest and pacing undercounted.
                    ?.takeLast(MAX_RESTORED_RECENT_USES)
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
 * A stream failed AFTER visible content was already emitted with a
 * request-shaped error that would fail identically on every
 * candidate. Recoverable failures (429/401/403/408/5xx/transport/
 * truncated stream) do NOT throw this: the router falls through to
 * the next Gmail/key/model and the caller rolls the partial round
 * text back on onAttempt, so a mid-build lane death no longer ends
 * the turn.
 */
class PartialStreamException(
    val causeError: ApiException,
    /** A trains-on-prompts lane was actually sent the prompt. */
    val trainsOnPrompts: Boolean = false,
) : Exception("Stream failed mid-reply: ${causeError.message}", causeError)

// ----------------------------------------------------------------- router

/**
 * Per-attempt first-byte budget (audit pass-2). A keyless free
 * lane that sends nothing must fail over in seconds, not hold
 * the turn for the full 180 s idle budget — with 23+ server
 * lanes queued behind it, one silent lane used to eat the
 * whole turn before the next lane was tried. So a free lane's
 * first-byte wait is capped at [FREE_LANE_FIRST_BYTE_CAP_MS]
 * (or the caller's smaller idle budget). Exceptions, both
 * deliberate: own-key providers keep the caller's idle budget
 * (the user is paying for that attempt; a slow first token on
 * a coding model is normal), and a lane with an explicit
 * [ProviderConfig.readTimeoutSec] (AI Horde's queue) keeps its
 * documented allowance — that allowance is also what
 * allowFirstByteExtension may extend past the total.
 * Once any activity arrives the normal idle budget governs;
 * this caps only the wait for the FIRST byte, per attempt.
 */
internal const val FREE_LANE_FIRST_BYTE_CAP_MS = 30_000L

internal fun firstByteIdleMs(
    provider: ProviderConfig,
    idleMs: Long,
): Long {
    val allowanceMs = (provider.readTimeoutSec ?: 0) * 1000L
    if (allowanceMs > 0L) return maxOf(idleMs, allowanceMs)
    if (!provider.keyless) return idleMs
    return minOf(idleMs, FREE_LANE_FIRST_BYTE_CAP_MS)
}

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
    /**
     * False while the site does not serve /api/free: Auto
     * candidates skip the site-free proxy lanes (an explicit pin
     * may still try one). Live since 2026-12-15 verification;
     * production value is Providers.SITE_FREE_PROXY_LIVE, tests
     * may pass false to simulate a dead proxy.
     */
    private val siteFreeProxyLive: Boolean =
        Providers.SITE_FREE_PROXY_LIVE,
    /**
     * Usage seam (slice S10): receives one record per send this
     * Router actually makes — success, every failed
     * fallback/retry (with any tokens the failure reported),
     * and a stopped send. Sends that never left the phone
     * (local key refusal, local request-build failure) and
     * discovery fetches are not recorded. A throwing recorder
     * never breaks a turn.
     */
    private val usageRecorder: UsageRecorder? = null,
    /**
     * The live /api/free proxy requires auth (registered pairing
     * header or Firebase ID token): signed out, every site-free
     * call would 401, so Auto candidates skip site-free and the
     * direct keyless lanes serve instead. An explicit site-free
     * pin may still try (and provider-parks on its 401). Wiring
     * supplies the real sign-in state; default true keeps unit
     * tests on the signed-in path.
     */
    private val siteFreeSignedIn: () -> Boolean = { true },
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
     * Pass-5 M4 (auth/keys): key test / health probe succeeded.
     * Clears disabled + key-level park only; per-model quota parks
     * (daily included) survive, matching
     * KeyPool.recordTestSuccess. Manual re-enable uses
     * [reEnableKey].
     */
    fun clearDisabledOnly(keyId: String) {
        cooldowns.clearDisabledOnly(keyId)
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
        // Pass-5 M3: no prune here — this runs on every outcome via
        // notifyCooldownsChanged, and chat() already prunes per turn.
        return cooldowns.snapshot().mapValues { (_, fields) ->
            fields - "disabled"
        }
    }

    /** Restore a [snapshotCooldowns] map (values are clamped). */
    fun restoreCooldowns(snapshot: Map<String, Map<String, Any>>) {
        cooldowns.restore(snapshot, clock())
    }

    /** JSON form of [snapshotCooldowns] for DataStore/file storage. */
    fun snapshotCooldownsJson(): String =
        MiniJson.stringify(snapshotCooldowns())

    /**
     * Restore from [snapshotCooldownsJson]. A corrupt payload is
     * ignored (returns false) rather than crashing app start.
     */
    fun restoreCooldownsJson(json: String): Boolean {
        // Pass-5 L2: cap before parsing; the write side caps at
        // 512 KiB, so anything far larger is corrupt/hostile.
        if (json.length > MAX_COOLDOWN_JSON_CHARS) return false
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

    /** Record one send at the usage seam; never breaks a turn. */
    private fun recordUsageAttempt(
        provider: ProviderConfig,
        model: String,
        key: KeyEntry?,
        usage: Usage?,
        success: Boolean,
        responseModel: String? = null,
    ) {
        val recorder = usageRecorder ?: return
        try {
            recorder.record(
                UsageAttempt(
                    providerId = provider.id,
                    model = model,
                    responseModel = responseModel,
                    keyId = key?.id,
                    usage = usage,
                    success = success,
                    atMs = clock(),
                ),
            )
        } catch (e: Exception) {
            // Usage bookkeeping must never break a chat turn.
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
     *
     * [explicitOnly] (broadcast/compare): the candidate list is the
     * gated [explicit] pin ONLY — no fallback chain behind it, so a
     * comparison answer really came from the chosen provider/model
     * (key rotation WITHIN that provider/model still applies; a
     * gated-out or missing pin yields no candidates and the call
     * fails honestly instead of silently landing elsewhere).
     * Default false: every existing caller keeps pin-as-preference.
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
        // Gmail-wise rotation budget: the owner pool is 20-30
        // Gmails x several projects, so a 24-attempt cap died
        // inside the FIRST candidate's key walk (429 -> next
        // Gmail/key) before a working key/model/lane was ever
        // reached — the build turn stopped after its first tool
        // round. The total deadline still bounds the walk.
        maxAttempts: Int = 120,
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
        // Broadcast/compare strict pin (see KDoc): candidate list
        // is the explicit pin only. Named-arg callers only past
        // this point, so inserting here breaks no call site.
        explicitOnly: Boolean = false,
        onDelta: (String) -> Unit = {},
        onReasoningDelta: ((String) -> Unit)? = null,
        // Pass-5 integration (agents M-1): third arg is the lane's
        // trains-on-prompts label, fired at send time so callers can
        // ledger it BEFORE the attempt returns/fails/is stopped —
        // a label learned only from RoutedResult/exceptions is lost
        // when the caller is cancelled mid-call.
        onAttempt: (
            providerId: String,
            model: String,
            trainsOnPrompts: Boolean,
        ) -> Unit = { _, _, _ -> },
    ): RoutedResult {
        // Audit B4: every retry dimension is hard-bounded here,
        // whatever the caller asked for — an unbounded/overflowed
        // total or attempt count must not turn the key walk into
        // an hours-long quota burn. Caps match the documented
        // task defaults (coding total / default idle / the
        // Gmail-rotation attempt budget).
        val boundedMaxAttempts = maxAttempts.coerceIn(0, MAX_ATTEMPTS)
        val callerTotalMs = totalDeadlineMs ?: deadlineMs
        val totalCapMs = (callerTotalMs ?: when (task) {
            TaskClass.CODING, TaskClass.PLANNING -> CODING_TOTAL_DEADLINE_MS
            else -> DEFAULT_TOTAL_DEADLINE_MS
        }).coerceIn(0L, MAX_TOTAL_DEADLINE_MS)
        // Legacy single-budget callers get idle == min(default, total)
        // so their one number bounds both, as it did pre-M3.
        val idleMs = (if (totalDeadlineMs == null && deadlineMs != null) {
            minOf(idleDeadlineMs, deadlineMs)
        } else {
            idleDeadlineMs
        }).coerceIn(1L, MAX_IDLE_DEADLINE_MS)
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

        val candidates = buildCandidates(
            task, explicit, preferFree, allowKeyless, explicitOnly,
        ) {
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
        // Pass-5 M4: a keyless lane that stalls (idle kill) or 5xxes
        // is lane-shaped, not model-shaped: its remaining models
        // (Kilo's second) must not burn another idle period / hit
        // the same gateway fault this turn. Fault ids are
        // lane-scoped for site-free (one free:<lane> faulting must
        // not skip the other 23 server lanes this turn).
        val laneFaultIds = mutableSetOf<String>()
        fun transportAborted(): Boolean =
            transportFailedProviders.size >= MAX_TRANSPORT_PROVIDERS
        val healthSkippedIndices = mutableListOf<Int>()
        val trainsDeferredIndices = mutableListOf<Int>()
        // Providers actually sent to (or discovery-fetched) this
        // turn: the attempt-budget reserve below only protects
        // providers that have not had a chance yet. Counting an
        // already-tried provider starved the next one in
        // interleaved chains (coding: …OpenRouter, Groq,
        // OpenRouter-free — Groq's reserve counted OpenRouter
        // again and Groq never ran).
        val attemptedProviders = mutableSetOf<String>()
        // Candidates stopped by the per-candidate attempt cap
        // (not by failure): retried in leftover passes once every
        // reserved provider has had its chance, so a reserve held
        // for a provider that turns out unusable (parked, pacing
        // full, all keys parked) is not simply wasted while
        // usable keys remain on an earlier provider.
        val capSkippedIndices = mutableListOf<Int>()
        fun recordCapSkip(index: Int) {
            if (index !in capSkippedIndices) capSkippedIndices.add(index)
        }
        // Distinct Gmail groups that got a generic Gemini 403 on
        // each model this turn (see the 403 handling in the catch
        // below): repeated across groups it is model-shaped.
        val gemini403GroupsByModel =
            mutableMapOf<String, MutableSet<String>>()
        // A thought_signature 400 proves the stored history echo
        // is rejected; once a repaired (stripped/sentinel) retry
        // is owed, every later candidate this turn sends repaired
        // first instead of re-earning the same 400 per candidate.
        var thoughtRepairLatched = false
        /**
         * Could [candidate] plausibly send right now? The reserve
         * only holds attempts for providers that could actually
         * serve: tool-capable on a tool turn, not transport/lane
         * faulted, not provider/model parked, and (once its keys
         * are snapshotted) with at least one unparked,
         * reserve-feasible key — or, keyless, not pacing-full.
         * Keys are NOT snapshotted here: decrypting every
         * provider's pool to compute a reserve would undo the
         * per-turn snapshot cache (M7); an unsnapshotted provider
         * is assumed usable and the leftover pass reclaims the
         * reserve if it proves unusable at its own turn.
         */
        fun candidatePlausiblyUsable(candidate: ModelRef): Boolean {
            val provider = Providers.byId(candidate.providerId)
                ?: return false
            if (tools.isNotEmpty() &&
                (!provider.supportsTools || !candidate.supportsTools)
            ) {
                return false
            }
            if (provider.id in transportFailedProviders) return false
            if (laneFaultId(provider, candidate.model) in laneFaultIds) {
                return false
            }
            val now = clock()
            if (cooldowns.isParked(providerParkId(provider.id), now)) {
                return false
            }
            if (candidate.model.isNotBlank() &&
                cooldowns.isParked(
                    modelParkId(provider.id, candidate.model), now,
                )
            ) {
                return false
            }
            if (provider.keyless) {
                // Lane-scoped park (site-free: this free:<lane>
                // only; other keyless: the lane). A parked lane
                // must not hold an attempt reserve.
                if (cooldowns.isParked(
                        laneStateId(provider, candidate.model), now,
                    )
                ) {
                    return false
                }
                if (candidate.model.isBlank()) {
                    if (cooldowns.isParked(laneId(provider.id), now)) {
                        return false
                    }
                    val cached = discoveryCache[provider.id]
                    if (cached != null && cached.first > now &&
                        pickDiscovered(
                            provider, cached.second,
                            listOf(laneId(provider.id)),
                        ) == null
                    ) {
                        return false
                    }
                }
                if ((laneInFlight[provider.id]?.get() ?: 0) >=
                    provider.maxConcurrent
                ) {
                    return false
                }
                return cooldowns.withEntry(laneId(provider.id)) { e ->
                    val intervalOk = provider.minIntervalMs <= 0 ||
                        e.lastUsedMs <= 0 ||
                        now - e.lastUsedMs >= provider.minIntervalMs
                    val hourlyOk = provider.maxPerHour?.let { cap ->
                        e.recentUsesMs.count {
                            it > now - 60 * 60_000L
                        } < cap
                    } ?: true
                    intervalOk && hourlyOk
                }
            }
            val keys = keysCache[provider.id]
                ?: return hasKeys(provider.id)
            return keys.any { key ->
                key.secret.isNotBlank() &&
                    !cooldowns.isParked(key.id, now) &&
                    (candidate.model.isBlank() ||
                        !cooldowns.isParked(
                            quotaParkId(
                                key.id, provider.id, candidate.model,
                            ),
                            now,
                        )) &&
                    keyCanReserve(provider, key, now)
            }
        }
        // The user's explicit pin, normalised like buildCandidates
        // normalises it: a pinned trains lane is the owner's own
        // choice and is never deferred behind other candidates.
        val explicitRef = explicit?.copy(
            model = Providers.bareModelId(explicit.providerId, explicit.model),
        )

        // Pass 0 skips health-flagged lanes and defers trains-on-
        // prompts lanes on private-tool turns; pass 1 retries the
        // health-flagged (fail-open), pass 2 the trains-deferred —
        // each only when nothing earlier served the turn. Passes
        // 3+ are attempt-budget leftover passes: candidates the
        // per-candidate cap stopped (recordCapSkip) retry with
        // whatever budget the reserved providers did not use.
        // A leftover pass that makes no attempt ends the loop, so
        // a reserve held for a still-unusable provider cannot
        // spin; the round bound is a second guard.
        var pass = 0
        var leftoverRounds = 0
        var attemptsAtLeftoverStart = -1
        while (true) {
            val indices = when (pass) {
                0 -> candidates.indices.toList()
                1 -> healthSkippedIndices.toList()
                2 -> trainsDeferredIndices.toList()
                else -> capSkippedIndices.distinct()
            }
            if (indices.isEmpty()) {
                // Passes 1/2 may be empty while a leftover pass
                // is still owed; only an empty leftover ends it.
                if (pass < 3) {
                    pass++
                    continue
                }
                break
            }
            if (pass >= 3) {
                if (attempts >= boundedMaxAttempts ||
                    clock() >= deadline ||
                    transportAborted() ||
                    attempts == attemptsAtLeftoverStart
                ) {
                    break
                }
                attemptsAtLeftoverStart = attempts
                leftoverRounds++
                if (leftoverRounds > candidates.size + 2) break
                capSkippedIndices.clear()
            }
            for (index in indices) {
                if (attempts >= boundedMaxAttempts ||
                    clock() >= deadline ||
                    // Audit B4: a retry starting with <1 s of
                    // budget only burns an RPM reservation on a
                    // deadline kill; the first attempt is exempt
                    // (a caller may legitimately budget <1 s).
                    (attempts > 0 &&
                        deadline - clock() < MIN_RETRY_REMAINING_MS)
                ) break
                if (transportAborted()) break
                val candidate = candidates[index]
                val provider = Providers.byId(candidate.providerId) ?: continue
                // A tool-needing turn must not land on a chat-only lane/model.
                if (tools.isNotEmpty() &&
                    (!provider.supportsTools || !candidate.supportsTools)
                ) {
                    continue
                }
                // Trains-on-prompts lanes are DEFERRED on private-
                // tool turns (files/GitHub/mail/delegate results can
                // carry private code), never hard-skipped: the gate
                // keys on tools OFFERED, and every coder/general
                // turn offers file tools, so a hard skip meant Kilo
                // — the only native-tool free lane — could never
                // serve a tool turn at all, defeating the owner's
                // free-lanes-first order and killing keyless builds
                // outright. Own-key candidates run first (pass 2 is
                // last resort, still trains-labelled); the deferral
                // lifts when the owner turned free lanes first on
                // (preferFree, the default toggle) or pinned this
                // exact lane. Browsing/search/skill tools are not
                // private and never defer. The verdict is PER
                // LANE (Providers.trainsOnPromptsFor): clean
                // server lanes behind the site-free proxy are
                // not trains lanes and run in pass 0 even with
                // preferFree off; only the caution server lanes
                // (agnes/kilo/tokenharbor/xkiro/nara) and direct
                // Kilo defer. The provider blanket flag deferred
                // all 23 server lanes behind own keys.
                if (pass < 2 && !preferFree &&
                    Providers.trainsOnPromptsFor(
                        candidate.providerId, candidate.model,
                    ) &&
                    !(candidate.providerId == explicitRef?.providerId &&
                        candidate.model == explicitRef.model) &&
                    tools.any { tool ->
                        tool.name in PRIVATE_TOOL_NAMES ||
                            tool.name.startsWith("github_") ||
                            tool.name.startsWith("gmail_") ||
                            tool.name.startsWith("google_")
                    }
                ) {
                    if (index !in trainsDeferredIndices) {
                        trainsDeferredIndices.add(index)
                    }
                    continue
                }
                // Health auto-skip (pass 0 only): a lane the checker
                // recently found dead is deferred, never hard-blocked.
                // The user's explicit pin is exempt (HealthGate
                // contract): deferring it let an unpinned fallback
                // serve the turn and silently ignored the pin.
                val isExplicitPin =
                    candidate.providerId == explicitRef?.providerId &&
                        candidate.model == explicitRef.model
                if (pass == 0 && !isExplicitPin &&
                    HealthGate.isLaneSkipped(provider.id, clock())
                ) {
                    healthSkippedIndices.add(index)
                    continue
                }
                // Attempt-budget reserve (per-candidate cap): a
                // long Gmail key walk on this provider (429 ->
                // next key, model after model) must not consume
                // the whole budget before another provider / free
                // lane is ever tried — with 25+ keys x 5 Gemini
                // models the 120 cap died inside Gemini and
                // Kilo/Groq/OpenRouter never ran. Keep one attempt
                // for each distinct provider that has not been
                // attempted yet this turn (including health- /
                // trains-deferred ones owed a later pass, which a
                // this-pass-only count let pass 1 starve) and
                // could plausibly serve. An already-attempted
                // provider earns no reserve: in interleaved chains
                // (…OpenRouter, Groq, OpenRouter-free) counting it
                // again starved Groq entirely. A provider's first
                // candidate is guaranteed its first attempt even
                // when the reserve would leave it none (budget 2,
                // three providers: chain order decides, the last
                // provider does not jump the middle one); a
                // discovery candidate is guaranteed discovery +
                // send. Candidates the cap stops are retried in
                // leftover passes (recordCapSkip).
                val reserveProviders = candidates
                    .filter { other ->
                        other.providerId != provider.id &&
                            other.providerId !in attemptedProviders &&
                            candidatePlausiblyUsable(other)
                    }
                    .map { it.providerId }
                    .distinct()
                    .size
                val firstChanceAttempts = if (
                    provider.id in attemptedProviders
                ) {
                    0
                } else if (candidate.model.isBlank() &&
                    discoveryCache[provider.id]?.let {
                        it.first > clock()
                    } != true
                ) {
                    attempts + 2
                } else {
                    attempts + 1
                }
                val candidateAttemptCap = maxOf(
                    boundedMaxAttempts - reserveProviders,
                    firstChanceAttempts,
                    minOf(boundedMaxAttempts, 1),
                ).coerceAtMost(boundedMaxAttempts)
                if (provider.id in transportFailedProviders) continue
                if (laneFaultId(provider, candidate.model) in
                    laneFaultIds
                ) {
                    continue
                }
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
                        (!cooldowns.isParked(key.id, discoveryNow) &&
                            // RPM/budget feasibility only gates
                            // discovery (blank model); tryReserve
                            // re-checks atomically before any send.
                            (candidate.model.isNotBlank() ||
                                keyCanReserve(provider, key, discoveryNow)))
                }
                if (candidate.model.isBlank()) {
                    if (provider.keyless &&
                        cooldowns.isParked(laneId(provider.id), discoveryNow)
                    ) {
                        continue
                    }
                    if (!provider.keyless && usableKeys.isEmpty()) continue
                }
                // Per-candidate cap, checked only once the
                // candidate is known usable (an unusable candidate
                // owes no leftover pass).
                if (attempts >= candidateAttemptCap) {
                    recordCapSkip(index)
                    continue
                }
                if (candidate.model.isBlank()) {
                    // Pass-4 L8: a discovery fetch that would consume
                    // the last attempt leaves nothing to send with.
                    val cached = discoveryCache[provider.id]
                    val cacheLive = cached != null &&
                        cached.first > discoveryNow
                    if (!cacheLive && attempts + 2 > candidateAttemptCap) {
                        recordCapSkip(index)
                        continue
                    }
                }
                val discoveryKey = usableKeys.firstOrNull()
                    ?: keys.firstOrNull()
                val model = resolveModel(
                    provider = provider,
                    candidate = candidate,
                    deadlineMs = deadline,
                    apiKey = discoveryKey?.secret,
                    stateId = discoveryKey?.id ?: laneId(provider.id),
                    quotaStateIds = if (provider.keyless) {
                        listOf(laneId(provider.id))
                    } else {
                        usableKeys.filterNotNull().map { it.id }
                    },
                    onTransportFailure = {
                        transportFailedProviders.add(provider.id)
                    },
                ) {
                    attempts++ // discovery is a real provider call (L12)
                    attemptedProviders.add(provider.id)
                }
                if (model == null) {
                    if (attempts >= candidateAttemptCap &&
                        candidateAttemptCap < boundedMaxAttempts
                    ) {
                        recordCapSkip(index)
                    }
                    continue
                }
                if (cooldowns.isParked(modelParkId(provider.id, model), clock())) continue
                // Free-only re-check on the resolved id (M8): a
                // discovery catalog must not rotate in a paid model,
                // nor a live-call (audio-only) model.
                if (!Providers.isFreeModel(provider.id, model)) continue
                if (ModelCatalog.isLiveModelId(model)) continue

                for (key in keys) {
                    if (attempts >= candidateAttemptCap ||
                        clock() >= deadline ||
                        (attempts > 0 &&
                            deadline - clock() < MIN_RETRY_REMAINING_MS)
                    ) break
                    if (transportAborted()) break
                    val attemptStartMs = clock()
                    // Site-free state is per free:<lane>: parking
                    // lane:site-free parked all 23 server lanes for
                    // one lane's 429/401. Other keyless lanes keep
                    // the plain lane id (their models share a lane).
                    val stateId = key?.id
                        ?: laneStateId(provider, model)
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
                        var sendMessages = messages
                        var imageRetryUsed = false
                        // At most two sends per key: the second only if
                        // the first 400s specifically about tool support
                        // (retry bare, same key).
                        var toolRetryUsed = false
                        // Thought-signature repair: at most one
                        // stripped/sentinel retry per attempt, and
                        // none when this attempt already sent
                        // repaired (latched by an earlier candidate).
                        var repairThoughtSignatures =
                            thoughtRepairLatched
                        var thoughtRetryUsed = repairThoughtSignatures
                        while (true) {
                            attempts++
                            attemptedProviders.add(provider.id)
                            try {
                                onAttempt(
                                    provider.id,
                                    model,
                                    Providers.trainsOnPromptsFor(
                                        provider.id, model,
                                    ),
                                )
                            } catch (e: Exception) {
                                // Pass-4 L8: a throwing caller
                                // callback must not leak the
                                // reservation it never used.
                                if (key != null) {
                                    refundDaily(provider, key, reservedAtMs)
                                    refundRpm(key, reservedAtMs)
                                }
                                notifyCooldownsChanged()
                                throw e
                            }
                            // Pass-5 L10: remember the pre-send flag
                            // so a local build failure (prompt never
                            // sent) does not over-label this lane.
                            val trainsBeforeSend = trainsAttempted
                            trainsAttempted = trainsAttempted ||
                                Providers.trainsOnPromptsFor(
                                    provider.id, model,
                                )
                            val lastActivityMs = AtomicLong(clock())
                            val sawDelta = AtomicBoolean(false)
                            // Pass-5 L1: per-attempt generation guard.
                            // Delivery and invalidation share a lock,
                            // so a delta racing cancel/deadline can
                            // never land in the fallback's buffer.
                            val attemptActive = AtomicBoolean(true)
                            val deltaLock = Any()
                            try {
                                val result = streamWithDeadline(
                                    provider = provider,
                                    model = model,
                                    request = ChatRequest(
                                        model = model,
                                        messages = sendMessages,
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
                                        repairThoughtSignatures =
                                            repairThoughtSignatures,
                                    ),
                                    apiKey = key?.secret,
                                    idleMs = idleMs,
                                    totalDeadlineMs = deadline,
                                    allowFirstByteExtension =
                                        callerTotalMs == null ||
                                            allowFirstByteExtension,
                                    lastActivityMs = lastActivityMs,
                                    sawDelta = sawDelta,
                                    attemptActive = attemptActive,
                                    onDelta = {
                                        synchronized(deltaLock) {
                                            if (attemptActive.get()) {
                                                emitted = true
                                                lastActivityMs.set(clock())
                                                sawDelta.set(true)
                                                onDelta(it)
                                            }
                                        }
                                    },
                                    onReasoningDelta = {
                                        synchronized(deltaLock) {
                                            if (attemptActive.get()) {
                                                // Only reasoning the
                                                // caller renders counts
                                                // as emitted (pass-3 H2).
                                                if (onReasoningDelta != null) {
                                                    emitted = true
                                                }
                                                lastActivityMs.set(clock())
                                                sawDelta.set(true)
                                                onReasoningDelta?.invoke(it)
                                            }
                                        }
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
                                        // The empty reply still
                                        // consumed its tokens (S10).
                                        usage = result.usage,
                                    )
                                }
                                // X-Free-Lane credit: the server
                                // walk may serve a different lane
                                // than the requested free:<lane>.
                                // Resolve the effective served lane
                                // BEFORE recording success and
                                // credit ONLY that lane: crediting
                                // the requested lane first cleared
                                // its park and stamped its
                                // lastUsedMs for a turn it never
                                // served. Client already validated
                                // the header against the registry;
                                // trains labelling is per SERVED
                                // lane below (a clean requested
                                // lane served by a caution lane
                                // still labels; a caution request
                                // served clean keeps the attempted
                                // label).
                                val servedLane = result.servedLane
                                    ?.takeIf {
                                        provider.id ==
                                            Providers.SITE_FREE.id
                                    }
                                val effectiveModel = servedLane
                                    ?.let { "free:$it" } ?: model
                                val effectiveStateId =
                                    if (effectiveModel != model) {
                                        laneStateId(
                                            provider, effectiveModel,
                                        )
                                    } else {
                                        stateId
                                    }
                                recordSuccess(
                                    stateId = effectiveStateId,
                                    quotaId = quotaParkId(
                                        effectiveStateId,
                                        provider.id,
                                        effectiveModel,
                                    ),
                                    modelId = modelParkId(
                                        provider.id, effectiveModel,
                                    ),
                                    attemptStartMs = attemptStartMs,
                                )
                                // S10 usage, credited to the lane
                                // that actually served (F6c).
                                recordUsageAttempt(
                                    provider, effectiveModel, key,
                                    usage = result.usage,
                                    success = true,
                                    responseModel = result.model,
                                )
                                return RoutedResult(
                                    result = result,
                                    providerId = provider.id,
                                    model = effectiveModel,
                                    keyId = key?.id,
                                    attempts = attempts,
                                    usedKeylessLane = provider.keyless,
                                    trainsOnPrompts = trainsAttempted ||
                                        Providers.trainsOnPromptsFor(
                                            provider.id, effectiveModel,
                                        ),
                                    toolsDropped = toolsDropped,
                                )
                            } catch (e: CancellationException) {
                                // Stop pressed: no cooldown, no fallback.
                                // The daily reservation is refunded; the
                                // RPM slot stays spent. The send did
                                // happen, so usage records the attempt
                                // with unknown tokens (S10).
                                recordUsageAttempt(
                                    provider, model, key,
                                    usage = null,
                                    success = false,
                                )
                                if (key != null) {
                                    refundDaily(provider, key, reservedAtMs)
                                }
                                // Pass-5 L3: persist reserve-time
                                // spend even when the turn ends here.
                                notifyCooldownsChanged()
                                throw e
                            } catch (e: ApiException) {
                                lastError = e
                                // Usage seam (S10): every failed
                                // send records once, with any
                                // tokens the failure reported —
                                // including the thought/tools
                                // retries below, which are second
                                // real sends. Local refusals and
                                // local build failures never left
                                // the phone: not recorded.
                                if (!e.isLocalKeyRefusal &&
                                    !e.isLocalRequest
                                ) {
                                    recordUsageAttempt(
                                        provider, model, key,
                                        usage = e.usage,
                                        success = false,
                                    )
                                }
                                if (e.isLocalKeyRefusal) {
                                    // Net H1: the pool refused THIS
                                    // key before anything was sent
                                    // (parked/over-budget since the
                                    // snapshot, or account switch).
                                    // Skip only this key: no park,
                                    // no transport-provider mark (the
                                    // provider's other keys/models
                                    // stay in play), reservation and
                                    // the attempt count refunded —
                                    // no provider call was made.
                                    if (key != null) {
                                        refundDaily(
                                            provider, key, reservedAtMs,
                                        )
                                        refundRpm(key, reservedAtMs)
                                    }
                                    attempts--
                                    trainsAttempted = trainsBeforeSend
                                    skipCandidate = false
                                    notifyCooldownsChanged()
                                    break // next key, same candidate
                                }
                                if (e.mentionsThoughtSignature &&
                                    !thoughtRetryUsed && !emitted &&
                                    messages.any {
                                        it.toolCalls.isNotEmpty()
                                    } &&
                                    attempts < candidateAttemptCap &&
                                    deadline - clock() >=
                                    MIN_RETRY_REMAINING_MS
                                ) {
                                    // History-shaped 400: retry the
                                    // SAME candidate/key once with
                                    // signatures stripped (sentinel
                                    // on Gemini's first call), latch
                                    // repair for later candidates,
                                    // and park nothing — the key/lane
                                    // is innocent. Re-reserve like
                                    // the bare-tools retry below.
                                    val retryNow = clock()
                                    val retryReserved = if (key != null) {
                                        tryReserve(provider, key, retryNow)
                                    } else {
                                        tryReserveLaneRetry(provider, retryNow)
                                    }
                                    if (retryReserved) {
                                        reservedAtMs = retryNow
                                        thoughtRetryUsed = true
                                        repairThoughtSignatures = true
                                        thoughtRepairLatched = true
                                        continue
                                    }
                                    // No budget: fall through and
                                    // record the failure normally.
                                }
                                if (e.mentionsImage && !imageRetryUsed &&
                                    !emitted &&
                                    sendMessages.any {
                                        it.imageDataUrls.isNotEmpty()
                                    } &&
                                    attempts < candidateAttemptCap &&
                                    deadline - clock() >=
                                    MIN_RETRY_REMAINING_MS
                                ) {
                                    val retryNow = clock()
                                    val retryReserved = if (key != null) {
                                        tryReserve(provider, key, retryNow)
                                    } else {
                                        tryReserveLaneRetry(provider, retryNow)
                                    }
                                    if (retryReserved) {
                                        reservedAtMs = retryNow
                                        imageRetryUsed = true
                                        sendMessages = sendMessages.map { msg ->
                                            if (msg.imageDataUrls.isEmpty()) msg
                                            else msg.copy(
                                                imageDataUrls = emptyList(),
                                            )
                                        }
                                        continue
                                    }
                                }
                                if (e.mentionsTools && sendTools.isNotEmpty() &&
                                    // Site-free upstream_bad_request
                                    // is post-walk: every lane already
                                    // rejected this shape, and its
                                    // message names tool_choice, which
                                    // would trigger a bare retry that
                                    // repeats the whole server walk
                                    // (and silently drops tools).
                                    !(provider.id ==
                                        Providers.SITE_FREE.id &&
                                        e.errorCode ==
                                        "upstream_bad_request") &&
                                    !toolRetryUsed && !emitted &&
                                    attempts < candidateAttemptCap &&
                                    deadline - clock() >=
                                    MIN_RETRY_REMAINING_MS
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
                                    // Pass-5 L10: prompt never sent
                                    // on this attempt; carry only
                                    // earlier attempts' trains flag.
                                    trainsAttempted = trainsBeforeSend
                                    e.trainsOnPrompts = trainsAttempted
                                    notifyCooldownsChanged()
                                    throw e
                                }
                                // Gemini 403 model park: a 403 that
                                // names the model (permission/access
                                // for this model) is model-shaped —
                                // parking each key for an hour and
                                // walking all 25+ Gmails poisoned
                                // every key for the NEXT model too.
                                // A generic 403 repeated across
                                // distinct Gmail groups on the same
                                // model is model-shaped by evidence
                                // (3 groups, or 2 when no unparked
                                // group remains to try); a
                                // key/project-shaped body (leaked
                                // key, API not enabled in the
                                // project) always walks keys.
                                val gemini403ModelPark =
                                    provider.id == Providers.GEMINI.id &&
                                        e.httpStatus == 403 &&
                                        !e.isInvalidKey &&
                                        (isGeminiModel403Body(e, model) ||
                                            (!isGeminiKey403Body(e) &&
                                                run {
                                                    val groups =
                                                        gemini403GroupsByModel
                                                            .getOrPut(model) {
                                                                mutableSetOf()
                                                            }
                                                    groups.add(
                                                        key?.group
                                                            ?: stateId,
                                                    )
                                                    val remainingGroups =
                                                        keys.filterNotNull()
                                                            .filter {
                                                                !cooldowns
                                                                    .isParked(
                                                                        it.id,
                                                                        clock(),
                                                                    )
                                                            }
                                                            .map {
                                                                it.group
                                                                    ?: it.id
                                                            }
                                                            .distinct()
                                                            .filter {
                                                                it !in groups
                                                            }
                                                    groups.size >= 3 ||
                                                        (groups.size >= 2 &&
                                                            remainingGroups
                                                                .isEmpty())
                                                }))
                                recordFailure(
                                    provider, candidate, model, stateId, e,
                                    park = !reasoningOnly,
                                    geminiModel403 = gemini403ModelPark,
                                )
                                val isTransport = e.httpStatus == null &&
                                    !e.isLocalDeadline &&
                                    !e.isLocalKeyRefusal
                                if (isTransport) {
                                    transportFailedProviders.add(provider.id)
                                }
                                // Pass-5 M4: keyless stall/5xx/408
                                // skips the lane's other models —
                                // lane-scoped for site-free, so the
                                // other 22 server lanes still run.
                                if (provider.keyless &&
                                    !syntheticEmptyReply &&
                                    ((e.isLocalDeadline &&
                                        clock() < deadline) ||
                                        e.httpStatus == 408 ||
                                        (e.httpStatus ?: 0) >= 500)
                                ) {
                                    laneFaultIds.add(
                                        laneFaultId(provider, model),
                                    )
                                }
                                // A reasoning-only/empty reply falls
                                // back even if reasoning was shown
                                // (pass-3 H2): no content was emitted,
                                // so the next candidate cannot
                                // duplicate visible text.
                                val emptyReply = syntheticEmptyReply
                                // Stream-end recovery: visible text
                                // already streamed, then the lane
                                // died (429/401/403 key-shaped,
                                // 408/5xx/transport/truncated
                                // stream). Throwing Partial here
                                // killed the whole build turn after
                                // its plan + first tools even with
                                // hundreds of keys left. The engine
                                // rolls the round's text back on
                                // onAttempt (>1) and the final
                                // bubble replaces the partial, so
                                // recoverable failures fall through
                                // to the next Gmail/key/model like
                                // any other failure. Only
                                // request-shaped errors (generic
                                // 400 etc., which would fail
                                // identically everywhere) stay
                                // Partial.
                                val recoverablePartial =
                                    e.isRateLimited ||
                                        e.httpStatus == 401 ||
                                        e.httpStatus == 403 ||
                                        e.httpStatus == 408 ||
                                        e.isInvalidKey ||
                                        isTransport ||
                                        ((e.httpStatus ?: 0) >= 500) ||
                                        (e.isLocalDeadline &&
                                            clock() < deadline)
                                if (emitted && !emptyReply &&
                                    !recoverablePartial
                                ) {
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
                                    // Model-parked Gemini 403: the
                                    // model is parked, do not walk
                                    // its remaining keys.
                                    gemini403ModelPark ||
                                    e.isModelFault ||
                                    e.httpStatus == 402 ||
                                    e.httpStatus == 408 ||
                                    ((e.httpStatus ?: 0) >= 500) ||
                                    (e.httpStatus == 400 && !e.isInvalidKey) ||
                                    (e.httpStatus == 403 && !e.isInvalidKey &&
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
                            } finally {
                                synchronized(deltaLock) {
                                    attemptActive.set(false)
                                }
                            }
                        }
                        if (skipCandidate) break
                    } finally {
                        if (laneReserved) releaseLane(provider.id)
                    }
                }
                // Stopped by the cap, not by failure: owe this
                // candidate a leftover pass once the providers
                // the reserve protected have had their chance.
                if (attempts >= candidateAttemptCap &&
                    candidateAttemptCap < boundedMaxAttempts
                ) {
                    recordCapSkip(index)
                }
            }
            pass++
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
        attemptActive: AtomicBoolean,
        onDelta: (String) -> Unit,
        onReasoningDelta: (String) -> Unit,
    ): ChatResult = coroutineScope {
        // Audit pass-2: free lanes get a per-attempt first-byte
        // cap so a silent lane fails over instead of holding
        // the turn for the full idle budget (see firstByteIdleMs).
        val firstByteBudgetMs = firstByteIdleMs(provider, idleMs)
        val attemptStartMs = clock()
        fun markActivity() {
            // Pass-5 L1: a dead attempt must not refresh clocks.
            if (!attemptActive.get()) return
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
                val idleLimit = if (sawDelta.get()) idleMs else firstByteBudgetMs
                val effectiveTotalMs = when {
                    !allowFirstByteExtension -> totalDeadlineMs
                    !sawDelta.get() -> maxOf(
                        totalDeadlineMs,
                        attemptStartMs + firstByteBudgetMs,
                    )
                    else -> latchedTotalMs ?: run {
                        val firstActivityMs = lastActivityMs.get()
                        // Pass-5 L5: no cliff — first activity just
                        // before the total gets the same idle window
                        // as just after it.
                        val latched = maxOf(
                            totalDeadlineMs,
                            firstActivityMs + idleMs,
                        )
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
        explicitOnly: Boolean = false,
        hasKeys: (String) -> Boolean,
    ): List<ModelRef> {
        val own = Providers.chainFor(task).filter { hasKeys(it.providerId) }
        // Site-free Auto gate: while /api/free is not live, or
        // signed out (the live proxy 401s without pairing/token),
        // Auto must not head the free chain with 23 site-free
        // lanes that can only fail (attempts/deadline burned
        // before a direct lane or own key is reached). Skip them
        // here; the selector keeps its live-labelled rows and an
        // explicit site-free pin is prepended below and may
        // still try exactly that one lane.
        val siteFreeAuto = siteFreeProxyLive && siteFreeSignedIn()
        val free = if (allowKeyless) {
            Providers.freeChain(task).filter {
                siteFreeAuto ||
                    it.providerId != Providers.SITE_FREE.id
            }
        } else {
            emptyList()
        }
        // Free-first applies to casual/browsing/tool-loop classes
        // only; planning/coding/review stay Hydrogen-first (own).
        val freeFirst = preferFree &&
            (task == TaskClass.CHAT || task == TaskClass.CHEAP)
        val ordered = when {
            freeFirst -> free + own
            own.isEmpty() -> free
            else -> own + free
        }
        // Explicit pick is gated like everything else (M8): no keyless
        // lane when keyless is off, no paid model on a free-only
        // provider. Unknown providers are dropped here too. A
        // live-call model is never a chat candidate (audio WebSocket
        // only). A keyless pin DOES apply to coding/planning: the
        // pin is the owner's explicit choice (header model
        // selector), and silently dropping it made a Kilo-pinned
        // build run on Hydrogen/own keys — or fail outright with
        // no own keys. Unpinned coding/planning still leads with
        // Hydrogen; Kilo is only the fallback there
        // (Providers.freeChain) and stays trains-labelled.
        val gatedExplicit = explicit?.takeIf { ref ->
            val provider = Providers.byId(ref.providerId)
            provider != null &&
                (allowKeyless || !provider.keyless) &&
                !ModelCatalog.isLiveModelId(ref.model) &&
                Providers.isFreeModel(ref.providerId, ref.model)
        }
        val withExplicit = when {
            // Broadcast/compare strict pin: the gated pin is the
            // ONLY candidate. A gated-out/missing pin means zero
            // candidates (honest failure), never the fallback
            // chain — the comparison must not label another
            // lane's answer as the chosen target's.
            explicitOnly -> listOfNotNull(gatedExplicit)
            gatedExplicit != null -> listOf(gatedExplicit) + ordered
            else -> ordered
        }
        // Pass-4 L4: normalize Gemini ids so google/gemini-x and
        // gemini-x are ONE candidate with one park identity.
        // Dedupe by provider+model, merging supportsTools
        // restrictively: a chat-only flag on ANY ref for the same
        // provider+model (e.g. an explicit pin) must gate the merged
        // candidate out of tool turns. OR-merging upgraded a
        // supportsTools=false Kilo pin via the free chain's
        // tool-capable kilo-auto/free entry, so the tool turn landed
        // on the very model flagged chat-only instead of falling
        // through to openrouter/free.
        val merged = linkedMapOf<Pair<String, String>, ModelRef>()
        for (ref in withExplicit) {
            val normalized = ref.copy(
                model = Providers.bareModelId(ref.providerId, ref.model),
            )
            val key = normalized.providerId to normalized.model
            val existing = merged[key]
            merged[key] = if (existing == null) {
                normalized
            } else {
                existing.copy(
                    supportsTools = existing.supportsTools &&
                        normalized.supportsTools,
                )
            }
        }
        return merged.values.toList()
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
        quotaStateIds: List<String> = listOf(stateId),
        onTransportFailure: () -> Unit = {},
        onFetch: () -> Unit,
    ): String? {
        if (candidate.model.isNotBlank()) return candidate.model
        val now = clock()
        discoveryCache[provider.id]?.let { (expiresAt, models) ->
            if (expiresAt > now) {
                return pickDiscovered(provider, models, quotaStateIds)
            }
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
            // Pass-5 L4: local-request first — it is not transport
            // and must not feed the distinct-provider abort.
            if (e.isLocalRequest) return null // local config bug: no park
            // Net H1: a local key refusal is not transport and must
            // not park/cache-fail the lane for healthy keys.
            if (e.isLocalKeyRefusal) return null
            if (e.httpStatus == null && !e.isLocalDeadline) {
                // Pass-4 M6: discovery transport failure counts
                // toward the distinct-provider abort, like a send.
                onTransportFailure()
            }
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
            // Pass-5 L4: an unclassified failure (local parse/config
            // bug) is not proven transport; do not feed the abort.
            // The bounded fail-cache/park below still applies.
            discoveryCache[provider.id] =
                (clock() + LANE_5XX_PARK_MS) to emptyList()
            park(stateId, clock() + LANE_5XX_PARK_MS)
            notifyCooldownsChanged()
            return null
        }
        if (slotTaken) releaseLane(provider.id)
        // Prefer free-marked ids when the catalog marks them.
        // Embedding models are excluded in pickDiscovered (L7).
        // Pass-5 L9: normalize discovered ids (google/gemini-x ==
        // gemini-x) so parks share one identity with the chain.
        val ordered = models
            .map { Providers.bareModelId(provider.id, it) }
            .distinct()
            .sortedBy { if (it.endsWith(":free")) 0 else 1 }
        // Pass-4 M5: an empty/unusable catalog is a short fail,
        // not a 1 h success — the lane may recover in seconds.
        val hasUsable = ordered.any { model ->
            !model.contains("embed", ignoreCase = true) &&
                !ModelCatalog.isLiveModelId(model) &&
                Providers.isFreeModel(provider.id, model)
        }
        discoveryCache[provider.id] = if (hasUsable) {
            (clock() + DISCOVERY_OK_CACHE_MS) to ordered
        } else {
            (clock() + LANE_5XX_PARK_MS) to ordered
        }
        return pickDiscovered(provider, ordered, quotaStateIds)
    }

    /** First catalog id that is free and not model/quota parked (M6). */
    private fun pickDiscovered(
        provider: ProviderConfig,
        models: List<String>,
        quotaStateIds: List<String>,
    ): String? {
        val now = clock()
        return models.firstOrNull { rawModel ->
            val model = Providers.bareModelId(provider.id, rawModel)
            // Embedding-only catalogs must not yield a chat model (L7).
            // Pass-5 L4: quota parks key on the KEY id for own-key
            // providers (lane id only keyless); a model is usable
            // when at least one candidate state is not quota-parked.
            !model.contains("embed", ignoreCase = true) &&
                !ModelCatalog.isLiveModelId(model) &&
                Providers.isFreeModel(provider.id, model) &&
                !cooldowns.isParked(modelParkId(provider.id, model), now) &&
                (quotaStateIds.isEmpty() || quotaStateIds.any { stateId ->
                    !cooldowns.isParked(
                        quotaParkId(stateId, provider.id, model),
                        now,
                    )
                })
        }?.let { Providers.bareModelId(provider.id, it) }
    }

    /**
     * Least-used first, interleaved across account groups so one Gmail's
     * quota is not drained first: G1-K1, G2-K1, G1-K2, G2-K2, …
     */
    private fun orderedKeys(keys: List<KeyEntry>, nowMs: Long): List<KeyEntry> {
        // A blank secret can only 401 (and then disable its
        // fingerprint), and the same key listed twice (same id,
        // e.g. under two Gmail labels) is one credential, not two
        // rotation slots: drop both before ordering.
        val usable = keys
            .filter { it.secret.isNotBlank() }
            .distinctBy { it.id }
        // Snapshot counters under each entry's lock (concurrent turns
        // mutate them in tryReserve); sorting on live fields races.
        // Roll the Pacific day first (L12) or ordering is stale after
        // midnight until each key is next reserved.
        val stats = usable.associate { key ->
            key.id to cooldowns.withEntry(key.id) { e ->
                rollDay(e, nowMs)
                e.usesToday to e.lastUsedMs
            }
        }
        val byGroup = usable.groupBy { it.group ?: it.id }
            .values
            .map { group ->
                group.sortedWith(
                    compareBy(
                        { stats.getValue(it.id).first },
                        { stats.getValue(it.id).second },
                    ),
                )
            }
        val out = mutableListOf<KeyEntry>()
        var round = 0
        while (out.size < usable.size) {
            // Order groups within EACH round by that round's key:
            // fixing group order by round 1 sent a heavily-used
            // second key (gmail-1: 100 uses) before a lightly-used
            // one (gmail-2: 1 use) in round 2, defeating
            // least-used-first Gmail rotation.
            val roundKeys = byGroup
                .mapNotNull { it.getOrNull(round) }
                .sortedWith(
                    compareBy(
                        { stats.getValue(it.id).first },
                        { stats.getValue(it.id).second },
                    ),
                )
            out.addAll(roundKeys)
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
     * Non-mutating reserve feasibility (pass-5 L4): discovery must
     * not run for a key set that is RPM/budget exhausted. Peeks via
     * withEntry without creating state for unknown ids is not
     * possible here, but a bare entry is prune-evicted later.
     */
    private fun keyCanReserve(
        provider: ProviderConfig,
        key: KeyEntry,
        nowMs: Long,
    ): Boolean {
        val rpmOk = cooldowns.withEntry(key.id) { e ->
            e.recentUsesMs.count { it > nowMs - 60_000L } < RPM_PER_KEY
        }
        if (!rpmOk) return false
        val (budgetId, cap) = budgetFor(provider, key) ?: return true
        return cooldowns.withEntry(budgetId) { e ->
            e.dayBucket != pacificDay(nowMs) || e.usesToday < cap
        }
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
        val budgetSpec = budgetFor(provider, key)
        // Pass-5 M3: check-and-increment inside withEntry so prune
        // cannot orphan the reservation mid-write.
        return cooldowns.withEntry(key.id) { entry ->
            while (entry.recentUsesMs.isNotEmpty() &&
                entry.recentUsesMs.first() <= nowMs - 60_000L
            ) {
                entry.recentUsesMs.removeFirst()
            }
            if (entry.recentUsesMs.size >= RPM_PER_KEY) {
                false
            } else {
                val budgetOk = if (budgetSpec == null) {
                    true
                } else {
                    val (budgetId, cap) = budgetSpec
                    cooldowns.withEntry(budgetId) { budget ->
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
                if (!budgetOk) {
                    false
                } else {
                    entry.recentUsesMs.addLast(nowMs)
                    rollDay(entry, nowMs)
                    entry.usesToday++
                    entry.lastUsedMs = nowMs
                    true
                }
            }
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
            val paced = cooldowns.withEntry(laneId(provider.id)) { entry ->
                if (provider.minIntervalMs > 0 && entry.lastUsedMs > 0 &&
                    nowMs - entry.lastUsedMs < provider.minIntervalMs
                ) {
                    false
                } else {
                    // Hourly-capped lanes (Kilo 200/h) keep an hour
                    // of history; others only need the RPM minute.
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
                        false
                    } else {
                        entry.recentUsesMs.addLast(nowMs)
                        rollDay(entry, nowMs)
                        entry.usesToday++
                        entry.lastUsedMs = nowMs
                        true
                    }
                }
            }
            if (!paced) return false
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
        cooldowns.withEntry(key.id) { keyEntry ->
            if (keyEntry.dayBucket == reservedDay && keyEntry.usesToday > 0) {
                keyEntry.usesToday--
            }
        }
        val (budgetId, _) = budgetFor(provider, key) ?: return
        cooldowns.withEntry(budgetId) { budget ->
            if (budget.dayBucket == reservedDay && budget.usesToday > 0) {
                budget.usesToday--
            }
        }
    }

    /** Give back one RPM slot reserved at [reservedAtMs] (pass-4 L8). */
    private fun refundRpm(key: KeyEntry, reservedAtMs: Long) {
        cooldowns.withEntry(key.id) { entry ->
            entry.recentUsesMs.remove(reservedAtMs)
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
            cooldowns.withEntry(id) { entry ->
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

    /**
     * Gemini 403 body naming the model as the denied resource
     * ("permission denied for model …", "does not have access to
     * model …", the model id itself with a denial). Model-shaped:
     * park the model, not the key.
     */
    private fun isGeminiModel403Body(
        error: ApiException,
        model: String,
    ): Boolean {
        val body = error.body.lowercase()
        if (GEMINI_MODEL_403_MARKERS.any { body.contains(it) }) {
            return true
        }
        return model.isNotBlank() &&
            body.contains(model.lowercase()) &&
            GEMINI_DENIAL_MARKERS.any { body.contains(it) }
    }

    /**
     * Gemini 403 body naming the key/project as the denied
     * resource (leaked key, API not enabled in the project,
     * billing): key-shaped, always walk to the next Gmail/key —
     * never infer a model park from repeats of these.
     */
    private fun isGeminiKey403Body(error: ApiException): Boolean {
        val body = error.body.lowercase()
        return GEMINI_KEY_403_MARKERS.any { body.contains(it) }
    }

    private fun recordFailure(
        provider: ProviderConfig,
        candidate: ModelRef,
        resolvedModel: String,
        stateId: String,
        error: ApiException,
        park: Boolean = true,
        geminiModel403: Boolean = false,
    ) {
        val now = clock()
        cooldowns.withEntry(stateId) { it.lastUsedMs = now }
        // Reasoning-only reply: no park (see chat()). A local
        // deadline/request is our own fault, not the provider's.
        // Pass-5 L3: still notify — reserve-time spend must persist
        // even when this outcome parks nothing.
        if (!park || error.isLocalDeadline || error.isLocalRequest ||
            error.isLocalKeyRefusal
        ) {
            notifyCooldownsChanged()
            return
        }
        try {
            recordFailurePark(
                provider, candidate, resolvedModel, stateId, error, now,
                geminiModel403,
            )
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
        now: Long,
        geminiModel403: Boolean = false,
    ) {

        when {
            isSiteFreeProviderFault(provider, error) -> {
                // Proxy-wide fault (401 auth, 429-busy concurrency,
                // 503 all-lanes-down, 413, post-walk exhaustion
                // codes): every free:<lane> would fail
                // identically, so park the PROVIDER once and let
                // the candidate loop skip the remaining lanes this
                // turn — instead of walking 23 lanes and parking
                // each with a 5-minute floor. Honour Retry-After
                // (capped 1 h; a 5 s floor only stops this turn's
                // walk when the server says retry immediately).
                park(
                    providerParkId(provider.id),
                    now + siteFreeProviderParkMs(error),
                )
            }
            isSiteFreeProxyFault(provider, error) -> {
                // Proxy-shaped 404/400: the site endpoint itself
                // is missing/rejecting, so every free:<lane> would
                // fail identically. Park the PROVIDER briefly and
                // let the candidate loop's provider-park check
                // skip the remaining 22 lanes this turn (and the
                // next minute), instead of walking all 23 and
                // model-parking each for an hour. Short, because
                // a redeploy can fix the endpoint at any moment.
                park(
                    providerParkId(provider.id),
                    now + PROXY_FAULT_PARK_MS,
                )
            }
            error.httpStatus == 401 || error.isInvalidKey -> {
                if (provider.keyless) park(stateId, now + KEYLESS_AUTH_PARK_MS)
                else cooldowns.withEntry(stateId) {
                    it.disabled = true // permanent
                }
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
                    // Model-shaped Gemini 403 (body names the
                    // model, or generic 403 repeated across
                    // Gmail groups): park the MODEL for the
                    // model-fault window; the key stays usable
                    // for every other model.
                    geminiModel403 -> park(
                        modelParkId(provider.id, resolvedModel),
                        now + MODEL_FAULT_PARK_MS,
                    )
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
                val parkMs = if (provider.id == Providers.SITE_FREE.id) {
                    // Lane-scoped 429 (not proxy-busy, handled
                    // above): honour Retry-After exactly, no
                    // 5-minute floor; absent one, a short 30 s
                    // lane park. The floor x23 lanes kept every
                    // server lane out long after the proxy said
                    // retry.
                    if (error.retryAfterSeconds != null) {
                        retryAfterMs.coerceIn(0L, KEYLESS_429_MAX_MS)
                    } else {
                        SITE_FREE_LANE_429_PARK_MS
                    }
                } else if (provider.keyless) {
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
                if (provider.id == Providers.SITE_FREE.id) {
                    // One upstream lane out of credit is not all
                    // 23: park only this free:<lane> (stateId is
                    // lane-scoped for site-free).
                    park(stateId, now + 60 * 60_000L)
                } else {
                    // Credits are account-wide (M2): park the
                    // provider, not each key in turn.
                    park(
                        providerParkId(provider.id),
                        now + 60 * 60_000L,
                    )
                }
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
        cooldowns.withEntry(id) { entry ->
            if (untilMs > entry.cooldownUntilMs) {
                entry.cooldownUntilMs = untilMs
                entry.cooldownSetMs = clock()
                entry.lastUsedMs = entry.cooldownSetMs
            }
        }
    }

    private fun laneId(providerId: String) = "lane:$providerId"

    /**
     * Park/pacing state id for a keyless candidate. Site-free
     * candidates are 23 distinct upstream lanes behind one
     * provider id, so their state is per free:<lane>
     * (`lane:site-free:zai`); every other keyless provider is a
     * single lane whose models share `lane:<provider>` (Kilo's
     * second model must not be sent into the first's 429).
     */
    private fun laneStateId(provider: ProviderConfig, model: String): String =
        if (provider.id == Providers.SITE_FREE.id &&
            model.startsWith("free:")
        ) {
            "lane:${provider.id}:" + model.removePrefix("free:")
        } else {
            laneId(provider.id)
        }

    /**
     * This-turn lane-fault identity, same scoping as [laneStateId]:
     * a site-free lane fault skips only that free:<lane> this
     * turn; a direct keyless fault skips the whole lane.
     */
    private fun laneFaultId(provider: ProviderConfig, model: String): String =
        laneStateId(provider, model)

    /**
     * Proxy-wide site-free failure: 401 (auth rejected for the
     * pairing/token itself), 429-busy (proxy concurrency cap —
     * body says busy/concurrent; a plain lane 429 stays
     * lane-scoped), 503 (server reports all free lanes
     * down/busy), 413 (payload too large for the proxy — the
     * same body fails on every lane; direct lanes still serve),
     * or a post-walk exhaustion error.code: FREE_TIER_* (caps /
     * busy / disabled / upstream-down admission refusals),
     * rate_limit_exceeded (429: every walked lane rate-limited),
     * upstream_error (502: the walk failed), upstream_bad_request
     * (400: every walked lane rejected the shape). Those codes
     * are only sent AFTER the server walk, so treating them as
     * one lane's fault re-ran the full walk per remaining lane
     * (up to 23 walks). Status alone never proves exhaustion —
     * a codeless lane 429/502/400 stays lane-scoped. Each
     * provider fault fails identically on every free:<lane>, so
     * recordFailurePark provider-parks instead of walking and
     * parking all 23 lanes.
     */
    private fun isSiteFreeProviderFault(
        provider: ProviderConfig,
        error: ApiException,
    ): Boolean {
        if (provider.id != Providers.SITE_FREE.id) return false
        val code = error.errorCode
        if (code != null &&
            (code.startsWith("FREE_TIER_") ||
                code in SITE_FREE_EXHAUSTION_CODES)
        ) {
            return true
        }
        return when (error.httpStatus) {
            401, 503, 413 -> true
            429 -> {
                val body = error.body.lowercase()
                SITE_FREE_BUSY_MARKERS.any { body.contains(it) }
            }
            else -> false
        }
    }

    /** Provider park for [isSiteFreeProviderFault]: Retry-After
     * honoured (5 s floor stops this turn's lane walk, 1 h cap),
     * else a short per-status default — never a 5-minute floor. */
    private fun siteFreeProviderParkMs(error: ApiException): Long {
        val retryAfterMs = error.retryAfterSeconds
            ?.coerceIn(0L, MAX_RETRY_AFTER_MS / 1000L)
            ?.times(1000L)
        if (retryAfterMs != null) {
            return retryAfterMs.coerceIn(
                SITE_FREE_PROVIDER_PARK_MIN_MS, MAX_RETRY_AFTER_MS,
            )
        }
        return when {
            error.httpStatus == 401 -> SITE_FREE_AUTH_PARK_MS
            // Request-shaped (413 / upstream_bad_request): park
            // only long enough to stop this turn's lane walk —
            // the next, possibly smaller/fixed, request may
            // legitimately use the proxy again at once.
            error.httpStatus == 413 ||
                error.errorCode == "upstream_bad_request" ->
                SITE_FREE_PROVIDER_PARK_MIN_MS
            else -> SITE_FREE_BUSY_PARK_MS
        }
    }

    /**
     * Proxy-shaped site-free failure: a 404/400 whose body names
     * the site proxy route/endpoint itself (the site answers
     * unknown /api/<path> paths with "API route not found."), which
     * every free:<lane> shares. Status alone never proves it: an
     * upstream lane's model-not-found 404, invalid-request/model/
     * key 400, or context-length 400/404 is lane-shaped and must
     * fall through to the next free:<lane> (recordFailurePark's
     * model/invalid-key/generic-400 arms park at most that lane),
     * so those markers exclude the proxy park even when the body
     * also mentions the proxy. Thought-signature and tool-support
     * 400s are history/lane-shaped (repaired / bare-retried, other
     * lanes may accept), so they never park the provider either.
     * An ambiguous body ("not found") is not proxy-shaped.
     */
    private fun isSiteFreeProxyFault(
        provider: ProviderConfig,
        error: ApiException,
    ): Boolean {
        if (provider.id != Providers.SITE_FREE.id ||
            (error.httpStatus != 404 && error.httpStatus != 400) ||
            error.mentionsThoughtSignature ||
            error.mentionsTools ||
            error.isInvalidKey
        ) {
            return false
        }
        val body = error.body.lowercase()
        if (SITE_FREE_LANE_FAULT_MARKERS.any { body.contains(it) }) {
            return false
        }
        val trimmed = body.trimStart()
        // An HTML error page is an edge/proxy page, never an
        // OpenAI-compat upstream lane's JSON error.
        if (trimmed.startsWith("<!doctype") ||
            trimmed.startsWith("<html")
        ) {
            return true
        }
        return SITE_FREE_PROXY_MARKERS.any { body.contains(it) }
    }
    private fun modelParkId(providerId: String, model: String) =
        "model:$providerId:$model"
    private fun providerParkId(providerId: String) = "provider:$providerId"
    private fun quotaParkId(stateId: String, providerId: String, model: String) =
        "quota:$stateId:$providerId:$model"

    companion object {
        // read_skill/list_skills are NOT private: bundled public
        // playbooks shipped in the APK. Listing them here deferred
        // the only native-tool free lane on every turn that merely
        // offered skill loading.
        private val PRIVATE_TOOL_NAMES = setOf(
            "read_file", "write_file", "append_file", "edit_file",
            "list_files",
            "search_files", "delete_file", "delegate_slices",
        )
        private const val RPM_PER_KEY = 15
        private const val LANE_5XX_PARK_MS = 30_000L
        // Site proxy 404/400 provider park: long enough to stop
        // the 23-lane walk and the next turn's, short enough that
        // a redeployed endpoint is retried within a minute.
        private const val PROXY_FAULT_PARK_MS = 60_000L
        private const val MODEL_FAULT_PARK_MS = 60 * 60_000L
        private const val KEYLESS_AUTH_PARK_MS = 15 * 60_000L
        private const val KEYLESS_429_MIN_MS = 5 * 60_000L
        // Site-free provider park (401/429-busy/503): honour
        // Retry-After; defaults stay short because sign-in,
        // pairing registration or a busy slot can clear at any
        // moment, and direct lanes serve meanwhile.
        private const val SITE_FREE_PROVIDER_PARK_MIN_MS = 5_000L
        private const val SITE_FREE_AUTH_PARK_MS = 60_000L
        private const val SITE_FREE_BUSY_PARK_MS = 30_000L
        private const val SITE_FREE_LANE_429_PARK_MS = 30_000L
        // Post-walk exhaustion codes (freeProviders.ts
        // FreeChatCompletionError): sent only after the server
        // walked every eligible lane. FREE_TIER_* is matched by
        // prefix in isSiteFreeProviderFault.
        private val SITE_FREE_EXHAUSTION_CODES = setOf(
            "rate_limit_exceeded", "upstream_error",
            "upstream_bad_request",
        )
        private val SITE_FREE_BUSY_MARKERS = listOf(
            "busy", "concurrent", "concurrency", "queue full",
            "in flight", "in-flight",
        )
        private const val KEYLESS_429_MAX_MS = 60 * 60_000L
        private const val MAX_RETRY_AFTER_MS = 60 * 60_000L
        private const val DISCOVERY_OK_CACHE_MS = 60 * 60_000L
        private const val DISCOVERY_FAIL_CACHE_MS = 5 * 60_000L
        private const val MAX_TRANSPORT_PROVIDERS = 3
        private const val CODING_TOTAL_DEADLINE_MS = 600_000L
        private const val DEFAULT_TOTAL_DEADLINE_MS = 180_000L
        private const val DEFAULT_IDLE_DEADLINE_MS = 180_000L
        // Audit B4 hard bounds on caller-supplied retry budgets.
        private const val MAX_ATTEMPTS = 120
        private const val MAX_TOTAL_DEADLINE_MS = CODING_TOTAL_DEADLINE_MS
        private const val MAX_IDLE_DEADLINE_MS = DEFAULT_IDLE_DEADLINE_MS
        private const val MIN_RETRY_REMAINING_MS = 1_000L
        private const val DISCOVERY_TIMEOUT_MS = 8_000L
        private const val MIN_DISCOVERY_REMAINING_MS = 1_000L
        private const val MAX_COOLDOWN_JSON_CHARS = 1_048_576
        // Statuses that may be key-shaped: try the next key.
        private val KEY_SHAPED_STATUSES = setOf(401, 403)
        // Gemini 403 body markers (lowercase substring match).
        private val GEMINI_MODEL_403_MARKERS = listOf(
            "permission denied for model",
            "does not have access to model",
            "access to model",
            "model is not available",
            "model not available",
            "not available for your project",
            "not available for your account",
            "not available in your region",
            "unsupported model",
            "model not supported",
            "not supported for this model",
            "denied access to model",
        )
        private val GEMINI_DENIAL_MARKERS = listOf(
            "permission denied", "denied", "not available",
            "unsupported", "does not have access", "no access",
        )
        private val GEMINI_KEY_403_MARKERS = listOf(
            "api key", "leaked", "project",
            "generative language api", "has not been used",
            "billing", "service disabled", "api has not been",
        )
        // Site-free proxy-fault body markers (lowercase substring
        // match): the body must name the proxy route/endpoint
        // itself. "api route not found" is the site's own unknown
        // /api/* 404; "/api/free" is the proxy path echoed back
        // (e.g. Express "Cannot POST /api/free/...").
        private val SITE_FREE_PROXY_MARKERS = listOf(
            "api route not found", "route not found", "no route",
            "unknown route", "endpoint not found",
            "unknown endpoint", "no such endpoint",
            "path not found", "unknown path", "/api/free",
            "site proxy", "free proxy", "proxy endpoint",
            "proxy route", "proxy not configured",
            "proxy is not configured", "proxy disabled",
            "proxy unavailable",
        )
        // Upstream lane-fault markers that veto the proxy park:
        // model-shaped, invalid-shaped, and context-length
        // 400/404s fall through to the next free:<lane> instead
        // of parking all 23 behind the provider.
        private val SITE_FREE_LANE_FAULT_MARKERS = listOf(
            "model", "deployment", "no endpoints found for",
            "invalid", "malformed", "unsupported", "parameter",
            "context", "too many tokens", "token limit",
            "max_tokens", "maximum tokens", "prompt too long",
            "input too long", "message too long",
        )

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
