package com.farid.websitebuilder.health

import android.content.Context
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStore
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
 *  - at most [maxKeysPerRun] keys per run, oldest-checked first, so a
 *    200-key pool rotates through periodic runs instead of stampeding
 *    providers (each key is a separate project/account, so one models
 *    call per key is well inside per-key limits; the cap is about total
 *    run time and politeness, and the UI reports how many were deferred).
 *
 * Side effects on the key pool are deliberately narrow — only definitive
 * signals are fed back, mirroring the Keys screen's manual test:
 *  - DEAD_401 → `KeyPool.recordFailure(401)` (disables the key);
 *  - QUOTA_429 → `KeyPool.recordFailure(429, retryAfter, snippet)` (parks
 *    per-minute or to Pacific midnight, exactly like a real call);
 *  - OK on a key this system previously found DEAD → revived via
 *    `recordTestSuccess`. A key the user disabled manually (never found
 *    dead here) is reported but NOT revived, and an OK probe never
 *    clears a quota park (models list ≠ generation quota; see
 *    [HealthStatus] docs).
 * Transient verdicts (5xx/timeout/network/403) never park a key — real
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
)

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
 * UNKNOWN and is never skipped on that alone.
 */
object DefaultHealthProbe : HealthProbe {
    override fun probe(provider: ProviderConfig, apiKey: String?): ProbeResult {
        if (!apiKey.isNullOrBlank()) {
            when (provider.id) {
                Providers.OPENROUTER.id -> return probeOpenRouterAuthKey(apiKey)
                Providers.GEMINI.id -> return probeGeminiNative(apiKey)
            }
        }
        return try {
            val models = OpenAiCompatClient(provider).listModels(apiKey)
            ProbeResult(httpStatus = 200, modelCount = models.size)
        } catch (e: ApiException) {
            ProbeResult(
                httpStatus = e.httpStatus,
                retryAfterSec = e.retryAfterSeconds,
                errorSnippet = e.body,
                timedOut = e.httpStatus == null && isTimeout(e.cause),
            )
        } catch (e: IOException) {
            ProbeResult(httpStatus = null, timedOut = isTimeout(e))
        } catch (e: IllegalArgumentException) {
            // Defence in depth: listModels now wraps a non-JSON 200 in
            // ApiException, but a malformed-body/URL IllegalArgument
            // from any probe path must classify as a lane/key failure,
            // never abort the whole health run.
            ProbeResult(httpStatus = 502, errorSnippet = "malformed probe response")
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
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                // Body is never stored/shown; only marker-classified,
                // with the sent key scrubbed out first.
                ProbeResult(
                    httpStatus = response.code,
                    retryAfterSec = response.header("Retry-After")?.toLongOrNull(),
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
    /** Own keys deferred to a later run by the per-run cap. */
    val deferredKeys: Int,
    val cancelled: Boolean = false,
)

class ApiHealthChecker(
    context: Context,
    private val keyStore: KeyStore = KeyStore(context.applicationContext),
    private val keyPool: KeyPool = KeyPool(context.applicationContext, keyStore),
    private val healthStore: HealthStore = HealthStore(context.applicationContext),
    private val probe: HealthProbe = DefaultHealthProbe,
    private val clock: () -> Long = System::currentTimeMillis,
    private val staggerMs: Long = DEFAULT_STAGGER_MS,
    private val laneStaggerMs: Long = DEFAULT_LANE_STAGGER_MS,
    private val maxKeysPerRun: Int = DEFAULT_MAX_KEYS_PER_RUN,
) {

    /**
     * Check own keys (oldest-checked first, capped) then all keyless
     * lanes, merge into the stored snapshot and persist it — including
     * partial progress if cancelled, since every entry carries its own
     * timestamp. [onProgress] fires on the caller's dispatcher after
     * each probe with (done, totalPlanned, entry).
     */
    suspend fun checkAll(
        includeKeys: Boolean = true,
        includeLanes: Boolean = true,
        onProgress: (done: Int, total: Int, entry: HealthEntry) -> Unit = { _, _, _ -> },
    ): HealthRunResult {
        val runStartedMs = clock()
        val previous = healthStore.load()
        val merged = previous.entries.associateBy { it.id }.toMutableMap()

        val keys = if (includeKeys) keyStore.listMasked() else emptyList()
        val orderedKeys = keys.sortedWith(
            compareBy(
                { merged[it.id]?.checkedAtMs ?: 0L }, // never/oldest first
                { it.provider.id },
                { it.addedAtMs },
            ),
        )
        val keysToProbe = orderedKeys.take(maxKeysPerRun)
        val deferred = orderedKeys.size - keysToProbe.size
        val lanes = if (includeLanes) Providers.keylessLanes else emptyList()
        val total = keysToProbe.size + lanes.size

        var done = 0
        var cancelled = false
        try {
            for (key in keysToProbe) {
                currentCoroutineContext().ensureActive()
                if (done > 0) delay(staggerMs)
                val entry = checkKey(key, previous.entry(key.id))
                merged[entry.id] = entry
                done++
                onProgress(done, total, entry)
            }
            for (lane in lanes) {
                currentCoroutineContext().ensureActive()
                if (done > 0) delay(laneStaggerMs)
                val entry = checkLane(lane)
                merged[entry.id] = entry
                done++
                onProgress(done, total, entry)
            }
        } catch (e: CancellationException) {
            cancelled = true
            // Persist partial progress, then honour the cancellation.
            saveMerged(merged, runStartedMs, keys, includeKeys)
            throw e
        }
        val snapshot = saveMerged(merged, runStartedMs, keys, includeKeys)
        return HealthRunResult(
            snapshot = snapshot,
            probed = done,
            deferredKeys = deferred,
            cancelled = cancelled,
        )
    }

    /**
     * Drop entries for keys/lanes that no longer exist, order keys by
     * provider then lanes by priority, persist + prime the gate.
     * When a section was excluded from this run its old entries are kept.
     */
    private fun saveMerged(
        merged: Map<String, HealthEntry>,
        runStartedMs: Long,
        currentKeys: List<MaskedKey>,
        keysIncluded: Boolean,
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
        val snapshot = HealthSnapshot(entries = ordered, checkedAtMs = runStartedMs)
        healthStore.save(snapshot)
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
        if (key.provider == KeyProvider.CUSTOM) {
            // No known endpoint: report honestly, never probe, never skip.
            return base.copy(
                status = HealthStatus.UNCHECKABLE,
                checkedAtMs = clock(),
            )
        }
        val provider = Providers.byId(key.provider.id)
            ?: return base.copy(status = HealthStatus.UNCHECKABLE, checkedAtMs = clock())
        val value = keyStore.keyValue(key.id)
            ?: return base.copy(status = HealthStatus.UNKNOWN, checkedAtMs = clock())

        val startedMs = clock()
        val result = withContext(Dispatchers.IO) { probe.probe(provider, value) }
        val now = clock()
        val status = HealthClassifier.classify(
            httpStatus = result.httpStatus,
            errorSnippet = result.errorSnippet,
            timedOut = result.timedOut,
            modelCount = result.modelCount,
        )
        val daily = HealthClassifier.isDailyQuota(
            result.httpStatus, result.retryAfterSec, result.errorSnippet,
        )
        applyKeyVerdict(key, previous, status, result)
        return base.copy(
            status = status,
            httpStatus = result.httpStatus,
            latencyMs = (now - startedMs).coerceAtLeast(0),
            modelCount = result.modelCount,
            dailyQuota = daily,
            limitRemainingUsd = result.limitRemainingUsd,
            // applyKeyVerdict may have disabled/revived it just now.
            disabled = when {
                status == HealthStatus.DEAD_401 -> true
                status == HealthStatus.OK && key.disabled &&
                    previous?.status == HealthStatus.DEAD_401 -> false
                else -> key.disabled
            },
            checkedAtMs = now,
            skipUntilMs = HealthClassifier.skipUntilMs(
                status, HealthKind.KEY, now, result.retryAfterSec, daily,
            ),
        )
    }

    /** Narrow pool feedback: only definitive verdicts (see class docs). */
    private fun applyKeyVerdict(
        key: MaskedKey,
        previous: HealthEntry?,
        status: HealthStatus,
        result: ProbeResult,
    ) {
        when (status) {
            HealthStatus.DEAD_401 ->
                keyPool.recordFailure(key.id, httpCode = 401)

            HealthStatus.QUOTA_429 -> keyPool.recordFailure(
                key.id,
                httpCode = 429,
                retryAfterSec = result.retryAfterSec,
                errorText = result.errorSnippet,
            )

            HealthStatus.OK -> {
                // Revive only a key this system itself found dead; a
                // manually disabled key stays disabled until the user
                // re-enables it (Keys screen), even if it probes OK.
                if (key.disabled && previous?.status == HealthStatus.DEAD_401) {
                    keyPool.recordTestSuccess(key.id)
                }
            }

            else -> Unit // transient: Router/pool real-call rules decide
        }
    }

    private suspend fun checkLane(provider: ProviderConfig): HealthEntry {
        val startedMs = clock()
        val result = withContext(Dispatchers.IO) { probe.probe(provider, null) }
        val now = clock()
        val status = HealthClassifier.classify(
            httpStatus = result.httpStatus,
            errorSnippet = result.errorSnippet,
            timedOut = result.timedOut,
            modelCount = result.modelCount,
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
        const val DEFAULT_MAX_KEYS_PER_RUN = 100

        /** A snapshot older than this is stale (matches the 6 h worker). */
        const val STALE_AFTER_MS = 6 * 60 * 60_000L

        fun isStale(snapshot: HealthSnapshot, nowMs: Long): Boolean =
            snapshot.checkedAtMs == 0L || nowMs - snapshot.checkedAtMs > STALE_AFTER_MS
    }
}
