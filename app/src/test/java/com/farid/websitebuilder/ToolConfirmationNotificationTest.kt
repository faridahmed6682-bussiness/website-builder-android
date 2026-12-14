package com.farid.websitebuilder

import com.farid.websitebuilder.bg.PendingToolConfirmations
import com.farid.websitebuilder.bg.ToolConfirmationNotification
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Background spoken-turn confirmation registry: a notification tap
 * resolves the exact pending call it was minted for, exactly once.
 * Unknown / replayed / cancelled tokens approve nothing.
 */
class ToolConfirmationNotificationTest {

    @Test
    fun resolveIsOneShotAndBoundToToken() = runBlocking {
        val first = PendingToolConfirmations.register("token-a")
        val second = PendingToolConfirmations.register("token-b")
        assertTrue(
            PendingToolConfirmations.resolve(
                "token-a",
                ToolConfirmationNotification.Outcome.APPROVED,
            ),
        )
        assertEquals(
            ToolConfirmationNotification.Outcome.APPROVED,
            first.await(),
        )
        // Replay of the same tap: no-op, cannot flip the answer.
        assertFalse(
            PendingToolConfirmations.resolve(
                "token-a",
                ToolConfirmationNotification.Outcome.DECLINED,
            ),
        )
        // The other pending call is untouched by token-a's answer.
        assertFalse(second.isCompleted)
        assertTrue(
            PendingToolConfirmations.resolve(
                "token-b",
                ToolConfirmationNotification.Outcome.DECLINED,
            ),
        )
        assertEquals(
            ToolConfirmationNotification.Outcome.DECLINED,
            second.await(),
        )
    }

    @Test
    fun unknownAndCancelledTokensApproveNothing() {
        assertFalse(
            PendingToolConfirmations.resolve(
                "never-registered",
                ToolConfirmationNotification.Outcome.APPROVED,
            ),
        )
        val pending = PendingToolConfirmations.register("token-c")
        PendingToolConfirmations.cancel("token-c")
        assertTrue(pending.isCancelled)
        // A late tap after timeout/cancel resolves nothing.
        assertFalse(
            PendingToolConfirmations.resolve(
                "token-c",
                ToolConfirmationNotification.Outcome.APPROVED,
            ),
        )
    }

    @Test
    fun duplicateRegistrationCannotHijackPendingCall() = runBlocking {
        val original = PendingToolConfirmations.register("token-d")
        val hijack = PendingToolConfirmations.register("token-d")
        // The colliding registration is declined at once; the
        // original wait still belongs to its own call.
        assertEquals(
            ToolConfirmationNotification.Outcome.DECLINED,
            hijack.await(),
        )
        assertFalse(original.isCompleted)
        assertTrue(
            PendingToolConfirmations.resolve(
                "token-d",
                ToolConfirmationNotification.Outcome.APPROVED,
            ),
        )
        assertEquals(
            ToolConfirmationNotification.Outcome.APPROVED,
            original.await(),
        )
    }
}
