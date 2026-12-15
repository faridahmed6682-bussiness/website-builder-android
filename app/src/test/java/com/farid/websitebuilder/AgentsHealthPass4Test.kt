package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.DelegateRequest
import com.farid.websitebuilder.agents.MergeOutcome
import com.farid.websitebuilder.agents.SliceFailureException
import com.farid.websitebuilder.agents.SliceMerger
import com.farid.websitebuilder.agents.SliceOutcome
import com.farid.websitebuilder.agents.SliceRunner
import com.farid.websitebuilder.agents.SliceSpec
import com.farid.websitebuilder.agents.SliceStatus
import com.farid.websitebuilder.agents.StagingCleanup
import com.farid.websitebuilder.agents.StopReason
import com.farid.websitebuilder.agents.SubagentEngine
import com.farid.websitebuilder.agents.unknownUsageFloorTokens
import com.farid.websitebuilder.health.ApiHealthChecker
import com.farid.websitebuilder.health.HealthClassifier
import com.farid.websitebuilder.health.HealthCodec
import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.health.ProbeResult
import com.farid.websitebuilder.health.orderHealthKeys
import com.farid.websitebuilder.health.shouldRecordProbe
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.MaskedKey
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pass 4 agents/+health/ regressions: per-minute 429 not daily
 * (H-1), recordProbe null-status guard (H-2), last-run freshness
 * (M-3), trains label on failure/progress (M-4), qualified stop +
 * merge stop (M-5), per-round usage floor (M-6), held-back marker
 * (M-7), no-change coder + assigned-write intersection (M-8),
 * force interleave (L-1), leaked-403 classifier (L-5).
 */
class AgentsHealthPass4Test {

    private fun coder(id: String, file: String, deps: List<String> = emptyList()) =
        SliceSpec(
            id = id, role = AgentRole.CODER, title = id,
            files = listOf(file), dependsOn = deps, prompt = "write $file",
        )

    private fun request(vararg slices: SliceSpec) =
        DelegateRequest(goal = "goal", slices = slices.toList())

    // ------------------------------------------------------------- H-1/H-2

    @Test
    fun perMinuteQuotaBodyIsNeverDaily() {
        val perMinute = "Quota exceeded for metric: " +
            "generativelanguage.googleapis.com/generate_requests, " +
            "quotaId: GenerateRequestsPerMinutePerProjectPerModel"
        assertFalse(HealthClassifier.isDailyQuota(429, null, perMinute))
        // Per-minute signal wins even beside daily wording.
        assertFalse(
            HealthClassifier.isDailyQuota(
                429, null, "$perMinute (daily quota exceeded elsewhere)",
            ),
        )
        assertTrue(
            HealthClassifier.isDailyQuota(
                429, null,
                "quotaId: GenerateRequestsPerDayPerProjectPerModel",
            ),
        )
    }

    @Test
    fun recordProbeOnlyWhenProviderReached() {
        assertFalse(shouldRecordProbe(ProbeResult(httpStatus = null)))
        assertFalse(
            shouldRecordProbe(
                ProbeResult(httpStatus = null, timedOut = true),
            ),
        )
        assertFalse(
            shouldRecordProbe(
                ProbeResult(httpStatus = 502, synthetic = true),
            ),
        )
        assertTrue(shouldRecordProbe(ProbeResult(httpStatus = 200)))
        assertTrue(shouldRecordProbe(ProbeResult(httpStatus = 429)))
        assertTrue(shouldRecordProbe(ProbeResult(httpStatus = 502)))
    }

    @Test
    fun leaked403Classifier() {
        assertTrue(
            HealthClassifier.isLeakedKey403(
                403, "Your API key was reported as leaked",
            ),
        )
        assertFalse(HealthClassifier.isLeakedKey403(403, "forbidden"))
        assertFalse(
            HealthClassifier.isLeakedKey403(401, "reported as leaked"),
        )
    }

    // ---------------------------------------------------------------- M-3

    @Test
    fun lastRunDrivesStalenessAndCodec() {
        val now = 10_000_000_000L
        // Cap-deferred pool: no full sweep ever, but a run just now.
        val snapshot = HealthSnapshot(checkedAtMs = 0L, lastRunAtMs = now)
        assertFalse(ApiHealthChecker.isStale(snapshot, now + 60_000L))
        assertTrue(
            ApiHealthChecker.isStale(
                snapshot, now + ApiHealthChecker.STALE_AFTER_MS + 1,
            ),
        )
        assertTrue(ApiHealthChecker.isStale(HealthSnapshot(), now))
        assertEquals(snapshot, HealthCodec.decode(HealthCodec.encode(snapshot)))
        // v1 header still decodes, lastRun falls back to checkedAt.
        val v1 = HealthCodec.decode("v1|12345")
        assertEquals(12345L, v1.checkedAtMs)
        assertEquals(12345L, v1.lastRunAtMs)
    }

    // ---------------------------------------------------------------- M-4

    @Test
    fun trainsLabelSurvivesProgressThenFailure() = runBlocking {
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                if (context.slice.id == "a") {
                    context.reportProgress(
                        "round done", trainsOnPrompts = true,
                    )
                    throw IllegalStateException("boom")
                }
                SliceOutcome(
                    "done", filesWritten = context.slice.files,
                    tokensIn = 1, tokensOut = 1,
                )
            },
            retryBackoffMs = 0L,
        )
        val result = engine.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        val a = result.slices.first { it.id == "a" }
        assertEquals(SliceStatus.FAILED, a.status)
        assertTrue(a.trainsOnPrompts)
        assertTrue(result.trainsOnPrompts)
    }

    @Test
    fun sliceFailureCarriesTokensAndLabel() = runBlocking {
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                if (context.slice.id == "a") {
                    throw SliceFailureException(
                        "no provider", tokensIn = 700, tokensOut = 30,
                        trainsOnPrompts = true,
                        filesWritten = listOf("a.kt", "evil.kt"),
                    )
                }
                SliceOutcome(
                    "done", filesWritten = context.slice.files,
                    tokensIn = 1, tokensOut = 1,
                )
            },
            retryBackoffMs = 0L,
        )
        val result = engine.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        val a = result.slices.first { it.id == "a" }
        assertEquals(700, a.tokensIn)
        assertEquals(30, a.tokensOut)
        assertTrue(a.trainsOnPrompts)
        // Unassigned paths are intersected out (M-8).
        assertEquals(listOf("a.kt"), a.filesWritten)
    }

    // ---------------------------------------------------------------- M-5

    @Test
    fun qualifiedStopOnlyMatchesOwnBatch() = runBlocking {
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                // Never completes on its own (cancellable gate, not
                // a 5 s delay racing the stop below): the slices
                // can only settle by being stopped.
                CompletableDeferred<Unit>().await()
                SliceOutcome("done", filesWritten = context.slice.files)
            },
            retryBackoffMs = 0L,
            batchId = "batch-1",
        )
        val deferred = async {
            engine.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        }
        withTimeout(30_000L) {
            while (engine.states.value.isEmpty()) delay(5L)
        }
        assertEquals("batch-1/a", engine.states.value[0].qualifiedId)
        assertFalse(engine.stopSlice("batch-2/a"))
        assertFalse(engine.hasStoppableSlice("batch-2/a"))
        assertTrue(engine.hasStoppableSlice("batch-1/a"))
        assertTrue(engine.stopSlice("batch-1/a"))
        assertTrue(engine.stopSlice("batch-1/b"))
        val result = withTimeout(30_000L) { deferred.await() }
        assertTrue(
            result.slices.all { it.status == SliceStatus.CANCELLED },
        )
    }

    @Test
    fun stopDuringMergeHoldsBackAndCancels() = runBlocking {
        val mergeEntered = AtomicBoolean(false)
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                SliceOutcome(
                    "done", filesWritten = context.slice.files,
                    tokensIn = 1, tokensOut = 1,
                )
            },
            merger = SliceMerger { slice, _ ->
                if (slice.id == "a") {
                    mergeEntered.set(true)
                    // Stopped mid-merge: a cancellable gate, not a
                    // 60 s delay that would pin the suite if the
                    // stop ever failed to cancel the merge.
                    CompletableDeferred<Unit>().await()
                }
                MergeOutcome(applied = slice.files)
            },
            retryBackoffMs = 0L,
            batchId = "batch-merge",
        )
        val deferred = async {
            engine.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        }
        withTimeout(30_000L) { while (!mergeEntered.get()) delay(5L) }
        assertTrue(engine.stopSlice("batch-merge/a"))
        val result = withTimeout(30_000L) { deferred.await() }
        val a = result.slices.first { it.id == "a" }
        assertEquals(SliceStatus.CANCELLED, a.status)
        assertEquals(StopReason.CANCELLED, a.stopReason)
        assertEquals(listOf("a.kt"), a.filesHeldBack)
        assertFalse(result.allDone)
    }

    // ---------------------------------------------------------------- M-6

    @Test
    fun usageFloorIsPerMissingRound() {
        // 8 rounds, usage on 1: 7 rounds floored.
        assertEquals(7 * 12_000, unknownUsageFloorTokens(1, 8, 1))
        assertEquals(0, unknownUsageFloorTokens(500, 8, 8))
        assertEquals(8 * 12_000, unknownUsageFloorTokens(0, 8, 0))
        // Legacy runner (no round counts): old behaviour.
        assertEquals(12_000, unknownUsageFloorTokens(0, 0, 0))
        assertEquals(0, unknownUsageFloorTokens(5, 0, 0))
    }

    // ---------------------------------------------------------------- M-8

    @Test
    fun noChangeCoderSettlesDoneAndUnblocksDependents() = runBlocking {
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                if (context.slice.id == "a") {
                    SliceOutcome(
                        "NO_CHANGE_NEEDED\nverified a.kt already correct",
                        tokensIn = 5, tokensOut = 5,
                    )
                } else {
                    SliceOutcome(
                        "done", filesWritten = context.slice.files,
                        tokensIn = 5, tokensOut = 5,
                    )
                }
            },
            retryBackoffMs = 0L,
        )
        val result = engine.delegate(
            request(coder("a", "a.kt"), coder("b", "b.kt", deps = listOf("a"))),
        )
        assertEquals(SliceStatus.DONE, result.slices[0].status)
        assertTrue(result.allDone)
    }

    @Test
    fun unassignedWriteDoesNotCountAsWroteSomething() = runBlocking {
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                SliceOutcome(
                    "done", filesWritten = listOf("not-assigned.kt"),
                    tokensIn = 5, tokensOut = 5,
                )
            },
            retryBackoffMs = 0L,
        )
        val result = engine.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        assertTrue(
            result.slices.all {
                it.stopReason == StopReason.NO_FILES_WRITTEN
            },
        )
    }

    // ---------------------------------------------------------------- M-7/L-4

    @Test
    fun heldBackMarkerSurvivesWithoutRegistry() {
        val root = Files.createTempDirectory("staging").toFile()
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
            val held = runDir("held", now - 7_000L)
            StagingCleanup.markHeldBack(held)
            // Marker mtime is wall-clock now; age it back so ordering
            // is by the run's own files, as after a restart + TTL.
            File(held, StagingCleanup.HELD_BACK_MARKER)
                .setLastModified(now - 7_000L)
            val normal = (1..6).map { i ->
                runDir("run$i", now - (6 - i) * 1_000L)
            }
            // No registry sets passed (post-restart): marker exempts.
            val deleted = StagingCleanup.prune(
                stagingRoot = root, nowMs = now,
                maxAgeMs = Long.MAX_VALUE / 2, maxRunsPerSession = 5,
            )
            assertEquals(1, deleted)
            assertTrue(held.isDirectory)
            assertFalse(normal.first().exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun stagingWalkDoesNotFollowSymlinkCycle() {
        val root = Files.createTempDirectory("staging").toFile()
        try {
            val now = System.currentTimeMillis()
            val run = File(root, "s/run1").apply { mkdirs() }
            File(run, "file.kt").writeText("x")
            runCatching {
                Files.createSymbolicLink(
                    File(run, "loop").toPath(), run.toPath(),
                )
            }
            val deleted = StagingCleanup.prune(stagingRoot = root, nowMs = now)
            assertEquals(0, deleted)
            assertTrue(run.isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- L-1

    @Test
    fun forceInterleaveReachesEnabledKeysEarly() {
        fun masked(id: String, disabled: Boolean) = MaskedKey(
            id = id, provider = KeyProvider.GEMINI, hint = "AIza",
            group = "", label = "", addedAtMs = 0L, disabled = disabled,
        )
        val deadEntries = (1..20).map { i ->
            com.farid.websitebuilder.health.HealthEntry(
                id = "dead$i",
                kind = com.farid.websitebuilder.health.HealthKind.KEY,
                providerId = "gemini", providerName = "Gemini",
                maskedLabel = "x",
                status = com.farid.websitebuilder.health.HealthStatus.DEAD_401,
                disabled = true, checkedAtMs = i.toLong(),
            )
        }
        val previous = HealthSnapshot(entries = deadEntries)
        val keys = (1..20).map { masked("dead$it", disabled = true) } +
            masked("enabled", disabled = false)
        val ordered = orderHealthKeys(keys, previous, force = true)
        // Enabled key is second, not 21st after the whole dead band.
        assertEquals("enabled", ordered[1].id)
    }
}
