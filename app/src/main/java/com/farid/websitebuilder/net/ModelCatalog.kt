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

    /**
     * Honest server-lane label: the site serves the /api/free
     * proxy live (verified 2026-12-15, see
     * Providers.SITE_FREE_PROXY_LIVE), but it needs sign-in —
     * signed out, Auto skips these rows and the direct lanes
     * behind them serve instead.
     */
    const val SITE_PROXY_LIVE_DETAIL =
        "Server free lane · live via site /api/free proxy · " +
            "sign-in required"

    /**
     * Selector note, matching Router.buildCandidates +
     * App.freeLanePolicy exactly: a pin is tried first (even a
     * free pin on coding/planning), unpinned coding/planning
     * start on own keys with tool-capable free lanes as fallback
     * (chat-only lanes never enter those chains), and free-off
     * only skips free lanes while a usable own key exists —
     * with none, keyless lanes still run so the app never dies.
     */
    const val SELECTOR_NOTE =
        "The pinned model is tried first; if it fails, Auto " +
            "fallback continues. Coding and planning start on " +
            "your own keys (Hydrogen first), but a pinned free " +
            "lane is still tried first there, and tool-capable " +
            "free lanes are the fallback if your keys fail or " +
            "you have none; chat-only free lanes never run " +
            "coding/planning. With free lanes off and a usable " +
            "own key, free lanes (including a free pin) are " +
            "skipped; with no usable own key they still run as " +
            "the keyless fallback. Server free lanes run " +
            "through the site's live /api/free proxy and need " +
            "sign-in; signed out, Auto skips them and direct " +
            "lanes still run. A pinned caution lane (Agnes, " +
            "Kilo, TokenHarbor, xKiro, Nara) may be served by " +
            "a clean lane instead for owner/admin accounts, " +
            "so that pin does not guarantee the caution lane " +
            "itself runs. Live models are for calls only."

    fun choices(): List<ModelChoice> =
        listOf(autoChoice()) + freeChoices() + ownChoices() + liveChoices()

    private fun autoChoice() = ModelChoice(
        ref = null,
        kind = ModelChoiceKind.AUTO,
        title = "Auto",
        detail = "Best available model for each message (default)",
    )

    private fun freeChoices(): List<ModelChoice> =
        // Server rows first (site chat ranking), then the direct
        // local copies the CHAT chain ends with (UncloseAI /
        // Pollinations / AI Horde / Kilo x2). The direct rows are
        // listed on purpose, labelled direct: deduping them away
        // by lane identity made a direct lane unpinnable, so a
        // Kilo pin could only ever reach the site proxy and died
        // with it even though the direct endpoint was healthy.
        Providers.freeChain(TaskClass.CHAT)
            .distinctBy { it.providerId to it.model }
            .map { ref ->
            val provider = Providers.byId(ref.providerId)
            val direct = ref.providerId != Providers.SITE_FREE.id
            val notes = mutableListOf(
                if (direct) {
                    "Direct free lane · bypasses site proxy"
                } else {
                    SITE_PROXY_LIVE_DETAIL
                },
            )
            if (ref.model.isBlank()) notes += "model auto-discovered"
            val lane = ref.model.removePrefix("free:")
            if (ref.providerId == Providers.SITE_FREE.id &&
                lane in Providers.cautionServerLanes
            ) {
                // Agnes/Kilo/TokenHarbor/xKiro/Nara: caution lanes,
                // chat-ranked last where the site demotes them.
                // Honesty: for owner/admin accounts the site may
                // serve a pinned caution lane from a clean lane
                // instead — the pin is a preference, not a
                // guarantee that lane runs (see SELECTOR_NOTE).
                notes += "caution lane, may train on prompts"
                notes += "a pin here may be served by a clean " +
                    "lane instead for owner/admin accounts"
            }
            if (ref.providerId == Providers.SITE_FREE.id &&
                lane == "longcat"
            ) {
                // LongCat has no confirmed server-side key: the
                // row stays listed (never hidden), but it may be
                // unconfigured on the site and fail over.
                notes += "may be unconfigured server-side"
            } else if (provider?.trainsOnPrompts == true &&
                ref.providerId != Providers.SITE_FREE.id
            ) {
                notes += "may train on prompts"
            }
            if (provider?.supportsTools == false || !ref.supportsTools) {
                notes += "chat only, no tools"
            }
            // modelLabel names server lanes ("Z.ai (free)") and
            // direct lanes alike, so selector titles and activity
            // labels can never drift apart.
            val baseTitle =
                Providers.modelLabel(ref.providerId, ref.model)
            ModelChoice(
                ref = ref,
                kind = ModelChoiceKind.FREE,
                // Direct rows share a lane name with their server
                // row; the suffix keeps the two pins distinct.
                // Server rows are live now and carry no suffix;
                // the detail line names the proxy + sign-in.
                title = if (direct) {
                    "$baseTitle · direct"
                } else {
                    baseTitle
                },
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

    /** Strong-model pin target: own-key Gemini 4 Hydrogen. */
    const val STRONG_PIN_MODEL = "gemini-4-hydrogen"

    /**
     * The strong pin as a routing ref, taken from the own-key
     * catalog rows so the quick pin can never name a model the
     * selector/routing does not know. Null only if Hydrogen ever
     * leaves the own-key chains (then the quick row hides).
     */
    fun strongPinRef(): ModelRef? = ownChoices()
        .firstOrNull { it.ref?.model == STRONG_PIN_MODEL }?.ref

    /** True when the stored pin IS the strong pin. */
    fun isStrongPinned(providerId: String, model: String): Boolean {
        val ref = strongPinRef() ?: return false
        return providerId == ref.providerId && model == ref.model
    }

    /**
     * Live-API (audio) model id: never a chat candidate, whatever
     * lane or discovery catalog offered it.
     */
    fun isLiveModelId(model: String): Boolean =
        model.lowercase().contains("-live")
}
