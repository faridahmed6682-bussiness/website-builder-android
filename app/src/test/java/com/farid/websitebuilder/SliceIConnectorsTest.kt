package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.connectors.ConnectorStore
import com.farid.websitebuilder.connectors.Connectors
import com.farid.websitebuilder.connectors.ServiceConnectorClient
import com.farid.websitebuilder.connectors.WhatsAppPairingState
import com.farid.websitebuilder.connectors.codeSearchFragment
import com.farid.websitebuilder.connectors.containsSecretMaterial
import com.farid.websitebuilder.connectors.googleExcessGrantedScopes
import com.farid.websitebuilder.connectors.isValidServiceToken
import com.farid.websitebuilder.connectors.readServiceBodyCapped
import com.farid.websitebuilder.connectors.redactSecrets
import com.farid.websitebuilder.connectors.safeGitHubUrl
import com.farid.websitebuilder.connectors.whatsAppPairingSlotKey
import com.farid.websitebuilder.connectors.whatsAppPollTerminal
import com.farid.websitebuilder.connectors.whatsAppSignInRequired
import com.farid.websitebuilder.connectors.whatsAppUidMatches
import com.farid.websitebuilder.keys.MemoryPrefs
import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Slice I connector fixes: GitHub URL query/fragment stripping,
 * code-search redact-before-truncate, sbp_/rnd_ secret shapes,
 * ServiceConnectors capped read + header validation + scope-block
 * recheck, WhatsApp poll/uid/sign-in rules, excess Google scope
 * staying unverified, and the screenshot default path description.
 */
class SliceIConnectorsTest {

    private val prefs = MemoryPrefs()
    private val store = ConnectorStore { prefs }

    @After
    fun cleanup() {
        store.noteSignedOut(null)
        store.disconnect(Connectors.GMAIL.id)
        store.disconnect(Connectors.GOOGLE_CALENDAR.id)
        store.disconnect("render")
    }

    @Test
    fun `safeGitHubUrl strips query and fragment`() {
        assertEquals(
            "https://github.com/owner/repo/issues/1",
            safeGitHubUrl(
                "https://github.com/owner/repo/issues/1?token=secret#frag",
            ),
        )
        assertEquals(
            "https://github.com/owner/repo",
            safeGitHubUrl("https://github.com/owner/repo#readme"),
        )
        assertEquals(
            "https://raw.githubusercontent.com/owner/repo/main/a.kt",
            safeGitHubUrl(
                "https://raw.githubusercontent.com/owner/repo/main/a.kt" +
                    "?token=abc123",
            ),
        )
        // Non-GitHub / unsafe URLs still drop entirely.
        assertNull(safeGitHubUrl("https://evil.example/owner/repo?x=1"))
        assertNull(safeGitHubUrl("http://github.com/owner/repo"))
        assertNull(safeGitHubUrl(null))
    }

    @Test
    fun `supabase and render token shapes are secret material`() {
        val sbp = "sbp_" + "a1".repeat(20)
        val rnd = "rnd_" + "B2".repeat(16)
        assertTrue(containsSecretMaterial("key is $sbp ok"))
        assertTrue(containsSecretMaterial("key is $rnd ok"))
        assertFalse(redactSecrets("key is $sbp ok").contains(sbp))
        assertFalse(redactSecrets("key is $rnd ok").contains(rnd))
        // Short lookalikes are not tokens.
        assertFalse(containsSecretMaterial("sbp_short rnd_tiny"))
    }

    @Test
    fun `code search fragment redacts before truncating`() {
        // Secret straddling the 300-char cap: truncating first
        // would leave a partial token no pattern recognises.
        val fragment = "x".repeat(280) + " sbp_" + "a1".repeat(30)
        val out = codeSearchFragment(fragment)
        assertTrue(out.length <= 300)
        assertFalse(out.contains("sbp_"))
        assertTrue(out.contains("[redacted]"))
    }

    @Test
    fun `screenshot default description matches the real default`() {
        val def = ToolDefs.all()
            .first { it.name == ToolDefs.BROWSE_SCREENSHOT }
        assertTrue(
            def.parametersJson.contains(
                ".browser-screenshots/browser-screenshot-",
            ),
        )
        assertFalse(def.parametersJson.contains("public/browser-screenshot"))
    }

    @Test
    fun `service token header validation`() {
        assertTrue(isValidServiceToken("rnd_" + "a".repeat(24)))
        assertTrue(isValidServiceToken("sbp_" + "a".repeat(40)))
        assertFalse(isValidServiceToken("short"))
        assertFalse(isValidServiceToken("token with spaces in it"))
        assertFalse(isValidServiceToken("token\nwith-newline-123456"))
        assertFalse(isValidServiceToken("টোকেন-123456789012345"))
        assertFalse(isValidServiceToken(""))
    }

    @Test
    fun `service body read is capped while streaming`() {
        val big = ByteArrayInputStream("a".repeat(300_000).toByteArray())
        assertEquals(200_000, readServiceBodyCapped(big).length)
        assertEquals(
            "hel",
            readServiceBodyCapped(
                ByteArrayInputStream("hello".toByteArray()),
                maxBytes = 3,
            ),
        )
    }

    @Test
    fun `service list discards results when scope blocks mid-request`() {
        assertTrue(
            store.saveToken(
                "render", "rnd_" + "a".repeat(24), verified = true,
            ),
        )
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                // Account switch lands while the request is in flight.
                ConnectorStore.markScopePending("uid-other")
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .body(
                        """[{"service":{"name":"api"}}]"""
                            .toResponseBody("application/json".toMediaType()),
                    )
                    .build()
            }
            .build()
        try {
            runBlocking { ServiceConnectorClient(store, http).list("render") }
            fail("scope-blocked results must be discarded")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("discarded"))
        } finally {
            store.noteSignedOut(null)
        }
    }

    @Test
    fun `service verify refuses header-unsafe token without network`() {
        var calls = 0
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                calls++
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .body("[]".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        try {
            runBlocking {
                ServiceConnectorClient(store, http).verifyAndSave(
                    Connectors.RENDER,
                    "bad token\nwith newline 123456",
                )
            }
            fail("header-unsafe token must be refused")
        } catch (e: IllegalArgumentException) {
            assertFalse(e.message.orEmpty().contains("bad token"))
        }
        assertEquals(0, calls)
    }

    @Test
    fun `whatsapp poll rides through not connected`() {
        assertFalse(whatsAppPollTerminal(WhatsAppPairingState.NotConnected))
        assertFalse(
            whatsAppPollTerminal(
                WhatsAppPairingState.AwaitingCode("ABCD-1234", false),
            ),
        )
        assertFalse(
            whatsAppPollTerminal(WhatsAppPairingState.Failed("boom")),
        )
        assertTrue(
            whatsAppPollTerminal(WhatsAppPairingState.Connected("8801")),
        )
        assertTrue(
            whatsAppPollTerminal(
                WhatsAppPairingState.ServerUnavailable("no endpoint"),
            ),
        )
    }

    @Test
    fun `whatsapp uid stamp must match and sign-in is required`() {
        assertTrue(whatsAppUidMatches("uid-a", "uid-a"))
        assertTrue(whatsAppUidMatches(null, null))
        assertFalse(whatsAppUidMatches("uid-a", "uid-b"))
        assertFalse(whatsAppUidMatches("uid-a", null))
        assertFalse(whatsAppUidMatches(null, "uid-a"))
        assertTrue(whatsAppSignInRequired(null))
        assertTrue(whatsAppSignInRequired(""))
        assertFalse(whatsAppSignInRequired("uid-a"))
        // Per-account slots never collide.
        assertEquals("state:uid-a", whatsAppPairingSlotKey("state", "uid-a"))
        assertEquals(
            "state:signed-out",
            whatsAppPairingSlotKey("state", null),
        )
        assertFalse(
            whatsAppPairingSlotKey("state", "uid-a") ==
                whatsAppPairingSlotKey("state", "uid-b"),
        )
    }

    @Test
    fun `excess google scope is detected only for google grants`() {
        val readonly = "https://www.googleapis.com/auth/gmail.readonly"
        val send = "https://www.googleapis.com/auth/gmail.send"
        assertEquals(
            listOf(send),
            googleExcessGrantedScopes(
                Connectors.GMAIL, "$readonly $send",
            ),
        )
        assertTrue(
            googleExcessGrantedScopes(Connectors.GMAIL, readonly).isEmpty(),
        )
        // Short-form echo of the requested scope is not excess.
        assertTrue(
            googleExcessGrantedScopes(Connectors.GMAIL, "gmail.readonly")
                .isEmpty(),
        )
        // Absent field is Google omitting it, not excess.
        assertTrue(googleExcessGrantedScopes(Connectors.GMAIL, null).isEmpty())
        assertTrue(googleExcessGrantedScopes(Connectors.GMAIL, "").isEmpty())
        // GitHub has its own opt-in-aware handling.
        assertTrue(
            googleExcessGrantedScopes(Connectors.GITHUB, "repo workflow")
                .isEmpty(),
        )
    }

    @Test
    fun `excess google grant stays unverified and cannot re-verify`() {
        val readonly = "https://www.googleapis.com/auth/gmail.readonly"
        val send = "https://www.googleapis.com/auth/gmail.send"
        assertTrue(
            store.saveToken(
                Connectors.GMAIL.id, "tok-gmail",
                verified = true,
                grantedScopes = listOf(readonly, send),
            ),
        )
        val status = store.status(Connectors.GMAIL.id)
        assertTrue(status.connected)
        assertFalse("excess grant must be unverified", status.verified)
        assertTrue(
            status.verifyErrorBn.orEmpty().contains("more permissions"),
        )
        // Verify-again / markVerified cannot cure it.
        assertFalse(store.markVerified(Connectors.GMAIL.id, "a@example.com"))
        assertFalse(store.status(Connectors.GMAIL.id).verified)

        // A clean full grant (readonly + events) verifies normally.
        assertTrue(
            store.saveToken(
                Connectors.GOOGLE_CALENDAR.id, "tok-cal",
                verified = false,
                grantedScopes = listOf(
                    "https://www.googleapis.com/auth/calendar.readonly",
                    "https://www.googleapis.com/auth/calendar.events",
                ),
            ),
        )
        assertTrue(
            store.markVerified(Connectors.GOOGLE_CALENDAR.id, "cal-id"),
        )
        assertTrue(store.status(Connectors.GOOGLE_CALENDAR.id).verified)
    }
}
