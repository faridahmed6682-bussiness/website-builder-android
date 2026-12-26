package com.farid.websitebuilder.browser

import android.annotation.SuppressLint
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebStorage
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
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.IDN
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.Semaphore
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
 *   javascript:, data: and other schemes are refused; private/LAN/cleartext
 *   targets are hard-refused for the agent, card or no card — the user opens
 *   those themselves ([navigateUser]). Perception
 *   and actions ([snapshot], [readText], [screenshot], [click], [type]) gate
 *   the current page the same way with no private-network allowance, so a
 *   LAN/cleartext page the user opened themselves is never read or driven
 *   by the agent (same rule as agent reload/history moves).
 * - Budget: [MAX_ACTIONS] agent actions per [BUDGET_WINDOW_MS] (site parity:
 *   40 / 10 min). User gestures through the *User methods are not counted.
 * - Takeover: while [paused] is true, agent actions fail fast with
 *   [BrowserError.Paused] (the on-device equivalent of the site's typed 409).
 *   The fragment persists [paused] across process death.
 * - Site approval: none blocks browsing (owner order: no card).
 *   A public https origin the agent opens/reads/drives is
 *   session-allowed automatically. The [AllowedSites] saved list
 *   does not gate this: removing ("revoking") a site only deletes
 *   its saved/session record and neither blocks the agent's next
 *   use of that site nor makes the agent ask — the next action
 *   session-allows it again. Only takeover ([paused]) pauses
 *   agent browsing. Private/cleartext origins never gain a
 *   standing allowance through this path.
 * - Visible cursor: click/type first scroll the target into view,
 *   glide the native [CursorSink] overlay onto it and ripple, then
 *   dispatch; scroll shows a centre swipe gesture. The cursor is
 *   native (a page cannot fake it) and best-effort/time-boxed, so it
 *   can never block or change the action it announces.
 * - No confirmation card blocks navigate/click/type/download
 *   (owner order): submits and sensitive-labelled clicks run at
 *   once, still fingerprint-checked at dispatch so a swapped
 *   target aborts; downloads proceed under the size cap and
 *   per-hop scheme/host/DNS/private validation, with no card
 *   before or after a redirect. One refusal is not a card:
 *   an executable / active-content download
 *   ([isExecutableDownload]: apk/exe/html/svg/zip/...) is
 *   refused outright with a Bengali message, at request time
 *   and again if a redirect lands on such a name/type — a page
 *   must not silently drop a runnable file into Downloads.
 *   The file picker itself is the user's choice, with no card in front of it. Sensitive
 *   fields (password/OTP/payment/secret) are still never typed
 *   into — that is a refusal, not a card.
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
 *   rebinding. A host the user typed themselves is exempt only for that
 *   exact scheme+host+port origin; agent perception of a non-global page
 *   stays blocked (provenance is recorded at load time and perception
 *   re-resolves when the cached verdict is stale). Residual, stated
 *   plainly: page-initiated WebSocket/WebRTC traffic does not pass
 *   shouldInterceptRequest, so a public page may still attempt to speak
 *   to LAN services that do not validate Origin/Host; closing that needs
 *   a network-layer egress filter, which this tab does not have.
 * - Refs from [snapshot] expire on navigation; a stale ref fails instead of
 *   clicking whatever now happens to carry that stamp.
 *
 * All WebView work happens on the main thread; suspend functions switch to it.
 */
class BrowserController(
    initialWebView: WebView,
    private val profileName: String? = null,
) {

    /** True when backed by a dedicated Chromium multi-profile partition. */
    val isIsolatedProfile: Boolean = WebViewProfiles.isIsolatedProfile(profileName)

    private fun cookieManager(): CookieManager =
        WebViewProfiles.cookieManagerFor(if (isIsolatedProfile) profileName else null)

    private fun webStorage(): WebStorage =
        WebViewProfiles.webStorageFor(if (isIsolatedProfile) profileName else null)

    /** Current tab view; replaced in place if the render process dies. */
    var webView: WebView = initialWebView
        private set

    sealed class BrowserError(message: String) : Exception(message) {
        class Paused : BrowserError("The user has taken over the browser; agent actions are paused.")
        class BudgetExhausted(val used: Int, val retryAfterSeconds: Long = 0L) :
            BrowserError(
                "Browser action budget spent ($used/$MAX_ACTIONS per " +
                    "${BUDGET_WINDOW_MS / 60_000} minutes). Stop and summarise; " +
                    "browsing resumes in about ${retryAfterSeconds}s when the " +
                    "window resets (a re-prompt alone does not reset it)."
            )
        class NavigationBlocked(val url: String, reason: String) :
            BrowserError("Navigation blocked for $url: $reason")
        class StaleRef(val ref: String) :
            BrowserError("Ref $ref is stale (page changed since the snapshot). Take a new snapshot.")
        class ElementNotFound(val ref: String) :
            BrowserError("No element with ref $ref on the current page. Take a new snapshot.")
        class PageError(message: String) : BrowserError(message)
    }

    /** The user's answer to "may the agent use this site?" */
    enum class SiteApproval { ALLOW_ONCE, ALWAYS_ALLOW, TAKE_OVER, DENY }

    /** [origin] is the exact normalised site; [action] e.g. "open", "click on". */
    data class SiteApprovalRequest(val origin: String, val action: String)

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
     * Legacy site-approval hook, no longer consulted: browsing must
     * not block on a card, so origins are session-allowed without a
     * prompt. Kept so existing wiring compiles unchanged.
     */
    var siteApprover: (suspend (SiteApprovalRequest) -> SiteApproval)? = null

    /**
     * Persisted saved origins for this account ([AllowedSites]).
     * Consulted only by [isSiteApproved]; it does not gate
     * [ensureSiteApproved], which session-allows public https
     * origins whether or not they are saved.
     */
    var alwaysAllowedSitesProvider: (() -> Collection<String>)? = null

    /**
     * Legacy "always allow" persistence hook. The current gate
     * never invokes it and never prompts; session-allow applies
     * regardless of the saved list.
     */
    var onAlwaysAllowSite: ((String) -> Unit)? = null

    /** Approvals-history recorder: (origin, label, alwaysAllowed). */
    var onApprovalHistory: ((String, String, Boolean) -> Unit)? = null

    /** Native cursor overlay; null = actions run without the visual. */
    var cursor: CursorSink? = null

    /**
     * Public https origins auto-recorded in this tab session
     * (cleared on session close). Removing one via
     * [revokeSiteApproval] does not block its next use: the next
     * agent action records it again without asking.
     */
    private val sessionAllowedSites: MutableSet<String> =
        Collections.synchronizedSet(mutableSetOf())

    /** JS alert/confirm/prompt/beforeunload UI; null = alert acked, rest cancelled. */
    var jsDialogHandler: (suspend (JsDialogRequest) -> JsDialogResult)? = null

    /** File-picker UI; null = chooser cancelled. Return picked URIs or null. */
    var fileChooserHandler: (suspend (FileChooserRequest) -> Array<Uri>?)? = null

    /** Render-process recovery swapped the view; fragment must rebind its ref. */
    var onWebViewReplaced: ((old: WebView, new: WebView) -> Unit)? = null

    /** Takeover toggled; fragment persists it so it survives process death. */
    var onPausedChanged: ((Boolean) -> Unit)? = null

    /** Desktop-site mode (desktop user agent); default OFF. */
    @Volatile var desktopMode: Boolean = false
        private set

    /**
     * Third-party cookies; default OFF (safe). The fragment flips
     * it only from the user's explicit toggle, persisted per uid.
     */
    @Volatile var thirdPartyCookies: Boolean = false
        private set

    /** Device user agent captured before any desktop override. */
    private var defaultUserAgent: String? = null

    /** Open popup/login windows, oldest first. Main thread only. */
    private val popupWindows = mutableListOf<WebView>()

    val popupCount: Int get() = popupWindows.size

    /** Popup stack changed; fragment renders the top window. */
    var onPopupWindowsChanged: ((List<WebView>) -> Unit)? = null

    /** A popup page finished; fragment harvests its sign-in cookies. */
    var onPopupPageFinished: ((String?) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val pageDialogMutex = Mutex()

    /** Serialises agent actions so parallel callers cannot interleave. */
    private val actionMutex = Mutex()

    /** Bounded page-prompt queue: JS dialogs cannot pile up. */
    private val pendingPagePrompts = AtomicInteger(0)

    // Pending page callbacks, answered (cancelled) on destroy so the
    // page is never wedged waiting for a dialog that will not come.
    private val pendingJsResults: MutableSet<JsResult> =
        Collections.synchronizedSet(mutableSetOf())
    private val pendingPromptResults: MutableSet<JsPromptResult> =
        Collections.synchronizedSet(mutableSetOf())
    private val pendingFileCallbacks: MutableSet<ValueCallback<Array<Uri>>> =
        Collections.synchronizedSet(mutableSetOf())

    @Volatile private var generation = 0
    @Volatile private var snapshotGeneration = -1
    @Volatile private var lastMainFrameError: String? = null
    private class LoadWaiter(
        val navId: Long,
        val expectedUrl: String?,
        // (finishedUrl, supersededByUserTap)
        val callback: (String?, Boolean) -> Unit,
    )
    private val loadWaiters = mutableListOf<LoadWaiter>()
    private val navSeq = AtomicLong(0)
    @Volatile private var activeNavId: Long = 0L
    @Volatile private var startedNavId: Long = 0L
    @Volatile private var activeNavExpectedUrl: String? = null
    @Volatile private var userNavDuringActive: Boolean = false

    /**
     * Exact origin (scheme+host+port) the user themselves opened that
     * needs a LAN/cleartext/nonstandard-port allowance. Requests to any
     * other private/cleartext origin are blocked even while this page is
     * open; the allowance ends on main-frame navigation away from it.
     */
    @Volatile private var privateAllowance: Origin? = null

    /**
     * Exact origin the user typed/tapped whose DNS answer is
     * non-global (split-DNS intranet). Exempts only that origin;
     * redirects/subresources to other origins are re-checked.
     */
    @Volatile private var dnsAllowance: Origin? = null

    /**
     * False until the fragment finishes restoring this account's saved
     * sign-ins into the jar (or after a failed restore / account switch).
     * Agent actions and user navigation are refused while false, so no
     * page can load — or be harvested — with the previous account's
     * cookies still in the jar.
     */
    @Volatile var sessionReady: Boolean = false
        private set

    /**
     * True only when restoring saved sign-ins FAILED (jar clear
     * unconfirmed), as opposed to still pending. Waiters fail fast
     * with an honest message instead of polling to the timeout;
     * browsing stays paused either way until a successful restore.
     */
    @Volatile private var sessionRestoreFailed: Boolean = false

    fun setSessionRestoreFailed(failed: Boolean) {
        sessionRestoreFailed = failed
    }

    /**
     * Fragment hook: re-run a FAILED sign-in restore once, on
     * behalf of a waiting agent/user navigation, so browsing
     * recovers without the user having to tap Go. Returns true
     * when the session is ready afterwards. The fragment owns
     * the vault/generation; the controller only asks.
     */
    @Volatile var onRestoreRetryRequested: (suspend () -> Boolean)? = null

    /**
     * True while the fragment session is CLOSED (account-switch
     * prepare / view destroyed): waiters fail fast instead of
     * polling to the timeout and then executing in a resumed
     * session. Cleared when the fragment leaves CLOSED.
     */
    @Volatile private var sessionClosed: Boolean = false

    fun setSessionClosed(closed: Boolean) {
        sessionClosed = closed
    }

    /**
     * Bumped whenever the session closes/reopens or the tab is
     * blanked. Page-triggered prompts (download/file-chooser/JS
     * dialog) capture it at request time and re-check after every
     * prompt await, so a prompt left open across an account
     * switch cannot capture the next account's cookies or answer a
     * replaced page (audit M8).
     */
    private val sessionEpoch = AtomicLong(0)

    fun setSessionReady(ready: Boolean) {
        if (ready) sessionRestoreFailed = false
        if (sessionReady != ready) {
            sessionReady = ready
            sessionEpoch.incrementAndGet()
            if (!ready) {
                // Account switch / clear: "allow once" was this
                // account's answer, and the cursor must not linger
                // over the next account's page.
                sessionAllowedSites.clear()
                cursor?.hide()
            }
        }
    }

    /** True when a prompt captured at [epoch] may still act. */
    private fun sessionEpochCurrent(epoch: Long): Boolean =
        sessionEpochCurrent(epoch, sessionEpoch.get(), sessionReady, destroyed)

    /**
     * One-shot allowance for the exact URL about to load, promoted to
     * [privateAllowance]/[dnsAllowance] only when that main-frame load
     * actually starts (intercept / shouldOverride / onPageStarted).
     * Granting the allowance before the load — while the previous page
     * is still alive through a DNS wait — would
     * let that page's timers/fetch reach the LAN origin first.
     */
    private class PendingAllowance(
        val url: String,
        val origin: Origin,
        val private: Boolean,
        val dns: Boolean,
        val expiresAtMs: Long,
    )

    @Volatile private var pendingAllowance: PendingAllowance? = null

    /** Promote a pending allowance if this main-frame URL is its target. */
    private fun promotePendingAllowance(url: String?) {
        val pending = pendingAllowance ?: return
        if (System.currentTimeMillis() > pending.expiresAtMs) {
            pendingAllowance = null
            return
        }
        // Compare normalised components: Chromium canonicalises the URL
        // (trailing slash, host case, default port) between loadUrl and
        // the request callbacks, so a raw string match would miss. Path
        // and query must still match exactly, so the previous page
        // cannot promote the allowance with its own request to a
        // different path on that origin.
        if (url == null || !pendingMatches(pending.url, url)) return
        pendingAllowance = null
        if (pending.private) privateAllowance = pending.origin
        if (pending.dns) dnsAllowance = pending.origin
    }

    private fun pendingMatches(pendingUrl: String, url: String): Boolean {
        val a = runCatching { Uri.parse(pendingUrl) }.getOrNull() ?: return false
        val b = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        return originOf(a) == originOf(b) &&
            (a.path?.ifEmpty { "/" } ?: "/") == (b.path?.ifEmpty { "/" } ?: "/") &&
            (a.query ?: "") == (b.query ?: "")
    }

    private fun armPendingAllowance(
        url: String,
        origin: Origin?,
        private: Boolean,
        dns: Boolean,
    ) {
        pendingAllowance = if (origin != null && (private || dns)) {
            PendingAllowance(
                url, origin, private, dns,
                System.currentTimeMillis() + PENDING_ALLOWANCE_TTL_MS,
            )
        } else {
            null
        }
        // The previous page keeps no allowance into the new load unless
        // it is the same origin being reloaded.
        if (privateAllowance != origin) privateAllowance = null
        if (dnsAllowance != origin) dnsAllowance = null
    }

    /**
     * Provenance of the page currently open when it is private or
     * DNS-non-global: agent perception/actions stay blocked for this
     * origin until a different, verified-public page finishes loading.
     * Unlike the allowances this is never cleared by an agent action
     * starting, and it does not depend on the DNS cache still being warm.
     */
    @Volatile private var agentBlockedOrigin: Origin? = null

    /** Origins the user opened themselves, for Back/Forward/Reload. */
    private val userOpenedOrigins: MutableSet<Origin> =
        Collections.synchronizedSet(linkedSetOf())

    @Volatile private var lastKnownUrl: String? = null

    // Main-thread-safe mirror of the live page state (audit H1):
    // WebView getters throw off the UI thread, and account-switch
    // prepare/resume run on IO. Callbacks on the main thread keep
    // these fresh; the public getters below read live (and refresh
    // the mirror) on the main thread and serve the mirror elsewhere.
    @Volatile private var cachedUrl: String? = null
    @Volatile private var cachedTitle: String? = null
    @Volatile private var cachedCanGoBack: Boolean = false
    @Volatile private var cachedCanGoForward: Boolean = false
    @Volatile private var lastCrashUrl: String? = null
    @Volatile private var lastCrashAtMs = 0L

    // WebView pause deferral: fragment onPause must not freeze JS/timers
    // mid agent action (eval/load would stall or time out).
    private val activeAgentActions = AtomicInteger(0)
    @Volatile private var hidden = false

    @Volatile private var destroyed = false

    /** At most [MAX_CONCURRENT_DOWNLOADS] approved downloads at once. */
    private val downloadSlots = Semaphore(MAX_CONCURRENT_DOWNLOADS)

    /** Per-origin cooldown + per-session aggregate download cap. */
    private val downloadGuard = DownloadGuard()
    private val activeDownloadConnections: MutableSet<HttpURLConnection> =
        Collections.synchronizedSet(mutableSetOf())

    private val budgetLock = Any()
    private var budgetUsed = 0
    private var budgetWindowStartMs = 0L

    val actionsUsed: Int
        get() = synchronized(budgetLock) {
            // Report the same expired-window view actionsRemaining
            // does, instead of a stale spent count.
            val expired = budgetWindowStartMs == 0L ||
                System.currentTimeMillis() - budgetWindowStartMs > BUDGET_WINDOW_MS
            if (expired) 0 else budgetUsed
        }
    val actionsRemaining: Int
        get() = synchronized(budgetLock) {
            val expired = budgetWindowStartMs == 0L ||
                System.currentTimeMillis() - budgetWindowStartMs > BUDGET_WINDOW_MS
            if (expired) MAX_ACTIONS else (MAX_ACTIONS - budgetUsed).coerceAtLeast(0)
        }
    /** Current page URL; safe from any thread (see cached mirror). */
    val currentUrl: String?
        get() {
            if (!destroyed && Looper.myLooper() == Looper.getMainLooper()) {
                runCatching { webView.url }.onSuccess {
                    cachedUrl = it
                    return it
                }
            }
            return cachedUrl
        }

    /** Current page title; safe from any thread (see cached mirror). */
    val currentTitle: String?
        get() {
            if (!destroyed && Looper.myLooper() == Looper.getMainLooper()) {
                runCatching { webView.title }.onSuccess {
                    cachedTitle = it
                    return it
                }
            }
            return cachedTitle
        }

    /** History availability; safe from any thread (see cached mirror). */
    val canGoBack: Boolean
        get() {
            if (!destroyed && Looper.myLooper() == Looper.getMainLooper()) {
                runCatching { webView.canGoBack() }.onSuccess {
                    cachedCanGoBack = it
                    return it
                }
            }
            return cachedCanGoBack
        }

    val canGoForward: Boolean
        get() {
            if (!destroyed && Looper.myLooper() == Looper.getMainLooper()) {
                runCatching { webView.canGoForward() }.onSuccess {
                    cachedCanGoForward = it
                    return it
                }
            }
            return cachedCanGoForward
        }

    /** Refresh the cached mirror from the live view. Main thread only. */
    private fun refreshCachedPageState(view: WebView = webView, url: String? = null) {
        runCatching {
            cachedUrl = url ?: view.url
            cachedTitle = view.title
            cachedCanGoBack = view.canGoBack()
            cachedCanGoForward = view.canGoForward()
        }
    }

    /** Refresh only the cached history flags. Main thread only. */
    private fun refreshCachedHistory(view: WebView = webView) {
        runCatching {
            cachedCanGoBack = view.canGoBack()
            cachedCanGoForward = view.canGoForward()
        }
    }

    init {
        configureWebView()
    }

    private fun originOf(uri: Uri): Origin? {
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        return originParts(scheme, host, uri.port)
    }

    private fun originOfUrl(url: String?): Origin? =
        url?.let { runCatching { Uri.parse(it) }.getOrNull() }?.let { originOf(it) }

    private fun rememberUserOrigin(origin: Origin) {
        synchronized(userOpenedOrigins) {
            userOpenedOrigins.add(origin)
            while (userOpenedOrigins.size > MAX_USER_ORIGINS) {
                userOpenedOrigins.remove(userOpenedOrigins.first())
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun applySettings(view: WebView) {
        with(view.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = false
            @Suppress("DEPRECATION")
            setSaveFormData(false)
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
            useWideViewPort = true
            loadWithOverviewMode = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
            // Popup/login windows are supported, but every
            // onCreateWindow is gated (BrowserViewOptions): a real
            // user gesture or an in-flight agent action only, capped,
            // and the popup gets the same private/DNS/download fence
            // as the main tab (stricter: no private allowance at all).
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            if (defaultUserAgent == null) {
                defaultUserAgent = userAgentString
            }
            BrowserViewOptions.userAgent(desktopMode, defaultUserAgent)
                ?.let { userAgentString = it }
        }
        view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    }

    private fun configureWebView() {
        applySettings(webView)
        cookieManager().setAcceptCookie(true)
        applyThirdPartyCookies()
        webView.webChromeClient = makeChromeClient(isPopup = false)
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
            onDownloadRequested(url, userAgent, contentDisposition, mimeType, contentLength)
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                // Let http(s)/about load in place. Anything else (tel:, intent:,
                // app deep links, file:, javascript:, data:) is refused here so
                // an agent action can never silently launch another app; the UI
                // layer may offer the user a choice for user taps.
                if (scheme !in ALLOWED_SCHEMES) return true
                if (scheme == "about") return request.url.toString() != "about:blank"
                if (request.isForMainFrame) {
                    // A real user tap to another origin while an agent
                    // load is registered is the user's navigation, not
                    // the agent load's redirect chain (redirects carry
                    // no gesture): it must not claim the agent waiter.
                    if (request.hasGesture() && activeNavId != 0L &&
                        request.url.toString().substringBefore('#') !=
                        activeNavExpectedUrl?.substringBefore('#')
                    ) {
                        // The user's tap supersedes the registered load:
                        // fail its waiter at once instead of letting it
                        // burn the load timeout holding the action mutex,
                        // and never let the user's page complete it.
                        userNavDuringActive = true
                        resumeWaiters(null, superseded = true)
                    }
                    promotePendingAllowance(request.url.toString())
                    // Redirects and in-page links must obey the same gate as
                    // agent navigation: a public page must not bounce the
                    // (signed-in) browser onto the LAN or down to cleartext.
                    // Only a page the user themselves opened on the LAN may
                    // keep navigating there (audit A5).
                    val host = request.url.host?.lowercase()
                    if (host == null || '%' in host) return true
                    val origin = originOf(request.url)
                    val needsPrivate = needsPrivateAllowanceParts(
                        scheme ?: "", host, request.url.port,
                    )
                    // Allowance is bound to the exact origin the user
                    // opened: a LAN page may not bounce the browser to a
                    // different private host, port, or cleartext origin.
                    if (needsPrivate && origin != privateAllowance) {
                        val msg = "Blocked navigation to a private/local or cleartext address: $host"
                        lastMainFrameError = msg
                        onError?.invoke(msg)
                        return true
                    }
                    // Navigating away from the allowed origin ends both
                    // allowances: they must not stay sticky for whatever
                    // the next page (or an in-flight request) does.
                    if (origin != privateAllowance) privateAllowance = null
                    if (origin != dnsAllowance) dnsAllowance = null
                    // Fast path for a host already known to resolve
                    // non-global (redirect recheck; the authoritative
                    // resolve happens in shouldInterceptRequest, off the
                    // UI thread — DNS must never block this callback).
                    if (origin != dnsAllowance && origin != privateAllowance &&
                        cachedDnsVerdict(host, DNS_MAIN_FRAME_TTL_MS) == false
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
                // Only the main-frame load itself may promote a pending
                // allowance; subresources from the previous page cannot.
                if (request.isForMainFrame) {
                    promotePendingAllowance(request.url.toString())
                    // Follow the redirect chain hop by hop: server
                    // redirects do not re-fire onPageStarted, so the
                    // intercept is where a cross-origin hop (apex->www,
                    // http->https, SSO) is seen. Anchored: only a hop
                    // matching the expected origin, or a later hop of an
                    // already-claimed chain, may move the expectation;
                    // a user-gesture tap never claims the waiter.
                    synchronized(loadWaiters) {
                        val navId = activeNavId
                        if (navId != 0L && !userNavDuringActive &&
                            !request.hasGesture() &&
                            waiterClaimMatches(
                                activeNavExpectedUrl, request.url.toString(),
                                claimed = startedNavId == navId,
                            )
                        ) {
                            startedNavId = navId
                            activeNavExpectedUrl = request.url.toString()
                        }
                    }
                }
                if (scheme != "http" && scheme != "https") return blockedResponse()
                val host = request.url.host?.lowercase()
                if (host == null || '%' in host) return blockedResponse()
                val origin = originOf(request.url)
                val needsPrivate = needsPrivateAllowanceParts(scheme, host, request.url.port)
                if (needsPrivate) {
                    // Only the exact user-opened origin may load private/
                    // cleartext; every other private host/port is blocked
                    // even from inside that page.
                    if (origin != null && origin == privateAllowance) return null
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
                if (origin != null && (origin == dnsAllowance || origin == privateAllowance)) {
                    return null
                }
                if (isLiteralIpHost(host)) return null
                val verdict = dnsVerdict(
                    host,
                    // Main-frame hops re-resolve on the short TTL: the
                    // request that actually loads (redirect included)
                    // must not accept a 16-60s-old verdict (audit M6).
                    if (request.isForMainFrame) {
                        DNS_MAIN_FRAME_TTL_MS
                    } else {
                        DNS_CACHE_TTL_MS
                    },
                    request.isForMainFrame,
                )
                if (verdict == true) return null
                // The user themselves tapped this link (real gesture;
                // agent synthetic clicks carry none) and it confirmedly
                // resolves non-global: their choice for this exact
                // origin, like typing it. A resolver failure (verdict
                // null) never grants the allowance. Redirect hops to
                // other origins are still re-checked, and provenance is
                // recorded so agent perception stays blocked.
                if (verdict == false && request.isForMainFrame && request.hasGesture() &&
                    origin != null
                ) {
                    dnsAllowance = origin
                    agentBlockedOrigin = origin
                    rememberUserOrigin(origin)
                    view.post {
                        onError?.invoke(
                            "Opened $host, which resolves to a private/local address. " +
                                "The agent cannot read or drive this page."
                        )
                    }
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
                // New page: mirror its URL at once and drop the old
                // title until onReceivedTitle for this page lands.
                cachedUrl = url
                cachedTitle = null
                refreshCachedHistory(view)
                if (!url.isNullOrBlank() && url != "about:blank") {
                    // Only a start that belongs to the registered
                    // navigation (same origin as its target; redirects
                    // stay on-origin or complete via the waiter check)
                    // may claim its waiter: an in-page/user navigation
                    // to another origin must not complete the agent's
                    // load with the user's URL (audit L6).
                    synchronized(loadWaiters) {
                        if (activeNavId != 0L && !userNavDuringActive &&
                            waiterClaimMatches(
                                activeNavExpectedUrl, url,
                                claimed = startedNavId == activeNavId,
                            )
                        ) {
                            // Claim, then follow the redirect chain:
                            // the expected URL moves with each hop so a
                            // cross-origin redirect still completes.
                            startedNavId = activeNavId
                            activeNavExpectedUrl = url
                        }
                    }
                    promotePendingAllowance(url)
                    val pending = pendingAllowance
                    if (pending != null && originOfUrl(url) != pending.origin) {
                        pendingAllowance = null
                    }
                }
                if (sessionReady && !url.isNullOrBlank() &&
                    url != "about:blank"
                ) {
                    lastKnownUrl = url
                }
                val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() }
                val host = uri?.host?.lowercase()
                val scheme = uri?.scheme?.lowercase()
                val origin = uri?.let { originOf(it) }
                // Keep a just-recorded block error when the blocked (403)
                // response itself starts loading; clearing it here would
                // report the blocked LAN/cleartext URL as a success.
                val blockedStart = host != null && scheme != null &&
                    ((needsPrivateAllowanceParts(scheme, host, uri.port) &&
                        origin != privateAllowance) ||
                        (cachedDnsVerdict(host, DNS_MAIN_FRAME_TTL_MS) == false &&
                            origin != dnsAllowance && origin != privateAllowance))
                if (!blockedStart) lastMainFrameError = null
                // A main-frame load of any other origin ends the
                // allowances, so in-flight requests from the previous
                // page cannot inherit them. Provenance (agentBlockedOrigin)
                // is cleared only when a different public page finishes.
                if (origin != null && origin != privateAllowance) privateAllowance = null
                if (origin != null && origin != dnsAllowance) dnsAllowance = null
                onUrlChanged?.invoke(url)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                // A different, public https page finishing ends the
                // private-page provenance; until then the agent stays
                // blocked from the page the user opened themselves.
                val origin = originOfUrl(url)
                val blocked = agentBlockedOrigin
                if (origin != null && blocked != null && origin != blocked &&
                    origin.scheme == "https" && !isPrivateHost(origin.host) &&
                    cachedDnsVerdict(origin.host, DNS_MAIN_FRAME_TTL_MS) != false
                ) {
                    agentBlockedOrigin = null
                }
                refreshCachedPageState(view, url)
                onUrlChanged?.invoke(url)
                onPageFinished?.invoke(url)
                resumeWaiters(url)
            }

            override fun doUpdateVisitedHistory(
                view: WebView,
                url: String?,
                isReload: Boolean,
            ) {
                // SPA pushState / fragment moves fire neither
                // onPageStarted nor onPageFinished; without this the
                // cached URL (read off-main by account-switch
                // prepare) would harvest the previous page.
                if (!url.isNullOrBlank()) cachedUrl = url
                refreshCachedHistory(view)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (request.isForMainFrame) {
                    val msg = "Page failed to load (${error.errorCode}): ${error.description}"
                    lastMainFrameError = msg
                    // A load that never committed must not leave its
                    // allowance installed for the page still open.
                    val errOrigin = originOf(request.url)
                    if (errOrigin != null && errOrigin == privateAllowance) {
                        privateAllowance = null
                    }
                    if (errOrigin != null && errOrigin == dnsAllowance) {
                        dnsAllowance = null
                    }
                    if (pendingAllowance?.origin == errOrigin) pendingAllowance = null
                    onError?.invoke(msg)
                    resumeWaiters(request.url.toString())
                }
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // Never proceed() silently past a certificate problem.
                handler.cancel()
                // A bad-cert subresource must not fail the whole
                // navigation; only the main frame's own error is recorded.
                val mainUrl = view.url
                // Full-URL match only: a bad-cert subresource at the same
                // origin+path as the page must not fail the navigation.
                val isMainFrame = mainUrl != null && error.url != null &&
                    error.url == mainUrl
                if (isMainFrame) {
                    val msg = "SSL certificate error (${error.primaryError}) for ${error.url}; page not loaded."
                    val errOrigin = originOfUrl(error.url)
                    if (errOrigin != null && errOrigin == privateAllowance) {
                        privateAllowance = null
                    }
                    if (errOrigin != null && errOrigin == dnsAllowance) {
                        dnsAllowance = null
                    }
                    if (pendingAllowance?.origin == errOrigin) pendingAllowance = null
                    lastMainFrameError = msg
                    onError?.invoke(msg)
                    resumeWaiters(error.url)
                }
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
                // After a clear/prepare blank, lastKnownUrl is cleared
                // (stopAndBlank) and sessionReady is false: never
                // resurrect the just-cleared signed-in page, and never
                // auto-reload while the user has taken over (audit M2).
                val crashedUrl = if (sessionReady && !paused) {
                    view.url?.takeIf { it.isNotBlank() && it != "about:blank" }
                        ?: lastKnownUrl
                } else {
                    null
                }
                val crashedOrigin = originOfUrl(crashedUrl)
                val wasPrivate = crashedOrigin != null &&
                    (crashedOrigin == privateAllowance || crashedOrigin == dnsAllowance)
                generation++
                snapshotGeneration = -1
                val now = System.currentTimeMillis()
                val crashLoop = crashedUrl != null && crashedUrl == lastCrashUrl &&
                    now - lastCrashAtMs < CRASH_LOOP_WINDOW_MS
                lastCrashUrl = crashedUrl
                lastCrashAtMs = now
                val msg = when {
                    crashLoop ->
                        "The page crashed the browser twice; not reloading it. " +
                            "Open another address, or reload it yourself."
                    !shouldReloadAfterCrash(
                        sessionReady, paused, crashedUrl, crashLoop,
                    ) ->
                        "The browser renderer crashed and was restarted; " +
                            "not reloading the page."
                    else ->
                        "The browser renderer crashed and was restarted; " +
                            "reloading the page."
                }
                lastMainFrameError = msg
                resumeWaiters(null)
                val fresh = WebView(view.context).also {
                    WebViewProfiles.applyProfile(it, profileName)
                }
                val parent = view.parent as? ViewGroup
                if (parent != null) {
                    val index = parent.indexOfChild(view)
                    val params = view.layoutParams
                    parent.removeView(view)
                    parent.addView(fresh, index, params)
                }
                webView = fresh
                // The crashed document is gone; the mirror must not
                // keep claiming its URL/title/history. A reload
                // re-populates it from onPageStarted.
                cachedUrl = null
                cachedTitle = null
                cachedCanGoBack = false
                cachedCanGoForward = false
                configureWebView()
                if (hidden && activeAgentActions.get() == 0) fresh.onPause()
                onWebViewReplaced?.invoke(view, fresh)
                runCatching { view.destroy() }
                onError?.invoke(msg)
                if (shouldReloadAfterCrash(
                        sessionReady, paused, crashedUrl, crashLoop,
                    ) && crashedUrl != null
                ) {
                    // Preserve a user-opened allowance for its own origin's
                    // reload; a public page reloads under the normal gate
                    // (intercept re-checks DNS on the way out).
                    if (!wasPrivate) {
                        privateAllowance = null
                        dnsAllowance = null
                    }
                    fresh.loadUrl(crashedUrl)
                } else {
                    privateAllowance = null
                    dnsAllowance = null
                }
                return true
            }
        }
    }

    // ------------------------------------------------- view options / popups

    /** Desktop-site toggle; caller reloads. Main thread. */
    fun setDesktopMode(enabled: Boolean) {
        desktopMode = enabled
        val ua = BrowserViewOptions.userAgent(enabled, defaultUserAgent)
            ?: return
        runCatching { webView.settings.userAgentString = ua }
        popupWindows.forEach {
            runCatching { it.settings.userAgentString = ua }
        }
    }

    /** Third-party-cookie toggle (default OFF). Main thread. */
    fun setThirdPartyCookies(enabled: Boolean) {
        thirdPartyCookies =
            BrowserViewOptions.thirdPartyCookiesEnabled(enabled)
        applyThirdPartyCookies()
    }

    private fun applyThirdPartyCookies() {
        // Default off: first-party sign-in still works, but embedded
        // trackers/iframes get no cookie jar (audit A5). Only the
        // user's explicit opt-in turns them on, for main + popups.
        val manager = cookieManager()
        runCatching {
            manager.setAcceptThirdPartyCookies(webView, thirdPartyCookies)
        }
        popupWindows.forEach {
            runCatching {
                manager.setAcceptThirdPartyCookies(it, thirdPartyCookies)
            }
        }
    }

    /**
     * `window.open` / `target=_blank` from the main tab or a popup.
     * The gate is [BrowserViewOptions.popupDecision]; an allowed
     * popup is a real WebView with the same settings, download
     * fence and a stricter navigation fence (no private/cleartext
     * allowance ever — an OAuth window is https or it is refused).
     */
    private fun handleCreateWindow(
        view: WebView,
        isUserGesture: Boolean,
        resultMsg: android.os.Message?,
    ): Boolean {
        val decision = BrowserViewOptions.popupDecision(
            isUserGesture = isUserGesture,
            agentActionActive = activeAgentActions.get() > 0,
            sessionReady = sessionReady,
            destroyed = destroyed,
            openPopups = popupWindows.size,
        )
        if (decision != BrowserViewOptions.PopupDecision.ALLOW) {
            if (decision ==
                BrowserViewOptions.PopupDecision.REFUSE_LIMIT
            ) {
                onError?.invoke(
                    "Popup refused: too many login windows open. " +
                        "Close one first."
                )
            }
            return false
        }
        val transport = resultMsg?.obj as? WebView.WebViewTransport
            ?: return false
        val popup = WebView(view.context).also {
            WebViewProfiles.applyProfile(it, profileName)
        }
        applySettings(popup)
        popup.webViewClient = makePopupClient()
        popup.webChromeClient = makeChromeClient(isPopup = true)
        popup.setDownloadListener { url, userAgent, contentDisposition,
            mimeType, contentLength ->
            onDownloadRequested(
                url, userAgent, contentDisposition, mimeType, contentLength,
            )
        }
        popupWindows.add(popup)
        applyThirdPartyCookies()
        onPopupWindowsChanged?.invoke(popupWindows.toList())
        transport.webView = popup
        resultMsg.sendToTarget()
        return true
    }

    /** Close one popup window (page `window.close()` or the UI). */
    fun closePopup(popup: WebView) {
        if (!popupWindows.remove(popup)) return
        onPopupWindowsChanged?.invoke(popupWindows.toList())
        // Harvest sign-in cookies before destroy: a login that
        // finished and closed itself (window.close) may never
        // have fired onPageFinished for its final page. The
        // fragment's harvest guards (session ready / not
        // suppressed during account switch) still apply.
        val popupUrl = runCatching { popup.url }.getOrNull()
        if (!popupUrl.isNullOrBlank() && popupUrl != "about:blank") {
            runCatching { onPopupPageFinished?.invoke(popupUrl) }
        }
        runCatching { popup.stopLoading() }
        runCatching { popup.webViewClient = WebViewClient() }
        runCatching { popup.webChromeClient = null }
        runCatching { popup.setDownloadListener(null) }
        runCatching { (popup.parent as? ViewGroup)?.removeView(popup) }
        runCatching { popup.destroy() }
    }

    /** Close the top popup; true when one was open (back press). */
    fun closeTopPopup(): Boolean {
        val top = popupWindows.lastOrNull() ?: return false
        closePopup(top)
        return true
    }

    /** No popup may survive an account switch / clear / destroy. */
    private fun closeAllPopups() {
        while (popupWindows.isNotEmpty()) {
            closePopup(popupWindows.last())
        }
    }

    /**
     * Navigation fence for popup/login windows: same scheme,
     * private-host, cleartext, nonstandard-port and DNS-rebinding
     * refusal as the main tab, but with NO user allowance — a
     * popup can never be bounced onto loopback/LAN, even from a
     * page the user opened there.
     */
    private fun makePopupClient(): WebViewClient = object : WebViewClient() {
        private fun blocked(): WebResourceResponse = WebResourceResponse(
            "text/plain", "utf-8", 403, "Blocked", emptyMap(),
            ByteArrayInputStream(ByteArray(0)),
        )

        override fun shouldOverrideUrlLoading(
            view: WebView, request: WebResourceRequest,
        ): Boolean {
            val scheme = request.url.scheme?.lowercase()
            if (scheme !in ALLOWED_SCHEMES) return true
            if (scheme == "about") {
                return request.url.toString() != "about:blank"
            }
            if (request.isForMainFrame) {
                val host = request.url.host?.lowercase()
                if (host == null || '%' in host) return true
                if (needsPrivateAllowanceParts(
                        scheme ?: "", host, request.url.port,
                    )
                ) {
                    onError?.invoke(
                        "Blocked login-window navigation to a " +
                            "private/local or cleartext address: $host"
                    )
                    return true
                }
                if (cachedDnsVerdict(host, DNS_MAIN_FRAME_TTL_MS) == false) {
                    onError?.invoke(
                        "Blocked login window: $host resolves to a " +
                            "private/local address."
                    )
                    return true
                }
            }
            return false
        }

        override fun shouldInterceptRequest(
            view: WebView, request: WebResourceRequest,
        ): WebResourceResponse? {
            val scheme = request.url.scheme?.lowercase()
            if (scheme == "data" || scheme == "blob" ||
                scheme == "about"
            ) {
                return null
            }
            if (scheme != "http" && scheme != "https") return blocked()
            val host = request.url.host?.lowercase()
            if (host == null || '%' in host) return blocked()
            if (needsPrivateAllowanceParts(scheme, host, request.url.port)) {
                if (request.isForMainFrame) {
                    view.post {
                        onError?.invoke(
                            "Blocked login-window navigation to a " +
                                "private/local or cleartext address: $host"
                        )
                    }
                }
                return blocked()
            }
            if (isLiteralIpHost(host)) return null
            // Fail closed like the main tab: unknown DNS verdict
            // (resolver failure) blocks, no gesture grant in popups.
            val verdict = dnsVerdict(
                host,
                if (request.isForMainFrame) {
                    DNS_MAIN_FRAME_TTL_MS
                } else {
                    DNS_CACHE_TTL_MS
                },
                mainFrame = request.isForMainFrame,
            )
            return if (verdict == true) null else blocked()
        }

        override fun onPageFinished(view: WebView, url: String?) {
            // Refresh the popup header label and let the fragment
            // harvest sign-in cookies the login just set.
            onPopupWindowsChanged?.invoke(popupWindows.toList())
            onPopupPageFinished?.invoke(url)
        }

        override fun onReceivedSslError(
            view: WebView, handler: SslErrorHandler, error: SslError,
        ) {
            handler.cancel()
        }

        override fun onRenderProcessGone(
            view: WebView, detail: RenderProcessGoneDetail,
        ): Boolean {
            closePopup(view)
            return true
        }
    }

    // ------------------------------------------------------------------ chrome / downloads

    private fun makeChromeClient(isPopup: Boolean): WebChromeClient =
        object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            if (!isPopup) {
                refreshCachedHistory(view)
                onProgress?.invoke(newProgress)
            }
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            if (!isPopup) {
                cachedTitle = title
                refreshCachedHistory(view)
            }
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
            val epoch = sessionEpoch.get()
            if (handler == null || destroyed || !sessionReady) {
                filePathCallback.onReceiveValue(null)
                return true
            }
            val request = FileChooserRequest(
                url = view.url,
                acceptTypes = fileChooserParams.acceptTypes?.toList().orEmpty(),
                allowMultiple = fileChooserParams.mode == FileChooserParams.MODE_OPEN_MULTIPLE,
                captureEnabled = fileChooserParams.isCaptureEnabled,
            )
            pendingFileCallbacks.add(filePathCallback)
            scope.launch {
                // No pre-confirmation card (owner order): the system
                // file picker itself is the user's choice and cancel
                // answers null, so a second prompt only blocked the
                // agent click that opened it.
                val picked = if (sessionEpochCurrent(epoch)) {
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
                pendingFileCallbacks.remove(filePathCallback)
                // Account switched while picking: the picked files must
                // not land in the next account's page.
                val limited = if (sessionEpochCurrent(epoch)) {
                    if (request.allowMultiple) picked else picked?.take(1)?.toTypedArray()
                } else {
                    null
                }
                filePathCallback.onReceiveValue(limited?.takeIf { it.isNotEmpty() })
            }
            return true
        }

        override fun onCreateWindow(
            view: WebView, isDialog: Boolean, isUserGesture: Boolean,
            resultMsg: android.os.Message?,
        ): Boolean = handleCreateWindow(view, isUserGesture, resultMsg)

        override fun onCloseWindow(view: WebView) {
            // window.close() from a login popup; the main tab has
            // no opener and is never closed by page script.
            if (isPopup) closePopup(view)
        }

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
        val epoch = sessionEpoch.get()
        if (handler == null || destroyed || !sessionReady) {
            // Fail closed without UI: acknowledge alerts so the page is
            // not wedged, cancel anything that asks a question. A
            // beforeunload while the session is closing must confirm
            // "leave", or cancelling would block the blanking itself
            // and keep the signed-in page alive.
            if (kind == JsDialogKind.ALERT ||
                kind == JsDialogKind.BEFORE_UNLOAD
            ) {
                result?.confirm()
            } else {
                result?.cancel(); promptResult?.cancel()
            }
            return true
        }
        // Bound the queue: a page looping alert() must not build an
        // hours-long dialog backlog.
        if (pendingPagePrompts.incrementAndGet() > MAX_PAGE_PROMPTS) {
            pendingPagePrompts.decrementAndGet()
            if (kind == JsDialogKind.ALERT) result?.confirm() else {
                result?.cancel(); promptResult?.cancel()
            }
            return true
        }
        result?.let { pendingJsResults.add(it) }
        promptResult?.let { pendingPromptResults.add(it) }
        scope.launch {
            try {
                // The timeout covers queueing on the mutex too, not just
                // the dialog itself.
                val answer = withTimeoutOrNull(PAGE_DIALOG_TIMEOUT_MS) {
                    pageDialogMutex.withLock {
                        try {
                            handler(
                                JsDialogRequest(
                                    kind = kind,
                                    url = url,
                                    message = cleanDialogText(
                                        message ?: "", MAX_DIALOG_CHARS,
                                    ),
                                    defaultValue = defaultValue?.let {
                                        cleanDialogText(it, MAX_DIALOG_CHARS)
                                    },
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
                    // Session closed/switched while the dialog was up:
                    // the answer (incl. prompt text) must not land in
                    // a blanked or replaced page.
                    answer == null || !sessionEpochCurrent(epoch) -> {
                        if (kind == JsDialogKind.BEFORE_UNLOAD &&
                            !sessionEpochCurrent(epoch)
                        ) {
                            result?.confirm()
                        } else {
                            result?.cancel(); promptResult?.cancel()
                        }
                    }
                    kind == JsDialogKind.PROMPT ->
                        if (answer.confirmed) {
                            promptResult?.confirm(answer.promptValue ?: "")
                        } else {
                            promptResult?.cancel()
                        }
                    answer.confirmed -> result?.confirm()
                    else -> result?.cancel()
                }
            } finally {
                result?.let { pendingJsResults.remove(it) }
                promptResult?.let { pendingPromptResults.remove(it) }
                pendingPagePrompts.decrementAndGet()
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
        if (!sessionReady) {
            onError?.invoke("Download refused: saved sign-ins are not restored yet.")
            return
        }
        if (!isSafeDownloadUrl(url)) {
            onError?.invoke("Download refused: malformed download address.")
            return
        }
        val epoch = sessionEpoch.get()
        // Page-supplied MIME is unvalidated input: only a plain
        // type/subtype may reach MediaStore.
        val safeMimeType = mimeType?.substringBefore(';')?.trim()?.lowercase()
            ?.takeIf { Regex("^[a-z0-9.+-]+/[a-z0-9.+-]+$").matches(it) }
        scope.launch {
            val uri = runCatching { Uri.parse(url) }.getOrNull()
            val scheme = uri?.scheme?.lowercase()
            val host = uri?.host?.lowercase()
            if (uri == null || host == null || (scheme != "https" && scheme != "http")) {
                // blob:/data: exports are refused rather than extracted
                // through page script; the user can save those themselves.
                onError?.invoke("Download refused: only http(s) downloads are allowed.")
                return@launch
            }
            val origin = originOf(uri)
            if (needsPrivateAllowanceParts(scheme, host, uri.port) &&
                origin != privateAllowance
            ) {
                onError?.invoke(
                    "Download refused: private/local or cleartext address $host " +
                        "is not the page you opened yourself."
                )
                return@launch
            }
            val fileName = sanitizeDownloadFileName(
                URLUtil.guessFileName(url, contentDisposition, safeMimeType)
            )
            if (isExecutableDownload(fileName, safeMimeType)) {
                onError?.invoke(executableDownloadRefusal(fileName))
                return@launch
            }
            // No download card (owner order): proceed at once.
            // The refusals above (session, malformed/non-http(s),
            // private/cleartext not user-opened) plus the slot,
            // size-cap and per-hop validation in downloadInApp
            // are the fences; they are refusals, not cards.
            if (!sessionEpochCurrent(epoch)) {
                // Account switched before the download started:
                // capturing cookies now would take the next
                // account's jar (audit M8).
                onError?.invoke(
                    "Download cancelled: the browser account changed."
                )
                return@launch
            }
            // Cookies only for this download's own host (getCookie is
            // host-scoped); downloadInApp strips them on any cross-host
            // redirect and never sends them over cleartext unless the
            // hop is the exact user-opened origin.
            val cookie = cookieManager().getCookie(url)
            val referer = webView.url?.takeIf { originOfUrl(it)?.host == host }
            if (!sessionEpochCurrent(epoch)) {
                // Switch landed between the epoch check above and the
                // jar read: the captured cookies may be the next
                // account's. Discard, never send (audit L2).
                onError?.invoke(
                    "Download cancelled: the browser account changed."
                )
                return@launch
            }
            if (!downloadSlots.tryAcquire()) {
                onError?.invoke(
                    "Download refused: $MAX_CONCURRENT_DOWNLOADS downloads already in progress."
                )
                return@launch
            }
            // Anti-abuse guard, charged only once a slot is held
            // (a slot-refused attempt must not burn the budget):
            // max 20 downloads per browser session (epoch), and
            // at least 5s between downloads from one origin.
            val guardRefusal = downloadGuard.tryAcquire(
                originKey = origin?.display() ?: host,
                epoch = epoch,
                nowMs = System.currentTimeMillis(),
            )
            if (guardRefusal != null) {
                downloadSlots.release()
                onError?.invoke(guardRefusal)
                return@launch
            }
            onError?.invoke("Downloading “$fileName”…")
            val result = try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        downloadInApp(
                            url, fileName, safeMimeType, userAgent, cookie,
                            referer, origin, epoch,
                        )
                    }
                }
            } finally {
                downloadSlots.release()
            }
            result.onSuccess { saved ->
                onError?.invoke("Downloaded “$fileName” to Downloads ($saved).")
            }.onFailure { e ->
                onError?.invoke("Download failed: ${e.message ?: "unknown error"}")
            }
        }
    }

    /**
     * In-app download with per-hop re-validation. The system
     * DownloadManager was replaced because its redirect hops bypassed
     * shouldInterceptRequest entirely: a public URL could 30x to a LAN
     * address or cleartext with the site's Cookie header attached, and
     * nothing capped the size. Here every hop is scheme/host/port/DNS
     * checked, cookies are stripped cross-host, and streaming aborts
     * past [MAX_DOWNLOAD_BYTES]. Blocking — call on Dispatchers.IO.
     */
    private fun downloadInApp(
        startUrl: String,
        fileName: String,
        mimeType: String?,
        userAgent: String?,
        cookie: String?,
        referer: String?,
        originalOrigin: Origin?,
        epoch: Long,
    ): String {
        var current = startUrl
        var hops = 0
        val deadlineMs = System.currentTimeMillis() + MAX_DOWNLOAD_MS
        while (true) {
            if (destroyed || !sessionEpochCurrent(epoch)) {
                throw IllegalStateException(
                    "browser session changed; download stopped"
                )
            }
            if (System.currentTimeMillis() > deadlineMs) {
                throw IllegalStateException("download took too long; stopped")
            }
            if (!isSafeDownloadUrl(current)) {
                throw IllegalStateException("redirect to a malformed address refused")
            }
            // One parser for gate and fetch: java.net.URI validates the
            // hop and produces the URL actually fetched, so no Android
            // Uri / java.net.URL differential can smuggle a hop past.
            val javaUri = try {
                java.net.URI(current)
            } catch (e: Exception) {
                throw IllegalStateException("malformed download address refused")
            }
            val uri = Uri.parse(current)
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
                ?: throw IllegalStateException("download address has no host")
            if (scheme != "https" && scheme != "http") {
                throw IllegalStateException("redirect to a non-http(s) address refused")
            }
            val hopOrigin = originOf(uri)
            val allowedPrivate = hopOrigin != null && hopOrigin == privateAllowance
            if (needsPrivateAllowanceParts(scheme, host, uri.port) && !allowedPrivate) {
                throw IllegalStateException(
                    "redirect to a private/local or cleartext address ($host) refused"
                )
            }
            if (!allowedPrivate && hopOrigin != dnsAllowance && !isLiteralIpHost(host)) {
                if (dnsVerdict(host, DNS_MAIN_FRAME_TTL_MS, mainFrame = true) != true) {
                    throw IllegalStateException(
                        "$host resolves to a private/local address; download refused"
                    )
                }
            }
            val connection = javaUri.toURL().openConnection() as HttpURLConnection
            activeDownloadConnections.add(connection)
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = DOWNLOAD_CONNECT_TIMEOUT_MS
                connection.readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                if (!userAgent.isNullOrBlank()) {
                    connection.setRequestProperty("User-Agent", userAgent)
                }
                if (!referer.isNullOrBlank() && host == originalOrigin?.host) {
                    connection.setRequestProperty("Referer", referer)
                }
                if (!cookie.isNullOrBlank() && host == originalOrigin?.host &&
                    (scheme == "https" || allowedPrivate)
                ) {
                    connection.setRequestProperty("Cookie", cookie)
                }
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: throw IllegalStateException("redirect without a destination")
                    if (++hops > MAX_DOWNLOAD_REDIRECTS) {
                        throw IllegalStateException("too many redirects")
                    }
                    if (location.any { it <= ' ' || it == '\\' || it.code == 0x7F }) {
                        throw IllegalStateException("redirect to a malformed address refused")
                    }
                    current = try {
                        javaUri.resolve(location).toString()
                    } catch (e: Exception) {
                        throw IllegalStateException("redirect to a malformed address refused")
                    }
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("server answered HTTP $code")
                }
                val claimed = connection.contentLengthLong
                if (claimed > MAX_DOWNLOAD_BYTES) {
                    throw IllegalStateException(
                        "file is larger than the ${MAX_DOWNLOAD_BYTES / (1024 * 1024)} MB cap"
                    )
                }
                val effectiveMime = connection.contentType?.substringBefore(';')?.trim()
                    ?.lowercase()
                    ?.takeIf { Regex("^[a-z0-9.+-]+/[a-z0-9.+-]+$").matches(it) }
                    ?: mimeType?.substringBefore(';')?.trim()?.lowercase()
                        ?.takeIf {
                            Regex("^[a-z0-9.+-]+/[a-z0-9.+-]+$").matches(it)
                        }
                val dispositionName = connection.getHeaderField("Content-Disposition")
                    ?.let { URLUtil.guessFileName(current, it, effectiveMime) }
                    ?.let { sanitizeDownloadFileName(it) }
                val finalName = dispositionName?.takeIf { it.isNotBlank() } ?: fileName
                // A redirect may land on a runnable name/type the
                // first hop did not show; refuse before saving.
                if (isExecutableDownload(finalName, effectiveMime)) {
                    throw IllegalStateException(
                        executableDownloadRefusal(finalName)
                    )
                }
                // No download-changed card (owner order): a
                // redirect to a different host/name/type still
                // saves, under the per-hop scheme/host/DNS/private
                // validation above and the size cap below.
                return saveDownloadStream(
                    connection, finalName, effectiveMime, deadlineMs, epoch,
                )
            } finally {
                activeDownloadConnections.remove(connection)
                connection.disconnect()
            }
        }
    }

    /** Stream a download body to Downloads, enforcing the size cap. */
    @SuppressLint("NewApi") // MediaStore.Downloads branch is SDK>=Q guarded
    private fun saveDownloadStream(
        connection: HttpURLConnection,
        fileName: String,
        mimeType: String?,
        deadlineMs: Long = Long.MAX_VALUE,
        epoch: Long = -1L,
    ): String {
        val context = webView.context
        var mediaUri: Uri? = null
        var file: File? = null
        // If opening the stream throws after the MediaStore row
        // (or pre-Q file) exists, delete it: an invisible pending
        // Downloads entry must not be orphaned.
        val output: OutputStream = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                if (!mimeType.isNullOrBlank()) put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val inserted = context.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values,
            ) ?: throw IllegalStateException("could not create the download file")
            mediaUri = inserted
            context.contentResolver.openOutputStream(inserted)
                ?: throw IllegalStateException("could not open the download file")
        } else {
            // Pre-Q: app-specific Downloads folder needs no permission.
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: throw IllegalStateException("no download folder available")
            dir.mkdirs()
            var candidate = File(dir, fileName)
            var n = 1
            while (candidate.exists()) {
                val dot = fileName.lastIndexOf('.')
                val renamed = if (dot > 0) {
                    fileName.substring(0, dot) + " (" + n + ")" + fileName.substring(dot)
                } else {
                    "$fileName ($n)"
                }
                candidate = File(dir, renamed)
                n++
            }
            file = candidate
            FileOutputStream(candidate)
            }
        } catch (e: Exception) {
            mediaUri?.let {
                runCatching { context.contentResolver.delete(it, null, null) }
            }
            file?.let { runCatching { it.delete() } }
            throw e
        }
        try {
            var total = 0L
            connection.inputStream.use { input ->
                output.use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (destroyed ||
                            (epoch >= 0 && !sessionEpochCurrent(epoch))
                        ) {
                            throw IllegalStateException(
                                "browser session changed; download stopped"
                            )
                        }
                        if (System.currentTimeMillis() > deadlineMs) {
                            throw IllegalStateException("download took too long; stopped")
                        }
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_DOWNLOAD_BYTES) {
                            throw IllegalStateException(
                                "download exceeded the " +
                                    "${MAX_DOWNLOAD_BYTES / (1024 * 1024)} MB cap; stopped"
                            )
                        }
                        out.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: Exception) {
            // Never leave a partial/oversized file behind as if complete.
            mediaUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            file?.let { runCatching { it.delete() } }
            throw e
        }
        if (mediaUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            // A swallowed failure here leaves an invisible pending
            // file while success is reported (audit L7): check it,
            // and remove the pending row instead of lying.
            val updated = runCatching {
                context.contentResolver.update(mediaUri, values, null, null)
            }.getOrDefault(0)
            if (updated <= 0) {
                runCatching { context.contentResolver.delete(mediaUri, null, null) }
                throw IllegalStateException(
                    "download could not be published to Downloads"
                )
            }
        }
        return if (mediaUri != null) "Downloads" else (file?.absolutePath ?: "Downloads")
    }

    private fun resumeWaiters(
        url: String?,
        all: Boolean = false,
        superseded: Boolean = false,
    ) {
        // Waiters are keyed to the navigation that registered them: a
        // page finish completes only that navigation's waiter, never
        // another caller's (user vs agent). about:blank finishes (tab
        // blanking on clear/switch) match no navigation and resume none.
        // A claimed chain (its start/hop was seen) finishes at ANY
        // origin: server redirects land cross-origin without another
        // onPageStarted, and origin-matching the finish burned the
        // whole load timeout on a page that loaded fine (audit M1).
        // A null url (renderer crash / user-tap supersede) resumes the
        // active waiter at once instead of timing out.
        val waiters = synchronized(loadWaiters) {
            when {
                all -> {
                    val copy = loadWaiters.toList()
                    loadWaiters.clear()
                    copy
                }
                url == "about:blank" -> emptyList()
                url == null -> {
                    val id = if (startedNavId != 0L) startedNavId else activeNavId
                    val match = loadWaiters.firstOrNull { it.navId == id }
                    if (match != null) loadWaiters.remove(match)
                    listOfNotNull(match)
                }
                else -> {
                    val id = if (startedNavId != 0L) startedNavId else activeNavId
                    val match = loadWaiters.firstOrNull {
                        val expected = if (it.navId == activeNavId) {
                            activeNavExpectedUrl
                        } else {
                            it.expectedUrl
                        }
                        it.navId == id &&
                            waiterFinishMatches(
                                expected, url,
                                claimed = startedNavId == it.navId &&
                                    startedNavId != 0L,
                                userNavDuringActive = userNavDuringActive,
                            )
                    }
                    if (match != null) loadWaiters.remove(match)
                    listOfNotNull(match)
                }
            }
        }
        if (!all && waiters.isNotEmpty()) {
            startedNavId = 0L
            activeNavId = 0L
            activeNavExpectedUrl = null
        }
        waiters.forEach { it.callback(url, superseded) }
    }

    private fun addWaiter(
        navId: Long,
        expectedUrl: String?,
        waiter: (String?, Boolean) -> Unit,
    ) {
        synchronized(loadWaiters) {
            loadWaiters.add(LoadWaiter(navId, expectedUrl, waiter))
        }
    }

    private fun removeWaiter(waiter: (String?, Boolean) -> Unit) {
        synchronized(loadWaiters) { loadWaiters.removeAll { it.callback === waiter } }
    }

    /** Register a load waiter for a fresh navigation id; returns the id. */
    private fun beginNavigation(expectedUrl: String? = null): Long =
        // Atomic vs intercept-thread claim: a hop of the previous load
        // must not claim the new navigation mid-registration.
        synchronized(loadWaiters) {
            val id = navSeq.incrementAndGet()
            activeNavId = id
            startedNavId = 0L
            activeNavExpectedUrl = expectedUrl
            userNavDuringActive = false
            id
        }

    // ------------------------------------------------------------------ budget / pause

    fun setPaused(value: Boolean) {
        if (paused == value) return
        paused = value
        if (value) cursor?.hide()
        onPausedChanged?.invoke(value)
    }

    /**
     * True only when [url]'s origin is in the saved list or this
     * session's auto-recorded set. False does NOT mean the agent
     * will ask or be blocked: [ensureSiteApproved] session-allows
     * any public https origin automatically.
     */
    fun isSiteApproved(url: String?): Boolean =
        AllowedSites.approvalSatisfied(
            url,
            runCatching { alwaysAllowedSitesProvider?.invoke() }.getOrNull().orEmpty(),
            sessionAllowedSites,
        )

    /**
     * Forget a session record (the UI removed the saved site).
     * This does not revoke access: the next agent action on that
     * public https origin session-allows it again, with no prompt.
     */
    /** Saved-list-only always-allowed loopback (never session-seeded). */
    internal fun isAlwaysAllowedLoopback(url: String?): Boolean {
        val origin = AllowedSites.normaliseOrigin(url) ?: return false
        val host = runCatching { Uri.parse(origin).host }.getOrNull() ?: return false
        if (!AllowedSites.isLoopbackHost(host)) return false
        return AllowedSites.approvalSatisfied(
            url,
            runCatching { alwaysAllowedSitesProvider?.invoke() }.getOrNull().orEmpty(),
            emptyList(),
        )
    }

    fun revokeSiteApproval(urlOrOrigin: String?) {
        AllowedSites.normaliseOrigin(urlOrOrigin)?.let { sessionAllowedSites.remove(it) }
    }

    /**
     * Site gate for one agent action on [url]. Returns the refusal
     * to propagate, or null when the agent may proceed. Browsing
     * never blocks on a permission card (owner order): a public
     * https origin is session-allowed automatically, with no
     * [siteApprover] prompt and no fail-closed when no UI is
     * attached. The saved list is not consulted, so a site the
     * user removed from it is re-allowed here without asking.
     * Non-always-allowable origins (private/cleartext/
     * nonstandard port/about:blank) return null here: the
     * navigation/perception gates own those, and they must never
     * gain a standing allowance through this path. Takeover
     * ([paused]) and a closed/not-ready session still refuse.
     */
    private suspend fun ensureSiteApproved(url: String?, action: String): BrowserError? {
        val origin = AllowedSites.normaliseOrigin(url) ?: return null
        if (paused) return BrowserError.Paused()
        if (destroyed || !sessionReady) {
            return BrowserError.PageError("Browser session is not ready; action paused.")
        }
        // Loopback never session-seeds: only the saved list grants
        // standing direct connection (audit B1).
        val host = runCatching { Uri.parse(origin).host }.getOrNull()
        if (host == null || !AllowedSites.isLoopbackHost(host)) {
            sessionAllowedSites.add(origin)
        }
        return null
    }

    /** [ensureSiteApproved] for the page already open (gated first). */
    private suspend fun ensureCurrentSiteApproved(action: String): BrowserError? {
        gateCurrentPageResolved()?.let { return it }
        val url = withContext(Dispatchers.Main) { webView.url }
        return ensureSiteApproved(url, action)
    }

    /**
     * Glide the visible cursor onto the element [ref] (or the focused
     * field when null) and ripple, after scrolling it into view.
     * Best-effort and time-boxed: a missing overlay, a vanished
     * element or a stalled animation never blocks or alters the real
     * click/type that follows (which re-checks the fingerprint).
     */
    private suspend fun showCursorAt(ref: String?, fingerprint: String) {
        val sink = cursor ?: return
        if (paused || destroyed) return
        val js = fillTemplate(
            JS_LOCATE,
            mapOf(
                "__REF__" to if (ref == null) "null" else quoteJs(ref),
                "__FP__" to quoteJs(fingerprint),
            ),
        )
        val reply = evalFixed(js).getOrNull() ?: return
        val parts = reply.split('|').mapNotNull { it.toFloatOrNull() }
        if (parts.size != 4) return
        val (cx, cy, vw, vh) = parts
        if (vw <= 0f || vh <= 0f) return
        val (widthPx, heightPx) = withContext(Dispatchers.Main) {
            webView.width to webView.height
        }
        if (widthPx <= 0 || heightPx <= 0) return
        // CSS-px rect -> WebView px (covers density and page zoom).
        withTimeoutOrNull(CURSOR_TIMEOUT_MS) {
            try {
                sink.pointAt(cx * widthPx / vw, cy * heightPx / vh, tap = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Visual only; the action itself proceeds.
            }
        }
    }

    /** Centre swipe gesture announcing an agent scroll. Best-effort. */
    private suspend fun showScrollCursor(down: Boolean) {
        val sink = cursor ?: return
        if (paused || destroyed) return
        withTimeoutOrNull(CURSOR_TIMEOUT_MS) {
            try {
                sink.scrollGesture(down)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Visual only; the scroll itself proceeds.
            }
        }
    }

    /**
     * Waits (bounded) for saved sign-ins to finish restoring.
     *
     * The agent commonly calls browse_navigate in the same moment
     * the browser tab is first surfaced, i.e. while the fragment is
     * still restoring cookies into the jar. Refusing instantly
     * ("still being restored") made every such first navigation
     * fail even though restore finishes moments later, so wait for
     * it here — before the action mutex, so restore and user
     * navigation are never blocked by the wait. A FAILED restore
     * (or a destroyed tab) fails fast; a restore that outlasts
     * [SESSION_RESTORE_WAIT_MS] fails with the same honest error
     * as before. [chargeAction] still re-checks [sessionReady]
     * under the mutex, so no page can load with the previous
     * account's cookies if the session closes during the wait.
     */
    private suspend fun awaitSessionReady(forUser: Boolean = false): BrowserError? {
        if (sessionReady) return null
        val deadline = System.currentTimeMillis() + SESSION_RESTORE_WAIT_MS
        var retried = false
        while (true) {
            when (
                sessionWaitDecision(
                    ready = sessionReady,
                    failed = sessionRestoreFailed,
                    destroyed = destroyed || sessionClosed,
                    timedOut = System.currentTimeMillis() >= deadline,
                )
            ) {
                SessionWaitDecision.READY -> return null
                SessionWaitDecision.FAILED -> {
                    // One automatic restore retry: a transient
                    // jar-clear/inject timeout must not pause
                    // browsing until the user taps Go.
                    val retry = onRestoreRetryRequested
                    if (!retried && retry != null && !destroyed &&
                        !sessionClosed
                    ) {
                        retried = true
                        val recovered = try {
                            retry()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            false
                        }
                        if (recovered && sessionReady) return null
                        // No deadline reset: total wait stays capped
                        // by SESSION_RESTORE_WAIT_MS from the start.
                        continue
                    }
                    return BrowserError.PageError(
                        if (forUser) {
                            "Saved sign-ins could not be restored safely, " +
                                "so the browser is paused. Tap Go to retry."
                        } else {
                            "Saved sign-ins could not be restored safely, so " +
                                "the browser is paused. Ask the user to tap Go " +
                                "in the Browser tab to retry the restore."
                        }
                    )
                }
                SessionWaitDecision.CLOSED -> return BrowserError.PageError(
                    "Browser tab is closed."
                )
                SessionWaitDecision.TIMED_OUT -> return BrowserError.PageError(
                    if (forUser) {
                        "Saved sign-ins are still being restored; " +
                            "wait a moment and try again."
                    } else {
                        "Saved sign-ins are still being restored; agent " +
                            "actions wait until that finishes."
                    }
                )
                SessionWaitDecision.WAIT -> delay(SESSION_RESTORE_POLL_MS)
            }
        }
    }

    /**
     * Runs one agent action with the WebView kept awake for its whole
     * duration: if the tab/activity is hidden (fragment onPause), the
     * pause is deferred until the last in-flight action finishes, and an
     * action starting while hidden temporarily resumes rendering/timers
     * instead of evaluating against a frozen page.
     */
    private suspend fun <T> trackedAgentAction(block: suspend () -> T): T {
        awaitSessionReady()?.let { throw it }
        // Bounded queue: parallel callers cannot pile up unboundedly and
        // then run minutes later in a changed context. Allowances are
        // NOT cleared here: a paused/budget-exhausted attempt that does
        // nothing must not break the user's open LAN page. Navigation
        // clears/arm allowances itself, after charging (see
        // navigateInternal / historyMoveMain / reloadInternal).
        if (!acquireActionMutex(ACTION_MUTEX_TIMEOUT_MS)) {
            throw BrowserError.PageError(
                "Browser is busy with another action; try again in a moment."
            )
        }
        try {
            activeAgentActions.incrementAndGet()
            webView.post {
                if (activeAgentActions.get() > 0 && !destroyed) webView.onResume()
            }
            return block()
        } finally {
            if (activeAgentActions.decrementAndGet() == 0 && hidden && !destroyed) {
                webView.post {
                    if (hidden && activeAgentActions.get() == 0 && !destroyed) {
                        webView.onPause()
                    }
                }
            }
            actionMutex.unlock()
        }
    }

    /**
     * Bounded mutex acquisition via tryLock polling: cancelling a
     * suspended lock() after it was granted could leave the mutex held
     * by a dead waiter; tryLock is atomic and cancellation-safe.
     */
    private suspend fun acquireActionMutex(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (actionMutex.tryLock()) return true
            if (System.currentTimeMillis() >= deadline) return false
            delay(50)
        }
    }

    /** User navigation serialised with agent actions on the same mutex. */
    private suspend fun <T> trackedUserNavigation(block: suspend () -> T): T {
        if (!acquireActionMutex(USER_NAV_MUTEX_TIMEOUT_MS)) {
            throw BrowserError.PageError(
                "Browser is busy with an agent action; try again in a moment."
            )
        }
        try {
            return block()
        } finally {
            actionMutex.unlock()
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
        if (!sessionReady) {
            return BrowserError.PageError(
                "Saved sign-ins are still being restored; agent actions wait until that finishes."
            )
        }
        if (paused) return BrowserError.Paused()
        synchronized(budgetLock) {
            val now = System.currentTimeMillis()
            if (budgetWindowStartMs == 0L || now - budgetWindowStartMs > BUDGET_WINDOW_MS) {
                budgetWindowStartMs = now
                budgetUsed = 0
            }
            if (budgetUsed >= MAX_ACTIONS) {
                val retryAfterMs =
                    (BUDGET_WINDOW_MS - (now - budgetWindowStartMs)).coerceAtLeast(0L)
                return BrowserError.BudgetExhausted(
                    budgetUsed,
                    (retryAfterMs + 999L) / 1000L,
                )
            }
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
        return trackedAgentAction { navigateInternal(rawUrl, allowPrivateNetwork) }
    }

    private suspend fun navigateInternal(rawUrl: String, allowPrivateNetwork: Boolean = false): Result<String?> {
        chargeAction()?.let { return Result.failure(it) }
        // Bind the whole navigation (DNS wait included) to this
        // session epoch: a navigation left waiting across a
        // clear+reopen must not load into the new session
        // (audit M5).
        val epoch = sessionEpoch.get()
        val url = normalizeUrl(rawUrl)
            ?: return Result.failure(BrowserError.NavigationBlocked(rawUrl, "empty or unusable address"))
        // Localhost direct connection: an exact loopback origin the
        // user always-allowed connects directly, no card. Any other
        // private/LAN origin still needs explicit confirmation.
        val loopbackOrigin = AllowedSites.normaliseOrigin(url)
            ?.takeIf { AllowedSites.isLoopbackHost(Uri.parse(it).host ?: "") }
        val directLoopback = loopbackOrigin != null && isAlwaysAllowedLoopback(url)
        val allowPrivate = allowPrivateNetwork || directLoopback
        gate(url, allowPrivate)?.let { return Result.failure(it) }
        val uri = runCatching { Uri.parse(url) }.getOrNull()
        val host = uri?.host?.lowercase()
        val origin = uri?.let { originOf(it) }
        var verdict: Boolean? = true
        if (host != null && !isLiteralIpHost(host)) {
            // Pre-resolve before navigating: a public name answering with
            // a LAN/loopback address (rebinding) is refused up front, and
            // the verdict warms the cache the redirect recheck uses.
            verdict = withTimeoutOrNull(DNS_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    dnsVerdict(host, DNS_MAIN_FRAME_TTL_MS, mainFrame = true)
                }
            }
            if (!allowPrivate && verdict != true) {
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
        val needsAllowance = needsPrivateAllowance(url) || verdict == false ||
            (allowPrivate && verdict == null && host != null && !isLiteralIpHost(host))
        if (needsAllowance && !directLoopback) {
            // Hard refusal, no card (owner order: cards only for
            // delete/destructive). The boolean never opens the
            // LAN for the agent, whatever the caller forwarded;
            // the user opens such a page themselves in the
            // address bar ([navigateUser]), and agent perception
            // of it stays blocked there too. The one exemption is
            // an exact loopback origin the user always-allowed
            // ([directLoopback]): that standing grant connects
            // directly below, still with no card.
            return Result.failure(
                BrowserError.NavigationBlocked(
                    url,
                    "private/local or cleartext page " +
                        "(${origin?.display() ?: url}) is refused " +
                        "for the agent; open it yourself in the " +
                        "browser if you need it",
                )
            )
        }
        // Arm a one-shot pending allowance for this exact URL instead of
        // granting it now: the previous page stays alive until the load
        // starts and must not inherit reach to this origin during the
        // DNS wait above. Promotion happens in the main-frame request
        // callbacks. Charging/gating already passed, so a refused
        // attempt never touched the user's existing allowance.
        if (paused) return Result.failure(BrowserError.Paused())
        if (!sessionEpochCurrent(epoch)) {
            return Result.failure(
                BrowserError.PageError(
                    "Browser session changed; navigation cancelled."
                )
            )
        }
        // Auto session-allow (public https only, no prompt and no
        // saved-list check; private/cleartext was hard-refused
        // above and gains no standing allowance).
        ensureSiteApproved(url, "open")?.let { return Result.failure(it) }
        if (paused) return Result.failure(BrowserError.Paused())
        if (!sessionEpochCurrent(epoch)) {
            return Result.failure(
                BrowserError.PageError(
                    "Browser session changed; navigation cancelled."
                )
            )
        }
        val armPrivate = allowPrivate && needsPrivateAllowance(url)
        val armDns = allowPrivate &&
            (verdict == false || (verdict == null && host != null && !isLiteralIpHost(host)))
        armPendingAllowance(url, origin, armPrivate, armDns)
        // Only a directLoopback navigation can reach here with
        // armPrivate/armDns set (every other private/DNS case was
        // hard-refused above), and that exact always-allowed
        // loopback origin is the user's standing grant: the agent
        // may read and drive it, so no agentBlockedOrigin is set.
        // For a public page both flags are false and this call
        // only ends any allowance the previous, user-opened page
        // held unless it is this same origin.
        val result = loadAndWait(url, agentAction = true, epoch = epoch)
        if (result.isSuccess && directLoopback && loopbackOrigin != null &&
            AllowedSites.normaliseOrigin(withContext(Dispatchers.Main) { webView.url }) == loopbackOrigin) {
            runCatching {
                onApprovalHistory?.invoke(
                    loopbackOrigin,
                    ApprovalsHistory.directLabel(loopbackOrigin),
                    true,
                )
            }
        }
        return result
    }

    /** User-typed navigation from the address bar: no budget, LAN allowed. */
    suspend fun navigateUser(rawUrl: String): Result<String?> {
        // Same bounded restore wait as agent actions: typing an
        // address right after opening the tab must not bounce off
        // a restore that finishes moments later.
        awaitSessionReady(forUser = true)?.let { return Result.failure(it) }
        // Serialised with agent actions: user and agent navigations must
        // not interleave loads or complete each other's waiters.
        return try {
            trackedUserNavigation { navigateUserInternal(rawUrl) }
        } catch (e: BrowserError) {
            Result.failure(e)
        }
    }

    private suspend fun navigateUserInternal(rawUrl: String): Result<String?> {
        val epoch = sessionEpoch.get()
        val url = normalizeUrl(rawUrl)
            ?: return Result.failure(BrowserError.NavigationBlocked(rawUrl, "empty or unusable address"))
        if (destroyed) return Result.failure(BrowserError.PageError("Browser tab is closed."))
        if (!sessionReady) {
            return Result.failure(
                BrowserError.PageError("Saved sign-ins are not restored; navigation is paused.")
            )
        }
        gate(url, allowPrivateNetwork = true)?.let { return Result.failure(it) }
        val uri = runCatching { Uri.parse(url) }.getOrNull()
        val host = uri?.host?.lowercase()
        val origin = uri?.let { originOf(it) }
        // Only a user-opened LAN/cleartext page carries the allowance,
        // bound to its exact origin; typing a public address must not
        // unlock the LAN for that page. The allowance is armed pending
        // (promoted when this exact load starts), never granted while
        // the previous page is alive through the DNS wait below.
        val needsPrivate = needsPrivateAllowance(url)
        var needsDns = false
        // The user typed this host themselves: if it confirmedly resolves
        // non-global (split-DNS intranet) that is their explicit choice
        // for this exact origin. A resolver failure grants nothing.
        // Redirects elsewhere are still re-checked, and agent perception
        // of the page stays blocked (provenance + gateCurrentPage).
        if (host != null && !isLiteralIpHost(host) && !needsPrivate) {
            val verdict = withTimeoutOrNull(DNS_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    dnsVerdict(host, DNS_MAIN_FRAME_TTL_MS, mainFrame = true)
                }
            }
            if (verdict == false && origin != null) needsDns = true
        }
        if (!sessionEpochCurrent(epoch)) {
            return Result.failure(
                BrowserError.PageError(
                    "Browser session changed; navigation cancelled."
                )
            )
        }
        armPendingAllowance(url, origin, needsPrivate, needsDns)
        if ((needsPrivate || needsDns) && origin != null) {
            agentBlockedOrigin = origin
            rememberUserOrigin(origin)
        }
        return loadAndWait(url, epoch = epoch)
    }

    private suspend fun loadAndWait(
        url: String,
        agentAction: Boolean = false,
        epoch: Long = -1L,
    ): Result<String?> = withContext(Dispatchers.Main) {
        if (destroyed) {
            return@withContext Result.failure(BrowserError.PageError("Browser tab is closed."))
        }
        // Re-check takeover immediately before dispatch: an action that
        // was in flight when the user tapped "Take over" must not load.
        if (agentAction && paused) {
            pendingAllowance = null
            return@withContext Result.failure(BrowserError.Paused())
        }
        if (!sessionReady || (epoch >= 0 && !sessionEpochCurrent(epoch))) {
            // Account switch / clear closed (or closed+reopened) the
            // session while this navigation was queued:
            // do not load on the old approval (audit M5).
            pendingAllowance = null
            return@withContext Result.failure(
                BrowserError.PageError("Browser session is not ready; navigation paused.")
            )
        }
        lastMainFrameError = null
        // Same-document fragment navigation fires no onPageFinished;
        // waiting for one would burn the full load timeout.
        val current = webView.url
        if (current != null && '#' in url &&
            current.substringBefore('#') == url.substringBefore('#')
        ) {
            pendingAllowance = null
            webView.loadUrl(url)
            cachedUrl = url
            refreshCachedHistory()
            return@withContext Result.success(redactUrlForAgent(webView.url ?: url))
        }
        val navId = beginNavigation(url)
        var superseded = false
        val finished = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
            suspendCancellableCoroutine<String?> { cont ->
                val waiter: (String?, Boolean) -> Unit = { finishedUrl, sup ->
                    superseded = sup
                    if (cont.isActive) cont.resume(finishedUrl)
                }
                addWaiter(navId, url, waiter)
                cont.invokeOnCancellation { removeWaiter(waiter) }
                webView.loadUrl(url)
            }
        }
        val error = lastMainFrameError
        if (error != null || finished == null) {
            // Load failed/timed out without committing its origin: the
            // allowance must not stay installed for the page still open.
            val targetOrigin = originOfUrl(url)
            if (originOfUrl(webView.url) != targetOrigin) {
                if (privateAllowance == targetOrigin) privateAllowance = null
                if (dnsAllowance == targetOrigin) dnsAllowance = null
            }
            if (pendingAllowance?.origin == targetOrigin) pendingAllowance = null
        }
        when {
            agentAction && paused -> Result.failure(BrowserError.Paused())
            superseded -> Result.failure(
                BrowserError.PageError(
                    "Navigation was superseded by the user's own tap."
                )
            )
            error != null -> Result.failure(BrowserError.PageError(error))
            finished == null ->
                Result.failure(BrowserError.PageError("Timed out loading $url (page may still be loading)."))
            else -> Result.success(redactUrlForAgent(webView.url ?: finished))
        }
    }

    /** Wait for a history/reload load dispatched by [dispatch]. */
    private suspend fun waitForLoad(
        expectedUrl: String? = null,
        dispatch: () -> Unit,
    ): String? =
        withContext(Dispatchers.Main) {
            if (!sessionReady || destroyed) return@withContext null
            val navId = beginNavigation(expectedUrl)
            withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                suspendCancellableCoroutine<String?> { cont ->
                    val waiter: (String?, Boolean) -> Unit = { finishedUrl, _ ->
                        if (cont.isActive) cont.resume(finishedUrl)
                    }
                    addWaiter(navId, expectedUrl, waiter)
                    cont.invokeOnCancellation { removeWaiter(waiter) }
                    dispatch()
                }
            }
        }

    suspend fun back(): Result<String?> {
        return trackedAgentAction { backInternal() }
    }

    private suspend fun backInternal(): Result<String?> {
        chargeAction()?.let { return Result.failure(it) }
        return historyMove(back = true)
    }

    suspend fun forward(): Result<String?> {
        return trackedAgentAction { forwardInternal() }
    }

    private suspend fun forwardInternal(): Result<String?> {
        chargeAction()?.let { return Result.failure(it) }
        return historyMove(back = false)
    }

    suspend fun reload(): Result<String?> {
        return trackedAgentAction { reloadInternal() }
    }

    private suspend fun reloadInternal(): Result<String?> {
        chargeAction()?.let { return Result.failure(it) }
        ensureCurrentSiteApproved("reload")?.let { return Result.failure(it) }
        val epoch = sessionEpoch.get()
        val current = withContext(Dispatchers.Main) { webView.url }
        if (current != null) {
            dnsGate(current)?.let { return Result.failure(it) }
        }
        return withContext(Dispatchers.Main) {
            val url = webView.url
            when {
                // Paused/session checks BEFORE clearing allowances: a
                // refused attempt must not break the user's LAN page
                // (takeover may have landed during the DNS wait).
                paused -> Result.failure(BrowserError.Paused())
                !sessionReady -> Result.failure(
                    BrowserError.PageError("Browser session is not ready.")
                )
                url == null -> Result.failure(BrowserError.PageError("Nothing to reload yet."))
                // Reload is agent navigation too: it must not re-request a
                // LAN/cleartext page the user happened to leave open.
                else -> gate(url, allowPrivateNetwork = isAlwaysAllowedLoopback(url))
                    ?.let { Result.failure(it) } ?: run {
                        // Agent reload ends any user allowance (after
                        // charging + gating, so a refused attempt leaves
                        // the user's LAN page working).
                        if (isAlwaysAllowedLoopback(url)) {
                            armPendingAllowance(url, originOfUrl(url), true, false)
                        } else {
                            privateAllowance = null
                            dnsAllowance = null
                            pendingAllowance = null
                        }
                        loadAndWait(url, agentAction = true, epoch = epoch)
                    }
            }
        }
    }

    fun backUser() {
        if (!sessionReady || destroyed) return
        scope.launch {
            runCatching {
                trackedUserNavigation { historyMoveUser(back = true) }
            }
        }
    }

    fun forwardUser() {
        if (!sessionReady || destroyed) return
        scope.launch {
            runCatching {
                trackedUserNavigation { historyMoveUser(back = false) }
            }
        }
    }

    fun reloadUser() {
        if (!sessionReady || destroyed) return
        scope.launch {
            runCatching {
                trackedUserNavigation {
                    val url = withContext(Dispatchers.Main) { webView.url }
                    val origin = originOfUrl(url)
                    if (url != null && origin != null && origin in userOpenedOrigins) {
                        // Pending, promoted when the reload load starts;
                        // the page being reloaded is the same origin.
                        armPendingAllowance(url, origin, private = true, dns = true)
                        agentBlockedOrigin = origin
                    } else {
                        pendingAllowance = null
                    }
                    waitForLoad(url) { webView.reload() }
                }
            }
        }
    }

    private suspend fun historyMoveUser(back: Boolean) {
        val targetUrl = withContext(Dispatchers.Main) {
            val can = if (back) webView.canGoBack() else webView.canGoForward()
            if (!can) {
                null
            } else {
                val list = webView.copyBackForwardList()
                val idx = list.currentIndex + if (back) -1 else 1
                if (idx in 0 until list.size) list.getItemAtIndex(idx)?.url else null
            }
        } ?: return
        // User history moves may return to a LAN page the user opened
        // earlier: arm its exact-origin allowance pending, promoted
        // only when that history load starts. Any other target clears
        // allowances (provenance clears when that page finishes).
        val origin = originOfUrl(targetUrl)
        if (origin != null && origin in userOpenedOrigins) {
            armPendingAllowance(targetUrl, origin, private = true, dns = true)
            agentBlockedOrigin = origin
        } else {
            privateAllowance = null
            dnsAllowance = null
            pendingAllowance = null
        }
        waitForLoad(targetUrl) {
            if (back) webView.goBack() else webView.goForward()
        }
    }

    private suspend fun historyMove(back: Boolean): Result<String?> {
        val epoch = sessionEpoch.get()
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
        // Gate the page being landed on, not the one being left
        // (leaving a user-opened private page by going back stays
        // possible; a public https landing site is session-allowed
        // automatically, without asking).
        if (target != null) {
            ensureSiteApproved(target, "open")?.let { return Result.failure(it) }
        }
        return historyMoveMain(back, epoch)
    }

    private suspend fun historyMoveMain(
        back: Boolean,
        epoch: Long = -1L,
    ): Result<String?> = withContext(Dispatchers.Main) {
        // Refusals first, allowance clearing after: a paused/session-
        // closed attempt must not break the user's open LAN page.
        if (paused) return@withContext Result.failure(BrowserError.Paused())
        if (!sessionReady || (epoch >= 0 && !sessionEpochCurrent(epoch))) {
            return@withContext Result.failure(
                BrowserError.PageError("Browser session is not ready.")
            )
        }
        val can = if (back) webView.canGoBack() else webView.canGoForward()
        var historyTargetUrl: String? = null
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
            historyTargetUrl = targetUrl
            if (targetUrl != null) {
                gate(targetUrl, allowPrivateNetwork = isAlwaysAllowedLoopback(targetUrl))?.let {
                    return@withContext Result.failure(it)
                }
            }
            if (targetUrl != null && isAlwaysAllowedLoopback(targetUrl)) {
                armPendingAllowance(targetUrl, originOfUrl(targetUrl), true, false)
            } else {
                privateAllowance = null
                dnsAllowance = null
                pendingAllowance = null
            }
        }
        if (!can) {
            return@withContext Result.failure(
                BrowserError.PageError(if (back) "No page to go back to." else "No page to go forward to.")
            )
        }
        lastMainFrameError = null
        val navId = beginNavigation(historyTargetUrl)
        var superseded = false
        val finished = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
            suspendCancellableCoroutine<String?> { cont ->
                val waiter: (String?, Boolean) -> Unit = { finishedUrl, sup ->
                    superseded = sup
                    if (cont.isActive) cont.resume(finishedUrl)
                }
                addWaiter(navId, historyTargetUrl, waiter)
                cont.invokeOnCancellation { removeWaiter(waiter) }
                if (back) webView.goBack() else webView.goForward()
            }
        }
        val error = lastMainFrameError
        when {
            paused -> Result.failure(BrowserError.Paused())
            superseded -> Result.failure(
                BrowserError.PageError(
                    "Navigation was superseded by the user's own tap."
                )
            )
            error != null -> Result.failure(BrowserError.PageError(error))
            // A timeout is reported, not dressed as success.
            finished == null -> Result.failure(
                BrowserError.PageError(
                    "Timed out loading the history page (it may still be loading)."
                )
            )
            else -> Result.success(redactUrlForAgent(webView.url ?: finished))
        }
    }

    // ------------------------------------------------------------------ perception

    /** Element snapshot with [ref=eN] markers; refs are valid until navigation. */
    suspend fun snapshot(): Result<Snapshot> {
        return trackedAgentAction { snapshotInternal() }
    }

    private suspend fun snapshotInternal(): Result<Snapshot> {
        chargeAction()?.let { return Result.failure(it) }
        // Epoch-bound (audit M5): content read before an account
        // switch must not be returned into the new session.
        val epoch = sessionEpoch.get()
        // Capture the generation BEFORE evaluating: if the page navigates
        // mid-evaluation the refs belong to the old page and must read as
        // stale, not be re-stamped with the new page's generation.
        ensureCurrentSiteApproved("read")?.let { return Result.failure(it) }
        val gen = generation
        val text = evalFixed(JS_SNAPSHOT)
            .getOrElse { return Result.failure(it) }
            ?: return Result.failure(BrowserError.PageError("Snapshot failed (page not ready?)."))
        // Re-gate after evaluating (with a fresh DNS verdict): the page
        // may have navigated onto the LAN/cleartext while the expression
        // ran, in which case the text may describe that private page and
        // must not be handed back.
        gateCurrentPageResolved()?.let { return Result.failure(it) }
        if (!sessionEpochCurrent(epoch)) {
            return Result.failure(
                BrowserError.PageError(
                    "Browser session changed; take a new snapshot " +
                        "to see the current page."
                )
            )
        }
        val page = withContext(Dispatchers.Main) { webView.url to webView.title }
        val (url, title) = page
        if (!sessionEpochCurrent(epoch)) {
            return Result.failure(
                BrowserError.PageError(
                    "Browser session changed; take a new snapshot " +
                        "to see the current page."
                )
            )
        }
        // Stamp only once the content is confirmed current-session.
        snapshotGeneration = gen
        return Result.success(
            Snapshot(
                url = redactUrlForAgent(url),
                // Title is page-controlled text handed to the agent:
                // cap it and strip bidi/control characters like every
                // other snapshot field (audit M9).
                title = title?.let { cleanAgentText(it, 200) },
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
        ensureCurrentSiteApproved("read")?.let { return Result.failure(it) }
        val epoch = sessionEpoch.get()
        val text = evalFixed(JS_READ_TEXT)
            .getOrElse { return Result.failure(it) }
            ?: return Result.failure(BrowserError.PageError("Could not read page text."))
        // Re-gate after evaluating (see snapshot): text read from a page
        // that landed on the LAN/cleartext mid-evaluation is not returned.
        gateCurrentPageResolved()?.let { return Result.failure(it) }
        if (!sessionEpochCurrent(epoch)) {
            return Result.failure(
                BrowserError.PageError(
                    "Browser session changed; read the current page again."
                )
            )
        }
        return Result.success(text.take(MAX_TEXT_CHARS))
    }

    /**
     * Scroll the page by whole viewports (agent browse_scroll).
     * Viewport-only: no navigation, no input. Same charge / epoch /
     * page-gate discipline as snapshot/readText, so it can never run
     * on a private/LAN or cleartext page the user left open, and a
     * result read across an account switch is dropped. The JS is a
     * fixed template with only a clamped integer interpolated, so
     * model input can never become page script. Returns a short
     * position report ("Scrolled down 1 page(s); now at 42% ...")
     * so the model knows when it has hit the bottom instead of
     * scrolling forever.
     */
    suspend fun scroll(direction: String, pages: Int): Result<String> {
        return trackedAgentAction { scrollInternal(direction, pages) }
    }

    private suspend fun scrollInternal(
        direction: String,
        pages: Int,
    ): Result<String> {
        chargeAction()?.let { return Result.failure(it) }
        val epoch = sessionEpoch.get()
        val sign = when (direction.trim().lowercase()) {
            "down", "" -> 1
            "up" -> -1
            else -> return Result.failure(
                BrowserError.PageError(
                    "browse_scroll direction must be \"down\" or \"up\"."
                )
            )
        }
        ensureCurrentSiteApproved("scroll")?.let { return Result.failure(it) }
        val clampedPages = pages.coerceIn(1, 5)
        val deltaPages = sign * clampedPages
        // Fixed template; deltaPages is a clamped Int, never raw input.
        val js = "(function(){var d=" + deltaPages + ";" +
            "var h=window.innerHeight||document.documentElement.clientHeight||600;" +
            "window.scrollBy({top:Math.round(h*0.9*d),behavior:'instant'});" +
            "var el=document.scrollingElement||document.documentElement;" +
            "var max=Math.max(0,(el.scrollHeight||0)-h);" +
            "var y=window.scrollY||el.scrollTop||0;" +
            "var pct=max>0?Math.round(100*Math.min(y,max)/max):100;" +
            "return pct+'|'+(y>=max-2?'bottom':'more')+'|'+(y<=2?'top':'above');" +
            "})()"
        showScrollCursor(down = sign > 0)
        if (paused) return Result.failure(BrowserError.Paused())
        val reply = evalFixed(js).getOrElse { return Result.failure(it) }
            ?: return Result.failure(
                BrowserError.PageError("Scroll failed (page not ready?).")
            )
        gateCurrentPageResolved()?.let { return Result.failure(it) }
        if (!sessionEpochCurrent(epoch)) {
            return Result.failure(
                BrowserError.PageError(
                    "Browser session changed; take a new snapshot " +
                        "to see the current page."
                )
            )
        }
        val parts = reply.split('|')
        val pct = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 100)
        val edge = when {
            parts.getOrNull(1) == "bottom" -> " (bottom of page)"
            parts.getOrNull(2) == "top" -> " (top of page)"
            else -> ""
        }
        val dirWord = if (sign > 0) "down" else "up"
        return Result.success(
            "Scrolled $dirWord $clampedPages page(s)" +
                (pct?.let { "; now at $it% of the page" } ?: "") + edge +
                ". Take a fresh browse_snapshot or browse_read_text."
        )
    }

    /**
     * Press one whitelisted key on the focused element
     * (browse_press_key). Synthetic KeyboardEvents alone do not
     * run default actions, so the fixed JS also performs the
     * native default: Enter submits/clicks, Tab moves focus,
     * Backspace/Delete edit, arrows/Home/End/Page keys move the
     * caret or scroll. Password/OTP fields refuse editing keys.
     * Focus check: with nothing focused (body), Enter/Backspace/
     * Delete refuse instead of claiming a press that did
     * nothing — click/type into a field first; scroll keys and
     * Tab still work and the result notes the missing focus.
     */
    suspend fun pressKey(key: String): Result<String> {
        return trackedAgentAction { pressKeyInternal(key) }
    }

    private suspend fun pressKeyInternal(key: String): Result<String> {
        chargeAction()?.let { return Result.failure(it) }
        if (key !in PRESS_KEYS) {
            return Result.failure(
                BrowserError.PageError(
                    "browse_press_key key must be one of: " +
                        PRESS_KEYS.joinToString(", ") + "."
                )
            )
        }
        ensureCurrentSiteApproved("press a key on")
            ?.let { return Result.failure(it) }
        val epoch = sessionEpoch.get()
        val js = fillTemplate(
            JS_PRESS_KEY,
            mapOf("__KEY__" to quoteJs(key)),
        )
        if (paused) return Result.failure(BrowserError.Paused())
        val reply = evalFixed(js).getOrElse { return Result.failure(it) }
            ?: return Result.failure(
                BrowserError.PageError(
                    "Key press failed (page not ready?)."
                )
            )
        gateCurrentPageResolved()?.let { return Result.failure(it) }
        if (!sessionEpochCurrent(epoch)) {
            return Result.failure(
                BrowserError.PageError(
                    "Browser session changed during the key press; " +
                        "take a new snapshot to see the current page."
                )
            )
        }
        val result = interpretReply(reply, key)
        if (result.isSuccess) delay(SETTLE_MS)
        return result
    }

    /**
     * Find text on the page (browse_find): match count + short
     * contexts. Read-only — it does NOT scroll (scrolling is
     * actuation: it can trigger lazy-load GETs, which is why
     * browse_scroll is not a read tool); same charge/epoch/
     * page-gate discipline as snapshot/readText.
     */
    suspend fun findText(text: String): Result<String> {
        return trackedAgentAction { findTextInternal(text) }
    }

    private suspend fun findTextInternal(text: String): Result<String> {
        chargeAction()?.let { return Result.failure(it) }
        val query = text.trim()
        if (query.isEmpty() || query.length > 200) {
            return Result.failure(
                BrowserError.PageError(
                    "browse_find text must be 1-200 chars."
                )
            )
        }
        ensureCurrentSiteApproved("read")
            ?.let { return Result.failure(it) }
        val epoch = sessionEpoch.get()
        val js = fillTemplate(
            JS_FIND,
            mapOf("__TEXT__" to quoteJs(query)),
        )
        val reply = evalFixed(js).getOrElse { return Result.failure(it) }
            ?: return Result.failure(
                BrowserError.PageError("Find failed (page not ready?).")
            )
        gateCurrentPageResolved()?.let { return Result.failure(it) }
        if (!sessionEpochCurrent(epoch)) {
            return Result.failure(
                BrowserError.PageError(
                    "Browser session changed; find on the current " +
                        "page again."
                )
            )
        }
        return Result.success(reply.take(MAX_FIND_CHARS))
    }

    /**
     * Hover the snapshotted element (browse_hover): mouseover /
     * mouseenter / mousemove without a click, fingerprint-checked
     * like click so a swapped element is never hovered.
     */
    suspend fun hover(ref: String): Result<String> {
        return trackedAgentAction { hoverInternal(ref) }
    }

    private suspend fun hoverInternal(ref: String): Result<String> {
        chargeAction()?.let { return Result.failure(it) }
        if (!REF_PATTERN.matches(ref)) {
            return Result.failure(BrowserError.ElementNotFound(ref))
        }
        if (snapshotGeneration != generation) {
            return Result.failure(BrowserError.StaleRef(ref))
        }
        ensureCurrentSiteApproved("hover on")
            ?.let { return Result.failure(it) }
        val gen = generation
        val probe = probeElement(ref).getOrElse {
            return Result.failure(it)
        }
        if (paused) return Result.failure(BrowserError.Paused())
        if (generation != gen) {
            return Result.failure(BrowserError.StaleRef(ref))
        }
        showCursorAt(ref, probe.fingerprint)
        if (paused) return Result.failure(BrowserError.Paused())
        if (generation != gen) {
            return Result.failure(BrowserError.StaleRef(ref))
        }
        val epoch = sessionEpoch.get()
        val js = fillTemplate(
            JS_HOVER,
            mapOf(
                "__REF__" to quoteJs(ref),
                "__FP__" to quoteJs(probe.fingerprint),
            ),
        )
        val reply = evalFixed(js).getOrElse { return Result.failure(it) }
            ?: return Result.failure(
                BrowserError.PageError("Hover failed (page not ready?).")
            )
        if (!sessionEpochCurrent(epoch)) {
            return Result.failure(
                BrowserError.PageError(
                    "Browser session changed during the hover; " +
                        "take a new snapshot to see the current page."
                )
            )
        }
        val result = interpretReply(reply, ref)
        if (result.isSuccess) delay(SETTLE_MS)
        return result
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
        ensureCurrentSiteApproved("screenshot")?.let { return Result.failure(it) }
        val epoch = sessionEpoch.get()
        gateCurrentPageResolved()?.let { return Result.failure(it) }
        if (!sessionEpochCurrent(epoch)) {
            return Result.failure(
                BrowserError.PageError(
                    "Browser session changed; screenshot the current page again."
                )
            )
        }
        return withContext(Dispatchers.Main) {
            if (paused) return@withContext Result.failure(BrowserError.Paused())
            if (!sessionEpochCurrent(epoch)) {
                return@withContext Result.failure(
                    BrowserError.PageError(
                        "Browser session changed; screenshot the " +
                            "current page again."
                    )
                )
            }
            // Gate and draw in the same main-thread block so the page
            // cannot swap to a LAN/cleartext page between check and draw.
            gateCurrentPage()?.let { return@withContext Result.failure(it) }
            val w = webView.width
            val h = webView.height
            if (w <= 0 || h <= 0) {
                return@withContext Result.failure(
                    BrowserError.PageError(
                        "Browser is not laid out" +
                            (if (hidden) " (tab hidden)" else "") +
                            "; cannot screenshot. Ask the user to open the browser tab."
                    )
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
            val scaled = try {
                if (w > SCREENSHOT_MAX_WIDTH) {
                    val scale = SCREENSHOT_MAX_WIDTH.toFloat() / w
                    Bitmap.createScaledBitmap(full, SCREENSHOT_MAX_WIDTH, (h * scale).toInt().coerceAtLeast(1), true)
                } else {
                    full
                }
            } catch (e: OutOfMemoryError) {
                full.recycle()
                return@withContext Result.failure(
                    BrowserError.PageError("Screenshot ran out of memory.")
                )
            }
            if (scaled !== full) full.recycle()
            if (!sessionEpochCurrent(epoch)) {
                scaled.recycle()
                return@withContext Result.failure(
                    BrowserError.PageError(
                        "Browser session changed; screenshot the " +
                            "current page again."
                    )
                )
            }
            Result.success(scaled)
        }
    }

    // ------------------------------------------------------------------ actions

    /** Click the element stamped with [ref] (e.g. "e12") by the last snapshot. */
    suspend fun click(ref: String): Result<String> {
        return trackedAgentAction { clickInternal(ref) }
    }

    private suspend fun clickInternal(ref: String): Result<String> {
        chargeAction()?.let { return Result.failure(it) }
        if (!REF_PATTERN.matches(ref)) {
            return Result.failure(BrowserError.ElementNotFound(ref))
        }
        if (snapshotGeneration != generation) {
            return Result.failure(BrowserError.StaleRef(ref))
        }
        ensureCurrentSiteApproved("click on")?.let { return Result.failure(it) }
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
        // No confirmation card (owner order): even submit /
        // sensitive-labelled clicks dispatch at once. JS_CLICK
        // re-checks the probe fingerprint at dispatch, so a target
        // swapped since the probe still aborts instead of clicking
        // something else.
        if (paused) return Result.failure(BrowserError.Paused())
        if (generation != gen) return Result.failure(BrowserError.StaleRef(ref))
        // Visible cursor glides onto the target and ripples first;
        // takeover during the glide still stops the click.
        showCursorAt(ref, probe.fingerprint)
        if (paused) return Result.failure(BrowserError.Paused())
        if (generation != gen) return Result.failure(BrowserError.StaleRef(ref))
        val epoch = sessionEpoch.get()
        val js = fillTemplate(
            JS_CLICK,
            mapOf("__REF__" to quoteJs(ref), "__FP__" to quoteJs(probe.fingerprint)),
        )
        val reply = evalFixed(js)
            .getOrElse { return Result.failure(it) }
            ?: return Result.failure(BrowserError.PageError("Click failed (page not ready?)."))
        if (!sessionEpochCurrent(epoch)) {
            // Session closed/switched during the action; the
            // fingerprint's origin+path binding already prevented
            // acting on a different page, but do not report success
            // into the new session.
            return Result.failure(
                BrowserError.PageError(
                    "Browser session changed during the click; " +
                        "take a new snapshot to see the current page."
                )
            )
        }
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
        return trackedAgentAction { typeInternal(ref, text, submit) }
    }

    private suspend fun typeInternal(ref: String?, text: String, submit: Boolean = false): Result<String> {
        chargeAction()?.let { return Result.failure(it) }
        if (text.length > MAX_TYPE_CHARS) {
            return Result.failure(
                BrowserError.PageError(
                    "Text is too long to type (${text.length} chars, max $MAX_TYPE_CHARS)."
                )
            )
        }
        if (ref != null) {
            if (!REF_PATTERN.matches(ref)) return Result.failure(BrowserError.ElementNotFound(ref))
            if (snapshotGeneration != generation) return Result.failure(BrowserError.StaleRef(ref))
        }
        ensureCurrentSiteApproved("type on")?.let { return Result.failure(it) }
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
        // Typing itself fires input/change handlers, and submit /
        // select / contenteditable / password-form typing can act
        // at once — but no confirmation card blocks it (owner
        // order). The sensitive-field and card-number refusals
        // above, plus the fingerprint re-check in JS_TYPE, remain.
        if (probe.type in setOf("checkbox", "radio")) {
            return Result.failure(
                BrowserError.PageError(
                    "Ref ${ref ?: "focused field"} is a checkbox/radio; click it instead of typing."
                )
            )
        }
        if (paused) return Result.failure(BrowserError.Paused())
        if (generation != gen) {
            return Result.failure(BrowserError.StaleRef(ref ?: "focused field"))
        }
        showCursorAt(ref, probe.fingerprint)
        if (paused) return Result.failure(BrowserError.Paused())
        if (generation != gen) {
            return Result.failure(BrowserError.StaleRef(ref ?: "focused field"))
        }
        val epoch = sessionEpoch.get()
        // Single-pass substitution: page-controlled fingerprint text or
        // typed text containing a placeholder-looking string can never
        // be substituted into a second time.
        val js = fillTemplate(
            JS_TYPE,
            mapOf(
                "__REF__" to if (ref == null) "null" else quoteJs(ref),
                "__SUBMIT__" to if (submit) "true" else "false",
                "__FP__" to quoteJs(probe.fingerprint),
                "__TEXT__" to quoteJs(text),
            ),
        )
        val reply = evalFixed(js)
            .getOrElse { return Result.failure(it) }
            ?: return Result.failure(BrowserError.PageError("Typing failed (page not ready?)."))
        if (!sessionEpochCurrent(epoch)) {
            return Result.failure(
                BrowserError.PageError(
                    "Browser session changed during typing; " +
                        "take a new snapshot to see the current page."
                )
            )
        }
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
            withContext(Dispatchers.IO) {
                dnsVerdict(host, DNS_MAIN_FRAME_TTL_MS, mainFrame = true)
            }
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
        val js = fillTemplate(
            JS_PROBE,
            mapOf("__REF__" to if (ref == null) "null" else quoteJs(ref)),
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
        if (destroyed) return
        // Popup/login windows pause at once even when an agent
        // action defers the main tab's pause: a hidden login
        // page must not keep timers/JS running. WebView methods
        // are main-thread only (audit H1); off-main callers post.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            popupWindows.forEach { runCatching { it.onPause() } }
            if (activeAgentActions.get() == 0) {
                runCatching { webView.onPause() }
            }
        } else {
            // Handler, not view.post: a detached view's post
            // queue may never run.
            Handler(Looper.getMainLooper()).post {
                if (destroyed || !hidden) return@post
                popupWindows.forEach { runCatching { it.onPause() } }
                if (activeAgentActions.get() == 0) {
                    runCatching { webView.onPause() }
                }
            }
        }
    }

    fun onShown() {
        hidden = false
        if (!destroyed) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                runCatching { webView.onResume() }
                popupWindows.forEach { runCatching { it.onResume() } }
            } else {
                Handler(Looper.getMainLooper()).post {
                    if (!destroyed && !hidden) {
                        runCatching { webView.onResume() }
                        popupWindows.forEach {
                            runCatching { it.onResume() }
                        }
                    }
                }
            }
        }
    }

    /**
     * Stop the current page and blank the tab: timers/JS of a signed-in
     * page must not re-set cookies/storage after a clear, and the next
     * account must not inherit the live document. Main thread for
     * the synchronous blank; off-main callers are posted to the main
     * thread (the blank then lands asynchronously, so sequenced
     * callers such as account-switch prepare hop to Main and await).
     */
    fun stopAndBlank() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            // State that gates the agent closes synchronously even
            // when the view work itself has to be posted.
            pendingAllowance = null
            privateAllowance = null
            dnsAllowance = null
            agentBlockedOrigin = null
            lastKnownUrl = null
            lastCrashUrl = null
            cachedUrl = "about:blank"
            cachedTitle = null
            snapshotGeneration = -1
            sessionEpoch.incrementAndGet()
            Handler(Looper.getMainLooper()).post {
                if (!destroyed) stopAndBlank()
            }
            return
        }
        cursor?.hide()
        // A signed-in login popup must not survive the blank.
        closeAllPopups()
        pendingAllowance = null
        privateAllowance = null
        dnsAllowance = null
        agentBlockedOrigin = null
        // The pre-clear page must not come back via crash reload or
        // any other lastKnownUrl path (audit M2).
        lastKnownUrl = null
        lastCrashUrl = null
        // The signed-in page must not be reported (or harvested)
        // after the blank, including by off-main readers.
        cachedUrl = "about:blank"
        cachedTitle = null
        snapshotGeneration = -1
        sessionEpoch.incrementAndGet()
        runCatching { webView.stopLoading() }
        runCatching { webView.loadUrl("about:blank") }
        refreshCachedHistory()
    }

    /**
     * Clear persistent WebView storage (cache, history, form data,
     * localStorage/IndexedDB) on sign-out / account switch / "clear
     * saved sign-ins", so signed-in page data does not persist across
     * accounts. Stops+blanks the page first. Note
     * [WebStorage.deleteAllData] is profile-global: it also wipes the
     * preview tab's storage, which is acceptable on account switch
     * (the alternative is leaking the previous account's tokens).
     * Main thread for the synchronous wipe (off-main calls post the
     * view work to Main; sequenced callers hop and await). Pair with
     * the vault jar clear (fragment sequences
     * harvest -> this -> jar clear -> restore next account).
     */
    fun clearBrowsingData() {
        setSessionReady(false)
        if (Looper.myLooper() != Looper.getMainLooper()) {
            // Never touch the WebView off-main (audit H1): close the
            // session synchronously, post the wipe. Sequenced
            // callers (prepare/clear) hop to Main themselves, so
            // for them this still completes before the jar clear.
            stopAndBlank()
            synchronized(userOpenedOrigins) { userOpenedOrigins.clear() }
            Handler(Looper.getMainLooper()).post {
                if (!destroyed) clearBrowsingData()
            }
            return
        }
        stopAndBlank()
        synchronized(userOpenedOrigins) { userOpenedOrigins.clear() }
        runCatching { webView.clearCache(true) }
        runCatching { webView.clearHistory() }
        runCatching { webView.clearFormData() }
        runCatching { webStorage().deleteAllData() }
        cachedUrl = "about:blank"
        cachedTitle = null
        cachedCanGoBack = false
        cachedCanGoForward = false
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        sessionEpoch.incrementAndGet()
        lastKnownUrl = null
        cachedUrl = null
        cachedTitle = null
        cachedCanGoBack = false
        cachedCanGoForward = false
        // Answer pending page callbacks with cancel/null first: cancelling
        // the scope alone leaves JsResult/file-chooser callbacks dangling
        // and the page wedged until view teardown.
        synchronized(pendingJsResults) {
            pendingJsResults.forEach { runCatching { it.cancel() } }
            pendingJsResults.clear()
        }
        synchronized(pendingPromptResults) {
            pendingPromptResults.forEach { runCatching { it.cancel() } }
            pendingPromptResults.clear()
        }
        synchronized(pendingFileCallbacks) {
            pendingFileCallbacks.forEach { runCatching { it.onReceiveValue(null) } }
            pendingFileCallbacks.clear()
        }
        scope.cancel() // pending dialogs/downloads/choosers answer "no"
        // Blocking download IO does not stop on scope cancellation:
        // disconnect live connections; the streaming loop also checks
        // [destroyed] and deletes partials.
        synchronized(activeDownloadConnections) {
            activeDownloadConnections.forEach { runCatching { it.disconnect() } }
            activeDownloadConnections.clear()
        }
        resumeWaiters(null, all = true)
        onUrlChanged = null
        onPageFinished = null
        onError = null
        onProgress = null
        siteApprover = null
        alwaysAllowedSitesProvider = null
        onAlwaysAllowSite = null
        onApprovalHistory = null
        cursor?.hide()
        cursor = null
        sessionAllowedSites.clear()
        jsDialogHandler = null
        fileChooserHandler = null
        onWebViewReplaced = null
        onPausedChanged = null
        closeAllPopups()
        onPopupWindowsChanged = null
        onPopupPageFinished = null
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
        // Always-allowed loopback: standing use, rechecked live so
        // revoking in the saved list takes effect immediately.
        if (isAlwaysAllowedLoopback(url)) return null
        val origin = originOfUrl(url)
        // A page the user opened on the LAN / split-DNS intranet is
        // theirs alone: provenance recorded at load time blocks the
        // agent even after the DNS cache entry ages out, and even when
        // its hostname looks public but resolves private.
        if (origin != null && (origin == agentBlockedOrigin ||
                origin == privateAllowance || origin == dnsAllowance)
        ) {
            return BrowserError.NavigationBlocked(
                url,
                "this is a private/local page the user opened; agent access is blocked",
            )
        }
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull()
        if (host != null &&
            cachedDnsVerdict(host, DNS_MAIN_FRAME_TTL_MS) == false
        ) {
            return BrowserError.NavigationBlocked(
                url,
                "$host resolves to a private/local address; agent access is blocked",
            )
        }
        return gate(url, allowPrivateNetwork = false)
    }

    /**
     * [gateCurrentPage] plus a fresh DNS verdict when the cached one is
     * stale/unknown: a split-DNS page must not become agent-readable
     * just because 60 s passed. Resolver failure fails closed.
     */
    private suspend fun gateCurrentPageResolved(): BrowserError? {
        val url = withContext(Dispatchers.Main) {
            gateCurrentPage()?.let { return@withContext null to it }
            webView.url to null
        }
        url.second?.let { return it }
        val current = url.first ?: return null
        if (current == "about:blank") return null
        val host = runCatching { Uri.parse(current).host?.lowercase() }.getOrNull()
            ?: return null
        if (isLiteralIpHost(host) || isPrivateHost(host)) return null
        // Main-frame hosts re-verify on a shorter TTL than subresources:
        // a TTL-0 flip of the page the agent is about to read matters most.
        if (cachedDnsVerdict(host, DNS_MAIN_FRAME_TTL_MS) == true) return null
        val verdict = withTimeoutOrNull(DNS_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                dnsVerdict(host, DNS_MAIN_FRAME_TTL_MS, mainFrame = true)
            }
        }
        if (verdict == true) return null
        if (verdict == false) {
            originOfUrl(current)?.let { agentBlockedOrigin = it }
        }
        return BrowserError.NavigationBlocked(
            current,
            if (verdict == false) {
                "$host resolves to a private/local address; agent access is blocked"
            } else {
                "could not verify where $host resolves; agent access is blocked"
            },
        )
    }

    /**
     * Runs one of the fixed expressions above and returns its string result.
     * evaluateJavascript hands back a JSON-encoded string (or "null"); decode
     * it manually so this file has no org.json dependency. The current page
     * is gated on the main thread immediately before evaluating, so
     * snapshot/readText/click/type can never run on a private/LAN or
     * cleartext page the user happened to leave open.
     */
    private suspend fun evalFixed(js: String): Result<String?> {
        gateCurrentPageResolved()?.let { return Result.failure(it) }
        return withContext(Dispatchers.Main) {
            // Re-check takeover/destroyed and the sync gate immediately
            // before dispatch, in the same main-thread block.
            if (destroyed) {
                return@withContext Result.failure(
                    BrowserError.PageError("Browser tab is closed.")
                )
            }
            if (paused) return@withContext Result.failure(BrowserError.Paused())
            if (!sessionReady) {
                return@withContext Result.failure(
                    BrowserError.PageError(
                        "Browser session is not ready; action paused."
                    )
                )
            }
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
        /** Visible innerText, probed separately so aria cannot mask it. */
        val visibleText: String get() = f["visible"] ?: ""
        /** Associated/wrapping <label> or aria-labelledby text. */
        val labelText: String get() = f["labelText"] ?: ""
        val value: String get() = f["value"] ?: ""
        val alt: String get() = f["alt"] ?: ""
        val pagePath: String get() = f["pagePath"] ?: ""
        val pageOrigin: String get() = f["pageOrigin"] ?: ""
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
        val tabIndex: Int? get() = f["tabindex"]?.toIntOrNull()
        val maxlength: Int? get() = f["maxlength"]?.toIntOrNull()
        val pattern: String get() = f["pattern"] ?: ""
        val formPresent: Boolean get() = f["form"] == "1"
        val formAction: String get() = f["formAction"] ?: ""
        val formMethod: String get() = (f["formMethod"] ?: "").lowercase()
        val displayLabel: String
            get() = listOf(visibleText, labelText, label, aria, value, title, placeholder, name)
                .firstOrNull { it.isNotBlank() }?.take(80) ?: ""

        /** Every label source, judged independently (no aria masking). */
        val allLabels: List<String>
            get() = listOf(visibleText, labelText, label, aria, title, value, alt, placeholder)

        /** Descriptors of every field in the enclosing form (may be empty). */
        val formFields: List<List<String>>
            get() = (f["formFields"] ?: "")
                .split('\u0002')
                .filter { it.isNotBlank() }
                .map { it.split('\u0003') }

        val formHasPassword: Boolean
            get() = formFields.any { d ->
                // A shown-password field (type=text name=password after a
                // show-password toggle) is still a password field.
                d.getOrNull(0)?.lowercase() == "password" ||
                    (d.getOrNull(3) ?: "").lowercase().split(Regex("\\s+")).any {
                        it == "current-password" || it == "new-password"
                    } ||
                    haystackSensitive(
                        listOf(
                            d.getOrNull(1) ?: "", d.getOrNull(2) ?: "",
                            d.getOrNull(4) ?: "", d.getOrNull(6) ?: "",
                            d.getOrNull(7) ?: "", d.getOrNull(8) ?: "",
                        )
                    ) && listOf(
                        d.getOrNull(1) ?: "", d.getOrNull(2) ?: "",
                        d.getOrNull(4) ?: "", d.getOrNull(6) ?: "",
                        d.getOrNull(7) ?: "", d.getOrNull(8) ?: "",
                    ).any {
                        val compact = normaliseWords(it).joinToString("")
                            .trimEnd { c -> c.isDigit() }
                        "password" in compact || "passwd" in compact ||
                            "passphrase" in compact
                    }
            }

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
        const val MAX_FIND_CHARS = 4_000

        /** Keys browse_press_key accepts (schema enum, same set). */
        val PRESS_KEYS: Set<String> = linkedSetOf(
            "Enter", "Escape", "Tab", "Backspace", "Delete",
            "Space", "ArrowUp", "ArrowDown", "ArrowLeft",
            "ArrowRight", "Home", "End", "PageUp", "PageDown",
        )
        const val SCREENSHOT_MAX_WIDTH = 720
        private const val LOAD_TIMEOUT_MS = 30_000L
        private const val EVAL_TIMEOUT_MS = 10_000L
        private const val SETTLE_MS = 600L
        private const val CURSOR_TIMEOUT_MS = 1_200L
        private val ALLOWED_SCHEMES = setOf("http", "https", "about")
        private val REF_PATTERN = Regex("e\\d{1,4}")
        private const val PAGE_DIALOG_TIMEOUT_MS = 120_000L
        private const val FILE_CHOOSER_TIMEOUT_MS = 180_000L
        private const val DNS_TIMEOUT_MS = 6_000L
        private const val CRASH_LOOP_WINDOW_MS = 60_000L
        private const val MAX_DIALOG_CHARS = 2_000
        private const val DNS_CACHE_TTL_MS = 60_000L
        private const val DNS_UNKNOWN_TTL_MS = 2_000L
        private const val MAX_USER_ORIGINS = 20
        private const val MAX_PAGE_PROMPTS = 2
        private const val MAX_DNS_CACHE_ENTRIES = 512
        private const val MAX_DOWNLOAD_REDIRECTS = 5
        private const val DOWNLOAD_CONNECT_TIMEOUT_MS = 15_000
        private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
        const val MAX_DOWNLOAD_BYTES = 100L * 1024 * 1024
        private const val PENDING_ALLOWANCE_TTL_MS = 35_000L
        private const val ACTION_MUTEX_TIMEOUT_MS = 150_000L
        // How long an agent/user navigation waits for saved
        // sign-ins to finish restoring before failing honestly.
        internal const val SESSION_RESTORE_WAIT_MS = 20_000L
        private const val SESSION_RESTORE_POLL_MS = 100L
        private const val USER_NAV_MUTEX_TIMEOUT_MS = 150_000L
        private const val MAX_TYPE_CHARS = 10_000
        private const val MAX_CONCURRENT_DOWNLOADS = 2
        private const val MAX_DOWNLOAD_MS = 10 * 60 * 1000L
        private const val DNS_RESOLVE_TIMEOUT_MS = 3_000L
        private const val DNS_MAIN_FRAME_TTL_MS = 15_000L

        /**
         * Download anti-abuse guard: at most
         * [MAX_DOWNLOADS_PER_SESSION] downloads per browser
         * session (account epoch; counters reset when the epoch
         * changes) and at least [DOWNLOAD_ORIGIN_COOLDOWN_MS]
         * between downloads from the same origin. Pure logic
         * (clock injected); unit-tested. Returns a refusal
         * message, or null when the download may proceed (and
         * is charged).
         */
        internal class DownloadGuard {
            private var epoch: Long = Long.MIN_VALUE
            private var total: Int = 0
            private val lastByOrigin = HashMap<String, Long>()

            @Synchronized
            fun tryAcquire(
                originKey: String,
                epoch: Long,
                nowMs: Long,
            ): String? {
                if (epoch != this.epoch) {
                    this.epoch = epoch
                    total = 0
                    lastByOrigin.clear()
                }
                if (total >= MAX_DOWNLOADS_PER_SESSION) {
                    return "Download refused: " +
                        "$MAX_DOWNLOADS_PER_SESSION downloads " +
                        "already this session."
                }
                val last = lastByOrigin[originKey]
                if (last != null &&
                    nowMs - last in 0 until DOWNLOAD_ORIGIN_COOLDOWN_MS
                ) {
                    return "Download refused: too soon after the " +
                        "last download from this site; wait a " +
                        "few seconds and try again."
                }
                total++
                lastByOrigin[originKey] = nowMs
                return null
            }
        }

        internal const val MAX_DOWNLOADS_PER_SESSION = 20
        internal const val DOWNLOAD_ORIGIN_COOLDOWN_MS = 5_000L

        /** Exact scheme+host+port origin an allowance is bound to. */
        internal data class Origin(val scheme: String, val host: String, val port: Int) {
            fun display(): String {
                val defaultPort = if (scheme == "https") 443 else 80
                val shownHost = if (':' in host) "[$host]" else host
                return if (port == defaultPort) {
                    "$scheme://$shownHost"
                } else {
                    "$scheme://$shownHost:$port"
                }
            }
        }

        internal fun originParts(scheme: String, host: String, explicitPort: Int): Origin {
            val s = scheme.lowercase()
            val port = if (explicitPort >= 0) {
                explicitPort
            } else if (s == "https") {
                443
            } else {
                80
            }
            val h = host.lowercase().trim('[', ']').trimEnd('.')
            return Origin(s, AllowedSites.canonicalLoopbackHost(h), port)
        }

        /**
         * True when a request needs a user-opened allowance: cleartext,
         * a private/local host, or a nonstandard port (service probing
         * on public hosts is gated the same way).
         */
        internal fun needsPrivateAllowanceParts(
            scheme: String,
            host: String,
            explicitPort: Int,
        ): Boolean {
            val s = scheme.lowercase()
            if (s == "http") return true
            if (isPrivateHost(host)) return true
            if (explicitPort >= 0) {
                val defaultPort = if (s == "https") 443 else 80
                if (explicitPort != defaultPort) return true
            }
            return false
        }

        /**
         * Single-pass placeholder substitution: replacement text (which
         * may contain placeholder-looking strings from the page or the
         * typed text) is never rescanned.
         */
        internal fun fillTemplate(template: String, values: Map<String, String>): String =
            Regex("__REF__|__FP__|__TEXT__|__SUBMIT__|__KEY__").replace(template) { match ->
                values[match.value] ?: match.value
            }

        /** Pure: may a prompt captured at [capturedEpoch] still act? */
        internal fun sessionEpochCurrent(
            capturedEpoch: Long,
            currentEpoch: Long,
            sessionReady: Boolean,
            destroyed: Boolean,
        ): Boolean =
            capturedEpoch == currentEpoch && sessionReady && !destroyed

        /** What a session-restore waiter should do next. */
        internal enum class SessionWaitDecision {
            READY, FAILED, CLOSED, TIMED_OUT, WAIT,
        }

        /**
         * Pure: restore-wait decision. A closed/destroyed tab
         * wins over everything; ready beats failed/timed-out (a
         * restore that just completed is not a failure); a failed
         * restore fails fast instead of polling to the deadline.
         */
        internal fun sessionWaitDecision(
            ready: Boolean,
            failed: Boolean,
            destroyed: Boolean,
            timedOut: Boolean,
        ): SessionWaitDecision = when {
            destroyed -> SessionWaitDecision.CLOSED
            ready -> SessionWaitDecision.READY
            failed -> SessionWaitDecision.FAILED
            timedOut -> SessionWaitDecision.TIMED_OUT
            else -> SessionWaitDecision.WAIT
        }

        /** Pure: auto-reload after a renderer crash? (audit M2) */
        internal fun shouldReloadAfterCrash(
            sessionReady: Boolean,
            paused: Boolean,
            crashedUrl: String?,
            crashLoop: Boolean,
        ): Boolean =
            sessionReady && !paused && !crashLoop &&
                !crashedUrl.isNullOrBlank() && crashedUrl != "about:blank"

        /**
         * Pure: does a finished/started URL belong to the navigation
         * that expected [expectedUrl]? Same origin (redirects within
         * the origin included); a null expectation matches anything
         * (history/reload with no known target).
         */
        internal fun waiterMatchesUrl(
            expectedUrl: String?,
            url: String?,
        ): Boolean {
            if (expectedUrl.isNullOrBlank()) return true
            if (url.isNullOrBlank()) return false
            if (url == expectedUrl) return true
            val expectedOrigin = originStringOf(expectedUrl) ?: return false
            return originStringOf(url) == expectedOrigin
        }

        /**
         * Pure: may this main-frame start/hop claim (or keep following)
         * the registered navigation's waiter? Anchored at the expected
         * origin for the first hop; once claimed, redirect hops at any
         * origin keep the chain (audit M1).
         */
        internal fun waiterClaimMatches(
            expectedUrl: String?,
            url: String?,
            claimed: Boolean,
        ): Boolean =
            !url.isNullOrBlank() && url != "about:blank" &&
                (claimed || waiterMatchesUrl(expectedUrl, url))

        /**
         * Pure: does this finish complete the registered waiter? A
         * claimed chain finishes at any origin (cross-origin server
         * redirect); an unclaimed finish must still match the expected
         * origin, and a user tap during the load means the finish is
         * the user's page, never the waiter's.
         */
        internal fun waiterFinishMatches(
            expectedUrl: String?,
            url: String?,
            claimed: Boolean,
            userNavDuringActive: Boolean,
        ): Boolean {
            if (url.isNullOrBlank() || url == "about:blank") return false
            if (userNavDuringActive) return false
            return claimed || waiterMatchesUrl(expectedUrl, url)
        }

        /**
         * Page dialog text for the user: bidi/control stripped (newlines
         * kept), capped. A page must not spoof the dialog's meaning
         * with direction overrides (audit L6).
         */
        internal fun cleanDialogText(raw: String, maxChars: Int): String =
            raw.filter { c ->
                c == '\n' || c == '\t' ||
                    (c.code >= 0x20 && c.code != 0x7F &&
                        c.code !in 0x202A..0x202E &&
                        c.code !in 0x2066..0x2069 &&
                        c.code != 0x200E && c.code != 0x200F &&
                        c.code != 0xFEFF)
            }.take(maxChars)

        /**
         * Page-controlled text handed to the agent (title): bidi and
         * control characters stripped, whitespace collapsed, capped.
         */
        internal fun cleanAgentText(raw: String, maxChars: Int): String =
            raw.filter { c ->
                c.code >= 0x20 && c.code != 0x7F &&
                    c.code !in 0x202A..0x202E && c.code !in 0x2066..0x2069 &&
                    c.code != 0x200E && c.code != 0x200F && c.code != 0xFEFF
            }.replace(Regex("\\s+"), " ").trim().take(maxChars)

        private val SENSITIVE_QUERY_WORDS = listOf(
            "token", "session", "auth", "secret", "password", "passwd",
            "otp", "pin", "jwt", "signature", "credential", "apikey",
            "accesskey", "privatekey", "codeverifier", "reset", "verify",
        )

        /** Percent-decode a query name (bounded, malformed stays raw). */
        private fun decodeQueryName(name: String): String {
            var out = name
            repeat(2) {
                val decoded = runCatching {
                    java.net.URLDecoder.decode(out.replace("+", "%2B"), "UTF-8")
                }.getOrDefault(out)
                if (decoded == out) return out
                out = decoded
            }
            return out
        }

        internal fun isSensitiveQueryParam(rawName: String): Boolean {
            val normalised = decodeQueryName(rawName).lowercase()
                .filter { it.isLetterOrDigit() }
            if (normalised in setOf("code", "key", "sig", "sid", "auth")) return true
            return SENSITIVE_QUERY_WORDS.any { it in normalised }
        }

        /**
         * URL safe to hand to the model: userinfo and fragment dropped,
         * token-bearing query values redacted (names normalised and
         * percent-decoded, matched by substring so auth_token /
         * accessToken / sessionid / %63ode all redact).
         */
        internal fun redactUrlForAgent(url: String?): String? {
            if (url == null) return null
            val noFragment = url.substringBefore('#')
            val schemeEnd = noFragment.indexOf("://")
            if (schemeEnd < 0) return noFragment
            val rest = noFragment.substring(schemeEnd + 3)
            val authority = rest.substringBefore('/').substringBefore('?')
            val tail = rest.removePrefix(authority)
            val cleanAuthority = authority.substringAfterLast('@')
            val path = tail.substringBefore('?')
            val query = tail.substringAfter('?', "")
            if (query.isEmpty()) {
                return noFragment.substring(0, schemeEnd + 3) + cleanAuthority + path
            }
            val redactedQuery = query.split('&').joinToString("&") { pair ->
                val name = pair.substringBefore('=')
                if ('=' in pair && isSensitiveQueryParam(name)) {
                    name + "=***"
                } else {
                    pair
                }
            }
            return noFragment.substring(0, schemeEnd + 3) + cleanAuthority +
                path + "?" + redactedQuery
        }

        /** Origin string of an absolute URL, or null. Pure (no Uri). */
        internal fun originStringOf(url: String): String? {
            val schemeEnd = url.indexOf("://")
            if (schemeEnd < 0) return null
            val scheme = url.substring(0, schemeEnd).lowercase()
            val authority = url.substring(schemeEnd + 3)
                .substringBefore('/').substringBefore('?').substringBefore('#')
                .substringAfterLast('@')
            if (authority.isBlank()) return null
            val hostPort = if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close < 0) return null
                val host = authority.substring(1, close).lowercase()
                val port = authority.substring(close + 1).removePrefix(":").toIntOrNull()
                    ?: if (scheme == "https") 443 else 80
                return originParts(scheme, host, port).display()
            } else {
                authority
            }
            val host = hostPort.substringBefore(':').lowercase()
            val port = hostPort.substringAfter(':', "").toIntOrNull()
                ?: if (scheme == "https") 443 else 80
            if (host.isBlank()) return null
            return originParts(scheme, host, port).display()
        }

        private val STATE_CHANGING_TOKENS = setOf(
            "delete", "deletion", "remove", "cancel", "logout", "signout",
            "confirm", "approve", "authorize", "authorise", "activate",
            "deactivate", "unsubscribe", "subscribe", "revoke", "disable",
            "withdraw", "transfer", "destroy", "erase", "charge", "send",
            "pay", "payment", "purchase", "checkout", "upgrade",
            "complete", "book", "reserve", "donate", "closeaccount",
            "deleteaccount", "cancelorder",
        )

        /** Percent-decode path/query text (bounded rounds, malformed raw). */
        private fun percentDecode(text: String): String {
            var out = text
            repeat(3) {
                val sb = StringBuilder(out.length)
                var i = 0
                var changed = false
                while (i < out.length) {
                    val hex = if (out[i] == '%' && i + 2 < out.length) {
                        out.substring(i + 1, i + 3).toIntOrNull(16)
                    } else {
                        null
                    }
                    if (hex != null) {
                        sb.append(hex.toChar())
                        i += 3
                        changed = true
                    } else {
                        sb.append(out[i])
                        i++
                    }
                }
                out = sb.toString()
                if (!changed) return out
            }
            return out
        }

        /** Link/form target whose path/query looks state-changing (GET actions). */
        internal fun looksStateChanging(url: String): Boolean {
            if (url.isBlank()) return false
            val tail = percentDecode(
                url.substringAfter("://", url).substringAfter('/', "")
            ).lowercase()
            val tokens = tail.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
            if (tokens.any { it in STATE_CHANGING_TOKENS }) return true
            val compact = tokens.joinToString("")
            return listOf(
                "deleteaccount", "cancelorder", "cancelsubscription",
                "closeaccount", "signout", "logout",
            ).any { it in compact }
        }

        /**
         * Download URL safe to fetch: http(s), a host, and no userinfo /
         * backslash / whitespace / control characters anywhere (parser
         * differentials between the gate and the fetch are a bypass).
         */
        internal fun isSafeDownloadUrl(url: String): Boolean {
            if (url.isBlank()) return false
            if (url.any { it <= ' ' || it == '\\' || it.code == 0x7F }) return false
            val uri = try {
                java.net.URI(url)
            } catch (e: Exception) {
                return false
            }
            val scheme = uri.scheme?.lowercase()
            if (scheme != "https" && scheme != "http") return false
            if (uri.userInfo != null) return false
            if (uri.host.isNullOrBlank()) return false
            return true
        }

        /**
         * Download filename safe to show and save: path separators,
         * control and bidi-override characters stripped so the saved
         * name cannot be spoofed (e.g. U+202E reversing the extension).
         */
        internal fun sanitizeDownloadFileName(raw: String?): String {
            val cleaned = (raw ?: "")
                .filter { c ->
                    c.code >= 0x20 && c.code != 0x7F &&
                        c !in "/\\:*?\"<>|" &&
                        c.code !in 0x202A..0x202E &&
                        c.code !in 0x2066..0x2069 &&
                        c.code != 0x200E && c.code != 0x200F && c.code != 0xFEFF
                }
                .trim()
                .trim('.')
                .take(120)
            return cleaned.ifBlank { "download" }
        }

        internal fun isExecutableDownload(fileName: String, mimeType: String?): Boolean {
            val executableExts = setOf(
                "apk", "exe", "msi", "dmg", "pkg", "deb", "rpm", "sh",
                "bat", "cmd", "com", "scr", "jar", "appimage", "run",
                // Script/active-content and container shapes that run
                // or mount on open (audit L7).
                "html", "htm", "svg", "js", "mjs", "xapk", "apks",
                "zip", "iso", "ps1", "vbs", "lnk", "hta", "wsf", "jse",
            )
            // Double extensions count too: file.apk.pdf is an APK
            // wearing a PDF name, whatever the final suffix says.
            val segments = fileName.lowercase().split('.').drop(1)
            if (segments.any { it in executableExts }) return true
            // Renamed active content: an innocent filename must
            // not smuggle a page/script/archive past the extension
            // list above — the MIME type refuses on its own.
            val mime = mimeType?.substringBefore(';')?.trim()
                ?.lowercase().orEmpty()
            return mime in setOf(
                "application/vnd.android.package-archive",
                "application/x-msdownload",
                "application/x-executable",
                "application/x-sh",
                "text/x-sh",
                "application/x-shellscript",
                "text/html",
                "text/x-html",
                "application/xhtml+xml",
                "image/svg+xml",
                "text/javascript",
                "application/javascript",
                "application/x-javascript",
                "text/x-javascript",
                "text/ecmascript",
                "application/ecmascript",
                "application/hta",
                "application/java-archive",
            )
        }


        /** Bengali refusal shown when an executable download is blocked. */
        internal fun executableDownloadRefusal(fileName: String): String =
            "ডাউনলোড বন্ধ করা হয়েছে: \u201C$fileName\u201D চালানো যায় এমন " +
                "(executable) ফাইল, তাই নিরাপত্তার জন্য এটি নামানো হয়নি।"

        /**
         * Default browse_screenshot destination: a dot-folder in
         * the project, never `public/` — a screenshot of a
         * signed-in page must not land in the folder that gets
         * served/published with the site.
         */
        internal fun defaultScreenshotPath(nowMs: Long): String =
            ".browser-screenshots/browser-screenshot-$nowMs.png"

        /**
         * Why [path] may not receive a screenshot, or null. Any
         * `public` path segment is refused (root `public/` and
         * nested served folders alike, any case/separator), so
         * the model cannot route a signed-in page capture into
         * published assets even by naming the path itself.
         */
        internal fun screenshotPathRefusal(path: String): String? {
            val segments = path.trim().replace('\\', '/').lowercase()
                .split('/')
                .filter { it.isNotEmpty() && it != "." }
            if ("public" !in segments) return null
            return "Refusing to save a screenshot into public/ " +
                "($path): that folder is served/published with " +
                "the site, and the page may show signed-in " +
                "content. Use a non-public path such as " +
                ".browser-screenshots/shot.png."
        }

        // ------------------------------------------------------ sensitive fields / clicks

        /** Split camelCase + separators so cardNumber / card_number / "Card number" match alike. */
        internal fun normaliseWords(raw: String): List<String> =
            raw.replace(Regex("([A-Z]+)([A-Z][a-z])"), "$1 $2")
                .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
                .lowercase()
                // Unicode letters survive: a Bengali label must not
                // normalise to nothing and slip the sensitive check.
                .split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
                .filter { it.isNotEmpty() }

        private val SENSITIVE_COMPACT = listOf(
            "password", "passwd", "passphrase", "userpass", "credential",
            "passcode", "onetimecode",
            "authcode", "otpcode", "verificationcode", "securitycode", "confirmationcode",
            "cardnumber", "creditcard", "debitcard", "cardholder",
            "cardexpiry", "expirydate", "expdate", "expirationdate",
            "bankaccount", "accountnumber", "routingnumber", "sortcode",
            "privatekey", "apikey", "secretkey", "accesstoken",
            "refreshtoken", "socialsecurity", "nationalid",
            "passportnumber", "paymentpin", "transactionpin", "mpin",
        )
        private val SENSITIVE_TOKENS = setOf(
            "pin", "otp", "totp", "2fa", "mfa", "cvv", "cvc", "cvn",
            "ssn", "iban", "swift", "pwd", "pw", "pass", "secret",
            "token", "password", "card", "expiry", "expdate",
            "auth", "credential",
            // Bengali field labels (owner's language).
            "পাসওয়ার্ড", "ওটিপি", "পিন", "গোপন", "কার্ড",
        )
        private val PAYMENT_COMPACT = listOf(
            "cardnumber", "creditcard", "debitcard", "cardexpiry",
            "expirydate", "bankaccount", "accountnumber", "routingnumber",
        )
        private val PAYMENT_TOKENS = setOf("cvv", "cvc", "cvn", "iban", "card")

        // Bengali sensitive stems match as a word prefix: suffixes
        // attach directly (পাসওয়ার্ডটি, কার্ডের), so whole-word
        // matching missed them (audit L5). পিন stays whole-word only
        // (it prefixes ordinary names).
        private val BENGALI_SENSITIVE_STEMS = listOf(
            "পাসওয়ার্ড", "ওটিপি", "গোপন", "কার্ড",
        )

        private fun haystackSensitive(parts: List<String>): Boolean {
            // Strip trailing digits per word: otp1 / pin1 / pwd1 /
            // secret1 are the same fields as otp / pin / pwd / secret.
            val words = parts.flatMap { normaliseWords(it) }
                .map { it.trimEnd { c -> c.isDigit() } }
                .filter { it.isNotEmpty() }
            if (words.any { it in SENSITIVE_TOKENS }) return true
            if (words.any { word ->
                    BENGALI_SENSITIVE_STEMS.any { word.startsWith(it) }
                }
            ) return true
            val compact = words.joinToString("")
            return SENSITIVE_COMPACT.any { it in compact }
        }

        private fun haystackPayment(parts: List<String>): Boolean {
            val words = parts.flatMap { normaliseWords(it) }
                .map { it.trimEnd { c -> c.isDigit() } }
                .filter { it.isNotEmpty() }
            if (words.any { it in PAYMENT_TOKENS }) return true
            val compact = words.joinToString("")
            return PAYMENT_COMPACT.any { it in compact } ||
                "expiry" in words || "expdate" in compact
        }

        /**
         * Form-field descriptor: type, name, id, autocomplete, aria,
         * inputmode, placeholder, label text, class.
         */
        internal fun isPaymentFieldDescriptor(d: List<String>): Boolean {
            val autocomplete = (d.getOrNull(3) ?: "").lowercase()
            if (autocomplete.split(Regex("\\s+")).any {
                    it.startsWith("cc-") || it == "one-time-code" ||
                        it == "transaction-amount" || it == "transaction-currency"
                }
            ) return true
            return haystackPayment(
                listOf(
                    d.getOrNull(1) ?: "", d.getOrNull(2) ?: "",
                    d.getOrNull(4) ?: "", d.getOrNull(6) ?: "",
                    d.getOrNull(7) ?: "", d.getOrNull(8) ?: "",
                )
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
            // Every label source judged separately: a benign aria-label
            // must not mask a visible "Password" label, or vice versa.
            val parts = listOf(
                probe.name, probe.id, probe.aria, probe.label,
                probe.visibleText, probe.labelText, probe.alt,
                probe.placeholder, probe.title, probe.className, probe.dataAttrs,
            )
            if (haystackSensitive(parts)) {
                return if (probe.contentEditable) {
                    "contenteditable labelled as a password/OTP/payment/secret field"
                } else {
                    "field name/label indicates password/OTP/payment/secret"
                }
            }
            // Bare code fields: name/id exactly "code", or a "code" word
            // with a short maxlength / numeric mode, is an OTP/PIN shape
            // even without the word "verification" anywhere.
            val nameWords = normaliseWords(probe.name) + normaliseWords(probe.id)
            if (nameWords == listOf("code")) return "code field"
            val allWords = parts.flatMap { normaliseWords(it) }
            val maxLen = probe.maxlength
            // A bare "code" word ("Enter the 6-digit code") is an OTP
            // shape unless a long maxlength proves otherwise; explicit
            // promo/coupon codes are the exception.
            val promoCode = allWords.any { it in setOf("promo", "coupon", "voucher") }
            if ("code" in allWords && !promoCode &&
                (maxLen == null || maxLen <= 10)
            ) {
                return "code field"
            }
            val numericMode = probe.inputmode in setOf("numeric", "decimal") ||
                probe.type in setOf("tel", "number")
            if ("code" in allWords && numericMode) return "numeric code field"
            val formSensitive = probe.formHasPassword || probe.formHasPayment
            if (numericMode && formSensitive) {
                return "numeric field inside a password/payment form"
            }
            if (probe.inputmode in setOf("numeric", "decimal")) {
                val max = probe.maxlength
                if (max != null && max in 3..8) {
                    return "short numeric code field (inputmode=${probe.inputmode}, maxlength=$max)"
                }
                if (numericPatternLooksLikeCode(probe.pattern)) {
                    return "numeric-pattern code field"
                }
            }
            return null
        }

        /**
         * Pure: a numeric pattern shaped like a short code
         * (`[0-9]{6}`, `\d{4}`, `[0-9][0-9][0-9][0-9]`) vs an ordinary
         * quantity/price/phone pattern (`[0-9]+`, `[0-9]{10}`), which
         * the agent may type into (audit L5).
         */
        internal fun numericPatternLooksLikeCode(pattern: String): Boolean {
            if (pattern.isBlank() || pattern.length > 256) return false
            val digitClass = Regex("""\[0-9\]|\\d""")
            if (!digitClass.containsMatchIn(pattern)) return false
            val bounded = Regex("""\{(\d+)(,(\d*))?\}""")
                .findAll(pattern)
                .any { m ->
                    val min = m.groupValues[1].toIntOrNull() ?: return@any false
                    // {3,} is open-ended (quantity), not a short code.
                    if (m.groupValues[2].isNotEmpty() &&
                        m.groupValues[3].isEmpty()
                    ) {
                        return@any false
                    }
                    val max = m.groupValues[3].toIntOrNull() ?: min
                    min in 3..8 && max in 3..8
                }
            if (bounded) return true
            // Repeated single-digit classes with no open quantifier.
            if ('+' in pattern || '*' in pattern) return false
            val repeats = digitClass.findAll(pattern).count()
            return repeats in 3..8 && pattern.length <= 40
        }

        /**
         * Pure: does [label] name [host] as a host token, not merely
         * contain it as a substring (`notexample.com` does not name
         * `example.com`; `example.com.evil.example` does not either)?
         */
        internal fun labelNamesHost(label: String, host: String): Boolean {
            val hay = label.lowercase()
            val needle = host.lowercase()
            if (needle.isBlank()) return false
            var from = 0
            while (true) {
                val idx = hay.indexOf(needle, from)
                if (idx < 0) return false
                val before = if (idx == 0) null else hay[idx - 1]
                val afterIdx = idx + needle.length
                val after = if (afterIdx >= hay.length) null else hay[afterIdx]
                val beforeOk = before == null ||
                    !(before.isLetterOrDigit() || before == '.' || before == '-')
                val afterOk = after == null ||
                    !(after.isLetterOrDigit() || after == '-') &&
                    !(after == '.' && afterIdx + 1 < hay.length &&
                        hay[afterIdx + 1].isLetterOrDigit())
                if (beforeOk && afterOk) return true
                from = idx + 1
            }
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
            "remove", "place your order", "cancel order",
            "cancel my order", "complete purchase", "finish order",
            "log out", "sign out", "logout", "revoke", "disable account",
            // Bengali equivalents (owner's language first in the UI).
            "পেমেন্ট", "কিনুন", "অর্ডার করুন", "মুছুন", "পাঠান",
            "নিশ্চিত করুন", "সাবস্ক্রাইব", "টাকা পাঠান", "জমা দিন",
        )
        // Ordinary words that are consequential only in a checkout /
        // account / payment context: a JS-driven "Continue" or "Yes"
        // there performs the purchase/delete/transfer via fetch.
        private val GENERIC_CLICK_PHRASES = listOf(
            "continue", "next", "yes", "proceed", "cancel", "complete",
            "finish", "apply", "save", "done", "ok",
        )
        private val SIGN_IN_PHRASES = listOf(
            "sign in", "log in", "login", "signin", "লগইন", "সাইন ইন",
        )

        /** True when an absolute URL's authority carries userinfo. */
        internal fun hasUserinfo(url: String): Boolean {
            val schemeEnd = url.indexOf("://")
            if (schemeEnd < 0) return false
            val authority = url.substring(schemeEnd + 3)
                .substringBefore('/').substringBefore('?').substringBefore('#')
            return '@' in authority
        }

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
            // Judge every label source independently: aria-label="Close"
            // on a visible "Pay now" button must not mask it, and a
            // benign visible label must not mask a sensitive aria/value.
            val labelSources = probe.allLabels
                .map { it.lowercase().trim() }
                .filter { it.isNotEmpty() }
            // Match on normalised words, not raw text (audit H3):
            // camelCase / snake_case / kebab labels (PayNow,
            // delete_account, pay-now) must hit the same phrases as
            // "Pay now". Trailing digits are stripped per word so
            // pay2 still counts, as the old boundary match did. A
            // label that is exactly a phrase with its spaces removed
            // (PAYNOW, DeleteACCOUNT) also counts; a mere substring
            // never does ("company" is not "pay").
            val labelWords = probe.allLabels
                .map { label ->
                    normaliseWords(label)
                        .map { it.trimEnd { c -> c.isDigit() } }
                        .filter { it.isNotEmpty() }
                }
                .filter { it.isNotEmpty() }
            fun matches(phrases: List<String>): String? =
                phrases.firstOrNull { phrase ->
                    val phraseWords = normaliseWords(phrase)
                    phraseWords.isNotEmpty() && labelWords.any { words ->
                        words.joinToString("") == phraseWords.joinToString("") ||
                            (phraseWords.size <= words.size &&
                                (0..words.size - phraseWords.size).any { start ->
                                    // Bengali suffixes attach to the
                                    // word (পেমেন্টটি), so a
                                    // non-ASCII phrase word also
                                    // matches as a word prefix, as
                                    // the old substring match did.
                                    phraseWords.indices.all { i ->
                                        val labelWord = words[start + i]
                                        val phraseWord = phraseWords[i]
                                        labelWord == phraseWord ||
                                            (phraseWord.any { it.code > 127 } &&
                                                labelWord.startsWith(phraseWord))
                                    }
                                })
                    }
                }
            matches(SENSITIVE_CLICK_PHRASES)?.let {
                return "perform a consequential action (“$it”)"
            }
            val isButtonLike = probe.tag == "button" ||
                probe.role in setOf(
                    "button", "link", "menuitem", "tab", "switch",
                    "checkbox", "radio",
                ) ||
                (probe.tag == "input" && probe.type in setOf(
                    "button", "submit", "image", "checkbox", "radio",
                )) ||
                probe.tag == "a" || probe.tag == "label" ||
                probe.tabIndex != null
            // Toggling a checkbox/radio/switch can accept terms,
            // subscribe, or delete-on-toggle: confirm like a submit.
            if (probe.type in setOf("checkbox", "radio") ||
                probe.role in setOf("checkbox", "radio", "switch") ||
                probe.labelForType in setOf("checkbox", "radio")
            ) {
                return "toggle a checkbox/radio/switch (the page may act on it at once)"
            }
            if (isButtonLike && matches(SIGN_IN_PHRASES) != null &&
                !(probe.tag == "a" && probe.href.isNotBlank() &&
                    originStringOf(probe.href) == probe.pageOrigin)
            ) {
                return "sign in"
            }
            if (isButtonLike && probe.tag != "a" &&
                (probe.formHasPassword || probe.formHasPayment)
            ) {
                return "act inside a password/payment form"
            }
            // Embedded credentials in a link/form target: the visible
            // host is not where the label suggests. Always confirm.
            if (hasUserinfo(probe.href) || hasUserinfo(probe.formAction)) {
                return "open an address with embedded credentials"
            }
            // GET-based destructive links/forms: <a href="/account/delete">
            // labelled "Settings" still deletes, cookies attached.
            if (looksStateChanging(probe.href) || looksStateChanging(probe.formAction)) {
                return "open a link that looks state-changing (delete/cancel/confirm…)"
            }
            // Generic labels on a JS-action control (button/div/tabindex
            // with no same-origin href navigation) are consequential
            // anywhere: a "Continue" modal on /home can charge/delete
            // via fetch. A plain same-origin "Next" link is navigation.
            val isPlainNavLink = probe.tag == "a" && probe.href.isNotBlank() &&
                originStringOf(probe.href) != null &&
                originStringOf(probe.href) == probe.pageOrigin
            if (isButtonLike && !isPlainNavLink) {
                matches(GENERIC_CLICK_PHRASES)?.let {
                    return "perform a consequential action (“$it”)"
                }
                // Icon-only / unlabelled action controls: nothing tells
                // the user (or agent) what this does.
                if (labelWords.isEmpty()) {
                    return "click an unlabelled control"
                }
            }
            if (probe.tag == "a" && probe.href.isNotBlank()) {
                val scheme = probe.href.substringBefore(':', "").lowercase()
                if (scheme == "data" || scheme == "blob") return "download a file"
                // Cross-origin navigation whose label does not name the
                // destination host: the user sees where it really goes.
                val destOrigin = originStringOf(probe.href)
                if (destOrigin != null && probe.pageOrigin.isNotBlank() &&
                    destOrigin != probe.pageOrigin
                ) {
                    val destHost = destOrigin.substringAfter("://")
                        .substringBefore(':').substringBefore('/')
                    // Full host only: a label saying "example" does
                    // not name example.evil.example (audit L5).
                    val namesDestination = labelSources.any { label ->
                        labelNamesHost(label, destHost)
                    }
                    if (!namesDestination) {
                        return "go to another site ($destOrigin)"
                    }
                }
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
        internal fun cachedDnsVerdict(host: String): Boolean? =
            cachedDnsVerdict(host, DNS_CACHE_TTL_MS)

        internal fun cachedDnsVerdict(host: String, maxAgeMs: Long): Boolean? =
            cachedDnsVerdict(host, maxAgeMs, System.currentTimeMillis())

        internal fun cachedDnsVerdict(
            host: String,
            maxAgeMs: Long,
            nowMs: Long,
        ): Boolean? {
            val entry = dnsCache[host.lowercase()] ?: return null
            val ttl = if (entry.verdict == null) {
                minOf(DNS_UNKNOWN_TTL_MS, maxAgeMs)
            } else {
                maxAgeMs
            }
            return if (nowMs - entry.atMs <= ttl) entry.verdict else null
        }

        /** Record a verdict (single place dnsVerdict caches through). */
        internal fun putDnsVerdict(host: String, verdict: Boolean?, atMs: Long) {
            dnsCache[host.lowercase()] = DnsEntry(atMs, verdict)
        }

        // Bounded resolver pools: a hung system resolver must not
        // stall WebView network threads indefinitely. Main-frame
        // lookups get their own small pool so page-driven subresource
        // host churn cannot starve the navigation verdict (audit
        // M10); lookups fail closed (null) on timeout/rejection.
        private fun dnsPool(
            core: Int,
            max: Int,
            queue: Int,
            name: String,
        ): java.util.concurrent.ThreadPoolExecutor =
            java.util.concurrent.ThreadPoolExecutor(
                core, max, 30, java.util.concurrent.TimeUnit.SECONDS,
                java.util.concurrent.ArrayBlockingQueue(queue),
                { runnable ->
                    Thread(runnable, name).apply { isDaemon = true }
                },
                java.util.concurrent.ThreadPoolExecutor.AbortPolicy(),
            )

        private val dnsExecutor = dnsPool(2, 4, 32, "wb-dns")
        private val dnsMainExecutor = dnsPool(1, 2, 16, "wb-dns-main")

        /** One in-flight resolution per host, shared by all callers. */
        private val dnsInFlight =
            ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Boolean?>>()

        private fun resolveHost(host: String): Boolean? {
            val ascii = runCatching { IDN.toASCII(host) }.getOrDefault(host)
            val addresses = InetAddress.getAllByName(ascii)
            return if (addresses.isEmpty()) {
                null
            } else {
                addresses.all { isGlobalAddress(it) }
            }
        }

        /** Pure: single-flight key; main-frame lookups never queue
         *  behind a subresource lookup for the same host (audit L1). */
        internal fun dnsInFlightKey(host: String, mainFrame: Boolean): String =
            host.lowercase() + if (mainFrame) "|main" else "|sub"


        /**
         * Single-flight resolution: parallel requests for one uncached
         * host share one lookup instead of filling the pool, and a
         * caller that times out does not cancel the shared lookup
         * (its result still lands in the cache).
         */
        private fun resolveBounded(host: String, mainFrame: Boolean): Boolean? {
            val key = dnsInFlightKey(host, mainFrame)
            val mine = java.util.concurrent.CompletableFuture<Boolean?>()
            val existing = dnsInFlight.putIfAbsent(key, mine)
            if (existing != null) {
                return try {
                    existing.get(
                        DNS_RESOLVE_TIMEOUT_MS,
                        java.util.concurrent.TimeUnit.MILLISECONDS,
                    )
                } catch (e: Exception) {
                    // Timed out joining: drop the entry so the next
                    // caller starts a fresh lookup instead of
                    // joining a future that may never complete
                    // (stuck pool). The shared task, if it ever
                    // runs, still caches its verdict; its own
                    // remove(key, future) then no-ops.
                    dnsInFlight.remove(key, existing)
                    null
                }
            }
            val pool = if (mainFrame) dnsMainExecutor else dnsExecutor
            try {
                pool.execute {
                    val verdict = try {
                        resolveHost(host)
                    } catch (e: Exception) {
                        null
                    }
                    putDnsVerdict(host, verdict, System.currentTimeMillis())
                    mine.complete(verdict)
                    dnsInFlight.remove(key, mine)
                }
            } catch (e: Exception) {
                // Pool+queue saturated: fail closed, cache nothing
                // (a queued-unknown would block the host for the
                // unknown TTL even though no lookup ran).
                dnsInFlight.remove(key, mine)
                mine.complete(null)
                return null
            }
            return try {
                mine.get(
                    DNS_RESOLVE_TIMEOUT_MS,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                )
            } catch (e: Exception) {
                dnsInFlight.remove(key, mine)
                null
            }
        }

        /**
         * Resolve [host] and judge every answer: true = all global,
         * false = at least one non-global (rebinding/mixed answers are
         * refused whole), null = resolver failure. A cached verdict is
         * reused only within [maxAgeMs] — main-frame callers pass the
         * shorter main-frame TTL and really do re-resolve after it,
         * instead of being handed the 60 s subresource cache (audit
         * M4). Blocking — call off the UI thread
         * (shouldInterceptRequest / Dispatchers.IO).
         */
        internal fun dnsVerdict(
            host: String,
            maxAgeMs: Long = DNS_CACHE_TTL_MS,
            mainFrame: Boolean = false,
        ): Boolean? {
            val key = host.lowercase()
            cachedDnsVerdict(key, maxAgeMs)?.let { return it }
            val entry = dnsCache[key]
            if (entry != null && entry.verdict == null &&
                System.currentTimeMillis() - entry.atMs <=
                minOf(DNS_UNKNOWN_TTL_MS, maxAgeMs)
            ) return null
            val verdict: Boolean? = resolveBounded(key, mainFrame)
            // Bounded cache: a page loading subresources from thousands
            // of unique subdomains must not grow this without limit.
            if (dnsCache.size > MAX_DNS_CACHE_ENTRIES) {
                val now = System.currentTimeMillis()
                val stale = dnsCache.entries
                    .filter { now - it.value.atMs > DNS_CACHE_TTL_MS }
                    .map { it.key }
                stale.forEach { dnsCache.remove(it) }
                if (dnsCache.size > MAX_DNS_CACHE_ENTRIES) {
                    dnsCache.entries
                        .sortedBy { it.value.atMs }
                        .take(dnsCache.size - MAX_DNS_CACHE_ENTRIES)
                        .forEach { dnsCache.remove(it.key) }
                }
            }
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
            // Loopback ::1, including the expanded 0:0:...:1 form
            // InetAddress.hostAddress renders: the IPv4-compatible
            // carve-out below excluded it, and it then fell through
            // every range check as if global (DNS-rebinding hole).
            if (groups.dropLast(1).all { it == 0 } && groups[7] == 1) {
                return true
            }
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
            // IPv4-compatible ::a.b.c.d (not :: or ::1): judge the tail.
            if (groups[0] == 0 && groups[1] == 0 && groups[2] == 0 &&
                groups[3] == 0 && groups[4] == 0 && groups[5] == 0 &&
                !(groups[6] == 0 && groups[7] <= 1)
            ) {
                val addr = (groups[6].toLong() shl 16) or groups[7].toLong()
                return isNonGlobalIpv4(addr)
            }
            // Local-use NAT64 64:ff9b:1::/48 embeds an IPv4 tail too.
            if (groups[0] == 0x0064 && groups[1] == 0xFF9B && groups[2] == 0x0001) {
                return true
            }
            val first = groups[0]
            return first in 0xFE80..0xFEBF || // link-local
                first in 0xFEC0..0xFEFF || // site-local (deprecated)
                first in 0xFC00..0xFDFF || // unique-local
                first in 0xFF00..0xFFFF || // multicast
                (first == 0x2001 && groups[1] == 0x0DB8) || // documentation
                (first == 0x2001 && groups[1] == 0x0000) || // Teredo 2001::/32
                (first == 0x2001 && groups[1] == 0x0002) || // benchmarking 2001:2::/48
                (first == 0x2001 && groups[1] in 0x0020..0x002F) || // ORCHID 2001:20::/28
                first == 0x2002 || // 6to4 2002::/16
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
                // more often than https; the gate still hard-refuses
                // them for the agent.
                val scheme = if (isPrivateHost(bareHost)) "http" else "https"
                "$scheme://$input"
            } else {
                "https://duckduckgo.com/?q=" + URLEncoder.encode(input, "UTF-8")
            }
        }

        /** True when [url] may only load under a LAN/cleartext allowance. */
        fun needsPrivateAllowance(url: String): Boolean {
            val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase() ?: return false
            val host = uri.host?.lowercase() ?: return false
            return needsPrivateAllowanceParts(scheme, host, uri.port)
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
                    "cleartext http is refused for the agent; use https",
                )
            }
            if (!allowPrivateNetwork && isPrivateHost(host)) {
                return BrowserError.NavigationBlocked(
                    url,
                    "private/local network address is refused for the agent",
                )
            }
            if (!allowPrivateNetwork && uri.port >= 0 &&
                uri.port != if (scheme == "https") 443 else 80
            ) {
                return BrowserError.NavigationBlocked(
                    url,
                    "nonstandard port ${uri.port} is refused for the agent",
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
        // Fixed expressions only. Arguments arrive via
        // __REF__/__FP__/__TEXT__/__SUBMIT__/__KEY__
        // placeholders replaced with quoteJs(...) output. No model-supplied JS,
        // no bridge object. Password values are never read.

        internal val JS_SNAPSHOT = """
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
                if(el.closest&&el.closest('[aria-hidden="true"]'))return false;
                var s=window.getComputedStyle(el);
                if(s.display==='none'||s.visibility==='hidden')return false;
                if(parseFloat(s.opacity||'1')<0.05)return false;
                if(s.color==='transparent'||parseFloat(s.fontSize||'16')<6)return false;
                // Clipped away by an overflow-hidden ancestor: not visible
                // to the user, so not agent instructions either.
                var a=el.parentElement,depth=0;
                while(a&&depth<6){
                  var as=window.getComputedStyle(a);
                  if(as.overflow==='hidden'||as.overflow==='clip'||
                     as.overflowX==='hidden'||as.overflowY==='hidden'){
                    var ar=a.getBoundingClientRect();
                    if(r.right<=ar.left||r.left>=ar.right||
                       r.bottom<=ar.top||r.top>=ar.bottom)return false;
                  }
                  a=a.parentElement;depth++;
                }
                return true;
              }
              function capText(v,n){return (v||'').substring(0,n);}
              function txtOf(el){
                // Cap at source (audit L4): a huge subtree must not
                // materialise full innerText (layout) per element just
                // to truncate it to 240 chars.
                var tc=el.textContent||'';
                if(tc.length>2000)return capText(tc,240);
                var leaf=!el.children||el.children.length===0||
                  /^(BUTTON|A|LABEL|H[1-6]|OPTION)$/.test(el.tagName);
                var raw=leaf?(el.innerText||tc):tc;
                return capText(raw,240);
              }
              function clean(v){return (v||'').replace(/[\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069\u200e\u200f\ufeff]+/g,' ').replace(/\s+/g,' ').trim();}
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
                var aria=capText(el.getAttribute('aria-label'),160);
                var vis=clean(txtOf(el));
                if(vis&&aria&&aria.trim()&&vis.toLowerCase()!==aria.trim().toLowerCase()){
                  return capText(vis+' [aria: '+aria.trim()+']',200);
                }
                if(vis)return vis;
                var v=aria;
                if(v&&v.trim())return v.trim();
                var lb=el.getAttribute('aria-labelledby');
                if(lb){
                  var parts=lb.split(/\s+/).slice(0,4).map(function(id){
                    var t=document.getElementById(id);
                    return t?capText((t.textContent||'').substring(0,240).trim(),120):'';
                  }).filter(Boolean);
                  if(parts.length)return capText(parts.join(' '),200);
                }
                if(el.id){
                  try{
                    var esc=window.CSS&&CSS.escape?CSS.escape(el.id):el.id.replace(/["\\]/g,'');
                    var lab=document.querySelector('label[for="'+esc+'"]');
                    if(lab&&capText((lab.textContent||'').substring(0,320),160).trim())return capText((lab.textContent||'').substring(0,320),160).trim();
                  }catch(e){}
                }
                v=el.getAttribute('placeholder')||el.getAttribute('title')||el.getAttribute('alt');
                if(v&&v.trim())return capText(v.trim(),160);
                return clean(txtOf(el));
              }
              for(var i=0;i<els.length&&i<2000&&n<200;i++){
                var el=els[i];
                if(el.tagName==='INPUT'&&(el.getAttribute('type')||'').toLowerCase()==='hidden')continue;
                if(!visible(el))continue;
                n++;
                var ref='e'+n;
                el.setAttribute('data-wb-ref',ref);
                var name=clean(nameOf(el));
                if(name.length>80)name=name.substring(0,80)+'…';
                var state='';
                var rect=el.getBoundingClientRect();
                if(rect.bottom<0||rect.right<0||rect.top>window.innerHeight||
                   rect.left>window.innerWidth)state+=' offscreen';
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
                var hay2=(capText(el.getAttribute('name'),160)+' '+
                  capText(el.id,160)+' '+
                  capText(el.getAttribute('aria-label'),160)+' '+
                  capText(el.getAttribute('placeholder'),160)+' '+
                  capText(typeof el.className==='string'?el.className:'',256))
                  .toLowerCase().substring(0,512);
                var compact2=hay2.replace(/[^a-z0-9]+/g,'');
                if((el.tagName==='INPUT'&&(el.getAttribute('type')||'').toLowerCase()==='password')||
                   /(^|\s)(current-password|new-password|one-time-code|cc-[a-z-]+)(\s|$)/.test(ac2)||
                   /password|passwd|passphrase|userpass|credential|passcode|onetimecode|verificationcode|confirmationcode|securitycode|cardnumber|creditcard|cvv|cvc|bankaccount|privatekey|apikey|accesstoken|totp|expdate|expiry|expirationdate|sortcode|passportnumber/.test(compact2)||
                   /(^|[^a-z])(pin|otp|totp|2fa|mfa|ssn|iban|pwd|pass|auth|credential)([0-9]*)([^a-z0-9]|$)/.test(hay2)||
                   /পাসওয়ার্ড|ওটিপি|গোপন|কার্ড/.test(hay2)){
                  state+=' sensitive';
                }
                var line='- '+roleOf(el)+(name?' "'+name.replace(/"/g,"'")+'"':'')+' [ref='+ref+']'+state;
                total+=line.length+1;
                if(total>7800){out.push('… (snapshot truncated)');break;}
                out.push(line);
              }
              var frames=document.querySelectorAll('iframe');
              for(var j=0;j<frames.length&&j<20;j++){
                var src=frames[j].getAttribute('src');
                if(src){
                  // Same redaction as agent URLs: http(s) only, no
                  // userinfo/query/fragment; data:/blob:/javascript:
                  // srcs are named by scheme only, never printed.
                  var shown='(non-http iframe)';
                  try{
                    var u=new URL(src,window.location.href);
                    if(u.protocol==='http:'||u.protocol==='https:'){
                      shown=u.origin+u.pathname;
                    }else{
                      shown='('+u.protocol.replace(':','')+' iframe)';
                    }
                  }catch(e){}
                  out.push('- iframe "'+clean(shown).replace(/"/g,"'").substring(0,120)+'" (contents not readable)');
                }
              }
              return out.length?out.join('\n'):'(no interactive elements found)';
            })()
        """.trimIndent()

        private val JS_READ_TEXT = """
            (function(){
              var t=(document.body&&document.body.innerText)||'';
              return t.substring(0,16000).replace(/\n{3,}/g,'\n\n').substring(0,8000);
            })()
        """.trimIndent()


        // Shared element probe: raw attributes only; judgement is Kotlin-side.
        internal val JS_WB_PROBE_FN = """
            function wbClean(v){return (v==null?'':String(v)).replace(/[\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069\u200e\u200f\ufeff]+/g,' ').replace(/\s+/g,' ').trim();}
            function wbAttr(el,n){try{return el.getAttribute?(el.getAttribute(n)||''):'';}catch(e){return '';}}
            function wbCap(v,n){return String(v==null?'':v).substring(0,n);}
            function wbText(el){
              var tc=el.textContent||'';
              if(tc.length>2000)return wbCap(tc,240);
              var leaf=!el.children||el.children.length===0||
                /^(BUTTON|A|LABEL|H[1-6]|OPTION)$/.test(el.tagName);
              var raw=leaf?(el.innerText||tc):tc;
              return wbCap(raw,240);
            }
            function wbVisible(el){
              return wbClean(wbText(el)).substring(0,120);
            }
            function wbLabelText(el){
              var lb=wbAttr(el,'aria-labelledby');
              if(lb){
                var parts=lb.split(/\s+/).slice(0,4).map(function(id){
                  var t=document.getElementById(id);
                  return t?wbClean(wbText(t)).substring(0,120):'';
                }).filter(Boolean);
                if(parts.length)return parts.join(' ').substring(0,200);
              }
              if(el.id){
                try{
                  var esc=window.CSS&&CSS.escape?CSS.escape(el.id):el.id.replace(/["\\]/g,'');
                  var lab=document.querySelector('label[for="'+esc+'"]');
                  if(lab&&wbClean(wbText(lab)))return wbClean(wbText(lab)).substring(0,200);
                }catch(e){}
              }
              var wrap=el.closest?el.closest('label'):null;
              if(wrap&&wbClean(wbText(wrap)))return wbClean(wbText(wrap)).substring(0,200);
              return '';
            }
            function wbLabel(el){
              var v=wbVisible(el);if(v)return v;
              v=wbLabelText(el);if(v)return v;
              v=wbAttr(el,'aria-label');if(v.trim())return v.trim();
              v=wbAttr(el,'placeholder')||wbAttr(el,'title');
              if(v.trim())return v.trim();
              if(el.tagName==='INPUT'){
                var ty=(wbAttr(el,'type')||'').toLowerCase();
                if(ty==='submit'||ty==='button'||ty==='reset'||ty==='image'){
                  v=wbAttr(el,'value')||wbAttr(el,'alt');
                  if(v.trim())return v.trim();
                }
              }
              return '';
            }
            function wbHash(t){
              var h=0;for(var i=0;i<t.length;i++){h=((h<<5)-h+t.charCodeAt(i))|0;}
              return String(h);
            }
            function wbProbe(el){
              var form=el.form||(el.closest?el.closest('form'):null);
              var fields='';
              if(form){
                var fs=form.querySelectorAll('input,select,textarea,[contenteditable]');
                var arr=[];
                // Scan is bounded too: a hostile form with 100k fields
                // must not stall the renderer per probe (audit L4).
                for(var i=0;i<fs.length&&i<1000&&arr.length<200;i++){
                  var f=fs[i];
                  var ftype=wbAttr(f,'type').toLowerCase();
                  var fac=wbAttr(f,'autocomplete').toLowerCase();
                  var flabel=wbLabelText(f);
                  var fclass=wbCap(typeof f.className==='string'?f.className:'',256);
                  var fhay=(wbCap(wbAttr(f,'name'),160)+' '+wbCap(f.id,160)+' '+
                    wbCap(wbAttr(f,'aria-label'),160)+' '+
                    wbCap(wbAttr(f,'placeholder'),160)+' '+flabel+' '+fclass)
                    .toLowerCase().replace(/[^a-z0-9]+/g,'');
                  var sensitive=ftype==='password'||
                    /(^|\s)(cc-[a-z-]+|one-time-code|current-password|new-password)(\s|$)/.test(fac)||
                    /cardnumber|creditcard|debitcard|cvv|cvc|bankaccount|password|passwd|expiry|expdate/.test(fhay);
                  // A password/payment field after the first 60 fields
                  // must still be seen; ordinary fields cap at 60.
                  if(i>=60&&!sensitive)continue;
                  arr.push([
                    wbClean(wbAttr(f,'type')).substring(0,40),
                    wbClean(wbAttr(f,'name')).substring(0,80),
                    wbClean(wbAttr(f,'id')).substring(0,80),
                    wbClean(wbAttr(f,'autocomplete')).substring(0,80),
                    wbClean(wbAttr(f,'aria-label')).substring(0,120),
                    wbClean(wbAttr(f,'inputmode')).substring(0,40),
                    wbClean(wbAttr(f,'placeholder')).substring(0,120),
                    wbClean(flabel).substring(0,120),
                    wbClean(fclass).substring(0,120)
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
              // Every attribute capped at the source, before the
              // fingerprint join and before IPC, so Kotlin judgement
              // and the fingerprint see exactly the same text.
              var o={
                tag:el.tagName.toLowerCase(),
                type:wbCap(wbAttr(el,'type'),40),
                role:wbCap(wbAttr(el,'role'),40),
                name:wbCap(wbAttr(el,'name')||el.name||'',160),
                id:wbCap(el.id||'',160),
                aria:wbCap(wbAttr(el,'aria-label'),256),
                label:wbCap(wbLabel(el),256),
                visible:wbVisible(el),
                labelText:wbLabelText(el),
                value:wbCap(wbAttr(el,'value'),160),
                alt:wbCap(wbAttr(el,'alt'),160),
                pagePath:wbClean(wbCap(window.location.pathname||'',300)+' '+
                  wbCap(document.title||'',200)),
                pageOrigin:wbCap(window.location.origin||'',300),
                placeholder:wbCap(wbAttr(el,'placeholder'),256),
                title:wbCap(wbAttr(el,'title'),256),
                autocomplete:wbCap(wbAttr(el,'autocomplete'),80),
                inputmode:wbCap(wbAttr(el,'inputmode'),40),
                editable:el.isContentEditable?'1':'0',
                'class':wbCap(typeof el.className==='string'?el.className:'',512),
                data:wbCap([wbAttr(el,'data-testid'),wbAttr(el,'data-test'),
                      wbAttr(el,'data-field'),wbAttr(el,'data-name'),
                      wbAttr(el,'data-label'),wbAttr(el,'data-type')]
                      .map(function(v){return wbCap(v,128);}).join(' '),512),
                href:wbCap(el.href||wbAttr(el,'href'),1000),
                tabindex:wbCap(wbAttr(el,'tabindex'),20),
                download:(el.hasAttribute&&el.hasAttribute('download'))?'1':'0',
                wrapsFile:String(wrapsFile),
                labelForType:wbCap(labelForType,40),
                maxlength:wbCap(wbAttr(el,'maxlength'),20),
                pattern:wbCap(wbAttr(el,'pattern'),256),
                form:form?'1':'0',
                formAction:form?wbCap(wbAttr(el,'formaction')||form.action||'',1000):'',
                formMethod:form?wbCap(wbAttr(el,'formmethod')||form.method||'',20):'',
                formFields:fields
              };
              var rect=el.getBoundingClientRect?el.getBoundingClientRect():{width:0,height:0};
              var cs=window.getComputedStyle?window.getComputedStyle(el):{};
              var visState=(rect.width>=1&&rect.height>=1?'1':'0')+','+
                (cs.display||'')+','+(cs.visibility||'')+','+(cs.opacity||'');
              var btnValue=(o.tag==='button'||o.type==='submit'||o.type==='button'||
                o.type==='image'||o.type==='reset')?o.value:'';
              // Fingerprint binds the page origin+path too: an
              // identical element on a page navigated to between
              // probe and action must not match (audit M12).
              o.fp=[o.pageOrigin,wbCap(window.location.pathname||'',300),
                    o.tag,o.type,o.role,o.name,o.id,o.aria,o.visible,o.labelText,
                    wbClean(o.label).substring(0,80),o.title,o.placeholder,o.alt,
                    btnValue,o.autocomplete,o.inputmode,o.maxlength,o.pattern,
                    o['class'],o.data,o.href,o.download,o.wrapsFile,o.labelForType,
                    o.form,o.formAction,o.formMethod,wbHash(o.formFields),
                    visState,el.disabled?'disabled':'',el.checked?'checked':'']
                .map(wbClean).join('|');
              return o;
            }
            function wbProbeLines(el){
              var o=wbProbe(el);var out=[];
              for(var k in o){
                // Every field capped in JS before IPC: a multi-MB
                // aria-label/class must not materialise per probe.
                // fp is exempt from the 300 cap (its components are
                // capped above, so it is bounded): truncating it in
                // transit made click/type compare a prefix against
                // the full fingerprint and always fail on long-href /
                // utility-class elements (audit M3). href/formAction
                // keep their full 1000 so Kotlin destination and
                // state-changing judgement sees what fp binds.
                var cap=k==='formFields'?20000:(k==='fp'?8000:
                  (k==='href'||k==='formAction')?1000:300);
                // formFields keeps its \u0002/\u0003 separators raw;
                // wbClean would replace them with spaces.
                out.push(k+'\u0001'+(k==='formFields'?wbCap(o[k],cap):
                  wbClean(o[k]).substring(0,cap)));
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

        /**
         * Scroll the target into view and report its centre + the CSS
         * viewport size (`cx|cy|vw|vh`) so the native cursor can glide
         * onto it before the real click/type. Fingerprint-checked like
         * the action itself; any failure just skips the visual.
         */
        internal val JS_LOCATE = JS_WB_PROBE_FN + """
            (function(){
              var ref=__REF__;
              var el;
              if(ref){
                var els=document.querySelectorAll('[data-wb-ref="'+ref+'"]');
                if(els.length!==1)return 'notfound';
                el=els[0];
              }else{
                el=document.activeElement;
              }
              if(!el||el===document.body)return 'notfound';
              if(wbProbe(el).fp!==__FP__)return 'err changed';
              // behavior:'instant': a page with CSS scroll-behavior:smooth
              // would otherwise animate, and the rect read below would
              // be the pre-scroll position — cursor glides to the
              // wrong (often off-screen) spot.
              el.scrollIntoView({block:'center',inline:'center',behavior:'instant'});
              var r=el.getBoundingClientRect();
              if(r.width<1||r.height<1)return 'err not visible';
              var vw=window.innerWidth||document.documentElement.clientWidth||0;
              var vh=window.innerHeight||document.documentElement.clientHeight||0;
              return (r.left+r.width/2)+'|'+(r.top+r.height/2)+'|'+vw+'|'+vh;
            })()
        """.trimIndent()

        internal val JS_CLICK = JS_WB_PROBE_FN + """
            (function(){
              var ref=__REF__;
              var els=document.querySelectorAll('[data-wb-ref="'+ref+'"]');
              if(!els.length)return 'notfound';
              if(els.length>1)return 'err duplicate ref on page; take a new snapshot';
              var el=els[0];
              if(el.disabled)return 'err element is disabled';
              // The page may have swapped this element since the probe
              // (cursor glide included); act only on what was probed.
              if(wbProbe(el).fp!==__FP__){
                return 'err element changed since it was checked; take a new snapshot';
              }
              el.scrollIntoView({block:'center',inline:'center',behavior:'instant'});
              var r=el.getBoundingClientRect();
              if(r.width<1||r.height<1)return 'err element is not visible';
              var cs=window.getComputedStyle(el);
              if(cs.display==='none'||cs.visibility==='hidden'||cs.opacity==='0'){
                return 'err element is not visible';
              }
              if(el.closest&&el.closest('[aria-hidden="true"]')){
                return 'err element is aria-hidden';
              }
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
                probe.visible+' '+probe.labelText+' '+probe.alt+' '+
                probe.placeholder+' '+probe.title+' '+probe['class']+' '+probe.data).toLowerCase();
              var compact=hay.replace(/[^a-z0-9]+/g,'');
              var words=hay.split(/[^a-z0-9]+/).map(function(w){
                return w.replace(/[0-9]+$/,'');});
              var promo=words.indexOf('promo')>=0||words.indexOf('coupon')>=0||
                words.indexOf('voucher')>=0;
              var codeWord=words.indexOf('code')>=0&&!promo&&
                (!probe.maxlength||+probe.maxlength<=10);
              if(itype==='password'||codeWord||
                 /(^|\s)(current-password|new-password|one-time-code|cc-[a-z-]+|transaction-amount)(\s|$)/.test(ac)||
                 /password|passwd|passphrase|userpass|credential|passcode|onetimecode|authcode|otpcode|verificationcode|confirmationcode|securitycode|cardnumber|creditcard|debitcard|cardholder|cardexpiry|cvv|cvc|bankaccount|accountnumber|routingnumber|sortcode|privatekey|apikey|secretkey|accesstoken|refreshtoken|socialsecurity|nationalid|passportnumber|paymentpin|transactionpin|mpin|totp|expdate|expiry|expirationdate/.test(compact)||
                 /(^|[^a-z])(pin|otp|totp|2fa|mfa|ssn|iban|pwd|pw|pass|secret|token|card|expiry|auth|credential)([0-9]*)([^a-z0-9]|$)/.test(hay)||
                 /পাসওয়ার্ড|ওটিপি|গোপন|কার্ড/.test(hay)||
                 probe.name.toLowerCase()==='code'||probe.id.toLowerCase()==='code'){
                return 'err password/OTP/payment/secret fields are never typed into by the agent; the user must enter it';
              }
              var formHasSens=probe.formFields.split('\u0002').some(function(d){
                var f=d.split('\u0003');
                return f[0]==='password'||
                  /(^|\s)(cc-[a-z-]+|one-time-code|current-password|new-password)(\s|$)/.test((f[3]||'').toLowerCase())||
                  /cardnumber|creditcard|cvv|cvc|password|passwd|expiry|expdate/.test(
                    ((f[1]||'')+(f[2]||'')+(f[4]||'')+(f[6]||'')+(f[7]||'')+(f[8]||''))
                      .toLowerCase().replace(/[^a-z0-9]+/g,''));
              });
              if(formHasSens&&(probe.inputmode==='numeric'||probe.inputmode==='decimal'||
                 itype==='tel'||itype==='number')){
                return 'err numeric field inside a password/payment form; the user must enter it';
              }
              if((probe.inputmode==='numeric'||probe.inputmode==='decimal')&&
                 probe.maxlength&&+probe.maxlength>=3&&+probe.maxlength<=8){
                return 'err short numeric code field; the user must enter it';
              }
              var pat=probe.pattern||'';
              var patCode=/(\[0-9\]|\\d)\{([3-8])(,[3-8])?\}/.test(pat)||
                (pat.length<=40&&!/[+*]/.test(pat)&&
                 ((pat.match(/\[0-9\]|\\d/g)||[]).length>=3&&
                  (pat.match(/\[0-9\]|\\d/g)||[]).length<=8));
              if((probe.inputmode==='numeric'||probe.inputmode==='decimal')&&patCode){
                return 'err numeric-pattern code field; the user must enter it';
              }
              if(el.disabled||el.readOnly)return 'err field is disabled or read-only';
              if(tag==='INPUT'&&['hidden','file','checkbox','radio','submit','button','reset','image','range','color'].indexOf(itype)>=0){
                return 'err element is not a text field';
              }
              el.scrollIntoView({block:'center',behavior:'instant'});
              if(el.focus)el.focus();
              if(el.isContentEditable){
                document.execCommand('selectAll',false,null);
                document.execCommand('insertText',false,text);
              }else if(tag==='INPUT'||tag==='TEXTAREA'){
                var proto=tag==='INPUT'?window.HTMLInputElement.prototype:window.HTMLTextAreaElement.prototype;
                var setter=Object.getOwnPropertyDescriptor(proto,'value');
                if(setter&&setter.set)setter.set.call(el,text);else el.value=text;
                // input only: a synthetic change fires autosave/autosend/
                // search-navigate handlers unconfirmed. Native change
                // fires on blur; submit paths confirm first.
                el.dispatchEvent(new Event('input',{bubbles:true}));
              }else if(tag==='SELECT'){
                el.value=text;
                if(el.value!==text)return 'err no such option in this select';
                el.dispatchEvent(new Event('input',{bubbles:true}));
                el.dispatchEvent(new Event('change',{bubbles:true}));
              }else{
                return 'err element is not a text field';
              }
              if(submit){
                // Submit exactly once: Enter plus requestSubmit can
                // double-send an order/message when a keydown handler
                // also submits.
                var form=el.form||(el.closest?el.closest('form'):null);
                if(form&&form.requestSubmit)form.requestSubmit();
                else if(form)form.submit();
                else{
                  var kd=new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:13,bubbles:true,cancelable:true});
                  el.dispatchEvent(kd);
                  el.dispatchEvent(new KeyboardEvent('keyup',{key:'Enter',code:'Enter',keyCode:13,bubbles:true}));
                }
              }
              return 'ok typed into '+(ref||'focused field');
            })()
        """.trimIndent()

        internal val JS_HOVER = JS_WB_PROBE_FN + """
            (function(){
              var ref=__REF__;
              var els=document.querySelectorAll('[data-wb-ref="'+ref+'"]');
              if(!els.length)return 'notfound';
              if(els.length>1)return 'err duplicate ref on page; take a new snapshot';
              var el=els[0];
              if(wbProbe(el).fp!==__FP__){
                return 'err element changed since it was checked; take a new snapshot';
              }
              el.scrollIntoView({block:'center',inline:'center',behavior:'instant'});
              var r=el.getBoundingClientRect();
              if(r.width<1||r.height<1)return 'err element is not visible';
              var cx=r.left+r.width/2,cy=r.top+r.height/2;
              var opts={bubbles:true,cancelable:true,clientX:cx,clientY:cy,button:0};
              try{el.dispatchEvent(new PointerEvent('pointerover',opts));}catch(e){}
              el.dispatchEvent(new MouseEvent('mouseover',opts));
              el.dispatchEvent(new MouseEvent('mouseenter',
                {bubbles:false,cancelable:true,clientX:cx,clientY:cy}));
              try{el.dispatchEvent(new PointerEvent('pointermove',opts));}catch(e){}
              el.dispatchEvent(new MouseEvent('mousemove',opts));
              return 'ok hovered '+ref;
            })()
        """.trimIndent()

        internal val JS_PRESS_KEY = """
            (function(){
              var key=__KEY__;
              var el=document.activeElement||document.body;
              var tag=(el.tagName||'').toLowerCase();
              var type=(el.getAttribute&&el.getAttribute('type')||'').toLowerCase();
              var ac=(el.getAttribute&&el.getAttribute('autocomplete')||'').toLowerCase();
              var editable=el.isContentEditable||
                tag==='textarea'||
                (tag==='input'&&['text','search','email','url','tel','number',''].indexOf(type)>=0);
              var sensitive=type==='password'||
                /(^|\s)(current-password|new-password|one-time-code|cc-[a-z-]+)(\s|$)/.test(ac);
              function kd(k){
                var code=k==='Space'?'Space':k;
                var ev=new KeyboardEvent('keydown',
                  {key:k==='Space'?' ':k,code:code,bubbles:true,cancelable:true});
                var notPrevented=el.dispatchEvent(ev);
                el.dispatchEvent(new KeyboardEvent('keyup',
                  {key:k==='Space'?' ':k,code:code,bubbles:true}));
                return notPrevented;
              }
              if((key==='Backspace'||key==='Delete')&&sensitive){
                return 'err refusing to edit a password/OTP/payment field; the user must do it themselves';
              }
              var focused=el&&el!==document.body&&
                el!==document.documentElement;
              if(!focused&&(key==='Enter'||key==='Backspace'||
                   key==='Delete')){
                return 'err no element is focused, so '+key+
                  ' would do nothing; browse_click or '+
                  'browse_type into a field first, then press '+
                  'the key';
              }
              var proceed=kd(key);
              if(!proceed)return 'ok pressed '+key+' (page handled it)';
              function insertText(t){
                if(el.isContentEditable){
                  document.execCommand('insertText',false,t);
                }else if(typeof el.setRangeText==='function'){
                  var a=el.selectionStart==null?el.value.length:el.selectionStart;
                  var b=el.selectionEnd==null?a:el.selectionEnd;
                  el.setRangeText(t,a,b,'end');
                  el.dispatchEvent(new Event('input',{bubbles:true}));
                }
              }
              function deleteRange(backward){
                if(el.isContentEditable){
                  document.execCommand(backward?'delete':'forwardDelete',false,null);
                  return;
                }
                if(typeof el.setRangeText!=='function')return;
                var a=el.selectionStart,b=el.selectionEnd;
                if(a==null)return;
                if(a===b){
                  if(backward&&a>0)a=a-1;
                  else if(!backward&&b<el.value.length)b=b+1;
                  else return;
                }
                el.setRangeText('',a,b,'end');
                el.dispatchEvent(new Event('input',{bubbles:true}));
              }
              if(key==='Enter'){
                if(tag==='button'||tag==='a'||
                   (el.getAttribute&&el.getAttribute('role')==='button')){
                  el.click();
                }else if(tag==='textarea'||el.isContentEditable){
                  insertText('\n');
                }else if(tag==='input'&&el.form){
                  if(el.form.requestSubmit)el.form.requestSubmit();
                  else el.form.submit();
                }
              }else if(key==='Escape'){
                if(el.blur)el.blur();
              }else if(key==='Tab'){
                var sel='a[href],button:not([disabled]),input:not([disabled]):not([type="hidden"]),'+
                  'select:not([disabled]),textarea:not([disabled]),[tabindex]:not([tabindex="-1"]),'+
                  '[contenteditable="true"]';
                var nodes=Array.prototype.slice.call(document.querySelectorAll(sel))
                  .filter(function(n){
                    var r=n.getBoundingClientRect();
                    return r.width>0&&r.height>0;
                  });
                if(nodes.length){
                  var i=nodes.indexOf(el);
                  nodes[(i+1)%nodes.length].focus();
                }
              }else if(key==='Backspace'){
                if(editable)deleteRange(true);
              }else if(key==='Delete'){
                if(editable)deleteRange(false);
              }else if(key==='Space'){
                if(tag==='button'||(tag==='input'&&
                   (type==='checkbox'||type==='radio'||type==='submit'||type==='button'))){
                  el.click();
                }else if(editable){
                  insertText(' ');
                }else{
                  window.scrollBy(0,Math.round(window.innerHeight*0.9));
                }
              }else if(key==='ArrowLeft'||key==='ArrowRight'){
                if(editable&&typeof el.setSelectionRange==='function'&&
                   el.selectionStart!=null){
                  var pos=el.selectionStart+(key==='ArrowLeft'?-1:1);
                  pos=Math.max(0,Math.min(el.value.length,pos));
                  try{el.setSelectionRange(pos,pos);}catch(e){}
                }else{
                  window.scrollBy(key==='ArrowLeft'?-120:120,0);
                }
              }else if(key==='ArrowUp'||key==='ArrowDown'){
                if(!editable||tag==='input'){
                  window.scrollBy(0,key==='ArrowUp'?-120:120);
                }
              }else if(key==='Home'||key==='End'){
                if(editable&&typeof el.setSelectionRange==='function'){
                  var p=key==='Home'?0:el.value.length;
                  try{el.setSelectionRange(p,p);}catch(e){}
                }else{
                  window.scrollTo(0,key==='Home'?0:document.body.scrollHeight);
                }
              }else if(key==='PageUp'||key==='PageDown'){
                window.scrollBy(0,Math.round(window.innerHeight*0.9)*
                  (key==='PageUp'?-1:1));
              }
              var now=document.activeElement;
              var where=now&&now!==document.body&&
                now!==document.documentElement?
                ' focused='+(now.tagName||'').toLowerCase()+
                (now.id?'#'+String(now.id).substring(0,40):''):
                ' (no element focused)';
              return 'ok pressed '+key+where;
            })()
        """.trimIndent()

        internal val JS_FIND = """
            (function(){
              var q=__TEXT__;
              var needle=q.toLowerCase();
              var count=0;var contexts=[];var nodes=0;
              function clean(v){
                return String(v||'')
                  .replace(/[\u0000-\u001f\u007f]+/g,' ')
                  .replace(/\s+/g,' ').trim();
              }
              var walker=document.createTreeWalker(
                document.body,NodeFilter.SHOW_TEXT,null);
              var node;
              while((node=walker.nextNode())&&nodes<5000){
                nodes++;
                var parent=node.parentElement;
                if(!parent)continue;
                var ptag=parent.tagName;
                if(ptag==='SCRIPT'||ptag==='STYLE'||ptag==='NOSCRIPT'||
                   ptag==='TEXTAREA')continue;
                var text=node.nodeValue||'';
                if(!text.trim())continue;
                var lower=text.toLowerCase();
                var idx=lower.indexOf(needle);
                if(idx<0)continue;
                var style=window.getComputedStyle(parent);
                if(style.display==='none'||style.visibility==='hidden')continue;
                while(idx>=0&&count<999){
                  count++;
                  if(contexts.length<5){
                    var from=Math.max(0,idx-60);
                    var to=Math.min(text.length,idx+needle.length+60);
                    contexts.push(clean(
                      (from>0?'...':'')+text.substring(from,to)+
                      (to<text.length?'...':'')));
                  }
                  idx=lower.indexOf(needle,idx+Math.max(1,needle.length));
                }
              }
              if(!count)return 'No matches for "'+q+'" on this page.';
              var out=count+' match(es) for "'+q+'"'+
                (count>=999?' (capped)':'')+':';
              for(var i=0;i<contexts.length;i++){
                out+='\n- '+contexts[i].substring(0,200);
              }
              return out;
            })()
        """.trimIndent()
    }
}
