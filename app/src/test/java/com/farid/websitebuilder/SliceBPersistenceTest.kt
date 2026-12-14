package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.SliceState
import com.farid.websitebuilder.agents.SliceStatus
import com.farid.websitebuilder.chat.ChatWorkspaceStore
import com.farid.websitebuilder.chat.WorkspaceActivityEntry
import com.farid.websitebuilder.core.Attachment
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.ui.AttachmentPicker
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Slice B wiring: SliceState carries its chat, persists into the
 * chat workspace (subagents + activity), restores per chat, and
 * pending-attachment manifests round-trip. Pure JVM.
 */
class SliceBPersistenceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun slice(
        id: String = "s1",
        sessionId: String = "chat-a",
        status: SliceStatus = SliceStatus.DONE,
    ) = SliceState(
        id = id,
        role = AgentRole.CODER,
        title = "Build the shop",
        status = status,
        detail = "writing files",
        currentTool = "write_file",
        filesTotal = 3,
        filesDone = 2,
        startedAtMs = 1_000L,
        finishedAtMs = 2_000L,
        summary = "done summary",
        trainsOnPrompts = true,
        batchId = "chat-a-run1",
        sessionId = sessionId,
    )

    @Test
    fun `feed filter keeps only the open chat's slices`() {
        val states = listOf(
            slice(id = "s1", sessionId = "chat-a"),
            slice(id = "s2", sessionId = "chat-b"),
            slice(id = "s3", sessionId = ""),
        )
        assertEquals(
            listOf("s1"),
            Wiring.sliceStatesForSession(states, "chat-a").map { it.id },
        )
        assertTrue(Wiring.sliceStatesForSession(states, "").isEmpty())
    }

    @Test
    fun `slice state round-trips through the workspace record`() {
        val original = slice()
        val restored = Wiring.workspaceSubagentToSliceState(
            Wiring.sliceStateToWorkspaceSubagent(original),
        )
        assertEquals(original.id, restored.id)
        assertEquals(original.sessionId, restored.sessionId)
        assertEquals(original.batchId, restored.batchId)
        assertEquals(original.qualifiedId, restored.qualifiedId)
        assertEquals(original.role, restored.role)
        assertEquals(original.status, restored.status)
        assertEquals(original.title, restored.title)
        assertEquals(original.detail, restored.detail)
        assertEquals(original.currentTool, restored.currentTool)
        assertEquals(original.filesTotal, restored.filesTotal)
        assertEquals(original.filesDone, restored.filesDone)
        assertEquals(original.startedAtMs, restored.startedAtMs)
        assertEquals(original.finishedAtMs, restored.finishedAtMs)
        assertEquals(original.summary, restored.summary)
        assertEquals(original.trainsOnPrompts, restored.trainsOnPrompts)
    }

    @Test
    fun `activity mapping folds merging and deferred`() {
        assertEquals(
            WorkspaceActivityEntry.STATUS_RUNNING,
            Wiring.sliceStateToWorkspaceActivity(
                slice(status = SliceStatus.MERGING),
            ).status,
        )
        assertEquals(
            WorkspaceActivityEntry.STATUS_QUEUED,
            Wiring.sliceStateToWorkspaceActivity(
                slice(status = SliceStatus.DEFERRED),
            ).status,
        )
        assertEquals(
            WorkspaceActivityEntry.STATUS_INTERRUPTED,
            Wiring.sliceStateToWorkspaceActivity(
                slice(status = SliceStatus.INTERRUPTED),
            ).status,
        )
    }

    @Test
    fun `persisted slices survive a fresh store and stay per chat`() {
        fun store() = ChatWorkspaceStore(
            File(tmp.root, "projects"),
            File(tmp.root, "chat-workspaces"),
        )
        val row = Wiring.sliceStateToWorkspaceSubagent(slice())
        val entry = Wiring.sliceStateToWorkspaceActivity(slice())
        store().saveSubagents("chat-a", listOf(row))
        store().saveActivity("chat-a", listOf(entry))

        val reopened = store()
        val subagents = reopened.subagents("chat-a")
        assertEquals(1, subagents.size)
        assertEquals("chat-a-run1", subagents.single().batchId)
        assertTrue(subagents.single().trainsOnPrompts)
        assertEquals(
            "s1",
            Wiring.workspaceSubagentToSliceState(subagents.single()).id,
        )
        assertEquals(1, reopened.activity("chat-a").size)
        assertTrue(reopened.subagents("chat-b").isEmpty())
        assertTrue(reopened.activity("chat-b").isEmpty())
    }

    @Test
    fun `pending manifest round-trips and rejects garbage`() {
        val items = listOf(
            Attachment(
                id = "id-1",
                name = "photo.jpg",
                mimeType = "image/jpeg",
                uri = "/files/chat-workspaces/chat-a/" +
                    "pending-attachments/id-1-photo.jpg",
                sizeBytes = 12_345L,
            ),
            Attachment(
                id = "id-2",
                name = "notes.txt",
                mimeType = "text/plain",
                uri = "/files/projects/chat-a/attachments/id-2-notes.txt",
                sizeBytes = 42L,
            ),
        )
        assertEquals(
            items,
            AttachmentPicker.decodePendingManifest(
                AttachmentPicker.encodePendingManifest(items),
            ),
        )
        assertTrue(
            AttachmentPicker.decodePendingManifest("not json").isEmpty(),
        )
        assertTrue(
            AttachmentPicker.decodePendingManifest(
                """{"items":[{"id":"","name":"x","path":"/y"}]}""",
            ).isEmpty(),
        )
    }
}
