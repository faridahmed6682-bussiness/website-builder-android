package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.DelegateRequest
import com.farid.websitebuilder.agents.MergeOutcome
import com.farid.websitebuilder.agents.SliceMerger
import com.farid.websitebuilder.agents.SliceOutcome
import com.farid.websitebuilder.agents.SliceRunner
import com.farid.websitebuilder.agents.SliceSpec
import com.farid.websitebuilder.agents.SliceStatus
import com.farid.websitebuilder.agents.StagingCleanup
import com.farid.websitebuilder.agents.SubagentEngine
import com.farid.websitebuilder.agents.accountUsageRound
import com.farid.websitebuilder.agents.trainsOnPromptsFromThrowable
import com.farid.websitebuilder.health.ApiHealthChecker
import com.farid.websitebuilder.health.HealthEntry
import com.farid.websitebuilder.health.HealthKind
import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.health.HealthStatus
import com.farid.websitebuilder.health.healthDisabledAfterVerdict
import com.farid.websitebuilder.health.healthEntryAfterLocalFailure
import com.farid.websitebuilder.health.healthRunEarnsLastRunStamp
import com.farid.websitebuilder.health.shouldReviveHealthKey
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pass 5 agents/+health/ regressions: DONE-unmerged stoppable
 * (H-1), cancel/timeout progress ledger + trains label (M-1),
 * stop-during-merge applied split (M-2), usage accounting (M-3),
 * health verdict preservation / leaked revive / disabled truth
 * (M-4/M-5), pre-delegate stop (M-6), staging + batchId lows.
 */
class AgentsHealthPass5Test {

    private fun coder(
        id: String,
        file: String,
        deps: List<String> = emptyList(),
    ) = SliceSpec(
        id = id, role = AgentRole.CODER, title = id,
        files = listOf(file), dependsOn = deps, prompt = "write $file",
    )

    private fun request(vararg slices: SliceSpec) =
        DelegateRequest(goal = "goal", slices = slices.toList())

    // ---------------------------------------------------------------- H-1

    @Test
    fun doneUnmergedSliceIsStoppableAndNeverMerges() = runBlocking {
        val mergeEntered = AtomicBoolean(false)
        val mergedSlices = CopyOnWriteArrayList<String>()
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                SliceOutcome(
                    "done", filesWritten = context.slice.files,
                    tokensIn = 1, tokensOut = 1,
                )
            },
            merger = SliceMerger { slice, _ ->
                mergedSlices += slice.id
                if (slice.id == "a") {
                    mergeEntered.set(true)
                    delay(60_000L) // a merging; b DONE-unmerged
                }
                MergeOutcome(applied = slice.files)
            },
            retryBackoffMs = 0L,
            batchId = "batch-h1",
        )
        val deferred = async {
            engine.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        }
        withTimeout(5_000L) { while (!mergeEntered.get()) delay(5L) }
        val bState = engine.states.value.first { it.id == "b" }
        // Not DONE/terminal while unmerged: stop must reach it.
        assertEquals(SliceStatus.RUNNING, bState.status)
        assertTrue(bState.mergePending)
        assertEquals(null, bState.finishedAtMs)
        assertTrue(engine.hasStoppableSlice("batch-h1/b"))
        assertEquals(2, engine.stoppableCount())
        // Stop-all covers both the merging and the pending slice.
        assertEquals(2, engine.requestStopAll())
        val result = withTimeout(5_000L) { deferred.await() }
        val b = result.slices.first { it.id == "b" }
        assertEquals(SliceStatus.CANCELLED, b.status)
        assertEquals(emptyList<String>(), b.filesMerged)
        assertEquals(listOf("b.kt"), b.filesHeldBack)
        assertFalse("b" in mergedSlices)
        assertFalse(result.allDone)
    }

    // ---------------------------------------------------------------- M-1

    @Test
    fun stoppedSliceKeepsProgressTokensRoundsAndFloor() = runBlocking {
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                if (context.slice.id == "a") {
                    // Two rounds done (usage on one), third in flight.
                    context.reportProgress(
                        "round 2", trainsOnPrompts = true,
                        tokensIn = 900, tokensOut = 100,
                        roundsRun = 3, roundsWithUsage = 1,
                    )
                    delay(60_000L)
                }
                SliceOutcome(
                    "done", filesWritten = context.slice.files,
                    tokensIn = 1, tokensOut = 1,
                )
            },
            retryBackoffMs = 0L,
            batchId = "batch-m1",
        )
        val deferred = async {
            engine.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        }
        withTimeout(5_000L) {
            while (engine.states.value.firstOrNull { it.id == "a" }
                    ?.tokensIn != 900
            ) {
                delay(5L)
            }
        }
        assertTrue(engine.stopSlice("batch-m1/a"))
        val result = withTimeout(5_000L) { deferred.await() }
        val a = result.slices.first { it.id == "a" }
        assertEquals(SliceStatus.CANCELLED, a.status)
        // 900 reported + 2 usage-less rounds floored at 12k.
        assertEquals(900 + 2 * 12_000, a.tokensIn)
        assertEquals(100, a.tokensOut)
        assertTrue(a.trainsOnPrompts)
    }

    @Test
    fun bareThrowKeepsLedgerAndTrainsLabelFromException() = runBlocking {
        class PartialLike(val trainsOnPrompts: Boolean) :
            Exception("stream died")

        assertTrue(trainsOnPromptsFromThrowable(PartialLike(true)))
        assertFalse(trainsOnPromptsFromThrowable(PartialLike(false)))
        assertTrue(
            trainsOnPromptsFromThrowable(
                RuntimeException("wrap", PartialLike(true)),
            ),
        )
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                if (context.slice.id == "a") {
                    context.reportProgress(
                        "round 1", tokensIn = 500, tokensOut = 50,
                        roundsRun = 1, roundsWithUsage = 1,
                    )
                    throw PartialLike(true)
                }
                SliceOutcome(
                    "done", filesWritten = context.slice.files,
                    tokensIn = 1, tokensOut = 1,
                )
            },
            retryBackoffMs = 0L,
        )
        val result = engine.delegate(
            request(coder("a", "a.kt"), coder("b", "b.kt")),
        )
        val a = result.slices.first { it.id == "a" }
        assertEquals(SliceStatus.FAILED, a.status)
        assertEquals(500, a.tokensIn)
        assertEquals(50, a.tokensOut)
        assertTrue(a.trainsOnPrompts)
        assertTrue(result.trainsOnPrompts)
    }

    // ---------------------------------------------------------------- M-2

    @Test
    fun stopDuringMergeReportsAppliedSplit() = runBlocking {
        val mergeEntered = AtomicBoolean(false)
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                SliceOutcome(
                    "done", filesWritten = context.slice.files,
                    tokensIn = 1, tokensOut = 1,
                )
            },
            merger = object : SliceMerger {
                override suspend fun merge(
                    slice: SliceSpec,
                    result: com.farid.websitebuilder.agents.SliceResult,
                ): MergeOutcome = MergeOutcome(applied = slice.files)

                override suspend fun merge(
                    slice: SliceSpec,
                    result: com.farid.websitebuilder.agents.SliceResult,
                    onApplied: (String) -> Unit,
                ): MergeOutcome {
                    if (slice.id == "a") {
                        onApplied("a.kt") // landed before the stop
                        mergeEntered.set(true)
                        delay(60_000L)
                    }
                    return MergeOutcome(applied = slice.files)
                }
            },
            retryBackoffMs = 0L,
            batchId = "batch-m2",
        )
        val twoFiles = coder("a", "a.kt").copy(files = listOf("a.kt", "a2.kt"))
        val deferred = async {
            engine.delegate(request(twoFiles, coder("b", "b.kt")))
        }
        withTimeout(5_000L) { while (!mergeEntered.get()) delay(5L) }
        assertTrue(engine.stopSlice("batch-m2/a"))
        val result = withTimeout(5_000L) { deferred.await() }
        val a = result.slices.first { it.id == "a" }
        assertEquals(SliceStatus.CANCELLED, a.status)
        assertEquals(listOf("a.kt"), a.filesMerged)
        assertEquals(listOf("a2.kt"), a.filesHeldBack)
        assertFalse(a.isComplete)
    }

    // ---------------------------------------------------------------- M-3

    @Test
    fun usageAccountingRejectsEmptyAndUsesTotal() {
        // "usage": {} / all-zero: not a usage round (floor applies).
        assertFalse(accountUsageRound(null, null, null).hasUsage)
        assertFalse(accountUsageRound(0, 0, 0).hasUsage)
        // Total-only: charged, as input.
        val totalOnly = accountUsageRound(null, null, 700)
        assertTrue(totalOnly.hasUsage)
        assertEquals(700, totalOnly.tokensIn)
        assertEquals(0, totalOnly.tokensOut)
        // Split wins over total.
        val split = accountUsageRound(100, 20, 999)
        assertTrue(split.hasUsage)
        assertEquals(100, split.tokensIn)
        assertEquals(20, split.tokensOut)
    }

    // ---------------------------------------------------------------- M-6

    @Test
    fun stopBeforeDelegateIsHonoured() = runBlocking {
        val ran = AtomicBoolean(false)
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                ran.set(true)
                SliceOutcome("done", filesWritten = context.slice.files)
            },
            retryBackoffMs = 0L,
            batchId = "batch-m6",
        )
        // Registered but states not yet published (prune window).
        engine.requestStopAll()
        val result = engine.delegate(
            request(coder("a", "a.kt"), coder("b", "b.kt")),
        )
        assertFalse(ran.get())
        assertTrue(
            result.slices.all { it.status == SliceStatus.CANCELLED },
        )

        val engine2 = SubagentEngine(
            runner = SliceRunner { context ->
                if (context.slice.id == "a") delay(60_000L)
                SliceOutcome("done", filesWritten = context.slice.files)
            },
            retryBackoffMs = 0L,
            batchId = "batch-m6b",
        )
        assertTrue(engine2.stopSlice("batch-m6b/a"))
        assertFalse(engine2.stopSlice("other/a"))
        val result2 = withTimeout(5_000L) {
            engine2.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        }
        assertEquals(SliceStatus.CANCELLED, result2.slices[0].status)
        assertEquals(SliceStatus.DONE, result2.slices[1].status)
    }

    @Test
    fun batchIdWithSlashIsRejected() {
        try {
            SubagentEngine(
                runner = SliceRunner {
                    SliceOutcome("done", filesWritten = it.slice.files)
                },
                batchId = "a/b",
            )
            fail("batchId with '/' must be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    // ------------------------------------------------------------- M-4/M-5

    private fun entry(
        status: HealthStatus,
        disabled: Boolean = false,
        checkedAtMs: Long = 1_000L,
        skipUntilMs: Long = 0L,
    ) = HealthEntry(
        id = "key-1", kind = HealthKind.KEY, providerId = "gemini",
        providerName = "Gemini", maskedLabel = "AIza••••",
        status = status, disabled = disabled,
        checkedAtMs = checkedAtMs, skipUntilMs = skipUntilMs,
    )

    @Test
    fun localFailurePreservesPreviousVerdict() {
        val dead = entry(HealthStatus.DEAD_401, disabled = true)
        val fallback = entry(HealthStatus.UNKNOWN, checkedAtMs = 9_999L)
        assertEquals(dead, healthEntryAfterLocalFailure(dead, fallback))
        val lane = entry(
            HealthStatus.QUOTA_429, skipUntilMs = 5_000L,
        )
        assertEquals(lane, healthEntryAfterLocalFailure(lane, fallback))
        // No previous: UNKNOWN, unstamped, no skip window.
        val fresh = healthEntryAfterLocalFailure(null, fallback)
        assertEquals(HealthStatus.UNKNOWN, fresh.status)
        assertEquals(0L, fresh.checkedAtMs)
        assertEquals(0L, fresh.skipUntilMs)
    }

    @Test
    fun leaked403DisabledKeyRevivesOnOk() {
        assertTrue(
            shouldReviveHealthKey(
                true, entry(HealthStatus.DEAD_401, disabled = true),
            ),
        )
        assertTrue(
            shouldReviveHealthKey(
                true,
                entry(HealthStatus.FORBIDDEN_403, disabled = true),
            ),
        )
        // Manual disable / plain 403 park: never auto-revive.
        assertFalse(
            shouldReviveHealthKey(
                true,
                entry(HealthStatus.FORBIDDEN_403, disabled = false),
            ),
        )
        assertFalse(
            shouldReviveHealthKey(true, entry(HealthStatus.OK)),
        )
        assertFalse(shouldReviveHealthKey(false, null))
    }

    @Test
    fun snapshotDisabledFollowsStoreOutcome() {
        // Pool threw: snapshot must not assert the disable.
        assertFalse(
            healthDisabledAfterVerdict(
                intendedDisabled = true, feedbackSucceeded = false,
                storeDisabledAfter = null, disabledBefore = false,
            ),
        )
        // Pool silently no-oped: store re-read wins.
        assertFalse(
            healthDisabledAfterVerdict(
                intendedDisabled = true, feedbackSucceeded = true,
                storeDisabledAfter = false, disabledBefore = false,
            ),
        )
        // Revive landed in store.
        assertFalse(
            healthDisabledAfterVerdict(
                intendedDisabled = false, feedbackSucceeded = true,
                storeDisabledAfter = false, disabledBefore = true,
            ),
        )
        // No re-read available, feedback ok: intended.
        assertTrue(
            healthDisabledAfterVerdict(
                intendedDisabled = true, feedbackSucceeded = true,
                storeDisabledAfter = null, disabledBefore = false,
            ),
        )
    }

    // ---------------------------------------------------------------- L-2

    @Test
    fun lastRunStampNeedsProbedKeysAndFutureStampIsStale() {
        // Lanes probed, keys planned but never reached: no stamp.
        assertFalse(
            healthRunEarnsLastRunStamp(
                includeKeys = true, includeLanes = true,
                successfulKeys = 0, successfulLanes = 4,
                keysPlanned = 40, previousHasKeys = true,
            ),
        )
        // Keys actually probed (partial ok): stamp.
        assertTrue(
            healthRunEarnsLastRunStamp(
                includeKeys = true, includeLanes = true,
                successfulKeys = 3, successfulLanes = 0,
                keysPlanned = 40, previousHasKeys = true,
            ),
        )
        // Lanes-only over key verdicts: no stamp.
        assertFalse(
            healthRunEarnsLastRunStamp(
                includeKeys = false, includeLanes = true,
                successfulKeys = 0, successfulLanes = 4,
                keysPlanned = 0, previousHasKeys = true,
            ),
        )
        val now = 10_000_000_000L
        assertTrue(
            ApiHealthChecker.isStale(
                HealthSnapshot(lastRunAtMs = now + 3_600_000L), now,
            ),
        )
        assertFalse(
            ApiHealthChecker.isStale(
                HealthSnapshot(lastRunAtMs = now), now + 60_000L,
            ),
        )
    }

    // ---------------------------------------------------------------- L-4

    @Test
    fun stagingFutureMtimeAndEmptyRunDoNotStick() {
        val root = Files.createTempDirectory("staging5").toFile()
        try {
            val now = 10_000_000_000L
            fun runDir(name: String, mtime: Long): File {
                val dir = File(root, "s/$name").apply { mkdirs() }
                File(dir, "slice/file.kt").apply {
                    parentFile?.mkdirs(); writeText("x")
                    setLastModified(mtime)
                    parentFile?.setLastModified(mtime)
                }
                dir.setLastModified(mtime)
                return dir
            }
            // Future-dated file, old run: ages out by TTL.
            val future = runDir("future", now - 8L * 24 * 3_600_000L)
            File(future, "slice/file.kt")
                .setLastModified(now + 365L * 24 * 3_600_000L)
            // Empty held-back-marked run: deleted, not kept 7 days.
            val empty = File(root, "s/empty").apply { mkdirs() }
            File(empty, StagingCleanup.HELD_BACK_MARKER).createNewFile()
            StagingCleanup.markHeldBack(empty)
            val deleted = StagingCleanup.prune(
                stagingRoot = root, nowMs = now,
                maxRunsPerSession = 5,
            )
            assertEquals(2, deleted)
            assertFalse(future.exists())
            assertFalse(empty.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
