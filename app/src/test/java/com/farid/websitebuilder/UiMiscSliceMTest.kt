package com.farid.websitebuilder

import com.farid.websitebuilder.core.Attachment
import com.farid.websitebuilder.health.HealthEntry
import com.farid.websitebuilder.health.HealthKind
import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.health.HealthStatus
import com.farid.websitebuilder.keys.KeyLimitKind
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStatus
import com.farid.websitebuilder.keys.MaskedKey
import com.farid.websitebuilder.ui.AttachmentBuckets
import com.farid.websitebuilder.ui.AttachmentPicker
import com.farid.websitebuilder.ui.AvatarStore
import com.farid.websitebuilder.ui.buildUsageReport
import com.farid.websitebuilder.ui.callPanelIsNewCall
import com.farid.websitebuilder.ui.filesSaveConflict
import com.farid.websitebuilder.ui.sanitizeLimitRemainingUsd
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Slice M (ui misc) pure-logic tests: attachment ownership exact
 * roots / remove-by-id / manifest validate-then-cap, Files save
 * conflict, Avatar bounded single copy, CallPanel new-call by
 * startedAt, Usage NaN/negative guards.
 */
class UiMiscSliceMTest {

    // ---- Attachment ownership: exact roots only -------------------

    @Test
    fun `attachment ownership requires exact app-private roots`() {
        val root = Files.createTempDirectory("slice-m").toFile()
        try {
            val files = File(root, "files")
            val cache = File(root, "cache")
            fun owned(path: String): Boolean =
                AttachmentPicker.isOwnedAttachmentPath(
                    File(path), files, cache,
                )
            // Exact roots pass.
            assertTrue(
                owned(
                    "${files.path}/chat-workspaces/chat-a/" +
                        "pending-attachments/id-photo.jpg",
                ),
            )
            assertTrue(
                owned("${files.path}/projects/chat-a/attachments/id-photo.jpg"),
            )
            assertTrue(owned("${cache.path}/pending-attachments/id-photo.jpg"))
            // Same folder names elsewhere on disk do not.
            assertFalse(owned("${root.path}/projects/chat-a/attachments/x.jpg"))
            assertFalse(
                owned(
                    "${root.path}/chat-workspaces/chat-a/" +
                        "pending-attachments/x.jpg",
                ),
            )
            // Wrong depth under the real roots does not.
            assertFalse(
                owned("${files.path}/projects/chat-a/sub/attachments/x.jpg"),
            )
            assertFalse(
                owned(
                    "${files.path}/chat-workspaces/chat-a/nested/" +
                        "pending-attachments/x.jpg",
                ),
            )
            assertFalse(owned("${files.path}/projects/attachments/x.jpg"))
            assertFalse(owned("${files.path}/shared_prefs/x.jpg"))
            assertFalse(owned("${cache.path}/other/x.jpg"))
        } finally {
            root.deleteRecursively()
        }
    }

    // ---- Remove by id, not equality --------------------------------

    private data class Chip(val id: String, val thumb: Int = 0)

    @Test
    fun `removeWhere removes replaced copy by id`() {
        val buckets = AttachmentBuckets<Chip>()
        buckets.switchTo("chat-a")
        buckets.current().addAll(listOf(Chip("1"), Chip("2")))
        // Thumbnail decode replaced the instance; the chip still
        // holds the old, non-equal copy.
        buckets.current()[0] = Chip("1", thumb = 99)
        val captured = Chip("1")
        assertEquals(
            1,
            buckets.removeWhere("chat-a") { it.id == captured.id },
        )
        assertEquals(listOf(Chip("2")), buckets.peek("chat-a"))
        // Unknown id / unknown chat remove nothing.
        assertEquals(0, buckets.removeWhere("chat-a") { it.id == "nope" })
        assertEquals(0, buckets.removeWhere("chat-b") { true })
        assertEquals(listOf(Chip("2")), buckets.peek("chat-a"))
    }

    // ---- Manifest: validate-then-cap --------------------------------

    @Test
    fun `manifest decode does not cap before validation`() {
        // Six invalid head entries (blocked names, validated away
        // later) must not crowd out the valid entries behind them:
        // decode returns all, the cap applies to the valid set.
        val items = (1..6).map { i ->
            Attachment(
                id = "bad-$i",
                name = ".env",
                uri = "/files/chat-workspaces/a/pending-attachments/bad-$i",
                sizeBytes = 1L,
            )
        } + (1..3).map { i ->
            Attachment(
                id = "good-$i",
                name = "photo$i.jpg",
                uri = "/files/chat-workspaces/a/pending-attachments/good-$i",
                sizeBytes = 2L,
            )
        }
        val decoded = AttachmentPicker.decodePendingManifest(
            AttachmentPicker.encodePendingManifest(items),
        )
        assertEquals(items.size, decoded.size)
        assertEquals(
            listOf("good-1", "good-2", "good-3"),
            decoded.filter { !AttachmentPicker.isBlockedName(it.name) }
                .take(AttachmentPicker.MAX_ATTACHMENTS)
                .map { it.id },
        )
    }

    // ---- Files save conflict ----------------------------------------

    @Test
    fun `files save conflicts when disk changed under editor`() {
        assertFalse(filesSaveConflict("same", "same"))
        assertFalse(filesSaveConflict("", ""))
        assertTrue(filesSaveConflict("agent rewrote", "opened"))
        assertTrue(filesSaveConflict(null, "opened")) // deleted/non-UTF-8
        assertTrue(filesSaveConflict("opened", ""))
    }

    // ---- Avatar single bounded copy ---------------------------------

    @Test
    fun `avatar copyBounded copies once and refuses oversize`() {
        val out = ByteArrayOutputStream()
        val copied = AvatarStore.copyBounded(
            ByteArrayInputStream(ByteArray(1_000) { 7 }),
            out,
            maxBytes = 1_000L,
        )
        assertEquals(1_000L, copied)
        assertEquals(1_000, out.size())
        assertThrows(AvatarStore.AvatarImportException::class.java) {
            AvatarStore.copyBounded(
                ByteArrayInputStream(ByteArray(1_001)),
                ByteArrayOutputStream(),
                maxBytes = 1_000L,
            )
        }
        assertEquals(
            0L,
            AvatarStore.copyBounded(
                ByteArrayInputStream(ByteArray(0)),
                ByteArrayOutputStream(),
                maxBytes = 1_000L,
            ),
        )
    }

    // ---- CallPanel new call by startedAt ----------------------------

    @Test
    fun `new call is detected by startedAt not only the edge`() {
        // Ordinary start.
        assertTrue(callPanelIsNewCall(false, 0L, true, 100L))
        // Same call, later phase emission.
        assertFalse(callPanelIsNewCall(true, 100L, true, 100L))
        // End+restart missed while backgrounded: still inCall, new
        // startedAt — a genuinely new call.
        assertTrue(callPanelIsNewCall(true, 100L, true, 200L))
        // Call ended / no call.
        assertFalse(callPanelIsNewCall(true, 100L, false, 0L))
        assertFalse(callPanelIsNewCall(false, 0L, false, 0L))
    }

    // ---- Usage NaN / negative guards --------------------------------

    @Test
    fun `usage credit guard rejects NaN infinite and negative`() {
        assertNull(sanitizeLimitRemainingUsd(null))
        assertNull(sanitizeLimitRemainingUsd(Double.NaN))
        assertNull(sanitizeLimitRemainingUsd(Double.POSITIVE_INFINITY))
        assertNull(sanitizeLimitRemainingUsd(-5.0))
        assertEquals(0.0, sanitizeLimitRemainingUsd(0.0)!!, 0.0001)
        assertEquals(4.25, sanitizeLimitRemainingUsd(4.25)!!, 0.0001)
    }

    @Test
    fun `usage report sanitizes corrupt credit and negative uses`() {
        fun status(id: String, uses: Int) = KeyStatus(
            key = MaskedKey(
                id = id,
                provider = KeyProvider.OPENROUTER,
                hint = "hint",
                group = "",
                label = "",
                addedAtMs = 1L,
                disabled = false,
            ),
            usesToday = uses,
            cooldownUntilMs = 0L,
            limitKind = KeyLimitKind.NONE,
            lastUsedAtMs = 0L,
        )
        fun health(id: String, credit: Double) = HealthEntry(
            id = id,
            kind = HealthKind.KEY,
            providerId = "openrouter",
            providerName = "OpenRouter",
            maskedLabel = "hint",
            status = HealthStatus.OK,
            limitRemainingUsd = credit,
            checkedAtMs = -1L,
        )
        val report = buildUsageReport(
            statuses = listOf(
                status("o1", uses = -3),
                status("o2", uses = 2),
                status("o3", uses = 1),
            ),
            health = HealthSnapshot(
                entries = listOf(
                    health("o1", Double.NaN),
                    health("o2", -1.5),
                    health("o3", 2.5),
                ),
                lastRunAtMs = -9L,
            ),
            nowMs = 1_800_000_000_000L,
        )
        val rows = report.providers.single().rows
            .associateBy { it.status.key.id }
        assertNull(rows.getValue("o1").limitRemainingUsd)
        assertNull(rows.getValue("o2").limitRemainingUsd)
        assertEquals(2.5, rows.getValue("o3").limitRemainingUsd!!, 0.0001)
        // Negative uses never drag totals below the real sum.
        assertEquals(3, report.totalUsesToday)
        assertEquals(0L, report.healthLastRunMs)
        assertTrue(
            report.providers.single().groups.all {
                it.usesToday >= 0 && (it.remainingToday ?: 0) >= 0
            },
        )
    }
}
