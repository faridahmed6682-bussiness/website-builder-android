package com.farid.websitebuilder

import com.farid.websitebuilder.bg.VoiceCommands
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Live-call start latch: MainActivity paints callActive optimistically
 * when it fires startForegroundService. A refused promotion (the
 * POST_NOTIFICATIONS prompt backgrounding the activity before the
 * async mic-FGS promotion, focus denied, permission revoked) never
 * entered inCall and emitted no state change, so the latch stayed
 * true and every later phone-icon tap only reopened the panel.
 * [VoiceCommands.shouldClearUnconfirmedCall] is the watchdog decision
 * that clears it; the service additionally emits a distinct terminal
 * state (lastEndedAtWallMs) so the collector clears it immediately.
 */
class VoiceCallStartLatchTest {

    private val start = 1_000_000L
    private val timeout = VoiceCommands.CALL_START_CONFIRM_TIMEOUT_MS

    @Test
    fun unconfirmedStartClearsAfterConfirmWindow() {
        assertTrue(
            VoiceCommands.shouldClearUnconfirmedCall(
                optimisticActive = true,
                serviceInCall = false,
                startedAtMs = start,
                nowMs = start + timeout,
            ),
        )
        assertTrue(
            VoiceCommands.shouldClearUnconfirmedCall(
                optimisticActive = true,
                serviceInCall = false,
                startedAtMs = start,
                nowMs = start + timeout + 60_000L,
            ),
        )
    }

    @Test
    fun confirmedOrFreshStartIsNeverCleared() {
        // Service confirmed the call: never clear, however old.
        assertFalse(
            VoiceCommands.shouldClearUnconfirmedCall(
                optimisticActive = true,
                serviceInCall = true,
                startedAtMs = start,
                nowMs = start + timeout + 60_000L,
            ),
        )
        // Still inside the confirm window: promotion may be in flight.
        assertFalse(
            VoiceCommands.shouldClearUnconfirmedCall(
                optimisticActive = true,
                serviceInCall = false,
                startedAtMs = start,
                nowMs = start + timeout - 1L,
            ),
        )
        // No optimistic latch / no start recorded: nothing to clear.
        assertFalse(
            VoiceCommands.shouldClearUnconfirmedCall(
                optimisticActive = false,
                serviceInCall = false,
                startedAtMs = start,
                nowMs = start + timeout + 60_000L,
            ),
        )
        assertFalse(
            VoiceCommands.shouldClearUnconfirmedCall(
                optimisticActive = true,
                serviceInCall = false,
                startedAtMs = 0L,
                nowMs = start + timeout + 60_000L,
            ),
        )
    }
}
