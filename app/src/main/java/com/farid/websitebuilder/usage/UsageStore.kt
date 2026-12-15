package com.farid.websitebuilder.usage

import android.content.Context
import android.content.SharedPreferences
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.keys.KeyPoolRules
import com.farid.websitebuilder.keys.encryptedPrefs
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.Usage
import java.time.LocalDate

/**
 * Per-attempt token usage, recorded at the Router seam (slice S10).
 *
 * Every chat send the Router actually makes is one attempt — the
 * successful one, every fallback/retry that failed first, and a
 * stopped (cancelled) send. Attempts that never left the phone
 * (local key-pool refusal, local request-build failure, a throwing
 * onAttempt callback) are NOT recorded: nothing was sent, so
 * counting them would dilute the coverage figure below. Discovery
 * (`GET /models`) sends no prompt and is not recorded either.
 *
 * What is stored is only aggregates, never prompts or replies:
 * one bucket per Pacific day × provider × model × key id (key id
 * is the store's opaque row id, never a key value; null on
 * keyless lanes). Buckets live in the same Keystore-backed
 * encrypted prefs as the key stores — provider/model/key-id rows
 * plus Gmail-adjacent attribution do not belong in plaintext.
 *
 * Honesty rules the UI relies on:
 *  - [UsageBucket.reportedAttempts] counts only attempts where
 *    the provider reported a positive token count. Coverage is
 *    reported/attempts; below 100% the token totals are a floor,
 *    not the whole usage, and the UI must say so.
 *  - Remaining tokens are never derived here: no provider
 *    reports a remaining-token figure to the app, so that stays
 *    "Unknown" in the UI (OpenRouter credit USD is separate).
 *  - Site-free attempts are decoded to the upstream lane
 *    (`site-free` + `free:zai` → provider `zai`) so per-provider
 *    rows name the lane that actually served, not the proxy.
 */

/** One Router send, as handed to a [UsageRecorder]. */
data class UsageAttempt(
    val providerId: String,
    /** Model the Router sent to (site-free: `free:<lane>`). */
    val model: String,
    /** Model the provider says served, when it reported one. */
    val responseModel: String? = null,
    /** Store row id of the key used; null on a keyless lane. */
    val keyId: String? = null,
    /** Provider-reported tokens; null when none were reported. */
    val usage: Usage? = null,
    val success: Boolean,
    val atMs: Long,
)

/** Router seam: receives every recorded attempt. Must not throw. */
fun interface UsageRecorder {
    fun record(attempt: UsageAttempt)
}

/** Aggregated usage for one day × provider × model × key. */
data class UsageBucket(
    val day: String,
    val providerId: String,
    val model: String,
    val keyId: String?,
    val attempts: Long = 0L,
    /** Attempts with a positive provider-reported token count. */
    val reportedAttempts: Long = 0L,
    val failedAttempts: Long = 0L,
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
    /**
     * Reported total, or prompt+completion when the provider
     * reported the parts but no total.
     */
    val totalTokens: Long = 0L,
    val lastAtMs: Long = 0L,
)

/** Buckets for one Pacific day, plus whether the load failed. */
data class UsageSnapshot(
    val day: String,
    val buckets: List<UsageBucket> = emptyList(),
    /**
     * The encrypted store could not be read (decrypt failure).
     * Totals are then unknown, not zero — the UI must say so.
     */
    val loadFailed: Boolean = false,
)

/** Summed counters with a coverage figure (pure aggregation). */
data class UsageTotals(
    val attempts: Long = 0L,
    val reportedAttempts: Long = 0L,
    val failedAttempts: Long = 0L,
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
    val totalTokens: Long = 0L,
) {
    /** Percent of attempts that reported tokens; null if none ran. */
    val coveragePercent: Int?
        get() = if (attempts <= 0L) {
            null
        } else {
            ((reportedAttempts.coerceIn(0L, attempts) * 100L) /
                attempts).toInt()
        }

    /** True when every attempt reported tokens (totals complete). */
    val isComplete: Boolean
        get() = attempts > 0L && reportedAttempts >= attempts
}

/** One grouped row of [UsageAggregation]. */
data class UsageGroupTotals(
    val providerId: String,
    /** Set for per-model rows; null for per-provider/per-key rows. */
    val model: String?,
    /** Set for per-key rows; null otherwise (incl. keyless). */
    val keyId: String?,
    val totals: UsageTotals,
)

/** Today grouped three ways for the dashboard (pure). */
data class UsageAggregation(
    val total: UsageTotals,
    val byProvider: List<UsageGroupTotals>,
    val byModel: List<UsageGroupTotals>,
    /** Own-key rows only; keyless lanes have no key to group by. */
    val byKey: List<UsageGroupTotals>,
)

/**
 * Decode an attempt's attribution: a site-free send names the
 * upstream lane as the provider (`free:zai` → `zai`), with the
 * provider-reported model when there is one. Every other lane
 * keeps its endpoint provider — Kilo serving `openrouter/free`
 * is Kilo usage, not the user's OpenRouter key usage — and the
 * requested model as the bucket (response-model aliases would
 * fragment one model's row), falling back to the reported model
 * only when the request model was blank (discovery lanes).
 * Pure; unit-tested.
 */
internal fun decodeUsageAttribution(
    providerId: String,
    model: String,
    responseModel: String?,
): Pair<String, String> {
    val provider = sanitizeUsageId(providerId, MAX_PROVIDER_CHARS)
        .ifBlank { "unknown" }
    val requested = sanitizeUsageId(model, MAX_MODEL_CHARS)
    val reported = responseModel
        ?.let { sanitizeUsageId(it, MAX_MODEL_CHARS) }
        ?.takeIf { it.isNotBlank() }
    if (provider == Providers.SITE_FREE.id &&
        requested.startsWith("free:")
    ) {
        val lane = requested.removePrefix("free:")
        if (lane.matches(LANE_ID_REGEX)) {
            val upstreamModel = reported
                ?.takeUnless { it.startsWith("free:") }
                ?: requested
            return lane to upstreamModel
        }
    }
    return provider to requested.ifBlank { reported ?: "" }
}

private val LANE_ID_REGEX = Regex("[a-z0-9][a-z0-9_-]{0,63}")

private fun sanitizeUsageId(value: String, maxChars: Int): String =
    value.trim()
        .filterNot { it.isISOControl() }
        .take(maxChars)
        .trim()

/** Saturating add: corrupt/hostile counts never wrap negative. */
internal fun saturatingAddUsage(a: Long, b: Long): Long {
    val x = a.coerceAtLeast(0L)
    val y = b.coerceAtLeast(0L)
    return if (Long.MAX_VALUE - x < y) Long.MAX_VALUE else x + y
}

private fun UsageTotals.plus(bucket: UsageBucket): UsageTotals =
    UsageTotals(
        attempts = saturatingAddUsage(attempts, bucket.attempts),
        reportedAttempts = saturatingAddUsage(
            reportedAttempts, bucket.reportedAttempts,
        ),
        failedAttempts = saturatingAddUsage(
            failedAttempts, bucket.failedAttempts,
        ),
        promptTokens = saturatingAddUsage(
            promptTokens, bucket.promptTokens,
        ),
        completionTokens = saturatingAddUsage(
            completionTokens, bucket.completionTokens,
        ),
        totalTokens = saturatingAddUsage(
            totalTokens, bucket.totalTokens,
        ),
    )

/**
 * Group [buckets] (already filtered to one day by the caller, or
 * not — grouping is day-agnostic) into dashboard rows, largest
 * token total first, attempts as the tiebreak. Pure; unit-tested.
 */
internal fun aggregateUsage(
    buckets: List<UsageBucket>,
): UsageAggregation {
    fun group(
        keyOf: (UsageBucket) -> Triple<String, String?, String?>,
    ): List<UsageGroupTotals> {
        val sums = LinkedHashMap<
            Triple<String, String?, String?>, UsageTotals,
            >()
        for (bucket in buckets) {
            val key = keyOf(bucket)
            sums[key] = (sums[key] ?: UsageTotals()).plus(bucket)
        }
        return sums.entries
            .map { (key, totals) ->
                UsageGroupTotals(key.first, key.second, key.third, totals)
            }
            .sortedWith(
                compareByDescending<UsageGroupTotals> {
                    it.totals.totalTokens
                }.thenByDescending { it.totals.attempts }
                    .thenBy { it.providerId }
                    .thenBy { it.model ?: "" }
                    .thenBy { it.keyId ?: "" },
            )
    }
    return UsageAggregation(
        total = buckets.fold(UsageTotals()) { acc, b -> acc.plus(b) },
        byProvider = group { Triple(it.providerId, null, null) },
        byModel = group { Triple(it.providerId, it.model, null) },
        byKey = buckets.filter { it.keyId != null }
            .let { keyed ->
                val sums = LinkedHashMap<
                    Triple<String, String?, String?>, UsageTotals,
                    >()
                for (bucket in keyed) {
                    val key = Triple(
                        bucket.providerId, null, bucket.keyId,
                    )
                    sums[key] = (sums[key] ?: UsageTotals()).plus(bucket)
                }
                sums.entries.map { (key, totals) ->
                    UsageGroupTotals(
                        key.first, key.second, key.third, totals,
                    )
                }.sortedWith(
                    compareByDescending<UsageGroupTotals> {
                        it.totals.totalTokens
                    }.thenByDescending { it.totals.attempts }
                        .thenBy { it.providerId }
                        .thenBy { it.keyId ?: "" },
                )
            },
    )
}

/**
 * Encrypted bucket store. One instance per Router/UI is fine:
 * every access re-resolves the prefs (the encrypted-prefs cache
 * may swap a memory-only fallback for a recovered store) and
 * load-modify-save runs under a process-wide lock, so parallel
 * coders' attempts cannot lose each other's increments.
 */
class UsageStore internal constructor(
    private val prefsProvider: () -> SharedPreferences,
) : UsageRecorder {

    constructor(context: Context) : this(prefsProviderFor(context))

    private val prefs: SharedPreferences get() = prefsProvider()

    /**
     * Fold one attempt into its bucket. Never throws: usage
     * bookkeeping must not break a chat turn. A decrypt-failed
     * read skips the write entirely — overwriting a store that
     * may recover would destroy the history it still holds.
     */
    override fun record(attempt: UsageAttempt) {
        runCatching {
            synchronized(LOCK) {
                val loaded = loadBucketsLocked()
                if (loaded == null) return@synchronized
                val day = KeyPoolRules.pacificDayBucket(
                    attempt.atMs.coerceAtLeast(0L),
                )
                val (providerId, model) = decodeUsageAttribution(
                    attempt.providerId,
                    attempt.model,
                    attempt.responseModel,
                )
                val keyId = attempt.keyId
                    ?.let { sanitizeUsageId(it, MAX_KEY_ID_CHARS) }
                    ?.takeIf { it.isNotBlank() }
                val usage = attempt.usage
                val prompt = (usage?.promptTokens ?: 0)
                    .coerceAtLeast(0).toLong()
                val completion = (usage?.completionTokens ?: 0)
                    .coerceAtLeast(0).toLong()
                val reportedTotal = (usage?.totalTokens ?: 0)
                    .coerceAtLeast(0).toLong()
                val total = if (reportedTotal > 0L) {
                    reportedTotal
                } else {
                    saturatingAddUsage(prompt, completion)
                }
                val reported = prompt > 0L || completion > 0L ||
                    reportedTotal > 0L
                // Prune against the newest day present, not just
                // this attempt's day: a backdated attempt (clock
                // moved back) must not prune today's buckets as
                // "future" rows.
                val pruneDay = maxOf(
                    day,
                    loaded.maxOfOrNull { it.day } ?: day,
                )
                val buckets = pruneBuckets(loaded, pruneDay)
                    .toMutableList()
                // A backdated attempt outside the retention
                // window is dropped, not resurrected as an old
                // bucket the next prune would delete anyway.
                val earliestRetained = LocalDate.parse(pruneDay)
                    .minusDays((RETAINED_DAYS - 1).toLong())
                if (LocalDate.parse(day).isBefore(earliestRetained)) {
                    saveBucketsLocked(buckets)
                    return@synchronized
                }
                val index = buckets.indexOfFirst {
                    it.day == day && it.providerId == providerId &&
                        it.model == model && it.keyId == keyId
                }
                if (index >= 0) {
                    val old = buckets[index]
                    buckets[index] = old.copy(
                        attempts = saturatingAddUsage(old.attempts, 1L),
                        reportedAttempts = saturatingAddUsage(
                            old.reportedAttempts,
                            if (reported) 1L else 0L,
                        ),
                        failedAttempts = saturatingAddUsage(
                            old.failedAttempts,
                            if (attempt.success) 0L else 1L,
                        ),
                        promptTokens = saturatingAddUsage(
                            old.promptTokens, prompt,
                        ),
                        completionTokens = saturatingAddUsage(
                            old.completionTokens, completion,
                        ),
                        totalTokens = saturatingAddUsage(
                            old.totalTokens, total,
                        ),
                        lastAtMs = maxOf(
                            old.lastAtMs, attempt.atMs.coerceAtLeast(0L),
                        ),
                    )
                } else if (buckets.size < MAX_BUCKETS) {
                    buckets += UsageBucket(
                        day = day,
                        providerId = providerId,
                        model = model,
                        keyId = keyId,
                        attempts = 1L,
                        reportedAttempts = if (reported) 1L else 0L,
                        failedAttempts = if (attempt.success) 0L else 1L,
                        promptTokens = prompt,
                        completionTokens = completion,
                        totalTokens = total,
                        lastAtMs = attempt.atMs.coerceAtLeast(0L),
                    )
                }
                // At the bucket cap a brand-new bucket is dropped
                // rather than evicting today's rows; existing
                // buckets keep counting. The cap is far above
                // keys × models × retained days in practice.
                saveBucketsLocked(buckets)
            }
        }
    }

    /** Today's (Pacific) buckets; never throws. */
    fun loadToday(
        nowMs: Long = System.currentTimeMillis(),
    ): UsageSnapshot {
        val day = KeyPoolRules.pacificDayBucket(nowMs.coerceAtLeast(0L))
        return synchronized(LOCK) {
            val loaded = runCatching { loadBucketsLocked() }
                .getOrNull()
            if (loaded == null) {
                UsageSnapshot(day = day, loadFailed = true)
            } else {
                UsageSnapshot(
                    day = day,
                    buckets = loaded.filter { it.day == day },
                )
            }
        }
    }

    /**
     * All retained buckets, or null when the encrypted read
     * itself failed. A present-but-undecodable blob decodes to
     * empty (it holds nothing recoverable); only a throwing
     * read is "failed", so record() never overwrites a store
     * whose keystore may come back.
     */
    private fun loadBucketsLocked(): List<UsageBucket>? {
        val raw = try {
            prefs.getString(KEY_BUCKETS, null)
        } catch (e: Exception) {
            return null
        }
        return UsageCodec.decode(raw)
    }

    private fun saveBucketsLocked(buckets: List<UsageBucket>) {
        runCatching {
            prefs.edit()
                .putString(KEY_BUCKETS, UsageCodec.encode(buckets))
                .apply()
        }
    }

    companion object {
        // Process-wide: Routers (shared + per-coder) and the UI
        // each build their own store over the same file.
        private val LOCK = Any()

        internal const val KEY_BUCKETS = "buckets_v1"
        private const val ENCRYPTED_FILE = "wba_usage_encrypted"

        /** Retained Pacific days including today. */
        internal const val RETAINED_DAYS = 8
        internal const val MAX_BUCKETS = 4096

        private fun prefsProviderFor(
            context: Context,
        ): () -> SharedPreferences {
            val appContext = context.applicationContext
            // Encrypted only, never a plaintext fallback: unlike
            // health verdicts these rows carry key ids and
            // per-key attribution. encryptedPrefs itself falls
            // back to process memory (never plaintext) when the
            // keystore is unavailable.
            return { encryptedPrefs(appContext, ENCRYPTED_FILE) }
        }
    }
}

private const val MAX_PROVIDER_CHARS = 64
private const val MAX_MODEL_CHARS = 256
private const val MAX_KEY_ID_CHARS = 128

/**
 * Drop buckets older than the retention window ending [today]
 * (Pacific yyyy-MM-dd). Unparseable days are dropped too — they
 * can only come from a corrupt blob. Pure; unit-tested via the
 * store tests.
 */
internal fun pruneBuckets(
    buckets: List<UsageBucket>,
    today: String,
): List<UsageBucket> {
    val todayDate = runCatching { LocalDate.parse(today) }
        .getOrNull() ?: return buckets
    val earliest = todayDate.minusDays(
        (UsageStore.RETAINED_DAYS - 1).toLong(),
    )
    return buckets.filter { bucket ->
        val date = runCatching { LocalDate.parse(bucket.day) }
            .getOrNull()
        date != null && !date.isBefore(earliest) &&
            !date.isAfter(todayDate.plusDays(1))
    }
}

/**
 * JSON codec over core [Json] (pure Kotlin, unit-testable —
 * never org.json). Decode is tolerant and clamping: a corrupt
 * or hostile blob yields bounded buckets, never a crash and
 * never negative/wrapped counters.
 */
internal object UsageCodec {

    fun encode(buckets: List<UsageBucket>): String =
        Json.stringify(
            mapOf(
                "v" to 1,
                "buckets" to buckets.map { b ->
                    mapOf(
                        "day" to b.day,
                        "provider" to b.providerId,
                        "model" to b.model,
                        "key" to b.keyId,
                        "attempts" to b.attempts,
                        "reported" to b.reportedAttempts,
                        "failed" to b.failedAttempts,
                        "prompt" to b.promptTokens,
                        "completion" to b.completionTokens,
                        "total" to b.totalTokens,
                        "lastAt" to b.lastAtMs,
                    )
                },
            ),
        )

    fun decode(raw: String?): List<UsageBucket> {
        if (raw.isNullOrBlank() ||
            raw.length > MAX_BLOB_CHARS
        ) {
            return emptyList()
        }
        val root = Json.parseObjectOrNull(raw) ?: return emptyList()
        val rows = root["buckets"] as? List<*> ?: return emptyList()
        return rows.asSequence()
            .take(UsageStore.MAX_BUCKETS)
            .mapNotNull { row -> decodeBucket(row) }
            .toList()
    }

    private fun decodeBucket(row: Any?): UsageBucket? {
        val map = row as? Map<*, *> ?: return null
        fun str(name: String, maxChars: Int): String =
            (map[name] as? String)
                ?.let { sanitizeUsageId(it, maxChars) }
                ?: ""
        fun count(name: String): Long =
            ((map[name] as? Number)?.toDouble()
                ?.takeIf { it.isFinite() }
                ?.let {
                    it.coerceIn(0.0, MAX_COUNT.toDouble()).toLong()
                }) ?: 0L
        val day = str("day", 16)
        if (runCatching { LocalDate.parse(day) }.isFailure) {
            return null
        }
        val attempts = count("attempts")
        return UsageBucket(
            day = day,
            providerId = str("provider", MAX_PROVIDER_CHARS)
                .ifBlank { "unknown" },
            model = str("model", MAX_MODEL_CHARS),
            keyId = str("key", MAX_KEY_ID_CHARS)
                .takeIf { it.isNotBlank() },
            attempts = attempts,
            reportedAttempts = count("reported")
                .coerceAtMost(attempts),
            failedAttempts = count("failed")
                .coerceAtMost(attempts),
            promptTokens = count("prompt"),
            completionTokens = count("completion"),
            totalTokens = count("total"),
            lastAtMs = count("lastAt"),
        )
    }

    private const val MAX_BLOB_CHARS = 2 * 1024 * 1024
    private const val MAX_COUNT = 1_000_000_000_000L
}
