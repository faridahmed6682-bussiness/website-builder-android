package com.farid.websitebuilder.keys

import android.content.Context
import android.content.SharedPreferences
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Key rotation + cooldown state (slice S3), porting the website rules
 * from findings R8 §6:
 *
 * - Selection: least-used first, interleaved across Gmail/account
 *   groups (Gmail1-P1, Gmail2-P1, …, Gmail1-P2…) so one account's
 *   quota is not drained first. Ungrouped keys form their own group.
 *   One key at a time per call; callers pass [excludeIds] to rotate
 *   within a turn after a failure.
 * - 401 → disabled permanently until the user re-enables the key or a
 *   key test succeeds. A later success never auto-revives it.
 * - 429 daily (RPD) → parked until midnight Pacific (RPD resets then,
 *   not at device-local midnight). 429 per-minute/token, and unknown
 *   429 → parked `max(65s, Retry-After)`.
 * - Anything else (5xx / network / timeout) → 60s cooldown.
 * - Success clears RPM/ERROR parks only, never an RPD park or a
 *   401/leaked-key disable. 400/404 never park (not the key's fault).
 * - Pre-send daily budgets (Pacific day): Gemini 500/day per
 *   key/project, so a Gmail group of N project keys has an
 *   N×500/day group budget (unlabeled key = its own group of one);
 *   Groq 1000/day and OpenRouter 50/day shared across all keys of
 *   the provider — rotation does not multiply those. Custom: no
 *   assumed budget. (Two keys from the SAME project in one group
 *   share that project's real quota; the group budget then
 *   over-estimates, and the 429 RPD park is the backstop.)
 *
 * State is persisted per key id (random UUID for new keys, never the key
 * value) in its own encrypted prefs file, so a key parked until
 * midnight Pacific stays parked across process death.
 */
enum class KeyLimitKind { NONE, RPM, RPD, ERROR, DISABLED }

/** Display-safe status for one key (UI + diagnostics). No key value. */
data class KeyStatus(
    val key: MaskedKey,
    val usesToday: Int,
    val cooldownUntilMs: Long,
    val limitKind: KeyLimitKind,
    val lastUsedAtMs: Long,
    /**
     * Persisted pool state for this key was present but
     * undecodable: the key is withheld (DISABLED) until an
     * explicit re-enable / successful test rewrites the row,
     * never silently treated as a fresh, unparked key.
     */
    val corruptState: Boolean = false,
) {
    fun isParked(nowMs: Long): Boolean = cooldownUntilMs > nowMs

    /**
     * A pool DISABLED verdict blocks use even when the store row
     * still reads enabled: recordFailure's store disable can fail
     * (commit/ESP) while the pool verdict lands, and the dead key
     * must not be leased again on the strength of that failure.
     * Only reEnable / a successful explicit test clears it.
     */
    fun isUsable(nowMs: Long): Boolean =
        !corruptState && !key.disabled &&
            limitKind != KeyLimitKind.DISABLED && !isParked(nowMs)
}

/**
 * A leased key for ONE provider call. [value] is for the
 * Authorization header only — never log it. [toString] is redacted.
 *
 * Pass-5 M9: the lease is bound to the account that leased it
 * ([ownerUidHash], "" when leased signed-out/unbound) and stamped
 * with [acquiredAtMs]. The call path MUST re-check
 * [KeyPool.leaseStillValid] immediately before sending — an account
 * switch / sign-out between acquire and send must not burn the
 * previous account's key under the new session — and pass
 * [acquiredAtMs] as the call-start stamp to
 * [KeyPool.recordSuccess] / [KeyPool.recordFailure] so verdict
 * ordering (pass-5 M7) can tell newer parks from older ones. A
 * lease must never be reused across calls or turns.
 */
class KeyLease internal constructor(
    val id: String,
    val provider: KeyProvider,
    val group: String,
    val hint: String,
    val value: String,
    val ownerUidHash: String = "",
    val acquiredAtMs: Long = 0L,
) {
    override fun toString(): String =
        "KeyLease(id=$id, provider=${provider.id}, hint=$hint••••)"
}

internal data class KeyState(
    val usesToday: Int = 0,
    val dayBucket: String = "",
    val lastUsedAtMs: Long = 0L,
    val cooldownUntilMs: Long = 0L,
    val limitKind: KeyLimitKind = KeyLimitKind.NONE,
    /** When the current park was recorded (pass-5 M7 ordering). */
    val parkSetMs: Long = 0L,
    /**
     * When the latest verdict (failure park/disable, success,
     * explicit re-enable/test success) was recorded. Unlike
     * [parkSetMs] it survives a park being cleared, so a late
     * verdict from a call that started before it can be dropped
     * as stale instead of re-parking/re-disabling the key.
     */
    val verdictSetMs: Long = 0L,
    /** Row was present but undecodable: fail closed, never fresh. */
    val corrupt: Boolean = false,
)

/** Pure rotation / timing rules, unit-testable without Android. */
internal object KeyPoolRules {
    val PACIFIC: ZoneId = ZoneId.of("America/Los_Angeles")

    /** Gemini requests/day for ONE key/project. */
    const val GEMINI_DAILY_BUDGET_PER_KEY = 500

    /**
     * Legacy name: the per-key/project budget a Gmail group's
     * budget is built from — see [geminiGroupBudget]. Kept so
     * existing callers/tests keep compiling with the same value.
     */
    const val GEMINI_DAILY_BUDGET_PER_GROUP = GEMINI_DAILY_BUDGET_PER_KEY

    /** Daily budget of a Gmail group holding [keyCount] project keys. */
    fun geminiGroupBudget(keyCount: Int): Int =
        GEMINI_DAILY_BUDGET_PER_KEY * keyCount.coerceAtLeast(1)
    const val GROQ_DAILY_BUDGET_SHARED = 1000
    const val OPENROUTER_DAILY_BUDGET_SHARED = 50

    const val RPM_PARK_MIN_MS = 65_000L
    const val ERROR_COOLDOWN_MS = 60_000L
    const val FORBIDDEN_PARK_MS = 15 * 60_000L

    /** Pacific calendar day, e.g. "2026-12-14" — the RPD bucket. */
    fun pacificDayBucket(nowMs: Long): String =
        Instant.ofEpochMilli(nowMs).atZone(PACIFIC).toLocalDate().toString()

    /** Next midnight in America/Los_Angeles strictly after [nowMs]. */
    fun nextPacificMidnightMs(nowMs: Long): Long {
        val zoned = Instant.ofEpochMilli(nowMs).atZone(PACIFIC)
        return zoned.toLocalDate().plusDays(1).atStartOfDay(PACIFIC)
            .toInstant().toEpochMilli()
    }

    /**
     * Classifies a 429 as daily-quota (RPD) vs per-minute (RPM).
     * [retryAfterSec] over an hour counts as daily. Error text is
     * matched on provider quota-metric names first
     * (GenerateRequestsPerDay… / …PerMinute… / per_day / per_minute /
     * free-models-per-day): a bare "quota exceeded" with no metric is
     * UNKNOWN and parks as RPM (audit L1) — parking a per-minute key
     * until Pacific midnight loses it for the day, while an RPM park
     * on a daily key simply re-parks on the next 429. The error text
     * is inspected in memory only, never stored/logged.
     */
    fun isDailyLimit(
        retryAfterSec: Long?,
        errorText: String?,
        explicitDaily: Boolean? = null,
    ): Boolean {
        // A caller that already classified strictly (health checker)
        // wins outright; it must not smuggle the verdict in as a
        // synthetic "daily" tag in the error text (audit M7/L4).
        if (explicitDaily != null) return explicitDaily
        val text = errorText?.lowercase()
        // Per-minute veto (mirrors HealthClassifier / ApiException):
        // a body can mention the daily quota while the limit
        // actually hit is GenerateRequestsPerMinute…, and the
        // daily markers below used to win that body and park a
        // per-minute key to Pacific midnight. Any explicit
        // per-minute signal decides, whatever else the body (or a
        // long Retry-After, which the RPM park still honours)
        // says. Bare "minute" is not a signal ("retry next
        // minute" beside a PerDay metric stays daily).
        if (text != null && PER_MINUTE_MARKERS.any { it in text }) {
            return false
        }
        // A concrete Retry-After decides alone, as in the health
        // classifier: over an hour is daily-scale, an hour or
        // less is a per-minute-scale wait whatever the body
        // mentions (an RPM park on a truly daily key simply
        // re-parks on the next 429).
        if (retryAfterSec != null) return retryAfterSec > 3600
        if (text == null) return false
        // Metric names only (audit L4): bare "daily"/"rpd" substrings
        // false-positive on per-minute bodies and model names.
        if ("perday" in text || "per_day" in text ||
            "per-day" in text || "requests per day" in text ||
            "quota per day" in text
        ) {
            return true
        }
        return "per day" in text
    }

    private val PER_MINUTE_MARKERS = listOf(
        "per_minute", "per-minute", "perminute", "per minute",
        "requests per minute", "generaterequestsperminute",
        // "limit per day resets each minute" is per-minute prose
        // carrying a bare "per day" marker (audit L7 anchor).
        "each minute",
    )

    /** 403 bodies that mean the key itself is dead, not just denied. */
    private val LEAKED_KEY_MARKERS = listOf(
        "reported as leaked",
        "api key was leaked",
        "key was leaked",
        "leaked api key",
        "api key is blocked",
        "api key was blocked",
        "api key has been blocked",
        "api key is disabled",
        "api key has been disabled",
        "api key was disabled",
    )

    fun isLeakedOrBlockedKey(errorText: String?): Boolean {
        val text = errorText?.lowercase() ?: return false
        return LEAKED_KEY_MARKERS.any { it in text }
    }

    /** Pure failure-matrix decision (audit M8/L2/L12). */
    data class FailureDecision(
        /** True: disable the key permanently (401 / leaked 403). */
        val disable: Boolean,
        val limitKind: KeyLimitKind,
        val cooldownUntilMs: Long,
    )

    fun failureDecision(
        httpCode: Int,
        retryAfterSec: Long?,
        errorText: String?,
        nowMs: Long,
        explicitDaily: Boolean? = null,
    ): FailureDecision = when {
        httpCode == 401 -> FailureDecision(
            disable = true,
            limitKind = KeyLimitKind.DISABLED,
            cooldownUntilMs = 0L,
        )
        httpCode == 403 && isLeakedOrBlockedKey(errorText) -> FailureDecision(
            disable = true,
            limitKind = KeyLimitKind.DISABLED,
            cooldownUntilMs = 0L,
        )
        httpCode == 429 && isDailyLimit(retryAfterSec, errorText, explicitDaily) ->
            FailureDecision(
                disable = false,
                limitKind = KeyLimitKind.RPD,
                cooldownUntilMs = nextPacificMidnightMs(nowMs),
            )
        httpCode == 429 -> FailureDecision(
            disable = false,
            limitKind = KeyLimitKind.RPM,
            cooldownUntilMs = nowMs + maxOf(
                RPM_PARK_MIN_MS,
                // Cap before multiplying: a huge Retry-After must
                // not overflow Long (audit L4).
                (retryAfterSec ?: 0L).coerceIn(0L, 86_400L) * 1000L,
            ),
        )
        httpCode == 403 -> FailureDecision(
            disable = false,
            limitKind = KeyLimitKind.ERROR,
            cooldownUntilMs = nowMs + FORBIDDEN_PARK_MS,
        )
        // 400/404 are request/model faults, not the key's (callers map
        // Gemini API_KEY_INVALID 400 to 401 before recording): no park.
        httpCode == 400 || httpCode == 404 -> FailureDecision(
            disable = false,
            limitKind = KeyLimitKind.NONE,
            cooldownUntilMs = 0L,
        )
        else -> FailureDecision(
            disable = false,
            limitKind = KeyLimitKind.ERROR,
            cooldownUntilMs = nowMs + ERROR_COOLDOWN_MS,
        )
    }

    /**
     * A success clears only RPM/ERROR parks (audit M8): never an RPD
     * park (one in-flight call succeeding after the daily park must
     * not revive a daily-exhausted key) and never a disable.
     */
    fun successClearsPark(kind: KeyLimitKind): Boolean =
        kind == KeyLimitKind.RPM || kind == KeyLimitKind.ERROR

    /**
     * Pass-5 M7: a success clears a park only when the park was set
     * BEFORE the successful call started. A 429 park recorded by a
     * later call that finished first is newer information and must
     * survive an earlier call's late success. [callStartedMs] 0 =
     * legacy caller with no start stamp (clears, old behaviour);
     * [parkSetMs] 0 = pre-ordering row (clears).
     */
    fun successClearsPark(
        kind: KeyLimitKind,
        parkSetMs: Long,
        callStartedMs: Long,
    ): Boolean = successClearsPark(kind) &&
        (callStartedMs <= 0L || parkSetMs <= callStartedMs)

    /**
     * A verdict from a call that STARTED before the latest
     * recorded verdict is stale: a slow call's late 429/401 must
     * not re-park/re-disable a key a newer call already proved
     * good (or the user explicitly re-enabled/tested) meanwhile,
     * and a slow success must not clear/stamp over a newer park
     * or disable. [callStartedMs] 0 = legacy caller with no start
     * stamp (never stale, old behaviour); [verdictSetMs] 0 = no
     * verdict recorded yet. Equal stamps are not stale (same
     * millisecond is not proof of ordering).
     */
    fun verdictIsStale(verdictSetMs: Long, callStartedMs: Long): Boolean =
        callStartedMs > 0L && verdictSetMs > callStartedMs

    /**
     * Strict decode of one persisted state line, or null when the
     * row is corrupt. The old lenient decode coerced negatives,
     * defaulted bad stamps and — worst — turned an unparseable
     * row into a fresh state, resurrecting a parked/disabled key
     * with a zeroed daily counter. Anything our own writer could
     * not have written is corrupt and fails closed in
     * [KeyPool.stateLocked]. Legacy rows stay readable:
     * parkSetMs absent pre-pass-5, verdictSetMs absent pre-slice-F.
     */
    fun parseStateLine(line: String): KeyState? {
        val p = line.split("|")
        if (p.size !in 5..7) return null
        val usesToday = p[0].toIntOrNull()?.takeIf { it >= 0 }
            ?: return null
        // A malformed bucket read as "a different day" and reset
        // the daily counter: only a real Pacific date is valid.
        val bucket = p[1].takeIf {
            runCatching { LocalDate.parse(it) }.isSuccess
        } ?: return null
        val lastUsedAtMs = p[2].toLongOrNull()?.takeIf { it >= 0L }
            ?: return null
        val cooldown = p[3].toLongOrNull()?.takeIf { it >= 0L }
            ?: return null
        val kind = runCatching { KeyLimitKind.valueOf(p[4]) }
            .getOrNull() ?: return null
        val parkSetMs = if (p.size >= 6) {
            p[5].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        } else {
            0L
        }
        val verdictSetMs = if (p.size >= 7) {
            p[6].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        } else {
            0L
        }
        // NONE/DISABLED with a cooldown parked invisibly and
        // recordSuccess never cleared it (audit L7): our writer
        // never emits the pair, so it is corrupt, not a park to
        // normalise away. A timed kind with no cooldown is just
        // an expired park and normalises to NONE.
        if ((kind == KeyLimitKind.NONE ||
                kind == KeyLimitKind.DISABLED) && cooldown != 0L
        ) {
            return null
        }
        val expiredPark = cooldown == 0L &&
            kind != KeyLimitKind.NONE && kind != KeyLimitKind.DISABLED
        return KeyState(
            usesToday = usesToday,
            dayBucket = bucket,
            lastUsedAtMs = lastUsedAtMs,
            cooldownUntilMs = cooldown,
            limitKind = if (expiredPark) KeyLimitKind.NONE else kind,
            parkSetMs = if (expiredPark) 0L else parkSetMs,
            verdictSetMs = verdictSetMs,
        )
    }

    /**
     * Pass-5 M7: a failure verdict must never move an unexpired
     * park's expiry EARLIER (a 500's 60 s overwriting a 403's
     * 15-minute park, a generic error shortening a long
     * Retry-After RPM park) unless it disables the key. Returns
     * true when the existing park should be kept as-is.
     */
    fun existingParkSurvivesFailure(
        existingKind: KeyLimitKind,
        existingUntilMs: Long,
        decision: FailureDecision,
        nowMs: Long,
    ): Boolean = !decision.disable && (
        // A DISABLED verdict has no expiry (cooldown 0): a weaker
        // later failure must never overwrite it with a timed park
        // that then lapses and revives a dead/leaked key whose
        // store disable failed to land.
        existingKind == KeyLimitKind.DISABLED ||
            (existingKind != KeyLimitKind.NONE &&
                existingUntilMs > nowMs &&
                existingUntilMs >= decision.cooldownUntilMs)
        )

    /**
     * Park surviving a successful explicit test (audit M7): a
     * models-endpoint 200 proves the key is alive (clear disable /
     * RPM / ERROR) but NOT that daily generation quota is back, so
     * an unexpired RPD park is preserved. Returns
     * (limitKind, cooldownUntilMs) to store.
     */
    fun parkAfterTestSuccess(
        kind: KeyLimitKind,
        cooldownUntilMs: Long,
        nowMs: Long,
    ): Pair<KeyLimitKind, Long> =
        if (kind == KeyLimitKind.RPD && cooldownUntilMs > nowMs) {
            KeyLimitKind.RPD to cooldownUntilMs
        } else {
            KeyLimitKind.NONE to 0L
        }

    data class Candidate(
        val id: String,
        val group: String,
        val usesToday: Int,
        val lastUsedAtMs: Long,
    )

    /**
     * Orders candidates least-used first, interleaved across Gmail
     * groups: within a group by (usesToday, lastUsedAtMs); groups
     * are round-robined so a group's second key is only reached
     * after every other group's first (Gmail1-P1, Gmail2-P1, …,
     * Gmail1-P2). Blank group = the key is its own group.
     *
     * Group order is by AVERAGE uses per key in the group, not by
     * head-key usage: [KeyPool.acquire] takes only the first
     * candidate and then recomputes, and head-only ordering let
     * the same Gmail win again on the next acquire (its new head
     * was still unused), draining one Gmail's projects before
     * touching the next. Average ordering makes sequential
     * acquires interleave Gmail-wise and spreads load in
     * proportion to group size, matching the per-key budget.
     */
    fun orderCandidates(candidates: List<Candidate>): List<String> {
        val byGroup = candidates.groupBy {
            it.group.trim().lowercase().ifBlank { it.id }
        }
            .values
            .map { group ->
                group.sortedWith(compareBy({ it.usesToday }, { it.lastUsedAtMs }, { it.id }))
            }
            .sortedWith { a, b ->
                // Compare average uses/key without floating point:
                // aTotal/aSize vs bTotal/bSize.
                val aTotal = a.sumOf { it.usesToday.toLong() }
                val bTotal = b.sumOf { it.usesToday.toLong() }
                val byAverage = (aTotal * b.size).compareTo(bTotal * a.size)
                if (byAverage != 0) {
                    byAverage
                } else {
                    compareBy<List<Candidate>>(
                        { it.first().usesToday },
                        // Least-recently-used Gmail first, so a
                        // recomputed order does not hand the next
                        // acquire back to the Gmail just used.
                        { group -> group.maxOf { it.lastUsedAtMs } },
                        { it.first().lastUsedAtMs },
                        { it.first().id },
                    ).compare(a, b)
                }
            }
        val ordered = mutableListOf<String>()
        var index = 0
        while (ordered.size < candidates.size) {
            for (group in byGroup) {
                if (index < group.size) ordered += group[index].id
            }
            index++
        }
        return ordered
    }

    private fun groupKeyOf(candidate: Candidate): String =
        candidate.group.trim().lowercase().ifBlank { candidate.id }

    /**
     * Sequential-acquire interleave guard: when the ordered head
     * belongs to the Gmail group leased last time ([lastGroupKey])
     * and another group is tied on average uses, lease that other
     * group instead. Pure ordering cannot guarantee alternation
     * when uses and millisecond timestamps all tie (fast acquires
     * share a timestamp, and the id tiebreak is arbitrary), so
     * [KeyPool.acquire] remembers the last group leased. A group
     * that is strictly least-used still wins — fairness first,
     * alternation only breaks ties.
     */
    fun pickInterleaved(
        candidates: List<Candidate>,
        orderedIds: List<String>,
        lastGroupKey: String,
    ): String {
        val firstId = orderedIds.first()
        if (lastGroupKey.isBlank()) return firstId
        val byId = candidates.associateBy { it.id }
        val firstGroup = byId[firstId]?.let { groupKeyOf(it) }
            ?: return firstId
        if (firstGroup != lastGroupKey) return firstId
        val otherId = orderedIds.firstOrNull { id ->
            byId[id]?.let { groupKeyOf(it) } != firstGroup
        } ?: return firstId
        val otherGroup = groupKeyOf(byId.getValue(otherId))
        fun totalAndSize(groupKey: String): Pair<Long, Int> {
            val group = candidates.filter { groupKeyOf(it) == groupKey }
            return group.sumOf { it.usesToday.toLong() } to group.size
        }
        val (firstTotal, firstSize) = totalAndSize(firstGroup)
        val (otherTotal, otherSize) = totalAndSize(otherGroup)
        // Other group tied or ahead on average uses: rotate to it.
        return if (otherTotal * firstSize <= firstTotal * otherSize) {
            otherId
        } else {
            firstId
        }
    }

    /** Per-Gmail/group usage totals for one provider (display-safe). */
    data class GroupUsage(
        val provider: KeyProvider,
        /** Display group label; "" = unlabelled keys. */
        val group: String,
        val keyCount: Int,
        val usableCount: Int,
        val disabledCount: Int,
        val parkedCount: Int,
        val usesToday: Int,
        /**
         * Requests left today in this group, or null when the
         * provider budget is shared provider-wide (Groq/OpenRouter)
         * or unassumed (Custom/Jina) and cannot be split per Gmail.
         * Gemini: what [KeyPool.acquire] could still lease from
         * this group today — per-key remainders of enabled keys
         * (disabled keys lend no budget; an RPD-parked key has no
         * daily quota left whatever its counter says), capped by
         * the group's N×500 headroom.
         */
        val remainingToday: Int?,
    )

    /**
     * Gmail-wise usage aggregation over [statuses]: one row per
     * (provider, group), groups matched case-insensitively with
     * the first-seen display label kept, unlabelled keys in one
     * "" row per provider. Sorted by provider, then group label
     * (unlabelled last), so a 30-Gmail pool reads as a stable list.
     */
    fun groupUsage(
        statuses: List<KeyStatus>,
        nowMs: Long,
    ): List<GroupUsage> {
        // Shared provider-wide budgets are spent by every key of
        // the provider in [statuses], disabled ones included
        // (they consumed quota before being disabled): once spent,
        // no group of that provider has a usable key, however
        // fresh its own keys look. Callers pass the provider's
        // whole pool (Keys/Usage screens do).
        fun sharedBudgetExhausted(provider: KeyProvider): Boolean {
            val budget = when (provider) {
                KeyProvider.GROQ -> GROQ_DAILY_BUDGET_SHARED
                KeyProvider.OPENROUTER -> OPENROUTER_DAILY_BUDGET_SHARED
                else -> return false
            }
            val own = statuses.filter { it.key.provider == provider }
            // Corrupt state: that key's usesToday is unknown, so
            // the shared budget cannot be verified and acquire
            // refuses EVERY key of the provider — counting the
            // healthy neighbours usable here promised leases
            // acquire would never grant.
            if (own.any { it.corruptState }) return true
            return own.sumOf { it.usesToday.coerceAtLeast(0) } >= budget
        }
        return statuses
            .groupBy {
                it.key.provider to
                    it.key.group.trim().lowercase().ifBlank { "" }
            }
            .map { (providerAndGroup, keys) ->
                val provider = providerAndGroup.first
                fun effectivelyDisabled(status: KeyStatus): Boolean =
                    status.key.disabled ||
                        status.limitKind == KeyLimitKind.DISABLED ||
                        // Corrupt state is withheld exactly like a
                        // disable (acquire excludes it from the
                        // Gemini group budget): it must not lend
                        // remaining-today headroom either.
                        status.corruptState
                // Gemini group budget exactly as acquire computes
                // it: enabled keys only, uses and size alike.
                val enabled = keys.filter { !effectivelyDisabled(it) }
                val enabledUses = enabled.sumOf {
                    it.usesToday.coerceAtLeast(0)
                }
                val groupHeadroom = when {
                    provider != KeyProvider.GEMINI -> 0
                    // Unlabelled keys are each their OWN group of
                    // one in acquire, however this row aggregates
                    // them for display: no shared cap applies, or
                    // one over-spent key would zero the row while
                    // its unlabelled neighbours still lease.
                    providerAndGroup.second.isBlank() -> Int.MAX_VALUE
                    else -> (geminiGroupBudget(enabled.size) - enabledUses)
                        .coerceAtLeast(0)
                }
                GroupUsage(
                    provider = provider,
                    group = keys.firstOrNull {
                        it.key.group.isNotBlank()
                    }?.key?.group?.trim() ?: "",
                    keyCount = keys.size,
                    usableCount = if (sharedBudgetExhausted(provider)) {
                        0
                    } else {
                        keys.count { status ->
                            status.isUsable(nowMs) &&
                                (provider != KeyProvider.GEMINI ||
                                    (status.usesToday <
                                        GEMINI_DAILY_BUDGET_PER_KEY &&
                                        groupHeadroom > 0))
                        }
                    },
                    disabledCount = keys.count { effectivelyDisabled(it) },
                    parkedCount = keys.count {
                        !effectivelyDisabled(it) && it.isParked(nowMs)
                    },
                    usesToday = keys.sumOf {
                        it.usesToday.coerceAtLeast(0)
                    },
                    remainingToday = if (provider == KeyProvider.GEMINI) {
                        minOf(
                            enabled
                                .filter {
                                    // Daily quota proven gone by the
                                    // RPD park; the counter alone
                                    // would promise requests the
                                    // provider already refused.
                                    !(it.limitKind == KeyLimitKind.RPD &&
                                        it.isParked(nowMs))
                                }
                                .sumOf { status ->
                                    (GEMINI_DAILY_BUDGET_PER_KEY -
                                        status.usesToday.coerceAtLeast(0))
                                        .coerceAtLeast(0)
                                },
                            groupHeadroom,
                        )
                    } else {
                        null
                    },
                )
            }
            .sortedWith(
                compareBy(
                    { it.provider.id },
                    { it.group.isBlank() },
                    { it.group.lowercase() },
                )
            )
    }
}

class KeyPool internal constructor(
    private val store: KeyStore,
    private val prefsProvider: () -> SharedPreferences,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    constructor(
        context: Context,
        store: KeyStore,
        nowMs: () -> Long = System::currentTimeMillis,
    ) : this(
        store,
        { encryptedPrefs(context.applicationContext, PREFS_FILE) },
        nowMs,
    )

    // Per-access (audit M6): a recovered ESP instance must replace
    // a memory-only / read-failed fallback without a restart.
    private val prefs: SharedPreferences get() = prefsProvider()

    // Process-wide, not per-instance: several KeyPool instances share
    // this state file (App, Keys screen, health checker), and
    // acquire's count-the-use-immediately only spreads parallel
    // callers if they actually exclude each other. Lock order is
    // always pool -> store (recordFailure/reEnable call into the
    // store while holding this lock); nothing takes them in reverse.
    private val lock: Any get() = sharedLock

    /** True when pool-state storage had to be reset (audit M3). */
    val storageWasReset: Boolean get() = encryptedPrefsWasReset(PREFS_FILE)

    /**
     * True when pool state would vanish on process death (M3).
     * Resolves [prefs] first so a due ESP recovery retry runs
     * (pass-5 M8); call off the main thread.
     */
    val storageIsMemoryOnly: Boolean
        get() = prefs is MemoryPrefs ||
            encryptedPrefsIsMemoryOnly(PREFS_FILE)

    /** UI showed the reset warning; do not warn forever (M6). */
    fun acknowledgeStorageReset() = encryptedPrefsAcknowledgeReset(PREFS_FILE)

    init {
        // Drop state rows for deleted keys (audit L10) so a re-added
        // key cannot resurrect an old park / usesToday. Once per
        // process, on IO (audits M6/L3): the first construction may
        // be on the main thread and must not decrypt both files
        // there. A failed/read-failed prune resets the flag so a
        // later construction retries instead of never pruning.
        if (prunedOnce.compareAndSet(false, true)) {
            pruneExecutor.execute {
                if (!runCatching { prune() }.getOrDefault(false)) {
                    prunedOnce.set(false)
                }
            }
        }
    }

    /**
     * Picks the next usable key for [provider] and counts the use
     * immediately (so parallel callers spread across keys instead of
     * all leasing the same least-used key). Returns null when every
     * key is disabled, parked, excluded, or over its daily budget —
     * the caller then falls to the next model/provider/lane.
     */
    fun acquire(
        provider: KeyProvider,
        excludeIds: Set<String> = emptySet(),
    ): KeyLease? = synchronized(lock) {
        // Audit H2: unreadable pool state is not "no parks" — leasing
        // over it could burn a daily-parked/disabled key.
        if (safeAllOrNull() == null) return null
        val now = nowMs()
        val bucket = KeyPoolRules.pacificDayBucket(now)
        val stored = store.allStored(provider)
        val states = stored.associate { it.id to stateLocked(it.id, bucket) }

        // Shared provider-wide daily budgets (Groq/OpenRouter).
        val sharedBudget = when (provider) {
            KeyProvider.GROQ -> KeyPoolRules.GROQ_DAILY_BUDGET_SHARED
            KeyProvider.OPENROUTER -> KeyPoolRules.OPENROUTER_DAILY_BUDGET_SHARED
            else -> null
        }
        // Corrupt state fail-closed: a corrupt row's usesToday is
        // unknown, so a shared provider-wide budget (Groq/
        // OpenRouter) cannot be verified while one exists — no
        // key of that provider leases. Gemini's per-key/group
        // caps still bound the other keys exactly, so only the
        // corrupt key itself is withheld there (below).
        if (sharedBudget != null && states.values.any { it.corrupt }) {
            return null
        }
        if (sharedBudget != null &&
            states.values.sumOf { it.usesToday } >= sharedBudget
        ) {
            return null
        }

        // Gemini budget is per key/project: a Gmail group of N
        // project keys may spend N×500/day in total, and no single
        // key more than 500/day. An unlabeled key is its own
        // group of one. Disabled keys do not lend their budget
        // (pool DISABLED verdicts included).
        val geminiGroups: Map<String, Pair<Int, Int>> =
            if (provider == KeyProvider.GEMINI) {
                stored.filter {
                    !it.disabled &&
                        states[it.id]?.limitKind != KeyLimitKind.DISABLED
                }
                    .groupBy { it.group.trim().lowercase().ifBlank { it.id } }
                    .mapValues { (_, keys) ->
                        keys.sumOf { states[it.id]?.usesToday ?: 0 } to
                            keys.size
                    }
            } else {
                emptyMap()
            }

        val eligible = stored.filter { key ->
            val state = states.getValue(key.id)
            val groupKey = key.group.trim().lowercase().ifBlank { key.id }
            val (groupUses, groupKeys) = geminiGroups[groupKey] ?: (0 to 1)
            !key.disabled && !state.corrupt &&
                // Pool DISABLED verdict whose store disable failed
                // to land: still never lease (see KeyStatus.isUsable).
                state.limitKind != KeyLimitKind.DISABLED &&
                key.id !in excludeIds &&
                state.cooldownUntilMs <= now &&
                (provider != KeyProvider.GEMINI ||
                    (state.usesToday <
                        KeyPoolRules.GEMINI_DAILY_BUDGET_PER_KEY &&
                        groupUses <
                        KeyPoolRules.geminiGroupBudget(groupKeys)))
        }
        if (eligible.isEmpty()) return null

        val candidates = eligible.map { key ->
            val state = states.getValue(key.id)
            KeyPoolRules.Candidate(
                id = key.id,
                group = key.group,
                usesToday = state.usesToday,
                lastUsedAtMs = state.lastUsedAtMs,
            )
        }
        val orderedIds = KeyPoolRules.orderCandidates(candidates)
        val chosenId = KeyPoolRules.pickInterleaved(
            candidates,
            orderedIds,
            lastAcquiredGroup[provider] ?: "",
        )
        val chosen = eligible.first { it.id == chosenId }
        val state = states.getValue(chosen.id)
        // Count-the-use is what spreads parallel callers and
        // enforces the daily budget: if that write fails, leasing
        // anyway would hand the same key to every parallel caller
        // uncounted. Fail closed like unreadable state (H2); the
        // caller falls to the next lane instead.
        val counted = saveLocked(
            chosen.id,
            state.copy(
                usesToday = state.usesToday + 1,
                dayBucket = bucket,
                lastUsedAtMs = now,
            ),
        )
        if (!counted) return null
        lastAcquiredGroup[provider] =
            chosen.group.trim().lowercase().ifBlank { chosen.id }
        KeyLease(
            id = chosen.id,
            provider = chosen.provider,
            group = chosen.group,
            hint = KeyCodec.hintFor(chosen.provider, chosen.value),
            value = chosen.value,
            ownerUidHash = chosen.ownerUidHash,
            acquiredAtMs = now,
        )
    }

    /**
     * Pass-5 M9: true only while [lease] still belongs to the
     * current session — no scope-block pending, and the session uid
     * hash still equals the lease's owner hash. The call path
     * (Wiring recording interceptor) must check this immediately
     * before sending and refuse/re-pick when false, so an account
     * switch between acquire and send never burns the previous
     * account's key. Unreadable session state fails closed.
     */
    fun leaseStillValid(lease: KeyLease): Boolean {
        if (store.isScopeBlocked()) return false
        val sessionHash = store.currentSessionUidHash() ?: return false
        return sessionHash == lease.ownerUidHash
    }

    /**
     * True if at least one key for [provider] could be leased now —
     * same eligibility as [acquire], daily budgets included (a key
     * that is merely not parked but over budget cannot be leased).
     */
    fun hasUsable(provider: KeyProvider): Boolean {
        // Same fail-closed rule as acquire (H2): unreadable pool
        // state reads as "no parks, no uses" in statuses(), so
        // without this a daily-parked/disabled key reported usable
        // and free-lane policy / routing trusted it.
        if (safeAllOrNull() == null) return false
        val now = nowMs()
        val all = statuses(provider)
        val sharedBudget = when (provider) {
            KeyProvider.GROQ -> KeyPoolRules.GROQ_DAILY_BUDGET_SHARED
            KeyProvider.OPENROUTER -> KeyPoolRules.OPENROUTER_DAILY_BUDGET_SHARED
            else -> null
        }
        // Mirror acquire: corrupt state makes a shared budget
        // unverifiable, so nothing of that provider is usable.
        if (sharedBudget != null && all.any { it.corruptState }) {
            return false
        }
        if (sharedBudget != null && all.sumOf { it.usesToday } >= sharedBudget) {
            return false
        }
        val geminiGroups: Map<String, Pair<Int, Int>> =
            if (provider == KeyProvider.GEMINI) {
                all.filter {
                    !it.key.disabled &&
                        it.limitKind != KeyLimitKind.DISABLED
                }
                    .groupBy {
                        it.key.group.trim().lowercase()
                            .ifBlank { it.key.id }
                    }
                    .mapValues { (_, keys) ->
                        keys.sumOf { it.usesToday } to keys.size
                    }
            } else {
                emptyMap()
            }
        return all.any { status ->
            val groupKey = status.key.group.trim().lowercase()
                .ifBlank { status.key.id }
            val (groupUses, groupKeys) = geminiGroups[groupKey] ?: (0 to 1)
            status.isUsable(now) &&
                (provider != KeyProvider.GEMINI ||
                    (status.usesToday <
                        KeyPoolRules.GEMINI_DAILY_BUDGET_PER_KEY &&
                        groupUses <
                        KeyPoolRules.geminiGroupBudget(groupKeys)))
        }
    }

    fun statuses(provider: KeyProvider? = null): List<KeyStatus> =
        synchronized(lock) {
            val now = nowMs()
            val bucket = KeyPoolRules.pacificDayBucket(now)
            store.allStored(provider)
                // Gmail-wise order: provider, then group label
                // (unlabelled last), then oldest first — a 300+-key
                // list reads as Gmail sections, not add order.
                .sortedWith(
                    compareBy(
                        { it.provider.id },
                        { it.group.isBlank() },
                        { it.group.trim().lowercase() },
                        { it.addedAtMs },
                        { it.id },
                    )
                )
                .map { key ->
                    val state = stateLocked(key.id, bucket)
                    KeyStatus(
                        key = key.masked(),
                        usesToday = state.usesToday,
                        cooldownUntilMs = state.cooldownUntilMs,
                        limitKind = when {
                            key.disabled -> KeyLimitKind.DISABLED
                            // Pool disable verdict that never landed
                            // in the store: surface it, or the key
                            // reads Active while acquire refuses it.
                            state.limitKind == KeyLimitKind.DISABLED ->
                                KeyLimitKind.DISABLED
                            state.cooldownUntilMs > now -> state.limitKind
                            else -> KeyLimitKind.NONE
                        },
                        lastUsedAtMs = state.lastUsedAtMs,
                        corruptState = state.corrupt,
                    )
                }
        }

    /**
     * Per-Gmail/group usage totals (keys, usable, uses today,
     * Gemini requests left) for the Keys/Usage screens.
     */
    internal fun groupUsage(
        provider: KeyProvider? = null,
    ): List<KeyPoolRules.GroupUsage> =
        KeyPoolRules.groupUsage(statuses(provider), nowMs())

    /**
     * Records a successful call: clears an RPM/ERROR park only.
     * Never clears an RPD park or a 401/manual disable (audit M8);
     * those need the Pacific-midnight expiry, [reEnable], or a
     * successful explicit key test via [recordTestSuccess].
     */
    /**
     * [callStartedMs] is when the successful call started (the
     * lease's acquiredAtMs): a park recorded after that by a later
     * call is newer and survives (pass-5 M7). Returns the commit
     * result when a park was cleared (pass-5 L4), true otherwise.
     */
    fun recordSuccess(id: String, callStartedMs: Long = 0L): Boolean =
        synchronized(lock) {
            if (store.existsAnywhere(id) != true) return false // deleted/unreadable: no orphan row (L5/M4)
            if (safeAllOrNull() == null) return false // unreadable state: never overwrite a park (H2)
            val now = nowMs()
            val bucket = KeyPoolRules.pacificDayBucket(now)
            val state = stateLocked(id, bucket)
            // Corrupt row: a routine success must not rewrite it
            // into a fresh usable state (fail closed; explicit
            // re-enable/test is the recovery path).
            if (state.corrupt) return false
            // Stale success (call started before the latest
            // verdict): it must neither clear a newer park nor
            // stamp over a newer disable/park.
            if (KeyPoolRules.verdictIsStale(
                    state.verdictSetMs, callStartedMs,
                )
            ) {
                return true
            }
            val clears = KeyPoolRules.successClearsPark(
                state.limitKind, state.parkSetMs, callStartedMs,
            ) && state.cooldownUntilMs != 0L
            // Stamp the verdict even when no park was cleared:
            // without it a slower call's late failure (started
            // before this success) would re-park a proven-good
            // key. Apply(), like use-counting: losing the stamp
            // to process death only re-opens that narrow race.
            saveLocked(
                id,
                state.copy(
                    cooldownUntilMs = if (clears) 0L
                    else state.cooldownUntilMs,
                    limitKind = if (clears) KeyLimitKind.NONE
                    else state.limitKind,
                    parkSetMs = if (clears) 0L else state.parkSetMs,
                    verdictSetMs = maxOf(now, state.verdictSetMs),
                ),
            )
        }

    /**
     * Counts a test/health probe against today's budget (audit L2):
     * probes reach the provider and burn quota, so pre-send budgets
     * must include them. Does not lease or park the key.
     *
     * WIRING (health/ApiHealthChecker.applyKeyVerdict, audit M7):
     * call `keyPool.recordProbe(key.id)` for every probe that reached
     * the provider (httpStatus != 0), pass the scrubbed snippet as
     * `errorText` on FORBIDDEN_403 so a leaked key disables instead
     * of parking 15 min forever, and pass `explicitDaily = daily`
     * (dropping the synthetic "daily quota exceeded" tag) on
     * QUOTA_429.
     */
    fun recordProbe(id: String) {
        synchronized(lock) {
            if (store.existsAnywhere(id) != true) return // deleted/unreadable: no orphan row (L5/M4)
            if (safeAllOrNull() == null) return // unreadable state: never overwrite a park (H2)
            val now = nowMs()
            val bucket = KeyPoolRules.pacificDayBucket(now)
            val state = stateLocked(id, bucket)
            // Never rewrite a corrupt row into a fresh one just
            // to count a probe (fail closed).
            if (state.corrupt) return
            saveLocked(
                id,
                state.copy(
                    usesToday = state.usesToday + 1,
                    dayBucket = bucket,
                    lastUsedAtMs = now,
                ),
            )
        }
    }

    /**
     * Records a failed call and applies the R8 failure matrix.
     * [httpCode] 0 means network error / timeout (no response).
     * [errorText] is used only to classify a 429/403 in memory; it is
     * never stored or logged (callers should pass a scrubbed snippet).
     * [explicitDaily] lets a strict caller classifier decide the
     * daily-vs-minute verdict directly.
     */
    /**
     * Returns false when the verdict could not be recorded /
     * committed (pass-5 L4) so callers can tell a failed durable
     * park from success. A stale verdict ([callStartedMs] before
     * the latest recorded verdict) is dropped and reports true:
     * the newer verdict already on record is the outcome.
     */
    fun recordFailure(
        id: String,
        httpCode: Int,
        retryAfterSec: Long? = null,
        errorText: String? = null,
        explicitDaily: Boolean? = null,
        callStartedMs: Long = 0L,
    ): Boolean = synchronized(lock) {
        if (store.existsAnywhere(id) != true) return false // deleted/unreadable: no orphan row (L5/M4)
        if (safeAllOrNull() == null) return false // unreadable state: never overwrite a park (H2)
        val now = nowMs()
        val bucket = KeyPoolRules.pacificDayBucket(now)
        val state = stateLocked(id, bucket)
        val decision = KeyPoolRules.failureDecision(
            httpCode, retryAfterSec, errorText, now, explicitDaily,
        )
        if (decision.limitKind == KeyLimitKind.NONE) {
            // 400/404: not the key's fault, leave state untouched.
            return true
        }
        // Stale failure: the call started before the latest
        // verdict (a newer success, re-enable or test), so its
        // late 429/401 must not re-park/re-disable the key.
        if (KeyPoolRules.verdictIsStale(
                state.verdictSetMs, callStartedMs,
            )
        ) {
            return true
        }
        // Pass-5 M7: a weaker/later failure must not shorten ANY
        // unexpired park (RPD included), not just daily parks.
        if (KeyPoolRules.existingParkSurvivesFailure(
                state.limitKind, state.cooldownUntilMs, decision, now,
            )
        ) {
            return true
        }
        var ok = true
        if (decision.disable) {
            // Invalid / leaked key: disabled until re-enabled.
            ok = store.setDisabled(id, true)
        }
        // Committed (audit M4): a park/disable lost to process
        // death resurrects a daily-exhausted or leaked key.
        val saved = saveLocked(
            id,
            state.copy(
                cooldownUntilMs = decision.cooldownUntilMs,
                limitKind = decision.limitKind,
                parkSetMs = now,
                verdictSetMs = maxOf(now, state.verdictSetMs),
                // A disable verdict is the one routine write that
                // may replace a corrupt row: it lands as a known
                // DISABLED state, never as a revived key. Weaker
                // decisions never reach here over corrupt state
                // (the DISABLED sentinel park survives them).
                corrupt = false,
            ),
            durable = true,
        )
        ok && saved
    }

    /**
     * Explicit user re-enable: clears disable + any park.
     * Returns commit success (pass-5 L4).
     */
    fun reEnable(id: String): Boolean = synchronized(lock) {
        if (store.existsAnywhere(id) != true) return false // deleted/unreadable: no orphan row (L5/M4)
        if (safeAllOrNull() == null) return false // unreadable state: never overwrite a park (H2)
        val enabled = store.setDisabled(id, false)
        val now = nowMs()
        val bucket = KeyPoolRules.pacificDayBucket(now)
        val state = stateLocked(id, bucket)
        // Explicit user action: also the recovery path for a
        // corrupt row, and stamped so a late verdict from a call
        // started before the re-enable cannot undo it. Stamp
        // `now`, never maxOf with a stored stamp: inheriting a
        // future verdictSetMs would keep every later verdict
        // stale and defeat the recovery just performed.
        val saved = saveLocked(
            id,
            state.copy(
                cooldownUntilMs = 0L,
                limitKind = KeyLimitKind.NONE,
                parkSetMs = 0L,
                verdictSetMs = now,
                corrupt = false,
            ),
            durable = true,
        )
        enabled && saved
    }

    /**
     * A successful explicit key test revives even a 401-disabled key
     * (R8: disabled "until user re-enables / key test succeeds"),
     * but preserves an unexpired RPD park (audit M7): the test
     * endpoint answering 200 does not prove daily quota is back.
     * Manual re-enable ([reEnable]) still clears everything.
     */
    /**
     * Returns commit success (pass-5 L4). [callStartedMs] is when
     * the test probe started: a test that started before the
     * latest verdict (e.g. a real call disabled the key while the
     * probe was in flight) is stale and must not revive it.
     */
    fun recordTestSuccess(
        id: String,
        callStartedMs: Long = 0L,
    ): Boolean = synchronized(lock) {
        if (store.existsAnywhere(id) != true) return false
        if (safeAllOrNull() == null) return false
        val now = nowMs()
        val bucket = KeyPoolRules.pacificDayBucket(now)
        val state = stateLocked(id, bucket)
        if (KeyPoolRules.verdictIsStale(
                state.verdictSetMs, callStartedMs,
            )
        ) {
            return true
        }
        val enabled = store.setDisabled(id, false)
        val (kind, until) = KeyPoolRules.parkAfterTestSuccess(
            state.limitKind, state.cooldownUntilMs, now,
        )
        val saved = saveLocked(
            id,
            state.copy(
                cooldownUntilMs = until,
                limitKind = kind,
                // Preserved RPD park keeps its set stamp; a cleared
                // park has none (pass-5 M7).
                parkSetMs = if (until > 0L) state.parkSetMs else 0L,
                // Stamp `now`, not maxOf with the stored stamp:
                // a future verdictSetMs must not be inherited by
                // the recovery (see reEnable / stateLocked).
                verdictSetMs = now,
                // Explicit test success is a recovery path for a
                // corrupt row (the key just proved itself alive).
                corrupt = false,
            ),
            durable = true,
        )
        enabled && saved
    }

    /** Drops persisted state for a key that was deleted from the store. */
    fun forget(id: String) {
        synchronized(lock) {
            runCatching { prefs.edit().remove(prefKey(id)).commit() }
        }
    }

    /**
     * Removes state rows whose key no longer exists. Quarantined
     * keys count as live (their park must survive until the owner
     * returns). Committed, not apply() (audit L5).
     */
    fun prune(): Boolean = synchronized(lock) {
        // Audit H2 fail-closed: unreadable key rows are not "no
        // keys" — pruning then would commit away every park/uses
        // row. Same for an unreadable state file.
        val liveIds = store.knownIds() ?: return false
        val all = safeAllOrNull() ?: return false
        val candidates = all.keys
            .filter { it.startsWith("s:") && it.removePrefix("s:") !in liveIds }
        if (candidates.isEmpty()) return true
        // Pass-5 L4: re-check each candidate and commit under the
        // store lock — a key added (and probed) between the
        // knownIds snapshot and this commit must not have its fresh
        // state row deleted as an orphan. Unreadable re-check
        // (null) keeps the row.
        store.withSharedLock {
            val orphans = candidates.filter { name ->
                store.existsAnywhere(name.removePrefix("s:")) == false
            }
            if (orphans.isEmpty()) {
                true
            } else {
                val editor = prefs.edit()
                orphans.forEach { editor.remove(it) }
                runCatching { editor.commit() }.getOrDefault(false)
            }
        }
    }

    /** All state rows, or null when the read threw (audit H2). */
    private fun safeAllOrNull(): Map<String, *>? =
        runCatching { prefs.all }
            .onFailure { encryptedPrefsMarkReset(PREFS_FILE) }
            .getOrNull()

    private fun prefKey(id: String): String = "s:$id"

    // State line: usesToday|dayBucket|lastUsedAtMs|cooldownUntilMs|
    // limitKind|parkSetMs|verdictSetMs (trailing stamps absent in
    // older rows). A present-but-undecodable row is CORRUPT and
    // fails closed as DISABLED — never as a fresh state, which
    // resurrected parked/disabled keys with zeroed counters.
    // Only a genuinely absent row is fresh.
    private fun stateLocked(id: String, currentBucket: String): KeyState {
        fun corrupt() = KeyState(
            dayBucket = currentBucket,
            limitKind = KeyLimitKind.DISABLED,
            corrupt = true,
        )
        val read = runCatching { prefs.getString(prefKey(id), null) }
            .onFailure { encryptedPrefsMarkReset(PREFS_FILE) }
        if (read.isFailure) return corrupt()
        val line = read.getOrNull() ?: run {
            // Null string but the name exists: a type-corrupt
            // value (real prefs throw above; MemoryPrefs reads
            // it as absent). Present-but-unreadable is corrupt.
            val present = runCatching { prefs.contains(prefKey(id)) }
                .getOrElse { return corrupt() }
            return if (present) {
                corrupt()
            } else {
                KeyState(dayBucket = currentBucket)
            }
        }
        val parsed = KeyPoolRules.parseStateLine(line)
            ?: return corrupt()
        // A verdict stamp in the future (clock skew / corrupt
        // row) is untrustworthy ordering evidence: left in place
        // it made every real verdict stale — recordTestSuccess
        // refused to revive, and reEnable's maxOf(now, future)
        // re-stamped the future, defeating recovery until that
        // date. Clamp it to no stamp; the park/disable state
        // itself is untouched and stays fail-closed.
        val sane = if (parsed.verdictSetMs > nowMs()) {
            parsed.copy(verdictSetMs = 0L)
        } else {
            parsed
        }
        // New Pacific day: daily counters reset; an RPD park whose
        // expiry has passed is simply over (checked against now).
        return if (sane.dayBucket != currentBucket) {
            sane.copy(usesToday = 0, dayBucket = currentBucket)
        } else {
            sane
        }
    }

    /**
     * Returns commit success for durable writes (pass-5 L4: a
     * failed durable park/disable must be distinguishable from
     * success); apply() writes report true once queued.
     */
    private fun saveLocked(
        id: String,
        state: KeyState,
        durable: Boolean = false,
    ): Boolean {
        val line = listOf(
            state.usesToday.toString(),
            state.dayBucket,
            state.lastUsedAtMs.toString(),
            state.cooldownUntilMs.toString(),
            state.limitKind.name,
            state.parkSetMs.toString(),
            state.verdictSetMs.toString(),
        ).joinToString("|")
        // Guarded (audit M4): an ESP encrypt throw must not
        // propagate into acquire/record callers. Park/disable
        // transitions commit; use-counting applies (loss on crash
        // only undercounts today's uses by the in-flight calls).
        return runCatching {
            val editor = prefs.edit().putString(prefKey(id), line)
            if (durable) editor.commit() else { editor.apply(); true }
        }.getOrDefault(false)
    }

    private companion object {
        const val PREFS_FILE = "wba_key_pool_state_encrypted"
        val sharedLock = Any()

        /**
         * Gmail group leased last per provider, for tie-break
         * alternation in [KeyPoolRules.pickInterleaved]. Guarded
         * by [sharedLock] (acquire is synchronized on it);
         * process-wide so parallel callers through different
         * KeyPool instances still interleave.
         */
        val lastAcquiredGroup = HashMap<KeyProvider, String>()
        val prunedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        val pruneExecutor: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "wba-key-prune").apply { isDaemon = true }
            }
    }
}
