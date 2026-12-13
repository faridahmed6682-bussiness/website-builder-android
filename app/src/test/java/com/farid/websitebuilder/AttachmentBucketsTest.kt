package com.farid.websitebuilder

import com.farid.websitebuilder.ui.AttachmentBuckets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for ui/AttachmentBuckets.kt — the per-chat swap rule
 * behind the composer "+" attachments. A file picked in chat A must
 * stash when chat B opens, never appear in B, and come back in pick
 * order when A reopens.
 */
class AttachmentBucketsTest {

    @Test
    fun `attachments stash on switch and restore on return`() {
        val buckets = AttachmentBuckets<String>()
        buckets.switchTo("chat-a")
        buckets.current().addAll(listOf("photo.jpg", "notes.pdf"))

        buckets.switchTo("chat-b")
        assertFalse(buckets.hasPending())
        assertEquals(emptyList<String>(), buckets.peek("chat-b"))
        assertEquals(listOf("photo.jpg", "notes.pdf"), buckets.peek("chat-a"))

        buckets.current().add("b-only.txt")
        buckets.switchTo("chat-a")
        assertTrue(buckets.hasPending())
        assertEquals(listOf("photo.jpg", "notes.pdf"), buckets.peek("chat-a"))
        assertEquals(listOf("b-only.txt"), buckets.peek("chat-b"))
    }

    @Test
    fun `same-chat reselection keeps pending files`() {
        val buckets = AttachmentBuckets<String>()
        buckets.switchTo("chat-a")
        buckets.current().add("photo.jpg")
        buckets.switchTo("chat-a")
        assertEquals(listOf("photo.jpg"), buckets.peek("chat-a"))
    }

    @Test
    fun `async completion lands in its own chat after a switch`() {
        val buckets = AttachmentBuckets<String>()
        buckets.switchTo("chat-a")
        // Import/send captured chat-a, then the user switched away.
        buckets.switchTo("chat-b")
        buckets.forChat("chat-a").add("late-import.jpg")
        assertFalse(buckets.hasPending())
        assertTrue(buckets.hasPending("chat-a"))
        buckets.switchTo("chat-a")
        assertEquals(listOf("late-import.jpg"), buckets.peek("chat-a"))
    }

    @Test
    fun `removeFrom only touches that chat`() {
        val buckets = AttachmentBuckets<String>()
        buckets.switchTo("chat-a")
        buckets.current().addAll(listOf("a1", "a2"))
        buckets.forChat("chat-b").add("b1")
        buckets.removeFrom("chat-a", listOf("a1", "a2"))
        assertFalse(buckets.hasPending("chat-a"))
        assertEquals(listOf("b1"), buckets.peek("chat-b"))
    }

    @Test
    fun `discard returns only the deleted chat's files`() {
        val buckets = AttachmentBuckets<String>()
        buckets.switchTo("chat-a")
        buckets.current().add("a1")
        buckets.forChat("chat-b").addAll(listOf("b1", "b2"))
        assertEquals(listOf("b1", "b2"), buckets.discard("chat-b"))
        assertFalse(buckets.hasPending("chat-b"))
        assertEquals(listOf("a1"), buckets.peek("chat-a"))
        assertEquals(emptyList<String>(), buckets.discard("chat-b"))
        assertEquals(emptyList<String>(), buckets.discard("never-seen"))
    }

    @Test
    fun `peek and hasPending do not create buckets`() {
        val buckets = AttachmentBuckets<String>()
        assertEquals("", buckets.currentChatId)
        assertFalse(buckets.hasPending())
        assertFalse(buckets.hasPending("chat-a"))
        assertEquals(emptyList<String>(), buckets.peek("chat-a"))
        // Still nothing pending after the lookups above.
        buckets.switchTo("chat-a")
        assertFalse(buckets.hasPending())
    }
}
