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
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID

/**
 * Sessions + messages persistence (S5): plain JSON files in the app
 * sandbox, no Room dependency.
 *
 * Layout under [dir] (default `filesDir/chat/`):
 *  - `sessions.json` — index array, newest first;
 *  - `messages-<sessionId>.json` — one array per session, oldest first;
 *  - `deleted.json` — deletion tombstones (session id -> deleted-at ms);
 *  - `owners.json` — owning account uid hash per session id.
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
        if (sessionId.isBlank() || ownerUidHash.isBlank()) return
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
            val kept = maxOf(tombstones[sessionId] ?: 0L, stamp)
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
            title = title,
            mode = mode,
            createdAtMs = now,
            updatedAtMs = now,
            projectId = projectId,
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
            require(session.id.isNotBlank()) { "session.id must not be blank" }
            val normalised = LinkedHashMap<String, ChatMessage>()
            for (message in messages) {
                val id = message.id.ifBlank {
                    "local-" + UUID.randomUUID().toString()
                }
                normalised.remove(id)
                normalised[id] = message.copy(id = id, sessionId = session.id)
            }
            writeMessages(session.id, normalised.values.toList())
            upsertLocked(session.copy(messageCount = normalised.size))
            clearTombstoneLocked(session.id)
        }
    }

    fun renameSession(sessionId: String, title: String): Session? = synchronized(LOCK) {
        if (readTombstones().containsKey(sessionId)) return null
        val session = readIndex().firstOrNull { it.id == sessionId } ?: return null
        val updated = session.copy(
            title = title.trim().take(MAX_TITLE_CHARS),
            updatedAtMs = System.currentTimeMillis(),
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
        require(sessionId.isNotBlank()) { "message.sessionId must not be blank" }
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
        writeMessages(sessionId, all)

        val existing = index.firstOrNull { it.id == sessionId }
        val now = System.currentTimeMillis()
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
                messageCount = all.size,
                lastMessagePreview = stored.content.trim()
                    .replace(Regex("\\s+"), " ").take(MAX_PREVIEW_CHARS),
            ),
        )
        normalisedStored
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
            require(sessionId.isNotBlank()) { "sessionId must not be blank" }
            if (readTombstones().containsKey(sessionId)) return
            val normalised = LinkedHashMap<String, ChatMessage>()
            for (message in messages) {
                val id = message.id.ifBlank {
                    "local-" + UUID.randomUUID().toString()
                }
                normalised.remove(id)
                normalised[id] = message.copy(id = id, sessionId = sessionId)
            }
            val kept = normalised.values.toList()
            val index = readIndex()
            writeMessages(sessionId, kept)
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
    fun clearMessages(sessionId: String) = replaceMessages(
        sessionId, emptyList(), updatedAtMs = System.currentTimeMillis(),
    )

    // ----------------------------------------------------------------- IO

    private fun upsertLocked(session: Session) {
        val sessions = readIndex().toMutableList()
        val index = sessions.indexOfFirst { it.id == session.id }
        if (index >= 0) sessions[index] = session else sessions.add(0, session)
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
        for (file in listOf(
            messagesFile(sessionId), previousMessagesFile(sessionId),
            legacyMessagesFile(sessionId),
        ).distinctBy { it.path }) {
            if (isAnotherRowsCurrentFile(file, sessionId, liveIds)) continue
            runCatching { file.delete() }
            deleteQuarantineOf(file.name)
        }
    }

    private fun readMessages(sessionId: String): List<ChatMessage> {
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
        // Lenient per-chat: backup restore first, else quarantine
        // and read empty — one chat's torn file cannot wipe others.
        // Wrong-typed entries are corrupt too (M1), not droppable.
        val root = readJsonLenient(file) { text ->
            parseJsonArray(text)?.takeIf { items ->
                items.all { item ->
                    val map = item as? Map<*, *> ?: return@all false
                    @Suppress("UNCHECKED_CAST")
                    messageFromMap(map as Map<String, Any?>, sessionId) != null
                }
            }
        } ?: return emptyList()
        return root.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            @Suppress("UNCHECKED_CAST")
            messageFromMap(map as Map<String, Any?>, sessionId)
        }
    }

    private fun writeMessages(sessionId: String, messages: List<ChatMessage>) {
        writeJsonAtomic(messagesFile(sessionId), messages.map { messageToMap(it) })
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
        val stamp = if (deletedAtMs > 0L) deletedAtMs else System.currentTimeMillis()
        val tombstones = readTombstones().toMutableMap()
        val kept = maxOf(tombstones[sessionId] ?: 0L, stamp)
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
    private fun readFileTextOrNull(file: File): String? {
        if (!file.exists()) return null
        if (!file.isFile) throw IOException("Not a readable file: ${file.name}")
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
        val bytes = Json.stringify(value).toByteArray(Charsets.UTF_8)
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
        val tmp = File(dir, ".${file.name}.tmp-${System.nanoTime()}")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.channel.force(true)
            }
            if (!tmp.renameTo(file)) {
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            fsyncDir(dir)
        } catch (e: IOException) {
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
        private const val MAX_MESSAGES_PER_CHAT = 1_000_000
        private const val STALE_TMP_MS = 60L * 60L * 1000L
        const val MAX_TITLE_CHARS = 80
        const val MAX_PREVIEW_CHARS = 120

        /** One lock for every instance in the process (UI/engine/service). */
        private val LOCK = Any()
    }
}
