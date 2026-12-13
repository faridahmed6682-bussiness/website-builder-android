package com.farid.websitebuilder.connectors

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatButton
import androidx.fragment.app.Fragment
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import com.farid.websitebuilder.net.Http
import okhttp3.Request
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * S10 — Connectors list UI (programmatic views; no layout XML, no Compose
 * dependency in this project).
 *
 * One tap connects / disconnects. PAT connectors open a password-style entry
 * dialog (GitHub tokens are verified against GET /user before saving; other
 * PATs are saved and honestly marked "যাচাই হয়নি" until a client checks
 * them). OAuth connectors open the provider sign-in in a Custom Tab (falling
 * back to the browser) with authorization-code + PKCE; the client id comes
 * from preferences ([ConnectorConfig]) and, until one is set, the card shows
 * an honest "কনফিগ দরকার" (config needed) state instead of pretending to work.
 *
 * The stored token is never displayed anywhere in this UI.
 */

class ConnectorsFragment : Fragment() {

    private lateinit var store: ConnectorStore
    private lateinit var config: ConnectorConfig

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        store = ConnectorStore(requireContext())
        config = ConnectorConfig(requireContext())
        return createConnectorsView(requireContext(), store, config, lifecycleScope)
    }

    /**
     * Call from the host activity when it receives the
     * `websitebuilder://oauth/<id>?code=…&state=…` deep link
     * (activity needs a matching intent-filter; see report).
     */
    fun handleOAuthCallback(uri: Uri) {
        // May be called before onCreateView or after detach; never crash
        // on requireContext()/lateinit for a redirect.
        val ctx = context?.applicationContext ?: return
        if (!::store.isInitialized) {
            store = ConnectorStore(ctx)
            config = ConnectorConfig(ctx)
        }
        lifecycleScope.launch {
            val result = ConnectorOAuth.handleCallback(ctx, store, config, uri)
            Toast.makeText(
                ctx,
                result.fold(
                    onSuccess = { "${it.name} সংযুক্ত হয়েছে ✓" },
                    onFailure = { "সংযোগ ব্যর্থ: ${it.message}" },
                ),
                Toast.LENGTH_LONG,
            ).show()
        }
    }
}

/** Build the connectors list view; re-renders itself on status changes. */
fun createConnectorsView(
    context: Context,
    store: ConnectorStore,
    config: ConnectorConfig,
    scope: LifecycleCoroutineScope,
): View {
    val list = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(context, 16), dp(context, 16), dp(context, 16), dp(context, 16))
    }
    val scroll = ScrollView(context).apply { addView(list) }

    fun render() {
        list.removeAllViews()
        list.addView(TextView(context).apply {
            text = "কানেক্টর"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
        })
        list.addView(TextView(context).apply {
            text = "যে সার্ভিসগুলো যুক্ত করবেন, এজেন্ট সেগুলো ব্যবহার করতে পারবে। " +
                "টোকেন এই ফোনেই এনক্রিপ্ট করে রাখা হয়, কোথাও দেখানো হয় না।"
            textSize = 13f
            setPadding(0, dp(context, 4), 0, dp(context, 12))
        })
        for (def in Connectors.ALL) {
            list.addView(connectorCard(context, def, store, config, scope, ::render))
        }
    }

    render()
    // Collect only while attached: createConnectorsView runs on every
    // onCreateView, and an uncancelled collector per recreation would
    // keep rendering detached view trees for the fragment's lifetime.
    var collectJob: Job? = null
    scroll.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            if (collectJob?.isActive == true) return
            collectJob = scope.launch { store.statuses.collect { render() } }
        }

        override fun onViewDetachedFromWindow(v: View) {
            collectJob?.cancel()
            collectJob = null
        }
    })
    return scroll
}

private fun connectorCard(
    context: Context,
    def: ConnectorDef,
    store: ConnectorStore,
    config: ConnectorConfig,
    scope: LifecycleCoroutineScope,
    rerender: () -> Unit,
): View {
    val status = store.status(def.id)
    val needsConfig = config.needsConfig(def)

    val card = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = dp(context, 12).toFloat()
            setStroke(dp(context, 1), Color.GRAY)
        }
        setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(context, 10) }
    }

    card.addView(TextView(context).apply {
        text = def.name
        textSize = 17f
        setTypeface(typeface, Typeface.BOLD)
    })
    card.addView(TextView(context).apply {
        text = def.descriptionBn
        textSize = 13f
    })
    card.addView(TextView(context).apply {
        text = statusLineBn(def, status, needsConfig)
        textSize = 13f
        setPadding(0, dp(context, 6), 0, dp(context, 8))
    })

    val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

    // An expired connection must offer reconnect (the status line says
    // "আবার যুক্ত করুন"), not only disconnect.
    fun connect() {
        when {
            needsConfig -> showClientIdDialog(context, def, config, rerender)
            def.isOAuth -> ConnectorOAuth.launch(context, def, store, config)
            else -> showPatDialog(context, def, store, scope)
        }
    }
    val mainButton = AppCompatButton(context).apply {
        text = when {
            status.expired -> "আবার যুক্ত করুন"
            status.connected -> "বিচ্ছিন্ন করুন"
            needsConfig -> "কনফিগ করুন"
            else -> "যুক্ত করুন"
        }
        setOnClickListener {
            if (status.connected && !status.expired) {
                confirmDisconnect(context, def, store)
            } else {
                connect()
            }
        }
    }
    row.addView(mainButton)
    if (status.expired) {
        row.addView(AppCompatButton(context).apply {
            text = "বিচ্ছিন্ন করুন"
            setOnClickListener { confirmDisconnect(context, def, store) }
        })
    }

    if (def.isOAuth && !status.connected && !needsConfig) {
        row.addView(AppCompatButton(context).apply {
            text = "Client ID বদলান"
            setOnClickListener { showClientIdDialog(context, def, config, rerender) }
        })
    }
    card.addView(row)
    return card
}

private fun statusLineBn(def: ConnectorDef, status: ConnectorStatus, needsConfig: Boolean): String = when {
    status.connected && status.expired ->
        "⚠ সংযোগের মেয়াদ শেষ — আবার যুক্ত করুন"
    status.connected -> buildString {
        append("✓ যুক্ত আছে")
        status.accountLabel?.let { append(" ($it)") }
        if (!status.verified) append(" — টোকেন এখনো যাচাই হয়নি")
    }
    needsConfig ->
        "⚙ কনফিগ দরকার: আগে OAuth Client ID বসাতে হবে, তারপর সাইন-ইন করা যাবে"
    def.isOAuth -> "যুক্ত নয় — সাইন-ইন করে যুক্ত করুন"
    else -> "যুক্ত নয় — টোকেন দিয়ে যুক্ত করুন"
}

private fun confirmDisconnect(context: Context, def: ConnectorDef, store: ConnectorStore) {
    AlertDialog.Builder(context)
        .setTitle("${def.name} বিচ্ছিন্ন করবেন?")
        .setMessage("সংরক্ষিত টোকেন এই ফোন থেকে মুছে যাবে। আবার যুক্ত করতে নতুন করে টোকেন/সাইন-ইন লাগবে।")
        .setPositiveButton("বিচ্ছিন্ন করুন") { _, _ ->
            store.disconnect(def.id)
            Toast.makeText(context, "${def.name} বিচ্ছিন্ন হয়েছে", Toast.LENGTH_SHORT).show()
        }
        .setNegativeButton("বাতিল", null)
        .show()
}

private fun showPatDialog(
    context: Context,
    def: ConnectorDef,
    store: ConnectorStore,
    scope: LifecycleCoroutineScope,
) {
    val input = EditText(context).apply {
        hint = "টোকেন পেস্ট করুন"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        // A token must never be offered to autofill/password managers.
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        setSingleLine(true)
    }
    val container = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(context, 20), dp(context, 8), dp(context, 20), 0)
        addView(TextView(context).apply {
            text = def.tokenHelpBn + "\n\nপ্রয়োজনীয় অনুমতি: " + def.scopes.joinToString(", ")
            textSize = 13f
        })
        addView(input)
        def.tokenHelpUrl?.let { url ->
            addView(AppCompatButton(context).apply {
                text = "টোকেন বানানোর পেজ খুলুন"
                gravity = Gravity.START
                setOnClickListener { openUrl(context, url) }
            })
        }
    }

    AlertDialog.Builder(context)
        .setTitle("${def.name} যুক্ত করুন")
        .setView(container)
        .setPositiveButton("যুক্ত করুন") { _, _ ->
            val token = input.text?.toString()?.trim().orEmpty()
            input.text?.clear()
            if (token.isEmpty()) {
                Toast.makeText(context, "টোকেন খালি — কিছু পেস্ট করুন", Toast.LENGTH_SHORT).show()
                return@setPositiveButton
            }
            scope.launch {
                try {
                    if (def.id == Connectors.GITHUB.id) {
                        // Verify before saving; a bad token is never stored.
                        val user = GitHubClient(tokenProvider = { token }).me()
                        store.saveToken(def.id, token, accountLabel = user.login, verified = true)
                        toast(context, "GitHub যুক্ত হয়েছে ✓ (${user.login})")
                    } else {
                        store.saveToken(def.id, token, verified = false)
                        toast(context, "${def.name} যুক্ত হয়েছে (টোকেন যাচাই হয়নি)")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    toast(context, "যুক্ত করা যায়নি: ${e.message}")
                }
            }
        }
        .setNegativeButton("বাতিল", null)
        .show()
}

private fun showClientIdDialog(
    context: Context,
    def: ConnectorDef,
    config: ConnectorConfig,
    rerender: () -> Unit,
) {
    val input = EditText(context).apply {
        hint = "OAuth Client ID"
        setText(config.clientId(def.id).orEmpty())
        setSingleLine(true)
    }
    val container = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(context, 20), dp(context, 8), dp(context, 20), 0)
        addView(TextView(context).apply {
            text = def.tokenHelpBn +
                "\n\nRedirect URI হিসেবে বসান: ${def.redirectUri}" +
                "\nClient Secret এখানে লাগবে না, দেবেনও না।"
            textSize = 13f
        })
        addView(input)
        def.tokenHelpUrl?.let { url ->
            addView(AppCompatButton(context).apply {
                text = "Client ID বানানোর পেজ খুলুন"
                gravity = Gravity.START
                setOnClickListener { openUrl(context, url) }
            })
        }
    }

    AlertDialog.Builder(context)
        .setTitle("${def.name} — কনফিগ")
        .setView(container)
        .setPositiveButton("সংরক্ষণ করুন") { _, _ ->
            config.setClientId(def.id, input.text?.toString())
            rerender()
            Toast.makeText(
                context,
                if (config.clientId(def.id) == null) "Client ID মোছা হয়েছে"
                else "Client ID সংরক্ষিত — এখন যুক্ত করুন চাপুন",
                Toast.LENGTH_SHORT,
            ).show()
        }
        .setNegativeButton("বাতিল", null)
        .show()
}

private fun openUrl(context: Context, url: String) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "ব্রাউজার পাওয়া যায়নি", Toast.LENGTH_SHORT).show()
    }
}

private fun toast(context: Context, message: String) =
    Toast.makeText(context, message, Toast.LENGTH_LONG).show()

private fun dp(context: Context, value: Int): Int =
    (value * context.resources.displayMetrics.density).toInt()

/**
 * OAuth 2.0 authorization-code + PKCE flow (public client, no secret).
 *
 * [launch] opens the provider sign-in in a Custom Tab when a supporting
 * browser is present, otherwise the default browser. Note: this project has
 * no androidx.browser dependency, so the Custom Tab is requested via the
 * well-known intent extras; adding `androidx.browser:browser` and switching
 * to CustomTabsIntent is a drop-in improvement.
 *
 * The provider redirects to `websitebuilder://oauth/<connectorId>`; the host
 * activity must declare that intent-filter and forward the URI to
 * [handleCallback] (or [ConnectorsFragment.handleOAuthCallback]).
 */
object ConnectorOAuth {

    private val http get() = Http.standard

    fun launch(context: Context, def: ConnectorDef, store: ConnectorStore, config: ConnectorConfig) {
        val clientId = config.clientId(def.id)
        val endpoint = def.authorizationEndpoint
        if (clientId == null || endpoint == null || !Http.isAllowedUrl(endpoint)) {
            // Honest state, never a dead button.
            Toast.makeText(context, "আগে Client ID কনফিগ করুন", Toast.LENGTH_LONG).show()
            return
        }
        val state = randomUrlSafe(24)
        val verifier = randomUrlSafe(48)
        store.saveOAuthHandshake(def.id, state, verifier)

        val uri = Uri.parse(endpoint).buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", def.redirectUri)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", def.scopes.joinToString(" "))
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", pkceChallenge(verifier))
            .appendQueryParameter("code_challenge_method", "S256")
            .apply {
                if (def.id.startsWith("google") || def.id == Connectors.GMAIL.id) {
                    // Ask Google for a refresh token so the connection lasts.
                    appendQueryParameter("access_type", "offline")
                    appendQueryParameter("prompt", "consent")
                }
            }
            .build()

        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            // Request a Custom Tab (see class doc); harmless if unsupported.
            putExtra("android.support.customtabs.extra.TITLE_VISIBILITY", 1)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, "ব্রাউজার পাওয়া যায়নি", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Exchange the authorization code from the redirect URI for tokens and
     * store them encrypted. Verifies the state nonce (CSRF) first.
     * Some providers (e.g. Facebook) may require a client secret for this
     * exchange — that secret must never ship in the app, so such a failure
     * is reported honestly instead of worked around.
     */
    suspend fun handleCallback(
        context: Context,
        store: ConnectorStore,
        config: ConnectorConfig,
        uri: Uri,
    ): Result<ConnectorDef> = withContext(Dispatchers.IO) {
        try {
            val connectorId = uri.lastPathSegment
                ?: throw IllegalArgumentException("Redirect URI-তে connector id নেই")
            val def = Connectors.byId(connectorId)
                ?: throw IllegalArgumentException("অজানা connector: $connectorId")
            // Consume the handshake FIRST, whatever this redirect carries:
            // it is single-use, and leaving it pending after an error/cancel
            // would keep the state+verifier valid for a later injected code.
            val (expectedState, verifier) = store.consumeOAuthHandshake(def.id)
                ?: throw IllegalStateException("চলমান সাইন-ইন পাওয়া যায়নি — আবার চেষ্টা করুন")
            uri.getQueryParameter("error")?.let {
                throw IllegalStateException("সাইন-ইন বাতিল/ব্যর্থ: $it")
            }
            val code = uri.getQueryParameter("code")
                ?: throw IllegalStateException("Redirect-এ authorization code নেই")
            val givenState = uri.getQueryParameter("state").orEmpty()
            require(
                MessageDigest.isEqual(
                    givenState.toByteArray(Charsets.UTF_8),
                    expectedState.toByteArray(Charsets.UTF_8),
                ),
            ) {
                "State মেলেনি — নিরাপত্তার জন্য বাতিল করা হলো"
            }
            val clientId = config.clientId(def.id)
                ?: throw IllegalStateException("Client ID কনফিগ করা নেই")
            val tokenEndpoint = def.tokenEndpoint
                ?.takeIf { Http.isAllowedUrl(it) }
                ?: throw IllegalStateException("${def.name}-এর token endpoint নেই")

            val form = FormBody.Builder()
                .add("client_id", clientId)
                .add("code", code)
                .add("redirect_uri", def.redirectUri)
                .add("grant_type", "authorization_code")
                .add("code_verifier", verifier)
                .build()
            val request = Request.Builder().url(tokenEndpoint).post(form).build()
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                val json = runCatching { MiniJson.parse(text).asObjectOrNull() }.getOrNull()
                if (!response.isSuccessful) {
                    val err = json?.str("error_description") ?: json?.str("error")
                    throw IllegalStateException(
                        "Token নেওয়া যায়নি (HTTP ${response.code})" +
                            (err?.let { ": $it" } ?: "") +
                            " — এই provider-এ client secret লাগলে অ্যাপে তা রাখা যাবে না",
                    )
                }
                val accessToken = json?.str("access_token")
                    ?: throw IllegalStateException("Token response-এ access_token নেই")
                val expiresInSec = json.long("expires_in") ?: 0L
                store.saveToken(
                    connectorId = def.id,
                    token = accessToken,
                    verified = true,
                    expiresAtEpochMs = if (expiresInSec > 0) {
                        System.currentTimeMillis() + expiresInSec * 1000
                    } else {
                        0L
                    },
                    refreshToken = json.str("refresh_token"),
                )
            }
            Result.success(def)
        } catch (e: CancellationException) {
            // Never swallow cancellation (runCatching would): a cancelled
            // exchange must not go on to save a token.
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun randomUrlSafe(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun pkceChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }
}
