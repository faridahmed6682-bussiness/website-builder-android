package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ChatUiState
import com.farid.websitebuilder.chat.ChatWorkspaceSnapshot
import com.farid.websitebuilder.chat.ChatWorkspaceStore
import com.farid.websitebuilder.chat.MigrationResult
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.chat.TurnCheckpoint
import com.farid.websitebuilder.chat.WorkspaceActivityEntry
import com.farid.websitebuilder.chat.WorkspaceSubagent
import com.farid.websitebuilder.chat.WorkspaceTurnState
import com.farid.websitebuilder.core.AgentMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Per-chat workspace isolation + durable restore: two chats must never
 * share files, draft/mode/scroll/preview, activity, subagents, memory
 * or checkpoints; state must survive a fresh store instance (process
 * restart) and stale `running` state must land as `interrupted`.
 * Pure java.io subjects, plain JVM tests.
 */
class ChatWorkspaceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun store(): ChatWorkspaceStore = ChatWorkspaceStore(
        File(tmp.root, "projects"),
        File(tmp.root, "chat-workspaces"),
    )

    @Test
    fun `chats are fully isolated and survive a restart`() {
        val a = "11111111-1111-1111-1111-111111111111"
        val b = "local-22222222-2222-2222-2222-222222222222"
        val store = store()
        val wa = store.ensureWorkspace(a)
        val wb = store.ensureWorkspace(b)
        assertTrue(wa.projectDir != wb.projectDir)
        assertTrue(wa.metaDir != wb.metaDir)

        wa.files.write("index.html", "<h1>A</h1>")
        wb.files.write("index.html", "<h1>B</h1>")
        wa.saveUiState(
            ChatUiState(
                draft = "draft A", mode = AgentMode.IMAGE, scrollIndex = 7,
                scrollOffsetPx = 42, previewFile = "index.html",
                selectedTab = "preview", previewDevice = "desktop",
            ),
        )
        wb.patchUiState(draft = "draft B", mode = AgentMode.SEARCH, scrollIndex = 1)
        wa.saveActivity(
            listOf(
                WorkspaceActivityEntry(
                    id = "s1", sessionId = a, title = "A slice",
                    status = WorkspaceActivityEntry.STATUS_DONE,
                ),
            ),
        )
        wa.saveSubagents(
            listOf(WorkspaceSubagent(id = "s1", sessionId = a, role = "coder")),
        )
        wa.addMemoryNote("A prefers green", pinned = true)
        wb.addMemoryNote("B prefers blue")
        wa.saveCheckpoint(
            TurnCheckpoint(a, "turn-1", 3, "interrupted", 100L, "partial A"),
        )
        store.saveActiveSessionId(b)

        // Fresh instance over the same folders = app/process restart.
        val reopened = store()
        assertEquals(b, reopened.activeSessionId())
        // ProjectFiles.read returns a header line, then "<n>\t<text>"
        // per line (model-facing paging format) — not the raw file.
        assertEquals(
            "1\t<h1>A</h1>",
            reopened.ensureWorkspace(a).files.read("index.html")
                .lineSequence().drop(1).first(),
        )
        assertEquals(
            "1\t<h1>B</h1>",
            reopened.ensureWorkspace(b).files.read("index.html")
                .lineSequence().drop(1).first(),
        )
        assertEquals("draft A", reopened.uiState(a).draft)
        assertEquals(AgentMode.IMAGE, reopened.uiState(a).mode)
        assertEquals(7, reopened.uiState(a).scrollIndex)
        assertEquals("desktop", reopened.uiState(a).previewDevice)
        assertEquals("draft B", reopened.uiState(b).draft)
        assertEquals(AgentMode.SEARCH, reopened.uiState(b).mode)
        assertEquals(1, reopened.activity(a).size)
        assertTrue(reopened.activity(b).isEmpty())
        assertEquals(1, reopened.subagents(a).size)
        assertTrue(reopened.subagents(b).isEmpty())
        assertTrue(reopened.memoryContext(a).contains("green"))
        assertFalse(reopened.memoryContext(a).contains("blue"))
        assertEquals("partial A", reopened.checkpoint(a)?.partialTextTail)
        assertNull(reopened.checkpoint(b))
    }

    @Test
    fun `unsafe ids cannot collide or escape`() {
        // Old lossy sanitisation mapped both of these to "a_b".
        assertTrue(ChatWorkspaceStore.stemFor("a/b") != ChatWorkspaceStore.stemFor("a_b"))
        assertTrue(ChatWorkspaceStore.stemFor("../x").contains("..").not())
        assertTrue(ChatWorkspaceStore.stemFor("current") != "current")
        val store = store()
        val ws = store.ensureWorkspace("../../etc")
        assertTrue(ws.projectDir.path.startsWith(File(tmp.root, "projects").canonicalPath))
        assertTrue(ws.metaDir.path.startsWith(File(tmp.root, "chat-workspaces").canonicalPath))
        // Preview file can never point into another chat / outside.
        assertEquals(
            "index.html",
            store.patchUiState("../../etc", previewFile = "../other/index.html")
                .previewFile,
        )
    }

    @Test
    fun `foreign rows are dropped, foreign checkpoint refused`() {
        val store = store()
        val a = store.ensureWorkspace("chat-a")
        store.ensureWorkspace("chat-b")
        store.saveActivity(
            "chat-a",
            listOf(
                WorkspaceActivityEntry(id = "x", sessionId = "chat-b", title = "B row"),
                WorkspaceActivityEntry(id = "y", sessionId = "chat-a", title = "A row"),
            ),
        )
        assertEquals(listOf("A row"), store.activity("chat-a").map { it.title })
        try {
            a.saveCheckpoint(TurnCheckpoint("chat-b", "t", 0, "running", 1L, ""))
            fail("foreign checkpoint must be refused")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `launch restore interrupts stale running state and resets isRunning`() {
        val store = store()
        val sessions = SessionStore(File(tmp.root, "chat"))
        val session = sessions.createSession(title = "A")
        val ws = store.ensureWorkspace(session.id)
        ws.markTurnRunning("turn-9")
        ws.saveActivity(
            listOf(
                WorkspaceActivityEntry(
                    id = "s1", sessionId = session.id, title = "slice",
                    status = WorkspaceActivityEntry.STATUS_RUNNING,
                ),
            ),
        )
        ws.saveSubagents(
            listOf(
                WorkspaceSubagent(
                    id = "s1", sessionId = session.id,
                    status = WorkspaceActivityEntry.STATUS_RUNNING,
                ),
            ),
        )
        sessions.setRunning(session.id, true)
        store.saveActiveSessionId(session.id)

        val restore = store().restoreOnLaunch(sessions)
        assertEquals(session.id, restore.activeSessionId)
        assertEquals(listOf(session.id), restore.resetRunningSessionIds)
        assertEquals(1, restore.interrupted.size)
        assertEquals("turn-9", restore.interrupted.single().checkpoint?.turnId)
        assertFalse(sessions.getSession(session.id)!!.isRunning)
        val reopened = store()
        assertEquals(WorkspaceTurnState.INTERRUPTED, reopened.turnState(session.id))
        assertEquals(
            WorkspaceActivityEntry.STATUS_INTERRUPTED,
            reopened.activity(session.id).single().status,
        )
        assertEquals(
            WorkspaceActivityEntry.STATUS_INTERRUPTED,
            reopened.subagents(session.id).single().status,
        )
        // Second launch: nothing left running, no duplicate interrupt.
        assertTrue(store().restoreOnLaunch(sessions).interrupted.isEmpty())
    }

    @Test
    fun `live sessions are left alone on launch restore`() {
        val store = store()
        val ws = store.ensureWorkspace("chat-live")
        ws.markTurnRunning("turn-live")
        val restore = store.restoreOnLaunch(liveSessionIds = setOf("chat-live"))
        assertTrue(restore.interrupted.isEmpty())
        assertEquals(WorkspaceTurnState.RUNNING, store.turnState("chat-live"))
    }

    @Test
    fun `snapshot round-trips through plain map and json`() {
        val store = store()
        val ws = store.ensureWorkspace("chat-snap")
        ws.files.write("index.html", "<p>hi</p>")
        ws.patchUiState(draft = "hello", mode = AgentMode.GENERAL, scrollIndex = 3)
        ws.addMemoryNote("remember this", pinned = true)
        ws.markTurnRunning("turn-1")

        val snapshot = ws.snapshot()
        assertEquals(1, snapshot.files.size)
        assertEquals("index.html", snapshot.files.single().path)
        assertEquals(64, snapshot.files.single().sha256.length)

        val fromMap = ChatWorkspaceSnapshot.fromMap(snapshot.toMap())!!
        val fromJson = ChatWorkspaceSnapshot.fromJson(snapshot.toJson())!!
        assertEquals("hello", fromMap.ui.draft)
        assertEquals(AgentMode.GENERAL, fromJson.ui.mode)
        assertEquals("remember this", fromJson.memoryNotes.single().text)

        // Applying into a fresh store restores state; running -> interrupted.
        val other = ChatWorkspaceStore(
            File(tmp.root, "p2"), File(tmp.root, "w2"),
        )
        val applied = other.applySnapshot(fromJson)
        assertEquals(WorkspaceTurnState.INTERRUPTED, applied.turnState)
        assertEquals("hello", other.uiState("chat-snap").draft)
        assertTrue(other.memoryContext("chat-snap").contains("remember this"))
    }

    @Test
    fun `legacy shared project migrates once to one chat only`() {
        val legacy = File(tmp.root, "projects/current")
        legacy.mkdirs()
        File(legacy, "index.html").writeText("<h1>old</h1>")
        val store = store()
        val first = store.migrateLegacySharedProject("chat-first")
        assertEquals(MigrationResult.MIGRATED, first.result)
        assertEquals(1, first.filesCopied)
        assertTrue(
            store.ensureWorkspace("chat-first").files.exists("index.html"),
        )
        val second = store.migrateLegacySharedProject("chat-second")
        assertEquals(MigrationResult.ALREADY_CLAIMED, second.result)
        assertEquals("chat-first", second.claimedBySessionId)
        assertFalse(store.ensureWorkspace("chat-second").files.exists("index.html"))
        // Original left in place; nothing deleted during migration.
        assertTrue(File(legacy, "index.html").isFile)
    }

    @Test
    fun `corrupt state file is quarantined, chat still opens`() {
        val store = store()
        val ws = store.ensureWorkspace("chat-corrupt")
        ws.patchUiState(draft = "keep?")
        File(ws.metaDir, "state.json").writeText("{not json")
        assertEquals("", store().uiState("chat-corrupt").draft)
        assertTrue(
            ws.metaDir.listFiles()!!.any { it.name.startsWith("state.json.corrupt-") },
        )
        // And the chat is writable again afterwards.
        store().patchUiState("chat-corrupt", draft = "back")
        assertEquals("back", store().uiState("chat-corrupt").draft)
    }

    @Test
    fun `delete removes only that chat`() {
        val store = store()
        val a = store.ensureWorkspace("chat-del-a")
        val b = store.ensureWorkspace("chat-del-b")
        a.files.write("index.html", "A")
        b.files.write("index.html", "B")
        store.saveActiveSessionId("chat-del-a")
        assertTrue(store.deleteWorkspace("chat-del-a"))
        assertFalse(a.projectDir.exists())
        assertFalse(a.metaDir.exists())
        assertNull(store.activeSessionId())
        assertTrue(b.files.exists("index.html"))
    }
}
