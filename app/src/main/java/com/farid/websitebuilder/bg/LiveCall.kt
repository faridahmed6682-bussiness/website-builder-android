package com.farid.websitebuilder.bg

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    /** Honest, user-facing problem message. */
    fun onError(messageBn: String) {}
    /**
     * Focus suspension started/ended (pass-5 M2): the service mirrors
     * this into LiveCallUiState.focusSuspended so the panel can show
     * WHY the call is idle instead of "কথা বলতে ট্যাপ করুন".
     */
    fun onFocusSuspendedChanged(suspended: Boolean) {}
    /**
     * Realtime Gemini Live transport actually running (true) vs
     * tap-to-talk (false, incl. after a transport failure fallback):
     * the panel labels its tap button from this — in Live mode a tap
     * interrupts playback, it does not stop-and-send an utterance.
     */
    fun onLiveTransportChanged(active: Boolean) {}
}

/**
 * Gemini Live (bidirectional WebSocket audio) transport port.
 *
 * Implemented by GeminiLiveClient when an own Gemini key is available;
 * the stub below says so plainly when it is not, and [LiveCall] falls
 * back to tap-to-talk instead of pretending a realtime call is running.
 */
interface GeminiLiveTransport {
    val isAvailable: Boolean
    suspend fun start(listener: LiveCallListener)
    suspend fun sendAudio(pcm16: ByteArray)
    suspend fun stop()
    fun setMuted(value: Boolean) {}
    fun setSuspended(value: Boolean) {}
    fun setDucked(value: Boolean) {}
    fun interrupt() {}
}

/**
 * Realtime Live transport seam, ordered by [models] (owner order:
 * gemini-4-live first, gemini-3.8-live fallback — see
 * Providers.liveCallChain for the site-catalog verification).
 * Used only when no own-key lease provider is wired, so this
 * transport is honestly unavailable: [LiveCall.startWithTransport] names the
 * models it could not connect and falls back to tap-to-talk, which
 * runs the full agent/tool path. It never pretends a realtime
 * Gemini Live session is running.
 */
class UnavailableGeminiLiveTransport(
    val models: List<String> = listOf("gemini-4-live", "gemini-3.8-live"),
) : GeminiLiveTransport {
    override val isAvailable: Boolean = false

    override suspend fun start(listener: LiveCallListener) = Unit

    /** Honest one-line fallback notice for the call panel. */
    fun fallbackNotice(): String =
        "Live calling models (${models.joinToString(" → ")}) are not " +
            "connected yet — tap-to-talk mode: tap, speak, tap when done."

    override suspend fun sendAudio(pcm16: ByteArray) = Unit
    override suspend fun stop() = Unit
}

/**
 * Rich reply from the agent path (pass-3 M1): the full [text] plus
 * whether it ends in a pending question the next utterance ANSWERS, and
 * that question's [pendingOptions] (spoken after the question). The
 * plain-String provider cannot carry the flag, which left
 * `questionPending` permanently false in production and let answer
 * words ("বন্ধ"/"আবার"/"bye") be hijacked as commands.
 */
data class LiveCallReply(
    val text: String,
    val questionPending: Boolean = false,
    val pendingOptions: List<String> = emptyList(),
)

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
 * agent-turn finals heard during speech are queued as turns unless they
 * are recognizably TTS echo (pass-3 M4), and a stop partial barges in
 * immediately.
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
    private val listener: LiveCallListener,
    /**
     * Preferred provider (pass-3 M1): same turn, but returns
     * [LiveCallReply] so a pending question + its options reach the
     * bridge. Optional only so existing wiring keeps compiling until
     * the service/core slices pass it; when set it wins over
     * [replyProvider].
     */
    private val richReplyProvider:
        (suspend (String, (String) -> Unit) -> LiveCallReply)? = null,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var recognizer: SpeechRecognizer? = null
    /** Read cross-thread by [selfAudioActive] (focus-loss callback). */
    @Volatile private var recognizerActive = false
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    /** Languages whose missing voice was already reported (once each). */
    private val ttsErrorReported = mutableSetOf<VoiceLanguage>()
    private var ttsInitSeq = 0
    /**
     * The one in-flight/held utterance and its bridge waiter. The bridge
     * serializes speech, and focus loss does NOT complete the waiter
     * (pass-2 H4), so a held reply can never be overwritten by the next
     * one — the next summary simply queues behind it in the bridge.
     */
    private var currentSpeech: Pair<String, VoiceLanguage>? = null
    private var speechWaiter: CompletableDeferred<Unit>? = null
    private var bridge: VoiceToolBridge? = null
    /** Realtime transport when one is actually running (pass-2 M2).
     *  Volatile: read cross-thread by [selfAudioActive]. */
    @Volatile private var transport: GeminiLiveTransport? = null

    @Volatile var phase: LiveCallPhase = LiveCallPhase.IDLE
        private set
    @Volatile var muted: Boolean = false
        private set
    @Volatile private var callActive = false
    private var consecutiveErrors = 0
    private var released = false
    /** Audio focus lost (GSM call): mic + TTS held until focus returns. */
    @Volatile private var focusSuspended = false
    private var focusSuspendedSinceMs = 0L
    /** Long-suspension notice already shown for this suspension (H1). */
    private var focusTimeoutNotified = false
    @Volatile private var ducked = false
    /**
     * Current speech was cut/held before finishing (focus loss, noisy
     * route, TTS not ready) and must be (re)spoken when allowed.
     * Pass-4 H1: GAIN after a mere duck has this false, so nothing
     * re-speaks. Cleared when utterances are actually queued/done.
     */
    private var speechInterrupted = false
    /** Noisy-route hold (pass-4 M5): speech held until unmute. */
    private var routeHeld = false
    /** When speech actually became route-held (pass-5 M1 bound);
     *  0 = route held but no speech held yet (staleness clock starts
     *  when a summary is held, not at the unplug). */
    private var routeHeldSinceMs = 0L
    private var routeHoldWarned = false
    private var duckSeq = 0
    private var idleWarned = false
    /** Service gates tap recovery on a focus re-request (pass-4 M1). */
    val isFocusSuspended: Boolean get() = focusSuspended
    private var utteranceSeq = 0
    /** Volatile: read cross-thread by [selfAudioActive]. */
    @Volatile private var currentUtteranceId: String? = null
    /**
     * elapsedRealtime of the last successful recognizer start / TTS
     * queue; -1 = never. The out-of-process STT/TTS engines request
     * audio focus themselves, so the service needs this (with
     * [selfAudioActive]) to tell our own engine stealing focus from
     * a real GSM call — see VoiceCommands.focusLossAction.
     */
    @Volatile private var lastSelfAudioStartMs = -1L

    /**
     * Our own tap-to-talk STT/TTS is producing audio right now.
     * Transport (Gemini Live) audio is not self-audio for this
     * purpose: it does not go through the recognizer/TTS engines
     * that steal focus, so a focus loss then is a real one.
     */
    val selfAudioActive: Boolean
        get() = transport == null &&
            (recognizerActive || currentUtteranceId != null)

    /** Milliseconds since our STT/TTS last started; MAX if never. */
    val msSinceSelfAudioStart: Long
        get() {
            val startedAtMs = lastSelfAudioStartMs
            if (startedAtMs < 0L) return Long.MAX_VALUE
            return (SystemClock.elapsedRealtime() - startedAtMs)
                .coerceAtLeast(0L)
        }
    /** All utterance ids of the current speech, for chunk-failure
     *  accounting (pass-2 L2); only the last one ends the speech. */
    private val activeUtteranceIds = mutableSetOf<String>()
    private var failedChunks = 0
    /** Invalidates pending delayed recognizer restarts (pass-2 M10). */
    private var restartSeq = 0
    /** Last user/turn activity, for the idle-call timeout (pass-2 H1). */
    private var lastActivityMs = 0L
    private var fatalReported = false
    /** Index into VoiceCommands.recognitionLanguageChain (STT fallback). */
    private var recognitionLanguageIndex = 0
    private var lastSpokenText: String? = null
    /** Last partial transcript: DONE-stop often yields NO_MATCH with no
     *  final on OEM recognizers; the partial must not be lost. */
    private var lastPartialText: String = ""
    private var finalizing = false
    private var recognizerSessionSeq = 0
    private var zeroPartialErrors = 0

    private val bengali: Locale = Locale.forLanguageTag("bn-BD")

    /** Begin the loop: greet-free, straight to listening (user tapped call). */
    fun start() = startInternal(preserveCallState = false)

    /**
     * [preserveCallState] is the transport-failure fallback: the user
     * may have muted, or a GSM call may hold focus, while Gemini Live
     * was connecting — resetting those here reopened the mic against
     * the mute / over the other call.
     */
    private fun startInternal(preserveCallState: Boolean) {
        post {
            if (released) return@post
            // Idempotent: a second start while the loop is mid-turn would
            // double-start the recognizer and spin on ERROR_RECOGNIZER_BUSY.
            if (callActive && phase != LiveCallPhase.IDLE &&
                phase != LiveCallPhase.ERROR
            ) return@post
            callActive = true
            // Fresh per-call state (pass-2 L3): reuse after a muted /
            // errored call must not start silent or instantly erroring.
            if (!preserveCallState) {
                muted = false
                ducked = false
                routeHeld = false
                routeHeldSinceMs = 0L
                routeHoldWarned = false
                focusSuspended = false
                focusTimeoutNotified = false
            }
            consecutiveErrors = 0
            fatalReported = false
            recognitionLanguageIndex = 0
            speechInterrupted = false
            idleWarned = false
            ttsErrorReported.clear()
            touchActivity()
            ensureBridge()
            ensureTts()
            startIdleWatchdog()
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                // Fatal, not a zombie ERROR call holding the mic FGS
                // forever (pass-2 H2): tell the user and hang up.
                failFatally(
                    "No voice recognition service is available on this phone — please type instead."
                )
                return@post
            }
            startListening()
            if (muted || focusSuspended) setPhase(LiveCallPhase.IDLE)
        }
    }

    private fun touchActivity() {
        lastActivityMs = SystemClock.elapsedRealtime()
    }

    /**
     * Idle/focus watchdog (pass-2 H1, pass-3 H1): a silent call must not
     * restart the recognizer, hold the mic FGS and wake lock forever.
     * A focus-suspended call is NOT killed on a timer any more — a GSM
     * call longer than the old 5-minute cap used to fatally end the
     * call and cancel the running build. Suspension ends via delayed
     * GAIN (service re-requests focus, pass-4 M1), a tap that first
     * re-requests focus, hang-up, or a 30-minute bound (warned at
     * 5 minutes on panel + notification).
     * A running turn / speaking summary counts as activity.
     */
    private val idleWatchdog = object : Runnable {
        override fun run() {
            if (!callActive || released) return
            val now = SystemClock.elapsedRealtime()
            val runningTurn = bridge?.isRunningTurn == true
            val speaking = bridge?.isSpeaking == true
            // Pass-5 M1: held-not-playing speech is NOT activity — it
            // blocked the bridge waiter with isSpeaking true and
            // defeated the muted idle timeout forever (mic FGS + wake
            // lock until the 6 h ceiling). A running turn still counts.
            val bridgeBusy = VoiceCommands.isWatchdogActivity(
                runningTurn, speaking, routeHeld,
            )
            // A running turn is activity: the idle clock restarts when
            // it finishes, not from before the build started.
            if (bridgeBusy && !focusSuspended) {
                touchActivity()
                idleWarned = false
            }
            // Realtime transport activity is invisible here (pass-4
            // L10); a running transport counts as activity — but a
            // muted/suspended one must not defeat the muted idle /
            // focus bounds forever.
            if (VoiceCommands.transportCountsAsWatchdogActivity(
                    transportRunning = transport != null,
                    muted = muted,
                    focusSuspended = focusSuspended,
                )
            ) {
                touchActivity()
            }
            // Pass-4 L11: a deliberately muted call gets a longer
            // idle budget than a silent open mic.
            val idleTimeout = if (muted) MUTED_IDLE_TIMEOUT_MS
            else IDLE_CALL_TIMEOUT_MS
            val routeAction = if (routeHeld && routeHeldSinceMs > 0L) {
                VoiceCommands.routeHoldAction(
                    now - routeHeldSinceMs, routeHoldWarned,
                    ROUTE_HOLD_WARN_MS, ROUTE_HOLD_MAX_MS,
                )
            } else {
                VoiceCommands.RouteHoldAction.NONE
            }
            when {
                routeAction == VoiceCommands.RouteHoldAction.DROP -> {
                    // Pass-5 M1: bound the noisy-route hold like focus.
                    // Drop the stale held speech (freeing the bridge
                    // waiter); the route stays held for any later
                    // summary until unmute, each with its own clock.
                    // The muted idle timeout then ends a forgotten call.
                    routeHeldSinceMs = 0L
                    routeHoldWarned = false
                    if (transport != null && currentSpeech == null) {
                        // Live mode: nothing held to drop; the route
                        // stays held (muted) until unmute resumes it.
                        listener.onError(
                            "Still muted after the headset was removed — unmute to continue the call."
                        )
                    } else {
                        listener.onError(
                            "The previous reply was not spoken because the headset was removed — " +
                                "unmute and say it again."
                        )
                        completeSpeech(dropHeld = true)
                    }
                    mainHandler.postDelayed(this, IDLE_CHECK_MS)
                }
                routeAction == VoiceCommands.RouteHoldAction.WARN -> {
                    routeHoldWarned = true
                    val msg = "The headset is removed — unless you unmute, " +
                        "the reply will be dropped shortly."
                    listener.onError(msg)
                    listener.onCallStatus("Live call muted", msg)
                    mainHandler.postDelayed(this, IDLE_CHECK_MS)
                }
                focusSuspended &&
                    now - focusSuspendedSinceMs > FOCUS_SUSPENSION_MAX_MS -> {
                    // Pass-4 M1: suspension is bounded well under the
                    // service's 6 h ceiling (warned at 5 min below);
                    // focus never came back, end honestly instead of
                    // holding mic FGS + wake lock deaf for hours.
                    failFatally(
                        "The live call was ended because it was paused too long for another call."
                    )
                }
                focusSuspended &&
                    now - focusSuspendedSinceMs > FOCUS_LOSS_TIMEOUT_MS -> {
                    // Notify once (panel AND notification, pass-4 M1),
                    // keep waiting: delayed GAIN after the other call,
                    // or a tap (service re-requests focus), resumes.
                    if (!focusTimeoutNotified) {
                        focusTimeoutNotified = true
                        val msg = "Live call paused for another call — " +
                            "it will resume when that call ends, or tap to restart."
                        listener.onError(msg)
                        listener.onCallStatus("Live call paused", msg)
                    }
                    mainHandler.postDelayed(this, IDLE_CHECK_MS)
                }
                !bridgeBusy && !focusSuspended &&
                    now - lastActivityMs > idleTimeout ->
                    failFatally(
                        "No speech was heard for a long time — the live call was ended."
                    )
                !bridgeBusy && !focusSuspended && !idleWarned &&
                    now - lastActivityMs > idleTimeout - IDLE_WARN_BEFORE_MS -> {
                    // Pass-4 L11: warn before the idle end, not after.
                    idleWarned = true
                    listener.onError(
                        "Nothing is being heard — the live call will end shortly. Speak, or tap."
                    )
                    mainHandler.postDelayed(this, IDLE_CHECK_MS)
                }
                else -> mainHandler.postDelayed(this, IDLE_CHECK_MS)
            }
        }
    }

    private fun startIdleWatchdog() {
        mainHandler.removeCallbacks(idleWatchdog)
        mainHandler.postDelayed(idleWatchdog, IDLE_CHECK_MS)
    }

    /**
     * Unrecoverable voice failure: report once and ask the service to
     * hang up instead of idling in ERROR with a dead mic (pass-2 H2).
     */
    private fun failFatally(messageBn: String) {
        if (fatalReported) return
        fatalReported = true
        restartSeq++
        recognizer?.cancel()
        recognizerActive = false
        setPhase(LiveCallPhase.ERROR)
        listener.onError(messageBn)
        listener.onEndCallRequested()
    }

    /**
     * Try the realtime transport first; honest fallback to tap-to-talk when
     * it is unavailable (the current stub always is).
     */
    fun startWithTransport(transport: GeminiLiveTransport) {
        if (!transport.isAvailable) {
            // Honest fallback: name the Live models that could not
            // connect (gemini-4-live → gemini-3.8-live) and that this
            // call is tap-to-talk, instead of pretending realtime.
            (transport as? UnavailableGeminiLiveTransport)?.let {
                listener.onError(it.fallbackNotice())
            }
            listener.onLiveTransportChanged(false)
            start()
            return
        }
        post {
            if (released) return@post
            // Idempotent like start(): a second transport start over a
            // running call would double-stream the microphone.
            if (callActive && phase != LiveCallPhase.IDLE &&
                phase != LiveCallPhase.ERROR
            ) {
                return@post
            }
            // Keep the reference and mark active BEFORE start (pass-2
            // M2), so stop()/release() can always stop it. Fresh
            // per-call state too: a reused instance must not inherit
            // the previous call's mute/focus/route state (the service
            // replays any real setup-window focus/noisy event after).
            this.transport = transport
            callActive = true
            muted = false
            consecutiveErrors = 0
            fatalReported = false
            recognitionLanguageIndex = 0
            ducked = false
            speechInterrupted = false
            routeHeld = false
            routeHeldSinceMs = 0L
            routeHoldWarned = false
            idleWarned = false
            focusSuspended = false
            focusTimeoutNotified = false
            ttsErrorReported.clear()
            touchActivity()
            startIdleWatchdog()
            setPhase(LiveCallPhase.LISTENING)
            listener.onLiveTransportChanged(true)
            scope.launch {
                try {
                    transport.start(listener)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Pass-4 L10: a hung-up/released call must not be
                    // resurrected by a late transport failure.
                    if (released || !callActive ||
                        this@LiveCall.transport !== transport
                    ) {
                        return@launch
                    }
                    this@LiveCall.transport = null
                    listener.onLiveTransportChanged(false)
                    listener.onError("Live connection failed — the conversation will continue in tap-to-talk mode.")
                    callActive = false
                    // Preserve mute/focus/route state the user/system
                    // set while Live was running (see startInternal).
                    startInternal(preserveCallState = true)
                }
            }
        }
    }

    /**
     * Tap-to-talk toggle: listening -> stop & send; speaking -> cut
     * speech; focus-suspended -> explicit recovery (pass-3 H1: after a
     * permanent focus loss no GAIN may ever come, so the user's tap is
     * the resume signal — the service should also re-request focus on
     * tap). Returns false when the tap cannot act (muted / thinking)
     * so the caller can unmute or explain instead of
     * the tap silently doing nothing (pass-2 M10). Note the service
     * owns the muted state shown in UI/notification, so unmuting is
     * deliberately NOT done here behind its back.
     */
    fun tapToTalk(): Boolean {
        if (released) return false
        // Pass-4 L10: known no-op states answer synchronously (phase/
        // muted are volatile), instead of a result computed inside
        // post{} and discarded by the service. The post still runs
        // for the muted error line / state recheck.
        val knownNoOp = muted || phase == LiveCallPhase.THINKING
        var acted = !knownNoOp
        post {
            touchActivity()
            idleWarned = false
            if (muted) {
                listener.onError("Muted — unmute first.")
                acted = false
                return@post
            }
            if (focusSuspended) {
                // User explicitly tapped while suspended (pass-3 H1).
                // The service re-requests audio focus BEFORE calling
                // this (pass-4 M1) and only forwards the tap on grant,
                // so resuming here never runs unfocused.
                callActive = true
                ensureBridge()
                ensureTts()
                resumeAfterAudioFocus(resumeListening = true)
                return@post
            }
            callActive = true
            if (transport != null) {
                // Live mode: the mic streams continuously; a tap only
                // cuts playback. Falling through to the recognizer
                // branches opened a second microphone path competing
                // with the Live capture.
                transport?.interrupt()
                if (phase == LiveCallPhase.SPEAKING) {
                    setPhase(LiveCallPhase.LISTENING)
                }
                return@post
            }
            ensureBridge()
            when (phase) {
                LiveCallPhase.LISTENING -> {
                    if (recognizerActive) {
                        finalizing = true
                        recognizer?.stopListening()
                    } else if (lastPartialText.isNotBlank()) {
                        val partial = lastPartialText; lastPartialText = ""
                        handleFinalTranscript(partial)
                    } else {
                        restartSeq++
                        startListening()
                    }
                }
                LiveCallPhase.SPEAKING -> {
                    bridge?.interruptSpeaking()
                    startListening()
                }
                // Mic is already open during THINKING so থামো/status/end
                // can be spoken; a tap has nothing to add.
                LiveCallPhase.THINKING -> acted = false
                else -> {
                    // Fresh retry budget after an ERROR/IDLE verdict,
                    // and Bengali first again: the user may have
                    // downloaded the bn-BD pack since the fallback.
                    consecutiveErrors = 0
                    recognitionLanguageIndex = 0
                    ensureTts()
                    startListening()
                }
            }
        }
        return acted
    }

    fun setMuted(value: Boolean) {
        transport?.setMuted(value)
        post {
            muted = value
            touchActivity()
            idleWarned = false
            if (value) {
                // Mute = mic off (voice commands too). Speech finishes
                // (except a noisy-route hold, which already cut it).
                restartSeq++ // no delayed restart may reopen a muted mic
                recognizer?.cancel()
                recognizerActive = false
                if (phase == LiveCallPhase.LISTENING) setPhase(LiveCallPhase.IDLE)
            } else if (callActive) {
                consecutiveErrors = 0
                // Pass-4 M5/H1: unmute releases a noisy-route hold and
                // speaks held/cut speech that resume honoured mute for.
                // Pass-5 M1: but not stale speech past the hold bound
                // (watchdog tick may not have dropped it yet).
                val routeStale = routeHeld && routeHeldSinceMs > 0L &&
                    SystemClock.elapsedRealtime() - routeHeldSinceMs >
                    ROUTE_HOLD_MAX_MS
                routeHeld = false
                routeHeldSinceMs = 0L
                routeHoldWarned = false
                val held = currentSpeech
                if (routeStale && held != null && speechWaiter != null) {
                    listener.onError(
                        "The previous reply was not spoken because you were muted for a long time — " +
                            "please say it again."
                    )
                    completeSpeech(dropHeld = true)
                } else if (held != null && speechWaiter != null &&
                    speechInterrupted && !focusSuspended
                ) {
                    speakHeld(held.first, held.second)
                }
                // Noisy-route hold on the Live transport ends at
                // unmute too (unless focus still suspends the call).
                if (transport != null && !focusSuspended) {
                    transport?.setSuspended(false)
                    // Mute/noisy demoted LISTENING to IDLE; Live mode
                    // has no recognizer reopen to restore the phase.
                    if (phase == LiveCallPhase.IDLE) {
                        setPhase(LiveCallPhase.LISTENING)
                    }
                }
                // Reopen the command channel even mid-think/mid-speech.
                // (No-op in Live mode: startListening is transport-guarded.)
                startListening()
            }
        }
    }

    /**
     * Audio focus lost (incoming GSM call): stop mic AND speech. Unlike
     * user mute, a reply must not finish talking over the phone call.
     * The bridge waiter is deliberately NOT completed (pass-2 H4):
     * completing it let the next summary overwrite the held reply in a
     * single slot, silently losing it. The held/current speech stays in
     * [currentSpeech], the bridge queues behind it, and
     * [resumeAfterAudioFocus] re-speaks it from the start. The speech
     * watchdog and focus-loss timeout bound the wait.
     */
    fun suspendForAudioFocus() {
        post {
            if (released) return@post
            if (!focusSuspended) {
                focusSuspendedSinceMs = SystemClock.elapsedRealtime()
                focusTimeoutNotified = false
            }
            val wasSuspended = focusSuspended
            focusSuspended = true
            // A real suspension supersedes ducking (pass-3 H1): GAIN
            // must not restore full volume into a still-ducked state
            // or leave later utterances quiet forever.
            ducked = false
            duckSeq++
            transport?.setDucked(false)
            // Pass-4 H1: only speech actually cut/held here may be
            // re-spoken on GAIN.
            if (currentSpeech != null && speechWaiter != null) {
                speechInterrupted = true
            }
            if (!wasSuspended) {
                // Pass-5 M2: panel line at suspension START (not only
                // the 5-min notice), notification status, and the
                // UiState flag via the service.
                val msg = "Live call paused for another call — " +
                    "it will resume when that call ends, or tap to restart."
                listener.onFocusSuspendedChanged(true)
                listener.onError(msg)
                listener.onCallStatus("Live call paused", msg)
            }
            restartSeq++
            transport?.setSuspended(true)
            recognizer?.cancel()
            recognizerActive = false
            tts?.stop()
            currentUtteranceId = null
            activeUtteranceIds.clear()
            if (phase == LiveCallPhase.LISTENING || phase == LiveCallPhase.SPEAKING) {
                setPhase(LiveCallPhase.IDLE)
            }
        }
    }

    /**
     * Duckable focus loss (nav prompt etc., pass-2 H5 / pass-3 H1):
     * keep the mic open and lower TTS volume for subsequent utterances
     * instead of suspending the whole call (which re-spoke the whole
     * summary on GAIN). The service must route
     * AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK here as setDucked(true) and
     * AUDIOFOCUS_GAIN to setDucked(false) + [resumeAfterAudioFocus].
     */
    fun setDucked(ducked: Boolean) {
        transport?.setDucked(ducked)
        post {
            if (released) return@post
            this.ducked = ducked
            // Pass-4 L1: ducking only affects utterances queued after
            // it (accepted limitation — re-queueing would restart the
            // summary), but a GAIN that never arrives must not leave
            // every later utterance at 0.3 volume forever.
            val seq = ++duckSeq
            if (ducked) {
                mainHandler.postDelayed(
                    {
                        if (seq == duckSeq) {
                            this.ducked = false
                            transport?.setDucked(false)
                        }
                    },
                    DUCK_TIMEOUT_MS,
                )
            }
        }
    }

    /**
     * Headset unplugged / audio becoming noisy (pass-3 M3): cut TTS at
     * once so the reply does not keep talking on the builtin speaker.
     * Mic-mute alone ([setMuted]) deliberately lets speech finish, so
     * the service's noisy receiver must call this AND mute. Queued
     * announcements/summaries are held for unmute (pass-4 M5).
     */
    fun interruptSpeakingForNoisyRoute() {
        post {
            if (released || !callActive) return@post
            // Pass-4 M5: hold, don't drop. Speech actually playing is
            // cut and marked interrupted; held/queued speech (focus
            // hold, bridge mutex) was never about to blast the speaker
            // and stays queued behind its waiter. No bridge epoch
            // bump, so queued summaries/announcements survive and
            // questionPending keeps its question. Unmute re-speaks.
            // Pass-5 M1: only hold when speech exists or is on its way
            // (running/queued turn will produce a summary that must not
            // blast the speaker); with nothing speaking or queued there
            // is nothing to hold and no stale re-speak later. The
            // staleness clock starts when speech is actually held.
            // Live transport: model audio must stop blasting the
            // builtin speaker too, and stay held until unmute (mute
            // alone only stopped the mic stream).
            if (transport != null) {
                transport?.interrupt()
                transport?.setSuspended(true)
                if (routeHeldSinceMs == 0L) {
                    routeHeldSinceMs = SystemClock.elapsedRealtime()
                    routeHoldWarned = false
                }
                routeHeld = true
            }
            val hasCurrent = currentSpeech != null && speechWaiter != null
            if (VoiceCommands.shouldSetRouteHold(
                    hasCurrentSpeech = hasCurrent,
                    bridgeSpeaking = bridge?.isSpeaking == true,
                    runningTurn = bridge?.isRunningTurn == true,
                    queuedTurns = bridge?.queuedCount ?: 0,
                )
            ) {
                if (hasCurrent && routeHeldSinceMs == 0L) {
                    routeHeldSinceMs = SystemClock.elapsedRealtime()
                    routeHoldWarned = false
                }
                routeHeld = true
            }
            val playing = currentSpeech != null &&
                speechWaiter != null && !speechInterrupted &&
                currentUtteranceId != null
            if (currentSpeech != null && speechWaiter != null) {
                speechInterrupted = true
            }
            // Clear ids BEFORE stop so the utterance onStop callback
            // cannot complete/drop the held waiter.
            currentUtteranceId = null
            activeUtteranceIds.clear()
            if (playing) tts?.stop()
            if (phase == LiveCallPhase.SPEAKING) {
                setPhase(LiveCallPhase.IDLE)
            }
            val msg = if (routeHeld) {
                "Headset removed — sound stopped and muted. " +
                    "Unmute and I will repeat the reply."
            } else {
                "Headset removed — muted."
            }
            listener.onError(msg)
            listener.onCallStatus("Live call muted", msg)
        }
    }

    fun resumeAfterAudioFocus(resumeListening: Boolean) {
        post {
            if (released) return@post
            // Pass-4 H1: GAIN after a mere duck (never suspended)
            // only unducks. The old code re-spoke the current summary
            // from the start after every nav prompt, because
            // currentSpeech/speechWaiter are always set while speaking.
            if (!focusSuspended) {
                ducked = false
                duckSeq++
                transport?.setDucked(false)
                return@post
            }
            focusSuspended = false
            focusTimeoutNotified = false
            // A noisy-route hold still owns the transport suspension
            // until unmute; focus GAIN alone must not blast the speaker.
            if (!routeHeld) transport?.setSuspended(false)
            transport?.setDucked(false)
            listener.onFocusSuspendedChanged(false)
            ducked = false
            duckSeq++
            touchActivity()
            idleWarned = false
            val held = currentSpeech
            when {
                // Re-speak only speech the suspension actually cut,
                // honouring a mute/route hold set meanwhile (the held
                // speech then waits for unmute, see setMuted).
                held != null && speechWaiter != null &&
                    VoiceCommands.shouldRespeakHeldSpeech(
                        wasFocusSuspended = true,
                        speechInterrupted = speechInterrupted,
                        muted = muted,
                        routeHeld = routeHeld,
                    ) -> speakHeld(held.first, held.second)
                transport != null && callActive && !muted && !routeHeld ->
                    setPhase(LiveCallPhase.LISTENING)
                resumeListening && callActive && !muted -> startListening()
            }
        }
    }

    /** End the call loop but keep objects reusable for the next call. */
    fun stop() {
        post {
            callActive = false
            focusSuspended = false
            focusTimeoutNotified = false
            ducked = false
            duckSeq++
            speechInterrupted = false
            routeHeld = false
            routeHeldSinceMs = 0L
            routeHoldWarned = false
            mainHandler.removeCallbacks(idleWatchdog)
            restartSeq++
            stopTransport()
            listener.onLiveTransportChanged(false)
            bridge?.close()
            bridge = null
            recognizer?.cancel()
            recognizerActive = false
            tts?.stop()
            // Explicitly release the waiter (pass-2 L3) instead of
            // relying on bridge cancellation to unblock it.
            completeSpeech(dropHeld = true)
            // Reset per-call state for the documented reuse path (L3).
            muted = false
            consecutiveErrors = 0
            fatalReported = false
            recognitionLanguageIndex = 0
            ttsErrorReported.clear()
            setPhase(LiveCallPhase.IDLE)
        }
    }

    /** Full teardown: destroy recognizer + TTS. Instance is dead afterwards. */
    fun release() {
        post {
            released = true
            callActive = false
            focusSuspended = false
            focusTimeoutNotified = false
            ducked = false
            duckSeq++
            speechInterrupted = false
            routeHeld = false
            routeHeldSinceMs = 0L
            routeHoldWarned = false
            mainHandler.removeCallbacks(idleWatchdog)
            restartSeq++
            stopTransport()
            listener.onLiveTransportChanged(false)
            bridge?.close()
            bridge = null
            recognizer?.destroy()
            recognizer = null
            recognizerActive = false
            tts?.stop()
            tts?.shutdown()
            tts = null
            ttsReady = false
            completeSpeech(dropHeld = true)
            scope.cancel()
            setPhase(LiveCallPhase.IDLE)
        }
    }

    private fun stopTransport() {
        val active = transport ?: return
        transport = null
        // Fresh scope: release() cancels [scope] right after this.
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            runCatching { active.stop() }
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
                    // Rich provider wins (pass-3 M1): it carries the
                    // pending-question flag + options the plain String
                    // provider drops, so weak answer words stop being
                    // hijacked as commands and options get spoken.
                    val reply = withContext(Dispatchers.IO) {
                        richReplyProvider?.invoke(input.text) { progress ->
                            onEvent(VoiceAgentEvent.Progress(progress))
                        } ?: LiveCallReply(
                            replyProvider(input.text) { progress ->
                                onEvent(VoiceAgentEvent.Progress(progress))
                            },
                        )
                    }
                    return VoiceTurnResult(
                        replyText = reply.text,
                        questionPending = reply.questionPending,
                        pendingOptions = reply.pendingOptions,
                    )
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
                        // Pass-4 L2: bridge back to LISTENING means the
                        // busy period ended; a saturated busy-error
                        // counter must not make the next idle error
                        // instantly fatal (epoch-cancelled summaries
                        // never completeSpeech to reset it).
                        if (notification.state == VoiceBridgeState.LISTENING) {
                            consecutiveErrors = 0
                        }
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
                                // SPEAKING is owned by the speaker while
                                // speech really is playing; if the bridge
                                // says LISTENING and nothing is speaking,
                                // phase must not sit at SPEAKING/IDLE
                                // forever (pass-2 L4).
                                if (phase != LiveCallPhase.SPEAKING ||
                                    bridge?.isSpeaking != true
                                ) {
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

                override fun onUserTranscriptNotRun(
                    text: String,
                    language: VoiceLanguage,
                ) {
                    // Panel only, marked not-run (pass-4 L6): never a
                    // chat bubble for work that did not run.
                    listener.onTranscript(
                        "Work queue is full — this did not run; say it again: $text",
                        isFinal = true,
                    )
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
        // Live transport owns the microphone (continuous PCM capture);
        // the recognizer must never open alongside it. Every reopen
        // path (unmute, resume, speech end, tap) funnels through here.
        if (transport != null) return
        if (released || muted || !callActive || focusSuspended || recognizerActive) return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            // Current chain entry: bn-BD normally; a recognizer that
            // refuses it advances the chain (see onRecognitionError)
            // instead of the call dying on the first language error.
            val chain = VoiceCommands.recognitionLanguageChain(
                Locale.getDefault().toLanguageTag(),
            )
            val language = chain[
                recognitionLanguageIndex.coerceIn(0, chain.lastIndex)
            ]
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language)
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
            // Our recognizer engine may now steal audio focus from
            // the service; stamp it so that loss is ignored as self.
            lastSelfAudioStartMs = SystemClock.elapsedRealtime()
            // Session watchdog: a recognizer that never calls back
            // wedged LISTENING forever (DONE did nothing). Recreate
            // and restart, submitting any partial first.
            val session = ++recognizerSessionSeq
            mainHandler.postDelayed({
                if (session == recognizerSessionSeq && recognizerActive &&
                    callActive && !muted && !focusSuspended
                ) {
                    recognizerActive = false
                    runCatching { recognizer?.destroy() }
                    recognizer = null
                    val partial = lastPartialText
                    if (finalizing && partial.isNotBlank()) {
                        finalizing = false; lastPartialText = ""
                        handleFinalTranscript(partial)
                    } else {
                        ensureListeningDelayed()
                    }
                }
            }, RECOGNIZER_SESSION_TIMEOUT_MS)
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
        // Token-guarded (pass-2 M10): mute/stop/focus-loss/an ERROR or
        // IDLE verdict bumps restartSeq, so a stale delayed restart can
        // never flip the phase back to LISTENING over that verdict.
        val seq = restartSeq
        mainHandler.postDelayed(
            { if (seq == restartSeq) startListening() },
            delayMs,
        )
    }

    /**
     * Count a recognizer error, capped (pass-3 M2): busy retries run
     * for a whole long turn, so the counter must not grow unbounded —
     * backoff saturates long before the cap anyway.
     */
    private fun bumpConsecutiveErrors() {
        consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(32)
    }

    /** Bounded exponential backoff for recognizer retries (pass-2 H2). */
    private fun errorBackoffMs(): Long {
        val shift = (consecutiveErrors - 1).coerceIn(0, 4)
        return (BUSY_RETRY_DELAY_MS shl shift).coerceAtMost(MAX_RETRY_DELAY_MS)
    }

    private fun ensureTts() {
        if (tts != null) return
        val seq = ++ttsInitSeq
        val engine = TextToSpeech(appContext) { status ->
            post {
                if (seq != ttsInitSeq) return@post // superseded engine
                if (status != TextToSpeech.SUCCESS) {
                    onTtsInitFailed()
                    return@post
                }
                val ready = tts ?: return@post
                // Call audio, not media: without this TTS defaults to
                // the music stream, so the panel's speaker route
                // (setCommunicationDevice, which only routes
                // VOICE_COMMUNICATION) did nothing for the voice and
                // replies played at media volume / earpiece in
                // MODE_IN_COMMUNICATION — inaudible on a call.
                ready.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                ready.setSpeechRate(0.95f)
                ready.setOnUtteranceProgressListener(utteranceListener)
                ttsReady = true
                // If focus was lost / route held during init, keep the
                // reply held instead of speaking over the call/speaker.
                // Only interrupted speech starts here (pass-4 H1): a
                // summary already playing must never restart.
                if (!focusSuspended && !routeHeld && speechInterrupted) {
                    currentSpeech?.let { held ->
                        if (speechWaiter != null) speakHeld(held.first, held.second)
                    }
                }
            }
        }
        tts = engine
        // Init watchdog (pass-2 H3): some OEM engines never call back,
        // which used to hang held speech (and the whole bridge queue)
        // forever. Treat silence as init failure and retry next time.
        mainHandler.postDelayed(
            {
                if (seq == ttsInitSeq && tts === engine && !ttsReady) {
                    onTtsInitFailed()
                }
            },
            TTS_INIT_TIMEOUT_MS,
        )
    }

    private fun onTtsInitFailed() {
        listener.onError("The reply cannot be spoken — read it as text instead.")
        // Do not stick in SPEAKING with a queued reply that can never
        // play, and drop the dead engine so the next ensureTts()
        // retries instead of reusing it forever. Completing the waiter
        // unblocks the bridge queue.
        ttsInitSeq++
        tts?.shutdown()
        tts = null
        ttsReady = false
        completeSpeech(dropHeld = true)
    }

    /**
     * Bridge speaker: suspend until the utterance finishes or is cut
     * (barge-in / stop complete the waiter promptly; focus loss holds
     * it, see [suspendForAudioFocus]). The bridge serializes calls, so
     * one waiter slot is enough.
     *
     * Watchdog (pass-2 H3): if the engine never calls back, the waiter
     * used to hang forever, deadlocking every later summary/status
     * behind the bridge speech mutex. Active speaking time (not held /
     * initializing time) is bounded by a generous per-char estimate; on
     * timeout the engine is stopped, dropped as suspect, and recreated
     * on the next [ensureTts]. A total cap bounds held/initializing
     * speech, but focus-suspended time does not count toward it
     * (pass-3 H1): a long GSM call must not eat the held reply.
     */
    private suspend fun speakAndWait(text: String, language: VoiceLanguage) {
        if (text.isBlank()) return
        val waiter = CompletableDeferred<Unit>()
        post {
            if (released || !callActive) {
                waiter.complete(Unit)
                return@post
            }
            speechWaiter = waiter
            currentSpeech = text to language
            lastSpokenText = text
            speakHeld(text, language)
        }
        val estimateMs = SPEECH_TIMEOUT_BASE_MS +
            text.length * SPEECH_TIMEOUT_PER_CHAR_MS
        var activeMs = 0L
        var totalMs = 0L
        try {
            while (!waiter.isCompleted) {
                val done = withTimeoutOrNull(SPEECH_WATCHDOG_TICK_MS) {
                    waiter.await()
                }
                if (done != null) break
                // Focus-held time counts toward neither cap (H1):
                // the reply is waiting for the other call to end, not
                // for a stuck engine. Stop/close still cancels it.
                if (!focusSuspended && !routeHeld) {
                    totalMs += SPEECH_WATCHDOG_TICK_MS
                }
                // Held (focus/route) / initializing time is not the
                // engine failing to finish an utterance; don't count it.
                if (!focusSuspended && !routeHeld && ttsReady) {
                    activeMs += SPEECH_WATCHDOG_TICK_MS
                }
                if (activeMs > estimateMs || totalMs > SPEECH_TOTAL_CAP_MS) {
                    onSpeechTimeout()
                    break
                }
            }
        } catch (e: CancellationException) {
            post {
                if (speechWaiter === waiter) {
                    speechWaiter = null
                    currentSpeech = null
                    speechInterrupted = false
                    routeHeldSinceMs = 0L
                    routeHoldWarned = false
                    currentUtteranceId = null
                    activeUtteranceIds.clear()
                    tts?.stop()
                }
            }
            throw e
        }
    }

    private fun onSpeechTimeout() {
        post {
            // Engine suspect: stop it, drop it, recreate on next use.
            ttsInitSeq++
            tts?.stop()
            tts?.shutdown()
            tts = null
            ttsReady = false
            listener.onError("The reply cannot be spoken — read it as text instead.")
            completeSpeech(dropHeld = true)
        }
    }

    /** Main thread: speak now, or hold until TTS ready / focus returns. */
    private fun speakHeld(text: String, language: VoiceLanguage) {
        currentSpeech = text to language
        if (focusSuspended || routeHeld) {
            // Held (pass-4 M5): waiter stays, unmute/GAIN re-speaks.
            // Pass-5 M1: staleness clock starts at hold time.
            if (routeHeld && routeHeldSinceMs == 0L) {
                routeHeldSinceMs = SystemClock.elapsedRealtime()
                routeHoldWarned = false
            }
            speechInterrupted = true
            if (phase == LiveCallPhase.SPEAKING) setPhase(LiveCallPhase.IDLE)
            return
        }
        ensureTts()
        if (!ttsReady) {
            speechInterrupted = true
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
        val chunks = VoiceCommands.chunkForSpeech(text, MAX_TTS_CHUNK_CHARS)
        var lastQueuedId: String? = null
        activeUtteranceIds.clear()
        failedChunks = 0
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
            val params = Bundle().apply {
                putFloat(
                    TextToSpeech.Engine.KEY_PARAM_VOLUME,
                    if (ducked) 0.3f else 1.0f,
                )
            }
            if (engine.speak(chunk, mode, params, utteranceId) ==
                TextToSpeech.SUCCESS
            ) {
                lastQueuedId = utteranceId
                activeUtteranceIds.add(utteranceId)
            } else {
                // Counted and reported at completion (pass-2 L2): a
                // refused chunk must not silently eat a sentence.
                failedChunks++
            }
        }
        // Only the last successfully queued chunk ends the speech;
        // intermediate chunk errors are counted via activeUtteranceIds.
        currentUtteranceId = lastQueuedId
        // Actually playing now (pass-4 H1): a duck->GAIN from here
        // must not re-speak it.
        if (lastQueuedId != null) {
            speechInterrupted = false
            // Our TTS engine may now steal audio focus from the
            // service; stamp it so that loss is ignored as self.
            lastSelfAudioStartMs = SystemClock.elapsedRealtime()
        }
        if (lastQueuedId == null) {
            listener.onError("The reply cannot be spoken — read it as text instead.")
            completeSpeech(dropHeld = true)
        }
        // Keep the command channel open while speaking (থামো barges in);
        // agent-turn finals heard now are dropped as echo in
        // handleFinalTranscript.
        ensureListeningDelayed()
    }

    private fun applyTtsLanguage(engine: TextToSpeech, language: VoiceLanguage) {
        // Fallback chain (pass-2 H7): wanted locale -> generic same
        // language -> device default, with the honest missing-voice
        // error for EITHER language (wanting English used to fall back
        // to generic Bengali and report nothing).
        val wanted = if (language == VoiceLanguage.BENGALI) bengali else Locale.US
        if (engine.setLanguage(wanted).isLanguageOk()) return
        val generic = if (language == VoiceLanguage.BENGALI) {
            Locale.forLanguageTag("bn")
        } else {
            Locale.ENGLISH
        }
        if (engine.setLanguage(generic).isLanguageOk()) return
        engine.setLanguage(Locale.getDefault())
        if (ttsErrorReported.add(language)) {
            listener.onError(
                if (language == VoiceLanguage.BENGALI) {
                    "No Bengali voice on this phone — read the reply as text, " +
                        "or download a Bengali TTS voice in Settings."
                } else {
                    "No English voice on this phone — read the reply as text instead."
                }
            )
        }
    }

    private fun Int.isLanguageOk(): Boolean =
        this != TextToSpeech.LANG_MISSING_DATA &&
            this != TextToSpeech.LANG_NOT_SUPPORTED

    /**
     * Speech finished or was cut: release the bridge waiter and restore
     * the phase from bridge state. Idempotent — duplicate utterance
     * callbacks and stopSpeaking races land here more than once.
     */
    private fun completeSpeech(dropHeld: Boolean = false) {
        // Report partial chunk loss once (pass-2 L2), unless the speech
        // was deliberately dropped (stop/barge-in/timeout already told).
        if (!dropHeld && failedChunks > 0 && callActive && !released) {
            listener.onError(
                "Part of the reply could not be spoken — the full reply is in the chat."
            )
        }
        failedChunks = 0
        activeUtteranceIds.clear()
        currentUtteranceId = null
        currentSpeech = null
        speechInterrupted = false
        routeHeldSinceMs = 0L
        routeHoldWarned = false
        val waiter = speechWaiter
        speechWaiter = null
        touchActivity()
        // Speech finishing is progress: fresh recognizer error budget
        // for the command channel that reopens now.
        consecutiveErrors = 0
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
        waiter?.complete(Unit)
        // Command channel: make sure the mic is (back) open — but not
        // into mute/focus-suspension churn (pass-2 L4).
        if (callActive && !released && !muted && !focusSuspended) {
            ensureListeningDelayed()
        }
    }

    private fun handleFinalTranscript(text: String) {
        // A result racing stop()/mute must not fire a turn after hang-up.
        if (!callActive || released || muted || focusSuspended) return
        consecutiveErrors = 0
        touchActivity()
        idleWarned = false
        val activeBridge = ensureBridge()
        val intent = VoiceCommands.classify(
            text, activeBridge.isSpeaking, activeBridge.isRunningTurn,
            questionPending = activeBridge.questionPending,
        )
        if (activeBridge.isSpeaking && intent != VoiceIntent.AGENT_TURN &&
            VoiceCommands.isCommandEcho(text, lastSpokenText)
        ) {
            // Pass-5 M5(a): echo of a command word inside the spoken
            // text (help line contains থামো/আবার বলো/কল শেষ করো) must
            // not stop/repeat/end the call. Surfaced marked not-run;
            // the same words after speech ends work normally.
            listener.onTranscript(
                "Heard but not run (sounded like an echo of my own voice): $text",
                isFinal = true,
            )
            ensureListeningDelayed()
            return
        }
        if (activeBridge.isSpeaking && intent == VoiceIntent.AGENT_TURN &&
            VoiceCommands.isLikelyEcho(text, lastSpokenText) &&
            !isShortPendingAnswer(text, activeBridge) &&
            // Pass-5 M5(c): long genuine answers overlapping the
            // question are exempt unless near-verbatim echo.
            !(activeBridge.questionPending &&
                VoiceCommands.isLongPendingAnswerExempt(
                    text, lastSpokenText,
                    activeBridge.pendingOptionsLineText,
                ))
        ) {
            // Mic is open during speech for commands; a sentence that
            // mostly overlaps the summary being spoken is TTS echo, and
            // queueing it would loop the agent on its own words. Only
            // that recognizably-echo case is dropped now (pass-3 M4):
            // a NEW request spoken over TTS falls through and queues as
            // a turn behind the summary. Commands also go through.
            // Pass-4 M3(a): surface the drop marked not-run — a genuine
            // request sharing words with the summary was silently lost
            // and the user could not tell it never ran.
            listener.onTranscript(
                "Heard but not run (sounded like an echo of my own voice): $text",
                isFinal = true,
            )
            ensureListeningDelayed()
            return
        }
        listener.onTranscript(text, isFinal = true)
        // Bridge classifies commands locally (stop cancels the turn,
        // status/repeat/help speak, end hangs up) and queues the rest as
        // agent turns. Phase follows via its notification updates.
        when (activeBridge.onFinalTranscript(text)) {
            // QUEUE_FULL already surfaced marked not-run via the
            // bridge listener (pass-4 L6); no second panel line.
            VoiceSubmitResult.QUEUE_FULL -> Unit
            VoiceSubmitResult.IGNORED_DUPLICATE -> listener.onTranscript(
                "The same thing was heard twice — it ran only once.",
                isFinal = true,
            )
            else -> Unit
        }
        // Reopen the mic at once: থামো/status/end must be hearable while
        // the agent thinks, not only after it finishes speaking.
        ensureListeningDelayed()
    }

    /**
     * A short answer to a pending question (pass-3 M1+M4): the spoken
     * question + options contain the answer's words, so the echo guard
     * would eat exactly the reply it exists to hear. Short finals
     * while a question is pending are answers; a long final is still
     * treated as echo of the question itself.
     */
    private fun isShortPendingAnswer(
        text: String,
        activeBridge: VoiceToolBridge,
    ): Boolean {
        if (!activeBridge.questionPending) return false
        val words = VoiceCommands.normalize(text)
            .split(' ').filter { it.isNotEmpty() }
        if (words.size !in 1..8) return false
        // Pass-4 M3(b): an echo slice of the spoken options line
        // ("১ হ্যাঁ", the intro, a verbatim run) is not an answer and
        // must not clear questionPending / run the agent on its own
        // words. A bare short answer still counts.
        return !VoiceCommands.isOptionsEcho(
            text, activeBridge.pendingOptionsLineText,
        )
    }

    private fun onRecognitionError(error: Int) {
        if (!callActive || released || muted || focusSuspended) return
        // While a turn runs or TTS speaks, recognizer silence/busy is the
        // normal state of the command channel, not a call failure: reopen
        // it quietly and never overwrite THINKING/SPEAKING with ERROR.
        // Every path is bounded (pass-2 H1/H2): the counter is reset
        // only by a real final transcript or finished speech, never by
        // onReadyForSpeech, and unrecoverable errors end the call via
        // failFatally instead of leaving a zombie ERROR call holding
        // the mic FGS + wake lock with a dead mic.
        // While busy, EVERY error schedules a capped-backoff restart
        // (pass-3 M2): the command channel is the point — থামো/status/
        // end must stay hearable through a long turn, so no busy error
        // may leave the mic closed, and every busy branch increments
        // the counter so backoff actually grows. Fatal/no-restart is
        // reserved for the not-busy case.
        val bridgeBusy = bridge?.let { it.isRunningTurn || it.isSpeaking } == true
        when (error) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                // Fatal when idle: no retry fixes a missing permission.
                // While busy, keep retrying at capped backoff (M2): the
                // user may grant it in Settings mid-turn, and থামো must
                // become hearable again the moment they do. If it is
                // still missing when the turn ends, this fires again
                // not-busy and ends the call honestly.
                bumpConsecutiveErrors()
                if (bridgeBusy) {
                    ensureListeningDelayed(errorBackoffMs())
                } else {
                    failFatally("Microphone permission is needed to talk.")
                }
            }
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                // Walk the language chain before giving up: OEM
                // recognizers refuse bn-BD while bn / the device
                // language works, and the old fatal-on-first-error
                // ended every call instantly on such phones.
                val chain = VoiceCommands.recognitionLanguageChain(
                    Locale.getDefault().toLanguageTag(),
                )
                if (recognitionLanguageIndex < chain.lastIndex) {
                    recognitionLanguageIndex++
                    consecutiveErrors = 0
                    val next = chain[recognitionLanguageIndex]
                    if (!next.startsWith("bn", ignoreCase = true)) {
                        listener.onError(
                            "Bengali voice recognition is not available " +
                                "on this phone — listening in $next instead. " +
                                "Downloading the Bengali voice pack in " +
                                "Settings fixes this."
                        )
                    }
                    ensureListeningDelayed()
                } else if (bridgeBusy) {
                    // Count it (M2): without the increment this
                    // restarted at minimum delay for the whole turn.
                    bumpConsecutiveErrors()
                    ensureListeningDelayed(errorBackoffMs())
                } else {
                    failFatally(
                        "Voice recognition is not available on this phone — please type instead."
                    )
                }
            }
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                bumpConsecutiveErrors()
                when {
                    bridgeBusy ->
                        // Command channel during a turn: keep reopening
                        // (থামো must stay hearable) but with growing
                        // delay instead of a tight restart loop.
                        ensureListeningDelayed(errorBackoffMs())
                    consecutiveErrors > MAX_CONSECUTIVE_ERRORS -> {
                        // Silence: stop restarting, say so, wait for a
                        // tap; the idle watchdog ends a forgotten call.
                        restartSeq++
                        setPhase(LiveCallPhase.IDLE)
                        listener.onError("I cannot hear you — tap and speak again.")
                    }
                    else -> ensureListeningDelayed()
                }
            }
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER -> {
                // One transient blip must not kill voice input for the
                // whole call (H2): bounded exponential-backoff retry,
                // then an honest end instead of a zombie. While busy
                // the retry never stops (M2, capped delay): past the
                // budget it used to schedule nothing, leaving থামো
                // unhearable for the rest of a long turn.
                bumpConsecutiveErrors()
                if (!bridgeBusy && consecutiveErrors > MAX_NETWORK_ERRORS) {
                    failFatally(
                        "Internet connection problem — voice cannot be recognized, so the call was ended."
                    )
                } else {
                    ensureListeningDelayed(errorBackoffMs())
                }
            }
            else -> {
                // ERROR_RECOGNIZER_BUSY / ERROR_CLIENT / ERROR_AUDIO / …
                // Same M2 rule: busy keeps the command channel retrying
                // at capped backoff past the budget; idle ends honestly.
                bumpConsecutiveErrors()
                if (!bridgeBusy && consecutiveErrors > MAX_CONSECUTIVE_ERRORS) {
                    failFatally(
                        "Voice problem — the call was ended; please try again."
                    )
                } else {
                    ensureListeningDelayed(errorBackoffMs())
                }
            }
        }
    }

    private val recognitionListener = object : RecognitionListener {
        // NOTE: no consecutiveErrors reset here (pass-2 H1) — this fires
        // on every restart, which made the error bound unreachable and
        // looped a silent background call forever. Only a real final
        // transcript / finished speech resets the counter.
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            recognizerActive = false
            recognizerSessionSeq++
            val resolved = VoiceCommands.resolveFinal(
                final = "", lastPartial = lastPartialText,
                finalizing = finalizing, error = error,
            )
            if (resolved != null) {
                finalizing = false; lastPartialText = ""; zeroPartialErrors = 0
                handleFinalTranscript(resolved)
                return
            }
            finalizing = false
            if (lastPartialText.isBlank()) zeroPartialErrors++ else zeroPartialErrors = 0
            lastPartialText = ""
            // Missing bn pack often surfaces as NO_MATCH/CLIENT, not
            // LANGUAGE_*: advance chain after repeated zero-partial.
            if (zeroPartialErrors >= 2) {
                val chain = VoiceCommands.recognitionLanguageChain(
                    Locale.getDefault().toLanguageTag(),
                )
                if (recognitionLanguageIndex < chain.lastIndex) {
                    recognitionLanguageIndex++
                    zeroPartialErrors = 0
                    consecutiveErrors = 0
                }
            }
            onRecognitionError(error)
        }

        override fun onResults(results: Bundle?) {
            recognizerActive = false
            recognizerSessionSeq++
            finalizing = false
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty() && lastPartialText.isNotBlank()) {
                val partial = lastPartialText; lastPartialText = ""
                handleFinalTranscript(partial)
            } else if (text.isEmpty()) {
                onRecognitionError(SpeechRecognizer.ERROR_NO_MATCH)
            } else {
                lastPartialText = ""
                handleFinalTranscript(text)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            // Same guard as finals (pass-2 M9): a racing partial after
            // mute/hang-up/focus-loss must not barge in or resurrect a
            // transcript line.
            if (!callActive || released || muted || focusSuspended) return
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty()) return
            lastPartialText = text
            // Pass-5 L8: talking without a final is activity — partials
            // never touched the idle clock, so a long spoken sentence
            // could idle-end mid-utterance. (Muted/suspended partials
            // are already guarded out above, so TTS echo into a held
            // call cannot keep it alive.)
            touchActivity()
            idleWarned = false
            // Pass-5 M5(a): a stop partial that is an exact slice of
            // the speech playing (help line) is echo, not barge-in.
            if (bridge?.isSpeaking == true &&
                VoiceCommands.isCommandEcho(text, lastSpokenText)
            ) return
            // Barge-in: a stop partial cuts TTS at once, no final needed.
            if (bridge?.onPartialTranscript(text) == true) {
                listener.onTranscript(text, isFinal = false)
                return
            }
            // Suppress TTS echo partials while speaking (see final guard).
            if (bridge?.isSpeaking == true &&
                VoiceCommands.classify(
                    text, isSpeaking = true,
                    questionPending = bridge?.questionPending == true,
                ) == VoiceIntent.AGENT_TURN
            ) return
            listener.onTranscript(text, isFinal = false)
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private val utteranceListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            post {
                activeUtteranceIds.remove(utteranceId)
                if (utteranceId == currentUtteranceId) completeSpeech()
            }
        }

        @Deprecated("Deprecated in API 21; kept for older TTS engines")
        override fun onError(utteranceId: String?) = onUtteranceError(utteranceId)

        override fun onError(utteranceId: String?, errorCode: Int) =
            onUtteranceError(utteranceId)

        private fun onUtteranceError(utteranceId: String?) {
            post {
                // Intermediate chunk failure: count it, keep speaking
                // the rest, report at completion (pass-2 L2).
                if (activeUtteranceIds.remove(utteranceId) &&
                    utteranceId != currentUtteranceId
                ) {
                    failedChunks++
                }
                if (utteranceId == currentUtteranceId) {
                    failedChunks++
                    completeSpeech()
                }
            }
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            post {
                activeUtteranceIds.remove(utteranceId)
                if (utteranceId == currentUtteranceId) completeSpeech()
            }
        }
    }

    private companion object {
        const val UTTERANCE_ID = "live-call-reply"
        /** Under the 4000-char TextToSpeech input limit, with margin. */
        const val MAX_TTS_CHUNK_CHARS = 3_900
        const val RESTART_DELAY_MS = 350L
        const val RECOGNIZER_SESSION_TIMEOUT_MS = 30_000L
        const val BUSY_RETRY_DELAY_MS = 800L
        const val MAX_RETRY_DELAY_MS = 4_000L
        const val MAX_CONSECUTIVE_ERRORS = 5
        const val MAX_NETWORK_ERRORS = 8
        /** Silent call with no turn/speech ends itself (pass-2 H1). */
        const val IDLE_CALL_TIMEOUT_MS = 5 * 60_000L
        /**
         * Focus suspension older than this gets a one-time user notice
         * (pass-3 H1) — it no longer ends the call.
         */
        const val FOCUS_LOSS_TIMEOUT_MS = 5 * 60_000L
        /** Pass-4 M1: hard bound on focus suspension (warned at 5 min). */
        const val FOCUS_SUSPENSION_MAX_MS = 30 * 60_000L
        const val MUTED_IDLE_TIMEOUT_MS = 30 * 60_000L
        const val IDLE_WARN_BEFORE_MS = 60_000L
        /**
         * Pass-4 L1 / pass-5 L1: duck auto-clears if GAIN never
         * arrives. 120 s (was 30 s): a nav prompt longer than the
         * timeout used to get full-volume TTS back while the system
         * still considered the call ducked. The already-playing
         * utterance still does not lower (accepted limitation —
         * re-queueing would restart the summary).
         */
        const val DUCK_TIMEOUT_MS = 120_000L
        /** Pass-5 M1: noisy-route hold warn / stale-drop bounds. */
        const val ROUTE_HOLD_WARN_MS = 5 * 60_000L
        const val ROUTE_HOLD_MAX_MS = 10 * 60_000L
        const val IDLE_CHECK_MS = 30_000L
        const val TTS_INIT_TIMEOUT_MS = 10_000L
        const val SPEECH_WATCHDOG_TICK_MS = 500L
        const val SPEECH_TIMEOUT_BASE_MS = 3_000L
        /** ~5.5 chars/sec floor: far slower than real TTS at 0.95 rate. */
        const val SPEECH_TIMEOUT_PER_CHAR_MS = 180L
        const val SPEECH_TOTAL_CAP_MS = 10 * 60_000L
    }
}
