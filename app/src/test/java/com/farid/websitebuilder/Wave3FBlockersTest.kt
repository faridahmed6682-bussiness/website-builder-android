package com.farid.websitebuilder

import com.farid.websitebuilder.health.HealthClassifier
import com.farid.websitebuilder.health.HealthEntry
import com.farid.websitebuilder.health.HealthGate
import com.farid.websitebuilder.health.HealthKind
import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.health.HealthStatus
import com.farid.websitebuilder.health.HealthStore
import com.farid.websitebuilder.keys.AddKeyResult
import com.farid.websitebuilder.keys.KeyLimitKind
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyPoolRules
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStatus
import com.farid.websitebuilder.keys.KeyStore
import com.farid.websitebuilder.keys.MaskedKey
import com.farid.websitebuilder.keys.MemoryPrefs
import com.farid.websitebuilder.keys.clearKeyScopeBlock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-3 slice F blockers: health per-minute veto vs long
 * Retry-After, quarantined-disabled inheritance across owners
 * in scopeToAccount, gate-only health save erasing held lane
 * skips, future verdictSetMs defeating recovery, and
 * groupUsage promising corrupt-state neighbours acquire
 * refuses. All key values are fake fixtures.
 */
class Wave3FBlockersTest {

    private val gemini1 = "AIza" + "A".repeat(30) + "1"
    private var now = 1_800_000_000_000L

    @After
    fun clearSharedState() {
        clearKeyScopeBlock()
        HealthGate.clearForTest()
    }

    private fun store(): KeyStore {
        // Shared instance: `KeyStore { MemoryPrefs() }` would hand
        // each access a fresh empty prefs, losing every write.
        val prefs = MemoryPrefs()
        return KeyStore { prefs }
    }

    // ------------------------------------------ 1. per-minute veto

    @Test
    fun `health per minute veto beats long retry after`() {
        // The health verdict reaches the pool as explicitDaily,
        // overriding the pool's own veto: classifying this daily
        // parked an RPM key to Pacific midnight.
        assertFalse(
            HealthClassifier.isDailyQuota(
                429, 7_200L,
                "quotaId: GenerateRequestsPerMinutePerProject " +
                    "(per_day quota also configured)",
            ),
        )
        assertFalse(
            HealthClassifier.isDailyQuota(
                429, 86_400L, "tokens per minute exceeded",
            ),
        )
        assertFalse(
            HealthClassifier.isDailyQuota(
                429, 86_400L, "limit per day resets each minute",
            ),
        )
        // Daily signals without a per-minute marker still park
        // daily, long Retry-After included.
        assertTrue(
            HealthClassifier.isDailyQuota(
                429, 7_200L, "GenerateRequestsPerDay exhausted",
            ),
        )
        assertTrue(HealthClassifier.isDailyQuota(429, 7_200L, "slow down"))
        assertFalse(
            HealthClassifier.isDailyQuota(
                429, 60L, "requests per day exceeded",
            ),
        )

        // End to end through the pool's explicitDaily path: RPM
        // park honouring the wait, not RPD to Pacific midnight.
        val daily = HealthClassifier.isDailyQuota(
            429, 7_200L, "requests per minute; per_day",
        )
        val decision = KeyPoolRules.failureDecision(
            429, 7_200L, "requests per minute; per_day", now,
            explicitDaily = daily,
        )
        assertEquals(KeyLimitKind.RPM, decision.limitKind)
        assertEquals(now + 7_200_000L, decision.cooldownUntilMs)
    }

    // ------------------------------------------ 2. scope inheritance

    @Test
    fun `scope inherits disabled from other account quarantine`() {
        val store = store()
        store.scopeToAccount("uid-a")
        val added = store.addKey(gemini1) as AddKeyResult.Added
        assertTrue(store.setDisabled(added.key.id, true))
        store.scopeToAccount("uid-b") // quarantines A's disabled key
        assertEquals(1, store.quarantinedCount())

        // B re-adds the value (inherits disabled from the add
        // path), then manually re-enables the active copy.
        val reAdded = store.addKey(gemini1) as AddKeyResult.Added
        assertTrue(reAdded.key.disabled)
        assertTrue(store.setDisabled(reAdded.key.id, false))
        assertFalse(store.listMasked().single().disabled)

        // Re-scoping B must inherit A's quarantined disabled
        // verdict again — owner-scoped inheritance let the
        // manually re-enabled copy resurrect a dead key — and
        // must NOT drop A's quarantined row for duplicating it.
        val result = store.scopeToAccount("uid-b")
        assertTrue(result.isBound)
        assertTrue(
            "active copy must inherit other account's " +
                "quarantined disabled verdict",
            store.listMasked().single().disabled,
        )
        assertEquals(1, store.quarantinedCount())

        // A returns: its quarantined row is still there to
        // restore (B's copy quarantines in turn), still disabled.
        store.scopeToAccount("uid-a")
        assertTrue(store.listMasked().single().disabled)
        assertEquals(1, store.quarantinedCount())
    }

    // ------------------------------------------ 3. gate merge

    private fun laneEntry(
        providerId: String,
        status: HealthStatus,
        checkedAtMs: Long,
        skipUntilMs: Long,
    ) = HealthEntry(
        id = HealthEntry.laneId(providerId),
        kind = HealthKind.LANE,
        providerId = providerId,
        providerName = providerId,
        maskedLabel = providerId,
        status = status,
        checkedAtMs = checkedAtMs,
        skipUntilMs = skipUntilMs,
    )

    @Test
    fun `gate only save merges probed into held lane skips`() {
        HealthGate.clearForTest()
        val prefs = MemoryPrefs()
        val healthStore = HealthStore { prefs }
        val base = System.currentTimeMillis()
        // Held gate: two lanes skipped by an earlier run.
        healthStore.save(
            HealthSnapshot(
                entries = listOf(
                    laneEntry(
                        "lane-a", HealthStatus.QUOTA_429,
                        base, base + 60_000L,
                    ),
                    laneEntry(
                        "lane-b", HealthStatus.FORBIDDEN_403,
                        base, base + 60_000L,
                    ),
                ),
                checkedAtMs = base,
                lastRunAtMs = base,
            ),
        )
        assertTrue(HealthGate.isLaneSkipped("lane-a", base + 1_000L))
        assertTrue(HealthGate.isLaneSkipped("lane-b", base + 1_000L))

        // Load-failed run: merged from empty, probed only lane-a
        // (now OK). Gate-only save must clear lane-a's skip
        // without erasing lane-b's held skip.
        healthStore.save(
            HealthSnapshot(
                entries = listOf(
                    laneEntry(
                        "lane-a", HealthStatus.OK, base + 2_000L, 0L,
                    ),
                ),
                checkedAtMs = 0L,
                lastRunAtMs = base + 2_000L,
            ),
            persist = false,
        )
        assertFalse(HealthGate.isLaneSkipped("lane-a", base + 3_000L))
        assertTrue(
            "unprobed lane skip must survive gate-only save",
            HealthGate.isLaneSkipped("lane-b", base + 3_000L),
        )

        // An empty gate-only save (nothing probed) erases nothing.
        healthStore.save(HealthSnapshot(), persist = false)
        assertTrue(HealthGate.isLaneSkipped("lane-b", base + 3_000L))

        // A stale/unstamped probed entry must not clear a held
        // skip either.
        healthStore.save(
            HealthSnapshot(
                entries = listOf(
                    laneEntry("lane-b", HealthStatus.UNKNOWN, 0L, 0L),
                ),
                lastRunAtMs = base + 4_000L,
            ),
            persist = false,
        )
        assertTrue(HealthGate.isLaneSkipped("lane-b", base + 5_000L))
    }

    // ------------------------------------------ 4. future verdict

    private fun poolWithFutureVerdict(): Triple<KeyStore, KeyPool, String> {
        val store = store()
        val added = store.addKey(gemini1) as AddKeyResult.Added
        val poolPrefs = MemoryPrefs()
        val pool = KeyPool(store, { poolPrefs }, nowMs = { now })
        // Disabled verdict stamped a year in the future (clock
        // skew / corrupt row): uses|bucket|lastUsed|cooldown|
        // kind|parkSetMs|verdictSetMs.
        val bucket = KeyPoolRules.pacificDayBucket(now)
        poolPrefs.edit().putString(
            "s:${added.key.id}",
            "0|$bucket|0|0|DISABLED|0|${now + 365L * 24 * 3600_000L}",
        ).commit()
        assertTrue(store.setDisabled(added.key.id, true))
        assertNull(pool.acquire(KeyProvider.GEMINI))
        return Triple(store, pool, added.key.id)
    }

    @Test
    fun `future verdict does not defeat re-enable`() {
        val (store, pool, id) = poolWithFutureVerdict()
        assertTrue(pool.reEnable(id))
        assertFalse(store.listMasked().single().disabled)
        assertNotNull(pool.acquire(KeyProvider.GEMINI))
        // A verdict recorded after the re-enable must land, not
        // read as stale against an inherited future stamp.
        now += 1_000L
        assertTrue(
            pool.recordFailure(
                id, httpCode = 401, callStartedMs = now,
            ),
        )
        assertTrue(store.listMasked().single().disabled)
        assertNull(pool.acquire(KeyProvider.GEMINI))
    }

    @Test
    fun `future verdict does not defeat test success`() {
        val (store, pool, id) = poolWithFutureVerdict()
        // Probe that started now: the future stamp must not
        // make its success stale and refuse the revive.
        assertTrue(pool.recordTestSuccess(id, callStartedMs = now))
        assertFalse(store.listMasked().single().disabled)
        assertNotNull(pool.acquire(KeyProvider.GEMINI))
        now += 1_000L
        assertTrue(
            pool.recordFailure(
                id, httpCode = 401, callStartedMs = now,
            ),
        )
        assertTrue(store.listMasked().single().disabled)
    }

    // ------------------------------------------ minor: groupUsage

    private fun status(
        id: String,
        provider: KeyProvider = KeyProvider.GEMINI,
        group: String = "gmail1@example.com",
        uses: Int = 0,
        corrupt: Boolean = false,
    ) = KeyStatus(
        key = MaskedKey(
            id = id, provider = provider, hint = "AIza",
            group = group, label = "", addedAtMs = 0L,
            disabled = false,
        ),
        usesToday = uses,
        cooldownUntilMs = 0L,
        limitKind = if (corrupt) {
            KeyLimitKind.DISABLED
        } else {
            KeyLimitKind.NONE
        },
        lastUsedAtMs = 0L,
        corruptState = corrupt,
    )

    @Test
    fun `group usage corrupt shared budget promises no usable`() {
        // Groq/OpenRouter: one corrupt row makes the shared
        // budget unverifiable, acquire refuses every key — the
        // healthy neighbour in another group is not usable.
        val usage = KeyPoolRules.groupUsage(
            listOf(
                status(
                    "a", provider = KeyProvider.GROQ,
                    group = "gmail1@example.com", corrupt = true,
                ),
                status(
                    "b", provider = KeyProvider.GROQ,
                    group = "gmail2@example.com",
                ),
            ),
            now,
        )
        assertTrue(usage.all { it.usableCount == 0 })
        assertEquals(
            1, usage.sumOf { it.disabledCount },
        )
    }

    @Test
    fun `group usage corrupt gemini key lends no budget`() {
        // Gemini neighbours still lease (per-key caps bound
        // them), but the corrupt key lends no remaining budget
        // and counts disabled, not usable/parked.
        val usage = KeyPoolRules.groupUsage(
            listOf(
                status("a", corrupt = true),
                status("b", uses = 100),
            ),
            now,
        ).single()
        assertEquals(1, usage.usableCount)
        assertEquals(1, usage.disabledCount)
        assertEquals(0, usage.parkedCount)
        assertEquals(400, usage.remainingToday)
    }
}
