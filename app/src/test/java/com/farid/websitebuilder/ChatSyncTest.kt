package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ChatActivitySummary
import com.farid.websitebuilder.chat.ChatFileManifestEntry
import com.farid.websitebuilder.chat.ChatMemoryNote
import com.farid.websitebuilder.chat.ChatSnapshot
import com.farid.websitebuilder.chat.ChatSyncCodec
import com.farid.websitebuilder.chat.TurnCheckpoint
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Attachment
import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.Session
import com.farid.websitebuilder.core.ToolCall
import com.farid.websitebuilder.core.ToolCallStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for chat/ChatSync.kt's codec: last-write-wins,
 * Firestore 1 MiB chunk guards, truncation, and the main-doc
 * round-trip. No Android/Firebase types are touched.
 */
class ChatSyncTest {

    private fun message(
        id: String,
        content: String,
        createdAtMs: Long = 1_000L,
        role: MessageRole = MessageRole.USER,
    ) = ChatMessage(
        id = id,
        sessionId = "local-chat-1",
        role = role,
        content = content,
        createdAtMs = createdAtMs,
    )

    // -- last-write-wins ---------------------------------------------------

    @Test
    fun decideFollowsNewestWrite() {
        val d = ChatSyncCodec.Decision::class
        assertEquals(
            ChatSyncCodec.Decision.PUSH,
            ChatSyncCodec.decide(200, null, 100, cloudDeleted = false),
        )
        assertEquals(
            ChatSyncCodec.Decision.PULL,
            ChatSyncCodec.decide(100, null, 200, cloudDeleted = false),
        )
        assertEquals(
            ChatSyncCodec.Decision.UP_TO_DATE,
            ChatSyncCodec.decide(100, null, 100, cloudDeleted = false),
        )
        assertEquals(
            ChatSyncCodec.Decision.PULL,
            ChatSyncCodec.decide(null, null, 100, cloudDeleted = false),
        )
        assertEquals(
            ChatSyncCodec.Decision.PUSH,
            ChatSyncCodec.decide(100, null, null, cloudDeleted = false),
        )
        assertTrue(d.isInstance(ChatSyncCodec.Decision.PUSH))
    }

    @Test
    fun decideTreatsTombstonesAsWrites() {
        // Cloud delete newer than local edit: delete locally.
        assertEquals(
            ChatSyncCodec.Decision.DELETE_LOCAL,
            ChatSyncCodec.decide(100, null, 200, cloudDeleted = true),
        )
        // Local edit after cloud delete: resurrect by pushing.
        assertEquals(
            ChatSyncCodec.Decision.PUSH,
            ChatSyncCodec.decide(300, null, 200, cloudDeleted = true),
        )
        // Local delete newer than cloud edit: push the tombstone.
        assertEquals(
            ChatSyncCodec.Decision.PUSH_TOMBSTONE,
            ChatSyncCodec.decide(null, 300, 200, cloudDeleted = false),
        )
        // Local delete older than cloud edit: cloud wins, pull back.
        assertEquals(
            ChatSyncCodec.Decision.PULL,
            ChatSyncCodec.decide(null, 100, 200, cloudDeleted = false),
        )
        // Delete with no cloud copy still propagates.
        assertEquals(
            ChatSyncCodec.Decision.PUSH_TOMBSTONE,
            ChatSyncCodec.decide(null, 100, null, cloudDeleted = false),
        )
    }

    // -- chunking / size guards ---------------------------------------------

    @Test
    fun chunksStayUnderFirestoreDocLimitAndRoundTrip() {
        val messages = (1..300).map { i ->
            message("m-$i", "x".repeat(5_000), createdAtMs = i.toLong())
        }
        val chunked = ChatSyncCodec.chunkMessages(messages)
        assertTrue(chunked.chunks.size > 1)
        for (chunk in chunked.chunks) {
            assertTrue(
                chunk.toByteArray(Charsets.UTF_8).size <= ChatSyncCodec.MAX_CHUNK_BYTES,
            )
            assertTrue(
                chunk.toByteArray(Charsets.UTF_8).size <
                    ChatSyncCodec.FIRESTORE_DOC_LIMIT_BYTES,
            )
        }
        val restored = chunked.chunks.flatMap {
            ChatSyncCodec.messagesFromJson(it, "local-chat-1")
        }
        assertEquals(messages.map { it.id }, restored.map { it.id })
        assertEquals(messages.map { it.content }, restored.map { it.content })
        assertEquals(0, chunked.truncatedMessageCount)
        assertEquals(0, chunked.droppedOlderMessageCount)
    }

    @Test
    fun oversizedSingleMessageIsTruncatedInCloudCopyOnly() {
        val huge = message("m-huge", "y".repeat(2_000_000))
        val chunked = ChatSyncCodec.chunkMessages(listOf(huge))
        assertEquals(1, chunked.chunks.size)
        assertTrue(
            chunked.chunks[0].toByteArray(Charsets.UTF_8).size <=
                ChatSyncCodec.MAX_CHUNK_BYTES,
        )
        assertEquals(1, chunked.truncatedMessageCount)
        val restored = ChatSyncCodec.messagesFromJson(chunked.chunks[0], "local-chat-1")
        assertEquals(1, restored.size)
        assertTrue(restored[0].content.endsWith(ChatSyncCodec.TRUNCATION_MARKER))
        // The local original is untouched.
        assertEquals(2_000_000, huge.content.length)
    }

    @Test
    fun attachmentUrisNeverSync() {
        val withAttachment = message("m-1", "see file").copy(
            attachments = listOf(
                Attachment(
                    id = "a-1",
                    name = "photo.png",
                    mimeType = "image/png",
                    uri = "content://media/external/images/1",
                    sizeBytes = 1234,
                ),
            ),
        )
        val chunked = ChatSyncCodec.chunkMessages(listOf(withAttachment))
        assertTrue(!chunked.chunks[0].contains("content://"))
        val restored = ChatSyncCodec.messagesFromJson(chunked.chunks[0], "local-chat-1")
        assertEquals("photo.png", restored[0].attachments[0].name)
        assertEquals("", restored[0].attachments[0].uri)
        assertEquals(1234L, restored[0].attachments[0].sizeBytes)
    }

    @Test
    fun docIdIsSafeAndStable() {
        assertEquals("local-abc-123", ChatSyncCodec.docIdFor("local-abc-123"))
        val hashed = ChatSyncCodec.docIdFor("server/chat id with spaces")
        assertTrue(hashed.startsWith("h-"))
        assertEquals(hashed, ChatSyncCodec.docIdFor("server/chat id with spaces"))
        assertEquals("m-000007", ChatSyncCodec.chunkId(7))
        assertEquals(7, ChatSyncCodec.chunkIndexOf("m-000007"))
        assertNull(ChatSyncCodec.chunkIndexOf("other"))
    }

    // -- pull merge ----------------------------------------------------------

    @Test
    fun truncatedPullUnionsInsteadOfDestroyingLocalHistory() {
        val local = listOf(
            message("m-1", "full local text ".repeat(100), createdAtMs = 1),
            message("m-2", "only local", createdAtMs = 2),
        )
        val pulled = listOf(
            message("m-1", "full local text", createdAtMs = 1),
            message("m-3", "from cloud", createdAtMs = 3),
        )
        val merged = ChatSyncCodec.mergePulledMessages(local, pulled, cloudTruncated = true)
        assertEquals(listOf("m-1", "m-2", "m-3"), merged.map { it.id })
        assertEquals(local[0].content, merged[0].content)
        // Untruncated cloud copy replaces wholesale (LWW).
        assertEquals(
            pulled,
            ChatSyncCodec.mergePulledMessages(local, pulled, cloudTruncated = false),
        )
    }

    // -- main doc --------------------------------------------------------------

    @Test
    fun mainDocRoundTripsAndRejectsOtherOwner() {
        val snapshot = ChatSnapshot(
            session = Session(
                id = "local-chat-1",
                title = "Shop site",
                mode = AgentMode.CODER,
                createdAtMs = 10,
                updatedAtMs = 20,
                messageCount = 2,
                lastMessagePreview = "hello",
            ),
            messages = listOf(message("m-1", "hello"), message("m-2", "hi")),
            activity = ChatActivitySummary(
                messageCount = 2,
                toolCallCount = 1,
                lines = listOf("coder: done"),
            ),
            memoryNotes = listOf(
                ChatMemoryNote(id = "n-1", text = "prefers green", updatedAtMs = 15),
            ),
            checkpoint = TurnCheckpoint(
                sessionId = "local-chat-1",
                turnId = "turn-1",
                round = 3,
                state = "interrupted",
                updatedAtMs = 18,
                partialTextTail = "partial",
            ),
            fileManifest = listOf(
                ChatFileManifestEntry("src/App.tsx", sizeBytes = 42, modifiedAtMs = 19),
            ),
            updatedAtMs = 20,
        )
        val fields = ChatSyncCodec.mainDocToMap(
            uid = "uid-1",
            snapshot = snapshot,
            chunkCount = 1,
            contentHash = "abc",
            truncatedMessageCount = 0,
            droppedOlderMessageCount = 0,
        )
        @Suppress("UNCHECKED_CAST")
        val restored = ChatSyncCodec.mainDocFromMap(
            fields as Map<String, Any?>, uid = "uid-1",
        )!!
        assertEquals("local-chat-1", restored.session.id)
        assertEquals("Shop site", restored.session.title)
        assertEquals(20L, restored.updatedAtMs)
        assertEquals(1, restored.chunkCount)
        assertEquals("prefers green", restored.memoryNotes[0].text)
        assertEquals("coder: done", restored.activity.lines[0])
        assertEquals(3, restored.checkpoint?.round)
        assertEquals("src/App.tsx", restored.fileManifest[0].path)
        assertEquals(false, restored.deleted)
        // A doc stamped for another uid reads as not-found.
        assertNull(
            ChatSyncCodec.mainDocFromMap(fields as Map<String, Any?>, uid = "uid-2"),
        )
    }

    @Test
    fun mainDocStaysFarUnderDocLimitWithHugeNotesAndManifest() {
        val snapshot = ChatSnapshot(
            session = Session(id = "local-chat-1", updatedAtMs = 20),
            memoryNotes = (1..500).map {
                ChatMemoryNote(id = "n-$it", text = "z".repeat(5_000), updatedAtMs = it.toLong())
            },
            fileManifest = (1..2_000).map {
                ChatFileManifestEntry("src/file-$it.tsx", sizeBytes = it.toLong())
            },
            activity = ChatActivitySummary(lines = (1..500).map { "line $it ".repeat(50) }),
            updatedAtMs = 20,
        )
        val fields = ChatSyncCodec.mainDocToMap(
            uid = "uid-1",
            snapshot = snapshot,
            chunkCount = 0,
            contentHash = "",
            truncatedMessageCount = 0,
            droppedOlderMessageCount = 0,
        )
        val approxBytes = Json.stringify(fields).toByteArray(Charsets.UTF_8).size
        assertTrue(
            "main doc ~$approxBytes bytes",
            approxBytes < ChatSyncCodec.FIRESTORE_DOC_LIMIT_BYTES / 2,
        )
    }

    @Test
    fun deriveActivitySummarisesToolCalls() {
        val messages = listOf(
            message("m-1", "build it"),
            message("m-2", "done", role = MessageRole.ASSISTANT).copy(
                toolCalls = listOf(
                    ToolCall(
                        id = "t-1",
                        name = "write_file",
                        status = ToolCallStatus.SUCCEEDED,
                        startedAtMs = 100,
                        finishedAtMs = 350,
                    ),
                    ToolCall(
                        id = "t-2",
                        name = "write_file",
                        status = ToolCallStatus.FAILED,
                        startedAtMs = 400,
                        finishedAtMs = 450,
                    ),
                ),
            ),
        )
        val summary = ChatSyncCodec.deriveActivity(messages, listOf("coder: 1 file"))
        assertEquals(2, summary.messageCount)
        assertEquals(1, summary.userMessageCount)
        assertEquals(2, summary.toolCallCount)
        assertEquals(1, summary.toolCallsByStatus["SUCCEEDED"])
        assertEquals(listOf("write_file"), summary.topTools)
        assertEquals(300L, summary.totalToolDurationMs)
        assertEquals(listOf("coder: 1 file"), summary.lines)
    }
}
