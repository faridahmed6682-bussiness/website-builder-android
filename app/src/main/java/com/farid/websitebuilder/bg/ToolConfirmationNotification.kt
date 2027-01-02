package com.farid.websitebuilder.bg

import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.farid.websitebuilder.R
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/**
 * Background confirmation for spoken (live-call) turns: when the app
 * is not in front, the in-app dialog cannot be answered, so the exact
 * pending tool call is offered as a notification with approve / deny
 * actions instead of being auto-denied unseen.
 *
 * Fail-closed binding, by construction:
 *  - every request mints a fresh random token; the approve/deny/
 *    dismiss PendingIntents carry only that token (never the tool
 *    arguments), are explicit-component and FLAG_IMMUTABLE, and the
 *    receiver is exported=false in the manifest, so no other app can
 *    resolve a pending call;
 *  - resolving is one-shot: [PendingToolConfirmations.resolve]
 *    removes the token atomically, so a replayed or double-tapped
 *    action, or an action tapped after timeout/cancel, is a no-op;
 *  - swipe-dismiss resolves as DECLINED; tapping the body only
 *    opens the app and neither resolves nor dismisses it (no
 *    auto-cancel, or the wait would be stranded with no way to
 *    answer); timeout/cancellation of the
 *    waiting turn removes the token and cancels the notification,
 *    and a denied notification permission / deleted channel returns
 *    UNAVAILABLE without posting — nobody approving never approves;
 *  - the notification is VISIBILITY_SECRET: it does not appear on
 *    the lock screen at all, so approving requires an unlocked
 *    phone, the same bar as the in-app dialog. The body is the
 *    engine's already-redacted confirmation summary/detail.
 *
 * This file deliberately knows nothing about chat/ types: the wiring
 * layer passes plain strings and maps [Outcome] to its own enum.
 */
object ToolConfirmationNotification {

    enum class Outcome { APPROVED, DECLINED, UNAVAILABLE }

    /**
     * Post the approve/deny notification for one pending call and
     * suspend until the user taps an action, dismisses it, or the
     * caller is cancelled (engine confirmation timeout / turn stop).
     */
    suspend fun confirm(
        context: Context,
        chatId: String?,
        title: String,
        body: String,
        // Owner order: delete/destructive cards are in Bengali.
        // Generic default: a merge/deploy/payment must never
        // inherit a delete label by omission.
        approveLabel: String = "হ্যাঁ, অনুমতি দিলাম",
        denyLabel: String = "না",
    ): Outcome {
        val appContext = context.applicationContext
        Notifications.ensureChannels(appContext)
        if (!Notifications.canPost(
                appContext, Notifications.CHANNEL_AGENT_NEEDS_INPUT,
            )
        ) {
            // Permission denied or channel deleted/disabled: the
            // user could never answer, so do not pretend to ask.
            return Outcome.UNAVAILABLE
        }
        val token = UUID.randomUUID().toString()
        val deferred = PendingToolConfirmations.register(token)
        val notificationId = notificationId(token)
        val posted = Notifications.notifySafe(
            appContext,
            notificationId,
            buildNotification(
                appContext, token, chatId, title, body,
                approveLabel, denyLabel,
            ),
        )
        if (!posted) {
            PendingToolConfirmations.cancel(token)
            return Outcome.UNAVAILABLE
        }
        return try {
            deferred.await()
        } catch (e: CancellationException) {
            // Timeout / turn stopped: the token dies with the wait,
            // so a late tap on a stale notification approves nothing.
            PendingToolConfirmations.cancel(token)
            Notifications.cancel(appContext, notificationId)
            throw e
        } finally {
            Notifications.cancel(appContext, notificationId)
        }
    }

    internal fun notificationId(token: String): Int =
        5_000_000 + (token.hashCode() and 0xFFFFF)

    private fun buildNotification(
        context: Context,
        token: String,
        chatId: String?,
        title: String,
        body: String,
        approveLabel: String,
        denyLabel: String,
    ): Notification {
        val channel = Notifications.CHANNEL_AGENT_NEEDS_INPUT
        return NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            // Secret: nothing on the lock screen, actions included;
            // approving needs an unlocked phone (see file doc).
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            // Never auto-cancel: tapping the body only opens the
            // app — it resolves nothing and does not fire the
            // delete intent, so auto-cancel would dismiss the
            // sole approve/deny surface and strand the suspended
            // confirmation until timeout. The notification stays
            // until an action/dismiss resolves it, or the wait
            // ends and confirm() cancels it explicitly.
            .setAutoCancel(false)
            .setContentIntent(
                Notifications.openAppPendingIntent(
                    context,
                    notificationId(token),
                    chatId = chatId,
                ),
            )
            .addAction(
                R.drawable.ic_stat_notification,
                approveLabel,
                actionPendingIntent(context, token, approve = true),
            )
            .addAction(
                R.drawable.ic_stat_notification,
                denyLabel,
                actionPendingIntent(context, token, approve = false),
            )
            // Swipe-dismiss is an explicit no, never a silent yes.
            .setDeleteIntent(dismissPendingIntent(context, token))
            .build()
    }

    private fun actionPendingIntent(
        context: Context,
        token: String,
        approve: Boolean,
    ): PendingIntent {
        val intent = Intent(
            context, ToolConfirmationReceiver::class.java,
        ).apply {
            action = if (approve) {
                ToolConfirmationReceiver.ACTION_APPROVE
            } else {
                ToolConfirmationReceiver.ACTION_DENY
            }
            // PendingIntent identity ignores extras: the per-token
            // data URI is what keeps two pending calls (and approve
            // vs deny) from collapsing into one intent.
            data = Uri.parse(
                "wbconfirm://$token/" + if (approve) "approve" else "deny",
            )
            putExtra(ToolConfirmationReceiver.EXTRA_TOKEN, token)
        }
        return PendingIntent.getBroadcast(
            context,
            notificationId(token) + if (approve) 1 else 2,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun dismissPendingIntent(
        context: Context,
        token: String,
    ): PendingIntent {
        val intent = Intent(
            context, ToolConfirmationReceiver::class.java,
        ).apply {
            action = ToolConfirmationReceiver.ACTION_DENY
            data = Uri.parse("wbconfirm://$token/dismiss")
            putExtra(ToolConfirmationReceiver.EXTRA_TOKEN, token)
        }
        return PendingIntent.getBroadcast(
            context,
            notificationId(token) + 3,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/**
 * One-shot registry binding a notification token to the exact
 * suspended confirmation waiting on it. Pure (no Android types) so
 * the one-shot / unknown-token / cancel semantics are unit-testable.
 */
object PendingToolConfirmations {

    private val pending =
        ConcurrentHashMap<String, CompletableDeferred<ToolConfirmationNotification.Outcome>>()

    fun register(
        token: String,
    ): CompletableDeferred<ToolConfirmationNotification.Outcome> {
        val deferred =
            CompletableDeferred<ToolConfirmationNotification.Outcome>()
        // A token collision must never hijack another call's wait:
        // the loser gets an already-declined deferred.
        if (pending.putIfAbsent(token, deferred) != null) {
            deferred.complete(
                ToolConfirmationNotification.Outcome.DECLINED,
            )
        }
        return deferred
    }

    /**
     * Resolve [token] exactly once. Returns false for an unknown,
     * already-resolved, or cancelled token — a stale/replayed tap
     * approves nothing.
     */
    fun resolve(
        token: String,
        outcome: ToolConfirmationNotification.Outcome,
    ): Boolean {
        val deferred = pending.remove(token) ?: return false
        return deferred.complete(outcome)
    }

    /** Drop [token] without resolving (timeout / turn stopped). */
    fun cancel(token: String) {
        pending.remove(token)?.cancel()
    }

    internal fun pendingCount(): Int = pending.size
}

/**
 * Approve/deny/dismiss taps for [ToolConfirmationNotification].
 * Declared exported=false in the manifest; only this app's own
 * immutable PendingIntents can reach it, and each carries the
 * one-shot token of the exact call it answers.
 */
class ToolConfirmationReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val token = intent?.getStringExtra(EXTRA_TOKEN)
            ?.takeIf { it.isNotBlank() } ?: return
        val outcome = when (intent.action) {
            ACTION_APPROVE ->
                ToolConfirmationNotification.Outcome.APPROVED
            ACTION_DENY ->
                ToolConfirmationNotification.Outcome.DECLINED
            else -> return
        }
        PendingToolConfirmations.resolve(token, outcome)
        Notifications.cancel(
            context.applicationContext,
            ToolConfirmationNotification.notificationId(token),
        )
    }

    companion object {
        const val ACTION_APPROVE =
            "com.farid.websitebuilder.bg.TOOL_CONFIRM_APPROVE"
        const val ACTION_DENY =
            "com.farid.websitebuilder.bg.TOOL_CONFIRM_DENY"
        const val EXTRA_TOKEN = "tool_confirm_token"
    }
}
