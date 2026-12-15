package com.farid.websitebuilder

import com.farid.websitebuilder.connectors.ConnectorStore
import com.farid.websitebuilder.connectors.Connectors
import com.farid.websitebuilder.connectors.ServiceConnectorClient
import com.farid.websitebuilder.connectors.ServiceConnectors
import com.farid.websitebuilder.connectors.isValidServiceListResponse
import com.farid.websitebuilder.connectors.serviceHttpErrorMessage
import com.farid.websitebuilder.keys.MemoryPrefs
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ServiceConnectorsTest {
    @Test fun allServiceCardsAvailable() {
        for (id in ServiceConnectors.IDS + "firebase") {
            val def = Connectors.byId(id)
            assertTrue(id, def != null && def.available)
        }
    }

    /**
     * Pin the unavailable set exactly: these five have no working
     * consumer/exchange yet (Facebook needs a server-side secret
     * exchange; Railway/Stripe/Sentry/Figma have no agent tools),
     * so their cards must stay honestly unavailable with a
     * "Coming soon" reason, and every other connector must stay
     * available with no stale unavailable reason. Flipping one
     * either way is a deliberate product change, not a drive-by.
     */
    @Test fun unavailableConnectorsArePinnedExactly() {
        val unavailable = Connectors.ALL
            .filter { !it.available }
            .map { it.id }
            .toSet()
        assertEquals(
            setOf(
                "facebook_page",
                "railway",
                "stripe",
                "sentry",
                "figma",
            ),
            unavailable,
        )
        for (def in Connectors.ALL) {
            if (def.id in unavailable) {
                assertTrue(
                    def.id,
                    def.unavailableReasonBn.startsWith("Coming soon"),
                )
            } else {
                assertTrue(def.id, def.available)
                assertEquals(def.id, "", def.unavailableReasonBn)
            }
        }
        // No service-token connector may be in the unavailable
        // set: each of those has a read-only list tool.
        assertTrue(ServiceConnectors.IDS.none { it in unavailable })
        assertFalse(Connectors.WHATSAPP.id in unavailable)
    }

    @Test fun toolMappingRoundTrips() {
        for (id in ServiceConnectors.IDS) {
            assertEquals(id, ServiceConnectors.connectorIdForTool(ServiceConnectors.toolName(id)))
        }
    }
    @Test fun summarizeNamesOnly() {
        val out = ServiceConnectors.summarize("render", """[{"service":{"name":"api"}}]""")
        assertTrue(out.contains("api"))
    }

    @Test fun supabaseTokenLabelWarnsFullAccessToolReadOnly() {
        val def = Connectors.SUPABASE
        // No "read-scoped" token exists; never imply one does.
        assertFalse(def.tokenHelpBn.contains("read-scoped Management"))
        assertTrue(def.tokenHelpBn.contains("full access"))
        assertTrue(def.tokenHelpBn.contains("read-only tool"))
        assertTrue(def.scopes.single().contains("full account access"))
        assertTrue(def.descriptionBn.contains("read-only tool"))
    }

    @Test fun only401And403BlameTheToken() {
        for (code in listOf(401, 403)) {
            assertTrue(
                serviceHttpErrorMessage("Render", code)
                    .contains("token rejected"),
            )
        }
        for (code in listOf(429, 500, 502, 503)) {
            val msg = serviceHttpErrorMessage("Render", code)
            assertTrue(msg, msg.contains("Try again later"))
            assertFalse(msg, msg.contains("token rejected"))
            assertFalse(msg, msg.contains("Create a new token"))
        }
        val other = serviceHttpErrorMessage("Render", 404)
        assertFalse(other.contains("token rejected"))
    }

    @Test fun listResponseShapeValidation() {
        // Empty list = valid account with no resources.
        assertTrue(isValidServiceListResponse("render", "[]"))
        assertTrue(isValidServiceListResponse("supabase", "[]"))
        assertTrue(isValidServiceListResponse("netlify", "[]"))
        assertTrue(
            isValidServiceListResponse("vercel", """{"projects":[]}"""),
        )
        assertTrue(
            isValidServiceListResponse(
                "render",
                """[{"service":{"id":"srv-1","name":"api"},"cursor":"c"}]""",
            ),
        )
        assertTrue(
            isValidServiceListResponse(
                "supabase", """[{"id":"p1","name":"db"}]""",
            ),
        )
        assertTrue(
            isValidServiceListResponse(
                "vercel", """{"projects":[{"id":"p1","name":"site"}]}""",
            ),
        )
        // Empty/malformed/error bodies never verify.
        for (id in ServiceConnectors.IDS) {
            assertFalse(id, isValidServiceListResponse(id, ""))
            assertFalse(id, isValidServiceListResponse(id, "  "))
            assertFalse(id, isValidServiceListResponse(id, "not json"))
            assertFalse(id, isValidServiceListResponse(id, "<html>login</html>"))
            assertFalse(id, isValidServiceListResponse(id, "null"))
            assertFalse(
                id,
                isValidServiceListResponse(id, """{"error":"bad token"}"""),
            )
        }
        // Wrong container / missing identity fields.
        assertFalse(isValidServiceListResponse("render", """[{"name":"api"}]"""))
        assertFalse(isValidServiceListResponse("supabase", """[{}]"""))
        assertFalse(isValidServiceListResponse("vercel", "[]"))
        assertFalse(isValidServiceListResponse("vercel", """{"projects":{}}"""))
        // Capped-read truncation of a valid list still verifies,
        // but only with the expected container prefix.
        assertTrue(
            isValidServiceListResponse(
                "netlify", "[{\"id\":\"s1\",\"name\":\"x", truncated = true,
            ),
        )
        assertTrue(
            isValidServiceListResponse(
                "vercel", "{\"projects\":[{\"id\":\"p1", truncated = true,
            ),
        )
        assertFalse(
            isValidServiceListResponse(
                "vercel", "{\"error\":\"x", truncated = true,
            ),
        )
    }

    @Test fun verifyDoesNotSaveOnTransientOrMalformed() {
        // One shared instance: ConnectorStore re-resolves its
        // prefs provider on every access (the encrypted factory
        // may swap in a recovered instance), so
        // `ConnectorStore { MemoryPrefs() }` would hand each
        // read/write a fresh empty prefs — the verified save
        // would land in a throwaway instance and status() would
        // still read disconnected.
        val prefs = MemoryPrefs()
        val store = ConnectorStore { prefs }
        fun client(code: Int, body: String) = ServiceConnectorClient(
            store,
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message("m")
                        .body(body.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build(),
        )
        val token = "rnd_" + "a".repeat(24)
        try {
            // 429: transient, token not blamed, nothing saved.
            try {
                runBlocking {
                    client(429, "{}").verifyAndSave(Connectors.RENDER, token)
                }
                fail("429 must not verify")
            } catch (e: IllegalStateException) {
                assertTrue(e.message.orEmpty().contains("Try again later"))
                assertFalse(e.message.orEmpty().contains("token rejected"))
            }
            assertFalse(store.status("render").connected)
            // 200 malformed/empty: not verified, nothing saved.
            for (body in listOf("", "not json", """{"error":"x"}""")) {
                try {
                    runBlocking {
                        client(200, body).verifyAndSave(Connectors.RENDER, token)
                    }
                    fail("malformed 200 must not verify: $body")
                } catch (e: IllegalStateException) {
                    assertTrue(
                        e.message.orEmpty().contains("unexpected response"),
                    )
                }
                assertFalse(store.status("render").connected)
            }
            // 200 with the real (empty) list shape verifies + saves.
            runBlocking {
                client(200, "[]").verifyAndSave(Connectors.RENDER, token)
            }
            assertTrue(store.status("render").connected)
            assertTrue(store.status("render").verified)
        } finally {
            store.disconnect("render")
            store.noteSignedOut(null)
        }
    }
}
