package com.farid.websitebuilder.core

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.farid.websitebuilder.R
import com.farid.websitebuilder.bg.AgentEngineBridge
import com.farid.websitebuilder.bg.AgentJob
import com.farid.websitebuilder.bg.AgentTurnOutcome
import com.farid.websitebuilder.bg.AgentTurnRunner
import com.farid.websitebuilder.bg.LiveCallBridge
import com.farid.websitebuilder.bg.LiveCallListener
import com.farid.websitebuilder.bg.LiveCallPhase
import com.farid.websitebuilder.bg.LiveCallService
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
 * Channel ids are stable public constants: the foreground services in
 * `bg/` must post their notifications on exactly these channels.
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
        createNotificationChannels()
        wireBridges()
        registerWiringReceiver()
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
        LiveCallBridge.replyProvider = { spoken -> liveReply(spoken) }
        LiveCallBridge.listener = object : LiveCallListener {
            override fun onTranscript(text: String, isFinal: Boolean) {
                broadcastCallState(transcript = text)
                if (isFinal && text.isNotBlank()) {
                    broadcastAgentEvent(
                        sessionId = callSessionId(), type = "user", text = text,
                    )
                }
            }

            override fun onReply(text: String) {
                broadcastCallState(state = "speaking", transcript = text)
                if (text.isNotBlank()) {
                    broadcastAgentEvent(
                        sessionId = callSessionId(), type = "assistant", text = text,
                    )
                }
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

    // ------------------------------------------------------------- agent turn

    private suspend fun runAgentTurn(
        job: AgentJob,
        progress: (String) -> Unit,
    ): AgentTurnOutcome {
        val sessionId = job.chatId?.takeIf { it.isNotBlank() }
        val pending = sessionId?.let { pendingTurns.remove(it) }
        if (sessionId == null || pending == null) {
            // Resume-after-death lands here: the job survived in the
            // checkpoint but the message text (never persisted in the
            // job) did not. Fail honestly instead of inventing a turn.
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
        val question = result.pendingQuestion
        return when {
            question != null -> {
                broadcastAgentEvent(
                    sessionId, type = "assistant", text = question,
                    options = result.pendingOptions,
                )
                broadcastAgentEvent(sessionId, type = "done")
                AgentTurnOutcome.NeedsInput(question)
            }
            result.finishReason == "error" -> {
                val message = result.text.ifBlank {
                    "কাজটি হয়নি — আবার চেষ্টা করুন।"
                }
                broadcastAgentEvent(sessionId, type = "error", text = message)
                broadcastAgentEvent(sessionId, type = "done")
                AgentTurnOutcome.Failed(message.take(300))
            }
            else -> {
                if (result.text.isNotBlank()) {
                    broadcastAgentEvent(
                        sessionId, type = "assistant", text = result.text,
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

    private suspend fun liveReply(spoken: String): String {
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
        // The assistant bubble itself is broadcast from onReply, so the
        // chat shows exactly what was spoken back, once.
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

    // --------------------------------------------------------------- channels

    private fun createNotificationChannels() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        // Ongoing agent work: quiet, persistent progress while a turn runs.
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_AGENT_WORK,
                getString(R.string.channel_agent_work_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.channel_agent_work_desc)
                setShowBadge(false)
            },
        )

        // Finished / failed jobs: the user may be away from the app.
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_AGENT_DONE,
                getString(R.string.channel_agent_done_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = getString(R.string.channel_agent_done_desc)
            },
        )

        // Live voice call: ongoing-call notification for the microphone
        // foreground service. Default importance (no heads-up) so it does
        // not interrupt the call itself.
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_LIVE_CALL,
                getString(R.string.channel_live_call_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = getString(R.string.channel_live_call_desc)
                setShowBadge(false)
            },
        )
    }

    private data class PendingTurn(val text: String, val mode: String)

    companion object {
        /** Ongoing agent-turn progress (foreground service). */
        const val CHANNEL_AGENT_WORK = "agent_work"

        /** Agent job finished / failed alerts. */
        const val CHANNEL_AGENT_DONE = "agent_done"

        /** Ongoing live voice call (microphone foreground service). */
        const val CHANNEL_LIVE_CALL = "live_call"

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
        }
    }
}
