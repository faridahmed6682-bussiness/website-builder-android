package com.farid.websitebuilder.bg

import androidx.core.app.NotificationCompat
import com.farid.websitebuilder.R
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Firebase Cloud Messaging entry point.
 *
 * - [onNewToken]: hands the token to [PushTokenRegistrar] (encrypted
 *   on-device store + Firestore `nexus_users/{uid}/devices` upload
 *   when signed in). The token is never logged.
 * - [onMessageReceived]: turns a push into a local notification on the
 *   `agent_done` channel (`agent_needs_input`, HIGH, for needs-input —
 *   BG-07; see [Notifications]), with deep-link
 *   extras the launcher activity already understands (`bg_chat_id`,
 *   `bg_job_id`) plus every data key forwarded as a `push_<key>` extra.
 *
 * Expected data payload (all optional):
 *   title, body          — alert text (falls back to the notification
 *                          payload, then to Bengali defaults)
 *   chat_id / session_id — chat to open on tap
 *   job_id               — agent job the alert belongs to (also the
 *                          notification id seed, so updates replace)
 *   type                 — e.g. agent_done / agent_failed / needs_input;
 *                          needs_input raises priority
 *   needs_input          — "true" also raises priority
 *
 * Sender requirements (BG-14, server side): send DATA payloads (a
 * background notification-payload push is displayed by FCM itself and
 * its tap intent carries raw data keys, not `bg_chat_id`, so deep
 * linking is lost), and send needs_input pushes at high FCM priority
 * so they break Doze. P5-BG-11: do NOT duplicate a local
 * resume/needs-input prompt for the same job — pushes post on their
 * own id range ([Notifications.pushId]) so they cannot replace the
 * local prompt, and an `interrupted`/`resume` type push carries the
 * resume flag so its tap resumes instead of only opening the chat.
 *
 * Notification-payload messages received while the app is backgrounded are
 * displayed by the system/FCM itself (on the manifest's
 * default_notification_channel_id = agent_done) and do not reach this
 * method; data-payload messages and foreground messages do. Senders
 * should prefer data payloads so the deep-link extras above are honoured
 * in every state.
 *
 * Graceful when Firebase is not configured: without google-services.json
 * FCM never starts this service, and the rest of the app (local
 * notifications from [AgentWorkService]) is unaffected.
 */
/** Parsed push payload; see [parsePushPayload]. */
internal data class PushPayload(
    val title: String,
    val body: String,
    val chatId: String?,
    val jobId: String?,
    val needsInput: Boolean,
    val resumeJob: Boolean,
    val extras: Map<String, String>,
)

/**
 * Normalise an FCM data payload. Sender payloads are not perfectly
 * disciplined: ids arrived with surrounding whitespace (the deep
 * link then matched no chat and the notification id seed differed
 * from the local prompt's), `type` casing varied (`Needs_Input`
 * silently lost its HIGH channel and heads-up), and title/body
 * were unbounded. Everything is trimmed, type/flag matching is
 * case-insensitive, text is capped, and forwarded `push_*` extras
 * keep only well-formed keys with capped values.
 */
internal fun parsePushPayload(
    data: Map<String, String>,
    notificationTitle: String?,
    notificationBody: String?,
    defaultTitle: String,
    defaultBody: String,
): PushPayload {
    fun clean(value: String?, maxChars: Int): String? =
        value?.trim()?.takeIf { it.isNotEmpty() }?.take(maxChars)
    val type = data["type"]?.trim()?.lowercase()
    val needsInputFlag = data["needs_input"]?.trim()?.lowercase()
    return PushPayload(
        title = clean(data["title"], 200)
            ?: clean(notificationTitle, 200) ?: defaultTitle,
        body = clean(data["body"], 1_000)
            ?: clean(notificationBody, 1_000) ?: defaultBody,
        chatId = clean(data["chat_id"], 200)
            ?: clean(data["session_id"], 200),
        jobId = clean(data["job_id"], 200),
        needsInput = needsInputFlag in setOf("true", "1", "yes") ||
            type in setOf("needs_input", "agent_needs_input"),
        // P5-BG-11: interrupted/resume pushes resume on tap, like
        // the local resume prompt; other types only open the chat.
        resumeJob = type in setOf(
            "interrupted", "agent_interrupted", "resume", "agent_resume",
        ),
        // Forward the data payload as push_* extras so future
        // deep-link types need no service change; bg_chat_id /
        // bg_job_id are added by openAppPendingIntent itself and
        // cannot be overridden from here (push_ prefix + the
        // builder applies routing keys last).
        extras = data.entries
            .filter { (key, _) ->
                key.length in 1..64 &&
                    key.all { it.isLetterOrDigit() || it in "_.-" }
            }
            .take(32)
            .associate { (key, value) -> "push_$key" to value.take(1_000) },
    )
}

class PushService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        // Never log the token.
        PushTokenRegistrar.onNewToken(this, token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val payload = parsePushPayload(
            data = message.data,
            notificationTitle = message.notification?.title,
            notificationBody = message.notification?.body,
            defaultTitle = getString(R.string.notif_agent_done_title),
            defaultBody = getString(R.string.notif_tap_to_open),
        )
        val title = payload.title
        val body = payload.body
        val chatId = payload.chatId
        val jobId = payload.jobId
        val needsInput = payload.needsInput
        val resumeJob = payload.resumeJob
        val extras = payload.extras

        // Stable id per job (updates replace, not stack); messages without
        // a job fall back to the FCM message id, then to title+body.
        val idSeed = jobId ?: message.messageId ?: "$title|$body"

        Notifications.ensureChannels(this)
        // BG-07: needs-input goes to the HIGH channel; builder priority
        // alone is capped by channel importance on API 26+.
        val channel = if (needsInput) Notifications.CHANNEL_AGENT_NEEDS_INPUT
        else Notifications.CHANNEL_AGENT_DONE
        val notification = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            // Body may quote the user's request / assistant text: the lock
            // screen gets a generic version only (same rule as
            // Notifications.agentDoneNotification, audit A5).
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(this, channel)
                    .setSmallIcon(R.drawable.ic_stat_notification)
                    // Generic title only: the payload title may quote the
                    // user's request and must stay off the lock screen.
                    .setContentTitle(getString(R.string.notif_agent_done_title))
                    .build()
            )
            .setCategory(
                if (needsInput) NotificationCompat.CATEGORY_MESSAGE
                else NotificationCompat.CATEGORY_STATUS
            )
            .setPriority(
                if (needsInput) NotificationCompat.PRIORITY_HIGH
                else NotificationCompat.PRIORITY_DEFAULT
            )
            .setContentIntent(
                Notifications.openAppPendingIntent(
                    this,
                    // Per-message request code (PendingIntent identity
                    // ignores extras, so a fixed code would make every
                    // push open whichever chat was pushed last); distinct
                    // range from Notifications.doneId / resume codes.
                    requestCode = Notifications.pushRequestCode(idSeed),
                    chatId = chatId,
                    jobId = jobId,
                    resumeJob = resumeJob,
                    extras = extras,
                )
            )
            .build()

        // P5-BG-11: own id range — never replace the local prompt.
        Notifications.notifySafe(this, Notifications.pushId(idSeed), notification)
    }

    /**
     * BG-14: FCM discarded queued messages (offline too long / >100
     * pending / TTL expiry). The lost agent_done alert cannot be
     * recovered, so post a generic prompt and re-check the local
     * checkpoint for anything resumable instead of staying silent.
     */
    override fun onDeletedMessages() {
        super.onDeletedMessages()
        Notifications.ensureChannels(this)
        val notification = NotificationCompat.Builder(
            this, Notifications.CHANNEL_AGENT_DONE
        )
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(getString(R.string.notif_agent_done_title))
            .setContentText(getString(R.string.notif_tap_to_open))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(
                Notifications.openAppPendingIntent(
                    this, Notifications.pushRequestCode("push-deleted")
                )
            )
            .build()
        Notifications.notifySafe(
            this, Notifications.pushId("push-deleted"), notification
        )
        BootReceiver.enqueueResumeCheck(this)
    }
}
