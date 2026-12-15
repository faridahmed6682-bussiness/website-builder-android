package com.farid.websitebuilder.skills

import com.farid.websitebuilder.chat.ToolDefs

/**
 * Trigger matching + system-prompt injection for bundled skills,
 * and the mandatory frontend-design gate (parity fix H).
 *
 * Engine wiring (three small hooks, all in chat/AgentEngine.kt):
 *  1. Build one [SkillStore] (SkillStore.fromContext) and pass
 *     `includeSkills = true` to ToolDefs.allowedNames / ToolDefs.all;
 *     dispatch `in ToolDefs.SKILL_TOOLS` to [SkillTools.execute].
 *  2. Append [injectionText] for the turn's user text to the system
 *     prompt, so the top matching skills are named before round 1.
 *  3. Keep one [FrontendDesignGate] per session: seed it from
 *     history read_skill calls, `markSkillRead` on a successful
 *     read_skill, and refuse a write when [FrontendDesignGate
 *     .checkWrite] returns a message (a normal tool error; the
 *     identical write may be re-issued after read_skill — failed
 *     attempts have their own loop-guard budget).
 */
object SkillTriggers {

    /** Skills named in the injection block; more is noise. */
    const val MAX_INJECTED = 2

    /**
     * Prompt chars scanned for triggers (slice K). Matching is
     * O(metas x triggers x prompt) on the phone every turn, so a
     * pasted megabyte prompt must not be scanned whole against
     * 600+ skills; the request itself lives at the head.
     */
    const val MAX_TRIGGER_PROMPT_CHARS = 16_384

    /**
     * Top [limit] skills whose triggers match [prompt], best first.
     * Scoring: naming the skill id itself is decisive; a multi-word
     * trigger phrase beats a single keyword. Matching is
     * word-boundary aware (Unicode letters/marks, so Bengali
     * triggers work) — "test" does not fire inside "latest".
     * Ties keep catalog order.
     */
    fun match(
        prompt: String,
        metas: List<SkillMeta>,
        limit: Int = MAX_INJECTED,
    ): List<SkillMeta> {
        if (prompt.isBlank() || limit <= 0) return emptyList()
        // Collapse whitespace (a phrase split by a newline or a
        // double space must still match) and unify apostrophes
        // (phone keyboards emit the curly form).
        val haystack = prompt.take(MAX_TRIGGER_PROMPT_CHARS).lowercase()
            .replace('\u2019', '\'').replace('\u2018', '\'')
            .replace(Regex("\\s+"), " ")
        return metas
            .mapIndexed { index, meta -> Triple(meta, score(haystack, meta), index) }
            .filter { it.second > 0 }
            .sortedWith(
                compareByDescending<Triple<SkillMeta, Int, Int>> { it.second }
                    .thenBy { it.third },
            )
            .take(limit)
            .map { it.first }
    }

    private fun score(haystack: String, meta: SkillMeta): Int {
        var total = 0
        // Naming the skill is decisive, but only for hyphenated
        // ids: "frontend-design" / "frontend design" is a deliberate
        // mention, while a single-word id ("security", "testing")
        // is ordinary vocabulary and scores via its triggers only.
        val id = meta.id.lowercase()
        if ('-' in id &&
            (containsPhrase(haystack, id) ||
                containsPhrase(haystack, id.replace('-', ' ')))
        ) {
            total += 10
        }
        // Deduped, lowercased: catalog parsing already does both,
        // but a hand-built meta must not double-score or silently
        // never match on case.
        val triggers = meta.triggers
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
        for (trigger in triggers) {
            if (phraseVariants(trigger).any {
                    containsPhrase(haystack, it)
                }
            ) {
                total += if (' ' in trigger) 3 else 2
            }
        }
        return total
    }

    /**
     * Separator spellings of one trigger: people write "front
     * end", "ci cd" and "landing page" where the catalog says
     * `front-end`, `ci/cd`, `landing-page` (and vice versa).
     * Any variant matching scores the trigger once.
     */
    private fun phraseVariants(trigger: String): Set<String> {
        val normalized = trigger
            .replace('\u2019', '\'').replace('\u2018', '\'')
            .replace(Regex("\\s+"), " ")
        return setOf(
            normalized,
            normalized.replace('-', ' '),
            normalized.replace('/', ' '),
            normalized.replace(' ', '-'),
            normalized.replace('/', '-'),
        )
    }

    private fun containsPhrase(haystack: String, phrase: String): Boolean {
        if (phrase.isBlank()) return false
        // Word-bounded substring search without compiling a
        // regex per trigger: with 671 skills x ~4 triggers this
        // runs every turn on the phone, and the old code compiled
        // a fresh Unicode-lookaround pattern for every substring
        // hit. A boundary is any neighbour that is not a Unicode
        // letter, mark or number, so Bengali triggers and words
        // with combining marks bound right ("test" must not fire
        // inside "latest").
        var from = 0
        while (true) {
            val at = haystack.indexOf(phrase, from)
            if (at < 0) return false
            val beforeOk = at == 0 ||
                !isWordCodePoint(
                    Character.codePointBefore(haystack, at),
                )
            val end = at + phrase.length
            val afterOk = end >= haystack.length ||
                !isWordCodePoint(
                    Character.codePointAt(haystack, end),
                )
            if (beforeOk && afterOk) return true
            from = at + 1
        }
    }

    private fun isWordCodePoint(codePoint: Int): Boolean {
        if (Character.isLetterOrDigit(codePoint)) return true
        return Character.getType(codePoint) in MARK_TYPES
    }

    private val MARK_TYPES: Set<Int> = setOf(
        Character.NON_SPACING_MARK.toInt(),
        Character.COMBINING_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt(),
    )

    /**
     * System-prompt suffix naming the top matches for [prompt], or
     * "" when nothing matches (no block, no token cost). The block
     * tells the model to load the skill before acting; it does not
     * inline bodies — `read_skill` keeps the wire small and the
     * read itself is what satisfies the frontend-design gate.
     */
    fun injectionText(prompt: String, metas: List<SkillMeta>): String {
        val matches = match(prompt, metas)
        if (matches.isEmpty()) return ""
        return buildString {
            append("\n\n## Bundled skills for this request\n")
            append(
                "These bundled playbooks match the request. Before " +
                    "acting on the matching part, call read_skill " +
                    "with the skill name and follow it. " +
                    "list_skills with a query searches the full " +
                    "bundled catalog.\n",
            )
            for (meta in matches) {
                append("- ").append(meta.id)
                    .append(": ").append(meta.description.take(300))
                    .append('\n')
            }
            if (matches.any { it.id == SkillCatalog.FRONTEND_DESIGN_ID }) {
                append(
                    "frontend-design is mandatory before the first " +
                        "frontend file write of the session; the app " +
                        "blocks that write until it has been read.\n",
                )
            }
        }.trimEnd()
    }
}

/**
 * Mandatory frontend-design before the first frontend write.
 *
 * One instance per session/turn: [seed] it with skill names read
 * in earlier turns (history read_skill calls), [markSkillRead]
 * as reads succeed, and consult [checkWrite] before dispatching
 * a file write. Only the first frontend write is gated — once
 * the skill is read, writes flow normally. Non-frontend writes
 * (docs, config, tests, backend) are never gated.
 */
class FrontendDesignGate {

    @Volatile
    private var frontendDesignRead: Boolean = false

    fun seed(readSkillNames: Collection<String>) {
        if (readSkillNames.any { isFrontendDesignName(it) }) {
            frontendDesignRead = true
        }
    }

    fun markSkillRead(rawName: String) {
        if (isFrontendDesignName(rawName)) {
            frontendDesignRead = true
        }
    }

    /**
     * Every spelling [SkillCatalog.resolveId] would load
     * frontend-design for must also satisfy the gate — otherwise
     * a successful read under an alias spelling (`skills/
     * frontend-design/SKILL.md`, "frontend-design skill") left
     * the gate shut and every frontend write refused in a loop.
     */
    private fun isFrontendDesignName(rawName: String): Boolean =
        SkillCatalog.idCandidates(rawName).any {
            it == SkillCatalog.FRONTEND_DESIGN_ID ||
                it.endsWith(
                    "-${SkillCatalog.FRONTEND_DESIGN_ID}",
                )
        }

    val isSatisfied: Boolean get() = frontendDesignRead

    /**
     * Block message for one write call, or null when it may run.
     * Covers local `write_file`/`append_file`/`edit_file` and
     * the GitHub write tools (same path argument shape).
     */
    fun checkWrite(toolName: String, path: String): String? {
        if (frontendDesignRead) return null
        if (toolName !in WRITE_TOOLS) return null
        if (!isFrontendPath(path)) return null
        return "not run: read the bundled frontend-design skill " +
            "first (read_skill with name \"frontend-design\"), " +
            "then re-issue this $toolName. It is mandatory before " +
            "the first frontend write of the session."
    }

    /** [checkWrite] for multi-file pushes: first gated path wins. */
    fun checkWrites(toolName: String, paths: List<String>): String? {
        for (path in paths) {
            checkWrite(toolName, path)?.let { return it }
        }
        return null
    }

    companion object {
        private val WRITE_TOOLS: Set<String> = setOf(
            ToolDefs.WRITE_FILE,
            ToolDefs.APPEND_FILE,
            ToolDefs.EDIT_FILE,
            // Extra build writes land frontend files too; the
            // engine passes move_file's destination as the path.
            // The site-spelling aliases dispatch to the same
            // writes, so they must not bypass the gate.
            "multi_replace",
            "multi_replace_file_content",
            "move_file",
            "move",
            ToolDefs.GITHUB_WRITE_FILE,
            ToolDefs.GITHUB_PUSH_FILES,
            // Delegated coder slices write frontend files too:
            // a caller that extracts slice file lists must be
            // able to gate the whole delegate_slices call, not
            // only direct writes (slice K; the slice loop in
            // Wiring also gates each staged write itself).
            ToolDefs.DELEGATE_SLICES,
        )

        private val FRONTEND_EXTENSIONS: Set<String> = setOf(
            "html", "htm", "css", "scss", "sass", "less",
            "tsx", "jsx", "vue", "svelte", "astro", "mdx",
            "ejs", "hbs", "pug", "liquid", "erb",
        )

        /** Plain ts/js counts as frontend only inside UI folders. */
        private val UI_FOLDERS: Set<String> = setOf(
            "components", "component", "pages", "page", "views",
            "view", "layouts", "layout", "screens", "screen",
            "widgets", "ui",
        )

        fun isFrontendPath(rawPath: String): Boolean {
            val path = rawPath.trim().replace('\\', '/').lowercase()
                .removePrefix("./")
            if (path.isBlank()) return false
            val segments = path.split('/').filter { it.isNotEmpty() }
            val base = segments.lastOrNull() ?: return false
            // Tests, type declarations and tool config are not UI.
            if (base.endsWith(".d.ts") ||
                ".test." in base || ".spec." in base ||
                "__tests__" in segments ||
                base.endsWith(".config.ts") ||
                base.endsWith(".config.js") ||
                base.endsWith(".config.mjs")
            ) {
                return false
            }
            val extension = base.substringAfterLast('.', "")
            if (extension in FRONTEND_EXTENSIONS) return true
            if (extension == "ts" || extension == "js" ||
                extension == "mts" || extension == "mjs" ||
                extension == "cts" || extension == "cjs"
            ) {
                // Directly under src/ is the app entry/component
                // layer (src/App.ts, src/main.js) even without a
                // UI folder; deeper non-UI folders (src/lib/…)
                // stay ungated.
                if (segments.getOrNull(segments.size - 2) == "src") {
                    return true
                }
                return segments.dropLast(1).any { it in UI_FOLDERS }
            }
            return false
        }
    }
}
