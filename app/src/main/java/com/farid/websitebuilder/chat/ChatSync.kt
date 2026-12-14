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
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Per-chat Firestore sync (local-first) for signed-in users.
 *
 * Cloud layout — the `nexus_users/{uid}` doc itself is never written
 * (site invariant, same as auth/FirestoreSync); everything lives under it:
 *
 * ```
 * nexus_users/{uid}/chats/{chatId}                 main doc (commit marker)
 * nexus_users/{uid}/chats/{chatId}/chunks/m-000000 message chunks, oldest first
 * ```
 *
 * The main doc carries chat metadata (title/mode/timestamps/preview),
 * the activity summary, memory notes, the turn checkpoint and the
 * project-file *manifest* (path/size/mtime only — file contents and
 * attachment bytes never leave the device; a restored chat knows what
 * files existed, it does not get the files back). Messages live in
 * chunk docs because Firestore caps one document at 1 MiB: each chunk
 * is a JSON string of whole messages sized well under that cap (see
 * [ChatSyncCodec.MAX_CHUNK_BYTES]), and a single oversized message is
 * truncated with an explicit marker in the cloud copy only — the full
 * text stays in the local [SessionStore].
 *
 * Conventions mirror auth/FirestoreSync: `ownerUid` + `schemaVersion`
 * + `updatedAtMs` on every doc, a doc stamped for another uid reads as
 * not-found, merge-write on the main doc, 15 s timeouts, and graceful
 * failure everywhere — unconfigured Firebase, signed-out, offline and
 * permission errors come back as [ChatSyncOutcome.Unavailable] /
 * [ChatSyncOutcome.Failed] / [ChatSyncOutcome.Queued], never as a
 * throw, and never block chat. Nothing here logs: chat content is the
 * user's, and no token/key ever passes through this class.
 *
 * Conflict rule is last-write-wins on `updatedAtMs` (the newest of the
 * session row, the local sidecar state and the checkpoint). One guard
 * softens it: when the cloud copy is known-truncated (oversized
 * message or dropped older messages) a pull unions messages by id
 * instead of replacing, so a full local history is never destroyed by
 * its own truncated cloud copy.
 *
 * Offline queue: Firestore Android persistence is on by default; this
 * class also tries to set it explicitly (best-effort — the settings
 * call throws once Firestore has started, which is caught). Writes
 * made offline are queued by Firestore and land when connectivity
 * returns; a write that is not server-acknowledged within the timeout
 * reports [ChatSyncOutcome.Queued], not failure.
 *
 * Account safety: once a chat has synced under one account, the local
 * sidecar remembers a hash of that uid and the chat is never pushed to
 * a different account. Chats created signed-out (never synced) are
 * adopted by the first account that syncs them.
 *
 * ## Hook lines (callers; MainActivity is intentionally not edited here)
 *
 * ```kotlin
 * // App or MainActivity, once:
 * private val chatSync by lazy { ChatSync(this) }
 *
 * // After sign-in succeeds / AuthState.SignedIn is observed, and on
 * // app start when already signed in (restore on a new device):
 * lifecycleScope.launch {
 *     chatSync.restoreAll()          // then refresh the drawer/session list
 *     chatSync.scheduleSyncAll()     // push anything local-only / newer
 * }
 *
 * // After a turn finishes, a rename, or any local chat mutation:
 * chatSync.markDirty(sessionId)      // debounced; safe to call per token
 *
 * // Memory notes / activity lines have no other store yet:
 * chatSync.setMemoryNotes(sessionId, notes)
 * chatSync.recordActivity(sessionId, listOf("coder: 3 files written"))
 *
 * // Chat deleted in the UI — ONE call, after cancelling the chat's
 * // turn/pending-turn/checkpoint in the UI layer. It tombstones
 * // locally first (late turn writes are dropped), deletes the
 * // session, workspace/project files and sidecar content, then
 * // pushes the cloud tombstone. Never delete via SessionStore alone
 * // (that now tombstones locally too, but leaves workspace files):
 * lifecycleScope.launch { chatSync.deleteChat(sessionId) }
 *
 * // Per-chat draft: save on text change (debounced) + chat switch,
 * // restore on chat open — never one global draft pref:
 * workspaceStore.patchUiState(sessionId, draft = text)
 * val draft = workspaceStore.uiState(sessionId).draft
 *
 * // Drawer: hide other accounts' chats after an account switch:
 * val visible = sessionStore.listSessionsForOwner(chatSync.currentOwnerHash())
 *
 * // Before sign-out, while the uid is still valid:
 * lifecycleScope.launch { chatSync.flushAll() }  // then AuthManager.signOut()
 * chatSync.cancelPending()                       // after sign-out
 * ```
 *
 * Firestore rules must allow the owner everything under
 * `nexus_users/{uid}/chats/` (chat docs and their chunk subdocs)
 * (read/write when `request.auth.uid == uid`); without that rule every
 * call here fails gracefully and chats stay local-only.
 */

/** One durable per-chat memory note (no other store exists yet). */
data class ChatMemoryNote(
    val id: String = "note-" + UUID.randomUUID().toString(),
    val text: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    /** Where the note came from: "user", "agent", "summary", … */
    val source: String = "user",
)

/** Compact, syncable summary of what happened in a chat. */
data class ChatActivitySummary(
    val messageCount: Int = 0,
    val userMessageCount: Int = 0,
    val assistantMessageCount: Int = 0,
    val toolCallCount: Int = 0,
    val toolCallsByStatus: Map<String, Int> = emptyMap(),
    /** Most-used tool names first, capped. */
    val topTools: List<String> = emptyList(),
    val lastToolName: String = "",
    val lastActivityAtMs: Long = 0L,
    val totalToolDurationMs: Long = 0L,
    /** Caller-supplied human lines (e.g. subagent slice summaries). */
    val lines: List<String> = emptyList(),
)

/** One project file as synced: manifest only, contents stay local. */
data class ChatFileManifestEntry(
    val path: String,
    val isDirectory: Boolean = false,
    val sizeBytes: Long = 0L,
    val modifiedAtMs: Long = 0L,
)

/** Everything that syncs for one chat, as built locally or restored. */
data class ChatSnapshot(
    val session: Session,
    val messages: List<ChatMessage> = emptyList(),
    val activity: ChatActivitySummary = ChatActivitySummary(),
    val memoryNotes: List<ChatMemoryNote> = emptyList(),
    val checkpoint: TurnCheckpoint? = null,
    val fileManifest: List<ChatFileManifestEntry> = emptyList(),
    /** Last-write-wins key. */
    val updatedAtMs: Long = session.updatedAtMs,
    val deleted: Boolean = false,
    /** Messages whose cloud copy was truncated to fit the doc cap. */
    val truncatedMessageCount: Int = 0,
    /** Oldest messages left out of the cloud copy entirely (size cap). */
    val droppedOlderMessageCount: Int = 0,
    /** Message chunk docs in the cloud copy (0 for a local snapshot). */
    val chunkCount: Int = 0,
    /** Hash of the cloud chunk JSONs; verified before any pull applies. */
    val contentHash: String = "",
    /** Per-chat draft/scroll/tab/mode, when the workspace has one. */
    val workspaceUi: ChatUiState? = null,
)

/** Outcome of one chat sync. Never an exception. */
sealed interface ChatSyncOutcome {
    data class Pushed(
        val chatId: String,
        val updatedAtMs: Long,
        val chunkCount: Int,
        val truncatedMessageCount: Int = 0,
        val droppedOlderMessageCount: Int = 0,
    ) : ChatSyncOutcome

    /** Cloud copy was newer and has been applied to the local store. */
    data class Pulled(val snapshot: ChatSnapshot) : ChatSyncOutcome

    data class UpToDate(val chatId: String, val updatedAtMs: Long) : ChatSyncOutcome

    /** A newer cloud tombstone deleted the local chat. */
    data class DeletedLocally(val chatId: String) : ChatSyncOutcome

    /** Tombstone written (or queued offline) for a local deletion. */
    data class TombstonePushed(val chatId: String, val updatedAtMs: Long) : ChatSyncOutcome

    /**
     * Write handed to Firestore's offline queue but not acknowledged
     * within the timeout. It lands when connectivity returns; the
     * `updatedAtMs` stamp travels with it, so LWW stays correct.
     */
    data class Queued(val chatId: String, val updatedAtMs: Long) : ChatSyncOutcome

    /** Sync cannot run: Firebase unconfigured, signed out, wrong account. */
    data class Unavailable(val reason: String) : ChatSyncOutcome

    data class Failed(val chatId: String?, val message: String) : ChatSyncOutcome
}

/** Aggregate result of [ChatSync.restoreAll]. */
data class ChatRestoreResult(
    val restoredChatIds: List<String> = emptyList(),
    val pushedChatIds: List<String> = emptyList(),
    val deletedChatIds: List<String> = emptyList(),
    val upToDateCount: Int = 0,
    val failures: List<String> = emptyList(),
    val unavailableReason: String? = null,
)

/** Coarse sync status for a settings/drawer indicator. */
sealed interface ChatSyncStatus {
    data object Idle : ChatSyncStatus
    data class Syncing(val chatId: String?) : ChatSyncStatus
    data class Synced(val atMs: Long) : ChatSyncStatus
    data class Queued(val chatId: String) : ChatSyncStatus
    data class Failed(val message: String) : ChatSyncStatus
    data class Unavailable(val reason: String) : ChatSyncStatus
}

class ChatSync(
    context: Context,
    private val sessions: SessionStore = SessionStore(context),
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val uidProvider: () -> String? = { currentFirebaseUid() },
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
) {
    private val appContext: Context = context.applicationContext
    private val localState = ChatSyncLocalState(File(appContext.filesDir, "chat-sync"))
    private val workspaces = ChatWorkspaceStore(appContext)

    /** Owner hash of the signed-in account, for drawer filtering. */
    fun currentOwnerHash(): String? = cleanUid()?.let { uidHash(it) }

    /** True when [chatId] is tombstoned locally with no live row. */
    fun isDeletedLocally(chatId: String): Boolean =
        sessions.getSession(chatId) == null &&
            (sessions.deletedAtMs(chatId) > 0L ||
                localState.get(chatId).deletedAtMs > 0L)

    private val _status = MutableStateFlow<ChatSyncStatus>(ChatSyncStatus.Idle)
    val status: StateFlow<ChatSyncStatus> = _status.asStateFlow()

    /** True when Firebase initialised in this build (google-services.json). */
    val isAvailable: Boolean
        get() {
            if (FirebaseApp.getApps(appContext).isEmpty()) {
                runCatching { FirebaseApp.initializeApp(appContext) }
            }
            return FirebaseApp.getApps(appContext).isNotEmpty()
        }

    @Volatile
    private var persistenceEnsured = false

    /**
     * Firestore handle with offline persistence explicitly enabled.
     * Persistence is already the Android default; setting it throws
     * once Firestore has served any request, so this is best-effort
     * and a throw simply means "already started with defaults".
     */
    private fun firestore(): FirebaseFirestore {
        val db = FirebaseFirestore.getInstance()
        if (!persistenceEnsured) {
            persistenceEnsured = true
            runCatching {
                db.firestoreSettings = FirebaseFirestoreSettings.Builder()
                    .setPersistenceEnabled(true)
                    .setCacheSizeBytes(MAX_CACHE_BYTES)
                    .build()
            }
        }
        return db
    }

    // ---------------------------------------------------------- local-first

    /**
     * Memory notes for [chatId]. The per-chat workspace is the
     * primary store (it feeds the prompt); the sidecar is the sync
     * mirror / fallback for chats with no workspace yet.
     */
    fun memoryNotes(chatId: String): List<ChatMemoryNote> {
        if (workspaces.workspaceExists(chatId)) {
            val notes = workspaces.memoryNotes(chatId)
            if (notes.isNotEmpty()) {
                return notes.map {
                    ChatMemoryNote(
                        id = it.id, text = it.text,
                        createdAtMs = it.createdAtMs,
                        updatedAtMs = it.updatedAtMs, source = it.source,
                    )
                }
            }
        }
        return localState.get(chatId).memoryNotes
    }

    /**
     * Replace [chatId]'s memory notes locally (immediately durable)
     * and schedule a debounced cloud push. Works signed-out; the
     * notes ride along on the first sync after sign-in.
     */
    fun setMemoryNotes(chatId: String, notes: List<ChatMemoryNote>) {
        if (isDeletedLocally(chatId)) return
        localState.update(chatId) {
            it.copy(memoryNotes = notes, updatedAtMs = System.currentTimeMillis())
        }
        // Mirror into the workspace (primary store) when one exists;
        // never create a workspace just to hold notes.
        if (workspaces.workspaceExists(chatId)) {
            runCatching {
                workspaces.replaceMemoryNotes(
                    chatId,
                    notes.map {
                        WorkspaceMemoryNote(
                            id = it.id, sessionId = chatId, text = it.text,
                            source = it.source, createdAtMs = it.createdAtMs,
                            updatedAtMs = it.updatedAtMs,
                        )
                    },
                )
            }
        }
        markDirty(chatId)
    }

    /** Append/replace human activity lines for [chatId]; see [setMemoryNotes]. */
    fun recordActivity(chatId: String, lines: List<String>) {
        if (isDeletedLocally(chatId)) return
        localState.update(chatId) {
            it.copy(
                activityLines = lines.takeLast(ChatSyncCodec.MAX_ACTIVITY_LINES),
                updatedAtMs = System.currentTimeMillis(),
            )
        }
        markDirty(chatId)
    }

    /**
     * Schedule a debounced sync of one chat. Cheap and safe to call
     * on every mutation (even per streamed token): calls coalesce
     * until [debounceMs] of quiet, then one LWW round runs. The
     * optional extras override the sidecar/checkpoint-prefs values
     * for that round and are also persisted to the sidecar.
     */
    fun markDirty(
        chatId: String,
        memoryNotes: List<ChatMemoryNote>? = null,
        activityLines: List<String>? = null,
        checkpoint: TurnCheckpoint? = null,
    ) {
        if (chatId.isBlank()) return
        if (isDeletedLocally(chatId)) {
            // A late turn finishing after delete must not write
            // notes/checkpoint back or resurrect the chat. Scheduling
            // a round is still right: it pushes the tombstone.
            scheduleDebounced(chatId)
            return
        }
        if (memoryNotes != null || activityLines != null || checkpoint != null) {
            localState.update(chatId) { state ->
                state.copy(
                    memoryNotes = memoryNotes ?: state.memoryNotes,
                    activityLines = activityLines
                        ?.takeLast(ChatSyncCodec.MAX_ACTIVITY_LINES)
                        ?: state.activityLines,
                    checkpoint = checkpoint ?: state.checkpoint,
                    // Checkpoint-only updates are lifecycle noise, not
                    // a content edit: they must not bump the LWW key.
                    updatedAtMs = if (memoryNotes != null || activityLines != null) {
                        System.currentTimeMillis()
                    } else {
                        state.updatedAtMs
                    },
                )
            }
        }
        scheduleDebounced(chatId)
    }

    private fun scheduleDebounced(chatId: String) {
        synchronized(SCHEDULE_LOCK) {
            PENDING_JOBS.remove(chatId)?.cancel()
            val job = scope.launch {
                delay(debounceMs)
                synchronized(SCHEDULE_LOCK) {
                    // Remove only our own entry; a newer markDirty
                    // may already have replaced it.
                    if (PENDING_JOBS[chatId] === coroutineContext[Job]) {
                        PENDING_JOBS.remove(chatId)
                    }
                }
                syncChat(chatId)
            }
            PENDING_JOBS[chatId] = job
        }
    }

    /**
     * Debounced sync of every local chat AND every tombstone (e.g.
     * after sign-in): a delete made signed-out must propagate, not
     * wait for someone to open that chat again.
     */
    fun scheduleSyncAll() {
        scope.launch {
            sessions.listSessions().forEach { markDirty(it.id) }
            sessions.tombstones().keys.forEach { markDirty(it) }
            localState.all().forEach { (chatId, entry) ->
                if (entry.deletedAtMs > 0L) markDirty(chatId)
            }
        }
    }

    /** Run every pending debounced sync now. */
    suspend fun flush() {
        val chatIds = synchronized(SCHEDULE_LOCK) {
            val ids = PENDING_JOBS.keys.toList()
            ids.forEach { PENDING_JOBS.remove(it)?.cancel() }
            ids
        }
        chatIds.forEach { syncChat(it) }
    }

    /**
     * Sync everything local (chats + tombstones) now. Call BEFORE
     * sign-out, while the uid is still valid, so no queued push is
     * stranded or lands under the next account.
     */
    suspend fun flushAll() {
        flush()
        sessions.listSessions().forEach { syncChat(it.id) }
        sessions.tombstones().keys.forEach { syncChat(it) }
        localState.all().forEach { (chatId, entry) ->
            if (entry.deletedAtMs > 0L) syncChat(chatId)
        }
    }

    /**
     * Drop pending debounced work without syncing (after sign-out).
     * Also bumps the account epoch: a sync round already in flight
     * for the old account re-checks it before applying/pushing, so
     * it cannot land under the next account.
     */
    fun cancelPending() {
        ACCOUNT_EPOCH.incrementAndGet()
        synchronized(SCHEDULE_LOCK) {
            PENDING_JOBS.values.forEach { it.cancel() }
            PENDING_JOBS.clear()
        }
    }

    // --------------------------------------------------------------- sync

    /**
     * One last-write-wins round for [chatId]: pull the cloud main
     * doc, compare `updatedAtMs`, then push (chunks first, main doc
     * last as the commit marker) or pull-apply, whichever is newer.
     * A local tombstone newer than the cloud pushes the tombstone; a
     * cloud tombstone newer than local deletes the local chat.
     */
    suspend fun syncChat(chatId: String): ChatSyncOutcome {
        if (chatId.isBlank()) return unavailable("No chat id.")
        // Per-chat serialisation (process-wide, striped): restore,
        // markDirty, flush and delete for the same chat can never
        // interleave, so a push that started before a delete cannot
        // land after its tombstone, and a pull cannot clobber a
        // message appended mid-pull. State is re-read inside.
        return mutexFor(chatId).withLock { syncChatSerialised(chatId) }
    }

    private suspend fun syncChatSerialised(chatId: String): ChatSyncOutcome {
        val epoch = ACCOUNT_EPOCH.get()
        val uid = cleanUid() ?: return unavailable("Not signed in.")
        if (!isAvailable) return unavailable(NOT_CONFIGURED_REASON)
        val state = localState.get(chatId)
        if (!ownedByCurrentAccount(chatId, state, uid)) {
            return unavailable("This chat belongs to a different account.")
        }
        _status.value = ChatSyncStatus.Syncing(chatId)
        val outcome = runCatching { syncChatLocked(uid, chatId, epoch) }
            .getOrElse { ChatSyncOutcome.Failed(chatId, plainMessage(it)) }
        _status.value = when (outcome) {
            is ChatSyncOutcome.Pushed, is ChatSyncOutcome.Pulled,
            is ChatSyncOutcome.UpToDate, is ChatSyncOutcome.DeletedLocally,
            is ChatSyncOutcome.TombstonePushed,
            -> ChatSyncStatus.Synced(System.currentTimeMillis())
            is ChatSyncOutcome.Queued -> ChatSyncStatus.Queued(chatId)
            is ChatSyncOutcome.Unavailable -> ChatSyncStatus.Unavailable(outcome.reason)
            is ChatSyncOutcome.Failed -> ChatSyncStatus.Failed(outcome.message)
        }
        return outcome
    }

    /**
     * Ownership across all three stores: sidecar, session row stamp
     * and workspace marker. Any stamp naming another account blocks
     * sync; unowned chats may be adopted by the first account.
     */
    private fun ownedByCurrentAccount(
        chatId: String,
        state: ChatSyncLocalState.Entry,
        uid: String,
    ): Boolean {
        if (!state.ownedBy(uid)) return false
        val hash = uidHash(uid)
        val sessionOwner = runCatching { sessions.ownerHash(chatId) }
            .getOrDefault("")
        if (sessionOwner.isNotEmpty() && sessionOwner != hash) return false
        val workspaceOwner = runCatching { workspaces.ownerHash(chatId) }
            .getOrDefault("")
        return workspaceOwner.isEmpty() || workspaceOwner == hash
    }

    private fun stampOwners(chatId: String, uid: String) {
        val hash = uidHash(uid)
        runCatching { sessions.stampOwner(chatId, hash) }
        if (workspaces.workspaceExists(chatId)) {
            runCatching { workspaces.stampOwner(chatId, hash) }
        }
    }

    private suspend fun syncChatLocked(
        uid: String,
        chatId: String,
        epoch: Long,
    ): ChatSyncOutcome {
        // Re-read inside the per-chat lock: tombstone/owner data
        // snapshotted before queueing on the mutex may be stale.
        val state = localState.get(chatId)
        val sessionDeletedAt = sessions.deletedAtMs(chatId)
        val localDeletedAt = maxOf(state.deletedAtMs, sessionDeletedAt)
            .takeIf { it > 0L && sessions.getSession(chatId) == null }
        val local = if (localDeletedAt != null) {
            null
        } else {
            buildLocalSnapshot(chatId, state)
        }
        val cloudMeta = pullMainDoc(uid, chatId)
        if (epoch != ACCOUNT_EPOCH.get()) {
            return ChatSyncOutcome.Unavailable("Account changed during sync.")
        }
        // Equal stamps with different content (same-ms edits on two
        // devices) must not read up-to-date forever: tie-break on
        // the content hash, deterministically, so devices converge.
        val localHash = if (local != null && cloudMeta != null &&
            !cloudMeta.deleted &&
            local.updatedAtMs == cloudMeta.updatedAtMs &&
            cloudMeta.contentHash.isNotEmpty()
        ) {
            ChatSyncCodec.contentHash(
                ChatSyncCodec.chunkMessages(local.messages).chunks,
            )
        } else {
            null
        }
        val decision = ChatSyncCodec.decide(
            localUpdatedAtMs = local?.updatedAtMs,
            localDeletedAtMs = localDeletedAt,
            cloudUpdatedAtMs = cloudMeta?.updatedAtMs,
            cloudDeleted = cloudMeta?.deleted == true,
            localContentHash = localHash,
            cloudContentHash = cloudMeta?.contentHash?.takeIf { it.isNotEmpty() },
        )
        return when (decision) {
            ChatSyncCodec.Decision.UP_TO_DATE -> {
                if (cloudMeta?.deleted == true && localDeletedAt == null &&
                    sessions.getSession(chatId) == null
                ) {
                    // Cloud tombstone we had not recorded: record it
                    // so late writes stay dropped.
                    sessions.recordTombstone(chatId, cloudMeta.updatedAtMs)
                    runCatching {
                        workspaces.deleteWorkspace(
                            chatId, deletedAtMs = cloudMeta.updatedAtMs,
                        )
                    }
                }
                ChatSyncOutcome.UpToDate(chatId, cloudMeta?.updatedAtMs ?: 0L)
            }
            ChatSyncCodec.Decision.PUSH ->
                pushSnapshot(
                    uid,
                    local ?: return ChatSyncOutcome.UpToDate(chatId, 0L),
                    epoch,
                )
            ChatSyncCodec.Decision.PUSH_TOMBSTONE -> {
                val stamp = localDeletedAt ?: System.currentTimeMillis()
                // Local side must be fully gone even when the delete
                // arrived via SessionStore alone (UI path).
                sessions.deleteSession(chatId, stamp)
                runCatching { workspaces.deleteWorkspace(chatId, deletedAtMs = stamp) }
                localState.recordTombstone(chatId, stamp, uidHash(uid))
                pushTombstone(uid, chatId, stamp, epoch)
            }
            ChatSyncCodec.Decision.PULL -> {
                val snapshot = pullSnapshot(uid, cloudMeta!!)
                    ?: return ChatSyncOutcome.Failed(
                        chatId,
                        "Cloud chat copy is incomplete or damaged; " +
                            "local history kept.",
                    )
                if (epoch != ACCOUNT_EPOCH.get()) {
                    return ChatSyncOutcome.Unavailable(
                        "Account changed during sync.",
                    )
                }
                applyPulled(uid, snapshot)
                ChatSyncOutcome.Pulled(snapshot)
            }
            ChatSyncCodec.Decision.DELETE_LOCAL -> {
                val stamp = cloudMeta?.updatedAtMs ?: System.currentTimeMillis()
                sessions.deleteSession(chatId, stamp)
                runCatching { workspaces.deleteWorkspace(chatId, deletedAtMs = stamp) }
                localState.recordTombstone(chatId, stamp, uidHash(uid))
                ChatSyncOutcome.DeletedLocally(chatId)
            }
        }
    }

    /**
     * Sign-in / new-device restore: reconcile every cloud chat with
     * the local store (pull newer, push local-newer, apply
     * tombstones), then push local chats the cloud has never seen.
     * Cloud chats are paged ([MAX_CHATS_PER_RESTORE] per page, up to
     * [MAX_RESTORE_PAGES] pages) so tombstones beyond the first page
     * still reconcile instead of a deleted chat staying alive
     * locally and pushing back. Failures are collected, never thrown.
     */
    suspend fun restoreAll(): ChatRestoreResult {
        val uid = cleanUid()
            ?: return ChatRestoreResult(unavailableReason = "Not signed in.")
        if (!isAvailable) {
            return ChatRestoreResult(unavailableReason = NOT_CONFIGURED_REASON)
        }
        _status.value = ChatSyncStatus.Syncing(null)
        val restored = mutableListOf<String>()
        val pushed = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val failures = mutableListOf<String>()
        var upToDate = 0

        val cloudMetas = runCatching {
            val metas = mutableListOf<ChatSnapshot>()
            var lastDoc: com.google.firebase.firestore.DocumentSnapshot? = null
            for (page in 0 until MAX_RESTORE_PAGES) {
                var query = chatsRef(uid)
                    .orderBy("updatedAtMs", Query.Direction.DESCENDING)
                    .limit(MAX_CHATS_PER_RESTORE.toLong())
                if (lastDoc != null) query = query.startAfter(lastDoc)
                val snapshot = withTimeoutOrNull(TIMEOUT_MS) {
                    query.get().awaitTask()
                } ?: throw IllegalStateException("Chat restore timed out.")
                if (snapshot.documents.isEmpty()) break
                lastDoc = snapshot.documents.last()
                metas += snapshot.documents.mapNotNull { doc ->
                    doc.data?.let { ChatSyncCodec.mainDocFromMap(it, uid) }
                }
                if (snapshot.documents.size < MAX_CHATS_PER_RESTORE) break
            }
            metas
        }.getOrElse {
            _status.value = ChatSyncStatus.Failed(plainMessage(it))
            return ChatRestoreResult(failures = listOf(plainMessage(it)))
        }

        val cloudIds = cloudMetas.map { it.session.id }.toSet()
        for (meta in cloudMetas) {
            when (val outcome = syncChat(meta.session.id)) {
                is ChatSyncOutcome.Pulled -> restored += meta.session.id
                is ChatSyncOutcome.Pushed, is ChatSyncOutcome.Queued,
                is ChatSyncOutcome.TombstonePushed,
                -> pushed += meta.session.id
                is ChatSyncOutcome.DeletedLocally -> deleted += meta.session.id
                is ChatSyncOutcome.UpToDate -> upToDate++
                is ChatSyncOutcome.Unavailable -> failures += outcome.reason
                is ChatSyncOutcome.Failed -> failures += outcome.message
            }
        }
        // Local-only chats (created signed-out, or never synced) go up;
        // local tombstones the cloud never saw go up as tombstones.
        for (session in sessions.listSessions()) {
            if (session.id in cloudIds) continue
            when (val outcome = syncChat(session.id)) {
                is ChatSyncOutcome.Pushed, is ChatSyncOutcome.Queued -> pushed += session.id
                is ChatSyncOutcome.UpToDate -> upToDate++
                is ChatSyncOutcome.Unavailable -> failures += outcome.reason
                is ChatSyncOutcome.Failed -> failures += outcome.message
                else -> Unit
            }
        }
        val tombstoneIds = localState.all()
            .filterValues { it.deletedAtMs > 0L }.keys +
            sessions.tombstones().keys
        for (chatId in tombstoneIds) {
            if (chatId !in cloudIds && sessions.getSession(chatId) == null) {
                when (val outcome = syncChat(chatId)) {
                    is ChatSyncOutcome.TombstonePushed, is ChatSyncOutcome.Queued ->
                        pushed += chatId
                    is ChatSyncOutcome.Failed -> failures += outcome.message
                    else -> Unit
                }
            }
        }
        _status.value = if (failures.isEmpty()) {
            ChatSyncStatus.Synced(System.currentTimeMillis())
        } else {
            ChatSyncStatus.Failed(failures.first())
        }
        return ChatRestoreResult(
            restoredChatIds = restored,
            pushedChatIds = pushed,
            deletedChatIds = deleted,
            upToDateCount = upToDate,
            failures = failures,
        )
    }

    /**
     * Delete [chatId] everywhere, in an order that cannot resurrect:
     * ownership is checked BEFORE anything local is touched (account
     * B must not delete account A's chat or tombstone it), then —
     * under the per-chat mutex, so an in-flight sync finishes first
     * and this delete stamps after it — the session tombstone, row
     * and messages, the workspace (draft/checkpoint/activity/notes/
     * staging) and project files, and the sidecar content (only
     * tombstone + owner hash remain). Finally the cloud tombstone
     * is pushed; signed-out/unconfigured it stays in the sidecar
     * and pushes on the next sync/restore. The caller must still
     * cancel the chat's turn/pending-turn in the UI layer; any late
     * append/markDirty/workspace write for the id is dropped by the
     * tombstone checks regardless.
     */
    suspend fun deleteChat(chatId: String): ChatSyncOutcome {
        if (chatId.isBlank()) return unavailable("No chat id.")
        synchronized(SCHEDULE_LOCK) { PENDING_JOBS.remove(chatId)?.cancel() }
        return mutexFor(chatId).withLock {
            val uid = cleanUid()
            val state = localState.get(chatId)
            if (uid != null && !ownedByCurrentAccount(chatId, state, uid)) {
                return@withLock unavailable(
                    "This chat belongs to a different account.",
                )
            }
            val now = System.currentTimeMillis()
            sessions.deleteSession(chatId, now)
            runCatching { workspaces.deleteWorkspace(chatId, deletedAtMs = now) }
            localState.recordTombstone(
                chatId, now, uid?.let { uidHash(it) } ?: state.ownerUidHash,
            )
            if (uid == null) return@withLock unavailable("Not signed in.")
            if (!isAvailable) return@withLock unavailable(NOT_CONFIGURED_REASON)
            runCatching { pushTombstone(uid, chatId, now) }
                .getOrElse { ChatSyncOutcome.Failed(chatId, plainMessage(it)) }
        }
    }

    // ------------------------------------------------------------ push/pull

    private suspend fun pushSnapshot(
        uid: String,
        snapshot: ChatSnapshot,
        epoch: Long = ACCOUNT_EPOCH.get(),
    ): ChatSyncOutcome {
        if (epoch != ACCOUNT_EPOCH.get()) {
            return ChatSyncOutcome.Unavailable("Account changed during sync.")
        }
        val chunked = ChatSyncCodec.chunkMessages(snapshot.messages)
        val chatRef = chatRef(uid, snapshot.session.id)
        val batch = firestore().batch()
        chunked.chunks.forEachIndexed { index, json ->
            batch.set(
                chatRef.collection(CHUNKS).document(ChatSyncCodec.chunkId(index)),
                linkedMapOf<String, Any>(
                    "ownerUid" to uid,
                    "schemaVersion" to SCHEMA_VERSION,
                    "chatId" to snapshot.session.id,
                    "index" to index,
                    "updatedAtMs" to snapshot.updatedAtMs,
                    "messagesJson" to json,
                ),
            )
        }
        // Main doc last in the same batch: it is the commit marker a
        // reader trusts (chunkCount + contentHash describe the chunks).
        batch.set(
            chatRef,
            ChatSyncCodec.mainDocToMap(
                uid = uid,
                snapshot = snapshot,
                chunkCount = chunked.chunks.size,
                contentHash = ChatSyncCodec.contentHash(chunked.chunks),
                truncatedMessageCount = chunked.truncatedMessageCount,
                droppedOlderMessageCount = chunked.droppedOlderMessageCount,
            ),
            SetOptions.merge(),
        )
        val committed = withTimeoutOrNull(TIMEOUT_MS) { batch.commit().awaitTask() }
        if (committed == null) {
            // Not acknowledged: Firestore's offline queue still holds
            // the batch (persistence on), so this is queued, not lost.
            localState.update(snapshot.session.id) {
                it.copy(ownerUidHash = uidHash(uid))
            }
            stampOwners(snapshot.session.id, uid)
            return ChatSyncOutcome.Queued(snapshot.session.id, snapshot.updatedAtMs)
        }
        // Remove chunk docs left over from a previously longer history.
        deleteStaleChunks(uid, snapshot.session.id, chunked.chunks.size)
        localState.update(snapshot.session.id) {
            it.copy(
                ownerUidHash = uidHash(uid),
                deletedAtMs = 0L,
                lastSyncedUpdatedAtMs = snapshot.updatedAtMs,
            )
        }
        stampOwners(snapshot.session.id, uid)
        return ChatSyncOutcome.Pushed(
            chatId = snapshot.session.id,
            updatedAtMs = snapshot.updatedAtMs,
            chunkCount = chunked.chunks.size,
            truncatedMessageCount = chunked.truncatedMessageCount,
            droppedOlderMessageCount = chunked.droppedOlderMessageCount,
        )
    }

    private suspend fun pushTombstone(
        uid: String,
        chatId: String,
        deletedAtMs: Long,
        epoch: Long = ACCOUNT_EPOCH.get(),
    ): ChatSyncOutcome {
        if (epoch != ACCOUNT_EPOCH.get()) {
            return ChatSyncOutcome.Unavailable("Account changed during sync.")
        }
        val stamp = if (deletedAtMs > 0L) deletedAtMs else System.currentTimeMillis()
        val fields = linkedMapOf<String, Any>(
            "ownerUid" to uid,
            "schemaVersion" to SCHEMA_VERSION,
            "chatId" to chatId,
            "deleted" to true,
            "deletedAtMs" to stamp,
            "updatedAtMs" to stamp,
            "chunkCount" to 0,
            "messageCount" to 0,
        )
        // Overwrite, not merge: a tombstone must not leave the old
        // activity summary / memory notes / manifest behind.
        val written = withTimeoutOrNull(TIMEOUT_MS) {
            chatRef(uid, chatId).set(fields).awaitTask()
        }
        localState.update(chatId) {
            it.copy(ownerUidHash = uidHash(uid), lastSyncedUpdatedAtMs = stamp)
        }
        // Chunk cleanup is queued with Firestore either way; do not
        // hold the caller for it when offline. It re-acquires the
        // per-chat mutex and re-checks the tombstone stamp, so a
        // chat revived/re-pushed in between never loses its chunks
        // to this stale cleanup.
        scope.launch {
            mutexFor(chatId).withLock {
                val current = localState.get(chatId)
                if (current.deletedAtMs == stamp &&
                    sessions.getSession(chatId) == null
                ) {
                    deleteStaleChunks(uid, chatId, keep = 0)
                }
            }
        }
        if (written == null) return ChatSyncOutcome.Queued(chatId, stamp)
        return ChatSyncOutcome.TombstonePushed(chatId, stamp)
    }

    /** Best-effort removal of chunk docs at index >= [keep]. */
    private suspend fun deleteStaleChunks(uid: String, chatId: String, keep: Int) {
        runCatching {
            val snapshot = withTimeoutOrNull(TIMEOUT_MS) {
                chatRef(uid, chatId).collection(CHUNKS).get().awaitTask()
            } ?: return
            val stale = snapshot.documents.filter { doc ->
                val index = (doc.data?.get("index") as? Number)?.toInt()
                    ?: ChatSyncCodec.chunkIndexOf(doc.id)
                index == null || index >= keep
            }
            if (stale.isEmpty()) return
            val batch = firestore().batch()
            stale.take(MAX_BATCH_WRITES).forEach { batch.delete(it.reference) }
            withTimeoutOrNull(TIMEOUT_MS) { batch.commit().awaitTask() }
        }
    }

    private suspend fun pullMainDoc(uid: String, chatId: String): ChatSnapshot? {
        val snapshot = withTimeoutOrNull(TIMEOUT_MS) {
            chatRef(uid, chatId).get().awaitTask()
        } ?: throw IllegalStateException("Chat sync timed out.")
        if (!snapshot.exists()) return null
        val data = snapshot.data ?: return null
        // A doc stamped for another uid is treated as not-found,
        // exactly like FirestoreSync / the server.
        return ChatSyncCodec.mainDocFromMap(data, uid)
    }

    /**
     * Fetch and VERIFY the cloud chunks: exactly chunkCount docs,
     * each stamped for this chat/account at the main doc's
     * updatedAtMs, no duplicate/missing index, and the content hash
     * matching the main doc. Any mismatch returns null (the caller
     * fails the round and keeps local history untouched) — a torn
     * cloud copy must never replace a full local history with a
     * shorter/empty/mixed-generation one.
     */
    private suspend fun pullSnapshot(uid: String, meta: ChatSnapshot): ChatSnapshot? {
        val chunkCount = meta.chunkCount
        if (chunkCount < 0 || chunkCount > ChatSyncCodec.MAX_CHUNKS) return null
        if (chunkCount == 0) {
            val hashOk = meta.contentHash.isEmpty() ||
                meta.contentHash == ChatSyncCodec.contentHash(emptyList())
            val countOk = meta.session.messageCount -
                meta.droppedOlderMessageCount <= 0
            return if (hashOk && countOk) meta.copy(messages = emptyList()) else null
        }
        val snapshot = withTimeoutOrNull(TIMEOUT_MS) {
            chatRef(uid, meta.session.id).collection(CHUNKS).get().awaitTask()
        } ?: throw IllegalStateException("Chat sync timed out.")
        val chunks = snapshot.documents.mapNotNull { doc ->
            val data = doc.data ?: return@mapNotNull null
            if (data["ownerUid"] != uid) return@mapNotNull null
            val index = (data["index"] as? Number)?.toInt()
                ?: ChatSyncCodec.chunkIndexOf(doc.id)
                ?: return@mapNotNull null
            ChatSyncCodec.ChunkData(
                index = index,
                chatId = data["chatId"] as? String ?: "",
                updatedAtMs = (data["updatedAtMs"] as? Number)?.toLong() ?: 0L,
                json = data["messagesJson"] as? String ?: return@mapNotNull null,
            )
        }
        val ordered = ChatSyncCodec.assembleChunks(
            expectedCount = chunkCount,
            expectedHash = meta.contentHash,
            chatId = meta.session.id,
            updatedAtMs = meta.updatedAtMs,
            chunks = chunks,
        ) ?: return null
        val messages = ArrayList<ChatMessage>()
        for (json in ordered) {
            messages += ChatSyncCodec.messagesFromJsonOrNull(json, meta.session.id)
                ?: return null
        }
        // The main doc counts the full history; dropped-older are
        // the only messages legitimately absent from the chunks.
        if (messages.size !=
            meta.session.messageCount - meta.droppedOlderMessageCount
        ) {
            return null
        }
        return meta.copy(messages = messages)
    }

    /** Apply a pulled snapshot to the local store, preserving its stamp. */
    private fun applyPulled(uid: String, snapshot: ChatSnapshot) {
        val chatId = snapshot.session.id
        val localMessages = sessions.messages(chatId)
        val merged = ChatSyncCodec.mergePulledMessages(
            local = localMessages,
            pulled = snapshot.messages,
            cloudTruncated = snapshot.truncatedMessageCount > 0 ||
                snapshot.droppedOlderMessageCount > 0,
        )
        val sessionRow = snapshot.session.copy(
            // A turn running on another device is not running here.
            isRunning = false,
            messageCount = merged.size,
            updatedAtMs = snapshot.updatedAtMs,
        )
        // Explicit revive: the cloud copy won LWW over any local
        // tombstone, so clear tombstones before writing history.
        sessions.clearTombstone(chatId)
        workspaces.clearDeletedTombstone(chatId)
        sessions.upsertSession(sessionRow)
        // replaceMessages bumps updatedAtMs to now; re-upsert after it
        // so the local row keeps the cloud stamp and LWW does not
        // ping-pong the same content between devices.
        sessions.replaceMessages(chatId, merged)
        sessions.upsertSession(sessionRow)
        localState.update(chatId) {
            it.copy(
                ownerUidHash = uidHash(uid),
                memoryNotes = snapshot.memoryNotes,
                activityLines = snapshot.activity.lines,
                checkpoint = snapshot.checkpoint,
                deletedAtMs = 0L,
                updatedAtMs = snapshot.updatedAtMs,
                lastSyncedUpdatedAtMs = snapshot.updatedAtMs,
            )
        }
        // Workspace is the primary notes/draft store: a restored
        // chat gets its notes and draft/scroll/tab back there, not
        // only in the sidecar. Only create the workspace when there
        // is something to put in it.
        if (snapshot.memoryNotes.isNotEmpty() || snapshot.workspaceUi != null ||
            workspaces.workspaceExists(chatId)
        ) {
            runCatching {
                workspaces.ensureWorkspace(chatId, reviveDeleted = true)
                workspaces.replaceMemoryNotes(
                    chatId,
                    snapshot.memoryNotes.map {
                        WorkspaceMemoryNote(
                            id = it.id, sessionId = chatId, text = it.text,
                            source = it.source, createdAtMs = it.createdAtMs,
                            updatedAtMs = it.updatedAtMs,
                        )
                    },
                )
                snapshot.workspaceUi?.let { workspaces.restoreUiState(chatId, it) }
            }
        }
        stampOwners(chatId, uid)
    }

    // ------------------------------------------------------------- snapshot

    private fun buildLocalSnapshot(
        chatId: String,
        state: ChatSyncLocalState.Entry,
    ): ChatSnapshot? {
        val session = sessions.getSession(chatId) ?: return null
        val messages = sessions.messages(chatId)
        val checkpoint = state.checkpoint ?: readLocalCheckpoint(chatId)
        // LWW key = content-edit time only. The checkpoint stamp is
        // lifecycle noise and must not poison the chat (a future-
        // dated checkpoint would win forever). Future stamps from
        // clock skew are clamped to now and normalised in the row,
        // so this device cannot poison other devices either.
        val now = System.currentTimeMillis()
        var sessionStamp = session.updatedAtMs
        if (sessionStamp > now) {
            sessionStamp = now
            runCatching {
                sessions.upsertSession(session.copy(updatedAtMs = now))
            }
        }
        val stateStamp = minOf(state.updatedAtMs, now)
        val updatedAtMs = maxOf(sessionStamp, stateStamp)
        // Notes/activity/draft: workspace primary, sidecar fallback.
        val notes = memoryNotes(chatId)
        val activityLines = state.activityLines.ifEmpty {
            if (workspaces.workspaceExists(chatId)) {
                runCatching {
                    workspaces.activity(chatId).map { it.title }
                        .filter { it.isNotBlank() }
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
        }
        val workspaceUi = if (workspaces.workspaceExists(chatId)) {
            runCatching { workspaces.uiState(chatId) }.getOrNull()
        } else {
            null
        }
        return ChatSnapshot(
            session = session.copy(
                isRunning = false,
                messageCount = messages.size,
                updatedAtMs = sessionStamp,
            ),
            messages = messages,
            activity = ChatSyncCodec.deriveActivity(messages, activityLines),
            memoryNotes = notes,
            checkpoint = checkpoint,
            fileManifest = readFileManifest(chatId),
            updatedAtMs = updatedAtMs,
            workspaceUi = workspaceUi,
        )
    }

    /**
     * Manifest of this chat's project folder, WITHOUT creating or
     * adopting a workspace: syncing (or tombstoning) a chat must not
     * create folders as a read side effect. Contents never sync; a
     * missing/unreadable folder yields an empty manifest.
     */
    private fun readFileManifest(chatId: String): List<ChatFileManifestEntry> =
        runCatching {
            val project = workspaces.projectDir(chatId)
            if (!project.isDirectory) return emptyList()
            ProjectFiles(project).list()
                .map {
                    ChatFileManifestEntry(
                        path = it.path,
                        isDirectory = it.isDirectory,
                        sizeBytes = it.sizeBytes,
                        modifiedAtMs = it.modifiedAtMs,
                    )
                }
        }.getOrDefault(emptyList())

    /**
     * The engine's single global turn checkpoint, when it belongs to
     * [chatId]. Keys mirror AgentEngine's private checkpoint prefs
     * (`agent_turn_checkpoint` / `cp_*`); read-only here.
     */
    private fun readLocalCheckpoint(chatId: String): TurnCheckpoint? =
        runCatching {
            val prefs = appContext.getSharedPreferences(
                CHECKPOINT_PREFS, Context.MODE_PRIVATE,
            )
            if (prefs.getString("cp_session_id", null) != chatId) return null
            TurnCheckpoint(
                sessionId = chatId,
                turnId = prefs.getString("cp_turn_id", "") ?: "",
                round = prefs.getInt("cp_round", 0),
                state = prefs.getString("cp_state", "interrupted") ?: "interrupted",
                updatedAtMs = prefs.getLong("cp_updated_at_ms", 0L),
                partialTextTail = prefs.getString("cp_partial_tail", "") ?: "",
            )
        }.getOrNull()

    // -------------------------------------------------------------- helpers

    private fun cleanUid(): String? =
        runCatching { uidProvider() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    private fun unavailable(reason: String): ChatSyncOutcome.Unavailable {
        _status.value = ChatSyncStatus.Unavailable(reason)
        return ChatSyncOutcome.Unavailable(reason)
    }

    private fun chatsRef(uid: String) =
        firestore().collection("nexus_users").document(uid).collection("chats")

    private fun chatRef(uid: String, chatId: String): DocumentReference =
        chatsRef(uid).document(ChatSyncCodec.docIdFor(chatId))


    companion object {
        const val DEFAULT_DEBOUNCE_MS = 2_000L
        const val SCHEMA_VERSION = 1
        const val MAX_CHATS_PER_RESTORE = 200
        const val MAX_RESTORE_PAGES = 10

        /**
         * Process-wide per-chat serialisation, striped by chat id
         * (bounded memory, false sharing only costs a wait).
         * Shared across instances: App and UI may each hold a
         * ChatSync, and delete must serialise against both.
         */
        private val CHAT_MUTEXES: Array<Mutex> = Array(64) { Mutex() }

        private fun mutexFor(chatId: String): Mutex =
            CHAT_MUTEXES[(chatId.hashCode() and Int.MAX_VALUE) % CHAT_MUTEXES.size]

        /** Shared debounce jobs, guarded by [SCHEDULE_LOCK]. */
        private val PENDING_JOBS = ConcurrentHashMap<String, Job>()
        private val SCHEDULE_LOCK = Any()

        /** Bumped on sign-out; in-flight rounds re-check it. */
        private val ACCOUNT_EPOCH = AtomicLong(0L)

        private const val TIMEOUT_MS = 15_000L
        private const val CHUNKS = "chunks"
        private const val CHECKPOINT_PREFS = "agent_turn_checkpoint"
        private const val MAX_CACHE_BYTES = 100L * 1024 * 1024
        private const val MAX_BATCH_WRITES = 500
        private const val NOT_CONFIGURED_REASON =
            "Cloud sync is not set up in this build (google-services.json missing)."

        private fun currentFirebaseUid(): String? =
            runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull()
    }
}

/** SHA-256 hex of a uid; the sidecar never stores the uid itself. */
internal fun uidHash(uid: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(uid.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/** Error text safe to surface: message only, never chat content. */
private fun plainMessage(error: Throwable): String =
    error.message?.take(300)?.takeIf { it.isNotBlank() } ?: "Chat sync failed."

/**
 * Await a Play Services [Task] without the
 * kotlinx-coroutines-play-services dependency (not in the build).
 * Same helper as auth/FirestoreSync (private there).
 */
private suspend fun <T> Task<T>.awaitTask(): T =
    suspendCancellableCoroutine { cont ->
        addOnSuccessListener { value ->
            if (cont.isActive) cont.resume(value)
        }
        addOnFailureListener { error ->
            if (cont.isActive) cont.resumeWithException(error)
        }
        addOnCanceledListener {
            if (cont.isActive) {
                cont.resumeWithException(IllegalStateException("The operation was cancelled."))
            }
        }
    }

// ------------------------------------------------------------------ codec

/**
 * Pure (no Android, no Firebase) encoding / sizing / conflict logic
 * for [ChatSync], so the 1 MiB guards and last-write-wins rule are
 * JVM-unit-testable. Message maps mirror chat/SessionStore's shape,
 * plus a `truncated` flag and attachment URIs blanked (local
 * content/file URIs are meaningless — and signed remote URLs are
 * credential-like — on another device; name/mime/size still sync).
 */
object ChatSyncCodec {

    /** Firestore's hard per-document limit. */
    const val FIRESTORE_DOC_LIMIT_BYTES = 1_048_576

    /**
     * Budget for one chunk doc's `messagesJson`. Leaves generous
     * headroom under [FIRESTORE_DOC_LIMIT_BYTES] for field names,
     * indexes and Firestore's own per-field overhead.
     */
    const val MAX_CHUNK_BYTES = 700_000

    /** At most this many chunk docs per chat (~35 MB of transcript). */
    const val MAX_CHUNKS = 50

    const val MAX_ACTIVITY_LINES = 50
    /** Valid-JSON replacement for oversized tool arguments/results. */
    const val TRUNCATED_JSON_STUB = "{\"truncated\":true}"

    const val TRUNCATION_MARKER = "\n[truncated in cloud copy — full text stays on the original device]"

    private const val MAX_CONTENT_CHARS = 200_000
    private const val MAX_TOOL_JSON_CHARS = 64_000
    private const val MAX_SUMMARY_CHARS = 2_000
    private const val MAX_ATTACHMENTS_PER_MESSAGE = 20
    private const val MAX_TOOL_CALLS_PER_MESSAGE = 100
    private const val MAX_NOTES_JSON_BYTES = 128_000
    private const val MAX_MANIFEST_JSON_BYTES = 128_000
    private const val MAX_ACTIVITY_JSON_BYTES = 32_000
    private const val MAX_CHECKPOINT_TAIL_CHARS = 4_000
    private const val MAX_WORKSPACE_UI_JSON_BYTES = 200_000
    private const val MAX_ID_CHARS = 500
    private const val MAX_NAME_CHARS = 200
    private const val MAX_MANIFEST_ENTRIES = 500

    enum class Decision { PUSH, PULL, PUSH_TOMBSTONE, DELETE_LOCAL, UP_TO_DATE }

    /**
     * Last-write-wins on `updatedAtMs`. A tombstone is just a write:
     * whichever of (local edit, local delete, cloud edit, cloud
     * delete) is newest wins, so editing a chat after another device
     * deleted it resurrects it, and vice versa.
     */
    fun decide(
        localUpdatedAtMs: Long?,
        localDeletedAtMs: Long?,
        cloudUpdatedAtMs: Long?,
        cloudDeleted: Boolean,
        localContentHash: String? = null,
        cloudContentHash: String? = null,
    ): Decision {
        if (cloudUpdatedAtMs == null) {
            return when {
                localDeletedAtMs != null -> Decision.PUSH_TOMBSTONE
                localUpdatedAtMs != null -> Decision.PUSH
                else -> Decision.UP_TO_DATE
            }
        }
        if (cloudDeleted) {
            return when {
                localDeletedAtMs != null ->
                    if (localDeletedAtMs > cloudUpdatedAtMs) {
                        Decision.PUSH_TOMBSTONE
                    } else {
                        Decision.UP_TO_DATE
                    }
                localUpdatedAtMs == null -> Decision.UP_TO_DATE
                localUpdatedAtMs > cloudUpdatedAtMs -> Decision.PUSH
                else -> Decision.DELETE_LOCAL
            }
        }
        return when {
            // Delete wins an equal stamp: resurrecting on a tie is
            // the worse failure.
            localDeletedAtMs != null ->
                if (localDeletedAtMs >= cloudUpdatedAtMs) {
                    Decision.PUSH_TOMBSTONE
                } else {
                    Decision.PULL
                }
            localUpdatedAtMs == null -> Decision.PULL
            localUpdatedAtMs > cloudUpdatedAtMs -> Decision.PUSH
            cloudUpdatedAtMs > localUpdatedAtMs -> Decision.PULL
            // Equal stamps: identical content is up to date; different
            // content tie-breaks deterministically on the hash so
            // both devices converge on the same winner instead of
            // reading up-to-date forever or ping-ponging pushes.
            localContentHash != null && cloudContentHash != null &&
                localContentHash != cloudContentHash ->
                if (localContentHash > cloudContentHash) {
                    Decision.PUSH
                } else {
                    Decision.PULL
                }
            else -> Decision.UP_TO_DATE
        }
    }

    /** One cloud chunk doc as read, before verification. */
    data class ChunkData(
        val index: Int,
        val chatId: String,
        val updatedAtMs: Long,
        val json: String,
    )

    /**
     * Verify a pulled chunk set against its main doc and return the
     * chunk JSONs in order, or null when the cloud copy is torn:
     * wrong count, duplicate/missing/out-of-range index, a chunk
     * stamped for another chat or another generation
     * (updatedAtMs), or a content-hash mismatch. A blank expected
     * hash (pre-hash legacy doc) skips only the hash check.
     */
    fun assembleChunks(
        expectedCount: Int,
        expectedHash: String,
        chatId: String,
        updatedAtMs: Long,
        chunks: List<ChunkData>,
    ): List<String>? {
        if (expectedCount < 0 || chunks.size != expectedCount) return null
        val byIndex = HashMap<Int, String>()
        for (chunk in chunks) {
            if (chunk.index !in 0 until expectedCount) return null
            if (chunk.chatId != chatId) return null
            if (chunk.updatedAtMs != updatedAtMs) return null
            if (byIndex.put(chunk.index, chunk.json) != null) return null
        }
        val ordered = (0 until expectedCount).map { byIndex[it] ?: return null }
        if (expectedHash.isNotEmpty() && contentHash(ordered) != expectedHash) {
            return null
        }
        return ordered
    }

    /**
     * Firestore document id for [chatId]. Our ids (`local-<uuid>`)
     * are already safe and stay readable; anything else (a server id
     * with `/`, an over-long id) hashes, and the true id travels in
     * the doc's `chatId` field.
     */
    fun docIdFor(chatId: String): String =
        if (chatId.matches(SAFE_DOC_ID)) chatId else "h-" + uidHash(chatId)

    private val SAFE_DOC_ID = Regex("[A-Za-z0-9_-]{1,128}")

    fun chunkId(index: Int): String = "m-%06d".format(index)

    fun chunkIndexOf(docId: String): Int? =
        docId.removePrefix("m-").toIntOrNull()?.takeIf { docId.startsWith("m-") }

    fun contentHash(chunks: List<String>): String =
        MessageDigest.getInstance("SHA-256")
            .digest(chunks.joinToString("\n").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun deriveActivity(
        messages: List<ChatMessage>,
        lines: List<String> = emptyList(),
    ): ChatActivitySummary {
        val toolCalls = messages.flatMap { it.toolCalls }
        val lastTool = toolCalls.maxByOrNull { maxOf(it.finishedAtMs, it.startedAtMs) }
        return ChatActivitySummary(
            messageCount = messages.size,
            userMessageCount = messages.count { it.role == MessageRole.USER },
            assistantMessageCount = messages.count { it.role == MessageRole.ASSISTANT },
            toolCallCount = toolCalls.size,
            toolCallsByStatus = toolCalls.groupingBy { it.status.name }.eachCount(),
            topTools = toolCalls.groupingBy { it.name }.eachCount().entries
                .sortedByDescending { it.value }.take(10).map { it.key },
            lastToolName = lastTool?.name ?: "",
            lastActivityAtMs = maxOf(
                messages.maxOfOrNull { it.createdAtMs } ?: 0L,
                lastTool?.let { maxOf(it.finishedAtMs, it.startedAtMs) } ?: 0L,
            ),
            totalToolDurationMs = toolCalls.sumOf { it.durationMs },
            lines = lines.takeLast(MAX_ACTIVITY_LINES).map { it.take(500) },
        )
    }

    data class ChunkedMessages(
        val chunks: List<String>,
        val truncatedMessageCount: Int,
        val droppedOlderMessageCount: Int,
    )

    /**
     * Pack [messages] (oldest first) into chunk JSON strings of at
     * most [MAX_CHUNK_BYTES] UTF-8 bytes each. Oversized single
     * messages are shrunk (content, then tool JSON, then tool-call
     * count) with [TRUNCATION_MARKER] appended; if the whole history
     * still exceeds [MAX_CHUNKS] chunks the oldest messages are left
     * out of the cloud copy. Either way the local store is untouched
     * and the counts say exactly what the cloud copy is missing.
     */
    fun chunkMessages(messages: List<ChatMessage>): ChunkedMessages {
        var truncated = 0
        val encoded = messages.map { message ->
            val (json, wasTruncated) = encodeMessageCapped(message)
            if (wasTruncated) truncated++
            json
        }
        var kept = encoded
        var droppedOlder = 0
        var chunks = pack(kept)
        while (chunks.size > MAX_CHUNKS && kept.isNotEmpty()) {
            // Drop the oldest ~10% (at least one) and repack.
            val drop = maxOf(1, kept.size / 10)
            kept = kept.drop(drop)
            droppedOlder += drop
            chunks = pack(kept)
        }
        return ChunkedMessages(chunks, truncated, droppedOlder)
    }

    private fun pack(encodedMessages: List<String>): List<String> {
        if (encodedMessages.isEmpty()) return emptyList()
        val chunks = mutableListOf<String>()
        var current = StringBuilder("[")
        var currentBytes = 1
        var currentCount = 0
        for (json in encodedMessages) {
            val jsonBytes = utf8Bytes(json)
            val separatorBytes = if (currentCount > 0) 1 else 0
            if (currentCount > 0 &&
                currentBytes + separatorBytes + jsonBytes + 1 > MAX_CHUNK_BYTES
            ) {
                chunks += current.append(']').toString()
                current = StringBuilder("[")
                currentBytes = 1
                currentCount = 0
            }
            if (currentCount > 0) {
                current.append(',')
                currentBytes += 1
            }
            current.append(json)
            currentBytes += jsonBytes
            currentCount++
        }
        if (currentCount > 0) chunks += current.append(']').toString()
        return chunks
    }

    /** Encode one message, shrinking fields until it fits one chunk. */
    private fun encodeMessageCapped(message: ChatMessage): Pair<String, Boolean> {
        val caps = listOf(
            MAX_CONTENT_CHARS to MAX_TOOL_JSON_CHARS,
            50_000 to 16_000,
            10_000 to 4_000,
            2_000 to 1_000,
            500 to 250,
        )
        for ((contentCap, toolCap) in caps) {
            val (map, truncated) = messageToMap(message, contentCap, toolCap)
            val json = Json.stringify(map)
            if (utf8Bytes(json) + 2 <= MAX_CHUNK_BYTES) return json to truncated
        }
        // Pathological tool-call count: keep identity + a stub body.
        val stub = message.copy(
            content = message.content.take(500) + TRUNCATION_MARKER,
            toolCalls = emptyList(),
            attachments = emptyList(),
        )
        val (map, _) = messageToMap(stub, 500 + TRUNCATION_MARKER.length, 0)
        return Json.stringify(map) to true
    }

    fun messagesFromJson(json: String, chatId: String): List<ChatMessage> =
        messagesFromJsonOrNull(json, chatId) ?: emptyList()

    /** Null when the chunk is not a clean message array (torn copy). */
    fun messagesFromJsonOrNull(json: String, chatId: String): List<ChatMessage>? {
        val root = Json.parseOrNull(json)?.asArray() ?: return null
        val messages = ArrayList<ChatMessage>(root.items.size)
        for (item in root.items) {
            val map = item.toPlain() as? Map<*, *> ?: return null
            @Suppress("UNCHECKED_CAST")
            messages += messageFromMap(map as Map<String, Any?>, chatId)
                ?: return null
        }
        return messages
    }

    /**
     * Messages to store after a pull. Normally the cloud copy
     * replaces local (LWW). When the cloud copy is known-truncated,
     * union by id instead and keep the longer body per id, so this
     * device's full history survives its own truncated cloud copy.
     * Trade-off: a message deleted elsewhere can reappear in that
     * truncated case — losing text silently is worse.
     */
    fun mergePulledMessages(
        local: List<ChatMessage>,
        pulled: List<ChatMessage>,
        cloudTruncated: Boolean,
    ): List<ChatMessage> {
        if (!cloudTruncated) return pulled
        val byId = LinkedHashMap<String, ChatMessage>()
        for (message in local) byId[message.id] = message
        for (message in pulled) {
            val existing = byId[message.id]
            byId[message.id] = when {
                existing == null -> message
                existing.content.length > message.content.length -> existing
                else -> message
            }
        }
        return byId.values.sortedWith(
            compareBy<ChatMessage> { it.createdAtMs }.thenBy { it.id },
        )
    }

    // ---------------------------------------------------------- main doc

    /**
     * Main-doc fields. Every JSON-string field is byte-capped, so
     * the whole doc stays far under the 1 MiB limit even with a full
     * manifest + notes: ~32 KB activity + 128 KB notes + 128 KB
     * manifest + a small checkpoint + metadata.
     */
    fun mainDocToMap(
        uid: String,
        snapshot: ChatSnapshot,
        chunkCount: Int,
        contentHash: String,
        truncatedMessageCount: Int,
        droppedOlderMessageCount: Int,
    ): LinkedHashMap<String, Any> {
        val session = snapshot.session
        val fields = linkedMapOf<String, Any?>(
            "ownerUid" to uid,
            "schemaVersion" to ChatSync.SCHEMA_VERSION,
            "chatId" to session.id,
            "title" to session.title.take(500),
            "mode" to session.mode.name,
            "createdAtMs" to session.createdAtMs,
            "updatedAtMs" to snapshot.updatedAtMs,
            "messageCount" to snapshot.messages.size,
            "lastMessagePreview" to session.lastMessagePreview.take(500),
            "deleted" to false,
            "deletedAtMs" to 0L,
            "chunkCount" to chunkCount,
            "contentHash" to contentHash,
            "truncatedMessageCount" to truncatedMessageCount,
            "droppedOlderMessageCount" to droppedOlderMessageCount,
            // File contents and attachment bytes never sync.
            "filesLocalOnly" to true,
            "activitySummaryJson" to encodeCapped(
                activityToMap(snapshot.activity), MAX_ACTIVITY_JSON_BYTES,
            ),
            "memoryNotesJson" to encodeNotesCapped(snapshot.memoryNotes),
            "fileManifestJson" to encodeManifestCapped(snapshot.fileManifest),
            // "" (not omission) so merge-write can clear a checkpoint.
            "checkpointJson" to (snapshot.checkpoint
                ?.let { Json.stringify(checkpointToMap(it)) } ?: ""),
            // Explicit nulls (not omission) so merge-write clears a
            // removed space / preview instead of resurrecting it.
            "projectId" to session.projectId?.take(500),
            "previewUrl" to session.previewUrl?.take(2_000),
            "workspaceUiJson" to (snapshot.workspaceUi
                ?.let { encodeCapped(workspaceUiToMap(it), MAX_WORKSPACE_UI_JSON_BYTES) }
                ?: ""),
        )
        @Suppress("UNCHECKED_CAST")
        return fields as LinkedHashMap<String, Any>
    }

    /** Parse a main doc; null when stamped for another uid / malformed. */
    fun mainDocFromMap(data: Map<String, Any?>, uid: String): ChatSnapshot? {
        if (data["ownerUid"] != uid) return null
        val chatId = data["chatId"] as? String ?: return null
        if (chatId.isBlank()) return null
        val updatedAtMs = data.long("updatedAtMs")
        val session = Session(
            id = chatId,
            title = data.str("title"),
            mode = enumOr(data.str("mode"), AgentMode.CODER),
            createdAtMs = data.long("createdAtMs"),
            updatedAtMs = updatedAtMs,
            messageCount = data.long("messageCount").toInt(),
            projectId = data["projectId"] as? String,
            previewUrl = data["previewUrl"] as? String,
            isRunning = false,
            lastMessagePreview = data.str("lastMessagePreview"),
        )
        return ChatSnapshot(
            session = session,
            activity = (data["activitySummaryJson"] as? String)
                ?.let { Json.parseObjectOrNull(it) }
                ?.let { activityFromMap(it) }
                ?: ChatActivitySummary(),
            memoryNotes = decodeNotes(data["memoryNotesJson"] as? String),
            checkpoint = (data["checkpointJson"] as? String)
                ?.takeIf { it.isNotBlank() }
                ?.let { Json.parseObjectOrNull(it) }
                ?.let { checkpointFromMap(it) },
            fileManifest = decodeManifest(data["fileManifestJson"] as? String),
            updatedAtMs = updatedAtMs,
            deleted = data["deleted"] as? Boolean ?: false,
            truncatedMessageCount = data.long("truncatedMessageCount").toInt(),
            droppedOlderMessageCount = data.long("droppedOlderMessageCount").toInt(),
            chunkCount = data.long("chunkCount").toInt(),
            contentHash = data.str("contentHash"),
            workspaceUi = (data["workspaceUiJson"] as? String)
                ?.takeIf { it.isNotBlank() }
                ?.let { Json.parseObjectOrNull(it) }
                ?.let { workspaceUiFromMap(it) },
        )
    }

    private fun workspaceUiToMap(ui: ChatUiState): Map<String, Any?> =
        linkedMapOf(
            "draft" to ui.draft.take(ChatWorkspaceStore.MAX_DRAFT_CHARS),
            "draftTruncated" to ui.draftTruncated,
            "mode" to ui.mode.name,
            "scrollIndex" to ui.scrollIndex,
            "scrollOffsetPx" to ui.scrollOffsetPx,
            "previewFile" to ui.previewFile.take(500),
            "selectedTab" to ui.selectedTab.take(32),
            "previewDevice" to ui.previewDevice.take(16),
            "updatedAtMs" to ui.updatedAtMs,
        )

    private fun workspaceUiFromMap(m: Map<String, Any?>): ChatUiState =
        ChatUiState(
            draft = m.str("draft").take(ChatWorkspaceStore.MAX_DRAFT_CHARS),
            draftTruncated = m["draftTruncated"] as? Boolean ?: false,
            mode = enumOr(m.str("mode"), AgentMode.CODER),
            scrollIndex = m.long("scrollIndex").toInt().coerceAtLeast(-1),
            scrollOffsetPx = m.long("scrollOffsetPx").toInt().coerceAtLeast(0),
            previewFile = m.str("previewFile").ifBlank { "index.html" },
            selectedTab = m.str("selectedTab").ifBlank { "chat" },
            previewDevice = if (m.str("previewDevice") == "desktop") {
                "desktop"
            } else {
                "mobile"
            },
            updatedAtMs = m.long("updatedAtMs"),
        )

    // ------------------------------------------------------- sub-encoders

    private fun encodeCapped(value: Any?, maxBytes: Int): String {
        val json = Json.stringify(value)
        return if (utf8Bytes(json) <= maxBytes) json else Json.stringify(emptyMap<String, Any?>())
    }

    /** Newest notes first until the byte budget fills; order restored. */
    private fun encodeNotesCapped(notes: List<ChatMemoryNote>): String {
        val kept = mutableListOf<Map<String, Any?>>()
        var bytes = 2
        for (note in notes.sortedByDescending { it.updatedAtMs }) {
            val map = linkedMapOf<String, Any?>(
                "id" to note.id.take(MAX_ID_CHARS),
                "text" to note.text.take(10_000),
                "createdAtMs" to note.createdAtMs,
                "updatedAtMs" to note.updatedAtMs,
                "source" to note.source.take(32),
            )
            val size = utf8Bytes(Json.stringify(map)) + 1
            // Skip an oversized note; older smaller notes still fit.
            if (bytes + size > MAX_NOTES_JSON_BYTES) continue
            kept += map
            bytes += size
        }
        return Json.stringify(kept.reversed())
    }

    private fun decodeNotes(json: String?): List<ChatMemoryNote> {
        val root = Json.parseOrNull(json)?.asArray() ?: return emptyList()
        return root.items.mapNotNull { item ->
            val map = item.toPlain() as? Map<*, *> ?: return@mapNotNull null
            @Suppress("UNCHECKED_CAST")
            val m = map as Map<String, Any?>
            val text = m.str("text")
            if (text.isBlank()) return@mapNotNull null
            ChatMemoryNote(
                id = m.str("id").ifBlank { "note-" + UUID.randomUUID().toString() },
                text = text,
                createdAtMs = m.long("createdAtMs"),
                updatedAtMs = m.long("updatedAtMs"),
                source = m.str("source").ifBlank { "user" },
            )
        }
    }

    private fun encodeManifestCapped(entries: List<ChatFileManifestEntry>): String {
        val kept = mutableListOf<Map<String, Any?>>()
        var bytes = 2
        for (entry in entries.sortedBy { it.path }.take(MAX_MANIFEST_ENTRIES)) {
            val map = linkedMapOf<String, Any?>(
                "path" to entry.path.take(500),
                "isDirectory" to entry.isDirectory,
                "sizeBytes" to entry.sizeBytes,
                "modifiedAtMs" to entry.modifiedAtMs,
            )
            val size = utf8Bytes(Json.stringify(map)) + 1
            if (bytes + size > MAX_MANIFEST_JSON_BYTES) continue
            kept += map
            bytes += size
        }
        return Json.stringify(kept)
    }

    private fun decodeManifest(json: String?): List<ChatFileManifestEntry> {
        val root = Json.parseOrNull(json)?.asArray() ?: return emptyList()
        return root.items.mapNotNull { item ->
            val map = item.toPlain() as? Map<*, *> ?: return@mapNotNull null
            @Suppress("UNCHECKED_CAST")
            val m = map as Map<String, Any?>
            val path = m.str("path")
            if (path.isBlank()) return@mapNotNull null
            ChatFileManifestEntry(
                path = path,
                isDirectory = m["isDirectory"] as? Boolean ?: false,
                sizeBytes = m.long("sizeBytes"),
                modifiedAtMs = m.long("modifiedAtMs"),
            )
        }
    }

    fun activityToMap(a: ChatActivitySummary): Map<String, Any?> = linkedMapOf(
        "messageCount" to a.messageCount,
        "userMessageCount" to a.userMessageCount,
        "assistantMessageCount" to a.assistantMessageCount,
        "toolCallCount" to a.toolCallCount,
        "toolCallsByStatus" to a.toolCallsByStatus.entries.take(50)
            .associate { it.key.take(MAX_NAME_CHARS) to it.value },
        "topTools" to a.topTools.take(10).map { it.take(MAX_NAME_CHARS) },
        "lastToolName" to a.lastToolName.take(MAX_NAME_CHARS),
        "lastActivityAtMs" to a.lastActivityAtMs,
        "totalToolDurationMs" to a.totalToolDurationMs,
        "lines" to a.lines.takeLast(MAX_ACTIVITY_LINES).map { it.take(500) },
    )

    fun activityFromMap(m: Map<String, Any?>): ChatActivitySummary =
        ChatActivitySummary(
            messageCount = m.long("messageCount").toInt(),
            userMessageCount = m.long("userMessageCount").toInt(),
            assistantMessageCount = m.long("assistantMessageCount").toInt(),
            toolCallCount = m.long("toolCallCount").toInt(),
            toolCallsByStatus = (m["toolCallsByStatus"] as? Map<*, *>)
                ?.entries?.mapNotNull { (k, v) ->
                    val key = k as? String ?: return@mapNotNull null
                    val value = (v as? Number)?.toInt() ?: return@mapNotNull null
                    key to value
                }?.toMap() ?: emptyMap(),
            topTools = (m["topTools"] as? List<*>)
                ?.mapNotNull { it as? String } ?: emptyList(),
            lastToolName = m.str("lastToolName"),
            lastActivityAtMs = m.long("lastActivityAtMs"),
            totalToolDurationMs = m.long("totalToolDurationMs"),
            lines = (m["lines"] as? List<*>)
                ?.mapNotNull { it as? String } ?: emptyList(),
        )

    fun checkpointToMap(c: TurnCheckpoint): Map<String, Any?> = linkedMapOf(
        "sessionId" to c.sessionId.take(MAX_ID_CHARS),
        "turnId" to c.turnId.take(MAX_ID_CHARS),
        "round" to c.round,
        "state" to c.state.take(64),
        "updatedAtMs" to c.updatedAtMs,
        "partialTextTail" to c.partialTextTail.takeLast(MAX_CHECKPOINT_TAIL_CHARS),
    )

    fun checkpointFromMap(m: Map<String, Any?>): TurnCheckpoint? {
        val sessionId = m.str("sessionId")
        if (sessionId.isBlank()) return null
        return TurnCheckpoint(
            sessionId = sessionId,
            turnId = m.str("turnId"),
            round = m.long("round").toInt(),
            state = m.str("state").ifBlank { "interrupted" },
            updatedAtMs = m.long("updatedAtMs"),
            partialTextTail = m.str("partialTextTail"),
        )
    }

    // ------------------------------------------------------------ messages

    /** SessionStore-shaped message map; second value = was truncated. */
    private fun messageToMap(
        m: ChatMessage,
        contentCap: Int,
        toolJsonCap: Int,
    ): Pair<Map<String, Any?>, Boolean> {
        var truncated = m.content.length > contentCap ||
            m.toolCalls.size > MAX_TOOL_CALLS_PER_MESSAGE ||
            m.attachments.size > MAX_ATTACHMENTS_PER_MESSAGE
        val content = if (m.content.length > contentCap) {
            m.content.take(contentCap) + TRUNCATION_MARKER
        } else {
            m.content
        }
        // Every string field is capped, identity fields included:
        // one pathological id/model/name must not make a chunk
        // exceed the Firestore doc limit and fail sync forever.
        if (m.id.length > MAX_ID_CHARS || m.sessionId.length > MAX_ID_CHARS ||
            m.model.length > MAX_NAME_CHARS ||
            (m.checkpointId?.length ?: 0) > MAX_ID_CHARS
        ) {
            truncated = true
        }
        val map = linkedMapOf<String, Any?>(
            "id" to m.id.take(MAX_ID_CHARS),
            "sessionId" to m.sessionId.take(MAX_ID_CHARS),
            "role" to m.role.name,
            "content" to content,
            "createdAtMs" to m.createdAtMs,
            "model" to m.model.take(MAX_NAME_CHARS),
            "toolCalls" to m.toolCalls.take(MAX_TOOL_CALLS_PER_MESSAGE).map { tc ->
                // Oversized tool JSON becomes a valid stub object,
                // never a take()-truncated invalid JSON string that
                // would break tool replay on the other device.
                val arguments = if (tc.argumentsJson.length > toolJsonCap) {
                    truncated = true
                    TRUNCATED_JSON_STUB
                } else {
                    tc.argumentsJson
                }
                val result = if ((tc.resultJson?.length ?: 0) > toolJsonCap) {
                    truncated = true
                    TRUNCATED_JSON_STUB
                } else {
                    tc.resultJson
                }
                if (tc.summary.length > MAX_SUMMARY_CHARS ||
                    tc.id.length > MAX_ID_CHARS || tc.name.length > MAX_NAME_CHARS
                ) {
                    truncated = true
                }
                linkedMapOf<String, Any?>(
                    "id" to tc.id.take(MAX_ID_CHARS),
                    "name" to tc.name.take(MAX_NAME_CHARS),
                    "argumentsJson" to arguments,
                    "status" to tc.status.name,
                    "resultJson" to result,
                    "summary" to tc.summary.take(MAX_SUMMARY_CHARS),
                    "startedAtMs" to tc.startedAtMs,
                    "finishedAtMs" to tc.finishedAtMs,
                )
            },
            "attachments" to m.attachments.take(MAX_ATTACHMENTS_PER_MESSAGE).map { a ->
                linkedMapOf<String, Any?>(
                    "id" to a.id.take(MAX_ID_CHARS),
                    "name" to a.name.take(MAX_NAME_CHARS),
                    "mimeType" to a.mimeType.take(200),
                    // Bytes/URIs stay on the original device.
                    "uri" to "",
                    "sizeBytes" to a.sizeBytes,
                    "localOnly" to true,
                )
            },
            "isError" to m.isError,
            "checkpointId" to m.checkpointId?.take(MAX_ID_CHARS),
            "durationMs" to m.durationMs,
            "truncated" to truncated,
        )
        return map to truncated
    }

    private fun messageFromMap(m: Map<String, Any?>, chatId: String): ChatMessage? {
        val id = m["id"] as? String ?: return null
        if (id.isBlank()) return null
        return ChatMessage(
            id = id,
            sessionId = chatId,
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
                    uri = "",
                    sizeBytes = map.long("sizeBytes"),
                )
            } ?: emptyList(),
            isStreaming = false,
            isError = m["isError"] as? Boolean ?: false,
            checkpointId = m["checkpointId"] as? String,
            durationMs = m.long("durationMs"),
        )
    }

    private fun utf8Bytes(text: String): Int =
        text.toByteArray(Charsets.UTF_8).size

    private fun Map<String, Any?>.str(key: String): String =
        this[key] as? String ?: ""

    private fun Map<String, Any?>.long(key: String): Long =
        (this[key] as? Number)?.toLong() ?: 0L

    private inline fun <reified T : Enum<T>> enumOr(name: String, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: fallback
}

// ------------------------------------------------------------- local state

/**
 * Per-chat sidecar state that has no other local store: memory
 * notes, activity lines, the last checkpoint seen for the chat,
 * deletion tombstones awaiting push, and which account (by uid hash)
 * the chat belongs to. One JSON file in `filesDir/chat-sync/`,
 * fsync'd atomic writes on a process-wide lock, corrupt file moved
 * aside (capped), exists-but-unreadable throws instead of reading
 * as empty — same contract as [SessionStore], because wiping this
 * file would erase every tombstone and owner stamp and re-enable
 * resurrection / cross-account adoption. Holds no secrets and no
 * uid in plain text.
 */
internal class ChatSyncLocalState(private val dir: File) {

    data class Entry(
        val ownerUidHash: String = "",
        val memoryNotes: List<ChatMemoryNote> = emptyList(),
        val activityLines: List<String> = emptyList(),
        val checkpoint: TurnCheckpoint? = null,
        val deletedAtMs: Long = 0L,
        val updatedAtMs: Long = 0L,
        val lastSyncedUpdatedAtMs: Long = 0L,
    ) {
        /** Unowned chats (never synced) may be adopted by any account. */
        fun ownedBy(uid: String): Boolean =
            ownerUidHash.isEmpty() || ownerUidHash == uidHash(uid)
    }

    private val file: File get() = File(dir, STATE_FILE)

    init {
        synchronized(LOCK) {
            if (!dir.exists()) dir.mkdirs()
            val cutoff = System.currentTimeMillis() - STALE_TMP_MS
            dir.listFiles()
                ?.filter {
                    it.name.contains(".tmp-") && it.lastModified() in 1 until cutoff
                }
                ?.forEach { runCatching { it.delete() } }
        }
    }

    fun get(chatId: String): Entry = synchronized(LOCK) {
        readAll()[chatId] ?: Entry()
    }

    fun all(): Map<String, Entry> = synchronized(LOCK) { readAll() }

    fun update(chatId: String, transform: (Entry) -> Entry): Entry =
        synchronized(LOCK) {
            val all = readAll().toMutableMap()
            val updated = transform(all[chatId] ?: Entry())
            all[chatId] = updated
            writeAll(all)
            updated
        }

    /**
     * Record a deletion tombstone, clearing every content field
     * (notes/activity/checkpoint): only the tombstone stamp and the
     * owner hash remain, so nothing private survives the delete or
     * comes back on a resurrect-by-edit. Newest stamp wins.
     */
    fun recordTombstone(chatId: String, deletedAtMs: Long, ownerUidHash: String) {
        update(chatId) { entry ->
            Entry(
                ownerUidHash = ownerUidHash.ifBlank { entry.ownerUidHash },
                deletedAtMs = maxOf(entry.deletedAtMs, deletedAtMs),
                updatedAtMs = maxOf(entry.deletedAtMs, deletedAtMs),
                lastSyncedUpdatedAtMs = entry.lastSyncedUpdatedAtMs,
            )
        }
    }

    private fun readAll(): Map<String, Entry> {
        if (!file.exists()) return emptyMap()
        if (!file.isFile) throw IOException("Not a readable file: ${file.name}")
        // IOException propagates: never read as empty and then write
        // back a one-entry file over every chat's tombstones/owners.
        val text = file.readText(Charsets.UTF_8)
        if (text.isBlank()) {
            quarantine()
            return emptyMap()
        }
        val root = Json.parseObjectOrNull(text)
        if (root == null) {
            quarantine()
            return emptyMap()
        }
        return root.entries.mapNotNull { (chatId, value) ->
            val map = value as? Map<*, *> ?: return@mapNotNull null
            @Suppress("UNCHECKED_CAST")
            chatId to entryFromMap(map as Map<String, Any?>)
        }.toMap()
    }

    private fun quarantine() {
        val moved = runCatching {
            file.renameTo(File(dir, "$STATE_FILE.corrupt-${System.currentTimeMillis()}"))
        }.getOrDefault(false)
        if (!moved) runCatching { file.delete() }
        dir.listFiles()
            ?.filter { it.name.startsWith("$STATE_FILE.corrupt-") }
            ?.sortedBy { it.lastModified() }
            ?.dropLast(MAX_QUARANTINE_FILES)
            ?.forEach { runCatching { it.delete() } }
    }

    private fun writeAll(all: Map<String, Entry>) {
        if (!dir.exists()) dir.mkdirs()
        val bytes = Json.stringify(all.mapValues { entryToMap(it.value) })
            .toByteArray(Charsets.UTF_8)
        val tmp = File(dir, ".$STATE_FILE.tmp-${System.nanoTime()}")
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
            runCatching {
                FileChannel.open(dir.toPath(), StandardOpenOption.READ).use {
                    it.force(true)
                }
            }
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
    }

    private fun entryToMap(e: Entry): Map<String, Any?> = linkedMapOf(
        "ownerUidHash" to e.ownerUidHash,
        "memoryNotes" to e.memoryNotes.map { note ->
            linkedMapOf<String, Any?>(
                "id" to note.id,
                "text" to note.text,
                "createdAtMs" to note.createdAtMs,
                "updatedAtMs" to note.updatedAtMs,
                "source" to note.source,
            )
        },
        "activityLines" to e.activityLines,
        "checkpoint" to e.checkpoint?.let { ChatSyncCodec.checkpointToMap(it) },
        "deletedAtMs" to e.deletedAtMs,
        "updatedAtMs" to e.updatedAtMs,
        "lastSyncedUpdatedAtMs" to e.lastSyncedUpdatedAtMs,
    )

    private fun entryFromMap(m: Map<String, Any?>): Entry = Entry(
        ownerUidHash = m["ownerUidHash"] as? String ?: "",
        memoryNotes = (m["memoryNotes"] as? List<*>)?.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            @Suppress("UNCHECKED_CAST")
            val note = map as Map<String, Any?>
            val text = note["text"] as? String ?: return@mapNotNull null
            ChatMemoryNote(
                id = note["id"] as? String ?: "note-" + UUID.randomUUID().toString(),
                text = text,
                createdAtMs = (note["createdAtMs"] as? Number)?.toLong() ?: 0L,
                updatedAtMs = (note["updatedAtMs"] as? Number)?.toLong() ?: 0L,
                source = note["source"] as? String ?: "user",
            )
        } ?: emptyList(),
        activityLines = (m["activityLines"] as? List<*>)
            ?.mapNotNull { it as? String } ?: emptyList(),
        checkpoint = (m["checkpoint"] as? Map<*, *>)?.let {
            @Suppress("UNCHECKED_CAST")
            ChatSyncCodec.checkpointFromMap(it as Map<String, Any?>)
        },
        deletedAtMs = (m["deletedAtMs"] as? Number)?.toLong() ?: 0L,
        updatedAtMs = (m["updatedAtMs"] as? Number)?.toLong() ?: 0L,
        lastSyncedUpdatedAtMs = (m["lastSyncedUpdatedAtMs"] as? Number)?.toLong() ?: 0L,
    )

    private companion object {
        const val STATE_FILE = "state.json"
        const val MAX_QUARANTINE_FILES = 3
        const val STALE_TMP_MS = 60L * 60L * 1000L

        /** One lock for every instance in the process. */
        val LOCK = Any()
    }
}
