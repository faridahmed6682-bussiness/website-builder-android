package com.farid.websitebuilder.keys

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.farid.websitebuilder.auth.AuthManager
import com.farid.websitebuilder.core.App
import com.farid.websitebuilder.auth.AuthState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.farid.websitebuilder.net.Http
import okhttp3.Request

/**
 * Keys screen (slice S3): Bengali fragment/dialog UI, built in code so
 * this slice needs no layout resources.
 *
 * Add (bulk paste, provider auto-detected by prefix), list masked,
 * delete with confirmation, re-enable, and test a key against the
 * provider's models endpoint. The full key is never displayed, never
 * logged, and the paste box is cleared as soon as keys are added.
 * Error text shown to the user is generated here from the HTTP status
 * only — provider response bodies are never read or shown, so a body
 * echoing the key can never leak onto the screen.
 */
object KeysUi {
    fun newFragment(): Fragment = KeysFragment()

    fun showDialog(fragmentManager: FragmentManager) {
        KeysDialogFragment().show(fragmentManager, "wba_keys")
    }

    /**
     * Explicit show/hide from the tab host (audit M5): visibility
     * toggles do not reliably fire layout callbacks, so the host
     * should call this on tab switch. WIRING (ui/MainActivity tab
     * host): call on selecting/leaving the Keys tab.
     */
    fun setKeysPanelVisible(fragment: Fragment, visible: Boolean) {
        (fragment as? KeysFragment)?.setPanelVisible(visible)
    }
}

/**
 * Reference-counted FLAG_SECURE owners per window (audit M5):
 * clearing is no longer unconditional — one surface leaving must
 * not remove protection another surface still needs.
 */
internal class SecureFlagOwners {
    private val owners = mutableSetOf<Any>()

    /** True when this acquire should SET the flag. */
    fun acquire(owner: Any): Boolean {
        val wasEmpty = owners.isEmpty()
        owners += owner
        return wasEmpty
    }

    /** True when this release should CLEAR the flag. */
    fun release(owner: Any): Boolean {
        owners -= owner
        return owners.isEmpty()
    }

    val isHeld: Boolean get() = owners.isNotEmpty()
}

private object SecureWindows {
    private val byWindow =
        java.util.WeakHashMap<android.view.Window, SecureFlagOwners>()

    @Synchronized
    fun acquire(window: android.view.Window, owner: Any) {
        val owners = byWindow.getOrPut(window) { SecureFlagOwners() }
        if (owners.acquire(owner)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    @Synchronized
    fun release(window: android.view.Window?, owner: Any) {
        if (window == null) return
        val owners = byWindow[window] ?: return
        if (owners.release(owner)) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            byWindow.remove(window)
        }
    }
}

class KeysFragment : Fragment() {
    private var panelRoot: View? = null
    private var resumed = false
    private var hostVisible: Boolean? = null
    private var globalLayoutListener:
        android.view.ViewTreeObserver.OnGlobalLayoutListener? = null

    // Pass-5 L7: the window we actually hold FLAG_SECURE on (after
    // rotation activity.window is a different window) and the last
    // applied shown-state, so layout passes that change nothing do
    // no synchronized-map / isShown work.
    private var heldWindow: android.view.Window? = null
    private var secureShown: Boolean? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val root = KeysPanel(requireContext(), lifecycleScope).root
        panelRoot = root
        // Tab hosts toggle container visibility (GONE/VISIBLE)
        // without pausing/hiding this fragment, so resume/pause
        // alone left FLAG_SECURE stuck app-wide (audit M5). Drive
        // the flag from whether the panel is actually shown.
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateSecureFlag()
        }
        // Tab hosts toggle ancestor visibility: global layout fires
        // for the whole tree even when this root's bounds do not
        // change (audit M5).
        val listener =
            android.view.ViewTreeObserver.OnGlobalLayoutListener {
                // Pass-5 L7: once the tab host drives visibility
                // explicitly (hostVisible != null), global layout
                // passes of the whole activity need no flag work —
                // select/leave/resume/attach cover every transition.
                if (hostVisible == null) updateSecureFlag()
            }
        globalLayoutListener = listener
        root.viewTreeObserver.addOnGlobalLayoutListener(listener)
        root.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) =
                    updateSecureFlag()
                override fun onViewDetachedFromWindow(v: View) =
                    updateSecureFlag()
            },
        )
        return root
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        updateSecureFlag()
    }

    override fun onPause() {
        resumed = false
        updateSecureFlag()
        super.onPause()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        updateSecureFlag()
    }

    override fun onDestroyView() {
        globalLayoutListener?.let { listener ->
            panelRoot?.viewTreeObserver
                ?.takeIf { it.isAlive }
                ?.removeOnGlobalLayoutListener(listener)
        }
        globalLayoutListener = null
        panelRoot = null
        // Release only OUR hold, on the window we acquired it on
        // (audit M5 refcount; pass-5 L7 rotation).
        SecureWindows.release(heldWindow, this)
        heldWindow = null
        secureShown = null
        super.onDestroyView()
    }

    /** Explicit tab-host show/hide (audit M5). */
    fun setPanelVisible(visible: Boolean) {
        hostVisible = visible
        updateSecureFlag()
    }

    private fun updateSecureFlag() {
        val window = activity?.window ?: return
        val shown = resumed && !isHidden &&
            (hostVisible ?: (panelRoot?.isShown == true))
        // Pass-5 L7: nothing changed — skip the refcount map work
        // on every layout pass.
        if (shown == secureShown && window === heldWindow) return
        if (window !== heldWindow) {
            SecureWindows.release(heldWindow, this)
            heldWindow = window
        }
        secureShown = shown
        if (shown) {
            // Keys on screen: no screenshots / recording (M6).
            SecureWindows.acquire(window, this)
        } else {
            SecureWindows.release(window, this)
        }
    }
}

class KeysDialogFragment : DialogFragment() {
    // Windows actually held (pass-5 L7): release exactly these,
    // not whatever activity.window happens to be at onStop.
    private val heldWindows = mutableListOf<android.view.Window>()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = KeysPanel(requireContext(), lifecycleScope).root

    override fun onStart() {
        super.onStart()
        // Secure BOTH windows (audit M5): the wrap-content dialog
        // left the activity behind it screenshot-able.
        dialog?.window?.let {
            SecureWindows.acquire(it, this)
            heldWindows += it
        }
        activity?.window?.let {
            SecureWindows.acquire(it, this)
            heldWindows += it
        }
        dialog?.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }

    override fun onStop() {
        heldWindows.forEach { SecureWindows.release(it, this) }
        heldWindows.clear()
        super.onStop()
    }
}

/**
 * Live key test against an authenticated provider endpoint (findings
 * R8): Gemini `GET /v1beta/models` with the `x-goog-api-key` header
 * (never `?key=` in the URL), Groq `GET …/models` with Bearer, and
 * OpenRouter `GET /api/v1/auth/key` with Bearer — OpenRouter's
 * `/models` list is public and returns 200 for any (or no) key, so
 * testing there would "prove" a dead key valid and revive it.
 * Custom keys have no known endpoint, so they cannot be tested here.
 * The key value is used only as a header and is never logged.
 */
internal data class KeyTestResult(
    val code: Int,
    val retryAfterSec: Long? = null,
    /** Scrubbed body snippet for 403/429 classification; never shown. */
    val errorText: String? = null,
)
internal object KeyTester {

    /**
     * Retry-After in delta-seconds OR HTTP-date form (audit L5).
     * Returns seconds from [nowMs], clamped at 0; null if absent or
     * unparseable.
     */
    fun parseRetryAfterSec(header: String?, nowMs: Long): Long? {
        val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        value.toLongOrNull()?.let { return it.coerceAtLeast(0L) }
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            "EEEE, dd-MMM-yy HH:mm:ss 'GMT'",
            "EEE MMM d HH:mm:ss yyyy",
        )
        for (pattern in formats) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("GMT")
                    isLenient = false
                }.parse(value)?.time
            }.getOrNull()
            if (parsed != null) {
                return ((parsed - nowMs) / 1000L).coerceAtLeast(0L)
            }
        }
        return null
    }

    /** Gemini 400 that really means the key is invalid (audit L5). */
    fun isGeminiKeyInvalid(errorText: String?): Boolean {
        val text = errorText?.lowercase() ?: return false
        return "api_key_invalid" in text ||
            "api key not valid" in text ||
            "api key is invalid" in text ||
            "invalid api key" in text
    }

    // Shared guarded client: no cleartext, no HTTPS->HTTP downgrade,
    // credential headers stripped on cross-host redirects (audit A5).
    private val client get() = Http.standard

    /** True when this provider has a testable models endpoint. */
    fun canTest(provider: KeyProvider): Boolean = provider != KeyProvider.CUSTOM

    suspend fun test(provider: KeyProvider, value: String): KeyTestResult =
        withContext(Dispatchers.IO) {
            val request = when (provider) {
                KeyProvider.GEMINI -> Request.Builder()
                    .url(
                        "https://generativelanguage.googleapis.com" +
                            "/v1beta/models?pageSize=1"
                    )
                    .header("x-goog-api-key", value)
                    .build()
                KeyProvider.GROQ -> Request.Builder()
                    .url("https://api.groq.com/openai/v1/models")
                    .header("Authorization", "Bearer $value")
                    .build()
                KeyProvider.OPENROUTER -> Request.Builder()
                    .url("https://openrouter.ai/api/v1/auth/key")
                    .header("Authorization", "Bearer $value")
                    .header("X-Title", "Website Builder")
                    .build()
                KeyProvider.CUSTOM -> return@withContext KeyTestResult(-1)
            }
            try {
                client.newCall(request).execute().use { response ->
                    KeyTestResult(
                        code = response.code,
                        // Kept so a 429 test parks for the provider's
                        // own Retry-After (and daily-vs-minute
                        // classification) instead of a blind 65 s.
                        retryAfterSec = parseRetryAfterSec(
                            response.header("Retry-After"),
                            System.currentTimeMillis(),
                        ),
                        // Classification only (leaked-403 / daily-429):
                        // scrubbed of the key value, capped, never
                        // displayed or logged.
                        errorText = if (response.code == 400 ||
                            response.code == 403 || response.code == 429
                        ) {
                            runCatching {
                                response.peekBody(4096).string()
                            }.getOrNull()
                                ?.replace(value, "***")
                                ?.take(512)
                        } else {
                            null
                        },
                    )
                }
            } catch (e: IOException) {
                KeyTestResult(0)
            }
        }
}

private class KeysPanel(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext: Context = context.applicationContext

    // Built on IO in init (audit M6): ESP creation + pool prune hit
    // the keystore/decrypt and must not run on the main thread in
    // onCreateView. Add stays disabled until ready.
    private lateinit var store: KeyStore
    private lateinit var pool: KeyPool
    @Volatile
    private var ready = false

    private val statusText: TextView
    private val listContainer: LinearLayout
    private val bulkInput: EditText
    private val groupInput: EditText
    private val providerSpinner: Spinner
    private lateinit var addButton: Button
    private lateinit var purgeButton: Button
    private var resetWarningShown = false

    /** Shared across panels (tab + dialog): no double probes (L10). */
    private val testingIds: MutableSet<String> get() = sharedTestingIds
    private var refreshGeneration = 0

    val root: View

    init {
        val pad = dp(16)
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        column.addView(text(context, "API কী", 20f, bold = true))
        column.addView(
            text(
                context,
                "কীগুলো শুধু এই ফোনেই এনক্রিপ্ট করে রাখা হয়। " +
                    "পুরো কী কখনো দেখানো হয় না — শুধু provider-এর prefix দেখা যায়।",
                14f,
            )
        )

        bulkInput = EditText(context).apply {
            hint = "কী পেস্ট করুন — এক লাইনে একটা করে\n" +
                "Gemini (AIza… / AQ.…), Groq (gsk_…), OpenRouter (sk-or-…) " +
                "নিজে নিজে চেনা হবে"
            // Masked while pasting (M6): full keys must not sit in
            // plaintext for shoulder-surfing / accessibility readers.
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        column.addView(bulkInput, matchWrap(topMargin = dp(12)))

        groupInput = EditText(context).apply {
            hint = "Gmail / গ্রুপের নাম (ঐচ্ছিক) — যেমন: gmail1"
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        column.addView(groupInput, matchWrap(topMargin = dp(8)))

        providerSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_dropdown_item,
                listOf(
                    "Provider: অটো (prefix দেখে চিনবে)",
                    "Provider: Gemini",
                    "Provider: Groq",
                    "Provider: OpenRouter",
                    "Provider: Custom",
                ),
            )
        }
        column.addView(providerSpinner, matchWrap(topMargin = dp(8)))

        addButton = Button(context).apply {
            text = "কী যোগ করুন"
            setOnClickListener { onAddClicked() }
        }
        column.addView(addButton, matchWrap(topMargin = dp(8)))

        column.addView(
            text(
                context,
                "খেয়াল রাখুন: Groq আর OpenRouter-এ বেশি কী মানেই বেশি quota নয় — " +
                    "ওদের দৈনিক লিমিট সব কী মিলিয়ে একটাই। Gemini-তে আলাদা " +
                    "project/Gmail-এর কী আলাদা quota পায়, তাই গ্রুপের নাম দিলে ভালো। " +
                    "যোগ করার পর clipboard পরিষ্কার করা হয়, তবে keyboard-এর " +
                    "clipboard history-তে কী থেকে যেতে পারে।",
                12f,
            ),
            matchWrap(topMargin = dp(8)),
        )

        statusText = text(context, "", 14f)
        column.addView(statusText, matchWrap(topMargin = dp(12)))

        column.addView(
            text(context, "রাখা কীগুলো", 16f, bold = true),
            matchWrap(topMargin = dp(16)),
        )
        listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        column.addView(listContainer, matchWrap())

        // Manual quarantine purge (audit M9): other accounts' saved
        // keys must be deletable without signing back in as them.
        purgeButton = Button(context).apply {
            text = "অন্য অ্যাকাউন্টের রাখা কী মুছুন"
            isEnabled = false
            setOnClickListener { onPurgeClicked() }
        }
        column.addView(purgeButton, matchWrap(topMargin = dp(16)))

        root = ScrollView(context).apply { addView(column) }
        addButton.isEnabled = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    store = KeyStore(appContext)
                    pool = KeyPool(appContext, store)
                }
                ready = true
                addButton.isEnabled = true
                purgeButton.isEnabled = true
                // Surface reset/memory warnings for BOTH files (M3).
                when {
                    store.storageIsMemoryOnly || pool.storageIsMemoryOnly ->
                        showStatus(
                            "এনক্রিপ্ট করা সংরক্ষণ কাজ করছে না — এখন কী " +
                                "যোগ করলে অ্যাপ বন্ধ হলেই হারিয়ে যাবে। " +
                                "অ্যাপ আবার চালু করে চেষ্টা করুন।",
                        )
                    store.storageWasReset || pool.storageWasReset ->
                        showStatus(
                            "সংরক্ষিত কী পড়া যায়নি বলে নতুন করে শুরু " +
                                "করা হয়েছে — কীগুলো আবার যোগ করুন।",
                        )
                }
                // Capture the account the first refresh renders
                // (pass-5 L5): observeAuth compares against THIS,
                // so an account change during IO init / between
                // refresh and subscription is not skipped as the
                // "first emission".
                val uidAtRefresh =
                    (AuthManager.shared(appContext).state.value
                        as? AuthState.SignedIn)?.user?.uid
                refresh()
                observeAuth(uidAtRefresh)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showStatus("কী সংরক্ষণ খোলা যায়নি। অ্যাপ আবার চালু করুন।")
            }
        }
    }

    /**
     * Refresh + show the scoping notice when the account changes
     * under an open panel (audits H2/L10): quarantined/restored
     * keys must never leave stale rows or a silent move.
     */
    private fun observeAuth(uidAtRefresh: String?) {
        // Shared instance (audit M2): a new AuthManager per panel
        // leaked a Firebase listener + executor and re-scoped on
        // every auth change for the life of the process.
        val auth = AuthManager.shared(appContext)
        var lastUid: String? = uidAtRefresh
        scope.launch {
            auth.state.collect { state ->
                val uid = (state as? AuthState.SignedIn)?.user?.uid
                // Pass-5 L5: compare against the uid the initial
                // refresh rendered, not a blind first-emission skip.
                if (uid != lastUid) refresh()
                lastUid = uid
            }
        }
        scope.launch {
            // Pass-5 M1: collect the preserved StateFlow (catches a
            // notice published before this panel subscribed — the
            // replay=0 event was lost in the init window) and toast
            // only when this panel is actually shown AND wins the
            // consume claim. A hidden tab panel updates its status
            // line without toasting (MainActivity toasts then), and
            // tab + dialog together toast exactly once.
            auth.scopeNoticeBn.collect { notice ->
                if (notice.isNullOrBlank()) return@collect
                val pending = auth.pendingScopeNotice()
                if (pending == null || pending.first != notice) {
                    return@collect // already toasted elsewhere
                }
                val ageMs = System.currentTimeMillis() - pending.second
                if (ageMs > NOTICE_CATCH_UP_MS) {
                    // Stale unconsumed notice: drop it silently
                    // instead of toasting old news on panel open.
                    auth.consumeScopeNotice(notice)
                    return@collect
                }
                // Only a SHOWN panel consumes+toasts. A hidden panel
                // must not consume: with the Keys tab selected
                // MainActivity skips its toast, so consuming here
                // could suppress the only toast (dialog shown over
                // the tab). Hidden panels just keep the status line
                // current; MainActivity toasts on other tabs, and a
                // first-opened panel catch-up toasts within the
                // window above.
                val toast = root.isShown && auth.consumeScopeNotice(notice)
                showStatus(notice, toast = toast)
                refresh()
            }
        }
    }

    private fun onAddClicked() {
        if (!ready) {
            showStatus("একটু অপেক্ষা করুন, কী সংরক্ষণ খুলছে।")
            return
        }
        val pasted = bulkInput.text.toString()
        if (pasted.isBlank()) {
            showStatus("আগে কী পেস্ট করুন।")
            return
        }
        val defaultProvider = when (providerSpinner.selectedItemPosition) {
            1 -> KeyProvider.GEMINI
            2 -> KeyProvider.GROQ
            3 -> KeyProvider.OPENROUTER
            4 -> KeyProvider.CUSTOM
            else -> null
        }
        val group = groupInput.text.toString()
        // Clear the paste box immediately: full keys should not stay
        // on screen while the add runs. Pass-5 M5: lock the inputs
        // for the duration — a next batch pasted mid-add was
        // silently overwritten by the remainder/exception restore.
        bulkInput.text.clear()
        setAddInputsEnabled(false)
        scope.launch {
            try {
                // Pass-5 M8: probe storage on IO first — resolving
                // it triggers the throttled ESP recovery retry, so a
                // recovered store accepts the add instead of
                // refusing until an unrelated read retries. Refuse
                // before touching the clipboard (audit M3/M4) and
                // restore the paste into the box.
                val memoryOnly = withContext(Dispatchers.IO) {
                    store.storageIsMemoryOnly
                }
                if (memoryOnly) {
                    restoreIntoBox(pasted)
                    showStatus(
                        "এনক্রিপ্ট করা সংরক্ষণ কাজ করছে না বলে কী যোগ করা " +
                            "যাচ্ছে না — যোগ করলে হারিয়ে যেত। " +
                            "অ্যাপ আবার চালু করুন।",
                    )
                    return@launch
                }
                // Decrypt + commit off the main thread (audit M5).
                val result = withContext(Dispatchers.IO) {
                    store.addBulk(
                        text = pasted,
                        defaultProvider = defaultProvider,
                        group = group,
                    )
                }
                // Audit H3: clipboard cleared only when EVERYTHING
                // was stored. A partial success (cap/invalid/
                // unrecognized) keeps the clipboard AND restores the
                // unadded remainder into the masked box, so the only
                // copy of those keys is never destroyed.
                val remainder = KeyCodec.bulkRemainder(pasted, result.results)
                if (result.added + result.exists > 0 && remainder.isEmpty()) {
                    clearClipboardIfHolds(pasted)
                } else if (remainder.isNotEmpty()) {
                    // Full remainder, never silently truncated
                    // (pass-5 M5): the next add re-caps and the
                    // boundary token is reconstructed (M6), and the
                    // clipboard is kept either way.
                    restoreIntoBox(remainder.joinToString("\n"))
                }
                val parts = mutableListOf<String>()
                if (result.added > 0) parts += "যোগ হয়েছে ${result.added}টি"
                if (result.exists > 0) parts += "আগে থেকেই ছিল ${result.exists}টি"
                if (result.unrecognized > 0) {
                    parts += "চেনা যায়নি ${result.unrecognized}টি " +
                        "(provider বেছে দিয়ে আবার চেষ্টা করুন)"
                }
                val storageFailed = result.results.count {
                    it is AddKeyResult.Invalid && it.reason == "storage"
                }
                if (storageFailed > 0) {
                    parts += "সংরক্ষণ নিশ্চিত হয়নি ${storageFailed}টি " +
                        "(অ্যাপ বন্ধ হলে হারাতে পারে)"
                }
                if (result.invalid - storageFailed > 0) {
                    parts += "ভুল/অসম্পূর্ণ ${result.invalid - storageFailed}টি"
                }
                if (result.truncated > 0) {
                    parts += "একবারে সর্বোচ্চ ${KeyCodec.MAX_BULK_TOKENS}টি — " +
                        "${result.truncated}টি নেওয়া হয়নি, বাকিগুলো " +
                        "বাক্সে ফিরিয়ে দেওয়া হয়েছে"
                }
                if (remainder.isNotEmpty()) {
                    parts += "না-নেওয়া কীগুলো বাক্সে ও clipboard-এ রাখা হয়েছে"
                }
                if (result.inputTruncated) {
                    parts += "পেস্ট অনেক বড় ছিল, শেষের অংশ নেওয়া হয়নি"
                }
                if (result.prefixOverrides > 0 && defaultProvider != null) {
                    parts += "${result.prefixOverrides}টি কী prefix দেখে " +
                        "${defaultProvider.displayName} নয়, নিজের provider-এ রাখা হয়েছে"
                }
                showStatus(
                    if (parts.isEmpty()) "কিছু যোগ হয়নি।"
                    else parts.joinToString(" • ")
                )
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never crash on a storage throw (audit M4): restore
                // the paste (masked box) so the user can retry, and
                // leave the clipboard untouched.
                restoreIntoBox(pasted)
                showStatus("কী যোগ করা যায়নি। আবার চেষ্টা করুন।")
            } finally {
                setAddInputsEnabled(ready)
            }
        }
    }

    /** Remove the pasted keys from the clipboard after adding (M6). */
    private fun clearClipboardIfHolds(pasted: String) {
        runCatching {
            val clipboard = appContext.getSystemService(
                Context.CLIPBOARD_SERVICE,
            ) as? ClipboardManager ?: return
            val clipText = clipboard.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(appContext)
                ?.toString()
            if (KeyCodec.clipboardMatches(clipText, pasted)) {
                clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        }
    }

    private fun refresh() {
        if (!ready) return
        // statuses() decrypts every key: off the main thread (M5).
        // Generation guard: a stale refresh must not overwrite a
        // newer one.
        val generation = ++refreshGeneration
        scope.launch {
            val (statuses, quarantined) = try {
                withContext(Dispatchers.IO) {
                    pool.statuses() to store.quarantinedCount()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == refreshGeneration) {
                    showStatus("কী তালিকা পড়া যায়নি। আবার খুলুন।")
                }
                return@launch
            }
            if (generation != refreshGeneration) return@launch
            // Re-check storage health on every refresh (audit M6): a
            // read-time reset after panel init must surface, not
            // just manifest as an empty list.
            // Pass-5 L5: warn per EPISODE, not once per panel life
            // (a second, later reset never warned), and acknowledge
            // only the file that actually reset.
            val memoryOnly = store.storageIsMemoryOnly ||
                pool.storageIsMemoryOnly
            val storeReset = store.storageWasReset
            val poolReset = pool.storageWasReset
            when {
                memoryOnly -> {
                    if (!resetWarningShown) {
                        resetWarningShown = true
                        showStatus(
                            "এনক্রিপ্ট করা সংরক্ষণ কাজ করছে না — কী যোগ " +
                                "করলে অ্যাপ বন্ধ হলেই হারিয়ে যাবে।",
                        )
                    }
                }
                storeReset || poolReset -> {
                    showStatus(
                        "সংরক্ষিত কী পড়া যায়নি — তালিকা অসম্পূর্ণ হতে পারে।",
                    )
                    if (storeReset) store.acknowledgeStorageReset()
                    if (poolReset) pool.acknowledgeStorageReset()
                    resetWarningShown = false
                }
                else -> resetWarningShown = false
            }
            purgeButton.text = if (quarantined > 0) {
                "অন্য অ্যাকাউন্টের রাখা কী মুছুন ($quarantined" + "টি)"
            } else {
                "অন্য অ্যাকাউন্টের রাখা কী মুছুন"
            }
            purgeButton.isEnabled = quarantined > 0
            val context = listContainer.context
            listContainer.removeAllViews()
            if (statuses.isEmpty()) {
                listContainer.addView(
                    text(
                        context,
                        "এখনো কোনো কী রাখা হয়নি। উপরে পেস্ট করে যোগ করুন।",
                        14f,
                    ),
                    matchWrap(topMargin = dp(8)),
                )
                return@launch
            }
            val now = System.currentTimeMillis()
            for (status in statuses) {
                listContainer.addView(
                    keyRow(context, status, now),
                    matchWrap(topMargin = dp(12)),
                )
            }
        }
    }

    private fun keyRow(context: Context, status: KeyStatus, nowMs: Long): View {
        val key = status.key
        val row = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val title = buildString {
            append(key.provider.displayName)
            append("  ")
            append(key.masked)
            if (key.group.isNotBlank()) append("  •  গ্রুপ: ").append(key.group)
            if (key.label.isNotBlank()) append("  •  ").append(key.label)
        }
        row.addView(text(context, title, 15f, bold = true))
        row.addView(text(context, statusLine(status, nowMs), 13f))

        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val testing = key.id in testingIds
        val testButton = Button(context).apply {
            text = if (testing) "টেস্ট হচ্ছে…" else "টেস্ট করুন"
            isEnabled = !testing
            setOnClickListener { onTestClicked(status, this) }
        }
        buttons.addView(testButton, wrapWrap())
        if (key.disabled) {
            val enableButton = Button(context).apply {
                text = "চালু করুন"
                isEnabled = !testing
                setOnClickListener {
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                pool.reEnable(key.id)
                                // Also clear the Router's per-key +
                                // per-model parks, or it still
                                // refuses to send the key.
                                App.reEnableRouterKey(key.id)
                            }
                            val stillDisabled = withContext(Dispatchers.IO) {
                                store.listMasked()
                                    .firstOrNull { it.id == key.id }?.disabled
                            }
                            showStatus(
                                if (stillDisabled == false) {
                                    "${key.provider.displayName} ${key.masked} " +
                                        "আবার চালু করা হলো।"
                                } else {
                                    "চালু করা যায়নি। আবার চেষ্টা করুন।"
                                },
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            showStatus("চালু করা যায়নি। আবার চেষ্টা করুন।")
                        }
                        refresh()
                    }
                }
            }
            buttons.addView(enableButton, wrapWrap())
        }
        val deleteButton = Button(context).apply {
            text = "মুছুন"
            isEnabled = !testing
            setOnClickListener { onDeleteClicked(status) }
        }
        buttons.addView(deleteButton, wrapWrap())
        row.addView(buttons, matchWrap(topMargin = dp(4)))
        return row
    }

    private fun statusLine(status: KeyStatus, nowMs: Long): String {
        val state = when {
            status.key.disabled -> "অবস্থা: বন্ধ (ভুল কী অথবা নিজে বন্ধ করেছেন)"
            status.isParked(nowMs) -> {
                // Date included (pass-5 L5): an RPD park until
                // Pacific midnight read as "today HH:mm" otherwise.
                val until = SimpleDateFormat(
                    "d MMM HH:mm",
                    Locale.getDefault(),
                ).format(Date(status.cooldownUntilMs))
                val kind = when (status.limitKind) {
                    KeyLimitKind.RPD -> "দৈনিক লিমিট শেষ"
                    KeyLimitKind.RPM -> "মিনিটের লিমিট"
                    else -> "সাময়িক সমস্যা"
                }
                "অবস্থা: অপেক্ষায় ($kind, $until পর্যন্ত)"
            }
            else -> "অবস্থা: সক্রিয়"
        }
        return "$state  •  আজ ব্যবহার: ${status.usesToday} বার"
    }

    private fun onTestClicked(status: KeyStatus, button: Button) {
        val key = status.key
        if (!KeyTester.canTest(key.provider)) {
            showStatus("Custom কী-র টেস্টের ঠিকানা জানা নেই, তাই টেস্ট করা যাবে না।")
            return
        }
        if (!testingIds.add(key.id)) return // already testing (L9)
        button.isEnabled = false
        button.text = "টেস্ট হচ্ছে…"
        scope.launch {
            try {
                val value = withContext(Dispatchers.IO) { store.keyValue(key.id) }
                if (value == null) {
                    showStatus("কীটি পাওয়া যাচ্ছে না। তালিকা আবার খুলুন।")
                    return@launch
                }
                val result = KeyTester.test(key.provider, value)
                val code = result.code
                // Deleted while testing: record no verdict (L9).
                // Quarantined/blocked still counts (audits M4/L5):
                // the verdict must land on the quarantined row.
                val stillExists = withContext(Dispatchers.IO) {
                    store.existsAnywhere(key.id) == true
                }
                if (!stillExists) {
                    showStatus("কীটি মুছে ফেলা হয়েছে, টেস্টের ফল রাখা হয়নি।")
                    return@launch
                }
                if (code != 0) {
                    // The probe reached the provider and burned quota.
                    withContext(Dispatchers.IO) { pool.recordProbe(key.id) }
                }
                when {
                    code in 200..299 -> {
                        withContext(Dispatchers.IO) {
                            pool.recordTestSuccess(key.id)
                            // Pass-5 M4: test success must NOT clear
                            // Router quota parks — recordTestSuccess
                            // deliberately preserves an unexpired RPD
                            // park, and the full re-enable undid it.
                            App.clearRouterKeyDisabledOnly(key.id)
                        }
                        showStatus(
                            "✅ ${key.provider.displayName} ${key.masked} — কী ঠিক আছে।",
                        )
                    }
                    // Gemini reports a bad key as 400 API_KEY_INVALID,
                    // not 401 — but only that marker disables (audit
                    // L5): a project/billing 400 must not kill the key.
                    code == 401 ||
                        (key.provider == KeyProvider.GEMINI && code == 400 &&
                            KeyTester.isGeminiKeyInvalid(result.errorText)) -> {
                        withContext(Dispatchers.IO) {
                            pool.recordFailure(key.id, 401)
                        }
                        showStatus(
                            "❌ ${key.provider.displayName} ${key.masked} — " +
                                "কীটি গ্রহণ করা হয়নি (HTTP $code), " +
                                "বন্ধ করে দেওয়া হলো।",
                        )
                    }
                    code == 403 -> {
                        val leaked = KeyPoolRules.isLeakedOrBlockedKey(
                            result.errorText,
                        )
                        withContext(Dispatchers.IO) {
                            pool.recordFailure(
                                key.id,
                                code,
                                errorText = result.errorText,
                            )
                        }
                        showStatus(
                            if (leaked) {
                                "❌ ${key.provider.displayName} ${key.masked} — " +
                                    "কীটি ফাঁস/ব্লক হয়েছে বলে বন্ধ করে দেওয়া হলো।"
                            } else {
                                "❌ ${key.provider.displayName} ${key.masked} — " +
                                    "অনুমতি মেলেনি (HTTP 403), " +
                                    "কিছুক্ষণ অপেক্ষায় রাখা হলো।"
                            },
                        )
                    }
                    code == 429 -> {
                        withContext(Dispatchers.IO) {
                            pool.recordFailure(
                                key.id,
                                code,
                                retryAfterSec = result.retryAfterSec,
                                errorText = result.errorText,
                            )
                        }
                        showStatus(
                            "⚠️ ${key.provider.displayName} ${key.masked} — " +
                                "কী ঠিক থাকতে পারে, কিন্তু এখন লিমিটে " +
                                "আটকে আছে (HTTP 429)।",
                        )
                    }
                    code == 0 -> {
                        showStatus(
                            "ইন্টারনেটে পৌঁছানো যাচ্ছে না। " +
                                "সংযোগ দেখে আবার টেস্ট করুন।",
                        )
                    }
                    else -> {
                        // 400/404/5xx from the tester endpoint are not
                        // proof the key is bad: do not park it (L2).
                        showStatus(
                            "⚠️ ${key.provider.displayName} ${key.masked} — " +
                                "টেস্টে সমস্যা হয়েছে (HTTP $code)। " +
                                "কী বন্ধ করা হয়নি।",
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showStatus("টেস্ট করা যায়নি। আবার চেষ্টা করুন।")
            } finally {
                testingIds.remove(key.id)
                refresh()
            }
        }
    }

    private fun onPurgeClicked() {
        if (!ready) return
        AlertDialog.Builder(listContainer.context)
            .setTitle("অন্য অ্যাকাউন্টের কী মুছবেন?")
            .setMessage(
                "অন্য অ্যাকাউন্টের জন্য আলাদা করে রাখা সব কী মুছে " +
                    "ফেলা হবে। ওই অ্যাকাউন্টে আবার সাইন ইন করলেও " +
                    "সেগুলো আর ফিরবে না।"
            )
            .setPositiveButton("মুছুন") { _, _ ->
                scope.launch {
                    try {
                        val deleted = withContext(Dispatchers.IO) {
                            store.purgeQuarantined()
                        }
                        showStatus(
                            when {
                                deleted > 0 ->
                                    "অন্য অ্যাকাউন্টের $deleted" +
                                        "টি রাখা কী মুছে ফেলা হলো।"
                                deleted == 0 ->
                                    "অন্য অ্যাকাউন্টের রাখা কোনো কী নেই।"
                                else -> "মুছা যায়নি। আবার চেষ্টা করুন।"
                            },
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        showStatus("মুছা যায়নি। আবার চেষ্টা করুন।")
                    }
                    refresh()
                }
            }
            .setNegativeButton("না", null)
            .show()
    }

    private fun onDeleteClicked(status: KeyStatus) {
        val key = status.key
        AlertDialog.Builder(listContainer.context)
            .setTitle("কী মুছবেন?")
            .setMessage(
                "${key.provider.displayName} ${key.masked} মুছে ফেলা হবে। " +
                    "এটা ফেরত আনা যাবে না।"
            )
            .setPositiveButton("মুছুন") { _, _ ->
                scope.launch {
                    try {
                        val (deleted, stillThere) =
                            withContext(Dispatchers.IO) {
                                val ok = store.delete(key.id)
                                if (ok) pool.forget(key.id)
                                // Re-read actual state (audit M7): a
                                // commit failure still applied in
                                // memory, so report what is true.
                                ok to (store.existsAnywhere(key.id) == true)
                            }
                        showStatus(
                            when {
                                deleted && !stillThere ->
                                    "${key.provider.displayName} ${key.masked} " +
                                        "মুছে ফেলা হলো।"
                                !stillThere ->
                                    "${key.provider.displayName} ${key.masked} " +
                                        "মুছে ফেলা হলো, তবে সংরক্ষণ " +
                                        "নিশ্চিত হয়নি।"
                                else -> "মুছা যায়নি। আবার চেষ্টা করুন।"
                            },
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        showStatus("মুছা যায়নি। আবার চেষ্টা করুন।")
                    }
                    refresh()
                }
            }
            .setNegativeButton("না", null)
            .show()
    }

    private fun setAddInputsEnabled(enabled: Boolean) {
        addButton.isEnabled = enabled
        bulkInput.isEnabled = enabled
        groupInput.isEnabled = enabled
        providerSpinner.isEnabled = enabled
    }

    /**
     * Restore unadded text into the masked box WITHOUT overwriting
     * anything already there (pass-5 M5): append below existing
     * content instead of replacing it.
     */
    private fun restoreIntoBox(text: String) {
        if (text.isEmpty()) return
        val existing = bulkInput.text.toString()
        bulkInput.setText(
            if (existing.isBlank()) text else "$existing\n$text",
        )
    }

    private fun showStatus(message: String, toast: Boolean = true) {
        statusText.text = message
        if (toast) {
            Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun text(
        context: Context,
        value: String,
        sizeSp: Float,
        bold: Boolean = false,
    ): TextView = TextView(context).apply {
        text = value
        textSize = sizeSp
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun dp(value: Int): Int =
        (value * appContext.resources.displayMetrics.density).toInt()

    private fun matchWrap(topMargin: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { this.topMargin = topMargin }

    private fun wrapWrap(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )

    private companion object {
        val sharedTestingIds: MutableSet<String> =
            java.util.Collections.synchronizedSet(mutableSetOf())

        /** Scope-notice catch-up window on panel open (pass-5 M1). */
        const val NOTICE_CATCH_UP_MS = 5 * 60_000L
    }
}
