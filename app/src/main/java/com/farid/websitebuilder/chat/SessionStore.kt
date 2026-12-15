package com.farid.websitebuilder.chat

import android.content.Context
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Attachment
import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.Session
import com.farid.websitebuilder.core.ToolCall
import com.farid.websitebuilder.core.ToolCallStatus
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID

/** Build lifecycle phase persisted in a [BuildCheckpoint]. */
enum class BuildPhase(val wire: String) {
    PLANNING("planning"),
    SKILL_LOADING("skill_loading"),
    BUILDING("building"),
    OMO("omo"),
    VERIFYING("verifying"),
    PREVIEW("preview"),
    QUESTION_PENDING("question_pending"),
    RESUMING("resuming"),
    INTERRUPTED("interrupted"),
    STREAM_EOF("stream_eof"),
    FAILED("failed"),
    DONE("done"),
    ;

    /** A later launch / resume tap may continue from this phase. */
    val isResumable: Boolean
        get() = this == INTERRUPTED || this == STREAM_EOF ||
            this == FAILED || this == RESUMING

    companion object {
        fun fromWire(wire: String?): BuildPhase =
            entries.firstOrNull { it.wire == wire } ?: INTERRUPTED
    }
}

/** One tool call as recorded in a [BuildCheckpoint] (no arguments). */
data class CheckpointToolCall(
    val id: String = "",
    val name: String,
    val status: String = ToolCallStatus.SUCCEEDED.name,
    val summary: String = "",
)

/**
 * Durable per-chat build checkpoint: everything a resumed turn needs
 * to continue instead of starting over (or repeating its truncated
 * plan as a fresh Error) after the app is killed or the provider
 * stream ends early (EOF). Persisted by [SessionStore] in
 * `build-<sessionId>.json`, captured automatically from every
 * persisted assistant turn and refined live by the background
 * service's progress callbacks. Holds no secrets and no tool
 * arguments (write_file bodies / typed text never land here) — only
 * the plan text, written file paths, tool names/statuses/summaries,
 * loaded skills and the phase.
 */
data class BuildCheckpoint(
    val sessionId: String,
    val turnId: String = "",
    val phase: BuildPhase = BuildPhase.PLANNING,
    /** Latest plan / partial visible text for the build. */
    val plan: String = "",
    val filesWritten: List<String> = emptyList(),
    val toolCalls: List<CheckpointToolCall> = emptyList(),
    val skillsLoaded: List<String> = emptyList(),
    /** Project-relative preview entry, once one exists. */
    val previewFile: String? = null,
    val partialTextTail: String = "",
    val errorMessage: String? = null,
    val resumeCount: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
) {
    val isResumable: Boolean get() = phase.isResumable

    /** Capped, deduped copy safe to persist / sync. */
    fun normalized(nowMs: Long = System.currentTimeMillis()): BuildCheckpoint =
        copy(
            sessionId = sessionId.take(MAX_ID_CHARS),
            turnId = turnId.take(MAX_ID_CHARS),
            plan = plan.take(MAX_PLAN_CHARS),
            filesWritten = filesWritten.map { it.trim().take(MAX_PATH_CHARS) }
                .filter { it.isNotBlank() }.distinct()
                .takeLast(MAX_FILES_WRITTEN),
            toolCalls = toolCalls.takeLast(MAX_CHECKPOINT_TOOL_CALLS).map {
                it.copy(
                    id = it.id.take(MAX_ID_CHARS),
                    name = it.name.take(MAX_TOOL_NAME_CHARS),
                    status = it.status.take(32),
                    summary = it.summary.take(MAX_SUMMARY_CHARS),
                )
            },
            skillsLoaded = skillsLoaded.map { it.trim().take(MAX_TOOL_NAME_CHARS) }
                .filter { it.isNotBlank() }.distinct()
                .takeLast(MAX_SKILLS_LOADED),
            previewFile = previewFile?.trim()?.take(MAX_PATH_CHARS)
                ?.takeIf { it.isNotBlank() },
            partialTextTail = partialTextTail.takeLast(MAX_PARTIAL_TAIL_CHARS),
            errorMessage = errorMessage?.take(MAX_ERROR_CHARS)
                ?.takeIf { it.isNotBlank() },
            resumeCount = resumeCount.coerceIn(0, MAX_RESUME_COUNT),
            createdAtMs = createdAtMs.coerceIn(0L, nowMs),
            updatedAtMs = updatedAtMs.coerceIn(0L, nowMs),
        )

    /**
     * Continuation instruction for a resumed turn: what was planned,
     * what already exists on disk, and what already ran — so the
     * model continues the build instead of redoing finished work.
     */
    fun resumePrompt(): String = buildString {
        append("[Build checkpoint — resume, do not restart]\n")
        append("Phase when interrupted: ").append(phase.wire).append('\n')
        if (plan.isNotBlank()) {
            append("Plan so far:\n").append(plan.take(MAX_PLAN_CHARS)).append('\n')
        }
        if (skillsLoaded.isNotEmpty()) {
            append("Skills already loaded: ")
                .append(skillsLoaded.joinToString(", ")).append('\n')
        }
        if (filesWritten.isNotEmpty()) {
            append("Files already written (verify, do not rewrite blindly): ")
                .append(filesWritten.joinToString(", ")).append('\n')
        }
        if (toolCalls.isNotEmpty()) {
            append("Tool calls already run: ")
                .append(
                    toolCalls.takeLast(40).joinToString(", ") {
                        "${it.name}(${it.status.lowercase()})"
                    },
                ).append('\n')
        }
        previewFile?.let { append("Preview entry: ").append(it).append('\n') }
        errorMessage?.let { append("Interruption: ").append(it).append('\n') }
        append(
            "Continue from this checkpoint. Re-check the current " +
                "files first, then finish the remaining work.",
        )
    }

    companion object {
        const val MAX_PLAN_CHARS = 8_000
        const val MAX_PARTIAL_TAIL_CHARS = 2_000
        const val MAX_ERROR_CHARS = 500
        const val MAX_PATH_CHARS = 500
        const val MAX_TOOL_NAME_CHARS = 128
        const val MAX_SUMMARY_CHARS = 200
        const val MAX_FILES_WRITTEN = 500
        const val MAX_CHECKPOINT_TOOL_CALLS = 500
        const val MAX_SKILLS_LOADED = 100
        const val MAX_RESUME_COUNT = 1_000
        private const val MAX_ID_CHARS = 500
    }
}

/** Event kinds recorded in the per-chat build event log. */
object BuildEventType {
    const val SKILL_LOAD = "skill_load"
    const val OMO = "omo"
    const val PREVIEW = "preview"
    const val CHECKPOINT_SAVED = "checkpoint_saved"
    const val CHECKPOINT_RESUME = "checkpoint_resume"
    const val STREAM_EOF = "stream_eof"
    const val ERROR = "error"
    const val ERROR_DUPLICATE_SUPPRESSED = "error_duplicate_suppressed"
    const val FILE_WRITTEN = "file_written"
    const val VERIFYING = "verifying"
    const val TURN_DONE = "turn_done"
}

/** One persisted build event (skill load / omo / preview / checkpoint…). */
data class BuildEvent(
    val sessionId: String,
    val turnId: String = "",
    val type: String,
    val detail: String = "",
    val atMs: Long = System.currentTimeMillis(),
)

/** Plain-map form of a [BuildCheckpoint] (local file + ChatSync). */
internal fun buildCheckpointToMap(c: BuildCheckpoint): Map<String, Any?> {
    val n = c.normalized()
    return linkedMapOf(
        "sessionId" to n.sessionId,
        "turnId" to n.turnId,
        "phase" to n.phase.wire,
        "plan" to n.plan,
        "filesWritten" to n.filesWritten,
        "toolCalls" to n.toolCalls.map {
            linkedMapOf<String, Any?>(
                "id" to it.id, "name" to it.name,
                "status" to it.status, "summary" to it.summary,
            )
        },
        "skillsLoaded" to n.skillsLoaded,
        "previewFile" to n.previewFile,
        "partialTextTail" to n.partialTextTail,
        "errorMessage" to n.errorMessage,
        "resumeCount" to n.resumeCount,
        "createdAtMs" to n.createdAtMs,
        "updatedAtMs" to n.updatedAtMs,
    )
}

/**
 * Parse a [BuildCheckpoint] map; null when it names another chat.
 * Every field is capped (see [BuildCheckpoint.normalized]) so a
 * malformed local/cloud copy cannot write unbounded state.
 */
internal fun buildCheckpointFromMap(
    m: Map<String, Any?>,
    expectedSessionId: String,
    nowMs: Long = System.currentTimeMillis(),
): BuildCheckpoint? {
    val sessionId = (m["sessionId"] as? String)?.take(500)
        ?.takeIf { it.isNotBlank() } ?: expectedSessionId
    if (sessionId != expectedSessionId) return null
    fun str(key: String): String = m[key] as? String ?: ""
    fun long(key: String): Long = (m[key] as? Number)?.toLong() ?: 0L
    fun strList(key: String): List<String> =
        (m[key] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
    return BuildCheckpoint(
        sessionId = sessionId,
        turnId = str("turnId"),
        phase = BuildPhase.fromWire(str("phase")),
        plan = str("plan"),
        filesWritten = strList("filesWritten"),
        toolCalls = (m["toolCalls"] as? List<*>)
            ?.mapNotNull { item ->
                val map = item as? Map<*, *> ?: return@mapNotNull null
                @Suppress("UNCHECKED_CAST")
                val tc = map as Map<String, Any?>
                val name = tc["name"] as? String ?: return@mapNotNull null
                CheckpointToolCall(
                    id = tc["id"] as? String ?: "",
                    name = name,
                    status = tc["status"] as? String
                        ?: ToolCallStatus.SUCCEEDED.name,
                    summary = tc["summary"] as? String ?: "",
                )
            } ?: emptyList(),
        skillsLoaded = strList("skillsLoaded"),
        previewFile = m["previewFile"] as? String,
        partialTextTail = str("partialTextTail"),
        errorMessage = m["errorMessage"] as? String,
        resumeCount = long("resumeCount").toInt(),
        createdAtMs = long("createdAtMs"),
        updatedAtMs = long("updatedAtMs"),
    ).normalized(nowMs)
}

/**
 * Sessions + messages persistence (S5): plain JSON files in the app
 * sandbox, no Room dependency.
 *
 * Layout under [dir] (default `filesDir/chat/`):
 *  - `sessions.json` — index array, newest first;
 *  - `messages-<sessionId>.json` — one array per session, oldest first;
 *  - `deleted.json` — deletion tombstones (session id -> deleted-at ms);
 *  - `owners.json` — owning account uid hash per session id;
 *  - `build-<sessionId>.json` — per-chat [BuildCheckpoint] + event log.
 *
 * Writes are atomic (temp file + fsync + rename + directory fsync)
 * and every public call is synchronised on ONE process-wide lock, so
 * the many instances the UI/engine/service construct cannot lose each
 * other's read-modify-write updates. Every write also refreshes a
 * `<name>.bak` copy of the last good contents. A corrupt index /
 * tombstone / owner file is restored from that backup; with no good
 * backup the operation FAILS with [IOException] — corrupt is never
 * read as "empty", because the next write would then erase every
 * other chat's row/tombstone/owner stamp (audit pass 3 C3). A file
 * that exists but cannot be READ likewise throws. Only a single
 * chat's message file may fall back to empty (after backup restore
 * fails and the corrupt bytes are quarantined), since that cannot
 * wipe other chats. Unknown enum values from a newer app version
 * fall back instead of crashing (forward compat).
 *
 * Deletion is tombstoned FIRST (until an explicit revive — see
 * [upsertSession]'s `revive` flag, e.g. a newer cloud copy pulling
 * back): [appendMessage]/[replaceMessages] for a tombstoned id are
 * dropped, so an in-flight or queued turn finishing after the user
 * deleted the chat cannot resurrect it locally or (via ChatSync) in
 * cloud. A row that coexists with a tombstone (crash mid-delete) is
 * a zombie: reads hide it and finish the delete (pass 3 H1).
 * Re-deleting an already-tombstoned id never re-stamps the
 * tombstone, so a launch-time delete retry cannot out-stamp and
 * re-delete a chat legitimately revived on another device (C1).
 *
 * Holds no secrets: message text and tool summaries only. API keys
 * never pass through here.
 */
class SessionStore(private val dir: File) {

    constructor(context: Context) : this(File(context.filesDir, "chat"))

    private val indexFile: File get() = File(dir, INDEX_FILE)
    private val tombstoneFile: File get() = File(dir, TOMBSTONE_FILE)
    private val ownersFile: File get() = File(dir, OWNERS_FILE)

    init {
        synchronized(LOCK) {
            if (!dir.exists()) dir.mkdirs()
            sweepStaleTmpLocked()
        }
    }

    // ------------------------------------------------------------ sessions

    /**
     * All live sessions, most recently updated first. Tombstoned
     * rows (crash mid-delete) are hidden and the delete is finished
     * here, so a zombie can never show in the drawer or be pushed.
     * NOTE: this is NOT account-filtered; the drawer must use
     * [listSessionsForOwner] (pass 3 H2).
     */
    fun listSessions(): List<Session> = synchronized(LOCK) {
        reconcileTombstonedLocked()
        readIndex().sortedByDescending { it.updatedAtMs }
    }

    /**
     * Sessions visible to the signed-in account [ownerUidHash]
     * (SHA-256 hex of the uid, as ChatSync stores it): its own chats
     * plus never-owned (created signed-out / not yet synced) chats.
     * Another account's chats are hidden, not deleted. A null/blank
     * hash (signed out) sees ONLY never-owned chats: a synced chat
     * must not be browsable signed-out on a shared phone (H2).
     */
    fun listSessionsForOwner(ownerUidHash: String?): List<Session> =
        synchronized(LOCK) {
            reconcileTombstonedLocked()
            val owners = readOwners()
            readIndex().sortedByDescending { it.updatedAtMs }
                .filter { session ->
                    val owner = owners[session.id]
                    owner.isNullOrBlank() ||
                        (!ownerUidHash.isNullOrBlank() && owner == ownerUidHash)
                }
        }

    /**
     * Finish any half-done delete: a row coexisting with its
     * tombstone (kill between the tombstone write and the index
     * write) is removed with its message files, at the ORIGINAL
     * tombstone stamp — never re-stamped.
     */
    private fun reconcileTombstonedLocked() {
        val tombstones = readTombstones()
        if (tombstones.isEmpty()) return
        val sessions = readIndex()
        val zombies = sessions.filter { it.id in tombstones }
        if (zombies.isEmpty()) return
        writeIndex(sessions.filterNot { it.id in tombstones })
        val liveIds = sessions.filterNot { it.id in tombstones }
            .map { it.id }.toSet()
        for (zombie in zombies) deleteOwnMessageFiles(zombie.id, liveIds)
    }

    /** Owning account uid hash for [sessionId], or "" when unowned. */
    fun ownerHash(sessionId: String): String = synchronized(LOCK) {
        readOwners()[sessionId] ?: ""
    }

    /** All owner stamps in ONE parse (pass 5 M3 batch filtering). */
    fun ownersMap(): Map<String, String> = synchronized(LOCK) { readOwners() }

    /** Stamp the owning account (ChatSync, on push/pull). Hash only. */
    fun stampOwner(sessionId: String, ownerUidHash: String) {
        // Unbounded id/hash would bloat owners.json forever (it is
        // re-parsed on every owner check); real hashes are 64 hex.
        if (sessionId.isBlank() || sessionId.length > MAX_ID_CHARS ||
            ownerUidHash.isBlank() || ownerUidHash.length > 128
        ) {
            return
        }
        synchronized(LOCK) {
            val owners = readOwners().toMutableMap()
            val existing = owners[sessionId]
            // Never overwrite another account's stamp (pass 4 H3/H8):
            // adoption is only for never-owned chats.
            if (!existing.isNullOrBlank() && existing != ownerUidHash) return
            if (existing != ownerUidHash) {
                owners[sessionId] = ownerUidHash
                writeJsonAtomic(ownersFile, owners)
            }
        }
    }

    // ------------------------------------------------------------ tombstones

    /** Deleted-at ms for [sessionId], or 0 when not tombstoned. */
    fun deletedAtMs(sessionId: String): Long = synchronized(LOCK) {
        readTombstones()[sessionId] ?: 0L
    }

    fun isDeleted(sessionId: String): Boolean = deletedAtMs(sessionId) > 0L

    /** Every tombstone (session id -> deleted-at ms), for sync. */
    fun tombstones(): Map<String, Long> = synchronized(LOCK) { readTombstones() }

    /**
     * Record/refresh a tombstone without touching the row (ChatSync
     * applying a cloud delete stamps the cloud time, so the next
     * round reads up-to-date instead of re-pushing a newer delete).
     * The newest stamp wins; returns the stored stamp.
     */
    fun recordTombstone(sessionId: String, deletedAtMs: Long): Long =
        synchronized(LOCK) {
            require(sessionId.isNotBlank()) { "sessionId must not be blank" }
            val stamp = if (deletedAtMs > 0L) deletedAtMs else System.currentTimeMillis()
            val tombstones = readTombstones().toMutableMap()
            val kept = minOf(
                maxOf(tombstones[sessionId] ?: 0L, stamp),
                System.currentTimeMillis(),
            )
            if (tombstones[sessionId] != kept) {
                tombstones[sessionId] = kept
                writeJsonAtomic(tombstoneFile, tombstones)
            }
            kept
        }

    /** Drop a tombstone (explicit revive: newer cloud copy pulled). */
    fun clearTombstone(sessionId: String) {
        synchronized(LOCK) {
            val tombstones = readTombstones().toMutableMap()
            if (tombstones.remove(sessionId) != null) {
                writeJsonAtomic(tombstoneFile, tombstones)
            }
        }
    }

    /** Live row for [sessionId]; null when absent OR tombstoned. */
    fun getSession(sessionId: String): Session? = synchronized(LOCK) {
        if (readTombstones().containsKey(sessionId)) {
            reconcileTombstonedLocked()
            return null
        }
        readIndex().firstOrNull { it.id == sessionId }
    }

    /**
     * Garbage-collect tombstones older than [beforeMs] that are not
     * in [keepIds] (ChatSync passes ids whose delete has not been
     * acknowledged by the cloud yet), plus their owner stamps when
     * no live row remains. Returns how many tombstones were pruned.
     * Retention is the caller's policy (a device offline longer than
     * the window can resurrect a pruned delete — pass 3 M8/H7).
     */
    fun pruneTombstones(beforeMs: Long, keepIds: Set<String> = emptySet()): Int =
        synchronized(LOCK) {
            val tombstones = readTombstones().toMutableMap()
            val pruned = tombstones.entries
                .filter { (id, stamp) -> stamp in 1 until beforeMs && id !in keepIds }
                .map { it.key }
            if (pruned.isEmpty()) return 0
            // Finish half-done deletes BEFORE dropping the tombstone
            // (pass 4 H5): pruning first would resurrect a zombie row
            // + its messages in the drawer.
            val sessions = readIndex()
            val zombies = sessions.filter { it.id in pruned }
            if (zombies.isNotEmpty()) {
                writeIndex(sessions.filterNot { it.id in pruned })
            }
            val liveAfterPrune = sessions.filterNot { it.id in pruned }
                .map { it.id }.toSet()
            for (id in pruned) deleteOwnMessageFiles(id, liveAfterPrune)
            pruned.forEach { tombstones.remove(it) }
            writeJsonAtomic(tombstoneFile, tombstones)
            val liveIds = readIndex().map { it.id }.toSet()
            val owners = readOwners().toMutableMap()
            var ownersChanged = false
            for (id in pruned) {
                if (id !in liveIds && owners.remove(id) != null) {
                    ownersChanged = true
                }
            }
            if (ownersChanged) writeJsonAtomic(ownersFile, owners)
            pruned.size
        }

    /** Create and persist a session; returns it with its generated id. */
    fun createSession(
        title: String = "",
        mode: AgentMode = AgentMode.CODER,
        projectId: String? = null,
    ): Session = synchronized(LOCK) {
        val now = System.currentTimeMillis()
        val session = Session(
            id = "local-" + UUID.randomUUID().toString(),
            title = title.trim().take(MAX_TITLE_CHARS),
            mode = mode,
            createdAtMs = now,
            updatedAtMs = now,
            projectId = projectId?.take(500),
        )
        val existing = readIndex()
        // Index first (pass 4 L5): a failed message-file write must
        // not orphan a file no row points at; roll the row back.
        writeIndex(listOf(session) + existing)
        try {
            writeMessages(session.id, emptyList())
        } catch (e: Exception) {
            runCatching { writeIndex(existing) }
            throw e
        }
        session
    }

    /**
     * Insert or replace a session row (message file untouched).
     * A tombstoned id is REFUSED by default (the row is not stored;
     * check [isDeleted]) so an async create landing after a delete
     * cannot resurrect the chat (pass 3 M1). Only an explicit
     * [revive] — ChatSync pulling a cloud copy newer than the
     * delete — brings it back, and the index is written BEFORE the
     * tombstone is cleared: a crash in between leaves row+tombstone,
     * which reads reconcile as deleted and the next sync re-pulls.
     */
    fun upsertSession(session: Session, revive: Boolean = false): Session =
        synchronized(LOCK) {
            val tombstoned = readTombstones().containsKey(session.id)
            if (tombstoned && !revive) return session
            upsertLocked(session)
            if (tombstoned) clearTombstoneLocked(session.id)
            session
        }

    /**
     * Apply a pulled cloud snapshot as one locked unit, in an order
     * a crash cannot turn into a pushable empty history (pass 3 H4):
     * messages first, then the row at the cloud stamp, tombstone
     * cleared LAST. Death/IO failure before the last step leaves
     * the tombstone (or the old row stamp) in place, so the next
     * sync re-pulls instead of pushing an incomplete local copy.
     * [session] must already carry the merged message count/stamp.
     */
    fun applyPulledSession(session: Session, messages: List<ChatMessage>) {
        synchronized(LOCK) {
            requireValidSessionId(session.id)
            val normalised = LinkedHashMap<String, ChatMessage>()
            for (message in messages) {
                val id = message.id.ifBlank {
                    "local-" + UUID.randomUUID().toString()
                }
                normalised.remove(id)
                normalised[id] = message.copy(id = id, sessionId = session.id)
            }
            val kept = writeMessages(session.id, normalised.values.toList())
            upsertLocked(session.copy(messageCount = kept.size))
            clearTombstoneLocked(session.id)
        }
    }

    fun renameSession(sessionId: String, title: String): Session? = synchronized(LOCK) {
        if (readTombstones().containsKey(sessionId)) return null
        val session = readIndex().firstOrNull { it.id == sessionId } ?: return null
        val updated = session.copy(
            title = title.trim().take(MAX_TITLE_CHARS),
            updatedAtMs = maxOf(
                System.currentTimeMillis(), session.updatedAtMs,
            ),
        )
        upsertLocked(updated)
        updated
    }

    /**
     * Mark a turn running/finished (drawer spinner + resume checks).
     * Deliberately does NOT touch `updatedAtMs`: that stamp is the
     * sync last-write-wins key, and a lifecycle flip (turn start,
     * launch-restore resetting a stale running flag) must never make
     * a stale local copy look newer than a cloud delete/edit.
     */
    fun setRunning(sessionId: String, running: Boolean): Session? = synchronized(LOCK) {
        if (readTombstones().containsKey(sessionId)) return null
        val session = readIndex().firstOrNull { it.id == sessionId } ?: return null
        val updated = session.copy(isRunning = running)
        upsertLocked(updated)
        updated
    }

    /**
     * Delete a chat locally: tombstone first (so a crash or a late
     * turn write can never bring it back), then the index row, then
     * the message file(s) — including an orphan message file whose
     * row is already gone, and any quarantined copies of it.
     * True when a row or a message file existed. The tombstone is
     * recorded even when neither existed: the cloud copy may still
     * be live and ChatSync must push the delete instead of pulling
     * the chat back on the next restore.
     */
    fun deleteSession(
        sessionId: String,
        deletedAtMs: Long = 0L,
    ): Boolean = synchronized(LOCK) {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        val sessions = readIndex()
        val otherLiveIds = sessions.map { it.id }
            .filter { it != sessionId }.toSet()
        val existed = sessions.any { it.id == sessionId } ||
            messagesFile(sessionId).isFile ||
            (previousMessagesFile(sessionId).isFile &&
                !isAnotherRowsCurrentFile(
                    previousMessagesFile(sessionId), sessionId, otherLiveIds,
                )) ||
            (legacyMessagesFile(sessionId).isFile &&
                !isAnotherRowsCurrentFile(
                    legacyMessagesFile(sessionId), sessionId, otherLiveIds,
                ))
        // Stamp rule (pass 3 C1): an explicit stamp wins only when
        // newer; no stamp + already tombstoned + no live row reuses
        // the ORIGINAL delete stamp, so launch retries are
        // idempotent and can never out-stamp a later revive. A live
        // row being deleted now stamps now.
        val existingStamp = readTombstones()[sessionId] ?: 0L
        val stamp = when {
            deletedAtMs > 0L -> maxOf(existingStamp, deletedAtMs)
            existingStamp > 0L && sessions.none { it.id == sessionId } ->
                existingStamp
            else -> System.currentTimeMillis()
        }
        recordTombstoneLocked(sessionId, stamp)
        if (sessions.any { it.id == sessionId }) {
            writeIndex(sessions.filterNot { it.id == sessionId })
        }
        deleteOwnMessageFiles(sessionId, otherLiveIds)
        existed
    }

    // ------------------------------------------------------------ messages

    /** Messages oldest-first; [limit] keeps only the newest [limit]. */
    fun messages(sessionId: String, limit: Int = 0): List<ChatMessage> =
        synchronized(LOCK) {
            if (readTombstones().containsKey(sessionId)) return emptyList()
            val all = readMessages(sessionId)
            reconcileRowFromMessagesLocked(sessionId, all)
            if (limit in 1 until all.size) all.takeLast(limit) else all
        }

    /**
     * Crash-window repair (pass 4 M8): death between the message
     * write and the row upsert left count/preview/stamp stale, so
     * sync could pull an older cloud copy over newer local text.
     * When the stored count disagrees with the file, derive the row
     * from the messages (stamp = file mtime, clamped to now).
     */
    private fun reconcileRowFromMessagesLocked(
        sessionId: String,
        all: List<ChatMessage>,
    ) {
        val row = readIndex().firstOrNull { it.id == sessionId } ?: return
        if (row.messageCount == all.size) return
        val otherLiveIds = readIndex().map { it.id }
            .filter { it != sessionId }.toSet()
        val file = listOf(
            messagesFile(sessionId), previousMessagesFile(sessionId),
            legacyMessagesFile(sessionId),
        ).firstOrNull {
            it.isFile && !isAnotherRowsCurrentFile(it, sessionId, otherLiveIds)
        }
        val fileStamp = file?.lastModified() ?: 0L
        val stamp = maxOf(
            row.updatedAtMs,
            minOf(fileStamp, System.currentTimeMillis()),
        )
        runCatching {
            upsertLocked(
                row.copy(
                    messageCount = all.size,
                    updatedAtMs = stamp,
                    lastMessagePreview = all.lastOrNull()?.content
                        ?.trim()?.replace(Regex("\\s+"), " ")
                        ?.take(MAX_PREVIEW_CHARS) ?: row.lastMessagePreview,
                ),
            )
        }
    }

    /**
     * Append one message, updating the session's count / preview /
     * updated-at (and deriving a title from the first user message).
     * Creates the session row if it does not exist yet, so the engine
     * can persist into a session the UI created optimistically —
     * UNLESS the id is tombstoned: a turn that finishes after the
     * user deleted the chat is dropped, never resurrected. Appending
     * an id that is already stored is a no-op returning the stored
     * copy (retry / double-persist cannot duplicate history).
     */
    fun appendMessage(message: ChatMessage): ChatMessage = synchronized(LOCK) {
        val sessionId = message.sessionId
        requireValidSessionId(sessionId)
        val stored = if (message.id.isBlank()) {
            message.copy(id = "local-" + UUID.randomUUID().toString())
        } else {
            message
        }
        if (readTombstones().containsKey(sessionId)) return stored
        val existingMessages = readMessages(sessionId)
        val duplicate = existingMessages.firstOrNull { it.id == stored.id }
        if (duplicate != null && duplicate == stored.copy(
                sessionId = sessionId,
            )
        ) {
            return duplicate
        }
        // Duplicate Error suppression (stream-EOF recovery): a
        // resume / retry that re-persists the SAME failed turn under
        // a new message id must not stack a second identical Error
        // bubble (the truncated plan repeated as Error). Only when
        // the stored tail is that same error — a user message in
        // between makes a repeated error a new, legitimate one.
        if (duplicate == null && stored.isError &&
            stored.role == MessageRole.ASSISTANT
        ) {
            val tail = existingMessages.lastOrNull()
            if (tail != null && tail.isError &&
                tail.role == MessageRole.ASSISTANT &&
                normalizeErrorText(tail.content) ==
                normalizeErrorText(stored.content) &&
                toolCallSignature(tail) == toolCallSignature(stored)
            ) {
                runCatching {
                    recordBuildEventLocked(
                        BuildEvent(
                            sessionId = sessionId,
                            turnId = turnIdOf(stored),
                            type = BuildEventType.ERROR_DUPLICATE_SUPPRESSED,
                            detail = stored.id,
                        ),
                    )
                }
                return tail
            }
        }
        // Same id, fuller content (streaming finalise / tool result
        // landing, pass 4 M8): replace in place and bump the row
        // stamp instead of silently discarding the update.
        // Index read BEFORE the message write: if it is unreadable
        // the append fails whole, never half-lands.
        val index = readIndex()
        val normalisedStored = stored.copy(sessionId = sessionId)
        val all = if (duplicate != null) {
            existingMessages.map {
                if (it.id == stored.id) normalisedStored else it
            }
        } else {
            existingMessages + normalisedStored
        }
        val keptAll = writeMessages(sessionId, all)
        // The stored copy may have been shrunk to the transcript
        // budget; return/report exactly what was stored.
        val keptStored = keptAll.firstOrNull { it.id == stored.id }
            ?: normalisedStored

        val existing = index.firstOrNull { it.id == sessionId }
        // Monotonic: a clock set backwards must not stamp the edit
        // older than the row it replaces, or sync LWW pulls the
        // older cloud copy over this newer local text.
        val now = maxOf(
            System.currentTimeMillis(), existing?.updatedAtMs ?: 0L,
        )
        val title = when {
            existing != null && existing.title.isNotBlank() -> existing.title
            stored.role == MessageRole.USER && stored.content.isNotBlank() ->
                stored.content.trim().lineSequence().first().take(MAX_TITLE_CHARS)
            else -> existing?.title ?: ""
        }
        upsertLocked(
            (existing ?: Session(id = sessionId, createdAtMs = now)).copy(
                title = title,
                updatedAtMs = now,
                messageCount = keptAll.size,
                lastMessagePreview = keptStored.content.trim()
                    .replace(Regex("\\s+"), " ").take(MAX_PREVIEW_CHARS),
            ),
        )
        // Build checkpoint capture: every persisted assistant turn
        // that ran tools (or failed) refreshes this chat's resume
        // point. Fail-soft — a checkpoint write must never fail the
        // message append that carries the actual history.
        runCatching { captureBuildCheckpointLocked(keptStored) }
        keptStored
    }

    /**
     * Replace a session's whole history (import / repair).
     * Messages are normalised to [sessionId] and deduped by id (last
     * copy wins AND takes the last occurrence's position). A missing
     * row is created so history never sits in an orphan file no
     * drawer entry points at — unless the id is tombstoned, in
     * which case the write is dropped (a late repair must not
     * resurrect a deleted chat; ChatSync revives via
     * [applyPulledSession]).
     *
     * The row's `updatedAtMs` (the sync LWW key) is PRESERVED
     * unless [updatedAtMs] is passed: a repair must not make a
     * stale local copy look newest and win over a cloud edit
     * (pass 3 M2). A brand-new row stamps now.
     */
    fun replaceMessages(
        sessionId: String,
        messages: List<ChatMessage>,
        updatedAtMs: Long? = null,
    ) {
        synchronized(LOCK) {
            requireValidSessionId(sessionId)
            if (readTombstones().containsKey(sessionId)) return
            val normalised = LinkedHashMap<String, ChatMessage>()
            for (message in messages) {
                val id = message.id.ifBlank {
                    "local-" + UUID.randomUUID().toString()
                }
                normalised.remove(id)
                normalised[id] = message.copy(id = id, sessionId = sessionId)
            }
            val index = readIndex()
            val kept = writeMessages(sessionId, normalised.values.toList())
            val now = System.currentTimeMillis()
            val existing = index.firstOrNull { it.id == sessionId }
            upsertLocked(
                (existing ?: Session(id = sessionId, createdAtMs = now)).copy(
                    messageCount = kept.size,
                    updatedAtMs = updatedAtMs ?: existing?.updatedAtMs ?: now,
                    lastMessagePreview = kept.lastOrNull()?.content
                        ?.trim()?.replace(Regex("\\s+"), " ")
                        ?.take(MAX_PREVIEW_CHARS) ?: "",
                ),
            )
        }
    }

    /** Drop a session's messages but keep the row; stamps as an edit. */
    fun clearMessages(sessionId: String) {
        replaceMessages(
            sessionId, emptyList(), updatedAtMs = System.currentTimeMillis(),
        )
        // History gone = nothing to resume; the event log stays.
        runCatching { clearBuildCheckpoint(sessionId) }
    }

    // ------------------------------------------------- build checkpoint

    /** This chat's persisted build checkpoint, or null. */
    fun buildCheckpoint(sessionId: String): BuildCheckpoint? =
        synchronized(LOCK) {
            if (sessionId.isBlank() ||
                readTombstones().containsKey(sessionId)
            ) {
                null
            } else {
                readBuildStateLocked(sessionId).checkpoint
            }
        }

    /** Persist [checkpoint] for its chat (tombstoned chats refuse). */
    fun saveBuildCheckpoint(checkpoint: BuildCheckpoint): BuildCheckpoint? =
        synchronized(LOCK) {
            if (checkpoint.sessionId.isBlank() ||
                readTombstones().containsKey(checkpoint.sessionId)
            ) {
                return null
            }
            val state = readBuildStateLocked(checkpoint.sessionId)
            val saved = checkpoint.copy(
                updatedAtMs = System.currentTimeMillis(),
            ).normalized()
            writeBuildStateLocked(
                checkpoint.sessionId,
                state.copy(
                    checkpoint = saved,
                    events = appendBuildEvent(
                        state.events,
                        BuildEvent(
                            sessionId = saved.sessionId,
                            turnId = saved.turnId,
                            type = BuildEventType.CHECKPOINT_SAVED,
                            detail = saved.phase.wire,
                        ),
                    ),
                ),
            )
            saved
        }

    /**
     * Clear the checkpoint (clean finish). The event log is kept.
     * With [turnId] set, only that turn's checkpoint clears — a
     * stale finish must not erase a newer turn's resume point.
     */
    fun clearBuildCheckpoint(sessionId: String, turnId: String? = null) {
        synchronized(LOCK) {
            if (sessionId.isBlank()) return
            val state = readBuildStateLocked(sessionId)
            val current = state.checkpoint ?: return
            if (!turnId.isNullOrBlank() && current.turnId.isNotBlank() &&
                !AgentToolPolicy.isSameTurnFamily(
                    current.turnId, turnId,
                )
            ) {
                return
            }
            writeBuildStateLocked(sessionId, state.copy(checkpoint = null))
        }
    }

    /** This chat's build event log, oldest first, newest [limit] kept. */
    fun buildEvents(sessionId: String, limit: Int = 0): List<BuildEvent> =
        synchronized(LOCK) {
            if (sessionId.isBlank()) return emptyList()
            val events = readBuildStateLocked(sessionId).events
            if (limit in 1 until events.size) events.takeLast(limit) else events
        }

    /** Append one event to this chat's build log (deduped, capped). */
    fun recordBuildEvent(event: BuildEvent) {
        synchronized(LOCK) { recordBuildEventLocked(event) }
    }

    private fun recordBuildEventLocked(event: BuildEvent) {
        if (event.sessionId.isBlank() ||
            readTombstones().containsKey(event.sessionId)
        ) {
            return
        }
        val state = readBuildStateLocked(event.sessionId)
        val events = appendBuildEvent(state.events, event)
        if (events != state.events) {
            writeBuildStateLocked(event.sessionId, state.copy(events = events))
        }
    }

    /**
     * Live progress note from the background service (skill load /
     * omo / preview / file written): creates or refines the
     * checkpoint mid-turn, so an app kill after this point resumes
     * with the phase, files and skills known so far — not just the
     * last finished turn. [detail] is a skill name, file path or
     * preview entry depending on [type].
     */
    fun noteBuildProgress(
        sessionId: String,
        turnId: String,
        type: String,
        detail: String = "",
    ): BuildCheckpoint? = synchronized(LOCK) {
        if (sessionId.isBlank() ||
            readTombstones().containsKey(sessionId)
        ) {
            return null
        }
        val state = readBuildStateLocked(sessionId)
        val now = System.currentTimeMillis()
        val base = state.checkpoint?.takeIf {
            it.turnId.isBlank() || turnId.isBlank() ||
                AgentToolPolicy.isSameTurnFamily(it.turnId, turnId)
        } ?: BuildCheckpoint(
            sessionId = sessionId, turnId = turnId,
            createdAtMs = now, updatedAtMs = now,
        )
        val phase = when (type) {
            BuildEventType.SKILL_LOAD -> BuildPhase.SKILL_LOADING
            BuildEventType.OMO -> BuildPhase.OMO
            BuildEventType.PREVIEW -> BuildPhase.PREVIEW
            BuildEventType.VERIFYING -> BuildPhase.VERIFYING
            BuildEventType.FILE_WRITTEN -> BuildPhase.BUILDING
            else -> base.phase
        }
        val updated = base.copy(
            // Keep the more specific continuation id: a progress
            // note under the base job id must not downgrade a
            // migrated jobId-rN checkpoint back to jobId.
            turnId = when {
                turnId.isBlank() -> base.turnId
                AgentToolPolicy.continuationAttempt(base.turnId) >
                    AgentToolPolicy.continuationAttempt(turnId) &&
                    AgentToolPolicy.isSameTurnFamily(
                        base.turnId, turnId,
                    ) -> base.turnId
                else -> turnId
            },
            phase = phase,
            filesWritten = if (type == BuildEventType.FILE_WRITTEN &&
                detail.isNotBlank()
            ) {
                base.filesWritten + detail
            } else {
                base.filesWritten
            },
            skillsLoaded = if (type == BuildEventType.SKILL_LOAD &&
                detail.isNotBlank()
            ) {
                base.skillsLoaded + detail
            } else {
                base.skillsLoaded
            },
            previewFile = if (type == BuildEventType.PREVIEW &&
                detail.isNotBlank()
            ) {
                detail
            } else {
                base.previewFile
            },
            updatedAtMs = now,
        ).normalized(now)
        writeBuildStateLocked(
            sessionId,
            state.copy(
                checkpoint = updated,
                events = appendBuildEvent(
                    state.events,
                    BuildEvent(sessionId, updated.turnId, type, detail, now),
                ),
            ),
        )
        updated
    }

    /**
     * Mark the build interrupted (app kill surfacing / stream EOF /
     * failure): the checkpoint stays resumable and the event log
     * records why. Creates a checkpoint when none exists yet, so
     * even a stream that died before its first tool call resumes.
     */
    fun markBuildInterrupted(
        sessionId: String,
        turnId: String = "",
        streamEof: Boolean = false,
        errorMessage: String? = null,
    ): BuildCheckpoint? = synchronized(LOCK) {
        if (sessionId.isBlank() ||
            readTombstones().containsKey(sessionId)
        ) {
            return null
        }
        val state = readBuildStateLocked(sessionId)
        val now = System.currentTimeMillis()
        val base = state.checkpoint ?: BuildCheckpoint(
            sessionId = sessionId, turnId = turnId,
            createdAtMs = now, updatedAtMs = now,
        )
        // A clean DONE checkpoint is not resurrected as interrupted
        // by a late failure note for an older turn.
        if (base.phase == BuildPhase.DONE && turnId.isNotBlank() &&
            base.turnId.isNotBlank() &&
            !AgentToolPolicy.isSameTurnFamily(base.turnId, turnId)
        ) {
            return base
        }
        val updated = base.copy(
            turnId = when {
                turnId.isBlank() -> base.turnId
                AgentToolPolicy.continuationAttempt(base.turnId) >
                    AgentToolPolicy.continuationAttempt(turnId) &&
                    AgentToolPolicy.isSameTurnFamily(
                        base.turnId, turnId,
                    ) -> base.turnId
                else -> turnId
            },
            phase = if (streamEof) {
                BuildPhase.STREAM_EOF
            } else {
                BuildPhase.INTERRUPTED
            },
            errorMessage = errorMessage ?: base.errorMessage,
            updatedAtMs = now,
        ).normalized(now)
        var events = appendBuildEvent(
            state.events,
            BuildEvent(
                sessionId, updated.turnId,
                if (streamEof) {
                    BuildEventType.STREAM_EOF
                } else {
                    BuildEventType.ERROR
                },
                errorMessage?.take(BuildCheckpoint.MAX_ERROR_CHARS) ?: "",
                now,
            ),
        )
        events = appendBuildEvent(
            events,
            BuildEvent(
                sessionId, updated.turnId,
                BuildEventType.CHECKPOINT_SAVED, updated.phase.wire, now,
            ),
        )
        writeBuildStateLocked(
            sessionId, state.copy(checkpoint = updated, events = events),
        )
        updated
    }

    /**
     * Begin resuming this chat's checkpoint: counts the resume,
     * moves the phase to RESUMING (still resumable if killed again)
     * and logs it. Null when there is nothing resumable, or when
     * [turnId] names a different turn than the checkpoint's.
     */
    fun beginBuildResume(
        sessionId: String,
        turnId: String? = null,
    ): BuildCheckpoint? = synchronized(LOCK) {
        if (sessionId.isBlank() ||
            readTombstones().containsKey(sessionId)
        ) {
            return null
        }
        val state = readBuildStateLocked(sessionId)
        val current = state.checkpoint ?: return null
        // Mid-build phases count too: a hard kill (no onDestroy /
        // boot surfacing) leaves phase=building, and this same job
        // re-running IS the resume. DONE / QUESTION_PENDING never.
        if (!current.isResumable &&
            current.phase !in ACTIVE_BUILD_PHASES
        ) {
            return null
        }
        if (!turnId.isNullOrBlank() && current.turnId.isNotBlank() &&
            !AgentToolPolicy.isSameTurnFamily(
                current.turnId, turnId,
            )
        ) {
            return null
        }
        val now = System.currentTimeMillis()
        val resumeCount = current.resumeCount + 1
        val updated = current.copy(
            // Migrate the checkpoint to this resume's
            // continuation identity (jobId-rN): the resumed
            // turn runs under it, so its incomplete predecessor
            // row cannot make it a duplicate, and later guards
            // match by turn family.
            turnId = if (turnId.isNullOrBlank()) {
                current.turnId
            } else {
                AgentToolPolicy.continuationTurnId(
                    AgentToolPolicy.baseTurnId(turnId),
                    resumeCount,
                )
            },
            phase = BuildPhase.RESUMING,
            resumeCount = resumeCount,
            updatedAtMs = now,
        ).normalized(now)
        writeBuildStateLocked(
            sessionId,
            state.copy(
                checkpoint = updated,
                events = appendBuildEvent(
                    state.events,
                    BuildEvent(
                        sessionId, updated.turnId,
                        BuildEventType.CHECKPOINT_RESUME,
                        "resume #${updated.resumeCount}", now,
                    ),
                ),
            ),
        )
        updated
    }

    /** Clean finish: phase DONE (+ preview event when one exists). */
    fun completeBuild(sessionId: String, turnId: String = "") {
        synchronized(LOCK) {
            if (sessionId.isBlank() ||
                readTombstones().containsKey(sessionId)
            ) {
                return
            }
            val state = readBuildStateLocked(sessionId)
            val current = state.checkpoint ?: return
            if (turnId.isNotBlank() && current.turnId.isNotBlank() &&
                !AgentToolPolicy.isSameTurnFamily(
                    current.turnId, turnId,
                )
            ) {
                return
            }
            val now = System.currentTimeMillis()
            val preview = current.previewFile
                ?: current.filesWritten.lastOrNull {
                    it.substringAfterLast('/') == "index.html"
                }
            var events = state.events
            if (preview != null) {
                events = appendBuildEvent(
                    events,
                    BuildEvent(
                        sessionId, current.turnId,
                        BuildEventType.PREVIEW, preview, now,
                    ),
                )
            }
            events = appendBuildEvent(
                events,
                BuildEvent(
                    sessionId, current.turnId,
                    BuildEventType.TURN_DONE, "", now,
                ),
            )
            writeBuildStateLocked(
                sessionId,
                state.copy(
                    checkpoint = current.copy(
                        phase = BuildPhase.DONE,
                        previewFile = preview,
                        errorMessage = null,
                        updatedAtMs = now,
                    ).normalized(now),
                    events = events,
                ),
            )
        }
    }

    // ------------------------------------------- build checkpoint internals

    private data class BuildState(
        val checkpoint: BuildCheckpoint? = null,
        val events: List<BuildEvent> = emptyList(),
    )

    private fun buildFile(sessionId: String): File =
        File(dir, "build-${fileStem(sessionId)}.json")

    /**
     * Capture/refresh the checkpoint from a persisted assistant
     * turn. Casual chat (no tools, no error, no existing
     * checkpoint) is not checkpointed. Files/skills accumulate
     * across turns of the same chat build; tool calls and plan are
     * the latest turn's. Events are derived for skill loads, omo
     * (delegate_slices), preview entry writes and the save itself.
     */
    private fun captureBuildCheckpointLocked(message: ChatMessage) {
        if (message.role != MessageRole.ASSISTANT) return
        val sessionId = message.sessionId
        val state = readBuildStateLocked(sessionId)
        val existing = state.checkpoint
        if (message.toolCalls.isEmpty() && !message.isError &&
            existing == null
        ) {
            return
        }
        val now = System.currentTimeMillis()
        val turnId = turnIdOf(message)
        // Continuation attempts (jobId-rN) are the same build:
        // files/skills/resumeCount carry over and the checkpoint
        // turnId migrates to the continuation id.
        val sameTurn = existing != null &&
            (existing.turnId.isBlank() ||
                AgentToolPolicy.isSameTurnFamily(
                    existing.turnId, turnId,
                ))
        val files = ArrayList(existing?.filesWritten ?: emptyList())
        val skills = ArrayList(existing?.skillsLoaded ?: emptyList())
        var events = state.events
        fun log(type: String, detail: String) {
            events = appendBuildEvent(
                events, BuildEvent(sessionId, turnId, type, detail, now),
            )
        }
        for (call in message.toolCalls) {
            val args = Json.parseOrNull(call.argumentsJson)?.asObject()
            when (call.name) {
                "read_skill", "list_skills" -> {
                    val skill = args?.optString("name", "")?.trim()
                        .orEmpty().ifBlank { call.name }
                    if (call.status == ToolCallStatus.SUCCEEDED) {
                        skills.add(skill)
                    }
                    log(BuildEventType.SKILL_LOAD, skill)
                }
                // Stored records keep the original name, so the
                // site alias logs as OMO exactly like canonical.
                "delegate_slices", "omo_coordinate" ->
                    log(BuildEventType.OMO, call.summary)
                "write_file", "append_file", "edit_file" -> {
                    val path = args?.optString("path", "")?.trim().orEmpty()
                    if (path.isNotBlank() &&
                        call.status == ToolCallStatus.SUCCEEDED
                    ) {
                        files.add(path)
                        log(BuildEventType.FILE_WRITTEN, path)
                        if (path.substringAfterLast('/') == "index.html") {
                            log(BuildEventType.PREVIEW, path)
                        }
                    }
                }
            }
        }
        val questionPending = message.toolCalls.any { call ->
            call.resultJson?.contains("QUESTION_PENDING") == true
        }
        val preview = files.lastOrNull {
            it.substringAfterLast('/') == "index.html"
        } ?: existing?.previewFile
        val phase = when {
            message.isError ->
                if (sameTurn && existing?.phase == BuildPhase.STREAM_EOF) {
                    BuildPhase.STREAM_EOF
                } else {
                    BuildPhase.INTERRUPTED
                }
            questionPending -> BuildPhase.QUESTION_PENDING
            preview != null && files.isNotEmpty() -> BuildPhase.DONE
            files.isNotEmpty() -> BuildPhase.DONE
            message.toolCalls.isNotEmpty() -> BuildPhase.PLANNING
            else -> BuildPhase.DONE
        }
        if (message.isError) {
            log(
                if (phase == BuildPhase.STREAM_EOF) {
                    BuildEventType.STREAM_EOF
                } else {
                    BuildEventType.ERROR
                },
                message.content.take(BuildCheckpoint.MAX_ERROR_CHARS),
            )
        }
        log(BuildEventType.CHECKPOINT_SAVED, phase.wire)
        val checkpoint = BuildCheckpoint(
            sessionId = sessionId,
            turnId = turnId,
            phase = phase,
            plan = message.content.trim()
                .take(BuildCheckpoint.MAX_PLAN_CHARS)
                .ifBlank { existing?.plan ?: "" },
            filesWritten = files,
            toolCalls = message.toolCalls.map { call ->
                CheckpointToolCall(
                    id = call.id, name = call.name,
                    status = call.status.name, summary = call.summary,
                )
            },
            skillsLoaded = skills,
            previewFile = preview,
            partialTextTail = message.content
                .takeLast(BuildCheckpoint.MAX_PARTIAL_TAIL_CHARS),
            errorMessage = if (message.isError) {
                existing?.errorMessage
                    ?: message.content.take(BuildCheckpoint.MAX_ERROR_CHARS)
            } else {
                null
            },
            resumeCount = if (sameTurn) existing?.resumeCount ?: 0 else 0,
            createdAtMs = if (sameTurn) {
                existing?.createdAtMs ?: now
            } else {
                now
            },
            updatedAtMs = now,
        ).normalized(now)
        writeBuildStateLocked(
            sessionId, BuildState(checkpoint, events),
        )
    }

    private fun turnIdOf(message: ChatMessage): String =
        message.id.removePrefix("assistant-")

    private fun normalizeErrorText(text: String): String =
        text.trim().removePrefix("Error:").removePrefix("error:")
            .trim().replace(Regex("\\s+"), " ")

    private fun toolCallSignature(message: ChatMessage): String =
        message.toolCalls.joinToString("|") {
            "${it.id}:${it.name}:${it.status.name}"
        }

    /** Deduped (same turn+type+detail) capped event append. */
    private fun appendBuildEvent(
        events: List<BuildEvent>,
        event: BuildEvent,
    ): List<BuildEvent> {
        val clean = event.copy(
            type = event.type.take(64),
            detail = event.detail.take(500),
            turnId = event.turnId.take(500),
        )
        val duplicate = events.any {
            it.turnId == clean.turnId && it.type == clean.type &&
                it.detail == clean.detail
        }
        if (duplicate) return events
        return (events + clean).takeLast(MAX_BUILD_EVENTS)
    }

    /**
     * Build state is derivative (history + files are the truth), so
     * a corrupt build file fails SOFT: restore the committed .bak
     * when possible, else quarantine a copy and read empty — it
     * must never block opening the chat like a corrupt history does.
     */
    private fun readBuildStateLocked(sessionId: String): BuildState {
        val file = buildFile(sessionId)
        val parse: (String) -> BuildState? = { text ->
            Json.parseObjectOrNull(text)?.let { root ->
                buildStateFromMap(root, sessionId)
            }
        }
        val text = runCatching { readFileTextOrNull(file) }.getOrNull()
        if (text != null && text.isNotBlank()) {
            parse(text)?.let { return it }
        }
        runCatching { restoreFromBackup(file, parse) }.getOrNull()
            ?.let { return it }
        if (file.isFile) quarantineCopy(file)
        return BuildState()
    }

    private fun writeBuildStateLocked(sessionId: String, state: BuildState) {
        writeJsonAtomic(
            buildFile(sessionId),
            linkedMapOf<String, Any?>(
                "schemaVersion" to 1,
                "sessionId" to sessionId,
                "checkpoint" to state.checkpoint?.let {
                    buildCheckpointToMap(it)
                },
                "events" to state.events.takeLast(MAX_BUILD_EVENTS).map {
                    linkedMapOf<String, Any?>(
                        "turnId" to it.turnId,
                        "type" to it.type,
                        "detail" to it.detail,
                        "atMs" to it.atMs,
                    )
                },
            ),
        )
    }

    private fun buildStateFromMap(
        root: Map<String, Any?>,
        sessionId: String,
    ): BuildState {
        val now = System.currentTimeMillis()
        val checkpoint = (root["checkpoint"] as? Map<*, *>)?.let { raw ->
            @Suppress("UNCHECKED_CAST")
            buildCheckpointFromMap(raw as Map<String, Any?>, sessionId, now)
        }
        val events = (root["events"] as? List<*>)
            ?.takeLast(MAX_BUILD_EVENTS)
            ?.mapNotNull { item ->
                val map = item as? Map<*, *> ?: return@mapNotNull null
                @Suppress("UNCHECKED_CAST")
                val m = map as Map<String, Any?>
                val type = m.str("type").take(64)
                if (type.isBlank()) return@mapNotNull null
                BuildEvent(
                    sessionId = sessionId,
                    turnId = m.str("turnId").take(500),
                    type = type,
                    detail = m.str("detail").take(500),
                    atMs = m.long("atMs").coerceIn(0L, now),
                )
            } ?: emptyList()
        return BuildState(checkpoint, events)
    }

    // ----------------------------------------------------------------- IO

    /**
     * A row whose id is blank or over [MAX_ID_CHARS] is rejected by
     * [sessionFromMap] on the next read, which makes the WHOLE index
     * strict-corrupt and bricks every chat. Refuse it at write time
     * instead of persisting a store that can never be read back.
     */
    private fun requireValidSessionId(sessionId: String) {
        require(sessionId.isNotBlank() && sessionId.length <= MAX_ID_CHARS) {
            "sessionId must be 1..$MAX_ID_CHARS chars"
        }
    }

    private fun upsertLocked(session: Session) {
        requireValidSessionId(session.id)
        // Persist exactly what sessionFromMap reads back, so the
        // in-memory row and the stored row never diverge (an
        // over-cap title/preview silently truncated on next launch,
        // a future stamp clamped only after a restart).
        val now = System.currentTimeMillis()
        val normalised = session.copy(
            title = session.title.take(MAX_TITLE_CHARS),
            createdAtMs = session.createdAtMs.coerceIn(0L, now),
            updatedAtMs = session.updatedAtMs.coerceIn(0L, now),
            messageCount = session.messageCount
                .coerceIn(0, MAX_MESSAGES_PER_CHAT),
            projectId = session.projectId?.take(500),
            previewUrl = session.previewUrl?.take(2_000),
            lastMessagePreview = session.lastMessagePreview
                .take(MAX_PREVIEW_CHARS),
        )
        val sessions = readIndex().toMutableList()
        val index = sessions.indexOfFirst { it.id == normalised.id }
        if (index >= 0) sessions[index] = normalised
        else sessions.add(0, normalised)
        writeIndex(sessions)
    }

    private fun messagesFile(sessionId: String): File =
        File(dir, "messages-${fileStem(sessionId)}.json")

    /** Pre-`h~` 16-byte-hash name; read/delete migration only. */
    private fun previousMessagesFile(sessionId: String): File =
        File(dir, "messages-${previousFileStem(sessionId)}.json")

    /** Pre-16-byte-hash name for unsafe ids; read/delete migration only. */
    private fun legacyMessagesFile(sessionId: String): File =
        File(dir, "messages-${legacyFileStem(sessionId)}.json")

    /**
     * Session ids are ours (`local-<uuid>`), but a server id could
     * contain anything: keep a readable stem when safe, otherwise hash
     * it — never let an id become a path. 16 hash bytes (128 bit) so
     * two chats can never share a message file by collision.
     */
    private fun fileStem(sessionId: String): String {
        val safe = sessionId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return if (safe == sessionId && safe.length in 1..80) {
            safe
        } else {
            // `h~` prefix (pass 4 H6): a verbatim safe id can never
            // contain `~`, so no crafted safe id can collide with a
            // hashed stem and share another chat's message file.
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(sessionId.toByteArray(Charsets.UTF_8))
            "h~" + safe.take(24) + "-" +
                digest.take(16).joinToString("") { "%02x".format(it) }
        }
    }

    private fun previousFileStem(sessionId: String): String {
        val safe = sessionId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        if (safe == sessionId && safe.length in 1..80) return safe
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sessionId.toByteArray(Charsets.UTF_8))
        return safe.take(24) + "-" +
            digest.take(16).joinToString("") { "%02x".format(it) }
    }

    private fun legacyFileStem(sessionId: String): String {
        val safe = sessionId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        if (safe == sessionId && safe.length in 1..80) return safe
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sessionId.toByteArray(Charsets.UTF_8))
        return safe.take(24) + "-" +
            digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun readIndex(): List<Session> {
        // Strict incl. entry shapes (pass 4 M1): valid JSON with
        // wrong-typed entries is corrupt, not "empty" — it restores
        // from .bak or throws instead of wiping on the next write.
        val root = readJsonStrict(indexFile) { text ->
            parseJsonArray(text)?.takeIf { items ->
                items.all { item ->
                    val map = item as? Map<*, *> ?: return@all false
                    @Suppress("UNCHECKED_CAST")
                    sessionFromMap(map as Map<String, Any?>) != null
                }
            }
        } ?: return emptyList()
        val parsed = root.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            @Suppress("UNCHECKED_CAST")
            sessionFromMap(map as Map<String, Any?>)
        }
        // Duplicate ids (pass 5 L2): keep the newest row per id so
        // the drawer never shows duplicates and upsert is unambiguous.
        val byId = LinkedHashMap<String, Session>()
        for (session in parsed) {
            val existing = byId[session.id]
            if (existing == null || session.updatedAtMs > existing.updatedAtMs) {
                byId[session.id] = session
            }
        }
        return byId.values.toList()
    }

    private fun writeIndex(sessions: List<Session>) {
        writeJsonAtomic(indexFile, sessions.map { sessionToMap(it) })
    }

    /**
     * Pass 5 H1: a previous/legacy stem is a verbatim safe id shape,
     * so the file at that name may be ANOTHER live chat's current
     * message file (crafted id created first). It is only this
     * chat's migrated copy when no other live row's current file
     * is that path.
     */
    private fun isAnotherRowsCurrentFile(
        candidate: File,
        sessionId: String,
        liveIds: Set<String>? = null,
    ): Boolean {
        if (candidate.path == messagesFile(sessionId).path) return false
        // Parity chat H5: fail CLOSED when the index is unreadable.
        // Answering "not another chat's file" on corruption let
        // readMessages adopt another chat's history and
        // writeMessages delete its live message file.
        val ids = liveIds ?: runCatching {
            readIndex().map { it.id }.toSet()
        }.getOrElse { return true }
        return ids.any { it != sessionId && messagesFile(it).path == candidate.path }
    }

    private fun deleteOwnMessageFiles(sessionId: String, liveIds: Set<String>) {
        messagesCache.remove(cacheKey(sessionId))
        for (file in listOf(
            messagesFile(sessionId), previousMessagesFile(sessionId),
            legacyMessagesFile(sessionId),
        ).distinctBy { it.path }) {
            if (isAnotherRowsCurrentFile(file, sessionId, liveIds)) continue
            runCatching { file.delete() }
            deleteQuarantineOf(file.name)
        }
        // The build checkpoint + event log die with the chat too
        // (plan text must not outlive the delete).
        val build = buildFile(sessionId)
        runCatching { build.delete() }
        deleteQuarantineOf(build.name)
    }

    private fun cacheKey(sessionId: String): String =
        dir.canonicalPath + "\n" + sessionId

    private fun cachedMessages(sessionId: String): List<ChatMessage>? {
        val entry = messagesCache[cacheKey(sessionId)] ?: return null
        val file = messagesFile(sessionId)
        if (!file.isFile || file.length() != entry.length) return null
        val gen = File(dir, file.name + GEN_SUFFIX)
        val committed = runCatching {
            if (gen.isFile && gen.length() <= 4_096L) {
                gen.readText().trim()
            } else {
                null
            }
        }.getOrNull() ?: return null
        if (committed != entry.genHash) return null
        val mtime = runCatching {
            Files.getLastModifiedTime(file.toPath()).toString()
        }.getOrNull() ?: return null
        if (mtime != entry.mtime) return null
        // Copy: callers may sort/takeLast; messages are immutable.
        return ArrayList(entry.messages)
    }

    private fun cacheMessages(
        sessionId: String,
        file: File,
        bytes: ByteArray,
        kept: List<ChatMessage>,
    ) {
        val mtime = runCatching {
            Files.getLastModifiedTime(file.toPath()).toString()
        }.getOrNull() ?: return
        val key = cacheKey(sessionId)
        messagesCache.remove(key)
        messagesCache[key] = CachedMessages(
            genHash = sha256Hex(bytes),
            length = bytes.size.toLong(),
            mtime = mtime,
            messages = ArrayList(kept),
        )
        while (messagesCache.size > MAX_CACHED_TRANSCRIPTS) {
            messagesCache.remove(messagesCache.keys.first())
        }
    }

    private fun readMessages(sessionId: String): List<ChatMessage> {
        // Transcript perf (pass 4/5 M10): a write-through cache of
        // the last committed generation, validated by the .gen
        // commit hash + length + nanosecond mtime. Every in-process
        // write goes through writeMessages under LOCK and refreshes
        // the entry, so a hit is exactly the stored generation;
        // any other writer changes length/mtime/gen and misses.
        // This removes the whole-file parse + budget enforce from
        // every append/read of a long chat (the rewrite itself
        // stays atomic + backed up, unchanged).
        cachedMessages(sessionId)?.let { return it }
        var file = messagesFile(sessionId)
        if (!file.exists() && previousMessagesFile(sessionId).exists() &&
            !isAnotherRowsCurrentFile(previousMessagesFile(sessionId), sessionId)
        ) {
            file = previousMessagesFile(sessionId)
        }
        if (!file.exists() && legacyMessagesFile(sessionId).exists() &&
            !isAnotherRowsCurrentFile(legacyMessagesFile(sessionId), sessionId)
        ) {
            file = legacyMessagesFile(sessionId)
        }
        // Oversized transcript (memory/OOM H1): a file past the
        // transcript budget — written before the budget existed,
        // or with multi-byte text — is recovered by streaming it
        // and keeping the newest window that fits, never loaded
        // whole and never treated as corrupt. The next write
        // rewrites it inside the budget (self-healing).
        if (file.isFile &&
            file.length() > TranscriptBudget.MAX_TRANSCRIPT_CHARS
        ) {
            val recovered = recoverOversizeMessages(file, sessionId)
            if (recovered != null && recovered.complete) {
                return recovered.messages
            }
            // Torn/invalid oversized primary: its partial window
            // must not shadow a complete committed backup. Try
            // the backup first; only when it is absent,
            // uncommitted or itself incomplete does the partial
            // primary stand (still better than empty).
            val backup = committedBackupRecovery(file, sessionId)
            if (backup != null && backup.complete) {
                return writeMessages(sessionId, backup.messages)
            }
            if (recovered != null) return recovered.messages
            if (backup != null) {
                return writeMessages(sessionId, backup.messages)
            }
        } else {
            // Primary absent/corrupt-small but the committed
            // backup is oversized: recover that instead of
            // failing the chat closed forever. A healthy primary
            // is never overwritten by its backup.
            val backup = File(dir, file.name + BACKUP_SUFFIX)
            if (backup.isFile &&
                backup.length() > TranscriptBudget.MAX_TRANSCRIPT_CHARS &&
                isCommittedBackup(file, backup) &&
                !isReadableMessageFile(file, sessionId)
            ) {
                recoverOversizeMessages(backup, sessionId)?.let { recovered ->
                    return writeMessages(sessionId, recovered.messages)
                }
            }
        }
        // Lenient per-chat: backup restore first, else quarantine
        // and read empty — one chat's torn file cannot wipe others.
        // Wrong-typed entries are corrupt too (M1), not droppable.
        val parsed = readJsonLenient(file) { text ->
            parseMessageArray(text, sessionId)
        } ?: return emptyList()
        // Duplicate ids (torn/merged file): keep the last copy at
        // its last position, like replaceMessages — duplicates
        // double-render, break the row count, and append's
        // replace-in-place would clone one copy over both slots.
        val byId = LinkedHashMap<String, ChatMessage>()
        for (message in parsed) {
            byId.remove(message.id)
            byId[message.id] = message
        }
        // Budget in memory too (count/field caps): a file that
        // parses today must not grow past the parse cap on the
        // next append. EXACT serialised size, same encoder as
        // the write path: an approximate size over-estimates
        // small messages, so an in-budget file read back pruned
        // and the next append cemented the loss.
        return TranscriptBudget.enforce(byId.values.toList()) {
            exactMessageChars(it)
        }.messages
    }

    /**
     * Clean messages or null (wrong-typed = corrupt, M1).
     * Transcript perf (pass 4/5 M10): parse each entry ONCE — the
     * old shape validated via messageFromMap and then mapped every
     * entry through it again on every append/read.
     */
    private fun parseMessageArray(
        text: String,
        sessionId: String,
    ): List<ChatMessage>? {
        val items = parseJsonArray(text) ?: return null
        val out = ArrayList<ChatMessage>(items.size)
        for (item in items) {
            val map = item as? Map<*, *> ?: return null
            @Suppress("UNCHECKED_CAST")
            out += messageFromMap(map as Map<String, Any?>, sessionId)
                ?: return null
        }
        return out
    }

    private fun isReadableMessageFile(file: File, sessionId: String): Boolean {
        if (!file.isFile) return false
        val text = runCatching { readFileTextOrNull(file) }.getOrNull()
            ?: return false
        return text.isNotBlank() &&
            parseMessageArray(text, sessionId) != null
    }

    /** A recovered transcript plus whether it is whole. */
    private data class Recovery(
        val messages: List<ChatMessage>,
        /**
         * False when the scan hit a torn tail, an unparseable
         * element or an element too large to buffer: the window
         * is partial and a complete committed backup wins.
         * Budget pruning of the oldest messages does NOT make a
         * recovery incomplete — that is the honest-marker path.
         */
        val complete: Boolean,
    )

    /**
     * Recover an oversized message file by streaming its array
     * elements and keeping the newest window inside the budget.
     * Unparseable elements are counted into the honest marker,
     * an element too large to buffer becomes a stub message, and
     * null is returned only when the file is not a JSON array at
     * all (genuine corruption keeps the fail-closed path).
     * Window sizes are the EXACT serialised size of the shrunk
     * message (same encoder as the write path), so a huge but
     * shrinkable element cannot evict older in-budget messages
     * that the write path would have kept.
     */
    private fun recoverOversizeMessages(
        file: File,
        sessionId: String,
    ): Recovery? {
        val kept = ArrayDeque<ChatMessage>()
        val keptSizes = ArrayDeque<Int>()
        var keptChars = 0
        var omitted = 0
        var invalid = 0
        var sawElement = false
        fun offer(message: ChatMessage) {
            val shrunk = TranscriptBudget.shrink(message)
            val sizeChars = exactMessageChars(shrunk)
            kept.addLast(shrunk)
            keptSizes.addLast(sizeChars + 1)
            keptChars += sizeChars + 1
            while (kept.size > 1 &&
                (keptChars > TranscriptBudget.MAX_TRANSCRIPT_CHARS ||
                    kept.size > TranscriptBudget.MAX_MESSAGES - 1)
            ) {
                kept.removeFirst()
                keptChars -= keptSizes.removeFirst()
                omitted++
            }
        }
        val scan = runCatching {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                TranscriptBudget.scanArrayElements(
                    reader,
                    onElement = { text ->
                        sawElement = true
                        val map = Json.parseOrNull(text)?.toPlain()
                            as? Map<*, *>
                        @Suppress("UNCHECKED_CAST")
                        val message = map?.let {
                            messageFromMap(
                                it as Map<String, Any?>, sessionId,
                            )
                        }
                        if (message == null) {
                            invalid++
                            omitted++
                        } else {
                            offer(message)
                        }
                    },
                    onOversizeElement = { prefix ->
                        sawElement = true
                        val id = Regex(
                            "\"id\"\\s*:\\s*\"([^\"]{1,500})\"",
                        ).find(prefix)?.groupValues?.get(1)
                            ?: "oversized-message-${kept.size + omitted}"
                        offer(
                            ChatMessage(
                                id = id,
                                sessionId = sessionId,
                                role = MessageRole.ASSISTANT,
                                content = "[oversized message omitted " +
                                    "from stored history — it exceeded " +
                                    "the size limit]",
                            ),
                        )
                    },
                )
            }
        }.getOrNull() ?: return null
        if (!scan.sawArray) return null
        if (!sawElement) {
            // A closed empty array (however padded) is a whole,
            // empty transcript; a torn one is not recoverable.
            return if (scan.truncatedTail) {
                null
            } else {
                Recovery(emptyList(), complete = true)
            }
        }
        val byId = LinkedHashMap<String, ChatMessage>()
        for (message in kept) {
            byId.remove(message.id)
            byId[message.id] = message
        }
        val messages = TranscriptBudget.enforce(
            byId.values.toList(),
            alreadyOmitted = omitted,
        ) { exactMessageChars(it) }.messages
        return Recovery(
            messages = messages,
            complete = !scan.truncatedTail && invalid == 0 &&
                scan.oversizeElements == 0,
        )
    }

    /**
     * The committed `.bak` generation of [file] as a recovery,
     * or null when there is no backup, it is not the committed
     * generation (an uncommitted backup must never resurrect),
     * or it does not parse/recover at all. A small backup must
     * parse whole; an oversized one goes through the streaming
     * recovery and reports its own completeness.
     */
    private fun committedBackupRecovery(
        file: File,
        sessionId: String,
    ): Recovery? {
        val backup = File(dir, file.name + BACKUP_SUFFIX)
        if (!backup.isFile || !isCommittedBackup(file, backup)) {
            return null
        }
        if (backup.length() > TranscriptBudget.MAX_TRANSCRIPT_CHARS) {
            return recoverOversizeMessages(backup, sessionId)
        }
        val text = runCatching { readFileTextOrNull(backup) }
            .getOrNull() ?: return null
        val root = parseMessageArray(text, sessionId) ?: return null
        val byId = LinkedHashMap<String, ChatMessage>()
        for (message in root) {
            byId.remove(message.id)
            byId[message.id] = message
        }
        return Recovery(
            messages = TranscriptBudget.enforce(
                byId.values.toList(),
            ) { exactMessageChars(it) }.messages,
            complete = true,
        )
    }

    /** Exact serialised size of one stored message. */
    private fun exactMessageChars(message: ChatMessage): Int =
        Json.stringify(messageToMap(message)).length

    /**
     * True when [backup] is the committed generation of [file]
     * (pass 5 M1), hashing by streaming so an oversized backup
     * is never loaded whole just to check the marker.
     */
    private fun isCommittedBackup(file: File, backup: File): Boolean {
        val gen = File(dir, file.name + GEN_SUFFIX)
        if (!gen.isFile) return true // legacy backup-first file
        if (gen.length() > 4_096L) return false
        val committed = runCatching { gen.readText().trim() }
            .getOrNull() ?: return false
        val digest = MessageDigest.getInstance("SHA-256")
        val hashed = runCatching {
            backup.inputStream().buffered().use { input ->
                val buf = ByteArray(65_536)
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    digest.update(buf, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull() ?: return false
        return committed == hashed
    }

    /**
     * Write [messages] inside the transcript budget and return
     * exactly what was stored (shrunk/pruned copy, marker
     * included), so row counts and returned messages never
     * diverge from the file. Exact serialised size per message:
     * the write cap and the parser cap agree by construction.
     */
    private fun writeMessages(
        sessionId: String,
        messages: List<ChatMessage>,
    ): List<ChatMessage> {
        // Serialize each kept message ONCE: the budget measure and
        // the file bytes share the same strings (the old shape
        // serialized every message for enforce, then the whole
        // list again for the write).
        val serialized = HashMap<ChatMessage, String>()
        fun serialize(message: ChatMessage): String =
            serialized.getOrPut(message) {
                Json.stringify(messageToMap(message))
            }
        val kept = TranscriptBudget.enforce(messages) {
            serialize(it).length
        }.messages
        val bytes = kept.joinToString(
            separator = ",", prefix = "[", postfix = "]",
        ) { serialize(it) }.toByteArray(Charsets.UTF_8)
        val file = messagesFile(sessionId)
        writeJsonBytesAtomic(file, bytes)
        cacheMessages(sessionId, file, bytes, kept)
        // Migrated: older-named copies must not shadow or linger —
        // unless that name is another live chat's current file (H1).
        for (old in listOf(
            previousMessagesFile(sessionId), legacyMessagesFile(sessionId),
        )) {
            if (old.path != messagesFile(sessionId).path &&
                !isAnotherRowsCurrentFile(old, sessionId)
            ) {
                runCatching { old.delete() }
                deleteQuarantineOf(old.name)
            }
        }
        return kept
    }

    // ------------------------------------------------- tombstones / owners

    private fun readTombstones(): Map<String, Long> =
        readJsonObject(tombstoneFile) { map ->
            map.all { (id, value) ->
                id.isNotBlank() && (value as? Number)?.toLong()
                    ?.let { it > 0L } == true
            }
        }.entries.associate { (id, value) ->
            id to (value as Number).toLong()
        }

    private fun recordTombstoneLocked(sessionId: String, deletedAtMs: Long): Long {
        // Clamp future stamps to now: a far-future tombstone can
        // never be pruned and out-stamps every legitimate revive
        // (cloud stamps are already clamped by ChatSync; this is
        // the belt for direct callers / a skewed local clock).
        val stamp = if (deletedAtMs > 0L) {
            minOf(deletedAtMs, System.currentTimeMillis())
        } else {
            System.currentTimeMillis()
        }
        val tombstones = readTombstones().toMutableMap()
        val kept = minOf(
            maxOf(tombstones[sessionId] ?: 0L, stamp),
            System.currentTimeMillis(),
        )
        if (tombstones[sessionId] != kept) {
            tombstones[sessionId] = kept
            writeJsonAtomic(tombstoneFile, tombstones)
        }
        return kept
    }

    private fun clearTombstoneLocked(sessionId: String) {
        val tombstones = readTombstones().toMutableMap()
        if (tombstones.remove(sessionId) != null) {
            writeJsonAtomic(tombstoneFile, tombstones)
        }
    }

    private fun readOwners(): Map<String, String> =
        readJsonObject(ownersFile) { map ->
            map.all { (id, value) ->
                id.isNotBlank() && (value as? String)?.isNotBlank() == true
            }
        }.entries.associate { (id, value) -> id to (value as String) }

    /**
     * Parsed JSON object for tombstones/owners: empty only when the
     * file is genuinely absent. Corrupt restores from `.bak` or
     * throws — never empty (pass 3 C3).
     */
    private fun readJsonObject(
        file: File,
        valid: (Map<String, Any?>) -> Boolean = { true },
    ): Map<String, Any?> =
        readJsonStrict(file) { text ->
            Json.parseObjectOrNull(text)?.takeIf(valid)
        } ?: emptyMap()

    private fun parseJsonArray(text: String): List<Any?>? {
        if (text.isBlank()) return null
        return Json.parseOrNull(text)?.asArray()?.items?.map { it.toPlain() }
    }

    /**
     * Strict read: null when [file] is absent; corrupt content is
     * restored from the `<name>.bak` last-good copy when that
     * parses, otherwise the corrupt bytes are quarantined and
     * [IOException] is thrown so no caller writes back an "empty"
     * store over every other chat.
     */
    private fun <T> readJsonStrict(file: File, parse: (String) -> T?): T? {
        // Absent primary / directory in place (pass 5 L1): a good
        // committed .bak still restores instead of reading empty.
        val text = runCatching { readFileTextOrNull(file) }.getOrNull()
        if (text == null) {
            restoreFromBackup(file, parse)?.let { return it }
            if (!file.exists()) return null
            throw IOException(
                "Corrupt store file ${file.name} and no good backup; " +
                    "refusing to treat it as empty.",
            )
        }
        if (text.isNotBlank()) parse(text)?.let { return it }
        restoreFromBackup(file, parse)?.let { return it }
        // Do NOT quarantine here (pass 4 C2): moving the corrupt
        // file away makes the NEXT read see an absent file = empty,
        // and the next write wipes the store. Leave it in place so
        // every read keeps failing closed; keep a copy for forensics.
        quarantineCopy(file)
        throw IOException(
            "Corrupt store file ${file.name} and no good backup; " +
                "refusing to treat it as empty.",
        )
    }

    /**
     * Per-chat message read: absent restores a committed .bak (L1);
     * corrupt with no good backup THROWS and leaves the file in
     * place (pass 5 M5) — reading empty let the next append
     * overwrite the whole history with one message.
     */
    private fun <T> readJsonLenient(file: File, parse: (String) -> T?): T? {
        val text = runCatching { readFileTextOrNull(file) }.getOrNull()
        if (text == null) {
            restoreFromBackup(file, parse)?.let { return it }
            if (!file.exists()) return null
            throw IOException(
                "Corrupt message file ${file.name} and no good backup; " +
                    "refusing to treat history as empty.",
            )
        }
        if (text.isNotBlank()) parse(text)?.let { return it }
        restoreFromBackup(file, parse)?.let { return it }
        quarantineCopy(file)
        throw IOException(
            "Corrupt message file ${file.name} and no good backup; " +
                "refusing to treat history as empty.",
        )
    }

    /**
     * Restore [file] from its `.bak` when the backup parses.
     * The corrupt primary is copied aside, then overwritten
     * atomically; if that write fails the IOException propagates
     * and the corrupt primary stays in place (pass 4 C2) — never
     * return the backup while the primary is absent/corrupt, or
     * the next read treats the store as empty and wipes it.
     */
    private fun <T> restoreFromBackup(file: File, parse: (String) -> T?): T? {
        val backup = File(dir, file.name + BACKUP_SUFFIX)
        val backupText = runCatching { readFileTextOrNull(backup) }
            .getOrNull() ?: return null
        if (backupText.isBlank()) return null
        // Pass 5 M1: .bak is written before the primary, so it can
        // hold an UNCOMMITTED generation (kill/IO failure between
        // the writes). Only restore when the commit marker (.gen,
        // written after the primary lands) matches the backup hash.
        // No marker = legacy backup-first file, allowed once.
        val gen = File(dir, file.name + GEN_SUFFIX)
        if (gen.isFile) {
            if (gen.length() > 4_096L) return null
            val committed = runCatching { gen.readText().trim() }
                .getOrNull()
            if (committed != sha256Hex(backupText.toByteArray(Charsets.UTF_8))) {
                return null
            }
        }
        val parsed = parse(backupText) ?: return null
        quarantineCopy(file)
        if (file.isDirectory) {
            // Directory in place of the primary (L1): only an EMPTY
            // directory may be removed to restore into.
            if (!file.list().isNullOrEmpty() || !file.delete()) return null
        }
        writeBytesAtomic(file, backupText.toByteArray(Charsets.UTF_8))
        return parsed
    }

    /**
     * File text, or null when the file simply does not exist.
     * Exists-but-unreadable (IO error, a directory in its place)
     * throws: callers must fail the operation rather than treat the
     * store as empty and overwrite it on the next write.
     */
    private fun readFileTextOrNull(
        file: File,
        maxBytes: Long = MAX_STORE_FILE_BYTES,
    ): String? {
        if (!file.exists()) return null
        if (!file.isFile) throw IOException("Not a readable file: ${file.name}")
        // Length-check BEFORE readText (memory/OOM H1): an
        // unbounded stored file must never be loaded whole.
        // Oversized transcripts take the streaming recovery path
        // in readMessages; anything else this large is corrupt
        // and fails closed via the backup/throw path.
        if (file.length() > maxBytes) {
            throw IOException(
                "Store file ${file.name} too large " +
                    "(${file.length()} bytes, max $maxBytes).",
            )
        }
        return file.readText(Charsets.UTF_8)
    }

    /**
     * Move a corrupt file aside (unique suffix, so two quarantines
     * in one millisecond cannot collide — pass 3 L3), keeping at
     * most [MAX_QUARANTINE_FILES] per base name (oldest pruned) so
     * full transcripts do not accumulate forever. If the rename
     * fails the corrupt file is deleted after all — re-reading and
     * re-quarantining it on every call is worse.
     */
    private fun quarantine(file: File) {
        if (!file.exists()) return
        val moved = runCatching {
            file.renameTo(
                File(
                    dir,
                    "${file.name}.corrupt-${System.currentTimeMillis()}" +
                        "-${System.nanoTime()}",
                ),
            )
        }.getOrDefault(false)
        if (!moved) runCatching { file.delete() }
        pruneQuarantine(file.name)
    }

    /** Copy (never move) a corrupt strict file aside; see C2 above. */
    private fun quarantineCopy(file: File) {
        if (!file.isFile) return
        // Never copy an oversized transcript aside (disk/OOM):
        // the original stays in place for the recovery path.
        if (file.length() > MAX_STORE_FILE_BYTES) return
        // One copy per corrupt generation: repeated failing reads
        // must not mint a new transcript copy every call.
        val existing = dir.listFiles()?.any {
            it.name.startsWith("${file.name}.corrupt-") &&
                it.length() == file.length() &&
                it.lastModified() >= file.lastModified()
        } == true
        if (!existing) {
            runCatching {
                file.copyTo(
                    File(
                        dir,
                        "${file.name}.corrupt-${System.currentTimeMillis()}" +
                            "-${System.nanoTime()}",
                    ),
                )
            }
        }
        pruneQuarantine(file.name)
    }

    /**
     * Per-file cap + age + global cap (pass 4 L3): quarantined
     * transcripts must not accumulate forever across chats.
     */
    private fun pruneQuarantine(baseName: String) {
        val all = dir.listFiles()
            ?.filter { it.name.contains(".corrupt-") }
            ?.sortedBy { it.lastModified() } ?: return
        val cutoff = System.currentTimeMillis() - QUARANTINE_MAX_AGE_MS
        for (old in all) {
            if (old.lastModified() in 1 until cutoff) {
                runCatching { old.delete() }
            }
        }
        val sameBase = all.filter {
            it.name.startsWith("$baseName.corrupt-") && it.exists()
        }
        sameBase.dropLast(MAX_QUARANTINE_FILES).forEach {
            runCatching { it.delete() }
        }
        val remaining = all.filter { it.exists() }
        remaining.dropLast(MAX_QUARANTINE_TOTAL).forEach {
            runCatching { it.delete() }
        }
    }

    private fun deleteQuarantineOf(baseName: String) {
        // Quarantined copies AND the .bak of a deleted chat's
        // messages must not survive the delete.
        runCatching { File(dir, baseName + BACKUP_SUFFIX).delete() }
        runCatching { File(dir, baseName + GEN_SUFFIX).delete() }
        dir.listFiles()
            ?.filter { it.name.startsWith("$baseName.corrupt-") }
            ?.forEach { runCatching { it.delete() } }
    }

    /** Remove temp files orphaned by a killed process (age-gated). */
    private fun sweepStaleTmpLocked() {
        val cutoff = System.currentTimeMillis() - STALE_TMP_MS
        dir.listFiles()
            ?.filter {
                it.name.contains(".tmp-") && it.lastModified() in 1 until cutoff
            }
            ?.forEach { runCatching { it.delete() } }
    }

    /**
     * Atomic + durable write: temp file, fsync, rename over the
     * target, fsync the folder. Never truncates the live file as a
     * fallback — if the rename cannot land, the old contents stay
     * and the caller sees the failure.
     */
    private fun writeJsonAtomic(file: File, value: Any?) {
        writeJsonBytesAtomic(
            file, Json.stringify(value).toByteArray(Charsets.UTF_8),
        )
    }

    private fun writeJsonBytesAtomic(file: File, bytes: ByteArray) {
        // Backup FIRST with the new bytes (pass 4 M2): a kill
        // between the writes leaves a valid old primary + a newer
        // backup, never a backup a generation behind (which would
        // resurrect a just-deleted chat on restore) and never a
        // deleted title lingering in `.bak`. A backup failure
        // fails the write before the primary changes.
        writeBytesAtomic(File(dir, file.name + BACKUP_SUFFIX), bytes)
        writeBytesAtomic(file, bytes)
        // Commit marker LAST (M1): until this lands, restore will
        // not resurrect the backup generation above.
        writeBytesAtomic(
            File(dir, file.name + GEN_SUFFIX),
            sha256Hex(bytes).toByteArray(Charsets.UTF_8),
        )
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun writeBytesAtomic(file: File, bytes: ByteArray) {
        if (!dir.exists()) dir.mkdirs()
        val temp = createTempFileNoFollow(dir, ".${file.name}.tmp-")
        val tmp = temp.file
        try {
            temp.writeBytes(bytes)
            temp.close()
            if (!tmp.renameTo(file)) {
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            fsyncDir(dir)
        } catch (e: IOException) {
            temp.close()
            tmp.delete()
            throw e
        }
    }

    private fun fsyncDir(folder: File) {
        runCatching {
            FileChannel.open(folder.toPath(), StandardOpenOption.READ).use {
                it.force(true)
            }
        }
    }

    // ------------------------------------------------------- (de)serialise

    private fun sessionToMap(s: Session): Map<String, Any?> = linkedMapOf(
        "id" to s.id,
        "title" to s.title,
        "mode" to s.mode.name,
        "createdAtMs" to s.createdAtMs,
        "updatedAtMs" to s.updatedAtMs,
        "messageCount" to s.messageCount,
        "projectId" to s.projectId,
        "previewUrl" to s.previewUrl,
        "isRunning" to s.isRunning,
        "lastMessagePreview" to s.lastMessagePreview,
    )

    private fun sessionFromMap(m: Map<String, Any?>): Session? {
        val id = m["id"] as? String ?: return null
        if (id.isBlank() || id.length > MAX_ID_CHARS) return null
        // Wrong-typed fields are semantic corruption (pass 5 L2),
        // not ""/0 defaults that a later write would cement.
        for (k in listOf("title", "mode", "lastMessagePreview")) {
            if (m[k] != null && m[k] !is String) return null
        }
        for (k in listOf("createdAtMs", "updatedAtMs", "messageCount")) {
            if (m[k] != null && m[k] !is Number) return null
        }
        for (k in listOf("projectId", "previewUrl")) {
            if (m[k] != null && m[k] !is String) return null
        }
        if (m["isRunning"] != null && m["isRunning"] !is Boolean) return null
        val now = System.currentTimeMillis()
        return Session(
            id = id,
            title = m.str("title").take(MAX_TITLE_CHARS),
            mode = enumOr(m.str("mode"), AgentMode.CODER),
            createdAtMs = m.long("createdAtMs").coerceIn(0L, now),
            updatedAtMs = m.long("updatedAtMs").coerceIn(0L, now),
            messageCount = m.long("messageCount")
                .coerceIn(0L, MAX_MESSAGES_PER_CHAT.toLong()).toInt(),
            projectId = (m["projectId"] as? String)?.take(500),
            previewUrl = (m["previewUrl"] as? String)?.take(2_000),
            isRunning = m["isRunning"] as? Boolean ?: false,
            lastMessagePreview = m.str("lastMessagePreview")
                .take(MAX_PREVIEW_CHARS),
        )
    }

    private fun messageToMap(m: ChatMessage): Map<String, Any?> = linkedMapOf(
        "id" to m.id,
        "sessionId" to m.sessionId,
        "role" to m.role.name,
        "content" to m.content,
        "createdAtMs" to m.createdAtMs,
        "model" to m.model,
        "toolCalls" to m.toolCalls.map { tc ->
            linkedMapOf<String, Any?>(
                "id" to tc.id,
                "name" to tc.name,
                "argumentsJson" to tc.argumentsJson,
                "status" to tc.status.name,
                "resultJson" to tc.resultJson,
                "summary" to tc.summary,
                "startedAtMs" to tc.startedAtMs,
                "finishedAtMs" to tc.finishedAtMs,
                "extraContentJson" to tc.extraContentJson,
            )
        },
        "attachments" to m.attachments.map { a ->
            linkedMapOf<String, Any?>(
                "id" to a.id,
                "name" to a.name,
                "mimeType" to a.mimeType,
                "uri" to a.uri,
                "sizeBytes" to a.sizeBytes,
            )
        },
        "isError" to m.isError,
        "checkpointId" to m.checkpointId,
        "durationMs" to m.durationMs,
        // isStreaming is transient by definition; never persisted true.
    )

    private fun messageFromMap(m: Map<String, Any?>, sessionId: String): ChatMessage? {
        val id = m["id"] as? String ?: return null
        if (id.isBlank()) return null
        for (k in listOf("role", "content", "model")) {
            if (m[k] != null && m[k] !is String) return null
        }
        for (k in listOf("createdAtMs", "durationMs")) {
            if (m[k] != null && m[k] !is Number) return null
        }
        if (m["isError"] != null && m["isError"] !is Boolean) return null
        if (m["checkpointId"] != null && m["checkpointId"] !is String) return null
        if (m["toolCalls"] != null &&
            (m["toolCalls"] as? List<*>)?.all { it is Map<*, *> } != true
        ) return null
        if (m["attachments"] != null &&
            (m["attachments"] as? List<*>)?.all { it is Map<*, *> } != true
        ) return null
        val now = System.currentTimeMillis()
        return ChatMessage(
            id = id,
            // Force the file's session (pass 4 M8): a copied/collided
            // file must not surface messages stamped for another chat.
            sessionId = sessionId,
            role = enumOr(m.str("role"), MessageRole.ASSISTANT),
            content = m.str("content"),
            createdAtMs = m.long("createdAtMs").coerceIn(0L, now),
            model = m.str("model"),
            // Parity chat H3: cap at the engine's config maximum
            // (5000), newest kept. take(100) silently dropped calls
            // 101+ of a 240-call turn and the next append rewrote
            // the file without them — permanent record loss.
            toolCalls = (m["toolCalls"] as? List<*>)
                ?.takeLast(MAX_TOOL_CALLS_PER_MESSAGE)
                ?.mapNotNull { item ->
                    val tc = item as? Map<*, *>
                        ?: return@mapNotNull null
                    @Suppress("UNCHECKED_CAST")
                    val map = tc as Map<String, Any?>
                    ToolCall(
                        id = map.str("id"),
                        name = map.str("name"),
                        argumentsJson = map.str("argumentsJson")
                            .ifBlank { "{}" },
                        status = enumOr(
                            map.str("status"),
                            ToolCallStatus.SUCCEEDED,
                        ),
                        resultJson = map["resultJson"] as? String,
                        summary = map.str("summary"),
                        startedAtMs = map.long("startedAtMs")
                            .coerceIn(0L, now),
                        finishedAtMs = map.long("finishedAtMs")
                            .coerceIn(0L, now),
                        extraContentJson =
                            (map["extraContentJson"] as? String)
                                ?.takeIf { it.length <= 16_384 },
                    )
                } ?: emptyList(),
            attachments = (m["attachments"] as? List<*>)?.take(20)
                ?.mapNotNull { item ->
                    val a = item as? Map<*, *>
                        ?: return@mapNotNull null
                    @Suppress("UNCHECKED_CAST")
                    val map = a as Map<String, Any?>
                    Attachment(
                        id = map.str("id"),
                        name = map.str("name"),
                        mimeType = map.str("mimeType"),
                        uri = map.str("uri"),
                        sizeBytes = map.long("sizeBytes")
                            .coerceAtLeast(0L),
                    )
                } ?: emptyList(),
            isStreaming = false,
            isError = m["isError"] as? Boolean ?: false,
            checkpointId = m["checkpointId"] as? String,
            durationMs = m.long("durationMs").coerceAtLeast(0L),
        )
    }

    private fun Map<String, Any?>.str(key: String): String =
        this[key] as? String ?: ""

    private fun Map<String, Any?>.long(key: String): Long =
        (this[key] as? Number)?.toLong() ?: 0L

    private inline fun <reified T : Enum<T>> enumOr(name: String, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: fallback

    companion object {
        private const val INDEX_FILE = "sessions.json"
        private const val TOMBSTONE_FILE = "deleted.json"
        private const val OWNERS_FILE = "owners.json"
        private const val MAX_QUARANTINE_FILES = 3
        private const val MAX_QUARANTINE_TOTAL = 12
        private const val QUARANTINE_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
        private const val BACKUP_SUFFIX = ".bak"
        private const val GEN_SUFFIX = ".gen"
        private const val MAX_ID_CHARS = 500
        /** AgentEngineConfig.maxToolCallsPerTurn upper bound. */
        private const val MAX_TOOL_CALLS_PER_MESSAGE = 5_000
        /** Stored count cap: the transcript budget, marker incl. */
        private const val MAX_MESSAGES_PER_CHAT =
            TranscriptBudget.MAX_MESSAGES

        /** Hard read bound for any store file (see readFileTextOrNull). */
        private const val MAX_STORE_FILE_BYTES = 16L * 1024L * 1024L
        private const val STALE_TMP_MS = 60L * 60L * 1000L
        /** Per-chat build event log cap (newest kept). */
        private const val MAX_BUILD_EVENTS = 300

        /** Phases a hard-killed turn can be found in at resume. */
        private val ACTIVE_BUILD_PHASES = setOf(
            BuildPhase.PLANNING, BuildPhase.SKILL_LOADING,
            BuildPhase.BUILDING, BuildPhase.OMO,
            BuildPhase.VERIFYING, BuildPhase.PREVIEW,
        )
        const val MAX_TITLE_CHARS = 80
        const val MAX_PREVIEW_CHARS = 120

        /** One lock for every instance in the process (UI/engine/service). */
        private val LOCK = Any()

        /** Write-through transcript cache bound (pass 4/5 M10). */
        private const val MAX_CACHED_TRANSCRIPTS = 3

        private data class CachedMessages(
            val genHash: String,
            val length: Long,
            val mtime: String,
            val messages: List<ChatMessage>,
        )

        /** Guarded by [LOCK]; insertion-ordered for LRU eviction. */
        private val messagesCache =
            LinkedHashMap<String, CachedMessages>()
    }
}
