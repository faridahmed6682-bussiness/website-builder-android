package com.farid.websitebuilder.usage

import android.content.Context
import android.content.SharedPreferences
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.keys.KeyCodec
import com.farid.websitebuilder.keys.KeyPoolRules
import com.farid.websitebuilder.keys.encryptedPrefs
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.Usage
import com.google.firebase.auth.FirebaseAuth
import java.time.LocalDate

/**
 * Per-attempt token usage, recorded at the Router seam (slice S10,
 * hardened in F10).
 *
 * Every chat send the Router actually makes is one attempt — the
 * successful one, every fallback/retry that failed first, and a
 * stopped (cancelled) send. Attempts that never left the phone
 * (local key-pool refusal, local request-build failure, a throwing
 * onAttempt callback) are NOT recorded: nothing was sent, so
 * counting them would dilute the coverage figure below. Discovery
 * (`GET /models`) sends no prompt and is not recorded either, and
 * neither are health probes, live-call turns or any other non-chat
 * send: the totals are therefore always a floor for all usage,
 * never the whole of it, and the UI labels them "recorded chat
 * attempts" as such.
 *
 * What is stored is only aggregates, never prompts or replies:
 * one bucket per Pacific day × account scope × provider × model ×
 * key id (key id is the store's opaque row id, never a key value;
 * null on keyless lanes). The account scope is a hash of the
 * signed-in uid ("" when signed out), resolved per record/load so
 * an account switch quarantines the previous account's buckets —
 * retained, invisible, and restored when that account returns —
 * instead of merging or leaking them into the new account's
 * dashboard. Legacy (v1) buckets carry no scope and are treated
 * as signed-out scope: they are never claimed by a signed-in
 * account they may not belong to. Buckets live in the same
 * Keystore-backed encrypted prefs as the key stores —
 * provider/model/key-id rows plus account attribution do not
 * belong in plaintext.
 *
 * Honesty rules the UI relies on:
 *  - [UsageBucket.reportedAttempts] counts only attempts where
 *    the provider reported a positive token count, and
 *    [UsageBucket.partialAttempts] those whose report was
 *    incomplete (a missing in/out part, or a total that does not
 *    reconcile with the parts). Coverage is reported/attempts;
 *    below 100% — or with any partial report — the token totals
 *    are a floor, not the whole usage, and the UI must say so.
 *  - Buckets evicted at the storage cap are counted in a
 *    persisted dropped-attempts tally per day × account scope
 *    ([UsageSnapshot.droppedAttempts]) and surfaced, never
 *    silently lost; completeness is false while any exist.
 *  - A present-but-undecodable blob is corrupt: totals are
 *    Unknown (not zero) and the blob is never overwritten, so
 *    whatever it still holds is preserved for recovery.
 *  - Remaining tokens are never derived here: no provider
 *    reports a remaining-token figure to the app, so that stays
 *    "Unknown" in the UI (OpenRouter credit USD is separate).
 *  - Site-free attempts are decoded to the upstream lane
 *    (`site-free` + `free:zai` → provider `zai`) so per-provider
 *    rows name the lane that actually served, not the proxy.
 *  - Provider/model/key ids are restricted to a safe charset
 *    ([sanitizeUsageId]) before storage: a provider-reported
 *    model name is untrusted text and must not carry bidi,
 *    zero-width or control characters into the dashboard.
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

/** Aggregated usage for one day × account × provider × model × key. */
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
     * The larger of the reported total and prompt+completion, so
     * an inconsistent provider total never understates the floor.
     */
    val totalTokens: Long = 0L,
    val lastAtMs: Long = 0L,
    /**
     * Hash of the owning account's uid; "" is the signed-out /
     * legacy scope. Never the uid itself.
     */
    val ownerHash: String = "",
    /**
     * Reported attempts whose token report was incomplete (see
     * [usageReportIsPartial]); a subset of [reportedAttempts].
     */
    val partialAttempts: Long = 0L,
)

/** Buckets for one Pacific day and account scope. */
data class UsageSnapshot(
    val day: String,
    /** Today's buckets for the current account scope only. */
    val buckets: List<UsageBucket> = emptyList(),
    /**
     * The encrypted store could not be read (decrypt failure,
     * corrupt blob, or the account scope could not be resolved).
     * Totals are then unknown, not zero — the UI must say so.
     */
    val loadFailed: Boolean = false,
    /** The stored blob is present but undecodable (see above). */
    val corrupt: Boolean = false,
    /**
     * Recorded chat attempts for this day/scope whose buckets
     * were evicted at the storage cap. Their tokens are missing
     * from [buckets]; totals are a floor while this is positive.
     */
    val droppedAttempts: Long = 0L,
    /**
     * Earlier dropped attempts for this day/scope may exist but
     * their tally itself was evicted (or predates the tally), so
     * completeness is unknown rather than assumed.
     */
    val droppedUnknown: Boolean = false,
    /**
     * Today's buckets belonging to other account scopes, held in
     * quarantine (retained, not shown). Internal bookkeeping;
     * the UI does not surface another account's usage.
     */
    val quarantinedBuckets: Int = 0,
) {
    /**
     * True only when the recorded-chat totals for this day/scope
     * are known-complete: read succeeded, nothing was dropped,
     * and every recorded chat attempt reported a complete token
     * count. Still a floor for ALL usage (non-chat sends are not
     * recorded) — the UI labels it that way regardless.
     */
    val isComplete: Boolean
        get() = !loadFailed && !corrupt &&
            droppedAttempts <= 0L && !droppedUnknown &&
            aggregateUsage(buckets).total.isComplete
}

/** Summed counters with coverage figures (pure aggregation). */
data class UsageTotals(
    val attempts: Long = 0L,
    val reportedAttempts: Long = 0L,
    val failedAttempts: Long = 0L,
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
    val totalTokens: Long = 0L,
    /** Reported attempts with an incomplete token report. */
    val partialAttempts: Long = 0L,
) {
    /** Attempts that reported no tokens at all. */
    val unreportedAttempts: Long
        get() = (attempts - reportedAttempts).coerceAtLeast(0L)

    /** Percent of attempts that reported tokens; null if none ran. */
    val coveragePercent: Int?
        get() = percentOf(reportedAttempts)

    /**
     * Percent of attempts that reported a COMPLETE token count
     * (both parts, reconciling total); null if none ran.
     */
    val completeCoveragePercent: Int?
        get() = percentOf(
            (reportedAttempts - partialAttempts).coerceAtLeast(0L),
        )

    private fun percentOf(part: Long): Int? =
        if (attempts <= 0L) {
            null
        } else {
            ((part.coerceIn(0L, attempts) * 100L) / attempts).toInt()
        }

    /**
     * True when every recorded chat attempt reported a complete
     * token count. Says nothing about non-chat sends, which are
     * never recorded — totals remain a floor for all usage.
     */
    val isComplete: Boolean
        get() = attempts > 0L && reportedAttempts >= attempts &&
            partialAttempts <= 0L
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
 * Restrict an untrusted id (provider, model, key id) to the safe
 * charset real model ids use — ASCII letters/digits plus
 * `._-/:+@~` — replacing every other character (spaces, controls,
 * bidi/zero-width marks, emoji, …) with a single collapsed `-`.
 * Provider-reported model names are untrusted text; without this
 * they could spoof or garble dashboard rows. Pure; unit-tested.
 */
internal fun sanitizeUsageId(value: String, maxChars: Int): String {
    val out = StringBuilder()
    // Bound the scan: a hostile model field must not make the
    // recorder walk megabytes to keep 256 chars.
    for (ch in value.trim().take(maxChars * 4)) {
        val safe = ch in 'a'..'z' || ch in 'A'..'Z' ||
            ch in '0'..'9' || ch in "._-/:+@~"
        if (safe) {
            out.append(ch)
        } else if (out.isNotEmpty() && out.last() != '-') {
            out.append('-')
        }
    }
    return out.toString().trim('-').take(maxChars).trim('-')
}

/**
 * Normalise an account scope for storage: "" stays "" (signed
 * out), an existing uid hash (hex) is kept, and anything else —
 * a raw uid handed in by mistake — is hashed, so a uid itself is
 * never persisted. Pure; unit-tested.
 */
internal fun normalizeOwnerScope(scope: String): String {
    val trimmed = scope.trim()
    if (trimmed.isEmpty()) return ""
    return if (trimmed.length in 16..64 &&
        trimmed.all { it in '0'..'9' || it in 'a'..'f' ||
            it in 'A'..'F' }
    ) {
        trimmed.lowercase()
    } else {
        KeyCodec.uidHash(trimmed)
    }
}

/** True when [usage] reported a positive token count. */
internal fun usageWasReported(usage: Usage?): Boolean =
    usage != null && ((usage.promptTokens ?: 0) > 0 ||
        (usage.completionTokens ?: 0) > 0 ||
        (usage.totalTokens ?: 0) > 0)

/**
 * True when [usage] reported tokens but incompletely: a missing
 * prompt/completion part, or a total that does not reconcile
 * with the parts (extra unclassified tokens, or a total below
 * the parts). Such attempts count toward coverage but their
 * in/out split — and possibly their total — is a floor. Pure.
 */
internal fun usageReportIsPartial(usage: Usage?): Boolean {
    if (!usageWasReported(usage)) return false
    val prompt = usage?.promptTokens ?: return true
    val completion = usage.completionTokens ?: return true
    val total = usage.totalTokens ?: return false
    return total.toLong() !=
        prompt.coerceAtLeast(0).toLong() +
        completion.coerceAtLeast(0).toLong()
}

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
        partialAttempts = saturatingAddUsage(
            partialAttempts, bucket.partialAttempts,
        ),
    )

/**
 * Group [buckets] (already filtered to one day and account scope
 * by the caller, or not — grouping is day/owner-agnostic) into
 * dashboard rows, largest token total first, attempts as the
 * tiebreak. Pure; unit-tested.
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

/** Dropped-attempt tally for one day × account scope. */
internal data class UsageDropped(
    val day: String,
    val ownerHash: String,
    val attempts: Long,
)

/** The whole persisted blob, decoded (see [UsageCodec]). */
internal data class UsageBlob(
    val buckets: List<UsageBucket> = emptyList(),
    val dropped: List<UsageDropped> = emptyList(),
    /** Present but undecodable: Unknown, and never overwritten. */
    val corrupt: Boolean = false,
    /** Latest day whose dropped tally is known-incomplete. */
    val droppedUnknownDay: String? = null,
)

/**
 * Encrypted bucket store. One instance per Router/UI is fine:
 * every access re-resolves the prefs (the encrypted-prefs cache
 * may swap a memory-only fallback for a recovered store) and the
 * account scope, and load-modify-save runs under a process-wide
 * lock, so parallel coders' attempts cannot lose each other's
 * increments and an account switch takes effect immediately.
 *
 * [ownerScopeProvider] returns the current account scope — a uid
 * hash, "" when signed out, or null when the scope cannot be
 * resolved (record then skips rather than attributing usage to
 * the wrong account, and load reports Unknown). It is the last
 * constructor parameter's neighbour on purpose: [prefsProvider]
 * stays last so trailing-lambda construction keeps working.
 */
class UsageStore internal constructor(
    private val ownerScopeProvider: () -> String? = { "" },
    maxBuckets: Int = MAX_BUCKETS,
    private val prefsProvider: () -> SharedPreferences,
) : UsageRecorder {

    constructor(context: Context) : this(
        ownerScopeProvider = { currentOwnerScope() },
        prefsProvider = prefsProviderFor(context),
    )

    private val bucketCap: Int = maxBuckets.coerceIn(1, MAX_BUCKETS)
    private val prefs: SharedPreferences get() = prefsProvider()

    /** Current scope, or null when it cannot be resolved. */
    private fun resolveOwner(): String? =
        runCatching { ownerScopeProvider() }.getOrNull()
            ?.let { normalizeOwnerScope(it) }

    /**
     * Fold one attempt into its bucket. Never throws: usage
     * bookkeeping must not break a chat turn. A decrypt-failed or
     * corrupt read — or an unresolvable account scope — skips the
     * write entirely: overwriting a store that may recover would
     * destroy the history it still holds, and guessing the scope
     * would attribute usage to the wrong account.
     */
    override fun record(attempt: UsageAttempt) {
        runCatching {
            synchronized(LOCK) {
                val owner = resolveOwner()
                    ?: return@synchronized
                val loaded = loadBlobLocked()
                if (loaded == null || loaded.corrupt) {
                    return@synchronized
                }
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
                // Never let an inconsistent reported total
                // understate the parts it supposedly sums.
                val total = maxOf(
                    reportedTotal,
                    saturatingAddUsage(prompt, completion),
                )
                val reported = usageWasReported(usage)
                val partial = usageReportIsPartial(usage)
                // Prune against the newest day present, not just
                // this attempt's day: a backdated attempt (clock
                // moved back) must not prune today's buckets as
                // "future" rows.
                val pruneDay = maxOf(
                    day,
                    loaded.buckets.maxOfOrNull { it.day } ?: day,
                )
                val buckets = pruneBuckets(loaded.buckets, pruneDay)
                    .toMutableList()
                var dropped = pruneDropped(loaded.dropped, pruneDay)
                var droppedUnknownDay = loaded.droppedUnknownDay
                    ?.takeIf { !isBeforeRetention(it, pruneDay) }
                // A backdated attempt outside the retention
                // window is dropped, not resurrected as an old
                // bucket the next prune would delete anyway.
                if (isBeforeRetention(day, pruneDay)) {
                    saveBlobLocked(
                        UsageBlob(buckets, dropped, false,
                            droppedUnknownDay),
                    )
                    return@synchronized
                }
                val index = buckets.indexOfFirst {
                    it.day == day && it.ownerHash == owner &&
                        it.providerId == providerId &&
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
                        partialAttempts = saturatingAddUsage(
                            old.partialAttempts,
                            if (partial) 1L else 0L,
                        ),
                    )
                } else {
                    // At the bucket cap, evict rather than
                    // silently dropping the new attempt: the
                    // least-recently-updated bucket goes first,
                    // preferring rows outside today's current
                    // account scope (old days, quarantined
                    // accounts), and its attempts move into the
                    // persisted dropped tally so the dashboard
                    // surfaces the loss instead of hiding it.
                    while (buckets.size >= bucketCap) {
                        val victim = buckets.minWithOrNull(
                            compareBy<UsageBucket> {
                                it.day == day && it.ownerHash == owner
                            }.thenBy { it.day }
                                .thenBy { it.lastAtMs }
                                .thenBy { it.attempts },
                        ) ?: break
                        buckets.remove(victim)
                        val merged = mergeDropped(
                            dropped + UsageDropped(
                                victim.day, victim.ownerHash,
                                victim.attempts,
                            ),
                        )
                        dropped = merged.first
                        droppedUnknownDay = maxDay(
                            droppedUnknownDay, merged.second,
                        )
                    }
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
                        ownerHash = owner,
                        partialAttempts = if (partial) 1L else 0L,
                    )
                }
                saveBlobLocked(
                    UsageBlob(buckets, dropped, false,
                        droppedUnknownDay),
                )
            }
        }
    }

    /**
     * Today's (Pacific) buckets for the current account scope;
     * other accounts' buckets stay quarantined. Never throws.
     */
    fun loadToday(
        nowMs: Long = System.currentTimeMillis(),
    ): UsageSnapshot {
        val day = KeyPoolRules.pacificDayBucket(nowMs.coerceAtLeast(0L))
        return synchronized(LOCK) {
            val owner = resolveOwner()
                ?: return@synchronized UsageSnapshot(
                    day = day, loadFailed = true,
                )
            val loaded = runCatching { loadBlobLocked() }
                .getOrNull()
            when {
                loaded == null -> UsageSnapshot(
                    day = day, loadFailed = true,
                )
                loaded.corrupt -> UsageSnapshot(
                    day = day, loadFailed = true, corrupt = true,
                )
                else -> UsageSnapshot(
                    day = day,
                    buckets = loaded.buckets.filter {
                        it.day == day && it.ownerHash == owner
                    },
                    droppedAttempts = loaded.dropped
                        .filter {
                            it.day == day && it.ownerHash == owner
                        }
                        .fold(0L) { acc, row ->
                            saturatingAddUsage(acc, row.attempts)
                        },
                    droppedUnknown =
                        loaded.droppedUnknownDay == day,
                    quarantinedBuckets = loaded.buckets.count {
                        it.day == day && it.ownerHash != owner
                    },
                )
            }
        }
    }

    /**
     * The decoded blob, or null when the encrypted read itself
     * failed. A present-but-undecodable blob decodes as corrupt
     * (Unknown, never overwritten) — only an absent blob is
     * legitimately empty.
     */
    private fun loadBlobLocked(): UsageBlob? {
        val raw = try {
            prefs.getString(KEY_BUCKETS, null)
        } catch (e: Exception) {
            return null
        }
        return UsageCodec.decode(raw, bucketCap)
    }

    private fun saveBlobLocked(blob: UsageBlob) {
        runCatching {
            prefs.edit()
                .putString(KEY_BUCKETS, UsageCodec.encode(blob))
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

        /**
         * Current account scope from Firebase: uid hash, ""
         * when signed out, null when Firebase cannot answer
         * (uninitialised / failure) — unknown is not signed out.
         */
        private fun currentOwnerScope(): String? = try {
            val uid = FirebaseAuth.getInstance().currentUser?.uid
            when {
                uid == null -> ""
                uid.isBlank() -> null
                else -> KeyCodec.uidHash(uid)
            }
        } catch (e: Exception) {
            null
        }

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

/** True when [day] is older than the retention window ending [today]. */
private fun isBeforeRetention(day: String, today: String): Boolean {
    val date = runCatching { LocalDate.parse(day) }.getOrNull()
        ?: return true
    val todayDate = runCatching { LocalDate.parse(today) }
        .getOrNull() ?: return false
    val earliest = todayDate.minusDays(
        (UsageStore.RETAINED_DAYS - 1).toLong(),
    )
    return date.isBefore(earliest)
}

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

/** Same retention window for the dropped-attempts tally. Pure. */
internal fun pruneDropped(
    dropped: List<UsageDropped>,
    today: String,
): List<UsageDropped> {
    val todayDate = runCatching { LocalDate.parse(today) }
        .getOrNull() ?: return dropped
    val earliest = todayDate.minusDays(
        (UsageStore.RETAINED_DAYS - 1).toLong(),
    )
    return dropped.filter { row ->
        val date = runCatching { LocalDate.parse(row.day) }
            .getOrNull()
        date != null && !date.isBefore(earliest) &&
            !date.isAfter(todayDate.plusDays(1))
    }
}

private fun maxDay(a: String?, b: String?): String? =
    listOfNotNull(a, b).maxOrNull()

/**
 * Merge dropped rows by day × scope and cap their count. Rows
 * evicted by the cap make that day's tally known-incomplete,
 * reported as the second return value (latest such day). Pure.
 */
internal fun mergeDropped(
    rows: List<UsageDropped>,
): Pair<List<UsageDropped>, String?> {
    val sums = LinkedHashMap<Pair<String, String>, Long>()
    for (row in rows) {
        val key = row.day to row.ownerHash
        sums[key] = saturatingAddUsage(sums[key] ?: 0L, row.attempts)
    }
    var merged = sums.entries.map { (key, attempts) ->
        UsageDropped(key.first, key.second, attempts)
    }.sortedWith(compareBy({ it.day }, { it.ownerHash }))
    var unknownDay: String? = null
    while (merged.size > MAX_DROPPED_ROWS) {
        unknownDay = maxDay(unknownDay, merged.first().day)
        merged = merged.drop(1)
    }
    return merged to unknownDay
}

private const val MAX_DROPPED_ROWS = 256

/**
 * JSON codec over core [Json] (pure Kotlin, unit-testable —
 * never org.json). Decode is strict about shape: an absent blob
 * is empty, but a present blob that does not decode exactly —
 * unparseable, oversize, unknown version, a malformed row,
 * inconsistent counters — is corrupt, so the caller reports
 * Unknown and never overwrites it. The two legacy allowances
 * are v1 rows (no owner scope → signed-out quarantine; no
 * partial count → every reported attempt counts as partial,
 * the honest floor) and id values written before the charset
 * restriction (sanitised on the way in). Duplicate bucket rows
 * merge; buckets over the cap evict oldest-first into the
 * dropped tally instead of vanishing.
 */
internal object UsageCodec {

    fun encode(blob: UsageBlob): String =
        Json.stringify(
            mapOf(
                "v" to 2,
                "buckets" to blob.buckets.map { b ->
                    mapOf(
                        "day" to b.day,
                        "owner" to b.ownerHash,
                        "provider" to b.providerId,
                        "model" to b.model,
                        "key" to b.keyId,
                        "attempts" to b.attempts,
                        "reported" to b.reportedAttempts,
                        "partial" to b.partialAttempts,
                        "failed" to b.failedAttempts,
                        "prompt" to b.promptTokens,
                        "completion" to b.completionTokens,
                        "total" to b.totalTokens,
                        "lastAt" to b.lastAtMs,
                    )
                },
                "dropped" to blob.dropped.map { d ->
                    mapOf(
                        "day" to d.day,
                        "owner" to d.ownerHash,
                        "attempts" to d.attempts,
                    )
                },
                "droppedUnknownDay" to blob.droppedUnknownDay,
            ),
        )

    fun decode(raw: String?, maxBuckets: Int): UsageBlob {
        if (raw == null) return UsageBlob()
        if (raw.isBlank() || raw.length > MAX_BLOB_CHARS) {
            return UsageBlob(corrupt = true)
        }
        val root = Json.parseObjectOrNull(raw)
            ?: return UsageBlob(corrupt = true)
        val version = countValue(root["v"], MAX_VERSION)
            ?: return UsageBlob(corrupt = true)
        if (version !in 1L..2L) return UsageBlob(corrupt = true)
        val rows = root["buckets"] as? List<*>
            ?: return UsageBlob(corrupt = true)
        val decoded = rows.map { decodeBucket(it, version) }
        if (decoded.any { it == null }) {
            return UsageBlob(corrupt = true)
        }
        var buckets = mergeDuplicateBuckets(
            decoded.filterNotNull(),
        )
        var dropped: List<UsageDropped> = emptyList()
        var droppedUnknownDay: String? = null
        if (version == 2L) {
            val droppedRows = root["dropped"] as? List<*>
                ?: return UsageBlob(corrupt = true)
            val decodedDropped = droppedRows.map { decodeDropped(it) }
            if (decodedDropped.any { it == null }) {
                return UsageBlob(corrupt = true)
            }
            val merged = mergeDropped(decodedDropped.filterNotNull())
            dropped = merged.first
            droppedUnknownDay = merged.second
            val unknownDay = root["droppedUnknownDay"]
            if (unknownDay != null) {
                if (unknownDay !is String ||
                    !isValidDay(unknownDay)
                ) {
                    return UsageBlob(corrupt = true)
                }
                droppedUnknownDay =
                    maxDay(droppedUnknownDay, unknownDay)
            }
        } else if (buckets.size >= maxBuckets) {
            // A v1 blob at the cap may already have silently
            // dropped new buckets (the old behaviour); that
            // day's completeness is unknown, not assumed.
            droppedUnknownDay = buckets.maxOfOrNull { it.day }
        }
        if (buckets.size > maxBuckets) {
            val sorted = buckets.sortedWith(
                compareBy<UsageBucket> { it.day }
                    .thenBy { it.lastAtMs }
                    .thenBy { it.attempts },
            )
            val evicted = sorted.take(buckets.size - maxBuckets)
            buckets = sorted.drop(evicted.size)
            val merged = mergeDropped(
                dropped + evicted.map {
                    UsageDropped(it.day, it.ownerHash, it.attempts)
                },
            )
            dropped = merged.first
            droppedUnknownDay =
                maxDay(droppedUnknownDay, merged.second)
        }
        return UsageBlob(
            buckets = buckets,
            dropped = dropped,
            droppedUnknownDay = droppedUnknownDay,
        )
    }

    private fun mergeDuplicateBuckets(
        buckets: List<UsageBucket>,
    ): List<UsageBucket> {
        val byIdentity = LinkedHashMap<
            List<String?>, UsageBucket,
            >()
        for (bucket in buckets) {
            val key = listOf(
                bucket.day, bucket.ownerHash, bucket.providerId,
                bucket.model, bucket.keyId,
            )
            val old = byIdentity[key]
            byIdentity[key] = if (old == null) {
                bucket
            } else {
                old.copy(
                    attempts = saturatingAddUsage(
                        old.attempts, bucket.attempts,
                    ),
                    reportedAttempts = saturatingAddUsage(
                        old.reportedAttempts, bucket.reportedAttempts,
                    ),
                    failedAttempts = saturatingAddUsage(
                        old.failedAttempts, bucket.failedAttempts,
                    ),
                    promptTokens = saturatingAddUsage(
                        old.promptTokens, bucket.promptTokens,
                    ),
                    completionTokens = saturatingAddUsage(
                        old.completionTokens, bucket.completionTokens,
                    ),
                    totalTokens = saturatingAddUsage(
                        old.totalTokens, bucket.totalTokens,
                    ),
                    lastAtMs = maxOf(old.lastAtMs, bucket.lastAtMs),
                    partialAttempts = saturatingAddUsage(
                        old.partialAttempts, bucket.partialAttempts,
                    ),
                )
            }
        }
        return byIdentity.values.toList()
    }

    private fun isValidDay(day: String): Boolean =
        day.matches(DAY_REGEX) &&
            runCatching { LocalDate.parse(day) }.isSuccess

    private val DAY_REGEX = Regex("\\d{4}-\\d{2}-\\d{2}")

    /** A stored counter: finite, integer-valued, in range. */
    private fun countValue(value: Any?, max: Long): Long? {
        val number = (value as? Number)?.toDouble() ?: return null
        if (!number.isFinite() || number < 0.0 ||
            number > max.toDouble() ||
            number != Math.floor(number)
        ) {
            return null
        }
        return number.toLong()
    }

    private fun ownerValue(value: Any?): String? {
        val owner = value as? String ?: return null
        if (owner.isEmpty()) return ""
        val valid = owner.length in 16..64 &&
            owner.all {
                it in '0'..'9' || it in 'a'..'f'
            }
        return if (valid) owner else null
    }

    private fun decodeBucket(
        row: Any?,
        version: Long,
    ): UsageBucket? {
        val map = row as? Map<*, *> ?: return null
        fun str(name: String, maxChars: Int): String? =
            (map[name] as? String)
                ?.let { sanitizeUsageId(it, maxChars) }
        fun count(name: String): Long? =
            countValue(map[name], MAX_COUNT)
        val day = map["day"] as? String ?: return null
        if (!isValidDay(day)) return null
        val provider = str("provider", MAX_PROVIDER_CHARS)
            ?: return null
        val model = str("model", MAX_MODEL_CHARS) ?: return null
        if (!map.containsKey("key")) return null
        val keyRaw = map["key"]
        val keyId = when (keyRaw) {
            null -> null
            is String -> sanitizeUsageId(keyRaw, MAX_KEY_ID_CHARS)
                .takeIf { it.isNotBlank() }
            else -> return null
        }
        val owner = if (map.containsKey("owner")) {
            ownerValue(map["owner"]) ?: return null
        } else if (version == 1L) {
            // Legacy row: signed-out scope, quarantined from
            // every signed-in account.
            ""
        } else {
            return null
        }
        val attempts = count("attempts") ?: return null
        val reported = count("reported") ?: return null
        val failed = count("failed") ?: return null
        val prompt = count("prompt") ?: return null
        val completion = count("completion") ?: return null
        val total = count("total") ?: return null
        val lastAt = countValue(map["lastAt"], MAX_LAST_AT_MS)
            ?: return null
        val partial = if (map.containsKey("partial")) {
            count("partial") ?: return null
        } else if (version == 1L) {
            // Legacy rows never recorded partial reports; count
            // every reported attempt as partial (honest floor).
            reported
        } else {
            return null
        }
        if (attempts < 1L || reported > attempts ||
            failed > attempts || partial > reported
        ) {
            return null
        }
        return UsageBucket(
            day = day,
            providerId = provider.ifBlank { "unknown" },
            model = model,
            keyId = keyId,
            attempts = attempts,
            reportedAttempts = reported,
            failedAttempts = failed,
            promptTokens = prompt,
            completionTokens = completion,
            totalTokens = total,
            lastAtMs = lastAt,
            ownerHash = owner,
            partialAttempts = partial,
        )
    }

    private fun decodeDropped(row: Any?): UsageDropped? {
        val map = row as? Map<*, *> ?: return null
        val day = map["day"] as? String ?: return null
        if (!isValidDay(day)) return null
        val owner = ownerValue(map["owner"]) ?: return null
        val attempts = countValue(map["attempts"], MAX_COUNT)
            ?: return null
        if (attempts < 1L) return null
        return UsageDropped(day, owner, attempts)
    }

    private const val MAX_BLOB_CHARS = 2 * 1024 * 1024
    private const val MAX_COUNT = 1_000_000_000_000L
    private const val MAX_VERSION = 1_000_000L
    /** 2100-01-01T00:00:00Z; a later lastAt is a corrupt row. */
    private const val MAX_LAST_AT_MS = 4_102_444_800_000L
}
