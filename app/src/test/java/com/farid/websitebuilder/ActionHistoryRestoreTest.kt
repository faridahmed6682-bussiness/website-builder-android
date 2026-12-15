package com.farid.websitebuilder

import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.ToolCall
import com.farid.websitebuilder.core.ToolCallStatus
import com.farid.websitebuilder.core.toolBroadcastStatus
import com.farid.websitebuilder.ui.ActionHistory
import com.farid.websitebuilder.ui.ActionHistoryRestore
import com.farid.websitebuilder.ui.ActionHistoryStepStatus
import com.farid.websitebuilder.ui.ChatItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Action history durability: cards rebuild from the persisted
 * transcript after kill/relaunch or a background/other-chat turn,
 * merge by id with the live stash, sweep stuck RUNNING steps,
 * and render cancelled tools as cancelled end-to-end.
 */
class ActionHistoryRestoreTest {

    private fun call(
        id: String,
        status: ToolCallStatus,
        summary: String = "write_file app.kt",
        resultJson: String? = """{"result":"wrote 12 lines"}""",
        startedAtMs: Long = 1_000L,
        finishedAtMs: Long = 2_000L,
    ) = ToolCall(
        id = id,
        name = "write_file",
        argumentsJson = """{"path":"app.kt"}""",
        status = status,
        resultJson = resultJson,
        summary = summary,
        startedAtMs = startedAtMs,
        finishedAtMs = finishedAtMs,
    )

    private fun message(
        id: String,
        content: String,
        createdAtMs: Long,
        toolCalls: List<ToolCall>,
    ) = ChatMessage(
        id = id,
        role = MessageRole.ASSISTANT,
        content = content,
        createdAtMs = createdAtMs,
        toolCalls = toolCalls,
    )

    @Test
    fun rebuildsStepsFromPersistedToolCalls() {
        // Blank-content assistant record: bubbles drop it, its
        // tool calls must still rebuild the card.
        val steps = ActionHistoryRestore.stepsFromMessages(
            listOf(
                message(
                    "m1", "", 900L,
                    listOf(call("c1", ToolCallStatus.SUCCEEDED)),
                ),
                message(
                    "m2", "done", 3_000L,
                    listOf(
                        call(
                            "c2", ToolCallStatus.FAILED,
                            resultJson = """{"result":"disk full"}""",
                            startedAtMs = 2_500L,
                            finishedAtMs = 2_900L,
                        ),
                    ),
                ),
            ),
        )
        assertEquals(listOf("c1", "c2"), steps.map { it.id })
        assertEquals(ChatItem.ToolStatus.DONE, steps[0].status)
        assertEquals("write_file app.kt", steps[0].title)
        assertEquals("write_file", steps[0].toolName)
        assertEquals("""{"path":"app.kt"}""", steps[0].argumentsSummary)
        // Result envelope unwrapped into RESULT, not raw JSON.
        assertEquals("wrote 12 lines", steps[0].resultSummary)
        assertEquals("", steps[0].errorSummary)
        assertEquals(1_000L, steps[0].startedAtMs)
        assertEquals(2_000L, steps[0].finishedAtMs)
        assertEquals(ChatItem.ToolStatus.FAILED, steps[1].status)
        assertFalse(steps[1].cancelled)
        assertEquals("disk full", steps[1].errorSummary)
        assertEquals("", steps[1].resultSummary)
    }

    @Test
    fun cumulativeRecordsDedupeByIdLastWins() {
        val running = call(
            "c1", ToolCallStatus.RUNNING,
            resultJson = null, finishedAtMs = 0L,
        )
        val finished = call("c1", ToolCallStatus.SUCCEEDED)
        val steps = ActionHistoryRestore.stepsFromMessages(
            listOf(
                message("m1", "", 900L, listOf(running)),
                message("m2", "done", 3_000L, listOf(finished)),
            ),
        )
        assertEquals(1, steps.size)
        assertEquals(ChatItem.ToolStatus.DONE, steps[0].status)
        assertEquals(2_000L, steps[0].finishedAtMs)
    }

    @Test
    fun blankCallIdsGetStableFallbackIds() {
        val steps = ActionHistoryRestore.stepsFromMessages(
            listOf(
                message(
                    "m1", "", 900L,
                    listOf(
                        call("", ToolCallStatus.SUCCEEDED),
                        call("", ToolCallStatus.SUCCEEDED),
                    ),
                ),
            ),
        )
        assertEquals(
            listOf("restored-m1-0", "restored-m1-1"),
            steps.map { it.id },
        )
    }

    @Test
    fun cancelledCallRestoresAsCancelledNotFailed() {
        val steps = ActionHistoryRestore.stepsFromMessages(
            listOf(
                message(
                    "m1", "", 900L,
                    listOf(call("c1", ToolCallStatus.CANCELLED)),
                ),
            ),
        )
        assertTrue(steps[0].cancelled)
        // Render model: ⊘ Cancelled, never ✕ Failed.
        assertEquals(
            ActionHistoryStepStatus.CANCELLED,
            ActionHistory.stepOf(steps[0]).status,
        )
        assertFalse(ActionHistory.stepOf(steps[0]).let {
            it.status == ActionHistoryStepStatus.FAILED
        })
    }

    @Test
    fun mergeRestoredTerminalBeatsLiveRunning() {
        // Missed finish broadcast: live stash still spins, the
        // persisted record finished — card must close.
        val restored = ActionHistoryRestore.stepsFromMessages(
            listOf(
                message(
                    "m1", "", 900L,
                    listOf(call("c1", ToolCallStatus.SUCCEEDED)),
                ),
            ),
        )
        val live = listOf(
            ChatItem.ToolStep(
                id = "c1",
                title = "write_file app.kt",
                status = ChatItem.ToolStatus.RUNNING,
                startedAtMs = 1_100L,
            ),
        )
        val merged = ActionHistoryRestore.mergeSteps(restored, live)
        assertEquals(1, merged.size)
        assertEquals(ChatItem.ToolStatus.DONE, merged[0].status)
        assertEquals(2_000L, merged[0].finishedAtMs)
        // Earliest start kept across both copies.
        assertEquals(1_000L, merged[0].startedAtMs)
    }

    @Test
    fun mergeLiveTerminalBeatsRestoredRunning() {
        val restored = ActionHistoryRestore.stepsFromMessages(
            listOf(
                message(
                    "m1", "", 900L,
                    listOf(
                        call(
                            "c1", ToolCallStatus.RUNNING,
                            resultJson = null, finishedAtMs = 0L,
                        ),
                    ),
                ),
            ),
        )
        val live = listOf(
            ChatItem.ToolStep(
                id = "c1",
                title = "write_file app.kt",
                status = ChatItem.ToolStatus.FAILED,
                cancelled = true,
                startedAtMs = 1_000L,
                finishedAtMs = 1_500L,
            ),
            // Live-only step (not persisted yet) joins the card.
            ChatItem.ToolStep(
                id = "c2",
                title = "read_file b.kt",
                status = ChatItem.ToolStatus.RUNNING,
                startedAtMs = 1_600L,
            ),
        )
        val merged = ActionHistoryRestore.mergeSteps(restored, live)
        assertEquals(listOf("c1", "c2"), merged.map { it.id })
        assertTrue(merged[0].cancelled)
        assertEquals(1_500L, merged[0].finishedAtMs)
        // Blank live fields fill from the persisted record.
        assertEquals(
            """{"path":"app.kt"}""", merged[0].argumentsSummary,
        )
        assertEquals(ChatItem.ToolStatus.RUNNING, merged[1].status)
    }

    @Test
    fun mergeConflictingTerminalsTrustPersisted() {
        val restored = listOf(
            ChatItem.ToolStep(
                id = "c1", title = "t",
                status = ChatItem.ToolStatus.FAILED,
                cancelled = true,
                startedAtMs = 100L, finishedAtMs = 200L,
            ),
        )
        val live = listOf(
            ChatItem.ToolStep(
                id = "c1", title = "t",
                status = ChatItem.ToolStatus.DONE,
                resultSummary = "ok",
                startedAtMs = 100L, finishedAtMs = 200L,
            ),
        )
        val merged = ActionHistoryRestore.mergeSteps(restored, live)
        assertTrue(merged[0].cancelled)
        assertEquals(ChatItem.ToolStatus.FAILED, merged[0].status)
    }

    @Test
    fun sweepClosesRunningStepsAsInterrupted() {
        val steps = listOf(
            ChatItem.ToolStep(
                id = "c1", title = "stuck",
                status = ChatItem.ToolStatus.RUNNING,
                startedAtMs = 100L,
            ),
            ChatItem.ToolStep(
                id = "c2", title = "done",
                status = ChatItem.ToolStatus.DONE,
                startedAtMs = 100L, finishedAtMs = 200L,
            ),
            ChatItem.ToolStep(
                id = "c3", title = "already cancelled",
                status = ChatItem.ToolStatus.FAILED,
                cancelled = true,
                startedAtMs = 100L, finishedAtMs = 150L,
            ),
        )
        val swept = ActionHistoryRestore.sweepRunning(steps, 999L)
        assertEquals(ChatItem.ToolStatus.FAILED, swept[0].status)
        assertTrue(swept[0].cancelled)
        assertEquals(999L, swept[0].finishedAtMs)
        assertEquals(
            ActionHistoryRestore.INTERRUPTED_NOTE,
            swept[0].errorSummary,
        )
        assertEquals(
            ActionHistoryStepStatus.CANCELLED,
            ActionHistory.stepOf(swept[0]).status,
        )
        // Terminal steps untouched.
        assertEquals(steps[1], swept[1])
        assertEquals(steps[2], swept[2])
    }

    @Test
    fun restoredRunningStepSweepsWhenNoTurnLive() {
        // Process death mid-tool: persisted RUNNING, relaunch
        // restore + sweep closes it instead of spinning.
        val restored = ActionHistoryRestore.stepsFromMessages(
            listOf(
                message(
                    "m1", "", 900L,
                    listOf(
                        call(
                            "c1", ToolCallStatus.RUNNING,
                            resultJson = null, finishedAtMs = 0L,
                        ),
                    ),
                ),
            ),
        )
        assertEquals(
            ChatItem.ToolStatus.RUNNING, restored[0].status,
        )
        val swept = ActionHistoryRestore.sweepRunning(
            restored, 5_000L,
        )
        assertTrue(swept[0].cancelled)
        assertEquals(5_000L, swept[0].finishedAtMs)
    }

    @Test
    fun cancelledBroadcastMappingEndToEnd() {
        // Sender: CANCELLED -> "cancelled" (not "failed"/"done").
        assertEquals(
            "cancelled",
            toolBroadcastStatus(false, ToolCallStatus.CANCELLED),
        )
        assertEquals(
            "failed",
            toolBroadcastStatus(false, ToolCallStatus.FAILED),
        )
        assertEquals(
            "running",
            toolBroadcastStatus(true, ToolCallStatus.CANCELLED),
        )
        // Receiver: "cancelled" -> cancelled=true.
        val (status, cancelled) =
            ActionHistoryRestore.parseBroadcastStatus("cancelled")
        assertEquals(ChatItem.ToolStatus.FAILED, status)
        assertTrue(cancelled)
        assertEquals(
            ChatItem.ToolStatus.DONE to false,
            ActionHistoryRestore.parseBroadcastStatus("done"),
        )
        assertEquals(
            ChatItem.ToolStatus.FAILED to false,
            ActionHistoryRestore.parseBroadcastStatus("failed"),
        )
        assertEquals(
            ChatItem.ToolStatus.RUNNING to false,
            ActionHistoryRestore.parseBroadcastStatus(null),
        )
        assertEquals(
            ChatItem.ToolStatus.RUNNING to false,
            ActionHistoryRestore.parseBroadcastStatus("running"),
        )
    }

    @Test
    fun capsDropOldestFinishedKeepRunning() {
        val steps = (1..5).map { i ->
            ChatItem.ToolStep(
                id = "c$i", title = "t$i",
                status = if (i == 1) {
                    ChatItem.ToolStatus.RUNNING
                } else {
                    ChatItem.ToolStatus.DONE
                },
                startedAtMs = i.toLong(),
            )
        }
        val capped = ActionHistoryRestore.capSteps(steps, 3)
        // Oldest finished (c2, c3) go; the running c1 stays.
        assertEquals(listOf("c1", "c4", "c5"), capped.map { it.id })
    }

    @Test
    fun stashBoundsChatsAndSteps() {
        val stash = mutableMapOf<String, List<ChatItem.ToolStep>>()
        val many = (1..10).map { i ->
            ChatItem.ToolStep(
                id = "c$i", title = "t",
                status = ChatItem.ToolStatus.DONE,
            )
        }
        ActionHistoryRestore.stashSteps(
            stash, "a", many, maxChats = 2, maxSteps = 4,
        )
        assertEquals(4, stash.getValue("a").size)
        ActionHistoryRestore.stashSteps(
            stash, "b", many, maxChats = 2, maxSteps = 4,
        )
        ActionHistoryRestore.stashSteps(
            stash, "c", many, maxChats = 2, maxSteps = 4,
        )
        assertEquals(2, stash.size)
        assertTrue(stash.containsKey("c"))
        // Blank session never stashes.
        ActionHistoryRestore.stashSteps(stash, "", many)
        assertEquals(2, stash.size)
    }
}
