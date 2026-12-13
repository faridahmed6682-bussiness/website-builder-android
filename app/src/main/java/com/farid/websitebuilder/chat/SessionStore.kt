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
import java.security.MessageDigest
import java.util.UUID

/**
 * Sessions + messages persistence (S5): plain JSON files in the app
 * sandbox, no Room dependency.
 *
 * Layout under [dir] (default `filesDir/chat/`):
 *  - `sessions.json` — index array, newest first;
 *  - `messages-<sessionId>.json` — one array per session, oldest first.
 *
 * Writes are atomic (temp file + rename) and every public call is
 * synchronised, so the engine, a foreground service and the UI can
 * share one instance. A corrupt file is moved aside as
 * `<name>.corrupt-<ts>` and treated as empty — the app must open even
 * if a previous process died mid-write. Unknown enum values from a
 * newer app version fall back instead of crashing (forward compat).
 *
 * Holds no secrets: message text and tool summaries only. API keys
 * never pass through here.
 */
class SessionStore(private val dir: File) {

    constructor(context: Context) : this(File(context.filesDir, "chat"))

    private val lock = Any()
    private val indexFile: File get() = File(dir, INDEX_FILE)

    init {
        if (!dir.exists()) dir.mkdirs()
    }

    // ------------------------------------------------------------ sessions

    /** All sessions, most recently updated first. */
    fun listSessions(): List<Session> = synchronized(lock) {
        readIndex().sortedByDescending { it.updatedAtMs }
    }

    fun getSession(sessionId: String): Session? = synchronized(lock) {
        readIndex().firstOrNull { it.id == sessionId }
    }

    /** Create and persist a session; returns it with its generated id. */
    fun createSession(
        title: String = "",
        mode: AgentMode = AgentMode.CODER,
        projectId: String? = null,
    ): Session = synchronized(lock) {
        val now = System.currentTimeMillis()
        val session = Session(
            id = "local-" + UUID.randomUUID().toString(),
            title = title,
            mode = mode,
            createdAtMs = now,
            updatedAtMs = now,
            projectId = projectId,
        )
        writeIndex(listOf(session) + readIndex())
        writeMessages(session.id, emptyList())
        session
    }

    /** Insert or replace a session row (message file untouched). */
    fun upsertSession(session: Session): Session = synchronized(lock) {
        val sessions = readIndex().toMutableList()
        val index = sessions.indexOfFirst { it.id == session.id }
        if (index >= 0) sessions[index] = session else sessions.add(0, session)
        writeIndex(sessions)
        session
    }

    fun renameSession(sessionId: String, title: String): Session? = synchronized(lock) {
        val session = readIndex().firstOrNull { it.id == sessionId } ?: return null
        val updated = session.copy(
            title = title.trim().take(MAX_TITLE_CHARS),
            updatedAtMs = System.currentTimeMillis(),
        )
        upsertLocked(updated)
        updated
    }

    /** Mark a turn running/finished (drawer spinner + resume checks). */
    fun setRunning(sessionId: String, running: Boolean): Session? = synchronized(lock) {
        val session = readIndex().firstOrNull { it.id == sessionId } ?: return null
        val updated = session.copy(
            isRunning = running,
            updatedAtMs = System.currentTimeMillis(),
        )
        upsertLocked(updated)
        updated
    }

    /** Delete the session row and its message file. True if it existed. */
    fun deleteSession(sessionId: String): Boolean = synchronized(lock) {
        val sessions = readIndex()
        if (sessions.none { it.id == sessionId }) return false
        writeIndex(sessions.filterNot { it.id == sessionId })
        runCatching { messagesFile(sessionId).delete() }
        true
    }

    // ------------------------------------------------------------ messages

    /** Messages oldest-first; [limit] keeps only the newest [limit]. */
    fun messages(sessionId: String, limit: Int = 0): List<ChatMessage> =
        synchronized(lock) {
            val all = readMessages(sessionId)
            if (limit in 1 until all.size) all.takeLast(limit) else all
        }

    /**
     * Append one message, updating the session's count / preview /
     * updated-at (and deriving a title from the first user message).
     * Creates the session row if it does not exist yet, so the engine
     * can persist into a session the UI created optimistically.
     */
    fun appendMessage(message: ChatMessage): ChatMessage = synchronized(lock) {
        val sessionId = message.sessionId
        require(sessionId.isNotBlank()) { "message.sessionId must not be blank" }
        val stored = if (message.id.isBlank()) {
            message.copy(id = "local-" + UUID.randomUUID().toString())
        } else {
            message
        }
        val all = readMessages(sessionId) + stored
        writeMessages(sessionId, all)

        val existing = readIndex().firstOrNull { it.id == sessionId }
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

    /** Replace a session's whole history (import / repair / truncation). */
    fun replaceMessages(sessionId: String, messages: List<ChatMessage>) {
        synchronized(lock) {
            writeMessages(sessionId, messages)
            val existing = readIndex().firstOrNull { it.id == sessionId }
            if (existing != null) {
                upsertLocked(
                    existing.copy(
                        messageCount = messages.size,
                        updatedAtMs = System.currentTimeMillis(),
                        lastMessagePreview = messages.lastOrNull()?.content
                            ?.trim()?.replace(Regex("\\s+"), " ")
                            ?.take(MAX_PREVIEW_CHARS) ?: "",
                    ),
                )
            }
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

    /**
     * Session ids are ours (`local-<uuid>`), but a server id could
     * contain anything: keep a readable stem when safe, otherwise hash
     * it — never let an id become a path.
     */
    private fun fileStem(sessionId: String): String {
        val safe = sessionId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return if (safe == sessionId && safe.length in 1..80) {
            safe
        } else {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(sessionId.toByteArray(Charsets.UTF_8))
            safe.take(24) + "-" + digest.take(8).joinToString("") { "%02x".format(it) }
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
        val root = readJsonArray(messagesFile(sessionId)) ?: return emptyList()
        return root.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            @Suppress("UNCHECKED_CAST")
            messageFromMap(map as Map<String, Any?>, sessionId)
        }
    }

    private fun writeMessages(sessionId: String, messages: List<ChatMessage>) {
        writeJsonAtomic(messagesFile(sessionId), messages.map { messageToMap(it) })
    }

    /** Parsed JSON array, or null when missing/corrupt (file moved aside). */
    private fun readJsonArray(file: File): List<Any?>? {
        if (!file.isFile) return null
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            return null
        }
        if (text.isBlank()) return emptyList()
        val parsed = Json.parseOrNull(text)
        val array = parsed?.asArray()
        if (array == null) {
            // Never lose data silently, never crash on it either.
            runCatching {
                file.renameTo(File(dir, "${file.name}.corrupt-${System.currentTimeMillis()}"))
            }
            return null
        }
        return array.items.map { it.toPlain() }
    }

    private fun writeJsonAtomic(file: File, value: Any?) {
        if (!dir.exists()) dir.mkdirs()
        val tmp = File(dir, ".${file.name}.tmp-${System.nanoTime()}")
        try {
            tmp.writeText(Json.stringify(value), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(Json.stringify(value), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: IOException) {
            tmp.delete()
            throw e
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
        const val MAX_TITLE_CHARS = 80
        const val MAX_PREVIEW_CHARS = 120
    }
}
