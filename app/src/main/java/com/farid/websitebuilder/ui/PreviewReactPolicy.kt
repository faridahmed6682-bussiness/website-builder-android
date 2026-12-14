package com.farid.websitebuilder.ui

/**
 * Pure policy for the on-phone React preview (JVM-testable).
 *
 * The preview is APPROXIMATE by design: Sucrase strips TS/JSX in
 * the WebView, relative imports become blob modules, only
 * react/react-dom bare imports resolve (bundled assets, offline),
 * and Tailwind v4 utilities are compiled by the bundled
 * @tailwindcss/browser build. It is not Vite output and must be
 * labelled as a phone preview. Unsupported imports are reported
 * by name, never a blank page and never a silent CDN fetch: the
 * Tailwind CDN is attempted only when the per-project internet
 * opt-in is already on and the bundled copy failed to load.
 */
internal object PreviewReactPolicy {

    /** Reserved same-origin prefix, served by the host only. */
    const val RESERVED_PREFIX = "__wb_preview/"
    const val HOST_PATH = "/__wb_preview/host.html"
    const val FILES_PATH = "/__wb_preview/files.json"

    // Caps protecting the renderer on a 4 GB phone.
    const val MAX_FILES = 200
    const val MAX_TOTAL_CHARS = 2_000_000
    const val MAX_FILE_CHARS = 512_000
    const val MAX_DEPTH = 8

    /** Bare specifiers the bundled runtime can resolve offline. */
    val SUPPORTED_BARE_IMPORTS = setOf(
        "react",
        "react-dom",
        "react-dom/client",
        "react/jsx-runtime",
        "react/jsx-dev-runtime",
    )

    private val CODE_EXTENSIONS = setOf(
        "tsx", "jsx", "ts", "js", "mjs", "mts", "cts",
    )
    private val TEXT_EXTENSIONS = CODE_EXTENSIONS + setOf(
        "css", "scss", "sass", "less",
        "json", "html", "htm", "txt", "md", "svg", "xml",
    )

    /**
     * Entry candidates in priority order (Vite React template,
     * then root-level mains). App.* is a last resort handled in
     * [detectEntry]: a project whose main.tsx was never written
     * would otherwise preview as a blank static page, while the
     * loader can render App's default export directly.
     */
    val ENTRY_CANDIDATES = listOf(
        "src/main.tsx", "src/main.jsx", "src/main.ts", "src/main.js",
        "src/main.mjs",
        "src/index.tsx", "src/index.jsx", "src/index.ts",
        "src/index.js",
        "main.tsx", "main.jsx", "main.ts", "main.js",
        "src/App.tsx", "src/App.jsx", "App.tsx", "App.jsx",
    )

    private val APP_ENTRY_CANDIDATES = listOf(
        "src/App.tsx", "src/App.jsx", "App.tsx", "App.jsx",
    )

    private val MODULE_SCRIPT_SRC = Regex(
        """<script\b[^>]*\btype\s*=\s*["']module["'][^>]*\bsrc\s*=\s*["']([^"']+)["']""" +
            """|<script\b[^>]*\bsrc\s*=\s*["']([^"']+)["'][^>]*\btype\s*=\s*["']module["']""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * React entry for this project, or null for a plain static
     * site (which keeps the existing preview path unchanged).
     * [paths] are project-relative file paths; [indexHtml] is the
     * index.html content when readable. A built dist script
     * (e.g. /assets/index-abc.js) is NOT a React source entry.
     */
    fun detectEntry(paths: Set<String>, indexHtml: String?): String? {
        val scriptEntry = indexHtml?.let { moduleScriptEntry(it) }
        if (scriptEntry != null && scriptEntry in paths) return scriptEntry
        ENTRY_CANDIDATES.firstOrNull {
            it in paths && it !in APP_ENTRY_CANDIDATES
        }?.let { return it }
        // App-only project (main.tsx never written): preview App
        // itself, unless index.html is a self-contained static
        // page with no React root mount point to hijack.
        val looksReactHost = indexHtml == null ||
            Regex("""id\s*=\s*["'](root|app)["']""")
                .containsMatchIn(indexHtml) ||
            moduleScriptEntry(indexHtml) != null
        if (looksReactHost) {
            return APP_ENTRY_CANDIDATES.firstOrNull { it in paths }
        }
        return null
    }

    /**
     * Source entry named by index.html's module script, or null.
     * Existence is the caller's check. A built dist script
     * (/assets/index-abc.js) is not a source entry.
     */
    fun moduleScriptEntry(indexHtml: String): String? {
        for (match in MODULE_SCRIPT_SRC.findAll(indexHtml)) {
            val raw = match.groupValues[1].ifEmpty { match.groupValues[2] }
            val rel = raw.trim().removePrefix("./").removePrefix("/")
                .substringBefore('?').substringBefore('#')
            val ext = rel.substringAfterLast('.', "").lowercase()
            val base = rel.substringAfterLast('/')
                .substringBeforeLast('.').lowercase()
            val looksLikeSource = rel.startsWith("src/") ||
                ext == "tsx" || ext == "jsx" || ext == "mts" ||
                base in setOf("main", "app")
            if (looksLikeSource && ext in CODE_EXTENSIONS) return rel
        }
        return null
    }

    private val SPECIFIER = Regex(
        """(?:\bfrom\s*|\bimport\s*\(\s*|\bimport\s+|\brequire\s*\(\s*)["']([^"']+)["']""",
    )

    /** Import/export/dynamic-import/require specifiers in [source]. */
    fun importSpecifiers(source: String): List<String> =
        SPECIFIER.findAll(source).map { it.groupValues[1] }.toList()

    fun isBareSpecifier(spec: String): Boolean =
        !spec.startsWith(".") && !spec.startsWith("/")

    /**
     * Named list of bare imports the phone preview cannot resolve
     * to a bundled or project module, across all code files.
     * Relative imports, supported react* imports, "@/"/"~/" src
     * aliases and bare specs naming a project file (all resolved
     * by the loader) and node_modules are excluded. The loader
     * stubs what remains and banners it by name instead of
     * blocking the whole preview.
     */
    fun unsupportedImports(files: Map<String, String>): List<String> {
        val found = sortedSetOf<String>()
        for ((path, source) in files) {
            if (path.startsWith("node_modules/")) continue
            if (path.substringAfterLast('.', "").lowercase()
                !in CODE_EXTENSIONS
            ) {
                continue
            }
            for (spec in importSpecifiers(source)) {
                val clean = spec.substringBefore('?')
                if (isBareSpecifier(clean) &&
                    clean !in SUPPORTED_BARE_IMPORTS &&
                    !resolvesToProjectFile(clean, files.keys)
                ) {
                    found.add(clean)
                }
            }
        }
        return found.toList()
    }

    /**
     * Canonical unsupported-imports report (fragment + loader.js
     * use this exact prefix). It is INFO, never error/warn: the
     * packages are stubbed and the site still renders, so this
     * is a phone-preview limitation, not a site bug — logging it
     * as an error failed verify_build on every React site using
     * e.g. lucide-react and sent the agent chasing a non-bug.
     */
    const val UNSUPPORTED_IMPORTS_PREFIX =
        "unsupported imports in phone preview"

    fun unsupportedImportsMessage(specs: List<String>): String =
        UNSUPPORTED_IMPORTS_PREFIX +
            " (stubbed so the site still renders): " +
            specs.joinToString(", ")

    fun isUnsupportedImportsMessage(message: String): Boolean =
        message.trimStart().startsWith(
            UNSUPPORTED_IMPORTS_PREFIX, ignoreCase = true,
        )

    /** Loader-mirroring check: alias / bare-file spec -> project file. */
    private fun resolvesToProjectFile(
        spec: String,
        paths: Set<String>,
    ): Boolean {
        val bases = when {
            spec.startsWith("@/") || spec.startsWith("~/") ->
                listOf("src/" + spec.drop(2))
            spec == "@" || spec == "~" -> listOf("src/index")
            else -> listOf(spec, "src/$spec")
        }
        val lower = paths.mapTo(mutableSetOf()) { it.lowercase() }
        val extensions = CODE_EXTENSIONS + setOf(
            "css", "scss", "sass", "less", "json",
        )
        for (base in bases) {
            val candidates = mutableListOf(base, "$base.module.css")
            for (ext in extensions) {
                candidates.add("$base.$ext")
                candidates.add("$base/index.$ext")
            }
            if (candidates.any { it.lowercase() in lower }) return true
        }
        return false
    }

    /** True when any CSS uses Tailwind v4 (@import "tailwindcss"). */
    fun usesTailwindV4(files: Map<String, String>): Boolean =
        files.values.any {
            Regex("""@import\s+["']tailwindcss["']""").containsMatchIn(it)
        }

    /** True when any CSS uses Tailwind v3 @tailwind directives. */
    fun usesTailwindV3(files: Map<String, String>): Boolean =
        files.values.any {
            Regex("""@tailwind\s+(base|components|utilities)\b""")
                .containsMatchIn(it)
        }

    /**
     * Whether [relativePath] may be included in files.json: a text
     * file, not protected (secrets/dotfiles/attachments), not in
     * node_modules, and never under the reserved host prefix (a
     * project must not shadow the preview runtime).
     */
    fun isPreviewTextPath(relativePath: String): Boolean {
        // Agent bookkeeping (verbatim user prompt / task list)
        // is not site content and must not bulk-disclose to page
        // JS via files.json (audit S2).
        if (relativePath.lowercase() in setOf("plan.md", "tasks.md")) {
            return false
        }
        if (relativePath.startsWith(RESERVED_PREFIX)) return false
        if (relativePath.startsWith("node_modules/") ||
            "/node_modules/" in relativePath
        ) {
            return false
        }
        if (PreviewFilePolicy.isProtectedRelativePath(relativePath)) {
            return false
        }
        return relativePath.substringAfterLast('.', "").lowercase() in
            TEXT_EXTENSIONS
    }

    /** Reserved-prefix asset name -> MIME, or null if not served. */
    fun reservedAssetMime(name: String): String? = when (name) {
        "host.html" -> "text/html"
        "files.json" -> "application/json"
        "loader.js", "sucrase.js", "react-bundle.js", "react.js",
        "react-dom.js", "react-dom-client.js", "jsx-runtime.js",
        "jsx-dev-runtime.js", "tailwind-browser.js",
        -> "text/javascript"
        "LICENSES.txt" -> "text/plain"
        else -> null
    }

    /**
     * Host page for React mode. The import map pins bare react*
     * specifiers to bundled same-origin assets; no external
     * resources, so it works with internet off. The loader builds
     * the real root element from the project's index.html.
     *
     * A visible loading placeholder plus an inline watchdog mean
     * even a loader that fails to load (missing/corrupt bundled
     * asset) shows an explanation instead of a blank white page;
     * the loader removes the placeholder once the entry runs.
     */
    fun hostHtml(): String =
        "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width," +
            "initial-scale=1\">" +
            "<title>Phone preview</title>" +
            "<script type=\"importmap\">{\"imports\":{" +
            "\"react\":\"/__wb_preview/react.js\"," +
            "\"react-dom\":\"/__wb_preview/react-dom.js\"," +
            "\"react-dom/client\":\"/__wb_preview/react-dom-client.js\"," +
            "\"react/jsx-runtime\":\"/__wb_preview/jsx-runtime.js\"," +
            "\"react/jsx-dev-runtime\":" +
            "\"/__wb_preview/jsx-dev-runtime.js\"" +
            "}}</script>" +
            "</head><body>" +
            "<div id=\"__wb_loading\" style=\"font:14px/1.55 " +
            "system-ui,sans-serif;padding:20px 16px;color:#111\">" +
            "Loading phone preview…</div>" +
            "<script>(function(){" +
            "function fail(m){if(window.__wbLoaderStarted)return;" +
            "var el=document.getElementById('__wb_loading');" +
            "if(el)el.textContent='Phone preview could not start: '+m+" +
            "' Tap the reload button above to try again.';" +
            "try{console.error('__WB_PREVIEW__ '+JSON.stringify(" +
            "{level:'error',message:'preview loader did not start: '+m}));" +
            "}catch(e){}}" +
            "window.addEventListener('error',function(e){" +
            "fail(e.message||'script load error');},true);" +
            "setTimeout(function(){fail('loader timed out');},8000);" +
            "})();</script>" +
            "<script type=\"module\" src=\"/__wb_preview/loader.js\">" +
            "</script></body></html>"

    /**
     * files.json payload: entry, the per-project internet opt-in
     * (so the loader only attempts the Tailwind CDN when it is
     * on), truncation honesty, the precomputed unsupported-import
     * list, and the project text files themselves.
     */
    fun buildFilesJson(
        entry: String,
        internetAllowed: Boolean,
        files: Map<String, String>,
        truncated: Boolean,
    ): String {
        val sb = StringBuilder()
        sb.append("{\"entry\":").append(jsonString(entry))
        sb.append(",\"internetAllowed\":").append(internetAllowed)
        sb.append(",\"truncated\":").append(truncated)
        sb.append(",\"unsupported\":[")
        unsupportedImports(files).forEachIndexed { i, spec ->
            if (i > 0) sb.append(',')
            sb.append(jsonString(spec))
        }
        sb.append("],\"files\":{")
        var first = true
        for ((path, content) in files.toSortedMap()) {
            if (!first) sb.append(',')
            first = false
            sb.append(jsonString(path)).append(':')
                .append(jsonString(content))
        }
        sb.append("}}")
        return sb.toString()
    }

    /** JSON string literal with full escaping (no org.json: unit tests). */
    fun jsonString(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c.code < 0x20) {
                    sb.append("\\u%04x".format(c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
