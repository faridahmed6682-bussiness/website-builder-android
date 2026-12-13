package com.farid.websitebuilder.bg

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * S13 — Voice-tool bridge: spoken words run the SAME agent as typed chat.
 *
 * Flow (background-safe): `LiveCallService` (S7, foreground service + call
 * notification) owns the microphone / speech recognizer / TTS and feeds
 * FINAL transcripts to [VoiceToolBridge.onFinalTranscript]. The bridge
 * classifies stop/repeat/status/help/end-call commands locally
 * ([VoiceCommands]); everything else is queued FIFO and run as an ordinary
 * agent turn through [VoiceAgentEngine] — i.e. the chat `AgentEngine` with
 * its full tool set (build, browse, connectors, subagents). There is no
 * voice-only tool list and no second prompt: a spoken request is a typed
 * request that arrived by microphone. The short spoken summary goes back
 * through [VoiceSpeaker]; notification text goes through
 * [VoiceCallListener.onNotificationUpdate] for the service to render on
 * the ongoing call notification.
 *
 * Assumptions / adapter contracts (the chat + service slices own these):
 * 1. [VoiceAgentEngine] is a thin adapter over chat's `AgentEngine` turn,
 *    using the SAME conversation id as the visible chat so history and
 *    tools are shared. It must be cooperatively cancellable: when the
 *    calling coroutine is cancelled (থামো/stop), in-flight tool work
 *    should abort promptly. A late result after cancellation is ignored
 *    by the bridge (generation guard) but the work itself is the
 *    adapter's responsibility to stop.
 * 2. [VoiceSpeaker.speak] suspends until the utterance finishes, and
 *    [VoiceSpeaker.stopSpeaking] makes a pending [VoiceSpeaker.speak]
 *    return or throw promptly (Android TTS: complete the deferred from
 *    `UtteranceProgressListener.onDone/onError/onStop`).
 * 3. The [CoroutineScope] passed in belongs to the foreground service
 *    (e.g. `SupervisorJob() + Dispatchers.Main`), NOT an Activity — that
 *    is what keeps a spoken build running with the app in background.
 *    The bridge never cancels that scope; [VoiceToolBridge.close] only
 *    cancels its own work.
 * 4. Transcripts arrive on any thread; all public methods are thread-safe.
 *    Listener callbacks may therefore fire on the scope's dispatcher or
 *    the caller's thread — the service should post to its own handler if
 *    it touches UI/notification state that requires it.
 */

// ---------------------------------------------------------------------------
// Minimal interfaces to the chat engine and TTS (adapters live in S7/chat)
// ---------------------------------------------------------------------------

enum class VoiceTurnSource { VOICE }

data class VoiceTurnInput(
    val text: String,
    val language: VoiceLanguage,
    /** Same id as the visible chat conversation; null = adapter default. */
    val conversationId: String? = null,
    val source: VoiceTurnSource = VoiceTurnSource.VOICE,
)

data class VoiceTurnResult(
    /** Full reply, mirrored to chat UI via the listener. Never spoken raw. */
    val replyText: String,
    /** Optional agent-written short summary; preferred for TTS if present. */
    val spokenSummary: String? = null,
    val toolsUsed: List<String> = emptyList(),
    val success: Boolean = true,
)

sealed interface VoiceAgentEvent {
    data class Progress(val message: String) : VoiceAgentEvent
    data class ToolStarted(val toolName: String, val label: String? = null) : VoiceAgentEvent
    data class ToolFinished(val toolName: String, val success: Boolean) : VoiceAgentEvent
}

/** Adapter over the chat AgentEngine turn. See contract notes above. */
interface VoiceAgentEngine {
    suspend fun runTurn(
        input: VoiceTurnInput,
        onEvent: (VoiceAgentEvent) -> Unit,
    ): VoiceTurnResult
}

/** Adapter over Android TextToSpeech (or the live-call voice). */
interface VoiceSpeaker {
    /** Speak [text] and suspend until done/stopped. Must not queue internally. */
    suspend fun speak(text: String, language: VoiceLanguage)

    /** Cut current speech immediately (barge-in). Safe to call when idle. */
    fun stopSpeaking()
}

/** Text for the ongoing call notification; the service renders it. */
data class VoiceNotification(
    val state: VoiceBridgeState,
    val title: String,
    val text: String,
    val queuedCount: Int,
)

interface VoiceCallListener {
    /** Update the FGS/call notification with this title + text. */
    fun onNotificationUpdate(notification: VoiceNotification) {}

    /** Mirror the spoken request into the chat transcript. */
    fun onUserTranscript(text: String, language: VoiceLanguage) {}

    /** Mirror the full agent reply into chat (spoken form is [summary]). */
    fun onAgentReply(result: VoiceTurnResult, summary: String) {}

    /** User said কল শেষ করো / end call — service should hang up. */
    fun onEndCallRequested() {}
}

enum class VoiceBridgeState { LISTENING, WORKING, SPEAKING, ENDED }

enum class VoiceSubmitResult {
    QUEUED, COMMAND_HANDLED, IGNORED_EMPTY, IGNORED_DUPLICATE, QUEUE_FULL, CLOSED,
}

data class VoiceBridgeConfig(
    /** Max waiting turns (excluding the one running). */
    val maxQueuedTurns: Int = 5,
    val summaryMaxChars: Int = 320,
    val conversationId: String? = null,
    /** Speak "এরপরেই করছি" when a request queues behind current work. */
    val speakQueuedAck: Boolean = false,
    /** Recognizers sometimes double-fire a final result; ignore repeats. */
    val duplicateWindowMs: Long = 1_500L,
)

// ---------------------------------------------------------------------------
// Bridge
// ---------------------------------------------------------------------------

class VoiceToolBridge(
    private val scope: CoroutineScope,
    private val engine: VoiceAgentEngine,
    private val speaker: VoiceSpeaker,
    private val listener: VoiceCallListener,
    private val config: VoiceBridgeConfig = VoiceBridgeConfig(),
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private sealed interface QueuedItem {
        val language: VoiceLanguage
        data class Turn(val text: String, override val language: VoiceLanguage) : QueuedItem
        data class SpeakOnly(val text: String, override val language: VoiceLanguage) : QueuedItem
    }

    private val lock = Any()
    private val queue = ArrayDeque<QueuedItem>()
    private val speechMutex = Mutex()
    private val speechJobs = mutableSetOf<Job>()

    private var workerJob: Job? = null
    private var currentSpeechJob: Job? = null
    private var generation = 0L
    private var closed = false

    @Volatile private var speaking = false
    @Volatile private var runningTurn = false
    @Volatile private var currentActivity: String? = null
    @Volatile private var lastLanguage = VoiceLanguage.BENGALI
    @Volatile private var lastSummary: String? = null
    private var lastFinalNormalized: String? = null
    private var lastFinalAtMs = 0L

    private val _state = MutableStateFlow(VoiceBridgeState.LISTENING)
    val state: StateFlow<VoiceBridgeState> = _state.asStateFlow()
    val isSpeaking: Boolean get() = speaking
    val isRunningTurn: Boolean get() = runningTurn
    val queuedCount: Int get() = synchronized(lock) { queue.count { it is QueuedItem.Turn } }

    // -- Entry points from the service -------------------------------------

    /**
     * One FINAL transcript (Bengali or English). Commands act immediately;
     * requests queue FIFO behind any running turn / spoken summary, so the
     * user can keep talking while the agent works or speaks.
     */
    fun onFinalTranscript(rawText: String): VoiceSubmitResult {
        val text = rawText.trim()
        if (text.isEmpty()) return VoiceSubmitResult.IGNORED_EMPTY
        synchronized(lock) { if (closed) return VoiceSubmitResult.CLOSED }

        val language = VoiceCommands.detectLanguage(text)
        lastLanguage = language
        when (VoiceCommands.classify(text, speaking, runningTurn)) {
            VoiceIntent.STOP -> { stopAll(language); return VoiceSubmitResult.COMMAND_HANDLED }
            VoiceIntent.END_CALL -> { endCall(); return VoiceSubmitResult.COMMAND_HANDLED }
            VoiceIntent.REPEAT -> {
                val summary = lastSummary
                speakNow(
                    summary ?: VoiceCommands.line(VoiceLine.NOTHING_TO_REPEAT, language),
                    language,
                )
                return VoiceSubmitResult.COMMAND_HANDLED
            }
            VoiceIntent.STATUS -> { speakNow(statusLine(language), language); return VoiceSubmitResult.COMMAND_HANDLED }
            VoiceIntent.HELP -> {
                speakNow(VoiceCommands.line(VoiceLine.HELP, language), language)
                return VoiceSubmitResult.COMMAND_HANDLED
            }
            VoiceIntent.AGENT_TURN -> Unit // fall through to queueing
        }

        val normalized = VoiceCommands.normalize(text)
        val now = clockMs()
        synchronized(lock) {
            if (normalized == lastFinalNormalized && now - lastFinalAtMs < config.duplicateWindowMs) {
                return VoiceSubmitResult.IGNORED_DUPLICATE
            }
            if (queue.count { it is QueuedItem.Turn } >= config.maxQueuedTurns) {
                return VoiceSubmitResult.QUEUE_FULL.also {
                    speakNow(VoiceCommands.line(VoiceLine.QUEUE_FULL, language), language)
                }
            }
            lastFinalNormalized = normalized
            lastFinalAtMs = now
            val busy = runningTurn || speaking || queue.isNotEmpty()
            if (busy && config.speakQueuedAck) {
                queue.addLast(
                    QueuedItem.SpeakOnly(VoiceCommands.line(VoiceLine.QUEUED, language), language),
                )
            }
            queue.addLast(QueuedItem.Turn(text, language))
            ensureWorkerLocked()
        }
        listener.onUserTranscript(text, language)
        notifyUpdate()
        return VoiceSubmitResult.QUEUED
    }

    /**
     * PARTIAL transcript while TTS speaks: a stop word cuts the voice off
     * at once (barge-in) without waiting for the final result. Partials
     * never cancel a running turn — "stop…" might continue "…sign এর
     * ওয়েবসাইট বানাও"; only the final transcript can cancel work.
     * Returns true if speech was interrupted.
     */
    fun onPartialTranscript(partialText: String): Boolean {
        if (!speaking || !VoiceCommands.isBargeIn(partialText)) return false
        interruptSpeaking()
        return true
    }

    /** Cut current speech only; queued/running work continues. */
    fun interruptSpeaking() {
        speaker.stopSpeaking()
        synchronized(lock) { currentSpeechJob }?.cancel()
    }

    /** Notification "থামো" action / programmatic stop: same as saying stop. */
    fun cancelCurrent() = stopAll(lastLanguage)

    /**
     * Speak an announcement that is not a user turn (service notices).
     * Goes through the same speech serialization as turn summaries, so it
     * never talks over one, and becomes the repeatable last summary.
     */
    fun speakAnnouncement(text: String, language: VoiceLanguage = lastLanguage) {
        val summary = VoiceCommands.spokenSummary(text, language, config.summaryMaxChars)
        lastSummary = summary
        speakNow(summary, language)
    }

    /** Service is ending the call: cancel everything, speak nothing more. */
    fun close() {
        val jobs: List<Job>
        synchronized(lock) {
            if (closed) return
            closed = true
            generation++
            queue.clear()
            jobs = listOfNotNull(workerJob, currentSpeechJob) + speechJobs
            currentSpeechJob = null
            speechJobs.clear()
        }
        speaker.stopSpeaking()
        jobs.forEach { it.cancel() }
        runningTurn = false
        speaking = false
        setState(VoiceBridgeState.ENDED)
    }

    // -- Commands -----------------------------------------------------------

    private fun stopAll(language: VoiceLanguage) {
        val wasSpeaking = speaking
        val jobs: List<Job>
        synchronized(lock) {
            generation++ // any late engine result is now stale: never spoken
            queue.clear()
            // Keep workerJob: the next worker joins it, so a request made
            // immediately after stop never overlaps the cancelled turn.
            jobs = listOfNotNull(workerJob, currentSpeechJob) + speechJobs
            currentSpeechJob = null
            speechJobs.clear()
        }
        speaker.stopSpeaking()
        jobs.forEach { it.cancel() }
        runningTurn = false
        currentActivity = null
        setState(VoiceBridgeState.LISTENING)
        notifyUpdate(stoppedText(language))
        // Confirm aloud only when we were not just cut off mid-speech:
        // after a barge-in the user is about to speak, don't talk over them.
        if (!wasSpeaking) speakNow(VoiceCommands.line(VoiceLine.STOPPED, language), language)
    }

    private fun endCall() {
        close()
        listener.onEndCallRequested()
    }

    private fun statusLine(language: VoiceLanguage): String {
        val queued = queuedCount
        val activity = currentActivity
        return when {
            runningTurn && language == VoiceLanguage.BENGALI ->
                "কাজ চলছে" + (activity?.let { ": $it" } ?: "") + "।" +
                    if (queued > 0) " আরও ${queued}টি কাজ অপেক্ষা করছে।" else ""
            runningTurn ->
                "Working" + (activity?.let { ": $it" } ?: "") + "." +
                    if (queued > 0) " $queued more waiting." else ""
            queued > 0 && language == VoiceLanguage.BENGALI -> "${queued}টি কাজ অপেক্ষা করছে।"
            queued > 0 -> "$queued requests waiting."
            else -> VoiceCommands.line(VoiceLine.IDLE, language)
        }
    }

    // -- Worker: one turn at a time, FIFO -----------------------------------

    /** Caller must hold [lock]. Joins a just-cancelled worker first so a
     *  stop-then-immediately-new-request never runs two turns at once. */
    private fun ensureWorkerLocked() {
        if (closed || workerJob?.isActive == true) return
        val previous = workerJob
        workerJob = scope.launch {
            previous?.join()
            drainQueue()
        }
    }

    private suspend fun drainQueue() {
        val self = currentCoroutineContext()[Job]
        while (true) {
            val item = synchronized(lock) {
                if (closed || queue.isEmpty()) {
                    if (workerJob === self) workerJob = null
                    null
                } else queue.removeFirst()
            } ?: break
            val gen = synchronized(lock) { generation }
            when (item) {
                is QueuedItem.SpeakOnly -> speak(item.text, item.language)
                is QueuedItem.Turn -> runTurn(item, gen)
            }
        }
        // Only announce idle if no successor worker has already taken over.
        if (!closed && synchronized(lock) { workerJob == null }) {
            setState(VoiceBridgeState.LISTENING)
            notifyUpdate()
        }
    }

    private suspend fun runTurn(item: QueuedItem.Turn, gen: Long) {
        runningTurn = true
        currentActivity = item.text.take(60)
        setState(VoiceBridgeState.WORKING)
        notifyUpdate()
        try {
            val result = engine.runTurn(
                VoiceTurnInput(item.text, item.language, config.conversationId),
            ) { event -> onEngineEvent(event, gen) }
            if (synchronized(lock) { gen != generation || closed }) return // stopped meanwhile
            val summary = VoiceCommands.spokenSummary(
                result.spokenSummary?.takeIf { it.isNotBlank() } ?: result.replyText,
                item.language,
                config.summaryMaxChars,
            )
            lastSummary = summary
            listener.onAgentReply(result, summary)
            setState(VoiceBridgeState.SPEAKING)
            notifyUpdate(summary)
            speak(summary, item.language)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (synchronized(lock) { gen == generation && !closed }) {
                val line = VoiceCommands.line(VoiceLine.ERROR, item.language)
                lastSummary = line
                // Mirror the failure to chat too: a spoken-only error
                // leaves the transcript showing a request with no reply.
                listener.onAgentReply(
                    VoiceTurnResult(replyText = line, success = false), line,
                )
                notifyUpdate(line)
                speak(line, item.language)
            }
        } finally {
            runningTurn = false
            currentActivity = null
        }
    }

    private fun onEngineEvent(event: VoiceAgentEvent, gen: Long) {
        if (synchronized(lock) { gen != generation || closed }) return
        currentActivity = when (event) {
            is VoiceAgentEvent.Progress -> event.message
            is VoiceAgentEvent.ToolStarted -> event.label ?: event.toolName
            is VoiceAgentEvent.ToolFinished -> currentActivity
        }
        if (event !is VoiceAgentEvent.ToolFinished) notifyUpdate()
    }

    // -- Speech --------------------------------------------------------------

    /** Speak outside the turn queue (repeat/status/help). Serialized with
     *  turn summaries by [speechMutex], so it never talks over them, but
     *  it does not wait behind a running build. */
    private fun speakNow(text: String, language: VoiceLanguage) {
        if (synchronized(lock) { closed }) return
        val job = scope.launch { speak(text, language) }
        synchronized(lock) { speechJobs.add(job) }
        job.invokeOnCompletion { synchronized(lock) { speechJobs.remove(job) } }
    }

    private suspend fun speak(text: String, language: VoiceLanguage) {
        speechMutex.withLock {
            if (synchronized(lock) { closed }) return
            speaking = true
            // Detached so barge-in can cancel speech without cancelling
            // the worker turn that is awaiting it.
            val job = scope.async { speaker.speak(text, language) }
            synchronized(lock) { currentSpeechJob = job }
            try {
                job.await()
            } catch (e: CancellationException) {
                speaker.stopSpeaking()
                job.cancel()
                // Rethrow only if OUR coroutine was cancelled (stop/close);
                // a barge-in cancels just the speech job and we carry on.
                if (!currentCoroutineContext().isActive) throw e
            } catch (e: Exception) {
                // TTS failure must not kill the turn queue; the summary is
                // already in the notification and mirrored to chat.
            } finally {
                synchronized(lock) { if (currentSpeechJob === job) currentSpeechJob = null }
                speaking = false
            }
        }
    }

    // -- Notification text ----------------------------------------------------

    private fun setState(state: VoiceBridgeState) {
        _state.value = state
    }

    private fun stoppedText(language: VoiceLanguage): String =
        if (language == VoiceLanguage.BENGALI) "থামানো হয়েছে। আবার বলুন।"
        else "Stopped. Say what to do next."

    /**
     * Notification copy in the language of the last utterance. [detail]
     * overrides the body (spoken summary / stopped / error line).
     */
    private fun notifyUpdate(detail: String? = null) {
        val bn = lastLanguage == VoiceLanguage.BENGALI
        val queued = queuedCount
        val (title, body) = when (_state.value) {
            VoiceBridgeState.WORKING -> Pair(
                if (bn) "লাইভ কল — কাজ চলছে" else "Live call — working",
                detail ?: currentActivity ?: if (bn) "কাজ চলছে…" else "Working…",
            )
            VoiceBridgeState.SPEAKING -> Pair(
                if (bn) "লাইভ কল — বলছি" else "Live call — speaking",
                detail ?: lastSummary ?: "",
            )
            VoiceBridgeState.LISTENING -> Pair(
                if (bn) "লাইভ কল চলছে" else "Live call",
                detail ?: if (bn) "শুনছি — বলুন কী করতে হবে" else "Listening — say what to do",
            )
            VoiceBridgeState.ENDED -> Pair(
                if (bn) "কল শেষ" else "Call ended", detail ?: "",
            )
        }
        val suffix = when {
            queued == 0 -> ""
            bn -> " • আরও ${queued}টি অপেক্ষায়"
            else -> " • $queued queued"
        }
        listener.onNotificationUpdate(
            VoiceNotification(_state.value, title, body + suffix, queued),
        )
    }
}
