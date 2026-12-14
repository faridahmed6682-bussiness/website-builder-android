package com.farid.websitebuilder.connectors

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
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
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import com.farid.websitebuilder.R
import com.farid.websitebuilder.net.Http
import okhttp3.Request
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.security.SecureRandom
import java.util.Base64

/**
 * S10 — Connectors list UI (programmatic views; no layout XML, no Compose
 * dependency in this project).
 *
 * One tap connects / disconnects. GitHub connects one-click via the OAuth
 * device flow ([GitHubOAuth]: show a short code, open github.com/login/device,
 * poll — needs a one-time OAuth App Client ID with Device Flow enabled),
 * with a PAT paste fallback; either credential is verified against
 * GET /user and stored encrypted, never displayed. Google connectors open
 * the provider sign-in in the system browser (this project has no
 * androidx.browser/Custom Tabs dependency — the doc must not claim
 * otherwise, pass-2 L2) with authorization-code + PKCE, and are marked
 * verified only after a real read-only API call answers (pass-2 H1).
 * Connectors with no working consumer/exchange yet (Facebook, the PAT
 * services) show an honest "এখনো আসছে" state and never start a flow
 * that cannot succeed; WhatsApp is a wa.me share shortcut only.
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
     * OAuth redirect deep link (`websitebuilder://oauth/<id>?code=…` for
     * non-Google providers; Google uses the reversed-client-ID scheme,
     * see [ConnectorDef.redirectUriFor])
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
                // Pass-4 L1: one shared mapping with MainActivity.
                connectorOAuthResultToastBn(result),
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

    // One-time explanation when a corrupted keyset wiped stored tokens
    // (pass-2 M6) instead of silently showing everything disconnected.
    if (ConnectorStore.consumeWipeNotice(context)) {
        Toast.makeText(
            context,
            "সংরক্ষিত সংযোগগুলো পড়া যায়নি বলে মুছে গেছে — দরকারি সার্ভিস আবার যুক্ত করুন।",
            Toast.LENGTH_LONG,
        ).show()
    }

    fun render() {
        // Pass-4 M7: a Client-ID change interrupted after save()
        // (rotation/process death) left a pending-disconnect
        // marker; replay it before showing possibly-stranded
        // "connected" cards.
        maybeReplayPendingDisconnect(context, store, config, scope, ::render)
        list.removeAllViews()
        list.addView(TextView(context).apply {
            text = "কানেক্টর"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
        })
        list.addView(TextView(context).apply {
            text = "যুক্ত ও যাচাই হওয়া সার্ভিসগুলো এজেন্ট ব্যবহার করতে পারবে। " +
                "টোকেন এই ফোনেই এনক্রিপ্ট করে রাখা হয়, কোথাও দেখানো হয় না। " +
                GOOGLE_CONTENT_DISCLOSURE_BN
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

// Pass-5 L5: in-flight state keyed by connector id OUTSIDE the
// view tree. Every status emission rebuilds all cards, so a
// per-button isEnabled guard was defeated by its enabled twin;
// these survive rerender and are checked in click handlers and
// reflected at render.
private val connectorUiInFlight: MutableSet<String> =
    ConcurrentHashMap.newKeySet()
private val connectorDialogLastOpenedAt =
    ConcurrentHashMap<String, Long>()

/** Acquire an async-action slot; false when already running. Pure-ish. */
internal fun tryAcquireConnectorUiAction(
    inFlight: MutableSet<String>,
    key: String,
): Boolean = inFlight.add(key)

/**
 * Dialog-open guard (pass-5 L5): rapid taps / rerender twins must
 * not stack duplicate dialogs. Returns true (and records [nowMs])
 * when the dialog may open. Pure; unit-tested.
 */
internal fun connectorDialogMayOpen(
    lastOpenedAt: MutableMap<String, Long>,
    key: String,
    nowMs: Long,
    windowMs: Long = 1_500L,
): Boolean {
    val previous = lastOpenedAt[key]
    if (previous != null && nowMs - previous < windowMs) return false
    lastOpenedAt[key] = nowMs
    return true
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
            // Themed surface + outline (light/dark twins in
            // res/values*/colors.xml); Color.GRAY was the one
            // hard-coded colour left in the UI and clashed with
            // both palettes.
            setColor(ContextCompat.getColor(context, R.color.surface))
            setStroke(
                dp(context, 1),
                ContextCompat.getColor(context, R.color.outline_variant),
            )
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
    val isGitHub = def.id == Connectors.GITHUB.id
    val gitHubClientIdSet = isGitHub && config.clientId(def.id) != null
    // Pass-2 M2: the three Google connectors can silently be three
    // different accounts; warn when known labels disagree.
    val googleAccountMismatch = def.isGoogle && status.connected &&
        !status.accountLabel.isNullOrBlank() &&
        ConnectorDef.GOOGLE_IDS.any { otherId ->
            val other = store.status(otherId)
            otherId != def.id && other.connected &&
                !other.accountLabel.isNullOrBlank() &&
                other.accountLabel != status.accountLabel
        }
    card.addView(TextView(context).apply {
        text = statusLineBn(
            def, status, needsConfig, gitHubClientIdSet, googleAccountMismatch,
        )
        textSize = 13f
        setPadding(0, dp(context, 6), 0, dp(context, 8))
    })
    if (isGitHub && status.connected) {
        // Pass-5 M1/L6: granted scopes are visible on the card —
        // or honestly "unknown" (legacy credential / fine-grained
        // PAT), with re-verify offered below to learn them. Scope
        // strings are one-lined (pass-5 L2).
        card.addView(TextView(context).apply {
            text = if (status.grantedScopes.isEmpty()) {
                "অনুমতি: অজানা — আবার যাচাই করে জানুন"
            } else {
                "অনুমতি: " + status.grantedScopes.joinToString(", ") {
                    oneLineGitHubText(it, 60)
                }
            }
            textSize = 12f
            setPadding(0, 0, 0, dp(context, 8))
        })
    }
    if (def.isGoogle) {
        // Pass-3 M4: content leaves the phone to the model provider.
        card.addView(TextView(context).apply {
            text = GOOGLE_CONTENT_DISCLOSURE_BN
            textSize = 12f
            setPadding(0, 0, 0, dp(context, 8))
        })
    }
    // Pass-3 L6: legacy credentials must not sit silently.
    // Pass-5 M1: GitHub excess scopes warn INCLUDING workflow,
    // unless the persisted opt-in flag says the workflow grant
    // was deliberate — a legacy grant was previously invisible.
    val legacyExcess = if ((def.isGoogle || isGitHub) && status.connected) {
        if (isGitHub) {
            gitHubLegacyExcessScopes(
                status.grantedScopes,
                status.gitHubWorkflowOptIn,
            )
        } else {
            excessGrantedScopes(def, status.grantedScopes)
        }
    } else {
        emptyList()
    }
    val legacyNotice = when {
        legacyExcess.isNotEmpty() && isGitHub ->
            "⚠ পুরনো বেশি অনুমতির সংযোগ (" +
                legacyExcess.joinToString(", ") {
                    oneLineGitHubText(it.substringAfterLast('/'), 60)
                } +
                ") — নিরাপত্তার জন্য বিচ্ছিন্ন করে আবার যুক্ত করুন; " +
                "সাধারণ কাজে repo, read:user-ই যথেষ্ট।"
        legacyExcess.isNotEmpty() ->
            "⚠ পুরনো বেশি অনুমতির সংযোগ (" +
                legacyExcess.joinToString(", ") {
                    oneLineGitHubText(it.substringAfterLast('/'), 60)
                } +
                ") — নিরাপত্তার জন্য বিচ্ছিন্ন করে আবার যুক্ত করুন, এখন শুধু পড়ার অনুমতি লাগবে।"
        status.connected && !def.available ->
            "⚠ পুরনো টোকেন সংরক্ষিত আছে, কিন্তু এই সার্ভিসের টুল এখনো আসেনি — " +
                "ব্যবহার হয় না; বিচ্ছিন্ন করে মুছে ফেলাই ভালো।"
        def.isGoogle && config.hasConflictingLegacyGoogleClientIds() ->
            "⚠ পুরনো আলাদা আলাদা Google Client ID পাওয়া গেছে — একটি shared " +
                "Client ID সংরক্ষণ করুন, না হলে কোনো সংযোগ কাজ নাও করতে পারে।"
        else -> null
    }
    if (legacyNotice != null) {
        card.addView(TextView(context).apply {
            text = legacyNotice
            textSize = 12f
            setPadding(0, 0, 0, dp(context, 8))
        })
    }

    // Pass-4 M3: buttons wrap two-per-row with weights below; a
    // single wrap_content row clipped the third button (Client ID
    // editing) off a 360dp screen.
    val buttons = mutableListOf<AppCompatButton>()

    // An expired connection must offer reconnect (the status line says
    // "আবার যুক্ত করুন"), not only disconnect.
    fun connect() {
        if (!connectorDialogMayOpen(
                connectorDialogLastOpenedAt, "connect:" + def.id,
                System.currentTimeMillis(),
            )
        ) {
            return
        }
        when {
            // No consumer/exchange yet: explain, never start a doomed
            // flow or store a dead token (pass-2 H1/H3).
            !def.available -> showUnavailableDialog(context, def)
            def.isShareOnly -> showWhatsAppShareDialog(context, def)
            // GitHub one-click: device flow when a Client ID exists;
            // otherwise explain the one-time setup, PAT still offered.
            isGitHub && gitHubClientIdSet ->
                showGitHubDeviceFlow(context, store, config, scope)
            isGitHub ->
                showGitHubConnectOptions(context, def, store, config, scope, rerender)
            needsConfig -> showClientIdDialog(context, def, store, config, scope, rerender)
            def.isOAuth -> ConnectorOAuth.launch(context, def, store, config)
            else -> showPatDialog(context, def, store, config, scope)
        }
    }
    // Expired but refreshable (Google): the next API call renews the
    // access token silently — do not force a reconnect for that.
    val needsReconnect = status.expired && !status.expiredButRefreshable
    val mainButton = AppCompatButton(context).apply {
        text = when {
            // A legacy stored token on a now-unavailable connector can
            // still be disconnected; it just cannot be (re)connected.
            status.connected && !needsReconnect -> "বিচ্ছিন্ন করুন"
            !def.available -> "এখনো আসছে"
            def.isShareOnly -> "WhatsApp-এ পাঠান"
            needsReconnect -> "আবার যুক্ত করুন"
            isGitHub -> "এক ক্লিকে যুক্ত করুন"
            needsConfig -> "কনফিগ করুন"
            else -> "যুক্ত করুন"
        }
        setOnClickListener {
            if (status.connected && !needsReconnect) {
                confirmDisconnect(context, def, store, config, scope, this, rerender)
            } else {
                connect()
            }
        }
        // Reflect out-of-tree in-flight state (pass-5 L5).
        isEnabled = "disconnect:" + def.id !in connectorUiInFlight &&
            "pat-save:" + def.id !in connectorUiInFlight &&
            !(isGitHub && "device-flow" in connectorUiInFlight)
    }
    buttons.add(mainButton)
    if (needsReconnect && status.connected) {
        buttons.add(AppCompatButton(context).apply {
            text = "বিচ্ছিন্ন করুন"
            isEnabled = "disconnect:" + def.id !in connectorUiInFlight
            setOnClickListener {
                confirmDisconnect(context, def, store, config, scope, this, rerender)
            }
        })
    }
    // Pass-3 M5/L5 recovery: connected-but-unverified (verify failed,
    // or a sibling revoke may have killed this grant) can re-verify
    // without disconnecting; tools stay unadvertised until it passes.
    if (def.isGoogle && status.connected && !status.verified && !needsReconnect) {
        buttons.add(AppCompatButton(context).apply {
            text = "আবার যাচাই করুন"
            // Pass-5 L5 (ui-rest): in-flight guard outside the
            // view tree; a rerender twin must not start a second
            // verify coroutine.
            isEnabled = "verify:" + def.id !in connectorUiInFlight
            setOnClickListener {
                if (!tryAcquireConnectorUiAction(
                        connectorUiInFlight, "verify:" + def.id,
                    )
                ) {
                    return@setOnClickListener
                }
                isEnabled = false
                // Pass-5 M3: capture the generation BEFORE the
                // network verify, like the callback path — a
                // disconnect+reconnect (different account) during
                // the verify must not get the old account's label
                // or failure reason written onto it.
                val generation = store.generation(def.id)
                scope.launch {
                    try {
                        val label = GoogleApiClient(context).verify(def)
                        when {
                            store.markVerified(def.id, label, generation) ->
                                toast(context, def.name + " যাচাই হয়েছে ✓")
                            !generationStillCurrent(
                                generation, store.generation(def.id),
                            ) -> toast(
                                context,
                                def.name + "-এর সংযোগ বদলে গেছে — কার্ড থেকে অবস্থা দেখুন",
                            )
                            else -> toast(
                                context,
                                def.name + " যাচাই সংরক্ষণ করা যায়নি — আবার চেষ্টা করুন",
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val reason = e.message ?: "যাচাই করা যায়নি"
                        if (store.markUnverified(def.id, reason, generation)) {
                            toast(context, def.name + " যাচাই হয়নি — " + reason)
                        } else {
                            toast(
                                context,
                                def.name + "-এর সংযোগ বদলে গেছে — কার্ড থেকে অবস্থা দেখুন",
                            )
                        }
                    } finally {
                        connectorUiInFlight.remove("verify:" + def.id)
                        rerender()
                    }
                }
            }
        })
    }

    // GitHub re-verify without disconnecting: unverified, scopes
    // unknown (pass-5 M1 — learn them before any opt-in), or
    // expired-but-refreshable (pass-5 M8 — refresh may now fail
    // permanently and the card must not dead-end).
    if (isGitHub && status.connected && !needsReconnect &&
        (!status.verified || status.grantedScopes.isEmpty() ||
            status.expiredButRefreshable)
    ) {
        buttons.add(AppCompatButton(context).apply {
            text = "আবার যাচাই করুন"
            isEnabled = "verify:" + def.id !in connectorUiInFlight
            setOnClickListener {
                if (!tryAcquireConnectorUiAction(
                        connectorUiInFlight, "verify:" + def.id,
                    )
                ) {
                    return@setOnClickListener
                }
                isEnabled = false
                scope.launch {
                    try {
                        val verified = GitHubOAuth(context, store, config)
                            .reverify()
                        toast(
                            context,
                            "GitHub যাচাই হয়েছে ✓" +
                                (verified.accountLabel?.let { " (" + oneLineGitHubText(it, 100) + ")" }
                                    ?: ""),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        toast(
                            context,
                            "GitHub যাচাই হয়নি — " + oneLineGitHubText(
                                e.message ?: "যাচাই করা যায়নি", 300,
                            ),
                        )
                    } finally {
                        connectorUiInFlight.remove("verify:" + def.id)
                        rerender()
                    }
                }
            }
        })
    }
    // Workflow scope opt-in: only with a Client ID (device flow)
    // and only while not already granted. Dialog first — this
    // scope can push CI workflow files that run with Actions
    // secrets, so it is never part of the default connect.
    // Pass-5 M1/M8: never offer opt-in while disconnected,
    // unverified, expired, or while granted scopes are UNKNOWN
    // (a fine-grained PAT may already hold Workflows R/W;
    // accepting would silently replace it with an OAuth token).
    if (workflowOptInVisible(isGitHub, gitHubClientIdSet, status.grantedScopes) &&
        status.connected && status.verified && !status.expired &&
        status.grantedScopes.isNotEmpty()
    ) {
        buttons.add(AppCompatButton(context).apply {
            // Shorter label: the long one ellipsised at 360dp (L4).
            text = "Workflow যোগ করুন"
            setOnClickListener {
                if (!connectorDialogMayOpen(
                        connectorDialogLastOpenedAt, "workflow:" + def.id,
                        System.currentTimeMillis(),
                    )
                ) {
                    return@setOnClickListener
                }
                AlertDialog.Builder(context)
                    .setTitle("Workflow অনুমতি যোগ করবেন?")
                    .setMessage(
                        "এই অনুমতি (workflow scope) থাকলে টোকেন দিয়ে " +
                            "CI workflow ফাইল (.github/workflows) পুশ " +
                            "করা যায় — সেই workflow Actions secrets " +
                            "নিয়ে চলতে পারে। শুধু workflow ফাইল " +
                            "পুশ/বদলাতে চাইলে যোগ করুন; সাধারণ " +
                            "repo কাজে লাগে না।" +
                            if (status.connected) {
                                // Pass-5 L4: say plainly that the
                                // current credential — a PAT
                                // included — is replaced by a broad
                                // OAuth token.
                                "\n\nআবার সাইন-ইন হবে এবং বর্তমান " +
                                    "সংযোগটি (টোকেন/PAT থাকলে সেটিসহ) " +
                                    "বদলে repo, read:user, workflow " +
                                    "অনুমতির OAuth টোকেন বসবে। " +
                                    "ভিন্ন GitHub অ্যাকাউন্টে সাইন-ইন " +
                                    "করলে সংযোগ সেই অ্যাকাউন্টের হয়ে যাবে।"
                            } else {
                                ""
                            },
                    )
                    .setPositiveButton("যোগ করুন") { _, _ ->
                        showGitHubDeviceFlow(
                            context, store, config, scope,
                            scopes = GitHubOAuth.WORKFLOW_SCOPES,
                        )
                    }
                    .setNegativeButton("বাতিল", null)
                    .show()
            }
        })
    }

    // Always offer Client ID editing for OAuth connectors, connected
    // or not (pass-2 M3: hiding it trapped users with a wrong id).
    // Changing it while connected asks to disconnect first.
    if (def.isOAuth && def.available) {
        buttons.add(AppCompatButton(context).apply {
            text = if (needsConfig) "Client ID বসান" else "Client ID বদলান"
            setOnClickListener {
                showClientIdDialog(context, def, store, config, scope, rerender)
            }
        })
    }
    if (isGitHub && status.connected && status.expiredButRefreshable) {
        // Pass-5 M8: expired-but-refreshable must not dead-end at
        // Disconnect when refresh permanently fails — reconnect
        // and PAT fallback stay one tap away.
        buttons.add(AppCompatButton(context).apply {
            text = "আবার যুক্ত করুন"
            setOnClickListener { connect() }
        })
        buttons.add(AppCompatButton(context).apply {
            text = "টোকেন দিয়ে"
            setOnClickListener { showPatDialog(context, def, store, config, scope) }
        })
    }
    if (isGitHub && (!status.connected || needsReconnect)) {
        // Fallbacks stay one tap away: PAT paste, and the one-time
        // OAuth App Client ID that enables the one-click flow.
        buttons.add(AppCompatButton(context).apply {
            text = "টোকেন দিয়ে"
            setOnClickListener { showPatDialog(context, def, store, config, scope) }
        })
        buttons.add(AppCompatButton(context).apply {
            text = if (gitHubClientIdSet) "Client ID বদলান" else "Client ID বসান"
            setOnClickListener {
                showClientIdDialog(context, def, store, config, scope, rerender)
            }
        })
    }
    for (chunk in buttons.chunked(2)) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        for ((index, button) in chunk.withIndex()) {
            button.maxLines = 1
            button.ellipsize = TextUtils.TruncateAt.END
            button.minHeight = dp(context, 48)
            row.addView(
                button,
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ).apply {
                    if (index > 0) marginStart = dp(context, 8)
                    topMargin = dp(context, 4)
                },
            )
        }
        card.addView(row)
    }
    return card
}

/**
 * Workflow opt-in button visibility (pass-5 L11): GitHub only,
 * device-flow Client ID present, scope not already granted.
 * Pure; unit-tested.
 */
internal fun workflowOptInVisible(
    isGitHub: Boolean,
    clientIdSet: Boolean,
    grantedScopes: List<String>,
): Boolean = isGitHub && clientIdSet && "workflow" !in grantedScopes

internal fun statusLineBn(
    def: ConnectorDef,
    status: ConnectorStatus,
    needsConfig: Boolean,
    gitHubClientIdSet: Boolean = false,
    googleAccountMismatch: Boolean = false,
): String = when {
    def.isShareOnly ->
        "শর্টকাট মাত্র — WhatsApp খুলে নিজে পাঠাতে হবে; বার্তা গ্রহণ/এজেন্ট চ্যানেল নেই"
    status.expiredButRefreshable -> buildString {
        append("✓ যুক্ত আছে — টোকেনের মেয়াদ শেষ হলে নিজে থেকে নবায়ন হবে")
        status.accountLabel?.let {
            append(" (").append(oneLineGitHubText(it, 100)).append(")")
        }
        if (!status.verified) {
            append(" — ⚠ যাচাই হয়নি")
            status.verifyErrorBn?.let {
                append(": ").append(oneLineGitHubText(it, 300))
            }
            append(" (এজেন্ট টুল বন্ধ আছে)")
        }
        if ("workflow" in status.grantedScopes) {
            append(" — ⚠ workflow অনুমতি দেওয়া আছে")
        }
        if (googleAccountMismatch) append(" — ⚠ অন্য Google সংযোগে ভিন্ন অ্যাকাউন্ট")
    }
    status.connected && status.expired ->
        "⚠ সংযোগের মেয়াদ শেষ — আবার যুক্ত করুন"
    status.connected -> buildString {
        append("✓ যুক্ত আছে")
        if (!status.accountLabel.isNullOrBlank()) {
            append(" (")
                .append(oneLineGitHubText(status.accountLabel, 100))
                .append(")")
        } else if (def.id == Connectors.GOOGLE_DRIVE.id) {
            // drive.file exposes no identity (pass-3 L5): say so instead
            // of implying the account is known/matching.
            append(" (অ্যাকাউন্ট অজানা — Drive এই অনুমতিতে অ্যাকাউন্ট দেখায় না)")
        }
        if (!status.verified) {
            append(" — ⚠ টোকেন যাচাই হয়নি")
            status.verifyErrorBn?.let {
                append(": ").append(oneLineGitHubText(it, 300))
            }
            if (def.isGoogle || def.id == Connectors.GITHUB.id) {
                append(" (এজেন্ট টুল বন্ধ আছে)")
            }
        }
        if (!def.available) append(" — এই সার্ভিসের টুল এখনো আসেনি")
        // Pass-5 L4: a granted workflow scope must stay visible;
        // it is excluded from the excess-scope warning by design,
        // so without this badge it persisted invisibly.
        if ("workflow" in status.grantedScopes) {
            append(" — ⚠ workflow অনুমতি দেওয়া আছে")
        }
        if (googleAccountMismatch) append(" — ⚠ অন্য Google সংযোগে ভিন্ন অ্যাকাউন্ট")
    }
    !def.available -> "⏳ " + def.unavailableReasonBn
    needsConfig ->
        "⚙ কনফিগ দরকার: আগে OAuth Client ID বসাতে হবে, তারপর সাইন-ইন করা যাবে"
    def.id == Connectors.GITHUB.id && gitHubClientIdSet ->
        "যুক্ত নয় — এক ক্লিকে GitHub সাইন-ইন করে যুক্ত করুন"
    def.id == Connectors.GITHUB.id ->
        "যুক্ত নয় — এক ক্লিকের জন্য একবার Client ID লাগবে, অথবা টোকেন দিয়ে এখনই যুক্ত করুন"
    def.isOAuth -> "যুক্ত নয় — সাইন-ইন করে যুক্ত করুন"
    else -> "যুক্ত নয় — টোকেন দিয়ে যুক্ত করুন"
}

/** Honest unavailable state: reason + what is needed, no dead flow. */
private fun showUnavailableDialog(context: Context, def: ConnectorDef) {
    AlertDialog.Builder(context)
        .setTitle(def.name + " — এখনো আসছে")
        .setMessage(def.unavailableReasonBn + "\n\n" + def.tokenHelpBn)
        .setPositiveButton("বুঝেছি", null)
        .show()
}

/**
 * WhatsApp stopgap (pass-2 WhatsApp gap, option c): collect an optional
 * number + message and hand off to WhatsApp via wa.me. Nothing is
 * stored, nothing is received, and the copy says so plainly.
 */
private fun showWhatsAppShareDialog(context: Context, def: ConnectorDef) {
    val phoneInput = EditText(context).apply {
        hint = "নম্বর (দেশের কোডসহ, যেমন +8801…; খালি রাখলে WhatsApp জিজ্ঞেস করবে)"
        inputType = InputType.TYPE_CLASS_PHONE
        setSingleLine(true)
    }
    val messageInput = EditText(context).apply {
        hint = "বার্তা লিখুন"
        inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        minLines = 3
    }
    val container = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(context, 20), dp(context, 8), dp(context, 20), 0)
        addView(TextView(context).apply {
            text = def.tokenHelpBn
            textSize = 13f
        })
        addView(phoneInput)
        addView(messageInput)
    }
    AlertDialog.Builder(context)
        .setTitle("WhatsApp-এ পাঠান")
        .setView(container)
        .setPositiveButton("WhatsApp খুলুন") { _, _ ->
            val url = whatsAppShareUrl(
                phoneInput.text?.toString(),
                messageInput.text?.toString().orEmpty(),
            )
            if (url == null) {
                toast(context, "নম্বর/বার্তা ঠিক নেই — দেশের কোডসহ নম্বর (01 দিয়ে শুরু নয়) অথবা বার্তা দিন")
            } else {
                openUrl(context, url)
            }
        }
        .setNegativeButton("বাতিল", null)
        .show()
}


/** GitHub with no Client ID yet: explain the one-time setup, offer PAT now. */
private fun showGitHubConnectOptions(
    context: Context,
    def: ConnectorDef,
    store: ConnectorStore,
    config: ConnectorConfig,
    scope: LifecycleCoroutineScope,
    rerender: () -> Unit,
) {
    AlertDialog.Builder(context)
        .setTitle("GitHub যুক্ত করুন")
        .setMessage(
            "এক ক্লিকে সাইন-ইন করে যুক্ত করতে একবার GitHub OAuth App-এর " +
                "Client ID বসাতে হবে (Device Flow চালু করে)। তারপর থেকে " +
                "শুধু কোড দেখে অনুমতি দিলেই যুক্ত হবে।\n\n" +
                "অথবা এখনই Personal Access Token দিয়ে যুক্ত করতে পারেন।",
        )
        .setPositiveButton("Client ID বসান") { _, _ ->
            showClientIdDialog(context, def, store, config, scope, rerender)
        }
        .setNeutralButton("টোকেন দিয়ে যুক্ত করুন") { _, _ ->
            showPatDialog(context, def, store, config, scope)
        }
        .setNegativeButton("বাতিল", null)
        .show()
}

/**
 * One-click GitHub connect (device flow): request a user code, show it
 * big, open GitHub's device page, and poll until the user approves.
 * Cancelling the dialog cancels the poll; the token is stored encrypted
 * by [GitHubOAuth] and never shown here.
 */
private fun showGitHubDeviceFlow(
    context: Context,
    store: ConnectorStore,
    config: ConnectorConfig,
    scope: LifecycleCoroutineScope,
    scopes: List<String> = GitHubOAuth.DEFAULT_SCOPES,
) {
    // Pass-5 L5: one device-flow dialog/poll at a time, guarded
    // outside the view tree (rerender twins cannot stack polls
    // that supersede each other with error toasts).
    if (!tryAcquireConnectorUiAction(connectorUiInFlight, "device-flow")) {
        toast(context, "GitHub সাইন-ইন ইতিমধ্যে চলছে — আগের জানালাটি শেষ করুন")
        return
    }
    val oauth = GitHubOAuth(context, store, config)
    val codeText = TextView(context).apply {
        text = "কোড আসছে…"
        textSize = 28f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(0, dp(context, 12), 0, dp(context, 12))
    }
    var verificationUrl: String? = null
    var userCode: String? = null
    val container = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(context, 20), dp(context, 8), dp(context, 20), 0)
        addView(TextView(context).apply {
            text = "GitHub-এর পেজ খুললে এই কোডটি বসিয়ে অনুমতি দিন। " +
                "অনুমতি দিলেই এখানে নিজে নিজে যুক্ত হয়ে যাবে।"
            textSize = 13f
        })
        addView(codeText)
        addView(AppCompatButton(context).apply {
            text = "কোড কপি করুন"
            setOnClickListener {
                val code = userCode ?: return@setOnClickListener
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                    as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("GitHub code", code))
                Toast.makeText(context, "কোড কপি হয়েছে", Toast.LENGTH_SHORT).show()
            }
        })
    }
    val dialog = AlertDialog.Builder(context)
        .setTitle("GitHub — এক ক্লিকে যুক্ত করুন")
        .setView(container)
        .setPositiveButton("GitHub পেজ খুলুন", null)
        .setNegativeButton("বাতিল", null)
        .create()
    val job = scope.launch {
        try {
            val device = oauth.startDeviceFlow(scopes)
            userCode = device.userCode
            verificationUrl = device.verificationUriComplete ?: device.verificationUri
            codeText.text = device.userCode
            // Open GitHub right away; the button re-opens it if needed.
            openUrl(context, verificationUrl!!)
            val status = oauth.pollForToken(device)
            dialog.dismiss()
            toast(
                context,
                "GitHub যুক্ত হয়েছে ✓" +
                    (status.accountLabel?.let { " (" + oneLineGitHubText(it, 100) + ")" } ?: ""),
            )
        } catch (e: CancellationException) {
            oauth.markCancelled()
            throw e
        } catch (e: Exception) {
            dialog.dismiss()
            toast(
                context,
                "যুক্ত করা যায়নি: " + oneLineGitHubText(
                    e.message ?: "যুক্ত করা যায়নি", 300,
                ),
            )
        } finally {
            connectorUiInFlight.remove("device-flow")
        }
    }
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            verificationUrl?.let { openUrl(context, it) }
                ?: toast(context, "কোড এখনো আসেনি, একটু অপেক্ষা করুন")
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            job.cancel()
            dialog.dismiss()
        }
    }
    dialog.setOnCancelListener { job.cancel() }
    dialog.show()
}

private fun confirmDisconnect(
    context: Context,
    def: ConnectorDef,
    store: ConnectorStore,
    config: ConnectorConfig,
    scope: LifecycleCoroutineScope,
    trigger: AppCompatButton? = null,
    rerender: () -> Unit = {},
) {
    // Pass-5 L5: one disconnect dialog at a time, guarded
    // outside the view tree — a rerender twin of the disabled
    // trigger must not stack a second dialog. The in-flight key
    // is taken only for the erase coroutine (below), not held
    // across the dialog: rotation destroying the dialog without
    // a dismiss callback would strand it and disable the button
    // for the process lifetime.
    if (!connectorDialogMayOpen(
            connectorDialogLastOpenedAt, "disconnect-dialog:" + def.id,
            System.currentTimeMillis(),
        ) || "disconnect:" + def.id in connectorUiInFlight
    ) {
        return
    }
    trigger?.isEnabled = false
    var confirmed = false
    val otherGoogleConnected = def.isGoogle && ConnectorDef.GOOGLE_IDS.any { otherId ->
        otherId != def.id && store.status(otherId).connected
    }
    AlertDialog.Builder(context)
        .setTitle(def.name + " বিচ্ছিন্ন করবেন?")
        .setMessage(
            buildString {
                append("সংরক্ষিত টোকেন এই ফোন থেকে মুছে যাবে। ")
                if (def.isGoogle) {
                    append("Google অ্যাকাউন্ট থেকেও অনুমতি তুলে নেওয়ার চেষ্টা করা হবে। ")
                    if (otherGoogleConnected) {
                        append("অন্য Google সংযোগও এতে প্রভাবিত হতে পারে — " +
                            "দরকার হলে সেগুলো আবার যুক্ত করুন। ")
                    }
                }
                append("আবার যুক্ত করতে নতুন করে টোকেন/সাইন-ইন লাগবে।")
            },
        )
        .setPositiveButton("বিচ্ছিন্ন করুন") { _, _ ->
            if (!tryAcquireConnectorUiAction(
                    connectorUiInFlight, "disconnect:" + def.id,
                )
            ) {
                return@setPositiveButton
            }
            confirmed = true
            // Pass-5 M3: pin the credential being disconnected at
            // confirm time. Revoke-then-erase must act on THIS
            // credential, not whatever a racing reconnect stored
            // while the revoke network call ran.
            val generation = store.generation(def.id)
            val connectedAt = store.status(def.id).connectedAtEpochMs
            val siblingGenerations = ConnectorDef.GOOGLE_IDS
                .filter { it != def.id }
                .associateWith { store.generation(it) }
            scope.launch {
              try {
                // Provider-side revocation FIRST (pass-2 H4): a local-only
                // erase leaves the refresh token live at Google. Best
                // effort — local erase happens either way, and the toast
                // says honestly whether revocation succeeded.
                // Pass-3 L4: never swallow cancellation — revoke
                // deliberately rethrows it; disconnecting in a
                // cancelled scope would race the caller's teardown.
                // Pass-4 M1: un-verify BEFORE the revoke network call,
                // so cancellation/process death after a successful
                // revoke cannot leave a dead grant shown verified +
                // tool-advertised. Re-verify/reconnect recovers.
                if (def.isGoogle) {
                    store.markUnverified(
                        def.id,
                        "বিচ্ছিন্ন করা হচ্ছে — আবার যুক্ত বা যাচাই করুন",
                        expectedGeneration = generation,
                    )
                }
                val revoked = if (def.isGoogle) {
                    try {
                        GoogleOAuth(context, store).revoke(
                            def,
                            expectedConnectedAtEpochMs =
                                connectedAt.takeIf { it > 0L },
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        false
                    }
                } else {
                    false
                }
                // GitHub routes through GitHubOAuth so the
                // generation bump cancels any in-flight poll/PAT
                // save (github M3); erased = token actually gone.
                // Pass-5 M3: erase only the confirmed credential —
                // a generation mismatch means a reconnect won and
                // must survive untouched.
                val connectionChanged = !generationStillCurrent(
                    generation, store.generation(def.id),
                )
                val erased = when {
                    connectionChanged -> false
                    def.id == Connectors.GITHUB.id -> {
                        GitHubOAuth(context, store, config).disconnect()
                        !store.isConnected(def.id)
                    }
                    else -> store.disconnectIfGeneration(def.id, generation)
                }
                if (def.isGoogle && (revoked || erased)) {
                    // Pass-3 L5 + pass-4 M1: revoking one Google grant
                    // can kill the sibling grants too; stop claiming
                    // they are fine until each re-verifies (tools
                    // unadvertise meanwhile) — regardless of whether
                    // the local erase of THIS connector succeeded.
                    // Pass-5 L2: also when revoke reported failure
                    // but the erase proceeded — a 400 "already dead"
                    // grant means the siblings died with it, yet
                    // they stayed claimed-verified. Sibling marks
                    // are generation-guarded (M3) so a fresh sibling
                    // reconnect is not un-verified by this stale flow.
                    for (otherId in ConnectorDef.GOOGLE_IDS) {
                        if (otherId != def.id && store.status(otherId).connected) {
                            store.markUnverified(
                                otherId,
                                def.name + " বাতিল হয়েছে — এই সংযোগও প্রভাবিত হতে পারে, আবার যাচাই করুন",
                                expectedGeneration = siblingGenerations[otherId],
                            )
                        }
                    }
                }
                toast(
                    context,
                    when {
                        connectionChanged ->
                            def.name + "-এর সংযোগ বদলে গেছে — কার্ড থেকে অবস্থা দেখুন"
                        !erased ->
                            def.name + " বিচ্ছিন্ন করা যায়নি — আবার চেষ্টা করুন"
                        def.isGoogle && revoked ->
                            def.name + " বিচ্ছিন্ন হয়েছে — Google অ্যাকাউন্ট থেকেও " +
                                "অনুমতি তুলে নেওয়া হয়েছে"
                        def.isGoogle ->
                            def.name + " এই ফোন থেকে বিচ্ছিন্ন হয়েছে, কিন্তু Google " +
                                "থেকে অনুমতি তোলা যায়নি — Google অ্যাকাউন্টের " +
                                "Third-party access থেকে নিজে তুলে নিন"
                        else -> def.name + " বিচ্ছিন্ন হয়েছে"
                    },
                )
              } finally {
                connectorUiInFlight.remove("disconnect:" + def.id)
                rerender()
              }
            }
        }
        .setNegativeButton("বাতিল", null)
        .create()
        .apply {
            setOnDismissListener {
                if (!confirmed) rerender()
            }
            show()
        }
}

private fun showPatDialog(
    context: Context,
    def: ConnectorDef,
    store: ConnectorStore,
    config: ConnectorConfig,
    scope: LifecycleCoroutineScope,
) {
    // No consumer yet: never collect/store a token that cannot be used
    // or verified (pass-2 H3). GitHub is the only available PAT path.
    if (!def.available) {
        showUnavailableDialog(context, def)
        return
    }
    if (!connectorDialogMayOpen(
            connectorDialogLastOpenedAt, "pat:" + def.id,
            System.currentTimeMillis(),
        ) || "pat-save:" + def.id in connectorUiInFlight
    ) {
        return
    }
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
            text = def.tokenHelpBn + "\n\nটোকেন বানানোর সময় নির্দেশনা: " +
                // Align with device-flow DEFAULT_SCOPES: workflow
                // is opt-in only (needed solely to push workflow
                // files), never demanded up front (github M4).
                if (def.id == Connectors.GITHUB.id) {
                    "repo, read:user (workflow শুধু workflow ফাইল " +
                        "পুশ করতে চাইলে আলাদা করে দিন)"
                } else {
                    def.scopes.joinToString(", ")
                }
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
            if (!tryAcquireConnectorUiAction(
                    connectorUiInFlight, "pat-save:" + def.id,
                )
            ) {
                return@setPositiveButton
            }
            scope.launch {
                try {
                    if (def.id == Connectors.GITHUB.id) {
                        // Verify before saving; a bad token is never stored.
                        val status = GitHubOAuth(context, store, config)
                            .connectWithPat(token)
                        toast(
                            context,
                            "GitHub যুক্ত হয়েছে ✓" +
                                (status.accountLabel?.let { " (" + oneLineGitHubText(it, 100) + ")" } ?: ""),
                        )
                    } else {
                        store.saveToken(def.id, token, verified = false)
                        toast(context, "${def.name} যুক্ত হয়েছে (টোকেন যাচাই হয়নি)")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    toast(
                        context,
                        "যুক্ত করা যায়নি: " + oneLineGitHubText(
                            e.message ?: "যুক্ত করা যায়নি", 300,
                        ),
                    )
                } finally {
                    connectorUiInFlight.remove("pat-save:" + def.id)
                }
            }
        }
        .setNegativeButton("বাতিল", null)
        .show()
}

private fun showClientIdDialog(
    context: Context,
    def: ConnectorDef,
    store: ConnectorStore,
    config: ConnectorConfig,
    scope: LifecycleCoroutineScope,
    rerender: () -> Unit,
) {
    if (!connectorDialogMayOpen(
            connectorDialogLastOpenedAt, "client-id:" + def.id,
            System.currentTimeMillis(),
        )
    ) {
        return
    }
    val input = EditText(context).apply {
        hint = "OAuth Client ID"
        setText(config.clientId(def.id).orEmpty())
        // Same hardening as the PAT dialog (pass-2 M5): a client id —
        // and especially a mistakenly pasted secret — must never be
        // offered to autofill or learned by the keyboard.
        inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        setSingleLine(true)
    }
    val container = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(context, 20), dp(context, 8), dp(context, 20), 0)
        addView(TextView(context).apply {
            text = if (def.id == Connectors.GITHUB.id) {
                // Device flow: no redirect URI is used at all.
                "এক ক্লিকে যুক্ত করার জন্য একবার GitHub OAuth App বানাতে হবে:\n" +
                    "GitHub → Settings → Developer settings → OAuth Apps → New OAuth App।\n" +
                    "Homepage URL যেকোনো (যেমন https://github.com), " +
                    "Authorization callback URL-ও যেকোনো দিন — ডিভাইস ফ্লোতে লাগে না।\n" +
                    "অ্যাপ তৈরি হলে “Enable Device Flow” চালু করে তার Client ID এখানে বসান।\n" +
                    "Client Secret এখানে লাগবে না, দেবেনও না।"
            } else {
                def.tokenHelpBn +
                if (def.isGoogle) {
                    // Android-type client: no redirect URI exists to
                    // register in Cloud Console; Google derives it from
                    // the client ID. Showing websitebuilder://oauth/<id>
                    // here (the old text) sent users to register a URI
                    // Google can never accept.
                    "\n\nClient Secret এখানে লাগবে না, দেবেনও না।"
                } else {
                    "\n\nRedirect URI হিসেবে বসান: " + def.redirectUri +
                        "\nClient Secret এখানে লাগবে না, দেবেনও না।"
                }
            }
            textSize = 13f
        })
        addView(input)
        def.tokenHelpUrl?.let { url ->
            addView(AppCompatButton(context).apply {
                text = "Client ID বানানোর পেজ খুলুন"
                gravity = Gravity.START
                setOnClickListener {
                    openUrl(
                        context,
                        if (def.id == Connectors.GITHUB.id) {
                            "https://github.com/settings/developers"
                        } else {
                            url
                        },
                    )
                }
            })
        }
    }

    /**
     * Store the id; true only when it actually hit disk. [announce]
     * false suppresses the "now press connect" toast in the
     * disconnect-first flow, where that message is premature
     * (pass-4 M1); the flow's own final toast reports the outcome.
     */
    fun save(rawValue: String?, announce: Boolean = true): Boolean {
        // Validate BEFORE storing (pass-2 M5): reject secrets and
        // malformed ids here, not later in the browser.
        val error = clientIdValidationErrorBn(def, rawValue)
        if (error != null) {
            toast(context, error)
            return false
        }
        // GitHub client-id edits bump the OAuth generation so a
        // device code issued under the old id cannot complete.
        val clientIdSaved = if (def.id == Connectors.GITHUB.id) {
            GitHubOAuth(context, store, config).setClientId(rawValue)
            config.clientId(def.id) ==
                rawValue?.trim()?.takeIf { it.isNotBlank() }
        } else {
            config.setClientId(def.id, rawValue)
        }
        if (!clientIdSaved) {
            toast(context, "Client ID সংরক্ষণ করা যায়নি — আবার চেষ্টা করুন")
            return false
        }
        rerender()
        if (!announce) return true
        val saved = config.clientId(def.id)
        toast(
            context,
            when {
                saved == null -> "Client ID মোছা হয়েছে"
                // Pass-2 H2: warn immediately when this build's manifest
                // scheme cannot deliver the redirect for the saved id.
                def.isGoogle && !googleRedirectResolvesToThisApp(context, def, saved) ->
                    "Client ID সংরক্ষিত, কিন্তু এই অ্যাপ বিল্ডের সঙ্গে তা মেলে না — " +
                        "সাইন-ইন শেষে অ্যাপে ফিরতে পারবে না। অ্যাপ বানানোর সময় " +
                        "দেওয়া GOOGLE_OAUTH_CLIENT_ID-ই এখানে বসাতে হবে।"
                else -> "Client ID সংরক্ষিত — এখন যুক্ত করুন চাপুন"
            },
        )
        return true
    }

    AlertDialog.Builder(context)
        .setTitle(def.name + " — কনফিগ")
        .setView(container)
        .setPositiveButton("সংরক্ষণ করুন") { _, _ ->
            val rawValue = input.text?.toString()
            input.text?.clear()
            // Pass-3 M1: validate FIRST — a typo must never cost the
            // user their live connections.
            val validationError = clientIdValidationErrorBn(def, rawValue)
            if (validationError != null) {
                toast(context, validationError)
                return@setPositiveButton
            }
            val changed = normalizeClientId(def, rawValue) != config.clientId(def.id)
            // Pass-2 M3: tokens are bound to the client that issued
            // them. Changing the id under a live connection strands it
            // in a preserved-forever config failure, so disconnect the
            // affected connector(s) first — with explicit confirmation.
            // This snapshot is only for the confirmation message;
            // pass-5 M4 recomputes it inside the coroutine below.
            fun affectedNow(): List<ConnectorDef> =
                clientIdChangeAffectedIds(
                    isGoogle = def.isGoogle,
                    defId = def.id,
                    googleIds = ConnectorDef.GOOGLE_IDS.toList(),
                    connectedIds = Connectors.ALL
                        .filter { store.status(it.id).connected }
                        .map { it.id }.toSet(),
                ).mapNotNull { Connectors.byId(it) }
            val affected = if (!changed) emptyList() else affectedNow()
            if (affected.isEmpty()) {
                save(rawValue)
            } else {
                AlertDialog.Builder(context)
                    .setTitle("Client ID বদলালে সংযোগ বিচ্ছিন্ন হবে")
                    .setMessage(
                        "সংরক্ষিত টোকেন পুরনো Client ID-এর সঙ্গে বাঁধা। নতুন ID " +
                            "সংরক্ষণ হলে " +
                            (if (def.isGoogle) {
                                "Google থেকে অনুমতি তুলে "
                            } else {
                                "সংরক্ষিত টোকেন মুছে "
                            }) +
                            affected.joinToString(", ") { it.name } +
                            " বিচ্ছিন্ন হয়ে যাবে, তারপর আবার যুক্ত করতে হবে।",
                    )
                    .setPositiveButton("বিচ্ছিন্ন করে সংরক্ষণ করুন") { _, _ ->
                        // Pass-5 M1 (ui-rest): in-process flow-active
                        // token. render() replays the marker on every
                        // render and this flow itself renders
                        // (markUnverified emissions, save()'s
                        // rerender) — without the token replay raced
                        // the live loop (double revoke/erase) and a
                        // render between writePendingDisconnect and
                        // save() concluded "save never landed" and
                        // cleared the marker, stranding tokens on
                        // process death exactly as pass-4 M7 feared.
                        if (!pendingFlowActive.compareAndSet(false, true)) {
                            toast(
                                context,
                                "আগের Client ID বদল এখনো চলছে — শেষ হলে আবার চেষ্টা করুন",
                            )
                            return@setPositiveButton
                        }
                        val flowJob = scope.launch {
                            // Pass-5 M4: recompute the affected set
                            // NOW, immediately before un-verify/save
                            // — not the snapshot from when the first
                            // dialog was tapped. A Google callback
                            // completing while the confirmation sat
                            // open is in this set, not stranded
                            // verified under the old client. (A
                            // callback saving after the save below
                            // is refused by its launch generation.)
                            if (normalizeClientId(def, rawValue) ==
                                config.clientId(def.id)
                            ) {
                                save(rawValue)
                                return@launch
                            }
                            var victims = affectedNow()
                            var identities = victims.associate {
                                it.id to store.status(it.id).connectedAtEpochMs
                            }
                            var generations = victims.associate {
                                it.id to store.generation(it.id)
                            }
                            // Pass-4 M7 + pass-5 M2: persist the
                            // pending disconnect (with each victim's
                            // connectedAt identity) BEFORE saving, so
                            // rotation / process death mid-flow is
                            // replayed on the next card render
                            // instead of stranding tokens under the
                            // new Client ID — and replay can tell
                            // these victims from a fresh reconnect.
                            if (victims.isNotEmpty() && !writePendingDisconnect(
                                    context, def, rawValue, victims, identities,
                                )
                            ) {
                                toast(
                                    context,
                                    "সংরক্ষণ শুরু করা যায়নি — আবার চেষ্টা করুন",
                                )
                                return@launch
                            }
                            // Pass-4 M1: un-verify every affected Google
                            // connector BEFORE saving the new id, so
                            // cancellation/process death anywhere below
                            // cannot strand verified+advertised tokens
                            // bound to the old client (refresh would
                            // fail as CONFIG forever while the card
                            // claimed connected). Tools unadvertise
                            // immediately; re-verify/reconnect recovers
                            // if the save itself fails.
                            for (victim in victims) {
                                if (victim.isGoogle) {
                                    store.markUnverified(
                                        victim.id,
                                        "Client ID বদলেছে — আবার যুক্ত করুন",
                                        expectedGeneration = generations[victim.id],
                                    )
                                }
                            }
                            // Pass-3 M1 order: store the new id FIRST
                            // (a failed commit leaves every connection
                            // in place, now honestly unverified), then
                            // revoke each Google grant (pass-2 H4),
                            // then erase. Quiet save: the final toast
                            // below is the outcome message.
                            if (!save(rawValue, announce = false)) {
                                clearPendingDisconnect(context)
                                return@launch
                            }
                            // Pass-5 M4 sweep: anything that connected
                            // between the recompute and the save is
                            // still bound to the old client. (A fresh
                            // sign-in launched after the save cannot
                            // have completed a browser round-trip in
                            // this synchronous window, and a pre-save
                            // callback saving now is generation-
                            // refused.) Fold it into the marker and
                            // the loop below.
                            val swept = affectedNow()
                                .filter { it.id !in identities }
                            if (swept.isNotEmpty()) {
                                victims = victims + swept
                                identities = identities + swept.associate {
                                    it.id to
                                        store.status(it.id).connectedAtEpochMs
                                }
                                generations = generations + swept.associate {
                                    it.id to store.generation(it.id)
                                }
                                writePendingDisconnect(
                                    context, def, rawValue, victims, identities,
                                )
                                for (victim in swept) {
                                    if (victim.isGoogle) {
                                        store.markUnverified(
                                            victim.id,
                                            "Client ID বদলেছে — আবার যুক্ত করুন",
                                            expectedGeneration =
                                                generations[victim.id],
                                        )
                                    }
                                }
                            }
                            var revokeFailed = false
                            var eraseFailed = false
                            var googleGrantRevoked = false
                            // NonCancellable: rotation must not
                            // strand the loop halfway; the marker
                            // is the process-death backstop.
                            withContext(NonCancellable) {
                            for (victim in victims) {
                                // Pass-5 M2: act only on the exact
                                // credential recorded above. A fresh
                                // reconnect (different connectedAt)
                                // is skipped silently; a legacy
                                // credential with no recorded
                                // connectedAt is left for a manual
                                // disconnect rather than guessed at.
                                val expectedAt = identities[victim.id]
                                val current = store.status(victim.id)
                                if (!pendingVictimIdentityMatches(
                                        expectedAt,
                                        current.connectedAtEpochMs,
                                        current.connected,
                                    )
                                ) {
                                    if (current.connected &&
                                        (expectedAt == null || expectedAt <= 0L)
                                    ) {
                                        eraseFailed = true
                                    }
                                    continue
                                }
                                if (victim.isGoogle) {
                                    val revoked = try {
                                        GoogleOAuth(context, store).revoke(
                                            victim,
                                            expectedConnectedAtEpochMs =
                                                expectedAt,
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        false
                                    }
                                    if (revoked) {
                                        googleGrantRevoked = true
                                        // Pass-5 L2: an earlier victim's
                                        // failure is not a manual-revoke
                                        // alarm once any sibling revoke
                                        // succeeded — the shared grant
                                        // is already dead.
                                        revokeFailed = false
                                    } else if (!googleGrantRevoked) {
                                        revokeFailed = true
                                    }
                                }
                                // Conditional erase (M2): re-checked
                                // atomically in the store, so a
                                // reconnect during the revoke above
                                // survives. This also covers the
                                // GitHub victim — setClientId already
                                // bumped its OAuth generation.
                                val victimErased =
                                    store.disconnectIfConnectedAt(
                                        victim.id, expectedAt!!,
                                    )
                                if (!victimErased &&
                                    pendingVictimIdentityMatches(
                                        expectedAt,
                                        store.status(victim.id)
                                            .connectedAtEpochMs,
                                        store.status(victim.id).connected,
                                    )
                                ) {
                                    eraseFailed = true
                                }
                            }
                            }
                            // Pass-5 M1: clear the marker only on
                            // confirmed erase. On failure it stays
                            // for replay retry (backoff below), so
                            // a stranded victim is not forgotten.
                            if (eraseFailed) {
                                pendingReplayRetryAfterMs.set(
                                    System.currentTimeMillis() +
                                        PENDING_REPLAY_RETRY_MS,
                                )
                            } else {
                                clearPendingDisconnect(context)
                            }
                            rerender()
                            toast(
                                context,
                                when {
                                    eraseFailed ->
                                        "কিছু সংযোগ বিচ্ছিন্ন করা যায়নি — নিজে থেকে আবার চেষ্টা হবে, কার্ড থেকেও করা যাবে"
                                    revokeFailed ->
                                        "সংযোগ বিচ্ছিন্ন হয়েছে, কিন্তু Google থেকে অনুমতি " +
                                            "তোলা যায়নি — Google অ্যাকাউন্টের Third-party " +
                                            "access থেকে নিজে তুলে নিন"
                                    else -> "পুরনো সংযোগ বিচ্ছিন্ন হয়েছে — নতুন Client ID দিয়ে আবার যুক্ত করুন"
                                },
                            )
                        }
                        // Runs even if the job is cancelled before
                        // its body starts, so the token never sticks.
                        flowJob.invokeOnCompletion {
                            pendingFlowActive.set(false)
                        }
                    }
                    .setNegativeButton("বাতিল", null)
                    .show()
            }
        }
        .setNegativeButton("বাতিল", null)
        .show()
}

// ---- Pending-disconnect marker (pass-4 M7, ui-rest) ---------------------
// A Client-ID change saves the new id first, then revokes+erases the
// connections bound to the old id. If the process dies between the
// two, tokens would sit stranded under an id that did not issue
// them. The marker (edited connector id + new client id + victim
// ids + each victim's connectedAt identity; a client id is not a
// secret) is committed before saving and cleared after the loop;
// the next card render replays it. Replay only disconnects when
// the stored client id matches the marker — death before save()
// leaves connections untouched — and, pass-5 M2, only the exact
// credential the marker recorded: a fresh reconnect under the new
// id (different connectedAt) is never revoked or erased by a
// stale replay, and the clear is commit()ed so process death
// cannot resurrect the marker against a later reconnect.

private const val PENDING_PREFS = "connector_pending_disconnect"
private val pendingReplayInFlight =
    java.util.concurrent.atomic.AtomicBoolean(false)
// Pass-5 M1 (ui-rest): true while the live Client-ID flow that
// wrote the marker is running in this process; replay must not
// race it. Process death resets it, which is exactly when replay
// is wanted.
private val pendingFlowActive =
    java.util.concurrent.atomic.AtomicBoolean(false)
// Erase-failure retry backoff so a retained marker does not
// replay in a render loop.
private val pendingReplayRetryAfterMs =
    java.util.concurrent.atomic.AtomicLong(0L)
private const val PENDING_REPLAY_RETRY_MS = 60_000L

internal enum class PendingReplayDecision {
    SKIP_FLOW_ACTIVE, SKIP_BACKOFF, CLEAR_SAVE_NOT_LANDED, REPLAY,
}

/**
 * Replay gate (pass-5 M1). Pure; unit-tested. A live flow in this
 * process always wins; a retained marker retries only after its
 * backoff; "save never landed" may clear only when no live flow
 * could still land it.
 */
internal fun pendingReplayDecision(
    flowActive: Boolean,
    nowMs: Long,
    retryAfterMs: Long,
    clientIdMatchesMarker: Boolean,
): PendingReplayDecision = when {
    flowActive -> PendingReplayDecision.SKIP_FLOW_ACTIVE
    nowMs < retryAfterMs -> PendingReplayDecision.SKIP_BACKOFF
    !clientIdMatchesMarker ->
        PendingReplayDecision.CLEAR_SAVE_NOT_LANDED
    else -> PendingReplayDecision.REPLAY
}

private fun writePendingDisconnect(
    context: Context,
    def: ConnectorDef,
    rawNewClientId: String?,
    affected: List<ConnectorDef>,
    identities: Map<String, Long>,
): Boolean {
    // Pass-5 M3: never persist a rejected-shape GitHub client id
    // (pasted PAT/secret) in the plain-prefs marker.
    if (def.id == Connectors.GITHUB.id &&
        !rawNewClientId.isNullOrBlank() &&
        clientIdValidationErrorBn(def, rawNewClientId) != null
    ) {
        return false
    }
    return context.applicationContext
    .getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
    .edit()
    .putString("def_id", def.id)
    .putString("new_client_id", normalizeClientId(def, rawNewClientId) ?: "")
    .putStringSet("victim_ids", affected.map { it.id }.toSet())
    // Pass-5 M2: victim credential identity (connectedAt per id).
    .putString("victim_identities", encodePendingVictimIdentities(identities))
    .commit()
}

private fun clearPendingDisconnect(context: Context) {
    // Pass-5 M2: commit(), not apply() — process death right after
    // a completed loop must not resurrect the marker and replay it
    // against a later reconnect.
    context.applicationContext
        .getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
        .edit().clear().commit()
}

private fun maybeReplayPendingDisconnect(
    context: Context,
    store: ConnectorStore,
    config: ConnectorConfig,
    scope: LifecycleCoroutineScope,
    rerender: () -> Unit,
) {
    val prefs = context.applicationContext
        .getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
    val defId = prefs.getString("def_id", null) ?: return
    val victimIds = prefs.getStringSet("victim_ids", null)
        ?.toList().orEmpty()
    if (victimIds.isEmpty()) {
        clearPendingDisconnect(context)
        return
    }
    val expectedNewId = prefs.getString("new_client_id", "")
        ?.takeIf { it.isNotEmpty() }
    // Pass-5 M3: a marker written by an older build may hold a
    // pasted PAT/secret as the "client id" — purge it, never use it.
    if (defId == Connectors.GITHUB.id && expectedNewId != null &&
        !isValidGitHubClientId(expectedNewId)
    ) {
        clearPendingDisconnect(context)
        return
    }
    // Pass-5 M1: never race the live flow, never spin on a
    // retained marker, and only conclude "save never landed"
    // when no live flow could still land it.
    when (
        pendingReplayDecision(
            flowActive = pendingFlowActive.get(),
            nowMs = System.currentTimeMillis(),
            retryAfterMs = pendingReplayRetryAfterMs.get(),
            clientIdMatchesMarker =
                config.clientId(defId) == expectedNewId,
        )
    ) {
        PendingReplayDecision.SKIP_FLOW_ACTIVE,
        PendingReplayDecision.SKIP_BACKOFF -> return
        PendingReplayDecision.CLEAR_SAVE_NOT_LANDED -> {
            clearPendingDisconnect(context)
            return
        }
        PendingReplayDecision.REPLAY -> Unit
    }
    if (!pendingReplayInFlight.compareAndSet(false, true)) return
    // Pass-5 M2: recorded victim identities. A marker from an
    // older build has none — its victims then never match and are
    // left untouched (fail-safe; the card still offers manual
    // disconnect) rather than risking a fresh reconnect.
    val identities = decodePendingVictimIdentities(
        prefs.getString("victim_identities", null),
    )
    val replayJob = scope.launch {
        try {
            var acted = false
            var eraseFailed = false
            withContext(NonCancellable) {
                for (victimId in victimIds) {
                    val victim = Connectors.byId(victimId) ?: continue
                    // Pass-5 M2: only the exact credential the
                    // marker recorded. Cards stay usable during
                    // this async replay, so a disconnect+reconnect
                    // under the new client id — in this process or
                    // a previous one — must survive untouched, with
                    // no toast blaming the old client-ID change.
                    val expectedAt = identities[victim.id]
                    val current = store.status(victim.id)
                    if (!pendingVictimIdentityMatches(
                            expectedAt,
                            current.connectedAtEpochMs,
                            current.connected,
                        )
                    ) {
                        continue
                    }
                    acted = true
                    if (victim.isGoogle) {
                        try {
                            GoogleOAuth(context, store).revoke(
                                victim,
                                expectedConnectedAtEpochMs = expectedAt,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Best effort; local erase still runs.
                        }
                    }
                    // Conditional erase, re-checked atomically in
                    // the store immediately before erasing (M2) —
                    // a reconnect during the revoke above wins.
                    val erased = store.disconnectIfConnectedAt(
                        victim.id, expectedAt!!,
                    )
                    if (!erased &&
                        pendingVictimIdentityMatches(
                            expectedAt,
                            store.status(victim.id).connectedAtEpochMs,
                            store.status(victim.id).connected,
                        )
                    ) {
                        eraseFailed = true
                    }
                }
            }
            // Pass-5 M1: clear only on confirmed erase; a failed
            // erase retains the marker for a backed-off retry
            // instead of forgetting the stranded victim.
            if (eraseFailed) {
                pendingReplayRetryAfterMs.set(
                    System.currentTimeMillis() + PENDING_REPLAY_RETRY_MS,
                )
            } else {
                clearPendingDisconnect(context)
            }
            if (acted) {
                toast(
                    context,
                    if (eraseFailed) {
                        "আগের Client ID বদলের কিছু সংযোগ বিচ্ছিন্ন করা " +
                            "যায়নি — নিজে থেকে আবার চেষ্টা হবে"
                    } else {
                        "আগের Client ID বদলের পুরনো সংযোগ বিচ্ছিন্ন " +
                            "হয়েছে — নতুন Client ID দিয়ে আবার যুক্ত করুন"
                    },
                )
                rerender()
            }
        } finally {
            pendingReplayInFlight.set(false)
        }
    }
    // If the job is cancelled before its body starts, the finally
    // above never runs; completion always releases the slot.
    replayJob.invokeOnCompletion { pendingReplayInFlight.set(false) }
}

/**
 * True when this build's manifest actually claims the Google redirect
 * scheme derived from [clientId] (pass-2 H2). The scheme is baked in
 * at build time from GOOGLE_OAUTH_CLIENT_ID (or a placeholder), while
 * the client id is pasted at runtime; asking PackageManager whether
 * the redirect intent resolves to this app compares the two without
 * needing a BuildConfig field. Own-package visibility always applies.
 */
internal fun googleRedirectResolvesToThisApp(
    context: Context,
    def: ConnectorDef,
    clientId: String?,
): Boolean {
    val redirectUri = def.redirectUriFor(clientId) ?: return false
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(redirectUri))
        .addCategory(Intent.CATEGORY_DEFAULT)
        .addCategory(Intent.CATEGORY_BROWSABLE)
    @Suppress("DEPRECATION")
    val resolved = runCatching {
        context.packageManager.queryIntentActivities(intent, 0)
    }.getOrDefault(emptyList())
    return resolved.any { it.activityInfo?.packageName == context.packageName }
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
 * [launch] opens the provider sign-in in the system browser via
 * ACTION_VIEW. This project has no androidx.browser dependency, so this
 * is NOT a Custom Tab (pass-2 L2) — adding `androidx.browser:browser`
 * and switching to CustomTabsIntent is a host/build change.
 *
 * The provider redirects to [ConnectorDef.redirectUriFor] (Google:
 * `com.googleusercontent.apps.<prefix>:/oauth2redirect/<connectorId>`,
 * others: `websitebuilder://oauth/<connectorId>`); the host activity
 * declares matching intent-filters and forwards the URI to
 * [handleCallback] (or [ConnectorsFragment.handleOAuthCallback]).
 * For Google the manifest scheme is build-time, so [launch] first
 * checks the runtime client id resolves back to this app and refuses
 * with a clear message instead of stranding the user in the browser.
 */
object ConnectorOAuth {

    private val http get() = Http.standard

    fun launch(context: Context, def: ConnectorDef, store: ConnectorStore, config: ConnectorConfig) {
        // Never launch a flow that cannot succeed (pass-2 H1/H3):
        // Facebook needs a server-side secret exchange; share-only and
        // unavailable connectors have no OAuth at all.
        if (!def.available || !def.isOAuth) {
            toast(
                context,
                if (def.unavailableReasonBn.isNotBlank()) {
                    def.unavailableReasonBn
                } else {
                    def.name + " এভাবে যুক্ত করা যায় না"
                },
            )
            return
        }
        val clientId = config.clientId(def.id)
        val endpoint = def.authorizationEndpoint
        // Google: reversed-client-ID redirect (see ConnectorDef.redirectUriFor);
        // the old websitebuilder:// scheme has no period and Google always
        // rejected it with redirect_uri_mismatch. A malformed client id
        // yields null here — say so now instead of in the browser.
        val redirectUri = def.redirectUriFor(clientId)
        if (clientId == null || endpoint == null || !Http.isAllowedUrl(endpoint) ||
            redirectUri == null
        ) {
            // Honest state, never a dead button.
            Toast.makeText(
                context,
                if (def.isGoogle && clientId != null) {
                    "Client ID ঠিক ফরম্যাটে নেই — Android client ID " +
                        "(.apps.googleusercontent.com দিয়ে শেষ) বসান"
                } else {
                    "আগে Client ID কনফিগ করুন"
                },
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        // Pass-2 H2: runtime id vs build-time manifest scheme. If this
        // build cannot receive the redirect (placeholder or different
        // id baked in), Google would dead-end in the browser with no
        // error anywhere. Refuse here, in Bengali, before leaving.
        if (def.isGoogle && !googleRedirectResolvesToThisApp(context, def, clientId)) {
            Toast.makeText(
                context,
                "এই Client ID এই অ্যাপ বিল্ডের সঙ্গে মেলে না — সাইন-ইন শেষে " +
                    "অ্যাপে ফিরতে পারবে না। অ্যাপ বানানোর সময় দেওয়া " +
                    "GOOGLE_OAUTH_CLIENT_ID-ই এখানে বসাতে হবে, অথবা সেই ID দিয়ে " +
                    "অ্যাপ আবার বানাতে হবে।",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val state = randomUrlSafe(24)
        val verifier = randomUrlSafe(48)
        // Pin redirect + client id in the handshake: the code exchange
        // must repeat both exactly, even if config is edited mid-flow.
        // Pass-5 M4: pin the connect generation too — a disconnect /
        // reconnect / client-ID change while the browser is open
        // bumps it, and the callback then refuses to save a grant
        // issued under the old state.
        // If the handshake did not hit disk, do not launch (pass-2 L4).
        if (!store.saveOAuthHandshake(
                def.id, state, verifier, redirectUri, clientId,
                connectGeneration = store.generation(def.id),
            )
        ) {
            Toast.makeText(
                context,
                "সাইন-ইন শুরু করা যায়নি — আবার চেষ্টা করুন",
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        val uri = Uri.parse(endpoint).buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", redirectUri)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", def.scopes.joinToString(" "))
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", pkceChallengeS256(verifier))
            .appendQueryParameter("code_challenge_method", "S256")
            .apply {
                if (def.isGoogle) {
                    // Ask Google for a refresh token so the connection
                    // lasts past the ~1-hour access token. prompt=consent
                    // is required to get one on re-authorization too.
                    appendQueryParameter("access_type", "offline")
                    appendQueryParameter("prompt", "consent")
                }
            }
            .build()

        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            // Pass-3 L3: no browser opened, so the handshake must not
            // stay valid for its full 10-minute window.
            store.clearOAuthHandshake(def.id)
            Toast.makeText(context, "ব্রাউজার পাওয়া যায়নি", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Exchange the authorization code from the redirect URI for tokens and
     * store them encrypted. The handshake is only consumed after the
     * state nonce matches (pass-2 L1), granted scopes are checked
     * (M2), and Google connectors are marked verified only after a real
     * read-only API call answers (H1). Provider error text is mapped to
     * fixed Bengali strings, never reflected into the UI.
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
                ?: throw IllegalArgumentException("অজানা connector")
            if (!def.available || !def.isOAuth) {
                throw IllegalStateException(
                    def.name + " এখন যুক্ত করা যাবে না — " + def.unavailableReasonBn,
                )
            }
            // Peek first, consume only on a matching state: any app or
            // website can fire the BROWSABLE custom-scheme intent, and
            // consume-first let a bogus redirect kill a legitimate
            // in-progress sign-in (pass-2 L1). A matching state is
            // single-use whatever happens next.
            val pending = store.peekOAuthHandshake(def.id)
                ?: throw IllegalStateException("চলমান সাইন-ইন পাওয়া যায়নি — আবার চেষ্টা করুন")
            val givenState = uri.getQueryParameter("state").orEmpty()
            require(
                MessageDigest.isEqual(
                    givenState.toByteArray(Charsets.UTF_8),
                    pending.state.toByteArray(Charsets.UTF_8),
                ),
            ) {
                "State মেলেনি — নিরাপত্তার জন্য বাতিল করা হলো"
            }
            val handshake = store.consumeOAuthHandshake(def.id, expectedState = pending.state)
                ?: throw IllegalStateException("চলমান সাইন-ইন পাওয়া যায়নি — আবার চেষ্টা করুন")
            // Pass-5 M4: the generation pinned at LAUNCH, not one
            // captured here — a disconnect/reconnect/client-ID
            // change between launch and callback bumps it, and this
            // callback (grant issued under the old client/state)
            // must refuse before exchanging, not save + verify.
            // The same value guards saveToken below against changes
            // during the exchange (pass-4 M3). Null = handshake from
            // an older build; fall back to capturing now.
            val generation = handshake.connectGeneration
                ?: store.generation(def.id)
            if (!generationStillCurrent(generation, store.generation(def.id))) {
                throw IllegalStateException(
                    "সংযোগ বদলে গেছে — কার্ড থেকে আবার যুক্ত করুন",
                )
            }
            val verifier = handshake.codeVerifier
            uri.getQueryParameter("error")?.let { providerError ->
                throw IllegalStateException(
                    if (providerError == "access_denied") {
                        "সাইন-ইন বাতিল করা হয়েছে — অনুমতি না দিলে যুক্ত হবে না"
                    } else {
                        "সাইন-ইন ব্যর্থ হয়েছে — আবার চেষ্টা করুন"
                    },
                )
            }
            val code = uri.getQueryParameter("code")
                ?: throw IllegalStateException("Redirect-এ authorization code নেই")
            // Pinned at launch; config edits mid-flow cannot break the
            // exchange or mix a new client_id with an old redirect (M3).
            val clientId = handshake.clientId ?: config.clientId(def.id)
                ?: throw IllegalStateException("Client ID কনফিগ করা নেই")
            val tokenEndpoint = def.tokenEndpoint
                ?.takeIf { Http.isAllowedUrl(it) }
                ?: throw IllegalStateException(def.name + "-এর token endpoint নেই")
            // Must repeat the authorization request's redirect_uri
            // byte-for-byte; the handshake pinned it at launch time.
            val redirectUri = handshake.redirectUri ?: def.redirectUriFor(clientId)
                ?: throw IllegalStateException("Client ID ঠিক ফরম্যাটে নেই")

            val form = FormBody.Builder()
                .add("client_id", clientId)
                .add("code", code)
                .add("redirect_uri", redirectUri)
                .add("grant_type", "authorization_code")
                .add("code_verifier", verifier)
                .build()
            val request = Request.Builder().url(tokenEndpoint).post(form).build()
            // Pass-4 M3/L5 + pass-5 M1: coroutine cancellation
            // cancels the exchange socket too, via the shared
            // withCallCancellation watcher; the old default
            // invokeOnCompletion never fired on cancellation.
            val exchangeCall = http.newCall(request)
            // Pass-5 L1: captured before saveToken overwrites them;
            // the previous refresh token is restored after verify
            // only if the account label proves it is the same
            // account (see shouldRestorePreviousRefreshToken).
            var previousAccountLabel: String? = null
            var previousRefreshToken: String? = null
            var issuedRefreshToken: String? = null
            try {
            withCallCancellation(cancelCall = { exchangeCall.cancel() }) {
            exchangeCall.execute().use { response ->
                val text = response.body?.byteStream()
                    ?.let { readBodyCapped(it) }.orEmpty()
                val json = runCatching { MiniJson.parse(text).asObjectOrNull() }.getOrNull()
                if (!response.isSuccessful) {
                    throw IllegalStateException(
                        "Token নেওয়া যায়নি (HTTP " + response.code + ") — " +
                            "Client ID ও Cloud Console সেটআপ দেখে আবার চেষ্টা করুন",
                    )
                }
                val accessToken = json?.str("access_token")?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException(
                        "Token পাওয়া যায়নি — আবার সাইন-ইন করে চেষ্টা করুন",
                    )
                // Granular consent: the user may have unchecked scopes.
                // A partial grant is a failed connect, not a verified
                // one that 403s later (pass-2 M2).
                val grantedScope = json.str("scope")
                val missing = missingGrantedScopes(def.scopes, grantedScope)
                if (missing.isNotEmpty()) {
                    throw IllegalStateException(
                        "সব অনুমতিতে টিক দেওয়া হয়নি — আবার যুক্ত করুন এবং " +
                            "সব অনুমতি দিন",
                    )
                }
                ensureActive()
                if (def.isGoogle) {
                    previousAccountLabel = store.status(def.id).accountLabel
                    previousRefreshToken = store.refreshTokenFor(def.id)
                }
                issuedRefreshToken = json.str("refresh_token")
                val saved = store.saveToken(
                    connectorId = def.id,
                    token = accessToken,
                    // Verified only after the real API call below.
                    verified = false,
                    expiresAtEpochMs = tokenExpiryEpochMs(
                        json.long("expires_in") ?: 0L,
                        System.currentTimeMillis(),
                    ),
                    // Google normally issues a refresh token here
                    // (access_type=offline + prompt=consent). Pass-5
                    // L1: if it omits one on a reconnect, do NOT
                    // blindly keep the previous one — the user may
                    // have picked a different account in the browser,
                    // and pairing its access token with the old
                    // account's refresh token would silently read
                    // the old account. It is restored below only
                    // after verify proves the same account label.
                    refreshToken = issuedRefreshToken,
                    grantedScopes = grantedScope
                        ?.split(' ')?.filter { it.isNotBlank() } ?: emptyList(),
                    expectedGeneration = generation,
                )
                if (!saved) {
                    throw IllegalStateException(
                        "সংযোগ বদলে গেছে — কার্ড থেকে অবস্থা দেখে আবার চেষ্টা করুন",
                    )
                }
            }
            }
            } catch (e: java.io.IOException) {
                ensureActive()
                throw e
            }
            if (def.isGoogle) {
                // H1: verified means Google actually answered a real
                // read call. Pass-3 M5: a verify failure is a distinct
                // "connected but unverified" result — never a plain
                // success toast — the reason is stored on the card,
                // tools stay unadvertised, and the card offers
                // re-verify. markVerified's result is checked too.
                // Pass-4 M3: saveToken bumped the generation; capture
                // the new one so verify marks only THIS credential.
                val savedGeneration = store.generation(def.id)
                try {
                    val label = GoogleApiClient(context).verify(def)
                    // Pass-5 L1: restore the previous refresh token
                    // only now that verify proves the same account.
                    // Failure to persist it is a verify failure —
                    // the connection would die at first expiry while
                    // claiming verified.
                    if (shouldRestorePreviousRefreshToken(
                            issuedRefreshToken,
                            previousAccountLabel,
                            label,
                        ) && previousRefreshToken != null &&
                        !store.restoreRefreshToken(
                            def.id, previousRefreshToken!!, savedGeneration,
                        )
                    ) {
                        val reason = "refresh token সংরক্ষণ করা যায়নি — আবার যুক্ত করুন"
                        store.markUnverified(def.id, reason, savedGeneration)
                        throw IllegalStateException(
                            def.name + " সংযুক্ত হয়েছে, কিন্তু যাচাই হয়নি — " + reason +
                                "। কানেক্টর কার্ড থেকে ‘আবার যাচাই করুন’ চাপুন।",
                        )
                    }
                    if (!store.markVerified(def.id, label, savedGeneration)) {
                        val reason = "যাচাইয়ের ফল সংরক্ষণ করা যায়নি"
                        store.markUnverified(def.id, reason, savedGeneration)
                        throw IllegalStateException(
                            def.name + " সংযুক্ত হয়েছে, কিন্তু যাচাই হয়নি — " + reason +
                                "। কানেক্টর কার্ড থেকে ‘আবার যাচাই করুন’ চাপুন।",
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    throw e
                } catch (e: Exception) {
                    val reason = e.message ?: "যাচাই করা যায়নি"
                    store.markUnverified(def.id, reason, savedGeneration)
                    throw IllegalStateException(
                        def.name + " সংযুক্ত হয়েছে, কিন্তু যাচাই হয়নি — " + reason +
                            "। কানেক্টর কার্ড থেকে ‘আবার যাচাই করুন’ চাপুন।",
                    )
                }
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
}
