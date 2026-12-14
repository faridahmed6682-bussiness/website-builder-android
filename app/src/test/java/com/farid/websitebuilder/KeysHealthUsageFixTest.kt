package com.farid.websitebuilder

import com.farid.websitebuilder.health.HealthClassifier
import com.farid.websitebuilder.health.HealthCodec
import com.farid.websitebuilder.health.HealthEntry
import com.farid.websitebuilder.health.HealthKind
import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.health.HealthStatus
import com.farid.websitebuilder.keys.AddKeyResult
import com.farid.websitebuilder.keys.KeyCodec
import com.farid.websitebuilder.keys.KeyLimitKind
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyPoolRules
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStatus
import com.farid.websitebuilder.keys.KeyStore
import com.farid.websitebuilder.keys.KeyTester
import com.farid.websitebuilder.keys.MaskedKey
import com.farid.websitebuilder.keys.MemoryPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the keys/health/usage fix round: pool
 * DISABLED verdicts that never landed in the store, group-usage
 * figures that promised requests acquire would refuse, health
 * skip-window overflow, and tombstone pruning eating its own row.
 * All key values are fake fixtures.
 */
class KeysHealthUsageFixTest {

    private val gemini1 = "AIza" + "A".repeat(30) + "1"
    private val gemini2 = "AIza" + "A".repeat(30) + "2"
    private val now = 1_800_000_000_000L

    /** Fake prefs delegating to MemoryPrefs, switchable failures. */
    private class FakePrefs(
        var failReads: Boolean = false,
        var failWrites: Boolean = false,
    ) : android.content.SharedPreferences by MemoryPrefs() {
        private val backing = MemoryPrefs()

        override fun getAll(): MutableMap<String, *> {
            if (failReads) throw IllegalStateException("decrypt failed")
            return backing.all.toMutableMap()
        }

        override fun getString(key: String, defValue: String?): String? {
            if (failReads) throw IllegalStateException("decrypt failed")
            return backing.getString(key, defValue)
        }

        override fun edit(): android.content.SharedPreferences.Editor {
            val editor = backing.edit()
            if (!failWrites) return editor
            // Every mutator returns THIS wrapper (as real editors
            // do): delegating putString would hand back the
            // backing editor and bypass the failing apply/commit.
            return object :
                android.content.SharedPreferences.Editor by editor {
                override fun putString(
                    key: String, value: String?,
                ): android.content.SharedPreferences.Editor =
                    apply { editor.putString(key, value) }

                override fun putStringSet(
                    key: String, values: Set<String>?,
                ): android.content.SharedPreferences.Editor =
                    apply { editor.putStringSet(key, values) }

                override fun putInt(
                    key: String, value: Int,
                ): android.content.SharedPreferences.Editor =
                    apply { editor.putInt(key, value) }

                override fun putLong(
                    key: String, value: Long,
                ): android.content.SharedPreferences.Editor =
                    apply { editor.putLong(key, value) }

                override fun putFloat(
                    key: String, value: Float,
                ): android.content.SharedPreferences.Editor =
                    apply { editor.putFloat(key, value) }

                override fun putBoolean(
                    key: String, value: Boolean,
                ): android.content.SharedPreferences.Editor =
                    apply { editor.putBoolean(key, value) }

                override fun remove(
                    key: String,
                ): android.content.SharedPreferences.Editor =
                    apply { editor.remove(key) }

                override fun clear():
                    android.content.SharedPreferences.Editor =
                    apply { editor.clear() }

                override fun apply() {
                    throw IllegalStateException("encrypt failed")
                }

                override fun commit(): Boolean {
                    throw IllegalStateException("encrypt failed")
                }
            }
        }

        override fun contains(key: String): Boolean = backing.contains(key)
    }

    private fun store(prefs: FakePrefs = FakePrefs()) = KeyStore { prefs }

    private fun status(
        id: String,
        provider: KeyProvider = KeyProvider.GEMINI,
        group: String = "gmail1@example.com",
        uses: Int = 0,
        disabled: Boolean = false,
        kind: KeyLimitKind = KeyLimitKind.NONE,
        cooldownUntilMs: Long = 0L,
    ) = KeyStatus(
        key = MaskedKey(
            id = id, provider = provider, hint = "AIza",
            group = group, label = "", addedAtMs = 0L,
            disabled = disabled,
        ),
        usesToday = uses,
        cooldownUntilMs = cooldownUntilMs,
        limitKind = kind,
        lastUsedAtMs = 0L,
    )

    @org.junit.After
    fun clearBlock() {
        com.farid.websitebuilder.keys.clearKeyScopeBlock()
    }

    // ------------------------------------------------ pool DISABLED

    @Test
    fun `pool disabled verdict blocks lease even if store row enabled`() {
        val store = store()
        val added = store.addKey(gemini1) as AddKeyResult.Added
        val poolPrefs = FakePrefs()
        val pool = KeyPool(store, { poolPrefs }, nowMs = { now })
        assertTrue(pool.recordFailure(added.key.id, httpCode = 401))
        // Simulate the store disable never landing / being undone
        // outside the pool: the pool verdict alone must withhold.
        assertTrue(store.setDisabled(added.key.id, false))
        assertNull(pool.acquire(KeyProvider.GEMINI))
        assertFalse(pool.hasUsable(KeyProvider.GEMINI))
        val shown = pool.statuses().single()
        assertEquals(KeyLimitKind.DISABLED, shown.limitKind)
        assertFalse(shown.isUsable(now))
        // A weaker later failure must not overwrite DISABLED with
        // a timed park that lapses and revives the dead key.
        assertTrue(pool.recordFailure(added.key.id, httpCode = 500))
        assertEquals(
            KeyLimitKind.DISABLED,
            pool.statuses().single().limitKind,
        )
        assertNull(pool.acquire(KeyProvider.GEMINI))
        // Explicit re-enable is the way back.
        assertTrue(pool.reEnable(added.key.id))
        assertNotNull(pool.acquire(KeyProvider.GEMINI))
    }

    @Test
    fun `existing park survives weaker failure when disabled`() {
        val decision = KeyPoolRules.failureDecision(500, null, null, now)
        assertTrue(
            KeyPoolRules.existingParkSurvivesFailure(
                KeyLimitKind.DISABLED, 0L, decision, now,
            ),
        )
    }

    @Test
    fun `hasUsable fails closed when pool state unreadable`() {
        val store = store()
        store.addKey(gemini1)
        val poolPrefs = FakePrefs()
        val pool = KeyPool(store, { poolPrefs }, nowMs = { now })
        assertTrue(pool.hasUsable(KeyProvider.GEMINI))
        poolPrefs.failReads = true
        // Unreadable state is not "no parks": acquire already
        // refused; hasUsable must agree.
        assertFalse(pool.hasUsable(KeyProvider.GEMINI))
        assertNull(pool.acquire(KeyProvider.GEMINI))
    }

    @Test
    fun `acquire fails closed when counting the use cannot be saved`() {
        val store = store()
        store.addKey(gemini1)
        val poolPrefs = FakePrefs(failWrites = true)
        val pool = KeyPool(store, { poolPrefs }, nowMs = { now })
        // Leasing uncounted would hand the same key to every
        // parallel caller and ignore the daily budget.
        assertNull(pool.acquire(KeyProvider.GEMINI))
    }

    // ------------------------------------------------ group usage

    @Test
    fun `group usage remaining excludes disabled and rpd parked`() {
        val usage = KeyPoolRules.groupUsage(
            listOf(
                status("a", uses = 100),
                // Disabled key lends no budget (was +500 remaining).
                status("b", uses = 0, disabled = true),
                // RPD park: daily quota proven gone at 100 uses.
                status(
                    "c", uses = 100, kind = KeyLimitKind.RPD,
                    cooldownUntilMs = now + 60_000L,
                ),
            ),
            now,
        ).single()
        // Enabled a+c: headroom 1000-200=800; remainders a=400,
        // c excluded -> 400 left, 1 usable, 1 disabled, 1 parked.
        assertEquals(400, usage.remainingToday)
        assertEquals(1, usage.usableCount)
        assertEquals(1, usage.disabledCount)
        assertEquals(1, usage.parkedCount)
    }

    @Test
    fun `group usage remaining capped by group headroom`() {
        // One key over-spent (other device/model): group of 2 has
        // spent its whole 1000, so the fresh key cannot lease
        // despite its own 500 remainder.
        val usage = KeyPoolRules.groupUsage(
            listOf(status("a", uses = 1000), status("b", uses = 0)),
            now,
        ).single()
        assertEquals(0, usage.remainingToday)
        assertEquals(0, usage.usableCount)
    }

    @Test
    fun `unlabelled keys have no shared group cap in usage`() {
        // Each unlabelled key is its own group in acquire: the
        // over-spent neighbour must not zero this row.
        val usage = KeyPoolRules.groupUsage(
            listOf(
                status("a", group = "", uses = 1000),
                status("b", group = "", uses = 0),
            ),
            now,
        ).single()
        assertEquals(500, usage.remainingToday)
        assertEquals(1, usage.usableCount)
    }

    @Test
    fun `shared budget exhausted zeroes usable in every group`() {
        val usage = KeyPoolRules.groupUsage(
            listOf(
                status(
                    "a", provider = KeyProvider.GROQ,
                    group = "gmail1@example.com", uses = 1000,
                ),
                status(
                    "b", provider = KeyProvider.GROQ,
                    group = "gmail2@example.com", uses = 0,
                ),
            ),
            now,
        )
        // Groq budget is shared provider-wide: gmail2's fresh key
        // is not usable once the provider total is spent.
        assertTrue(usage.all { it.usableCount == 0 })
        assertTrue(usage.all { it.remainingToday == null })
    }

    @Test
    fun `pool disabled verdict counts as disabled in group usage`() {
        val usage = KeyPoolRules.groupUsage(
            listOf(
                status("a", kind = KeyLimitKind.DISABLED),
                status("b", uses = 0),
            ),
            now,
        ).single()
        assertEquals(1, usage.disabledCount)
        assertEquals(0, usage.parkedCount)
        assertEquals(1, usage.usableCount)
        assertEquals(500, usage.remainingToday)
    }

    // ------------------------------------------------ key store

    @Test
    fun `tombstone prune never evicts the tombstone being written`() {
        val prefs = FakePrefs()
        val store = store(prefs)
        val added = store.addKey(gemini1) as AddKeyResult.Added
        assertTrue(store.setDisabled(added.key.id, true))
        // Fill tombstones to the cap with this key's OLD tombstone
        // as the oldest row.
        val target = "t:" + KeyCodec.idFor(gemini1).removePrefix("key-")
        val editor = prefs.edit()
        editor.putString(target, "1|1")
        for (i in 0 until KeyCodec.MAX_TOMBSTONES - 1) {
            editor.putString("t:other$i", "0|${1000 + i}")
        }
        editor.commit()
        assertTrue(store.delete(added.key.id))
        // Re-adding the deleted DISABLED key must not resurrect it.
        val reAdded = store.addKey(gemini1)
        assertTrue(reAdded is AddKeyResult.Added)
        assertTrue(store.listMasked().single().disabled)
    }

    @Test
    fun `purge also deletes undecodable bad rows`() {
        val prefs = FakePrefs()
        val store = store(prefs)
        prefs.edit()
            .putString("bad:k:key-bad", "v9|future|x")
            .putString("q:abc:key-old", "v9|future|x")
            .commit()
        assertEquals(2, store.quarantinedCount())
        assertEquals(2, store.purgeQuarantined())
        assertEquals(0, store.quarantinedCount())
    }

    @Test
    fun `second key still leases beside a pool disabled neighbour`() {
        val store = store()
        store.addBulk("[gmail1@example.com]\n$gemini1\n$gemini2")
        val poolPrefs = FakePrefs()
        val pool = KeyPool(store, { poolPrefs }, nowMs = { now })
        val ids = store.listMasked().map { it.id }
        assertTrue(pool.recordFailure(ids[0], httpCode = 401))
        assertTrue(store.setDisabled(ids[0], false))
        val lease = pool.acquire(KeyProvider.GEMINI)
        assertNotNull(lease)
        assertEquals(ids[1], lease!!.id)
    }

    // ------------------------------------------------ health

    @Test
    fun `health quota skip cannot overflow on huge retry after`() {
        assertEquals(
            now + HealthClassifier.QUOTA_MAX_SKIP_MS,
            HealthClassifier.skipUntilMs(
                HealthStatus.QUOTA_429, HealthKind.LANE, now,
                retryAfterSec = Long.MAX_VALUE,
            ),
        )
        assertEquals(
            now + HealthClassifier.QUOTA_MIN_SKIP_MS,
            HealthClassifier.skipUntilMs(
                HealthStatus.QUOTA_429, HealthKind.LANE, now,
                retryAfterSec = -5L,
            ),
        )
    }

    @Test
    fun `per day prose resetting each minute is not daily`() {
        assertFalse(
            HealthClassifier.isDailyQuota(
                429, null, "limit per day resets each minute",
            ),
        )
        assertTrue(
            HealthClassifier.isDailyQuota(
                429, null, "quotaId: GenerateRequestsPerDayPerProject",
            ),
        )
    }

    @Test
    fun `health codec dedupes and sanitizes corrupt values`() {
        val entry = HealthEntry(
            id = "key-1", kind = HealthKind.KEY,
            providerId = "openrouter", providerName = "OpenRouter",
            maskedLabel = "sk-or-••••", status = HealthStatus.OK,
            httpStatus = 999, latencyMs = -5L, modelCount = -2,
            limitRemainingUsd = Double.NaN,
            checkedAtMs = -1L, skipUntilMs = -2L,
        )
        val encoded = HealthCodec.encode(
            HealthSnapshot(entries = listOf(entry), lastRunAtMs = -3L),
        )
        // Duplicate the entry line: counts must not double.
        val duplicated = encoded + "\n" + encoded.substringAfter('\n')
        val decoded = HealthCodec.decode(duplicated)
        assertEquals(1, decoded.entries.size)
        val only = decoded.entries.single()
        assertNull(only.httpStatus)
        assertEquals(0L, only.latencyMs)
        assertEquals(0, only.modelCount)
        assertNull(only.limitRemainingUsd)
        assertEquals(0L, only.checkedAtMs)
        assertEquals(0L, only.skipUntilMs)
        assertEquals(0L, decoded.lastRunAtMs)
    }

    @Test
    fun `openrouter limit remaining parses only finite numbers`() {
        assertEquals(
            0.0,
            KeyTester.parseLimitRemainingUsd(
                "{\"data\":{\"limit_remaining\":0}}",
            )!!,
            0.0001,
        )
        assertEquals(
            4.25,
            KeyTester.parseLimitRemainingUsd(
                "{\"data\": {\"limit_remaining\": 4.25}}",
            )!!,
            0.0001,
        )
        assertNull(
            KeyTester.parseLimitRemainingUsd(
                "{\"data\":{\"limit_remaining\":null}}",
            ),
        )
        assertNull(KeyTester.parseLimitRemainingUsd("{}"))
        assertNull(KeyTester.parseLimitRemainingUsd(null))
    }

    @Test
    fun `illegal header value in key test returns not-tested`() {
        // Regression: the request was built BEFORE the try, so
        // OkHttp header()'s IllegalArgumentException on an illegal
        // value (embedded newline) escaped the catch and crashed
        // the caller instead of returning -1. Build must be inside
        // the try; no network is reached for any provider.
        for (provider in listOf(
            KeyProvider.GEMINI,
            KeyProvider.GROQ,
            KeyProvider.OPENROUTER,
        )) {
            val result = runBlocking {
                KeyTester.test(provider, "bad\nkey")
            }
            assertEquals(-1, result.code)
        }
    }
}
