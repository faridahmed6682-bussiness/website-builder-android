package com.farid.websitebuilder

import com.farid.websitebuilder.bg.GeminiLiveProtocol
import com.farid.websitebuilder.bg.LiveConnectOutcome
import com.farid.websitebuilder.bg.NotificationSettingsAction
import com.farid.websitebuilder.bg.NotificationSettingsDecision
import com.farid.websitebuilder.bg.VoiceCommands
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Slice H live-call / background fixes: audio mode vs GSM,
 * SETUP_FAILED model break + error-frame classification, goAway
 * socket close, AgentWork join-before-advance, recognizer
 * language only on LANGUAGE_* errors, notification
 * disabled-in-settings routing.
 */
class SliceHLiveCallBgFixTest {

    // AudioManager modes: NORMAL=0 RINGTONE=1 IN_CALL=2 IN_COMM=3.

    @Test
    fun audioModeNeverSetOverGsmCall() {
        assertTrue(VoiceCommands.isTelephonyAudioMode(1))
        assertTrue(VoiceCommands.isTelephonyAudioMode(2))
        assertFalse(VoiceCommands.isTelephonyAudioMode(0))
        assertFalse(VoiceCommands.isTelephonyAudioMode(3))
        // Setting IN_COMMUNICATION over a ringing/live GSM call
        // stomped its routing.
        assertFalse(VoiceCommands.shouldSetCommunicationMode(1))
        assertFalse(VoiceCommands.shouldSetCommunicationMode(2))
        assertTrue(VoiceCommands.shouldSetCommunicationMode(0))
        assertTrue(VoiceCommands.shouldSetCommunicationMode(3))
    }

    @Test
    fun audioModeRestoredOnlyWhileStillOurs() {
        // We set IN_COMM, still IN_COMM, previous NORMAL: restore.
        assertTrue(
            VoiceCommands.shouldRestoreAudioMode(
                modeSetByUs = true, currentMode = 3, previousMode = 0,
            ),
        )
        // GSM call took the mode meanwhile: never stomp it with
        // our stale previous value.
        assertFalse(
            VoiceCommands.shouldRestoreAudioMode(
                modeSetByUs = true, currentMode = 2, previousMode = 0,
            ),
        )
        assertFalse(
            VoiceCommands.shouldRestoreAudioMode(
                modeSetByUs = true, currentMode = 1, previousMode = 0,
            ),
        )
        // System/another app already reset it: leave it.
        assertFalse(
            VoiceCommands.shouldRestoreAudioMode(
                modeSetByUs = true, currentMode = 0, previousMode = 0,
            ),
        )
        // We never set it (unsafe vs GSM / set threw): no restore.
        assertFalse(
            VoiceCommands.shouldRestoreAudioMode(
                modeSetByUs = false, currentMode = 3, previousMode = 0,
            ),
        )
        // Previous was already IN_COMM: nothing to write back.
        assertFalse(
            VoiceCommands.shouldRestoreAudioMode(
                modeSetByUs = true, currentMode = 3, previousMode = 3,
            ),
        )
    }

    @Test
    fun setupFailedBreaksToNextModelImmediately() {
        assertTrue(
            GeminiLiveProtocol.breakToNextModelImmediately(
                LiveConnectOutcome.SETUP_FAILED,
            ),
        )
        // Key rejection is the opposite: same model, next key.
        assertFalse(
            GeminiLiveProtocol.breakToNextModelImmediately(
                LiveConnectOutcome.KEY_REJECTED,
            ),
        )
        assertFalse(
            GeminiLiveProtocol.breakToNextModelImmediately(
                LiveConnectOutcome.CONNECTED,
            ),
        )
        val client = source("bg/GeminiLiveClient.kt")
        assertTrue(client.contains("breakToNextModelImmediately(outcome)"))
        assertTrue(client.contains("break\n"))
    }

    @Test
    fun errorFrameClassifiedAndRecorded() {
        // Quota/auth frames are key rejections with a code, so
        // connectOnce records the failure and start() tries the
        // next key instead of breaking to the next model.
        assertEquals(
            LiveConnectOutcome.KEY_REJECTED to 429,
            GeminiLiveProtocol.errorFrameOutcome(
                429, "RESOURCE_EXHAUSTED", "Quota exceeded",
            ),
        )
        assertEquals(
            LiveConnectOutcome.KEY_REJECTED to 429,
            GeminiLiveProtocol.errorFrameOutcome(
                0, null, "resource_exhausted for this key",
            ),
        )
        assertEquals(
            LiveConnectOutcome.KEY_REJECTED to 403,
            GeminiLiveProtocol.errorFrameOutcome(
                403, "PERMISSION_DENIED", "API key not valid",
            ),
        )
        assertEquals(
            LiveConnectOutcome.KEY_REJECTED to 401,
            GeminiLiveProtocol.errorFrameOutcome(401, null, null),
        )
        assertEquals(
            LiveConnectOutcome.KEY_REJECTED to 403,
            GeminiLiveProtocol.errorFrameOutcome(
                0, "UNAUTHENTICATED", null,
            ),
        )
        // Model/setup problems stay SETUP_FAILED (break to the
        // next model, key not burned).
        assertEquals(
            LiveConnectOutcome.SETUP_FAILED to 0,
            GeminiLiveProtocol.errorFrameOutcome(
                404, "NOT_FOUND", "model not found",
            ),
        )
        // Wave-3 H: only an EXPLICIT model error breaks models;
        // an unclassified error is transient (next key).
        assertEquals(
            LiveConnectOutcome.TRANSIENT_FAILED to 0,
            GeminiLiveProtocol.errorFrameOutcome(0, null, "bad setup"),
        )
        val client = source("bg/GeminiLiveClient.kt")
        // Pre-setup frame completes with the classified outcome
        // (connectOnce then recordFailure(code)); post-setup
        // key-death records against the connected lease.
        assertTrue(client.contains("setupDone.complete(outcome)"))
        assertTrue(client.contains("lease?.recordFailure(outcome.second)"))
        assertFalse(
            client.contains(
                "setupDone.complete(LiveConnectOutcome.SETUP_FAILED to 0)",
            ),
        )
    }

    @Test
    fun goAwayClosesSocketForImmediateFallback() {
        val client = source("bg/GeminiLiveClient.kt")
        val goAway = client.substringAfter("obj.has(\"goAway\")")
            .substringBefore("private fun rejectOversizeMessage")
        // Socket closed + atomic claim invalidated at once so
        // start() throws and LiveCall falls back; no
        // dead-but-connected call painted IDLE. Only the source
        // socket is invalidated when known (a delayed goAway must
        // not tear down a newer session); otherwise whatever is
        // current is invalidated.
        assertTrue(
            goAway.contains(
                "socketClaim.invalidateIfCurrent(sourceSocket)",
            ),
        )
        assertTrue(goAway.contains("socketClaim.invalidateCurrent()"))
        assertFalse(goAway.contains("activeSocket = null"))
        assertTrue(goAway.contains("socket?.close(1000, \"goAway\")"))
        assertFalse(goAway.contains("LiveCallPhase.IDLE"))
    }

    @Test
    fun recognizerLanguageOnlyOnLanguageErrors() {
        // LANGUAGE_NOT_SUPPORTED=12, LANGUAGE_UNAVAILABLE=13.
        assertTrue(VoiceCommands.shouldAdvanceRecognitionLanguage(12))
        assertTrue(VoiceCommands.shouldAdvanceRecognitionLanguage(13))
        // Silence / network / busy / client / audio / permissions
        // must never walk the chain off bn-BD.
        for (error in listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)) {
            assertFalse(
                "error $error",
                VoiceCommands.shouldAdvanceRecognitionLanguage(error),
            )
        }
        val liveCall = source("bg/LiveCall.kt")
        // The zero-partial advance (any error kind) is gone; the
        // LANGUAGE_* branch in onRecognitionError is the only
        // place the index moves.
        assertFalse(liveCall.contains("zeroPartialErrors"))
        assertEquals(
            1,
            liveCall.split("recognitionLanguageIndex++").size - 1,
        )
    }

    @Test
    fun notificationDisabledInSettingsOpensSettings() {
        // Granted but app toggle off: only settings can fix it.
        assertEquals(
            NotificationSettingsAction.OPEN_SETTINGS,
            NotificationSettingsDecision.action(
                permissionGranted = true,
                notificationsEnabled = false,
                permanentlyDenied = false,
            ),
        )
        assertEquals(
            NotificationSettingsAction.ENSURE_CHANNELS,
            NotificationSettingsDecision.action(
                permissionGranted = true,
                notificationsEnabled = true,
                permanentlyDenied = false,
            ),
        )
        assertEquals(
            NotificationSettingsAction.OPEN_SETTINGS,
            NotificationSettingsDecision.action(
                permissionGranted = false,
                notificationsEnabled = false,
                permanentlyDenied = true,
            ),
        )
        // Not granted yet (enabled reads false until granted):
        // the runtime prompt is still the right first step.
        assertEquals(
            NotificationSettingsAction.REQUEST_PERMISSION,
            NotificationSettingsDecision.action(
                permissionGranted = false,
                notificationsEnabled = false,
                permanentlyDenied = false,
            ),
        )
        val permission = source("bg/NotificationPermission.kt")
        assertTrue(permission.contains("areNotificationsEnabled()"))
        assertTrue(permission.contains("NotificationSettingsDecision.action("))
    }

    @Test
    fun agentWorkJoinsCancelledTurnBeforeAdvance() {
        val service = source("bg/AgentWorkService.kt")
        // Both advance sites defer through the join helper; no
        // direct advanceQueueLocked call remains outside the
        // helper/finish tail definitions.
        assertEquals(
            2,
            service.split("advanceOrStopAfterJoinLocked(cancelled)")
                .size - 1,
        )
        assertTrue(service.contains("cancelled.invokeOnCompletion"))
        // Join keyed on completion, not isActive (a cancelling
        // Job already reports isActive=false).
        assertTrue(
            service.contains("advanceAfterStopJob?.isCompleted == false"),
        )
        assertFalse(
            service.contains("advanceAfterStopJob?.isActive == true"),
        )
        // Superseding paths clear the deferred-advance token
        // (and its bounded-join deadline) via the shared helper.
        assertTrue(
            service.split("clearAdvanceAfterStopLocked()").size - 1 >= 4,
        )
    }

    @Test
    fun audioModeWiringUsesSafetyDecisions() {
        val service = source("bg/LiveCallService.kt")
        assertTrue(
            service.contains(
                "VoiceCommands.shouldSetCommunicationMode(previousAudioMode)",
            ),
        )
        assertTrue(service.contains("VoiceCommands.shouldRestoreAudioMode("))
    }

    private fun source(relative: String): String {
        var dir: File? = File("").absoluteFile
        repeat(5) {
            val current = dir ?: return@repeat
            for (candidate in listOf(
                File(
                    current,
                    "src/main/java/com/farid/websitebuilder/$relative",
                ),
                File(
                    current,
                    "app/src/main/java/com/farid/websitebuilder/$relative",
                ),
            )) {
                if (candidate.isFile) return candidate.readText()
            }
            dir = current.parentFile
        }
        fail("$relative not found")
        return ""
    }
}
