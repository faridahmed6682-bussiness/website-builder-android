package com.farid.websitebuilder

import com.farid.websitebuilder.bg.GeminiLiveProtocol
import com.farid.websitebuilder.bg.VoiceCommands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveCallFixTest {

    @Test
    fun doneStopNoMatchSubmitsLastPartial() {
        assertEquals(
            "একটা ওয়েবসাইট বানাও",
            VoiceCommands.resolveFinal("", "একটা ওয়েবসাইট বানাও", true, 7),
        )
        assertEquals(
            "hello",
            VoiceCommands.resolveFinal("", "hello", true, 6),
        )
        assertNull(VoiceCommands.resolveFinal("", "hello", false, 7))
        assertNull(VoiceCommands.resolveFinal("", "hello", true, 2))
        assertNull(VoiceCommands.resolveFinal("", "  ", true, 7))
        assertEquals("final", VoiceCommands.resolveFinal("final", "partial", true, 7))
    }

    @Test
    fun liveAttemptOrderIs4Then38() {
        val plan = GeminiLiveProtocol.attemptPlan(
            listOf("gemini-4-live", "gemini-3.8-live"), 2,
        )
        assertEquals(
            listOf(
                "gemini-4-live" to 0, "gemini-4-live" to 1,
                "gemini-3.8-live" to 0, "gemini-3.8-live" to 1,
            ),
            plan,
        )
    }

    @Test
    fun setupNamesModelAudioAndTool() {
        val json = GeminiLiveProtocol.setupJson("gemini-4-live")
        assertTrue(json.contains("\"model\":\"models/gemini-4-live\""))
        assertTrue(json.contains("\"AUDIO\""))
        assertTrue(json.contains("run_agent_task"))
        assertTrue(json.contains("inputAudioTranscription"))
    }

    @Test
    fun audioAndToolResponseFraming() {
        assertTrue(
            GeminiLiveProtocol.audioJson("QUJD")
                .contains("audio/pcm;rate=16000"),
        )
        val resp = GeminiLiveProtocol.toolResponseJson("1", "run_agent_task", "done \"ok\"")
        assertTrue(resp.contains("toolResponse"))
        assertTrue(resp.contains("\\\"ok\\\""))
    }
}
