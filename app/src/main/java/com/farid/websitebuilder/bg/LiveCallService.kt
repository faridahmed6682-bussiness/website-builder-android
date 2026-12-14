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
    private var focusRetryGeneration = -1
    private val focusRetry = object : Runnable {
        override fun run() {
            val gen = focusRetryGeneration
            if (gen >= 0 && isCurrentCall(gen) && focusAwaitingGain) {
                requestAudioFocusAgain(gen)
            }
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
                            requestAudioFocusAgain(callGeneration)
                        }
                    }
                    // Pass-4 M1: tap while focus-suspended re-requests
                    // focus first and resumes only on grant, never
                    // unfocused against the other app/GSM call.
                    call.isFocusSuspended ->
                        requestAudioFocusAgain(callGeneration)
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
                        agentRunner = { request, progress ->
                            // Progress feeds the call notification/panel
                            // status via the client; discarding it left
                            // a long Live build showing "Working on it…".
                            val rich = LiveCallBridge.richReplyProvider
                            if (rich != null) {
                                rich(request, progress).text
                            } else {
                                LiveCallBridge.replyProvider
                                    ?.invoke(request, progress)
                                    ?: "Assistant is not ready yet."
                            }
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
            call.setDucked(true)
        }
        if (pendingSetupSuspend) {
            pendingSetupSuspend = false
            pendingSetupDuck = false
            call.suspendForAudioFocus()
            showFocusSuspendedStatus()
            if (focusLostPermanently) requestAudioFocusAgain(gen)
        } else if (focusAwaitingGain && !call.isFocusSuspended) {
            // Loss delivered directly just before start, then wiped by
            // LiveCall.start's reset: re-suspend (pass-5 L5).
            call.suspendForAudioFocus()
            showFocusSuspendedStatus()
        }
    }

    /** Pass-5 M2: mirror suspension into UiState + notification. */
    private fun setFocusSuspendedUi(suspended: Boolean) {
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
        val manager = getSystemService(AudioManager::class.java) ?: return false
        audioManager = manager
        previousAudioMode = manager.mode
        try {
            // Needs MODIFY_AUDIO_SETTINGS in the manifest; harmless if absent.
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
        } catch (_: SecurityException) {
            // Routing stays default; call still works on speaker/earpiece.
        }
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
                val setupWindow = liveCall == null
                when (change) {
                    // Permanent loss: suspend AND re-request (delayed
                    // gain) instead of sitting deaf until the ceiling.
                    AudioManager.AUDIOFOCUS_LOSS -> {
                        focusLostPermanently = true
                        focusAwaitingGain = true
                        if (setupWindow) {
                            pendingSetupSuspend = true
                        } else {
                            liveCall?.suspendForAudioFocus()
                            showFocusSuspendedStatus()
                            requestAudioFocusAgain(gen)
                        }
                    }
                    // Transient loss: system usually sends GAIN itself,
                    // but pass-5 L5 also arms the bounded re-request —
                    // relying solely on GAIN left a lost GAIN deaf.
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        focusAwaitingGain = true
                        if (setupWindow) {
                            pendingSetupSuspend = true
                        } else {
                            liveCall?.suspendForAudioFocus()
                            showFocusSuspendedStatus()
                            focusRetryGeneration = gen
                            mainHandler.removeCallbacks(focusRetry)
                            mainHandler.postDelayed(focusRetry, FOCUS_RETRY_MS)
                        }
                    }
                    // Duckable loss (nav prompt): lower TTS, keep the
                    // call/mic up instead of suspending + re-speaking.
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                        if (setupWindow) {
                            pendingSetupDuck = true
                        } else {
                            liveCall?.setDucked(true)
                        }
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        focusLostPermanently = false
                        focusAwaitingGain = false
                        pendingSetupSuspend = false
                        pendingSetupDuck = false
                        mainHandler.removeCallbacks(focusRetry)
                        setFocusSuspendedUi(false)
                        // H1: resume is a no-op re-speak-wise after a
                        // mere duck; it only resumes a real suspension.
                        liveCall?.setDucked(false)
                        liveCall?.resumeAfterAudioFocus(
                            resumeListening = !muted,
                        )
                    }
                }
            }
            .build()
        focusRequest = request
        return manager.requestAudioFocus(request) ==
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    /** Notification-visible suspension state (pass-4 M1). */
    private fun showFocusSuspendedStatus() {
        setFocusSuspendedUi(true)
        callStatusText = FOCUS_SUSPENDED_TEXT
        if (_state.value.inCall) {
            Notifications.notifyForegroundSafe(
                this, Notifications.ID_LIVE_CALL, callNotification(),
            )
        }
    }

    /**
     * Pass-4 M1: re-request focus after permanent loss / on tap while
     * suspended. Granted -> resume now. Delayed -> GAIN callback
     * resumes when the other call ends. Failed -> bounded retry;
     * LiveCall's 30-minute suspension bound ends the call honestly
     * if focus never returns. Never resumes unfocused.
     */
    private fun requestAudioFocusAgain(gen: Int) {
        if (!isCurrentCall(gen)) return
        val manager = audioManager ?: return
        val request = focusRequest ?: return
        when (manager.requestAudioFocus(request)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                focusLostPermanently = false
                focusAwaitingGain = false
                mainHandler.removeCallbacks(focusRetry)
                setFocusSuspendedUi(false)
                liveCall?.setDucked(false)
                liveCall?.resumeAfterAudioFocus(resumeListening = !muted)
            }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                focusLostPermanently = true
                focusAwaitingGain = true
                showFocusSuspendedStatus()
                focusRetryGeneration = gen
                mainHandler.removeCallbacks(focusRetry)
                mainHandler.postDelayed(focusRetry, FOCUS_RETRY_MS)
            }
            else -> {
                focusLostPermanently = true
                focusAwaitingGain = true
                showFocusSuspendedStatus()
                focusRetryGeneration = gen
                mainHandler.removeCallbacks(focusRetry)
                mainHandler.postDelayed(focusRetry, FOCUS_RETRY_MS)
            }
        }
    }

    private fun abandonAudioFocus() {
        focusLostPermanently = false
        focusAwaitingGain = false
        pendingSetupSuspend = false
        pendingSetupDuck = false
        pendingSetupNoisy = false
        mainHandler.removeCallbacks(focusRetry)
        val manager = audioManager ?: return
        focusRequest?.let { manager.abandonAudioFocusRequest(it) }
        focusRequest = null
        try {
            manager.mode = previousAudioMode
        } catch (_: SecurityException) {
            // See requestAudioFocus.
        }
        audioManager = null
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
        private const val FOCUS_RETRY_MS = 3_000L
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
