package com.farid.websitebuilder.net

/** Which routing family one selectable model belongs to. */
enum class ModelChoiceKind { AUTO, FREE, OWN, LIVE }

/**
 * One row of the header model selector. [ref] is null only for Auto
 * (no pin: the normal task chains decide). A blank [ModelRef.model]
 * is a discovery free lane (UncloseAI / AI Horde), resolved by the
 * Router at send time exactly as in the free chain.
 */
data class ModelChoice(
    val ref: ModelRef?,
    val kind: ModelChoiceKind,
    val title: String,
    val detail: String,
)

/**
 * Every model the app can route to, for the header selector: Auto,
 * the keyless free lanes, the own-key Gemini / Groq / OpenRouter
 * models from the task chains, and the Gemini Live call models.
 * Built from [Providers] chains so the selector can never offer a
 * model routing does not know (and a chain change updates it).
 *
 * A pin is a preference, not a lock: the Router tries the pinned
 * chat model first and still falls back through the normal chain.
 * Live models are call-only (WebSocket audio): pinning one never
 * sends it to the chat endpoint — [chatPin] returns null for it and
 * [liveCallOrder] puts it first for the call layer to consume.
 */
object ModelCatalog {

    fun choices(): List<ModelChoice> =
        listOf(autoChoice()) + freeChoices() + ownChoices() + liveChoices()

    private fun autoChoice() = ModelChoice(
        ref = null,
        kind = ModelChoiceKind.AUTO,
        title = "Auto",
        detail = "Best available model for each message (default)",
    )

    private fun freeChoices(): List<ModelChoice> =
        // Dedupe by lane identity: the CHAT chain ends with
        // direct local copies of server lanes (proxy-independent
        // fallback for routing), but the selector shows each
        // lane once — the server row, which comes first.
        Providers.freeChain(TaskClass.CHAT)
            .distinctBy { Providers.laneIdentity(it) }
            .map { ref ->
            val provider = Providers.byId(ref.providerId)
            val notes = mutableListOf(
                if (ref.providerId == Providers.SITE_FREE.id) {
                    "Server free lane · site order fallback"
                } else {
                    "Free lane"
                },
            )
            if (ref.model.isBlank()) notes += "model auto-discovered"
            val lane = ref.model.removePrefix("free:")
            if (ref.providerId == Providers.SITE_FREE.id &&
                lane in Providers.cautionServerLanes
            ) {
                // Agnes/Kilo/TokenHarbor/xKiro/Nara: caution lanes,
                // chat-ranked last where the site demotes them.
                notes += "caution lane, may train on prompts"
            } else if (provider?.trainsOnPrompts == true &&
                ref.providerId != Providers.SITE_FREE.id
            ) {
                notes += "may train on prompts"
            }
            if (provider?.supportsTools == false || !ref.supportsTools) {
                notes += "chat only, no tools"
            }
            ModelChoice(
                ref = ref,
                kind = ModelChoiceKind.FREE,
                title = Providers.serverFreeLanes
                    .firstOrNull { "free:${it.first}" == ref.model }
                    ?.second
                    ?: Providers.modelLabel(ref.providerId, ref.model),
                detail = notes.joinToString(" · "),
            )
        }

    private fun ownChoices(): List<ModelChoice> {
        // All site Gemini models first (owner order: every Gemini
        // model the site lists, incl. 2.5 Flash-Lite and Gemma 3
        // 27B which no task chain uses), then the union of every
        // own-key task chain, grouped Gemini, Groq, OpenRouter;
        // first appearance orders each group (Hydrogen first for
        // Gemini, 120B before 20B for Groq).
        val union = (
            Providers.siteGeminiModels() +
                Providers.codingChain() +
                Providers.planningChain() +
                Providers.cheapChain()
            ).distinctBy { it.providerId to it.model }
        return Providers.ownKey.flatMap { provider ->
            union.filter { it.providerId == provider.id }.map { ref ->
                ModelChoice(
                    ref = ref,
                    kind = ModelChoiceKind.OWN,
                    title = Providers.modelLabel(ref.providerId, ref.model),
                    detail = "Own key · ${provider.displayName}",
                )
            }
        }
    }

    private fun liveChoices(): List<ModelChoice> =
        Providers.liveCallChain().map { ref ->
            ModelChoice(
                ref = ref,
                kind = ModelChoiceKind.LIVE,
                title = Providers.modelLabel(ref.providerId, ref.model),
                detail = "Live call only · own Gemini key",
            )
        }

    /** The catalog row for a stored pin; null for Auto/stale pins. */
    fun choiceFor(providerId: String, model: String): ModelChoice? {
        if (providerId.isBlank()) return null
        return choices().firstOrNull { choice ->
            choice.ref?.providerId == providerId &&
                choice.ref.model == model
        }
    }

    /** Header label for a stored pin ("Auto" when unpinned/stale). */
    fun headerLabel(providerId: String, model: String): String =
        choiceFor(providerId, model)?.title ?: "Auto"

    /**
     * The pin as a chat-routing preference: only free-lane and
     * own-key rows qualify. Auto, a live-call pin and a stale pin
     * (model left the catalog) all route as Auto.
     */
    fun chatPin(providerId: String, model: String): ModelRef? =
        choiceFor(providerId, model)
            ?.takeIf {
                it.kind == ModelChoiceKind.FREE ||
                    it.kind == ModelChoiceKind.OWN
            }
            ?.ref

    /**
     * Live-call try order for a stored pin: a pinned live model
     * first, the rest of [Providers.liveCallChain] as fallback;
     * any other pin keeps the default order.
     */
    fun liveCallOrder(providerId: String, model: String): List<ModelRef> {
        val chain = Providers.liveCallChain()
        val pinned = choiceFor(providerId, model)
            ?.takeIf { it.kind == ModelChoiceKind.LIVE }
            ?.ref
            ?: return chain
        return listOf(pinned) + chain.filter { it != pinned }
    }

    /**
     * Live-API (audio) model id: never a chat candidate, whatever
     * lane or discovery catalog offered it.
     */
    fun isLiveModelId(model: String): Boolean =
        model.lowercase().contains("-live")
}
