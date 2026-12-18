package com.farid.websitebuilder.ui

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.ImageButton
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.farid.websitebuilder.R
import com.farid.websitebuilder.bg.LiveCallPhase
import com.farid.websitebuilder.bg.LiveCallService
import com.farid.websitebuilder.bg.LiveCallUiState
import com.farid.websitebuilder.bg.VoiceCommands
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * In-chat call panel (bottom sheet over the chat, never a full-screen
 * homepage takeover: the conversation stays visible above it) + call
 * button in the chat header.
 *
 * MainActivity needs only a two-line hook (in onCreate, after
 * setupBackPress() — back callbacks are LIFO, so the call screen's
 * minimize must register last, or MainActivity's back handler wins):
 *
 *     private var callPanel: CallPanel? = null
 *     callPanel = CallPanel.install(this) { startCall() }
 *
 * Everything else happens here:
 *  - Header shows only a 📞 icon (btnCallTop in activity_main.xml; the
 *    big pinned panel stays hidden); with no call running, a tap calls
 *    [onStartCall] (MainActivity.startCall — permission + session live
 *    there); during a call, a tap reopens the call screen.
 *  - The call screen opens by itself once [LiveCallService.state] is
 *    inCall; Minimize/Back shrinks it while the call continues, with
 *    the notification and 📞 icon as the way back. When the call ends
 *    the screen closes back to the icon; a new call reopens it.
 *  - Status (listening/thinking/speaking/muted), timer, transcript
 *    (ACTION_CALL_STATE broadcast), mute, speaker, tap-to-talk, end call.
 *  - The speaker turns on by itself at call start (the natural route
 *    for an assistant call; TTS is barely audible on the default
 *    MODE_IN_COMMUNICATION earpiece) and the prior route is restored
 *    at call end. The speaker button can change it at any time.
 *
 * No new permission is needed: MODIFY_AUDIO_SETTINGS for changing the
 * speaker route is already in the manifest. The call itself is run by
 * bg/LiveCallService (mic FGS + CallStyle notification) — this class
 * is only its face.
 */
class CallPanel private constructor(
    private val activity: AppCompatActivity,
    private val onStartCall: () -> Unit,
) {
    private val audioManager: AudioManager? =
        activity.getSystemService(AudioManager::class.java)

    private var headerButton: ImageButton? = null
    private lateinit var overlay: ScrollView
    private lateinit var ring: View
    private lateinit var avatarView: AvatarView
    private lateinit var nameText: TextView
    private lateinit var endButton: Button
    private lateinit var statusText: TextView
    private lateinit var timerText: TextView
    private lateinit var transcriptText: TextView
    private lateinit var tapButton: Button
    private lateinit var muteButton: Button
    private lateinit var muteLabel: TextView
    private lateinit var speakerButton: Button
    private lateinit var speakerLabel: TextView

    private var lastState = LiveCallUiState()
    /** startedAtWallMs of the call the user minimized; 0 = not minimized. */
    private var minimizedForStartedAt = 0L
    /** startedAtWallMs we already auto-enabled the speaker for. */
    private var speakerAutoForStartedAt = 0L
    /** We changed the audio route, so we restore it when the call ends. */
    private var speakerTouched = false
    /**
     * Route snapshot from before we first touched it (pass-2 M11):
     * communication-device id on API 31+ (-1 = none/default), and the
     * legacy speakerphone flag below that. Restored exactly at call end
     * instead of clearing to earpiece/default.
     */
    private var routeSnapshotTaken = false
    private var priorDeviceId = -1
    private var priorSpeakerphoneOn = false
    private var pulseAnimator: ValueAnimator? = null
    private var pulseBucket: String? = null
    /** Cached strip dot (pass-2 L7). */
    private var stripDot: View? = null
    private var stripDotLookedUp = false
    /** elapsedRealtime at call start, derived once (pass-2 L7): the
     *  timer then ignores wall-clock jumps. */
    private var elapsedBaseStartedAt = 0L
    private var elapsedBaseMs = 0L

    private val timerHandler = Handler(Looper.getMainLooper())
    private val timerTick = object : Runnable {
        override fun run() {
            if (!lastState.inCall) return
            timerText.text = formatElapsed(lastState.startedAtWallMs)
            timerHandler.postDelayed(this, 500L)
        }
    }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = minimize()
    }

    private val transcriptReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val line = intent
                ?.getStringExtra(MainActivity.EXTRA_TRANSCRIPT)
                ?.takeIf { it.isNotBlank() } ?: return
            transcriptText.text = line
            transcriptText.visibility = View.VISIBLE
            // Survive activity recreate mid-call (pass-2 M12): the
            // broadcast alone would lose the line on rotation.
            persistedTranscript = line
            persistedStartedAt = lastState.startedAtWallMs
        }
    }

    val isShowing: Boolean get() = ::overlay.isInitialized && overlay.visibility == View.VISIBLE

    /** Open the call screen (may open with no call running — status tells the truth). */
    fun show() {
        minimizedForStartedAt = 0L
        persistedMinimizedFor = 0L
        overlay.visibility = View.VISIBLE
        backCallback.isEnabled = true
        refreshAvatar()
        render(lastState)
    }

    /** Re-read avatar photo + assistant name (after either changes). */
    fun refreshAvatar() {
        if (!::avatarView.isInitialized) return
        val name = AvatarStore.assistantDisplayName(activity)
        avatarView.refresh(name)
        if (::nameText.isInitialized) nameText.text = name
    }

    /** Minimize: the call continues; the 📞 icon + notification remain. */
    fun minimize() {
        if (lastState.inCall) {
            minimizedForStartedAt = lastState.startedAtWallMs
            persistedMinimizedFor = minimizedForStartedAt
            persistedStartedAt = lastState.startedAtWallMs
        }
        hideOverlay()
    }

    private fun hideOverlay() {
        overlay.visibility = View.GONE
        backCallback.isEnabled = false
        stopPulse()
        timerHandler.removeCallbacks(timerTick)
    }

    // ------------------------------------------------------------------ setup

    private fun install() {
        installHeaderButton()
        overlay = buildOverlay()
        overlay.visibility = View.GONE
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        content.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ).apply {
                topMargin = dp(104)
                // Cap to the available screen height: in landscape
                // the sheet scrolls instead of pushing the
                // mute/speaker/end-call row off-screen.
                bottomMargin = dp(8)
            },
        )
        activity.onBackPressedDispatcher.addCallback(activity, backCallback)
        ContextCompat.registerReceiver(
            activity, transcriptReceiver,
            IntentFilter(MainActivity.ACTION_CALL_STATE),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Restore per-call panel state across activity recreate
        // (pass-2 M12): minimized choice, speaker auto-choice, route
        // snapshot and transcript are keyed by the call's start time.
        val current = LiveCallService.state.value
        // Pass-5 L3: a persisted transcript from a PREVIOUS call must
        // never show in a new one (recreated panel path).
        if (current.inCall && persistedStartedAt != current.startedAtWallMs) {
            persistedTranscript = null
        }
        if (current.inCall && persistedStartedAt == current.startedAtWallMs) {
            minimizedForStartedAt = persistedMinimizedFor
            speakerAutoForStartedAt = persistedSpeakerAutoFor
            speakerTouched = persistedSpeakerTouched
            routeSnapshotTaken = persistedRouteSnapshotTaken
            priorDeviceId = persistedPriorDeviceId
            priorSpeakerphoneOn = persistedPriorSpeakerphoneOn
            persistedTranscript?.let { line ->
                transcriptText.text = line
                transcriptText.visibility = View.VISIBLE
            }
        } else if (current.inCall && persistedSpeakerTouched) {
            // Pass-4 L3: new call running but persisted route is from
            // the PREVIOUS call. Restore it now, before onState's
            // auto-speaker snapshots the leftover speaker route as
            // "prior". If restore fails, adopt the snapshot as this
            // call's prior so call-end retries with the right route.
            speakerTouched = true
            routeSnapshotTaken = persistedRouteSnapshotTaken
            priorDeviceId = persistedPriorDeviceId
            priorSpeakerphoneOn = persistedPriorSpeakerphoneOn
            if (restoreRoute()) {
                speakerTouched = false
                routeSnapshotTaken = false
                persistedSpeakerTouched = false
                persistedRouteSnapshotTaken = false
                persistedPriorDeviceId = -1
                persistedPriorSpeakerphoneOn = false
            }
        } else if (!current.inCall) {
            // No call running: any persisted per-call state is stale
            // (pass-3 M5). The destroy-mid-call -> hang up from the
            // notification -> recreate path never hit onDestroy's or
            // onState's restore (no inCall->not-inCall transition was
            // ever observed), so the leftover speaker route stayed and
            // the NEXT call snapshotted it as the "prior" route.
            // Restore the persisted route now and clear everything.
            var routeRestored = true
            if (persistedSpeakerTouched) {
                speakerTouched = true
                routeSnapshotTaken = persistedRouteSnapshotTaken
                priorDeviceId = persistedPriorDeviceId
                priorSpeakerphoneOn = persistedPriorSpeakerphoneOn
                // Pass-4 L3: keep the snapshot until restore succeeds;
                // clearing regardless lost it permanently on failure.
                routeRestored = restoreRoute()
                if (routeRestored) {
                    speakerTouched = false
                    routeSnapshotTaken = false
                }
            }
            persistedStartedAt = 0L
            persistedMinimizedFor = 0L
            persistedSpeakerAutoFor = 0L
            persistedTranscript = null
            if (routeRestored) {
                persistedSpeakerTouched = false
                persistedRouteSnapshotTaken = false
                persistedPriorDeviceId = -1
                persistedPriorSpeakerphoneOn = false
            } else {
                persistRouteState()
            }
        }
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                // Resume timer/pulse paused in onStop (pass-2 M13).
                if (isShowing) render(lastState)
            }

            override fun onStop(owner: LifecycleOwner) {
                // Backgrounded (the normal background-call case): no
                // 500ms timer or infinite pulse burning CPU (M13).
                timerHandler.removeCallbacks(timerTick)
                stopPulse()
                pulseBucket = null
            }

            override fun onDestroy(owner: LifecycleOwner) {
                timerHandler.removeCallbacks(timerTick)
                stopPulse()
                runCatching { activity.unregisterReceiver(transcriptReceiver) }
                // Only restore the route when no call is running: if the
                // activity dies mid-call the service call continues in
                // background and its audio must not drop to earpiece
                // (pass-2 M12). The recreated panel restores at end.
                if (speakerTouched && !LiveCallService.state.value.inCall) {
                    // Pass-4 L3: clear only on success; on failure the
                    // persisted snapshot survives for the next panel.
                    if (restoreRoute()) {
                        speakerTouched = false
                        routeSnapshotTaken = false
                    }
                    persistRouteState()
                }
            }
        })
        activity.lifecycleScope.launch {
            // STARTED-only collection (pass-2 M13): a backgrounded panel
            // does not collect/render; state replays on return.
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                LiveCallService.state.collect { state -> onState(state) }
            }
        }
        onState(current)
    }

    /**
     * 📞 icon at the right of the header: if activity_main.xml has
     * btnCallTop it is used as-is (no second icon); otherwise one is
     * inserted just before tvStatus. No header means no button — never
     * a crash. The big pinned panel stays hidden; this icon is the
     * only entry point.
     */
    private fun installHeaderButton() {
        activity.findViewById<ImageButton>(R.id.btnCallTop)?.let { existing ->
            existing.contentDescription =
                activity.getString(R.string.call_start)
            existing.setOnClickListener {
                if (LiveCallService.state.value.inCall) show() else onStartCall()
            }
            headerButton = existing
            return
        }
        val status = activity.findViewById<TextView>(R.id.tvStatus) ?: return
        val header = status.parent as? LinearLayout ?: return
        val button = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_call)
            setColorFilter(color(R.color.text_primary))
            setPadding(0, 0, 0, 0)
            background = activity.getDrawable(
                android.R.drawable.list_selector_background,
            )
            contentDescription = activity.getString(R.string.call_start)
            setOnClickListener {
                if (LiveCallService.state.value.inCall) show() else onStartCall()
            }
        }
        header.addView(
            button, header.indexOfChild(status),
            LinearLayout.LayoutParams(dp(48), dp(48)),
        )
        headerButton = button
    }

    private fun buildOverlay(): ScrollView {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(8), dp(20), dp(20))
            // Rounded-top sheet: chat remains visible above the panel.
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(color(R.color.surface), color(R.color.primary_container)),
            ).apply {
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(),
                    dp(24).toFloat(), dp(24).toFloat(),
                    0f, 0f, 0f, 0f,
                )
            }
            elevation = dp(12).toFloat()
            // Keep taps from falling through to the chat below.
            isClickable = true
            isFocusable = true
        }
        // IME insets (pass-2 L7): an open keyboard must not squeeze
        // the call controls off the bottom.
        val baseBottomPadding = dp(20)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val imeBottom = insets
                .getInsets(WindowInsetsCompat.Type.ime()).bottom
            view.setPadding(
                dp(20), dp(8), dp(20), baseBottomPadding + imeBottom,
            )
            insets
        }

        // Top row: Minimize | Live call | (balancing spacer)
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(Button(activity).apply {
            text = "⌄  ${activity.getString(R.string.call_minimize)}"
            textSize = 13f
            minWidth = 0
            minimumWidth = 0
            setTextColor(color(R.color.text_secondary))
            background = activity.getDrawable(
                android.R.drawable.list_selector_background,
            )
            contentDescription = activity.getString(R.string.call_minimize)
            setOnClickListener { minimize() }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(48),
        ))
        topRow.addView(TextView(activity).apply {
            text = "Live call"
            textSize = 14f
            setTextColor(color(R.color.text_secondary))
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topRow.addView(View(activity), LinearLayout.LayoutParams(dp(96), dp(1)))
        root.addView(topRow, matchWrap())

        // Avatar + pulse ring (compact: this is an in-chat panel,
        // not a full-screen call takeover)
        val avatarFrame = FrameLayout(activity)
        ring = View(activity).apply {
            background = ringDrawable(color(R.color.tertiary))
            alpha = 0f
        }
        avatarFrame.addView(ring, FrameLayout.LayoutParams(dp(54), dp(54)).apply {
            gravity = Gravity.CENTER
        })
        // The real avatar (user-chosen photo or generated default)
        // and assistant name — this used to be a hardcoded initial glyph
        // on a gradient, ignoring avatar set/change entirely.
        avatarView = AvatarView.create(activity, sizeDp = 44f, showStatusDot = true).apply {
            contentDescription = activity.getString(R.string.call_assistant)
        }
        avatarFrame.addView(
            avatarView,
            FrameLayout.LayoutParams(dp(44), dp(44)).apply {
                gravity = Gravity.CENTER
            },
        )
        root.addView(avatarFrame, LinearLayout.LayoutParams(dp(56), dp(56)))

        nameText = TextView(activity).apply {
            text = AvatarStore.assistantDisplayName(activity)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(color(R.color.text_primary))
        }
        root.addView(nameText, matchWrap(topMargin = 6))

        statusText = TextView(activity).apply {
            text = activity.getString(R.string.call_connecting)
            textSize = 15f
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(color(R.color.text_secondary))
        }
        root.addView(statusText, matchWrap(topMargin = 6))

        timerText = TextView(activity).apply {
            text = "00:00"
            textSize = 15f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setTextColor(color(R.color.tertiary))
        }
        root.addView(timerText, matchWrap(topMargin = 4))

        transcriptText = TextView(activity).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.25f)
            setTextColor(color(R.color.text_secondary))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = rounded(color(R.color.surface_container), 16)
            visibility = View.GONE
        }
        root.addView(transcriptText, matchWrap(topMargin = 10))

        // Big tap-to-talk button
        tapButton = Button(activity).apply {
            textSize = 15f
            minWidth = 0
            minimumWidth = 0
            setTextColor(color(R.color.on_primary_container))
            background = rounded(color(R.color.primary_container), 28)
            setOnClickListener { onTapToTalk() }
        }
        root.addView(tapButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40),
        ).apply { topMargin = dp(8); bottomMargin = dp(8) })

        // Mute | Speaker | End call
        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val mute = controlColumn("🎤", activity.getString(R.string.call_mute)) {
            LiveCallService.toggleMute(activity)
        }
        muteButton = mute.first; muteLabel = mute.second
        val speaker = controlColumn("🔊", activity.getString(R.string.call_speaker)) {
            // Only mark touched when the route really changed (M11):
            // otherwise call-end would "restore" a route we never set.
            if (setSpeaker(!isSpeakerOn())) {
                speakerTouched = true
                persistRouteState()
            }
            render(lastState)
        }
        speakerButton = speaker.first; speakerLabel = speaker.second
        val end = controlColumn("📞", activity.getString(R.string.call_end)) {
            // Hide on inCall=false from the service, not optimistically
            // (pass-2 L7): if end fails, the overlay must not vanish
            // and then reappear as if the tap was undone.
            LiveCallService.end(activity)
        }
        endButton = end.first
        end.first.apply {
            rotation = 135f // handset-down pose
            background = oval(color(R.color.error))
            contentDescription = activity.getString(R.string.call_end)
        }
        controls.addView(mute.third, LinearLayout.LayoutParams(0, wrap(), 1f))
        controls.addView(speaker.third, LinearLayout.LayoutParams(0, wrap(), 1f))
        controls.addView(end.third, LinearLayout.LayoutParams(0, wrap(), 1f))
        root.addView(controls, matchWrap())
        // Scrollable sheet: capped by the install layout params
        // (top + bottom margins), so every row stays reachable
        // in landscape / with the keyboard up.
        return ScrollView(activity).apply {
            isFillViewport = false
            addView(
                root,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    /** Round button with a label below it. */
    private fun controlColumn(
        glyph: String,
        label: String,
        onClick: () -> Unit,
    ): Triple<Button, TextView, LinearLayout> {
        val button = Button(activity).apply {
            text = glyph
            textSize = 24f
            minWidth = 0
            minimumWidth = 0
            setPadding(0, 0, 0, 0)
            background = oval(color(R.color.surface_container_high))
            contentDescription = label
            setOnClickListener { onClick() }
        }
        val labelView = TextView(activity).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 1
            setTextColor(color(R.color.text_secondary))
        }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(button, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(labelView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) })
        }
        return Triple(button, labelView, column)
    }

    // ------------------------------------------------------------------ state

    private fun onState(state: LiveCallUiState) {
        val wasInCall = lastState.inCall
        val previousStartedAt = lastState.startedAtWallMs
        lastState = state
        // New call by startedAt (slice M), not only on a
        // false->true edge: a call that ends and a new one that
        // starts while the panel is backgrounded (STARTED-only
        // collection conflates the gap) or that replaces the old
        // call arrives as inCall=true with a different startedAt —
        // it must still get auto-speaker, a cleared transcript and
        // an un-minimized panel.
        if (callPanelIsNewCall(
                wasInCall, previousStartedAt,
                state.inCall, state.startedAtWallMs,
            )
        ) {
            if (minimizedForStartedAt != state.startedAtWallMs) {
                minimizedForStartedAt = 0L
                persistedMinimizedFor = 0L
            }
            // Pass-5 L3: capture "genuinely new call" BEFORE the
            // auto-speaker block overwrites persistedStartedAt — the
            // old order made the transcript-clear check always false
            // for a new call after panel recreate.
            val transcriptFromOtherCall =
                persistedStartedAt != state.startedAtWallMs
            // New call: speaker on by itself (once; then it is the user's).
            // Headset already routing the call: leave it alone (M11).
            if (speakerAutoForStartedAt != state.startedAtWallMs) {
                speakerAutoForStartedAt = state.startedAtWallMs
                persistedSpeakerAutoFor = speakerAutoForStartedAt
                persistedStartedAt = state.startedAtWallMs
                if (!isHeadsetRoute() && setSpeaker(true)) {
                    speakerTouched = true
                    persistRouteState()
                }
            }
            // Clear only for a genuinely new call, not a recreated
            // panel rejoining the same call (pass-2 M12).
            if (transcriptFromOtherCall || persistedTranscript == null) {
                transcriptText.text = ""
                transcriptText.visibility = View.GONE
                persistedTranscript = null
                persistedStartedAt = state.startedAtWallMs
            }
        }
        if (!state.inCall && wasInCall) {
            minimizedForStartedAt = 0L
            persistedMinimizedFor = 0L
            persistedTranscript = null
            persistedStartedAt = 0L
            persistedSpeakerAutoFor = 0L
            if (!speakerTouched) {
                // Snapshot without a route change is not a restore debt.
                routeSnapshotTaken = false
            } else if (restoreRoute()) {
                speakerTouched = false
                routeSnapshotTaken = false
            }
            // Pass-4 L3: failed restore keeps speakerTouched/snapshot
            // (persisted) so the next install retries instead of the
            // leftover speaker route becoming the next call's prior.
            persistRouteState()
            hideOverlay()
        }
        if (state.inCall &&
            minimizedForStartedAt != state.startedAtWallMs &&
            !isShowing
        ) {
            overlay.visibility = View.VISIBLE
            backCallback.isEnabled = true
        }
        render(state)
    }

    private fun render(state: LiveCallUiState) {
        headerButton?.apply {
            contentDescription = activity.getString(
                if (state.inCall) R.string.call_open_panel else R.string.call_start
            )
            setColorFilter(
                if (state.inCall) color(R.color.tertiary)
                else color(R.color.text_primary)
            )
        }
        tintStripDot(state)
        if (::avatarView.isInitialized) {
            avatarView.isWorking = state.inCall &&
                (state.phase == LiveCallPhase.THINKING ||
                    state.phase == LiveCallPhase.SPEAKING)
        }
        if (!isShowing) return

        statusText.text = when {
            !state.inCall -> activity.getString(R.string.call_idle_status)
            // Pass-5 M2: suspension explained on the panel at once,
            // not IDLE -> "Tap to talk" with no reason.
            // (Hardcoded like other panel lines; a strings.xml entry
            // is on the wiring list.)
            state.focusSuspended ->
                "Paused for another call — it will resume when that call ends"
            // Working detail / progress / error line from the service
            // (Live tool progress, connection failures): the panel
            // used to show a bare phase label and hide all of it.
            (state.phase == LiveCallPhase.THINKING ||
                state.phase == LiveCallPhase.ERROR) &&
                !state.statusText.isNullOrBlank() ->
                VoiceCommands.truncateGraphemeSafe(state.statusText, 90)
            state.muted && state.phase == LiveCallPhase.THINKING ->
                activity.getString(R.string.call_muted_status)
            state.phase == LiveCallPhase.SPEAKING ->
                activity.getString(R.string.call_speaking)
            state.phase == LiveCallPhase.THINKING ->
                activity.getString(R.string.agent_thinking)
            state.muted -> activity.getString(R.string.call_muted_status)
            state.phase == LiveCallPhase.LISTENING ->
                activity.getString(R.string.call_listening)
            state.phase == LiveCallPhase.ERROR ->
                activity.getString(R.string.call_error_status)
            else -> activity.getString(R.string.call_idle_status)
        }
        timerText.text = formatElapsed(state.startedAtWallMs)
        if (state.inCall) {
            timerHandler.removeCallbacks(timerTick)
            timerHandler.post(timerTick)
        }

        muteButton.text = if (state.muted) "🔇" else "🎤"
        muteButton.background = oval(
            color(
                if (state.muted) R.color.primary_container
                else R.color.surface_container_high
            )
        )
        muteLabel.text = activity.getString(
            if (state.muted) R.string.call_unmute else R.string.call_mute
        )
        muteButton.contentDescription = muteLabel.text

        val speakerOn = isSpeakerOn()
        speakerButton.text = if (speakerOn) "🔊" else "🔈"
        speakerButton.background = oval(
            color(
                if (speakerOn) R.color.primary_container
                else R.color.surface_container_high
            )
        )
        speakerButton.contentDescription = activity.getString(
            if (speakerOn) R.string.call_speaker_on else R.string.call_speaker_off
        )

        tapButton.text = when {
            // Pass-5 M2/M3: suspended/muted tap is a recovery action,
            // label it as such even while a turn is thinking.
            state.focusSuspended ->
                "🎤  Tap to resume"
            state.muted ->
                "🎤  ${activity.getString(R.string.call_unmute)}"
            state.phase == LiveCallPhase.THINKING ->
                "⏳  ${activity.getString(R.string.agent_thinking)}"
            // Live mode streams continuously: a tap interrupts
            // playback, it never stops-and-sends an utterance.
            state.liveTransport &&
                (state.phase == LiveCallPhase.LISTENING ||
                    state.phase == LiveCallPhase.SPEAKING) ->
                "🎤  ${activity.getString(R.string.call_tap_interrupt)}"
            state.phase == LiveCallPhase.LISTENING && !state.muted ->
                "■  ${activity.getString(R.string.call_tap_done)}"
            state.phase == LiveCallPhase.SPEAKING ->
                "🎤  ${activity.getString(R.string.call_tap_interrupt)}"
            else -> "🎤  ${activity.getString(R.string.call_tap_to_talk)}"
        }
        tapButton.alpha =
            if (state.phase == LiveCallPhase.THINKING &&
                !state.muted && !state.focusSuspended
            ) 0.55f else 1f

        // No call running (overlay opened standalone): mute/speaker/
        // end/tap-to-talk must not look tappable while doing nothing.
        val controlsEnabled = state.inCall
        tapButton.isEnabled = controlsEnabled
        muteButton.isEnabled = controlsEnabled
        speakerButton.isEnabled = controlsEnabled
        if (::endButton.isInitialized) endButton.isEnabled = controlsEnabled
        val controlAlpha = if (controlsEnabled) 1f else 0.45f
        muteButton.alpha = controlAlpha
        speakerButton.alpha = controlAlpha
        if (::endButton.isInitialized) endButton.alpha = controlAlpha
        if (!controlsEnabled) tapButton.alpha = 0.45f

        updatePulse(state)
    }

    private fun onTapToTalk() {
        val state = LiveCallService.state.value
        if (!state.inCall) return
        // Pass-5 M3: no THINKING early-return — it blocked muted and
        // focus-suspended recovery during a running turn (suspend only
        // demotes LISTENING/SPEAKING), leaving only the notification
        // tap. Muted unmutes only (pass-4 M6: unmute already opens
        // the mic; also sending tapToTalk stopped it at once);
        // everything else forwards to the service, which re-requests
        // focus when suspended and gives thinking feedback itself.
        when (VoiceCommands.tapAction(state.muted, state.focusSuspended)) {
            VoiceCommands.TapAction.UNMUTE_ONLY ->
                LiveCallService.toggleMute(activity)
            VoiceCommands.TapAction.FORWARD_TO_SERVICE ->
                LiveCallService.tapToTalk(activity)
        }
    }

    /** Tint the mini-bar status dot by phase. */
    private fun tintStripDot(state: LiveCallUiState) {
        if (!stripDotLookedUp) {
            stripDotLookedUp = true
            stripDot = activity.findViewById(R.id.viewCallDot)
        }
        val dot = stripDot ?: return
        val tint = when {
            !state.inCall -> R.color.text_hint
            state.focusSuspended -> R.color.warning
            state.muted -> R.color.warning
            state.phase == LiveCallPhase.LISTENING -> R.color.tertiary
            state.phase == LiveCallPhase.SPEAKING -> R.color.primary
            state.phase == LiveCallPhase.THINKING -> R.color.warning
            state.phase == LiveCallPhase.ERROR -> R.color.error
            else -> R.color.text_hint
        }
        (dot.background?.mutate() as? GradientDrawable)?.setColor(color(tint))
    }

    // ------------------------------------------------------------------ pulse

    private fun updatePulse(state: LiveCallUiState) {
        val bucket = when {
            !state.inCall || state.muted || state.focusSuspended -> null
            state.phase == LiveCallPhase.LISTENING -> "listening"
            state.phase == LiveCallPhase.SPEAKING -> "speaking"
            state.phase == LiveCallPhase.THINKING -> "thinking"
            else -> null
        }
        if (bucket == pulseBucket && (bucket == null || pulseAnimator != null)) {
            return
        }
        pulseBucket = bucket
        stopPulse()
        if (bucket == null) return
        val tint = when (bucket) {
            "listening" -> R.color.tertiary
            "speaking" -> R.color.primary
            else -> R.color.warning
        }
        ring.background = ringDrawable(color(tint))
        pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = when (bucket) {
                "speaking" -> 900L
                "listening" -> 1400L
                else -> 2000L
            }
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val scale = 1f + 0.16f * f
                ring.scaleX = scale
                ring.scaleY = scale
                ring.alpha = 0.55f * (1f - f)
            }
            start()
        }
    }

    private fun stopPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        if (::ring.isInitialized) {
            ring.alpha = 0f
            ring.scaleX = 1f
            ring.scaleY = 1f
        }
    }

    // ------------------------------------------------------------------ speaker

    private fun isSpeakerOn(): Boolean {
        val manager = audioManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            manager.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        } else {
            @Suppress("DEPRECATION")
            manager.isSpeakerphoneOn
        }
    }

    /** A Bluetooth/wired/USB headset is the current communication route. */
    private fun isHeadsetRoute(): Boolean {
        val manager = audioManager ?: return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            // Pass-4 L7: below API 31 this returned false always, so
            // older devices got forced speaker over a headset.
            @Suppress("DEPRECATION")
            if (manager.isBluetoothScoOn || manager.isWiredHeadsetOn) {
                return true
            }
            return manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .any { device ->
                    when (device.type) {
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                        AudioDeviceInfo.TYPE_WIRED_HEADSET,
                        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                        AudioDeviceInfo.TYPE_USB_HEADSET -> true
                        else -> false
                    }
                }
        }
        return when (manager.communicationDevice?.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID -> true
            else -> false
        }
    }

    /** Snapshot the pre-call route once, before first touching it (M11). */
    private fun snapshotRoute() {
        if (routeSnapshotTaken) return
        val manager = audioManager ?: return
        routeSnapshotTaken = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            priorDeviceId = manager.communicationDevice?.id ?: -1
        } else {
            @Suppress("DEPRECATION")
            priorSpeakerphoneOn = manager.isSpeakerphoneOn
        }
        persistRouteState()
    }

    private fun persistRouteState() {
        persistedSpeakerTouched = speakerTouched
        persistedRouteSnapshotTaken = routeSnapshotTaken
        persistedPriorDeviceId = priorDeviceId
        persistedPriorSpeakerphoneOn = priorSpeakerphoneOn
    }

    /** Restore exactly the snapshotted route (pass-2 M11). */
    private fun restoreRoute(): Boolean {
        val manager = audioManager ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val prior = manager.availableCommunicationDevices
                    .firstOrNull { it.id == priorDeviceId }
                if (prior != null) {
                    manager.setCommunicationDevice(prior)
                } else {
                    manager.clearCommunicationDevice()
                    true
                }
            } else {
                @Suppress("DEPRECATION")
                manager.isSpeakerphoneOn = priorSpeakerphoneOn
                true
            }
        } catch (_: SecurityException) {
            false
        }
    }

    /** True when the route really changed. Off = back to the prior route. */
    private fun setSpeaker(on: Boolean): Boolean {
        val manager = audioManager ?: return false
        snapshotRoute()
        if (!on) {
            // Prior route WAS the speaker: "off" must still turn it
            // off (clear to default), not restore the speaker.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val prior = manager.availableCommunicationDevices
                    .firstOrNull { it.id == priorDeviceId }
                if (prior?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                    return try {
                        manager.clearCommunicationDevice()
                        true
                    } catch (_: SecurityException) {
                        false
                    }
                }
            } else if (priorSpeakerphoneOn) {
                return try {
                    @Suppress("DEPRECATION")
                    manager.isSpeakerphoneOn = false
                    true
                } catch (_: SecurityException) {
                    false
                }
            }
            return restoreRoute()
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = manager.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?: return false
                manager.setCommunicationDevice(speaker)
            } else {
                @Suppress("DEPRECATION")
                manager.isSpeakerphoneOn = true
                true
            }
        } catch (_: SecurityException) {
            false // without MODIFY_AUDIO_SETTINGS the route stays default
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun formatElapsed(startedAtWallMs: Long): String {
        if (startedAtWallMs <= 0L) return "00:00"
        // Derive the monotonic start once from the wall start, then
        // tick on elapsedRealtime (pass-2 L7): wall-clock changes
        // mid-call no longer jump the timer.
        if (elapsedBaseStartedAt != startedAtWallMs) {
            elapsedBaseStartedAt = startedAtWallMs
            elapsedBaseMs = SystemClock.elapsedRealtime() -
                (System.currentTimeMillis() - startedAtWallMs)
                    .coerceAtLeast(0L)
        }
        val sec = ((SystemClock.elapsedRealtime() - elapsedBaseMs) / 1000)
            .coerceAtLeast(0L)
        return if (sec >= 3600) {
            String.format(
                Locale.US, "%d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60,
            )
        } else {
            String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60)
        }
    }

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private fun wrap(): Int = ViewGroup.LayoutParams.WRAP_CONTENT

    private fun matchWrap(topMargin: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { this.topMargin = dp(topMargin) }

    private fun color(resId: Int): Int = ContextCompat.getColor(activity, resId)

    /**
     * Fresh drawable per button (pass-4 L7): one cached instance
     * shared across mute/speaker/end meant bounds/state changes on
     * one button leaked into the others.
     */
    private fun oval(fill: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
        }

    private fun rounded(fill: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
        }

    private fun ringDrawable(stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x00000000)
            setStroke(dp(3), stroke)
        }

    companion object {
        // Per-call panel state that must survive activity recreate
        // mid-call (pass-2 M12), keyed by the call's startedAtWallMs.
        // Process-level only: a process death ends the call anyway.
        private var persistedStartedAt = 0L
        private var persistedMinimizedFor = 0L
        private var persistedSpeakerAutoFor = 0L
        private var persistedTranscript: String? = null
        private var persistedSpeakerTouched = false
        private var persistedRouteSnapshotTaken = false
        private var persistedPriorDeviceId = -1
        private var persistedPriorSpeakerphoneOn = false

        /**
         * Install the header call button + call screen. Call once in
         * MainActivity.onCreate after setupLiveCallPanel(); [onStartCall]
         * is MainActivity's own startCall() (permission/session included).
         */
        fun install(
            activity: AppCompatActivity,
            onStartCall: () -> Unit,
        ): CallPanel = CallPanel(activity, onStartCall).also { it.install() }
    }
}

/**
 * Whether the incoming state is a genuinely new call (slice M). Pure;
 * unit-tested. A call is new when it is running and either no
 * call was running before or its start time differs from the
 * previous call's — the panel can miss the ended state entirely
 * while backgrounded, so the false->true edge alone is not proof.
 */
internal fun callPanelIsNewCall(
    previousInCall: Boolean,
    previousStartedAtWallMs: Long,
    inCall: Boolean,
    startedAtWallMs: Long,
): Boolean = inCall &&
    (!previousInCall || startedAtWallMs != previousStartedAtWallMs)
