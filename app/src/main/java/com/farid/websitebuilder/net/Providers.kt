package com.farid.websitebuilder.net

/**
 * Provider + model catalog (R8 §2–§4, R3 §4).
 *
 * Key-safety rule that shapes this file: only the user's OWN keys and
 * KEYLESS lanes may be called from the APK. The site's shared free-lane
 * env keys must never ship in an APK (trivially decompiled), so the 20
 * keyed free lanes are intentionally absent here.
 */

enum class TaskClass { CHEAP, CODING, PLANNING, CHAT }

/** What a browser-work prompt asks the in-app browser to do. */
enum class BrowserIntentKind {
    /** Surface the browser tab; no destination named ("ব্রাউজার খোলো"). */
    OPEN,

    /** Open a named URL / domain / well-known site in the browser. */
    NAVIGATE,

    /** Act on the page already in the browser (click/type/scroll/…). */
    ACT,
}

/**
 * One detected browser-work ask (see [Providers.detectBrowserIntent]).
 *
 * [url] is the exact destination when the prompt named one (a pasted
 * URL/domain, or a well-known site name mapped to its home page);
 * null for a bare "open the browser". [restrictTools] is true only
 * when the browser ask IS the whole turn: a mixed prompt ("ব্রাউজার
 * খোলো, তারপর ওয়েবসাইট বানাও") still surfaces the browser but must
 * keep the full toolset for the coding half, so the engine must not
 * narrow tools for it.
 */
data class BrowserIntent(
    val kind: BrowserIntentKind,
    val url: String? = null,
    val restrictTools: Boolean = true,
)

/**
 * One OpenAI-compatible endpoint. Chat URL = [baseUrl] + [chatPath]
 * (Pollinations is the odd one out: its chat path is `/openai`).
 */
data class ProviderConfig(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val chatPath: String = "/chat/completions",
    val extraHeaders: Map<String, String> = emptyMap(),
    /** No key needed (Kilo/Pollinations/UncloseAI) or a public anon key (AI Horde). */
    val keyless: Boolean = false,
    /** Public anonymous credential sent as Bearer when [keyless] (AI Horde only). */
    val anonKey: String? = null,
    /** Native tool calling. Weak/emulated lanes are false: chat only. */
    val supportsTools: Boolean = true,
    /** `stream_options.include_usage` — some free lanes 400 on unknown fields. */
    val supportsStreamUsage: Boolean = true,
    /** Hard per-turn output cap for this lane, if any (R8 §4.1). */
    val maxTokensCap: Int? = null,
    /** Prompts may be used for training — UI must label turns on this lane. */
    val trainsOnPrompts: Boolean = false,
    /** Model id must be resolved via `GET {baseUrl}/models` before calling. */
    val discoveryRequired: Boolean = false,
    /** Lower = tried earlier within its tier (site lane priorities, R8 §4). */
    val priority: Int = 100,
    val notes: String = "",
    /** Per-provider streaming read-idle timeout override, seconds (M4). */
    val readTimeoutSec: Int? = null,
    /** Keyless pacing: minimum ms between sends on this lane (M12). */
    val minIntervalMs: Long = 0L,
    /** Keyless pacing: max concurrent sends on this lane (M12). */
    val maxConcurrent: Int = 2,
    /** Keyless pacing: max sends per rolling hour, if capped (M10). */
    val maxPerHour: Int? = null,
) {
    val chatUrl: String get() = baseUrl.trimEnd('/') + chatPath
    val modelsUrl: String get() = baseUrl.trimEnd('/') + "/models"
}

/** A concrete model on a concrete provider. Empty [model] = discover first. */
data class ModelRef(
    val providerId: String,
    val model: String,
    val supportsTools: Boolean = true,
)

object Providers {

    // ---- Own-key providers (user pastes keys; stored Keystore-backed) ----

    val GEMINI = ProviderConfig(
        id = "gemini",
        displayName = "Gemini",
        // OpenAI-compat surface (R8 §2): one client/tool format for all.
        // Native REST grounding lives in core/Wiring web_search
        // (own key, google_search tool); image/TTS stay separate.
        baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
        priority = 10,
        notes = "Bare model ids only; reasoning_effort xhigh maps to high.",
    )

    val GROQ = ProviderConfig(
        id = "groq",
        displayName = "Groq",
        baseUrl = "https://api.groq.com/openai/v1",
        priority = 20,
        notes = "Org-wide limits: extra keys do not multiply quota.",
    )

    val OPENROUTER = ProviderConfig(
        id = "openrouter",
        displayName = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        extraHeaders = mapOf(
            "HTTP-Referer" to "https://website-builder-agent-1vp3.onrender.com/",
            "X-Title" to "Website Builder Agent",
        ),
        priority = 30,
        notes = "Free lineup rotates: discover via /models, :free or \$0 only.",
    )

    // ---- Keyless free lanes (safe direct from APK, R8 §4.1) ----

    val KILO = ProviderConfig(
        id = "kilo",
        displayName = "Kilo (free)",
        baseUrl = "https://ai-gateway.kilo.ai/api/v1",
        keyless = true,
        trainsOnPrompts = true, // label it; never send private code unlabelled
        maxPerHour = 200, // 200 req/hour/IP (pass-3 M10)
        priority = 60,
        notes = "200 req/hour/IP. Native tool calling. May train on prompts.",
    )

    val UNCLOSEAI = ProviderConfig(
        id = "uncloseai",
        displayName = "UncloseAI (free)",
        baseUrl = "https://hermes.ai.unturf.com/v1",
        keyless = true,
        supportsTools = false, // tool calling emulated, not native: chat only
        supportsStreamUsage = false,
        discoveryRequired = true, // rotating model; resolve via /v1/models
        priority = 70,
        notes = "Patchy availability; cheap/chat only.",
    )

    val POLLINATIONS = ProviderConfig(
        id = "pollinations",
        displayName = "Pollinations (free)",
        baseUrl = "https://text.pollinations.ai",
        chatPath = "/openai",
        keyless = true,
        supportsTools = false, // tools weak/unproven
        supportsStreamUsage = false,
        maxTokensCap = 1500,
        minIntervalMs = 45_000L, // 1 req/45s/IP: pace, don't stampede
        maxConcurrent = 1,
        priority = 80,
        notes = "1 req/45s/IP, 100 replies/day/IP.",
    )

    val AI_HORDE = ProviderConfig(
        id = "aihorde",
        displayName = "AI Horde (free)",
        baseUrl = "https://oai.aihorde.net/v1",
        keyless = true,
        anonKey = "0000000000", // public anonymous key, not a secret
        supportsTools = false,
        supportsStreamUsage = false,
        maxTokensCap = 1024,
        discoveryRequired = true,
        readTimeoutSec = 240, // queue latency seconds-minutes (M4)
        maxConcurrent = 1,
        priority = 90,
        notes = "Anonymous = lowest kudos priority; queue latency seconds–minutes.",
    )

    /**
     * Server free lanes: keys stay on Render, app calls the site
     * proxy with its pairing header (injected in Wiring). Model
     * ids are `free:<laneId>`.
     *
     * LIVE (verified 2026-12-15): unauthenticated
     * POST /api/free/chat/completions answers 401 (auth required:
     * registered x-nexus-pairing header or Firebase ID token),
     * not 404, and GET /api/free-tier/status answers 200 with
     * freeTierAvailable=true. So Auto routing includes these
     * lanes — but only while signed in (Router.buildCandidates
     * skips site-free signed out, where every call would 401;
     * an explicit pin may still try). Flip back to false only
     * if the endpoint is verified gone again.
     *
     * Auto deliberately keeps ONE CANDIDATE PER LANE instead of
     * a single `free:auto` candidate: the server-side walk
     * behind free:auto is unverified from the app (tool/chat
     * fencing per lane, which lane served for the
     * trains-on-prompts label, per-lane park/fallthrough), and
     * the 401 probe cannot verify free:auto is even accepted
     * (auth runs before model validation). Per-lane candidates
     * keep the app's own fencing, labelling and parks; the
     * provider-scoped park in Router stops a proxy-wide
     * 401/429-busy/503 from walking all lanes.
     */
    const val SITE_FREE_PROXY_LIVE = true

    val SITE_FREE = ProviderConfig(
        id = "site-free",
        displayName = "Server free lanes",
        baseUrl = "https://website-builder-agent-1vp3.onrender.com/api/free",
        keyless = true,
        // Provider-level default only: an unqualified site-free
        // call (free:auto / unknown lane) may land on a caution
        // lane, so it labels/defer as trains. A concrete
        // free:<lane> candidate is judged per lane instead —
        // clean server lanes are NOT trains lanes and are not
        // deferred behind own keys on private-tool turns; only
        // the caution lanes (agnes/kilo/tokenharbor/xkiro/nara)
        // defer. See [trainsOnPromptsFor].
        trainsOnPrompts = true,
        // Site clamps max_tokens at 128000 for free lanes; send
        // no more than the proxy accepts (client default ceiling
        // is 131072, which the proxy would reject/trim).
        maxTokensCap = 128_000,
        priority = 40,
        notes = "23 server free providers via the live site " +
            "/api/free proxy (sign-in required); keys on Render only.",
    )

    /**
     * Site registry order (freeProviders.ts priority = coding
     * order, re-verified against the site registry): zai 10,
     * freeai 20, sensenova 35, requesty 40, sambanova 45,
     * routeway 46, bazaarlink 47, novita 48, cloudflare 50,
     * inferencenet 52, kilo 63, tokenharbor 64, xkiro 65,
     * agnes 66 (train caution — behind every clean tool lane,
     * NOT third), uncloseai 70, pollinations 80, aihorde 90,
     * nara 96, sealion 97, longcat 98, nscale 99, publicai 100,
     * bytez 101. Morph (102) is REMOVED: its
     * server key is billing-locked, so listing it as a free lane
     * was dishonest and every pin/Auto attempt on it could only
     * fail; a stored free:morph pin now reads as stale and
     * routes/displays as Auto.
     */
    val serverFreeLanes: List<Pair<String, String>> = listOf(
        "zai" to "Z.ai (free)",
        "freeai" to "FreeAI (free)",
        "sensenova" to "SenseNova (free)",
        "requesty" to "Requesty (free)",
        "sambanova" to "SambaNova (free)",
        "routeway" to "Routeway (free)",
        "bazaarlink" to "BazaarLink (free)",
        "novita" to "Novita (free)",
        "cloudflare" to "Cloudflare (free)",
        "inferencenet" to "Inference.net (free)",
        "kilo" to "Kilo Gateway (free)",
        "tokenharbor" to "TokenHarbor (free)",
        "xkiro" to "xKiro (free)",
        "agnes" to "Agnes AI (free)",
        "uncloseai" to "UncloseAI (free)",
        "pollinations" to "Pollinations (free)",
        "aihorde" to "AI Horde (free)",
        "nara" to "Nara (free)",
        "sealion" to "SEA-LION (free)",
        "longcat" to "LongCat (free)",
        "nscale" to "Nscale (free)",
        "publicai" to "PublicAI (free)",
        "bytez" to "Bytez (free)",
    )

    /** Site registry priority per server lane (coding order). */
    internal val serverLanePriority: Map<String, Int> = mapOf(
        "zai" to 10, "freeai" to 20, "sensenova" to 35,
        "requesty" to 40, "sambanova" to 45, "routeway" to 46,
        "bazaarlink" to 47, "novita" to 48, "cloudflare" to 50,
        "inferencenet" to 52, "kilo" to 63, "tokenharbor" to 64,
        "xkiro" to 65, "agnes" to 66, "uncloseai" to 70,
        "pollinations" to 80, "aihorde" to 90, "nara" to 96,
        "sealion" to 97, "longcat" to 98, "nscale" to 99,
        "publicai" to 100, "bytez" to 101,
    )

    /**
     * Site chatPriority overrides (freeProviders.ts): casual chat
     * ranks Kilo at 85 and pushes the caution lanes nara /
     * tokenharbor / xkiro / agnes to 103–106, i.e. last for chat
     * even though tokenharbor/xkiro/agnes are tool-capable
     * coding lanes. Lanes absent here chat-rank at their
     * registry priority.
     */
    internal val serverLaneChatPriority: Map<String, Int> = mapOf(
        "kilo" to 85, "nara" to 103, "tokenharbor" to 104,
        "xkiro" to 105, "agnes" to 106,
    )

    /**
     * Chat-only server lanes (site fence = chat): no native tool
     * calling, so they never enter a tool/coding/planning chain
     * and Router skips them on tool turns.
     * nara/longcat/nscale/publicai are discovery lanes whose
     * tools are unverified on the site — fenced chat-only there,
     * so here. BazaarLink is NOT in this set: the site serves
     * it in the coding chain conditionally (discovery-gated —
     * it joins coding when its discovered models support it),
     * so fencing it chat-only here hid a coding lane the site
     * itself offers; it is tool-capable here and enters
     * coding/planning like the other clean registry lanes.
     */
    val chatOnlyServerLanes: Set<String> = setOf(
        "uncloseai", "pollinations", "aihorde",
        "nara", "sealion", "longcat", "nscale", "publicai",
        "bytez",
    )

    /**
     * Caution server lanes: may train on prompts / caution-labelled
     * on the site (agnes + kilo static train caution; tokenharbor,
     * xkiro, nara caution). Selector labels them; chat ranking
     * puts nara/tokenharbor/xkiro/agnes last (chatPriority).
     */
    val cautionServerLanes: Set<String> = setOf(
        "agnes", "kilo", "tokenharbor", "xkiro", "nara",
    )

    /**
     * Per-candidate trains-on-prompts verdict. The site-free
     * provider flag is a blanket `true` (an unqualified proxy
     * walk may land on a caution lane), but a concrete
     * `free:<lane>` candidate names its lane: only the caution
     * lanes train/caution, the clean server lanes do not — so
     * on a private-tool turn with preferFree off, clean server
     * lanes are not deferred behind own keys as if they were
     * Kilo, while caution lanes still defer to last resort.
     * An unknown/`free:auto` site-free model keeps the blanket
     * `true` (the walk's landing lane is unknown at send time;
     * the served-lane header re-judges the label after). Every
     * other provider uses its own flag (direct Kilo trains).
     */
    fun trainsOnPromptsFor(providerId: String, model: String): Boolean {
        if (providerId != SITE_FREE.id) {
            return byId(providerId)?.trainsOnPrompts == true
        }
        val lane = model.removePrefix("free:")
        return if (model.startsWith("free:") &&
            serverFreeLanes.any { it.first == lane }
        ) {
            lane in cautionServerLanes
        } else {
            true
        }
    }

    val ownKey: List<ProviderConfig> = listOf(GEMINI, GROQ, OPENROUTER)
    val keylessLanes: List<ProviderConfig> =
        listOf(SITE_FREE, KILO, UNCLOSEAI, POLLINATIONS, AI_HORDE)
            .sortedBy { it.priority }
    val all: List<ProviderConfig> = ownKey + keylessLanes

    fun byId(id: String): ProviderConfig? = all.firstOrNull { it.id == id }

    // ---- Model chains (R3 §4.3 seeds; candidates, live-verify before trust) ----
    // Excluded on purpose: paid (argon/neon/carbon, *-pro-preview), media,
    // live/tts, retired ids, `~` aliases, and meta/muse-ember-1.1:free
    // (free until 2026-12-16 only — not worth a chain slot + expiry gate).

    private fun gemini(model: String) = ModelRef(GEMINI.id, model)
    private fun groq(model: String) = ModelRef(GROQ.id, model)
    private fun openRouter(model: String) = ModelRef(OPENROUTER.id, model)

    /**
     * Tool loop + casual chat (site CHEAP_SEED parity, plus the
     * owner overflow): Flash-Lites first; only when both Lites are
     * parked/exhausted does the chain overflow to the coding-tier
     * 3.8/3.6 Flash (still free, still tool-capable) before Groq's
     * fast free model and the OpenRouter free fallbacks with the
     * auto-router as floor. Hydrogen is NEVER here — a plain "hi"
     * must not burn Hydrogen quota (site llmClient chatChain rule),
     * and the Lites' bigger quota is always spent first.
     */
    fun cheapChain(): List<ModelRef> = listOf(
        gemini("gemini-3.5-flash-lite"),
        gemini("gemini-3.1-flash-lite"),
        gemini("gemini-3.8-flash"),
        gemini("gemini-3.6-flash"),
        groq("openai/gpt-oss-20b"),
        openRouter("google/gemma-4-31b-it:free"),
        openRouter("google/gemma-4-26b-a4b-it:free"),
        openRouter("nvidia/nemotron-3-ultra-550b-a55b:free"),
        openRouter("openrouter/free"),
    )

    /** Parallel coders / build loop: Hydrogen first. */
    fun codingChain(): List<ModelRef> = listOf(
        gemini("gemini-4-hydrogen"),
        gemini("gemini-3.8-flash"),
        gemini("gemini-3.6-flash"),
        gemini("gemini-3.5-flash-lite"),
        gemini("gemini-3.1-flash-lite"),
        openRouter("nvidia/nemotron-3-ultra-550b-a55b:free"),
        openRouter("google/gemma-4-31b-it:free"),
        openRouter("google/gemma-4-26b-a4b-it:free"),
        groq("openai/gpt-oss-120b"),
        groq("openai/gpt-oss-20b"),
        openRouter("openrouter/free"),
    )

    /** Planning / reasoning / review: Hydrogen first, effort=high. */
    fun planningChain(): List<ModelRef> = listOf(
        gemini("gemini-4-hydrogen"),
        openRouter("google/gemma-4-31b-it:free"),
        openRouter("nvidia/nemotron-3-ultra-550b-a55b:free"),
        gemini("gemini-3.8-flash"),
        groq("openai/gpt-oss-120b"),
        openRouter("openrouter/free"),
    )

    /**
     * Every callable free Gemini model the site lists
     * (modelChain.ts CONFIGURED_FREE_MODELS, verified live):
     * Hydrogen, 3.8/3.6 Flash, 3.5/3.1 Flash-Lite, 2.5 Flash-Lite
     * (where still served) and Gemma 3 27B. The header selector
     * lists all of these (owner order: all site Gemini models +
     * Auto); the task chains above use only the first five.
     * Deliberately absent, as on the site: gemini-3.1-pro (no such
     * callable free id — only the paid -pro-preview), retired
     * 2.5 Pro/Flash, 3.7/3.5 Flash, and the paid Argon/Neon/Carbon.
     */
    fun siteGeminiModels(): List<ModelRef> = listOf(
        gemini("gemini-4-hydrogen"),
        gemini("gemini-3.8-flash"),
        gemini("gemini-3.6-flash"),
        gemini("gemini-3.5-flash-lite"),
        gemini("gemini-3.1-flash-lite"),
        gemini("gemini-2.5-flash-lite"),
        gemini("gemma-3-27b-it"),
    )

    /**
     * Calling (Gemini Live, bidirectional audio) models, in try order:
     * gemini-4-live first, gemini-3.8-live fallback (owner order).
     * Verified against the site catalog 2026-12-14: the site's
     * VOICE_LIVE_MODELS (server/agent/voiceLive.ts) lists
     * gemini-3.8-live + gemini-3.8-live-extended-thinking only —
     * gemini-4-live is NOT in the site catalog, so it is attempted
     * first per owner order and honestly falls through to
     * gemini-3.8-live when unavailable. These are Live-API (WebSocket
     * audio) models: they must NEVER enter a chat chain — the
     * OpenAI-compat chat endpoint cannot serve them.
     */
    fun liveCallChain(): List<ModelRef> = listOf(
        gemini("gemini-4-live"),
        gemini("gemini-3.8-live"),
    )

    fun chainFor(task: TaskClass): List<ModelRef> = when (task) {
        TaskClass.CHEAP, TaskClass.CHAT -> cheapChain()
        TaskClass.CODING -> codingChain()
        TaskClass.PLANNING -> planningChain()
    }

    /**
     * Tier for one round of a tool loop (net H2, site
     * routeTurnModel/EXECUTION_MODEL_CHAIN shape): a CODING turn's
     * first round is the plan step and runs the coding chain
     * (Hydrogen first); every later execution round runs CHEAP, so
     * routine tool rounds do not burn Hydrogen's small daily quota.
     * [escalated] (repeated tool failures = debugging) returns the
     * rest of the turn to the coding chain. PLANNING turns are the
     * thinking work itself and stay PLANNING every round; CHEAP/CHAT
     * are unchanged. [round] is 1-based.
     */
    fun loopTaskClass(
        task: TaskClass,
        round: Int,
        escalated: Boolean = false,
    ): TaskClass = when {
        escalated -> TaskClass.CODING
        task == TaskClass.CODING && round > 1 -> TaskClass.CHEAP
        else -> task
    }

    /**
     * Keyless chain, tried FIRST for casual chat / browsing / tool
     * calling (owner routing order), own cheap keys as fallback.
     * Coding/planning keep Hydrogen (own key) first — Router never
     * free-firsts those classes — but Kilo, the only native-tool
     * keyless lane, stays as the LAST fallback: with no usable own
     * key (keyless visitor, every key parked/exhausted) a build
     * turn used to die in round 1 with NoProviderAvailable even
     * though a tool-capable free lane exists. Kilo trains on
     * prompts, so Router defers it behind every own-key candidate
     * on private-tool turns (unless the owner turned free lanes
     * first on, or pinned it) and the turn stays labelled. The
     * chat-only lanes never enter coding/planning: they cannot run
     * the tool loop.
     *
     * Ranking follows the site: CODING/PLANNING and the CHEAP tool
     * loop walk the registry (coding) order; casual CHAT walks the
     * site chat ranking (chatPriority ?? priority), which demotes
     * Kilo to 85 and puts the caution lanes
     * nara/tokenharbor/xkiro/agnes last among the server lanes.
     * The direct local keyless lanes
     * (UncloseAI/Pollinations/AI Horde/Kilo) sit at the END of
     * both CHEAP and CHAT as proxy-independent fallback: they are
     * the same lanes as free:uncloseai etc. but a different
     * endpoint, so a dead site proxy (see the SITE_FREE flag
     * above) must not leave casual chat with no keyless lane at
     * all. The model selector lists both endpoints (server row
     * plus a labelled direct row, see [laneIdentity] /
     * ModelCatalog) so a direct lane can be pinned past a dead
     * proxy; routing keeps both endpoints either way. This is
     * the FULL chain (selector + pinned choice); Auto
     * candidates drop the site-free rows while
     * [SITE_FREE_PROXY_LIVE] is false or the user is signed out
     * (Router.buildCandidates).
     */
    fun freeChain(task: TaskClass): List<ModelRef> {
        fun serverRef(lane: String) = ModelRef(
            SITE_FREE.id, "free:$lane",
            supportsTools = lane !in chatOnlyServerLanes,
        )
        val registryOrder = serverFreeLanes.map { serverRef(it.first) }
        val chatOrder = serverFreeLanes
            .sortedBy { (lane, _) ->
                serverLaneChatPriority[lane]
                    ?: serverLanePriority.getValue(lane)
            }
            .map { serverRef(it.first) }
        // Direct local lanes, last: same lanes as the server
        // copies above but reachable when the site proxy is not.
        val localFallback = listOf(
            ModelRef(UNCLOSEAI.id, "", supportsTools = false),
            ModelRef(POLLINATIONS.id, "openai-fast", supportsTools = false),
            ModelRef(AI_HORDE.id, "", supportsTools = false),
            ModelRef(KILO.id, "kilo-auto/free"),
            ModelRef(KILO.id, "openrouter/free"),
        )
        return when (task) {
            TaskClass.CODING, TaskClass.PLANNING ->
                registryOrder.filter { it.supportsTools } + listOf(
                    ModelRef(KILO.id, "kilo-auto/free"),
                    ModelRef(KILO.id, "openrouter/free"),
                )
            TaskClass.CHEAP -> registryOrder + localFallback
            TaskClass.CHAT -> chatOrder + localFallback
        }.distinctBy { it.providerId to it.model }
    }

    /**
     * Lane identity: a server lane (`free:kilo` via the site
     * proxy) and its direct local copy (Kilo provider) are the
     * same upstream lane on two endpoints. Routing keeps both as
     * fallback and the header selector now lists both (server row
     * plus a labelled direct row) so a direct lane is pinnable
     * when the proxy is dead; this identity is how the two rows
     * are recognised as one lane. Non-lane refs identify by
     * provider+model.
     */
    fun laneIdentity(ref: ModelRef): String = when {
        ref.providerId == SITE_FREE.id &&
            ref.model.startsWith("free:") ->
            "lane:" + ref.model.removePrefix("free:")
        ref.providerId == UNCLOSEAI.id -> "lane:uncloseai"
        ref.providerId == POLLINATIONS.id -> "lane:pollinations"
        ref.providerId == AI_HORDE.id -> "lane:aihorde"
        ref.providerId == KILO.id -> "lane:kilo"
        else -> ref.providerId + ":" + ref.model
    }

    // ---- Turn routing (site parity: llmClient.classifyTask +
    // intentGate casual rules) ----
    // The mode buttons pick the TOOLSET; this picks the model tier
    // for a CODER-mode turn, so "hi" in the default coder mode is
    // casual chat on the cheap chain, not a Hydrogen coding call.
    // Hydrogen is reserved for planning / coding / review work.

    private val GREETING_RE = Regex(
        "^(hi+|hello+|hey+|helo+|yo+|hola|salam|assalamu\\s*alaikum|" +
            "nomoshkar|namaste|good\\s*(morning|afternoon|evening|night)|" +
            "thanks?|thank\\s*you|thx|ok|okay|bye|goodbye|হাই|হ্যালো|হেলো|" +
            "সালাম|আসসালামু\\s*আলাইকুম|নমস্কার|কেমন\\s*আছো|কেমন\\s*আছেন|" +
            "কি\\s*খবর|কী\\s*খবর|ভালো\\s*আছো|ধন্যবাদ|" +
            "শুভ\\s*(সকাল|দুপুর|সন্ধ্যা|রাত্রি)|ঠিক\\s*আছে|ওকে)$",
        RegexOption.IGNORE_CASE,
    )
    private val CASUAL_QUESTION_RE = Regex(
        "^(who are you|what can you do|how are you|what is your name|" +
            "what'?s up|তুমি কে|আপনি কে|কি করতে পারো|কী করতে পারো|" +
            "তুমি কি পারো|পরিচয় দাও|তুমি কেমন আছো)",
        RegexOption.IGNORE_CASE,
    )
    private val EXPLAIN_RE = Regex(
        "(^|\\b)(explain|what is|what are|what does|what do|how does|" +
            "how do|how is|how are|tell me about|describe|" +
            "what'?s the difference|difference between)\\b|" +
            "(ব্যাখ্যা|বুঝিয়ে|বুঝিয়ে|কীভাবে কাজ করে|কিভাবে কাজ করে|" +
            "কী জিনিস|কি জিনিস)",
        RegexOption.IGNORE_CASE,
    )
    private val OWN_CODE_RE = Regex(
        "\\b(this|my|that|the|our)\\s+" +
            "(code|file|script|function|component|repo)\\b|" +
            "(আমার|এই|ওই)\\s*(কোড|ফাইল|স্ক্রিপ্ট|রিপো|repo|code)",
        RegexOption.IGNORE_CASE,
    )
    /**
     * Own-code artifact named outright: a code fence, a source
     * filename or a source path. Checked on the prompt with URLs
     * stripped, so a pasted URL alone (even .../index.html) is
     * not own-code context and never routes CODING by itself.
     */
    private val CODE_ARTIFACT_RE = Regex(
        "```|[a-z0-9_-]+\\.(kt|kts|tsx?|jsx?|html|css|json|py|md|gradle)\\b|" +
            "[/\\\\][\\w.-]+\\.(kt|kts|tsx?|jsx?|html|css|json|py|md)\\b",
        RegexOption.IGNORE_CASE,
    )
    /**
     * Build/change verbs: their presence keeps a turn coding work.
     * English alternatives are word-bounded (with common verb forms
     * spelled out): unbounded substrings routed plain chat to the
     * Hydrogen coding chain — "important" (import), "address"
     * (add), "latest" (test), "credit" (edit), "exchange" (change).
     * Bengali alternatives stay unbounded: Java's \b is ASCII-only.
     */
    private val BUILD_CHANGE_RE = Regex(
        "\\b(build|builds|building|built|make|makes|making|create|" +
            "creates|creating|fix|fixes|fixing|fixed|repair|repairs|" +
            "repairing|debug|debugs|debugging|deploy|deploys|deploying|" +
            "publish|publishes|publishing|write|writes|writing|edit|" +
            "edits|editing|change|changes|changing|update|updates|" +
            "updating|add|adds|adding|remove|removes|removing|delete|" +
            "deletes|deleting|generate|generates|generating|design|" +
            "designs|designing|improve|improves|improving|refactor|" +
            "refactors|refactoring|move|moves|moving|rename|renames|" +
            "renaming|copy|copies|copying|convert|converts|converting|" +
            "clone|clones|cloning|import|imports|importing|export|" +
            "exports|exporting|push|pushes|pushing|install|installs|" +
            "installing|upload|uploads|uploading|download|downloads|" +
            "downloading|run|runs|test|tests|testing|implement|" +
            "implements|implementing|modify|modifies|modifying|upgrade|" +
            "upgrades|upgrading|compile|compiles|compiling)\\b|" +
            "(বানাও|বানান|বানাবো|বানাতে|তৈরি\\s*করো|তৈরি\\s*কর|" +
            "ঠিক\\s*করো|ঠিক\\s*কর|যোগ\\s*করো|মুছে|সরাও|পরিবর্তন|" +
            "লিখো|লিখবো|এডিট)",
        RegexOption.IGNORE_CASE,
    )
    /** Explicit plan/review ask (no build verb): planning chain. */
    private val PLAN_REVIEW_RE = Regex(
        "\\b(plan|plans|planning|review|reviews|reviewing|architecture|" +
            "roadmap|roadmaps)\\b|" +
            "(পরিকল্পনা|রিভিউ|পর্যালোচনা|আর্কিটেকচার)",
        RegexOption.IGNORE_CASE,
    )
    /**
     * Coding nouns/tech ONLY. A bare noun ("my shop opens at 9",
     * "আমার দোকান সকাল ৯টায় খোলে", "this game is fun") is a
     * statement, not work: it used to route CODING/Hydrogen on
     * the noun alone. [classifyPrompt] requires a build/change
     * verb (or own-code context) alongside the noun.
     */
    private val CODING_NOUN_RE = Regex(
        "\\b(websites?|web\\s?sites?|web\\s?apps?|apps?|pages?|" +
            "landing|shops?|stores?|dashboards?|portfolios?|games?|" +
            "code|codes|coding|bugs?|errors?|html|css|javascript|" +
            "typescript|react|components?|functions?|apis?|" +
            "databases?|firebase|buttons?|forms?|layouts?|repos?|" +
            "github|preview|previews|styles?|responsive|pwa)\\b|" +
            "(সাইট|অ্যাপ|কোড|ওয়েবসাইট|দোকান|গেম|ড্যাশবোর্ড|পেজ|" +
            "বাটন|ফর্ম|রিপো|গিটহাব)",
        RegexOption.IGNORE_CASE,
    )
    /**
     * Strong coding imperatives that are work even with no noun
     * named ("fix it", "deploy it", "ঠিক করো", "পুশ করো").
     * Generic verbs (make/write/add/change/run/...) are NOT here:
     * "write a report" / "make tea" stay chat unless a coding
     * noun rides along (BUILD_CHANGE_RE + CODING_NOUN_RE). The
     * possessive/article guard keeps noun uses ("my building
     * opens at 9") out. Bengali বানাবো/তৈরি করো are generic
     * (tea too), so they need a noun; বানাও/ঠিক করো/পুশ করো
     * are build imperatives in this app.
     */
    private val STRONG_CODING_VERB_RE = Regex(
        "(?<!\\b(my|the|this|that|our|your|a|an)\\s)" +
            "\\b(build|building|fix|fixing|debug|debugging|deploy|" +
            "deploying|refactor|refactoring|compile|compiling|" +
            "clone|cloning|implement|implementing)\\b|" +
            "(বানাও|বানান|ঠিক\\s*করো|ঠিক\\s*কর|পুশ\\s*করো)",
        RegexOption.IGNORE_CASE,
    )
    private val REASONING_RE = Regex(
        "\\bvs\\b\\.?|\\b(why|compare|compares|comparing|versus|analyse|" +
            "analyze|reason|reasons|reasoning|think|thinks|thinking|" +
            "decide|decides|deciding|which is better|pros and cons|" +
            "trade-?offs?|proof|calculate|calculates|calculating|math|" +
            "research|strategy|strategies|should i|what if|evaluate|" +
            "evaluates|evaluating)\\b|" +
            "(কেন|তুলনা|কোনটা ভালো|হিসাব করো)",
        RegexOption.IGNORE_CASE,
    )
    private val DEBUG_RE = Regex(
        "\\b(debug|debugging|bugs?|errors?|crash|crashes|crashing)\\b|" +
            "(ভুল|সমস্যা|ক্র্যাশ|কাজ\\s*(করে|করছে)\\s*না|" +
            "চলছে\\s*না|হচ্ছে\\s*না)",
        RegexOption.IGNORE_CASE,
    )
    /**
     * Bengali question words (script + romanised), token-bounded on
     * the Bengali block so কি inside কিছু / কে inside আমাকে do not
     * count. Bengali trivia ("ঢাকা কেন রাজধানী?", "ওয়েবসাইট কী?",
     * "দোকান কোথায়?") used to burn Hydrogen: কেন matched
     * REASONING_RE (-> PLANNING) and ওয়েবসাইট/অ্যাপ/দোকান/গেম
     * matched the coding nouns, while the English equivalents ("why is
     * Dhaka the capital", "what is a website") are cheap chat via
     * EXPLAIN_RE. A Bengali question with no build verb, no plan /
     * debug / coding-tech context is chat, not Hydrogen work.
     */
    private val BENGALI_QUESTION_RE = Regex(
        "(?<![\\u0980-\\u09FF])" +
            "(কীভাবে|কিভাবে|কোথায়|কোথায়|কখন|কেন|কেমন|কোনটা|কোনটি|" +
            "কোন|কীসের|কিসের|কী|কি|কে|কার|কত)" +
            "(?![\\u0980-\\u09FF])|" +
            "\\b(ki|keno|kothay|kokhon|kemon|konta|koto|kivabe)\\b",
        RegexOption.IGNORE_CASE,
    )
    /** Bengali script present (for bare "…?" trivia with no question word). */
    private val BENGALI_SCRIPT_RE = Regex("[\\u0980-\\u09FF]")
    /**
     * Context that keeps a Bengali question on the Hydrogen tiers:
     * an explicit plan/architecture ask, a coding-tech comparison
     * ("কোনটা ভালো, React নাকি HTML?"), a failure report
     * ("অ্যাপ কেন crash করে", "কোড কেন কাজ করে না"), or a
     * review/check ask about the user's own work. A bare coding
     * NOUN (ওয়েবসাইট/অ্যাপ/দোকান/গেম) is deliberately absent:
     * "ওয়েবসাইট কী?" is trivia, not a build.
     */
    private val BENGALI_WORK_CONTEXT_RE = Regex(
        "পরিকল্পনা|আর্কিটেকচার|রোডম্যাপ|পর্যালোচনা|" +
            // Explicit decision/compare/math asks keep PLANNING,
            // matching English "which is better" / "compare".
            "কোনটা\\s*ভালো|তুলনা|হিসাব\\s*করো|" +
            "কাজ\\s*(করে|করছে)\\s*না|চলছে\\s*না|হচ্ছে\\s*না|ধীর|" +
            "(রিভিউ|চেক|পরীক্ষা|দেখো|দেখুন)[^।?]*" +
            "(কোড|ওয়েবসাইট|অ্যাপ|সাইট|ড্যাশবোর্ড)|" +
            "(কোড|ওয়েবসাইট|অ্যাপ|সাইট|ড্যাশবোর্ড)[^।?]*" +
            "(রিভিউ|চেক|পরীক্ষা|দেখো|দেখুন|সমস্যা|ভুল)|" +
            "\\b(architecture|roadmap|debug|bug|error|crash)\\b",
        RegexOption.IGNORE_CASE,
    )
    /**
     * Coding tech named in a comparison/reasoning question stays
     * PLANNING ("কোনটা ভালো, React নাকি HTML?", "React কেন
     * ভালো?"); the same tech in a plain what-question is trivia
     * ("React কী?") and the guard below still applies.
     */
    private val CODING_TECH_RE = Regex(
        "\\b(react|html|css|javascript|typescript|firebase|api|" +
            "database|code|repo|github)\\b|কোড",
        RegexOption.IGNORE_CASE,
    )
    private val URL_OR_CODE_RE = Regex(
        "https?://|```|[a-z0-9_-]+\\.(tsx?|jsx?|html|css|json|py|md)\\b|" +
            "[/\\\\][\\w.-]+",
        RegexOption.IGNORE_CASE,
    )

    // ---- Browser-work intent (screenshot bug: "ব্রাউজার খোলো" ran
    // list_files/read_file and never opened the browser) ----
    // There was NO browser classification at all: the prompt fell to
    // CHAT, every file tool stayed on offer, and a weak free model
    // picked file tools. Owner rule (2026-12-15): browser ONLY
    // when explicitly told to work in the browser — explicit noun
    // or browse verb plus an open/act/work verb. A named site, a
    // pasted URL or GitHub/PR work alone is NOT browser work.

    private val BROWSER_NOUN_RE = Regex(
        "ব্রাউজার|\\bbrowser\\b",
        RegexOption.IGNORE_CASE,
    )

    private val BROWSER_OPEN_VERB_RE = Regex(
        "খোলো|খুলো|খুলুন|খুলে|খুলবো|চালু\\s*করো|ওপেন|যাও|যান|ঢোকো|" +
            "ঢুকো|নিয়ে\\s*যাও|দেখাও|আনো|\\bkholo\\b|\\bkhulo\\b|" +
            "\\b(open|launch|start|show|visit|navigate|load)\\b|" +
            "bring\\s+up|go\\s+to|browse\\s+to",
        RegexOption.IGNORE_CASE,
    )
    private val BROWSER_ACT_VERB_RE = Regex(
        "ক্লিক|টাইপ|স্ক্রল|রিলোড|পিছনে\\s*যাও|স্ন্যাপশট|ব্যবহার|" +
            "\\b(click|type|scroll|reload|refresh|snapshot)\\b|" +
            "go\\s+back|read\\s+the\\s+page|" +
            "পেজটা\\s*পড়ো|পেজ\\s*পড়ো",
        RegexOption.IGNORE_CASE,
    )
    /** Web object an open verb can target without naming the browser. */
    private val WEB_OBJECT_RE = Regex(
        "ওয়েবসাইট|ওয়েবপেজ|লিংক|website|web\\s?page|webpage|\\blink\\b",
        RegexOption.IGNORE_CASE,
    )
    private val PASTED_URL_RE = Regex(
        "https?://[^\\s]+|www\\.[^\\s]+",
        RegexOption.IGNORE_CASE,
    )
    private val DOMAIN_RE = Regex(
        "\\b[a-z0-9-]+(\\.[a-z0-9-]+)*\\." +
            "(com|net|org|io|dev|app|co|bd|in|me|ai|xyz|site|online|" +
            "info|edu|gov)(\\.[a-z]{2})?(/[^\\s]*)?",
        RegexOption.IGNORE_CASE,
    )
    /** Well-known site names (EN + Bengali) -> home page. */
    private val KNOWN_SITES: List<Pair<Regex, String>> = listOf(
        "\\byoutube\\b|ইউটিউব" to "https://www.youtube.com",
        "\\bfacebook\\b|ফেসবুক" to "https://www.facebook.com",
        "\\binstagram\\b|ইনস্টাগ্রাম" to "https://www.instagram.com",
        "\\bwhatsapp\\b|হোয়াটসঅ্যাপ|হোয়াটস অ্যাপ" to "https://web.whatsapp.com",
        "\\bgithub\\b|গিটহাব" to "https://github.com",
        "\\bgmail\\b|জিমেইল" to "https://mail.google.com",
        "\\bchatgpt\\b|চ্যাটজিপিটি" to "https://chatgpt.com",
        "\\bwikipedia\\b|উইকিপিডিয়া" to "https://www.wikipedia.org",
        "\\bdaraz\\b|দারাজ" to "https://www.daraz.com.bd",
        "\\bamazon\\b|অ্যামাজন" to "https://www.amazon.com",
        "\\blinkedin\\b|লিংকডইন" to "https://www.linkedin.com",
        "\\bgoogle\\b|গুগল" to "https://www.google.com",
    ).map { (pattern, url) ->
        Regex(pattern, RegexOption.IGNORE_CASE) to url
    }

    private fun cleanUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('.', ',', '!', '?', '।', ')', ']', '"', '\'')
        return if (trimmed.startsWith("http", ignoreCase = true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    /**
     * The browser-work ask in [prompt], or null when the prompt is
     * not asking to open / navigate / act in the in-app browser.
     * Pure and side-effect free so the engine, the voice path and
     * tests all route on the same verdict.
     */
    fun detectBrowserIntent(prompt: String): BrowserIntent? {
        val text = prompt.trim()
        if (text.isEmpty()) return null
        // Negated open ("ব্রাউজার খুলো না", "don't open the browser")
        // is an instruction NOT to browse: the open verb alone used
        // to surface/navigate the browser anyway. Only the negator
        // near the verb counts, but adverbs may sit between them
        // ("don't ever open…", "খুলো এখন না", "এখনই না খুলে…") —
        // "খোলো না হলে…" / "খোলো এখন না হলে…" (otherwise,
        // with or without comma/আর) still opens. The যাবে না
        // prohibition ("ব্যবহার/ক্লিক/স্ক্রল/ওপেন করা যাবে না",
        // "যাওয়া যাবে না"), a comma correction ("ব্রাউজার খোলো,
        // না …" / "খোলো, না") and "do not under any
        // circumstances open…" are negations too; না হলে stays
        // positive in every form.
        if (Regex(
                // Bengali verb + না, every open/act/browse verb.
                "(খোলো|খুলো|খুলুন|খুলবেন|খুলবে|ঢুকো|ঢোকো|যাও|যান|দেখো|" +
                    "চেক((?:\\s+(?:এখনই|এখন|আজকে|আজ))?\\s*কর(ো|বেন|বে))?|পড়ো|" +
                    "টাইপ((?:\\s+(?:এখনই|এখন|আজকে|আজ))?\\s*কর(ো|বেন|বে))?|স্ক্রল((?:\\s+(?:এখনই|এখন|আজকে|আজ))?\\s*কর(ো|বেন|বে))?|" +
                    "কাজ(?:\\s+(?:এখনই|এখন|আজকে|আজ))?\\s*কর(ো|বেন|বে)|ব্যবহার(?:\\s+(?:এখনই|এখন|আজকে|আজ))?\\s*কর(ো|বেন|বে)|" +
                    "চালু(?:\\s+(?:এখনই|এখন|আজকে|আজ))?\\s*কর(ো|বেন|বে)|" +
                    "ব্রাউজ(িং)?(?:\\s+(?:এখনই|এখন|আজকে|আজ))?\\s*কর(ো|বেন|বে)|" +
                    "ক্লিক((?:\\s+(?:এখনই|এখন|আজকে|আজ))?\\s*কর(ো|বেন|বে))?)" +
                    "(?:\\s+(?:এখনই|এখন|আজকে|আজ|কখনো|কখনও|ভুলেও))*\\s*না(?![\\s,]*হলে)($|[\\s,।.!?])|" +
                    // যাবে না prohibition: "ব্যবহার করা যাবে না",
                    // "ক্লিক/স্ক্রল/ওপেন করা যাবে না", "যাওয়া
                    // যাবে না", "খোলা যাবে না" (না হলে = otherwise
                    // stays positive, comma or not).
                    // (সার্চ/লগইন deliberately absent: "না হলে
                    // লগইন করা যাবে না" is a consequence clause
                    // after a positive open, not a prohibition.)
                    "(ব্যবহার|ক্লিক|স্ক্রল|যাওয়া|ওপেন|খোলা|ব্রাউজ|টাইপ)" +
                    "(?:\\s*করা)?" +
                    "(?:\\s+(?:এখনই|এখন|আজকে|আজ|কখনো|কখনও|ভুলেও))*" +
                    "\\s*যাবে\\s*না(?![\\s,]*হলে)($|[\\s,।.!?])|" +
                    // Comma correction: "ব্রাউজার খোলো, না" /
                    // "ওপেন করো, না।" — the trailing না retracts
                    // the open just asked for ("খোলো, না হলে…"
                    // is otherwise, not a correction, and the
                    // terminal anchor keeps it positive).
                    "(খোলো|খুলো|খুলুন|ওপেন\\s*করো|ব্যবহার\\s*করো|" +
                    "ব্রাউজ\\s*করো)[^।.!?]{0,40},\\s*না\\s*($|[।.!?])|" +
                    "\\b(kholo|khulo|khulben|khulbe)" +
                    "(?:\\s+(?:ekhon|aj|kokhono))*\\s+na(?![\\s,]*hole)($|[\\s,।.!?])|" +
                    // "ব্রাউজার ছাড়া…", "browser না খুলে…"
                    "(ব্রাউজার|\\bbrowser\\b)(?:\\s+(?:এখনই|এখন|আজকে|আজ|কখনো|কখনও|ভুলেও))*\\s*" +
                    "(ছাড়া|না(?:\\s+(?:এখনই|এখন|আজকে|আজ|কখনো|কখনও|ভুলেও))*\\s+খুলে)|" +
                    "(ব্রাউজার|\\bbrowser\\b)[^।.!?]{0,16}" +
                    "(ব্যবহার|\\buse\\b)\\s*না\\s*করে|" +
                    "\\bno\\s+browser\\b|" +
                    "(\\bbrowse\\b|\\bbrowser\\s+use\\b|\\bopen\\b|ওপেন|" +
                    "\\blogin\\b|লগইন|সার্চ)(?:\\s+(?:এখনই|এখন|আজকে|আজ))?\\s*কর(ো|বেন|বে)(?:\\s+(?:এখনই|এখন|আজকে|আজ|কখনো|কখনও|ভুলেও))*\\s*না(?![\\s,]*হলে)($|[\\s,।.!?])|" +
                    "\\bwithout\\s+(the\\s+)?browser\\b|" +
                    "\\bnot\\s+(?:ever\\s+|really\\s+)?in\\s+(the\\s+)?browser\\b|" +
                    // "under no circumstances open…" with no do-not.
                    "\\b(under\\s+no\\s+circumstances|in\\s+no\\s+case)" +
                    "\\s+(open|launch|start|show|visit|navigate|browse|" +
                    "use|go|click|type|scroll)\\b|" +
                    "\\b(don't|do not|never|dont)" +
                    "(?:\\s+(?:ever|please|just|really|actually|now|" +
                    "again|directly|automatically|even|at\\s+all|" +
                    // "do not under any circumstances open…"
                    "under\\s+any\\s+circumstances|" +
                    "under\\s+no\\s+circumstances|in\\s+any\\s+case|" +
                    "at\\s+any\\s+cost|for\\s+any\\s+reason))*\\s+" +
                    "(open|launch|start|show|visit|navigate|browse|use|go|" +
                    "check|read|look|click|type|scroll|reload|login|search)\\b",
                RegexOption.IGNORE_CASE,
            ).containsMatchIn(text)
        ) {
            return null
        }
        val hasBrowserNoun = BROWSER_NOUN_RE.containsMatchIn(text)
        // Owner rule (2026-12-15): browser ONLY when explicitly
        // told to work in the browser, otherwise never. A named
        // site ("youtube খোলো"), a pasted URL, a web-page object
        // or GitHub PR/push work is NOT a
        // browser ask. Returning null keeps the browser tab
        // closed and browse_* tools off the turn entirely
        // (AgentEngine strips them when there is no intent).
        // Explicit browse verb without the noun also counts:
        // "ব্রাউজ করো", "ব্রাউজিং করো", "browse youtube/this page".
        val explicitBrowseVerb = Regex(
            "ব্রাউজ(িং)?\\s*(করো|করে|করুন|কর)($|[\\s,।.!?])|" +
                "\\bbrowse\\s+(to|the|this|that|koro)\\b|" +
                "\\bbrowse\\s+করো|" +
                "\\bbrowse\\s+[a-z0-9]|" +
                "\\buse\\s+(the\\s+)?browser\\b|" +
                "\\bbrowser\\s+use\\s*করো",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(text)
        if (!hasBrowserNoun && !explicitBrowseVerb) return null
        val hasOpenVerb = BROWSER_OPEN_VERB_RE.containsMatchIn(text)
        val hasActVerb = BROWSER_ACT_VERB_RE.containsMatchIn(text)
        val pastedUrl = PASTED_URL_RE.find(text)?.value
        val domain = if (pastedUrl == null) {
            DOMAIN_RE.find(text)?.value
        } else {
            null
        }
        val knownSite = KNOWN_SITES.firstOrNull { (re, _) ->
            re.containsMatchIn(text)
        }?.second
        val url = pastedUrl?.let(::cleanUrl)
            ?: domain?.let(::cleanUrl)
            ?: knownSite

        // Broad verbs (দেখো/চেক/check/কাজ/login…) count only with
        // a locative browser phrase, so "check the browser code"
        // and "browser app বানাও, code দেখো" stay coding turns.
        val locativeBrowserAct = Regex(
            "ব্রাউজারে(?!র)|ব্রাউজার\\s*দিয়ে|\\bbrowser\\s*-?\\s*এ(?!র)|" +
                "\\bin\\s+the\\s+browser\\b|\\bon\\s+the\\s+browser\\b|" +
                "\\busing\\s+(the\\s+)?browser\\b|" +
                "\\buse\\s+(the\\s+)?browser\\b",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(text) && Regex(
            "দেখো|চেক|পড়ো|কাজ|ব্যবহার|লগইন|সার্চ|\\blogin\\b|" +
                "\\b(check|read|look|click|type|scroll|work|search)\\b|ক্লিক",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(text)
        val explicitBrowserAsk = explicitBrowseVerb ||
            locativeBrowserAct ||
            (hasBrowserNoun && (hasOpenVerb || hasActVerb))
        val namedDestinationAsk = hasOpenVerb &&
            (pastedUrl != null || domain != null || knownSite != null)
        val webObjectAsk = hasOpenVerb && WEB_OBJECT_RE.containsMatchIn(text)
        // A pasted URL beside an explicit browser ask navigates
        // there; without one we already returned null above.
        val bareUrlAsk = (pastedUrl != null || domain != null) &&
            !text.contains('@') &&
            text.split(Regex("\\s+")).size <= 3
        if (!explicitBrowserAsk && !namedDestinationAsk &&
            !webObjectAsk && !bareUrlAsk
        ) {
            return null
        }
        // Explanation about browsers ("ব্রাউজার কী", "how does a
        // browser work") with no destination is chat, not work.
        if (hasBrowserNoun && url == null &&
            EXPLAIN_RE.containsMatchIn(text) && !hasActVerb &&
            Regex("কী|কি|কীভাবে|কিভাবে|what|how|explain|ব্যাখ্যা")
                .containsMatchIn(text) &&
            !Regex("খোলো|খুলো|খুলুন|open\\s+(the\\s+)?browser|browser\\s+খোল")
                .containsMatchIn(text)
        ) {
            return null
        }
        // Mixed turn: a build/change ask rides along, so the
        // browser surfaces but tools must NOT narrow to browse_*.
        // Length alone is NOT mixed work: a long, detailed sole
        // browser ask stays a restricted browser turn.
        val mixedWithWork = BUILD_CHANGE_RE.containsMatchIn(text)
        if (mixedWithWork && !explicitBrowserAsk &&
            !namedDestinationAsk
        ) {
            // e.g. "build a website like https://…" — the URL is
            // reference material for coding, not a navigate ask.
            return null
        }
        val kind = when {
            url != null &&
                (hasOpenVerb || bareUrlAsk || explicitBrowserAsk) ->
                BrowserIntentKind.NAVIGATE
            // "ব্রাউজারে পিছনে যাও" carries the open verb যাও but is
            // page actuation, not a surface-only open.
            hasActVerb && !Regex(
                "খোলো|খুলো|খুলুন|open|launch|show|দেখাও",
                RegexOption.IGNORE_CASE,
            ).containsMatchIn(text) -> BrowserIntentKind.ACT
            else -> BrowserIntentKind.OPEN
        }
        return BrowserIntent(
            kind = kind,
            url = if (kind == BrowserIntentKind.NAVIGATE) url else null,
            restrictTools = !mixedWithWork,
        )
    }

    /** True when [prompt] asks for in-app browser work. */
    fun isBrowserWork(prompt: String): Boolean =
        detectBrowserIntent(prompt) != null

    /**
     * Model tier for one user prompt (site classifyTask + intent
     * gate): greeting / casual / pure explanation -> [TaskClass.CHAT]
     * (cheap chain, never Hydrogen); explicit browser work
     * ("ব্রাউজার খোলো") -> [TaskClass.CHEAP], the tool-capable cheap
     * chain — never CHAT (a casual/no-tool read is how the browser
     * ask ended up running file tools) and never CODING/Hydrogen;
     * explicit plan/review or reasoning -> [TaskClass.PLANNING];
     * build/code work -> [TaskClass.CODING]; anything else is chat
     * on the cheap chain (tools stay available — only the model
     * tier differs, so a misread costs quality, never capability).
     * A mixed browser+coding turn keeps its coding classification;
     * only a sole browser ask ([BrowserIntent.restrictTools])
     * short-circuits here.
     */
    fun classifyPrompt(prompt: String): TaskClass {
        val trimmed = prompt.trim()
        if (trimmed.isEmpty()) return TaskClass.CHAT
        val clean = trimmed.lowercase()
            .replace(Regex("[!?.।,~`'\"]+"), "").trim()
        if (GREETING_RE.matches(clean)) return TaskClass.CHAT
        // Combined greeting, e.g. "আসসালামু আলাইকুম, কেমন আছো?"
        val segments = trimmed.split(Regex("[,،;]+"))
            .map {
                it.lowercase().replace(Regex("[!?.।~`'\"]+"), "").trim()
            }
            .filter { it.isNotEmpty() }
        if (segments.size > 1 && segments.all {
                GREETING_RE.matches(it) || CASUAL_QUESTION_RE.containsMatchIn(it)
            }
        ) {
            return TaskClass.CHAT
        }
        if (CASUAL_QUESTION_RE.containsMatchIn(clean) &&
            clean.split(Regex("\\s+")).size <= 8
        ) {
            return TaskClass.CHAT
        }
        // Browser work before explanation/coding: "open
        // https://…" carries a URL and
        // "ব্রাউজার খোলো" matches nothing (chat) — both are CHEAP
        // tool work. Mixed browser+coding turns fall through so
        // the coding half keeps its tier.
        if (detectBrowserIntent(trimmed)?.restrictTools == true) {
            return TaskClass.CHEAP
        }
        // Bengali trivia / plain question: cheap chat, never
        // Hydrogen. কেন alone used to route "ঢাকা কেন রাজধানী?"
        // to PLANNING and a bare coding noun routed "ওয়েবসাইট
        // কী?" / "দোকান কোথায়?" / "গেম কী?" to CODING. The guard
        // yields to a build verb, the user's own code, a URL/code
        // reference, plan/debug/review context, and a coding-tech
        // comparison — those keep their Hydrogen tiers below.
        val bengaliQuestion = BENGALI_QUESTION_RE.containsMatchIn(trimmed) ||
            (BENGALI_SCRIPT_RE.containsMatchIn(trimmed) &&
                (trimmed.contains('?') || trimmed.contains('？')))
        if (bengaliQuestion &&
            !BUILD_CHANGE_RE.containsMatchIn(trimmed) &&
            !OWN_CODE_RE.containsMatchIn(trimmed) &&
            !URL_OR_CODE_RE.containsMatchIn(trimmed) &&
            !BENGALI_WORK_CONTEXT_RE.containsMatchIn(trimmed) &&
            !(REASONING_RE.containsMatchIn(trimmed) &&
                CODING_TECH_RE.containsMatchIn(trimmed))
        ) {
            return TaskClass.CHAT
        }
        // Pure explanation (site STEP 7): cheap direct answer, unless
        // a build/change verb or the user's own code keeps it work.
        if (EXPLAIN_RE.containsMatchIn(trimmed) &&
            !BUILD_CHANGE_RE.containsMatchIn(trimmed) &&
            !OWN_CODE_RE.containsMatchIn(trimmed) &&
            !URL_OR_CODE_RE.containsMatchIn(trimmed)
        ) {
            return TaskClass.CHAT
        }
        // Plan/review first when no build verb: "plan a website" and
        // "review my code" are Hydrogen planning work, not coding.
        if (PLAN_REVIEW_RE.containsMatchIn(trimmed) &&
            !BUILD_CHANGE_RE.containsMatchIn(trimmed)
        ) {
            return TaskClass.PLANNING
        }
        // Reasoning/compare with no build or debug verb is planning
        // work even when it names coding topics ("which is better,
        // react or plain html"); a debug/error ask stays coding.
        if (REASONING_RE.containsMatchIn(trimmed) &&
            !BUILD_CHANGE_RE.containsMatchIn(trimmed) &&
            !DEBUG_RE.containsMatchIn(trimmed)
        ) {
            return TaskClass.PLANNING
        }
        // CODING needs work context, never a bare noun or a bare
        // URL: "my shop opens at 9", Bengali statements naming
        // দোকান/ওয়েবসাইট/অ্যাপ and a pasted URL alone are chat.
        // Work = own-code context (my/this code, আমার কোড, a
        // source filename/fence), a strong coding imperative
        // ("fix it"), a build/change verb WITH a coding noun
        // ("add a button", "ওয়েবসাইট বানাবো"), or a failure
        // report about a coding noun ("অ্যাপ কেন crash করে").
        // URLs are stripped first so ".../index.html" in a
        // pasted link is not mistaken for an own source file,
        // while "build a website like https://…" keeps its verb.
        val work = trimmed.replace(
            Regex("https?://\\S+|www\\.\\S+", RegexOption.IGNORE_CASE),
            " ",
        )
        val codingNoun = CODING_NOUN_RE.containsMatchIn(work)
        if (OWN_CODE_RE.containsMatchIn(work) ||
            CODE_ARTIFACT_RE.containsMatchIn(work) ||
            STRONG_CODING_VERB_RE.containsMatchIn(work) ||
            (BUILD_CHANGE_RE.containsMatchIn(work) && codingNoun) ||
            (DEBUG_RE.containsMatchIn(work) && codingNoun)
        ) {
            return TaskClass.CODING
        }
        return TaskClass.CHAT
    }

    /**
     * Display name for a model, matching the site's catalog labels
     * (secretsManager PROVIDER_CATALOG / apiOrchestrator curated
     * list): "Gemini 3.5 Flash Lite", "Gemini 4 Hydrogen",
     * "OpenRouter Free Auto-Router", "GPT-OSS 120B", … Unknown ids
     * (discovery lanes) are prettified, never shown as a raw
     * `provider/model-id` slug.
     */
    fun modelLabel(providerId: String, model: String): String {
        val bare = bareModelId(providerId, model.trim())
        fun pretty(id: String): String = id
            .substringAfterLast('/')
            .split('-', '_')
            .filter { it.isNotEmpty() }
            .joinToString(" ") { word ->
                when {
                    word.equals("gpt", true) -> "GPT"
                    word.equals("oss", true) -> "OSS"
                    word.equals("ai", true) -> "AI"
                    word.any { it.isDigit() } -> word.uppercase()
                    else -> word.replaceFirstChar { it.uppercase() }
                }
            }
        // Server free lanes are `free:<laneId>` ids: label them
        // with the lane's own name ("Z.ai (free)"), never the
        // prettified slug ("Free:zai") the generic path produced.
        if (bare.startsWith("free:")) {
            val lane = bare.removePrefix("free:")
            return serverFreeLanes.firstOrNull { it.first == lane }
                ?.second ?: "${pretty(lane)} (free)"
        }
        // The Kilo gateway serving an `openrouter/free` model id
        // is not the user's own OpenRouter key lane: name the
        // gateway so the activity label cannot claim otherwise.
        if (providerId == KILO.id && bare == "openrouter/free") {
            return "Kilo Gateway OpenRouter Free Auto-Router"
        }
        MODEL_LABELS[bare]?.let { return it }
        MODEL_LABELS[bare.removeSuffix(":free")]?.let {
            return "$it (:free)"
        }
        if (bare.isBlank()) {
            // No lane named: the server lanes as a whole,
            // served by the live site /api/free proxy.
            if (providerId == SITE_FREE.id) {
                return "Server free lanes"
            }
            return byId(providerId)?.displayName ?: providerId
        }
        val free = bare.endsWith(":free")
        val name = pretty(bare.removeSuffix(":free"))
        return if (free) "$name (:free)" else name
    }

    private val MODEL_LABELS = mapOf(
        "gemini-3.5-flash-lite" to "Gemini 3.5 Flash Lite",
        "gemini-3.8-flash" to "Gemini 3.8 Flash",
        "gemini-3.6-flash" to "Gemini 3.6 Flash",
        "gemini-3.1-flash-lite" to "Gemini 3.1 Flash Lite",
        "gemini-2.5-flash-lite" to "Gemini 2.5 Flash Lite",
        "gemma-3-27b-it" to "Gemma 3 27B",
        "gemini-3.1-pro" to "Gemini 3.1 Pro",
        "gemini-4-hydrogen" to "Gemini 4 Hydrogen",
        "gemini-4-live" to "Gemini 4 Live",
        "gemini-3.8-live" to "Gemini 3.8 Live",
        "openrouter/free" to "OpenRouter Free Auto-Router",
        "kilo-auto/free" to "Kilo Free Auto-Router",
        "openai/gpt-oss-120b" to "GPT-OSS 120B",
        "openai/gpt-oss-20b" to "GPT-OSS 20B",
        "google/gemma-4-31b-it" to "Gemma 4 31B",
        "google/gemma-4-26b-a4b-it" to "Gemma 4 26B",
        "nvidia/nemotron-3-ultra-550b-a55b" to "Nemotron 3 Ultra 550B",
        "openai-fast" to "Pollinations OpenAI Fast (free)",
    )

    /** Gemini wants bare ids: strip `google/` or `gemini/` prefixes (R8 §1.1). */
    fun bareModelId(providerId: String, model: String): String =
        if (providerId == GEMINI.id) {
            model.removePrefix("google/").removePrefix("gemini/")
        } else {
            model
        }

    /** OpenRouter free check: `:free` suffix or the free auto-router. */
    fun isFreeOpenRouterModel(model: String): Boolean =
        model == "openrouter/free" || model.endsWith(":free")

    /**
     * Free-only gate for an explicit model pick (M8): the curated
     * chains are free by construction, but a caller-supplied model id
     * must not smuggle a paid model onto a free-only provider.
     * Blank (discovery) models pass; the resolved id is re-checked by
     * the Router before sending.
     */
    fun isFreeModel(providerId: String, model: String): Boolean {
        if (model.isBlank()) return true
        val m = model.lowercase()
        // Non-chat models are never a free chat pick on any lane
        // (pass-3 L1): image/embedding/tts/live ids must not slip
        // through an explicit pick or a discovery catalog.
        if (NON_CHAT_MARKERS.any { m.contains(it) }) return false
        return when (providerId) {
            SITE_FREE.id -> serverFreeLanes.any { m == "free:${it.first}" }
            OPENROUTER.id, KILO.id ->
                isFreeOpenRouterModel(m) || m == "kilo-auto/free"
            GEMINI.id -> PAID_GEMINI_MARKERS.none { m.contains(it) }
            // Groq keys can be on a paid tier (pass-3 L1): only
            // known free-tier model families pass an explicit pick.
            GROQ.id -> GROQ_FREE_MARKERS.any { m.contains(it) }
            // Remaining keyless lanes carry no credential, so they
            // cannot bill a paid model.
            else -> true
        }
    }

    private val PAID_GEMINI_MARKERS = listOf(
        "-pro", "-ultra", "-max", "-premium", "argon", "neon", "carbon",
        "nano-banana", "imagen", "veo", "lyria", "deep-research",
    )

    private val NON_CHAT_MARKERS = listOf(
        "embed", "-image", "image-generation", "imagen", "nano-banana",
        "-tts", "text-to-speech", "whisper", "veo", "lyria",
        // Live/native-audio ids a discovery catalog can rotate in:
        // the chat endpoint cannot serve them, and picking one
        // burned the lane's only discovery slot for the turn.
        "-live", "native-audio", "realtime", "transcription",
    )

    private val GROQ_FREE_MARKERS = listOf(
        "gpt-oss-20b", "gpt-oss-120b", "llama-3.3-70b", "llama-3.1-8b",
        "llama-4-scout", "llama-4-maverick", "qwen3-32b", "kimi-k2",
        "compound", "gemma2-9b",
    )
}
