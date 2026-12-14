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
 * other's read-modify-write updates. A corrupt file is moved aside as
 * `<name>.corrupt-<ts>` (capped, see [MAX_QUARANTINE_FILES]) and
 * treated as empty — the app must open even if a previous process
 * died mid-write. A file that exists but cannot be READ is different:
 * that throws [IOException] and no write follows, so one transient
 * storage error can never rewrite the index/sidecar as "empty" and
 * wipe every other chat. Unknown enum values from a newer app
 * version fall back instead of crashing (forward compat).
 *
 * Deletion is tombstoned FIRST and forever (until an explicit
 * [upsertSession] revive, e.g. a newer cloud copy pulling back):
 * [appendMessage]/[replaceMessages] for a tombstoned id are dropped,
 * so an in-flight or queued turn finishing after the user deleted
 * the chat cannot resurrect it locally or (via ChatSync) in cloud.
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

    /** All sessions, most recently updated first. */
    fun listSessions(): List<Session> = synchronized(LOCK) {
        readIndex().sortedByDescending { it.updatedAtMs }
    }

    /**
     * Sessions visible to the signed-in account [ownerUidHash]
     * (SHA-256 hex of the uid, as ChatSync stores it): its own chats
     * plus never-owned (created signed-out / not yet synced) chats.
     * Another account's chats are hidden, not deleted. A null/blank
     * hash (signed out) returns everything — the drawer decides what
     * signed-out may see; this only stops account B browsing account
     * A's chats after a sign-in switch on a shared phone.
     */
    fun listSessionsForOwner(ownerUidHash: String?): List<Session> =
        synchronized(LOCK) {
            val all = readIndex().sortedByDescending { it.updatedAtMs }
            if (ownerUidHash.isNullOrBlank()) {
                all
            } else {
                val owners = readOwners()
                all.filter { session ->
                    val owner = owners[session.id]
                    owner.isNullOrBlank() || owner == ownerUidHash
                }
            }
        }

    /** Owning account uid hash for [sessionId], or "" when unowned. */
    fun ownerHash(sessionId: String): String = synchronized(LOCK) {
        readOwners()[sessionId] ?: ""
    }

    /** Stamp the owning account (ChatSync, on push/pull). Hash only. */
    fun stampOwner(sessionId: String, ownerUidHash: String) {
        if (sessionId.isBlank() || ownerUidHash.isBlank()) return
        synchronized(LOCK) {
            val owners = readOwners().toMutableMap()
            if (owners[sessionId] != ownerUidHash) {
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

    fun getSession(sessionId: String): Session? = synchronized(LOCK) {
        readIndex().firstOrNull { it.id == sessionId }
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
        writeMessages(session.id, emptyList())
        writeIndex(listOf(session) + existing)
        session
    }

    /**
     * Insert or replace a session row (message file untouched).
     * This is the explicit-revive path: upserting a tombstoned id
     * clears its tombstone (ChatSync pulling a cloud copy that is
     * newer than the delete). Late turn writes never come through
     * here — they use [appendMessage], which drops tombstoned ids.
     */
    fun upsertSession(session: Session): Session = synchronized(LOCK) {
        val sessions = readIndex().toMutableList()
        clearTombstoneLocked(session.id)
        val index = sessions.indexOfFirst { it.id == session.id }
        if (index >= 0) sessions[index] = session else sessions.add(0, session)
        writeIndex(sessions)
        session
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
        deletedAtMs: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(LOCK) {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        val sessions = readIndex()
        val existed = sessions.any { it.id == sessionId } ||
            messagesFile(sessionId).isFile || legacyMessagesFile(sessionId).isFile
        recordTombstoneLocked(sessionId, deletedAtMs)
        if (sessions.any { it.id == sessionId }) {
            writeIndex(sessions.filterNot { it.id == sessionId })
        }
        runCatching { messagesFile(sessionId).delete() }
        runCatching { legacyMessagesFile(sessionId).delete() }
        deleteQuarantineOf(messagesFile(sessionId).name)
        deleteQuarantineOf(legacyMessagesFile(sessionId).name)
        existed
    }

    // ------------------------------------------------------------ messages

    /** Messages oldest-first; [limit] keeps only the newest [limit]. */
    fun messages(sessionId: String, limit: Int = 0): List<ChatMessage> =
        synchronized(LOCK) {
            if (readTombstones().containsKey(sessionId)) return emptyList()
            val all = readMessages(sessionId)
            if (limit in 1 until all.size) all.takeLast(limit) else all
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
        existingMessages.firstOrNull { it.id == stored.id }?.let { return it }
        // Index read BEFORE the message write: if it is unreadable
        // the append fails whole, never half-lands.
        val index = readIndex()
        val all = existingMessages + stored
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
        stored
    }

    /**
     * Replace a session's whole history (import / repair / sync pull).
     * Messages are normalised to [sessionId] and deduped by id (last
     * copy wins). A missing row is created so history never sits in
     * an orphan file no drawer entry points at — unless the id is
     * tombstoned, in which case the write is dropped (a late repair
     * must not resurrect a deleted chat; ChatSync revives explicitly
     * via [upsertSession] before replacing).
     */
    fun replaceMessages(sessionId: String, messages: List<ChatMessage>) {
        synchronized(LOCK) {
            require(sessionId.isNotBlank()) { "sessionId must not be blank" }
            if (readTombstones().containsKey(sessionId)) return
            val normalised = LinkedHashMap<String, ChatMessage>()
            for (message in messages) {
                val id = message.id.ifBlank {
                    "local-" + UUID.randomUUID().toString()
                }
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
                    updatedAtMs = now,
                    lastMessagePreview = kept.lastOrNull()?.content
                        ?.trim()?.replace(Regex("\\s+"), " ")
                        ?.take(MAX_PREVIEW_CHARS) ?: "",
                ),
            )
        }
    }

    /** Drop a session's messages but keep the session row. */
    fun clearMessages(sessionId: String) = replaceMessages(sessionId, emptyList())

    // ----------------------------------------------------------------- IO

    private fun upsertLocked(session: Session) {
        val sessions = readIndex().toMutableList()
        val index = sessions.indexOfFirst { it.id == session.id }
        if (index >= 0) sessions[index] = session else sessions.add(0, session)
        writeIndex(sessions)
    }

    private fun messagesFile(sessionId: String): File =
        File(dir, "messages-${fileStem(sessionId)}.json")

    /** Pre-16-byte-hash name for unsafe ids; read/delete migration only. */
    private fun legacyMessagesFile(sessionId: String): File =
        File(dir, "messages-${fileStem(sessionId, hashBytes = 8)}.json")

    /**
     * Session ids are ours (`local-<uuid>`), but a server id could
     * contain anything: keep a readable stem when safe, otherwise hash
     * it — never let an id become a path. 16 hash bytes (128 bit) so
     * two chats can never share a message file by collision.
     */
    private fun fileStem(sessionId: String, hashBytes: Int = 16): String {
        val safe = sessionId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return if (safe == sessionId && safe.length in 1..80) {
            safe
        } else {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(sessionId.toByteArray(Charsets.UTF_8))
            safe.take(24) + "-" +
                digest.take(hashBytes).joinToString("") { "%02x".format(it) }
        }
    }

    private fun readIndex(): List<Session> {
        val root = readJsonArray(indexFile) ?: return emptyList()
        return root.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            @Suppress("UNCHECKED_CAST")
            sessionFromMap(map as Map<String, Any?>)
        }
    }

    private fun writeIndex(sessions: List<Session>) {
        writeJsonAtomic(indexFile, sessions.map { sessionToMap(it) })
    }

    private fun readMessages(sessionId: String): List<ChatMessage> {
        var file = messagesFile(sessionId)
        if (!file.exists() && legacyMessagesFile(sessionId).exists()) {
            file = legacyMessagesFile(sessionId)
        }
        val root = readJsonArray(file) ?: return emptyList()
        return root.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            @Suppress("UNCHECKED_CAST")
            messageFromMap(map as Map<String, Any?>, sessionId)
        }
    }

    private fun writeMessages(sessionId: String, messages: List<ChatMessage>) {
        writeJsonAtomic(messagesFile(sessionId), messages.map { messageToMap(it) })
        // Migrated: the legacy-named copy must not shadow or linger.
        val legacy = legacyMessagesFile(sessionId)
        if (legacy.path != messagesFile(sessionId).path) {
            runCatching { legacy.delete() }
        }
    }

    // ------------------------------------------------- tombstones / owners

    private fun readTombstones(): Map<String, Long> =
        readJsonObject(tombstoneFile).entries.mapNotNull { (id, value) ->
            val stamp = (value as? Number)?.toLong() ?: return@mapNotNull null
            if (id.isBlank() || stamp <= 0L) null else id to stamp
        }.toMap()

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
        readJsonObject(ownersFile).entries.mapNotNull { (id, value) ->
            val hash = value as? String ?: return@mapNotNull null
            if (id.isBlank() || hash.isBlank()) null else id to hash
        }.toMap()

    /** Parsed JSON object; empty when missing/corrupt, throw on IO error. */
    private fun readJsonObject(file: File): Map<String, Any?> {
        val text = readFileTextOrNull(file) ?: return emptyMap()
        val parsed = Json.parseObjectOrNull(text)
        if (parsed == null) {
            quarantine(file)
            return emptyMap()
        }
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

    /** Parsed JSON array, or null when missing/corrupt (file moved aside). */
    private fun readJsonArray(file: File): List<Any?>? {
        val text = readFileTextOrNull(file) ?: return null
        if (text.isBlank()) {
            // Our writes are never blank; a blank file is a torn write.
            quarantine(file)
            return null
        }
        val parsed = Json.parseOrNull(text)
        val array = parsed?.asArray()
        if (array == null) {
            // Never lose data silently, never crash on it either.
            quarantine(file)
            return null
        }
        return array.items.map { it.toPlain() }
    }

    /**
     * Move a corrupt file aside, keeping at most
     * [MAX_QUARANTINE_FILES] per base name (oldest pruned) so full
     * transcripts do not accumulate forever. If the rename fails the
     * corrupt file is deleted after all — re-reading and
     * re-quarantining it on every call is worse.
     */
    private fun quarantine(file: File) {
        val moved = runCatching {
            file.renameTo(
                File(dir, "${file.name}.corrupt-${System.currentTimeMillis()}"),
            )
        }.getOrDefault(false)
        if (!moved) runCatching { file.delete() }
        val quarantined = dir.listFiles()
            ?.filter { it.name.startsWith("${file.name}.corrupt-") }
            ?.sortedBy { it.lastModified() }
            ?: return
        quarantined.dropLast(MAX_QUARANTINE_FILES).forEach {
            runCatching { it.delete() }
        }
    }

    private fun deleteQuarantineOf(baseName: String) {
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
        if (!dir.exists()) dir.mkdirs()
        val bytes = Json.stringify(value).toByteArray(Charsets.UTF_8)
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
        if (id.isBlank()) return null
        return Session(
            id = id,
            title = m.str("title"),
            mode = enumOr(m.str("mode"), AgentMode.CODER),
            createdAtMs = m.long("createdAtMs"),
            updatedAtMs = m.long("updatedAtMs"),
            messageCount = m.long("messageCount").toInt(),
            projectId = m["projectId"] as? String,
            previewUrl = m["previewUrl"] as? String,
            isRunning = m["isRunning"] as? Boolean ?: false,
            lastMessagePreview = m.str("lastMessagePreview"),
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
        return ChatMessage(
            id = id,
            sessionId = (m["sessionId"] as? String)?.ifBlank { sessionId } ?: sessionId,
            role = enumOr(m.str("role"), MessageRole.ASSISTANT),
            content = m.str("content"),
            createdAtMs = m.long("createdAtMs"),
            model = m.str("model"),
            toolCalls = (m["toolCalls"] as? List<*>)?.mapNotNull { item ->
                val tc = item as? Map<*, *> ?: return@mapNotNull null
                @Suppress("UNCHECKED_CAST")
                val map = tc as Map<String, Any?>
                ToolCall(
                    id = map.str("id"),
                    name = map.str("name"),
                    argumentsJson = map.str("argumentsJson").ifBlank { "{}" },
                    status = enumOr(map.str("status"), ToolCallStatus.SUCCEEDED),
                    resultJson = map["resultJson"] as? String,
                    summary = map.str("summary"),
                    startedAtMs = map.long("startedAtMs"),
                    finishedAtMs = map.long("finishedAtMs"),
                )
            } ?: emptyList(),
            attachments = (m["attachments"] as? List<*>)?.mapNotNull { item ->
                val a = item as? Map<*, *> ?: return@mapNotNull null
                @Suppress("UNCHECKED_CAST")
                val map = a as Map<String, Any?>
                Attachment(
                    id = map.str("id"),
                    name = map.str("name"),
                    mimeType = map.str("mimeType"),
                    uri = map.str("uri"),
                    sizeBytes = map.long("sizeBytes"),
                )
            } ?: emptyList(),
            isStreaming = false,
            isError = m["isError"] as? Boolean ?: false,
            checkpointId = m["checkpointId"] as? String,
            durationMs = m.long("durationMs"),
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
        private const val STALE_TMP_MS = 60L * 60L * 1000L
        const val MAX_TITLE_CHARS = 80
        const val MAX_PREVIEW_CHARS = 120

        /** One lock for every instance in the process (UI/engine/service). */
        private val LOCK = Any()
    }
}
