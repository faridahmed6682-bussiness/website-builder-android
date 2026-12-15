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
    fun cheapAndChatChainsOverflowToFlashAfterLiteNeverHydrogen() {
        for (task in listOf(TaskClass.CHEAP, TaskClass.CHAT)) {
            val chain = Providers.chainFor(task)
            // Flash-Lites first; 3.8/3.6 Flash are overflow only,
            // after both Lites; Hydrogen never enters cheap/chat.
            assertEquals(
                listOf(
                    "gemini-3.5-flash-lite", "gemini-3.1-flash-lite",
                    "gemini-3.8-flash", "gemini-3.6-flash",
                ),
                chain.take(4).map { it.model },
            )
            assertFalse(chain.any { it.model.contains("hydrogen") })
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
        // 23 server free lanes first, in site registry order,
        // reached through the site-free proxy (keys stay on
        // Render); local Kilo is demoted behind them.
        // Registry (coding) order, site priorities: kilo 63,
        // tokenharbor 64, xkiro 65, agnes 66 (train caution,
        // behind every clean tool lane — not third).
        val serverLanes = listOf(
            "zai", "freeai", "sensenova", "requesty",
            "sambanova", "routeway", "bazaarlink", "novita",
            "cloudflare", "inferencenet", "kilo", "tokenharbor",
            "xkiro", "agnes", "uncloseai", "pollinations",
            "aihorde", "nara", "sealion", "longcat", "nscale",
            "publicai", "bytez",
        )
        assertEquals(23, serverLanes.size)
        // Morph removed: billing-locked server key, not a free lane.
        assertFalse("morph" in Providers.serverFreeLanes.map { it.first })
        assertEquals(
            serverLanes, Providers.serverFreeLanes.map { it.first },
        )
        // Chat-only server lanes: no native tool calling.
        // The discovery lanes nara/longcat/nscale/publicai are
        // fenced chat-only on the site (tools unverified).
        // BazaarLink is NOT fenced: the site serves it in the
        // coding chain conditionally (discovery-gated).
        val chatOnly = setOf(
            "uncloseai", "pollinations", "aihorde",
            "nara", "sealion", "longcat", "nscale", "publicai",
            "bytez",
        )
        assertEquals(chatOnly, Providers.chatOnlyServerLanes)

        // Coding/planning: Hydrogen own-key leads, but the
        // tool-capable server lanes stay as fallback — no usable
        // own key must not kill a build in round 1. Chat-only
        // lanes never enter: they cannot run tools. Local Kilo
        // is last, behind every server lane.
        for (task in listOf(TaskClass.CODING, TaskClass.PLANNING)) {
            val free = Providers.freeChain(task)
            val toolLanes = serverLanes.filter { it !in chatOnly }
            assertEquals(
                toolLanes.map { "free:$it" } +
                    listOf("kilo-auto/free", "openrouter/free"),
                free.map { it.model },
            )
            assertEquals(
                List(toolLanes.size) { Providers.SITE_FREE.id } +
                    listOf(Providers.KILO.id, Providers.KILO.id),
                free.map { it.providerId },
            )
            assertTrue(free.all { it.supportsTools })
            assertFalse(
                free.any { it.model.removePrefix("free:") in chatOnly },
            )
        }

        // CHEAP (tool loop): all 23 server lanes in registry
        // order (chat-only flagged supportsTools=false), then the
        // direct local lanes as proxy-independent fallback.
        val cheap = Providers.freeChain(TaskClass.CHEAP)
        assertEquals(
            serverLanes.map { "free:$it" } + listOf(
                "", "openai-fast", "",
                "kilo-auto/free", "openrouter/free",
            ),
            cheap.map { it.model },
        )
        assertEquals(
            List(serverLanes.size) { Providers.SITE_FREE.id } +
                listOf(
                    Providers.UNCLOSEAI.id,
                    Providers.POLLINATIONS.id,
                    Providers.AI_HORDE.id,
                    Providers.KILO.id, Providers.KILO.id,
                ),
            cheap.map { it.providerId },
        )
        assertEquals(
            serverLanes.map { it !in chatOnly } +
                listOf(false, false, false, true, true),
            cheap.map { it.supportsTools },
        )

        // CHAT: the 23 server lanes in site chat ranking —
        // chatPriority demotes Kilo to 85 (behind pollinations,
        // ahead of aihorde) and puts the caution lanes
        // nara/tokenharbor/xkiro/agnes (103-106) last — then
        // the direct local lanes as proxy-independent fallback
        // (same lanes, different endpoint: a dead site proxy
        // must not leave casual chat keyless-dead). Selector
        // dedupe by lane identity is ModelSelectorTest's side.
        val chatLanes = listOf(
            "zai", "freeai", "sensenova", "requesty",
            "sambanova", "routeway", "bazaarlink", "novita",
            "cloudflare", "inferencenet", "uncloseai",
            "pollinations", "kilo", "aihorde", "sealion",
            "longcat", "nscale", "publicai", "bytez",
            "nara", "tokenharbor", "xkiro", "agnes",
        )
        val chat = Providers.freeChain(TaskClass.CHAT)
        assertEquals(
            chatLanes.map { "free:$it" } + listOf(
                "", "openai-fast", "",
                "kilo-auto/free", "openrouter/free",
            ),
            chat.map { it.model },
        )
        assertEquals(
            List(chatLanes.size) { Providers.SITE_FREE.id } +
                listOf(
                    Providers.UNCLOSEAI.id,
                    Providers.POLLINATIONS.id,
                    Providers.AI_HORDE.id,
                    Providers.KILO.id, Providers.KILO.id,
                ),
            chat.map { it.providerId },
        )
        assertEquals(
            chatLanes.map { it !in chatOnly } +
                listOf(false, false, false, true, true),
            chat.map { it.supportsTools },
        )
        assertEquals(
            listOf(
                "free:nara", "free:tokenharbor", "free:xkiro",
                "free:agnes",
            ),
            chat.subList(chatLanes.size - 4, chatLanes.size)
                .map { it.model },
        )
        // Local Kilo is at the very end, behind every server lane.
        assertEquals("openrouter/free", chat.last().model)
        assertEquals(Providers.KILO.id, chat.last().providerId)
        // No provider+model endpoint appears twice; lane
        // duplicates exist only as server-vs-local endpoints.
        assertEquals(
            chat.size,
            chat.distinctBy { it.providerId to it.model }.size,
        )
        assertEquals("free:zai", chat.first().model)
        assertEquals("free:sensenova", chat[2].model)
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
        // Server free lanes (`free:<laneId>`) carry the lane's
        // own name, never the prettified slug ("Free:zai").
        for ((lane, name) in Providers.serverFreeLanes) {
            assertEquals(
                lane, name,
                Providers.modelLabel(
                    Providers.SITE_FREE.id, "free:$lane",
                ),
            )
        }
        assertEquals(
            "Z.ai (free)",
            Providers.modelLabel(Providers.SITE_FREE.id, "free:zai"),
        )
        // Unknown server lane: prettified lane name, still free.
        assertEquals(
            "Some Lane (free)",
            Providers.modelLabel(
                Providers.SITE_FREE.id, "free:some-lane",
            ),
        )
        // Kilo gateway's openrouter/free id is not the user's
        // own OpenRouter lane; the gateway is named.
        assertEquals(
            "Kilo Gateway OpenRouter Free Auto-Router",
            Providers.modelLabel(Providers.KILO.id, "openrouter/free"),
        )
        assertEquals(
            "OpenRouter Free Auto-Router",
            Providers.modelLabel(
                Providers.OPENROUTER.id, "openrouter/free",
            ),
        )
        // No lane named: server lanes as a whole (live proxy).
        assertEquals(
            "Server free lanes",
            Providers.modelLabel(Providers.SITE_FREE.id, ""),
        )
    }

    @Test
    fun substringTrapsDoNotRouteChatToHydrogenCoding() {
        // Unbounded substrings used to classify plain chat as
        // CODING (Hydrogen): information (form), important
        // (import), report (repo), capital (api), exchange
        // (change), credit (edit), lifestyle (style), reaction
        // (react), decode (code), address (add), latest (test).
        val chat = listOf(
            "give me information about this",
            "this is important",
            "write a report summary",
            "what is the capital of Bangladesh",
            "exchange rate today",
            "credit card bill",
            "healthy lifestyle tips",
            "reaction to the news",
            "decode this message",
            "what is your address",
            "latest news please",
            "shopping list for tomorrow",
        )
        for (prompt in chat) {
            assertEquals(
                prompt, TaskClass.CHAT, Providers.classifyPrompt(prompt),
            )
        }
        // Real coding forms still classify CODING.
        val coding = listOf(
            "building websites for shops",
            "fixing bugs in my apps",
            "add a button to the form",
            "update the dashboard pages",
        )
        for (prompt in coding) {
            assertEquals(
                prompt, TaskClass.CODING, Providers.classifyPrompt(prompt),
            )
        }
    }

    @Test
    fun negatedBrowserOpenIsNotBrowserWork() {
        assertEquals(null, Providers.detectBrowserIntent("ব্রাউজার খুলো না"))
        assertEquals(
            null, Providers.detectBrowserIntent("don't open the browser"),
        )
        assertTrue(Providers.detectBrowserIntent("ব্রাউজার খোলো") != null)
        assertEquals(null, Providers.detectBrowserIntent("open youtube"))
    }

    @Test
    fun bengaliTriviaDoesNotBurnHydrogen() {
        // কেন matched REASONING (-> PLANNING/Hydrogen) and a bare
        // coding noun matched CODING: Bengali trivia burned the
        // Hydrogen chain while its English equivalent is chat.
        val chat = listOf(
            "ঢাকা কেন রাজধানী?",
            "আকাশ নীল কেন?",
            "বাংলাদেশের রাজধানী কী?",
            "ওয়েবসাইট কী?",
            "অ্যাপ কী জিনিস?",
            "কোড কী?",
            "দোকান কোথায়?",
            "গেম কী?",
            "দোকান খোলা আছে?",
            "আজ কত তারিখ?",
            "তুমি কখন আসবে?",
            "dhaka keno rajdhani",
            "website ki?",
            "React কী?",
        )
        for (prompt in chat) {
            assertEquals(
                prompt, TaskClass.CHAT, Providers.classifyPrompt(prompt),
            )
        }
    }

    @Test
    fun bengaliWorkQuestionsKeepHydrogenTiers() {
        // Build verbs, plan/review context, failure reports and
        // coding-tech comparisons are not trivia.
        val coding = listOf(
            "ওয়েবসাইট কীভাবে বানাবো?",
            "দোকানের ওয়েবসাইট বানাও",
            "অ্যাপ কেন crash করে?",
            "কোড কেন কাজ করে না?",
        )
        for (prompt in coding) {
            assertEquals(
                prompt, TaskClass.CODING, Providers.classifyPrompt(prompt),
            )
        }
        val planning = listOf(
            "ওয়েবসাইটের পরিকল্পনা কী হবে?",
            "কোডটা রিভিউ করো",
            "কোনটা ভালো, React নাকি HTML?",
            "কোনটা ভালো হবে",
            "React কেন ভালো?",
        )
        for (prompt in planning) {
            assertEquals(
                prompt, TaskClass.PLANNING, Providers.classifyPrompt(prompt),
            )
        }
    }
}
