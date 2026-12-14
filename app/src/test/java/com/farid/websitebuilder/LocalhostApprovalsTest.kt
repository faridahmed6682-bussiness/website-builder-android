package com.farid.websitebuilder

import com.farid.websitebuilder.browser.AllowedSites
import com.farid.websitebuilder.browser.ApprovalsHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalhostApprovalsTest {
    @Test fun loopbackOriginsAlwaysAllowableExactPort() {
        assertEquals("http://127.0.0.1:3000",
            AllowedSites.normaliseOrigin("http://127.0.0.1:3000/path"))
        assertEquals("http://localhost:5173",
            AllowedSites.normaliseOrigin("http://localhost:5173"))
        assertEquals("http://[::ffff:7f00:1]:3000",
            AllowedSites.normaliseOrigin("http://[::ffff:127.0.0.1]:3000"))
        assertEquals("http://[::1]:8080",
            AllowedSites.normaliseOrigin("http://[::1]:8080"))
        assertEquals("http://127.0.0.1",
            AllowedSites.normaliseOrigin("http://127.0.0.1:80"))
    }

    @Test fun lanAndCleartextPublicStillRefused() {
        assertNull(AllowedSites.normaliseOrigin("http://192.168.1.5:3000"))
        assertNull(AllowedSites.normaliseOrigin("http://10.0.0.2"))
        assertNull(AllowedSites.normaliseOrigin("http://example.com"))
        assertNull(AllowedSites.normaliseOrigin("https://example.com:8443"))
        assertNull(AllowedSites.normaliseOrigin("http://127.0.0.1.evil.com:3000"))
        assertNull(AllowedSites.normaliseOrigin("http://0177.0.0.1:3000"))
        assertNull(AllowedSites.normaliseOrigin("http://*.localhost:3000"))
        assertNull(AllowedSites.normaliseOrigin("http://-bad.localhost:3000"))
        assertEquals("http://[::ffff:7f00:1]:3000",
            AllowedSites.normaliseOrigin("http://[::ffff:7f00:0001]:3000"))
        assertNull(AllowedSites.normaliseOrigin("http://[::ffff:7f00:12345]:3000"))
    }

    @Test fun approvalSatisfiedLoopbackExactPortOnly() {
        val allowed = listOf("http://127.0.0.1:3000")
        assertTrue(AllowedSites.approvalSatisfied(
            "http://127.0.0.1:3000/preview", allowed, emptyList()))
        assertFalse(AllowedSites.approvalSatisfied(
            "http://127.0.0.1:4000/preview", allowed, emptyList()))
    }

    @Test fun historyEntryRoundTripAndLabel() {
        val e = ApprovalsHistory.Entry(
            "http://[::ffff:127.0.0.1]:3000",
            ApprovalsHistory.directLabel("http://[::ffff:127.0.0.1]:3000"),
            true, 1_000L)
        assertEquals("Direct connection to [::ffff:127.0.0.1]:3000", e.label)
        assertEquals(e, ApprovalsHistory.decode(ApprovalsHistory.encode(e)))
        assertEquals("now", ApprovalsHistory.relative(1_500L, 1_000L))
        assertEquals("5m ago", ApprovalsHistory.relative(301_000L, 1_000L))
        assertTrue(e.display(1_500L).contains("Site always allowed"))
    }
}
