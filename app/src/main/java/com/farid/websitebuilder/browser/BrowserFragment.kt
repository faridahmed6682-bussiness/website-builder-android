package com.farid.websitebuilder.browser

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.MimeTypeMap
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.farid.websitebuilder.core.Wiring
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Browser tab UI: address bar, back/forward/reload, the real [WebView] (the
 * user touches the page directly — no screencast translation layer), a
 * native mouse-like cursor overlay showing where the agent clicks/types/
 * scrolls (with tap ripple), site-approval dialogs (allow once / always
 * allow / take over / deny) with an always-allowed sites list, a
 * takeover toggle (persisted across process death), confirmation dialogs
 * for consequential agent actions / JS dialogs / downloads / uploads, a
 * real file picker, and cookies.txt import into the encrypted [CookieVault].
 *
 * UI is built in code so this slice owns no layout resources. The agent drives
 * the page through [controller]; while the user has taken over, the controller
 * refuses agent actions and the note under the address bar says so plainly.
 *
 * Arguments: [ARG_UID] (signed-in uid, keys the cookie vault; default "local"),
 * [ARG_START_URL] (optional first page).
 */
class BrowserFragment : Fragment() {

    /** Agent-facing controller for this tab; valid between onCreateView/onDestroyView. */
    var controller: BrowserController? = null
        private set

    private var webView: WebView? = null
    private var addressBar: EditText? = null
    private var backButton: Button? = null
    private var forwardButton: Button? = null
    private var takeoverButton: Button? = null
    private var takeoverNote: TextView? = null
    private var progressBar: ProgressBar? = null
    private var vault: CookieVault? = null
    private var cursorOverlay: CursorOverlayView? = null
    private var pageContainer: FrameLayout? = null
    private var allowedSites: AllowedSites? = null
    private var rootLayout: LinearLayout? = null
    private var uid: String = "local"
    private var activeDialog: AlertDialog? = null

    // ---- cookie-jar session sequencing (audit H1/H2)
    // This fragment claims a jar generation at view creation; restore
    // must complete for that generation before any navigation/harvest,
    // and a superseded fragment's harvest/clear is dropped by the vault.
    private var sessionGeneration: Long = -1L

    @Volatile private var restoreState: RestoreState = RestoreState.PENDING
    @Volatile private var harvestSuppressed: Boolean = false
    @Volatile private var clearBlankSeen: Boolean = false
    @Volatile private var switchPrepared: Boolean = false
    // Cached prepare result: only a confirmed clear latches true.
    // Concurrent prepare calls serialise on prepareMutex and await
    // the same operation instead of the second lying "done" while
    // the first is still harvesting/clearing (audit M1).
    @Volatile private var prepareResult: Boolean? = null
    private val prepareMutex = Mutex()
    @Volatile private var clearInProgress: Boolean = false
    // Page open when a switch was prepared, so a cancelled switch can
    // reload it instead of leaving a blank tab (audit L3).
    @Volatile private var preparedPageUrl: String? = null
    private val dialogMutex = Mutex()

    private enum class RestoreState { PENDING, READY, FAILED, CLOSED }

    /** True once this account's sign-ins are restored and browsing may start. */
    val isSessionReady: Boolean get() = restoreState == RestoreState.READY

    /** Notified when restore completes/fails; host may register the
     *  agent controller only once ready (it is gated until then anyway). */
    var onSessionReadyChanged: ((Boolean) -> Unit)? = null

    /**
     * State + controller gate move synchronously on any thread
     * (both are volatile/atomic); the host callback is delivered
     * on the main thread, where host UI/registry work belongs
     * (audit H1). Sequenced callers (prepare/resume/clear) hop to
     * Main before calling this, so their callbacks stay ordered.
     */
    private fun setRestoreState(state: RestoreState) {
        restoreState = state
        controller?.setSessionReady(state == RestoreState.READY)
        val callback = onSessionReadyChanged ?: return
        val ready = state == RestoreState.READY
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback.invoke(ready)
        } else {
            Handler(Looper.getMainLooper()).post { callback.invoke(ready) }
        }
    }
    private var pendingFilePick: ((Array<Uri>?) -> Unit)? = null

    private val filePickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            val pending = pendingFilePick
            pendingFilePick = null
            pending?.invoke(uris.takeIf { it.isNotEmpty() }?.toTypedArray())
        }

    private val singleFilePickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val pending = pendingFilePick
            pendingFilePick = null
            pending?.invoke(uri?.let { arrayOf(it) })
        }

    private val importCookiesLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null || view == null) return@registerForActivityResult
            val currentVault = vault ?: return@registerForActivityResult
            if (restoreState != RestoreState.READY) {
                toast("Saved sign-ins are not restored yet; try the import again in a moment.")
                return@registerForActivityResult
            }
            val generation = sessionGeneration
            val resolver = requireContext().contentResolver
            viewLifecycleOwner.lifecycleScope.launch {
                val textResult = withContext(Dispatchers.IO) {
                    runCatching {
                        // Stream with a hard cap; never load an unbounded file.
                        val bytes = resolver.openInputStream(uri)?.use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            var total = 0
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                total += read
                                require(total <= CookieVault.MAX_IMPORT_CHARS) {
                                    "cookies.txt is too large (max 2 MB)."
                                }
                                out.write(buffer, 0, read)
                            }
                            out.toByteArray()
                        } ?: error("Could not open the file.")
                        String(bytes, Charsets.UTF_8)
                    }
                }
                val text = textResult.getOrElse { e ->
                    toast("Cookie import failed: ${e.message ?: "unknown error"}")
                    return@launch
                }
                // Preview first: importing replaces existing sessions for
                // the same domain/path/name, so the user approves the
                // domains and overwrites before anything changes.
                val preview = withContext(Dispatchers.IO) {
                    runCatching { currentVault.previewImportCookiesTxt(text) }
                }.getOrElse { e ->
                    toast("Cookie import failed: ${e.message ?: "unknown error"}")
                    return@launch
                }
                if (preview.imported == 0) {
                    toast("No usable cookies found in that file.")
                    return@launch
                }
                val domainNote = cappedDomainList(preview.domains)
                val overwriteNote = if (preview.overwriteCount > 0) {
                    " It will replace ${preview.overwriteCount} existing " +
                        "saved sign-in(s) for: ${cappedDomainList(preview.overwriteDomains)}."
                } else {
                    ""
                }
                val evictionNote = if (preview.evictionCount > 0) {
                    " ${preview.evictionCount} existing saved sign-in(s) for: " +
                        "${cappedDomainList(preview.evictionDomains)} will be " +
                        "removed to make room (vault limit)."
                } else {
                    ""
                }
                val approved = showConfirmDialog(
                    title = "Import cookies?",
                    message = "Import ${preview.imported} cookie(s) for: $domainNote." +
                        overwriteNote + evictionNote +
                        " Only import a cookies file you exported yourself — " +
                        "someone else's file can sign you in as them.",
                    confirmLabel = "Import",
                )
                if (!approved) {
                    toast("Cookie import cancelled.")
                    return@launch
                }
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        currentVault.importCookiesTxt(
                            text,
                            generation = generation,
                            expectedOverwrites = preview.overwriteCount,
                            expectedOverwriteKeys = preview.overwriteKeys,
                            expectedEvictionKeys = preview.evictionKeys,
                            expectedVaultVersion = preview.vaultVersion,
                        )
                    }
                }
                result.onSuccess { imported ->
                    // Counts + domains only; cookie values are never shown.
                    toast(
                        "Imported ${imported.imported} cookies" +
                            (if (imported.domains.isEmpty()) {
                                "."
                            } else {
                                " for: ${cappedDomainList(imported.domains)}"
                            }) +
                            if (imported.evictedCount > 0) {
                                " ${imported.evictedCount} older saved sign-in(s) " +
                                    "were removed to make room."
                            } else {
                                ""
                            }
                    )
                    controller?.reloadUser()
                }.onFailure { e ->
                    if (e is CookieVault.ImportNotConfirmedException &&
                        generation == sessionGeneration &&
                        restoreState == RestoreState.READY
                    ) {
                        // Partial jar: close the session so navigation
                        // and authoritative harvest gate until Go
                        // re-restores the full set (audit M4).
                        setRestoreState(RestoreState.FAILED)
                    }
                    toast("Cookie import failed: ${e.message ?: "unknown error"}")
                }
            }
        }

    private fun cappedDomainList(domains: List<String>): String {
        val shown = domains.take(5).joinToString(", ")
        val extra = domains.size - 5
        return if (extra > 0) "$shown and $extra more" else shown
    }

    /**
     * Sequenced account switch / sign-out, awaited by the host BEFORE it
     * replaces this fragment or creates one for another uid:
     * harvest this account's jar into its vault -> stop+blank the page
     * and clear persistent WebView storage (localStorage/IndexedDB/
     * cache/history; profile-global, also wipes preview storage) ->
     * clear the runtime jar (confirmed) -> end this jar generation.
     * Only then may the next fragment claim a generation and restore.
     * Returns false when the jar clear could not be confirmed; the next
     * restore still clears first and fails closed, so isolation holds
     * either way. Safe to call when the view is already destroyed.
     */
    suspend fun prepareForAccountSwitch(): Boolean =
        prepareMutex.withLock {
            prepareResult?.let { return@withLock it }
            val cleared = prepareForAccountSwitchLocked()
            val currentVault = vault
            // Latch only a confirmed clear, or a generation already
            // superseded (no retry by this fragment can clear a jar
            // the next account owns; its restore clears first). A
            // plain unconfirmed clear stays retryable: the next call
            // re-attempts instead of reporting a false success.
            if (cleared || currentVault == null ||
                sessionGeneration < 0 ||
                !currentVault.isCurrentSession(sessionGeneration)
            ) {
                prepareResult = cleared
                switchPrepared = true
            }
            cleared
        }

    /**
     * Resume this tab after the host prepared a switch/sign-out but
     * then cancelled it and kept this fragment: claim a fresh jar
     * generation and restore this account's sign-ins again instead of
     * staying CLOSED forever (audit M1). Host wiring: call this when
     * a prepared switch is abandoned; otherwise replace the fragment.
     */
    suspend fun resumeAfterCancelledSwitch(): Boolean =
        prepareMutex.withLock {
            // Host calls this from an IO scope (audit H1): every
            // view/state touch below hops to Main; only the vault
            // restore itself runs on IO.
            val currentVault = withContext(Dispatchers.Main) {
                // No live tab: do not inject the jar for a preview/other
                // WebView to share; a recreated view restores itself
                // (audit L3).
                if (view == null || controller == null) {
                    return@withContext null
                }
                if (restoreState != RestoreState.CLOSED) {
                    return@withContext null
                }
                vault
            }
            if (currentVault == null) {
                // Distinguish "not closed" (report readiness) from
                // "no live tab / no vault" (false), as before.
                return@withLock restoreState == RestoreState.READY &&
                    view != null && controller != null
            }
            sessionGeneration = currentVault.beginSession()
            prepareResult = null
            switchPrepared = false
            // A queued clear must not be undone by resuming: keep
            // harvest suppressed until it lands (the vault clear is
            // owner-aware and empties this jar; audit M3).
            harvestSuppressed = clearInProgress
            clearBlankSeen = false
            val generation = sessionGeneration
            withContext(Dispatchers.Main) {
                setRestoreState(RestoreState.PENDING)
            }
            val restored = withContext(Dispatchers.IO) {
                runCatching { currentVault.restore(generation) }.getOrNull()
            }
            withContext(Dispatchers.Main) {
                if (restored == null || restored < 0) {
                    setRestoreState(RestoreState.FAILED)
                    false
                } else {
                    setRestoreState(RestoreState.READY)
                    val reloadUrl = resumeReloadUrl(
                        preparedPageUrl, clearInProgress, view != null,
                    )
                    preparedPageUrl = null
                    val ctrl = controller
                    if (reloadUrl != null && ctrl != null && view != null) {
                        // Reload the pre-prepare page instead of leaving a
                        // blank tab with a stale address bar (audit L3).
                        runCatching {
                            viewLifecycleOwner.lifecycleScope.launch {
                                ctrl.navigateUser(reloadUrl)
                            }
                        }
                    } else if (addressBar?.text?.toString() == "about:blank") {
                        addressBar?.setText("")
                    }
                    true
                }
            }
        }

    private suspend fun prepareForAccountSwitchLocked(): Boolean {
        val currentVault = vault
        val generation = sessionGeneration
        val wasReady = restoreState == RestoreState.READY
        // Read the live URL on Main, once (audit H1): prepare runs
        // on IO (clearRuntimeSession / host scopes), where a direct
        // WebView read throws and used to abort the whole sequence
        // before harvest/storage wipe/jar clear. A failed read must
        // not abort it either — the wipe + jar clear below still run.
        val pageUrl = try {
            withContext(Dispatchers.Main) { controller?.currentUrl }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }?.takeIf { it.isNotBlank() && it != "about:blank" }
        preparedPageUrl = pageUrl
        // Capture jar headers while this generation still owns the
        // jar; the merge below is generation/version-checked.
        val capture = if (wasReady && !harvestSuppressed &&
            currentVault != null && pageUrl != null
        ) {
            currentVault.captureHarvest(listOf(pageUrl), generation)
        } else {
            null
        }
        // Main thread: close the session, stop the live page and
        // wipe persistent storage before the jar clear, so page
        // timers cannot re-set either. Guarded so a view failure
        // here can never skip the jar clear that follows.
        try {
            withContext(Dispatchers.Main) {
                setRestoreState(RestoreState.CLOSED)
                val ctrl = controller
                if (ctrl != null) {
                    ctrl.clearBrowsingData()
                } else if (currentVault == null || generation < 0 ||
                    currentVault.isCurrentSession(generation)
                ) {
                    // No live WebView (tab never opened / view destroyed):
                    // persistent storage still exists in the shared profile.
                    // Guarded by generation: a superseded fragment must not
                    // wipe the next account's storage.
                    context?.let { clearProfileStorage(it) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Session still closes synchronously (state + controller
            // gate are thread-safe); only the host callback posts.
            setRestoreState(RestoreState.CLOSED)
        }
        val cleared = withContext(Dispatchers.IO) {
            if (capture != null && currentVault != null) {
                runCatching { currentVault.harvestCapture(capture) }
            }
            val jarCleared = if (currentVault != null && generation >= 0) {
                runCatching { currentVault.clearRuntimeJarIfCurrent(generation) }
                    .getOrDefault(false)
            } else {
                runCatching {
                    CookieVault.clearRuntimeJarBlockingStandalone()
                }.getOrDefault(false)
            }
            if (jarCleared) {
                if (currentVault != null && generation >= 0) {
                    currentVault.endSession(generation)
                } else {
                    CookieVault.invalidateJarSession()
                }
            }
            // Unconfirmed clear: keep the generation current so a
            // retry can still clear this jar (ending it would make
            // every retry report false while the cookies stay live).
            // If the host replaces us anyway, the next beginSession
            // supersedes and its restore clears first, fail-closed.
            jarCleared
        }
        return cleared
    }

    /**
     * Sign the WebView out of everything (runtime jar + persistent
     * storage) without touching the saved vault. Callback form of
     * [prepareForAccountSwitch] for hosts that cannot suspend; the host
     * must wait for [onDone] before hosting another account's fragment.
     */
    fun clearRuntimeSession(onDone: ((Boolean) -> Unit)? = null) {
        // Process scope: activity/fragment death mid-switch must not
        // cancel the harvest/clear sequence halfway.
        PROCESS_SCOPE.launch {
            val cleared = runCatching { prepareForAccountSwitch() }
                .getOrDefault(false)
            withContext(Dispatchers.Main) { onDone?.invoke(cleared) }
        }
    }

    /**
     * Delete saved sign-ins entirely: vault file, Keystore key, runtime
     * jar, and persistent WebView storage. The live page is stopped and
     * blanked first and harvest is suppressed until the user/agent
     * navigates again, so the still-open page cannot re-create the
     * cleared sign-ins.
     */
    fun clearSavedSignIns(onDone: (() -> Unit)? = null) {
        // View/WebView work below is main-thread only (audit H1):
        // an off-main caller is re-dispatched whole, so the
        // in-progress flag, state and wipe stay ordered on Main
        // and a throw there can never wedge clearInProgress.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { clearSavedSignIns(onDone) }
            return
        }
        if (clearInProgress) {
            onDone?.invoke()
            return
        }
        clearInProgress = true
        val currentVault = vault
        val generation = sessionGeneration
        val wasClosed = restoreState == RestoreState.CLOSED
        harvestSuppressed = true
        clearBlankSeen = false
        // PENDING for the whole async clear: navigation/harvest stay
        // gated until it confirms, so a page loaded mid-clear cannot
        // harvest after unsuppression (audit L2). A CLOSED tab (switch
        // prepared) stays closed.
        if (!wasClosed) setRestoreState(RestoreState.PENDING)
        // Guarded: even if the view wipe throws, the vault/jar
        // clear below must still run and clearInProgress must
        // still reset in its completion (audit H1).
        runCatching {
            val ctrl = controller
            if (ctrl != null) {
                ctrl.clearBrowsingData()
            } else if (currentVault == null || generation < 0 ||
                currentVault.isCurrentSession(generation)
            ) {
                context?.let { clearProfileStorage(it) }
            }
        }
        if (currentVault == null) {
            // No vault was ever created for this tab: nothing to
            // delete, and no state to force — a CLOSED/PENDING tab
            // must not be force-READYed by a clear (audit L2).
            clearInProgress = false
            if (!wasClosed && restoreState == RestoreState.PENDING) {
                setRestoreState(RestoreState.FAILED)
            }
            onDone?.invoke()
            return
        }
        PROCESS_SCOPE.launch(Dispatchers.IO) {
            // Generation-guarded jar clear: if the account switched
            // while this was queued, the vault is still deleted but
            // the next account's jar is left alone (audit H1).
            val cleared = runCatching {
                currentVault.clear(generation)
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                clearInProgress = false
                if (cleared && generation != sessionGeneration) {
                    // A same-uid resume re-claimed the jar while this
                    // clear was queued; it has now emptied jar+vault.
                    // Keep harvest suppressed until blank+navigation
                    // so the live page cannot resurrect sign-ins.
                    harvestSuppressed = true
                    clearBlankSeen = false
                }
                // Jar is confirmed empty by clear(); browsing may resume
                // (harvest stays suppressed until the next navigation).
                // If clearing failed, stay closed rather than browse
                // with sign-ins the user asked to delete.
                if (generation == sessionGeneration &&
                    restoreState != RestoreState.CLOSED
                ) {
                    setRestoreState(
                        if (cleared) RestoreState.READY else RestoreState.FAILED
                    )
                }
                toast(
                    if (cleared) {
                        "Saved sign-ins cleared."
                    } else {
                        "Saved sign-ins could not be cleared fully; " +
                            "the browser is paused. Tap Go to retry."
                    }
                )
                onDone?.invoke()
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val context = requireContext()
        uid = arguments?.getString(ARG_UID)?.takeIf { it.isNotBlank() } ?: "local"
        vault = CookieVault(context, uid)
        allowedSites = AllowedSites(context, uid)
        // Claim jar ownership before anything can navigate/harvest.
        // A previous fragment for another account is superseded here:
        // its pending harvest/clear will be dropped by the vault.
        sessionGeneration = vault!!.beginSession()
        switchPrepared = false
        prepareResult = null
        clearInProgress = false
        preparedPageUrl = null
        harvestSuppressed = false
        clearBlankSeen = false
        restoreState = RestoreState.PENDING

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            rootLayout = this
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // ---- toolbar: back / forward / reload / address / go
        val toolbar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        backButton = Button(context).apply {
            text = "‹"
            contentDescription = "Back"
            setOnClickListener { controller?.backUser(); refreshNavButtons() }
        }
        forwardButton = Button(context).apply {
            text = "›"
            contentDescription = "Forward"
            setOnClickListener { controller?.forwardUser(); refreshNavButtons() }
        }
        val reloadButton = Button(context).apply {
            text = "↻"
            contentDescription = "Reload"
            setOnClickListener { controller?.reloadUser() }
        }
        addressBar = EditText(context).apply {
            hint = "Address or search (DuckDuckGo)"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    goToAddress()
                    true
                } else {
                    false
                }
            }
        }
        val goButton = Button(context).apply {
            text = "Go"
            setOnClickListener { goToAddress() }
        }
        toolbar.addView(backButton)
        toolbar.addView(forwardButton)
        toolbar.addView(reloadButton)
        toolbar.addView(
            addressBar,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        toolbar.addView(goButton)
        root.addView(toolbar)

        progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            visibility = View.GONE
        }
        root.addView(
            progressBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // ---- takeover row: note + toggle + cookie import
        val takeoverRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        takeoverNote = TextView(context).apply {
            text = NOTE_AGENT_DRIVING
        }
        takeoverButton = Button(context).apply {
            text = "Take over"
            setOnClickListener { toggleTakeover() }
        }
        val cookiesButton = Button(context).apply {
            text = "Cookies"
            contentDescription = "Saved sign-ins: import cookies.txt or clear them"
            setOnClickListener { showCookiesMenu() }
        }
        val sitesButton = Button(context).apply {
            text = "Sites"
            contentDescription =
                "Sites the agent may always use without asking; tap to review or revoke"
            setOnClickListener { showAllowedSitesMenu() }
        }
        takeoverRow.addView(
            takeoverNote,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        takeoverRow.addView(takeoverButton)
        takeoverRow.addView(sitesButton)
        takeoverRow.addView(cookiesButton)
        root.addView(takeoverRow)
        // Honest residual (audit M12): WebSocket/WebRTC traffic does not
        // pass the request gate, so a public page may still attempt
        // local-network connections the browser cannot see or block.
        root.addView(
            TextView(context).apply {
                text = "Note: websites may still try local-network connections " +
                    "(WebSocket) that this browser cannot see or block."
                textSize = 11f
            }
        )

        // ---- the page itself
        val page = WebView(context)
        webView = page
        val ctrl = BrowserController(page)
        controller = ctrl
        ctrl.onUrlChanged = { url ->
            if (url != null && addressBar?.hasFocus() != true) {
                addressBar?.setText(url)
            }
            progressBar?.visibility = View.VISIBLE
            refreshNavButtons()
        }
        ctrl.onPageFinished = { url ->
            progressBar?.visibility = View.GONE
            if (url != null && addressBar?.hasFocus() != true) {
                addressBar?.setText(url)
            }
            refreshNavButtons()
            if (url == "about:blank") {
                clearBlankSeen = true
            } else if (harvestSuppressed && clearBlankSeen &&
                !url.isNullOrBlank()
            ) {
                // First real navigation after a clear: harvest resumes
                // for pages the user/agent opens from here on.
                harvestSuppressed = false
                clearBlankSeen = false
            }
            harvestCurrentPage(url)
        }
        ctrl.onError = { message ->
            progressBar?.visibility = View.GONE
            toast(message)
        }
        ctrl.onProgress = { progress ->
            progressBar?.let { bar ->
                bar.progress = progress
                bar.visibility = if (progress in 1..99) View.VISIBLE else View.GONE
            }
        }
        // Confirmation gate: submits / sensitive clicks / uploads /
        // downloads ask the user here; no dialog possible = "no".
        ctrl.confirmer = { request ->
            showConfirmDialog(request.title, request.message, request.confirmLabel)
        }
        // Site approval + always-allowed list (per account). The
        // controller fails closed when these are unwired.
        ctrl.siteApprover = { request -> showSiteApprovalDialog(request) }
        ctrl.alwaysAllowedSitesProvider = { allowedSites?.list().orEmpty() }
        ctrl.onAlwaysAllowSite = { origin -> allowedSites?.allow(origin) }
        ctrl.jsDialogHandler = { request -> showJsDialog(request) }
        ctrl.fileChooserHandler = { request -> pickFiles(request) }
        ctrl.onWebViewReplaced = { _, newView ->
            // Render process died and the controller swapped the view in
            // its parent slot; keep our ref (and harvest/destroy) honest.
            // If the crashed view had no parent, attach the fresh one so
            // the tab is not left blank while the agent drives a
            // detached view.
            webView = newView
            if (newView.parent == null) {
                // Under the cursor overlay (index 0), never above it.
                pageContainer?.addView(
                    newView,
                    0,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
            refreshNavButtons()
        }
        // Persist takeover so a process death / tab recreation cannot
        // silently hand the page back to the agent mid sign-in/payment.
        ctrl.onPausedChanged = { paused ->
            persistPaused(paused)
            // Pause can also come from the site-approval dialog's
            // "Take over myself"; keep the toggle/note honest.
            if (Looper.myLooper() == Looper.getMainLooper()) {
                syncTakeoverUi()
            } else {
                Handler(Looper.getMainLooper()).post { syncTakeoverUi() }
            }
        }
        if (restorePaused()) {
            ctrl.setPaused(true)
        }
        syncTakeoverUi()
        // Page with the agent's visible cursor floating over it. The
        // overlay consumes no touches, so the user can tap the page
        // (and take over) straight through it.
        val overlay = CursorOverlayView(context)
        cursorOverlay = overlay
        ctrl.cursor = overlay
        val container = FrameLayout(context).apply {
            pageContainer = this
            addView(
                page,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                overlay,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        root.addView(
            container,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        refreshNavButtons()

        // Restore saved sign-ins into the runtime jar before the first
        // page. Navigation and harvest stay gated (controller
        // sessionReady + restoreState) until restore completes for this
        // generation; a failed restore (jar clear unconfirmed) must
        // never navigate with the previous account's cookies in the jar.
        ctrl.setSessionReady(false)
        val startUrl = arguments?.getString(ARG_START_URL)
        val generation = sessionGeneration
        viewLifecycleOwner.lifecycleScope.launch {
            val restored = withContext(Dispatchers.IO) {
                runCatching { vault?.restore(generation) }.getOrNull()
            }
            if (generation != sessionGeneration) return@launch
            if (restored == null || restored < 0) {
                setRestoreState(RestoreState.FAILED)
                toast(
                    "Saved sign-ins could not be restored safely, so the " +
                        "browser is paused. Tap Go to retry."
                )
                return@launch
            }
            setRestoreState(RestoreState.READY)
            if (startUrl != null) {
                ctrl.navigateUser(startUrl)
            }
        }

        return root
    }

    /**
     * "May the agent use this site?" — one modal at a time, on the
     * activity window (visible even from the chat tab). Cancel /
     * detached UI answers DENY. "Take over myself" pauses the agent
     * (the controller applies it) so sign-in/CAPTCHA/payment stay in
     * the user's hands.
     */
    private suspend fun showSiteApprovalDialog(
        request: BrowserController.SiteApprovalRequest,
    ): BrowserController.SiteApproval = dialogMutex.withLock {
        withContext(Dispatchers.Main) {
            val activity = activity
                ?: return@withContext BrowserController.SiteApproval.DENY
            if (!isAdded || activity.isFinishing || activity.isDestroyed) {
                return@withContext BrowserController.SiteApproval.DENY
            }
            suspendCancellableCoroutine { cont ->
                val choices = arrayOf(
                    "Allow once",
                    "Always allow this site",
                    "Take over myself (pause the agent)",
                    "Deny",
                )
                val dialog = AlertDialog.Builder(activity)
                    .setTitle("Allow the agent on this site?")
                    .setMessage(
                        "The agent wants to ${request.action} ${request.origin}.\n\n" +
                            "“Always allow” covers only this exact site and " +
                            "can be revoked any time with the Sites button. " +
                            "Submits, payments, sign-ins, uploads and " +
                            "downloads still ask you separately."
                    )
                    .setItems(choices) { _, which ->
                        if (cont.isActive) {
                            cont.resume(
                                when (which) {
                                    0 -> BrowserController.SiteApproval.ALLOW_ONCE
                                    1 -> BrowserController.SiteApproval.ALWAYS_ALLOW
                                    2 -> BrowserController.SiteApproval.TAKE_OVER
                                    else -> BrowserController.SiteApproval.DENY
                                }
                            )
                        }
                    }
                    .setOnCancelListener {
                        if (cont.isActive) {
                            cont.resume(BrowserController.SiteApproval.DENY)
                        }
                    }
                    .create()
                activeDialog = dialog
                cont.invokeOnCancellation {
                    if (activeDialog === dialog) activeDialog = null
                    runCatching { dialog.dismiss() }
                }
                dialog.setOnDismissListener {
                    if (activeDialog === dialog) activeDialog = null
                }
                runCatching { dialog.show() }.onFailure {
                    if (cont.isActive) {
                        cont.resume(BrowserController.SiteApproval.DENY)
                    }
                }
            }
        }
    }

    /**
     * Always-allowed sites list: allow/revoke the current site, tap a
     * listed site to revoke it, or clear the whole list. Revoking
     * also drops any "allow once" for that site in this tab.
     */
    private fun showAllowedSitesMenu() {
        val activity = activity ?: return
        if (!isAdded || activity.isFinishing || activity.isDestroyed) return
        if (activeDialog != null) return // one modal at a time
        val store = allowedSites ?: return
        val allowed = store.list()
        val currentOrigin = AllowedSites.normaliseOrigin(controller?.currentUrl)
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        if (currentOrigin != null) {
            if (currentOrigin in allowed) {
                items += "Revoke current site: $currentOrigin"
                actions += {
                    store.revoke(currentOrigin)
                    controller?.revokeSiteApproval(currentOrigin)
                    toast("Revoked $currentOrigin. The agent will ask again.")
                }
            } else {
                items += "Always allow current site: $currentOrigin"
                actions += {
                    if (store.allow(currentOrigin)) {
                        toast("Always allowed: $currentOrigin")
                    } else {
                        toast("This site cannot be always-allowed.")
                    }
                }
            }
        }
        for (origin in allowed) {
            if (origin == currentOrigin) continue
            items += "Revoke: $origin"
            actions += {
                viewLifecycleOwner.lifecycleScope.launch {
                    val approved = showConfirmDialog(
                        title = "Revoke this site?",
                        message = "The agent will have to ask again before " +
                            "using $origin.",
                        confirmLabel = "Revoke",
                    )
                    if (approved) {
                        store.revoke(origin)
                        controller?.revokeSiteApproval(origin)
                        toast("Revoked $origin.")
                    }
                }
            }
        }
        if (allowed.isNotEmpty()) {
            items += "Clear all always-allowed sites (${allowed.size})"
            actions += {
                viewLifecycleOwner.lifecycleScope.launch {
                    val approved = showConfirmDialog(
                        title = "Clear all sites?",
                        message = "The agent will ask again for every site, " +
                            "including the ${allowed.size} always-allowed one(s).",
                        confirmLabel = "Clear all",
                    )
                    if (approved) {
                        val cleared = store.clear()
                        allowed.forEach { controller?.revokeSiteApproval(it) }
                        toast(
                            if (cleared) {
                                "Always-allowed sites cleared."
                            } else {
                                "Could not clear the list."
                            }
                        )
                    }
                }
            }
        }
        val title = if (allowed.isEmpty()) {
            "Always-allowed sites: none yet"
        } else {
            "Always-allowed sites (${allowed.size})"
        }
        val shownItems = items.ifEmpty {
            listOf("No site is always-allowed. The agent asks first, " +
                "or open a site and allow it here.")
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setItems(shownItems.toTypedArray()) { _, which ->
                actions.getOrNull(which)?.invoke()
            }
            .setNegativeButton("Close", null)
            .create()
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        dialog.show()
    }

    private fun showCookiesMenu() {
        val activity = activity ?: return
        if (!isAdded || activity.isFinishing || activity.isDestroyed) return
        if (activeDialog != null) return // one modal at a time
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Saved sign-ins")
            .setItems(
                arrayOf("Import cookies.txt", "Clear saved sign-ins"),
            ) { _, which ->
                when (which) {
                    0 -> importCookiesLauncher.launch(arrayOf("text/plain", "*/*"))
                    1 -> viewLifecycleOwner.lifecycleScope.launch {
                        val approved = showConfirmDialog(
                            title = "Clear saved sign-ins?",
                            message = "This deletes every saved cookie and signs " +
                                "the browser out of all sites. You will need to " +
                                "sign in again (or re-import cookies.txt).",
                            confirmLabel = "Clear",
                        )
                        if (approved) clearSavedSignIns()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        dialog.show()
    }

    private fun goToAddress() {
        val input = addressBar?.text?.toString().orEmpty()
        val ctrl = controller ?: return
        addressBar?.clearFocus()
        viewLifecycleOwner.lifecycleScope.launch {
            if (restoreState == RestoreState.FAILED) {
                // Retry restore first; never navigate on a failed clear.
                val generation = sessionGeneration
                val restored = withContext(Dispatchers.IO) {
                    runCatching { vault?.restore(generation) }.getOrNull()
                }
                if (restored == null || restored < 0) {
                    toast("Saved sign-ins still cannot be restored safely.")
                    return@launch
                }
                setRestoreState(RestoreState.READY)
            }
            ctrl.navigateUser(input).onFailure { e -> toast(e.message ?: "Could not open that address.") }
        }
    }

    private fun toggleTakeover() {
        val ctrl = controller ?: return
        ctrl.setPaused(!ctrl.paused) // persistence via onPausedChanged
        syncTakeoverUi()
    }

    private fun syncTakeoverUi() {
        val paused = controller?.paused == true
        takeoverButton?.text = if (paused) "Give back" else "Take over"
        takeoverNote?.text = if (paused) NOTE_USER_DRIVING else NOTE_AGENT_DRIVING
    }

    private fun takeoverPrefs() =
        requireContext().getSharedPreferences(PREFS_TAKEOVER, Context.MODE_PRIVATE)

    private fun restorePaused(): Boolean =
        runCatching { takeoverPrefs().getBoolean(KEY_PAUSED_PREFIX + uid, false) }
            .getOrDefault(false)

    private fun persistPaused(paused: Boolean) {
        // commit(), not apply(): the whole point is surviving an
        // immediate process kill right after tapping "Take over".
        runCatching {
            takeoverPrefs().edit().putBoolean(KEY_PAUSED_PREFIX + uid, paused).commit()
        }
    }

    /**
     * One modal question at a time on the activity window (visible even
     * if the user is looking at the chat tab while the agent works).
     * Detached/destroyed UI answers "no" — fail closed.
     */
    private suspend fun showConfirmDialog(
        title: String,
        message: String,
        confirmLabel: String,
    ): Boolean = dialogMutex.withLock {
        showConfirmDialogLocked(title, message, confirmLabel)
    }

    private suspend fun showConfirmDialogLocked(
        title: String,
        message: String,
        confirmLabel: String,
    ): Boolean = withContext(Dispatchers.Main) {
        val activity = activity ?: return@withContext false
        if (!isAdded || activity.isFinishing || activity.isDestroyed) {
            return@withContext false
        }
        suspendCancellableCoroutine { cont ->
            val dialog = AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(confirmLabel) { _, _ ->
                    if (cont.isActive) cont.resume(true)
                }
                .setNegativeButton("Cancel") { _, _ ->
                    if (cont.isActive) cont.resume(false)
                }
                .setOnCancelListener {
                    if (cont.isActive) cont.resume(false)
                }
                .create()
            activeDialog = dialog
            cont.invokeOnCancellation {
                if (activeDialog === dialog) activeDialog = null
                runCatching { dialog.dismiss() }
            }
            dialog.setOnDismissListener {
                if (activeDialog === dialog) activeDialog = null
            }
            runCatching { dialog.show() }.onFailure {
                if (cont.isActive) cont.resume(false)
            }
        }
    }

    private suspend fun showJsDialog(
        request: BrowserController.JsDialogRequest,
    ): BrowserController.JsDialogResult = dialogMutex.withLock {
        showJsDialogLocked(request)
    }

    private suspend fun showJsDialogLocked(
        request: BrowserController.JsDialogRequest,
    ): BrowserController.JsDialogResult = withContext(Dispatchers.Main) {
        val activity = activity
            ?: return@withContext BrowserController.JsDialogResult(confirmed = false)
        if (!isAdded || activity.isFinishing || activity.isDestroyed) {
            return@withContext BrowserController.JsDialogResult(confirmed = false)
        }
        // Full origin in the title: the user must see which site is
        // asking, especially for prompt() where the typed value goes
        // straight to the page.
        val origin = request.url?.let {
            runCatching {
                val uri = Uri.parse(it)
                val scheme = uri.scheme?.lowercase()
                val host = uri.host
                if (scheme != null && host != null) {
                    val shownHost = if (':' in host) "[$host]" else host
                    val defaultPort = if (scheme == "https") 443 else 80
                    if (uri.port >= 0 && uri.port != defaultPort) {
                        "$scheme://$shownHost:${uri.port}"
                    } else {
                        "$scheme://$shownHost"
                    }
                } else {
                    null
                }
            }.getOrNull()
        }
        val title = when (request.kind) {
            BrowserController.JsDialogKind.ALERT -> origin ?: "Page message"
            BrowserController.JsDialogKind.CONFIRM -> origin ?: "Page asks"
            BrowserController.JsDialogKind.PROMPT -> origin ?: "Page asks for input"
            BrowserController.JsDialogKind.BEFORE_UNLOAD ->
                if (origin != null) "Leave $origin?" else "Leave this page?"
        }
        val body = buildString {
            append(request.message.ifBlank { "(no message)" })
            if (request.kind == BrowserController.JsDialogKind.PROMPT) {
                append(
                    "\n\nWhat you type here goes to ${origin ?: "this site"}. " +
                        "Never enter a password, OTP or card number here."
                )
            }
        }
        suspendCancellableCoroutine { cont ->
            val builder = AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(body)
            var input: EditText? = null
            if (request.kind == BrowserController.JsDialogKind.PROMPT) {
                input = EditText(activity).apply {
                    setText(request.defaultValue ?: "")
                    setSelection(text?.length ?: 0)
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                builder.setView(input)
            }
            val positive = when (request.kind) {
                BrowserController.JsDialogKind.ALERT -> "OK"
                BrowserController.JsDialogKind.BEFORE_UNLOAD -> "Leave"
                else -> "OK"
            }
            builder.setPositiveButton(positive) { _, _ ->
                if (cont.isActive) {
                    cont.resume(
                        BrowserController.JsDialogResult(
                            confirmed = true,
                            promptValue = input?.text?.toString(),
                        )
                    )
                }
            }
            if (request.kind != BrowserController.JsDialogKind.ALERT) {
                builder.setNegativeButton("Cancel") { _, _ ->
                    if (cont.isActive) {
                        cont.resume(BrowserController.JsDialogResult(confirmed = false))
                    }
                }
            }
            builder.setOnCancelListener {
                if (cont.isActive) {
                    cont.resume(
                        BrowserController.JsDialogResult(
                            confirmed = request.kind == BrowserController.JsDialogKind.ALERT,
                        )
                    )
                }
            }
            val dialog = builder.create()
            activeDialog = dialog
            cont.invokeOnCancellation {
                if (activeDialog === dialog) activeDialog = null
                runCatching { dialog.dismiss() }
            }
            dialog.setOnDismissListener {
                if (activeDialog === dialog) activeDialog = null
            }
            runCatching { dialog.show() }.onFailure {
                if (cont.isActive) {
                    cont.resume(BrowserController.JsDialogResult(confirmed = false))
                }
            }
        }
    }

    /** Real document picker for <input type=file>; cancel answers null. */
    private suspend fun pickFiles(
        request: BrowserController.FileChooserRequest,
    ): Array<Uri>? = withContext(Dispatchers.Main) {
        if (!isAdded) return@withContext null
        // Sanitise accept types to plain MIME patterns. Extension types
        // (.pdf) map to their MIME type instead of widening to */*;
        // junk is dropped, and only an empty result falls back to */*.
        val mimeTypes = request.acceptTypes
            .map { it.trim().lowercase() }
            .mapNotNull { type ->
                when {
                    Regex("^[a-z0-9.+-]+/([a-z0-9.+-]+|\\*)$").matches(type) -> type
                    type.startsWith(".") && type.length > 1 ->
                        MimeTypeMap.getSingleton()
                            .getMimeTypeFromExtension(type.substring(1))
                    else -> null
                }
            }
            .distinct()
            .ifEmpty { listOf("*/*") }
            .toTypedArray()
        suspendCancellableCoroutine { cont ->
            // A second chooser supersedes the first (answered cancelled).
            pendingFilePick?.invoke(null)
            val mine: (Array<Uri>?) -> Unit = { uris ->
                if (cont.isActive) cont.resume(uris)
            }
            pendingFilePick = mine
            cont.invokeOnCancellation {
                if (pendingFilePick === mine) pendingFilePick = null
            }
            runCatching {
                // Honour allowMultiple: single-document picker when the
                // page asked for one file.
                if (request.allowMultiple) {
                    filePickerLauncher.launch(mimeTypes)
                } else {
                    singleFilePickerLauncher.launch(mimeTypes)
                }
            }.onFailure {
                if (pendingFilePick === mine) pendingFilePick = null
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private fun refreshNavButtons() {
        backButton?.isEnabled = controller?.canGoBack == true
        forwardButton?.isEnabled = controller?.canGoForward == true
    }

    /** Keep sign-ins done directly in the WebView across restarts. */
    private fun harvestCurrentPage(url: String?) {
        val currentVault = vault ?: return
        if (restoreState != RestoreState.READY || harvestSuppressed) return
        if (url.isNullOrBlank() || url == "about:blank") return
        val generation = sessionGeneration
        // Capture synchronously while this generation owns the jar; the
        // merge runs on the process scope and is dropped if the account
        // switched or the vault changed in between.
        val capture = currentVault.captureHarvest(listOf(url), generation) ?: return
        PROCESS_SCOPE.launch(Dispatchers.IO) {
            runCatching { currentVault.harvestCapture(capture) }
        }
    }

    /** Host activity can delegate its back press here; true = handled. */
    fun handleBackPressed(): Boolean {
        val ctrl = controller ?: return false
        if (!ctrl.canGoBack) return false
        ctrl.backUser()
        refreshNavButtons()
        return true
    }

    override fun onPause() {
        super.onPause()
        harvestCurrentPage(controller?.currentUrl)
        controller?.onHidden()
    }

    override fun onResume() {
        super.onResume()
        controller?.onShown()
    }

    override fun onDestroyView() {
        // Pending dialogs/pickers answer "no"/null via cancellation in
        // the controller scope; dismiss so no window leaks.
        runCatching { activeDialog?.dismiss() }
        activeDialog = null
        pendingFilePick?.invoke(null)
        pendingFilePick = null
        if (!switchPrepared) {
            // Capture this account's jar synchronously, then clear the
            // jar immediately if this generation still owns it, so the
            // next tab/preview cannot use these session cookies. The
            // vault merge runs on the process scope (fragment scope
            // would be cancelled) and is dropped if superseded/cleared.
            val currentVault = vault
            val generation = sessionGeneration
            val capture = if (currentVault != null &&
                restoreState == RestoreState.READY && !harvestSuppressed
            ) {
                controller?.currentUrl
                    ?.takeIf { it.isNotBlank() && it != "about:blank" }
                    ?.let { url -> currentVault.captureHarvest(listOf(url), generation) }
            } else {
                null
            }
            if (currentVault != null && generation >= 0 &&
                currentVault.isCurrentSession(generation)
            ) {
                // Serialised with any in-flight restore on the vault
                // lock (an unserialised removeAllCookies could confirm
                // before a restore inject lands after it); the next
                // restore also clears first and fails closed.
                PROCESS_SCOPE.launch(Dispatchers.IO) {
                    runCatching {
                        currentVault.clearRuntimeJarIfCurrent(generation)
                    }
                }
            }
            if (capture != null && currentVault != null) {
                PROCESS_SCOPE.launch(Dispatchers.IO) {
                    runCatching { currentVault.harvestCapture(capture) }
                }
            }
        }
        setRestoreState(RestoreState.CLOSED)
        // The agent must not keep driving a destroyed WebView through the
        // registry after this view is gone (identity-checked in Wiring,
        // so a newer tab's controller is never unregistered by mistake).
        controller?.let { Wiring.unregisterBrowser(it) }
        // Detach before destroy: WebView.destroy() on an attached view
        // leaves the parent holding a dead child.
        webView?.let { page -> (page.parent as? ViewGroup)?.removeView(page) }
        controller?.destroy()
        controller = null
        webView = null
        cursorOverlay?.hide()
        cursorOverlay = null
        pageContainer = null
        allowedSites = null
        rootLayout = null
        addressBar = null
        backButton = null
        forwardButton = null
        takeoverButton = null
        takeoverNote = null
        progressBar = null
        // vault/sessionGeneration intentionally kept: the host may still
        // call prepareForAccountSwitch() after view destruction.
        super.onDestroyView()
    }

    private fun toast(message: String) {
        // Toast needs a Looper thread (audit H1): post when called
        // from an IO completion instead of throwing there.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { toast(message) }
            return
        }
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        /** Survives fragment/activity death for switch sequencing. */
        private val PROCESS_SCOPE =
            CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * Clear persistent WebView storage without a live tab (sign-out
         * when the browser fragment was never hosted). Profile-global:
         * also wipes preview-tab storage. Main thread.
         */
        fun clearProfileStorage(context: Context) {
            runCatching {
                val temp = WebView(context)
                temp.clearCache(true)
                temp.clearHistory()
                temp.clearFormData()
                temp.destroy()
            }
            runCatching {
                android.webkit.WebStorage.getInstance().deleteAllData()
            }
        }

        /**
         * Full no-fragment account-switch clear for the host: persistent
         * storage + runtime jar (confirmed) + jar-session invalidation.
         * Call (and await) on sign-out/rehost when there is no hosted
         * [BrowserFragment] to prepare; with a fragment, call its
         * [prepareForAccountSwitch] instead.
         */
        suspend fun clearProfileStorageAndJar(context: Context): Boolean {
            withContext(Dispatchers.Main) { clearProfileStorage(context) }
            // Invalidate + clear as one step serialised with any
            // in-flight restore, so its inject cannot land after the
            // confirmed clear (audit H2).
            return withContext(Dispatchers.IO) {
                runCatching { CookieVault.clearJarAndInvalidateBlocking() }
                    .getOrDefault(false)
            }
        }

        /**
         * Pure: page to reload after a cancelled switch, or null.
         * Never reload while a clear is in flight (it would re-open
         * the signed-in page the user asked to delete) or with no
         * live view.
         */
        internal fun resumeReloadUrl(
            savedUrl: String?,
            clearInProgress: Boolean,
            viewPresent: Boolean,
        ): String? {
            if (clearInProgress || !viewPresent) return null
            val url = savedUrl?.takeIf {
                it.isNotBlank() && it != "about:blank"
            } ?: return null
            val scheme = url.substringBefore("://", "").lowercase()
            return if (scheme == "http" || scheme == "https") url else null
        }

        const val ARG_UID = "uid"
        const val ARG_START_URL = "startUrl"

        private const val PREFS_TAKEOVER = "browser_takeover"
        private const val KEY_PAUSED_PREFIX = "paused_"

        private const val NOTE_AGENT_DRIVING =
            "Agent can drive this page. Tap “Take over” to drive it yourself " +
                "(for sign-in, CAPTCHA or payment)."
        private const val NOTE_USER_DRIVING =
            "You are driving. The agent is paused and will not click or type " +
                "until you tap “Give back”."

        fun newInstance(uid: String, startUrl: String? = null): BrowserFragment =
            BrowserFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_UID, uid)
                    if (startUrl != null) putString(ARG_START_URL, startUrl)
                }
            }
    }
}
