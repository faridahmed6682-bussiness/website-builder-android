package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ChatActivitySummary
import com.farid.websitebuilder.chat.ChatFileManifestEntry
import com.farid.websitebuilder.chat.ChatMemoryNote
import com.farid.websitebuilder.chat.ChatSnapshot
import com.farid.websitebuilder.chat.ChatSync
import com.farid.websitebuilder.chat.ChatSyncCodec
import com.farid.websitebuilder.chat.ChatSyncLocalState
import com.farid.websitebuilder.chat.ChatUiState
import com.farid.websitebuilder.chat.TurnCheckpoint
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Attachment
import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.Session
import com.farid.websitebuilder.core.ToolCall
import com.farid.websitebuilder.core.ToolCallStatus
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pure-JVM tests for chat/ChatSync.kt's codec: last-write-wins,
 * Firestore 1 MiB chunk guards, truncation, and the main-doc
 * round-trip. No Android/Firebase types are touched.
 */
class ChatSyncTest {

    @get:Rule
    val tmp = TemporaryFolder()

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
            contentHash = "a".repeat(64),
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

    // -- audit pass 2 regressions -------------------------------------------

    @Test
    fun decideTieBreaksOnContentHashAndDeleteWinsEqualStamp() {
        // Same-ms edits, different content: deterministic winner.
        assertEquals(
            ChatSyncCodec.Decision.PUSH,
            ChatSyncCodec.decide(100, null, 100, false, "bbb", "aaa"),
        )
        assertEquals(
            ChatSyncCodec.Decision.PULL,
            ChatSyncCodec.decide(100, null, 100, false, "aaa", "bbb"),
        )
        assertEquals(
            ChatSyncCodec.Decision.UP_TO_DATE,
            ChatSyncCodec.decide(100, null, 100, false, "aaa", "aaa"),
        )
        // Delete at the same stamp as a cloud edit: delete wins.
        assertEquals(
            ChatSyncCodec.Decision.PUSH_TOMBSTONE,
            ChatSyncCodec.decide(null, 100, 100, cloudDeleted = false),
        )
    }

    @Test
    fun assembleChunksRejectsTornCloudCopies() {
        val messages = listOf(message("m-1", "hello"), message("m-2", "hi"))
        val chunked = ChatSyncCodec.chunkMessages(messages)
        val hash = ChatSyncCodec.contentHash(chunked.chunks)
        fun chunk(index: Int, json: String, at: Long = 500L, chat: String = "local-chat-1") =
            ChatSyncCodec.ChunkData(index, chat, at, json)
        val good = chunked.chunks.mapIndexed { i, json -> chunk(i, json) }
        assertEquals(
            chunked.chunks,
            ChatSyncCodec.assembleChunks(
                chunked.chunks.size, hash, "local-chat-1", 500L, good,
            ),
        )
        // Missing chunk.
        assertNull(
            ChatSyncCodec.assembleChunks(
                chunked.chunks.size + 1, hash, "local-chat-1", 500L, good,
            ),
        )
        // Duplicate index.
        assertNull(
            ChatSyncCodec.assembleChunks(
                2, hash, "local-chat-1", 500L,
                listOf(chunk(0, chunked.chunks[0]), chunk(0, chunked.chunks[0])),
            ),
        )
        // Stale generation chunk (older push).
        assertNull(
            ChatSyncCodec.assembleChunks(
                chunked.chunks.size, hash, "local-chat-1", 500L,
                good.map { it.copy(updatedAtMs = 400L) },
            ),
        )
        // Another chat's chunk.
        assertNull(
            ChatSyncCodec.assembleChunks(
                chunked.chunks.size, hash, "local-chat-1", 500L,
                good.map { it.copy(chatId = "other-chat") },
            ),
        )
        // Hash mismatch (mixed/tampered content).
        assertNull(
            ChatSyncCodec.assembleChunks(
                chunked.chunks.size, "0".repeat(64), "local-chat-1", 500L, good,
            ),
        )
        // Torn JSON parses as null, not as an empty history.
        assertNull(ChatSyncCodec.messagesFromJsonOrNull("[{", "local-chat-1"))
        assertNull(ChatSyncCodec.messagesFromJsonOrNull("[42]", "local-chat-1"))
    }

    @Test
    fun mainDocClearsProjectAndPreviewWithExplicitNulls() {
        val snapshot = ChatSnapshot(
            session = Session(id = "local-chat-1", updatedAtMs = 20),
            updatedAtMs = 20,
        )
        val fields = ChatSyncCodec.mainDocToMap(
            uid = "uid-1", snapshot = snapshot, chunkCount = 0,
            contentHash = "", truncatedMessageCount = 0,
            droppedOlderMessageCount = 0,
        )
        assertTrue(fields.containsKey("projectId"))
        assertNull(fields["projectId"])
        assertTrue(fields.containsKey("previewUrl"))
        assertNull(fields["previewUrl"])
    }

    @Test
    fun oversizedToolJsonBecomesValidStubAndIdentityFieldsAreCapped() {
        val huge = message("m-" + "x".repeat(5_000), "hi").copy(
            model = "model-" + "y".repeat(5_000),
            toolCalls = listOf(
                ToolCall(
                    id = "t-1",
                    name = "write_file",
                    argumentsJson = "{\"data\":\"" + "z".repeat(500_000) + "\"}",
                    resultJson = "r".repeat(500_000),
                    summary = "s".repeat(50_000),
                    status = ToolCallStatus.SUCCEEDED,
                ),
            ),
        )
        val chunked = ChatSyncCodec.chunkMessages(listOf(huge))
        assertEquals(1, chunked.chunks.size)
        assertTrue(
            chunked.chunks[0].toByteArray(Charsets.UTF_8).size <=
                ChatSyncCodec.MAX_CHUNK_BYTES,
        )
        assertEquals(1, chunked.truncatedMessageCount)
        val restored = ChatSyncCodec.messagesFromJson(chunked.chunks[0], "local-chat-1")
        assertEquals(1, restored.size)
        // Stub is valid JSON, not a mid-string cut.
        assertEquals(
            ChatSyncCodec.TRUNCATED_JSON_STUB,
            restored[0].toolCalls[0].argumentsJson,
        )
        assertTrue(Json.parseOrNull(restored[0].toolCalls[0].argumentsJson) != null)
        assertTrue(restored[0].id.length <= 500)
        assertTrue(restored[0].model.length <= 200)
    }

    @Test
    fun localStateTombstoneClearsContentAndIoErrorDoesNotWipe() {
        val dir = File(tmp.root, "chat-sync")
        val state = ChatSyncLocalState(dir)
        state.update("chat-1") {
            it.copy(
                ownerUidHash = "hash-a",
                memoryNotes = listOf(ChatMemoryNote(id = "n-1", text = "private")),
                activityLines = listOf("did things"),
                deletedAtMs = 0L,
                updatedAtMs = 100L,
            )
        }
        state.update("chat-2") { it.copy(ownerUidHash = "hash-a", updatedAtMs = 100L) }
        state.recordTombstone("chat-1", deletedAtMs = 200L, ownerUidHash = "hash-a")
        val entry = ChatSyncLocalState(dir).get("chat-1")
        assertEquals(200L, entry.deletedAtMs)
        assertTrue(entry.memoryNotes.isEmpty())
        assertTrue(entry.activityLines.isEmpty())
        assertNull(entry.checkpoint)
        assertEquals("hash-a", entry.ownerUidHash)
        // Directory in place: empty dir restores .bak (pass 5 L1);
        // non-empty dir fails, never rewrites as one entry.
        val file = File(dir, "state.json")
        assertTrue(file.delete())
        assertTrue(file.mkdir())
        assertEquals(200L, ChatSyncLocalState(dir).get("chat-1").deletedAtMs)
        assertTrue(file.delete())
        assertTrue(file.mkdir())
        File(file, "child").writeText("x")
        try {
            ChatSyncLocalState(dir).update("chat-3") { it }
            fail("unreadable sidecar must throw")
        } catch (expected: IOException) {
            // expected
        }
        File(file, "child").delete()
        assertTrue(file.delete())
        // Restore from backup again for the assertions below.
        ChatSyncLocalState(dir).get("chat-1")
        assertEquals(200L, ChatSyncLocalState(dir).get("chat-1").deletedAtMs)
        assertEquals("hash-a", ChatSyncLocalState(dir).get("chat-2").ownerUidHash)
        assertFalse(ChatSyncLocalState(dir).all().containsKey("chat-3"))
    }

    @Test
    fun docIdAvoidsHashCollisionAndReservedNames() {
        val hashedShape = "h-" + "a".repeat(64)
        assertFalse(
            ChatSyncCodec.docIdFor(hashedShape) == hashedShape,
        )
        assertFalse(ChatSyncCodec.docIdFor("__reserved__") == "__reserved__")
        assertEquals("local-abc", ChatSyncCodec.docIdFor("local-abc"))
    }

    @Test
    fun mainDocDecodeRejectsInvalidCountsAndMismatchedId() {
        val snapshot = ChatSnapshot(
            session = Session(
                id = "local-chat-1", title = "T",
                createdAtMs = 100L, updatedAtMs = 500L, messageCount = 1,
            ),
            messages = listOf(message("m-1", "hi")),
            updatedAtMs = 500L,
        )
        val doc = ChatSyncCodec.mainDocToMap(
            uid = "uid-1", snapshot = snapshot, chunkCount = 1,
            contentHash = "a".repeat(64),
            truncatedMessageCount = 0, droppedOlderMessageCount = 0,
        )
        assertTrue(
            ChatSyncCodec.mainDocFromMap(doc, "uid-1", "local-chat-1") != null,
        )
        assertNull(
            ChatSyncCodec.mainDocFromMap(doc, "uid-1", "other-chat"),
        )
        for ((key, value) in listOf(
            "messageCount" to -1L,
            "chunkCount" to 10_000L,
            "updatedAtMs" to -5L,
            "truncatedMessageCount" to 99L,
            "contentHash" to "not-hex",
        )) {
            val bad = LinkedHashMap<String, Any?>(doc)
            bad[key] = value
            assertNull(key, ChatSyncCodec.mainDocFromMap(bad, "uid-1"))
        }
    }

    @Test
    fun oversizedDraftAndActivityNeverEncodeToEmpty() {
        val snapshot = ChatSnapshot(
            session = Session(
                id = "local-chat-1", createdAtMs = 100L,
                updatedAtMs = 500L, messageCount = 0,
            ),
            activity = ChatActivitySummary(
                lines = (1..50).map { "line-$it-" + "x".repeat(500) },
                topTools = (1..10).map { "tool-$it-" + "y".repeat(200) },
            ),
            updatedAtMs = 500L,
            workspaceUi = ChatUiState(
                draft = "ক".repeat(50_000), updatedAtMs = 500L,
            ),
        )
        val doc = ChatSyncCodec.mainDocToMap(
            uid = "uid-1", snapshot = snapshot, chunkCount = 0,
            contentHash = "", truncatedMessageCount = 0,
            droppedOlderMessageCount = 0,
        )
        val uiJson = doc["workspaceUiJson"] as String
        assertFalse(uiJson == "{}")
        val restored = ChatSyncCodec.mainDocFromMap(doc, "uid-1")!!
        assertTrue(restored.workspaceUi!!.draft.isNotEmpty())
        assertTrue(restored.workspaceUi!!.draftTruncated)
        val activityJson = doc["activitySummaryJson"] as String
        assertFalse(activityJson == "{}")
        assertTrue(
            (doc["fileManifestTruncated"] as Boolean) == false,
        )
    }

    @Test
    fun localStateCorruptRestoresFromBackupAndPendingOwnerBlocks() {
        val dir = File(tmp.root, "chat-sync-corrupt")
        val state = ChatSyncLocalState(dir)
        state.update("chat-1") {
            it.copy(ownerUidHash = "hash-a", deletedAtMs = 300L)
        }
        state.update("chat-2") {
            it.copy(pendingOwnerUidHash = "pending-hash")
        }
        File(dir, "state.json").writeText("{torn")
        val reopened = ChatSyncLocalState(dir)
        assertEquals(300L, reopened.get("chat-1").deletedAtMs)
        assertEquals("hash-a", reopened.get("chat-1").ownerUidHash)
        // Pending owner is preserved and blocks other accounts.
        val entry = reopened.get("chat-2")
        assertEquals("pending-hash", entry.pendingOwnerUidHash)
        assertFalse(entry.ownedBy("some-other-uid"))
        // Prune aged tombstones not kept.
        assertEquals(1, reopened.pruneTombstones(1_000L, emptySet()))
        assertEquals(0L, ChatSyncLocalState(dir).get("chat-1").deletedAtMs)
    }

    @Test
    fun futureCloudStampsClampAndPinnedNotesRoundTrip() {
        val future = System.currentTimeMillis() + 365L * 24 * 60 * 60 * 1000
        val snapshot = ChatSnapshot(
            session = Session(
                id = "local-chat-1", createdAtMs = future,
                updatedAtMs = future, messageCount = 0,
            ),
            updatedAtMs = future,
            memoryNotes = listOf(
                ChatMemoryNote(
                    id = "n-1", text = "keep", pinned = true,
                    createdAtMs = future, updatedAtMs = future,
                ),
            ),
            workspaceUi = ChatUiState(draft = "d", updatedAtMs = future),
        )
        val doc = ChatSyncCodec.mainDocToMap(
            uid = "uid-1", snapshot = snapshot, chunkCount = 0,
            contentHash = "", truncatedMessageCount = 0,
            droppedOlderMessageCount = 0,
        )
        val restored = ChatSyncCodec.mainDocFromMap(doc, "uid-1")!!
        val cap = System.currentTimeMillis() + 11L * 60 * 1000
        assertTrue(restored.updatedAtMs <= cap)
        assertTrue(restored.session.createdAtMs <= cap)
        assertTrue(restored.workspaceUi!!.updatedAtMs <= cap)
        assertTrue(restored.memoryNotes[0].updatedAtMs <= cap)
        assertTrue(restored.memoryNotes[0].pinned)
    }

    @Test
    fun staleExtraChunksIgnoredAndSidecarSemanticCorruptionThrowsTwice() {
        val good = ChatSyncCodec.chunkMessages(
            listOf(message("m-1", "hi")),
        ).chunks
        val chunks = listOf(
            ChatSyncCodec.ChunkData(0, "local-chat-1", 500L, good[0]),
            // Stale leftover from a longer history (pass 4 M10).
            ChatSyncCodec.ChunkData(7, "local-chat-1", 100L, "[]"),
        )
        assertEquals(
            good,
            ChatSyncCodec.assembleChunks(
                1, ChatSyncCodec.contentHash(good),
                "local-chat-1", 500L, chunks,
            ),
        )
        val dir = File(tmp.root, "chat-sync-m1")
        dir.mkdirs()
        File(dir, "state.json").writeText("""{"chat-1":"nope"}""")
        repeat(2) {
            try {
                ChatSyncLocalState(dir).get("chat-1")
                fail("semantic corruption must keep throwing")
            } catch (expected: IOException) {
            }
        }
        assertTrue(File(dir, "state.json").isFile)
    }

    @Test
    fun refusedOwnershipIsTypedNotSubstring() {
        val outcome: com.farid.websitebuilder.chat.ChatSyncOutcome =
            com.farid.websitebuilder.chat.ChatSyncOutcome.RefusedOwnership(
                "chat-1", "any wording at all", signedOut = true,
            )
        assertTrue(
            outcome is
                com.farid.websitebuilder.chat.ChatSyncOutcome.RefusedOwnership,
        )
        assertFalse(
            outcome is
                com.farid.websitebuilder.chat.ChatSyncOutcome.Unavailable,
        )
    }

    @Test
    fun mergeDuringPullHonoursSameIdEditDeleteAndAdd() {
        val decision = listOf(
            message("m-1", "old"), message("m-2", "gone"),
            message("m-3", "same"),
        )
        val current = listOf(
            message("m-1", "edited fuller"), message("m-3", "same"),
            message("m-4", "added"),
        )
        val pulled = listOf(
            message("m-1", "old"), message("m-2", "gone"),
            message("m-3", "cloud"),
        )
        val merged = ChatSyncCodec.mergeDuringPull(
            decision, current, pulled, cloudTruncated = false,
        )
        assertEquals(listOf("m-1", "m-3", "m-4"), merged.map { it.id })
        assertEquals("edited fuller", merged[0].content)
        assertEquals("cloud", merged[1].content)
        val notes = ChatSyncCodec.mergeNotesDuringPull(
            decision = listOf(
                ChatMemoryNote(id = "n1", text = "x", updatedAtMs = 1),
            ),
            current = emptyList(),
            pulled = listOf(
                ChatMemoryNote(id = "n1", text = "x", updatedAtMs = 1),
            ),
        )
        assertTrue(notes.isEmpty())
    }

    @Test
    fun futureChunkStampsAssembleAndRawStampPreserved() {
        val future = System.currentTimeMillis() + 365L * 24 * 60 * 60 * 1000
        val good = ChatSyncCodec.chunkMessages(
            listOf(message("m-1", "hi")),
        ).chunks
        val assembled = ChatSyncCodec.assembleChunks(
            1, ChatSyncCodec.contentHash(good), "local-chat-1",
            ChatSyncCodec.clampCloudStamp(future),
            listOf(
                ChatSyncCodec.ChunkData(0, "local-chat-1", future, good[0]),
            ),
        )
        assertEquals(good, assembled)
        assertTrue(
            ChatSyncCodec.clampCloudStamp(future) <=
                System.currentTimeMillis(),
        )
        val doc = ChatSyncCodec.mainDocToMap(
            uid = "uid-1",
            snapshot = ChatSnapshot(
                session = Session(id = "local-chat-1", updatedAtMs = future),
                updatedAtMs = future,
            ),
            chunkCount = 0, contentHash = "",
            truncatedMessageCount = 0, droppedOlderMessageCount = 0,
        )
        val restored = ChatSyncCodec.mainDocFromMap(doc, "uid-1")!!
        assertEquals(future, restored.rawUpdatedAtMs)
        assertTrue(restored.updatedAtMs <= System.currentTimeMillis())
    }

    @Test
    fun failedDeleteStageDistinguishesRetry() {
        val pre = com.farid.websitebuilder.chat.ChatSyncOutcome.Failed(
            "chat-1", "corrupt",
        )
        assertTrue(pre.retryDelete)
        assertFalse(pre.localDeleteApplied)
        val post = com.farid.websitebuilder.chat.ChatSyncOutcome.Failed(
            "chat-1", "push failed", localDeleteApplied = true,
        )
        assertFalse(post.retryDelete)
    }

    @Test
    fun conflictingOwnerStampsRefuseEveryAccount() {
        // Slice J: any foreign stamp refuses — first-stamp-wins
        // let a sidecar naming this account mask a foreign
        // session/workspace stamp.
        assertEquals("", ChatSync.resolveOwnerStamps(listOf("", "")))
        assertEquals(
            "hash-a",
            ChatSync.resolveOwnerStamps(listOf("hash-a", "", "hash-a")),
        )
        val conflict = ChatSync.resolveOwnerStamps(
            listOf("hash-a", "hash-a", "hash-b", ""),
        )
        assertTrue(conflict.isNotBlank())
        assertFalse(conflict == "hash-a")
        assertFalse(conflict == "hash-b")
    }

    @Test
    fun truncatedPullPreservesToolCallsAndAttachmentUris() {
        val localCall = ToolCall(
            id = "tc-1", name = "write_file",
            argumentsJson = "{\"path\":\"index.html\",\"content\":\"full\"}",
            status = ToolCallStatus.SUCCEEDED,
            resultJson = "{\"ok\":true,\"detail\":\"full result\"}",
            summary = "wrote index.html",
        )
        val droppedCall = ToolCall(
            id = "tc-0", name = "read_file",
            argumentsJson = "{\"path\":\"a.txt\"}",
            status = ToolCallStatus.SUCCEEDED,
            resultJson = "{\"ok\":true}",
        )
        val local = listOf(
            message("m-1", "full local text ".repeat(20)).copy(
                toolCalls = listOf(droppedCall, localCall),
                attachments = listOf(
                    Attachment(
                        id = "att-1", name = "photo.png",
                        mimeType = "image/png",
                        uri = "content://media/photo",
                        sizeBytes = 1234L,
                    ),
                    Attachment(
                        id = "att-2", name = "notes.txt",
                        mimeType = "text/plain",
                        uri = "content://media/notes",
                        sizeBytes = 10L,
                    ),
                ),
            ),
        )
        // Cloud copy: content truncated, tc-0 dropped by the cap,
        // tc-1 JSON stubbed, attachment URIs blanked, att-2 dropped.
        val pulled = listOf(
            message("m-1", "full local text").copy(
                toolCalls = listOf(
                    localCall.copy(
                        argumentsJson = ChatSyncCodec.TRUNCATED_JSON_STUB,
                        resultJson = ChatSyncCodec.TRUNCATED_JSON_STUB,
                        summary = "",
                    ),
                ),
                attachments = listOf(
                    Attachment(
                        id = "att-1", name = "photo.png",
                        mimeType = "image/png", uri = "",
                        sizeBytes = 1234L,
                    ),
                ),
            ),
        )
        val merged = ChatSyncCodec.mergePulledMessages(
            local, pulled, cloudTruncated = true,
        )
        assertEquals(local[0].content, merged[0].content)
        assertEquals(
            listOf("tc-0", "tc-1"), merged[0].toolCalls.map { it.id },
        )
        assertEquals(
            localCall.argumentsJson, merged[0].toolCalls[1].argumentsJson,
        )
        assertEquals(
            localCall.resultJson, merged[0].toolCalls[1].resultJson,
        )
        assertEquals(
            listOf("att-1", "att-2"), merged[0].attachments.map { it.id },
        )
        assertEquals("content://media/photo", merged[0].attachments[0].uri)
        // Even an untruncated pull must not blank a local URI.
        val untruncated = ChatSyncCodec.mergePulledMessages(
            local, pulled, cloudTruncated = false,
        )
        assertEquals(
            "content://media/photo", untruncated[0].attachments[0].uri,
        )
    }

    @Test
    fun attachmentPullIsNotSuperset() {
        // Slice J re-audit B1: a pull restores local-only fields
        // (attachment URI blanked cloud-side, summary capped), so
        // the raw merged list differs from the pulled list — but
        // pushing it back would encode to the identical cloud
        // copy. It must not read as a superset (stamp bump +
        // pushback ping-pong on every pull with attachments).
        val local = listOf(
            message("m-1", "see file").copy(
                toolCalls = listOf(
                    ToolCall(
                        id = "tc-1", name = "write_file",
                        argumentsJson = "{}",
                        status = ToolCallStatus.SUCCEEDED,
                        summary = "s".repeat(2_500),
                    ),
                ),
                attachments = listOf(
                    Attachment(
                        id = "att-1", name = "photo.png",
                        mimeType = "image/png",
                        uri = "content://media/photo",
                        sizeBytes = 1234L,
                    ),
                ),
            ),
        )
        val pulled = ChatSyncCodec.messagesFromJson(
            ChatSyncCodec.chunkMessages(local).chunks[0],
            "local-chat-1",
        )
        val merged = ChatSyncCodec.mergePulledMessages(
            local, pulled, cloudTruncated = false,
        )
        // Local-only fields really were restored...
        assertEquals("content://media/photo", merged[0].attachments[0].uri)
        assertEquals(2_500, merged[0].toolCalls[0].summary.length)
        assertTrue(merged != pulled)
        // ...yet the pull is not a superset worth pushing back.
        assertFalse(ChatSyncCodec.isSyncSuperset(merged, pulled))
        // Genuine additions/edits still are supersets.
        assertTrue(
            ChatSyncCodec.isSyncSuperset(
                merged + message("m-2", "added during pull"), pulled,
            ),
        )
        assertTrue(
            ChatSyncCodec.isSyncSuperset(
                listOf(merged[0].copy(content = "edited")), pulled,
            ),
        )
        // Restored truncated content re-encodes to the pulled
        // copy too: no futile pushback.
        val hugeLocal = listOf(message("m-big", "y".repeat(250_000)))
        val hugePulled = ChatSyncCodec.messagesFromJson(
            ChatSyncCodec.chunkMessages(hugeLocal).chunks[0],
            "local-chat-1",
        )
        val hugeMerged = ChatSyncCodec.mergePulledMessages(
            hugeLocal, hugePulled, cloudTruncated = true,
        )
        assertEquals(250_000, hugeMerged[0].content.length)
        assertFalse(ChatSyncCodec.isSyncSuperset(hugeMerged, hugePulled))
        // Same normalisation for notes and the workspace UI slice.
        val fullNote = ChatMemoryNote(
            id = "n-1", text = "n".repeat(20_000), updatedAtMs = 5,
        )
        val cappedNote = fullNote.copy(text = "n".repeat(10_000))
        assertFalse(
            ChatSyncCodec.isNotesSyncSuperset(
                listOf(fullNote), listOf(cappedNote),
            ),
        )
        assertTrue(
            ChatSyncCodec.isNotesSyncSuperset(
                listOf(fullNote, fullNote.copy(id = "n-2")),
                listOf(cappedNote),
            ),
        )
        val pulledUi = ChatUiState(
            draft = "d".repeat(50_000), draftTruncated = true,
            updatedAtMs = 100,
        )
        assertFalse(
            ChatSyncCodec.isUiSyncSuperset(
                pulledUi.copy(draft = "d".repeat(60_000)), pulledUi,
            ),
        )
        assertTrue(
            ChatSyncCodec.isUiSyncSuperset(
                pulledUi.copy(draft = "genuinely different draft"),
                pulledUi,
            ),
        )
    }

    @Test
    fun cloudShortenedSurvivesTruncatedPull() {
        // Slice J re-audit B2: cloudTruncated is chat-level (some
        // other message was cut); it must not make longer-local win
        // per field without truncation evidence for that field, or
        // a cloud edit that shortened a message is reverted.
        val localCall = ToolCall(
            id = "tc-1", name = "write_file",
            argumentsJson = "{\"path\":\"a\",\"content\":\"full body\"}",
            status = ToolCallStatus.SUCCEEDED,
            resultJson = "{\"ok\":true,\"detail\":\"full result\"}",
            summary = "s".repeat(3_000),
            extraContentJson = "{\"sig\":\"abc\"}",
        )
        val evidenceCall = ToolCall(
            id = "tc-3", name = "read_file",
            argumentsJson = "{\"path\":\"b\",\"content\":\"full\"}",
            status = ToolCallStatus.SUCCEEDED,
            resultJson = "{\"ok\":true,\"detail\":\"full\"}",
            summary = "t".repeat(2_500),
            extraContentJson = "e".repeat(20_000),
        )
        val local = listOf(
            message("m-1", "local long body ".repeat(10))
                .copy(toolCalls = listOf(localCall)),
            message("m-3", "full text ".repeat(100))
                .copy(toolCalls = listOf(evidenceCall)),
        )
        val pulled = listOf(
            // Cloud edit shortened everything, no truncation
            // evidence: different body, shorter valid JSON, result
            // and extra payload cleared, summary below the cap.
            message("m-1", "shortened by cloud edit").copy(
                toolCalls = listOf(
                    localCall.copy(
                        argumentsJson = "{\"path\":\"a\"}",
                        resultJson = null,
                        summary = "done",
                        extraContentJson = null,
                    ),
                ),
            ),
            // Genuine truncation evidence: marker + prefix body,
            // stubbed JSON, summary at the cap prefixing local,
            // oversized extra payload dropped cloud-side.
            message(
                "m-3",
                local[1].content.take(500) +
                    ChatSyncCodec.TRUNCATION_MARKER,
            ).copy(
                toolCalls = listOf(
                    evidenceCall.copy(
                        argumentsJson = ChatSyncCodec.TRUNCATED_JSON_STUB,
                        resultJson = ChatSyncCodec.TRUNCATED_JSON_STUB,
                        summary = "t".repeat(2_000),
                        extraContentJson = null,
                    ),
                ),
            ),
        )
        val merged = ChatSyncCodec.mergePulledMessages(
            local, pulled, cloudTruncated = true,
        )
        assertEquals("shortened by cloud edit", merged[0].content)
        assertEquals(
            "{\"path\":\"a\"}", merged[0].toolCalls[0].argumentsJson,
        )
        assertNull(merged[0].toolCalls[0].resultJson)
        assertEquals("done", merged[0].toolCalls[0].summary)
        assertNull(merged[0].toolCalls[0].extraContentJson)
        // Evidence-backed fields still restore the local originals.
        assertEquals(local[1].content, merged[1].content)
        assertEquals(
            evidenceCall.argumentsJson,
            merged[1].toolCalls[0].argumentsJson,
        )
        assertEquals(
            evidenceCall.resultJson, merged[1].toolCalls[0].resultJson,
        )
        assertEquals(
            evidenceCall.summary, merged[1].toolCalls[0].summary,
        )
        assertEquals(
            evidenceCall.extraContentJson,
            merged[1].toolCalls[0].extraContentJson,
        )
    }

    @Test
    fun truncatedNotesPullUnionsAndFlags() {
        val localNote = ChatMemoryNote(
            id = "n-local", text = "only local", updatedAtMs = 5,
        )
        val fullNote = ChatMemoryNote(
            id = "n-1", text = "full note text ".repeat(10),
            updatedAtMs = 5,
        )
        val pulledNote = fullNote.copy(text = "full note text")
        val merged = ChatSyncCodec.mergeNotesDuringPull(
            decision = listOf(localNote, fullNote),
            current = listOf(localNote, fullNote),
            pulled = listOf(pulledNote),
            cloudTruncated = true,
        )
        assertEquals(
            setOf("n-local", "n-1"), merged.map { it.id }.toSet(),
        )
        assertEquals(
            fullNote.text, merged.first { it.id == "n-1" }.text,
        )
        // The encoder flags a capped notes slice in the main doc.
        val snapshot = ChatSnapshot(
            session = Session(id = "local-chat-1", updatedAtMs = 20),
            memoryNotes = listOf(
                ChatMemoryNote(
                    id = "n-big", text = "x".repeat(20_000),
                    updatedAtMs = 15,
                ),
            ),
            updatedAtMs = 20,
        )
        val doc = ChatSyncCodec.mainDocToMap(
            uid = "uid-1", snapshot = snapshot, chunkCount = 0,
            contentHash = "", truncatedMessageCount = 0,
            droppedOlderMessageCount = 0,
        )
        assertEquals(true, doc["memoryNotesTruncated"])
        val restored = ChatSyncCodec.mainDocFromMap(doc, "uid-1")!!
        assertTrue(restored.notesTruncated)
    }

}
