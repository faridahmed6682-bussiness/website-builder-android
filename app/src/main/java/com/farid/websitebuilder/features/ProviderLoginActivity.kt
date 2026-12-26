package com.farid.websitebuilder.features

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Message
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Provider login window: the provider's own website in an isolated
 * WebView profile (one profile per account session).
 *
 * Safety shape:
 * - The user types their password on the provider's own page; this
 *   app never reads, stores or sends it. There is NO JavaScript
 *   bridge, no cookie import/export and no credential field.
 * - Isolation comes from androidx.webkit multi-profile: each
 *   account session gets its own cookie/storage profile, so two
 *   accounts of the same provider stay logged in side by side.
 *   When the device WebView does not support multi-profile, this
 *   screen refuses to fake isolation (no cookie swapping) and
 *   offers the real browser instead.
 * - Navigation is https-only ([ProviderNavigation]); SSL errors
 *   always cancel; file/content access is off; downloads and
 *   external-app links are blocked with a message.
 * - One WebView at a time (plus a transient login popup), so a
 *   4 GB phone is not asked to hold many provider pages.
 */
class ProviderLoginActivity : AppCompatActivity() {

    private var webView: WebView? = null
    private var popup: WebView? = null
    private var popupDialog: AlertDialog? = null
    private lateinit var hostLabel: TextView
    private var profileName: String? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private val fileLauncher = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents(),
    ) { uris ->
        val callback = fileCallback
        fileCallback = null
        callback?.onReceiveValue(
            if (uris.isNullOrEmpty()) null else uris.toTypedArray(),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
        val label = intent.getStringExtra(EXTRA_LABEL).orEmpty()
        val preset = ProviderPresets.byId(
            intent.getStringExtra(EXTRA_PROVIDER_ID).orEmpty(),
        )
        if (sessionId.isBlank() || preset == null) {
            toast("Account তথ্য পাওয়া যায়নি।")
            finish()
            return
        }
        profileName = runCatching {
            ProviderPresets.profileNameFor(sessionId)
        }.getOrNull()
        if (profileName == null) {
            toast("Account তথ্য পাওয়া যায়নি।")
            finish()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val title = TextView(this).apply {
            text = "${preset.displayName} · $label"
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            )
        }
        bar.addView(title)
        bar.addView(Button(this).apply {
            text = "↻"
            contentDescription = "Reload"
            setOnClickListener { webView?.reload() }
        })
        bar.addView(Button(this).apply {
            text = "Browser"
            setOnClickListener { openInBrowser(preset) }
        })
        bar.addView(Button(this).apply {
            text = "মুছুন"
            contentDescription = "এই account-এর login তথ্য মুছুন"
            setOnClickListener { confirmDeleteProfile(preset, label) }
        })
        root.addView(bar)
        hostLabel = TextView(this).apply {
            textSize = 12f
            setPadding(dp(12), 0, dp(12), dp(6))
            text = ProviderNavigation.hostOf(preset.startUrl) ?: ""
        }
        root.addView(hostLabel)
        setContentView(root)

        if (!multiProfileSupported()) {
            showUnsupported(root, preset)
            return
        }
        if (preset.webViewLoginBlocked) {
            // Still show the page if the user insists? No: Google
            // blocks the login itself, so a dead login form only
            // confuses. Explain and offer the browser.
            showBlocked(root, preset)
            return
        }
        preset.noteBn?.let { toast(it) }
        val view = createWebView(profileName!!, hostLabel)
        if (view == null) {
            // Binding failed: never load a provider login in the
            // shared default profile.
            showUnsupported(root, preset)
            return
        }
        webView = view
        root.addView(
            view,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            ),
        )
        view.loadUrl(preset.startUrl)
    }

    private fun multiProfileSupported(): Boolean =
        Companion.multiProfileSupported()

    private fun showUnsupported(root: LinearLayout, preset: ProviderPreset) {
        root.addView(messageView(
            "এই ফোনের WebView আলাদা আলাদা account-এর login আলাদা " +
                "রাখতে পারে না, তাই app-এর ভেতরে ${preset.displayName} " +
                "login খোলা হয়নি — নাহলে এক account-এর login অন্য " +
                "account-এ মিশে যেতে পারত। Browser-এ খুলে ব্যবহার " +
                "করুন, অথবা app-এর chat-এ নিজের API key / free lane " +
                "দিয়ে কাজ করুন।",
        ))
        root.addView(Button(this).apply {
            text = "Browser-এ খুলুন"
            setOnClickListener { openInBrowser(preset) }
        })
    }

    private fun showBlocked(root: LinearLayout, preset: ProviderPreset) {
        root.addView(messageView(
            preset.noteBn
                ?: "${preset.displayName} login app-এর ভেতরে হবে না।",
        ))
        root.addView(Button(this).apply {
            text = "Browser-এ খুলুন"
            setOnClickListener { openInBrowser(preset) }
        })
    }

    private fun messageView(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 15f
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    /**
     * Creates a WebView bound to [profile], or null when binding
     * fails (fail-closed: caller must not load anything).
     * NOTE: setProfile creates the profile itself; calling
     * ProfileStore.getOrCreateProfile would load it in memory and
     * make deleteProfile throw later, so it is never called here.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(
        profile: String,
        hostView: TextView,
    ): WebView? {
        val view = WebView(this)
        val bound = runCatching {
            WebViewCompat.setProfile(view, profile)
            true
        }.getOrDefault(false)
        if (!bound) {
            view.destroy()
            return null
        }
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // Login popups (OAuth) open in a child window below.
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true
            @Suppress("DEPRECATION")
            savePassword = false
            saveFormData = false
            // Provider sites expect a mobile browser UA; keep the
            // stock WebView UA (no spoofing of another app).
            loadsImagesAutomatically = true
        }
        runCatching {
            CookieManager.getInstance()
                .setAcceptThirdPartyCookies(view, false)
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val url = request.url?.toString()
                if (ProviderNavigation.isAllowed(url)) return false
                toast("এই link app-এর ভেতরে খোলা যাবে না।")
                return true
            }

            override fun onPageStarted(
                view: WebView,
                url: String?,
                favicon: Bitmap?,
            ) {
                ProviderNavigation.hostOf(url)?.let { hostView.text = it }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                ProviderNavigation.hostOf(url)?.let { hostView.text = it }
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: android.webkit.RenderProcessGoneDetail,
            ): Boolean {
                // Renderer died (low memory): close safely instead
                // of crashing; reopening uses the same profile.
                toast("Page বন্ধ হয়ে গেছে — আবার খুলুন।")
                finish()
                return true
            }

            override fun onReceivedSslError(
                view: WebView,
                handler: SslErrorHandler,
                error: SslError,
            ) {
                // Never proceed past a certificate error on a page
                // where the user types a password.
                handler.cancel()
                toast("Site-এর নিরাপত্তা যাচাই ব্যর্থ — page খোলা হয়নি।")
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                if (!isUserGesture) return false
                if (popup != null) return false
                val transport = resultMsg.obj as? WebView.WebViewTransport
                    ?: return false
                val popupHost = TextView(this@ProviderLoginActivity).apply {
                    textSize = 12f
                    setPadding(dp(12), dp(8), dp(12), dp(4))
                }
                val child = createWebView(profile, popupHost)
                    ?: return false
                popup = child
                val container = LinearLayout(this@ProviderLoginActivity)
                    .apply {
                        orientation = LinearLayout.VERTICAL
                        addView(popupHost)
                        addView(
                            child,
                            LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                dp(480),
                            ),
                        )
                    }
                popupDialog = AlertDialog.Builder(this@ProviderLoginActivity)
                    .setView(container)
                    .setNegativeButton("বন্ধ করুন") { _, _ -> closePopup() }
                    .setOnCancelListener { closePopup() }
                    .show()
                transport.webView = child
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView) {
                if (window === popup) closePopup()
            }

            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams,
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = filePathCallback
                return runCatching {
                    fileLauncher.launch("*/*")
                    true
                }.getOrElse {
                    fileCallback = null
                    false
                }
            }
        }
        view.importantForAutofill =
            android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        view.setDownloadListener { _, _, _, _, _ ->
            toast("এই window থেকে download বন্ধ রাখা হয়েছে।")
        }
        return view
    }

    private fun closePopup() {
        popupDialog?.dismiss()
        popupDialog = null
        popup?.let { child ->
            (child.parent as? ViewGroup)?.removeView(child)
            child.stopLoading()
            child.destroy()
        }
        popup = null
    }

    private fun confirmDeleteProfile(preset: ProviderPreset, label: String) {
        AlertDialog.Builder(this)
            .setTitle("Login তথ্য মুছবেন?")
            .setMessage(
                "\"$label\" (${preset.displayName}) account-এর এই " +
                    "app-এ রাখা login/session তথ্য মুছে যাবে। " +
                    "Account নিজে মুছবে না। আবার login করতে হবে।",
            )
            .setPositiveButton("মুছুন") { _, _ ->
                val name = profileName
                destroyWebViews()
                val deleted = name != null && deleteProfileData(name)
                toast(
                    if (deleted) {
                        "Login তথ্য মোছা হয়েছে।"
                    } else {
                        "Login তথ্য মোছা যায়নি।"
                    },
                )
                finish()
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun openInBrowser(preset: ProviderPreset) {
        runCatching {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(preset.startUrl)),
            )
        }.onFailure { toast("Browser খোলা যায়নি।") }
    }

    private fun destroyWebViews() {
        closePopup()
        webView?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.stopLoading()
            view.destroy()
        }
        webView = null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val view = webView
        if (popup != null) {
            closePopup()
        } else if (view != null && view.canGoBack()) {
            view.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        fileCallback?.onReceiveValue(null)
        fileCallback = null
        destroyWebViews()
        super.onDestroy()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_SESSION_ID = "provider_session_id"
        const val EXTRA_LABEL = "provider_label"
        const val EXTRA_PROVIDER_ID = "provider_id"

        /**
         * Deletes one account session's isolated WebView profile
         * (its cookies/storage). Returns false when multi-profile
         * is unsupported or the profile does not exist. Never
         * touches any other account's profile.
         */
        fun deleteProfileData(profileName: String): Boolean =
            runCatching {
                if (!WebViewFeature.isFeatureSupported(
                        WebViewFeature.MULTI_PROFILE,
                    )
                ) {
                    // No isolated profile could have been created
                    // on this WebView; nothing to delete, and the
                    // row must not become undeletable.
                    return true
                }
                val store = ProfileStore.getInstance()
                if (profileName !in store.allProfileNames) {
                    true
                } else {
                    store.deleteProfile(profileName)
                }
            }.getOrDefault(false)

        /** Deletes the profile belonging to [sessionId], if any. */
        fun deleteProfileForSession(sessionId: String): Boolean {
            val name = runCatching {
                ProviderPresets.profileNameFor(sessionId)
            }.getOrNull() ?: return false
            return deleteProfileData(name)
        }

        /** True when isolated per-account profiles are available. */
        fun multiProfileSupported(): Boolean = runCatching {
            WebViewFeature.isFeatureSupported(
                WebViewFeature.MULTI_PROFILE,
            )
        }.getOrDefault(false)
    }
}
