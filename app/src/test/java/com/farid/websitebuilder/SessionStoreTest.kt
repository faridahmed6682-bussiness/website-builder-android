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
        // Explicit revive (newer cloud copy) is the only way back.
        store.upsertSession(Session(id = session.id, title = "Shop"))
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
        assertEquals("one", store.messages(session.id)[0].content)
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
        val saved = index.readText()
        assertTrue(index.delete())
        assertTrue(index.mkdir())
        try {
            store.listSessions()
            fail("unreadable index must throw")
        } catch (expected: IOException) {
            // expected
        }
        try {
            store.appendMessage(message("m-2", session.id, "wipe?"))
            fail("write after failed read must throw")
        } catch (expected: IOException) {
            // expected
        }
        assertTrue(index.delete())
        index.writeText(saved)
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
        // Signed out: everything (drawer decides), nothing deleted.
        assertEquals(3, store.listSessionsForOwner(null).size)
        assertEquals("hash-b", store().ownerHash(theirs.id))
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
}
