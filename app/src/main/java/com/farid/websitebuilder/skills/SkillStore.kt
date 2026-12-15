package com.farid.websitebuilder.skills

import android.content.Context
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.JsonValue

/**
 * Loads the bundled skills from APK assets (parity fix H; full
 * website catalog).
 *
 * [openAsset] returns the text of one asset path, or null when it
 * cannot be read; production wiring passes an AssetManager reader
 * via [fromContext], unit tests pass a map.
 *
 * Efficiency with 600+ bundled skills: only the generated catalog
 * asset (one TSV row per skill: id, description, triggers) is
 * parsed once and cached for listing/search/trigger matching.
 * Skill bodies are never loaded en masse — [read] opens exactly
 * the one SKILL.md asked for and does not cache it. If the catalog
 * asset is missing or carries nothing beyond the core skills, the
 * store falls back to parsing just the 5 core skills, so a broken
 * bundle degrades to the old behaviour instead of no skills; that
 * fallback is never cached, so a transient read failure cannot
 * pin the store to 5 skills for the life of the process.
 */
class SkillStore(
    private val openAsset: (String) -> String?,
) {

    @Volatile
    private var cache: List<SkillMeta>? = null

    private fun loadMetas(): List<SkillMeta> {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val catalog = runCatching {
                openAsset(SkillCatalog.CATALOG_PATH)
            }.getOrNull()?.let { SkillCatalog.parseCatalog(it) }
                .orEmpty()
            val merged = mergeWithCore(catalog)
            if (merged.size > SkillCatalog.CORE_IDS.size) {
                // Only a real catalog load is cached. Caching the
                // core-only fallback (or an empty list) would pin
                // a transient asset-read failure for the whole
                // process: every later list/read would keep
                // failing even though the assets are fine. The
                // fallback is 5 small files, cheap to retry.
                cache = merged
                return merged
            }
            // Fallback: core skills only, parsed from their own
            // assets (pre-catalog behaviour). Not cached, above.
            return coreMetas()
        }
    }

    /**
     * Catalog metas with the core skills guaranteed first, in
     * core order. The old acceptance test demanded the catalog
     * literally start with the 5 core rows; one reordered,
     * duplicated-away or malformed core row rejected all 671
     * skills down to the 5-skill fallback. Now a missing core
     * row is filled from that skill's own SKILL.md, core rows
     * are moved to the front (trigger tie-breaks and the
     * unfiltered listing assume core first), and the rest keep
     * catalog order.
     */
    private fun mergeWithCore(
        catalog: List<SkillMeta>,
    ): List<SkillMeta> {
        if (catalog.isEmpty()) return emptyList()
        val byId = catalog.associateBy { it.id }
        val core = SkillCatalog.CORE_IDS.mapNotNull { id ->
            byId[id] ?: coreMeta(id)
        }
        val rest = catalog.filter {
            it.id !in SkillCatalog.CORE_IDS
        }
        return core + rest
    }

    private fun coreMeta(id: String): SkillMeta? {
        val text = runCatching {
            openAsset("skills/$id/SKILL.md")
        }.getOrNull() ?: return null
        return SkillCatalog.parse(id, text)?.meta
    }

    private fun coreMetas(): List<SkillMeta> =
        SkillCatalog.CORE_IDS.mapNotNull { coreMeta(it) }

    fun list(): List<SkillMeta> = loadMetas()

    /**
     * Load one skill by name (exact or unique-suffix id). The
     * body is served with website tool names rewritten to this
     * app's real ones (see [rewriteToolNames]) — the bundled
     * playbooks were written for the website's tool set, and a
     * body telling the model to call `view_file` /
     * `run_command` / `compile_applet` sends it after tools
     * that do not exist here.
     */
    fun read(rawName: String): Skill? {
        val id = SkillCatalog.resolveId(rawName, loadMetas())
            ?: return null
        val text = runCatching {
            openAsset("skills/$id/SKILL.md")
        }.getOrNull() ?: return null
        val skill = SkillCatalog.parse(id, text) ?: return null
        return skill.copy(body = rewriteToolNames(skill.body))
    }

    /**
     * `list_skills` tool result. Never dumps the whole catalog:
     * with no [query] it shows only the core skills and how to
     * search; with a query it shows the ranked
     * matches, capped at [MAX_LISTED]. Either way the total count
     * and the search hint are stated so the model knows the rest
     * exists and how to reach it.
     */
    fun listText(query: String = ""): String {
        val metas = list()
        if (metas.isEmpty()) {
            return "No bundled skills are available in this build."
        }
        val trimmed = query.trim().take(120)
        if (trimmed.isNotEmpty()) {
            val matches = SkillCatalog.search(metas, trimmed, MAX_LISTED)
            if (matches.isEmpty()) {
                return "No bundled skill matches \"$trimmed\" " +
                    "(${metas.size} skills bundled). Try a shorter " +
                    "or different query, e.g. list_skills with " +
                    "query \"react\", \"database\" or \"security\", " +
                    "or call list_skills with no query for the " +
                    "core skills."
            }
            return buildString {
                append(
                    "Bundled skills matching \"$trimmed\" " +
                        "(${matches.size} shown of ${metas.size} " +
                        "bundled; load one with read_skill):\n",
                )
                for (meta in matches) appendSkillLine(meta)
                append(
                    "Narrow with a more specific query if the " +
                        "skill you need is not shown.",
                )
            }
        }
        // Core by id, in core order — never assume the first
        // rows are the core skills.
        val byId = metas.associateBy { it.id }
        val core = SkillCatalog.CORE_IDS.mapNotNull { byId[it] }
            .ifEmpty { metas.take(SkillCatalog.CORE_IDS.size) }
        val extra = metas.size - core.size
        return buildString {
            append(
                "${metas.size} bundled skills (load one with " +
                    "read_skill). Core skills:\n",
            )
            for (meta in core) appendSkillLine(meta)
            if (extra > 0) {
                append(
                    "Plus $extra more covering " +
                        "frameworks, languages, databases, DevOps, " +
                        "security testing, design, marketing and " +
                        "more. Search the full catalog with " +
                        "list_skills and a query, e.g. query " +
                        "\"react\", \"database\", \"seo\" or " +
                        "\"security\" — do not guess skill names.",
                )
            } else {
                append(
                    "Search with list_skills and a query if " +
                        "none of these fit.",
                )
            }
        }
    }

    private fun StringBuilder.appendSkillLine(meta: SkillMeta) {
        append("- ").append(meta.id)
            .append(": ").append(meta.description).append('\n')
    }

    /**
     * `read_skill` tool result. Throws [IllegalArgumentException]
     * with a showable message for an unknown/blank name, naming
     * close matches and the search route so the model can correct
     * itself in one round — without dumping every bundled id.
     */
    fun readText(rawName: String): String {
        val metas = list()
        if (rawName.isBlank()) {
            throw IllegalArgumentException(
                "read_skill needs a skill name, e.g. " +
                    SkillCatalog.CORE_IDS.joinToString(", ") +
                    " (${metas.size} skills bundled; search with " +
                    "list_skills and a query).",
            )
        }
        val skill = read(rawName) ?: run {
            // A resolved id whose asset will not load is NOT an
            // unknown skill: saying "unknown" sends the model
            // searching/guessing names in a loop. Name the real
            // failure and tell it not to retry this one.
            val resolved = SkillCatalog.resolveId(rawName, metas)
            if (resolved != null) {
                throw IllegalArgumentException(
                    "Skill '$resolved' is bundled but could not " +
                        "be loaded from this build. Do not retry " +
                        "it; search with list_skills and a query " +
                        "for an alternative, or continue without " +
                        "it.",
                )
            }
            val ambiguous = SkillCatalog.ambiguousIds(rawName, metas)
            if (ambiguous.isNotEmpty()) {
                throw IllegalArgumentException(
                    "Skill name '${rawName.trim().take(80)}' is " +
                        "ambiguous — it could mean: " +
                        ambiguous.joinToString(", ") +
                        ". Re-issue read_skill with one full " +
                        "name from that list.",
                )
            }
            val close = SkillCatalog.closeIds(rawName, metas)
            val hint = if (close.isEmpty()) {
                "Search with list_skills and a query."
            } else {
                "Close matches: " + close.joinToString(", ") +
                    ". Or search with list_skills and a query."
            }
            throw IllegalArgumentException(
                "Unknown skill '${rawName.trim().take(80)}'. $hint",
            )
        }
        val body = if (skill.body.length <= MAX_SKILL_BODY_CHARS) {
            skill.body
        } else {
            skill.body.take(MAX_SKILL_BODY_CHARS) +
                "\n[Skill truncated at $MAX_SKILL_BODY_CHARS chars.]"
        }
        return "# Skill: ${skill.meta.id}\n" +
            "${skill.meta.description}\n\n$body"
    }

    companion object {
        /** Body cap on the wire; only the largest skills hit it. */
        const val MAX_SKILL_BODY_CHARS = 32_000

        /**
         * Boilerplate lines the website bundle stamps into
         * ~600 skill bodies, rewritten whole so the mapping
         * stays accurate (Glob/Grep are not `read_file`, Write
         * is not `edit_file`, and there is no shell to map
         * Bash onto). Applied before the bare-token map.
         */
        private val TOOL_PHRASES: List<Pair<String, String>> =
            listOf(
                "Read/Glob/Grep → `view_file`" to
                    "Read → `read_file`, Glob → `list_files`, " +
                    "Grep → `search_files`",
                "Write/Edit → `replace_file_content`" to
                    "Write → `write_file`, Edit → `edit_file`",
                "Bash → `run_command`" to
                    "Bash → no shell tool in this app (build " +
                    "checks: `verify_build` / `run_check`)",
            )

        /**
         * Website tool name -> this app's tool name
         * (ToolDefs / ExtraBuildTools canonical names).
         * `run_command` has no equivalent — the app has no
         * shell — so it becomes an explicit statement of that
         * plus the build-check tools, never a bare rename to
         * `run_check` (which takes no command and would
         * silently not run what the skill asked for).
         * Keep in sync with TOOL_NAME_REWRITES in
         * tools/bundle_skills.py, which applies the same map
         * at bundle time; this runtime pass covers assets
         * bundled before that and the hand-written core
         * skills the bundler never rewrites.
         */
        private val TOOL_TOKENS: List<Pair<Regex, String>> =
            listOf(
                "view_file" to "read_file",
                "replace_file_content" to "edit_file",
                "multi_replace_file_content" to "multi_replace",
                "write_to_file" to "write_file",
                "list_dir" to "list_files",
                "grep_search" to "search_files",
                "compile_applet" to "verify_build",
                "lint_applet" to "run_check",
                "search_web" to "web_search",
                "generate_image_pollinations" to "generate_image",
                "run_command" to
                    "the on-device build check (verify_build / " +
                    "run_check — this app has no shell tool, so " +
                    "shell commands cannot be run)",
            ).map { (from, to) -> Regex("\\b$from\\b") to to }

        /**
         * Rewrite website tool names in a skill [body] to the
         * names this app actually dispatches. Word-boundary
         * matches only, so identifiers that merely contain a
         * tool name (`my_view_file_helper`) and already-real
         * names (`read_file`, `read_skill`, `generate_image`)
         * are untouched.
         */
        internal fun rewriteToolNames(body: String): String {
            var out = body
            for ((from, to) in TOOL_PHRASES) {
                out = out.replace(from, to)
            }
            for ((pattern, to) in TOOL_TOKENS) {
                out = pattern.replace(out, to)
            }
            return out
        }

        /** Hard cap on `list_skills` lines, query or not. */
        const val MAX_LISTED = 25

        /**
         * The one process-wide store (slice K). Every caller
         * (engine, slice loop, App) used to build its own, so
         * the 600+ row catalog was re-read and re-parsed per
         * turn/slice instead of once. Assets are APK-fixed for
         * the life of the process, so sharing is exact; the
         * lambda captures only the AssetManager, never a
         * Context. The core-only fallback inside the store is
         * still uncached, so a transient read failure retries.
         */
        @Volatile
        private var shared: SkillStore? = null

        internal fun sharedStore(
            create: () -> SkillStore,
        ): SkillStore {
            shared?.let { return it }
            return synchronized(this) {
                shared ?: create().also { shared = it }
            }
        }

        /** Test seam: drop the shared store between cases. */
        internal fun resetSharedForTest() {
            synchronized(this) { shared = null }
        }

        fun fromContext(context: Context): SkillStore =
            sharedStore {
                val assets = context.applicationContext.assets
                SkillStore { path ->
                    runCatching {
                        assets.open(path)
                            .bufferedReader(Charsets.UTF_8)
                            .use { it.readText() }
                    }.getOrNull()
                }
            }
    }
}

/**
 * Executor for the `read_skill` / `list_skills` tools, shaped like
 * the other tool handlers so the engine dispatch is one branch:
 *
 * ```
 * in ToolDefs.SKILL_TOOLS -> SkillTools.execute(store, call.name, args)
 * ```
 *
 * Both tools are read-only bundled content: no confirmation, not
 * private data, not side-effecting (a repeat read is harmless and
 * the loop guard's read-only budget applies).
 */
object SkillTools {

    /**
     * Rename site/alternate argument spellings to the advertised
     * keys BEFORE the engine's strict argument validation (which
     * only knows `name`/`query`): a `SkillName` call otherwise
     * died as "unknown argument" before dispatch could accept it.
     * The advertised key wins when both are present.
     */
    fun normalizeArgs(
        toolName: String,
        args: JsonValue.Obj,
    ): JsonValue.Obj {
        val aliases = when (toolName) {
            ToolDefs.READ_SKILL -> mapOf(
                "SkillName" to "name", "skillName" to "name",
                "skill" to "name", "skill_name" to "name",
                "id" to "name", "path" to "name",
            )
            ToolDefs.LIST_SKILLS -> mapOf(
                "q" to "query", "search" to "query",
                "keyword" to "query",
            )
            else -> return args
        }
        if (args.entries.keys.none { it in aliases }) return args
        val out = LinkedHashMap<String, JsonValue>()
        // Advertised keys first so they win over an alias that
        // appears earlier in the model's object.
        for ((key, value) in args.entries) {
            if (key !in aliases) out[key] = value
        }
        for ((key, value) in args.entries) {
            val canonicalKey = aliases[key] ?: continue
            if (canonicalKey !in out) out[canonicalKey] = value
        }
        return JsonValue.Obj(out)
    }

    fun execute(
        store: SkillStore,
        toolName: String,
        args: JsonValue.Obj,
    ): String = when (toolName) {
        ToolDefs.LIST_SKILLS -> store.listText(
            firstString(args, "query", "q", "search", "keyword"),
        )
        ToolDefs.READ_SKILL -> {
            // Site spelling is `SkillName`; site-habituated models
            // also call read_skill("list") to enumerate the catalog
            // instead of list_skills — answer with the listing
            // rather than "unknown skill 'list'".
            val requested = firstString(
                args, "name", "SkillName", "skillName", "skill",
                "skill_name", "id", "path",
            )
            if (requested.trim().lowercase() in
                setOf("list", "list_skills", "all")
            ) {
                store.listText()
            } else {
                store.readText(requested)
            }
        }
        else -> throw IllegalArgumentException(
            "Unknown skill tool: $toolName",
        )
    }

    /**
     * First non-blank string among [keys]. The advertised schema
     * is `name`/`query`, but subagent slices and site-habituated
     * models also send `SkillName`/`skill`/`id`/`path` /
     * `q`/`search`; those
     * calls reached dispatch and then failed as a blank name.
     * A one-element array (`{"name":["testing"]}`) unwraps too.
     */
    private fun firstString(
        args: JsonValue.Obj,
        vararg keys: String,
    ): String {
        for (key in keys) {
            val value = args[key] ?: continue
            val text = value.asStringOrNull()
                ?: value.asArray()?.items?.firstOrNull()
                    ?.asStringOrNull()
            if (!text.isNullOrBlank()) return text
        }
        return ""
    }
}
