package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.DelegateEventKind
import com.farid.websitebuilder.agents.DelegateRequest
import com.farid.websitebuilder.agents.MergeOutcome
import com.farid.websitebuilder.agents.SliceMerger
import com.farid.websitebuilder.agents.SliceOutcome
import com.farid.websitebuilder.agents.SliceResult
import com.farid.websitebuilder.agents.SliceRunner
import com.farid.websitebuilder.agents.SliceSpec
import com.farid.websitebuilder.agents.SliceStatus
import com.farid.websitebuilder.agents.StopReason
import com.farid.websitebuilder.agents.SubagentEngine
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coder completeness regressions: a partial write set is not DONE,
 * the NO_CHANGE_NEEDED marker must be the exact first summary line,
 * and merger reports are intersected with the written set (every
 * written file merged XOR held back).
 */
class SubagentEnginePartialExactMergeTest {

    private fun coder(id: String, vararg files: String) = SliceSpec(
        id = id, role = AgentRole.CODER, title = id,
        files = files.toList(), prompt = "write ${files.toList()}",
    )

    private fun request(vararg slices: SliceSpec) =
        DelegateRequest(goal = "goal", slices = slices.toList())

    @Test
    fun partialCoderWriteSetFailsAndNeverMerges() = runBlocking {
        val mergedSlices = CopyOnWriteArrayList<String>()
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                when (context.slice.id) {
                    // Exact marker does not excuse a partial set:
                    // it is only for writing nothing at all.
                    "a" -> SliceOutcome(
                        "NO_CHANGE_NEEDED\nwrote one of two",
                        filesWritten = listOf("a1.kt"),
                        tokensIn = 1, tokensOut = 1,
                    )
                    else -> SliceOutcome(
                        "done",
                        filesWritten = context.slice.files,
                        tokensIn = 1, tokensOut = 1,
                    )
                }
            },
            merger = SliceMerger { slice, result ->
                mergedSlices += slice.id
                MergeOutcome(applied = result.filesWritten)
            },
            retryBackoffMs = 0L,
            batchId = "batch-partial",
        )
        val tester = SliceSpec(
            id = "t", role = AgentRole.TESTER, title = "t",
            files = listOf("a1.kt", "a2.kt"),
            dependsOn = listOf("a"), prompt = "verify",
        )
        val result = engine.delegate(
            request(
                coder("a", "a1.kt", "a2.kt"),
                coder("b", "b.kt"),
                tester,
            ),
        )
        val a = result.slices.first { it.id == "a" }
        assertEquals(SliceStatus.FAILED, a.status)
        assertEquals(StopReason.MISSING_ASSIGNED_FILES, a.stopReason)
        assertEquals(listOf("a1.kt"), a.filesWritten)
        assertTrue(a.filesMerged.isEmpty())
        assertTrue(a.error!!.contains("a2.kt"))
        assertFalse(a.isComplete)
        // Partial staging never reaches the merger; the full
        // sibling still merges, and the dependent does not run.
        assertEquals(listOf("b"), mergedSlices.toList())
        assertTrue(result.slices.first { it.id == "b" }.isComplete)
        assertEquals(
            StopReason.DEPENDENCY_FAILED,
            result.slices.first { it.id == "t" }.stopReason,
        )
        assertFalse(result.allDone)
    }

    @Test
    fun noChangeMarkerMustBeExactFirstLine() = runBlocking {
        val summaries = mapOf(
            "colon" to "NO_CHANGE_NEEDED: verified a.kt",
            "suffix" to "NO_CHANGE_NEEDED verified a.kt",
            "period" to "NO_CHANGE_NEEDED.",
            "lower" to "no_change_needed\nverified",
            "exact" to "NO_CHANGE_NEEDED\nverified a.kt",
            "padded" to "  NO_CHANGE_NEEDED  \nverified a.kt",
        )
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                SliceOutcome(
                    summaries.getValue(context.slice.id),
                    filesWritten = emptyList(),
                    tokensIn = 1, tokensOut = 1,
                )
            },
            retryBackoffMs = 0L,
            batchId = "batch-exact-marker",
        )
        val result = engine.delegate(
            request(
                *summaries.keys.map { coder(it, "$it.kt") }
                    .toTypedArray(),
            ),
        )
        for (id in listOf("colon", "suffix", "period", "lower")) {
            val slice = result.slices.first { it.id == id }
            assertEquals(id, SliceStatus.FAILED, slice.status)
            assertEquals(
                id,
                StopReason.NO_FILES_WRITTEN,
                slice.stopReason,
            )
        }
        for (id in listOf("exact", "padded")) {
            val slice = result.slices.first { it.id == id }
            assertEquals(id, SliceStatus.DONE, slice.status)
            assertTrue(id, slice.isComplete)
        }
        assertFalse(result.allDone)
    }

    @Test
    fun mergerReportIsIntersectedWithWrittenSet() = runBlocking {
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                SliceOutcome(
                    "done",
                    filesWritten = context.slice.files,
                    tokensIn = 1, tokensOut = 1,
                )
            },
            merger = object : SliceMerger {
                override suspend fun merge(
                    slice: SliceSpec,
                    result: SliceResult,
                ): MergeOutcome = merge(slice, result) {}

                override suspend fun merge(
                    slice: SliceSpec,
                    result: SliceResult,
                    onApplied: (String) -> Unit,
                ): MergeOutcome = when (slice.id) {
                    // Bogus + duplicate + case-variant applied,
                    // overlapping/bogus held-back, a2 unaccounted.
                    "a" -> MergeOutcome(
                        applied = listOf("A1.KT", "evil.kt", "a1.kt"),
                        heldBack = listOf("a1.kt", "evil2.kt"),
                    )
                    // Ledger-only applied, plus a bogus callback.
                    "b" -> {
                        onApplied("evil.kt")
                        onApplied("b.kt")
                        MergeOutcome()
                    }
                    // Empty outcome: nothing landed, not complete.
                    else -> MergeOutcome()
                }
            },
            retryBackoffMs = 0L,
            batchId = "batch-merger-intersect",
        )
        val result = engine.delegate(
            request(
                coder("a", "a1.kt", "a2.kt"),
                coder("b", "b.kt"),
                coder("c", "c.kt"),
            ),
        )
        val a = result.slices.first { it.id == "a" }
        assertEquals(listOf("a1.kt"), a.filesMerged)
        // a2 was neither applied nor reported held back: it is
        // held back, never silently complete. a1 applied wins
        // over its overlapping held-back entry.
        assertEquals(listOf("a2.kt"), a.filesHeldBack)
        assertEquals(SliceStatus.DONE, a.status)
        assertFalse(a.isComplete)

        val b = result.slices.first { it.id == "b" }
        assertEquals(listOf("b.kt"), b.filesMerged)
        assertTrue(b.filesHeldBack.isEmpty())
        assertTrue(b.isComplete)

        val c = result.slices.first { it.id == "c" }
        assertTrue(c.filesMerged.isEmpty())
        assertEquals(listOf("c.kt"), c.filesHeldBack)
        assertFalse(c.isComplete)
        assertFalse(result.allDone)

        // No bogus path reaches the event log or coordinator text.
        assertTrue(
            result.events.none { it.detail.contains("evil") },
        )
        assertFalse(result.toCoordinatorText().contains("evil"))
        assertTrue(
            result.events.any {
                it.kind == DelegateEventKind.MERGE_HELD_BACK &&
                    it.sliceId == "a" &&
                    it.detail.contains("a2.kt")
            },
        )
    }
}
