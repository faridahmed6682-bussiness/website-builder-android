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
import java.nio.file.Files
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
        // Pass 5 M5: state.json has a committed .bak; the draft
        // restores instead of reading empty.
        assertEquals("keep?", store().uiState("chat-corrupt").draft)
        assertTrue(
            ws.metaDir.listFiles()!!.any { it.name.startsWith("state.json.corrupt-") },
        )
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

    @Test
    fun `deleted workspace stays deleted against late writes`() {
        val store = store()
        val ws = store.ensureWorkspace("chat-gone")
        ws.files.write("index.html", "A")
        ws.patchUiState(draft = "draft")
        assertTrue(store.deleteWorkspace("chat-gone"))
        assertTrue(store.isDeleted("chat-gone"))
        // Late async writes drop instead of recreating folders.
        store.patchUiState("chat-gone", draft = "late draft")
        store.saveActivity(
            "chat-gone",
            listOf(
                WorkspaceActivityEntry(
                    id = "s1", sessionId = "chat-gone", title = "late",
                ),
            ),
        )
        store.saveCheckpoint(
            TurnCheckpoint("chat-gone", "t", 1, "running", 10L, "late"),
        )
        store.addMemoryNote("chat-gone", "late note")
        assertFalse(ws.metaDir.exists())
        assertFalse(ws.projectDir.exists())
        // Explicit access refuses; the held handle cannot recreate.
        try {
            store.ensureWorkspace("chat-gone")
            fail("deleted workspace must not be recreated")
        } catch (expected: IllegalStateException) {
            // expected
        }
        try {
            ws.files
            fail("deleted workspace files must refuse")
        } catch (expected: IllegalStateException) {
            // expected
        }
        assertFalse(ws.projectDir.exists())
        // Explicit revive (newer cloud copy) brings it back empty.
        val revived = store.ensureWorkspace("chat-gone", reviveDeleted = true)
        assertTrue(revived.metaDir.exists())
        assertEquals("", store.uiState("chat-gone").draft)
    }

    @Test
    fun `stale snapshot does not overwrite newer local state`() {
        val store = store()
        val ws = store.ensureWorkspace("chat-fresh")
        ws.patchUiState(draft = "newer local draft")
        val stale = ws.snapshot(includeFileManifest = false).copy(
            updatedAtMs = 1L,
            ui = ChatUiState(draft = "old cloud draft", updatedAtMs = 1L),
        )
        store.applySnapshot(stale)
        assertEquals("newer local draft", store.uiState("chat-fresh").draft)
    }

    @Test
    fun `blank marker is claimed and draft truncation is flagged`() {
        val store = store()
        val ws = store.ensureWorkspace("chat-marker")
        File(ws.metaDir, "workspace.json").writeText(
            "{\"sessionId\":\"\",\"createdAtMs\":123}",
        )
        store.ensureWorkspace("chat-marker")
        assertEquals(
            listOf("chat-marker"),
            store.knownSessionIds().filter { it == "chat-marker" },
        )
        val ui = store.patchUiState(
            "chat-marker",
            draft = "x".repeat(ChatWorkspaceStore.MAX_DRAFT_CHARS + 10),
        )
        assertTrue(ui.draftTruncated)
        assertEquals(ChatWorkspaceStore.MAX_DRAFT_CHARS, ui.draft.length)
        assertTrue(store().uiState("chat-marker").draftTruncated)
        val cleared = store.patchUiState("chat-marker", draft = "short")
        assertFalse(cleared.draftTruncated)
    }

    @Test
    fun `symlinked stem never touches sibling chat`() {
        val store = store()
        val b = store.ensureWorkspace("chat-sym-b")
        b.files.write("index.html", "B")
        b.patchUiState(draft = "b draft")
        // chat-sym-a stems are symlinks to B's folders.
        val projects = File(tmp.root, "projects")
        val metas = File(tmp.root, "chat-workspaces")
        Files.createSymbolicLink(
            File(projects, "chat-sym-a").toPath(), b.projectDir.toPath(),
        )
        Files.createSymbolicLink(
            File(metas, "chat-sym-a").toPath(), b.metaDir.toPath(),
        )
        // Delete A: only the links go, B is untouched.
        assertTrue(store.deleteWorkspace("chat-sym-a"))
        assertTrue(b.files.exists("index.html"))
        assertEquals("b draft", store.uiState("chat-sym-b").draft)
        // Ensure A after revive: fresh real folders, not B's.
        val a = store.ensureWorkspace("chat-sym-a", reviveDeleted = true)
        assertFalse(Files.isSymbolicLink(a.projectDir.toPath()))
        assertFalse(a.files.exists("index.html"))
        assertTrue(b.files.exists("index.html"))
    }

    @Test
    fun `deleted and foreign workspace reads are empty`() {
        val store = store()
        val ws = store.ensureWorkspace("chat-reads")
        ws.patchUiState(draft = "secret draft")
        store.addMemoryNote("chat-reads", "note")
        store.stampOwner("chat-reads", "hash-a")
        // Foreign account reads nothing.
        assertEquals("", store.uiState("chat-reads", "hash-b").draft)
        assertTrue(store.memoryNotes("chat-reads", "hash-b").isEmpty())
        assertEquals(
            "secret draft", store.uiState("chat-reads", "hash-a").draft,
        )
        store.saveActiveSessionId("chat-reads")
        assertTrue(store.deleteWorkspace("chat-reads", deletedAtMs = 777L))
        // Retry never re-stamps; reads stay empty; not reopen target.
        store.deleteWorkspace("chat-reads")
        assertEquals(777L, store.deletedAtMs("chat-reads"))
        assertEquals("", store.uiState("chat-reads").draft)
        assertTrue(store.memoryNotes("chat-reads").isEmpty())
        assertNull(store.checkpoint("chat-reads"))
        assertNull(store.activeSessionId())
        store.saveActiveSessionId("chat-reads")
        assertNull(store.activeSessionId())
        assertEquals(
            "", store.patchUiState("chat-reads", draft = "x").draft,
        )
    }

    @Test
    fun `corrupt deleted-workspaces restores from backup`() {
        val store = store()
        store.ensureWorkspace("chat-corrupt-del")
        store.deleteWorkspace("chat-corrupt-del", deletedAtMs = 4242L)
        File(tmp.root, "chat-workspaces/deleted-workspaces.json")
            .writeText("{torn")
        assertEquals(4242L, store().deletedAtMs("chat-corrupt-del"))
        assertTrue(store().isDeleted("chat-corrupt-del"))
    }

    @Test
    fun `draft is capped by utf8 bytes`() {
        val store = store()
        store.ensureWorkspace("chat-draft-bytes")
        // Bengali: 3 bytes/char; 50k chars would be 150 KB.
        val ui = store.patchUiState(
            "chat-draft-bytes", draft = "ক".repeat(50_000),
        )
        assertTrue(ui.draftTruncated)
        assertTrue(
            ui.draft.toByteArray(Charsets.UTF_8).size <=
                ChatWorkspaceStore.MAX_DRAFT_BYTES,
        )
    }

    @Test
    fun `snapshot apply preserves stamp and refuses equal or zero`() {
        val store = store()
        val ws = store.ensureWorkspace("chat-snap-stamp")
        ws.patchUiState(draft = "local")
        val local = ws.snapshot(includeFileManifest = false)
        // Equal stamp, different content: local wins.
        store.applySnapshot(
            local.copy(ui = ChatUiState(draft = "other")),
        )
        assertEquals("local", store.uiState("chat-snap-stamp").draft)
        // Stamp-0 legacy over non-empty local: refused.
        store.applySnapshot(
            local.copy(
                updatedAtMs = 0L, ui = ChatUiState(draft = "legacy"),
            ),
        )
        assertEquals("local", store.uiState("chat-snap-stamp").draft)
        // Newer snapshot applies at ITS stamp, not now.
        val newer = local.copy(
            updatedAtMs = local.updatedAtMs + 10_000L,
            ui = ChatUiState(
                draft = "cloud",
                updatedAtMs = local.updatedAtMs + 10_000L,
            ),
        )
        val applied = store.applySnapshot(newer)
        assertEquals("cloud", store.uiState("chat-snap-stamp").draft)
        // Future stamps clamp to now (pass 5 H5), never now+skew.
        assertTrue(applied.updatedAtMs <= System.currentTimeMillis())
        assertTrue(applied.updatedAtMs >= local.updatedAtMs)
        // A past stamp on an empty chat is preserved exactly.
        store.ensureWorkspace("chat-snap-past")
        val past = store.applySnapshot(
            ChatWorkspaceSnapshot(
                sessionId = "chat-snap-past", updatedAtMs = 123_456L,
                ui = ChatUiState(draft = "old cloud", updatedAtMs = 123_456L),
            ),
        )
        assertEquals(123_456L, past.updatedAtMs)
    }

    @Test
    fun `legacy adoption refuses another chats project and secrets`() {
        val store = store()
        // Chat a_b exists with a project; chat a/b must not adopt it.
        val other = store.ensureWorkspace("a_b")
        other.files.write("index.html", "other")
        File(other.projectDir, ".env").writeText("KEY=secret")
        val mine = store.ensureWorkspace("a/b")
        assertFalse(mine.files.exists("index.html"))
        assertFalse(File(mine.projectDir, ".env").exists())
        assertTrue(other.files.exists("index.html"))
    }

    @Test
    fun `clearDraftsForOwner only clears that account`() {
        val store = store()
        val a = store.ensureWorkspace("chat-draft-a")
        val b = store.ensureWorkspace("chat-draft-b")
        a.patchUiState(draft = "a draft")
        b.patchUiState(draft = "b draft")
        store.stampOwner("chat-draft-a", "hash-a")
        store.stampOwner("chat-draft-b", "hash-b")
        store.clearDraftsForOwner("hash-a")
        assertEquals("", store.uiState("chat-draft-a").draft)
        assertEquals("b draft", store.uiState("chat-draft-b").draft)
    }

    @Test
    fun `pinned notes survive eviction`() {
        val store = store()
        store.ensureWorkspace("chat-notes")
        store.addMemoryNote("chat-notes", "pinned keeper", pinned = true)
        repeat(ChatWorkspaceStore.MAX_MEMORY_NOTES + 20) { i ->
            store.addMemoryNote("chat-notes", "note $i")
        }
        val notes = store.memoryNotes("chat-notes")
        assertTrue(notes.size <= ChatWorkspaceStore.MAX_MEMORY_NOTES)
        assertTrue(notes.any { it.text == "pinned keeper" && it.pinned })
    }

    @Test
    fun `crafted safe id cannot share hashed workspace and stampOwner refuses absent`() {
        val store = store()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("a/b".toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it) }
        val crafted = "a_b-$digest"
        assertTrue(
            ChatWorkspaceStore.stemFor("a/b") !=
                ChatWorkspaceStore.stemFor(crafted),
        )
        assertTrue(ChatWorkspaceStore.stemFor("a/b").startsWith("h~"))
        val unsafe = store.ensureWorkspace("a/b")
        unsafe.files.write("index.html", "unsafe")
        val safe = store.ensureWorkspace(crafted)
        assertFalse(safe.files.exists("index.html"))
        safe.files.write("index.html", "crafted")
        assertEquals(
            "unsafe",
            store.ensureWorkspace("a/b").files.read("index.html")
                .substringAfter("\n").trim().removePrefix("1\t"),
        )
        // Pass 4 H8: stamping a never-existent id creates nothing.
        store.stampOwner("never-existed", "hash-a")
        assertFalse(store.workspaceExists("never-existed"))
        // Project marker is hidden from file tools.
        assertFalse(
            unsafe.files.list().any {
                it.path == ChatWorkspaceStore.PROJECT_MARKER_FILE
            },
        )
    }

    @Test
    fun `corrupt deleted file keeps failing and revive clears tombstone last`() {
        val projects = File(tmp.root, "projects-c2")
        val metas = File(tmp.root, "metas-c2")
        metas.mkdirs()
        File(metas, "deleted-workspaces.json").writeText("{torn")
        val store = ChatWorkspaceStore(projects, metas)
        repeat(2) {
            try {
                store.deletedAtMs("chat-x")
                org.junit.Assert.fail("must keep throwing")
            } catch (expected: java.io.IOException) {
            }
        }
        File(metas, "deleted-workspaces.json")
            .writeText("""{"chat-x":"123"}""")
        try {
            store.deletedAtMs("chat-x")
            org.junit.Assert.fail("semantic corruption must throw")
        } catch (expected: java.io.IOException) {
        }
    }

    @Test
    fun `restoreUiState stamp zero never overwrites local draft and future snapshot clamps`() {
        val store = store()
        store.ensureWorkspace("chat-draft")
        store.patchUiState("chat-draft", draft = "real draft")
        store.restoreUiState(
            "chat-draft",
            com.farid.websitebuilder.chat.ChatUiState(
                draft = "stale", updatedAtMs = 0L,
            ),
        )
        assertEquals("real draft", store.uiState("chat-draft").draft)
        val future = System.currentTimeMillis() + 365L * 24 * 60 * 60 * 1000
        val snap = ChatWorkspaceSnapshot.fromMap(
            mapOf(
                "sessionId" to "chat-draft",
                "updatedAtMs" to future,
                "ui" to mapOf(
                    "draft" to "x", "updatedAtMs" to future,
                ),
                "memoryNotes" to listOf(
                    mapOf(
                        "id" to "n1", "text" to "t",
                        "createdAtMs" to future, "updatedAtMs" to future,
                    ),
                ),
            ),
        )!!
        val cap = System.currentTimeMillis() + 11L * 60 * 1000
        assertTrue(snap.updatedAtMs <= cap)
        assertTrue(snap.ui.updatedAtMs <= cap)
        assertTrue(snap.memoryNotes[0].updatedAtMs <= cap)
    }

    @Test
    fun `delete skips foreign legacy folder and revive honours delete during`() {
        val store = store()
        val crafted = ChatWorkspaceStore.legacyStemFor("a/b")
        store.ensureWorkspace(crafted)
        store.patchUiState(crafted, draft = "crafted draft")
        store.ensureWorkspace("a/b")
        // H1: deleting a/b must not throw on, or delete, crafted.
        assertTrue(store.deleteWorkspace("a/b"))
        assertTrue(store.workspaceExists(crafted))
        assertEquals("crafted draft", store.uiState(crafted).draft)
        // H8: a delete landing inside withRevive keeps its tombstone.
        store.ensureWorkspace("chat-revive")
        store.deleteWorkspace("chat-revive")
        store.withRevive("chat-revive") {
            store.deleteWorkspace("chat-revive")
        }
        assertTrue(store.isDeleted("chat-revive"))
        // Nested/concurrent revive: inner finisher must not clear.
        store.withRevive("chat-revive") {
            val t = Thread { store.withRevive("chat-revive") { } }
            t.start(); t.join()
            assertTrue(store.isDeleted("chat-revive"))
        }
        assertFalse(store.isDeleted("chat-revive"))
    }

    @Test
    fun `cleared draft is not resurrected and notes delete stamps`() {
        val store = store()
        store.ensureWorkspace("chat-clear")
        val withDraft = store.patchUiState("chat-clear", draft = "secret draft")
        Thread.sleep(5)
        store.patchUiState("chat-clear", draft = "")
        store.restoreUiState("chat-clear", withDraft)
        assertEquals("", store.uiState("chat-clear").draft)
        store.replaceMemoryNotes(
            "chat-clear",
            listOf(
                com.farid.websitebuilder.chat.WorkspaceMemoryNote(
                    id = "n1", sessionId = "chat-clear", text = "note",
                ),
            ),
        )
        assertTrue(store.deleteMemoryNote("chat-clear", "n1"))
        assertTrue(store.memoryNotesUpdatedAtMs("chat-clear") > 0L)
        assertTrue(store.memoryNotes("chat-clear").isEmpty())
    }

    @Test
    fun `semantic corrupt notes list restores backup or throws`() {
        val store = store()
        val ws = store.ensureWorkspace("chat-notes-corrupt")
        store.replaceMemoryNotes(
            "chat-notes-corrupt",
            listOf(
                com.farid.websitebuilder.chat.WorkspaceMemoryNote(
                    id = "n1", sessionId = "chat-notes-corrupt", text = "keep",
                ),
            ),
        )
        File(ws.metaDir, "memory-notes.json").writeText("[1,2,3]")
        assertEquals(1, store.memoryNotes("chat-notes-corrupt").size)
        File(ws.metaDir, "memory-notes.json").writeText("[1,2,3]")
        File(ws.metaDir, "memory-notes.json.bak").delete()
        File(ws.metaDir, "memory-notes.json.gen").delete()
        try {
            store.memoryNotes("chat-notes-corrupt")
            org.junit.Assert.fail("both-corrupt notes must throw")
        } catch (expected: java.io.IOException) {
        }
    }

    @Test
    fun `applySnapshot pending marker reapply equal stamp`() {
        val store = store()
        val ws = store.ensureWorkspace("chat-pending")
        val stamp = 1_700_000_000_000L
        val snapshot = ChatWorkspaceSnapshot(
            sessionId = "chat-pending",
            updatedAtMs = stamp,
            ui = ChatUiState(draft = "cloud draft", updatedAtMs = stamp),
            memoryNotes = listOf(
                com.farid.websitebuilder.chat.WorkspaceMemoryNote(
                    id = "n1", sessionId = "chat-pending",
                    text = "cloud note", updatedAtMs = stamp,
                ),
            ),
        )
        // Simulate a crash mid-apply: notes slice landed at the
        // snapshot stamp (local now reads EQUAL), state/ui did
        // not, pending marker remains.
        store.replaceMemoryNotes(
            "chat-pending", snapshot.memoryNotes, stampMs = stamp,
        )
        File(ws.metaDir, "apply-pending.json").writeText(
            "{\"sessionId\":\"chat-pending\",\"updatedAtMs\":$stamp}",
        )
        assertEquals(
            stamp,
            ws.snapshot(includeFileManifest = false).updatedAtMs,
        )
        store.applySnapshot(snapshot)
        assertEquals("cloud draft", store.uiState("chat-pending").draft)
        assertFalse(File(ws.metaDir, "apply-pending.json").exists())
        // A genuine local edit after a partial apply wins: the
        // marker must not cement the stale snapshot over it.
        val ws2 = store.ensureWorkspace("chat-pending-edit")
        val snapshot2 = snapshot.copy(sessionId = "chat-pending-edit")
        store.replaceMemoryNotes(
            "chat-pending-edit",
            snapshot2.memoryNotes.map {
                it.copy(sessionId = "chat-pending-edit")
            },
            stampMs = stamp,
        )
        File(ws2.metaDir, "apply-pending.json").writeText(
            "{\"sessionId\":\"chat-pending-edit\",\"updatedAtMs\":$stamp}",
        )
        store.patchUiState("chat-pending-edit", draft = "genuine edit")
        store.applySnapshot(snapshot2)
        assertEquals(
            "genuine edit", store.uiState("chat-pending-edit").draft,
        )
    }

    @Test
    fun `note edit after partial apply wins over pending reapply`() {
        // Slice J re-audit B3: the pending-reapply guard checked
        // only state.updatedAtMs, but a note edit stamps
        // notesUpdatedAtMs + the note while preserving
        // state.updatedAtMs — the re-apply overwrote the edit.
        val store = store()
        val stamp = 1_700_000_000_000L
        fun snapshotFor(chatId: String) = ChatWorkspaceSnapshot(
            sessionId = chatId,
            updatedAtMs = stamp,
            ui = ChatUiState(draft = "cloud draft", updatedAtMs = stamp),
            memoryNotes = listOf(
                com.farid.websitebuilder.chat.WorkspaceMemoryNote(
                    id = "n1", sessionId = chatId,
                    text = "cloud note", updatedAtMs = stamp,
                ),
            ),
        )
        // Partial apply: notes slice landed at the snapshot stamp,
        // marker remains, state/ui did not land.
        val ws = store.ensureWorkspace("chat-pending-note")
        val snapshot = snapshotFor("chat-pending-note")
        store.replaceMemoryNotes(
            "chat-pending-note", snapshot.memoryNotes, stampMs = stamp,
        )
        File(ws.metaDir, "apply-pending.json").writeText(
            "{\"sessionId\":\"chat-pending-note\"," +
                "\"updatedAtMs\":$stamp}",
        )
        // Genuine note edit after the partial apply.
        store.addMemoryNote("chat-pending-note", "edited after crash")
        store.applySnapshot(snapshot)
        assertTrue(
            store.memoryNotes("chat-pending-note")
                .any { it.text == "edited after crash" },
        )
        assertFalse(
            store.uiState("chat-pending-note").draft == "cloud draft",
        )
        // Same for an activity edit: it stamps only its own row.
        val ws2 = store.ensureWorkspace("chat-pending-activity")
        val snapshot2 = snapshotFor("chat-pending-activity")
        store.replaceMemoryNotes(
            "chat-pending-activity", snapshot2.memoryNotes,
            stampMs = stamp,
        )
        File(ws2.metaDir, "apply-pending.json").writeText(
            "{\"sessionId\":\"chat-pending-activity\"," +
                "\"updatedAtMs\":$stamp}",
        )
        val now = System.currentTimeMillis()
        store.upsertActivity(
            WorkspaceActivityEntry(
                id = "a1", sessionId = "chat-pending-activity",
                title = "step after crash",
                status = WorkspaceActivityEntry.STATUS_DONE,
                startedAtMs = now, finishedAtMs = now,
            ),
        )
        store.applySnapshot(snapshot2)
        assertTrue(
            store.activity("chat-pending-activity")
                .any { it.title == "step after crash" },
        )
        assertFalse(
            store.uiState("chat-pending-activity").draft ==
                "cloud draft",
        )
    }

    @Test
    fun `deleteWorkspace legacy only on exact marker match`() {
        val store = store()
        store.ensureWorkspace("a/b")
        val legacyMeta = File(
            tmp.root,
            "chat-workspaces/${ChatWorkspaceStore.legacyStemFor("a/b")}",
        )
        val legacyProject = File(
            tmp.root,
            "projects/${ChatWorkspaceStore.legacyStemFor("a/b")}",
        )
        legacyMeta.mkdirs()
        legacyProject.mkdirs()
        // Blank meta marker + no project marker: unproven legacy
        // folders must survive this chat's delete (slice J).
        File(legacyMeta, "workspace.json").writeText(
            "{\"sessionId\":\"\"}",
        )
        File(legacyMeta, "state.json").writeText("{}")
        File(legacyProject, "index.html").writeText("not proven ours")
        assertTrue(store.deleteWorkspace("a/b"))
        assertTrue(File(legacyMeta, "state.json").isFile)
        assertTrue(File(legacyProject, "index.html").isFile)
        // Exact marker match: legacy folders are deleted.
        val exactMeta = File(
            tmp.root,
            "chat-workspaces/${ChatWorkspaceStore.legacyStemFor("c/d")}",
        )
        val exactProject = File(
            tmp.root,
            "projects/${ChatWorkspaceStore.legacyStemFor("c/d")}",
        )
        exactMeta.mkdirs()
        exactProject.mkdirs()
        File(exactMeta, "workspace.json").writeText(
            "{\"sessionId\":\"c/d\"}",
        )
        File(exactProject, ".chat-workspace-owner.json").writeText(
            "{\"sessionId\":\"c/d\"}",
        )
        File(exactProject, "index.html").writeText("ours")
        assertTrue(store.deleteWorkspace("c/d"))
        assertFalse(exactMeta.exists())
        assertFalse(exactProject.exists())
    }

}
