package com.farid.websitebuilder.health

import android.content.Context
import com.farid.websitebuilder.auth.siteFreeAwareClient
import com.farid.websitebuilder.core.App
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.keys.KeyLimitKind
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStore
import com.farid.websitebuilder.keys.KeyTester
import com.farid.websitebuilder.keys.MaskedKey
import com.farid.websitebuilder.net.ApiException
import com.farid.websitebuilder.net.Http
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.ProviderConfig
import com.farid.websitebuilder.net.Providers
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * Self API-check: probes every own key and every keyless free lane with
 * the cheapest authenticated call available — a models list, never a
 * chat completion — and records a classified verdict per key/lane.
 *
 * Rate-limit respect:
 *  - strictly sequential, staggered ([staggerMs] between probes, longer
 *    before keyless lanes whose per-IP budgets are shared);
 *  - `Http.discovery` bounds each probe to ~8 s (via
 *    [OpenAiCompatClient.listModels]);
 *  - keyless lanes are probed FIRST (their verdicts feed auto-skip, so
 *    a slow key sweep must never starve them), then at most
 *    [maxKeysPerRun] keys, oldest-checked first, so a 200-key pool
 *    rotates through periodic runs instead of stampeding providers;
 *  - a hard run deadline ([runBudgetMs]) stops starting new probes, so
 *    a run always finishes well inside WorkManager's ~10 min limit
 *    (worst case at defaults: 4 lanes + 40 keys, ~6.2 min);
 *  - one run at a time process-wide: an overlapping call (worker +
 *    manual UI check) returns the stored snapshot immediately with
 *    `alreadyRunning` instead of double-probing every key/lane;
 *  - known-dead disabled keys are re-probed at most daily, keys inside
 *    a quota/forbidden park window are not re-probed until it lapses,
 *    and manually disabled keys sort behind enabled ones. A normal
 *    run reserves a quarter of its key slots for dead-due keys
 *    ([selectHealthKeysForRun]), so ≥40 enabled keys cannot starve
 *    the daily dead recheck forever. A manual
 *    `force` check overrides all three, probes keys before lanes, and
 *    interleaves dead/enabled/disabled bands (see [orderHealthKeys])
 *    so neither the dead band nor the lanes can starve the enabled
 *    keys the user actually relies on before the run deadline (L-1).
 *
 * Side effects on the key pool are deliberately narrow — only definitive
 * signals are fed back, mirroring the Keys screen's manual test:
 *  - DEAD_401 → `KeyPool.recordFailure(401)` (disables the key);
 *  - QUOTA_429 → `KeyPool.recordFailure(429, retryAfter, snippet,
 *    explicitDaily = daily)` (parks per-minute or to Pacific
 *    midnight, exactly like a real call). The strict classifier's
 *    verdict is passed explicitly and wins outright in the pool, so
 *    the classifier must never call a per-minute 429 daily (H-1:
 *    "quota exceeded for metric" is not a daily marker);
 *  - FORBIDDEN_403 → `KeyPool.recordFailure(403, errorText = snippet)`
 *    (15 min pool park, same as a real call; a leaked/blocked-key
 *    403 disables the key in the pool and in the snapshot);
 *  - every probe that reached the provider is charged to today's
 *    key budget via `KeyPool.recordProbe` — transport failures that
 *    never reached it are not (H-2, see [shouldRecordProbe]);
 *  - OK with OpenRouter `limit_remaining <= 0` → treated as QUOTA_429
 *    (parked 1 h): the key answers but cannot spend;
 *  - OK on a key this system previously found DEAD or leaked-403
 *    disabled → revived via
 *    `recordTestSuccess`. A key the user disabled manually (never found
 *    dead here) is reported but NOT revived, and an OK probe never
 *    clears a quota park (models list ≠ generation quota; see
 *    [HealthStatus] docs).
 * Transient verdicts (5xx/timeout/network) never park a key — real
 * calls through the Router remain the authority there. Lanes have no
 * pool; their verdicts feed [HealthGate] auto-skip instead.
 *
 * Nothing here logs. Key values are read from [KeyStore] only to build
 * the Authorization header inside the probe and are never stored on a
 * [HealthEntry], shown, or put in an exception message. Provider error
 * snippets are the client's already-scrubbed text, used in memory for
 * classification only.
 */

/** Raw probe outcome; classification happens in [HealthClassifier]. */
data class ProbeResult(
    val httpStatus: Int?,
    val modelCount: Int? = null,
    val retryAfterSec: Long? = null,
    /** Scrubbed provider error text, in-memory classification only. */
    val errorSnippet: String? = null,
    val timedOut: Boolean = false,
    val limitRemainingUsd: Double? = null,
    /** Status invented locally (malformed body): never reached provider. */
    val synthetic: Boolean = false,
)

/**
 * Whether a probe burns key budget (H-2): only a real HTTP response
 * proves the probe reached the provider. Transport failure/timeout
 * is `httpStatus == null` (never 0 — the old `!= 0` guard was dead
 * and charged every offline probe against today's budget), and the
 * synthetic malformed-body 502 is local, not a provider answer.
 */
internal fun shouldRecordProbe(result: ProbeResult): Boolean =
    result.httpStatus != null && !result.synthetic

/** Blocking probe; called on Dispatchers.IO. Injectable for tests. */
fun interface HealthProbe {
    fun probe(provider: ProviderConfig, apiKey: String?): ProbeResult
}

/**
 * Default probe: [OpenAiCompatClient.listModels], with two exceptions
 * for own keys:
 *  - OpenRouter's `/models` is public and returns 200 even for a dead
 *    key, so OpenRouter keys are probed against `GET /api/v1/auth/key`
 *    (401 = dead; also reports `limit_remaining`).
 *  - Gemini keys use the native `GET /v1beta/models?pageSize=1` with
 *    the `x-goog-api-key` header — the same endpoint the Keys screen's
 *    manual test uses — rather than the OpenAI-compat surface, so a
 *    compat-layer quirk can never false-disable a good key. A bad key
 *    comes back 400 API_KEY_INVALID, classified DEAD.
 * Keyless lanes always use the models list (AI Horde's public anon key
 * is added by the client). A lane whose models path 404s classifies
 * UNKNOWN and is never skipped on that alone. The site-free lane's
 * client comes from [siteFreeAwareClient] (pairing header preferred,
 * Firebase Bearer fallback): probing `GET /api/free/models`
 * unauthenticated read the proxy's auth 401 as DEAD and
 * health-skipped all 23 server lanes for an hour behind direct
 * Kilo. Even authenticated, a site-free 401 is an auth verdict,
 * never a dead lane — see [healthLaneStatus].
 */
class DefaultHealthProbe(
    private val clientFor: (ProviderConfig) -> OpenAiCompatClient =
        { OpenAiCompatClient(it) },
) : HealthProbe {
    override fun probe(provider: ProviderConfig, apiKey: String?): ProbeResult {
        if (!apiKey.isNullOrBlank()) {
            try {
                when (provider.id) {
                    Providers.OPENROUTER.id ->
                        return probeOpenRouterAuthKey(apiKey)
                    Providers.GEMINI.id -> return probeGeminiNative(apiKey)
                }
            } catch (e: IllegalArgumentException) {
                // Illegal header/URL value: never left the phone.
                return ProbeResult(
                    httpStatus = 400,
                    errorSnippet = "malformed probe request",
                    synthetic = true,
                )
            }
        }
        return try {
            val models = clientFor(provider).listModels(apiKey)
            ProbeResult(httpStatus = 200, modelCount = models.size)
        } catch (e: ApiException) {
            ProbeResult(
                httpStatus = e.httpStatus,
                retryAfterSec = e.retryAfterSeconds,
                errorSnippet = e.body,
                timedOut = e.httpStatus == null && isTimeout(e.cause),
                // Local request-build failure (invalid models URL /
                // auth header) never reached the provider: charging
                // recordProbe burned every key's daily budget for a
                // phone-side bug (pass-5 L-1).
                synthetic = e.isLocalRequest || e.isLocalDeadline,
            )
        } catch (e: IOException) {
            ProbeResult(httpStatus = null, timedOut = isTimeout(e))
        } catch (e: IllegalArgumentException) {
            // Defence in depth: listModels now wraps a non-JSON 200 in
            // ApiException, but a malformed-body/URL IllegalArgument
            // from any probe path must classify as a lane/key failure,
            // never abort the whole health run.
            ProbeResult(
                httpStatus = 502,
                errorSnippet = "malformed probe response",
                synthetic = true,
            )
        }
    }

    private fun probeOpenRouterAuthKey(apiKey: String): ProbeResult {
        val request = Request.Builder()
            .url("https://openrouter.ai/api/v1/auth/key")
            .header("Authorization", "Bearer $apiKey")
            .header("X-Title", "Website Builder")
            .build()
        return httpProbe(request, apiKey) { body ->
            Json.parseOrNull(body)
                ?.get("data")?.get("limit_remaining")?.asDoubleOrNull()
        }
    }

    private fun probeGeminiNative(apiKey: String): ProbeResult {
        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1")
            .header("x-goog-api-key", apiKey)
            .build()
        // pageSize=1: success proves the key; model count is meaningless.
        return httpProbe(request, apiKey) { null }
    }

    /** Shared GET probe; [limitRemaining] parses a 2xx body, if relevant. */
    private fun httpProbe(
        request: Request,
        apiKey: String,
        limitRemaining: (String) -> Double?,
    ): ProbeResult = try {
        Http.discovery.newCall(request).execute().use { response ->
            // Bounded read: a provider/proxy error page can be
            // megabytes, and only a 500-char snippet (or the small
            // auth/key balance) is ever used. peekBody caps the
            // bytes pulled into memory on a 512 MB phone.
            val body = runCatching {
                response.peekBody(64 * 1024).string()
            }.getOrDefault("")
            if (!response.isSuccessful) {
                // Body is never stored/shown; only marker-classified,
                // with the sent key scrubbed out first.
                ProbeResult(
                    httpStatus = response.code,
                    // Delta-seconds AND HTTP-date forms (the Keys
                    // tester already parses both): a date-form
                    // header read as null parked a daily-quota key
                    // for minutes instead of to Pacific midnight.
                    retryAfterSec = KeyTester.parseRetryAfterSec(
                        response.header("Retry-After"),
                        System.currentTimeMillis(),
                    ),
                    errorSnippet = body.replace(apiKey, "***").take(500),
                )
            } else {
                ProbeResult(
                    httpStatus = response.code,
                    limitRemainingUsd = limitRemaining(body),
                )
            }
        }
    } catch (e: IOException) {
        ProbeResult(httpStatus = null, timedOut = isTimeout(e))
    } catch (e: IllegalArgumentException) {
        ProbeResult(
            httpStatus = 400,
            errorSnippet = "malformed probe request",
            synthetic = true,
        )
    }

    private fun isTimeout(e: Throwable?): Boolean {
        var cause = e
        while (cause != null) {
            if (cause is SocketTimeoutException) return true
            // OkHttp call-timeout surfaces as InterruptedIOException with
            // a "timeout" message rather than SocketTimeoutException.
            if (cause is java.io.InterruptedIOException &&
                cause.message?.contains("timeout", ignoreCase = true) == true
            ) {
                return true
            }
            cause = cause.cause
        }
        return false
    }
}

/** Progress + outcome of one run, for the UI. Counts only, no secrets. */
data class HealthRunResult(
    val snapshot: HealthSnapshot,
    /** Probes actually sent this run. */
    val probed: Int,
    /** Eligible own keys deferred by the per-run cap / deadline. */
    val deferredKeys: Int,
    /** Keys skipped by throttle (dead-fresh / parked), not probed (L-1). */
    val skippedKeys: Int = 0,
    val cancelled: Boolean = false,
    /** Run stopped early (deadline): snapshot keeps its old freshness. */
    val partial: Boolean = false,
    /** Another run was already in flight; nothing was probed. */
    val alreadyRunning: Boolean = false,
)

class ApiHealthChecker(
    context: Context,
    private val keyStore: KeyStore = KeyStore(context.applicationContext),
    private val keyPool: KeyPool = KeyPool(context.applicationContext, keyStore),
    private val healthStore: HealthStore = HealthStore(context.applicationContext),
    private val probe: HealthProbe = DefaultHealthProbe { provider ->
        // Same auth as Router sends (pairing, else Bearer
        // fallback), on the short discovery stack both ways:
        // listModels runs on discoveryHttp.
        siteFreeAwareClient(
            context, provider, Http.discovery, Http.discovery,
        )
    },
    private val clock: () -> Long = System::currentTimeMillis,
    private val staggerMs: Long = DEFAULT_STAGGER_MS,
    private val laneStaggerMs: Long = DEFAULT_LANE_STAGGER_MS,
    private val maxKeysPerRun: Int = DEFAULT_MAX_KEYS_PER_RUN,
    private val runBudgetMs: Long = DEFAULT_RUN_BUDGET_MS,
) {

    /**
     * Check keyless lanes first, then own keys (oldest-checked first,
     * capped), merge into the stored snapshot and persist it — including
     * partial progress if cancelled or the run deadline hits, since
     * every entry carries its own timestamp. Only a completed full
     * sweep refreshes `checkedAtMs` (coverage); any run that probed
     * something stamps `lastRunAtMs`, which drives UI freshness — a
     * cap-deferred run over a 300-key pool is a real check, not
     * "never checked", and must not re-fire on every dialog open
     * (M-3). [force] is the manual-check override: dead,
     * parked and disabled keys are probed too and the per-run cap is
     * lifted (the deadline still applies). [onProgress] fires on the
     * caller's dispatcher after each probe with (done, totalPlanned,
     * entry). Overlapping calls never double-probe: the second returns
     * at once with `alreadyRunning = true`.
     */
    suspend fun checkAll(
        includeKeys: Boolean = true,
        includeLanes: Boolean = true,
        force: Boolean = false,
        onProgress: (done: Int, total: Int, entry: HealthEntry) -> Unit = { _, _, _ -> },
    ): HealthRunResult {
        if (!runMutex.tryLock()) {
            return HealthRunResult(
                snapshot = healthStore.load(),
                probed = 0,
                deferredKeys = 0,
                alreadyRunning = true,
            )
        }
        try {
            return checkAllLocked(includeKeys, includeLanes, force, onProgress)
        } finally {
            runMutex.unlock()
        }
    }

    private suspend fun checkAllLocked(
        includeKeys: Boolean,
        includeLanes: Boolean,
        force: Boolean,
        onProgress: (done: Int, total: Int, entry: HealthEntry) -> Unit,
    ): HealthRunResult {
        val runStartedMs = clock()
        val deadlineMs = if (runBudgetMs > 0L) {
            runStartedMs + runBudgetMs
        } else {
            Long.MAX_VALUE
        }
        // Load failure (decrypt throw / undecodable row) is not
        // "no previous snapshot": merging from empty and saving
        // would overwrite the stored verdicts/throttles with
        // this partial run. Probe anyway (pool verdicts still
        // land, the gate still updates in memory) but do not
        // persist the merged snapshot over the stored one.
        val loadedPrevious = healthStore.loadOrNull()
        val loadFailed = loadedPrevious == null
        val previous = loadedPrevious ?: HealthSnapshot()
        val merged = previous.entries.associateBy { it.id }.toMutableMap()

        val keys = if (includeKeys) keyStore.listMasked() else emptyList()
        // Custom keys have no probe endpoint, and Jina AI keys are
        // not model keys (optional web-reader key; the reader answers
        // keyless, so a probe would prove nothing): record both
        // without spending a probe slot, cap count or deadline budget.
        val (uncheckableKeys, probeableKeys) = keys.partition {
            it.provider == KeyProvider.CUSTOM ||
                it.provider == KeyProvider.JINA
        }
        for (key in uncheckableKeys) {
            merged[key.id] = HealthEntry(
                id = key.id,
                kind = HealthKind.KEY,
                providerId = key.provider.id,
                providerName = key.provider.displayName,
                maskedLabel = key.masked,
                group = key.group,
                status = HealthStatus.UNCHECKABLE,
                disabled = key.disabled,
                checkedAtMs = clock(),
            )
        }
        // Keys the POOL currently parks (a real call hit RPD/RPM/
        // 403) are not re-probed on a normal run either: the
        // health snapshot alone misses parks set by real calls
        // since the last check (its last verdict may be OK), so
        // every 6 h run burned a probe — charged to the key's
        // daily budget — on keys rotation already withholds, and
        // an OK models probe proved nothing about the quota that
        // parked them. DISABLED verdicts have no park expiry and
        // keep their daily dead-recheck below. Force overrides.
        val poolParkedIds: Set<String> = if (force || !includeKeys) {
            emptySet()
        } else {
            runCatching {
                keyPool.statuses()
                    .filter {
                        it.isParked(runStartedMs) &&
                            it.limitKind != KeyLimitKind.DISABLED
                    }
                    .map { it.key.id }
                    .toSet()
            }.getOrDefault(emptySet())
        }
        val eligibleKeys = probeableKeys.filter { key ->
            if (force) {
                true
            } else if (key.id in poolParkedIds) {
                false
            } else {
                val prev = previous.entry(key.id)
                // Leaked/blocked 403 disables in the pool too: same
                // at-most-daily re-probe throttle as DEAD_401 (L-5).
                val deadFresh = key.disabled &&
                    (prev?.status == HealthStatus.DEAD_401 ||
                        (prev?.status == HealthStatus.FORBIDDEN_403 &&
                            prev.disabled)) &&
                    runStartedMs - prev.checkedAtMs < DEAD_RECHECK_MS
                val parked = prev != null && prev.isSkipped(runStartedMs) &&
                    (prev.status == HealthStatus.QUOTA_429 ||
                        prev.status == HealthStatus.FORBIDDEN_403)
                !deadFresh && !parked
            }
        }
        val keysToProbe = selectHealthKeysForRun(
            eligibleKeys, previous, force, maxKeysPerRun,
        )
        val lanes = if (includeLanes) Providers.keylessLanes else emptyList()
        val total = lanes.size + keysToProbe.size

        var done = 0
        var probedKeys = 0
        var successfulKeys = 0
        var successfulLanes = 0
        var partial = false
        fun earnsLastRunStamp(): Boolean = healthRunEarnsLastRunStamp(
            includeKeys = includeKeys,
            includeLanes = includeLanes,
            successfulKeys = successfulKeys,
            successfulLanes = successfulLanes,
            keysPlanned = keysToProbe.size,
            previousHasKeys = previous.entries.any {
                it.kind == HealthKind.KEY
            },
        )
        // Pass-5 M-4: one item's local failure (decrypt error, pool
        // throw, probe bug) must NOT overwrite the previous verdict
        // with fresh UNKNOWN — that erased DEAD/leaked throttles and
        // lane skip windows and stamped the item fresh. Keep the
        // previous entry; UNKNOWN (unstamped) only with no previous.
        // The run continues; progress saves on every exit path.
        suspend fun probeLane(lane: ProviderConfig): Boolean {
            currentCoroutineContext().ensureActive()
            if (clock() >= deadlineMs) return false
            if (done > 0) delay(laneStaggerMs)
            val entry = try {
                checkLane(lane)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                healthEntryAfterLocalFailure(
                    previous.entry(HealthEntry.laneId(lane.id)),
                    HealthEntry(
                        id = HealthEntry.laneId(lane.id),
                        kind = HealthKind.LANE,
                        providerId = lane.id,
                        providerName = lane.displayName,
                        maskedLabel = lane.displayName,
                        status = HealthStatus.UNKNOWN,
                    ),
                )
            }
            merged[entry.id] = entry
            if (entry.checkedAtMs >= runStartedMs) successfulLanes++
            done++
            runCatching { onProgress(done, total, entry) }
            return true
        }
        suspend fun probeKey(key: MaskedKey): Boolean {
            currentCoroutineContext().ensureActive()
            if (clock() >= deadlineMs) return false
            if (done > 0) delay(staggerMs)
            val entry = try {
                checkKey(key, previous.entry(key.id))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                healthEntryAfterLocalFailure(
                    previous.entry(key.id),
                    HealthEntry(
                        id = key.id,
                        kind = HealthKind.KEY,
                        providerId = key.provider.id,
                        providerName = key.provider.displayName,
                        maskedLabel = key.masked,
                        group = key.group,
                        status = HealthStatus.UNKNOWN,
                        disabled = key.disabled,
                    ),
                )
            }
            merged[entry.id] = entry
            if (entry.checkedAtMs >= runStartedMs) successfulKeys++
            done++
            probedKeys++
            runCatching { onProgress(done, total, entry) }
            return true
        }
        try {
            // Normal runs: lanes first (auto-skip verdicts must not be
            // starved by a slow key sweep). Force (manual) runs probe
            // keys first: the user pressed the button for their keys,
            // and lanes-first + dead-band-first could burn the whole
            // deadline before an enabled key was reached (L-1).
            if (force) {
                for (key in keysToProbe) {
                    if (!probeKey(key)) { partial = true; break }
                }
                if (!partial) {
                    for (lane in lanes) {
                        if (!probeLane(lane)) { partial = true; break }
                    }
                }
            } else {
                for (lane in lanes) {
                    if (!probeLane(lane)) { partial = true; break }
                }
                if (!partial) {
                    for (key in keysToProbe) {
                        if (!probeKey(key)) { partial = true; break }
                    }
                }
            }
        } catch (e: CancellationException) {
            // Persist partial progress, then honour the cancellation.
            saveMerged(
                merged, previous.checkedAtMs,
                lastRunAtMs = if (earnsLastRunStamp()) runStartedMs
                else previous.lastRunAtMs,
                currentKeys = keys, keysIncluded = includeKeys,
                persist = !loadFailed,
            )
            throw e
        } catch (e: Exception) {
            // Non-cancellation abort: keep what was probed (pool side
            // effects already applied) instead of discarding it and
            // re-probing from scratch on the worker retry (L-2).
            runCatching {
                saveMerged(
                    merged, previous.checkedAtMs,
                    lastRunAtMs = if (earnsLastRunStamp()) runStartedMs
                    else previous.lastRunAtMs,
                    currentKeys = keys, keysIncluded = includeKeys,
                    persist = !loadFailed,
                )
            }
            throw e
        }
        val completed = !partial && done == total
        // Keys the per-run cap deferred: probing 40 of 300 planned
        // keys is not a full sweep, however cleanly it finished.
        val capDeferredKeys = (eligibleKeys.size - keysToProbe.size)
            .coerceAtLeast(0)
        // Only a completed full sweep earns fresh checkedAtMs; a
        // lanes-only, partial or cap-deferred run must not mask stale
        // key verdicts (rotation still advances coverage each run).
        val checkedAtMs = if (healthRunEarnsFreshStamp(
                completed = completed,
                includeKeys = includeKeys,
                includeLanes = includeLanes,
                capDeferredKeys = capDeferredKeys,
            )
        ) {
            runStartedMs
        } else {
            previous.checkedAtMs
        }
        // M-3 + pass-5 L-2: a run that actually probed keys (cap/
        // deadline partial included) is the last run; a lanes-only
        // or deadline-before-keys run must not mask unprobed keys
        // as fresh for 6 h.
        val lastRunAtMs = if (earnsLastRunStamp()) runStartedMs
        else previous.lastRunAtMs
        val snapshot = saveMerged(
            merged, checkedAtMs, lastRunAtMs, keys, includeKeys,
            persist = !loadFailed,
        )
        return HealthRunResult(
            snapshot = snapshot,
            probed = done,
            deferredKeys = (eligibleKeys.size - probedKeys).coerceAtLeast(0),
            skippedKeys = (probeableKeys.size - eligibleKeys.size)
                .coerceAtLeast(0),
            partial = !completed,
        )
    }

    /**
     * Drop entries for keys/lanes that no longer exist, order keys by
     * provider then lanes by priority, persist + prime the gate.
     * When a section was excluded from this run its old entries are kept.
     */
    private fun saveMerged(
        merged: Map<String, HealthEntry>,
        checkedAtMs: Long,
        lastRunAtMs: Long,
        currentKeys: List<MaskedKey>,
        keysIncluded: Boolean,
        persist: Boolean = true,
    ): HealthSnapshot {
        val liveKeyIds = currentKeys.map { it.id }.toSet()
        val liveLaneIds = Providers.keylessLanes.map { HealthEntry.laneId(it.id) }.toSet()
        val kept = merged.values.filter { entry ->
            when (entry.kind) {
                // The key list is authoritative when keys were checked
                // (deleted keys drop out); a lanes-only run keeps old
                // key rows untouched for the next full run to prune.
                HealthKind.KEY -> !keysIncluded || entry.id in liveKeyIds
                HealthKind.LANE -> entry.id in liveLaneIds
            }
        }
        val ordered = kept.sortedWith(
            compareBy(
                { if (it.kind == HealthKind.KEY) 0 else 1 },
                { it.providerId },
                { it.maskedLabel },
            ),
        )
        val snapshot = HealthSnapshot(
            entries = ordered,
            checkedAtMs = checkedAtMs,
            lastRunAtMs = lastRunAtMs,
        )
        // persist=false on the load-failed path: gate-only, the
        // stored snapshot must not be overwritten (see
        // checkAllLocked).
        healthStore.save(snapshot, persist = persist)
        return snapshot
    }

    private suspend fun checkKey(key: MaskedKey, previous: HealthEntry?): HealthEntry {
        val base = HealthEntry(
            id = key.id,
            kind = HealthKind.KEY,
            providerId = key.provider.id,
            providerName = key.provider.displayName,
            maskedLabel = key.masked,
            group = key.group,
            disabled = key.disabled,
        )
        // Custom/Jina keys are partitioned out before probing
        // (recorded UNCHECKABLE in checkAllLocked); never reach here.
        val provider = Providers.byId(key.provider.id)
            ?: return base.copy(status = HealthStatus.UNCHECKABLE, checkedAtMs = clock())
        // Unreadable key value is a local failure (M-4): keep the
        // previous verdict instead of fresh UNKNOWN.
        val value = keyStore.keyValue(key.id)
            ?: return healthEntryAfterLocalFailure(
                previous,
                base.copy(status = HealthStatus.UNKNOWN),
            )

        val startedMs = clock()
        val result = withContext(Dispatchers.IO) { probe.probe(provider, value) }
        val now = clock()
        val probedStatus = HealthClassifier.classify(
            httpStatus = result.httpStatus,
            errorSnippet = result.errorSnippet,
            timedOut = result.timedOut,
            modelCount = result.modelCount,
        )
        // OpenRouter key that answers but cannot spend: quota, not OK.
        val limitExhausted = probedStatus == HealthStatus.OK &&
            (result.limitRemainingUsd?.let { it <= 0.0 } == true)
        val status = if (limitExhausted) {
            HealthStatus.QUOTA_429
        } else {
            probedStatus
        }
        val daily = !limitExhausted && HealthClassifier.isDailyQuota(
            result.httpStatus, result.retryAfterSec, result.errorSnippet,
        )
        val disabledAfter = applyKeyVerdict(
            key, previous, status, result, limitExhausted,
            probeStartedMs = startedMs,
        )
        return base.copy(
            status = status,
            httpStatus = result.httpStatus,
            latencyMs = (now - startedMs).coerceAtLeast(0),
            modelCount = result.modelCount,
            dailyQuota = daily,
            limitRemainingUsd = result.limitRemainingUsd,
            // Derived from the pool/store outcome, not the verdict
            // alone (pass-5 M-5): if recordFailure/recordTestSuccess
            // threw, the snapshot must not assert a disable/revive
            // the pool never applied.
            disabled = disabledAfter,
            checkedAtMs = now,
            skipUntilMs = if (
                HealthClassifier.isLeakedKey403(
                    result.httpStatus, result.errorSnippet,
                )
            ) {
                0L // disabled in the store is the mechanism, no window
            } else {
                HealthClassifier.skipUntilMs(
                    status,
                    HealthKind.KEY,
                    now,
                    if (limitExhausted) LIMIT_EXHAUSTED_PARK_SEC
                    else result.retryAfterSec,
                    daily,
                )
            },
        )
    }

    /**
     * Narrow pool feedback: only definitive verdicts (see class
     * docs). Returns the key's disabled state AFTER feedback,
     * re-read from the store when the verdict intended a
     * disable/revive (pass-5 M-5) — a swallowed pool failure must
     * not leave snapshot and pool disagreeing.
     */
    private fun applyKeyVerdict(
        key: MaskedKey,
        previous: HealthEntry?,
        status: HealthStatus,
        result: ProbeResult,
        limitExhausted: Boolean = false,
        probeStartedMs: Long = 0L,
    ): Boolean {
        if (shouldRecordProbe(result)) {
            runCatching { keyPool.recordProbe(key.id) }
        }
        val leaked = HealthClassifier.isLeakedKey403(
            result.httpStatus, result.errorSnippet,
        )
        val intendedDisabled: Boolean? = when {
            status == HealthStatus.DEAD_401 || leaked -> true
            status == HealthStatus.OK &&
                shouldReviveHealthKey(key.disabled, previous) -> false
            else -> null
        }
        // Pool feedback failures must not abort the run or discard
        // the entry (L-2): the verdict is still recorded, but the
        // disabled flag below follows what actually landed.
        val feedback = when (status) {
            HealthStatus.DEAD_401 -> runCatching {
                keyPool.recordFailure(
                    key.id, httpCode = 401,
                    callStartedMs = probeStartedMs,
                )
            }

            HealthStatus.QUOTA_429 -> if (limitExhausted) {
                runCatching { keyPool.recordFailure(
                    key.id,
                    httpCode = 429,
                    retryAfterSec = LIMIT_EXHAUSTED_PARK_SEC,
                    callStartedMs = probeStartedMs,
                ) }
            } else {
                val daily = HealthClassifier.isDailyQuota(
                    result.httpStatus, result.retryAfterSec, result.errorSnippet,
                )
                runCatching { keyPool.recordFailure(
                    key.id,
                    httpCode = 429,
                    retryAfterSec = result.retryAfterSec,
                    errorText = result.errorSnippet,
                    explicitDaily = daily,
                    callStartedMs = probeStartedMs,
                ) }
            }

            HealthStatus.FORBIDDEN_403 ->
                runCatching {
                    keyPool.recordFailure(
                        key.id, httpCode = 403,
                        errorText = result.errorSnippet,
                        callStartedMs = probeStartedMs,
                    )
                }

            HealthStatus.OK -> {
                // Revive only a key this system itself disabled
                // (DEAD or leaked-403, M-5); a manually disabled key
                // stays disabled until the user re-enables it.
                if (shouldReviveHealthKey(key.disabled, previous)) {
                    runCatching {
                        val revived = keyPool.recordTestSuccess(
                            key.id,
                            callStartedMs = probeStartedMs,
                        )
                        // Pass-5 M4: health revive must not clear
                        // Router quota parks (daily park preserved
                        // by recordTestSuccess).
                        App.clearRouterKeyDisabledOnly(key.id)
                        revived
                    }
                } else {
                    Result.success(true)
                }
            }

            else -> Result.success(true)
        }
        if (intendedDisabled == null) return key.disabled
        val storeDisabled = runCatching {
            keyStore.listMasked()
                .firstOrNull { it.id == key.id }?.disabled
        }.getOrNull()
        return healthDisabledAfterVerdict(
            intendedDisabled = intendedDisabled,
            // recordFailure/recordTestSuccess report commit
            // failure as `false`, not a throw: counting that as
            // success asserted a disable/revive the pool never
            // landed whenever the store re-read was unavailable
            // (e.g. scope-blocked listMasked reads empty).
            feedbackSucceeded = feedback.isSuccess &&
                feedback.getOrNull() != false,
            storeDisabledAfter = storeDisabled,
            disabledBefore = key.disabled,
        )
    }

    private suspend fun checkLane(provider: ProviderConfig): HealthEntry {
        val startedMs = clock()
        val result = withContext(Dispatchers.IO) { probe.probe(provider, null) }
        val now = clock()
        val status = healthLaneStatus(
            isSiteFree = provider.id == Providers.SITE_FREE.id,
            classified = HealthClassifier.classify(
                httpStatus = result.httpStatus,
                errorSnippet = result.errorSnippet,
                timedOut = result.timedOut,
                modelCount = result.modelCount,
            ),
        )
        val daily = HealthClassifier.isDailyQuota(
            result.httpStatus, result.retryAfterSec, result.errorSnippet,
        )
        return HealthEntry(
            id = HealthEntry.laneId(provider.id),
            kind = HealthKind.LANE,
            providerId = provider.id,
            providerName = provider.displayName,
            maskedLabel = provider.displayName,
            status = status,
            httpStatus = result.httpStatus,
            latencyMs = (now - startedMs).coerceAtLeast(0),
            modelCount = result.modelCount,
            dailyQuota = daily,
            checkedAtMs = now,
            skipUntilMs = HealthClassifier.skipUntilMs(
                status, HealthKind.LANE, now, result.retryAfterSec, daily,
            ),
        )
    }

    companion object {
        const val DEFAULT_STAGGER_MS = 350L
        const val DEFAULT_LANE_STAGGER_MS = 1_000L

        // 40 keys x (8 s probe + 0.35 s stagger) + 4 lanes x 9 s
        // is ~6.2 min worst case, inside WorkManager's ~10 min limit.
        const val DEFAULT_MAX_KEYS_PER_RUN = 40

        /** Stop starting new probes after this long, whatever the cap. */
        const val DEFAULT_RUN_BUDGET_MS = 8 * 60_000L

        /** Known-dead disabled keys are re-probed at most this often. */
        const val DEAD_RECHECK_MS = 24 * 60 * 60_000L

        /** Park for an OpenRouter key with no spend left. */
        const val LIMIT_EXHAUSTED_PARK_SEC = 3_600L

        // Process-wide: worker, manual UI check and runNow each build
        // their own checker instance.
        private val runMutex = Mutex()

        /** A snapshot older than this is stale (matches the 6 h worker). */
        const val STALE_AFTER_MS = 6 * 60 * 60_000L

        /**
         * Stale for UI auto-check: based on the last RUN, not the
         * last full sweep — a cap-deferred run over a large pool
         * probed 40 keys minutes ago and must not re-fire on every
         * dialog open just because coverage is incomplete (M-3).
         * Falls back to the full-sweep stamp for old snapshots.
         */
        fun isStale(snapshot: HealthSnapshot, nowMs: Long): Boolean {
            val last = maxOf(snapshot.lastRunAtMs, snapshot.checkedAtMs)
            // A future stamp (clock moved back) must not read fresh
            // indefinitely (pass-5 L-2): re-check once and restamp.
            return last == 0L || last > nowMs ||
                nowMs - last > STALE_AFTER_MS
        }
    }
}

/** Eligible keys split into bands, oldest-checked first in each. */
private data class HealthKeyBands(
    val enabled: List<MaskedKey>,
    val disabled: List<MaskedKey>,
    val dead: List<MaskedKey>,
)

private fun healthKeyBands(
    keys: List<MaskedKey>,
    previous: HealthSnapshot,
): HealthKeyBands {
    val oldestFirst = compareBy<MaskedKey>(
        { previous.entry(it.id)?.checkedAtMs ?: 0L },
        { it.provider.id },
        { it.addedAtMs },
    )
    fun isDead(key: MaskedKey): Boolean =
        previous.entry(key.id)?.status == HealthStatus.DEAD_401 ||
            (previous.entry(key.id)?.status == HealthStatus.FORBIDDEN_403 &&
                previous.entry(key.id)?.disabled == true)
    return HealthKeyBands(
        enabled = keys.filter { !isDead(it) && !it.disabled }
            .sortedWith(oldestFirst),
        disabled = keys.filter { !isDead(it) && it.disabled }
            .sortedWith(oldestFirst),
        dead = keys.filter { isDead(it) }.sortedWith(oldestFirst),
    )
}

/**
 * Probe order for eligible keys (pure, unit-tested). Normal runs:
 * enabled first, manually disabled next, dead-due last, oldest-checked
 * first inside each band — the cap rotates through live keys first
 * (see [selectHealthKeysForRun] for the dead-band slot reserve that
 * keeps that order from starving dead rechecks). A manual [force]
 * run interleaves the bands round-robin
 * (dead → enabled → disabled → dead …): dead/disabled keys are the
 * point of the manual run, but probing the whole dead band first
 * could burn the run deadline before reaching any enabled key the
 * user actually relies on (L-1).
 */
internal fun orderHealthKeys(
    keys: List<MaskedKey>,
    previous: HealthSnapshot,
    force: Boolean,
): List<MaskedKey> {
    val bands = healthKeyBands(keys, previous)
    if (!force) return bands.enabled + bands.disabled + bands.dead
    val ordered = listOf(bands.dead, bands.enabled, bands.disabled)
    val out = ArrayList<MaskedKey>(keys.size)
    var index = 0
    while (out.size < keys.size) {
        for (band in ordered) {
            if (index < band.size) out += band[index]
        }
        index++
    }
    return out
}

/**
 * Keys one run actually probes (pure, unit-tested). [force] lifts
 * the cap entirely (deadline still applies in the caller). A normal
 * run reserves a quarter of its [maxKeysPerRun] slots for the
 * dead-due band — 10 of the default 40, leaving 30 for
 * enabled/disabled — because plain band order + `take(cap)` meant
 * a pool with ≥40 enabled keys NEVER re-probed a dead key, however
 * long past its daily recheck it was, so a revived key stayed
 * disabled forever. Unused reserve flows back: fewer dead-due than
 * the reserve gives the slots to enabled/disabled, and fewer
 * enabled/disabled than their share lets dead-due fill the run.
 * Probe order inside the run stays enabled → disabled → dead.
 */
internal fun selectHealthKeysForRun(
    keys: List<MaskedKey>,
    previous: HealthSnapshot,
    force: Boolean,
    maxKeysPerRun: Int,
): List<MaskedKey> {
    if (force) return orderHealthKeys(keys, previous, force = true)
    val cap = maxKeysPerRun.coerceAtLeast(0)
    if (cap == 0) return emptyList()
    val bands = healthKeyBands(keys, previous)
    val nonDead = bands.enabled + bands.disabled
    // A 1-slot run goes to a live key; from 2 slots up the dead
    // band always gets at least one reserved slot.
    val reserve = if (cap >= 2) maxOf(1, cap / 4) else 0
    var deadCount = minOf(bands.dead.size, reserve)
    val nonDeadCount = minOf(nonDead.size, cap - deadCount)
    deadCount = minOf(bands.dead.size, cap - nonDeadCount)
    return nonDead.take(nonDeadCount) + bands.dead.take(deadCount)
}

/**
 * Whether a finished run may stamp the full-sweep `checkedAtMs`
 * (pure, unit-tested). Only a completed sweep of BOTH sections with
 * no cap-deferred keys earns it; anything else keeps the previous
 * coverage stamp. UI freshness uses `lastRunAtMs` instead (M-3), so
 * this no longer makes large pools permanently "stale".
 */
internal fun healthRunEarnsFreshStamp(
    completed: Boolean,
    includeKeys: Boolean,
    includeLanes: Boolean,
    capDeferredKeys: Int,
): Boolean = completed && includeKeys && includeLanes && capDeferredKeys == 0

/**
 * Entry after a per-item LOCAL failure (pass-5 M-4, pure): keep
 * the previous verdict untouched (status, stamps, skip window);
 * only with no previous verdict record the fallback, unstamped
 * so rotation retries it soon instead of treating it as fresh.
 */
internal fun healthEntryAfterLocalFailure(
    previous: HealthEntry?,
    fallback: HealthEntry,
): HealthEntry = previous ?: fallback.copy(
    status = HealthStatus.UNKNOWN,
    checkedAtMs = 0L,
    skipUntilMs = 0L,
)

/**
 * Whether an OK probe revives a disabled key (pass-5 M-5, pure):
 * only when this system disabled it — DEAD verdict, or a
 * leaked/blocked-403 verdict recorded disabled. A manually
 * disabled key (no such verdict) is never auto-revived.
 */
internal fun shouldReviveHealthKey(
    keyDisabled: Boolean,
    previous: HealthEntry?,
): Boolean = keyDisabled && (
    previous?.status == HealthStatus.DEAD_401 ||
        (previous?.status == HealthStatus.FORBIDDEN_403 &&
            previous.disabled)
    )

/**
 * Snapshot `disabled` after pool feedback (pass-5 M-5, pure):
 * the store re-read wins; without it, the intended state only
 * when feedback actually succeeded, else the prior state.
 */
internal fun healthDisabledAfterVerdict(
    intendedDisabled: Boolean,
    feedbackSucceeded: Boolean,
    storeDisabledAfter: Boolean?,
    disabledBefore: Boolean,
): Boolean = storeDisabledAfter
    ?: if (feedbackSucceeded) intendedDisabled else disabledBefore

/**
 * Whether a run may stamp `lastRunAtMs` (pass-5 L-2, pure). The
 * single stamp drives key auto-check freshness, so it is earned
 * only by actually probing keys when keys were planned — a
 * lanes-only / deadline-before-keys / all-local-failure run must
 * not mask unprobed keys for 6 h. With no keys planned (none, or
 * all throttled/parked) a lane probe earns it; a lanes-only run
 * over a snapshot that has key verdicts never does.
 */
internal fun healthRunEarnsLastRunStamp(
    includeKeys: Boolean,
    includeLanes: Boolean,
    successfulKeys: Int,
    successfulLanes: Int,
    keysPlanned: Int,
    previousHasKeys: Boolean,
): Boolean = when {
    includeKeys && keysPlanned > 0 -> successfulKeys > 0
    includeKeys && includeLanes -> successfulLanes > 0
    includeKeys -> false
    else -> successfulLanes > 0 && !previousHasKeys
}

/**
 * Lane verdict after the site-free auth correction (pure,
 * unit-tested): a 401 from the site `/api/free` proxy means
 * "no/invalid pairing or token" — an AUTH state, not a dead
 * lane. It must never classify DEAD_401: that carried a 1 h
 * health-skip which deferred all 23 server lanes behind direct
 * Kilo even though the lanes themselves were healthy (the
 * original bug: the probe was unauthenticated, so it 401'd on
 * every run). UNKNOWN carries no skip window; the Router's own
 * short provider-scoped auth park on real calls remains the
 * authority for a genuinely revoked credential. Other lanes
 * and other statuses pass through unchanged.
 */
internal fun healthLaneStatus(
    isSiteFree: Boolean,
    classified: HealthStatus,
): HealthStatus =
    if (isSiteFree && classified == HealthStatus.DEAD_401) {
        HealthStatus.UNKNOWN
    } else {
        classified
    }
