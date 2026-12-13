package com.farid.websitebuilder.bg

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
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
    private var turnJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var currentJob: AgentJob? = null
    private var lastNotifyAtMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForeground first, whatever the action: a service started with
        // startForegroundService must promote within ~5s or the system kills it.
        val job = intent?.let { jobFromIntent(it) } ?: currentJob
        if (job != null) currentJob = job
        promoteToForeground(job, job?.label ?: getString(R.string.agent_working))

        when (intent?.action) {
            ACTION_STOP -> stopTurn(userStopped = true)
            ACTION_START, null -> {
                if (job == null) {
                    // Null intent / no job: nothing legal to resume here.
                    stopForegroundCompat()
                    stopSelf(startId)
                } else if (turnJob?.isActive != true) {
                    runTurn(job, startId)
                }
                // Already running: the promotion above refreshed the notification.
            }
        }
        return START_NOT_STICKY
    }

    private fun runTurn(job: AgentJob, startId: Int) {
        val runner = AgentEngineBridge.runner
        if (runner == null) {
            finish(
                job, startId,
                AgentTurnOutcome.Failed("সহকারী এখনো তৈরি হয়নি — অ্যাপ খুলে আবার চেষ্টা করুন।")
            )
            return
        }
        AgentCheckpoint.save(this, job, AgentCheckpoint.STATE_RUNNING)
        _state.value = AgentWorkUiState(true, job.jobId, job.chatId, job.label)
        acquireWakeLock()

        turnJob = scope.launch {
            val outcome = try {
                runner.runTurn(job) { status -> onProgress(job, status) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AgentTurnOutcome.Failed(
                    e.message?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.error_generic)
                )
            }
            finish(job, startId, outcome)
        }
    }

    private fun onProgress(job: AgentJob, status: String) {
        _state.value = AgentWorkUiState(true, job.jobId, job.chatId, status)
        acquireWakeLock() // renew the timed lock while chunks keep arriving
        val now = System.currentTimeMillis()
        if (now - lastNotifyAtMs < NOTIFY_THROTTLE_MS) return
        lastNotifyAtMs = now
        Notifications.notifySafe(
            this, Notifications.ID_AGENT_WORK,
            Notifications.agentWorkNotification(this, status, job.chatId, stopPendingIntent())
        )
    }

    private fun finish(job: AgentJob, startId: Int, outcome: AgentTurnOutcome) {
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
        currentJob = null
        stopForegroundCompat()
        stopSelf(startId)
    }

    private fun stopTurn(userStopped: Boolean) {
        turnJob?.cancel()
        turnJob = null
        releaseWakeLock()
        currentJob?.let {
            // User stopped it on purpose: no resume prompt afterwards.
            if (userStopped) AgentCheckpoint.clear(this)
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
        val job = currentJob
        turnJob?.cancel()
        turnJob = null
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
        turnJob?.cancel()
        releaseWakeLock()
        scope.cancel()
        _state.value = AgentWorkUiState(running = false)
        super.onDestroy()
    }

    private fun promoteToForeground(job: AgentJob?, status: String) {
        Notifications.ensureChannels(this)
        val notification = Notifications.agentWorkNotification(
            this, status, job?.chatId, stopPendingIntent()
        )
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else 0
        ServiceCompat.startForeground(this, Notifications.ID_AGENT_WORK, notification, type)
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
