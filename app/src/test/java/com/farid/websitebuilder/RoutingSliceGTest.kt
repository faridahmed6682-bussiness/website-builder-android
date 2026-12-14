package com.farid.websitebuilder

import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.TaskClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Slice G routing: site parity — cheap chain for chat / tool loop,
 * Hydrogen only for planning / coding / review. A plain "hi" in
 * the default coder mode must never reach the Hydrogen chain.
 */
class RoutingSliceGTest {

    @Test
    fun cheapAndChatChainsNeverContainHydrogenOrCodingFlash() {
        for (task in listOf(TaskClass.CHEAP, TaskClass.CHAT)) {
            val chain = Providers.chainFor(task)
            assertEquals("gemini-3.5-flash-lite", chain.first().model)
            assertFalse(chain.any { it.model.contains("hydrogen") })
            assertFalse(chain.any { it.model == "gemini-3.8-flash" })
            assertFalse(chain.any { it.model == "gemini-3.6-flash" })
            // Free fallbacks preserved, auto-router floor last.
            assertEquals("openrouter/free", chain.last().model)
        }
        assertEquals(Providers.cheapChain(), Providers.chainFor(TaskClass.CHAT))
    }

    @Test
    fun codingAndPlanningChainsStartWithHydrogen() {
        assertEquals(
            "gemini-4-hydrogen",
            Providers.chainFor(TaskClass.CODING).first().model,
        )
        assertEquals(
            "gemini-4-hydrogen",
            Providers.chainFor(TaskClass.PLANNING).first().model,
        )
    }

    @Test
    fun codingLoopRunsCheapAfterPlanRound() {
        // Net H2: CODING round 1 is the plan step (Hydrogen chain);
        // execution rounds run CHEAP; debugging escalation returns
        // to CODING. PLANNING stays PLANNING every round.
        assertEquals(
            TaskClass.CODING, Providers.loopTaskClass(TaskClass.CODING, 1),
        )
        assertEquals(
            TaskClass.CHEAP, Providers.loopTaskClass(TaskClass.CODING, 2),
        )
        assertEquals(
            TaskClass.CHEAP, Providers.loopTaskClass(TaskClass.CODING, 9),
        )
        assertEquals(
            TaskClass.CODING,
            Providers.loopTaskClass(TaskClass.CODING, 9, escalated = true),
        )
        assertEquals(
            TaskClass.PLANNING,
            Providers.loopTaskClass(TaskClass.PLANNING, 5),
        )
        assertEquals(
            TaskClass.CHAT, Providers.loopTaskClass(TaskClass.CHAT, 5),
        )
        // The execution chain really has no Hydrogen.
        assertFalse(
            Providers.chainFor(Providers.loopTaskClass(TaskClass.CODING, 2))
                .any { it.model.contains("hydrogen") },
        )
    }

    @Test
    fun freeLaneFallbackPreservedPerTask() {
        // Coding/planning: Hydrogen own-key leads, but Kilo (the
        // only native-tool keyless lane) stays as last fallback —
        // no usable own key must not kill a build in round 1.
        // Chat-only lanes never enter: they cannot run tools.
        for (task in listOf(TaskClass.CODING, TaskClass.PLANNING)) {
            val free = Providers.freeChain(task)
            assertEquals(
                listOf(Providers.KILO.id, Providers.KILO.id),
                free.map { it.providerId },
            )
            assertTrue(free.all { it.supportsTools })
        }
        // Chat/cheap: all keyless lanes by priority.
        for (task in listOf(TaskClass.CHEAP, TaskClass.CHAT)) {
            val providers = Providers.freeChain(task).map { it.providerId }
            assertEquals(
                listOf(
                    Providers.KILO.id, Providers.KILO.id,
                    Providers.UNCLOSEAI.id, Providers.POLLINATIONS.id,
                    Providers.AI_HORDE.id,
                ),
                providers,
            )
        }
    }

    @Test
    fun casualPromptsRouteToCheapChat() {
        val casual = listOf(
            "hi",
            "Hi!",
            "hello",
            "হাই",
            "আসসালামু আলাইকুম, কেমন আছো?",
            "কেমন আছো",
            "thanks",
            "ধন্যবাদ",
            "who are you",
            "তুমি কে",
            "what is a database",
            "explain how firebase works",
            "কীভাবে কাজ করে এটা",
            "",
        )
        for (prompt in casual) {
            assertEquals(prompt, TaskClass.CHAT, Providers.classifyPrompt(prompt))
        }
    }

    @Test
    fun buildPromptsRouteToCoding() {
        val coding = listOf(
            "build a shop website",
            "ওয়েবসাইট বানাও",
            "দোকানের জন্য একটা ওয়েবসাইট তৈরি করো",
            "fix this error in my code",
            "explain and fix this code",
            "hi, build a landing page",
            "plan and build a dashboard",
            "review my code and fix it",
        )
        for (prompt in coding) {
            assertEquals(
                prompt, TaskClass.CODING, Providers.classifyPrompt(prompt),
            )
        }
    }

    @Test
    fun planReviewAndReasoningRouteToPlanning() {
        val planning = listOf(
            "plan a website for my shop",
            "ওয়েবসাইটের পরিকল্পনা করো",
            "review my code",
            "কোডটা রিভিউ করো",
            "which is better, react or plain html",
            "compare these two options",
            "কোনটা ভালো হবে",
        )
        for (prompt in planning) {
            assertEquals(
                prompt, TaskClass.PLANNING, Providers.classifyPrompt(prompt),
            )
        }
    }

    @Test
    fun liveCallChainIs4LiveThen38LiveAndNeverInChatChains() {
        // Owner order: gemini-4-live first, gemini-3.8-live fallback.
        // Site catalog (voiceLive.ts VOICE_LIVE_MODELS) verifies
        // gemini-3.8-live; gemini-4-live is not in it and falls through.
        assertEquals(
            listOf("gemini-4-live", "gemini-3.8-live"),
            Providers.liveCallChain().map { it.model },
        )
        assertEquals(
            listOf("gemini", "gemini"),
            Providers.liveCallChain().map { it.providerId },
        )
        // Live (WebSocket audio) models must never enter a chat chain:
        // the OpenAI-compat chat endpoint cannot serve them.
        for (task in TaskClass.entries) {
            assertTrue(
                Providers.chainFor(task).none { it.model.endsWith("-live") },
            )
            assertTrue(
                Providers.freeChain(task).none { it.model.endsWith("-live") },
            )
        }
    }

    @Test
    fun engineDefaultTierIsCheapChatNotHydrogen() {
        assertEquals(TaskClass.CHAT, AgentEngineConfig().taskClass)
    }

    @Test
    fun modelLabelsMatchSiteNaming() {
        assertEquals(
            "Gemini 3.5 Flash Lite",
            Providers.modelLabel("gemini", "gemini-3.5-flash-lite"),
        )
        assertEquals(
            "Gemini 4 Hydrogen",
            Providers.modelLabel("gemini", "gemini-4-hydrogen"),
        )
        assertEquals(
            "Gemini 3.8 Flash",
            Providers.modelLabel("gemini", "google/gemini-3.8-flash"),
        )
        assertEquals(
            "GPT-OSS 20B",
            Providers.modelLabel("groq", "openai/gpt-oss-20b"),
        )
        assertEquals(
            "OpenRouter Free Auto-Router",
            Providers.modelLabel("openrouter", "openrouter/free"),
        )
        assertEquals(
            "Gemma 4 31B (:free)",
            Providers.modelLabel("openrouter", "google/gemma-4-31b-it:free"),
        )
        // Unknown discovery id: prettified, never a raw slug.
        assertEquals(
            "Some Model 7B (:free)",
            Providers.modelLabel("openrouter", "vendor/some-model-7b:free"),
        )
        // Blank discovery model: provider display name.
        assertEquals(
            Providers.UNCLOSEAI.displayName,
            Providers.modelLabel(Providers.UNCLOSEAI.id, ""),
        )
    }
}
