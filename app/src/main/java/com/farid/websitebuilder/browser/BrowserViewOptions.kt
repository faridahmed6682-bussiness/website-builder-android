package com.farid.websitebuilder.browser

/**
 * Pure decisions for the user-facing browser view options:
 * desktop-site mode, popup (login) windows and third-party
 * cookies. Kept free of Android types so the fences are unit
 * testable on the JVM; [BrowserController] applies them.
 *
 * Safe defaults: desktop mode OFF (the device user agent),
 * third-party cookies OFF (first-party sign-in still works,
 * embedded trackers/iframes get no cookie jar), and popups only
 * from a real user gesture or while an agent action is in flight
 * (the agent's synthetic click that opens an OAuth window carries
 * no gesture). A page timer/ad script opening windows on its own
 * is refused.
 */
object BrowserViewOptions {

    /** Desktop Chrome user agent used while desktop mode is on. */
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** Hard cap on stacked popup/login windows. */
    const val MAX_POPUP_WINDOWS = 3

    /**
     * User agent to install: the desktop string in desktop mode,
     * otherwise the WebView's own default (captured before any
     * override, so toggling off restores it exactly). Null means
     * "leave the current value alone" (no default captured yet).
     */
    fun userAgent(desktopMode: Boolean, defaultUserAgent: String?): String? =
        if (desktopMode) DESKTOP_USER_AGENT else defaultUserAgent

    enum class PopupDecision {
        ALLOW,
        REFUSE_NO_GESTURE,
        REFUSE_SESSION,
        REFUSE_LIMIT,
    }

    /**
     * Whether a `window.open` / `target=_blank` may create a popup
     * window. Refused while the cookie session is not ready (a
     * popup must never load with the previous account's jar) or
     * after destroy, refused past [MAX_POPUP_WINDOWS], and refused
     * without a user gesture unless an agent action is currently
     * executing (its click is the cause of the login window).
     */
    fun popupDecision(
        isUserGesture: Boolean,
        agentActionActive: Boolean,
        sessionReady: Boolean,
        destroyed: Boolean,
        openPopups: Int,
    ): PopupDecision = when {
        destroyed || !sessionReady -> PopupDecision.REFUSE_SESSION
        openPopups >= MAX_POPUP_WINDOWS -> PopupDecision.REFUSE_LIMIT
        !isUserGesture && !agentActionActive ->
            PopupDecision.REFUSE_NO_GESTURE
        else -> PopupDecision.ALLOW
    }

    /**
     * Third-party cookies follow the user's explicit opt-in only;
     * the stored default is OFF and nothing else may turn them on.
     */
    fun thirdPartyCookiesEnabled(userOptIn: Boolean): Boolean = userOptIn
}
