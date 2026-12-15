package com.farid.websitebuilder

import com.farid.websitebuilder.bg.GeminiLiveProtocol
import com.farid.websitebuilder.connectors.MAX_IMPORT_TOTAL_INFLATED_BYTES
import com.farid.websitebuilder.connectors.parseGitHubZipball
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Memory/OOM caps: H2 (GeminiLiveClient frame/transcript/
 * playback/tool-job bounds) and M2 (GitHub zipball scan abort
 * at the entry cap + total-inflated budget, counting discarded
 * entries instead of inflating them uncounted via nextEntry).
 */
class MemoryCapsH2M2Test {

    // --- H2 pure caps -------------------------------------------------

    @Test
    fun transcriptAppendIsCappedHeadKept() {
        val buf = StringBuilder()
        assertTrue(GeminiLiveProtocol.appendCapped(buf, "hello ", cap = 10))
        // Only the room-sized slice of a huge chunk is copied.
        assertTrue(
            GeminiLiveProtocol.appendCapped(buf, "x".repeat(100_000), cap = 10),
        )
        assertEquals("hello xxxx", buf.toString())
        // Full buffer: further chunks dropped, nothing grows.
        assertFalse(GeminiLiveProtocol.appendCapped(buf, "more", cap = 10))
        assertEquals(10, buf.length)
        assertEquals(16_000, GeminiLiveProtocol.MAX_TRANSCRIPT_CHARS)
    }

    @Test
    fun playbackReservationBoundsQueuedBytes() {
        val queued = AtomicInteger(0)
        val cap = GeminiLiveProtocol.MAX_QUEUED_PCM_BYTES
        // ~8 s of 24 kHz 16-bit mono, not unbounded.
        assertEquals(24_000 * 2 * 8, cap)
        assertTrue(GeminiLiveProtocol.tryReserve(queued, cap - 10, cap))
        assertFalse(GeminiLiveProtocol.tryReserve(queued, 11, cap))
        assertTrue(GeminiLiveProtocol.tryReserve(queued, 10, cap))
        assertFalse(GeminiLiveProtocol.tryReserve(queued, 1, cap))
        // A single chunk larger than the whole queue never queues.
        assertFalse(
            GeminiLiveProtocol.tryReserve(AtomicInteger(0), cap + 1, cap),
        )
        assertFalse(GeminiLiveProtocol.tryReserve(queued, 0, cap))
        // Release (chunk played/dropped) frees room again.
        queued.addAndGet(-cap)
        assertTrue(GeminiLiveProtocol.tryReserve(queued, 100, cap))
    }

    @Test
    fun toolJobReservationBoundsQueuedJobs() {
        val jobs = AtomicInteger(0)
        val cap = GeminiLiveProtocol.MAX_QUEUED_TOOL_JOBS
        repeat(cap) {
            assertTrue(GeminiLiveProtocol.tryReserve(jobs, 1, cap))
        }
        assertFalse(GeminiLiveProtocol.tryReserve(jobs, 1, cap))
        jobs.decrementAndGet()
        assertTrue(GeminiLiveProtocol.tryReserve(jobs, 1, cap))
    }

    @Test
    fun frameCapsAreBounded() {
        assertEquals(1_000_000, GeminiLiveProtocol.MAX_MESSAGE_CHARS)
        assertTrue(GeminiLiveProtocol.MAX_PARTS_PER_FRAME in 1..64)
        assertTrue(GeminiLiveProtocol.MAX_FUNCTION_CALLS_PER_FRAME in 1..8)
        assertTrue(GeminiLiveProtocol.MAX_CANCELLATION_IDS_PER_FRAME in 1..128)
        assertTrue(
            GeminiLiveProtocol.MAX_PCM_BASE64_CHARS <
                GeminiLiveProtocol.MAX_MESSAGE_CHARS,
        )
    }

    // --- M2 zipball scan abort ----------------------------------------

    private fun zipOf(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun textZip(
        entries: List<Pair<String, String>>,
    ): ByteArray = zipOf(
        entries.map { (n, c) -> n to c.toByteArray(Charsets.UTF_8) },
    )

    @Test
    fun zipballNormalScanNotTruncated() {
        val bundle = parseGitHubZipball(
            textZip(
                listOf(
                    "o-r-abc/a.txt" to "hi",
                    "o-r-abc/.env" to "SECRET=x",
                    "o-r-abc/b.txt" to "yo",
                ),
            ),
        )
        assertFalse(bundle.truncated)
        assertEquals(listOf("a.txt", "b.txt"), bundle.files.map { it.path })
        assertEquals(1, bundle.skippedSecret)
        assertTrue(MAX_IMPORT_TOTAL_INFLATED_BYTES > 0)
    }

    @Test
    fun zipballAbortsAtEntryScanCapTruncated() {
        val many = (0 until 10).map { i ->
            "o-r-abc/f$i.txt" to "x"
        }
        val bundle = parseGitHubZipball(
            textZip(many),
            maxEntriesScanned = 3,
        )
        // Scan stops at the cap: 3 kept, the 4th entry trips the
        // abort, the remaining 6 are never scanned or counted.
        assertTrue(bundle.truncated)
        assertEquals(3, bundle.files.size)
        assertEquals(1, bundle.skippedTooLarge)
        assertTrue(
            bundle.skippedExamples.any { "truncated" in it },
        )
    }

    @Test
    fun zipballInflatedCapCountsDiscardedSecretEntries() {
        // Skipped entries still inflate: two 100 KB secret files
        // against a 150 KB inflated budget abort the scan before
        // the good file after them is ever reached.
        val secret = ByteArray(100_000) { 'a'.code.toByte() }
        val bundle = parseGitHubZipball(
            zipOf(
                listOf(
                    "o-r-abc/.env" to secret,
                    "o-r-abc/.env.local" to secret,
                    "o-r-abc/good.txt" to "hi".toByteArray(),
                ),
            ),
            maxTotalInflatedBytes = 150_000,
        )
        assertTrue(bundle.truncated)
        assertEquals(2, bundle.skippedSecret)
        assertTrue(bundle.files.isEmpty())
    }

    @Test
    fun zipballInflatedCapAbortsOnTooLargeRemainder() {
        // A too-large entry's unread remainder is discarded
        // counted; crossing the inflated budget there aborts
        // instead of nextEntry inflating the rest uncounted.
        val big = ByteArray(300_000) { 'a'.code.toByte() }
        val bundle = parseGitHubZipball(
            zipOf(
                listOf(
                    "o-r-abc/big.txt" to big,
                    "o-r-abc/small.txt" to "hi".toByteArray(),
                ),
            ),
            maxTotalInflatedBytes = 100_000,
        )
        assertTrue(bundle.truncated)
        assertEquals(1, bundle.skippedTooLarge)
        assertTrue(bundle.files.isEmpty())
    }

    @Test
    fun zipballSmallSkipsWithinInflatedBudgetStillImport() {
        // Discarding small skipped entries within budget must not
        // truncate or block later good files.
        val bundle = parseGitHubZipball(
            textZip(
                listOf(
                    "o-r-abc/.env" to "x".repeat(1_000),
                    "o-r-abc/run.sh" to "y".repeat(1_000),
                    "o-r-abc/good.txt" to "hi",
                ),
            ),
            maxTotalInflatedBytes = 100_000,
        )
        assertFalse(bundle.truncated)
        assertEquals(listOf("good.txt"), bundle.files.map { it.path })
        assertEquals(1, bundle.skippedSecret)
        assertEquals(1, bundle.skippedSensitive)
    }
}
