package com.farid.websitebuilder

import android.content.SharedPreferences
import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.DelegateEventKind
import com.farid.websitebuilder.agents.DelegateRequest
import com.farid.websitebuilder.agents.SliceOutcome
import com.farid.websitebuilder.agents.SliceRunner
import com.farid.websitebuilder.agents.SliceSpec
import com.farid.websitebuilder.agents.SliceStatus
import com.farid.websitebuilder.agents.SubagentEngine
import com.farid.websitebuilder.bg.AtomicSocketClaim
import com.farid.websitebuilder.keys.MemoryPrefs
import com.farid.websitebuilder.keys.migrateMemoryPrefs
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Concurrency H1–H3 regressions:
 *  - H1 SubagentEngine stop-registration race: a stop landing in
 *    the batch-setup window (after pending stops were consumed /
 *    stop-all checked, before states published) was lost, and a
 *    pending stop could poison the next sequential batch.
 *  - H2 GeminiLiveClient socket claim: check-then-act on a
 *    @Volatile socket let stale attempts resurrect/clear sockets;
 *    [AtomicSocketClaim] makes claim/invalidate generation-atomic.
 *  - H3 KeyStore MemoryPrefs migration: writes racing (or after)
 *    ESP-recovery migration went into the orphaned in-memory map.
 */
class ConcurrencyH1H3Test {

    private fun coder(id: String, file: String) = SliceSpec(
        id = id, role = AgentRole.CODER, title = id,
        files = listOf(file), prompt = "write $file",
    )

    private fun request(vararg slices: SliceSpec) =
        DelegateRequest(goal = "goal", slices = slices.toList())

    // ---------------------------------------------------------------- H1

    @Test
    fun stopDuringBatchSetupIsHonouredAndDoesNotPoisonNextBatch() =
        runBlocking {
            val stopArmed = AtomicBoolean(false)
            val stopAccepted = AtomicBoolean(false)
            lateinit var engine: SubagentEngine
            engine = SubagentEngine(
                runner = SliceRunner { context ->
                    // If the setup-window stop is lost, slice a runs
                    // (nearly) forever and the timeout fails the test.
                    if (context.slice.id == "a" && stopAccepted.get()) {
                        delay(60_000L)
                    }
                    SliceOutcome(
                        "done", filesWritten = context.slice.files,
                        tokensIn = 1, tokensOut = 1,
                    )
                },
                retryBackoffMs = 0L,
                batchId = "batch-h1-setup",
                onEvent = { event ->
                    // BATCH_STARTED fires inside delegate() setup,
                    // before states are published — exactly the
                    // window where the stop used to be dropped
                    // (stale terminal states from the prior batch,
                    // pending set already consumed).
                    if (event.kind == DelegateEventKind.BATCH_STARTED &&
                        stopArmed.compareAndSet(true, false)
                    ) {
                        stopAccepted.set(
                            engine.stopSlice("batch-h1-setup/a"),
                        )
                    }
                },
            )
            val first = engine.delegate(
                request(coder("a", "a.kt"), coder("b", "b.kt")),
            )
            assertTrue(first.allDone)

            stopArmed.set(true)
            val second = withTimeout(5_000L) {
                engine.delegate(
                    request(coder("a", "a.kt"), coder("b", "b.kt")),
                )
            }
            assertTrue(stopAccepted.get())
            assertEquals(
                SliceStatus.CANCELLED,
                second.slices.first { it.id == "a" }.status,
            )
            assertEquals(
                SliceStatus.DONE,
                second.slices.first { it.id == "b" }.status,
            )

            // The consumed stop must not poison a later batch.
            stopAccepted.set(false)
            val third = withTimeout(5_000L) {
                engine.delegate(
                    request(coder("a", "a.kt"), coder("b", "b.kt")),
                )
            }
            assertTrue(third.allDone)
        }

    @Test
    fun stopAllDuringBatchSetupStopsWholeBatch() = runBlocking {
        val stopAllArmed = AtomicBoolean(true)
        val ran = AtomicBoolean(false)
        lateinit var engine: SubagentEngine
        engine = SubagentEngine(
            runner = SliceRunner { context ->
                ran.set(true)
                delay(60_000L)
                SliceOutcome("done", filesWritten = context.slice.files)
            },
            retryBackoffMs = 0L,
            batchId = "batch-h1-stopall",
            onEvent = { event ->
                if (event.kind == DelegateEventKind.BATCH_STARTED &&
                    stopAllArmed.compareAndSet(true, false)
                ) {
                    engine.requestStopAll()
                }
            },
        )
        val result = withTimeout(5_000L) {
            engine.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        }
        assertFalse(ran.get())
        assertTrue(
            result.slices.all { it.status == SliceStatus.CANCELLED },
        )
    }

    // ---------------------------------------------------------------- H2

    @Test
    fun staleGenerationCannotClaimOrClearNewerSocket() {
        val claim = AtomicSocketClaim<String>()
        val (gen1, evicted1) = claim.beginAttempt()
        assertNull(evicted1)
        assertTrue(claim.claim("socket-1", gen1))
        // Idempotent for the same socket (creation + onOpen claim).
        assertTrue(claim.claim("socket-1", gen1))
        // Another socket cannot take the held slot.
        assertFalse(claim.claim("socket-x", gen1))

        // Setup timeout invalidates gen1; its late onOpen claim
        // must not resurrect the dead socket.
        assertTrue(claim.invalidateAttempt("socket-1", gen1))
        assertNull(claim.current())
        assertFalse(claim.claim("socket-1", gen1))

        val (gen2, _) = claim.beginAttempt()
        assertTrue(claim.claim("socket-2", gen2))
        // Stale attempt's late failure/close must not clear gen2.
        assertFalse(claim.invalidateAttempt("socket-1", gen1))
        assertEquals("socket-2", claim.current())
        assertTrue(claim.isCurrent("socket-2"))
        // Delayed error/goAway from the dead socket likewise.
        assertNull(claim.invalidateIfCurrent("socket-1"))
        assertEquals("socket-2", claim.current())
        // The current socket can still be invalidated.
        assertEquals("socket-2", claim.invalidateIfCurrent("socket-2"))
        assertNull(claim.current())
        assertFalse(claim.claim("socket-2", gen2))
    }

    @Test
    fun claimAfterStopIsRejectedAndStopEvictsClaimedSocket() {
        val stopped = AtomicBoolean(false)
        val claim = AtomicSocketClaim<String> { stopped.get() }
        val (gen, _) = claim.beginAttempt()
        stopped.set(true)
        assertFalse(claim.claim("socket-1", gen))

        val claim2 = AtomicSocketClaim<String>()
        val (gen2, _) = claim2.beginAttempt()
        assertTrue(claim2.claim("socket-2", gen2))
        // stop(): invalidateCurrent returns the claimed socket to
        // close, and the generation bump blocks any re-claim.
        assertEquals("socket-2", claim2.invalidateCurrent())
        assertFalse(claim2.claim("socket-2", gen2))
    }

    @Test
    fun concurrentClaimsForOneGenerationHaveExactlyOneWinner() {
        val claim = AtomicSocketClaim<String>()
        val (gen, _) = claim.beginAttempt()
        val winners = ConcurrentLinkedQueue<String>()
        val start = CountDownLatch(1)
        val threads = (1..16).map { i ->
            Thread {
                start.await()
                if (claim.claim("socket-$i", gen)) {
                    winners += "socket-$i"
                }
            }.apply { start() }
        }
        start.countDown()
        threads.forEach { it.join(5_000L) }
        assertEquals(1, winners.size)
        assertEquals(winners.single(), claim.current())
    }

    // ---------------------------------------------------------------- H3

    @Test
    fun writesAfterMigrationForwardToTargetThroughStaleReference() {
        val memory = MemoryPrefs()
        val target = MemoryPrefs()
        target.edit().putString("existing", "old").commit()
        memory.edit().putString("pairing", "new").commit()
        assertTrue(migrateMemoryPrefs(memory, target))
        assertEquals("new", target.getString("pairing", null))

        // A caller still holding the MemoryPrefs reference writes
        // after the swap: forwarded, not orphaned.
        memory.edit()
            .putString("late", "value")
            .remove("existing")
            .commit()
        assertEquals("value", target.getString("late", null))
        assertFalse(target.contains("existing"))
        // Reads through the stale reference see the target too.
        target.edit().putString("direct", "esp").commit()
        assertEquals("esp", memory.getString("direct", null))
        assertEquals("value", memory.getString("late", null))
        // Migration is idempotent; a different target is refused.
        assertTrue(migrateMemoryPrefs(memory, target))
        assertFalse(migrateMemoryPrefs(memory, MemoryPrefs()))
    }

    @Test
    fun writeRacingMigrationIsNotLost() {
        val backing = MemoryPrefs()
        val commitEntered = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        // Target whose migration commit blocks until released, so
        // the writer below provably races an in-flight migration.
        val target = object : SharedPreferences by backing {
            override fun edit(): SharedPreferences.Editor {
                val delegate = backing.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun commit(): Boolean {
                        commitEntered.countDown()
                        releaseCommit.await(5, TimeUnit.SECONDS)
                        return delegate.commit()
                    }
                }
            }
        }
        val memory = MemoryPrefs()
        memory.edit().putString("before", "1").commit()

        var migrateResult: Boolean? = null
        val migrator = Thread {
            migrateResult = migrateMemoryPrefs(memory, target)
        }.apply { start() }
        assertTrue(commitEntered.await(5, TimeUnit.SECONDS))

        val writerDone = AtomicBoolean(false)
        val writer = Thread {
            memory.edit().putString("racing", "2").commit()
            writerDone.set(true)
        }.apply { start() }
        // The writer must wait out the migration (lock), not slip
        // its write into the about-to-be-orphaned map.
        Thread.sleep(200L)
        assertFalse(writerDone.get())

        releaseCommit.countDown()
        migrator.join(5_000L)
        writer.join(5_000L)
        assertEquals(true, migrateResult)
        assertTrue(writerDone.get())
        assertEquals("1", backing.getString("before", null))
        assertEquals("2", backing.getString("racing", null))
    }

    @Test
    fun failedMigrationStaysMemoryOnlyAndRetryMergesLaterWrites() {
        val backing = MemoryPrefs()
        val failCommit = AtomicBoolean(true)
        val target = object : SharedPreferences by backing {
            override fun edit(): SharedPreferences.Editor {
                val delegate = backing.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun commit(): Boolean =
                        if (failCommit.get()) false else delegate.commit()
                }
            }
        }
        val memory = MemoryPrefs()
        memory.edit().putString("a", "1").commit()
        assertFalse(migrateMemoryPrefs(memory, target))
        // Still memory-only: later writes do not forward yet.
        memory.edit().putString("b", "2").commit()
        assertFalse(backing.contains("b"))
        failCommit.set(false)
        assertTrue(migrateMemoryPrefs(memory, target))
        assertEquals("1", backing.getString("a", null))
        assertEquals("2", backing.getString("b", null))
    }

    @Test
    fun listenerRegisteredBeforeMigrationKeepsReceivingEvents() {
        val memory = MemoryPrefs()
        val target = MemoryPrefs()
        val changedKeys = ConcurrentLinkedQueue<String>()
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                changedKeys += key
            }
        memory.registerOnSharedPreferenceChangeListener(listener)
        assertTrue(migrateMemoryPrefs(memory, target))
        // Forwarded write notifies via the target.
        memory.edit().putString("after", "v").commit()
        assertTrue("after" in changedKeys)
        memory.unregisterOnSharedPreferenceChangeListener(listener)
        memory.edit().putString("after2", "v").commit()
        assertFalse("after2" in changedKeys)
    }
}
