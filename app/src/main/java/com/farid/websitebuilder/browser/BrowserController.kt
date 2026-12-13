package com.farid.websitebuilder.browser

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Drives one in-app [WebView] tab for the agent (R4 design).
 *
 * Security contract:
 * - The model never supplies JavaScript. Every expression below is a fixed,
 *   app-bundled constant; the only variable parts are JSON-quoted arguments
 *   (a ref like "e12", or text to type). There is no evaluate verb.
 * - No addJavascriptInterface bridge is ever installed, so page scripts
 *   (including ads/iframes) get no callable native surface. Results come back
 *   through evaluateJavascript callbacks only.
 * - Agent navigation is gated: http(s) (+ about:blank) only; file:, content:,
 *   javascript:, data: and other schemes are refused; private/LAN targets need
 *   explicit user confirmation ([navigate] allowPrivateNetwork). Perception
 *   and actions ([snapshot], [readText], [screenshot], [click], [type]) gate
 *   the current page the same way with no private-network allowance, so a
 *   LAN/cleartext page the user opened themselves is never read or driven
 *   by the agent (same rule as agent reload/history moves).
 * - Budget: [MAX_ACTIONS] agent actions per [BUDGET_WINDOW_MS] (site parity:
 *   40 / 10 min). User gestures through the *User methods are not counted.
 * - Takeover: while [paused] is true, agent actions fail fast with
 *   [BrowserError.Paused] (the on-device equivalent of the site's typed 409).
 * - Refs from [snapshot] expire on navigation; a stale ref fails instead of
 *   clicking whatever now happens to carry that stamp.
 *
 * All WebView work happens on the main thread; suspend functions switch to it.
 */
class BrowserController(val webView: WebView) {

    sealed class BrowserError(message: String) : Exception(message) {
        class Paused : BrowserError("The user has taken over the browser; agent actions are paused.")
        class BudgetExhausted(val used: Int) :
            BrowserError("Browser action budget spent ($used/$MAX_ACTIONS). Stop and summarise; the user can re-prompt.")
        class NavigationBlocked(val url: String, reason: String) :
            BrowserError("Navigation blocked for $url: $reason")
        class StaleRef(val ref: String) :
            BrowserError("Ref $ref is stale (page changed since the snapshot). Take a new snapshot.")
        class ElementNotFound(val ref: String) :
            BrowserError("No element with ref $ref on the current page. Take a new snapshot.")
        class PageError(message: String) : BrowserError(message)
    }

    data class Snapshot(
        val url: String?,
        val title: String?,
        /** Compact element list, one `- role "name" [ref=eN]` line per element. */
        val elements: String,
        val generation: Int,
    )

    /** True while the user has taken over; agent actions are refused. */
    @Volatile var paused: Boolean = false
        private set

    var onUrlChanged: ((String?) -> Unit)? = null
    var onPageFinished: ((String?) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    @Volatile private var generation = 0
    @Volatile private var snapshotGeneration = -1
    @Volatile private var lastMainFrameError: String? = null
    private val loadWaiters = mutableListOf<(String?) -> Unit>()

    /** True only after the user themselves navigated to a LAN/local page. */
    @Volatile private var allowPrivateCurrent = false

    @Volatile private var destroyed = false

    private val budgetLock = Any()
    private var budgetUsed = 0
    private var budgetWindowStartMs = 0L

    val actionsUsed: Int get() = synchronized(budgetLock) { budgetUsed }
    val actionsRemaining: Int
        get() = synchronized(budgetLock) {
            val expired = budgetWindowStartMs == 0L ||
                System.currentTimeMillis() - budgetWindowStartMs > BUDGET_WINDOW_MS
            if (expired) MAX_ACTIONS else (MAX_ACTIONS - budgetUsed).coerceAtLeast(0)
        }
    val currentUrl: String? get() = webView.url
    val currentTitle: String? get() = webView.title
    val canGoBack: Boolean get() = webView.canGoBack()
    val canGoForward: Boolean get() = webView.canGoForward()

    init {
        configureWebView()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
            useWideViewPort = true
            loadWithOverviewMode = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
        }
        CookieManager.getInstance().setAcceptCookie(true)
        // Third-party cookies off: first-party sign-in still works, but
        // embedded trackers/iframes get no cookie jar (audit A5).
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                // Let http(s)/about load in place. Anything else (tel:, intent:,
                // app deep links, file:, javascript:, data:) is refused here so
                // an agent action can never silently launch another app; the UI
                // layer may offer the user a confirmation for user taps.
                if (scheme !in ALLOWED_SCHEMES) return true
                if (scheme == "about") return request.url.toString() != "about:blank"
                if (request.isForMainFrame) {
                    // Redirects and in-page links must obey the same gate as
                    // agent navigation: a public page must not bounce the
                    // (signed-in) browser onto the LAN or down to cleartext.
                    // Only a page the user themselves opened on the LAN may
                    // keep navigating there (audit A5).
                    val host = request.url.host?.lowercase()
                    if (host == null || '%' in host) return true
                    val needsPrivate = scheme == "http" || isPrivateHost(host)
                    if (needsPrivate && !allowPrivateCurrent) {
                        val msg = "Blocked navigation to a private/local or cleartext address: $host"
                        lastMainFrameError = msg
                        onError?.invoke(msg)
                        return true
                    }
                    // Landing on a public https page ends any LAN allowance:
                    // it must not stay sticky for whatever that page does next.
                    if (!needsPrivate) allowPrivateCurrent = false
                }
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                // shouldOverrideUrlLoading is not called for POST form
                // submissions, server redirects, or subresources, so the
                // private/cleartext gate is enforced again here for every
                // request the page makes. Returning null lets it proceed.
                val scheme = request.url.scheme?.lowercase()
                if (scheme == "data" || scheme == "blob" || scheme == "about") return null
                if (scheme != "http" && scheme != "https") return blockedResponse()
                val host = request.url.host?.lowercase()
                if (host == null || '%' in host) return blockedResponse()
                val needsPrivate = scheme == "http" || isPrivateHost(host)
                if (!needsPrivate) return null
                if (allowPrivateCurrent) return null
                if (request.isForMainFrame) {
                    val msg = "Blocked navigation to a private/local or cleartext address: $host"
                    lastMainFrameError = msg
                    view.post { onError?.invoke(msg) }
                }
                return blockedResponse()
            }

            private fun blockedResponse(): WebResourceResponse =
                WebResourceResponse(
                    "text/plain",
                    "utf-8",
                    403,
                    "Blocked",
                    emptyMap(),
                    ByteArrayInputStream(ByteArray(0)),
                )

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                generation++
                val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() }
                val host = uri?.host?.lowercase()
                val scheme = uri?.scheme?.lowercase()
                // Keep a just-recorded block error when the blocked (403)
                // response itself starts loading; clearing it here would
                // report the blocked LAN/cleartext URL as a success.
                val blockedStart = host != null && !allowPrivateCurrent &&
                    (scheme == "http" || isPrivateHost(host))
                if (!blockedStart) lastMainFrameError = null
                // A redirect chain that lands on public https must not keep
                // a LAN allowance for its next hop.
                if (scheme == "https" && host != null && !isPrivateHost(host)) {
                    allowPrivateCurrent = false
                }
                onUrlChanged?.invoke(url)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                onUrlChanged?.invoke(url)
                onPageFinished?.invoke(url)
                resumeWaiters(url)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (request.isForMainFrame) {
                    val msg = "Page failed to load (${error.errorCode}): ${error.description}"
                    lastMainFrameError = msg
                    onError?.invoke(msg)
                    resumeWaiters(request.url.toString())
                }
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // Never proceed() silently past a certificate problem.
                handler.cancel()
                val msg = "SSL certificate error (${error.primaryError}) for ${error.url}; page not loaded."
                lastMainFrameError = msg
                onError?.invoke(msg)
                resumeWaiters(error.url)
            }
        }
    }

    private fun resumeWaiters(url: String?) {
        // Waiters are added on the main thread, removed by cancellation on
        // the caller's thread, and resumed from WebView callbacks.
        val waiters = synchronized(loadWaiters) {
            val copy = loadWaiters.toList()
            loadWaiters.clear()
            copy
        }
        waiters.forEach { it(url) }
    }

    private fun addWaiter(waiter: (String?) -> Unit) {
        synchronized(loadWaiters) { loadWaiters.add(waiter) }
    }

    private fun removeWaiter(waiter: (String?) -> Unit) {
        synchronized(loadWaiters) { loadWaiters.remove(waiter) }
    }

    // ------------------------------------------------------------------ budget / pause

    fun setPaused(value: Boolean) {
        paused = value
    }

    fun resetBudget() {
        synchronized(budgetLock) {
            budgetUsed = 0
            budgetWindowStartMs = System.currentTimeMillis()
        }
    }

    /** Returns a failure to propagate, or null after charging one action. */
    private fun chargeAction(): BrowserError? {
        if (destroyed) return BrowserError.PageError("Browser tab is closed.")
        if (paused) return BrowserError.Paused()
        synchronized(budgetLock) {
            val now = System.currentTimeMillis()
            if (budgetWindowStartMs == 0L || now - budgetWindowStartMs > BUDGET_WINDOW_MS) {
                budgetWindowStartMs = now
                budgetUsed = 0
            }
            if (budgetUsed >= MAX_ACTIONS) return BrowserError.BudgetExhausted(budgetUsed)
            budgetUsed++
        }
        return null
    }

    // ------------------------------------------------------------------ navigation

    /**
     * Agent navigation. Bare hosts are normalised (`facebook.com` -> https),
     * plain words become a web search. Waits for the page to finish loading
     * (bounded by [LOAD_TIMEOUT_MS]); a timeout is reported, not hidden.
     */
    suspend fun navigate(rawUrl: String, allowPrivateNetwork: Boolean = false): Result<String?> {
        chargeAction()?.let { return Result.failure(it) }
        val url = normalizeUrl(rawUrl)
            ?: return Result.failure(BrowserError.NavigationBlocked(rawUrl, "empty or unusable address"))
        gate(url, allowPrivateNetwork)?.let { return Result.failure(it) }
        allowPrivateCurrent = allowPrivateNetwork && needsPrivateAllowance(url)
        return loadAndWait(url)
    }

    /** User-typed navigation from the address bar: no budget, LAN allowed. */
    suspend fun navigateUser(rawUrl: String): Result<String?> {
        val url = normalizeUrl(rawUrl)
            ?: return Result.failure(BrowserError.NavigationBlocked(rawUrl, "empty or unusable address"))
        if (destroyed) return Result.failure(BrowserError.PageError("Browser tab is closed."))
        gate(url, allowPrivateNetwork = true)?.let { return Result.failure(it) }
        // Only a user-opened LAN/cleartext page carries the allowance;
        // typing a public address must not unlock the LAN for that page.
        allowPrivateCurrent = needsPrivateAllowance(url)
        return loadAndWait(url)
    }

    private suspend fun loadAndWait(url: String): Result<String?> = withContext(Dispatchers.Main) {
        if (destroyed) {
            return@withContext Result.failure(BrowserError.PageError("Browser tab is closed."))
        }
        lastMainFrameError = null
        // Same-document fragment navigation fires no onPageFinished;
        // waiting for one would burn the full load timeout.
        val current = webView.url
        if (current != null && '#' in url &&
            current.substringBefore('#') == url.substringBefore('#')
        ) {
            webView.loadUrl(url)
            return@withContext Result.success(webView.url ?: url)
        }
        val finished = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
            suspendCancellableCoroutine<String?> { cont ->
                val waiter: (String?) -> Unit = { if (cont.isActive) cont.resume(it) }
                addWaiter(waiter)
                cont.invokeOnCancellation { removeWaiter(waiter) }
                webView.loadUrl(url)
            }
        }
        val error = lastMainFrameError
        when {
            error != null -> Result.failure(BrowserError.PageError(error))
            finished == null ->
                Result.failure(BrowserError.PageError("Timed out loading $url (page may still be loading)."))
            else -> Result.success(webView.url ?: finished)
        }
    }

    suspend fun back(): Result<String?> {
        chargeAction()?.let { return Result.failure(it) }
        return historyMove(back = true)
    }

    suspend fun forward(): Result<String?> {
        chargeAction()?.let { return Result.failure(it) }
        return historyMove(back = false)
    }

    suspend fun reload(): Result<String?> {
        chargeAction()?.let { return Result.failure(it) }
        return withContext(Dispatchers.Main) {
            val url = webView.url
            when {
                url == null -> Result.failure(BrowserError.PageError("Nothing to reload yet."))
                // Reload is agent navigation too: it must not re-request a
                // LAN/cleartext page the user happened to leave open.
                else -> gate(url, allowPrivateNetwork = false)
                    ?.let { Result.failure(it) } ?: loadAndWait(url)
            }
        }
    }

    fun backUser() {
        if (webView.canGoBack()) webView.goBack()
    }

    fun forwardUser() {
        if (webView.canGoForward()) webView.goForward()
    }

    fun reloadUser() {
        webView.reload()
    }

    private suspend fun historyMove(back: Boolean): Result<String?> = withContext(Dispatchers.Main) {
        val can = if (back) webView.canGoBack() else webView.canGoForward()
        if (can) {
            // History moves are agent navigation: refuse to land the agent
            // on a LAN/cleartext page from the user's own history.
            val list = webView.copyBackForwardList()
            val targetIndex = list.currentIndex + if (back) -1 else 1
            val targetUrl = if (targetIndex in 0 until list.size) {
                list.getItemAtIndex(targetIndex)?.url
            } else {
                null
            }
            if (targetUrl != null) {
                gate(targetUrl, allowPrivateNetwork = false)?.let {
                    return@withContext Result.failure(it)
                }
            }
            allowPrivateCurrent = false
        }
        if (!can) {
            return@withContext Result.failure(
                BrowserError.PageError(if (back) "No page to go back to." else "No page to go forward to.")
            )
        }
        val finished = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
            suspendCancellableCoroutine<String?> { cont ->
                val waiter: (String?) -> Unit = { if (cont.isActive) cont.resume(it) }
                addWaiter(waiter)
                cont.invokeOnCancellation { removeWaiter(waiter) }
                if (back) webView.goBack() else webView.goForward()
            }
        }
        Result.success(webView.url ?: finished)
    }

    // ------------------------------------------------------------------ perception

    /** Element snapshot with [ref=eN] markers; refs are valid until navigation. */
    suspend fun snapshot(): Result<Snapshot> {
        chargeAction()?.let { return Result.failure(it) }
        // Capture the generation BEFORE evaluating: if the page navigates
        // mid-evaluation the refs belong to the old page and must read as
        // stale, not be re-stamped with the new page's generation.
        val gen = generation
        val text = evalFixed(JS_SNAPSHOT)
            .getOrElse { return Result.failure(it) }
            ?: return Result.failure(BrowserError.PageError("Snapshot failed (page not ready?)."))
        snapshotGeneration = gen
        // Re-gate after evaluating: the page may have navigated onto the
        // LAN/cleartext while the expression ran, in which case the text
        // may describe that private page and must not be handed back.
        val page = withContext(Dispatchers.Main) {
            gateCurrentPage()?.let {
                return@withContext Result.failure<Pair<String?, String?>>(it)
            }
            Result.success(webView.url to webView.title)
        }
        val (url, title) = page.getOrElse { return Result.failure(it) }
        return Result.success(
            Snapshot(
                url = url,
                title = title,
                elements = text.take(MAX_SNAPSHOT_CHARS),
                generation = gen,
            )
        )
    }

    /** Visible page text (innerText), capped like the site's copy-text tool. */
    suspend fun readText(): Result<String> {
        chargeAction()?.let { return Result.failure(it) }
        val text = evalFixed(JS_READ_TEXT)
            .getOrElse { return Result.failure(it) }
            ?: return Result.failure(BrowserError.PageError("Could not read page text."))
        // Re-gate after evaluating (see snapshot): text read from a page
        // that landed on the LAN/cleartext mid-evaluation is not returned.
        withContext(Dispatchers.Main) { gateCurrentPage() }
            ?.let { return Result.failure(it) }
        return Result.success(text.take(MAX_TEXT_CHARS))
    }

    /**
     * Viewport screenshot as a downscaled bitmap (max width [SCREENSHOT_MAX_WIDTH]).
     * Caller owns the bitmap and should recycle it after encoding.
     */
    suspend fun screenshot(): Result<Bitmap> {
        chargeAction()?.let { return Result.failure(it) }
        return withContext(Dispatchers.Main) {
            // Gate and draw in the same main-thread block so the page
            // cannot swap to a LAN/cleartext page between check and draw.
            gateCurrentPage()?.let { return@withContext Result.failure(it) }
            val w = webView.width
            val h = webView.height
            if (w <= 0 || h <= 0) {
                return@withContext Result.failure(
                    BrowserError.PageError("Browser is not laid out yet; cannot screenshot.")
                )
            }
            val full = try {
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            } catch (e: OutOfMemoryError) {
                return@withContext Result.failure(
                    BrowserError.PageError("Screenshot ran out of memory.")
                )
            }
            webView.draw(Canvas(full))
            val scaled = if (w > SCREENSHOT_MAX_WIDTH) {
                val scale = SCREENSHOT_MAX_WIDTH.toFloat() / w
                Bitmap.createScaledBitmap(full, SCREENSHOT_MAX_WIDTH, (h * scale).toInt().coerceAtLeast(1), true)
            } else {
                full
            }
            if (scaled !== full) full.recycle()
            Result.success(scaled)
        }
    }

    // ------------------------------------------------------------------ actions

    /** Click the element stamped with [ref] (e.g. "e12") by the last snapshot. */
    suspend fun click(ref: String): Result<String> {
        chargeAction()?.let { return Result.failure(it) }
        if (!REF_PATTERN.matches(ref)) {
            return Result.failure(BrowserError.ElementNotFound(ref))
        }
        if (snapshotGeneration != generation) {
            return Result.failure(BrowserError.StaleRef(ref))
        }
        val reply = evalFixed(JS_CLICK.replace("__REF__", quoteJs(ref)))
            .getOrElse { return Result.failure(it) }
            ?: return Result.failure(BrowserError.PageError("Click failed (page not ready?)."))
        val result = interpretReply(reply, ref)
        if (result.isSuccess) delay(SETTLE_MS) // let navigation/DOM settle before next snapshot
        return result
    }

    /**
     * Type [text] into the field stamped [ref], or into the currently focused
     * field when [ref] is null. Works with React controlled inputs (native value
     * setter + input/change events) and contenteditable. [submit] presses Enter /
     * submits the enclosing form afterwards.
     */
    suspend fun type(ref: String?, text: String, submit: Boolean = false): Result<String> {
        chargeAction()?.let { return Result.failure(it) }
        if (ref != null) {
            if (!REF_PATTERN.matches(ref)) return Result.failure(BrowserError.ElementNotFound(ref))
            if (snapshotGeneration != generation) return Result.failure(BrowserError.StaleRef(ref))
        }
        // __TEXT__ last: typed text may itself contain a placeholder-looking string.
        val js = JS_TYPE
            .replace("__REF__", if (ref == null) "null" else quoteJs(ref))
            .replace("__SUBMIT__", if (submit) "true" else "false")
            .replace("__TEXT__", quoteJs(text))
        val reply = evalFixed(js)
            .getOrElse { return Result.failure(it) }
            ?: return Result.failure(BrowserError.PageError("Typing failed (page not ready?)."))
        val result = interpretReply(reply, ref ?: "focused field")
        if (result.isSuccess && submit) delay(SETTLE_MS)
        return result
    }

    private fun interpretReply(reply: String, ref: String): Result<String> = when {
        reply.startsWith("ok") -> Result.success(reply.removePrefix("ok").trim().ifEmpty { "done" })
        reply.startsWith("notfound") -> Result.failure(BrowserError.ElementNotFound(ref))
        reply.startsWith("covered") -> Result.failure(
            BrowserError.PageError("Element $ref is covered by another element (${reply.removePrefix("covered").trim()}); not clicked.")
        )
        else -> Result.failure(BrowserError.PageError(reply.removePrefix("err").trim().ifEmpty { "Action failed." }))
    }

    /** Pause rendering/timers when the tab is hidden; resume when shown. */
    fun onHidden() = webView.onPause()
    fun onShown() = webView.onResume()

    fun destroy() {
        if (destroyed) return
        destroyed = true
        resumeWaiters(null)
        onUrlChanged = null
        onPageFinished = null
        onError = null
        webView.stopLoading()
        webView.webViewClient = WebViewClient()
        webView.destroy()
    }

    // ------------------------------------------------------------------ JS plumbing

    /**
     * Gate for agent perception/actions on the page already open: the same
     * [gate] navigation uses, with no private-network allowance. A blank
     * tab (no URL yet / about:blank) has nothing private to protect.
     * Main thread only (reads [WebView.getUrl]).
     */
    private fun gateCurrentPage(): BrowserError? {
        val url = webView.url ?: return null
        if (url == "about:blank") return null
        return gate(url, allowPrivateNetwork = false)
    }

    /**
     * Runs one of the fixed expressions above and returns its string result.
     * evaluateJavascript hands back a JSON-encoded string (or "null"); decode
     * it manually so this file has no org.json dependency. The current page
     * is gated on the main thread immediately before evaluating, so
     * snapshot/readText/click/type can never run on a private/LAN or
     * cleartext page the user happened to leave open.
     */
    private suspend fun evalFixed(js: String): Result<String?> =
        withContext(Dispatchers.Main) {
            gateCurrentPage()?.let { return@withContext Result.failure(it) }
            // Bounded: if the page navigates away or the WebView is destroyed
            // mid-evaluation the callback may never fire, and an unbounded
            // wait would hang the agent turn forever.
            val raw = withTimeoutOrNull(EVAL_TIMEOUT_MS) {
                suspendCancellableCoroutine<String?> { cont ->
                    webView.evaluateJavascript(js) { value ->
                        if (cont.isActive) cont.resume(value)
                    }
                }
            }
            Result.success(decodeJsString(raw))
        }

    companion object {
        const val MAX_ACTIONS = 40
        const val BUDGET_WINDOW_MS = 10 * 60 * 1000L
        const val MAX_SNAPSHOT_CHARS = 8_000
        const val MAX_TEXT_CHARS = 8_000
        const val SCREENSHOT_MAX_WIDTH = 720
        private const val LOAD_TIMEOUT_MS = 30_000L
        private const val EVAL_TIMEOUT_MS = 10_000L
        private const val SETTLE_MS = 600L
        private val ALLOWED_SCHEMES = setOf("http", "https", "about")
        private val REF_PATTERN = Regex("e\\d{1,4}")

        /** Normalise user/agent input into a loadable URL, or null if unusable. */
        fun normalizeUrl(raw: String): String? {
            val input = raw.trim()
            if (input.isEmpty()) return null
            if (input.equals("about:blank", ignoreCase = true)) return "about:blank"
            val lower = input.lowercase()
            if (lower.startsWith("https://")) return input
            if (lower.startsWith("http://")) {
                // Upgrade public http to https (cleartext is blocked by the
                // manifest anyway); keep http only for LAN/localhost pages
                // the user opens themselves.
                val host = Uri.parse(input).host?.lowercase()
                return if (host != null && isPrivateHost(host)) {
                    input
                } else {
                    "https://" + input.substring("http://".length)
                }
            }
            // Bare host:port (example.com:8080, localhost:3000) is an
            // address, not a scheme named "example.com"/"localhost".
            val hostPort = Regex("^([^/\\s?#]+):(\\d+)([/?#].*)?$").matchEntire(input)
            if (hostPort != null) {
                val host = hostPort.groupValues[1].trim('[', ']')
                if (host.contains('.') || host.equals("localhost", ignoreCase = true) ||
                    host.contains(':')
                ) {
                    val scheme = if (isPrivateHost(host)) "http" else "https"
                    return "$scheme://$input"
                }
            }
            // Any other explicit scheme is left as-is so the gate can refuse it by name.
            if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(input)) return input
            val hostPart = input.substringBefore('/').substringBefore('?').substringBefore('#')
            val bareHost = hostPart.trim('[', ']')
            val localName = bareHost.equals("localhost", ignoreCase = true) ||
                bareHost.lowercase().let {
                    it.endsWith(".local") || it.endsWith(".lan") || it.endsWith(".home.arpa")
                }
            val looksLikeHost = !input.contains(' ') && hostPart.none { it.isWhitespace() } &&
                (hostPart.contains('.') || localName || parseIpv4(bareHost) != null ||
                    (hostPart.startsWith("[") && hostPart.contains(':')))
            return if (looksLikeHost) {
                // Bare LAN/local addresses are plain http dev servers far
                // more often than https; the gate still refuses them for
                // the agent without the user's confirmation.
                val scheme = if (isPrivateHost(bareHost)) "http" else "https"
                "$scheme://$input"
            } else {
                "https://duckduckgo.com/?q=" + URLEncoder.encode(input, "UTF-8")
            }
        }

        /** True when [url] may only load under a LAN/cleartext allowance. */
        fun needsPrivateAllowance(url: String): Boolean {
            val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase() ?: return false
            return scheme == "http" || isPrivateHost(host)
        }

        /** Null = allowed; otherwise the refusal to report. */
        fun gate(url: String, allowPrivateNetwork: Boolean): BrowserError.NavigationBlocked? {
            if (url == "about:blank") return null
            // Android's Uri and Chromium's URL parser disagree on
            // whitespace/control/backslash (Chromium strips tabs/newlines
            // and treats '\' as '/'), so a string the gate reads as a
            // public host could load as a private one. Refuse them all.
            if (url.any { it <= ' ' || it == '\\' || it.code == 0x7F }) {
                return BrowserError.NavigationBlocked(url, "malformed address")
            }
            val uri = try {
                Uri.parse(url)
            } catch (e: Exception) {
                return BrowserError.NavigationBlocked(url, "unparseable address")
            }
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") {
                return BrowserError.NavigationBlocked(url, "only http(s) pages can be opened")
            }
            if (uri.userInfo != null) {
                // Credentials in the URL would leak into the address bar,
                // snapshots and history; sign in on the page instead.
                return BrowserError.NavigationBlocked(
                    url,
                    "addresses with embedded credentials are not opened",
                )
            }
            val host = uri.host?.lowercase()
                ?: return BrowserError.NavigationBlocked(url, "missing host")
            if ('%' in host) {
                // Chromium percent-decodes the host (%31%32%37.0.0.1 is
                // 127.0.0.1 there); the gate must not read it as a name.
                return BrowserError.NavigationBlocked(url, "encoded host names are not opened")
            }
            if (scheme == "http" && !allowPrivateNetwork) {
                return BrowserError.NavigationBlocked(
                    url,
                    "cleartext http needs the user's explicit confirmation; use https",
                )
            }
            if (!allowPrivateNetwork && isPrivateHost(host)) {
                return BrowserError.NavigationBlocked(
                    url,
                    "private/local network address needs the user's explicit confirmation",
                )
            }
            return null
        }

        fun isPrivateHost(host: String): Boolean {
            val h = host.lowercase().trim().trim('[', ']').trimEnd('.')
            if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") ||
                h.endsWith(".internal") || h.endsWith(".home.arpa") ||
                h.endsWith(".lan") || h.endsWith(".home") || h.endsWith(".corp") ||
                h.endsWith(".intranet")
            ) return true
            if (h.contains(':')) return isPrivateIpv6(h)
            parseIpv4(h)?.let { return isNonGlobalIpv4(it) }
            // A single-label name (router, intranet) can only resolve via
            // local search domains — never a public internet host.
            if ('.' !in h) return true
            return false
        }

        /**
         * Parse dotted / shortened / integer / hex / octal IPv4 forms
         * (127.1, 2130706433, 0x7f000001, 0177.0.0.1) that browsers accept
         * but a plain dotted-quad check would wave through to the LAN.
         */
        private fun parseIpv4(host: String): Long? {
            if (host.isEmpty()) return null
            val parts = host.split('.')
            if (parts.size > 4) return null
            val values = ArrayList<Long>(parts.size)
            for (part in parts) {
                if (part.isEmpty()) return null
                val value = when {
                    part.startsWith("0x") || part.startsWith("0X") ->
                        part.substring(2).toLongOrNull(16)
                    part.length > 1 && part.startsWith("0") &&
                        part.all { it in '0'..'7' } -> part.toLongOrNull(8)
                    part.all { it.isDigit() } -> part.toLongOrNull(10)
                    else -> return null
                } ?: return null
                values.add(value)
            }
            // inet_aton semantics: the last part fills the remaining bytes.
            val lastBits = 8 * (5 - values.size)
            if (values.dropLast(1).any { it > 255 } ||
                values.last() >= (1L shl lastBits)
            ) return null
            var addr = values.last()
            for (i in 0 until values.size - 1) {
                addr = addr or (values[i] shl (24 - 8 * i))
            }
            return addr
        }

        private fun isNonGlobalIpv4(addr: Long): Boolean {
            val a = (addr shr 24) and 0xFF
            val b = (addr shr 16) and 0xFF
            val c = (addr shr 8) and 0xFF
            return a == 0L || a == 10L || a == 127L ||
                (a == 100L && b in 64..127) ||          // CGNAT 100.64/10
                (a == 169L && b == 254L) ||             // link-local
                (a == 172L && b in 16..31) ||           // 172.16/12
                (a == 192L && b == 0L && c == 0L) ||    // 192.0.0/24
                (a == 192L && b == 0L && c == 2L) ||    // TEST-NET-1
                (a == 192L && b == 88L && c == 99L) ||  // 6to4 relay (deprecated)
                (a == 192L && b == 168L) ||             // 192.168/16
                (a == 198L && b in 18..19) ||           // benchmarking 198.18/15
                (a == 198L && b == 51L && c == 100L) || // TEST-NET-2
                (a == 203L && b == 0L && c == 113L) ||  // TEST-NET-3
                a >= 224L                               // multicast + reserved
        }

        private fun isPrivateIpv6(host: String): Boolean {
            val h = host.substringBefore('%') // strip zone id
            if (h == "::" || h == "::1") return true
            // IPv4-mapped / compatible tail: ::ffff:127.0.0.1, ::ffff:7f00:1
            val tail = h.substringAfterLast(':')
            if (tail.contains('.')) {
                parseIpv4(tail)?.let { return isNonGlobalIpv4(it) }
            }
            val groups = expandIpv6(h) ?: return true // unparseable: fail closed
            if (groups.all { it == 0 }) return true
            // ::ffff:a.b.c.d in expanded form
            if (groups[0] == 0 && groups[1] == 0 && groups[2] == 0 && groups[3] == 0 &&
                groups[4] == 0 && groups[5] == 0xFFFF
            ) {
                val addr = (groups[6].toLong() shl 16) or groups[7].toLong()
                return isNonGlobalIpv4(addr)
            }
            val first = groups[0]
            return first in 0xFE80..0xFEBF ||  // link-local fe80::/10
                first in 0xFC00..0xFDFF ||      // unique-local fc00::/7
                first in 0xFF00..0xFFFF ||      // multicast
                (first == 0x2001 && groups[1] == 0x0DB8) // documentation
        }

        private fun expandIpv6(host: String): IntArray? {
            var h = host
            // Embedded dotted IPv4 tail counts as two groups.
            if (h.contains('.')) {
                val idx = h.lastIndexOf(':')
                if (idx < 0) return null
                val v4 = parseIpv4(h.substring(idx + 1)) ?: return null
                h = h.substring(0, idx + 1) +
                    ((v4 shr 16) and 0xFFFF).toString(16) + ":" +
                    (v4 and 0xFFFF).toString(16)
            }
            val halves = h.split("::")
            if (halves.size > 2) return null
            fun parseGroups(text: String): List<Int>? {
                if (text.isEmpty()) return emptyList()
                return text.split(':').map { it.toIntOrNull(16)?.takeIf { v -> v in 0..0xFFFF } ?: return null }
            }
            val head = parseGroups(halves[0]) ?: return null
            val tailGroups = if (halves.size == 2) parseGroups(halves[1]) ?: return null else emptyList()
            if (halves.size == 1 && head.size != 8) return null
            if (head.size + tailGroups.size > 8) return null
            val out = IntArray(8)
            head.forEachIndexed { i, v -> out[i] = v }
            tailGroups.forEachIndexed { i, v -> out[8 - tailGroups.size + i] = v }
            return out
        }

        /** JSON string literal for embedding an argument into a fixed expression. */
        internal fun quoteJs(value: String): String {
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
                    '<' -> sb.append("\\u003c")
                    else -> if (c.code < 0x20 || c.code == 0x2028 || c.code == 0x2029) {
                        sb.append(String.format("\\u%04x", c.code))
                    } else {
                        sb.append(c)
                    }
                }
            }
            sb.append('"')
            return sb.toString()
        }

        /** Decode the JSON string evaluateJavascript returns; null for JS null/undefined. */
        internal fun decodeJsString(raw: String?): String? {
            if (raw == null || raw == "null") return null
            if (raw.length < 2 || raw.first() != '"' || raw.last() != '"') return raw
            val sb = StringBuilder(raw.length)
            var i = 1
            val end = raw.length - 1
            while (i < end) {
                val c = raw[i]
                if (c != '\\' || i + 1 >= end) {
                    sb.append(c); i++; continue
                }
                when (val esc = raw[i + 1]) {
                    '"' -> { sb.append('"'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    '/' -> { sb.append('/'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'u' -> {
                        val hex = raw.substring(i + 2, minOf(i + 6, end))
                        val code = hex.toIntOrNull(16)
                        if (code != null && hex.length == 4) {
                            sb.append(code.toChar()); i += 6
                        } else {
                            sb.append(esc); i += 2
                        }
                    }
                    else -> { sb.append(esc); i += 2 }
                }
            }
            return sb.toString()
        }

        // ---------------------------------------------------------- fixed JS
        // Fixed expressions only. Arguments arrive via __REF__/__TEXT__/__SUBMIT__
        // placeholders replaced with quoteJs(...) output. No model-supplied JS,
        // no bridge object. Password values are never read.

        private val JS_SNAPSHOT = """
            (function(){
              // Clear any pre-existing stamps: a page must not plant a
              // duplicate data-wb-ref on a hidden element so a later click
              // lands there instead of on the snapshotted element.
              var stamped=document.querySelectorAll('[data-wb-ref]');
              for(var k=0;k<stamped.length;k++)stamped[k].removeAttribute('data-wb-ref');
              var sel='a[href],button,input,select,textarea,label,[role],h1,h2,h3,h4,h5,h6,[tabindex],[contenteditable="true"]';
              var els=document.querySelectorAll(sel);
              var out=[];var n=0;var total=0;
              function visible(el){
                var r=el.getBoundingClientRect();
                if(r.width<1||r.height<1)return false;
                var s=window.getComputedStyle(el);
                return s.display!=='none'&&s.visibility!=='hidden'&&s.opacity!=='0';
              }
              function clean(v){return (v||'').replace(/[\r\n]+/g,' ').replace(/\s+/g,' ').trim();}
              function roleOf(el){
                var r=el.getAttribute('role');
                if(r&&/^[a-z][a-z-]*$/.test(r))return r;
                var t=el.tagName.toLowerCase();
                if(t==='a')return 'link';
                if(t==='button')return 'button';
                if(t==='select')return 'combobox';
                if(t==='textarea')return 'textbox';
                if(t==='label')return 'label';
                if(/^h[1-6]$/.test(t))return 'heading';
                if(t==='input'){
                  var ty=(el.getAttribute('type')||'text').toLowerCase();
                  if(ty==='checkbox')return 'checkbox';
                  if(ty==='radio')return 'radio';
                  if(ty==='submit'||ty==='button'||ty==='reset')return 'button';
                  return 'textbox';
                }
                return t;
              }
              function nameOf(el){
                var v=el.getAttribute('aria-label');
                if(v&&v.trim())return v.trim();
                var lb=el.getAttribute('aria-labelledby');
                if(lb){
                  var parts=lb.split(/\s+/).map(function(id){
                    var t=document.getElementById(id);
                    return t?(t.innerText||t.textContent||'').trim():'';
                  }).filter(Boolean);
                  if(parts.length)return parts.join(' ');
                }
                if(el.id){
                  try{
                    var esc=window.CSS&&CSS.escape?CSS.escape(el.id):el.id.replace(/["\\]/g,'');
                    var lab=document.querySelector('label[for="'+esc+'"]');
                    if(lab&&(lab.innerText||'').trim())return lab.innerText.trim();
                  }catch(e){}
                }
                v=el.getAttribute('placeholder')||el.getAttribute('title')||el.getAttribute('alt');
                if(v&&v.trim())return v.trim();
                v=(el.innerText||el.textContent||'').trim().replace(/\s+/g,' ');
                return v;
              }
              for(var i=0;i<els.length&&n<200;i++){
                var el=els[i];
                if(el.tagName==='INPUT'&&(el.getAttribute('type')||'').toLowerCase()==='hidden')continue;
                if(!visible(el))continue;
                n++;
                var ref='e'+n;
                el.setAttribute('data-wb-ref',ref);
                var name=clean(nameOf(el));
                if(name.length>80)name=name.substring(0,80)+'…';
                var state='';
                if(el.disabled)state+=' disabled';
                if(el.checked)state+=' checked';
                var exp=el.getAttribute('aria-expanded');
                if(exp==='true'||exp==='false')state+=' expanded='+exp;
                if(el.tagName==='INPUT'){
                  var ty=(el.getAttribute('type')||'text').toLowerCase();
                  if(/^[a-z-]+$/.test(ty))state+=' type='+ty;
                }
                var line='- '+roleOf(el)+(name?' "'+name.replace(/"/g,"'")+'"':'')+' [ref='+ref+']'+state;
                total+=line.length+1;
                if(total>7800){out.push('… (snapshot truncated)');break;}
                out.push(line);
              }
              var frames=document.querySelectorAll('iframe');
              for(var j=0;j<frames.length;j++){
                var src=frames[j].getAttribute('src');
                if(src)out.push('- iframe "'+clean(src).replace(/"/g,"'").substring(0,120)+'" (contents not readable)');
              }
              return out.length?out.join('\n'):'(no interactive elements found)';
            })()
        """.trimIndent()

        private val JS_READ_TEXT = """
            (function(){
              var t=(document.body&&document.body.innerText)||'';
              return t.replace(/\n{3,}/g,'\n\n').substring(0,8000);
            })()
        """.trimIndent()

        private val JS_CLICK = """
            (function(){
              var ref=__REF__;
              var els=document.querySelectorAll('[data-wb-ref="'+ref+'"]');
              if(!els.length)return 'notfound';
              if(els.length>1)return 'err duplicate ref on page; take a new snapshot';
              var el=els[0];
              if(el.disabled)return 'err element is disabled';
              el.scrollIntoView({block:'center',inline:'center'});
              var r=el.getBoundingClientRect();
              if(r.width<1||r.height<1)return 'err element is not visible';
              var cs=window.getComputedStyle(el);
              if(cs.display==='none'||cs.visibility==='hidden')return 'err element is not visible';
              var cx=r.left+r.width/2,cy=r.top+r.height/2;
              var hit=document.elementFromPoint(cx,cy);
              if(hit&&hit!==el&&!el.contains(hit)&&!hit.contains(el)){
                return 'covered '+(hit.tagName||'').toLowerCase()+
                  (hit.className&&typeof hit.className==='string'?' .'+hit.className.split(/\s+/)[0]:'');
              }
              var opts={bubbles:true,cancelable:true,clientX:cx,clientY:cy,button:0};
              try{el.dispatchEvent(new PointerEvent('pointerdown',opts));}catch(e){}
              el.dispatchEvent(new MouseEvent('mousedown',opts));
              try{el.dispatchEvent(new PointerEvent('pointerup',opts));}catch(e){}
              el.dispatchEvent(new MouseEvent('mouseup',opts));
              el.dispatchEvent(new MouseEvent('click',opts));
              if(el.focus)el.focus();
              return 'ok clicked '+ref;
            })()
        """.trimIndent()

        private val JS_TYPE = """
            (function(){
              var ref=__REF__;var text=__TEXT__;var submit=__SUBMIT__;
              var el;
              if(ref){
                var els=document.querySelectorAll('[data-wb-ref="'+ref+'"]');
                if(!els.length)return 'notfound';
                if(els.length>1)return 'err duplicate ref on page; take a new snapshot';
                el=els[0];
              }else{
                el=document.activeElement;
              }
              if(!el||el===document.body)return 'notfound';
              var tag=el.tagName;
              var ac=(el.getAttribute&&el.getAttribute('autocomplete')||'').toLowerCase();
              var itype=tag==='INPUT'?(el.getAttribute('type')||'text').toLowerCase():'';
              if(itype==='password'||/(^|\s)(current-password|new-password|one-time-code|cc-[a-z-]+)(\s|$)/.test(ac)){
                return 'err password/OTP/payment fields are never typed into by the agent; the user must enter it';
              }
              if(el.disabled||el.readOnly)return 'err field is disabled or read-only';
              if(tag==='INPUT'&&['hidden','file','checkbox','radio','submit','button','reset','image','range','color'].indexOf(itype)>=0){
                return 'err element is not a text field';
              }
              el.scrollIntoView({block:'center'});
              if(el.focus)el.focus();
              if(el.isContentEditable){
                document.execCommand('selectAll',false,null);
                document.execCommand('insertText',false,text);
              }else if(tag==='INPUT'||tag==='TEXTAREA'){
                var proto=tag==='INPUT'?window.HTMLInputElement.prototype:window.HTMLTextAreaElement.prototype;
                var setter=Object.getOwnPropertyDescriptor(proto,'value');
                if(setter&&setter.set)setter.set.call(el,text);else el.value=text;
                el.dispatchEvent(new Event('input',{bubbles:true}));
                el.dispatchEvent(new Event('change',{bubbles:true}));
              }else if(tag==='SELECT'){
                el.value=text;
                if(el.value!==text)return 'err no such option in this select';
                el.dispatchEvent(new Event('input',{bubbles:true}));
                el.dispatchEvent(new Event('change',{bubbles:true}));
              }else{
                return 'err element is not a text field';
              }
              if(submit){
                var form=el.form||(el.closest?el.closest('form'):null);
                var kd=new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:13,bubbles:true,cancelable:true});
                el.dispatchEvent(kd);
                el.dispatchEvent(new KeyboardEvent('keyup',{key:'Enter',code:'Enter',keyCode:13,bubbles:true}));
                if(form&&form.requestSubmit)form.requestSubmit();
                else if(form)form.submit();
              }
              return 'ok typed into '+(ref||'focused field');
            })()
        """.trimIndent()
    }
}
