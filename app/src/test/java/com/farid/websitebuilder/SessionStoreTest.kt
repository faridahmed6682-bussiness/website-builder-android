package com.farid.websitebuilder

import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.Session
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * SessionStore delete/tombstone/integrity regressions (audit pass 2
 * C1/C2/H1/H4/H5/H7/M6): a deleted chat must stay deleted against
 * late turn writes, an unreadable index must fail instead of wiping,
 * and concurrent instances must not lose each other's updates.
 */
class SessionStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun store(): SessionStore = SessionStore(File(tmp.root, "chat"))

    private fun message(id: String, sessionId: String, content: String) =
        ChatMessage(
            id = id,
            sessionId = sessionId,
            role = MessageRole.USER,
            content = content,
        )

    @Test
    fun `deleted chat is not resurrected by a late turn append`() {
        val store = store()
        val session = store.createSession(title = "Shop")
        store.appendMessage(message("m-1", session.id, "hello"))
        assertTrue(store.deleteSession(session.id))
        assertTrue(store.isDeleted(session.id))
        // In-flight/queued turn finishing after the delete:
        store.appendMessage(message("m-2", session.id, "late reply"))
        store.replaceMessages(session.id, listOf(message("m-3", session.id, "x")))
        store.setRunning(session.id, true)
        store.renameSession(session.id, "back?")
        assertNull(store().getSession(session.id))
        assertTrue(store().messages(session.id).isEmpty())
        assertTrue(store().listSessions().isEmpty())
        // Plain upsert must NOT revive (pass 3 M1); explicit
        // revive (newer cloud copy) is the only way back.
        store.upsertSession(Session(id = session.id, title = "Shop"))
        assertTrue(store.isDeleted(session.id))
        assertNull(store.getSession(session.id))
        store.upsertSession(
            Session(id = session.id, title = "Shop"), revive = true,
        )
        assertFalse(store.isDeleted(session.id))
        store.appendMessage(message("m-4", session.id, "again"))
        assertEquals(1, store.messages(session.id).size)
    }

    @Test
    fun `delete removes orphan message file and tombstones unknown ids`() {
        val store = store()
        store.replaceMessages("orphan-1", listOf(message("m-1", "orphan-1", "hi")))
        assertEquals(1, store.messages("orphan-1").size)
        // Simulate the row already being gone (crash between writes):
        // delete must still remove the history file.
        assertTrue(store.deleteSession("orphan-1"))
        assertTrue(store.messages("orphan-1").isEmpty())
        // Unknown id: nothing existed, but the tombstone is recorded
        // so sync pushes the delete instead of pulling the chat back.
        assertFalse(store.deleteSession("never-existed"))
        assertTrue(store.isDeleted("never-existed"))
        assertTrue(store.tombstones().containsKey("never-existed"))
    }

    @Test
    fun `append dedupes by id and replace normalises session id`() {
        val store = store()
        val session = store.createSession()
        store.appendMessage(message("m-1", session.id, "one"))
        store.appendMessage(message("m-1", session.id, "one again"))
        assertEquals(1, store.messages(session.id).size)
        // Pass 4 M8: same id with fuller content replaces, not drops.
        assertEquals("one again", store.messages(session.id)[0].content)
        store.replaceMessages(
            session.id,
            listOf(
                message("m-2", "someone-else", "two"),
                message("m-2", "someone-else", "two v2"),
            ),
        )
        val messages = store.messages(session.id)
        assertEquals(1, messages.size)
        assertEquals(session.id, messages[0].sessionId)
        assertEquals("two v2", messages[0].content)
        assertEquals(1, store.getSession(session.id)?.messageCount)
    }

    @Test
    fun `setRunning does not bump the sync stamp`() {
        val store = store()
        val session = store.createSession(title = "A")
        val before = store.getSession(session.id)!!.updatedAtMs
        Thread.sleep(5)
        store.setRunning(session.id, true)
        store.setRunning(session.id, false)
        assertEquals(before, store.getSession(session.id)!!.updatedAtMs)
    }

    @Test
    fun `unreadable index fails instead of wiping every chat`() {
        val dir = File(tmp.root, "chat")
        val store = SessionStore(dir)
        val session = store.createSession(title = "Keep me")
        store.appendMessage(message("m-1", session.id, "hello"))
        // A directory where sessions.json belongs = exists but
        // unreadable (storage hiccup shape). Reads/writes must fail,
        // never treat the store as empty and rewrite it.
        val index = File(dir, "sessions.json")
        assertTrue(index.delete())
        assertTrue(index.mkdir())
        // Pass 5 L1: an empty directory in place restores the
        // committed .bak instead of failing/wiping.
        assertEquals(
            listOf(session.id), store.listSessions().map { it.id },
        )
        // A NON-empty directory cannot restore and must throw.
        assertTrue(index.delete())
        assertTrue(index.mkdir())
        File(index, "child").writeText("x")
        try {
            store.listSessions()
            fail("unreadable index must throw")
        } catch (expected: IOException) {
            // expected
        }
        File(index, "child").delete()
        assertTrue(index.delete())
        assertEquals("Keep me", store().getSession(session.id)?.title)
        assertEquals(1, store().messages(session.id).size)
    }

    @Test
    fun `concurrent instances do not lose updates`() {
        val dir = File(tmp.root, "chat")
        val session = SessionStore(dir).createSession(title = "Race")
        val pool = Executors.newFixedThreadPool(8)
        val futures = (1..80).map { i ->
            pool.submit {
                // Fresh instance per call, like the UI/engine do.
                SessionStore(dir).appendMessage(
                    message("m-$i", session.id, "msg $i"),
                )
            }
        }
        futures.forEach { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(80, SessionStore(dir).messages(session.id).size)
        assertEquals(80, SessionStore(dir).getSession(session.id)?.messageCount)
    }

    @Test
    fun `owner filter hides other accounts chats`() {
        val store = store()
        val mine = store.createSession(title = "Mine")
        val theirs = store.createSession(title = "Theirs")
        val unowned = store.createSession(title = "Signed out")
        store.stampOwner(mine.id, "hash-a")
        store.stampOwner(theirs.id, "hash-b")
        val visible = store.listSessionsForOwner("hash-a").map { it.id }
        assertTrue(mine.id in visible)
        assertTrue(unowned.id in visible)
        assertFalse(theirs.id in visible)
        // Signed out: only never-owned chats (pass 3 H2).
        assertEquals(
            listOf(unowned.id),
            store.listSessionsForOwner(null).map { it.id },
        )
        assertEquals("hash-b", store().ownerHash(theirs.id))
    }

    @Test
    fun `corrupt tombstones owners and index restore from backup`() {
        val dir = File(tmp.root, "chat")
        val store = SessionStore(dir)
        val a = store.createSession(title = "A")
        val b = store.createSession(title = "B")
        store.stampOwner(a.id, "hash-a")
        store.deleteSession(b.id, deletedAtMs = 123_456L)
        // Tear all three strict files; .bak must restore them, so
        // the next write cannot wipe every tombstone/owner (C3).
        for (name in listOf("deleted.json", "owners.json", "sessions.json")) {
            File(dir, name).writeText("{torn")
        }
        val reopened = SessionStore(dir)
        assertEquals(123_456L, reopened.deletedAtMs(b.id))
        assertEquals("hash-a", reopened.ownerHash(a.id))
        assertEquals(listOf(a.id), reopened.listSessions().map { it.id })
        // A later write keeps the restored entries.
        reopened.recordTombstone("chat-c", 999L)
        assertEquals(123_456L, SessionStore(dir).deletedAtMs(b.id))
    }

    @Test
    fun `corrupt strict file without backup throws instead of empty`() {
        val dir = File(tmp.root, "chat")
        dir.mkdirs()
        File(dir, "deleted.json").writeText("{torn")
        try {
            SessionStore(dir).tombstones()
            fail("corrupt tombstones without backup must throw")
        } catch (expected: IOException) {
            // expected: never read as "nothing deleted"
        }
    }

    @Test
    fun `row plus tombstone zombie is hidden and reconciled`() {
        val store = store()
        val session = store.createSession(title = "Zombie")
        store.appendMessage(message("m-1", session.id, "hi"))
        // Crash mid-delete shape: tombstone written, row remains.
        store.recordTombstone(session.id, 555L)
        assertNull(store.getSession(session.id))
        assertTrue(store.listSessions().isEmpty())
        assertTrue(store.messages(session.id).isEmpty())
        assertEquals(555L, store.deletedAtMs(session.id))
    }

    @Test
    fun `delete retry never re-stamps the tombstone`() {
        val store = store()
        val session = store.createSession(title = "Retry")
        store.deleteSession(session.id, deletedAtMs = 1_000L)
        // Launch retry with no stamp, and with a later stamp for a
        // row that no longer exists via deleteSession default:
        store.deleteSession(session.id)
        assertEquals(1_000L, store.deletedAtMs(session.id))
    }

    @Test
    fun `replaceMessages preserves stamp and dedupe takes last position`() {
        val store = store()
        val session = store.createSession(title = "Order")
        store.appendMessage(message("m-1", session.id, "one"))
        val stamp = store.getSession(session.id)!!.updatedAtMs
        Thread.sleep(5)
        store.replaceMessages(
            session.id,
            listOf(
                message("m-1", session.id, "one old"),
                message("m-2", session.id, "two"),
                message("m-1", session.id, "one new"),
            ),
        )
        assertEquals(stamp, store.getSession(session.id)!!.updatedAtMs)
        assertEquals(
            listOf("m-2", "m-1"),
            store.messages(session.id).map { it.id },
        )
        assertEquals("one new", store.messages(session.id)[1].content)
    }

    @Test
    fun `applyPulledSession revives atomically and prune GCs tombstones`() {
        val store = store()
        val session = store.createSession(title = "Pull")
        store.deleteSession(session.id, deletedAtMs = 2_000L)
        store.applyPulledSession(
            Session(id = session.id, title = "Pull", updatedAtMs = 3_000L),
            listOf(message("m-9", session.id, "cloud")),
        )
        assertFalse(store.isDeleted(session.id))
        assertEquals(3_000L, store.getSession(session.id)!!.updatedAtMs)
        assertEquals(1, store.messages(session.id).size)
        store.deleteSession("old-1", deletedAtMs = 100L)
        store.stampOwner("old-1", "hash-a")
        store.deleteSession("kept-1", deletedAtMs = 100L)
        assertEquals(1, store.pruneTombstones(1_000L, setOf("kept-1")))
        assertFalse(store.isDeleted("old-1"))
        assertEquals("", store.ownerHash("old-1"))
        assertTrue(store.isDeleted("kept-1"))
    }

    @Test
    fun `unsafe session id round trips through hashed file`() {
        val store = store()
        store.replaceMessages(
            "server/chat id",
            listOf(message("m-1", "server/chat id", "hi")),
        )
        assertEquals(1, store().messages("server/chat id").size)
        assertTrue(store.deleteSession("server/chat id"))
        assertTrue(store().messages("server/chat id").isEmpty())
    }

    @Test
    fun `corrupt strict file keeps failing on second read and semantic corruption throws`() {
        val dir = File(tmp.root, "chat-c2")
        dir.mkdirs()
        // Pass 4 C2: quarantine must not make read #2 see empty.
        File(dir, "deleted.json").writeText("{torn")
        repeat(2) {
            try {
                SessionStore(dir).tombstones()
                fail("corrupt tombstones must keep throwing")
            } catch (expected: IOException) {
            }
        }
        assertTrue(File(dir, "deleted.json").isFile)
        // Pass 4 M1: valid JSON, wrong types = corrupt, not empty.
        File(dir, "deleted.json").writeText("""{"chat-a":"123"}""")
        try {
            SessionStore(dir).tombstones()
            fail("semantic corruption must throw")
        } catch (expected: IOException) {
        }
        File(dir, "deleted.json").delete()
        File(dir, "sessions.json").writeText("[1,2,3]")
        try {
            SessionStore(dir).listSessions()
            fail("non-object index entries must throw")
        } catch (expected: IOException) {
        }
    }

    @Test
    fun `append same id with fuller content replaces and crafted stem cannot collide`() {
        val store = store()
        val session = store.createSession(title = "Stream")
        store.appendMessage(message("m-1", session.id, "partial"))
        val updated = store.appendMessage(message("m-1", session.id, "partial complete"))
        assertEquals("partial complete", updated.content)
        assertEquals(1, store.messages(session.id).size)
        assertEquals("partial complete", store.messages(session.id)[0].content)
        // Pass 4 H6: hashed stems carry `h~`, which a safe id can
        // never contain, so the crafted safe id gets its own file.
        store.replaceMessages("a/b", listOf(message("m-a", "a/b", "unsafe chat")))
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("a/b".toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) }
        val crafted = "a_b-$digest"
        assertTrue(store.messages(crafted).isEmpty())
        store.replaceMessages(crafted, listOf(message("m-b", crafted, "crafted chat")))
        assertEquals("unsafe chat", store.messages("a/b")[0].content)
        assertEquals("crafted chat", store.messages(crafted)[0].content)
        // Stored sessionId is forced to the file's session (M8).
        assertEquals(crafted, store.messages(crafted)[0].sessionId)
    }

    @Test
    fun `prune finishes zombie instead of resurrecting it`() {
        val store = store()
        val session = store.createSession(title = "Zombie GC")
        store.appendMessage(message("m-1", session.id, "hi"))
        store.recordTombstone(session.id, 100L)
        assertEquals(1, store.pruneTombstones(1_000L))
        assertFalse(store.isDeleted(session.id))
        assertTrue(store.listSessions().isEmpty())
        assertTrue(store.messages(session.id).isEmpty())
    }

    @Test
    fun `crafted chat created first is never read or deleted as legacy copy`() {
        // Pass 5 H1 reverse order: crafted safe id first.
        val store = store()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("a/b".toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) }
        val crafted = "a_b-$digest"
        store.replaceMessages(crafted, listOf(message("m-b", crafted, "crafted")))
        assertTrue(store.messages("a/b").isEmpty())
        store.replaceMessages("a/b", listOf(message("m-a", "a/b", "unsafe")))
        assertEquals("crafted", store.messages(crafted)[0].content)
        assertEquals("unsafe", store.messages("a/b")[0].content)
        store.deleteSession("a/b")
        assertEquals("crafted", store().messages(crafted)[0].content)
        store.pruneTombstones(Long.MAX_VALUE)
        assertEquals("crafted", store().messages(crafted)[0].content)
    }

    @Test
    fun `absent primary restores committed backup and uncommitted backup is refused`() {
        val dir = File(tmp.root, "chat-l1")
        val store = SessionStore(dir)
        val a = store.createSession(title = "A")
        File(dir, "sessions.json").delete()
        assertEquals(listOf(a.id), SessionStore(dir).listSessions().map { it.id })
        // Tamper .bak into an uncommitted generation (M1): a torn
        // primary must throw, not resurrect the tampered backup.
        File(dir, "sessions.json.bak").writeText("[]")
        File(dir, "sessions.json").writeText("{torn")
        try {
            SessionStore(dir).listSessions()
            fail("uncommitted backup must not restore")
        } catch (expected: IOException) {
        }
    }

    @Test
    fun `corrupt message file throws instead of empty overwrite`() {
        val dir = File(tmp.root, "chat-m5")
        val store = SessionStore(dir)
        val a = store.createSession(title = "A")
        store.appendMessage(message("m-1", a.id, "keep"))
        val file = dir.listFiles()!!.first {
            it.name.startsWith("messages-") && it.name.endsWith(".json")
        }
        file.writeText("{torn")
        File(dir, file.name + ".bak").writeText("{torn")
        File(dir, file.name + ".gen").delete()
        try {
            store.messages(a.id)
            fail("both-corrupt history must throw")
        } catch (expected: IOException) {
        }
        try {
            store.appendMessage(message("m-2", a.id, "new"))
            fail("append must not overwrite corrupt history")
        } catch (expected: IOException) {
        }
    }

    @Test
    fun `duplicate index rows dedupe to newest`() {
        val dir = File(tmp.root, "chat-l2")
        dir.mkdirs()
        File(dir, "sessions.json").writeText(
            """[{"id":"chat-1","title":"old","updatedAtMs":100},""" +
                """{"id":"chat-1","title":"new","updatedAtMs":200}]""",
        )
        val rows = SessionStore(dir).listSessions()
        assertEquals(1, rows.size)
        assertEquals("new", rows[0].title)
    }
}
