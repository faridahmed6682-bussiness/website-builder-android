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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

enum class LiveCallPhase { IDLE, LISTENING, THINKING, SPEAKING, ERROR }

interface LiveCallListener {
    /** Partial (isFinal=false) and final user transcript lines, Bengali. */
    fun onTranscript(text: String, isFinal: Boolean) {}
    /** Assistant reply text, before it is spoken. */
    fun onReply(text: String) {}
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
 * Tap-to-talk live call loop (R5 §5): SpeechRecognizer (bn-BD) -> reply
 * provider (the same typed-message/agent path the UI uses) -> TextToSpeech
 * (bn-BD) -> listen again, until the call ends or the user mutes.
 *
 * SpeechRecognizer and TextToSpeech are main-thread objects; every public
 * method here is safe to call from any thread and hops to main internally.
 * The owning [LiveCallService] holds the microphone FGS, audio focus and
 * wake lock — this class is only the conversation loop.
 */
class LiveCall(
    context: Context,
    private val replyProvider: suspend (String) -> String,
    private val listener: LiveCallListener
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null
    private var replyJob: Job? = null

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

    /** Tap-to-talk toggle: listening -> stop & send; idle -> listen. */
    fun tapToTalk() {
        post {
            if (released) return@post
            callActive = true
            when (phase) {
                LiveCallPhase.LISTENING -> recognizer?.stopListening()
                LiveCallPhase.SPEAKING -> {
                    tts?.stop()
                    startListening()
                }
                LiveCallPhase.THINKING -> Unit // reply in flight; ignore tap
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
                // Mute = mic off. A reply already speaking finishes.
                recognizer?.cancel()
                if (phase == LiveCallPhase.LISTENING) setPhase(LiveCallPhase.IDLE)
            } else if (callActive && phase == LiveCallPhase.IDLE) {
                startListening()
            }
        }
    }

    /**
     * Audio focus lost (incoming GSM call): stop mic AND speech. Unlike
     * user mute, a reply must not finish talking over the phone call; a
     * reply that arrives while suspended is held for [resumeAfterAudioFocus].
     */
    fun suspendForAudioFocus() {
        post {
            if (released) return@post
            focusSuspended = true
            recognizer?.cancel()
            tts?.stop()
            currentUtteranceId = null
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
                held != null -> speak(held)
                resumeListening && callActive && !muted &&
                    phase == LiveCallPhase.IDLE -> startListening()
            }
        }
    }

    /** Speak [text] now (also used for the assistant reply). */
    fun speak(text: String) {
        post {
            if (released || text.isBlank()) return@post
            if (focusSuspended) {
                pendingSpeech = text
                setPhase(LiveCallPhase.IDLE)
                return@post
            }
            ensureTts()
            if (!ttsReady) {
                pendingSpeech = text
                setPhase(LiveCallPhase.SPEAKING)
                return@post
            }
            speakNow(text)
        }
    }

    /** End the call loop but keep objects reusable for the next call. */
    fun stop() {
        post {
            callActive = false
            focusSuspended = false
            replyJob?.cancel()
            recognizer?.cancel()
            tts?.stop()
            pendingSpeech = null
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
            replyJob?.cancel()
            recognizer?.destroy()
            recognizer = null
            tts?.stop()
            tts?.shutdown()
            tts = null
            ttsReady = false
            scope.cancel()
            setPhase(LiveCallPhase.IDLE)
        }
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
        if (released || muted || !callActive || focusSuspended) return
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
            setPhase(LiveCallPhase.LISTENING)
        } catch (_: RuntimeException) {
            onRecognitionError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        }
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
                    pendingSpeech = null
                    tts?.shutdown()
                    tts = null
                    ttsReady = false
                    if (phase == LiveCallPhase.SPEAKING) {
                        setPhase(LiveCallPhase.IDLE)
                        if (callActive && !muted) startListening()
                    }
                    return@post
                }
                val engine = tts ?: return@post
                val result = engine.setLanguage(bengali)
                if (result == TextToSpeech.LANG_MISSING_DATA ||
                    result == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    // Honest fallback: try generic Bengali, else device default.
                    val generic = engine.setLanguage(Locale.forLanguageTag("bn"))
                    if (generic == TextToSpeech.LANG_MISSING_DATA ||
                        generic == TextToSpeech.LANG_NOT_SUPPORTED
                    ) {
                        listener.onError(
                            "বাংলা ভয়েস এই ফোনে নেই — উত্তর লেখা আকারে দেখুন, " +
                                "অথবা সেটিংস থেকে বাংলা TTS ডাউনলোড করুন।"
                        )
                    }
                }
                engine.setSpeechRate(0.95f)
                engine.setOnUtteranceProgressListener(utteranceListener)
                ttsReady = true
                // If focus was lost during init, keep the reply held for
                // resumeAfterAudioFocus instead of speaking over the call.
                if (!focusSuspended) {
                    pendingSpeech?.let {
                        pendingSpeech = null
                        speakNow(it)
                    }
                }
            }
        }
    }

    private fun speakNow(text: String) {
        val engine = tts ?: return
        setPhase(LiveCallPhase.SPEAKING)
        // Unique id per utterance: QUEUE_FLUSH interrupts the previous
        // utterance, whose late onError must not be mistaken for this one
        // finishing (that restarted listening mid-reply).
        val utteranceId = "$UTTERANCE_ID-${++utteranceSeq}"
        currentUtteranceId = utteranceId
        val params = Bundle()
        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (result == TextToSpeech.ERROR) {
            currentUtteranceId = null
            listener.onError("ভয়েসে উত্তর বলা যাচ্ছে না — উত্তর লেখা আকারে দেখুন।")
            afterSpeaking()
        }
    }

    private fun afterSpeaking() {
        // Duplicate/late callbacks (both onError overloads, tap-to-talk
        // interrupt) must not schedule a second startListening.
        if (phase != LiveCallPhase.SPEAKING) return
        currentUtteranceId = null
        if (!callActive || released) {
            setPhase(LiveCallPhase.IDLE)
            return
        }
        if (muted) {
            setPhase(LiveCallPhase.IDLE)
            return
        }
        // The loop: reply spoken -> listen for the next turn.
        mainHandler.postDelayed({ startListening() }, RESTART_DELAY_MS)
    }

    private fun handleFinalTranscript(text: String) {
        // A result racing stop()/mute must not fire a reply after hang-up.
        if (!callActive || released || muted || focusSuspended) return
        consecutiveErrors = 0
        listener.onTranscript(text, isFinal = true)
        setPhase(LiveCallPhase.THINKING)
        replyJob?.cancel()
        replyJob = scope.launch {
            val reply = try {
                withContext(Dispatchers.IO) { replyProvider(text) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "দুঃখিত, উত্তর আনতে সমস্যা হয়েছে। আবার বলুন।"
            }
            if (!callActive || released) return@launch
            listener.onReply(reply)
            speak(reply)
        }
    }

    private fun onRecognitionError(error: Int) {
        if (!callActive || released || muted) return
        when (error) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                setPhase(LiveCallPhase.ERROR)
                listener.onError("কথা বলতে মাইক্রোফোনের অনুমতি লাগবে।")
            }
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                // Silence / unintelligible: keep the call alive, bounded.
                consecutiveErrors++
                if (consecutiveErrors > MAX_CONSECUTIVE_ERRORS) {
                    setPhase(LiveCallPhase.IDLE)
                    listener.onError("শুনতে পাচ্ছি না — ট্যাপ করে আবার বলুন।")
                } else {
                    mainHandler.postDelayed({ startListening() }, RESTART_DELAY_MS)
                }
            }
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_CLIENT -> {
                // Bounded: a permanently busy/dead recognizer (another app
                // holding the mic) must not retry every 800ms forever.
                consecutiveErrors++
                if (consecutiveErrors > MAX_CONSECUTIVE_ERRORS) {
                    setPhase(LiveCallPhase.ERROR)
                    listener.onError("ভয়েসে সমস্যা হচ্ছে — ট্যাপ করে আবার চেষ্টা করুন।")
                } else {
                    mainHandler.postDelayed({ startListening() }, BUSY_RETRY_DELAY_MS)
                }
            }
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER -> {
                setPhase(LiveCallPhase.ERROR)
                listener.onError("ইন্টারনেট সংযোগে সমস্যা — ভয়েস চেনা যাচ্ছে না।")
            }
            else -> {
                setPhase(LiveCallPhase.ERROR)
                listener.onError("ভয়েসে সমস্যা হয়েছে — ট্যাপ করে আবার চেষ্টা করুন।")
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

        override fun onError(error: Int) = onRecognitionError(error)

        override fun onResults(results: Bundle?) {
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
            if (text.isNotEmpty()) listener.onTranscript(text, isFinal = false)
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private val utteranceListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            post { if (utteranceId == currentUtteranceId) afterSpeaking() }
        }

        @Deprecated("Deprecated in API 21; kept for older TTS engines")
        override fun onError(utteranceId: String?) {
            post { if (utteranceId == currentUtteranceId) afterSpeaking() }
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            post { if (utteranceId == currentUtteranceId) afterSpeaking() }
        }
    }

    private companion object {
        const val UTTERANCE_ID = "live-call-reply"
        const val RESTART_DELAY_MS = 350L
        const val BUSY_RETRY_DELAY_MS = 800L
        const val MAX_CONSECUTIVE_ERRORS = 5
    }
}
