package com.farid.websitebuilder.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.view.Gravity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.farid.websitebuilder.R
import com.farid.websitebuilder.browser.BrowserController
import com.farid.websitebuilder.chat.BuildVerify
import com.farid.websitebuilder.core.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/**
 * Website preview: loads index.html from the sandbox project folder into a WebView.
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
    private var btnPreviewFixTop: Button? = null
    private var btnPreviewConsole: ImageButton? = null
    private var btnPreviewExport: ImageButton? = null
    private var errorBanner: LinearLayout? = null
    private var tvErrorSummary: TextView? = null
    private var btnPreviewFix: Button? = null
    private var lastHealthReport: PreviewHealthReport? = null

    /**
     * 1-tap "Fix with the assistant" callback wired by MainActivity:
     * receives the assembled diagnostic prompt and optional JPEG data URL.
     */
    var onFixWithAssistantListener: ((promptText: String, imageDataUrl: String?) -> Unit)? = null
    private var errorBar: View? = null
    private var tvPreviewError: TextView? = null

    /**
     * 1-tap Fix host hook: MainActivity switches to the chat tab
     * and sends the prompt as a normal user turn. Set on fragment
     * creation AND on restore (the fragment outlives the activity
     * instance that first created it).
     */
    var onFixRequested: ((String) -> Unit)? = null

    /** One-tap ZIP export hook wired by MainActivity.showProjectExport(). */
    var onExportRequested: (() -> Unit)? = null

    // Signature of the error set the user dismissed; the bar stays
    // hidden for exactly that set and returns for any new error.
    private var dismissedFixSignature: String? = null

    // Load-level failure (HTTP main frame / renderer give-up) that
    // may have no console error line; included in the Fix context.
    private var loadErrorText: String? = null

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
    // Hosts whose service workers / Cache Storage were CONFIRMED
    // cleared while internet is off (pass-5 M2: only a host-
    // authored clear document reporting zero registrations/caches
    // marks a host; never a page-writable flag). Turning internet
    // back ON removes the host so the next OFF clears again.
    private val swClearedHosts = mutableSetOf<String>()
    // Host with a clear document currently loading/polling.
    private var swClearInFlightHost: String? = null
    // Hosts whose clear failed/timed out this load cycle: load the
    // page anyway (honest sites must not brick) but do not loop
    // clear->load->clear; the next refresh/manual reload/toggle
    // retries (pass-5 M2).
    private val swClearSuppressedHosts = mutableSetOf<String>()
    // Root path the in-memory internetAllowed belongs to, so the
    // shared projects/current fallback keeps its session toggle
    // without persisting it for the next site (pass-4 L4).
    private var internetRootPath: String? = null
    // React phone-preview entry (e.g. src/main.tsx) for the current
    // project, or null for a plain static site. @Volatile:
    // shouldInterceptRequest reads it on a background thread.
    @Volatile
    private var reactEntry: String? = null
    // Application context for asset reads from the intercept
    // thread (fragment context is main-thread state).
    @Volatile
    private var appContext: Context? = null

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
        btnPreviewFixTop = view.findViewById(R.id.btnPreviewFixTop)
        btnPreviewConsole = view.findViewById(R.id.btnPreviewConsole)
        btnPreviewExport = view.findViewById(R.id.btnPreviewExport)
        errorBanner = view.findViewById(R.id.llPreviewErrorBanner)
        tvErrorSummary = view.findViewById(R.id.tvPreviewErrorSummary)
        btnPreviewFix = view.findViewById(R.id.btnPreviewFix)
        errorBar = view.findViewById(R.id.previewErrorBar)
        tvPreviewError = view.findViewById(R.id.tvPreviewError)
        view.findViewById<Button>(R.id.btnPreviewFixBar)
            .setOnClickListener { requestFix() }
        view.findViewById<Button>(R.id.btnPreviewErrorDismiss)
            .setOnClickListener {
                dismissedFixSignature = fixSignature(currentFixErrors())
                refreshFixBar()
            }

        if (savedInstanceState != null) {
            desktopMode = savedInstanceState.getBoolean(STATE_DESKTOP, desktopMode)
            if (savedInstanceState.containsKey(STATE_PROJECT_DIR)) {
                hasProjectDirOverride = true
                projectDirOverride = savedInstanceState.getString(STATE_PROJECT_DIR)
            }
        }
        appContext = view.context.applicationContext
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
            loadErrorText = null
            // Manual reload also retries a failed SW clear.
            previewHost()?.let { swClearSuppressedHosts.remove(it) }
            loadPreview()
        }
        btnPreviewConsole?.setOnClickListener { showConsoleLogDialog() }
        btnPreviewExport?.setOnClickListener {
            val hook = onExportRequested
            if (hook != null) {
                hook()
            } else {
                toast("Open a project chat to export ZIP.")
            }
        }
        btnPreviewFixTop?.setOnClickListener { triggerFixWithAssistant() }
        btnPreviewFix?.setOnClickListener { triggerFixWithAssistant() }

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
        swClearInFlightHost = null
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
        btnPreviewFixTop = null
        btnPreviewConsole = null
        btnPreviewExport = null
        errorBanner = null
        tvErrorSummary = null
        btnPreviewFix = null
        lastHealthReport = null
        errorBar = null
        tvPreviewError = null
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
        // Pass-5 L1: in renderer give-up, agent rewrites must not
        // re-crash the renderer once per refresh; only the manual
        // reload button (or a chat switch, which resets the
        // counter) loads again.
        if (rendererDeaths >= 2) {
            emptyView?.text =
                "The preview keeps closing — the site may be " +
                    "too heavy. Try the reload button above."
            loadErrorText =
                "preview renderer keeps closing (possible " +
                    "crash/OOM in the generated site)"
            showEmpty(true)
            refreshFixBar()
            return
        }
        // A rewrite is a new OFF load: retry a failed SW clear.
        previewHost()?.let { swClearSuppressedHosts.remove(it) }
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
                val prefs = ctx.getSharedPreferences(
                    PREFS_PREVIEW, Context.MODE_PRIVATE,
                )
                pruneInternetPrefs(prefs)
                val stored = prefs.all[internetPrefKey(root)]
                // Boolean = legacy format; Long = opt-in timestamp.
                stored == true || stored is Long
            }
        }
        internetRootPath = rootPath
        updateInternetLabel()
    }

    /**
     * Pass-5 L2: opt-in entries are keyed by path hash, so a
     * deleted project's entry cannot be matched to its folder;
     * age them out instead. Legacy `false`/foreign values are
     * dropped, legacy `true` is converted to a timestamp so it
     * ages out too, and entries older than the retention window
     * (or implausibly future-dated) are removed — re-opting-in is
     * one tap on the label.
     */
    private fun pruneInternetPrefs(
        prefs: android.content.SharedPreferences,
    ) {
        val now = System.currentTimeMillis()
        val editor = prefs.edit()
        var changed = false
        for ((key, value) in prefs.all) {
            if (!key.startsWith("internet_")) continue
            when (PreviewFilePolicy.internetPrefAction(value, now)) {
                PreviewFilePolicy.InternetPrefAction.KEEP -> Unit
                PreviewFilePolicy.InternetPrefAction.REMOVE -> {
                    editor.remove(key)
                    changed = true
                }
                PreviewFilePolicy.InternetPrefAction.CONVERT_TO_TIMESTAMP -> {
                    editor.putLong(key, now)
                    changed = true
                }
            }
        }
        if (changed) editor.apply()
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
        loadErrorText = null
        dismissedFixSignature = null
        // projectDir still names the outgoing chat until refresh()
        // re-resolves it; hide now so its errors never flash here.
        errorBar?.visibility = View.GONE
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
        // No alpha dimming (it broke AA contrast); selected and
        // unselected are distinct background+text container pairs,
        // matching the mode chips on the chat tab.
        fun paint(button: Button?, selected: Boolean) {
            button ?: return
            button.alpha = 1f
            button.isSelected = selected
            button.backgroundTintList =
                android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(
                        button.context,
                        if (selected) R.color.primary_container
                        else R.color.surface_container,
                    )
                )
            button.setTextColor(
                ContextCompat.getColor(
                    button.context,
                    if (selected) R.color.on_primary_container
                    else R.color.text_secondary,
                )
            )
            button.setTypeface(
                null,
                if (selected) Typeface.BOLD else Typeface.NORMAL,
            )
        }
        paint(btnPhone, selected = !desktopMode)
        paint(btnDesktop, selected = desktopMode)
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
        // Console/error capture into the preview/agent log: what
        // the generated site actually did (including the React
        // loader's structured reports) must be visible to the
        // agent and in logcat, not lost in a blank page. No JS
        // bridge is added — console is one-way, page -> host.
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(
                consoleMessage: ConsoleMessage?,
            ): Boolean {
                val msg = consoleMessage ?: return true
                val level = when (msg.messageLevel()) {
                    ConsoleMessage.MessageLevel.ERROR -> "error"
                    ConsoleMessage.MessageLevel.WARNING -> "warn"
                    ConsoleMessage.MessageLevel.DEBUG -> "debug"
                    ConsoleMessage.MessageLevel.TIP -> "info"
                    else -> "log"
                }
                val entry = PreviewConsoleLog.add(
                    level = level,
                    message = msg.message(),
                    source = msg.sourceId(),
                    line = msg.lineNumber(),
                    projectKey = projectKey(),
                )
                Log.i(PREVIEW_LOG_TAG, entry.format())
                if (entry.level == "error") {
                    view?.post {
                        refreshHealthFromConsole()
                        refreshFixBar()
                    }
                }
                return true
            }
        }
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
                                toast("Files outside the project can't be opened.")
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
                                    toast("There is no index.html in this folder.")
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
                            // Internet ON is not a LAN pass: a
                            // subframe to a private/localhost or
                            // nonstandard-port origin (or a host
                            // already known to resolve non-global)
                            // is refused here; unknown hosts are
                            // resolved authoritatively in
                            // shouldInterceptRequest, off the UI
                            // thread, before the load proceeds.
                            !PreviewFilePolicy
                                .externalHttpsNavigationAllowed(
                                    url.host, url.port,
                                ) { host ->
                                    BrowserController.cachedDnsVerdict(
                                        host, 15_000L,
                                    )
                                }
                        } else if (!request.hasGesture()) {
                            true
                        } else {
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, url))
                            } catch (_: Exception) {
                                toast("Couldn't open the link.")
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
                                toast("Couldn't open the link.")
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
                // Snapshot once (audit S5): a chat switch or
                // internet toggle on the main thread mid-load must
                // not serve the previous project's files (or the
                // wrong CSP) to this page. The request host must
                // match the snapshotted project's host.
                val rootSnapshot = projectDir
                val hostSnapshot = rootSnapshot?.let {
                    PreviewFilePolicy.hostForProject(it.canonicalPath)
                }
                val internetSnapshot = internetAllowed
                return when (url.scheme?.lowercase()) {
                    "https" -> when {
                        // Reserved host prefix first: the React
                        // preview runtime (host page, loader,
                        // bundled assets, files.json) is served by
                        // the app, never shadowable by project
                        // files under the same path.
                        url.host == hostSnapshot &&
                            url.encodedPath?.startsWith(
                                "/" + PreviewReactPolicy.RESERVED_PREFIX,
                            ) == true -> serveReserved(
                            url, rootSnapshot, internetSnapshot,
                        )
                        url.host == hostSnapshot -> serveProjectFile(
                            url, rootSnapshot, internetSnapshot,
                        )
                        PreviewFilePolicy.isPreviewHost(url.host) ->
                            blockedResponse()
                        !internetSnapshot -> blockedResponse()
                        // Internet ON: same private/nonstandard-
                        // port/DNS gate as the in-app browser.
                        // Generated JS must not fetch/POST/iframe
                        // https://127.0.0.1, LAN hosts, single-
                        // label names, public hosts on probing
                        // ports, or names resolving non-global
                        // (DNS rebinding); resolver failure fails
                        // closed. TTLs mirror BrowserController
                        // (15s main frame, 60s subresource).
                        else -> {
                            val mainFrame =
                                request?.isForMainFrame == true
                            val allowed = PreviewFilePolicy
                                .externalHttpsAllowed(
                                    url.host, url.port,
                                ) { host ->
                                    BrowserController.dnsVerdict(
                                        host,
                                        if (mainFrame) {
                                            15_000L
                                        } else {
                                            60_000L
                                        },
                                        mainFrame,
                                    )
                                }
                            if (allowed) null else blockedResponse()
                        }
                    }
                    "data", "blob", "about" -> null
                    "file" -> {
                        val target = fileUrlTarget(url)
                        val root = rootSnapshot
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
                val url = request?.url?.toString().orEmpty()
                // Ignore the deliberate about:blank on switch/empty.
                if (url == "about:blank") return
                val description = error?.description?.toString()
                    ?: "load error"
                if (request?.isForMainFrame == true) {
                    // Visible, named failure instead of a blank
                    // WebView with a stale empty-state label.
                    val entry = PreviewConsoleLog.add(
                        "error",
                        "preview page failed to load: $description ($url)",
                        projectKey = projectKey(),
                    )
                    Log.i(PREVIEW_LOG_TAG, entry.format())
                    emptyView?.text =
                        "The preview could not load this site: " +
                            "$description. Tap the reload button " +
                            "above to try again."
                    showEmpty(true)
                    refreshHealthFromConsole()
                    refreshFixBar()
                } else {
                    PreviewConsoleLog.add(
                        "warn",
                        "preview resource failed: $description ($url)",
                        projectKey = projectKey(),
                    )
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                val status = errorResponse?.statusCode ?: return
                if (status < 400) return
                val url = request?.url?.toString().orEmpty()
                if (request?.isForMainFrame == true &&
                    request.url?.host == previewHost()
                ) {
                    val entry = PreviewConsoleLog.add(
                        "error",
                        "preview page HTTP $status: $url",
                        projectKey = projectKey(),
                    )
                    Log.i(PREVIEW_LOG_TAG, entry.format())
                    emptyView?.text =
                        "The preview could not load this site " +
                            "(HTTP $status). The entry file may be " +
                            "missing — tap reload after the agent " +
                            "fixes it."
                    loadErrorText =
                        "preview page HTTP $status: $url"
                    showEmpty(true)
                    refreshHealthFromConsole()
                    refreshFixBar()
                } else {
                    PreviewConsoleLog.add(
                        "info",
                        "preview resource HTTP $status: $url",
                        projectKey = projectKey(),
                    )
                }
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                val host = url?.let { runCatching { Uri.parse(it).host }
                    .getOrNull() }
                if (host == null || host != previewHost()) return
                // Plain static pages get the same error capture
                // the React loader installs for itself: window
                // errors / unhandled rejections are forwarded to
                // console.error with the structured prefix, which
                // onConsoleMessage records in the preview log.
                // (Page-writable, so treated as untrusted text.)
                if (url?.contains(PreviewReactPolicy.RESERVED_PREFIX) != true) {
                    view?.evaluateJavascript(ERROR_HOOK_JS, null)
                }
                // Early errors the page-finished hook above cannot
                // see (script-load window errors, rejections) were
                // buffered by the BuildVerify capture hook injected
                // into served HTML; merge them into the log that
                // verify_build reads. Page-writable, so untrusted
                // text only, de-duplicated against onConsoleMessage.
                val keyAtFinish = projectKey()
                view?.evaluateJavascript(CONSOLE_READBACK_JS) { value ->
                    val lines = runCatching {
                        val inner = Json.parseOrNull(value.orEmpty())
                            ?.asStringOrNull() ?: return@runCatching null
                        Json.parseOrNull(inner)?.asArray()?.items
                            ?.mapNotNull { it.asStringOrNull() }
                    }.getOrNull().orEmpty()
                    if (lines.isNotEmpty()) {
                        PreviewConsoleLog.addHookEntries(
                            lines, keyAtFinish,
                        )
                        // Early errors (before the page-finished
                        // hook existed) must also be VISIBLE on
                        // plain pages, not only in the log. The
                        // React loader banners its own errors.
                        val firstError = lines.firstOrNull {
                            it.startsWith("error:", ignoreCase = true)
                        }
                        if (firstError != null &&
                            url?.contains(
                                PreviewReactPolicy.RESERVED_PREFIX,
                            ) != true
                        ) {
                            val jsMessage = Json.stringify(
                                "Preview error: " +
                                    firstError.substringAfter(':').trim().take(300),
                            )
                            view?.evaluateJavascript(
                                "window.__wbShowPreviewError&&" +
                                    "window.__wbShowPreviewError($jsMessage)",
                                null,
                            )
                        }
                    }
                    refreshHealthFromConsole()
                }
                // Pass-4 L3: finishing is not surviving — a page that
                // loads then OOMs the renderer from JS must still
                // count toward the give-up limit. Reset only if this
                // page is still the latest finish after a delay.
                refreshFixBar()
                val token = ++pageFinishToken
                view?.postDelayed({
                    if (token == pageFinishToken) rendererDeaths = 0
                }, RENDERER_SURVIVE_MS)
                // Run DOM health inspection after initial client render settles.
                if (url?.contains(SW_CLEAR_PATH) != true) {
                    view?.postDelayed({
                        if (token == pageFinishToken && webView === view && isAdded) {
                            runDomHealthProbe(view)
                        }
                    }, DOM_HEALTH_DELAY_MS)
                }
                // Pass-5 M2 backstop: loadPreview() normally runs
                // the host-verified SW clear BEFORE the project page
                // loads. If a page still finished uncleared (e.g.
                // in-page navigation), clear now — but never mark
                // the host cleared before confirmation, and never
                // loop after a failure this cycle.
                if (!internetAllowed && host !in swClearedHosts &&
                    host !in swClearSuppressedHosts &&
                    swClearInFlightHost == null &&
                    url?.contains(SW_CLEAR_PATH) != true
                ) {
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
                // Pass-5 L1: a death invalidates the pending
                // survival reset — otherwise the 10s timer zeroes
                // the counter after give-up and the next rewrite
                // reloads the crash page with a fresh budget.
                pageFinishToken++
                swClearInFlightHost = null
                rendererDeaths++
                val giveUp = rendererDeaths >= 2
                if (old != null) recreateWebView(old, reload = !giveUp)
                if (giveUp) {
                    emptyView?.text =
                        "The preview keeps closing — the site may be " +
                            "too heavy. Try the reload button above."
                    loadErrorText =
                        "preview renderer keeps closing (possible " +
                            "crash/OOM in the generated site)"
                    showEmpty(true)
                    refreshFixBar()
                    toast("The preview can't be loaded.")
                } else {
                    toast("Reloading the preview…")
                }
                return true
            }
            // onReceivedSslError deliberately not overridden: the
            // default cancels the load.
        }
    }

    /** Console-log scope key for the current project. */
    private fun projectKey(): String? =
        runCatching { projectDir?.canonicalPath }.getOrNull()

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
        // React source project? (src/main.tsx or a module script
        // into src/.) Detected fresh each load so agent rewrites
        // that add/remove the entry switch modes correctly.
        reactEntry = if (root != null) detectReactEntry(root, index) else null
        updateInternetLabel()
        updateErrorBanner(null)
        // Re-validate at load time: index.html could have been swapped
        // for a symlink out of the project since it was resolved.
        // A React project may preview from its entry even before
        // index.html exists; a static site still needs its index.
        val indexOk = index != null && root != null && index.isFile &&
            isInside(root, index) && !isProtectedProjectFile(root, index)
        if (root == null || (!indexOk && reactEntry == null)) {
            emptyView?.setText(R.string.preview_no_index)
            showEmpty(true)
            web.loadUrl("about:blank")
            return
        }
        // index.html points at a React source entry that does
        // not exist: loading it statically is a guaranteed blank
        // page (empty #root + 404 module script). Name the
        // missing file instead.
        if (reactEntry == null && indexOk) {
            val missing = missingSourceEntry(root, index)
            if (missing != null) {
                val entry = PreviewConsoleLog.add(
                    "error",
                    "preview entry missing: index.html loads " +
                        "$missing but that file does not exist",
                    projectKey = root.canonicalPath,
                )
                Log.i(PREVIEW_LOG_TAG, entry.format())
                emptyView?.text =
                    "This site's entry file is missing: " +
                        "index.html loads $missing, but that file " +
                        "does not exist yet. Ask the agent to " +
                        "create it, then tap reload."
                showEmpty(true)
                refreshHealthFromConsole()
                refreshFixBar()
                web.loadUrl("about:blank")
                return
            }
        }
        // Pass-5 M2: while internet is OFF, a service worker
        // registered during an ON period (or by an older build)
        // could serve this navigation from Cache Storage with no
        // offline CSP. Run the host-verified clear BEFORE the
        // project page loads; completion re-enters loadPreview().
        val host = previewHost()
        if (!internetAllowed && host != null &&
            host !in swClearedHosts && host !in swClearSuppressedHosts
        ) {
            if (swClearInFlightHost == host) {
                // Clear already running; its completion loads.
                showEmpty(false)
                return
            }
            if (swClearInFlightHost != null) {
                // Stale clear for another host (chat switch): its
                // poll aborts on host mismatch; do not let it block
                // this host's clear.
                swClearInFlightHost = null
            }
            showEmpty(false)
            clearServiceWorkersThenReload(web, host)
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
        // React projects load the host page instead: it transforms
        // TSX/JSX on-device (approximate phone preview, labelled
        // as such) rather than rendering the raw index.html blank.
        // Fresh load = fresh console record for this project:
        // verify_build must not fail on errors from the previous
        // build of the site (fixed since) or another chat's page.
        PreviewConsoleLog.beginLoad(root.canonicalPath)
        loadErrorText = null
        dismissedFixSignature = null
        refreshFixBar()
        val entry = reactEntry
        if (entry != null) {
            PreviewConsoleLog.add(
                "info", "phone preview (React) entry: $entry",
                projectKey = root.canonicalPath,
            )
            web.loadUrl("https://" + previewHost() +
                PreviewReactPolicy.HOST_PATH)
        } else {
            web.loadUrl(
                "https://" + previewHost() + "/" +
                    Uri.encode(index!!.name),
            )
        }
    }

    /**
     * Cheap React-entry detection for load time: existence of the
     * Vite entry candidates plus the index.html module script.
     * Full file collection happens later, on the intercept thread.
     */
    /** Source entry named by index.html but absent on disk. */
    private fun missingSourceEntry(root: File, index: File?): String? {
        val indexHtml = index?.takeIf {
            it.isFile && isInside(root, it) &&
                !isProtectedProjectFile(root, it) && it.length() <= 262_144
        }?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
            ?: return null
        // Only hijack pages that are React hosts (empty root
        // mount point); a static page with a stray module script
        // still renders its HTML.
        if (!Regex("""id\s*=\s*["'](root|app)["']""")
                .containsMatchIn(indexHtml)
        ) {
            return null
        }
        val scriptEntry = PreviewReactPolicy.moduleScriptEntry(indexHtml)
            ?: return null
        val file = File(root, scriptEntry)
        return if (file.isFile && isInside(root, file)) {
            null
        } else {
            scriptEntry
        }
    }

    private fun detectReactEntry(root: File, index: File?): String? {
        val paths = mutableSetOf<String>()
        for (candidate in PreviewReactPolicy.ENTRY_CANDIDATES) {
            val f = File(root, candidate)
            if (f.isFile && isInside(root, f) &&
                !isProtectedProjectFile(root, f)
            ) {
                paths.add(candidate)
            }
        }
        val indexHtml = index?.takeIf {
            it.isFile && isInside(root, it) &&
                !isProtectedProjectFile(root, it) && it.length() <= 262_144
        }?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
        if (indexHtml != null) {
            // The module-script entry may be a non-candidate path;
            // confirm it exists before offering it to the policy.
            val scriptEntry = PreviewReactPolicy.moduleScriptEntry(indexHtml)
            if (scriptEntry != null && scriptEntry !in paths) {
                val f = File(root, scriptEntry)
                if (f.isFile && isInside(root, f) &&
                    !isProtectedProjectFile(root, f)
                ) {
                    paths.add(scriptEntry)
                }
            }
        }
        return PreviewReactPolicy.detectEntry(paths, indexHtml)
    }

    /**
     * Serve the reserved /__wb_preview/ namespace: host page,
     * files.json (built fresh from disk), and bundled runtime
     * assets. Runs on a background thread. Project files can
     * never shadow these paths (serveProjectFile refuses the
     * prefix, and this branch is matched first).
     */
    private fun serveReserved(
        url: Uri,
        root: File?,
        internet: Boolean,
    ): WebResourceResponse {
        val name = url.encodedPath
            ?.removePrefix("/" + PreviewReactPolicy.RESERVED_PREFIX)
            ?: return blockedResponse()
        // Single path segment only, from the whitelist.
        if (name.contains('/') || name.contains("..")) {
            return blockedResponse()
        }
        val mime = PreviewReactPolicy.reservedAssetMime(name)
            ?: return blockedResponse()
        val headers = mapOf(
            "Cache-Control" to "no-store",
            "Content-Security-Policy" to
                PreviewFilePolicy.cspFor(internet),
        )
        val body: ByteArray = when (name) {
            "host.html" -> BuildVerify.injectPreviewConsoleHook(
                PreviewReactPolicy.hostHtml(),
            ).toByteArray(Charsets.UTF_8)
            "files.json" -> buildFilesJsonBody(root, internet)
                ?: return blockedResponse()
            else -> {
                val ctx = appContext ?: return blockedResponse()
                runCatching {
                    ctx.assets.open("preview/$name").use { it.readBytes() }
                }.getOrNull() ?: return blockedResponse()
            }
        }
        return WebResourceResponse(
            mime, "utf-8", 200, "OK", headers,
            ByteArrayInputStream(body),
        )
    }

    /**
     * Collect the project's text files (bounded, protected paths
     * excluded) and build files.json for the loader. Entry,
     * index.html and src/ code are collected FIRST so the caps
     * can never truncate the entry out of a large project (which
     * previewed as a blank page). Also logs the named
     * unsupported-import list so the agent sees it even before
     * the loader's banner renders. [root]/[internet] are the
     * intercept-thread snapshots (audit S5).
     */
    private fun buildFilesJsonBody(
        root: File?,
        internet: Boolean,
    ): ByteArray? {
        val projectRoot = root ?: return null
        val entry = reactEntry ?: return null
        val collected = PreviewFilesJsonCollector.collect(
            projectRoot, entry,
        )
        val files = collected.files
        val unsupported = PreviewReactPolicy.unsupportedImports(files)
        if (unsupported.isNotEmpty()) {
            // Info, not error: stubbed packages still render, so
            // this must not fail verify_build (see policy).
            val entryLog = PreviewConsoleLog.add(
                "info",
                PreviewReactPolicy.unsupportedImportsMessage(
                    unsupported,
                ),
                projectKey = projectRoot.canonicalPath,
            )
            Log.i(PREVIEW_LOG_TAG, entryLog.format())
        }
        return PreviewReactPolicy.buildFilesJson(
            entry = entry,
            internetAllowed = internet,
            files = files,
            truncated = collected.truncated,
        ).toByteArray(Charsets.UTF_8)
    }

    /**
     * Host-verified service-worker clear (pass-5 M2).
     *
     * The old flow ran the clear script inside the project page
     * and trusted `window.__wbSwResult` — a page-writable global a
     * site that registered a SW while internet was ON could forge
     * ("none" getter), keeping its CSP-less cached page (and
     * WebSocket egress) alive with internet OFF. It also marked
     * the host cleared before clearing even started.
     *
     * Now the clear runs in a HOST-AUTHORED document loaded with
     * [WebView.loadDataWithBaseURL] on the project origin: no
     * project JS ever runs in it, so its result cannot be forged
     * by the page, and a registered SW cannot intercept a data
     * load. The script unregisters every registration, deletes
     * every cache, then RE-QUERIES both and only reports
     * "cleared"/"none" when zero remain. The host is marked
     * cleared only on that confirmation; failure/timeout/abort
     * leaves it unmarked and suppresses retries until the next
     * refresh/manual reload/toggle, so an honest site is never
     * bricked and the clear never loops.
     */
    private fun clearServiceWorkersThenReload(web: WebView?, host: String) {
        val view = web ?: webView ?: return
        if (swClearInFlightHost == host) return
        swClearInFlightHost = host
        fun finish(confirmed: Boolean) {
            if (swClearInFlightHost == host) swClearInFlightHost = null
            if (webView !== view || internetAllowed ||
                previewHost() != host
            ) {
                // Aborted by switch/toggle/destroy: not marked, not
                // suppressed — the next OFF load retries.
                return
            }
            if (confirmed) {
                swClearedHosts.add(host)
                swClearSuppressedHosts.remove(host)
            } else {
                swClearSuppressedHosts.add(host)
            }
            loadPreview()
        }
        view.stopLoading()
        view.loadDataWithBaseURL(
            "https://" + host + SW_CLEAR_PATH,
            PreviewFilePolicy.SW_CLEAR_HTML,
            "text/html",
            "utf-8",
            "https://" + host + SW_CLEAR_PATH,
        )
        fun poll(attempt: Int) {
            if (webView !== view || internetAllowed ||
                previewHost() != host || swClearInFlightHost != host
            ) {
                if (swClearInFlightHost == host) {
                    swClearInFlightHost = null
                }
                return
            }
            view.evaluateJavascript(
                "window.__wbSwResult||'pending'",
            ) { result ->
                if (webView !== view || swClearInFlightHost != host) {
                    return@evaluateJavascript
                }
                when {
                    PreviewFilePolicy.swClearConfirmed(result) ->
                        finish(confirmed = true)
                    result == "\"failed\"" -> finish(confirmed = false)
                    attempt >= SW_CLEAR_MAX_POLLS ->
                        finish(confirmed = false)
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

    /**
     * Serve one project file for the virtual origin;
     * traversal-proof. [root]/[internet] are the intercept-thread
     * snapshots (audit S5), never re-read from fragment state.
     */
    private fun serveProjectFile(
        url: Uri,
        root: File?,
        internet: Boolean,
    ): WebResourceResponse {
        val projectRoot = root ?: return blockedResponse()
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
        // The reserved preview-runtime prefix is host-served only;
        // a project file there must never be served as project
        // content (it would shadow the loader/host page).
        if (rel == PreviewReactPolicy.RESERVED_PREFIX.trimEnd('/') ||
            rel.startsWith(PreviewReactPolicy.RESERVED_PREFIX)
        ) {
            return blockedResponse()
        }
        var target = File(projectRoot, rel)
        if (target.isDirectory) {
            target = findIndex(target.canonicalFile) ?: return blockedResponse()
        }
        if (!target.isFile || !isInside(projectRoot, target) ||
            isProtectedProjectFile(projectRoot, target)
        ) {
            return blockedResponse()
        }
        val mime = when (target.extension.lowercase()) {
            "html", "htm" -> "text/html"
            "css", "scss", "sass", "less" -> "text/css"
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
        // served documents (and service-worker scripts, which get
        // their own policy from their script response) always carry
        // a CSP: offline connect-src 'self' refuses all cross-origin
        // connect egress; online connect-src 'self' https: wss:
        // still refuses cleartext ws:// (e.g. ws://127.0.0.1) at the
        // engine level, while https fetch/XHR/EventSource is gated
        // per-request in shouldInterceptRequest.
        val headers = mapOf(
            "Cache-Control" to "no-store",
            "Content-Security-Policy" to
                PreviewFilePolicy.cspFor(internet),
        )
        return try {
            // HTML documents get the BuildVerify console-capture
            // hook as first head script (served copy only, never
            // written to the user's file) so early window errors
            // reach verify_build; bounded, raw stream otherwise.
            val body = if (mime == "text/html" &&
                target.length() <= MAX_HOOK_HTML_BYTES
            ) {
                ByteArrayInputStream(
                    BuildVerify.injectPreviewConsoleHook(
                        target.readText(Charsets.UTF_8),
                    ).toByteArray(Charsets.UTF_8),
                )
            } else {
                FileInputStream(target)
            }
            WebResourceResponse(
                mime,
                "utf-8",
                200,
                "OK",
                headers,
                body,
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
            // Pass-5 L2: security-relevant toggle gets a 48dp
            // touch target, not ~24dp of 11sp text.
            minHeight = (48 * density).toInt()
            gravity = android.view.Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener {
                internetAllowed = !internetAllowed
                // Either direction is a fresh OFF/ON cycle for the
                // SW clear: ON may register a SW (next OFF must
                // clear again, pass-4 M2); OFF retries a failed
                // clear instead of staying suppressed (pass-5 M2).
                previewHost()?.let {
                    swClearedHosts.remove(it)
                    swClearSuppressedHosts.remove(it)
                }
                if (internetAllowed) swClearInFlightHost = null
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
        val internet = if (internetAllowed) {
            "🌐 Internet is on in the preview — the site can load " +
                "images/scripts online. Tap to turn off."
        } else {
            "🚫 Internet is off in the preview — only project files will run. " +
                "Tap to turn on."
        }
        // Honest labelling: React mode is an approximate on-phone
        // transform, not a full Vite build.
        internetLabel?.text = if (reactEntry != null) {
            "📱 Phone preview (React, approximate — not a full " +
                "Vite build). $internet"
        } else {
            internet
        }
        internetLabel?.contentDescription = internetLabel?.text
    }

    private fun showEmpty(show: Boolean) {
        emptyView?.visibility = if (show) View.VISIBLE else View.GONE
        webView?.visibility = if (show) View.GONE else View.VISIBLE
        btnPreviewFixTop?.visibility =
            if (show && lastHealthReport?.hasIssues != true) View.GONE else View.VISIBLE
    }

    private fun currentErrorLines(): List<String> =
        PreviewConsoleLog.verifyEntries(projectKey(), limit = 20)
            .filter { it.startsWith("error:", ignoreCase = true) }

    private fun refreshHealthFromConsole() {
        val errs = currentErrorLines()
        val prev = lastHealthReport
        val updated = if (prev != null) {
            prev.copy(consoleErrors = errs)
        } else {
            PreviewHealthReport(consoleErrors = errs)
        }
        updateErrorBanner(updated)
    }

    private fun runDomHealthProbe(web: WebView?) {
        if (web == null || !isAdded) return
        val errs = currentErrorLines()
        runCatching {
            web.evaluateJavascript(PreviewHealthReport.DOM_HEALTH_PROBE_JS) { raw ->
                if (!isAdded) return@evaluateJavascript
                val report = PreviewHealthReport.parseProbeResult(raw, currentErrorLines())
                updateErrorBanner(report)
            }
        }.onFailure {
            updateErrorBanner(PreviewHealthReport(consoleErrors = errs))
        }
    }

    private fun updateErrorBanner(report: PreviewHealthReport?) {
        lastHealthReport = report
        val showBanner = report != null && report.hasIssues
        errorBanner?.visibility = if (showBanner) View.VISIBLE else View.GONE
        if (showBanner && report != null) {
            tvErrorSummary?.text = report.shortBannerText()
            btnPreviewFixTop?.visibility = View.VISIBLE
        }
    }

    private fun triggerFixWithAssistant() {
        val listener = onFixWithAssistantListener ?: return
        val web = webView
        val screenshot = capturePreviewScreenshotDataUrl(web)
        if (web != null && web.visibility == View.VISIBLE && web.width > 0 && web.height > 0) {
            runCatching {
                web.evaluateJavascript(PreviewHealthReport.DOM_HEALTH_PROBE_JS) { raw ->
                    val report = PreviewHealthReport.parseProbeResult(raw, currentErrorLines())
                    listener(report.buildFixPrompt(hasScreenshot = screenshot != null), screenshot)
                }
            }.onFailure {
                val report = lastHealthReport ?: PreviewHealthReport(consoleErrors = currentErrorLines())
                listener(report.buildFixPrompt(hasScreenshot = screenshot != null), screenshot)
            }
        } else {
            val report = lastHealthReport ?: PreviewHealthReport(consoleErrors = currentErrorLines())
            listener(report.buildFixPrompt(hasScreenshot = screenshot != null), screenshot)
        }
    }

    private fun capturePreviewScreenshotDataUrl(web: WebView?): String? {
        if (web == null || web.visibility != View.VISIBLE) return null
        val w = web.width
        val h = web.height
        if (w <= 0 || h <= 0) return null
        return runCatching {
            val maxEdge = 960f
            val scale = minOf(1f, maxEdge / maxOf(w, h).toFloat())
            val outW = (w * scale).toInt().coerceAtLeast(1)
            val outH = (h * scale).toInt().coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.scale(scale, scale)
                web.draw(canvas)
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 75, out)
                var bytes = out.toByteArray()
                if (bytes.size > 220_000) {
                    out.reset()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 55, out)
                    bytes = out.toByteArray()
                }
                "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
            } finally {
                bitmap.recycle()
            }
        }.getOrNull()
    }

    /** Current fixable errors: console errors for this project
     * plus any load-level failure, de-duplicated. */
    private fun currentFixErrors(): List<String> =
        (PreviewConsoleLog.errorLines(projectKey()) +
            listOfNotNull(loadErrorText)).distinct()

    private fun fixSignature(errors: List<String>): String =
        errors.joinToString("\n")

    /**
     * 1-tap Fix bar visibility: shown only while this project has
     * errors the user has not dismissed. Called from every error
     * source (console, page finish, load failures) and every load
     * (a fresh load clears the log, so a fixed site hides it).
     */
    private fun refreshFixBar() {
        val bar = errorBar ?: return
        val errors = currentFixErrors()
        val ctx = context
        if (ctx != null) {
            val consoleColor = if (errors.isNotEmpty()) {
                ContextCompat.getColor(ctx, R.color.quick_privacy_icon)
            } else {
                ContextCompat.getColor(ctx, R.color.text_secondary)
            }
            btnPreviewConsole?.setColorFilter(consoleColor)
            btnPreviewConsole?.contentDescription = if (errors.isNotEmpty()) {
                "Open preview console log (${errors.size} errors)"
            } else {
                getString(R.string.preview_console_cd)
            }
        }
        val show = errors.isNotEmpty() &&
            fixSignature(errors) != dismissedFixSignature
        bar.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            tvPreviewError?.text =
                "Preview error: " + errors.last()
            tvPreviewError?.contentDescription = tvPreviewError?.text
        }
    }

    /**
     * Dark monospace Console Log sheet backed by PreviewConsoleLog.
     * Supports Copy, Clear, and one-tap Fix with Assistant.
     */
    private fun showConsoleLogDialog() {
        val ctx = context ?: return
        val act = activity ?: return
        fun dp(value: Int): Int =
            (value * ctx.resources.displayMetrics.density).toInt()
        fun color(resId: Int): Int = ContextCompat.getColor(ctx, resId)

        val key = projectKey()
        val entries = PreviewConsoleLog.recent(100)
            .filter { key == null || it.projectKey == key }
        val errorCount = entries.count { it.level == "error" }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(14))
        }
        lateinit var dialog: AlertDialog

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(ctx).apply {
                text = "Console Log"
                textSize = 19f
                setTextColor(color(R.color.text_primary))
                setTypeface(typeface, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(
            TextView(ctx).apply {
                text = if (errorCount > 0) "$errorCount errors" else "${entries.size} lines"
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(
                    color(if (errorCount > 0) R.color.quick_privacy_icon else R.color.badge_unlimited_text),
                )
                background = ContextCompat.getDrawable(
                    ctx,
                    if (errorCount > 0) R.drawable.bg_icon_box_privacy else R.drawable.bg_badge_unlimited,
                )
                setPadding(dp(10), dp(3), dp(10), dp(3))
            },
        )
        root.addView(header)

        val logBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        if (entries.isEmpty()) {
            logBox.addView(
                TextView(ctx).apply {
                    text = "No console messages yet. Reload the preview to capture logs."
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    setTextColor(color(R.color.text_secondary))
                },
            )
        } else {
            for (entry in entries) {
                val lineColor = when (entry.level) {
                    "error" -> color(R.color.quick_privacy_icon)
                    "warn" -> color(R.color.quick_prompts_icon)
                    else -> color(R.color.text_primary)
                }
                logBox.addView(
                    TextView(ctx).apply {
                        text = entry.format()
                        textSize = 11.5f
                        typeface = Typeface.MONOSPACE
                        setTextColor(lineColor)
                        setTextIsSelectable(true)
                        setPadding(0, dp(3), 0, dp(3))
                    },
                )
            }
        }

        val scrollWrap = ScrollView(ctx).apply {
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_card_inner)
            addView(logBox)
        }
        root.addView(
            scrollWrap,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(260),
            ).apply { topMargin = dp(12) },
        )

        val actionsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun actionPill(label: String, primary: Boolean, onClick: () -> Unit): TextView =
            TextView(ctx).apply {
                text = label
                textSize = 13f
                setTextColor(
                    color(if (primary) R.color.pill_primary_text else R.color.pill_secondary_text),
                )
                setTypeface(typeface, Typeface.BOLD)
                background = ContextCompat.getDrawable(
                    ctx,
                    if (primary) R.drawable.bg_pill_primary else R.drawable.bg_pill_secondary,
                )
                gravity = Gravity.CENTER
                minHeight = dp(48)
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }

        actionsRow.addView(
            actionPill("Copy", primary = false) {
                val text = entries.joinToString("\n") { it.format() }
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Preview console log", text))
                toast(if (text.isBlank()) "Nothing to copy." else "Console log copied.")
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            },
        )
        actionsRow.addView(
            actionPill("Clear", primary = false) {
                PreviewConsoleLog.beginLoad(key)
                if (key == null) PreviewConsoleLog.clear()
                refreshFixBar()
                dialog.dismiss()
                toast("Console cleared.")
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
                marginEnd = if (errorCount > 0) dp(4) else 0
            },
        )
        if (errorCount > 0) {
            actionsRow.addView(
                actionPill("Fix", primary = true) {
                    dialog.dismiss()
                    requestFix()
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4)
                },
            )
        }
        root.addView(
            actionsRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) },
        )

        root.addView(
            actionPill(getString(R.string.close), primary = false) { dialog.dismiss() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )

        dialog = AlertDialog.Builder(act).setView(root).create()
        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_surface)
        dialog.show()
    }

    /** Fix tap: build the untrusted-wrapped prompt from the
     * CURRENT errors and hand it to the host as a chat turn. */
    private fun requestFix() {
        val prompt = PreviewFixPrompt.build(currentFixErrors())
        if (prompt == null) {
            refreshFixBar()
            return
        }
        val host = onFixRequested
        if (host == null) {
            toast("Open the chat tab and ask the agent to fix " +
                "the preview error.")
            return
        }
        host(prompt)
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
        private const val SW_CLEAR_PATH = "/__wb_sw_clear"
        private const val SW_CLEAR_MAX_POLLS = 25 // ~5s
        private const val PREVIEW_LOG_TAG = "WbPreview"
        private const val MAX_HOOK_HTML_BYTES = 512L * 1024L
        // Read back the injected capture hook's buffer
        // (window.__wbConsole) as a JSON string array.
        private const val CONSOLE_READBACK_JS =
            "(function(){try{return JSON.stringify(" +
                "window.__wbConsole||[])}catch(e){return '[]'}})()"
        // Forward plain-page errors to the preview log via
        // console.error (captured in onConsoleMessage) AND show
        // them in a dismissible in-page banner: a static site
        // that throws must not sit silently broken/blank.
        // Idempotent across onPageFinished calls in one document.
        // Page-writable, so messages are textContent only.
        private const val ERROR_HOOK_JS =
            "(function(){if(window.__wbErrHook)return;" +
                "window.__wbErrHook=true;" +
                "function banner(m){try{" +
                "var el=document.getElementById('__wb_err_banner');" +
                "if(!el){el=document.createElement('div');" +
                "el.id='__wb_err_banner';" +
                "el.setAttribute('style','position:fixed;left:0;" +
                "right:0;top:0;z-index:2147483647;background:#7f1d1d;" +
                "color:#fff;font:13px/1.45 system-ui,sans-serif;" +
                "padding:10px 36px 10px 12px;white-space:pre-wrap;" +
                "word-break:break-word;max-height:40vh;overflow:auto');" +
                "var t=document.createElement('div');" +
                "t.id='__wb_err_text';el.appendChild(t);" +
                "var b=document.createElement('button');" +
                "b.textContent='\u00d7';" +
                "b.setAttribute('style','position:absolute;top:2px;" +
                "right:6px;background:none;border:none;color:#fff;" +
                "font-size:20px;line-height:1;padding:6px;cursor:pointer');" +
                "b.onclick=function(){el.remove();};" +
                "el.appendChild(b);" +
                "(document.body||document.documentElement)" +
                ".appendChild(el);}" +
                "var tx=document.getElementById('__wb_err_text');" +
                "if(tx&&tx.textContent.indexOf(m)<0)" +
                "tx.textContent=(tx.textContent?tx.textContent+'\\n':'')" +
                "+String(m).slice(0,600);}catch(e){}}" +
                "window.__wbShowPreviewError=banner;" +
                "function rep(m){try{console.error('__WB_PREVIEW__ '+" +
                "JSON.stringify({level:'error',message:m}));}catch(e){}" +
                "banner('Preview error: '+m);}" +
                "var origError=console.error.bind(console);" +
                "console.error=function(){origError.apply(null,arguments);" +
                "try{var t=[].map.call(arguments,function(a){" +
                "return typeof a==='string'?a:" +
                "String(a&&a.message?a.message:a);}).join(' ');" +
                "if(t.indexOf('__WB_PREVIEW__')!==0)" +
                "banner('Preview error: '+t);}catch(e){}};" +
                "window.addEventListener('error',function(e){" +
                "var tg=e.target;" +
                "if(tg&&tg!==window&&tg.tagName){" +
                "var u=tg.src||tg.href||'';" +
                "if(u&&(tg.tagName==='SCRIPT'||tg.tagName==='LINK'))" +
                "rep('resource failed to load: '+u);return;}" +
                "rep('window.onerror: '+(e.message||e.type)+" +
                "(e.filename?' ('+e.filename+':'+e.lineno+')':''));" +
                "},true);" +
                "window.addEventListener('unhandledrejection'," +
                "function(e){var r=e.reason;" +
                "rep('unhandledrejection: '+" +
                "(r&&r.message?r.message:String(r)));});})()"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private const val DOM_HEALTH_DELAY_MS = 700L

        fun newInstance(projectDir: String? = null): PreviewFragment =
            PreviewFragment().apply {
                arguments = Bundle().apply { putString(ARG_PROJECT_DIR, projectDir) }
            }
    }
}

/**
 * Collects the project's text files for files.json.
 *
 * Bounds and fences, all enforced here rather than trusted from
 * an earlier pass:
 *  - the walk has a GLOBAL node cap: every directory entry
 *    examined counts, directories included, and hitting the cap
 *    stops the whole walk (the old candidate-only cap let a tree
 *    of endless directories / non-text files be walked forever,
 *    and `listFiles()` materialised each directory unbounded —
 *    this iterates a DirectoryStream lazily instead);
 *  - each file is REVALIDATED at read time: its canonical path
 *    must still be exactly the collected relative path, inside
 *    the project, and not protected. A file swapped for a
 *    symlink to `.env` or outside the project between the walk
 *    and the read is refused, and the open itself is NOFOLLOW on
 *    the canonical target;
 *  - every read is bounded, the entry included: the entry may
 *    use the whole total budget but never more, and an overlong
 *    entry is included as a truncated prefix (flagged
 *    truncated) instead of being read unbounded into memory or
 *    dropped entirely. Other files over the per-file cap are
 *    skipped, as before — judged on the bytes actually read, so
 *    a file growing after the walk cannot blow the cap either.
 *
 * Entry, index.html and src/ code are read FIRST so the caps can
 * never truncate the entry out of a large project.
 */
internal object PreviewFilesJsonCollector {

    /** Bound on the walk itself, before the tighter read caps. */
    const val MAX_WALK_NODES = 4_000

    data class Collected(
        val files: Map<String, String>,
        val truncated: Boolean,
    )

    fun collect(
        projectRoot: File,
        entry: String,
        maxWalkNodes: Int = MAX_WALK_NODES,
    ): Collected {
        val root = projectRoot.canonicalFile
        val rootPath = root.path
        var truncated = false
        var visited = 0
        val candidates = mutableListOf<String>()
        val seen = HashSet<String>()
        // Seed the entry / index.html / package.json by direct
        // probe BEFORE the walk: the walk's global node cap can
        // be exhausted by unrelated directories before it ever
        // reaches src/, which used to exclude the entry itself
        // from files.json (priority sorting only ordered the
        // candidates the capped walk happened to find). The
        // probe applies the same fences as the walk/read:
        // preview-text, not protected, and canonical path
        // exactly the relative path (no symlink escape).
        for (rel in listOf(entry, "index.html", "package.json")
            .distinct()
        ) {
            if (!PreviewReactPolicy.isPreviewTextPath(rel) ||
                PreviewFilePolicy.isProtectedRelativePath(rel)
            ) {
                continue
            }
            val file = File(root, rel)
            if (!file.isFile ||
                relativeInside(rootPath, file) != rel
            ) {
                continue
            }
            if (seen.add(rel)) candidates.add(rel)
        }
        val stack = ArrayDeque<Pair<File, Int>>()
        stack.addLast(root to 0)
        walk@ while (stack.isNotEmpty()) {
            val (dir, depth) = stack.removeLast()
            // Revalidate the directory itself before descending:
            // it may have been swapped since it was queued.
            val dirRel = relativeInside(rootPath, dir)
            if (dirRel == null && dir != root) continue
            if (dirRel != null &&
                PreviewFilePolicy.isProtectedRelativePath(dirRel)
            ) {
                continue
            }
            val children = ArrayList<File>()
            try {
                Files.newDirectoryStream(dir.toPath()).use { stream ->
                    for (path in stream) {
                        if (++visited > maxWalkNodes) {
                            truncated = true
                            break
                        }
                        children.add(path.toFile())
                    }
                }
            } catch (_: Exception) {
                continue
            }
            children.sortBy { it.name }
            for (child in children) {
                val rel = relativeInside(rootPath, child)
                    ?: continue
                if (child.isDirectory) {
                    if (depth < PreviewReactPolicy.MAX_DEPTH &&
                        !PreviewFilePolicy.isProtectedRelativePath(rel) &&
                        child.name != "node_modules" &&
                        rel != PreviewReactPolicy.RESERVED_PREFIX
                            .trimEnd('/')
                    ) {
                        stack.addLast(child to depth + 1)
                    }
                    continue
                }
                if (!child.isFile ||
                    !PreviewReactPolicy.isPreviewTextPath(rel)
                ) {
                    continue
                }
                if (seen.add(rel)) candidates.add(rel)
            }
            if (truncated) break@walk
        }
        fun priority(rel: String): Int = when {
            rel == entry -> 0
            rel == "index.html" -> 1
            rel == "package.json" -> 2
            rel.startsWith("src/") -> 3
            rel.substringAfterLast('.', "").lowercase() in
                setOf("tsx", "jsx", "ts", "js", "mjs", "css",
                    "scss", "sass", "less") -> 4
            else -> 5
        }
        candidates.sortWith(
            compareBy({ priority(it) }, { it }),
        )
        val files = linkedMapOf<String, String>()
        var totalChars = 0
        for (rel in candidates) {
            if (files.size >= PreviewReactPolicy.MAX_FILES) {
                truncated = true
                break
            }
            val isEntry = rel == entry
            val capBytes = if (isEntry) {
                PreviewReactPolicy.MAX_TOTAL_CHARS
            } else {
                PreviewReactPolicy.MAX_FILE_CHARS
            }
            // Cheap size hint only (the bounded read is the
            // authority): avoids reading 512 KB of every oversize
            // candidate just to skip it.
            if (!isEntry && File(root, rel).length() > capBytes) {
                truncated = true
                continue
            }
            val read = readRevalidated(root, rootPath, rel, capBytes)
                ?: continue
            if (read.overCap && !isEntry) {
                truncated = true
                continue
            }
            val text = if (read.overCap) {
                truncated = true
                read.text.take(PreviewReactPolicy.MAX_TOTAL_CHARS)
            } else {
                read.text
            }
            if (totalChars + text.length >
                PreviewReactPolicy.MAX_TOTAL_CHARS
            ) {
                truncated = true
                continue
            }
            totalChars += text.length
            files[rel] = text
        }
        return Collected(files, truncated)
    }

    /** Canonical relative path of [file] inside [rootPath], or null. */
    private fun relativeInside(rootPath: String, file: File): String? {
        val path = try {
            file.canonicalPath
        } catch (_: Exception) {
            return null
        }
        if (!path.startsWith(rootPath + File.separator)) return null
        return path.removePrefix(rootPath + File.separator)
            .replace(File.separatorChar, '/')
    }

    private class BoundedRead(val text: String, val overCap: Boolean)

    /**
     * Read [rel] under [root] with at-read revalidation and a
     * hard byte cap. Null = refused/unreadable (swapped symlink,
     * protected, escaped, vanished). [BoundedRead.overCap] means
     * the file is longer than [capBytes]; text holds the first
     * [capBytes] bytes decoded (UTF-8, replacement on a cut
     * sequence).
     */
    private fun readRevalidated(
        root: File,
        rootPath: String,
        rel: String,
        capBytes: Int,
    ): BoundedRead? {
        if (PreviewFilePolicy.isProtectedRelativePath(rel) ||
            !PreviewReactPolicy.isPreviewTextPath(rel)
        ) {
            return null
        }
        val target = File(root, rel)
        // The canonical path must still be exactly this rel: a
        // symlink (final or intermediate) pointing at .env,
        // another file, or outside the project changes it.
        if (relativeInside(rootPath, target) != rel) return null
        return try {
            Files.newInputStream(
                target.toPath(), LinkOption.NOFOLLOW_LINKS,
            ).use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                var overCap = false
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    val room = capBytes - out.size()
                    if (read > room) {
                        if (room > 0) out.write(buffer, 0, room)
                        overCap = true
                        break
                    }
                    out.write(buffer, 0, read)
                }
                BoundedRead(
                    out.toByteArray().toString(Charsets.UTF_8),
                    overCap,
                )
            }
        } catch (_: Exception) {
            null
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
            // sites never get workers in either mode (ONLINE_CSP too).
            "object-src 'self' data: blob:; worker-src 'none'"

    /**
     * CSP served while internet is ON. WebSocket never reaches
     * shouldInterceptRequest, so without this generated JS could
     * open cleartext ws://127.0.0.1:<any port> (or any LAN host)
     * despite the https gate: connect-src allows only 'self',
     * https: and wss: — never ws:. https:/wss: to private hosts
     * is still refused for fetch/XHR/EventSource/frames by the
     * intercept gate below; wss: additionally needs a publicly
     * trusted certificate for that host.
     */
    const val ONLINE_CSP: String =
        // worker-src 'none' in both modes: a service worker
        // registered while online would survive the internet-OFF
        // toggle if its clear failed, then serve CSP-less cached
        // pages with WebSocket egress. Preview sites never need
        // a service worker (dedicated workers are collateral).
        "connect-src 'self' https: wss:; worker-src 'none'"

    /** CSP for served preview documents in either internet mode. */
    fun cspFor(internetAllowed: Boolean): String =
        if (internetAllowed) ONLINE_CSP else OFFLINE_CSP

    /**
     * Normalised external https host, or null when the browser's
     * private/nonstandard-port gate refuses it outright: missing
     * or percent-encoded host (Chromium decodes %31%32%37.0.0.1
     * to 127.0.0.1), private/local/single-label host, or any
     * explicit port other than 443.
     */
    private fun gatedExternalHttpsHost(
        host: String?,
        explicitPort: Int,
    ): String? {
        val h = host?.lowercase()
            ?.takeIf { it.isNotEmpty() && '%' !in it }
            ?: return null
        if (BrowserController.needsPrivateAllowanceParts(
                "https", h, explicitPort,
            )
        ) {
            return null
        }
        return h
    }

    /**
     * Authoritative internet-ON gate for a non-preview https
     * request (subresource, fetch, form POST, subframe document,
     * redirect hop — all reach shouldInterceptRequest). A public
     * literal IP needs no DNS; a name must resolve all-global
     * ([dnsVerdict] true) — non-global, mixed, or resolver
     * failure (null) all fail closed, mirroring BrowserController.
     */
    fun externalHttpsAllowed(
        host: String?,
        explicitPort: Int,
        dnsVerdict: (String) -> Boolean?,
    ): Boolean {
        val h = gatedExternalHttpsHost(host, explicitPort)
            ?: return false
        if (BrowserController.isLiteralIpHost(h)) return true
        return dnsVerdict(h) == true
    }

    /**
     * Synchronous subframe-navigation gate for
     * shouldOverrideUrlLoading (UI thread — DNS must never block
     * it): private/nonstandard-port hosts are refused at once, as
     * is a host already cached as resolving non-global. An
     * unknown host may start navigating only because
     * [externalHttpsAllowed] re-checks it authoritatively in
     * shouldInterceptRequest before any bytes load.
     */
    fun externalHttpsNavigationAllowed(
        host: String?,
        explicitPort: Int,
        cachedDnsVerdict: (String) -> Boolean?,
    ): Boolean {
        val h = gatedExternalHttpsHost(host, explicitPort)
            ?: return false
        if (BrowserController.isLiteralIpHost(h)) return true
        return cachedDnsVerdict(h) != false
    }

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
    // Pass-5 L3: secret/token/credentials only protect data-shaped
    // files; secret.html / token.js are ordinary site assets a
    // generated site may legitimately ship and fetch.
    private val SECRET_DATA_EXTENSIONS = setOf(
        "", "json", "yaml", "yml", "toml", "ini", "properties",
        "txt", "env", "xml", "csv",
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
        val ext = name.substringAfterLast('.', "")
        if (name.startsWith("service-account") &&
            ext in SECRET_DATA_EXTENSIONS
        ) {
            return true
        }
        if (name.substringBefore('.') in SECRET_BASE_NAMES &&
            ext in SECRET_DATA_EXTENSIONS
        ) {
            return true
        }
        if ("private" in name && "key" in name &&
            ext in SECRET_DATA_EXTENSIONS + KEY_EXTENSIONS
        ) {
            return true
        }
        return ext in KEY_EXTENSIONS
    }

    /**
     * Host-authored SW-clear document (pass-5 M2). Loaded via
     * loadDataWithBaseURL on the project origin, so no project JS
     * runs in it and its result cannot be forged by the page.
     * Reports "none"/"cleared" only after re-querying and finding
     * zero registrations and zero caches; anything else is
     * "failed". No external resources, no project content.
     */
    const val SW_CLEAR_HTML: String =
        "<!DOCTYPE html><html><head><meta charset=\"utf-8\"></head>" +
            "<body><script>" +
            "window.__wbSwResult='pending';" +
            "(async function(){" +
            "try{" +
            "var found=0;" +
            "if('serviceWorker' in navigator){" +
            "var rs=await navigator.serviceWorker.getRegistrations();" +
            "found+=rs.length;" +
            "await Promise.all(rs.map(function(r){return r.unregister();}));" +
            "}" +
            "if(window.caches){" +
            "var ks=await caches.keys();" +
            "found+=ks.length;" +
            "await Promise.all(ks.map(function(k){return caches.delete(k);}));" +
            "}" +
            "var leftRegs=('serviceWorker' in navigator)" +
            "?(await navigator.serviceWorker.getRegistrations()).length:0;" +
            "var leftCaches=window.caches?(await caches.keys()).length:0;" +
            "window.__wbSwResult=(leftRegs===0&&leftCaches===0)" +
            "?(found>0?'cleared':'none'):'failed';" +
            "}catch(e){window.__wbSwResult='failed';}" +
            "})();" +
            "</script></body></html>"

    /**
     * True only for a confirmed clear result from [SW_CLEAR_HTML]
     * (evaluateJavascript returns JSON-quoted strings). "pending",
     * "failed", null and anything unexpected are NOT confirmation
     * (pass-5 M2). Pure; unit-tested.
     */
    fun swClearConfirmed(evaluateResult: String?): Boolean =
        evaluateResult == "\"none\"" || evaluateResult == "\"cleared\""

    enum class InternetPrefAction { KEEP, REMOVE, CONVERT_TO_TIMESTAMP }

    /** Retention for a per-project internet opt-in (pass-5 L2). */
    const val INTERNET_PREF_RETENTION_MS: Long =
        180L * 24L * 60L * 60L * 1000L

    /**
     * What to do with one stored internet opt-in entry (pass-5
     * L2): fresh timestamps keep; legacy `true` converts to a
     * timestamp so it ages out; legacy `false`, foreign types,
     * expired and implausibly future-dated entries are removed.
     * Pure; unit-tested.
     */
    fun internetPrefAction(value: Any?, nowMs: Long): InternetPrefAction =
        when (value) {
            is Long ->
                if (value in (nowMs - INTERNET_PREF_RETENTION_MS)..nowMs) {
                    InternetPrefAction.KEEP
                } else {
                    InternetPrefAction.REMOVE
                }
            true -> InternetPrefAction.CONVERT_TO_TIMESTAMP
            else -> InternetPrefAction.REMOVE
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
