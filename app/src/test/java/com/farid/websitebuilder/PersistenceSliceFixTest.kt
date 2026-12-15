package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ChatMemoryNote
import com.farid.websitebuilder.chat.ChatSnapshot
import com.farid.websitebuilder.chat.ChatSyncCodec
import com.farid.websitebuilder.chat.ChatSyncLocalState
import com.farid.websitebuilder.chat.ChatWorkspaceSnapshot
import com.farid.websitebuilder.chat.ChatWorkspaceStore
import com.farid.websitebuilder.chat.MemoryToolExecutor
import com.farid.websitebuilder.chat.MemoryToolStore
import com.farid.websitebuilder.chat.ProjectVersions
import com.farid.websitebuilder.chat.ReminderEntry
import com.farid.websitebuilder.chat.ReminderScheduler
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.chat.TurnCheckpoint
import com.farid.websitebuilder.chat.WorkspaceActivityEntry
import com.farid.websitebuilder.chat.WorkspaceSubagent
import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.Session
import com.farid.websitebuilder.core.ToolCall
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Persistence-slice fixes: write-time validation that used to brick
 * a whole store on the next read, future-stamp clamps, tmp recovery,
 * executable-bit snapshots and merge-order preservation.
 */
class PersistenceSliceFixTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun message(id: String, sessionId: String, content: String) =
        ChatMessage(
            id = id, sessionId = sessionId,
            role = MessageRole.USER, content = content,
        )

    // ---------------------------------------------------------- SessionStore

    @Test
    fun `blank or overlong session id is refused at write not bricked at read`() {
        val store = SessionStore(File(tmp.root, "chat"))
        val good = store.createSession(title = "Shop")
        for (bad in listOf("", "x".repeat(501))) {
            try {
                store.upsertSession(Session(id = bad, title = "bad"))
                fail("upsert of invalid id must throw")
            } catch (expected: IllegalArgumentException) {
            }
            try {
                store.appendMessage(message("m-1", bad, "hi"))
                fail("append to invalid id must throw")
            } catch (expected: IllegalArgumentException) {
            }
        }
        // The store is still fully readable afterwards.
        assertEquals(good.id, SessionStore(File(tmp.root, "chat"))
            .listSessions().single().id)
    }

    @Test
    fun `duplicate message ids in file dedupe last copy wins`() {
        val dir = File(tmp.root, "chat")
        val store = SessionStore(dir)
        val session = store.createSession()
        store.appendMessage(message("m-1", session.id, "first"))
        val file = dir.listFiles()!!.single {
            it.name.startsWith("messages-") && it.name.endsWith(".json")
        }
        val text = file.readText()
        val entry = text.removePrefix("[").removeSuffix("]")
        val newer = entry.replace("first", "second")
        file.writeText("[$entry,$newer]")
        val messages = SessionStore(dir).messages(session.id)
        assertEquals(1, messages.size)
        assertEquals("second", messages.single().content)
    }

    @Test
    fun `future tombstone stamp clamps to now`() {
        val store = SessionStore(File(tmp.root, "chat"))
        val future = System.currentTimeMillis() + 365L * 24 * 3600 * 1000
        val kept = store.recordTombstone("chat-1", future)
        assertTrue(kept <= System.currentTimeMillis())
        assertEquals(kept, store.deletedAtMs("chat-1"))
    }

    // ---------------------------------------------------------- MemoryTools

    @Test
    fun `secret in category context or title is refused`() {
        val store = MemoryToolStore(
            currentOwnerHash = { "owner-a-hash" },
            dir = File(tmp.root, "mem"), clock = { 1_700_000_000_000L },
        )
        val secret = "sk-" + "a".repeat(24)
        for (block in listOf<() -> Unit>(
            { store.saveMemory("fact", category = secret) },
            { store.saveLesson("lesson", context = secret) },
            {
                store.addReminder(
                    "ping", dueAtMs = 1_700_000_060_000L, title = secret,
                )
            },
        )) {
            try {
                block()
                fail("secret-shaped secondary field must be refused")
            } catch (expected: IllegalArgumentException) {
            }
        }
        assertEquals(0, store.memoryCount())
    }

    @Test
    fun `colliding generated ids are regenerated unique`() {
        var calls = 0
        val store = MemoryToolStore(
            currentOwnerHash = { "owner-a-hash" },
            dir = File(tmp.root, "mem"),
            clock = { 1_700_000_000_000L },
            // First two generations collide; third differs.
            idGen = { prefix ->
                calls++
                if (calls <= 2) "$prefix-same" else "$prefix-$calls"
            },
        )
        val a = store.saveMemory("one").entry
        val b = store.saveMemory("two").entry
        assertTrue(a.id != b.id)
        assertEquals(2, store.readMemories().size)
    }

    @Test
    fun `complete tmp write recovers when main file is missing`() {
        val dir = File(tmp.root, "mem")
        var now = 1_700_000_000_000L
        val store = MemoryToolStore(dir = dir, clock = { now }, currentOwnerHash = { "owner-a-hash" })
        store.saveMemory("durable fact")
        // Simulate kill after tmp fsync, before/without the rename
        // landing: only the tmp copy remains.
        val main = File(dir, MemoryToolStore.FILE_NAME)
        assertTrue(main.renameTo(File(dir, "store.json.tmp-12345")))
        val reopened = MemoryToolStore(dir = dir, clock = { now }, currentOwnerHash = { "owner-a-hash" })
        assertEquals(
            listOf("durable fact"),
            reopened.readMemories().map { it.text },
        )
        now += 1
    }

    @Test
    fun `just saved memory is not evicted when clock goes backwards`() {
        var now = 1_700_000_000_000L
        var counter = 0
        val store = MemoryToolStore(
            currentOwnerHash = { "owner-a-hash" },
            dir = File(tmp.root, "mem"),
            clock = { now },
            idGen = { prefix -> "$prefix-${++counter}" },
            maxMemories = 2,
        )
        store.saveMemory("a")
        store.saveMemory("b")
        now -= 86_400_000L
        val saved = store.saveMemory("c").entry
        assertTrue(store.readMemories().any { it.id == saved.id })
        assertEquals(2, store.memoryCount())
    }

    @Test
    fun `context block honours a tiny cap`() {
        val store = MemoryToolStore(
            currentOwnerHash = { "owner-a-hash" },
            dir = File(tmp.root, "mem"), clock = { 1_700_000_000_000L },
        )
        store.saveMemory("a fact worth remembering")
        assertTrue(store.contextBlock(maxChars = 10).length <= 10)
    }

    @Test
    fun `extreme reminder time is refused and not persisted`() {
        val now = 1_700_000_000_000L
        val store = MemoryToolStore(
            currentOwnerHash = { "owner-a-hash" },
            dir = File(tmp.root, "mem"), clock = { now },
        )
        val executor = MemoryToolExecutor(
            currentOwnerHash = { "owner-a-hash" },
            store = store,
            scheduler = object : ReminderScheduler {
                override fun schedule(reminder: ReminderEntry) = Unit
                override fun cancel(reminderId: String) = Unit
            },
            clock = { now },
        )
        val args = Json.parse(
            """{"text":"ping","at_epoch_ms":${Long.MAX_VALUE}}""",
        ).asObject()!!
        try {
            runBlocking { executor.execute("remind", args) }
            fail("extreme at_epoch_ms must be refused")
        } catch (expected: IllegalArgumentException) {
        }
        assertTrue(store.listReminders(status = null).isEmpty())
    }

    // ---------------------------------------------------------- ChatWorkspace

    private fun workspaceStore() = ChatWorkspaceStore(
        File(tmp.root, "projects"), File(tmp.root, "chat-workspaces"),
    )

    @Test
    fun `activity future stamps and huge fields are normalised`() {
        val store = workspaceStore()
        val id = "chat-activity"
        store.ensureWorkspace(id)
        val future = System.currentTimeMillis() + 365L * 24 * 3600 * 1000
        store.saveActivity(
            id,
            listOf(
                WorkspaceActivityEntry(
                    id = "a1", sessionId = id,
                    title = "t".repeat(1_000),
                    startedAtMs = future, finishedAtMs = future,
                ),
            ),
        )
        val entry = store.activity(id).single()
        assertEquals(500, entry.title.length)
        assertTrue(entry.startedAtMs!! <= System.currentTimeMillis())
        assertTrue(
            store.snapshot(id, includeFileManifest = false).updatedAtMs <=
                System.currentTimeMillis(),
        )
    }

    @Test
    fun `manifest excludes atomic temps and nested marker`() {
        val store = workspaceStore()
        val id = "chat-manifest"
        val workspace = store.ensureWorkspace(id)
        File(workspace.projectDir, "index.html").writeText("<h1>x</h1>")
        File(workspace.projectDir, ".index.html.tmp-99").writeText("part")
        val sub = File(workspace.projectDir, "sub").apply { mkdirs() }
        File(sub, ".chat-workspace-owner.json").writeText("{}")
        val paths = store.fileManifest(id).map { it.path }
        assertEquals(listOf("index.html"), paths)
    }

    @Test
    fun `checkpoint future stamp clamps and memory context caps`() {
        val store = workspaceStore()
        val id = "chat-checkpoint"
        store.ensureWorkspace(id)
        val future = System.currentTimeMillis() + 365L * 24 * 3600 * 1000
        store.saveCheckpoint(
            TurnCheckpoint(
                sessionId = id, turnId = "t1", round = -5,
                state = "running", updatedAtMs = future,
                partialTextTail = "x".repeat(5_000),
            ),
        )
        val checkpoint = store.checkpoint(id)!!
        assertTrue(checkpoint.updatedAtMs <= System.currentTimeMillis())
        assertEquals(0, checkpoint.round)
        assertEquals(2_000, checkpoint.partialTextTail.length)
        store.addMemoryNote(id, "a note")
        assertTrue(store.memoryContext(id, maxChars = 10).length <= 10)
    }

    // ---------------------------------------------------------- ProjectVersions

    @Test
    fun `chmod only change snapshots and restores executable bit`() {
        val project = File(tmp.root, "project").apply { mkdirs() }
        var now = 1_700_000_000_000L
        val versions = ProjectVersions(
            projectRoot = project,
            versionsRoot = File(tmp.root, "versions"),
            clock = { now },
        )
        val script = File(project, "run.sh").apply { writeText("echo hi") }
        script.setExecutable(false, false)
        val first = versions.createSnapshot("plain")
        script.setExecutable(true, false)
        now += 1_000
        val second = versions.createSnapshot("executable")
        assertTrue(second.createdNew)
        script.setExecutable(false, false)
        versions.restore(second.version.id)
        assertTrue(File(project, "run.sh").canExecute())
        versions.restore(first.version.id)
        assertFalse(File(project, "run.sh").canExecute())
    }

    @Test
    fun `symlinked version dir is not readable or restorable`() {
        val project = File(tmp.root, "project").apply { mkdirs() }
        File(project, "index.html").writeText("v1")
        val versionsRoot = File(tmp.root, "versions")
        val versions = ProjectVersions(
            projectRoot = project, versionsRoot = versionsRoot,
            clock = { 1_700_000_000_000L },
        )
        val snapshot = versions.createSnapshot("one").version
        val outside = File(tmp.root, "outside")
        assertTrue(File(versionsRoot, snapshot.id).renameTo(outside))
        Files.createSymbolicLink(
            File(versionsRoot, snapshot.id).toPath(), outside.toPath(),
        )
        assertNull(versions.get(snapshot.id))
        try {
            versions.restore(snapshot.id)
            fail("restore through a symlinked version dir must fail")
        } catch (expected: Exception) {
        }
    }

    @Test
    fun `restore removes nested marker but keeps root marker`() {
        val project = File(tmp.root, "project").apply { mkdirs() }
        File(project, "index.html").writeText("v1")
        File(project, ".chat-workspace-owner.json")
            .writeText("""{"sessionId":"s1"}""")
        var now = 1_700_000_000_000L
        val versions = ProjectVersions(
            projectRoot = project,
            versionsRoot = File(tmp.root, "versions"),
            clock = { now },
        )
        val snapshot = versions.createSnapshot("one").version
        val sub = File(project, "sub").apply { mkdirs() }
        File(sub, ".chat-workspace-owner.json").writeText("{}")
        File(project, "index.html").writeText("v2")
        now += 1_000
        versions.restore(snapshot.id)
        assertEquals("v1", File(project, "index.html").readText())
        assertFalse(File(sub, ".chat-workspace-owner.json").exists())
        assertTrue(File(project, ".chat-workspace-owner.json").isFile)
    }

    @Test
    fun `snapshot stamps stay monotonic when clock goes backwards`() {
        val project = File(tmp.root, "project").apply { mkdirs() }
        var now = 1_700_000_000_000L
        val versions = ProjectVersions(
            projectRoot = project,
            versionsRoot = File(tmp.root, "versions"),
            clock = { now },
        )
        File(project, "a.txt").writeText("1")
        val first = versions.createSnapshot("first").version
        File(project, "a.txt").writeText("2")
        now -= 86_400_000L
        val second = versions.createSnapshot("second").version
        assertTrue(second.createdAtMs > first.createdAtMs)
        assertEquals(second.id, versions.list().first().id)
    }

    // ---------------------------------------------------------- ChatSync

    @Test
    fun `chunk index parsing is strict`() {
        assertEquals(7, ChatSyncCodec.chunkIndexOf("m-000007"))
        assertNull(ChatSyncCodec.chunkIndexOf("m--1"))
        assertNull(ChatSyncCodec.chunkIndexOf("m-+1"))
        assertNull(ChatSyncCodec.chunkIndexOf("m-"))
    }

    @Test
    fun `merge during pull keeps edited local only message in place`() {
        val decision = listOf(
            message("m-1", "c", "one"),
            message("m-2", "c", "two"),
            message("m-3", "c", "three"),
        )
        val current = listOf(
            message("m-1", "c", "one"),
            message("m-2", "c", "two edited"),
            message("m-3", "c", "three"),
        )
        // m-2 was deleted in the cloud but edited locally mid-pull.
        val pulled = listOf(decision[0], decision[2])
        val merged = ChatSyncCodec.mergeDuringPull(
            decision, current, pulled, cloudTruncated = false,
        )
        assertEquals(listOf("m-1", "m-2", "m-3"), merged.map { it.id })
        assertEquals("two edited", merged[1].content)
    }

    @Test
    fun `cloud copy keeps newest tool calls`() {
        val many = ChatMessage(
            id = "m-1", sessionId = "c", role = MessageRole.ASSISTANT,
            content = "done",
            toolCalls = (0 until 150).map {
                ToolCall(id = "tc-$it", name = "tool-$it")
            },
        )
        val chunked = ChatSyncCodec.chunkMessages(listOf(many))
        val decoded = ChatSyncCodec.messagesFromJson(chunked.chunks[0], "c")
        assertEquals(100, decoded.single().toolCalls.size)
        assertEquals("tc-149", decoded.single().toolCalls.last().id)
    }

    @Test
    fun `pinned note survives notes byte cap`() {
        val pinned = ChatMemoryNote(
            id = "pinned-note", text = "p".repeat(9_000),
            updatedAtMs = 1L, pinned = true,
        )
        val unpinned = (0 until 20).map {
            ChatMemoryNote(
                id = "note-$it", text = "u".repeat(9_000),
                updatedAtMs = 1_000L + it,
            )
        }
        val fields = ChatSyncCodec.mainDocToMap(
            uid = "uid-1",
            snapshot = ChatSnapshot(
                session = Session(id = "chat-1"),
                memoryNotes = listOf(pinned) + unpinned,
            ),
            chunkCount = 0, contentHash = "",
            truncatedMessageCount = 0, droppedOlderMessageCount = 0,
        )
        val json = fields["memoryNotesJson"] as String
        assertTrue(json.contains("pinned-note"))
    }

    @Test
    fun `sidecar blank id refused and zero tombstone still records`() {
        val state = ChatSyncLocalState(File(tmp.root, "chat-sync"))
        try {
            state.update("") { it }
            fail("blank chat id must be refused")
        } catch (expected: IllegalArgumentException) {
        }
        state.recordTombstone("chat-1", 0L, "hash-a")
        assertTrue(state.get("chat-1").deletedAtMs > 0L)
        val future = System.currentTimeMillis() + 365L * 24 * 3600 * 1000
        state.update("chat-2") { it.copy(deletedAtMs = future) }
        assertTrue(
            state.get("chat-2").deletedAtMs <= System.currentTimeMillis(),
        )
    }

    @Test
    fun `malformed manifest hash refuses the version`() {
        val project = File(tmp.root, "project").apply { mkdirs() }
        File(project, "index.html").writeText("v1")
        val versionsRoot = File(tmp.root, "versions")
        val versions = ProjectVersions(
            projectRoot = project, versionsRoot = versionsRoot,
            clock = { 1_700_000_000_000L },
        )
        val snapshot = versions.createSnapshot("one").version
        val meta = File(File(versionsRoot, snapshot.id), "meta.json")
        val good = meta.readText()
        for (bad in listOf("not-a-hash", "", "A".repeat(64))) {
            meta.writeText(
                good.replace(
                    Regex("\"manifestHash\":\"[0-9a-f]{64}\""),
                    "\"manifestHash\":\"$bad\"",
                ),
            )
            assertNull(versions.get(snapshot.id))
            assertTrue(versions.list().isEmpty())
            try {
                versions.restore(snapshot.id)
                fail("malformed manifestHash must refuse restore")
            } catch (expected: Exception) {
            }
        }
        meta.writeText(good)
        assertEquals(snapshot.id, versions.get(snapshot.id)?.id)
    }

    @Test
    fun `blank activity subagent and note ids are assigned not persisted blank`() {
        val store = workspaceStore()
        val id = "chat-blank-ids"
        store.ensureWorkspace(id)
        store.saveActivity(
            id,
            listOf(
                WorkspaceActivityEntry(id = "", sessionId = id, title = "a"),
                WorkspaceActivityEntry(id = " ", sessionId = id, title = "b"),
            ),
        )
        val activity = store.activity(id)
        assertEquals(2, activity.size)
        assertTrue(activity.all { it.id.isNotBlank() })
        assertEquals(2, activity.map { it.id }.toSet().size)
        store.saveSubagents(
            id,
            listOf(
                WorkspaceSubagent(id = "", sessionId = id, title = "a"),
                WorkspaceSubagent(id = "", sessionId = id, title = "b"),
            ),
        )
        val subagents = store.subagents(id)
        assertEquals(2, subagents.size)
        assertTrue(subagents.all { it.id.isNotBlank() })
        assertEquals(2, subagents.map { it.id }.toSet().size)
        val state = ChatSyncLocalState(File(tmp.root, "chat-sync-blank"))
        state.update("chat-1") {
            it.copy(
                memoryNotes = listOf(
                    ChatMemoryNote(id = "", text = "keep me"),
                ),
            )
        }
        assertTrue(
            state.get("chat-1").memoryNotes.single().id.isNotBlank(),
        )
        // Re-read from disk: the assigned id was persisted, not blank.
        assertTrue(
            ChatSyncLocalState(File(tmp.root, "chat-sync-blank"))
                .get("chat-1").memoryNotes.single().id.isNotBlank(),
        )
    }

    @Test
    fun `pinned note survives notes count cap`() {
        val pinned = ChatMemoryNote(
            id = "pinned-note", text = "pinned",
            updatedAtMs = 1L, pinned = true,
        )
        val unpinned = (0 until 250).map {
            ChatMemoryNote(
                id = "note-$it", text = "note $it",
                updatedAtMs = 1_000L + it,
            )
        }
        // Sidecar write cap.
        val state = ChatSyncLocalState(File(tmp.root, "chat-sync-cap"))
        state.update("chat-1") {
            it.copy(memoryNotes = listOf(pinned) + unpinned)
        }
        val kept = state.get("chat-1").memoryNotes
        assertEquals(200, kept.size)
        assertTrue(kept.any { it.id == "pinned-note" })
        assertEquals("note-249", kept.last().id)
        // Snapshot decode cap.
        val snapshot = ChatWorkspaceSnapshot.fromMap(
            mapOf(
                "sessionId" to "chat-1",
                "memoryNotes" to (listOf(pinned) + unpinned).map { n ->
                    mapOf<String, Any?>(
                        "id" to n.id, "sessionId" to "chat-1",
                        "text" to n.text, "pinned" to n.pinned,
                        "updatedAtMs" to n.updatedAtMs,
                    )
                },
            ),
        )!!
        assertEquals(200, snapshot.memoryNotes.size)
        assertTrue(snapshot.memoryNotes.any { it.id == "pinned-note" })
        // Cloud encode count cap (small notes: byte cap not hit).
        val fields = ChatSyncCodec.mainDocToMap(
            uid = "uid-1",
            snapshot = ChatSnapshot(
                session = Session(id = "chat-1"),
                memoryNotes = listOf(pinned) + unpinned,
            ),
            chunkCount = 0, contentHash = "",
            truncatedMessageCount = 0, droppedOlderMessageCount = 0,
        )
        val json = fields["memoryNotesJson"] as String
        assertTrue(json.contains("pinned-note"))
    }

    @Test
    fun `decode keeps newest tool calls not oldest`() {
        val json = Json.stringify(
            listOf(
                mapOf<String, Any?>(
                    "id" to "m-1", "role" to "ASSISTANT",
                    "content" to "done",
                    "toolCalls" to (0 until 150).map {
                        mapOf<String, Any?>(
                            "id" to "tc-$it", "name" to "tool-$it",
                        )
                    },
                ),
            ),
        )
        val decoded = ChatSyncCodec.messagesFromJson(json, "c")
        assertEquals(100, decoded.single().toolCalls.size)
        assertEquals("tc-50", decoded.single().toolCalls.first().id)
        assertEquals("tc-149", decoded.single().toolCalls.last().id)
    }
}
