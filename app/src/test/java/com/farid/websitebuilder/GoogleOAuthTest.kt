package com.farid.websitebuilder

import com.farid.websitebuilder.connectors.Connectors
import com.farid.websitebuilder.connectors.RefreshFailure
import com.farid.websitebuilder.connectors.accessTokenNeedsRefresh
import com.farid.websitebuilder.connectors.classifyRefreshFailure
import com.farid.websitebuilder.connectors.googleRedirectUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic tests for the Google connector OAuth fix: reversed-client-ID
 * redirect derivation, refresh-on-expiry decision, and refresh-failure
 * classification. The HTTP/store paths need Android + network and are
 * not exercised here. All client ids below are fake fixtures.
 */
class GoogleRedirectUriTest {

    private val clientId = "123456789012-abc123def456.apps.googleusercontent.com"

    @Test
    fun `google redirect is reversed client id with connector path`() {
        assertEquals(
            "com.googleusercontent.apps.123456789012-abc123def456:/oauth2redirect/gmail",
            googleRedirectUri(clientId, "gmail"),
        )
        assertEquals(
            "com.googleusercontent.apps.123456789012-abc123def456:/oauth2redirect/google_drive",
            Connectors.GOOGLE_DRIVE.redirectUriFor(clientId),
        )
    }

    @Test
    fun `malformed client ids derive no redirect`() {
        assertNull(googleRedirectUri(null, "gmail"))
        assertNull(googleRedirectUri("", "gmail"))
        assertNull(googleRedirectUri("not-a-google-client-id", "gmail"))
        assertNull(googleRedirectUri("123.apps.googleusercontent.com.evil.example", "gmail"))
        assertNull(googleRedirectUri(".apps.googleusercontent.com", "gmail"))
        assertNull(googleRedirectUri("123 456.apps.googleusercontent.com", "gmail"))
        assertNull(googleRedirectUri("123/456.apps.googleusercontent.com", "gmail"))
    }

    @Test
    fun `non-google connectors keep their registered scheme`() {
        assertEquals(
            "websitebuilder://oauth/facebook_page",
            Connectors.FACEBOOK_PAGE.redirectUriFor("any-app-id"),
        )
        assertTrue(Connectors.GMAIL.isGoogle)
        assertTrue(Connectors.GOOGLE_CALENDAR.isGoogle)
        assertTrue(Connectors.GOOGLE_DRIVE.isGoogle)
        assertFalse(Connectors.FACEBOOK_PAGE.isGoogle)
    }
}

class GoogleRefreshDecisionTest {

    @Test
    fun `expired or expiring within skew needs refresh`() {
        val now = 1_000_000L
        assertTrue(accessTokenNeedsRefresh(expiresAtEpochMs = now - 1, nowEpochMs = now))
        assertTrue(accessTokenNeedsRefresh(expiresAtEpochMs = now + 30_000, nowEpochMs = now))
        assertFalse(accessTokenNeedsRefresh(expiresAtEpochMs = now + 3_600_000, nowEpochMs = now))
    }

    @Test
    fun `unknown expiry does not force refresh, 401 retry is the backstop`() {
        assertFalse(accessTokenNeedsRefresh(expiresAtEpochMs = 0L, nowEpochMs = 1_000_000L))
    }

    @Test
    fun `invalid_grant means reconnect, config and transient keep credential`() {
        assertEquals(RefreshFailure.RECONNECT, classifyRefreshFailure(400, "invalid_grant"))
        assertEquals(RefreshFailure.CONFIG, classifyRefreshFailure(401, "invalid_client"))
        assertEquals(RefreshFailure.CONFIG, classifyRefreshFailure(400, "unauthorized_client"))
        assertEquals(RefreshFailure.TRANSIENT, classifyRefreshFailure(503, null))
        assertEquals(RefreshFailure.TRANSIENT, classifyRefreshFailure(429, null))
        assertEquals(RefreshFailure.RECONNECT, classifyRefreshFailure(400, "invalid_request"))
    }
}
