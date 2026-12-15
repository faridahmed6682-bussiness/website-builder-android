package com.farid.websitebuilder

import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.TOOL_DETAIL_MAX_CHARS
import com.farid.websitebuilder.core.TOOL_FIELD_MAX_CHARS
import com.farid.websitebuilder.core.TOOL_NAME_MAX_CHARS
import com.farid.websitebuilder.core.ToolCall
import com.farid.websitebuilder.core.ToolCallStatus
import com.farid.websitebuilder.core.toolBroadcastDetail
import com.farid.websitebuilder.ui.ActionHistory
import com.farid.websitebuilder.ui.ChatItem
import com.farid.websitebuilder.ui.shortHeaderStatusLabel
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Slice G (UI action history): the AGENT_EVENT tool broadcast
 * carries capped + redacted detail/toolName/args/result/error so
 * the live card paints INPUT/RESULT/ERROR boxes; status lines
 * feed the thinking summary; header status labels are short;
 * the Bengali toast/attachment placeholder are English; tvStatus
 * is a 48dp target; the working chip ellipsizes; Show/Hide
 * overrides clear on a session switch.
 */
class SliceGActionHistoryUiTest {

    private fun call(
        status: ToolCallStatus = ToolCallStatus.SUCCEEDED,
        argumentsJson: String = """{"path":"src/App.tsx"}""",
        resultJson: String? = Json.stringify(
            mapOf("result" to "wrote 42 lines"),
        ),
        summary: String = "write_file src/App.tsx",
        name: String = "write_file",
    ) = ToolCall(
        id = "call-1",
        name = name,
        argumentsJson = argumentsJson,
        status = status,
        resultJson = resultJson,
        summary = summary,
    )

    @Test
    fun broadcastDetailCarriesAllFieldsUnwrapped() {
        val detail = toolBroadcastDetail(call())
        assertEquals("write_file src/App.tsx", detail.detail)
        assertEquals("write_file", detail.toolName)
        assertEquals("""{"path":"src/App.tsx"}""", detail.arguments)
        // {"result": …} envelope unwrapped to the inner text.
        assertEquals("wrote 42 lines", detail.result)
        assertEquals("", detail.error)
    }

    @Test
    fun broadcastDetailFailedIsErrorNotResult() {
        val detail = toolBroadcastDetail(
            call(
                status = ToolCallStatus.FAILED,
                resultJson = Json.stringify(
                    mapOf("result" to "ERROR: file not found"),
                ),
            ),
        )
        assertEquals("", detail.result)
        assertEquals("ERROR: file not found", detail.error)
        val cancelled = toolBroadcastDetail(
            call(status = ToolCallStatus.CANCELLED),
        )
        assertEquals("", cancelled.result)
        assertEquals("wrote 42 lines", cancelled.error)
    }

    @Test
    fun broadcastDetailEmptyArgsAndNullCallAreBlank() {
        assertEquals(
            "",
            toolBroadcastDetail(call(argumentsJson = "{}")).arguments,
        )
        assertEquals(
            "",
            toolBroadcastDetail(call(argumentsJson = " null ")).arguments,
        )
        assertEquals(
            "",
            toolBroadcastDetail(call(resultJson = null)).result,
        )
        val none = toolBroadcastDetail(null)
        assertTrue(
            none.detail.isEmpty() && none.toolName.isEmpty() &&
                none.arguments.isEmpty() && none.result.isEmpty() &&
                none.error.isEmpty(),
        )
        // Non-envelope result text passes through as-is.
        assertEquals(
            "plain result",
            toolBroadcastDetail(call(resultJson = "plain result")).result,
        )
    }

    @Test
    fun broadcastDetailCappedAndRedacted() {
        val secret = "sk-" + "a1".repeat(20)
        val detail = toolBroadcastDetail(
            call(
                argumentsJson = """{"api_key":"$secret","pad":"""" +
                    "x".repeat(5_000) + "\"}",
                resultJson = Json.stringify(
                    mapOf(
                        "result" to "token $secret " +
                            "y".repeat(5_000),
                    ),
                ),
                summary = "used $secret " + "z".repeat(1_000),
                name = "tool_" + "n".repeat(500),
            ),
        )
        assertFalse(detail.arguments.contains(secret))
        assertFalse(detail.result.contains(secret))
        assertFalse(detail.detail.contains(secret))
        assertTrue(detail.arguments.length <= TOOL_FIELD_MAX_CHARS)
        assertTrue(detail.result.length <= TOOL_FIELD_MAX_CHARS)
        assertTrue(detail.detail.length <= TOOL_DETAIL_MAX_CHARS)
        assertTrue(detail.toolName.length <= TOOL_NAME_MAX_CHARS)
    }

    @Test
    fun broadcastYieldsInputAndResultBoxes() {
        // Exactly the MainActivity receiver mapping: extras ->
        // ToolStep fields -> ActionHistory step boxes.
        val detail = toolBroadcastDetail(call())
        val step = ActionHistory.stepOf(
            ChatItem.ToolStep(
                id = "call-1",
                title = "write_file src/App.tsx",
                detail = detail.detail,
                status = ChatItem.ToolStatus.DONE,
                toolName = detail.toolName,
                argumentsSummary = detail.arguments,
                resultSummary = detail.result,
                errorSummary = detail.error,
            ),
        )
        assertEquals(
            listOf(
                ActionHistory.INPUT_LABEL,
                ActionHistory.RESULT_LABEL,
            ),
            step.boxes.map { it.label },
        )
        assertEquals(
            """{"path":"src/App.tsx"}""",
            step.boxes[0].body,
        )
        assertEquals("wrote 42 lines", step.boxes[1].body)
    }

    @Test
    fun broadcastRunningStepYieldsInputBoxOnly() {
        val detail = toolBroadcastDetail(
            call(status = ToolCallStatus.RUNNING, resultJson = null),
        )
        val step = ActionHistory.stepOf(
            ChatItem.ToolStep(
                id = "call-1",
                title = "write_file src/App.tsx",
                detail = detail.detail,
                status = ChatItem.ToolStatus.RUNNING,
                toolName = detail.toolName,
                argumentsSummary = detail.arguments,
                resultSummary = detail.result,
                errorSummary = detail.error,
            ),
        )
        // Detail == title must not duplicate as a RESULT box.
        assertEquals(
            listOf(ActionHistory.INPUT_LABEL),
            step.boxes.map { it.label },
        )
    }

    @Test
    fun thinkingSummaryDeltaDedupesAndSkipsGeneric() {
        assertEquals(
            "• Opening the browser…",
            ActionHistory.thinkingSummaryDelta(
                "", "Opening the browser…",
            ),
        )
        assertEquals(
            "\n• Provider failed — retrying",
            ActionHistory.thinkingSummaryDelta(
                "• Opening the browser…",
                "Provider failed — retrying",
            ),
        )
        // Same line again (round/retry repeat): no delta.
        assertEquals(
            "",
            ActionHistory.thinkingSummaryDelta(
                "• Opening the browser…\n• Planning",
                "Opening the browser…",
            ),
        )
        assertEquals("", ActionHistory.thinkingSummaryDelta("", ""))
        assertEquals(
            "",
            ActionHistory.thinkingSummaryDelta("", "Working…"),
        )
        assertEquals(
            "",
            ActionHistory.thinkingSummaryDelta("", "Thinking…"),
        )
        // Long lines are capped.
        val delta = ActionHistory.thinkingSummaryDelta(
            "", "w".repeat(500),
        )
        assertTrue(delta.length <= ActionHistory.MAX_TITLE_CHARS + 3)
    }

    @Test
    fun headerStatusLabelsAreShort() {
        assertEquals("Ready", shortHeaderStatusLabel(""))
        assertEquals("Ready", shortHeaderStatusLabel("Ready"))
        assertEquals(
            "Other chat busy",
            shortHeaderStatusLabel("Working in another chat"),
        )
        assertEquals(
            "Queued",
            shortHeaderStatusLabel(
                "Queued — will run when the current job finishes",
            ),
        )
        assertEquals(
            "Waiting to run",
            shortHeaderStatusLabel(
                "The job is waiting — run it from the notification",
            ),
        )
        assertEquals(
            "Failed",
            shortHeaderStatusLabel("Something went wrong"),
        )
        val long = shortHeaderStatusLabel(
            "write_file src/components/VeryLongComponentName.tsx",
        )
        assertTrue(long.length <= 17)
        assertTrue(long.endsWith("…"))
        assertEquals("Working…", shortHeaderStatusLabel("Working…"))
    }

    // ---- wiring (source pins; views need a device) ---------------

    private fun source(relative: String): String {
        var dir: File? = File("").absoluteFile
        repeat(6) {
            val current = dir ?: return@repeat
            for (candidate in listOf(
                File(current, relative),
                File(current, "app/$relative"),
            )) {
                if (candidate.isFile) return candidate.readText()
            }
            dir = current.parentFile
        }
        fail("source not found: $relative")
        error("unreachable")
    }

    @Test
    fun broadcastExtrasWiredSenderAndReceiver() {
        val app = source(
            "src/main/java/com/farid/websitebuilder/core/App.kt",
        )
        for (extra in listOf(
            "EXTRA_DETAIL", "EXTRA_TOOL_NAME", "EXTRA_ARGUMENTS",
            "EXTRA_RESULT", "EXTRA_ERROR",
        )) {
            assertTrue(extra, app.contains("MainActivity.$extra"))
        }
        // Both typed and live-call tool broadcasts carry detail.
        assertTrue(
            app.split("toolBroadcastDetail(call)").size >= 3,
        )
        val main = source(
            "src/main/java/com/farid/websitebuilder/ui/MainActivity.kt",
        )
        for (extra in listOf(
            "EXTRA_TOOL_NAME", "EXTRA_ARGUMENTS",
            "EXTRA_RESULT", "EXTRA_ERROR",
        )) {
            assertTrue(extra, main.contains("getStringExtra($extra)"))
        }
        assertTrue(main.contains("appendWorkingSummary("))
    }

    @Test
    fun toastAndAttachmentPlaceholderAreEnglish() {
        val main = source(
            "src/main/java/com/farid/websitebuilder/ui/MainActivity.kt",
        )
        assertTrue(main.contains("Waiting for permission:"))
        assertTrue(
            main.contains("Please look at the attached file."),
        )
        assertFalse(main.contains("অনুমতির অপেক্ষায়"))
        assertFalse(main.contains("এই সংযুক্ত ফাইলটা দেখুন"))
    }

    @Test
    fun tvStatusIs48dpAndChipEllipsizes() {
        val layout = source("src/main/res/layout/activity_main.xml")
        val tvStatus = layout.substringAfter("@+id/tvStatus")
            .substringBefore("/>")
        assertTrue(tvStatus.contains("android:minHeight=\"48dp\""))
        assertTrue(tvStatus.contains("android:minWidth=\"48dp\""))
        val adapter = source(
            "src/main/java/com/farid/websitebuilder/ui/ChatAdapter.kt",
        )
        val chip = adapter.substringAfter("workingChip = TextView")
            .substringBefore("addView(workingChip)")
        assertTrue(chip.contains("maxLines = 1"))
        assertTrue(chip.contains("ellipsize = TextUtils.TruncateAt.END"))
        assertTrue(adapter.contains("workingChip.maxWidth"))
    }

    @Test
    fun overridesClearOnSessionSwitch() {
        val adapter = source(
            "src/main/java/com/farid/websitebuilder/ui/ChatAdapter.kt",
        )
        assertTrue(adapter.contains("lastSubmittedSessionId"))
        assertTrue(adapter.contains("sessionSwitched"))
        assertTrue(adapter.contains("actionHistoryOverrides.clear()"))
    }
}
