package com.farid.websitebuilder

import com.farid.websitebuilder.bg.BuildProgressClassifier
import com.farid.websitebuilder.chat.BuildCheckpoint
import com.farid.websitebuilder.chat.BuildEventType
import com.farid.websitebuilder.chat.BuildPhase
import com.farid.websitebuilder.chat.ChatSyncCodec
import com.farid.websitebuilder.chat.CheckpointToolCall
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.ToolCall
import com.farid.websitebuilder.core.ToolCallStatus
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Build checkpoint resume + stream-end recovery: per-chat plan /
 * files / tool calls / phase persist across process death, resume
 * is counted and logged, a repeated Error never stacks, and skill
 * load / omo / preview / checkpoint events land in the log.
 */
class BuildCheckpointTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun store(): SessionStore = SessionStore(File(tmp.root, "chat"))

    private fun tool(
        id: String,
        name: String,
        args: String = "{}",
        status: ToolCallStatus = ToolCallStatus.SUCCEEDED,
    ) = ToolCall(
        id = id, name = name, argumentsJson = args, status = status,
        summary = name,
    )

    private fun assistant(
        id: String,
        sessionId: String,
        content: String,
        tools: List<ToolCall> = emptyList(),
        isError: Boolean = false,
    ) = ChatMessage(
        id = id, sessionId = sessionId, role = MessageRole.ASSISTANT,
        content = content, toolCalls = tools, isError = isError,
    )

    @Test
    fun `checkpoint persists plan files tools phase per chat across instances`() {
        val store = store()
        val a = store.createSession(title = "Shop")
        val b = store.createSession(title = "Other")
        store.saveBuildCheckpoint(
            BuildCheckpoint(
                sessionId = a.id, turnId = "job-1",
                phase = BuildPhase.BUILDING,
                plan = "1. index.html 2. style.css",
                filesWritten = listOf("index.html", "index.html", "style.css"),
                toolCalls = listOf(
                    CheckpointToolCall("c1", "write_file", "SUCCEEDED", "write_file index.html"),
                ),
                skillsLoaded = listOf("frontend-design"),
                previewFile = "index.html",
            ),
        )
        // Fresh instance = app restart / kill recovery.
        val reopened = store()
        val cp = reopened.buildCheckpoint(a.id)
        assertNotNull(cp)
        assertEquals("job-1", cp!!.turnId)
        assertEquals(BuildPhase.BUILDING, cp.phase)
        assertTrue(cp.plan.contains("style.css"))
        assertEquals(listOf("index.html", "style.css"), cp.filesWritten)
        assertEquals(listOf("frontend-design"), cp.skillsLoaded)
        assertEquals("index.html", cp.previewFile)
        assertEquals(1, cp.toolCalls.size)
        // Per-chat isolation.
        assertNull(reopened.buildCheckpoint(b.id))
        assertTrue(
            reopened.buildEvents(a.id).any {
                it.type == BuildEventType.CHECKPOINT_SAVED
            },
        )
        val prompt = cp.resumePrompt()
        assertTrue(prompt.contains("do not restart"))
        assertTrue(prompt.contains("index.html"))
        assertTrue(prompt.contains("frontend-design"))
    }

    @Test
    fun `appended turn auto-captures checkpoint and skill omo preview events`() {
        val store = store()
        val session = store.createSession(title = "Shop")
        store.appendMessage(
            assistant(
                "assistant-job-2", session.id,
                "Plan: build the shop page",
                tools = listOf(
                    tool("c1", "list_files", """{"path":"."}"""),
                    tool(
                        "c2", "read_skill",
                        """{"name":"frontend-design"}""",
                    ),
                    tool("c3", "delegate_slices", """{"slices":[]}"""),
                    tool(
                        "c4", "write_file",
                        """{"path":"index.html","content":"<html>secret-body</html>"}""",
                    ),
                ),
            ),
        )
        val cp = store.buildCheckpoint(session.id)
        assertNotNull(cp)
        assertEquals("job-2", cp!!.turnId)
        assertEquals(listOf("index.html"), cp.filesWritten)
        assertEquals(listOf("frontend-design"), cp.skillsLoaded)
        assertEquals("index.html", cp.previewFile)
        assertEquals(4, cp.toolCalls.size)
        // Tool arguments (file bodies) never persist in the checkpoint.
        val raw = File(tmp.root, "chat").listFiles()
            ?.filter { it.name.startsWith("build-") }
            ?.joinToString("") { it.readText() } ?: ""
        assertFalse(raw.contains("secret-body"))
        val types = store.buildEvents(session.id).map { it.type }
        assertTrue(BuildEventType.SKILL_LOAD in types)
        assertTrue(BuildEventType.OMO in types)
        assertTrue(BuildEventType.PREVIEW in types)
        assertTrue(BuildEventType.FILE_WRITTEN in types)
        assertTrue(BuildEventType.CHECKPOINT_SAVED in types)
    }

    @Test
    fun `stream eof error is resumable and duplicate error is suppressed`() {
        val store = store()
        val session = store.createSession(title = "Shop")
        val tools = listOf(
            tool("c1", "list_files", """{"path":"."}"""),
            tool("c2", "read_skill", """{"name":"frontend-design"}"""),
        )
        store.appendMessage(
            assistant(
                "assistant-job-3", session.id,
                "Plan: truncated mid-way…", tools, isError = true,
            ),
        )
        store.markBuildInterrupted(
            session.id, "job-3", streamEof = true,
            errorMessage = "stream ended unexpectedly (EOF)",
        )
        var cp = store.buildCheckpoint(session.id)
        assertNotNull(cp)
        assertEquals(BuildPhase.STREAM_EOF, cp!!.phase)
        assertTrue(cp.isResumable)

        // Resume re-persists the same failed turn under a new id:
        // no second identical Error bubble.
        val returned = store.appendMessage(
            assistant(
                "assistant-job-3-retry", session.id,
                "Error: Plan: truncated mid-way…", tools, isError = true,
            ),
        )
        assertEquals("assistant-job-3", returned.id)
        assertEquals(1, store.messages(session.id).size)
        assertTrue(
            store.buildEvents(session.id).any {
                it.type == BuildEventType.ERROR_DUPLICATE_SUPPRESSED
            },
        )
        assertTrue(
            store.buildEvents(session.id).any {
                it.type == BuildEventType.STREAM_EOF
            },
        )

        // Begin resume: counted, logged, still resumable if killed.
        cp = store.beginBuildResume(session.id, "job-3")
        assertNotNull(cp)
        assertEquals(1, cp!!.resumeCount)
        assertEquals(BuildPhase.RESUMING, cp.phase)
        assertTrue(cp.isResumable)
        assertTrue(
            store.buildEvents(session.id).any {
                it.type == BuildEventType.CHECKPOINT_RESUME
            },
        )
        // A different turn cannot claim this checkpoint.
        assertNull(store.beginBuildResume(session.id, "job-other"))

        // After a user message, the same error is a new legitimate one.
        store.appendMessage(
            ChatMessage(
                id = "user-1", sessionId = session.id,
                role = MessageRole.USER, content = "again",
            ),
        )
        store.appendMessage(
            assistant(
                "assistant-job-4", session.id,
                "Plan: truncated mid-way…", tools, isError = true,
            ),
        )
        assertEquals(3, store.messages(session.id).size)
    }

    @Test
    fun `progress notes refine checkpoint mid-turn and dedupe events`() {
        val store = store()
        val session = store.createSession(title = "Shop")
        store.noteBuildProgress(
            session.id, "job-5", BuildEventType.SKILL_LOAD, "frontend-design",
        )
        store.noteBuildProgress(
            session.id, "job-5", BuildEventType.OMO, "",
        )
        store.noteBuildProgress(
            session.id, "job-5", BuildEventType.FILE_WRITTEN, "index.html",
        )
        store.noteBuildProgress(
            session.id, "job-5", BuildEventType.PREVIEW, "index.html",
        )
        // Started+finished repeat records once.
        store.noteBuildProgress(
            session.id, "job-5", BuildEventType.PREVIEW, "index.html",
        )
        val cp = store().buildCheckpoint(session.id)
        assertNotNull(cp)
        assertEquals(BuildPhase.PREVIEW, cp!!.phase)
        assertEquals(listOf("index.html"), cp.filesWritten)
        assertEquals(listOf("frontend-design"), cp.skillsLoaded)
        val events = store.buildEvents(session.id)
        assertEquals(
            1, events.count { it.type == BuildEventType.PREVIEW },
        )
        assertTrue(events.any { it.type == BuildEventType.SKILL_LOAD })
        assertTrue(events.any { it.type == BuildEventType.OMO })

        store.completeBuild(session.id, "job-5")
        assertEquals(
            BuildPhase.DONE, store.buildCheckpoint(session.id)?.phase,
        )
        assertFalse(store.buildCheckpoint(session.id)!!.isResumable)
        assertNull(store.beginBuildResume(session.id, "job-5"))
        // Clean-finish clear keeps the event log.
        store.clearBuildCheckpoint(session.id)
        assertNull(store.buildCheckpoint(session.id))
        assertTrue(store.buildEvents(session.id).isNotEmpty())
    }

    @Test
    fun `delete removes checkpoint and tombstone blocks recreation`() {
        val store = store()
        val session = store.createSession(title = "Shop")
        store.saveBuildCheckpoint(
            BuildCheckpoint(
                sessionId = session.id, turnId = "job-6",
                phase = BuildPhase.INTERRUPTED, plan = "secret plan",
            ),
        )
        assertNotNull(store.buildCheckpoint(session.id))
        store.deleteSession(session.id)
        assertNull(store.buildCheckpoint(session.id))
        assertTrue(store.buildEvents(session.id).isEmpty())
        val raw = File(tmp.root, "chat").listFiles()
            ?.joinToString("") { if (it.isFile) it.readText() else "" }
            ?: ""
        assertFalse(raw.contains("secret plan"))
        // Late progress for the deleted chat cannot resurrect it.
        assertNull(
            store.noteBuildProgress(
                session.id, "job-6", BuildEventType.PREVIEW, "index.html",
            ),
        )
        assertNull(store.buildCheckpoint(session.id))
    }

    @Test
    fun `corrupt build file fails soft instead of blocking the chat`() {
        val store = store()
        val session = store.createSession(title = "Shop")
        store.saveBuildCheckpoint(
            BuildCheckpoint(
                sessionId = session.id, turnId = "job-7",
                phase = BuildPhase.BUILDING, plan = "plan",
            ),
        )
        val buildFiles = File(tmp.root, "chat").listFiles()
            ?.filter { it.name.startsWith("build-") && it.name.endsWith(".json") }
            ?: emptyList()
        assertTrue(buildFiles.isNotEmpty())
        buildFiles.forEach { it.writeText("{not json") }
        // No throw; checkpoint reads empty or restored, chat still works.
        store.buildCheckpoint(session.id)
        store.appendMessage(
            ChatMessage(
                id = "user-1", sessionId = session.id,
                role = MessageRole.USER, content = "hi",
            ),
        )
        assertEquals(1, store.messages(session.id).size)
    }

    @Test
    fun `chat sync codec round trips and caps build checkpoint`() {
        val cp = BuildCheckpoint(
            sessionId = "chat-1", turnId = "job-8",
            phase = BuildPhase.STREAM_EOF,
            plan = "x".repeat(50_000),
            filesWritten = listOf("index.html"),
            toolCalls = (1..400).map {
                CheckpointToolCall("c$it", "write_file", "SUCCEEDED", "s".repeat(200))
            },
            skillsLoaded = listOf("frontend-design"),
            previewFile = "index.html",
            resumeCount = 2,
            updatedAtMs = System.currentTimeMillis(),
        )
        val json = ChatSyncCodec.encodeBuildCheckpointCapped(cp)
        assertTrue(json.toByteArray(Charsets.UTF_8).size <= 64_000)
        val decoded = ChatSyncCodec.decodeBuildCheckpoint(json, "chat-1")
        assertNotNull(decoded)
        assertEquals(BuildPhase.STREAM_EOF, decoded!!.phase)
        assertEquals(listOf("index.html"), decoded.filesWritten)
        assertEquals(2, decoded.resumeCount)
        assertTrue(decoded.plan.length <= BuildCheckpoint.MAX_PLAN_CHARS)
        // Foreign chat / garbage never decode.
        assertNull(ChatSyncCodec.decodeBuildCheckpoint(json, "chat-2"))
        assertNull(ChatSyncCodec.decodeBuildCheckpoint("{nope", "chat-1"))
        assertNull(ChatSyncCodec.decodeBuildCheckpoint("", "chat-1"))
    }

    @Test
    fun `progress classifier maps skill omo preview and stream eof`() {
        assertEquals(
            BuildEventType.SKILL_LOAD,
            BuildProgressClassifier.classify("read_skill").single().type,
        )
        assertEquals(
            BuildEventType.OMO,
            BuildProgressClassifier.classify("delegate_slices").single().type,
        )
        val write = BuildProgressClassifier.classify("write_file index.html")
        assertEquals(
            listOf(BuildEventType.FILE_WRITTEN, BuildEventType.PREVIEW),
            write.map { it.type },
        )
        assertEquals(
            BuildEventType.PREVIEW,
            BuildProgressClassifier.classify("Preview ready").single().type,
        )
        assertTrue(BuildProgressClassifier.classify("Thinking…").isEmpty())
        assertTrue(
            BuildProgressClassifier.isStreamEndFailure(
                "unexpected end of stream (EOF)",
            ),
        )
        assertTrue(
            BuildProgressClassifier.isStreamEndFailure(
                "connection reset by peer",
            ),
        )
        assertFalse(
            BuildProgressClassifier.isStreamEndFailure(
                "model refused the request",
            ),
        )
    }
}
