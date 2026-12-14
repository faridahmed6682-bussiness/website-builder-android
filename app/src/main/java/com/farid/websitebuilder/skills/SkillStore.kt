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
 * asset is missing or does not start with the core skills, the
 * store falls back to parsing just the 5 core skills, so a broken
 * bundle degrades to the old behaviour instead of no skills.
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
            val loaded = if (
                catalog.size > SkillCatalog.CORE_IDS.size &&
                catalog.take(SkillCatalog.CORE_IDS.size)
                    .map { it.id } == SkillCatalog.CORE_IDS
            ) {
                catalog
            } else {
                // Fallback: core skills only, parsed from their
                // own assets (pre-catalog behaviour).
                SkillCatalog.CORE_IDS.mapNotNull { id ->
                    val text = runCatching {
                        openAsset("skills/$id/SKILL.md")
                    }.getOrNull() ?: return@mapNotNull null
                    SkillCatalog.parse(id, text)?.meta
                }
            }
            cache = loaded
            return loaded
        }
    }

    fun list(): List<SkillMeta> = loadMetas()

    /** Load one skill by name (exact or unique-suffix id). */
    fun read(rawName: String): Skill? {
        val id = SkillCatalog.resolveId(rawName, loadMetas())
            ?: return null
        val text = runCatching {
            openAsset("skills/$id/SKILL.md")
        }.getOrNull() ?: return null
        return SkillCatalog.parse(id, text)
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
        val core = metas.take(SkillCatalog.CORE_IDS.size)
        return buildString {
            append(
                "${metas.size} bundled skills (load one with " +
                    "read_skill). Core skills:\n",
            )
            for (meta in core) appendSkillLine(meta)
            append(
                "Plus ${metas.size - core.size} more covering " +
                    "frameworks, languages, databases, DevOps, " +
                    "security testing, design, marketing and " +
                    "more. Search the full catalog with " +
                    "list_skills and a query, e.g. query " +
                    "\"react\", \"database\", \"seo\" or " +
                    "\"security\" — do not guess skill names.",
            )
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

        /** Hard cap on `list_skills` lines, query or not. */
        const val MAX_LISTED = 25

        fun fromContext(context: Context): SkillStore {
            val assets = context.applicationContext.assets
            return SkillStore { path ->
                runCatching {
                    assets.open(path).bufferedReader(Charsets.UTF_8)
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

    fun execute(
        store: SkillStore,
        toolName: String,
        args: JsonValue.Obj,
    ): String = when (toolName) {
        ToolDefs.LIST_SKILLS -> store.listText(args.optString("query"))
        ToolDefs.READ_SKILL -> store.readText(args.optString("name"))
        else -> throw IllegalArgumentException(
            "Unknown skill tool: $toolName",
        )
    }
}
