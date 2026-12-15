package com.farid.websitebuilder.chat

import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import java.io.File

/**
 * Deterministic on-device build check (`run_check`) + repair loop.
 *
 * There is no shell / Node / bundler on the phone, so this is NOT a
 * real `vite build`: it is a pure, deterministic static verifier over
 * the project file map that catches the failures a generated
 * React + TypeScript + Tailwind (or plain-HTML) site actually ships
 * with — missing scaffold files, an index.html whose entry script /
 * root div does not line up, imports that resolve to nothing (or to
 * a package absent from package.json), default/named imports the
 * target does not export, unbalanced brackets / unterminated
 * strings / mismatched JSX tags, and Tailwind used without any
 * Tailwind pipeline (or with a stylesheet the entry never imports).
 * Same input -> same findings, sorted; no network, no clock, no
 * randomness. It never reads secret files ([ProjectFiles.isSecretPath]
 * paths are dropped before any check) and never executes project
 * code. Preview runtime errors enter only as captured console
 * entries (see [PREVIEW_CONSOLE_HOOK_JS] / [injectPreviewConsoleHook]).
 *
 * Wiring (done):
 *  - ToolDefs: `verify_build` (coordinator) + `run_check` (same
 *    check) advertised in CODER/GENERAL, schema
 *    `{round?: int 1..3}`, pure read (no confirmation, not
 *    side-effecting, private-read for the exfiltration gate).
 *  - AgentEngine: dispatch on IO with captured preview console
 *    entries; the engine counts FAILing rounds across both alias
 *    names (model-claimed round ignored), PASS resets, and at
 *    [MAX_REPAIR_ROUNDS] further verify/write/delegate calls are
 *    refused. Prompt verify-then-fix section is
 *    [repairLoopInstruction] (max 3, superseding max 2).
 *  - AgentRoles/Wiring: tester + reviewer slices get `run_check`
 *    only, dispatched read-only project-wide (findings, never
 *    contents; read_file stays scoped) with staged writes
 *    overlaid when present.
 *  - PreviewFragment: served HTML (project + React host) gets
 *    [injectPreviewConsoleHook]; `window.__wbConsole` is read
 *    back on page finish into PreviewConsoleLog, scoped per
 *    project and cleared per load, and fed into the next check.
 */

enum class BuildSeverity { ERROR, WARNING, INFO }

private typealias AddFinding = (
    BuildSeverity, String, String?, Int?, String, String,
) -> Unit

data class BuildFinding(
    val severity: BuildSeverity,
    /** Stable machine code, e.g. IMPORT_UNRESOLVED. */
    val code: String,
    /** Project-relative path, or null for project-wide findings. */
    val path: String?,
    /** 1-based line, when known. */
    val line: Int?,
    val message: String,
    /** Concrete repair the model should apply. */
    val fix: String,
)

data class BuildReport(
    /** "react" | "plain-html" | "empty" | "unknown". */
    val kind: String,
    val filesChecked: Int,
    val findings: List<BuildFinding>,
) {
    val errors: List<BuildFinding>
        get() = findings.filter { it.severity == BuildSeverity.ERROR }
    val warnings: List<BuildFinding>
        get() = findings.filter { it.severity == BuildSeverity.WARNING }
    val ok: Boolean get() = errors.isEmpty()

    fun summary(toolName: String = "run_check"): String =
        "$toolName: ${if (ok) "PASS" else "FAIL"} " +
            "(${errors.size} errors, ${warnings.size} warnings, " +
            "kind=$kind, $filesChecked files checked)"
}

object BuildVerify {

    const val TOOL_NAME = "run_check"

    /** Hard cap on fix -> re-check rounds per build turn. */
    const val MAX_REPAIR_ROUNDS = 3

    private const val MAX_FINDINGS_LISTED = 40
    private const val MAX_PER_FILE = 6
    /** Shared with Wiring's staged-overlay forwarding cap. */
    internal const val MAX_READ_BYTES = 512L * 1024L
    private const val MAX_TOTAL_BYTES = 8L * 1024L * 1024L
    private const val MAX_LIST_ENTRIES = 2_000

    private val SKIPPED_DIRS = setOf(
        "node_modules", "dist", "build", ".git", ".next", "coverage",
    )
    private val CODE_EXTS = setOf(
        "ts", "tsx", "js", "jsx", "mjs", "cjs", "mts", "cts",
    )
    private val TEXT_EXTS = CODE_EXTS + setOf(
        "html", "htm", "css", "scss", "json", "md", "txt", "svg", "xml",
    )
    private val RESOLVE_EXTS = listOf(
        ".tsx", ".ts", ".jsx", ".js", ".mjs", ".mts", ".cts",
        ".css", ".scss", ".sass", ".json", ".svg",
    )
    private val ENTRY_CANDIDATES = listOf(
        "src/main.tsx", "src/main.jsx", "src/main.ts", "src/main.js",
        "src/main.mts", "src/main.mjs",
        "src/index.tsx", "src/index.jsx", "src/index.ts", "src/index.js",
        "src/index.mjs",
        "main.tsx", "main.jsx",
    )
    // HTML elements whose end tag is optional: valid markup omits
    // them (`<li>a<li>b</ul>`, `<p>one<p>two`), so tag balance
    // must not report them unclosed/mismatched.
    private val OPTIONAL_CLOSE_TAGS = setOf(
        "html", "head", "body", "p", "li", "dt", "dd", "tr", "td",
        "th", "thead", "tbody", "tfoot", "option", "optgroup",
        "colgroup", "caption",
    )
    private val VOID_TAGS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input",
        "link", "meta", "param", "source", "track", "wbr",
    )
    private val NODE_BUILTINS = setOf(
        "assert", "async_hooks", "buffer", "child_process",
        "constants", "crypto", "diagnostics_channel", "dns",
        "events", "fs", "http", "https", "inspector", "module",
        "net", "os", "path", "perf_hooks", "process",
        "querystring", "readline", "stream", "string_decoder",
        "test", "timers", "tls", "tty", "url", "util", "vm",
        "worker_threads", "zlib",
    )
    private val TSX_FRAGMENT_CLOSE_RE = Regex("""</>""")
    private val TSX_CLOSING_TAG_RE = Regex("""</[A-Za-z_${'$'}][\w${'$'}.]*\s*>""")
    private val TSX_OPEN_HTML_TAG_RE = Regex(
        """(?:^|[=({\[,:?!;\s]|return\s)<(?:div|span|section|article|main|header|footer|nav|aside|button|a|p|h[1-6]|ul|ol|li|form|input|label|textarea|select|option|img|svg|path|table|thead|tbody|tr|th|td|strong|em|code|pre|br|hr)\b(?:\s+[A-Za-z_:${'$'}][\w:-]*\s*=|\s*/?>)""",
        RegexOption.MULTILINE,
    )
    private val TOP_DECL_RE = Regex(
        """^(?:export\s+(?:default\s+)?)?(?:abstract\s+)?(const|let|class|type)\s+([A-Za-z_${'$'}][\w${'$'}]*)\b""",
    )
    private val TOP_FN_DECL_RE = Regex(
        """^(?:export\s+(?:default\s+)?)?(?:async\s+)?function\*?\s+([A-Za-z_${'$'}][\w${'$'}]*)\s*(?:<[^>]*>)?\s*\(""",
    )

    // ------------------------------------------------------------ public

    /**
     * Verify an in-memory project. [files] maps project-relative
     * paths to text contents; [knownPaths] additionally names files
     * whose contents were not loaded (images, fonts) so asset
     * imports/refs still resolve. [consoleEntries] are captured
     * preview console lines, `"error: ..."` / `"warn: ..."`.
     */
    fun verify(
        files: Map<String, String>,
        knownPaths: Set<String> = files.keys,
        consoleEntries: List<String> = emptyList(),
        listingTruncated: Boolean = false,
    ): BuildReport {
        val contents = LinkedHashMap<String, String>()
        for ((rawPath, text) in files) {
            val path = normalize(rawPath) ?: continue
            if (isSkipped(path) || ProjectFiles.isSecretPath(path)) continue
            contents[path] = text
        }
        val known = HashSet<String>()
        for (rawPath in knownPaths) {
            val path = normalize(rawPath) ?: continue
            if (isSkipped(path) || ProjectFiles.isSecretPath(path)) continue
            known.add(path)
        }
        known.addAll(contents.keys)

        val findings = ArrayList<BuildFinding>()
        fun add(
            severity: BuildSeverity, code: String, path: String?,
            line: Int?, message: String, fix: String,
        ) {
            findings.add(BuildFinding(severity, code, path, line, message, fix))
        }

        if (listingTruncated) {
            add(
                BuildSeverity.WARNING, "LISTING_TRUNCATED", null, null,
                "Project listing was truncated; some files were not checked.",
                "Remove generated/vendored folders (node_modules, dist) " +
                    "from the project so the whole site fits the check.",
            )
        }
        findings.addAll(consoleFindings(consoleEntries))

        // Case-only duplicate paths break imports on case-sensitive
        // tooling and confuse the preview server.
        val byLower = known.groupBy { it.lowercase() }
        for ((_, group) in byLower.toSortedMap()) {
            if (group.size > 1) {
                add(
                    BuildSeverity.WARNING, "DUPLICATE_PATH_CASE",
                    group.sorted().first(), null,
                    "Paths differ only by case: ${group.sorted().joinToString(", ")}.",
                    "Keep exactly one spelling and update every import to it.",
                )
            }
        }

        val kind = detectKind(contents, known)
        if (kind == "empty") {
            add(
                BuildSeverity.ERROR, "EMPTY_PROJECT", null, null,
                "The project has no files; there is nothing to preview or build.",
                "Create the scaffold first: index.html, package.json, " +
                    "src/main.tsx, src/App.tsx, src/index.css.",
            )
            return report(kind, contents.size, findings)
        }

        val pkg = parsePackageJson(contents, known, kind, ::add)
        // The module script index.html actually loads IS the entry,
        // whatever it is named (src/bootstrap.tsx, src/entry.ts):
        // insisting on main.* reported ENTRY_MISSING for a site
        // that mounts fine.
        val entry = ENTRY_CANDIDATES.firstOrNull { it in known }
            ?: htmlModuleEntries(contents["index.html"].orEmpty())
                .firstOrNull { it in known }
        checkScaffold(contents, known, kind, pkg, entry, ::add)
        checkIndexHtml(contents, known, kind, entry, ::add)
        checkImports(contents, known, pkg, ::add)
        for ((path, text) in contents.toSortedMap()) {
            val ext = path.substringAfterLast('.', "").lowercase()
            if (ext in CODE_EXTS) checkCodeSyntax(path, text, ::add)
            if (ext == "css" || ext == "scss") checkCssSyntax(path, text, ::add)
            if (ext in CODE_EXTS || ext == "html") {
                checkPlaceholders(path, text, ::add)
            }
        }
        checkTailwind(contents, known, kind, pkg, entry, ::add)
        return report(kind, contents.size, findings)
    }

    /**
     * Adapter over the sandbox project: lists via [ProjectFiles]
     * (secret paths already hidden there), reads only bounded text
     * files inside the canonical root, and verifies. Binary assets
     * contribute their paths only.
     */
    fun verifyProject(
        project: ProjectFiles,
        consoleEntries: List<String> = emptyList(),
        /**
         * Staged-but-unmerged contents (coder slice overlay):
         * replace/add these paths over the on-disk project.
         * Secret/skipped paths are dropped like on-disk ones.
         */
        overlayContents: Map<String, String> = emptyMap(),
        /**
         * Staged paths whose contents the caller could not
         * forward (over the read cap): named, not read, so the
         * check fails with OVERLAY_NOT_CHECKED and drops the stale
         * on-disk copy instead of passing it as the staged one.
         * Dropping the path entirely (the old Wiring cap) made
         * this error unreachable from the slice tool.
         */
        overlayNotCheckedPaths: Set<String> = emptySet(),
    ): BuildReport {
        val listed = try {
            project.listWithTruncation(".", true, MAX_LIST_ENTRIES)
        } catch (e: ProjectFileException) {
            return BuildReport(
                "unknown", 0,
                listOf(
                    BuildFinding(
                        BuildSeverity.ERROR, "PROJECT_UNREADABLE", null, null,
                        "Project could not be listed: ${e.message}",
                        "Re-open the chat project and run the check again.",
                    ),
                ),
            )
        }
        val known = LinkedHashSet<String>()
        val contents = LinkedHashMap<String, String>()
        var totalBytes = 0L
        val rootPath = project.root.canonicalPath
        for (info in listed.entries.sortedBy { it.path }) {
            if (info.isDirectory) continue
            val path = normalize(info.path) ?: continue
            if (isSkipped(path) || ProjectFiles.isSecretPath(path)) continue
            known.add(path)
            val ext = path.substringAfterLast('.', "").lowercase()
            if (ext !in TEXT_EXTS) continue
            if (info.sizeBytes > MAX_READ_BYTES) continue
            if (totalBytes + info.sizeBytes > MAX_TOTAL_BYTES) continue
            val file = File(project.root, path)
            val canonical = runCatching { file.canonicalFile }.getOrNull()
                ?: continue
            if (canonical.path != rootPath &&
                !canonical.path.startsWith(rootPath + File.separator)
            ) {
                continue // symlink escape: never read outside the project
            }
            val text = runCatching {
                canonical.readBytes().toString(Charsets.UTF_8)
            }.getOrNull() ?: continue
            if ('\u0000' in text) continue
            contents[path] = text
            totalBytes += info.sizeBytes
        }
        val overlayFindings = ArrayList<BuildFinding>()
        val notChecked = LinkedHashSet<String>()
        for ((rawPath, text) in overlayContents) {
            val path = normalize(rawPath) ?: continue
            if (isSkipped(path) || ProjectFiles.isSecretPath(path)) continue
            if (text.toByteArray(Charsets.UTF_8).size >
                MAX_READ_BYTES
            ) {
                notChecked.add(path)
                continue
            }
            contents[path] = text
            known.add(path)
        }
        for (rawPath in overlayNotCheckedPaths) {
            val path = normalize(rawPath) ?: continue
            if (isSkipped(path) || ProjectFiles.isSecretPath(path)) continue
            notChecked.add(path)
        }
        for (path in notChecked) {
            // Silently dropping an oversized staged file
            // checked the STALE on-disk version (or nothing)
            // and reported PASS for code never looked at.
            // ERROR, not WARNING: unchecked staged code must
            // never yield ok=true / PASS (summary, toolResult
            // and repairPrompt all key off report.ok). Keep
            // the path known so imports still resolve, and
            // drop the stale contents. A path named here wins
            // over any forwarded copy, and errors exactly once
            // however it was reported.
            contents.remove(path)
            known.add(path)
            overlayFindings.add(
                BuildFinding(
                    BuildSeverity.ERROR,
                    "OVERLAY_NOT_CHECKED", path, null,
                    "Staged $path is over " +
                        "${MAX_READ_BYTES / 1024} KB, so its " +
                        "staged contents were not checked.",
                    "Split $path into smaller files so the " +
                        "whole staged change fits the check.",
                ),
            )
        }
        val base = verify(
            contents, known, consoleEntries, listed.truncated,
        )
        if (overlayFindings.isEmpty()) return base
        return report(
            base.kind, base.filesChecked,
            base.findings + overlayFindings,
        )
    }

    /** Tool-result text for the model, with the repair-loop verdict. */
    fun toolResult(
        report: BuildReport,
        round: Int = 1,
        toolName: String = TOOL_NAME,
    ): String {
        val r = round.coerceIn(1, MAX_REPAIR_ROUNDS + 1)
        return buildString {
            append(report.summary(toolName))
            append(" [repair round ").append(minOf(r, MAX_REPAIR_ROUNDS))
            append('/').append(MAX_REPAIR_ROUNDS).append("]\n")
            if (report.findings.isEmpty()) {
                append("No findings. Scaffold, entry, imports, syntax " +
                    "balance and Tailwind pipeline all check out. " +
                    "This is a static check, not a bundler build — " +
                    "say exactly that, do not claim `vite build` passed.")
                return@buildString
            }
            for (f in report.findings.take(MAX_FINDINGS_LISTED)) {
                append("- [").append(f.severity.name).append("] ")
                if (f.path != null) {
                    append(f.path)
                    if (f.line != null) append(':').append(f.line)
                    append(' ')
                }
                append(f.code).append(": ").append(f.message)
                append(" Fix: ").append(f.fix).append('\n')
            }
            if (report.findings.size > MAX_FINDINGS_LISTED) {
                append("- … and ")
                    .append(report.findings.size - MAX_FINDINGS_LISTED)
                    .append(" more findings (fix the errors above first).\n")
            }
            when {
                report.ok -> append(
                    "No errors. Warnings are non-blocking; fix them if " +
                        "cheap, then finish. Do not claim a bundler " +
                        "build ran.",
                )
                r >= MAX_REPAIR_ROUNDS -> append(
                    "STOP: $MAX_REPAIR_ROUNDS repair rounds used and " +
                        "errors remain. Do not keep rewriting. Report " +
                        "honestly to the user exactly which errors " +
                        "still fail and what you tried.",
                )
                else -> append(
                    "Repair round ${r + 1} of $MAX_REPAIR_ROUNDS: fix " +
                        "ONLY the listed errors (root cause, exact " +
                        "paths above; never repeat an identical " +
                        "failing write), then call $toolName again " +
                        "with round=${r + 1}. Do not claim done while " +
                        "errors remain.",
                )
            }
        }
    }

    /**
     * Prompt for the next repair round, or null when the report
     * passes or the [MAX_REPAIR_ROUNDS] cap is exhausted (caller
     * must then stop and report honestly).
     */
    fun repairPrompt(report: BuildReport, round: Int): String? {
        if (report.ok || round > MAX_REPAIR_ROUNDS) return null
        return toolResult(report, round)
    }

    /** System-prompt section wiring the loop into the agent. */
    fun repairLoopInstruction(): String =
        "Build check + repair loop:\n" +
            "- After writing/editing site files, call verify_build " +
            "(alias run_check; same check, one shared budget) before " +
            "claiming done. It deterministically verifies scaffold " +
            "completeness, the index.html entry, import resolution, " +
            "TSX syntax balance and the Tailwind pipeline, plus any " +
            "captured preview console errors. It is a static check, " +
            "not a bundler build — never claim `vite build` passed.\n" +
            "- If it reports errors, fix only those errors " +
            "(root cause from the exact path/line given), then call " +
            "it again with round incremented. At most " +
            "$MAX_REPAIR_ROUNDS repair rounds; after that stop and " +
            "report honestly what still fails.\n" +
            "- Never present a site with verify_build errors as done."

    // ------------------------------------------- preview console hook

    /**
     * Idempotent in-page capture of console.error/warn, window
     * errors and unhandled rejections into `window.__wbConsole`
     * (capped, strings only). Injected by the preview server into
     * served HTML only — never written into the user's files.
     */
    const val PREVIEW_CONSOLE_HOOK_JS: String =
        "(function(){if(window.__wbConsoleHook)return;" +
            "window.__wbConsoleHook=true;var buf=window.__wbConsole=[];" +
            "function push(level,args){try{if(buf.length>=50)return;" +
            "var parts=[];for(var i=0;i<args.length;i++){" +
            "var a=args[i];parts.push(a&&a.stack?String(a.stack):" +
            "String(a));}buf.push(level+': '+parts.join(' ')" +
            ".slice(0,500));}catch(e){}}" +
            "['error','warn'].forEach(function(level){" +
            "var orig=console[level];console[level]=function(){" +
            "push(level,arguments);return orig.apply(console,arguments);};});" +
            "window.addEventListener('error',function(e){" +
            "push('error',[e.message||'Script error']);});" +
            "window.addEventListener('unhandledrejection',function(e){" +
            "push('error',['Unhandled rejection: '+(e.reason&&" +
            "e.reason.message?e.reason.message:String(e.reason))]);});})();"

    private const val HOOK_MARKER = "__wbConsoleHook"

    /** Insert the capture hook as the first script in <head>. */
    fun injectPreviewConsoleHook(html: String): String {
        if (HOOK_MARKER in html) return html
        val script = "<script>$PREVIEW_CONSOLE_HOOK_JS</script>"
        val headOpen = Regex("(?i)<head\\b[^>]*>").find(html)
        if (headOpen != null) {
            val at = headOpen.range.last + 1
            return html.substring(0, at) + script + html.substring(at)
        }
        val headClose = Regex("(?i)</head\\s*>").find(html)
        if (headClose != null) {
            val at = headClose.range.first
            return html.substring(0, at) + script + html.substring(at)
        }
        return script + html
    }

    /**
     * Captured preview console lines -> findings (secrets redacted).
     *
     * Known-benign noise is dropped, not reported: the Tailwind
     * Play CDN / browser build prints "cdn.tailwindcss.com should
     * not be used in production…" on EVERY preview load, and the
     * seeded scaffold uses that CDN by design — surfacing it made
     * the model burn repair rounds trying to "fix" the intended
     * setup (or rip the CDN out and unstyle the site). Same for
     * the browser's benign ResizeObserver loop notice. Exact
     * duplicates (StrictMode double-logging) collapse to one.
     */
    fun consoleFindings(entries: List<String>): List<BuildFinding> {
        val out = ArrayList<BuildFinding>()
        val seen = HashSet<String>()
        for (raw in entries.take(50)) {
            val text = AgentToolPolicy.redactSecrets(raw.trim())
                .take(300)
            if (text.isBlank() || !seen.add(text)) continue
            val lower = text.lowercase()
            if ("tailwind" in lower &&
                "should not be used in production" in lower
            ) {
                continue
            }
            if ("resizeobserver loop" in lower) continue
            // React reports its warnings through console.error with
            // a "Warning:" body; those are warnings, not build
            // failures, and must not block the repair loop.
            val body = text.substringAfter(':', text).trimStart()
            val isWarn = text.startsWith("warn:", ignoreCase = true) ||
                text.startsWith("warning:", ignoreCase = true) ||
                body.startsWith("Warning:", ignoreCase = true)
            out.add(
                BuildFinding(
                    if (isWarn) BuildSeverity.WARNING else BuildSeverity.ERROR,
                    if (isWarn) "PREVIEW_CONSOLE_WARN"
                    else "PREVIEW_CONSOLE_ERROR",
                    "index.html", null,
                    "Preview console: $text",
                    "Fix the runtime error in the source file it names, " +
                        "then reload the preview and re-run run_check.",
                ),
            )
            if (out.size >= 10) break
        }
        return out
    }

    // ------------------------------------------------------------ helpers

    private fun report(
        kind: String,
        filesChecked: Int,
        findings: List<BuildFinding>,
    ): BuildReport {
        val sorted = findings.sortedWith(
            compareBy<BuildFinding> { it.severity.ordinal }
                .thenBy { it.path ?: "" }
                .thenBy { it.line ?: 0 }
                .thenBy { it.code }
                .thenBy { it.message },
        )
        return BuildReport(kind, filesChecked, sorted)
    }

    private fun normalize(raw: String): String? {
        val cleaned = raw.trim().replace('\\', '/')
            .removePrefix("./").trim('/')
        if (cleaned.isEmpty() || '\u0000' in cleaned) return null
        val segments = cleaned.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty() || segments.any { it == ".." }) return null
        return segments.joinToString("/")
    }

    private fun isSkipped(path: String): Boolean =
        path.split('/').any { it in SKIPPED_DIRS }

    private fun lineAt(text: String, index: Int): Int {
        var line = 1
        var i = 0
        val end = minOf(index, text.length)
        while (i < end) {
            if (text[i] == '\n') line++
            i++
        }
        return line
    }

    /**
     * Live (not commented-out, not inside a string) import /
     * require of the React Vite plugin. A raw-text regex also
     * matched `// import react from '@vitejs/plugin-react'`,
     * pinning a vanilla project as React after the plugin was
     * deliberately disabled. [importsOf] masks comments and
     * string/template contents before trusting a keyword, so
     * reuse it (shared with BuildScaffold's disk-stack check).
     */
    internal fun hasLiveReactPluginImport(
        path: String,
        text: String,
    ): Boolean = importsOf(path, text).any {
        it.specifier == "@vitejs/plugin-react" ||
            it.specifier == "@vitejs/plugin-react-swc"
    }

    private fun detectKind(
        contents: Map<String, String>,
        known: Set<String>,
    ): String {
        if (known.isEmpty()) return "empty"
        val hasReactCode = known.any {
            val ext = it.substringAfterLast('.', "").lowercase()
            ext == "tsx" || ext == "jsx"
        }
        if (hasReactCode) return "react"
        // A src/main.js entry or a vite.config.* alone is NOT
        // React: the vanilla Vite JS/TS template has both, with
        // no react dep, no plugin and no root div, and calling
        // it react demanded the whole React scaffold from a
        // working vanilla site. React needs a real signal: code
        // importing react/react-dom, or the React Vite plugin
        // wired in a config. (main.tsx/main.jsx are covered by
        // the tsx/jsx check above.)
        val importsReact = contents.any { (path, text) ->
            path.substringAfterLast('.', "").lowercase() in
                CODE_EXTS &&
                importsOf(path, text).any {
                    packageNameOf(it.specifier) in
                        setOf("react", "react-dom")
                }
        }
        if (importsReact) return "react"
        val vitePluginReact = contents.any { (path, text) ->
            Regex(
                """(^|/)vite\.config\.(js|ts|mjs|cjs|mts|cts)$""",
            ).containsMatchIn(path) &&
                hasLiveReactPluginImport(path, text)
        }
        if (vitePluginReact) return "react"
        // A standalone index.html is a plain site even when a
        // package.json happens to mention react (tooling/widget
        // dep, a script named "react"): demanding the React
        // scaffold there was a false-positive error cascade.
        if ("index.html" in known) return "plain-html"
        // No entry document: an actual react dependency (parsed,
        // not a substring a script name could fake) is the only
        // remaining React signal. peerDependencies (the HOST
        // provides react — a library/widget manifest) and
        // optionalDependencies (may never install) are NOT a
        // signal this project is a React app.
        val deps = HashSet<String>()
        val root = Json.parseOrNull(contents["package.json"])
            ?.asObject()
        for (field in listOf("dependencies", "devDependencies")) {
            root?.get(field)?.asObject()?.keys?.let { deps.addAll(it) }
        }
        if ("react" in deps || "react-dom" in deps) return "react"
        return "unknown"
    }

    private class PackageInfo(
        val deps: Set<String>,
        val scripts: Set<String>,
        val valid: Boolean,
    )

    private fun parsePackageJson(
        contents: Map<String, String>,
        known: Set<String>,
        kind: String,
        add: AddFinding,
    ): PackageInfo? {
        val text = contents["package.json"] ?: run {
            // Present on disk but not loaded (oversized/binary):
            // claiming it missing sent the model to recreate a
            // manifest that exists. Deps are simply unknown
            // (valid=false suppresses dep findings downstream).
            if ("package.json" in known) {
                add(
                    BuildSeverity.WARNING, "PACKAGE_JSON_NOT_CHECKED",
                    "package.json", null,
                    "package.json exists but was too large to " +
                        "load, so dependencies were not checked.",
                    "Shrink package.json; a manifest that large " +
                        "is itself a problem.",
                )
                return PackageInfo(emptySet(), emptySet(), valid = false)
            }
            return null
        }
        val root = Json.parseOrNull(text)?.asObject()
        if (root == null) {
            add(
                BuildSeverity.ERROR, "PACKAGE_JSON_INVALID",
                "package.json", null,
                "package.json is not valid JSON; no bundler can read it.",
                "Rewrite package.json as strict JSON (double quotes, " +
                    "no trailing commas, no comments).",
            )
            return PackageInfo(emptySet(), emptySet(), valid = false)
        }
        val deps = HashSet<String>()
        val depVersions = LinkedHashMap<String, String>()
        for (field in listOf(
            "dependencies", "devDependencies", "peerDependencies",
            "optionalDependencies",
        )) {
            val obj = root[field]?.asObject() ?: continue
            deps.addAll(obj.keys)
            for ((name, ver) in obj.entries) {
                val spec = ver.asStringOrNull() ?: continue
                if (name !in depVersions) depVersions[name] = spec
            }
        }
        // bundledDependencies is an ARRAY of names, not an object.
        for (field in listOf("bundledDependencies", "bundleDependencies")) {
            root[field]?.asArray()?.items
                ?.mapNotNull { it.asStringOrNull() }
                ?.let { deps.addAll(it) }
        }
        val reactSpec = depVersions["react"]
        val reactDomSpec = depVersions["react-dom"]
        if (reactSpec != null && reactDomSpec != null) {
            val reactMajor = parseMajorVersion(reactSpec)
            val reactDomMajor = parseMajorVersion(reactDomSpec)
            if (reactMajor != null && reactDomMajor != null &&
                reactMajor != reactDomMajor
            ) {
                add(
                    BuildSeverity.ERROR, "REACT_VERSION_MISMATCH",
                    "package.json", null,
                    "\"react\" ($reactSpec) and \"react-dom\" ($reactDomSpec) " +
                        "have mismatched major versions ($reactMajor vs $reactDomMajor).",
                    "Align \"react\" and \"react-dom\" to the same major version in package.json.",
                )
            }
        }
        val scripts = root["scripts"]?.asObject()?.keys ?: emptySet()
        if (kind == "react") {
            for (needed in listOf("react", "react-dom")) {
                if (needed !in deps) {
                    add(
                        BuildSeverity.ERROR, "DEPENDENCY_MISSING",
                        "package.json", null,
                        "\"$needed\" is not in package.json dependencies.",
                        "Add \"$needed\" to dependencies (same major " +
                            "version as the other React package).",
                    )
                }
            }
            if ("build" !in scripts) {
                add(
                    BuildSeverity.WARNING, "BUILD_SCRIPT_MISSING",
                    "package.json", null,
                    "package.json has no \"build\" script.",
                    "Add scripts: \"dev\": \"vite\", \"build\": \"vite build\".",
                )
            }
        }
        return PackageInfo(deps, scripts, valid = true)
    }

    private fun parseMajorVersion(spec: String): Int? {
        val trimmed = spec.trim()
        if (trimmed.isEmpty() ||
            trimmed.startsWith("workspace:", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("git+", ignoreCase = true) ||
            trimmed.startsWith("file:", ignoreCase = true) ||
            trimmed.equals("latest", ignoreCase = true) ||
            trimmed == "*"
        ) {
            return null
        }
        val cleaned = trimmed.trimStart('^', '~', '>', '<', '=', 'v', 'V', ' ')
        val digits = cleaned.takeWhile { it.isDigit() }
        return digits.toIntOrNull()
    }

    private fun checkScaffold(
        contents: Map<String, String>,
        known: Set<String>,
        kind: String,
        pkg: PackageInfo?,
        entry: String?,
        add: AddFinding,
    ) {
        if ("index.html" !in known) {
            add(
                BuildSeverity.ERROR, "INDEX_HTML_MISSING", "index.html",
                null,
                "index.html is missing; the preview and every bundler " +
                    "need it as the entry document.",
                "Create index.html at the project root with a root " +
                    "div and a module script to the entry file.",
            )
        }
        if (kind != "react") {
            if (kind == "unknown") {
                add(
                    BuildSeverity.ERROR, "SCAFFOLD_UNKNOWN", null, null,
                    "No index.html and no React entry found; this does " +
                        "not look like a website project yet.",
                    "Create index.html (plain site) or the React " +
                        "scaffold: index.html, package.json, " +
                        "src/main.tsx, src/App.tsx, src/index.css.",
                )
            }
            return
        }
        if (pkg == null) {
            add(
                BuildSeverity.ERROR, "PACKAGE_JSON_MISSING",
                "package.json", null,
                "React code exists but package.json is missing; " +
                    "dependencies cannot be installed or built.",
                "Create package.json with react, react-dom, vite, " +
                    "@vitejs/plugin-react, typescript and tailwindcss.",
            )
        }
        if (entry == null) {
            add(
                BuildSeverity.ERROR, "ENTRY_MISSING", "src/main.tsx",
                null,
                "No entry file (src/main.tsx / main.jsx / index.tsx) " +
                    "exists to mount the app.",
                "Create src/main.tsx importing ./index.css and ./App, " +
                    "rendering <App /> into the root div with createRoot.",
            )
        } else {
            val entryText = contents[entry].orEmpty()
            if (entry !in contents) {
                // Present but not loaded (oversized): ENTRY_EMPTY
                // here sent the model to overwrite a real entry.
                add(
                    BuildSeverity.WARNING, "ENTRY_NOT_CHECKED",
                    entry, null,
                    "Entry file $entry exists but was too large " +
                        "to load, so its mount code was not checked.",
                    "Split $entry; an entry file that large " +
                        "should delegate to components.",
                )
            } else if (entryText.isBlank()) {
                add(
                    BuildSeverity.ERROR, "ENTRY_EMPTY", entry, null,
                    "Entry file $entry is empty; nothing mounts.",
                    "Write the createRoot mount code into $entry.",
                )
            } else if ("createRoot" !in entryText &&
                "ReactDOM.render" !in entryText &&
                ".render(" !in entryText
            ) {
                add(
                    BuildSeverity.WARNING, "ENTRY_NO_RENDER", entry,
                    null,
                    "$entry never calls createRoot/render; the page " +
                        "will stay blank.",
                    "Mount the app: createRoot(document." +
                        "getElementById('root')!).render(<App />).",
                )
            }
            val rootId = entryRootId(entryText)
            val html = contents["index.html"]
            if (rootId != null && html != null &&
                !htmlHasId(stripHtmlComments(html), rootId)
            ) {
                add(
                    BuildSeverity.ERROR, "ROOT_DIV_MISMATCH",
                    "index.html", null,
                    "Entry mounts into #$rootId but index.html has " +
                        "no element with id=\"$rootId\".",
                    "Add <div id=\"$rootId\"></div> to index.html " +
                        "(or change the entry to the existing id).",
                )
            }
        }
        // App may live at src/App.tsx, src/app/App.tsx,
        // src/App/index.tsx, … — any App component file counts.
        val hasApp = known.any {
            Regex("""(^|/)App\.(tsx|jsx|ts|js)$""").containsMatchIn(it) ||
                Regex("""(^|/)App/index\.(tsx|jsx|ts|js)$""")
                    .containsMatchIn(it)
        }
        if (!hasApp) {
            add(
                BuildSeverity.WARNING, "APP_COMPONENT_MISSING",
                "src/App.tsx", null,
                "No src/App.tsx (or .jsx) root component found.",
                "Create src/App.tsx exporting the root component " +
                    "and import it from the entry file.",
            )
        }
        val usesTs = known.any {
            val ext = it.substringAfterLast('.', "").lowercase()
            ext == "ts" || ext == "tsx"
        }
        if (usesTs && known.none {
                Regex("""^tsconfig(\..+)?\.json$""").matches(it)
            }
        ) {
            add(
                BuildSeverity.WARNING, "TSCONFIG_MISSING",
                "tsconfig.json", null,
                "TypeScript files exist but no tsconfig.json.",
                "Add tsconfig.json with jsx: react-jsx, module: " +
                    "ESNext, moduleResolution: bundler, strict: true.",
            )
        }
        val hasViteConfig = known.any {
            it.startsWith("vite.config.")
        }
        // No config is fine when the React plugin is not a
        // dependency either (Vite's esbuild handles JSX alone);
        // warn only when the plugin is installed but never wired.
        if (!hasViteConfig && pkg != null &&
            "@vitejs/plugin-react" in pkg.deps
        ) {
            add(
                BuildSeverity.WARNING, "VITE_CONFIG_MISSING",
                "vite.config.ts", null,
                "vite is a dependency but no vite.config.* exists; " +
                    "the React plugin will not run.",
                "Add vite.config.ts with @vitejs/plugin-react " +
                    "(and @tailwindcss/vite for Tailwind v4).",
            )
        }
        for ((path, text) in contents) {
            val ext = path.substringAfterLast('.', "").lowercase()
            if (ext in CODE_EXTS && text.isBlank() && path != entry &&
                !path.endsWith(".d.ts")
            ) {
                add(
                    BuildSeverity.WARNING, "FILE_EMPTY", path, null,
                    "$path is empty.",
                    "Write the real content or delete the file and " +
                        "its imports.",
                )
            }
        }
    }

    private fun checkIndexHtml(
        contents: Map<String, String>,
        known: Set<String>,
        kind: String,
        entry: String?,
        add: AddFinding,
    ) {
        val html = contents["index.html"] ?: return
        if (html.isBlank()) {
            add(
                BuildSeverity.ERROR, "INDEX_HTML_EMPTY", "index.html",
                null, "index.html is empty.",
                "Write the full entry document (doctype, head, " +
                    "root div, module script).",
            )
            return
        }
        // Commented-out markup is not markup: a retired
        // <script src="/old.js"> or <div id="root"> inside
        // <!-- … --> must neither satisfy nor fail checks.
        // Blanked in place so line numbers stay exact.
        val live = stripHtmlComments(html)
        if (!live.trimStart('\uFEFF', ' ', '\t', '\n', '\r')
                .startsWith("<!doctype", ignoreCase = true)
        ) {
            add(
                BuildSeverity.WARNING, "DOCTYPE_MISSING", "index.html",
                1, "index.html has no <!DOCTYPE html>.",
                "Start index.html with <!DOCTYPE html>.",
            )
        }
        if (!Regex("(?i)<title\\b[^>]*>\\s*\\S").containsMatchIn(live)) {
            add(
                BuildSeverity.WARNING, "TITLE_MISSING", "index.html",
                null, "index.html has no non-empty <title>.",
                "Add a real <title> naming the site.",
            )
        }
        // Mount id need not literally be "root": an entry mounting
        // #app into <div id=app> (unquoted is valid HTML) is fine.
        val mountId = entryRootId(
            entry?.let { contents[it] }.orEmpty(),
        )
        if (kind == "react" && !htmlHasId(live, "root") &&
            !(mountId != null && htmlHasId(live, mountId))
        ) {
            add(
                BuildSeverity.ERROR, "ROOT_DIV_MISSING", "index.html",
                null,
                "index.html has no <div id=\"root\"> for React to mount into.",
                "Add <div id=\"root\"></div> inside <body>.",
            )
        }
        // Local script/link/img references must exist in the
        // project. Match the WHOLE tag first: the old regex
        // stopped at src=, so the perfectly valid
        // <script src="/src/main.tsx" type="module"> (type
        // after src) read as "no module entry" and failed
        // every repair round. Unquoted attributes count too.
        val tagRegex = Regex("""(?i)<(script|link|img)\b[^>]*>""")
        // Whitespace before the attribute name: data-src= /
        // data-type="module" are not src/type (lazy-load
        // placeholders were reported as missing files).
        val attrRegex = Regex(
            """(?i)[\s](?:src|href)\s*=\s*(?:['"]([^'"]+)['"]|([^\s>]+))""",
        )
        val moduleEntries = ArrayList<String>()
        for (match in tagRegex.findAll(live)) {
            val tag = match.groupValues[1].lowercase()
            val tagText = match.value
            val attr = attrRegex.find(tagText) ?: continue
            val ref = (attr.groupValues[1].ifEmpty {
                attr.groupValues[2]
            }).trim()
            val line = lineAt(live, match.range.first)
            if (tag == "script" &&
                Regex(
                    """(?i)[\s]type\s*=\s*(?:['"]module['"]|module(?=[\s>]))""",
                ).containsMatchIn(tagText) &&
                !Regex("""^[A-Za-z][A-Za-z0-9+.-]*:""")
                    .containsMatchIn(ref) && !ref.startsWith("//")
            ) {
                resolveHtmlRef(ref)?.let { moduleEntries.add(it) }
            }
            // Any scheme (http:, DATA:, blob:, tel:, …, any case)
            // or protocol-relative ref is external, not a file.
            if (ref.isEmpty() || ref.startsWith("#") ||
                ref.startsWith("//") ||
                Regex("""^[A-Za-z][A-Za-z0-9+.-]*:""")
                    .containsMatchIn(ref)
            ) {
                continue
            }
            val resolved = resolveHtmlRef(ref)
            // Vite serves public/ at the site root: /vite.svg
            // and /generated/hero.png live at public/vite.svg
            // and public/generated/hero.png. Without this,
            // every favicon/generated image was a false
            // HTML_REF_MISSING error burning repair rounds.
            val exists = resolved != null &&
                (resolved in known || "public/$resolved" in known)
            if (!exists) {
                add(
                    if (tag == "img") BuildSeverity.WARNING
                    else BuildSeverity.ERROR,
                    "HTML_REF_MISSING", "index.html", line,
                    "<$tag> references \"$ref\" which does not exist " +
                        "in the project.",
                    "Create ${resolved ?: ref} (or " +
                        "public/${resolved ?: ref} for a " +
                        "root-served asset), or fix the reference " +
                        "to an existing file.",
                )
            }
        }
        if (kind == "react") {
            if (moduleEntries.isEmpty()) {
                add(
                    BuildSeverity.ERROR, "ENTRY_SCRIPT_MISSING",
                    "index.html", null,
                    "index.html loads no <script type=\"module\"> entry; " +
                        "the React app never starts.",
                    "Add <script type=\"module\" " +
                        "src=\"/${entry ?: "src/main.tsx"}\"></script> " +
                        "before </body>.",
                )
            } else if (entry != null && entry !in moduleEntries) {
                // Extra module scripts beside the entry are fine;
                // only flag when NONE of them loads the entry.
                val resolved = moduleEntries.firstOrNull { it in known }
                if (resolved != null) {
                    add(
                        BuildSeverity.WARNING, "ENTRY_SCRIPT_MISMATCH",
                        "index.html", null,
                        "index.html entry script points to $resolved " +
                            "but the scaffold entry is $entry.",
                        "Point the module script at /$entry (or " +
                            "delete the unused entry file).",
                    )
                }
            }
        }
        checkTagBalance("index.html", html, isHtml = true, add)
    }

    /** Blank <!-- … --> (incl. unterminated) keeping length/lines. */
    private fun stripHtmlComments(html: String): String {
        fun blank(m: MatchResult): String =
            m.value.map { if (it == '\n') '\n' else ' ' }
                .joinToString("")
        var out = Regex("""(?s)<!--.*?-->""").replace(html) { blank(it) }
        out = Regex("""(?s)<!--.*$""").replace(out) { blank(it) }
        return out
    }

    /** id="root" / id='root' / id=root; value match is exact-case. */
    private fun htmlHasId(html: String, id: String): Boolean =
        Regex(
            """(?i:[\s]id\s*=\s*)(?:['"]""" + Regex.escape(id) +
                """['"]|""" + Regex.escape(id) + """(?=[\s>/]))""",
        ).containsMatchIn(html)

    /** Mount element id from getElementById/querySelector('#…'). */
    private fun entryRootId(entryText: String): String? =
        Regex("""getElementById\(\s*['"]([^'"]+)['"]\s*\)""")
            .find(entryText)?.groupValues?.get(1)
            ?: Regex("""querySelector\(\s*['"]#([\w-]+)['"]\s*\)""")
                .find(entryText)?.groupValues?.get(1)

    /** Resolved local paths of every <script type="module" src>. */
    private fun htmlModuleEntries(html: String): List<String> {
        val live = stripHtmlComments(html)
        val out = ArrayList<String>()
        for (match in Regex("""(?i)<script\b[^>]*>""").findAll(live)) {
            val tagText = match.value
            if (!Regex(
                    """(?i)[\s]type\s*=\s*(?:['"]module['"]|module(?=[\s>]))""",
                ).containsMatchIn(tagText)
            ) {
                continue
            }
            val attr = Regex(
                """(?i)[\s]src\s*=\s*(?:['"]([^'"]+)['"]|([^\s>]+))""",
            ).find(tagText) ?: continue
            val ref = attr.groupValues[1].ifEmpty { attr.groupValues[2] }
            if (Regex("""^[A-Za-z][A-Za-z0-9+.-]*:""")
                    .containsMatchIn(ref) || ref.startsWith("//")
            ) {
                continue
            }
            resolveHtmlRef(ref)?.let { out.add(it) }
        }
        return out
    }

    /**
     * "/src/main.tsx" / "./src/main.tsx" / "src/main.tsx?v=1" ->
     * path. Browsers also resolve "assets/../src/main.tsx" and
     * percent-encoding ("/my%20image.png" -> "my image.png");
     * both used to read as missing files.
     */
    private fun resolveHtmlRef(ref: String): String? {
        val clean = percentDecode(
            ref.substringBefore('?').substringBefore('#'),
        )
        if (clean.isBlank()) return null
        val segments = ArrayList<String>()
        for (seg in clean.replace('\\', '/').split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) {
                    segments.removeAt(segments.lastIndex)
                }
                else -> segments.add(seg)
            }
        }
        return segments.joinToString("/").ifEmpty { null }
    }

    private fun percentDecode(text: String): String {
        if ('%' !in text) return text
        val bytes = ArrayList<Byte>()
        var i = 0
        while (i < text.length) {
            val hex = if (text[i] == '%' && i + 2 < text.length) {
                text.substring(i + 1, i + 3).toIntOrNull(16)
            } else {
                null
            }
            if (hex != null) {
                bytes.add(hex.toByte())
                i += 3
            } else {
                bytes.addAll(
                    text[i].toString().toByteArray(Charsets.UTF_8)
                        .toList(),
                )
                i++
            }
        }
        return bytes.toByteArray().toString(Charsets.UTF_8)
    }

    // ------------------------------------------------------------ imports

    private class ImportRef(
        val specifier: String,
        val line: Int,
        val defaultName: String?,
        val named: List<String>,
        val isTypeOnly: Boolean,
    )

    private val IMPORT_REGEX = Regex(
        """(?m)^[ \t]*(?:import|export)\s+(?:type\s+)?""" +
            """(?:([^'";]*?)\s+from\s+)?['"]([^'"]+)['"]""",
    )
    private val SIDE_EFFECT_IMPORT_REGEX = Regex(
        """(?m)^[ \t]*import\s+['"]([^'"]+)['"]""",
    )
    private val DYNAMIC_IMPORT_REGEX = Regex(
        """\b(?:import|require)\s*\(\s*['"]([^'"]+)['"]\s*\)""",
    )
    // @import plus the SCSS module rules: an unresolved
    // @use/@forward breaks the Sass build exactly like an
    // unresolved @import, but neither was checked at all.
    // Group 1 = at-rule, group 2 = specifier.
    private val CSS_IMPORT_REGEX = Regex(
        """@(import|use|forward)\s+(?:url\(\s*)?['"]([^'"]+)['"]""",
    )

    /**
     * Blank CSS/SCSS comments in place (length/newlines kept,
     * string contents untouched so specifiers survive): a
     * commented-out `@import "./old.css";` is not an import,
     * and scanning raw text reported it unresolved. `//` is a
     * comment only in SCSS — in plain CSS it is part of
     * url(http://…) values.
     */
    private fun maskCssComments(text: String, scss: Boolean): String {
        val out = text.toCharArray()
        var i = 0
        var quote = '\u0000'
        while (i < text.length) {
            val c = text[i]
            val next = if (i + 1 < text.length) text[i + 1] else '\u0000'
            when {
                quote != '\u0000' -> {
                    if (c == '\\') i++
                    else if (c == quote || c == '\n') quote = '\u0000'
                    i++
                }
                c == '\'' || c == '"' -> { quote = c; i++ }
                c == '/' && next == '*' -> {
                    val end = text.indexOf("*/", i + 2)
                    val stop = if (end < 0) text.length else end + 2
                    for (j in i until stop) {
                        if (out[j] != '\n') out[j] = ' '
                    }
                    i = stop
                }
                scss && c == '/' && next == '/' -> {
                    var j = i
                    while (j < text.length && text[j] != '\n') {
                        out[j] = ' '
                        j++
                    }
                    i = j
                }
                else -> i++
            }
        }
        return String(out)
    }

    private fun importsOf(path: String, text: String): List<ImportRef> {
        val masked = maskCode(text)
        val out = ArrayList<ImportRef>()
        fun live(index: Int): Boolean =
            index < masked.length && !masked[index].isWhitespace() &&
                masked[index] == text[index]
        for (m in IMPORT_REGEX.findAll(text)) {
            if (!live(m.range.first) &&
                !live(text.indexOfFirst { !it.isWhitespace() }
                    .coerceAtLeast(m.range.first))
            ) {
                // Keyword blanked in the mask => inside comment/string.
                val kw = text.indexOf("import", m.range.first)
                    .takeIf { it in m.range }
                    ?: text.indexOf("export", m.range.first)
                if (kw < 0 || !live(kw)) continue
            }
            val clause = m.groupValues[1].trim()
            val spec = m.groupValues[2]
            if (clause.isEmpty()) continue // side-effect, handled below
            out.add(
                ImportRef(
                    specifier = spec,
                    line = lineAt(text, m.range.first),
                    defaultName = defaultImportName(clause),
                    named = namedImports(clause),
                    isTypeOnly = clause.startsWith("type ") ||
                        Regex("""^\s*(?:import|export)\s+type\b""")
                            .containsMatchIn(m.value),
                ),
            )
        }
        for (m in SIDE_EFFECT_IMPORT_REGEX.findAll(text)) {
            val kw = text.indexOf("import", m.range.first)
            if (kw < 0 || !live(kw)) continue
            out.add(
                ImportRef(
                    m.groupValues[1], lineAt(text, m.range.first),
                    null, emptyList(), false,
                ),
            )
        }
        for (m in DYNAMIC_IMPORT_REGEX.findAll(text)) {
            if (!live(m.range.first)) continue
            out.add(
                ImportRef(
                    m.groupValues[1], lineAt(text, m.range.first),
                    null, emptyList(), false,
                ),
            )
        }
        return out.distinctBy { it.specifier to it.line }
            .sortedWith(compareBy({ it.line }, { it.specifier }))
    }

    private fun defaultImportName(clause: String): String? {
        val head = clause.substringBefore('{').trim().trimEnd(',')
            .trim()
        if (head.isEmpty() || head.startsWith("*")) return null
        val name = head.substringBefore(' ').trim()
        return name.takeIf { Regex("""^[A-Za-z_$][\w$]*$""").matches(it) }
    }

    private fun namedImports(clause: String): List<String> {
        val braced = Regex("""\{([^}]*)\}""").find(clause)
            ?.groupValues?.get(1) ?: return emptyList()
        return braced.split(',').mapNotNull { part ->
            val name = part.trim().removePrefix("type ").trim()
                .substringBefore(" as ").trim()
            name.takeIf { Regex("""^[A-Za-z_$][\w$]*$""").matches(it) }
        }
    }

    private class Exports(
        val hasDefault: Boolean,
        val named: Set<String>,
        val hasStar: Boolean,
    )

    private fun exportsOf(text: String): Exports {
        val masked = maskCode(text)
        val named = HashSet<String>()
        for (m in Regex(
            """\bexport\s+(?:default\s+)?(?:declare\s+)?(?:async\s+)?""" +
                """(?:function\*?|class|const|let|var|interface|type|enum|namespace|abstract\s+class)\s+([A-Za-z_$][\w$]*)""",
        ).findAll(masked)) {
            named.add(m.groupValues[1])
        }
        // export const {a, b: c} = obj / export const [a, b] = arr
        for (m in Regex(
            """\bexport\s+(?:declare\s+)?(?:const|let|var)\s*""" +
                """[\{\[]([^\}\]]*)[\}\]]""",
        ).findAll(masked)) {
            for (part in m.groupValues[1].split(',')) {
                val name = part.trim().substringAfter(':').trim()
                    .substringBefore('=').trim()
                    .removePrefix("...")
                if (Regex("""^[A-Za-z_$][\w$]*$""").matches(name)) {
                    named.add(name)
                }
            }
        }
        // export const a = 1, b = 2 (later declarators)
        for (m in Regex(
            """\bexport\s+(?:declare\s+)?(?:const|let|var)\s+""" +
                """[^;\n]*,\s*([A-Za-z_$][\w$]*)\s*=""",
        ).findAll(masked)) {
            named.add(m.groupValues[1])
        }
        // `export { App as default }` / `export { default } from
        // './App'` IS the default export, just spelled without
        // the `export default` keyword pair: counting only that
        // pair reported DEFAULT_EXPORT_MISSING for a file whose
        // default import resolves fine.
        var bracedDefault = false
        for (m in Regex("""\bexport\s*\{([^}]*)\}""").findAll(masked)) {
            for (part in m.groupValues[1].split(',')) {
                val name = part.trim().removePrefix("type ").trim()
                    .substringAfter(" as ").trim()
                if (name == "default") bracedDefault = true
                if (Regex("""^[A-Za-z_$][\w$]*$""").matches(name)) {
                    named.add(name)
                }
            }
        }
        // CommonJS: module.exports = {...} is a default export
        // whose named keys this heuristic cannot enumerate, so
        // it also suppresses named-export findings (hasStar).
        val commonJs = Regex("""\bmodule\.exports\b|\bexports\.[A-Za-z_$]""")
            .containsMatchIn(masked) ||
            // TS `export = Foo` is the default export.
            Regex("""\bexport\s*=""").containsMatchIn(masked)
        return Exports(
            hasDefault = commonJs || bracedDefault ||
                Regex("""\bexport\s+default\b""")
                    .containsMatchIn(masked),
            named = named,
            hasStar = commonJs ||
                Regex("""\bexport\s*\*\s*(?:as\s+\w+\s+)?from\b""")
                    .containsMatchIn(masked),
        )
    }

    /** Resolve a relative/alias specifier to a known project path. */
    private fun resolveSpecifier(
        fromPath: String,
        specifier: String,
        known: Set<String>,
    ): String? {
        // Candidate bases: "@/x" is src/x by convention but some
        // scaffolds map @ to the project root; "~/x" likewise.
        // Root-absolute "/x" may be a public/ asset (Vite serves
        // public/ at /), in code and CSS @import alike.
        val bases = when {
            specifier.startsWith("@/") -> listOf(
                "src/" + specifier.removePrefix("@/"),
                specifier.removePrefix("@/"),
            )
            specifier.startsWith("~/") -> listOf(
                "src/" + specifier.removePrefix("~/"),
                specifier.removePrefix("~/"),
            )
            specifier.startsWith("/") -> listOf(
                specifier.trimStart('/'),
                "public/" + specifier.trimStart('/'),
            )
            specifier.startsWith("./") || specifier.startsWith("../") -> {
                val dir = fromPath.substringBeforeLast('/', "")
                val segments = ArrayList<String>()
                if (dir.isNotEmpty()) segments.addAll(dir.split('/'))
                for (seg in specifier.split('/')) {
                    when (seg) {
                        "", "." -> Unit
                        ".." -> if (segments.isEmpty()) return null
                        else segments.removeAt(segments.lastIndex)
                        else -> segments.add(seg)
                    }
                }
                listOf(segments.joinToString("/"))
            }
            else -> return null
        }
        for (base in bases) {
            val clean = percentDecode(
                base.substringBefore('?').substringBefore('#'),
            )
            if (clean in known) return clean
            // TS ESM convention: './foo.js' names foo.ts on disk
            // (likewise .jsx->.tsx, .mjs->.mts, .cjs->.cts).
            for ((written, actual) in listOf(
                ".js" to listOf(".ts", ".tsx"),
                ".jsx" to listOf(".tsx"),
                ".mjs" to listOf(".mts"),
                ".cjs" to listOf(".cts"),
            )) {
                if (clean.endsWith(written)) {
                    val stem = clean.removeSuffix(written)
                    for (ext in actual) {
                        if (stem + ext in known) return stem + ext
                    }
                }
            }
            for (ext in RESOLVE_EXTS + ".d.ts") {
                if (clean + ext in known) return clean + ext
            }
            // SCSS partial: @import './variables' -> _variables.scss
            val dir = clean.substringBeforeLast('/', "")
            val name = clean.substringAfterLast('/')
            val partial = if (dir.isEmpty()) "_$name" else "$dir/_$name"
            for (ext in listOf(".scss", ".sass", ".css")) {
                if (partial + ext in known) return partial + ext
            }
            for (ext in RESOLVE_EXTS + ".d.ts") {
                val index = "$clean/index$ext"
                if (index in known) return index
            }
            // SCSS module directory: @use './theme' ->
            // theme/_index.scss (the partial spelling).
            for (ext in listOf(".scss", ".sass", ".css")) {
                val index = "$clean/_index$ext"
                if (index in known) return index
            }
        }
        return null
    }

    private fun packageNameOf(specifier: String): String {
        val clean = specifier.removePrefix("node:")
        return if (clean.startsWith("@")) {
            clean.split('/').take(2).joinToString("/")
        } else {
            clean.substringBefore('/')
        }
    }

    private fun checkImports(
        contents: Map<String, String>,
        known: Set<String>,
        pkg: PackageInfo?,
        add: AddFinding,
    ) {
        val exportsCache = HashMap<String, Exports>()
        for ((path, text) in contents.toSortedMap()) {
            val ext = path.substringAfterLast('.', "").lowercase()
            if (ext == "css" || ext == "scss") {
                val live = maskCssComments(text, scss = ext == "scss")
                for (m in CSS_IMPORT_REGEX.findAll(live)) {
                    val rule = m.groupValues[1]
                    val spec = m.groupValues[2]
                    if (spec.startsWith("http") || spec.startsWith("data:")) {
                        continue
                    }
                    if ((spec.startsWith(".") || spec.startsWith("/") ||
                            spec.startsWith("@/") ||
                            spec.startsWith("~/")) &&
                        resolveSpecifier(path, spec, known) == null
                    ) {
                        add(
                            BuildSeverity.ERROR, "IMPORT_UNRESOLVED",
                            path, lineAt(text, m.range.first),
                            "@$rule \"$spec\" does not resolve to a file.",
                            "Create the imported stylesheet or fix the path.",
                        )
                    }
                }
                continue
            }
            if (ext !in CODE_EXTS) continue
            for (imp in importsOf(path, text)) {
                val spec = imp.specifier
                val isRelative = spec.startsWith(".") ||
                    spec.startsWith("@/") || spec.startsWith("~/") ||
                    spec.startsWith("/")
                if (!isRelative) {
                    if (spec.startsWith("virtual:") ||
                        spec.startsWith("data:")
                    ) {
                        continue
                    }
                    val pkgName = packageNameOf(spec)
                    if (pkgName in NODE_BUILTINS) continue
                    if (pkg != null && pkg.valid &&
                        pkgName !in pkg.deps
                    ) {
                        add(
                            BuildSeverity.ERROR, "DEPENDENCY_NOT_DECLARED",
                            path, imp.line,
                            "Imports \"$spec\" but \"$pkgName\" is not " +
                                "in package.json; the build will fail " +
                                "to resolve it.",
                            "Add \"$pkgName\" to package.json " +
                                "dependencies, or remove the import " +
                                "and use what is already installed.",
                        )
                    }
                    continue
                }
                val resolved = resolveSpecifier(path, spec, known)
                if (resolved == null) {
                    add(
                        BuildSeverity.ERROR, "IMPORT_UNRESOLVED",
                        path, imp.line,
                        "Import \"$spec\" does not resolve to any " +
                            "project file.",
                        "Create the missing file (check spelling/" +
                            "case and extension) or fix the import " +
                            "path in $path.",
                    )
                    continue
                }
                val targetText = contents[resolved] ?: continue
                val targetExt = resolved.substringAfterLast('.', "")
                    .lowercase()
                if (targetExt !in CODE_EXTS) continue
                val exports = exportsCache.getOrPut(resolved) {
                    exportsOf(targetText)
                }
                if (imp.defaultName != null && !exports.hasDefault &&
                    !exports.hasStar
                ) {
                    add(
                        BuildSeverity.ERROR, "DEFAULT_EXPORT_MISSING",
                        path, imp.line,
                        "Default-imports ${imp.defaultName} from " +
                            "\"$spec\" ($resolved) but that file has " +
                            "no default export.",
                        "Add `export default` in $resolved, or change " +
                            "the import to a named import { ... }.",
                    )
                }
                if (!exports.hasStar) {
                    for (name in imp.named) {
                        if (name !in exports.named &&
                            !(name == "default" && exports.hasDefault)
                        ) {
                            add(
                                BuildSeverity.ERROR,
                                "NAMED_EXPORT_MISSING",
                                path, imp.line,
                                "Imports { $name } from \"$spec\" " +
                                    "($resolved) but no export named " +
                                    "$name was found there.",
                                "Export $name from $resolved or fix " +
                                    "the import name (check spelling/case).",
                            )
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------- syntax (basic)

    private class MaskResult(
        val text: String,
        /** (index, what) for unterminated string/comment/template. */
        val unterminated: List<Pair<Int, String>>,
    )

    private fun maskCode(src: String): String = maskCodeFull(src).text

    /**
     * The `/` of `</div>` / `</>`: without this, single-line JSX
     * (`<span>x</span></div>`) masked everything between the two
     * closing slashes as a regex literal and reported both tags
     * unclosed.
     */
    private fun isJsxClosingSlash(src: String, index: Int): Boolean =
        index > 0 && src[index - 1] == '<' &&
            (src.startsWith("/>", index) ||
                Regex("""^/[A-Za-z][\w.-]*\s*>""")
                    .containsMatchIn(src.substring(index)))

    /**
     * Blank comments, string/template/regex contents while keeping
     * length, newlines and delimiters, so offsets/lines in the mask
     * match the original. Template `${...}` expressions stay live.
     * A quote after a letter is JSX text (Don't), not a string.
     */
    private fun maskCodeFull(src: String): MaskResult {
        val out = src.toCharArray()
        val unterminated = ArrayList<Pair<Int, String>>()
        fun blank(from: Int, toExclusive: Int) {
            for (i in from until minOf(toExclusive, out.size)) {
                if (out[i] != '\n') out[i] = ' '
            }
        }
        fun prevSignificant(index: Int): Char? {
            var i = index - 1
            while (i >= 0 && src[i].isWhitespace()) i--
            return if (i >= 0) src[i] else null
        }
        fun prevWord(index: Int): String {
            var i = index - 1
            while (i >= 0 && src[i].isWhitespace()) i--
            val end = i + 1
            while (i >= 0 && (src[i].isLetterOrDigit() || src[i] == '_')) i--
            return src.substring(i + 1, end)
        }
        val exprPrevChars = setOf(
            '(', ',', '=', ':', '[', '!', '&', '|', '?', ';', '{',
            '}', '+', '-', '*', '%', '<', '>', '~', '^',
        )
        val exprPrevWords = setOf(
            "return", "typeof", "case", "in", "of", "new", "delete",
            "void", "yield", "await", "import", "from", "throw",
        )
        fun inExpression(index: Int): Boolean {
            val prev = prevSignificant(index) ?: return true
            if (prev == '>') {
                // `=> "x"` is an expression; `<p>"quoted"</p>`
                // is JSX text — the quote there is not a string
                // delimiter (treating it as one reported an
                // unterminated string for ordinary quoted copy).
                var j = index - 1
                while (j >= 0 && src[j].isWhitespace()) j--
                return j > 0 && src[j - 1] == '='
            }
            if (prev in exprPrevChars) return true
            return prevWord(index) in exprPrevWords
        }

        var i = 0
        var braceDepth = 0
        // Brace depth at each open template `${`.
        val templateDepths = ArrayDeque<Int>()
        var inTemplate = false
        var templateStart = -1
        while (i < src.length) {
            val c = src[i]
            val next = if (i + 1 < src.length) src[i + 1] else '\u0000'
            if (inTemplate) {
                when {
                    c == '\\' -> { blank(i, i + 2); i += 2 }
                    c == '`' -> { inTemplate = false; i++ }
                    c == '$' && next == '{' -> {
                        inTemplate = false
                        templateDepths.addLast(braceDepth)
                        braceDepth++
                        i += 2
                    }
                    else -> { blank(i, i + 1); i++ }
                }
                continue
            }
            when {
                c == '/' && next == '/' -> {
                    var j = i
                    while (j < src.length && src[j] != '\n') j++
                    blank(i, j); i = j
                }
                c == '/' && next == '*' -> {
                    val end = src.indexOf("*/", i + 2)
                    if (end < 0) {
                        unterminated.add(i to "block comment")
                        blank(i, src.length); i = src.length
                    } else {
                        blank(i, end + 2); i = end + 2
                    }
                }
                (c == '\'' || c == '"') && inExpression(i) -> {
                    var j = i + 1
                    var closed = false
                    while (j < src.length) {
                        if (src[j] == '\\') { j += 2; continue }
                        if (src[j] == c) { closed = true; break }
                        if (src[j] == '\n') break
                        j++
                    }
                    if (!closed) {
                        unterminated.add(i to "string literal")
                        blank(i + 1, j); i = j
                    } else {
                        blank(i + 1, j); i = j + 1
                    }
                }
                c == '`' && inExpression(i) -> {
                    inTemplate = true; templateStart = i; i++
                }
                c == '/' && inExpression(i) &&
                    !isJsxClosingSlash(src, i) -> {
                    // Possible regex literal: look ahead for its end
                    // on this line; otherwise it is division.
                    var j = i + 1
                    var inClass = false
                    var closed = false
                    while (j < src.length && src[j] != '\n') {
                        when {
                            src[j] == '\\' -> j++
                            src[j] == '[' -> inClass = true
                            src[j] == ']' -> inClass = false
                            src[j] == '/' && !inClass -> {
                                closed = true; break
                            }
                        }
                        j++
                    }
                    if (closed && j > i + 1) {
                        blank(i + 1, j); i = j + 1
                        while (i < src.length && src[i].isLetter()) i++
                    } else {
                        i++
                    }
                }
                c == '{' -> { braceDepth++; i++ }
                c == '}' -> {
                    braceDepth--
                    if (templateDepths.isNotEmpty() &&
                        braceDepth == templateDepths.last()
                    ) {
                        templateDepths.removeLast()
                        inTemplate = true
                    }
                    i++
                }
                else -> i++
            }
        }
        if (inTemplate) {
            unterminated.add(templateStart to "template literal")
        }
        return MaskResult(String(out), unterminated)
    }

    private fun checkBalance(
        path: String,
        masked: String,
        add: AddFinding,
        code: String = "SYNTAX_UNBALANCED",
    ) {
        val pairs = mapOf(')' to '(', ']' to '[', '}' to '{')
        val stack = ArrayDeque<Pair<Char, Int>>()
        var reported = 0
        for (i in masked.indices) {
            val c = masked[i]
            when (c) {
                '(', '[', '{' -> stack.addLast(c to i)
                ')', ']', '}' -> {
                    val top = stack.lastOrNull()
                    if (top == null || top.first != pairs[c]) {
                        if (reported < MAX_PER_FILE) {
                            add(
                                BuildSeverity.ERROR, code, path,
                                lineAt(masked, i),
                                "Unmatched '$c' with no matching " +
                                    "'${pairs[c]}' before it.",
                                "Remove the stray '$c' or add the " +
                                    "missing '${pairs[c]}' — check the " +
                                    "block ending at this line.",
                            )
                            reported++
                        }
                        if (top != null) stack.removeLast()
                    } else {
                        stack.removeLast()
                    }
                }
            }
        }
        if (stack.isNotEmpty() && reported < MAX_PER_FILE) {
            val shown = stack.takeLast(5).joinToString(", ") {
                "'${it.first}' at line ${lineAt(masked, it.second)}"
            }
            add(
                BuildSeverity.ERROR, code, path,
                lineAt(masked, stack.last().second),
                "Unclosed bracket(s): $shown.",
                "Add the missing closing bracket(s) so every " +
                    "( [ { opened in $path is closed.",
            )
        }
    }

    private fun checkCodeSyntax(
        path: String,
        text: String,
        add: AddFinding,
    ) {
        val mask = maskCodeFull(text)
        for ((index, what) in mask.unterminated.take(MAX_PER_FILE)) {
            add(
                BuildSeverity.ERROR, "SYNTAX_UNTERMINATED", path,
                lineAt(text, index),
                "Unterminated $what starting here.",
                "Close the $what (check for a missing quote, " +
                    "backtick or */) in $path.",
            )
        }
        checkBalance(path, mask.text, add)
        // `export { x as default }` counts too: pairing it with
        // an `export default` is the same duplicate-default
        // syntax error, spelled the other way.
        val defaultExports = Regex("""\bexport\s+default\b""")
            .findAll(mask.text).count() +
            Regex("""\bexport\s*\{[^}]*\bas\s+default\b[^}]*\}""")
                .findAll(mask.text).count() +
            Regex("""\bexport\s*\{\s*default\s*\}\s*from\b""")
                .findAll(mask.text).count()
        if (defaultExports > 1) {
            add(
                BuildSeverity.ERROR, "DUPLICATE_DEFAULT_EXPORT", path,
                null,
                "$path has $defaultExports default exports; only one " +
                    "is allowed.",
                "Keep one `export default` and make the others " +
                    "named exports.",
            )
        }
        val ext = path.substringAfterLast('.', "").lowercase()
        if (ext == "ts" && !path.lowercase().endsWith(".d.ts")) {
            checkTsxInPlainTs(path, text, mask.text, add)
        }
        if (ext == "ts" || ext == "tsx" || ext == "js" || ext == "jsx" ||
            ext == "mts" || ext == "mjs" || ext == "cjs"
        ) {
            if (!path.lowercase().endsWith(".d.ts")) {
                checkDuplicateTopLevelDeclarations(path, text, mask.text, add)
            }
        }
        if (ext == "tsx" || ext == "jsx") {
            checkTagBalance(path, text, isHtml = false, add)
            for ((attr, replacement) in listOf(
                "class" to "className", "for" to "htmlFor",
            )) {
                // Whitespace before the name: obj.class = … and
                // data-class= are not JSX attributes.
                val m = Regex("""[\s]$attr\s*=""").find(mask.text)
                if (m != null) {
                    add(
                        BuildSeverity.WARNING, "JSX_ATTR_NAME", path,
                        lineAt(text, m.range.first),
                        "JSX uses $replacement, not $attr (React " +
                            "warns and may drop it).",
                        "Rename $attr= to $replacement= in $path.",
                    )
                }
            }
        }
    }

    private fun checkTsxInPlainTs(
        path: String,
        rawText: String,
        masked: String,
        add: AddFinding,
    ) {
        val hit = TSX_FRAGMENT_CLOSE_RE.find(masked)
            ?: TSX_CLOSING_TAG_RE.find(masked)
            ?: TSX_OPEN_HTML_TAG_RE.find(masked)
            ?: return
        add(
            BuildSeverity.ERROR, "TSX_IN_TS_FILE", path,
            lineAt(rawText, hit.range.first),
            "$path has JSX syntax in a plain .ts file; TypeScript/Vite will reject it.",
            "Rename $path to ${path.dropLast(3)}.tsx (and update imports if explicitly suffixed).",
        )
    }

    private fun checkDuplicateTopLevelDeclarations(
        path: String,
        rawText: String,
        masked: String,
        add: AddFinding,
    ) {
        val seenValues = HashMap<String, Int>()
        val seenTypes = HashMap<String, Int>()
        var braceDepth = 0
        var parenDepth = 0
        var bracketDepth = 0
        var reported = 0
        var lineStart = 0
        val len = masked.length
        while (lineStart <= len && reported < MAX_PER_FILE) {
            val nl = masked.indexOf('\n', lineStart)
            val lineEnd = if (nl < 0) len else nl
            if (braceDepth == 0 && parenDepth == 0 && bracketDepth == 0) {
                val line = masked.substring(lineStart, lineEnd)
                val trimmed = line.trimStart()
                if (trimmed.isNotEmpty() && !trimmed.startsWith("declare ")) {
                    val valueOrTypeMatch = TOP_DECL_RE.find(trimmed)
                    val fnMatch = if (valueOrTypeMatch == null) {
                        TOP_FN_DECL_RE.find(trimmed)
                    } else {
                        null
                    }
                    if (valueOrTypeMatch != null) {
                        val kw = valueOrTypeMatch.groupValues[1]
                        val ident = valueOrTypeMatch.groupValues[2]
                        val lineNum = lineAt(rawText, lineStart)
                        val dup = when (kw) {
                            "type" -> {
                                val prev = seenTypes.putIfAbsent(ident, lineNum)
                                prev != null
                            }
                            "class" -> {
                                val prevV = seenValues.putIfAbsent(ident, lineNum)
                                val prevT = seenTypes.putIfAbsent(ident, lineNum)
                                prevV != null || prevT != null
                            }
                            else -> {
                                val prev = seenValues.putIfAbsent(ident, lineNum)
                                prev != null
                            }
                        }
                        if (dup) {
                            reported++
                            add(
                                BuildSeverity.ERROR, "DUPLICATE_DECLARATION", path,
                                lineNum,
                                "Duplicate top-level $kw declaration \"$ident\" in $path.",
                                "Remove or rename the duplicate \"$ident\" declaration in $path.",
                            )
                        }
                    } else if (fnMatch != null) {
                        // Distinguish real function bodies (`function f(...) {`) from
                        // TypeScript overload signatures (`function f(x: string): void;`).
                        val tail = masked.substring(lineStart, minOf(len, lineEnd + 240))
                        val bracePos = tail.indexOf('{')
                        val semiPos = tail.indexOf(';')
                        val isImplementation = bracePos >= 0 && (semiPos < 0 || bracePos < semiPos)
                        if (isImplementation) {
                            val ident = fnMatch.groupValues[1]
                            val lineNum = lineAt(rawText, lineStart)
                            val prev = seenValues.putIfAbsent(ident, lineNum)
                            if (prev != null) {
                                reported++
                                add(
                                    BuildSeverity.ERROR, "DUPLICATE_DECLARATION", path,
                                    lineNum,
                                    "Duplicate top-level function declaration \"$ident\" in $path.",
                                    "Keep one implementation of \"$ident\" or combine overloads into it.",
                                )
                            }
                        }
                    }
                }
            }
            for (i in lineStart until lineEnd) {
                when (masked[i]) {
                    '{' -> braceDepth++
                    '}' -> if (braceDepth > 0) braceDepth--
                    '(' -> parenDepth++
                    ')' -> if (parenDepth > 0) parenDepth--
                    '[' -> bracketDepth++
                    ']' -> if (bracketDepth > 0) bracketDepth--
                }
            }
            if (nl < 0) break
            lineStart = nl + 1
        }
    }

    private fun checkCssSyntax(
        path: String,
        text: String,
        add: AddFinding,
    ) {
        val mask = maskCodeFull(text)
        // CSS strings follow ':'/'(' etc.; balance braces only.
        val bracesOnly = mask.text.map {
            if (it == '{' || it == '}') it else if (it == '\n') it else ' '
        }.joinToString("")
        checkBalance(path, bracesOnly, add, code = "CSS_UNBALANCED")
    }

    private fun checkPlaceholders(
        path: String,
        text: String,
        add: AddFinding,
    ) {
        // TODO/FIXME only as a comment marker or "TODO:" label:
        // a Todo app's heading or a "todo" feature word is real
        // content, not a placeholder. Lorem ipsum always is.
        val m = Regex(
            """(?i)(?://|/\*|<!--|\{/\*)\s*(TODO|FIXME)\b""" +
                """|\b(TODO|FIXME)\s*:|\b(lorem ipsum)\b""",
        ).find(text) ?: return
        add(
            BuildSeverity.WARNING, "PLACEHOLDER_LEFT", path,
            lineAt(text, m.range.first),
            "Placeholder text \"${m.value}\" left in $path.",
            "Replace it with the real finished content before " +
                "calling the site done.",
        )
    }

    /**
     * JSX/HTML tag balance. Heuristic but deterministic: outside
     * any open tag, a `<name` only counts as JSX after an expression
     * position (`=`, `(`, `&&`, `?`, `return`, ...), so generics
     * (`useState<Foo>`) and comparisons (`a < b`) are not tags;
     * inside open JSX, `<name` is a child element.
     */
    private fun checkTagBalance(
        path: String,
        text: String,
        isHtml: Boolean,
        add: AddFinding,
    ) {
        var masked = if (isHtml) {
            var t = Regex("""(?s)<!--.*?-->""")
                .replace(text) { " ".repeat(it.value.length) }
            t = Regex("""(?is)(<script\b[^>]*>).*?(</script\s*>)""")
                .replace(t) {
                    it.groupValues[1] +
                        " ".repeat(
                            it.value.length -
                                it.groupValues[1].length -
                                it.groupValues[2].length,
                        ) + it.groupValues[2]
                }
            Regex("""(?is)(<style\b[^>]*>).*?(</style\s*>)""")
                .replace(t) {
                    it.groupValues[1] +
                        " ".repeat(
                            it.value.length -
                                it.groupValues[1].length -
                                it.groupValues[2].length,
                        ) + it.groupValues[2]
                }
        } else {
            maskCode(text)
        }
        // Preserve newlines blanked above (length kept, lines kept
        // only if replacement kept them; rebuild line map from text).
        masked = masked.mapIndexed { idx, ch ->
            if (text[idx] == '\n') '\n' else ch
        }.joinToString("")

        val stack = ArrayDeque<Pair<String, Int>>()
        var reported = 0
        var i = 0
        fun prevSignificant(index: Int): Char? {
            var j = index - 1
            while (j >= 0 && masked[j].isWhitespace()) j--
            return if (j >= 0) masked[j] else null
        }
        fun prevWord(index: Int): String {
            var j = index - 1
            while (j >= 0 && masked[j].isWhitespace()) j--
            val end = j + 1
            while (j >= 0 && (masked[j].isLetterOrDigit() ||
                    masked[j] == '_')
            ) {
                j--
            }
            return masked.substring(j + 1, end)
        }
        while (i < masked.length) {
            if (masked[i] != '<' || i + 1 >= masked.length) {
                i++; continue
            }
            val next = masked[i + 1]
            val closing = next == '/'
            val nameStart = if (closing) i + 2 else i + 1
            if (nameStart >= masked.length) break
            val fragment = masked[nameStart] == '>'
            if (!fragment && !masked[nameStart].isLetter()) {
                i++; continue
            }
            var nameEnd = nameStart
            while (nameEnd < masked.length &&
                (masked[nameEnd].isLetterOrDigit() ||
                    masked[nameEnd] in "._-")
            ) {
                nameEnd++
            }
            val name = if (fragment) "" else
                masked.substring(nameStart, nameEnd)
            // Find the tag's '>' respecting { } attribute expressions.
            var j = nameEnd
            var braceDepth = 0
            var tagEnd = -1
            while (j < masked.length) {
                when (masked[j]) {
                    '{' -> braceDepth++
                    '}' -> if (braceDepth > 0) braceDepth--
                    '>' -> if (braceDepth == 0) { tagEnd = j; break }
                    '<' -> if (braceDepth == 0 && !isHtml) break
                }
                j++
            }
            if (tagEnd < 0) {
                if (!closing && reported < MAX_PER_FILE &&
                    (isHtml || stack.isNotEmpty())
                ) {
                    add(
                        BuildSeverity.ERROR, "TAG_UNTERMINATED", path,
                        lineAt(text, i),
                        "Tag <${name.ifEmpty { "" }}> is never closed " +
                            "with '>'.",
                        "Finish the tag in $path (missing '>' or a " +
                            "stray '<' inside it).",
                    )
                    reported++
                }
                i++
                continue
            }
            if (closing) {
                val top = stack.lastOrNull()
                when {
                    top != null && top.first == name -> stack.removeLast()
                    stack.any { it.first == name } -> {
                        // Valid HTML omits optional end tags:
                        // </ul> implicitly closes an open <li>,
                        // </body> an open <p>. Only a non-optional
                        // intervening tag is a real mismatch.
                        val intervening = stack.takeLastWhile {
                            it.first != name
                        }
                        val implicitOk = isHtml && intervening.all {
                            it.first.lowercase() in OPTIONAL_CLOSE_TAGS
                        }
                        if (!implicitOk && reported < MAX_PER_FILE) {
                            add(
                                BuildSeverity.ERROR, "TAG_MISMATCH",
                                path, lineAt(text, i),
                                "</$name> closes while " +
                                    "<${top?.first}> (line " +
                                    "${top?.let { lineAt(text, it.second) }}) " +
                                    "is still open inside it.",
                                "Close <${top?.first}> before " +
                                    "</$name>, or fix the nesting.",
                            )
                            reported++
                        }
                        while (stack.isNotEmpty() &&
                            stack.last().first != name
                        ) {
                            stack.removeLast()
                        }
                        if (stack.isNotEmpty()) stack.removeLast()
                    }
                    // Stray closing tag: only an error when we are
                    // plausibly inside JSX/HTML already (avoids
                    // flagging `a </ b`-shaped code).
                    stack.isNotEmpty() || isHtml -> {
                        if (reported < MAX_PER_FILE) {
                            add(
                                BuildSeverity.ERROR, "TAG_STRAY_CLOSE",
                                path, lineAt(text, i),
                                "</$name> has no matching opening tag.",
                                "Remove </$name> or add its opening " +
                                    "<$name> in $path.",
                            )
                            reported++
                        }
                    }
                }
                i = tagEnd + 1
                continue
            }
            // Generic parameter list, not JSX: <T,>(x: T) => x,
            // <T extends Foo>(...) and <T = string>(...) — a JSX
            // tag name is never followed by ',', 'extends' or
            // '='. Without this every generic arrow in .tsx was
            // TAG_UNCLOSED.
            if (!isHtml && !closing &&
                Regex("""^\s*(,|extends\b|=)""").containsMatchIn(
                    masked.substring(nameEnd, tagEnd),
                )
            ) {
                i = tagEnd + 1
                continue
            }
            // Opening tag: expression-position gate outside JSX.
            if (!isHtml && stack.isEmpty()) {
                val prev = prevSignificant(i)
                val okPrev = prev == null || prev in "(=,;:?[{!&|>" ||
                    prevWord(i) == "return"
                if (!okPrev) {
                    i = tagEnd + 1
                    continue
                }
            }
            val selfClosing = masked.substring(nameEnd, tagEnd)
                .trimEnd().endsWith("/")
            if (!selfClosing &&
                !(isHtml && name.lowercase() in VOID_TAGS)
            ) {
                stack.addLast(name to i)
            }
            i = tagEnd + 1
        }
        val unclosed = if (isHtml) {
            stack.filter {
                it.first.lowercase() !in OPTIONAL_CLOSE_TAGS
            }
        } else {
            stack.toList()
        }
        if (unclosed.isNotEmpty() && reported < MAX_PER_FILE) {
            val shown = unclosed.takeLast(5).joinToString(", ") {
                "<${it.first.ifEmpty { "" }}> at line " +
                    lineAt(text, it.second)
            }
            add(
                BuildSeverity.ERROR, "TAG_UNCLOSED", path,
                lineAt(text, unclosed.last().second),
                "Unclosed tag(s): $shown.",
                "Add the matching closing tag(s) in $path " +
                    "(void elements like <br /> and <img /> must " +
                    "self-close in JSX).",
            )
        }
    }

    // ------------------------------------------------------------ tailwind

    // Strong tokens are unmistakably Tailwind (spacing scale,
    // colour scale, arbitrary values). Weak tokens (flex,
    // container, border, …) are also perfectly ordinary custom
    // CSS class names: a hand-styled site with className=
    // "container" must not be told its Tailwind pipeline is
    // missing. Weak tokens count only in combination (>= 3
    // distinct in one class list).
    private val UTILITY_STRONG = Regex(
        """\b(?:mx-auto|my-auto|text-(?:xs|sm|base|lg|xl|\dxl|left|center|right|white|black|gray-\d+)|""" +
            """bg-(?:[a-z]+-\d+|white|black|transparent)|p[xytrbl]?-\d+|m[xytrbl]?-\d+|""" +
            """w-(?:full|screen|\d+/\d+|\d+)|h-(?:full|screen|\d+/\d+|\d+)|""" +
            """rounded-\w+|shadow-\w+|font-(?:bold|semibold|medium|normal|extrabold|light)|""" +
            """items-(?:center|start|end|baseline|stretch)|justify-(?:center|between|start|end|around|evenly)|""" +
            """gap-\d+|space-[xy]-\d+|border-\d+|min-h-screen|min-w-full|max-w-\w+|""" +
            """leading-\w+|tracking-\w+|grid-cols-\d+|col-span-\d+|flex-(?:col|row|wrap|1|none)|""" +
            """inset-0|top-\d+|bottom-\d+|left-\d+|right-\d+|z-\d+|opacity-\d+|""" +
            """duration-\d+|cursor-pointer|object-(?:cover|contain)|aspect-(?:video|square)|""" +
            """overflow-(?:hidden|auto|scroll)|whitespace-nowrap|pointer-events-none|""" +
            """select-none|sr-only|antialiased|truncate|shrink-0|order-\d+|ring-\d+|""" +
            """(?:bg|text|w|h|p[xytrbl]?|m[xytrbl]?)-\[)""",
    )
    private val UTILITY_WEAK = Regex(
        """\b(?:flex|grid|block|inline-block|hidden|relative|absolute|""" +
            """fixed|sticky|container|rounded|shadow|border|uppercase|""" +
            """lowercase|capitalize|italic|underline|transition|grow)\b""",
    )

    private fun classListIsUtility(classText: String): Boolean {
        if (UTILITY_STRONG.containsMatchIn(classText)) return true
        val weak = UTILITY_WEAK.findAll(classText)
            .map { it.value }.toSet()
        return weak.size >= 3
    }

    private fun checkTailwind(
        contents: Map<String, String>,
        known: Set<String>,
        kind: String,
        pkg: PackageInfo?,
        entry: String?,
        add: AddFinding,
    ) {
        val cssFiles = contents.filterKeys {
            it.substringAfterLast('.', "").lowercase() in
                setOf("css", "scss")
        }
        fun stripCssComments(css: String): String =
            Regex("""(?s)/\*.*?\*/""").replace(css, " ")
        val directivesCss = cssFiles.filterValues {
            val css = stripCssComments(it)
            Regex("""@tailwind\s+(base|components|utilities)""")
                .containsMatchIn(css) ||
                Regex(
                    """@import\s+(?:url\(\s*)?['"]tailwindcss/""" +
                        """(base|components|utilities)['"]""",
                ).containsMatchIn(css)
        }.keys
        val v4Css = cssFiles.filterValues {
            Regex(
                """@import\s+(?:url\(\s*)?['"]tailwindcss""" +
                    """(?:/[^'"]*)?['"]""",
            ).containsMatchIn(stripCssComments(it))
        }.keys
        // Proper config filenames only: docs/tailwind.config.md
        // or a .bak copy is not a pipeline. Shallowest wins.
        val configFile = known.filter {
            Regex(
                """(^|/)tailwind\.config\.(js|ts|mjs|cjs|mts|cts)$""",
            ).containsMatchIn(it)
        }.minByOrNull { it.count { c -> c == '/' } }
        val hasPostcssConfig = known.any {
            Regex(
                """(^|/)postcss\.config\.(js|ts|mjs|cjs|mts|cts)$""" +
                    """|(^|/)\.postcssrc(\.(js|json|yaml|yml))?$""",
            ).containsMatchIn(it)
        } || contents["package.json"]?.contains("\"postcss\"") == true
        val viteConfig = contents.entries.filter {
            Regex(
                """(^|/)vite\.config\.(js|ts|mjs|cjs|mts|cts)$""",
            ).containsMatchIn(it.key)
        }.minByOrNull { it.key.count { c -> c == '/' } }
        val vitePlugin = viteConfig?.value?.let {
            Regex(
                """(?:from|import|require\()\s*['"]@tailwindcss/vite['"]""",
            ).containsMatchIn(it)
        } == true
        val html = stripHtmlComments(contents["index.html"].orEmpty())
        // CDN counts only as an actual script src: a mention in
        // text/a comment generates no utilities, and a commented
        // -out CDN tag must not mask a missing pipeline.
        val cdn = Regex(
            """(?i)<script\b[^>]*[\s]src\s*=\s*(?:['"][^'"]*""" +
                """(?:cdn\.tailwindcss\.com|@tailwindcss/browser)""" +
                """[^'"]*['"]|[^\s>]*(?:cdn\.tailwindcss\.com|""" +
                """@tailwindcss/browser)[^\s>]*)""",
        ).containsMatchIn(html)
        val hasTailwindDep = pkg?.deps?.any {
            it == "tailwindcss" || it == "@tailwindcss/vite" ||
                it == "@tailwindcss/postcss"
        } == true
        val pipeline = directivesCss.isNotEmpty() || v4Css.isNotEmpty() ||
            configFile != null || vitePlugin || cdn

        var utilityFile: String? = null
        for ((path, rawText) in contents.toSortedMap()) {
            val ext = path.substringAfterLast('.', "").lowercase()
            if (ext !in CODE_EXTS && ext != "html") continue
            val text = if (ext == "html") {
                stripHtmlComments(rawText)
            } else {
                rawText
            }
            // Every class list shape: className="…", class="…",
            // className={`… ${…} …`}, and expression containers
            // like className={cn("…", cond && "…")} /
            // className={cond ? "…" : "…"} (all string literals
            // in the container form one class list).
            val classLists = ArrayList<String>()
            for (m in Regex(
                """(?:className|[\s]class)\s*=\s*['"]([^'"]*)['"]""",
            ).findAll(text)) {
                classLists.add(m.groupValues[1])
            }
            for (m in Regex(
                """className\s*=\s*\{\s*`([^`]*)`""",
            ).findAll(text)) {
                classLists.add(m.groupValues[1])
            }
            for (m in Regex(
                """className\s*=\s*\{([^}]*)\}""",
            ).findAll(text)) {
                val literals = Regex("""['"`]([^'"`]*)['"`]""")
                    .findAll(m.groupValues[1])
                    .joinToString(" ") { it.groupValues[1] }
                if (literals.isNotBlank()) classLists.add(literals)
            }
            if (classLists.any { classListIsUtility(it) }) {
                utilityFile = path
                break
            }
        }

        // Plain-HTML counts too: utility classes in index.html
        // with no CDN script (and no build pipeline) render
        // unstyled exactly like the React case, but the
        // react-only gate let it PASS.
        if (utilityFile != null && !pipeline) {
            add(
                BuildSeverity.ERROR, "TAILWIND_NOT_SET_UP", utilityFile,
                null,
                "Tailwind utility classes are used (e.g. in " +
                    "$utilityFile) but no Tailwind pipeline exists: " +
                    "no @tailwind directives / @import \"tailwindcss\" " +
                    "stylesheet, no tailwind.config, no " +
                    "@tailwindcss/vite plugin, no CDN. The site will " +
                    "render unstyled.",
                "Set up Tailwind: add tailwindcss (+ " +
                    "@tailwindcss/vite for v4, or postcss + " +
                    "tailwind.config for v3), put the directives in " +
                    "the stylesheet and load it — or, for a plain " +
                    "HTML page, add the Tailwind Play CDN script " +
                    "to index.html.",
            )
        }
        if (directivesCss.isNotEmpty() && configFile == null &&
            !hasPostcssConfig && !vitePlugin
        ) {
            add(
                BuildSeverity.WARNING, "TAILWIND_CONFIG_MISSING",
                directivesCss.first(), null,
                "@tailwind directives exist but no tailwind.config.* " +
                    "or postcss.config.* was found (Tailwind v3 " +
                    "needs both to generate utilities).",
                "Add tailwind.config.js with content: " +
                    "['./index.html', './src/**/*.{ts,tsx}'] and " +
                    "postcss.config.js with tailwindcss + " +
                    "autoprefixer — or migrate the CSS to v4 " +
                    "@import \"tailwindcss\" with @tailwindcss/vite.",
            )
        }
        if ((directivesCss.isNotEmpty() || v4Css.isNotEmpty()) &&
            pkg != null && pkg.valid && !hasTailwindDep && !cdn
        ) {
            add(
                BuildSeverity.WARNING, "TAILWIND_DEP_MISSING",
                "package.json", null,
                "Tailwind CSS is used but tailwindcss is not in " +
                    "package.json dependencies.",
                "Add tailwindcss (and @tailwindcss/vite for v4) " +
                    "to package.json devDependencies.",
            )
        }
        if (configFile != null) {
            val configText = contents[configFile].orEmpty()
            if ("content" in configText && "src" !in configText) {
                add(
                    BuildSeverity.WARNING, "TAILWIND_CONTENT_GLOB",
                    configFile, null,
                    "$configFile content globs do not mention src/; " +
                        "utilities used in components will be purged.",
                    "Set content: ['./index.html', " +
                        "'./src/**/*.{js,ts,jsx,tsx}'].",
                )
            }
        }
        // The stylesheet only applies if something reachable
        // imports it: the entry directly, App/a component, a
        // CSS @import chain from an entry-imported stylesheet,
        // or a <link> in index.html. Checking only the entry's
        // own imports flagged all of those working shapes.
        // Skipped when utilities are unused (an orphan sheet is
        // harmless), when the CDN generates utilities anyway,
        // and when the entry was too large to load.
        val tailwindCss = (directivesCss + v4Css).toSet()
        if (kind == "react" && entry != null && entry in contents &&
            tailwindCss.isNotEmpty() && utilityFile != null && !cdn
        ) {
            val reachableCss = HashSet<String>()
            val queue = ArrayDeque<String>()
            fun enqueue(path: String?) {
                if (path != null && reachableCss.add(path)) {
                    queue.addLast(path)
                }
            }
            for (imp in importsOf(entry, contents[entry].orEmpty())) {
                val resolved = resolveSpecifier(
                    entry, imp.specifier, known,
                )
                if (resolved != null &&
                    resolved.substringAfterLast('.', "").lowercase() in
                    setOf("css", "scss")
                ) {
                    enqueue(resolved)
                }
            }
            for (m in Regex(
                """(?i)<link\b[^>]*[\s]href\s*=\s*""" +
                    """(?:['"]([^'"]+)['"]|([^\s>]+))""",
            ).findAll(html)) {
                val ref = m.groupValues[1].ifEmpty { m.groupValues[2] }
                val resolved = resolveHtmlRef(ref)
                if (resolved != null && resolved in known) {
                    enqueue(resolved)
                }
            }
            while (queue.isNotEmpty()) {
                val cssPath = queue.removeFirst()
                val cssText = contents[cssPath] ?: continue
                val liveCss = maskCssComments(
                    cssText,
                    scss = cssPath.endsWith(".scss", ignoreCase = true),
                )
                for (m in CSS_IMPORT_REGEX.findAll(liveCss)) {
                    enqueue(
                        resolveSpecifier(cssPath, m.groupValues[2], known),
                    )
                }
            }
            val importedAnywhere = contents.any { (path, text) ->
                path.substringAfterLast('.', "").lowercase() in
                    CODE_EXTS &&
                    importsOf(path, text).any {
                        resolveSpecifier(path, it.specifier, known) in
                            tailwindCss
                    }
            }
            if (tailwindCss.none { it in reachableCss } &&
                !importedAnywhere
            ) {
                add(
                    BuildSeverity.ERROR, "TAILWIND_CSS_NOT_IMPORTED",
                    entry, null,
                    "Tailwind stylesheet ${tailwindCss.first()} " +
                        "exists but nothing imports it (not $entry, " +
                        "not App/a component, not index.html); no " +
                        "utilities will apply.",
                    "Add `import './index.css'` (the Tailwind " +
                        "stylesheet path) to $entry.",
                )
            }
        }
        // Config/plugin without any Tailwind stylesheet is an
        // ERROR, not a warning: pipeline=true suppressed
        // TAILWIND_NOT_SET_UP, so a config-only setup passed
        // the repair loop while generating zero utilities.
        // Plain-HTML included for the same reason.
        if (tailwindCss.isEmpty() && !cdn &&
            utilityFile != null && pipeline
        ) {
            add(
                BuildSeverity.ERROR, "CSS_FILE_MISSING", "src/index.css",
                null,
                "Utility classes are used and a Tailwind config/" +
                    "plugin exists, but no stylesheet carries the " +
                    "@tailwind directives or @import \"tailwindcss\"; " +
                    "no utilities will be generated.",
                "Create the Tailwind stylesheet (e.g. " +
                    "src/index.css with the directives, or " +
                    "@import \"tailwindcss\" for v4) and load it " +
                    "from the entry/index.html.",
            )
        }
    }
}
