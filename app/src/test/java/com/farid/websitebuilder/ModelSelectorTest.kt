package com.farid.websitebuilder

import com.farid.websitebuilder.net.ModelCatalog
import com.farid.websitebuilder.net.ModelChoiceKind
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.TaskClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Header model selector catalog: Auto default, every free lane,
 * own-key Gemini/Groq/OpenRouter model and live-call model listed
 * exactly once; a pin is a tried-first preference, and a live pin
 * never becomes a chat candidate.
 */
class ModelSelectorTest {

    @Test
    fun autoIsFirstAndDefault() {
        val choices = ModelCatalog.choices()
        assertEquals(ModelChoiceKind.AUTO, choices.first().kind)
        assertNull(choices.first().ref)
        assertEquals("Auto", ModelCatalog.headerLabel("", ""))
        assertNull(ModelCatalog.chatPin("", ""))
        assertEquals(
            Providers.liveCallChain(),
            ModelCatalog.liveCallOrder("", ""),
        )
    }

    @Test
    fun listsEveryFreeOwnAndLiveModelOnce() {
        val choices = ModelCatalog.choices()
        val refs = choices.mapNotNull { it.ref }
        assertEquals(refs.size, refs.distinct().size)

        val free = choices.filter { it.kind == ModelChoiceKind.FREE }
        assertEquals(Providers.freeChain(TaskClass.CHAT), free.map { it.ref })
        // All server free providers shown, site order, Kilo not first.
        assertTrue(free.size >= 24)
        assertEquals("free:zai", free.first().ref?.model)
        assertTrue(free.first().ref?.providerId != Providers.KILO.id)

        val own = choices.filter { it.kind == ModelChoiceKind.OWN }
        val chainOwn = (
            Providers.codingChain() +
                Providers.planningChain() +
                Providers.cheapChain()
            ).distinct()
        assertEquals(chainOwn.toSet(), own.map { it.ref }.toSet())
        for (provider in Providers.ownKey) {
            assertTrue(own.any { it.ref?.providerId == provider.id })
        }
        // Hydrogen is selectable; no paid/non-chat model leaks in.
        assertTrue(own.any { it.ref?.model == "gemini-4-hydrogen" })
        assertTrue(
            own.all {
                Providers.isFreeModel(it.ref!!.providerId, it.ref.model)
            },
        )

        val live = choices.filter { it.kind == ModelChoiceKind.LIVE }
        assertEquals(Providers.liveCallChain(), live.map { it.ref })
        assertEquals(
            listOf("Gemini 4 Live", "Gemini 3.8 Live"),
            live.map { it.title },
        )
    }

    @Test
    fun chatPinOnlyForFreeAndOwnRows() {
        val kilo = ModelCatalog.chatPin(Providers.KILO.id, "kilo-auto/free")
        assertEquals(Providers.KILO.id, kilo?.providerId)
        assertEquals("kilo-auto/free", kilo?.model)
        // Discovery lane: blank model is a real pin, not Auto.
        val horde = ModelCatalog.chatPin(Providers.AI_HORDE.id, "")
        assertEquals(Providers.AI_HORDE.id, horde?.providerId)
        assertEquals("", horde?.model)

        val hydrogen = ModelCatalog.chatPin(
            Providers.GEMINI.id, "gemini-4-hydrogen",
        )
        assertEquals("gemini-4-hydrogen", hydrogen?.model)
        assertEquals(
            "Gemini 4 Hydrogen",
            ModelCatalog.headerLabel(
                Providers.GEMINI.id, "gemini-4-hydrogen",
            ),
        )

        // Live pin: chat stays Auto, call order puts the pin first.
        assertNull(ModelCatalog.chatPin(Providers.GEMINI.id, "gemini-3.8-live"))
        assertEquals(
            listOf("gemini-3.8-live", "gemini-4-live"),
            ModelCatalog.liveCallOrder(
                Providers.GEMINI.id, "gemini-3.8-live",
            ).map { it.model },
        )

        // Stale/unknown pin routes and displays as Auto.
        assertNull(ModelCatalog.chatPin("no-such-provider", "m"))
        assertNull(ModelCatalog.chatPin(Providers.GEMINI.id, "gemini-9-nope"))
        assertEquals(
            "Auto",
            ModelCatalog.headerLabel(Providers.GEMINI.id, "gemini-9-nope"),
        )
    }

    @Test
    fun liveModelIdsAreNeverChatModels() {
        assertTrue(ModelCatalog.isLiveModelId("gemini-4-live"))
        assertTrue(
            ModelCatalog.isLiveModelId("gemini-3.8-live-extended-thinking"),
        )
        assertFalse(ModelCatalog.isLiveModelId("gemini-4-hydrogen"))
        assertFalse(ModelCatalog.isLiveModelId("kilo-auto/free"))
        assertFalse(ModelCatalog.isLiveModelId(""))
    }
}
