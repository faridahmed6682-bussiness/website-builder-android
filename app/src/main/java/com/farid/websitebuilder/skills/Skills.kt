package com.farid.websitebuilder.skills

/**
 * Bundled agent skills (parity fix H).
 *
 * A skill is a short playbook shipped in the APK under
 * `assets/skills/<id>/SKILL.md`: YAML-ish frontmatter (`name`,
 * `description`, comma-separated `triggers`) plus a Markdown body
 * written against this app's tool names (`read_file`, `edit_file`,
 * `delegate_slices`, ...). The model discovers them with the
 * `list_skills` tool, loads one with `read_skill`, and the engine
 * injects the top trigger matches for a prompt into the system
 * prompt (see [SkillTriggers]).
 *
 * This file is pure Kotlin (no Android, no I/O) so parsing and
 * trigger matching run in JVM unit tests; [SkillStore] owns the
 * asset reading.
 */

/** Frontmatter of one bundled skill. [id] is the asset folder name. */
data class SkillMeta(
    val id: String,
    val description: String,
    val triggers: List<String>,
) {
    val assetPath: String get() = "skills/$id/SKILL.md"
}

/** One loaded skill: metadata plus the Markdown body (no frontmatter). */
data class Skill(
    val meta: SkillMeta,
    val body: String,
)

object SkillCatalog {

    /** The bundled core skills, in catalog (tie-break) order. */
    val BUNDLED_IDS: List<String> = listOf(
        "frontend-design",
        "code-review",
        "testing",
        "security",
        "accessibility",
    )

    const val FRONTEND_DESIGN_ID = "frontend-design"

    /** Normalise a model-supplied skill name to catalog id shape. */
    fun normalizeId(raw: String): String =
        raw.trim().lowercase()
            .replace('_', '-')
            .replace(Regex("\\s+"), "-")
            .removeSuffix(".md")
            .removePrefix("skills/")
            .removeSuffix("/skill")

    /**
     * Parse one SKILL.md. Returns null when the frontmatter is
     * missing/invalid or its `name` does not match [expectedId]
     * (a mismatched bundle must fail closed, never serve the wrong
     * playbook under a trusted id). Unknown frontmatter keys are
     * ignored so skills can grow fields without breaking old apps.
     */
    fun parse(expectedId: String, text: String): Skill? {
        val normalized = text.replace("\r\n", "\n")
        if (!normalized.startsWith("---\n")) return null
        val end = normalized.indexOf("\n---\n", startIndex = 4)
        if (end < 0) return null
        val fields = LinkedHashMap<String, String>()
        for (line in normalized.substring(4, end).lines()) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                fields[key] = value
            }
        }
        val name = fields["name"]?.let { normalizeId(it) } ?: return null
        if (name != expectedId) return null
        val description = fields["description"]?.take(300)
            ?.takeIf { it.isNotBlank() } ?: return null
        val triggers = fields["triggers"].orEmpty()
            .split(',')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(40)
        val body = normalized.substring(end + 5).trim()
        if (body.isBlank()) return null
        return Skill(
            meta = SkillMeta(
                id = expectedId,
                description = description,
                triggers = triggers,
            ),
            body = body,
        )
    }
}
