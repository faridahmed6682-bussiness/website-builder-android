package com.farid.websitebuilder.ui

/**
 * Bounded in-memory log of preview console/error lines, captured
 * from the WebView (WebChromeClient.onConsoleMessage) plus the
 * loader's structured __WB_PREVIEW__ reports. This is the agent-
 * readable record of what the previewed site actually did —
 * console output, runtime errors, unsupported imports — instead
 * of a silent blank page. Pure Kotlin (JVM-testable); the fragment
 * also mirrors each line to android.util.Log.
 *
 * Page-reported lines are untrusted text: they are truncated,
 * secret-scrubbed (a previewed page can console.log a key it was
 * handed; the fragment mirrors entries to Logcat and the agent
 * reads them back), and only ever displayed/logged, never
 * executed or treated as instructions.
 */
internal object PreviewConsoleLog {

    const val MAX_ENTRIES = 200
    const val MAX_MESSAGE_CHARS = 2_000
    const val STRUCTURED_PREFIX = "__WB_PREVIEW__ "

    /**
     * Hard cap on a structured payload we will even attempt to
     * parse. Console text is page-controlled and can be
     * megabytes; parsing (and unescaping into a fresh string)
     * before truncating let one console.error allocate without
     * bound. Anything longer is kept as a plain truncated line.
     */
    const val MAX_STRUCTURED_CHARS = 16_384

    /**
     * Extra chars kept past [MAX_MESSAGE_CHARS] while scrubbing,
     * so a secret straddling the storage cap is matched whole
     * instead of leaking its in-cap prefix; the stored message
     * is then capped again.
     */
    private const val REDACT_SLACK_CHARS = 512

    data class Entry(
        val level: String,
        val message: String,
        val source: String?,
        val line: Int,
        val atMs: Long,
        /** Canonical project root this line belongs to, if known. */
        val projectKey: String? = null,
    ) {
        fun format(): String {
            val where = if (source.isNullOrBlank()) {
                ""
            } else {
                " ($source${if (line > 0) ":$line" else ""})"
            }
            return "[preview:$level] $message$where"
        }
    }

    private val entries = ArrayDeque<Entry>()

    /**
     * Record one console line. Structured loader reports
     * (`__WB_PREVIEW__ {"level":...,"message":...}`) are unwrapped
     * so the log shows the real level/message; anything else is
     * kept verbatim under its console [level].
     */
    @Synchronized
    fun add(
        level: String,
        message: String?,
        source: String? = null,
        line: Int = 0,
        atMs: Long = System.currentTimeMillis(),
        projectKey: String? = null,
    ): Entry {
        val raw = message.orEmpty()
        val structured = parseStructured(raw)
        val fullText = structured?.second ?: raw
        val text = scrubActivityText(
            fullText.take(MAX_MESSAGE_CHARS + REDACT_SLACK_CHARS),
        ).take(MAX_MESSAGE_CHARS)
        val entry = Entry(
            // Unsupported imports are stubbed and the site still
            // renders: a preview limitation, not a site error.
            // Downgrade centrally so every reporter (fragment,
            // loader.js structured report, in-page hook) is info
            // and verify_build never fails on it.
            // Judged on the untruncated text (bounded): a long
            // spec list truncated mid-name must still downgrade.
            level = if (
                fullText.length <= MAX_STRUCTURED_CHARS &&
                    isHostUnsupportedImportsMessage(fullText)
            ) {
                "info"
            } else {
                normalizeLevel(structured?.first ?: level)
            },
            message = text,
            // Source is page-supplied too (URL/path): scrub before
            // it reaches Logcat via Entry.format().
            source = source?.take(300)?.let { scrubActivityText(it) },
            line = line,
            atMs = atMs,
            projectKey = projectKey,
        )
        entries.addLast(entry)
        while (entries.size > MAX_ENTRIES) entries.removeFirst()
        return entry
    }

    @Synchronized
    fun recent(limit: Int = MAX_ENTRIES): List<Entry> =
        entries.takeLast(limit.coerceIn(0, MAX_ENTRIES))

    /** Formatted recent lines, oldest first — for agent context. */
    @Synchronized
    fun recentText(limit: Int = 50): String =
        recent(limit).joinToString("\n") { it.format() }

    @Synchronized
    fun clear() = entries.clear()

    /**
     * A fresh preview load for [projectKey]: drop that project's
     * earlier lines so verify_build only sees errors from the
     * current build of the site, never a fixed bug from before
     * the reload (or another chat's page).
     */
    @Synchronized
    fun beginLoad(projectKey: String?) {
        if (projectKey == null) return
        entries.removeAll { it.projectKey == projectKey }
    }

    /**
     * Error/warn lines for one project in BuildVerify's
     * `"error: ..."` / `"warn: ..."` shape, de-duplicated (the
     * in-page hook and onConsoleMessage can both report one
     * console.error). Info/log/debug never fail a build check.
     */
    @Synchronized
    fun verifyEntries(projectKey: String?, limit: Int = 50): List<String> =
        entries.asSequence()
            .filter { it.projectKey == projectKey }
            .filter { it.level == "error" || it.level == "warn" }
            // Belt-and-braces: add() already downgrades these
            // to info; never let one fail a build check.
            .filter { !isHostUnsupportedImportsMessage(it.message) }
            .map { entry ->
                val where = if (entry.source.isNullOrBlank()) {
                    ""
                } else {
                    " (${entry.source}" +
                        (if (entry.line > 0) ":${entry.line}" else "") +
                        ")"
                }
                "${entry.level}: ${entry.message}$where"
            }
            .distinct()
            .take(limit.coerceIn(0, MAX_ENTRIES))
            .toList()

    /**
     * Error-only lines for one project, de-duplicated, oldest
     * first — the 1-tap Fix context. Warnings never trigger the
     * Fix bar (a warning is not a broken preview), and the
     * host-unsupported-imports downgrade is honoured exactly as
     * in [verifyEntries].
     */
    @Synchronized
    fun errorLines(projectKey: String?, limit: Int = 5): List<String> =
        entries.asSequence()
            .filter { it.projectKey == projectKey }
            .filter { it.level == "error" }
            .filter { !isHostUnsupportedImportsMessage(it.message) }
            .map { entry ->
                val where = if (entry.source.isNullOrBlank()) {
                    ""
                } else {
                    " (${entry.source}" +
                        (if (entry.line > 0) ":${entry.line}" else "") +
                        ")"
                }
                "${entry.message}$where"
            }
            .distinct()
            .take(limit.coerceIn(0, MAX_ENTRIES))
            .toList()

    /**
     * Merge lines read back from the in-page capture hook
     * (`window.__wbConsole`, `"error: msg"` shape). Lines the
     * WebView already delivered via onConsoleMessage are not
     * duplicated; window errors / unhandled rejections that
     * fired before the page-finished hook existed are new.
     * Returns how many were added.
     */
    @Synchronized
    fun addHookEntries(
        hookEntries: List<String>,
        projectKey: String?,
    ): Int {
        var added = 0
        for (raw in hookEntries.take(50)) {
            // Cap before trim/parse: hook lines are page text.
            val text = raw.take(MAX_STRUCTURED_CHARS).trim()
            val level = when {
                text.startsWith("error:", ignoreCase = true) -> "error"
                text.startsWith("warn:", ignoreCase = true) -> "warn"
                else -> continue
            }
            val rawMessage = text.substringAfter(':').trim()
            if (rawMessage.isBlank()) continue
            // The hook may carry the loader's structured line
            // verbatim; unwrap it so de-duplication matches the
            // onConsoleMessage entry (which stores it unwrapped)
            // and the unsupported-imports downgrade applies.
            val fullMessage = parseStructured(rawMessage)?.second
                ?: rawMessage
            // Scrubbed exactly as add() stores it, so the
            // duplicate check below compares like with like.
            val message = scrubActivityText(
                fullMessage.take(MAX_MESSAGE_CHARS + REDACT_SLACK_CHARS),
            ).take(MAX_MESSAGE_CHARS)
            val effectiveLevel = if (
                isHostUnsupportedImportsMessage(fullMessage)
            ) {
                "info"
            } else {
                level
            }
            val duplicate = entries.any {
                it.projectKey == projectKey &&
                    it.level == effectiveLevel &&
                    it.message == message
            }
            if (duplicate) continue
            // add() re-acquires the same monitor (reentrant).
            add(effectiveLevel, message, projectKey = projectKey)
            added++
        }
        return added
    }

    @Synchronized
    fun size(): Int = entries.size

    /**
     * True only for the EXACT host-authored unsupported-imports
     * report — the fragment's / loader.js's canonical shape:
     *
     *   unsupported imports in phone preview (stubbed so the
     *   site still renders): spec-a, @scope/spec-b
     *
     * Case-sensitive, no leading whitespace, and the tail must be
     * a bare specifier list (no spaces or prose). The old
     * prefix-only, case-insensitive check let any page hide a
     * real error from verify_build by prefixing it with those
     * words; arbitrary error text after the prefix now stays an
     * error. (A page forging the exact shape with fake spec
     * names is indistinguishable from the loader's report, but
     * it can no longer smuggle arbitrary failures past.)
     */
    fun isHostUnsupportedImportsMessage(message: String): Boolean =
        HOST_UNSUPPORTED_IMPORTS.matches(message)

    // One bare specifier: bare (`lucide-react`, `@scope/pkg/sub`),
    // relative/alias/imports-map forms (`./components/Missing`,
    // `../lib/x`, `~/components/X`, `#imports/foo`), and an
    // optional query (`some-pkg?url`, `pkg?worker&inline=true`).
    // Still no spaces or prose anywhere in the tail, so arbitrary
    // error text behind the prefix stays an error.
    private val UNSUPPORTED_SPEC =
        "(?:\\.{1,2}/|~/|#)?[A-Za-z0-9@][A-Za-z0-9@._~:+/-]*" +
            "(?:\\?[A-Za-z0-9@._~:+/=&%#-]*?)?"

    private val HOST_UNSUPPORTED_IMPORTS = Regex(
        "^unsupported imports in phone preview " +
            "\\(stubbed so the site still renders\\): " +
            UNSUPPORTED_SPEC +
            "(, " + UNSUPPORTED_SPEC + ")*$",
    )

    private fun normalizeLevel(level: String): String =
        when (level.lowercase()) {
            "error", "warn", "warning", "info", "log", "debug" ->
                if (level.equals("warning", ignoreCase = true)) {
                    "warn"
                } else {
                    level.lowercase()
                }
            else -> "log"
        }

    /**
     * Parse `__WB_PREVIEW__ {"level":"error","message":"..."}`.
     * Hand-rolled (org.json is a stub under unit tests); returns
     * null for anything that is not exactly that shape.
     */
    fun parseStructured(raw: String): Pair<String, String>? {
        if (raw.length > MAX_STRUCTURED_CHARS) return null
        if (!raw.startsWith(STRUCTURED_PREFIX)) return null
        val json = raw.removePrefix(STRUCTURED_PREFIX).trim()
        val level = jsonStringField(json, "level") ?: return null
        val message = jsonStringField(json, "message") ?: return null
        return level to message
    }

    private fun jsonStringField(json: String, field: String): String? {
        val key = "\"$field\""
        var i = json.indexOf(key)
        if (i < 0) return null
        i += key.length
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length || json[i] != ':') return null
        i++
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length || json[i] != '"') return null
        i++
        val sb = StringBuilder()
        // Appends stop at the structured-payload cap (the input
        // is already capped at the same bound); scanning
        // continues to the close quote so the shape is still
        // validated. Storage truncation happens in add().
        fun appendBounded(ch: Char) {
            if (sb.length < MAX_STRUCTURED_CHARS) sb.append(ch)
        }
        while (i < json.length) {
            val c = json[i]
            when {
                c == '"' -> return sb.toString()
                c == '\\' && i + 1 < json.length -> {
                    when (val esc = json[i + 1]) {
                        '"' -> appendBounded('"')
                        '\\' -> appendBounded('\\')
                        '/' -> appendBounded('/')
                        'n' -> appendBounded('\n')
                        'r' -> appendBounded('\r')
                        't' -> appendBounded('\t')
                        'b' -> appendBounded('\b')
                        'f' -> appendBounded('\u000C')
                        'u' -> {
                            if (i + 5 >= json.length) return null
                            val hex = json.substring(i + 2, i + 6)
                            val code = hex.toIntOrNull(16) ?: return null
                            appendBounded(code.toChar())
                            i += 4
                        }
                        else -> appendBounded(esc)
                    }
                    i += 2
                }
                else -> {
                    appendBounded(c)
                    i++
                }
            }
        }
        return null
    }
}
