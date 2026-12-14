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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.json.JSONArray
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
    private const val KEY_QUEUE = "queue_json"
    const val STATE_RUNNING = "running"
    const val STATE_NEEDS_INPUT = "needs_input"
    const val STATE_INTERRUPTED = "interrupted"
    const val STATE_QUEUED = "queued"

    /**
     * BG-08: checkpoints older than this are stale — the turn text /
     * context no longer matches what the user is doing. [load] and
     * [loadQueue] clear and hide them instead of re-prompting on
     * every boot/update forever.
     */
    const val EXPIRY_MS = 48L * 60 * 60 * 1000

    data class Checkpoint(
        val jobId: String,
        val chatId: String?,
        val label: String,
        val state: String,
        val updatedAtMs: Long
    )

    fun save(context: Context, job: AgentJob, state: String) {
        // P3-BG-11: commit(), not apply() — this checkpoint exists for
        // process death, and an async write lost to a kill right after
        // save(STATE_RUNNING) loses exactly the job resume needs. The
        // payload is a few strings, so the synchronous write is cheap.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("jobId", job.jobId)
            .putString("chatId", job.chatId)
            .putString("label", job.label)
            .putString("state", state)
            .putLong("updatedAtMs", System.currentTimeMillis())
            .commit()
    }

    fun load(context: Context): Checkpoint? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val jobId = prefs.getString("jobId", null) ?: return null
        val checkpoint = Checkpoint(
            jobId = jobId,
            chatId = prefs.getString("chatId", null),
            label = prefs.getString("label", "কাজ চলছে…") ?: "কাজ চলছে…",
            state = prefs.getString("state", STATE_INTERRUPTED) ?: STATE_INTERRUPTED,
            updatedAtMs = prefs.getLong("updatedAtMs", 0L)
        )
        // BG-08 expiry, enforced here so every reader (boot receiver,
        // resume worker, App.surfaceInterruptedCheckpoint) agrees.
        if (System.currentTimeMillis() - checkpoint.updatedAtMs > EXPIRY_MS) {
            clear(context)
            return null
        }
        return checkpoint
    }

    /** Clears only the single checkpoint slot, never the persisted queue. */
    fun clear(context: Context) {
        // P3-BG-11: commit() so a kill right after a Done / dismiss /
        // user-stop cannot resurrect the cleared checkpoint as a
        // stale resume prompt on the next boot.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("jobId")
            .remove("chatId")
            .remove("label")
            .remove("state")
            .remove("updatedAtMs")
            .commit()
    }

    /**
     * BG-05: one persisted queued/deferred job. [state] is
     * [STATE_QUEUED] for a job waiting behind the running turn, or
     * [STATE_NEEDS_INPUT] / [STATE_INTERRUPTED] for a finished job
     * whose checkpoint the next queued job would otherwise overwrite.
     */
    data class QueuedJob(
        val job: AgentJob,
        val state: String,
        val updatedAtMs: Long
    )

    @Synchronized
    fun saveQueue(context: Context, entries: List<QueuedJob>) {
        val array = JSONArray()
        for (entry in entries) {
            array.put(
                JSONObject()
                    .put("jobId", entry.job.jobId)
                    .put("chatId", entry.job.chatId ?: JSONObject.NULL)
                    .put("label", entry.job.label)
                    .put("state", entry.state)
                    .put("updatedAtMs", entry.updatedAtMs)
            )
        }
        // P3-BG-11: commit() — see save(). Queue entries are the only
        // record of jobs waiting behind the running turn.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_QUEUE, array.toString())
            .commit()
    }

    @Synchronized
    fun loadQueue(context: Context): List<QueuedJob> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_QUEUE, null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val now = System.currentTimeMillis()
        val entries = mutableListOf<QueuedJob>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val jobId = obj.optString("jobId").takeIf { it.isNotBlank() } ?: continue
            val updatedAtMs = obj.optLong("updatedAtMs", 0L)
            if (now - updatedAtMs > EXPIRY_MS) continue // BG-08
            entries.add(
                QueuedJob(
                    job = AgentJob(
                        jobId = jobId,
                        chatId = obj.optString("chatId").takeIf {
                            it.isNotBlank() && it != "null"
                        },
                        label = obj.optString("label", "কাজ চলছে…")
                            .takeIf { it.isNotBlank() } ?: "কাজ চলছে…"
                    ),
                    state = obj.optString("state", STATE_QUEUED)
                        .takeIf { it.isNotBlank() } ?: STATE_QUEUED,
                    updatedAtMs = updatedAtMs
                )
            )
        }
        if (entries.size != array.length()) saveQueue(context, entries)
        return entries
    }

    @Synchronized
    fun removeQueued(context: Context, jobId: String) {
        val remaining = loadQueue(context).filter { it.job.jobId != jobId }
        saveQueue(context, remaining)
    }

    @Synchronized
    fun clearQueue(context: Context) {
        // P3-BG-11: commit() — see clear().
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_QUEUE)
            .commit()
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
    // BG-17: the map must not grow unbounded (one entry per chat,
    // kept after failure). Oldest entries are evicted past these caps.
    private const val MAX_ENTRIES = 24
    private const val MAX_TOTAL_CHARS = 400_000

    private val saveExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "pending-turn-store").apply { isDaemon = true }
    }

    @Volatile
    private var pendingSave: Future<*>? = null

    data class StoredTurn(val text: String, val mode: String)

    @Synchronized
    fun save(context: Context, sessionId: String, text: String, mode: String) {
        if (sessionId.isBlank() || text.isBlank() || text.length > MAX_TEXT_CHARS) return
        val map = loadMap(context)
        map.put(
            sessionId,
            JSONObject()
                .put("text", text)
                .put("mode", mode)
                .put("ts", System.currentTimeMillis()),
        )
        evictOldest(map, keepSessionId = sessionId)
        writeMap(context, map)
    }

    /**
     * BG-17: synchronous [save] does a full-map JSON rewrite +
     * commit() — on the main thread (onStartCommand) that is jank /
     * ANR risk as chats accumulate. [saveAsync] moves it to a
     * dedicated executor; [load] / [clear] await the pending write
     * first, so the runner can never read before the turn is stored.
     * The only loss window is process death in the milliseconds
     * before the executor runs.
     */
    fun saveAsync(context: Context, sessionId: String, text: String, mode: String) {
        val appContext = context.applicationContext
        pendingSave = runCatching {
            saveExecutor.submit { save(appContext, sessionId, text, mode) }
        }.getOrNull()
    }

    private fun awaitPendingSave() {
        val future = pendingSave ?: return
        runCatching { future.get(5, TimeUnit.SECONDS) }
        if (pendingSave === future) pendingSave = null
    }

    fun load(context: Context, sessionId: String): StoredTurn? {
        awaitPendingSave()
        return synchronized(this) {
            val entry = loadMap(context).optJSONObject(sessionId) ?: return null
            val text = entry.optString("text")
            if (text.isBlank()) return null
            StoredTurn(text, entry.optString("mode", "coder"))
        }
    }

    fun clear(context: Context, sessionId: String?) {
        if (sessionId.isNullOrBlank()) return
        awaitPendingSave()
        clearInternal(context, sessionId)
    }

    /**
     * P3-BG-08: [clear] awaits the pending save (up to 5s) and then
     * commit()s the full map — on the main thread (notification Stop,
     * prompt dismiss) inside the service's stateLock that is a hang /
     * ANR risk. [clearAsync] routes the clear through the same
     * single-thread executor as [saveAsync], so it stays ordered
     * after earlier saves and before later ones, and [load] still
     * awaits it via [pendingSave]. The only loss window is process
     * death before the executor runs, which leaves an orphaned turn
     * text with no checkpoint to resume it (evicted by the caps) —
     * acceptable where the caller has already cleared the checkpoint
     * synchronously. Keep synchronous [clear] where deletion itself
     * is the point (e.g. chat deletion).
     */
    fun clearAsync(context: Context, sessionId: String?) {
        if (sessionId.isNullOrBlank()) return
        val appContext = context.applicationContext
        pendingSave = runCatching {
            saveExecutor.submit { clearInternal(appContext, sessionId) }
        }.getOrNull()
    }

    private fun clearInternal(context: Context, sessionId: String) {
        synchronized(this) {
            val map = loadMap(context)
            if (map.has(sessionId)) {
                map.remove(sessionId)
                writeMap(context, map)
            }
        }
    }

    /** Clear only if the stored text is still [text] — a newer send for the
     *  same chat (queued behind this turn) must survive this turn ending. */
    fun clearIfMatches(context: Context, sessionId: String, text: String) {
        if (load(context, sessionId)?.text == text) clear(context, sessionId)
    }

    /** BG-17: evict oldest entries (by stored ts) past the caps. */
    private fun evictOldest(map: JSONObject, keepSessionId: String) {
        while (map.length() > MAX_ENTRIES || totalChars(map) > MAX_TOTAL_CHARS) {
            var oldestKey: String? = null
            var oldestTs = Long.MAX_VALUE
            val keys = map.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key == keepSessionId) continue
                val ts = map.optJSONObject(key)?.optLong("ts", 0L) ?: 0L
                if (ts < oldestTs) {
                    oldestTs = ts
                    oldestKey = key
                }
            }
            val victim = oldestKey ?: return
            map.remove(victim)
        }
    }

    private fun totalChars(map: JSONObject): Int {
        var total = 0
        val keys = map.keys()
        while (keys.hasNext()) {
            total += map.optJSONObject(keys.next())?.optString("text")?.length ?: 0
        }
        return total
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
     * BG-05: finished jobs (needs-input / failed / promotion-refused)
     * whose checkpoint a following queued job would overwrite. Kept
     * here + persisted via [AgentCheckpoint.saveQueue] until the queue
     * drains, when the first becomes the checkpoint again.
     */
    private val deferredJobs = ArrayDeque<AgentCheckpoint.QueuedJob>()
    /**
     * Bumped whenever the active turn is superseded (stop / timeout / next
     * job). A cancelled runner that still returns an outcome must not post
     * a done alert or resurrect a checkpoint after the user stopped it.
     */
    @Volatile private var generation = 0
    /** Most recent startId; stopSelf must use it or the FGS never stops. */
    @Volatile private var latestStartId = 0
    /**
     * P3-BG-04: true while the live foreground promotion is the
     * primary dataSync type. A re-start while a turn runs must never
     * re-promote through the fallback chain: a fallback success would
     * downgrade the running turn to specialUse/shortService for the
     * rest of the turn. Guarded by [stateLock] (all promotion and
     * stopForeground paths hold it).
     */
    private var foregroundPrimary = false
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

    /**
     * BG-10: overall turn ceiling. A hung runner (socket with no
     * timeout) must not hold the FGS + partial WakeLock indefinitely;
     * at the ceiling the turn is checkpointed interrupted and the
     * resume prompt posted, exactly like an FGS timeout.
     */
    @Volatile private var watchdogGeneration = -1
    private val turnWatchdog = object : Runnable {
        override fun run() {
            synchronized(stateLock) {
                if (watchdogGeneration == generation && turnJob?.isActive == true) {
                    handleTimeoutLocked()
                }
            }
        }
    }

    private fun startTurnWatchdog(gen: Int) {
        watchdogGeneration = gen
        wakeHandler.removeCallbacks(turnWatchdog)
        wakeHandler.postDelayed(turnWatchdog, TURN_WATCHDOG_MS)
    }

    private fun stopTurnWatchdog() {
        wakeHandler.removeCallbacks(turnWatchdog)
    }

    /** Persist queue + deferred jobs so process death loses nothing (BG-05). */
    private fun persistQueueLocked() {
        val now = System.currentTimeMillis()
        val entries = synchronized(pendingJobs) {
            pendingJobs.map {
                AgentCheckpoint.QueuedJob(it, AgentCheckpoint.STATE_QUEUED, now)
            }
        } + deferredJobs.toList()
        AgentCheckpoint.saveQueue(this, entries)
    }

    /**
     * Queue [job] behind the running turn (deduped, capped — BG-18).
     * Past the cap the job is deferred as interrupted with a resume
     * prompt instead of growing the queue without bound.
     */
    private fun enqueueJobLocked(job: AgentJob) {
        if (job.jobId == currentJob?.jobId) return
        val queued = synchronized(pendingJobs) {
            when {
                pendingJobs.any { it.jobId == job.jobId } -> true
                pendingJobs.size >= MAX_PENDING_JOBS -> false
                else -> {
                    pendingJobs.addLast(job)
                    true
                }
            }
        }
        if (!queued) {
            val deferredAtMs = System.currentTimeMillis()
            deferredJobs.addLast(
                AgentCheckpoint.QueuedJob(
                    job,
                    AgentCheckpoint.STATE_INTERRUPTED,
                    deferredAtMs
                )
            )
            Notifications.notifySafe(
                this, Notifications.doneId(job.jobId),
                Notifications.resumeNotification(
                    this, job.jobId, job.chatId,
                    checkpointUpdatedAtMs = deferredAtMs
                )
            )
        }
        persistQueueLocked()
    }

    /** BG-03: a dying instance must not overwrite a successor's state. */
    private fun resetStateIfCurrent() {
        if (activeInstance === this) {
            _state.value = AgentWorkUiState(running = false)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        synchronized(stateLock) { onStartCommandLocked(intent, flags, startId) }

    private fun onStartCommandLocked(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        activeInstance = this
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
                    // BG-17: off the main thread; load() awaits it.
                    PendingTurnStore.saveAsync(
                        this, payloadChat, payloadText,
                        intent.getStringExtra(EXTRA_MODE) ?: "coder",
                    )
                }
                // startForeground first: a service started with
                // startForegroundService must promote within ~5s or the
                // system kills it. While a turn runs, keep showing THAT
                // job, not the newly queued one.
                val shown = currentJob ?: job
                if (turnJob?.isActive == true) {
                    // P3-BG-04: a turn is already running under the
                    // primary promotion. Refresh with the primary type
                    // ONLY — running the fallback chain here could
                    // succeed as specialUse/shortService and silently
                    // downgrade the live turn to a type declared only
                    // for checkpoint-and-stop. If the primary refresh
                    // throws, the existing primary promotion still
                    // stands (a failed startForeground does not change
                    // the current foreground state); queue and go. The
                    // residual risk is the P3-BG-05 double-refusal tail
                    // for this start's contract, which is preferable to
                    // running real work on the fallback type.
                    // A second message while a turn runs must queue,
                    // not overwrite currentJob and vanish.
                    val mayContinue = refreshRunningPromotionLocked(
                        shown, shown?.label ?: getString(R.string.agent_working)
                    )
                    if (job != null) enqueueJobLocked(job)
                    if (!mayContinue) {
                        // Running turn is not on the primary type and
                        // primary re-promotion was refused: never run
                        // work on the fallback type — checkpoint the
                        // current + queued jobs and stop (the fallback
                        // promotion above honoured this start's
                        // contract, unless every type was refused).
                        handleTimeoutLocked()
                    }
                    return START_NOT_STICKY
                }
                val promote = promoteToForeground(
                    shown, shown?.label ?: getString(R.string.agent_working)
                )
                if (promote != PromoteResult.PRIMARY) {
                    // BG-01: primary promotion refused (e.g. Android 15
                    // dataSync budget exhausted). The fallback type (if
                    // it succeeded) honoured the startForegroundService
                    // contract — stopSelf alone never does, and the
                    // system would kill the process with
                    // ForegroundServiceDidNotStartInTimeException.
                    // Checkpoint + resume prompt, then stop cleanly.
                    // P3-BG-05: if every type was refused (FAILED) the
                    // contract is NOT honoured and the process can
                    // still be killed; the checkpoint + prompt above
                    // are what survive that.
                    job?.let {
                        AgentCheckpoint.save(this, it, AgentCheckpoint.STATE_INTERRUPTED)
                        Notifications.notifySafe(
                            this, Notifications.doneId(it.jobId),
                            Notifications.resumeNotification(
                                this, it.jobId, it.chatId,
                                checkpointUpdatedAtMs = System.currentTimeMillis()
                            )
                        )
                    }
                    if (promote == PromoteResult.FALLBACK) stopForegroundCompat()
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                when {
                    job == null -> {
                        // Null intent / no job, and (per the guard
                        // above) no turn running: nothing legal to
                        // resume here. P3-BG-06: never reach this stop
                        // while a turn is active.
                        stopForegroundCompat()
                        stopSelf(startId)
                    }
                    else -> runTurn(job)
                }
            }
            else -> {
                // P3-BG-06: unknown action. With a turn running, keep
                // it: refresh the primary promotion (this start may
                // have re-armed the FGS contract) and return. With no
                // turn, promote before stopping so a future
                // startForegroundService sender's contract is honoured
                // instead of stopping unpromoted.
                if (turnJob?.isActive == true) {
                    val mayContinue = refreshRunningPromotionLocked(
                        currentJob,
                        currentJob?.label ?: getString(R.string.agent_working)
                    )
                    if (!mayContinue) handleTimeoutLocked()
                } else {
                    val promote = promoteToForeground(
                        currentJob,
                        currentJob?.label ?: getString(R.string.agent_working)
                    )
                    if (promote != PromoteResult.FAILED) stopForegroundCompat()
                    stopSelf(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun runTurn(job: AgentJob) {
        currentJob = job
        val gen = ++generation
        val runner = AgentEngineBridge.runner
        // P3-BG-03: the null-runner path takes the exact same prologue
        // as a real turn — running checkpoint, running state, wake
        // lock, watchdog, and crucially turnJob assignment. Previously
        // it launched finish() without setting turnJob, so a second
        // send during that finish ran immediately instead of queueing,
        // bumped the generation, and the first job's failure was
        // silently dropped at finish's generation guard.
        AgentCheckpoint.save(this, job, AgentCheckpoint.STATE_RUNNING)
        _state.value = AgentWorkUiState(true, job.jobId, job.chatId, job.label)
        acquireWakeLock()
        startWakeLockRenewal()
        startTurnWatchdog(gen)

        // LAZY + assign + start: an instantly-returning runner could
        // otherwise run finish() (which nulls turnJob and may start
        // the next queued job) before the assignment below lands, and
        // the late assignment would overwrite the next job's turnJob
        // with this completed one.
        val launched = scope.launch(start = CoroutineStart.LAZY) {
            val outcome = if (runner == null) {
                AgentTurnOutcome.Failed(
                    "সহকারী এখনো তৈরি হয়নি — অ্যাপ খুলে আবার চেষ্টা করুন।"
                )
            } else {
                try {
                    runner.runTurn(job) { status -> onProgress(job, gen, status) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AgentTurnOutcome.Failed(
                        e.message?.takeIf { it.isNotBlank() }
                            ?: getString(R.string.error_generic)
                    )
                }
            }
            finish(job, gen, outcome)
        }
        turnJob = launched
        launched.start()
    }

    private fun onProgress(job: AgentJob, gen: Int, status: String) {
        if (gen != generation) return // superseded turn; stay silent
        _state.value = AgentWorkUiState(true, job.jobId, job.chatId, status)
        // BG-10: no per-callback WakeLock.acquire (a PowerManager
        // binder call per streamed chunk) — the renewal timer already
        // guarantees the lock never lapses mid-turn.
        val now = System.currentTimeMillis()
        if (now - lastNotifyAtMs < NOTIFY_THROTTLE_MS) return
        lastNotifyAtMs = now
        Notifications.notifyForegroundSafe(
            this, Notifications.ID_AGENT_WORK,
            Notifications.agentWorkNotification(this, status, job.chatId, stopPendingIntent())
        )
    }

    private fun finish(job: AgentJob, gen: Int, outcome: AgentTurnOutcome) {
        // BG-18: the whole finish (state write, outcome notification,
        // tail) runs under stateLock, so a stop+start landing during
        // the notification IPC cannot have its running=true overwritten
        // or get a Done alert for a turn the user just stopped. The
        // lock is re-entrant for callers already holding it.
        synchronized(stateLock) { finishLocked(job, gen, outcome) }
    }

    private fun finishLocked(job: AgentJob, gen: Int, outcome: AgentTurnOutcome) {
        if (gen != generation) return // stopped/timed out meanwhile
        // Capture the startId this finish belongs to NOW. Reading
        // latestStartId at stop time raced a start command that landed
        // while finishing: stopSelf(that newer id) killed the service
        // under the just-queued/just-started job.
        val startIdAtFinish = latestStartId
        val generationAtFinish = gen
        stopWakeLockRenewal() // tail's runTurn(next) restarts it if queued
        stopTurnWatchdog()
        releaseWakeLock()
        _state.value = AgentWorkUiState(running = false, jobId = job.jobId, chatId = job.chatId)
        val hasQueued = synchronized(pendingJobs) { pendingJobs.isNotEmpty() }
        when (outcome) {
            is AgentTurnOutcome.Done -> {
                // BG-05: do not clear the checkpoint until the next
                // queued job's checkpoint is written (tail runTurn);
                // a kill in that window would lose the queued job.
                // The persisted queue covers it either way.
                if (!hasQueued && deferredJobs.isEmpty()) {
                    AgentCheckpoint.clear(this)
                }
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
                // BG-05: the next queued job overwrites the single
                // checkpoint slot; defer this outcome so it survives.
                if (hasQueued) {
                    deferredJobs.addLast(
                        AgentCheckpoint.QueuedJob(
                            job,
                            AgentCheckpoint.STATE_NEEDS_INPUT,
                            System.currentTimeMillis()
                        )
                    )
                    persistQueueLocked()
                }
                Notifications.notifySafe(
                    this, Notifications.doneId(job.jobId),
                    Notifications.agentDoneNotification(
                        this, job.jobId, job.chatId,
                        getString(R.string.ask_question_title), outcome.question,
                        needsInput = true,
                        checkpointUpdatedAtMs = System.currentTimeMillis()
                    )
                )
            }
            is AgentTurnOutcome.Failed -> {
                AgentCheckpoint.save(this, job, AgentCheckpoint.STATE_INTERRUPTED)
                if (hasQueued) {
                    deferredJobs.addLast(
                        AgentCheckpoint.QueuedJob(
                            job,
                            AgentCheckpoint.STATE_INTERRUPTED,
                            System.currentTimeMillis()
                        )
                    )
                    persistQueueLocked()
                }
                Notifications.notifySafe(
                    this, Notifications.doneId(job.jobId),
                    Notifications.agentDoneNotification(
                        this, job.jobId, job.chatId,
                        getString(R.string.notif_agent_failed_title), outcome.message,
                        clearCheckpointOnDismiss = true,
                        checkpointUpdatedAtMs = System.currentTimeMillis()
                    )
                )
            }
        }
        // Tail: a start command cannot interleave between dequeuing
        // and the stop decision (stateLock held for all of finish).
        if (generation != generationAtFinish) return
        currentJob = null
        turnJob = null
        while (true) {
            val next = synchronized(pendingJobs) {
                pendingJobs.removeFirstOrNull()
            }
            if (next == null) break
            persistQueueLocked()
            // Queued while this turn ran: stay foreground, run it now.
            if (promoteToForeground(next, next.label) == PromoteResult.PRIMARY) {
                runTurn(next)
                return
            }
            // BG-01/BG-05: promotion refused for that job — defer it
            // as interrupted (persisted) with a resume prompt instead
            // of overwriting the checkpoint, then try the next one.
            val deferredAtMs = System.currentTimeMillis()
            deferredJobs.addLast(
                AgentCheckpoint.QueuedJob(
                    next,
                    AgentCheckpoint.STATE_INTERRUPTED,
                    deferredAtMs
                )
            )
            persistQueueLocked()
            Notifications.notifySafe(
                this, Notifications.doneId(next.jobId),
                Notifications.resumeNotification(
                    this, next.jobId, next.chatId,
                    checkpointUpdatedAtMs = deferredAtMs
                )
            )
        }
        // Queue drained: the oldest deferred outcome becomes the
        // checkpoint again; the rest stay persisted for boot prompts.
        val deferred = deferredJobs.removeFirstOrNull()
        if (deferred != null) {
            AgentCheckpoint.save(this, deferred.job, deferred.state)
            persistQueueLocked()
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

    private fun stopTurn(userStopped: Boolean) {
        synchronized(stateLock) { stopTurnLocked(userStopped) }
    }

    private fun stopTurnLocked(userStopped: Boolean) {
        generation++ // a late outcome from the cancelled runner is ignored
        turnJob?.cancel()
        turnJob = null
        val queuedJobs = synchronized(pendingJobs) {
            pendingJobs.toList().also { pendingJobs.clear() }
        }
        stopWakeLockRenewal()
        stopTurnWatchdog()
        releaseWakeLock()
        if (userStopped) {
            // User stopped it on purpose: no resume prompt afterwards, and
            // the persisted turn must not resurrect on a later resume tap.
            AgentCheckpoint.clear(this)
            AgentCheckpoint.clearQueue(this)
            deferredJobs.clear()
            // P3-BG-08: async clears — the checkpoint/queue are already
            // cleared synchronously above, so no resume prompt can
            // resurrect these turns even if the process dies before
            // the executor runs; only orphaned text would remain.
            PendingTurnStore.clearAsync(this, currentJob?.chatId)
            queuedJobs.forEach { PendingTurnStore.clearAsync(this, it.chatId) }
        } else {
            // Not a user stop: queued/deferred jobs stay persisted so
            // the boot/resume path can still offer them (BG-05).
            val now = System.currentTimeMillis()
            AgentCheckpoint.saveQueue(
                this,
                queuedJobs.map {
                    AgentCheckpoint.QueuedJob(it, AgentCheckpoint.STATE_QUEUED, now)
                } + deferredJobs.toList()
            )
            deferredJobs.clear()
        }
        currentJob = null
        resetStateIfCurrent()
        stopForegroundCompat()
        // BG-03: stopSelf(latestStartId), never bare stopSelf() — a
        // START delivered after this stop must survive the destroy.
        stopSelf(latestStartId)
    }

    /**
     * Android 15 dataSync budget (6h/24h while backgrounded) exhausted.
     * Checkpoint, offer resume via notification, stop within seconds (R5 §4).
     *
     * NOTE: compileSdk is 34, where Service.onTimeout(Int, Int) does not exist
     * yet, so this cannot carry `override`. The runtime (API 35+) dispatches
     * virtually by name+descriptor, and @Keep stops R8 renaming it. When
     * compileSdk moves to 35, add `override` here (BG-20).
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
        // BG-05: queued jobs are not dropped — they stay persisted
        // and get their own resume prompts below / at boot.
        val queuedJobs = synchronized(pendingJobs) {
            pendingJobs.toList().also { pendingJobs.clear() }
        }
        stopWakeLockRenewal()
        stopTurnWatchdog()
        releaseWakeLock()
        if (job != null) {
            AgentCheckpoint.save(this, job, AgentCheckpoint.STATE_INTERRUPTED)
        }
        val now = System.currentTimeMillis()
        AgentCheckpoint.saveQueue(
            this,
            queuedJobs.map {
                AgentCheckpoint.QueuedJob(it, AgentCheckpoint.STATE_QUEUED, now)
            } + deferredJobs.toList()
        )
        deferredJobs.clear()
        if (job != null || queuedJobs.isNotEmpty()) {
            runCatching { ResumeCheckWorker.postResumePrompts(this) }
        }
        currentJob = null
        resetStateIfCurrent()
        stopForegroundCompat()
        // BG-03: see stopTurnLocked.
        stopSelf(latestStartId)
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            generation++ // a finish() tail still in flight must not stop/restart anything
            turnJob?.cancel()
            stopWakeLockRenewal()
            stopTurnWatchdog()
            releaseWakeLock()
            scope.cancel()
            // BG-03: only reset shared state if this instance is
            // still the current one.
            resetStateIfCurrent()
            if (activeInstance === this) activeInstance = null
        }
        super.onDestroy()
    }

    /** BG-01 promotion outcome; see [promoteToForeground]. */
    private enum class PromoteResult { PRIMARY, FALLBACK, FAILED }

    /**
     * Promote to foreground. PRIMARY = dataSync (the working type).
     * FALLBACK = specialUse, then shortService (P3-BG-05, API 34+,
     * ~3 min, no permission) — neither needs a runtime prerequisite,
     * and both exist only to honour the startForegroundService
     * contract when dataSync is refused: stopSelf() does NOT cancel
     * that debt, and an unpromoted stop can crash the process with
     * ForegroundServiceDidNotStartInTimeException (BG-01). Callers
     * must not run work on FALLBACK; they checkpoint, notify, and
     * stop. FAILED = every type was refused (on API <34 there is no
     * fallback type at all: specialUse/shortService do not exist
     * there, though dataSync refusal pre-34 is rare — no budget, no
     * runtime prerequisite). On FAILED the contract is NOT honoured;
     * callers checkpoint first so the work survives the kill.
     *
     * Requires the manifest to declare
     * foregroundServiceType="dataSync|specialUse|shortService" plus
     * FOREGROUND_SERVICE_SPECIAL_USE and the special-use subtype
     * property; until shortService is declared there, that attempt
     * throws and is reported as FAILED, exactly as before.
     */
    private fun promoteToForeground(job: AgentJob?, status: String): PromoteResult {
        Notifications.ensureFgsChannels(this)
        val notification = Notifications.agentWorkNotification(
            this, status, job?.chatId, stopPendingIntent()
        )
        if (tryPromote(notification, primaryType())) {
            foregroundPrimary = true
            return PromoteResult.PRIMARY
        }
        if (Build.VERSION.SDK_INT < 34) {
            foregroundPrimary = false
            return PromoteResult.FAILED
        }
        val fallback = tryPromote(
            notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        ) || tryPromote(
            notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
        )
        foregroundPrimary = false
        return if (fallback) PromoteResult.FALLBACK else PromoteResult.FAILED
    }

    /**
     * P3-BG-04: refresh an already-running turn's promotion with the
     * primary type only. Never falls back — a fallback success would
     * downgrade the live turn (see [foregroundPrimary]). Returns
     * false when the refresh was refused; the previous primary
     * promotion remains in force either way.
     */
    private fun promotePrimaryOnly(job: AgentJob?, status: String): Boolean {
        Notifications.ensureFgsChannels(this)
        val notification = Notifications.agentWorkNotification(
            this, status, job?.chatId, stopPendingIntent()
        )
        val promoted = tryPromote(notification, primaryType())
        if (promoted) foregroundPrimary = true
        return promoted
    }

    /**
     * P3-BG-04: may the running turn continue after this re-start?
     * On the primary type, yes — refresh primary-only and keep the
     * existing promotion even if the refresh throws. Not on the
     * primary type (unreachable in normal flow: runTurn only starts
     * after a PRIMARY promotion), only if primary re-promotion now
     * succeeds; the full chain runs so a fallback success at least
     * honours this start's contract before the caller checkpoints
     * and stops.
     */
    private fun refreshRunningPromotionLocked(
        job: AgentJob?,
        status: String
    ): Boolean {
        if (foregroundPrimary) {
            promotePrimaryOnly(job, status)
            return true
        }
        return promoteToForeground(job, status) == PromoteResult.PRIMARY
    }

    private fun primaryType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else 0

    private fun tryPromote(
        notification: android.app.Notification,
        type: Int
    ): Boolean = try {
        ServiceCompat.startForeground(
            this, Notifications.ID_AGENT_WORK, notification, type
        )
        true
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalStateException) {
        // Includes ForegroundServiceStartNotAllowedException (API 31+),
        // e.g. the Android 15 dataSync budget is exhausted.
        false
    }

    private fun stopForegroundCompat() {
        foregroundPrimary = false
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
        /** BG-18: queue cap; excess jobs defer with a resume prompt. */
        private const val MAX_PENDING_JOBS = 16
        /** BG-10: generous turn ceiling (dataSync budget is 6h/24h). */
        private const val TURN_WATCHDOG_MS = 3L * 60 * 60 * 1000

        /** BG-03: instance currently owning [_state]. */
        @Volatile
        private var activeInstance: AgentWorkService? = null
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
