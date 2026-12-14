package com.farid.websitebuilder

import com.farid.websitebuilder.connectors.WhatsAppPairingState
import com.farid.websitebuilder.connectors.normalizeWhatsAppPhone
import com.farid.websitebuilder.connectors.parseWhatsAppPairingResponse
import com.farid.websitebuilder.connectors.whatsAppPairingStatusLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One-click WhatsApp pairing: pure response parsing + phone
 * normalisation. The core honesty rule under test: nothing except an
 * explicit server "connected" may ever read as connected — a missing
 * endpoint (404, the current deployed server) is ServerUnavailable.
 */
class WhatsAppPairingTest {

    @Test
    fun `missing pairing endpoint is unavailable, never connected`() {
        assertTrue(
            parseWhatsAppPairingResponse(404, null)
                is WhatsAppPairingState.ServerUnavailable,
        )
        assertTrue(
            parseWhatsAppPairingResponse(501, mapOf("error" to "nope"))
                is WhatsAppPairingState.ServerUnavailable,
        )
    }

    @Test
    fun `server connected with phone label`() {
        val state = parseWhatsAppPairingResponse(
            200,
            mapOf(
                "success" to true,
                "state" to "connected",
                "phone" to "8801000000000",
            ),
        )
        assertEquals(
            WhatsAppPairingState.Connected("8801000000000"),
            state,
        )
        assertTrue(whatsAppPairingStatusLine(state).startsWith("✓ Connected"))
    }

    @Test
    fun `jid label is trimmed to the number`() {
        val state = parseWhatsAppPairingResponse(
            200,
            mapOf("state" to "open", "jid" to "8801000000000@s.whatsapp.net"),
        )
        assertEquals(WhatsAppPairingState.Connected("8801000000000"), state)
    }

    @Test
    fun `awaiting code carries the pairing code`() {
        val state = parseWhatsAppPairingResponse(
            200,
            mapOf(
                "success" to true,
                "state" to "awaiting_code",
                "pairingCode" to "ABCD-1234",
            ),
        )
        assertEquals(
            WhatsAppPairingState.AwaitingCode("ABCD-1234", qrOnly = false),
            state,
        )
    }

    @Test
    fun `qr-only reply is flagged, not faked as a code`() {
        val state = parseWhatsAppPairingResponse(
            200,
            mapOf("state" to "pairing", "qr" to "2@abc,def"),
        )
        assertEquals(
            WhatsAppPairingState.AwaitingCode(null, qrOnly = true),
            state,
        )
    }

    @Test
    fun `not connected and boolean forms`() {
        assertEquals(
            WhatsAppPairingState.NotConnected,
            parseWhatsAppPairingResponse(200, mapOf("state" to "not_connected")),
        )
        assertEquals(
            WhatsAppPairingState.NotConnected,
            parseWhatsAppPairingResponse(200, mapOf("connected" to false)),
        )
        assertTrue(
            parseWhatsAppPairingResponse(200, mapOf("connected" to true))
                is WhatsAppPairingState.Connected,
        )
    }

    @Test
    fun `unknown or failed replies never read as connected`() {
        assertTrue(
            parseWhatsAppPairingResponse(200, mapOf("state" to "banana"))
                is WhatsAppPairingState.Failed,
        )
        assertTrue(
            parseWhatsAppPairingResponse(200, emptyMap())
                is WhatsAppPairingState.Failed,
        )
        assertTrue(
            parseWhatsAppPairingResponse(200, null)
                is WhatsAppPairingState.Failed,
        )
        assertTrue(
            parseWhatsAppPairingResponse(
                200,
                mapOf("success" to false, "error" to "pairing disabled"),
            ) is WhatsAppPairingState.Failed,
        )
        assertTrue(
            parseWhatsAppPairingResponse(500, null)
                is WhatsAppPairingState.Failed,
        )
    }

    @Test
    fun `auth failure asks for sign-in`() {
        val state = parseWhatsAppPairingResponse(401, null)
        assertTrue(state is WhatsAppPairingState.Failed)
        assertTrue(
            (state as WhatsAppPairingState.Failed).message.contains("Sign in"),
        )
    }

    @Test
    fun `phone normalisation matches wa-me rules`() {
        assertEquals("8801000000000", normalizeWhatsAppPhone("+880 1000-000000"))
        assertEquals("8801000000000", normalizeWhatsAppPhone("008801000000000"))
        assertEquals("", normalizeWhatsAppPhone("  "))
        assertEquals("", normalizeWhatsAppPhone(null))
        assertNull(normalizeWhatsAppPhone("01000000000"))
        assertNull(normalizeWhatsAppPhone("+880abc1000000000"))
        assertNull(normalizeWhatsAppPhone("123"))
        assertNull(normalizeWhatsAppPhone("1234567890123456"))
    }

    @Test
    fun `status lines stay honest`() {
        assertTrue(
            whatsAppPairingStatusLine(
                WhatsAppPairingState.ServerUnavailable("x"),
            ).startsWith("Not connected"),
        )
        assertTrue(
            whatsAppPairingStatusLine(WhatsAppPairingState.NotConnected)
                .contains("Connect WhatsApp"),
        )
    }

    @Test
    fun `plus sign only as international prefix`() {
        assertNull(normalizeWhatsAppPhone("880+1000000000"))
        assertNull(normalizeWhatsAppPhone("++8801000000000"))
        assertEquals("8801000000000", normalizeWhatsAppPhone("+8801000000000"))
    }

    @Test
    fun `connected label plus is not doubled`() {
        val state = parseWhatsAppPairingResponse(
            200,
            mapOf("state" to "connected", "phone" to "+8801000000000"),
        )
        assertEquals(WhatsAppPairingState.Connected("8801000000000"), state)
        assertTrue(
            whatsAppPairingStatusLine(state).contains("(+8801000000000)"),
        )
        assertFalse(whatsAppPairingStatusLine(state).contains("++"))
    }

    @Test
    fun `bidi controls are stripped from server text`() {
        val state = parseWhatsAppPairingResponse(
            200,
            mapOf(
                "state" to "awaiting_code",
                "pairingCode" to "ABCD\u202E-1234",
            ),
        )
        assertEquals(
            WhatsAppPairingState.AwaitingCode("ABCD-1234", qrOnly = false),
            state,
        )
    }
}
