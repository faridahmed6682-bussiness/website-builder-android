package com.farid.websitebuilder.skills

import android.content.Context
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.JsonValue

/**
 * Loads the bundled skills from APK assets (parity fix H).
 *
 * [openAsset] returns the text of one asset path, or null when it
 * cannot be read; production wiring passes an AssetManager reader
 * via [fromContext], unit tests pass a map. Skills are tiny
 * (a few KB each), so the whole catalog is parsed once and cached;
 * a skill whose asset is missing or malformed is skipped in
 * [list] and reported honestly by [readText] instead of serving
 * partial content.
 */
class SkillStore(
    private val openAsset: (String) -> String?,
) {

    @Volatile
    private var cache: List<Skill>? = null

    private fun loadAll(): List<Skill> {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val loaded = SkillCatalog.BUNDLED_IDS.mapNotNull { id ->
                val text = runCatching {
                    openAsset("skills/$id/SKILL.md")
                }.getOrNull() ?: return@mapNotNull null
                SkillCatalog.parse(id, text)
            }
            cache = loaded
            return loaded
        }
    }

    fun list(): List<SkillMeta> = loadAll().map { it.meta }

    fun read(rawName: String): Skill? {
        val id = SkillCatalog.normalizeId(rawName)
        if (id.isBlank()) return null
        return loadAll().firstOrNull { it.meta.id == id }
    }

    /** `list_skills` tool result: one line per bundled skill. */
    fun listText(): String {
        val metas = list()
        if (metas.isEmpty()) {
            return "No bundled skills are available in this build."
        }
        return buildString {
            append("Bundled skills (load one with read_skill):\n")
            for (meta in metas) {
                append("- ").append(meta.id)
                    .append(": ").append(meta.description).append('\n')
            }
        }.trimEnd()
    }

    /**
     * `read_skill` tool result. Throws [IllegalArgumentException]
     * with a showable message for an unknown/blank name, naming
     * the valid ids so the model can correct itself in one round.
     */
    fun readText(rawName: String): String {
        if (rawName.isBlank()) {
            throw IllegalArgumentException(
                "read_skill needs a skill name. Available: " +
                    SkillCatalog.BUNDLED_IDS.joinToString(", ") + ".",
            )
        }
        val skill = read(rawName) ?: throw IllegalArgumentException(
            "Unknown skill '${rawName.trim().take(80)}'. Available: " +
                list().joinToString(", ") { it.id } +
                ". Use list_skills to see descriptions.",
        )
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
        /** Body cap on the wire; bundled skills are far below it. */
        const val MAX_SKILL_BODY_CHARS = 32_000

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
        ToolDefs.LIST_SKILLS -> store.listText()
        ToolDefs.READ_SKILL -> store.readText(args.optString("name"))
        else -> throw IllegalArgumentException(
            "Unknown skill tool: $toolName",
        )
    }
}
