package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.DelegateRequest
import com.farid.websitebuilder.agents.MAX_REPORTED_TOKENS
import com.farid.websitebuilder.agents.MergeOutcome
import com.farid.websitebuilder.agents.SliceMerger
import com.farid.websitebuilder.agents.SliceOutcome
import com.farid.websitebuilder.agents.SliceRunner
import com.farid.websitebuilder.agents.SliceSpec
import com.farid.websitebuilder.agents.SliceStatus
import com.farid.websitebuilder.agents.SubagentEngine
import com.farid.websitebuilder.agents.accountUsageRound
import com.farid.websitebuilder.agents.clampReportedTokens
import com.farid.websitebuilder.agents.retryExceedsBudget
import com.farid.websitebuilder.agents.saturatingAddLong
import com.farid.websitebuilder.agents.saturatingAddTokens
import com.farid.websitebuilder.agents.unknownUsageFloorTokens
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.skills.FrontendDesignGate
import com.farid.websitebuilder.skills.SkillMeta
import com.farid.websitebuilder.skills.SkillStore
import com.farid.websitebuilder.skills.SkillTriggers
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Slice K: stop race, token clamp, frontend gate, shared store, hash, trigger cap. */
class SliceKFixTest {

    private fun coder(id: String, vararg files: String) = SliceSpec(
        id = id, role = AgentRole.CODER, title = id,
        files = files.toList(), prompt = "write ${files.toList()}",
    )

    @Test
    fun tokenUsageClampsAndSaturates() {
        assertEquals(MAX_REPORTED_TOKENS, clampReportedTokens(Int.MAX_VALUE))
        assertEquals(0, clampReportedTokens(-5))
        val round = accountUsageRound(Int.MAX_VALUE, Int.MAX_VALUE, null)
        assertTrue(round.hasUsage)
        assertEquals(MAX_REPORTED_TOKENS, round.tokensIn)
        assertEquals(MAX_REPORTED_TOKENS, round.tokensOut)
        assertEquals(
            Int.MAX_VALUE,
            saturatingAddTokens(Int.MAX_VALUE - 1, Int.MAX_VALUE),
        )
        assertEquals(Long.MAX_VALUE, saturatingAddLong(Long.MAX_VALUE - 1, 5L))
        // Bogus round counts cannot overflow the floor negative.
        assertTrue(unknownUsageFloorTokens(0, Int.MAX_VALUE, 0) > 0)
        // Huge actuals read as over budget, never wrapped under it.
        assertTrue(
            retryExceedsBudget(
                ledger = 100L, reservation = 100L,
                actualSpent = Long.MAX_VALUE, budget = 1_000L,
            ),
        )
    }

    @Test
    fun hugeReportedUsageDoesNotWrapOrBypassBudget() = runBlocking {
        // Barrier: both slices must be inside the runner before
        // either reports, else the first slice's huge usage can
        // budget-block the second (tokens 0) depending on timing.
        val entered = AtomicInteger(0)
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                entered.incrementAndGet()
                withTimeout(5_000L) {
                    while (entered.get() < 2) delay(5L)
                }
                SliceOutcome(
                    "done", filesWritten = context.slice.files,
                    tokensIn = Int.MAX_VALUE, tokensOut = Int.MAX_VALUE,
                    roundsRun = Int.MAX_VALUE, roundsWithUsage = 0,
                )
            },
            maxConcurrent = 2,
            retryBackoffMs = 0L,
            batchId = "batch-k-tokens",
        )
        val result = engine.delegate(
            DelegateRequest(
                goal = "goal",
                slices = listOf(coder("a", "a.kt"), coder("b", "b.kt")),
            ),
        )
        for (slice in result.slices) {
            assertTrue(slice.tokensIn in 0..Int.MAX_VALUE)
            assertTrue(slice.tokensOut >= 0)
            assertTrue(slice.tokensIn >= MAX_REPORTED_TOKENS)
        }
    }

    @Test
    fun stopQueuedSliceNeverRuns() = runBlocking {
        // Which slice wins the single permit is NOT slice order:
        // both are dispatched to Dispatchers.IO and either can
        // acquire first (CI release variant: b ran to DONE before
        // a entered, so stopSlice(b) correctly returned false for
        // a terminal slice and this test failed). So whichever
        // slice enters first holds the permit; the other is the
        // queued slice under test, identified from who entered.
        val enteredId = AtomicReference<String?>(null)
        val queuedRan = AtomicBoolean(false)
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                if (enteredId.compareAndSet(null, context.slice.id)) {
                    delay(60_000L)
                } else {
                    queuedRan.set(true)
                }
                SliceOutcome(
                    "done", filesWritten = context.slice.files,
                    tokensIn = 1, tokensOut = 1,
                )
            },
            maxConcurrent = 1,
            retryBackoffMs = 0L,
            batchId = "batch-k-stop",
        )
        val deferred = async {
            engine.delegate(
                DelegateRequest(
                    goal = "goal",
                    slices = listOf(coder("a", "a.kt"), coder("b", "b.kt")),
                ),
            )
        }
        withTimeout(5_000L) { while (enteredId.get() == null) delay(5L) }
        val runningId = enteredId.get()!!
        val queuedId = if (runningId == "a") "b" else "a"
        // The queued slice is registered but blocked on the
        // semaphore: the running slice holds the only permit
        // inside delay(), so the queued runner cannot have run.
        assertTrue(engine.stopSlice("batch-k-stop/$queuedId"))
        assertTrue(engine.stopSlice("batch-k-stop/$runningId"))
        val result = withTimeout(5_000L) { deferred.await() }
        assertFalse(queuedRan.get())
        assertEquals(
            SliceStatus.CANCELLED,
            result.slices.first { it.id == queuedId }.status,
        )
    }

    @Test
    fun stopDuringMergeStillCancels() = runBlocking {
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
                    delay(60_000L)
                }
                MergeOutcome(applied = slice.files)
            },
            retryBackoffMs = 0L,
            batchId = "batch-k-merge",
        )
        val deferred = async {
            engine.delegate(
                DelegateRequest(
                    goal = "goal",
                    slices = listOf(coder("a", "a.kt"), coder("b", "b.kt")),
                ),
            )
        }
        withTimeout(5_000L) { while (!mergeEntered.get()) delay(5L) }
        assertTrue(engine.stopSlice("batch-k-merge/a"))
        val result = withTimeout(5_000L) { deferred.await() }
        val a = result.slices.first { it.id == "a" }
        assertEquals(SliceStatus.CANCELLED, a.status)
        assertEquals(listOf("a.kt"), a.filesHeldBack)
    }

    @Test
    fun frontendGateCoversDelegateAndSrcJsTs() {
        val gate = FrontendDesignGate()
        assertNotNull(
            gate.checkWrites(
                ToolDefs.DELEGATE_SLICES,
                listOf("src/App.ts"),
            ),
        )
        assertTrue(FrontendDesignGate.isFrontendPath("src/App.ts"))
        assertTrue(FrontendDesignGate.isFrontendPath("src/main.js"))
        assertTrue(FrontendDesignGate.isFrontendPath("web/src/index.mjs"))
        // Deeper non-UI folders stay ungated.
        assertFalse(FrontendDesignGate.isFrontendPath("src/lib/format.ts"))
        assertFalse(FrontendDesignGate.isFrontendPath("server/api.ts"))
        gate.markSkillRead("frontend-design")
        assertNull(
            gate.checkWrites(ToolDefs.DELEGATE_SLICES, listOf("src/App.ts")),
        )
    }

    @Test
    fun skillStoreSharedProcessWide() {
        SkillStore.resetSharedForTest()
        try {
            val creates = AtomicInteger(0)
            val first = SkillStore.sharedStore {
                creates.incrementAndGet()
                SkillStore { null }
            }
            val second = SkillStore.sharedStore {
                creates.incrementAndGet()
                SkillStore { null }
            }
            assertSame(first, second)
            assertEquals(1, creates.get())
        } finally {
            SkillStore.resetSharedForTest()
        }
    }

    @Test
    fun hashFileCapsAndCancels() = runBlocking {
        val dir = Files.createTempDirectory("slice-k-hash").toFile()
        try {
            val small = File(dir, "small.txt").apply { writeText("hello") }
            val hash = Wiring.hashFile(small)
            assertNotNull(hash)
            assertEquals(64, hash!!.length)
            assertNull(Wiring.hashFile(File(dir, "missing.txt")))

            val big = File(dir, "big.bin").apply {
                writeBytes(ByteArray(2_048) { 1 })
            }
            val marker = Wiring.hashFile(big, maxBytes = 1_024L)
            assertTrue(marker!!.startsWith("oversize:2048:"))
            // Unchanged oversize file: same marker (merge may proceed);
            // never equal to absent/null.
            assertEquals(marker, Wiring.hashFile(big, maxBytes = 1_024L))

            // Cancellation propagates instead of completing the hash.
            val job = launch {
                try {
                    Wiring.hashFile(big, maxBytes = Long.MAX_VALUE)
                    fail("cancelled hash must not complete")
                } catch (e: CancellationException) {
                    throw e
                }
            }
            job.cancel()
            job.join()
            assertTrue(job.isCancelled)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun triggerPromptIsCapped() {
        val metas = listOf(
            SkillMeta(
                "frontend-design", "Design.",
                listOf("landing page"),
            ),
        )
        // Trigger beyond the cap is not scanned.
        val beyond = "x ".repeat(SkillTriggers.MAX_TRIGGER_PROMPT_CHARS) +
            "landing page"
        assertTrue(SkillTriggers.match(beyond, metas).isEmpty())
        // Trigger at the head still matches.
        assertEquals(
            listOf("frontend-design"),
            SkillTriggers.match("build a landing page", metas)
                .map { it.id },
        )
    }
}
