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
    private var uid: String = "local"
    private var activeDialog: AlertDialog? = null
    private var pendingFilePick: ((Array<Uri>?) -> Unit)? = null

    private val filePickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            val pending = pendingFilePick
            pendingFilePick = null
            pending?.invoke(uris.takeIf { it.isNotEmpty() }?.toTypedArray())
        }

    private val importCookiesLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null || view == null) return@registerForActivityResult
            val currentVault = vault ?: return@registerForActivityResult
            val resolver = requireContext().contentResolver
            viewLifecycleOwner.lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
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
                        currentVault.importCookiesTxt(String(bytes, Charsets.UTF_8))
                    }
                }
                result.onSuccess { imported ->
                    // Counts + domains only; cookie values are never shown.
                    toast(
                        "Imported ${imported.imported} cookies" +
                            if (imported.domains.isEmpty()) "."
                            else " for: ${imported.domains.joinToString(", ")}"
                    )
                    controller?.reloadUser()
                }.onFailure { e ->
                    toast("Cookie import failed: ${e.message ?: "unknown error"}")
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
            hint = "Address or search"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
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
            contentDescription = "Import cookies.txt"
            setOnClickListener {
                importCookiesLauncher.launch(arrayOf("text/plain", "*/*"))
            }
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
            webView = newView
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
            withContext(Dispatchers.IO) { runCatching { vault?.restore() } }
            if (startUrl != null) {
                ctrl.navigateUser(startUrl)
            }
        }

        return root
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
        val host = request.url?.let { runCatching { Uri.parse(it).host }.getOrNull() }
        val title = when (request.kind) {
            BrowserController.JsDialogKind.ALERT -> host ?: "Page message"
            BrowserController.JsDialogKind.CONFIRM -> host ?: "Page asks"
            BrowserController.JsDialogKind.PROMPT -> host ?: "Page asks for input"
            BrowserController.JsDialogKind.BEFORE_UNLOAD -> "Leave this page?"
        }
        suspendCancellableCoroutine { cont ->
            val builder = AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(request.message.ifBlank { "(no message)" })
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
        // Sanitise accept types to plain MIME patterns; extensions and
        // junk fall back to */* rather than crashing the picker intent.
        val mimeTypes = request.acceptTypes
            .map { it.trim().lowercase() }
            .filter { Regex("^[a-z0-9.+-]+/[a-z0-9.+-]+$").matches(it) }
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
            runCatching { filePickerLauncher.launch(mimeTypes) }.onFailure {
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
        if (url.isNullOrBlank() || url == "about:blank") return
        // Fragment scope, not viewLifecycleOwner: onDestroyView calls this,
        // and the view scope is cancelled immediately after, which would
        // kill the IO harvest before it writes the vault.
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { currentVault.harvest(listOf(url)) }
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
        harvestCurrentPage(controller?.currentUrl)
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
