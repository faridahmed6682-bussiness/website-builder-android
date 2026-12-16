package com.farid.websitebuilder

import com.farid.websitebuilder.browser.BrowserController
import com.farid.websitebuilder.browser.BrowserController.Companion.SessionWaitDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression: the agent's first browse_navigate right after the
 * browser tab surfaces used to fail instantly with "Saved sign-ins
 * are still being restored" because cookie restore had not
 * finished yet. Agent/user navigation now waits (bounded) for the
 * restore, fails fast on a failed restore / closed tab, and only
 * reports the old error after the wait times out.
 */
class BrowserSessionRestoreWaitTest {

    private fun decision(
        ready: Boolean = false,
        failed: Boolean = false,
        destroyed: Boolean = false,
        timedOut: Boolean = false,
    ) = BrowserController.sessionWaitDecision(
        ready = ready,
        failed = failed,
        destroyed = destroyed,
        timedOut = timedOut,
    )

    private fun sourceFile(name: String): String = File(
        "app/src/main/java/com/farid/websitebuilder/browser/$name",
    ).let {
        if (it.exists()) it else File(
            "src/main/java/com/farid/websitebuilder/browser/$name",
        )
    }.readText()

    @Test
    fun pendingRestoreWaitsInsteadOfFailing() {
        assertEquals(SessionWaitDecision.WAIT, decision())
    }

    @Test
    fun readyRestoreProceeds() {
        assertEquals(SessionWaitDecision.READY, decision(ready = true))
        // Ready wins even if the deadline passed in the same tick:
        // a restore that just completed is not a timeout.
        assertEquals(
            SessionWaitDecision.READY,
            decision(ready = true, timedOut = true),
        )
    }

    @Test
    fun failedRestoreFailsFast() {
        assertEquals(SessionWaitDecision.FAILED, decision(failed = true))
    }

    @Test
    fun closedTabFailsFast() {
        assertEquals(
            SessionWaitDecision.CLOSED,
            decision(destroyed = true),
        )
        // Closed wins over ready/failed: never act on a dead tab.
        assertEquals(
            SessionWaitDecision.CLOSED,
            decision(ready = true, destroyed = true),
        )
        assertEquals(
            SessionWaitDecision.CLOSED,
            decision(failed = true, destroyed = true),
        )
    }

    @Test
    fun pendingRestoreTimesOutBounded() {
        assertEquals(
            SessionWaitDecision.TIMED_OUT,
            decision(timedOut = true),
        )
        assertTrue(BrowserController.SESSION_RESTORE_WAIT_MS in 5_000L..30_000L)
    }

    @Test
    fun agentAndUserNavigationWaitForRestore() {
        val controller = sourceFile("BrowserController.kt")
        // Agent actions wait before taking the action mutex, and
        // user navigation waits the same way; the chargeAction
        // sessionReady guard remains as the race backstop.
        assertTrue(controller.contains("awaitSessionReady()?.let { throw it }"))
        assertTrue(
            controller.contains(
                "awaitSessionReady(forUser = true)",
            ),
        )
        assertTrue(controller.contains("if (!sessionReady) {"))
        val fragment = sourceFile("BrowserFragment.kt")
        assertTrue(
            fragment.contains(
                "setSessionRestoreFailed(state == RestoreState.FAILED)",
            ),
        )
        // A failed restore is retried once automatically for a
        // waiting navigation, not left paused until the user taps Go.
        assertTrue(controller.contains("onRestoreRetryRequested"))
        assertTrue(
            fragment.contains(
                "ctrl.onRestoreRetryRequested = { retryRestore() }",
            ),
        )
    }
}
