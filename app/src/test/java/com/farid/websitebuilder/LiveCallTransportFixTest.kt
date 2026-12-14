package com.farid.websitebuilder

import com.farid.websitebuilder.bg.GeminiLiveProtocol
import com.farid.websitebuilder.bg.LiveConnectOutcome
import com.farid.websitebuilder.bg.VoiceCommands
import com.farid.websitebuilder.bg.VoiceIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gemini Live transport fixes: tool-response JSON validity, key
 * reuse across models, local stop/end classification, watchdog.
 */
class LiveCallTransportFixTest {

    @Test
    fun toolResponseEscapesControlCharsAndQuotes() {
        val resp = GeminiLiveProtocol.toolResponseJson(
            "id\"1", "run_agent_task",
            "done\t\"ok\"\nnext\u0001end\\path",
        )
        // No raw control bytes may reach the wire (invalid JSON).
        assertFalse(resp.any { it < ' ' })
        assertTrue(resp.contains("\\t"))
        assertTrue(resp.contains("\\\"ok\\\""))
        assertTrue(resp.contains("\\nnext"))
        assertTrue(resp.contains("\\u0001"))
        assertTrue(resp.contains("\\\\path"))
        assertTrue(resp.contains("\"id\":\"id\\\"1\""))
    }

    @Test
    fun toolResponseTruncationCannotSplitEscapeOrSurrogate() {
        // Escape-then-truncate used to cut a \\" pair in half at
        // the cap, leaving a dangling backslash (invalid JSON).
        val straddling = GeminiLiveProtocol.toolResponseJson(
            "1", "run_agent_task", "a".repeat(5_999) + "\"" + "tail",
        )
        assertTrue(straddling.contains("a".repeat(5_999) + "\\\""))
        assertTrue(straddling.endsWith("\"}}]}}"))
        // A surrogate pair straddling the cap is dropped whole.
        val emoji = GeminiLiveProtocol.escapeJson(
            "a".repeat(5_999) + "\uD83D\uDE00" + "tail",
        )
        assertFalse(emoji.last().isHighSurrogate())
        assertEquals(5_999, emoji.length)
    }

    @Test
    fun setupNormalizesModelAndDeclaresEndCall() {
        val json = GeminiLiveProtocol.setupJson("models/gemini-3.8-live\n")
        assertTrue(json.contains("\"model\":\"models/gemini-3.8-live\""))
        assertFalse(json.contains("models/models/"))
        assertTrue(json.contains("\"name\":\"end_call\""))
        assertTrue(json.contains("\"name\":\"run_agent_task\""))
        assertEquals(
            "gemini-4-live",
            GeminiLiveProtocol.normalizeModel(" gemini-4-live "),
        )
    }

    @Test
    fun setupFailureDoesNotBurnKeyForFallbackModel() {
        // gemini-4-live missing must not exclude the pool's keys from
        // the gemini-3.8-live attempt; auth/quota rejection must.
        assertFalse(
            GeminiLiveProtocol.keyStaysExcluded(
                LiveConnectOutcome.SETUP_FAILED,
            ),
        )
        assertTrue(
            GeminiLiveProtocol.keyStaysExcluded(
                LiveConnectOutcome.KEY_REJECTED,
            ),
        )
        assertEquals(
            LiveConnectOutcome.KEY_REJECTED to 403,
            GeminiLiveProtocol.closeOutcome("API key not valid"),
        )
        assertEquals(
            LiveConnectOutcome.KEY_REJECTED to 429,
            GeminiLiveProtocol.closeOutcome("Quota exceeded"),
        )
        assertEquals(
            LiveConnectOutcome.SETUP_FAILED to 0,
            GeminiLiveProtocol.closeOutcome("model not found"),
        )
    }

    @Test
    fun liveToolRequestsClassifyStopAndEndLocally() {
        assertEquals(
            VoiceIntent.END_CALL, VoiceCommands.classify("কল শেষ করো"),
        )
        assertEquals(VoiceIntent.STOP, VoiceCommands.classify("থামো"))
        assertEquals(VoiceIntent.STOP, VoiceCommands.classify("stop"))
        // A build request merely containing a stop word still runs.
        assertEquals(
            VoiceIntent.AGENT_TURN,
            VoiceCommands.classify("stop button সহ ওয়েবসাইট বানাও"),
        )
    }

    @Test
    fun mutedOrSuspendedTransportIsNotWatchdogActivity() {
        assertTrue(
            VoiceCommands.transportCountsAsWatchdogActivity(
                transportRunning = true, muted = false,
                focusSuspended = false,
            ),
        )
        assertFalse(
            VoiceCommands.transportCountsAsWatchdogActivity(
                transportRunning = true, muted = true,
                focusSuspended = false,
            ),
        )
        assertFalse(
            VoiceCommands.transportCountsAsWatchdogActivity(
                transportRunning = true, muted = false,
                focusSuspended = true,
            ),
        )
        assertFalse(
            VoiceCommands.transportCountsAsWatchdogActivity(
                transportRunning = false, muted = false,
                focusSuspended = false,
            ),
        )
    }
}
