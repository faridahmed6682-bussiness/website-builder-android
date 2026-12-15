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
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.BuildEventType
import com.farid.websitebuilder.chat.BuildPhase
import com.farid.websitebuilder.chat.SessionStore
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONArray
import org.json.JSONObject

/**
 * One agent turn handed to [AgentWorkService]. IDs only in every
 * persisted form (checkpoint/queue/intent) — [resumePrompt] is
 * the one in-memory exception: set by the service at run time
 * from the build checkpoint, handed to the runner, and never
 * written to the checkpoint, queue or an intent.
 */
data class AgentJob(
    val jobId: String,
    val chatId: String? = null,
    /** Short label for the progress notification, e.g. the task title. */
    val label: String = "Working…",
    /**
     * P5-BG-03: per-send id binding this job to its [PendingTurnStore]
     * entry. Carried in the checkpoint/queue so a resume can verify it
     * is loading THIS job's text, not a newer same-chat send's.
     */
    val sendId: String? = null,
    /**
     * BuildCheckpoint.resumePrompt() for a resumed job (audit
     * B2), computed by [AgentWorkService] when the job starts
     * and passed through to the turn's system prompt. Null on a
     * fresh job. In-memory only — see class doc.
     */
    val resumePrompt: String? = null,
    /**
     * Continuation turn identity for a resumed job
     * (`jobId-rN`, set by the service from the build
     * checkpoint's migrated turnId). The runner uses it as the
     * turn's idempotency key so the original attempt's
     * incomplete row cannot make the resume a duplicate that
     * never executes. In-memory only, like [resumePrompt]:
     * never written to checkpoint/queue/intent — a later
     * process re-derives it from the checkpoint resume count.
     */
    val continuationId: String? = null
)

sealed interface AgentTurnOutcome {
    data class Done(val summary: String) : AgentTurnOutcome
    /** The turn paused for a user decision; surfaced as a high-priority alert. */
    data class NeedsInput(val question: String) : AgentTurnOutcome
    data class Failed(val message: String) : AgentTurnOutcome

    /**
     * The turn stopped incomplete (loop_detected / max_rounds /
     * deadline_exceeded / truncated / tool_timeout): work so
     * far is saved, the checkpoint + pending turn are retained
     * interrupted, and a resume notification is posted. Never
     * reported as Done.
     */
    data class Incomplete(
        val message: String,
        val finishReason: String = "",
    ) : AgentTurnOutcome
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
    /** P5-BG-02: dismissed jobId -> cutoff updatedAtMs (JSON object). */
    private const val KEY_DISMISSED = "dismissed_json"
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
        val updatedAtMs: Long,
        /** P5-BG-03: send binding for [PendingTurnStore] verification. */
        val sendId: String? = null
    )

    // ---- P5-BG-02 dismiss tombstones ---------------------------------
    // A swipe-dismiss used to clear only the persisted slot/queue; the
    // live service still held the entry in memory and its next queue
    // persist resurrected the prompt the user explicitly dismissed.
    // The tombstone is recorded atomically with the clear (same prefs
    // commit, under this object's monitor — every queue/checkpoint
    // writer here is @Synchronized on it) and every persist path
    // filters entries at or before the cutoff, so no interleaving of
    // dismiss vs finish/enqueue can write the dismissed job back. An
    // entry re-queued AFTER the prompt (newer updatedAtMs) is a new
    // decision and survives, matching the P3-BG-10 dismiss guard.

    private fun dismissedCutoffs(context: Context): MutableMap<String, Long> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DISMISSED, null) ?: return mutableMapOf()
        val obj = runCatching { JSONObject(raw) }.getOrNull()
            ?: return mutableMapOf()
        val map = mutableMapOf<String, Long>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            map[key] = obj.optLong(key, 0L)
        }
        return map
    }

    private fun SharedPreferences.Editor.putDismissed(
        cutoffs: Map<String, Long>
    ): SharedPreferences.Editor {
        // Prune past the checkpoint expiry and cap the set: a tombstone
        // only needs to outlive the entry it blocks (48h, BG-08).
        val now = System.currentTimeMillis()
        val kept = cutoffs.entries
            .filter { now - it.value <= EXPIRY_MS }
            .sortedByDescending { it.value }
            .take(64)
        val obj = JSONObject()
        for ((jobId, cutoff) in kept) obj.put(jobId, cutoff)
        return putString(KEY_DISMISSED, obj.toString())
    }

    /** True when [jobId] was dismissed at/after [updatedAtMs]. */
    @Synchronized
    fun isDismissed(context: Context, jobId: String, updatedAtMs: Long): Boolean {
        val cutoff = dismissedCutoffs(context)[jobId] ?: return false
        return updatedAtMs <= cutoff
    }

    private fun isDismissed(
        cutoffs: Map<String, Long>, jobId: String, updatedAtMs: Long
    ): Boolean = cutoffs[jobId]?.let { updatedAtMs <= it } == true

    data class DismissResult(
        val checkpointCleared: Boolean,
        val queuedRemoved: Boolean,
        /** Cutoff applied: entries newer than this survive. */
        val cutoffMs: Long,
        val dismissedChatIds: Set<String>,
        /** Chats still holding a checkpoint/queue entry after the dismiss. */
        val remainingChatIds: Set<String>,
        val sendId: String?,
    ) {
        val changed: Boolean get() = checkpointCleared || queuedRemoved
    }

    /**
     * P5-BG-02: atomically record the tombstone and clear the slot /
     * queue entry for [jobId] in ONE commit under this object's
     * monitor, so a concurrent service persist either lands entirely
     * before (and is cleared here) or after (and is filtered by the
     * tombstone). [promptedAtMs] is the prompt's checkpoint timestamp
     * (0 = legacy prompt, dismiss whatever exists now).
     */
    @Synchronized
    fun dismissJob(
        context: Context, jobId: String, promptedAtMs: Long
    ): DismissResult {
        val cutoff = if (promptedAtMs > 0L) promptedAtMs
            else System.currentTimeMillis()
        val checkpoint = load(context)
        val queued = loadQueue(context)
        val checkpointCleared = checkpoint != null &&
            checkpoint.jobId == jobId && checkpoint.updatedAtMs <= cutoff
        val queuedEntry = queued.firstOrNull { it.job.jobId == jobId }
        val queuedRemoved = queuedEntry != null &&
            queuedEntry.updatedAtMs <= cutoff
        val dismissedChatIds = buildSet {
            if (checkpointCleared) checkpoint?.chatId?.let { add(it) }
            if (queuedRemoved) queuedEntry?.job?.chatId?.let { add(it) }
        }
        val remainingChatIds = buildSet {
            if (!checkpointCleared) checkpoint?.chatId?.let { add(it) }
            for (entry in queued) {
                if (queuedRemoved && entry.job.jobId == jobId) continue
                entry.job.chatId?.let { add(it) }
            }
        }
        val cutoffs = dismissedCutoffs(context)
        // Keep the later cutoff if this job was dismissed before.
        cutoffs[jobId] = maxOf(cutoffs[jobId] ?: 0L, cutoff)
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putDismissed(cutoffs)
        if (checkpointCleared) editor.removeCheckpoint()
        if (queuedRemoved) {
            editor.putString(
                KEY_QUEUE,
                queueJson(queued.filter { it.job.jobId != jobId })
            )
        }
        commitOrLog(editor, "dismiss checkpoint job")
        return DismissResult(
            checkpointCleared, queuedRemoved, cutoff,
            dismissedChatIds, remainingChatIds,
            // Only a CLEARED entry's send id: a newer checkpoint
            // for the same job (not cleared, P3-BG-10 guard) must
            // not hand its send id to the receiver, which would
            // clear that newer send's pending turn.
            sendId = checkpoint?.takeIf { checkpointCleared }?.sendId
                ?: queuedEntry?.takeIf { queuedRemoved }?.job?.sendId,
        )
    }

    @Synchronized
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
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
        if (isDismissed(dismissedCutoffs(context), job.jobId, updatedAtMs)) {
            // P5-BG-02: never resurrect a dismissed job into the slot;
            // clear it if this job still holds it.
            if (load(context)?.jobId == job.jobId) editor.removeCheckpoint()
            commitOrLog(editor, "save checkpoint (dismissed)")
            return
        }
        commitOrLog(
            editor.putCheckpoint(job, state, updatedAtMs),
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
        .putString("sendId", job.sendId)

    private fun SharedPreferences.Editor.removeCheckpoint(): SharedPreferences.Editor =
        remove("jobId").remove("chatId").remove("label")
            .remove("state").remove("updatedAtMs").remove("sendId")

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

    @Synchronized
    fun load(context: Context): Checkpoint? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val jobId = prefs.getString("jobId", null)
            ?.takeIf { it.isNotBlank() } ?: return null
        val checkpoint = Checkpoint(
            jobId = jobId,
            chatId = prefs.getString("chatId", null)
                ?.takeIf { it.isNotBlank() },
            label = prefs.getString("label", "Working…")
                ?.takeIf { it.isNotBlank() } ?: "Working…",
            // An unknown/corrupt state is an interrupted job, not
            // a fourth state every reader must guess at.
            state = prefs.getString("state", STATE_INTERRUPTED)
                ?.takeIf {
                    it == STATE_RUNNING || it == STATE_NEEDS_INPUT ||
                        it == STATE_INTERRUPTED || it == STATE_QUEUED
                } ?: STATE_INTERRUPTED,
            updatedAtMs = prefs.getLong("updatedAtMs", 0L),
            sendId = prefs.getString("sendId", null)?.takeIf { it.isNotBlank() }
        )
        // BG-08 expiry, enforced here so every reader (boot receiver,
        // resume worker, App.surfaceInterruptedCheckpoint) agrees.
        if (System.currentTimeMillis() - checkpoint.updatedAtMs > EXPIRY_MS) {
            clear(context)
            // P5-BG-10/08: the expired job's turn text and prompt go
            // with it instead of orphaning text / a dead tap.
            PendingTurnStore.clearForJobAsync(
                context, checkpoint.jobId, checkpoint.chatId, checkpoint.sendId
            )
            Notifications.cancel(context, Notifications.doneId(checkpoint.jobId))
            return null
        }
        // P5-BG-02: a dismissed slot entry is gone even if a writer
        // raced the tombstone in before it was recorded.
        if (isDismissed(dismissedCutoffs(context), jobId, checkpoint.updatedAtMs)) {
            clear(context)
            return null
        }
        return checkpoint
    }

    /**
     * Clears only the single checkpoint slot, never the persisted
     * queue. Synchronized like every other writer here: an
     * unsynchronised clear could commit AFTER a concurrent save
     * and delete the checkpoint that save just wrote.
     */
    @Synchronized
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

    /**
     * Clear the slot only if it still holds [jobId], atomically
     * under this object's monitor. A load-check-then-[clear]
     * sequence raced a concurrent save/promote/dismiss: the slot
     * could be handed to a newer job between the check and the
     * clear, and the unconditional clear then deleted that newer
     * job's checkpoint. Returns whether the slot was cleared.
     */
    @Synchronized
    fun clearIfJob(context: Context, jobId: String): Boolean {
        if (load(context)?.jobId != jobId) return false
        clear(context)
        return true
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
                    .put("sendId", entry.job.sendId ?: JSONObject.NULL)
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
        // P5-BG-02: dismissed entries never write back.
        val cutoffs = dismissedCutoffs(context)
        val kept = entries.filter {
            !isDismissed(cutoffs, it.job.jobId, it.updatedAtMs)
        }
        commitOrLog(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_QUEUE, queueJson(kept)),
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
        // P5-BG-02: dismissed slot/queue entries never write back.
        val cutoffs = dismissedCutoffs(context)
        val kept = entries.filter {
            !isDismissed(cutoffs, it.job.jobId, it.updatedAtMs)
        }
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_QUEUE, queueJson(kept))
        if (isDismissed(cutoffs, job.jobId, updatedAtMs)) {
            if (load(context)?.jobId == job.jobId) editor.removeCheckpoint()
        } else {
            editor.putCheckpoint(job, state, updatedAtMs)
        }
        commitOrLog(editor, "save checkpoint with queue")
    }

    /**
     * P4-BG-06: dismiss path — clear the checkpoint slot and/or one
     * queued entry in ONE commit instead of clear() + removeQueued()
     * stacking two fsyncs in the broadcast receiver.
     *
     * When [removeJobId] is given, the slot is cleared only if it
     * still holds that job, checked here under the monitor:
     * callers used to load-check the slot jobId themselves and pass
     * the verdict in as [clearCheckpoint], and a save/promote
     * landing between that check and this clear handed the slot to
     * a newer job whose checkpoint the clear then deleted.
     */
    @Synchronized
    fun clearCheckpointAndQueued(
        context: Context,
        clearCheckpoint: Boolean,
        removeJobId: String?
    ) {
        if (!clearCheckpoint && removeJobId == null) return
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (clearCheckpoint &&
            (removeJobId == null || load(context)?.jobId == removeJobId)
        ) {
            editor.removeCheckpoint()
        }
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
    @Synchronized
    fun findResumable(context: Context, jobId: String): Checkpoint? {
        load(context)?.takeIf { it.jobId == jobId }?.let { return it }
        return loadQueue(context).firstOrNull { it.job.jobId == jobId }?.let {
            Checkpoint(
                it.job.jobId, it.job.chatId, it.job.label, it.state,
                it.updatedAtMs, it.job.sendId
            )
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
                QueuedJob(
                    AgentJob(it.jobId, it.chatId, it.label, it.sendId),
                    it.state, it.updatedAtMs
                )
            })
        saveWithQueue(
            context, entry.job, entry.state, remaining, entry.updatedAtMs
        )
        return Checkpoint(
            entry.job.jobId, entry.job.chatId, entry.job.label,
            entry.state, entry.updatedAtMs, entry.job.sendId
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
            if (now - updatedAtMs > EXPIRY_MS) {
                // BG-08 + P5-BG-10/08: expired entry's text/prompt go too.
                PendingTurnStore.clearForJobAsync(
                    context, jobId,
                    obj.optString("chatId").takeIf {
                        it.isNotBlank() && it != "null"
                    },
                    obj.optString("sendId").takeIf {
                        it.isNotBlank() && it != "null"
                    },
                )
                Notifications.cancel(context, Notifications.doneId(jobId))
                continue
            }
            // P5-BG-02: dismissed entries stay gone.
            if (isDismissed(dismissedCutoffs(context), jobId, updatedAtMs)) {
                continue
            }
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
                        label = obj.optString("label", "Working…")
                            .takeIf { it.isNotBlank() } ?: "Working…",
                        sendId = obj.optString("sendId").takeIf {
                            it.isNotBlank() && it != "null"
                        }
                    ),
                    state = obj.optString("state", STATE_QUEUED)
                        .takeIf {
                            it == STATE_QUEUED ||
                                it == STATE_NEEDS_INPUT ||
                                it == STATE_INTERRUPTED ||
                                it == STATE_RUNNING
                        } ?: STATE_INTERRUPTED,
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

    /**
     * Persist a user stop/dismiss BEFORE the queue advance is
     * deferred behind the cancelled runner's join: clear the slot
     * (only if it still holds [slotJobId]) and write the surviving
     * queue in ONE commit. Without this, process death during the
     * join left the stopped job's slot at STATE_RUNNING plus its
     * removed queue entries on disk, and the boot/resume path
     * resurrected work the user explicitly stopped.
     */
    @Synchronized
    fun clearSlotAndSaveQueue(
        context: Context,
        slotJobId: String?,
        entries: List<QueuedJob>
    ) {
        val cutoffs = dismissedCutoffs(context)
        val kept = entries.filter {
            !isDismissed(cutoffs, it.job.jobId, it.updatedAtMs)
        }
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_QUEUE, queueJson(kept))
        if (slotJobId != null && load(context)?.jobId == slotJobId) {
            editor.removeCheckpoint()
        }
        commitOrLog(editor, "clear stopped slot and save queue")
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
 * Persisted pending turn (text + mode) for resume-after-death.
 *
 * The in-memory stash in core/App dies with the process, and [AgentJob] /
 * [AgentCheckpoint] deliberately carry ids only — so a killed turn could
 * offer "resume" with nothing to resume. This store is the missing half:
 * written when the user sends, read back by the runner when the memory
 * stash is gone, and cleared only when the turn finishes Done or the
 * user stops it on purpose. A Failed / timed-out / killed turn keeps
 * its text so the resume tap can re-run it. Text is capped so a huge
 * attachment prompt cannot bloat SharedPreferences — over-cap turns
 * stay memory-only and resume then fails honestly instead of truncating.
 *
 * P5-BG-03: entries are PER JOB, not one slot per chat. Two sends in
 * one chat (first running, second queued) used to overwrite each
 * other, so resuming job 1 after process death ran job 2's text under
 * job 1's id and job 2 then ran it again. A save carrying a jobId
 * writes key `job:<jobId>` (with session/send ids inside); [load]
 * with a jobId (and/or expected sendId) returns only that job's text
 * and null on a binding mismatch — the honest "re-send" surface, never
 * another send's text. Saves without a jobId (the App stash, until it
 * passes one) keep the legacy per-chat key; a plain per-chat [load]
 * refuses to guess when several per-job entries for the chat disagree.
 */
object PendingTurnStore {
    private const val PREFS = "pending_turns"
    private const val KEY_MAP = "turns_json"
    private const val JOB_KEY_PREFIX = "job:"
    private const val MAX_TEXT_CHARS = 100_000
    /** Persisted pre-authorisation honoured window (M4): 6 hours. */
    private const val PRE_AUTH_EXPIRY_MS = 6L * 60 * 60 * 1000
    // BG-17: the map must not grow unbounded (kept after failure).
    // Oldest entries are evicted past these caps.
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

    private fun submitTracked(task: () -> Unit): Future<*>? =
        synchronized(submitLock) {
            val submitted = runCatching { saveExecutor.submit(task) }
                .getOrNull()
            if (submitted != null) {
                pendingSave = submitted
                submitted
            } else {
                // Executor refused (shutdown / thread creation
                // failure): run inline instead of silently dropping
                // the save/clear — the async callers have no
                // fallback of their own, so a dropped clear left a
                // dismissed/stopped turn armed for resume. Ordering
                // is preserved: submitLock is held, so no later
                // submit can overtake this task.
                runCatching { task() }
                CompletableFuture.completedFuture(Unit)
                    .also { pendingSave = it }
            }
        }

    data class StoredTurn(
        val text: String,
        val mode: String,
        /** Per-send id, so clears match this send, not just its text. */
        val sendId: String? = null,
        /** User pre-approved project edits for this turn. */
        val preAuthorizedProjectEdits: Boolean = false,
        /** P5-BG-03: job this entry is bound to, when known. */
        val jobId: String? = null,
    )

    /**
     * Synchronous save, ordered on the store executor (P5-BG-10: a
     * direct write used to bypass executor ordering, so a queued
     * clearAsync could land after it and delete the just-saved turn).
     * Submits and awaits (bounded); on timeout the future stays
     * tracked so the next [load] awaits it again instead of the
     * write becoming invisible to ordering.
     */
    fun save(
        context: Context,
        sessionId: String,
        text: String,
        mode: String,
        sendId: String? = null,
        preAuthorizedProjectEdits: Boolean = false,
        jobId: String? = null,
    ) {
        val appContext = context.applicationContext
        val future = submitTracked {
            saveInternal(
                appContext, sessionId, text, mode, sendId,
                preAuthorizedProjectEdits, jobId,
            )
        }
        if (future == null) {
            saveInternal(
                appContext, sessionId, text, mode, sendId,
                preAuthorizedProjectEdits, jobId,
            )
        } else {
            awaitFuture(future)
        }
    }

    private fun saveInternal(
        context: Context,
        sessionId: String,
        text: String,
        mode: String,
        sendId: String?,
        preAuthorizedProjectEdits: Boolean,
        jobId: String?,
    ) {
        if (sessionId.isBlank() || text.isBlank() || text.length > MAX_TEXT_CHARS) return
        synchronized(this) {
            val map = loadMap(context)
            val key = if (!jobId.isNullOrBlank()) JOB_KEY_PREFIX + jobId
                else sessionId
            map.put(
                key,
                JSONObject()
                    .put("text", text)
                    .put("mode", mode)
                    .put("ts", System.currentTimeMillis())
                    .put("session_id", sessionId)
                    .apply {
                        if (!sendId.isNullOrBlank()) put("send_id", sendId)
                        if (!jobId.isNullOrBlank()) put("job_id", jobId)
                        if (preAuthorizedProjectEdits) {
                            put("pre_authorized_edits", true)
                        }
                    },
            )
            evictOldest(map, keepKey = key)
            writeMap(context, map)
        }
    }

    /**
     * BG-17: the full-map JSON rewrite + commit() on the main thread
     * (onStartCommand) is jank / ANR risk as chats accumulate.
     * [saveAsync] moves it to the store executor; [load] awaits the
     * pending write first, so the runner can never read before the
     * turn is stored. The only loss window is process death in the
     * milliseconds before the executor runs.
     */
    fun saveAsync(
        context: Context,
        sessionId: String,
        text: String,
        mode: String,
        sendId: String? = null,
        preAuthorizedProjectEdits: Boolean = false,
        jobId: String? = null,
    ) {
        val appContext = context.applicationContext
        submitTracked {
            saveInternal(
                appContext, sessionId, text, mode, sendId,
                preAuthorizedProjectEdits, jobId,
            )
        }
    }

    /**
     * Await [future] bounded. True when the task is finished —
     * including finished exceptionally: a failed save/clear is
     * done, and keeping it tracked made every later [load] re-await
     * the same corpse instead of reading the store. Only a genuine
     * timeout keeps it tracked (P5-BG-10), so the next load awaits
     * the same write instead of reading past it.
     */
    private fun awaitBounded(future: Future<*>): Boolean =
        try {
            future.get(5, TimeUnit.SECONDS)
            true
        } catch (_: TimeoutException) {
            false
        } catch (_: ExecutionException) {
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

    /** Await [future]; keep it tracked on timeout (P5-BG-10). */
    private fun awaitFuture(future: Future<*>) {
        if (awaitBounded(future)) {
            synchronized(submitLock) {
                if (pendingSave === future) pendingSave = null
            }
        }
    }

    private fun awaitPendingSave() {
        // P4-BG-07: await the LATEST submitted task, not whichever
        // future happened to be referenced when we started: a newer
        // submit landing while we wait must also complete first
        // (single-thread executor = awaiting it covers the earlier).
        while (true) {
            val future = synchronized(submitLock) { pendingSave } ?: return
            // P5-BG-10: a timed-out future stays tracked; dropping it
            // let later loads read before a still-queued save landed.
            if (!awaitBounded(future)) return
            synchronized(submitLock) {
                if (pendingSave === future) {
                    pendingSave = null
                    return
                }
            }
        }
    }

    private fun entryToTurn(entry: JSONObject): StoredTurn? {
        val text = entry.optString("text")
        if (text.isBlank()) return null
        // Pre-authorisation expiry (chat-engine M4): the persisted
        // flag used to survive indefinitely. It is honoured only
        // for a resume within PRE_AUTH_EXPIRY_MS of the send;
        // missing/stale ts fails closed (edits ask again).
        val ts = entry.optLong("ts", 0L)
        val preAuthorized = entry.optBoolean(
            "pre_authorized_edits", false,
        ) && ts > 0L &&
            System.currentTimeMillis() - ts in 0..PRE_AUTH_EXPIRY_MS
        return StoredTurn(
            text,
            entry.optString("mode", "coder"),
            entry.optString("send_id").takeIf { it.isNotBlank() },
            preAuthorized,
            entry.optString("job_id").takeIf { it.isNotBlank() },
        )
    }

    /**
     * Load the turn for [sessionId]. With [jobId] / [expectedSendId]
     * (P5-BG-03) only that job's/send's text is returned — a mismatch
     * is null (honest re-send), never a newer same-chat send's text.
     * Without either, the legacy per-chat entry is returned unless
     * several per-job entries for the chat make the choice ambiguous,
     * in which case null beats running the wrong text twice.
     */
    fun load(
        context: Context,
        sessionId: String,
        jobId: String? = null,
        expectedSendId: String? = null,
    ): StoredTurn? {
        awaitPendingSave()
        return synchronized(this) {
            val map = loadMap(context)
            if (!jobId.isNullOrBlank()) {
                map.optJSONObject(JOB_KEY_PREFIX + jobId)?.let { entry ->
                    val entrySession = entry.optString("session_id")
                        .takeIf { it.isNotBlank() }
                    if (entrySession != null && entrySession != sessionId) {
                        return@synchronized null
                    }
                    val turn = entryToTurn(entry) ?: return@synchronized null
                    if (!expectedSendId.isNullOrBlank() &&
                        turn.sendId != null && turn.sendId != expectedSendId
                    ) {
                        return@synchronized null
                    }
                    return@synchronized turn
                }
                // No per-job entry (legacy save): fall through to the
                // sendId-verified lookup below; unverified legacy text
                // is only accepted when no send binding is expected.
                if (expectedSendId.isNullOrBlank()) {
                    return@synchronized loadLegacyLocked(map, sessionId)
                }
            }
            if (!expectedSendId.isNullOrBlank()) {
                // Find the entry bound to this send, wherever it lives.
                val keys = map.keys()
                while (keys.hasNext()) {
                    val entry = map.optJSONObject(keys.next()) ?: continue
                    if (entry.optString("send_id") != expectedSendId) continue
                    val entrySession = entry.optString("session_id")
                        .takeIf { it.isNotBlank() }
                    if (entrySession != null && entrySession != sessionId) {
                        continue
                    }
                    return@synchronized entryToTurn(entry)
                }
                return@synchronized null
            }
            loadLegacyLocked(map, sessionId)
        }
    }

    /** P5-BG-03 convenience: the turn bound to [jobId], or null. */
    fun loadForJob(
        context: Context,
        jobId: String,
        sessionId: String? = null,
        expectedSendId: String? = null,
    ): StoredTurn? {
        awaitPendingSave()
        return synchronized(this) {
            val entry = loadMap(context)
                .optJSONObject(JOB_KEY_PREFIX + jobId)
                ?: return@synchronized null
            val entrySession = entry.optString("session_id")
                .takeIf { it.isNotBlank() }
            if (!sessionId.isNullOrBlank() && entrySession != null &&
                entrySession != sessionId
            ) {
                return@synchronized null
            }
            val turn = entryToTurn(entry) ?: return@synchronized null
            if (!expectedSendId.isNullOrBlank() && turn.sendId != null &&
                turn.sendId != expectedSendId
            ) {
                return@synchronized null
            }
            turn
        }
    }

    private fun loadLegacyLocked(map: JSONObject, sessionId: String): StoredTurn? {
        // Per-job entries for this chat: if several distinct sends are
        // waiting, the legacy slot (newest send) cannot be attributed
        // to the job being resumed — refuse rather than duplicate.
        val jobSendIds = mutableSetOf<String>()
        var singleJobTurn: StoredTurn? = null
        var jobEntries = 0
        val keys = map.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (!key.startsWith(JOB_KEY_PREFIX)) continue
            val entry = map.optJSONObject(key) ?: continue
            if (entry.optString("session_id") != sessionId) continue
            jobEntries++
            entry.optString("send_id").takeIf { it.isNotBlank() }
                ?.let { jobSendIds.add(it) }
            singleJobTurn = entryToTurn(entry)
        }
        val legacy = map.optJSONObject(sessionId)?.let { entryToTurn(it) }
        if (jobEntries >= 2 && jobSendIds.size >= 2) return null
        if (legacy != null) return legacy
        // No legacy slot (sender bypassed the App stash): one per-job
        // entry for the chat is unambiguous.
        return if (jobEntries == 1) singleJobTurn else null
    }

    fun clear(context: Context, sessionId: String?) {
        if (sessionId.isNullOrBlank()) return
        // P4-BG-07: route through the executor and await THAT task,
        // so the clear is ordered after every earlier save and
        // before every later one. Awaiting only the previously
        // pending save let a save submitted in between land after
        // the delete and resurrect the cleared turn.
        val appContext = context.applicationContext
        val future = submitTracked { clearInternal(appContext, sessionId) }
        if (future == null) {
            clearInternal(appContext, sessionId)
        } else {
            awaitFuture(future)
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
            var changed = false
            if (map.has(sessionId)) {
                map.remove(sessionId)
                changed = true
            }
            // P5-BG-03: per-job entries for the chat go too.
            val keys = mutableListOf<String>()
            val iterator = map.keys()
            while (iterator.hasNext()) keys.add(iterator.next())
            for (key in keys) {
                if (!key.startsWith(JOB_KEY_PREFIX)) continue
                if (map.optJSONObject(key)?.optString("session_id") == sessionId) {
                    map.remove(key)
                    changed = true
                }
            }
            if (changed) writeMap(context, map)
        }
    }

    /**
     * P5-BG-03/10/15: clear one job's entry (dismiss / reject /
     * expiry / eviction), plus the legacy chat slot only when it is
     * bound to the same send — another job's text for the chat must
     * survive. Ordered on the store executor.
     */
    fun clearForJobAsync(
        context: Context,
        jobId: String?,
        sessionId: String? = null,
        sendId: String? = null,
    ) {
        if (jobId.isNullOrBlank() && sendId.isNullOrBlank()) return
        val appContext = context.applicationContext
        submitTracked {
            synchronized(this) {
                val map = loadMap(appContext)
                var changed = false
                if (!jobId.isNullOrBlank() &&
                    map.has(JOB_KEY_PREFIX + jobId)
                ) {
                    map.remove(JOB_KEY_PREFIX + jobId)
                    changed = true
                }
                if (!sendId.isNullOrBlank()) {
                    // Send-bound clear with no jobId (or a jobId
                    // whose entry is already gone): the per-job
                    // entry carrying this send must go too — it
                    // used to survive and arm a later resume with
                    // a dismissed/rejected send's text.
                    val keys = mutableListOf<String>()
                    val iterator = map.keys()
                    while (iterator.hasNext()) keys.add(iterator.next())
                    for (key in keys) {
                        if (!key.startsWith(JOB_KEY_PREFIX)) continue
                        val entry = map.optJSONObject(key) ?: continue
                        if (entry.optString("send_id") != sendId) continue
                        if (!sessionId.isNullOrBlank() &&
                            entry.optString("session_id") != sessionId
                        ) {
                            continue
                        }
                        map.remove(key)
                        changed = true
                    }
                }
                if (!sessionId.isNullOrBlank() && !sendId.isNullOrBlank()) {
                    val legacy = map.optJSONObject(sessionId)
                    if (legacy?.optString("send_id") == sendId) {
                        map.remove(sessionId)
                        changed = true
                    }
                }
                if (changed) writeMap(appContext, map)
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
     *
     * P5-BG-03: with [jobId], that job's entry is cleared on a
     * send/text match; the legacy slot is cleared only on the same
     * match, so a queued newer send's entries survive either way.
     */
    fun clearIfMatches(
        context: Context,
        sessionId: String,
        text: String,
        sendId: String? = null,
        jobId: String? = null,
    ) {
        if (sessionId.isBlank() && jobId.isNullOrBlank()) return
        val appContext = context.applicationContext
        submitTracked {
            synchronized(this) {
                val map = loadMap(appContext)
                var changed = false
                fun matches(entry: JSONObject?): Boolean {
                    if (entry == null) return false
                    // Match on sendId when both sides carry one: two
                    // sends with identical text are different turns, and
                    // clearing by text alone could delete the newer one.
                    // Legacy entries without a send_id fall back to text.
                    val storedSendId = entry.optString("send_id")
                        .takeIf { it.isNotBlank() }
                    return if (!sendId.isNullOrBlank() && storedSendId != null) {
                        storedSendId == sendId
                    } else {
                        entry.optString("text") == text
                    }
                }
                if (!jobId.isNullOrBlank()) {
                    val key = JOB_KEY_PREFIX + jobId
                    if (matches(map.optJSONObject(key))) {
                        map.remove(key)
                        changed = true
                    }
                }
                if (sessionId.isNotBlank() &&
                    matches(map.optJSONObject(sessionId))
                ) {
                    map.remove(sessionId)
                    changed = true
                }
                if (changed) writeMap(appContext, map)
            }
        }
    }

    /** BG-17: evict oldest entries (by stored ts) past the caps. */
    private fun evictOldest(map: JSONObject, keepKey: String) {
        while (map.length() > MAX_ENTRIES || totalChars(map) > MAX_TOTAL_CHARS) {
            var oldestKey: String? = null
            var oldestTs = Long.MAX_VALUE
            val keys = map.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key == keepKey) continue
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
/**
 * Classifies the runner's progress strings (tool summaries like
 * `write_file index.html`, `read_skill`, `delegate_slices`, plus
 * free-text status lines) into build-checkpoint notes: skill load,
 * omo (delegate_slices / omo_coordinate), preview, file written,
 * verifying. Pure string logic — unit-testable without Android.
 */
object BuildProgressClassifier {

    data class Note(val type: String, val detail: String = "")

    fun classify(status: String): List<Note> {
        val text = status.trim().replace(Regex("\\s+"), " ")
        if (text.isEmpty()) return emptyList()
        val tool = text.substringBefore(' ')
        val rest = text.removePrefix(tool).trim()
        return when (tool) {
            "read_skill", "list_skills" -> listOf(
                Note(
                    BuildEventType.SKILL_LOAD,
                    rest.ifBlank { tool },
                ),
            )
            // Site alias included: stored/original progress
            // strings keep the omo_coordinate spelling.
            "delegate_slices", "omo_coordinate" -> listOf(
                Note(BuildEventType.OMO, rest),
            )
            "write_file", "append_file", "edit_file" -> {
                val path = rest.substringBefore(' ')
                if (path.isBlank()) {
                    emptyList()
                } else if (path.substringAfterLast('/') == "index.html") {
                    listOf(
                        Note(BuildEventType.FILE_WRITTEN, path),
                        Note(BuildEventType.PREVIEW, path),
                    )
                } else {
                    listOf(Note(BuildEventType.FILE_WRITTEN, path))
                }
            }
            else -> {
                val lower = text.lowercase()
                when {
                    "preview" in lower -> listOf(
                        Note(
                            BuildEventType.PREVIEW,
                            if ("index.html" in lower) "index.html" else "",
                        ),
                    )
                    "verif" in lower || "build check" in lower -> listOf(
                        Note(BuildEventType.VERIFYING, text.take(200)),
                    )
                    else -> emptyList()
                }
            }
        }
    }

    /**
     * True when a failure message reads as the provider stream
     * ending early (EOF / dropped connection mid-stream) rather
     * than a model/tool error — those turns resume from the build
     * checkpoint instead of surfacing as a fresh duplicate Error.
     */
    fun isStreamEndFailure(message: String): Boolean {
        val lower = message.lowercase()
        // "eof" as a word only: as a substring it also matches
        // "thereof" / "whereof" in ordinary model/tool errors,
        // which then resumed as stream-EOF instead of surfacing.
        if (Regex("\\beof\\b").containsMatchIn(lower)) return true
        return listOf(
            "stream ended", "stream closed", "end of stream",
            "unexpected end", "connection closed", "connection reset",
            "broken pipe", "socket closed", "stream interrupted",
            "incomplete stream", "incomplete response",
            "stream timeout", "read timed out",
        ).any { it in lower }
    }
}

class AgentWorkService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var turnJob: Job? = null
    /**
     * Cancelled turn whose queue-advance is deferred until it has
     * actually finished (join-before-advance). Guarded by
     * [stateLock]; identity-compared in the completion handler so
     * a global stop / timeout / destroy that superseded the
     * deferred advance makes the handler a no-op. While set, new
     * starts queue behind it instead of running concurrently with
     * the dying runner. Join checks use isCompleted, not
     * isActive: a cancelling Job already reports isActive=false.
     */
    private var advanceAfterStopJob: Job? = null
    /** Bounded join deadline for [advanceAfterStopJob]; see
     *  [advanceOrStopAfterJoinLocked]. Guarded by [stateLock]. */
    private var advanceAfterStopDeadline: Runnable? = null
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
    /** P5-BG-01: persisted queue merged into memory once per instance. */
    private var queueRehydrated = false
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

    /**
     * Per-chat build checkpoint store (plan/files/tools/phase +
     * event log). SessionStore depends only on core models, so bg
     * can own this directly; the turn itself still runs through
     * the [AgentEngineBridge] port.
     */
    private val buildStore: SessionStore by lazy { SessionStore(this) }

    /** Last progress note recorded, so started+finished repeats skip IO. */
    @Volatile private var lastBuildNoteKey: String = ""

    /** Log one build event (Logcat + the persisted per-chat log). */
    private fun logBuildEvent(
        chatId: String?,
        jobId: String,
        type: String,
        detail: String = "",
    ) {
        val safeDetail = detail.replace(Regex("\\s+"), " ").take(200)
        Log.i(
            TAG_BUILD,
            "$type chat=${chatId ?: "-"} turn=$jobId $safeDetail".trim(),
        )
    }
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
            // Alive across the join-before-advance too: turnJob is
            // already cleared there, but the cancelled runner is
            // still unwinding and the queue has not advanced — the
            // timed lock must not lapse under it.
            if (turnJob?.isActive != true &&
                advanceAfterStopJob?.isCompleted != false
            ) {
                return
            }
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
            val evicted = deferredJobs.removeFirstOrNull() ?: break
            // P5-BG-08: eviction was silent and its already-posted
            // prompt became a dead tap. Cancel the prompt, drop its
            // turn text, and surface it on the shared queue-full alert.
            Notifications.cancel(this, Notifications.doneId(evicted.job.jobId))
            PendingTurnStore.clearForJobAsync(
                this, evicted.job.jobId, evicted.job.chatId, evicted.job.sendId
            )
            Notifications.notifySafe(
                this, Notifications.ID_QUEUE_FULL,
                Notifications.agentDoneNotification(
                    this, evicted.job.jobId, evicted.job.chatId,
                    "Too many queued tasks",
                    "The oldest waiting task was dropped — send it again if needed.",
                    onlyAlertOnce = true
                )
            )
        }
    }

    private fun cancelPrompt(jobId: String?) {
        if (!jobId.isNullOrBlank()) {
            Notifications.cancel(this, Notifications.doneId(jobId))
        }
    }

    /**
     * P5-BG-01: merge the persisted queue (and a displaced checkpoint
     * slot) into this instance's in-memory queues ONCE, before any
     * persist can overwrite them. A fresh instance used to start
     * empty while the persisted queue held pre-death queued/deferred
     * jobs; the first enqueue/finish/stop persist then erased them.
     * [excludeJobId] is the job about to run (resume/start) — it must
     * not also sit in the queues. Queued entries stay pending (they
     * run after the current turn); deferred outcomes stay deferred.
     * A slot held by another job (interrupted/needs-input, or a
     * `running` slot whose owner died with the old process) is
     * displaced into deferred and persisted immediately, so the
     * starting job's checkpoint save cannot overwrite it into oblivion.
     * Dismissed/expired entries are already filtered by loadQueue/load.
     * Caller holds [stateLock].
     */
    private fun rehydrateQueueLocked(excludeJobId: String? = null) {
        if (queueRehydrated) return
        queueRehydrated = true
        val known = mutableSetOf<String>()
        currentJob?.jobId?.let { known.add(it) }
        excludeJobId?.let { known.add(it) }
        synchronized(pendingJobs) {
            pendingJobs.forEach { known.add(it.job.jobId) }
        }
        deferredJobs.forEach { known.add(it.job.jobId) }
        var changed = false
        for (entry in AgentCheckpoint.loadQueue(this)) {
            if (!known.add(entry.job.jobId)) continue
            if (entry.state == AgentCheckpoint.STATE_QUEUED &&
                synchronized(pendingJobs) { pendingJobs.size } <
                MAX_PENDING_JOBS
            ) {
                synchronized(pendingJobs) { pendingJobs.addLast(entry) }
            } else if (entry.state == AgentCheckpoint.STATE_QUEUED) {
                // Persisted queue past the pending cap (older build
                // / corrupt prefs): excess jobs defer with a resume
                // prompt instead of rehydrating an unbounded
                // pending queue the caps exist to prevent.
                addDeferredCappedLocked(
                    entry.copy(state = AgentCheckpoint.STATE_INTERRUPTED)
                )
            } else {
                addDeferredCappedLocked(entry)
            }
            changed = true
        }
        val slot = AgentCheckpoint.load(this)
        if (slot != null && slot.jobId !in known) {
            val displacedState =
                if (slot.state == AgentCheckpoint.STATE_RUNNING ||
                    slot.state == AgentCheckpoint.STATE_QUEUED
                ) {
                    // Owner process is gone (fresh instance): the
                    // slot job was interrupted, not still running.
                    // A queued slot is likewise meaningless — the
                    // slot holds finished/running outcomes only.
                    AgentCheckpoint.STATE_INTERRUPTED
                } else {
                    slot.state
                }
            addDeferredCappedLocked(
                AgentCheckpoint.QueuedJob(
                    AgentJob(slot.jobId, slot.chatId, slot.label, slot.sendId),
                    displacedState, slot.updatedAtMs
                )
            )
            changed = true
        }
        if (changed) persistQueueLocked()
    }

    /**
     * P5-BG-02: a prompt dismiss reached the live service. Remove the
     * job from the in-memory queues (entries at/before [cutoffMs];
     * a newer re-queue survives), cancel its prompt, and persist —
     * the tombstone recorded by [AgentCheckpoint.dismissJob] already
     * filters every persist path, this keeps memory and UI state in
     * step too. If the dismissed job just started running (dismiss
     * raced the finish tail), cancel that turn and advance the queue:
     * dismiss is a permanent "no" (BG-08).
     */
    private fun dismissJob(jobId: String, cutoffMs: Long) {
        synchronized(stateLock) {
            rehydrateQueueLocked()
            val removed = mutableListOf<AgentCheckpoint.QueuedJob>()
            synchronized(pendingJobs) {
                pendingJobs.filter {
                    it.job.jobId == jobId && it.updatedAtMs <= cutoffMs
                }.forEach { removed.add(it) }
                pendingJobs.removeAll {
                    it.job.jobId == jobId && it.updatedAtMs <= cutoffMs
                }
            }
            deferredJobs.filter {
                it.job.jobId == jobId && it.updatedAtMs <= cutoffMs
            }.forEach { removed.add(it) }
            deferredJobs.removeAll {
                it.job.jobId == jobId && it.updatedAtMs <= cutoffMs
            }
            // P3-BG-10 guard, in-memory side: an entry re-queued
            // AFTER the dismissed prompt (newer updatedAtMs) is a
            // new decision and survives — including its prompt and,
            // if it already started, its turn. The old code
            // cancelled the prompt (same notification id) and the
            // running turn unconditionally, so dismissing a stale
            // prompt killed the newer send it was guarding.
            val hasNewerEntry =
                synchronized(pendingJobs) {
                    pendingJobs.any {
                        it.job.jobId == jobId && it.updatedAtMs > cutoffMs
                    }
                } || deferredJobs.any {
                    it.job.jobId == jobId && it.updatedAtMs > cutoffMs
                }
            val running = currentJob
            val runningIsNewer = running?.jobId == jobId &&
                AgentCheckpoint.load(this)?.let { slot ->
                    slot.jobId == jobId && slot.updatedAtMs > cutoffMs
                } == true
            if (!hasNewerEntry && !runningIsNewer) {
                cancelPrompt(jobId)
            }
            if (running?.jobId == jobId && turnJob?.isActive == true &&
                !runningIsNewer
            ) {
                generation++
                val cancelled = turnJob
                cancelled?.cancel()
                turnJob = null
                currentJob = null
                PendingTurnStore.clearForJobAsync(
                    this, jobId, running.chatId, running.sendId
                )
                // Persist the dismiss BEFORE deferring the advance
                // behind the join (slot + surviving queue, one
                // commit): death during the join must not resurrect
                // the dismissed job as an interrupted resume prompt.
                // Renewal/watchdog stay alive across the join;
                // advanceOrStopLocked stops them if the queue drains.
                AgentCheckpoint.clearSlotAndSaveQueue(
                    this, jobId, queueEntriesLocked()
                )
                // Join before advance: next job starts only once
                // the dismissed runner has actually finished.
                advanceOrStopAfterJoinLocked(cancelled)
                return@synchronized
            }
            if (removed.isNotEmpty()) {
                persistQueueLocked()
            }
            // Refresh even when nothing was removed from the
            // in-memory queues: the dismiss may have cleared only
            // the checkpoint slot, and the published queued/
            // deferred ids must not keep naming the dismissed chat.
            if (turnJob?.isActive == true) {
                refreshQueueStateLocked()
            } else {
                // P5-BG-04: idle service runs nothing
                // automatically; queued chats are deferred.
                resetStateIfCurrent(
                    emptyList(),
                    (queuedChatIdsLocked() + deferredChatIdsLocked())
                        .distinct(),
                )
            }
        }
    }

    /** Drop the deferred-advance token + its deadline. Caller holds [stateLock]. */
    private fun clearAdvanceAfterStopLocked() {
        advanceAfterStopJob = null
        advanceAfterStopDeadline?.let { wakeHandler.removeCallbacks(it) }
        advanceAfterStopDeadline = null
    }

    /**
     * Join-before-advance: a cancelled runner may still be
     * unwinding (tool cleanup, file writes, a non-cooperative
     * call) after cancel() returns. Advancing the queue at once
     * ran the next job concurrently with that dying turn on the
     * same engine/files. Defer the advance until the cancelled
     * job completes. Never block-join here: callers hold
     * [stateLock] (often on the main thread) and the runner's
     * finish() needs that lock — a blocking join would deadlock.
     * Caller holds [stateLock]; currentJob/turnJob already cleared.
     */
    private fun advanceOrStopAfterJoinLocked(cancelled: Job?) {
        if (cancelled == null || cancelled.isCompleted) {
            advanceOrStopLocked()
            return
        }
        advanceAfterStopJob = cancelled
        // The stopped job is no longer running; publish idle with
        // the queue as-is until the advance starts the next turn
        // (or drains and stops). Wake lock + its renewal stay held
        // across the join so cleanup can finish; advanceOrStopLocked
        // releases/stops them if the queue drains, runTurn restarts
        // them for the next turn.
        resetStateIfCurrent()
        acquireWakeLock()
        startWakeLockRenewal()
        // BOUNDED join: a non-cooperative runner (hung socket/tool
        // ignoring cancellation) never completes, and the unbounded
        // wait stranded the queue, FGS and wake lock forever with
        // the watchdog already stopped. At the deadline advance
        // anyway — generation was already bumped, so the hung
        // runner's late finish is ignored; bounded overlap beats a
        // permanent stall.
        val deadline = Runnable {
            synchronized(stateLock) {
                if (advanceAfterStopJob !== cancelled) {
                    return@synchronized
                }
                clearAdvanceAfterStopLocked()
                if (turnJob?.isActive == true || currentJob != null) {
                    return@synchronized
                }
                advanceOrStopLocked()
            }
        }
        advanceAfterStopDeadline = deadline
        wakeHandler.postDelayed(deadline, JOIN_DEADLINE_MS)
        cancelled.invokeOnCompletion {
            synchronized(stateLock) {
                // Superseded (global stop / timeout / destroy
                // cleared the token): that path owns the queue
                // and the stop decision now.
                if (advanceAfterStopJob !== cancelled) {
                    return@synchronized
                }
                clearAdvanceAfterStopLocked()
                // A newer turn somehow owns the queue; its finish
                // tail advances it.
                if (turnJob?.isActive == true || currentJob != null) {
                    return@synchronized
                }
                advanceOrStopLocked()
            }
        }
    }

    /** Advance the queue, or drain deferred + stop. Caller holds [stateLock]. */
    private fun advanceOrStopLocked() {
        if (advanceQueueLocked()) return
        // Queue drained: renewal/watchdog were kept alive across
        // the join; nothing runs now, so stop them here (runTurn
        // restarted them itself when a turn did advance above).
        stopWakeLockRenewal()
        stopTurnWatchdog()
        drainDeferredToCheckpointLocked(clearSlotIfEmpty = true)
        releaseWakeLock()
        resetStateIfCurrent()
        stopForegroundCompat()
        stopSelf(latestStartId)
    }

    /**
     * Run the next pending job now (promotion-refused jobs defer with
     * a resume prompt). True when a turn was started. Shared by the
     * per-chat stop and dismiss-current paths; the finish tail keeps
     * its own copy because it must interleave the outcome
     * notification after the tail checkpoint write (P5-BG-12).
     * Caller holds [stateLock]; currentJob/turnJob already cleared.
     */
    private fun advanceQueueLocked(): Boolean {
        while (true) {
            val nextEntry = synchronized(pendingJobs) {
                pendingJobs.firstOrNull()
            } ?: return false
            val next = nextEntry.job
            if (promoteToForeground(next, next.label) == PromoteResult.PRIMARY) {
                val remaining = synchronized(pendingJobs) {
                    pendingJobs.removeFirstOrNull()
                    pendingJobs.toList()
                } + deferredJobs.toList()
                AgentCheckpoint.saveWithQueue(
                    this, next, AgentCheckpoint.STATE_RUNNING, remaining
                )
                runTurn(next, checkpointSaved = true)
                refillDeferredPromptsLocked()
                return true
            }
            synchronized(pendingJobs) { pendingJobs.removeFirstOrNull() }
            val deferredAtMs = System.currentTimeMillis()
            addDeferredCappedLocked(
                AgentCheckpoint.QueuedJob(
                    next, AgentCheckpoint.STATE_INTERRUPTED, deferredAtMs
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
    }

    /**
     * Queue drained: oldest deferred outcome becomes the checkpoint
     * again (original timestamp, one commit); the rest stay persisted.
     * With [clearSlotIfEmpty] and nothing deferred, the slot clears
     * (stop/dismiss paths — the finished job must not re-prompt).
     * Caller holds [stateLock].
     */
    private fun drainDeferredToCheckpointLocked(
        clearSlotIfEmpty: Boolean,
        refillPrompts: Boolean = true,
    ) {
        val deferred = deferredJobs.removeFirstOrNull()
        if (deferred != null) {
            // Persist pending + remaining deferred, not deferred
            // alone: writing only the deferred list erased any
            // still-pending jobs from the persisted queue, and a
            // process death before the next persist lost them.
            AgentCheckpoint.saveWithQueue(
                this, deferred.job, deferred.state,
                queueEntriesLocked(), deferred.updatedAtMs
            )
            if (refillPrompts) refillDeferredPromptsLocked()
        } else if (clearSlotIfEmpty) {
            if (synchronized(pendingJobs) { pendingJobs.isEmpty() }) {
                AgentCheckpoint.clearAll(this)
            } else {
                // Pending jobs remain: clear only the slot and
                // re-persist the queue (clearAll would erase them).
                AgentCheckpoint.clear(this)
                persistQueueLocked()
            }
        }
    }

    /**
     * P5-BG-09: refill the resume-prompt cap for remaining deferred
     * jobs after a resume/finish/stop freed a slot, instead of
     * waiting for the next boot/process-start (48h expiry could win).
     * Live variant: the running job and still-queued jobs are never
     * prompted. Caller holds [stateLock] and has already persisted
     * the queue/checkpoint this reads.
     */
    private fun refillDeferredPromptsLocked(excludeJobId: String? = null) {
        if (deferredJobs.isEmpty()) return
        runCatching {
            ResumeCheckWorker.postResumePrompts(
                this,
                excludeJobIds = setOfNotNull(excludeJobId),
            )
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
                // P5-BG-15: the rejected send's persisted turn must not
                // stay armed for the next job in this chat. Ordered on
                // the store executor after this start's saveAsync.
                // The App in-memory stash is cleared via broadcast
                // (App wiring: ACTION_TURN_REJECTED).
                PendingTurnStore.clearForJobAsync(
                    this, job.jobId, job.chatId, job.sendId
                )
                sendBroadcast(
                    Intent(ACTION_TURN_REJECTED)
                        .setPackage(packageName)
                        .putExtra(EXTRA_JOB_ID, job.jobId)
                        .putExtra(EXTRA_CHAT_ID, job.chatId)
                        .putExtra(EXTRA_SEND_ID, job.sendId)
                )
                // One shared notification id + onlyAlertOnce: repeated
                // excess sends replace it instead of spamming prompts
                // for jobs that were never saved anywhere.
                Notifications.notifySafe(
                    this, Notifications.ID_QUEUE_FULL,
                    Notifications.agentDoneNotification(
                        this, job.jobId, job.chatId,
                        "Too many queued tasks",
                        "This task could not be accepted — send it again when the running task finishes.",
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
        // P5-BG-01: merge the persisted queue before ANY branch can
        // persist over it (enqueue, finish tail, stop, timeout). The
        // job this start carries is excluded — it runs or queues via
        // the normal path below, never both.
        rehydrateQueueLocked(
            excludeJobId = if (intent?.action == ACTION_START || intent?.action == null) {
                intent?.getStringExtra(EXTRA_JOB_ID)
            } else {
                null
            }
        )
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
                val job = (intent?.let { jobFromIntent(it) } ?: currentJob)
                    ?.let { preserveSendId(it) }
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
                        // P5-BG-03: bind the text to THIS job.
                        jobId = job?.jobId,
                    )
                }
                // startForeground first: a service started with
                // startForegroundService must promote within ~5s or the
                // system kills it. While a turn runs, keep showing THAT
                // job, not the newly queued one.
                val shown = currentJob ?: job
                // A cancelled turn still joining before its queue
                // advance counts as running: queue behind it, never
                // run concurrently with the dying runner. The
                // deferred advance starts this job once it lands.
                if (turnJob?.isActive == true ||
                    advanceAfterStopJob?.isCompleted == false
                ) {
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
                        // P5-BG-01: slot + rehydrated queue in one
                        // commit — a plain slot save overwrote a
                        // displaced checkpoint job, and the queue
                        // must stay persisted behind this job.
                        AgentCheckpoint.saveWithQueue(
                            this, it, AgentCheckpoint.STATE_INTERRUPTED,
                            queueEntriesLocked(), now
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
                    else -> {
                        runTurn(job)
                        // P5-BG-09: a resume/start frees a prompt slot;
                        // offer remaining deferred jobs now.
                        refillDeferredPromptsLocked()
                    }
                }
            }
            else -> {
                // P3-BG-06: unknown action. With a turn running, keep
                // it: refresh the primary promotion (this start may
                // have re-armed the FGS contract) and return. With no
                // turn, promote before stopping so a future
                // startForegroundService sender's contract is honoured
                // instead of stopping unpromoted.
                if (turnJob?.isActive == true ||
                    advanceAfterStopJob?.isCompleted == false
                ) {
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
        // Build-checkpoint resume: this job re-running after an app
        // kill / stream EOF finds its per-chat checkpoint (plan,
        // files written, tool calls, phase), logs the resume, and
        // — audit B2 — hands resumePrompt() to the runner so it
        // reaches the resumed turn's system prompt. Logging alone
        // left the model restarting blind from history.
        lastBuildNoteKey = ""
        var resumePrompt: String? = null
        var continuationId: String? = null
        job.chatId?.takeIf { it.isNotBlank() }?.let { chatId ->
            runCatching {
                buildStore.beginBuildResume(chatId, job.jobId)?.let { cp ->
                    resumePrompt = cp.resumePrompt()
                    // Checkpoint turnId migrated to jobId-rN by
                    // beginBuildResume: run under that identity.
                    continuationId = cp.turnId.takeIf {
                        it.isNotBlank() && it != job.jobId
                    }
                    logBuildEvent(
                        chatId, job.jobId,
                        BuildEventType.CHECKPOINT_RESUME,
                        "phase=${cp.phase.wire} files=${cp.filesWritten.size} " +
                            "tools=${cp.toolCalls.size} " +
                            "skills=${cp.skillsLoaded.size} " +
                            "resume=#${cp.resumeCount}",
                    )
                }
            }
        }
        val runJob = if (resumePrompt.isNullOrBlank() &&
            continuationId == null
        ) {
            job
        } else {
            job.copy(
                resumePrompt = resumePrompt,
                continuationId = continuationId,
            )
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
                    "The assistant is not ready yet — open the app and try again."
                )
            } else {
                try {
                    runner.runTurn(runJob) { status -> onProgress(job, gen, status) }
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
        // P5-BG-05: check + publish under stateLock. A progress
        // callback racing the runner's return used to pass the
        // generation guard after finish() published running=false
        // (finish never invalidated the generation) and resurrect
        // running=true with nothing left to clear it.
        synchronized(stateLock) {
            if (gen != generation || turnJob?.isActive != true ||
                currentJob?.jobId != job.jobId
            ) {
                return
            }
            _state.value = _state.value.copy(
                running = true, jobId = job.jobId, chatId = job.chatId,
                statusText = status,
                queuedChatIds = queuedChatIdsLocked(),
                deferredChatIds = deferredChatIdsLocked(),
            )
            // BG-10: no per-callback WakeLock.acquire (a PowerManager
            // binder call per streamed chunk) — the renewal timer
            // already guarantees the lock never lapses mid-turn.
            val now = System.currentTimeMillis()
            if (now - lastNotifyAtMs >= NOTIFY_THROTTLE_MS) {
                lastNotifyAtMs = now
                Notifications.notifyForegroundSafe(
                    this, Notifications.ID_AGENT_WORK,
                    Notifications.agentWorkNotification(
                        this, status, job.chatId, stopPendingIntent()
                    )
                )
            }
        }
        // Build-checkpoint progress. Skill load / omo / preview /
        // file-written notes persist mid-turn, so an app kill from
        // here resumes with the phase, files and skills known so
        // far. Started+finished repeats of one summary record once.
        // Under stateLock with the generation re-checked inside:
        // outside it, a stop landing between the check and the
        // note cleared the build checkpoint and the late note then
        // recreated it for a turn the user had stopped on purpose.
        val chatId = job.chatId?.takeIf { it.isNotBlank() } ?: return
        val notes = BuildProgressClassifier.classify(status)
        if (notes.isEmpty()) return
        val key = job.jobId + "|" + status.trim()
        synchronized(stateLock) {
            if (gen != generation || turnJob?.isActive != true ||
                currentJob?.jobId != job.jobId
            ) {
                return
            }
            if (key == lastBuildNoteKey) return
            lastBuildNoteKey = key
            for (note in notes) {
                runCatching {
                    buildStore.noteBuildProgress(
                        chatId, job.jobId, note.type, note.detail,
                    )
                }
                logBuildEvent(chatId, job.jobId, note.type, note.detail)
            }
        }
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
        // P5-BG-05: invalidate this generation BEFORE publishing idle,
        // so a late onProgress from the finished runner cannot pass
        // the guard and resurrect running=true.
        generation++
        val generationAtFinish = generation
        // Capture the startId this finish belongs to NOW. Reading
        // latestStartId at stop time raced a start command that landed
        // while finishing: stopSelf(that newer id) killed the service
        // under the just-queued/just-started job.
        val startIdAtFinish = latestStartId
        stopWakeLockRenewal() // tail's runTurn(next) restarts it if queued
        stopTurnWatchdog()
        releaseWakeLock()
        publishStateLocked(false, job.jobId, job.chatId, "")
        // Build checkpoint outcome, persisted before the outcome
        // alert (same kill-window rule as P5-BG-12): Done closes
        // the phase (+ preview event), NeedsInput parks it, Failed
        // leaves it resumable — stream-EOF failures explicitly so,
        // instead of a fresh duplicate Error on resume.
        job.chatId?.takeIf { it.isNotBlank() }?.let { chatId ->
            runCatching {
                when (outcome) {
                    is AgentTurnOutcome.Done -> {
                        buildStore.completeBuild(chatId, job.jobId)
                        buildStore.buildCheckpoint(chatId)
                            ?.previewFile?.let { preview ->
                                logBuildEvent(
                                    chatId, job.jobId,
                                    BuildEventType.PREVIEW, preview,
                                )
                            }
                        logBuildEvent(
                            chatId, job.jobId, BuildEventType.TURN_DONE,
                        )
                    }
                    is AgentTurnOutcome.NeedsInput -> {
                        buildStore.buildCheckpoint(chatId)?.let { cp ->
                            if (cp.turnId.isBlank() ||
                                AgentToolPolicy.isSameTurnFamily(
                                    cp.turnId, job.jobId,
                                )
                            ) {
                                buildStore.saveBuildCheckpoint(
                                    cp.copy(
                                        phase = BuildPhase.QUESTION_PENDING,
                                    ),
                                )
                            }
                        }
                        logBuildEvent(
                            chatId, job.jobId,
                            BuildEventType.CHECKPOINT_SAVED,
                            BuildPhase.QUESTION_PENDING.wire,
                        )
                    }
                    is AgentTurnOutcome.Incomplete -> {
                        // Incomplete finish: checkpoint stays
                        // resumable interrupted, never DONE.
                        buildStore.markBuildInterrupted(
                            chatId, job.jobId,
                            streamEof = false,
                            errorMessage = outcome.message,
                        )
                        logBuildEvent(
                            chatId, job.jobId,
                            BuildEventType.ERROR,
                            outcome.finishReason.ifBlank {
                                outcome.message
                            },
                        )
                        logBuildEvent(
                            chatId, job.jobId,
                            BuildEventType.CHECKPOINT_SAVED,
                            BuildPhase.INTERRUPTED.wire,
                        )
                    }
                    is AgentTurnOutcome.Failed -> {
                        val streamEof =
                            BuildProgressClassifier.isStreamEndFailure(
                                outcome.message,
                            )
                        buildStore.markBuildInterrupted(
                            chatId, job.jobId,
                            streamEof = streamEof,
                            errorMessage = outcome.message,
                        )
                        logBuildEvent(
                            chatId, job.jobId,
                            if (streamEof) {
                                BuildEventType.STREAM_EOF
                            } else {
                                BuildEventType.ERROR
                            },
                            outcome.message,
                        )
                        logBuildEvent(
                            chatId, job.jobId,
                            BuildEventType.CHECKPOINT_SAVED,
                            if (streamEof) {
                                BuildPhase.STREAM_EOF.wire
                            } else {
                                BuildPhase.INTERRUPTED.wire
                            },
                        )
                    }
                }
            }
        }
        val hasQueued = synchronized(pendingJobs) { pendingJobs.isNotEmpty() }
        // P5-BG-12: persist the outcome + tail checkpoint state BEFORE
        // posting the outcome notification. Posting first left a kill
        // window where a Done alert was visible but the checkpoint
        // still said `running`, so boot offered the finished job for
        // re-run. The notification is built now, posted after the
        // tail write below.
        val outcomeNotification: android.app.Notification = when (outcome) {
            is AgentTurnOutcome.Done -> {
                // BG-05: do not clear the checkpoint until the next
                // queued job's checkpoint is written (tail runTurn);
                // a kill in that window would lose the queued job.
                // The persisted queue covers it either way. With
                // deferred outcomes waiting, the tail drain hands the
                // slot to the oldest deferred instead.
                if (!hasQueued && deferredJobs.isEmpty()) {
                    // Only this job's slot: an external writer
                    // (promote/dismiss) may have handed the slot to
                    // another job while this turn ran, and an
                    // unconditional clear would delete its checkpoint.
                    AgentCheckpoint.clearIfJob(this, job.jobId)
                }
                Notifications.agentDoneNotification(
                    this, job.jobId, job.chatId,
                    getString(R.string.notif_agent_done_title), outcome.summary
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
                    // Slot = this outcome; older deferred entries stay
                    // in the persisted queue behind it (a plain slot
                    // save + tail drain used to overwrite this job).
                    AgentCheckpoint.saveWithQueue(
                        this, job, AgentCheckpoint.STATE_NEEDS_INPUT,
                        deferredJobs.toList(), now
                    )
                }
                Notifications.agentDoneNotification(
                    this, job.jobId, job.chatId,
                    getString(R.string.ask_question_title), outcome.question,
                    needsInput = true,
                    checkpointUpdatedAtMs = now
                )
            }
            is AgentTurnOutcome.Failed -> {
                val now = System.currentTimeMillis()
                if (hasQueued) {
                    // BG-05: see NeedsInput above.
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
                    AgentCheckpoint.saveWithQueue(
                        this, job, AgentCheckpoint.STATE_INTERRUPTED,
                        deferredJobs.toList(), now
                    )
                }
                Notifications.agentDoneNotification(
                    this, job.jobId, job.chatId,
                    getString(R.string.notif_agent_failed_title), outcome.message,
                    clearCheckpointOnDismiss = true,
                    checkpointUpdatedAtMs = now
                )
            }
            is AgentTurnOutcome.Incomplete -> {
                // Checkpoint retained STATE_INTERRUPTED (slot or
                // deferred behind the queue, exactly like
                // Failed) and a resume notification — tapping
                // it re-runs the job under a continuation
                // identity. PendingTurn is likewise retained by
                // the runner (App does not clear it here).
                val now = System.currentTimeMillis()
                if (hasQueued) {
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
                    AgentCheckpoint.saveWithQueue(
                        this, job, AgentCheckpoint.STATE_INTERRUPTED,
                        deferredJobs.toList(), now
                    )
                }
                Notifications.resumeNotification(
                    this, job.jobId, job.chatId,
                    checkpointUpdatedAtMs = now,
                    title = "Work incomplete — tap to resume",
                    body = outcome.message,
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
                // without it, in one commit. Only then the outcome
                // alert (P5-BG-12), then the next turn.
                AgentCheckpoint.saveWithQueue(
                    this, next, AgentCheckpoint.STATE_RUNNING, remaining
                )
                Notifications.notifySafe(
                    this, Notifications.doneId(job.jobId), outcomeNotification,
                    // Done/failed only: a needs-input prompt must
                    // alert even while that chat is on screen.
                    suppressIfForegroundChatId =
                        if (outcome is AgentTurnOutcome.NeedsInput) null
                        else job.chatId,
                )
                runTurn(next, checkpointSaved = true)
                refillDeferredPromptsLocked(excludeJobId = job.jobId)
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
        // Queue drained. Done: the oldest deferred outcome becomes
        // the checkpoint again. NeedsInput/Failed already hold the
        // slot (written above) with deferred entries behind them.
        if (outcome is AgentTurnOutcome.Done) {
            drainDeferredToCheckpointLocked(
                clearSlotIfEmpty = false, refillPrompts = false
            )
        }
        // Tail state is persisted; now the outcome alert (P5-BG-12).
        Notifications.notifySafe(
            this, Notifications.doneId(job.jobId), outcomeNotification,
            // Done/failed only: a needs-input prompt must alert
            // even while that chat is on screen.
            suppressIfForegroundChatId =
                if (outcome is AgentTurnOutcome.NeedsInput) null
                else job.chatId,
        )
        // P5-BG-09: refill the prompt cap for remaining deferred jobs.
        refillDeferredPromptsLocked(excludeJobId = job.jobId)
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
        // Global stop supersedes any deferred join-advance.
        clearAdvanceAfterStopLocked()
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
            val stoppedJobs = listOfNotNull(currentJob) +
                queuedJobs.map { it.job } + deferredJobs.map { it.job }
            AgentCheckpoint.clearAll(this)
            deferredJobs.clear()
            // P5-BG-08: cancelled jobs' prompts go too — a leftover
            // "tap to resume" for work the user just cancelled is a
            // dead tap (and arms the stale-resume-flag path).
            stoppedJobs.forEach { cancelPrompt(it.jobId) }
            // P3-BG-08: async clears — the checkpoint/queue are already
            // cleared synchronously above, so no resume prompt can
            // resurrect these turns even if the process dies before
            // the executor runs; only orphaned text would remain.
            // Per-job clears (P5-BG-03) plus the legacy chat slots.
            stoppedJobs.forEach {
                PendingTurnStore.clearForJobAsync(
                    this, it.jobId, it.chatId, it.sendId
                )
            }
            stoppedJobs.mapNotNull { it.chatId }.distinct().forEach {
                PendingTurnStore.clearAsync(this, it)
                // User stopped on purpose: no build resume either.
                runCatching { buildStore.clearBuildCheckpoint(it) }
            }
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
            // P5-BG-04: nothing will run automatically now — queued
            // chats are deferred awaiting a resume tap, and the UI
            // watchdog must not wait on them as "queued" forever.
            resetStateIfCurrent(
                emptyList(),
                (queuedJobs.mapNotNull { it.job.chatId } + deferredIds)
                    .distinct(),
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
        // P5-BG-01: onStartCommand rehydrated the persisted queue
        // into memory, so a fresh instance (STOP after process
        // death) no longer writes an empty queue over other chats.
        rehydrateQueueLocked()
        val removed = mutableListOf<AgentCheckpoint.QueuedJob>()
        synchronized(pendingJobs) {
            pendingJobs.filter { it.job.chatId == chatId }
                .forEach { removed.add(it) }
            pendingJobs.removeAll { it.job.chatId == chatId }
        }
        deferredJobs.filter { it.job.chatId == chatId }
            .forEach { removed.add(it) }
        deferredJobs.removeAll { it.job.chatId == chatId }
        // P5-BG-08: cancelled chat's prompts are dead taps; cancel.
        removed.forEach { cancelPrompt(it.job.jobId) }
        PendingTurnStore.clearAsync(this, chatId)
        // Checkpoint slot: clear it only if it belongs to this chat
        // (and is not the running job — that path is stopRunning).
        val slot = AgentCheckpoint.load(this)
        if (slot != null && slot.chatId == chatId &&
            slot.jobId != currentJob?.jobId
        ) {
            cancelPrompt(slot.jobId)
            // Slot displaced by the rehydrate sits in deferredJobs
            // too (same jobId) — it was removed above by chatId.
            val deferred = deferredJobs.removeFirstOrNull()
            if (deferred != null) {
                AgentCheckpoint.saveWithQueue(
                    this, deferred.job, deferred.state,
                    queueEntriesLocked(), deferred.updatedAtMs,
                )
                refillDeferredPromptsLocked()
            } else {
                AgentCheckpoint.clearCheckpointAndQueued(
                    this, clearCheckpoint = true, removeJobId = slot.jobId,
                )
                persistQueueLocked()
            }
        } else {
            persistQueueLocked()
        }
        if (turnJob?.isActive == true ||
            advanceAfterStopJob?.isCompleted == false
        ) {
            // Turn running, or a cancelled turn still joining
            // before its deferred advance: stopping the service
            // here would strand that advance on a destroyed scope.
            refreshQueueStateLocked()
        } else {
            currentJob = null
            // P5-BG-04: stopping service — queued chats await a
            // resume tap, publish as deferred.
            resetStateIfCurrent(
                emptyList(),
                (queuedChatIdsLocked() + deferredChatIdsLocked()).distinct(),
            )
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
        val cancelled = turnJob
        cancelled?.cancel()
        turnJob = null
        val stoppedJob = currentJob
        currentJob = null
        val removed = mutableListOf<AgentCheckpoint.QueuedJob>()
        synchronized(pendingJobs) {
            pendingJobs.filter { it.job.chatId == chatId }
                .forEach { removed.add(it) }
            pendingJobs.removeAll { it.job.chatId == chatId }
        }
        deferredJobs.filter { it.job.chatId == chatId }
            .forEach { removed.add(it) }
        deferredJobs.removeAll { it.job.chatId == chatId }
        // P5-BG-08: stopped chat's prompts (running + queued) cancel.
        cancelPrompt(stoppedJob?.jobId)
        removed.forEach { cancelPrompt(it.job.jobId) }
        PendingTurnStore.clearAsync(this, chatId)
        // User stopped this chat on purpose: no build resume.
        runCatching { buildStore.clearBuildCheckpoint(chatId) }
        // Persist the stop BEFORE deferring the advance behind the
        // join (slot + surviving queue, one commit): death during
        // the join must not resurrect the stopped chat as an
        // interrupted resume prompt or restore its removed queue
        // entries. Renewal/watchdog stay alive across the join;
        // advanceOrStopLocked stops them if the queue drains.
        AgentCheckpoint.clearSlotAndSaveQueue(
            this, stoppedJob?.jobId, queueEntriesLocked()
        )
        // Advance like the finish tail, but only after the
        // cancelled runner has actually finished (join): cancel()
        // alone let the next job run concurrently with the dying
        // turn. Promotion-refused jobs defer with a resume prompt;
        // nothing queued drains deferred / clears the slot.
        advanceOrStopAfterJoinLocked(cancelled)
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
        // Timeout supersedes any deferred join-advance: its
        // handler must not drain/clear the timeout checkpoint.
        clearAdvanceAfterStopLocked()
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
            // Build checkpoint: timed-out build stays resumable.
            job.chatId?.takeIf { it.isNotBlank() }?.let { chatId ->
                runCatching {
                    buildStore.markBuildInterrupted(
                        chatId, job.jobId,
                        errorMessage = "Turn timed out; resume to continue.",
                    )
                }
                logBuildEvent(
                    chatId, job.jobId, BuildEventType.CHECKPOINT_SAVED,
                    BuildPhase.INTERRUPTED.wire,
                )
            }
            AgentCheckpoint.saveWithQueue(
                this, job, AgentCheckpoint.STATE_INTERRUPTED, entries
            )
        } else {
            AgentCheckpoint.saveQueue(this, entries)
        }
        val timeoutDeferredIds = deferredChatIdsLocked()
        deferredJobs.clear()
        currentJob = null
        // P5-BG-04: timed-out queued jobs await a resume tap; they
        // are deferred, not queued — publishing them as queued made
        // the UI watchdog wait forever ("সারিতে আছে" indefinitely).
        // Publish idle BEFORE the resume prompts below:
        // postResumePrompts never prompts for a job the published
        // state still calls running, and this job just died.
        resetStateIfCurrent(
            emptyList(),
            (queuedJobs.mapNotNull { it.job.chatId } + timeoutDeferredIds)
                .distinct(),
        )
        if (job != null || queuedJobs.isNotEmpty()) {
            // The turn is cancelled: its owner is dead, so queued
            // jobs get resume prompts too.
            runCatching {
                ResumeCheckWorker.postResumePrompts(this, ownerDead = true)
            }
        }
        stopForegroundCompat()
        // BG-03: see stopTurnLocked.
        stopSelf(latestStartId)
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            generation++ // a finish() tail still in flight must not stop/restart anything
            clearAdvanceAfterStopLocked() // no advance on a destroyed scope
            // Destroyed mid-turn (app kill path): leave the build
            // checkpoint interrupted/resumable, not mid-phase.
            val dyingJob = currentJob
            if (dyingJob != null && turnJob?.isActive == true) {
                dyingJob.chatId?.takeIf { it.isNotBlank() }?.let { chatId ->
                    runCatching {
                        buildStore.markBuildInterrupted(
                            chatId, dyingJob.jobId,
                            errorMessage = "App stopped during the build.",
                        )
                    }
                    logBuildEvent(
                        chatId, dyingJob.jobId,
                        BuildEventType.CHECKPOINT_SAVED,
                        BuildPhase.INTERRUPTED.wire,
                    )
                }
            }
            turnJob?.cancel()
            stopWakeLockRenewal()
            stopTurnWatchdog()
            releaseWakeLock()
            scope.cancel()
            // BG-03: only reset shared state if this instance is
            // still the current one. P5-BG-04: a destroyed service
            // runs nothing automatically, so queued chats publish
            // as deferred awaiting a resume tap.
            resetStateIfCurrent(
                emptyList(),
                (queuedChatIdsLocked() + deferredChatIdsLocked()).distinct(),
            )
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

    /**
     * P5-BG-03: a resume start may carry no send_id (sender built the
     * job from the checkpoint label only); keep the checkpoint's
     * binding instead of overwriting it with null on the next save.
     */
    private fun preserveSendId(job: AgentJob): AgentJob {
        if (!job.sendId.isNullOrBlank()) return job
        // Slot OR persisted queue: a resumed queued/deferred job
        // that never held the slot lost its send binding here, and
        // the next checkpoint save overwrote it with null.
        val resumable = AgentCheckpoint.findResumable(this, job.jobId)
        return if (!resumable?.sendId.isNullOrBlank()) {
            job.copy(sendId = resumable.sendId)
        } else {
            job
        }
    }

    private fun jobFromIntent(intent: Intent): AgentJob? {
        // A blank jobId would checkpoint/queue/dedupe under "" —
        // every later blank job then collides with it and its
        // prompt can never be dismissed (the dismiss receiver
        // rejects blank ids).
        val jobId = intent.getStringExtra(EXTRA_JOB_ID)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return AgentJob(
            jobId = jobId,
            chatId = intent.getStringExtra(EXTRA_CHAT_ID)
                ?.trim()?.takeIf { it.isNotEmpty() },
            label = intent.getStringExtra(EXTRA_LABEL)
                ?.trim()?.takeIf { it.isNotEmpty() }?.take(200)
                ?: "Working…",
            // P5-BG-03: bind the job to its pending-turn send.
            sendId = intent.getStringExtra(EXTRA_SEND_ID)
                ?.trim()?.takeIf { it.isNotEmpty() }
        )
    }

    companion object {
        const val ACTION_START = "com.farid.websitebuilder.bg.AGENT_START"
        const val ACTION_STOP = "com.farid.websitebuilder.bg.AGENT_STOP"
        /**
         * P5-BG-15: broadcast (package-scoped) when a send is
         * rejected queue-full or its prompt is dismissed, so core/App
         * can drop the in-memory stashed turn for [EXTRA_SEND_ID] /
         * [EXTRA_JOB_ID] instead of polling it for a later job.
         * Extras: job_id, chat_id, send_id.
         */
        const val ACTION_TURN_REJECTED =
            "com.farid.websitebuilder.bg.TURN_REJECTED"
        const val ACTION_CHECKPOINT_DISMISSED =
            "com.farid.websitebuilder.bg.CHECKPOINT_DISMISSED"
        const val EXTRA_JOB_ID = "job_id"
        const val EXTRA_CHAT_ID = "chat_id"
        private const val TAG_BUILD = "BuildCheckpoint"
        private const val EXTRA_LABEL = "label"
        private const val NOTIFY_THROTTLE_MS = 1_000L
        /** BG-18: queue cap; excess jobs defer with a resume prompt. */
        private const val MAX_PENDING_JOBS = 16
        /** P4-BG-03: deferred cap; excess sends are rejected honestly. */
        private const val MAX_DEFERRED_JOBS = 16
        /** BG-10: generous turn ceiling (dataSync budget is 6h/24h). */
        private const val TURN_WATCHDOG_MS = 3L * 60 * 60 * 1000
        /** Bounded join-before-advance deadline (hung runner). */
        private const val JOIN_DEADLINE_MS = 30_000L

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
        const val EXTRA_SEND_ID = "send_id"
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
                putExtra(EXTRA_SEND_ID, job.sendId)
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
                stopWithoutService(context, chatId)
            } catch (_: SecurityException) {
                stopWithoutService(context, chatId)
            }
        }

        /**
         * Background start refused. Never stopService(): that
         * bypassed checkpoint/queue handling entirely. Stop the
         * live instance directly, or — with no instance running —
         * clear the persisted record the same way the service
         * would: prompts cancelled, pending turns and build
         * checkpoints dropped, not just the checkpoint slot. The
         * old global fallback only clearAll()ed, leaving every
         * resume prompt as a dead tap and every turn text armed.
         */
        private fun stopWithoutService(context: Context, chatId: String?) {
            val instance = activeInstance
            if (instance != null) {
                instance.stopTurn(userStopped = true, chatId = chatId)
                return
            }
            val appContext = context.applicationContext
            // Load + clear as ONE synchronized sequence on the
            // checkpoint monitor (every AgentCheckpoint writer takes
            // it, re-entrantly): each call was individually
            // synchronized, but a job saved/promoted between the
            // load and the clear was wiped by a clear aimed at the
            // older record — clearAll especially. Prompt cancels and
            // pending-turn clears stay outside the lock below.
            val stoppedJobs = synchronized(AgentCheckpoint) {
                val slot = AgentCheckpoint.load(appContext)
                val queued = AgentCheckpoint.loadQueue(appContext)
                val stopped = mutableListOf<AgentJob>()
                if (!chatId.isNullOrBlank()) {
                    queued.filter { it.job.chatId == chatId }.forEach {
                        stopped += it.job
                        AgentCheckpoint.removeQueued(appContext, it.job.jobId)
                    }
                    if (slot?.chatId == chatId) {
                        stopped += AgentJob(
                            slot.jobId, slot.chatId, slot.label, slot.sendId,
                        )
                        AgentCheckpoint.clearIfJob(appContext, slot.jobId)
                    }
                } else {
                    queued.forEach { stopped += it.job }
                    slot?.let {
                        stopped += AgentJob(
                            it.jobId, it.chatId, it.label, it.sendId,
                        )
                    }
                    AgentCheckpoint.clearAll(appContext)
                }
                stopped
            }
            stoppedJobs.distinctBy { it.jobId }.forEach { job ->
                Notifications.cancel(
                    appContext, Notifications.doneId(job.jobId),
                )
                PendingTurnStore.clearForJobAsync(
                    appContext, job.jobId, job.chatId, job.sendId,
                )
            }
            val chatIds = if (!chatId.isNullOrBlank()) {
                listOf(chatId)
            } else {
                stoppedJobs.mapNotNull { it.chatId }.distinct()
            }
            chatIds.forEach { stoppedChatId ->
                PendingTurnStore.clearAsync(appContext, stoppedChatId)
                runCatching {
                    SessionStore(appContext)
                        .clearBuildCheckpoint(stoppedChatId)
                }
            }
        }

        /**
         * P5-BG-02: route a prompt dismiss into the live service (if
         * any) so its in-memory queues drop the job too. The
         * persisted tombstone/clear is [AgentCheckpoint.dismissJob];
         * with no live instance the next instance's rehydrate
         * filters the dismissed entry out.
         */
        fun dismissJob(context: Context, jobId: String, cutoffMs: Long) {
            activeInstance?.dismissJob(jobId, cutoffMs)
        }
    }
}
