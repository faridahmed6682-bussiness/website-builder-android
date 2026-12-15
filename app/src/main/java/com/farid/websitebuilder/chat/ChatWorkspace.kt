package com.farid.websitebuilder.chat

import android.content.Context
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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
    /** True when [draft] was cut at the storage cap (UI must say so). */
    val draftTruncated: Boolean = false,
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
    /** Delegate batch identity (SliceState.batchId); [id] is stored
     *  batch-qualified (`"<batchId>/<sliceId>"`) when this is set. */
    val batchId: String = "",
    /** Any call for this slice hit a trains-on-prompts lane; the
     *  disclosure must survive restore, so it is persisted too. */
    val trainsOnPrompts: Boolean = false,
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
    /** True when [files] hit the manifest cap (pass 3 M7). */
    val filesTruncated: Boolean = false,
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "schemaVersion" to schemaVersion,
        "sessionId" to sessionId,
        "updatedAtMs" to updatedAtMs,
        "ui" to linkedMapOf<String, Any?>(
            "draft" to ui.draft,
            "draftTruncated" to ui.draftTruncated,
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
                "batchId" to s.batchId, "trainsOnPrompts" to s.trainsOnPrompts,
            )
        },
        "memoryNotes" to memoryNotes.map { n ->
            linkedMapOf<String, Any?>(
                "id" to n.id, "sessionId" to n.sessionId, "text" to n.text,
                "source" to n.source, "pinned" to n.pinned,
                "createdAtMs" to n.createdAtMs, "updatedAtMs" to n.updatedAtMs,
            )
        },
        "filesTruncated" to filesTruncated,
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
            val sessionId = (m["sessionId"] as? String)
                ?.takeIf { it.isNotBlank() && it.length <= 500 }
                ?: return null
            val uiMap = m.obj("ui")
            val cpMap = m.obj("checkpoint")
            return ChatWorkspaceSnapshot(
                schemaVersion = m.int("schemaVersion", SCHEMA_VERSION),
                sessionId = sessionId,
                updatedAtMs = clampFutureStamp(m.long("updatedAtMs")),
                ui = ChatUiState(
                    draft = (uiMap?.str("draft") ?: "")
                        .take(ChatWorkspaceStore.MAX_DRAFT_CHARS),
                    draftTruncated = uiMap?.get("draftTruncated") as? Boolean
                        ?: ((uiMap?.str("draft")?.length ?: 0) >
                            ChatWorkspaceStore.MAX_DRAFT_CHARS),
                    mode = enumOr(uiMap?.str("mode") ?: "", AgentMode.CODER),
                    scrollIndex = (uiMap?.int("scrollIndex", -1) ?: -1)
                        .coerceIn(-1, 1_000_000),
                    scrollOffsetPx = (uiMap?.int("scrollOffsetPx") ?: 0)
                        .coerceIn(0, 10_000_000),
                    previewFile = uiMap?.str("previewFile")?.ifBlank { "index.html" }
                        ?: "index.html",
                    selectedTab = uiMap?.str("selectedTab")?.ifBlank { "chat" } ?: "chat",
                    previewDevice = uiMap?.str("previewDevice")
                        ?.ifBlank { "mobile" } ?: "mobile",
                    updatedAtMs = clampFutureStamp(uiMap?.long("updatedAtMs") ?: 0L),
                ),
                turnState = WorkspaceTurnState.fromWire(m["turnState"] as? String),
                checkpoint = cpMap?.let {
                    TurnCheckpoint(
                        sessionId = it.str("sessionId").ifBlank { sessionId },
                        turnId = it.str("turnId"),
                        round = it.int("round"),
                        state = it.str("state").ifBlank { "interrupted" },
                        updatedAtMs = clampFutureStamp(it.long("updatedAtMs")),
                        partialTextTail = it.str("partialTextTail")
                            .takeLast(ChatWorkspaceStore.MAX_PARTIAL_TAIL_CHARS),
                    )
                },
                activity = m.mapList("activity")
                    .takeLast(ChatWorkspaceStore.MAX_ACTIVITY_ENTRIES)
                    .map { e ->
                    WorkspaceActivityEntry(
                        id = e.str("id").take(500)
                            .ifBlank { UUID.randomUUID().toString() },
                        sessionId = e.str("sessionId")
                            .ifBlank { sessionId },
                        title = e.str("title").take(500),
                        agentLabel = e.str("agentLabel").take(200),
                        status = e.str("status")
                            .ifBlank { WorkspaceActivityEntry.STATUS_QUEUED },
                        detail = e.str("detail")
                            .take(ChatWorkspaceStore.MAX_DETAIL_CHARS),
                        error = (e["error"] as? String)?.take(2_000),
                        startedAtMs = e.longOrNull("startedAtMs")?.let(::clampFutureStamp),
                        finishedAtMs = e.longOrNull("finishedAtMs")?.let(::clampFutureStamp),
                    )
                },
                subagents = m.mapList("subagents")
                    .takeLast(ChatWorkspaceStore.MAX_SUBAGENT_ENTRIES)
                    .map { s ->
                    WorkspaceSubagent(
                        id = s.str("id").take(500)
                            .ifBlank { UUID.randomUUID().toString() },
                        sessionId = s.str("sessionId")
                            .ifBlank { sessionId },
                        role = s.str("role").take(200),
                        title = s.str("title").take(500),
                        status = s.str("status")
                            .ifBlank { WorkspaceActivityEntry.STATUS_QUEUED },
                        detail = s.str("detail")
                            .take(ChatWorkspaceStore.MAX_DETAIL_CHARS),
                        currentTool = (s["currentTool"] as? String)?.take(200),
                        filesTotal = s.int("filesTotal"),
                        filesDone = s.int("filesDone"),
                        startedAtMs = s.longOrNull("startedAtMs")?.let(::clampFutureStamp),
                        finishedAtMs = s.longOrNull("finishedAtMs")?.let(::clampFutureStamp),
                        summary = s.str("summary")
                            .take(ChatWorkspaceStore.MAX_DETAIL_CHARS),
                        error = (s["error"] as? String)?.take(2_000),
                        stagingRunId = s.str("stagingRunId"),
                        batchId = s.str("batchId"),
                        trainsOnPrompts = s["trainsOnPrompts"] as? Boolean ?: false,
                    )
                },
                memoryNotes = capPinnedNotes(
                    m.mapList("memoryNotes"),
                    ChatWorkspaceStore.MAX_MEMORY_NOTES,
                ) { it["pinned"] as? Boolean ?: false }
                    .map { n ->
                    WorkspaceMemoryNote(
                        id = n.str("id").take(500)
                            .ifBlank { "note-" + UUID.randomUUID().toString() },
                        sessionId = n.str("sessionId")
                            .ifBlank { sessionId },
                        text = n.str("text")
                            .take(ChatWorkspaceStore.MAX_NOTE_CHARS),
                        source = n.str("source").take(32)
                            .ifBlank { "user" },
                        pinned = n["pinned"] as? Boolean ?: false,
                        createdAtMs = clampFutureStamp(n.long("createdAtMs")),
                        updatedAtMs = clampFutureStamp(n.long("updatedAtMs")),
                    )
                },
                filesTruncated = m["filesTruncated"] as? Boolean ?: false,
                files = m.mapList("files")
                    .takeLast(ChatWorkspaceStore.MAX_MANIFEST_FILES)
                    .map { f ->
                    WorkspaceFileEntry(
                        path = f.str("path").take(1_000),
                        sizeBytes = f.long("sizeBytes").coerceAtLeast(0L),
                        sha256 = f.str("sha256").take(128),
                        modifiedAtMs = clampFutureStamp(f.long("modifiedAtMs")),
                    )
                },
            )
        }
    }
}

// Plain-map readers local to this file (values may arrive from
// Json.parsePlain — Double numbers — or from Firestore — Longs).
/**
 * Count-cap notes pinned-first, original order restored: keep the
 * newest [cap] pinned notes, fill remaining room with the newest
 * unpinned. A plain takeLast(cap) silently evicted an old pinned
 * note once newer unpinned notes pushed the count past the cap
 * (the byte cap already protected pinned; the count cap did not).
 * Index-based so duplicate-equal notes keep/drop the right copy.
 */
internal fun <T> capPinnedNotes(
    notes: List<T>,
    cap: Int,
    pinned: (T) -> Boolean,
): List<T> {
    if (notes.size <= cap) return notes
    val keptPinned = notes.indices.filter { pinned(notes[it]) }
        .takeLast(cap).toSet()
    val unpinnedRoom = (cap - keptPinned.size).coerceAtLeast(0)
    val keptUnpinned = notes.indices.filter { !pinned(notes[it]) }
        .takeLast(unpinnedRoom).toSet()
    return notes.filterIndexed { index, _ ->
        index in keptPinned || index in keptUnpinned
    }
}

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

/**
 * Cloud/snapshot stamps clamp to NOW (pass 5 H5): now+skew is a
 * receding target — every read re-clamps a future doc to a fresh
 * now+10min, so it wins LWW forever and chunk stamps never match.
 * Clamping to now gives a fixed point a later local edit out-stamps.
 */
internal fun clampFutureStamp(stampMs: Long): Long {
    if (stampMs <= 0L) return 0L
    return minOf(stampMs, System.currentTimeMillis())
}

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

    /**
     * Lexical (unresolved) stem folder under [root]. Existing
     * pre-`h~` hashed folders (pass 4 H6/L1) are still found so
     * ensure/delete can migrate or remove them; new folders always
     * use the collision-proof [stemFor].
     */
    private fun stemDir(root: File, sessionId: String): File {
        val current = File(root, stemFor(sessionId))
        if (current.exists() ||
            Files.isSymbolicLink(current.toPath())
        ) {
            return current
        }
        val legacy = File(root, legacyStemFor(sessionId))
        if (legacy.name == current.name ||
            (!legacy.exists() && !Files.isSymbolicLink(legacy.toPath()))
        ) {
            return current
        }
        // Legacy stem is only this chat's when its meta marker
        // proves it (H6): a crafted safe id may own that folder,
        // in which case this chat gets its own new-stem folder and
        // the legacy folder is left untouched.
        val legacyMeta = File(workspacesRoot, legacyStemFor(sessionId))
        val owner = if (Files.isSymbolicLink(legacyMeta.toPath())) {
            null
        } else {
            readJsonMapNoQuarantine(File(legacyMeta, MARKER_FILE))
                ?.str("sessionId")
        }
        return if (owner == sessionId) legacy else current
    }

    private fun currentStemDir(root: File, sessionId: String): File =
        File(root, stemFor(sessionId))

    private fun legacyStemDir(root: File, sessionId: String): File =
        File(root, legacyStemFor(sessionId))

    /** Owner recorded inside the project folder itself (H6). */
    private fun projectMarkerOwner(project: File): String? {
        val marker = File(project, PROJECT_MARKER_FILE)
        if (!marker.isFile) return null
        return readJsonMapNoQuarantine(marker)?.str("sessionId")
            ?: FOREIGN_OWNER
    }

    private fun writeProjectMarkerLocked(sessionId: String, project: File) {
        writeJsonAtomic(
            File(project, PROJECT_MARKER_FILE),
            linkedMapOf<String, Any?>(
                "sessionId" to sessionId,
                "stem" to stemFor(sessionId),
            ),
        )
    }

    /**
     * Project/preview folder for [sessionId] (not created).
     * Throws when the stem is a symlink: canonicalising through it
     * would hand this chat another chat's project (pass 3 H5).
     * [ensureWorkspace]/[deleteWorkspace] unlink such a stem.
     */
    fun projectDir(sessionId: String): File {
        val lexical = stemDir(projectsRoot, sessionId)
        check(!Files.isSymbolicLink(lexical.toPath())) {
            "Project folder for this chat is a symlink; refusing to follow it."
        }
        return lexical.canonicalFile
    }

    /** Private state folder for [sessionId] (not created). See [projectDir]. */
    fun metaDir(sessionId: String): File {
        val lexical = stemDir(workspacesRoot, sessionId)
        check(!Files.isSymbolicLink(lexical.toPath())) {
            "Workspace folder for this chat is a symlink; refusing to follow it."
        }
        return lexical.canonicalFile
    }

    fun workspaceExists(sessionId: String): Boolean {
        val lexical = stemDir(workspacesRoot, sessionId)
        if (Files.isSymbolicLink(lexical.toPath())) return false
        return File(lexical, MARKER_FILE).isFile
    }

    /** Unlink a symlinked stem (the link only, never its target). */
    private fun unlinkSymlinkedStem(root: File, sessionId: String) {
        val lexical = stemDir(root, sessionId)
        if (Files.isSymbolicLink(lexical.toPath())) {
            check(lexical.delete()) {
                "Could not unlink symlinked workspace folder ${lexical.name}."
            }
        }
    }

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
    fun ensureWorkspace(
        sessionId: String,
        reviveDeleted: Boolean = false,
    ): ChatWorkspace {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        // Tombstone generation at entry (pass 5 H8): a delete that
        // lands during the unlocked legacy copy must not have its
        // tombstone cleared by phase 3.
        val entryDeleteGen = synchronized(LOCK) {
            deleteGenerations[sessionId] ?: 0L
        }
        // Phase 1 (locked): validate everything BEFORE any revive
        // (pass 4 H8). A corrupt/foreign marker must leave the
        // tombstone intact, not clear it and then throw.
        val adoptPlan = synchronized(LOCK) {
            val deleted = isDeletedLocked(sessionId)
            if (deleted) {
                check(reviveDeleted || isReviving(sessionId)) {
                    "Workspace for this chat was deleted; refusing to recreate it."
                }
            }
            // A symlinked stem points at a sibling chat: unlink the
            // link itself and recreate a real folder (H5).
            for (root in listOf(workspacesRoot, projectsRoot)) {
                unlinkSymlinkedStem(root, sessionId)
                val legacy = legacyStemDir(root, sessionId)
                if (legacy.name != stemFor(sessionId) &&
                    Files.isSymbolicLink(legacy.toPath())
                ) {
                    check(legacy.delete()) {
                        "Could not unlink symlinked workspace folder ${legacy.name}."
                    }
                }
            }
            migrateLegacyStemLocked(sessionId)
            val meta = metaDir(sessionId)
            val project = projectDir(sessionId)
            assertContained(workspacesRoot, meta)
            assertContained(projectsRoot, project)
            val marker = File(meta, MARKER_FILE)
            var markerMap: Map<String, Any?>? = null
            if (marker.isFile) {
                markerMap = readJsonMapNoQuarantine(marker)
                check(markerMap != null) {
                    "Workspace marker is corrupt; refusing to claim the folder."
                }
                val owner = markerMap?.str("sessionId")
                check(owner.isNullOrBlank() || owner == sessionId) {
                    "Workspace ${meta.name} belongs to another chat; refusing to share it."
                }
            }
            val projectOwner = projectMarkerOwner(project)
            check(
                projectOwner == null || projectOwner.isBlank() ||
                    projectOwner == sessionId,
            ) {
                "Project folder belongs to another chat; refusing to share it."
            }
            meta.mkdirs()
            project.mkdirs()
            val needsMarker = !marker.isFile ||
                markerMap?.str("sessionId").isNullOrBlank()
            if (needsMarker) {
                writeMarkerLocked(
                    sessionId,
                    markerMap?.long("createdAtMs")?.takeIf { it > 0L }
                        ?: System.currentTimeMillis(),
                    markerMap?.str("ownerUidHash") ?: "",
                )
            }
            if (projectOwner == null) {
                writeProjectMarkerLocked(sessionId, project)
            }
            // Claim a legacy project now; copy it in phase 2 so a
            // 100 MB migration does not hold the global lock (M6).
            claimLegacyProjectLocked(sessionId, project)
        }
        // Phase 2 (unlocked unless the caller already holds LOCK):
        // the legacy copy itself.
        if (adoptPlan != null) {
            copyTreeLocked(adoptPlan.first, adoptPlan.second)
        }
        // Phase 3 (locked): re-validate, then clear the tombstone
        // LAST — only a fully successful ensure revives (H8). A
        // delete that landed during the copy wins.
        return synchronized(LOCK) {
            if (isDeletedLocked(sessionId) && !reviveDeleted &&
                !isReviving(sessionId)
            ) {
                check(false) {
                    "Workspace for this chat was deleted; refusing to recreate it."
                }
            }
            val meta = metaDir(sessionId)
            val project = projectDir(sessionId)
            val markerOwner = readJsonMapNoQuarantine(
                File(meta, MARKER_FILE),
            )?.str("sessionId")
            check(markerOwner.isNullOrBlank() || markerOwner == sessionId) {
                "Workspace ${meta.name} belongs to another chat; refusing to share it."
            }
            val projectOwner = projectMarkerOwner(project)
            check(
                projectOwner == null || projectOwner.isBlank() ||
                    projectOwner == sessionId,
            ) {
                "Project folder belongs to another chat; refusing to share it."
            }
            if (reviveDeleted && !isReviving(sessionId)) {
                check(
                    (deleteGenerations[sessionId] ?: 0L) == entryDeleteGen,
                ) {
                    "Workspace was deleted during revive; refusing to clear its tombstone."
                }
                clearDeletedTombstoneLocked(sessionId)
            }
            ChatWorkspace(this, sessionId, project, meta)
        }
    }

    /**
     * Run [block] as a revive-in-progress (pass 4 H8): writes for a
     * tombstoned chat are allowed inside, but the tombstone clears
     * only after [block] completes — a crash/throw mid-apply leaves
     * the chat deleted and the snapshot re-applies next sync.
     */
    fun <T> withRevive(sessionId: String, block: () -> T): T {
        // Refcounted + thread-scoped (pass 5 H8): concurrent/nested
        // revives do not clear each other's protection, unrelated
        // threads' writes stay blocked, and the tombstone clears
        // only by the last finisher and only if no delete landed
        // during the revive (generation unchanged).
        val entryGen: Long
        synchronized(LOCK) {
            entryGen = deleteGenerations[sessionId] ?: 0L
            revivingCounts[sessionId] = (revivingCounts[sessionId] ?: 0) + 1
            val local = revivingThreadLocal.get()
            local[sessionId] = (local[sessionId] ?: 0) + 1
        }
        try {
            val result = block()
            synchronized(LOCK) {
                val local = revivingThreadLocal.get()
                val n = (local[sessionId] ?: 1) - 1
                if (n <= 0) local.remove(sessionId) else local[sessionId] = n
                val remaining = (revivingCounts[sessionId] ?: 1) - 1
                if (remaining <= 0) {
                    revivingCounts.remove(sessionId)
                    if ((deleteGenerations[sessionId] ?: 0L) == entryGen) {
                        clearDeletedTombstoneLocked(sessionId)
                    }
                } else {
                    revivingCounts[sessionId] = remaining
                }
            }
            return result
        } catch (e: Throwable) {
            synchronized(LOCK) {
                val local = revivingThreadLocal.get()
                val n = (local[sessionId] ?: 1) - 1
                if (n <= 0) local.remove(sessionId) else local[sessionId] = n
                val remaining = (revivingCounts[sessionId] ?: 1) - 1
                if (remaining <= 0) revivingCounts.remove(sessionId)
                else revivingCounts[sessionId] = remaining
            }
            throw e
        }
    }

    private fun isReviving(sessionId: String): Boolean =
        (revivingThreadLocal.get()[sessionId] ?: 0) > 0

    /**
     * Move a pre-`h~` hashed meta/project folder to the new stem
     * when its marker proves it is this chat's (H6/L1 migration).
     * A legacy folder whose marker names another chat is left
     * exactly where it is — it is that chat's, not this one's.
     */
    private fun migrateLegacyStemLocked(sessionId: String) {
        if (legacyStemFor(sessionId) == stemFor(sessionId)) return
        val legacyMeta = legacyStemDir(workspacesRoot, sessionId)
        val currentMeta = currentStemDir(workspacesRoot, sessionId)
        val legacyProject = legacyStemDir(projectsRoot, sessionId)
        val currentProject = currentStemDir(projectsRoot, sessionId)
        if (currentMeta.exists() || currentProject.exists()) return
        if (!legacyMeta.isDirectory) return
        val owner = readJsonMapNoQuarantine(File(legacyMeta, MARKER_FILE))
            ?.str("sessionId")
        if (owner != sessionId) return
        val projectOwner = if (legacyProject.isDirectory) {
            projectMarkerOwner(legacyProject)
        } else {
            null
        }
        if (projectOwner != null && projectOwner.isNotBlank() &&
            projectOwner != sessionId
        ) {
            return
        }
        workspacesRoot.mkdirs()
        projectsRoot.mkdirs()
        if (legacyProject.isDirectory &&
            !legacyProject.renameTo(currentProject)
        ) {
            return
        }
        if (!legacyMeta.renameTo(currentMeta)) {
            // Roll the project back so the pair stays together.
            if (currentProject.exists()) {
                currentProject.renameTo(legacyProject)
            }
        }
    }

    private fun writeMarkerLocked(
        sessionId: String,
        createdAtMs: Long,
        ownerUidHash: String,
    ) {
        writeJsonAtomic(
            File(metaDir(sessionId), MARKER_FILE),
            linkedMapOf<String, Any?>(
                "schemaVersion" to ChatWorkspaceSnapshot.SCHEMA_VERSION,
                "sessionId" to sessionId,
                "stem" to stemFor(sessionId),
                "createdAtMs" to createdAtMs,
                "ownerUidHash" to ownerUidHash,
            ),
        )
    }

    /**
     * Owning account uid hash from the marker, "" when unowned/
     * absent. A corrupt marker or symlinked stem reads as a
     * foreign owner (never ""), so ownership checks fail closed
     * instead of adopting another chat's workspace.
     */
    fun ownerHash(sessionId: String): String = synchronized(LOCK) {
        val lexical = stemDir(workspacesRoot, sessionId)
        if (Files.isSymbolicLink(lexical.toPath())) return FOREIGN_OWNER
        val marker = File(lexical, MARKER_FILE)
        if (!marker.isFile) return ""
        val map = readJsonMapNoQuarantine(marker) ?: return FOREIGN_OWNER
        if (map.str("sessionId").isNotBlank() &&
            map.str("sessionId") != sessionId
        ) {
            return FOREIGN_OWNER
        }
        map.str("ownerUidHash")
    }

    /** True when [ownerUidHash] may read this chat's workspace. */
    private fun readableByLocked(sessionId: String, ownerUidHash: String?): Boolean {
        if (Files.isSymbolicLink(
                stemDir(workspacesRoot, sessionId).toPath(),
            )
        ) {
            return false
        }
        if (writeBlockedLocked(sessionId)) return false
        if (ownerUidHash == null) return true
        val owner = ownerHash(sessionId)
        return owner.isEmpty() || owner == ownerUidHash
    }

    /** Stamp the owning account (ChatSync push/pull). Hash only. */
    fun stampOwner(sessionId: String, ownerUidHash: String) {
        if (sessionId.isBlank() || ownerUidHash.isBlank() ||
            ownerUidHash.length > 128
        ) {
            return
        }
        synchronized(LOCK) {
            if (isDeletedLocked(sessionId)) return
            // Refuse absent/foreign (pass 4 H8): stamping must not
            // manufacture an owned workspace for a never-existent id
            // or adopt a legacy project into it, nor overwrite
            // another account's stamp.
            if (!workspaceExists(sessionId)) return
            val currentOwner = ownerHash(sessionId)
            if (currentOwner.isNotBlank() && currentOwner != ownerUidHash) {
                return
            }
            val marker = readJsonMap(File(metaDir(sessionId), MARKER_FILE))
            if (marker?.str("ownerUidHash") != ownerUidHash) {
                writeMarkerLocked(
                    sessionId,
                    marker?.long("createdAtMs")?.takeIf { it > 0L }
                        ?: System.currentTimeMillis(),
                    ownerUidHash,
                )
            }
        }
    }

    // ------------------------------------------------------------ tombstones

    private fun deletedFile(): File = File(workspacesRoot, DELETED_FILE)

    private fun readDeletedLocked(): Map<String, Long> {
        // Strict (pass 3 C3): corrupt tombstones restore from .bak
        // or throw — never read as "nothing deleted".
        val map = readJsonMapStrict(deletedFile()) { m ->
            m.all { (id, value) ->
                id.isNotBlank() && (value as? Number)?.toLong()
                    ?.let { it > 0L } == true
            }
        } ?: return emptyMap()
        return map.entries.associate { (id, value) ->
            id to (value as Number).toLong()
        }
    }

    private fun isDeletedLocked(sessionId: String): Boolean =
        readDeletedLocked().containsKey(sessionId)

    /**
     * Writes/reads are blocked for a tombstoned chat UNLESS it is
     * inside [withRevive] (pass 4 H8): apply slices must land
     * before the tombstone clears, or a crash leaves it deleted.
     */
    private fun writeBlockedLocked(sessionId: String): Boolean =
        isDeletedLocked(sessionId) && !isReviving(sessionId)

    fun isDeleted(sessionId: String): Boolean = synchronized(LOCK) {
        isDeletedLocked(sessionId)
    }

    fun deletedAtMs(sessionId: String): Long = synchronized(LOCK) {
        readDeletedLocked()[sessionId] ?: 0L
    }

    /** Every workspace tombstone in ONE parse (pass 5 M6 GC). */
    fun deletedTombstones(): Map<String, Long> = synchronized(LOCK) {
        readDeletedLocked()
    }

    /** Owner hashes for many chats without re-parsing tombstones (M3). */
    fun ownerHashes(sessionIds: Collection<String>): Map<String, String> =
        synchronized(LOCK) {
            sessionIds.associateWith { ownerHash(it) }
        }

    private fun recordDeletedLocked(sessionId: String, deletedAtMs: Long) {
        // Every delete bumps the generation, even a retry reusing
        // the original stamp (H8 delete-during-revive detection).
        deleteGenerations[sessionId] =
            (deleteGenerations[sessionId] ?: 0L) + 1L
        // Clamp future stamps (see SessionStore.recordTombstone):
        // a far-future tombstone never prunes and blocks revive.
        val now = System.currentTimeMillis()
        val stamp = if (deletedAtMs > 0L) {
            minOf(deletedAtMs, now)
        } else {
            now
        }
        val deleted = readDeletedLocked().toMutableMap()
        val kept = minOf(maxOf(deleted[sessionId] ?: 0L, stamp), now)
        if (deleted[sessionId] != kept) {
            deleted[sessionId] = kept
            writeJsonAtomic(deletedFile(), deleted, backup = true)
        }
    }

    private fun clearDeletedTombstoneLocked(sessionId: String) {
        val deleted = readDeletedLocked().toMutableMap()
        if (deleted.remove(sessionId) != null) {
            writeJsonAtomic(deletedFile(), deleted, backup = true)
        }
    }

    /**
     * GC workspace tombstones older than [beforeMs] not in
     * [keepIds] (unacknowledged deletes). See SessionStore's
     * pruneTombstones for the retention trade-off (M8).
     */
    fun pruneDeletedTombstones(
        beforeMs: Long,
        keepIds: Set<String> = emptySet(),
    ): Int {
        val trash = ArrayList<File>()
        val prunedCount = synchronized(LOCK) {
            val deleted = readDeletedLocked().toMutableMap()
            val candidates = deleted.entries
                .filter { (id, stamp) -> stamp in 1 until beforeMs && id !in keepIds }
                .map { it.key }
            if (candidates.isEmpty()) return@synchronized 0
            // Finish half-done deletes first (pass 4 H5). Folders are
            // RENAMED to trash under the lock and deleted outside it
            // (pass 5 M10) so a huge tree cannot block every chat.
            // A legacy folder proven another chat's is skipped, not
            // a reason to keep this tombstone forever (H1).
            val pruned = ArrayList<String>()
            for (id in candidates) {
                var finishable = true
                for (root in listOf(workspacesRoot, projectsRoot)) {
                    val current = currentStemDir(root, id)
                    for (dir in listOf(
                        current, legacyStemDir(root, id),
                    ).distinctBy { it.path }) {
                        if (Files.isSymbolicLink(dir.toPath())) {
                            if (!dir.delete()) finishable = false
                            continue
                        }
                        if (!dir.exists()) continue
                        val owner = if (root == workspacesRoot) {
                            readJsonMapNoQuarantine(File(dir, MARKER_FILE))
                                ?.str("sessionId")
                        } else {
                            projectMarkerOwner(dir)
                        }
                        if (dir.path != current.path && owner != id) {
                            // Legacy folder without an exact marker
                            // match is not provably this chat's
                            // (slice J): skip it, still prune.
                            continue
                        }
                        if (!owner.isNullOrBlank() && owner != id) {
                            finishable = false
                            continue
                        }
                        val moved = moveToTrashLocked(root, dir)
                        if (moved == null) finishable = false
                        else trash.add(moved)
                    }
                }
                if (finishable) pruned.add(id)
            }
            if (pruned.isEmpty()) return@synchronized 0
            pruned.forEach { deleted.remove(it) }
            writeJsonAtomic(deletedFile(), deleted, backup = true)
            pruned.size
        }
        trash.forEach { deleteTreeNoFollow(it) }
        return prunedCount
    }

    /** Rename [dir] aside under [root]; null when the rename fails. */
    private fun moveToTrashLocked(root: File, dir: File): File? {
        val trash = File(
            root, ".trash-${System.nanoTime()}-${UUID.randomUUID()}",
        )
        if (!dir.renameTo(trash)) return null
        // Rename preserves the folder's old mtime; touch it so the
        // stale-trash sweep can tell a just-trashed tree (delete in
        // flight outside the lock) from a crash orphan.
        trash.setLastModified(System.currentTimeMillis())
        return trash
    }

    /**
     * Delete `.trash-*` trees orphaned by a kill during the
     * outside-the-lock recursive delete. They hold a deleted chat's
     * project/state (secrets included) and nothing else ever
     * removes them. Age-gated against in-flight deletes.
     */
    private fun sweepStaleTrashLocked() {
        val cutoff = System.currentTimeMillis() - STALE_TRASH_MS
        for (root in listOf(workspacesRoot, projectsRoot)) {
            root.listFiles()?.forEach { child ->
                if (child.name.startsWith(".trash-") &&
                    child.lastModified() in 1 until cutoff
                ) {
                    deleteTreeNoFollow(child)
                }
            }
        }
    }

    /**
     * Clear composer drafts of every workspace owned by
     * [ownerUidHash] (sign-out: only the outgoing account's drafts,
     * never signed-out/local chats' — pass 3 H2/M12).
     */
    /** Returns ids whose draft was cleared (pass 5 M4 push list). */
    fun clearDraftsForOwner(ownerUidHash: String): List<String> {
        if (ownerUidHash.isBlank()) return emptyList()
        val cleared = ArrayList<String>()
        synchronized(LOCK) {
            for (sessionId in knownSessionIds()) {
                if (ownerHash(sessionId) != ownerUidHash) continue
                if (isDeletedLocked(sessionId)) continue
                val current = runCatching { readStateLocked(sessionId) }
                    .getOrNull() ?: continue
                if (current.ui.draft.isNotEmpty()) {
                    writeStateLocked(
                        sessionId,
                        current.copy(
                            ui = current.ui.copy(
                                draft = "", draftTruncated = false,
                                updatedAtMs = System.currentTimeMillis(),
                            ),
                        ),
                        stampMs = System.currentTimeMillis(),
                    )
                    cleared.add(sessionId)
                }
            }
        }
        return cleared
    }

    /** Explicit revive (newer cloud copy pulled); see [ensureWorkspace]. */
    fun clearDeletedTombstone(sessionId: String) {
        synchronized(LOCK) { clearDeletedTombstoneLocked(sessionId) }
    }

    /** Live session ids with a workspace on disk (marker-verified). */
    fun knownSessionIds(): List<String> = synchronized(LOCK) {
        val deleted = readDeletedLocked()
        val dirs = workspacesRoot.listFiles()
            ?.filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
            ?: return emptyList()
        // distinct: a legacy + current folder pair for one chat
        // (migration incomplete) must not process the chat twice
        // in restoreOnLaunch / clearDraftsForOwner.
        dirs.mapNotNull { dir ->
            readJsonMapNoQuarantine(File(dir, MARKER_FILE))?.str("sessionId")
                ?.takeIf {
                    it.isNotBlank() &&
                        (stemFor(it) == dir.name ||
                            legacyStemFor(it) == dir.name) &&
                        it !in deleted
                }
        }.distinct()
    }

    /**
     * Delete this chat's private state and, when [deleteProjectFiles],
     * its project folder too. Refuses anything outside the two roots;
     * symlinks are unlinked, never followed.
     */
    fun deleteWorkspace(
        sessionId: String,
        deleteProjectFiles: Boolean = true,
        deletedAtMs: Long = 0L,
    ): Boolean {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        val trash = ArrayList<File>()
        var ok = true
        synchronized(LOCK) {
            sweepStaleTrashLocked()
            // Marker ownership first (H5/H6, pass 5 H1): the CURRENT
            // stem folder naming another chat refuses the delete;
            // a LEGACY folder is deleted ONLY on an exact marker
            // match (slice J) — absent/corrupt/blank/foreign marker
            // is skipped, never deleted on the lossy legacy name
            // alone (it may be another chat's live folder; throwing
            // forever DoS'd this chat's delete).
            val skip = HashSet<String>()
            val currentMeta = currentStemDir(workspacesRoot, sessionId)
            for (dir in listOf(
                currentMeta, legacyStemDir(workspacesRoot, sessionId),
            ).distinctBy { it.path }) {
                if (Files.isSymbolicLink(dir.toPath())) continue
                val markerFile = File(dir, MARKER_FILE)
                val markerOwner = if (markerFile.isFile) {
                    readJsonMapNoQuarantine(markerFile)?.str("sessionId")
                } else {
                    null
                }
                if (dir.path == currentMeta.path) {
                    if (markerFile.isFile) {
                        check(
                            markerOwner != null &&
                                (markerOwner.isBlank() ||
                                    markerOwner == sessionId),
                        ) {
                            "Workspace belongs to another chat; refusing to delete it."
                        }
                    }
                } else if (markerOwner != sessionId) {
                    skip.add(dir.path)
                }
            }
            if (deleteProjectFiles) {
                val currentProject =
                    currentStemDir(projectsRoot, sessionId)
                for (dir in listOf(
                    currentProject,
                    legacyStemDir(projectsRoot, sessionId),
                ).distinctBy { it.path }) {
                    if (Files.isSymbolicLink(dir.toPath())) continue
                    val owner = projectMarkerOwner(dir)
                    if (dir.path == currentProject.path) {
                        check(
                            owner == null || owner.isBlank() ||
                                owner == sessionId,
                        ) {
                            "Project folder belongs to another chat; refusing to delete it."
                        }
                    } else if (owner != sessionId) {
                        // Legacy project: exact marker match only
                        // (slice J), as with legacy meta above.
                        skip.add(dir.path)
                    }
                }
            }
            // Tombstone first: even if a delete below fails or the
            // process dies, late writes cannot resurrect the folders.
            val existingStamp = readDeletedLocked()[sessionId] ?: 0L
            val stamp = when {
                deletedAtMs > 0L -> maxOf(existingStamp, deletedAtMs)
                existingStamp > 0L -> existingStamp
                else -> System.currentTimeMillis()
            }
            recordDeletedLocked(sessionId, stamp)
            // Rename own folders to trash under the lock; the
            // recursive delete runs OUTSIDE it (pass 5 M10).
            val targets = ArrayList<Pair<File, File>>()
            for (dir in listOf(
                currentStemDir(workspacesRoot, sessionId),
                legacyStemDir(workspacesRoot, sessionId),
            ).distinctBy { it.path }) {
                targets.add(workspacesRoot to dir)
            }
            if (deleteProjectFiles) {
                for (dir in listOf(
                    currentStemDir(projectsRoot, sessionId),
                    legacyStemDir(projectsRoot, sessionId),
                ).distinctBy { it.path }) {
                    targets.add(projectsRoot to dir)
                }
            }
            for ((root, dir) in targets) {
                if (dir.path in skip) continue
                if (Files.isSymbolicLink(dir.toPath())) {
                    ok = dir.delete() && ok
                } else if (dir.exists()) {
                    assertContained(root, dir.canonicalFile)
                    val moved = moveToTrashLocked(root, dir)
                    if (moved == null) ok = false else trash.add(moved)
                }
            }
            if (activeSessionIdRawLocked() == sessionId) {
                runCatching { File(workspacesRoot, ACTIVE_FILE).delete() }
            }
        }
        for (dir in trash) {
            ok = deleteTreeNoFollow(dir) && ok
        }
        return ok
    }

    // ---------------------------------------------------------- active chat

    /** Persist which chat was open, so relaunch reopens the same one. */
    fun saveActiveSessionId(sessionId: String) = synchronized(LOCK) {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        // A deleted chat must never become the reopen target (H8).
        if (isDeletedLocked(sessionId)) return
        writeJsonAtomic(
            File(workspacesRoot, ACTIVE_FILE),
            linkedMapOf<String, Any?>(
                "sessionId" to sessionId,
                "updatedAtMs" to System.currentTimeMillis(),
            ),
        )
    }

    fun activeSessionId(): String? = synchronized(LOCK) { activeSessionIdLocked() }

    private fun activeSessionIdRawLocked(): String? =
        readJsonMap(File(workspacesRoot, ACTIVE_FILE))?.str("sessionId")
            ?.takeIf { it.isNotBlank() }

    private fun activeSessionIdLocked(): String? =
        activeSessionIdRawLocked()
            ?.takeIf { !isDeletedLocked(it) }

    // --------------------------------------------------------------- UI state

    /**
     * Stored UI state; empty for a deleted chat or (when
     * [ownerUidHash] is given) another account's chat (H8).
     */
    fun uiState(
        sessionId: String,
        ownerUidHash: String? = null,
    ): ChatUiState = synchronized(LOCK) {
        if (!readableByLocked(sessionId, ownerUidHash)) {
            return ChatUiState()
        }
        readStateLocked(sessionId).ui
    }

    fun saveUiState(sessionId: String, ui: ChatUiState): ChatUiState =
        synchronized(LOCK) {
            // Late draft save after delete: drop, never resurrect,
            // and never hand the stale draft back (H8).
            if (writeBlockedLocked(sessionId)) return ChatUiState()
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
        if (writeBlockedLocked(sessionId)) return ChatUiState()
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
        updatedAtMs = clampFutureStamp(ui.updatedAtMs),
        // Cap by UTF-8 BYTES as well as chars (pass 3 H3): a 50k
        // Bengali/emoji draft must fit the sync doc cap, never
        // encode-to-empty and wipe another device's draft.
        draft = capDraftBytes(ui.draft.take(MAX_DRAFT_CHARS)),
        draftTruncated = ui.draft.length > MAX_DRAFT_CHARS ||
            ui.draft.toByteArray(Charsets.UTF_8).size > MAX_DRAFT_BYTES ||
            (ui.draftTruncated && ui.draft.length >= MAX_DRAFT_CHARS),
        scrollIndex = ui.scrollIndex.coerceIn(-1, 1_000_000),
        scrollOffsetPx = ui.scrollOffsetPx.coerceIn(0, 10_000_000),
        previewFile = cleanPreviewFile(ui.previewFile),
        selectedTab = ui.selectedTab.trim().take(32).ifBlank { "chat" },
        previewDevice = if (ui.previewDevice == "desktop") "desktop" else "mobile",
    )

    /** Truncate [draft] to [MAX_DRAFT_BYTES] UTF-8 bytes, codepoint-safe. */
    private fun capDraftBytes(draft: String): String {
        if (draft.toByteArray(Charsets.UTF_8).size <= MAX_DRAFT_BYTES) {
            return draft
        }
        var bytes = 0
        var end = 0
        while (end < draft.length) {
            val cp = draft.codePointAt(end)
            val cpBytes = when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (bytes + cpBytes > MAX_DRAFT_BYTES) break
            bytes += cpBytes
            end += Character.charCount(cp)
        }
        return draft.substring(0, end)
    }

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
        return segments.joinToString("/").take(500)
    }

    /**
     * Restore UI state from sync, preserving its stamp (a pull must
     * not look like a fresh local edit). Tombstoned chats are the
     * caller's revive decision; this drops the write for them.
     */
    fun restoreUiState(
        sessionId: String,
        ui: ChatUiState,
        force: Boolean = false,
    ) {
        synchronized(LOCK) {
            if (writeBlockedLocked(sessionId)) return
            val current = readStateLocked(sessionId)
            // Never overwrite newer/equal local UI with an older
            // pulled copy (H3/L5/H2) — including an EMPTY local
            // draft cleared on sign-out (pass 5 M4): the cleared
            // stamp is newer, so the cloud draft must not return.
            // [force] is the pull-merge path (slice J): the caller
            // already preserved the local draft into [ui], so the
            // remaining pulled fields may land at the merged stamp.
            if (!force && current.ui.updatedAtMs > 0L &&
                ui != current.ui &&
                ui.updatedAtMs <= current.ui.updatedAtMs
            ) {
                return
            }
            // Preserve the state stamp: a pull is not a local edit
            // and must not make the snapshot look newest (M5).
            writeStateLocked(
                sessionId,
                current.copy(ui = cleanUi(ui)),
                stampMs = current.updatedAtMs,
            )
        }
    }

    // ------------------------------------------------- checkpoint / turn state

    fun turnState(
        sessionId: String,
        ownerUidHash: String? = null,
    ): WorkspaceTurnState = synchronized(LOCK) {
        if (!readableByLocked(sessionId, ownerUidHash)) {
            return WorkspaceTurnState.IDLE
        }
        readStateLocked(sessionId).turnState
    }

    fun checkpoint(
        sessionId: String,
        ownerUidHash: String? = null,
    ): TurnCheckpoint? = synchronized(LOCK) {
        if (!readableByLocked(sessionId, ownerUidHash)) return null
        readStateLocked(sessionId).checkpoint
    }

    /**
     * Persist this chat's turn checkpoint (call every round, like the
     * old global prefs checkpoint — but per chat, so two chats can
     * never overwrite each other's resume point).
     */
    fun saveCheckpoint(checkpoint: TurnCheckpoint) = synchronized(LOCK) {
        require(checkpoint.sessionId.isNotBlank()) { "checkpoint.sessionId blank" }
        if (writeBlockedLocked(checkpoint.sessionId)) return
        val current = readStateLocked(checkpoint.sessionId)
        writeStateLocked(
            checkpoint.sessionId,
            current.copy(
                turnState = WorkspaceTurnState.fromWire(checkpoint.state),
                checkpoint = cleanCheckpoint(checkpoint),
            ),
            stampMs = current.updatedAtMs,
        )
    }

    /**
     * Checkpoint fields capped/clamped like the sync codec does: an
     * unbounded turnId/state or a future updatedAtMs persisted here
     * blocks every later import/apply comparison forever.
     */
    private fun cleanCheckpoint(checkpoint: TurnCheckpoint): TurnCheckpoint =
        checkpoint.copy(
            turnId = checkpoint.turnId.take(500),
            round = checkpoint.round.coerceIn(0, 10_000),
            state = checkpoint.state.take(64)
                .ifBlank { WorkspaceTurnState.INTERRUPTED.wire },
            updatedAtMs = clampFutureStamp(checkpoint.updatedAtMs),
            partialTextTail = checkpoint.partialTextTail
                .takeLast(MAX_PARTIAL_TAIL_CHARS),
        )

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
        if (writeBlockedLocked(sessionId)) return
        val current = readStateLocked(sessionId)
        writeStateLocked(
            sessionId,
            current.copy(turnState = WorkspaceTurnState.IDLE, checkpoint = null),
            stampMs = current.updatedAtMs,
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
        if (isDeletedLocked(legacy.sessionId)) return false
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
                checkpoint = cleanCheckpoint(
                    legacy.copy(state = state.wire),
                ),
            ),
            stampMs = current.updatedAtMs,
        )
        true
    }

    // ------------------------------------------------------------ activity

    fun activity(
        sessionId: String,
        ownerUidHash: String? = null,
    ): List<WorkspaceActivityEntry> = synchronized(LOCK) {
        if (!readableByLocked(sessionId, ownerUidHash)) {
            return emptyList()
        }
        readActivityLocked(sessionId)
    }

    /** Replace the whole feed snapshot for this chat (live updates). */
    fun saveActivity(sessionId: String, entries: List<WorkspaceActivityEntry>) =
        synchronized(LOCK) {
            if (!writeBlockedLocked(sessionId)) writeActivityLocked(sessionId, entries)
        }

    /** Upsert one row by id (tool-step / slice progress). */
    fun upsertActivity(entry: WorkspaceActivityEntry) = synchronized(LOCK) {
        require(entry.sessionId.isNotBlank()) { "entry.sessionId blank" }
        if (writeBlockedLocked(entry.sessionId)) return
        val entries = readActivityLocked(entry.sessionId).toMutableList()
        val index = entries.indexOfFirst { it.id == entry.id }
        if (index >= 0) entries[index] = entry else entries.add(entry)
        writeActivityLocked(entry.sessionId, entries)
    }

    fun clearActivity(sessionId: String) = synchronized(LOCK) {
        if (!writeBlockedLocked(sessionId)) {
            writeActivityLocked(sessionId, emptyList())
        }
    }

    private fun cleanActivity(
        entry: WorkspaceActivityEntry,
        sessionId: String,
    ): WorkspaceActivityEntry = entry.copy(
        // Assign, don't just key by, a generated id: a blank id
        // persisted as-is collides every blank row on upsert/read.
        id = entry.id.take(500).ifBlank { UUID.randomUUID().toString() },
        sessionId = sessionId,
        title = entry.title.take(500),
        agentLabel = entry.agentLabel.take(200),
        status = entry.status.take(64)
            .ifBlank { WorkspaceActivityEntry.STATUS_QUEUED },
        detail = entry.detail.take(MAX_DETAIL_CHARS),
        error = entry.error?.take(2_000),
        // Future stamps poison snapshot() freshness: the snapshot
        // stamp is the max activity stamp, so one future row made
        // every later applySnapshot read as stale forever.
        startedAtMs = entry.startedAtMs?.let(::clampFutureStamp),
        finishedAtMs = entry.finishedAtMs?.let(::clampFutureStamp),
    )

    private fun cleanSubagent(
        slice: WorkspaceSubagent,
        sessionId: String,
    ): WorkspaceSubagent = slice.copy(
        id = slice.id.take(500).ifBlank { UUID.randomUUID().toString() },
        sessionId = sessionId,
        role = slice.role.take(200),
        title = slice.title.take(500),
        status = slice.status.take(64)
            .ifBlank { WorkspaceActivityEntry.STATUS_QUEUED },
        detail = slice.detail.take(MAX_DETAIL_CHARS),
        currentTool = slice.currentTool?.take(200),
        filesTotal = slice.filesTotal.coerceIn(0, 1_000_000),
        filesDone = slice.filesDone.coerceIn(0, 1_000_000),
        startedAtMs = slice.startedAtMs?.let(::clampFutureStamp),
        finishedAtMs = slice.finishedAtMs?.let(::clampFutureStamp),
        summary = slice.summary.take(MAX_DETAIL_CHARS),
        error = slice.error?.take(2_000),
        stagingRunId = slice.stagingRunId.take(500),
        batchId = slice.batchId.take(500),
    )

    private fun readActivityLocked(sessionId: String): List<WorkspaceActivityEntry> {
        val root = readJsonList(File(metaDir(sessionId), ACTIVITY_FILE))
            ?.takeLast(MAX_ACTIVITY_ENTRIES) ?: return emptyList()
        // Isolation belt-and-braces: a row stamped for another chat is
        // never surfaced in this one, however it got into the file.
        return root.mapNotNull { m ->
            val owner = m.str("sessionId")
            if (owner.isNotBlank() && owner != sessionId) return@mapNotNull null
            cleanActivity(
                WorkspaceActivityEntry(
                    id = m.str("id"), sessionId = sessionId,
                    title = m.str("title"),
                    agentLabel = m.str("agentLabel"),
                    status = m.str("status"),
                    detail = m.str("detail"),
                    error = m["error"] as? String,
                    startedAtMs = m.longOrNull("startedAtMs"),
                    finishedAtMs = m.longOrNull("finishedAtMs"),
                ),
                sessionId,
            )
        }
    }

    private fun writeActivityLocked(
        sessionId: String,
        entries: List<WorkspaceActivityEntry>,
    ) {
        ensureWorkspace(sessionId)
        val own = evictTerminalFirst(
            entries.filter { it.sessionId == sessionId || it.sessionId.isBlank() }
                .map { cleanActivity(it, sessionId) }
                // Duplicate ids: last copy wins (upsert-by-id reads
                // the first match, so duplicates shadow updates).
                .associateBy { it.id }.values.toList(),
            MAX_ACTIVITY_ENTRIES,
        ) { it.isTerminal }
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
            backup = true,
        )
    }

    // ----------------------------------------------------------- subagents

    fun subagents(
        sessionId: String,
        ownerUidHash: String? = null,
    ): List<WorkspaceSubagent> = synchronized(LOCK) {
        if (!readableByLocked(sessionId, ownerUidHash)) {
            return emptyList()
        }
        readSubagentsLocked(sessionId)
    }

    /** Replace this chat's slice snapshot (collect from the engine). */
    fun saveSubagents(sessionId: String, slices: List<WorkspaceSubagent>) =
        synchronized(LOCK) {
            if (!writeBlockedLocked(sessionId)) writeSubagentsLocked(sessionId, slices)
        }

    fun clearSubagents(sessionId: String) = synchronized(LOCK) {
        if (!writeBlockedLocked(sessionId)) {
            writeSubagentsLocked(sessionId, emptyList())
        }
    }

    private fun readSubagentsLocked(sessionId: String): List<WorkspaceSubagent> {
        val root = readJsonList(File(metaDir(sessionId), SUBAGENTS_FILE))
            ?.takeLast(MAX_SUBAGENT_ENTRIES) ?: return emptyList()
        return root.mapNotNull { m ->
            val owner = m.str("sessionId")
            if (owner.isNotBlank() && owner != sessionId) return@mapNotNull null
            cleanSubagent(
                WorkspaceSubagent(
                    id = m.str("id"), sessionId = sessionId,
                    role = m.str("role"),
                    title = m.str("title"),
                    status = m.str("status"),
                    detail = m.str("detail"),
                    currentTool = m["currentTool"] as? String,
                    filesTotal = m.int("filesTotal"),
                    filesDone = m.int("filesDone"),
                    startedAtMs = m.longOrNull("startedAtMs"),
                    finishedAtMs = m.longOrNull("finishedAtMs"),
                    summary = m.str("summary"),
                    error = m["error"] as? String,
                    stagingRunId = m.str("stagingRunId"),
                    batchId = m.str("batchId"),
                    trainsOnPrompts =
                        m["trainsOnPrompts"] as? Boolean ?: false,
                ),
                sessionId,
            )
        }
    }

    private fun writeSubagentsLocked(sessionId: String, slices: List<WorkspaceSubagent>) {
        ensureWorkspace(sessionId)
        val own = evictTerminalFirst(
            slices.filter { it.sessionId == sessionId || it.sessionId.isBlank() }
                .map { cleanSubagent(it, sessionId) }
                .associateBy { it.id }.values.toList(),
            MAX_SUBAGENT_ENTRIES,
        ) { it.isTerminal }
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
                    "batchId" to s.batchId,
                    "trainsOnPrompts" to s.trainsOnPrompts,
                )
            },
            backup = true,
        )
    }

    // ---------------------------------------------------------- memory notes

    fun memoryNotes(
        sessionId: String,
        ownerUidHash: String? = null,
    ): List<WorkspaceMemoryNote> = synchronized(LOCK) {
        if (!readableByLocked(sessionId, ownerUidHash)) {
            return emptyList()
        }
        readNotesLocked(sessionId)
    }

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
        // Dropped (not persisted) when the chat was deleted.
        if (!writeBlockedLocked(sessionId)) {
            writeNotesLocked(sessionId, readNotesLocked(sessionId) + note)
        }
        note
    }

    /** Replace all notes (sync mirror); dropped for deleted chats. */
    fun replaceMemoryNotes(
        sessionId: String,
        notes: List<WorkspaceMemoryNote>,
        stampMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(LOCK) {
            if (!writeBlockedLocked(sessionId)) {
                writeNotesLocked(sessionId, notes, stampMs)
            }
        }
    }

    fun deleteMemoryNote(sessionId: String, noteId: String): Boolean =
        synchronized(LOCK) {
            if (writeBlockedLocked(sessionId)) return false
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
    fun memoryContext(
        sessionId: String,
        maxChars: Int = MAX_MEMORY_CONTEXT_CHARS,
        ownerUidHash: String? = null,
    ): String {
        val notes = memoryNotes(sessionId, ownerUidHash)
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
        return sb.toString().trimEnd().take(maxChars.coerceAtLeast(0))
    }

    private fun readNotesLocked(sessionId: String): List<WorkspaceMemoryNote> {
        val root = readJsonList(File(metaDir(sessionId), MEMORY_FILE))
            ?: return emptyList()
        // Count cap is pinned-aware like the write cap: a plain
        // takeLast evicted an old pinned note once >MAX rows existed.
        val own = capPinnedNotes(
            root.filter { m ->
                val owner = m.str("sessionId")
                (owner.isBlank() || owner == sessionId) &&
                    m.str("text").isNotBlank()
            },
            MAX_MEMORY_NOTES,
        ) { it["pinned"] as? Boolean ?: false }
        return own.map { m ->
            val text = m.str("text")
            WorkspaceMemoryNote(
                id = m.str("id").take(500)
                    .ifBlank { "note-" + UUID.randomUUID().toString() },
                sessionId = sessionId, text = text.take(MAX_NOTE_CHARS),
                source = m.str("source").take(32).ifBlank { "user" },
                pinned = m["pinned"] as? Boolean ?: false,
                createdAtMs = clampFutureStamp(m.long("createdAtMs")),
                updatedAtMs = clampFutureStamp(m.long("updatedAtMs")),
            )
        }
    }

    private fun writeNotesLocked(
        sessionId: String,
        notes: List<WorkspaceMemoryNote>,
        stampMs: Long = System.currentTimeMillis(),
    ) {
        ensureWorkspace(sessionId)
        val mapped = notes
            .filter { it.sessionId == sessionId || it.sessionId.isBlank() }
            .map {
                it.copy(
                    id = it.id.take(500)
                        .ifBlank { "note-" + UUID.randomUUID().toString() },
                    sessionId = sessionId,
                    text = it.text.take(MAX_NOTE_CHARS),
                    source = it.source.take(32).ifBlank { "user" },
                    createdAtMs = clampFutureStamp(it.createdAtMs),
                    updatedAtMs = clampFutureStamp(it.updatedAtMs),
                )
            }
            .filter { it.text.isNotBlank() }
            .associateBy { it.id }.values.toList()
        val own = capPinnedNotes(mapped, MAX_MEMORY_NOTES) { it.pinned }
        writeJsonAtomic(
            File(metaDir(sessionId), MEMORY_FILE),
            own.map { n ->
                linkedMapOf<String, Any?>(
                    "id" to n.id, "sessionId" to n.sessionId, "text" to n.text,
                    "source" to n.source, "pinned" to n.pinned,
                    "createdAtMs" to n.createdAtMs, "updatedAtMs" to n.updatedAtMs,
                )
            },
            backup = true,
        )
        // Stamp the notes slice incl. deletions (M7) so a stale
        // sidecar mirror can never resurrect deleted notes.
        val state = readStateLocked(sessionId)
        writeStateLocked(
            sessionId,
            state.copy(notesUpdatedAtMs = clampFutureStamp(stampMs)),
            stampMs = state.updatedAtMs,
        )
    }

    /**
     * Cap a feed list by dropping the OLDEST terminal rows first;
     * live rows are only dropped when everything left is live.
     */
    private fun <T> evictTerminalFirst(
        entries: List<T>,
        cap: Int,
        isTerminal: (T) -> Boolean,
    ): List<T> {
        if (entries.size <= cap) return entries
        var excess = entries.size - cap
        val kept = entries.filter { entry ->
            if (excess > 0 && isTerminal(entry)) {
                excess--
                false
            } else {
                true
            }
        }
        return kept.takeLast(cap)
    }

    // ------------------------------------------------------------- snapshot

    /** Project file manifest (path/size/SHA-256) for sync diffing. */
    fun fileManifest(
        sessionId: String,
        ownerUidHash: String? = null,
    ): List<WorkspaceFileEntry> =
        fileManifestHashed(sessionId, ownerUidHash).first

    /**
     * Manifest with hashing OUTSIDE the global lock (pass 4 M6):
     * collect metadata locked, hash unlocked, then re-check the
     * chat is still readable and each file unchanged — a file that
     * changed/deleted mid-hash reports sha256 = "" rather than a
     * stale hash, and a deleted/foreign chat reports empty.
     */
    private fun fileManifestHashed(
        sessionId: String,
        ownerUidHash: String? = null,
    ): Pair<List<WorkspaceFileEntry>, Boolean> {
        val (entries, truncated) = synchronized(LOCK) {
            fileManifestLocked(sessionId, ownerUidHash, hash = false)
        }
        if (entries.isEmpty()) return entries to truncated
        val project = synchronized(LOCK) {
            if (!readableByLocked(sessionId, ownerUidHash)) {
                return emptyList<WorkspaceFileEntry>() to false
            }
            stemDir(projectsRoot, sessionId).canonicalFile
        }
        var hashedBytes = 0L
        val hashed = entries.map { entry ->
            val file = File(project, entry.path)
            val hash = if (hashedBytes + entry.sizeBytes <=
                MAX_MANIFEST_HASH_BYTES && file.isFile &&
                !Files.isSymbolicLink(file.toPath()) &&
                file.length() == entry.sizeBytes &&
                file.lastModified() == entry.modifiedAtMs
            ) {
                hashedBytes += entry.sizeBytes
                val h = cachedSha256(file)
                // Changed while hashing: do not serve the hash.
                if (file.length() == entry.sizeBytes &&
                    file.lastModified() == entry.modifiedAtMs
                ) {
                    h
                } else {
                    ""
                }
            } else {
                ""
            }
            entry.copy(sha256 = hash)
        }
        synchronized(LOCK) {
            if (!readableByLocked(sessionId, ownerUidHash)) {
                return emptyList<WorkspaceFileEntry>() to false
            }
        }
        return hashed to truncated
    }

    /**
     * Iterative capped walk (pass 3 M7): the cap applies DURING the
     * walk (no materialising/sorting the whole tree first), secret
     * and skipped dirs are pruned before entering, symlinks are
     * never followed, and hashing stops past a byte budget
     * (sha256 = "" then). Second value = truncated.
     */
    private fun fileManifestLocked(
        sessionId: String,
        ownerUidHash: String? = null,
        hash: Boolean = true,
    ): Pair<List<WorkspaceFileEntry>, Boolean> {
        if (!readableByLocked(sessionId, ownerUidHash)) {
            return emptyList<WorkspaceFileEntry>() to false
        }
        val projectLexical = stemDir(projectsRoot, sessionId)
        if (Files.isSymbolicLink(projectLexical.toPath()) ||
            !projectLexical.isDirectory
        ) {
            return emptyList<WorkspaceFileEntry>() to false
        }
        val project = projectLexical.canonicalFile
        val out = ArrayList<WorkspaceFileEntry>()
        var truncated = false
        var hashedBytes = 0L
        var visitedDirs = 0
        val stack = ArrayDeque<File>()
        stack.addLast(project)
        while (stack.isNotEmpty()) {
            if (out.size >= MAX_MANIFEST_FILES ||
                visitedDirs >= MAX_MANIFEST_DIRS
            ) {
                truncated = true
                break
            }
            val dir = stack.removeLast()
            visitedDirs++
            // Streaming, capped directory read (pass 4 M6): one
            // folder with 100k entries is never fully materialised.
            val children = ArrayList<File>()
            runCatching {
                Files.newDirectoryStream(dir.toPath()).use { stream ->
                    for (path in stream) {
                        if (children.size >= MAX_MANIFEST_CHILDREN) {
                            truncated = true
                            break
                        }
                        children.add(path.toFile())
                    }
                }
            }
            children.sortBy { it.name.lowercase() }
            for (child in children.asReversed()) {
                if (Files.isSymbolicLink(child.toPath())) continue
                val rel = child.path.removePrefix(project.path)
                    .trimStart(File.separatorChar)
                    .replace(File.separatorChar, '/')
                if (child.isDirectory) {
                    if (child.name !in ProjectFiles.SKIPPED_DIRS &&
                        !ProjectFiles.isSecretPath(rel)
                    ) {
                        stack.addLast(child)
                    }
                }
            }
            for (child in children) {
                if (!child.isFile ||
                    Files.isSymbolicLink(child.toPath())
                ) {
                    continue
                }
                val rel = child.path.removePrefix(project.path)
                    .trimStart(File.separatorChar)
                    .replace(File.separatorChar, '/')
                if (ProjectFiles.isSecretPath(rel)) continue
                if (out.size >= MAX_MANIFEST_FILES) {
                    truncated = true
                    break
                }
                if (child.name == PROJECT_MARKER_FILE) continue
                // Atomic-write temps are partial files, never
                // project content (ProjectVersions excludes them;
                // the manifest must agree or sync diffs on debris).
                if (child.name.startsWith(".") &&
                    ".tmp-" in child.name
                ) {
                    continue
                }
                val size = child.length()
                val hash = if (hash &&
                    hashedBytes + size <= MAX_MANIFEST_HASH_BYTES
                ) {
                    hashedBytes += size
                    cachedSha256(child)
                } else {
                    ""
                }
                out.add(
                    WorkspaceFileEntry(
                        path = rel,
                        sizeBytes = size,
                        sha256 = hash,
                        modifiedAtMs = child.lastModified(),
                    ),
                )
            }
        }
        return out.sortedBy { it.path } to truncated
    }

    /** Full serialisable snapshot of this chat (Firestore sync unit). */
    fun snapshot(
        sessionId: String,
        includeFileManifest: Boolean = true,
        ownerUidHash: String? = null,
    ): ChatWorkspaceSnapshot {
        val manifest = if (includeFileManifest) {
            fileManifestHashed(sessionId, ownerUidHash)
        } else {
            emptyList<WorkspaceFileEntry>() to false
        }
        return synchronized(LOCK) {
        if (!readableByLocked(sessionId, ownerUidHash)) {
            return ChatWorkspaceSnapshot(
                sessionId = sessionId, updatedAtMs = 0L,
            )
        }
        val state = readStateLocked(sessionId)
        val activity = readActivityLocked(sessionId)
        val subagents = readSubagentsLocked(sessionId)
        val notes = readNotesLocked(sessionId)
        ChatWorkspaceSnapshot(
            sessionId = sessionId,
            // Content stamp, not "now": a snapshot must not always
            // look newest, or applySnapshot's freshness guard is moot.
            updatedAtMs = maxOf(
                state.updatedAtMs,
                state.ui.updatedAtMs,
                state.notesUpdatedAtMs,
                // Checkpoint stamp excluded: lifecycle noise must
                // not poison freshness (pass 2 H7 / pass 3 M5).
                notes.maxOfOrNull { it.updatedAtMs } ?: 0L,
                activity.maxOfOrNull {
                    maxOf(it.finishedAtMs ?: 0L, it.startedAtMs ?: 0L)
                } ?: 0L,
                subagents.maxOfOrNull {
                    maxOf(it.finishedAtMs ?: 0L, it.startedAtMs ?: 0L)
                } ?: 0L,
            ),
            ui = state.ui,
            turnState = state.turnState,
            checkpoint = state.checkpoint,
            activity = activity,
            subagents = subagents,
            memoryNotes = notes,
            files = manifest.first,
            filesTruncated = manifest.second,
        )
        }
    }

    /**
     * Restore a snapshot into ITS OWN chat. A snapshot stamped for a
     * different session is refused outright. A restored turn is never
     * live, so `running` rows land as `interrupted`. Project file
     * contents are not touched here (manifest only); sync writes them
     * via [restoreProjectFile]. Returns the normalised snapshot stored.
     */
    fun applySnapshot(snapshot: ChatWorkspaceSnapshot): ChatWorkspaceSnapshot {
        // Pre-ensure OUTSIDE the lock (pass 5 L5): a legacy project
        // copy must not run under the global lock via the outer
        // synchronized below.
        if (snapshot.sessionId.isNotBlank() &&
            !isDeleted(snapshot.sessionId)
        ) {
            runCatching { ensureWorkspace(snapshot.sessionId) }
        }
        return synchronized(LOCK) {
            require(snapshot.sessionId.isNotBlank()) { "snapshot.sessionId blank" }
            val tombstoneAt = readDeletedLocked()[snapshot.sessionId] ?: 0L
            if (tombstoneAt > 0L && snapshot.updatedAtMs <= tombstoneAt) {
                // Deleted after this snapshot was taken: stay deleted.
                return ChatWorkspaceSnapshot(
                    sessionId = snapshot.sessionId, updatedAtMs = 0L,
                    files = snapshot.files,
                    filesTruncated = snapshot.filesTruncated,
                )
            }
            val local = snapshot(
                snapshot.sessionId, includeFileManifest = false,
            )
            val localEmpty = local.ui.draft.isEmpty() &&
                local.memoryNotes.isEmpty() && local.activity.isEmpty() &&
                local.subagents.isEmpty() && local.checkpoint == null
            // Slice J pending-apply marker: a crash after some
            // slices landed (notes stamped at the snapshot stamp)
            // makes local look EQUAL to the snapshot, and the
            // equal-stamp guard below refused the re-apply forever,
            // cementing a partial apply. A marker naming this exact
            // stamp re-applies — unless a genuine local edit landed
            // after the partial apply and must win. The guard checks
            // EVERY stamp component, not just state.updatedAtMs
            // (re-audit B3): a note edit stamps notesUpdatedAtMs and
            // the note itself while preserving state.updatedAtMs,
            // and activity/subagent/checkpoint writes stamp only
            // their own rows, so the state stamp alone let a
            // re-apply overwrite those edits. Each component is
            // compared against the newest stamp that component
            // could legitimately carry from the snapshot itself, so
            // slices that already landed never block the re-apply.
            // An unreadable state file fails closed (no re-apply).
            val pendingStamp = readApplyPendingLocked(snapshot.sessionId)
            val snapshotStamp = clampFutureStamp(snapshot.updatedAtMs)
            val localState = runCatching {
                readStateLocked(snapshot.sessionId)
            }.getOrNull()
            fun componentCeiling(stamp: Long): Long =
                maxOf(snapshotStamp, stamp)
            val editedAfterPartialApply = localState == null ||
                localState.updatedAtMs > snapshotStamp ||
                localState.notesUpdatedAtMs > snapshotStamp ||
                localState.ui.updatedAtMs > componentCeiling(
                    clampFutureStamp(snapshot.ui.updatedAtMs),
                ) ||
                (localState.checkpoint?.updatedAtMs ?: 0L) >
                componentCeiling(
                    clampFutureStamp(
                        snapshot.checkpoint?.updatedAtMs ?: 0L,
                    ),
                ) ||
                local.memoryNotes.any {
                    it.updatedAtMs > componentCeiling(
                        clampFutureStamp(
                            snapshot.memoryNotes.maxOfOrNull { note ->
                                note.updatedAtMs
                            } ?: 0L,
                        ),
                    )
                } ||
                local.activity.any {
                    maxOf(it.finishedAtMs ?: 0L, it.startedAtMs ?: 0L) >
                        componentCeiling(
                            clampFutureStamp(
                                snapshot.activity.maxOfOrNull { entry ->
                                    maxOf(
                                        entry.finishedAtMs ?: 0L,
                                        entry.startedAtMs ?: 0L,
                                    )
                                } ?: 0L,
                            ),
                        )
                } ||
                local.subagents.any {
                    maxOf(it.finishedAtMs ?: 0L, it.startedAtMs ?: 0L) >
                        componentCeiling(
                            clampFutureStamp(
                                snapshot.subagents.maxOfOrNull { slice ->
                                    maxOf(
                                        slice.finishedAtMs ?: 0L,
                                        slice.startedAtMs ?: 0L,
                                    )
                                } ?: 0L,
                            ),
                        )
                }
            val pendingReapply = pendingStamp != null &&
                pendingStamp == snapshotStamp &&
                !editedAfterPartialApply
            if (!localEmpty && !pendingReapply &&
                snapshot.updatedAtMs <= local.updatedAtMs
            ) {
                // Stale, equal-stamp, or stamp-0 legacy snapshot must
                // not overwrite newer local state (pass 3 M5). An
                // empty local workspace still accepts any snapshot.
                return local.copy(
                    files = snapshot.files,
                    filesTruncated = snapshot.filesTruncated,
                )
            }
            // Slices land inside withRevive: the tombstone clears
            // only after every slice + state write succeeds (H8).
            return withRevive(snapshot.sessionId) {
            ensureWorkspace(snapshot.sessionId, reviveDeleted = tombstoneAt > 0L)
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
            // Pending marker FIRST (slice J), slices next, state
            // file as the commit, marker cleared LAST: a crash
            // anywhere leaves the marker, so the equal-stamp
            // re-apply above completes the partial apply instead
            // of refusing it forever.
            writeJsonAtomic(
                File(metaDir(snapshot.sessionId), APPLY_PENDING_FILE),
                linkedMapOf<String, Any?>(
                    "sessionId" to snapshot.sessionId,
                    "updatedAtMs" to clampFutureStamp(snapshot.updatedAtMs),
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
            writeNotesLocked(
                snapshot.sessionId,
                snapshot.memoryNotes.map {
                    it.copy(
                        createdAtMs = clampFutureStamp(it.createdAtMs),
                        updatedAtMs = clampFutureStamp(it.updatedAtMs),
                    )
                },
                // Parity chat H4: stamp the notes slice at the
                // SNAPSHOT stamp, never now — a crash before the
                // final commit-marker write must not cement this
                // partial apply as newest and refuse the re-apply.
                stampMs = clampFutureStamp(snapshot.updatedAtMs),
            )
            writeStateLocked(
                snapshot.sessionId,
                StoredState(
                    ui = cleanUi(snapshot.ui),
                    turnState = turnState,
                    checkpoint = checkpoint,
                    notesUpdatedAtMs = clampFutureStamp(
                        snapshot.updatedAtMs,
                    ),
                ),
                stampMs = clampFutureStamp(snapshot.updatedAtMs),
            )
            // Commit landed: clear the pending marker. Failure
            // leaves it for an idempotent equal re-apply.
            runCatching {
                val marker = File(
                    metaDir(snapshot.sessionId), APPLY_PENDING_FILE,
                )
                if (marker.delete()) fsyncDir(marker.parentFile)
            }
            snapshot(snapshot.sessionId, includeFileManifest = false)
                .copy(
                    files = snapshot.files,
                    filesTruncated = snapshot.filesTruncated,
                )
            }
        }
    }

    /** Stamp of an interrupted [applySnapshot], or null (slice J). */
    private fun readApplyPendingLocked(sessionId: String): Long? {
        val lexical = stemDir(workspacesRoot, sessionId)
        if (Files.isSymbolicLink(lexical.toPath())) return null
        val marker = File(lexical, APPLY_PENDING_FILE)
        if (!marker.isFile) return null
        val map = readJsonMapNoQuarantine(marker) ?: return null
        if (map.str("sessionId") != sessionId) return null
        return map.longOrNull("updatedAtMs")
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
            if (isDeletedLocked(sessionId)) continue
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
                    stampMs = state.updatedAtMs,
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
                if (session.isRunning && session.id !in liveSessionIds &&
                    !sessions.isDeleted(session.id)
                ) {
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
    fun migrateLegacySharedProject(targetSessionId: String): MigrationOutcome {
        ensureWorkspace(targetSessionId)
        // Claim under the lock, copy outside it (pass 4 M6), so a
        // 100 MB migration cannot block every chat's writes. The
        // claim is written first: a crash mid-copy leaves the claim
        // with this chat, and a retry resumes (existing files are
        // never overwritten) instead of another chat adopting it.
        val plan = synchronized(LOCK) {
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
            // Claimed by THIS chat + partial target = crash mid-copy:
            // resume (copy never overwrites) instead of stranding a
            // permanently partial project (pass 5 L5).
            if (claimedBy == null && hasFiles(target)) {
                return MigrationOutcome(MigrationResult.TARGET_NOT_EMPTY)
            }
            writeClaimsLocked(
                claims + (LEGACY_SHARED_PROJECT to targetSessionId),
            )
            legacy to target
        }
        val (files, bytes) = copyTreeLocked(plan.first, plan.second)
        return MigrationOutcome(
            MigrationResult.MIGRATED, files, bytes, targetSessionId,
        )
    }

    /**
     * Claim a pre-workspace sanitised project folder for copying
     * (phase 2 of ensure, outside the lock — M6). Returns the
     * source/target pair, or null when there is nothing safe to
     * adopt. The claim is recorded before the copy starts.
     */
    private fun claimLegacyProjectLocked(
        sessionId: String,
        target: File,
    ): Pair<File, File>? {
        val legacyName = legacyProjectName(sessionId)
        val legacyLexical = File(projectsRoot, legacyName)
        if (Files.isSymbolicLink(legacyLexical.toPath())) return null
        val legacy = legacyLexical.canonicalFile
        if (legacy.path == target.path || !hasFiles(legacy)) {
            return null
        }
        // Resume our own interrupted copy (L5): claim check below
        // decides; an unclaimed non-empty target is refused there.
        val legacyOwner = projectMarkerOwner(legacy)
        if (!legacyOwner.isNullOrBlank() && legacyOwner != sessionId) {
            return null
        }
        // The legacy name is lossy: chat `a/b` maps to `a_b`, which
        // may be chat `a_b`'s LIVE project (pass 3 M6). Adopt only
        // when nothing identifies the folder as another chat's:
        // no workspace marker for the legacy name as an id, and no
        // session row/tombstone for it in the sibling chat store.
        if (legacyName != sessionId) {
            val legacyMeta = stemDir(workspacesRoot, legacyName)
            val markerOwner = if (
                Files.isSymbolicLink(legacyMeta.toPath())
            ) {
                legacyName
            } else {
                readJsonMapNoQuarantine(File(legacyMeta, MARKER_FILE))
                    ?.str("sessionId")
            }
            if (!markerOwner.isNullOrBlank()) return null
            val chatDir = projectsRoot.parentFile?.let { File(it, "chat") }
            if (chatDir != null && chatDir.isDirectory) {
                val sessions = SessionStore(chatDir)
                val known = runCatching {
                    sessions.getSession(legacyName) != null ||
                        sessions.isDeleted(legacyName)
                }.getOrDefault(true)
                if (known) return null
            }
        }
        val claims = readClaimsLocked()
        val claimedBy = claims[legacyName]
        if (claimedBy != null && claimedBy != sessionId) return null
        if (claimedBy == null && hasFiles(target)) return null
        writeClaimsLocked(claims + (legacyName to sessionId))
        return legacy to target
    }

    /** The old ProjectFiles.forProject sanitisation, for adoption only. */
    private fun legacyProjectName(sessionId: String): String =
        sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_').ifEmpty { "default" }

    private fun readClaimsLocked(): Map<String, String> {
        // Strict like tombstones: corrupt claims read as empty
        // would let a second chat adopt the same legacy folder.
        val map = readJsonMapStrict(File(workspacesRoot, CLAIMS_FILE)) { m ->
            m.all { (k, v) ->
                k.isNotBlank() && (v as? String)?.isNotBlank() == true
            }
        } ?: return emptyMap()
        return map.entries.associate { (k, v) -> k to (v as String) }
    }

    private fun writeClaimsLocked(claims: Map<String, String>) {
        writeJsonAtomic(File(workspacesRoot, CLAIMS_FILE), claims, backup = true)
    }

    /** Any real (non-symlink, non-secret) file under [dir]; nofollow. */
    private fun hasFiles(dir: File): Boolean {
        if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) {
            return false
        }
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        var visited = 0
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = ArrayList<File>()
            runCatching {
                Files.newDirectoryStream(current.toPath()).use { stream ->
                    for (path in stream) {
                        children.add(path.toFile())
                        if (children.size > MAX_TREE_NODES) break
                    }
                }
            }
            for (child in children) {
                if (child.name == PROJECT_MARKER_FILE) continue
                if (++visited > MAX_TREE_NODES) return true
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.isDirectory) {
                    if (child.name !in ProjectFiles.SKIPPED_DIRS &&
                        !ProjectFiles.isSecretPath(child.name)
                    ) {
                        stack.addLast(child)
                    }
                } else if (child.isFile &&
                    !ProjectFiles.isSecretPath(child.name)
                ) {
                    return true
                }
            }
        }
        return false
    }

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
            val children = ArrayList<File>()
            runCatching {
                Files.newDirectoryStream(dir.toPath()).use { stream ->
                    for (path in stream) {
                        children.add(path.toFile())
                        if (children.size > MAX_TREE_NODES) break
                    }
                }
            }
            for (child in children) {
                if (child.name == PROJECT_MARKER_FILE) continue
                if (Files.isSymbolicLink(child.toPath())) continue
                val relPath = child.path.removePrefix(source.path)
                    .trimStart(File.separatorChar)
                    .replace(File.separatorChar, '/')
                // Secrets never migrate into another chat (M6).
                if (ProjectFiles.isSecretPath(relPath)) continue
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
                val temp = createTempFileNoFollow(
                    dest.parentFile, ".${dest.name}.tmp-",
                )
                val tmp = temp.file
                try {
                    child.inputStream().use { input ->
                        temp.outputStream().use { output ->
                            input.copyTo(output)
                            output.flush()
                            temp.force()
                        }
                    }
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = false)
                        temp.close()
                        tmp.delete()
                    }
                    files++
                    bytes += child.length()
                } catch (e: IOException) {
                    temp.close()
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
        val updatedAtMs: Long = 0L,
        /** Last notes write incl. deletions (pass 5 M7). */
        val notesUpdatedAtMs: Long = 0L,
    )

    /** Stamp of the last workspace notes write/delete (M7). */
    fun memoryNotesUpdatedAtMs(sessionId: String): Long =
        synchronized(LOCK) {
            if (writeBlockedLocked(sessionId)) 0L
            else readStateLocked(sessionId).notesUpdatedAtMs
        }

    private fun readStateLocked(sessionId: String): StoredState {
        // Strict + backup (pass 5 M5): state.json is the single
        // draft store; corrupt restores .bak or throws, never
        // reads empty and lets the next write wipe draft+checkpoint.
        val m = readJsonMapStrict(File(metaDir(sessionId), STATE_FILE)) { map ->
            (map["ui"] == null || map["ui"] is Map<*, *>) &&
                (map["checkpoint"] == null ||
                    map["checkpoint"] is Map<*, *>) &&
                (map["updatedAtMs"] == null ||
                    map["updatedAtMs"] is Number) &&
                (map["notesUpdatedAtMs"] == null ||
                    map["notesUpdatedAtMs"] is Number) &&
                ((map["ui"] as? Map<*, *>)?.let { ui ->
                    (ui["draft"] == null || ui["draft"] is String) &&
                        (ui["updatedAtMs"] == null ||
                            ui["updatedAtMs"] is Number)
                } ?: true)
        } ?: return StoredState()
        val uiMap = m.obj("ui")
        val cpMap = m.obj("checkpoint")
        return StoredState(
            updatedAtMs = clampFutureStamp(m.long("updatedAtMs")),
            notesUpdatedAtMs = clampFutureStamp(m.long("notesUpdatedAtMs")),
            ui = cleanUi(
                ChatUiState(
                    draft = uiMap?.str("draft") ?: "",
                    draftTruncated = uiMap?.get("draftTruncated") as? Boolean
                        ?: false,
                    mode = enumOr(uiMap?.str("mode") ?: "", AgentMode.CODER),
                    scrollIndex = uiMap?.int("scrollIndex", -1) ?: -1,
                    scrollOffsetPx = uiMap?.int("scrollOffsetPx") ?: 0,
                    previewFile = uiMap?.str("previewFile") ?: "index.html",
                    selectedTab = uiMap?.str("selectedTab") ?: "chat",
                    previewDevice = uiMap?.str("previewDevice") ?: "mobile",
                    updatedAtMs = clampFutureStamp(
                        uiMap?.long("updatedAtMs") ?: 0L,
                    ),
                ),
            ),
            turnState = WorkspaceTurnState.fromWire(m["turnState"] as? String),
            checkpoint = cpMap?.let {
                val owner = it.str("sessionId")
                if (owner.isNotBlank() && owner != sessionId) {
                    null // another chat's checkpoint never surfaces here
                } else {
                    cleanCheckpoint(
                        TurnCheckpoint(
                            sessionId = sessionId,
                            turnId = it.str("turnId"),
                            round = it.int("round"),
                            state = it.str("state")
                                .ifBlank { "interrupted" },
                            updatedAtMs = it.long("updatedAtMs"),
                            partialTextTail = it.str("partialTextTail"),
                        ),
                    )
                }
            },
        )
    }

    /**
     * Write state.json at an explicit [stampMs] (pass 3 M5): local
     * UI edits stamp now; checkpoint lifecycle, pulls and snapshot
     * applies preserve the content stamp so they never look like
     * the newest edit.
     */
    private fun writeStateLocked(
        sessionId: String,
        state: StoredState,
        stampMs: Long = System.currentTimeMillis(),
    ) {
        ensureWorkspace(sessionId)
        writeJsonAtomic(
            File(metaDir(sessionId), STATE_FILE),
            linkedMapOf<String, Any?>(
                "schemaVersion" to ChatWorkspaceSnapshot.SCHEMA_VERSION,
                "sessionId" to sessionId,
                "updatedAtMs" to stampMs,
                "notesUpdatedAtMs" to state.notesUpdatedAtMs,
                "ui" to linkedMapOf<String, Any?>(
                    "draft" to state.ui.draft,
                    "draftTruncated" to state.ui.draftTruncated,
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
            backup = true,
        )
    }

    // ------------------------------------------------------------------- IO

    /**
     * Parse without quarantining: marker evidence must survive a
     * corrupt read, or the next call would claim/delete the folder
     * as if it were unowned (pass 3 H5/H8).
     */
    private fun readJsonMapNoQuarantine(file: File): Map<String, Any?>? {
        val text = runCatching { readFileTextOrNull(file) }.getOrNull()
            ?: return null
        if (text.isBlank()) return null
        return Json.parseObjectOrNull(text)
    }

    private fun readJsonMap(file: File): Map<String, Any?>? {
        // Oversized = corrupt for these capped slices: quarantine
        // (rename, no copy) instead of loading it whole (H1).
        if (file.isFile && file.length() > MAX_STORE_FILE_BYTES) {
            quarantine(file)
            return null
        }
        val text = readFileTextOrNull(file) ?: return null
        if (text.isBlank()) {
            quarantine(file)
            return null
        }
        val parsed = Json.parseObjectOrNull(text)
        if (parsed == null) quarantine(file)
        return parsed
    }

    /**
     * Strict map read for tombstones/claims (pass 3 C3): absent =
     * null; corrupt restores from `<name>.bak` or throws, never
     * reads as empty.
     */
    private fun readJsonMapStrict(
        file: File,
        valid: (Map<String, Any?>) -> Boolean = { true },
    ): Map<String, Any?>? {
        // Absent primary / directory in place (pass 5 L1) still
        // restores a good committed .bak.
        val text = runCatching { readFileTextOrNull(file) }.getOrNull()
        if (text != null && text.isNotBlank()) {
            Json.parseObjectOrNull(text)?.takeIf(valid)?.let { return it }
        }
        restoreBackupText(file)?.let { backupText ->
            Json.parseObjectOrNull(backupText)?.takeIf(valid)?.let { parsed ->
                quarantineCopy(file)
                if (file.isDirectory &&
                    (!file.list().isNullOrEmpty() || !file.delete())
                ) {
                    throw IOException(
                        "Corrupt store file ${file.name}; cannot restore.",
                    )
                }
                writeBytesAtomic(
                    file, backupText.toByteArray(Charsets.UTF_8),
                )
                return parsed
            }
        }
        if (text == null && !file.exists()) return null
        quarantineCopy(file)
        throw IOException(
            "Corrupt store file ${file.name} and no good backup; " +
                "refusing to treat it as empty.",
        )
    }

    /**
     * Committed .bak text or null (pass 5 M1): the backup is
     * written before the primary, so only a backup whose hash
     * matches the .gen commit marker (written after the primary
     * lands) may restore. No marker = legacy file, allowed once.
     */
    private fun restoreBackupText(file: File): String? {
        val backup = File(file.parentFile, file.name + BACKUP_SUFFIX)
        val backupText = runCatching { readFileTextOrNull(backup) }
            .getOrNull()
        if (backupText.isNullOrBlank()) return null
        val gen = File(file.parentFile, file.name + GEN_SUFFIX)
        if (gen.isFile) {
            if (gen.length() > 4_096L) return null
            val committed = runCatching { gen.readText().trim() }
                .getOrNull()
            val hash = MessageDigest.getInstance("SHA-256")
                .digest(backupText.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            if (committed != hash) return null
        }
        return backupText
    }

    private fun readJsonList(file: File): List<Map<String, Any?>>? {
        // Strict entry shapes + backup (pass 5 M5): [1,2,3] is
        // corrupt, not empty notes the next write cements.
        fun parse(text: String): List<Map<String, Any?>>? {
            if (text.isBlank()) return null
            val array = Json.parseOrNull(text)?.asArray() ?: return null
            val items = array.items.map { it.toPlain() }
            if (items.any { it !is Map<*, *> }) return null
            @Suppress("UNCHECKED_CAST")
            return items as List<Map<String, Any?>>
        }
        val text = runCatching { readFileTextOrNull(file) }.getOrNull()
        if (text != null) parse(text)?.let { return it }
        restoreBackupText(file)?.let { backupText ->
            parse(backupText)?.let { parsed ->
                quarantineCopy(file)
                if (file.isDirectory &&
                    (!file.list().isNullOrEmpty() || !file.delete())
                ) {
                    throw IOException(
                        "Corrupt store file ${file.name}; cannot restore.",
                    )
                }
                writeBytesAtomic(
                    file, backupText.toByteArray(Charsets.UTF_8),
                )
                return parsed
            }
        }
        if (text == null && !file.exists()) return null
        quarantineCopy(file)
        throw IOException(
            "Corrupt store file ${file.name} and no good backup; " +
                "refusing to treat it as empty.",
        )
    }

    /**
     * File text, or null when missing. Exists-but-unreadable throws
     * [IOException]: a transient read error must fail the operation,
     * never read as "empty" and let the next write wipe the slice.
     */
    private fun readFileTextOrNull(file: File): String? {
        if (!file.exists()) return null
        if (!file.isFile) throw IOException("Not a readable file: ${file.name}")
        // Length-check BEFORE readText (memory/OOM H1): every
        // workspace slice is field-capped far below this bound,
        // so anything larger is corrupt and must not be loaded
        // whole. Callers fail closed / restore from .bak.
        if (file.length() > MAX_STORE_FILE_BYTES) {
            throw IOException(
                "Store file ${file.name} too large " +
                    "(${file.length()} bytes, max $MAX_STORE_FILE_BYTES).",
            )
        }
        return file.readText(Charsets.UTF_8)
    }

    /**
     * Corrupt state is moved aside (capped per file, oldest pruned),
     * never fatal. Rename failure deletes it rather than
     * re-quarantining the same corrupt file on every call.
     */
    private fun quarantine(file: File) {
        val parent = file.parentFile ?: return
        if (!file.exists()) return
        val moved = runCatching {
            file.renameTo(
                File(
                    parent,
                    "${file.name}.corrupt-${System.currentTimeMillis()}" +
                        "-${System.nanoTime()}",
                ),
            )
        }.getOrDefault(false)
        if (!moved) runCatching { file.delete() }
        pruneQuarantine(parent, file.name)
    }

    /** Copy (never move) a corrupt strict file aside; see C2. */
    private fun quarantineCopy(file: File) {
        val parent = file.parentFile ?: return
        if (!file.isFile) return
        if (file.length() > MAX_STORE_FILE_BYTES) return
        val existing = parent.listFiles()?.any {
            it.name.startsWith("${file.name}.corrupt-") &&
                it.length() == file.length() &&
                it.lastModified() >= file.lastModified()
        } == true
        if (!existing) {
            runCatching {
                file.copyTo(
                    File(
                        parent,
                        "${file.name}.corrupt-${System.currentTimeMillis()}" +
                            "-${System.nanoTime()}",
                    ),
                )
            }
        }
        pruneQuarantine(parent, file.name)
    }

    /** Per-file + age + per-folder caps (pass 4 L3). */
    private fun pruneQuarantine(parent: File, baseName: String) {
        val all = parent.listFiles()
            ?.filter { it.name.contains(".corrupt-") }
            ?.sortedBy { it.lastModified() } ?: return
        val cutoff = System.currentTimeMillis() - QUARANTINE_MAX_AGE_MS
        for (old in all) {
            if (old.lastModified() in 1 until cutoff) {
                runCatching { old.delete() }
            }
        }
        all.filter {
            it.name.startsWith("$baseName.corrupt-") && it.exists()
        }.dropLast(MAX_QUARANTINE_FILES).forEach {
            runCatching { it.delete() }
        }
        all.filter { it.exists() }
            .dropLast(MAX_QUARANTINE_TOTAL).forEach {
                runCatching { it.delete() }
            }
    }

    /**
     * Atomic + durable write: temp file in the same folder, fsync,
     * rename over the target, fsync the folder. A crash at any point
     * leaves the old or the new contents — never a torn file — which
     * is what makes state survive app kill and phone restart.
     */
    private fun writeJsonAtomic(
        file: File,
        value: Any?,
        backup: Boolean = false,
    ) {
        val bytes = Json.stringify(value).toByteArray(Charsets.UTF_8)
        if (backup) {
            // Backup first, primary second, .gen commit marker LAST
            // (pass 5 M1): an uncommitted backup generation (kill
            // between writes) is never restored over a later
            // corruption.
            writeBytesAtomic(
                File(file.parentFile, file.name + BACKUP_SUFFIX), bytes,
            )
            writeBytesAtomic(file, bytes)
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            writeBytesAtomic(
                File(file.parentFile, file.name + GEN_SUFFIX),
                hash.toByteArray(Charsets.UTF_8),
            )
        } else {
            writeBytesAtomic(file, bytes)
        }
    }

    private fun writeBytesAtomic(file: File, bytes: ByteArray) {
        val parent = file.parentFile ?: throw IOException("No parent for $file")
        if (!parent.exists()) parent.mkdirs()
        val temp = createTempFileNoFollow(parent, ".${file.name}.tmp-")
        val tmp = temp.file
        try {
            temp.writeBytes(bytes)
            temp.close()
            if (!tmp.renameTo(file)) {
                // Rename-over refused: move-replace, never truncate
                // the live file in place.
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            fsyncDir(parent)
        } catch (e: IOException) {
            temp.close()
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
        // Iterative post-order (pass 3 H9): deep trees cannot
        // overflow the stack; symlinks are unlinked, never followed.
        if (Files.isSymbolicLink(file.toPath()) || !file.isDirectory) {
            return file.delete()
        }
        var ok = true
        val stack = ArrayDeque<Pair<File, Boolean>>()
        stack.addLast(file to false)
        while (stack.isNotEmpty()) {
            val (current, expanded) = stack.removeLast()
            if (Files.isSymbolicLink(current.toPath()) ||
                !current.isDirectory
            ) {
                if (!current.delete()) ok = false
                continue
            }
            if (!expanded) {
                stack.addLast(current to true)
                runCatching {
                    Files.newDirectoryStream(current.toPath()).use { stream ->
                        for (path in stream) {
                            stack.addLast(path.toFile() to false)
                        }
                    }
                }
            } else if (!current.delete()) {
                ok = false
            }
        }
        return ok
    }

    /** SHA-256 with a size+mtime cache: snapshots stop rehashing all. */
    private fun cachedSha256(file: File): String {
        val size = file.length()
        val modified = file.lastModified()
        // Identity (inode/fileKey) in the key: a replaced file with
        // the same size+mtime must not serve a stale hash (M7).
        val identity = runCatching {
            Files.readAttributes(
                file.toPath(),
                java.nio.file.attribute.BasicFileAttributes::class.java,
            ).fileKey()?.toString() ?: ""
        }.getOrDefault("")
        // No file identity (pass 4 L1): never serve/store a
        // path+size+mtime cache entry — a replaced file with the
        // same size+mtime would get a stale hash.
        if (identity.isEmpty()) {
            return runCatching { sha256Hex(file) }.getOrDefault("")
        }
        val key = file.path + "|" + identity
        MANIFEST_HASH_CACHE[key]?.let { (cachedSize, cachedModified, hash) ->
            if (cachedSize == size && cachedModified == modified) return hash
        }
        val hash = runCatching { sha256Hex(file) }.getOrDefault("")
        if (hash.isNotEmpty()) {
            if (MANIFEST_HASH_CACHE.size > MAX_MANIFEST_CACHE_ENTRIES) {
                MANIFEST_HASH_CACHE.clear()
            }
            MANIFEST_HASH_CACHE[key] = Triple(size, modified, hash)
        }
        return hash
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
        private const val APPLY_PENDING_FILE = "apply-pending.json"
        private const val ACTIVITY_FILE = "activity.json"
        private const val SUBAGENTS_FILE = "subagents.json"
        private const val MEMORY_FILE = "memory-notes.json"
        private const val ACTIVE_FILE = "active.json"
        private const val CLAIMS_FILE = "claims.json"
        private const val DELETED_FILE = "deleted-workspaces.json"
        private const val MAX_QUARANTINE_FILES = 3
        private const val MAX_QUARANTINE_TOTAL = 12
        private const val QUARANTINE_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000

        /** Hard read bound for workspace JSON slices (H1). */
        private const val MAX_STORE_FILE_BYTES = 4L * 1024L * 1024L
        private const val MAX_MANIFEST_CHILDREN = 20_000
        private const val STALE_TRASH_MS = 10L * 60 * 1000
        const val PROJECT_MARKER_FILE = ".chat-workspace-owner.json"

        /** Revive refcounts; guarded by [LOCK] (pass 5 H8). */
        private val revivingCounts = HashMap<String, Int>()
        private val revivingThreadLocal =
            ThreadLocal.withInitial { HashMap<String, Int>() }
        /** Per-chat delete generation; guarded by [LOCK]. */
        private val deleteGenerations = HashMap<String, Long>()
        private const val MAX_MANIFEST_CACHE_ENTRIES = 4_000

        private val MANIFEST_HASH_CACHE =
            ConcurrentHashMap<String, Triple<Long, Long, String>>()
        private const val LEGACY_SHARED_PROJECT = "current"

        const val MAX_DRAFT_CHARS = 50_000
        const val MAX_DRAFT_BYTES = 60_000
        private const val BACKUP_SUFFIX = ".bak"
        private const val GEN_SUFFIX = ".gen"
        private const val FOREIGN_OWNER = "foreign-or-corrupt-marker"
        private const val MAX_MANIFEST_DIRS = 2_000
        private const val MAX_MANIFEST_HASH_BYTES = 50L * 1024 * 1024
        private const val MAX_TREE_NODES = 100_000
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
            // `h~` prefix + 16 hash bytes (pass 4 H6/L1): a verbatim
            // safe id can never contain `~`, so no crafted safe id
            // can collide with a hashed stem and share a project.
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(sessionId.toByteArray(Charsets.UTF_8))
            val prefix = safe.trim('_').take(24).ifEmpty { "chat" }
            return "h~" + prefix + "-" +
                digest.take(16).joinToString("") { "%02x".format(it) }
        }

        /** Pre-pass-4 stem (8 hash bytes, no prefix); migration only. */
        fun legacyStemFor(sessionId: String): String {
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
            return prefix + "-" +
                digest.take(8).joinToString("") { "%02x".format(it) }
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
    private val lazyFiles: ProjectFiles by lazy { ProjectFiles(projectDir) }

    /**
     * Guarded file access rooted at this chat's project only.
     * Throws after the workspace was deleted, instead of the
     * ProjectFiles constructor recreating the project folder.
     */
    val files: ProjectFiles
        get() {
            check(!store.isDeleted(sessionId)) {
                "Workspace for this chat was deleted."
            }
            // Re-resolve: throws if the stem was replaced by a
            // symlink to another chat after ensure (H5).
            store.projectDir(sessionId)
            return lazyFiles
        }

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
    fun stagingDir(runId: String): File {
        check(!store.isDeleted(sessionId)) {
            "Workspace for this chat was deleted."
        }
        return File(metaDir, "staging/${ChatWorkspaceStore.stemFor(runId)}")
            .apply { mkdirs() }
    }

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
