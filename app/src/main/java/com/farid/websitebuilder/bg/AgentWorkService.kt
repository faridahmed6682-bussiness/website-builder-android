package com.farid.websitebuilder.bg

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.annotation.Keep
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.farid.websitebuilder.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

/** One agent turn handed to [AgentWorkService]. IDs only — never payloads. */
data class AgentJob(
    val jobId: String,
    val chatId: String? = null,
    /** Short Bengali label for the progress notification, e.g. the task title. */
    val label: String = "কাজ চলছে…"
)

sealed interface AgentTurnOutcome {
    data class Done(val summary: String) : AgentTurnOutcome
    /** The turn paused for a user decision; surfaced as a high-priority alert. */
    data class NeedsInput(val question: String) : AgentTurnOutcome
    data class Failed(val message: String) : AgentTurnOutcome
}

/**
 * Port the chat/core slice implements with the real AgentEngine.
 * bg/ compiles without depending on chat/; core wires this at app start:
 * `AgentEngineBridge.runner = AgentTurnRunner { job, progress -> engine.runTurn(...) }`
 */
fun interface AgentTurnRunner {
    suspend fun runTurn(job: AgentJob, onProgress: (String) -> Unit): AgentTurnOutcome
}

object AgentEngineBridge {
    @Volatile
    var runner: AgentTurnRunner? = null
}

/** UI-observable state of the background agent service. */
data class AgentWorkUiState(
    val running: Boolean = false,
    val jobId: String? = null,
    val chatId: String? = null,
    val statusText: String = ""
)

/**
 * Persisted checkpoint so a killed process / reboot can offer resume (R5 §4).
 * SharedPreferences is enough: jobId + state + timestamps, no payloads.
 */
object AgentCheckpoint {
    private const val PREFS = "agent_work_checkpoint"
    const val STATE_RUNNING = "running"
    const val STATE_NEEDS_INPUT = "needs_input"
    const val STATE_INTERRUPTED = "interrupted"

    data class Checkpoint(
        val jobId: String,
        val chatId: String?,
        val label: String,
        val state: String,
        val updatedAtMs: Long
    )

    fun save(context: Context, job: AgentJob, state: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("jobId", job.jobId)
            .putString("chatId", job.chatId)
            .putString("label", job.label)
            .putString("state", state)
            .putLong("updatedAtMs", System.currentTimeMillis())
            .apply()
    }

    fun load(context: Context): Checkpoint? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val jobId = prefs.getString("jobId", null) ?: return null
        return Checkpoint(
            jobId = jobId,
            chatId = prefs.getString("chatId", null),
            label = prefs.getString("label", "কাজ চলছে…") ?: "কাজ চলছে…",
            state = prefs.getString("state", STATE_INTERRUPTED) ?: STATE_INTERRUPTED,
            updatedAtMs = prefs.getLong("updatedAtMs", 0L)
        )
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}

/**
 * Persisted pending turn (text + mode) per chat, for resume-after-death.
 *
 * The in-memory stash in core/App dies with the process, and [AgentJob] /
 * [AgentCheckpoint] deliberately carry ids only — so a killed turn could
 * offer "resume" with nothing to resume. This store is the missing half:
 * written synchronously (`commit`, not `apply`) when the user sends, read
 * back by the runner when the memory stash is gone, and cleared only when
 * the turn finishes Done or the user stops it on purpose. A Failed /
 * timed-out / killed turn keeps its text so the resume tap can re-run it.
 * One entry per chat (a newer send overwrites); text is capped so a huge
 * attachment prompt cannot bloat SharedPreferences — over-cap turns stay
 * memory-only and resume then fails honestly instead of truncating.
 */
object PendingTurnStore {
    private const val PREFS = "pending_turns"
    private const val KEY_MAP = "turns_json"
    private const val MAX_TEXT_CHARS = 100_000

    data class StoredTurn(val text: String, val mode: String)

    @Synchronized
    fun save(context: Context, sessionId: String, text: String, mode: String) {
        if (sessionId.isBlank() || text.isBlank() || text.length > MAX_TEXT_CHARS) return
        val map = loadMap(context)
        map.put(
            sessionId,
            JSONObject().put("text", text).put("mode", mode),
        )
        writeMap(context, map)
    }

    @Synchronized
    fun load(context: Context, sessionId: String): StoredTurn? {
        val entry = loadMap(context).optJSONObject(sessionId) ?: return null
        val text = entry.optString("text")
        if (text.isBlank()) return null
        return StoredTurn(text, entry.optString("mode", "coder"))
    }

    @Synchronized
    fun clear(context: Context, sessionId: String?) {
        if (sessionId.isNullOrBlank()) return
        val map = loadMap(context)
        if (map.has(sessionId)) {
            map.remove(sessionId)
            writeMap(context, map)
        }
    }

    /** Clear only if the stored text is still [text] — a newer send for the
     *  same chat (queued behind this turn) must survive this turn ending. */
    @Synchronized
    fun clearIfMatches(context: Context, sessionId: String, text: String) {
        if (load(context, sessionId)?.text == text) clear(context, sessionId)
    }

    private fun loadMap(context: Context): JSONObject {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MAP, null) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    private fun writeMap(context: Context, map: JSONObject) {
        // commit(): apply() is async and a kill right after send would
        // lose exactly the turn this store exists to save.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MAP, map.toString())
            .commit()
    }
}

/**
 * dataSync foreground service that runs one AgentEngine turn while the user
 * leaves the app / turns the screen off (R5 §4).
 *
 * Started ONLY from visible UI (or a notification action) via [start];
 * never from boot, a timer, or a socket event. START_NOT_STICKY: a killed
 * stream cannot resume itself — [AgentCheckpoint] + the resume notification
 * (see BootReceiver) is the recovery path. Idle = stopped.
 */
class AgentWorkService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var turnJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var currentJob: AgentJob? = null
    /** Jobs started while a turn is already running; run in order after it. */
    private val pendingJobs = ArrayDeque<AgentJob>()
    /**
     * Bumped whenever the active turn is superseded (stop / timeout / next
     * job). A cancelled runner that still returns an outcome must not post
     * a done alert or resurrect a checkpoint after the user stopped it.
     */
    @Volatile private var generation = 0
    /** Most recent startId; stopSelf must use it or the FGS never stops. */
    @Volatile private var latestStartId = 0
    /**
     * Serialises start/stop/timeout decisions (main thread) against the
     * finish() tail (IO thread): without it a start command landing while
     * finish() is between "no queued job" and stopSelf() could be queued
     * into, or run on, a service finish() then stops. Lock order is
     * always stateLock -> pendingJobs.
     */
    private val stateLock = Any()
    private var lastNotifyAtMs = 0L
    private val wakeHandler = Handler(Looper.getMainLooper())
    /**
     * Periodic wake-lock renewal. Progress callbacks renew the timed lock,
     * but a long silent tool call (build verify, browser) emits none for
     * longer than [WAKE_LOCK_TIMEOUT_MS] and the CPU would nap mid-turn.
     * Renew on a timer at half the timeout while a turn is active instead
     * of relying on progress arriving in time.
     */
    private val wakeRenewal = object : Runnable {
        override fun run() {
            if (turnJob?.isActive != true) return
            acquireWakeLock()
            wakeHandler.postDelayed(this, WAKE_LOCK_RENEW_MS)
        }
    }

    private fun startWakeLockRenewal() {
        wakeHandler.removeCallbacks(wakeRenewal)
        wakeHandler.postDelayed(wakeRenewal, WAKE_LOCK_RENEW_MS)
    }

    private fun stopWakeLockRenewal() {
        wakeHandler.removeCallbacks(wakeRenewal)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        synchronized(stateLock) { onStartCommandLocked(intent, flags, startId) }

    private fun onStartCommandLocked(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            // STOP is only ever sent via startService / a notification
            // PendingIntent, never startForegroundService, so there is no
            // promotion contract to honour — promoting first would flash a
            // "working" notification for a service that is ending.
            ACTION_STOP -> stopTurn(userStopped = true)
            ACTION_START, null -> {
                val job = intent?.let { jobFromIntent(it) } ?: currentJob
                // Persist text+mode for resume-after-death before anything
                // can kill us (promotion refusal checkpoints interrupted,
                // and its resume tap needs the turn). No-op when the
                // sender carried no payload (resume re-start).
                val payloadText = intent?.getStringExtra(EXTRA_TEXT)
                val payloadChat = job?.chatId
                if (!payloadText.isNullOrBlank() && !payloadChat.isNullOrBlank()) {
                    PendingTurnStore.save(
                        this, payloadChat, payloadText,
                        intent.getStringExtra(EXTRA_MODE) ?: "coder",
                    )
                }
                // startForeground first: a service started with
                // startForegroundService must promote within ~5s or the
                // system kills it. While a turn runs, keep showing THAT
                // job, not the newly queued one.
                val shown = currentJob ?: job
                if (!promoteToForeground(shown, shown?.label ?: getString(R.string.agent_working))) {
                    if (turnJob?.isActive == true) {
                        // Already foreground with a running turn: a failed
                        // notification refresh must not kill it. Queue and go.
                        if (job != null) {
                            synchronized(pendingJobs) {
                                if (job.jobId != currentJob?.jobId &&
                                    pendingJobs.none { it.jobId == job.jobId }
                                ) pendingJobs.addLast(job)
                            }
                        }
                        return START_NOT_STICKY
                    }
                    // Promotion refused (e.g. Android 15 dataSync budget
                    // exhausted): checkpoint so the user gets a resume
                    // prompt instead of a crash or a silently lost job.
                    job?.let {
                        AgentCheckpoint.save(this, it, AgentCheckpoint.STATE_INTERRUPTED)
                        Notifications.notifySafe(
                            this, Notifications.doneId(it.jobId),
                            Notifications.resumeNotification(this, it.jobId, it.chatId)
                        )
                    }
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                when {
                    job == null -> {
                        // Null intent / no job: nothing legal to resume here.
                        stopForegroundCompat()
                        stopSelf(startId)
                    }
                    turnJob?.isActive == true -> {
                        // A second message while a turn runs must queue, not
                        // overwrite currentJob and vanish — previously the
                        // first turn's stopSelf(oldStartId) then never
                        // stopped the service, leaving a stuck FGS.
                        synchronized(pendingJobs) {
                            if (job.jobId != currentJob?.jobId &&
                                pendingJobs.none { it.jobId == job.jobId }
                            ) {
                                pendingJobs.addLast(job)
                            }
                        }
                    }
                    else -> runTurn(job)
                }
            }
            else -> {
                // Unknown action: never sit in the foreground doing nothing.
                if (turnJob?.isActive != true) stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun runTurn(job: AgentJob) {
        currentJob = job
        val gen = ++generation
        val runner = AgentEngineBridge.runner
        if (runner == null) {
            finish(
                job, gen,
                AgentTurnOutcome.Failed("সহকারী এখনো তৈরি হয়নি — অ্যাপ খুলে আবার চেষ্টা করুন।")
            )
            return
        }
        AgentCheckpoint.save(this, job, AgentCheckpoint.STATE_RUNNING)
        _state.value = AgentWorkUiState(true, job.jobId, job.chatId, job.label)
        acquireWakeLock()
        startWakeLockRenewal()

        turnJob = scope.launch {
            val outcome = try {
                runner.runTurn(job) { status -> onProgress(job, gen, status) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AgentTurnOutcome.Failed(
                    e.message?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.error_generic)
                )
            }
            finish(job, gen, outcome)
        }
    }

    private fun onProgress(job: AgentJob, gen: Int, status: String) {
        if (gen != generation) return // superseded turn; stay silent
        _state.value = AgentWorkUiState(true, job.jobId, job.chatId, status)
        acquireWakeLock() // renew the timed lock while chunks keep arriving
        val now = System.currentTimeMillis()
        if (now - lastNotifyAtMs < NOTIFY_THROTTLE_MS) return
        lastNotifyAtMs = now
        Notifications.notifyForegroundSafe(
            this, Notifications.ID_AGENT_WORK,
            Notifications.agentWorkNotification(this, status, job.chatId, stopPendingIntent())
        )
    }

    private fun finish(job: AgentJob, gen: Int, outcome: AgentTurnOutcome) {
        if (gen != generation) return // stopped/timed out meanwhile
        // Capture the startId this finish belongs to NOW. Reading
        // latestStartId at stop time raced a start command that landed
        // while finishing: stopSelf(that newer id) killed the service
        // under the just-queued/just-started job.
        val startIdAtFinish = latestStartId
        val generationAtFinish = gen
        stopWakeLockRenewal() // tail's runTurn(next) restarts it if queued
        releaseWakeLock()
        _state.value = AgentWorkUiState(running = false, jobId = job.jobId, chatId = job.chatId)
        when (outcome) {
            is AgentTurnOutcome.Done -> {
                AgentCheckpoint.clear(this)
                Notifications.notifySafe(
                    this, Notifications.doneId(job.jobId),
                    Notifications.agentDoneNotification(
                        this, job.jobId, job.chatId,
                        getString(R.string.notif_agent_done_title), outcome.summary
                    )
                )
            }
            is AgentTurnOutcome.NeedsInput -> {
                AgentCheckpoint.save(this, job, AgentCheckpoint.STATE_NEEDS_INPUT)
                Notifications.notifySafe(
                    this, Notifications.doneId(job.jobId),
                    Notifications.agentDoneNotification(
                        this, job.jobId, job.chatId,
                        getString(R.string.ask_question_title), outcome.question,
                        needsInput = true
                    )
                )
            }
            is AgentTurnOutcome.Failed -> {
                AgentCheckpoint.save(this, job, AgentCheckpoint.STATE_INTERRUPTED)
                Notifications.notifySafe(
                    this, Notifications.doneId(job.jobId),
                    Notifications.agentDoneNotification(
                        this, job.jobId, job.chatId,
                        getString(R.string.notif_agent_failed_title), outcome.message
                    )
                )
            }
        }
        // Tail under stateLock so a start command cannot interleave
        // between dequeuing and the stop decision (see stateLock).
        synchronized(stateLock) {
            // Superseded while finishing (stop / timeout / a newer turn
            // already running): that path owns the service now — do not
            // clear its job, dequeue its queue, or stop it.
            if (generation != generationAtFinish) return
            currentJob = null
            turnJob = null
            while (true) {
                val next = synchronized(pendingJobs) {
                    pendingJobs.removeFirstOrNull()
                }
                if (next == null) break
                // Queued while this turn ran (possibly by a start command
                // that landed during finish): stay foreground, run it now.
                if (promoteToForeground(next, next.label)) {
                    runTurn(next)
                    return
                }
                AgentCheckpoint.save(this, next, AgentCheckpoint.STATE_INTERRUPTED)
                Notifications.notifySafe(
                    this, Notifications.doneId(next.jobId),
                    Notifications.resumeNotification(this, next.jobId, next.chatId)
                )
                // Promotion refused for that job; try the next queued
                // one, else fall through to the stop decision.
            }
            // Stop only if nothing newer arrived while finishing. If a
            // start command landed meanwhile (latestStartId moved) it
            // has already queued (handled above), started a turn
            // (generation check above), or stopped/checkpointed itself —
            // stopping here with its startId would kill that work.
            if (generation == generationAtFinish &&
                latestStartId == startIdAtFinish
            ) {
                stopForegroundCompat()
                stopSelf(startIdAtFinish)
            }
        }
    }

    private fun stopTurn(userStopped: Boolean) {
        synchronized(stateLock) { stopTurnLocked(userStopped) }
    }

    private fun stopTurnLocked(userStopped: Boolean) {
        generation++ // a late outcome from the cancelled runner is ignored
        turnJob?.cancel()
        turnJob = null
        val queuedChats = synchronized(pendingJobs) {
            pendingJobs.map { it.chatId }.also { pendingJobs.clear() }
        }
        stopWakeLockRenewal()
        releaseWakeLock()
        if (userStopped) {
            // User stopped it on purpose: no resume prompt afterwards, and
            // the persisted turn must not resurrect on a later resume tap.
            AgentCheckpoint.clear(this)
            PendingTurnStore.clear(this, currentJob?.chatId)
            queuedChats.forEach { PendingTurnStore.clear(this, it) }
        }
        currentJob = null
        _state.value = AgentWorkUiState(running = false)
        stopForegroundCompat()
        stopSelf()
    }

    /**
     * Android 15 dataSync budget (6h/24h while backgrounded) exhausted.
     * Checkpoint, offer resume via notification, stop within seconds (R5 §4).
     *
     * NOTE: compileSdk is 34, where Service.onTimeout(Int, Int) does not exist
     * yet, so this cannot carry `override`. The runtime (API 35+) dispatches
     * virtually by name+descriptor, and @Keep stops R8 renaming it. When
     * compileSdk moves to 35, add `override` here.
     */
    @Keep
    fun onTimeout(startId: Int, @Suppress("UNUSED_PARAMETER") fgsType: Int) {
        handleTimeout()
    }

    /** API 34 shortService timeout hook; same handling, harmless if unused. */
    override fun onTimeout(startId: Int) {
        handleTimeout()
    }

    private fun handleTimeout() {
        synchronized(stateLock) { handleTimeoutLocked() }
    }

    private fun handleTimeoutLocked() {
        val job = currentJob
        generation++
        turnJob?.cancel()
        turnJob = null
        synchronized(pendingJobs) { pendingJobs.clear() }
        stopWakeLockRenewal()
        releaseWakeLock()
        if (job != null) {
            AgentCheckpoint.save(this, job, AgentCheckpoint.STATE_INTERRUPTED)
            Notifications.notifySafe(
                this, Notifications.doneId(job.jobId),
                Notifications.resumeNotification(this, job.jobId, job.chatId)
            )
        }
        currentJob = null
        _state.value = AgentWorkUiState(running = false)
        stopForegroundCompat()
        stopSelf()
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            generation++ // a finish() tail still in flight must not stop/restart anything
            turnJob?.cancel()
            stopWakeLockRenewal()
            releaseWakeLock()
            scope.cancel()
            _state.value = AgentWorkUiState(running = false)
        }
        super.onDestroy()
    }

    /** False when Android refuses promotion; caller must stop, not crash. */
    private fun promoteToForeground(job: AgentJob?, status: String): Boolean {
        Notifications.ensureChannels(this)
        val notification = Notifications.agentWorkNotification(
            this, status, job?.chatId, stopPendingIntent()
        )
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else 0
        return try {
            ServiceCompat.startForeground(this, Notifications.ID_AGENT_WORK, notification, type)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalStateException) {
            // Includes ForegroundServiceStartNotAllowedException (API 31+),
            // e.g. the Android 15 dataSync budget is exhausted.
            false
        }
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun stopPendingIntent(): PendingIntent =
        PendingIntent.getService(
            this, 1201,
            Intent(this, AgentWorkService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun acquireWakeLock() {
        try {
            val power = getSystemService(PowerManager::class.java) ?: return
            val lock = wakeLock ?: power.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "$packageName:agent-work"
            ).apply { setReferenceCounted(false) }.also { wakeLock = it }
            // Timed acquire, renewed on progress: never held indefinitely.
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        } catch (_: SecurityException) {
            // WAKE_LOCK missing from manifest; FGS still runs, CPU may nap.
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: RuntimeException) {
            // Already released by timeout.
        }
    }

    private fun jobFromIntent(intent: Intent): AgentJob? {
        val jobId = intent.getStringExtra(EXTRA_JOB_ID) ?: return null
        return AgentJob(
            jobId = jobId,
            chatId = intent.getStringExtra(EXTRA_CHAT_ID),
            label = intent.getStringExtra(EXTRA_LABEL) ?: "কাজ চলছে…"
        )
    }

    companion object {
        const val ACTION_START = "com.farid.websitebuilder.bg.AGENT_START"
        const val ACTION_STOP = "com.farid.websitebuilder.bg.AGENT_STOP"
        private const val EXTRA_JOB_ID = "job_id"
        private const val EXTRA_CHAT_ID = "chat_id"
        private const val EXTRA_LABEL = "label"
        private const val NOTIFY_THROTTLE_MS = 1_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
        /** Half the timeout: renewal lands well before the lock lapses. */
        private const val WAKE_LOCK_RENEW_MS = WAKE_LOCK_TIMEOUT_MS / 2
        // MainActivity already sends these on ACTION_START; persisting them
        // here covers senders that bypass App.stashPendingTurn.
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_MODE = "mode"

        private val _state = MutableStateFlow(AgentWorkUiState())
        val state: StateFlow<AgentWorkUiState> = _state.asStateFlow()

        /**
         * Start a turn in the background. Call from visible UI only.
         * Returns false (never throws) when Android refuses a background
         * FGS start — caller shows "অ্যাপ খুলে আবার চেষ্টা করুন".
         */
        fun start(context: Context, job: AgentJob): Boolean {
            val intent = Intent(context, AgentWorkService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_JOB_ID, job.jobId)
                putExtra(EXTRA_CHAT_ID, job.chatId)
                putExtra(EXTRA_LABEL, job.label)
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (_: IllegalStateException) {
                // Includes ForegroundServiceStartNotAllowedException (API 31+).
                false
            } catch (_: SecurityException) {
                false
            }
        }

        /** Stop from visible UI. Notification Stop uses its own PendingIntent. */
        fun stop(context: Context) {
            try {
                context.startService(
                    Intent(context, AgentWorkService::class.java).setAction(ACTION_STOP)
                )
            } catch (_: IllegalStateException) {
                context.stopService(Intent(context, AgentWorkService::class.java))
            }
        }
    }
}
