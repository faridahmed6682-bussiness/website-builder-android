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
}

class KeysFragment : Fragment() {
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = KeysPanel(requireContext(), lifecycleScope).root

    override fun onResume() {
        super.onResume()
        // Keys on screen: no screenshots / screen recording (M6).
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    override fun onPause() {
        activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onPause()
    }
}

class KeysDialogFragment : DialogFragment() {
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = KeysPanel(requireContext(), lifecycleScope).root

    override fun onStart() {
        super.onStart()
        dialog?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog?.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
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
                        retryAfterSec = response.header("Retry-After")
                            ?.trim()?.toLongOrNull(),
                        // Classification only (leaked-403 / daily-429):
                        // scrubbed of the key value, capped, never
                        // displayed or logged.
                        errorText = if (response.code == 403 ||
                            response.code == 429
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
    private val store = KeyStore(appContext)
    private val pool = KeyPool(appContext, store)

    private val statusText: TextView
    private val listContainer: LinearLayout
    private val bulkInput: EditText
    private val groupInput: EditText
    private val providerSpinner: Spinner
    private lateinit var addButton: Button

    /** Key ids with a test in flight (audit L9: no double probes). */
    private val testingIds = mutableSetOf<String>()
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
                    "পুরো কী কখনো দেখানো হয় না — শুধু প্রথম ৪ অক্ষর দেখা যায়।",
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
                    "project/Gmail-এর কী আলাদা quota পায়, তাই গ্রুপের নাম দিলে ভালো।",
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

        root = ScrollView(context).apply { addView(column) }
        if (store.storageWasReset) {
            showStatus(
                "সংরক্ষিত কী পড়া যায়নি বলে নতুন করে শুরু করা হয়েছে — " +
                    "কীগুলো আবার যোগ করুন।",
            )
        }
        refresh()
    }

    private fun onAddClicked() {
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
        // on screen while the add runs.
        bulkInput.text.clear()
        addButton.isEnabled = false
        scope.launch {
            // Decrypt + commit off the main thread (audit M5).
            val result = withContext(Dispatchers.IO) {
                store.addBulk(
                    text = pasted,
                    defaultProvider = defaultProvider,
                    group = group,
                )
            }
            clearClipboardIfHolds(pasted)
            addButton.isEnabled = true
            val parts = mutableListOf<String>()
            if (result.added > 0) parts += "যোগ হয়েছে ${result.added}টি"
            if (result.exists > 0) parts += "আগে থেকেই ছিল ${result.exists}টি"
            if (result.unrecognized > 0) {
                parts += "চেনা যায়নি ${result.unrecognized}টি " +
                    "(provider বেছে দিয়ে আবার চেষ্টা করুন)"
            }
            if (result.invalid > 0) parts += "ভুল/অসম্পূর্ণ ${result.invalid}টি"
            if (result.truncated > 0) {
                parts += "একবারে সর্বোচ্চ ${KeyCodec.MAX_BULK_TOKENS}টি — " +
                    "${result.truncated}টি নেওয়া হয়নি, আবার পেস্ট করুন"
            }
            if (result.prefixOverrides > 0 && defaultProvider != null) {
                parts += "${result.prefixOverrides}টি কী prefix দেখে " +
                    "${defaultProvider.displayName} নয়, নিজের provider-এ রাখা হয়েছে"
            }
            showStatus(
                if (parts.isEmpty()) "কিছু যোগ হয়নি।" else parts.joinToString(" • ")
            )
            refresh()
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
            if (!clipText.isNullOrEmpty() &&
                (clipText == pasted || clipText.trim() == pasted.trim())
            ) {
                clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        }
    }

    private fun refresh() {
        // statuses() decrypts every key: off the main thread (M5).
        // Generation guard: a stale refresh must not overwrite a
        // newer one.
        val generation = ++refreshGeneration
        scope.launch {
            val statuses = withContext(Dispatchers.IO) { pool.statuses() }
            if (generation != refreshGeneration) return@launch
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
                        withContext(Dispatchers.IO) { pool.reEnable(key.id) }
                        showStatus(
                            "${key.provider.displayName} ${key.masked} " +
                                "আবার চালু করা হলো।",
                        )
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
                val until = SimpleDateFormat("HH:mm", Locale.getDefault())
                    .format(Date(status.cooldownUntilMs))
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
                val stillExists = withContext(Dispatchers.IO) {
                    store.keyValue(key.id) != null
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
                        }
                        showStatus(
                            "✅ ${key.provider.displayName} ${key.masked} — কী ঠিক আছে।",
                        )
                    }
                    // Gemini reports a bad key as 400 API_KEY_INVALID,
                    // not 401 (the request shape here is fixed and
                    // valid, so a Gemini 400 from this test is the
                    // key). Same mapping the call path applies in
                    // core/Wiring.
                    code == 401 ||
                        (key.provider == KeyProvider.GEMINI && code == 400) -> {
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
            } finally {
                testingIds.remove(key.id)
                refresh()
            }
        }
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
                    withContext(Dispatchers.IO) {
                        store.delete(key.id)
                        pool.forget(key.id)
                    }
                    showStatus(
                        "${key.provider.displayName} ${key.masked} মুছে ফেলা হলো।",
                    )
                    refresh()
                }
            }
            .setNegativeButton("না", null)
            .show()
    }

    private fun showStatus(message: String) {
        statusText.text = message
        Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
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
}
