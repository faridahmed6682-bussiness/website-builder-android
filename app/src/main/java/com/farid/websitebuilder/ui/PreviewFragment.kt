package com.farid.websitebuilder.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.farid.websitebuilder.R
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * ওয়েবসাইট প্রিভিউ: স্যান্ডবক্সের প্রজেক্ট ফোল্ডার থেকে index.html WebView-তে লোড করে।
 *
 * Host usage:
 *   PreviewFragment.newInstance(projectDir.absolutePath)
 * Per-chat switching: call [setProjectDir] with the incoming chat's
 * project folder (the exact root the agent's ProjectFiles writes to);
 * the outgoing chat's page is stopped and blanked first so its JS,
 * timers and history can never bleed into the next chat. Call
 * [setPreviewVisible] when the tab is shown/hidden so a hidden preview
 * does not keep running generated JS in the background.
 * [ARG_PROJECT_DIR] may be an absolute path under a `projects/` folder in
 * the app sandbox (filesDir / cacheDir / external files dir) or a bare
 * project id / relative path, which is resolved under filesDir/projects/.
 * Anything else is refused — in particular the sandbox root itself, which
 * would expose shared_prefs/, the cookie vault and chat history (A5). With no argument the
 * default is filesDir/projects/current, else the first project folder under
 * filesDir/projects/ that contains an index.html.
 */
class PreviewFragment : Fragment() {

    private var webView: WebView? = null
    private var emptyView: TextView? = null
    private var btnPhone: Button? = null
    private var btnDesktop: Button? = null

    // @Volatile: shouldInterceptRequest reads this on a background thread.
    @Volatile
    private var projectDir: File? = null
    private var indexFile: File? = null
    private var desktopMode = false
    private var defaultUserAgent: String? = null

    // Per-chat override set via setProjectDir(); wins over the argument
    // so the host can switch chats without recreating the fragment.
    private var projectDirOverride: String? = null
    private var hasProjectDirOverride = false
    private var previewVisible = true
    private var switchGeneration = 0
    // Generated pages may load https CDN assets only after the user
    // opts in per project from the label under the toolbar: default
    // OFF (pass-3 M8), persisted per project path, so one untrusted
    // chat cannot silently egress and toggling one project does not
    // change another. @Volatile: shouldInterceptRequest reads it on
    // a background thread.
    @Volatile
    private var internetAllowed = false
    private var internetLabel: TextView? = null
    // Consecutive renderer deaths without a successful page finish;
    // at 2 we stop auto-reloading a page that OOMs the renderer
    // (pass-3 M3 crash loop) and wait for a manual reload.
    private var rendererDeaths = 0
    // Token for the delayed renderer-death reset (pass-4 L3): a page
    // must survive a while after finishing before the chain resets.
    private var pageFinishToken = 0
    // Hosts whose service workers / Cache Storage were already
    // cleared while internet is off (pass-4 M2); turning internet
    // back ON removes the host so the next OFF clears again.
    private val swClearedHosts = mutableSetOf<String>()
    // Root path the in-memory internetAllowed belongs to, so the
    // shared projects/current fallback keeps its session toggle
    // without persisting it for the next site (pass-4 L4).
    private var internetRootPath: String? = null

    private fun effectiveProjectArg(): String? =
        if (hasProjectDirOverride) projectDirOverride
        else arguments?.getString(ARG_PROJECT_DIR)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_preview, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val web = view.findViewById<WebView>(R.id.webPreview)
        webView = web
        emptyView = view.findViewById(R.id.tvPreviewEmpty)
        btnPhone = view.findViewById(R.id.btnPhone)
        btnDesktop = view.findViewById(R.id.btnDesktop)

        if (savedInstanceState != null) {
            desktopMode = savedInstanceState.getBoolean(STATE_DESKTOP, desktopMode)
            if (savedInstanceState.containsKey(STATE_PROJECT_DIR)) {
                hasProjectDirOverride = true
                projectDirOverride = savedInstanceState.getString(STATE_PROJECT_DIR)
            }
        }
        projectDir = resolveProjectDir(effectiveProjectArg())
        indexFile = projectDir?.let { findIndex(it) }
        loadInternetPreference()

        configureWebView(web)
        defaultUserAgent = web.settings.userAgentString

        addInternetLabel(view)
        btnPhone?.setOnClickListener { setDesktopMode(false) }
        btnDesktop?.setOnClickListener { setDesktopMode(true) }
        view.findViewById<Button>(R.id.btnReload).setOnClickListener {
            // Manual reload is the way out of the renderer-crash
            // give-up state, so it resets the death counter.
            rendererDeaths = 0
            loadPreview()
        }

        updateToggleUi()
        loadPreview()
    }

    override fun onPause() {
        webView?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (previewVisible) webView?.onResume()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_DESKTOP, desktopMode)
        // Internet opt-in is persisted per project in prefs, not in
        // saved state (which was fragment-global and reset to ON).
        if (hasProjectDirOverride) {
            outState.putString(STATE_PROJECT_DIR, projectDirOverride)
        }
    }

    override fun onDestroyView() {
        switchGeneration++
        webView?.let { web ->
            (web.parent as? ViewGroup)?.removeView(web)
            web.stopLoading()
            web.loadUrl("about:blank")
            web.clearHistory()
            web.removeAllViews()
            web.webViewClient = WebViewClient()
            web.destroy()
        }
        webView = null
        internetLabel = null
        emptyView = null
        btnPhone = null
        btnDesktop = null
        super.onDestroyView()
    }

    /** Reloads index.html from disk; call after the agent rewrites files. */
    fun refresh() {
        if (context == null) return // detached: keep state for re-attach
        // Files were rewritten: do NOT reset rendererDeaths here
        // (pass-4 L3) — agent rewrites calling refresh() defeated
        // the crash-loop give-up. A fixed page resets the counter
        // by surviving after onPageFinished; the manual reload
        // button also resets it.
        projectDir = resolveProjectDir(effectiveProjectArg())
        indexFile = projectDir?.let { findIndex(it) }
        loadInternetPreference()
        loadPreview()
    }

    /**
     * Per-project internet opt-in, default off; keyed by path hash.
     * The shared `projects/current` fallback is never persisted
     * (pass-4 L4): different sites reuse that path over time, so a
     * stored opt-in would silently apply to the next site. Its
     * toggle lives in memory for this root only. Opting out removes
     * the entry, so prefs hold opted-in projects only.
     */
    private fun loadInternetPreference() {
        val root = projectDir
        val ctx = context
        val rootPath = root?.canonicalPath
        internetAllowed = when {
            root == null || ctx == null -> false
            isSharedCurrentRoot(root) ->
                internetAllowed && internetRootPath == rootPath
            else -> {
                val stored = ctx.getSharedPreferences(
                    PREFS_PREVIEW, Context.MODE_PRIVATE,
                ).all[internetPrefKey(root)]
                // Boolean = legacy format; Long = opt-in timestamp.
                stored == true || stored is Long
            }
        }
        internetRootPath = rootPath
        updateInternetLabel()
    }

    private fun persistInternetPreference() {
        val root = projectDir ?: return
        val ctx = context ?: return
        internetRootPath = root.canonicalPath
        if (isSharedCurrentRoot(root)) return
        val editor = ctx.getSharedPreferences(PREFS_PREVIEW, Context.MODE_PRIVATE)
            .edit()
        if (internetAllowed) {
            editor.putLong(internetPrefKey(root), System.currentTimeMillis())
        } else {
            editor.remove(internetPrefKey(root))
        }
        editor.apply()
    }

    private fun isSharedCurrentRoot(root: File): Boolean =
        root.name == "current" && root.parentFile?.name == "projects"

    private fun internetPrefKey(root: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(root.canonicalPath.toByteArray(Charsets.UTF_8))
        return "internet_" +
            digest.take(16).joinToString("") { "%02x".format(it) }
    }

    /**
     * Per-chat hook: point the preview at [path] (the incoming chat's
     * project folder), or null for the default. The outgoing page is
     * stopped and blanked before the new one loads, so generated JS
     * from one chat never runs under another chat. Safe to call while
     * detached / before the view exists; applied on view creation.
     */
    fun setProjectDir(path: String?) {
        if (hasProjectDirOverride && projectDirOverride == path) {
            refresh()
            return
        }
        hasProjectDirOverride = true
        projectDirOverride = path
        rendererDeaths = 0
        val web = webView
        if (context == null || web == null) return
        val generation = ++switchGeneration
        web.stopLoading()
        web.loadUrl("about:blank")
        web.clearHistory()
        // Let the blank page commit (killing the old page's JS) before
        // loading the new chat's index; a newer switch supersedes us.
        web.post {
            if (generation == switchGeneration) refresh()
        }
    }

    /** Host tab visibility: a hidden preview must not run generated JS. */
    fun setPreviewVisible(visible: Boolean) {
        previewVisible = visible
        if (visible) webView?.onResume() else webView?.onPause()
    }

    private fun setDesktopMode(desktop: Boolean) {
        if (desktopMode == desktop) return
        desktopMode = desktop
        rendererDeaths = 0 // manual reload
        updateToggleUi()
        loadPreview()
    }

    private fun updateToggleUi() {
        btnPhone?.alpha = if (desktopMode) 0.55f else 1f
        btnDesktop?.alpha = if (desktopMode) 1f else 0.55f
        btnPhone?.setTypeface(null, if (desktopMode) Typeface.NORMAL else Typeface.BOLD)
        btnDesktop?.setTypeface(null, if (desktopMode) Typeface.BOLD else Typeface.NORMAL)
    }

    @Suppress("DEPRECATION")
    private fun configureWebView(web: WebView) {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // The previewed site lives in the app sandbox: allow file://
            // subresources (css/js/images next to index.html) but never let a
            // file page reach other origins or arbitrary files.
            allowFileAccess = true
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            // Generated code is untrusted: no mixed content, no popups /
            // new windows, Safe Browsing on (audit A5).
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
            cacheMode = WebSettings.LOAD_NO_CACHE
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            textZoom = 100
        }
        // CookieManager is process-global and shared with the in-app
        // browser: untrusted preview pages must not receive/send
        // third-party cookies for sites the user is logged into there.
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url ?: return true
                val mainFrame = request.isForMainFrame
                return when (url.scheme?.lowercase()) {
                    "file" -> {
                        // Only files inside this project may load; a link
                        // escaping the project folder is blocked. A link
                        // to a folder loads its index.html, never a
                        // directory listing.
                        val target = fileUrlTarget(url)
                        val root = projectDir
                        when {
                            target == null || root == null ||
                                !isInside(root, target) ||
                                isProtectedProjectFile(root, target) -> {
                                toast("প্রজেক্টের বাইরের ফাইল খোলা যাবে না।")
                                true
                            }
                            !mainFrame -> {
                                // A file:// subframe page carries no
                                // offline CSP and could egress over
                                // WebSocket (pass-4 M1). Generated
                                // sites use relative URLs, which stay
                                // on the virtual https origin.
                                true
                            }
                            else -> {
                                // Convert in-project file:// main-frame
                                // navigations to the virtual https
                                // origin (pass-4 M1): loading the
                                // file:// copy directly dropped the
                                // offline CSP, so generated JS could
                                // redirect itself there and open a
                                // WebSocket despite internet OFF.
                                val file = if (target.isDirectory) {
                                    findIndex(target.canonicalFile)
                                } else {
                                    target.canonicalFile
                                }
                                if (file != null && isInside(root, file) &&
                                    !isProtectedProjectFile(root, file)
                                ) {
                                    val rel = file.canonicalPath
                                        .removePrefix(root.canonicalPath + "/")
                                    val query = url.encodedQuery
                                        ?.let { "?" + it }.orEmpty()
                                    val fragment = url.encodedFragment
                                        ?.let { "#" + it }.orEmpty()
                                    view?.loadUrl(
                                        "https://" + previewHost() + "/" +
                                            rel.split('/').joinToString("/") {
                                                Uri.encode(it)
                                            } + query + fragment,
                                    )
                                } else {
                                    toast("এই ফোল্ডারে index.html নেই।")
                                }
                                true
                            }
                        }
                    }
                    "https" -> {
                        if (url.host == previewHost()) {
                            // Navigation inside this project's own
                            // virtual origin (served from disk below).
                            false
                        } else if (PreviewFilePolicy.isPreviewHost(url.host)) {
                            true // another project's origin: never
                        } else if (!internetAllowed) {
                            true
                        } else if (!mainFrame) {
                            false
                        } else if (!request.hasGesture()) {
                            true
                        } else {
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, url))
                            } catch (_: Exception) {
                                toast("লিংকটি খোলা গেল না।")
                            }
                            true
                        }
                    }
                    // User-tapped contact links go to their apps;
                    // intent:// and every other scheme stay blocked
                    // (intent URLs can launch arbitrary components).
                    "tel", "mailto", "sms", "geo" -> {
                        if (mainFrame && request.hasGesture()) {
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, url))
                            } catch (_: Exception) {
                                toast("লিংকটি খোলা গেল না।")
                            }
                        }
                        true
                    }
                    // about:blank only in the main frame; data:/blob:
                    // main-frame navigations (phishing-shaped pages
                    // with no address bar) and cleartext http links
                    // are refused. Subframe data:/blob: is the page's
                    // own generated content.
                    "about" -> url.toString() != "about:blank"
                    "data", "blob" -> mainFrame
                    else -> true
                }
            }

            /**
             * Subresources never reach shouldOverrideUrlLoading, so
             * without this a generated page could still pull
             * <script>/<img> from file:// paths outside the project
             * (sandbox files) or cleartext http. Allow only project
             * files, https, and the page's own data:/blob:.
             * Runs on a background thread: no UI, no toast.
             */
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url ?: return blockedResponse()
                return when (url.scheme?.lowercase()) {
                    "https" -> when {
                        url.host == previewHost() -> serveProjectFile(url)
                        PreviewFilePolicy.isPreviewHost(url.host) ->
                            blockedResponse()
                        internetAllowed -> null
                        else -> blockedResponse()
                    }
                    "data", "blob", "about" -> null
                    "file" -> {
                        val target = fileUrlTarget(url)
                        val root = projectDir
                        if (target != null && root != null &&
                            isInside(root, target) &&
                            !isProtectedProjectFile(root, target)
                        ) {
                            null
                        } else {
                            blockedResponse()
                        }
                    }
                    else -> blockedResponse()
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                // Ignore the deliberate about:blank on switch/empty.
                if (request?.isForMainFrame == true &&
                    request.url?.toString() != "about:blank"
                ) {
                    showEmpty(true)
                }
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                val host = url?.let { runCatching { Uri.parse(it).host }
                    .getOrNull() }
                if (host == null || host != previewHost()) return
                // Pass-4 L3: finishing is not surviving — a page that
                // loads then OOMs the renderer from JS must still
                // count toward the give-up limit. Reset only if this
                // page is still the latest finish after a delay.
                val token = ++pageFinishToken
                view?.postDelayed({
                    if (token == pageFinishToken) rendererDeaths = 0
                }, RENDERER_SURVIVE_MS)
                // Pass-4 M2: a service worker registered while
                // internet was ON (or by an older build) can answer
                // this navigation from Cache Storage with no offline
                // CSP. Once per host per OFF period, unregister SWs +
                // clear caches on the loaded origin, then reload so
                // the served page carries the CSP.
                if (!internetAllowed && host !in swClearedHosts) {
                    swClearedHosts.add(host)
                    clearServiceWorkersThenReload(view, host)
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                // Renderer OOM/crash on a heavy generated site must not
                // kill the whole app: recreate the WebView and reload
                // ONCE. A page that kills the renderer again before
                // finishing must not loop recreate/toast forever on a
                // 4GB phone (pass-3 M3): give up to the empty state
                // and wait for the manual reload button.
                val old = view ?: webView
                rendererDeaths++
                val giveUp = rendererDeaths >= 2
                if (old != null) recreateWebView(old, reload = !giveUp)
                if (giveUp) {
                    emptyView?.text =
                        "প্রিভিউ বারবার বন্ধ হয়ে যাচ্ছে — সাইটটি খুব ভারী " +
                            "হতে পারে। উপরের রিলোড বোতামে আবার চেষ্টা করুন।"
                    showEmpty(true)
                    toast("প্রিভিউ লোড করা যাচ্ছে না।")
                } else {
                    toast("প্রিভিউ আবার লোড করা হচ্ছে…")
                }
                return true
            }
            // onReceivedSslError deliberately not overridden: the
            // default cancels the load.
        }
    }

    /** file:// URL -> local file; remote-host file URLs are refused. */
    private fun fileUrlTarget(url: Uri): File? {
        val host = url.host
        if (!host.isNullOrEmpty() && host != "localhost") return null
        return url.path?.takeIf { it.isNotEmpty() }?.let { File(it) }
    }

    private fun blockedResponse(): WebResourceResponse =
        WebResourceResponse(
            "text/plain",
            "utf-8",
            403,
            "Blocked",
            emptyMap(),
            ByteArrayInputStream(ByteArray(0))
        )

    private fun loadPreview() {
        val web = webView ?: return
        val index = indexFile
        val root = projectDir
        // Re-validate at load time: index.html could have been swapped
        // for a symlink out of the project since it was resolved.
        if (index == null || root == null || !index.isFile ||
            !isInside(root, index) || isProtectedProjectFile(root, index)
        ) {
            emptyView?.setText(R.string.preview_no_index)
            showEmpty(true)
            web.loadUrl("about:blank")
            return
        }
        showEmpty(false)
        web.settings.apply {
            userAgentString = if (desktopMode) DESKTOP_USER_AGENT else defaultUserAgent
            useWideViewPort = true
            loadWithOverviewMode = desktopMode
        }
        if (desktopMode) {
            // Simulate a 1280 CSS-px wide desktop viewport, scaled to fit
            // the screen; pinch zoom still works.
            val metrics = resources.displayMetrics
            val scale = (metrics.widthPixels / (DESKTOP_WIDTH_CSS_PX * metrics.density) * 100)
                .toInt().coerceIn(10, 100)
            web.setInitialScale(scale)
        } else {
            web.setInitialScale(0)
        }
        web.clearCache(true)
        // Per-project virtual https origin: each chat's localStorage /
        // cookies are isolated (shared file:// origin bled across
        // chats). Files are served from disk in shouldInterceptRequest.
        web.loadUrl(
            "https://" + previewHost() + "/" + Uri.encode(index.name),
        )
    }

    /**
     * Unregister service workers and delete Cache Storage for the
     * current preview origin, then reload (pass-4 M2). Runs in the
     * loaded page (the only place with origin access); polls a flag
     * because evaluateJavascript does not await promises. Bounded:
     * after ~2s it reloads anyway — the offline CSP now also blocks
     * new SW registration (worker-src 'none').
     */
    private fun clearServiceWorkersThenReload(web: WebView?, host: String) {
        val view = web ?: webView ?: return
        view.evaluateJavascript(
            "(function(){window.__wbSwResult='pending';" +
                "var found=0;var jobs=[];" +
                "if('serviceWorker' in navigator){" +
                "jobs.push(navigator.serviceWorker.getRegistrations()" +
                ".then(function(rs){found+=rs.length;" +
                "return Promise.all(rs.map(" +
                "function(r){return r.unregister();}));}));}" +
                "if(window.caches){jobs.push(caches.keys().then(" +
                "function(ks){found+=ks.length;" +
                "return Promise.all(ks.map(" +
                "function(k){return caches.delete(k);}));}));}" +
                "Promise.all(jobs).catch(function(){}).then(" +
                "function(){window.__wbSwResult=" +
                "found>0?'cleared':'none';});})()",
            null,
        )
        fun poll(attempt: Int) {
            if (webView !== view || internetAllowed ||
                previewHost() != host
            ) {
                return
            }
            view.evaluateJavascript(
                "window.__wbSwResult||'pending'",
            ) { result ->
                if (webView !== view || internetAllowed) return@evaluateJavascript
                when {
                    // Nothing was registered/cached: the page
                    // already carries the offline CSP, no reload.
                    result == "\"none\"" -> Unit
                    result == "\"cleared\"" || attempt >= 10 ->
                        loadPreview()
                    else -> view.postDelayed({ poll(attempt + 1) }, 200L)
                }
            }
        }
        view.postDelayed({ poll(0) }, 200L)
    }

    /** Stable per-project host; hash of the canonical project path. */
    private fun previewHost(): String? =
        projectDir?.let { PreviewFilePolicy.hostForProject(it.canonicalPath) }

    /**
     * True when [target]'s canonical path inside [root] is a protected
     * file (dotfile/dot-dir, .env*, key material, attachments/).
     * Canonical, so a symlink with an innocent name pointing at .env
     * is still refused (pass-3 H1).
     */
    private fun isProtectedProjectFile(root: File, target: File): Boolean {
        val rootPath = root.canonicalPath
        val path = target.canonicalPath
        if (path == rootPath) return false
        if (!path.startsWith(rootPath + File.separator)) return true
        val rel = path.removePrefix(rootPath + File.separator)
            .replace(File.separatorChar, '/')
        return PreviewFilePolicy.isProtectedRelativePath(rel)
    }

    /** Serve one project file for the virtual origin; traversal-proof. */
    private fun serveProjectFile(url: Uri): WebResourceResponse {
        val root = projectDir ?: return blockedResponse()
        // encodedPath + one percent-decode in the policy: url.path is
        // already decoded, and decoding twice 404s names with %/+.
        val rel = PreviewFilePolicy.resolveRelativePath(url.encodedPath)
            ?: return blockedResponse()
        // H1: generated JS must never read secrets same-origin —
        // .env/.git/attachments/key files are refused here exactly as
        // FilesFragment refuses to open them.
        if (PreviewFilePolicy.isProtectedRelativePath(rel)) {
            return blockedResponse()
        }
        var target = File(root, rel)
        if (target.isDirectory) {
            target = findIndex(target.canonicalFile) ?: return blockedResponse()
        }
        if (!target.isFile || !isInside(root, target) ||
            isProtectedProjectFile(root, target)
        ) {
            return blockedResponse()
        }
        val mime = when (target.extension.lowercase()) {
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js", "mjs" -> "text/javascript"
            "json" -> "application/json"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "ico" -> "image/x-icon"
            "woff2" -> "font/woff2"
            "woff" -> "font/woff"
            "ttf" -> "font/ttf"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "mp3" -> "audio/mpeg"
            "txt", "md" -> "text/plain"
            "xml" -> "application/xml"
            "wasm" -> "application/wasm"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
        // M1: shouldInterceptRequest never sees WebSocket/WebRTC, so
        // "internet off" also needs a CSP on served documents (and on
        // service-worker scripts, which get their own policy from
        // their script response): connect-src 'self' refuses wss://
        // and cross-origin fetch/XHR/EventSource at the engine level.
        val headers = if (internetAllowed) {
            mapOf("Cache-Control" to "no-store")
        } else {
            mapOf(
                "Cache-Control" to "no-store",
                "Content-Security-Policy" to PreviewFilePolicy.OFFLINE_CSP,
            )
        }
        return try {
            WebResourceResponse(
                mime,
                "utf-8",
                200,
                "OK",
                headers,
                FileInputStream(target),
            )
        } catch (_: Exception) {
            blockedResponse()
        }
    }

    private fun recreateWebView(old: WebView, reload: Boolean = true) {
        var parent = old.parent as? ViewGroup
        var index = parent?.indexOfChild(old) ?: -1
        var params = old.layoutParams
        parent?.removeView(old)
        runCatching { old.destroy() }
        val ctx = context ?: run {
            webView = null
            return
        }
        if (parent == null) {
            // Old WebView was already detached: re-attach into the
            // FrameLayout that holds the empty view instead of
            // loading invisibly into an unattached WebView (M3).
            val empty = emptyView
            parent = empty?.parent as? ViewGroup
            index = if (parent != null && empty != null) {
                parent.indexOfChild(empty).coerceAtLeast(0)
            } else {
                -1
            }
            if (params == null) {
                params = android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
        }
        if (parent == null) {
            // No container to attach to (view destroyed): do not
            // create/load a WebView nobody can see or stop.
            webView = null
            return
        }
        val fresh = WebView(ctx).apply {
            id = R.id.webPreview
            layoutParams = params
        }
        webView = fresh
        configureWebView(fresh)
        if (defaultUserAgent == null) {
            defaultUserAgent = fresh.settings.userAgentString
        }
        parent.addView(fresh, if (index >= 0) index else parent.childCount)
        if (previewVisible) fresh.onResume()
        if (reload) loadPreview()
    }

    /** Honest internet-egress label + tap toggle under the toolbar. */
    private fun addInternetLabel(rootView: View) {
        val container = rootView as? LinearLayout ?: return
        val density = resources.displayMetrics.density
        val label = TextView(requireContext()).apply {
            textSize = 11f
            setTextColor(
                ContextCompat.getColor(requireContext(), R.color.text_secondary),
            )
            setBackgroundColor(
                ContextCompat.getColor(
                    requireContext(), R.color.surface_container,
                ),
            )
            setPadding(
                (12 * density).toInt(), (4 * density).toInt(),
                (12 * density).toInt(), (4 * density).toInt(),
            )
            isClickable = true
            isFocusable = true
            setOnClickListener {
                internetAllowed = !internetAllowed
                if (internetAllowed) {
                    // A SW may register while ON; the next OFF must
                    // clear it again (pass-4 M2).
                    previewHost()?.let { swClearedHosts.remove(it) }
                }
                persistInternetPreference()
                rendererDeaths = 0 // manual reload
                updateInternetLabel()
                loadPreview()
            }
        }
        internetLabel = label
        updateInternetLabel()
        container.addView(
            label,
            1.coerceAtMost(container.childCount),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private fun updateInternetLabel() {
        internetLabel?.text = if (internetAllowed) {
            "🌐 প্রিভিউতে ইন্টারনেট চালু আছে — সাইটটি অনলাইন থেকে " +
                "ছবি/স্ক্রিপ্ট আনতে পারে। বন্ধ করতে ট্যাপ করুন।"
        } else {
            "🚫 প্রিভিউতে ইন্টারনেট বন্ধ — শুধু প্রজেক্টের ফাইল চলবে। " +
                "চালু করতে ট্যাপ করুন।"
        }
        internetLabel?.contentDescription = internetLabel?.text
    }

    private fun showEmpty(show: Boolean) {
        emptyView?.visibility = if (show) View.VISIBLE else View.GONE
        webView?.visibility = if (show) View.GONE else View.VISIBLE
    }

    private fun toast(message: String) {
        context?.let { Toast.makeText(it, message, Toast.LENGTH_SHORT).show() }
    }

    // ---- Sandbox / path-traversal guard ------------------------------------

    /** Only `<sandbox>/projects/<project>/...` may ever be a project root. */
    private fun projectBases(): List<File> {
        val ctx = context ?: return emptyList()
        return listOfNotNull(
            ctx.filesDir,
            ctx.cacheDir,
            ctx.getExternalFilesDir(null),
            ctx.externalCacheDir
        ).map { File(it, "projects").canonicalFile }
    }

    private fun isInside(root: File, candidate: File): Boolean {
        val rootPath = root.canonicalPath
        val path = candidate.canonicalPath
        return path == rootPath || path.startsWith(rootPath + File.separator)
    }

    private fun resolveProjectDir(raw: String?): File? {
        val ctx = context ?: return null
        val candidate = if (raw.isNullOrBlank()) {
            defaultProjectDir()
        } else {
            val rawFile = File(raw)
            if (rawFile.isAbsolute) rawFile
            else File(File(ctx.filesDir, "projects"), raw)
        }
        // An argument pointing straight at index.html means its folder.
        val dir = if (candidate.isFile) candidate.parentFile ?: candidate else candidate
        val canonical = dir.canonicalFile
        // Refuse anything that is not strictly inside a projects/ folder
        // (../ escapes, symlinks out, and the sandbox root itself, which
        // holds shared_prefs/ + cookie vault + chat files — audit A5).
        if (projectBases().none { base ->
                canonical.path.startsWith(base.path + File.separator)
            }
        ) return null
        return canonical
    }

    private fun defaultProjectDir(): File {
        val ctx = requireContext()
        val projects = File(ctx.filesDir, "projects")
        val current = File(projects, "current")
        if (findIndex(current) != null) return current
        projects.listFiles()
            ?.filter { it.isDirectory }
            ?.sortedBy { it.name.lowercase() }
            ?.firstOrNull { findIndex(it) != null }
            ?.let { return it }
        return current
    }

    private fun findIndex(dir: File): File? {
        if (!dir.isDirectory) return null
        val exact = File(dir, "index.html")
        // A symlinked index.html must not pull a file from outside the
        // project into the preview WebView (audit A5).
        if (exact.isFile && isInside(dir, exact)) return exact.canonicalFile
        return dir.listFiles()?.firstOrNull {
            it.isFile && it.name.equals("index.html", ignoreCase = true) &&
                isInside(dir, it)
        }?.canonicalFile
    }

    companion object {
        const val ARG_PROJECT_DIR = "arg_project_dir"
        private const val STATE_DESKTOP = "state_desktop"
        private const val STATE_PROJECT_DIR = "state_project_dir"
        private const val PREFS_PREVIEW = "preview_prefs"
        private const val DESKTOP_WIDTH_CSS_PX = 1280f
        private const val RENDERER_SURVIVE_MS = 10_000L
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        fun newInstance(projectDir: String? = null): PreviewFragment =
            PreviewFragment().apply {
                arguments = Bundle().apply { putString(ARG_PROJECT_DIR, projectDir) }
            }
    }
}

/**
 * Pure preview-origin / file-serving policy (JVM-testable, pass-3 L11):
 * which host a project gets, which relative paths generated JS may
 * never read, and how an encoded URL path resolves inside the root.
 */
internal object PreviewFilePolicy {

    /**
     * CSP served with every project file while internet is off.
     * `connect-src 'self'` is the only in-WebView lever that also
     * covers WebSocket (wss://) and EventSource, which never reach
     * shouldInterceptRequest (pass-3 M1).
     */
    const val OFFLINE_CSP: String =
        "connect-src 'self'; frame-src 'self' data: blob:; " +
            "form-action 'self'; base-uri 'self'; " +
            // worker-src 'none' (pass-4 M2): a service worker
            // registered while offline could synthesize responses
            // with no CSP header at all, restoring WebSocket
            // egress. Dedicated workers are collateral — preview
            // sites that need them can opt into internet.
            "object-src 'self' data: blob:; worker-src 'none'"

    private val PREVIEW_HOST = Regex("""p\.preview[0-9a-f]{16}""")
    private val KEY_EXTENSIONS = setOf(
        "key", "pem", "p12", "pfx", "jks", "keystore",
    )
    private val KEY_FILENAMES = setOf(
        "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519",
        "credentials.json", ".npmrc", ".pypirc", ".netrc",
        // Pass-4 L1: plausible agent-written secret files.
        "auth.json", "env.json", "secrets.json", "secrets.yaml",
        "secrets.yml", "keystore",
    )
    private val SECRET_BASE_NAMES = setOf(
        "secret", "secrets", "token", "tokens", "credentials",
    )

    /**
     * Per-project host with NO shared parent domain (pass-3 M2): the
     * unique fake TLD `preview<hash>` means a page cannot set a
     * parent-domain cookie (`domain=.preview.local` under the old
     * scheme) that other projects would receive; the TLD itself is
     * a public suffix under the default PSL rule, so even
     * `domain=.preview<hash>` is rejected. The host is only ever
     * intercepted and served from disk — it never reaches DNS.
     * Changing the scheme resets preview localStorage/cookies once.
     */
    fun hostForProject(canonicalPath: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonicalPath.toByteArray(Charsets.UTF_8))
        val hex = digest.take(8).joinToString("") { "%02x".format(it) }
        return "p.preview$hex"
    }

    /** Own or another project's preview host (incl. the legacy scheme). */
    fun isPreviewHost(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h.endsWith(".preview.local") || PREVIEW_HOST.matches(h)
    }

    /**
     * Paths generated JS must never read same-origin (pass-3 H1):
     * any dotfile/dot-dir segment (.env, .git/, .npmrc, …), *.env,
     * key material (*.key/pem/p12/…, id_rsa, credentials.json), and
     * the top-level attachments/ folder (user uploads, not site
     * assets). Mirrors FilesFragment's protected-.env rule, wider.
     */
    fun isProtectedRelativePath(relativePath: String): Boolean {
        val segments = relativePath.split('/', '\\')
            .filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty()) return false
        if (segments.any { it.startsWith(".") }) return true
        if (segments.first().equals("attachments", ignoreCase = true)) {
            return true
        }
        val name = segments.last().lowercase()
        if (name in KEY_FILENAMES) return true
        if (name.endsWith(".env") || ".env." in name) return true
        if (name.startsWith("service-account")) return true
        if (name.substringBefore('.') in SECRET_BASE_NAMES) return true
        if ("private" in name && "key" in name) return true
        val ext = name.substringAfterLast('.', "")
        return ext in KEY_EXTENSIONS
    }

    /**
     * Encoded URL path -> safe relative path inside the project, or
     * null. Percent-decodes exactly once (UTF-8); rejects traversal
     * segments (including encoded ones), backslashes, NUL/control
     * characters and malformed percent escapes. Blank -> index.html.
     */
    fun resolveRelativePath(encodedPath: String?): String? {
        if (encodedPath == null) return null
        val decoded = percentDecodeOnce(encodedPath) ?: return null
        if (decoded.any { it.code < 0x20 || it.code == 0x7F || it == '\\' }) {
            return null
        }
        val segments = decoded.split('/')
            .filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." }) return null
        return if (segments.isEmpty()) {
            "index.html"
        } else {
            segments.joinToString("/")
        }
    }

    private fun percentDecodeOnce(value: String): String? {
        val bytes = java.io.ByteArrayOutputStream(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%') {
                if (i + 2 >= value.length) return null
                val hi = Character.digit(value[i + 1], 16)
                val lo = Character.digit(value[i + 2], 16)
                if (hi < 0 || lo < 0) return null
                bytes.write(hi * 16 + lo)
                i += 3
            } else {
                bytes.write(c.toString().toByteArray(Charsets.UTF_8))
                i++
            }
        }
        val decoded = String(bytes.toByteArray(), Charsets.UTF_8)
        // Invalid UTF-8 decodes to U+FFFD; refuse rather than guess
        // which file was meant.
        return decoded.takeUnless { '\uFFFD' in it }
    }
}
