package com.farid.websitebuilder

import com.farid.websitebuilder.browser.BrowserController
import com.farid.websitebuilder.core.App
import com.farid.websitebuilder.core.Wiring
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic coverage for the bug-fix pass: active-content MIME
 * download refusals, the download anti-abuse guard, live-turn
 * dedupe clearing after a terminal failure, and the slice
 * per-round tool-call cap constant.
 */
class BugFixPassTest {

    @Test
    fun `renamed active content mime types are refused`() {
        // Innocent filename, active MIME: refused on MIME alone.
        for (mime in listOf(
            "text/html",
            "text/html; charset=utf-8",
            "application/xhtml+xml",
            "image/svg+xml",
            "text/javascript",
            "application/javascript",
            "application/x-javascript",
            " TEXT/HTML ",
        )) {
            assertTrue(
                mime,
                BrowserController.isExecutableDownload("photo.jpg", mime),
            )
        }
        assertFalse(
            BrowserController.isExecutableDownload("photo.jpg", "image/jpeg"),
        )
        assertFalse(
            BrowserController.isExecutableDownload("notes.txt", "text/plain"),
        )
        assertFalse(
            BrowserController.isExecutableDownload("doc.pdf", "application/pdf"),
        )
    }

    @Test
    fun `download guard enforces origin cooldown and session cap`() {
        val guard = BrowserController.Companion.DownloadGuard()
        // First download from an origin proceeds.
        assertNull(guard.tryAcquire("https://a.example", 1L, 10_000L))
        // Same origin inside the 5s cooldown is refused.
        assertNotNull(guard.tryAcquire("https://a.example", 1L, 12_000L))
        // A different origin is not cooled down.
        assertNull(guard.tryAcquire("https://b.example", 1L, 12_000L))
        // Same origin after the cooldown proceeds again.
        assertNull(guard.tryAcquire("https://a.example", 1L, 15_000L))
    }

    @Test
    fun `download guard caps session total and resets on epoch change`() {
        val guard = BrowserController.Companion.DownloadGuard()
        var now = 0L
        repeat(BrowserController.MAX_DOWNLOADS_PER_SESSION) { i ->
            now += BrowserController.DOWNLOAD_ORIGIN_COOLDOWN_MS
            assertNull(
                "download $i",
                guard.tryAcquire("https://a.example", 7L, now),
            )
        }
        now += BrowserController.DOWNLOAD_ORIGIN_COOLDOWN_MS
        assertNotNull(guard.tryAcquire("https://a.example", 7L, now))
        // New session epoch (account switch): counters reset.
        assertNull(guard.tryAcquire("https://a.example", 8L, now))
    }

    @Test
    fun `live turn dedupe clears only the exact failed record`() {
        val session = "bugfix-pass-session"
        val spoken = "একই কথা আবার বলছি"
        val first = App.liveClientTurnId(session, spoken)
        // Inside the window the same utterance dedupes.
        assertEquals(first, App.liveClientTurnId(session, spoken))
        // Clearing with a foreign id must not drop the record.
        App.clearLiveTurnDedupe(session, spoken, "not-the-turn-id")
        assertEquals(first, App.liveClientTurnId(session, spoken))
        // Clearing the exact record (terminal error) frees the retry.
        App.clearLiveTurnDedupe(session, spoken, first)
        val retry = App.liveClientTurnId(session, spoken)
        assertNotEquals(first, retry)
        // Clean up so no state leaks into other tests.
        App.clearLiveTurnDedupe(session, spoken, retry)
    }

    @Test
    fun `slice tool call cap matches main engine default`() {
        assertEquals(16, Wiring.MAX_SLICE_TOOL_CALLS_PER_ROUND)
    }
}
