package com.farid.websitebuilder.core

import android.content.Context
import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.DelegateRequest
import com.farid.websitebuilder.agents.MAX_FILES_PER_SLICE
import com.farid.websitebuilder.agents.MAX_SLICES
import com.farid.websitebuilder.agents.MAX_SLICE_PROMPT_CHARS
import com.farid.websitebuilder.agents.MAX_TIMEOUT_MS
import com.farid.websitebuilder.agents.MIN_SLICES
import com.farid.websitebuilder.agents.MergeOutcome
import com.farid.websitebuilder.agents.SliceContext
import com.farid.websitebuilder.agents.SliceMerger
import com.farid.websitebuilder.agents.SliceOutcome
import com.farid.websitebuilder.agents.SliceRunner
import com.farid.websitebuilder.agents.SliceSpec
import com.farid.websitebuilder.agents.SliceState
import com.farid.websitebuilder.agents.StagingCleanup
import com.farid.websitebuilder.agents.StopReason
import com.farid.websitebuilder.agents.SubagentEngine
import com.farid.websitebuilder.agents.TransientSliceException
import com.farid.websitebuilder.agents.canonicalisePath
import com.farid.websitebuilder.browser.BrowserController
import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.BrowserToolHandler
import com.farid.websitebuilder.chat.ChatWorkspaceStore
import com.farid.websitebuilder.chat.DelegateToolHandler
import com.farid.websitebuilder.chat.GoogleToolHandler
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.SearchMatch
import com.farid.websitebuilder.chat.QuestionHandler
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.chat.ToolConfirmationHandler
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.WebSearchHandler
import com.farid.websitebuilder.connectors.GitHubToolExecutor
import com.farid.websitebuilder.connectors.GoogleToolExecutor
import com.farid.websitebuilder.connectors.GoogleTools
import com.farid.websitebuilder.keys.KeyCodec
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyPoolRules
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStore
import com.farid.websitebuilder.keys.StoredKey
import com.farid.websitebuilder.net.Http
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.NoProviderAvailableException
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.Charset
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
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
import okhttp3.Interceptor
import okhttp3.Request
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
 *    (registered by MainActivity; the tab is hosted eagerly so the
 *    controller exists before the first turn);
 *  - delegate: `delegate_slices` -> [SubagentEngine] with a restricted
 *    per-role slice runner (staging writes for coders, base-hash
 *    hold-back merge) and live [sliceStates] for the ActivityFeed;
 *  - web: `web_fetch` is real (https, private hosts refused, HTML
 *    stripped); `web_search` queries DuckDuckGo's no-key HTML endpoint
 *    through the same guarded fetch path and returns parsed results
 *    (labelled, never invented);
 *  - github: `github_*` tools -> connectors/GitHubToolExecutor over the
 *    encrypted connector token (one-click device flow or PAT); offered
 *    only while connected, never to subagent slices;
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

    private val sliceStatesBySession =
        ConcurrentHashMap<String, List<SliceState>>()

    private fun publishSliceStates(sessionId: String, states: List<SliceState>) {
        sliceStatesBySession[sessionId] = states
        _sliceStates.value = sliceStatesBySession.values.flatten()
    }

    private fun clearSliceStatesLater(sessionId: String, batch: List<SliceState>) {
        CoroutineScope(Dispatchers.Default).launch {
            delay(SLICE_STATE_LINGER_MS)
            // Only clear if no newer batch for this session replaced it.
            if (sliceStatesBySession[sessionId] === batch) {
                sliceStatesBySession.remove(sessionId)
                _sliceStates.value = sliceStatesBySession.values.flatten()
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
     *    TTL-bounded: a key added moments later is picked up within
     *    [NEGATIVE_TTL_MS].
     *  - sibling ids per provider for the interceptor's
     *    exclude-everyone-else lease; invalidated on a lease
     *    mismatch or recorded failure.
     *  - keysFor/hasKeys snapshots for candidate building. A key
     *    parked/disabled inside the TTL can still be offered, but
     *    the interceptor's lease refusal stops it being sent
     *    uncounted, and a recorded failure invalidates the snapshot.
     *
     * The remaining decrypt-all passes live inside keys/
     * (`KeyPool.acquire`, `statuses`) and need a keys-side
     * ids-only/by-value API to remove; this cache removes core's
     * own extra passes.
     */
    internal class KeyLookupCache(
        private val nowMs: () -> Long = System::currentTimeMillis,
    ) {
        internal data class Identity(val id: String, val provider: KeyProvider)

        private val identities = ConcurrentHashMap<String, Identity>()
        private val negatives = ConcurrentHashMap<String, Long>()
        private val siblings =
            ConcurrentHashMap<KeyProvider, Pair<Set<String>, Long>>()
        private val snapshots =
            ConcurrentHashMap<KeyProvider, Pair<List<KeyEntry>, Long>>()
        private val hasKeysCache =
            ConcurrentHashMap<KeyProvider, Pair<Boolean, Long>>()

        fun identity(hash: String): Identity? = identities[hash]

        fun rememberIdentity(hash: String, identity: Identity) {
            if (identities.size >= MAX_IDENTITIES) identities.clear()
            identities[hash] = identity
            negatives.remove(hash)
        }

        fun forgetIdentity(hash: String) {
            identities.remove(hash)
        }

        fun isNegative(hash: String): Boolean {
            val expiry = negatives[hash] ?: return false
            if (nowMs() < expiry) return true
            negatives.remove(hash, expiry)
            return false
        }

        fun rememberNegative(hash: String) {
            if (negatives.size >= MAX_IDENTITIES) negatives.clear()
            negatives[hash] = nowMs() + NEGATIVE_TTL_MS
        }

        fun siblingIds(provider: KeyProvider): Set<String>? =
            siblings[provider]?.takeIf { nowMs() < it.second }?.first

        fun rememberSiblings(provider: KeyProvider, ids: Set<String>) {
            siblings[provider] = ids to nowMs() + SIBLING_TTL_MS
        }

        fun snapshot(provider: KeyProvider): List<KeyEntry>? =
            snapshots[provider]?.takeIf { nowMs() < it.second }?.first

        fun rememberSnapshot(provider: KeyProvider, entries: List<KeyEntry>) {
            snapshots[provider] = entries to nowMs() + SNAPSHOT_TTL_MS
        }

        fun hasKeys(provider: KeyProvider): Boolean? =
            hasKeysCache[provider]?.takeIf { nowMs() < it.second }?.first

        fun rememberHasKeys(provider: KeyProvider, value: Boolean) {
            hasKeysCache[provider] = value to nowMs() + SNAPSHOT_TTL_MS
        }

        /** Drop provider-scoped entries after a recorded failure. */
        fun invalidateProvider(provider: KeyProvider) {
            siblings.remove(provider)
            snapshots.remove(provider)
            hasKeysCache.remove(provider)
        }

        companion object {
            const val NEGATIVE_TTL_MS = 30_000L
            const val SIBLING_TTL_MS = 5_000L
            const val SNAPSHOT_TTL_MS = 2_000L
            const val MAX_IDENTITIES = 1_024
        }
    }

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
            cache.hasKeys(provider)?.let { return it }
            val result = runCatching {
                store.listMasked(provider).any { !it.disabled }
            }.getOrDefault(false)
            cache.rememberHasKeys(provider, result)
            return result
        }

        override fun keysFor(providerId: String): List<KeyEntry> {
            val provider = KeyProvider.fromId(providerId) ?: return emptyList()
            cache.snapshot(provider)?.let { return it }
            val now = System.currentTimeMillis()
            val statuses = pool.statuses(provider)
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
            // Gemini budget is per Gmail/project group.
            val groupUses: Map<String, Int> = if (provider == KeyProvider.GEMINI) {
                statuses.groupBy { it.key.group.ifBlank { it.key.id } }
                    .mapValues { (_, keys) -> keys.sumOf { it.usesToday } }
            } else {
                emptyMap()
            }
            val usable = statuses.filter { status ->
                status.isUsable(now) &&
                    (provider != KeyProvider.GEMINI ||
                        (groupUses[status.key.group.ifBlank { status.key.id }] ?: 0) <
                        KeyPoolRules.GEMINI_DAILY_BUDGET_PER_GROUP)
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
            val valuesById = store.allStored(provider)
                .associate { it.id to it.value }
            val entries = orderedIds.mapNotNull { id ->
                val status = byId[id] ?: return@mapNotNull null
                val secret = valuesById[id] ?: return@mapNotNull null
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
     * Resolves the Authorization secret to its stored row, or null
     * for a keyless-lane token. Order: negative cache, verified
     * identity cache, legacy fingerprint id, then the keys-side
     * by-value scan (detected provider first, then all).
     */
    internal fun resolveSentKey(
        store: KeyStore,
        cache: KeyLookupCache,
        secret: String,
    ): StoredKey? {
        val hash = secretHash(secret)
        if (cache.isNegative(hash)) return null
        cache.identity(hash)?.let { identity ->
            val row = store.stored(identity.id)
            if (row != null && row.value == secret) return row
            // Deleted / re-added / scoped away since caching.
            cache.forgetIdentity(hash)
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
            ?: store.storedByValue(secret))
        if (row != null) {
            cache.rememberIdentity(
                hash, KeyLookupCache.Identity(row.id, row.provider),
            )
            return row
        }
        cache.rememberNegative(hash)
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
     * selection and send) the call is refused with an IOException so
     * the Router re-picks another key/lane — it never proceeds
     * uncounted, which is how parallel slices overshot daily budgets.
     */
    fun recordingInterceptor(
        store: KeyStore,
        pool: KeyPool,
        cache: KeyLookupCache = KeyLookupCache(),
    ): Interceptor =
        Interceptor { chain ->
            val request = chain.request()
            val secret = request.header("Authorization")
                ?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotBlank() }
            val stored = secret?.let { resolveSentKey(store, cache, it) }
                ?: return@Interceptor chain.proceed(request)

            // Count the use now (acquire semantics, every sibling
            // excluded so exactly the sent key is leased). Refusal =
            // parked/over-budget since selection: fail the call so the
            // Router re-picks, instead of sending uncounted.
            val siblings = cache.siblingIds(stored.provider)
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
                throw IOException(
                    "API key is parked or over its daily budget; " +
                        "retrying with another key or lane.",
                )
            }

            val response = try {
                chain.proceed(request)
            } catch (e: IOException) {
                if (!chain.call().isCanceled()) {
                    pool.recordFailure(stored.id, httpCode = 0)
                    cache.invalidateProvider(stored.provider)
                }
                throw e
            }
            if (response.isSuccessful) {
                pool.recordSuccess(stored.id)
            } else {
                val retryAfterSec = parseRetryAfterSec(
                    response.header("Retry-After"),
                    System.currentTimeMillis(),
                )
                val errorText = runCatching {
                    response.peekBody(PEEK_BYTES).string()
                }.getOrNull()
                    ?.replace(stored.value, "***")
                    ?.take(ERROR_TEXT_CHARS)
                // 404 = dead model id, 400 = request fault: neither is
                // the key's fault, so do not park it (Router parks the
                // model/request itself). Exception: Gemini reports a
                // bad key as 400 API_KEY_INVALID — that is a 401.
                val code = response.code
                val invalidKey400 = code == 400 && errorText != null &&
                    INVALID_KEY_MARKERS.any {
                        errorText.contains(it, ignoreCase = true)
                    }
                when {
                    invalidKey400 -> {
                        pool.recordFailure(
                            stored.id, httpCode = 401, errorText = errorText,
                        )
                        cache.invalidateProvider(stored.provider)
                    }
                    code == 400 || code == 404 -> Unit
                    else -> {
                        pool.recordFailure(
                            stored.id,
                            httpCode = code,
                            retryAfterSec = retryAfterSec,
                            errorText = errorText,
                        )
                        cache.invalidateProvider(stored.provider)
                    }
                }
            }
            response
        }

    /** Router whose own-key calls lease/record through [KeyPool]. */
    fun router(store: KeyStore, pool: KeyPool): Router {
        // One cache shared by candidate building and the recording
        // interceptor, so a recorded failure invalidates the
        // candidate snapshot that offered the key.
        val cache = KeyLookupCache()
        val interceptor = recordingInterceptor(store, pool, cache)
        val recordingHttp = Http.streaming.newBuilder()
            .addInterceptor(interceptor)
            .build()
        return Router(
            keySource = KeyPoolKeySource(store, pool, cache),
            clientFor = { provider ->
                OpenAiCompatClient(provider, http = recordingHttp)
            },
        )
    }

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
        // Per-turn snapshot: no registered controller (browser tab
        // destroyed under a background turn, recreate window) means
        // browse_* is not advertised at all, instead of burning a
        // round on a guaranteed "open the Browser tab" error.
        browser = if (browserController != null) browserHandler() else null,
        delegate = delegateHandler(context, router, sessionId, config.preferFree, config.allowKeyless),
        questions = questionHandler(),
        webSearch = webSearchHandler(),
        config = config,
        // Per-chat checkpoint mirror (chat/ChatWorkspace.kt). App
        // passes its shared instance so engine writes and App reads
        // share one store/lock instead of two over the same files.
        workspaceStore = workspaceStore ?: ChatWorkspaceStore(context),
        // GitHub connector tools: advertised only while connected
        // (engine checks isAvailable per turn; executor re-checks and
        // fences secret files/material at call time).
        github = GitHubToolExecutor(context),
        // Destructive/external tools need the user's explicit OK
        // in the app; null here denies them (fail closed).
        confirmation = confirmationHandler,
        // Google read tools, advertised only for connected
        // connectors (engine reads toolDefs() per turn).
        google = googleHandler(context),
    )

    /** Adapt connectors/GoogleToolExecutor to the chat port. */
    fun googleHandler(context: Context): GoogleToolHandler {
        val executor = GoogleToolExecutor(context)
        return object : GoogleToolHandler {
            override val connectedConnectorIds: Set<String>
                get() = executor.connectedConnectorIds

            override fun toolDefs() =
                GoogleTools.toolDefs(executor.connectedConnectorIds)

            override suspend fun execute(
                toolName: String,
                args: JsonValue.Obj,
            ): String = executor.execute(toolName, args)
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

    // ------------------------------------------------------------ browser

    fun browserHandler(): BrowserToolHandler =
        BrowserToolHandler { toolName, args ->
            val controller = browserController ?: throw IllegalStateException(
                "Browser is not available yet (the browser tab has not been " +
                    "opened in this process). Tell the user to open the " +
                    "Browser tab once, then retry. Do not invent page content.",
            )
            when (toolName) {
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
                ToolDefs.BROWSE_RELOAD ->
                    "Reloaded " + (controller.reload().getOrThrow() ?: "(current page)")
                else -> throw IllegalArgumentException("Unknown browser tool: $toolName")
            }
        }

    // ---------------------------------------------------------------- web

    fun webSearchHandler(): WebSearchHandler =
        WebSearchHandler { toolName, args ->
            when (toolName) {
                ToolDefs.WEB_SEARCH -> webSearch(
                    query = args.requireString("query"),
                    maxResults = args.optInt("max_results", 5),
                )
                ToolDefs.WEB_FETCH -> webFetch(args.requireString("url"))
                else -> throw IllegalArgumentException("Unknown web tool: $toolName")
            }
        }

    /**
     * Real search, no key needed: DuckDuckGo's HTML endpoint (the same
     * engine the browser tab falls back to) fetched through the guarded
     * [fetchRaw] path, results parsed out of the markup. Failure is an
     * honest error, never invented results. The query leaves the phone
     * to DuckDuckGo, like any search box.
     */
    private suspend fun webSearch(query: String, maxResults: Int): String {
        val limit = maxResults.coerceIn(1, 10)
        val url = "https://html.duckduckgo.com/html/?q=" +
            URLEncoder.encode(query.trim(), "UTF-8")
        val page = fetchRaw(url, tool = "web_search")
        val results = parseSearchResults(page.body, limit)
        if (results.isEmpty()) {
            throw IOException(
                "web_search found no readable results (the search " +
                    "endpoint may be blocking this device). Do not invent " +
                    "results or sources; try web_fetch on a known URL or " +
                    "say plainly that you cannot verify the fact.",
            )
        }
        return buildString {
            append("Search results (DuckDuckGo) for: ").append(query.trim())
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
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private suspend fun webFetch(rawUrl: String): String {
        val page = fetchRaw(rawUrl.trim(), tool = "web_fetch")
        val text = if (page.contentType.contains("html")) {
            stripHtml(page.body)
        } else {
            page.body
        }
        val uri = runCatching { URI(page.finalUrl) }.getOrNull()
        return buildString {
            append("Source: https://").append(page.host)
                .append(uri?.path?.takeIf { it.isNotEmpty() } ?: "/")
            // Query included: citations must identify the exact page.
            // (The model supplied this URL; errors never echo it.)
            uri?.rawQuery?.let { append('?').append(it.take(500)) }
            append("\n\n")
            append(text.trim().take(FETCH_TEXT_CHARS))
            if (page.truncated || text.length > FETCH_TEXT_CHARS) {
                append("\n\n[truncated]")
            }
        }
    }

    /**
     * Guarded fetch shared by web_fetch/web_search: https only,
     * private/loopback hosts refused (the model must not reach the LAN
     * through the phone), body capped, charset honoured. Host checks
     * reuse [BrowserController.isPrivateHost] — the one hardened gate
     * (encoded IPv4 forms like 127.1 / 0x7f000001, CGNAT,
     * .internal/.lan, single-label names, IPv4-mapped IPv6) — instead
     * of a second, weaker copy here. Embedded credentials (userinfo)
     * are refused: they would leak into errors/logs and can disguise
     * the real host. DNS rebinding to a private address is not
     * detected here. Error messages never echo the raw URL, which may
     * carry a password.
     */
    private suspend fun fetchRaw(url: String, tool: String): FetchedPage {
        val uri = runCatching { URI(url) }.getOrNull()
            ?: throw IllegalArgumentException("$tool needs a valid URL.")
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            throw IllegalArgumentException(
                "$tool only fetches https URLs (got ${uri.scheme ?: "no scheme"}).",
            )
        }
        if (uri.rawUserInfo != null) {
            throw IllegalArgumentException(
                "$tool refuses URLs with embedded credentials.",
            )
        }
        val host = uri.host?.lowercase()
            ?: throw IllegalArgumentException("$tool URL has no host.")
        if (BrowserController.isPrivateHost(host)) {
            throw IllegalArgumentException(
                "$tool refuses private/local addresses: $host",
            )
        }
        return withContext(Dispatchers.IO) {
            var currentUrl = url
            var currentHost = host
            var redirects = 0
            while (true) {
                val request = Request.Builder().url(currentUrl).get()
                    .header(
                        "Accept",
                        "text/html, text/plain, application/json;q=0.9",
                    )
                    .build()
                val response = fetchClient.newCall(request).execute()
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
                    if (next == null ||
                        !next.scheme.equals("https", ignoreCase = true) ||
                        next.rawUserInfo != null ||
                        next.host == null ||
                        BrowserController.isPrivateHost(next.host)
                    ) {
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
                        throw IOException(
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
                    // Honour the declared charset (ISO-8859-1 pages
                    // mojibake as UTF-8); unknown names fall back.
                    val charset = rawContentType.split(';')
                        .map { it.trim() }
                        .firstOrNull { it.startsWith("charset=", ignoreCase = true) }
                        ?.substringAfter('=')?.trim()?.trim('"')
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

    // ----------------------------------------------------------- delegate

    /**
     * Live delegate batches, so the UI (working panel / activity
     * feed) can stop one slice or a whole batch without owning
     * the engine instance. Registered for the duration of each
     * delegateHandler call only.
     */
    private val activeEngines: MutableSet<SubagentEngine> =
        ConcurrentHashMap.newKeySet()

    /** Stop one running/queued slice by id; false if none matches. */
    fun stopSlice(sliceId: String): Boolean =
        activeEngines.any { it.stopSlice(sliceId) }

    /** Stop every live delegate batch (coordinators see cancellation). */
    fun stopAll() {
        activeEngines.forEach { it.stopAll() }
    }

    /** Staging runs of live batches: prune must never delete them. */
    private val activeStagingRuns: MutableSet<File> =
        ConcurrentHashMap.newKeySet()

    /** Kept-for-inspection runs: exempt from the per-session cap. */
    private val heldBackStagingRuns: MutableSet<File> =
        ConcurrentHashMap.newKeySet()

    fun delegateHandler(
        context: Context,
        router: Router,
        sessionId: String,
        preferFree: Boolean,
        allowKeyless: Boolean = true,
    ): DelegateToolHandler = DelegateToolHandler { args ->
        val request = parseDelegateRequest(args)
        val project = ProjectFiles.forProject(context, sessionId)
        // Base hashes for the merge hold-back check, captured before
        // any slice runs: if the workspace file changes underneath a
        // coder slice, its staged copy is held back, never overwritten.
        val baseHashes = HashMap<String, String?>()
        for (slice in request.slices) {
            if (!slice.role.writesAllowed) continue
            for (file in slice.files) {
                val canonical = canonicalisePath(file) ?: continue
                if (canonical !in baseHashes) {
                    baseHashes[canonical] = runCatching {
                        hashFile(project.resolve(canonical))
                    }.getOrNull()
                }
            }
        }
        // Failed delegates keep staging for inspection; without a TTL
        // those full file copies accumulate forever. Prune old batches
        // (any session) before starting a new one.
        withContext(Dispatchers.IO) {
            // Age + per-session run cap, symlink-safe; live and
            // held-back runs registered below are exempt.
            StagingCleanup.prune(
                File(context.filesDir, "staging"),
                activeRunDirs = activeStagingRuns.toSet(),
                heldBackRunDirs = heldBackStagingRuns.toSet(),
            )
        }
        // Collision-free stem (a/b vs a_b must not share staging).
        val safeSession =
            ChatWorkspaceStore.stemFor(sessionId.ifBlank { "default" })
        val stagingRoot = File(
            context.filesDir,
            "staging/$safeSession/${UUID.randomUUID()}",
        ).apply { mkdirs() }
        val engine = SubagentEngine(
            runner = SliceRunner { sliceContext ->
                runSlice(sliceContext, router, project, preferFree, allowKeyless)
            },
            merger = sliceMerger(project, stagingRoot, baseHashes),
            stagingRoot = stagingRoot,
        )
        activeEngines.add(engine)
        activeStagingRuns.add(stagingRoot)
        val result = try {
            coroutineScope {
                val collectJob = launch {
                    engine.states.collect {
                        publishSliceStates(sessionId, it)
                    }
                }
                try {
                    engine.delegate(request)
                } finally {
                    collectJob.cancel()
                    val terminal = engine.states.value
                    publishSliceStates(sessionId, terminal)
                    clearSliceStatesLater(sessionId, terminal)
                }
            }
        } finally {
            activeEngines.remove(engine)
            activeStagingRuns.remove(stagingRoot)
        }
        val heldBack = result.slices.flatMap { it.filesHeldBack }
        if (result.allDone && heldBack.isEmpty()) {
            // Merged cleanly: staging has served its purpose.
            heldBackStagingRuns.remove(stagingRoot)
            runCatching { stagingRoot.deleteRecursively() }
            result.toCoordinatorText()
        } else {
            // Kept for inspection: register so prune's cap cannot
            // delete it under newer batches (age TTL still applies).
            heldBackStagingRuns.add(stagingRoot)
            result.toCoordinatorText() +
                "\nStaging kept for inspection/held-back files: ${stagingRoot.path}"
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
                        "research, planner, coder, reviewer.",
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
     * One subagent loop on the shared [Router] (so slices lease/record
     * keys through the same KeyPool path; the router's per-key RPM and
     * KeyPool budgets keep parallel slices off one drained key as far
     * as the pool allows). Tool surface is the role allowlist only:
     * coders write staging via write_file and nothing else mutates;
     * research/reviewer/planner cannot write at all. No delegate, no
     * ask_question, no browser — depth stays 1.
     */
    private suspend fun runSlice(
        context: SliceContext,
        router: Router,
        project: ProjectFiles,
        preferFree: Boolean,
        allowKeyless: Boolean = true,
    ): SliceOutcome {
        val staging = context.stagingDir?.let { ProjectFiles(it) }
        val tools = buildList {
            // Advertised name is search_files; the role allowlist calls
            // it grep. Offer it when grep is allowed, execute both.
            addAll(
                ToolDefs.fileTools().filter { tool ->
                    context.isToolAllowed(tool.name) ||
                        (tool.name == ToolDefs.SEARCH_FILES &&
                            context.isToolAllowed("grep"))
                },
            )
            // web_search is not advertised to slices: web_fetch is
            // the research path and slice rounds are precious. A model
            // that calls web_search anyway still gets real results
            // via executeSliceTool.
            if (context.isToolAllowed(ToolDefs.WEB_FETCH)) {
                add(ToolDefs.webFetch())
            }
        }
        val wire = mutableListOf(
            WireMessage.system(context.systemPrompt),
            WireMessage.user(context.slice.prompt),
        )
        val written = LinkedHashSet<String>()
        var tokensIn = 0
        var tokensOut = 0
        var trainsOnPrompts = false
        var lastText = ""
        val task = when (context.role) {
            AgentRole.CODER, AgentRole.REVIEWER -> TaskClass.CODING
            AgentRole.RESEARCH, AgentRole.PLANNER -> TaskClass.CHEAP
        }
        for (round in 0 until context.role.maxRounds) {
            currentCoroutineContext().ensureActive()
            // The last round offers no tools, so it always produces a
            // summary instead of tool calls whose results would never
            // be sent back.
            val lastRound = round == context.role.maxRounds - 1
            compactWire(wire)
            val routed = try {
                router.chat(
                    task = task,
                    messages = wire.toList(),
                    tools = if (lastRound) emptyList() else tools,
                    maxTokens = context.role.maxOutputTokens,
                    preferFree = preferFree,
                    allowKeyless = allowKeyless,
                    // Explicit idle bound (net M2); total keeps the
                    // Router task-class default for slices.
                    idleDeadlineMs = SLICE_IDLE_DEADLINE_MS,
                )
            } catch (e: NoProviderAvailableException) {
                val status = e.lastError?.httpStatus
                if (status == 429 || (status != null && status >= 500)) {
                    // Carry spend + lane label so the retry is charged
                    // for this attempt and the turn stays labelled.
                    throw TransientSliceException(
                        "provider unavailable (HTTP $status)", e,
                        tokensIn = tokensIn,
                        tokensOut = tokensOut,
                        trainsOnPrompts = trainsOnPrompts,
                    )
                }
                throw e
            }
            tokensIn += routed.result.usage?.promptTokens ?: 0
            tokensOut += routed.result.usage?.completionTokens ?: 0
            trainsOnPrompts = trainsOnPrompts || routed.trainsOnPrompts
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
            val normalizedCalls = routed.result.toolCalls.mapIndexed { index, call ->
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
                    detail = "টুল: ${call.name}",
                    currentTool = call.name,
                    filesDone = written.size,
                )
                val resultText = try {
                    executeSliceTool(context, call, project, staging, written)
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
                        resultText.take(SLICE_TOOL_RESULT_CHARS),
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
        )
    }

    private suspend fun executeSliceTool(
        context: SliceContext,
        call: WireToolCall,
        project: ProjectFiles,
        staging: ProjectFiles?,
        written: MutableSet<String>,
    ): String {
        val allowed = context.isToolAllowed(call.name) ||
            (call.name == ToolDefs.SEARCH_FILES && context.isToolAllowed("grep"))
        if (!allowed) {
            throw IllegalArgumentException(
                "Tool ${call.name} is not allowed for role ${context.role.id}.",
            )
        }
        val args = Json.parseOrNull(call.argumentsJson)?.asObject()
            ?: throw IllegalArgumentException("Tool arguments were not a JSON object.")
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
                val content = args["content"]?.asStringOrNull()
                    ?: throw IllegalArgumentException(
                        "write_file needs string content.",
                    )
                val stage = staging ?: throw IllegalStateException(
                    "No staging area for this slice; cannot write.",
                )
                val info = withContext(Dispatchers.IO) {
                    stage.write(canonical, content)
                }
                written.add(canonical)
                context.reportProgress(
                    detail = "লেখা হয়েছে: $canonical",
                    currentTool = call.name,
                    filesDone = written.size,
                )
                "Wrote $canonical (${info.sizeBytes} bytes) to staging; " +
                    "it merges into the project when the slice finishes."
            }
            ToolDefs.WEB_SEARCH, ToolDefs.WEB_FETCH ->
                webSearchHandler().execute(call.name, args)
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
    private fun sliceMerger(
        project: ProjectFiles,
        stagingRoot: File,
        baseHashes: Map<String, String?>,
    ): SliceMerger = SliceMerger { slice, result ->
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
            val currentHash = runCatching {
                hashFile(project.resolve(canonical))
            }.getOrNull()
            val baseHash = baseHashes[canonical]
            // Unreadable staged file: hold it back, never throw out
            // of the merger and lose the other slices' merges.
            val stagedHash = runCatching { hashFile(stagedFile) }
                .getOrNull()
            if (stagedHash == null) {
                heldBack.add(canonical)
                continue
            }
            when {
                // Workspace moved under the slice: hold back unless
                // both sides converged on identical content.
                currentHash != baseHash && currentHash != stagedHash ->
                    heldBack.add(canonical)
                currentHash == stagedHash -> applied.add(canonical)
                else -> {
                    // Staged coder output is text by construction
                    // (write_file carries a String); a read/write
                    // failure holds this file back instead of
                    // aborting the whole merge.
                    val merged = try {
                        val content = withContext(Dispatchers.IO) {
                            stagedFile.readText(Charsets.UTF_8)
                        }
                        withContext(Dispatchers.IO) {
                            project.write(canonical, content)
                        }
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        false
                    }
                    if (merged) applied.add(canonical)
                    else heldBack.add(canonical)
                }
            }
        }
        MergeOutcome(applied = applied, heldBack = heldBack)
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

    /** SHA-256 hex of [file], or null when absent/not a regular file. */
    private fun hashFile(file: File): String? {
        if (!file.isFile) return null
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private val INVALID_KEY_MARKERS = listOf(
        "api_key_invalid", "api key not valid", "invalid api key",
        "api key invalid",
    )
    private const val PEEK_BYTES = 4096L
    private const val ERROR_TEXT_CHARS = 2048
    private const val FETCH_MAX_BYTES = 512 * 1024
    private const val FETCH_TEXT_CHARS = 12_000
    private const val SLICE_TOOL_RESULT_CHARS = 16_000
    private const val SLICE_STATE_LINGER_MS = 60_000L
    private const val SLICE_IDLE_DEADLINE_MS = 180_000L
    private const val SLICE_WIRE_MAX_CHARS = 160_000
    private const val MAX_GOAL_CHARS = 4_000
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
        var k = j
        var quote: Char? = null
        while (k < n) {
            val c = html[k]
            if (quote != null) {
                if (c == quote) quote = null
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c == '>') {
                break
            }
            k++
        }
        if (k >= n) {
            // Unterminated tag at EOF: drop the rest.
            break
        }
        val afterTag = k + 1
        when {
            !closing && (name == "script" || name == "style" || name == "noscript") -> {
                val closeAt = indexOfIgnoreCase(html, "</$name", afterTag)
                out.append(' ')
                i = if (closeAt < 0) {
                    n // unclosed: the rest is code, not visible text
                } else {
                    val closeEnd = html.indexOf('>', closeAt)
                    if (closeEnd < 0) n else closeEnd + 1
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
        if (atLimit && anchorAt >= snippetDeadline) break
        val tagEnd = html.indexOf('>', anchorAt)
        if (tagEnd < 0) break
        val tag = html.substring(anchorAt, tagEnd)
        val closeAt = indexOfIgnoreCase(html, "</a>", tagEnd)
        if (closeAt < 0) break
        val inner = stripHtml(html.substring(tagEnd + 1, closeAt))
        i = closeAt + 4
        val cssClass = htmlAttribute(tag, "class").orEmpty()
        when {
            "result__a" in cssClass || "result-link" in cssClass -> {
                // At limit, the next result link ends the snippet hunt:
                // a snippet for the previous result precedes it.
                if (atLimit) break
                val href = htmlAttribute(tag, "href")?.let(::decodeEntities)
                val url = href?.let(::unwrapSearchRedirect)
                // https only: web_fetch refuses anything else, and
                // javascript:/credential-bearing URLs must never reach
                // the model as citable sources (audit L5).
                if (!url.isNullOrBlank() && inner.isNotBlank() &&
                    url.startsWith("https://", ignoreCase = true) &&
                    "duckduckgo.com/y.js" !in url
                ) {
                    results.add(SearchResult(title = inner, url = url))
                    if (results.size >= limit) {
                        snippetDeadline = i + SNIPPET_SCAN_CHARS
                    }
                }
            }
            "result__snippet" in cssClass -> {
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
    var i = 0
    while (i < tag.length) {
        val c = tag[i]
        if (quote != null) {
            if (c == quote) quote = null
            i++
            continue
        }
        if (c == '"' || c == '\'') {
            quote = c
            i++
            continue
        }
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

/** DDG hrefs wrap the target: //duckduckgo.com/l/?uddg=<encoded>&... */
private fun unwrapSearchRedirect(href: String): String {
    val trimmed = href.trim()
    val uddgAt = trimmed.indexOf("uddg=")
    if (uddgAt >= 0) {
        val encoded = trimmed.substring(uddgAt + 5).substringBefore('&')
        val decoded = runCatching {
            java.net.URLDecoder.decode(encoded, "UTF-8")
        }.getOrNull()
        if (!decoded.isNullOrBlank()) return decoded
    }
    return when {
        trimmed.startsWith("//") -> "https:$trimmed"
        else -> trimmed
    }
}

/**
 * Retry-After in seconds: delta-seconds form, or the HTTP-date form
 * (RFC 1123) measured from [nowMs]. Null when unparseable/absent.
 */
internal fun parseRetryAfterSec(value: String?, nowMs: Long): Long? {
    val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    trimmed.toLongOrNull()?.let { return it.coerceAtLeast(0L) }
    val dateMs = runCatching {
        ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant().toEpochMilli()
    }.getOrNull() ?: return null
    return ((dateMs - nowMs) / 1000L).coerceAtLeast(0L)
}
