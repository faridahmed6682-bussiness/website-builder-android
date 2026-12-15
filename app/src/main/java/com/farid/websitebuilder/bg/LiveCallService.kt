package com.farid.websitebuilder.bg

import android.Manifest
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.farid.websitebuilder.R
import com.farid.websitebuilder.net.Providers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Port the chat/core slice fills in: spoken turns go through the exact same
 * reply path as typed messages, and transcript/phase events feed the
 * in-app live panel. Core wires this at app start.
 */
object LiveCallBridge {
    /** Full reply for the spoken text; progress lines feed voice status. */
    @Volatile
    var replyProvider: (suspend (String, (String) -> Unit) -> String)? = null

    /**
     * Preferred provider (voice M1): carries questionPending +
     * pendingOptions so answer words are not hijacked as commands.
     * Core wires this alongside [replyProvider]; when set it wins.
     */
    @Volatile
    var richReplyProvider:
        (suspend (String, (String) -> Unit) -> LiveCallReply)? = null

    /**
     * Gemini Live run_agent_task ONLY: (modelRequest,
     * userTranscript, progress). The request arg is authored by
     * the Live model (paraphrase), so it must never be the text
     * browser intent is detected on — [userTranscript] is the
     * final input transcription of what the user actually said,
     * and core passes it through as the turn's browserIntentText.
     * Tap-to-talk keeps using [richReplyProvider] (its text IS
     * the user's). No fallback to the rich/plain providers here:
     * unwired means the task does not run, rather than running
     * with model text unlocking browse_*.
     */
    @Volatile
    var liveAgentTaskProvider:
        (suspend (String, String, (String) -> Unit) -> LiveCallReply)? =
        null

    @Volatile
    var listener: LiveCallListener? = null

    /** Own-Gemini-key lease for Gemini Live (core wires KeyPool). */
    @Volatile
    var liveKeyProvider: ((Set<String>) -> LiveKeyLease?)? = null

    /** Pinned live model order (gemini-4-live first by default). */
    @Volatile
    var liveModelOrderProvider: (() -> List<String>)? = null
}

/** UI-observable live-call state (panel + notification stay in sync). */
data class LiveCallUiState(
    val inCall: Boolean = false,
    val muted: Boolean = false,
    val phase: LiveCallPhase = LiveCallPhase.IDLE,
    val startedAtWallMs: Long = 0L,
    /** Pass-5 M2: audio-focus suspension visible to the panel. */
    val focusSuspended: Boolean = false,
    /**
     * Wall time the last call ended / failed to start. Distinct on
     * every terminal transition so collectors ALWAYS observe it:
     * resetting to a bare LiveCallUiState() equalled the pre-call
     * state, StateFlow conflated it, and MainActivity's optimistic
     * callActive latch never cleared after a refused start — every
     * later phone tap only reopened the panel.
     */
    val lastEndedAtWallMs: Long = 0L,
    val statusText: String? = null,
    /** Gemini Live realtime transport running (vs tap-to-talk). */
    val liveTransport: Boolean = false,
)

/**
 * microphone foreground service hosting the live voice call (R5 §5).
 *
 * While-in-use rule: RECORD_AUDIO must already be granted and the app in
 * the foreground when this starts — [start] checks the permission and the
 * caller (visible UI) guarantees foreground. After that the user may
 * background the app / turn the screen off and the call continues.
 * START_NOT_STICKY: a killed call cannot legally restart its mic FGS.
 */
class LiveCallService : Service() {

    @Volatile private var liveCall: LiveCall? = null
    // BG-09: touched from listener threads.
    @Volatile private var muted = false
    @Volatile private var startedAtWallMs = 0L
    /** Most recent startId; stopSelf must use it (BG-03). */
    @Volatile private var latestStartId = 0
    /**
     * BG-09: bumped on every start/end. Listener callbacks capture
     * their call's generation and are ignored once it is stale, so a
     * previous call's posted onPhase(IDLE) cannot overwrite the new
     * call's state/notification.
     */
    @Volatile private var callGeneration = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var previousAudioMode = AudioManager.MODE_NORMAL
    /**
     * True only while WE have set MODE_IN_COMMUNICATION in
     * [requestAudioFocus] and not yet restored it. Abandon restores
     * [previousAudioMode] iff this is set — regardless of whether a
     * focus request exists (mode is set before the request is built,
     * so a throw there left focusRequest null and leaked the mode) —
     * and never stomps the mode when we never set it (e.g. the set
     * threw, or a GSM call owns the mode now).
     */
    @Volatile private var modeSetByUs = false
    private var noisyReceiver: BroadcastReceiver? = null
    /** Permanent focus loss awaiting re-request/delayed gain (M1). */
    @Volatile private var focusLostPermanently = false
    /** Any focus loss awaiting GAIN/re-request (pass-5 L5 transient). */
    @Volatile private var focusAwaitingGain = false
    /**
     * Pass-5 L5: focus/noisy events arriving during call setup (before
     * [liveCall] is assigned) used to be dropped by the isCurrentCall
     * gate — the call started unsuspended/unmuted. They are recorded
     * here and replayed once the call is started.
     */
    @Volatile private var pendingSetupSuspend = false
    @Volatile private var pendingSetupDuck = false
    @Volatile private var pendingSetupNoisy = false
    @Volatile private var focusRetryGeneration = -1
    @Volatile private var focusRetryScheduled = false
    /** Backoff index for [VoiceCommands.focusRetryDelayMs]; reset on
     *  GAIN / granted re-request / user tap / call end. */
    @Volatile private var focusRetryAttempt = 0
    @Volatile private var focusDucked = false
    /** Coalesces duplicate suspension notifications (one per episode). */
    @Volatile private var focusSuspendedNotified = false
    /**
     * Focus ping-pong guard: elapsed-realtime timestamps of suspend
     * episodes inside the last [RAPID_LOSS_WINDOW_MS]. Guarded by
     * itself (focus callbacks and handler runnables may differ).
     * Cleared after a stable GAIN is held, and at call end/start.
     */
    private val suspendEpisodeTimestampsMs = mutableListOf<Long>()
    /**
     * Invalidates a pending IGNORE_SELF recheck: bumped on GAIN,
     * granted re-request, a superseding SUSPEND/DUCK, and call end,
     * so a recheck armed before any of those can never suspend.
     */
    @Volatile private var focusLossSeq = 0
    @Volatile private var focusRecheckArmed = false
    @Volatile private var focusRecheckGeneration = -1
    @Volatile private var focusRecheckSeq = -1
    @Volatile private var focusRecheckPermanent = false
    /** Bounded re-arms while self audio is still active at recheck. */
    @Volatile private var focusRecheckRearms = 0
    @Volatile private var stableGainGeneration = -1
    @Volatile private var stableGainToken = 0
    @Volatile private var stableGainArmedToken = -1
    private val focusRetry = object : Runnable {
        override fun run() {
            val gen = focusRetryGeneration
            focusRetryScheduled = false
            focusRetryGeneration = -1
            if (gen >= 0 && isCurrentCall(gen) && focusAwaitingGain) {
                requestAudioFocusAgain(gen)
            }
        }
    }
    /**
     * Delayed recheck after an IGNORE_SELF loss (our own STT/TTS
     * stole focus), if no GAIN arrived since (seq unchanged):
     * - Telephony (GSM) up: a real call is hiding behind our audio —
     *   suspend once, never drop it (the old one-shot returned here
     *   and the call talked over the GSM call unsuspended).
     * - Self audio still active: re-arm, bounded
     *   ([MAX_FOCUS_RECHECK_REARMS] × [FOCUS_RECHECK_MS]); past the
     *   bound suspend once instead of dropping the loss forever.
     * - Self audio ended, no telephony: silently re-request focus
     *   first (permanent self-steal never GAINs back, so suspending
     *   here cycled suspend -> backoff -> grant -> self-steal ->
     *   suspend with a paused flash each time). Only a DELAYED/FAILED
     *   silent re-request suspends + notifies. A VoIP app holding
     *   focus is MODE_IN_COMMUNICATION, not telephony, so it lands
     *   here and its DELAYED/FAILED is what suspends us.
     */
    private val focusRecheck = object : Runnable {
        override fun run() {
            val gen = focusRecheckGeneration
            val seq = focusRecheckSeq
            val permanent = focusRecheckPermanent
            focusRecheckArmed = false
            focusRecheckGeneration = -1
            if (gen < 0 || gen != callGeneration || seq != focusLossSeq) return
            if (focusAwaitingGain) return
            val call = liveCall
            if (isTelephonyActive()) {
                suspendForFocusLoss(gen, permanent, setupWindow = call == null)
                return
            }
            if (call?.selfAudioActive == true) {
                if (focusRecheckRearms < MAX_FOCUS_RECHECK_REARMS) {
                    focusRecheckRearms++
                    focusRecheckGeneration = gen
                    focusRecheckSeq = seq
                    focusRecheckPermanent = permanent
                    focusRecheckArmed = true
                    mainHandler.postDelayed(this, FOCUS_RECHECK_MS)
                } else {
                    suspendForFocusLoss(gen, permanent, setupWindow = false)
                }
                return
            }
            if (call == null) {
                // Defensive: IGNORE_SELF needs self audio, so a call
                // existed at arm time; if it is gone without a
                // generation bump, keep the setup-window suspend.
                suspendForFocusLoss(gen, permanent, setupWindow = true)
                return
            }
            requestAudioFocusAgain(
                gen, silentRecheck = true, recheckPermanent = permanent,
            )
        }
    }
    /** GAIN held for [STABLE_GAIN_MS] with no new loss: ping-pong over. */
    private val stableGain = object : Runnable {
        override fun run() {
            if (stableGainGeneration == callGeneration &&
                stableGainArmedToken == stableGainToken &&
                !focusAwaitingGain
            ) {
                synchronized(suspendEpisodeTimestampsMs) {
                    suspendEpisodeTimestampsMs.clear()
                }
            }
            stableGainGeneration = -1
            stableGainArmedToken = -1
        }
    }
    /** Latest bridge status (activity/summary) for the call notification. */
    @Volatile private var callStatusText: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    /**
     * Periodic wake-lock renewal: transcript/phase callbacks renew the
     * timed lock, but a silent long call (or one long thinking turn) can
     * go past [WAKE_LOCK_TIMEOUT_MS] with neither, and the CPU would nap
     * mid-call. Renew on a timer at half the timeout while in call.
     */
    private val wakeRenewal = object : Runnable {
        override fun run() {
            if (liveCall == null) return
            acquireWakeLock()
            mainHandler.postDelayed(this, WAKE_LOCK_RENEW_MS)
        }
    }

    private fun startWakeLockRenewal() {
        mainHandler.removeCallbacks(wakeRenewal)
        mainHandler.postDelayed(wakeRenewal, WAKE_LOCK_RENEW_MS)
    }

    private fun stopWakeLockRenewal() {
        mainHandler.removeCallbacks(wakeRenewal)
    }

    /**
     * BG-10: overall call ceiling. A hung call must not hold the mic
     * FGS + partial WakeLock indefinitely; at the ceiling the call
     * ends with a notification instead of pinning the CPU forever.
     */
    @Volatile private var watchdogGeneration = -1
    private val callWatchdog = object : Runnable {
        override fun run() {
            if (watchdogGeneration == callGeneration && liveCall != null) {
                notifyCallFailed()
                endCall()
            }
        }
    }

    private fun startCallWatchdog(gen: Int) {
        watchdogGeneration = gen
        mainHandler.removeCallbacks(callWatchdog)
        mainHandler.postDelayed(callWatchdog, CALL_WATCHDOG_MS)
    }

    private fun stopCallWatchdog() {
        mainHandler.removeCallbacks(callWatchdog)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        activeInstance = this
        when (intent?.action) {
            // END / TOGGLE are only sent via startService or a notification
            // PendingIntent, never startForegroundService, so there is no
            // promotion contract — promoting a no-call service first would
            // flash a microphone FGS (and can be refused in background).
            ACTION_END -> endCall()
            ACTION_TOGGLE_MUTE -> {
                if (liveCall == null) endCall() else setMuted(!muted)
            }
            ACTION_TAP_TO_TALK -> {
                // No call: stop, or startService leaves a zombie service
                // that never promoted and never stops itself.
                val call = liveCall
                when {
                    call == null -> stopSelf(startId)
                    // Pass-4 M6: tap while muted unmutes ONLY — unmute
                    // already opens the mic; forwarding the tap too hit
                    // the LISTENING branch and stopped it at once.
                    muted -> {
                        setMuted(false)
                        // Muted AND suspended: also re-request focus
                        // (still no tapToTalk, so no LISTENING stop).
                        if (call.isFocusSuspended) {
                            requestAudioFocusAgain(callGeneration, userTap = true)
                        }
                    }
                    // Pass-4 M1: tap while focus-suspended re-requests
                    // focus first and resumes only on grant, never
                    // unfocused against the other app/GSM call.
                    call.isFocusSuspended ->
                        requestAudioFocusAgain(callGeneration, userTap = true)
                    // Pass-4 L10: thinking tap gets visible feedback
                    // instead of silently doing nothing.
                    _state.value.phase == LiveCallPhase.THINKING -> {
                        callStatusText = "Working — I will speak when it finishes. To stop, say: থামো"
                        Notifications.notifyForegroundSafe(
                            this, Notifications.ID_LIVE_CALL,
                            callNotification(),
                        )
                    }
                    else -> call.tapToTalk()
                }
            }
            ACTION_START, null -> startCall(startId)
            else -> {
                // P3-BG-06: unknown action. In a call, re-promote
                // (this start may have re-armed the FGS contract) and
                // keep the call; a non-primary result means the mic
                // FGS is gone, so end honestly like startCall does.
                // With no call, promote before stopping so a future
                // startForegroundService sender's contract is honoured
                // instead of stopping unpromoted.
                if (liveCall != null) {
                    if (promoteToForeground() != PromoteResult.PRIMARY) {
                        notifyCallFailed()
                        endCall()
                    }
                } else {
                    val promote = promoteToForeground()
                    if (promote != PromoteResult.FAILED) stopForegroundCompat()
                    stopSelf(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startCall(startId: Int) {
        if (liveCall != null) {
            // Refresh notification, keep the call. BG-01: check the
            // result — this start re-armed the FGS contract, and a
            // non-primary promotion means the mic FGS is gone.
            if (promoteToForeground() != PromoteResult.PRIMARY) {
                notifyCallFailed()
                endCall()
            }
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            // BG-01: a typeless promote falls back to the manifest
            // type (microphone) on API 34+ and throws for exactly the
            // missing permission. Promote with the dataSync fallback
            // type instead so the startForegroundService contract is
            // honoured, tell the user, then stop. stopSelf alone
            // would crash with ForegroundServiceDidNotStartInTime.
            startedAtWallMs = System.currentTimeMillis()
            val promote = promoteToForeground()
            notifyCallFailed(micPermissionMissing = true)
            resetStateIfCurrent()
            if (promote != PromoteResult.FAILED) stopForegroundCompat()
            stopSelf(startId)
            return
        }

        startedAtWallMs = System.currentTimeMillis()
        muted = false
        val promote = promoteToForeground()
        if (promote != PromoteResult.PRIMARY) {
            // Promotion refused (background start / mic prerequisite
            // lost): do not run a call with no mic FGS — the mic would
            // be denied once backgrounded and the process is killable
            // mid-call. A FALLBACK promotion honoured the FGS-start
            // contract (BG-01), so stopping now is clean.
            notifyCallFailed()
            resetStateIfCurrent()
            if (promote == PromoteResult.FALLBACK) stopForegroundCompat()
            stopSelf(startId)
            return
        }
        val gen = ++callGeneration
        // Clear BEFORE requesting focus/registering noisy (pass-5 L5):
        // events recorded during setup must survive until replay.
        callStatusText = null
        focusLostPermanently = false
        focusAwaitingGain = false
        pendingSetupSuspend = false
        pendingSetupDuck = false
        pendingSetupNoisy = false
        // Ping-pong tracking is per call: a previous call's suspend
        // episodes / backoff / pending recheck must not leak in.
        focusRetryAttempt = 0
        focusDucked = false
        focusSuspendedNotified = false
        synchronized(suspendEpisodeTimestampsMs) {
            suspendEpisodeTimestampsMs.clear()
        }
        cancelFocusRetry()
        cancelFocusRecheck()
        cancelStableGainTimer()
        try {
            acquireWakeLock()
            startWakeLockRenewal()
            // BG-19: a denied focus grant (e.g. GSM call in progress)
            // must fail honestly instead of fighting for mic/speaker.
            if (!requestAudioFocus(gen)) {
                notifyCallFailed()
                endCall()
                return
            }
            registerNoisyReceiver(gen)

            // Pass-4 L4: read the bridge providers PER TURN, not once
            // at call start — core wiring/replacing them mid-call used
            // to leave the whole call on the plain provider with
            // questionPending permanently false.
            val call = LiveCall(
                context = this,
                replyProvider = { text, progress ->
                    val provider = LiveCallBridge.replyProvider
                    if (provider != null) {
                        provider(text, progress)
                    } else {
                        "সহকারী এখনো তৈরি হয়নি — অ্যাপ খুলে আবার চেষ্টা করুন।"
                    }
                },
                listener = makeForwardingListener(gen),
                richReplyProvider = { text, progress ->
                    val rich = LiveCallBridge.richReplyProvider
                    if (rich != null) {
                        rich(text, progress)
                    } else {
                        val provider = LiveCallBridge.replyProvider
                        LiveCallReply(
                            if (provider != null) {
                                provider(text, progress)
                            } else {
                                "সহকারী এখনো তৈরি হয়নি — অ্যাপ খুলে আবার চেষ্টা করুন।"
                            },
                        )
                    }
                },
            )
            liveCall = call
            _state.value = LiveCallUiState(
                inCall = true, muted = false,
                phase = LiveCallPhase.IDLE, startedAtWallMs = startedAtWallMs
            )
            startCallWatchdog(gen)
            // Calling models in owner order (gemini-4-live first,
            // gemini-3.8-live fallback; Providers.liveCallChain).
            // With an own-key provider the Gemini Live transport runs;
            // without one (or on its failure) LiveCall falls back
            // honestly to tap-to-talk and says so on the panel.
            val models = LiveCallBridge.liveModelOrderProvider?.invoke()
                ?.takeIf { it.isNotEmpty() }
                ?: Providers.liveCallChain().map { it.model }
            val keyProvider = LiveCallBridge.liveKeyProvider
            if (keyProvider != null) {
                call.startWithTransport(
                    GeminiLiveClient(
                        context = this,
                        models = models,
                        keyProvider = keyProvider,
                        agentRunner = { request, userTranscript, progress ->
                            // Progress feeds the call notification/panel
                            // status via the client; discarding it left
                            // a long Live build showing "Working on it…".
                            // request is the model's paraphrase (task
                            // text); userTranscript — what the user
                            // actually said — rides alongside so
                            // browser intent is detected on it alone.
                            LiveCallBridge.liveAgentTaskProvider
                                ?.invoke(request, userTranscript, progress)
                                ?.text
                                ?: "Assistant is not ready yet."
                        },
                    ),
                )
            } else {
                call.startWithTransport(UnavailableGeminiLiveTransport(models))
            }
            replayPendingSetupEvents(gen)
        } catch (_: RuntimeException) {
            // BG-19: setup threw after promotion — tear down fully
            // instead of crashing with the mic FGS up or leaving a
            // promoted zombie holding WakeLock + audio mode.
            notifyCallFailed()
            endCall()
        }
    }

    /**
     * Pass-5 L5: apply focus/noisy events recorded during setup.
     * Runs after start (LiveCall.start resets suspension state, so
     * replaying before it would be wiped).
     */
    private fun replayPendingSetupEvents(gen: Int) {
        if (!isCurrentCall(gen)) return
        val call = liveCall ?: return
        if (pendingSetupNoisy) {
            pendingSetupNoisy = false
            call.interruptSpeakingForNoisyRoute()
            if (!muted) setMuted(true)
        }
        if (pendingSetupDuck && !pendingSetupSuspend) {
            pendingSetupDuck = false
            focusDucked = true
            call.setDucked(true)
        }
        if (pendingSetupSuspend) {
            pendingSetupSuspend = false
            pendingSetupDuck = false
            focusDucked = false
            call.suspendForAudioFocus()
            showFocusSuspendedStatus()
            // No synchronous steal-back: the loss already armed the
            // bounded backoff re-request (coalesced if still pending);
            // scheduling here only covers a retry that fired — and
            // no-opped — before liveCall was assigned.
            if (focusAwaitingGain) scheduleFocusRetry(gen)
        } else if (focusAwaitingGain && !call.isFocusSuspended) {
            // Loss delivered directly just before start, then wiped by
            // LiveCall.start's reset: re-suspend (pass-5 L5).
            call.suspendForAudioFocus()
            showFocusSuspendedStatus()
            scheduleFocusRetry(gen)
        }
    }

    /** Pass-5 M2: mirror suspension into UiState + notification. */
    private fun setFocusSuspendedUi(suspended: Boolean) {
        if (!suspended) focusSuspendedNotified = false
        if (_state.value.inCall &&
            _state.value.focusSuspended != suspended
        ) {
            _state.value = _state.value.copy(focusSuspended = suspended)
        }
        if (!suspended &&
            callStatusText?.startsWith("Live call paused for another call") == true
        ) {
            callStatusText = null
            if (_state.value.inCall) {
                _state.value = _state.value.copy(statusText = null)
            }
        }
        if (suspended && _state.value.inCall &&
            (_state.value.phase == LiveCallPhase.LISTENING ||
                _state.value.phase == LiveCallPhase.SPEAKING)
        ) {
            _state.value = _state.value.copy(phase = LiveCallPhase.IDLE)
        }
    }

    private fun notifyCallFailed(micPermissionMissing: Boolean = false) {
        Notifications.notifySafe(
            this, Notifications.ID_LIVE_CALL_ALERT,
            Notifications.agentDoneNotification(
                this, "live-call-permission", null,
                getString(R.string.call_failed),
                // Honest cause: promotion/focus refusals are not a
                // missing mic permission, and saying so sent the user
                // to Settings for a permission already granted.
                getString(
                    if (micPermissionMissing) {
                        R.string.mic_permission_needed
                    } else {
                        R.string.call_error_status
                    }
                )
            )
        )
    }

    private fun setMuted(value: Boolean) {
        if (liveCall == null) return
        muted = value
        liveCall?.setMuted(value)
        _state.value = _state.value.copy(muted = value)
        Notifications.notifyForegroundSafe(
            this, Notifications.ID_LIVE_CALL, callNotification()
        )
    }

    private fun endCall() {
        // BG-09: invalidate the ending call's callbacks first — its
        // posted onPhase(IDLE) must not overwrite a successor call.
        callGeneration++
        stopCallWatchdog()
        liveCall?.stop()
        liveCall?.release()
        liveCall = null
        callStatusText = null
        unregisterNoisyReceiver()
        abandonAudioFocus()
        stopWakeLockRenewal()
        releaseWakeLock()
        resetStateIfCurrent()
        stopForegroundCompat()
        // BG-03: stopSelf(latestStartId), never bare stopSelf() — a
        // START delivered after this end must survive the destroy.
        stopSelf(latestStartId)
    }

    override fun onDestroy() {
        callGeneration++
        stopCallWatchdog()
        liveCall?.release()
        liveCall = null
        callStatusText = null
        unregisterNoisyReceiver()
        abandonAudioFocus()
        stopWakeLockRenewal()
        releaseWakeLock()
        // BG-03: only reset shared state if still the current instance.
        resetStateIfCurrent()
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    /** BG-03: a dying instance must not overwrite a successor's state. */
    private fun resetStateIfCurrent() {
        if (activeInstance === this) {
            // Always a distinct terminal value (see lastEndedAtWallMs):
            // an equal-to-before reset is conflated by StateFlow and
            // the UI's optimistic callActive latch never clears.
            val endedAt = maxOf(
                System.currentTimeMillis(),
                _state.value.lastEndedAtWallMs + 1L,
            )
            _state.value = LiveCallUiState(
                inCall = false, lastEndedAtWallMs = endedAt,
            )
        }
    }

    private fun isCurrentCall(gen: Int): Boolean =
        gen == callGeneration && liveCall != null

    /**
     * Gemini Live callbacks arrive on WebSocket/IO threads, unlike
     * tap-to-talk's main-thread ones: serializing state/notification
     * updates on main prevents lost-update races between concurrent
     * _state.copy calls (phase vs status vs suspension).
     */
    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }


    /**
     * Transcript/phase events go to the UI listener and our own state.
     * BG-09: created per call capturing [gen]; callbacks from a
     * superseded call are dropped entirely.
     * BG-10: no per-callback WakeLock.acquire — the renewal timer
     * already guarantees the lock never lapses mid-call.
     */
    private fun makeForwardingListener(gen: Int) = object : LiveCallListener {
        override fun onTranscript(text: String, isFinal: Boolean) {
            if (!isCurrentCall(gen)) return
            LiveCallBridge.listener?.onTranscript(text, isFinal)
        }

        override fun onUserTurn(text: String) {
            if (!isCurrentCall(gen)) return
            LiveCallBridge.listener?.onUserTurn(text)
        }

        override fun onReply(text: String) {
            if (!isCurrentCall(gen)) return
            LiveCallBridge.listener?.onReply(text)
        }

        override fun onSpokenReply(summary: String) {
            if (!isCurrentCall(gen)) return
            LiveCallBridge.listener?.onSpokenReply(summary)
        }

        override fun onCallStatus(title: String, text: String) = runOnMain {
            if (!isCurrentCall(gen)) return@runOnMain
            // Bridge detail (working on X / spoken summary) beats the
            // generic phase label on the background call notification.
            // Pass-5 M2: but never overwrite the focus-suspended
            // notice while suspended (long build + GSM call case).
            if (VoiceCommands.shouldReplaceCallStatus(
                    focusSuspended = _state.value.focusSuspended,
                    incomingIsSuspensionNotice =
                        text == FOCUS_SUSPENDED_TEXT ||
                            text.startsWith("Live call paused for another call"),
                )
            ) {
                callStatusText = text.takeIf { it.isNotBlank() }
                if (_state.value.inCall) {
                    _state.value = _state.value.copy(statusText = callStatusText)
                }
            }
            if (_state.value.inCall) {
                Notifications.notifyForegroundSafe(
                    this@LiveCallService, Notifications.ID_LIVE_CALL,
                    callNotification()
                )
            }
            LiveCallBridge.listener?.onCallStatus(title, text)
        }

        override fun onEndCallRequested() {
            if (!isCurrentCall(gen)) return
            // কল শেষ করো by voice. Post: this can arrive inside a
            // recognizer callback, and endCall destroys the recognizer.
            // Re-check the generation when the post runs (BG-09).
            mainHandler.post { if (isCurrentCall(gen)) endCall() }
            LiveCallBridge.listener?.onEndCallRequested()
        }

        override fun onPhase(phase: LiveCallPhase) = runOnMain {
            if (!isCurrentCall(gen)) return@runOnMain
            _state.value = _state.value.copy(
                phase = if (_state.value.focusSuspended &&
                    (phase == LiveCallPhase.LISTENING ||
                        phase == LiveCallPhase.SPEAKING)
                ) LiveCallPhase.IDLE else phase,
            )
            // Backgroundে নোটিফিকেশনই কল স্ক্রিন: পর্যায় বদলালে তার
            // লেখাও বদলাক (আগে সবসময় "শুনছি" দেখাত)। inCall গার্ড:
            // কল শেষের IDLE যেন সরানো নোটিফিকেশন ফিরিয়ে না আনে।
            if (_state.value.inCall) {
                Notifications.notifyForegroundSafe(
                    this@LiveCallService, Notifications.ID_LIVE_CALL,
                    callNotification()
                )
            }
            LiveCallBridge.listener?.onPhase(phase)
        }

        override fun onError(messageBn: String) = runOnMain {
            if (!isCurrentCall(gen)) return@runOnMain
            // Panel + notification must show the problem too, not
            // only the transcript broadcast: a Live failure otherwise
            // left the panel claiming "Listening".
            if (_state.value.inCall) {
                callStatusText = messageBn
                _state.value = _state.value.copy(statusText = messageBn)
                Notifications.notifyForegroundSafe(
                    this@LiveCallService, Notifications.ID_LIVE_CALL,
                    callNotification()
                )
            }
            LiveCallBridge.listener?.onError(messageBn)
        }

        override fun onFocusSuspendedChanged(suspended: Boolean) = runOnMain {
            if (!isCurrentCall(gen)) return@runOnMain
            setFocusSuspendedUi(suspended)
            if (suspended) showFocusSuspendedStatus()
            if (_state.value.inCall) {
                Notifications.notifyForegroundSafe(
                    this@LiveCallService, Notifications.ID_LIVE_CALL,
                    callNotification()
                )
            }
            LiveCallBridge.listener?.onFocusSuspendedChanged(suspended)
        }

        override fun onLiveTransportChanged(active: Boolean) = runOnMain {
            if (!isCurrentCall(gen)) return@runOnMain
            if (_state.value.inCall &&
                _state.value.liveTransport != active
            ) {
                _state.value = _state.value.copy(liveTransport = active)
            }
            LiveCallBridge.listener?.onLiveTransportChanged(active)
        }
    }

    // -- foreground promotion + notification -------------------------------

    private fun callNotification() = Notifications.liveCallNotification(
        context = this,
        muted = muted,
        startedAtWallMs = if (startedAtWallMs > 0) startedAtWallMs
        else System.currentTimeMillis(),
        mutePendingIntent = servicePendingIntent(ACTION_TOGGLE_MUTE, 1301),
        endPendingIntent = servicePendingIntent(ACTION_END, 1302),
        talkPendingIntent = servicePendingIntent(ACTION_TAP_TO_TALK, 1303),
        phase = _state.value.phase,
        statusTextOverride = callStatusText
    )

    /** BG-01 promotion outcome; see [promoteToForeground]. */
    private enum class PromoteResult { PRIMARY, FALLBACK, FAILED }

    /**
     * Promote to foreground. PRIMARY = microphone (the working type).
     * FALLBACK = dataSync, then shortService (P3-BG-05, API 34+,
     * ~3 min, no permission) — neither needs a runtime prerequisite,
     * and both exist only to honour the startForegroundService
     * contract when microphone is refused: stopSelf() does NOT cancel
     * that debt, and an unpromoted stop can crash the process with
     * ForegroundServiceDidNotStartInTimeException (BG-01). A typeless
     * retry is useless on API 34+: it falls back to the manifest type
     * (microphone) and throws the same way. Callers must not run a
     * call on FALLBACK; they notify and stop. FAILED = every type was
     * refused (on API <29 no typed fallback exists); the contract is
     * then NOT honoured and the process can still be killed.
     *
     * Requires the manifest to declare
     * foregroundServiceType="microphone|dataSync|shortService" (the
     * FOREGROUND_SERVICE_DATA_SYNC permission is already declared);
     * until shortService is declared there, that attempt throws and
     * is reported as FAILED, exactly as before.
     */
    private fun promoteToForeground(): PromoteResult {
        Notifications.ensureFgsChannels(this)
        val primaryType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else 0
        if (tryPromote(primaryType)) return PromoteResult.PRIMARY
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return PromoteResult.FAILED
        }
        val fallback = tryPromote(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) ||
            (Build.VERSION.SDK_INT >= 34 &&
                tryPromote(ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE))
        return if (fallback) PromoteResult.FALLBACK else PromoteResult.FAILED
    }

    private fun tryPromote(type: Int): Boolean = try {
        ServiceCompat.startForeground(
            this, Notifications.ID_LIVE_CALL, callNotification(), type
        )
        true
    } catch (_: SecurityException) {
        // Mic prerequisite lost between check and promotion (revoked).
        false
    } catch (_: IllegalStateException) {
        // ForegroundServiceStartNotAllowedException (API 31+): the app
        // was backgrounded before promotion (while-in-use rule).
        false
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this, requestCode,
            Intent(this, LiveCallService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    // -- audio focus / mode / wake lock ------------------------------------

    /** BG-19: false when focus is denied; caller ends the call honestly. */
    private fun requestAudioFocus(gen: Int): Boolean {
        val manager = try {
            getSystemService(AudioManager::class.java)
        } catch (_: RuntimeException) {
            null
        } ?: return false
        audioManager = manager
        // Clear any stale request first: if building/requesting below
        // throws, abandonAudioFocus still restores the mode via
        // [audioManager] instead of leaking a dead request.
        focusRequest = null
        previousAudioMode = try {
            manager.mode
        } catch (_: RuntimeException) {
            AudioManager.MODE_NORMAL
        }
        modeSetByUs = false
        try {
            // Only when safe vs GSM: overwriting MODE_IN_CALL /
            // MODE_RINGTONE stomps a live/ringing telephony call.
            // Unsafe: leave the mode (and modeSetByUs) alone — the
            // focus request below is denied/delayed and the caller
            // ends/suspends honestly; abandon restores nothing.
            // Needs MODIFY_AUDIO_SETTINGS; harmless if absent.
            if (VoiceCommands.shouldSetCommunicationMode(previousAudioMode)) {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                modeSetByUs = true
            }
        } catch (_: RuntimeException) {
            // Routing stays default; call still works on speaker/earpiece.
            // modeSetByUs stays false: abandon must not restore a
            // mode we never set.
        }
        return try {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes)
                // Pass-4 M1: delayed gain lets a re-request during a GSM
                // call grant automatically when that call ends.
                .setAcceptsDelayedFocusGain(true)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener { change ->
                    // Pass-5 L5: setup window (gen current, liveCall not
                    // yet assigned) records instead of dropping.
                    if (gen != callGeneration) return@setOnAudioFocusChangeListener
                    when (change) {
                        AudioManager.AUDIOFOCUS_LOSS ->
                            handleFocusLoss(gen, permanent = true, canDuck = false)
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ->
                            handleFocusLoss(gen, permanent = false, canDuck = false)
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                            handleFocusLoss(gen, permanent = false, canDuck = true)
                        AudioManager.AUDIOFOCUS_GAIN -> handleFocusGain(gen)
                    }
                }
                .build()
            focusRequest = request
            manager.requestAudioFocus(request) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (_: RuntimeException) {
            // Denied/thrown initial grant: caller ends the call
            // honestly (BG-19) and abandonAudioFocus cleans up.
            false
        }
    }

    private fun isTelephonyActive(): Boolean {
        val mode = try {
            audioManager?.mode
        } catch (_: RuntimeException) {
            null
        }
        return mode != null && VoiceCommands.isTelephonyAudioMode(mode)
    }

    /** Suspend episodes inside the rapid-loss window (prunes old). */
    private fun rapidLossCycles(nowMs: Long): Int =
        synchronized(suspendEpisodeTimestampsMs) {
            suspendEpisodeTimestampsMs.removeAll {
                it < nowMs - RAPID_LOSS_WINDOW_MS
            }
            suspendEpisodeTimestampsMs.size
        }

    private fun recordSuspendEpisode(nowMs: Long) {
        synchronized(suspendEpisodeTimestampsMs) {
            suspendEpisodeTimestampsMs.removeAll {
                it < nowMs - RAPID_LOSS_WINDOW_MS
            }
            suspendEpisodeTimestampsMs.add(nowMs)
        }
    }

    /**
     * Focus-loss decision point. The old code suspended on every loss
     * and stole focus back synchronously (permanent) or on an
     * unbounded fixed 3s loop (transient), so our own STT/TTS taking
     * focus ping-ponged: loss -> suspend -> steal-back -> loss, with
     * duplicate losses re-notifying each time. Now
     * [VoiceCommands.focusLossAction] decides IGNORE_SELF (own audio
     * stole it), DUCK, or SUSPEND; a suspend re-requests only on the
     * bounded [VoiceCommands.focusRetryDelayMs] backoff.
     */
    private fun handleFocusLoss(gen: Int, permanent: Boolean, canDuck: Boolean) {
        if (gen != callGeneration) return
        // Any loss breaks a stable-GAIN hold.
        cancelStableGainTimer()
        val call = liveCall
        val setupWindow = call == null
        val action = VoiceCommands.focusLossAction(
            canDuck = canDuck,
            // Setup window: no self audio exists yet, so a loss there
            // is external by construction (pending replay suspends).
            selfAudioActive = call?.selfAudioActive ?: false,
            msSinceSelfAudioStart = call?.msSinceSelfAudioStart ?: Long.MAX_VALUE,
            telephonyActive = isTelephonyActive(),
            rapidLossCycles = rapidLossCycles(SystemClock.elapsedRealtime()),
        )
        // Duplicate loss while already suspended awaiting GAIN:
        // coalesce — no re-suspend, re-notify, or re-armed retry,
        // whatever the new decision would have been.
        val alreadySuspended = focusAwaitingGain &&
            (pendingSetupSuspend || call?.isFocusSuspended == true ||
                _state.value.focusSuspended)
        if (alreadySuspended) {
            if (permanent) focusLostPermanently = true
            return
        }
        when (action) {
            VoiceCommands.FocusLossAction.IGNORE_SELF -> {
                // Own STT/TTS stole focus: do NOT suspend, cancel,
                // notify, or re-request. Arm ONE delayed recheck in
                // case a real external loss is hiding behind ours.
                armFocusRecheck(gen, permanent)
            }
            VoiceCommands.FocusLossAction.DUCK -> {
                cancelFocusRecheck()
                if (focusDucked && (pendingSetupDuck || !setupWindow)) {
                    return
                }
                focusDucked = true
                if (setupWindow) {
                    pendingSetupDuck = true
                } else {
                    call?.setDucked(true)
                }
            }
            VoiceCommands.FocusLossAction.SUSPEND ->
                suspendForFocusLoss(gen, permanent, setupWindow)
        }
    }

    /** Suspend once for a real loss; re-request only via backoff. */
    private fun suspendForFocusLoss(gen: Int, permanent: Boolean, setupWindow: Boolean) {
        cancelFocusRecheck()
        focusAwaitingGain = true
        if (permanent) focusLostPermanently = true
        focusDucked = false
        pendingSetupDuck = false
        recordSuspendEpisode(SystemClock.elapsedRealtime())
        if (setupWindow) {
            pendingSetupSuspend = true
        } else {
            liveCall?.suspendForAudioFocus()
            showFocusSuspendedStatus()
        }
        // No synchronous steal-back and no fixed loop: the first
        // re-request waits out the backoff, so a transient loss the
        // system GAINs back itself never gets fought over.
        scheduleFocusRetry(gen)
    }

    /**
     * (Re)set MODE_IN_COMMUNICATION when focus is regained. The
     * initial request may have skipped it (GSM owned the mode, so
     * setting was unsafe) and only granted later via delayed gain,
     * or another app/system moved the mode while we were suspended
     * — resuming without re-setting left the call routed as normal
     * media (earpiece/speaker wrong, mic processing off). Only
     * when safe vs telephony and not already IN_COMMUNICATION
     * (already there = someone else may own it; don't claim it).
     * First claim records the CURRENT mode as previous, so abandon
     * restores that — never the stale GSM mode from request time.
     */
    private fun ensureCommunicationModeOnFocusGain() {
        val manager = audioManager ?: return
        try {
            val currentMode = manager.mode
            if (currentMode == AudioManager.MODE_IN_COMMUNICATION ||
                !VoiceCommands.shouldSetCommunicationMode(currentMode)
            ) {
                return
            }
            if (!modeSetByUs) previousAudioMode = currentMode
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            modeSetByUs = true
        } catch (_: RuntimeException) {
            // Routing stays default; abandon restores only what we set.
        }
    }

    private fun handleFocusGain(gen: Int) {
        if (gen != callGeneration) return
        ensureCommunicationModeOnFocusGain()
        focusLostPermanently = false
        focusAwaitingGain = false
        pendingSetupSuspend = false
        pendingSetupDuck = false
        focusDucked = false
        focusRetryAttempt = 0
        cancelFocusRetry()
        // Bumps focusLossSeq: an IGNORE_SELF recheck armed before
        // this GAIN can never suspend the regained call.
        cancelFocusRecheck()
        startStableGainTimer(gen)
        setFocusSuspendedUi(false)
        // H1: resume is a no-op re-speak-wise after a mere duck; it
        // only resumes a real suspension.
        liveCall?.setDucked(false)
        liveCall?.resumeAfterAudioFocus(
            resumeListening = !muted,
        )
    }

    private fun armFocusRecheck(gen: Int, permanent: Boolean) {
        if (focusRecheckArmed && focusRecheckGeneration == gen) {
            // One recheck only; a later permanent loss upgrades it
            // without pushing the deadline out.
            if (permanent) focusRecheckPermanent = true
            return
        }
        mainHandler.removeCallbacks(focusRecheck)
        focusRecheckGeneration = gen
        focusRecheckSeq = focusLossSeq
        focusRecheckPermanent = permanent
        focusRecheckRearms = 0
        focusRecheckArmed = true
        mainHandler.postDelayed(focusRecheck, FOCUS_RECHECK_MS)
    }

    private fun cancelFocusRecheck() {
        mainHandler.removeCallbacks(focusRecheck)
        focusRecheckArmed = false
        focusRecheckGeneration = -1
        focusRecheckRearms = 0
        // Invalidate any recheck already dequeued/running elsewhere.
        focusLossSeq++
    }

    private fun cancelFocusRetry() {
        mainHandler.removeCallbacks(focusRetry)
        focusRetryScheduled = false
        focusRetryGeneration = -1
    }

    /**
     * Schedule the next focus re-request on the bounded backoff
     * (4s, 15s, 30s, 60s, then cap). At the cap nothing is armed:
     * the call waits for a system GAIN or a user tap. Coalesced —
     * an already-pending retry for this call is left untouched and
     * does not consume another attempt.
     */
    private fun scheduleFocusRetry(gen: Int) {
        if (focusRetryScheduled && focusRetryGeneration == gen) return
        cancelFocusRetry()
        val delayMs = VoiceCommands.focusRetryDelayMs(focusRetryAttempt++)
            ?: return
        focusRetryGeneration = gen
        focusRetryScheduled = true
        mainHandler.postDelayed(focusRetry, delayMs)
    }

    private fun startStableGainTimer(gen: Int) {
        mainHandler.removeCallbacks(stableGain)
        stableGainToken++
        stableGainGeneration = gen
        stableGainArmedToken = stableGainToken
        mainHandler.postDelayed(stableGain, STABLE_GAIN_MS)
    }

    private fun cancelStableGainTimer() {
        mainHandler.removeCallbacks(stableGain)
        stableGainToken++
        stableGainGeneration = -1
        stableGainArmedToken = -1
    }

    /** Notification-visible suspension state (pass-4 M1), coalesced
     *  to one notification per suspension episode. */
    private fun showFocusSuspendedStatus() {
        setFocusSuspendedUi(true)
        callStatusText = FOCUS_SUSPENDED_TEXT
        if (_state.value.inCall && !focusSuspendedNotified) {
            focusSuspendedNotified = true
            Notifications.notifyForegroundSafe(
                this, Notifications.ID_LIVE_CALL, callNotification(),
            )
        }
    }

    /**
     * Pass-4 M1: re-request focus on backoff expiry / on tap while
     * suspended. Granted -> resume now. Delayed -> GAIN callback
     * resumes when the other call ends. Delayed/failed/thrown ->
     * next bounded backoff only; at the cap the call waits for GAIN
     * or a tap (LiveCall's suspension bound ends it honestly if
     * focus never returns). Never resumes unfocused. A user tap is
     * a fresh intent, so it resets the backoff attempt counter and
     * supersedes any pending retry.
     *
     * [silentRecheck]: the IGNORE_SELF recheck path, where the call
     * was never suspended. GRANTED clears the pending loss and
     * resumes — a no-op when not suspended (LiveCall only unducks),
     * so no recognizer restart and no paused flash; and it cannot
     * loop, since holding focus again sends us no new loss. Only
     * DELAYED/FAILED suspends + notifies (once, via
     * [suspendForFocusLoss], keeping coalescing + backoff).
     */
    private fun requestAudioFocusAgain(
        gen: Int,
        userTap: Boolean = false,
        silentRecheck: Boolean = false,
        recheckPermanent: Boolean = false,
    ) {
        if (!isCurrentCall(gen)) return
        if (userTap) {
            focusRetryAttempt = 0
            cancelFocusRetry()
        }
        val manager = audioManager
        val request = focusRequest
        val result = if (manager == null || request == null) {
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        } else {
            try {
                manager.requestAudioFocus(request)
            } catch (_: RuntimeException) {
                AudioManager.AUDIOFOCUS_REQUEST_FAILED
            }
        }
        when (result) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                ensureCommunicationModeOnFocusGain()
                focusLostPermanently = false
                focusAwaitingGain = false
                pendingSetupSuspend = false
                pendingSetupDuck = false
                focusDucked = false
                focusRetryAttempt = 0
                cancelFocusRetry()
                cancelFocusRecheck()
                startStableGainTimer(gen)
                setFocusSuspendedUi(false)
                liveCall?.setDucked(false)
                liveCall?.resumeAfterAudioFocus(resumeListening = !muted)
            }
            else -> {
                if (silentRecheck) {
                    // DELAYED/FAILED: a real external holder (e.g.
                    // VoIP) outlived our own audio — suspend +
                    // notify once, re-request on the bounded backoff.
                    suspendForFocusLoss(
                        gen, recheckPermanent, setupWindow = false,
                    )
                } else {
                    // DELAYED and FAILED alike: stay suspended, show
                    // the (coalesced) status once, next backoff only.
                    focusLostPermanently = true
                    focusAwaitingGain = true
                    showFocusSuspendedStatus()
                    scheduleFocusRetry(gen)
                }
            }
        }
    }

    private fun abandonAudioFocus() {
        // Clear the request FIRST and never early-return: the old
        // `audioManager ?: return` leaked the request, the timers,
        // and the audio mode whenever the manager was already null.
        val request = focusRequest
        focusRequest = null
        // Capture + clear up front: the restore below runs iff we
        // set the mode, even if focusRequest is null (mode is set
        // before the request is built) or the restore throws.
        val restoreMode = modeSetByUs
        modeSetByUs = false
        val manager = audioManager ?: if (request != null || restoreMode) {
            // We held (or tried to hold) focus and/or set the mode,
            // but the manager ref is gone: fetch one so the abandon
            // and mode restore below still happen instead of leaking
            // IN_COMMUNICATION.
            try {
                getSystemService(AudioManager::class.java)
            } catch (_: RuntimeException) {
                null
            }
        } else {
            // Nothing was ever held/set in this episode; restoring a
            // stale previous mode would stomp e.g. a GSM call.
            null
        }
        audioManager = null
        focusLostPermanently = false
        focusAwaitingGain = false
        pendingSetupSuspend = false
        pendingSetupDuck = false
        pendingSetupNoisy = false
        focusDucked = false
        focusSuspendedNotified = false
        focusRetryAttempt = 0
        synchronized(suspendEpisodeTimestampsMs) {
            suspendEpisodeTimestampsMs.clear()
        }
        cancelFocusRetry()
        // Bumps focusLossSeq: no armed recheck survives call end.
        cancelFocusRecheck()
        cancelStableGainTimer()
        try {
            if (manager != null && request != null) {
                manager.abandonAudioFocusRequest(request)
            }
        } catch (_: RuntimeException) {
            // Already abandoned / service died; mode restore below
            // must still run.
        }
        // Restore the mode iff WE set it AND it is still the mode
        // we set, even if abandoning above threw or there was no
        // request to abandon (mode was set before the initial
        // request was built). If a GSM call (MODE_IN_CALL /
        // RINGTONE) or anyone else owns the mode now, restoring
        // our stale previous value would stomp them — leave it.
        if (restoreMode && manager != null) {
            try {
                val currentMode = manager.mode
                if (VoiceCommands.shouldRestoreAudioMode(
                        modeSetByUs = true,
                        currentMode = currentMode,
                        previousMode = previousAudioMode,
                    )
                ) {
                    manager.mode = previousAudioMode
                }
            } catch (_: RuntimeException) {
                // See requestAudioFocus.
            }
        }
    }

    private fun acquireWakeLock() {
        try {
            val power = getSystemService(PowerManager::class.java) ?: return
            val lock = wakeLock ?: power.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "$packageName:live-call"
            ).apply { setReferenceCounted(false) }.also { wakeLock = it }
            // Generous cap for a call; released on hang-up either way.
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        } catch (_: SecurityException) {
            // WAKE_LOCK missing; FGS still keeps the process alive.
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: RuntimeException) {
            // Already released by timeout.
        }
    }

    // -- headset unplug -----------------------------------------------------

    private fun registerNoisyReceiver(gen: Int) {
        if (noisyReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                // Headset pulled: cut TTS at once (mute alone lets
                // speech finish on the speaker) AND mute the mic.
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY &&
                    gen == callGeneration
                ) {
                    if (liveCall == null) {
                        // Pass-5 L5: setup window — replay after start.
                        pendingSetupNoisy = true
                    } else {
                        liveCall?.interruptSpeakingForNoisyRoute()
                        if (!muted) setMuted(true)
                    }
                }
            }
        }
        noisyReceiver = receiver
        // Android 13+ requires an export flag for runtime receivers;
        // ContextCompat applies it on every API level. System broadcasts
        // are still delivered to NOT_EXPORTED receivers.
        ContextCompat.registerReceiver(
            this, receiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun unregisterNoisyReceiver() {
        noisyReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: IllegalArgumentException) {
                // Never registered (start failed partway).
            }
        }
        noisyReceiver = null
    }

    companion object {
        const val ACTION_START = "com.farid.websitebuilder.bg.CALL_START"
        const val ACTION_END = "com.farid.websitebuilder.bg.CALL_END"
        const val ACTION_TOGGLE_MUTE = "com.farid.websitebuilder.bg.CALL_TOGGLE_MUTE"
        const val ACTION_TAP_TO_TALK = "com.farid.websitebuilder.bg.CALL_TAP_TO_TALK"
        private const val WAKE_LOCK_TIMEOUT_MS = 60 * 60 * 1000L
        /** IGNORE_SELF recheck delay (see focusRecheck). */
        private const val FOCUS_RECHECK_MS = 3_000L
        /** Recheck re-arms while self audio stays active: 10 × 3s
         *  bound, then suspend once. */
        private const val MAX_FOCUS_RECHECK_REARMS = 10
        /** Window in which suspend episodes count as rapid cycles. */
        private const val RAPID_LOSS_WINDOW_MS = 10_000L
        /** GAIN held this long resets the rapid-cycle count. */
        private const val STABLE_GAIN_MS = 10_000L
        private const val FOCUS_SUSPENDED_TEXT =
            "Live call paused for another call — it will resume when that call ends."
        /** BG-10: generous call ceiling. */
        private const val CALL_WATCHDOG_MS = 6L * 60 * 60 * 1000

        /** BG-03: instance currently owning [_state]. */
        @Volatile
        private var activeInstance: LiveCallService? = null
        /** Half the timeout: renewal lands well before the lock lapses. */
        private const val WAKE_LOCK_RENEW_MS = WAKE_LOCK_TIMEOUT_MS / 2

        private val _state = MutableStateFlow(LiveCallUiState())
        val state: StateFlow<LiveCallUiState> = _state.asStateFlow()

        sealed interface StartResult {
            data object Started : StartResult
            data object MicPermissionMissing : StartResult
            data object BackgroundStartRefused : StartResult
        }

        /**
         * Start the call. Call from visible UI only, after RECORD_AUDIO is
         * granted (while-in-use rule, R5 §5/§6). Never throws.
         */
        fun start(context: Context): StartResult {
            if (ContextCompat.checkSelfPermission(
                    context, Manifest.permission.RECORD_AUDIO
                ) != PackageManager.PERMISSION_GRANTED
            ) return StartResult.MicPermissionMissing
            val intent = Intent(context, LiveCallService::class.java)
                .setAction(ACTION_START)
            return try {
                ContextCompat.startForegroundService(context, intent)
                StartResult.Started
            } catch (_: IllegalStateException) {
                // Includes ForegroundServiceStartNotAllowedException (API 31+).
                StartResult.BackgroundStartRefused
            } catch (_: SecurityException) {
                StartResult.BackgroundStartRefused
            }
        }

        /** End from visible UI. Notification hang-up uses its PendingIntent. */
        fun end(context: Context) = sendAction(context, ACTION_END)

        fun toggleMute(context: Context) = sendAction(context, ACTION_TOGGLE_MUTE)

        /**
         * Tap-to-talk toggle for the call screen: listening -> stop and
         * send the utterance, speaking -> interrupt and listen, idle /
         * error -> listen. No-op when no call is running. Unlike the
         * press-and-hold PTT mute toggle, stopping this way keeps the
         * final transcript (mute cancels the recognizer and drops it).
         */
        fun tapToTalk(context: Context) = sendAction(context, ACTION_TAP_TO_TALK)

        private fun sendAction(context: Context, action: String) {
            try {
                context.startService(
                    Intent(context, LiveCallService::class.java).setAction(action)
                )
            } catch (_: IllegalStateException) {
                if (action == ACTION_END) {
                    context.stopService(Intent(context, LiveCallService::class.java))
                }
            }
        }
    }
}
