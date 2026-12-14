package com.farid.websitebuilder

import com.farid.websitebuilder.ui.ActionHistory
import com.farid.websitebuilder.ui.ActionHistoryBoxTone
import com.farid.websitebuilder.ui.ActionHistoryRow
import com.farid.websitebuilder.ui.ActionHistoryStepStatus
import com.farid.websitebuilder.ui.ActionHistoryStepType
import com.farid.websitebuilder.ui.ChatActivityVisibility
import com.farid.websitebuilder.ui.ChatItem
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Grouped "Action history" card model: one card per contiguous
 * activity run, site header labels, expanded-while-running
 * default with a user override, and scrubbed/capped detail
 * boxes. Pure JVM — no Android views.
 */
class ActionHistoryTest {

    private val base = 1_700_000_000_000L // 22:13:20 UTC

    private fun tool(
        id: String,
        status: ChatItem.ToolStatus = ChatItem.ToolStatus.DONE,
        startedAtMs: Long? = base,
        finishedAtMs: Long? = base + 4_000L,
        argumentsSummary: String = "",
        resultSummary: String = "",
        errorSummary: String = "",
        detail: String = "",
        cancelled: Boolean = false,
    ) = ChatItem.ToolStep(
        id = id,
        title = "Connected lane ($id)",
        detail = detail,
        status = status,
        toolName = "connect_lane",
        argumentsSummary = argumentsSummary,
        resultSummary = resultSummary,
        errorSummary = errorSummary,
        startedAtMs = startedAtMs,
        finishedAtMs = finishedAtMs,
        cancelled = cancelled,
    )

    private fun thinking(
        id: String,
        summary: String = "Plan the reply.",
        finishedAtMs: Long? = base + 4_000L,
    ) = ChatItem.Thinking(
        id = id,
        summary = summary,
        modelLabel = "glm-4.7-flash",
        startedAtMs = base,
        finishedAtMs = finishedAtMs,
    )

    private fun groups(
        items: List<ChatItem>,
        showActivity: Boolean = true,
    ) = ActionHistory.project(items, showActivity)
        .filterIsInstance<ActionHistoryRow.Group>()
        .map { it.group }

    @Test
    fun contiguousActivityRunBecomesOneCard() {
        val items = listOf(
            ChatItem.Message("m1", ChatItem.Role.USER, "Reply: OK2"),
            tool("t1"),
            thinking("k1"),
            tool("t2"),
            ChatItem.Message("m2", ChatItem.Role.ASSISTANT, "OK2"),
            tool("t3"),
            ChatItem.Message("m3", ChatItem.Role.USER, "again"),
        )
        val rows = ActionHistory.project(items)
        // Bubble, ONE card for t1+k1+t2, bubble, card for t3, bubble.
        assertEquals(5, rows.size)
        assertTrue(rows[0] is ActionHistoryRow.Message)
        assertTrue(rows[2] is ActionHistoryRow.Message)
        val first = (rows[1] as ActionHistoryRow.Group).group
        assertEquals(3, first.stepCount)
        assertEquals("3 steps", first.stepsLabel)
        assertEquals(
            listOf("t:t1", "k:k1", "t:t2"),
            first.steps.map { it.id },
        )
        val second = (rows[3] as ActionHistoryRow.Group).group
        assertEquals(1, second.stepCount)
        assertEquals("1 step", second.stepsLabel)
    }

    @Test
    fun appendingStepsKeepsCardIdentity() {
        val before = groups(listOf(tool("t1"))).single()
        val after = groups(listOf(tool("t1"), thinking("k1"))).single()
        // Same anchor (first step) => same card id, so the
        // adapter's Show/Hide override survives the append.
        assertEquals(before.id, after.id)
        assertEquals("action-history:t:t1", after.id)
    }

    @Test
    fun hiddenModeProjectsMessagesOnly() {
        val items = listOf(
            ChatItem.Message("m1", ChatItem.Role.USER, "hi"),
            tool("t1"),
            thinking("k1"),
        )
        val rows = ActionHistory.project(items, showActivity = false)
        assertEquals(1, rows.size)
        assertTrue(rows.single() is ActionHistoryRow.Message)
        // Default policy: cards shown; opt-out hides activity.
        assertTrue(
            ChatActivityVisibility.SHOW_TOOL_ACTIVITY_IN_CHAT_DEFAULT,
        )
        assertEquals(
            listOf("m1", "t1", "k1"),
            ChatActivityVisibility.visibleItems(items).map { it.id },
        )
        assertEquals(
            listOf("m1"),
            ChatActivityVisibility.visibleItems(items, false)
                .map { it.id },
        )
    }

    @Test
    fun typeLabelsTitlesAndBoxesMatchSiteCard() {
        val group = groups(
            listOf(
                tool(
                    "t1",
                    argumentsSummary = "CUSTOM • glm-4.7-flash",
                ),
                thinking("k1"),
            ),
        ).single()
        val command = group.steps[0]
        assertEquals(ActionHistoryStepType.COMMAND, command.type)
        assertEquals("type: command", command.typeLabel)
        assertEquals(">_" , command.type.icon)
        assertEquals(ActionHistoryStepStatus.DONE, command.status)
        assertEquals(1, command.boxes.size)
        assertEquals(
            ActionHistory.INPUT_LABEL,
            command.boxes.single().label,
        )
        assertEquals(
            ActionHistoryBoxTone.INPUT,
            command.boxes.single().tone,
        )
        assertEquals(
            "CUSTOM • glm-4.7-flash",
            command.boxes.single().body,
        )

        val thought = group.steps[1]
        assertEquals(ActionHistoryStepType.THOUGHT, thought.type)
        assertEquals("type: thought", thought.typeLabel)
        assertEquals(ActionHistory.THINKING_TITLE, thought.title)
        assertEquals(
            ActionHistory.THINKING_LABEL,
            thought.boxes.single().label,
        )
        assertEquals("Plan the reply.", thought.boxes.single().body)
        assertTrue(thought.subtitle.contains("glm-4.7-flash"))
    }

    @Test
    fun clockLabelIsHourMinuteSecond() {
        val step = groups(listOf(tool("t1"))).single().steps.single()
        assertEquals(
            "22:13:20",
            step.clockLabel(TimeZone.getTimeZone("UTC")),
        )
        // No stamps => no invented clock.
        val unstamped = groups(
            listOf(tool("t2", startedAtMs = null, finishedAtMs = null)),
        ).single().steps.single()
        assertEquals("", unstamped.clockLabel(TimeZone.getTimeZone("UTC")))
    }

    @Test
    fun elapsedRunningFinishedAndMissing() {
        val running = groups(
            listOf(
                tool(
                    "t1",
                    status = ChatItem.ToolStatus.RUNNING,
                    finishedAtMs = null,
                ),
            ),
        ).single()
        assertTrue(running.isRunning)
        assertEquals(4_000L, running.elapsedMs(base + 4_000L))
        assertEquals("4s", running.elapsedLabel(base + 4_000L))
        assertNull(running.finishedAtMs)

        val finished = groups(listOf(tool("t1"), thinking("k1"))).single()
        assertFalse(finished.isRunning)
        // Finish stamp wins over a much later "now".
        assertEquals(4_000L, finished.elapsedMs(base + 999_000L))
        assertEquals("4s", finished.elapsedLabel(base + 999_000L))

        val unstamped = groups(
            listOf(tool("t9", startedAtMs = null, finishedAtMs = null)),
        ).single()
        assertNull(unstamped.elapsedMs(base))
        assertEquals("", unstamped.elapsedLabel(base))

        assertEquals("0s", ActionHistory.formatElapsed(0L))
        assertEquals("59s", ActionHistory.formatElapsed(59_000L))
        assertEquals("1m 5s", ActionHistory.formatElapsed(65_000L))
        assertEquals("1h 2m", ActionHistory.formatElapsed(3_720_000L))
    }

    @Test
    fun expandedWhileRunningCollapsedAfterUnlessOverridden() {
        val running = groups(
            listOf(
                tool(
                    "t1",
                    status = ChatItem.ToolStatus.RUNNING,
                    finishedAtMs = null,
                ),
            ),
        ).single()
        assertTrue(ActionHistory.isExpanded(running, override = null))
        assertEquals(
            ActionHistory.HIDE_DETAILS,
            ActionHistory.detailsButtonLabel(expanded = true),
        )
        // User hides it mid-run: the override wins from then on.
        val hidden = ActionHistory.toggledExpanded(running, null)
        assertFalse(hidden)
        assertFalse(ActionHistory.isExpanded(running, hidden))

        val finished = groups(listOf(tool("t1"))).single()
        assertFalse(ActionHistory.isExpanded(finished, override = null))
        assertEquals(
            ActionHistory.SHOW_DETAILS,
            ActionHistory.detailsButtonLabel(expanded = false),
        )
        val shown = ActionHistory.toggledExpanded(finished, null)
        assertTrue(shown)
        assertTrue(ActionHistory.isExpanded(finished, shown))
    }

    @Test
    fun statusMappingAndFailureFlag() {
        val group = groups(
            listOf(
                tool(
                    "t1",
                    status = ChatItem.ToolStatus.FAILED,
                    errorSummary = "boom",
                ),
                tool("t2", cancelled = true),
                tool("t3", status = ChatItem.ToolStatus.INFO),
                thinking("k1", finishedAtMs = null),
            ),
        ).single()
        assertEquals(
            listOf(
                ActionHistoryStepStatus.FAILED,
                ActionHistoryStepStatus.CANCELLED,
                ActionHistoryStepStatus.INFO,
                ActionHistoryStepStatus.RUNNING,
            ),
            group.steps.map { it.status },
        )
        assertTrue(group.hasFailed)
        assertTrue(group.isRunning)
        // Failed tool: error text in an ERROR box, not INPUT.
        val failedBoxes = group.steps[0].boxes
        assertEquals(
            listOf(ActionHistory.ERROR_LABEL),
            failedBoxes.map { it.label },
        )
        assertEquals("boom", failedBoxes.single().body)
    }

    @Test
    fun legacyDetailAndResultBoxes() {
        // Detail alone stands in as INPUT / PARAMETERS (the
        // site's connected-lane line).
        val legacy = groups(
            listOf(tool("t1", detail = "CUSTOM • glm-4.7-flash")),
        ).single().steps.single()
        assertEquals(
            listOf(ActionHistory.INPUT_LABEL),
            legacy.boxes.map { it.label },
        )
        // Arguments + result keep their own labelled boxes.
        val rich = groups(
            listOf(
                tool(
                    "t2",
                    argumentsSummary = "{\"path\":\"src/App.tsx\"}",
                    resultSummary = "wrote 42 lines",
                ),
            ),
        ).single().steps.single()
        assertEquals(
            listOf(ActionHistory.INPUT_LABEL, ActionHistory.RESULT_LABEL),
            rich.boxes.map { it.label },
        )
        // Blank thinking summary invents no box.
        val blankThought = groups(
            listOf(thinking("k1", summary = "")),
        ).single().steps.single()
        assertTrue(blankThought.boxes.isEmpty())
    }

    @Test
    fun detailTextScrubbedAndCapped() {
        val secret = "sk-1234567890abcdef"
        val step = groups(
            listOf(
                tool(
                    "t1",
                    argumentsSummary = "api_key=$secret " +
                        "x".repeat(5_000),
                ),
            ),
        ).single().steps.single()
        val body = step.boxes.single().body
        assertFalse(body.contains(secret))
        assertTrue(body.length <= ActionHistory.MAX_BOX_CHARS + 1)

        val thought = groups(
            listOf(thinking("k1", summary = "y".repeat(9_000))),
        ).single().steps.single()
        assertTrue(
            thought.boxes.single().body.length <=
                ActionHistory.MAX_THINKING_BOX_CHARS + 1,
        )
    }

    @Test
    fun projectUsesInjectedStepMapper() {
        // The adapter caches step mapping per item instance;
        // project must route every activity item through it.
        var mapped = 0
        val rows = ActionHistory.project(
            listOf(tool("t1"), thinking("k1")),
            stepMapper = { item ->
                mapped++
                ActionHistory.stepOf(item)
            },
        )
        assertEquals(2, mapped)
        assertEquals(1, rows.size)
    }

    @Test
    fun renderedStepsCappedAtLatest() {
        val many = (1..75).map { tool("t$it") }
        val group = groups(many).single()
        assertEquals(75, group.stepCount)
        assertEquals("75 steps", group.stepsLabel)
        // Small cap: an expanded card never binds dozens of
        // selectable-text boxes in one go.
        assertEquals(18, ActionHistory.MAX_RENDERED_STEPS)
        assertEquals(
            ActionHistory.MAX_RENDERED_STEPS,
            group.renderedSteps.size,
        )
        assertEquals(57, group.omittedStepCount)
        // Latest steps are the ones painted.
        assertEquals("t:t75", group.renderedSteps.last().id)
        assertEquals("t:t58", group.renderedSteps.first().id)
    }

    private fun message(
        id: String,
        role: ChatItem.Role,
        timestampMs: Long,
    ) = ChatItem.Message(id, role, id, timestampMs = timestampMs)

    private fun stampedTool(id: String, startedAtMs: Long) =
        tool(
            id,
            startedAtMs = startedAtMs,
            finishedAtMs = startedAtMs + 1_000L,
        )

    private fun stampedThinking(id: String, startedAtMs: Long) =
        ChatItem.Thinking(
            id = id,
            summary = "plan $id",
            startedAtMs = startedAtMs,
            finishedAtMs = startedAtMs + 1_000L,
        )

    @Test
    fun tailAppendedActivityInterleavesIntoTurns() {
        // Reload / chat-switch shape: all messages, then every
        // turn's steps + thinking tail-appended (scrambled).
        val submitted = listOf<ChatItem>(
            message("m1", ChatItem.Role.USER, base),
            message("m2", ChatItem.Role.ASSISTANT, base + 10_000L),
            message("m3", ChatItem.Role.USER, base + 20_000L),
            message("m4", ChatItem.Role.ASSISTANT, base + 30_000L),
            stampedTool("t2", base + 22_000L),
            stampedThinking("k1", base + 1_000L),
            stampedTool("t1", base + 2_000L),
            stampedThinking("k2", base + 21_000L),
        )
        val merged = ActionHistory.interleaveByTimestamp(submitted)
        assertEquals(
            listOf("m1", "k1", "t1", "m2", "m3", "k2", "t2", "m4"),
            merged.map { it.id },
        )
        // One card per turn, not one merged card at the bottom.
        val cards = groups(merged)
        assertEquals(2, cards.size)
        assertEquals(
            listOf("k:k1", "t:t1"),
            cards[0].steps.map { it.id },
        )
        assertEquals(
            listOf("k:k2", "t:t2"),
            cards[1].steps.map { it.id },
        )
        // Idempotent on an already-interleaved transcript.
        assertEquals(
            merged.map { it.id },
            ActionHistory.interleaveByTimestamp(merged).map { it.id },
        )
    }

    @Test
    fun interleaveTiesAndUnstampedActivity() {
        // Same-millisecond stamps: thought after the user bubble
        // that started the turn, tool before the assistant reply.
        val tied = ActionHistory.interleaveByTimestamp(
            listOf(
                message("m1", ChatItem.Role.USER, base),
                message("m2", ChatItem.Role.ASSISTANT, base + 5_000L),
                stampedTool("t1", base + 5_000L),
                stampedThinking("k1", base),
            ),
        )
        assertEquals(
            listOf("m1", "k1", "t1", "m2"),
            tied.map { it.id },
        )
        // Unstamped activity keeps its given place; stamped
        // activity still moves to its timestamp.
        val unstamped = tool(
            "t0",
            startedAtMs = null,
            finishedAtMs = null,
        )
        val mixed = ActionHistory.interleaveByTimestamp(
            listOf(
                message("m1", ChatItem.Role.USER, base),
                unstamped,
                message("m2", ChatItem.Role.ASSISTANT, base + 10_000L),
                stampedTool("t1", base + 2_000L),
            ),
        )
        assertEquals(
            listOf("m1", "t0", "t1", "m2"),
            mixed.map { it.id },
        )
    }

    @Test
    fun resolveOverridesCarriesSplitMergeAndFailure() {
        val mergedCard = groups(
            listOf(stampedTool("t1", base), stampedTool("t2", base)),
        )
        val splitCards = groups(
            listOf(
                stampedTool("t1", base),
                message("m1", ChatItem.Role.ASSISTANT, base + 5_000L),
                stampedTool("t2", base + 6_000L),
            ),
        )
        assertEquals(2, splitCards.size)
        // User expanded the merged card; interleave split it and
        // both parts inherit the choice.
        val split = ActionHistory.resolveOverrides(
            mergedCard,
            splitCards,
            mapOf(mergedCard.single().id to true),
        )
        assertEquals(
            mapOf(splitCards[0].id to true, splitCards[1].id to true),
            split,
        )
        // Re-anchor: first step gone, card id changed, choice
        // carries by the surviving step.
        val reanchored = groups(listOf(stampedTool("t2", base)))
        assertEquals(
            mapOf(reanchored.single().id to false),
            ActionHistory.resolveOverrides(
                mergedCard,
                reanchored,
                mapOf(mergedCard.single().id to false),
            ),
        )
        // Failure arriving via submit auto-expands with no user
        // choice, and respects an explicit collapse.
        val failed = groups(
            listOf(
                tool(
                    "tf",
                    status = ChatItem.ToolStatus.FAILED,
                    errorSummary = "boom",
                ),
            ),
        )
        assertEquals(
            mapOf(failed.single().id to true),
            ActionHistory.resolveOverrides(
                emptyList(), failed, emptyMap(),
            ),
        )
        assertEquals(
            mapOf(failed.single().id to false),
            ActionHistory.resolveOverrides(
                failed,
                failed,
                mapOf(failed.single().id to false),
            ),
        )
        // Vanished cards are pruned.
        assertTrue(
            ActionHistory.resolveOverrides(
                mergedCard, emptyList(),
                mapOf(mergedCard.single().id to true),
            ).isEmpty(),
        )
    }

    @Test
    fun preservedThinkingIdIsUnique() {
        assertEquals(
            "working-s1-done-123",
            ActionHistory.preservedThinkingId(
                "working-s1", 123L, setOf("working-s1"),
            ),
        )
        assertEquals(
            "working-s1-done-123-2",
            ActionHistory.preservedThinkingId(
                "working-s1",
                123L,
                setOf("working-s1", "working-s1-done-123"),
            ),
        )
    }

    @Test
    fun duplicateBoxBodiesPaintOnce() {
        // Result == error: one box, labelled ERROR.
        val failed = groups(
            listOf(
                tool(
                    "t1",
                    status = ChatItem.ToolStatus.FAILED,
                    resultSummary = "same text",
                    errorSummary = "same text",
                ),
            ),
        ).single().steps.single()
        assertEquals(
            listOf(ActionHistory.ERROR_LABEL),
            failed.boxes.map { it.label },
        )
        // Input == result: one box, labelled INPUT.
        val echoed = groups(
            listOf(
                tool(
                    "t2",
                    argumentsSummary = "same text",
                    resultSummary = "same text",
                ),
            ),
        ).single().steps.single()
        assertEquals(
            listOf(ActionHistory.INPUT_LABEL),
            echoed.boxes.map { it.label },
        )
        // Thinking summary == error: one box.
        val thought = groups(
            listOf(
                ChatItem.Thinking(
                    id = "k1",
                    summary = "same text",
                    errorSummary = "same text",
                    failed = true,
                    startedAtMs = base,
                    finishedAtMs = base + 1_000L,
                ),
            ),
        ).single().steps.single()
        assertEquals(
            listOf(ActionHistory.THINKING_LABEL),
            thought.boxes.map { it.label },
        )
    }

    @Test
    fun thinkingLabelPreservedAsTitle() {
        // Meaningful label survives as the step title.
        val queued = groups(
            listOf(
                ChatItem.Thinking(
                    id = "k1",
                    label = "Queued…",
                    summary = "",
                    phase = ChatItem.ThinkingPhase.WAITING,
                    startedAtMs = base,
                    finishedAtMs = null,
                ),
            ),
        ).single().steps.single()
        assertEquals("Queued…", queued.title)
        // Generic phase wording keeps the site title, with the
        // phase kept in the subtitle.
        val writing = groups(
            listOf(
                ChatItem.Thinking(
                    id = "k2",
                    label = "Writing…",
                    summary = "draft",
                    modelLabel = "glm-4.7-flash",
                    phase = ChatItem.ThinkingPhase.STREAMING,
                    startedAtMs = base,
                    finishedAtMs = base + 1_000L,
                ),
            ),
        ).single().steps.single()
        assertEquals(ActionHistory.THINKING_TITLE, writing.title)
        assertTrue(writing.subtitle.contains("Writing…"))
        assertTrue(writing.subtitle.contains("glm-4.7-flash"))
    }
}
