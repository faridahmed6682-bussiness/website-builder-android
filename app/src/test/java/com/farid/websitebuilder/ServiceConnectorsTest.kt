package com.farid.websitebuilder

import com.farid.websitebuilder.connectors.Connectors
import com.farid.websitebuilder.connectors.ServiceConnectors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
}
