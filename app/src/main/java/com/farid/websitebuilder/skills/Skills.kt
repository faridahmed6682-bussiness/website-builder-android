package com.farid.websitebuilder.skills

/**
 * Bundled agent skills (parity fix H; full website catalog bundled
 * by tools/bundle_skills.py).
 *
 * A skill is a playbook shipped in the APK under
 * `assets/skills/<id>/SKILL.md`: YAML-ish frontmatter (`name` = the
 * flattened unique id, `description`, comma-separated `triggers`)
 * plus a Markdown body. The 5 hand-written core skills come first
 * in the catalog; the remaining 600+ are the website's skills,
 * flattened to unique ids (pocock/<name> -> pocock-<name>, the rest
 * keep their name).
 *
 * The model discovers them with the `list_skills` tool (capped,
 * searchable — never a 600-line dump), loads one with `read_skill`
 * (exactly one asset is opened), and the engine injects the top
 * trigger matches for a prompt into the system prompt (see
 * [SkillTriggers]). Discovery/matching run off the generated
 * catalog asset ([CATALOG_PATH]: one TSV row per skill), so no
 * skill body is parsed until it is read.
 *
 * This file is pure Kotlin (no Android, no I/O) so parsing,
 * catalog handling, search and trigger matching run in JVM unit
 * tests; [SkillStore] owns the asset reading.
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

    /**
     * The hand-written core skills, first in catalog (tie-break)
     * order. The full catalog (core + website skills) lives in the
     * [CATALOG_PATH] asset, not in code.
     */
    val CORE_IDS: List<String> = listOf(
        "frontend-design",
        "code-review",
        "testing",
        "security",
        "accessibility",
    )

    /** Generated catalog asset: `id<TAB>description<TAB>triggers`. */
    const val CATALOG_PATH = "skills/catalog.tsv"

    const val FRONTEND_DESIGN_ID = "frontend-design"

    private val ID_SHAPE = Regex("[a-z0-9][a-z0-9-]*")

    /** Normalise a model-supplied skill name to catalog id shape. */
    fun normalizeId(raw: String): String =
        raw.trim().lowercase()
            .replace('_', '-')
            .replace(Regex("\\s+"), "-")
            .removeSuffix(".md")
            .removePrefix("skills/")
            .removeSuffix("/skill")

    /**
     * Resolve a model-supplied name against [metas]: exact id
     * first (so core `code-review` wins over `pocock-code-review`),
     * else a unique id ending in `-<name>` (so `tdd` finds
     * `pocock-tdd`). Ambiguous or unknown names resolve to null —
     * never guess between two playbooks. Only catalog ids are ever
     * returned, so a crafted name cannot escape the skills assets.
     */
    fun resolveId(raw: String, metas: List<SkillMeta>): String? {
        val id = normalizeId(raw)
        if (id.isBlank() || !ID_SHAPE.matches(id)) return null
        if (metas.any { it.id == id }) return id
        val suffixMatches = metas.filter { it.id.endsWith("-$id") }
        return suffixMatches.singleOrNull()?.id
    }

    /**
     * Parse the generated catalog asset. Comment (`#`) and blank
     * lines are skipped; malformed rows (wrong shape, duplicate id,
     * blank description) are dropped, never served. Returns an
     * empty list for a missing/broken catalog so the store can
     * fall back to the core skills.
     */
    fun parseCatalog(text: String): List<SkillMeta> {
        val seen = HashSet<String>()
        val metas = ArrayList<SkillMeta>()
        for (line in text.replace("\r\n", "\n").lines()) {
            if (line.isBlank() || line.startsWith("#")) continue
            val parts = line.split('\t')
            if (parts.size != 3) continue
            val id = parts[0].trim()
            val description = parts[1].trim().take(300)
            if (!ID_SHAPE.matches(id) || description.isBlank()) continue
            if (!seen.add(id)) continue
            val triggers = parts[2].split(',')
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(40)
            metas += SkillMeta(id, description, triggers)
        }
        return metas
    }

    /**
     * Ranked catalog search for `list_skills` with a query: every
     * query token must hit the id, a trigger or the description;
     * id hits outrank trigger hits outrank description hits. Ties
     * keep catalog order (core first). Blank query = no results;
     * the caller decides the unfiltered capped listing.
     */
    fun search(
        metas: List<SkillMeta>,
        query: String,
        limit: Int,
    ): List<SkillMeta> {
        val tokens = query.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotEmpty() }
            .distinct()
        if (tokens.isEmpty() || limit <= 0) return emptyList()
        return metas.mapIndexedNotNull { index, meta ->
            var score = 0
            for (token in tokens) {
                score += when {
                    token in meta.id -> 4
                    meta.triggers.any { token in it } -> 2
                    token in meta.description.lowercase() -> 1
                    else -> return@mapIndexedNotNull null
                }
            }
            Triple(meta, score, index)
        }.sortedWith(
            compareByDescending<Triple<SkillMeta, Int, Int>> { it.second }
                .thenBy { it.third },
        ).take(limit).map { it.first }
    }

    /**
     * Close ids for an unknown-name error, so the model can correct
     * itself in one round without a full catalog dump: ids sharing
     * a hyphen token with the request, best overlap first.
     */
    fun closeIds(raw: String, metas: List<SkillMeta>, limit: Int = 8):
        List<String> {
        val tokens = normalizeId(raw).split('-')
            .filter { it.length >= 3 }.toSet()
        if (tokens.isEmpty() || limit <= 0) return emptyList()
        return metas.mapIndexedNotNull { index, meta ->
            val overlap = meta.id.split('-').count { it in tokens }
            if (overlap == 0) null else Triple(meta.id, overlap, index)
        }.sortedWith(
            compareByDescending<Triple<String, Int, Int>> { it.second }
                .thenBy { it.third },
        ).take(limit).map { it.first }
    }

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
