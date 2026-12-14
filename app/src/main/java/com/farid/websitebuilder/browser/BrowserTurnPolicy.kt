package com.farid.websitebuilder.browser

import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.net.BrowserIntent
import com.farid.websitebuilder.net.BrowserIntentKind

/**
 * Tool routing for one browser-work turn (screenshot bug:
 * "ব্রাউজার খোলো" ran list_files/read_file, browser never opened).
 *
 * [com.farid.websitebuilder.net.Providers.detectBrowserIntent]
 * decides THAT a prompt is browser work; this policy decides what
 * the turn may call. Pure functions over tool-name sets so the
 * engine hook is three lines and unit tests pin the contract:
 *
 * 1. [restrictedNames] — a sole browser ask keeps ONLY browse_*
 *    (plus ask_question): no file, GitHub, skill, delegate or web
 *    tools on offer, so a weak free model cannot wander into
 *    list_files/read_file instead of opening the browser.
 * 2. [forcedFirstTool] — the first call is forced, not suggested:
 *    browse_navigate to the named URL, or browse_snapshot for a
 *    bare open/act ask (snapshot is read-only, needs no
 *    confirmation card, and proves the surfaced tab's state).
 *    Navigate keeps its existing confirmation gate — the user
 *    asking to open a site does not waive the signed-in-browser
 *    actuation card.
 * 3. [directive] — the system-prompt note naming the forced tool,
 *    so the model plans around the restriction instead of
 *    apologising for missing file tools.
 *
 * Auto-surface is the caller's half: the engine/wiring must show
 * the browser tab BEFORE the first model round of a browser-work
 * turn (and offer the browser handler even when the tab was never
 * hosted in this process — surfacing is what creates the
 * controller). Surfacing only inside browse_navigate is
 * unreachable when browse_* was never advertised.
 */
object BrowserTurnPolicy {

    /**
     * [allowed] narrowed for [intent]. A mixed browser+coding turn
     * ([BrowserIntent.restrictTools] false) keeps the full set.
     * When no browse_* tool is in [allowed] at all (browser handler
     * not wired), the result is ask_question-only rather than the
     * full set: falling back to file tools is exactly the bug, so
     * the turn must ask/explain instead of silently doing file work.
     */
    fun restrictedNames(
        allowed: Set<String>,
        intent: BrowserIntent,
    ): Set<String> {
        if (!intent.restrictTools) return allowed
        return allowed intersect (ToolDefs.BROWSER_TOOLS + ToolDefs.ASK_QUESTION)
    }

    /**
     * The tool the first model round must call, or null when the
     * turn is mixed (no forcing) or the forced tool is not in
     * [restricted] (browser not wired — see [restrictedNames]).
     */
    fun forcedFirstTool(
        intent: BrowserIntent,
        restricted: Set<String>,
    ): String? {
        if (!intent.restrictTools) return null
        val forced = when (intent.kind) {
            BrowserIntentKind.NAVIGATE -> ToolDefs.BROWSE_NAVIGATE
            BrowserIntentKind.OPEN, BrowserIntentKind.ACT ->
                ToolDefs.BROWSE_SNAPSHOT
        }
        return forced.takeIf { it in restricted }
    }

    /** System-prompt note for a browser-work turn. */
    fun directive(intent: BrowserIntent): String {
        val destination = intent.url?.let {
            " The user named this exact destination: $it — " +
                "navigate there, do not invent a different URL."
        } ?: " The user named no destination: do not invent a URL."
        val restriction = if (intent.restrictTools) {
            " Only browse_* tools are available this turn; file, " +
                "GitHub and skill tools are intentionally absent " +
                "because this is browser work, not project work. " +
                "Never claim you opened the browser without a " +
                "browse_* tool result."
        } else {
            " Surface the browser first, then continue with the " +
                "rest of the request."
        }
        return "Browser-work turn: the user asked to use the " +
            "in-app browser. Your first tool call must be a " +
            "browse_* tool." + destination + restriction +
            " Reply in the user's language (Bengali when they " +
            "wrote Bengali)."
    }
}
