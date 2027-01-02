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
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatButton
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import com.farid.websitebuilder.R
import com.farid.websitebuilder.auth.AuthManager
import com.farid.websitebuilder.auth.SiteClient
import com.farid.websitebuilder.chat.McpBridgeStatus
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.net.Http
import okhttp3.Request
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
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
 * services) show an honest "Coming soon" state and never start a flow
 * that cannot succeed; WhatsApp connects one-click via server pairing
 * (WhatsAppPairing.kt), falling back honestly to the wa.me shortcut
 * while the server has no pairing endpoint.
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
        return createConnectorsView(requireContext(), store, config, viewLifecycleOwner.lifecycleScope)
    }

    override fun onDestroyView() {
        // Rotation / host recreation destroys the activity window a
        // connector dialog is attached to, but AlertDialog does not
        // dismiss itself: without this the dialog (and, for the
        // GitHub device flow, its poll) is orphaned on the dead
        // window while the in-flight guard blocks every retry.
        // Dismissing here cancels the device-flow poll via its
        // on-dismiss handler and releases the dialog slot.
        dismissActiveConnectorDialog(context)
        super.onDestroyView()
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

    // One-time explanation when saved connections could not be read
    // (H3: the encrypted file is kept and recovery is retried, not
    // deleted) instead of silently showing everything disconnected.
    if (ConnectorStore.consumeWipeNotice(context)) {
        Toast.makeText(
            context,
            "Saved connections could not be read right now — they are kept " +
                "on this phone and may return; reconnect if they do not.",
            Toast.LENGTH_LONG,
        ).show()
    }

    // MCP status refreshes once per view creation (S7): the card
    // below shows the last honest snapshot; refreshing re-renders
    // with the fresh count/error. Guarded so render() itself can
    // never loop the refresh.
    var mcpRefreshStarted = false

    // MCP control (pending approvals): state lives outside
    // render() so a status re-render never loses the list or
    // re-enables a button mid-decision. Null list = not loaded
    // yet; [mcpPendingUid] pins the list to the account it was
    // fetched for — an account switch clears it, so one
    // account's pending previews are never shown to (or decided
    // by) another. Decisions are owner taps only, one at a
    // time, never auto-retried.
    var mcpPending: List<SiteClient.McpControlRequest>? = null
    var mcpPendingUid: String? = null
    var mcpPendingError: String? = null
    var mcpControlBusy = false
    var mcpPendingStarted = false

    fun mcpCurrentUid(): String? = runCatching {
        AuthManager.shared(context).currentUser()?.uid
    }.getOrNull()?.takeIf { it.isNotBlank() }

    fun render() {
        // Pass-4 M7: a Client-ID change interrupted after save()
        // (rotation/process death) left a pending-disconnect
        // marker; replay it before showing possibly-stranded
        // "connected" cards.
        maybeReplayPendingDisconnect(context, store, config, scope, ::render)
        list.removeAllViews()
        list.addView(TextView(context).apply {
            text = "Connectors"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
        })
        list.addView(TextView(context).apply {
            text = "The agent can use connected and verified services. " +
                "Tokens are encrypted and stored on this phone only; they are never shown anywhere. " +
                // Slice C disclosure: connections belong to the
                // signed-in Firebase account, not the device.
                "Connections are tied to the signed-in account: if you sign in with " +
                "another account, the previous account's connections are kept separately " +
                "instead of being deleted, and they will be available again when you return to that account. " +
                "If you connect while signed out, the connection will be linked to the next " +
                "account you sign in with. " +
                GOOGLE_CONTENT_DISCLOSURE_BN
            textSize = 13f
            setPadding(0, dp(context, 4), 0, dp(context, 12))
        })
        for (def in Connectors.ALL) {
            list.addView(connectorCard(context, def, store, config, scope, ::render))
        }
        // MCP servers (S7): run on the SITE via its MCP bridge —
        // labelled as such, never as on-device connectors. Status
        // is the bridge's last honest snapshot (tool count or the
        // plain-words reason there are none).
        list.addView(TextView(context).apply {
            text = "MCP সার্ভার (সাইটের মাধ্যমে)"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(context, 16), 0, dp(context, 4))
        })
        list.addView(TextView(context).apply {
            text = "GitHub, Supabase, Context7, Sequential Thinking, " +
                "Stripe, Sentry, Search Console ও Railway MCP টুল " +
                "সাইটে চলে; এই ফোন থেকে শুধু ডাকা হয়। চালু/বন্ধ ও " +
                "চাবি সাইটের Keys → MCP Servers থেকে ঠিক করা যায়।\n" +
                McpBridgeStatus.statusLineBn()
            textSize = 13f
            setPadding(0, dp(context, 4), 0, dp(context, 12))
        })
        // Pending MCP approvals (control): calls the site is
        // holding for the owner's explicit অনুমতি/না. Loaded
        // once per view creation; the refresh button re-reads.
        // Fail-closed: signed out, an unreadable reply, or a
        // failed decision shows an honest Bengali error and
        // approves nothing.
        val pendingUidNow = mcpCurrentUid()
        if (mcpPendingUid != null && mcpPendingUid != pendingUidNow) {
            mcpPending = null
            mcpPendingUid = null
            mcpPendingError = null
            mcpPendingStarted = false
        }
        fun loadMcpPending() {
            if (mcpControlBusy) return
            val uid = mcpCurrentUid()
            if (uid == null) {
                mcpPending = null
                mcpPendingUid = null
                mcpPendingError =
                    "সাইন ইন করা নেই — অনুমতির তালিকা আনা যাবে না।"
                render()
                return
            }
            mcpControlBusy = true
            render()
            scope.launch {
                try {
                    val fetched = withContext(Dispatchers.IO) {
                        SiteClient(context.applicationContext)
                            .mcpControlPending(uid)
                    }
                    // Account switched mid-fetch: drop the old
                    // account's list instead of showing it.
                    if (mcpCurrentUid() == uid) {
                        mcpPending = fetched
                        mcpPendingUid = uid
                        mcpPendingError = null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (mcpCurrentUid() == uid) {
                        mcpPendingError =
                            "অনুমতির তালিকা আনা যায়নি: " +
                                (e.message ?: "অজানা সমস্যা")
                    }
                } finally {
                    mcpControlBusy = false
                    render()
                }
            }
        }
        fun decideMcpPending(
            request: SiteClient.McpControlRequest,
            approve: Boolean,
        ) {
            if (mcpControlBusy) return
            val uid = mcpCurrentUid()
            if (uid == null || uid != mcpPendingUid) {
                mcpPending = null
                mcpPendingUid = null
                mcpPendingError =
                    "অ্যাকাউন্ট বদলে গেছে — সিদ্ধান্ত পাঠানো হয়নি।"
                render()
                return
            }
            // Fail-closed approve guard, re-checked at tap time
            // (expiry may pass while the list is on screen): a
            // blank preview or a past/unreadable expiry can
            // never be approved. Deny stays allowed so the
            // owner can always refuse such a request.
            if (approve) {
                val blockReason =
                    mcpControlApproveBlockReasonBn(
                        request, System.currentTimeMillis(),
                    )
                if (blockReason != null) {
                    mcpPendingError = blockReason
                    render()
                    return
                }
            }
            mcpControlBusy = true
            render()
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        SiteClient(context.applicationContext)
                            .mcpControlDecide(
                                request.requestId, approve, uid,
                            )
                    }
                    if (mcpCurrentUid() == uid) {
                        mcpPending = mcpPending.orEmpty()
                            .filter {
                                it.requestId != request.requestId
                            }
                        mcpPendingError = null
                    }
                    toast(
                        context,
                        if (approve) {
                            "অনুমতি দেওয়া হয়েছে।"
                        } else {
                            "না বলা হয়েছে — কাজটি করা হবে না।"
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Never auto-retry a decision: it may have
                    // landed. Keep the row and tell the owner
                    // to refresh before deciding again.
                    if (mcpCurrentUid() == uid) {
                        mcpPendingError =
                            "সিদ্ধান্ত পাঠানো যায়নি: " +
                                (e.message ?: "অজানা সমস্যা") +
                                " আবার দেখুন চেপে তালিকা যাচাই করুন।"
                    }
                } finally {
                    mcpControlBusy = false
                    render()
                }
            }
        }
        list.addView(TextView(context).apply {
            text = "অনুমতির অপেক্ষায় MCP কাজ"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(context, 4), 0, dp(context, 4))
        })
        val pendingError = mcpPendingError
        val pendingList = mcpPending
        list.addView(TextView(context).apply {
            text = when {
                mcpControlBusy -> "আনা হচ্ছে…"
                pendingError != null -> pendingError
                pendingList == null -> "এখনো আনা হয়নি।"
                pendingList.isEmpty() ->
                    "অনুমতির অপেক্ষায় কোনো MCP কাজ নেই।"
                else -> pendingList.size.toString() +
                    "টি কাজ আপনার সিদ্ধান্তের অপেক্ষায়। " +
                    "নিশ্চিত হলেই অনুমতি দিন।"
            }
            textSize = 13f
            setPadding(0, dp(context, 2), 0, dp(context, 8))
        })
        if (pendingList != null) {
            for (request in pendingList) {
                val nowMs = System.currentTimeMillis()
                val approveBlockReason =
                    mcpControlApproveBlockReasonBn(request, nowMs)
                val expiryMs =
                    mcpControlExpiryEpochMs(request.expiresAt)
                list.addView(TextView(context).apply {
                    text = request.name
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(0, dp(context, 6), 0, dp(context, 2))
                })
                if (request.preview.isNotBlank()) {
                    // Full payload, never silently truncated: no
                    // maxLines/ellipsize, and a long preview gets
                    // its own bounded scrollable area (scrollbar
                    // always visible) so the whole text is
                    // reachable without pushing the decision
                    // buttons off-screen. Short previews wrap.
                    val previewLong = request.preview.length > 600 ||
                        request.preview.count { it == '\n' } > 8
                    if (previewLong) {
                        list.addView(TextView(context).apply {
                            text = "পুরো বিবরণ (স্ক্রল করে শেষ পর্যন্ত দেখুন):"
                            textSize = 12f
                            setPadding(0, 0, 0, dp(context, 2))
                        })
                    }
                    val previewText = TextView(context).apply {
                        text = request.preview
                        textSize = 13f
                        maxLines = Int.MAX_VALUE
                        ellipsize = null
                        setTextIsSelectable(true)
                        setPadding(
                            dp(context, 8), dp(context, 6),
                            dp(context, 8), dp(context, 6),
                        )
                    }
                    list.addView(ScrollView(context).apply {
                        isVerticalScrollBarEnabled = true
                        isScrollbarFadingEnabled = false
                        isNestedScrollingEnabled = true
                        // Inner scroll must win over the outer
                        // page ScrollView while touching it.
                        setOnTouchListener { view, event ->
                            when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN,
                                MotionEvent.ACTION_MOVE ->
                                    view.parent
                                        ?.requestDisallowInterceptTouchEvent(
                                            true,
                                        )
                                MotionEvent.ACTION_UP,
                                MotionEvent.ACTION_CANCEL ->
                                    view.parent
                                        ?.requestDisallowInterceptTouchEvent(
                                            false,
                                        )
                            }
                            false
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            if (previewLong) {
                                dp(context, 240)
                            } else {
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            },
                        ).apply { bottomMargin = dp(context, 4) }
                        addView(previewText)
                    })
                } else {
                    // No preview = nothing was shown to approve:
                    // say so plainly; approve is disabled below
                    // and refused in decideMcpPending, deny
                    // remains available.
                    list.addView(TextView(context).apply {
                        text = "বিবরণ নেই — না দেখে অনুমতি " +
                            "দেওয়া যাবে না। শুধু ‘না’ বলা যাবে।"
                        textSize = 13f
                        setPadding(0, 0, 0, dp(context, 4))
                    })
                }
                request.expiresAt?.let { expiresAt ->
                    list.addView(TextView(context).apply {
                        text = when {
                            expiryMs != null && expiryMs <= nowMs ->
                                "মেয়াদ শেষ হয়ে গেছে: $expiresAt" +
                                    " — অনুমতি দেওয়া যাবে না।" +
                                    " শুধু ‘না’ বলা যাবে।"
                            expiryMs == null ->
                                "মেয়াদ শেষ: $expiresAt" +
                                    " (সময় বোঝা যায়নি —" +
                                    " অনুমতি দেওয়া যাবে না।)"
                            else -> "মেয়াদ শেষ: $expiresAt"
                        }
                        textSize = 13f
                        setPadding(0, 0, 0, dp(context, 4))
                    })
                }
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                row.addView(AppCompatButton(context).apply {
                    text = "অনুমতি দিলাম"
                    // Blank preview / expired / unreadable
                    // expiry: approve disabled (decide also
                    // refuses); the deny button stays enabled.
                    isEnabled = !mcpControlBusy &&
                        approveBlockReason == null
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f,
                    )
                    setOnClickListener {
                        decideMcpPending(request, approve = true)
                    }
                })
                row.addView(AppCompatButton(context).apply {
                    text = "না"
                    isEnabled = !mcpControlBusy
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f,
                    )
                    setOnClickListener {
                        decideMcpPending(request, approve = false)
                    }
                })
                list.addView(row)
            }
        }
        list.addView(AppCompatButton(context).apply {
            text = "আবার দেখুন"
            isEnabled = !mcpControlBusy
            setOnClickListener { loadMcpPending() }
        })
        if (!mcpPendingStarted) {
            mcpPendingStarted = true
            loadMcpPending()
        }
        if (!mcpRefreshStarted) {
            mcpRefreshStarted = true
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        // Empty message = no relevance narrowing:
                        // the status read counts every enabled
                        // server's tools (site S3 list contract).
                        Wiring.mcpToolHandler(context).refresh("")
                    }
                }
                render()
            }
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
            // Same orphan guard as onDestroyView for hosts that
            // detach the view without destroying the fragment:
            // a modal dialog must not outlive its host view.
            // Context-checked so a stale detach cannot kill a
            // dialog opened by the recreated host.
            dismissActiveConnectorDialog(context)
        }
    })
    return scroll
}

/**
 * Expiry stamp of a pending MCP control request as epoch ms,
 * or null when the server sent none or the stamp cannot be
 * read. Accepts the site shapes: ISO instant/offset text, a
 * naive ISO date-time (read as UTC — the fail-closed side),
 * and epoch seconds or milliseconds (numeric text, including
 * a JSON number stringified by SiteClient). Pure;
 * unit-tested.
 */
internal fun mcpControlExpiryEpochMs(expiresAt: String?): Long? {
    val raw = expiresAt?.trim()?.takeIf { it.isNotEmpty() }
        ?: return null
    raw.toDoubleOrNull()?.let { epoch ->
        if (!epoch.isFinite()) return null
        // Seconds vs milliseconds: epoch seconds stay below
        // 1e11 until the year 5138; milliseconds are ~1.7e12.
        val ms = if (kotlin.math.abs(epoch) < 100_000_000_000.0) {
            epoch * 1_000.0
        } else {
            epoch
        }
        return ms.toLong()
    }
    runCatching { Instant.parse(raw).toEpochMilli() }
        .getOrNull()?.let { return it }
    runCatching { OffsetDateTime.parse(raw).toInstant() }
        .getOrNull()?.let { return it.toEpochMilli() }
    return runCatching {
        LocalDateTime.parse(raw.replace(' ', 'T'))
            .toInstant(ZoneOffset.UTC).toEpochMilli()
    }.getOrNull()
}

/**
 * Why approving [request] must be refused at [nowMs], in
 * Bengali, or null when approval may proceed. Fail-closed: a
 * blank preview (nothing shown to approve), an expiry already
 * past, or an expiry stamp that cannot be read all block
 * approval. Deny is never blocked by this — the caller only
 * consults it for approve, so such a request can always be
 * refused. Pure; unit-tested.
 */
internal fun mcpControlApproveBlockReasonBn(
    request: SiteClient.McpControlRequest,
    nowMs: Long,
): String? {
    if (request.preview.isBlank()) {
        return "বিবরণ নেই — না দেখে অনুমতি দেওয়া যাবে না। " +
            "শুধু ‘না’ বলা যাবে।"
    }
    val expiresAt = request.expiresAt
    if (expiresAt.isNullOrBlank()) return null
    val expiryMs = mcpControlExpiryEpochMs(expiresAt)
        ?: return "মেয়াদের সময় বোঝা যায়নি — অনুমতি " +
            "দেওয়া যাবে না। শুধু ‘না’ বলা যাবে।"
    if (expiryMs <= nowMs) {
        return "মেয়াদ শেষ — অনুমতি দেওয়া যাবে না। " +
            "শুধু ‘না’ বলা যাবে।"
    }
    return null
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

/**
 * Single active-dialog slot for every dialog this file shows.
 *
 * The 1.5s [connectorDialogMayOpen] window only deduplicates rapid
 * taps on the SAME entry point: different keys (Connect vs Use
 * token vs Change Client ID vs Disconnect), queued clicks
 * dispatched after the first dialog opens, and a recreated host
 * could each stack another modal on top. This slot is the real
 * stack guard — one connector dialog at a time, released on
 * dismiss. A dialog opened from another dialog's button passes
 * [replacingKey] (the parent's key): AlertDialog auto-dismisses
 * the parent only AFTER the click listener returns, so the child
 * must be allowed to take the slot over, and the parent's late
 * dismiss must not clear the child's entry (identity-checked).
 *
 * Main-thread only: every show/dismiss/lifecycle call site here
 * runs on the main thread (lifecycleScope is Main-bound).
 * The WhatsApp pairing dialog lives in WhatsAppPairing.kt and
 * exposes no close callback, so it cannot hold the slot; its
 * entry point still checks the slot before opening.
 */
private class ActiveConnectorDialog(
    val key: String,
    val context: Context,
    val dialog: AlertDialog,
)

private var activeConnectorDialog: ActiveConnectorDialog? = null

/** Slot decision: free, or held by the parent being replaced. Pure. */
internal fun connectorDialogSlotMayShow(
    activeKey: String?,
    replacingKey: String?,
): Boolean = activeKey == null || activeKey == replacingKey

/** True when a dialog may show now; clears a stale (dismissed) entry. */
private fun connectorDialogSlotFree(replacingKey: String? = null): Boolean {
    val active = activeConnectorDialog ?: return true
    if (!active.dialog.isShowing) {
        activeConnectorDialog = null
        return true
    }
    return connectorDialogSlotMayShow(active.key, replacingKey)
}

private fun connectorHostAlive(context: Context): Boolean {
    val activity = context as? Activity ?: return true
    return !activity.isFinishing && !activity.isDestroyed
}

/**
 * Show [dialog] under the single-dialog slot. Returns false —
 * showing nothing — when another connector dialog is already up
 * (and is not the [replacingKey] parent), the host activity is
 * finishing/destroyed, or the window token is already gone
 * (rotation raced the tap); callers with acquired state must
 * release it on false.
 */
private fun showConnectorDialog(
    context: Context,
    dialog: AlertDialog,
    key: String,
    replacingKey: String? = null,
    onDismiss: () -> Unit = {},
): Boolean {
    if (!connectorHostAlive(context)) return false
    if (!connectorDialogSlotFree(replacingKey)) return false
    val entry = ActiveConnectorDialog(key, context, dialog)
    activeConnectorDialog = entry
    dialog.setOnDismissListener {
        if (activeConnectorDialog === entry) activeConnectorDialog = null
        onDismiss()
    }
    return try {
        dialog.show()
        true
    } catch (_: WindowManager.BadTokenException) {
        if (activeConnectorDialog === entry) activeConnectorDialog = null
        false
    }
}

/**
 * Dismiss the active dialog if it belongs to [hostContext]
 * (null = any host). The dismiss listener releases the slot and
 * runs the dialog's own cleanup — for the device flow that
 * cancels the poll, so rotation cannot orphan it.
 */
private fun dismissActiveConnectorDialog(hostContext: Context?) {
    val active = activeConnectorDialog ?: return
    if (hostContext != null && active.context !== hostContext) return
    activeConnectorDialog = null
    if (active.dialog.isShowing) active.dialog.dismiss()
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
    // Built-in Nexus Agent 6682 GitHub App client id: one-click
    // connect needs no setup (install grants repo access).
    val gitHubClientIdSet = isGitHub
    val gitHubAppClient = isGitHub && isGitHubAppClientId(
        config.clientId(def.id) ?: GitHubOAuth.DEFAULT_CLIENT_ID,
    )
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
    // Read once so the status line and the button label below can
    // never disagree about the pairing state.
    val whatsAppState = if (def.isShareOnly) {
        WhatsAppPairingStore(context).load()
    } else {
        WhatsAppPairingState.NotConnected
    }
    card.addView(TextView(context).apply {
        text = statusLineBn(
            def, status, needsConfig, gitHubClientIdSet, googleAccountMismatch,
            whatsAppState = whatsAppState,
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
            text = if (GitHubOAuth.APP_PERMISSION_MARKER in status.grantedScopes &&
                status.verified
            ) {
                "Permissions: Nexus Agent 6682 app installation. " +
                    "Creating new repos needs Repository creation: " +
                    "Read and write on the app."
            } else if (GitHubOAuth.APP_PERMISSION_MARKER in status.grantedScopes) {
                // Authorized but installation not verified (not
                // installed yet, or the check failed): do not claim
                // installation permissions the token may not have.
                "Permissions: Nexus Agent 6682 app — installation not verified yet"
            } else if (status.grantedScopes.isEmpty()) {
                "Permissions: unknown — verify again to check"
            } else {
                "Permissions: " + status.grantedScopes.joinToString(", ") {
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
            "⚠ Old connection with excess permissions (" +
                legacyExcess.joinToString(", ") {
                    oneLineGitHubText(it.substringAfterLast('/'), 60)
                } +
                ") — for safety, disconnect and reconnect; " +
                "repo, read:user are enough for normal work."
        legacyExcess.isNotEmpty() ->
            "⚠ Old connection with excess permissions (" +
                legacyExcess.joinToString(", ") {
                    oneLineGitHubText(it.substringAfterLast('/'), 60)
                } +
                ") — for safety, disconnect and reconnect; only read permission is needed now."
        status.connected && !def.available ->
            "⚠ An old token is stored, but this service's tools are not available yet — " +
                "it is not used; it is best to disconnect and delete it."
        def.isGoogle && config.hasConflictingLegacyGoogleClientIds() ->
            "⚠ Old, differing Google Client IDs were found — save one shared " +
                "Client ID, otherwise some connections may not work."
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
    // "Reconnect"), not only disconnect.
    fun connect() {
        // A queued second click must not open a dialog (or the
        // external WhatsApp pairing dialog) over the one already
        // showing; check before the time guard so a blocked tap
        // does not consume the rapid-tap window either.
        if (!connectorDialogSlotFree()) return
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
            // One-click WhatsApp pairing (server code flow, honest
            // wa.me fallback); the share dialog stays one tap away
            // inside it.
            def.isShareOnly -> showWhatsAppPairingDialog(
                context,
                scope,
                onSendMessage = { showWhatsAppShareDialog(context, def) },
                onStateChanged = rerender,
            )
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
            status.connected && !needsReconnect -> "Disconnect"
            !def.available -> "Coming soon"
            // WhatsApp has no stored credential, so status.connected
            // is always false: the label must follow the pairing
            // state, or a connected WhatsApp still offered
            // "Connect WhatsApp" under a "✓ Connected" status line.
            def.isShareOnly -> whatsAppConnectButtonLabel(whatsAppState)
            needsReconnect -> "Reconnect"
            isGitHub -> "One-click connect"
            needsConfig -> "Configure"
            else -> "Connect"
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
            text = "Disconnect"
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
            text = "Verify again"
            // Pass-5 L5 (ui-rest): in-flight guard outside the
            // view tree; a rerender twin must not start a second
            // verify coroutine.
            isEnabled = "verify:" + def.id !in connectorUiInFlight
            setOnClickListener {
                // Slice I: Verify-again cannot cure an excess-scope
                // grant — only disconnect + clean reconnect can.
                if (excessGrantedScopes(def, status.grantedScopes)
                        .isNotEmpty()
                ) {
                    toast(context, GOOGLE_EXCESS_SCOPE_ERROR)
                    return@setOnClickListener
                }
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
                                toast(context, def.name + " verified ✓")
                            !generationStillCurrent(
                                generation, store.generation(def.id),
                            ) -> toast(
                                context,
                                def.name + " connection changed — check the status on the card",
                            )
                            else -> toast(
                                context,
                                def.name + " verification could not be saved — try again",
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val reason = e.message ?: "Could not verify"
                        if (store.markUnverified(def.id, reason, generation)) {
                            toast(context, def.name + " verification failed — " + reason)
                        } else {
                            toast(
                                context,
                                def.name + " connection changed — check the status on the card",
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
            text = "Verify again"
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
                            "GitHub verified ✓" +
                                (verified.accountLabel?.let { " (" + oneLineGitHubText(it, 100) + ")" }
                                    ?: ""),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        toast(
                            context,
                            "GitHub verification failed — " + oneLineGitHubText(
                                e.message ?: "Could not verify", 300,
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
    if (!gitHubAppClient &&
        workflowOptInVisible(isGitHub, gitHubClientIdSet, status.grantedScopes) &&
        status.connected && status.verified && !status.expired &&
        status.grantedScopes.isNotEmpty()
    ) {
        buttons.add(AppCompatButton(context).apply {
            // Shorter label: the long one ellipsised at 360dp (L4).
            text = "Add workflow"
            setOnClickListener {
                if (!connectorDialogSlotFree()) return@setOnClickListener
                if (!connectorDialogMayOpen(
                        connectorDialogLastOpenedAt, "workflow:" + def.id,
                        System.currentTimeMillis(),
                    )
                ) {
                    return@setOnClickListener
                }
                // Destructive-like (replaces the current
                // credential, grants workflow push), so this
                // card stays — in Bengali (owner order).
                val workflowDialog = AlertDialog.Builder(context)
                    .setTitle("ওয়ার্কফ্লো অনুমতি যোগ করবেন?")
                    .setMessage(
                        "এই অনুমতি (workflow scope) থাকলে টোকেনটি " +
                            "CI ওয়ার্কফ্লো ফাইল (.github/workflows) " +
                            "পুশ করতে পারবে — আর সেই ওয়ার্কফ্লো " +
                            "Actions secrets নিয়ে চলতে পারে। শুধু " +
                            "ওয়ার্কফ্লো ফাইল পুশ বা বদলাতে চাইলেই " +
                            "এটি যোগ করুন; সাধারণ রেপো কাজে এটি " +
                            "লাগে না।" +
                            if (status.connected) {
                                // Pass-5 L4: say plainly that the
                                // current credential — a PAT
                                // included — is replaced by a broad
                                // OAuth token.
                                "\n\nআপনাকে আবার সাইন ইন করতে হবে " +
                                    "এবং বর্তমান সংযোগটি (যেকোনো " +
                                    "টোকেন/PAT সহ) repo, read:user, " +
                                    "workflow অনুমতিসহ একটি OAuth " +
                                    "টোকেন দিয়ে বদলে যাবে। অন্য " +
                                    "GitHub অ্যাকাউন্ট দিয়ে সাইন ইন " +
                                    "করলে সংযোগটি সেই অ্যাকাউন্টের " +
                                    "হয়ে যাবে।"
                            } else {
                                ""
                            },
                    )
                    .setPositiveButton("হ্যাঁ, যোগ করুন") { _, _ ->
                        showGitHubDeviceFlow(
                            context, store, config, scope,
                            scopes = GitHubOAuth.WORKFLOW_SCOPES,
                            replacingDialogKey = "workflow:" + def.id,
                        )
                    }
                    .setNegativeButton("না", null)
                    .create()
                showConnectorDialog(
                    context, workflowDialog, "workflow:" + def.id,
                )
            }
        })
    }

    // Always offer Client ID editing for OAuth connectors, connected
    // or not (pass-2 M3: hiding it trapped users with a wrong id).
    // Changing it while connected asks to disconnect first.
    if (def.isOAuth && def.available) {
        buttons.add(AppCompatButton(context).apply {
            text = if (needsConfig) "Set Client ID" else "Change Client ID"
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
            text = "Reconnect"
            setOnClickListener { connect() }
        })
        buttons.add(AppCompatButton(context).apply {
            text = "Use token"
            setOnClickListener { showPatDialog(context, def, store, config, scope) }
        })
    }
    if (isGitHub) {
        // Nexus Agent 6682 GitHub App installation: choose which
        // repositories the app may access (one tap, GitHub page).
        buttons.add(AppCompatButton(context).apply {
            text = "Install app"
            setOnClickListener { openUrl(context, GitHubOAuth.INSTALL_URL) }
        })
    }
    if (isGitHub && (!status.connected || needsReconnect)) {
        // Fallbacks stay one tap away: PAT paste, and the one-time
        // OAuth App Client ID that enables the one-click flow.
        buttons.add(AppCompatButton(context).apply {
            text = "Use token"
            setOnClickListener { showPatDialog(context, def, store, config, scope) }
        })
        buttons.add(AppCompatButton(context).apply {
            text = if (gitHubClientIdSet) "Change Client ID" else "Set Client ID"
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
/**
 * Install button inside the GitHub device-flow dialog: only for
 * GitHub App clients, whose token needs an installation as well
 * as approval (an OAuth App flow has nothing to install). Pure;
 * unit-tested.
 */
internal fun gitHubDeviceInstallButtonVisible(
    clientId: String?,
): Boolean = clientId != null && isGitHubAppClientId(clientId)

/**
 * Toast after a GitHub connect completes. A credential saved
 * unverified (App authorized but not installed, or verification
 * incomplete) must not toast a plain "connected ✓": it names the
 * reason and that tools stay disabled until Verify again passes.
 * Pure; unit-tested.
 */
internal fun gitHubConnectedToast(status: ConnectorStatus): String {
    val label = status.accountLabel
        ?.let { " (" + oneLineGitHubText(it, 100) + ")" } ?: ""
    if (status.verified) return "GitHub connected ✓" + label
    val reason = status.verifyErrorBn
        ?.let { oneLineGitHubText(it, 300) }
        ?.takeIf { it.isNotBlank() }
    return "GitHub connected" + label + ", but not verified yet" +
        (reason?.let { " — " + it } ?: "") +
        ". Agent tools stay disabled until verification passes."
}

internal fun workflowOptInVisible(
    isGitHub: Boolean,
    clientIdSet: Boolean,
    grantedScopes: List<String>,
): Boolean = isGitHub && clientIdSet && "workflow" !in grantedScopes

/**
 * WhatsApp card button label for the server-confirmed pairing
 * state. Every label opens the same pairing dialog (connect /
 * finish pairing / disconnect / send live there), so "Manage"
 * is the honest connected-state action — never "Connect" under
 * a connected status line. Pure; unit-testable.
 */
internal fun whatsAppConnectButtonLabel(
    state: WhatsAppPairingState,
): String = when (state) {
    is WhatsAppPairingState.Connected -> "Manage WhatsApp"
    is WhatsAppPairingState.AwaitingCode -> "Finish pairing"
    is WhatsAppPairingState.ServerUnavailable,
    is WhatsAppPairingState.Failed -> "Try connect again"
    WhatsAppPairingState.NotConnected -> "Connect WhatsApp"
}

internal fun statusLineBn(
    def: ConnectorDef,
    status: ConnectorStatus,
    needsConfig: Boolean,
    gitHubClientIdSet: Boolean = false,
    googleAccountMismatch: Boolean = false,
    whatsAppState: WhatsAppPairingState = WhatsAppPairingState.NotConnected,
): String = when {
    // Server-confirmed pairing state only (WhatsAppPairingStore);
    // never a locally guessed "connected".
    def.isShareOnly -> whatsAppPairingStatusLine(whatsAppState)
    status.expiredButRefreshable -> buildString {
        append("✓ Connected — the token will renew automatically when it expires")
        status.accountLabel?.let {
            append(" (").append(oneLineGitHubText(it, 100)).append(")")
        }
        if (!status.verified) {
            append(" — ⚠ not verified")
            status.verifyErrorBn?.let {
                append(": ").append(oneLineGitHubText(it, 300))
            }
            append(" (agent tools are disabled)")
        }
        if ("workflow" in status.grantedScopes) {
            append(" — ⚠ workflow permission granted")
        }
        if (googleAccountMismatch) append(" — ⚠ different account in another Google connection")
    }
    status.connected && status.expired ->
        "⚠ Connection expired — reconnect"
    status.connected -> buildString {
        append("✓ Connected")
        if (!status.accountLabel.isNullOrBlank()) {
            append(" (")
                .append(oneLineGitHubText(status.accountLabel, 100))
                .append(")")
        } else if (def.id == Connectors.GOOGLE_DRIVE.id) {
            // drive.file exposes no identity (pass-3 L5): say so instead
            // of implying the account is known/matching.
            append(" (account unknown — Drive does not show the account with this permission)")
        }
        if (!status.verified) {
            append(" — ⚠ token not verified")
            status.verifyErrorBn?.let {
                append(": ").append(oneLineGitHubText(it, 300))
            }
            if (def.isGoogle || def.id == Connectors.GITHUB.id) {
                append(" (agent tools are disabled)")
            }
        }
        if (!def.available) append(" — this service's tools are not available yet")
        // Pass-5 L4: a granted workflow scope must stay visible;
        // it is excluded from the excess-scope warning by design,
        // so without this badge it persisted invisibly.
        if ("workflow" in status.grantedScopes) {
            append(" — ⚠ workflow permission granted")
        }
        if (googleAccountMismatch) append(" — ⚠ different account in another Google connection")
    }
    !def.available -> "⏳ " + def.unavailableReasonBn
    needsConfig ->
        "⚙ Configuration needed: enter an OAuth Client ID first, then you can sign in"
    def.id == Connectors.GITHUB.id && gitHubClientIdSet ->
        "Not connected — connect with one-click GitHub sign-in"
    def.id == Connectors.GITHUB.id ->
        "Not connected — one-click connect needs a one-time Client ID, or connect now with a token"
    def.isOAuth -> "Not connected — sign in to connect"
    else -> "Not connected — connect with a token"
}

/** Honest unavailable state: reason + what is needed, no dead flow. */
private fun showUnavailableDialog(context: Context, def: ConnectorDef) {
    val dialog = AlertDialog.Builder(context)
        .setTitle(def.name + " — coming soon")
        .setMessage(def.unavailableReasonBn + "\n\n" + def.tokenHelpBn)
        .setPositiveButton("Got it", null)
        .create()
    showConnectorDialog(context, dialog, "unavailable:" + def.id)
}

/**
 * WhatsApp stopgap (pass-2 WhatsApp gap, option c): collect an optional
 * number + message and hand off to WhatsApp via wa.me. Nothing is
 * stored, nothing is received, and the copy says so plainly.
 */
private fun showWhatsAppShareDialog(context: Context, def: ConnectorDef) {
    val phoneInput = EditText(context).apply {
        hint = "Number (with country code, e.g. +8801…; leave blank and WhatsApp will ask)"
        inputType = InputType.TYPE_CLASS_PHONE
        setSingleLine(true)
    }
    val messageInput = EditText(context).apply {
        hint = "Write a message"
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
    val dialog = AlertDialog.Builder(context)
        .setTitle("Send via WhatsApp")
        .setView(container)
        .setPositiveButton("Open WhatsApp") { _, _ ->
            val url = whatsAppShareUrl(
                phoneInput.text?.toString(),
                messageInput.text?.toString().orEmpty(),
            )
            if (url == null) {
                toast(context, "Invalid number/message — enter a number with country code (not starting with 01) or a message")
            } else {
                openUrl(context, url)
            }
        }
        .setNegativeButton("Cancel", null)
        .create()
    showConnectorDialog(context, dialog, "whatsapp-share:" + def.id)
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
    val dialog = AlertDialog.Builder(context)
        .setTitle("Connect GitHub")
        .setMessage(
            "One-click connect uses the Nexus Agent 6682 GitHub App. " +
                "First install it on your repositories, then approve " +
                "with the code and you will be connected.\n\n" +
                "Or connect now with a Personal Access Token.",
        )
        .setPositiveButton("Install app") { _, _ ->
            openUrl(context, GitHubOAuth.INSTALL_URL)
        }
        .setNeutralButton("Connect with token") { _, _ ->
            showPatDialog(
                context, def, store, config, scope,
                replacingDialogKey = "github-options:" + def.id,
            )
        }
        .setNegativeButton("Cancel", null)
        .create()
    showConnectorDialog(context, dialog, "github-options:" + def.id)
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
    replacingDialogKey: String? = null,
) {
    // Rotation/host-gone races: never start a poll whose dialog
    // cannot show (dead activity, another dialog holding the
    // slot, or a scope already cancelled by recreation — a job
    // launched into a cancelled scope never runs its body, so
    // its finally would never release the in-flight guard and
    // the button would stay disabled for the process lifetime).
    if (!connectorHostAlive(context) || !scope.isActive) return
    if (!connectorDialogSlotFree(replacingDialogKey)) return
    // Pass-5 L5: one device-flow dialog/poll at a time, guarded
    // outside the view tree (rerender twins cannot stack polls
    // that supersede each other with error toasts).
    if (!tryAcquireConnectorUiAction(connectorUiInFlight, "device-flow")) {
        toast(context, "GitHub sign-in is already in progress — finish the previous window")
        return
    }
    val oauth = GitHubOAuth(context, store, config)
    val codeText = TextView(context).apply {
        text = "Getting code…"
        textSize = 28f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(0, dp(context, 12), 0, dp(context, 12))
    }
    var verificationUrl: String? = null
    var userCode: String? = null
    // App-client flows need an installation as well as approval:
    // the Install button lives IN this dialog (opening it does not
    // dismiss the dialog or cancel the poll), because approving
    // without installing now lands unverified with the install
    // reason instead of a working connection.
    val appClient = gitHubDeviceInstallButtonVisible(
        config.clientId(Connectors.GITHUB.id)
            ?: GitHubOAuth.DEFAULT_CLIENT_ID,
    )
    val container = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(context, 20), dp(context, 8), dp(context, 20), 0)
        addView(TextView(context).apply {
            text = if (appClient) {
                "First install Nexus Agent 6682 on your repositories " +
                    "(Install app button below). Then, when the " +
                    "GitHub page opens, enter this code and approve. " +
                    "Once you approve, the connection will complete here automatically."
            } else {
                "When the GitHub page opens, enter this code and approve. " +
                    "Once you approve, the connection will complete here automatically."
            }
            textSize = 13f
        })
        if (appClient) {
            addView(AppCompatButton(context).apply {
                text = "Install app on repositories"
                setOnClickListener {
                    openUrl(context, GitHubOAuth.INSTALL_URL)
                }
            })
        }
        addView(codeText)
        addView(AppCompatButton(context).apply {
            text = "Copy code"
            setOnClickListener {
                val code = userCode ?: return@setOnClickListener
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                    as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("GitHub code", code))
                Toast.makeText(context, "Code copied", Toast.LENGTH_SHORT).show()
            }
        })
    }
    val dialog = AlertDialog.Builder(context)
        .setTitle("GitHub — one-click connect")
        .setView(container)
        .setPositiveButton("Open GitHub page", null)
        .setNegativeButton("Cancel", null)
        .create()
    // Show FIRST, poll second: previously the job launched before
    // show(), so a show() failure (BadToken on a rotating host)
    // left an orphan poll running with no dialog to cancel it,
    // and a fast code reply could open the browser before the
    // dialog existed. Any dismiss that is not the flow's own
    // success/error settle — Cancel, back, host-gone dismissal
    // from onDestroyView/detach — cancels the poll.
    var job: Job? = null
    var flowSettled = false
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            verificationUrl?.let { openUrl(context, it) }
                ?: toast(context, "The code has not arrived yet; please wait a moment")
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            job?.cancel()
            dialog.dismiss()
        }
    }
    dialog.setOnCancelListener { job?.cancel() }
    val shown = showConnectorDialog(
        context, dialog, "device-flow",
        replacingKey = replacingDialogKey,
        onDismiss = { if (!flowSettled) job?.cancel() },
    )
    if (!shown) {
        connectorUiInFlight.remove("device-flow")
        return
    }
    val pollJob = scope.launch {
        try {
            val device = oauth.startDeviceFlow(scopes)
            // Cancelled/rotated while the code was in flight:
            // never open the browser for a dialog that is gone.
            ensureActive()
            if (!dialog.isShowing) {
                oauth.markCancelled()
                return@launch
            }
            userCode = device.userCode
            verificationUrl = device.verificationUriComplete ?: device.verificationUri
            codeText.text = device.userCode
            // Open GitHub right away; the button re-opens it if needed.
            openUrl(context, verificationUrl!!)
            val status = oauth.pollForToken(device)
            flowSettled = true
            dialog.dismiss()
            toast(context, gitHubConnectedToast(status))
        } catch (e: CancellationException) {
            oauth.markCancelled()
            throw e
        } catch (e: Exception) {
            flowSettled = true
            dialog.dismiss()
            toast(
                context,
                "Could not connect: " + oneLineGitHubText(
                    e.message ?: "Could not connect", 300,
                ),
            )
        } finally {
            connectorUiInFlight.remove("device-flow")
        }
    }
    job = pollJob
    // Release even if the job is cancelled before its body ever
    // starts (scope dying between the isActive check and launch):
    // finally inside the body does not run in that case.
    pollJob.invokeOnCompletion {
        connectorUiInFlight.remove("device-flow")
    }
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
    if (!connectorDialogSlotFree()) return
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
    val dialog = AlertDialog.Builder(context)
        .setTitle(def.name + " — সংযোগ ডিলিট করবেন?")
        .setMessage(
            buildString {
                append("সেভ করা টোকেনটি এই ফোন থেকে ডিলিট করা হবে। ")
                if (def.isGoogle) {
                    append("Google অ্যাকাউন্ট থেকেও অনুমতি বাতিলের চেষ্টা করা হবে। ")
                    if (otherGoogleConnected) {
                        append("অন্য Google সংযোগগুলোতেও প্রভাব পড়তে পারে — " +
                            "দরকার হলে সেগুলো আবার সংযোগ করুন। ")
                    }
                }
                append("আবার সংযোগ করতে নতুন টোকেন/সাইন-ইন লাগবে।")
            },
        )
        .setPositiveButton("হ্যাঁ, ডিলিট করুন") { _, _ ->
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
                        "Disconnecting — reconnect or verify again",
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
                                def.name + " was revoked — this connection may also be affected; verify again",
                                expectedGeneration = siblingGenerations[otherId],
                            )
                        }
                    }
                }
                toast(
                    context,
                    when {
                        connectionChanged ->
                            def.name + " connection changed — check the status on the card"
                        !erased ->
                            def.name + " could not be disconnected — try again"
                        def.isGoogle && revoked ->
                            def.name + " disconnected — permission was also revoked from the Google " +
                                "account"
                        def.isGoogle ->
                            def.name + " disconnected from this phone, but permission could not be revoked from Google " +
                                "— remove it yourself under " +
                                "Third-party access in your Google account"
                        else -> def.name + " disconnected"
                    },
                )
              } finally {
                connectorUiInFlight.remove("disconnect:" + def.id)
                rerender()
              }
            }
        }
        .setNegativeButton("না", null)
        .create()
    // onDismiss also runs on host-gone dismissal, re-enabling the
    // trigger via rerender instead of stranding it disabled.
    if (!showConnectorDialog(
            context, dialog, "disconnect-dialog:" + def.id,
            onDismiss = { if (!confirmed) rerender() },
        )
    ) {
        rerender()
    }
}

private fun showPatDialog(
    context: Context,
    def: ConnectorDef,
    store: ConnectorStore,
    config: ConnectorConfig,
    scope: LifecycleCoroutineScope,
    replacingDialogKey: String? = null,
) {
    // No consumer yet: never collect/store a token that cannot be used
    // or verified (pass-2 H3). GitHub is the only available PAT path.
    if (!def.available) {
        showUnavailableDialog(context, def)
        return
    }
    if (!connectorDialogSlotFree(replacingDialogKey)) return
    if (!connectorDialogMayOpen(
            connectorDialogLastOpenedAt, "pat:" + def.id,
            System.currentTimeMillis(),
        ) || "pat-save:" + def.id in connectorUiInFlight
    ) {
        return
    }
    val input = EditText(context).apply {
        hint = "Paste token"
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
            text = def.tokenHelpBn + "\n\nWhen creating the token, grant: " +
                // Align with device-flow DEFAULT_SCOPES: workflow
                // is opt-in only (needed solely to push workflow
                // files), never demanded up front (github M4).
                if (def.id == Connectors.GITHUB.id) {
                    "repo, read:user (add workflow separately only if you want to push workflow " +
                        "files)"
                } else {
                    def.scopes.joinToString(", ")
                }
            textSize = 13f
        })
        addView(input)
        def.tokenHelpUrl?.let { url ->
            addView(AppCompatButton(context).apply {
                text = "Open token creation page"
                gravity = Gravity.START
                setOnClickListener { openUrl(context, url) }
            })
        }
    }

    val dialog = AlertDialog.Builder(context)
        .setTitle("Connect ${def.name}")
        .setView(container)
        .setPositiveButton("Connect") { _, _ ->
            val token = input.text?.toString()?.trim().orEmpty()
            input.text?.clear()
            if (token.isEmpty()) {
                Toast.makeText(context, "Token is empty — paste something", Toast.LENGTH_SHORT).show()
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
                        toast(context, gitHubConnectedToast(status))
                    } else if (ServiceConnectors.isService(def.id)) {
                        ServiceConnectorClient(context).verifyAndSave(def, token)
                        toast(context, "${def.name} connected \u2713")
                    } else {
                        store.saveToken(def.id, token, verified = false)
                        toast(context, "${def.name} connected (token not verified)")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    toast(
                        context,
                        "Could not connect: " + oneLineGitHubText(
                            e.message ?: "Could not connect", 300,
                        ),
                    )
                } finally {
                    connectorUiInFlight.remove("pat-save:" + def.id)
                }
            }
        }
        .setNegativeButton("Cancel", null)
        .create()
    showConnectorDialog(
        context, dialog, "pat:" + def.id,
        replacingKey = replacingDialogKey,
    )
}

private fun showClientIdDialog(
    context: Context,
    def: ConnectorDef,
    store: ConnectorStore,
    config: ConnectorConfig,
    scope: LifecycleCoroutineScope,
    rerender: () -> Unit,
    replacingDialogKey: String? = null,
) {
    if (!connectorDialogSlotFree(replacingDialogKey)) return
    if (!connectorDialogMayOpen(
            connectorDialogLastOpenedAt, "client-id:" + def.id,
            System.currentTimeMillis(),
        )
    ) {
        return
    }
    val input = EditText(context).apply {
        hint = "OAuth Client ID"
        // S9: pre-fill only a pasted override. A built-in id
        // stays out of the field (and out of prefs); blank
        // means "use the built-in one".
        setText(config.pastedClientId(def.id).orEmpty())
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
                "For one-click connect, create a GitHub OAuth App once:\n" +
                    "GitHub → Settings → Developer settings → OAuth Apps → New OAuth App।\n" +
                    "Use any Homepage URL (e.g. https://github.com), " +
                    "and any Authorization callback URL — it is not used in the device flow.\n" +
                    "After creating the app, enable “Enable Device Flow” and enter its Client ID here.\n" +
                    "The Client Secret is not needed here; do not enter it."
            } else {
                def.tokenHelpBn +
                if (def.isGoogle) {
                    // Android-type client: no redirect URI exists to
                    // register in Cloud Console; Google derives it from
                    // the client ID. Showing websitebuilder://oauth/<id>
                    // here (the old text) sent users to register a URI
                    // Google can never accept.
                    (if (config.hasBuiltInGoogleClientId() &&
                        config.pastedClientId(def.id) == null
                    ) {
                        "\n\nThis app build already has the Client ID built in — " +
                            "leave this blank and tap Connect; paste only to override it."
                    } else {
                        ""
                    }) +
                    "\n\nThe Client Secret is not needed here; do not enter it."
                } else {
                    "\n\nUse this Redirect URI: " + def.redirectUri +
                        "\nThe Client Secret is not needed here; do not enter it."
                }
            }
            textSize = 13f
        })
        addView(input)
        def.tokenHelpUrl?.let { url ->
            addView(AppCompatButton(context).apply {
                text = "Open Client ID creation page"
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
            toast(context, "Client ID could not be saved — try again")
            return false
        }
        rerender()
        if (!announce) return true
        val saved = config.clientId(def.id)
        toast(
            context,
            when {
                saved == null -> "Client ID deleted"
                // S9: cleared paste, built-in id now effective.
                def.isGoogle && config.pastedClientId(def.id) == null &&
                    config.hasBuiltInGoogleClientId() &&
                    googleRedirectResolvesToThisApp(context, def, saved) ->
                    "Using the Client ID built into this app — now tap Connect"
                // Pass-2 H2: warn immediately when this build's manifest
                // scheme cannot deliver the redirect for the saved id.
                def.isGoogle && !googleRedirectResolvesToThisApp(context, def, saved) ->
                    "Client ID saved, but it does not match this app build — " +
                        "sign-in will not be able to return to the app. Enter the " +
                        "GOOGLE_OAUTH_CLIENT_ID used when building the app" +
                        (if (config.hasBuiltInGoogleClientId()) {
                            ", or clear the field to use the built-in one."
                        } else {
                            "."
                        })
                else -> "Client ID saved — now tap Connect"
            },
        )
        return true
    }

    val dialog = AlertDialog.Builder(context)
        .setTitle(def.name + " — configuration")
        .setView(container)
        .setPositiveButton("Save") { _, _ ->
            val rawValue = input.text?.toString()
            input.text?.clear()
            // Pass-3 M1: validate FIRST — a typo must never cost the
            // user their live connections.
            val validationError = clientIdValidationErrorBn(def, rawValue)
            if (validationError != null) {
                toast(context, validationError)
                return@setPositiveButton
            }
            val changed = config.clientIdAfterSave(def, rawValue) !=
                config.clientId(def.id)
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
                val confirmDialog = AlertDialog.Builder(context)
                    .setTitle("Client ID বদলালে সংযোগগুলো ডিলিট হবে")
                    .setMessage(
                        "সেভ করা টোকেনগুলো পুরনো Client ID-র সঙ্গে বাঁধা। " +
                            "নতুন ID সেভ হলে, " +
                            (if (def.isGoogle) {
                                "Google থেকে অনুমতি বাতিল হবে এবং "
                            } else {
                                "সেভ করা টোকেন ডিলিট হবে এবং "
                            }) +
                            affected.joinToString(", ") { it.name } +
                            "-এর সংযোগ বিচ্ছিন্ন হবে; তারপর আবার সংযোগ করতে হবে।",
                    )
                    .setPositiveButton("হ্যাঁ, ডিলিট করে সেভ করুন") { _, _ ->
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
                                "A previous Client ID change is still in progress — try again when it finishes",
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
                            if (config.clientIdAfterSave(def, rawValue) ==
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
                                    context, def,
                                    config.clientIdAfterSave(def, rawValue),
                                    victims, identities,
                                )
                            ) {
                                toast(
                                    context,
                                    "Could not start saving — try again",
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
                                        "Client ID changed — reconnect",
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
                                    context, def,
                                    config.clientIdAfterSave(def, rawValue),
                                    victims, identities,
                                )
                                for (victim in swept) {
                                    if (victim.isGoogle) {
                                        store.markUnverified(
                                            victim.id,
                                            "Client ID changed — reconnect",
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
                                        "Some connections could not be disconnected — this will retry automatically, or you can do it from the card"
                                    revokeFailed ->
                                        "Disconnected, but permission could not be revoked from Google " +
                                            "— remove it yourself under Third-party " +
                                            "access in your Google account"
                                    else -> "Old connection disconnected — reconnect with the new Client ID"
                                },
                            )
                        }
                        // Runs even if the job is cancelled before
                        // its body starts, so the token never sticks.
                        flowJob.invokeOnCompletion {
                            pendingFlowActive.set(false)
                        }
                    }
                    .setNegativeButton("না", null)
                    .create()
                // Takes the slot over from the Client ID dialog
                // being auto-dismissed; if it somehow cannot
                // show, say so instead of silently dropping the
                // save the user just confirmed.
                if (!showConnectorDialog(
                        context, confirmDialog,
                        "client-id-confirm:" + def.id,
                        replacingKey = "client-id:" + def.id,
                    )
                ) {
                    toast(context, "Client ID was not saved — try again")
                }
            }
        }
        .setNegativeButton("Cancel", null)
        .create()
    showConnectorDialog(
        context, dialog, "client-id:" + def.id,
        replacingKey = replacingDialogKey,
    )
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
    // S9: the EFFECTIVE id after the save (blank Google paste
    // resolves to the built-in id), so replay's match check
    // compares like with like.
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
                        "Some connections from the previous Client ID change could not be " +
                            "disconnected — this will retry automatically"
                    } else {
                        "Old connections from the previous Client ID change have been " +
                            "disconnected — reconnect with the new Client ID"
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
 * at build time from GOOGLE_OAUTH_CLIENT_ID (or a placeholder); the
 * runtime id is that same built-in value (S9) or a pasted override.
 * Asking PackageManager whether
 * the redirect intent resolves to this app compares the two.
 * Own-package visibility always applies.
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
        Toast.makeText(context, "No browser found", Toast.LENGTH_SHORT).show()
    }
}

private fun toast(context: Context, message: String) =
    Toast.makeText(context, message, Toast.LENGTH_LONG).show()

private fun dp(context: Context, value: Int): Int =
    (value * context.resources.displayMetrics.density).toInt()

/**
 * OAuth 2.0 authorization-code + PKCE flow (public client, no secret).
 *
 * [launch] opens the provider sign-in in a Custom Tab (S9,
 * androidx.browser) so the user stays in-app context; browsers
 * without a Custom Tabs provider fall back to plain ACTION_VIEW
 * inside the library. The redirect/callback path is unchanged.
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
                    def.name + " cannot be connected this way"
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
                    "Client ID format is incorrect — enter an Android client ID " +
                        "(ending in .apps.googleusercontent.com)"
                } else {
                    "Configure the Client ID first"
                },
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        // Pass-2 H2: runtime id vs build-time manifest scheme. If this
        // build cannot receive the redirect (placeholder or different
        // id baked in), Google would dead-end in the browser with no
        // error anywhere. Refuse here, before leaving.
        if (def.isGoogle && !googleRedirectResolvesToThisApp(context, def, clientId)) {
            Toast.makeText(
                context,
                "This Client ID does not match this app build — after sign-in, " +
                    "it will not be able to return to the app. Enter the " +
                    "GOOGLE_OAUTH_CLIENT_ID used when building the app" +
                    (if (config.hasBuiltInGoogleClientId()) {
                        ", or clear the pasted ID to use the built-in one."
                    } else {
                        ", or rebuild the app with that ID."
                    }),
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
                "Could not start sign-in — try again",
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

        val customTab = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .build()
        if (context !is Activity) {
            customTab.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            customTab.launchUrl(context, uri)
        } catch (e: ActivityNotFoundException) {
            // Pass-3 L3: no browser opened, so the handshake must not
            // stay valid for its full 10-minute window.
            store.clearOAuthHandshake(def.id)
            Toast.makeText(context, "No browser found", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Exchange the authorization code from the redirect URI for tokens and
     * store them encrypted. The handshake is only consumed after the
     * state nonce matches (pass-2 L1), granted scopes are checked
     * (M2), and Google connectors are marked verified only after a real
     * read-only API call answers (H1). Provider error text is mapped to
     * fixed English strings, never reflected into the UI.
     */
    suspend fun handleCallback(
        context: Context,
        store: ConnectorStore,
        config: ConnectorConfig,
        uri: Uri,
    ): Result<ConnectorDef> = withContext(Dispatchers.IO) {
        try {
            val connectorId = uri.lastPathSegment
                ?: throw IllegalArgumentException("No connector id in the redirect URI")
            val def = Connectors.byId(connectorId)
                ?: throw IllegalArgumentException("Unknown connector")
            if (!def.available || !def.isOAuth) {
                throw IllegalStateException(
                    def.name + " cannot be connected yet — " + def.unavailableReasonBn,
                )
            }
            // Peek first, consume only on a matching state: any app or
            // website can fire the BROWSABLE custom-scheme intent, and
            // consume-first let a bogus redirect kill a legitimate
            // in-progress sign-in (pass-2 L1). A matching state is
            // single-use whatever happens next.
            val pending = store.peekOAuthHandshake(def.id)
                ?: throw IllegalStateException("No sign-in in progress found — try again")
            val givenState = uri.getQueryParameter("state").orEmpty()
            require(
                MessageDigest.isEqual(
                    givenState.toByteArray(Charsets.UTF_8),
                    pending.state.toByteArray(Charsets.UTF_8),
                ),
            ) {
                "State did not match — cancelled for security"
            }
            val handshake = store.consumeOAuthHandshake(def.id, expectedState = pending.state)
                ?: throw IllegalStateException("No sign-in in progress found — try again")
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
                    "Connection changed — reconnect from the card",
                )
            }
            val verifier = handshake.codeVerifier
            uri.getQueryParameter("error")?.let { providerError ->
                throw IllegalStateException(
                    if (providerError == "access_denied") {
                        "Sign-in was cancelled — it cannot connect without permission"
                    } else {
                        "Sign-in failed — try again"
                    },
                )
            }
            val code = uri.getQueryParameter("code")
                ?: throw IllegalStateException("No authorization code in the redirect")
            // Pinned at launch; config edits mid-flow cannot break the
            // exchange or mix a new client_id with an old redirect (M3).
            val clientId = handshake.clientId ?: config.clientId(def.id)
                ?: throw IllegalStateException("Client ID is not configured")
            val tokenEndpoint = def.tokenEndpoint
                ?.takeIf { Http.isAllowedUrl(it) }
                ?: throw IllegalStateException(def.name + " has no token endpoint")
            // Must repeat the authorization request's redirect_uri
            // byte-for-byte; the handshake pinned it at launch time.
            val redirectUri = handshake.redirectUri ?: def.redirectUriFor(clientId)
                ?: throw IllegalStateException("Client ID format is incorrect")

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
                        "Could not obtain token (HTTP " + response.code + ") — " +
                            "check the Client ID and Cloud Console setup and try again",
                    )
                }
                val accessToken = json?.str("access_token")?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException(
                        "No token received — sign in again and try again",
                    )
                // Granular consent: the user may have unchecked scopes.
                // A partial grant is a failed connect, not a verified
                // one that 403s later (pass-2 M2).
                val grantedScope = json.str("scope")
                val missing = missingGrantedScopes(def.scopes, grantedScope)
                if (missing.isNotEmpty()) {
                    throw IllegalStateException(
                        "Not all permissions were checked — reconnect and " +
                            "grant all permissions",
                    )
                }
                // Slice I: excess is the mirror failure — Google
                // granting more than the read-only scopes asked for
                // (a remembered broader grant) must not be saved
                // and verified; refuse before the token lands.
                if (googleExcessGrantedScopes(def, grantedScope)
                        .isNotEmpty()
                ) {
                    throw IllegalStateException(GOOGLE_EXCESS_SCOPE_ERROR)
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
                        "Connection changed — check the status on the card and try again",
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
                        val reason = "refresh token could not be saved — reconnect"
                        store.markUnverified(def.id, reason, savedGeneration)
                        throw IllegalStateException(
                            def.name + " connected, but verification failed — " + reason +
                                ". Tap ‘Verify again’ on the connector card.",
                        )
                    }
                    if (!store.markVerified(def.id, label, savedGeneration)) {
                        val reason = "Verification result could not be saved"
                        store.markUnverified(def.id, reason, savedGeneration)
                        throw IllegalStateException(
                            def.name + " connected, but verification failed — " + reason +
                                ". Tap ‘Verify again’ on the connector card.",
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    throw e
                } catch (e: Exception) {
                    val reason = e.message ?: "Could not verify"
                    store.markUnverified(def.id, reason, savedGeneration)
                    throw IllegalStateException(
                        def.name + " connected, but verification failed — " + reason +
                            ". Tap ‘Verify again’ on the connector card.",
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
