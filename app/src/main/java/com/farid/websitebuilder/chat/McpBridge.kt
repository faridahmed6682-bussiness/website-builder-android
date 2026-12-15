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
 *    server/mcp/knownTools.ts. A declaration the site returns that is
 *    not in [McpClassification.KNOWN_TOOLS] is UNCLASSIFIED and is
 *    never advertised — whatever classification/description the
 *    server claims for it. A new upstream tool stays invisible in
 *    the app until this list is updated deliberately.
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
     * Known but never advertised: the site always refuses
     * `create_repository` (it names no existing repo, so it can
     * never be allow-listed) — advertising it would break
     * advertised == dispatchable.
     */
    val NEVER_ADVERTISED: Set<Pair<String, String>> = setOf(
        "github" to "create_repository",
    )

    /**
     * Destructive beyond the delete/remove name shape: Railway's
     * destructive list verbatim, plus calls that destroy/merge/move
     * money or run arbitrary SQL/migrations. Only these (and
     * delete-/remove- prefixed known tools) raise the Bengali card.
     */
    val DESTRUCTIVE_TOOLS: Map<String, Set<String>> = mapOf(
        "github" to setOf("merge_pull_request"),
        "supabase" to setOf(
            "apply_migration", "execute_sql", "pause_project",
            "reset_branch", "restore_project", "run_notebook",
        ),
        "stripe" to setOf(
            "send_money", "transfer_money", "stripe_api_write",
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
}

/**
 * Declaration -> ToolDef conversion with hard caps. Server text is
 * untrusted: descriptions are control-stripped and capped, schemas
 * must be a JSON object schema within the size cap or the tool is
 * dropped (never advertised with a schema we could not validate).
 */
object McpDeclarations {

    /** Prompt budget: at most this many MCP tools per turn. */
    const val MAX_ADVERTISED = 64
    const val MAX_DESCRIPTION_CHARS = 500
    const val MAX_SCHEMA_CHARS = 8_192
    const val MAX_ARG_KEYS = 64

    private val NAME_RE = Regex("^[A-Za-z0-9_]{1,128}$")

    /** `mcp_<server>_<tool>`, non [A-Za-z0-9_] folded to `_`. */
    fun modelName(serverId: String, toolName: String): String =
        "mcp_" + serverId.replace(Regex("[^A-Za-z0-9_]"), "_") +
            "_" + toolName.replace(Regex("[^A-Za-z0-9_]"), "_")

    fun isMcpName(name: String): Boolean = name.startsWith("mcp_")

    /**
     * Convert raw site declarations. Unclassified, never-advertised,
     * malformed-schema and name-colliding entries are dropped;
     * order is the site's order, capped at [MAX_ADVERTISED].
     */
    fun convert(
        declarations: List<SiteClient.McpDeclaration>,
    ): List<McpAdvertisedTool> {
        val out = ArrayList<McpAdvertisedTool>()
        val seen = HashSet<String>()
        for (decl in declarations) {
            if (out.size >= MAX_ADVERTISED) break
            val serverId = decl.serverId.trim()
            val toolName = decl.toolName.trim()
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
 * Engine port for MCP tools (mirrors GoogleToolHandler's shape plus
 * an async refresh: declarations come from the site, so they cannot
 * be read synchronously per turn like connected-connector schemas).
 * The engine calls [refresh] once before advertising (CODER/GENERAL
 * only), then advertises exactly [advertised]; dispatch goes through
 * [execute], which must refuse any name not currently advertised.
 */
interface McpToolHandler {
    /** Tools advertised right now (last successful refresh). */
    fun advertised(): List<McpAdvertisedTool>

    /**
     * Refresh declarations if stale. Never throws for a site/network
     * failure: it keeps (or clears, on account change) the cached set
     * and reports status honestly via [McpBridgeStatus].
     */
    suspend fun refresh()

    /** Run one advertised tool. Single attempt, never auto-retried. */
    suspend fun execute(toolName: String, args: JsonValue.Obj): String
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
 * process (Wiring) so the declaration cache survives across turns;
 * the cache is keyed to the signed-in uid and dropped the moment
 * the account changes, so one account's MCP tools never advertise
 * (or dispatch) under another.
 */
class SiteMcpToolHandler(
    private val site: SiteClient,
    private val currentUid: () -> String?,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : McpToolHandler {

    @Volatile
    private var cache: List<McpAdvertisedTool> = emptyList()

    @Volatile
    private var cacheUid: String? = null

    @Volatile
    private var cacheAtMs: Long = 0L

    private val refreshMutex = Mutex()

    override fun advertised(): List<McpAdvertisedTool> =
        if (cacheUid != null && cacheUid == currentUid()) {
            cache
        } else {
            emptyList()
        }

    override suspend fun refresh() {
        val uid = currentUid()
        if (uid == null) {
            cache = emptyList()
            cacheUid = null
            cacheAtMs = 0L
            McpBridgeStatus.update(
                McpBridgeStatus.Snapshot(signedIn = false),
            )
            return
        }
        if (cacheUid == uid && nowMs() - cacheAtMs < CACHE_TTL_MS) {
            return
        }
        refreshMutex.withLock {
            // Re-check inside the lock: a concurrent turn may have
            // refreshed (or the account may have changed) meanwhile.
            val uidNow = currentUid() ?: return
            if (cacheUid == uidNow &&
                nowMs() - cacheAtMs < CACHE_TTL_MS
            ) {
                return
            }
            try {
                val declarations = withTimeoutOrNull(LIST_TIMEOUT_MS) {
                    site.mcpListTools()
                } ?: throw SiteClient.SiteMcpException(
                    "timed out after ${LIST_TIMEOUT_MS / 1_000}s",
                )
                if (currentUid() != uidNow) return // account switched
                val converted = McpDeclarations.convert(declarations)
                cache = converted
                cacheUid = uidNow
                cacheAtMs = nowMs()
                McpBridgeStatus.update(
                    McpBridgeStatus.Snapshot(
                        toolCount = converted.size,
                        serverIds = converted.map { it.serverId }
                            .distinct().sorted(),
                        lastRefreshMs = cacheAtMs,
                        signedIn = true,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Honest failure: keep a same-account cache if we
                // have one (labelled stale in the status line),
                // otherwise advertise nothing this turn.
                if (cacheUid != uidNow) {
                    cache = emptyList()
                    cacheUid = null
                    cacheAtMs = 0L
                }
                McpBridgeStatus.update(
                    McpBridgeStatus.Snapshot(
                        toolCount = advertised().size,
                        serverIds = advertised().map { it.serverId }
                            .distinct().sorted(),
                        lastRefreshMs = cacheAtMs,
                        lastError = e.message?.take(120)
                            ?: e.javaClass.simpleName,
                        signedIn = true,
                    ),
                )
            }
        }
    }

    override suspend fun execute(
        toolName: String,
        args: JsonValue.Obj,
    ): String {
        val tool = advertised().firstOrNull { it.name == toolName }
            ?: throw IllegalStateException(
                "MCP tool $toolName is not available right now " +
                    "(not in the site's current MCP list for this " +
                    "account). It was NOT run.",
            )
        // Args JSON cap mirrors the site's 64 KB refusal, checked
        // before the call so an oversize call never leaves.
        val argsJson = Json.stringify(args)
        require(argsJson.length <= MAX_ARGS_JSON_CHARS) {
            "MCP arguments too large (${argsJson.length} chars, " +
                "max $MAX_ARGS_JSON_CHARS); the call was NOT run."
        }
        // Exactly one attempt. No retry here, no retry in
        // SiteClient: a write may already have landed server-side.
        return site.mcpCallTool(tool.serverId, tool.toolName, argsJson)
    }

    companion object {
        /** Declaration cache lifetime; refresh is one site call. */
        const val CACHE_TTL_MS = 5L * 60L * 1_000L

        /** List deadline (Render wake + server spawn headroom). */
        const val LIST_TIMEOUT_MS = 45_000L

        /** Site parity: MCP_MAX_ARGS_JSON_CHARS. */
        const val MAX_ARGS_JSON_CHARS = 65_536
    }
}
