package com.farid.websitebuilder

import android.content.SharedPreferences
import com.farid.websitebuilder.auth.shouldMarkScopePending
import com.farid.websitebuilder.health.HealthCodec
import com.farid.websitebuilder.health.HealthEntry
import com.farid.websitebuilder.health.HealthKind
import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.health.HealthStatus
import com.farid.websitebuilder.health.HealthStore
import com.farid.websitebuilder.keys.AddKeyResult
import com.farid.websitebuilder.keys.KeyLimitKind
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyPoolRules
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStore
import com.farid.websitebuilder.keys.MemoryPrefs
import com.farid.websitebuilder.keys.clearKeyScopeBlock
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Slice F auth/keys audit fixes: Wiring must not leak an
 * AuthManager per site-free client, the daily-quota classifier
 * must let a per-minute signal veto daily markers, corrupt pool
 * state must fail closed, stale verdicts must not undo newer
 * ones, a quarantined duplicate's disabled verdict must be
 * inherited, a stale sign-in must not mark scope pending for a
 * superseded account, signOut must rethrow cancellation, and a
 * failed health-snapshot load must not be overwritten.
 * All key values are fake fixtures.
 */
class SliceFAuthKeysFixTest {

    private val gemini1 = "AIza" + "A".repeat(30) + "1"
    private val gemini2 = "AIza" + "A".repeat(30) + "2"
    private val groq1 = "gsk_" + "A".repeat(40) + "1"
    private val groq2 = "gsk_" + "A".repeat(40) + "2"
    private var now = 1_800_000_000_000L

    @After
    fun clearBlock() {
        clearKeyScopeBlock()
    }

    private fun store(prefs: SharedPreferences = MemoryPrefs()) =
        KeyStore { prefs }

    private fun pool(store: KeyStore, prefs: SharedPreferences) =
        KeyPool(store, { prefs }, nowMs = { now })

    /** Source text, wherever the unit-test working dir sits. */
    private fun source(relative: String): String {
        var dir: File? = File("").absoluteFile
        repeat(5) {
            val current = dir ?: return@repeat
            for (candidate in listOf(
                File(
                    current,
                    "src/main/java/com/farid/websitebuilder/" + relative,
                ),
                File(
                    current,
                    "app/src/main/java/com/farid/websitebuilder/" +
                        relative,
                ),
            )) {
                if (candidate.isFile) return candidate.readText()
            }
            dir = current.parentFile
        }
        throw AssertionError("$relative not found")
    }

    // ------------------------------------------ Wiring leak

    @Test
    fun `wiring uses shared auth manager not a leaked instance`() {
        val wiring = source("core/Wiring.kt")
        assertTrue(wiring.contains("AuthManager.shared(context)"))
        assertFalse(wiring.contains("AuthManager(context)"))
    }

    // ------------------------------------------ daily classifier

    @Test
    fun `per minute signal vetoes daily markers`() {
        // Both metrics in one body: the limit actually hit is
        // per-minute; parking to Pacific midnight loses the key
        // for the day.
        assertFalse(
            KeyPoolRules.isDailyLimit(
                null,
                "quotaId: GenerateRequestsPerMinutePerProject " +
                    "(daily quota exceeded elsewhere, per_day)",
            ),
        )
        assertFalse(
            KeyPoolRules.isDailyLimit(
                null, "requests per minute; free-models-per-day",
            ),
        )
        assertFalse(
            KeyPoolRules.isDailyLimit(
                null, "limit per day resets each minute",
            ),
        )
        // The veto also beats a long Retry-After (the RPM park
        // still honours that wait).
        assertFalse(
            KeyPoolRules.isDailyLimit(86_400, "tokens per minute"),
        )
        // A concrete short Retry-After is a per-minute-scale wait
        // whatever the body mentions (health-classifier parity).
        assertFalse(
            KeyPoolRules.isDailyLimit(60, "requests per day exceeded"),
        )
        // Daily alone still parks daily; bare "minute" prose is
        // not a per-minute signal.
        assertTrue(
            KeyPoolRules.isDailyLimit(
                null,
                "GenerateRequestsPerDay exhausted, retry next minute",
            ),
        )
        assertTrue(KeyPoolRules.isDailyLimit(3601, "rate limit"))
        // A strict caller's explicit verdict still wins both ways.
        assertTrue(
            KeyPoolRules.isDailyLimit(
                null, "per minute", explicitDaily = true,
            ),
        )
        assertFalse(
            KeyPoolRules.isDailyLimit(
                86_400, "per day", explicitDaily = false,
            ),
        )
    }

    // ------------------------------------------ corrupt pool state

    @Test
    fun `corrupt pool state fails closed and recovers explicitly`() {
        val store = store()
        val added = store.addKey(gemini1) as AddKeyResult.Added
        val poolPrefs = MemoryPrefs()
        val pool = pool(store, poolPrefs)
        assertNotNull(pool.acquire(KeyProvider.GEMINI))

        // Present but undecodable: not a fresh unparked key.
        poolPrefs.edit()
            .putString("s:${added.key.id}", "not-a-state-row")
            .commit()
        assertNull(pool.acquire(KeyProvider.GEMINI))
        assertFalse(pool.hasUsable(KeyProvider.GEMINI))
        val shown = pool.statuses().single()
        assertTrue(shown.corruptState)
        assertEquals(KeyLimitKind.DISABLED, shown.limitKind)
        assertFalse(shown.isUsable(now))

        // Routine writes must not rewrite the corrupt row into a
        // fresh usable one.
        pool.recordProbe(added.key.id)
        assertFalse(pool.recordSuccess(added.key.id, now))
        assertTrue(pool.recordFailure(added.key.id, httpCode = 500))
        assertTrue(pool.statuses().single().corruptState)
        assertNull(pool.acquire(KeyProvider.GEMINI))

        // Explicit re-enable is the recovery path.
        assertTrue(pool.reEnable(added.key.id))
        assertFalse(pool.statuses().single().corruptState)
        assertNotNull(pool.acquire(KeyProvider.GEMINI))
    }

    @Test
    fun `type corrupt and inconsistent state rows fail closed`() {
        val store = store()
        val added = store.addKey(gemini1) as AddKeyResult.Added
        val poolPrefs = MemoryPrefs()
        val pool = pool(store, poolPrefs)
        // Non-string value: real prefs throw on getString,
        // MemoryPrefs reads it as absent — both are corrupt.
        poolPrefs.edit().putInt("s:${added.key.id}", 7).commit()
        assertTrue(pool.statuses().single().corruptState)
        assertNull(pool.acquire(KeyProvider.GEMINI))

        // NONE with a future cooldown: our writer never emits it.
        val bucket = KeyPoolRules.pacificDayBucket(now)
        poolPrefs.edit().putString(
            "s:${added.key.id}",
            "0|$bucket|0|${now + 60_000}|NONE|0|0",
        ).commit()
        assertTrue(pool.statuses().single().corruptState)

        // Negative counter / malformed bucket are corrupt too,
        // not coerced/reset into a fresh budget.
        assertNull(KeyPoolRules.parseStateLine("-1|$bucket|0|0|NONE"))
        assertNull(KeyPoolRules.parseStateLine("0|not-a-day|0|0|NONE"))
        assertNull(KeyPoolRules.parseStateLine("0|$bucket|0|0|BOGUS"))
        // Legacy rows without the trailing stamps still decode.
        assertNotNull(KeyPoolRules.parseStateLine("3|$bucket|0|0|NONE"))
        assertNotNull(
            KeyPoolRules.parseStateLine("3|$bucket|0|0|NONE|0"),
        )
    }

    @Test
    fun `corrupt state blocks shared budget provider only`() {
        val store = store()
        val first = store.addKey(groq1) as AddKeyResult.Added
        store.addKey(groq2)
        val poolPrefs = MemoryPrefs()
        val pool = pool(store, poolPrefs)
        assertTrue(pool.hasUsable(KeyProvider.GROQ))
        poolPrefs.edit()
            .putString("s:${first.key.id}", "garbage")
            .commit()
        // The corrupt key's usesToday is unknown, so Groq's
        // shared daily budget cannot be verified: no Groq key
        // leases, however fresh the other looks.
        assertFalse(pool.hasUsable(KeyProvider.GROQ))
        assertNull(pool.acquire(KeyProvider.GROQ))
    }

    @Test
    fun `corrupt gemini key does not block healthy neighbour`() {
        val store = store()
        val first = store.addKey(gemini1) as AddKeyResult.Added
        val second = store.addKey(gemini2) as AddKeyResult.Added
        val poolPrefs = MemoryPrefs()
        val pool = pool(store, poolPrefs)
        poolPrefs.edit()
            .putString("s:${first.key.id}", "garbage")
            .commit()
        // Per-key/group caps still bound the healthy key exactly.
        assertTrue(pool.hasUsable(KeyProvider.GEMINI))
        assertEquals(
            second.key.id,
            pool.acquire(KeyProvider.GEMINI)?.id,
        )
    }

    // ------------------------------------------ stale verdicts

    @Test
    fun `late failure does not undo newer success`() {
        val store = store()
        val added = store.addKey(gemini1) as AddKeyResult.Added
        val pool = pool(store, MemoryPrefs())
        val slowCallStarted = now
        now += 1_000
        // A newer call proves the key good.
        assertTrue(pool.recordSuccess(added.key.id, now))
        now += 1_000
        // The slow call's late 429 must not re-park it.
        assertTrue(
            pool.recordFailure(
                added.key.id, httpCode = 429,
                errorText = "per minute",
                callStartedMs = slowCallStarted,
            ),
        )
        assertEquals(
            KeyLimitKind.NONE,
            pool.statuses().single().limitKind,
        )
        assertNotNull(pool.acquire(KeyProvider.GEMINI))
    }

    @Test
    fun `late failure does not undo explicit re-enable`() {
        val store = store()
        val added = store.addKey(gemini1) as AddKeyResult.Added
        val pool = pool(store, MemoryPrefs())
        val slowCallStarted = now
        now += 1_000
        assertTrue(pool.recordFailure(added.key.id, httpCode = 401))
        assertNull(pool.acquire(KeyProvider.GEMINI))
        now += 1_000
        assertTrue(pool.reEnable(added.key.id))
        now += 1_000
        // Late 401 from the call that started before the
        // re-enable is stale.
        assertTrue(
            pool.recordFailure(
                added.key.id, httpCode = 401,
                callStartedMs = slowCallStarted,
            ),
        )
        assertFalse(store.listMasked().single().disabled)
        assertNotNull(pool.acquire(KeyProvider.GEMINI))
    }

    @Test
    fun `stale test success does not revive newly disabled key`() {
        val store = store()
        val added = store.addKey(gemini1) as AddKeyResult.Added
        val pool = pool(store, MemoryPrefs())
        val testStarted = now
        now += 1_000
        // A real call disables the key while the probe runs.
        assertTrue(pool.recordFailure(added.key.id, httpCode = 401))
        now += 1_000
        assertTrue(
            pool.recordTestSuccess(
                added.key.id, callStartedMs = testStarted,
            ),
        )
        assertTrue(store.listMasked().single().disabled)
        assertNull(pool.acquire(KeyProvider.GEMINI))
        // A fresh test (started after the verdict) still revives.
        now += 1_000
        assertTrue(
            pool.recordTestSuccess(
                added.key.id, callStartedMs = now,
            ),
        )
        assertFalse(store.listMasked().single().disabled)
    }

    @Test
    fun `verdict stale helper boundaries`() {
        assertFalse(KeyPoolRules.verdictIsStale(0L, 100L))
        assertFalse(KeyPoolRules.verdictIsStale(100L, 0L))
        assertFalse(KeyPoolRules.verdictIsStale(100L, 100L))
        assertTrue(KeyPoolRules.verdictIsStale(101L, 100L))
    }

    // ------------------------------------------ quarantined duplicate

    @Test
    fun `re-adding quarantined disabled value inherits disabled`() {
        val store = store()
        store.scopeToAccount("uid-a")
        val added = store.addKey(gemini1) as AddKeyResult.Added
        assertTrue(store.setDisabled(added.key.id, true))
        store.scopeToAccount("uid-b") // quarantines A's disabled key
        assertEquals(0, store.listMasked().size)
        // Pasting the same value under B must not resurrect it.
        val reAdded = store.addKey(gemini1) as AddKeyResult.Added
        assertTrue(reAdded.key.disabled)
        assertTrue(store.listMasked().single().disabled)
    }

    @Test
    fun `scope duplicate inherits quarantined disabled verdict`() {
        val store = store()
        store.scopeToAccount("uid-a")
        val added = store.addKey(gemini1) as AddKeyResult.Added
        assertTrue(store.setDisabled(added.key.id, true))
        store.scopeToAccount("uid-b") // quarantines A's disabled key
        store.noteSignedOut("uid-b")
        // Signed-out re-add (inherits disabled), then the user
        // manually re-enables the active copy.
        val reAdded = store.addKey(gemini1) as AddKeyResult.Added
        assertTrue(reAdded.key.disabled)
        assertTrue(store.setDisabled(reAdded.key.id, false))
        // A returns: the unbound active copy is claimed, A's
        // quarantined duplicate is dropped — and its disabled
        // verdict is inherited by the surviving copy.
        val result = store.scopeToAccount("uid-a")
        assertTrue(result.isBound)
        val row = store.listMasked().single()
        assertTrue(
            "active duplicate must inherit quarantined disabled",
            row.disabled,
        )
    }

    // ------------------------------------------ auth guards

    @Test
    fun `scope pending only marks for current account`() {
        assertTrue(shouldMarkScopePending("uid-a", "uid-a"))
        assertFalse(shouldMarkScopePending("uid-b", "uid-a"))
        assertFalse(shouldMarkScopePending(null, "uid-a"))
    }

    @Test
    fun `signOut rethrows cancellation from push unregister`() {
        val auth = source("auth/AuthManager.kt")
        val signOut = auth.substringAfter("suspend fun signOut()")
            .substringBefore("fun refreshState()")
        // The push-unregister await must not be wrapped in a
        // runCatching that swallows CancellationException.
        assertFalse(
            signOut.contains(
                "runCatching {\n            " +
                    "PushTokenRegistrar.unregisterForSignOutAwait",
            ),
        )
        assertTrue(signOut.contains("catch (e: CancellationException)"))
        assertTrue(signOut.contains("throw e"))
    }

    // ------------------------------------------ health snapshot

    /** Prefs whose reads can be made to throw (decrypt failure). */
    private class FlakyPrefs : SharedPreferences by MemoryPrefs() {
        private val backing = MemoryPrefs()
        var failReads = false

        override fun getString(key: String, defValue: String?): String? {
            if (failReads) throw IllegalStateException("decrypt")
            return backing.getString(key, defValue)
        }

        override fun edit(): SharedPreferences.Editor = backing.edit()
        override fun getAll(): MutableMap<String, *> =
            backing.all.toMutableMap()
        override fun contains(key: String): Boolean =
            backing.contains(key)
    }

    private fun snapshot() = HealthSnapshot(
        entries = listOf(
            HealthEntry(
                id = "lane:example",
                kind = HealthKind.LANE,
                providerId = "example",
                providerName = "Example",
                maskedLabel = "Example",
                status = HealthStatus.QUOTA_429,
                checkedAtMs = now,
                skipUntilMs = now + 60_000,
            ),
        ),
        checkedAtMs = now,
        lastRunAtMs = now,
    )

    @Test
    fun `health load failure is distinct from no snapshot`() {
        val prefs = FlakyPrefs()
        val healthStore = HealthStore { prefs }
        // Nothing stored yet: empty snapshot, not a failure.
        assertEquals(HealthSnapshot(), healthStore.loadOrNull())

        healthStore.save(snapshot())
        assertEquals(1, healthStore.loadOrNull()?.entries?.size)

        // Decrypt failure: null, and load() still reads empty
        // for display/gate priming.
        prefs.failReads = true
        assertNull(healthStore.loadOrNull())
        assertEquals(HealthSnapshot(), healthStore.load())
        prefs.failReads = false
        // The stored snapshot survived the failed loads.
        assertEquals(1, healthStore.loadOrNull()?.entries?.size)
    }

    @Test
    fun `health corrupt snapshot is load failure not empty`() {
        assertNull(HealthCodec.decodeOrNull("garbage"))
        assertNull(HealthCodec.decodeOrNull("v2|soon|later"))
        assertEquals(
            HealthSnapshot(),
            HealthCodec.decodeOrNull(null),
        )
        assertEquals(
            HealthSnapshot(),
            HealthCodec.decodeOrNull(""),
        )
        // Legacy v1 header still decodes.
        assertEquals(12345L, HealthCodec.decodeOrNull("v1|12345")
            ?.checkedAtMs)
        // Tolerant decode() contract is unchanged for display.
        assertEquals(HealthSnapshot(), HealthCodec.decode("garbage"))
    }

    @Test
    fun `health gate-only save does not overwrite stored snapshot`() {
        val prefs = FlakyPrefs()
        val healthStore = HealthStore { prefs }
        healthStore.save(snapshot())
        val storedRaw = prefs.getString(
            HealthStore.KEY_SNAPSHOT, null,
        )
        assertNotNull(storedRaw)
        // The load-failed merge path: verdicts reach the gate
        // only, the stored snapshot bytes are untouched.
        healthStore.save(HealthSnapshot(), persist = false)
        assertEquals(
            storedRaw,
            prefs.getString(HealthStore.KEY_SNAPSHOT, null),
        )
        assertEquals(1, healthStore.loadOrNull()?.entries?.size)
    }
}
