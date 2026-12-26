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
import com.farid.websitebuilder.bg.LiveKeyLease
import com.farid.websitebuilder.bg.LiveCallListener
import com.farid.websitebuilder.bg.LiveCallReply
import com.farid.websitebuilder.bg.LiveCallPhase
import com.farid.websitebuilder.bg.LiveCallService
import com.farid.websitebuilder.bg.Notifications
import com.farid.websitebuilder.bg.PendingTurnStore
import com.farid.websitebuilder.bg.ResumeCheckWorker
import com.farid.websitebuilder.bg.ResumeNonceStore
import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.BuildScaffold
import com.farid.websitebuilder.chat.ChatSync
import com.farid.websitebuilder.chat.ChatWorkspaceStore
import com.farid.websitebuilder.chat.MemorySync
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.chat.TurnRequest
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStore
import com.farid.websitebuilder.net.ChatMessage
import com.farid.websitebuilder.net.ModelCatalog
import com.farid.websitebuilder.net.ModelRef
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.RoutedResult
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import com.farid.websitebuilder.skills.SkillStore
import com.farid.websitebuilder.ui.MainActivity
import java.util.UUID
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
    /** Bundled skills for the build-turn preload (BuildScaffold). */
    private val skillStore by lazy { SkillStore.fromContext(this) }
    private val keyStore by lazy { KeyStore(this) }
    private val keyPool by lazy { KeyPool(this, keyStore) }

    /**
     * Own keys only, through KeyPool: usable keys snapshot per call
     * (newly added keys just work), lease/cooldown recording at the
     * HTTP call site. See [Wiring.router].
     */
    private val router: Router by lazy { Wiring.router(this, keyStore, keyPool) }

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
    private val restoreLock = Any()
    private var restoreRunning = false
    private var restoreRerun = false

    fun restoreCloudChats() {
        // Coalesce (audit L6): onCreate + sign-in + account switch
        // must not overlap restores; a call landing mid-restore
        // requests exactly one rerun (the account may have changed)
        // instead of launching a parallel restore+sync.
        synchronized(restoreLock) {
            if (restoreRunning) {
                restoreRerun = true
                return
            }
            restoreRunning = true
        }
        CoroutineScope(Dispatchers.IO).launch {
            while (true) {
                // Surface partial restore (pass-5 M9): skipped /
                // truncated / failed docs were discarded, so chats
                // silently never arrived.
                val restore = runCatching { chatSync.restoreAll() }
                    .getOrNull()
                if (restore != null &&
                    (restore.skippedDocCount > 0 ||
                        restore.truncated ||
                        restore.failures.isNotEmpty())
                ) {
                    val parts = mutableListOf<String>()
                    if (restore.skippedDocCount > 0) {
                        parts += "${restore.skippedDocCount} chat(s) " +
                            "were skipped because they could not be read"
                    }
                    if (restore.truncated) {
                        parts += "Too many chats, so not all of them " +
                            "could be brought in"
                    }
                    if (restore.failures.isNotEmpty()) {
                        parts += "${restore.failures.size} chat(s) " +
                            "had problems being brought in"
                    }
                    runCatching {
                        Notifications.notifySafe(
                            this@App,
                            Notifications.doneId("cloud-restore"),
                            Notifications.agentDoneNotification(
                                this@App, "cloud-restore", null,
                                "Chats only partly restored",
                                parts.joinToString(". ") +
                                    ". Sign in again and it will " +
                                    "be retried.",
                                onlyAlertOnce = true,
                            ),
                        )
                    }
                }
                // Push local-only chats/tombstones the restore could
                // not cover (ChatSync hook: restore, then syncAll).
                runCatching { chatSync.scheduleSyncAll() }
                // Cross-chat memory (memories/lessons/goals) sync,
                // same restore moments as chats: process start and
                // sign-in. Local-first; signed-out it no-ops.
                runCatching { MemorySync(this@App).syncNow() }
                runCatching { broadcastSessionsChanged() }
                synchronized(restoreLock) {
                    if (!restoreRerun) {
                        restoreRunning = false
                        return@launch
                    }
                    restoreRerun = false
                }
            }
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
        // Gemini Live run_agent_task: spoken is the MODEL's
        // paraphrase (task text); userTranscript is what the user
        // actually said and is the only text browser intent may
        // be detected on.
        LiveCallBridge.liveAgentTaskProvider =
            { spoken, userTranscript, progress ->
                liveReplyRich(
                    spoken, progress,
                    browserIntentText = userTranscript,
                )
            }
        LiveCallBridge.liveModelOrderProvider = {
            ModelCatalog.liveCallOrder(
                Prefs.get(this).pinnedModelProvider,
                Prefs.get(this).pinnedModelId,
            ).map { it.model }
        }
        LiveCallBridge.liveKeyProvider = { excludeIds ->
            keyPool.acquire(KeyProvider.GEMINI, excludeIds)?.let { lease ->
                LiveKeyLease(
                    id = lease.id,
                    value = lease.value,
                    isStillValid = { keyPool.leaseStillValid(lease) },
                    recordSuccess = {
                        keyPool.recordSuccess(lease.id, lease.acquiredAtMs)
                    },
                    recordFailure = { code ->
                        keyPool.recordFailure(
                            lease.id, code,
                            callStartedMs = lease.acquiredAtMs,
                        )
                    },
                )
            }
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
                // The rich provider stashed this reply's label/options/
                // error state (LiveCallReply cannot carry them yet —
                // bg/ owns that type), so the chat bubble matches the
                // typed path instead of landing unlabelled (audit M1).
                val meta = consumeLiveReplyMeta(text)
                if (text.isNotBlank() || meta?.trainsOnPrompts == true ||
                    meta?.isError == true
                ) {
                    broadcastAgentEvent(
                        sessionId = meta?.sessionId ?: callSessionId(),
                        type = if (meta?.isError == true) "error" else "assistant",
                        text = text,
                        options = meta?.options ?: emptyList(),
                        trainsOnPrompts = meta?.trainsOnPrompts ?: false,
                        checkpointId = meta?.checkpointId,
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
                            intent.getBooleanExtra(
                                EXTRA_PRE_AUTHORIZED_EDITS, false,
                            ),
                            intent.getStringExtra(EXTRA_JOB_ID),
                        )
                    }
                }
                AgentWorkService.ACTION_TURN_REJECTED,
                AgentWorkService.ACTION_CHECKPOINT_DISMISSED -> {
                    // P5-BG-15: the send was rejected queue-full or
                    // its resume prompt dismissed — drop the
                    // in-memory stash so a later job in this chat
                    // never polls the dead turn's text.
                    val sendId = intent.getStringExtra(
                        AgentWorkService.EXTRA_SEND_ID,
                    )?.takeIf { it.isNotBlank() }
                    val chatId = intent.getStringExtra(
                        AgentWorkService.EXTRA_CHAT_ID,
                    )?.takeIf { it.isNotBlank() }
                    if (sendId != null) {
                        pendingTurns.removeBySendId(sendId)
                    } else if (chatId != null) {
                        // No send binding: only the head could be
                        // this job's, and only if it is unbound too.
                        pendingTurns.removeUnboundHead(chatId)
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
            // P5-BG-15 stash-drop signals (package-scoped sends).
            addAction(AgentWorkService.ACTION_TURN_REJECTED)
            addAction(AgentWorkService.ACTION_CHECKPOINT_DISMISSED)
        }
        // Custom actions: RECEIVER_NOT_EXPORTED is mandatory on Android 13+.
        // Senders scope their broadcasts to our package, so delivery works.
        ContextCompat.registerReceiver(
            this, wiringReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    // ------------------------------------------------- resume after death

    /** Label/options/error state for in-flight rich live replies. */
    private val pendingLiveReplyMeta = LiveReplyMetaStash()

    private fun consumeLiveReplyMeta(text: String): LiveReplyMeta? =
        pendingLiveReplyMeta.consume(text)

    /** Resume taps already handled, by job id (expiring, audit L6). */
    private val handledResumeJobs = HandledResumeJobs()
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

    /** Consume the resume flag + nonce so later resumes cannot re-fire it. */
    private fun consumeResumeFlag(intent: Intent) {
        intent.removeExtra(Notifications.EXTRA_RESUME_JOB)
        intent.removeExtra(Notifications.EXTRA_RESUME_NONCE)
    }

    private fun handleResumeIntent(activity: Activity) {
        val intent = activity.intent ?: return
        if (!intent.getBooleanExtra(Notifications.EXTRA_RESUME_JOB, false)) return
        // SECURITY: MainActivity is exported, so any app can launch
        // it with bg_resume_job=true. The flag alone proves nothing:
        // only a tap on a resume prompt THIS app posted carries the
        // unguessable per-prompt nonce minted app-side into its
        // FLAG_IMMUTABLE PendingIntent (ResumeNonceStore). Verify
        // BEFORE any checkpoint lookup/side effect, bound to the
        // exact tapped job id (null = legacy slot prompt). A forged
        // intent fails closed and must not clear the stored hashes,
        // or it could DoS the real prompt. The nonce is NOT consumed
        // here: created/started/resumed retry the same tap when the
        // FGS start is refused; it is cleared on success/terminal
        // paths below, making the prompt one-shot.
        val tappedJobId = intent.getStringExtra(Notifications.EXTRA_JOB_ID)
            ?.takeIf { it.isNotBlank() }
        if (!ResumeNonceStore.verify(
                this, tappedJobId,
                intent.getStringExtra(Notifications.EXTRA_RESUME_NONCE),
            )
        ) {
            consumeResumeFlag(intent)
            return
        }
        // Flag is consumed only on success / terminal surface below: at
        // onActivityCreated the FGS start can still be refused, and
        // started/resumed must be able to retry the same tap. The handled
        // set stops created+started+resumed triple-firing meanwhile.
        // The tapped job may be queued/deferred behind another job's
        // checkpoint slot: look it up by id first (pass-4 bg wiring),
        // falling back to the slot only for legacy prompts with no id.
        val checkpoint = if (tappedJobId != null) {
            AgentCheckpoint.findResumable(this, tappedJobId)
        } else {
            AgentCheckpoint.load(this)
        }
        if (checkpoint == null) {
            // Stale prompt: that job is gone. Consume the flag
            // (BG-06) or every later activity resume re-checks it
            // and a future checkpoint could surprise-resume.
            consumeResumeFlag(intent)
            ResumeNonceStore.clear(this, tappedJobId)
            return
        }
        // Waiting on an answer is not resumable work; the chat (already
        // selected via bg_chat_id) is where the user replies. Consume
        // the flag so every later resume does not re-check (and a later
        // state change cannot trigger a surprise resume).
        if (checkpoint.state == AgentCheckpoint.STATE_NEEDS_INPUT) {
            consumeResumeFlag(intent)
            ResumeNonceStore.clear(this, tappedJobId)
            ResumeNonceStore.clear(this, checkpoint.jobId)
            return
        }
        val jobId = checkpoint.jobId
        if (AgentWorkService.state.value.running) {
            // Another job is running (BG-06): consume this tap's
            // flag and re-offer resume prompts for deferred jobs
            // instead of silently swallowing the tap — and do NOT
            // mark the job handled, so its prompt stays resumable.
            consumeResumeFlag(intent)
            runCatching { ResumeCheckWorker.postResumePrompts(this) }
            return
        }
        // Prune stale attempt counters so the map cannot grow for
        // the process lifetime (audit L2).
        val pruneNow = System.currentTimeMillis()
        resumeAttempts.entries.removeIf { pruneNow - it.value.second > 60_000L }
        if (!handledResumeJobs.tryAcquire(jobId)) return
        val chatId = checkpoint.chatId?.takeIf { it.isNotBlank() }
        // P5-BG-03: only THIS job's/send's text — never a newer
        // same-chat send's.
        val stored = chatId?.let {
            PendingTurnStore.load(this, it, jobId, checkpoint.sendId)
        }
        if (chatId == null || stored == null) {
            // Surface it instead of silently doing nothing: the job is
            // interrupted and its text is gone (pre-fix checkpoint or
            // over-cap prompt), so the user must re-send.
            handledResumeJobs.release(jobId)
            consumeResumeFlag(intent)
            ResumeNonceStore.clear(this, tappedJobId)
            ResumeNonceStore.clear(this, jobId)
            // Only THIS job: another job's slot/queue entry must
            // survive a dead tap for this one.
            AgentCheckpoint.clearCheckpointAndQueued(
                this,
                clearCheckpoint =
                    AgentCheckpoint.load(this)?.jobId == jobId,
                removeJobId = jobId,
            )
            val message = "The previous task stopped partway — please send the message again."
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
                // The error was just broadcast into that chat; if
                // it is on screen, do not buzz over it as well.
                suppressIfForegroundChatId = chatId,
            )
            return
        }
        // Re-stash in memory too; the runner falls back to the persisted
        // copy either way, and clear-on-Done uses the same text.
        stashPendingTurn(
            chatId, stored.text, stored.mode, stored.sendId,
            stored.preAuthorizedProjectEdits, jobId = jobId,
        )
        // Promote a queued/deferred job into the checkpoint slot
        // before starting, so the service's own checkpoint saves and
        // a later resume tap see THIS job as the slot owner. Stored
        // text is verified above; if the FGS start is refused the
        // promoted slot is what the retry tap finds.
        runCatching { AgentCheckpoint.promoteQueued(this, jobId) }
        broadcastAgentEvent(chatId, type = "status", text = "Restarting the previous task…")
        // A throw from start() is a refusal, not a crash of the
        // lifecycle callback: unguarded it left the job marked
        // handled for the TTL and the tap flag set, so every retry
        // was silently ignored.
        val started = runCatching {
            AgentWorkService.start(
                this,
                AgentJob(jobId, chatId, checkpoint.label, checkpoint.sendId),
            )
        }.getOrDefault(false)
        if (started) {
            consumeResumeFlag(intent)
            ResumeNonceStore.clear(this, tappedJobId)
            ResumeNonceStore.clear(this, jobId)
            resumeAttempts.remove(jobId)
        } else {
            // FGS refused: keep checkpoint + persisted turn (and the flag,
            // so started/resumed can retry this same tap). Only surface
            // the failure once created+started+resumed have all refused,
            // instead of erroring and then succeeding a beat later.
            handledResumeJobs.release(jobId)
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
                consumeResumeFlag(intent)
                ResumeNonceStore.clear(this, tappedJobId)
                ResumeNonceStore.clear(this, jobId)
                broadcastAgentEvent(
                    chatId, type = "error",
                    text = "The task could not be restarted — keep the app open and try again.",
                )
                broadcastAgentEvent(chatId, type = "done")
            }
        }
    }

    /**
     * A checkpoint still saying `running` at process start means the
     * process that owned the turn died mid-work. Surface it (and any
     * queued/deferred jobs) as interrupted with resume prompts
     * instead of leaving the user with a chat that silently never
     * finishes.
     */
    private fun surfaceInterruptedCheckpoint() {
        // One surfacing path (bg): re-offers the interrupted slot job
        // AND queued/deferred jobs at process start. The live variant
        // inside never converts a turn this process is running.
        ResumeCheckWorker.surfaceAtProcessStart(this)
    }

    // ------------------------------------------------------------- agent turn

    private suspend fun runAgentTurn(
        job: AgentJob,
        progress: (String) -> Unit,
    ): AgentTurnOutcome = try {
        runAgentTurnInner(job, progress)
    } finally {
        // Every exit path releases the resume id (audit L2): the
        // pending-turn-missing return and non-cancellation throws
        // used to leak it, silently ignoring a later resume tap.
        handledResumeJobs.release(job.jobId)
    }

    private suspend fun runAgentTurnInner(
        job: AgentJob,
        progress: (String) -> Unit,
    ): AgentTurnOutcome {
        val sessionId = job.chatId?.takeIf { it.isNotBlank() }
        // Memory stash first; after process death it is empty and the
        // persisted text+mode (PendingTurnStore, written at send time)
        // is what makes resume-after-death actually resume.
        // A cap-dropped turn fails THIS job explicitly (audit L1)
        // instead of shifting every queued job by one and letting
        // the last job re-run the persisted newest text.
        // P5-BG-03: match the job's send binding in memory too.
        val polled = sessionId?.let {
            pendingTurns.pollTurn(it, job.sendId)
        }
        if (sessionId != null && polled is PendingTurnQueue.Poll.Dropped) {
            val message = "Too many messages arrived at once — please send the message again."
            broadcastAgentEvent(sessionId, type = "error", text = message)
            broadcastAgentEvent(sessionId, type = "done")
            return AgentTurnOutcome.Failed(message)
        }
        val pending = sessionId?.let { id ->
            (polled as? PendingTurnQueue.Poll.Turn)?.turn
                ?: PendingTurnStore.load(
                    this, id, job.jobId, job.sendId,
                )?.let {
                    PendingTurn(
                        it.text, it.mode, it.sendId,
                        it.preAuthorizedProjectEdits,
                    )
                }
        }
        if (sessionId == null || pending == null) {
            // No persisted turn either (pre-fix checkpoint, over-cap text,
            // or user stopped it): fail honestly, invent nothing.
            val message = "The message was not found — open the chat and send it again."
            sessionId?.let {
                broadcastAgentEvent(it, type = "error", text = message)
                broadcastAgentEvent(it, type = "done")
            }
            return AgentTurnOutcome.Failed(message)
        }

        // A build ask in GENERAL runs as CODER for routing /
        // scaffold / plan-first (GENERAL itself now has the full
        // agent toolset, Slice B; the upgrade is tiering, not
        // capability).
        val mode = AgentEngine.effectiveMode(
            agentModeOf(pending.mode), pending.text,
        )
        // Keep the live-call mode in step with the typed mode even if
        // the mode buttons have not written it yet. Mirror the mode
        // the user PICKED, not the effective one: a GENERAL build ask
        // upgraded to CODER for this turn must not permanently
        // overwrite the user's GENERAL choice (a spoken build ask
        // upgrades itself the same way in liveReplyRich).
        runCatching {
            Prefs.get(this).agentMode = agentModeOf(pending.mode)
        }
        runCatching { progress(job.label) }
        // Site build parity: deterministic scaffold + top-3 skill
        // preload + PLAN.md/tasks.md before the loop starts
        // (chat/BuildScaffold.kt). Non-build turns seed nothing.
        val scaffoldSuffix = buildScaffoldSuffix(
            sessionId, mode, pending.text,
        )
        val engine = try {
            newEngine(sessionId, mode, userText = pending.text).also {
                registerActiveEngine(sessionId, it, EngineKind.TYPED)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Engine construction (router/key snapshot/wiring) threw
            // before the turn try below existed: the pending turn is
            // already consumed, so propagating left the chat with no
            // error and no done. Surface it like a turn failure.
            val message = "The task did not succeed — please try again."
            broadcastAgentEvent(sessionId, type = "error", text = message)
            broadcastAgentEvent(sessionId, type = "done")
            return AgentTurnOutcome.Failed(message)
        }
        // Continuation identity (jobId-rN): a resumed job must
        // execute, not duplicate-return its incomplete row. The
        // service supplies it from the migrated build
        // checkpoint; when no build checkpoint existed (casual
        // turn), derive it from the stored assistant rows for
        // this job — but ONLY when the highest-attempt row is
        // error/incomplete. A clean Done at/after the last
        // incomplete attempt derives no fresh continuation, so
        // a duplicate delivery returns the clean row instead of
        // re-executing finished side effects (derivedResumeTurnId
        // hands back the clean attempt's own id for that return).
        val storedMessages = sessionStore.messages(sessionId)
        val continuationId = job.continuationId ?:
            AgentToolPolicy.derivedResumeTurnId(
                job.jobId,
                storedMessages
                    .filter { it.role == MessageRole.ASSISTANT }
                    .map { it.id to it.isError },
            )
        val result = try {
            engine.runTurn(
                TurnRequest(
                    sessionId = sessionId,
                    userText = pending.text,
                    history = storedMessages.takeLast(40),
                    mode = mode,
                    systemPrompt = systemPromptWithScaffold(
                        mode, scaffoldSuffix,
                    ),
                    persist = true,
                    // Job id as idempotency key: a duplicate
                    // delivery returns the finished reply instead
                    // of re-executing side effects. A resume runs
                    // under its continuation id (jobId-rN) so it
                    // executes fresh instead of duplicate-
                    // returning the incomplete attempt.
                    clientTurnId = continuationId ?: job.jobId,
                    preAuthorizedProjectEdits =
                        pending.preAuthorizedProjectEdits,
                    // Audit B2: checkpoint continuation computed
                    // by AgentWorkService.beginBuildResume; the
                    // engine appends it to the system prompt so
                    // the resumed build continues, not restarts.
                    resumeContext = job.resumePrompt,
                    imageDataUrls = pending.imageDataUrls,
                ),
            ) { event -> onEngineEvent(sessionId, event, progress) }
        } catch (e: CancellationException) {
            // Timeout-cancel keeps the persisted turn; allow its resume
            // tap to re-run it (user-stop clears the turn in the service).
            handledResumeJobs.release(job.jobId)
            broadcastAgentEvent(sessionId, type = "status", text = "Stopped")
            broadcastAgentEvent(sessionId, type = "done")
            // Partial turn is persisted locally; sync it too.
            runCatching { chatSync.markDirty(sessionId) }
            broadcastSessionsChanged()
            throw e
        } catch (e: Exception) {
            // Non-cancellation failure: surface an error bubble and
            // still sync whatever persisted, instead of propagating
            // with no chat feedback (audit M1 sibling / L2).
            val message = "The task did not succeed — please try again."
            broadcastAgentEvent(sessionId, type = "error", text = message)
            broadcastAgentEvent(sessionId, type = "done")
            runCatching { chatSync.markDirty(sessionId) }
            broadcastSessionsChanged()
            return AgentTurnOutcome.Failed(message)
        } finally {
            unregisterActiveEngine(sessionId, engine)
        }

        // Turn persisted into SessionStore: schedule this chat's
        // debounced Firestore sync (no-op signed-out).
        runCatching { chatSync.markDirty(sessionId) }
        broadcastSessionsChanged()
        handledResumeJobs.release(job.jobId)
        val question = result.pendingQuestion
        return when {
            question != null -> {
                broadcastAgentEvent(
                    sessionId, type = "assistant", text = question,
                    options = result.pendingOptions,
                    trainsOnPrompts = result.trainsOnPrompts,
                    checkpointId = result.checkpointId,
                )
                broadcastAgentEvent(
                    sessionId, type = "done",
                    checkpointId = result.checkpointId,
                )
                AgentTurnOutcome.NeedsInput(question)
            }
            result.finishReason == "error" -> {
                val message = result.text.ifBlank {
                    "The task did not succeed — please try again."
                }
                broadcastAgentEvent(
                    sessionId, type = "error", text = message,
                    trainsOnPrompts = result.trainsOnPrompts,
                )
                broadcastAgentEvent(sessionId, type = "done")
                AgentTurnOutcome.Failed(capChars(message, 300))
            }
            result.finishReason in
                AgentEngine.INCOMPLETE_FINISH_REASONS ||
                (result.finishReason == "duplicate" &&
                    result.isError) -> {
                // Incomplete finish (loop / rounds / deadline /
                // truncation / tool timeout): NOT Done. The
                // PendingTurn and checkpoint are retained so
                // the resume notification can re-run this job
                // under a continuation identity; clearing
                // either here would lose the work.
                val message = result.text.trim().ifBlank {
                    "Work paused incomplete — tap resume to " +
                        "continue."
                }
                broadcastAgentEvent(
                    sessionId, type = "error", text = message,
                    trainsOnPrompts = result.trainsOnPrompts,
                )
                broadcastAgentEvent(sessionId, type = "done")
                if (result.toolCalls.isNotEmpty()) {
                    broadcastPreviewRefresh()
                }
                AgentTurnOutcome.Incomplete(
                    capChars(message, 300),
                    finishReason = result.finishReason,
                )
            }
            else -> {
                // Done: the persisted turn has served its purpose. Failed
                // and NeedsInput keep theirs (resume tap / next answer).
                PendingTurnStore.clearIfMatches(
                    this, sessionId, pending.text, pending.sendId,
                    jobId = job.jobId,
                )
                // Clean finish: clear the workspace/sidecar/global
                // checkpoint marks. NeedsInput and error keep theirs
                // (answer / resume still owed).
                runCatching { chatSync.clearCheckpoint(sessionId) }
                // Blank text still broadcasts when the training-lane
                // label must show (chip-only bubble in MainActivity).
                if (result.text.isNotBlank() || result.trainsOnPrompts) {
                    broadcastAgentEvent(
                        sessionId, type = "assistant", text = result.text,
                        trainsOnPrompts = result.trainsOnPrompts,
                        checkpointId = result.checkpointId,
                    )
                }
                broadcastAgentEvent(
                    sessionId, type = "done",
                    checkpointId = result.checkpointId,
                )
                if (result.toolCalls.isNotEmpty()) broadcastPreviewRefresh()
                AgentTurnOutcome.Done(
                    capChars(result.text.trim(), 200)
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
                    runCatching { progress(event.text) }
                    broadcastAgentEvent(sessionId, type = "status", text = event.text)
                }
            }
            AgentEvent.Type.TOOL_STARTED, AgentEvent.Type.TOOL_FINISHED -> {
                val call = event.toolCall
                val title = event.text.ifBlank { call?.name ?: "Working…" }
                runCatching { progress(title) }
                val detail = toolBroadcastDetail(call)
                broadcastAgentEvent(
                    sessionId, type = "tool", text = title, title = title,
                    stepId = call?.id,
                    status = toolBroadcastStatus(
                        event.type == AgentEvent.Type.TOOL_STARTED,
                        call?.status,
                    ),
                    detail = detail.detail,
                    toolName = detail.toolName,
                    arguments = detail.arguments,
                    result = detail.result,
                    error = detail.error,
                    diff = detail.diff,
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

    /**
     * Rich live reply: pending question + options reach the bridge,
     * and the chat bubble gets the same training-lane label /
     * options / error state as a typed turn (audit M1) via
     * [pendingLiveReplyMeta], consumed by the listener's onReply.
     * Tool chips broadcast finished/failed like the typed path, and
     * markDirty runs in a finally so an exception cannot skip sync.
     */
    private suspend fun liveReplyRich(
        spoken: String,
        progress: (String) -> Unit = {},
        // Non-null only on the Gemini Live run_agent_task path,
        // where [spoken] is model-authored: the final user
        // transcript, and the only text browser intent may be
        // detected on. Tap-to-talk leaves it null ([spoken] is
        // the user's own recognized words).
        browserIntentText: String? = null,
    ): LiveCallReply {
        val sessionId = callSessionId()
        // Same GENERAL-build upgrade as typed turns.
        val mode = AgentEngine.effectiveMode(
            Prefs.get(this).agentMode, spoken,
        )
        // Same scaffold/preload seeding as a typed build turn.
        val scaffoldSuffix = buildScaffoldSuffix(
            sessionId, mode, spoken,
        )
        // Engine construction inside the try: a wiring/router throw
        // here used to escape to the bridge with no spoken error and
        // no chat bubble, unlike every other live-turn failure.
        var engine: AgentEngine? = null
        var liveTurnId: String? = null
        try {
            val liveEngine = newEngine(
                sessionId, mode, spoken = true, userText = spoken,
            )
            engine = liveEngine
            liveTurnId = liveClientTurnId(sessionId, spoken)
            registerActiveEngine(sessionId, liveEngine, EngineKind.LIVE)
            val result = liveEngine.runTurn(
                TurnRequest(
                    sessionId = sessionId,
                    userText = spoken,
                    history = sessionStore.messages(sessionId).takeLast(40),
                    mode = mode,
                    // Spoken turn: destructive/external actions keep
                    // their confirmation gate (no screen review).
                    spoken = true,
                    clientTurnId = liveTurnId,
                    preAuthorizedProjectEdits =
                        consumeLivePreAuthorizedEdits(sessionId),
                    // Same honest capability notes as a typed turn
                    // (image mode must say so on voice turns too).
                    systemPrompt = systemPromptWithScaffold(
                        mode, scaffoldSuffix,
                    ),
                    persist = true,
                    browserIntentText = browserIntentText,
                ),
            ) { event ->
                // Progress feeds the bridge, so the user can ask by
                // voice what the agent is doing right now.
                if (event.text.isNotBlank() &&
                    (event.type == AgentEvent.Type.STATUS ||
                        event.type == AgentEvent.Type.TOOL_STARTED)
                ) {
                    runCatching { progress(event.text) }
                }
                if (event.type == AgentEvent.Type.TOOL_STARTED ||
                    event.type == AgentEvent.Type.TOOL_FINISHED
                ) {
                    val call = event.toolCall
                    val title = event.text.ifBlank { call?.name ?: "" }
                    if (title.isNotBlank()) {
                        val detail = toolBroadcastDetail(call)
                        broadcastAgentEvent(
                            sessionId, type = "tool", text = title,
                            title = title, stepId = call?.id,
                            status = toolBroadcastStatus(
                                event.type ==
                                    AgentEvent.Type.TOOL_STARTED,
                                call?.status,
                            ),
                            detail = detail.detail,
                            toolName = detail.toolName,
                            arguments = detail.arguments,
                            result = detail.result,
                            error = detail.error,
                            diff = detail.diff,
                        )
                    }
                }
            }
            val isError = (result.finishReason == "error" ||
                result.finishReason in
                AgentEngine.INCOMPLETE_FINISH_REASONS ||
                (result.finishReason == "duplicate" &&
                    result.isError)) &&
                result.pendingQuestion == null
            if (!isError && result.pendingQuestion == null) {
                runCatching { chatSync.clearCheckpoint(sessionId) }
            }
            if (isError) {
                // Terminal error/incomplete: a retry of the same
                // utterance must run fresh, not replay the stored
                // failure for the rest of the 90s dedupe window.
                clearLiveTurnDedupe(sessionId, spoken, liveTurnId)
            }
            val replyText = result.pendingQuestion
                ?: result.text.ifBlank {
                    "দুঃখিত, উত্তর পাওয়া যায়নি। আবার বলুন।"
                }
            pendingLiveReplyMeta.offer(LiveReplyMeta(
                sessionId = sessionId,
                text = replyText,
                options = result.pendingOptions,
                trainsOnPrompts = result.trainsOnPrompts,
                isError = isError,
                atMs = System.currentTimeMillis(),
                checkpointId = result.checkpointId,
            ))
            // Full reply returns to the bridge: chat gets it whole
            // via onReply, TTS speaks only the short summary.
            return LiveCallReply(
                text = replyText,
                questionPending = result.pendingQuestion != null,
                pendingOptions = result.pendingOptions,
            )
        } catch (e: CancellationException) {
            clearLiveTurnDedupe(sessionId, spoken, liveTurnId)
            throw e
        } catch (e: Exception) {
            clearLiveTurnDedupe(sessionId, spoken, liveTurnId)
            val message = "দুঃখিত, কাজটি হয়নি। আবার বলুন।"
            pendingLiveReplyMeta.offer(LiveReplyMeta(
                sessionId = sessionId,
                text = message,
                options = emptyList(),
                trainsOnPrompts = false,
                isError = true,
                atMs = System.currentTimeMillis(),
            ))
            return LiveCallReply(text = message)
        } finally {
            engine?.let { unregisterActiveEngine(sessionId, it) }
            runCatching { chatSync.markDirty(sessionId) }
            broadcastSessionsChanged()
        }
    }

    private fun registerActiveEngine(
        sessionId: String,
        engine: AgentEngine,
        kind: EngineKind,
    ) = Companion.registerActiveEngine(sessionId, engine, kind)

    private fun unregisterActiveEngine(sessionId: String, engine: AgentEngine) =
        Companion.unregisterActiveEngine(sessionId, engine)

    private fun callSessionId(): String =
        activeCallSessionId?.takeIf { it.isNotBlank() }
            ?: Prefs.get(this).activeSessionId.takeIf { it.isNotBlank() }
            ?: DEFAULT_CALL_SESSION_ID

    // ---------------------------------------------------------------- engine

    private fun newEngine(
        sessionId: String,
        mode: AgentMode,
        spoken: Boolean = false,
        userText: String = "",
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
                // Site routing: the cheap chain serves chat and
                // the execution rounds of the tool loop; Hydrogen
                // is only for the plan step (CODING round 1),
                // planning / review, and debugging escalation
                // (Providers.loopTaskClass, net H2). CODER mode
                // picks the toolset, not the tier — the prompt
                // decides, so "hi" in the default coder mode is
                // casual chat (cheap), a build ask is CODING, and
                // a plan/review ask is PLANNING.
                taskClass = if (spoken) {
                    spokenTaskClass(mode, userText)
                } else when (mode) {
                    AgentMode.SEARCH -> TaskClass.CHEAP
                    AgentMode.CODER -> Providers.classifyPrompt(userText)
                    else -> TaskClass.CHAT
                },
                preferFree = freeLanes.preferFree,
                allowKeyless = freeLanes.allowKeyless,
                // Header model-selector pin (Auto = null): tried
                // first, normal chain still falls back. A live-call
                // pin yields null here — it only orders live calls
                // (ModelCatalog.liveCallOrder).
                explicitModel = ModelCatalog.chatPin(
                    Prefs.get(this).pinnedModelProvider,
                    Prefs.get(this).pinnedModelId,
                ),
                // Parity I: persona + standing custom
                // instruction ride every non-casual turn; the
                // engine composes them (and this chat's memory
                // notes from workspaceStore) into the system
                // prompt. Blank prefs inject nothing.
                assistantName = Prefs.get(this).assistantName,
                customInstruction = Prefs.get(this).customInstruction,
            ),
            workspaceStore = workspaceStore,
        )
    }

    /**
     * Through Wiring's snapshot cache (audit M4): the per-provider
     * `keyPool.hasUsable` decrypt-all on every engine construction
     * is gone; this reuses the candidate snapshot the Router is
     * about to read.
     */
    private fun hasUsableOwnKey(): Boolean =
        Wiring.hasUsableOwnKey(keyStore, keyPool)

    private fun agentModeOf(mode: String): AgentMode = when (mode) {
        MainActivity.MODE_GENERAL -> AgentMode.GENERAL
        MainActivity.MODE_IMAGE -> AgentMode.IMAGE
        MainActivity.MODE_SEARCH -> AgentMode.SEARCH
        else -> AgentMode.CODER
    }

    /**
     * Build-turn preparation (chat/BuildScaffold.kt): seeds the
     * deterministic React+TS+Tailwind scaffold (plain HTML only
     * on an explicit ask / existing HTML project), preloads the
     * top-3 matching skills + frontend-developer, and persists
     * PLAN.md/tasks.md. Returns the system-prompt suffix, or ""
     * for a non-build turn. Fail-safe: a seeding failure never
     * fails the turn — it proceeds exactly as before.
     */
    private fun buildScaffoldSuffix(
        sessionId: String,
        mode: AgentMode,
        userText: String,
    ): String = runCatching {
        BuildScaffold.prepare(
            files = workspaceStore.ensureWorkspace(sessionId).files,
            prompt = userText,
            mode = mode,
            skillStore = skillStore,
            projectName = sessionId,
        )?.systemPromptSuffix.orEmpty()
    }.getOrDefault("")

    /**
     * The mode's system prompt plus the scaffold suffix. With no
     * suffix this is exactly [systemPromptFor] (null = engine
     * default); with one, the default prompt is made explicit so
     * the suffix has something to append to.
     */
    private fun systemPromptWithScaffold(
        mode: AgentMode,
        scaffoldSuffix: String,
    ): String? = if (scaffoldSuffix.isBlank()) {
        systemPromptFor(mode)
    } else {
        (systemPromptFor(mode)
            ?: AgentEngine.DEFAULT_SYSTEM_PROMPT) + scaffoldSuffix
    }

    /** Mode capability notes appended to the default prompt. */
    private fun systemPromptFor(mode: String): String? =
        systemPromptFor(agentModeOf(mode))

    private fun systemPromptFor(mode: AgentMode): String? = when (mode) {
        // Slice B: generate_image IS advertised in IMAGE mode
        // (ExtraBuildTools.allowedNames) — the old "not available"
        // note contradicted the toolset and made the model refuse
        // work it could do.
        AgentMode.IMAGE -> AgentEngine.DEFAULT_SYSTEM_PROMPT +
            IMAGE_MODE_PROMPT_SUFFIX
        AgentMode.SEARCH -> AgentEngine.DEFAULT_SYSTEM_PROMPT +
            "\n\nSearch mode: use web_search/web_fetch. web_search " +
            "is Google Search grounding only when its result says so " +
            "(user's own Gemini key); a result labelled free search / " +
            "NOT Google Search grounding must be described that way, " +
            "never as grounded. web_fetch may use a labelled Jina AI " +
            "reader fallback. If search/fetch report unavailable, " +
            "say so honestly and do not invent results or sources."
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
        detail: String? = null,
        toolName: String? = null,
        arguments: String? = null,
        result: String? = null,
        error: String? = null,
        diff: String? = null,
        checkpointId: String? = null,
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
                            putExtra(MainActivity.EXTRA_TITLE, capChars(it, 500))
                        }
                        status?.let { putExtra(MainActivity.EXTRA_STATUS, it) }
                        stepId?.let { putExtra(MainActivity.EXTRA_STEP_ID, it) }
                        // Tool detail for the Action history card
                        // (INPUT / RESULT / ERROR boxes): already
                        // capped + redacted by toolBroadcastDetail;
                        // blank fields are omitted, never sent as
                        // empty extras the UI would paint as boxes.
                        detail?.takeIf { it.isNotBlank() }?.let {
                            putExtra(MainActivity.EXTRA_DETAIL, it)
                        }
                        toolName?.takeIf { it.isNotBlank() }?.let {
                            putExtra(MainActivity.EXTRA_TOOL_NAME, it)
                        }
                        arguments?.takeIf { it.isNotBlank() }?.let {
                            putExtra(MainActivity.EXTRA_ARGUMENTS, it)
                        }
                        result?.takeIf { it.isNotBlank() }?.let {
                            putExtra(MainActivity.EXTRA_RESULT, it)
                        }
                        error?.takeIf { it.isNotBlank() }?.let {
                            putExtra(MainActivity.EXTRA_ERROR, it)
                        }
                        diff?.takeIf { it.isNotBlank() }?.let {
                            putExtra(MainActivity.EXTRA_DIFF, it)
                        }
                        checkpointId?.takeIf { it.isNotBlank() }?.let {
                            putExtra(MainActivity.EXTRA_CHECKPOINT_ID, it)
                        }
                        if (options.isNotEmpty()) {
                            putExtra(
                                MainActivity.EXTRA_OPTIONS,
                                options.take(8)
                                    .map { capChars(it, 500) }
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
            // Owner-filtered: another account's chats must not leak
            // into the drawer nudge after an account switch.
            val sessions = chatSync.visibleSessions().take(200).map { session ->
                mapOf(
                    "id" to session.id,
                    "title" to capChars(session.title, 200),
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

        /** Broadcast extra carrying the job id (P5-BG-03 binding). */
        const val EXTRA_JOB_ID = "job_id"

        /** Broadcast/intent extra: user pre-approved project edits. */
        const val EXTRA_PRE_AUTHORIZED_EDITS = "pre_authorized_edits"

        @Volatile
        lateinit var instance: App
            private set

        /**
         * Session the live call belongs to. MainActivity sets this before
         * starting LiveCallService, which ignores the session_id extra.
         */
        @Volatile
        var activeCallSessionId: String? = null

        // Spoken pre-authorisation (chat-engine M4): the
        // approve-edits toggle arms the next LIVE turn for the
        // same chat too, expiring after 30 minutes, consumed by
        // that turn. Without it every background spoken edit was
        // denied UNAVAILABLE with no way to pre-approve.
        private val livePreAuthLock = Any()
        private var livePreAuthSessionId: String? = null
        private var livePreAuthExpiresAtMs: Long = 0L

        fun armLivePreAuthorizedEdits(sessionId: String) {
            if (sessionId.isBlank()) return
            synchronized(livePreAuthLock) {
                livePreAuthSessionId = sessionId
                livePreAuthExpiresAtMs =
                    System.currentTimeMillis() + 30 * 60 * 1000L
            }
        }

        fun disarmLivePreAuthorizedEdits(sessionId: String) {
            synchronized(livePreAuthLock) {
                if (livePreAuthSessionId == sessionId) {
                    livePreAuthSessionId = null
                    livePreAuthExpiresAtMs = 0L
                }
            }
        }

        internal fun consumeLivePreAuthorizedEdits(
            sessionId: String,
        ): Boolean = synchronized(livePreAuthLock) {
            val armed = livePreAuthSessionId == sessionId &&
                System.currentTimeMillis() <= livePreAuthExpiresAtMs
            if (armed) {
                livePreAuthSessionId = null
                livePreAuthExpiresAtMs = 0L
            }
            armed
        }

        // Live-call idempotency (M3d): a bridge retry of the same
        // utterance for the same chat inside the window reuses
        // the turn id, so the engine returns the stored reply
        // instead of re-executing side effects.
        private val liveTurnLock = Any()
        private var lastLiveTurnKey: String? = null
        private var lastLiveTurnId: String? = null
        private var lastLiveTurnAtMs: Long = 0L

        internal fun liveClientTurnId(
            sessionId: String,
            spoken: String,
        ): String = synchronized(liveTurnLock) {
            val key = sessionId + "\n" + spoken.trim()
            val now = System.currentTimeMillis()
            val existing = lastLiveTurnId
            if (existing != null && lastLiveTurnKey == key &&
                now - lastLiveTurnAtMs in 0..90_000L
            ) {
                existing
            } else {
                val fresh = UUID.randomUUID().toString()
                lastLiveTurnKey = key
                lastLiveTurnId = fresh
                lastLiveTurnAtMs = now
                fresh
            }
        }

        /**
         * Drop the live-turn dedupe record after a terminal
         * error/incomplete/cancel, so an immediate retry of the
         * same utterance gets a fresh turn id instead of the
         * stored failure. Only the exact record this turn created
         * is cleared; a newer turn's record is never touched.
         * Successful turns keep the 90s idempotency window.
         */
        internal fun clearLiveTurnDedupe(
            sessionId: String,
            spoken: String,
            turnId: String?,
        ) {
            if (turnId == null) return
            synchronized(liveTurnLock) {
                val key = sessionId + "\n" + spoken.trim()
                if (lastLiveTurnKey == key &&
                    lastLiveTurnId == turnId
                ) {
                    lastLiveTurnKey = null
                    lastLiveTurnId = null
                    lastLiveTurnAtMs = 0L
                }
            }
        }

        private val pendingTurns = PendingTurnQueue()

        /**
         * Cloud restore entry for the sign-in success path
         * (MainActivity calls this, not ChatSync.restoreAll()
         * directly, so restore keeps App's broadcast discipline).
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
            preAuthorizedProjectEdits: Boolean = false,
            jobId: String? = null,
            imageDataUrls: List<String> = emptyList(),
        ) {
            if (sessionId.isBlank() || text.isBlank()) return
            // Queued per session: a rapid second send no longer
            // overwrites the first turn's text (the first job used to
            // run the second message, then the second job failed).
            val queued = pendingTurns.enqueue(
                sessionId,
                PendingTurn(
                    text = text,
                    mode = mode,
                    sendId = sendId,
                    preAuthorizedProjectEdits = preAuthorizedProjectEdits,
                    imageDataUrls = imageDataUrls,
                ),
            )
            // Persist text+mode synchronously: if the process dies before
            // or during the turn, resume-after-death re-runs this exact
            // turn instead of failing with "বার্তাটি পাওয়া যায়নি".
            // A deduped broadcast twin must not re-persist: the first
            // stash already did, and re-saving after the runner cleared
            // it would resurrect a finished turn.
            if (queued) {
                runCatching {
                    PendingTurnStore.save(
                        instance, sessionId, text, mode, sendId,
                        preAuthorizedProjectEdits, jobId = jobId,
                    )
                }
            }
        }

        /**
         * KeysUi/health re-enable must ALSO clear the Router's
         * per-key + per-model parks (net pass-4 H1), or the pool
         * offers the key and the Router still refuses to send it.
         * KeysUi and ApiHealthChecker call this right after their
         * pool re-enable / test-success writes.
         */
        fun reEnableRouterKey(keyId: String) {
            if (::instance.isInitialized) {
                runCatching { instance.router.reEnableKey(keyId) }
            }
        }

        /**
         * Pass-5 M4 (auth/keys): key test / health success. Clears
         * the Router disabled flag + key-level park but keeps
         * per-model quota parks, so a daily-exhausted key the pool
         * deliberately keeps parked is not immediately re-sent.
         * KeysUi test-success and ApiHealthChecker revive call
         * this; manual re-enable keeps [reEnableRouterKey].
         */
        fun clearRouterKeyDisabledOnly(keyId: String) {
            if (::instance.isInitialized) {
                runCatching { instance.router.clearDisabledOnly(keyId) }
            }
        }

        /**
         * Broadcast/compare send (features/FeaturesUi): ONE
         * text-only prompt to ONE explicitly chosen target via
         * the shared Router singleton — never AgentEngine, no
         * tools, no chat history, no files. [Router.chat] runs
         * with `explicitOnly = true`, so the candidate list is
         * the chosen pin alone and nothing in this app falls
         * back to another lane or account. Key rotation within
         * that same provider/model still applies (bounded by
         * [maxAttempts]).
         *
         * One exception the caller must surface honestly: a
         * site-free pin (`free:<lane>`) is served by the site
         * server, which may answer from a different upstream
         * lane than the one requested. The returned
         * [RoutedResult] provider/model is the lane that
         * ACTUALLY answered — label answers from that, never
         * from the requested pin alone.
         */
        suspend fun broadcastChat(
            prompt: String,
            target: ModelRef,
            deadlineMs: Long = 75_000L,
            maxAttempts: Int = 8,
        ): RoutedResult {
            check(::instance.isInitialized) {
                "App is not ready yet — try again in a moment."
            }
            val budgetMs = deadlineMs.coerceIn(5_000L, 90_000L)
            return instance.router.chat(
                task = TaskClass.CHAT,
                messages = listOf(ChatMessage.user(prompt)),
                tools = emptyList(),
                explicit = target,
                preferFree = false,
                allowKeyless = true,
                maxAttempts = maxAttempts.coerceIn(1, 16),
                totalDeadlineMs = budgetMs,
                idleDeadlineMs = budgetMs,
                explicitOnly = true,
            )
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

        /**
         * Drop EVERY stashed turn for a session (chat cancelled or
         * deleted): queued sends for a gone chat must never run.
         * Dedupe records stay, so a late broadcast twin cannot
         * resurrect a deleted chat's turn. The persisted slot for
         * the session goes too.
         */
        fun clearPendingTurn(sessionId: String) {
            pendingTurns.removeAll(sessionId)
            if (::instance.isInitialized) {
                runCatching { PendingTurnStore.clear(instance, sessionId) }
            }
        }

        // ---- active engines (Stop -> engine.cancel()/isRunning) ----

        private val activeEngines = ActiveEngineRegistry<AgentEngine>(
            isRunning = { it.isRunning },
            cancel = { it.cancel() },
        )

        internal fun registerActiveEngine(
            sessionId: String,
            engine: AgentEngine,
            kind: EngineKind,
        ) = activeEngines.register(sessionId, engine, kind)

        internal fun unregisterActiveEngine(
            sessionId: String,
            engine: AgentEngine,
        ) = activeEngines.unregister(sessionId, engine)

        /**
         * Cancel the running engine turn(s) for a chat directly.
         * The service STOP still runs for queue/checkpoint cleanup;
         * this makes Stop bite even if the service state lags.
         * [kind] scopes the cancel: ending a call must not cancel a
         * typed background turn in the same chat, and the typed Stop
         * must not cancel a voice turn (audit M2). Null (chat
         * delete) cancels both. True when an engine was running.
         */
        fun cancelActiveEngine(
            sessionId: String,
            kind: EngineKind? = null,
        ): Boolean = activeEngines.cancel(sessionId, kind)

        /** True while an engine turn for this chat is running. */
        fun isEngineRunning(
            sessionId: String,
            kind: EngineKind? = null,
        ): Boolean = activeEngines.isRunning(sessionId, kind)
    }
}

/** A typed message waiting for its AgentWorkService job to consume it. */
internal data class PendingTurn(
    val text: String,
    val mode: String,
    /** Per-send id when the sender supplies one; dedupe key. */
    val sendId: String? = null,
    /** User pre-approved project edits for this turn. */
    val preAuthorizedProjectEdits: Boolean = false,
    /** Optional in-memory JPEG data URLs (never persisted to SharedPreferences). */
    val imageDataUrls: List<String> = emptyList(),
)

/**
 * Chat-bubble metadata for one rich live reply (audit M1):
 * LiveCallReply (bg/) carries only text/question/options, so the
 * training-lane label and error state travel through App's stash
 * to the listener's onReply. Pass-4 integration kept this stash:
 * adding fields to LiveCallReply alone cannot retire it, because
 * the listener still receives text only — retiring it needs the
 * listener/service/bridge signatures to carry the reply object.
 */
internal data class LiveReplyMeta(
    val sessionId: String,
    val text: String,
    val options: List<String>,
    val trainsOnPrompts: Boolean,
    val isError: Boolean,
    val atMs: Long,
    val checkpointId: String? = null,
)

/** Which surface a running engine turn belongs to (audit M2). */
enum class EngineKind { TYPED, LIVE }

/**
 * Running engines per session, kind-tagged (audit M1/M2). Register
 * and unregister are atomic per session (both [ConcurrentHashMap]
 * compute, so they serialise on the session bin): a
 * computeIfAbsent-then-put register could put into an inner map a
 * concurrent unregister had just emptied and detached, losing the
 * registration and making the engine invisible to Stop. Generic
 * over the engine type so the registry is unit-testable without
 * constructing an AgentEngine.
 */
internal class ActiveEngineRegistry<T>(
    private val isRunning: (T) -> Boolean,
    private val cancel: (T) -> Unit,
) {
    private val bySession =
        ConcurrentHashMap<String, ConcurrentHashMap<T, EngineKind>>()

    fun register(sessionId: String, engine: T, kind: EngineKind) {
        bySession.compute(sessionId) { _, engines ->
            (engines ?: ConcurrentHashMap()).apply {
                put(engine, kind)
            }
        }
    }

    fun unregister(sessionId: String, engine: T) {
        bySession.compute(sessionId) { _, engines ->
            engines?.apply { remove(engine) }
                ?.takeIf { it.isNotEmpty() }
        }
    }

    /** Cancel running engines for [sessionId]; null kind = both. */
    fun cancel(sessionId: String, kind: EngineKind? = null): Boolean {
        val engines = bySession[sessionId] ?: return false
        var cancelled = false
        for ((engine, engineKind) in engines) {
            if (kind != null && kind != engineKind) continue
            // One engine's isRunning/cancel throwing must not stop
            // the others being cancelled (Stop has to bite).
            val running = runCatching { isRunning(engine) }
                .getOrDefault(false)
            if (running &&
                runCatching { cancel(engine) }.isSuccess
            ) {
                cancelled = true
            }
        }
        return cancelled
    }

    fun isRunning(sessionId: String, kind: EngineKind? = null): Boolean =
        bySession[sessionId]?.any { (engine, engineKind) ->
            (kind == null || kind == engineKind) &&
                runCatching { isRunning(engine) }.getOrDefault(false)
        } == true

    internal fun size(sessionId: String): Int =
        bySession[sessionId]?.size ?: 0
}

/**
 * FIFO stash of rich live-reply metas (audit M7). Overlapping voice
 * turns (barge-in, an onReply that never fires) each keep their own
 * meta; consume removes only the oldest FRESH meta whose text
 * matches, so a mismatch no longer discards another turn's label.
 * Stale metas (>60 s) are pruned on access; the queue is capped.
 */
internal class LiveReplyMetaStash(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val queue = ArrayDeque<LiveReplyMeta>()

    fun offer(meta: LiveReplyMeta) {
        synchronized(lock) {
            pruneLocked()
            queue.addLast(meta)
            while (queue.size > MAX_METAS) queue.removeFirst()
        }
    }

    fun consume(text: String): LiveReplyMeta? = synchronized(lock) {
        pruneLocked()
        val index = queue.indexOfFirst { it.text == text }
        if (index < 0) null else queue.removeAt(index)
    }

    private fun pruneLocked() {
        val now = nowMs()
        // Future atMs (clock moved backwards) is fresh, not stale:
        // pruning it dropped the label of a reply still in flight.
        queue.removeAll { now - it.atMs > FRESH_MS }
    }

    companion object {
        const val FRESH_MS = 60_000L
        const val MAX_METAS = 8
    }
}

/**
 * Resume taps already handled, by job id, with expiry (audit L6):
 * a job cancelled/dequeued before its runner ever ran used to keep
 * its id for the process lifetime, silently ignoring a later resume
 * tap for a re-created checkpoint with that id.
 */
internal class HandledResumeJobs(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val handled = ConcurrentHashMap<String, Long>()

    /** True when this tap is the first handler for [jobId]. */
    fun tryAcquire(jobId: String): Boolean {
        val now = nowMs()
        handled.entries.removeIf { now - it.value > TTL_MS }
        return handled.putIfAbsent(jobId, now) == null
    }

    fun release(jobId: String) {
        handled.remove(jobId)
    }

    companion object {
        const val TTL_MS = 5L * 60L * 1_000L
    }
}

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
 * The last-enqueue record is kept past [poll] only for the twin
 * window, then expired (audit L1: user text must not be retained
 * for the process lifetime in this singleton); send-id records
 * expire after [SEND_ID_RETENTION_MS]. Idle session entries are
 * evicted on every access.
 *
 * One lock guards map + queues together: the previous
 * putIfAbsent-then-synchronize shape let [poll] empty and remove a
 * queue while [enqueue] was about to add to it, silently losing the
 * send. Depth is capped at [MAX_DEPTH]: the oldest turn is dropped
 * and a tombstone is recorded, so the oldest job fails explicitly
 * via [Poll.Dropped] instead of every job shifting by one and the
 * last job re-running the persisted newest text (audit L1). (The
 * persisted PendingTurnStore still holds one slot per session —
 * process death between two rapid sends keeps only the newest;
 * that store lives in bg/ and needs its own queue to close fully.)
 */
internal class PendingTurnQueue(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /** Result of [pollTurn]: a turn, a cap-dropped tombstone, or empty. */
    sealed interface Poll {
        data class Turn(val turn: PendingTurn) : Poll
        data object Dropped : Poll
        data object Empty : Poll
    }

    private val lock = Any()
    private val queues = HashMap<String, ArrayDeque<PendingTurn>>()
    private val lastEnqueue =
        HashMap<String, Pair<PendingTurn, Long>>()
    private val recentSendIds =
        HashMap<String, ArrayDeque<Pair<String, Long>>>()
    // Cap-drop tombstones in drop order, tagged with the dropped
    // turn's sendId (null when unbound). Tagging matters: a bound
    // job polling for a surviving turn must not leave another
    // job's tombstone to fail the NEXT unbound send, and the
    // dropped job itself (bound poll, no match) consumes its own
    // tombstone on its way to the persisted fallback.
    private val droppedTombstones =
        HashMap<String, ArrayDeque<String?>>()

    /** Expire dedupe records and evict idle sessions (audit L1). */
    private fun pruneLocked(now: Long) {
        lastEnqueue.entries.removeIf {
            now - it.value.second > TWIN_WINDOW_MS
        }
        val idIterator = recentSendIds.entries.iterator()
        while (idIterator.hasNext()) {
            val entry = idIterator.next()
            entry.value.removeAll { now - it.second > SEND_ID_RETENTION_MS }
            if (entry.value.isEmpty()) idIterator.remove()
        }
        queues.entries.removeIf { it.value.isEmpty() }
    }

    /** True when [turn] was queued; false when deduped as a twin. */
    fun enqueue(sessionId: String, turn: PendingTurn): Boolean =
        synchronized(lock) {
            val now = nowMs()
            pruneLocked(now)
            val sendId = turn.sendId?.takeIf { it.isNotBlank() }
            if (sendId != null) {
                val seen = recentSendIds.getOrPut(sessionId) { ArrayDeque() }
                if (seen.any { it.first == sendId }) return@synchronized false
                seen.addLast(sendId to now)
                while (seen.size > MAX_DEPTH * 2) seen.removeFirst()
            } else {
                val last = lastEnqueue[sessionId]
                if (last != null &&
                    last.first.text == turn.text &&
                    last.first.mode == turn.mode &&
                    last.first.preAuthorizedProjectEdits ==
                        turn.preAuthorizedProjectEdits &&
                    last.first.imageDataUrls == turn.imageDataUrls &&
                    now - last.second in 0..TWIN_WINDOW_MS
                ) {
                    return@synchronized false
                }
            }
            lastEnqueue[sessionId] = turn to now
            val queue = queues.getOrPut(sessionId) { ArrayDeque() }
            queue.addLast(turn)
            while (queue.size > MAX_DEPTH) {
                val dropped = queue.removeFirst()
                droppedTombstones
                    .getOrPut(sessionId) { ArrayDeque() }
                    .addLast(
                        dropped.sendId?.takeIf { it.isNotBlank() },
                    )
            }
            true
        }

    /**
     * Consume the next job's turn. A pending cap-drop tombstone is
     * consumed first ([Poll.Dropped]) so job/turn alignment holds.
     */
    fun pollTurn(
        sessionId: String,
        expectedSendId: String? = null,
    ): Poll = synchronized(lock) {
        pruneLocked(nowMs())
        // P5-BG-03: a job bound to a sendId gets ITS turn, never
        // the queue head (a newer same-chat send). No match =
        // Empty, so the runner falls back to the persisted
        // per-job entry instead of running the wrong text.
        if (!expectedSendId.isNullOrBlank()) {
            val queue = queues[sessionId]
            val index = queue?.indexOfFirst {
                it.sendId == expectedSendId
            } ?: -1
            if (queue == null || index < 0) {
                // This job's own turn may be the cap-dropped one:
                // consume ITS tombstone so it cannot fail a later
                // send, then Empty -> persisted per-job fallback.
                consumeTombstoneLocked(sessionId, expectedSendId)
                return@synchronized Poll.Empty
            }
            val turn = queue.removeAt(index)
            if (queue.isEmpty()) queues.remove(sessionId)
            return@synchronized Poll.Turn(turn)
        }
        val tombstones = droppedTombstones[sessionId]
        if (!tombstones.isNullOrEmpty()) {
            tombstones.removeFirst()
            if (tombstones.isEmpty()) {
                droppedTombstones.remove(sessionId)
            }
            return@synchronized Poll.Dropped
        }
        val queue = queues[sessionId] ?: return@synchronized Poll.Empty
        val turn = queue.removeFirstOrNull()
            ?: return@synchronized Poll.Empty
        if (queue.isEmpty()) queues.remove(sessionId)
        Poll.Turn(turn)
    }

    /** Drop the tombstone tagged [sendId]; true when one existed. */
    private fun consumeTombstoneLocked(
        sessionId: String,
        sendId: String,
    ): Boolean {
        val tombstones = droppedTombstones[sessionId] ?: return false
        val removed = tombstones.remove(sendId)
        if (tombstones.isEmpty()) droppedTombstones.remove(sessionId)
        return removed
    }

    fun poll(sessionId: String): PendingTurn? =
        (pollTurn(sessionId) as? Poll.Turn)?.turn

    fun size(sessionId: String): Int = synchronized(lock) {
        pruneLocked(nowMs())
        queues[sessionId]?.size ?: 0
    }

    /**
     * Remove one queued turn (failed send); true when removed.
     * With a sendId the match is exact. Without one, the LAST turn
     * with that text is removed — a failed send is the most recent
     * one, and removing the first of two identical sends cleared
     * the wrong turn (audit L1). Callers should pass the sendId.
     */
    fun remove(sessionId: String, text: String, sendId: String?): Boolean =
        synchronized(lock) {
            pruneLocked(nowMs())
            val queue = queues[sessionId]
            val index = when {
                queue == null -> -1
                !sendId.isNullOrBlank() ->
                    queue.indexOfFirst { it.sendId == sendId }
                else -> queue.indexOfLast { it.text == text }
            }
            if (queue == null || index < 0) {
                // Already cap-dropped: clearing its tombstone stops
                // the failed send failing the next one instead.
                return@synchronized !sendId.isNullOrBlank() &&
                    consumeTombstoneLocked(sessionId, sendId)
            }
            queue.removeAt(index)
            if (queue.isEmpty()) queues.remove(sessionId)
            true
        }

    /**
     * P5-BG-15: drop the queued turn bound to [sendId] wherever it
     * sits (rejected/dismissed send). Dedupe records stay, so a
     * late broadcast twin cannot resurrect it.
     */
    fun removeBySendId(sendId: String): Boolean = synchronized(lock) {
        if (sendId.isBlank()) return@synchronized false
        pruneLocked(nowMs())
        for ((sessionId, queue) in queues.entries.toList()) {
            val index = queue.indexOfFirst { it.sendId == sendId }
            if (index >= 0) {
                queue.removeAt(index)
                if (queue.isEmpty()) queues.remove(sessionId)
                return@synchronized true
            }
        }
        // Rejected after a cap-drop: its tombstone goes too, or the
        // next send in that chat fails as cap-dropped.
        var removed = false
        for (sessionId in droppedTombstones.keys.toList()) {
            if (consumeTombstoneLocked(sessionId, sendId)) {
                removed = true
            }
        }
        removed
    }

    /** Drop the head turn only when it carries no send binding. */
    fun removeUnboundHead(sessionId: String): Boolean =
        synchronized(lock) {
            pruneLocked(nowMs())
            val queue = queues[sessionId]
                ?: return@synchronized false
            if (queue.firstOrNull()?.sendId.isNullOrBlank().not()) {
                return@synchronized false
            }
            queue.removeFirstOrNull() ?: return@synchronized false
            if (queue.isEmpty()) queues.remove(sessionId)
            true
        }

    /**
     * Drop every queued turn for a session (cancel/delete). Dedupe
     * records stay, so a late twin cannot resurrect the chat. Drop
     * tombstones go too (audit M8): the cancel that calls this also
     * dequeues the jobs that would have consumed them, so a kept
     * tombstone would fail the user's NEXT send in the chat.
     */
    fun removeAll(sessionId: String): Int = synchronized(lock) {
        pruneLocked(nowMs())
        droppedTombstones.remove(sessionId)
        queues.remove(sessionId)?.size ?: 0
    }

    companion object {
        const val MAX_DEPTH = 16
        const val TWIN_WINDOW_MS = 750L
        const val SEND_ID_RETENTION_MS = 5L * 60L * 1_000L
    }
}

/**
 * IMAGE-mode prompt suffix (Slice B). Must agree with the
 * advertised toolset: IMAGE gets `generate_image`
 * (ExtraBuildTools.allowedNames) plus read/plan tools, so the
 * model is told to use it — never to claim generation is
 * unavailable, and never to claim success without a successful
 * tool result.
 */
internal const val IMAGE_MODE_PROMPT_SUFFIX: String =
    "\n\nImage mode: generate_image IS available in this app. " +
        "When the user asks for an image, call generate_image " +
        "with a detailed prompt (subject, style, colours, " +
        "composition) instead of only describing one; it saves " +
        "the image into the project — tell the user the saved " +
        "path from the tool result and offer a variation. " +
        "Never say image generation is unavailable, and never " +
        "claim an image was made unless generate_image " +
        "succeeded; if it fails, say so honestly in the user's " +
        "language and offer a detailed prompt instead."

/**
 * Model tier for a SPOKEN turn. Spoken used to be forced to CHAT, so
 * "একটা দোকানের ওয়েবসাইট বানাও" on a call ran the cheap chat chain and
 * never Hydrogen, unlike the same typed sentence. Classify spoken
 * exactly like typed in CODER mode (greeting/explain -> CHAT cheap +
 * free lanes first; build -> CODING Hydrogen-first; plan/reason ->
 * PLANNING); SEARCH stays CHEAP, other modes CHAT.
 */
internal fun spokenTaskClass(mode: AgentMode, userText: String): TaskClass =
    when (mode) {
        AgentMode.SEARCH -> TaskClass.CHEAP
        AgentMode.CODER -> Providers.classifyPrompt(userText)
        else -> TaskClass.CHAT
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
    if (text.length <= maxChars.coerceAtLeast(0)) {
        text
    } else {
        capChars(text, maxChars) + "\n\n[Full reply saved in chat]"
    }

/**
 * Cap at [maxChars] without splitting a surrogate pair: a plain
 * take() at an emoji boundary left a lone high surrogate, which
 * corrupts on parcel/UTF-8 encode. Negative caps read as 0
 * (take(negative) throws).
 */
internal fun capChars(text: String, maxChars: Int): String {
    val max = maxChars.coerceAtLeast(0)
    if (text.length <= max) return text
    val cut = if (max > 0 && text[max - 1].isHighSurrogate()) {
        max - 1
    } else {
        max
    }
    return text.substring(0, cut)
}

/**
 * Tool-chip status for the AGENT_EVENT broadcast. The UI vocabulary
 * is running/done/failed/cancelled (anything else renders as
 * running). A CANCELLED tool broadcasts "cancelled" end-to-end so
 * the receiver sets cancelled=true and the card renders
 * ⊘ Cancelled — it must never read as ✕ Failed or ✓ Done.
 */
internal fun toolBroadcastStatus(
    started: Boolean,
    status: ToolCallStatus?,
): String = when {
    started -> "running"
    status == ToolCallStatus.CANCELLED -> "cancelled"
    status == ToolCallStatus.FAILED -> "failed"
    else -> "done"
}

/**
 * Tool detail carried on the AGENT_EVENT broadcast so the live
 * Action history card can paint its INPUT / RESULT / ERROR boxes
 * without waiting for a reload (the receiver used to read
 * EXTRA_DETAIL that no sender ever set, so live steps had no
 * boxes at all). Every field is secret-redacted and capped here,
 * at the broadcast boundary, whatever the engine already did:
 * arguments/result text can echo file contents or page text.
 */
internal data class ToolBroadcastDetail(
    val detail: String = "",
    val toolName: String = "",
    val arguments: String = "",
    val result: String = "",
    val error: String = "",
    val diff: String = "",
)

/** Per-field broadcast caps; the card's box cap is 2,000 chars. */
internal const val TOOL_DETAIL_MAX_CHARS: Int = 500
internal const val TOOL_NAME_MAX_CHARS: Int = 200
internal const val TOOL_FIELD_MAX_CHARS: Int = 2_000

internal fun capRedactedBroadcastField(
    text: String?,
    maxChars: Int,
): String {
    val raw = text?.trim().orEmpty()
    if (raw.isEmpty()) return ""
    return capChars(AgentToolPolicy.redactSecrets(raw), maxChars)
}

/**
 * Map one engine [ToolCall] onto its broadcast detail. The stored
 * result is a `{"result": "…"}` envelope; the card wants the inner
 * text. A failed/cancelled call's text is the ERROR box, never a
 * RESULT; an empty/`{}` argument object is no INPUT box at all.
 */
internal fun toolBroadcastDetail(call: ToolCall?): ToolBroadcastDetail {
    if (call == null) return ToolBroadcastDetail()
    val parsedResult = call.resultJson?.let { Json.parseOrNull(it) }
    val resultText = call.resultJson?.let { raw ->
        val inner = parsedResult?.get("result")
        (inner as? JsonValue.Str)?.value ?: raw
    }
    val diffText = (parsedResult?.get("diff") as? JsonValue.Str)?.value
    val failed = call.status == ToolCallStatus.FAILED ||
        call.status == ToolCallStatus.CANCELLED
    val arguments = call.argumentsJson.trim()
        .takeIf { it.isNotEmpty() && it != "{}" && it != "null" }
    return ToolBroadcastDetail(
        detail = capRedactedBroadcastField(
            call.summary, TOOL_DETAIL_MAX_CHARS,
        ),
        toolName = capRedactedBroadcastField(
            call.name, TOOL_NAME_MAX_CHARS,
        ),
        arguments = capRedactedBroadcastField(
            arguments, TOOL_FIELD_MAX_CHARS,
        ),
        result = if (failed) {
            ""
        } else {
            capRedactedBroadcastField(resultText, TOOL_FIELD_MAX_CHARS)
        },
        error = if (failed) {
            capRedactedBroadcastField(resultText, TOOL_FIELD_MAX_CHARS)
        } else {
            ""
        },
        diff = if (failed) {
            ""
        } else {
            capRedactedBroadcastField(diffText, TOOL_FIELD_MAX_CHARS)
        },
    )
}
