package com.farid.websitebuilder.core

import android.content.Context
import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.DelegateRequest
import com.farid.websitebuilder.agents.MergeOutcome
import com.farid.websitebuilder.agents.SliceContext
import com.farid.websitebuilder.agents.SliceMerger
import com.farid.websitebuilder.agents.SliceOutcome
import com.farid.websitebuilder.agents.SliceRunner
import com.farid.websitebuilder.agents.SliceSpec
import com.farid.websitebuilder.agents.SliceState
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
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.QuestionHandler
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.WebSearchHandler
import com.farid.websitebuilder.connectors.GitHubToolExecutor
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyPoolRules
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStore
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
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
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
 *    stripped); `web_search` has no on-device backend and says so
 *    honestly instead of inventing results;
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

    // ------------------------------------------------------------- slices

    private val _sliceStates = MutableStateFlow<List<SliceState>>(emptyList())

    /** Live delegate slice snapshots for ui/ActivityFeed in the chat tab. */
    val sliceStates: StateFlow<List<SliceState>> = _sliceStates.asStateFlow()

    // ----------------------------------------------------------- question

    data class PendingQuestion(
        val sessionId: String,
        val question: String,
        val options: List<String>,
        val askedAtMs: Long,
    )

    private val pendingQuestions = ConcurrentHashMap<String, PendingQuestion>()

    fun pendingQuestion(sessionId: String): PendingQuestion? =
        pendingQuestions[sessionId]

    /** The user's next message in that session is the answer. */
    fun clearPendingQuestion(sessionId: String) {
        pendingQuestions.remove(sessionId)
    }

    // --------------------------------------------------------------- keys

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
    ) : KeySource {
        override fun keysFor(providerId: String): List<KeyEntry> {
            val provider = KeyProvider.fromId(providerId) ?: return emptyList()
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
            if (usable.isEmpty()) return emptyList()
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
            return orderedIds.mapNotNull { id ->
                val status = byId[id] ?: return@mapNotNull null
                val secret = store.keyValue(id) ?: return@mapNotNull null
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
        }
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
     */
    fun recordingInterceptor(store: KeyStore, pool: KeyPool): Interceptor =
        Interceptor { chain ->
            val request = chain.request()
            val secret = request.header("Authorization")
                ?.removePrefix("Bearer ")?.takeIf { it.isNotBlank() }
            val stored = secret?.let { value ->
                store.allStored().firstOrNull { it.value == value }
            } ?: return@Interceptor chain.proceed(request)

            // Count the use now (acquire semantics). Null = the key was
            // parked/over-budget between selection and send; the call
            // still proceeds (Router already decided) but is not counted
            // as a fresh lease.
            val siblings = store.allStored(stored.provider)
                .map { it.id }.filter { it != stored.id }.toSet()
            pool.acquire(stored.provider, excludeIds = siblings)

            val response = try {
                chain.proceed(request)
            } catch (e: IOException) {
                if (!chain.call().isCanceled()) {
                    pool.recordFailure(stored.id, httpCode = 0)
                }
                throw e
            }
            if (response.isSuccessful) {
                pool.recordSuccess(stored.id)
            } else {
                val retryAfterSec = response.header("Retry-After")
                    ?.trim()?.toLongOrNull()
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
                    invalidKey400 -> pool.recordFailure(
                        stored.id, httpCode = 401, errorText = errorText,
                    )
                    code == 400 || code == 404 -> Unit
                    else -> pool.recordFailure(
                        stored.id,
                        httpCode = code,
                        retryAfterSec = retryAfterSec,
                        errorText = errorText,
                    )
                }
            }
            response
        }

    /** Router whose own-key calls lease/record through [KeyPool]. */
    fun router(store: KeyStore, pool: KeyPool): Router {
        val interceptor = recordingInterceptor(store, pool)
        val recordingHttp = Http.streaming.newBuilder()
            .addInterceptor(interceptor)
            .build()
        return Router(
            keySource = KeyPoolKeySource(store, pool),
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
    ): AgentEngine = AgentEngine(
        router = router,
        files = ProjectFiles.forProject(context, sessionId),
        sessions = sessions,
        checkpointPrefs = context.getSharedPreferences(
            AgentEngine.CHECKPOINT_PREFS, Context.MODE_PRIVATE,
        ),
        browser = browserHandler(),
        delegate = delegateHandler(context, router, sessionId, config.preferFree, config.allowKeyless),
        questions = questionHandler(sessionId),
        webSearch = webSearchHandler(),
        config = config,
        // Per-chat checkpoint mirror (chat/ChatWorkspace.kt).
        workspaceStore = ChatWorkspaceStore(context),
        // GitHub connector tools: advertised only while connected
        // (engine checks isAvailable per turn; executor re-checks and
        // fences secret files/material at call time).
        github = GitHubToolExecutor(context),
    )

    fun questionHandler(sessionId: String): QuestionHandler =
        QuestionHandler { question, options ->
            // Record + return null: the engine ends the turn as
            // question_pending, App broadcasts the question bubble with
            // options, and AgentWorkService posts the needs-input
            // notification. Blocking here would pin the foreground
            // service (and its wake lock) until the user answers.
            pendingQuestions[sessionId] = PendingQuestion(
                sessionId = sessionId,
                question = question,
                options = options,
                askedAtMs = System.currentTimeMillis(),
            )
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
                ToolDefs.WEB_SEARCH -> throw IllegalStateException(
                    "Web search is not available on this device (no search " +
                        "backend is configured). Do not invent results or " +
                        "sources. Alternatives: browse_navigate to a search " +
                        "engine and read the results page, or web_fetch a " +
                        "known URL. Say plainly if you cannot verify a fact.",
                )
                ToolDefs.WEB_FETCH -> webFetch(args.requireString("url"))
                else -> throw IllegalArgumentException("Unknown web tool: $toolName")
            }
        }

    /**
     * Real fetch: https only, private/loopback hosts refused (the model
     * must not reach the LAN through the phone), body capped, HTML
     * stripped to readable text. Host checks reuse
     * [BrowserController.isPrivateHost] — the one hardened gate (encoded
     * IPv4 forms like 127.1 / 0x7f000001, CGNAT, .internal/.lan,
     * single-label names, IPv4-mapped IPv6) — instead of a second,
     * weaker copy here. Embedded credentials (userinfo) are refused:
     * they would leak into errors/logs and can disguise the real host.
     * DNS rebinding to a private address is not detected here.
     * Error messages never echo the raw URL, which may carry a password.
     */
    private suspend fun webFetch(rawUrl: String): String {
        val url = rawUrl.trim()
        val uri = runCatching { URI(url) }.getOrNull()
            ?: throw IllegalArgumentException("web_fetch needs a valid URL.")
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            throw IllegalArgumentException(
                "web_fetch only fetches https URLs (got ${uri.scheme ?: "no scheme"}).",
            )
        }
        if (uri.rawUserInfo != null) {
            throw IllegalArgumentException(
                "web_fetch refuses URLs with embedded credentials.",
            )
        }
        val host = uri.host?.lowercase()
            ?: throw IllegalArgumentException("web_fetch URL has no host.")
        if (BrowserController.isPrivateHost(host)) {
            throw IllegalArgumentException(
                "web_fetch refuses private/local addresses: $host",
            )
        }
        return withContext(Dispatchers.IO) {
            // Redirects are followed manually (max 3) so every hop is
            // re-checked against the https/private-host rules above; an
            // automatic redirect could otherwise bounce the fetch onto
            // a LAN address the first check never saw.
            val client = Http.standard.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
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
                val response = client.newCall(request).execute()
                if (response.code in 300..399) {
                    val location = response.header("Location")
                    response.close()
                    if (location.isNullOrBlank() || redirects >= 3) {
                        throw IOException(
                            "web_fetch $currentHost redirected too many times.",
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
                            "web_fetch refuses redirect" +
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
                            "web_fetch $currentHost failed: HTTP ${response.code}",
                        )
                    }
                    val contentType = response.header("Content-Type")
                        ?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                    if (contentType.isNotEmpty() &&
                        !contentType.startsWith("text/") &&
                        contentType != "application/json" &&
                        contentType != "application/xhtml+xml"
                    ) {
                        throw IOException(
                            "web_fetch $currentHost returned $contentType, " +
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
                    val truncated = bytes.size > FETCH_MAX_BYTES
                    val raw = String(
                        bytes.copyOf(minOf(bytes.size, FETCH_MAX_BYTES)),
                        Charsets.UTF_8,
                    )
                    val text = if (contentType.contains("html")) stripHtml(raw) else raw
                    buildString {
                        append("Source: https://").append(currentHost)
                            .append(URI(currentUrl).path ?: "/")
                        append("\n\n")
                        append(text.trim().take(FETCH_TEXT_CHARS))
                        if (truncated || text.length > FETCH_TEXT_CHARS) {
                            append("\n\n[truncated]")
                        }
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            throw IOException("web_fetch $host failed.")
        }
    }

    // ----------------------------------------------------------- delegate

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
        val result = coroutineScope {
            val collectJob = launch {
                engine.states.collect { _sliceStates.value = it }
            }
            try {
                engine.delegate(request)
            } finally {
                collectJob.cancel()
                _sliceStates.value = engine.states.value
            }
        }
        val heldBack = result.slices.flatMap { it.filesHeldBack }
        if (result.allDone && heldBack.isEmpty()) {
            // Merged cleanly: staging has served its purpose.
            runCatching { stagingRoot.deleteRecursively() }
            result.toCoordinatorText()
        } else {
            result.toCoordinatorText() +
                "\nStaging kept for inspection/held-back files: ${stagingRoot.path}"
        }
    }

    private fun parseDelegateRequest(args: JsonValue.Obj): DelegateRequest {
        val goal = args.requireString("goal")
        val sliceItems = args["slices"]?.asArray()?.items
            ?: throw IllegalArgumentException(
                "delegate_slices needs a slices array (2-6 slices).",
            )
        val slices = sliceItems.map { item ->
            val obj = item.asObject()
                ?: throw IllegalArgumentException("Each slice must be an object.")
            val roleId = obj.optString("role")
            val role = AgentRole.fromId(roleId)
                ?: throw IllegalArgumentException(
                    "Unknown slice role \"$roleId\". Valid roles: " +
                        "research, planner, coder, reviewer.",
                )
            SliceSpec(
                id = obj.requireString("id"),
                role = role,
                title = obj.requireString("title"),
                files = obj.stringList("files"),
                dependsOn = obj.stringList("depends_on"),
                prompt = obj.requireString("prompt"),
                acceptance = obj.optString("acceptance").takeIf { it.isNotBlank() },
                timeoutMs = obj.optLong("timeout_ms", 0L).takeIf { it > 0 },
            )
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
            // web_search is not advertised to slices: it has no
            // backend and would only burn a round on the honest
            // error. web_fetch (real) is the research path; a model
            // that calls web_search anyway still gets that error.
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
        var lastText = ""
        val task = when (context.role) {
            AgentRole.CODER, AgentRole.REVIEWER -> TaskClass.CODING
            AgentRole.RESEARCH, AgentRole.PLANNER -> TaskClass.CHEAP
        }
        repeat(context.role.maxRounds) {
            currentCoroutineContext().ensureActive()
            val routed = try {
                router.chat(
                    task = task,
                    messages = wire.toList(),
                    tools = tools,
                    maxTokens = context.role.maxOutputTokens,
                    preferFree = preferFree,
                    allowKeyless = allowKeyless,
                )
            } catch (e: NoProviderAvailableException) {
                val status = e.lastError?.httpStatus
                if (status == 429 || (status != null && status >= 500)) {
                    throw TransientSliceException(
                        "provider unavailable (HTTP $status)", e,
                    )
                }
                throw e
            }
            tokensIn += routed.result.usage?.promptTokens ?: 0
            tokensOut += routed.result.usage?.completionTokens ?: 0
            lastText = routed.result.content
            if (routed.result.toolCalls.isEmpty()) {
                return SliceOutcome(
                    summary = lastText.ifBlank { "(slice returned no summary)" },
                    filesWritten = written.toList(),
                    tokensIn = tokensIn,
                    tokensOut = tokensOut,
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
                val canonical = canonicalisePath(path)
                if (staging != null && canonical != null &&
                    canonical in written
                ) {
                    staging.read(
                        canonical,
                        offset = args.optInt("offset", 1),
                        limit = args.optInt(
                            "limit", ProjectFiles.DEFAULT_READ_LINES,
                        ),
                    )
                } else {
                    project.read(
                        path,
                        offset = args.optInt("offset", 1),
                        limit = args.optInt(
                            "limit", ProjectFiles.DEFAULT_READ_LINES,
                        ),
                    )
                }
            }
            ToolDefs.LIST_FILES -> {
                val entries = project.list(
                    path = args.optString("path", ".").ifBlank { "." },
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
            }
            ToolDefs.SEARCH_FILES, "grep" -> {
                val matches = project.search(
                    query = args.requireString("query"),
                    path = args.optString("path", ".").ifBlank { "." },
                    isRegex = args.optBoolean("is_regex", false),
                    maxResults = args.optInt(
                        "max_results", ProjectFiles.DEFAULT_SEARCH_RESULTS,
                    ),
                )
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
            val stagedHash = hashFile(stagedFile)
            when {
                // Workspace moved under the slice: hold back unless
                // both sides converged on identical content.
                currentHash != baseHash && currentHash != stagedHash ->
                    heldBack.add(canonical)
                currentHash == stagedHash -> applied.add(canonical)
                else -> {
                    val content = withContext(Dispatchers.IO) {
                        stagedFile.readText(Charsets.UTF_8)
                    }
                    withContext(Dispatchers.IO) {
                        project.write(canonical, content)
                    }
                    applied.add(canonical)
                }
            }
        }
        MergeOutcome(applied = applied, heldBack = heldBack)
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
}

/** HTML -> readable text: drop script/style, tags to space, decode entities. */
internal fun stripHtml(html: String): String {
    var text = html
        .replace(Regex("(?is)<script\\b[^>]*>.*?</script>"), " ")
        .replace(Regex("(?is)<style\\b[^>]*>.*?</style>"), " ")
        .replace(Regex("(?is)<noscript\\b[^>]*>.*?</noscript>"), " ")
        .replace(Regex("(?is)<!--.*?-->"), " ")
        .replace(Regex("(?i)<br\\s*/?>"), "\n")
        .replace(Regex("(?i)</(p|div|li|tr|h[1-6]|section|article)>"), "\n")
        .replace(Regex("<[^>]+>"), " ")
    text = text
        .replace("&nbsp;", " ")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace(Regex("&#(\\d+);")) { match ->
            match.groupValues[1].toIntOrNull()
                ?.takeIf { it in 32..0x10FFFF }
                ?.let { String(Character.toChars(it)) } ?: " "
        }
        .replace("&amp;", "&") // last, so &amp;lt; stays literal
    return text
        .lines()
        .map { it.replace(Regex("[ \\t\\u00A0]+"), " ").trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n")
}
