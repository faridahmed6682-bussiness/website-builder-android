package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.DelegateRequest
import com.farid.websitebuilder.agents.MergeOutcome
import com.farid.websitebuilder.agents.SliceMerger
import com.farid.websitebuilder.agents.SliceOutcome
import com.farid.websitebuilder.agents.SliceResult
import com.farid.websitebuilder.agents.SliceRunner
import com.farid.websitebuilder.agents.SliceSpec
import com.farid.websitebuilder.agents.SliceStatus
import com.farid.websitebuilder.agents.StagingCleanup
import com.farid.websitebuilder.agents.StopReason
import com.farid.websitebuilder.agents.SubagentEngine
import com.farid.websitebuilder.agents.TransientSliceException
import com.farid.websitebuilder.agents.retryExceedsBudget
import com.farid.websitebuilder.agents.sliceTokenReservation
import com.farid.websitebuilder.agents.validateDelegateRequest
import com.farid.websitebuilder.health.HealthClassifier
import com.farid.websitebuilder.health.HealthCodec
import com.farid.websitebuilder.health.HealthEntry
import com.farid.websitebuilder.health.HealthKind
import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.health.HealthStatus
import com.farid.websitebuilder.health.healthRunEarnsFreshStamp
import com.farid.websitebuilder.health.orderHealthKeys
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.MaskedKey
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pass 3 agents/+health/ regressions: budget reservation (input term,
 * unknown-usage floor, retry actuals), settle/merge gating (held-back,
 * no-write coder, round cap), staging prune exemptions, health
 * classifier windows/markers, force ordering and freshness stamp.
 * Pure logic + fake runner/merger; no network, no Android.
 */
class AgentsHealthPass3Test {

    private fun coder(id: String, file: String, deps: List<String> = emptyList()) =
        SliceSpec(
            id = id,
            role = AgentRole.CODER,
            title = id,
            files = listOf(file),
            dependsOn = deps,
            prompt = "write $file",
        )

    private fun request(vararg slices: SliceSpec) =
        DelegateRequest(goal = "goal", slices = slices.toList())

    // ------------------------------------------------------------ budget

    @Test
    fun reservationIncludesInputAllowance() {
        // 8 rounds x (8k output + 12k estimated input), not output-only 64k.
        assertEquals(160_000L, sliceTokenReservation(AgentRole.CODER))
        assertEquals(
            6L * (8_000L + 12_000L),
            sliceTokenReservation(AgentRole.RESEARCH),
        )
    }

    @Test
    fun sliceThatCannotReserveInputPlusOutputDoesNotRun() = runBlocking {
        val ran = AtomicInteger(0)
        val engine = SubagentEngine(
            runner = SliceRunner {
                ran.incrementAndGet()
                SliceOutcome("done", filesWritten = listOf("a.kt"), tokensIn = 1, tokensOut = 1)
            },
            // Above the old output-only reservation (64k), below the
            // input+output reservation (160k): must not run.
            batchTokenBudget = 100_000L,
            retryBackoffMs = 0L,
        )
        val result = engine.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        assertEquals(0, ran.get())
        assertTrue(result.slices.all { it.stopReason == StopReason.BUDGET_EXCEEDED })
        assertFalse(result.allDone)
    }

    @Test
    fun unknownUsageIsFlooredNotReleasedAsZero() = runBlocking {
        val ran = CopyOnWriteArrayList<String>()
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                ran += context.slice.id
                // Provider reported no usage at all.
                SliceOutcome("done", filesWritten = context.slice.files)
            },
            maxConcurrent = 1,
            // Exactly one coder reservation: after slice a settles with
            // the unknown-usage floor charged, slice b cannot reserve.
            batchTokenBudget = sliceTokenReservation(AgentRole.CODER),
            retryBackoffMs = 0L,
        )
        // b in the next wave so admission order is deterministic.
        val result = engine.delegate(
            request(coder("a", "a.kt"), coder("b", "b.kt", deps = listOf("a"))),
        )
        assertEquals(listOf("a"), ran)
        assertEquals(SliceStatus.DONE, result.slices[0].status)
        assertTrue(result.slices[0].tokensIn > 0)
        assertEquals(StopReason.BUDGET_EXCEEDED, result.slices[1].stopReason)
    }

    @Test
    fun retryBudgetCheckReadsActualSpend() {
        // M-6: the retry is projected at a FULL fresh reservation on
        // top of actuals. Ledger 300k (own 160k reservation inside),
        // actual 50k: 300-160+50+160 = 350k fits.
        assertFalse(
            retryExceedsBudget(
                ledger = 300_000L, reservation = 160_000L,
                actualSpent = 50_000L, budget = 400_000L,
            ),
        )
        // Ledger at budget: even a small actual spend refuses,
        // because the retry can spend another whole reservation
        // (the old unspent-remainder projection admitted this).
        assertTrue(
            retryExceedsBudget(
                ledger = 400_000L, reservation = 160_000L,
                actualSpent = 50_000L, budget = 400_000L,
            ),
        )
        assertTrue(
            retryExceedsBudget(
                ledger = 400_000L, reservation = 160_000L,
                actualSpent = 200_000L, budget = 400_000L,
            ),
        )
        // Disabled budget never refuses.
        assertFalse(
            retryExceedsBudget(
                ledger = 999_999L, reservation = 1L,
                actualSpent = 999_999L, budget = 0L,
            ),
        )
    }

    @Test
    fun transientRetryCarriesTokensAndTrainsLabel() = runBlocking {
        val attempts = AtomicInteger(0)
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                if (context.slice.id == "a" && attempts.incrementAndGet() == 1) {
                    throw TransientSliceException(
                        "429", tokensIn = 10, tokensOut = 5,
                        trainsOnPrompts = true,
                    )
                }
                SliceOutcome(
                    "done",
                    filesWritten = context.slice.files,
                    tokensIn = 20,
                    tokensOut = 10,
                )
            },
            retryBackoffMs = 0L,
        )
        val result = engine.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        val a = result.slices.first { it.id == "a" }
        assertEquals(SliceStatus.DONE, a.status)
        assertEquals(2, a.attempts)
        assertEquals(30, a.tokensIn)
        assertEquals(15, a.tokensOut)
        assertTrue(a.trainsOnPrompts)
        assertTrue(result.trainsOnPrompts)
        assertTrue(result.toCoordinatorText().contains("trains-on-prompts"))
    }

    // ------------------------------------------------------ settle/merge

    @Test
    fun coderThatWritesNothingFailsAndBlocksDependents() = runBlocking {
        val ran = CopyOnWriteArrayList<String>()
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                ran += context.slice.id
                if (context.slice.id == "a") {
                    SliceOutcome("looks fine already", tokensIn = 5, tokensOut = 5)
                } else {
                    SliceOutcome(
                        "done",
                        filesWritten = context.slice.files,
                        tokensIn = 5,
                        tokensOut = 5,
                    )
                }
            },
            retryBackoffMs = 0L,
        )
        val result = engine.delegate(
            request(coder("a", "a.kt"), coder("b", "b.kt", deps = listOf("a"))),
        )
        val a = result.slices.first { it.id == "a" }
        val b = result.slices.first { it.id == "b" }
        assertEquals(SliceStatus.FAILED, a.status)
        assertEquals(StopReason.NO_FILES_WRITTEN, a.stopReason)
        assertEquals(StopReason.DEPENDENCY_FAILED, b.stopReason)
        assertEquals(listOf("a"), ran)
        assertFalse(result.allDone)
    }

    @Test
    fun heldBackMergeIsNotAllDoneAndBlocksDependents() = runBlocking {
        val ran = CopyOnWriteArrayList<String>()
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                ran += context.slice.id
                SliceOutcome(
                    "done",
                    filesWritten = context.slice.files,
                    tokensIn = 5,
                    tokensOut = 5,
                )
            },
            merger = SliceMerger { slice, _ ->
                if (slice.id == "a") {
                    MergeOutcome(applied = emptyList(), heldBack = slice.files)
                } else {
                    MergeOutcome(applied = slice.files, heldBack = emptyList())
                }
            },
            retryBackoffMs = 0L,
        )
        val result = engine.delegate(
            request(coder("a", "a.kt"), coder("b", "b.kt", deps = listOf("a"))),
        )
        val a = result.slices.first { it.id == "a" }
        val b = result.slices.first { it.id == "b" }
        assertEquals(listOf("a.kt"), a.filesHeldBack)
        assertFalse(a.isComplete)
        assertFalse(result.allDone)
        assertEquals(StopReason.DEPENDENCY_FAILED, b.stopReason)
        assertTrue(b.error.orEmpty().contains("held back"))
        assertEquals(listOf("a"), ran)
    }

    @Test
    fun roundCapOutcomeIsFailedAndNeverMerged() = runBlocking {
        val merges = AtomicInteger(0)
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                SliceOutcome(
                    "partial",
                    filesWritten = context.slice.files,
                    tokensIn = 5,
                    tokensOut = 5,
                    stopReason = StopReason.MAX_ROUNDS,
                )
            },
            merger = SliceMerger { slice, _ ->
                merges.incrementAndGet()
                MergeOutcome(applied = slice.files)
            },
            retryBackoffMs = 0L,
        )
        val result = engine.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        assertEquals(0, merges.get())
        assertTrue(result.slices.all { it.status == SliceStatus.FAILED })
        assertFalse(result.allDone)
    }

    @Test
    fun validationRejectsCaseVariantOverlapAndCycles() {
        val overlap = validateDelegateRequest(
            request(coder("a", "src/App.kt"), coder("b", "SRC/app.kt")),
        )
        assertTrue(overlap.errors.any { it.contains("disjoint") })

        val cycle = validateDelegateRequest(
            request(
                coder("a", "a.kt", deps = listOf("b")),
                coder("b", "b.kt", deps = listOf("a")),
            ),
        )
        assertTrue(cycle.errors.any { it.contains("cycle") })
    }

    // ---------------------------------------------------- staging prune

    private fun runDir(root: File, session: String, name: String, mtime: Long): File {
        val dir = File(root, "$session/$name").apply { mkdirs() }
        File(dir, "slice/file.kt").apply {
            parentFile?.mkdirs()
            writeText("x")
            setLastModified(mtime)
            parentFile?.setLastModified(mtime)
        }
        dir.setLastModified(mtime)
        return dir
    }

    @Test
    fun stagingPruneProtectsActiveAndHeldBackRuns() {
        val root = Files.createTempDirectory("staging").toFile()
        try {
            val now = 10_000_000_000L
            // Oldest = active, second-oldest = held-back, then 6 normal.
            val active = runDir(root, "s", "active", now - 8_000L)
            val held = runDir(root, "s", "held", now - 7_000L)
            val normal = (1..6).map { i ->
                runDir(root, "s", "run$i", now - (6 - i) * 1_000L)
            }
            val deleted = StagingCleanup.prune(
                stagingRoot = root,
                nowMs = now,
                maxAgeMs = Long.MAX_VALUE / 2,
                maxRunsPerSession = 5,
                activeRunDirs = setOf(active),
                heldBackRunDirs = setOf(held),
            )
            // Cap 5 applies to the 6 normal runs only: oldest normal goes.
            assertEquals(1, deleted)
            assertTrue(active.isDirectory)
            assertTrue(held.isDirectory)
            assertFalse(normal.first().exists())
            assertTrue(normal.drop(1).all { it.isDirectory })

            // Held-back is exempt from the cap, not the TTL.
            val deletedByTtl = StagingCleanup.prune(
                stagingRoot = root,
                nowMs = now + StagingCleanup.DEFAULT_MAX_AGE_MS + 10_000L,
                heldBackRunDirs = setOf(held),
            )
            assertTrue(deletedByTtl > 0)
            assertFalse(held.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun stagingPruneUsesNewestFileMtimeInsideRun() {
        val root = Files.createTempDirectory("staging").toFile()
        try {
            val now = 10_000_000_000L
            // Run dir looks ancient, but a staged file inside is fresh
            // (batch still writing): must survive the TTL.
            val run = runDir(root, "s", "live", now - 30L * 24 * 3600_000L)
            File(run, "slice/file.kt").setLastModified(now)
            val deleted = StagingCleanup.prune(stagingRoot = root, nowMs = now)
            assertEquals(0, deleted)
            assertTrue(run.isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    // ------------------------------------------------------------ health

    @Test
    fun classifierWindowsAndDailyMarkers() {
        val now = 1_700_000_000_000L
        // Lane DEAD capped at 1 h; key DEAD persists no window.
        assertEquals(
            now + HealthClassifier.LANE_DEAD_SKIP_MS,
            HealthClassifier.skipUntilMs(HealthStatus.DEAD_401, HealthKind.LANE, now),
        )
        assertEquals(
            0L,
            HealthClassifier.skipUntilMs(HealthStatus.DEAD_401, HealthKind.KEY, now),
        )
        // Transient key verdicts persist no window; lanes get 10 min.
        assertEquals(
            0L,
            HealthClassifier.skipUntilMs(HealthStatus.SERVER_5XX, HealthKind.KEY, now),
        )
        assertEquals(
            now + HealthClassifier.LANE_ERROR_SKIP_MS,
            HealthClassifier.skipUntilMs(HealthStatus.TIMEOUT, HealthKind.LANE, now),
        )
        // OK / UNKNOWN never skip.
        assertEquals(
            0L,
            HealthClassifier.skipUntilMs(HealthStatus.OK, HealthKind.LANE, now),
        )
        // Bare "daily" is not a daily marker; strong markers are.
        assertFalse(HealthClassifier.isDailyQuota(429, null, "daily limit is 100; retry soon"))
        // H-1: Gemini uses this phrase for per-minute quotas too.
        assertFalse(HealthClassifier.isDailyQuota(429, null, "quota exceeded for metric x"))
        assertFalse(
            HealthClassifier.isDailyQuota(
                429, null,
                "Quota exceeded for metric: generativelanguage.googleapis.com/" +
                    "generate_requests, limit: 15, quotaId: " +
                    "GenerateRequestsPerMinutePerProjectPerModel-FreeTier",
            ),
        )
        assertTrue(
            HealthClassifier.isDailyQuota(
                429, null,
                "Quota exceeded for metric: x, quotaId: " +
                    "GenerateRequestsPerDayPerProjectPerModel-FreeTier",
            ),
        )
        // Concrete Retry-After decides alone, both ways.
        assertFalse(HealthClassifier.isDailyQuota(429, 60L, "requests per day exceeded"))
        assertTrue(HealthClassifier.isDailyQuota(429, 7_200L, "slow down"))
        // Gemini invalid-key 400 classifies DEAD; plain 400 does not.
        assertEquals(
            HealthStatus.DEAD_401,
            HealthClassifier.classify(400, "API_KEY_INVALID"),
        )
        assertEquals(HealthStatus.UNKNOWN, HealthClassifier.classify(400, "bad request"))
        assertEquals(HealthStatus.UNKNOWN, HealthClassifier.classify(200, modelCount = 0))
    }

    @Test
    fun healthCodecRoundTrips() {
        val snapshot = HealthSnapshot(
            entries = listOf(
                HealthEntry(
                    id = "key-abc",
                    kind = HealthKind.KEY,
                    providerId = "gemini",
                    providerName = "Gemini",
                    maskedLabel = "AIza••••",
                    group = "a|b@example.com",
                    status = HealthStatus.QUOTA_429,
                    httpStatus = 429,
                    checkedAtMs = 123L,
                    skipUntilMs = 456L,
                ),
            ),
            checkedAtMs = 999L,
        )
        assertEquals(snapshot, HealthCodec.decode(HealthCodec.encode(snapshot)))
        assertEquals(HealthSnapshot(), HealthCodec.decode("garbage"))
    }

    private fun masked(id: String, disabled: Boolean) = MaskedKey(
        id = id,
        provider = KeyProvider.GEMINI,
        hint = "AIza",
        group = "",
        label = "",
        addedAtMs = 0L,
        disabled = disabled,
    )

    @Test
    fun forceOrderingInterleavesBands() {
        val previous = HealthSnapshot(
            entries = listOf(
                HealthEntry(
                    id = "dead", kind = HealthKind.KEY, providerId = "gemini",
                    providerName = "Gemini", maskedLabel = "x",
                    status = HealthStatus.DEAD_401, disabled = true,
                    checkedAtMs = 100L,
                ),
            ),
        )
        val keys = listOf(
            masked("enabled", disabled = false),
            masked("disabled", disabled = true),
            masked("dead", disabled = true),
        )
        // L-1: round-robin dead -> enabled -> disabled, so the dead
        // band cannot starve enabled keys before the deadline.
        assertEquals(
            listOf("dead", "enabled", "disabled"),
            orderHealthKeys(keys, previous, force = true).map { it.id },
        )
        assertEquals(
            listOf("enabled", "disabled", "dead"),
            orderHealthKeys(keys, previous, force = false).map { it.id },
        )
    }

    @Test
    fun capDeferredRunDoesNotEarnFreshStamp() {
        assertTrue(
            healthRunEarnsFreshStamp(
                completed = true, includeKeys = true,
                includeLanes = true, capDeferredKeys = 0,
            ),
        )
        // 40 of 300 probed cleanly is still not a full sweep.
        assertFalse(
            healthRunEarnsFreshStamp(
                completed = true, includeKeys = true,
                includeLanes = true, capDeferredKeys = 260,
            ),
        )
        assertFalse(
            healthRunEarnsFreshStamp(
                completed = false, includeKeys = true,
                includeLanes = true, capDeferredKeys = 0,
            ),
        )
        assertFalse(
            healthRunEarnsFreshStamp(
                completed = true, includeKeys = false,
                includeLanes = true, capDeferredKeys = 0,
            ),
        )
    }

    @Test
    fun sliceResultCompletenessNeedsNoHeldBack() {
        val done = SliceResult(
            id = "a", role = AgentRole.CODER,
            status = SliceStatus.DONE, stopReason = StopReason.COMPLETED,
        )
        assertTrue(done.isComplete)
        assertFalse(done.copy(filesHeldBack = listOf("a.kt")).isComplete)
    }
}
