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
        // Native REST (grounding, image/TTS, thoughtSignature) is a
        // separate client, not this slice.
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

    /** Tool loop + casual chat: Flash-Lites first, Hydrogen last/never. */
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

    fun chainFor(task: TaskClass): List<ModelRef> = when (task) {
        TaskClass.CHEAP, TaskClass.CHAT -> cheapChain()
        TaskClass.CODING -> codingChain()
        TaskClass.PLANNING -> planningChain()
    }

    /**
     * Keyless fallback chain. Coding/planning get Kilo only (the sole
     * native-tool keyless lane); chat walks all four by priority.
     * Empty model = resolve via discovery at call time (Router does this).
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
