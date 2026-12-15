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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Per-chat Firestore sync (local-first) for signed-in users.
 *
 * Cloud layout — the `nexus_users/{uid}` doc itself is never written
 * (site invariant); everything lives under it:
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
 * Conventions: `ownerUid` + `schemaVersion`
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
 * // turn/pending-turn/cache-save job in the UI layer. It checks
 * // ownership FIRST (signed-in as another account, or signed-out
 * // for a synced chat, it refuses and touches NOTHING — the caller
 * // must honour RefusedOwnership (typed, pass 4 C1) and Failed,
 * // and must NOT fall through to its own
 * // workspace/session delete), then tombstones locally, deletes
 * // session + workspace/project + sidecar content + the global
 * // checkpoint prefs, then pushes the cloud tombstone. Retrying
 * // deleteChat is idempotent and never re-stamps the tombstone;
 * // once it returns, REMOVE the id from any persisted UI
 * // deleted-ids set — never retry deletes on every launch, or a
 * // chat revived on another device is re-deleted forever. When a
 * // sync returns Pulled for an id in that set, remove it too.
 * // Pre-check before optimistic UI removal: chatSync.canDelete(id).
 * lifecycleScope.launch {
 *     when (val outcome = chatSync.deleteChat(sessionId)) {
 *         is ChatSyncOutcome.RefusedOwnership,
 *         is ChatSyncOutcome.Failed -> { /* refused/failed: keep chat */ }
 *         else -> { /* deleted/queued: clear UI deleted-set entry */ }
 *     }
 * }
 *
 * // Per-chat draft: ONE store — the workspace. Save on text change
 * // (debounced) + chat switch, restore on chat open. No prefs
 * // drafts_json mirror (two stores diverge and sync wipes drafts):
 * workspaceStore.patchUiState(sessionId, draft = text)
 * val draft = workspaceStore.uiState(sessionId, chatSync.currentOwnerHash()).draft
 *
 * // Drawer: hide other accounts' chats (signed-out sees unowned only):
 * val visible = sessionStore.listSessionsForOwner(chatSync.currentOwnerHash())
 *
 * // Sign-out, in order, while the uid is still valid:
 * lifecycleScope.launch {
 *     chatSync.flushAll()                 // push everything local
 *     workspaceStore.clearDraftsForOwner(chatSync.currentOwnerHash() ?: "")
 *     AuthManager.signOut()
 *     chatSync.cancelPending()            // epoch++: in-flight rounds abort
 * }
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
    /** Pinned notes survive eviction; round-trips through sync (L2). */
    val pinned: Boolean = false,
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
    /** Per-chat build checkpoint (plan/files/tools/phase), when one exists. */
    val buildCheckpoint: BuildCheckpoint? = null,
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
    /** True when [fileManifest] hit its cap (pass 3 M7). */
    val fileManifestTruncated: Boolean = false,
    /** True when the cloud notes slice hit its cap (slice J). */
    val notesTruncated: Boolean = false,
    /** Unclamped cloud stamp (pass 5 H5 future-stamp repair). */
    val rawUpdatedAtMs: Long = updatedAtMs,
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

    /**
     * TYPED ownership refusal (pass 4 C1): the chat belongs to a
     * different account, or to a signed-in account while signed
     * out. Nothing was touched. Callers must match on this TYPE —
     * never on reason substrings — and must NOT fall through to
     * their own workspace/session delete on this outcome (or on
     * [Failed]): that fallthrough destroyed owned chats and then
     * pushed the tombstone on the owner's next sign-in.
     */
    data class RefusedOwnership(
        val chatId: String,
        val reason: String,
        /** True when signed out deleting a synced (owned) chat. */
        val signedOut: Boolean = false,
    ) : ChatSyncOutcome

    /**
     * Failure with stage (pass 5 H6): [localDeleteApplied] false =
     * nothing local was touched, the caller must KEEP its persisted
     * deleted-id and retry; true = local delete landed and only the
     * cloud push failed, the caller may retire the UI id and must
     * DROP any held draft (never restore it into a dead chat).
     */
    data class Failed(
        val chatId: String?,
        val message: String,
        val localDeleteApplied: Boolean = false,
    ) : ChatSyncOutcome {
        /** True when a launch retry must re-attempt the delete. */
        val retryDelete: Boolean get() = !localDeleteApplied
    }
}

/** Aggregate result of [ChatSync.restoreAll]. */
data class ChatRestoreResult(
    val restoredChatIds: List<String> = emptyList(),
    val pushedChatIds: List<String> = emptyList(),
    val deletedChatIds: List<String> = emptyList(),
    val upToDateCount: Int = 0,
    val failures: List<String> = emptyList(),
    val unavailableReason: String? = null,
    /** Cloud docs skipped as malformed/mismatched (pass 4 M7). */
    val skippedDocCount: Int = 0,
    /** True when paging hit the safety cap with docs remaining. */
    val truncated: Boolean = false,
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

    /**
     * True when [chatId] is tombstoned locally. Tombstone wins over
     * a coexisting row (crash mid-delete zombie, pass 3 H1).
     */
    fun isDeletedLocally(chatId: String): Boolean =
        sessions.deletedAtMs(chatId) > 0L ||
            localState.get(chatId).deletedAtMs > 0L ||
            workspaces.deletedAtMs(chatId) > 0L

    /**
     * Owning account uid hash from any store (sidecar incl. pending
     * queued-push owner, session stamp, workspace marker); "" when
     * never owned. For delete/drawer pre-checks.
     */
    fun ownerHashOf(chatId: String): String {
        // Fail CLOSED on any corrupt store (pass 4 H3): a read
        // failure returns a foreign sentinel, never "" = unowned,
        // so a corrupt owners/sidecar file cannot make every chat
        // adoptable/deletable by whoever is signed in.
        // Slice J: EVERY stamp is consulted, not the first
        // non-blank one. A sidecar naming the current account must
        // not mask a session/workspace stamp naming another — any
        // foreign stamp refuses, so conflicting stamps resolve to
        // the foreign sentinel (owned by nobody, deletable by
        // nobody) instead of whichever store was read first.
        val state = runCatching { localState.get(chatId) }
            .getOrElse { return FOREIGN_OWNER }
        val sessionOwner = runCatching { sessions.ownerHash(chatId) }
            .getOrElse { return FOREIGN_OWNER }
        val workspaceOwner = runCatching { workspaces.ownerHash(chatId) }
            .getOrElse { return FOREIGN_OWNER }
        return resolveOwnerStamps(
            listOf(
                state.ownerUidHash, state.pendingOwnerUidHash,
                sessionOwner, workspaceOwner,
            ),
        )
    }

    /**
     * Sessions visible to the current account across ALL owner
     * stores (sidecar pending-owner + session stamp + workspace
     * marker), fail-closed on corruption. Drawer/broadcast/
     * WorkingPanel must use this (or [ownerHashOf] per id), never
     * an unfiltered list or a possibly-empty UI cache (H3/C1).
     */
    /**
     * Owner hashes for many chats (pass 5 M3, slice J): sidecar +
     * owners read once, workspace markers read for every id so a
     * foreign stamp in any store refuses. Fail-closed: a corrupt
     * store marks every id foreign.
     */
    fun ownerHashesOf(chatIds: Collection<String>): Map<String, String> {
        val sidecar = runCatching { localState.all() }.getOrNull()
            ?: return chatIds.associateWith { FOREIGN_OWNER }
        val sessionOwners = runCatching { sessions.ownersMap() }
            .getOrNull()
            ?: return chatIds.associateWith { FOREIGN_OWNER }
        // Slice J: workspace markers are read for EVERY id, not
        // only unresolved ones — a marker naming another account
        // must refuse even when sidecar/session agree on this one.
        val workspaceOwners = runCatching {
            workspaces.ownerHashes(chatIds)
        }.getOrElse {
            return chatIds.associateWith { FOREIGN_OWNER }
        }
        return chatIds.associateWith { id ->
            val entry = sidecar[id]
            resolveOwnerStamps(
                listOf(
                    entry?.ownerUidHash ?: "",
                    entry?.pendingOwnerUidHash ?: "",
                    sessionOwners[id] ?: "",
                    workspaceOwners[id] ?: FOREIGN_OWNER,
                ),
            )
        }
    }

    fun visibleSessions(): List<Session> {
        val hash = currentOwnerHash()
        val rows = sessions.listSessions()
        val owners = ownerHashesOf(rows.map { it.id })
        return rows.filter { session ->
            val owner = owners[session.id] ?: FOREIGN_OWNER
            owner.isBlank() || (hash != null && owner == hash)
        }
    }

    /**
     * Filter an already-loaded row list by an owner cache, treating
     * a cache MISS as foreign until a refresh lands (pass 5 M11):
     * the pre-refresh window must not list unknown-owner chats.
     */
    fun filterVisibleByOwnerCache(
        rows: List<Session>,
        ownerCache: Map<String, String>,
    ): List<Session> {
        val hash = currentOwnerHash()
        return rows.filter { session ->
            val owner = ownerCache[session.id] ?: return@filter false
            owner.isBlank() || (hash != null && owner == hash)
        }
    }

    /** Every chat id owned by the current account, any store (M3). */
    fun ownedChatIdsForCurrentAccount(): Set<String> {
        val hash = currentOwnerHash() ?: return emptySet()
        val ids = HashSet<String>()
        runCatching { sessions.listSessions() }
            .getOrDefault(emptyList()).forEach { ids.add(it.id) }
        runCatching { sessions.tombstones().keys }
            .getOrDefault(emptySet()).forEach { ids.add(it) }
        runCatching { localState.all().keys }
            .getOrDefault(emptySet()).forEach { ids.add(it) }
        runCatching { workspaces.knownSessionIds() }
            .getOrDefault(emptyList()).forEach { ids.add(it) }
        val owners = ownerHashesOf(ids)
        return ids.filter { owners[it] == hash }.toSet()
    }

    /** True when a prefs message cache may be served for [chatId] (M9). */
    fun canServeCachedMessages(chatId: String): Boolean =
        runCatching {
            !isDeletedLocally(chatId) && !foreignOwned(chatId)
        }.getOrDefault(false)

    /**
     * History owner gate (pass 5 H4): stored transcripts and tool
     * tasks must be gated exactly like the prefs cache. UI wiring:
     * loadMessages/selectSession/WorkingPanel call [canOpenChat]
     * before rendering and read via [storedMessagesForCurrentAccount]
     * instead of SessionStore.messages directly.
     */
    fun canOpenChat(chatId: String): Boolean = canServeCachedMessages(chatId)

    /** Stored messages, empty for a foreign/deleted/corrupt chat (H4). */
    fun storedMessagesForCurrentAccount(
        chatId: String,
        limit: Int = 0,
    ): List<ChatMessage> =
        if (!canOpenChat(chatId)) {
            emptyList()
        } else {
            runCatching { sessions.messages(chatId, limit) }
                .getOrDefault(emptyList())
        }

    /** Async [canDelete] off the main thread (pass 5 M12). */
    suspend fun canDeleteAsync(chatId: String): Boolean =
        withContext(Dispatchers.IO) { canDelete(chatId) }

    /**
     * Single draft store (pass 4 H1): composer writes go to the
     * workspace (the store sync pushes/pulls), never a prefs mirror.
     */
    /**
     * Returns true only when the draft is durably stored (pass 5
     * H3): migration callers must keep their prefs copy for every
     * id returning false. An unchanged draft is a no-op success
     * with no write and no sync round (M2).
     */
    fun saveDraft(chatId: String, draft: String): Boolean {
        if (chatId.isBlank() || runCatching {
                isDeletedLocally(chatId) || foreignOwned(chatId)
            }.getOrDefault(true)
        ) {
            return false
        }
        val current = runCatching {
            if (workspaces.workspaceExists(chatId)) {
                workspaces.uiState(chatId, currentOwnerHash()).draft
            } else {
                null
            }
        }.getOrNull()
        if (current == draft) return true
        // patchUiState -> writeStateLocked ensures the workspace;
        // a separate ensure here doubled the IO per keystroke (M2).
        val stored = runCatching {
            workspaces.patchUiState(chatId, draft = draft)
        }.getOrNull() ?: return false
        if (stored.updatedAtMs <= 0L) return false
        if (draft.isNotEmpty() && stored.draft.isEmpty()) return false
        markDirty(chatId)
        return true
    }

    /** Draft for [chatId] from the single workspace store (H1). */
    fun draftFor(chatId: String): String =
        if (runCatching { foreignOwned(chatId) }.getOrDefault(true)) {
            ""
        } else {
            runCatching {
                workspaces.uiState(chatId, currentOwnerHash()).draft
            }.getOrDefault("")
        }

    /**
     * Turn finished (pass 4 M4): clear the checkpoint in the
     * workspace AND the sidecar AND global prefs, so a stale
     * `running` checkpoint is never re-pushed/re-pulled forever.
     */
    fun clearCheckpoint(chatId: String) {
        val hadCheckpoint = runCatching {
            workspaces.checkpoint(chatId) != null ||
                localState.get(chatId).checkpoint != null ||
                sessions.buildCheckpoint(chatId) != null
        }.getOrDefault(false)
        runCatching { workspaces.markTurnFinished(chatId) }
        // Clean finish: the build checkpoint's resume point is
        // spent (event log stays in SessionStore for diagnosis).
        runCatching { sessions.clearBuildCheckpoint(chatId) }
        runCatching {
            localState.update(chatId) {
                it.copy(
                    checkpoint = null,
                    // Bump the LWW key so the clear syncs on its
                    // own (pass 5 M8), not piggybacked on an edit.
                    updatedAtMs = if (hadCheckpoint) {
                        System.currentTimeMillis()
                    } else {
                        it.updatedAtMs
                    },
                )
            }
        }
        clearGlobalCheckpointIf(chatId)
        if (hadCheckpoint) markDirty(chatId)
    }

    /**
     * True when [deleteChat] would be allowed right now: unowned
     * chat, own chat, or signed-out unowned. Signed-out deleting a
     * synced chat needs the explicit confirmed flag (pass 3 C2).
     */
    /** True when the chat is owned by an account that is not current. */
    private fun foreignOwned(chatId: String): Boolean {
        val owner = ownerHashOf(chatId)
        return owner.isNotBlank() && owner != currentOwnerHash()
    }

    fun canDelete(chatId: String): Boolean {
        val owner = ownerHashOf(chatId)
        if (owner.isBlank()) return true
        val hash = currentOwnerHash() ?: return false
        return owner == hash
    }

    /**
     * True when an owner store is corrupt for [chatId] (pass 5 H6):
     * the chat is hidden + undeletable fail-closed; UI should
     * surface it in a recovery list instead of losing it silently.
     */
    fun isOwnerStoreCorrupt(chatId: String): Boolean =
        ownerHashOf(chatId) == FOREIGN_OWNER

    /** Rows whose owner store is corrupt, for a recovery surface. */
    fun corruptOwnerSessions(rows: List<Session>): List<Session> {
        val owners = ownerHashesOf(rows.map { it.id })
        return rows.filter { owners[it.id] == FOREIGN_OWNER }
    }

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
        if (isDeletedLocally(chatId) || foreignOwned(chatId)) {
            return emptyList()
        }
        if (workspaces.workspaceExists(chatId)) {
            // Parity chat H1: signed out passes "" (unowned only),
            // never null — null means "readable by anyone" in the
            // workspace gate and leaked owned notes signed out.
            val notes = workspaces.memoryNotes(
                chatId, currentOwnerHash() ?: "",
            )
            if (notes.isNotEmpty()) {
                return notes.map {
                    ChatMemoryNote(
                        id = it.id, text = it.text,
                        createdAtMs = it.createdAtMs,
                        updatedAtMs = it.updatedAtMs, source = it.source,
                        pinned = it.pinned,
                    )
                }
            }
            // Workspace exists but empty (pass 4 L2): do not
            // resurrect notes deleted in the workspace from a stale
            // sidecar copy. Only migrate a sidecar copy that is
            // newer than the workspace state (legacy sidecar-only
            // notes), once, into the workspace.
            val sidecar = localState.get(chatId)
            if (sidecar.memoryNotes.isEmpty()) return emptyList()
            // Notes-slice stamp incl. deletions (pass 5 M7); the
            // snapshot stamp is only the legacy fallback.
            val workspaceStamp = runCatching {
                workspaces.memoryNotesUpdatedAtMs(chatId)
                    .takeIf { it > 0L }
                    ?: workspaces.snapshot(chatId, includeFileManifest = false)
                        .updatedAtMs
            }.getOrDefault(0L)
            if (sidecar.updatedAtMs <= workspaceStamp) {
                runCatching {
                    localState.update(chatId) {
                        it.copy(memoryNotes = emptyList())
                    }
                }
                return emptyList()
            }
            runCatching {
                workspaces.replaceMemoryNotes(
                    chatId,
                    sidecar.memoryNotes.map {
                        WorkspaceMemoryNote(
                            id = it.id, sessionId = chatId, text = it.text,
                            source = it.source, pinned = it.pinned,
                            createdAtMs = it.createdAtMs,
                            updatedAtMs = it.updatedAtMs,
                        )
                    },
                )
            }
            return sidecar.memoryNotes
        }
        return localState.get(chatId).memoryNotes
    }

    /**
     * Replace [chatId]'s memory notes locally (immediately durable)
     * and schedule a debounced cloud push. Works signed-out; the
     * notes ride along on the first sync after sign-in.
     */
    /** Cap sidecar notes/activity like the workspace does (M7). */
    private fun capNotes(notes: List<ChatMemoryNote>): List<ChatMemoryNote> =
        capPinnedNotes(notes, 200) { it.pinned }.map {
            it.copy(
                id = it.id.take(500)
                    .ifBlank { "note-" + UUID.randomUUID().toString() },
                text = it.text.take(10_000),
                source = it.source.take(32),
            )
        }

    private fun capLines(lines: List<String>): List<String> =
        lines.takeLast(ChatSyncCodec.MAX_ACTIVITY_LINES)
            .map { it.take(500) }

    fun setMemoryNotes(chatId: String, notes: List<ChatMemoryNote>) {
        if (isDeletedLocally(chatId) || foreignOwned(chatId)) return
        val capped = capNotes(notes)
        localState.update(chatId) {
            it.copy(memoryNotes = capped, updatedAtMs = System.currentTimeMillis())
        }
        // Mirror into the workspace (primary store) when one exists;
        // never create a workspace just to hold notes.
        if (workspaces.workspaceExists(chatId)) {
            runCatching {
                workspaces.replaceMemoryNotes(
                    chatId,
                    capped.map {
                        WorkspaceMemoryNote(
                            id = it.id, sessionId = chatId, text = it.text,
                            source = it.source, pinned = it.pinned,
                            createdAtMs = it.createdAtMs,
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
        if (isDeletedLocally(chatId) || foreignOwned(chatId)) return
        localState.update(chatId) {
            it.copy(
                activityLines = capLines(lines),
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
        if (foreignOwned(chatId)) return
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
                    memoryNotes = memoryNotes?.let { capNotes(it) }
                        ?: state.memoryNotes,
                    activityLines = activityLines
                        ?.let { capLines(it) }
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
        // Capture the account now (pass 3 H2): a debounced job must
        // not fire under whoever signs in next. Signed-out marks
        // are picked up by restore/scheduleSyncAll after sign-in.
        val uid = cleanUid()
        val epoch = ACCOUNT_EPOCH.get()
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
                syncChatExpected(chatId, uid, epoch)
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
            // Only this account's + unowned chats (H2): scheduling
            // another account's chats only produces refusals.
            val ids = sessions.listSessionsForOwner(currentOwnerHash())
                .map { it.id }.toMutableSet()
            // Draft-only chats have no session row yet (H2).
            runCatching { workspaces.knownSessionIds() }
                .getOrDefault(emptyList()).forEach { ids.add(it) }
            ids.forEach { markDirty(it) }
            tombstoneIdsForCurrentAccount().forEach { markDirty(it) }
        }
    }

    /** Tombstoned ids this account may push (own or unowned). */
    private fun tombstoneIdsForCurrentAccount(): Set<String> {
        val hash = currentOwnerHash()
        val ids = sessions.tombstones().keys +
            localState.all().filterValues { it.deletedAtMs > 0L }.keys +
            runCatching { workspaces.deletedTombstones().keys }
                .getOrDefault(emptySet())
        val owners = ownerHashesOf(ids)
        return ids.filter { chatId ->
            val owner = owners[chatId] ?: FOREIGN_OWNER
            owner.isBlank() || owner == hash
        }.toSet()
    }

    /** Run every pending debounced sync now. */
    suspend fun flush() {
        val uid = cleanUid()
        val epoch = ACCOUNT_EPOCH.get()
        val chatIds = synchronized(SCHEDULE_LOCK) {
            val ids = PENDING_JOBS.keys.toList()
            ids.forEach { PENDING_JOBS.remove(it)?.cancel() }
            ids
        }
        chatIds.forEach { syncChatExpected(it, uid, epoch) }
    }

    /**
     * Sync everything local (chats + tombstones) now. Call BEFORE
     * sign-out, while the uid is still valid, so no queued push is
     * stranded or lands under the next account.
     */
    suspend fun flushAll() {
        val uid = cleanUid()
        val epoch = ACCOUNT_EPOCH.get()
        flush()
        val ids = sessions.listSessionsForOwner(currentOwnerHash())
            .map { it.id }.toMutableSet()
        runCatching { workspaces.knownSessionIds() }
            .getOrDefault(emptyList()).forEach { ids.add(it) }
        ids.forEach { syncChatExpected(it, uid, epoch) }
        tombstoneIdsForCurrentAccount()
            .forEach { syncChatExpected(it, uid, epoch) }
    }

    /**
     * Sign-out preparation: flush everything while the uid is
     * valid, then cancel pending work and bump the account epoch
     * so no in-flight round lands under the next account. Call
     * BEFORE the actual Firebase sign-out (pass 3 H2).
     */
    suspend fun prepareSignOut() {
        prepareSignOut(timeoutMs = SIGN_OUT_FLUSH_TIMEOUT_MS)
    }

    /**
     * Sign-out preparation with a bounded flush (pass 4 M3): the
     * timeout bounds WAITING, then pending work is cancelled and
     * the epoch bumped BEFORE Firebase sign-out either way, so no
     * in-flight push lands across the account boundary. Drafts of
     * every chat owned via ANY store are cleared (H1/M3), not only
     * session-stamp owners. Returns true when the flush completed.
     * Call while the uid is still valid, before signing out.
     */
    suspend fun prepareSignOut(timeoutMs: Long): Boolean {
        val hash = currentOwnerHash()
        val ownedIds = ownedChatIdsForCurrentAccount()
        // Clear drafts FIRST, then flush (pass 5 M4/H2): the cleared
        // draft stamp now feeds the LWW key, so the flush pushes
        // the clear instead of the cloud resurrecting it next
        // sign-in. A batch already handed to Firestore's offline
        // queue cannot be recalled by any epoch check — the bounded
        // flush is the mitigation, and its result says so.
        if (hash != null) {
            runCatching { workspaces.clearDraftsForOwner(hash) }
            for (chatId in ownedIds) {
                runCatching {
                    if (workspaces.workspaceExists(chatId) &&
                        workspaces.uiState(chatId).draft.isNotEmpty()
                    ) {
                        workspaces.patchUiState(chatId, draft = "")
                    }
                }
            }
        }
        val flushed = withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
            flushAll()
            true
        } == true
        cancelPending()
        return flushed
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

    /**
     * Sync only if the account is still [expectedUid] at [epoch]
     * (restore/flush loops, pass 3 H7): an account switch mid-loop
     * aborts remaining chats instead of syncing them under the new
     * account.
     */
    private suspend fun syncChatExpected(
        chatId: String,
        expectedUid: String?,
        epoch: Long,
        prefetchedMeta: ChatSnapshot? = null,
    ): ChatSyncOutcome {
        if (expectedUid == null || cleanUid() != expectedUid ||
            epoch != ACCOUNT_EPOCH.get()
        ) {
            return unavailable("Account changed during sync.")
        }
        return mutexFor(chatId).withLock {
            syncChatSerialised(chatId, expectedUid, epoch, prefetchedMeta)
        }
    }

    private suspend fun syncChatSerialised(
        chatId: String,
        expectedUid: String? = null,
        expectedEpoch: Long? = null,
        prefetchedMeta: ChatSnapshot? = null,
    ): ChatSyncOutcome {
        val epoch = expectedEpoch ?: ACCOUNT_EPOCH.get()
        val uid = cleanUid() ?: return unavailable("Not signed in.")
        if (expectedUid != null && uid != expectedUid) {
            return unavailable("Account changed during sync.")
        }
        if (!isAvailable) return unavailable(NOT_CONFIGURED_REASON)
        val state = localState.get(chatId)
        if (!ownedByCurrentAccount(chatId, state, uid)) {
            val refused = ChatSyncOutcome.RefusedOwnership(
                chatId, "This chat belongs to a different account.",
            )
            _status.value = ChatSyncStatus.Unavailable(refused.reason)
            return refused
        }
        _status.value = ChatSyncStatus.Syncing(chatId)
        val outcome = runCatching {
            syncChatLocked(uid, chatId, epoch, prefetchedMeta)
        }
            .getOrElse { ChatSyncOutcome.Failed(chatId, plainMessage(it)) }
        _status.value = when (outcome) {
            is ChatSyncOutcome.Pushed, is ChatSyncOutcome.Pulled,
            is ChatSyncOutcome.UpToDate, is ChatSyncOutcome.DeletedLocally,
            is ChatSyncOutcome.TombstonePushed,
            -> ChatSyncStatus.Synced(System.currentTimeMillis())
            is ChatSyncOutcome.Queued -> ChatSyncStatus.Queued(chatId)
            is ChatSyncOutcome.Unavailable -> ChatSyncStatus.Unavailable(outcome.reason)
            is ChatSyncOutcome.RefusedOwnership ->
                ChatSyncStatus.Unavailable(outcome.reason)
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
        // Fail closed on corrupt owner stores (pass 4 H3).
        val sessionOwner = runCatching { sessions.ownerHash(chatId) }
            .getOrElse { return false }
        if (sessionOwner.isNotEmpty() && sessionOwner != hash) return false
        val workspaceOwner = runCatching { workspaces.ownerHash(chatId) }
            .getOrElse { return false }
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
        prefetchedMeta: ChatSnapshot? = null,
    ): ChatSyncOutcome {
        // Re-read inside the per-chat lock: tombstone/owner data
        // snapshotted before queueing on the mutex may be stale.
        val state = localState.get(chatId)
        // Tombstone wins over a coexisting row (zombie, H1): the
        // row is NOT reconciled away here, because a newer cloud
        // copy may still revive and union with local messages.
        val localDeletedAt = maxOf(
            state.deletedAtMs,
            sessions.deletedAtMs(chatId),
            workspaces.deletedAtMs(chatId),
        ).takeIf { it > 0L }
        val local = if (localDeletedAt != null) {
            null
        } else {
            buildLocalSnapshot(chatId, state)
        }
        // Restore passes its paged meta (M9: no second pull per doc).
        val pulledMeta = prefetchedMeta?.takeIf { it.session.id == chatId }
            ?: pullMainDoc(uid, chatId)
        // Future-stamp fixed point (pass 5 H5): a cloud doc stamped
        // far future decodes to now on EVERY read, always beating
        // local edits. If we already pulled this exact raw stamp,
        // its effective stamp is the clamp from that pull
        // (lastSynced), so a later local edit can out-stamp it.
        val cloudMeta = if (pulledMeta != null &&
            pulledMeta.rawUpdatedAtMs >
            System.currentTimeMillis() + FUTURE_STAMP_TOLERANCE_MS &&
            state.futureCloudRawStamp == pulledMeta.rawUpdatedAtMs &&
            state.lastSyncedUpdatedAtMs > 0L
        ) {
            pulledMeta.copy(
                updatedAtMs = state.lastSyncedUpdatedAtMs,
                session = pulledMeta.session.copy(
                    updatedAtMs = state.lastSyncedUpdatedAtMs,
                ),
            )
        } else {
            pulledMeta
        }
        if (epoch != ACCOUNT_EPOCH.get() || cleanUid() != uid) {
            return ChatSyncOutcome.Unavailable("Account changed during sync.")
        }
        // Equal stamps with different content (same-ms edits on two
        // devices) must not read up-to-date forever: tie-break on
        // the content hash, deterministically, so devices converge.
        // Exceptions (pass 3 H4/M3): a known-incomplete local apply
        // at this stamp always re-pulls; a truncated cloud copy we
        // already synced at this stamp is up-to-date (the local
        // full history hashing differently is expected, not a tie).
        // Marker + matching cloud stamp re-pulls regardless of the
        // local stamp (pass 5 H7): a superset crash left local
        // stamped newer with the workspace slice unapplied, and
        // PUSH would overwrite the cloud slice permanently.
        val pendingApply = state.pendingApplyUpdatedAtMs > 0L &&
            cloudMeta != null && !cloudMeta.deleted &&
            state.pendingApplyUpdatedAtMs == cloudMeta.updatedAtMs
        val cloudTruncated = cloudMeta != null &&
            (cloudMeta.truncatedMessageCount > 0 ||
                cloudMeta.droppedOlderMessageCount > 0)
        val alreadySyncedTruncated = cloudTruncated && cloudMeta != null &&
            state.lastSyncedUpdatedAtMs == cloudMeta.updatedAtMs &&
            local != null && local.updatedAtMs == cloudMeta.updatedAtMs
        val localHash = if (local != null && cloudMeta != null &&
            !cloudMeta.deleted &&
            local.updatedAtMs == cloudMeta.updatedAtMs &&
            cloudMeta.contentHash.isNotEmpty() &&
            !pendingApply && !alreadySyncedTruncated
        ) {
            ChatSyncCodec.contentHash(
                ChatSyncCodec.chunkMessages(local.messages).chunks,
            )
        } else {
            null
        }
        val decision = if (pendingApply) {
            ChatSyncCodec.Decision.PULL
        } else if (alreadySyncedTruncated) {
            ChatSyncCodec.Decision.UP_TO_DATE
        } else {
            ChatSyncCodec.decide(
                localUpdatedAtMs = local?.updatedAtMs,
                localDeletedAtMs = localDeletedAt,
                cloudUpdatedAtMs = cloudMeta?.updatedAtMs,
                cloudDeleted = cloudMeta?.deleted == true,
                localContentHash = localHash,
                cloudContentHash = cloudMeta?.contentHash
                    ?.takeIf { it.isNotEmpty() },
            )
        }
        return when (decision) {
            ChatSyncCodec.Decision.UP_TO_DATE -> {
                if (cloudMeta?.deleted == true) {
                    // Both-tombstoned or cloud-only tombstone: run
                    // the full local cleanup either way, so no
                    // workspace/sidecar content survives (M10).
                    val stamp = maxOf(
                        cloudMeta.updatedAtMs, localDeletedAt ?: 0L,
                    )
                    sessions.deleteSession(chatId, stamp)
                    runCatching {
                        workspaces.deleteWorkspace(chatId, deletedAtMs = stamp)
                    }
                    localState.recordTombstone(chatId, stamp, uidHash(uid))
                    if (localDeletedAt == null) {
                        return ChatSyncOutcome.DeletedLocally(chatId)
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
                if (cloudMeta == null && state.lastSyncedUpdatedAtMs == 0L &&
                    state.ownerUidHash.isBlank() &&
                    state.pendingOwnerUidHash.isBlank() &&
                    ownerHashOf(chatId).isBlank() &&
                    isLocallyGeneratedId(chatId)
                ) {
                    // Never synced, cloud doc checked absent THIS
                    // round, and the id was generated on this device
                    // (pass 4 H7): creating a cloud tombstone only
                    // fills the restore window forever. A non-local
                    // id may exist on another device — push.
                    ChatSyncOutcome.UpToDate(chatId, stamp)
                } else {
                    pushTombstone(uid, chatId, stamp, epoch)
                }
            }
            ChatSyncCodec.Decision.PULL -> {
                val snapshot = pullSnapshot(uid, cloudMeta!!)
                    ?: return ChatSyncOutcome.Failed(
                        chatId,
                        "Cloud chat copy is incomplete or damaged; " +
                            "local history kept.",
                    )
                if (epoch != ACCOUNT_EPOCH.get() || cleanUid() != uid) {
                    return ChatSyncOutcome.Unavailable(
                        "Account changed during sync.",
                    )
                }
                val needsPush = applyPulled(uid, snapshot, local)
                if (snapshot.rawUpdatedAtMs >
                    System.currentTimeMillis() + FUTURE_STAMP_TOLERANCE_MS
                ) {
                    // Repair the future-stamped cloud doc now (H5):
                    // push the applied copy at its clamped stamp so
                    // the cloud stops decoding to a receding now.
                    val repaired = buildLocalSnapshot(
                        chatId, localState.get(chatId),
                    )
                    if (repaired != null &&
                        epoch == ACCOUNT_EPOCH.get() && cleanUid() == uid
                    ) {
                        runCatching { pushSnapshot(uid, repaired, epoch) }
                    }
                } else if (needsPush) {
                    // Truncated union produced a superset: push it
                    // once so other devices get the full history
                    // (M3). Debounced; alreadySyncedTruncated stops
                    // the ping-pong after that push lands.
                    markDirty(chatId)
                }
                ChatSyncOutcome.Pulled(snapshot)
            }
            ChatSyncCodec.Decision.DELETE_LOCAL -> {
                val stamp = cloudMeta?.updatedAtMs ?: System.currentTimeMillis()
                sessions.deleteSession(chatId, stamp)
                runCatching { workspaces.deleteWorkspace(chatId, deletedAtMs = stamp) }
                localState.recordTombstone(chatId, stamp, uidHash(uid))
                clearGlobalCheckpointIf(chatId)
                ChatSyncOutcome.DeletedLocally(chatId)
            }
        }
    }

    /** Clear AgentEngine's global checkpoint prefs when they name [chatId]. */
    private fun clearGlobalCheckpointIf(chatId: String) {
        runCatching {
            val prefs = appContext.getSharedPreferences(
                CHECKPOINT_PREFS, Context.MODE_PRIVATE,
            )
            if (prefs.getString("cp_session_id", null) == chatId) {
                prefs.edit().clear().apply()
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
        // Account-epoch guard (pass 3 H7): capture uid+epoch and
        // abort the whole loop if either changes, so remaining
        // chats never sync under a different account.
        val epoch = ACCOUNT_EPOCH.get()
        fun accountStillCurrent(): Boolean =
            cleanUid() == uid && epoch == ACCOUNT_EPOCH.get()
        _status.value = ChatSyncStatus.Syncing(null)
        val restored = mutableListOf<String>()
        val pushed = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val failures = mutableListOf<String>()
        var upToDate = 0

        var skippedDocs = 0
        var restoreTruncated = false
        val cloudMetas = runCatching {
            val metas = mutableListOf<ChatSnapshot>()
            var lastDoc: com.google.firebase.firestore.DocumentSnapshot? = null
            // Page until a short page (pass 4 M7): no orderBy on
            // updatedAtMs (Firestore silently excludes docs missing
            // that field — legacy/partial docs must reconcile too),
            // malformed docs are counted, not slot-eating, and the
            // safety cap is far beyond the old 2000 with truncation
            // reported instead of silent.
            for (page in 0 until MAX_RESTORE_PAGES) {
                if (!accountStillCurrent()) {
                    throw IllegalStateException(
                        "Account changed during restore.",
                    )
                }
                var query = chatsRef(uid)
                    .orderBy(
                        com.google.firebase.firestore.FieldPath.documentId(),
                    )
                    .limit(MAX_CHATS_PER_RESTORE.toLong())
                if (lastDoc != null) query = query.startAfter(lastDoc)
                val snapshot = withTimeoutOrNull(TIMEOUT_MS) {
                    query.get().awaitTask()
                } ?: throw IllegalStateException("Chat restore timed out.")
                if (snapshot.documents.isEmpty()) break
                lastDoc = snapshot.documents.last()
                for (doc in snapshot.documents) {
                    val meta = doc.data
                        ?.let { ChatSyncCodec.mainDocFromMap(it, uid) }
                        ?.takeIf {
                            ChatSyncCodec.docIdFor(it.session.id) == doc.id
                        }
                    if (meta == null) skippedDocs++ else metas += meta
                }
                if (snapshot.documents.size < MAX_CHATS_PER_RESTORE) break
                if (page == MAX_RESTORE_PAGES - 1) restoreTruncated = true
            }
            metas.sortedByDescending { it.updatedAtMs }
        }.getOrElse {
            _status.value = ChatSyncStatus.Failed(plainMessage(it))
            return ChatRestoreResult(
                failures = listOf(plainMessage(it)),
                skippedDocCount = skippedDocs,
                truncated = restoreTruncated,
            )
        }

        val cloudIds = cloudMetas.map { it.session.id }.toSet()
        // Bounded-parallel restore with the paged meta prefetched
        // (pass 5 M9): no sequential 15s-per-chat re-pull. Result
        // (skipped/truncated/failures) is returned for the UI to
        // surface — callers must not discard it.
        if (accountStillCurrent()) {
            // Bounded restore parallelism (memory/OOM M1): each
            // pull holds up to MAX_CHUNKS chunk docs plus parsed
            // messages, so 4-way restore multiplied that peak.
            val gate = Semaphore(MAX_RESTORE_PARALLEL)
            val outcomes = coroutineScope {
                cloudMetas.map { meta ->
                    async {
                        gate.withPermit {
                            if (!accountStillCurrent()) {
                                meta.session.id to ChatSyncOutcome.Unavailable(
                                    "Account changed during restore.",
                                )
                            } else {
                                meta.session.id to runCatching {
                                    syncChatExpected(
                                        meta.session.id, uid, epoch,
                                        prefetchedMeta = meta,
                                    )
                                }.getOrElse {
                                    ChatSyncOutcome.Failed(
                                        meta.session.id, plainMessage(it),
                                    )
                                }
                            }
                        }
                    }
                }.map { it.await() }
            }
            for ((chatId, outcome) in outcomes) {
                when (outcome) {
                    is ChatSyncOutcome.Pulled -> restored += chatId
                    is ChatSyncOutcome.Pushed, is ChatSyncOutcome.Queued,
                    is ChatSyncOutcome.TombstonePushed,
                    -> pushed += chatId
                    is ChatSyncOutcome.DeletedLocally -> deleted += chatId
                    is ChatSyncOutcome.UpToDate -> upToDate++
                    is ChatSyncOutcome.Unavailable ->
                        failures += outcome.reason
                    is ChatSyncOutcome.RefusedOwnership ->
                        failures += outcome.reason
                    is ChatSyncOutcome.Failed -> failures += outcome.message
                }
            }
        } else {
            failures += "Account changed during restore."
        }
        // Local-only chats (created signed-out, or never synced) go
        // up — this account's and unowned only (H2); local
        // tombstones the cloud never saw go up as tombstones.
        if (accountStillCurrent()) {
            val localIds = sessions.listSessionsForOwner(uidHash(uid))
                .map { it.id }.toMutableSet()
            runCatching { workspaces.knownSessionIds() }
                .getOrDefault(emptyList()).forEach { localIds.add(it) }
            for (localId in localIds) {
                if (!accountStillCurrent()) break
                if (localId in cloudIds) continue
                val session = Session(id = localId)
                when (val outcome = syncChatExpected(session.id, uid, epoch)) {
                    is ChatSyncOutcome.Pushed, is ChatSyncOutcome.Queued ->
                        pushed += session.id
                    is ChatSyncOutcome.UpToDate -> upToDate++
                    is ChatSyncOutcome.Unavailable -> failures += outcome.reason
                    is ChatSyncOutcome.Failed -> failures += outcome.message
                    else -> Unit
                }
            }
        }
        if (accountStillCurrent()) {
            for (chatId in tombstoneIdsForCurrentAccount()) {
                if (!accountStillCurrent()) break
                if (chatId !in cloudIds) {
                    when (val outcome = syncChatExpected(chatId, uid, epoch)) {
                        is ChatSyncOutcome.TombstonePushed,
                        is ChatSyncOutcome.Queued,
                        -> pushed += chatId
                        is ChatSyncOutcome.Failed -> failures += outcome.message
                        else -> Unit
                    }
                }
            }
        }
        if (accountStillCurrent()) {
            runCatching { pruneTombstones(uid, cloudMetas) }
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
            skippedDocCount = skippedDocs,
            truncated = restoreTruncated,
        )
    }

    /**
     * Tombstone GC (pass 3 H7/M8): local tombstones older than
     * [TOMBSTONE_RETENTION_MS] whose delete is acknowledged
     * (sidecar lastSynced >= deletedAt) or never synced are pruned
     * from all three stores; matching aged cloud tombstone docs
     * are deleted so they stop filling the restore window. A
     * device offline longer than the retention window can
     * resurrect a pruned delete — that is the accepted trade-off.
     */
    private suspend fun pruneTombstones(
        uid: String,
        cloudMetas: List<ChatSnapshot>,
    ) {
        val cutoff = System.currentTimeMillis() - TOMBSTONE_RETENTION_MS
        if (cutoff <= 0L) return
        val entries = localState.all()
        // Keep-set across ALL THREE stores (pass 4 H5): a delete
        // recorded only in SessionStore/workspace (owner only in
        // owners.json/marker, no sidecar entry) must not be pruned
        // while a live cloud copy may exist on another device.
        val tombstoneIds = HashSet<String>()
        entries.filterValues { it.deletedAtMs > 0L }.keys
            .forEach { tombstoneIds.add(it) }
        runCatching { sessions.tombstones().keys }
            .getOrDefault(emptySet()).forEach { tombstoneIds.add(it) }
        // Workspace-only tombstones included (pass 5 M6).
        val workspaceTombstones = runCatching {
            workspaces.deletedTombstones()
        }.getOrDefault(emptyMap())
        workspaceTombstones.keys.forEach { tombstoneIds.add(it) }
        val sessionTombstones = runCatching { sessions.tombstones() }
            .getOrDefault(emptyMap())
        val keep = tombstoneIds.filter { chatId ->
            val entry = entries[chatId]
            val deletedAt = maxOf(
                entry?.deletedAtMs ?: 0L,
                sessionTombstones[chatId] ?: 0L,
                workspaceTombstones[chatId] ?: 0L,
            )
            if (deletedAt <= 0L) return@filter false
            val acknowledged = entry != null &&
                entry.lastSyncedUpdatedAtMs >= deletedAt &&
                entry.lastSyncedUpdatedAtMs > 0L
            if (acknowledged) return@filter false
            // Unacknowledged deletes are ALWAYS kept (pass 5 M6):
            // blank-owner / never-synced deletes may still exist on
            // another device; ageing them out resurrects the chat.
            true
        }.toSet()
        sessions.pruneTombstones(cutoff, keep)
        workspaces.pruneDeletedTombstones(cutoff, keep)
        localState.pruneTombstones(cutoff, keep)
        val agedCloud = cloudMetas.filter {
            it.deleted && it.updatedAtMs in 1 until cutoff &&
                it.session.id !in keep &&
                sessions.getSession(it.session.id) == null
        }
        // Loop in batches until none remain (pass 4 M10 shape):
        // one 500-batch must not leave aged tombstones forever.
        for (batchIds in agedCloud.chunked(MAX_BATCH_WRITES)) {
            val batch = firestore().batch()
            batchIds.forEach { batch.delete(chatRef(uid, it.session.id)) }
            withTimeoutOrNull(TIMEOUT_MS) { batch.commit().awaitTask() }
                ?: break
        }
    }

    /**
     * Delete [chatId] everywhere, in an order that cannot resurrect:
     * ownership is checked BEFORE anything local is touched (account
     * B must not delete account A's chat or tombstone it; signed-out
     * deleting a synced chat needs [confirmedOwnedDelete]), then —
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
    suspend fun deleteChat(
        chatId: String,
        deletedAtMs: Long? = null,
        confirmedOwnedDelete: Boolean = false,
    ): ChatSyncOutcome {
        if (chatId.isBlank()) return unavailable("No chat id.")
        synchronized(SCHEDULE_LOCK) { PENDING_JOBS.remove(chatId)?.cancel() }
        // Never throws (pass 4 C1): an exception outcome must be a
        // typed Failed the caller can honour, not a null/exception
        // that falls through to a local delete.
        var localDeleteApplied = false
        return runCatching {
            mutexFor(chatId).withLock {
                deleteChatLocked(
                    chatId, deletedAtMs, confirmedOwnedDelete,
                ) { localDeleteApplied = true }
            }
        }.getOrElse {
            ChatSyncOutcome.Failed(
                chatId, plainMessage(it),
                localDeleteApplied = localDeleteApplied,
            )
        }
    }

    private suspend fun deleteChatLocked(
        chatId: String,
        deletedAtMs: Long?,
        confirmedOwnedDelete: Boolean,
        onLocalDeleteApplied: () -> Unit = {},
    ): ChatSyncOutcome {
        val uid = cleanUid()
        val state = localState.get(chatId)
        // Ownership BEFORE anything local is touched (pass 3 C2,
        // pass 4 C1 typed): signed in as another account always
        // refuses; signed-out deleting a synced (owned) chat
        // refuses unless explicitly confirmed. Refusal touches
        // NOTHING and is a distinct type, not a reason substring.
        val owner = ownerHashOf(chatId)
        if (owner.isNotBlank()) {
            val hash = uid?.let { uidHash(it) }
            if (hash != null && owner != hash) {
                val refused = ChatSyncOutcome.RefusedOwnership(
                    chatId,
                    "This chat belongs to a different account.",
                )
                _status.value = ChatSyncStatus.Unavailable(refused.reason)
                return refused
            }
            if (hash == null && !confirmedOwnedDelete) {
                val refused = ChatSyncOutcome.RefusedOwnership(
                    chatId,
                    "This chat belongs to a signed-in account; " +
                        "sign in to delete it, or confirm the delete.",
                    signedOut = true,
                )
                _status.value = ChatSyncStatus.Unavailable(refused.reason)
                return refused
            }
        }
        // Stamp (C1): explicit original stamp, else reuse an
        // existing tombstone when no live row remains (retry is
        // idempotent, never re-stamps), else now.
        val existingStamp = maxOf(
            state.deletedAtMs,
            sessions.deletedAtMs(chatId),
            workspaces.deletedAtMs(chatId),
        )
        val hasLiveRow = sessions.getSession(chatId) != null
        val stamp = when {
            deletedAtMs != null && deletedAtMs > 0L ->
                maxOf(existingStamp, deletedAtMs)
            existingStamp > 0L && !hasLiveRow -> existingStamp
            else -> System.currentTimeMillis()
        }
        sessions.deleteSession(chatId, stamp)
        // Local delete has landed from here (H6 stage marker).
        onLocalDeleteApplied()
        runCatching { workspaces.deleteWorkspace(chatId, deletedAtMs = stamp) }
        localState.recordTombstone(
            chatId, stamp, uid?.let { uidHash(it) } ?: state.ownerUidHash,
        )
        clearGlobalCheckpointIf(chatId)
        if (uid == null) return unavailable("Not signed in.")
        if (!isAvailable) return unavailable(NOT_CONFIGURED_REASON)
        if (state.lastSyncedUpdatedAtMs == 0L &&
            state.ownerUidHash.isBlank() &&
            state.pendingOwnerUidHash.isBlank() &&
            owner.isBlank() &&
            isLocallyGeneratedId(chatId)
        ) {
            // Never-synced shortcut ONLY when the cloud doc is
            // known absent in this round AND the id was generated
            // locally (pass 4 H7): another device may have created
            // the same id under this account. A failed cloud check
            // pushes the tombstone instead of skipping it.
            val cloudAbsent = runCatching {
                pullMainDoc(uid, chatId) == null
            }.getOrDefault(false)
            if (cloudAbsent) {
                return ChatSyncOutcome.UpToDate(chatId, stamp)
            }
        }
        return runCatching { pushTombstone(uid, chatId, stamp) }
            .getOrElse {
                ChatSyncOutcome.Failed(
                    chatId, plainMessage(it), localDeleteApplied = true,
                )
            }
    }

    /** Ids minted on this device (`local-<uuid>`); see H7. */
    private fun isLocallyGeneratedId(chatId: String): Boolean =
        chatId.startsWith("local-")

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
            // Not acknowledged (pass 3 M11): record only a PENDING
            // owner. Stamping full ownership in all three stores
            // before the write is known to land would permanently
            // lock the chat to an account it never synced to if
            // the queued batch later fails.
            localState.update(snapshot.session.id) {
                it.copy(pendingOwnerUidHash = uidHash(uid))
            }
            return ChatSyncOutcome.Queued(snapshot.session.id, snapshot.updatedAtMs)
        }
        // Remove chunk docs left over from a previously longer history.
        deleteStaleChunks(uid, snapshot.session.id, chunked.chunks.size)
        localState.update(snapshot.session.id) {
            it.copy(
                ownerUidHash = uidHash(uid),
                pendingOwnerUidHash = "",
                pendingApplyUpdatedAtMs = 0L,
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
        if (written == null) {
            // Queued, not acknowledged (M11): pending owner only;
            // lastSynced must not claim the delete landed (GC and
            // never-synced checks read it).
            localState.update(chatId) {
                it.copy(pendingOwnerUidHash = uidHash(uid))
            }
        } else {
            localState.update(chatId) {
                it.copy(
                    ownerUidHash = uidHash(uid),
                    pendingOwnerUidHash = "",
                    lastSyncedUpdatedAtMs = stamp,
                )
            }
        }
        // Chunk cleanup is queued with Firestore either way; do not
        // hold the caller for it when offline. It re-acquires the
        // per-chat mutex and re-checks the tombstone stamp, so a
        // chat revived/re-pushed in between never loses its chunks
        // to this stale cleanup.
        scope.launch {
            mutexFor(chatId).withLock {
                val current = localState.get(chatId)
                // >= (M10): a newer pre-existing tombstone must not
                // skip cleanup and leave message chunks in cloud.
                if (current.deletedAtMs >= stamp &&
                    current.deletedAtMs > 0L &&
                    sessions.getSession(chatId) == null
                ) {
                    deleteStaleChunks(uid, chatId, keep = 0)
                }
            }
        }
        if (written == null) return ChatSyncOutcome.Queued(chatId, stamp)
        return ChatSyncOutcome.TombstonePushed(chatId, stamp)
    }

    /**
     * Best-effort removal of chunk docs at index >= [keep], looping
     * in batches until none remain (pass 4 M10): a chat that once
     * had >500 chunk docs must not keep message content in cloud
     * under a tombstone. Bounded iterations; failure is reported
     * by the return value and the next push/delete retries.
     */
    private suspend fun deleteStaleChunks(
        uid: String,
        chatId: String,
        keep: Int,
    ): Boolean {
        // Bounded (memory/OOM M1): never download the whole chunk
        // collection (each doc up to ~700 KB) just to find stale
        // indexes. Query only the stale range, one batch at a
        // time: first by the index field, then by zero-padded doc
        // id (catches docs whose index field is missing). The
        // Android Firestore SDK has no Query.select projection,
        // so range queries are the bound. Repeat per batch.
        val keepFrom = keep.coerceAtLeast(0)
        repeat(MAX_STALE_CHUNK_ROUNDS) {
            val byIndex = runCatching {
                withTimeoutOrNull(TIMEOUT_MS) {
                    chatRef(uid, chatId).collection(CHUNKS)
                        .whereGreaterThanOrEqualTo("index", keepFrom)
                        .limit(MAX_BATCH_WRITES.toLong())
                        .get().awaitTask()
                }
            }.getOrNull() ?: return false
            val stale = if (byIndex.documents.isNotEmpty()) {
                byIndex.documents
            } else {
                val byId = runCatching {
                    withTimeoutOrNull(TIMEOUT_MS) {
                        chatRef(uid, chatId).collection(CHUNKS)
                            .orderBy(
                                com.google.firebase.firestore.FieldPath
                                    .documentId(),
                            )
                            .startAt(ChatSyncCodec.chunkId(keepFrom))
                            .limit(MAX_BATCH_WRITES.toLong())
                            .get().awaitTask()
                    }
                }.getOrNull() ?: return false
                byId.documents.filter { doc ->
                    val index = (doc.data?.get("index") as? Number)
                        ?.toInt()
                        ?: ChatSyncCodec.chunkIndexOf(doc.id)
                    index == null || index >= keep
                }
            }
            if (stale.isEmpty()) return true
            val batch = firestore().batch()
            stale.take(MAX_BATCH_WRITES).forEach {
                batch.delete(it.reference)
            }
            runCatching {
                withTimeoutOrNull(TIMEOUT_MS) {
                    batch.commit().awaitTask()
                }
            }.getOrNull() ?: return false
            // Loop again: the other range query may still hold
            // stale docs; an empty round above returns true.
        }
        return false
    }

    private suspend fun pullMainDoc(uid: String, chatId: String): ChatSnapshot? {
        val snapshot = withTimeoutOrNull(TIMEOUT_MS) {
            chatRef(uid, chatId).get().awaitTask()
        } ?: throw IllegalStateException("Chat sync timed out.")
        if (!snapshot.exists()) return null
        val data = snapshot.data ?: return null
        // A doc stamped for another uid is treated as not-found,
        // exactly like the server.
        return ChatSyncCodec.mainDocFromMap(data, uid, expectedChatId = chatId)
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
        // Bounded pull (memory/OOM M1): at most chunkCount + 1
        // docs (the +1 surfaces a stale/torn extra instead of
        // silently ignoring a huge collection), ordered by doc
        // id so the expected m-000000.. generation sorts first
        // and stale higher indexes fall outside the window.
        val snapshot = withTimeoutOrNull(TIMEOUT_MS) {
            chatRef(uid, meta.session.id).collection(CHUNKS)
                .orderBy(
                    com.google.firebase.firestore.FieldPath.documentId(),
                )
                .limit((chunkCount + 1).toLong())
                .get().awaitTask()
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
            // Chunk docs carry the RAW stamp (H5); the meta stamp
            // is clamped, so compare against raw.
            updatedAtMs = meta.rawUpdatedAtMs,
            chunks = chunks,
        ) ?: return null
        val messages = ArrayDeque<ChatMessage>()
        var droppedByBudget = 0
        for (json in ordered) {
            messages += ChatSyncCodec.messagesFromJsonOrNull(json, meta.session.id)
                ?: return null
            // Local budget while accumulating (M1): a chunk set
            // of tiny messages must not materialise far more
            // than the local store will keep; oldest drop first
            // and join droppedOlder so the merge knows the cloud
            // copy applied here is a recent window.
            while (messages.size > TranscriptBudget.MAX_MESSAGES - 1) {
                messages.removeFirst()
                droppedByBudget++
            }
        }
        // The main doc counts the full history; dropped-older are
        // the only messages legitimately absent from the chunks.
        if (messages.size + droppedByBudget !=
            meta.session.messageCount - meta.droppedOlderMessageCount
        ) {
            return null
        }
        return meta.copy(
            messages = messages.toList(),
            droppedOlderMessageCount =
                meta.droppedOlderMessageCount + droppedByBudget,
        )
    }

    /**
     * Apply a pulled snapshot to the local store, preserving its
     * stamp. Returns true when a truncated-cloud union produced a
     * superset that should push back once (pass 3 M3).
     *
     * Crash/IO safety (H4): a pending-apply marker is recorded
     * first; messages+row+tombstone-clear land as one locked
     * [SessionStore.applyPulledSession] (messages first, tombstone
     * last); sidecar/workspace follow; the marker clears last. A
     * death anywhere leaves the marker (or the tombstone/old
     * stamp), so the next sync re-pulls instead of pushing an
     * incomplete local history over the cloud.
     */
    private fun applyPulled(
        uid: String,
        snapshot: ChatSnapshot,
        decisionLocal: ChatSnapshot? = null,
    ): Boolean {
        val chatId = snapshot.session.id
        // Re-read local state at APPLY time (pass 4 H2): messages,
        // notes and draft edits made during the pull (different
        // locks, up to 15 s) must survive. Anything present now
        // that was absent/older at the decision point is unioned
        // in and pushed back as a superset.
        val localMessages = sessions.messages(chatId)
        val cloudTruncated = snapshot.truncatedMessageCount > 0 ||
            snapshot.droppedOlderMessageCount > 0
        val merged = ChatSyncCodec.mergeDuringPull(
            decision = decisionLocal?.messages,
            current = localMessages,
            pulled = snapshot.messages,
            cloudTruncated = cloudTruncated,
        )
        val currentNotes = runCatching { memoryNotes(chatId) }
            .getOrDefault(emptyList())
        val mergedNotes = ChatSyncCodec.mergeNotesDuringPull(
            decision = decisionLocal?.memoryNotes,
            current = currentNotes,
            pulled = snapshot.memoryNotes,
            // Slice J: a truncated cloud slice (messages or
            // notes) unions with local notes, never drops them.
            cloudTruncated = cloudTruncated || snapshot.notesTruncated,
        )
        // Activity/draft/checkpoint edits during the pull (H7/M8).
        val currentActivityLines = runCatching {
            localState.get(chatId).activityLines
        }.getOrDefault(emptyList())
        val activityEditedDuringPull = decisionLocal != null &&
            currentActivityLines != decisionLocal.activity.lines
        val mergedActivityLines = if (activityEditedDuringPull) {
            currentActivityLines
        } else {
            snapshot.activity.lines
        }
        val localUi = runCatching {
            if (workspaces.workspaceExists(chatId)) {
                workspaces.uiState(chatId, currentOwnerHash())
            } else {
                null
            }
        }.getOrNull()
        val draftEditedDuringPull = localUi != null &&
            decisionLocal?.workspaceUi != null &&
            localUi.updatedAtMs > decisionLocal.workspaceUi.updatedAtMs &&
            localUi.draft != (snapshot.workspaceUi?.draft ?: "")
        // Slice J: preserve the local draft when it was edited
        // during the pull, when the local UI slice is newer than
        // the pulled one, or when the pulled draft is a truncated
        // prefix of the full local draft. Previously the flag only
        // marked a superset and restoreUiState then overwrote it.
        val pulledUi = snapshot.workspaceUi
        val preserveLocalDraft = localUi != null &&
            localUi.draft.isNotEmpty() && pulledUi != null &&
            localUi.draft != pulledUi.draft && (
                draftEditedDuringPull ||
                    localUi.updatedAtMs > pulledUi.updatedAtMs ||
                    (pulledUi.draftTruncated &&
                        localUi.draft.length > pulledUi.draft.length &&
                        localUi.draft.startsWith(pulledUi.draft))
                )
        val localCheckpointBefore = runCatching {
            workspaces.checkpoint(chatId)
        }.getOrNull()
        val decisionCheckpoint = decisionLocal?.checkpoint
        val localCheckpointIsNew = localCheckpointBefore != null &&
            (decisionCheckpoint == null ||
                localCheckpointBefore.updatedAtMs >
                decisionCheckpoint.updatedAtMs)
        // The UI slice as it will land, built here so the superset
        // check below can compare it sync-normalised.
        val mergedUi = pulledUi?.let {
            if (preserveLocalDraft && localUi != null) {
                it.copy(
                    draft = localUi.draft,
                    draftTruncated = localUi.draftTruncated,
                    updatedAtMs = maxOf(
                        it.updatedAtMs, localUi.updatedAtMs,
                    ),
                )
            } else {
                it
            }
        }
        // Superset = pushing would convey something the cloud copy
        // lacks, compared sync-normalised (B1): restored attachment
        // URIs / over-cap summaries, content, tool JSON, notes and
        // drafts re-encode to the pulled copy and must not bump the
        // stamp or push back. Genuine during-pull edits and
        // local-only additions still encode differently.
        val superset = ChatSyncCodec.isSyncSuperset(
            merged, snapshot.messages,
        ) ||
            ChatSyncCodec.isNotesSyncSuperset(
                mergedNotes, snapshot.memoryNotes,
            ) ||
            activityEditedDuringPull || draftEditedDuringPull ||
            (mergedUi != null && pulledUi != null &&
                ChatSyncCodec.isUiSyncSuperset(mergedUi, pulledUi)) ||
            (pulledUi == null && !localUi?.draft.isNullOrEmpty())
        // Row stays at the CLOUD stamp until the workspace slice
        // lands (H7): a crash before that leaves the pending
        // marker matching and the next round re-pulls. The
        // superset stamp is applied after the slice, below.
        val rowStamp = snapshot.updatedAtMs
        val supersetStamp = if (superset) {
            maxOf(System.currentTimeMillis(), snapshot.updatedAtMs + 1)
        } else {
            snapshot.updatedAtMs
        }
        val sessionRow = snapshot.session.copy(
            isRunning = false,
            messageCount = merged.size,
            updatedAtMs = rowStamp,
        )
        localState.update(chatId) {
            it.copy(pendingApplyUpdatedAtMs = snapshot.updatedAtMs)
        }
        sessions.applyPulledSession(sessionRow, merged)
        // Workspace slice BEFORE the pending marker clears (H2),
        // inside withRevive so the workspace tombstone clears only
        // after notes/draft/checkpoint land. Failures propagate:
        // the marker stays and the next sync re-pulls.
        val pulledCheckpoint = snapshot.checkpoint?.copy(
            state = if (snapshot.checkpoint.state == "running") {
                "interrupted"
            } else {
                snapshot.checkpoint.state
            },
        )
        if (mergedNotes.isNotEmpty() || pulledUi != null ||
            pulledCheckpoint != null || workspaces.workspaceExists(chatId)
        ) {
            workspaces.withRevive(chatId) {
                workspaces.ensureWorkspace(chatId, reviveDeleted = true)
                workspaces.replaceMemoryNotes(
                    chatId,
                    mergedNotes.map {
                        WorkspaceMemoryNote(
                            id = it.id, sessionId = chatId, text = it.text,
                            source = it.source, pinned = it.pinned,
                            createdAtMs = it.createdAtMs,
                            updatedAtMs = it.updatedAtMs,
                        )
                    },
                    stampMs = if (superset) supersetStamp
                    else snapshot.updatedAtMs,
                )
                mergedUi?.let {
                    workspaces.restoreUiState(
                        chatId, it, force = preserveLocalDraft,
                    )
                }
                when {
                    localCheckpointIsNew -> Unit
                    pulledCheckpoint != null ->
                        workspaces.saveCheckpoint(pulledCheckpoint)
                    else -> workspaces.markTurnFinished(chatId)
                }
            }
        } else {
            workspaces.clearDeletedTombstone(chatId)
        }
        // Build checkpoint slice: a pulled checkpoint lands only
        // when newer than the local one (a checkpoint written
        // during the pull is this device's live resume point and
        // must not be overwritten); no pulled checkpoint (older
        // app/cloud copy) never clears the local one. Derivative
        // state — fail-soft, the messages above are the truth.
        snapshot.buildCheckpoint?.let { pulled ->
            runCatching {
                val local = sessions.buildCheckpoint(chatId)
                if (local == null ||
                    pulled.updatedAtMs > local.updatedAtMs
                ) {
                    sessions.saveBuildCheckpoint(
                        pulled.copy(
                            phase = if (pulled.phase == BuildPhase.RESUMING) {
                                BuildPhase.INTERRUPTED
                            } else {
                                pulled.phase
                            },
                        ),
                    )
                }
            }
        }
        // Workspace slice landed: now the superset stamp may land.
        if (superset) {
            runCatching {
                sessions.upsertSession(
                    sessionRow.copy(updatedAtMs = supersetStamp),
                )
            }
        }
        // Marker clears LAST, after every slice is durable (H2).
        localState.update(chatId) {
            it.copy(
                ownerUidHash = uidHash(uid),
                pendingOwnerUidHash = "",
                pendingApplyUpdatedAtMs = 0L,
                memoryNotes = capNotes(mergedNotes),
                activityLines = capLines(mergedActivityLines),
                // A newer local checkpoint preserved in the
                // workspace is not overwritten in the sidecar (M8).
                checkpoint = if (localCheckpointIsNew) {
                    localCheckpointBefore
                } else {
                    pulledCheckpoint
                },
                deletedAtMs = 0L,
                updatedAtMs = supersetStamp,
                lastSyncedUpdatedAtMs = snapshot.updatedAtMs,
                futureCloudRawStamp = if (
                    snapshot.rawUpdatedAtMs >
                    System.currentTimeMillis() + FUTURE_STAMP_TOLERANCE_MS
                ) {
                    snapshot.rawUpdatedAtMs
                } else {
                    0L
                },
            )
        }
        stampOwners(chatId, uid)
        return superset
    }

    // ------------------------------------------------------------- snapshot

    private fun buildLocalSnapshot(
        chatId: String,
        state: ChatSyncLocalState.Entry,
    ): ChatSnapshot? {
        // Messages first: reading them reconciles a stale row
        // stamp/count from the crash window (pass 4 M8).
        val messages = sessions.messages(chatId)
        val storedSession = sessions.getSession(chatId)
        // Draft-only chat (pass 5 H2): no row yet, but a workspace
        // draft/UI state exists — synthesise the row so the draft
        // is pushable instead of reading UP_TO_DATE forever.
        val earlyUi = if (storedSession == null &&
            workspaces.workspaceExists(chatId)
        ) {
            runCatching {
                workspaces.uiState(chatId, currentOwnerHash())
            }.getOrNull()
        } else {
            null
        }
        if (storedSession == null &&
            (earlyUi == null ||
                (earlyUi.draft.isEmpty() && earlyUi.updatedAtMs <= 0L &&
                    state.memoryNotes.isEmpty() &&
                    state.checkpoint == null && messages.isEmpty()))
        ) {
            return null
        }
        val session = storedSession ?: Session(
            id = chatId,
            createdAtMs = earlyUi?.updatedAtMs?.takeIf { it > 0L }
                ?: System.currentTimeMillis(),
            updatedAtMs = earlyUi?.updatedAtMs ?: 0L,
            mode = earlyUi?.mode ?: AgentMode.CODER,
        )
        // Checkpoint from the WORKSPACE (pass 4 M4) — the per-chat
        // resume store. The sidecar/global copies are only a
        // fallback for chats with no workspace; a workspace with
        // no checkpoint means the turn finished, and any stale
        // sidecar copy is cleared instead of re-pushed forever.
        val checkpoint = if (workspaces.workspaceExists(chatId)) {
            val workspaceCheckpoint = runCatching {
                workspaces.checkpoint(chatId, currentOwnerHash())
            }.getOrNull()
            if (workspaceCheckpoint == null && state.checkpoint != null) {
                runCatching {
                    localState.update(chatId) { it.copy(checkpoint = null) }
                }
            }
            workspaceCheckpoint
        } else {
            state.checkpoint ?: readLocalCheckpoint(chatId)
        }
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
                // revive=false (default): clamping must never
                // resurrect a tombstoned row (pass 3 M1).
                sessions.upsertSession(session.copy(updatedAtMs = now))
            }
        }
        val stateStamp = minOf(state.updatedAtMs, now)
        val workspaceUi = earlyUi ?: if (workspaces.workspaceExists(chatId)) {
            runCatching {
                workspaces.uiState(chatId, currentOwnerHash())
            }.getOrNull()
        } else {
            null
        }
        // Draft/mode/scroll edits bump only the workspace UI stamp;
        // it MUST feed the LWW key or draft-only edits never sync
        // (pass 5 H2). Notes-slice stamp likewise (M7 deletions).
        val uiStamp = minOf(workspaceUi?.updatedAtMs ?: 0L, now)
        val notesStamp = runCatching {
            minOf(workspaces.memoryNotesUpdatedAtMs(chatId), now)
        }.getOrDefault(0L)
        val updatedAtMs = maxOf(sessionStamp, stateStamp, uiStamp, notesStamp)
        // Notes/activity/draft: workspace primary, sidecar fallback.
        val notes = memoryNotes(chatId)
        val activityLines = state.activityLines.ifEmpty {
            if (workspaces.workspaceExists(chatId)) {
                runCatching {
                    workspaces.activity(chatId, currentOwnerHash())
                        .map { it.title }
                        .filter { it.isNotBlank() }
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
        }
        val manifest = readFileManifest(chatId)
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
            buildCheckpoint = runCatching {
                sessions.buildCheckpoint(chatId)
            }.getOrNull(),
            fileManifest = manifest.first,
            fileManifestTruncated = manifest.second,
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
    private fun readFileManifest(
        chatId: String,
    ): Pair<List<ChatFileManifestEntry>, Boolean> =
        runCatching {
            val project = workspaces.projectDir(chatId)
            if (!project.isDirectory) {
                return emptyList<ChatFileManifestEntry>() to false
            }
            // createRoot=false: a read must never recreate a
            // deleted project folder (pass 3 M9). Fetch cap+1 so
            // truncation is reported, not silent (M7).
            val listed = ProjectFiles(project, createRoot = false)
                .list(maxEntries = ChatSyncCodec.MAX_MANIFEST_ENTRIES + 1)
            val truncated = listed.size > ChatSyncCodec.MAX_MANIFEST_ENTRIES
            listed.take(ChatSyncCodec.MAX_MANIFEST_ENTRIES).map {
                ChatFileManifestEntry(
                    path = it.path,
                    isDirectory = it.isDirectory,
                    sizeBytes = it.sizeBytes,
                    modifiedAtMs = it.modifiedAtMs,
                )
            } to truncated
        }.getOrDefault(emptyList<ChatFileManifestEntry>() to false)

    /**
     * The engine's single global turn checkpoint, when it belongs to
     * [chatId]. Keys mirror AgentEngine's private checkpoint prefs
     * (`agent_turn_checkpoint` / `cp_*`); read-only here.
     */
    private fun readLocalCheckpoint(chatId: String): TurnCheckpoint? {
        if (isDeletedLocally(chatId)) return null
        return runCatching {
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
    }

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

        /** Concurrent chat restores; see restoreAll (M1). */
        const val MAX_RESTORE_PARALLEL = 2
        /** Safety cap only; paging normally ends on a short page. */
        const val MAX_RESTORE_PAGES = 100
        private const val FOREIGN_OWNER = "foreign-or-corrupt-store"

        /**
         * One owner from every store's stamp: "" when never owned,
         * the single agreed hash, or the foreign sentinel when
         * stamps conflict (slice J — any foreign stamp refuses
         * every account, never first-stamp-wins).
         */
        internal fun resolveOwnerStamps(stamps: List<String>): String {
            val distinct = stamps.filter { it.isNotBlank() }.distinct()
            return when (distinct.size) {
                0 -> ""
                1 -> distinct[0]
                else -> FOREIGN_OWNER
            }
        }
        private const val SIGN_OUT_FLUSH_TIMEOUT_MS = 10_000L
        private const val FUTURE_STAMP_TOLERANCE_MS = 60_000L
        private const val MAX_STALE_CHUNK_ROUNDS = 20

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
        private const val TOMBSTONE_RETENTION_MS = 90L * 24 * 60 * 60 * 1000
        private const val CHUNKS = "chunks"
        private const val CHECKPOINT_PREFS = "agent_turn_checkpoint"
        private const val MAX_CACHE_BYTES = 100L * 1024 * 1024
        private const val MAX_BATCH_WRITES = 500
        private const val NOT_CONFIGURED_REASON =
            "Cloud sync is not set up in this build (google-services.json missing)."

        private fun currentFirebaseUid(): String? =
            runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull()

        /**
         * Owner hash of the signed-in account without constructing
         * the stores (parity UI H2 / chat H1): SpaceStore key
         * scoping and the engine memory gate resolve this per
         * call, where a full ChatSync (SessionStore init sweep)
         * would be main-thread IO. Null = signed out.
         */
        fun currentOwnerHashOrNull(): String? =
            currentFirebaseUid()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { uidHash(it) }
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

    /**
     * At most this many chunk docs per chat. Aligned with the
     * local transcript budget (memory/OOM M1): 5 * 700_000 bytes
     * ~= TranscriptBudget.MAX_TRANSCRIPT_CHARS, so a pulled chat
     * always fits the local store instead of arriving as ~35 MB
     * that bricks on the next local read. Older cloud copies
     * with more chunks refuse the pull (local copy untouched)
     * until the source device re-pushes inside the budget.
     */
    const val MAX_CHUNKS = 5

    const val MAX_ACTIVITY_LINES = 50
    /** Valid-JSON replacement for oversized tool arguments/results. */
    const val TRUNCATED_JSON_STUB = "{\"truncated\":true}"

    const val TRUNCATION_MARKER = "\n[truncated in cloud copy — full text stays on the original device]"

    private const val MAX_CONTENT_CHARS = 200_000
    private const val MAX_TOOL_JSON_CHARS = 64_000
    private const val MAX_SUMMARY_CHARS = 2_000
    /** extraContentJson longer than this is dropped cloud-side. */
    private const val MAX_EXTRA_CONTENT_JSON_CHARS = 16_384
    private const val MAX_ATTACHMENTS_PER_MESSAGE = 20
    private const val MAX_TOOL_CALLS_PER_MESSAGE = 100
    private const val MAX_NOTES_JSON_BYTES = 128_000
    private const val MAX_MANIFEST_JSON_BYTES = 128_000
    private const val MAX_ACTIVITY_JSON_BYTES = 32_000
    private const val MAX_CHECKPOINT_TAIL_CHARS = 4_000
    private const val MAX_BUILD_CHECKPOINT_JSON_BYTES = 64_000
    private const val MAX_WORKSPACE_UI_JSON_BYTES = 200_000
    private const val MAX_ID_CHARS = 500
    /** Small clock-skew allowance for cloud stamps (pass 4 H4). */
    private const val MAX_FUTURE_STAMP_MS = 10L * 60L * 1000L

    /** Clamp a cloud stamp to now + skew; negative reads as 0. */
    fun clampCloudStamp(stampMs: Long): Long =
        clampFutureStamp(stampMs)
    private const val MAX_NAME_CHARS = 200
    const val MAX_MANIFEST_ENTRIES = 500
    /**
     * Sanity cap for counts in cloud metadata / one chunk. The
     * stored-history budget itself is TranscriptBudget
     * (MAX_MESSAGES + MAX_TRANSCRIPT_CHARS), enforced locally
     * on every write and while accumulating a pull.
     */
    private const val MAX_MESSAGES_PER_CHAT = 1_000_000
    private const val MAX_MESSAGES_PER_CHUNK = 20_000
    private const val MAX_NOTES = 200
    private const val MAX_NOTE_CHARS = 10_000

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
        if (expectedCount < 0 || expectedCount > MAX_CHUNKS) return null
        if (chunks.size > expectedCount + 1_000) return null
        val byIndex = HashMap<Int, String>()
        for (chunk in chunks) {
            // Stale chunks beyond the expected count (pass 4 M10:
            // a previously longer history not yet drained) are
            // ignored, not fatal — the expected generation is
            // still fully verified by index/stamp/hash below.
            if (chunk.index >= expectedCount) continue
            if (chunk.index < 0) return null
            if (chunk.json.length > MAX_CHUNK_BYTES * 2) return null
            if (chunk.chatId != chatId) return null
            // Future stamps clamp to now on both sides (H5); the
            // content hash below is the real generation guard.
            if (chunk.updatedAtMs != updatedAtMs &&
                clampCloudStamp(chunk.updatedAtMs) !=
                clampCloudStamp(updatedAtMs) &&
                !(chunk.updatedAtMs > System.currentTimeMillis() &&
                    updatedAtMs > System.currentTimeMillis() -
                    5L * 60L * 1000L)
            ) return null
            if (byIndex.put(chunk.index, chunk.json) != null) return null
        }
        if (byIndex.size != expectedCount) return null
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
        if (chatId.matches(SAFE_DOC_ID) &&
            !chatId.matches(HASHED_DOC_ID) &&
            !chatId.matches(RESERVED_DOC_ID)
        ) {
            chatId
        } else {
            "h-" + uidHash(chatId)
        }

    private val SAFE_DOC_ID = Regex("[A-Za-z0-9_-]{1,128}")

    /** A literal id of this shape would collide with a hashed id (L2). */
    private val HASHED_DOC_ID = Regex("h-[0-9a-f]{64}")

    /** Firestore-reserved `__.*__` names can never be doc ids (L2). */
    private val RESERVED_DOC_ID = Regex("__.*__")

    fun chunkId(index: Int): String = "m-%06d".format(index)

    fun chunkIndexOf(docId: String): Int? {
        // Strict shape: "m--1" / "m-+1" parsed as indexes before,
        // and a negative index fed stale-chunk cleanup decisions.
        if (!docId.matches(Regex("m-[0-9]{1,9}"))) return null
        return docId.removePrefix("m-").toIntOrNull()
    }

    /**
     * SHA-256 of the chunk JSONs joined by "\n", streamed chunk
     * by chunk (memory/OOM M1): identical digest to joining, but
     * never materialises the whole transcript as one string.
     */
    fun contentHash(chunks: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        chunks.forEachIndexed { index, chunk ->
            if (index > 0) digest.update('\n'.code.toByte())
            digest.update(chunk.toByteArray(Charsets.UTF_8))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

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
                .sortedByDescending { it.value }.take(10)
                .map { it.key.take(MAX_NAME_CHARS) },
            lastToolName = lastTool?.name?.take(MAX_NAME_CHARS) ?: "",
            lastActivityAtMs = clampCloudStamp(
                maxOf(
                    messages.maxOfOrNull { it.createdAtMs } ?: 0L,
                    lastTool?.let {
                        maxOf(it.finishedAtMs, it.startedAtMs)
                    } ?: 0L,
                ),
            ),
            totalToolDurationMs = toolCalls
                .sumOf { it.durationMs.coerceAtLeast(0L) }
                .coerceAtLeast(0L),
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
        // Drop oldest by approximate byte budget BEFORE encoding
        // (pass 4 M10): a 35 MB+ history is not fully encoded and
        // repacked O(n^2/10) under the per-chat mutex.
        val budget = MAX_CHUNKS.toLong() * MAX_CHUNK_BYTES * 9L / 10L
        var approxTotal = 0L
        var keepFrom = messages.size
        while (keepFrom > 0) {
            val m = messages[keepFrom - 1]
            // Estimate the real UTF-8/JSON-escaped size, not
            // length * 2: that doubled ASCII content, so a history
            // well inside MAX_CHUNKS * MAX_CHUNK_BYTES still lost
            // its oldest messages here. The pack-and-drop pass
            // below enforces the cap on exact encoded bytes, so
            // this estimate only needs to be close, not padded.
            val approx = approxJsonBytes(m.content) + 512L +
                m.toolCalls.sumOf {
                    approxJsonBytes(it.argumentsJson) +
                        approxJsonBytes(it.resultJson ?: "") +
                        approxJsonBytes(it.summary)
                }
            if (approxTotal + approx > budget && keepFrom < messages.size) {
                break
            }
            approxTotal += approx
            keepFrom--
        }
        var droppedOlder = keepFrom
        var truncated = 0
        var kept = messages.drop(keepFrom).map { message ->
            val (json, wasTruncated) = encodeMessageCapped(message)
            if (wasTruncated) truncated++
            json
        }
        var chunks = pack(kept)
        if (chunks.size > MAX_CHUNKS && kept.isNotEmpty()) {
            // One-shot excess drop by encoded bytes, then one repack.
            val sizes = kept.map { utf8Bytes(it).toLong() + 1L }
            var excess = sizes.sum() -
                MAX_CHUNKS.toLong() * MAX_CHUNK_BYTES * 9L / 10L
            var drop = 0
            while (drop < kept.size - 1 && excess > 0L) {
                excess -= sizes[drop]
                drop++
            }
            if (drop == 0) drop = 1
            kept = kept.drop(drop)
            droppedOlder += drop
            chunks = pack(kept)
            // Pathological packing overhead: drop whole chunks'
            // worth at a time (bounded, never 10% loops).
            while (chunks.size > MAX_CHUNKS && kept.isNotEmpty()) {
                val dropNow = maxOf(
                    1, kept.size * (chunks.size - MAX_CHUNKS) / chunks.size,
                )
                kept = kept.drop(dropNow)
                droppedOlder += dropNow
                chunks = pack(kept)
            }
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
        if (utf8Bytes(json) > MAX_CHUNK_BYTES * 2) return null
        val root = Json.parseOrNull(json)?.asArray() ?: return null
        if (root.items.size > MAX_MESSAGES_PER_CHUNK) return null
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
     * union by id instead and keep the fuller local field per id
     * where truncation evidence exists (see
     * [preserveLocalMessageFields]), so this device's full history
     * survives its own truncated cloud copy without reverting
     * cloud edits that shortened a message.
     * Trade-off: a message deleted elsewhere can reappear in that
     * truncated case — losing text silently is worse.
     */
    fun mergePulledMessages(
        local: List<ChatMessage>,
        pulled: List<ChatMessage>,
        cloudTruncated: Boolean,
    ): List<ChatMessage> {
        if (!cloudTruncated) {
            // LWW wholesale, except fields the cloud copy never
            // carries in full (slice J): attachment URIs are always
            // blanked cloud-side and oversized tool JSON is stubbed,
            // so a pull must not erase the local originals.
            val localById = local.associateBy { it.id }
            return pulled.map { message ->
                preserveLocalMessageFields(
                    localById[message.id], message, cloudTruncated = false,
                )
            }
        }
        // Preserve local order (sorting by createdAt/id reordered
        // same-millisecond turns); pulled-only messages append in
        // pulled order. Same-id messages keep the fuller local
        // content/tool calls/attachment URIs (slice J), not just
        // whichever whole message happened to be longer.
        val byId = LinkedHashMap<String, ChatMessage>()
        for (message in local) byId[message.id] = message
        for (message in pulled) {
            val existing = byId[message.id]
            byId[message.id] = if (existing == null) {
                message
            } else {
                preserveLocalMessageFields(
                    existing, message, cloudTruncated = true,
                )
            }
        }
        return byId.values.toList()
    }

    /**
     * Pulled message enriched with local fields the cloud copy
     * truncates or never carries (slice J): fuller content, tool
     * calls whose arguments/results were stubbed or dropped by the
     * per-message cap, and attachment URIs (always blank cloud-side).
     *
     * Longer-local wins ONLY on truncation evidence for THIS field
     * (slice J re-audit): the chat-level [cloudTruncated] flag says
     * some other message was truncated, not this one, so a cloud
     * edit that shortened this message must survive the pull.
     * Content evidence is the encoder's [TRUNCATION_MARKER] (any
     * pull) or, in a truncated cloud copy, the pulled body being a
     * proper prefix of the local body — the notes/draft pattern.
     */
    private fun preserveLocalMessageFields(
        local: ChatMessage?,
        pulled: ChatMessage,
        cloudTruncated: Boolean,
    ): ChatMessage {
        if (local == null) return pulled
        val pulledBody = pulled.content.removeSuffix(TRUNCATION_MARKER)
        val content = when {
            // Marker: the encoder cut this body at a cap; the
            // local body it was cut from starts with the kept part
            // (equal when the marker is the only difference).
            pulled.content.endsWith(TRUNCATION_MARKER) &&
                local.content.startsWith(pulledBody) -> local.content
            cloudTruncated && pulled.content.isNotEmpty() &&
                local.content.length > pulled.content.length &&
                local.content.startsWith(pulled.content) -> local.content
            else -> pulled.content
        }
        return pulled.copy(
            content = content,
            toolCalls = mergeToolCalls(
                local.toolCalls, pulled.toolCalls, cloudTruncated,
            ),
            attachments = mergeAttachments(
                local.attachments, pulled.attachments, cloudTruncated,
            ),
        )
    }

    private fun mergeToolCalls(
        local: List<ToolCall>,
        pulled: List<ToolCall>,
        cloudTruncated: Boolean,
    ): List<ToolCall> {
        if (local.isEmpty()) return pulled
        val localById = local.associateBy { it.id }
        fun fuller(pulledCall: ToolCall): ToolCall {
            val localCall = localById[pulledCall.id] ?: return pulledCall
            // The encoder never take()-truncates tool JSON: an
            // oversized value becomes TRUNCATED_JSON_STUB, anything
            // else travels verbatim. The stub is therefore the only
            // truncation evidence; a shorter/blank/null pulled value
            // is a cloud edit and wins over the longer local one.
            fun json(pulledJson: String?, localJson: String?): String? =
                if (pulledJson == TRUNCATED_JSON_STUB) {
                    localJson ?: pulledJson
                } else {
                    pulledJson
                }
            return pulledCall.copy(
                argumentsJson = json(
                    pulledCall.argumentsJson, localCall.argumentsJson,
                ) ?: "{}",
                resultJson = json(pulledCall.resultJson, localCall.resultJson),
                // Summary evidence is cap+prefix: the encoder caps
                // at MAX_SUMMARY_CHARS, so only a pulled summary
                // sitting at the cap that prefixes the longer local
                // summary was cut by sync. Anything shorter is the
                // cloud's current text, however long local is.
                summary = if (pulledCall.summary.length >=
                    MAX_SUMMARY_CHARS &&
                    localCall.summary.length > pulledCall.summary.length &&
                    localCall.summary.startsWith(pulledCall.summary)
                ) {
                    localCall.summary
                } else {
                    pulledCall.summary
                },
                // extraContentJson is dropped cloud-side only when
                // oversized; a pulled null with a small local value
                // means the cloud copy cleared/never had it.
                extraContentJson = pulledCall.extraContentJson
                    ?: localCall.extraContentJson?.takeIf {
                        it.length > MAX_EXTRA_CONTENT_JSON_CHARS
                    },
                startedAtMs = if (pulledCall.startedAtMs > 0L) {
                    pulledCall.startedAtMs
                } else {
                    localCall.startedAtMs
                },
                finishedAtMs = maxOf(
                    pulledCall.finishedAtMs, localCall.finishedAtMs,
                ),
            )
        }
        val merged = pulled.map(::fuller)
        if (!cloudTruncated) return merged
        // Truncated cloud copy dropped calls past the cap
        // (takeLast): local-only calls survive, in local order
        // ahead of the pulled tail they preceded.
        val pulledIds = pulled.map { it.id }.toSet()
        val localOnly = local.filter { it.id !in pulledIds }
        if (localOnly.isEmpty()) return merged
        val localOrder = local.withIndex().associate { it.value.id to it.index }
        return (localOnly + merged).sortedBy {
            localOrder[it.id] ?: Int.MAX_VALUE
        }
    }

    private fun mergeAttachments(
        local: List<Attachment>,
        pulled: List<Attachment>,
        cloudTruncated: Boolean,
    ): List<Attachment> {
        if (local.isEmpty()) return pulled
        val merged = pulled.map { attachment ->
            if (attachment.uri.isNotBlank()) return@map attachment
            // Id match first; a cloud-capped id falls back to the
            // name+size+mime identity the encoder preserved.
            val match = local.firstOrNull { it.id == attachment.id }
                ?: local.firstOrNull {
                    it.name == attachment.name &&
                        it.sizeBytes == attachment.sizeBytes &&
                        it.mimeType == attachment.mimeType &&
                        it.uri.isNotBlank()
                }
            if (match == null) attachment
            else attachment.copy(uri = match.uri)
        }
        if (!cloudTruncated) return merged
        val pulledIds = pulled.map { it.id }.toSet()
        val localOnly = local.filter { it.id !in pulledIds }
        return merged + localOnly
    }

    /**
     * Pull-apply merge honouring edits/deletes made DURING the pull
     * (pass 5 H7): a same-id local edit since the decision point
     * wins over the pulled copy, a message deleted since the
     * decision point stays deleted, additions union in. Unchanged
     * local messages absent from the pulled copy were deleted in
     * the cloud and do not resurrect (unless the cloud copy is
     * truncated, where the full local history unions).
     */
    fun mergeDuringPull(
        decision: List<ChatMessage>?,
        current: List<ChatMessage>,
        pulled: List<ChatMessage>,
        cloudTruncated: Boolean,
    ): List<ChatMessage> {
        if (decision == null) {
            return mergePulledMessages(current, pulled, cloudTruncated)
        }
        val decisionById = decision.associateBy { it.id }
        val currentById = current.associateBy { it.id }
        val pulledById = pulled.associateBy { it.id }
        val deletedDuringPull = decisionById.keys - currentById.keys
        val out = LinkedHashMap<String, ChatMessage>()
        // Decision order first: an edited local-only message keeps
        // its place in history instead of moving to the end.
        for (before in decision) {
            val id = before.id
            if (id in deletedDuringPull || id in out) continue
            val local = currentById[id]
            val pulledMessage = pulledById[id]
            val edited = local != null && local != before
            when {
                edited -> out[id] = local
                pulledMessage != null -> out[id] =
                    preserveLocalMessageFields(
                        local, pulledMessage, cloudTruncated,
                    )
                cloudTruncated && local != null -> out[id] = local
                // Unchanged + absent from pulled = deleted in cloud.
            }
        }
        for (message in pulled) {
            if (message.id in deletedDuringPull || message.id in out) {
                continue
            }
            val local = currentById[message.id]
            val edited = local != null &&
                decisionById[message.id] != null &&
                local != decisionById[message.id]
            out[message.id] = if (edited) {
                local
            } else {
                preserveLocalMessageFields(local, message, cloudTruncated)
            }
        }
        for (message in current) {
            if (message.id in out || message.id in pulledById) continue
            if (cloudTruncated || decisionById[message.id] == null ||
                message != decisionById[message.id]
            ) {
                out[message.id] = message
            }
        }
        return out.values.toList()
    }

    /**
     * Notes version of [mergeDuringPull] (deletions honoured).
     * Slice J: a truncated cloud notes slice unions with local
     * notes instead of dropping the ones the cap left out, and a
     * same-id note whose cloud text is a truncated prefix of the
     * local text keeps the full local text.
     */
    fun mergeNotesDuringPull(
        decision: List<ChatMemoryNote>?,
        current: List<ChatMemoryNote>,
        pulled: List<ChatMemoryNote>,
        cloudTruncated: Boolean = false,
    ): List<ChatMemoryNote> {
        if (decision == null && !cloudTruncated) return pulled
        val decisionById = decision?.associateBy { it.id } ?: emptyMap()
        val currentById = current.associateBy { it.id }
        val deletedDuringPull = if (decision == null) {
            emptySet()
        } else {
            decisionById.keys - currentById.keys
        }
        val out = LinkedHashMap<String, ChatMemoryNote>()
        for (note in pulled) {
            if (note.id in deletedDuringPull) continue
            out[note.id] = note
        }
        for (note in current) {
            if (note.id in deletedDuringPull) continue
            val before = decisionById[note.id]
            val editedOrNew = before == null ||
                note.updatedAtMs > before.updatedAtMs
            if (!cloudTruncated && !editedOrNew) {
                // Unchanged local note: only rescue a truncated
                // cloud copy of it, never resurrect a cloud delete.
                val pulledNote = out[note.id] ?: continue
                if (note.text.length > pulledNote.text.length &&
                    note.text.startsWith(pulledNote.text)
                ) {
                    out[note.id] = note.copy(
                        pinned = note.pinned || pulledNote.pinned,
                    )
                }
                continue
            }
            val pulledNote = out[note.id]
            out[note.id] = when {
                pulledNote == null -> note
                note.updatedAtMs >= pulledNote.updatedAtMs -> note
                note.text.length > pulledNote.text.length &&
                    note.text.startsWith(pulledNote.text) ->
                    note.copy(pinned = note.pinned || pulledNote.pinned)
                else -> pulledNote.copy(
                    pinned = note.pinned || pulledNote.pinned,
                )
            }
        }
        return out.values.toList()
    }

    /**
     * True when pushing [merged] would convey message content the
     * cloud copy [pulled] does not already hold (slice J re-audit
     * B1). The comparison is sync-normalised — both sides through
     * the real chunk encoder — because a pull legitimately restores
     * local-only fields the encoder blanks/caps again (attachment
     * URIs, over-cap summaries/content/tool JSON): comparing the
     * raw lists marked every such pull a superset, bumped the
     * stamp, pushed an identical cloud copy, and ping-ponged with
     * every other device while clobbering genuine edits in the
     * stamp window. Extra/edited messages, dropped tool calls or
     * attachments that fit the caps, and order changes still encode
     * differently and remain supersets worth one pushback.
     */
    fun isSyncSuperset(
        merged: List<ChatMessage>,
        pulled: List<ChatMessage>,
    ): Boolean {
        if (merged == pulled) return false
        return syncNormalised(merged) != syncNormalised(pulled)
    }

    /**
     * What another device would store after pulling [messages]:
     * encode through the chunk caps, decode back. Comparing the
     * encoded JSON directly would still differ on encoder-only
     * metadata the decoder ignores (the per-message `truncated`
     * flag flips when a restored over-cap summary re-encodes).
     * Session id is re-stamped from the chat id on decode, so it
     * is normalised away here too.
     */
    private fun syncNormalised(
        messages: List<ChatMessage>,
    ): List<ChatMessage> = chunkMessages(messages).chunks.flatMap {
        messagesFromJson(it, chatId = "")
    }

    /** Notes version of [isSyncSuperset] (same futile-pushback). */
    fun isNotesSyncSuperset(
        merged: List<ChatMemoryNote>,
        pulled: List<ChatMemoryNote>,
    ): Boolean {
        if (merged == pulled) return false
        // The encoder invents a random id for a blank one; pin it
        // so identical blank-id notes do not read as a superset.
        fun pinned(notes: List<ChatMemoryNote>) = notes.map {
            if (it.id.isBlank()) it.copy(id = "note-blank") else it
        }
        return encodeNotesCapped(pinned(merged)).first !=
            encodeNotesCapped(pinned(pulled)).first
    }

    /** Workspace-UI version of [isSyncSuperset] (draft caps). */
    fun isUiSyncSuperset(
        merged: ChatUiState,
        pulled: ChatUiState,
    ): Boolean {
        if (merged == pulled) return false
        return encodeWorkspaceUiCapped(merged) !=
            encodeWorkspaceUiCapped(pulled)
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
        val (notesJson, notesTruncated) =
            encodeNotesCapped(snapshot.memoryNotes)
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
            "activitySummaryJson" to encodeActivityCapped(snapshot.activity),
            "memoryNotesJson" to notesJson,
            "memoryNotesTruncated" to notesTruncated,
            "fileManifestJson" to encodeManifestCapped(snapshot.fileManifest),
            "fileManifestTruncated" to snapshot.fileManifestTruncated,
            // "" (not omission) so merge-write can clear a checkpoint.
            "checkpointJson" to (snapshot.checkpoint
                ?.let { Json.stringify(checkpointToMap(it)) } ?: ""),
            "buildCheckpointJson" to (snapshot.buildCheckpoint
                ?.let { encodeBuildCheckpointCapped(it) } ?: ""),
            // Explicit nulls (not omission) so merge-write clears a
            // removed space / preview instead of resurrecting it.
            "projectId" to session.projectId?.take(500),
            "previewUrl" to session.previewUrl?.take(2_000),
            "workspaceUiJson" to (snapshot.workspaceUi
                ?.let { encodeWorkspaceUiCapped(it) }
                ?: ""),
        )
        @Suppress("UNCHECKED_CAST")
        return fields as LinkedHashMap<String, Any>
    }

    /**
     * Parse a main doc; null when stamped for another uid, when the
     * chatId does not match [expectedChatId] (when given), or when
     * counts/stamps are out of range. Every field is capped on
     * decode (pass 3 M4): a malformed/hostile doc under the user's
     * own account must not write unbounded local state on pull.
     */
    fun mainDocFromMap(
        data: Map<String, Any?>,
        uid: String,
        expectedChatId: String? = null,
    ): ChatSnapshot? {
        if (data["ownerUid"] != uid) return null
        val chatId = data["chatId"] as? String ?: return null
        if (chatId.isBlank() || chatId.length > MAX_ID_CHARS) return null
        if (expectedChatId != null && chatId != expectedChatId) return null
        // Future cloud stamps clamp to now + skew (pass 4 H4)
        // instead of winning LWW for a year.
        val updatedAtMs = clampCloudStamp(data.long("updatedAtMs"))
        val createdAtMs = clampCloudStamp(data.long("createdAtMs"))
        val messageCount = data.long("messageCount")
        val chunkCount = data.long("chunkCount")
        val truncated = data.long("truncatedMessageCount")
        val dropped = data.long("droppedOlderMessageCount")
        if (data.long("updatedAtMs") < 0L) return null
        if (data.long("createdAtMs") < 0L) return null
        if (messageCount !in 0..MAX_MESSAGES_PER_CHAT.toLong()) return null
        if (chunkCount !in 0..MAX_CHUNKS.toLong()) return null
        if (truncated !in 0..messageCount) return null
        if (dropped !in 0..messageCount) return null
        val contentHash = data.str("contentHash")
        if (contentHash.isNotEmpty() &&
            !contentHash.matches(Regex("[0-9a-f]{64}"))
        ) {
            return null
        }
        val decodedNotes = decodeNotes(data["memoryNotesJson"] as? String)
        val session = Session(
            id = chatId,
            title = data.str("title").take(500),
            mode = enumOr(data.str("mode"), AgentMode.CODER),
            createdAtMs = createdAtMs,
            updatedAtMs = updatedAtMs,
            messageCount = messageCount.toInt(),
            projectId = (data["projectId"] as? String)?.take(500),
            previewUrl = (data["previewUrl"] as? String)?.take(2_000),
            isRunning = false,
            lastMessagePreview = data.str("lastMessagePreview").take(500),
        )
        return ChatSnapshot(
            session = session,
            activity = (data["activitySummaryJson"] as? String)
                ?.takeIf { utf8Bytes(it) <= MAX_ACTIVITY_JSON_BYTES * 4 }
                ?.let { Json.parseObjectOrNull(it) }
                ?.let { activityFromMap(it) }
                ?: ChatActivitySummary(),
            memoryNotes = decodedNotes,
            notesTruncated = data["memoryNotesTruncated"] as? Boolean
                // Legacy doc without the flag: a full-cap notes
                // slice may have dropped notes; union on pull
                // (slice J) rather than silently losing local ones.
                ?: (decodedNotes.size >= MAX_NOTES),
            checkpoint = (data["checkpointJson"] as? String)
                ?.takeIf { it.isNotBlank() && utf8Bytes(it) <= 65_536 }
                ?.let { Json.parseObjectOrNull(it) }
                ?.let { checkpointFromMap(it) }
                ?.takeIf { it.sessionId == chatId },
            buildCheckpoint = decodeBuildCheckpoint(
                data["buildCheckpointJson"] as? String, chatId,
            ),
            fileManifest = decodeManifest(data["fileManifestJson"] as? String),
            fileManifestTruncated =
                data["fileManifestTruncated"] as? Boolean ?: false,
            updatedAtMs = updatedAtMs,
            deleted = data["deleted"] as? Boolean ?: false,
            truncatedMessageCount = truncated.toInt(),
            droppedOlderMessageCount = dropped.toInt(),
            chunkCount = chunkCount.toInt(),
            contentHash = contentHash,
            rawUpdatedAtMs = data.long("updatedAtMs").coerceAtLeast(0L),
            workspaceUi = (data["workspaceUiJson"] as? String)
                ?.takeIf {
                    it.isNotBlank() &&
                        utf8Bytes(it) <= MAX_WORKSPACE_UI_JSON_BYTES * 4
                }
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
            scrollIndex = m.long("scrollIndex").toInt()
                .coerceIn(-1, 1_000_000),
            scrollOffsetPx = m.long("scrollOffsetPx").toInt()
                .coerceIn(0, 10_000_000),
            previewFile = m.str("previewFile").take(500)
                .ifBlank { "index.html" },
            selectedTab = m.str("selectedTab").take(32).ifBlank { "chat" },
            previewDevice = if (m.str("previewDevice") == "desktop") {
                "desktop"
            } else {
                "mobile"
            },
            updatedAtMs = clampCloudStamp(m.long("updatedAtMs")),
        )

    // ------------------------------------------------------- sub-encoders

    /**
     * Workspace UI encoding that truncates the DRAFT to fit, never
     * encodes to `{}` (pass 3 H3: an empty encoding pulled over a
     * good draft on another device wipes it).
     */
    private fun encodeWorkspaceUiCapped(ui: ChatUiState): String {
        var draft = ui.draft
        while (true) {
            val json = Json.stringify(
                workspaceUiToMap(
                    ui.copy(
                        draft = draft,
                        draftTruncated = ui.draftTruncated ||
                            draft.length < ui.draft.length,
                    ),
                ),
            )
            // Also cap by draft bytes (H3): a 50k-char Bengali
            // draft fits the JSON cap but exceeds the draft byte
            // cap, and must be flagged truncated, not silently kept.
            if ((utf8Bytes(json) <= MAX_WORKSPACE_UI_JSON_BYTES &&
                    utf8Bytes(draft) <= ChatWorkspaceStore.MAX_DRAFT_BYTES) ||
                draft.isEmpty()
            ) {
                return json
            }
            draft = draft.take(draft.length / 2)
        }
    }

    /** Activity encoding that sheds lines/tools to fit, never `{}`. */
    private fun encodeActivityCapped(activity: ChatActivitySummary): String {
        var current = activity
        while (true) {
            val json = Json.stringify(activityToMap(current))
            if (utf8Bytes(json) <= MAX_ACTIVITY_JSON_BYTES) return json
            current = when {
                current.lines.isNotEmpty() ->
                    current.copy(lines = current.lines.drop(1))
                current.topTools.isNotEmpty() ->
                    current.copy(topTools = current.topTools.dropLast(1))
                current.toolCallsByStatus.isNotEmpty() ->
                    current.copy(toolCallsByStatus = emptyMap())
                else -> return json
            }
        }
    }

    /**
     * Newest notes first until the byte budget fills; order
     * restored. Second value = the slice was truncated (slice J),
     * so a pull unions instead of dropping local notes.
     */
    private fun encodeNotesCapped(
        rawNotes: List<ChatMemoryNote>,
    ): Pair<String, Boolean> {
        val notes = capPinnedNotes(rawNotes, MAX_NOTES) { it.pinned }
        var truncated = notes.size < rawNotes.size ||
            notes.any { it.text.length > MAX_NOTE_CHARS }
        val kept = mutableListOf<Pair<Int, Map<String, Any?>>>()
        var bytes = 2
        // Pinned notes fill the budget first: a pinned note dropped
        // for newer unpinned ones silently un-pins it on pull.
        val ordered = notes.withIndex().sortedWith(
            compareByDescending<IndexedValue<ChatMemoryNote>> {
                it.value.pinned
            }.thenByDescending { it.value.updatedAtMs },
        )
        for ((index, note) in ordered) {
            val map = linkedMapOf<String, Any?>(
                "id" to note.id.take(MAX_ID_CHARS)
                    .ifBlank { "note-" + UUID.randomUUID().toString() },
                "text" to note.text.take(10_000),
                "createdAtMs" to note.createdAtMs,
                "updatedAtMs" to note.updatedAtMs,
                "source" to note.source.take(32),
                "pinned" to note.pinned,
            )
            val size = utf8Bytes(Json.stringify(map)) + 1
            // Skip an oversized note; older smaller notes still fit.
            if (bytes + size > MAX_NOTES_JSON_BYTES) {
                truncated = true
                continue
            }
            kept += index to map
            bytes += size
        }
        return Json.stringify(
            kept.sortedBy { it.first }.map { it.second },
        ) to truncated
    }

    private fun decodeNotes(json: String?): List<ChatMemoryNote> {
        if (json == null || utf8Bytes(json) > MAX_NOTES_JSON_BYTES * 4) {
            return emptyList()
        }
        val root = Json.parseOrNull(json)?.asArray() ?: return emptyList()
        val decoded = root.items.mapNotNull { item ->
            val map = item.toPlain() as? Map<*, *> ?: return@mapNotNull null
            @Suppress("UNCHECKED_CAST")
            val m = map as Map<String, Any?>
            val text = m.str("text").take(MAX_NOTE_CHARS)
            if (text.isBlank()) return@mapNotNull null
            ChatMemoryNote(
                id = m.str("id").take(MAX_ID_CHARS)
                    .ifBlank { "note-" + UUID.randomUUID().toString() },
                text = text,
                createdAtMs = clampCloudStamp(m.long("createdAtMs")),
                updatedAtMs = clampCloudStamp(m.long("updatedAtMs")),
                source = m.str("source").take(32).ifBlank { "user" },
                pinned = m["pinned"] as? Boolean ?: false,
            )
        }
        return capPinnedNotes(decoded, MAX_NOTES) { it.pinned }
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
        if (json == null ||
            utf8Bytes(json) > MAX_MANIFEST_JSON_BYTES * 4
        ) {
            return emptyList()
        }
        val root = Json.parseOrNull(json)?.asArray() ?: return emptyList()
        return root.items.take(MAX_MANIFEST_ENTRIES).mapNotNull { item ->
            val map = item.toPlain() as? Map<*, *> ?: return@mapNotNull null
            @Suppress("UNCHECKED_CAST")
            val m = map as Map<String, Any?>
            val path = m.str("path").take(500)
            if (path.isBlank()) return@mapNotNull null
            ChatFileManifestEntry(
                path = path,
                isDirectory = m["isDirectory"] as? Boolean ?: false,
                sizeBytes = m.long("sizeBytes").coerceAtLeast(0L),
                modifiedAtMs = clampCloudStamp(m.long("modifiedAtMs")),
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

    fun activityFromMap(m: Map<String, Any?>): ChatActivitySummary {
        fun count(key: String): Int =
            m.long(key).coerceIn(0L, MAX_MESSAGES_PER_CHAT.toLong()).toInt()
        return ChatActivitySummary(
            messageCount = count("messageCount"),
            userMessageCount = count("userMessageCount"),
            assistantMessageCount = count("assistantMessageCount"),
            toolCallCount = count("toolCallCount"),
            toolCallsByStatus = (m["toolCallsByStatus"] as? Map<*, *>)
                ?.entries?.take(50)?.mapNotNull { (k, v) ->
                    val key = (k as? String)?.take(MAX_NAME_CHARS)
                        ?: return@mapNotNull null
                    val value = (v as? Number)?.toLong()
                        ?.coerceIn(0L, MAX_MESSAGES_PER_CHAT.toLong())
                        ?.toInt() ?: return@mapNotNull null
                    key to value
                }?.toMap() ?: emptyMap(),
            topTools = (m["topTools"] as? List<*>)
                ?.take(10)
                ?.mapNotNull { (it as? String)?.take(MAX_NAME_CHARS) }
                ?: emptyList(),
            lastToolName = m.str("lastToolName").take(MAX_NAME_CHARS),
            lastActivityAtMs = clampCloudStamp(m.long("lastActivityAtMs")),
            totalToolDurationMs = m.long("totalToolDurationMs")
                .coerceAtLeast(0L),
            lines = (m["lines"] as? List<*>)
                ?.takeLast(MAX_ACTIVITY_LINES)
                ?.mapNotNull { (it as? String)?.take(500) }
                ?: emptyList(),
        )
    }

    fun checkpointToMap(c: TurnCheckpoint): Map<String, Any?> = linkedMapOf(
        "sessionId" to c.sessionId.take(MAX_ID_CHARS),
        "turnId" to c.turnId.take(MAX_ID_CHARS),
        "round" to c.round,
        "state" to c.state.take(64),
        "updatedAtMs" to c.updatedAtMs,
        "partialTextTail" to c.partialTextTail.takeLast(MAX_CHECKPOINT_TAIL_CHARS),
    )

    fun checkpointFromMap(m: Map<String, Any?>): TurnCheckpoint? {
        val sessionId = m.str("sessionId").take(MAX_ID_CHARS)
        if (sessionId.isBlank()) return null
        return TurnCheckpoint(
            sessionId = sessionId,
            turnId = m.str("turnId").take(MAX_ID_CHARS),
            round = m.long("round").coerceIn(0L, 10_000L).toInt(),
            state = m.str("state").take(64).ifBlank { "interrupted" },
            updatedAtMs = clampCloudStamp(m.long("updatedAtMs")),
            partialTextTail = m.str("partialTextTail")
                .takeLast(MAX_CHECKPOINT_TAIL_CHARS),
        )
    }

    /**
     * Build checkpoint encoding that sheds tool-call history, then
     * plan text, to fit the doc budget — never `{}` (an empty
     * encoding pulled over a good checkpoint would erase the
     * resume point). Phase/files/skills survive longest: they are
     * what a resume on another device actually needs.
     */
    fun encodeBuildCheckpointCapped(c: BuildCheckpoint): String {
        var current = c.normalized()
        while (true) {
            val json = Json.stringify(buildCheckpointToMap(current))
            if (utf8Bytes(json) <= MAX_BUILD_CHECKPOINT_JSON_BYTES) {
                return json
            }
            current = when {
                current.toolCalls.isNotEmpty() -> current.copy(
                    toolCalls = current.toolCalls.drop(
                        maxOf(1, current.toolCalls.size / 2),
                    ),
                )
                current.plan.length > 500 -> current.copy(
                    plan = current.plan.take(current.plan.length / 2),
                )
                current.partialTextTail.isNotEmpty() -> current.copy(
                    partialTextTail = "",
                )
                current.filesWritten.size > 50 -> current.copy(
                    filesWritten = current.filesWritten.takeLast(50),
                )
                else -> return json
            }
        }
    }

    /** Decode a build checkpoint; null on absent/foreign/oversized. */
    fun decodeBuildCheckpoint(
        json: String?,
        chatId: String,
    ): BuildCheckpoint? {
        if (json.isNullOrBlank() ||
            utf8Bytes(json) > MAX_BUILD_CHECKPOINT_JSON_BYTES * 4
        ) {
            return null
        }
        val map = Json.parseObjectOrNull(json) ?: return null
        return buildCheckpointFromMap(map, chatId)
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
            "toolCalls" to m.toolCalls.takeLast(MAX_TOOL_CALLS_PER_MESSAGE).map { tc ->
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
                    "extraContentJson" to tc.extraContentJson
                        ?.takeIf { it.length <= MAX_EXTRA_CONTENT_JSON_CHARS },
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
        val id = (m["id"] as? String)?.take(MAX_ID_CHARS) ?: return null
        if (id.isBlank()) return null
        return ChatMessage(
            id = id,
            sessionId = chatId,
            role = enumOr(m.str("role"), MessageRole.ASSISTANT),
            content = m.str("content")
                .take(MAX_CONTENT_CHARS + TRUNCATION_MARKER.length),
            createdAtMs = clampCloudStamp(m.long("createdAtMs")),
            model = m.str("model").take(MAX_NAME_CHARS),
            toolCalls = (m["toolCalls"] as? List<*>)
                // takeLast like the encoder: take() kept the OLDEST
                // calls and dropped the newest on decode.
                ?.takeLast(MAX_TOOL_CALLS_PER_MESSAGE)?.mapNotNull { item ->
                val tc = item as? Map<*, *> ?: return@mapNotNull null
                @Suppress("UNCHECKED_CAST")
                val map = tc as Map<String, Any?>
                ToolCall(
                    id = map.str("id").take(MAX_ID_CHARS)
                        .ifBlank { UUID.randomUUID().toString() },
                    name = map.str("name").take(MAX_NAME_CHARS),
                    // Oversized tool JSON becomes the valid stub,
                    // never a take()-truncated invalid JSON string.
                    argumentsJson = map.str("argumentsJson")
                        .let {
                            if (it.length > MAX_TOOL_JSON_CHARS) {
                                TRUNCATED_JSON_STUB
                            } else {
                                it.ifBlank { "{}" }
                            }
                        },
                    status = enumOr(map.str("status"), ToolCallStatus.SUCCEEDED),
                    resultJson = (map["resultJson"] as? String)
                        ?.let {
                            if (it.length > MAX_TOOL_JSON_CHARS) {
                                TRUNCATED_JSON_STUB
                            } else {
                                it
                            }
                        },
                    summary = map.str("summary").take(MAX_SUMMARY_CHARS),
                    startedAtMs = clampCloudStamp(map.long("startedAtMs")),
                    finishedAtMs = clampCloudStamp(map.long("finishedAtMs")),
                    extraContentJson =
                        (map["extraContentJson"] as? String)
                            ?.takeIf { it.length <= MAX_EXTRA_CONTENT_JSON_CHARS },
                )
            } ?: emptyList(),
            attachments = (m["attachments"] as? List<*>)
                ?.take(MAX_ATTACHMENTS_PER_MESSAGE)?.mapNotNull { item ->
                val a = item as? Map<*, *> ?: return@mapNotNull null
                @Suppress("UNCHECKED_CAST")
                val map = a as Map<String, Any?>
                Attachment(
                    id = map.str("id").take(MAX_ID_CHARS)
                        .ifBlank { UUID.randomUUID().toString() },
                    name = map.str("name").take(MAX_NAME_CHARS),
                    mimeType = map.str("mimeType").take(200),
                    uri = "",
                    sizeBytes = map.long("sizeBytes").coerceAtLeast(0L),
                )
            } ?: emptyList(),
            isStreaming = false,
            isError = m["isError"] as? Boolean ?: false,
            checkpointId = (m["checkpointId"] as? String)
                ?.take(MAX_ID_CHARS),
            durationMs = m.long("durationMs").coerceAtLeast(0L),
        )
    }

    private fun utf8Bytes(text: String): Int =
        text.toByteArray(Charsets.UTF_8).size

    /**
     * Allocation-free estimate of [text]'s size as a JSON string
     * value in UTF-8 bytes: 1/2/3 bytes per char by range (a
     * surrogate pair counts 2 + 2 = 4), plus the extra byte(s)
     * JSON escaping adds for quotes, backslashes and controls.
     */
    private fun approxJsonBytes(text: String): Long {
        var bytes = 0L
        for (c in text) {
            bytes += when {
                c == '"' || c == '\\' -> 2L
                c < ' ' -> 6L
                c < '\u0080' -> 1L
                c < '\u0800' -> 2L
                c.isSurrogate() -> 2L
                else -> 3L
            }
        }
        return bytes
    }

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
        /**
         * Owner of a queued-but-unacknowledged push (pass 3 M11):
         * blocks other accounts, but is not full ownership until
         * the write lands.
         */
        val pendingOwnerUidHash: String = "",
        /** Cloud stamp of a pull-apply in progress (pass 3 H4). */
        val pendingApplyUpdatedAtMs: Long = 0L,
        val memoryNotes: List<ChatMemoryNote> = emptyList(),
        val activityLines: List<String> = emptyList(),
        val checkpoint: TurnCheckpoint? = null,
        val deletedAtMs: Long = 0L,
        val updatedAtMs: Long = 0L,
        val lastSyncedUpdatedAtMs: Long = 0L,
        /** Raw future cloud stamp already pulled (pass 5 H5). */
        val futureCloudRawStamp: Long = 0L,
    ) {
        /** Unowned chats (never synced) may be adopted by any account. */
        fun ownedBy(uid: String): Boolean {
            val hash = uidHash(uid)
            return (ownerUidHash.isEmpty() || ownerUidHash == hash) &&
                (pendingOwnerUidHash.isEmpty() ||
                    pendingOwnerUidHash == hash)
        }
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
            // A blank key fails validRoot on the next read and
            // bricks the whole sidecar (every tombstone/owner).
            require(chatId.isNotBlank() && chatId.length <= 500) {
                "chatId must be 1..500 chars"
            }
            val all = readAll().toMutableMap()
            val updated = normalise(transform(all[chatId] ?: Entry()))
            all[chatId] = updated
            writeAll(all)
            updated
        }

    /**
     * Persist only what entryFromMap reads back: unbounded notes/
     * lines/owner hashes written here were silently truncated on
     * the next read, and future stamps win LWW/prune comparisons
     * forever. futureCloudRawStamp stays raw by design (H5).
     */
    private fun normalise(entry: Entry): Entry {
        val now = System.currentTimeMillis()
        fun stamp(value: Long): Long = value.coerceIn(0L, now)
        return entry.copy(
            ownerUidHash = entry.ownerUidHash.take(128),
            pendingOwnerUidHash = entry.pendingOwnerUidHash.take(128),
            pendingApplyUpdatedAtMs = stamp(entry.pendingApplyUpdatedAtMs),
            memoryNotes = capPinnedNotes(entry.memoryNotes, 200) {
                it.pinned
            }.map { note ->
                note.copy(
                    id = note.id.take(500)
                        .ifBlank { "note-" + UUID.randomUUID().toString() },
                    text = note.text.take(10_000),
                    createdAtMs = stamp(note.createdAtMs),
                    updatedAtMs = stamp(note.updatedAtMs),
                    source = note.source.take(32),
                )
            },
            activityLines = entry.activityLines
                .takeLast(ChatSyncCodec.MAX_ACTIVITY_LINES)
                .map { it.take(500) },
            checkpoint = entry.checkpoint?.let { cp ->
                cp.copy(
                    sessionId = cp.sessionId.take(500),
                    turnId = cp.turnId.take(500),
                    round = cp.round.coerceIn(0, 10_000),
                    state = cp.state.take(64),
                    updatedAtMs = stamp(cp.updatedAtMs),
                    partialTextTail = cp.partialTextTail.takeLast(4_000),
                )
            },
            deletedAtMs = stamp(entry.deletedAtMs),
            updatedAtMs = stamp(entry.updatedAtMs),
            lastSyncedUpdatedAtMs = stamp(entry.lastSyncedUpdatedAtMs),
            futureCloudRawStamp =
                entry.futureCloudRawStamp.coerceAtLeast(0L),
        )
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
                pendingOwnerUidHash = if (ownerUidHash.isBlank()) {
                    entry.pendingOwnerUidHash
                } else {
                    ""
                },
                // A 0/negative stamp must still record a tombstone
                // (content above is cleared either way); recording
                // deletedAtMs=0 left the chat resurrectable.
                deletedAtMs = maxOf(
                    entry.deletedAtMs,
                    if (deletedAtMs > 0L) {
                        deletedAtMs
                    } else {
                        System.currentTimeMillis()
                    },
                ),
                updatedAtMs = maxOf(
                    entry.deletedAtMs,
                    if (deletedAtMs > 0L) {
                        deletedAtMs
                    } else {
                        System.currentTimeMillis()
                    },
                ),
                lastSyncedUpdatedAtMs = entry.lastSyncedUpdatedAtMs,
            )
        }
    }

    /** GC aged tombstone entries not in [keepIds] (pass 3 M8). */
    fun pruneTombstones(beforeMs: Long, keepIds: Set<String>): Int =
        synchronized(LOCK) {
            val all = readAll().toMutableMap()
            val pruned = all.entries
                .filter { (id, entry) ->
                    entry.deletedAtMs in 1 until beforeMs && id !in keepIds
                }
                .map { it.key }
            if (pruned.isEmpty()) return 0
            pruned.forEach { all.remove(it) }
            writeAll(all)
            pruned.size
        }

    private fun readAll(): Map<String, Entry> {
        // Absent primary / directory in place (pass 5 L1): a good
        // committed .bak restores instead of reading empty.
        if (!file.isFile) {
            val restored = restoreFromBackup()
            if (restored != null) {
                return restored.entries.associate { (chatId, value) ->
                    @Suppress("UNCHECKED_CAST")
                    chatId to entryFromMap(value as Map<String, Any?>)
                }
            }
            if (!file.exists()) return emptyMap()
            throw IOException("Not a readable file: ${file.name}")
        }
        // IOException propagates: never read as empty and then write
        // back a one-entry file over every chat's tombstones/owners.
        // Corrupt incl. wrong-typed entries (pass 4 C2/M1): restore
        // the .bak last-good copy, or throw with the corrupt file
        // LEFT IN PLACE so every read keeps failing closed.
        // Length-check BEFORE readText (memory/OOM H1): an
        // oversized sidecar fails closed via the .bak/throw
        // path below, never loaded whole, never read as empty.
        val text = runCatching { readBoundedText(file) }.getOrNull()
        val root = if (!text.isNullOrBlank()) {
            Json.parseObjectOrNull(text)?.takeIf(::validRoot)
        } else {
            null
        } ?: restoreFromBackup() ?: run {
            quarantineCopy()
            throw IOException(
                "Corrupt store file ${file.name} and no good backup; " +
                    "refusing to treat it as empty.",
            )
        }
        return root.entries.associate { (chatId, value) ->
            @Suppress("UNCHECKED_CAST")
            chatId to entryFromMap(value as Map<String, Any?>)
        }
    }

    /** Entry shapes must be exactly what [entryToMap] writes (M1). */
    private fun validRoot(root: Map<String, Any?>): Boolean =
        root.all { (chatId, value) ->
            if (chatId.isBlank()) return@all false
            val m = value as? Map<*, *> ?: return@all false
            val stringKeys = listOf("ownerUidHash", "pendingOwnerUidHash")
            val numberKeys = listOf(
                "pendingApplyUpdatedAtMs", "deletedAtMs",
                "updatedAtMs", "lastSyncedUpdatedAtMs",
                "futureCloudRawStamp",
            )
            stringKeys.all { k -> m[k] == null || m[k] is String } &&
                numberKeys.all { k -> m[k] == null || m[k] is Number } &&
                (m["memoryNotes"] == null ||
                    (m["memoryNotes"] as? List<*>)?.all {
                        it is Map<*, *>
                    } == true) &&
                (m["activityLines"] == null ||
                    (m["activityLines"] as? List<*>)?.all {
                        it is String
                    } == true) &&
                (m["checkpoint"] == null || m["checkpoint"] is Map<*, *>)
        }

    /** Bounded file text; oversized/unreadable throws (H1). */
    private fun readBoundedText(target: File): String {
        if (target.length() > MAX_STATE_FILE_BYTES) {
            throw IOException(
                "Store file ${target.name} too large " +
                    "(${target.length()} bytes, " +
                    "max $MAX_STATE_FILE_BYTES).",
            )
        }
        return target.readText(Charsets.UTF_8)
    }

    private fun restoreFromBackup(): Map<String, Any?>? {
        val backup = File(dir, STATE_FILE + BACKUP_SUFFIX)
        if (!backup.isFile) return null
        val backupText = runCatching { readBoundedText(backup) }
            .getOrNull() ?: return null
        if (backupText.isBlank()) return null
        // Commit-marker check (pass 5 M1): an uncommitted backup
        // generation is never restored.
        val gen = File(dir, STATE_FILE + GEN_SUFFIX)
        if (gen.isFile) {
            if (gen.length() > 4_096L) return null
            val committed = runCatching { gen.readText().trim() }
                .getOrNull()
            val hash = MessageDigest.getInstance("SHA-256")
                .digest(backupText.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            if (committed != hash) return null
        }
        val parsed = Json.parseObjectOrNull(backupText)
            ?.takeIf(::validRoot) ?: return null
        quarantineCopy()
        if (file.isDirectory &&
            (!file.list().isNullOrEmpty() || !file.delete())
        ) {
            return null
        }
        writeBytesAtomic(file, backupText.toByteArray(Charsets.UTF_8))
        return parsed
    }

    /** Copy (never move) the corrupt sidecar aside; see C2/L3. */
    private fun quarantineCopy() {
        if (!file.isFile) return
        if (file.length() > MAX_STATE_FILE_BYTES) return
        val existing = dir.listFiles()?.any {
            it.name.startsWith("$STATE_FILE.corrupt-") &&
                it.length() == file.length() &&
                it.lastModified() >= file.lastModified()
        } == true
        if (!existing) {
            runCatching {
                file.copyTo(
                    File(
                        dir,
                        "$STATE_FILE.corrupt-${System.currentTimeMillis()}" +
                            "-${System.nanoTime()}",
                    ),
                )
            }
        }
        val all = dir.listFiles()
            ?.filter { it.name.contains(".corrupt-") }
            ?.sortedBy { it.lastModified() } ?: return
        val cutoff = System.currentTimeMillis() - QUARANTINE_MAX_AGE_MS
        for (old in all) {
            if (old.lastModified() in 1 until cutoff) {
                runCatching { old.delete() }
            }
        }
        all.filter { it.exists() }.dropLast(MAX_QUARANTINE_TOTAL)
            .forEach { runCatching { it.delete() } }
    }

    private fun writeAll(all: Map<String, Entry>) {
        val bytes = Json.stringify(all.mapValues { entryToMap(it.value) })
            .toByteArray(Charsets.UTF_8)
        // Backup, primary, .gen commit marker LAST (pass 5 M1).
        writeBytesAtomic(File(dir, STATE_FILE + BACKUP_SUFFIX), bytes)
        writeBytesAtomic(file, bytes)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        writeBytesAtomic(
            File(dir, STATE_FILE + GEN_SUFFIX),
            hash.toByteArray(Charsets.UTF_8),
        )
    }

    private fun writeBytesAtomic(target: File, bytes: ByteArray) {
        if (!dir.exists()) dir.mkdirs()
        val temp = createTempFileNoFollow(dir, ".${target.name}.tmp-")
        val tmp = temp.file
        try {
            temp.writeBytes(bytes)
            temp.close()
            if (!tmp.renameTo(target)) {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            runCatching {
                FileChannel.open(dir.toPath(), StandardOpenOption.READ).use {
                    it.force(true)
                }
            }
        } catch (e: IOException) {
            temp.close()
            tmp.delete()
            throw e
        }
    }

    private fun entryToMap(e: Entry): Map<String, Any?> = linkedMapOf(
        "ownerUidHash" to e.ownerUidHash,
        "pendingOwnerUidHash" to e.pendingOwnerUidHash,
        "pendingApplyUpdatedAtMs" to e.pendingApplyUpdatedAtMs,
        "memoryNotes" to e.memoryNotes.map { note ->
            linkedMapOf<String, Any?>(
                "id" to note.id,
                "text" to note.text,
                "createdAtMs" to note.createdAtMs,
                "updatedAtMs" to note.updatedAtMs,
                "source" to note.source,
                "pinned" to note.pinned,
            )
        },
        "activityLines" to e.activityLines,
        "checkpoint" to e.checkpoint?.let { ChatSyncCodec.checkpointToMap(it) },
        "deletedAtMs" to e.deletedAtMs,
        "updatedAtMs" to e.updatedAtMs,
        "lastSyncedUpdatedAtMs" to e.lastSyncedUpdatedAtMs,
        "futureCloudRawStamp" to e.futureCloudRawStamp,
    )

    private fun entryFromMap(m: Map<String, Any?>): Entry = Entry(
        ownerUidHash = (m["ownerUidHash"] as? String)?.take(128) ?: "",
        pendingOwnerUidHash = (m["pendingOwnerUidHash"] as? String)
            ?.take(128) ?: "",
        pendingApplyUpdatedAtMs =
            ((m["pendingApplyUpdatedAtMs"] as? Number)?.toLong() ?: 0L)
                .coerceAtLeast(0L),
        memoryNotes = capPinnedNotes(
            (m["memoryNotes"] as? List<*>)?.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            @Suppress("UNCHECKED_CAST")
            val note = map as Map<String, Any?>
            val text = (note["text"] as? String)?.take(10_000)
                ?: return@mapNotNull null
            ChatMemoryNote(
                id = (note["id"] as? String)?.take(500)
                    ?.ifBlank { "note-" + UUID.randomUUID().toString() }
                    ?: "note-" + UUID.randomUUID().toString(),
                text = text,
                createdAtMs = ((note["createdAtMs"] as? Number)?.toLong()
                    ?: 0L).coerceAtLeast(0L),
                updatedAtMs = ((note["updatedAtMs"] as? Number)?.toLong()
                    ?: 0L).coerceAtLeast(0L),
                source = (note["source"] as? String)?.take(32) ?: "user",
                pinned = note["pinned"] as? Boolean ?: false,
            )
            } ?: emptyList(),
            200,
        ) { it.pinned },
        activityLines = (m["activityLines"] as? List<*>)
            ?.takeLast(ChatSyncCodec.MAX_ACTIVITY_LINES)
            ?.mapNotNull { (it as? String)?.take(500) } ?: emptyList(),
        checkpoint = (m["checkpoint"] as? Map<*, *>)?.let {
            @Suppress("UNCHECKED_CAST")
            ChatSyncCodec.checkpointFromMap(it as Map<String, Any?>)
        },
        deletedAtMs = ((m["deletedAtMs"] as? Number)?.toLong() ?: 0L)
            .coerceAtLeast(0L),
        updatedAtMs = ((m["updatedAtMs"] as? Number)?.toLong() ?: 0L)
            .coerceAtLeast(0L),
        lastSyncedUpdatedAtMs =
            ((m["lastSyncedUpdatedAtMs"] as? Number)?.toLong() ?: 0L)
                .coerceAtLeast(0L),
        futureCloudRawStamp =
            ((m["futureCloudRawStamp"] as? Number)?.toLong() ?: 0L)
                .coerceAtLeast(0L),
    )

    private companion object {
        const val STATE_FILE = "state.json"

        /** Hard read bound for the sidecar + its backup (H1). */
        const val MAX_STATE_FILE_BYTES = 16L * 1024L * 1024L
        const val BACKUP_SUFFIX = ".bak"
        const val GEN_SUFFIX = ".gen"
        const val MAX_QUARANTINE_TOTAL = 12
        const val QUARANTINE_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
        const val STALE_TMP_MS = 60L * 60L * 1000L

        /** One lock for every instance in the process. */
        val LOCK = Any()
    }
}
