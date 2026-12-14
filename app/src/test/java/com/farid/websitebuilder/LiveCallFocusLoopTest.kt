package com.farid.websitebuilder

import com.farid.websitebuilder.bg.VoiceCommands
import com.farid.websitebuilder.bg.VoiceCommands.FocusLossAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Self-audio focus loop: the out-of-process SpeechRecognizer/TTS
 * engines steal audio focus from LiveCallService, which used to
 * treat it as a GSM call, cancel the recognizer, steal focus back
 * and restart it — "paused for another call" on repeat. These are
 * the pure decisions the service now routes focus loss through.
 */
class LiveCallFocusLoopTest {

    private data class Case(
        val name: String,
        val canDuck: Boolean = false,
        val selfAudioActive: Boolean = false,
        val msSinceSelfAudioStart: Long = Long.MAX_VALUE,
        val telephonyActive: Boolean = false,
        val rapidLossCycles: Int = 0,
        val expected: FocusLossAction,
    )

    @Test
    fun focusLossActionTable() {
        val cases = listOf(
            // Our own STT/TTS stealing focus is not another call.
            Case(
                "self STT active is ignored",
                selfAudioActive = true,
                msSinceSelfAudioStart = 10_000L,
                expected = FocusLossAction.IGNORE_SELF,
            ),
            Case(
                "self TTS active is ignored",
                selfAudioActive = true,
                msSinceSelfAudioStart = 0L,
                expected = FocusLossAction.IGNORE_SELF,
            ),
            // Just-started self audio, flag already cleared.
            Case(
                "self audio started just now is ignored",
                msSinceSelfAudioStart = 0L,
                expected = FocusLossAction.IGNORE_SELF,
            ),
            Case(
                "self audio window upper bound is ignored",
                msSinceSelfAudioStart = 2_500L,
                expected = FocusLossAction.IGNORE_SELF,
            ),
            // Outside the window a loss is a real suspension.
            Case(
                "after self audio window suspends",
                msSinceSelfAudioStart = 2_501L,
                expected = FocusLossAction.SUSPEND,
            ),
            Case(
                "never-started self audio suspends",
                msSinceSelfAudioStart = Long.MAX_VALUE,
                expected = FocusLossAction.SUSPEND,
            ),
            Case(
                "negative elapsed is not the self window",
                msSinceSelfAudioStart = -1L,
                expected = FocusLossAction.SUSPEND,
            ),
            Case(
                "plain focus loss suspends",
                msSinceSelfAudioStart = 60_000L,
                expected = FocusLossAction.SUSPEND,
            ),
            // A real phone call always wins over self-audio.
            Case(
                "telephony suspends even while self audio active",
                selfAudioActive = true,
                msSinceSelfAudioStart = 0L,
                telephonyActive = true,
                expected = FocusLossAction.SUSPEND,
            ),
            Case(
                "telephony suspends even in self window",
                msSinceSelfAudioStart = 100L,
                telephonyActive = true,
                expected = FocusLossAction.SUSPEND,
            ),
            Case(
                "telephony suspends even after circuit breaker",
                telephonyActive = true,
                rapidLossCycles = 99,
                expected = FocusLossAction.SUSPEND,
            ),
            Case(
                "telephony suspends even when duckable",
                canDuck = true,
                telephonyActive = true,
                expected = FocusLossAction.SUSPEND,
            ),
            // Duckable loss only ducks, self audio or not.
            Case(
                "duckable loss ducks",
                canDuck = true,
                expected = FocusLossAction.DUCK,
            ),
            Case(
                "duckable loss ducks over self audio",
                canDuck = true,
                selfAudioActive = true,
                msSinceSelfAudioStart = 0L,
                expected = FocusLossAction.DUCK,
            ),
            // Circuit breaker: repeated rapid cycles stop the fight.
            Case(
                "two rapid cycles still suspend",
                msSinceSelfAudioStart = 60_000L,
                rapidLossCycles = 2,
                expected = FocusLossAction.SUSPEND,
            ),
            Case(
                "three rapid cycles trip the breaker",
                msSinceSelfAudioStart = 60_000L,
                rapidLossCycles = 3,
                expected = FocusLossAction.IGNORE_SELF,
            ),
            Case(
                "many rapid cycles stay ignored",
                rapidLossCycles = Int.MAX_VALUE,
                expected = FocusLossAction.IGNORE_SELF,
            ),
        )
        for (case in cases) {
            assertEquals(
                case.name,
                case.expected,
                VoiceCommands.focusLossAction(
                    canDuck = case.canDuck,
                    selfAudioActive = case.selfAudioActive,
                    msSinceSelfAudioStart = case.msSinceSelfAudioStart,
                    telephonyActive = case.telephonyActive,
                    rapidLossCycles = case.rapidLossCycles,
                ),
            )
        }
    }

    @Test
    fun focusRetryDelayIsCappedBackoff() {
        assertEquals(4_000L, VoiceCommands.focusRetryDelayMs(0))
        assertEquals(15_000L, VoiceCommands.focusRetryDelayMs(1))
        assertEquals(30_000L, VoiceCommands.focusRetryDelayMs(2))
        assertEquals(60_000L, VoiceCommands.focusRetryDelayMs(3))
        // No more automatic retry from attempt 4 on.
        assertNull(VoiceCommands.focusRetryDelayMs(4))
        assertNull(VoiceCommands.focusRetryDelayMs(5))
        assertNull(VoiceCommands.focusRetryDelayMs(100))
        assertNull(VoiceCommands.focusRetryDelayMs(-1))
    }
}
