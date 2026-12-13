package com.farid.websitebuilder.browser

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Environment
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.net.IDN
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 *   The fragment persists [paused] across process death.
 * - Consequential actions need the user's own confirmation ([confirmer],
 *   fail-closed when unset): form submits (click or type+submit),
 *   sensitive-labelled clicks (pay/delete/send/sign-in/…), file-upload
 *   pickers and downloads. The element is re-fingerprinted after the
 *   dialog, so a page that swaps the target while the user reads the
 *   prompt aborts instead of acting on the new element.
 * - Sensitive fields are never typed into: password/OTP/payment/secret
 *   detection looks at type, autocomplete, name/id/aria/label/placeholder/
 *   title/class/data-*, inputmode (+maxlength/pattern), contenteditable
 *   labelling, and whether the enclosing form holds a password/payment
 *   field (numeric fields in such a form count as sensitive).
 * - DNS: agent navigation pre-resolves the host and refuses any
 *   non-global answer (DNS-rebinding to the LAN); every request —
 *   redirects, POSTs, subresources — is re-checked in
 *   shouldInterceptRequest against a short-TTL verdict cache. Residual:
 *   Chromium may re-resolve after our check (TTL-0 flip) and WebSockets
 *   bypass shouldInterceptRequest, so this narrows, not eliminates,
 *   rebinding. A host the user typed themselves is exempt for that
 *   navigation only; agent perception of a non-global page stays blocked.
 * - Refs from [snapshot] expire on navigation; a stale ref fails instead of
 *   clicking whatever now happens to carry that stamp.
 *
 * All WebView work happens on the main thread; suspend functions switch to it.
 */
class BrowserController(initialWebView: WebView) {

    /** Current tab view; replaced in place if the render process dies. */
    var webView: WebView = initialWebView
        private set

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
        class ConfirmationDeclined(val what: String) :
            BrowserError("The user did not confirm: $what. Nothing was submitted or clicked.")
    }

    /** A consequential action the user must approve in person. */
    data class ConfirmationRequest(
        val title: String,
        val message: String,
        val confirmLabel: String = "Continue",
    )

    enum class JsDialogKind { ALERT, CONFIRM, PROMPT, BEFORE_UNLOAD }

    data class JsDialogRequest(
        val kind: JsDialogKind,
        val url: String?,
        val message: String,
        val defaultValue: String? = null,
    )

    /** [confirmed] false cancels; [promptValue] is used for PROMPT only. */
    data class JsDialogResult(val confirmed: Boolean, val promptValue: String? = null)

    data class FileChooserRequest(
        val url: String?,
        val acceptTypes: List<String>,
        val allowMultiple: Boolean,
        val captureEnabled: Boolean,
    )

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
    var onProgress: ((Int) -> Unit)? = null

    /**
     * Shows a confirmation to the user and suspends until they answer.
     * Null (no UI attached) fails closed: submits, sensitive clicks,
     * uploads and downloads are refused rather than done silently.
     */
    var confirmer: (suspend (ConfirmationRequest) -> Boolean)? = null

    /** JS alert/confirm/prompt/beforeunload UI; null = alert acked, rest cancelled. */
    var jsDialogHandler: (suspend (JsDialogRequest) -> JsDialogResult)? = null

    /** File-picker UI; null = chooser cancelled. Return picked URIs or null. */
    var fileChooserHandler: (suspend (FileChooserRequest) -> Array<Uri>?)? = null

    /** Render-process recovery swapped the view; fragment must rebind its ref. */
    var onWebViewReplaced: ((old: WebView, new: WebView) -> Unit)? = null

    /** Takeover toggled; fragment persists it so it survives process death. */
    var onPausedChanged: ((Boolean) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val confirmMutex = Mutex()

    @Volatile private var generation = 0
    @Volatile private var snapshotGeneration = -1
    @Volatile private var lastMainFrameError: String? = null
    private val loadWaiters = mutableListOf<(String?) -> Unit>()

    /** True only after the user themselves navigated to a LAN/local page. */
    @Volatile private var allowPrivateCurrent = false

    /**
     * Host the user typed/confirmed themselves whose DNS answer may be
     * non-global (split-DNS intranet). Exempts only that host, only until
     * the next agent action; redirects to other hosts are re-checked.
     */
    @Volatile private var userDnsAllowanceHost: String? = null

    @Volatile private var lastKnownUrl: String? = null
    @Volatile private var lastCrashUrl: String? = null
    @Volatile private var lastCrashAtMs = 0L

    // WebView pause deferral: fragment onPause must not freeze JS/timers
    // mid agent action (eval/load would stall or time out).
    private val activeAgentActions = AtomicInteger(0)
    @Volatile private var hidden = false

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
        webView.webChromeClient = makeChromeClient()
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
            onDownloadRequested(url, userAgent, contentDisposition, mimeType, contentLength)
        }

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
                    // Fast path for a host already known to resolve
                    // non-global (redirect recheck; the authoritative
                    // resolve happens in shouldInterceptRequest, off the
                    // UI thread — DNS must never block this callback).
                    if (!allowPrivateCurrent && host != userDnsAllowanceHost &&
                        cachedDnsVerdict(host) == false
                    ) {
                        val msg = "Blocked navigation: $host resolves to a private/local address."
                        lastMainFrameError = msg
                        onError?.invoke(msg)
                        return true
                    }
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
                if (needsPrivate) {
                    if (allowPrivateCurrent) return null
                    if (request.isForMainFrame) {
                        val msg = "Blocked navigation to a private/local or cleartext address: $host"
                        lastMainFrameError = msg
                        view.post { onError?.invoke(msg) }
                    }
                    return blockedResponse()
                }
                // DNS-rebinding recheck for redirects/POSTs/subresources:
                // a public name must not resolve onto the LAN. This runs
                // off the UI thread, so resolving here is safe; verdicts
                // are cached briefly per host. Unknown (resolver failure)
                // fails closed — Chromium succeeding via DoH where the
                // system resolver failed is exactly the gap to close.
                if (allowPrivateCurrent || host == userDnsAllowanceHost) return null
                if (isLiteralIpHost(host)) return null
                if (dnsVerdict(host) == true) return null
                // The user themselves tapped this link (real gesture;
                // agent synthetic clicks carry none): their choice for
                // this host, like typing it. Redirect hops to other
                // hosts are still re-checked, agent perception of the
                // page stays blocked via the cached verdict.
                if (request.isForMainFrame && request.hasGesture()) {
                    userDnsAllowanceHost = host
                    return null
                }
                if (request.isForMainFrame) {
                    val msg = "Blocked navigation: $host resolves to a private/local address."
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
                if (!url.isNullOrBlank() && url != "about:blank") lastKnownUrl = url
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

            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail,
            ): Boolean {
                // Renderer died (OOM / crash): without this the whole app
                // process is killed. Swap in a fresh WebView in the same
                // parent slot, keep takeover/budget state, and reload the
                // last page once — a page that crash-loops is not reloaded.
                if (view !== webView || destroyed) return true
                val crashedUrl = view.url?.takeIf { it.isNotBlank() && it != "about:blank" }
                    ?: lastKnownUrl
                val wasPrivate = allowPrivateCurrent
                generation++
                snapshotGeneration = -1
                val now = System.currentTimeMillis()
                val crashLoop = crashedUrl != null && crashedUrl == lastCrashUrl &&
                    now - lastCrashAtMs < CRASH_LOOP_WINDOW_MS
                lastCrashUrl = crashedUrl
                lastCrashAtMs = now
                val msg = if (crashLoop) {
                    "The page crashed the browser twice; not reloading it. " +
                        "Open another address, or reload it yourself."
                } else {
                    "The browser renderer crashed and was restarted" +
                        if (crashedUrl != null) "; reloading the page." else "."
                }
                lastMainFrameError = msg
                resumeWaiters(null)
                val fresh = WebView(view.context)
                val parent = view.parent as? ViewGroup
                if (parent != null) {
                    val index = parent.indexOfChild(view)
                    val params = view.layoutParams
                    parent.removeView(view)
                    parent.addView(fresh, index, params)
                }
                webView = fresh
                configureWebView()
                if (hidden && activeAgentActions.get() == 0) fresh.onPause()
                onWebViewReplaced?.invoke(view, fresh)
                runCatching { view.destroy() }
                onError?.invoke(msg)
                if (crashedUrl != null && !crashLoop) {
                    // Preserve a user-opened LAN allowance for its own
                    // reload; a public page reloads under the normal gate
                    // (intercept re-checks DNS on the way out).
                    allowPrivateCurrent = wasPrivate
                    if (wasPrivate) {
                        userDnsAllowanceHost =
                            runCatching { Uri.parse(crashedUrl).host?.lowercase() }.getOrNull()
                    }
                    fresh.loadUrl(crashedUrl)
                } else {
                    allowPrivateCurrent = false
                    userDnsAllowanceHost = null
                }
                return true
            }
        }
    }

    // ------------------------------------------------------------------ chrome / downloads

    private fun makeChromeClient(): WebChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            onProgress?.invoke(newProgress)
        }

        override fun onJsAlert(
            view: WebView, url: String?, message: String?, result: JsResult,
        ): Boolean = handleJsDialog(JsDialogKind.ALERT, url, message, null, result, null)

        override fun onJsConfirm(
            view: WebView, url: String?, message: String?, result: JsResult,
        ): Boolean = handleJsDialog(JsDialogKind.CONFIRM, url, message, null, result, null)

        override fun onJsPrompt(
            view: WebView, url: String?, message: String?,
            defaultValue: String?, result: JsPromptResult,
        ): Boolean = handleJsDialog(JsDialogKind.PROMPT, url, message, defaultValue, null, result)

        override fun onJsBeforeUnload(
            view: WebView, url: String?, message: String?, result: JsResult,
        ): Boolean = handleJsDialog(JsDialogKind.BEFORE_UNLOAD, url, message, null, result, null)

        override fun onShowFileChooser(
            view: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams,
        ): Boolean {
            val handler = fileChooserHandler
            if (handler == null || destroyed) {
                filePathCallback.onReceiveValue(null)
                return true
            }
            val request = FileChooserRequest(
                url = view.url,
                acceptTypes = fileChooserParams.acceptTypes?.toList().orEmpty(),
                allowMultiple = fileChooserParams.mode == FileChooserParams.MODE_OPEN_MULTIPLE,
                captureEnabled = fileChooserParams.isCaptureEnabled,
            )
            scope.launch {
                // The picker itself is the user's choice, but an agent
                // click must not spring it unannounced: confirm first.
                val host = request.url?.let { runCatching { Uri.parse(it).host }.getOrNull() }
                val approved = confirmWithUser(
                    ConfirmationRequest(
                        title = "Upload a file?",
                        message = "${host ?: "This site"} wants you to pick a file to upload. " +
                            "Only continue if you meant to do this.",
                        confirmLabel = "Pick file",
                    )
                )
                val picked = if (approved) {
                    withTimeoutOrNull(FILE_CHOOSER_TIMEOUT_MS) {
                        try {
                            handler(request)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            null
                        }
                    }
                } else {
                    null
                }
                filePathCallback.onReceiveValue(picked?.takeIf { it.isNotEmpty() })
            }
            return true
        }

        override fun onCreateWindow(
            view: WebView, isDialog: Boolean, isUserGesture: Boolean,
            resultMsg: android.os.Message?,
        ): Boolean = false // multiple windows stay off; popups are refused

        override fun onGeolocationPermissionsShowPrompt(
            origin: String?,
            callback: GeolocationPermissions.Callback?,
        ) {
            // No location surface for pages the agent drives.
            callback?.invoke(origin, false, false)
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            // Camera/mic/etc. are never granted to web content here.
            request?.deny()
        }
    }

    private fun handleJsDialog(
        kind: JsDialogKind,
        url: String?,
        message: String?,
        defaultValue: String?,
        result: JsResult?,
        promptResult: JsPromptResult?,
    ): Boolean {
        val handler = jsDialogHandler
        if (handler == null || destroyed) {
            // Fail closed without UI: acknowledge alerts so the page is
            // not wedged, cancel anything that asks a question.
            if (kind == JsDialogKind.ALERT) result?.confirm() else {
                result?.cancel(); promptResult?.cancel()
            }
            return true
        }
        scope.launch {
            val answer = confirmMutex.withLock {
                withTimeoutOrNull(CONFIRM_TIMEOUT_MS) {
                    try {
                        handler(
                            JsDialogRequest(
                                kind = kind,
                                url = url,
                                message = (message ?: "").take(MAX_DIALOG_CHARS),
                                defaultValue = defaultValue?.take(MAX_DIALOG_CHARS),
                            )
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                }
            }
            when {
                answer == null -> { result?.cancel(); promptResult?.cancel() }
                kind == JsDialogKind.PROMPT ->
                    if (answer.confirmed) {
                        promptResult?.confirm(answer.promptValue ?: "")
                    } else {
                        promptResult?.cancel()
                    }
                answer.confirmed -> result?.confirm()
                else -> result?.cancel()
            }
        }
        return true
    }

    private fun onDownloadRequested(
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        contentLength: Long,
    ) {
        if (url.isNullOrBlank() || destroyed) return
        scope.launch {
            val uri = runCatching { Uri.parse(url) }.getOrNull()
            val scheme = uri?.scheme?.lowercase()
            val host = uri?.host?.lowercase()
            if (uri == null || host == null || (scheme != "https" && scheme != "http")) {
                onError?.invoke("Download refused: only http(s) downloads are allowed.")
                return@launch
            }
            if (scheme == "http" && !allowPrivateCurrent) {
                onError?.invoke("Download refused: cleartext http download from $host.")
                return@launch
            }
            if (!allowPrivateCurrent && isPrivateHost(host)) {
                onError?.invoke("Download refused: private/local address $host.")
                return@launch
            }
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                .replace(Regex("[\\/:*?\"<>|]"), "_")
                .take(120)
                .ifBlank { "download" }
            val sizeNote = if (contentLength > 0) {
                " (${contentLength / 1024} KB)"
            } else {
                ""
            }
            val approved = confirmWithUser(
                ConfirmationRequest(
                    title = "Download file?",
                    message = "Download “$fileName”$sizeNote from $host?",
                    confirmLabel = "Download",
                )
            )
            if (!approved) {
                onError?.invoke("Download cancelled.")
                return@launch
            }
            // Re-check DNS after the dialog: the name must not have
            // flipped onto the LAN while the user was deciding.
            if (!allowPrivateCurrent && host != userDnsAllowanceHost &&
                !isLiteralIpHost(host)
            ) {
                val verdict = withContext(Dispatchers.IO) { dnsVerdict(host) }
                if (verdict != true) {
                    onError?.invoke(
                        "Download refused: $host resolves to a private/local address."
                    )
                    return@launch
                }
            }
            runCatching {
                val context = webView.context
                val request = DownloadManager.Request(uri)
                    .setTitle(fileName)
                    .setDescription("From $host")
                    .setNotificationVisibility(
                        DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                    )
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                if (!mimeType.isNullOrBlank()) request.setMimeType(mimeType)
                if (!userAgent.isNullOrBlank()) {
                    request.addRequestHeader("User-Agent", userAgent)
                }
                // Cookies only for this download's own host (getCookie is
                // host-scoped), so signed-in downloads keep working.
                CookieManager.getInstance().getCookie(url)?.let { cookie ->
                    request.addRequestHeader("Cookie", cookie)
                }
                val manager =
                    context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                manager.enqueue(request)
                onError?.invoke("Downloading “$fileName”…")
            }.onFailure { e ->
                onError?.invoke("Download failed: ${e.message ?: "unknown error"}")
            }
        }
    }

    /**
     * Ask the user, one dialog at a time, bounded. No UI / timeout /
     * handler failure all mean "no" — consequential actions fail closed.
     */
    private suspend fun confirmWithUser(request: ConfirmationRequest): Boolean {
        val handler = confirmer ?: return false
        if (destroyed) return false
        return confirmMutex.withLock {
            if (destroyed) return@withLock false
            withTimeoutOrNull(CONFIRM_TIMEOUT_MS) {
                try {
                    handler(request)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
            } ?: false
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
        if (paused == value) return
        paused = value
        onPausedChanged?.invoke(value)
    }

    /**
     * Runs one agent action with the WebView kept awake for its whole
     * duration: if the tab/activity is hidden (fragment onPause), the
     * pause is deferred until the last in-flight action finishes, and an
     * action starting while hidden temporarily resumes rendering/timers
     * instead of evaluating against a frozen page.
     */
    private suspend fun <T> trackedAgentAction(
        clearsDnsAllowance: Boolean = false,
        block: suspend () -> T,
    ): T {
        activeAgentActions.incrementAndGet()
        // Agent navigation ends any user-typed DNS exemption: a page the
        // agent drives must not inherit the user's split-DNS allowance.
        // Perception (snapshot/read/screenshot) leaves it alone so the
        // user's own page keeps loading its subresources.
        if (clearsDnsAllowance) userDnsAllowanceHost = null
        webView.post {
            if (activeAgentActions.get() > 0 && !destroyed) webView.onResume()
        }
        try {
            return block()
        } finally {
            if (activeAgentActions.decrementAndGet() == 0 && hidden && !destroyed) {
                webView.post {
                    if (hidden && activeAgentActions.get() == 0 && !destroyed) {
                        webView.onPause()
                    }
                }
            }
        }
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
        return trackedAgentAction(clearsDnsAllowance = true) { navigateInternal(rawUrl, allowPrivateNetwork) }
    }

    private suspend fun navigateInternal(rawUrl: String, allowPrivateNetwork: Boolean = false): Result<String?> {
        chargeAction()?.let { return Result.failure(it) }
        val url = normalizeUrl(rawUrl)
            ?: return Result.failure(BrowserError.NavigationBlocked(rawUrl, "empty or unusable address"))
        gate(url, allowPrivateNetwork)?.let { return Result.failure(it) }
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull()
        if (!allowPrivateNetwork && host != null && !isLiteralIpHost(host)) {
            // Pre-resolve before navigating: a public name answering with
            // a LAN/loopback address (rebinding) is refused up front, and
            // the verdict warms the cache the redirect recheck uses.
            val verdict = withTimeoutOrNull(DNS_TIMEOUT_MS) {
                withContext(Dispatchers.IO) { dnsVerdict(host) }
            }
            if (verdict != true) {
                return Result.failure(
                    BrowserError.NavigationBlocked(
                        url,
                        if (verdict == false) {
                            "$host resolves to a private/local address"
                        } else {
                            "could not verify where $host resolves; not opening it"
                        },
                    )
                )
            }
        }
        allowPrivateCurrent = allowPrivateNetwork && needsPrivateAllowance(url)
        if (allowPrivateNetwork && host != null) userDnsAllowanceHost = host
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
        // The user typed this host themselves: if it resolves non-global
        // (split-DNS intranet) that is their explicit choice for this
        // host/navigation. Redirects elsewhere are still re-checked, and
        // agent perception of the page stays blocked (gateCurrentPage).
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull()
        userDnsAllowanceHost = null
        if (host != null && !isLiteralIpHost(host) && !allowPrivateCurrent) {
            val verdict = withTimeoutOrNull(DNS_TIMEOUT_MS) {
                withContext(Dispatchers.IO) { dnsVerdict(host) }
            }
            if (verdict != true) userDnsAllowanceHost = host
        }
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
        return trackedAgentAction(clearsDnsAllowance = true) { backInternal() }
    }

    private suspend fun backInternal(): Result<String?> {
        chargeAction()?.let { return Result.failure(it) }
        return historyMove(back = true)
    }

    suspend fun forward(): Result<String?> {
        return trackedAgentAction(clearsDnsAllowance = true) { forwardInternal() }
    }

    private suspend fun forwardInternal(): Result<String?> {
        chargeAction()?.let { return Result.failure(it) }
        return historyMove(back = false)
    }

    suspend fun reload(): Result<String?> {
        return trackedAgentAction(clearsDnsAllowance = true) { reloadInternal() }
    }

    private suspend fun reloadInternal(): Result<String?> {
        chargeAction()?.let { return Result.failure(it) }
        val current = withContext(Dispatchers.Main) { webView.url }
        if (current != null) {
            dnsGate(current)?.let { return Result.failure(it) }
        }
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

    private suspend fun historyMove(back: Boolean): Result<String?> {
        // Pre-resolve the history target (agent navigation): refuse to
        // land on a name that now resolves onto the LAN.
        val target = withContext(Dispatchers.Main) {
            val can = if (back) webView.canGoBack() else webView.canGoForward()
            if (!can) {
                null
            } else {
                val list = webView.copyBackForwardList()
                val idx = list.currentIndex + if (back) -1 else 1
                if (idx in 0 until list.size) list.getItemAtIndex(idx)?.url else null
            }
        }
        if (target != null) dnsGate(target)?.let { return Result.failure(it) }
        return historyMoveMain(back)
    }

    private suspend fun historyMoveMain(back: Boolean): Result<String?> = withContext(Dispatchers.Main) {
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
        return trackedAgentAction { snapshotInternal() }
    }

    private suspend fun snapshotInternal(): Result<Snapshot> {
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
        return trackedAgentAction { readTextInternal() }
    }

    private suspend fun readTextInternal(): Result<String> {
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
        return trackedAgentAction { screenshotInternal() }
    }

    private suspend fun screenshotInternal(): Result<Bitmap> {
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
        return trackedAgentAction(clearsDnsAllowance = true) { clickInternal(ref) }
    }

    private suspend fun clickInternal(ref: String): Result<String> {
        chargeAction()?.let { return Result.failure(it) }
        if (!REF_PATTERN.matches(ref)) {
            return Result.failure(BrowserError.ElementNotFound(ref))
        }
        if (snapshotGeneration != generation) {
            return Result.failure(BrowserError.StaleRef(ref))
        }
        val gen = generation
        val probe = probeElement(ref).getOrElse { return Result.failure(it) }
        // Non-web link targets are never agent-clicked (the WebViewClient
        // would refuse them anyway); the user taps those themselves.
        val hrefScheme = probe.href.substringBefore(':', "").lowercase()
        if (probe.tag == "a" && hrefScheme.isNotEmpty() &&
            hrefScheme !in setOf("http", "https", "about", "data", "blob")
        ) {
            return Result.failure(
                BrowserError.PageError(
                    "Ref $ref is a $hrefScheme: link; the agent does not open other apps. " +
                        "Ask the user to tap it themselves."
                )
            )
        }
        val confirmReason = clickConfirmationReason(probe)
        if (confirmReason != null) {
            val label = probe.displayLabel.ifBlank { ref }
            val approved = confirmWithUser(
                ConfirmationRequest(
                    title = "Confirm this click?",
                    message = "The agent wants to click “$label” — this will $confirmReason." +
                        destinationNote(probe) +
                        if (probe.formHasPassword || probe.formHasPayment) {
                            " The form contains password/payment fields."
                        } else {
                            ""
                        },
                    confirmLabel = "Click it",
                )
            )
            if (!approved) {
                return Result.failure(BrowserError.ConfirmationDeclined("click “$label”"))
            }
            if (paused) return Result.failure(BrowserError.Paused())
            if (generation != gen) return Result.failure(BrowserError.StaleRef(ref))
        }
        val js = JS_CLICK
            .replace("__FP__", quoteJs(probe.fingerprint))
            .replace("__REF__", quoteJs(ref))
        val reply = evalFixed(js)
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
        return trackedAgentAction(clearsDnsAllowance = true) { typeInternal(ref, text, submit) }
    }

    private suspend fun typeInternal(ref: String?, text: String, submit: Boolean = false): Result<String> {
        chargeAction()?.let { return Result.failure(it) }
        if (ref != null) {
            if (!REF_PATTERN.matches(ref)) return Result.failure(BrowserError.ElementNotFound(ref))
            if (snapshotGeneration != generation) return Result.failure(BrowserError.StaleRef(ref))
        }
        val gen = generation
        val probe = probeElement(ref).getOrElse { return Result.failure(it) }
        sensitiveFieldReason(probe)?.let { reason ->
            return Result.failure(
                BrowserError.PageError(
                    "Refusing to type into a sensitive field ($reason); " +
                        "the user must enter it themselves (Take over)."
                )
            )
        }
        if (looksLikeCardNumber(text)) {
            return Result.failure(
                BrowserError.PageError(
                    "Refusing to type what looks like a payment card number; " +
                        "the user must enter it themselves (Take over)."
                )
            )
        }
        if (submit) {
            // Confirmation gate before submit — asked before typing, so a
            // "no" leaves the page exactly as it was.
            val label = probe.displayLabel.ifBlank { ref ?: "the focused field" }
            val approved = confirmWithUser(
                ConfirmationRequest(
                    title = "Submit this form?",
                    message = "The agent wants to type into “$label” and submit the form." +
                        destinationNote(probe) +
                        if (probe.formHasPassword || probe.formHasPayment) {
                            " The form contains password/payment fields, so submitting " +
                                "may sign in or pay with what is already filled in."
                        } else {
                            ""
                        },
                    confirmLabel = "Submit",
                )
            )
            if (!approved) {
                return Result.failure(BrowserError.ConfirmationDeclined("submit the form"))
            }
            if (paused) return Result.failure(BrowserError.Paused())
            if (generation != gen) {
                return Result.failure(BrowserError.StaleRef(ref ?: "focused field"))
            }
        }
        // __TEXT__ last: typed text may itself contain a placeholder-looking string.
        // __FP__ before __TEXT__ for the same reason.
        val js = JS_TYPE
            .replace("__REF__", if (ref == null) "null" else quoteJs(ref))
            .replace("__SUBMIT__", if (submit) "true" else "false")
            .replace("__FP__", quoteJs(probe.fingerprint))
            .replace("__TEXT__", quoteJs(text))
        val reply = evalFixed(js)
            .getOrElse { return Result.failure(it) }
            ?: return Result.failure(BrowserError.PageError("Typing failed (page not ready?)."))
        val result = interpretReply(reply, ref ?: "focused field")
        if (result.isSuccess && submit) delay(SETTLE_MS)
        return result
    }

    /** Agent DNS gate for an already-known URL; null = may proceed. */
    private suspend fun dnsGate(url: String): BrowserError.NavigationBlocked? {
        if (url == "about:blank") return null
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull() ?: return null
        if (isLiteralIpHost(host) || isPrivateHost(host)) return null // literal gate handles it
        val verdict = withTimeoutOrNull(DNS_TIMEOUT_MS) {
            withContext(Dispatchers.IO) { dnsVerdict(host) }
        }
        return if (verdict == true) {
            null
        } else {
            BrowserError.NavigationBlocked(
                url,
                if (verdict == false) {
                    "$host resolves to a private/local address"
                } else {
                    "could not verify where $host resolves; not opening it"
                },
            )
        }
    }

    /** Probe one element (fixed JS) before acting on it. */
    private suspend fun probeElement(ref: String?): Result<ElementProbe> {
        val js = JS_PROBE.replace(
            "__REF__",
            if (ref == null) "null" else quoteJs(ref),
        )
        val reply = evalFixed(js).getOrElse { return Result.failure(it) }
            ?: return Result.failure(BrowserError.PageError("Could not inspect the element (page not ready?)."))
        if (reply == "notfound") {
            return Result.failure(BrowserError.ElementNotFound(ref ?: "focused field"))
        }
        if (reply.startsWith("err")) {
            return Result.failure(
                BrowserError.PageError(reply.removePrefix("err").trim().ifEmpty { "Could not inspect the element." })
            )
        }
        return Result.success(ElementProbe.parse(reply))
    }

    private fun destinationNote(probe: ElementProbe): String {
        val dest = probe.formAction.ifBlank { probe.href }
        if (dest.isBlank()) return ""
        val uri = runCatching { Uri.parse(dest) }.getOrNull()
        val host = uri?.host ?: return ""
        val path = uri.path?.takeIf { it.isNotBlank() && it != "/" } ?: ""
        return " Destination: $host$path."
    }

    private fun interpretReply(reply: String, ref: String): Result<String> = when {
        reply.startsWith("ok") -> Result.success(reply.removePrefix("ok").trim().ifEmpty { "done" })
        reply.startsWith("notfound") -> Result.failure(BrowserError.ElementNotFound(ref))
        reply.startsWith("covered") -> Result.failure(
            BrowserError.PageError("Element $ref is covered by another element (${reply.removePrefix("covered").trim()}); not clicked.")
        )
        else -> Result.failure(BrowserError.PageError(reply.removePrefix("err").trim().ifEmpty { "Action failed." }))
    }

    /**
     * Pause rendering/timers when the tab is hidden; resume when shown.
     * Never pauses mid agent action: if one is in flight the pause is
     * deferred until it finishes (see [trackedAgentAction]), so a
     * background agent turn keeps a live page even with the app minimised.
     */
    fun onHidden() {
        hidden = true
        if (activeAgentActions.get() == 0 && !destroyed) webView.onPause()
    }

    fun onShown() {
        hidden = false
        if (!destroyed) webView.onResume()
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        scope.cancel() // pending dialogs/downloads/choosers answer "no"
        resumeWaiters(null)
        onUrlChanged = null
        onPageFinished = null
        onError = null
        onProgress = null
        confirmer = null
        jsDialogHandler = null
        fileChooserHandler = null
        onWebViewReplaced = null
        onPausedChanged = null
        webView.stopLoading()
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = null
        webView.setDownloadListener(null)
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
        // A page under the user's LAN/split-DNS allowance is theirs alone:
        // the agent neither reads nor drives it, even when its hostname
        // looks public but resolves private.
        if (allowPrivateCurrent) {
            return BrowserError.NavigationBlocked(
                url,
                "this is a private/local page the user opened; agent access is blocked",
            )
        }
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull()
        if (host != null && cachedDnsVerdict(host) == false) {
            return BrowserError.NavigationBlocked(
                url,
                "$host resolves to a private/local address; agent access is blocked",
            )
        }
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

    /**
     * Raw attributes of one element, extracted by fixed JS ([JS_PROBE]).
     * All judgement (sensitive? needs confirmation?) is Kotlin-side in
     * [sensitiveFieldReason] / [clickConfirmationReason] so it is
     * unit-testable and cannot be talked around by page script.
     */
    internal class ElementProbe(private val f: Map<String, String>) {
        val fingerprint: String get() = f["fp"] ?: ""
        val tag: String get() = (f["tag"] ?: "").lowercase()
        val type: String get() = (f["type"] ?: "").lowercase()
        val role: String get() = (f["role"] ?: "").lowercase()
        val name: String get() = f["name"] ?: ""
        val id: String get() = f["id"] ?: ""
        val aria: String get() = f["aria"] ?: ""
        val label: String get() = f["label"] ?: ""
        val placeholder: String get() = f["placeholder"] ?: ""
        val title: String get() = f["title"] ?: ""
        val autocomplete: String get() = (f["autocomplete"] ?: "").lowercase()
        val inputmode: String get() = (f["inputmode"] ?: "").lowercase()
        val contentEditable: Boolean get() = f["editable"] == "1"
        val className: String get() = f["class"] ?: ""
        val dataAttrs: String get() = f["data"] ?: ""
        val href: String get() = f["href"] ?: ""
        val download: Boolean get() = f["download"] == "1"
        val wrapsFile: Boolean get() = f["wrapsFile"] == "1"
        val labelForType: String get() = (f["labelForType"] ?: "").lowercase()
        val maxlength: Int? get() = f["maxlength"]?.toIntOrNull()
        val pattern: String get() = f["pattern"] ?: ""
        val formPresent: Boolean get() = f["form"] == "1"
        val formAction: String get() = f["formAction"] ?: ""
        val formMethod: String get() = (f["formMethod"] ?: "").lowercase()
        val displayLabel: String
            get() = listOf(label, aria, title, placeholder, name)
                .firstOrNull { it.isNotBlank() }?.take(80) ?: ""

        /** Descriptors of every field in the enclosing form (may be empty). */
        val formFields: List<List<String>>
            get() = (f["formFields"] ?: "")
                .split('\u0002')
                .filter { it.isNotBlank() }
                .map { it.split('\u0003') }

        val formHasPassword: Boolean
            get() = formFields.any { it.getOrNull(0)?.lowercase() == "password" }

        val formHasPayment: Boolean
            get() = formFields.any { isPaymentFieldDescriptor(it) }

        /** A submit control: explicit, or a <button> with no/invalid type in a form. */
        val isSubmit: Boolean
            get() = when {
                tag == "input" && (type == "submit" || type == "image") -> true
                tag == "button" && formPresent &&
                    type !in setOf("button", "reset", "menu") -> true
                else -> false
            }

        companion object {
            fun parse(reply: String): ElementProbe {
                val map = mutableMapOf<String, String>()
                for (line in reply.split('\n')) {
                    val idx = line.indexOf('\u0001')
                    if (idx > 0) map[line.substring(0, idx)] = line.substring(idx + 1)
                }
                return ElementProbe(map)
            }

            /** For tests / direct construction. */
            fun of(fields: Map<String, String>): ElementProbe = ElementProbe(fields)
        }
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
        private const val CONFIRM_TIMEOUT_MS = 120_000L
        private const val FILE_CHOOSER_TIMEOUT_MS = 180_000L
        private const val DNS_TIMEOUT_MS = 6_000L
        private const val CRASH_LOOP_WINDOW_MS = 60_000L
        private const val MAX_DIALOG_CHARS = 2_000
        private const val DNS_CACHE_TTL_MS = 60_000L
        private const val DNS_UNKNOWN_TTL_MS = 5_000L


        // ------------------------------------------------------ sensitive fields / clicks

        /** Split camelCase + separators so cardNumber / card_number / "Card number" match alike. */
        private fun normaliseWords(raw: String): List<String> =
            raw.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
                .lowercase()
                .split(Regex("[^a-z0-9]+"))
                .filter { it.isNotEmpty() }

        private val SENSITIVE_COMPACT = listOf(
            "password", "passwd", "passphrase", "passcode", "onetimecode",
            "verificationcode", "securitycode", "confirmationcode",
            "cardnumber", "creditcard", "debitcard", "cardholder",
            "cardexpiry", "expirydate", "expirationdate",
            "bankaccount", "accountnumber", "routingnumber", "sortcode",
            "privatekey", "apikey", "secretkey", "accesstoken",
            "refreshtoken", "socialsecurity", "nationalid",
            "passportnumber", "paymentpin", "transactionpin", "mpin",
        )
        private val SENSITIVE_TOKENS = setOf(
            "pin", "otp", "cvv", "cvc", "cvn", "ssn", "iban", "swift",
            "pwd", "secret", "token", "password",
        )
        private val PAYMENT_COMPACT = listOf(
            "cardnumber", "creditcard", "debitcard", "cardexpiry",
            "expirydate", "bankaccount", "accountnumber", "routingnumber",
        )
        private val PAYMENT_TOKENS = setOf("cvv", "cvc", "cvn", "iban", "card")

        private fun haystackSensitive(parts: List<String>): Boolean {
            val words = parts.flatMap { normaliseWords(it) }
            if (words.any { it in SENSITIVE_TOKENS }) return true
            val compact = words.joinToString("")
            return SENSITIVE_COMPACT.any { it in compact }
        }

        private fun haystackPayment(parts: List<String>): Boolean {
            val words = parts.flatMap { normaliseWords(it) }
            if (words.any { it in PAYMENT_TOKENS }) return true
            val compact = words.joinToString("")
            return PAYMENT_COMPACT.any { it in compact }
        }

        /** Form-field descriptor: type, name, id, autocomplete, aria, inputmode. */
        internal fun isPaymentFieldDescriptor(d: List<String>): Boolean {
            val autocomplete = (d.getOrNull(3) ?: "").lowercase()
            if (autocomplete.split(Regex("\\s+")).any {
                    it.startsWith("cc-") || it == "one-time-code" ||
                        it == "transaction-amount" || it == "transaction-currency"
                }
            ) return true
            return haystackPayment(
                listOf(d.getOrNull(1) ?: "", d.getOrNull(2) ?: "", d.getOrNull(4) ?: "")
            )
        }

        /**
         * Why the agent must not type into this field, or null if it may.
         * Broad by design (audit): type/autocomplete, name/id/aria/label/
         * placeholder/title/class/data-* wording, inputmode+maxlength/
         * pattern, contenteditable labelling, and numeric fields inside a
         * form that holds a password/payment field. A plain username/email
         * field in a login/checkout form stays typeable — submitting that
         * form is what gets the confirmation gate.
         */
        internal fun sensitiveFieldReason(probe: ElementProbe): String? {
            if (probe.type == "password") return "password field"
            val acTokens = probe.autocomplete.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (acTokens.any {
                    it == "current-password" || it == "new-password" ||
                        it == "one-time-code" || it.startsWith("cc-") ||
                        it == "transaction-amount"
                }
            ) return "autocomplete=${probe.autocomplete}"
            val parts = listOf(
                probe.name, probe.id, probe.aria, probe.label,
                probe.placeholder, probe.title, probe.className, probe.dataAttrs,
            )
            if (haystackSensitive(parts)) {
                return if (probe.contentEditable) {
                    "contenteditable labelled as a password/OTP/payment/secret field"
                } else {
                    "field name/label indicates password/OTP/payment/secret"
                }
            }
            val numericMode = probe.inputmode in setOf("numeric", "decimal") ||
                probe.type in setOf("tel", "number")
            val formSensitive = probe.formHasPassword || probe.formHasPayment
            if (numericMode && formSensitive) {
                return "numeric field inside a password/payment form"
            }
            if (probe.inputmode in setOf("numeric", "decimal")) {
                val max = probe.maxlength
                if (max != null && max in 3..8) {
                    return "short numeric code field (inputmode=${probe.inputmode}, maxlength=$max)"
                }
                if (probe.pattern.isNotBlank() &&
                    Regex("""\[0-9\]|\\d""").containsMatchIn(probe.pattern)
                ) {
                    return "numeric-pattern code field"
                }
            }
            return null
        }

        private val SENSITIVE_CLICK_PHRASES = listOf(
            // English consequential verbs (word-boundary matched below).
            "pay", "pay now", "payment", "buy", "buy now", "purchase",
            "checkout", "check out", "place order", "order now",
            "confirm order", "complete order", "delete", "remove account",
            "delete account", "cancel subscription", "unsubscribe",
            "transfer", "send money", "withdraw", "deposit", "subscribe",
            "authorize", "authorise", "approve", "allow access",
            "grant access", "confirm", "submit", "send", "post",
            "publish", "book now", "reserve", "donate", "upgrade",
            "activate", "deactivate", "close account", "erase",
            // Bengali equivalents (owner's language first in the UI).
            "পেমেন্ট", "কিনুন", "অর্ডার করুন", "মুছুন", "পাঠান",
            "নিশ্চিত করুন", "সাবস্ক্রাইব", "টাকা পাঠান", "জমা দিন",
        )
        private val SIGN_IN_PHRASES = listOf(
            "sign in", "log in", "login", "signin", "লগইন", "সাইন ইন",
        )

        /**
         * Why this click needs the user's confirmation, or null. Covers
         * form submits, sensitive-labelled controls, file-upload triggers,
         * downloads, and buttons inside password/payment forms. A plain
         * "Sign in" *link* (navigation only) is not gated; a sign-in
         * submit/button is.
         */
        internal fun clickConfirmationReason(probe: ElementProbe): String? {
            if (probe.isSubmit) {
                return if (probe.formMethod == "post") {
                    "submit a form (POST)"
                } else {
                    "submit a form"
                }
            }
            if (probe.type == "file" || probe.wrapsFile || probe.labelForType == "file") {
                return "open a file-upload picker"
            }
            if (probe.download) return "download a file"
            val labelText = listOf(probe.label, probe.aria, probe.title)
                .joinToString(" ").lowercase().trim()
            fun matches(phrases: List<String>): String? = phrases.firstOrNull { phrase ->
                if (phrase.any { it.code > 127 }) {
                    phrase in labelText
                } else {
                    Regex("(^|[^a-z])" + Regex.escape(phrase) + "([^a-z]|$)")
                        .containsMatchIn(labelText)
                }
            }
            matches(SENSITIVE_CLICK_PHRASES)?.let {
                return "perform a consequential action (“$it”)"
            }
            val isButtonLike = probe.tag == "button" ||
                probe.role == "button" ||
                (probe.tag == "input" && probe.type in setOf("button", "submit", "image"))
            if (isButtonLike && matches(SIGN_IN_PHRASES) != null) {
                return "sign in"
            }
            if (isButtonLike && (probe.formHasPassword || probe.formHasPayment)) {
                return "act inside a password/payment form"
            }
            if (probe.tag == "a" && probe.href.isNotBlank()) {
                val scheme = probe.href.substringBefore(':', "").lowercase()
                if (scheme == "data" || scheme == "blob") return "download a file"
            }
            return null
        }

        /** Luhn-valid 13–19 digit sequence: treat as a card number wherever it is typed. */
        internal fun looksLikeCardNumber(text: String): Boolean {
            val digits = text.replace(Regex("[\\s-]"), "")
            if (digits.length !in 13..19 || !digits.all { it.isDigit() }) return false
            var sum = 0
            var double = false
            for (i in digits.length - 1 downTo 0) {
                var d = digits[i] - '0'
                if (double) {
                    d *= 2
                    if (d > 9) d -= 9
                }
                sum += d
                double = !double
            }
            return sum % 10 == 0
        }

        // ------------------------------------------------------ DNS verdicts

        private class DnsEntry(val atMs: Long, val verdict: Boolean?)

        private val dnsCache = ConcurrentHashMap<String, DnsEntry>()

        internal fun isLiteralIpHost(host: String): Boolean =
            host.contains(':') || parseIpv4(host.trim('[', ']')) != null

        /** Cached verdict only (no resolving): true global, false non-global, null unknown/stale. */
        internal fun cachedDnsVerdict(host: String): Boolean? {
            val entry = dnsCache[host.lowercase()] ?: return null
            val ttl = if (entry.verdict == null) DNS_UNKNOWN_TTL_MS else DNS_CACHE_TTL_MS
            return if (System.currentTimeMillis() - entry.atMs <= ttl) entry.verdict else null
        }

        /**
         * Resolve [host] and judge every answer: true = all global,
         * false = at least one non-global (rebinding/mixed answers are
         * refused whole), null = resolver failure. Blocking — call off
         * the UI thread (shouldInterceptRequest / Dispatchers.IO).
         */
        internal fun dnsVerdict(host: String): Boolean? {
            val key = host.lowercase()
            cachedDnsVerdict(key)?.let { return it }
            val entry = dnsCache[key]
            if (entry != null && entry.verdict == null &&
                System.currentTimeMillis() - entry.atMs <= DNS_UNKNOWN_TTL_MS
            ) return null
            val verdict: Boolean? = try {
                val ascii = runCatching { IDN.toASCII(key) }.getOrDefault(key)
                val addresses = InetAddress.getAllByName(ascii)
                if (addresses.isEmpty()) {
                    null
                } else {
                    addresses.all { isGlobalAddress(it) }
                }
            } catch (e: Exception) {
                null
            }
            dnsCache[key] = DnsEntry(System.currentTimeMillis(), verdict)
            return verdict
        }

        internal fun isGlobalAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isLoopbackAddress ||
                address.isLinkLocalAddress || address.isSiteLocalAddress ||
                address.isMulticastAddress
            ) return false
            return when (address) {
                is Inet4Address -> {
                    val b = address.address
                    val addr = ((b[0].toLong() and 0xFF) shl 24) or
                        ((b[1].toLong() and 0xFF) shl 16) or
                        ((b[2].toLong() and 0xFF) shl 8) or
                        (b[3].toLong() and 0xFF)
                    !isNonGlobalIpv4(addr)
                }
                is Inet6Address -> {
                    val b = address.address
                    if (b.size != 16) {
                        false
                    } else {
                        val groups = IntArray(8) { i ->
                            ((b[2 * i].toInt() and 0xFF) shl 8) or
                                (b[2 * i + 1].toInt() and 0xFF)
                        }
                        !isNonGlobalIpv6Groups(groups)
                    }
                }
                else -> false
            }
        }

        private fun isNonGlobalIpv6Groups(groups: IntArray): Boolean {
            if (groups.all { it == 0 }) return true
            if (groups[0] == 0 && groups[1] == 0 && groups[2] == 0 && groups[3] == 0 &&
                groups[4] == 0 && groups[5] == 0xFFFF
            ) {
                val addr = (groups[6].toLong() shl 16) or groups[7].toLong()
                return isNonGlobalIpv4(addr)
            }
            // 64:ff9b::/96 NAT64 well-known prefix embeds an IPv4 tail.
            if (groups[0] == 0x0064 && groups[1] == 0xFF9B &&
                groups[2] == 0 && groups[3] == 0 && groups[4] == 0 && groups[5] == 0
            ) {
                val addr = (groups[6].toLong() shl 16) or groups[7].toLong()
                return isNonGlobalIpv4(addr)
            }
            val first = groups[0]
            return first in 0xFE80..0xFEBF ||
                first in 0xFC00..0xFDFF ||
                first in 0xFF00..0xFFFF ||
                (first == 0x2001 && groups[1] == 0x0DB8) ||
                (first == 0x0100 && groups[1] in 0x0000..0x00FF) // 100::/64 discard
        }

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
            return isNonGlobalIpv6Groups(groups)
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
                // Mark submits + sensitive fields so the agent knows a
                // click will ask the user, and typing there is refused.
                if(el.tagName==='INPUT'){
                  var ty2=(el.getAttribute('type')||'text').toLowerCase();
                  if(ty2==='submit'||ty2==='image')state+=' submit';
                }
                if(el.tagName==='BUTTON'&&el.form&&
                   ['button','reset','menu'].indexOf((el.getAttribute('type')||'').toLowerCase())<0){
                  state+=' submit';
                }
                var ac2=(el.getAttribute('autocomplete')||'').toLowerCase();
                var hay2=((el.getAttribute('name')||'')+' '+(el.id||'')+' '+
                  (el.getAttribute('aria-label')||'')+' '+(el.getAttribute('placeholder')||'')+' '+
                  (typeof el.className==='string'?el.className:'')).toLowerCase();
                var compact2=hay2.replace(/[^a-z0-9]+/g,'');
                if((el.tagName==='INPUT'&&(el.getAttribute('type')||'').toLowerCase()==='password')||
                   /(^|\s)(current-password|new-password|one-time-code|cc-[a-z-]+)(\s|$)/.test(ac2)||
                   /password|passwd|passcode|onetimecode|verificationcode|securitycode|cardnumber|creditcard|cvv|cvc|bankaccount|privatekey|apikey/.test(compact2)||
                   /(^|[^a-z])(pin|otp|ssn|iban)([^a-z]|$)/.test(hay2)){
                  state+=' sensitive';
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


        // Shared element probe: raw attributes only; judgement is Kotlin-side.
        private val JS_WB_PROBE_FN = """
            function wbClean(v){return (v==null?'':String(v)).replace(/[\u0000-\u001f\u007f]+/g,' ').replace(/\s+/g,' ').trim();}
            function wbAttr(el,n){try{return el.getAttribute?(el.getAttribute(n)||''):'';}catch(e){return '';}}
            function wbLabel(el){
              var v=wbAttr(el,'aria-label');if(v.trim())return v.trim();
              var lb=wbAttr(el,'aria-labelledby');
              if(lb){
                var parts=lb.split(/\s+/).map(function(id){
                  var t=document.getElementById(id);
                  return t?wbClean(t.innerText||t.textContent||''):'';
                }).filter(Boolean);
                if(parts.length)return parts.join(' ');
              }
              if(el.id){
                try{
                  var esc=window.CSS&&CSS.escape?CSS.escape(el.id):el.id.replace(/["\\]/g,'');
                  var lab=document.querySelector('label[for="'+esc+'"]');
                  if(lab&&wbClean(lab.innerText||''))return wbClean(lab.innerText);
                }catch(e){}
              }
              var wrap=el.closest?el.closest('label'):null;
              if(wrap&&wbClean(wrap.innerText||''))return wbClean(wrap.innerText);
              v=wbAttr(el,'placeholder')||wbAttr(el,'title');
              if(v.trim())return v.trim();
              if(el.tagName==='INPUT'){
                var ty=(wbAttr(el,'type')||'').toLowerCase();
                if(ty==='submit'||ty==='button'||ty==='reset'||ty==='image'){
                  v=wbAttr(el,'value')||wbAttr(el,'alt');
                  if(v.trim())return v.trim();
                }
              }
              return wbClean(el.innerText||el.textContent||'').substring(0,120);
            }
            function wbProbe(el){
              var form=el.form||(el.closest?el.closest('form'):null);
              var fields='';
              if(form){
                var fs=form.querySelectorAll('input,select,textarea,[contenteditable]');
                var arr=[];
                for(var i=0;i<fs.length&&i<60;i++){
                  var f=fs[i];
                  arr.push([
                    wbClean(wbAttr(f,'type')),wbClean(wbAttr(f,'name')),
                    wbClean(wbAttr(f,'id')),wbClean(wbAttr(f,'autocomplete')),
                    wbClean(wbAttr(f,'aria-label')),wbClean(wbAttr(f,'inputmode'))
                  ].join('\u0003'));
                }
                fields=arr.join('\u0002');
              }
              var labelForType='';
              if(el.tagName==='LABEL'){
                var ctl=el.control||(el.htmlFor?document.getElementById(el.htmlFor):null);
                if(ctl)labelForType=wbAttr(ctl,'type');
              }
              var wrapsFile=0;
              try{
                if(el.querySelector&&el.querySelector('input[type="file"]'))wrapsFile=1;
                var cl=el.closest?el.closest('label'):null;
                if(cl&&cl.querySelector('input[type="file"]'))wrapsFile=1;
              }catch(e){}
              var o={
                tag:el.tagName.toLowerCase(),
                type:wbAttr(el,'type'),
                role:wbAttr(el,'role'),
                name:wbAttr(el,'name')||el.name||'',
                id:el.id||'',
                aria:wbAttr(el,'aria-label'),
                label:wbLabel(el),
                placeholder:wbAttr(el,'placeholder'),
                title:wbAttr(el,'title'),
                autocomplete:wbAttr(el,'autocomplete'),
                inputmode:wbAttr(el,'inputmode'),
                editable:el.isContentEditable?'1':'0',
                'class':typeof el.className==='string'?el.className:'',
                data:[wbAttr(el,'data-testid'),wbAttr(el,'data-test'),
                      wbAttr(el,'data-field'),wbAttr(el,'data-name'),
                      wbAttr(el,'data-label'),wbAttr(el,'data-type')].join(' '),
                href:el.href||wbAttr(el,'href'),
                download:(el.hasAttribute&&el.hasAttribute('download'))?'1':'0',
                wrapsFile:String(wrapsFile),
                labelForType:labelForType,
                maxlength:wbAttr(el,'maxlength'),
                pattern:wbAttr(el,'pattern'),
                form:form?'1':'0',
                formAction:form?(wbAttr(el,'formaction')||form.action||''):'',
                formMethod:form?(wbAttr(el,'formmethod')||form.method||''):'',
                formFields:fields
              };
              o.fp=[o.tag,o.type,o.name,o.id,o.aria,
                    wbClean(o.label).substring(0,80),o.href,
                    o.formAction,o.formMethod].map(wbClean).join('|');
              return o;
            }
            function wbProbeLines(el){
              var o=wbProbe(el);var out=[];
              for(var k in o){
                out.push(k+'\u0001'+(k==='formFields'?String(o[k]):wbClean(o[k])));
              }
              return out.join('\n');
            }
        """.trimIndent()

        private val JS_PROBE = JS_WB_PROBE_FN + """
            (function(){
              var ref=__REF__;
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
              return wbProbeLines(el);
            })()
        """.trimIndent()

        private val JS_CLICK = JS_WB_PROBE_FN + """
            (function(){
              var ref=__REF__;
              var els=document.querySelectorAll('[data-wb-ref="'+ref+'"]');
              if(!els.length)return 'notfound';
              if(els.length>1)return 'err duplicate ref on page; take a new snapshot';
              var el=els[0];
              if(el.disabled)return 'err element is disabled';
              // The page may have swapped this element while the user was
              // reading a confirmation prompt; act only on what was probed.
              if(wbProbe(el).fp!==__FP__){
                return 'err element changed since it was checked; take a new snapshot';
              }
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

        private val JS_TYPE = JS_WB_PROBE_FN + """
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
              if(wbProbe(el).fp!==__FP__){
                return 'err element changed since it was checked; take a new snapshot';
              }
              var tag=el.tagName;
              var ac=(el.getAttribute&&el.getAttribute('autocomplete')||'').toLowerCase();
              var itype=tag==='INPUT'?(el.getAttribute('type')||'text').toLowerCase():'';
              // Defence in depth: same broad sensitive-field rules as the
              // Kotlin probe judgement, re-checked at typing time.
              var probe=wbProbe(el);
              var hay=(probe.name+' '+probe.id+' '+probe.aria+' '+probe.label+' '+
                probe.placeholder+' '+probe.title+' '+probe['class']+' '+probe.data).toLowerCase();
              var compact=hay.replace(/[^a-z0-9]+/g,'');
              if(itype==='password'||
                 /(^|\s)(current-password|new-password|one-time-code|cc-[a-z-]+|transaction-amount)(\s|$)/.test(ac)||
                 /password|passwd|passcode|onetimecode|verificationcode|securitycode|cardnumber|creditcard|debitcard|cvv|cvc|bankaccount|accountnumber|routingnumber|privatekey|apikey|secretkey|socialsecurity|nationalid/.test(compact)||
                 /(^|[^a-z])(pin|otp|ssn|iban|pwd|secret|token)([^a-z]|$)/.test(hay)){
                return 'err password/OTP/payment/secret fields are never typed into by the agent; the user must enter it';
              }
              var formHasSens=probe.formFields.split('\u0002').some(function(d){
                var f=d.split('\u0003');
                return f[0]==='password'||
                  /(^|\s)(cc-[a-z-]+|one-time-code)(\s|$)/.test((f[3]||'').toLowerCase())||
                  /cardnumber|creditcard|cvv|cvc/.test(
                    ((f[1]||'')+(f[2]||'')+(f[4]||'')).toLowerCase().replace(/[^a-z0-9]+/g,''));
              });
              if(formHasSens&&(probe.inputmode==='numeric'||probe.inputmode==='decimal'||
                 itype==='tel'||itype==='number')){
                return 'err numeric field inside a password/payment form; the user must enter it';
              }
              if((probe.inputmode==='numeric'||probe.inputmode==='decimal')&&
                 probe.maxlength&&+probe.maxlength>=3&&+probe.maxlength<=8){
                return 'err short numeric code field; the user must enter it';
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
