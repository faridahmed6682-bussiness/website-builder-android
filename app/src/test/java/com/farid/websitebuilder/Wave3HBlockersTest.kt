package com.farid.websitebuilder

import com.farid.websitebuilder.bg.GeminiLiveProtocol
import com.farid.websitebuilder.bg.LiveConnectOutcome
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Wave-3 H blockers: AgentWork bounded join deadline with
 * watchdog/renewal alive + stop persisted before defer;
 * SETUP_FAILED breaks models only on an explicit model error
 * (timeout/network try the next key); pre-setup goAway completes
 * setupDone; audio mode (re)set on focus regain.
 */
class Wave3HBlockersTest {

    @Test
    fun onlyExplicitModelErrorBreaksToNextModel() {
        // Explicit model/setup rejections: break to next model.
        assertEquals(
            LiveConnectOutcome.SETUP_FAILED to 0,
            GeminiLiveProtocol.errorFrameOutcome(
                404, "NOT_FOUND", "model not found",
            ),
        )
        assertEquals(
            LiveConnectOutcome.SETUP_FAILED to 0,
            GeminiLiveProtocol.errorFrameOutcome(
                400, "INVALID_ARGUMENT", "model unsupported",
            ),
        )
        assertEquals(
            LiveConnectOutcome.SETUP_FAILED to 404,
            GeminiLiveProtocol.failureOutcome(404),
        )
        assertEquals(
            LiveConnectOutcome.SETUP_FAILED to 0,
            GeminiLiveProtocol.closeOutcome("model not found"),
        )
        assertTrue(
            GeminiLiveProtocol.breakToNextModelImmediately(
                LiveConnectOutcome.SETUP_FAILED,
            ),
        )
        // Transient: server/network/unknown — next KEY, same model,
        // key not excluded for later models.
        for (outcome in listOf(
            GeminiLiveProtocol.errorFrameOutcome(500, "INTERNAL", "boom"),
            GeminiLiveProtocol.errorFrameOutcome(503, "UNAVAILABLE", null),
            GeminiLiveProtocol.errorFrameOutcome(0, null, "unknown"),
            GeminiLiveProtocol.failureOutcome(0), // no response: network
            GeminiLiveProtocol.failureOutcome(502),
            GeminiLiveProtocol.closeOutcome(""),
            GeminiLiveProtocol.closeOutcome("connection reset"),
        )) {
            assertEquals(LiveConnectOutcome.TRANSIENT_FAILED, outcome.first)
        }
        assertFalse(
            GeminiLiveProtocol.breakToNextModelImmediately(
                LiveConnectOutcome.TRANSIENT_FAILED,
            ),
        )
        assertFalse(
            GeminiLiveProtocol.keyStaysExcluded(
                LiveConnectOutcome.TRANSIENT_FAILED,
            ),
        )
        // Auth/quota unchanged: key rejection, recorded with code.
        assertEquals(
            LiveConnectOutcome.KEY_REJECTED to 429,
            GeminiLiveProtocol.failureOutcome(429),
        )
        assertEquals(
            LiveConnectOutcome.KEY_REJECTED to 403,
            GeminiLiveProtocol.failureOutcome(403),
        )
        val client = source("bg/GeminiLiveClient.kt")
        // Setup timeout and dead-socket send are transient, and
        // start() handles TRANSIENT by continuing to the next key
        // (no break in that branch).
        assertTrue(
            client.contains(
                "done.complete(LiveConnectOutcome.TRANSIENT_FAILED to 0)",
            ),
        )
        val transientBranch = client
            .substringAfter("LiveConnectOutcome.TRANSIENT_FAILED -> {")
            .substringBefore("LiveConnectOutcome.SETUP_FAILED -> {")
        assertFalse(transientBranch.contains("break"))
    }

    @Test
    fun preSetupGoAwayCompletesSetupDone() {
        val client = source("bg/GeminiLiveClient.kt")
        val goAway = client.substringAfter("obj.has(\"goAway\")")
            .substringBefore("private fun sendToolResponse")
        // Completes the setup wait immediately (transient), before
        // closing the socket — no parking until close/timeout.
        val completeAt = goAway.indexOf("setupDone.complete(")
        val closeAt = goAway.indexOf("socket?.close(1000, \"goAway\")")
        assertTrue(completeAt >= 0)
        assertTrue(closeAt > completeAt)
        assertTrue(goAway.contains("TRANSIENT_FAILED"))
        assertTrue(goAway.contains("!setupDone.isCompleted"))
    }

    @Test
    fun agentWorkJoinIsBoundedWithRenewalAlive() {
        val service = source("bg/AgentWorkService.kt")
        // Bounded deadline armed on defer, identity-checked.
        assertTrue(service.contains("JOIN_DEADLINE_MS = 30_000L"))
        assertTrue(
            service.contains("wakeHandler.postDelayed(deadline, JOIN_DEADLINE_MS)"),
        )
        assertTrue(service.contains("advanceAfterStopDeadline"))
        // Renewal stays alive across the join: its guard accepts a
        // pending join, and the join (re)starts it + the wake lock.
        val renewal = service.substringAfter("private val wakeRenewal")
            .substringBefore("private fun startWakeLockRenewal")
        assertTrue(renewal.contains("advanceAfterStopJob?.isCompleted != false"))
        val join = service
            .substringAfter("private fun advanceOrStopAfterJoinLocked")
            .substringBefore("/** Advance the queue")
        assertTrue(join.contains("acquireWakeLock()"))
        assertTrue(join.contains("startWakeLockRenewal()"))
        // Drain stops renewal/watchdog; the stop/dismiss callers no
        // longer stop them before deferring.
        val advanceOrStop = service
            .substringAfter("private fun advanceOrStopLocked()")
            .substringBefore("private fun advanceQueueLocked")
        assertTrue(advanceOrStop.contains("stopWakeLockRenewal()"))
        assertTrue(advanceOrStop.contains("stopTurnWatchdog()"))
        val stopRunning = service
            .substringAfter("private fun stopRunningChatLocked")
            .substringBefore("Android 15 dataSync budget")
        assertFalse(stopRunning.contains("stopWakeLockRenewal()"))
        assertFalse(stopRunning.contains("stopTurnWatchdog()"))
    }

    @Test
    fun stopPersistedBeforeJoinDefer() {
        val service = source("bg/AgentWorkService.kt")
        assertTrue(service.contains("fun clearSlotAndSaveQueue("))
        // Both defer sites persist slot-clear + surviving queue
        // BEFORE advanceOrStopAfterJoinLocked.
        val stopRunning = service
            .substringAfter("private fun stopRunningChatLocked")
            .substringBefore("Android 15 dataSync budget")
        assertTrue(
            stopRunning.indexOf("clearSlotAndSaveQueue(") in
                0 until stopRunning.indexOf("advanceOrStopAfterJoinLocked(cancelled)"),
        )
        val dismiss = service
            .substringAfter("private fun dismissJob(jobId: String")
            .substringBefore("Join-before-advance: a cancelled runner")
        assertTrue(
            dismiss.indexOf("clearSlotAndSaveQueue(") in
                0 until dismiss.indexOf("advanceOrStopAfterJoinLocked(cancelled)"),
        )
    }

    @Test
    fun audioModeSetOnFocusRegain() {
        val service = source("bg/LiveCallService.kt")
        assertTrue(service.contains("fun ensureCommunicationModeOnFocusGain()"))
        // Both regain paths: system/delayed GAIN and re-request grant.
        val gain = service.substringAfter("private fun handleFocusGain")
            .substringBefore("private fun armFocusRecheck")
        assertTrue(gain.contains("ensureCommunicationModeOnFocusGain()"))
        val again = service.substringAfter("private fun requestAudioFocusAgain")
            .substringBefore("private fun abandonAudioFocus")
        assertTrue(again.contains("ensureCommunicationModeOnFocusGain()"))
        // Safe vs telephony, claims ownership + fresh previous mode
        // only on first claim.
        val ensure = service
            .substringAfter("fun ensureCommunicationModeOnFocusGain()")
            .substringBefore("private fun handleFocusGain")
        assertTrue(ensure.contains("shouldSetCommunicationMode(currentMode)"))
        assertTrue(ensure.contains("MODE_IN_COMMUNICATION"))
        assertTrue(ensure.contains("if (!modeSetByUs) previousAudioMode = currentMode"))
        assertTrue(ensure.contains("modeSetByUs = true"))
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
