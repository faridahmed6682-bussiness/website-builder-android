package com.farid.websitebuilder.browser

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.MimeTypeMap
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.farid.websitebuilder.core.Wiring
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Browser tab UI: address bar, back/forward/reload, the real [WebView] (the
 * user touches the page directly — no screencast translation layer), a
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
    private var rootLayout: LinearLayout? = null
    private var uid: String = "local"
    private var activeDialog: AlertDialog? = null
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
                val approved = showConfirmDialog(
                    title = "Import cookies?",
                    message = "Import ${preview.imported} cookie(s) for: $domainNote." +
                        overwriteNote +
                        " Only import a cookies file you exported yourself — " +
                        "someone else's file can sign you in as them.",
                    confirmLabel = "Import",
                )
                if (!approved) {
                    toast("Cookie import cancelled.")
                    return@launch
                }
                val result = withContext(Dispatchers.IO) {
                    runCatching { currentVault.importCookiesTxt(text) }
                }
                result.onSuccess { imported ->
                    // Counts + domains only; cookie values are never shown.
                    toast(
                        "Imported ${imported.imported} cookies" +
                            if (imported.domains.isEmpty()) {
                                "."
                            } else {
                                " for: ${cappedDomainList(imported.domains)}"
                            }
                    )
                    controller?.reloadUser()
                }.onFailure { e ->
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
     * Sign the WebView out of everything (runtime jar + persistent
     * storage) without touching the saved vault. The host activity must
     * call this on app sign-out / account switch, before creating a
     * fragment for another uid; [CookieVault.restore] also clears the
     * jar before injecting, as a second line of defence.
     */
    fun clearRuntimeSession(onDone: (() -> Unit)? = null) {
        // WebView storage clearing must run on the main thread.
        controller?.let { ctrl -> ctrl.webView.post { ctrl.clearBrowsingData() } }
        val currentVault = vault
        if (currentVault == null) {
            onDone?.invoke()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { currentVault.clearRuntimeJarBlocking() }
            withContext(Dispatchers.Main) { onDone?.invoke() }
        }
    }

    /**
     * Delete saved sign-ins entirely: vault file, Keystore key, runtime
     * jar, and persistent WebView storage.
     */
    fun clearSavedSignIns(onDone: (() -> Unit)? = null) {
        controller?.let { ctrl -> ctrl.webView.post { ctrl.clearBrowsingData() } }
        val currentVault = vault
        if (currentVault == null) {
            onDone?.invoke()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { currentVault.clear() }
            withContext(Dispatchers.Main) {
                toast("Saved sign-ins cleared.")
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
        takeoverRow.addView(
            takeoverNote,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        takeoverRow.addView(takeoverButton)
        takeoverRow.addView(cookiesButton)
        root.addView(takeoverRow)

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
                rootLayout?.addView(
                    newView,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        0,
                        1f,
                    ),
                )
            }
            refreshNavButtons()
        }
        // Persist takeover so a process death / tab recreation cannot
        // silently hand the page back to the agent mid sign-in/payment.
        ctrl.onPausedChanged = { paused -> persistPaused(paused) }
        if (restorePaused()) {
            ctrl.setPaused(true)
        }
        syncTakeoverUi()
        root.addView(
            page,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        refreshNavButtons()

        // Restore saved sign-ins into the runtime jar before the first page.
        val startUrl = arguments?.getString(ARG_START_URL)
        viewLifecycleOwner.lifecycleScope.launch {
            val restored = withContext(Dispatchers.IO) {
                runCatching { vault?.restore() }.getOrNull()
            }
            if (restored == -1) {
                toast(
                    "Saved sign-ins could not be restored safely; " +
                        "you may need to sign in again."
                )
            }
            if (startUrl != null) {
                ctrl.navigateUser(startUrl)
            }
        }

        return root
    }

    private fun showCookiesMenu() {
        val activity = activity ?: return
        if (!isAdded || activity.isFinishing || activity.isDestroyed) return
        AlertDialog.Builder(activity)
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
            .show()
    }

    private fun goToAddress() {
        val input = addressBar?.text?.toString().orEmpty()
        val ctrl = controller ?: return
        addressBar?.clearFocus()
        viewLifecycleOwner.lifecycleScope.launch {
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
                if (scheme != null && host != null) "$scheme://$host" else null
            }.getOrNull()
        }
        val title = when (request.kind) {
            BrowserController.JsDialogKind.ALERT -> origin ?: "Page message"
            BrowserController.JsDialogKind.CONFIRM -> origin ?: "Page asks"
            BrowserController.JsDialogKind.PROMPT -> origin ?: "Page asks for input"
            BrowserController.JsDialogKind.BEFORE_UNLOAD -> "Leave this page?"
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
                    Regex("^[a-z0-9.+-]+/[a-z0-9.+-]+$").matches(type) -> type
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
    private fun harvestCurrentPage(url: String?, clearJarAfter: Boolean = false) {
        val currentVault = vault ?: return
        if (url.isNullOrBlank() || url == "about:blank") {
            if (clearJarAfter) {
                lifecycleScope.launch(Dispatchers.IO) {
                    runCatching { currentVault.clearRuntimeJarBlocking() }
                }
            }
            return
        }
        // Fragment scope, not viewLifecycleOwner: onDestroyView calls this,
        // and the view scope is cancelled immediately after, which would
        // kill the IO harvest before it writes the vault.
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { currentVault.harvest(listOf(url)) }
            // On view destroy the live jar must not outlive this account's
            // tab: harvest into the vault, then clear the jar so the next
            // account (or a preview) cannot use these session cookies.
            // Restore re-injects from the vault on the next tab creation.
            if (clearJarAfter) {
                runCatching { currentVault.clearRuntimeJarBlocking() }
            }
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
        harvestCurrentPage(controller?.currentUrl, clearJarAfter = true)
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
        rootLayout = null
        addressBar = null
        backButton = null
        forwardButton = null
        takeoverButton = null
        takeoverNote = null
        progressBar = null
        vault = null
        super.onDestroyView()
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
    }

    companion object {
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
