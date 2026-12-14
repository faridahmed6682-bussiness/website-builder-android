package com.farid.websitebuilder.bg

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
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
    val source: VoiceTurnSource = VoiceTurnSource.VOICE,
)

data class VoiceTurnResult(
    /** Full reply, mirrored to chat UI via the listener. Never spoken raw. */
    val replyText: String,
    /**
     * True when the reply ends in a question the user's next utterance
     * ANSWERS. While set, ambiguous one-word phrases ("বন্ধ", "আবার",
     * "bye"…) are answers, not commands (pass-2 M7). The adapter sets
     * this from the engine's pending-question state.
     */
    val questionPending: Boolean = false,
    /**
     * Choices for the pending question (pass-3 M1), spoken after it.
     * Empty when the question is free-form or none is pending.
     */
    val pendingOptions: List<String> = emptyList(),
)

sealed interface VoiceAgentEvent {
    data class Progress(val message: String) : VoiceAgentEvent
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

    /**
     * A heard request that did NOT run (queue full, pass-4 L6). Kept
     * separate from [onUserTranscript] so it is never mirrored to chat
     * as an unmarked, duplicated user bubble; the panel shows it
     * marked not-run. Default: drop (panel line is LiveCall's job).
     */
    fun onUserTranscriptNotRun(text: String, language: VoiceLanguage) {}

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
    /** Not-yet-speaking announcement jobs (pass-2 M5): a newer
     *  announcement replaces a pending REPLACEABLE one instead of
     *  queueing behind it. Pass-5 M4: a non-replaceable announcement
     *  (queue-full notice, which may have preempted a summary) is
     *  never replaced/cancelled by a later status/repeat/help line —
     *  those wait behind it on the speech mutex. */
    private val pendingAnnouncementJobs = mutableListOf<Job>()
    private val nonReplaceableAnnouncements = mutableSetOf<Job>()
    private var generation = 0L
    /** Bumped by every interrupt/stop/close (pass-2 M4): speech that was
     *  queued before the bump must not start after it. */
    private var speechEpoch = 0L
    private var closed = false
    private var lastQueueFullAtMs = 0L

    @Volatile private var speaking = false
    @Volatile private var runningTurn = false
    @Volatile private var currentActivity: String? = null
    @Volatile private var lastLanguage = VoiceLanguage.BENGALI
    @Volatile private var lastSummary: String? = null
    /**
     * The agent's last reply asked a question; the next utterance is its
     * answer, so weak one-word phrases are not commands (pass-2 M7).
     * Set from [VoiceTurnResult.questionPending]; the service/adapter may
     * also set it directly when it knows a question is outstanding.
     */
    @Volatile var questionPending: Boolean = false
    /**
     * Spoken options line for the pending question (pass-4 M3), so
     * LiveCall's echo guard can tell an echo slice of the options
     * from a genuine short answer. Null when no question is pending.
     */
    @Volatile var pendingOptionsLineText: String? = null
        private set
    private var lastFinalNormalized: String? = null
    private var lastFinalAtMs = 0L

    private val _state = MutableStateFlow(VoiceBridgeState.LISTENING)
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

        // Duplicate window FIRST, commands included (pass-2 M6): a
        // recognizer double-final "থামো" must not stop twice (the second
        // run talked over the user), nor repeat/end the call twice.
        val normalized = VoiceCommands.normalize(text)
        val now = clockMs()
        synchronized(lock) {
            if (normalized == lastFinalNormalized &&
                now - lastFinalAtMs < config.duplicateWindowMs
            ) {
                return VoiceSubmitResult.IGNORED_DUPLICATE
            }
            lastFinalNormalized = normalized
            lastFinalAtMs = now
        }

        when (
            VoiceCommands.classify(
                text, speaking, runningTurn, questionPending = questionPending,
            )
        ) {
            VoiceIntent.STOP -> { stopAll(language); return VoiceSubmitResult.COMMAND_HANDLED }
            VoiceIntent.END_CALL -> { endCall(); return VoiceSubmitResult.COMMAND_HANDLED }
            VoiceIntent.REPEAT -> {
                // Preempt current speech (pass-2 M3): "আবার বলো" during
                // the summary restarts it, it does not queue behind it.
                // Language from the summary text itself (pass-2 H7).
                speakNow(preempt = true) {
                    val summary = lastSummary
                    if (summary != null) {
                        summary to VoiceCommands.detectLanguage(summary)
                    } else {
                        VoiceCommands.line(VoiceLine.NOTHING_TO_REPEAT, language) to language
                    }
                }
                return VoiceSubmitResult.COMMAND_HANDLED
            }
            VoiceIntent.STATUS -> {
                // Preempt, and compute the line when it actually speaks
                // so it is never stale (pass-2 M3/M5).
                speakNow(preempt = true) { statusLine(language) to language }
                return VoiceSubmitResult.COMMAND_HANDLED
            }
            VoiceIntent.HELP -> {
                speakNow(preempt = true) {
                    VoiceCommands.line(VoiceLine.HELP, language) to language
                }
                return VoiceSubmitResult.COMMAND_HANDLED
            }
            VoiceIntent.AGENT_TURN -> Unit // fall through to queueing
        }

        var queueFull = false
        var queueFullAnnounce = false
        synchronized(lock) {
            if (queue.count { it is QueuedItem.Turn } >= config.maxQueuedTurns) {
                queueFull = true
                // Dedupe the spoken line (pass-2 M5): retrying into a
                // full queue must not re-announce every time.
                if (now - lastQueueFullAtMs >= QUEUE_FULL_DEDUPE_MS) {
                    lastQueueFullAtMs = now
                    queueFullAnnounce = true
                }
                return@synchronized Unit
            }
            // A queued turn consumes any pending question: it is the answer.
            questionPending = false
            pendingOptionsLineText = null
            val busy = runningTurn || speaking || queue.isNotEmpty()
            // Pass-4 M4: speaking over TTS is the barge-in signal; a
            // turn queued behind a summary always gets a spoken ack
            // right after it, even when the general queued-ack config
            // is off — silence for the whole summary felt ignored.
            // Pass-5 L2: coalesce acks — several turns spoken over one
            // summary queued one "এরপরেই করছি" each, spoken serially.
            if (busy && (config.speakQueuedAck || speaking) &&
                queue.none { it is QueuedItem.SpeakOnly }
            ) {
                queue.addLast(
                    QueuedItem.SpeakOnly(VoiceCommands.line(VoiceLine.QUEUED, language), language),
                )
            }
            queue.addLast(QueuedItem.Turn(text, language))
            ensureWorkerLocked()
        }
        if (queueFull) {
            // Pass-5 L2: a queue-full final never ran, so it must not
            // arm the duplicate window — an immediate retry used to get
            // IGNORED_DUPLICATE ("একবারই চালু হয়েছে") for work that
            // never started.
            synchronized(lock) {
                if (lastFinalNormalized == normalized) {
                    lastFinalNormalized = null
                }
            }
            // Pass-4 L6: marked not-run, never an unmarked duplicate
            // chat bubble (retries mirrored one bubble each time).
            listener.onUserTranscriptNotRun(text, language)
            if (queueFullAnnounce) {
                // Pass-4 M4: while a summary is speaking, the notice
                // preempts it instead of waiting silently behind it;
                // repeat (আবার বলো) still replays the summary.
                // Pass-5 M4: never preempt a pending question+options
                // (the answer would answer a question never heard) —
                // the notice waits behind it. And the notice is
                // non-replaceable: a status/repeat/help line arriving
                // while it waits must not replace it.
                speakNow(
                    preempt = speaking && !questionPending,
                    nonReplaceable = true,
                ) {
                    VoiceCommands.line(VoiceLine.QUEUE_FULL, language) to language
                }
            }
            return VoiceSubmitResult.QUEUE_FULL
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
        // Pass-4 M2: weak answer words do not barge in while a
        // question+options are being spoken.
        if (!speaking ||
            !VoiceCommands.isBargeIn(partialText, questionPending)
        ) {
            return false
        }
        interruptSpeaking()
        return true
    }

    /**
     * Cut current speech AND any queued announcement (pass-2 M4): a
     * barge-in must not be followed by a stale status/repeat line
     * talking over the user's next request. Queued/running turns
     * continue; only speech is cut. The epoch bump also stops speech
     * that is still waiting for the speech mutex from starting.
     */
    fun interruptSpeaking() = interruptSpeakingInternal(
        preserveNonReplaceable = false,
    )

    /**
     * [preserveNonReplaceable] (pass-5 M4): a preempting announcement
     * cuts current speech but must not cancel a pending queue-full
     * notice waiting for the mutex — the summary was cut FOR that
     * notice. A user barge-in/tap ([interruptSpeaking]) cancels all.
     * Note the epoch bump still applies: preserved jobs carry the old
     * epoch, so [speak] exempts non-replaceable jobs from the epoch
     * check via [speechEpochExempt].
     */
    private fun interruptSpeakingInternal(preserveNonReplaceable: Boolean) {
        val jobs: List<Job>
        synchronized(lock) {
            speechEpoch++
            val preserved = if (preserveNonReplaceable) {
                pendingAnnouncementJobs.filter {
                    it in nonReplaceableAnnouncements
                }
            } else {
                emptyList()
            }
            jobs = listOfNotNull(currentSpeechJob) +
                speechJobs.filter { it !in preserved }
            currentSpeechJob = null
            pendingAnnouncementJobs.retainAll(preserved.toSet())
            nonReplaceableAnnouncements.retainAll(preserved.toSet())
            speechJobs.retainAll(preserved.toSet())
        }
        speaker.stopSpeaking()
        jobs.forEach { it.cancel() }
    }

    /** Jobs whose speech survives an epoch bump (pass-5 M4). */
    private val speechEpochExempt = mutableSetOf<Job>()

    /**
     * Speak an announcement that is not a user turn (service notices).
     * Goes through the same speech serialization as turn summaries, so it
     * never talks over one, and becomes the repeatable last summary.
     */
    fun speakAnnouncement(text: String, language: VoiceLanguage = lastLanguage) {
        val summary = VoiceCommands.spokenSummary(text, language, config.summaryMaxChars)
        lastSummary = summary
        // Voice follows the summary text, not the caller's guess (H7).
        val spokenLanguage = VoiceCommands.detectLanguage(summary)
        speakNow { summary to spokenLanguage }
    }

    /** Service is ending the call: cancel everything, speak nothing more. */
    fun close() {
        val jobs: List<Job>
        synchronized(lock) {
            if (closed) return
            closed = true
            generation++
            speechEpoch++
            // Pass-4 L6: a reopened call must not eat its first final
            // as a duplicate of the previous call's last one.
            lastFinalNormalized = null
            questionPending = false
            pendingOptionsLineText = null
            queue.clear()
            jobs = listOfNotNull(workerJob, currentSpeechJob) + speechJobs
            currentSpeechJob = null
            pendingAnnouncementJobs.clear()
            nonReplaceableAnnouncements.clear()
            speechEpochExempt.clear()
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
            speechEpoch++
            questionPending = false
            pendingOptionsLineText = null
            // Pass-4 L6: repeating the same request right after stop
            // is a new request, not a recognizer double-final.
            lastFinalNormalized = null
            queue.clear()
            // Keep workerJob: the next worker joins it, so a request made
            // immediately after stop never overlaps the cancelled turn.
            jobs = listOfNotNull(workerJob, currentSpeechJob) + speechJobs
            currentSpeechJob = null
            pendingAnnouncementJobs.clear()
            nonReplaceableAnnouncements.clear()
            speechEpochExempt.clear()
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
        if (!wasSpeaking) {
            speakNow { VoiceCommands.line(VoiceLine.STOPPED, language) to language }
        }
    }

    private fun endCall() {
        close()
        listener.onEndCallRequested()
    }

    private fun statusLine(language: VoiceLanguage): String {
        val queued = queuedCount
        // Pass-4 L11: activity text is unbounded progress copy; the
        // spoken status line must stay a line.
        val activity = currentActivity?.let {
            VoiceCommands.truncateGraphemeSafe(it, 80)
        }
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
        try {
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
        } finally {
            // Whatever killed the worker — engine cancellation, stop,
            // close — never strand the queue behind a dead workerJob or
            // leave the state stuck at WORKING (pass-2 M8).
            val orphaned = synchronized(lock) {
                if (workerJob === self) {
                    workerJob = null
                    !closed && queue.isNotEmpty()
                } else {
                    false
                }
            }
            if (orphaned) {
                // Turns queued behind the dead worker still run.
                synchronized(lock) { ensureWorkerLocked() }
            } else if (!closed && synchronized(lock) { workerJob == null }) {
                // Only announce idle if no successor has taken over.
                runningTurn = false
                setState(VoiceBridgeState.LISTENING)
                notifyUpdate()
            }
        }
    }

    private suspend fun runTurn(item: QueuedItem.Turn, gen: Long) {
        runningTurn = true
        currentActivity = VoiceCommands.truncateGraphemeSafe(item.text, 60)
        setState(VoiceBridgeState.WORKING)
        notifyUpdate()
        try {
            val result = engine.runTurn(
                VoiceTurnInput(item.text, item.language),
            ) { event -> onEngineEvent(event, gen) }
            if (synchronized(lock) { gen != generation || closed }) return // stopped meanwhile
            questionPending = result.questionPending
            // Speak the pending question's options too (pass-3 M1).
            // Pass-4 M7: question+options may exceed the summary
            // budget instead of squeezing the question to ~80 chars
            // so choices survive — TTS chunking handles length.
            // Options-line language follows the reply/question text,
            // not the user's last utterance.
            val optionsLine = if (result.questionPending) {
                VoiceCommands.pendingOptionsLine(
                    result.pendingOptions,
                    VoiceCommands.detectLanguage(result.replyText),
                )
            } else {
                null
            }
            pendingOptionsLineText = optionsLine
            val summarySource = result.replyText
            val baseSummary = VoiceCommands.spokenSummary(
                summarySource,
                // Pass-4 L5: truncation marker follows the REPLY's
                // language (the voice that will read it), not the
                // user's last utterance.
                VoiceCommands.detectLanguage(summarySource),
                config.summaryMaxChars,
            )
            val summary = if (optionsLine != null &&
                !baseSummary.contains(optionsLine)
            ) {
                "$baseSummary $optionsLine"
            } else {
                baseSummary
            }
            lastSummary = summary
            listener.onAgentReply(result, summary)
            setState(VoiceBridgeState.SPEAKING)
            notifyUpdate(summary)
            // Voice follows the summary text itself (pass-2 H7): a
            // romanized-Bengali request with a Bengali reply must not be
            // read by the English voice, nor vice versa.
            speak(summary, VoiceCommands.detectLanguage(summary))
        } catch (e: CancellationException) {
            // Our own job cancelled (stop/close): propagate. A
            // CancellationException the ENGINE threw while our job is
            // still active (e.g. an unconverted timeout) is an engine
            // failure, not a stop — rethrowing it killed the worker and
            // stranded the queue in WORKING (pass-2 M8).
            if (!currentCoroutineContext().isActive) throw e
            speakEngineError(item, gen)
        } catch (e: Exception) {
            speakEngineError(item, gen)
        } finally {
            runningTurn = false
            currentActivity = null
        }
    }

    private suspend fun speakEngineError(item: QueuedItem.Turn, gen: Long) {
        if (synchronized(lock) { gen != generation || closed }) return
        questionPending = false
        pendingOptionsLineText = null
        val line = VoiceCommands.line(VoiceLine.ERROR, item.language)
        lastSummary = line
        // Mirror the failure to chat too: a spoken-only error
        // leaves the transcript showing a request with no reply.
        listener.onAgentReply(
            VoiceTurnResult(replyText = line), line,
        )
        notifyUpdate(line)
        speak(line, item.language)
    }

    private fun onEngineEvent(event: VoiceAgentEvent, gen: Long) {
        if (synchronized(lock) { gen != generation || closed }) return
        currentActivity = when (event) {
            is VoiceAgentEvent.Progress -> event.message
        }
        notifyUpdate()
    }

    // -- Speech --------------------------------------------------------------

    /**
     * Speak outside the turn queue (repeat/status/help/queue-full).
     * [line] is evaluated when the speech actually starts, so status is
     * never stale. At most ONE announcement waits (pass-2 M5): a newer
     * one replaces the pending one instead of queueing five stale lines
     * ahead of the next summary. With [preempt] (status/repeat/help,
     * pass-2 M3) current speech is cut first instead of the answer
     * waiting behind a long summary.
     */
    private fun speakNow(
        preempt: Boolean = false,
        nonReplaceable: Boolean = false,
        line: () -> Pair<String, VoiceLanguage>,
    ) {
        if (synchronized(lock) { closed }) return
        if (preempt) interruptSpeakingInternal(preserveNonReplaceable = true)
        val epoch = synchronized(lock) { speechEpoch }
        // Lazy start: register as the pending announcement BEFORE the
        // job can run, so a replacing announcement can always find it.
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            val (text, language) = line()
            // Pass-4 L6: stay registered as the pending announcement
            // until speech actually STARTS (mutex acquired), so a
            // newer announcement replaces this one while it waits
            // instead of stale lines queueing in turn behind a summary.
            speak(text, language, epoch, epochExemptJob = job) {
                synchronized(lock) {
                    pendingAnnouncementJobs.remove(job)
                    nonReplaceableAnnouncements.remove(job)
                }
            }
        }
        val replaced: List<Job>
        synchronized(lock) {
            if (closed) {
                replaced = listOf(job)
            } else {
                // Replace only pending replaceable announcements (M4).
                replaced = pendingAnnouncementJobs.filter {
                    it !in nonReplaceableAnnouncements
                }
                pendingAnnouncementJobs.removeAll(replaced.toSet())
                pendingAnnouncementJobs.add(job)
                if (nonReplaceable) {
                    nonReplaceableAnnouncements.add(job)
                    speechEpochExempt.add(job)
                }
                speechJobs.add(job)
            }
        }
        replaced.forEach { it.cancel() }
        job.invokeOnCompletion {
            synchronized(lock) {
                speechJobs.remove(job)
                pendingAnnouncementJobs.remove(job)
                nonReplaceableAnnouncements.remove(job)
                speechEpochExempt.remove(job)
            }
        }
        if (synchronized(lock) { !closed }) job.start()
    }

    private suspend fun speak(
        text: String,
        language: VoiceLanguage,
        epoch: Long = synchronized(lock) { speechEpoch },
        epochExemptJob: Job? = null,
        onStart: () -> Unit = {},
    ) {
        speechMutex.withLock {
            // Interrupted/stopped while waiting for the mutex: this
            // speech belongs to before the interrupt, do not start it
            // over the user (pass-2 M4). Pass-5 M4 exemption: a
            // non-replaceable queue-full notice survives the epoch bump
            // of a later preempting announcement (close/stop still
            // cancel its job outright, and [closed] still blocks it).
            val epochStale = synchronized(lock) {
                epoch != speechEpoch &&
                    (epochExemptJob == null ||
                        epochExemptJob !in speechEpochExempt)
            }
            if (synchronized(lock) { closed } || epochStale) {
                // Pass-4 L10: epoch-cancelled queued speech must not
                // leave the bridge (and panel) stuck at SPEAKING.
                if (!closed && !runningTurn &&
                    _state.value == VoiceBridgeState.SPEAKING
                ) {
                    setState(VoiceBridgeState.LISTENING)
                    notifyUpdate()
                }
                return
            }
            onStart()
            // Detached + lazy so barge-in can cancel speech without
            // cancelling the worker turn awaiting it, and so the job is
            // registered under [lock] BEFORE it can start speaking —
            // no window where an interrupt misses it (pass-2 M4).
            val job = scope.async(start = CoroutineStart.LAZY) {
                speaker.speak(text, language)
            }
            synchronized(lock) { currentSpeechJob = job }
            speaking = true
            job.start()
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

    private companion object {
        /** Queue-full line is spoken at most once per this window (M5). */
        const val QUEUE_FULL_DEDUPE_MS = 10_000L
    }
}
