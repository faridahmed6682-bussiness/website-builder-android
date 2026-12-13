package com.farid.websitebuilder.ui

import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.farid.websitebuilder.R
import java.io.File

/**
 * ওয়েবসাইট প্রিভিউ: স্যান্ডবক্সের প্রজেক্ট ফোল্ডার থেকে index.html WebView-তে লোড করে।
 *
 * Host usage:
 *   PreviewFragment.newInstance(projectDir.absolutePath)
 * [ARG_PROJECT_DIR] may be an absolute path inside the app sandbox
 * (filesDir / cacheDir / external files dir) or a bare project id / relative
 * path, which is resolved under filesDir/projects/. Anything resolving
 * outside the sandbox (e.g. via "../") is refused. With no argument the
 * default is filesDir/projects/current, else the first project folder under
 * filesDir/projects/ that contains an index.html.
 */
class PreviewFragment : Fragment() {

    private var webView: WebView? = null
    private var emptyView: TextView? = null
    private var btnPhone: Button? = null
    private var btnDesktop: Button? = null

    private var projectDir: File? = null
    private var indexFile: File? = null
    private var desktopMode = false
    private var defaultUserAgent: String? = null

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

        projectDir = resolveProjectDir(arguments?.getString(ARG_PROJECT_DIR))
        indexFile = projectDir?.let { findIndex(it) }

        configureWebView(web)
        defaultUserAgent = web.settings.userAgentString

        btnPhone?.setOnClickListener { setDesktopMode(false) }
        btnDesktop?.setOnClickListener { setDesktopMode(true) }
        view.findViewById<Button>(R.id.btnReload).setOnClickListener { loadPreview() }

        updateToggleUi()
        loadPreview()
    }

    override fun onDestroyView() {
        webView?.let { web ->
            (web.parent as? ViewGroup)?.removeView(web)
            web.stopLoading()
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
        projectDir = resolveProjectDir(arguments?.getString(ARG_PROJECT_DIR))
        indexFile = projectDir?.let { findIndex(it) }
        loadPreview()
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
            cacheMode = WebSettings.LOAD_NO_CACHE
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            textZoom = 100
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url ?: return true
                return when (url.scheme?.lowercase()) {
                    "file" -> {
                        // Only files inside this project may load; a link
                        // escaping the project folder is blocked.
                        val target = url.path?.let { File(it) }
                        val root = projectDir
                        if (target != null && root != null && isInside(root, target)) {
                            false
                        } else {
                            toast("প্রজেক্টের বাইরের ফাইল খোলা যাবে না।")
                            true
                        }
                    }
                    "http", "https" -> {
                        // External links open in the system browser, not here.
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, url))
                        } catch (_: Exception) {
                            toast("লিংকটি খোলা গেল না।")
                        }
                        true
                    }
                    "about", "data", "blob" -> false
                    else -> true
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) showEmpty(true)
            }
        }
    }

    private fun loadPreview() {
        val web = webView ?: return
        val index = indexFile
        if (index == null || !index.isFile) {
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

    private fun sandboxBases(): List<File> {
        val ctx = context ?: return emptyList()
        return listOfNotNull(
            ctx.filesDir,
            ctx.cacheDir,
            ctx.getExternalFilesDir(null),
            ctx.externalCacheDir
        ).map { it.canonicalFile }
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
        // Refuse anything outside the app sandbox (../ escapes, symlinks out).
        if (sandboxBases().none { isInside(it, canonical) }) return null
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
        if (exact.isFile) return exact
        return dir.listFiles()?.firstOrNull {
            it.isFile && it.name.equals("index.html", ignoreCase = true)
        }
    }

    companion object {
        const val ARG_PROJECT_DIR = "arg_project_dir"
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
