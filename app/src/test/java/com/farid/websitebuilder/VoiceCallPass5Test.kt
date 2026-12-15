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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pass-5 voice tests (L9): M1 route-hold bound decisions, M2/M3
 * suspended-status + tap routing, M4 queue-full vs question /
 * non-replaceable notice / preempt decision, M5 echo residuals,
 * L2 ack coalesce + queue-full duplicate, L8 classifier edges.
 */
class VoiceCallPass5Test {

    // -- STT language fallback chain ------------------------------------
    // bn-BD first (owner's language), then generic bn, then the device
    // language: an OEM recognizer refusing bn-BD must not end the call.

    @Test
    fun recognitionLanguageChainFallsBackFromBnBd() {
        assertEquals(
            listOf("bn-BD", "bn", "en-US"),
            VoiceCommands.recognitionLanguageChain("en-US"),
        )
        // Device already Bengali: no duplicate entries.
        assertEquals(
            listOf("bn-BD", "bn"),
            VoiceCommands.recognitionLanguageChain("bn"),
        )
        assertEquals(
            listOf("bn-BD", "bn"),
            VoiceCommands.recognitionLanguageChain(""),
        )
    }

    // -- M1: noisy-route hold bound -------------------------------------

    @Test
    fun routeHoldWarnsThenDropsAndHeldSpeechIsNotActivity() {
        val warn = 5 * 60_000L
        val max = 10 * 60_000L
        assertEquals(
            VoiceCommands.RouteHoldAction.NONE,
            VoiceCommands.routeHoldAction(warn - 1, false, warn, max),
        )
        assertEquals(
            VoiceCommands.RouteHoldAction.WARN,
            VoiceCommands.routeHoldAction(warn + 1, false, warn, max),
        )
        assertEquals(
            VoiceCommands.RouteHoldAction.NONE,
            VoiceCommands.routeHoldAction(warn + 1, true, warn, max),
        )
        assertEquals(
            VoiceCommands.RouteHoldAction.DROP,
            VoiceCommands.routeHoldAction(max + 1, true, warn, max),
        )
        // Hold only when speech exists or is on its way.
        assertFalse(
            VoiceCommands.shouldSetRouteHold(
                hasCurrentSpeech = false, bridgeSpeaking = false,
                runningTurn = false, queuedTurns = 0,
            ),
        )
        assertTrue(
            VoiceCommands.shouldSetRouteHold(
                hasCurrentSpeech = false, bridgeSpeaking = false,
                runningTurn = true, queuedTurns = 0,
            ),
        )
        // Held-not-playing speech must not defeat the idle timeout;
        // a running turn still counts as activity.
        assertFalse(
            VoiceCommands.isWatchdogActivity(
                runningTurn = false, speaking = true, routeHeld = true,
            ),
        )
        assertTrue(
            VoiceCommands.isWatchdogActivity(
                runningTurn = true, speaking = true, routeHeld = true,
            ),
        )
        assertTrue(
            VoiceCommands.isWatchdogActivity(
                runningTurn = false, speaking = true, routeHeld = false,
            ),
        )
    }

    // -- M2/M3: suspended status guard + tap routing ---------------------

    @Test
    fun suspendedStatusNotOverwrittenAndTapAlwaysRecovers() {
        assertFalse(
            VoiceCommands.shouldReplaceCallStatus(
                focusSuspended = true, incomingIsSuspensionNotice = false,
            ),
        )
        assertTrue(
            VoiceCommands.shouldReplaceCallStatus(
                focusSuspended = true, incomingIsSuspensionNotice = true,
            ),
        )
        assertTrue(
            VoiceCommands.shouldReplaceCallStatus(
                focusSuspended = false, incomingIsSuspensionNotice = false,
            ),
        )
        // Muted plain: unmute only. Muted+suspended and every other
        // state (incl. THINKING, handled service-side) forwards.
        assertEquals(
            VoiceCommands.TapAction.UNMUTE_ONLY,
            VoiceCommands.tapAction(muted = true, focusSuspended = false),
        )
        assertEquals(
            VoiceCommands.TapAction.FORWARD_TO_SERVICE,
            VoiceCommands.tapAction(muted = true, focusSuspended = true),
        )
        assertEquals(
            VoiceCommands.TapAction.FORWARD_TO_SERVICE,
            VoiceCommands.tapAction(muted = false, focusSuspended = true),
        )
        assertEquals(
            VoiceCommands.TapAction.FORWARD_TO_SERVICE,
            VoiceCommands.tapAction(muted = false, focusSuspended = false),
        )
    }

    // -- M5: echo residuals ----------------------------------------------

    @Test
    fun commandEchoFromHelpLineIsNotACommand() {
        val help = VoiceCommands.line(VoiceLine.HELP, VoiceLanguage.BENGALI)
        // The help line contains these exact phrases; their echo used
        // to stop/repeat/end the call.
        assertTrue(VoiceCommands.isCommandEcho("থামো", help))
        assertTrue(VoiceCommands.isCommandEcho("আবার বলো", help))
        assertTrue(VoiceCommands.isCommandEcho("কল শেষ করো", help))
        // Same words are genuine when the speech playing lacks them.
        assertFalse(
            VoiceCommands.isCommandEcho("থামো", "হোমপেজ তৈরি হয়েছে"),
        )
        assertFalse(VoiceCommands.isCommandEcho("থামো", null))
        // Ordinary requests are never command echo.
        assertFalse(
            VoiceCommands.isCommandEcho("ওয়েবসাইট বানাও", help),
        )
    }

    @Test
    fun twoWordOptionEchoAndLongAnswerExempt() {
        val options = VoiceCommands.pendingOptionsLine(
            listOf("বন্ধ", "চালু রাখো"), VoiceLanguage.BENGALI,
        )
        // Verbatim two-word option while options speak = echo (M5b).
        assertTrue(VoiceCommands.isOptionsEcho("চালু রাখো", options))
        // Single-word answers stay exempt.
        assertFalse(VoiceCommands.isOptionsEcho("বন্ধ", options))

        val question = "ব্যানারটা কি এখনই বন্ধ করে নতুন ডিজাইন চালু করবো বলুন"
        val longAnswer =
            "ব্যানারটা এখনই বন্ধ করে নতুন ডিজাইন চালু করতে চাই আজকেই"
        // >8 words, ~70% overlap: genuine answer, exempt (M5c).
        assertTrue(
            VoiceCommands.isLongPendingAnswerExempt(
                longAnswer, question, options,
            ),
        )
        // Near-verbatim repeat of the question is still echo.
        assertFalse(
            VoiceCommands.isLongPendingAnswerExempt(
                question, question, options,
            ),
        )
        // Short answers use the short-answer path, not this exemption.
        assertFalse(
            VoiceCommands.isLongPendingAnswerExempt(
                "চালু রাখো", question, options,
            ),
        )
    }

    // -- L8: classifier / summary edges ----------------------------------

    @Test
    fun fillerOrderSummaryBudgetAndSurrogateTruncate() {
        assertEquals(
            VoiceIntent.STOP,
            VoiceCommands.classify("please ঠিক আছে থামো"),
        )
        assertEquals(
            VoiceIntent.STOP,
            VoiceCommands.classify("ঠিক আছে please থামো"),
        )
        // tailCut ellipsis counts against the budget (was budget+1).
        val reply = "শুরু। " + "বিস্তারিত কথা ".repeat(60) +
            "শেষ ফলাফল তৈরি হয়েছে।"
        val summary = VoiceCommands.spokenSummary(
            reply, VoiceLanguage.BENGALI, maxChars = 320,
        )
        assertTrue(summary, summary.length <= 320)
        // Truncation never leaves a lone surrogate.
        val cut = VoiceCommands.truncateGraphemeSafe("abc😀def", 4)
        assertTrue(cut, cut.length <= 4)
        assertFalse(cut, cut.lastOrNull()?.isHighSurrogate() == true)
    }

    // -- Bridge behaviour --------------------------------------------------

    private class FakeSpeaker : VoiceSpeaker {
        val spoken = CopyOnWriteArrayList<String>()
        val stopCount = AtomicInteger(0)
        @Volatile var gate: CompletableDeferred<Unit>? = null
        /** Gate ignores cancellation: speech mutex stays held. */
        @Volatile var gateNonCancellable = false

        override suspend fun speak(text: String, language: VoiceLanguage) {
            spoken.add(text)
            val g = gate ?: return
            if (gateNonCancellable) {
                withContext(NonCancellable) { g.await() }
            } else {
                g.await()
            }
        }

        override fun stopSpeaking() {
            stopCount.incrementAndGet()
            if (!gateNonCancellable) gate?.complete(Unit)
        }
    }

    private class FakeListener : VoiceCallListener {
        val notRun = CopyOnWriteArrayList<String>()
        override fun onUserTranscriptNotRun(
            text: String,
            language: VoiceLanguage,
        ) {
            notRun.add(text)
        }
    }

    private fun waitUntil(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!cond()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("timeout waiting for $what")
            }
            Thread.sleep(10)
        }
    }

    private fun engine(
        handler: (Int) -> VoiceTurnResult,
    ): VoiceAgentEngine {
        val turn = AtomicInteger(0)
        return object : VoiceAgentEngine {
            override suspend fun runTurn(
                input: VoiceTurnInput,
                onEvent: (VoiceAgentEvent) -> Unit,
            ): VoiceTurnResult = handler(turn.incrementAndGet())
        }
    }


    /**
     * Bridge whose queue is already full when a pending question
     * starts speaking: turn 2 queues behind the running turn 1
     * (before any question exists, so it does not consume it), then
     * turn 1 replies with question+options. The next final is
     * queue-full while questionPending is still set.
     */
    private fun bridgeWithPendingQuestion(
        scope: CoroutineScope,
        speaker: FakeSpeaker,
    ): VoiceToolBridge {
        val engineGate = CompletableDeferred<Unit>()
        val engineStarted = CompletableDeferred<Unit>()
        val turn = AtomicInteger(0)
        val bridge = VoiceToolBridge(
            scope = scope,
            engine = object : VoiceAgentEngine {
                override suspend fun runTurn(
                    input: VoiceTurnInput,
                    onEvent: (VoiceAgentEvent) -> Unit,
                ): VoiceTurnResult {
                    return if (turn.incrementAndGet() == 1) {
                        engineStarted.complete(Unit)
                        engineGate.await()
                        VoiceTurnResult(
                            replyText = "ব্যানারটা বন্ধ করব?",
                            questionPending = true,
                            pendingOptions = listOf("বন্ধ", "চালু রাখো"),
                        )
                    } else {
                        VoiceTurnResult(replyText = "হয়ে গেছে।")
                    }
                }
            },
            speaker = speaker,
            listener = FakeListener(),
            config = VoiceBridgeConfig(maxQueuedTurns = 1),
        )
        bridge.onFinalTranscript("ব্যানার নিয়ে কী করবে")
        waitUntil("engine running") { engineStarted.isCompleted }
        assertEquals(
            VoiceSubmitResult.QUEUED,
            bridge.onFinalTranscript("আরেকটা কাজ"),
        )
        engineGate.complete(Unit)
        waitUntil("question speaking") {
            bridge.isSpeaking && bridge.questionPending
        }
        return bridge
    }

    @Test
    fun queueFullPreemptsSummaryButNotPendingQuestion() {
        val queueFullLine = VoiceCommands.line(
            VoiceLine.QUEUE_FULL, VoiceLanguage.BENGALI,
        )
        // Decision: queue-full preempts a plain summary (L9 test).
        run {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val speaker = FakeSpeaker().apply { gate = CompletableDeferred() }
            val bridge = VoiceToolBridge(
                scope = scope,
                engine = engine { VoiceTurnResult(replyText = "উত্তর তৈরি।") },
                speaker = speaker,
                listener = FakeListener(),
                config = VoiceBridgeConfig(maxQueuedTurns = 1),
            )
            try {
                bridge.onFinalTranscript("প্রথম কাজ")
                waitUntil("summary speaking") { bridge.isSpeaking }
                assertEquals(
                    VoiceSubmitResult.QUEUED,
                    bridge.onFinalTranscript("দ্বিতীয় কাজ"),
                )
                assertEquals(
                    VoiceSubmitResult.QUEUE_FULL,
                    bridge.onFinalTranscript("তৃতীয় কাজ"),
                )
                waitUntil("queue-full spoken") {
                    queueFullLine in speaker.spoken
                }
                assertTrue(speaker.stopCount.get() >= 1)
            } finally {
                bridge.close()
                scope.cancel()
            }
        }
        // M4: queue-full must NOT cut question+options speech.
        run {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val speaker = FakeSpeaker().apply { gate = CompletableDeferred() }
            val bridge = bridgeWithPendingQuestion(scope, speaker)
            try {
                assertEquals(
                    VoiceSubmitResult.QUEUE_FULL,
                    bridge.onFinalTranscript("আরও একটা কাজ"),
                )
                // Question speech was not cut for the notice.
                assertEquals(0, speaker.stopCount.get())
                assertTrue(bridge.isSpeaking)
                speaker.gate?.complete(Unit)
                speaker.gate = null
                waitUntil("queue-full spoken after question") {
                    queueFullLine in speaker.spoken
                }
                assertTrue(
                    speaker.spoken.indexOf(queueFullLine) > 0,
                )
            } finally {
                bridge.close()
                scope.cancel()
            }
        }
    }

    @Test
    fun queueFullNoticeIsNotReplacedByStatus() {
        // Single-thread dispatcher: bridge jobs run in launch
        // order, so the queue-full announcement reaches the speech
        // mutex before the status job starts — deterministically,
        // with no guessed sleep (the old 2 s + 2 s sleeps flaked
        // whenever Dispatchers.Default reordered the two jobs).
        val dispatcher = Executors.newSingleThreadExecutor()
            .asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val speaker = FakeSpeaker().apply {
            gate = CompletableDeferred()
            gateNonCancellable = true
        }
        val bridge = bridgeWithPendingQuestion(scope, speaker)
        try {
            // Queue-full notice waits behind the question (no preempt,
            // M4) — it is a PENDING announcement now.
            assertEquals(
                VoiceSubmitResult.QUEUE_FULL,
                bridge.onFinalTranscript("আরও একটা কাজ"),
            )
            // A status request arrives while the notice waits
            // behind the question (M4). Registration is
            // synchronous in speakNow and the single-thread
            // dispatcher runs the notice job first, so no sleep
            // or latch is needed to order the two.
            bridge.onFinalTranscript("কী হচ্ছে")
            speaker.gateNonCancellable = false
            speaker.gate?.complete(Unit)
            speaker.gate = null
            val queueFullLine = VoiceCommands.line(
                VoiceLine.QUEUE_FULL, VoiceLanguage.BENGALI,
            )
            waitUntil("queue-full and status both spoken") {
                speaker.spoken.size >= 3
            }
            val queueFullAt = speaker.spoken.indexOf(queueFullLine)
            assertTrue(speaker.spoken.toString(), queueFullAt > 0)
            // Status speaks after the notice, never instead of it.
            assertTrue(
                speaker.spoken.toString(),
                speaker.spoken.lastIndex > queueFullAt,
            )
        } finally {
            bridge.close()
            scope.cancel()
            dispatcher.close()
        }
    }

    @Test
    fun acksCoalesceAndQueueFullRetryIsNotDuplicate() {
        // L2 ack coalesce: two turns over one summary, one ack.
        run {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val speaker = FakeSpeaker().apply { gate = CompletableDeferred() }
            val bridge = VoiceToolBridge(
                scope = scope,
                engine = engine { turn ->
                    VoiceTurnResult(replyText = "উত্তর $turn তৈরি।")
                },
                speaker = speaker,
                listener = FakeListener(),
            )
            try {
                bridge.onFinalTranscript("প্রথম কাজ")
                waitUntil("summary speaking") { bridge.isSpeaking }
                bridge.onFinalTranscript("দ্বিতীয় কাজ")
                bridge.onFinalTranscript("তৃতীয় কাজ")
                speaker.gate?.complete(Unit)
                speaker.gate = null
                waitUntil("all summaries spoken") {
                    speaker.spoken.count { it.contains("উত্তর") } >= 3
                }
                val ack = VoiceCommands.line(
                    VoiceLine.QUEUED, VoiceLanguage.BENGALI,
                )
                assertEquals(
                    speaker.spoken.toString(),
                    1, speaker.spoken.count { it == ack },
                )
            } finally {
                bridge.close()
                scope.cancel()
            }
        }
        // L2: immediate retry after queue-full is QUEUE_FULL again,
        // not IGNORED_DUPLICATE for work that never ran.
        run {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val listener = FakeListener()
            val bridge = VoiceToolBridge(
                scope = scope,
                engine = engine { VoiceTurnResult(replyText = "হয়েছে।") },
                speaker = FakeSpeaker(),
                listener = listener,
                config = VoiceBridgeConfig(maxQueuedTurns = 0),
                clockMs = { 1_000L },
            )
            try {
                assertEquals(
                    VoiceSubmitResult.QUEUE_FULL,
                    bridge.onFinalTranscript("ওয়েবসাইট বানাও"),
                )
                assertEquals(
                    VoiceSubmitResult.QUEUE_FULL,
                    bridge.onFinalTranscript("ওয়েবসাইট বানাও"),
                )
                assertEquals(2, listener.notRun.size)
            } finally {
                bridge.close()
                scope.cancel()
            }
        }
    }
}
