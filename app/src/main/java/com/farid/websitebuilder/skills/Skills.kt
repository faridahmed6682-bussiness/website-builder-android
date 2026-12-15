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

    /**
     * Normalise a model-supplied skill name to catalog id shape.
     * Models name skills every way they have seen them written —
     * `frontend-design`, `` `frontend-design` ``, `Frontend Design`,
     * `skills/frontend-design/SKILL.md`, `./skills/frontend-design/`,
     * the website's namespaced `pocock/tdd`, Windows separators —
     * and every one of those must load the same playbook instead
     * of erroring as unknown. Only the shape is normalised here;
     * [resolveId] still returns catalog ids only, so a crafted
     * name cannot escape the skills assets.
     */
    fun normalizeId(raw: String): String {
        var id = raw.trim().trim('`', '"', '\'', '<', '>', '[', ']')
            .trim()
            .lowercase()
            .replace('\\', '/')
            .replace('_', '-')
            // Punctuation a model wraps a name in ("skill: x",
            // "x (skill)") is just another word boundary.
            .replace(Regex("[^a-z0-9/._\\s-]+"), "-")
            .replace(Regex("\\s+"), "-")
        // Path-ish spellings: drop leading ./, / and the asset
        // prefixes, then the file-ish suffixes, in any combination
        // (skills/x/SKILL.md, x/skill.md, x.md, x/).
        id = id.trim('/')
        while (id.startsWith("./")) id = id.removePrefix("./")
        id = id.removePrefix("assets/").removePrefix("skills/")
        id = id.trimEnd('/')
        id = id.removeSuffix("/skill.md").removeSuffix("/skill")
            .removeSuffix(".md")
            .trimEnd('/')
        // Namespaced website names flatten to the catalog id
        // (pocock/tdd -> pocock-tdd); any remaining separator or
        // dot is just another word boundary.
        id = id.replace('/', '-').replace('.', '-')
        id = id.replace(Regex("-+"), "-").trim('-')
        return id
    }

    /**
     * Id spellings to try for one model-supplied name, best first:
     * the normalised name itself, then without a leading
     * `skill-` ("skill: frontend-design") or a trailing `-skill`
     * ("frontend-design skill"). The plain spelling always wins,
     * so real ids like `playwright-skill` still resolve exactly.
     */
    fun idCandidates(raw: String): List<String> {
        val id = normalizeId(raw)
        if (id.isBlank()) return emptyList()
        val candidates = LinkedHashSet<String>()
        candidates += id
        if (id.startsWith("skill-")) {
            candidates += id.removePrefix("skill-")
        }
        if (id.endsWith("-skill")) {
            candidates += id.removeSuffix("-skill")
        }
        if (id.startsWith("skill-") && id.endsWith("-skill")) {
            candidates += id.removePrefix("skill-")
                .removeSuffix("-skill")
        }
        return candidates.filter { it.isNotBlank() }
    }

    /**
     * Resolve a model-supplied name against [metas]: exact id
     * first (so core `code-review` wins over `pocock-code-review`),
     * else a unique id ending in `-<name>` (so `tdd` finds
     * `pocock-tdd`). Ambiguous or unknown names resolve to null —
     * never guess between two playbooks. Only catalog ids are ever
     * returned, so a crafted name cannot escape the skills assets.
     */
    fun resolveId(raw: String, metas: List<SkillMeta>): String? {
        for (id in idCandidates(raw)) {
            if (!ID_SHAPE.matches(id)) continue
            if (metas.any { it.id == id }) return id
            // Unique bare suffix: `tdd` -> `pocock-tdd`.
            val suffixMatches = metas.filter {
                it.id.endsWith("-$id")
            }
            suffixMatches.singleOrNull()?.let { return it.id }
            if (suffixMatches.isNotEmpty()) {
                // Ambiguous bare name (`design`): never guess.
                // A later spelling cannot disambiguate it either.
                return null
            }
            // Namespaced spelling whose tail is a whole catalog
            // id (`website/frontend-design`): the longest such id
            // wins, so `x/pocock-tdd` beats a shorter `tdd`-style
            // tail. Still catalog ids only.
            val tailMatches = metas.filter {
                id.endsWith("-${it.id}")
            }
            val longest = tailMatches.maxOfOrNull { it.id.length }
            if (longest != null) {
                return tailMatches
                    .filter { it.id.length == longest }
                    .singleOrNull()?.id
            }
        }
        return null
    }

    /**
     * Catalog ids a bare ambiguous name could mean (`design` ->
     * every `*-design`), for the unknown-skill error: naming the
     * exact candidates lets the model re-issue in one round
     * instead of guessing from generic close matches.
     */
    fun ambiguousIds(
        raw: String,
        metas: List<SkillMeta>,
        limit: Int = 12,
    ): List<String> {
        if (limit <= 0) return emptyList()
        for (id in idCandidates(raw)) {
            if (!ID_SHAPE.matches(id)) continue
            if (metas.any { it.id == id }) return emptyList()
            val matches = metas.filter { it.id.endsWith("-$id") }
            if (matches.size > 1) {
                return matches.take(limit).map { it.id }
            }
            if (matches.size == 1) return emptyList()
        }
        return emptyList()
    }

    /**
     * Parse the generated catalog asset. Comment (`#`) and blank
     * lines are skipped; rows with an unusable or duplicate id
     * are dropped, never served. Everything else is recovered
     * rather than dropped — a skill that vanishes from the
     * catalog cannot be loaded at all, which is worse than a
     * slightly degraded row:
     *
     *  - a UTF-8 BOM (some generators/editors add one) must not
     *    poison the first row's id: that row is a core skill,
     *    and losing it used to reject the whole 675-skill
     *    catalog down to the 5-skill fallback;
     *  - a tab inside a description makes extra columns: the
     *    last column is triggers, the middle rejoins as the
     *    description;
     *  - a two-column row (no triggers) still loads by id/search;
     *  - a blank description falls back to the id words, so the
     *    skill stays listable/readable (its SKILL.md carries the
     *    real description when read).
     *
     * Returns an empty list for a missing/broken catalog so the
     * store can fall back to the core skills.
     */
    fun parseCatalog(text: String): List<SkillMeta> {
        val seen = HashSet<String>()
        val metas = ArrayList<SkillMeta>()
        val cleaned = text.removePrefix("\uFEFF")
            .replace("\r\n", "\n").replace('\r', '\n')
        for (line in cleaned.lines()) {
            val trimmedLine = line.trim()
            if (trimmedLine.isBlank() ||
                trimmedLine.startsWith("#")
            ) {
                continue
            }
            val parts = line.split('\t')
            if (parts.size < 2) continue
            val id = parts[0].trim().removePrefix("\uFEFF")
            if (!ID_SHAPE.matches(id)) continue
            if (!seen.add(id)) continue
            // Last column is triggers when there are 3+ columns;
            // everything between id and triggers is description.
            // A two-column row is id + description, no triggers.
            val descriptionParts = if (parts.size >= 3) {
                parts.subList(1, parts.size - 1)
            } else {
                parts.subList(1, parts.size)
            }
            val description = descriptionParts
                .joinToString(" ") { it.trim() }
                .trim().take(300)
                .ifBlank { id.replace('-', ' ') }
            val triggers = if (parts.size >= 3) {
                parseTriggers(parts.last())
            } else {
                emptyList()
            }
            metas += SkillMeta(id, description, triggers)
        }
        return metas
    }

    /**
     * Trigger list from catalog/frontmatter text: comma, semicolon
     * or pipe separated, optionally YAML-flow style (`[a, b]`)
     * with quoted items. Lowercased, deduped, capped.
     */
    internal fun parseTriggers(raw: String): List<String> {
        var text = raw.trim()
        if (text.startsWith("[") && text.endsWith("]")) {
            text = text.substring(1, text.length - 1)
        }
        return text.split(',', ';', '|')
            .map { unquote(it.trim()).lowercase() }
            .map { it.replace(Regex("\\s+"), " ") }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(40)
    }

    /** Strip one layer of matching YAML quotes, if present. */
    internal fun unquote(value: String): String {
        val trimmed = value.trim()
        if (trimmed.length >= 2 &&
            ((trimmed.first() == '"' && trimmed.last() == '"') ||
                (trimmed.first() == '\'' && trimmed.last() == '\''))
        ) {
            return trimmed.substring(1, trimmed.length - 1).trim()
        }
        return trimmed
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
        // An exact id query ("code-review", "pocock/tdd") must
        // rank that skill first, not tie with every id that
        // merely contains its tokens.
        val exactId = normalizeId(query)
        return metas.mapIndexedNotNull { index, meta ->
            var score = if (meta.id == exactId) 100 else 0
            for (token in tokens) {
                score += when {
                    token in meta.id -> 4
                    meta.triggers.any {
                        token in it.lowercase()
                    } -> 2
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
            .filter { it.length >= 3 && it != "skill" }.toSet()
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
     *
     * The frontmatter dialect accepted is the one skill authors
     * actually write, not only the generator's exact output: a
     * UTF-8 BOM, CRLF/CR line endings, trailing spaces on the
     * `---` delimiters, quoted scalars (`name: "testing"`),
     * flow-style trigger lists (`triggers: [a, b]`), block-style
     * trigger lists (`triggers:` then `- a` lines) and folded /
     * indented continuation lines for a long description. Each
     * of those used to make the whole skill unloadable.
     */
    fun parse(expectedId: String, text: String): Skill? {
        val normalized = text.removePrefix("\uFEFF")
            .replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.lines()
        if (lines.isEmpty() || lines[0].trim() != "---") return null
        val endLine = (1 until lines.size)
            .firstOrNull { lines[it].trim() == "---" }
            ?: return null
        val fields = LinkedHashMap<String, String>()
        var lastKey: String? = null
        for (line in lines.subList(1, endLine)) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue
            }
            // Block list item / folded continuation of the
            // previous key.
            val isListItem = trimmed == "-" ||
                trimmed.startsWith("- ")
            if ((isListItem || line.first().isWhitespace()) &&
                lastKey != null
            ) {
                val item = unquote(
                    trimmed.removePrefix("-").trim(),
                )
                if (item.isNotEmpty()) {
                    val previous = fields[lastKey].orEmpty()
                    fields[lastKey] = when {
                        previous.isEmpty() -> item
                        lastKey == "triggers" -> "$previous, $item"
                        else -> "$previous $item"
                    }
                }
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim().lowercase()
            if (key.isEmpty() || ' ' in key) continue
            var value = unquote(line.substring(colon + 1).trim())
            // YAML folded/literal block scalar markers; the text
            // itself arrives on the continuation lines below.
            if (value in setOf(">", ">-", ">+", "|", "|-", "|+")) {
                value = ""
            }
            fields[key] = value
            lastKey = key
        }
        val name = fields["name"]?.let { normalizeId(it) }
            ?: return null
        if (name != expectedId) return null
        val description = fields["description"]
            ?.replace(Regex("\\s+"), " ")?.trim()?.take(300)
            ?.takeIf { it.isNotBlank() } ?: return null
        val triggers = parseTriggers(fields["triggers"].orEmpty())
        val body = lines.subList(endLine + 1, lines.size)
            .joinToString("\n").trim()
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
