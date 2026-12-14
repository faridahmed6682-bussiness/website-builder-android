package com.farid.websitebuilder.bg

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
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
    val statusText: String = "",
    /** Chats with a job queued behind the running turn (watchdog). */
    val queuedChatIds: List<String> = emptyList(),
    /** Chats whose job is deferred awaiting a resume tap. */
    val deferredChatIds: List<String> = emptyList()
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

    fun save(
        context: Context,
        job: AgentJob,
        state: String,
        // P4-BG-04: promotion of a deferred entry carries its original
        // timestamp, so a prompt already posted for it still matches
        // the dismiss guard instead of being re-posted after dismiss.
        updatedAtMs: Long = System.currentTimeMillis()
    ) {
        // P3-BG-11: commit(), not apply() — this checkpoint exists for
        // process death, and an async write lost to a kill right after
        // save(STATE_RUNNING) loses exactly the job resume needs. The
        // payload is a few strings, so the synchronous write is cheap.
        commitOrLog(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putCheckpoint(job, state, updatedAtMs),
            "save checkpoint"
        )
    }

    private fun SharedPreferences.Editor.putCheckpoint(
        job: AgentJob,
        state: String,
        updatedAtMs: Long
    ): SharedPreferences.Editor = this
        .putString("jobId", job.jobId)
        .putString("chatId", job.chatId)
        .putString("label", job.label)
        .putString("state", state)
        .putLong("updatedAtMs", updatedAtMs)

    private fun SharedPreferences.Editor.removeCheckpoint(): SharedPreferences.Editor =
        remove("jobId").remove("chatId").remove("label")
            .remove("state").remove("updatedAtMs")

    /**
     * P4-BG-06: commit() failures (disk full) were silently ignored,
     * leaving the resume path with nothing to resume and no trace.
     * Log the failure (ids/states only, never payloads).
     */
    private fun commitOrLog(editor: SharedPreferences.Editor, what: String) {
        if (!editor.commit()) {
            Log.w("AgentCheckpoint", "commit failed: " + what)
        }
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
        commitOrLog(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .removeCheckpoint(),
            "clear checkpoint"
        )
    }

    /** P4-BG-06: checkpoint slot + persisted queue in ONE commit. */
    @Synchronized
    fun clearAll(context: Context) {
        commitOrLog(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .removeCheckpoint()
                .remove(KEY_QUEUE),
            "clear checkpoint and queue"
        )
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

    private fun queueJson(entries: List<QueuedJob>): String {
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
        return array.toString()
    }

    @Synchronized
    fun saveQueue(context: Context, entries: List<QueuedJob>) {
        // P3-BG-11: commit() — see save(). Queue entries are the only
        // record of jobs waiting behind the running turn.
        commitOrLog(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_QUEUE, queueJson(entries)),
            "save queue"
        )
    }

    /**
     * P4-BG-05/06: checkpoint slot + persisted queue in ONE commit.
     * The finish tail hands the checkpoint to the next queued job:
     * writing the two separately left a kill window where the next
     * job was already dequeued but had no checkpoint (lost), while
     * the finished job's checkpoint was resurrected.
     */
    @Synchronized
    fun saveWithQueue(
        context: Context,
        job: AgentJob,
        state: String,
        entries: List<QueuedJob>,
        updatedAtMs: Long = System.currentTimeMillis()
    ) {
        commitOrLog(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putCheckpoint(job, state, updatedAtMs)
                .putString(KEY_QUEUE, queueJson(entries)),
            "save checkpoint with queue"
        )
    }

    /**
     * P4-BG-06: dismiss path — clear the checkpoint slot and/or one
     * queued entry in ONE commit instead of clear() + removeQueued()
     * stacking two fsyncs in the broadcast receiver.
     */
    @Synchronized
    fun clearCheckpointAndQueued(
        context: Context,
        clearCheckpoint: Boolean,
        removeJobId: String?
    ) {
        if (!clearCheckpoint && removeJobId == null) return
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (clearCheckpoint) editor.removeCheckpoint()
        if (removeJobId != null) {
            val remaining = loadQueue(context).filter { it.job.jobId != removeJobId }
            editor.putString(KEY_QUEUE, queueJson(remaining))
        }
        commitOrLog(editor, "clear checkpoint and queued entry")
    }

    /**
     * P4-BG-02: the resumable record for [jobId] wherever it lives —
     * the single checkpoint slot, or a persisted queued/deferred
     * entry that never held the slot. The resume handler must fall
     * back to this instead of treating queued prompts as dead taps.
     */
    fun findResumable(context: Context, jobId: String): Checkpoint? {
        load(context)?.takeIf { it.jobId == jobId }?.let { return it }
        return loadQueue(context).firstOrNull { it.job.jobId == jobId }?.let {
            Checkpoint(it.job.jobId, it.job.chatId, it.job.label, it.state, it.updatedAtMs)
        }
    }

    /**
     * P4-BG-02: promote a queued/deferred entry into the checkpoint
     * slot and remove it from the persisted queue, atomically (one
     * commit, original timestamp carried — P4-BG-04). Returns the
     * promoted checkpoint, the existing checkpoint when [jobId]
     * already holds the slot, or null when neither exists. Call on
     * a successful resume start so the entry cannot re-prompt.
     */
    @Synchronized
    fun promoteQueued(context: Context, jobId: String): Checkpoint? {
        val queued = loadQueue(context)
        val entry = queued.firstOrNull { it.job.jobId == jobId }
            ?: return load(context)?.takeIf { it.jobId == jobId }
        // Never lose the job currently holding the slot: a displaced
        // checkpoint (e.g. needs-input) goes back into the queue.
        val displaced = load(context)?.takeIf {
            it.jobId != jobId && queued.none { q -> q.job.jobId == it.jobId }
        }
        val remaining = queued.filter { it.job.jobId != jobId } +
            listOfNotNull(displaced?.let {
                QueuedJob(AgentJob(it.jobId, it.chatId, it.label), it.state, it.updatedAtMs)
            })
        saveWithQueue(
            context, entry.job, entry.state, remaining, entry.updatedAtMs
        )
        return Checkpoint(
            entry.job.jobId, entry.job.chatId, entry.job.label,
            entry.state, entry.updatedAtMs
        )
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
            // A kill between a checkpoint write and the matching queue
            // write can persist the same job twice; first entry wins.
            if (entries.any { it.job.jobId == jobId }) continue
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
        val current = loadQueue(context)
        val remaining = current.filter { it.job.jobId != jobId }
        // P4-BG-03/06: no rewrite + commit when nothing changed.
        if (remaining.size != current.size) saveQueue(context, remaining)
    }

    @Synchronized
    fun clearQueue(context: Context) {
        // P3-BG-11: commit() — see clear().
        commitOrLog(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_QUEUE),
            "clear queue"
        )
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

    /**
     * P4-BG-07: submit + [pendingSave] assignment must be atomic.
     * Unsynchronised, two concurrent submitters could invert the
     * order so [load] awaited an earlier future while a later
     * save/clear was still queued on the executor.
     */
    private val submitLock = Any()

    private fun submitTracked(task: () -> Unit) {
        synchronized(submitLock) {
            pendingSave = runCatching { saveExecutor.submit(task) }.getOrNull()
        }
    }

    data class StoredTurn(
        val text: String,
        val mode: String,
        /** Per-send id, so clears match this send, not just its text. */
        val sendId: String? = null,
        /** User pre-approved project edits for this turn. */
        val preAuthorizedProjectEdits: Boolean = false,
    )

    @Synchronized
    fun save(
        context: Context,
        sessionId: String,
        text: String,
        mode: String,
        sendId: String? = null,
        preAuthorizedProjectEdits: Boolean = false,
    ) {
        if (sessionId.isBlank() || text.isBlank() || text.length > MAX_TEXT_CHARS) return
        val map = loadMap(context)
        map.put(
            sessionId,
            JSONObject()
                .put("text", text)
                .put("mode", mode)
                .put("ts", System.currentTimeMillis())
                .apply {
                    if (!sendId.isNullOrBlank()) put("send_id", sendId)
                    if (preAuthorizedProjectEdits) {
                        put("pre_authorized_edits", true)
                    }
                },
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
    fun saveAsync(
        context: Context,
        sessionId: String,
        text: String,
        mode: String,
        sendId: String? = null,
        preAuthorizedProjectEdits: Boolean = false,
    ) {
        val appContext = context.applicationContext
        submitTracked {
            save(
                appContext, sessionId, text, mode, sendId,
                preAuthorizedProjectEdits,
            )
        }
    }

    private fun awaitPendingSave() {
        // P4-BG-07: await the LATEST submitted task, not whichever
        // future happened to be referenced when we started: a newer
        // submit landing while we wait must also complete first
        // (single-thread executor = awaiting it covers the earlier).
        while (true) {
            val future = synchronized(submitLock) { pendingSave } ?: return
            runCatching { future.get(5, TimeUnit.SECONDS) }
            synchronized(submitLock) {
                if (pendingSave === future) {
                    pendingSave = null
                    return
                }
            }
        }
    }

    fun load(context: Context, sessionId: String): StoredTurn? {
        awaitPendingSave()
        return synchronized(this) {
            val entry = loadMap(context).optJSONObject(sessionId) ?: return null
            val text = entry.optString("text")
            if (text.isBlank()) return null
            StoredTurn(
                text,
                entry.optString("mode", "coder"),
                entry.optString("send_id").takeIf { it.isNotBlank() },
                entry.optBoolean("pre_authorized_edits", false),
            )
        }
    }

    fun clear(context: Context, sessionId: String?) {
        if (sessionId.isNullOrBlank()) return
        // P4-BG-07: route through the executor and await THAT task,
        // so the clear is ordered after every earlier save and
        // before every later one. Awaiting only the previously
        // pending save let a save submitted in between land after
        // the delete and resurrect the cleared turn.
        val appContext = context.applicationContext
        val future = synchronized(submitLock) {
            runCatching {
                saveExecutor.submit { clearInternal(appContext, sessionId) }
            }.getOrNull()?.also { pendingSave = it }
        }
        if (future == null) {
            clearInternal(appContext, sessionId)
        } else {
            runCatching { future.get(5, TimeUnit.SECONDS) }
        }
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
        submitTracked { clearInternal(appContext, sessionId) }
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

    /**
     * Clear only if the stored text is still [text] — a newer send
     * for the same chat (queued behind this turn) must survive this
     * turn ending.
     *
     * P4-BG-07: ONE executor task that re-checks the text inside the
     * store lock. The old load-compare-clear sequence let a newer
     * send's saveAsync land between the compare and the clear; the
     * clear then awaited that save and deleted the newer turn —
     * exactly what the comparison exists to protect. Ordered on the
     * same executor as saves, and [load] awaits it via [pendingSave].
     */
    fun clearIfMatches(
        context: Context,
        sessionId: String,
        text: String,
        sendId: String? = null,
    ) {
        if (sessionId.isBlank()) return
        val appContext = context.applicationContext
        submitTracked {
            synchronized(this) {
                val map = loadMap(appContext)
                val entry = map.optJSONObject(sessionId)
                // Match on sendId when both sides carry one: two
                // sends with identical text are different turns, and
                // clearing by text alone could delete the newer one.
                // Legacy entries without a send_id fall back to text.
                val storedSendId = entry?.optString("send_id")
                    ?.takeIf { it.isNotBlank() }
                val matches = if (!sendId.isNullOrBlank() &&
                    storedSendId != null
                ) {
                    storedSendId == sendId
                } else {
                    entry?.optString("text") == text
                }
                if (matches) {
                    map.remove(sessionId)
                    writeMap(appContext, map)
                }
            }
        }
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
    /**
     * Jobs started while a turn is already running; run in order
     * after it. P4-BG-04: entries keep their ORIGINAL enqueue
     * timestamp — re-stamping on every persist defeated the
     * dismiss guard, so a dismissed queued prompt reappeared.
     */
    private val pendingJobs = ArrayDeque<AgentCheckpoint.QueuedJob>()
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

    /** Queue + deferred entries exactly as persisted (timestamps kept). */
    private fun queueEntriesLocked(): List<AgentCheckpoint.QueuedJob> =
        synchronized(pendingJobs) { pendingJobs.toList() } + deferredJobs.toList()

    private fun queuedChatIdsLocked(): List<String> =
        synchronized(pendingJobs) {
            pendingJobs.mapNotNull { it.job.chatId }
        }

    private fun deferredChatIdsLocked(): List<String> =
        deferredJobs.mapNotNull { it.job.chatId }

    /** Publish state with the current queued/deferred chat ids. */
    private fun publishStateLocked(
        running: Boolean,
        jobId: String?,
        chatId: String?,
        statusText: String,
    ) {
        _state.value = AgentWorkUiState(
            running = running,
            jobId = jobId,
            chatId = chatId,
            statusText = statusText,
            queuedChatIds = queuedChatIdsLocked(),
            deferredChatIds = deferredChatIdsLocked(),
        )
    }

    /** Refresh only the queued/deferred ids on the current state. */
    private fun refreshQueueStateLocked() {
        _state.value = _state.value.copy(
            queuedChatIds = queuedChatIdsLocked(),
            deferredChatIds = deferredChatIdsLocked(),
        )
    }

    /** Persist queue + deferred jobs so process death loses nothing (BG-05). */
    private fun persistQueueLocked() {
        AgentCheckpoint.saveQueue(this, queueEntriesLocked())
    }

    /**
     * P4-BG-03: deferred outcomes are capped too (oldest evicted,
     * same-jobId replaced). Their notifications are already posted;
     * the cap only bounds the persisted re-prompt list.
     */
    private fun addDeferredCappedLocked(entry: AgentCheckpoint.QueuedJob) {
        deferredJobs.removeAll { it.job.jobId == entry.job.jobId }
        deferredJobs.addLast(entry)
        while (deferredJobs.size > MAX_DEFERRED_JOBS) {
            deferredJobs.removeFirstOrNull()
        }
    }

    /**
     * Queue [job] behind the running turn (deduped, capped — BG-18).
     * Past the pending cap the job is deferred as interrupted with a
     * resume prompt; past the deferred cap too it is rejected with
     * one honest notification (P4-BG-03: deferred was unbounded, so
     * every excess send grew the persisted queue, posted another
     * prompt, and re-committed the whole queue JSON). Duplicate
     * jobIds are checked against pending AND deferred, and the
     * queue is persisted only when it actually changed.
     */
    private fun enqueueJobLocked(job: AgentJob) {
        if (job.jobId == currentJob?.jobId) return
        if (deferredJobs.any { it.job.jobId == job.jobId }) return
        val now = System.currentTimeMillis()
        val admission = synchronized(pendingJobs) {
            when {
                pendingJobs.any { it.job.jobId == job.jobId } -> Admission.DUPLICATE
                pendingJobs.size < MAX_PENDING_JOBS -> {
                    pendingJobs.addLast(
                        AgentCheckpoint.QueuedJob(
                            job, AgentCheckpoint.STATE_QUEUED, now
                        )
                    )
                    Admission.QUEUED
                }
                deferredJobs.size < MAX_DEFERRED_JOBS -> Admission.DEFER
                else -> Admission.REJECT
            }
        }
        when (admission) {
            Admission.DUPLICATE -> {
                refreshQueueStateLocked()
                return // nothing changed; no persist
            }
            Admission.QUEUED -> persistQueueLocked()
            Admission.DEFER -> {
                deferredJobs.addLast(
                    AgentCheckpoint.QueuedJob(
                        job, AgentCheckpoint.STATE_INTERRUPTED, now
                    )
                )
                persistQueueLocked()
                Notifications.notifySafe(
                    this, Notifications.doneId(job.jobId),
                    Notifications.resumeNotification(
                        this, job.jobId, job.chatId,
                        checkpointUpdatedAtMs = now
                    )
                )
            }
            Admission.REJECT -> {
                // One shared notification id + onlyAlertOnce: repeated
                // excess sends replace it instead of spamming prompts
                // for jobs that were never saved anywhere.
                Notifications.notifySafe(
                    this, Notifications.ID_QUEUE_FULL,
                    Notifications.agentDoneNotification(
                        this, job.jobId, job.chatId,
                        "অনেক কাজ জমে আছে",
                        "এই কাজটি নেওয়া যায়নি — চলমান কাজ শেষ হলে আবার পাঠান।",
                        onlyAlertOnce = true
                    )
                )
            }
        }
        refreshQueueStateLocked()
    }

    private enum class Admission { QUEUED, DEFER, DUPLICATE, REJECT }

    /**
     * BG-03: a dying instance must not overwrite a successor's state.
     * Queued/deferred ids survive the reset (in-memory queues, or the
     * persisted ids a caller captured) so the UI watchdog can tell a
     * queued/deferred chat from a stuck one after the service stops.
     */
    private fun resetStateIfCurrent(
        queuedChatIds: List<String> = queuedChatIdsLocked(),
        deferredChatIds: List<String> = deferredChatIdsLocked(),
    ) {
        if (activeInstance === this) {
            _state.value = AgentWorkUiState(
                running = false,
                queuedChatIds = queuedChatIds,
                deferredChatIds = deferredChatIds,
            )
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
            ACTION_STOP -> stopTurn(
                userStopped = true,
                chatId = intent?.getStringExtra(EXTRA_CHAT_ID)
                    ?.takeIf { it.isNotBlank() }
                    ?: intent?.getStringExtra("session_id")
                        ?.takeIf { it.isNotBlank() },
            )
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
                        intent.getStringExtra(EXTRA_SEND_ID),
                        intent.getBooleanExtra(
                            EXTRA_PRE_AUTHORIZED_EDITS, false,
                        ),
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
                        val now = System.currentTimeMillis()
                        AgentCheckpoint.save(
                            this, it, AgentCheckpoint.STATE_INTERRUPTED, now
                        )
                        Notifications.notifySafe(
                            this, Notifications.doneId(it.jobId),
                            Notifications.resumeNotification(
                                this, it.jobId, it.chatId,
                                checkpointUpdatedAtMs = now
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

    private fun runTurn(job: AgentJob, checkpointSaved: Boolean = false) {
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
        // P4-BG-05: the finish tail writes this checkpoint atomically
        // with the dequeued queue (saveWithQueue) before calling here.
        if (!checkpointSaved) {
            AgentCheckpoint.save(this, job, AgentCheckpoint.STATE_RUNNING)
        }
        publishStateLocked(true, job.jobId, job.chatId, job.label)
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
        _state.value = _state.value.copy(
            running = true, jobId = job.jobId, chatId = job.chatId,
            statusText = status,
        )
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
        publishStateLocked(false, job.jobId, job.chatId, "")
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
                val now = System.currentTimeMillis()
                if (hasQueued) {
                    // BG-05: the next queued job overwrites the single
                    // checkpoint slot; defer this outcome so it
                    // survives. P4-BG-05/06: checkpoint + queue in
                    // one commit, one timestamp for entry and prompt
                    // (P4-BG-04 dismiss guard).
                    addDeferredCappedLocked(
                        AgentCheckpoint.QueuedJob(
                            job, AgentCheckpoint.STATE_NEEDS_INPUT, now
                        )
                    )
                    AgentCheckpoint.saveWithQueue(
                        this, job, AgentCheckpoint.STATE_NEEDS_INPUT,
                        queueEntriesLocked(), now
                    )
                } else {
                    AgentCheckpoint.save(this, job, AgentCheckpoint.STATE_NEEDS_INPUT, now)
                }
                Notifications.notifySafe(
                    this, Notifications.doneId(job.jobId),
                    Notifications.agentDoneNotification(
                        this, job.jobId, job.chatId,
                        getString(R.string.ask_question_title), outcome.question,
                        needsInput = true,
                        checkpointUpdatedAtMs = now
                    )
                )
            }
            is AgentTurnOutcome.Failed -> {
                val now = System.currentTimeMillis()
                if (hasQueued) {
                    // BG-05: the next queued job overwrites the single
                    // checkpoint slot; defer this outcome so it
                    // survives. P4-BG-05/06: checkpoint + queue in
                    // one commit, one timestamp for entry and prompt
                    // (P4-BG-04 dismiss guard).
                    addDeferredCappedLocked(
                        AgentCheckpoint.QueuedJob(
                            job, AgentCheckpoint.STATE_INTERRUPTED, now
                        )
                    )
                    AgentCheckpoint.saveWithQueue(
                        this, job, AgentCheckpoint.STATE_INTERRUPTED,
                        queueEntriesLocked(), now
                    )
                } else {
                    AgentCheckpoint.save(this, job, AgentCheckpoint.STATE_INTERRUPTED, now)
                }
                Notifications.notifySafe(
                    this, Notifications.doneId(job.jobId),
                    Notifications.agentDoneNotification(
                        this, job.jobId, job.chatId,
                        getString(R.string.notif_agent_failed_title), outcome.message,
                        clearCheckpointOnDismiss = true,
                        checkpointUpdatedAtMs = now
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
            // P4-BG-05: PEEK, do not dequeue yet. The old order
            // (dequeue + persist, then promote + checkpoint) left a
            // kill window where the next job existed only in memory
            // and the checkpoint still held the finished job.
            val nextEntry = synchronized(pendingJobs) {
                pendingJobs.firstOrNull()
            } ?: break
            val next = nextEntry.job
            // Queued while this turn ran: stay foreground, run it now.
            if (promoteToForeground(next, next.label) == PromoteResult.PRIMARY) {
                val remaining = synchronized(pendingJobs) {
                    pendingJobs.removeFirstOrNull()
                    pendingJobs.toList()
                } + deferredJobs.toList()
                // Atomic: next job's running checkpoint + queue
                // without it, in one commit.
                AgentCheckpoint.saveWithQueue(
                    this, next, AgentCheckpoint.STATE_RUNNING, remaining
                )
                runTurn(next, checkpointSaved = true)
                return
            }
            // BG-01/BG-05: promotion refused for that job — defer it
            // as interrupted (persisted) with a resume prompt instead
            // of overwriting the checkpoint, then try the next one.
            // The persisted queue still holds it as queued until the
            // persist below, so a kill here loses nothing.
            synchronized(pendingJobs) { pendingJobs.removeFirstOrNull() }
            val deferredAtMs = System.currentTimeMillis()
            addDeferredCappedLocked(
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
        // P4-BG-04: carry its original timestamp so an already-posted
        // prompt's dismiss still matches; P4-BG-05/06: one commit.
        val deferred = deferredJobs.removeFirstOrNull()
        if (deferred != null) {
            AgentCheckpoint.saveWithQueue(
                this, deferred.job, deferred.state,
                deferredJobs.toList(), deferred.updatedAtMs
            )
        }
        // Stop only if nothing newer arrived while finishing. If a
        // start command landed meanwhile (latestStartId moved) it
        // has already queued (handled above), started a turn
        // (generation check above), or stopped/checkpointed itself —
        // stopping here with its startId would kill that work.
        refreshQueueStateLocked()
        if (generation == generationAtFinish &&
            latestStartId == startIdAtFinish
        ) {
            stopForegroundCompat()
            stopSelf(startIdAtFinish)
        }
    }

    private fun stopTurn(userStopped: Boolean, chatId: String? = null) {
        synchronized(stateLock) { stopTurnLocked(userStopped, chatId) }
    }

    private fun stopTurnLocked(userStopped: Boolean, chatId: String? = null) {
        // Per-chat STOP (pass-4 wiring): honour chat_id. A queued or
        // deferred chat is dequeued alone; stopping the running chat
        // must not clear other chats' queued work. No chat_id (the
        // notification Stop) keeps the legacy global stop.
        if (userStopped && !chatId.isNullOrBlank()) {
            if (currentJob?.chatId == chatId && turnJob?.isActive == true) {
                stopRunningChatLocked(chatId)
            } else {
                dequeueChatLocked(chatId)
            }
            return
        }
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
            // P4-BG-06: one commit for slot + queue.
            AgentCheckpoint.clearAll(this)
            deferredJobs.clear()
            // P3-BG-08: async clears — the checkpoint/queue are already
            // cleared synchronously above, so no resume prompt can
            // resurrect these turns even if the process dies before
            // the executor runs; only orphaned text would remain.
            PendingTurnStore.clearAsync(this, currentJob?.chatId)
            queuedJobs.forEach { PendingTurnStore.clearAsync(this, it.job.chatId) }
            currentJob = null
            resetStateIfCurrent(emptyList(), emptyList())
        } else {
            // Not a user stop: queued/deferred jobs stay persisted so
            // the boot/resume path can still offer them (BG-05).
            // P4-BG-04: original enqueue timestamps preserved.
            val deferredIds = deferredChatIdsLocked()
            AgentCheckpoint.saveQueue(this, queuedJobs + deferredJobs.toList())
            deferredJobs.clear()
            currentJob = null
            resetStateIfCurrent(
                queuedJobs.mapNotNull { it.job.chatId }, deferredIds,
            )
        }
        stopForegroundCompat()
        // BG-03: stopSelf(latestStartId), never bare stopSelf() — a
        // START delivered after this stop must survive the destroy.
        stopSelf(latestStartId)
    }

    /**
     * Remove only [chatId]'s queued/deferred jobs. The running turn
     * (another chat) is untouched; with no turn running this service
     * was started just for the STOP, so it stops itself after.
     */
    private fun dequeueChatLocked(chatId: String) {
        // A fresh instance (STOP after process death) holds nothing in
        // memory: the persisted queue is the truth then, and writing
        // the empty in-memory queue over it would wipe other chats.
        if (currentJob == null &&
            synchronized(pendingJobs) { pendingJobs.isEmpty() } &&
            deferredJobs.isEmpty()
        ) {
            val persisted = AgentCheckpoint.loadQueue(this)
            for (entry in persisted) {
                if (entry.state == AgentCheckpoint.STATE_QUEUED) {
                    synchronized(pendingJobs) { pendingJobs.addLast(entry) }
                } else {
                    deferredJobs.addLast(entry)
                }
            }
        }
        synchronized(pendingJobs) {
            pendingJobs.removeAll { it.job.chatId == chatId }
        }
        deferredJobs.removeAll { it.job.chatId == chatId }
        PendingTurnStore.clearAsync(this, chatId)
        // Checkpoint slot: clear it only if it belongs to this chat
        // (and is not the running job — that path is stopRunning).
        val slot = AgentCheckpoint.load(this)
        if (slot != null && slot.chatId == chatId &&
            slot.jobId != currentJob?.jobId
        ) {
            val deferred = deferredJobs.removeFirstOrNull()
            if (deferred != null) {
                AgentCheckpoint.saveWithQueue(
                    this, deferred.job, deferred.state,
                    queueEntriesLocked(), deferred.updatedAtMs,
                )
            } else {
                AgentCheckpoint.clearCheckpointAndQueued(
                    this, clearCheckpoint = true, removeJobId = slot.jobId,
                )
                persistQueueLocked()
            }
        } else {
            persistQueueLocked()
        }
        if (turnJob?.isActive == true) {
            refreshQueueStateLocked()
        } else {
            currentJob = null
            resetStateIfCurrent()
            stopForegroundCompat()
            stopSelf(latestStartId)
        }
    }

    /**
     * Stop the running chat only: cancel its turn, drop its own
     * queued/deferred entries, then advance the queue so other
     * chats' work runs instead of being cleared with it.
     */
    private fun stopRunningChatLocked(chatId: String) {
        generation++ // cancelled runner's late outcome is ignored
        turnJob?.cancel()
        turnJob = null
        currentJob = null
        synchronized(pendingJobs) {
            pendingJobs.removeAll { it.job.chatId == chatId }
        }
        deferredJobs.removeAll { it.job.chatId == chatId }
        PendingTurnStore.clearAsync(this, chatId)
        stopWakeLockRenewal()
        stopTurnWatchdog()
        releaseWakeLock()
        // Advance like the finish tail: next queued job runs now;
        // promotion-refused jobs defer with a resume prompt.
        while (true) {
            val nextEntry = synchronized(pendingJobs) {
                pendingJobs.firstOrNull()
            } ?: break
            val next = nextEntry.job
            if (promoteToForeground(next, next.label) == PromoteResult.PRIMARY) {
                val remaining = synchronized(pendingJobs) {
                    pendingJobs.removeFirstOrNull()
                    pendingJobs.toList()
                } + deferredJobs.toList()
                AgentCheckpoint.saveWithQueue(
                    this, next, AgentCheckpoint.STATE_RUNNING, remaining,
                )
                runTurn(next, checkpointSaved = true)
                return
            }
            synchronized(pendingJobs) { pendingJobs.removeFirstOrNull() }
            val deferredAtMs = System.currentTimeMillis()
            addDeferredCappedLocked(
                AgentCheckpoint.QueuedJob(
                    next,
                    AgentCheckpoint.STATE_INTERRUPTED,
                    deferredAtMs,
                )
            )
            persistQueueLocked()
            Notifications.notifySafe(
                this, Notifications.doneId(next.jobId),
                Notifications.resumeNotification(
                    this, next.jobId, next.chatId,
                    checkpointUpdatedAtMs = deferredAtMs,
                )
            )
        }
        // Nothing queued: oldest deferred becomes the checkpoint
        // again, or everything is gone and the slot clears.
        val deferred = deferredJobs.removeFirstOrNull()
        if (deferred != null) {
            AgentCheckpoint.saveWithQueue(
                this, deferred.job, deferred.state,
                deferredJobs.toList(), deferred.updatedAtMs,
            )
        } else {
            AgentCheckpoint.clearAll(this)
        }
        resetStateIfCurrent()
        stopForegroundCompat()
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
        // P4-BG-04/05/06: original queue timestamps, checkpoint +
        // queue in one commit when there is a current job.
        val entries = queuedJobs + deferredJobs.toList()
        if (job != null) {
            AgentCheckpoint.saveWithQueue(
                this, job, AgentCheckpoint.STATE_INTERRUPTED, entries
            )
        } else {
            AgentCheckpoint.saveQueue(this, entries)
        }
        val timeoutDeferredIds = deferredChatIdsLocked()
        deferredJobs.clear()
        if (job != null || queuedJobs.isNotEmpty()) {
            // The turn is cancelled: its owner is dead, so queued
            // jobs get resume prompts too (P4-BG-01 live variant
            // would skip them while a turn runs).
            runCatching {
                ResumeCheckWorker.postResumePrompts(this, ownerDead = true)
            }
        }
        currentJob = null
        resetStateIfCurrent(
            queuedJobs.mapNotNull { it.job.chatId }, timeoutDeferredIds,
        )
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
     * The manifest declares
     * foregroundServiceType="dataSync|specialUse|shortService" plus
     * FOREGROUND_SERVICE_SPECIAL_USE and the special-use subtype
     * property. P4-BG-13 residual, accepted: on API <34 no fallback
     * type exists, and if every type is refused the unpromoted stop
     * can still kill the process — checkpoint + prompt are written
     * first, so the work survives. targetSdk 35 + WorkManager
     * upgrade are scheduled as one device-tested change; add
     * `override` to onTimeout(startId, fgsType) then.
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
        /** P4-BG-03: deferred cap; excess sends are rejected honestly. */
        private const val MAX_DEFERRED_JOBS = 16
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
        private const val EXTRA_SEND_ID = "send_id"
        private const val EXTRA_PRE_AUTHORIZED_EDITS = "pre_authorized_edits"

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

        /**
         * Stop from visible UI. With [chatId], only that chat's work
         * stops (running turn cancelled, its queued/deferred jobs
         * dequeued); without it, the legacy global stop. Notification
         * Stop uses its own PendingIntent (global).
         */
        fun stop(context: Context, chatId: String? = null) {
            try {
                context.startService(
                    Intent(context, AgentWorkService::class.java)
                        .setAction(ACTION_STOP)
                        .apply {
                            if (!chatId.isNullOrBlank()) {
                                putExtra(EXTRA_CHAT_ID, chatId)
                            }
                        }
                )
            } catch (_: IllegalStateException) {
                context.stopService(Intent(context, AgentWorkService::class.java))
            }
        }
    }
}
