package com.farid.websitebuilder

import com.farid.websitebuilder.browser.BrowserViewOptions
import com.farid.websitebuilder.browser.BrowserViewOptions.PopupDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Browser view options: desktop-site UA toggle, popup/login
 * windows and the third-party-cookie opt-in. Defaults stay safe
 * (desktop off, third-party cookies off, popups only from a user
 * gesture or an in-flight agent action), and the popup fence in
 * the controller source keeps private/cleartext refusal.
 */
class BrowserViewOptionsTest {

    @Test
    fun desktopModeSwapsUserAgentAndOffRestoresDefault() {
        val device = "Mozilla/5.0 (Linux; Android 14; SM-A075F)"
        assertEquals(
            BrowserViewOptions.DESKTOP_USER_AGENT,
            BrowserViewOptions.userAgent(true, device),
        )
        assertEquals(device, BrowserViewOptions.userAgent(false, device))
        // No captured default yet: leave the current UA alone.
        assertNull(BrowserViewOptions.userAgent(false, null))
        assertTrue(
            BrowserViewOptions.DESKTOP_USER_AGENT.contains("X11; Linux")
        )
        assertFalse(
            BrowserViewOptions.DESKTOP_USER_AGENT.contains("Android")
        )
    }

    @Test
    fun popupNeedsGestureOrAgentAction() {
        assertEquals(
            PopupDecision.ALLOW,
            BrowserViewOptions.popupDecision(
                isUserGesture = true, agentActionActive = false,
                sessionReady = true, destroyed = false, openPopups = 0,
            ),
        )
        // Agent synthetic click opening an OAuth window: no gesture,
        // but the action is in flight.
        assertEquals(
            PopupDecision.ALLOW,
            BrowserViewOptions.popupDecision(
                isUserGesture = false, agentActionActive = true,
                sessionReady = true, destroyed = false, openPopups = 1,
            ),
        )
        // Page timer / ad script on its own: refused.
        assertEquals(
            PopupDecision.REFUSE_NO_GESTURE,
            BrowserViewOptions.popupDecision(
                isUserGesture = false, agentActionActive = false,
                sessionReady = true, destroyed = false, openPopups = 0,
            ),
        )
    }

    @Test
    fun popupRefusedWithoutSessionOrPastCap() {
        assertEquals(
            PopupDecision.REFUSE_SESSION,
            BrowserViewOptions.popupDecision(
                isUserGesture = true, agentActionActive = false,
                sessionReady = false, destroyed = false, openPopups = 0,
            ),
        )
        assertEquals(
            PopupDecision.REFUSE_SESSION,
            BrowserViewOptions.popupDecision(
                isUserGesture = true, agentActionActive = true,
                sessionReady = true, destroyed = true, openPopups = 0,
            ),
        )
        assertEquals(
            PopupDecision.REFUSE_LIMIT,
            BrowserViewOptions.popupDecision(
                isUserGesture = true, agentActionActive = false,
                sessionReady = true, destroyed = false,
                openPopups = BrowserViewOptions.MAX_POPUP_WINDOWS,
            ),
        )
    }

    @Test
    fun thirdPartyCookiesFollowExplicitOptInOnly() {
        assertFalse(BrowserViewOptions.thirdPartyCookiesEnabled(false))
        assertTrue(BrowserViewOptions.thirdPartyCookiesEnabled(true))
    }

    @Test
    fun controllerWiringKeepsFences() {
        val controller = File(
            "app/src/main/java/com/farid/websitebuilder/browser/" +
                "BrowserController.kt"
        ).let { if (it.exists()) it else File(
            "src/main/java/com/farid/websitebuilder/browser/" +
                "BrowserController.kt"
        ) }.readText()
        // Multi-window on, gated by the pure decision.
        assertTrue(controller.contains("setSupportMultipleWindows(true)"))
        assertTrue(controller.contains("BrowserViewOptions.popupDecision"))
        assertTrue(controller.contains("override fun onCreateWindow"))
        assertTrue(controller.contains("override fun onCloseWindow"))
        // Popup fence: private/cleartext refusal, no allowance.
        assertTrue(controller.contains("makePopupClient"))
        assertTrue(
            controller.contains("Blocked login-window navigation")
        )
        // Download fence shared with popups.
        assertTrue(controller.contains("popup.setDownloadListener"))
        // Third-party cookies default off, opt-in only.
        assertTrue(
            controller.contains("var thirdPartyCookies: Boolean = false")
        )
        assertTrue(controller.contains("setAcceptThirdPartyCookies"))
        // Desktop toggle installs the desktop UA.
        assertTrue(controller.contains("fun setDesktopMode"))
        // Popups die with blank/destroy (account switch safety).
        assertTrue(controller.contains("closeAllPopups()"))
    }

    @Test
    fun fragmentWiringHasTogglesAndPopupOverlay() {
        val fragment = File(
            "app/src/main/java/com/farid/websitebuilder/browser/" +
                "BrowserFragment.kt"
        ).let { if (it.exists()) it else File(
            "src/main/java/com/farid/websitebuilder/browser/" +
                "BrowserFragment.kt"
        ) }.readText()
        assertTrue(fragment.contains("Desktop: On"))
        assertTrue(fragment.contains("3P cookies: On"))
        assertTrue(fragment.contains("Close sign-in window"))
        assertTrue(fragment.contains("closeTopPopup()"))
        // Defaults: restored options fall back to false.
        assertTrue(fragment.contains("getBoolean(prefix + uid, false)"))
    }
}
