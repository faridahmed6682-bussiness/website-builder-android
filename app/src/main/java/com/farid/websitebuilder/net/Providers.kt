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

    val ownKey: List<ProviderConfig> = listOf(GEMINI, GROQ, OPENROUTER)
    val keylessLanes: List<ProviderConfig> =
        listOf(KILO, UNCLOSEAI, POLLINATIONS, AI_HORDE).sortedBy { it.priority }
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
     * Tool loop + casual chat (site CHEAP_SEED parity): Flash-Lites
     * first, then Groq's fast free model, then the OpenRouter free
     * fallbacks with the auto-router as floor. Hydrogen and the
     * coding-tier 3.8/3.6 Flash are NEVER here — a plain "hi" must
     * not burn Hydrogen quota (site llmClient chatChain rule).
     */
    fun cheapChain(): List<ModelRef> = listOf(
        gemini("gemini-3.5-flash-lite"),
        gemini("gemini-3.1-flash-lite"),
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
     * the tool loop. Empty model = discovery.
     */
    fun freeChain(task: TaskClass): List<ModelRef> = when (task) {
        TaskClass.CODING, TaskClass.PLANNING -> listOf(
            ModelRef(KILO.id, "kilo-auto/free"),
            ModelRef(KILO.id, "openrouter/free"),
        )
        TaskClass.CHEAP, TaskClass.CHAT -> listOf(
            ModelRef(KILO.id, "kilo-auto/free"),
            ModelRef(KILO.id, "openrouter/free"),
            ModelRef(UNCLOSEAI.id, "", supportsTools = false),
            ModelRef(POLLINATIONS.id, "openai-fast", supportsTools = false),
            ModelRef(AI_HORDE.id, "", supportsTools = false),
        )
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
        "\\b(this|my|that|the)\\s+(code|file|script|function|component|repo)\\b",
        RegexOption.IGNORE_CASE,
    )
    /** Build/change verbs: their presence keeps a turn coding work. */
    private val BUILD_CHANGE_RE = Regex(
        "(build|make|create|fix|repair|debug|deploy|publish|write|edit|" +
            "change|update|add|remove|delete|generate|design|improve|" +
            "refactor|move|rename|copy|convert|clone|import|export|push|" +
            "install|upload|download|run|test|implement|modify|upgrade|" +
            "compile|বানাও|বানান|তৈরি\\s*করো|তৈরি\\s*কর|ঠিক\\s*করো|" +
            "ঠিক\\s*কর|যোগ\\s*করো|মুছে|সরাও|পরিবর্তন|লিখো|এডিট)",
        RegexOption.IGNORE_CASE,
    )
    /** Explicit plan/review ask (no build verb): planning chain. */
    private val PLAN_REVIEW_RE = Regex(
        "(\\bplan\\b|planning|\\breview\\b|architecture|roadmap|" +
            "পরিকল্পনা|রিভিউ|পর্যালোচনা|আর্কিটেকচার)",
        RegexOption.IGNORE_CASE,
    )
    private val CODING_RE = Regex(
        "(build|make|create|website|web\\s?site|web\\s?app|\\bapp\\b|" +
            "\\bpage\\b|landing|shop|store|dashboard|portfolio|game|code|" +
            "coding|fix|bug|error|debug|deploy|html|css|javascript|" +
            "typescript|react|component|function|api|database|firebase|" +
            "button|form|layout|design|clone|import|repo|github|preview|" +
            "edit|change|update|add|remove|style|responsive|pwa|install|" +
            "বানাও|বানান|তৈরি\\s*করো|তৈরি\\s*কর|ঠিক\\s*করো|ঠিক\\s*কর|" +
            "সাইট|অ্যাপ|কোড|ওয়েবসাইট|দোকান|গেম|ড্যাশবোর্ড)",
        RegexOption.IGNORE_CASE,
    )
    private val REASONING_RE = Regex(
        "(why|compare|versus|vs\\.?|analyse|analyze|reason|think|decide|" +
            "which is better|pros and cons|trade-?off|proof|calculate|" +
            "math|research|strategy|should i|what if|evaluate|" +
            "কেন|তুলনা|কোনটা ভালো|হিসাব করো)",
        RegexOption.IGNORE_CASE,
    )
    private val DEBUG_RE = Regex(
        "(debug|bug|error|crash|ভুল|সমস্যা)",
        RegexOption.IGNORE_CASE,
    )
    private val URL_OR_CODE_RE = Regex(
        "https?://|```|[a-z0-9_-]+\\.(tsx?|jsx?|html|css|json|py|md)\\b|" +
            "[/\\\\][\\w.-]+",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Model tier for one user prompt (site classifyTask + intent
     * gate): greeting / casual / pure explanation -> [TaskClass.CHAT]
     * (cheap chain, never Hydrogen); explicit plan/review or
     * reasoning -> [TaskClass.PLANNING]; build/code work ->
     * [TaskClass.CODING]; anything else is chat on the cheap chain
     * (tools stay available — only the model tier differs, so a
     * misread costs quality, never capability).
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
        if (URL_OR_CODE_RE.containsMatchIn(trimmed) ||
            CODING_RE.containsMatchIn(trimmed)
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
        MODEL_LABELS[bare]?.let { return it }
        MODEL_LABELS[bare.removeSuffix(":free")]?.let {
            return "$it (:free)"
        }
        if (bare.isBlank()) {
            return byId(providerId)?.displayName ?: providerId
        }
        val free = bare.endsWith(":free")
        val pretty = bare.removeSuffix(":free")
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
        return if (free) "$pretty (:free)" else pretty
    }

    private val MODEL_LABELS = mapOf(
        "gemini-3.5-flash-lite" to "Gemini 3.5 Flash Lite",
        "gemini-3.8-flash" to "Gemini 3.8 Flash",
        "gemini-3.6-flash" to "Gemini 3.6 Flash",
        "gemini-3.1-flash-lite" to "Gemini 3.1 Flash Lite",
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
    )

    private val GROQ_FREE_MARKERS = listOf(
        "gpt-oss-20b", "gpt-oss-120b", "llama-3.3-70b", "llama-3.1-8b",
        "llama-4-scout", "llama-4-maverick", "qwen3-32b", "kimi-k2",
        "compound", "gemma2-9b",
    )
}
