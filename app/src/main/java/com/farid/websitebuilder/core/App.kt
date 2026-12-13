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
import org.json.JSONArray
import org.json.JSONObject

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
        Notifications.ensureChannels(this)
        wireBridges()
        registerWiringReceiver()
        registerResumeIntentHandler()
        surfaceInterruptedCheckpoint()
        // Per-chat restore, once per process before any turn can start:
        // stale `running` checkpoints/activity land as interrupted and
        // stale Session.isRunning resets. Small local files only.
        runCatching { workspaceStore.restoreOnLaunch(sessionStore) }
        // Cloud restore for an already-signed-in user (new device /
        // reinstall); signed-out this returns Unavailable at once.
        // A fresh sign-in later still needs a restoreAll() call from
        // the sign-in path (MainActivity/auth) — markDirty after turns
        // covers pushes either way.
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { chatSync.restoreAll() }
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
    /** FGS-refused resume attempts per job (created/started/resumed). */
    private val resumeAttempts = ConcurrentHashMap<String, Int>()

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
                handleResumeIntent(activity)
            override fun onActivityStarted(activity: Activity) =
                handleResumeIntent(activity)
            override fun onActivityResumed(activity: Activity) =
                handleResumeIntent(activity)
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
        // selected via bg_chat_id) is where the user replies.
        if (checkpoint.state == AgentCheckpoint.STATE_NEEDS_INPUT) return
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
            val attempts = resumeAttempts.merge(jobId, 1, Int::plus) ?: 1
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
            pendingTurns.remove(id)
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
    ): String {
        val sessionId = callSessionId()
        val mode = Prefs.get(this).agentMode
        val result = newEngine(sessionId, mode, spoken = true).runTurn(
            TurnRequest(
                sessionId = sessionId,
                userText = spoken,
                history = sessionStore.messages(sessionId).takeLast(40),
                mode = mode,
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
        return result.pendingQuestion
            ?: result.text.ifBlank { "দুঃখিত, উত্তর পাওয়া যায়নি। আবার বলুন।" }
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
    ): AgentEngine = Wiring.engine(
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
            preferFree = Prefs.get(this).freeLanesEnabled,
            // Free lanes only when the toggle is on, or when no usable
            // own key exists (keyless visitor / all keys dead/parked);
            // toggle off + usable own keys = own keys only. "custom"
            // keys have no Router provider, so they do not count.
            allowKeyless = Prefs.get(this).freeLanesEnabled ||
                com.farid.websitebuilder.keys.KeyProvider.entries.none {
                    it.id != "custom" && keyPool.hasUsable(it)
                },
        ),
    )

    private fun agentModeOf(mode: String): AgentMode = when (mode) {
        MainActivity.MODE_GENERAL -> AgentMode.GENERAL
        MainActivity.MODE_IMAGE -> AgentMode.IMAGE
        MainActivity.MODE_SEARCH -> AgentMode.SEARCH
        else -> AgentMode.CODER
    }

    /** Honest capability notes for modes with no on-device backend yet. */
    private fun systemPromptFor(mode: String): String? = when (mode) {
        MainActivity.MODE_IMAGE -> AgentEngine.DEFAULT_SYSTEM_PROMPT +
            "\n\nImage generation is not available in this app yet. Say so " +
            "honestly in the user's language; offer a detailed image " +
            "prompt or description instead. Never claim an image was made."
        MainActivity.MODE_SEARCH -> AgentEngine.DEFAULT_SYSTEM_PROMPT +
            "\n\nSearch mode: use web_search/web_fetch when they work; if " +
            "they report unavailable, say so honestly and do not invent " +
            "results or sources."
        else -> null
    }

    // ------------------------------------------------------------- broadcasts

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
        sendBroadcast(
            Intent(MainActivity.ACTION_AGENT_EVENT)
                .setPackage(packageName)
                .putExtra(MainActivity.EXTRA_SESSION_ID, sessionId)
                .putExtra(MainActivity.EXTRA_TYPE, type)
                .apply {
                    text?.let { putExtra(MainActivity.EXTRA_TEXT, it) }
                    title?.let { putExtra(MainActivity.EXTRA_TITLE, it) }
                    status?.let { putExtra(MainActivity.EXTRA_STATUS, it) }
                    stepId?.let { putExtra(MainActivity.EXTRA_STEP_ID, it) }
                    if (options.isNotEmpty()) {
                        putExtra(
                            MainActivity.EXTRA_OPTIONS,
                            options.toTypedArray(),
                        )
                    }
                    if (trainsOnPrompts) {
                        putExtra(MainActivity.EXTRA_TRAINS_ON_PROMPTS, true)
                    }
                },
        )
    }

    private fun broadcastCallState(state: String? = null, transcript: String? = null) {
        sendBroadcast(
            Intent(MainActivity.ACTION_CALL_STATE)
                .setPackage(packageName)
                .apply {
                    state?.let { putExtra(MainActivity.EXTRA_STATE, it) }
                    transcript?.let { putExtra(MainActivity.EXTRA_TRANSCRIPT, it) }
                },
        )
    }

    private fun broadcastSessionsChanged() {
        val array = JSONArray()
        sessionStore.listSessions().forEach { session ->
            array.put(
                JSONObject()
                    .put("id", session.id)
                    .put("title", session.title)
                    .put("updated_at", session.updatedAtMs),
            )
        }
        sendBroadcast(
            Intent(MainActivity.ACTION_SESSIONS_CHANGED)
                .setPackage(packageName)
                .putExtra(MainActivity.EXTRA_SESSIONS_JSON, array.toString()),
        )
    }

    private fun broadcastPreviewRefresh() {
        sendBroadcast(
            Intent(MainActivity.ACTION_PREVIEW_REFRESH).setPackage(packageName),
        )
    }

    private data class PendingTurn(val text: String, val mode: String)

    companion object {
        /** Channel ids live in bg/Notifications (single creator); these
         *  aliases keep existing references working. */
        const val CHANNEL_AGENT_WORK = Notifications.CHANNEL_AGENT_WORK
        const val CHANNEL_AGENT_DONE = Notifications.CHANNEL_AGENT_DONE
        const val CHANNEL_LIVE_CALL = Notifications.CHANNEL_LIVE_CALL

        private const val DEFAULT_CALL_SESSION_ID = "live-call"

        @Volatile
        lateinit var instance: App
            private set

        /**
         * Session the live call belongs to. MainActivity sets this before
         * starting LiveCallService, which ignores the session_id extra.
         */
        @Volatile
        var activeCallSessionId: String? = null

        private val pendingTurns = ConcurrentHashMap<String, PendingTurn>()

        /**
         * Hand the typed message to the bridge synchronously, before the
         * AgentWorkService start. The SEND_MESSAGE broadcast carries the
         * same payload for any other listener, but broadcast delivery can
         * race the service, so the runner must not depend on it alone.
         */
        fun stashPendingTurn(sessionId: String, text: String, mode: String) {
            if (sessionId.isBlank() || text.isBlank()) return
            // A new message answers any pending ask_question.
            Wiring.clearPendingQuestion(sessionId)
            pendingTurns[sessionId] = PendingTurn(text, mode)
            // Persist text+mode synchronously: if the process dies before
            // or during the turn, resume-after-death re-runs this exact
            // turn instead of failing with "বার্তাটি পাওয়া যায়নি".
            runCatching { PendingTurnStore.save(instance, sessionId, text, mode) }
        }
    }
}
