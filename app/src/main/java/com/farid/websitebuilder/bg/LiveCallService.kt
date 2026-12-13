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

    @Volatile
    var listener: LiveCallListener? = null
}

/** UI-observable live-call state (panel + notification stay in sync). */
data class LiveCallUiState(
    val inCall: Boolean = false,
    val muted: Boolean = false,
    val phase: LiveCallPhase = LiveCallPhase.IDLE,
    val startedAtWallMs: Long = 0L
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

    private var liveCall: LiveCall? = null
    private var muted = false
    private var startedAtWallMs = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var previousAudioMode = AudioManager.MODE_NORMAL
    private var noisyReceiver: BroadcastReceiver? = null
    /** Latest bridge status (activity/summary) for the call notification. */
    private var callStatusText: String? = null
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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
                if (call == null) stopSelf(startId) else call.tapToTalk()
            }
            ACTION_START, null -> startCall(startId)
            else -> if (liveCall == null) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startCall(startId: Int) {
        if (liveCall != null) {
            promoteToForeground() // refresh notification, keep the call
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            // [start] normally prevents this. Promote with no type so the
            // FGS-start contract is honoured, tell the user, stop.
            promoteToForeground(typeOverride = 0)
            Notifications.notifySafe(
                this, Notifications.doneId("live-call-permission"),
                Notifications.agentDoneNotification(
                    this, "live-call-permission", null,
                    getString(R.string.call_failed),
                    getString(R.string.mic_permission_needed)
                )
            )
            stopForegroundCompat()
            stopSelf(startId)
            return
        }

        startedAtWallMs = System.currentTimeMillis()
        muted = false
        if (!promoteToForeground()) {
            // Promotion refused (background start / mic prerequisite lost):
            // do not run a call with no FGS — the mic would be denied once
            // backgrounded and the process is killable mid-call.
            Notifications.notifySafe(
                this, Notifications.doneId("live-call-permission"),
                Notifications.agentDoneNotification(
                    this, "live-call-permission", null,
                    getString(R.string.call_failed),
                    getString(R.string.mic_permission_needed)
                )
            )
            _state.value = LiveCallUiState(inCall = false)
            stopSelf(startId)
            return
        }
        acquireWakeLock()
        startWakeLockRenewal()
        requestAudioFocus()
        registerNoisyReceiver()

        callStatusText = null
        val provider = LiveCallBridge.replyProvider
        val call = LiveCall(
            context = this,
            replyProvider = provider ?: { _, _ ->
                "সহকারী এখনো তৈরি হয়নি — অ্যাপ খুলে আবার চেষ্টা করুন।"
            },
            listener = forwardingListener
        )
        liveCall = call
        _state.value = LiveCallUiState(
            inCall = true, muted = false,
            phase = LiveCallPhase.LISTENING, startedAtWallMs = startedAtWallMs
        )
        // Realtime Gemini Live is a stub today; this falls back honestly
        // to the tap-to-talk loop (see LiveCall.startWithTransport).
        call.startWithTransport(UnavailableGeminiLiveTransport())
    }

    private fun setMuted(value: Boolean) {
        muted = value
        liveCall?.setMuted(value)
        _state.value = _state.value.copy(muted = value)
        Notifications.notifyForegroundSafe(
            this, Notifications.ID_LIVE_CALL, callNotification()
        )
    }

    private fun endCall() {
        liveCall?.stop()
        liveCall?.release()
        liveCall = null
        callStatusText = null
        unregisterNoisyReceiver()
        abandonAudioFocus()
        stopWakeLockRenewal()
        releaseWakeLock()
        _state.value = LiveCallUiState(inCall = false)
        stopForegroundCompat()
        stopSelf()
    }

    override fun onDestroy() {
        liveCall?.release()
        liveCall = null
        callStatusText = null
        unregisterNoisyReceiver()
        abandonAudioFocus()
        stopWakeLockRenewal()
        releaseWakeLock()
        _state.value = LiveCallUiState(inCall = false)
        super.onDestroy()
    }

    /** Transcript/phase events go to the UI listener and our own state. */
    private val forwardingListener = object : LiveCallListener {
        override fun onTranscript(text: String, isFinal: Boolean) {
            if (liveCall != null) acquireWakeLock() // renew; never after hang-up
            LiveCallBridge.listener?.onTranscript(text, isFinal)
        }

        override fun onUserTurn(text: String) {
            LiveCallBridge.listener?.onUserTurn(text)
        }

        override fun onReply(text: String) {
            LiveCallBridge.listener?.onReply(text)
        }

        override fun onSpokenReply(summary: String) {
            LiveCallBridge.listener?.onSpokenReply(summary)
        }

        override fun onCallStatus(title: String, text: String) {
            // Bridge detail (working on X / spoken summary) beats the
            // generic phase label on the background call notification.
            callStatusText = text.takeIf { it.isNotBlank() }
            if (liveCall != null && _state.value.inCall) {
                Notifications.notifyForegroundSafe(
                    this@LiveCallService, Notifications.ID_LIVE_CALL,
                    callNotification()
                )
            }
            LiveCallBridge.listener?.onCallStatus(title, text)
        }

        override fun onEndCallRequested() {
            // কল শেষ করো by voice. Post: this can arrive inside a
            // recognizer callback, and endCall destroys the recognizer.
            mainHandler.post { endCall() }
            LiveCallBridge.listener?.onEndCallRequested()
        }

        override fun onPhase(phase: LiveCallPhase) {
            if (liveCall != null) acquireWakeLock() // past the cap must not nap
            _state.value = _state.value.copy(phase = phase)
            // Backgroundে নোটিফিকেশনই কল স্ক্রিন: পর্যায় বদলালে তার
            // লেখাও বদলাক (আগে সবসময় "শুনছি" দেখাত)। inCall গার্ড:
            // কল শেষের IDLE যেন সরানো নোটিফিকেশন ফিরিয়ে না আনে।
            if (liveCall != null && _state.value.inCall) {
                Notifications.notifyForegroundSafe(
                    this@LiveCallService, Notifications.ID_LIVE_CALL,
                    callNotification()
                )
            }
            LiveCallBridge.listener?.onPhase(phase)
        }

        override fun onError(messageBn: String) {
            LiveCallBridge.listener?.onError(messageBn)
        }

        override fun onRms(rmsDb: Float) {
            LiveCallBridge.listener?.onRms(rmsDb)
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
        phase = _state.value.phase,
        statusTextOverride = callStatusText
    )

    /** False when Android refuses promotion; caller must stop, not crash. */
    private fun promoteToForeground(typeOverride: Int? = null): Boolean {
        Notifications.ensureChannels(this)
        val type = typeOverride ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else 0
        return try {
            ServiceCompat.startForeground(
                this, Notifications.ID_LIVE_CALL, callNotification(), type
            )
            true
        } catch (_: SecurityException) {
            // Mic prerequisite lost between check and promotion (revoked).
            // Retry typeless so we can stop cleanly instead of crashing.
            // On API 34+ a typeless startForeground falls back to the
            // manifest type (microphone), so the retry can throw the same
            // SecurityException — report failure; the caller stops.
            if (type == 0) {
                false
            } else {
                try {
                    ServiceCompat.startForeground(
                        this, Notifications.ID_LIVE_CALL, callNotification(), 0
                    )
                    true
                } catch (_: SecurityException) {
                    false
                } catch (_: IllegalStateException) {
                    false
                }
            }
        } catch (_: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (API 31+): the app
            // was backgrounded before promotion (while-in-use rule).
            false
        }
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

    private fun requestAudioFocus() {
        val manager = getSystemService(AudioManager::class.java) ?: return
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
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    // Incoming GSM call etc.: stop listening AND speaking
                    // (user-mute alone lets a reply finish, which would talk
                    // over the phone call), keep the call up.
                    AudioManager.AUDIOFOCUS_LOSS,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                        liveCall?.suspendForAudioFocus()
                    AudioManager.AUDIOFOCUS_GAIN ->
                        liveCall?.resumeAfterAudioFocus(resumeListening = !muted)
                }
            }
            .build()
        focusRequest = request
        manager.requestAudioFocus(request)
    }

    private fun abandonAudioFocus() {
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

    private fun registerNoisyReceiver() {
        if (noisyReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                // Headset pulled: mute rather than blasting the speaker.
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && !muted) {
                    setMuted(true)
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
