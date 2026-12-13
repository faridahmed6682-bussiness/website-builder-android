package com.farid.websitebuilder.chat

import android.content.Context
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID

/**
 * Per-chat workspace isolation + durable per-chat state (everything
 * inside its own chat).
 *
 * Every chat / side chat owns, keyed ONLY by its session id:
 *  - its project files + preview root,
 *  - its composer draft, mode, scroll position, preview file, tab,
 *  - its turn checkpoint (interrupted-turn resume offer),
 *  - its activity-feed log and subagent (slice) records,
 *  - its memory notes (the per-chat memory context),
 *  - its delegate staging area.
 * Switching chats = save the outgoing chat's UI state, load the
 * incoming chat's; nothing is shared, so nothing can bleed across.
 * Messages themselves stay in [SessionStore] (already per-session);
 * this file owns everything around them.
 *
 * Layout (all inside the app sandbox, survives app close, process
 * death and phone restart — plain files, no cache dir):
 * ```
 * filesDir/projects/<stem>/          project files = preview root
 *                                     (ProjectFiles root; the path
 *                                     Wiring already used per session,
 *                                     and the only shape the preview /
 *                                     files fragments' sandbox guard
 *                                     accepts)
 * filesDir/chat-workspaces/<stem>/   PRIVATE per-chat state, sibling of
 *   workspace.json                    the project, never inside it:
 *   state.json                        the model's file tools and the
 *   activity.json                     preview WebView must never reach
 *   subagents.json                    drafts, checkpoints or memory.
 *   memory-notes.json
 *   staging/<runId>/                  delegate slice staging
 * filesDir/chat-workspaces/active.json   last active session id
 * filesDir/chat-workspaces/claims.json   legacy-dir migration claims
 * ```
 * `<stem>` is [ChatWorkspaceStore.stemFor]: the session id verbatim
 * when it is a safe single segment (UUID / `local-<uuid>` ids are),
 * otherwise a readable prefix + SHA-256 suffix. Two different session
 * ids therefore never resolve to the same folder — unlike the old
 * lossy `[^A-Za-z0-9._-] -> _` sanitisation, under which `a/b` and
 * `a_b` collided into one project. A `workspace.json` marker records
 * the owning session id and [ChatWorkspaceStore.ensureWorkspace]
 * refuses a folder whose marker names a different session.
 *
 * Durability: every write is temp-file + fsync + atomic rename +
 * directory fsync (best effort), so a kill / battery pull mid-write
 * leaves either the old or the new state, never a torn file. A file
 * that is nevertheless corrupt is quarantined as
 * `<name>.corrupt-<ts>` and that slice falls back to empty — the app
 * must always open. All calls are synchronised on one process-wide
 * lock, so UI, engine and foreground service instances cannot
 * interleave writes.
 *
 * Restore on launch: [ChatWorkspaceStore.restoreOnLaunch] must run
 * once per process, before any turn starts (or with the ids of turns
 * genuinely still running in this process passed as live). A turn
 * checkpoint / activity row / subagent left `running` by a dead
 * process is rewritten `interrupted`, and a stale
 * [com.farid.websitebuilder.core.Session.isRunning] is reset, so the
 * UI can offer resume instead of spinning forever.
 *
 * Firestore: [ChatWorkspaceSnapshot] is the serialisable unit for the
 * sync slice — [ChatWorkspaceSnapshot.toMap] is a plain
 * `Map<String, Any?>` (String / Long / Boolean / List / Map / null
 * only, schema-versioned), and [ChatWorkspaceStore.applySnapshot]
 * restores one, refusing a snapshot whose session id does not match
 * the target chat. Project file *contents* are not inlined (Firestore
 * document limits); the snapshot carries a file manifest
 * (path / size / SHA-256) for diffing, and contents move through
 * [ChatWorkspaceStore.restoreProjectFile] / [ChatWorkspace.files].
 *
 * Holds no secrets: drafts, notes, summaries and file metadata only.
 * API keys never pass through here.
 */

// ------------------------------------------------------------------ state

/** Turn lifecycle as persisted per chat; wire names match AgentEngine's. */
enum class WorkspaceTurnState(val wire: String) {
    IDLE("idle"),
    RUNNING("running"),
    INTERRUPTED("interrupted"),
    QUESTION_PENDING("question_pending"),
    ;

    companion object {
        fun fromWire(wire: String?): WorkspaceTurnState =
            entries.firstOrNull { it.wire == wire } ?: IDLE
    }
}

/** Everything the chat screen needs to restore a chat exactly as left. */
data class ChatUiState(
    val draft: String = "",
    val mode: AgentMode = AgentMode.CODER,
    /** First visible message index; -1 = stick to the bottom. */
    val scrollIndex: Int = -1,
    val scrollOffsetPx: Int = 0,
    /** Project-relative preview entry file for THIS chat. */
    val previewFile: String = "index.html",
    /** chat | preview | artifacts | browser | … (MainActivity tab name). */
    val selectedTab: String = "chat",
    /** mobile | desktop. */
    val previewDevice: String = "mobile",
    val updatedAtMs: Long = 0L,
)

/**
 * One persisted activity-feed row. [status] mirrors the UI/agent status
 * names as a plain string (QUEUED / RUNNING / DONE / FAILED /
 * CANCELLED / INTERRUPTED) so chat/ does not depend on ui/ or agents/;
 * the coordinator maps it onto ActivityStepStatus (INTERRUPTED -> FAILED).
 */
data class WorkspaceActivityEntry(
    val id: String,
    val sessionId: String,
    val title: String,
    val agentLabel: String = "",
    val status: String = STATUS_QUEUED,
    val detail: String = "",
    val error: String? = null,
    val startedAtMs: Long? = null,
    val finishedAtMs: Long? = null,
) {
    val isTerminal: Boolean get() = status in TERMINAL_STATUSES

    companion object {
        const val STATUS_QUEUED = "QUEUED"
        const val STATUS_RUNNING = "RUNNING"
        const val STATUS_DONE = "DONE"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_CANCELLED = "CANCELLED"
        const val STATUS_INTERRUPTED = "INTERRUPTED"
        val TERMINAL_STATUSES: Set<String> =
            setOf(STATUS_DONE, STATUS_FAILED, STATUS_CANCELLED, STATUS_INTERRUPTED)
    }
}

/** One persisted subagent (delegate slice) record for this chat. */
data class WorkspaceSubagent(
    val id: String,
    val sessionId: String,
    /** AgentRole id (research / planner / coder / reviewer) or label. */
    val role: String = "",
    val title: String = "",
    /** SliceStatus name: QUEUED/RUNNING/MERGING/DONE/FAILED/CANCELLED/DEFERRED/INTERRUPTED. */
    val status: String = WorkspaceActivityEntry.STATUS_QUEUED,
    val detail: String = "",
    val currentTool: String? = null,
    val filesTotal: Int = 0,
    val filesDone: Int = 0,
    val startedAtMs: Long? = null,
    val finishedAtMs: Long? = null,
    val summary: String = "",
    val error: String? = null,
    /** Delegate run this slice belonged to (its staging folder name). */
    val stagingRunId: String = "",
) {
    val isTerminal: Boolean
        get() = status in WorkspaceActivityEntry.TERMINAL_STATUSES
}

/** One per-chat memory note; the chat's own memory context. */
data class WorkspaceMemoryNote(
    val id: String,
    val sessionId: String,
    val text: String,
    /** user | agent | system — who recorded it. */
    val source: String = "user",
    val pinned: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
)

/** Project file manifest row, for sync diffing (contents not inlined). */
data class WorkspaceFileEntry(
    /** Project-relative, `/`-separated. */
    val path: String,
    val sizeBytes: Long,
    val sha256: String,
    val modifiedAtMs: Long,
)

/** A turn that was running when the process died; offer resume for it. */
data class InterruptedTurn(
    val sessionId: String,
    val checkpoint: TurnCheckpoint?,
)

/** Result of [ChatWorkspaceStore.restoreOnLaunch]. */
data class LaunchRestore(
    val activeSessionId: String?,
    val interrupted: List<InterruptedTurn>,
    /** Sessions whose stale `isRunning` was reset to false. */
    val resetRunningSessionIds: List<String>,
)

enum class MigrationResult {
    MIGRATED,
    NO_LEGACY_FILES,
    ALREADY_CLAIMED,
    TARGET_NOT_EMPTY,
}

data class MigrationOutcome(
    val result: MigrationResult,
    val filesCopied: Int = 0,
    val bytesCopied: Long = 0L,
    /** Session that owns the legacy folder, when already claimed. */
    val claimedBySessionId: String? = null,
)

/**
 * The serialisable per-chat snapshot (Firestore sync unit).
 * [toMap] / [fromMap] use plain values only; unknown fields are
 * ignored and missing fields default, so older/newer app versions can
 * exchange snapshots without crashing.
 */
data class ChatWorkspaceSnapshot(
    val schemaVersion: Int = SCHEMA_VERSION,
    val sessionId: String,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val ui: ChatUiState = ChatUiState(),
    val turnState: WorkspaceTurnState = WorkspaceTurnState.IDLE,
    val checkpoint: TurnCheckpoint? = null,
    val activity: List<WorkspaceActivityEntry> = emptyList(),
    val subagents: List<WorkspaceSubagent> = emptyList(),
    val memoryNotes: List<WorkspaceMemoryNote> = emptyList(),
    val files: List<WorkspaceFileEntry> = emptyList(),
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "schemaVersion" to schemaVersion,
        "sessionId" to sessionId,
        "updatedAtMs" to updatedAtMs,
        "ui" to linkedMapOf<String, Any?>(
            "draft" to ui.draft,
            "mode" to ui.mode.name,
            "scrollIndex" to ui.scrollIndex,
            "scrollOffsetPx" to ui.scrollOffsetPx,
            "previewFile" to ui.previewFile,
            "selectedTab" to ui.selectedTab,
            "previewDevice" to ui.previewDevice,
            "updatedAtMs" to ui.updatedAtMs,
        ),
        "turnState" to turnState.wire,
        "checkpoint" to checkpoint?.let {
            linkedMapOf<String, Any?>(
                "sessionId" to it.sessionId,
                "turnId" to it.turnId,
                "round" to it.round,
                "state" to it.state,
                "updatedAtMs" to it.updatedAtMs,
                "partialTextTail" to it.partialTextTail,
            )
        },
        "activity" to activity.map { e ->
            linkedMapOf<String, Any?>(
                "id" to e.id, "sessionId" to e.sessionId, "title" to e.title,
                "agentLabel" to e.agentLabel, "status" to e.status,
                "detail" to e.detail, "error" to e.error,
                "startedAtMs" to e.startedAtMs, "finishedAtMs" to e.finishedAtMs,
            )
        },
        "subagents" to subagents.map { s ->
            linkedMapOf<String, Any?>(
                "id" to s.id, "sessionId" to s.sessionId, "role" to s.role,
                "title" to s.title, "status" to s.status, "detail" to s.detail,
                "currentTool" to s.currentTool, "filesTotal" to s.filesTotal,
                "filesDone" to s.filesDone, "startedAtMs" to s.startedAtMs,
                "finishedAtMs" to s.finishedAtMs, "summary" to s.summary,
                "error" to s.error, "stagingRunId" to s.stagingRunId,
            )
        },
        "memoryNotes" to memoryNotes.map { n ->
            linkedMapOf<String, Any?>(
                "id" to n.id, "sessionId" to n.sessionId, "text" to n.text,
                "source" to n.source, "pinned" to n.pinned,
                "createdAtMs" to n.createdAtMs, "updatedAtMs" to n.updatedAtMs,
            )
        },
        "files" to files.map { f ->
            linkedMapOf<String, Any?>(
                "path" to f.path, "sizeBytes" to f.sizeBytes,
                "sha256" to f.sha256, "modifiedAtMs" to f.modifiedAtMs,
            )
        },
    )

    fun toJson(): String = Json.stringify(toMap())

    companion object {
        const val SCHEMA_VERSION = 1

        fun fromJson(json: String): ChatWorkspaceSnapshot? =
            Json.parseObjectOrNull(json)?.let { fromMap(it) }

        /** Null only when there is no usable session id. */
        fun fromMap(m: Map<String, Any?>): ChatWorkspaceSnapshot? {
            val sessionId = (m["sessionId"] as? String)?.takeIf { it.isNotBlank() }
                ?: return null
            val uiMap = m.obj("ui")
            val cpMap = m.obj("checkpoint")
            return ChatWorkspaceSnapshot(
                schemaVersion = m.int("schemaVersion", SCHEMA_VERSION),
                sessionId = sessionId,
                updatedAtMs = m.long("updatedAtMs"),
                ui = ChatUiState(
                    draft = uiMap?.str("draft") ?: "",
                    mode = enumOr(uiMap?.str("mode") ?: "", AgentMode.CODER),
                    scrollIndex = uiMap?.int("scrollIndex", -1) ?: -1,
                    scrollOffsetPx = uiMap?.int("scrollOffsetPx") ?: 0,
                    previewFile = uiMap?.str("previewFile")?.ifBlank { "index.html" }
                        ?: "index.html",
                    selectedTab = uiMap?.str("selectedTab")?.ifBlank { "chat" } ?: "chat",
                    previewDevice = uiMap?.str("previewDevice")
                        ?.ifBlank { "mobile" } ?: "mobile",
                    updatedAtMs = uiMap?.long("updatedAtMs") ?: 0L,
                ),
                turnState = WorkspaceTurnState.fromWire(m["turnState"] as? String),
                checkpoint = cpMap?.let {
                    TurnCheckpoint(
                        sessionId = it.str("sessionId").ifBlank { sessionId },
                        turnId = it.str("turnId"),
                        round = it.int("round"),
                        state = it.str("state").ifBlank { "interrupted" },
                        updatedAtMs = it.long("updatedAtMs"),
                        partialTextTail = it.str("partialTextTail"),
                    )
                },
                activity = m.mapList("activity").map { e ->
                    WorkspaceActivityEntry(
                        id = e.str("id"), sessionId = e.str("sessionId")
                            .ifBlank { sessionId },
                        title = e.str("title"), agentLabel = e.str("agentLabel"),
                        status = e.str("status")
                            .ifBlank { WorkspaceActivityEntry.STATUS_QUEUED },
                        detail = e.str("detail"), error = e["error"] as? String,
                        startedAtMs = e.longOrNull("startedAtMs"),
                        finishedAtMs = e.longOrNull("finishedAtMs"),
                    )
                },
                subagents = m.mapList("subagents").map { s ->
                    WorkspaceSubagent(
                        id = s.str("id"), sessionId = s.str("sessionId")
                            .ifBlank { sessionId },
                        role = s.str("role"), title = s.str("title"),
                        status = s.str("status")
                            .ifBlank { WorkspaceActivityEntry.STATUS_QUEUED },
                        detail = s.str("detail"),
                        currentTool = s["currentTool"] as? String,
                        filesTotal = s.int("filesTotal"),
                        filesDone = s.int("filesDone"),
                        startedAtMs = s.longOrNull("startedAtMs"),
                        finishedAtMs = s.longOrNull("finishedAtMs"),
                        summary = s.str("summary"), error = s["error"] as? String,
                        stagingRunId = s.str("stagingRunId"),
                    )
                },
                memoryNotes = m.mapList("memoryNotes").map { n ->
                    WorkspaceMemoryNote(
                        id = n.str("id"), sessionId = n.str("sessionId")
                            .ifBlank { sessionId },
                        text = n.str("text"), source = n.str("source")
                            .ifBlank { "user" },
                        pinned = n["pinned"] as? Boolean ?: false,
                        createdAtMs = n.long("createdAtMs"),
                        updatedAtMs = n.long("updatedAtMs"),
                    )
                },
                files = m.mapList("files").map { f ->
                    WorkspaceFileEntry(
                        path = f.str("path"), sizeBytes = f.long("sizeBytes"),
                        sha256 = f.str("sha256"),
                        modifiedAtMs = f.long("modifiedAtMs"),
                    )
                },
            )
        }
    }
}

// Plain-map readers local to this file (values may arrive from
// Json.parsePlain — Double numbers — or from Firestore — Longs).
private fun Map<String, Any?>.str(key: String): String = this[key] as? String ?: ""
private fun Map<String, Any?>.long(key: String): Long =
    (this[key] as? Number)?.toLong() ?: 0L
private fun Map<String, Any?>.longOrNull(key: String): Long? =
    (this[key] as? Number)?.toLong()
private fun Map<String, Any?>.int(key: String, default: Int = 0): Int =
    (this[key] as? Number)?.toInt() ?: default
@Suppress("UNCHECKED_CAST")
private fun Map<String, Any?>.obj(key: String): Map<String, Any?>? =
    this[key] as? Map<String, Any?>
@Suppress("UNCHECKED_CAST")
private fun Map<String, Any?>.mapList(key: String): List<Map<String, Any?>> =
    (this[key] as? List<*>)?.mapNotNull { it as? Map<String, Any?> } ?: emptyList()
private inline fun <reified T : Enum<T>> enumOr(name: String, fallback: T): T =
    enumValues<T>().firstOrNull { it.name == name } ?: fallback

// ------------------------------------------------------------------ store

/**
 * Owns every chat's workspace folders. Construct from a [Context] in
 * the app, or from explicit roots in JVM tests. Cheap to construct;
 * all instances share one lock and the same files.
 */
class ChatWorkspaceStore(
    private val projectsRoot: File,
    private val workspacesRoot: File,
) {
    constructor(context: Context) : this(
        File(context.filesDir, "projects"),
        File(context.filesDir, "chat-workspaces"),
    )

    // ------------------------------------------------------------- folders

    /** Project/preview folder for [sessionId] (not created). */
    fun projectDir(sessionId: String): File =
        File(projectsRoot, stemFor(sessionId)).canonicalFile

    /** Private state folder for [sessionId] (not created). */
    fun metaDir(sessionId: String): File =
        File(workspacesRoot, stemFor(sessionId)).canonicalFile

    fun workspaceExists(sessionId: String): Boolean =
        File(metaDir(sessionId), MARKER_FILE).isFile

    /**
     * Create (or adopt) this chat's folders and return its handle.
     * Adopting is migration-free for chats whose project already lives
     * at `projects/<sessionId>` (the Wiring path); a project left at
     * the old lossy-sanitised path is copied in once and claimed, so
     * no second chat can ever adopt the same folder.
     *
     * @throws IllegalStateException if the folder's marker names a
     * different session (stem collision / tampering) — never merge.
     */
    fun ensureWorkspace(sessionId: String): ChatWorkspace = synchronized(LOCK) {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        val meta = metaDir(sessionId)
        val project = projectDir(sessionId)
        assertContained(workspacesRoot, meta)
        assertContained(projectsRoot, project)
        val marker = File(meta, MARKER_FILE)
        if (marker.isFile) {
            val owner = readJsonMap(marker)?.str("sessionId")
            check(owner.isNullOrBlank() || owner == sessionId) {
                "Workspace ${meta.name} belongs to another chat; refusing to share it."
            }
        }
        meta.mkdirs()
        project.mkdirs()
        if (!marker.isFile) {
            adoptLegacyProjectLocked(sessionId, project)
            writeJsonAtomic(
                marker,
                linkedMapOf<String, Any?>(
                    "schemaVersion" to ChatWorkspaceSnapshot.SCHEMA_VERSION,
                    "sessionId" to sessionId,
                    "stem" to stemFor(sessionId),
                    "createdAtMs" to System.currentTimeMillis(),
                ),
            )
        }
        ChatWorkspace(this, sessionId, project, meta)
    }

    /** Session ids that have a workspace on disk (marker-verified). */
    fun knownSessionIds(): List<String> = synchronized(LOCK) {
        val dirs = workspacesRoot.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        dirs.mapNotNull { dir ->
            readJsonMap(File(dir, MARKER_FILE))?.str("sessionId")
                ?.takeIf { it.isNotBlank() && stemFor(it) == dir.name }
        }
    }

    /**
     * Delete this chat's private state and, when [deleteProjectFiles],
     * its project folder too. Refuses anything outside the two roots;
     * symlinks are unlinked, never followed.
     */
    fun deleteWorkspace(sessionId: String, deleteProjectFiles: Boolean = true): Boolean =
        synchronized(LOCK) {
            val meta = metaDir(sessionId)
            val project = projectDir(sessionId)
            assertContained(workspacesRoot, meta)
            assertContained(projectsRoot, project)
            var ok = true
            if (meta.exists()) ok = deleteTreeNoFollow(meta) && ok
            if (deleteProjectFiles && project.exists()) {
                ok = deleteTreeNoFollow(project) && ok
            }
            if (activeSessionIdLocked() == sessionId) {
                runCatching { File(workspacesRoot, ACTIVE_FILE).delete() }
            }
            ok
        }

    // ---------------------------------------------------------- active chat

    /** Persist which chat was open, so relaunch reopens the same one. */
    fun saveActiveSessionId(sessionId: String) = synchronized(LOCK) {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        writeJsonAtomic(
            File(workspacesRoot, ACTIVE_FILE),
            linkedMapOf<String, Any?>(
                "sessionId" to sessionId,
                "updatedAtMs" to System.currentTimeMillis(),
            ),
        )
    }

    fun activeSessionId(): String? = synchronized(LOCK) { activeSessionIdLocked() }

    private fun activeSessionIdLocked(): String? =
        readJsonMap(File(workspacesRoot, ACTIVE_FILE))?.str("sessionId")
            ?.takeIf { it.isNotBlank() }

    // --------------------------------------------------------------- UI state

    fun uiState(sessionId: String): ChatUiState = synchronized(LOCK) {
        readStateLocked(sessionId).ui
    }

    fun saveUiState(sessionId: String, ui: ChatUiState): ChatUiState =
        synchronized(LOCK) {
            val cleaned = cleanUi(ui).copy(updatedAtMs = System.currentTimeMillis())
            writeStateLocked(sessionId, readStateLocked(sessionId).copy(ui = cleaned))
            cleaned
        }

    /** Patch only the given fields (draft autosave, scroll save, …). */
    fun patchUiState(
        sessionId: String,
        draft: String? = null,
        mode: AgentMode? = null,
        scrollIndex: Int? = null,
        scrollOffsetPx: Int? = null,
        previewFile: String? = null,
        selectedTab: String? = null,
        previewDevice: String? = null,
    ): ChatUiState = synchronized(LOCK) {
        val current = readStateLocked(sessionId)
        val ui = cleanUi(
            current.ui.copy(
                draft = draft ?: current.ui.draft,
                mode = mode ?: current.ui.mode,
                scrollIndex = scrollIndex ?: current.ui.scrollIndex,
                scrollOffsetPx = scrollOffsetPx ?: current.ui.scrollOffsetPx,
                previewFile = previewFile ?: current.ui.previewFile,
                selectedTab = selectedTab ?: current.ui.selectedTab,
                previewDevice = previewDevice ?: current.ui.previewDevice,
            ),
        ).copy(updatedAtMs = System.currentTimeMillis())
        writeStateLocked(sessionId, current.copy(ui = ui))
        ui
    }

    private fun cleanUi(ui: ChatUiState): ChatUiState = ui.copy(
        draft = ui.draft.take(MAX_DRAFT_CHARS),
        scrollIndex = ui.scrollIndex.coerceAtLeast(-1),
        scrollOffsetPx = ui.scrollOffsetPx.coerceAtLeast(0),
        previewFile = cleanPreviewFile(ui.previewFile),
        selectedTab = ui.selectedTab.trim().take(32).ifBlank { "chat" },
        previewDevice = if (ui.previewDevice == "desktop") "desktop" else "mobile",
    )

    /**
     * Preview entry must stay a project-relative path inside THIS
     * chat's project: absolute / `..` / drive paths fall back to
     * index.html rather than pointing the WebView at another chat.
     */
    private fun cleanPreviewFile(raw: String): String {
        val cleaned = raw.trim().replace('\\', '/').trimStart('/')
        val segments = cleaned.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty() || segments.any { it == ".." } ||
            cleaned.contains('\u0000') || Regex("^[A-Za-z]:").containsMatchIn(cleaned)
        ) {
            return "index.html"
        }
        return segments.joinToString("/")
    }

    // ------------------------------------------------- checkpoint / turn state

    fun turnState(sessionId: String): WorkspaceTurnState = synchronized(LOCK) {
        readStateLocked(sessionId).turnState
    }

    fun checkpoint(sessionId: String): TurnCheckpoint? = synchronized(LOCK) {
        readStateLocked(sessionId).checkpoint
    }

    /**
     * Persist this chat's turn checkpoint (call every round, like the
     * old global prefs checkpoint — but per chat, so two chats can
     * never overwrite each other's resume point).
     */
    fun saveCheckpoint(checkpoint: TurnCheckpoint) = synchronized(LOCK) {
        require(checkpoint.sessionId.isNotBlank()) { "checkpoint.sessionId blank" }
        val current = readStateLocked(checkpoint.sessionId)
        writeStateLocked(
            checkpoint.sessionId,
            current.copy(
                turnState = WorkspaceTurnState.fromWire(checkpoint.state),
                checkpoint = checkpoint.copy(
                    partialTextTail = checkpoint.partialTextTail
                        .takeLast(MAX_PARTIAL_TAIL_CHARS),
                ),
            ),
        )
    }

    fun markTurnRunning(sessionId: String, turnId: String) =
        saveCheckpoint(
            TurnCheckpoint(
                sessionId = sessionId, turnId = turnId, round = 0,
                state = WorkspaceTurnState.RUNNING.wire,
                updatedAtMs = System.currentTimeMillis(), partialTextTail = "",
            ),
        )

    /** Clean finish: checkpoint cleared, turn idle. */
    fun markTurnFinished(sessionId: String) = synchronized(LOCK) {
        val current = readStateLocked(sessionId)
        writeStateLocked(
            sessionId,
            current.copy(turnState = WorkspaceTurnState.IDLE, checkpoint = null),
        )
    }

    fun clearCheckpoint(sessionId: String) = markTurnFinished(sessionId)

    /**
     * One-time import of the old single global checkpoint (AgentEngine
     * prefs). Imported only into its own chat and only when that chat
     * has no newer checkpoint; a `running` import lands as
     * `interrupted`, because by definition that process is gone.
     * Returns true when imported — the caller then clears the prefs.
     */
    fun importLegacyCheckpoint(legacy: TurnCheckpoint): Boolean = synchronized(LOCK) {
        if (legacy.sessionId.isBlank()) return false
        ensureWorkspace(legacy.sessionId)
        val current = readStateLocked(legacy.sessionId)
        val existing = current.checkpoint
        if (existing != null && existing.updatedAtMs >= legacy.updatedAtMs) {
            return false
        }
        val state = if (legacy.state == WorkspaceTurnState.RUNNING.wire) {
            WorkspaceTurnState.INTERRUPTED
        } else {
            WorkspaceTurnState.fromWire(legacy.state)
        }
        writeStateLocked(
            legacy.sessionId,
            current.copy(
                turnState = state,
                checkpoint = legacy.copy(state = state.wire),
            ),
        )
        true
    }

    // ------------------------------------------------------------ activity

    fun activity(sessionId: String): List<WorkspaceActivityEntry> =
        synchronized(LOCK) { readActivityLocked(sessionId) }

    /** Replace the whole feed snapshot for this chat (live updates). */
    fun saveActivity(sessionId: String, entries: List<WorkspaceActivityEntry>) =
        synchronized(LOCK) { writeActivityLocked(sessionId, entries) }

    /** Upsert one row by id (tool-step / slice progress). */
    fun upsertActivity(entry: WorkspaceActivityEntry) = synchronized(LOCK) {
        require(entry.sessionId.isNotBlank()) { "entry.sessionId blank" }
        val entries = readActivityLocked(entry.sessionId).toMutableList()
        val index = entries.indexOfFirst { it.id == entry.id }
        if (index >= 0) entries[index] = entry else entries.add(entry)
        writeActivityLocked(entry.sessionId, entries)
    }

    fun clearActivity(sessionId: String) = synchronized(LOCK) {
        writeActivityLocked(sessionId, emptyList())
    }

    private fun readActivityLocked(sessionId: String): List<WorkspaceActivityEntry> {
        val root = readJsonList(File(metaDir(sessionId), ACTIVITY_FILE)) ?: return emptyList()
        // Isolation belt-and-braces: a row stamped for another chat is
        // never surfaced in this one, however it got into the file.
        return root.mapNotNull { m ->
            val owner = m.str("sessionId")
            if (owner.isNotBlank() && owner != sessionId) return@mapNotNull null
            WorkspaceActivityEntry(
                id = m.str("id"), sessionId = sessionId, title = m.str("title"),
                agentLabel = m.str("agentLabel"),
                status = m.str("status")
                    .ifBlank { WorkspaceActivityEntry.STATUS_QUEUED },
                detail = m.str("detail"), error = m["error"] as? String,
                startedAtMs = m.longOrNull("startedAtMs"),
                finishedAtMs = m.longOrNull("finishedAtMs"),
            )
        }
    }

    private fun writeActivityLocked(
        sessionId: String,
        entries: List<WorkspaceActivityEntry>,
    ) {
        ensureWorkspace(sessionId)
        val own = entries.filter { it.sessionId == sessionId || it.sessionId.isBlank() }
            .map { it.copy(sessionId = sessionId, detail = it.detail.take(MAX_DETAIL_CHARS)) }
            .takeLast(MAX_ACTIVITY_ENTRIES)
        writeJsonAtomic(
            File(metaDir(sessionId), ACTIVITY_FILE),
            own.map { e ->
                linkedMapOf<String, Any?>(
                    "id" to e.id, "sessionId" to e.sessionId, "title" to e.title,
                    "agentLabel" to e.agentLabel, "status" to e.status,
                    "detail" to e.detail, "error" to e.error,
                    "startedAtMs" to e.startedAtMs, "finishedAtMs" to e.finishedAtMs,
                )
            },
        )
    }

    // ----------------------------------------------------------- subagents

    fun subagents(sessionId: String): List<WorkspaceSubagent> =
        synchronized(LOCK) { readSubagentsLocked(sessionId) }

    /** Replace this chat's slice snapshot (collect from the engine). */
    fun saveSubagents(sessionId: String, slices: List<WorkspaceSubagent>) =
        synchronized(LOCK) { writeSubagentsLocked(sessionId, slices) }

    fun clearSubagents(sessionId: String) = synchronized(LOCK) {
        writeSubagentsLocked(sessionId, emptyList())
    }

    private fun readSubagentsLocked(sessionId: String): List<WorkspaceSubagent> {
        val root = readJsonList(File(metaDir(sessionId), SUBAGENTS_FILE))
            ?: return emptyList()
        return root.mapNotNull { m ->
            val owner = m.str("sessionId")
            if (owner.isNotBlank() && owner != sessionId) return@mapNotNull null
            WorkspaceSubagent(
                id = m.str("id"), sessionId = sessionId, role = m.str("role"),
                title = m.str("title"),
                status = m.str("status")
                    .ifBlank { WorkspaceActivityEntry.STATUS_QUEUED },
                detail = m.str("detail"), currentTool = m["currentTool"] as? String,
                filesTotal = m.int("filesTotal"), filesDone = m.int("filesDone"),
                startedAtMs = m.longOrNull("startedAtMs"),
                finishedAtMs = m.longOrNull("finishedAtMs"),
                summary = m.str("summary"), error = m["error"] as? String,
                stagingRunId = m.str("stagingRunId"),
            )
        }
    }

    private fun writeSubagentsLocked(sessionId: String, slices: List<WorkspaceSubagent>) {
        ensureWorkspace(sessionId)
        val own = slices.filter { it.sessionId == sessionId || it.sessionId.isBlank() }
            .map {
                it.copy(
                    sessionId = sessionId,
                    detail = it.detail.take(MAX_DETAIL_CHARS),
                    summary = it.summary.take(MAX_DETAIL_CHARS),
                )
            }
            .takeLast(MAX_SUBAGENT_ENTRIES)
        writeJsonAtomic(
            File(metaDir(sessionId), SUBAGENTS_FILE),
            own.map { s ->
                linkedMapOf<String, Any?>(
                    "id" to s.id, "sessionId" to s.sessionId, "role" to s.role,
                    "title" to s.title, "status" to s.status, "detail" to s.detail,
                    "currentTool" to s.currentTool, "filesTotal" to s.filesTotal,
                    "filesDone" to s.filesDone, "startedAtMs" to s.startedAtMs,
                    "finishedAtMs" to s.finishedAtMs, "summary" to s.summary,
                    "error" to s.error, "stagingRunId" to s.stagingRunId,
                )
            },
        )
    }

    // ---------------------------------------------------------- memory notes

    fun memoryNotes(sessionId: String): List<WorkspaceMemoryNote> =
        synchronized(LOCK) { readNotesLocked(sessionId) }

    fun addMemoryNote(
        sessionId: String,
        text: String,
        source: String = "user",
        pinned: Boolean = false,
    ): WorkspaceMemoryNote = synchronized(LOCK) {
        require(text.isNotBlank()) { "memory note text blank" }
        val now = System.currentTimeMillis()
        val note = WorkspaceMemoryNote(
            id = "note-" + UUID.randomUUID().toString(),
            sessionId = sessionId,
            text = text.trim().take(MAX_NOTE_CHARS),
            source = source.take(32),
            pinned = pinned,
            createdAtMs = now, updatedAtMs = now,
        )
        writeNotesLocked(sessionId, readNotesLocked(sessionId) + note)
        note
    }

    fun deleteMemoryNote(sessionId: String, noteId: String): Boolean =
        synchronized(LOCK) {
            val notes = readNotesLocked(sessionId)
            val kept = notes.filterNot { it.id == noteId }
            if (kept.size == notes.size) {
                false
            } else {
                writeNotesLocked(sessionId, kept)
                true
            }
        }

    /**
     * This chat's memory context block for the system prompt: pinned
     * notes first, then newest, capped at [maxChars]. Empty string
     * when the chat has no notes (inject nothing).
     */
    fun memoryContext(sessionId: String, maxChars: Int = MAX_MEMORY_CONTEXT_CHARS): String {
        val notes = memoryNotes(sessionId)
        if (notes.isEmpty()) return ""
        val ordered = notes.sortedWith(
            compareByDescending<WorkspaceMemoryNote> { it.pinned }
                .thenByDescending { it.updatedAtMs },
        )
        val sb = StringBuilder("Memory notes for this chat only:\n")
        for (note in ordered) {
            val line = "- ${note.text}\n"
            if (sb.length + line.length > maxChars) break
            sb.append(line)
        }
        return sb.toString().trimEnd()
    }

    private fun readNotesLocked(sessionId: String): List<WorkspaceMemoryNote> {
        val root = readJsonList(File(metaDir(sessionId), MEMORY_FILE)) ?: return emptyList()
        return root.mapNotNull { m ->
            val owner = m.str("sessionId")
            if (owner.isNotBlank() && owner != sessionId) return@mapNotNull null
            val text = m.str("text")
            if (text.isBlank()) return@mapNotNull null
            WorkspaceMemoryNote(
                id = m.str("id").ifBlank { "note-" + UUID.randomUUID().toString() },
                sessionId = sessionId, text = text,
                source = m.str("source").ifBlank { "user" },
                pinned = m["pinned"] as? Boolean ?: false,
                createdAtMs = m.long("createdAtMs"),
                updatedAtMs = m.long("updatedAtMs"),
            )
        }
    }

    private fun writeNotesLocked(sessionId: String, notes: List<WorkspaceMemoryNote>) {
        ensureWorkspace(sessionId)
        val own = notes.filter { it.sessionId == sessionId || it.sessionId.isBlank() }
            .map { it.copy(sessionId = sessionId, text = it.text.take(MAX_NOTE_CHARS)) }
            .takeLast(MAX_MEMORY_NOTES)
        writeJsonAtomic(
            File(metaDir(sessionId), MEMORY_FILE),
            own.map { n ->
                linkedMapOf<String, Any?>(
                    "id" to n.id, "sessionId" to n.sessionId, "text" to n.text,
                    "source" to n.source, "pinned" to n.pinned,
                    "createdAtMs" to n.createdAtMs, "updatedAtMs" to n.updatedAtMs,
                )
            },
        )
    }

    // ------------------------------------------------------------- snapshot

    /** Project file manifest (path/size/SHA-256) for sync diffing. */
    fun fileManifest(sessionId: String): List<WorkspaceFileEntry> = synchronized(LOCK) {
        val project = projectDir(sessionId)
        if (!project.isDirectory) return emptyList()
        val out = ArrayList<WorkspaceFileEntry>()
        project.walkTopDown()
            .onEnter { dir ->
                dir == project ||
                    (dir.name !in ProjectFiles.SKIPPED_DIRS &&
                        !Files.isSymbolicLink(dir.toPath()))
            }
            .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
            .sortedBy { it.path }
            .forEach { file ->
                if (out.size >= MAX_MANIFEST_FILES) return@forEach
                val rel = file.path.removePrefix(project.path)
                    .trimStart(File.separatorChar)
                    .replace(File.separatorChar, '/')
                if (ProjectFiles.isSecretPath(rel)) return@forEach
                out.add(
                    WorkspaceFileEntry(
                        path = rel,
                        sizeBytes = file.length(),
                        sha256 = runCatching { sha256Hex(file) }.getOrDefault(""),
                        modifiedAtMs = file.lastModified(),
                    ),
                )
            }
        out
    }

    /** Full serialisable snapshot of this chat (Firestore sync unit). */
    fun snapshot(
        sessionId: String,
        includeFileManifest: Boolean = true,
    ): ChatWorkspaceSnapshot = synchronized(LOCK) {
        val state = readStateLocked(sessionId)
        ChatWorkspaceSnapshot(
            sessionId = sessionId,
            updatedAtMs = System.currentTimeMillis(),
            ui = state.ui,
            turnState = state.turnState,
            checkpoint = state.checkpoint,
            activity = readActivityLocked(sessionId),
            subagents = readSubagentsLocked(sessionId),
            memoryNotes = readNotesLocked(sessionId),
            files = if (includeFileManifest) fileManifest(sessionId) else emptyList(),
        )
    }

    /**
     * Restore a snapshot into ITS OWN chat. A snapshot stamped for a
     * different session is refused outright. A restored turn is never
     * live, so `running` rows land as `interrupted`. Project file
     * contents are not touched here (manifest only); sync writes them
     * via [restoreProjectFile]. Returns the normalised snapshot stored.
     */
    fun applySnapshot(snapshot: ChatWorkspaceSnapshot): ChatWorkspaceSnapshot =
        synchronized(LOCK) {
            require(snapshot.sessionId.isNotBlank()) { "snapshot.sessionId blank" }
            ensureWorkspace(snapshot.sessionId)
            val turnState = if (snapshot.turnState == WorkspaceTurnState.RUNNING) {
                WorkspaceTurnState.INTERRUPTED
            } else {
                snapshot.turnState
            }
            val rawCheckpoint = snapshot.checkpoint
                ?.takeIf { it.sessionId == snapshot.sessionId }
            val checkpoint = rawCheckpoint?.copy(
                state = if (rawCheckpoint.state == WorkspaceTurnState.RUNNING.wire) {
                    WorkspaceTurnState.INTERRUPTED.wire
                } else {
                    rawCheckpoint.state
                },
            )
            writeStateLocked(
                snapshot.sessionId,
                StoredState(
                    ui = cleanUi(snapshot.ui),
                    turnState = turnState,
                    checkpoint = checkpoint,
                ),
            )
            writeActivityLocked(
                snapshot.sessionId,
                snapshot.activity.map { it.copy(status = staleStatus(it.status)) },
            )
            writeSubagentsLocked(
                snapshot.sessionId,
                snapshot.subagents.map { it.copy(status = staleStatus(it.status)) },
            )
            writeNotesLocked(snapshot.sessionId, snapshot.memoryNotes)
            snapshot(snapshot.sessionId, includeFileManifest = false)
                .copy(files = snapshot.files)
        }

    private fun staleStatus(status: String): String = when (status) {
        WorkspaceActivityEntry.STATUS_RUNNING, WorkspaceActivityEntry.STATUS_QUEUED,
        "MERGING", "DEFERRED",
        -> WorkspaceActivityEntry.STATUS_INTERRUPTED
        else -> status
    }

    /**
     * Write one project file during sync restore, through the same
     * [ProjectFiles] traversal guard the agent's tools use — a synced
     * path can never escape this chat's project folder.
     */
    fun restoreProjectFile(sessionId: String, relativePath: String, content: String) {
        ensureWorkspace(sessionId).files.write(relativePath, content)
    }

    // -------------------------------------------------------- launch restore

    /**
     * Call once per process, before starting any turn. Rewrites state
     * left `running` by a dead process to `interrupted` (checkpoint,
     * activity, subagents) and resets stale `Session.isRunning`, so
     * relaunch restores every chat truthfully and can offer resume.
     *
     * [liveSessionIds] = chats whose turn is genuinely running in THIS
     * process (e.g. a foreground service that survived UI recreation);
     * those are left untouched. On a cold start it is empty.
     */
    fun restoreOnLaunch(
        sessions: SessionStore? = null,
        liveSessionIds: Set<String> = emptySet(),
    ): LaunchRestore = synchronized(LOCK) {
        val interrupted = ArrayList<InterruptedTurn>()
        val reset = ArrayList<String>()
        val known = knownSessionIds()
        for (sessionId in known) {
            if (sessionId in liveSessionIds) continue
            val state = readStateLocked(sessionId)
            var changed = false
            var checkpoint = state.checkpoint
            var turnState = state.turnState
            if (turnState == WorkspaceTurnState.RUNNING ||
                checkpoint?.state == WorkspaceTurnState.RUNNING.wire
            ) {
                turnState = WorkspaceTurnState.INTERRUPTED
                checkpoint = checkpoint?.copy(
                    state = WorkspaceTurnState.INTERRUPTED.wire,
                )
                interrupted.add(InterruptedTurn(sessionId, checkpoint))
                changed = true
            }
            if (changed) {
                writeStateLocked(
                    sessionId,
                    state.copy(turnState = turnState, checkpoint = checkpoint),
                )
            }
            val activity = readActivityLocked(sessionId)
            if (activity.any { !it.isTerminal }) {
                writeActivityLocked(
                    sessionId,
                    activity.map {
                        if (it.isTerminal) it else it.copy(
                            status = WorkspaceActivityEntry.STATUS_INTERRUPTED,
                            finishedAtMs = it.finishedAtMs
                                ?: System.currentTimeMillis(),
                        )
                    },
                )
            }
            val slices = readSubagentsLocked(sessionId)
            if (slices.any { !it.isTerminal }) {
                writeSubagentsLocked(
                    sessionId,
                    slices.map {
                        if (it.isTerminal) it else it.copy(
                            status = WorkspaceActivityEntry.STATUS_INTERRUPTED,
                            finishedAtMs = it.finishedAtMs
                                ?: System.currentTimeMillis(),
                        )
                    },
                )
            }
        }
        if (sessions != null) {
            for (session in sessions.listSessions()) {
                if (session.isRunning && session.id !in liveSessionIds) {
                    sessions.setRunning(session.id, false)
                    reset.add(session.id)
                    if (interrupted.none { it.sessionId == session.id }) {
                        interrupted.add(
                            InterruptedTurn(session.id, checkpoint(session.id)),
                        )
                    }
                }
            }
        }
        LaunchRestore(activeSessionIdLocked(), interrupted, reset)
    }

    // ------------------------------------------------------------- migration

    /**
     * Migrate the old single shared project (`projects/current`, the
     * preview/files default before per-chat workspaces) into
     * [targetSessionId] — call once, for the chat that was active
     * before the upgrade (or the first chat). The legacy folder is
     * claimed by that chat in claims.json, so it can never be copied
     * into a second chat; the original is left in place (never delete
     * user files during migration) but no code path reads it again.
     * Refuses when the target project already has files.
     */
    fun migrateLegacySharedProject(targetSessionId: String): MigrationOutcome =
        synchronized(LOCK) {
            ensureWorkspace(targetSessionId)
            val legacy = File(projectsRoot, LEGACY_SHARED_PROJECT).canonicalFile
            val target = projectDir(targetSessionId)
            if (legacy.path == target.path || !hasFiles(legacy)) {
                return MigrationOutcome(MigrationResult.NO_LEGACY_FILES)
            }
            val claims = readClaimsLocked()
            val claimedBy = claims[LEGACY_SHARED_PROJECT]
            if (claimedBy != null && claimedBy != targetSessionId) {
                return MigrationOutcome(
                    MigrationResult.ALREADY_CLAIMED, claimedBySessionId = claimedBy,
                )
            }
            if (claimedBy == targetSessionId) {
                return MigrationOutcome(
                    MigrationResult.ALREADY_CLAIMED, claimedBySessionId = claimedBy,
                )
            }
            if (hasFiles(target)) {
                return MigrationOutcome(MigrationResult.TARGET_NOT_EMPTY)
            }
            val (files, bytes) = copyTreeLocked(legacy, target)
            writeClaimsLocked(claims + (LEGACY_SHARED_PROJECT to targetSessionId))
            MigrationOutcome(MigrationResult.MIGRATED, files, bytes, targetSessionId)
        }

    /** Copy a pre-workspace sanitised project folder in, once, claimed. */
    private fun adoptLegacyProjectLocked(sessionId: String, target: File) {
        val legacyName = legacyProjectName(sessionId)
        val legacy = File(projectsRoot, legacyName).canonicalFile
        if (legacy.path == target.path || !hasFiles(legacy) || hasFiles(target)) return
        val claims = readClaimsLocked()
        val claimedBy = claims[legacyName]
        if (claimedBy != null && claimedBy != sessionId) return
        copyTreeLocked(legacy, target)
        writeClaimsLocked(claims + (legacyName to sessionId))
    }

    /** The old ProjectFiles.forProject sanitisation, for adoption only. */
    private fun legacyProjectName(sessionId: String): String =
        sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_').ifEmpty { "default" }

    private fun readClaimsLocked(): Map<String, String> {
        val map = readJsonMap(File(workspacesRoot, CLAIMS_FILE)) ?: return emptyMap()
        return map.entries.mapNotNull { (k, v) ->
            (v as? String)?.takeIf { it.isNotBlank() }?.let { k to it }
        }.toMap()
    }

    private fun writeClaimsLocked(claims: Map<String, String>) {
        writeJsonAtomic(File(workspacesRoot, CLAIMS_FILE), claims)
    }

    private fun hasFiles(dir: File): Boolean =
        dir.isDirectory && dir.walkTopDown()
            .any { it.isFile && !Files.isSymbolicLink(it.toPath()) }

    /**
     * Copy a tree without following symlinks, skipping VCS/build dirs,
     * capped so a pathological legacy folder cannot fill the phone.
     * Existing target files are never overwritten.
     */
    private fun copyTreeLocked(source: File, target: File): Pair<Int, Long> {
        var files = 0
        var bytes = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(source)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.isDirectory) {
                    if (child.name !in ProjectFiles.SKIPPED_DIRS) stack.addLast(child)
                    continue
                }
                if (!child.isFile) continue
                if (files >= MAX_MIGRATION_FILES ||
                    bytes + child.length() > MAX_MIGRATION_BYTES
                ) {
                    continue
                }
                val rel = child.path.removePrefix(source.path)
                    .trimStart(File.separatorChar)
                val dest = File(target, rel)
                if (dest.exists()) continue
                dest.parentFile?.mkdirs()
                val tmp = File(dest.parentFile, ".${dest.name}.tmp-${System.nanoTime()}")
                try {
                    child.inputStream().use { input ->
                        FileOutputStream(tmp).use { output ->
                            input.copyTo(output)
                            output.channel.force(true)
                        }
                    }
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = false)
                        tmp.delete()
                    }
                    files++
                    bytes += child.length()
                } catch (e: IOException) {
                    tmp.delete()
                }
            }
        }
        return files to bytes
    }

    // ------------------------------------------------------------ state file

    private data class StoredState(
        val ui: ChatUiState = ChatUiState(),
        val turnState: WorkspaceTurnState = WorkspaceTurnState.IDLE,
        val checkpoint: TurnCheckpoint? = null,
    )

    private fun readStateLocked(sessionId: String): StoredState {
        val m = readJsonMap(File(metaDir(sessionId), STATE_FILE))
            ?: return StoredState()
        val uiMap = m.obj("ui")
        val cpMap = m.obj("checkpoint")
        return StoredState(
            ui = cleanUi(
                ChatUiState(
                    draft = uiMap?.str("draft") ?: "",
                    mode = enumOr(uiMap?.str("mode") ?: "", AgentMode.CODER),
                    scrollIndex = uiMap?.int("scrollIndex", -1) ?: -1,
                    scrollOffsetPx = uiMap?.int("scrollOffsetPx") ?: 0,
                    previewFile = uiMap?.str("previewFile") ?: "index.html",
                    selectedTab = uiMap?.str("selectedTab") ?: "chat",
                    previewDevice = uiMap?.str("previewDevice") ?: "mobile",
                    updatedAtMs = uiMap?.long("updatedAtMs") ?: 0L,
                ),
            ),
            turnState = WorkspaceTurnState.fromWire(m["turnState"] as? String),
            checkpoint = cpMap?.let {
                val owner = it.str("sessionId")
                if (owner.isNotBlank() && owner != sessionId) {
                    null // another chat's checkpoint never surfaces here
                } else {
                    TurnCheckpoint(
                        sessionId = sessionId,
                        turnId = it.str("turnId"),
                        round = it.int("round"),
                        state = it.str("state").ifBlank { "interrupted" },
                        updatedAtMs = it.long("updatedAtMs"),
                        partialTextTail = it.str("partialTextTail"),
                    )
                }
            },
        )
    }

    private fun writeStateLocked(sessionId: String, state: StoredState) {
        ensureWorkspace(sessionId)
        writeJsonAtomic(
            File(metaDir(sessionId), STATE_FILE),
            linkedMapOf<String, Any?>(
                "schemaVersion" to ChatWorkspaceSnapshot.SCHEMA_VERSION,
                "sessionId" to sessionId,
                "updatedAtMs" to System.currentTimeMillis(),
                "ui" to linkedMapOf<String, Any?>(
                    "draft" to state.ui.draft,
                    "mode" to state.ui.mode.name,
                    "scrollIndex" to state.ui.scrollIndex,
                    "scrollOffsetPx" to state.ui.scrollOffsetPx,
                    "previewFile" to state.ui.previewFile,
                    "selectedTab" to state.ui.selectedTab,
                    "previewDevice" to state.ui.previewDevice,
                    "updatedAtMs" to state.ui.updatedAtMs,
                ),
                "turnState" to state.turnState.wire,
                "checkpoint" to state.checkpoint?.let {
                    linkedMapOf<String, Any?>(
                        "sessionId" to sessionId,
                        "turnId" to it.turnId,
                        "round" to it.round,
                        "state" to it.state,
                        "updatedAtMs" to it.updatedAtMs,
                        "partialTextTail" to it.partialTextTail,
                    )
                },
            ),
        )
    }

    // ------------------------------------------------------------------- IO

    private fun readJsonMap(file: File): Map<String, Any?>? {
        if (!file.isFile) return null
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            return null
        }
        if (text.isBlank()) return emptyMap()
        val parsed = Json.parseObjectOrNull(text)
        if (parsed == null) quarantine(file)
        return parsed
    }

    private fun readJsonList(file: File): List<Map<String, Any?>>? {
        if (!file.isFile) return null
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            return null
        }
        if (text.isBlank()) return emptyList()
        val array = Json.parseOrNull(text)?.asArray()
        if (array == null) {
            quarantine(file)
            return null
        }
        @Suppress("UNCHECKED_CAST")
        return array.items.mapNotNull { it.toPlain() as? Map<String, Any?> }
    }

    /** Corrupt state is moved aside, never silently deleted, never fatal. */
    private fun quarantine(file: File) {
        runCatching {
            file.renameTo(
                File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}"),
            )
        }
    }

    /**
     * Atomic + durable write: temp file in the same folder, fsync,
     * rename over the target, fsync the folder. A crash at any point
     * leaves the old or the new contents — never a torn file — which
     * is what makes state survive app kill and phone restart.
     */
    private fun writeJsonAtomic(file: File, value: Any?) {
        val parent = file.parentFile ?: throw IOException("No parent for $file")
        if (!parent.exists()) parent.mkdirs()
        val bytes = Json.stringify(value).toByteArray(Charsets.UTF_8)
        val tmp = File(parent, ".${file.name}.tmp-${System.nanoTime()}")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.channel.force(true)
            }
            if (!tmp.renameTo(file)) {
                // Filesystems that refuse rename-over: copy + fsync.
                FileOutputStream(file).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.channel.force(true)
                }
                tmp.delete()
            }
            fsyncDir(parent)
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
    }

    private fun fsyncDir(dir: File) {
        runCatching {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use {
                it.force(true)
            }
        }
    }

    private fun assertContained(root: File, candidate: File) {
        val rootPath = root.canonicalFile.path
        val path = candidate.canonicalFile.path
        check(path.startsWith(rootPath + File.separator)) {
            "Workspace path escapes its root: $path"
        }
    }

    private fun deleteTreeNoFollow(file: File): Boolean {
        if (Files.isSymbolicLink(file.toPath()) || !file.isDirectory) {
            return file.delete()
        }
        var ok = true
        file.listFiles()?.forEach { child ->
            if (!deleteTreeNoFollow(child)) ok = false
        }
        return file.delete() && ok
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val MARKER_FILE = "workspace.json"
        private const val STATE_FILE = "state.json"
        private const val ACTIVITY_FILE = "activity.json"
        private const val SUBAGENTS_FILE = "subagents.json"
        private const val MEMORY_FILE = "memory-notes.json"
        private const val ACTIVE_FILE = "active.json"
        private const val CLAIMS_FILE = "claims.json"
        private const val LEGACY_SHARED_PROJECT = "current"

        const val MAX_DRAFT_CHARS = 50_000
        const val MAX_DETAIL_CHARS = 4_000
        const val MAX_NOTE_CHARS = 2_000
        const val MAX_PARTIAL_TAIL_CHARS = 2_000
        const val MAX_ACTIVITY_ENTRIES = 200
        const val MAX_SUBAGENT_ENTRIES = 100
        const val MAX_MEMORY_NOTES = 200
        const val MAX_MEMORY_CONTEXT_CHARS = 4_000
        const val MAX_MANIFEST_FILES = 2_000
        const val MAX_MIGRATION_FILES = 2_000
        const val MAX_MIGRATION_BYTES = 100L * 1024 * 1024

        /** One lock for every instance in the process (UI/engine/service). */
        private val LOCK = Any()

        /**
         * Folder name for a session id: verbatim when safe (UUID and
         * `local-<uuid>` ids are), else prefix + SHA-256 suffix so two
         * distinct ids can never collide. `current` is reserved for
         * the legacy shared project and is always hashed.
         */
        fun stemFor(sessionId: String): String {
            require(sessionId.isNotBlank()) { "sessionId must not be blank" }
            val safe = sessionId.replace(Regex("[^A-Za-z0-9_-]"), "_")
            if (safe == sessionId && safe.length in 1..80 &&
                safe != LEGACY_SHARED_PROJECT
            ) {
                return safe
            }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(sessionId.toByteArray(Charsets.UTF_8))
            val prefix = safe.trim('_').take(24).ifEmpty { "chat" }
            return prefix + "-" + digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}

// ------------------------------------------------------------------ handle

/**
 * One chat's workspace: its folders plus convenience delegates to the
 * store, so call sites read `workspace.files`, `workspace.uiState()`,
 * `workspace.saveCheckpoint(...)` without repeating the session id.
 * Obtain via [ChatWorkspaceStore.ensureWorkspace].
 */
class ChatWorkspace internal constructor(
    private val store: ChatWorkspaceStore,
    val sessionId: String,
    /** Project files = preview root for this chat only. */
    val projectDir: File,
    /** Private per-chat state folder (never inside the project). */
    val metaDir: File,
) {
    /** Guarded file access rooted at this chat's project only. */
    val files: ProjectFiles by lazy { ProjectFiles(projectDir) }

    /** Preview root (same folder the agent writes; per chat). */
    val previewDir: File get() = projectDir

    /** Absolute preview entry file, honouring the saved preview file. */
    fun previewEntryFile(): File =
        File(projectDir, store.uiState(sessionId).previewFile)

    /**
     * Delegate staging for one run of THIS chat:
     * `chat-workspaces/<stem>/staging/<runId>/`. The run id is stemmed
     * the same way as a session id, so it can never become a path.
     */
    fun stagingDir(runId: String): File =
        File(metaDir, "staging/${ChatWorkspaceStore.stemFor(runId)}")
            .apply { mkdirs() }

    fun uiState(): ChatUiState = store.uiState(sessionId)
    fun saveUiState(ui: ChatUiState): ChatUiState = store.saveUiState(sessionId, ui)
    fun patchUiState(
        draft: String? = null,
        mode: AgentMode? = null,
        scrollIndex: Int? = null,
        scrollOffsetPx: Int? = null,
        previewFile: String? = null,
        selectedTab: String? = null,
        previewDevice: String? = null,
    ): ChatUiState = store.patchUiState(
        sessionId, draft, mode, scrollIndex, scrollOffsetPx,
        previewFile, selectedTab, previewDevice,
    )

    fun checkpoint(): TurnCheckpoint? = store.checkpoint(sessionId)
    fun saveCheckpoint(checkpoint: TurnCheckpoint) {
        require(checkpoint.sessionId == sessionId) {
            "Checkpoint belongs to another chat; refusing to store it here."
        }
        store.saveCheckpoint(checkpoint)
    }
    fun markTurnRunning(turnId: String) = store.markTurnRunning(sessionId, turnId)
    fun markTurnFinished() = store.markTurnFinished(sessionId)

    fun activity(): List<WorkspaceActivityEntry> = store.activity(sessionId)
    fun saveActivity(entries: List<WorkspaceActivityEntry>) =
        store.saveActivity(sessionId, entries)
    fun upsertActivity(entry: WorkspaceActivityEntry) {
        require(entry.sessionId == sessionId || entry.sessionId.isBlank()) {
            "Activity entry belongs to another chat."
        }
        store.upsertActivity(entry.copy(sessionId = sessionId))
    }

    fun subagents(): List<WorkspaceSubagent> = store.subagents(sessionId)
    fun saveSubagents(slices: List<WorkspaceSubagent>) =
        store.saveSubagents(sessionId, slices)

    fun memoryNotes(): List<WorkspaceMemoryNote> = store.memoryNotes(sessionId)
    fun addMemoryNote(
        text: String,
        source: String = "user",
        pinned: Boolean = false,
    ): WorkspaceMemoryNote = store.addMemoryNote(sessionId, text, source, pinned)
    fun memoryContext(maxChars: Int = ChatWorkspaceStore.MAX_MEMORY_CONTEXT_CHARS): String =
        store.memoryContext(sessionId, maxChars)

    fun snapshot(includeFileManifest: Boolean = true): ChatWorkspaceSnapshot =
        store.snapshot(sessionId, includeFileManifest)
}
