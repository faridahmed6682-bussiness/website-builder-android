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
    private const val MAX_READ_BYTES = 512L * 1024L
    private const val MAX_TOTAL_BYTES = 8L * 1024L * 1024L
    private const val MAX_LIST_ENTRIES = 2_000

    private val SKIPPED_DIRS = setOf(
        "node_modules", "dist", "build", ".git", ".next", "coverage",
    )
    private val CODE_EXTS = setOf("ts", "tsx", "js", "jsx", "mjs", "cjs")
    private val TEXT_EXTS = CODE_EXTS + setOf(
        "html", "htm", "css", "scss", "json", "md", "txt", "svg", "xml",
    )
    private val RESOLVE_EXTS = listOf(
        ".tsx", ".ts", ".jsx", ".js", ".mjs", ".css", ".json", ".svg",
    )
    private val ENTRY_CANDIDATES = listOf(
        "src/main.tsx", "src/main.jsx", "src/main.ts", "src/main.js",
        "src/index.tsx", "src/index.jsx", "src/index.ts", "src/index.js",
        "main.tsx", "main.jsx",
    )
    private val VOID_TAGS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input",
        "link", "meta", "param", "source", "track", "wbr",
    )
    private val NODE_BUILTINS = setOf(
        "assert", "buffer", "child_process", "crypto", "events", "fs",
        "http", "https", "os", "path", "process", "stream", "url",
        "util", "zlib",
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

        val pkg = parsePackageJson(contents, kind, ::add)
        val entry = ENTRY_CANDIDATES.firstOrNull { it in known }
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
        for ((rawPath, text) in overlayContents) {
            val path = normalize(rawPath) ?: continue
            if (isSkipped(path) || ProjectFiles.isSecretPath(path)) continue
            if (text.length > MAX_READ_BYTES) continue
            contents[path] = text
            known.add(path)
        }
        return verify(contents, known, consoleEntries, listed.truncated)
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

    /** Captured preview console lines -> findings (secrets redacted). */
    fun consoleFindings(entries: List<String>): List<BuildFinding> {
        val out = ArrayList<BuildFinding>()
        for (raw in entries.take(50)) {
            val text = AgentToolPolicy.redactSecrets(raw.trim())
                .take(300)
            if (text.isBlank()) continue
            val isWarn = text.startsWith("warn:", ignoreCase = true) ||
                text.startsWith("warning:", ignoreCase = true)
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

    private fun detectKind(
        contents: Map<String, String>,
        known: Set<String>,
    ): String {
        if (known.isEmpty()) return "empty"
        val pkgText = contents["package.json"].orEmpty()
        val hasReactCode = known.any {
            val ext = it.substringAfterLast('.', "").lowercase()
            ext == "tsx" || ext == "jsx"
        }
        val hasSrcEntry = ENTRY_CANDIDATES.any { it in known }
        if (hasReactCode || hasSrcEntry ||
            "\"react\"" in pkgText || "'react'" in pkgText
        ) {
            return "react"
        }
        if ("index.html" in known) return "plain-html"
        return "unknown"
    }

    private class PackageInfo(
        val deps: Set<String>,
        val scripts: Set<String>,
        val valid: Boolean,
    )

    private fun parsePackageJson(
        contents: Map<String, String>,
        kind: String,
        add: AddFinding,
    ): PackageInfo? {
        val text = contents["package.json"] ?: return null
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
        for (field in listOf(
            "dependencies", "devDependencies", "peerDependencies",
            "optionalDependencies",
        )) {
            root[field]?.asObject()?.keys?.let { deps.addAll(it) }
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
            if (entryText.isBlank()) {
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
            val rootId = Regex(
                """getElementById\(\s*['"]([^'"]+)['"]\s*\)""",
            ).find(entryText)?.groupValues?.get(1)
            val html = contents["index.html"]
            if (rootId != null && html != null &&
                !Regex("""id\s*=\s*['"]""" + Regex.escape(rootId) + """['"]""")
                    .containsMatchIn(html)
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
        val hasApp = known.any {
            it == "src/App.tsx" || it == "src/App.jsx" ||
                it == "src/App.ts" || it == "src/App.js"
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
        if (usesTs && "tsconfig.json" !in known &&
            "tsconfig.app.json" !in known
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
        if (!hasViteConfig && pkg != null && "vite" in pkg.deps) {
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
            if (ext in CODE_EXTS && text.isBlank() && path != entry) {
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
        if (!html.trimStart().startsWith("<!doctype", ignoreCase = true)) {
            add(
                BuildSeverity.WARNING, "DOCTYPE_MISSING", "index.html",
                1, "index.html has no <!DOCTYPE html>.",
                "Start index.html with <!DOCTYPE html>.",
            )
        }
        if (!Regex("(?i)<title\\b[^>]*>\\s*\\S").containsMatchIn(html)) {
            add(
                BuildSeverity.WARNING, "TITLE_MISSING", "index.html",
                null, "index.html has no non-empty <title>.",
                "Add a real <title> naming the site.",
            )
        }
        if (kind == "react" &&
            !Regex("""id\s*=\s*['"]root['"]""").containsMatchIn(html)
        ) {
            add(
                BuildSeverity.ERROR, "ROOT_DIV_MISSING", "index.html",
                null,
                "index.html has no <div id=\"root\"> for React to mount into.",
                "Add <div id=\"root\"></div> inside <body>.",
            )
        }
        // Local script/link/img references must exist in the project.
        val refRegex = Regex(
            """(?i)<(script|link|img)\b[^>]*?\b(?:src|href)\s*=\s*['"]([^'"]+)['"]""",
        )
        var moduleEntry: String? = null
        for (match in refRegex.findAll(html)) {
            val tag = match.groupValues[1].lowercase()
            val ref = match.groupValues[2].trim()
            val line = lineAt(html, match.range.first)
            val tagText = match.value
            if (tag == "script" &&
                Regex("""(?i)type\s*=\s*['"]module['"]""")
                    .containsMatchIn(
                        html.substring(
                            match.range.first,
                            minOf(html.length, match.range.last + 1),
                        ),
                    )
            ) {
                moduleEntry = ref
            }
            if (ref.isEmpty() || ref.startsWith("#") ||
                ref.startsWith("data:") || ref.startsWith("blob:") ||
                ref.startsWith("http://") || ref.startsWith("https://") ||
                ref.startsWith("//") || ref.startsWith("mailto:")
            ) {
                continue
            }
            val resolved = resolveHtmlRef(ref)
            if (resolved == null || resolved !in known) {
                add(
                    if (tag == "img") BuildSeverity.WARNING
                    else BuildSeverity.ERROR,
                    "HTML_REF_MISSING", "index.html", line,
                    "<$tag> references \"$ref\" which does not exist " +
                        "in the project.",
                    "Create ${resolved ?: ref} or fix the reference " +
                        "to an existing file.",
                )
            }
            @Suppress("UNUSED_EXPRESSION") tagText
        }
        if (kind == "react") {
            if (moduleEntry == null) {
                add(
                    BuildSeverity.ERROR, "ENTRY_SCRIPT_MISSING",
                    "index.html", null,
                    "index.html loads no <script type=\"module\"> entry; " +
                        "the React app never starts.",
                    "Add <script type=\"module\" " +
                        "src=\"/${entry ?: "src/main.tsx"}\"></script> " +
                        "before </body>.",
                )
            } else if (entry != null) {
                val resolved = resolveHtmlRef(moduleEntry)
                if (resolved != null && resolved != entry &&
                    resolved in known
                ) {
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

    /** "/src/main.tsx" / "./src/main.tsx" / "src/main.tsx?v=1" -> path. */
    private fun resolveHtmlRef(ref: String): String? {
        val clean = ref.substringBefore('?').substringBefore('#')
        if (clean.isBlank()) return null
        return normalize(clean)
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
    private val CSS_IMPORT_REGEX = Regex(
        """@import\s+(?:url\(\s*)?['"]([^'"]+)['"]""",
    )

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
            """\bexport\s+(?:default\s+)?(?:async\s+)?""" +
                """(?:function\*?|class|const|let|var|interface|type|enum|abstract\s+class)\s+([A-Za-z_$][\w$]*)""",
        ).findAll(masked)) {
            named.add(m.groupValues[1])
        }
        for (m in Regex("""\bexport\s*\{([^}]*)\}""").findAll(masked)) {
            for (part in m.groupValues[1].split(',')) {
                val name = part.trim().removePrefix("type ").trim()
                    .substringAfter(" as ").trim()
                if (Regex("""^[A-Za-z_$][\w$]*$""").matches(name)) {
                    named.add(name)
                }
            }
        }
        return Exports(
            hasDefault = Regex("""\bexport\s+default\b""")
                .containsMatchIn(masked),
            named = named,
            hasStar = Regex("""\bexport\s*\*\s*(?:as\s+\w+\s+)?from\b""")
                .containsMatchIn(masked),
        )
    }

    /** Resolve a relative/alias specifier to a known project path. */
    private fun resolveSpecifier(
        fromPath: String,
        specifier: String,
        known: Set<String>,
    ): String? {
        val base = when {
            specifier.startsWith("@/") ->
                "src/" + specifier.removePrefix("@/")
            specifier.startsWith("/") -> specifier.trimStart('/')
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
                segments.joinToString("/")
            }
            else -> return null
        }
        val clean = base.substringBefore('?').substringBefore('#')
        if (clean in known) return clean
        for (ext in RESOLVE_EXTS) {
            if (clean + ext in known) return clean + ext
        }
        for (ext in RESOLVE_EXTS) {
            val index = "$clean/index$ext"
            if (index in known) return index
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
                for (m in CSS_IMPORT_REGEX.findAll(text)) {
                    val spec = m.groupValues[1]
                    if (spec.startsWith("http") || spec.startsWith("data:")) {
                        continue
                    }
                    if ((spec.startsWith(".") || spec.startsWith("/")) &&
                        resolveSpecifier(path, spec, known) == null
                    ) {
                        add(
                            BuildSeverity.ERROR, "IMPORT_UNRESOLVED",
                            path, lineAt(text, m.range.first),
                            "@import \"$spec\" does not resolve to a file.",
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
                    spec.startsWith("@/") || spec.startsWith("/")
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
                                BuildSeverity.WARNING,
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
                c == '/' && inExpression(i) -> {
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
        val defaultExports = Regex("""\bexport\s+default\b""")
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
        if (ext == "tsx" || ext == "jsx") {
            checkTagBalance(path, text, isHtml = false, add)
            for ((attr, replacement) in listOf(
                "class" to "className", "for" to "htmlFor",
            )) {
                val m = Regex("""\b$attr\s*=""").find(mask.text)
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
        val m = Regex(
            """(?i)\b(TODO|FIXME|lorem ipsum)\b""",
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
                        if (reported < MAX_PER_FILE) {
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
        if (stack.isNotEmpty() && reported < MAX_PER_FILE) {
            val shown = stack.takeLast(5).joinToString(", ") {
                "<${it.first.ifEmpty { "" }}> at line " +
                    lineAt(text, it.second)
            }
            add(
                BuildSeverity.ERROR, "TAG_UNCLOSED", path,
                lineAt(text, stack.last().second),
                "Unclosed tag(s): $shown.",
                "Add the matching closing tag(s) in $path " +
                    "(void elements like <br /> and <img /> must " +
                    "self-close in JSX).",
            )
        }
    }

    // ------------------------------------------------------------ tailwind

    private val UTILITY_REGEX = Regex(
        """className\s*=\s*(?:\{`[^`]*`|\{['"][^'"]*['"]\}|['"][^'"]*['"])""",
    )
    private val UTILITY_TOKEN = Regex(
        """\b(?:flex|grid|block|hidden|relative|absolute|fixed|sticky|""" +
            """container|mx-auto|text-(?:xs|sm|base|lg|xl|\dxl|left|center|right|white|black|gray-\d+)|""" +
            """bg-[a-z]+-\d+|p[xytrbl]?-\d+|m[xytrbl]?-\d+|w-(?:full|screen|\d+)|""" +
            """h-(?:full|screen|\d+)|rounded(?:-\w+)?|shadow(?:-\w+)?|""" +
            """font-(?:bold|semibold|medium|normal)|items-(?:center|start|end)|""" +
            """justify-(?:center|between|start|end)|gap-\d+|space-[xy]-\d+|""" +
            """border(?:-\d+)?|min-h-screen|max-w-\w+|leading-\w+|tracking-\w+)\b""",
    )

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
        val directivesCss = cssFiles.filterValues {
            Regex("""@tailwind\s+(base|components|utilities)""")
                .containsMatchIn(it)
        }.keys
        val v4Css = cssFiles.filterValues {
            Regex("""@import\s+['"]tailwindcss['"]""").containsMatchIn(it)
        }.keys
        val configFile = known.firstOrNull {
            it.substringBeforeLast('/', "").isEmpty() &&
                it.startsWith("tailwind.config.")
        } ?: known.firstOrNull { it.contains("tailwind.config.") }
        val postcssFile = known.firstOrNull {
            it.contains("postcss.config.")
        }
        val viteConfig = contents.entries.firstOrNull {
            it.key.startsWith("vite.config.")
        }
        val vitePlugin = viteConfig?.value?.contains("@tailwindcss/vite") ==
            true
        val html = contents["index.html"].orEmpty()
        val cdn = "cdn.tailwindcss.com" in html ||
            "@tailwindcss/browser" in html
        val hasTailwindDep = pkg?.deps?.any {
            it == "tailwindcss" || it == "@tailwindcss/vite" ||
                it == "@tailwindcss/postcss"
        } == true
        val pipeline = directivesCss.isNotEmpty() || v4Css.isNotEmpty() ||
            configFile != null || vitePlugin || cdn

        var utilityFile: String? = null
        for ((path, text) in contents.toSortedMap()) {
            val ext = path.substringAfterLast('.', "").lowercase()
            if (ext !in CODE_EXTS && ext != "html") continue
            for (m in UTILITY_REGEX.findAll(text)) {
                if (UTILITY_TOKEN.containsMatchIn(m.value)) {
                    utilityFile = path
                    break
                }
            }
            if (utilityFile == null && ext == "html" &&
                Regex("""class\s*=\s*['"][^'"]*['"]""")
                    .findAll(text).any { UTILITY_TOKEN.containsMatchIn(it.value) }
            ) {
                utilityFile = path
            }
            if (utilityFile != null) break
        }

        if (utilityFile != null && !pipeline && kind == "react") {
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
                    "src/index.css, and import it from the entry.",
            )
        }
        if (directivesCss.isNotEmpty() && configFile == null &&
            postcssFile == null && !vitePlugin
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
        // The stylesheet only applies if the entry imports it.
        val tailwindCss = (directivesCss + v4Css).toSet()
        if (kind == "react" && entry != null && tailwindCss.isNotEmpty()) {
            val entryText = contents[entry].orEmpty()
            val entryImportsCss = importsOf(entry, entryText).any {
                val resolved = resolveSpecifier(entry, it.specifier, known)
                resolved != null &&
                    resolved.substringAfterLast('.', "").lowercase() ==
                    "css"
            }
            if (!entryImportsCss) {
                add(
                    BuildSeverity.ERROR, "TAILWIND_CSS_NOT_IMPORTED",
                    entry, null,
                    "Tailwind stylesheet ${tailwindCss.first()} " +
                        "exists but $entry imports no CSS; no " +
                        "utilities will apply.",
                    "Add `import './index.css'` (the Tailwind " +
                        "stylesheet path) to $entry.",
                )
            }
        }
        if (kind == "react" && cssFiles.isEmpty() && !cdn &&
            utilityFile != null && pipeline
        ) {
            add(
                BuildSeverity.WARNING, "CSS_FILE_MISSING", "src/index.css",
                null,
                "Utility classes are used but there is no CSS file " +
                    "in the project.",
                "Create src/index.css with the Tailwind directives " +
                    "and import it from the entry.",
            )
        }
    }
}
