package com.farid.websitebuilder

import com.farid.websitebuilder.bg.ResumeNonceStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Resume-nonce gate: exported MainActivity must not trust the
 * `bg_resume_job` extra alone (any app can send it). Only the
 * unguessable nonce minted app-side into the resume prompt's
 * FLAG_IMMUTABLE PendingIntent may resume agent work.
 */
class ResumeNonceTest {

    private val now = 1_700_000_000_000L
    private val nonce = "a".repeat(64)

    private fun stored(vararg entries: Pair<Long, String>): String =
        ResumeNonceStore.encode(entries.toList())

    @Test
    fun mintedNonceVerifies() {
        val stored = stored(now to ResumeNonceStore.hash(nonce))
        assertTrue(ResumeNonceStore.matches(stored, nonce, now))
        // Stored value is the hash only, never the nonce itself.
        assertFalse(stored.contains(nonce))
        assertEquals(64, ResumeNonceStore.hash(nonce).length)
    }

    @Test
    fun forgedOrMissingNonceFailsClosed() {
        val stored = stored(now to ResumeNonceStore.hash(nonce))
        assertFalse(ResumeNonceStore.matches(stored, "b".repeat(64), now))
        assertFalse(ResumeNonceStore.matches(stored, "", now))
        assertFalse(ResumeNonceStore.matches(stored, null, now))
        assertFalse(ResumeNonceStore.matches(null, nonce, now))
        assertFalse(ResumeNonceStore.matches("", nonce, now))
        assertFalse(ResumeNonceStore.matches("garbage", nonce, now))
        assertFalse(ResumeNonceStore.matches("notanumber:xyz", nonce, now))
    }

    @Test
    fun expiredOrFutureNonceFailsClosed() {
        val stored = stored(now to ResumeNonceStore.hash(nonce))
        assertTrue(
            ResumeNonceStore.matches(stored, nonce, now + ResumeNonceStore.TTL_MS)
        )
        assertFalse(
            ResumeNonceStore.matches(stored, nonce, now + ResumeNonceStore.TTL_MS + 1)
        )
        assertFalse(ResumeNonceStore.matches(stored, nonce, now - 1))
    }

    @Test
    fun multipleLivePromptsForOneJobAllVerify() {
        // Local resume prompt + push prompt are distinct
        // PendingIntents for the same job; minting one must not
        // invalidate the other.
        val other = "c".repeat(64)
        val stored = stored(
            now to ResumeNonceStore.hash(nonce),
            now + 1_000 to ResumeNonceStore.hash(other),
        )
        assertTrue(ResumeNonceStore.matches(stored, nonce, now + 2_000))
        assertTrue(ResumeNonceStore.matches(stored, other, now + 2_000))
    }
}
