package com.farid.websitebuilder.chat

import com.farid.websitebuilder.auth.SiteClient
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.net.ToolDef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/**
 * App MCP bridge (slice S7): the site's MCP servers (GitHub, Supabase,
 * Context7, Sequential Thinking, Stripe, Sentry, Search Console,
 * Railway, Gemini Docs — server/mcp/ on the site) exposed to the
 * app agent through the site's bridge endpoints
 * ([SiteClient.mcpListTools] /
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
 * One server's explicit classification spec. [knownTools] is
 * exactly read + write; anything else the site lists for this
 * server is unclassified. [destructiveTools] must be a subset
 * of [writeTools]; [neverAdvertised] a subset of known.
 */
data class McpServerAllowlist(
    val serverId: String,
    val readTools: Set<String>,
    val writeTools: Set<String>,
    val destructiveTools: Set<String> = emptySet(),
    val neverAdvertised: Set<String> = emptySet(),
) {
    val knownTools: Set<String> get() = readTools + writeTools
}

/**
 * Local classification allowlist. Ported from the site's
 * server/mcp/knownTools.ts (KNOWN_MCP_TOOLS / WRITE_MCP_TOOLS) plus
 * the Railway destructive list (server/mcp/servers/railway.ts).
 * Keep in sync deliberately: a tool missing here is not advertised.
 */
object McpClassification {

    /**
     * THE extensible registry (audit pass-2): adding a site MCP
     * server (the MCP-5 pattern — Stripe/Sentry/Search Console/
     * Railway were added exactly this way) is ONE entry here,
     * with every tool classified EXPLICITLY as read, write or
     * destructive (destructive is a subset of write). There is
     * no default class: a tool listed nowhere, a server listed
     * nowhere, a tool listed as both read and write/destructive,
     * or a read tool with a delete_/remove_ name shape is
     * UNCLASSIFIED and never advertised (fail-closed — see
     * [classify] and [allowlistProblems]). A known tool name on
     * an unknown server inherits nothing.
     */
    val SERVERS: List<McpServerAllowlist> = listOf(
        McpServerAllowlist(
            serverId = "github",
            readTools = setOf(
                "get_file_contents", "get_issue", "get_pull_request",
                "get_pull_request_comments", "get_pull_request_files",
                "get_pull_request_reviews", "get_pull_request_status", "list_commits",
                "list_issues", "list_pull_requests", "search_code", "search_issues",
                "search_repositories", "search_users",
            ),
            writeTools = setOf(
                "add_issue_comment", "create_branch", "create_issue",
                "create_or_update_file", "create_pull_request",
                "create_pull_request_review", "create_repository", "fork_repository",
                "merge_pull_request", "push_files", "update_issue",
                "update_pull_request_branch",
            ),
            destructiveTools = setOf(
                "merge_pull_request",
            ),
            neverAdvertised = setOf(
                "create_repository", "fork_repository",
            ),
        ),
        McpServerAllowlist(
            serverId = "supabase",
            readTools = setOf(
                "confirm_cost", "generate_typescript_types", "get_advisors",
                "get_cost", "get_edge_function", "get_issues", "get_notebook",
                "get_organization", "get_project", "get_project_url",
                "get_publishable_keys", "list_branches", "list_edge_functions",
                "list_extensions", "list_migrations", "list_notebooks",
                "list_organizations", "list_projects", "list_tables", "query_logs",
                "search_docs",
            ),
            writeTools = setOf(
                "apply_migration", "create_branch", "create_notebook",
                "create_project", "delete_branch", "delete_feedback",
                "delete_notebook", "deploy_edge_function", "execute_sql",
                "merge_branch", "pause_project", "rebase_branch", "reset_branch",
                "restore_project", "run_notebook", "submit_feedback",
            ),
            destructiveTools = setOf(
                "apply_migration", "execute_sql", "merge_branch", "pause_project",
                "rebase_branch", "reset_branch", "restore_project", "run_notebook",
            ),
        ),
        McpServerAllowlist(
            serverId = "context7",
            readTools = setOf(
                "resolve-library-id", "query-docs",
            ),
            writeTools = emptySet(),
        ),
        McpServerAllowlist(
            serverId = "sequential-thinking",
            readTools = setOf(
                "sequentialthinking",
            ),
            writeTools = emptySet(),
        ),
        McpServerAllowlist(
            serverId = "stripe",
            readTools = setOf(
                "stripe_api_search", "stripe_api_details", "stripe_api_read",
                "get_stripe_account_info", "stripe_analytics",
                "stripe_directory_search", "get_balance_summary",
                "search_stripe_documentation", "stripe_implementation_planner",
            ),
            writeTools = setOf(
                "stripe_api_write", "atlas_company_formation", "convert_currency",
                "send_money", "setup_recipient", "transfer_money",
                "send_stripe_feedback",
            ),
            destructiveTools = setOf(
                "atlas_company_formation", "convert_currency", "send_money",
                "setup_recipient", "stripe_api_write", "transfer_money",
            ),
        ),
        McpServerAllowlist(
            serverId = "sentry",
            readTools = setOf(
                "find_alert_rules", "find_dashboards", "find_dropped_events",
                "find_metric_monitors", "find_monitors", "find_organizations",
                "find_project_members", "find_projects", "find_related_issues",
                "find_releases", "find_teams", "find_uptime_monitors",
                "get_agent_conversation_details", "get_alert_options",
                "get_alert_rule", "get_dashboard_details", "get_doc",
                "get_event_attachment", "get_event_stacktrace", "get_issue_activity",
                "get_issue_breadcrumbs", "get_issue_details", "get_issue_tag_values",
                "get_issue_user_reports", "get_latest_base_snapshot",
                "get_metric_monitor_details", "get_monitor_details", "get_profile",
                "get_profile_details", "get_release_details", "get_replay_details",
                "get_sentry_mcp_info", "get_sentry_resource", "get_snapshot",
                "get_snapshot_image", "get_span_details", "get_trace_details",
                "get_uptime_monitor_details", "render_issue_chart",
                "render_sentry_chart", "search_agent_conversations",
                "search_attributes", "search_docs", "search_errors",
                "search_issue_events", "search_issues", "search_logs",
                "search_metrics", "search_profiles", "search_replays", "search_traces",
                "whoami",
            ),
            writeTools = setOf(
                "onboarding_status_update", "submit_feedback_to_sentry_team",
                "add_issue_note", "add_team_to_project", "analyze_issue_with_seer",
                "approve_snapshot", "create_alert_rule", "create_dsn",
                "create_metric_monitor", "create_monitor", "create_project",
                "create_team", "create_uptime_monitor", "delete_alert_rule",
                "delete_metric_monitor", "delete_monitor_environment",
                "delete_uptime_monitor", "find_dsns", "link_issue",
                "remove_team_from_project", "unlink_issue", "update_alert_rule",
                "update_dsn", "update_issue", "update_metric_monitor",
                "update_project", "update_uptime_monitor",
            ),
            neverAdvertised = setOf(
                "onboarding_status_update", "submit_feedback_to_sentry_team",
                "add_issue_note", "add_team_to_project", "analyze_issue_with_seer",
                "approve_snapshot", "create_alert_rule", "create_dsn",
                "create_metric_monitor", "create_monitor", "create_project",
                "create_team", "create_uptime_monitor", "delete_alert_rule",
                "delete_metric_monitor", "delete_monitor_environment",
                "delete_uptime_monitor", "find_dsns", "link_issue",
                "remove_team_from_project", "unlink_issue", "update_alert_rule",
                "update_dsn", "update_issue", "update_metric_monitor",
                "update_project", "update_uptime_monitor",
            ),
        ),
        McpServerAllowlist(
            serverId = "search-console",
            readTools = setOf(
                "gsc_list_sites", "gsc_get_site", "gsc_health_check",
                "gsc_query_search_analytics", "gsc_inspect_url",
                "gsc_bulk_inspect_urls", "gsc_list_sitemaps", "gsc_get_sitemap",
                "gsc_get_sitemap_health", "gsc_compare_search_types",
                "gsc_get_data_freshness", "gsc_monitor_indexation_freshness",
                "gsc_track_sitemap_deltas", "gsc_analyze_search_appearance_trends",
                "gsc_plan_large_site_sampling", "gsc_indexation_watchlist",
                "gsc_find_losses_gains", "gsc_cluster_queries",
                "gsc_detect_cannibalization", "gsc_validate_query",
            ),
            writeTools = emptySet(),
        ),
        McpServerAllowlist(
            serverId = "railway",
            readTools = setOf(
                "docs_fetch", "docs_search", "domain_status", "environment_status",
                "get_logs", "get_service_config", "get_tcp_proxy", "http_error_rate",
                "http_requests", "http_response_time", "list_deployments",
                "list_domains", "list_projects", "list_services", "list_tcp_proxies",
                "list_variables", "list_workspaces", "private_network_status",
                "search_templates", "service_metrics", "whoami",
            ),
            writeTools = setOf(
                "add_reference_variable", "connect_service_source", "create_bucket",
                "create_environment", "create_project", "create_service",
                "create_tcp_proxy", "create_volume", "delete_domain", "deploy",
                "deploy_template", "disconnect_service_source", "generate_domain",
                "link_environment", "link_service", "private_network_update",
                "remove_bucket", "remove_service", "remove_tcp_proxy", "remove_volume",
                "retry_domain_certificate", "scale_service", "set_variables",
                "update_domain", "update_service", "update_volume",
            ),
            destructiveTools = setOf(
                "delete_domain", "deploy", "deploy_template",
                "disconnect_service_source", "remove_bucket", "remove_service",
                "remove_tcp_proxy", "remove_volume", "scale_service", "set_variables",
                "update_service",
            ),
        ),
        McpServerAllowlist(
            // Gemini API documentation search/read, served by the
            // site worker from https://gemini-api-docs-mcp.dev.
            // Read-only by design: no write tools exist to
            // classify, and any future upstream tool stays
            // UNCLASSIFIED until added here deliberately.
            serverId = "gemini-docs",
            readTools = setOf(
                "gemini_search_docs", "gemini_get_doc",
            ),
            writeTools = emptySet(),
        ),
    )

    /** Derived views kept for existing callers/tests. */
    val KNOWN_TOOLS: Map<String, Set<String>> =
        SERVERS.associate { it.serverId to it.knownTools }

    val WRITE_TOOLS: Map<String, Set<String>> =
        SERVERS.associate { it.serverId to it.writeTools }
            .filterValues { it.isNotEmpty() }

    val DESTRUCTIVE_TOOLS: Map<String, Set<String>> =
        SERVERS.associate { it.serverId to it.destructiveTools }
            .filterValues { it.isNotEmpty() }

    /**
     * Known but never advertised, because the site ALWAYS
     * refuses them at call time — advertising one would break
     * advertised == dispatchable (github create/fork repository:
     * no allow-listed destination; every Sentry write: no write
     * opt-in on the site). Declared per server in [SERVERS].
     */
    val NEVER_ADVERTISED: Set<Pair<String, String>> =
        SERVERS.flatMap { spec ->
            spec.neverAdvertised.map { spec.serverId to it }
        }.toSet()

    /** Classify one (server, tool); unknown = UNCLASSIFIED. */
    fun classify(serverId: String, toolName: String): McpToolClass =
        classify(SERVERS, serverId, toolName)

    /**
     * Fail-closed classification against an explicit registry:
     * unknown server, unknown tool, a duplicated server spec,
     * a tool claimed as both read and write/destructive, or a
     * delete_/remove_-shaped tool claimed as read all yield
     * UNCLASSIFIED — a mis-written new-server entry can only
     * hide tools, never silently downgrade a write to a
     * card-free read.
     */
    internal fun classify(
        servers: List<McpServerAllowlist>,
        serverId: String,
        toolName: String,
    ): McpToolClass {
        val specs = servers.filter { it.serverId == serverId }
        if (specs.size != 1) return McpToolClass.UNCLASSIFIED
        val spec = specs.single()
        val inRead = toolName in spec.readTools
        val inWrite = toolName in spec.writeTools
        val inDestructive = toolName in spec.destructiveTools
        if (!inRead && !inWrite) return McpToolClass.UNCLASSIFIED
        if (inRead && (inWrite || inDestructive)) {
            return McpToolClass.UNCLASSIFIED
        }
        val destructiveShape = toolName.startsWith("delete_") ||
            toolName.startsWith("remove_")
        if (inRead && destructiveShape) {
            return McpToolClass.UNCLASSIFIED
        }
        if (inDestructive || (inWrite && destructiveShape)) {
            return McpToolClass.DESTRUCTIVE
        }
        return if (inWrite) McpToolClass.WRITE else McpToolClass.READ
    }

    /**
     * Registry self-check for whoever adds the next server:
     * every spec problem that would make classification
     * ambiguous or a declaration name collide. The shipped
     * [SERVERS] must return empty (unit-tested); a new entry
     * that introduces a problem also fails closed at runtime
     * via [classify] / [BY_DECLARATION_NAME].
     */
    internal fun allowlistProblems(
        servers: List<McpServerAllowlist> = SERVERS,
    ): List<String> {
        val problems = mutableListOf<String>()
        servers.groupBy { it.serverId }
            .filterValues { it.size > 1 }
            .keys.forEach { problems += "duplicate server: $it" }
        for (spec in servers) {
            val overlap = spec.readTools intersect
                (spec.writeTools + spec.destructiveTools)
            overlap.forEach {
                problems += "${spec.serverId}/$it: read and write"
            }
            (spec.destructiveTools - spec.writeTools).forEach {
                problems += "${spec.serverId}/$it: " +
                    "destructive but not write"
            }
            (spec.neverAdvertised - spec.knownTools).forEach {
                problems += "${spec.serverId}/$it: " +
                    "neverAdvertised but not known"
            }
            spec.readTools.filter {
                it.startsWith("delete_") || it.startsWith("remove_")
            }.forEach {
                problems += "${spec.serverId}/$it: " +
                    "destructive shape classified read"
            }
        }
        declarationNameCollisions(servers).forEach {
            problems += "declaration name collision: $it"
        }
        return problems
    }

    internal fun declarationNameCollisions(
        servers: List<McpServerAllowlist>,
    ): Set<String> = servers
        .flatMap { spec ->
            spec.knownTools.map { toolName ->
                McpDeclarations.modelName(spec.serverId, toolName) to
                    (spec.serverId to toolName)
            }
        }
        .groupBy({ it.first }, { it.second })
        .filterValues { it.distinct().size > 1 }
        .keys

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
        SERVERS.flatMap { spec ->
            spec.knownTools.map { toolName ->
                McpDeclarations.modelName(spec.serverId, toolName) to
                    (spec.serverId to toolName)
            }
        }.groupBy({ it.first }, { it.second })
            // Fail-closed on collision: if a future server's
            // sanitised name collides with an existing tool's,
            // NEITHER identity may claim the name (the old
            // toMap() silently let the last entry win).
            .filterValues { it.distinct().size == 1 }
            .mapValues { it.value.first() }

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
     * status read). Never throws for a site/network failure and
     * never blocks a turn on a slow list fetch: the tool cache is
     * keyed by ACCOUNT only (fetched un-narrowed), a stale cache
     * is returned immediately while a background refresh runs,
     * and a cold cache waits only a short foreground budget
     * before snapshotting zero tools for this turn (the fetch
     * continues in the background for the next). The returned
     * snapshot still binds THIS turn's exact words for dispatch.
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
 *
 * Audit pass-2 cache shape: the cache is keyed by ACCOUNT only,
 * NOT by the exact user message. The old (uid, userMessage) key
 * missed on virtually every turn (each message is new), so every
 * CODER/GENERAL turn blocked on a list fetch with a 45 s timeout
 * before the model was even called. Now the list is fetched
 * UN-narrowed (`userMessage = ""`, the site's no-narrowing read)
 * once per account and reused across messages; each turn's
 * [McpSnapshot] still binds that turn's exact original words,
 * and dispatch sends those exact words, so the site's
 * explicit-ask gates judge the real turn text exactly as
 * before. Advertising the account's full classified set instead
 * of a relevance-narrowed subset is safe: classification is
 * local/fail-closed and every call is still gated server-side.
 *
 * Latency: fresh cache (< [CACHE_TTL_MS]) returns at once; stale
 * cache (up to [STALE_MAX_MS]) returns at once and refreshes in
 * the background (stale-while-revalidate, single-flight); a cold
 * cache waits at most [FOREGROUND_TIMEOUT_MS] in the turn while
 * the fetch itself may run to [LIST_TIMEOUT_MS] in the
 * background for the next turn. One account's tools never
 * advertise or dispatch under another, and a fetch that lands
 * after an account switch is discarded.
 */
class SiteMcpToolHandler(
    private val site: SiteClient,
    private val currentUid: () -> String?,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val backgroundScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val foregroundTimeoutMs: Long = FOREGROUND_TIMEOUT_MS,
) : McpToolHandler {

    /** Account-keyed tool cache (never message-keyed). */
    private data class CachedTools(
        val uid: String,
        val tools: List<McpAdvertisedTool>,
        val atMs: Long,
    )

    @Volatile
    private var cache: CachedTools? = null

    /** Single-flight background fetch, with its account. */
    private val fetchLock = Any()
    private var inFlight: Pair<String, Deferred<CachedTools?>>? = null

    override fun advertised(): List<McpAdvertisedTool> {
        val cached = cache
        return if (cached != null && cached.uid == currentUid() &&
            nowMs() - cached.atMs < STALE_MAX_MS
        ) {
            cached.tools
        } else {
            emptyList()
        }
    }

    private fun cachedFor(uid: String): CachedTools? =
        cache?.takeIf {
            it.uid == uid && nowMs() - it.atMs < STALE_MAX_MS
        }

    override suspend fun refresh(
        userMessage: String,
    ): McpSnapshot {
        val uid = currentUid()
        if (uid == null) {
            cache = null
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
            // turn, said plainly in the status line. (The account
            // cache itself stays valid for other turns.)
            McpBridgeStatus.update(
                McpBridgeStatus.Snapshot(
                    lastRefreshMs = cache?.atMs ?: 0L,
                    lastError = "message too long for MCP " +
                        "(${userMessage.length} chars)",
                    signedIn = true,
                ),
            )
            return McpSnapshot(uid, userMessage, emptyList())
        }
        cachedFor(uid)?.let { cached ->
            if (nowMs() - cached.atMs >= CACHE_TTL_MS) {
                // Stale-while-revalidate: this turn advertises the
                // stale set now; the refresh lands for the next.
                ensureFetch(uid)
            }
            return McpSnapshot(uid, userMessage, cached.tools)
        }
        // Cold cache: short foreground wait only. The fetch runs
        // in the background scope, so a foreground timeout (or
        // the turn being cancelled) does not kill it — it still
        // populates the cache for the next turn.
        val fetched = try {
            withTimeoutOrNull(foregroundTimeoutMs) {
                ensureFetch(uid).await()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (currentUid() != uid) {
            return McpSnapshot(uid, userMessage, emptyList())
        }
        val tools = fetched?.takeIf { it.uid == uid }?.tools
            ?: cachedFor(uid)?.tools
            ?: emptyList()
        return McpSnapshot(uid, userMessage, tools)
    }

    /** Start (or join) the single background fetch for [uid]. */
    private fun ensureFetch(uid: String): Deferred<CachedTools?> =
        synchronized(fetchLock) {
            val existing = inFlight
            if (existing != null && existing.first == uid &&
                existing.second.isActive
            ) {
                return@synchronized existing.second
            }
            val deferred = backgroundScope.async { fetch(uid) }
            inFlight = uid to deferred
            deferred
        }

    /**
     * One un-narrowed list fetch for [uid]. Returns the new
     * cache entry, or null on failure/account switch (status
     * updated honestly either way; a stale same-account cache
     * keeps advertising, labelled via [McpBridgeStatus]).
     */
    private suspend fun fetch(uid: String): CachedTools? {
        return try {
            val declarations = withTimeoutOrNull(LIST_TIMEOUT_MS) {
                // "" = no relevance narrowing: the account's full
                // classified set, reusable across messages.
                // expectedUid binds the fetch to this account: a
                // switch before/during the token fetch refuses in
                // SiteClient instead of listing under the new one.
                site.mcpListTools("", expectedUid = uid)
            } ?: throw SiteClient.SiteMcpException(
                "timed out after ${LIST_TIMEOUT_MS / 1_000}s",
            )
            if (currentUid() != uid) {
                // Account switched mid-fetch: cache nothing for
                // either account from this response, and do not
                // leave the status line claiming the old
                // account's tools under the new account.
                McpBridgeStatus.update(
                    McpBridgeStatus.Snapshot(
                        lastError = "account changed during MCP " +
                            "tool list fetch",
                        signedIn = currentUid() != null,
                    ),
                )
                return null
            }
            val fresh = CachedTools(
                uid = uid,
                tools = McpDeclarations.convert(declarations)
                    .toList(),
                atMs = nowMs(),
            )
            cache = fresh
            McpBridgeStatus.update(
                McpBridgeStatus.Snapshot(
                    toolCount = fresh.tools.size,
                    serverIds = fresh.tools
                        .map { it.serverId }.distinct().sorted(),
                    lastRefreshMs = fresh.atMs,
                    signedIn = true,
                ),
            )
            fresh
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val activeUid = currentUid()
            if (activeUid != null &&
                (activeUid == uid || e is SiteClient.SiteMcpException)
            ) {
                val stale = cachedFor(activeUid)
                McpBridgeStatus.update(
                    McpBridgeStatus.Snapshot(
                        toolCount = stale?.tools?.size ?: 0,
                        serverIds = stale?.tools
                            ?.map { it.serverId }
                            ?.distinct()?.sorted().orEmpty(),
                        lastRefreshMs = stale?.atMs ?: 0L,
                        lastError = e.message?.take(120)
                            ?: e.javaClass.simpleName,
                        signedIn = true,
                    ),
                )
            } else {
                // Account switched mid-fetch (SiteClient refuses
                // with "account changed"): record the refusal
                // honestly instead of leaving the previous
                // account's tool count/error state in place.
                McpBridgeStatus.update(
                    McpBridgeStatus.Snapshot(
                        lastError = e.message?.take(120)
                            ?: e.javaClass.simpleName,
                        signedIn = currentUid() != null,
                    ),
                )
            }
            null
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
        /** Fresh-cache lifetime for one account's tool list. */
        const val CACHE_TTL_MS = 5L * 60L * 1_000L

        /** Oldest stale cache still advertised while refreshing. */
        const val STALE_MAX_MS = 60L * 60L * 1_000L

        /**
         * How long a cold-cache turn waits in the foreground.
         * The fetch continues in the background past this.
         */
        const val FOREGROUND_TIMEOUT_MS = 8_000L

        /** Background list deadline (was a 45 s in-turn block). */
        const val LIST_TIMEOUT_MS = 20_000L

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

/**
 * Bengali approval-card labels for destructive MCP / payment
 * actions. A merge, deploy, SQL run or Stripe transfer is NOT a
 * delete, so the generic delete title/button must never label
 * it: the user approves what the card actually says. Returns
 * null for non-MCP, non-payment tools so callers keep their
 * exact delete/move/cancel wording. Detection reads the tool
 * name AND the (secret-redacted) detail text, because some
 * paths surface only the detail (server id + tool name in
 * [McpCardDetail.detail]).
 */
object McpApprovalLabels {

    private val PAYMENT_KEYWORDS = listOf(
        "stripe", "payment", "transfer_money", "setup_recipient",
        "convert_currency", "পেমেন্ট", "টাকা পাঠা", "টাকা পাঠানো",
    )

    private fun isMcp(toolName: String, detail: String): Boolean =
        toolName.startsWith("mcp_") || detail.contains("MCP")

    private fun isPayment(toolName: String, detail: String): Boolean {
        val haystack = (toolName + "\n" + detail).lowercase()
        return PAYMENT_KEYWORDS.any { it in haystack }
    }

    /** Card title, or null when this is not MCP/payment. */
    fun title(toolName: String, detail: String): String? = when {
        isPayment(toolName, detail) ->
            "পেমেন্ট/টাকা-সংক্রান্ত কাজে অনুমতি দেবেন?"
        isMcp(toolName, detail) ->
            "এই MCP কাজটি করতে অনুমতি দেবেন?"
        else -> null
    }

    /** Approve-button label, or null when not MCP/payment. */
    fun approveLabel(toolName: String, detail: String): String? =
        if (title(toolName, detail) != null) {
            "হ্যাঁ, অনুমতি দিলাম"
        } else {
            null
        }
}
