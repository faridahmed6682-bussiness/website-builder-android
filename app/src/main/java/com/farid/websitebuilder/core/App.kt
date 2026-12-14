package com.farid.websitebuilder.core

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.farid.websitebuilder.R
import com.farid.websitebuilder.bg.AgentCheckpoint
import com.farid.websitebuilder.bg.AgentEngineBridge
import com.farid.websitebuilder.bg.AgentJob
import com.farid.websitebuilder.bg.AgentTurnOutcome
import com.farid.websitebuilder.bg.AgentTurnRunner
import com.farid.websitebuilder.bg.AgentWorkService
import com.farid.websitebuilder.bg.LiveCallBridge
import com.farid.websitebuilder.bg.LiveCallListener
import com.farid.websitebuilder.bg.LiveCallReply
import com.farid.websitebuilder.bg.LiveCallPhase
import com.farid.websitebuilder.bg.LiveCallService
import com.farid.websitebuilder.bg.Notifications
import com.farid.websitebuilder.bg.PendingTurnStore
import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.ChatSync
import com.farid.websitebuilder.chat.ChatWorkspaceStore
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.chat.TurnRequest
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyStore
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import com.farid.websitebuilder.ui.MainActivity
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Application entry point. Creates the notification channels used by the
 * background agent work, job-finished alerts and the live voice call, and
 * wires the loose slices together (audit slice A6):
 *
 *  - [AgentEngineBridge.runner] -> a real [AgentEngine] turn. The service
 *    only carries ids ([AgentJob]); the user's text/mode arrive first via
 *    MainActivity's SEND_MESSAGE broadcast (and a synchronous
 *    [stashPendingTurn] call, because a broadcast can race the service
 *    start) and are consumed here by chat id.
 *  - [LiveCallBridge.replyProvider] -> the same engine path as a typed
 *    message, in the session the call was started from
 *    ([activeCallSessionId], set by MainActivity; LiveCallService drops
 *    the session_id extra, so it cannot carry it).
 *  - [LiveCallBridge.listener] -> CALL_STATE / AGENT_EVENT broadcasts the
 *    live-call panel and chat already listen for.
 *  - SEND_MESSAGE / CALL_CONTROL receiver: SEND_MESSAGE stashes the
 *    pending turn; CALL_CONTROL push-to-talk maps onto the service's
 *    mute toggle (the service has no PTT action of its own), guarded by
 *    its public state flow so press/release cannot invert the mic.
 *  - Engine construction + tool handlers (browser/delegate/web/
 *    question) and the KeyPool -> KeySource path live in [Wiring] (W1);
 *    this class only hands it the shared router/session store.
 *  - Engine events -> AGENT_EVENT / SESSIONS_CHANGED / PREVIEW_REFRESH
 *    broadcasts. Text deltas are buffered and sent once as the final
 *    assistant bubble: MainActivity appends one bubble per assistant
 *    event, so per-token broadcasts would shatter the reply.
 *
 * Notification channels are created ONLY by [Notifications.ensureChannels]
 * (bg/): this class used to also create them, with live_call at DEFAULT
 * importance while bg/ intended HIGH — whichever ran first locked the
 * importance in, so the call channel silently stayed DEFAULT. One creator,
 * one importance per channel.
 */
class App : Application() {

    private val sessionStore by lazy { SessionStore(this) }

    /** Per-chat workspace state (draft/checkpoint/activity/memory). */
    private val workspaceStore by lazy { ChatWorkspaceStore(this) }

    /** Per-chat Firestore sync; no-ops signed-out / unconfigured. */
    private val chatSync by lazy { ChatSync(this, sessionStore) }
    private val keyStore by lazy { KeyStore(this) }
    private val keyPool by lazy { KeyPool(this, keyStore) }

    /**
     * Own keys only, through KeyPool: usable keys snapshot per call
     * (newly added keys just work), lease/cooldown recording at the
     * HTTP call site. See [Wiring.router].
     */
    private val router: Router by lazy { Wiring.router(keyStore, keyPool) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Every step is guarded: a corrupt prefs/checkpoint value must
        // never crash Application.onCreate into a launch crash loop.
        runCatching { Notifications.ensureChannels(this) }
        runCatching { wireBridges() }
        runCatching { registerWiringReceiver() }
        runCatching { registerResumeIntentHandler() }
        runCatching { surfaceInterruptedCheckpoint() }
        // Per-chat restore, once per process before any turn can start:
        // stale `running` checkpoints/activity land as interrupted and
        // stale Session.isRunning resets. Small local files only.
        runCatching { workspaceStore.restoreOnLaunch(sessionStore) }
        // Cloud restore for an already-signed-in user (new device /
        // reinstall); signed-out this returns Unavailable at once.
        restoreCloudChats()
    }

    /**
     * Pulls this account's cloud chats into the local store, then
     * nudges the drawer. Called at process start and — via the
     * companion — from MainActivity's sign-in success path, so a fresh
     * sign-in (or sign-out -> different account) shows cloud chats
     * without waiting for a process restart. Safe signed-out: the
     * sync layer returns Unavailable immediately.
     */
    fun restoreCloudChats() {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { chatSync.restoreAll() }
            broadcastSessionsChanged()
        }
    }

    // ---------------------------------------------------------------- wiring

    private fun wireBridges() {
        AgentEngineBridge.runner = AgentTurnRunner { job, progress ->
            runAgentTurn(job, progress)
        }
        LiveCallBridge.replyProvider = { spoken, progress ->
            liveReply(spoken, progress)
        }
        LiveCallBridge.richReplyProvider = { spoken, progress ->
            liveReplyRich(spoken, progress)
        }
        LiveCallBridge.listener = object : LiveCallListener {
            override fun onTranscript(text: String, isFinal: Boolean) {
                // Call panel line only. Voice commands land here too and
                // must not become chat bubbles; agent turns mirror via
                // onUserTurn.
                broadcastCallState(transcript = text)
            }

            override fun onUserTurn(text: String) {
                if (text.isNotBlank()) {
                    broadcastAgentEvent(
                        sessionId = callSessionId(), type = "user", text = text,
                    )
                }
            }

            override fun onReply(text: String) {
                // Full reply (markdown included) to chat, once. What was
                // actually spoken is the summary in onSpokenReply.
                if (text.isNotBlank()) {
                    broadcastAgentEvent(
                        sessionId = callSessionId(), type = "assistant", text = text,
                    )
                }
            }

            override fun onSpokenReply(summary: String) {
                broadcastCallState(state = "speaking", transcript = summary)
            }

            override fun onPhase(phase: LiveCallPhase) {
                // IDLE also fires for "muted, waiting" and ERROR for
                // recoverable recognition trouble, so neither means the
                // call ended. LiveCallService.state is the in-call truth
                // (MainActivity collects it); phases only drive the label.
                val state = when (phase) {
                    LiveCallPhase.LISTENING -> "listening"
                    LiveCallPhase.THINKING -> "thinking"
                    LiveCallPhase.SPEAKING -> "speaking"
                    LiveCallPhase.IDLE, LiveCallPhase.ERROR -> return
                }
                broadcastCallState(state = state)
            }

            override fun onError(messageBn: String) {
                // Often non-fatal (no Bengali TTS, recognizer busy): show
                // the line, do not tear the panel down as "failed".
                broadcastCallState(transcript = messageBn)
            }
        }
    }

    private val wiringReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            when (intent.action) {
                MainActivity.ACTION_SEND_MESSAGE -> {
                    val sessionId = intent.getStringExtra(MainActivity.EXTRA_SESSION_ID)
                    val text = intent.getStringExtra(MainActivity.EXTRA_TEXT)
                    if (!sessionId.isNullOrBlank() && !text.isNullOrBlank()) {
                        stashPendingTurn(
                            sessionId, text,
                            intent.getStringExtra(MainActivity.EXTRA_MODE)
                                ?: MainActivity.MODE_CODER,
                            intent.getStringExtra(EXTRA_SEND_ID),
                        )
                    }
                }
                MainActivity.ACTION_CALL_CONTROL -> {
                    // Push-to-talk: press = mic on, release = mic off. The
                    // service only exposes a toggle, so flip it only when
                    // its state says the mic is not already where the
                    // button wants it. No call -> nothing to control.
                    val state = LiveCallService.state.value
                    if (!state.inCall) return
                    when (intent.getStringExtra(MainActivity.EXTRA_CONTROL)) {
                        "ptt_down" -> if (state.muted) LiveCallService.toggleMute(this@App)
                        "ptt_up" -> if (!state.muted) LiveCallService.toggleMute(this@App)
                    }
                }
            }
        }
    }

    private fun registerWiringReceiver() {
        val filter = IntentFilter().apply {
            addAction(MainActivity.ACTION_SEND_MESSAGE)
            addAction(MainActivity.ACTION_CALL_CONTROL)
        }
        // Custom actions: RECEIVER_NOT_EXPORTED is mandatory on Android 13+.
        // Senders scope their broadcasts to our package, so delivery works.
        ContextCompat.registerReceiver(
            this, wiringReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    // ------------------------------------------------- resume after death

    /** Resume taps already handled this process, by job id. */
    private val handledResumeJobs = ConcurrentHashMap.newKeySet<String>()
    /** FGS-refused resume attempts per job, with the tap's start time. */
    private val resumeAttempts = ConcurrentHashMap<String, Pair<Int, Long>>()

    /**
     * Handle the resume notification's `bg_resume_job` extra. MainActivity
     * only selects the chat for `bg_chat_id` and ignores the resume flag,
     * so the tap used to open the app and do nothing. Lifecycle callbacks
     * see the launch intent on cold start (created/started) and on warm
     * re-delivery (resumed after onNewIntent) without touching ui/.
     * The activity is foreground here, which is what legally lets
     * AgentWorkService start its dataSync FGS again.
     */
    private fun registerResumeIntentHandler() {
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) =
                runCatching { handleResumeIntent(activity) }.getOrDefault(Unit)
            override fun onActivityStarted(activity: Activity) =
                runCatching { handleResumeIntent(activity) }.getOrDefault(Unit)
            override fun onActivityResumed(activity: Activity) =
                runCatching { handleResumeIntent(activity) }.getOrDefault(Unit)
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun handleResumeIntent(activity: Activity) {
        val intent = activity.intent ?: return
        if (!intent.getBooleanExtra(Notifications.EXTRA_RESUME_JOB, false)) return
        // Flag is consumed only on success / terminal surface below: at
        // onActivityCreated the FGS start can still be refused, and
        // started/resumed must be able to retry the same tap. The handled
        // set stops created+started+resumed triple-firing meanwhile.
        val checkpoint = AgentCheckpoint.load(this) ?: return
        // Waiting on an answer is not resumable work; the chat (already
        // selected via bg_chat_id) is where the user replies. Consume
        // the flag so every later resume does not re-check (and a later
        // state change cannot trigger a surprise resume).
        if (checkpoint.state == AgentCheckpoint.STATE_NEEDS_INPUT) {
            intent.removeExtra(Notifications.EXTRA_RESUME_JOB)
            return
        }
        val jobId = intent.getStringExtra(Notifications.EXTRA_JOB_ID)
            ?.takeIf { it.isNotBlank() } ?: checkpoint.jobId
        if (jobId != checkpoint.jobId) return // stale prompt for an old job
        if (AgentWorkService.state.value.running) return // already running
        if (!handledResumeJobs.add(jobId)) return
        val chatId = checkpoint.chatId?.takeIf { it.isNotBlank() }
        val stored = chatId?.let { PendingTurnStore.load(this, it) }
        if (chatId == null || stored == null) {
            // Surface it instead of silently doing nothing: the job is
            // interrupted and its text is gone (pre-fix checkpoint or
            // over-cap prompt), so the user must re-send.
            handledResumeJobs.remove(jobId)
            intent.removeExtra(Notifications.EXTRA_RESUME_JOB)
            AgentCheckpoint.clear(this)
            val message = "আগের কাজটি মাঝপথে থেমে গেছে — বার্তাটি আবার পাঠান।"
            chatId?.let {
                broadcastAgentEvent(it, type = "error", text = message)
                broadcastAgentEvent(it, type = "done")
            }
            Notifications.notifySafe(
                this, Notifications.doneId(jobId),
                Notifications.agentDoneNotification(
                    this, jobId, chatId,
                    getString(R.string.notif_agent_failed_title), message,
                ),
            )
            return
        }
        // Re-stash in memory too; the runner falls back to the persisted
        // copy either way, and clear-on-Done uses the same text.
        stashPendingTurn(chatId, stored.text, stored.mode)
        broadcastAgentEvent(chatId, type = "status", text = "আগের কাজ আবার শুরু হচ্ছে…")
        val started = AgentWorkService.start(
            this, AgentJob(jobId, chatId, checkpoint.label),
        )
        if (started) {
            intent.removeExtra(Notifications.EXTRA_RESUME_JOB)
            resumeAttempts.remove(jobId)
        } else {
            // FGS refused: keep checkpoint + persisted turn (and the flag,
            // so started/resumed can retry this same tap). Only surface
            // the failure once created+started+resumed have all refused,
            // instead of erroring and then succeeding a beat later.
            handledResumeJobs.remove(jobId)
            // Attempts count per tap, not per process: a stale counter
            // from an earlier tap (only 2 callbacks fired) must not
            // prime the next tap to give up early.
            val now = System.currentTimeMillis()
            val previous = resumeAttempts[jobId]
            val attempts = if (previous == null || now - previous.second > 10_000L) {
                1
            } else {
                previous.first + 1
            }
            resumeAttempts[jobId] = attempts to now
            if (attempts >= 3) {
                resumeAttempts.remove(jobId)
                intent.removeExtra(Notifications.EXTRA_RESUME_JOB)
                broadcastAgentEvent(
                    chatId, type = "error",
                    text = "কাজ আবার শুরু করা যায়নি — অ্যাপ খোলা রেখে আবার চেষ্টা করুন।",
                )
                broadcastAgentEvent(chatId, type = "done")
            }
        }
    }

    /**
     * A checkpoint still saying `running` at process start means the
     * process that owned the turn died mid-work. Surface it as
     * interrupted with a resume prompt (same notification id the boot
     * worker uses, so they replace rather than stack) instead of leaving
     * the user with a chat that silently never finishes. Only the
     * running -> interrupted transition notifies; an already-interrupted
     * checkpoint was surfaced when it happened.
     */
    private fun surfaceInterruptedCheckpoint() {
        val checkpoint = AgentCheckpoint.load(this) ?: return
        if (checkpoint.state != AgentCheckpoint.STATE_RUNNING) return
        AgentCheckpoint.save(
            this,
            AgentJob(checkpoint.jobId, checkpoint.chatId, checkpoint.label),
            AgentCheckpoint.STATE_INTERRUPTED,
        )
        Notifications.notifySafe(
            this, Notifications.doneId(checkpoint.jobId),
            Notifications.resumeNotification(this, checkpoint.jobId, checkpoint.chatId),
        )
    }

    // ------------------------------------------------------------- agent turn

    private suspend fun runAgentTurn(
        job: AgentJob,
        progress: (String) -> Unit,
    ): AgentTurnOutcome {
        val sessionId = job.chatId?.takeIf { it.isNotBlank() }
        // Memory stash first; after process death it is empty and the
        // persisted text+mode (PendingTurnStore, written at send time)
        // is what makes resume-after-death actually resume.
        val pending = sessionId?.let { id ->
            pendingTurns.poll(id)
                ?: PendingTurnStore.load(this, id)?.let { PendingTurn(it.text, it.mode) }
        }
        if (sessionId == null || pending == null) {
            // No persisted turn either (pre-fix checkpoint, over-cap text,
            // or user stopped it): fail honestly, invent nothing.
            val message = "বার্তাটি পাওয়া যায়নি — চ্যাট খুলে আবার পাঠান।"
            sessionId?.let {
                broadcastAgentEvent(it, type = "error", text = message)
                broadcastAgentEvent(it, type = "done")
            }
            return AgentTurnOutcome.Failed(message)
        }

        val mode = agentModeOf(pending.mode)
        // Keep the live-call mode in step with the typed mode even if
        // the mode buttons have not written it yet.
        runCatching { Prefs.get(this).agentMode = mode }
        progress(job.label)
        val result = try {
            newEngine(sessionId, mode).runTurn(
                TurnRequest(
                    sessionId = sessionId,
                    userText = pending.text,
                    history = sessionStore.messages(sessionId).takeLast(40),
                    mode = mode,
                    systemPrompt = systemPromptFor(pending.mode),
                    persist = true,
                ),
            ) { event -> onEngineEvent(sessionId, event, progress) }
        } catch (e: CancellationException) {
            // Timeout-cancel keeps the persisted turn; allow its resume
            // tap to re-run it (user-stop clears the turn in the service).
            handledResumeJobs.remove(job.jobId)
            broadcastAgentEvent(sessionId, type = "status", text = "থামানো হয়েছে")
            broadcastAgentEvent(sessionId, type = "done")
            // Partial turn is persisted locally; sync it too.
            runCatching { chatSync.markDirty(sessionId) }
            broadcastSessionsChanged()
            throw e
        }

        // Turn persisted into SessionStore: schedule this chat's
        // debounced Firestore sync (no-op signed-out).
        runCatching { chatSync.markDirty(sessionId) }
        broadcastSessionsChanged()
        handledResumeJobs.remove(job.jobId)
        val question = result.pendingQuestion
        return when {
            question != null -> {
                broadcastAgentEvent(
                    sessionId, type = "assistant", text = question,
                    options = result.pendingOptions,
                    trainsOnPrompts = result.trainsOnPrompts,
                )
                broadcastAgentEvent(sessionId, type = "done")
                AgentTurnOutcome.NeedsInput(question)
            }
            result.finishReason == "error" -> {
                val message = result.text.ifBlank {
                    "কাজটি হয়নি — আবার চেষ্টা করুন।"
                }
                broadcastAgentEvent(
                    sessionId, type = "error", text = message,
                    trainsOnPrompts = result.trainsOnPrompts,
                )
                broadcastAgentEvent(sessionId, type = "done")
                AgentTurnOutcome.Failed(message.take(300))
            }
            else -> {
                // Done: the persisted turn has served its purpose. Failed
                // and NeedsInput keep theirs (resume tap / next answer).
                PendingTurnStore.clearIfMatches(this, sessionId, pending.text)
                // Blank text still broadcasts when the training-lane
                // label must show (chip-only bubble in MainActivity).
                if (result.text.isNotBlank() || result.trainsOnPrompts) {
                    broadcastAgentEvent(
                        sessionId, type = "assistant", text = result.text,
                        trainsOnPrompts = result.trainsOnPrompts,
                    )
                }
                broadcastAgentEvent(sessionId, type = "done")
                if (result.toolCalls.isNotEmpty()) broadcastPreviewRefresh()
                AgentTurnOutcome.Done(
                    result.text.trim().take(200)
                        .ifBlank { getString(R.string.agent_done) },
                )
            }
        }
    }

    private fun onEngineEvent(
        sessionId: String,
        event: AgentEvent,
        progress: (String) -> Unit,
    ) {
        when (event.type) {
            AgentEvent.Type.TURN_STARTED ->
                broadcastAgentEvent(
                    sessionId, type = "status",
                    text = getString(R.string.agent_working),
                )
            AgentEvent.Type.STATUS -> {
                if (event.text.isNotBlank()) {
                    progress(event.text)
                    broadcastAgentEvent(sessionId, type = "status", text = event.text)
                }
            }
            AgentEvent.Type.TOOL_STARTED, AgentEvent.Type.TOOL_FINISHED -> {
                val call = event.toolCall
                val title = event.text.ifBlank { call?.name ?: "কাজ চলছে…" }
                progress(title)
                broadcastAgentEvent(
                    sessionId, type = "tool", text = title, title = title,
                    stepId = call?.id,
                    status = when {
                        event.type == AgentEvent.Type.TOOL_STARTED -> "running"
                        call?.status == ToolCallStatus.FAILED -> "failed"
                        else -> "done"
                    },
                )
            }
            AgentEvent.Type.PREVIEW_READY -> broadcastPreviewRefresh()
            // TEXT_DELTA is buffered into the final bubble (see class doc);
            // QUESTION/ERROR/TURN_DONE are reported once from TurnResult.
            else -> Unit
        }
    }

    // -------------------------------------------------------------- live call

    private suspend fun liveReply(
        spoken: String,
        progress: (String) -> Unit = {},
    ): String = liveReplyRich(spoken, progress).text

    /** Rich live reply: pending question + options reach the bridge. */
    private suspend fun liveReplyRich(
        spoken: String,
        progress: (String) -> Unit = {},
    ): LiveCallReply {
        val sessionId = callSessionId()
        val mode = Prefs.get(this).agentMode
        val result = newEngine(sessionId, mode, spoken = true).runTurn(
            TurnRequest(
                sessionId = sessionId,
                userText = spoken,
                history = sessionStore.messages(sessionId).takeLast(40),
                mode = mode,
                // Same honest capability notes as a typed turn (image
                // mode must say so on voice turns too).
                systemPrompt = systemPromptFor(mode),
                persist = true,
            ),
        ) { event ->
            // Progress feeds the bridge, so "কী হচ্ছে" by voice can say
            // what the agent is actually doing right now.
            if (event.text.isNotBlank() &&
                (event.type == AgentEvent.Type.STATUS ||
                    event.type == AgentEvent.Type.TOOL_STARTED)
            ) {
                progress(event.text)
            }
            if (event.type == AgentEvent.Type.TOOL_STARTED && event.text.isNotBlank()) {
                broadcastAgentEvent(
                    sessionId, type = "tool", text = event.text,
                    title = event.text, stepId = event.toolCall?.id,
                    status = "running",
                )
            }
        }
        runCatching { chatSync.markDirty(sessionId) }
        broadcastSessionsChanged()
        // Full reply returns to the bridge: chat gets it whole via
        // onReply, TTS speaks only the bridge's short summary of it.
        return LiveCallReply(
            text = result.pendingQuestion
                ?: result.text.ifBlank {
                    "দুঃখিত, উত্তর পাওয়া যায়নি। আবার বলুন।"
                },
            questionPending = result.pendingQuestion != null,
            pendingOptions = result.pendingOptions,
        )
    }

    private fun callSessionId(): String =
        activeCallSessionId?.takeIf { it.isNotBlank() }
            ?: Prefs.get(this).activeSessionId.takeIf { it.isNotBlank() }
            ?: DEFAULT_CALL_SESSION_ID

    // ---------------------------------------------------------------- engine

    private fun newEngine(
        sessionId: String,
        mode: AgentMode,
        spoken: Boolean = false,
    ): AgentEngine {
        val freeLanes = freeLanePolicy(
            toggleOn = Prefs.get(this).freeLanesEnabled,
            hasUsableOwnKey = hasUsableOwnKey(),
        )
        return Wiring.engine(
            context = this,
            router = router,
            sessions = sessionStore,
            sessionId = sessionId,
            config = AgentEngineConfig(
                taskClass = when {
                    spoken -> TaskClass.CHAT
                    mode == AgentMode.CODER -> TaskClass.CODING
                    mode == AgentMode.SEARCH -> TaskClass.CHEAP
                    else -> TaskClass.CHAT
                },
                preferFree = freeLanes.preferFree,
                allowKeyless = freeLanes.allowKeyless,
            ),
            workspaceStore = workspaceStore,
        )
    }

    /** "custom" keys have no Router provider, so they do not count. */
    private fun hasUsableOwnKey(): Boolean =
        com.farid.websitebuilder.keys.KeyProvider.entries.any {
            it.id != "custom" && keyPool.hasUsable(it)
        }

    private fun agentModeOf(mode: String): AgentMode = when (mode) {
        MainActivity.MODE_GENERAL -> AgentMode.GENERAL
        MainActivity.MODE_IMAGE -> AgentMode.IMAGE
        MainActivity.MODE_SEARCH -> AgentMode.SEARCH
        else -> AgentMode.CODER
    }

    /** Honest capability notes for modes with no on-device backend yet. */
    private fun systemPromptFor(mode: String): String? =
        systemPromptFor(agentModeOf(mode))

    private fun systemPromptFor(mode: AgentMode): String? = when (mode) {
        AgentMode.IMAGE -> AgentEngine.DEFAULT_SYSTEM_PROMPT +
            "\n\nImage generation is not available in this app yet. Say so " +
            "honestly in the user's language; offer a detailed image " +
            "prompt or description instead. Never claim an image was made."
        AgentMode.SEARCH -> AgentEngine.DEFAULT_SYSTEM_PROMPT +
            "\n\nSearch mode: use web_search/web_fetch when they work; if " +
            "they report unavailable, say so honestly and do not invent " +
            "results or sources."
        else -> null
    }

    // ------------------------------------------------------------- broadcasts

    /**
     * Broadcasts are nudges, not data channels: Binder transactions cap
     * around 1 MB shared process-wide, and an over-cap extra throws
     * TransactionTooLargeException after the turn already persisted.
     * Text is capped generously (the full reply is in SessionStore),
     * options/sessions are bounded, and every send is guarded so a
     * failed nudge can never fail the turn.
     */
    private fun broadcastAgentEvent(
        sessionId: String,
        type: String,
        text: String? = null,
        title: String? = null,
        status: String? = null,
        stepId: String? = null,
        options: List<String> = emptyList(),
        trainsOnPrompts: Boolean = false,
    ) {
        runCatching {
            sendBroadcast(
                Intent(MainActivity.ACTION_AGENT_EVENT)
                    .setPackage(packageName)
                    .putExtra(MainActivity.EXTRA_SESSION_ID, sessionId)
                    .putExtra(MainActivity.EXTRA_TYPE, type)
                    .apply {
                        text?.let {
                            putExtra(MainActivity.EXTRA_TEXT, capBroadcastText(it))
                        }
                        title?.let {
                            putExtra(MainActivity.EXTRA_TITLE, it.take(500))
                        }
                        status?.let { putExtra(MainActivity.EXTRA_STATUS, it) }
                        stepId?.let { putExtra(MainActivity.EXTRA_STEP_ID, it) }
                        if (options.isNotEmpty()) {
                            putExtra(
                                MainActivity.EXTRA_OPTIONS,
                                options.take(8)
                                    .map { it.take(500) }
                                    .toTypedArray(),
                            )
                        }
                        if (trainsOnPrompts) {
                            putExtra(MainActivity.EXTRA_TRAINS_ON_PROMPTS, true)
                        }
                    },
            )
        }
    }

    private fun broadcastCallState(state: String? = null, transcript: String? = null) {
        runCatching {
            sendBroadcast(
                Intent(MainActivity.ACTION_CALL_STATE)
                    .setPackage(packageName)
                    .apply {
                        state?.let { putExtra(MainActivity.EXTRA_STATE, it) }
                        transcript?.let {
                            putExtra(
                                MainActivity.EXTRA_TRANSCRIPT,
                                capBroadcastText(it),
                            )
                        }
                    },
            )
        }
    }

    private fun broadcastSessionsChanged() {
        runCatching {
            // Core Json, not org.json (untestable stubs on the JVM
            // classpath); capped so a long session list cannot blow
            // the Binder limit.
            val sessions = sessionStore.listSessions().take(200).map { session ->
                mapOf(
                    "id" to session.id,
                    "title" to session.title.take(200),
                    "updated_at" to session.updatedAtMs,
                )
            }
            sendBroadcast(
                Intent(MainActivity.ACTION_SESSIONS_CHANGED)
                    .setPackage(packageName)
                    .putExtra(
                        MainActivity.EXTRA_SESSIONS_JSON,
                        Json.stringify(sessions),
                    ),
            )
        }
    }

    private fun broadcastPreviewRefresh() {
        runCatching {
            sendBroadcast(
                Intent(MainActivity.ACTION_PREVIEW_REFRESH).setPackage(packageName),
            )
        }
    }

    companion object {
        private const val DEFAULT_CALL_SESSION_ID = "live-call"

        /**
         * Optional broadcast extra carrying the per-send id. When
         * MainActivity passes the same id to [stashPendingTurn] and
         * the SEND_MESSAGE broadcast, the queue dedupes the pair by
         * id exactly; without it, a short time-window payload dedupe
         * covers the pair (see [PendingTurnQueue]).
         */
        const val EXTRA_SEND_ID = "send_id"

        @Volatile
        lateinit var instance: App
            private set

        /**
         * Session the live call belongs to. MainActivity sets this before
         * starting LiveCallService, which ignores the session_id extra.
         */
        @Volatile
        var activeCallSessionId: String? = null

        private val pendingTurns = PendingTurnQueue()

        /**
         * Sign-in success path (MainActivity) calls this so cloud
         * chats restore immediately, not only at process start.
         */
        fun restoreCloudChats() {
            if (::instance.isInitialized) instance.restoreCloudChats()
        }

        /**
         * Hand the typed message to the bridge synchronously, before the
         * AgentWorkService start. The SEND_MESSAGE broadcast carries the
         * same payload for any other listener, but broadcast delivery can
         * race the service, so the runner must not depend on it alone.
         */
        fun stashPendingTurn(
            sessionId: String,
            text: String,
            mode: String,
            sendId: String? = null,
        ) {
            if (sessionId.isBlank() || text.isBlank()) return
            // Queued per session: a rapid second send no longer
            // overwrites the first turn's text (the first job used to
            // run the second message, then the second job failed).
            val queued = pendingTurns.enqueue(
                sessionId, PendingTurn(text, mode, sendId),
            )
            // Persist text+mode synchronously: if the process dies before
            // or during the turn, resume-after-death re-runs this exact
            // turn instead of failing with "বার্তাটি পাওয়া যায়নি".
            // A deduped broadcast twin must not re-persist: the first
            // stash already did, and re-saving after the runner cleared
            // it would resurrect a finished turn.
            if (queued) {
                runCatching {
                    PendingTurnStore.save(instance, sessionId, text, mode)
                }
            }
        }

        /**
         * Drop a stashed turn that never reached the service
         * (failed send): an edited re-send must not run the old
         * text first. Matches by sendId when given, else text.
         */
        fun clearPendingTurn(
            sessionId: String,
            text: String,
            sendId: String? = null,
        ) {
            pendingTurns.remove(sessionId, text, sendId)
        }
    }
}

/** A typed message waiting for its AgentWorkService job to consume it. */
internal data class PendingTurn(
    val text: String,
    val mode: String,
    /** Per-send id when the sender supplies one; dedupe key. */
    val sendId: String? = null,
)

/**
 * FIFO pending turns per session. Two sends in one session before the
 * first runner consumes now run in order with their own texts, instead
 * of the second overwriting the first.
 *
 * MainActivity stashes synchronously AND broadcasts the same payload;
 * that pair is one send, not two, so it must dedupe — but a user
 * genuinely sending "yes" twice must not lose the second turn
 * (audit M4). Dedupe is therefore by [PendingTurn.sendId] when the
 * sender supplies one, and otherwise only for an identical payload
 * re-enqueued within [TWIN_WINDOW_MS] of the previous enqueue (the
 * broadcast twin lands in milliseconds; a human re-send does not).
 * The last-enqueue record is kept even after [poll], so a twin that
 * arrives after the runner already consumed the stash still dedupes
 * instead of orphaning a duplicate for the next job.
 *
 * One lock guards map + queues together: the previous
 * putIfAbsent-then-synchronize shape let [poll] empty and remove a
 * queue while [enqueue] was about to add to it, silently losing the
 * send. Depth is capped at [MAX_DEPTH] (oldest dropped; the
 * persisted store holds the newest, and bg caps pending jobs at the
 * same order of magnitude). (The persisted PendingTurnStore still
 * holds one slot per session — process death between two rapid
 * sends keeps only the newest; that store lives in bg/ and needs
 * its own queue to close fully.)
 */
internal class PendingTurnQueue(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val queues = HashMap<String, ArrayDeque<PendingTurn>>()
    private val lastEnqueue =
        HashMap<String, Pair<PendingTurn, Long>>()
    private val recentSendIds = HashMap<String, ArrayDeque<String>>()

    /** True when [turn] was queued; false when deduped as a twin. */
    fun enqueue(sessionId: String, turn: PendingTurn): Boolean =
        synchronized(lock) {
            val now = nowMs()
            val sendId = turn.sendId?.takeIf { it.isNotBlank() }
            if (sendId != null) {
                val seen = recentSendIds.getOrPut(sessionId) { ArrayDeque() }
                if (sendId in seen) return@synchronized false
                seen.addLast(sendId)
                while (seen.size > MAX_DEPTH * 2) seen.removeFirst()
            } else {
                val last = lastEnqueue[sessionId]
                if (last != null &&
                    last.first.text == turn.text &&
                    last.first.mode == turn.mode &&
                    now - last.second in 0..TWIN_WINDOW_MS
                ) {
                    return@synchronized false
                }
            }
            lastEnqueue[sessionId] = turn to now
            val queue = queues.getOrPut(sessionId) { ArrayDeque() }
            queue.addLast(turn)
            while (queue.size > MAX_DEPTH) queue.removeFirst()
            true
        }

    fun poll(sessionId: String): PendingTurn? = synchronized(lock) {
        val queue = queues[sessionId] ?: return@synchronized null
        val turn = queue.removeFirstOrNull()
        if (queue.isEmpty()) queues.remove(sessionId)
        turn
    }

    fun size(sessionId: String): Int = synchronized(lock) {
        queues[sessionId]?.size ?: 0
    }

    /** Remove one queued turn (failed send); true when removed. */
    fun remove(sessionId: String, text: String, sendId: String?): Boolean =
        synchronized(lock) {
            val queue = queues[sessionId] ?: return@synchronized false
            val index = queue.indexOfFirst { turn ->
                if (!sendId.isNullOrBlank()) turn.sendId == sendId
                else turn.text == text
            }
            if (index < 0) return@synchronized false
            queue.removeAt(index)
            if (queue.isEmpty()) queues.remove(sessionId)
            true
        }

    companion object {
        const val MAX_DEPTH = 16
        const val TWIN_WINDOW_MS = 750L
    }
}

/** Free-lane routing decision for one engine construction. */
internal data class FreeLanePolicy(val preferFree: Boolean, val allowKeyless: Boolean)

/**
 * Free lanes run when the user turned them on, or when no usable own
 * key exists (keyless visitor / all keys dead or parked). Toggle off +
 * usable own keys = own keys only, and free lanes are not preferred.
 */
internal fun freeLanePolicy(toggleOn: Boolean, hasUsableOwnKey: Boolean): FreeLanePolicy =
    FreeLanePolicy(
        preferFree = toggleOn,
        allowKeyless = toggleOn || !hasUsableOwnKey,
    )

/**
 * Caps broadcast text well under the ~1 MB Binder limit (parcelled
 * UTF-16, so 100k chars is ~200 KB). The full text stays in
 * SessionStore; only the nudge is trimmed, with a visible note.
 */
internal fun capBroadcastText(text: String, maxChars: Int = 100_000): String =
    if (text.length <= maxChars) {
        text
    } else {
        text.take(maxChars) + "\n\n[পুরো উত্তর চ্যাটে সংরক্ষিত আছে]"
    }
