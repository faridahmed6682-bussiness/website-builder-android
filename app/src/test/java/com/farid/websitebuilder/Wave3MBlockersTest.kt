package com.farid.websitebuilder

import com.farid.websitebuilder.ui.AvatarCache
import com.farid.websitebuilder.ui.FILES_MAX_EDIT_BYTES
import com.farid.websitebuilder.ui.FILES_MAX_SAVE_BYTES
import com.farid.websitebuilder.ui.filesSaveConflict
import com.farid.websitebuilder.ui.readTextBoundedFile
import com.farid.websitebuilder.ui.resolveEditorOpen
import com.farid.websitebuilder.ui.stashAfterSave
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-3 M blockers:
 *  - FilesFragment save trap: save-time re-read bounded by
 *    MAX_SAVE_BYTES (not the smaller edit bound), and a null disk
 *    version re-baselines only via the Bengali conflict card's
 *    positive button, so the approved re-save overwrites/
 *    recreates instead of conflicting forever.
 *  - Draft stash restores its stash-time baseline, so a disk
 *    change made while stashed still conflicts on save.
 *  - AvatarStore: import lock separated from the cache; peek/load
 *    cache access is lock-free with generation invalidation.
 */
class Wave3MBlockersTest {

    // ---- Save trap: bounded read at MAX_SAVE_BYTES ----------------

    @Test
    fun `file grown past edit bound still reads at save bound`() {
        val dir = Files.createTempDirectory("wave3-m").toFile()
        try {
            // Legitimately saved by the editor: >512 KB edit bound,
            // <=2 MB save bound. Re-reading it with the edit bound
            // returned null and trapped every later save.
            val content = "a".repeat((FILES_MAX_EDIT_BYTES + 1024).toInt())
            val file = File(dir, "big.html").apply { writeText(content) }
            assertTrue(FILES_MAX_SAVE_BYTES > FILES_MAX_EDIT_BYTES)
            assertNull(readTextBoundedFile(file, FILES_MAX_EDIT_BYTES))
            assertEquals(
                content,
                readTextBoundedFile(file, FILES_MAX_SAVE_BYTES),
            )
            // Exactly at the save bound reads; one byte over does not.
            val atBound = "b".repeat(FILES_MAX_SAVE_BYTES.toInt())
            file.writeText(atBound)
            assertEquals(
                atBound,
                readTextBoundedFile(file, FILES_MAX_SAVE_BYTES),
            )
            file.writeText(atBound + "b")
            assertNull(readTextBoundedFile(file, FILES_MAX_SAVE_BYTES))
            // Missing / non-UTF-8 / NUL all read as null disk.
            assertNull(
                readTextBoundedFile(File(dir, "gone.txt"), FILES_MAX_SAVE_BYTES),
            )
            file.writeBytes(byteArrayOf(0xC3.toByte(), 0x28))
            assertNull(readTextBoundedFile(file, FILES_MAX_SAVE_BYTES))
            file.writeBytes(byteArrayOf(0x61, 0x00, 0x62))
            assertNull(readTextBoundedFile(file, FILES_MAX_SAVE_BYTES))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `save path re-reads disk with save bound not edit bound`() {
        val source = source("ui/FilesFragment.kt")
        val write = source.substringAfter("private fun writeAtomically(")
            .substringBefore("private fun stashDraftAndCloseEditor")
        // Both conflict checks (before temp write, before rename).
        assertEquals(
            2,
            write.split("readTextBounded(target, MAX_SAVE_BYTES)").size - 1,
        )
        assertFalse(write.contains("readTextBounded(target)"))
    }

    // ---- Save trap: null-disk card-approved recreate ------------

    @Test
    fun `null disk conflicts once then card approval recreates`() {
        // Opened against real content; file deleted under the editor:
        // first save conflicts and warns.
        assertTrue(filesSaveConflict(null, "opened"))
        // The Bengali card's positive button re-baselines onto
        // null, so the approved re-save against the still-missing
        // file is the recreate decision, not another conflict.
        assertFalse(filesSaveConflict(null, null))
        // But if a readable file reappears meanwhile, it conflicts
        // again rather than being silently overwritten.
        assertTrue(filesSaveConflict("agent recreated", null))
        // Unchanged disk never conflicts.
        assertFalse(filesSaveConflict("same", "same"))
        assertTrue(filesSaveConflict("agent rewrote", "opened"))
    }

    @Test
    fun `conflict re-baselines only via Bengali card positive button`() {
        val source = source("ui/FilesFragment.kt")
        // The old guard (`conflictDisk != null`) is what made the
        // null-disk trap permanent.
        assertFalse(source.contains("stillOpen && conflictDisk != null"))
        // No English toast arming a repeat Save tap: overwrite /
        // recreate is decided on the Bengali card.
        assertFalse(source.contains("Tap Save again"))
        assertTrue(source.contains("showSaveConflictDialog"))
        assertTrue(source.contains("হ্যাঁ, ওভাররাইট করুন"))
        assertTrue(source.contains("হ্যাঁ, আবার তৈরি করুন"))
        assertTrue(source.contains("না, বাতিল করুন"))
        assertTrue(source.contains("ডিস্কেরটি রিলোড করুন"))
        // Conflict detection itself must not move the baseline:
        // the handler only shows the card (or toasts when the
        // editor is no longer open).
        val handler = source.substringAfter("if (conflict) {")
            .substringBefore("} else if (ok) {")
        assertFalse(handler.contains("originalContent ="))
        // The first re-baseline sits inside the positive-button
        // handler, after the Bengali overwrite label, and the
        // approved choice re-saves immediately.
        val dialog = source.substringAfter(
            "private fun showSaveConflictDialog(",
        )
        val positive = dialog.indexOf("হ্যাঁ, ওভাররাইট করুন")
        val rebaseline = dialog.indexOf("originalContent = conflictDisk")
        assertTrue(positive >= 0 && rebaseline > positive)
        assertTrue(
            dialog.substring(rebaseline)
                .contains("saveEditingFile()"),
        )
    }

    // ---- Draft stash baseline restore -----------------------------

    @Test
    fun `stashed draft restores stash-time baseline`() {
        // Disk unchanged while stashed: baseline is the disk content,
        // saving the restored draft does not conflict.
        val (baseline1, shown1) = resolveEditorOpen(
            diskContent = "v1",
            stashed = "v1" to "my draft",
            restoreDraft = null,
        )
        assertEquals("v1", baseline1)
        assertEquals("my draft", shown1)
        assertFalse(filesSaveConflict("v1", baseline1))

        // Agent rewrote the file while the draft was stashed: the
        // draft still shows, but the baseline is the stash-time
        // version, so saving conflicts/warns instead of silently
        // overwriting the unseen v2.
        val (baseline2, shown2) = resolveEditorOpen(
            diskContent = "v2 agent",
            stashed = "v1" to "my draft",
            restoreDraft = null,
        )
        assertEquals("v1", baseline2)
        assertEquals("my draft", shown2)
        assertTrue(filesSaveConflict("v2 agent", baseline2))

        // Baseline dropped to cap stash memory (null): first save
        // against readable disk warns; against a deleted file it
        // recreates without a pointless conflict.
        val (baseline3, shown3) = resolveEditorOpen(
            diskContent = "v2 agent",
            stashed = null to "huge draft",
            restoreDraft = null,
        )
        assertNull(baseline3)
        assertEquals("huge draft", shown3)
        assertTrue(filesSaveConflict("v2 agent", baseline3))
        assertFalse(filesSaveConflict(null, baseline3))

        // No stash: plain open. Process-death restore draft keeps
        // the freshly read disk as baseline, as before.
        assertEquals(
            "disk" to "disk",
            resolveEditorOpen("disk", null, null),
        )
        assertEquals(
            "disk" to "restored",
            resolveEditorOpen("disk", "old" to "stashed", "restored"),
        )
    }

    @Test
    fun `stash after save keeps newer draft with null baseline`() {
        assertEquals(
            "saved" to "newer",
            stashAfterSave(null to "newer", "saved"),
        )
        assertNull(stashAfterSave(null to "saved", "saved"))
    }

    // ---- AvatarStore: lock-free cache, separate import lock -------

    @Test
    fun `avatar cache serves only current generation and key`() {
        val cache = AvatarCache<String>()
        assertNull(cache.get("k1"))
        assertNull(cache.peekValue())

        val gen = cache.currentGeneration()
        assertTrue(cache.publish("k1", "bmp1", gen))
        assertEquals("bmp1", cache.get("k1"))
        assertNull(cache.get("other-key"))
        assertEquals("bmp1", cache.peekValue())

        // Import publishes new: old key misses, new value serves,
        // and a load that started before the import cannot
        // republish the old bitmap over it.
        cache.publishNew("k2", "bmp2")
        assertNull(cache.get("k1"))
        assertEquals("bmp2", cache.get("k2"))
        assertFalse(cache.publish("k1", "bmp1-again", gen))
        assertEquals("bmp2", cache.get("k2"))

        // Clear invalidates: nothing serves, in-flight publishes
        // from before the clear are rejected, a fresh load under
        // the new generation can publish again.
        val genBeforeClear = cache.currentGeneration()
        cache.invalidate()
        assertNull(cache.get("k2"))
        assertNull(cache.peekValue())
        assertFalse(cache.publish("k2", "zombie", genBeforeClear))
        assertNull(cache.get("k2"))
        assertTrue(
            cache.publish("k3", "bmp3", cache.currentGeneration()),
        )
        assertEquals("bmp3", cache.get("k3"))
    }

    @Test
    fun `avatar peek and load take no lock, import and clear do`() {
        val source = source("ui/AvatarStore.kt")
        fun bodyOf(signature: String): String =
            source.substringAfter(signature)
                .substringBefore("\n    /**")
                .substringBefore("\n    // ----")
        val peek = bodyOf("fun peekCachedBitmap(")
        assertFalse(peek.contains("importLock"))
        assertFalse(peek.contains("synchronized"))
        val load = bodyOf("fun loadCustomBitmap(")
        assertFalse(load.contains("importLock.lock"))
        assertFalse(load.contains("synchronized"))
        // The single shared lock is gone; mutations use importLock.
        assertFalse(source.contains("private val lock = Any()"))
        assertFalse(source.contains("synchronized(lock)"))
        assertTrue(source.contains("private val importLock = ReentrantLock()"))
        val import = bodyOf("fun importFromUri(")
        assertTrue(import.contains("importLock.lock()"))
        val clear = bodyOf("fun clearAvatar(")
        assertTrue(clear.contains("importLock.lock()"))
        // Corrupt-file heal must not block behind an import.
        assertTrue(source.contains("importLock.tryLock()"))
    }

    private fun source(relative: String): String {
        var dir: File? = File("").absoluteFile
        repeat(5) {
            val current = dir ?: return@repeat
            for (candidate in listOf(
                File(
                    current,
                    "src/main/java/com/farid/websitebuilder/" + relative,
                ),
                File(
                    current,
                    "app/src/main/java/com/farid/websitebuilder/" + relative,
                ),
            )) {
                if (candidate.isFile) return candidate.readText()
            }
            dir = current.parentFile
        }
        error("source not found: $relative")
    }
}
