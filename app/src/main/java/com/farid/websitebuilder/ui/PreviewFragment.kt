package com.farid.websitebuilder.ui

import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.farid.websitebuilder.R
import java.io.ByteArrayInputStream
import java.io.File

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

        configureWebView(web)
        defaultUserAgent = web.settings.userAgentString

        btnPhone?.setOnClickListener { setDesktopMode(false) }
        btnDesktop?.setOnClickListener { setDesktopMode(true) }
        view.findViewById<Button>(R.id.btnReload).setOnClickListener { loadPreview() }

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
        emptyView = null
        btnPhone = null
        btnDesktop = null
        super.onDestroyView()
    }

    /** Reloads index.html from disk; call after the agent rewrites files. */
    fun refresh() {
        if (context == null) return // detached: keep state for re-attach
        projectDir = resolveProjectDir(effectiveProjectArg())
        indexFile = projectDir?.let { findIndex(it) }
        loadPreview()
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
                                !isInside(root, target) -> {
                                toast("প্রজেক্টের বাইরের ফাইল খোলা যাবে না।")
                                true
                            }
                            target.isDirectory -> {
                                val index = findIndex(target.canonicalFile)
                                if (index != null && isInside(root, index)) {
                                    view?.loadUrl(Uri.fromFile(index).toString())
                                } else {
                                    toast("এই ফোল্ডারে index.html নেই।")
                                }
                                true
                            }
                            else -> false
                        }
                    }
                    "https" -> {
                        // Embedded https iframes (maps/video) stay in the
                        // preview; only a user-tapped main-frame link
                        // opens the system browser. A script-driven
                        // redirect (no gesture) must not hijack the user
                        // out of the app.
                        if (!mainFrame) {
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
                    "https", "data", "blob", "about" -> null
                    "file" -> {
                        val target = fileUrlTarget(url)
                        val root = projectDir
                        if (target != null && root != null &&
                            isInside(root, target)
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
            !isInside(root, index)
        ) {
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
        web.loadUrl(Uri.fromFile(index).toString())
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
        private const val DESKTOP_WIDTH_CSS_PX = 1280f
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        fun newInstance(projectDir: String? = null): PreviewFragment =
            PreviewFragment().apply {
                arguments = Bundle().apply { putString(ARG_PROJECT_DIR, projectDir) }
            }
    }
}
