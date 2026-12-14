package com.farid.websitebuilder

import com.farid.websitebuilder.ui.AttachmentBuckets
import com.farid.websitebuilder.ui.AttachmentPicker
import com.farid.websitebuilder.ui.WorkingDayGroup
import com.farid.websitebuilder.ui.WorkingPanelData
import com.farid.websitebuilder.ui.WorkingTask
import com.farid.websitebuilder.ui.WorkingTaskStatus
import com.farid.websitebuilder.ui.decodeSpaces
import java.util.Calendar
import java.util.TimeZone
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


/** Pass-2 pure-logic tests: blocklist, sanitize, Bengali digits,
 *  WorkingPanelData grouping/share, SideMenu space codec caps. */
class UiRestPureLogicTest {

    @Test
    fun `secret file names are blocked`() {
        for (name in listOf(
            ".env", ".env.local", ".envrc", "envrc", "google-services.json",
            "service-account.json", "my-service-account-key.json",
            "wallet.dat", "id_rsa.txt", "my-credentials.txt",
            "vpn.ovpn", "run.sh", "run.bat", "run.ps1", "app.jar",
            "setup.com", "x.scr", "key.pem", "credentials",
        )) {
            assertTrue(name, AttachmentPicker.isBlockedName(name))
        }
        for (name in listOf("photo.jpg", "notes.txt", "index.html", "app.js")) {
            assertFalse(name, AttachmentPicker.isBlockedName(name))
        }
    }

    @Test
    fun `sanitize truncates on grapheme boundary`() {
        val long = "ক্ষ".repeat(60) + ".txt"
        val safe = AttachmentPicker.sanitizeFileName(long)
        assertTrue(safe.length <= 80)
        assertTrue(safe.endsWith(".txt"))
        assertFalse(safe.dropLast(4).endsWith("্"))
    }

    @Test
    fun `formatSize uses English digits`() {
        assertEquals("512 B", AttachmentPicker.formatSize(512))
        assertTrue(AttachmentPicker.formatSize(10L * 1024 * 1024)
            .startsWith("10.0"))
    }

    @Test
    fun `queued task counts as working`() {
        val queued = WorkingTask(
            id = "1", title = "কাজ", status = WorkingTaskStatus.QUEUED,
        )
        assertTrue(WorkingPanelData.isWorking(listOf(queued), false))
    }

    @Test
    fun `share summary strips newlines and paths`() {
        val task = WorkingTask(
            id = "1",
            title = "কাজ\n/home/user/secret.txt মুছুন",
            status = WorkingTaskStatus.DONE,
            startedAtMs = 1_000L,
            finishedAtMs = 2_000L,
        )
        val text = WorkingPanelData.shareSummaryBn("সহকারী", listOf(task), 3_000L)
        assertFalse(text.contains("/home"))
        assertFalse(text.contains("secret"))
        // Header + counts + one task line only.
        assertEquals(3, text.lines().size)
    }

    @Test
    fun `day group yesterday survives DST spring forward`() {
        val tz = TimeZone.getTimeZone("America/New_York")
        fun at(day: Int, hour: Int, minute: Int): Long {
            val cal = Calendar.getInstance(tz)
            cal.set(2026, Calendar.MARCH, day, hour, minute, 0)
            cal.set(Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }
        // 2026-03-08 is the 23-hour DST day in New York.
        val now = at(9, 0, 30)
        assertEquals(
            WorkingDayGroup.YESTERDAY,
            WorkingPanelData.dayGroupOf(at(8, 0, 30), now, tz),
        )
        assertEquals(
            WorkingDayGroup.EARLIER,
            WorkingPanelData.dayGroupOf(at(7, 23, 30), now, tz),
        )
        // Future timestamps clamp to today / "Just now".
        assertEquals(
            WorkingDayGroup.TODAY,
            WorkingPanelData.dayGroupOf(now + 86_400_000L, now, tz),
        )
        assertEquals(
            "Just now",
            WorkingPanelData.relativeBn(now + 3_600_000L, now, tz),
        )
    }

    @Test
    fun `decodeSpaces caps and dedupes tampered data`() {
        val items = (1..300).joinToString(",") { i ->
            "{\"id\":\"s$i\",\"name\":\"Space $i\"," +
                "\"description\":\"${"x".repeat(500)}\"}"
        }
        val decoded = decodeSpaces("[$items]")
        assertTrue(decoded.size <= 200)
        assertTrue(decoded.all { it.description.length <= 140 })
        val dupes = decodeSpaces(
            "[{\"id\":\"a\",\"name\":\"Shop\"},{\"id\":\"b\"," +
                "\"name\":\"shop\"}]",
        )
        assertEquals(1, dupes.size)
    }
}
