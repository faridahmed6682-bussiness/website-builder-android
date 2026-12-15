package com.farid.websitebuilder

import com.farid.websitebuilder.net.ModelCatalog
import com.farid.websitebuilder.net.ModelChoiceKind
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.TaskClass
import com.farid.websitebuilder.ui.FREE_LANES_OFF_LABEL
import com.farid.websitebuilder.ui.FREE_LANES_OFF_TOAST
import com.farid.websitebuilder.ui.FREE_LANES_ON_LABEL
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
        // Selector lists the CHAT chain whole: the 23 server
        // lanes, then the direct local copies (UncloseAI/
        // Pollinations/AI Horde/Kilo x2) as labelled direct rows
        // so a direct lane is pinnable past the site proxy.
        assertEquals(
            Providers.freeChain(TaskClass.CHAT),
            free.map { it.ref },
        )
        // All 23 server free providers shown once each, site
        // chat ranking: caution lanes nara/tokenharbor/xkiro/
        // agnes (chatPriority 103-106) last among server rows,
        // Kilo demoted to 85; direct rows follow.
        assertEquals(28, free.size)
        assertEquals("free:zai", free.first().ref?.model)
        assertEquals("free:sensenova", free[2].ref?.model)
        assertEquals(
            listOf(
                "free:nara", "free:tokenharbor", "free:xkiro",
                "free:agnes",
            ),
            free.subList(19, 23).map { it.ref?.model },
        )
        assertTrue(
            free.take(23).all {
                it.ref?.providerId == Providers.SITE_FREE.id
            },
        )
        val direct = free.drop(23)
        assertEquals(
            listOf(
                Providers.UNCLOSEAI.id, Providers.POLLINATIONS.id,
                Providers.AI_HORDE.id, Providers.KILO.id,
                Providers.KILO.id,
            ),
            direct.map { it.ref?.providerId },
        )
        assertTrue(direct.all { it.title.endsWith("· direct") })
        assertTrue(
            direct.all { it.detail.contains("bypasses site proxy") },
        )
        // Caution + chat-only lanes are labelled in the selector.
        val agnes = free.first { it.ref?.model == "free:agnes" }
        assertTrue(agnes.detail.contains("caution lane"))
        for (lane in listOf(
            "bazaarlink", "nara", "longcat", "nscale", "publicai",
        )) {
            val row = free.first { it.ref?.model == "free:$lane" }
            assertEquals(lane, false, row.ref?.supportsTools)
            assertTrue(lane, row.detail.contains("chat only, no tools"))
        }

        val own = choices.filter { it.kind == ModelChoiceKind.OWN }
        val chainOwn = (
            Providers.siteGeminiModels() +
                Providers.codingChain() +
                Providers.planningChain() +
                Providers.cheapChain()
            ).distinct()
        assertEquals(chainOwn.toSet(), own.map { it.ref }.toSet())
        // Every site Gemini model is selectable, in site order,
        // including the two no task chain uses; the non-callable
        // paid gemini-3.1-pro is not offered.
        val geminiOwn = own.filter { it.ref?.providerId == Providers.GEMINI.id }
        assertEquals(
            listOf(
                "gemini-4-hydrogen", "gemini-3.8-flash",
                "gemini-3.6-flash", "gemini-3.5-flash-lite",
                "gemini-3.1-flash-lite", "gemini-2.5-flash-lite",
                "gemma-3-27b-it",
            ),
            geminiOwn.map { it.ref?.model },
        )
        assertEquals(
            listOf(
                "Gemini 4 Hydrogen", "Gemini 3.8 Flash",
                "Gemini 3.6 Flash", "Gemini 3.5 Flash Lite",
                "Gemini 3.1 Flash Lite", "Gemini 2.5 Flash Lite",
                "Gemma 3 27B",
            ),
            geminiOwn.map { it.title },
        )
        assertFalse(own.any { it.ref?.model == "gemini-3.1-pro" })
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
        // Server-lane pins resolve to the proxy; direct local
        // pins resolve to the direct endpoint (pinnable past a
        // dead proxy, not stale/Auto).
        val kilo = ModelCatalog.chatPin(Providers.SITE_FREE.id, "free:kilo")
        assertEquals(Providers.SITE_FREE.id, kilo?.providerId)
        assertEquals("free:kilo", kilo?.model)
        val horde = ModelCatalog.chatPin(Providers.SITE_FREE.id, "free:aihorde")
        assertEquals(Providers.SITE_FREE.id, horde?.providerId)
        assertEquals("free:aihorde", horde?.model)
        assertEquals(false, horde?.supportsTools)
        val directKilo = ModelCatalog.chatPin(
            Providers.KILO.id, "kilo-auto/free",
        )
        assertEquals(Providers.KILO.id, directKilo?.providerId)
        assertEquals("kilo-auto/free", directKilo?.model)
        assertEquals(true, directKilo?.supportsTools)
        val directHorde = ModelCatalog.chatPin(Providers.AI_HORDE.id, "")
        assertEquals(Providers.AI_HORDE.id, directHorde?.providerId)
        assertEquals(false, directHorde?.supportsTools)
        assertTrue(
            ModelCatalog.headerLabel(Providers.KILO.id, "kilo-auto/free")
                .endsWith("· direct"),
        )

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
    fun serverRowsLabelSiteProxyLive() {
        val free = ModelCatalog.choices()
            .filter { it.kind == ModelChoiceKind.FREE }
        val server = free.filter {
            it.ref?.providerId == Providers.SITE_FREE.id
        }
        assertEquals(23, server.size)
        // /api/free verified live 2026-12-15: every server row
        // says live + sign-in required, none says pending, and
        // titles carry no pending suffix.
        assertTrue(
            server.all {
                it.detail.contains(
                    "live via site /api/free proxy",
                ) && it.detail.contains("sign-in required") &&
                    !it.detail.contains("pending") &&
                    !it.title.contains("pending")
            },
        )
        assertEquals(
            "Z.ai (free)",
            ModelCatalog.headerLabel(
                Providers.SITE_FREE.id, "free:zai",
            ),
        )
        // Morph (billing-locked) is gone: no row, stale pin = Auto.
        assertFalse(server.any { it.ref?.model == "free:morph" })
        assertNull(
            ModelCatalog.chatPin(Providers.SITE_FREE.id, "free:morph"),
        )
        assertEquals(
            "Auto",
            ModelCatalog.headerLabel(
                Providers.SITE_FREE.id, "free:morph",
            ),
        )
        // Direct rows bypass the proxy.
        val direct = free.filter {
            it.ref?.providerId != Providers.SITE_FREE.id
        }
        assertTrue(direct.isNotEmpty())
        assertTrue(
            direct.all {
                !it.detail.contains("pending") &&
                    it.title.endsWith("· direct")
            },
        )
    }

    @Test
    fun selectorNoteStatesCodingPlanningTruth() {
        val note = ModelCatalog.SELECTOR_NOTE
        // Not the old false absolute.
        assertFalse(note.contains("stay on your own keys"))
        // Unpinned coding/planning start on own keys…
        assertTrue(
            note.contains(
                "Coding and planning start on your own keys",
            ),
        )
        // …but a pinned free lane still leads there, and
        // tool-capable free lanes are the fallback.
        assertTrue(note.contains("pinned free lane is still tried first"))
        assertTrue(note.contains("tool-capable free lanes are the fallback"))
        assertTrue(
            note.contains("chat-only free lanes never run coding/planning"),
        )
        // Free-off only skips free lanes with a usable own key;
        // keyless fallback otherwise. Server lanes live.
        assertTrue(note.contains("With free lanes off and a usable own key"))
        assertTrue(note.contains("no usable own key they still run"))
        assertTrue(
            note.contains(
                "live /api/free proxy and need sign-in",
            ),
        )
        assertFalse(note.contains("pending"))
    }

    @Test
    fun freeOffLabelStatesKeylessFallbackTruth() {
        // Off is not "only my own keys": no usable own key still
        // runs the keyless lanes (App.freeLanePolicy).
        assertFalse(FREE_LANES_OFF_LABEL.contains("only my own keys"))
        assertTrue(FREE_LANES_OFF_LABEL.contains("while one is usable"))
        assertTrue(
            FREE_LANES_OFF_LABEL.contains(
                "still run if I have no usable own key",
            ),
        )
        assertTrue(
            FREE_LANES_OFF_TOAST.contains(
                "still run if you have no usable own key",
            ),
        )
        // On is free-first for chat only; coding/planning own-first.
        assertTrue(FREE_LANES_ON_LABEL.contains("first for chat"))
        assertTrue(
            FREE_LANES_ON_LABEL.contains(
                "coding/planning still start on my own keys",
            ),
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
