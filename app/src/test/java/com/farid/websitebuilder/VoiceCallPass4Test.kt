package com.farid.websitebuilder

import com.farid.websitebuilder.bg.VoiceAgentEngine
import com.farid.websitebuilder.bg.VoiceAgentEvent
import com.farid.websitebuilder.bg.VoiceBridgeConfig
import com.farid.websitebuilder.bg.VoiceCallListener
import com.farid.websitebuilder.bg.VoiceCommands
import com.farid.websitebuilder.bg.VoiceIntent
import com.farid.websitebuilder.bg.VoiceLanguage
import com.farid.websitebuilder.bg.VoiceLine
import com.farid.websitebuilder.bg.VoiceSpeaker
import com.farid.websitebuilder.bg.VoiceSubmitResult
import com.farid.websitebuilder.bg.VoiceToolBridge
import com.farid.websitebuilder.bg.VoiceTurnInput
import com.farid.websitebuilder.bg.VoiceTurnResult
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pass-4 voice tests (L12): H1 duck->gain decision, M2 weak-answer
 * partials, M3 echo/options-echo, M7 options caps, bridge queue ack /
 * queue-full / stop-duplicate behaviour.
 */
class VoiceCallPass4Test {

    // -- H1: GAIN after duck must not re-speak --------------------------

    @Test
    fun gainAfterDuckDoesNotRespeak() {
        // Ducked, never suspended, speech playing (not interrupted).
        assertFalse(
            VoiceCommands.shouldRespeakHeldSpeech(
                wasFocusSuspended = false,
                speechInterrupted = false,
                muted = false,
                routeHeld = false,
            ),
        )
        // Even a held-looking state without suspension never re-speaks.
        assertFalse(
            VoiceCommands.shouldRespeakHeldSpeech(
                wasFocusSuspended = false,
                speechInterrupted = true,
                muted = false,
                routeHeld = false,
            ),
        )
    }

    @Test
    fun gainAfterRealSuspensionRespeaksOnlyCutSpeech() {
        assertTrue(
            VoiceCommands.shouldRespeakHeldSpeech(
                wasFocusSuspended = true,
                speechInterrupted = true,
                muted = false,
                routeHeld = false,
            ),
        )
        // Suspended but speech was not cut: nothing to re-speak.
        assertFalse(
            VoiceCommands.shouldRespeakHeldSpeech(
                wasFocusSuspended = true,
                speechInterrupted = false,
                muted = false,
                routeHeld = false,
            ),
        )
        // Mute / noisy-route hold set during suspension wins; the held
        // speech waits for unmute instead of speaking into the mute.
        assertFalse(
            VoiceCommands.shouldRespeakHeldSpeech(
                wasFocusSuspended = true,
                speechInterrupted = true,
                muted = true,
                routeHeld = false,
            ),
        )
        assertFalse(
            VoiceCommands.shouldRespeakHeldSpeech(
                wasFocusSuspended = true,
                speechInterrupted = true,
                muted = false,
                routeHeld = true,
            ),
        )
    }

    // -- M2: weak answer words do not barge in over a question ---------

    @Test
    fun weakAnswerPartialsDoNotBargeInWhenQuestionPending() {
        for (word in listOf("বন্ধ", "থাক", "চুপ", "বাতিল", "wait", "pause")) {
            assertFalse(
                word,
                VoiceCommands.isBargeIn(word, questionPending = true),
            )
            // Without a pending question they are still stop partials.
            assertTrue(
                word,
                VoiceCommands.isBargeIn(word, questionPending = false),
            )
        }
    }

    @Test
    fun strongStopPartialsStillBargeInWhenQuestionPending() {
        for (word in listOf("থামো", "stop", "বন্ধ করো", "কাজ থামাও")) {
            assertTrue(
                word,
                VoiceCommands.isBargeIn(word, questionPending = true),
            )
        }
        assertEquals(
            VoiceIntent.AGENT_TURN,
            VoiceCommands.classify("বন্ধ", questionPending = true),
        )
        assertEquals(
            VoiceIntent.STOP,
            VoiceCommands.classify("বন্ধ করো", questionPending = true),
        )
    }

    // -- M3: echo guard -------------------------------------------------

    @Test
    fun echoDetectionAndOptionsEcho() {
        val summary = "হোমপেজে ব্যানার যোগ হয়েছে"
        assertTrue(VoiceCommands.isLikelyEcho("হোমপেজে ব্যানার যোগ হয়েছে", summary))
        assertFalse(VoiceCommands.isLikelyEcho("লোগোটা বদলে দাও", summary))
        assertFalse(VoiceCommands.isLikelyEcho("যেকোনো কথা", null))

        val options = VoiceCommands.pendingOptionsLine(
            listOf("হ্যাঁ", "না"), VoiceLanguage.BENGALI,
        )
        // Numbered / intro / verbatim slices are echo, not answers.
        assertTrue(VoiceCommands.isOptionsEcho("১ হ্যাঁ", options))
        assertTrue(VoiceCommands.isOptionsEcho("বিকল্পগুলো হলো", options))
        assertFalse(VoiceCommands.isOptionsEcho("হ্যাঁ", options))
        assertFalse(VoiceCommands.isOptionsEcho("না", options))
        assertFalse(VoiceCommands.isOptionsEcho("হ্যাঁ", null))
    }

    // -- M7: options survive whole --------------------------------------

    @Test
    fun pendingOptionsLineKeepsFourLongOptionsWhole() {
        val options = (1..4).map { i ->
            "বিকল্প $i " + "ক".repeat(70)
        }
        val line = VoiceCommands.pendingOptionsLine(
            options, VoiceLanguage.BENGALI,
        )!!
        for (option in options) {
            assertTrue("missing option: $option", line.contains(option))
        }
        assertTrue(line.length > 200)
    }

    // -- L5/L11 pure edges ----------------------------------------------

    @Test
    fun spokenSummaryKeepsTailAndReplyLanguageMarker() {
        val longFirst = "প্রথম বাক্য " + "বিস্তারিত ".repeat(30) + "শেষ।"
        val reply = longFirst + " মাঝখানের কথা। ফলাফল: কাজ সম্পূর্ণ হয়েছে।"
        val summary = VoiceCommands.spokenSummary(
            reply, VoiceLanguage.BENGALI, maxChars = 320,
        )
        assertTrue(summary, summary.contains("কাজ সম্পূর্ণ হয়েছে"))
        assertTrue(summary.length <= 320)

        val english = "Start. " + "detail ".repeat(80) + "The build succeeded."
        val enSummary = VoiceCommands.spokenSummary(
            english, VoiceLanguage.ENGLISH, maxChars = 320,
        )
        assertTrue(enSummary, enSummary.contains("More in chat."))
    }

    @Test
    fun classifierAndChunkEdges() {
        // Multi-word filler + triple repeat (L11).
        assertEquals(
            VoiceIntent.STOP,
            VoiceCommands.classify("ঠিক আছে থামো"),
        )
        assertEquals(
            VoiceIntent.STOP,
            VoiceCommands.classify("থামো থামো থামো"),
        )
        assertEquals(emptyList<String>(), VoiceCommands.chunkForSpeech(""))
        assertEquals(emptyList<String>(), VoiceCommands.chunkForSpeech("   "))
        assertEquals(
            listOf("হ্যালো"),
            VoiceCommands.chunkForSpeech("হ্যালো"),
        )
    }

    // -- Bridge behaviour ------------------------------------------------

    private class FakeSpeaker : VoiceSpeaker {
        val spoken = CopyOnWriteArrayList<String>()
        @Volatile var gate: CompletableDeferred<Unit>? = null

        override suspend fun speak(text: String, language: VoiceLanguage) {
            spoken.add(text)
            gate?.await()
        }

        override fun stopSpeaking() {
            gate?.complete(Unit)
        }
    }

    private class FakeListener : VoiceCallListener {
        val userTurns = CopyOnWriteArrayList<String>()
        val notRun = CopyOnWriteArrayList<String>()

        override fun onUserTranscript(text: String, language: VoiceLanguage) {
            userTurns.add(text)
        }

        override fun onUserTranscriptNotRun(
            text: String,
            language: VoiceLanguage,
        ) {
            notRun.add(text)
        }
    }

    private fun waitUntil(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!cond()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("timeout waiting for $what")
            }
            Thread.sleep(10)
        }
    }

    @Test
    fun bridgeWeakPartialDoesNotCutQuestionSpeech() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val speaker = FakeSpeaker().apply { gate = CompletableDeferred() }
        val bridge = VoiceToolBridge(
            scope = scope,
            engine = object : VoiceAgentEngine {
                override suspend fun runTurn(
                    input: VoiceTurnInput,
                    onEvent: (VoiceAgentEvent) -> Unit,
                ): VoiceTurnResult = VoiceTurnResult(
                    replyText = "ব্যানারটা বন্ধ করব?",
                    questionPending = true,
                    pendingOptions = listOf("বন্ধ", "চালু রাখো"),
                )
            },
            speaker = speaker,
            listener = FakeListener(),
        )
        try {
            bridge.onFinalTranscript("ব্যানার নিয়ে কী করবে")
            waitUntil("summary speaking") { bridge.isSpeaking }
            assertTrue(bridge.questionPending)
            assertTrue(
                bridge.pendingOptionsLineText!!.contains("বন্ধ"),
            )
            // Weak answer word: must not cut question+options (M2).
            assertFalse(bridge.onPartialTranscript("বন্ধ"))
            assertTrue(bridge.isSpeaking)
            // Strong stop still barges in.
            assertTrue(bridge.onPartialTranscript("থামো"))
        } finally {
            bridge.close()
            scope.cancel()
        }
    }

    @Test
    fun bridgeQueuesAckWhenTurnSpokenOverTts() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val speaker = FakeSpeaker().apply { gate = CompletableDeferred() }
        var turn = 0
        val bridge = VoiceToolBridge(
            scope = scope,
            engine = object : VoiceAgentEngine {
                override suspend fun runTurn(
                    input: VoiceTurnInput,
                    onEvent: (VoiceAgentEvent) -> Unit,
                ): VoiceTurnResult =
                    VoiceTurnResult(replyText = "উত্তর ${++turn} তৈরি।")
            },
            speaker = speaker,
            listener = FakeListener(),
            // speakQueuedAck stays OFF: speaking case must ack anyway (M4).
            config = VoiceBridgeConfig(speakQueuedAck = false),
        )
        try {
            bridge.onFinalTranscript("প্রথম কাজ")
            waitUntil("first summary speaking") { bridge.isSpeaking }
            assertEquals(
                VoiceSubmitResult.QUEUED,
                bridge.onFinalTranscript("দ্বিতীয় কাজ"),
            )
            speaker.gate?.complete(Unit)
            speaker.gate = null
            val ack = VoiceCommands.line(
                VoiceLine.QUEUED, VoiceLanguage.BENGALI,
            )
            waitUntil("ack + second summary spoken") {
                speaker.spoken.size >= 3
            }
            assertEquals(ack, speaker.spoken[1])
            assertTrue(speaker.spoken[2].contains("উত্তর 2"))
        } finally {
            bridge.close()
            scope.cancel()
        }
    }

    @Test
    fun bridgeQueueFullIsMarkedNotRunAndStopClearsDuplicate() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val speaker = FakeSpeaker()
        val listener = FakeListener()
        var now = 1_000L
        val fullBridge = VoiceToolBridge(
            scope = scope,
            engine = object : VoiceAgentEngine {
                override suspend fun runTurn(
                    input: VoiceTurnInput,
                    onEvent: (VoiceAgentEvent) -> Unit,
                ): VoiceTurnResult = VoiceTurnResult(replyText = "হয়েছে।")
            },
            speaker = speaker,
            listener = listener,
            config = VoiceBridgeConfig(maxQueuedTurns = 0),
            clockMs = { now },
        )
        try {
            assertEquals(
                VoiceSubmitResult.QUEUE_FULL,
                fullBridge.onFinalTranscript("ওয়েবসাইট বানাও"),
            )
            assertEquals(listOf("ওয়েবসাইট বানাও"), listener.notRun)
            assertTrue(listener.userTurns.isEmpty())
        } finally {
            fullBridge.close()
        }

        val bridge = VoiceToolBridge(
            scope = scope,
            engine = object : VoiceAgentEngine {
                override suspend fun runTurn(
                    input: VoiceTurnInput,
                    onEvent: (VoiceAgentEvent) -> Unit,
                ): VoiceTurnResult = VoiceTurnResult(replyText = "হয়েছে।")
            },
            speaker = speaker,
            listener = listener,
            clockMs = { now },
        )
        try {
            assertEquals(
                VoiceSubmitResult.QUEUED,
                bridge.onFinalTranscript("ওয়েবসাইট বানাও"),
            )
            waitUntil("first turn spoken") { speaker.spoken.isNotEmpty() }
            // Stop, then repeat the same request inside the duplicate
            // window: a new request, not a double-final (L6).
            bridge.onFinalTranscript("থামো")
            now += 100
            assertEquals(
                VoiceSubmitResult.QUEUED,
                bridge.onFinalTranscript("ওয়েবসাইট বানাও"),
            )
        } finally {
            bridge.close()
            scope.cancel()
        }
    }
}
