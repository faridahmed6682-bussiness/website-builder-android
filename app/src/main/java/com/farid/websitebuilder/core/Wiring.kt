package com.farid.websitebuilder.core

import android.content.Context
import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.DelegateEvent
import com.farid.websitebuilder.agents.DelegateEventKind
import com.farid.websitebuilder.agents.DelegateRequest
import com.farid.websitebuilder.agents.MAX_FILES_PER_SLICE
import com.farid.websitebuilder.agents.MAX_GOAL_CHARS
import com.farid.websitebuilder.agents.MAX_SLICES
import com.farid.websitebuilder.agents.MAX_SLICE_PROMPT_CHARS
import com.farid.websitebuilder.agents.MAX_TIMEOUT_MS
import com.farid.websitebuilder.agents.MIN_SLICES
import com.farid.websitebuilder.agents.MergeOutcome
import com.farid.websitebuilder.agents.SliceContext
import com.farid.websitebuilder.agents.SliceMerger
import com.farid.websitebuilder.agents.SliceFailureException
import com.farid.websitebuilder.agents.SliceOutcome
import com.farid.websitebuilder.agents.SliceResult
import com.farid.websitebuilder.agents.SliceRunner
import com.farid.websitebuilder.agents.SliceSpec
import com.farid.websitebuilder.agents.SliceState
import com.farid.websitebuilder.agents.SliceStatus
import com.farid.websitebuilder.agents.StagingCleanup
import com.farid.websitebuilder.agents.StopReason
import com.farid.websitebuilder.agents.SubagentEngine
import com.farid.websitebuilder.agents.DelegateResult
import com.farid.websitebuilder.agents.TransientSliceException
import com.farid.websitebuilder.agents.accountUsageRound
import com.farid.websitebuilder.agents.validateDelegateRequest
import com.farid.websitebuilder.agents.canonicalisePath
import com.farid.websitebuilder.agents.saturatingAddTokens
import com.farid.websitebuilder.bg.ToolConfirmationNotification
import com.farid.websitebuilder.browser.BrowserController
import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.BuildVerify
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.BrowserToolHandler
import com.farid.websitebuilder.chat.ConfirmationOutcome
import com.farid.websitebuilder.chat.DetailedConfirmationHandler
import com.farid.websitebuilder.chat.ChatWorkspaceStore
import com.farid.websitebuilder.chat.DelegateToolHandler
import com.farid.websitebuilder.chat.ExtraBuildTools
import com.farid.websitebuilder.chat.GoogleToolHandler
import com.farid.websitebuilder.chat.MemoryToolExecutor
import com.farid.websitebuilder.chat.MemoryTools
import com.farid.websitebuilder.chat.McpApprovalLabels
import com.farid.websitebuilder.chat.McpToolHandler
import com.farid.websitebuilder.chat.SiteMcpToolHandler
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.ProjectVersions
import com.farid.websitebuilder.chat.SearchMatch
import com.farid.websitebuilder.chat.QuestionHandler
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.chat.ToolConfirmationHandler
import com.farid.websitebuilder.chat.ToolConfirmationRequest
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.WebSearchHandler
import com.farid.websitebuilder.chat.WorkspaceActivityEntry
import com.farid.websitebuilder.chat.WorkspaceSubagent
import com.farid.websitebuilder.connectors.GhImportFile
import com.farid.websitebuilder.connectors.GitHubImportSink
import com.farid.websitebuilder.connectors.GitHubToolExecutor
import com.farid.websitebuilder.connectors.WhatsAppToolExecutor
import com.farid.websitebuilder.connectors.envTemplateHasRealValues
import com.farid.websitebuilder.connectors.isEnvTemplatePath
import com.farid.websitebuilder.connectors.GoogleToolExecutor
import com.farid.websitebuilder.auth.AuthManager
import com.farid.websitebuilder.auth.SiteClient
import com.farid.websitebuilder.connectors.GoogleTools
import com.farid.websitebuilder.connectors.ServiceConnectors
import com.farid.websitebuilder.connectors.ServiceTools
import com.farid.websitebuilder.keys.KeyCodec
import com.farid.websitebuilder.keys.KeyLimitKind
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyPoolRules
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStore
import com.farid.websitebuilder.keys.StoredKey
import com.farid.websitebuilder.net.CooldownStore
import com.farid.websitebuilder.net.Http
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.LocalKeyRefusalException
import com.farid.websitebuilder.net.NoProviderAvailableException
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.PartialStreamException
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import com.farid.websitebuilder.skills.FrontendDesignGate
import com.farid.websitebuilder.skills.SkillStore
import com.farid.websitebuilder.ui.DeploySiteToolExecutor
import com.farid.websitebuilder.ui.PreviewConsoleLog
import com.farid.websitebuilder.usage.UsageStore
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.nio.file.Files
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.farid.websitebuilder.net.ChatMessage as WireMessage
import com.farid.websitebuilder.net.ToolCall as WireToolCall

/**
 * W1 wiring: the adapters between the loose slices. [App] owns the
 * bridges/broadcasts (audit A6); this file owns everything the engine
 * needs injected:
 *
 *  - keys: [KeyPool] -> net [KeySource] (usable keys only, least-used
 *    interleaved, daily budgets honoured) plus lease/cooldown recording
 *    at the real HTTP call site (see [recordingInterceptor]);
 *  - browser: `browse_*` tools -> the browser tab's [BrowserController]
 *    (registered by MainActivity; always advertised — surfacing the
 *    tab is what creates the controller when it was never hosted in
 *    this process, audit B1);
 *  - delegate: `delegate_slices` -> [SubagentEngine] with a restricted
 *    per-role slice runner (planner -> parallel coders on distinct
 *    Gmail key groups -> tester; staging writes for coders, base-hash
 *    hold-back merge, delegate events logged) and live [sliceStates]
 *    for the ActivityFeed;
 *  - web: `web_fetch` is real (https, private hosts refused, HTML
 *    stripped) with a Jina AI reader fallback (`https://r.jina.ai/`
 *    + the same guarded URL, free with no key; an optional stored
 *    Jina key only raises its rate limit) when the direct fetch fails
 *    or returns a near-empty HTML shell; `web_search` first tries
 *    Google Search grounding on the user's OWN Gemini key (native
 *    Interactions API, `google_search` tool, supported models only)
 *    and otherwise falls back to DuckDuckGo's no-key HTML endpoint,
 *    explicitly labelled NOT grounding (never invented either way);
 *  - github: `github_*` tools -> connectors/GitHubToolExecutor over the
 *    encrypted connector token (one-click device flow or PAT); offered
 *    only while connected, never to subagent slices;
 *  - whatsapp: `whatsapp_*` tools -> connectors/WhatsAppToolExecutor
 *    over the server's /api/whatsapp/… endpoints (Firebase Bearer +
 *    pairing header); offered only while server-confirmed connected,
 *    never to subagent slices, never a browser substitute;
 *  - question: `ask_question` records the pending question and returns
 *    null, so the turn ends `question_pending` and App/AgentWorkService
 *    surface it as the needs-input bubble + notification (A6 path).
 */
object Wiring {

    // ------------------------------------------------------------ browser

    @Volatile
    private var browserController: BrowserController? = null

    /** MainActivity registers the browser tab's controller when hosted. */
    fun registerBrowser(controller: BrowserController) {
        browserController = controller
    }

    fun unregisterBrowser(controller: BrowserController) {
        if (browserController === controller) browserController = null
    }

    /**
     * Auto-surface hook, registered by MainActivity while it exists:
     * invoked before the first model round of a browser-work turn
     * (AgentEngine, audit B1) and again at the first browse_* call
     * if that surface did not show, so the user watching the chat
     * actually sees the browser open — and hosting the tab creates
     * the controller. Returns true when the browser tab was shown
     * (or already was); false leaves the per-turn latch unset so a
     * later browse_* call can still surface once the user is back
     * in the chat. Null (no activity) = the turn browses unseen.
     */
    @Volatile
    var browserSurfaceHandler: (() -> Boolean)? = null

    // --------------------------------------------------------- confirmation

    /**
     * UI confirmer for destructive/external tools (audit C1),
     * registered by MainActivity while it exists. Read at engine
     * creation (one engine per turn); the handler itself must deny
     * when the activity is not resumed, so a background-service
     * turn can never pop a dialog or silently proceed. Null (no
     * activity ever created / already destroyed) = engine denies
     * confirmation-required tools with an honest tool result.
     */
    @Volatile
    var confirmationHandler: ToolConfirmationHandler? = null

    // ------------------------------------------------------------- slices

    private val _sliceStates = MutableStateFlow<List<SliceState>>(emptyList())

    /**
     * Live delegate slice snapshots for ui/ActivityFeed in the chat tab.
     * Keyed by session internally: two concurrent delegates (two chats,
     * or chat + live call) merge into the published list instead of
     * overwriting each other's feed. A finished batch lingers briefly
     * for the UI, then clears itself here rather than staying "current"
     * forever.
     */
    val sliceStates: StateFlow<List<SliceState>> = _sliceStates.asStateFlow()

    // Keyed by batch (session + batch identity), not session alone:
    // two concurrent batches in one session must not overwrite each
    // other's feed (audit L4). One lock makes put+flatten and the
    // linger-clear atomic against concurrent publishers.
    private val sliceStatesLock = Any()
    private val sliceStatesByBatch =
        HashMap<String, List<SliceState>>()

    /**
     * Publish one batch snapshot: stamp the owning chat on every row
     * (the feed filters on [SliceState.sessionId]), merge into the
     * live list, and persist this chat's rows to its workspace
     * (debounced; [flush] writes at once for the terminal snapshot).
     * Returns the stamped list actually published, for the
     * linger-clear identity check.
     */
    private fun publishSliceStates(
        context: Context,
        sessionId: String,
        batchKey: String,
        states: List<SliceState>,
        flush: Boolean = false,
    ): List<SliceState> {
        val stamped = states.map {
            if (it.sessionId == sessionId) it
            else it.copy(sessionId = sessionId)
        }
        synchronized(sliceStatesLock) {
            sliceStatesByBatch["$sessionId\u0000$batchKey"] = stamped
            _sliceStates.value = sliceStatesByBatch.values.flatten()
        }
        if (stamped.isNotEmpty() && sessionId.isNotBlank()) {
            scheduleSlicePersist(context, sessionId, flush)
        }
        return stamped
    }

    // Debounced workspace persistence for slice rows: progress
    // emissions can arrive per tool call, and each save is two
    // fsync'd file writes — coalesce per chat, flush on terminal.
    private val slicePersistScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val slicePersistJobs = HashMap<String, Job>()
    /** Serialises persist read+write so a slow debounced write can
     *  never land after (and overwrite) the terminal flush. */
    private val slicePersistLock = Any()

    private fun scheduleSlicePersist(
        context: Context,
        sessionId: String,
        flush: Boolean,
    ) {
        val appContext = context.applicationContext
        synchronized(sliceStatesLock) {
            slicePersistJobs.remove(sessionId)?.cancel()
            slicePersistJobs[sessionId] = slicePersistScope.launch {
                if (!flush) delay(SLICE_PERSIST_DEBOUNCE_MS)
                persistSliceStates(appContext, sessionId)
            }
        }
    }

    /**
     * Write this chat's live slice rows (union of its batches) into
     * the chat workspace: subagents.json (rich rows, restored by
     * [restoredSliceStates]) and activity.json (feed rows, also read
     * by ChatSync's activity summary). An empty union writes
     * nothing — the linger-clear must never erase the history the
     * next chat-open restores.
     */
    private fun persistSliceStates(context: Context, sessionId: String) {
        synchronized(slicePersistLock) { persistSliceStatesLocked(context, sessionId) }
    }

    private fun persistSliceStatesLocked(context: Context, sessionId: String) {
        val rows = synchronized(sliceStatesLock) {
            sliceStatesByBatch.entries
                .filter { it.key.startsWith("$sessionId\u0000") }
                .flatMap { it.value }
        }
        if (rows.isEmpty()) return
        runCatching {
            val store = ChatWorkspaceStore(context)
            store.saveSubagents(
                sessionId, rows.map { sliceStateToWorkspaceSubagent(it) },
            )
            store.saveActivity(
                sessionId, rows.map { sliceStateToWorkspaceActivity(it) },
            )
        }
    }

    /** Live rows belonging to [sessionId] only (feed filter). */
    internal fun sliceStatesForSession(
        states: List<SliceState>,
        sessionId: String,
    ): List<SliceState> =
        if (sessionId.isBlank()) emptyList()
        else states.filter { it.sessionId == sessionId }

    internal fun sliceStateToWorkspaceSubagent(
        state: SliceState,
    ): WorkspaceSubagent = WorkspaceSubagent(
        // Batch-qualified id: slice ids repeat across batches.
        id = state.qualifiedId,
        sessionId = state.sessionId,
        role = state.role.id,
        title = state.title,
        status = state.status.name,
        detail = state.detail,
        currentTool = state.currentTool,
        filesTotal = state.filesTotal,
        filesDone = state.filesDone,
        startedAtMs = state.startedAtMs,
        finishedAtMs = state.finishedAtMs,
        summary = state.summary.orEmpty(),
        error = state.error,
        stagingRunId = state.batchId,
        batchId = state.batchId,
        trainsOnPrompts = state.trainsOnPrompts,
    )

    internal fun sliceStateToWorkspaceActivity(
        state: SliceState,
    ): WorkspaceActivityEntry = WorkspaceActivityEntry(
        id = state.qualifiedId,
        sessionId = state.sessionId,
        title = state.title,
        agentLabel = state.role.labelBn,
        status = when (state.status) {
            SliceStatus.QUEUED, SliceStatus.DEFERRED ->
                WorkspaceActivityEntry.STATUS_QUEUED
            SliceStatus.RUNNING, SliceStatus.MERGING ->
                WorkspaceActivityEntry.STATUS_RUNNING
            SliceStatus.DONE -> WorkspaceActivityEntry.STATUS_DONE
            SliceStatus.FAILED -> WorkspaceActivityEntry.STATUS_FAILED
            SliceStatus.CANCELLED ->
                WorkspaceActivityEntry.STATUS_CANCELLED
            SliceStatus.INTERRUPTED ->
                WorkspaceActivityEntry.STATUS_INTERRUPTED
        },
        detail = listOfNotNull(
            state.summary?.takeIf { it.isNotBlank() },
            state.currentTool?.takeIf { it.isNotBlank() }
                ?.let { "Tool: $it" },
            state.detail.takeIf { it.isNotBlank() },
        ).joinToString("\n"),
        error = state.error,
        startedAtMs = state.startedAtMs,
        finishedAtMs = state.finishedAtMs,
    )

    internal fun workspaceSubagentToSliceState(
        row: WorkspaceSubagent,
    ): SliceState {
        val batchId = row.batchId.ifBlank { row.stagingRunId }
        val bareId = if (batchId.isNotBlank() &&
            row.id.startsWith("$batchId/")
        ) {
            row.id.removePrefix("$batchId/")
        } else {
            row.id
        }
        return SliceState(
            id = bareId,
            role = AgentRole.fromId(row.role) ?: AgentRole.CODER,
            title = row.title,
            status = runCatching { SliceStatus.valueOf(row.status) }
                .getOrDefault(SliceStatus.INTERRUPTED),
            detail = row.detail,
            currentTool = row.currentTool,
            filesTotal = row.filesTotal,
            filesDone = row.filesDone,
            startedAtMs = row.startedAtMs,
            finishedAtMs = row.finishedAtMs,
            summary = row.summary.ifBlank { null },
            error = row.error,
            trainsOnPrompts = row.trainsOnPrompts,
            batchId = batchId,
            sessionId = row.sessionId,
        )
    }

    /**
     * Persisted slice rows for [sessionId], for restoring the feed
     * when the chat is (re)opened and no live batch is publishing.
     * Rows left non-terminal by a dead process read INTERRUPTED
     * (restoreOnLaunch also rewrites them in the store; this covers
     * a restore racing it). Falls back to activity rows when a
     * synced snapshot carried activity without subagents.
     * Call off the main thread (file reads).
     */
    fun restoredSliceStates(
        context: Context,
        sessionId: String,
    ): List<SliceState> {
        if (sessionId.isBlank()) return emptyList()
        val store = ChatWorkspaceStore(context.applicationContext)
        val liveIds = sliceStatesForSession(_sliceStates.value, sessionId)
            .map { it.qualifiedId }.toSet()
        val now = System.currentTimeMillis()
        fun settle(state: SliceState): SliceState =
            if (state.status.isTerminal ||
                state.qualifiedId in liveIds
            ) {
                state
            } else {
                state.copy(
                    status = SliceStatus.INTERRUPTED,
                    finishedAtMs = state.finishedAtMs ?: now,
                    mergePending = false,
                )
            }
        val subagents = runCatching { store.subagents(sessionId) }
            .getOrDefault(emptyList())
        if (subagents.isNotEmpty()) {
            return subagents.map {
                settle(workspaceSubagentToSliceState(it))
            }
        }
        return runCatching { store.activity(sessionId) }
            .getOrDefault(emptyList())
            .map { entry ->
                settle(
                    SliceState(
                        id = entry.id,
                        role = AgentRole.CODER,
                        title = entry.title,
                        status = when (entry.status) {
                            WorkspaceActivityEntry.STATUS_DONE ->
                                SliceStatus.DONE
                            WorkspaceActivityEntry.STATUS_FAILED ->
                                SliceStatus.FAILED
                            WorkspaceActivityEntry.STATUS_CANCELLED ->
                                SliceStatus.CANCELLED
                            WorkspaceActivityEntry.STATUS_RUNNING ->
                                SliceStatus.RUNNING
                            WorkspaceActivityEntry.STATUS_QUEUED ->
                                SliceStatus.QUEUED
                            else -> SliceStatus.INTERRUPTED
                        },
                        detail = entry.detail,
                        error = entry.error,
                        startedAtMs = entry.startedAtMs,
                        finishedAtMs = entry.finishedAtMs,
                        sessionId = sessionId,
                    ),
                )
            }
    }

    private fun clearSliceStatesLater(
        sessionId: String,
        batchKey: String,
        batch: List<SliceState>,
    ) {
        CoroutineScope(Dispatchers.Default).launch {
            delay(SLICE_STATE_LINGER_MS)
            synchronized(sliceStatesLock) {
                val key = "$sessionId\u0000$batchKey"
                // Clear this batch (batchKey is UUID-unique), but
                // never a republished non-terminal snapshot of it.
                val current = sliceStatesByBatch[key]
                if (current === batch ||
                    (current != null &&
                        current.all { it.status.isTerminal })
                ) {
                    sliceStatesByBatch.remove(key)
                    _sliceStates.value =
                        sliceStatesByBatch.values.flatten()
                }
            }
        }
    }

    // ----------------------------------------------------------- question

    // ask_question needs no registry here: the handler records nothing
    // and returns null, the engine ends the turn question_pending, and
    // the question + options travel in TurnResult to App's broadcast.
    // (A pending-question map used to sit here with zero readers.)

    // --------------------------------------------------------------- keys

    /**
     * Short-TTL caches that keep the per-call key paths from
     * decrypting every stored key on every HTTP call (audit M1).
     * KeyStore has a by-value lookup but no ids-only listing, and
     * `listMasked`/`allStored`/`statuses` each decrypt the whole
     * pool (200-300 AES-GCM entries on the A07, multiplied by
     * parallel slices), so core caches what it can verify cheaply:
     *
     *  - identity: SHA-256(secret) -> (id, provider). The secret
     *    itself is never stored here. Every hit is still verified
     *    against `store.stored(id)` (one decrypt), so a deleted,
     *    re-added or account-scoped-away key evicts and rescans
     *    instead of being attributed from stale cache.
     *  - negative: hashes known not to be stored keys (keyless-lane
     *    tokens), so those lanes do not rescan the pool per call.
     *    TTL-bounded to [NEGATIVE_TTL_MS] (2 s): a secret first seen
     *    as a keyless token and then added as a stored key is sent
     *    uncounted for at most that window (audit M2) — there is no
     *    keys->core invalidation signal yet. Misses while the store
     *    is scope-blocked are never negative-cached, so sign-in
     *    completing cannot inherit a poisoned cache.
     *  - sibling ids per provider for the interceptor's
     *    exclude-everyone-else lease; invalidated on a lease
     *    mismatch or recorded failure.
     *  - keysFor/hasKeys snapshots for candidate building. A key
     *    parked/disabled inside the TTL can still be offered, but
     *    the interceptor's lease refusal stops it being sent
     *    uncounted, and a recorded failure invalidates the snapshot.
     *    Snapshots hold plaintext secrets, so expired entries are
     *    evicted on every cache access (audit M3) instead of being
     *    retained until the next read of that provider; empty/false
     *    results cache only for [EMPTY_TTL_MS] so a just-added first
     *    key is visible almost immediately. A recorded success drops
     *    the snapshot so least-used ordering refreshes.
     *
     * The remaining decrypt-all passes live inside keys/
     * (`KeyPool.acquire`, `statuses`) and need a keys-side
     * ids-only/by-value API to remove; this cache removes core's
     * own extra passes.
     */
    class KeyLookupCache(
        private val nowMs: () -> Long = System::currentTimeMillis,
        // Shared cache only: schedule a delayed prune so secret
        // snapshots are evicted at TTL even while idle (audit M6),
        // instead of waiting for the next cache access.
        private val scheduleEviction: Boolean = false,
    ) {
        private val evictionScope by lazy {
            CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
        data class Identity(val id: String, val provider: KeyProvider)

        private val identities = ConcurrentHashMap<String, Identity>()
        private val negatives = ConcurrentHashMap<String, Long>()
        private val siblings =
            ConcurrentHashMap<KeyProvider, Pair<Set<String>, Long>>()
        private val snapshots =
            ConcurrentHashMap<KeyProvider, Pair<List<KeyEntry>, Long>>()
        private val hasKeysCache =
            ConcurrentHashMap<KeyProvider, Pair<Boolean, Long>>()
        // Boolean has-usable answer per provider (audit M6): engine
        // construction must not materialise secret snapshots just to
        // learn whether any own key is usable.
        private val usableCache =
            ConcurrentHashMap<KeyProvider, Pair<Boolean, Long>>()

        /**
         * Owner/scope tag the provider-scoped entries belong to.
         * Snapshots hold plaintext secrets and are keyed only by
         * provider, so an account switch (or a scope-block) inside
         * the TTL must never serve the previous account's keys to
         * the Router — the interceptor would then resolve them
         * against the new account, miss, and send them uncounted.
         * A changed tag drops every provider-scoped entry (and the
         * identity/negative maps, whose rows may be quarantined
         * under the old account) before anything is served.
         */
        @Volatile
        private var ownerTag: String? = null

        fun checkOwner(tag: String) {
            val previous = ownerTag
            if (previous == tag) return
            ownerTag = tag
            if (previous == null) return
            identities.clear()
            negatives.clear()
            siblings.clear()
            snapshots.clear()
            hasKeysCache.clear()
            usableCache.clear()
        }

        fun identity(hash: String): Identity? = identities[hash]

        fun rememberIdentity(hash: String, identity: Identity) {
            trimBounded(identities)
            identities[hash] = identity
            negatives.remove(hash)
        }

        /**
         * Bounded eviction (audit L8): at the cap drop an eighth of
         * the entries instead of clear()ing everything, which forced
         * a full by-value rescan per key on the next calls.
         */
        private fun trimBounded(map: ConcurrentHashMap<String, *>) {
            if (map.size < MAX_IDENTITIES) return
            var toDrop = MAX_IDENTITIES / 8
            val iterator = map.keys.iterator()
            while (toDrop > 0 && iterator.hasNext()) {
                map.remove(iterator.next())
                toDrop--
            }
        }

        fun forgetIdentity(hash: String) {
            identities.remove(hash)
        }

        /**
         * Evict every expired entry. Called on each access so secret-
         * bearing snapshots are not retained past their TTL waiting
         * for a read of the same provider (audit M3); the maps are
         * provider-sized, so the sweep is trivial.
         */
        internal fun pruneExpired() {
            val now = nowMs()
            negatives.entries.removeIf { now >= it.value }
            siblings.entries.removeIf { now >= it.value.second }
            snapshots.entries.removeIf { now >= it.value.second }
            hasKeysCache.entries.removeIf { now >= it.value.second }
            usableCache.entries.removeIf { now >= it.value.second }
        }

        fun isNegative(hash: String): Boolean {
            pruneExpired()
            return negatives.containsKey(hash)
        }

        fun rememberNegative(hash: String) {
            pruneExpired()
            trimBounded(negatives)
            negatives[hash] = nowMs() + NEGATIVE_TTL_MS
        }

        fun siblingIds(provider: KeyProvider): Set<String>? {
            pruneExpired()
            return siblings[provider]?.first
        }

        fun rememberSiblings(provider: KeyProvider, ids: Set<String>) {
            pruneExpired()
            siblings[provider] = ids to nowMs() + SIBLING_TTL_MS
        }

        fun snapshot(provider: KeyProvider): List<KeyEntry>? {
            pruneExpired()
            return snapshots[provider]?.first
        }

        fun rememberSnapshot(provider: KeyProvider, entries: List<KeyEntry>) {
            pruneExpired()
            val ttl = if (entries.isEmpty()) EMPTY_TTL_MS else SNAPSHOT_TTL_MS
            snapshots[provider] = entries to nowMs() + ttl
            if (scheduleEviction && entries.isNotEmpty()) {
                // Idle eviction (audit M6): secret snapshots must not
                // outlive their TTL just because nothing accessed the
                // cache again. A refreshed snapshot re-schedules; the
                // prune only drops entries actually expired by then.
                evictionScope.launch {
                    delay(SNAPSHOT_TTL_MS + 50L)
                    pruneExpired()
                }
            }
        }

        fun hasKeys(provider: KeyProvider): Boolean? {
            pruneExpired()
            return hasKeysCache[provider]?.first
        }

        fun rememberHasKeys(provider: KeyProvider, value: Boolean) {
            pruneExpired()
            val ttl = if (value) SNAPSHOT_TTL_MS else EMPTY_TTL_MS
            hasKeysCache[provider] = value to nowMs() + ttl
        }

        fun usable(provider: KeyProvider): Boolean? {
            pruneExpired()
            return usableCache[provider]?.first
        }

        fun rememberUsable(provider: KeyProvider, value: Boolean) {
            pruneExpired()
            val ttl = if (value) SNAPSHOT_TTL_MS else EMPTY_TTL_MS
            usableCache[provider] = value to nowMs() + ttl
        }

        /** Drop provider-scoped entries after a recorded failure. */
        fun invalidateProvider(provider: KeyProvider) {
            siblings.remove(provider)
            snapshots.remove(provider)
            hasKeysCache.remove(provider)
            usableCache.remove(provider)
        }

        /** Drop the candidate snapshot (recorded success, M3). */
        fun invalidateSnapshot(provider: KeyProvider) {
            snapshots.remove(provider)
            // A success can clear a park: the usable answer may flip.
            usableCache.remove(provider)
        }

        companion object {
            const val NEGATIVE_TTL_MS = 2_000L
            const val SIBLING_TTL_MS = 5_000L
            const val SNAPSHOT_TTL_MS = 2_000L
            /** Empty/false results: just long enough to share one
             *  engine-construction -> candidate-building sequence. */
            const val EMPTY_TTL_MS = 250L
            const val MAX_IDENTITIES = 1_024
        }
    }

    /**
     * Cache owner tag for [store]: hashed owner uid (never the uid
     * itself in a long-lived field beyond the hash the rows already
     * carry) plus the scope-block state, so entering/leaving a
     * blocked scope also invalidates secret snapshots.
     */
    private fun keyCacheOwnerTag(store: KeyStore): String =
        (if (store.isScopeBlocked()) "blocked:" else "") +
            KeyCodec.uidHash(store.ownerUid().orEmpty())

    /** SHA-256 hex of a secret, for cache keys (never the secret). */
    internal fun secretHash(secret: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(secret.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * [KeySource] over [KeyPool]: only keys usable right now (not
     * disabled, not parked, inside the daily budget), ordered
     * least-used-first interleaved across Gmail groups. This is a
     * snapshot, not a lease — Router calls it repeatedly while building
     * candidates, so it must not count uses. The use is counted at the
     * HTTP call site instead ([recordingInterceptor] leases the exact
     * key being sent). Unknown/custom providers have no net lane and
     * return empty, so the router falls to the keyless lanes.
     */
    class KeyPoolKeySource(
        private val store: KeyStore,
        private val pool: KeyPool,
        private val cache: KeyLookupCache = KeyLookupCache(),
    ) : KeySource {
        /**
         * Existence check without decrypting key values into
         * [KeyEntry]s: masked rows only. Slightly over-approximate
         * (a parked/over-budget key still counts); [keysFor]
         * re-checks usability before anything is sent, so this
         * only affects candidate filtering, never a real call.
         */
        override fun hasKeys(providerId: String): Boolean {
            val provider = KeyProvider.fromId(providerId) ?: return false
            // No net lane for custom/jina: never report (or decrypt
            // towards) keys the Router cannot send on a known lane.
            if (provider == KeyProvider.CUSTOM ||
                provider == KeyProvider.JINA
            ) {
                return false
            }
            cache.checkOwner(keyCacheOwnerTag(store))
            // Scope-blocked: key use is blocked until scoping
            // completes; a cached true must not offer the pool.
            if (store.isScopeBlocked()) {
                cache.invalidateProvider(provider)
                return false
            }
            cache.hasKeys(provider)?.let { return it }
            val result = runCatching {
                store.listMasked(provider).any { !it.disabled }
            }.getOrDefault(false)
            cache.rememberHasKeys(provider, result)
            return result
        }

        override fun keysFor(providerId: String): List<KeyEntry> {
            val provider = KeyProvider.fromId(providerId) ?: return emptyList()
            // Custom/jina keys have no Router lane (see hasKeys):
            // refuse before any decrypt/snapshot of their secrets.
            if (provider == KeyProvider.CUSTOM ||
                provider == KeyProvider.JINA
            ) {
                return emptyList()
            }
            // Account-switch guard: a snapshot taken under the
            // previous account must never be served to this one.
            cache.checkOwner(keyCacheOwnerTag(store))
            // Scope-blocked guard: statuses/allStored read empty
            // while blocked, but the snapshot cache bypassed both —
            // drop it and offer nothing until scoping completes.
            if (store.isScopeBlocked()) {
                cache.invalidateProvider(provider)
                return emptyList()
            }
            cache.snapshot(provider)?.let { return it }
            val now = System.currentTimeMillis()
            // Fail closed to the keyless lanes on a store/pool
            // read fault instead of crashing candidate building.
            val statuses = runCatching { pool.statuses(provider) }
                .getOrElse {
                    cache.rememberSnapshot(provider, emptyList())
                    return emptyList()
                }
            // Shared daily budgets (Groq/OpenRouter): rotation does not
            // multiply them, so an exhausted provider offers no keys.
            val sharedCap = when (provider) {
                KeyProvider.GROQ -> KeyPoolRules.GROQ_DAILY_BUDGET_SHARED
                KeyProvider.OPENROUTER -> KeyPoolRules.OPENROUTER_DAILY_BUDGET_SHARED
                else -> null
            }
            if (sharedCap != null && statuses.sumOf { it.usesToday } >= sharedCap) {
                cache.rememberSnapshot(provider, emptyList())
                return emptyList()
            }
            // Gemini budget is per Gmail/project group: 500/day
            // per enabled key/project, so a group of N enabled
            // keys may spend geminiGroupBudget(N) in total (the
            // same budget acquire leases against and Usage
            // reports), and no single key more than 500/day.
            // Grouping matches acquire/Usage exactly: labels
            // trimmed + lowercased, an unlabelled key its own
            // group of one, and disabled keys (store-disabled,
            // pool DISABLED verdict, or corrupt state) lend
            // neither uses nor size to the group.
            val geminiGroups: Map<String, Pair<Int, Int>> =
                if (provider == KeyProvider.GEMINI) {
                    statuses.filter {
                        !it.key.disabled && !it.corruptState &&
                            it.limitKind != KeyLimitKind.DISABLED
                    }
                        .groupBy {
                            it.key.group.trim().lowercase()
                                .ifBlank { it.key.id }
                        }
                        .mapValues { (_, keys) ->
                            keys.sumOf { it.usesToday } to keys.size
                        }
                } else {
                    emptyMap()
                }
            val usable = statuses.filter { status ->
                val groupKey = status.key.group.trim().lowercase()
                    .ifBlank { status.key.id }
                val (groupUses, enabledGroupSize) =
                    geminiGroups[groupKey] ?: (0 to 1)
                status.isUsable(now) &&
                    (provider != KeyProvider.GEMINI ||
                        (status.usesToday <
                            KeyPoolRules.GEMINI_DAILY_BUDGET_PER_KEY &&
                            groupUses <
                            KeyPoolRules.geminiGroupBudget(
                                enabledGroupSize,
                            )))
            }
            if (usable.isEmpty()) {
                cache.rememberSnapshot(provider, emptyList())
                return emptyList()
            }
            val orderedIds = KeyPoolRules.orderCandidates(
                usable.map { status ->
                    KeyPoolRules.Candidate(
                        id = status.key.id,
                        group = status.key.group,
                        usesToday = status.usesToday,
                        lastUsedAtMs = status.lastUsedAtMs,
                    )
                },
            )
            val byId = usable.associateBy { it.key.id }
            // One decrypt pass for the values, not keyValue() per key
            // (each of those re-decrypts its entry; statuses() already
            // paid one provider pass for the state rows).
            val valuesById = runCatching {
                store.allStored(provider)
                    .filter { !it.disabled && it.provider == provider }
                    .associate { it.id to it.value }
            }.getOrElse {
                cache.rememberSnapshot(provider, emptyList())
                return emptyList()
            }
            // Blank secrets are never offered, and the same secret
            // stored under two ids is offered once: the interceptor
            // leases the first row matching the sent value, so a
            // duplicate entry would lease/refuse against the wrong
            // id and burn a use on an unsent key.
            val seenSecretHashes = HashSet<String>()
            val entries = orderedIds.mapNotNull { id ->
                val status = byId[id] ?: return@mapNotNull null
                val secret = valuesById[id]
                    ?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                if (!seenSecretHashes.add(secretHash(secret))) {
                    return@mapNotNull null
                }
                KeyEntry(
                    providerId = providerId,
                    secret = secret,
                    group = status.key.group.ifBlank { null },
                    // Router budgets Gemini per projectId; the Gmail
                    // group label is that project boundary here.
                    projectId = status.key.group.ifBlank { null },
                    id = id,
                )
            }
            cache.rememberSnapshot(provider, entries)
            return entries
        }
    }

    /**
     * One cache shared by candidate building, the recording
     * interceptor and [hasUsableOwnKey], so a recorded failure
     * invalidates the snapshot that offered the key and engine
     * construction reuses the candidate snapshot instead of paying
     * its own decrypt-all pass per provider (audit M4).
     */
    private val sharedKeyCache =
        KeyLookupCache(scheduleEviction = true)

    /**
     * True when any routable provider currently offers a usable own
     * key (audit M6). Answered from [KeyPool.hasUsable] (masked
     * status rows, budgets included) behind a per-provider boolean
     * cache — NOT via keysFor, which forced every provider's decrypt
     * and cached plaintext-secret snapshots (including providers the
     * Router may never try) on every engine construction, worst in
     * the keyless shape. Recorded success/failure invalidates the
     * boolean via the shared cache. "custom" keys have no Router
     * provider and "jina" keys are not model keys at all (optional
     * web-reader key), so neither counts — a Jina-only user must
     * still get the keyless free lanes.
     */
    fun hasUsableOwnKey(store: KeyStore, pool: KeyPool): Boolean {
        // Same account-switch / scope-block guards as keysFor: a
        // cached usable=true from the previous account must not
        // suppress the keyless lanes for this one.
        sharedKeyCache.checkOwner(keyCacheOwnerTag(store))
        if (store.isScopeBlocked()) return false
        return KeyProvider.entries.any { provider ->
            if (provider == KeyProvider.CUSTOM ||
                provider == KeyProvider.JINA
            ) {
                false
            } else {
                sharedKeyCache.usable(provider) ?: runCatching {
                    pool.hasUsable(provider)
                }.getOrDefault(false).also { usable ->
                    sharedKeyCache.rememberUsable(provider, usable)
                }
            }
        }
    }

    /** Narrow store seam so [resolveSentKey] is fake-testable (M7). */
    internal interface SentKeyLookup {
        fun stored(id: String): StoredKey?
        fun storedByValue(value: String, provider: KeyProvider?): StoredKey?
        fun isScopeBlocked(): Boolean
    }

    internal fun sentKeyLookup(store: KeyStore): SentKeyLookup =
        object : SentKeyLookup {
            override fun stored(id: String): StoredKey? = store.stored(id)
            override fun storedByValue(
                value: String,
                provider: KeyProvider?,
            ): StoredKey? =
                if (provider != null) {
                    store.storedByValue(value, provider)
                } else {
                    store.storedByValue(value)
                }
            override fun isScopeBlocked(): Boolean = store.isScopeBlocked()
        }

    /**
     * Resolves the Authorization secret to its stored row, or null
     * for a keyless-lane token. Order: negative cache, verified
     * identity cache, legacy fingerprint id, then the keys-side
     * by-value scan (detected provider first, then all).
     */
    internal fun resolveSentKey(
        store: SentKeyLookup,
        cache: KeyLookupCache,
        secret: String,
    ): StoredKey? {
        val hash = secretHash(secret)
        if (cache.isNegative(hash)) return null
        cache.identity(hash)?.let { identity ->
            val row = store.stored(identity.id)
            if (row != null && row.value == secret) return row
            // Deleted / re-added since caching. While scope-blocked
            // every lookup reads null, which proves nothing — keep
            // the identity for when the scope completes (M2).
            if (!store.isScopeBlocked()) cache.forgetIdentity(hash)
        }
        store.stored(KeyCodec.idFor(secret))
            ?.takeIf { it.value == secret }
            ?.let { row ->
                cache.rememberIdentity(
                    hash, KeyLookupCache.Identity(row.id, row.provider),
                )
                return row
            }
        // Keys-side by-value lookup (audit H1): UUID-id keys are
        // only findable by scanning values. Narrow by the detected
        // provider first; a provider-corrected key falls through to
        // the full scan. Misses are negative-cached below.
        val detected = KeyCodec.detectProvider(secret)
        val row = (detected?.let { store.storedByValue(secret, it) }
            ?: store.storedByValue(secret, null))
        if (row != null) {
            cache.rememberIdentity(
                hash, KeyLookupCache.Identity(row.id, row.provider),
            )
            return row
        }
        // Never negative-cache a scope-blocked miss: storedByValue
        // returns null for every secret then, and caching it would
        // send the real key uncounted right after sign-in (M2).
        if (!store.isScopeBlocked()) cache.rememberNegative(hash)
        return null
    }

    /**
     * Lease + outcome recording at the one place that knows which key
     * actually went on the wire. Router picks the key; this interceptor
     * (injected via Router's clientFor) counts the use through
     * [KeyPool.acquire] with every sibling excluded — so exactly the
     * sent key is leased — then records success/failure with the real
     * HTTP status, Retry-After and a scrubbed error snippet for the
     * daily-vs-per-minute 429 classification. Keyless lanes (no stored
     * key matches the Authorization header) pass through untouched, as
     * do user-cancelled calls. Nothing here logs; the secret is only
     * compared in memory and scrubbed out of the error text.
     *
     * Finding the sent key: keys added before the UUID-id change have
     * deterministic fingerprint ids (KeyCodec.idFor) and resolve with
     * one decrypt; newer keys have random `key-<uuid>` ids that cannot
     * be derived from the value, so the first call with such a key
     * scans stored values (narrowed by the detected provider) and
     * caches hash -> id in [KeyLookupCache] for later calls, each
     * verified against the stored row. Keyless-lane tokens are
     * negative-cached so they do not rescan per call. (Audit H1: the
     * fingerprint-only lookup silently sent every UUID-id key
     * uncounted — no budget, park or disable recording.)
     * If the pool refuses the lease (parked/over-budget between
     * selection and send) the call is refused with a typed
     * [LocalKeyRefusalException] so the Router skips only this key
     * and re-picks another key of the same provider — a plain
     * IOException read as transport and dropped the whole provider
     * for the turn (net H1). It never proceeds uncounted, which is
     * how parallel slices overshot daily budgets.
     */
    /**
     * Every credential-shaped value on [request] that could be a
     * stored own key: ALL Authorization / x-goog-api-key /
     * x-api-key headers (not just the last one OkHttp's header()
     * returns, and not Authorization XOR x-goog — a keyless Bearer
     * plus an own x-goog key used to sail through uncounted),
     * Bearer scheme matched case-insensitively, plus key-shaped
     * query parameters. Values are only compared in memory.
     */
    internal fun credentialCandidates(request: Request): List<String> {
        val out = LinkedHashSet<String>()
        fun add(raw: String?) {
            val value = raw?.trim()?.takeIf { it.isNotBlank() } ?: return
            out.add(value)
            // "Bearer <key>" / "ApiKey <key>": the credential is
            // the last token; also keep the whole value above so a
            // stored key containing spaces still matches exactly.
            val lastToken = value.substringAfterLast(' ').trim()
            if (lastToken.isNotBlank()) out.add(lastToken)
        }
        request.headers("Authorization").forEach { header ->
            val trimmed = header.trim()
            if (trimmed.startsWith("bearer ", ignoreCase = true)) {
                add(trimmed.substring(7))
            } else {
                add(trimmed)
            }
        }
        request.headers("x-goog-api-key").forEach { add(it) }
        request.headers("x-api-key").forEach { add(it) }
        for (name in request.url.queryParameterNames) {
            if (name.lowercase() in
                setOf("key", "api_key", "apikey", "api-key", "access_token")
            ) {
                request.url.queryParameterValues(name).forEach { add(it) }
            }
        }
        return out.toList()
    }

    /**
     * Hosts a stored key of [provider] may be sent to through the
     * recording client. A stored key headed anywhere else (a
     * keyless lane, a misconfigured base URL, another provider) is
     * refused before leasing, never leaked and never counted.
     * Custom keys have no known host; https/loopback still applies.
     */
    internal fun storedKeyHostAllowed(
        provider: KeyProvider,
        host: String,
    ): Boolean {
        val clean = host.trim().lowercase().removeSuffix(".")
        return when (provider) {
            KeyProvider.GEMINI ->
                clean == "generativelanguage.googleapis.com"
            KeyProvider.GROQ -> clean == "api.groq.com"
            KeyProvider.OPENROUTER -> clean == "openrouter.ai"
            KeyProvider.JINA ->
                clean == "r.jina.ai" || clean == "s.jina.ai"
            KeyProvider.CUSTOM -> true
        }
    }

    /** Lease + outcome recording interceptor (see doc above). */
    fun recordingInterceptor(
        store: KeyStore,
        pool: KeyPool,
        cache: KeyLookupCache = KeyLookupCache(),
        // Grounding only: a 403 (Search grounding / API not
        // enabled for that key's project) or a 5xx (Google-side
        // fault) is not proof the key is bad for chat, so it must
        // not park the key (see classifyGroundingKeyFailure).
        // Lease/counting and 401/429 parking still apply.
        grounding: Boolean = false,
    ): Interceptor =
        Interceptor { chain ->
            val request = chain.request()
            // Account-switch guard for the shared snapshot cache:
            // serving the previous account's snapshot after this
            // call would re-offer its keys to the Router.
            cache.checkOwner(keyCacheOwnerTag(store))
            // Every credential on the wire must be checked, not
            // just one header: the exact own key sent must
            // lease/record, never proceed uncounted.
            val candidates = credentialCandidates(request)
            val lookup = sentKeyLookup(store)
            val storedRows = candidates
                .mapNotNull { resolveSentKey(lookup, cache, it) }
                .distinctBy { it.id }
            if (storedRows.size > 1) {
                // Two distinct own keys on one request cannot both
                // be leased/recorded exactly; refuse rather than
                // send one of them uncounted.
                storedRows.forEach { cache.invalidateProvider(it.provider) }
                throw LocalKeyRefusalException(
                    "Request carries more than one stored API key; " +
                        "refusing to send any of them uncounted.",
                )
            }
            val stored = storedRows.singleOrNull()
            if (stored == null) {
                // Scope-blocked guard: while scoping is incomplete
                // every stored lookup reads null, so an own-shaped
                // credential (e.g. from a pre-switch snapshot) must
                // be refused, not sent uncounted under the new
                // session. Keyless-lane tokens are not own-shaped
                // for a routable provider and still pass.
                if (store.isScopeBlocked() && candidates.any {
                        val detected = KeyCodec.detectProvider(it)
                        detected != null &&
                            detected != KeyProvider.CUSTOM &&
                            detected != KeyProvider.JINA
                    }
                ) {
                    throw LocalKeyRefusalException(
                        "Account key scoping is not complete; " +
                            "retrying with the current account's keys.",
                    )
                }
                return@Interceptor chain.proceed(request)
            }
            // Destination guards, before any lease is counted: a
            // stored key only ever goes over https (loopback
            // excepted, matching Http) to its own provider's host.
            val url = request.url
            if ((url.scheme != "https" &&
                    !(url.scheme == "http" &&
                        Http.isLoopbackHost(url.host))) ||
                !storedKeyHostAllowed(stored.provider, url.host)
            ) {
                cache.invalidateProvider(stored.provider)
                throw LocalKeyRefusalException(
                    "Stored API key refused for this destination; " +
                        "retrying with another key or lane.",
                )
            }
            // Disabled / wrong-account guards before acquire:
            // acquire counts the use immediately, so checking only
            // leaseStillValid afterwards burned a use on a key that
            // was never sent.
            val sessionHash = store.currentSessionUidHash()
            if (stored.disabled ||
                sessionHash == null ||
                sessionHash != stored.ownerUidHash
            ) {
                cache.invalidateProvider(stored.provider)
                throw LocalKeyRefusalException(
                    "API key is disabled or belongs to another " +
                        "account; retrying with another key or lane.",
                )
            }

            // Count the use now (acquire semantics, every sibling
            // excluded so exactly the sent key is leased). Refusal =
            // parked/over-budget since selection: fail the call so the
            // Router re-picks, instead of sending uncounted.
            // A cached sibling set that does not even contain the
            // sent key is stale (key added since): refresh it, or
            // acquire could lease a different, unexcluded key and
            // count a use on a key that is never sent.
            val siblings = cache.siblingIds(stored.provider)
                ?.takeIf { stored.id in it }
                ?.filter { it != stored.id }?.toSet()
                ?: store.listMasked(stored.provider)
                    .map { it.id }.toSet()
                    .also { cache.rememberSiblings(stored.provider, it) }
                    .filter { it != stored.id }.toSet()
            val lease = pool.acquire(stored.provider, excludeIds = siblings)
            if (lease == null || lease.id != stored.id) {
                // Parked/over-budget, or the sibling set was stale:
                // drop cached provider state so the Router's re-pick
                // rebuilds candidates from fresh rows.
                cache.invalidateProvider(stored.provider)
                throw LocalKeyRefusalException(
                    "API key is parked or over its daily budget; " +
                        "retrying with another key or lane.",
                )
            }

            // Account-switch guard (auth-keys M9): an account
            // switch/sign-out between acquire and send must not
            // burn the previous account's key under the new
            // session. Refuse so the Router re-picks.
            if (!pool.leaseStillValid(lease)) {
                cache.invalidateProvider(stored.provider)
                throw LocalKeyRefusalException(
                    "Account changed before sending; " +
                        "retrying with the current account's keys.",
                )
            }
            val response = try {
                chain.proceed(request)
            } catch (e: IOException) {
                // DNS/network outage is not the key's fault: recording
                // it parked every key the router tried during an
                // outage (audit L7). No record; Router re-picks.
                throw e
            }
            // Outcome recording is fail-soft: the lease already
            // counted the use, and a recording fault must not turn
            // a good response into a call failure (leaking the
            // unclosed response) or hide the provider's error.
            runCatching {
            if (response.isSuccessful) {
                // Call-start stamp: a park recorded after this call
                // started (by a later call) is newer and survives.
                pool.recordSuccess(stored.id, lease.acquiredAtMs)
                // Ordering freshness: next candidate build re-sorts
                // least-used instead of re-offering this key (M3).
                cache.invalidateSnapshot(stored.provider)
            } else {
                val retryAfterSec = parseRetryAfterSec(
                    response.header("Retry-After"),
                    System.currentTimeMillis(),
                )
                val peeked = runCatching {
                    response.peekBody(PEEK_BYTES).string()
                }.getOrNull()?.let { scrubSecret(it, stored.value) }
                val errorText = peeked?.take(ERROR_TEXT_CHARS)
                // Only key-fault statuses are recorded (see
                // classifyKeyFailure): 402/408/422/3xx and other
                // request faults must not park the key (audit L7).
                // Classification sees the FULL peeked body (audit L9):
                // an invalid-key marker past the recorded truncation
                // used to be missed and the dead key retried.
                val recordCode = if (grounding) {
                    classifyGroundingKeyFailure(response.code, peeked)
                } else {
                    classifyKeyFailure(response.code, peeked)
                }
                if (recordCode != null) {
                    pool.recordFailure(
                        stored.id,
                        httpCode = recordCode,
                        retryAfterSec = retryAfterSec,
                        errorText = errorText,
                        callStartedMs = lease.acquiredAtMs,
                    )
                    cache.invalidateProvider(stored.provider)
                }
            }
            }
            response
        }

    /**
     * Router whose own-key calls lease/record through [KeyPool].
     * Cooldown/budget state persists across process death (net
     * pass-4 M4): restored from prefs at construction, written back
     * on the onCooldownsChanged hook, debounced: the hook fires on
     * every recordSuccess/recordFailure/discovery park, and
     * stringifying the whole snapshot (nested maps with List<Long>
     * recentUsesMs — core Json handles both, verified) on the
     * caller thread per attempt was hot under parallel slices.
     * Writes coalesce to the latest snapshot after a short delay;
     * the snapshot carries ids/counters only — no secrets, and no
     * `disabled` flag (KeyPool owns that).
     */
    /**
     * Sign-in state for the Router's site-free Auto gate: the
     * live /api/free proxy 401s without pairing/token, so Auto
     * skips site-free signed out (direct lanes still serve).
     * Any auth-check failure reads as signed out — the safe side.
     */
    private fun siteFreeSignedIn(context: Context): Boolean =
        runCatching {
            AuthManager.shared(context).currentUser()?.uid != null
        }.getOrDefault(false)

    /**
     * Site-free client: account-scoped pairing header preferred,
     * Firebase Bearer fallback (async per-request token fetch,
     * scoped to the site host under /api/free, expectedUid
     * account-switch guard) when the signed-in account has no
     * pairing. Shared with the health probe — see
     * auth/SiteFreeAuth.kt. The auth interceptor is appended
     * after [http]'s recording interceptor so the Bearer token
     * is never leased/recorded as an own key.
     */
    private fun siteFreeAwareClient(
        context: Context,
        provider: com.farid.websitebuilder.net.ProviderConfig,
        http: okhttp3.OkHttpClient,
    ): OpenAiCompatClient =
        com.farid.websitebuilder.auth.siteFreeAwareClient(
            context, provider, http,
        )

    fun router(context: Context, store: KeyStore, pool: KeyPool): Router {
        val cache = sharedKeyCache
        val interceptor = recordingInterceptor(store, pool, cache)
        val recordingHttp = Http.streaming.newBuilder()
            .addInterceptor(interceptor)
            .build()
        val prefs = context.applicationContext.getSharedPreferences(
            COOLDOWN_PREFS, Context.MODE_PRIVATE,
        )
        // Audit B5: ONE cooldown store + persist hook for the
        // shared router AND every per-coder router. Fresh
        // per-coder stores meant parallel coders re-hit keys/
        // lanes another coder had just parked/disabled, and
        // their parks/budgets were never persisted.
        val cooldowns = CooldownStore()
        val onCooldownsChanged:
            (Map<String, Map<String, Any>>) -> Unit = { snapshot ->
                scheduleCooldownPersist(prefs, snapshot)
            }
        // Remember the key routing so delegateHandler can build
        // per-coder routers pinned to distinct Gmail groups (same
        // recording interceptor, so every send still leases/records
        // through KeyPool exactly like the shared router).
        registeredKeyRouting = RegisteredKeyRouting(
            appContext = context.applicationContext,
            store = store, pool = pool, cache = cache,
            recordingHttp = recordingHttp,
            cooldowns = cooldowns,
            onCooldownsChanged = onCooldownsChanged,
        )
        val router = Router(
            keySource = KeyPoolKeySource(store, pool, cache),
            cooldowns = cooldowns,
            clientFor = { provider ->
                siteFreeAwareClient(context, provider, recordingHttp)
            },
            onCooldownsChanged = onCooldownsChanged,
            // S10: per-attempt token usage, encrypted store.
            usageRecorder = UsageStore(context),
            siteFreeSignedIn = { siteFreeSignedIn(context) },
        )
        runCatching {
            normalizeCooldownJsonForRestore(
                prefs.getString(COOLDOWN_KEY, null),
            )?.let { router.restoreCooldownsJson(it) }
        }
        return router
    }

    private val cooldownScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // One debouncer per prefs file (router() is called once per
    // process in practice; keyed so a second router cannot steal
    // the first's pending snapshot).
    private val cooldownDebouncers =
        ConcurrentHashMap<String, CooldownPersistDebouncer>()

    /** Coalesce cooldown snapshot writes (see [router]). */
    private fun scheduleCooldownPersist(
        prefs: android.content.SharedPreferences,
        snapshot: Map<String, Map<String, Any>>,
    ) {
        val debouncer = cooldownDebouncers.computeIfAbsent(
            COOLDOWN_PREFS,
        ) {
            CooldownPersistDebouncer(cooldownScope, COOLDOWN_DEBOUNCE_MS) {
                latest ->
                runCatching {
                    val json = Json.stringify(latest)
                    if (json.length <= MAX_COOLDOWN_JSON_CHARS) {
                        // commit(), not apply(): on the IO scope, and
                        // a park earned just before process death
                        // must survive it (audit M3).
                        prefs.edit()
                            .putString(COOLDOWN_KEY, json)
                            .commit()
                    } else {
                        // Oversize: clear the stale snapshot instead
                        // of resurrecting old parks every restart.
                        prefs.edit().remove(COOLDOWN_KEY).commit()
                    }
                }
            }
        }
        debouncer.schedule(snapshot)
    }

    /**
     * Writer/reader parity for cooldown persistence (audit M4,
     * minimal): snapshots are written with core [Json] but restored
     * through net's MiniJson. Re-parse + re-stringify with core Json
     * (size-capped) so the reader only ever sees core-normalised
     * output; anything oversize/malformed/not-an-object is dropped
     * instead of feeding an unbounded stored string to MiniJson,
     * which has no input cap.
     */
    internal fun normalizeCooldownJsonForRestore(raw: String?): String? {
        if (raw.isNullOrBlank() ||
            raw.length > MAX_COOLDOWN_JSON_CHARS
        ) {
            return null
        }
        val parsed = Json.parseOrNull(raw) as? JsonValue.Obj
            ?: return null
        return Json.stringify(parsed)
    }

    internal const val COOLDOWN_DEBOUNCE_MS = 500L
    private const val COOLDOWN_PREFS = "router_cooldowns"
    private const val COOLDOWN_KEY = "snapshot_json"
    internal const val MAX_COOLDOWN_JSON_CHARS = 512 * 1024

    // ------------------------------------------------------------- engine

    /**
     * One engine per turn (cheap; state lives in [sessions]/checkpoint
     * prefs) with every tool handler wired. [sessions] is App's shared
     * instance so engine writes and App reads share one lock.
     */
    fun engine(
        context: Context,
        router: Router,
        sessions: SessionStore,
        sessionId: String,
        config: AgentEngineConfig,
        workspaceStore: ChatWorkspaceStore? = null,
    ): AgentEngine = AgentEngine(
        router = router,
        files = ProjectFiles.forProject(context, sessionId),
        sessions = sessions,
        checkpointPrefs = context.getSharedPreferences(
            AgentEngine.CHECKPOINT_PREFS, Context.MODE_PRIVATE,
        ),
        // Always advertised (audit B1): gating on a registered
        // controller made a first-ever "ব্রাউজার খোলো" run file
        // tools instead, because browse_* was never on offer and
        // surfacing (which creates the controller) was unreachable.
        // The handler surfaces first, waits for registration, and
        // only then reports honestly if no controller appears.
        browser = browserHandler(
            projectFiles = ProjectFiles.forProject(context, sessionId),
        ),
        delegate = delegateHandler(context, router, sessionId, config.preferFree, config.allowKeyless),
        questions = questionHandler(),
        webSearch = webSearchHandler(context, preferFree = config.preferFree),
        config = config,
        // Per-chat checkpoint mirror (chat/ChatWorkspace.kt). App
        // passes its shared instance so engine writes and App reads
        // share one store/lock instead of two over the same files.
        workspaceStore = workspaceStore ?: ChatWorkspaceStore(context),
        // GitHub connector tools: advertised only while connected
        // (engine checks isAvailable per turn; executor re-checks and
        // fences secret files/material at call time).
        github = GitHubToolExecutor(
            context,
            importSink = githubImportSink(context, sessionId),
        ),
        // Destructive/external tools need the user's explicit OK
        // in the app. Delegating handler reads the registered
        // confirmer per call (audit L4): a background turn started
        // before MainActivity exists can still confirm once the
        // user opens the app mid-turn; no confirmer = deny. One
        // exception, fail-closed: a SPOKEN turn whose dialog is
        // UNAVAILABLE (app not in front — the live-call case) is
        // offered as an approve/deny notification bound to this
        // exact call by one-shot token (bg/
        // ToolConfirmationNotification); a DECLINED dialog is
        // never re-asked, and typed background turns keep the
        // old deny-unseen behaviour.
        confirmation = object : DetailedConfirmationHandler {
            override suspend fun confirmDetailed(
                request: ToolConfirmationRequest,
            ): ConfirmationOutcome {
                val handler = confirmationHandler
                val outcome = when {
                    handler == null -> ConfirmationOutcome.UNAVAILABLE
                    handler is DetailedConfirmationHandler ->
                        handler.confirmDetailed(request)
                    handler.confirm(request) ->
                        ConfirmationOutcome.APPROVED
                    else -> ConfirmationOutcome.DECLINED
                }
                if (outcome != ConfirmationOutcome.UNAVAILABLE ||
                    !request.spoken
                ) {
                    return outcome
                }
                // Bengali detail only (owner order); the English
                // tool summary stays off the card.
                val body = buildString {
                    append(request.detail.ifBlank { request.summary })
                    append("\n(লাইভ কল থেকে নির্দেশ)")
                }
                return when (
                    ToolConfirmationNotification.confirm(
                        context = context,
                        chatId = request.sessionId,
                        // MCP merge/deploy/SQL/payment is not
                        // a delete: generic Bengali approval
                        // wording (tool name + detail), exact
                        // delete wording only for real deletes.
                        title = McpApprovalLabels.title(
                            request.toolName, request.detail,
                        ) ?: when (request.toolName) {
                            "move_file" ->
                                "আগের ফাইলটি ডিলিট করে বদলে দেবেন?"
                            "cancel_reminder" ->
                                "রিমাইন্ডার বাতিল করবেন?"
                            "github_import" ->
                                "আগের ফাইল ডিলিট করে ইমপোর্ট করবেন?"
                            "browse_screenshot" ->
                                "আগের ফাইল ডিলিট করে স্ক্রিনশট বসাবেন?"
                            "delete_file", "delete_dir" ->
                                "ডিলিট করবেন?"
                            else -> "এই কাজটি করতে অনুমতি দেবেন?"
                        },
                        body = body,
                        approveLabel = McpApprovalLabels
                            .approveLabel(
                                request.toolName, request.detail,
                            ) ?: when (request.toolName) {
                            "move_file", "github_import",
                            "browse_screenshot" -> "হ্যাঁ, বদলে দিন"
                            "cancel_reminder" -> "হ্যাঁ, বাতিল করুন"
                            "delete_file", "delete_dir" ->
                                "হ্যাঁ, ডিলিট করুন"
                            else -> "হ্যাঁ, অনুমতি দিলাম"
                        },
                        denyLabel = "না",
                    )
                ) {
                    ToolConfirmationNotification.Outcome.APPROVED ->
                        ConfirmationOutcome.APPROVED
                    ToolConfirmationNotification.Outcome.DECLINED ->
                        ConfirmationOutcome.DECLINED
                    ToolConfirmationNotification.Outcome.UNAVAILABLE ->
                        ConfirmationOutcome.UNAVAILABLE
                }
            }
        },
        // Google read tools, advertised only for connected
        // connectors (engine reads toolDefs() per turn).
        google = googleHandler(context),
        // WhatsApp tools: advertised only while WhatsApp is
        // server-confirmed connected for the signed-in account
        // (engine checks isAvailable per turn; executor
        // re-checks and fences reads at call time).
        whatsapp = WhatsAppToolExecutor(context),
        // Bundled skills (slice H): read_skill/list_skills +
        // trigger injection + frontend-design gate.
        skillStore = SkillStore.fromContext(context),
        // verify_build/run_check: captured preview console
        // error/warn lines for this chat's project, latest load
        // only (PreviewFragment clears per load, keyed by root).
        previewConsoleEntries = { root ->
            PreviewConsoleLog.verifyEntries(root.canonicalPath)
        },
        // Durable memory/goals/reminders (chat/MemoryTools.kt):
        // shared executor, reminders re-armed once at creation.
        // Extra build tools need no injection — the engine
        // dispatches them against the project sandbox directly.
        memoryTools = memoryToolExecutor(context),
        // Local version snapshots (chat/ProjectVersions.kt):
        // save/list agent tools for this chat; restore/delete
        // stay in the menu UI behind confirm dialogs.
        projectVersions = { id ->
            runCatching {
                ProjectVersions.forSession(context, id)
            }.getOrNull()
        },
        // Site MCP bridge (S7): shared handler so the declaration
        // cache survives across turns; uid-keyed inside, so an
        // account switch drops the previous account's tools.
        mcp = mcpToolHandler(context),
        // deploy_site (site parity): saved per-chat GitHub Pages /
        // Render settings only; no token/hook from model args.
        deploy = deployToolHandler(context),
        // Worker build verify: real build on the site worker for
        // the signed-in owner; null verdict = static check stands.
        workerVerify = workerVerifyHandler(context),
    )

    @Volatile
    private var sharedMcpHandler: McpToolHandler? = null

    /** One MCP bridge handler per process (declaration cache). */
    fun mcpToolHandler(context: Context): McpToolHandler =
        sharedMcpHandler ?: synchronized(this) {
            sharedMcpHandler ?: SiteMcpToolHandler(
                site = SiteClient(context.applicationContext),
                currentUid = {
                    runCatching {
                        AuthManager.shared(context).currentUser()?.uid
                    }.getOrNull()
                },
            ).also { sharedMcpHandler = it }
        }

    @Volatile
    private var sharedMemoryTools: MemoryToolExecutor? = null

    /**
     * One memory executor per process: MemoryTools.create also
     * re-arms pending reminders, which must not repeat per turn.
     */
    fun memoryToolExecutor(context: Context): MemoryToolExecutor =
        sharedMemoryTools ?: synchronized(this) {
            sharedMemoryTools ?: MemoryTools.create(
                context.applicationContext,
            ).also { sharedMemoryTools = it }
        }

    /** Worker build verify via the site (owner-only route). */
    fun workerVerifyHandler(
        context: Context,
    ): com.farid.websitebuilder.chat.WorkerVerifyHandler {
        val appContext = context.applicationContext
        return object : com.farid.websitebuilder.chat.WorkerVerifyHandler {
            override suspend fun verify(
                projectRoot: java.io.File,
            ): com.farid.websitebuilder.chat.WorkerVerifyVerdict? {
                val uid = runCatching {
                    AuthManager.shared(appContext).currentUser()?.uid
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
                val files = kotlinx.coroutines.withContext(
                    kotlinx.coroutines.Dispatchers.IO,
                ) {
                    com.farid.websitebuilder.chat.WorkerVerifyFiles
                        .collect(projectRoot)
                } ?: return null
                val outcome = SiteClient(appContext).workerVerifyBuild(
                    files.map {
                        SiteClient.WorkerVerifyFile(
                            it.path, it.contentB64,
                        )
                    },
                    expectedUid = uid,
                ) ?: return null
                return com.farid.websitebuilder.chat.WorkerVerifyVerdict(
                    ok = outcome.ok,
                    detail = outcome.detail,
                )
            }
        }
    }

    /** Adapt ui/DeploySiteToolExecutor to the chat port. */
    fun deployToolHandler(
        context: Context,
    ): com.farid.websitebuilder.chat.DeployToolHandler {
        val executor = DeploySiteToolExecutor(context)
        return object : com.farid.websitebuilder.chat.DeployToolHandler {
            override suspend fun execute(
                args: JsonValue.Obj,
                sessionId: String,
                projectRoot: java.io.File,
            ): String = executor.execute(args, sessionId, projectRoot)
        }
    }

    /** Adapt connectors/GoogleToolExecutor to the chat port. */
    fun googleHandler(context: Context): GoogleToolHandler {
        val executor = GoogleToolExecutor(context)
        return object : GoogleToolHandler {
            override val connectedConnectorIds: Set<String>
                get() = executor.connectedConnectorIds

            override fun toolDefs() =
                GoogleTools.toolDefs(executor.connectedConnectorIds) +
                    ServiceConnectors.toolDefs(ServiceTools.connectedIds(context))

            override suspend fun execute(
                toolName: String,
                args: JsonValue.Obj,
            ): String =
                if (ServiceConnectors.connectorIdForAnyTool(toolName) != null) {
                    ServiceTools.execute(context, toolName, args)
                } else {
                    executor.execute(toolName, args)
                }
        }
    }

    fun questionHandler(): QuestionHandler =
        QuestionHandler { _, _ ->
            // Return null: the engine ends the turn as
            // question_pending (question + options ride in
            // TurnResult), App broadcasts the question bubble, and
            // AgentWorkService posts the needs-input notification.
            // Blocking here would pin the foreground service (and its
            // wake lock) until the user answers.
            null
        }

    /**
     * github_import sink: write the fenced zipball files into this
     * chat's project sandbox ([importFilesInto] is the testable
     * core; this only resolves session -> project).
     */
    fun githubImportSink(
        context: Context,
        sessionId: String,
    ): GitHubImportSink = GitHubImportSink {
            files, destPath, overwrite, overwriteApproved ->
        importFilesInto(
            ProjectFiles.forProject(context, sessionId),
            files, destPath, overwrite, overwriteApproved,
        )
    }

    /**
     * Write fenced zipball [files] into [project]. An existing
     * file is replaced only when the call said overwrite=true
     * AND the user approved that overwrite on the card
     * ([overwriteApproved], engine-threaded like the screenshot
     * sink). overwrite=true onto an absent/empty destination
     * runs card-free, so approval is false then — and the
     * zipball download takes time — therefore existence is
     * re-probed per file here, at write time: a file that
     * appeared during the download is kept and counted, never
     * silently replaced (slice C TOCTOU). Duplicate bundle
     * paths keep the first copy; later copies are counted, not
     * written (the parser dedupes too — defence in depth).
     * Every write goes through [ProjectFiles.writeBytes]
     * (secret/symlink/quota guards), and per-file failures are
     * counted, not fatal to the rest.
     *
     * Defence in depth behind parseGitHubZipball's fence: a
     * sensitive/executable-config target (lexical or canonical,
     * so a symlinked folder cannot launder `.github/workflows`)
     * is refused and counted here too, even when overwrite was
     * confirmed — approval to replace project files is never
     * approval to plant CI/scripts/hooks. Ordinary website
     * config (package.json/vite.config) and placeholder env
     * templates pass, exactly as in the parser.
     */
    internal suspend fun importFilesInto(
        project: ProjectFiles,
        files: List<GhImportFile>,
        destPath: String?,
        overwrite: Boolean,
        overwriteApproved: Boolean,
    ): String {
        val dest = destPath?.trim()?.trim('/')?.takeIf {
            it.isNotEmpty() && it != "."
        }
        if (dest != null &&
            (ToolDefs.isSecretPath(dest) ||
                ProjectFiles.isSecretPath(dest) ||
                ToolDefs.requiresPathConfirmation(dest))
        ) {
            throw IllegalArgumentException(
                "Refusing to import into a sensitive/" +
                    "executable-config path: $dest",
            )
        }
        return withContext(Dispatchers.IO) {
            if (dest != null) {
                val destFile = project.resolve(dest)
                if (destFile.exists() && !destFile.isDirectory) {
                    throw IllegalArgumentException(
                        "Import destination $dest is a file, " +
                            "not a folder.",
                    )
                }
            }
            var written = 0
            var keptExisting = 0
            var keptDuplicates = 0
            var refusedSensitive = 0
            var failed = 0
            val failures = ArrayList<String>()
            val refused = ArrayList<String>()
            val seenTargets = HashSet<String>()
            for (file in files) {
                val target = if (dest == null) {
                    file.path
                } else {
                    "$dest/${file.path}"
                }
                // Env templates: placeholder-only passes (the
                // parser already content-fenced it; re-check so
                // this sink is safe on its own), real values
                // refuse like any secret.
                val envTemplate = isEnvTemplatePath(target)
                val canonical = runCatching {
                    project.relative(project.resolve(target))
                }.getOrNull()
                val sensitive = if (envTemplate) {
                    envTemplateHasRealValues(
                        String(file.bytes, Charsets.UTF_8),
                    )
                } else {
                    ToolDefs.requiresPathConfirmation(target) ||
                        canonical == null ||
                        ToolDefs.requiresPathConfirmation(canonical)
                }
                if (sensitive) {
                    refusedSensitive++
                    if (refused.size < 5) refused.add(file.path)
                    continue
                }
                // Duplicate bundle path (case-insensitive, like
                // the parser): keep the first copy even when an
                // approved overwrite would replace it with the
                // later one.
                if (!seenTargets.add(
                        (canonical ?: target).lowercase(),
                    )
                ) {
                    keptDuplicates++
                    continue
                }
                if (project.exists(target) &&
                    (!overwrite || !overwriteApproved)
                ) {
                    keptExisting++
                    continue
                }
                try {
                    project.writeBytes(target, file.bytes)
                    written++
                } catch (e: Exception) {
                    failed++
                    if (failures.size < 5) {
                        failures.add(
                            "${file.path}: " +
                                (e.message ?: e.javaClass.simpleName)
                                    .take(120),
                        )
                    }
                }
            }
            buildString {
                append(
                    "Wrote $written file(s) to " +
                        (dest ?: "the project root") + ".",
                )
                if (keptExisting > 0) {
                    append(
                        " Kept $keptExisting existing file(s) " +
                            "unreplaced (replacing them needs " +
                            "overwrite=true approved by the user; " +
                            "re-issue github_import so the user " +
                            "can approve the overwrite).",
                    )
                }
                if (keptDuplicates > 0) {
                    append(
                        " Kept the first copy of " +
                            "$keptDuplicates duplicate path(s) " +
                            "in the bundle; later copies were " +
                            "not written.",
                    )
                }
                if (refusedSensitive > 0) {
                    append(
                        " Refused $refusedSensitive sensitive/" +
                            "executable-config file(s): " +
                            refused.joinToString(", ") + ".",
                    )
                }
                if (failed > 0) {
                    append(" $failed file(s) failed: ")
                    append(failures.joinToString("; "))
                    append('.')
                }
            }
        }
    }

    // ------------------------------------------------------------ browser

    /**
     * One handler per engine, and one engine per turn, so the
     * surface latch below is exactly "first surface of this
     * turn": later browse_* calls never yank the user back to
     * the browser after they returned to the chat.
     *
     * Surface runs BEFORE the controller check (audit B1): when
     * the tab was never hosted in this process there is no
     * controller until surfacing hosts it, so checking first
     * threw before the surface hook could ever run. The surface
     * hook posts to the UI thread, so [execute] then waits
     * briefly for registration. [controllerWaitMs] is a test
     * seam; production waits [BROWSER_CONTROLLER_WAIT_MS].
     */
    fun browserHandler(
        controllerWaitMs: Long = BROWSER_CONTROLLER_WAIT_MS,
        projectFiles: ProjectFiles? = null,
    ): BrowserToolHandler {
        val surfacedThisTurn = AtomicBoolean(false)
        // True once a surface actually showed (or was already
        // showing) the tab: only then is a controller on its
        // way and worth waiting for. A refused surface (user on
        // another tab, call panel up, no activity) creates
        // nothing — waiting would just stall the tool result.
        val surfaceShown = AtomicBoolean(false)
        fun surfaceOnce() {
            if (surfacedThisTurn.compareAndSet(false, true)) {
                val shown = runCatching {
                    browserSurfaceHandler?.invoke() == true
                }.getOrDefault(false)
                if (shown) {
                    surfaceShown.set(true)
                } else {
                    // Not latched: a later browse_* call retries
                    // once the user is back in the chat.
                    surfacedThisTurn.set(false)
                }
            }
        }
        suspend fun awaitController(): BrowserController? {
            browserController?.let { return it }
            if (!surfaceShown.get()) return null
            val deadlineMs = System.currentTimeMillis() +
                controllerWaitMs.coerceAtLeast(0L)
            while (System.currentTimeMillis() < deadlineMs) {
                delay(BROWSER_CONTROLLER_POLL_MS)
                browserController?.let { return it }
            }
            return browserController
        }
        return object : BrowserToolHandler {
            override suspend fun surface() = surfaceOnce()

            override suspend fun execute(
                toolName: String,
                args: JsonValue.Obj,
            ): String {
                // Surface first, controller check second (B1).
                surfaceOnce()
                val controller = awaitController()
                    ?: run {
                        // No controller arrived: unlatch so the
                        // next browse_* call surfaces again
                        // instead of failing on a stale latch.
                        surfacedThisTurn.set(false)
                        surfaceShown.set(false)
                        throw IllegalStateException(
                            "Browser is not available yet (the " +
                                "browser tab could not be opened " +
                                "in this process). Tell the user " +
                                "to open the Browser tab once, " +
                                "then retry. Do not invent page " +
                                "content.",
                        )
                    }
                return when (toolName) {
                ToolDefs.BROWSE_NAVIGATE -> {
                    val url = args.requireString("url")
                    val finalUrl = controller.navigate(url).getOrThrow()
                    val title = withContext(Dispatchers.Main) {
                        controller.currentTitle
                    }
                    "Opened ${finalUrl ?: url}" +
                        (title?.takeIf { it.isNotBlank() }?.let { "\nTitle: $it" } ?: "") +
                        "\nTake a browse_snapshot before clicking or typing."
                }
                ToolDefs.BROWSE_SNAPSHOT -> {
                    val snap = controller.snapshot().getOrThrow()
                    buildString {
                        append("URL: ").append(snap.url ?: "(none)").append('\n')
                        append("Title: ").append(snap.title ?: "(none)").append('\n')
                        append(snap.elements.ifBlank { "(no interactive elements found)" })
                    }
                }
                ToolDefs.BROWSE_READ_TEXT -> {
                    val text = controller.readText().getOrThrow()
                    text.ifBlank { "(page has no visible text)" }
                }
                ToolDefs.BROWSE_CLICK -> {
                    val ref = args.requireString("ref")
                    "Clicked $ref: " + controller.click(ref).getOrThrow() +
                        "\nTake a fresh browse_snapshot; refs may have changed."
                }
                ToolDefs.BROWSE_TYPE -> {
                    val text = args["text"]?.asStringOrNull()
                        ?: throw IllegalArgumentException("browse_type needs text.")
                    val ref = args.optString("ref").takeIf { it.isNotBlank() }
                    val submit = args.optBoolean("submit", false)
                    "Typed into ${ref ?: "the focused field"}: " +
                        controller.type(ref, text, submit).getOrThrow()
                }
                ToolDefs.BROWSE_BACK ->
                    "Went back to " + (controller.back().getOrThrow() ?: "(previous page)")
                ToolDefs.BROWSE_FORWARD ->
                    "Went forward to " + (controller.forward().getOrThrow() ?: "(next page)")
                ToolDefs.BROWSE_RELOAD ->
                    "Reloaded " + (controller.reload().getOrThrow() ?: "(current page)")
                ToolDefs.BROWSE_SCROLL -> controller.scroll(
                    direction = args.optString("direction", "down"),
                    pages = args.optInt("pages", 1),
                ).getOrThrow()
                ToolDefs.BROWSE_PRESS_KEY ->
                    controller.pressKey(
                        args.requireString("key"),
                    ).getOrThrow() +
                        "\nTake a fresh browse_snapshot; the page " +
                        "may have changed."
                ToolDefs.BROWSE_FIND -> controller.findText(
                    args.requireString("text"),
                ).getOrThrow()
                ToolDefs.BROWSE_HOVER -> {
                    val ref = args.requireString("ref")
                    controller.hover(ref).getOrThrow() +
                        "\nTake a fresh browse_snapshot to see " +
                        "what the hover revealed."
                }
                ToolDefs.BROWSE_SCREENSHOT -> {
                    val project = projectFiles
                        ?: throw IllegalStateException(
                            "browse_screenshot needs a project to " +
                                "save into; none is wired here.",
                        )
                    // Default is non-public: a signed-in page
                    // capture must not land in served assets.
                    val path = args.optString("path")
                        .takeIf { it.isNotBlank() }
                        ?: BrowserController.defaultScreenshotPath(
                            System.currentTimeMillis(),
                        )
                    require(path.lowercase().endsWith(".png")) {
                        "browse_screenshot path must end in .png."
                    }
                    BrowserController.screenshotPathRefusal(path)
                        ?.let { throw IllegalArgumentException(it) }
                    require(!ToolDefs.isSensitivePath(path)) {
                        "Refusing to save a screenshot over a " +
                            "sensitive path: $path"
                    }
                    val bitmap = controller.screenshot().getOrThrow()
                    try {
                        val bytes = ByteArrayOutputStream().use { out ->
                            check(
                                bitmap.compress(
                                    Bitmap.CompressFormat.PNG, 100, out,
                                ),
                            ) { "Screenshot PNG encoding failed." }
                            out.toByteArray()
                        }
                        // TOCTOU re-probe immediately before the
                        // write: capture/encode took time, and a
                        // target that appeared after the engine's
                        // probe/card decision must not be silently
                        // replaced. Only an approved overwrite
                        // (engine-injected flag; the model cannot
                        // set it) may replace an existing file.
                        val overwriteApproved = args.optBoolean(
                            AgentEngine
                                .SCREENSHOT_OVERWRITE_APPROVED_ARG,
                            false,
                        )
                        val info = withContext(Dispatchers.IO) {
                            check(
                                AgentToolPolicy
                                    .screenshotWriteAllowed(
                                        targetExistsNow =
                                            project.exists(path),
                                        overwriteApproved =
                                            overwriteApproved,
                                    ),
                            ) {
                                "Screenshot NOT saved: $path " +
                                    "appeared after it was " +
                                    "checked, so replacing it " +
                                    "was never approved. " +
                                    "Re-issue browse_screenshot " +
                                    "so the user can approve " +
                                    "the overwrite."
                            }
                            project.writeBytes(path, bytes)
                        }
                        "Screenshot saved to ${info.path} " +
                            "(${bitmap.width}x${bitmap.height}, " +
                            "${info.sizeBytes} bytes). The image " +
                            "itself is not returned to you; use " +
                            "browse_snapshot / browse_read_text " +
                            "to see the page."
                    } finally {
                        bitmap.recycle()
                    }
                }
                else -> throw IllegalArgumentException("Unknown browser tool: $toolName")
                }
            }
        }
    }

    /** How long a browse_* call waits for the surfaced tab's controller. */
    internal const val BROWSER_CONTROLLER_WAIT_MS = 5_000L
    private const val BROWSER_CONTROLLER_POLL_MS = 50L

    // ---------------------------------------------------------------- web

    /**
     * [context] supplies (lazily, only when a path actually runs)
     * the user's OWN Gemini key for Google Search grounding in
     * web_search and the OPTIONAL stored Jina AI key for the
     * web_fetch reader fallback; null still gets both free paths
     * (DuckDuckGo search, no-key Jina reader). [preferFree] is the
     * free-lane toggle and orders CHAT lanes only: it must never
     * bypass grounding, or the default-on toggle makes Google
     * Search grounding unreachable even with an own Gemini key
     * (the reported break). Grounding is attempted whenever an
     * own-key context exists; no usable own key (keyless visitor,
     * all keys parked) falls back to free search, labelled
     * not-grounding. Same two tools, same confirmation gate either
     * way — grounding and the reader are inside
     * web_search/web_fetch, not new tool
     * surfaces (no duplicate jina or google_search tool names).
     */
    fun webSearchHandler(
        context: Context? = null,
        preferFree: Boolean = false,
    ): WebSearchHandler {
        val appContext = context?.applicationContext
        return WebSearchHandler { toolName, args ->
            when (toolName) {
                ToolDefs.WEB_SEARCH -> webSearch(
                    query = args.requireString("query"),
                    maxResults = args.optInt("max_results", 5),
                    appContext = appContext,
                    preferFree = preferFree,
                )
                // preferFree intentionally not a grounding gate:
                // see shouldAttemptGrounding.
                ToolDefs.WEB_FETCH -> webFetch(
                    args.requireString("url"),
                    jinaKey = { storedJinaKey(appContext) },
                )
                else -> throw IllegalArgumentException("Unknown web tool: $toolName")
            }
        }
    }

    /**
     * First enabled stored Jina AI key, or null. Any store failure
     * reads as "no key": the reader is free without one, so a broken
     * key store must never break web_fetch. The value is used only
     * as an Authorization header to r.jina.ai, never logged/shown.
     */
    private fun storedJinaKey(appContext: Context?): String? {
        if (appContext == null) return null
        return runCatching {
            KeyStore(appContext).allStored(KeyProvider.JINA)
                .firstOrNull { !it.disabled }
                ?.value
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /**
     * Search parity (site rule): Google Search grounding only on
     * the user's OWN Gemini key; every other path is a free search
     * fallback explicitly labelled NOT grounding. Jina search
     * (s.jina.ai) is deliberately not auto-used: it needs a Jina
     * key and bills a fixed token charge per query, so spending a
     * stored reader key on search unasked would be dishonest; the
     * keyless Jina READER fallback lives inside web_fetch instead.
     */
    private suspend fun webSearch(
        query: String,
        maxResults: Int,
        appContext: Context?,
        preferFree: Boolean,
    ): String {
        val limit = maxResults.coerceIn(1, 10)
        // Model-supplied query: cap it so it cannot become a
        // multi-KB URL / prompt (audit L6).
        val cappedQuery = query.trim().take(MAX_SEARCH_QUERY_CHARS)
        val grounding = if (
            shouldAttemptGrounding(
                preferFree = preferFree,
                hasOwnKeyContext = appContext != null,
            )
        ) {
            groundedWebSearch(appContext!!, cappedQuery, limit)
        } else {
            GroundingOutcome(
                text = null,
                fallbackReason = "no own-key context is available " +
                    "in this path",
            )
        }
        grounding.text?.let { return it }
        return freeWebSearch(cappedQuery, limit, grounding.fallbackReason)
    }

    private data class GroundingOutcome(
        val text: String?,
        val fallbackReason: String,
    )

    /**
     * Google Search grounding via the native Gemini Interactions
     * API (`tools: [{type: "google_search"}]`, x-goog-api-key) on a
     * usable own key from the same pool the Router uses. The call
     * goes through [recordingInterceptor], so the exact key sent is
     * leased/counted and a 401/429 parks it exactly like a chat
     * call — grounding never bypasses budgets. A grounding 403
     * (grounding/API not enabled for that project) or 5xx
     * (Google-side fault) does NOT park the key: neither proves
     * the key is bad for chat. Only models Google lists as
     * grounding-supported are tried (Hydrogen and 3.1 Flash-Lite
     * are not listed, so they are excluded even though they head
     * other chains). A reply with no search citations is NOT
     * accepted as grounded. Any failure returns a plain fallback
     * reason (status only, never key/error bodies) and the caller
     * runs the labelled free fallback.
     *
     * Time budget: the engine gives web_search 90 s total and the
     * free fallback needs up to [FETCH_DEADLINE_MS] of it, so all
     * grounding attempts together get [GROUNDING_BUDGET_MS] with
     * [GROUNDING_ATTEMPT_MS] per attempt (previously 60 s x up to
     * 4 attempts, which the tool timeout killed before any
     * fallback could run). Coroutine cancellation cancels the
     * in-flight OkHttp call via a watcher — blocking execute()
     * alone ignores it and would keep the key/thread busy past
     * the tool timeout.
     */
    private suspend fun groundedWebSearch(
        appContext: Context,
        query: String,
        limit: Int,
    ): GroundingOutcome {
        val store = KeyStore(appContext)
        val pool = KeyPool(appContext, store)
        val keys = runCatching {
            KeyPoolKeySource(store, pool, sharedKeyCache)
                .keysFor(KeyProvider.GEMINI.id)
        }.getOrDefault(emptyList())
        if (keys.isEmpty()) {
            return GroundingOutcome(
                text = null,
                fallbackReason = "no usable own Gemini key " +
                    "(add one in Keys for Google Search grounding)",
            )
        }
        val client = Http.standard.newBuilder()
            .addInterceptor(
                recordingInterceptor(
                    store, pool, sharedKeyCache, grounding = true,
                ),
            )
            .build()
        // One deadline across every key/model attempt, like
        // fetchRaw's hops: each attempt gets the smaller of the
        // per-attempt cap and what is left of the budget.
        val deadlineNanos = System.nanoTime() +
            GROUNDING_BUDGET_MS * 1_000_000L
        val parentJob = currentCoroutineContext()[Job]
        var reason = "Google Search grounding did not return citations"
        var attempts = 0
        for (key in keys.take(MAX_GROUNDING_KEYS)) {
            var keyFault = false
            for (model in GROUNDING_MODELS) {
                if (attempts >= MAX_GROUNDING_ATTEMPTS) break
                val remainingMs =
                    (deadlineNanos - System.nanoTime()) / 1_000_000L
                val attemptMs = groundingAttemptTimeoutMs(remainingMs)
                if (attemptMs <= 0L) {
                    reason = "Google Search grounding timed out " +
                        "within its time budget"
                    break
                }
                currentCoroutineContext().ensureActive()
                attempts++
                val request = Request.Builder()
                    .url(GEMINI_INTERACTIONS_URL)
                    .header("x-goog-api-key", key.secret)
                    .post(
                        groundedSearchRequestJson(query, limit, model)
                            .toRequestBody(GROUNDING_JSON_MEDIA),
                    )
                    .build()
                val call = client.newCall(request)
                call.timeout().timeout(attemptMs, TimeUnit.MILLISECONDS)
                // Cancel watcher: tool timeout / user stop cancels
                // the coroutine, not the blocking execute() — cancel
                // the call so the socket, thread and key lease end
                // with the tool instead of running on past it.
                val watcher = parentJob?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) call.cancel()
                }
                val outcome = try {
                    withContext(Dispatchers.IO) {
                        call.execute().use { response ->
                            val body = readCappedBody(response)
                            response.code to body
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    // A watcher-cancelled call surfaces as
                    // IOException("Canceled"), not
                    // CancellationException: never swallow a real
                    // cancellation as a key fault / fallback.
                    if (parentJob?.isCancelled == true) {
                        throw CancellationException(
                            "Grounding call cancelled",
                        )
                    }
                    // Parked/over-budget refusal from the recording
                    // interceptor, or a network fault: try the next
                    // key, never resend uncounted on this one.
                    reason = "grounding call failed before a reply " +
                        "(network or key parked/over budget)"
                    keyFault = true
                    null
                } finally {
                    watcher?.dispose()
                }
                if (outcome == null) break
                val (code, body) = outcome
                if (code in 200..299) {
                    val parsed = parseGroundedSearchResponse(body, limit)
                    if (parsed != null) {
                        return GroundingOutcome(
                            text = formatGroundedSearch(
                                query, model, parsed,
                            ),
                            fallbackReason = "",
                        )
                    }
                    // 200 without citations: the model chose not
                    // to search (grounding is model-decided), it
                    // is not proof grounding is unavailable. Try
                    // the next supported model on the same key
                    // (attempt cap still bounds spend) instead of
                    // abandoning grounding after one reply; only
                    // when every attempt is citation-less does the
                    // caller run the labelled free fallback.
                    reason = "Gemini answered without Google " +
                        "Search citations, so it is not treated " +
                        "as grounded"
                    continue
                }
                reason = "Google Search grounding failed on your " +
                    "Gemini key (HTTP $code)"
                // 400/404 = model/tool shape unsupported here: try
                // the next supported model on the same key. Other
                // faults (401/403/429, 5xx) move to the next key;
                // only 401/429 park it (403/5xx grounding faults
                // are not chat key faults, see interceptor).
                if (code != 400 && code != 404) {
                    keyFault = true
                    break
                }
            }
            if (!keyFault && attempts >= MAX_GROUNDING_ATTEMPTS) break
            if (System.nanoTime() >= deadlineNanos) break
        }
        return GroundingOutcome(text = null, fallbackReason = reason)
    }

    /** Response body capped like fetchRaw: a huge reply cannot OOM. */
    private fun readCappedBody(response: okhttp3.Response): String {
        val stream = response.body?.byteStream() ?: return ""
        return stream.use { input ->
            val buffer = ByteArray(FETCH_MAX_BYTES + 1)
            var total = 0
            while (total < buffer.size) {
                val read = input.read(buffer, total, buffer.size - total)
                if (read < 0) break
                total += read
            }
            String(buffer.copyOf(minOf(total, FETCH_MAX_BYTES)), Charsets.UTF_8)
        }
    }

    private fun formatGroundedSearch(
        query: String,
        model: String,
        parsed: GroundedSearchResult,
    ): String = buildString {
        append("Search results (").append(GROUNDED_SEARCH_LABEL)
        append(", model ").append(model).append(") for: ").append(query)
        if (parsed.queries.isNotEmpty()) {
            append("\nGoogle queries run: ")
            append(parsed.queries.joinToString("; "))
        }
        append("\n\n").append(parsed.text.trim().take(GROUNDED_TEXT_CHARS))
        append(
            "\n\nSources (keep the [n] markers above in your " +
                "answer and cite these; do not invent others):",
        )
        parsed.sources.forEachIndexed { index, source ->
            append('\n').append(index + 1).append(". ").append(source.title)
            append("\n   ").append(source.url)
        }
    }

    /**
     * Free fallback, no key needed: DuckDuckGo's HTML endpoint (the
     * same engine the browser tab falls back to) fetched through
     * the guarded [fetchRaw] path, results parsed out of the
     * markup. Always labelled NOT Google Search grounding, with
     * why grounding did not run. Failure is an honest error, never
     * invented results. The query leaves the phone to DuckDuckGo,
     * like any search box.
     */
    private suspend fun freeWebSearch(
        cappedQuery: String,
        limit: Int,
        fallbackReason: String,
    ): String {
        val url = "https://html.duckduckgo.com/html/?q=" +
            URLEncoder.encode(cappedQuery, "UTF-8")
        val page = try {
            fetchRaw(url, tool = "web_search")
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw IOException(
                "web_search failed: $fallbackReason; the " +
                    "$FREE_SEARCH_LABEL also failed (${e.message}). " +
                    "Do not invent results or sources; try web_fetch " +
                    "on a known URL or say plainly that you cannot " +
                    "verify the fact.",
            )
        }
        val results = parseSearchResults(page.body, limit)
        if (results.isEmpty()) {
            throw IOException(
                "web_search found no readable results: " +
                    "$fallbackReason; the $FREE_SEARCH_LABEL " +
                    "returned nothing readable (the endpoint may be " +
                    "blocking this device). Do not invent results or " +
                    "sources; try web_fetch on a known URL or say " +
                    "plainly that you cannot verify the fact.",
            )
        }
        return buildString {
            append("Search results (").append(FREE_SEARCH_LABEL)
            append(") for: ").append(cappedQuery)
            append("\nGrounding status: ").append(fallbackReason)
            append(
                ". If you describe these sources to the user, say " +
                    "plainly this was free search, not Google " +
                    "Search grounding.",
            )
            append("\nVerify important facts by fetching the page.\n")
            results.forEachIndexed { index, result ->
                append('\n').append(index + 1).append(". ").append(result.title)
                append("\n   ").append(result.url)
                if (result.snippet.isNotBlank()) {
                    append("\n   ").append(result.snippet)
                }
            }
        }
    }

    /** One fetched page: decoded body plus where it finally came from. */
    private data class FetchedPage(
        val body: String,
        val contentType: String,
        val finalUrl: String,
        val host: String,
        val truncated: Boolean,
    )

    // One redirect-off client for all fetches (dispatcher/pool reuse);
    // redirects are followed manually in fetchRaw so every hop is
    // re-checked against the https/private-host rules.
    private val fetchClient by lazy {
        Http.standard.newBuilder()
            // Core H1: resolve through the public-only DNS below,
            // so a public hostname whose A/AAAA points at the LAN
            // (DNS rebinding) is refused at connect time — the
            // hostname guard alone never sees the address. Pinning
            // in Dns also closes the resolve/connect TOCTOU: OkHttp
            // connects only to addresses this lookup returned.
            .dns(publicOnlyDns())
            .followRedirects(false)
            .followSslRedirects(false)
            // Total deadline (audit L6): a slow-drip server must not
            // hold the tool round until the engine deadline.
            .callTimeout(FETCH_DEADLINE_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    /**
     * Direct fetch first; Jina AI reader (`https://r.jina.ai/<url>`,
     * clean markdown text, free with no key) only as a fallback when
     * the direct fetch fails (blocked/timeout/non-text) or returns a
     * near-empty HTML shell (JS-rendered page). The guard runs BEFORE
     * any network call and a refusal is final: a private/http/
     * credentialled URL is never handed to the reader either, so the
     * fallback cannot launder an SSRF target through a third party.
     * No confirmation card gates web_fetch (owner order: cards
     * only for delete/destructive); the fetch guard above is a
     * refusal, not a card.
     */
    private suspend fun webFetch(
        rawUrl: String,
        jinaKey: () -> String? = { null },
    ): String {
        val url = rawUrl.trim()
        val uri = runCatching { URI(url) }.getOrNull()
            ?: throw IllegalArgumentException("web_fetch needs a valid URL.")
        fetchGuardError(uri, "web_fetch")?.let {
            throw IllegalArgumentException(it)
        }
        var directError: IOException? = null
        val page = try {
            fetchRaw(url, tool = "web_fetch")
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            directError = e
            null
        }
        if (page != null) {
            val text = readableText(page)
            val thinHtmlShell = page.contentType.contains("html") &&
                text.trim().length < JINA_FALLBACK_MIN_TEXT_CHARS
            if (!thinHtmlShell || jinaReaderUrl(url) == null) {
                return formatFetchResult(
                    host = page.host,
                    uri = runCatching { URI(page.finalUrl) }.getOrNull(),
                    page = page,
                    text = text,
                    viaJinaReader = false,
                )
            }
            // Near-empty shell: try the reader, but a reader failure
            // must not turn a successful (if thin) fetch into an error.
            val readerPage = try {
                fetchViaJinaReader(url, jinaKey)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                null
            }
            if (readerPage != null && readableText(readerPage).isNotBlank()) {
                return formatFetchResult(
                    host = uri.host.lowercase(),
                    uri = uri,
                    page = readerPage,
                    text = readableText(readerPage),
                    viaJinaReader = true,
                )
            }
            return formatFetchResult(
                host = page.host,
                uri = runCatching { URI(page.finalUrl) }.getOrNull(),
                page = page,
                text = text,
                viaJinaReader = false,
            )
        }
        // Direct fetch failed: reader fallback, else an honest
        // combined error (host-only messages, never the raw URL).
        if (jinaReaderUrl(url) == null) throw directError!!
        val readerPage = try {
            fetchViaJinaReader(url, jinaKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw IOException(
                "${directError!!.message} " +
                    "Jina AI reader fallback also failed: ${e.message}",
            )
        }
        return formatFetchResult(
            host = uri.host.lowercase(),
            uri = uri,
            page = readerPage,
            text = readableText(readerPage),
            viaJinaReader = true,
        )
    }

    private fun readableText(page: FetchedPage): String =
        if (page.contentType.contains("html")) {
            stripHtml(page.body)
        } else {
            page.body
        }

    private fun formatFetchResult(
        host: String,
        uri: URI?,
        page: FetchedPage,
        text: String,
        viaJinaReader: Boolean,
    ): String = buildString {
        // rawPath, not path: a decoded %0A would inject fake
        // lines into the tool result (audit L6). For reader results
        // [host]/[uri] are the ORIGINAL page, never r.jina.ai, so
        // citations still name the real source.
        append("Source: https://").append(host)
            .append(uri?.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
        // Query included: citations must identify the exact page.
        // (The model supplied this URL; errors never echo it.)
        uri?.rawQuery?.let { append('?').append(it.take(500)) }
        if (viaJinaReader) append(" (via Jina AI reader)")
        append("\n\n")
        append(text.trim().take(FETCH_TEXT_CHARS))
        if (page.truncated || text.trim().length > FETCH_TEXT_CHARS) {
            append("\n\n[truncated]")
        }
    }

    /**
     * Reader URL for [rawUrl], or null when the fallback must not
     * run. Pure and guard-identical to web_fetch: https only, no
     * embedded credentials, host present and not private/local
     * (same [fetchGuardError] gate, encoded-IP forms included).
     * Already-reader URLs return null (no double wrap), and the
     * fragment is stripped — it would bind to the r.jina.ai URL
     * instead of the target, and fragments never reach an origin.
     */
    internal fun jinaReaderUrl(rawUrl: String): String? {
        val url = rawUrl.trim()
        if (url.isEmpty() || url.length > MAX_FETCH_URL_CHARS) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (fetchGuardError(uri, "web_fetch") != null) return null
        if (uri.host.lowercase() == JINA_READER_HOST) return null
        return "https://$JINA_READER_HOST/" + url.substringBefore('#')
    }

    /**
     * One reader fetch through the same guarded [fetchRaw] path
     * (r.jina.ai itself passes the guard; every redirect hop is
     * re-checked and the key header is dropped off-host there).
     * Free with no key; a stored key only raises the rate limit, so
     * a key the reader rejects (401/403) retries once keyless — a
     * stale optional key must not block reading.
     */
    private suspend fun fetchViaJinaReader(
        url: String,
        jinaKey: () -> String?,
    ): FetchedPage {
        val readerUrl = jinaReaderUrl(url)
            ?: throw IOException(
                "web_fetch Jina AI reader fallback is not available " +
                    "for this URL.",
            )
        val key = runCatching {
            jinaKey()?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
        val attempts: List<String?> =
            if (key != null) listOf(key, null) else listOf(null)
        var lastError: IOException? = null
        for ((index, attemptKey) in attempts.withIndex()) {
            try {
                return fetchRaw(
                    readerUrl,
                    tool = "web_fetch",
                    extraHeaders = buildMap {
                        put("Accept", "text/plain, text/markdown;q=0.9")
                        if (attemptKey != null) {
                            put("Authorization", "Bearer $attemptKey")
                        }
                    },
                    deadlineMs = JINA_READER_DEADLINE_MS,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                lastError = e
                val keyRejected = e is FetchHttpException &&
                    (e.code == 401 || e.code == 403)
                if (!keyRejected || index == attempts.lastIndex) throw e
            }
        }
        throw lastError ?: IOException("web_fetch Jina AI reader failed.")
    }

    /** HTTP-status fetch failure, so callers can branch on the code. */
    internal class FetchHttpException(
        val code: Int,
        message: String,
    ) : IOException(message)

    /**
     * Guarded fetch shared by web_fetch/web_search: https only,
     * private/loopback hosts refused (the model must not reach the LAN
     * through the phone), body capped, charset honoured. Host checks
     * reuse [BrowserController.isPrivateHost] — the one hardened gate
     * (encoded IPv4 forms like 127.1 / 0x7f000001, CGNAT,
     * .internal/.lan, single-label names, IPv4-mapped IPv6) — instead
     * of a second, weaker copy here. Embedded credentials (userinfo)
     * are refused: they would leak into errors/logs and can disguise
     * the real host. DNS rebinding to a private address is refused
     * by [publicOnlyDns] on [fetchClient] (core H1). Error messages
     * never echo the raw URL, which may
     * carry a password. [extraHeaders] (the Jina reader's Accept /
     * optional Authorization) are sent only while the hop host is
     * still the original host — a cross-host redirect must never
     * receive the reader key.
     */
    private suspend fun fetchRaw(
        url: String,
        tool: String,
        extraHeaders: Map<String, String> = emptyMap(),
        deadlineMs: Long = FETCH_DEADLINE_MS,
    ): FetchedPage {
        val uri = runCatching { URI(url) }.getOrNull()
            ?: throw IllegalArgumentException("$tool needs a valid URL.")
        fetchGuardError(uri, tool)?.let {
            throw IllegalArgumentException(it)
        }
        val host = uri.host.lowercase()
        return withContext(Dispatchers.IO) {
            var currentUrl = url
            var currentHost = host
            var redirects = 0
            // ONE deadline across all hops (audit L1): callTimeout is
            // per call, so each hop gets only the remaining budget.
            val deadlineNanos = System.nanoTime() +
                deadlineMs * 1_000_000L
            while (true) {
                val remainingMs =
                    (deadlineNanos - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0L) {
                    throw IOException(
                        "$tool $currentHost timed out.",
                    )
                }
                val requestBuilder = Request.Builder().url(currentUrl).get()
                    .header(
                        "Accept",
                        "text/html, text/plain, application/json;q=0.9",
                    )
                // Extra headers (reader Accept/Authorization) only on
                // the original host: never leak the Jina key to a
                // redirect target. header() replaces, so a reader
                // Accept overrides the default above.
                if (currentHost == host) {
                    for ((name, value) in extraHeaders) {
                        requestBuilder.header(name, value)
                    }
                }
                val request = requestBuilder.build()
                val hopClient = fetchClient.newBuilder()
                    .callTimeout(remainingMs, TimeUnit.MILLISECONDS)
                    .build()
                val response = hopClient.newCall(request).execute()
                if (response.code in 300..399) {
                    val location = response.header("Location")
                    response.close()
                    if (location.isNullOrBlank() || redirects >= 3) {
                        throw IOException(
                            "$tool $currentHost redirected too many times.",
                        )
                    }
                    val next = runCatching {
                        URI(currentUrl).resolve(location)
                    }.getOrNull()
                    if (next == null || fetchGuardError(next, tool) != null) {
                        // Host only, never the Location value itself:
                        // it may embed credentials.
                        throw IOException(
                            "$tool refuses redirect" +
                                (next?.host?.let { " to $it" } ?: "") + ".",
                        )
                    }
                    currentUrl = next.toString()
                    currentHost = next.host.lowercase()
                    redirects++
                    continue
                }
                return@withContext response.use { response ->
                    if (!response.isSuccessful) {
                        throw FetchHttpException(
                            response.code,
                            "$tool $currentHost failed: HTTP ${response.code}",
                        )
                    }
                    val rawContentType = response.header("Content-Type").orEmpty()
                    val contentType = rawContentType
                        .substringBefore(';').trim().lowercase()
                    if (contentType.isNotEmpty() &&
                        !contentType.startsWith("text/") &&
                        contentType != "application/json" &&
                        contentType != "application/xhtml+xml"
                    ) {
                        throw IOException(
                            "$tool $currentHost returned $contentType, " +
                                "not readable text.",
                        )
                    }
                    val bytes = response.body?.byteStream()?.use { input ->
                        val buffer = ByteArray(FETCH_MAX_BYTES + 1)
                        var total = 0
                        while (total < buffer.size) {
                            val read = input.read(buffer, total, buffer.size - total)
                            if (read < 0) break
                            total += read
                        }
                        buffer.copyOf(total)
                    } ?: ByteArray(0)
                    // Missing Content-Type is not a free pass for
                    // binary bodies (audit L6/L1): sniff the whole
                    // capped body, not just the first 1 KB.
                    if (contentType.isEmpty() && looksBinary(bytes)) {
                        throw IOException(
                            "$tool $currentHost returned binary data, " +
                                "not readable text.",
                        )
                    }
                    // Honour the declared charset (ISO-8859-1 pages
                    // mojibake as UTF-8); unknown names fall back.
                    val charset = rawContentType.split(';')
                        .map { it.trim() }
                        .firstOrNull { it.startsWith("charset=", ignoreCase = true) }
                        ?.substringAfter('=')?.trim()
                        ?.trim('"', '\'')?.trim()
                        ?.let { name ->
                            runCatching { Charset.forName(name) }.getOrNull()
                        } ?: Charsets.UTF_8
                    FetchedPage(
                        body = String(
                            bytes.copyOf(minOf(bytes.size, FETCH_MAX_BYTES)),
                            charset,
                        ),
                        contentType = contentType,
                        finalUrl = currentUrl,
                        host = currentHost,
                        truncated = bytes.size > FETCH_MAX_BYTES,
                    )
                }
            }
            @Suppress("UNREACHABLE_CODE")
            throw IOException("$tool $host failed.")
        }
    }

    /**
     * Pure SSRF guard decision (audit M7): null when [uri] may be
     * fetched, else the refusal message. https only, no embedded
     * credentials, host present and not private/local. Error text
     * carries the host/scheme only, never the raw URL.
     */
    /**
     * Binary sniff for bodies with no Content-Type (audit L1): any
     * NUL in the capped body, or a high control-byte ratio in the
     * head (UTF-16/late-binary shapes the 1 KB NUL check missed).
     */
    internal fun looksBinary(bytes: ByteArray): Boolean {
        if (bytes.any { it == 0.toByte() }) return true
        val head = minOf(bytes.size, 8192)
        if (head == 0) return false
        var controls = 0
        for (i in 0 until head) {
            val b = bytes[i].toInt() and 0xFF
            if (b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0D &&
                b != 0x0C
            ) {
                controls++
            }
        }
        return controls * 10 > head * 3
    }

    /**
     * DNS for [fetchClient] that refuses non-public answers (core
     * H1): every address [delegate] returns for a host must be a
     * global address, judged on the address itself by
     * [BrowserController.isGlobalAddress] (the same hardened
     * private/loopback/link-local/CGNAT/ULA/mapped ranges as the
     * hostname guard, with no hostAddress string round-trip).
     * ANY non-global address refuses the whole lookup — returning
     * the public subset would still let a rebinding answer steer a
     * retry, and a mixed answer is an attack shape, not a CDN one.
     * The refusal names the host only, never the resolved LAN
     * address. [delegate] is injectable for tests.
     */
    internal fun publicOnlyDns(delegate: Dns = Dns.SYSTEM): Dns =
        object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
            val addresses: List<InetAddress> = delegate.lookup(hostname)
            if (addresses.isEmpty() || addresses.any { address ->
                    !BrowserController.isGlobalAddress(address)
                }
            ) {
                throw UnknownHostException(
                    "Refusing $hostname: it resolves to a " +
                        "private/local address.",
                )
            }
            return addresses
            }
        }

    internal fun fetchGuardError(uri: URI, tool: String): String? = when {
        !uri.scheme.equals("https", ignoreCase = true) ->
            "$tool only fetches https URLs (got ${uri.scheme ?: "no scheme"})."
        uri.rawUserInfo != null ->
            "$tool refuses URLs with embedded credentials."
        uri.host == null -> "$tool URL has no host."
        BrowserController.isPrivateHost(uri.host) ->
            "$tool refuses private/local addresses: ${uri.host.lowercase()}"
        else -> null
    }

    // ----------------------------------------------------------- delegate

    /**
     * Live delegate batches, so the UI (working panel / activity
     * feed) can stop one slice or a whole batch without owning
     * the engine instance. Registered for the duration of each
     * delegateHandler call only.
     */
    private val activeEngines: MutableSet<SubagentEngine> =
        ConcurrentHashMap.newKeySet()

    /**
     * Stop one running/queued slice; false if none matches.
     * Qualified ids (`"<batchId>/<sliceId>"`) route only to their
     * batch. A bare id routes only when exactly one live batch has
     * that slice — with two, stopping either could kill the wrong
     * chat's slice, so it refuses.
     */
    fun stopSlice(sliceId: String): Boolean {
        val engines = activeEngines.toList()
        if ('/' in sliceId) {
            return engines.any { it.hasStoppableSlice(sliceId) &&
                it.stopSlice(sliceId) }
        }
        val matches = engines.filter { it.hasStoppableSlice(sliceId) }
        return matches.singleOrNull()?.stopSlice(sliceId) ?: false
    }

    /**
     * Stop every running/queued slice in every live batch.
     * Delegates to [SubagentEngine.requestStopAll] (pass-5
     * integration): that also honours the pre-delegate window
     * (engine registered, states not yet published) and
     * merge-pending coders, which a states-snapshot loop missed.
     * Returns how many published slices were stopped. The working
     * panel's confirm dialog stops its exact counted snapshot ids
     * via [stopSlice] instead, so a batch started after the dialog
     * opened is never swept in; this is the unscoped variant.
     */
    fun stopAll(): Int =
        activeEngines.toList().sumOf { it.requestStopAll() }

    /** Live (non-terminal) slice count across every live batch. */
    fun stoppableCount(): Int =
        activeEngines.toList().sumOf { it.stoppableCount() }

    /** Staging runs of live batches: prune must never delete them. */
    private val activeStagingRuns: MutableSet<File> =
        ConcurrentHashMap.newKeySet()

    /** Kept-for-inspection runs: exempt from the per-session cap. */
    private val heldBackStagingRuns: MutableSet<File> =
        ConcurrentHashMap.newKeySet()

    // ------------------------------------------- distinct coder keys

    /**
     * Key routing captured by [router] so a delegate batch can build
     * per-coder routers. Null when the shared Router was built
     * elsewhere (tests/other paths): coders then share it, exactly
     * as before — fail-soft, never a delegate failure.
     */
    private class RegisteredKeyRouting(
        val appContext: Context,
        val store: KeyStore,
        val pool: KeyPool,
        val cache: KeyLookupCache,
        val recordingHttp: okhttp3.OkHttpClient,
        // Audit B5: shared with the main Router (see router()).
        val cooldowns: CooldownStore,
        val onCooldownsChanged:
            (Map<String, Map<String, Any>>) -> Unit,
    )

    @Volatile
    private var registeredKeyRouting: RegisteredKeyRouting? = null

    /**
     * Assign each coder slice a DISTINCT Gmail key group, in slice
     * order, from the usable Gemini groups in pool order (already
     * least-used, Gmail-interleaved). Pure for tests. Returns empty
     * when fewer than two coders or two groups exist — one coder
     * needs no pin, and pinning two coders to one group would only
     * pretend at distinctness. Extra coders beyond the group count
     * wrap around (they run in a later wave, so reuse is sequential,
     * not parallel sharing).
     */
    /**
     * Audit B4: slice time remaining for one round's Router
     * total — the budget minus elapsed, floored at zero so an
     * expired slice makes no further attempts. Pure for tests.
     */
    internal fun sliceRemainingMs(
        budgetMs: Long,
        startedAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Long = (budgetMs - (nowMs - startedAtMs)).coerceAtLeast(0L)

    internal fun assignCoderKeyGroups(
        coderSliceIds: List<String>,
        usableGroupsInOrder: List<String>,
    ): Map<String, String> {
        val groups = usableGroupsInOrder
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
            .distinct()
        if (coderSliceIds.size < 2 || groups.size < 2) return emptyMap()
        return coderSliceIds.mapIndexed { index, sliceId ->
            sliceId to groups[index % groups.size]
        }.toMap()
    }

    /**
     * Key source that offers [group]'s keys first, then every other
     * group — the site's pin semantics (assignDistinctKeys): the
     * assigned Gmail's key is tried first so parallel coders do not
     * share one key/RPM budget, and a 429/park still rotates to the
     * next key instead of starving the coder on a hard pin. Group
     * match is the entry's Gmail label; an unlabeled key is its own
     * group (its id), matching KeyPool's grouping.
     */
    internal class GroupFirstKeySource(
        private val delegate: KeySource,
        private val group: String,
    ) : KeySource {
        override fun keysFor(providerId: String): List<KeyEntry> {
            val entries = delegate.keysFor(providerId)
            if (entries.size < 2) return entries
            val (pinned, rest) = entries.partition { entry ->
                (entry.group?.trim()?.lowercase()
                    ?.takeIf { it.isNotBlank() } ?: entry.id) == group
            }
            return if (pinned.isEmpty()) entries else pinned + rest
        }

        override fun hasKeys(providerId: String): Boolean =
            delegate.hasKeys(providerId)
    }

    /**
     * Per-coder routers for one delegate batch: sliceId -> Router
     * pinned to a distinct Gmail group. Empty (shared router for
     * everyone) when key routing was never registered, the batch
     * has <2 coders, or the pool offers <2 usable Gemini groups.
     * Audit B5: per-coder Routers SHARE the main Router's
     * CooldownStore and persist hook — a park/disable/budget
     * earned by one coder (or the coordinator) is honoured by
     * every other coder and survives process death. KeyPool
     * remains the send-time authority (the shared recording
     * interceptor leases/refuses/records every own-key send), and
     * free/keyless lanes are unaffected — preferFree still decides
     * lane order inside each coder's router.
     */
    private fun coderRouters(
        request: DelegateRequest,
    ): Map<String, Router> {
        val routing = registeredKeyRouting ?: return emptyMap()
        val coderIds = request.slices
            .filter { it.role == AgentRole.CODER }
            .map { it.id }
        if (coderIds.size < 2) return emptyMap()
        val groups = runCatching {
            KeyPoolKeySource(routing.store, routing.pool, routing.cache)
                .keysFor(Providers.GEMINI.id)
                .map { entry ->
                    entry.group?.trim()?.lowercase()
                        ?.takeIf { it.isNotBlank() } ?: entry.id
                }
        }.getOrDefault(emptyList())
        val assignments = assignCoderKeyGroups(coderIds, groups)
        if (assignments.isEmpty()) return emptyMap()
        return assignments.mapValues { (_, group) ->
            Router(
                keySource = GroupFirstKeySource(
                    KeyPoolKeySource(
                        routing.store, routing.pool, routing.cache,
                    ),
                    group,
                ),
                // Audit B5: shared cooldowns + persistence.
                cooldowns = routing.cooldowns,
                clientFor = { provider ->
                    siteFreeAwareClient(
                        routing.appContext, provider, routing.recordingHttp,
                    )
                },
                onCooldownsChanged = routing.onCooldownsChanged,
                // S10: coders record into the same usage store.
                usageRecorder = UsageStore(routing.appContext),
                siteFreeSignedIn = {
                    siteFreeSignedIn(routing.appContext)
                },
            )
        }
    }

    /** Log one delegate event (ids/roles/files only, no secrets). */
    private fun logDelegateEvent(event: DelegateEvent) {
        // runCatching: android.util.Log is a stub in JVM unit tests.
        runCatching {
            android.util.Log.i("DelegateSlices", event.toLogLine())
        }
    }

    fun delegateHandler(
        context: Context,
        router: Router,
        sessionId: String,
        preferFree: Boolean,
        allowKeyless: Boolean = true,
    ): DelegateToolHandler = DelegateToolHandler { args ->
        val request = parseDelegateRequest(args)
        // Engine validation BEFORE prune/staging creation (audit
        // L3): an invalid request must not pay for, or leave behind,
        // a staging directory.
        val validation = validateDelegateRequest(request)
        if (validation.errors.isNotEmpty()) {
            // Throw, never return the rejection as a normal
            // result: nothing ran, so the engine must bookkeep
            // this call FAILED (status, failure streak, loop
            // signature, auto-verify arming), not SUCCEEDED.
            // The coordinator still gets the full actionable
            // rejection text as the tool error.
            throw IllegalArgumentException(
                DelegateResult(
                    slices = emptyList(),
                    validationErrors = validation.errors,
                ).toCoordinatorText(),
            )
        }
        val project = ProjectFiles.forProject(context, sessionId)
        // Base hashes for the merge hold-back check, captured before
        // any slice runs: if the workspace file changes underneath a
        // coder slice, its staged copy is held back, never overwritten.
        // Hashing on IO (audit L5): large assigned files must not
        // stall the delegate caller's thread before slices start.
        val baseHashes = withContext(Dispatchers.IO) {
            val hashes = HashMap<String, String?>()
            for (slice in request.slices) {
                if (!slice.role.writesAllowed) continue
                for (file in slice.files) {
                    currentCoroutineContext().ensureActive()
                    val canonical = canonicalisePath(file) ?: continue
                    if (canonical !in hashes) {
                        // Never runCatching here: it would swallow
                        // cancellation and keep hashing after stop.
                        hashes[canonical] = try {
                            hashFile(project.resolve(canonical))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            null
                        }
                    }
                }
            }
            hashes
        }
        // Collision-free stem (a/b vs a_b must not share staging).
        val safeSession =
            ChatWorkspaceStore.stemFor(sessionId.ifBlank { "default" })
        val stagingRoot = File(
            context.filesDir,
            "staging/$safeSession/${UUID.randomUUID()}",
        )
        // Register BEFORE mkdirs/prune: a parallel delegate's prune
        // must never see this run unregistered and cap-delete it.
        // Everything from here is inside the try below: a failure
        // in coderRouters/engine construction used to leak the
        // active-staging registration forever (prune then exempted
        // that run for the life of the process).
        var registeredEngine: SubagentEngine? = null
        var delegateStarted = false
        activeStagingRuns.add(stagingRoot)
        try {
        // Batch identity stamped on every slice state. No '/':
        // qualified ids split on the first slash.
        val batchId = "$safeSession-${stagingRoot.name}"
        // Register the ENGINE before prune too (pass-5 integration):
        // stop-all/stop-slice during the prune+mkdirs window must
        // reach this batch (requestStopAll honours pre-delegate),
        // not find no engine and silently do nothing.
        // Distinct Gmail key group per parallel coder (site
        // assignDistinctKeys parity); empty = shared router.
        val perCoderRouters = coderRouters(request)
        if (perCoderRouters.isNotEmpty()) {
            // Log the pin by slice only — never the Gmail label.
            perCoderRouters.keys.forEach { sliceId ->
                logDelegateEvent(
                    DelegateEvent(
                        kind = DelegateEventKind.SLICE_STARTED,
                        sliceId = sliceId,
                        role = AgentRole.CODER,
                        detail = "key_group=pinned-distinct",
                    ),
                )
            }
        }
        val engine = SubagentEngine(
            runner = SliceRunner { sliceContext ->
                runSlice(
                    sliceContext,
                    perCoderRouters[sliceContext.slice.id] ?: router,
                    project, preferFree, allowKeyless, context,
                )
            },
            merger = sliceMerger(project, stagingRoot, baseHashes),
            stagingRoot = stagingRoot,
            batchId = batchId,
            sessionId = sessionId,
            onEvent = { event -> logDelegateEvent(event) },
        )
        registeredEngine = engine
        activeEngines.add(engine)
        try {
            // Failed delegates keep staging for inspection; without a
            // TTL those full file copies accumulate forever. Prune old
            // batches (any session) before starting a new one.
            // Registry hygiene (audit L3): drop held-back entries whose
            // directory the age-TTL prune already deleted, instead of
            // canonicalising an ever-longer set on every delegate.
            heldBackStagingRuns.removeIf { !it.exists() }
            withContext(Dispatchers.IO) {
                // Age + per-session run cap, symlink-safe; live and
                // held-back runs are exempt.
                StagingCleanup.prune(
                    File(context.filesDir, "staging"),
                    activeRunDirs = activeStagingRuns.toSet(),
                    heldBackRunDirs = heldBackStagingRuns.toSet(),
                )
            }
            // Prune may have just deleted held-back runs the
            // pre-prune sweep still saw: drop those registry
            // entries now instead of leaking them to the next
            // delegate (or forever, if none comes).
            heldBackStagingRuns.removeIf { !it.exists() }
            stagingRoot.mkdirs()
            if (!stagingRoot.isDirectory) {
                throw IOException(
                    "Could not create the delegate staging directory.",
                )
            }
            val batchKey = batchId
            delegateStarted = true
            val result = try {
                coroutineScope {
                    val collectJob = launch {
                        engine.states.collect {
                            publishSliceStates(context, sessionId, batchKey, it)
                        }
                    }
                    try {
                        engine.delegate(request)
                    } finally {
                        // Join, not just cancel: a collector still
                        // delivering after the terminal publish could
                        // overwrite it with a stale snapshot whose
                        // identity clearSliceStatesLater then never
                        // matches — leaking the batch in the feed.
                        withContext(NonCancellable) {
                            collectJob.cancelAndJoin()
                        }
                        val terminal = engine.states.value
                        // Flush: the terminal snapshot is the one a
                        // kill right after the batch must not lose.
                        val published = publishSliceStates(
                            context, sessionId, batchKey, terminal,
                            flush = true,
                        )
                        clearSliceStatesLater(sessionId, batchKey, published)
                    }
                }
            } catch (e: Throwable) {
                // Cancelled/failed delegate (audit L3): staging stays
                // for inspection. Mark held-back (registry + marker
                // file) BEFORE the active-remove in the finally below,
                // or a prune racing the gap can cap-delete files the
                // user was told are kept.
                heldBackStagingRuns.add(stagingRoot)
                StagingCleanup.markHeldBack(stagingRoot)
                throw e
            } finally {
                activeEngines.remove(engine)
            }
            val heldBack = result.slices.flatMap { it.filesHeldBack }
            if (result.allDone && heldBack.isEmpty()) {
                // Merged cleanly: staging has served its purpose.
                // If the delete fails, register it held-back so
                // prune's TTL owns it instead of leaking an
                // unregistered full copy of the staged files.
                val deleted = runCatching {
                    stagingRoot.deleteRecursively()
                }.getOrDefault(false)
                if (deleted && !stagingRoot.exists()) {
                    heldBackStagingRuns.remove(stagingRoot)
                } else {
                    heldBackStagingRuns.add(stagingRoot)
                    StagingCleanup.markHeldBack(stagingRoot)
                }
                result.toCoordinatorText()
            } else {
                // Kept for inspection: mark before the active-remove
                // in the outer finally, same race as the throw path.
                heldBackStagingRuns.add(stagingRoot)
                StagingCleanup.markHeldBack(stagingRoot)
                result.toCoordinatorText() +
                    "\nStaging kept for inspection/held-back files: ${stagingRoot.path}"
            }
        } finally {
            // Backstop for the prune/mkdirs failure paths, where the
            // inner finally around delegate() never ran.
            activeEngines.remove(engine)
        }
        } catch (e: Throwable) {
            if (!delegateStarted) {
                // Setup failed before any slice ran (coder routers,
                // engine construction, prune, mkdirs): nothing was
                // staged for inspection, so delete the (possibly
                // partial) run dir instead of leaking it until a
                // later prune happens to cap/age it out.
                heldBackStagingRuns.remove(stagingRoot)
                runCatching {
                    if (stagingRoot.exists()) {
                        stagingRoot.deleteRecursively()
                    }
                }
            }
            throw e
        } finally {
            registeredEngine?.let { activeEngines.remove(it) }
            activeStagingRuns.remove(stagingRoot)
        }
    }
    internal fun parseDelegateRequest(args: JsonValue.Obj): DelegateRequest {
        val goal = args.requireString("goal")
        require(goal.length <= MAX_GOAL_CHARS) {
            "delegate_slices goal is ${goal.length} chars (max $MAX_GOAL_CHARS)."
        }
        val sliceItems = args["slices"]?.asArray()?.items
            ?: throw IllegalArgumentException(
                "delegate_slices needs a slices array (2-6 slices).",
            )
        // Enforce the advertised bounds here, before any staging or
        // engine work (SubagentEngine re-validates as a backstop).
        require(sliceItems.size in MIN_SLICES..MAX_SLICES) {
            "delegate_slices needs $MIN_SLICES-$MAX_SLICES slices, " +
                "got ${sliceItems.size}."
        }
        val slices = sliceItems.map { item ->
            val obj = item.asObject()
                ?: throw IllegalArgumentException("Each slice must be an object.")
            val roleId = obj.optString("role")
            val role = AgentRole.fromId(roleId)
                ?: throw IllegalArgumentException(
                    "Unknown slice role \"$roleId\". Valid roles: " +
                        AgentRole.entries.joinToString(", ") { it.id } +
                        ".",
                )
            val prompt = obj.requireString("prompt")
            require(prompt.length <= MAX_SLICE_PROMPT_CHARS) {
                "slice prompt is ${prompt.length} chars " +
                    "(max $MAX_SLICE_PROMPT_CHARS)."
            }
            val files = obj.stringList("files")
                .distinctBy { it.lowercase() }
            require(files.size <= MAX_FILES_PER_SLICE) {
                "slice lists ${files.size} files (max $MAX_FILES_PER_SLICE)."
            }
            SliceSpec(
                id = obj.requireString("id"),
                role = role,
                title = obj.requireString("title"),
                files = files,
                dependsOn = obj.stringList("depends_on").distinct(),
                prompt = prompt,
                acceptance = obj.optString("acceptance").takeIf { it.isNotBlank() },
                timeoutMs = obj.optLong("timeout_ms", 0L)
                    .takeIf { it > 0 }
                    ?.coerceAtMost(MAX_TIMEOUT_MS),
            )
        }
        val duplicateIds = slices.groupBy { it.id.trim() }
            .filterValues { it.size > 1 }.keys
        require(duplicateIds.isEmpty()) {
            "delegate_slices slice ids must be unique; duplicated: " +
                duplicateIds.joinToString(", ")
        }
        return DelegateRequest(
            goal = goal,
            architecture = args.optString("architecture"),
            slices = slices,
        )
    }

    /**
     * Slice tool result as it may go on the wire to the slice
     * provider: secret-redacted ONCE here, at the caller, covering
     * success and error text alike — the same invariant the main
     * engine enforces before a result reaches its next provider
     * round (AgentEngine). Capping alone let a file/page/issue
     * containing a hardcoded key ride unredacted to whichever
     * (possibly free/trains-on-prompts) lane ran the slice.
     * Redaction scans [cap] + slack chars so a secret straddling
     * the cap is matched whole, then the result is capped again.
     * Pure; unit-tested.
     */
    internal fun sliceToolResultForWire(
        resultText: String,
        cap: Int,
    ): String = AgentToolPolicy.redactSecrets(
        resultText.take(cap + SLICE_RESULT_REDACT_SLACK_CHARS),
    ).take(cap)

    private const val SLICE_RESULT_REDACT_SLACK_CHARS = 512

    /**
     * One subagent loop on [router] — the shared Router, or a
     * per-coder Router pinned to a distinct Gmail key group (see
     * [coderRouters]); either way sends lease/record keys through
     * the same KeyPool recording interceptor. Tool surface is the
     * role allowlist only: coders write staging via write_file and
     * nothing else mutates; research/reviewer/tester/planner cannot
     * write at all. No delegate, no ask_question, no browser —
     * depth stays 1.
     */
    private suspend fun runSlice(
        context: SliceContext,
        router: Router,
        project: ProjectFiles,
        preferFree: Boolean,
        allowKeyless: Boolean = true,
        appContext: Context? = null,
    ): SliceOutcome {
        val staging = context.stagingDir?.let { ProjectFiles(it) }
        val tools = buildList {
            // Advertised name is search_files; the role allowlist calls
            // it grep. Offer it when grep is allowed, execute both.
            // fileTools also carries verify_build/run_check: the
            // allowlist filter advertises run_check to
            // tester/reviewer only, never verify_build or to
            // coder/research/planner slices.
            addAll(
                ToolDefs.fileTools().filter { tool ->
                    context.isToolAllowed(tool.name) ||
                        (tool.name == ToolDefs.SEARCH_FILES &&
                            context.isToolAllowed("grep"))
                },
            )
            // Research slices allowlist web_search + web_fetch
            // (AgentRoles.RESEARCH): advertise BOTH, or the slice
            // can only fetch URLs it already knows and grounded
            // search is unreachable from subagents. Dispatch
            // re-checks the allowlist in executeSliceTool.
            sliceWebToolNames { context.isToolAllowed(it) }
                .forEach { name ->
                    add(
                        if (name == ToolDefs.WEB_SEARCH) {
                            ToolDefs.webSearch()
                        } else {
                            ToolDefs.webFetch()
                        },
                    )
                }
            // Bundled skills: coder/research/reviewer slices load
            // the same playbooks the coordinator can (a coder slice
            // building UI needs frontend-design too). Read-only
            // APK content; dispatch below re-checks the allowlist.
            if (appContext != null &&
                context.isToolAllowed(ToolDefs.READ_SKILL)
            ) {
                addAll(ToolDefs.skillTools())
            }
            // Extra build tools, role-scoped (AgentRoles):
            // research analyze/read-multiple/plan, coder
            // multi_replace (staged assigned file) + plan,
            // reviewer/tester analyze/plan. Dispatch below
            // re-checks the allowlist and the file scope.
            addAll(
                ExtraBuildTools.toolDefs().filter { tool ->
                    context.isToolAllowed(tool.name)
                },
            )
        }
        val wire = mutableListOf(
            WireMessage.system(context.systemPrompt),
            WireMessage.user(context.slice.prompt),
        )
        val written = LinkedHashSet<String>()
        // Frontend-design gate for delegated coders (slice K):
        // delegate_slices bypassed the coordinator gate (its
        // args carry no single path), so each coder slice gates
        // its own staged writes until IT reads frontend-design.
        // No appContext = skills unavailable in this build, so
        // the gate cannot be satisfied and stays open.
        val frontendGate = FrontendDesignGate().apply {
            if (appContext == null) markSkillRead("frontend-design")
        }
        var tokensIn = 0
        var tokensOut = 0
        var trainsOnPrompts = false
        var roundsRun = 0
        var roundsWithUsage = 0
        var lastText = ""
        // Site routing: Hydrogen only for planning / coding /
        // review. Planner and reviewer are planning-chain work
        // (not cheap, not coding); research stays on the cheap
        // chain like search. A coder slice's first round is its
        // coding/plan step (Hydrogen); later execution rounds run
        // CHEAP via loopTaskClass (net H2), like the main loop.
        val task = when (context.role) {
            AgentRole.CODER -> TaskClass.CODING
            AgentRole.PLANNER, AgentRole.REVIEWER, AgentRole.TESTER ->
                TaskClass.PLANNING
            AgentRole.RESEARCH -> TaskClass.CHEAP
        }
        // Audit B4: the slice's one timeout budget (the engine's
        // deadline, mirrored here) bounds every round's Router
        // walk — previously each round got Router's 600 s coding
        // default and only engine cancellation stopped the key
        // walk, after reservations were already spent.
        val sliceBudgetMs = (context.slice.timeoutMs
            ?: context.role.timeoutMs).coerceIn(1L, MAX_TIMEOUT_MS)
        val sliceStartedAtMs = System.currentTimeMillis()
        for (round in 0 until context.role.maxRounds) {
            currentCoroutineContext().ensureActive()
            // The last round offers no tools, so it always produces a
            // summary instead of tool calls whose results would never
            // be sent back.
            val lastRound = round == context.role.maxRounds - 1
            compactWire(wire)
            roundsRun++
            val routed = try {
                router.chat(
                    task = Providers.loopTaskClass(task, round + 1),
                    messages = wire.toList(),
                    tools = if (lastRound) emptyList() else tools,
                    maxTokens = context.role.maxOutputTokens,
                    preferFree = preferFree,
                    allowKeyless = allowKeyless,
                    // Audit B4: total = slice time REMAINING at
                    // this round (recomputed per round, so later
                    // rounds/retries share the one slice deadline);
                    // idle keeps its explicit bound (net M2),
                    // capped by the same remainder.
                    totalDeadlineMs = sliceRemainingMs(
                        sliceBudgetMs, sliceStartedAtMs,
                    ),
                    idleDeadlineMs = minOf(
                        SLICE_IDLE_DEADLINE_MS,
                        sliceRemainingMs(
                            sliceBudgetMs, sliceStartedAtMs,
                        ).coerceAtLeast(1L),
                    ),
                    // Ledger the trains label at SEND time (agents
                    // M-1): if the slice is stopped/times out
                    // mid-call, the engine ledger already has it.
                    onAttempt = { _, _, attemptTrains ->
                        if (attemptTrains && !trainsOnPrompts) {
                            trainsOnPrompts = true
                            context.reportProgress(
                                detail = "Running…",
                                filesDone = written.size,
                                trainsOnPrompts = true,
                                tokensIn = tokensIn,
                                tokensOut = tokensOut,
                                roundsRun = roundsRun,
                                roundsWithUsage = roundsWithUsage,
                            )
                        }
                    },
                )
            } catch (e: NoProviderAvailableException) {
                trainsOnPrompts = trainsOnPrompts || e.trainsOnPrompts
                val status = e.lastError?.httpStatus
                if (status == 429 || (status != null && status >= 500)) {
                    // Carry spend + lane label so the retry is charged
                    // for this attempt and the turn stays labelled.
                    throw TransientSliceException(
                        "provider unavailable (HTTP $status)", e,
                        tokensIn = tokensIn,
                        tokensOut = tokensOut,
                        trainsOnPrompts = trainsOnPrompts,
                        roundsRun = roundsRun,
                        roundsWithUsage = roundsWithUsage,
                    )
                }
                // Non-retryable: wrap so spend/label/files survive.
                throw SliceFailureException(
                    e.message ?: "provider unavailable", e,
                    tokensIn = tokensIn,
                    tokensOut = tokensOut,
                    trainsOnPrompts = trainsOnPrompts,
                    filesWritten = written.toList(),
                    roundsRun = roundsRun,
                    roundsWithUsage = roundsWithUsage,
                )
            } catch (e: PartialStreamException) {
                // A trains lane emitted visible content then failed
                // mid-stream (net M1): its label must OR in, or the
                // slice outcome reports unlabelled private code.
                throw SliceFailureException(
                    e.message ?: e.javaClass.simpleName, e,
                    tokensIn = tokensIn,
                    tokensOut = tokensOut,
                    trainsOnPrompts = sliceTrainsOnPrompts(
                        e, trainsOnPrompts,
                    ),
                    filesWritten = written.toList(),
                    roundsRun = roundsRun,
                    roundsWithUsage = roundsWithUsage,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Bare rethrow discarded accumulated spend, the
                // trains label and written files (agents M-4).
                throw SliceFailureException(
                    e.message ?: e.javaClass.simpleName, e,
                    tokensIn = tokensIn,
                    tokensOut = tokensOut,
                    trainsOnPrompts = sliceTrainsOnPrompts(
                        e, trainsOnPrompts,
                    ),
                    filesWritten = written.toList(),
                    roundsRun = roundsRun,
                    roundsWithUsage = roundsWithUsage,
                )
            }
            // accountUsageRound (agents M-3): an empty/all-zero or
            // total-only usage object must not count as a
            // usage-reporting round while contributing 0 tokens.
            val accounting = accountUsageRound(
                routed.result.usage?.promptTokens,
                routed.result.usage?.completionTokens,
                routed.result.usage?.totalTokens,
            )
            if (accounting.hasUsage) roundsWithUsage++
            // Saturating (slice K): clamped per-round reports
            // summed in Int could still wrap negative.
            tokensIn = saturatingAddTokens(tokensIn, accounting.tokensIn)
            tokensOut = saturatingAddTokens(tokensOut, accounting.tokensOut)
            trainsOnPrompts = trainsOnPrompts || routed.trainsOnPrompts
            // Label + spend into the slice state now: if it is
            // stopped/times out in a later round, both are already
            // recorded instead of releasing the reservation
            // uncharged (agents M-3/M-4).
            context.reportProgress(
                detail = "Running…",
                filesDone = written.size,
                trainsOnPrompts = trainsOnPrompts,
                tokensIn = tokensIn,
                tokensOut = tokensOut,
                roundsRun = roundsRun,
                roundsWithUsage = roundsWithUsage,
            )
            lastText = routed.result.content
            if (routed.toolsDropped && !lastRound &&
                routed.result.toolCalls.isEmpty()
            ) {
                // Bare retry (net M7): slice did no tool work; the
                // summary must not read as completed work.
                lastText += "\n(tools were dropped by the lane; " +
                    "no tool work was done in this slice)"
            }
            if (routed.result.toolCalls.isEmpty()) {
                return SliceOutcome(
                    summary = lastText.ifBlank { "(slice returned no summary)" },
                    filesWritten = written.toList(),
                    tokensIn = tokensIn,
                    tokensOut = tokensOut,
                    trainsOnPrompts = trainsOnPrompts,
                    roundsRun = roundsRun,
                    roundsWithUsage = roundsWithUsage,
                )
            }
            if (lastRound) {
                // Tools were not offered on the last round, so any
                // tool calls here can never run: that is a round-cap
                // stop, not a completion, even with summary text.
                return SliceOutcome(
                    summary = lastText.ifBlank {
                        "(slice hit its ${context.role.maxRounds}-round " +
                            "cap without a summary)"
                    },
                    filesWritten = written.toList(),
                    tokensIn = tokensIn,
                    tokensOut = tokensOut,
                    stopReason = StopReason.MAX_ROUNDS,
                    trainsOnPrompts = trainsOnPrompts,
                    roundsRun = roundsRun,
                    roundsWithUsage = roundsWithUsage,
                )
            }
            // Normalize tool-call ids BEFORE echoing: some lanes send
            // blank or duplicate ids, and strict providers reject the
            // next round when an assistant tool_call id is blank,
            // repeated, or does not match its tool result. Seed with
            // ids already on the wire so ids stay unique across rounds;
            // the same normalized ids are used for the tool results.
            val seenCallIds = wire.flatMap { it.toolCalls }
                .map { it.id }
                .filter { it.isNotBlank() }
                .toMutableSet()
            // Cap per round like the main engine (16): truncate
            // BEFORE normalise/echo so an unbounded tool_calls
            // array is never echoed/persisted call-by-call. The
            // excess is named in a system note after the batch
            // (main-engine pattern); it was never echoed, so no
            // tool result is owed for it.
            val excessCalls = routed.result.toolCalls
                .drop(MAX_SLICE_TOOL_CALLS_PER_ROUND)
            val cappedCalls = routed.result.toolCalls
                .take(MAX_SLICE_TOOL_CALLS_PER_ROUND)
            val normalizedCalls = cappedCalls.mapIndexed { index, rawCall ->
                // Site aliases canonicalise before echo + dispatch,
                // exactly like the main engine.
                val call = rawCall.copy(
                    name = ExtraBuildTools.canonical(rawCall.name),
                )
                var id = call.id.ifBlank { "call-$index-${call.name}" }
                if (!seenCallIds.add(id)) {
                    var suffix = 2
                    while (!seenCallIds.add("$id-$suffix")) suffix++
                    id = "$id-$suffix"
                }
                if (id == call.id) call else call.copy(id = id)
            }
            wire.add(
                WireMessage.assistant(
                    routed.result.content.ifEmpty { null },
                    normalizedCalls,
                ),
            )
            for (call in normalizedCalls) {
                currentCoroutineContext().ensureActive()
                context.reportProgress(
                    detail = "Tool: ${call.name}",
                    currentTool = call.name,
                    filesDone = written.size,
                    trainsOnPrompts = trainsOnPrompts,
                    tokensIn = tokensIn,
                    tokensOut = tokensOut,
                    roundsRun = roundsRun,
                    roundsWithUsage = roundsWithUsage,
                )
                val resultText = try {
                    executeSliceTool(
                        context, call, project, staging, written,
                        appContext, preferFree, frontendGate,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    "ERROR: ${e.message ?: e.javaClass.simpleName}"
                }
                wire.add(
                    WireMessage.toolResult(
                        // Normalized above: non-blank, unique, and the
                        // exact id echoed in the assistant tool_calls.
                        call.id,
                        // Redacted once at this caller (success and
                        // ERROR text alike) before the slice
                        // provider sees it; skill playbooks whole
                        // (see AgentEngine.toolResultCap), other
                        // slice results keep the 16k cap.
                        sliceToolResultForWire(
                            resultText,
                            if (call.name == ToolDefs.READ_SKILL) {
                                33_000
                            } else {
                                SLICE_TOOL_RESULT_CHARS
                            },
                        ),
                    ),
                )
            }
            if (excessCalls.isNotEmpty()) {
                wire.add(
                    WireMessage.user(
                        "[System note: ${excessCalls.size} excess " +
                            "tool call(s) in your last reply were " +
                            "dropped (max " +
                            "$MAX_SLICE_TOOL_CALLS_PER_ROUND per " +
                            "reply) and not run. Re-issue any " +
                            "still needed.]",
                    ),
                )
            }
        }
        return SliceOutcome(
            summary = lastText.ifBlank {
                "(slice hit its ${context.role.maxRounds}-round cap without a summary)"
            },
            filesWritten = written.toList(),
            tokensIn = tokensIn,
            tokensOut = tokensOut,
            stopReason = StopReason.MAX_ROUNDS,
            trainsOnPrompts = trainsOnPrompts,
            roundsRun = roundsRun,
            roundsWithUsage = roundsWithUsage,
        )
    }

    /**
     * True when any existing component of [canonical] under [root]
     * is a symlink. The multi_replace seed copy must refuse these:
     * an innocent assigned name linked to `.env` would otherwise
     * copy secret bytes into staging under the innocent name,
     * where the staged edit/read path would then disclose them.
     */
    internal fun hasSymlinkComponent(
        root: File,
        canonical: String,
    ): Boolean {
        var current = root
        for (segment in canonical.split('/')) {
            if (segment.isEmpty() || segment == ".") continue
            current = File(current, segment)
            if (Files.isSymbolicLink(current.toPath())) return true
        }
        return false
    }

    /**
     * Staged writes for a slice run_check: (contents to overlay,
     * oversized paths to name as not checked). An oversized
     * staged file must be FORWARDED by path — dropping it here
     * checked the stale on-disk copy and reported PASS, and
     * BuildVerify's OVERLAY_NOT_CHECKED could never fire from
     * this tool. Contents are never read past the cap.
     */
    internal fun stagedCheckOverlay(
        staging: ProjectFiles?,
        written: Collection<String>,
    ): Pair<Map<String, String>, Set<String>> {
        if (staging == null) return emptyMap<String, String>() to emptySet()
        val overlay = LinkedHashMap<String, String>()
        val notChecked = LinkedHashSet<String>()
        for (path in written) {
            val file = File(staging.root, path)
            val canonical = runCatching {
                file.canonicalFile
            }.getOrNull() ?: continue
            if (!canonical.path.startsWith(
                    staging.root.path + File.separator,
                ) || !canonical.isFile
            ) {
                continue
            }
            if (canonical.length() > BuildVerify.MAX_READ_BYTES) {
                notChecked.add(path)
                continue
            }
            val text = runCatching {
                canonical.readBytes().toString(Charsets.UTF_8)
            }.getOrNull() ?: continue
            if ('\u0000' !in text) overlay[path] = text
        }
        return overlay to notChecked
    }

    /**
     * Seed the staged copy of an assigned file from the project
     * (raw bytes, capped) when this slice has not written it
     * yet, for staged edits/appends. Returns true when this
     * call planted the seed (a failed edit/append then removes
     * it, so no stale copy leaks into kept staging or merges).
     * Secret-seed refusal BEFORE any copy: seeding used raw
     * File IO that bypassed ProjectFiles' secret fence, so an
     * assigned `.env`/key file (or an innocent symlink to one)
     * was copied into staging and only then refused — leaving
     * secret bytes in the staging tree, readable via the
     * staged read path. Refuse the path outright instead.
     */
    private suspend fun seedStagedCopy(
        project: ProjectFiles,
        stage: ProjectFiles,
        canonical: String,
        toolName: String,
    ): Boolean {
        if (ProjectFiles.isSecretPath(canonical) ||
            ToolDefs.isSecretPath(canonical)
        ) {
            throw IllegalArgumentException(
                "Access to secret files (.env, key and " +
                    "credentials files) is not allowed: " +
                    canonical,
            )
        }
        var seededHere = false
        withContext(Dispatchers.IO) {
            if (!stage.exists(canonical)) {
                if (hasSymlinkComponent(project.root, canonical) ||
                    hasSymlinkComponent(stage.root, canonical)
                ) {
                    throw IllegalArgumentException(
                        "$toolName path \"$canonical\" " +
                            "goes through a symlink, which " +
                            "is not allowed for editing.",
                    )
                }
                val source = project.resolve(canonical)
                // Canonical target may be a secret file
                // behind an innocent name (symlink race /
                // case variant): refuse before reading it.
                if (ProjectFiles.isSecretPath(
                        project.relative(source),
                    )
                ) {
                    throw IllegalArgumentException(
                        "Access to secret files (.env, key " +
                            "and credentials files) is not " +
                            "allowed: $canonical",
                    )
                }
                if (!source.isFile) {
                    throw IllegalArgumentException(
                        "No such file: $canonical",
                    )
                }
                val cap = 2L * 1024L * 1024L
                if (source.length() > cap) {
                    throw IllegalArgumentException(
                        "$canonical is too large to edit " +
                            "in a slice; use write_file.",
                    )
                }
                val dest = stage.resolve(canonical)
                if (ProjectFiles.isSecretPath(
                        stage.relative(dest),
                    )
                ) {
                    throw IllegalArgumentException(
                        "Access to secret files (.env, key " +
                            "and credentials files) is not " +
                            "allowed: $canonical",
                    )
                }
                dest.parentFile?.mkdirs()
                // Re-check after mkdirs: a parent that
                // appeared as a symlink meanwhile must not
                // redirect the seed copy.
                if (hasSymlinkComponent(stage.root, canonical)) {
                    throw IllegalArgumentException(
                        "$toolName path \"$canonical\" " +
                            "goes through a symlink, which " +
                            "is not allowed for editing.",
                    )
                }
                try {
                    // Capped copy: the length check above
                    // races a growing file, so enforce the
                    // cap while copying, not just before.
                    source.inputStream().use { input ->
                        dest.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var copied = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                copied += read
                                if (copied > cap) {
                                    throw IllegalArgumentException(
                                        "$canonical is too " +
                                            "large to edit in " +
                                            "a slice; use " +
                                            "write_file.",
                                    )
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                } catch (e: Throwable) {
                    // No partial seed left behind: it would
                    // be treated as the staged copy by the
                    // next edit/append/read.
                    runCatching { dest.delete() }
                    throw e
                }
                seededHere = true
            }
        }
        return seededHere
    }

    // Internal (not private) so LoopFixTest can drive the staged
    // append/write paths directly without a full delegate batch.
    internal suspend fun executeSliceTool(
        context: SliceContext,
        call: WireToolCall,
        project: ProjectFiles,
        staging: ProjectFiles?,
        written: MutableSet<String>,
        appContext: Context? = null,
        preferFree: Boolean = false,
        frontendGate: FrontendDesignGate = FrontendDesignGate(),
    ): String {
        // Canonicalise site aliases BEFORE the role allowlist:
        // `multi_replace_file_content` is the coder's
        // multi_replace, `move` stays forbidden as move_file.
        @Suppress("NAME_SHADOWING")
        val call = call.copy(
            name = ExtraBuildTools.canonical(call.name),
        )
        val allowed = context.isToolAllowed(call.name) ||
            (call.name == ToolDefs.SEARCH_FILES && context.isToolAllowed("grep"))
        if (!allowed) {
            throw IllegalArgumentException(
                "Tool ${call.name} is not allowed for role ${context.role.id}.",
            )
        }
        val parsedArgs = Json.parseOrNull(call.argumentsJson)?.asObject()
            ?: throw IllegalArgumentException("Tool arguments were not a JSON object.")
        val args = com.farid.websitebuilder.skills.SkillTools
            .normalizeArgs(
                call.name,
                ExtraBuildTools.normalizeArgs(call.name, parsedArgs),
            )
        return when (call.name) {
            ToolDefs.READ_FILE -> {
                val path = args.requireString("path")
                // A coder re-reading its own file sees the staged copy.
                // Resolve the assigned spelling first: the model may
                // re-read with different case than it wrote, and an
                // exact-match test would silently serve the stale
                // workspace copy instead of the staged edit.
                val readable = context.allowedReadPath(path)
                val stagedPath = readable?.let { assigned ->
                    written.firstOrNull { it.equals(assigned, ignoreCase = true) }
                }
                if (staging != null && stagedPath != null) {
                    staging.read(
                        stagedPath,
                        offset = args.optInt("offset", 1),
                        limit = args.optInt(
                            "limit", ProjectFiles.DEFAULT_READ_LINES,
                        ),
                    )
                } else {
                    // Read scope (agents SliceContext): coder/reviewer
                    // only their assigned files, planner nothing,
                    // research any project path.
                    val readablePath = readable
                        ?: throw IllegalArgumentException(
                            "read_file path \"$path\" is outside this " +
                                "slice's read scope " +
                                "(${context.slice.files}).",
                        )
                    project.read(
                        readablePath,
                        offset = args.optInt("offset", 1),
                        limit = args.optInt(
                            "limit", ProjectFiles.DEFAULT_READ_LINES,
                        ),
                    )
                }
            }
            ToolDefs.LIST_FILES -> {
                val listPath = args.optString("path", ".").ifBlank { "." }
                if (context.role == AgentRole.RESEARCH) {
                    val entries = project.list(
                        path = listPath,
                        recursive = args.optBoolean("recursive", true),
                    )
                    if (entries.isEmpty()) {
                        "(empty project)"
                    } else {
                        entries.joinToString("\n") { entry ->
                            if (entry.isDirectory) {
                                entry.path + "/"
                            } else {
                                "${entry.path} (${entry.sizeBytes} B)"
                            }
                        }
                    }
                } else {
                    // Scoped roles never see sibling names: list only
                    // assigned files under the requested prefix, with
                    // sizes when they exist yet.
                    val prefix = canonicalisePath(listPath)
                    val visible = context.slice.files.filter { file ->
                        prefix == null ||
                            file.equals(prefix, ignoreCase = true) ||
                            file.startsWith("$prefix/", ignoreCase = true)
                    }
                    if (visible.isEmpty()) {
                        "(no assigned files under $listPath)"
                    } else {
                        visible.joinToString("\n") { file ->
                            val info = runCatching {
                                if (
                                    staging != null &&
                                    canonicalisePath(file) in written
                                ) {
                                    staging.list(file).firstOrNull()
                                } else {
                                    project.list(file).firstOrNull()
                                }
                            }.getOrNull()
                            if (info == null) {
                                "$file (not created yet)"
                            } else {
                                "$file (${info.sizeBytes} B)"
                            }
                        }
                    }
                }
            }
            ToolDefs.SEARCH_FILES, "grep" -> {
                val query = args.requireString("query")
                val searchPath =
                    args.optString("path", ".").ifBlank { "." }
                val isRegex = args.optBoolean("is_regex", false)
                val maxResults = args.optInt(
                    "max_results", ProjectFiles.DEFAULT_SEARCH_RESULTS,
                ).coerceAtLeast(1)
                val matches = if (context.role == AgentRole.RESEARCH) {
                    project.search(
                        query = query,
                        path = searchPath,
                        isRegex = isRegex,
                        maxResults = maxResults,
                    )
                } else {
                    // Search assigned files only, one by one, so the
                    // result cap can never fill with sibling matches
                    // and no sibling line ever leaks. A requested
                    // path narrows further; it never widens scope.
                    val prefix = canonicalisePath(searchPath)
                    val targets = context.slice.files.filter { file ->
                        context.isPathReadable(file) &&
                            (prefix == null ||
                                file.equals(prefix, ignoreCase = true) ||
                                file.startsWith(
                                    "$prefix/", ignoreCase = true,
                                ))
                    }
                    val found = mutableListOf<SearchMatch>()
                    for (target in targets) {
                        if (found.size >= maxResults) break
                        // Own staged writes are searchable too.
                        val source = if (
                            staging != null &&
                            canonicalisePath(target) in written
                        ) {
                            staging
                        } else {
                            project
                        }
                        found += runCatching {
                            source.search(
                                query = query,
                                path = target,
                                isRegex = isRegex,
                                maxResults = maxResults - found.size,
                            )
                        }.getOrDefault(emptyList())
                    }
                    found
                }
                if (matches.isEmpty()) {
                    "No matches."
                } else {
                    matches.joinToString("\n") {
                        "${it.path}:${it.line}: ${it.text}"
                    }
                }
            }
            ToolDefs.WRITE_FILE -> {
                val rawPath = args.requireString("path")
                val canonical = context.allowedWritePath(rawPath)
                    ?: throw IllegalArgumentException(
                        "write_file path \"$rawPath\" is outside this " +
                            "slice's assigned files ${context.slice.files}.",
                    )
                frontendGate.checkWrite(call.name, canonical)?.let {
                    throw IllegalArgumentException(it)
                }
                val content = args["content"]?.asStringOrNull()
                    ?: throw IllegalArgumentException(
                        "write_file needs string content.",
                    )
                val stage = staging ?: throw IllegalStateException(
                    "No staging area for this slice; cannot write.",
                )
                val unchanged = withContext(Dispatchers.IO) {
                    stage.contentHash(canonical) ==
                        AgentToolPolicy.hashText(content)
                }
                val info = withContext(Dispatchers.IO) {
                    stage.write(canonical, content)
                }
                val stats = withContext(Dispatchers.IO) {
                    stage.stats(canonical)
                }
                val statsText = if (stats == null) {
                    "${info.sizeBytes} bytes"
                } else {
                    "${stats.sizeBytes} bytes, " +
                        "${stats.lineCount} lines, sha256 " +
                        stats.sha256.take(12)
                }
                written.add(canonical)
                context.reportProgress(
                    detail = "Wrote: $canonical",
                    currentTool = call.name,
                    filesDone = written.size,
                )
                if (unchanged) {
                    "UNCHANGED: $canonical already contains " +
                        "exactly this content in staging " +
                        "($statsText); nothing was rewritten " +
                        "and no progress was made. Do not " +
                        "resend it — append the next chunk " +
                        "with append_file (expected_bytes=" +
                        "${info.sizeBytes}), edit a different " +
                        "part, or finish."
                } else {
                    "Wrote $canonical ($statsText) to staging; " +
                        "it merges into the project when the " +
                        "slice finishes. Next append_file " +
                        "chunk uses expected_bytes=" +
                        "${info.sizeBytes}."
                }
            }
            ToolDefs.APPEND_FILE -> {
                // Coder only, staged assigned file only, like
                // write_file. When this slice has not staged the
                // file yet but it exists in the project, seed
                // the staged copy first (same secret/symlink
                // guards as multi_replace) so expected_bytes
                // is checked against the real current size;
                // a brand-new file starts empty in staging.
                val rawPath = args.requireString("path")
                val canonical = context.allowedWritePath(rawPath)
                    ?: throw IllegalArgumentException(
                        "append_file path \"$rawPath\" is outside " +
                            "this slice's assigned files " +
                            "${context.slice.files}.",
                    )
                frontendGate.checkWrite(call.name, canonical)?.let {
                    throw IllegalArgumentException(it)
                }
                val content = args["content"]?.asStringOrNull()
                    ?: throw IllegalArgumentException(
                        "append_file needs string content.",
                    )
                val expectedBytes = args["expected_bytes"]
                    ?.asLongOrNull()
                    ?: throw IllegalArgumentException(
                        "append_file needs integer " +
                            "expected_bytes (the file's current " +
                            "size in bytes).",
                    )
                val stage = staging ?: throw IllegalStateException(
                    "No staging area for this slice; cannot append.",
                )
                var seededHere = false
                if (canonical !in written &&
                    withContext(Dispatchers.IO) {
                        !stage.exists(canonical) &&
                            project.exists(canonical)
                    }
                ) {
                    seededHere = seedStagedCopy(
                        project, stage, canonical, call.name,
                    )
                }
                val result = try {
                    withContext(Dispatchers.IO) {
                        stage.append(
                            canonical, content, expectedBytes,
                        )
                    }
                } catch (e: Throwable) {
                    // A failed append merges nothing; remove a
                    // seed planted by this call so a stale copy
                    // cannot leak into kept staging.
                    if (seededHere && canonical !in written) {
                        runCatching {
                            stage.resolve(canonical).delete()
                        }
                    }
                    throw e
                }
                val statsText =
                    "${result.stats.sizeBytes} bytes, " +
                        "${result.stats.lineCount} lines, " +
                        "sha256 " + result.stats.sha256.take(12)
                // Mark written whenever this call brought the
                // staged file into being — a growing chunk, an
                // empty chunk CREATING an empty assigned file,
                // or a seed planted here whose chunk then proved
                // already-applied (empty/duplicate). The merger
                // only merges written paths, so an unmarked
                // created/seeded file silently never merged.
                if (!result.alreadyApplied || result.created ||
                    seededHere
                ) {
                    written.add(canonical)
                }
                context.reportProgress(
                    detail = "Appended: $canonical",
                    currentTool = call.name,
                    filesDone = written.size,
                )
                if (result.created && result.appendedBytes == 0) {
                    "Created empty $canonical ($statsText) in " +
                        "staging; it merges into the project " +
                        "when the slice finishes. Next " +
                        "append_file chunk uses " +
                        "expected_bytes=${result.info.sizeBytes}."
                } else if (result.alreadyApplied) {
                    "UNCHANGED: this append_file chunk for " +
                        "$canonical was already applied " +
                        "(idempotent duplicate; $statsText) " +
                        "in staging; nothing was appended " +
                        "twice and no progress was made. " +
                        "Send the NEXT chunk with " +
                        "expected_bytes=${result.info.sizeBytes}" +
                        ", or finish."
                } else {
                    "Appended ${result.appendedBytes} bytes " +
                        "to $canonical ($statsText) in " +
                        "staging; it merges into the project " +
                        "when the slice finishes. Next " +
                        "append_file chunk uses " +
                        "expected_bytes=${result.info.sizeBytes}."
                }
            }
            ToolDefs.RUN_CHECK -> withContext(Dispatchers.IO) {
                // Tester/reviewer build check: read-only, findings
                // only (no file contents, secrets never read).
                // Project-wide by design — scaffold/import checks
                // need the whole merged project, while read_file
                // stays scoped to the slice's assigned files.
                // Staged-but-unmerged writes overlay the disk
                // copy when present.
                val roundArg = args["round"]
                val round = roundArg?.asIntOrNull() ?: 1
                if ((roundArg != null && roundArg.asIntOrNull() == null) ||
                    round !in 1..BuildVerify.MAX_REPAIR_ROUNDS
                ) {
                    throw IllegalArgumentException(
                        "run_check round must be between 1 and " +
                            "${BuildVerify.MAX_REPAIR_ROUNDS}.",
                    )
                }
                // Oversized staged paths are forwarded by name
                // so OVERLAY_NOT_CHECKED fires instead of a
                // stale on-disk PASS (stagedCheckOverlay).
                val (overlay, overlayNotChecked) =
                    stagedCheckOverlay(staging, written)
                AgentToolPolicy.redactSecrets(
                    BuildVerify.toolResult(
                        BuildVerify.verifyProject(
                            project,
                            PreviewConsoleLog.verifyEntries(
                                project.root.canonicalPath,
                            ),
                            overlayContents = overlay,
                            overlayNotCheckedPaths = overlayNotChecked,
                        ),
                        round = round,
                        toolName = ToolDefs.RUN_CHECK,
                    ),
                )
            }
            ExtraBuildTools.ANALYZE_PROJECT,
            ExtraBuildTools.READ_MULTIPLE_FILES,
            ExtraBuildTools.PLAN -> {
                // Research/reviewer/tester only (allowlist above):
                // analyze returns structure/package names, never
                // file contents or secrets; read_multiple is
                // research's wide read; plan writes nothing.
                AgentToolPolicy.redactSecrets(
                    ExtraBuildTools.execute(project, call.name, args),
                )
            }
            ExtraBuildTools.MULTI_REPLACE -> {
                // Coder only, staged assigned file only: seed the
                // staged copy from the project (raw bytes, capped)
                // when this slice has not written it yet, then let
                // ExtraBuildTools validate+apply against staging.
                // Merge/hold-back then works exactly like
                // write_file; a failed replace merges nothing
                // (written is only marked on success).
                val rawPath = args.requireString("path")
                val canonical = context.allowedWritePath(rawPath)
                    ?: throw IllegalArgumentException(
                        "multi_replace path \"$rawPath\" is outside " +
                            "this slice's assigned files " +
                            "${context.slice.files}.",
                    )
                frontendGate.checkWrite(call.name, canonical)?.let {
                    throw IllegalArgumentException(it)
                }
                val stage = staging ?: throw IllegalStateException(
                    "No staging area for this slice; cannot edit.",
                )
                val seededHere = seedStagedCopy(
                    project, stage, canonical, call.name,
                )
                val effectiveArgs = JsonValue.Obj(
                    LinkedHashMap(args.entries).apply {
                        put("path", JsonValue.Str(canonical))
                    },
                )
                val result = try {
                    ExtraBuildTools.execute(
                        stage, call.name, effectiveArgs,
                    )
                } catch (e: Throwable) {
                    // A failed replace merges nothing; also remove
                    // the seed this call planted, or a stale copy
                    // leaks into kept staging and the next edit
                    // silently seeds from it instead of the project.
                    if (seededHere &&
                        canonical !in written
                    ) {
                        runCatching {
                            stage.resolve(canonical).delete()
                        }
                    }
                    throw e
                }
                written.add(canonical)
                context.reportProgress(
                    detail = "Edited: $canonical",
                    currentTool = call.name,
                    filesDone = written.size,
                )
                val stats = withContext(Dispatchers.IO) {
                    stage.stats(canonical)
                }
                val statsText = if (stats != null) {
                    " File is now ${stats.sizeBytes} bytes, " +
                        "${stats.lineCount} lines, sha256 " +
                        stats.sha256.take(12) + "."
                } else {
                    ""
                }
                "$result$statsText (in staging; it merges " +
                    "into the project when the slice finishes.)"
            }
            ToolDefs.WEB_SEARCH, ToolDefs.WEB_FETCH ->
                webSearchHandler(appContext, preferFree).execute(call.name, args)
            in ToolDefs.SKILL_TOOLS -> {
                val ctx = appContext ?: throw IllegalArgumentException(
                    "Bundled skills are not available in this build.",
                )
                val result = com.farid.websitebuilder.skills
                    .SkillTools.execute(
                        SkillStore.fromContext(ctx), call.name, args,
                    )
                // Only a successful read satisfies the gate.
                if (call.name == ToolDefs.READ_SKILL) {
                    frontendGate.markSkillRead(args.optString("name"))
                }
                result
            }
            else -> throw IllegalArgumentException(
                "Tool ${call.name} is not available to subagents.",
            )
        }
    }

    /**
     * Sequential staging -> project merge with base-hash hold-back:
     * a file whose workspace copy changed since the delegate call
     * started (or appeared where none was) is held back and reported,
     * never silently overwritten. Writes go through [ProjectFiles]
     * (atomic, sandbox-checked); cancellation is honoured between
     * files, never mid-file.
     */
    // Internal for the same direct staging-merge tests.
    internal fun sliceMerger(
        project: ProjectFiles,
        stagingRoot: File,
        baseHashes: Map<String, String?>,
    ): SliceMerger = object : SliceMerger {
        override suspend fun merge(
            slice: SliceSpec,
            result: SliceResult,
        ): MergeOutcome = merge(slice, result) {}

        // Three-arg form (agents M-2): onApplied fires the moment
        // each file lands, so a merge cancelled between files
        // settles with the true applied/held-back split.
        override suspend fun merge(
            slice: SliceSpec,
            result: SliceResult,
            onApplied: (String) -> Unit,
        ): MergeOutcome {
        val applied = mutableListOf<String>()
        val heldBack = mutableListOf<String>()
        val sliceStaging = File(stagingRoot, slice.id).canonicalFile
        for (path in result.filesWritten) {
            currentCoroutineContext().ensureActive()
            val canonical = canonicalisePath(path)
            if (canonical == null) {
                heldBack.add(path)
                continue
            }
            val stagedFile = File(sliceStaging, canonical).canonicalFile
            if (!stagedFile.path.startsWith(sliceStaging.path + File.separator) ||
                !stagedFile.isFile
            ) {
                heldBack.add(canonical)
                continue
            }
            // Cancellation propagates (slice K): runCatching
            // swallowed it, so a stopped merge kept hashing and
            // writing. Only real read failures hold back.
            val currentHash = try {
                withContext(Dispatchers.IO) {
                    hashFile(project.resolve(canonical))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            val baseHash = baseHashes[canonical]
            // Unreadable staged file: hold it back, never throw out
            // of the merger and lose the other slices' merges.
            val stagedHash = try {
                withContext(Dispatchers.IO) { hashFile(stagedFile) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (stagedHash == null) {
                heldBack.add(canonical)
                continue
            }
            when {
                // Workspace moved under the slice: hold back unless
                // both sides converged on identical content.
                currentHash != baseHash && currentHash != stagedHash ->
                    heldBack.add(canonical)
                currentHash == stagedHash -> {
                    applied.add(canonical)
                    onApplied(canonical)
                }
                else -> {
                    // Staged coder output is text by construction
                    // (write_file carries a String); a read/write
                    // failure holds this file back instead of
                    // aborting the whole merge.
                    val merged = try {
                        // Capped staged read (slice K): staged
                        // writes are <=2MB by construction, but a
                        // grown/tampered staging file must not be
                        // read whole into memory at merge.
                        if (stagedFile.length() > MAX_HASH_FILE_BYTES) {
                            throw IOException(
                                "staged file too large to merge",
                            )
                        }
                        val content = withContext(Dispatchers.IO) {
                            stagedFile.readText(Charsets.UTF_8)
                        }
                        // Re-check the workspace hash immediately
                        // before writing (audit L5): narrows the
                        // TOCTOU window in which a concurrent turn's
                        // edit would be silently overwritten. The
                        // ProjectFiles lock is not exposed, so this
                        // cannot fully close it.
                        val recheckHash = try {
                            withContext(Dispatchers.IO) {
                                hashFile(project.resolve(canonical))
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            null
                        }
                        if (recheckHash != currentHash &&
                            recheckHash != stagedHash
                        ) {
                            false
                        } else {
                            withContext(Dispatchers.IO) {
                                project.write(canonical, content)
                            }
                            true
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        false
                    }
                    if (merged) {
                        applied.add(canonical)
                        onApplied(canonical)
                    } else heldBack.add(canonical)
                }
            }
        }
        return MergeOutcome(applied = applied, heldBack = heldBack)
        }
    }

    /**
     * Bounds slice wire growth: oldest tool results are stubbed once
     * the transcript passes the cap, then oldest tool-call arguments
     * (content alone undercounted write_file bodies). System/user/
     * assistant text and the newest message stay intact.
     */
    internal fun compactWire(
        wire: MutableList<WireMessage>,
        maxChars: Int = SLICE_WIRE_MAX_CHARS,
    ) {
        fun messageChars(message: WireMessage): Int =
            (message.content?.length ?: 0) +
                message.toolCalls.sumOf {
                    it.id.length + it.name.length + it.argumentsJson.length
                }
        var total = wire.sumOf(::messageChars)
        if (total <= maxChars) return
        // Oldest tool results first: they are the bulkiest and the
        // least needed once later rounds have summarised them.
        for (i in wire.indices) {
            if (total <= maxChars) break
            val message = wire[i]
            val content = message.content ?: continue
            if (message.role != "tool" || content.length <= 200) continue
            val stub = content.take(200) + "\n[older tool result trimmed]"
            total -= content.length - stub.length
            wire[i] = message.copy(content = stub)
        }
        // Still over: stub oldest assistant tool-call arguments
        // (write_file bodies) to a valid empty JSON object. The
        // newest message is never touched, so the current round's
        // calls/results stay verbatim.
        for (i in 0 until wire.size - 1) {
            if (total <= maxChars) break
            val message = wire[i]
            if (message.toolCalls.none { it.argumentsJson.length > 2 }) continue
            val stubbed = message.copy(
                toolCalls = message.toolCalls.map { call ->
                    if (call.argumentsJson.length > 2) {
                        call.copy(argumentsJson = "{}")
                    } else {
                        call
                    }
                },
            )
            total -= messageChars(message) - messageChars(stubbed)
            wire[i] = stubbed
        }
    }

    // -------------------------------------------------------------- helpers

    private fun JsonValue.Obj.requireString(key: String): String =
        this[key]?.asStringOrNull()?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing required string argument: $key")

    private fun JsonValue.Obj.stringList(key: String): List<String> =
        (this[key]?.asArray()?.items ?: emptyList())
            .mapNotNull { it.asStringOrNull() }
            .filter { it.isNotBlank() }

    /**
     * Hash cap (slice K): assigned workspace files can be huge
     * (imports), and hashing one whole stalled delegate/merge
     * with no cancellation point. Staged writes are <=2MB, so
     * 4MB covers every legitimate merge comparison.
     */
    internal const val MAX_HASH_FILE_BYTES = 4L * 1024L * 1024L

    /**
     * SHA-256 hex of [file], or null when absent/not a regular
     * file. Over [maxBytes] returns an oversize marker carrying
     * length+mtime instead of a hash: it never equals null
     * (absent) or a staged hash, equals itself only while the
     * file is unchanged, so hold-back still fires on change.
     * Cancellation is checked per chunk and propagates.
     */
    internal suspend fun hashFile(
        file: File,
        maxBytes: Long = MAX_HASH_FILE_BYTES,
    ): String? {
        if (!file.isFile) return null
        if (file.length() > maxBytes) {
            return "oversize:" + file.length() + ":" +
                file.lastModified()
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                // Grew past the cap mid-hash: same marker, never
                // a partial hash that could compare equal.
                if (total > maxBytes) {
                    return "oversize:" + file.length() + ":" +
                        file.lastModified()
                }
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private val INVALID_KEY_MARKERS = listOf(
        "api_key_invalid", "api key not valid", "invalid api key",
        "api key invalid",
        // Gemini expired-key 400s (audit L7): never disabled before,
        // so the dead key was retried and lease-counted every turn.
        "api key expired", "api_key_expired", "key expired",
        "expired api key",
    )

    /**
     * Remove [secret] from provider error text before it is recorded
     * (audit L9): exact echo, URL-encoded echo, and JSON-escaped
     * echo (\/, \", \\). Split echoes cannot be caught this way.
     */
    internal fun scrubSecret(text: String, secret: String): String {
        if (secret.isEmpty()) return text
        var out = text.replace(secret, "***")
        val urlEncoded = runCatching {
            URLEncoder.encode(secret, "UTF-8")
        }.getOrNull()
        if (!urlEncoded.isNullOrEmpty() && urlEncoded != secret) {
            out = out.replace(urlEncoded, "***")
        }
        val jsonEscaped = secret
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("/", "\\/")
        if (jsonEscaped != secret) out = out.replace(jsonEscaped, "***")
        return out
    }

    /**
     * Pure failure classification for the recording interceptor
     * (audit L7/M7): the HTTP code to record against the key, or
     * null to record nothing. 401/403/429/5xx are key/lane faults;
     * a 400 whose body names an invalid/expired key records as 401;
     * every other status (400/404 request/model faults, 402, 408,
     * 422, 3xx, ...) is not the key's fault and parks nothing.
     */
    /**
     * Trains label for a failed slice round (net M1): accumulated
     * rounds OR this round's exception label, whichever lane ran.
     */
    internal fun sliceTrainsOnPrompts(
        e: Exception,
        accumulated: Boolean,
    ): Boolean = accumulated ||
        (e as? PartialStreamException)?.trainsOnPrompts == true ||
        (e as? NoProviderAvailableException)?.trainsOnPrompts == true

    internal fun classifyKeyFailure(code: Int, errorText: String?): Int? =
        when {
            code == 400 && errorText != null &&
                INVALID_KEY_MARKERS.any {
                    errorText.contains(it, ignoreCase = true)
                } -> 401
            code == 401 || code == 403 || code == 429 || code >= 500 -> code
            else -> null
        }

    /**
     * Grounding variant: same classification minus 403/5xx. A
     * grounding 403 usually means Search grounding (or the API)
     * is not enabled for that key's project and a 5xx is a
     * Google-side fault — neither proves the key is bad for
     * chat, so parking it would knock a working chat key out of
     * the pool. True key faults (401, 429, 400 invalid-key)
     * still park exactly like chat.
     */
    internal fun classifyGroundingKeyFailure(
        code: Int,
        errorText: String?,
    ): Int? = classifyKeyFailure(code, errorText)
        ?.takeUnless { it == 403 || it >= 500 }

    /**
     * Per-attempt grounding timeout: the attempt cap, or what is
     * left of the total budget when that is smaller; <= 0 means
     * the budget is exhausted and no attempt may start.
     */
    internal fun groundingAttemptTimeoutMs(remainingMs: Long): Long =
        minOf(GROUNDING_ATTEMPT_MS, remainingMs)
    private const val PEEK_BYTES = 16_384L
    private const val ERROR_TEXT_CHARS = 2048
    private const val FETCH_MAX_BYTES = 512 * 1024
    private const val FETCH_DEADLINE_MS = 30_000L
    private const val MAX_SEARCH_QUERY_CHARS = 500
    private const val GEMINI_INTERACTIONS_URL =
        "https://generativelanguage.googleapis.com/v1beta/interactions"
    // Grounding time budget (see groundedWebSearch): 45 s total
    // across all attempts + the free fallback's 30 s fetch stays
    // inside the engine's 90 s web_search tool timeout, with
    // headroom for parsing/formatting. 20 s caps one slow
    // key/model so another attempt can still run.
    internal const val GROUNDING_BUDGET_MS = 45_000L
    internal const val GROUNDING_ATTEMPT_MS = 20_000L
    private const val MAX_GROUNDING_KEYS = 3
    private const val MAX_GROUNDING_ATTEMPTS = 4
    private const val GROUNDED_TEXT_CHARS = 8_000
    private val GROUNDING_JSON_MEDIA =
        "application/json; charset=utf-8".toMediaType()
    private const val FETCH_TEXT_CHARS = 12_000
    // Jina AI reader fallback (web_fetch only). Shorter deadline than
    // the direct fetch so direct-timeout + reader (+ one keyless
    // retry after a rejected optional key) stays inside the engine's
    // 90 s web-tool budget.
    private const val JINA_READER_HOST = "r.jina.ai"
    private const val JINA_READER_DEADLINE_MS = 20_000L
    // HTML that strips to less than this is a JS shell, not a page;
    // only then does a successful direct fetch still try the reader.
    // Non-HTML bodies (JSON/text) never do — short is legitimate there.
    private const val JINA_FALLBACK_MIN_TEXT_CHARS = 40
    // Matches the web_fetch schema's url maxLength (ToolDefs).
    private const val MAX_FETCH_URL_CHARS = 2_048
    private const val SLICE_TOOL_RESULT_CHARS = 16_000
    // Same per-round cap as the main engine's default
    // (AgentEngineConfig.maxToolCallsPerRound).
    internal const val MAX_SLICE_TOOL_CALLS_PER_ROUND = 16
    private const val SLICE_STATE_LINGER_MS = 60_000L
    private const val SLICE_PERSIST_DEBOUNCE_MS = 500L
    private const val SLICE_IDLE_DEADLINE_MS = 180_000L
    private const val SLICE_WIRE_MAX_CHARS = 160_000
}

/**
 * Coalescing snapshot writer (audit M3 / net M2): the latest
 * snapshot wins, and a snapshot arriving WHILE a write is in
 * flight is written by the same job's next loop iteration — the
 * previous shape stored it in `cooldownLatest` with no job left
 * to write it, losing exactly the final park/re-enable. The
 * final empty-check and clearing the job handle happen under the
 * same lock [schedule] takes, so no arrival can slip between
 * them. Generic/write-injected so it is unit-testable.
 */
internal class CooldownPersistDebouncer(
    private val scope: CoroutineScope,
    private val debounceMs: Long,
    private val write: (Map<String, Map<String, Any>>) -> Unit,
) {
    private val lock = Any()
    private var job: Job? = null
    private var latest: Map<String, Map<String, Any>>? = null

    fun schedule(snapshot: Map<String, Map<String, Any>>) {
        synchronized(lock) {
            latest = snapshot
            if (job?.isActive == true) return
            job = scope.launch {
                delay(debounceMs)
                while (true) {
                    val current = synchronized(lock) {
                        val taken = latest
                        latest = null
                        if (taken == null) job = null
                        taken
                    } ?: return@launch
                    runCatching { write(current) }
                }
            }
        }
    }
}

/**
 * HTML -> readable text: drop script/style/noscript/comments, tags to
 * space (block tags to newline), decode entities.
 *
 * Single-pass scanner, deliberately regex-free: the previous lazy-regex
 * version backtracked quadratically on pages with many unclosed
 * `<script>` tags — `"<script>".repeat(60000)` (inside the fetch cap)
 * did not finish in 120 s. This version is linear: each close-tag
 * search starts where the last one ended, and an unclosed
 * script/style/noscript drops the rest of the document (it is code,
 * not visible text) instead of rescanning.
 */
/**
 * Index of the '>' ending the tag that starts at/before [from], or
 * -1. A quote only opens a quoted attribute value when it follows
 * '=' (allowing whitespace), per HTML attribute grammar: an
 * apostrophe inside an UNQUOTED value (`title=don't`) is literal
 * text, not a quote opener — treating it as one ran the scan to
 * EOF and dropped the rest of the page (audit M5, verified).
 */
internal fun htmlTagEnd(html: String, from: Int): Int {
    var k = from
    var quote: Char? = null
    var prevNonSpace: Char? = null
    while (k < html.length) {
        val c = html[k]
        when {
            quote != null -> if (c == quote) quote = null
            (c == '"' || c == '\'') && prevNonSpace == '=' -> quote = c
            c == '>' -> return k
        }
        if (!c.isWhitespace()) prevNonSpace = c
        k++
    }
    return -1
}

internal fun stripHtml(html: String): String {
    val out = StringBuilder(html.length)
    var i = 0
    val n = html.length
    while (i < n) {
        val lt = html.indexOf('<', i)
        if (lt < 0) {
            out.append(decodeEntities(html.substring(i)))
            break
        }
        if (lt > i) out.append(decodeEntities(html.substring(i, lt)))
        // Comment: <!-- ... -->
        if (html.startsWith("<!--", lt)) {
            val end = html.indexOf("-->", lt + 4)
            out.append(' ')
            i = if (end < 0) n else end + 3
            continue
        }
        // Tag name: optional '/', then a letter.
        var j = lt + 1
        val closing = j < n && html[j] == '/'
        if (closing) j++
        if (j >= n || !html[j].isLetter()) {
            // Not a tag ("a < b", "<3"): literal text.
            out.append('<')
            i = lt + 1
            continue
        }
        val nameStart = j
        while (j < n && (html[j].isLetterOrDigit() || html[j] == '-')) j++
        val name = html.substring(nameStart, j).lowercase()
        // End of the tag, honouring quoted attribute values.
        val k = htmlTagEnd(html, j)
        if (k < 0) {
            // Unterminated tag at EOF: drop the rest.
            break
        }
        val afterTag = k + 1
        when {
            !closing && name in RAW_TEXT_TAGS -> {
                out.append(' ')
                // Self-closing <script/> drops nothing after it (L3).
                val selfClosing = k > lt && html[k - 1] == '/'
                i = if (selfClosing) {
                    afterTag
                } else {
                    val closeAt = rawTextCloseAt(html, name, afterTag)
                    if (closeAt < 0) {
                        n // unclosed: the rest is code, not text
                    } else {
                        val closeEnd = html.indexOf('>', closeAt)
                        if (closeEnd < 0) n else closeEnd + 1
                    }
                }
            }
            name == "br" -> {
                out.append('\n')
                i = afterTag
            }
            closing && name in BLOCK_TAGS -> {
                out.append('\n')
                i = afterTag
            }
            else -> {
                out.append(' ')
                i = afterTag
            }
        }
    }
    // Collapse horizontal whitespace per line, drop empty lines.
    val lines = ArrayList<String>()
    for (line in out.toString().split('\n')) {
        val cleaned = StringBuilder(line.length)
        var lastWasSpace = true // also trims the left edge
        for (c in line) {
            if (c == ' ' || c == '\t' || c == '\u00A0' || c == '\r') {
                if (!lastWasSpace) cleaned.append(' ')
                lastWasSpace = true
            } else {
                cleaned.append(c)
                lastWasSpace = false
            }
        }
        val trimmed = cleaned.toString().trimEnd()
        if (trimmed.isNotEmpty()) lines.add(trimmed)
    }
    return lines.joinToString("\n")
}

/** Elements whose content is never visible page text (audit L3). */
private val RAW_TEXT_TAGS = setOf(
    "script", "style", "noscript", "title", "textarea",
)

/**
 * Index of the real `</name` close for a raw-text element: the name
 * must end at whitespace, '/' or '>' — `</scriptx>` does not close
 * a script (audit L3).
 */
internal fun rawTextCloseAt(html: String, name: String, from: Int): Int {
    var searchFrom = from
    while (true) {
        val at = indexOfIgnoreCase(html, "</$name", searchFrom)
        if (at < 0) return -1
        val after = at + 2 + name.length
        if (after >= html.length || html[after].isWhitespace() ||
            html[after] == '/' || html[after] == '>'
        ) {
            return at
        }
        searchFrom = at + 2
    }
}

private val BLOCK_TAGS = setOf(
    "p", "div", "li", "tr", "h1", "h2", "h3", "h4", "h5", "h6",
    "section", "article",
)

/** Case-insensitive [String.indexOf]; ASCII needle, linear scan. */
internal fun indexOfIgnoreCase(text: String, needle: String, from: Int): Int {
    val last = text.length - needle.length
    var i = maxOf(from, 0)
    while (i <= last) {
        var matched = true
        for (offset in needle.indices) {
            if (!text[i + offset].equals(needle[offset], ignoreCase = true)) {
                matched = false
                break
            }
        }
        if (matched) return i
        i++
    }
    return -1
}

private val NAMED_ENTITIES = mapOf(
    "nbsp" to " ",
    "lt" to "<",
    "gt" to ">",
    "quot" to "\"",
    "apos" to "'",
    "amp" to "&",
)

/**
 * Decodes HTML entities in one pass: the named set above plus decimal
 * (&#39;) and hex (&#x27;) numeric forms. Unknown/invalid entities
 * stay literal. Single pass means `&amp;lt;` decodes to `&lt;`, never
 * double-decodes to `<`.
 */
internal fun decodeEntities(text: String): String {
    if ('&' !in text) return text
    val out = StringBuilder(text.length)
    var i = 0
    val n = text.length
    while (i < n) {
        val amp = text.indexOf('&', i)
        if (amp < 0) {
            out.append(text, i, n)
            break
        }
        out.append(text, i, amp)
        // Entities are short (<=12 chars incl. '&' and ';'): scan
        // only that bounded window for the ';'. An unbounded
        // indexOf rescans the whole remainder per '&', which is
        // quadratic on '&'-dense pages with no ';' (audit M2).
        var semi = -1
        val windowEnd = minOf(n, amp + 13)
        for (j in amp + 1 until windowEnd) {
            if (text[j] == ';') {
                semi = j
                break
            }
        }
        if (semi < 0) {
            out.append('&')
            i = amp + 1
            continue
        }
        val body = text.substring(amp + 1, semi)
        val decoded: String? = when {
            body.startsWith("#x") || body.startsWith("#X") ->
                body.substring(2).toIntOrNull(16)?.let(::codePointToString)
            body.startsWith("#") ->
                body.substring(1).toIntOrNull()?.let(::codePointToString)
            else -> NAMED_ENTITIES[body.lowercase()]
        }
        if (decoded == null) {
            out.append('&')
            i = amp + 1
        } else {
            out.append(decoded)
            i = semi + 1
        }
    }
    return out.toString()
}

private fun codePointToString(code: Int): String? =
    if (code in 32..0x10FFFF && code !in 0xD800..0xDFFF) {
        String(Character.toChars(code))
    } else {
        " "
    }

/** One parsed web_search result. */
internal data class SearchResult(
    val title: String,
    val url: String,
    val snippet: String = "",
)

/**
 * Parses DuckDuckGo HTML-endpoint results (`result__a` title links,
 * `result__snippet` snippets; redirect hrefs unwrapped from the
 * `uddg` parameter). Linear anchor scan, no regex over the page.
 */
internal fun parseSearchResults(html: String, limit: Int): List<SearchResult> {
    if (limit <= 0) return emptyList()
    val results = ArrayList<SearchResult>()
    val seenUrls = HashSet<String>()
    var i = 0
    val n = html.length
    // Once the limit is reached, only a bounded tail is scanned for
    // the last result's snippet — never the whole page, and never
    // more results (snippet-less pages used to return every result
    // regardless of limit, audit M3).
    var snippetDeadline = Int.MAX_VALUE
    while (i < n) {
        val atLimit = results.size >= limit
        if (atLimit &&
            (results.lastOrNull()?.snippet?.isNotEmpty() != false ||
                i >= snippetDeadline)
        ) {
            break
        }
        val anchorAt = indexOfIgnoreCase(html, "<a", i)
        if (anchorAt < 0) break
        // Tag-name boundary (audit L2): <article>/<abbr> are not
        // anchors; parsing them as one jumped to the first </a> and
        // skipped real result links nested after it.
        val afterA = anchorAt + 2
        if (afterA < n && !html[afterA].isWhitespace() &&
            html[afterA] != '>' && html[afterA] != '/'
        ) {
            i = anchorAt + 2
            continue
        }
        if (atLimit && anchorAt >= snippetDeadline) break
        // Quote-aware: a '>' inside a quoted href must not truncate
        // the tag and drop the result (audit M6).
        val tagEnd = htmlTagEnd(html, anchorAt)
        if (tagEnd < 0) break
        val tag = html.substring(anchorAt, tagEnd)
        val closeAt = indexOfIgnoreCase(html, "</a>", tagEnd)
        if (closeAt < 0) break
        val inner = stripHtml(html.substring(tagEnd + 1, closeAt))
        i = closeAt + 4
        // Whole class tokens: substring matching let `result__abc`
        // pose as a result link (audit M6).
        val classTokens = htmlAttribute(tag, "class").orEmpty()
            .split(' ', '\t', '\n', '\r', '\u000C')
            .filter { it.isNotEmpty() }.toSet()
        when {
            "result__a" in classTokens || "result-link" in classTokens -> {
                // At limit, the next result link ends the snippet hunt:
                // a snippet for the previous result precedes it.
                if (atLimit) break
                val href = htmlAttribute(tag, "href")?.let(::decodeEntities)
                // A raw '>'/'<'/space inside a quoted href is not a
                // valid URI; percent-encode so the result survives
                // as a citable URL instead of being dropped (M6).
                val url = href?.let(::unwrapSearchRedirect)
                    ?.replace(">", "%3E")?.replace("<", "%3C")
                    ?.replace(" ", "%20")?.replace("\"", "%22")
                // https only, no credentials, no private hosts:
                // javascript:/credential-bearing/private URLs must
                // never reach the model as citable sources (M6).
                if (!url.isNullOrBlank() && inner.isNotBlank() &&
                    isSearchUrlAllowed(url) && seenUrls.add(url)
                ) {
                    results.add(SearchResult(title = inner, url = url))
                    if (results.size >= limit) {
                        snippetDeadline = i + SNIPPET_SCAN_CHARS
                    }
                }
            }
            "result__snippet" in classTokens -> {
                val last = results.lastOrNull()
                if (last != null && last.snippet.isEmpty() && inner.isNotBlank()) {
                    results[results.lastIndex] = last.copy(snippet = inner)
                }
            }
        }
    }
    return results
}

/** Tail scanned for the final result's snippet once at limit. */
private const val SNIPPET_SCAN_CHARS = 16_384

/**
 * Reads one attribute value from a tag's text; null when absent.
 * The name must stand alone (preceded by whitespace, followed by
 * whitespace or '=') and outside any quoted value, so searching for
 * `class`/`href` cannot match `data-class`, `data-href`, or the
 * word inside an earlier attribute's value (audit L4).
 */
internal fun htmlAttribute(tag: String, name: String): String? {
    var quote: Char? = null
    var prevNonSpace: Char? = null
    var i = 0
    while (i < tag.length) {
        val c = tag[i]
        if (quote != null) {
            if (c == quote) quote = null
            if (!c.isWhitespace()) prevNonSpace = c
            i++
            continue
        }
        // Only a quote after '=' opens a value; an apostrophe in an
        // unquoted value (title=don't) must not hide later attrs.
        if ((c == '"' || c == '\'') && prevNonSpace == '=') {
            quote = c
            prevNonSpace = c
            i++
            continue
        }
        if (!c.isWhitespace()) prevNonSpace = c
        val nameAt = i > 0 && tag[i - 1].isWhitespace() &&
            tag.regionMatches(i, name, 0, name.length, ignoreCase = true)
        if (!nameAt) {
            i++
            continue
        }
        var j = i + name.length
        if (j < tag.length && !tag[j].isWhitespace() && tag[j] != '=') {
            i++
            continue
        }
        while (j < tag.length && tag[j].isWhitespace()) j++
        if (j >= tag.length || tag[j] != '=') {
            i++
            continue
        }
        j++
        while (j < tag.length && tag[j].isWhitespace()) j++
        if (j >= tag.length) return null
        val valueQuote = tag[j]
        return if (valueQuote == '"' || valueQuote == '\'') {
            val end = tag.indexOf(valueQuote, j + 1)
            if (end < 0) null else tag.substring(j + 1, end)
        } else {
            var end = j
            while (end < tag.length && !tag[end].isWhitespace() &&
                tag[end] != '>'
            ) {
                end++
            }
            tag.substring(j, end)
        }
    }
    return null
}

/**
 * Pure search-result URL filter (audit M6): https, host present and
 * public, no embedded credentials, not DDG's own ad redirector.
 */
internal fun isSearchUrlAllowed(url: String): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    if (uri.rawUserInfo != null) return false
    val host = uri.host ?: return false
    if (BrowserController.isPrivateHost(host)) return false
    if (host.equals("duckduckgo.com", ignoreCase = true) &&
        uri.rawPath == "/y.js"
    ) {
        return false
    }
    return true
}

/** DDG hrefs wrap the target: //duckduckgo.com/l/?uddg=<encoded>&... */
private fun unwrapSearchRedirect(href: String): String {
    val trimmed = href.trim()
    val absolute = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
    // Only DDG's redirect shape unwraps (audit M6): a `uddg=` that
    // merely occurs inside some other site's URL is that site's own
    // parameter, not a wrapper.
    val uri = runCatching { URI(absolute) }.getOrNull()
    if (uri != null &&
        uri.host.equals("duckduckgo.com", ignoreCase = true) &&
        uri.rawPath == "/l/"
    ) {
        val encoded = uri.rawQuery.orEmpty().split('&')
            .firstOrNull { it.startsWith("uddg=") }
            ?.removePrefix("uddg=")
        val decoded = encoded?.let {
            runCatching {
                java.net.URLDecoder.decode(it, "UTF-8")
            }.getOrNull()
        }
        if (!decoded.isNullOrBlank()) return decoded
    }
    return absolute
}

/**
 * Retry-After in seconds: delta-seconds form, or the HTTP-date form
 * (RFC 1123) measured from [nowMs]. Null when unparseable/absent.
 */
internal fun parseRetryAfterSec(value: String?, nowMs: Long): Long? {
    val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    // Delta-seconds is digits only (RFC 9110): "+120" is not valid,
    // and an overflowing digit string saturates instead of reading
    // as unparseable/null (audit L7, verified).
    val digits = trimmed.removePrefix("-")
    if (digits.isNotEmpty() && digits.all { it in '0'..'9' }) {
        if (trimmed.startsWith("-")) return 0L
        val parsed = trimmed.toLongOrNull() ?: return MAX_RETRY_AFTER_SEC
        return parsed.coerceIn(0L, MAX_RETRY_AFTER_SEC)
    }
    val dateMs = runCatching {
        ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant().toEpochMilli()
    }.getOrNull() ?: return null
    return ((dateMs - nowMs) / 1000L)
        .coerceIn(0L, MAX_RETRY_AFTER_SEC)
}

/** Retry-After saturation cap: a week is already absurd for a park. */
private const val MAX_RETRY_AFTER_SEC = 7L * 24L * 60L * 60L

// ---------------------------------------------------------- search parity

/** Honest label for the own-key path; only used with real citations. */
internal const val GROUNDED_SEARCH_LABEL =
    "Google Search grounding via your own Gemini key"

/** Honest label for every non-grounding search path. */
internal const val FREE_SEARCH_LABEL =
    "free DuckDuckGo search — NOT Google Search grounding"

/**
 * Grounding gate: free-first ([preferFree], default ON) orders
 * chat/tool-loop lanes; it is NOT a reason to skip the dedicated
 * grounding call inside web_search. Only a missing own-key
 * context skips it here — a context with no usable own Gemini
 * key still falls back (labelled) inside groundedWebSearch.
 */
internal fun shouldAttemptGrounding(
    preferFree: Boolean,
    hasOwnKeyContext: Boolean,
): Boolean {
    // Deliberately independent of preferFree (regression pin:
    // SearchParityTest.freeFirstDoesNotBypassGrounding).
    return hasOwnKeyContext
}

/** Web tools advertised to a slice: exactly its allowlist. */
internal fun sliceWebToolNames(
    isAllowed: (String) -> Boolean,
): List<String> = listOf(ToolDefs.WEB_SEARCH, ToolDefs.WEB_FETCH)
    .filter(isAllowed)

/**
 * Models Google lists as supporting Grounding with Google Search
 * (ai.google.dev/gemini-api/docs/grounding, checked 2026-12-14),
 * cheapest first so a search does not burn coding-tier quota.
 * Deliberately absent: gemini-4-hydrogen and gemini-3.1-flash-lite
 * (not in Google's supported table) and every paid/pro id.
 */
internal val GROUNDING_MODELS = listOf(
    "gemini-3.5-flash-lite",
    "gemini-3.8-flash",
    "gemini-3.6-flash",
)

/** One parsed grounded reply: answer text plus citable sources. */
internal data class GroundedSearchResult(
    val text: String,
    val sources: List<SearchResult>,
    val queries: List<String>,
)

/**
 * Interactions API request for one grounded search. Minimal
 * documented shape only (model/input/tools); the prompt asks for a
 * concise sourced answer, the tool does the searching/citing.
 */
internal fun groundedSearchRequestJson(
    query: String,
    limit: Int,
    model: String,
): String = Json.stringify(
    mapOf(
        "model" to model,
        "input" to "Use Google Search to search the web for " +
            "this, then answer concisely with citations. " +
            "Use at most $limit sources. " +
            "Question/query: $query",
        "tools" to listOf(mapOf("type" to "google_search")),
    ),
)

/**
 * Parses a grounded reply, or null when it is not provably
 * grounded (no answer text, or no citable https source) — the
 * caller then falls back and labels the result free/not-grounding
 * instead of dressing an ungrounded answer up as grounded.
 *
 * Two shapes: Interactions API (`steps[]`: google_search_call
 * queries, model_output text with url_citation annotations) and
 * the older generateContent shape (`candidates[]` text parts +
 * groundingMetadata webSearchQueries/groundingChunks), so a
 * server-side shape change degrades to the free fallback, never
 * to a crash or a fake label. Source URLs pass the same
 * [isSearchUrlAllowed] gate as DuckDuckGo results (https, public
 * host, no credentials).
 */
internal fun parseGroundedSearchResponse(
    json: String,
    limit: Int,
): GroundedSearchResult? {
    if (limit <= 0) return null
    val root = Json.parseOrNull(json)?.asObject() ?: return null
    val texts = mutableListOf<String>()
    val queries = mutableListOf<String>()
    val sources = mutableListOf<SearchResult>()
    val seenUrls = HashSet<String>()

    // 1-based source number for inline [n] markers, or null when
    // the URL is unusable / the source cap is already full.
    // A duplicate URL reuses its first number.
    fun sourceIndex(title: String, url: String): Int? {
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty() || !isSearchUrlAllowed(cleanUrl)) {
            return null
        }
        val existing = sources.indexOfFirst { it.url == cleanUrl }
        if (existing >= 0) return existing + 1
        if (sources.size >= limit || !seenUrls.add(cleanUrl)) {
            return null
        }
        sources.add(
            SearchResult(
                title = title.trim().ifBlank { cleanUrl },
                url = cleanUrl,
            ),
        )
        return sources.size
    }

    // Interactions API shape.
    root["steps"]?.asArray()?.items?.forEach { step ->
        val obj = step.asObject() ?: return@forEach
        when (obj.optString("type")) {
            "google_search_call" -> {
                obj["arguments"]?.asObject()
                    ?.get("queries")?.asArray()?.items
                    ?.mapNotNull { it.asStringOrNull() }
                    ?.filter { it.isNotBlank() }
                    ?.let { queries.addAll(it) }
            }
            "model_output" -> {
                obj["content"]?.asArray()?.items?.forEach { block ->
                    val content = block.asObject() ?: return@forEach
                    if (content.optString("type") != "text") {
                        return@forEach
                    }
                    val blockText = content.optString("text")
                    // Inline citations: each url_citation carries
                    // start_index/end_index into THIS text block
                    // (official grounding response). Insert [n]
                    // at end_index so the calling model can cite
                    // the exact claim, not just a trailing list.
                    // Insert back-to-front so earlier offsets stay
                    // valid; out-of-range ranges keep the source
                    // in the list but get no marker.
                    val markers = mutableListOf<Pair<Int, Int>>()
                    content["annotations"]?.asArray()?.items
                        ?.forEach { annotation ->
                            val ann = annotation.asObject()
                                ?: return@forEach
                            if (ann.optString("type") !=
                                "url_citation"
                            ) {
                                return@forEach
                            }
                            val index = sourceIndex(
                                ann.optString("title"),
                                ann.optString("url"),
                            ) ?: return@forEach
                            val start = ann["start_index"]
                                ?.asIntOrNull()
                            val end = ann["end_index"]
                                ?.asIntOrNull()
                            if (start != null && end != null &&
                                start in 0..end &&
                                end <= blockText.length
                            ) {
                                markers.add(end to index)
                            }
                        }
                    if (blockText.isNotBlank()) {
                        val annotated = StringBuilder(blockText)
                        markers
                            .distinct()
                            // Same end: each insert pushes the
                            // previous marker right, so insert in
                            // reverse annotation order to read
                            // [2] [1] as annotated, not [1] [2].
                            .sortedWith(
                                compareByDescending<Pair<Int, Int>> {
                                    it.first
                                }.thenBy { it.second },
                            )
                            .forEach { (end, index) ->
                                annotated.insert(end, " [$index]")
                            }
                        texts.add(annotated.toString())
                    }
                }
            }
        }
    }

    // generateContent shape (groundingMetadata).
    root["candidates"]?.asArray()?.items?.firstOrNull()
        ?.asObject()?.let { candidate ->
            candidate["content"]?.asObject()
                ?.get("parts")?.asArray()?.items
                ?.forEach { part ->
                    part.asObject()?.optString("text")
                        ?.takeIf { it.isNotBlank() }
                        ?.let { texts.add(it) }
                }
            val metadata = candidate["groundingMetadata"]?.asObject()
            metadata?.get("webSearchQueries")?.asArray()?.items
                ?.mapNotNull { it.asStringOrNull() }
                ?.filter { it.isNotBlank() }
                ?.let { queries.addAll(it) }
            metadata?.get("groundingChunks")?.asArray()?.items
                ?.forEach { chunk ->
                    val web = chunk.asObject()?.get("web")?.asObject()
                        ?: return@forEach
                    sourceIndex(
                        web.optString("title"),
                        web.optString("uri"),
                    )
                }
        }

    val text = texts.joinToString("\n").trim()
    if (text.isEmpty() || sources.isEmpty()) return null
    return GroundedSearchResult(
        text = text,
        sources = sources,
        queries = queries.distinct().take(5),
    )
}
