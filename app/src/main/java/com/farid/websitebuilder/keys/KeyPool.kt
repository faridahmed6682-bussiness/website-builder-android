package com.farid.websitebuilder.keys

import android.content.Context
import android.content.SharedPreferences
import java.time.Instant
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
 * - Success clears cooldown/park, never a 401/manual disable.
 * - Pre-send daily budgets (Pacific day): Gemini 500/day per
 *   group/project (unlabeled key = its own project), Groq 1000/day
 *   and OpenRouter 50/day shared across all keys of the provider —
 *   rotation does not multiply those. Custom: no assumed budget.
 *
 * State is persisted per key id (a SHA-256 fingerprint, never the key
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
) {
    fun isParked(nowMs: Long): Boolean = cooldownUntilMs > nowMs
    fun isUsable(nowMs: Long): Boolean = !key.disabled && !isParked(nowMs)
}

/**
 * A leased key for one provider call. [value] is for the Authorization
 * header only — never log it. [toString] is redacted on purpose.
 */
class KeyLease internal constructor(
    val id: String,
    val provider: KeyProvider,
    val group: String,
    val hint: String,
    val value: String,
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
)

/** Pure rotation / timing rules, unit-testable without Android. */
internal object KeyPoolRules {
    val PACIFIC: ZoneId = ZoneId.of("America/Los_Angeles")

    const val GEMINI_DAILY_BUDGET_PER_GROUP = 500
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
     * [retryAfterSec] over an hour, or daily/quota wording in the
     * provider's error text, counts as daily. Unknown 429 = RPM.
     * The error text is inspected in memory only, never stored/logged.
     */
    fun isDailyLimit(retryAfterSec: Long?, errorText: String?): Boolean {
        if (retryAfterSec != null && retryAfterSec > 3600) return true
        val text = errorText?.lowercase() ?: return false
        return "per day" in text || "daily" in text || "rpd" in text ||
            "quota" in text && "minute" !in text
    }

    data class Candidate(
        val id: String,
        val group: String,
        val usesToday: Int,
        val lastUsedAtMs: Long,
    )

    /**
     * Orders candidates least-used first, interleaved across groups:
     * within a group by (usesToday, lastUsedAtMs); groups are then
     * round-robined in order of their head key's usage, so the second
     * key of a group is only reached after every other group's first.
     * Blank group = the key is its own group.
     */
    fun orderCandidates(candidates: List<Candidate>): List<String> {
        val byGroup = candidates.groupBy { it.group.ifBlank { it.id } }
            .values
            .map { group ->
                group.sortedWith(compareBy({ it.usesToday }, { it.lastUsedAtMs }, { it.id }))
            }
            .sortedWith(
                compareBy(
                    { it.first().usesToday },
                    { it.first().lastUsedAtMs },
                    { it.first().id },
                )
            )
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
}

class KeyPool(
    context: Context,
    private val store: KeyStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val prefs: SharedPreferences = encryptedPrefs(context, PREFS_FILE)

    // Process-wide, not per-instance: several KeyPool instances share
    // this state file (App, Keys screen, health checker), and
    // acquire's count-the-use-immediately only spreads parallel
    // callers if they actually exclude each other. Lock order is
    // always pool -> store (recordFailure/reEnable call into the
    // store while holding this lock); nothing takes them in reverse.
    private val lock: Any get() = sharedLock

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
        if (sharedBudget != null &&
            states.values.sumOf { it.usesToday } >= sharedBudget
        ) {
            return null
        }

        // Gemini budget is per group/project; an unlabeled key is its
        // own project.
        val geminiGroupUses: Map<String, Int> =
            if (provider == KeyProvider.GEMINI) {
                stored.groupBy { it.group.ifBlank { it.id } }
                    .mapValues { (_, keys) ->
                        keys.sumOf { states[it.id]?.usesToday ?: 0 }
                    }
            } else {
                emptyMap()
            }

        val eligible = stored.filter { key ->
            val state = states.getValue(key.id)
            !key.disabled &&
                key.id !in excludeIds &&
                state.cooldownUntilMs <= now &&
                (provider != KeyProvider.GEMINI ||
                    (geminiGroupUses[key.group.ifBlank { key.id }] ?: 0) <
                    KeyPoolRules.GEMINI_DAILY_BUDGET_PER_GROUP)
        }
        if (eligible.isEmpty()) return null

        val orderedIds = KeyPoolRules.orderCandidates(
            eligible.map { key ->
                val state = states.getValue(key.id)
                KeyPoolRules.Candidate(
                    id = key.id,
                    group = key.group,
                    usesToday = state.usesToday,
                    lastUsedAtMs = state.lastUsedAtMs,
                )
            }
        )
        val chosen = eligible.first { it.id == orderedIds.first() }
        val state = states.getValue(chosen.id)
        saveLocked(
            chosen.id,
            state.copy(
                usesToday = state.usesToday + 1,
                dayBucket = bucket,
                lastUsedAtMs = now,
            ),
        )
        KeyLease(
            id = chosen.id,
            provider = chosen.provider,
            group = chosen.group,
            hint = chosen.value.take(4),
            value = chosen.value,
        )
    }

    /**
     * True if at least one key for [provider] could be leased now —
     * same eligibility as [acquire], daily budgets included (a key
     * that is merely not parked but over budget cannot be leased).
     */
    fun hasUsable(provider: KeyProvider): Boolean {
        val now = nowMs()
        val all = statuses(provider)
        val sharedBudget = when (provider) {
            KeyProvider.GROQ -> KeyPoolRules.GROQ_DAILY_BUDGET_SHARED
            KeyProvider.OPENROUTER -> KeyPoolRules.OPENROUTER_DAILY_BUDGET_SHARED
            else -> null
        }
        if (sharedBudget != null && all.sumOf { it.usesToday } >= sharedBudget) {
            return false
        }
        val geminiGroupUses: Map<String, Int> =
            if (provider == KeyProvider.GEMINI) {
                all.groupBy { it.key.group.ifBlank { it.key.id } }
                    .mapValues { (_, keys) -> keys.sumOf { it.usesToday } }
            } else {
                emptyMap()
            }
        return all.any { status ->
            status.isUsable(now) &&
                (provider != KeyProvider.GEMINI ||
                    (geminiGroupUses[status.key.group.ifBlank { status.key.id }] ?: 0) <
                    KeyPoolRules.GEMINI_DAILY_BUDGET_PER_GROUP)
        }
    }

    fun statuses(provider: KeyProvider? = null): List<KeyStatus> =
        synchronized(lock) {
            val bucket = KeyPoolRules.pacificDayBucket(nowMs())
            store.allStored(provider)
                .sortedWith(compareBy({ it.provider.id }, { it.addedAtMs }))
                .map { key ->
                    val state = stateLocked(key.id, bucket)
                    KeyStatus(
                        key = key.masked(),
                        usesToday = state.usesToday,
                        cooldownUntilMs = state.cooldownUntilMs,
                        limitKind = when {
                            key.disabled -> KeyLimitKind.DISABLED
                            state.cooldownUntilMs > nowMs() -> state.limitKind
                            else -> KeyLimitKind.NONE
                        },
                        lastUsedAtMs = state.lastUsedAtMs,
                    )
                }
        }

    /**
     * Records a successful call: clears any cooldown/park. Does NOT
     * clear a 401/manual disable (that needs [reEnable] or a
     * successful explicit key test via [recordTestSuccess]).
     */
    fun recordSuccess(id: String) {
        synchronized(lock) {
            val bucket = KeyPoolRules.pacificDayBucket(nowMs())
            val state = stateLocked(id, bucket)
            if (state.cooldownUntilMs != 0L || state.limitKind != KeyLimitKind.NONE) {
                saveLocked(
                    id,
                    state.copy(cooldownUntilMs = 0L, limitKind = KeyLimitKind.NONE),
                )
            }
        }
    }

    /**
     * Records a failed call and applies the R8 failure matrix.
     * [httpCode] 0 means network error / timeout (no response).
     * [errorText] is used only to classify a 429 in memory; it is
     * never stored or logged (callers should pass a scrubbed snippet).
     */
    fun recordFailure(
        id: String,
        httpCode: Int,
        retryAfterSec: Long? = null,
        errorText: String? = null,
    ) {
        synchronized(lock) {
            val now = nowMs()
            val bucket = KeyPoolRules.pacificDayBucket(now)
            val state = stateLocked(id, bucket)
            when {
                httpCode == 401 -> {
                    // Invalid key: disabled permanently until re-enabled.
                    store.setDisabled(id, true)
                    saveLocked(
                        id,
                        state.copy(
                            cooldownUntilMs = 0L,
                            limitKind = KeyLimitKind.DISABLED,
                        ),
                    )
                }
                httpCode == 429 -> {
                    if (KeyPoolRules.isDailyLimit(retryAfterSec, errorText)) {
                        saveLocked(
                            id,
                            state.copy(
                                cooldownUntilMs =
                                    KeyPoolRules.nextPacificMidnightMs(now),
                                limitKind = KeyLimitKind.RPD,
                            ),
                        )
                    } else {
                        val parkMs = maxOf(
                            KeyPoolRules.RPM_PARK_MIN_MS,
                            (retryAfterSec ?: 0L) * 1000L,
                        )
                        saveLocked(
                            id,
                            state.copy(
                                cooldownUntilMs = now + parkMs,
                                limitKind = KeyLimitKind.RPM,
                            ),
                        )
                    }
                }
                httpCode == 403 -> saveLocked(
                    id,
                    state.copy(
                        cooldownUntilMs = now + KeyPoolRules.FORBIDDEN_PARK_MS,
                        limitKind = KeyLimitKind.ERROR,
                    ),
                )
                else -> saveLocked(
                    id,
                    state.copy(
                        cooldownUntilMs = now + KeyPoolRules.ERROR_COOLDOWN_MS,
                        limitKind = KeyLimitKind.ERROR,
                    ),
                )
            }
        }
    }

    /** Explicit user re-enable: clears disable + any park. */
    fun reEnable(id: String) {
        synchronized(lock) {
            store.setDisabled(id, false)
            val bucket = KeyPoolRules.pacificDayBucket(nowMs())
            val state = stateLocked(id, bucket)
            saveLocked(
                id,
                state.copy(cooldownUntilMs = 0L, limitKind = KeyLimitKind.NONE),
            )
        }
    }

    /**
     * A successful explicit key test revives even a 401-disabled key
     * (R8: disabled "until user re-enables / key test succeeds").
     */
    fun recordTestSuccess(id: String) = reEnable(id)

    /** Drops persisted state for a key that was deleted from the store. */
    fun forget(id: String) {
        synchronized(lock) { prefs.edit().remove(prefKey(id)).apply() }
    }

    /** Removes state rows whose key no longer exists. */
    fun prune() {
        synchronized(lock) {
            val liveIds = store.allStored().map { it.id }.toSet()
            val editor = prefs.edit()
            prefs.all.keys
                .filter { it.startsWith("s:") && it.removePrefix("s:") !in liveIds }
                .forEach { editor.remove(it) }
            editor.apply()
        }
    }

    private fun prefKey(id: String): String = "s:$id"

    // State line: usesToday|dayBucket|lastUsedAtMs|cooldownUntilMs|limitKind
    private fun stateLocked(id: String, currentBucket: String): KeyState {
        val line = prefs.getString(prefKey(id), null) ?: return KeyState(
            dayBucket = currentBucket,
        )
        val parsed = runCatching {
            val p = line.split("|")
            KeyState(
                usesToday = p[0].toInt(),
                dayBucket = p[1],
                lastUsedAtMs = p[2].toLong(),
                cooldownUntilMs = p[3].toLong(),
                limitKind = KeyLimitKind.valueOf(p[4]),
            )
        }.getOrNull() ?: return KeyState(dayBucket = currentBucket)
        // New Pacific day: daily counters reset; an RPD park whose
        // expiry has passed is simply over (checked against now).
        return if (parsed.dayBucket != currentBucket) {
            parsed.copy(usesToday = 0, dayBucket = currentBucket)
        } else {
            parsed
        }
    }

    private fun saveLocked(id: String, state: KeyState) {
        val line = listOf(
            state.usesToday.toString(),
            state.dayBucket,
            state.lastUsedAtMs.toString(),
            state.cooldownUntilMs.toString(),
            state.limitKind.name,
        ).joinToString("|")
        prefs.edit().putString(prefKey(id), line).apply()
    }

    private companion object {
        const val PREFS_FILE = "wba_key_pool_state_encrypted"
        val sharedLock = Any()
    }
}
