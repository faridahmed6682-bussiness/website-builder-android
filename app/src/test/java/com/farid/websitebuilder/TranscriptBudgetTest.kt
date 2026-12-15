package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ChatSyncCodec
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.chat.TranscriptBudget
import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.ToolCall
import com.farid.websitebuilder.core.ToolCallStatus
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Memory/OOM H1+M1: the stored transcript has one budget the
 * writer, parser and cloud chunks all agree on; an already
 * oversized chat recovers its newest window instead of bricking.
 */
class TranscriptBudgetTest {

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

    private fun messageFile(sessionId: String): File =
        File(tmp.root, "chat/messages-$sessionId.json")

    @Test
    fun `write budget prunes oldest with honest marker and stays readable`() {
        val store = store()
        val session = store.createSession(title = "Big build")
        // ~10 MB of history: far past the old 4M-char parse cap.
        val history = (0 until 100).map { i ->
            message("m-$i", session.id, "x".repeat(100_000))
        }
        store.replaceMessages(session.id, history)
        assertTrue(
            messageFile(session.id).length() <=
                TranscriptBudget.MAX_TRANSCRIPT_CHARS,
        )
        val stored = store().messages(session.id)
        assertTrue(stored.size < 100)
        assertEquals(TranscriptBudget.MARKER_ID, stored.first().id)
        assertTrue(stored.first().content.contains("older messages"))
        assertEquals("m-99", stored.last().id)
        assertEquals(stored.size, store().getSession(session.id)?.messageCount)
    }

    @Test
    fun `oversize existing transcript recovers newest window not bricked`() {
        val store = store()
        val session = store.createSession(title = "Legacy huge")
        // Hand-write a pre-budget file: ~6 MB, past the parser cap.
        val body = buildString {
            append('[')
            for (i in 0 until 60) {
                if (i > 0) append(',')
                append("{\"id\":\"m-").append(i)
                    .append("\",\"sessionId\":\"").append(session.id)
                    .append("\",\"role\":\"USER\",\"content\":\"")
                    .append("y".repeat(100_000))
                    .append("\",\"createdAtMs\":").append(i + 1)
                    .append('}')
            }
            append(']')
        }
        assertTrue(body.length > 4 * 1024 * 1024)
        messageFile(session.id).writeText(body)
        // Opens (no corrupt throw), newest kept, marker honest.
        val recovered = store().messages(session.id)
        assertTrue(recovered.isNotEmpty())
        assertEquals(TranscriptBudget.MARKER_ID, recovered.first().id)
        assertEquals("m-59", recovered.last().id)
        assertTrue(recovered.size < 60)
        // And the chat keeps working: append self-heals the file
        // back inside the budget.
        store().appendMessage(message("m-new", session.id, "still alive"))
        assertTrue(
            messageFile(session.id).length() <=
                TranscriptBudget.MAX_TRANSCRIPT_CHARS,
        )
        assertEquals("m-new", store().messages(session.id).last().id)
    }

    @Test
    fun `huge tool result is stubbed in stored copy`() {
        val store = store()
        val session = store.createSession(title = "Tools")
        val turn = ChatMessage(
            id = "turn-1",
            sessionId = session.id,
            role = MessageRole.ASSISTANT,
            content = "done",
            toolCalls = listOf(
                ToolCall(
                    id = "tc-1",
                    name = "write_file",
                    argumentsJson = "{\"data\":\"" +
                        "z".repeat(2_000_000) + "\"}",
                    status = ToolCallStatus.SUCCEEDED,
                    resultJson = "r".repeat(2_000_000),
                    summary = "wrote file",
                ),
            ),
        )
        val stored = store.appendMessage(turn)
        assertTrue(
            stored.toolCalls[0].argumentsJson.contains("\"truncated\":true"),
        )
        assertTrue(
            stored.toolCalls[0].resultJson!!.contains("\"truncated\":true"),
        )
        assertTrue(messageFile(session.id).length() < 100_000)
        assertEquals(
            stored.toolCalls[0].resultJson,
            store().messages(session.id).last().toolCalls[0].resultJson,
        )
    }

    @Test
    fun `message count budget keeps newest`() {
        val store = store()
        val session = store.createSession(title = "Many")
        store.replaceMessages(
            session.id,
            (0 until 6_000).map { message("m-$it", session.id, "hi $it") },
        )
        val stored = store().messages(session.id)
        assertTrue(stored.size <= TranscriptBudget.MAX_MESSAGES)
        assertEquals(TranscriptBudget.MARKER_ID, stored.first().id)
        assertEquals("m-5999", stored.last().id)
    }

    @Test
    fun `cloud chunk budget aligns with local budget and hash streams`() {
        assertTrue(
            ChatSyncCodec.MAX_CHUNKS.toLong() *
                ChatSyncCodec.MAX_CHUNK_BYTES <=
                TranscriptBudget.MAX_TRANSCRIPT_CHARS,
        )
        val history = (0 until 100).map { i ->
            message("m-$i", "chat-1", "x".repeat(100_000))
        }
        val chunked = ChatSyncCodec.chunkMessages(history)
        assertTrue(chunked.chunks.size <= ChatSyncCodec.MAX_CHUNKS)
        assertTrue(chunked.droppedOlderMessageCount > 0)
        // Streamed hash is byte-identical to the joined hash.
        val joined = MessageDigest.getInstance("SHA-256")
            .digest(
                chunked.chunks.joinToString("\n")
                    .toByteArray(Charsets.UTF_8),
            )
            .joinToString("") { "%02x".format(it) }
        assertEquals(joined, ChatSyncCodec.contentHash(chunked.chunks))
        assertEquals(
            MessageDigest.getInstance("SHA-256").digest(ByteArray(0))
                .joinToString("") { "%02x".format(it) },
            ChatSyncCodec.contentHash(emptyList()),
        )
        // A legacy oversized chunk set is refused, not pulled whole.
        assertNull(
            ChatSyncCodec.assembleChunks(
                expectedCount = ChatSyncCodec.MAX_CHUNKS + 1,
                expectedHash = "",
                chatId = "chat-1",
                updatedAtMs = 1L,
                chunks = emptyList(),
            ),
        )
    }

    @Test
    fun `pull and stale cleanup queries are bounded in source`() {
        val source = locateSource(
            "chat/ChatSync.kt",
        ).readText()
        assertTrue(source.contains(".limit((chunkCount + 1).toLong())"))
        assertTrue(source.contains(".select(\"index\")"))
        assertTrue(source.contains(".limit(window.toLong())"))
        assertTrue(source.contains("Semaphore(MAX_RESTORE_PARALLEL)"))
        assertTrue(!source.contains("collection(CHUNKS).get()"))
    }

    private fun locateSource(relative: String): File {
        val candidates = listOf(
            "app/src/main/java/com/farid/websitebuilder/$relative",
            "src/main/java/com/farid/websitebuilder/$relative",
            "../app/src/main/java/com/farid/websitebuilder/$relative",
        )
        return candidates.map { File(it) }.firstOrNull { it.isFile }
            ?: error("source not found: $relative")
    }
}
