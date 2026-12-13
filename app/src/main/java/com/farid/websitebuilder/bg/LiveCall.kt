package com.farid.websitebuilder.bg

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale

enum class LiveCallPhase { IDLE, LISTENING, THINKING, SPEAKING, ERROR }

interface LiveCallListener {
    /** Partial (isFinal=false) and final user transcript lines, for the
     *  call panel only. Voice commands (থামো/status/…) appear here but are
     *  NOT chat turns; see [onUserTurn]. */
    fun onTranscript(text: String, isFinal: Boolean) {}
    /** A spoken request that became an agent turn: mirror to chat once. */
    fun onUserTurn(text: String) {}
    /** Full assistant reply (markdown and all): mirror to chat. Never
     *  spoken raw — TTS gets [onSpokenReply]'s summary. */
    fun onReply(text: String) {}
    /** Short spoken summary actually sent to TTS, for the call panel. */
    fun onSpokenReply(summary: String) {}
    /** Bridge status line for the ongoing-call notification. */
    fun onCallStatus(title: String, text: String) {}
    /** User said কল শেষ করো / end call: the service should hang up. */
    fun onEndCallRequested() {}
    fun onPhase(phase: LiveCallPhase) {}
    /** Honest, user-facing Bengali problem message. */
    fun onError(messageBn: String) {}
    /** Mic level for a simple waveform, roughly -2..10 dB. */
    fun onRms(rmsDb: Float) {}
}

/**
 * Gemini Live (bidirectional WebSocket audio) transport port.
 *
 * Not implemented in this slice: it needs a live-audio model + key from the
 * owner's pool and PCM capture/playback plumbing. The stub below says so
 * plainly and [LiveCall] falls back to tap-to-talk instead of pretending a
 * realtime call is running.
 */
interface GeminiLiveTransport {
    val isAvailable: Boolean
    suspend fun start(listener: LiveCallListener)
    suspend fun sendAudio(pcm16: ByteArray)
    suspend fun stop()
}

class UnavailableGeminiLiveTransport : GeminiLiveTransport {
    override val isAvailable: Boolean = false

    override suspend fun start(listener: LiveCallListener) {
        listener.onError(
            "Gemini Live এখনো চালু হয়নি — ট্যাপ করে বলুন মোডে কথা চলবে।"
        )
    }

    override suspend fun sendAudio(pcm16: ByteArray) = Unit
    override suspend fun stop() = Unit
}

/**
 * Tap-to-talk live call loop (R5 §5): SpeechRecognizer (bn-BD) ->
 * [VoiceToolBridge] -> reply provider (the same typed-message/agent path
 * the UI uses) -> TextToSpeech speaking only the bridge's short summary.
 *
 * The bridge is what makes voice commands work: থামো/stop cancels the
 * running turn, কী হচ্ছে/status speaks progress, আবার বলো/repeat re-speaks
 * the last summary, কল শেষ করো/end call hangs up — none of them become
 * agent turns or chat bubbles. The microphone therefore stays open while
 * the agent thinks and while TTS speaks (commands must be hearable then);
 * agent-turn finals heard during speech are dropped as TTS echo, and a
 * stop partial barges in immediately.
 *
 * SpeechRecognizer and TextToSpeech are main-thread objects; every public
 * method here is safe to call from any thread and hops to main internally.
 * The owning [LiveCallService] holds the microphone FGS, audio focus and
 * wake lock — this class is only the conversation loop.
 */
class LiveCall(
    context: Context,
    /** Full reply for the spoken text; progress feeds voice status. */
    private val replyProvider: suspend (String, (String) -> Unit) -> String,
    private val listener: LiveCallListener
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var recognizer: SpeechRecognizer? = null
    private var recognizerActive = false
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsErrorReported = false
    /** Speech held until TTS init / audio focus returns, with its waiter. */
    private var pendingSpeech: Pair<String, VoiceLanguage>? = null
    private var speechContinuation: CancellableContinuation<Unit>? = null
    private var bridge: VoiceToolBridge? = null

    @Volatile var phase: LiveCallPhase = LiveCallPhase.IDLE
        private set
    @Volatile var muted: Boolean = false
        private set
    @Volatile private var callActive = false
    private var consecutiveErrors = 0
    private var released = false
    /** Audio focus lost (GSM call): mic + TTS held until focus returns. */
    private var focusSuspended = false
    private var utteranceSeq = 0
    private var currentUtteranceId: String? = null

    private val bengali: Locale = Locale.forLanguageTag("bn-BD")

    /** Begin the loop: greet-free, straight to listening (user tapped call). */
    fun start() {
        post {
            if (released) return@post
            // Idempotent: a second start while the loop is mid-turn would
            // double-start the recognizer and spin on ERROR_RECOGNIZER_BUSY.
            if (callActive && phase != LiveCallPhase.IDLE &&
                phase != LiveCallPhase.ERROR
            ) return@post
            callActive = true
            consecutiveErrors = 0
            ensureBridge()
            ensureTts()
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                setPhase(LiveCallPhase.ERROR)
                listener.onError(
                    "এই ফোনে ভয়েস চেনার সার্ভিস পাওয়া যাচ্ছে না — লিখে কথা বলুন।"
                )
                return@post
            }
            startListening()
        }
    }

    /**
     * Try the realtime transport first; honest fallback to tap-to-talk when
     * it is unavailable (the current stub always is).
     */
    fun startWithTransport(transport: GeminiLiveTransport) {
        if (!transport.isAvailable) {
            scope.launch { transport.start(listener) } // posts the honest notice
            start()
            return
        }
        scope.launch {
            try {
                transport.start(listener)
                callActive = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                listener.onError("লাইভ সংযোগ হয়নি — ট্যাপ করে বলুন মোডে কথা চলবে।")
                start()
            }
        }
    }

    /** Tap-to-talk toggle: listening -> stop & send; speaking -> cut speech. */
    fun tapToTalk() {
        post {
            if (released) return@post
            callActive = true
            ensureBridge()
            when (phase) {
                LiveCallPhase.LISTENING -> recognizer?.stopListening()
                LiveCallPhase.SPEAKING -> {
                    bridge?.interruptSpeaking()
                    startListening()
                }
                // Mic is already open during THINKING so থামো/status/end
                // can be spoken; a tap has nothing to add.
                LiveCallPhase.THINKING -> Unit
                else -> {
                    ensureTts()
                    startListening()
                }
            }
        }
    }

    fun setMuted(value: Boolean) {
        post {
            muted = value
            if (value) {
                // Mute = mic off (voice commands too). Speech finishes.
                recognizer?.cancel()
                recognizerActive = false
                if (phase == LiveCallPhase.LISTENING) setPhase(LiveCallPhase.IDLE)
            } else if (callActive) {
                // Reopen the command channel even mid-think/mid-speech.
                startListening()
            }
        }
    }

    /**
     * Audio focus lost (incoming GSM call): stop mic AND speech. Unlike
     * user mute, a reply must not finish talking over the phone call; a
     * reply that arrives while suspended is held for [resumeAfterAudioFocus].
     * Speech already playing is cut (its bridge waiter completes, so the
     * queue is not stuck behind a summary nobody heard).
     */
    fun suspendForAudioFocus() {
        post {
            if (released) return@post
            focusSuspended = true
            recognizer?.cancel()
            recognizerActive = false
            tts?.stop()
            completeSpeech()
            if (phase == LiveCallPhase.LISTENING || phase == LiveCallPhase.SPEAKING) {
                setPhase(LiveCallPhase.IDLE)
            }
        }
    }

    fun resumeAfterAudioFocus(resumeListening: Boolean) {
        post {
            if (released) return@post
            focusSuspended = false
            val held = pendingSpeech
            pendingSpeech = null
            when {
                held != null -> speakHeld(held.first, held.second)
                resumeListening && callActive && !muted -> startListening()
            }
        }
    }

    /** Speak an announcement now (summary-cleaned, serialized by bridge). */
    fun speak(text: String) {
        post {
            if (released || text.isBlank() || !callActive) return@post
            ensureBridge().speakAnnouncement(
                text, VoiceCommands.detectLanguage(text),
            )
        }
    }

    /** End the call loop but keep objects reusable for the next call. */
    fun stop() {
        post {
            callActive = false
            focusSuspended = false
            bridge?.close()
            bridge = null
            recognizer?.cancel()
            recognizerActive = false
            tts?.stop()
            pendingSpeech = null
            speechContinuation = null
            currentUtteranceId = null
            setPhase(LiveCallPhase.IDLE)
        }
    }

    /** Full teardown: destroy recognizer + TTS. Instance is dead afterwards. */
    fun release() {
        post {
            released = true
            callActive = false
            focusSuspended = false
            bridge?.close()
            bridge = null
            recognizer?.destroy()
            recognizer = null
            recognizerActive = false
            tts?.stop()
            tts?.shutdown()
            tts = null
            ttsReady = false
            pendingSpeech = null
            speechContinuation = null
            scope.cancel()
            setPhase(LiveCallPhase.IDLE)
        }
    }

    // -- voice bridge wiring -------------------------------------------------

    /**
     * One bridge per call session: [stop] closes it (cancelling any turn),
     * the next [start] builds a fresh one. Engine = reply provider (full
     * reply, mirrored to chat by the listener; only the bridge summary is
     * spoken), speaker = TTS below, end-call = service hang-up.
     */
    private fun ensureBridge(): VoiceToolBridge {
        bridge?.let { return it }
        return VoiceToolBridge(
            scope = scope,
            engine = object : VoiceAgentEngine {
                override suspend fun runTurn(
                    input: VoiceTurnInput,
                    onEvent: (VoiceAgentEvent) -> Unit,
                ): VoiceTurnResult {
                    val reply = withContext(Dispatchers.IO) {
                        replyProvider(input.text) { progress ->
                            onEvent(VoiceAgentEvent.Progress(progress))
                        }
                    }
                    return VoiceTurnResult(replyText = reply)
                }
            },
            speaker = object : VoiceSpeaker {
                override suspend fun speak(text: String, language: VoiceLanguage) =
                    speakAndWait(text, language)

                override fun stopSpeaking() {
                    post {
                        tts?.stop()
                        // Drop held speech too, or TTS init finishing
                        // later would speak what stop just cancelled.
                        completeSpeech(dropHeld = true)
                    }
                }
            },
            listener = object : VoiceCallListener {
                override fun onNotificationUpdate(notification: VoiceNotification) {
                    post {
                        if (!callActive || released) return@post
                        // Phase follows the bridge, except SPEAKING is
                        // owned by the speaker (repeat/status speech has
                        // no bridge state change of its own).
                        when (notification.state) {
                            VoiceBridgeState.WORKING ->
                                if (phase != LiveCallPhase.SPEAKING) {
                                    setPhase(LiveCallPhase.THINKING)
                                }
                            VoiceBridgeState.SPEAKING ->
                                setPhase(LiveCallPhase.SPEAKING)
                            VoiceBridgeState.LISTENING ->
                                if (phase != LiveCallPhase.SPEAKING) {
                                    setPhase(
                                        if (muted || focusSuspended) {
                                            LiveCallPhase.IDLE
                                        } else {
                                            LiveCallPhase.LISTENING
                                        }
                                    )
                                }
                            VoiceBridgeState.ENDED -> setPhase(LiveCallPhase.IDLE)
                        }
                        listener.onCallStatus(notification.title, notification.text)
                    }
                }

                override fun onUserTranscript(text: String, language: VoiceLanguage) {
                    listener.onUserTurn(text)
                }

                override fun onAgentReply(result: VoiceTurnResult, summary: String) {
                    // Full reply to chat, summary to the call panel/TTS.
                    if (result.replyText.isNotBlank()) listener.onReply(result.replyText)
                    listener.onSpokenReply(summary)
                }

                override fun onEndCallRequested() {
                    listener.onEndCallRequested()
                }
            },
        ).also { bridge = it }
    }

    // -- internals (main thread only) --------------------------------------

    private fun post(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }

    private fun setPhase(next: LiveCallPhase) {
        phase = next
        listener.onPhase(next)
    }

    private fun ensureRecognizer(): SpeechRecognizer {
        recognizer?.let { return it }
        return SpeechRecognizer.createSpeechRecognizer(appContext).also {
            it.setRecognitionListener(recognitionListener)
            recognizer = it
        }
    }

    private fun startListening() {
        if (released || muted || !callActive || focusSuspended || recognizerActive) return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "bn-BD")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "bn-BD")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            // Let the user finish a sentence; recognizers honour these loosely.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                1_000L
            )
        }
        try {
            ensureRecognizer().startListening(intent)
            recognizerActive = true
            // Mic open is not the phase while thinking/speaking: the panel
            // keeps showing THINKING/SPEAKING, commands still get heard.
            if (phase != LiveCallPhase.THINKING && phase != LiveCallPhase.SPEAKING) {
                setPhase(LiveCallPhase.LISTENING)
            }
        } catch (_: RuntimeException) {
            recognizerActive = false
            onRecognitionError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        }
    }

    private fun ensureListeningDelayed(delayMs: Long = RESTART_DELAY_MS) {
        mainHandler.postDelayed({ startListening() }, delayMs)
    }

    private fun ensureTts() {
        if (tts != null) return
        tts = TextToSpeech(appContext) { status ->
            post {
                if (status != TextToSpeech.SUCCESS) {
                    listener.onError("ভয়েসে উত্তর বলা যাচ্ছে না — উত্তর লেখা আকারে দেখুন।")
                    // Do not stick in SPEAKING with a queued reply that can
                    // never play, and drop the dead engine so the next
                    // ensureTts() retries instead of reusing it forever.
                    // Completing the waiter unblocks the bridge queue.
                    pendingSpeech = null
                    tts?.shutdown()
                    tts = null
                    ttsReady = false
                    completeSpeech()
                    return@post
                }
                val engine = tts ?: return@post
                engine.setSpeechRate(0.95f)
                engine.setOnUtteranceProgressListener(utteranceListener)
                ttsReady = true
                // If focus was lost during init, keep the reply held for
                // resumeAfterAudioFocus instead of speaking over the call.
                if (!focusSuspended) {
                    pendingSpeech?.let { held ->
                        pendingSpeech = null
                        speakHeld(held.first, held.second)
                    }
                }
            }
        }
    }

    /**
     * Bridge speaker: suspend until the utterance finishes or is cut
     * (barge-in / stop / focus loss all complete the waiter promptly).
     * The bridge serializes calls, so one waiter slot is enough.
     */
    private suspend fun speakAndWait(text: String, language: VoiceLanguage) {
        if (text.isBlank()) return
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                post {
                    if (speechContinuation === cont) {
                        speechContinuation = null
                        pendingSpeech = null
                        currentUtteranceId = null
                        tts?.stop()
                    }
                }
            }
            post {
                if (released || !callActive) {
                    if (cont.isActive) cont.resume(Unit)
                    return@post
                }
                speechContinuation = cont
                speakHeld(text, language)
            }
        }
    }

    /** Main thread: speak now, or hold until TTS ready / focus returns. */
    private fun speakHeld(text: String, language: VoiceLanguage) {
        if (focusSuspended) {
            pendingSpeech = text to language
            if (phase == LiveCallPhase.SPEAKING) setPhase(LiveCallPhase.IDLE)
            return
        }
        ensureTts()
        if (!ttsReady) {
            pendingSpeech = text to language
            setPhase(LiveCallPhase.SPEAKING)
            return
        }
        speakNow(text, language)
    }

    private fun speakNow(text: String, language: VoiceLanguage) {
        val engine = tts ?: run { completeSpeech(); return }
        applyTtsLanguage(engine, language)
        setPhase(LiveCallPhase.SPEAKING)
        // Summaries are short, but chunk anyway under the engine's input
        // limit: first chunk QUEUE_FLUSH, the rest QUEUE_ADD in order. A
        // single over-limit speak() is refused/truncated by TTS engines.
        val chunks = chunkForSpeech(text)
        var lastQueuedId: String? = null
        chunks.forEachIndexed { index, chunk ->
            // Unique id per utterance: QUEUE_FLUSH interrupts the previous
            // utterance, whose late onError must not be mistaken for this
            // one finishing (that restarted listening mid-reply).
            val utteranceId = "$UTTERANCE_ID-${++utteranceSeq}"
            val mode = if (index == 0) {
                TextToSpeech.QUEUE_FLUSH
            } else {
                TextToSpeech.QUEUE_ADD
            }
            if (engine.speak(chunk, mode, Bundle(), utteranceId) ==
                TextToSpeech.SUCCESS
            ) {
                lastQueuedId = utteranceId
            }
        }
        // Only the last successfully queued chunk ends the speech:
        // intermediate onDone/onError ids never match currentUtteranceId.
        currentUtteranceId = lastQueuedId
        if (lastQueuedId == null) {
            listener.onError("ভয়েসে উত্তর বলা যাচ্ছে না — উত্তর লেখা আকারে দেখুন।")
            completeSpeech()
        }
        // Keep the command channel open while speaking (থামো barges in);
        // agent-turn finals heard now are dropped as echo in
        // handleFinalTranscript.
        ensureListeningDelayed()
    }

    private fun applyTtsLanguage(engine: TextToSpeech, language: VoiceLanguage) {
        val wanted = if (language == VoiceLanguage.BENGALI) bengali else Locale.US
        val result = engine.setLanguage(wanted)
        if (result != TextToSpeech.LANG_MISSING_DATA &&
            result != TextToSpeech.LANG_NOT_SUPPORTED
        ) return
        // Honest fallback: generic Bengali, else device default voice.
        val generic = engine.setLanguage(Locale.forLanguageTag("bn"))
        if ((generic == TextToSpeech.LANG_MISSING_DATA ||
                generic == TextToSpeech.LANG_NOT_SUPPORTED) &&
            language == VoiceLanguage.BENGALI && !ttsErrorReported
        ) {
            ttsErrorReported = true
            listener.onError(
                "বাংলা ভয়েস এই ফোনে নেই — উত্তর লেখা আকারে দেখুন, " +
                    "অথবা সেটিংস থেকে বাংলা TTS ডাউনলোড করুন।"
            )
        }
    }

    /**
     * Speech finished or was cut: release the bridge waiter and restore
     * the phase from bridge state. Idempotent — duplicate utterance
     * callbacks and stopSpeaking races land here more than once.
     */
    private fun completeSpeech(dropHeld: Boolean = false) {
        if (dropHeld) pendingSpeech = null
        currentUtteranceId = null
        val cont = speechContinuation
        speechContinuation = null
        if (phase == LiveCallPhase.SPEAKING) {
            setPhase(
                when {
                    !callActive || released || focusSuspended || muted ->
                        LiveCallPhase.IDLE
                    bridge?.isRunningTurn == true -> LiveCallPhase.THINKING
                    else -> LiveCallPhase.LISTENING
                }
            )
        }
        if (cont?.isActive == true) cont.resume(Unit)
        // Command channel: make sure the mic is (back) open.
        if (callActive && !released) ensureListeningDelayed()
    }

    /**
     * Split [text] into chunks of at most [MAX_TTS_CHUNK_CHARS] (under the
     * 4000-char TTS input limit), preferring sentence boundaries
     * (. ! ? । and newlines). A single sentence longer than the limit is
     * split at the last whitespace before the limit, or hard-cut if there
     * is none. Chunks are trimmed and never empty.
     */
    private fun chunkForSpeech(text: String): List<String> {
        val trimmed = text.trim()
        if (trimmed.length <= MAX_TTS_CHUNK_CHARS) return listOf(trimmed)

        // Sentence pieces, delimiter kept with its sentence. A '.' only
        // ends a sentence when followed by whitespace/end, so decimals
        // like 3.5 stay intact.
        val sentences = mutableListOf<String>()
        var start = 0
        for (i in trimmed.indices) {
            val c = trimmed[i]
            val boundary = c == '\n' ||
                ((c == '.' || c == '!' || c == '?' || c == '।') &&
                    (i == trimmed.lastIndex || trimmed[i + 1].isWhitespace()))
            if (boundary) {
                trimmed.substring(start, i + 1).trim()
                    .takeIf { it.isNotEmpty() }?.let { sentences.add(it) }
                start = i + 1
            }
        }
        if (start < trimmed.length) {
            trimmed.substring(start).trim()
                .takeIf { it.isNotEmpty() }?.let { sentences.add(it) }
        }

        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        fun flushCurrent() {
            if (current.isNotEmpty()) {
                chunks.add(current.toString())
                current.setLength(0)
            }
        }
        for (sentence in sentences) {
            if (sentence.length > MAX_TTS_CHUNK_CHARS) {
                flushCurrent()
                // Over-long sentence: emit limit-sized pieces; keep the
                // final piece in `current` so following sentences can
                // still pack onto it.
                var rest = sentence
                while (rest.length > MAX_TTS_CHUNK_CHARS) {
                    val space = rest.lastIndexOf(' ', MAX_TTS_CHUNK_CHARS)
                    val cut = when {
                        // Word boundary, unless it would leave a tiny
                        // piece (e.g. one short word then a huge URL).
                        space >= MAX_TTS_CHUNK_CHARS / 2 -> space
                        // Never split a surrogate pair across chunks.
                        rest[MAX_TTS_CHUNK_CHARS - 1].isHighSurrogate() ->
                            MAX_TTS_CHUNK_CHARS - 1
                        else -> MAX_TTS_CHUNK_CHARS
                    }
                    chunks.add(rest.substring(0, cut).trim())
                    rest = rest.substring(cut).trimStart()
                }
                current.append(rest)
            } else if (current.isEmpty()) {
                current.append(sentence)
            } else if (current.length + 1 + sentence.length <= MAX_TTS_CHUNK_CHARS) {
                current.append(' ').append(sentence)
            } else {
                flushCurrent()
                current.append(sentence)
            }
        }
        flushCurrent()
        return chunks.ifEmpty { listOf(trimmed.take(MAX_TTS_CHUNK_CHARS)) }
    }

    private fun handleFinalTranscript(text: String) {
        // A result racing stop()/mute must not fire a turn after hang-up.
        if (!callActive || released || muted || focusSuspended) return
        consecutiveErrors = 0
        val activeBridge = ensureBridge()
        val intent = VoiceCommands.classify(
            text, activeBridge.isSpeaking, activeBridge.isRunningTurn,
        )
        if (activeBridge.isSpeaking && intent == VoiceIntent.AGENT_TURN) {
            // Mic is open during speech for commands; an ordinary sentence
            // heard then is almost always TTS echo of the summary, and
            // queueing it would loop the agent on its own words. Commands
            // (stop/status/repeat/help/end) still go through.
            ensureListeningDelayed()
            return
        }
        listener.onTranscript(text, isFinal = true)
        // Bridge classifies commands locally (stop cancels the turn,
        // status/repeat/help speak, end hangs up) and queues the rest as
        // agent turns. Phase follows via its notification updates.
        activeBridge.onFinalTranscript(text)
        // Reopen the mic at once: থামো/status/end must be hearable while
        // the agent thinks, not only after it finishes speaking.
        ensureListeningDelayed()
    }

    private fun onRecognitionError(error: Int) {
        if (!callActive || released || muted || focusSuspended) return
        // While a turn runs or TTS speaks, recognizer silence/busy is the
        // normal state of the command channel, not a call failure: reopen
        // it quietly and never overwrite THINKING/SPEAKING with ERROR.
        val bridgeBusy = bridge?.let { it.isRunningTurn || it.isSpeaking } == true
        when (error) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                if (!bridgeBusy) {
                    setPhase(LiveCallPhase.ERROR)
                    listener.onError("কথা বলতে মাইক্রোফোনের অনুমতি লাগবে।")
                }
            }
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                if (bridgeBusy) {
                    ensureListeningDelayed()
                } else {
                    // Silence / unintelligible: keep the call alive, bounded.
                    consecutiveErrors++
                    if (consecutiveErrors > MAX_CONSECUTIVE_ERRORS) {
                        setPhase(LiveCallPhase.IDLE)
                        listener.onError("শুনতে পাচ্ছি না — ট্যাপ করে আবার বলুন।")
                    } else {
                        ensureListeningDelayed()
                    }
                }
            }
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_CLIENT -> {
                if (bridgeBusy) {
                    ensureListeningDelayed(BUSY_RETRY_DELAY_MS)
                } else {
                    // Bounded: a permanently busy/dead recognizer (another
                    // app holding the mic) must not retry forever.
                    consecutiveErrors++
                    if (consecutiveErrors > MAX_CONSECUTIVE_ERRORS) {
                        setPhase(LiveCallPhase.ERROR)
                        listener.onError("ভয়েসে সমস্যা হচ্ছে — ট্যাপ করে আবার চেষ্টা করুন।")
                    } else {
                        ensureListeningDelayed(BUSY_RETRY_DELAY_MS)
                    }
                }
            }
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER -> {
                if (bridgeBusy) {
                    // Turn continues; command channel retries boundedly and
                    // completeSpeech reopens it after the summary.
                    consecutiveErrors++
                    if (consecutiveErrors <= MAX_CONSECUTIVE_ERRORS) {
                        ensureListeningDelayed(BUSY_RETRY_DELAY_MS)
                    }
                } else {
                    setPhase(LiveCallPhase.ERROR)
                    listener.onError("ইন্টারনেট সংযোগে সমস্যা — ভয়েস চেনা যাচ্ছে না।")
                }
            }
            else -> {
                if (!bridgeBusy) {
                    setPhase(LiveCallPhase.ERROR)
                    listener.onError("ভয়েসে সমস্যা হয়েছে — ট্যাপ করে আবার চেষ্টা করুন।")
                }
            }
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            consecutiveErrors = 0 // recognizer healthy again
        }
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = listener.onRms(rmsdB)
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            recognizerActive = false
            onRecognitionError(error)
        }

        override fun onResults(results: Bundle?) {
            recognizerActive = false
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty()) {
                onRecognitionError(SpeechRecognizer.ERROR_NO_MATCH)
            } else {
                handleFinalTranscript(text)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty()) return
            // Barge-in: a stop partial cuts TTS at once, no final needed.
            if (bridge?.onPartialTranscript(text) == true) {
                listener.onTranscript(text, isFinal = false)
                return
            }
            // Suppress TTS echo partials while speaking (see final guard).
            if (bridge?.isSpeaking == true &&
                VoiceCommands.classify(text, isSpeaking = true) == VoiceIntent.AGENT_TURN
            ) return
            listener.onTranscript(text, isFinal = false)
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private val utteranceListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            post { if (utteranceId == currentUtteranceId) completeSpeech() }
        }

        @Deprecated("Deprecated in API 21; kept for older TTS engines")
        override fun onError(utteranceId: String?) {
            post { if (utteranceId == currentUtteranceId) completeSpeech() }
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            post { if (utteranceId == currentUtteranceId) completeSpeech() }
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            post { if (utteranceId == currentUtteranceId) completeSpeech() }
        }
    }

    private companion object {
        const val UTTERANCE_ID = "live-call-reply"
        /** Under the 4000-char TextToSpeech input limit, with margin. */
        const val MAX_TTS_CHUNK_CHARS = 3_900
        const val RESTART_DELAY_MS = 350L
        const val BUSY_RETRY_DELAY_MS = 800L
        const val MAX_CONSECUTIVE_ERRORS = 5
    }
}
