package com.farid.websitebuilder.chat

import com.farid.websitebuilder.auth.SiteClient
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.net.ToolDef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * App MCP bridge (slice S7): the site's MCP servers (GitHub, Supabase,
 * Context7, Sequential Thinking, Stripe, Sentry, Search Console,
 * Railway — server/mcp/ on the site) exposed to the app agent through
 * the site's bridge endpoints ([SiteClient.mcpListTools] /
 * [SiteClient.mcpCallTool], pairing header + Firebase Bearer).
 *
 * Safety contract, fail-closed at every layer:
 *  - Classification is a LOCAL allowlist ported from the site's
 *    server/mcp/knownTools.ts. Site S3 declarations carry only a
 *    namespaced name (no server/tool fields), so the name is
 *    REVERSE-mapped through the allowlist's sanitised names
 *    ([McpClassification.resolveDeclarationName]): a declaration
 *    whose name does not reverse to a known (server, tool) is
 *    UNCLASSIFIED and is never advertised — whatever description
 *    the server claims for it. A new upstream tool stays invisible
 *    in the app until this list is updated deliberately.
 *  - The user's ORIGINAL words for the turn travel verbatim as
 *    `userMessage` on both the list and the call (the site's
 *    relevance + explicit-ask gates judge them): never a model
 *    paraphrase, never truncated. A snapshot binds (uid,
 *    userMessage, tools) so dispatch can only run what this turn
 *    advertised, under the same account, with the same words.
 *  - Only DESTRUCTIVE tools raise the Bengali confirmation card
 *    (owner order: no card for anything else). Reads and ordinary
 *    writes run card-free; the site's own gates (repo allow-list,
 *    read-only defaults, explicit-ask) still apply server-side.
 *  - Results are untrusted external content: the engine fences every
 *    `mcp_*` result (browser/UntrustedWebFence) before it reaches
 *    the model, storage or history replay.
 *  - A call is NEVER auto-retried: one POST, whatever happens. A
 *    timeout/transport failure may mean the tool already ran
 *    server-side, so the error text says verify before retrying and
 *    the engine treats write/destructive MCP calls as side-effecting
 *    for loop detection.
 *  - Advertised == dispatchable: the engine advertises exactly the
 *    declarations this bridge converted for the turn, validates args
 *    against their dynamic ARG_KEYS, and dispatch re-checks the name
 *    against that same set.
 */

/** How one MCP tool may run in the app. UNCLASSIFIED = not offered. */
enum class McpToolClass { READ, WRITE, DESTRUCTIVE, UNCLASSIFIED }

/** One classified, advertised MCP tool for a turn. */
data class McpAdvertisedTool(
    /** Model-facing name: `mcp_<server>_<tool>` (sanitised). */
    val name: String,
    val serverId: String,
    /** Upstream tool name exactly as the site lists it. */
    val toolName: String,
    val toolClass: McpToolClass,
    val def: ToolDef,
    /** Top-level argument keys from the declaration schema. */
    val argKeys: Set<String>,
    /** Required argument keys from the declaration schema. */
    val requiredKeys: Set<String>,
)

/**
 * Local classification allowlist. Ported from the site's
 * server/mcp/knownTools.ts (KNOWN_MCP_TOOLS / WRITE_MCP_TOOLS) plus
 * the Railway destructive list (server/mcp/servers/railway.ts).
 * Keep in sync deliberately: a tool missing here is not advertised.
 */
object McpClassification {

    val KNOWN_TOOLS: Map<String, Set<String>> = mapOf(
        "github" to setOf(
            "add_issue_comment", "create_branch", "create_issue", "create_or_update_file",
            "create_pull_request", "create_pull_request_review", "create_repository",
            "fork_repository", "get_file_contents", "get_issue", "get_pull_request",
            "get_pull_request_comments", "get_pull_request_files", "get_pull_request_reviews",
            "get_pull_request_status", "list_commits", "list_issues", "list_pull_requests",
            "merge_pull_request", "push_files", "search_code", "search_issues",
            "search_repositories", "search_users", "update_issue", "update_pull_request_branch",
        ),
        "supabase" to setOf(
            "apply_migration", "confirm_cost", "create_branch", "create_notebook",
            "create_project", "delete_branch", "delete_feedback", "delete_notebook",
            "deploy_edge_function", "execute_sql", "generate_typescript_types", "get_advisors",
            "get_cost", "get_edge_function", "get_issues", "get_notebook", "get_organization",
            "get_project", "get_project_url", "get_publishable_keys", "list_branches",
            "list_edge_functions", "list_extensions", "list_migrations", "list_notebooks",
            "list_organizations", "list_projects", "list_tables", "merge_branch", "pause_project",
            "query_logs", "rebase_branch", "reset_branch", "restore_project", "run_notebook",
            "search_docs", "submit_feedback",
        ),
        "context7" to setOf(
            "resolve-library-id", "query-docs",
        ),
        "sequential-thinking" to setOf(
            "sequentialthinking",
        ),
        "stripe" to setOf(
            "stripe_api_search", "stripe_api_details", "stripe_api_read", "stripe_api_write",
            "get_stripe_account_info", "atlas_company_formation", "stripe_analytics",
            "stripe_directory_search", "get_balance_summary", "convert_currency", "send_money",
            "setup_recipient", "transfer_money", "search_stripe_documentation",
            "stripe_implementation_planner", "send_stripe_feedback",
        ),
        "sentry" to setOf(
            "find_alert_rules", "find_dashboards", "find_dropped_events", "find_metric_monitors",
            "find_monitors", "find_organizations", "find_project_members", "find_projects",
            "find_related_issues", "find_releases", "find_teams", "find_uptime_monitors",
            "get_agent_conversation_details", "get_alert_options", "get_alert_rule",
            "get_dashboard_details", "get_doc", "get_event_attachment", "get_event_stacktrace",
            "get_issue_activity", "get_issue_breadcrumbs", "get_issue_details",
            "get_issue_tag_values", "get_issue_user_reports", "get_latest_base_snapshot",
            "get_metric_monitor_details", "get_monitor_details", "get_profile",
            "get_profile_details", "get_release_details", "get_replay_details",
            "get_sentry_mcp_info", "get_sentry_resource", "get_snapshot", "get_snapshot_image",
            "get_span_details", "get_trace_details", "get_uptime_monitor_details",
            "onboarding_status_update", "render_issue_chart", "render_sentry_chart",
            "search_agent_conversations", "search_attributes", "search_docs", "search_errors",
            "search_issue_events", "search_issues", "search_logs", "search_metrics",
            "search_profiles", "search_replays", "search_traces", "submit_feedback_to_sentry_team",
            "whoami", "add_issue_note", "add_team_to_project", "analyze_issue_with_seer",
            "approve_snapshot", "create_alert_rule", "create_dsn", "create_metric_monitor",
            "create_monitor", "create_project", "create_team", "create_uptime_monitor",
            "delete_alert_rule", "delete_metric_monitor", "delete_monitor_environment",
            "delete_uptime_monitor", "find_dsns", "link_issue", "remove_team_from_project",
            "unlink_issue", "update_alert_rule", "update_dsn", "update_issue",
            "update_metric_monitor", "update_project", "update_uptime_monitor",
        ),
        "search-console" to setOf(
            "gsc_list_sites", "gsc_get_site", "gsc_health_check", "gsc_query_search_analytics",
            "gsc_inspect_url", "gsc_bulk_inspect_urls", "gsc_list_sitemaps", "gsc_get_sitemap",
            "gsc_get_sitemap_health", "gsc_compare_search_types", "gsc_get_data_freshness",
            "gsc_monitor_indexation_freshness", "gsc_track_sitemap_deltas",
            "gsc_analyze_search_appearance_trends", "gsc_plan_large_site_sampling",
            "gsc_indexation_watchlist", "gsc_find_losses_gains", "gsc_cluster_queries",
            "gsc_detect_cannibalization", "gsc_validate_query",
        ),
        "railway" to setOf(
            "add_reference_variable", "connect_service_source", "create_bucket",
            "create_environment", "create_project", "create_service", "create_tcp_proxy",
            "create_volume", "delete_domain", "deploy", "deploy_template",
            "disconnect_service_source", "docs_fetch", "docs_search", "domain_status",
            "environment_status", "generate_domain", "get_logs", "get_service_config",
            "get_tcp_proxy", "http_error_rate", "http_requests", "http_response_time",
            "link_environment", "link_service", "list_deployments", "list_domains",
            "list_projects", "list_services", "list_tcp_proxies", "list_variables",
            "list_workspaces", "private_network_status", "private_network_update", "remove_bucket",
            "remove_service", "remove_tcp_proxy", "remove_volume", "retry_domain_certificate",
            "scale_service", "search_templates", "service_metrics", "set_variables",
            "update_domain", "update_service", "update_volume", "whoami",
        ),
    )

    val WRITE_TOOLS: Map<String, Set<String>> = mapOf(
        "github" to setOf(
            "add_issue_comment", "create_branch", "create_issue", "create_or_update_file",
            "create_pull_request", "create_pull_request_review", "create_repository",
            "fork_repository", "merge_pull_request", "push_files", "update_issue",
            "update_pull_request_branch",
        ),
        "supabase" to setOf(
            "apply_migration", "create_branch", "create_notebook", "create_project",
            "delete_branch", "delete_feedback", "delete_notebook", "deploy_edge_function",
            "execute_sql", "merge_branch", "pause_project", "rebase_branch", "reset_branch",
            "restore_project", "run_notebook", "submit_feedback",
        ),
        "stripe" to setOf(
            "stripe_api_write", "atlas_company_formation", "convert_currency", "send_money",
            "setup_recipient", "transfer_money", "send_stripe_feedback",
        ),
        "sentry" to setOf(
            "onboarding_status_update", "submit_feedback_to_sentry_team", "add_issue_note",
            "add_team_to_project", "analyze_issue_with_seer", "approve_snapshot",
            "create_alert_rule", "create_dsn", "create_metric_monitor", "create_monitor",
            "create_project", "create_team", "create_uptime_monitor", "delete_alert_rule",
            "delete_metric_monitor", "delete_monitor_environment", "delete_uptime_monitor",
            "find_dsns", "link_issue", "remove_team_from_project", "unlink_issue",
            "update_alert_rule", "update_dsn", "update_issue", "update_metric_monitor",
            "update_project", "update_uptime_monitor",
        ),
        "railway" to setOf(
            "add_reference_variable", "connect_service_source", "create_bucket",
            "create_environment", "create_project", "create_service", "create_tcp_proxy",
            "create_volume", "delete_domain", "deploy", "deploy_template",
            "disconnect_service_source", "generate_domain", "link_environment", "link_service",
            "private_network_update", "remove_bucket", "remove_service", "remove_tcp_proxy",
            "remove_volume", "retry_domain_certificate", "scale_service", "set_variables",
            "update_domain", "update_service", "update_volume",
        ),
    )

    /**
     * Known but never advertised, because the site ALWAYS refuses
     * them at call time — advertising one would break
     * advertised == dispatchable:
     *  - github `create_repository` / `fork_repository`: neither
     *    names an allow-listed destination repo, so neither can
     *    ever pass the site's repo allow-list gate.
     *  - EVERY sentry write tool: Sentry has no write opt-in on
     *    the site (read-only by construction); the two mutating
     *    inspect tools and the excluded-by-skill writes are all
     *    refused there.
     */
    val NEVER_ADVERTISED: Set<Pair<String, String>> = setOf(
        "github" to "create_repository",
        "github" to "fork_repository",
    ) + WRITE_TOOLS.getValue("sentry").map { "sentry" to it }

    /**
     * Destructive beyond the delete/remove name shape: Railway's
     * destructive list verbatim, the site's explicit-ask
     * money/destructive set (Stripe money movement incl.
     * setup_recipient / convert_currency / atlas formation,
     * Supabase branch merge/reset/pause + SQL/migration), plus
     * calls that destroy/merge or run arbitrary SQL. Only these
     * (and delete-/remove- prefixed known tools) raise the card.
     */
    val DESTRUCTIVE_TOOLS: Map<String, Set<String>> = mapOf(
        "github" to setOf("merge_pull_request"),
        "supabase" to setOf(
            "apply_migration", "execute_sql", "merge_branch",
            "pause_project", "rebase_branch", "reset_branch",
            "restore_project", "run_notebook",
        ),
        "stripe" to setOf(
            "atlas_company_formation", "convert_currency",
            "send_money", "setup_recipient", "stripe_api_write",
            "transfer_money",
        ),
        "railway" to setOf(
            "delete_domain", "deploy", "deploy_template",
            "disconnect_service_source", "remove_bucket",
            "remove_service", "remove_tcp_proxy", "remove_volume",
            "scale_service", "set_variables", "update_service",
        ),
    )

    /** Classify one (server, tool); unknown = UNCLASSIFIED. */
    fun classify(serverId: String, toolName: String): McpToolClass {
        if (toolName !in KNOWN_TOOLS[serverId].orEmpty()) {
            return McpToolClass.UNCLASSIFIED
        }
        if (toolName in DESTRUCTIVE_TOOLS[serverId].orEmpty() ||
            toolName.startsWith("delete_") ||
            toolName.startsWith("remove_")
        ) {
            return McpToolClass.DESTRUCTIVE
        }
        return if (toolName in WRITE_TOOLS[serverId].orEmpty()) {
            McpToolClass.WRITE
        } else {
            McpToolClass.READ
        }
    }

    fun isAdvertisable(serverId: String, toolName: String): Boolean =
        classify(serverId, toolName) != McpToolClass.UNCLASSIFIED &&
            (serverId to toolName) !in NEVER_ADVERTISED

    /**
     * Canonical declaration name -> (server, tool), built from the
     * allowlist with the site's sanitisation (hyphens folded to
     * `_`: `sequential-thinking` ->
     * `mcp_sequential_thinking_sequentialthinking`,
     * `context7/resolve-library-id` ->
     * `mcp_context7_resolve_library_id`). This reverse map is the
     * ONLY way a declaration name acquires a server/tool identity
     * in the app — the wire name is never split by guessing where
     * the server part ends (tool names contain underscores too).
     */
    val BY_DECLARATION_NAME: Map<String, Pair<String, String>> =
        KNOWN_TOOLS.entries.flatMap { (serverId, tools) ->
            tools.map { toolName ->
                McpDeclarations.modelName(serverId, toolName) to
                    (serverId to toolName)
            }
        }.toMap()

    /**
     * Reverse-map one site declaration name to its allowlisted
     * (server, tool), or null when unclassified. ONLY hyphens
     * fold to `_` before lookup, so a hyphenated spelling
     * (`mcp_context7_resolve-library-id`) resolves to the same
     * tool and is advertised/dispatched under the canonical
     * sanitised name the site issued. Any other punctuation
     * (`mcp.github.list_issues`, `mcp/github/list_issues`, a
     * trailing `!`) and any surrounding whitespace (no trim)
     * simply do not resolve — folding arbitrary punctuation
     * would let a look-alike name claim a classified identity.
     */
    fun resolveDeclarationName(
        declarationName: String,
    ): Pair<String, String>? = BY_DECLARATION_NAME[
        declarationName.replace('-', '_')
    ]
}

/**
 * Declaration -> ToolDef conversion with hard caps. Server text is
 * untrusted: descriptions are control-stripped and capped, schemas
 * must be a JSON object schema within the size cap or the tool is
 * dropped (never advertised with a schema we could not validate).
 */
object McpDeclarations {

    /**
     * Prompt budget: at most this many MCP tools per turn.
     * Site parity: MCP_MAX_DECLARATIONS_PER_TURN.
     */
    const val MAX_ADVERTISED = 120
    const val MAX_DESCRIPTION_CHARS = 500
    const val MAX_SCHEMA_CHARS = 8_192
    const val MAX_ARG_KEYS = 64

    private val NAME_RE = Regex("^[A-Za-z0-9_]{1,128}$")

    /** `mcp_<server>_<tool>`, hyphens folded to `_` (only). */
    fun modelName(serverId: String, toolName: String): String =
        "mcp_" + serverId.replace('-', '_') +
            "_" + toolName.replace('-', '_')

    fun isMcpName(name: String): Boolean = name.startsWith("mcp_")

    /**
     * Convert raw S3 site declarations. Each name is
     * reverse-mapped through the local allowlist
     * ([McpClassification.resolveDeclarationName]); unclassified,
     * never-advertised, malformed-schema and name-colliding
     * entries are dropped. Order is the site's order (it already
     * relevance-narrowed and cap-prioritised), capped at
     * [MAX_ADVERTISED].
     */
    fun convert(
        declarations: List<SiteClient.McpDeclaration>,
    ): List<McpAdvertisedTool> {
        val out = ArrayList<McpAdvertisedTool>()
        val seen = HashSet<String>()
        for (decl in declarations) {
            if (out.size >= MAX_ADVERTISED) break
            // No trim: a padded name is not the issued name.
            val (serverId, toolName) = McpClassification
                .resolveDeclarationName(decl.name)
                ?: continue
            if (!McpClassification.isAdvertisable(serverId, toolName)) {
                continue
            }
            val name = modelName(serverId, toolName)
            if (!NAME_RE.matches(name) || !seen.add(name)) continue
            val schema = parseSchema(decl.schemaJson) ?: continue
            val argKeys = schema.argKeys
            if (argKeys.size > MAX_ARG_KEYS) continue
            val description = cleanDescription(decl.description)
                .ifBlank { "MCP tool $toolName on $serverId (via site)." }
            out += McpAdvertisedTool(
                name = name,
                serverId = serverId,
                toolName = toolName,
                toolClass = McpClassification.classify(serverId, toolName),
                def = ToolDef(
                    name = name,
                    description = description +
                        " [MCP via site: $serverId]",
                    parametersJson = schema.json,
                ),
                argKeys = argKeys,
                requiredKeys = schema.requiredKeys,
            )
        }
        return out
    }

    private class ParsedSchema(
        val json: String,
        val argKeys: Set<String>,
        val requiredKeys: Set<String>,
    )

    private fun parseSchema(raw: String?): ParsedSchema? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) {
            return ParsedSchema(
                """{"type":"object","properties":{}}""",
                emptySet(), emptySet(),
            )
        }
        if (text.length > MAX_SCHEMA_CHARS) return null
        val obj = Json.parseOrNull(text)?.asObject() ?: return null
        val type = obj["type"]?.asStringOrNull()
        if (type != null && type != "object") return null
        val props = obj["properties"]?.asObject()
        if (obj.entries.containsKey("properties") && props == null) {
            return null
        }
        val argKeys = props?.keys.orEmpty()
        if (argKeys.any { it.isBlank() || it.length > 128 }) return null
        val required = (obj["required"]?.asArray()?.items.orEmpty())
            .mapNotNull { it.asStringOrNull() }
            .filter { it in argKeys }
            .toSet()
        // Re-stringify the parsed tree: only well-formed JSON with
        // the shape we just checked reaches the provider.
        val normalised = JsonValue.Obj(
            LinkedHashMap(obj.entries).apply {
                put("type", JsonValue.Str("object"))
                if (!containsKey("properties")) {
                    put("properties", JsonValue.Obj())
                }
            },
        )
        return ParsedSchema(Json.stringify(normalised), argKeys, required)
    }

    private fun cleanDescription(raw: String?): String =
        raw.orEmpty()
            .filter { ch ->
                (ch >= ' ' || ch == '\n' || ch == '\t') &&
                    ch != '\u007F' && ch !in '\u200B'..'\u200F' &&
                    ch !in '\u202A'..'\u202E' &&
                    ch !in '\u2066'..'\u2069' && ch != '\uFEFF'
            }
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_DESCRIPTION_CHARS)
            .trim()
}

/**
 * One turn's MCP snapshot: the tools advertised for exactly this
 * (account, original user message) pair. Immutable — a later
 * refresh for another turn/message/account can never mutate what
 * this turn advertised, and dispatch validates against this
 * snapshot, never against the handler's live cache.
 */
data class McpSnapshot(
    val uid: String?,
    /** The user's original words, verbatim (never paraphrased). */
    val userMessage: String,
    val tools: List<McpAdvertisedTool>,
)

/**
 * Engine port for MCP tools (mirrors GoogleToolHandler's shape plus
 * an async refresh: declarations come from the site, so they cannot
 * be read synchronously per turn like connected-connector schemas).
 * The engine calls [refresh] once before advertising (CODER/GENERAL
 * only) with the user's original words, advertises exactly the
 * returned snapshot's tools, and dispatch goes through [execute]
 * with that same snapshot + words.
 */
interface McpToolHandler {
    /** Tools from the last snapshot, if still this account's. */
    fun advertised(): List<McpAdvertisedTool>

    /**
     * Snapshot declarations for [userMessage] (the user's original
     * words verbatim; "" = no relevance narrowing, the Connectors
     * status read). Never throws for a site/network failure: a
     * same-(account, message) cached snapshot may be returned
     * stale (labelled via [McpBridgeStatus]), anything else
     * snapshots zero tools rather than advertising another
     * message's relevance set.
     */
    suspend fun refresh(userMessage: String): McpSnapshot

    /**
     * Run one tool from [snapshot]. Refuses (NOT run) when the
     * name is outside the snapshot, the account changed since the
     * snapshot, or [userMessage] is not the snapshot's original
     * words. Single attempt, never auto-retried.
     */
    suspend fun execute(
        toolName: String,
        args: JsonValue.Obj,
        userMessage: String,
        snapshot: McpSnapshot,
    ): String
}

/**
 * Honest MCP status for the Connectors screen: what the last refresh
 * actually found, never a claim that MCP "is connected" when the
 * site returned nothing or could not be reached.
 */
object McpBridgeStatus {
    data class Snapshot(
        val toolCount: Int = 0,
        val serverIds: List<String> = emptyList(),
        val lastRefreshMs: Long = 0L,
        val lastError: String? = null,
        val signedIn: Boolean = false,
    )

    @Volatile
    var snapshot: Snapshot = Snapshot()
        private set

    internal fun update(next: Snapshot) {
        snapshot = next
    }

    /** One plain-words status line (Bengali first, like the cards). */
    fun statusLineBn(s: Snapshot = snapshot): String = when {
        !s.signedIn ->
            "সাইন ইন করা নেই — MCP টুল এখন পাওয়া যাবে না। " +
                "সাইন ইন করলে সাইটের MCP সার্ভারগুলো এখানে দেখা যাবে।"
        s.lastError != null && s.toolCount == 0 ->
            "সাইট থেকে MCP টুলের তালিকা আনা যায়নি (${s.lastError})। " +
                "এই মুহূর্তে কোনো MCP টুল চালু নেই; আবার চেষ্টা হবে পরের বার্তায়।"
        s.toolCount == 0 ->
            "সাইটে কোনো MCP সার্ভার চালু নেই, তাই এখন কোনো MCP টুল নেই। " +
                "সাইটের Keys → MCP Servers থেকে চালু করা যায়।"
        else ->
            "সাইটের মাধ্যমে ${s.toolCount}টি MCP টুল চালু আছে" +
                if (s.serverIds.isEmpty()) {
                    "।"
                } else {
                    " (${s.serverIds.joinToString(", ")})।"
                } +
                if (s.lastError != null) {
                    " শেষবার তালিকা হালনাগাদ করা যায়নি (${s.lastError}); " +
                        "আগের তালিকাই দেখানো হচ্ছে।"
                } else {
                    ""
                }
    }
}

/**
 * [McpToolHandler] over [SiteClient]. One shared instance per
 * process (Wiring) so the declaration cache survives across turns.
 * The cache holds ONE snapshot keyed by (uid, userMessage) exact:
 * the site relevance-narrows declarations by the user's words, so
 * a snapshot fetched for one message must never advertise for a
 * different message, and one account's tools must never advertise
 * (or dispatch) under another. Turns still dispatch against their
 * own immutable [McpSnapshot], so a cache overwrite mid-turn
 * changes nothing for a turn already running.
 */
class SiteMcpToolHandler(
    private val site: SiteClient,
    private val currentUid: () -> String?,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : McpToolHandler {

    @Volatile
    private var cache: McpSnapshot? = null

    @Volatile
    private var cacheAtMs: Long = 0L

    private val refreshMutex = Mutex()

    override fun advertised(): List<McpAdvertisedTool> {
        val snapshot = cache
        return if (snapshot != null && snapshot.uid != null &&
            snapshot.uid == currentUid()
        ) {
            snapshot.tools
        } else {
            emptyList()
        }
    }

    private fun cachedFor(
        uid: String,
        userMessage: String,
    ): McpSnapshot? = cache?.takeIf {
        it.uid == uid && it.userMessage == userMessage
    }

    override suspend fun refresh(
        userMessage: String,
    ): McpSnapshot {
        val uid = currentUid()
        if (uid == null) {
            cache = null
            cacheAtMs = 0L
            McpBridgeStatus.update(
                McpBridgeStatus.Snapshot(signedIn = false),
            )
            return McpSnapshot(null, userMessage, emptyList())
        }
        if (userMessage.length >
            SiteClient.MAX_MCP_USER_MESSAGE_CHARS
        ) {
            // Never truncate the user's words to fit: a cut could
            // change the site's explicit-ask verdict. No MCP this
            // turn, said plainly in the status line.
            McpBridgeStatus.update(
                McpBridgeStatus.Snapshot(
                    lastRefreshMs = cacheAtMs,
                    lastError = "message too long for MCP " +
                        "(${userMessage.length} chars)",
                    signedIn = true,
                ),
            )
            return McpSnapshot(uid, userMessage, emptyList())
        }
        cachedFor(uid, userMessage)?.let { snapshot ->
            if (nowMs() - cacheAtMs < CACHE_TTL_MS) return snapshot
        }
        return refreshMutex.withLock {
            // Re-check inside the lock: a concurrent turn may have
            // refreshed the same key (or the account may have
            // changed) meanwhile.
            val uidNow = currentUid()
                ?: return@withLock McpSnapshot(
                    null, userMessage, emptyList(),
                )
            if (uidNow != uid) {
                return@withLock McpSnapshot(
                    uidNow, userMessage, emptyList(),
                )
            }
            cachedFor(uidNow, userMessage)?.let { snapshot ->
                if (nowMs() - cacheAtMs < CACHE_TTL_MS) {
                    return@withLock snapshot
                }
            }
            try {
                val declarations = withTimeoutOrNull(LIST_TIMEOUT_MS) {
                    // expectedUid = the account captured for this
                    // snapshot: a switch before/during the token
                    // fetch refuses in SiteClient instead of
                    // listing under the new account.
                    site.mcpListTools(
                        userMessage, expectedUid = uidNow,
                    )
                } ?: throw SiteClient.SiteMcpException(
                    "timed out after ${LIST_TIMEOUT_MS / 1_000}s",
                )
                if (currentUid() != uidNow) {
                    // Account switched mid-fetch: snapshot nothing
                    // for either account from this response.
                    return@withLock McpSnapshot(
                        uidNow, userMessage, emptyList(),
                    )
                }
                val snapshot = McpSnapshot(
                    uid = uidNow,
                    userMessage = userMessage,
                    tools = McpDeclarations.convert(declarations)
                        .toList(),
                )
                cache = snapshot
                cacheAtMs = nowMs()
                McpBridgeStatus.update(
                    McpBridgeStatus.Snapshot(
                        toolCount = snapshot.tools.size,
                        serverIds = snapshot.tools
                            .map { it.serverId }.distinct().sorted(),
                        lastRefreshMs = cacheAtMs,
                        signedIn = true,
                    ),
                )
                snapshot
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Honest failure: a stale snapshot for the SAME
                // (account, message) may still advertise (labelled
                // stale in the status line); a different message's
                // relevance set never carries over.
                val stale = cachedFor(uidNow, userMessage)
                McpBridgeStatus.update(
                    McpBridgeStatus.Snapshot(
                        toolCount = stale?.tools?.size ?: 0,
                        serverIds = stale?.tools
                            ?.map { it.serverId }
                            ?.distinct()?.sorted().orEmpty(),
                        lastRefreshMs = cacheAtMs,
                        lastError = e.message?.take(120)
                            ?: e.javaClass.simpleName,
                        signedIn = true,
                    ),
                )
                stale ?: McpSnapshot(uidNow, userMessage, emptyList())
            }
        }
    }

    override suspend fun execute(
        toolName: String,
        args: JsonValue.Obj,
        userMessage: String,
        snapshot: McpSnapshot,
    ): String {
        val tool = snapshot.tools.firstOrNull { it.name == toolName }
            ?: throw IllegalStateException(
                "MCP tool $toolName is not available right now " +
                    "(not in this turn's MCP list for this " +
                    "account). It was NOT run.",
            )
        val snapshotUid = snapshot.uid
        if (snapshotUid == null || snapshotUid != currentUid()) {
            throw IllegalStateException(
                "The signed-in account changed since this turn's " +
                    "MCP list was fetched. MCP tool $toolName was " +
                    "NOT run.",
            )
        }
        if (userMessage != snapshot.userMessage) {
            // The site's explicit-ask gates judge the user's own
            // words: anything but the exact snapshot text (a model
            // paraphrase included) must not reach the call.
            throw IllegalStateException(
                "MCP tool $toolName was NOT run: the call must " +
                    "carry the user's original words for this " +
                    "turn, unchanged.",
            )
        }
        // Args JSON cap mirrors the site's 64 KB refusal, checked
        // before the call so an oversize call never leaves.
        val argsJson = Json.stringify(args)
        require(argsJson.length <= MAX_ARGS_JSON_CHARS) {
            "MCP arguments too large (${argsJson.length} chars, " +
                "max $MAX_ARGS_JSON_CHARS); the call was NOT run."
        }
        // Exactly one attempt, namespaced name + original words.
        // No retry here, no retry in SiteClient: a write may
        // already have landed server-side. expectedUid binds the
        // call to the snapshot's account inside SiteClient too,
        // so a switch after the check above still cannot send
        // it under the new account.
        return site.mcpCallTool(
            tool.name, argsJson, userMessage,
            expectedUid = snapshotUid,
        )
    }

    companion object {
        /** Snapshot cache lifetime for one (account, message). */
        const val CACHE_TTL_MS = 5L * 60L * 1_000L

        /** List deadline (Render wake + server spawn headroom). */
        const val LIST_TIMEOUT_MS = 45_000L

        /** Site parity: MCP_MAX_ARGS_JSON_CHARS. */
        const val MAX_ARGS_JSON_CHARS = 65_536
    }
}

/**
 * Destructive-MCP confirmation-card detail (Bengali, like every
 * delete card). Argument values are previewed capped +
 * control-stripped, and when the preview does NOT show everything
 * (more than [MAX_PREVIEW_ARGS] arguments, or a key/value longer
 * than its preview cap) the card says so explicitly, with the
 * full argument count, total size and hash — approving a
 * destructive call must never rest on a silently truncated
 * preview. The caller secret-redacts the whole detail.
 */
object McpCardDetail {

    const val MAX_PREVIEW_ARGS = 12
    const val MAX_PREVIEW_KEY_CHARS = 64
    const val MAX_PREVIEW_VALUE_CHARS = 120

    fun detail(tool: McpAdvertisedTool, args: JsonValue.Obj): String {
        val entries = args.entries.entries.toList()
        var truncated = entries.size > MAX_PREVIEW_ARGS
        val argPreview = entries.take(MAX_PREVIEW_ARGS)
            .joinToString(", ") { (key, value) ->
                val text = value.asStringOrNull()
                    ?: Json.stringify(value)
                if (key.length > MAX_PREVIEW_KEY_CHARS ||
                    text.length > MAX_PREVIEW_VALUE_CHARS
                ) {
                    truncated = true
                }
                AgentToolPolicy.cardField(
                    key, MAX_PREVIEW_KEY_CHARS,
                ) + "=" + AgentToolPolicy.cardField(
                    text, MAX_PREVIEW_VALUE_CHARS,
                )
            }
        val argsJson = Json.stringify(args)
        return buildString {
            append("এই ধ্বংসাত্মক MCP কাজটি করা হবে: ")
            append(tool.serverId)
            append(" সার্ভারের ")
            append(tool.toolName)
            append(" টুল")
            if (argPreview.isBlank()) {
                append("।")
            } else {
                append(" (")
                append(argPreview)
                append(")।")
            }
            if (truncated) {
                append(
                    " সতর্কতা: আর্গুমেন্টের প্রিভিউ ছোট করে " +
                        "দেখানো হয়েছে — মোট ${entries.size}টি " +
                        "আর্গুমেন্ট, প্রথম ${MAX_PREVIEW_ARGS}টি ও " +
                        "প্রতিটির প্রথম " +
                        "$MAX_PREVIEW_VALUE_CHARS অক্ষর পর্যন্ত; " +
                        "পুরো আর্গুমেন্ট (${argsJson.length} " +
                        "অক্ষর, sha256 " +
                        AgentToolPolicy.hashText(argsJson)
                            .take(12) +
                        ") এই কার্ডে দেখা যাচ্ছে না।",
                )
            }
            append(
                " এটি ফেরানো নাও যেতে পারে — নিশ্চিত হলেই " +
                    "অনুমতি দিন।",
            )
        }
    }
}
