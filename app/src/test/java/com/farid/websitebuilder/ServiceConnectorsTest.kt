package com.farid.websitebuilder

import com.farid.websitebuilder.connectors.Connectors
import com.farid.websitebuilder.connectors.ServiceConnectors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceConnectorsTest {
    @Test fun allServiceCardsAvailable() {
        for (id in ServiceConnectors.IDS + "firebase") {
            val def = Connectors.byId(id)
            assertTrue(id, def != null && def.available)
        }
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
