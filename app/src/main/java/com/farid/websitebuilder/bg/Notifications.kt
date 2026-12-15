package com.farid.websitebuilder.bg

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import com.farid.websitebuilder.R
import com.farid.websitebuilder.ui.AvatarStore
import java.security.MessageDigest

/**
 * Notification channels + builders for background work (R5 §7).
 *
 * Channels: agent_work (LOW, ongoing progress), agent_done (DEFAULT,
 * done / failed / resume), agent_needs_input (HIGH — BG-07: on API 26+
 * channel importance caps builder priority, so a needs-input alert on
 * the DEFAULT channel could never heads-up), live_call (HIGH, CallStyle
 * ongoing). Importance is user-controlled after first creation, so these
 * are set once here and never re-created with different values.
 *
 * BG-12 / P3-BG-09: the alert channels (agent_done /
 * agent_needs_input) are created on first-ever run only, gated by a
 * persisted flag — a channel the user deleted in system settings
 * stays deleted across process death instead of resurrecting on the
 * next cold start. [ensureAlertChannels] is the explicit way back
 * (settings row / permission newly granted). Only the two FGS
 * channels are re-ensured at promotion time ([ensureFgsChannels]) —
 * an FGS notification on a deleted channel would be invisible while
 * work runs. Note: installs predating the flag recreate a deleted
 * alert channel exactly once, on the first run after updating;
 * Android restores the user's prior channel settings on re-creation,
 * which limits the harm.
 *
 * Every PendingIntent is explicit + FLAG_IMMUTABLE; content intents go
 * straight to the launcher activity (no trampoline receiver/service,
 * which Android 12+ blocks). Small icons use the dedicated white-alpha
 * stat icon (BG-13), never stock android.R.drawable glyphs.
 *
 * The assistant's avatar + custom name ([AvatarStore]) ride on the
 * private (unlocked) version of every builder here — large icon, or
 * the CallStyle person's icon/name for the live call. The
 * `setPublicVersion(...)` lock-screen builders deliberately get
 * neither: they stay generic, matching VISIBILITY_PRIVATE (audit A5).
 *
 * Terminal done/failed alerts can be suppressed while the user is
 * already watching that chat ([foregroundChatId] +
 * [notifySafe]'s `suppressIfForegroundChatId]); needs-input, resume
 * and queue-full alerts never opt in — they still need a tap.
 */
object Notifications {

    const val CHANNEL_AGENT_WORK = "agent_work"
    const val CHANNEL_AGENT_DONE = "agent_done"
    const val CHANNEL_AGENT_NEEDS_INPUT = "agent_needs_input"
    const val CHANNEL_LIVE_CALL = "live_call"

    const val ID_AGENT_WORK = 1001
    const val ID_LIVE_CALL = 1002
    /** Live-call failure alerts; own id, outside the doneId space (BG-11). */
    const val ID_LIVE_CALL_ALERT = 1003
    /** ResumeCheckWorker FGS notification; must not collide with ID_AGENT_WORK (BG-16). */
    const val ID_RESUME_CHECK = 1004
    /** P4-BG-03: single shared "queue full" rejection alert id. */
    const val ID_QUEUE_FULL = 1005

    // Extras the UI can read from the launch intent to deep-link.
    const val EXTRA_CHAT_ID = "bg_chat_id"
    const val EXTRA_JOB_ID = "bg_job_id"
    const val EXTRA_OPEN_LIVE_CALL = "bg_open_live_call"
    const val EXTRA_RESUME_JOB = "bg_resume_job"
    /**
     * Unguessable per-prompt nonce minted app-side in
     * [openAppPendingIntent] for resume prompts and verified in
     * App.handleResumeIntent (see [ResumeNonceStore]). MainActivity
     * is exported, so [EXTRA_RESUME_JOB] alone must never be
     * trusted: any app could otherwise resume agent work.
     */
    const val EXTRA_RESUME_NONCE = "bg_resume_nonce"
    /**
     * P3-BG-10: updatedAtMs of the checkpoint/queue entry a prompt was
     * posted for, carried on its delete intent. A dismiss whose entry
     * has since been re-queued (newer updatedAtMs) must not delete the
     * newer entry. 0 / absent = legacy prompt, dismiss as before.
     */
    const val EXTRA_CHECKPOINT_UPDATED_AT = "bg_checkpoint_updated_at"

    /**
     * Done-alert ids are derived from the job so updates replace, not
     * stack. BG-11: widened from a 1024-bucket space (done, push and
     * live-call alerts collided and replaced each other) to ~1M buckets.
     */
    fun doneId(jobId: String): Int = 2000 + (jobId.hashCode() and 0xFFFFF)

    /**
     * P5-BG-11: push alerts get their OWN id range. Sharing doneId
     * let a server push replace the local resume/needs-input prompt
     * for the same job, dropping its delete/resume behaviour.
     */
    fun pushId(seed: String): Int = 1_400_000 + (seed.hashCode() and 0xFFFFF)

    /** Resume-prompt PendingIntent request code; range distinct from doneId. */
    fun resumeRequestCode(jobId: String?): Int =
        2_000_000 + ((jobId?.hashCode() ?: 0) and 0xFFFFF)

    /** Push PendingIntent request code; range distinct from done/resume. */
    fun pushRequestCode(seed: String): Int =
        3_000_000 + (seed.hashCode() and 0xFFFFF)

    /**
     * PendingIntent identity ignores extras, so identity used to
     * rest entirely on the ~1M-bucket request codes above: two
     * jobs whose ids hash into one bucket shared a PendingIntent,
     * and the older notification's tap opened whichever chat/job
     * was posted last (FLAG_UPDATE_CURRENT rewrote the extras).
     * The intent DATA uri is part of PendingIntent identity, so
     * stamping a SHA-256 of the identity parts there makes
     * collisions negligible while keeping the same identity for
     * re-posts of the same job (updates still replace). Only the
     * hash rides in the uri — chat/job ids and push payload values
     * stay in extras, never in a uri other apps could read from a
     * dumpsys. The host is `notification`, never `oauth`, so the
     * launcher's connector-redirect handling ignores it.
     */
    internal fun pendingIntentIdentityUri(
        kind: String,
        parts: List<String?>,
    ): String {
        val joined = buildString {
            append(kind)
            for (part in parts) {
                append('\u0000')
                // Length-prefix so ("ab","c") and ("a","bc") differ.
                if (part == null) append("-1:") else {
                    append(part.length).append(':').append(part)
                }
            }
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(joined.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { byte ->
            val value = byte.toInt() and 0xFF
            val digits = "0123456789abcdef"
            "" + digits[value shr 4] + digits[value and 0x0F]
        }
        return "websitebuilder://notification/$kind/$hex"
    }

    private const val CHANNEL_PREFS = "notification_channels"
    private const val KEY_ALERT_CHANNELS_CREATED = "alert_channels_created"
    /** One-time English rename of the needs-input channel (see below). */
    private const val KEY_NEEDS_INPUT_RENAMED = "agent_needs_input_renamed"

    /**
     * Chat currently on screen in the foreground (activity resumed +
     * chat tab showing), maintained by MainActivity; null whenever
     * the user is anywhere else. Process-local on purpose: a dead
     * process has nobody watching, so the default must not suppress.
     */
    @Volatile
    var foregroundChatId: String? = null

    @Volatile
    private var channelsEnsured = false

    fun ensureChannels(context: Context) {
        if (channelsEnsured) return
        synchronized(this) {
            if (channelsEnsured) return
            val prefs = context.getSharedPreferences(
                CHANNEL_PREFS, Context.MODE_PRIVATE
            )
            // P3-BG-09: alert channels only on first-ever run.
            val alertCreated = prefs.getBoolean(KEY_ALERT_CHANNELS_CREATED, false)
            if (!createChannels(context, includeAlertChannels = !alertCreated)) {
                // P3-BG-09: NotificationManager was unavailable and
                // nothing was created — do not latch the flag, or the
                // channels would never be created this process.
                return
            }
            if (!alertCreated) {
                // Fresh creation already carries the English
                // needs-input name/description; no rename needed.
                prefs.edit()
                    .putBoolean(KEY_ALERT_CHANNELS_CREATED, true)
                    .putBoolean(KEY_NEEDS_INPUT_RENAMED, true)
                    .commit()
            } else if (!prefs.getBoolean(KEY_NEEDS_INPUT_RENAMED, false) &&
                renameNeedsInputChannelIfPresent(context)
            ) {
                prefs.edit().putBoolean(KEY_NEEDS_INPUT_RENAMED, true).commit()
            }
            channelsEnsured = true
        }
    }

    /**
     * P3-BG-09: explicit way back for a user-deleted alert channel —
     * call from the settings row / when POST_NOTIFICATIONS is newly
     * granted, never automatically. Re-creation restores the user's
     * prior channel settings (Android behaviour).
     */
    fun ensureAlertChannels(context: Context) {
        synchronized(this) {
            if (!createChannels(context, includeAlertChannels = true)) return
            context.getSharedPreferences(CHANNEL_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ALERT_CHANNELS_CREATED, true)
                .putBoolean(KEY_NEEDS_INPUT_RENAMED, true)
                .commit()
            channelsEnsured = true
        }
    }

    /**
     * Re-ensure only the FGS channels (agent_work / live_call) at
     * promotion time (BG-12). Alert channels are deliberately not
     * resurrected here: if the user deleted agent_done to silence
     * alerts, that choice stands (P3-BG-09).
     */
    fun ensureFgsChannels(context: Context) {
        createChannels(context, includeAlertChannels = false)
    }

    /**
     * One-time rename for existing installs: the needs-input channel
     * was first created with a hardcoded Bengali name/description,
     * and alert channels are not re-created on later runs
     * (P3-BG-09), so the English string resources alone would never
     * reach those installs. Re-creating an existing channel updates
     * only its name/description — importance, sound and every other
     * user setting stay as the user left them. A channel the user
     * deleted is absent here and is deliberately NOT resurrected;
     * [ensureAlertChannels] remains the explicit way back.
     *
     * False only when no NotificationManager was available, so the
     * caller leaves the rename flag unset and retries next process.
     */
    private fun renameNeedsInputChannelIfPresent(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        val manager = context.getSystemService(NotificationManager::class.java)
            ?: return false
        val existing = manager.getNotificationChannel(CHANNEL_AGENT_NEEDS_INPUT)
            ?: return true // Deleted by the user: that choice stands.
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_AGENT_NEEDS_INPUT,
                context.getString(R.string.channel_agent_needs_input_name),
                // Importance of an existing channel cannot change;
                // pass its current value so nothing is even asked to.
                existing.importance
            ).apply {
                description =
                    context.getString(R.string.channel_agent_needs_input_desc)
            }
        )
        return true
    }

    /** False when no NotificationManager was available (nothing created). */
    private fun createChannels(
        context: Context,
        includeAlertChannels: Boolean
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        val manager = context.getSystemService(NotificationManager::class.java)
            ?: return false
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_AGENT_WORK,
                context.getString(R.string.channel_agent_work_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.channel_agent_work_desc)
                setShowBadge(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_LIVE_CALL,
                context.getString(R.string.channel_live_call_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.channel_live_call_desc)
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
        if (!includeAlertChannels) return true
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_AGENT_DONE,
                context.getString(R.string.channel_agent_done_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.channel_agent_done_desc)
            }
        )
        // BG-07: dedicated HIGH channel so a question the agent is
        // blocked on can actually heads-up. New channel id (importance
        // of an existing channel is locked after first creation).
        // Existing installs keep their first-created name/description
        // until renameNeedsInputChannelIfPresent re-creates the
        // channel once with these resources.
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_AGENT_NEEDS_INPUT,
                context.getString(R.string.channel_agent_needs_input_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description =
                    context.getString(R.string.channel_agent_needs_input_desc)
            }
        )
        return true
    }

    /**
     * True when a normal (non-FGS) notification will actually be
     * shown. P4-BG-11: when [channelId] is given, a deleted channel
     * or one set to importance NONE also means the system would
     * silently drop the post — callers must not believe an alert
     * was shown in that case.
     */
    fun canPost(context: Context, channelId: String? = null): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return false
        }
        if (channelId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java)
                ?: return false
            val channel = manager.getNotificationChannel(channelId) ?: return false
            if (channel.importance == NotificationManager.IMPORTANCE_NONE) {
                return false
            }
        }
        return true
    }

    /**
     * Post if allowed; silently no-op when the user denied
     * notifications. Returns whether the post was handed to the
     * system (false = permission/channel would have dropped it, or
     * the post was suppressed as already-on-screen).
     *
     * [suppressIfForegroundChatId] is for terminal done/failed
     * alerts only: when it equals [foregroundChatId] the user is
     * watching that chat's result land, so the alert is skipped
     * instead of buzzing over it. A different chat finishing still
     * alerts, and actionable prompts (needs-input / resume /
     * queue-full) never pass it.
     */
    fun notifySafe(
        context: Context,
        id: Int,
        notification: Notification,
        suppressIfForegroundChatId: String? = null
    ): Boolean {
        if (!suppressIfForegroundChatId.isNullOrBlank() &&
            suppressIfForegroundChatId == foregroundChatId
        ) return false
        val channelId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notification.channelId
        } else {
            null
        }
        if (!canPost(context, channelId)) return false
        return try {
            NotificationManagerCompat.from(context).notify(id, notification)
            true
        } catch (_: SecurityException) {
            // Permission revoked between check and post; work still ran.
            false
        }
    }

    /**
     * Update a foreground-service notification ([ID_AGENT_WORK] /
     * [ID_LIVE_CALL]). FGS notifications are exempt from POST_NOTIFICATIONS
     * (they surface in the task manager even when the permission is
     * denied), so gating these on [canPost] would freeze the progress /
     * mute label at whatever startForeground first posted.
     */
    fun notifyForegroundSafe(context: Context, id: Int, notification: Notification) {
        try {
            NotificationManagerCompat.from(context).notify(id, notification)
        } catch (_: SecurityException) {
            // Permission revoked between check and post; work still ran.
        }
    }

    fun cancel(context: Context, id: Int) {
        NotificationManagerCompat.from(context).cancel(id)
    }

    /** Custom assistant name for private notification versions. */
    private fun assistantName(context: Context): String =
        AvatarStore.assistantDisplayName(context).take(40)

    /**
     * Content intent straight to the launcher activity, resolved via
     * the package manager (no compile dependency on the activity).
     */
    fun openAppPendingIntent(
        context: Context,
        requestCode: Int,
        chatId: String? = null,
        jobId: String? = null,
        openLiveCall: Boolean = false,
        resumeJob: Boolean = false,
        extras: Map<String, String> = emptyMap()
    ): PendingIntent {
        val intent = (context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(Intent.ACTION_MAIN).setPackage(context.packageName)).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            // Extra deep-link values (e.g. FCM data payload as
            // push_*) first: caller extras must never override the
            // bg_* routing keys below (a payload carrying its own
            // bg_chat_id / bg_resume_job would otherwise redirect
            // the tap or arm a resume the sender never asked for).
            for ((key, value) in extras) putExtra(key, value)
            if (chatId != null) putExtra(EXTRA_CHAT_ID, chatId)
            else removeExtra(EXTRA_CHAT_ID)
            if (jobId != null) putExtra(EXTRA_JOB_ID, jobId)
            else removeExtra(EXTRA_JOB_ID)
            if (openLiveCall) putExtra(EXTRA_OPEN_LIVE_CALL, true)
            else removeExtra(EXTRA_OPEN_LIVE_CALL)
            if (resumeJob) {
                putExtra(EXTRA_RESUME_JOB, true)
                // Minted here, app-side, after caller extras: a push
                // payload / caller extra can neither supply nor
                // override the nonce, and the FLAG_IMMUTABLE
                // PendingIntent below keeps it unreadable to other
                // apps. Deliberately NOT part of the identity uri
                // below, so re-posts still update in place.
                putExtra(
                    EXTRA_RESUME_NONCE,
                    ResumeNonceStore.mint(context, jobId),
                )
            } else {
                removeExtra(EXTRA_RESUME_JOB)
                removeExtra(EXTRA_RESUME_NONCE)
            }
            // Identity beyond the request-code bucket (see
            // pendingIntentIdentityUri): extras are sorted so map
            // iteration order cannot split one identity in two.
            data = Uri.parse(
                pendingIntentIdentityUri(
                    "open",
                    listOf(
                        chatId, jobId,
                        openLiveCall.toString(), resumeJob.toString(),
                    ) + extras.entries.sortedBy { it.key }
                        .flatMap { listOf(it.key, it.value) },
                )
            )
        }
        return PendingIntent.getActivity(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * BG-08: swipe-dismissing a resume / needs-input / failed prompt
     * clears that job's checkpoint (via [CheckpointDismissReceiver],
     * declared exported=false in the manifest), so boot/update does
     * not re-post it forever. P5-BG-02: the dismiss is tombstoned
     * and routed into the live service, so it cannot be resurrected
     * by a later queue persist.
     */
    fun checkpointDismissPendingIntent(
        context: Context,
        jobId: String?,
        checkpointUpdatedAtMs: Long = 0L
    ): PendingIntent {
        val intent = Intent(context, CheckpointDismissReceiver::class.java).apply {
            action = CheckpointDismissReceiver.ACTION_DISMISS_CHECKPOINT
            jobId?.let { putExtra(EXTRA_JOB_ID, it) }
            if (checkpointUpdatedAtMs > 0L) {
                putExtra(EXTRA_CHECKPOINT_UPDATED_AT, checkpointUpdatedAtMs)
            }
            // Same bucket-collision guard as openAppPendingIntent:
            // dismissing one job's prompt must never clear another
            // job whose id hashed into the same request code.
            data = Uri.parse(
                pendingIntentIdentityUri(
                    "dismiss",
                    listOf(jobId, checkpointUpdatedAtMs.toString()),
                )
            )
        }
        return PendingIntent.getBroadcast(
            context, 4_000_000 + ((jobId?.hashCode() ?: 0) and 0xFFFFF), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Ongoing progress notification for [AgentWorkService] (R5 §4). */
    fun agentWorkNotification(
        context: Context,
        statusText: String,
        chatId: String?,
        stopPendingIntent: PendingIntent
    ): Notification {
        // FGS builder: re-ensure the FGS channels on every build,
        // like liveCallNotification. ensureChannels latches after
        // its first run, so a user-deleted agent_work channel was
        // never recreated and progress updates posted to a dead
        // channel; it also must not resurrect deleted alert
        // channels (P3-BG-09).
        ensureFgsChannels(context)
        val name = assistantName(context)
        return NotificationCompat.Builder(context, CHANNEL_AGENT_WORK)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setLargeIcon(AvatarStore.notificationLargeIcon(context, name = name))
            .setContentTitle(
                if (name == AvatarStore.DEFAULT_NAME_BN) {
                    context.getString(R.string.notif_agent_working_title)
                } else {
                    "$name is working"
                }
            )
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setProgress(0, 0, true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            // Status text may quote the user's request: keep it off the
            // lock screen (audit A5).
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL_AGENT_WORK)
                    .setSmallIcon(R.drawable.ic_stat_notification)
                    .setContentTitle(context.getString(R.string.notif_agent_working_title))
                    .build()
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            // Show immediately; Android 12+ otherwise may delay FGS
            // notifications by up to 10s.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppPendingIntent(context, 1101, chatId = chatId))
            .addAction(
                R.drawable.ic_stat_notification,
                context.getString(R.string.stop),
                stopPendingIntent
            )
            .build()
    }

    /**
     * Terminal alert for an agent job: done, failed, or waiting on the user.
     * [needsInput] routes to the HIGH-importance needs-input channel
     * (BG-07) — the job cannot continue without a tap.
     * [clearCheckpointOnDismiss] is for failed / needs-input alerts whose
     * checkpoint would otherwise re-prompt on every boot (BG-08).
     */
    fun agentDoneNotification(
        context: Context,
        jobId: String,
        chatId: String?,
        title: String,
        body: String,
        needsInput: Boolean = false,
        clearCheckpointOnDismiss: Boolean = false,
        /** P3-BG-10: see [EXTRA_CHECKPOINT_UPDATED_AT]. */
        checkpointUpdatedAtMs: Long = 0L,
        /**
         * P4-BG-01: re-posts of an already-visible prompt (dismiss
         * re-prompt, queue-full rejection) replace in place without
         * alerting / heads-up again. Terminal first posts keep the
         * default so they still alert.
         */
        onlyAlertOnce: Boolean = false
    ): Notification {
        ensureChannels(context)
        val channel = if (needsInput) CHANNEL_AGENT_NEEDS_INPUT else CHANNEL_AGENT_DONE
        val name = assistantName(context)
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setLargeIcon(AvatarStore.notificationLargeIcon(context, name = name))
            .setSubText(name)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setOnlyAlertOnce(onlyAlertOnce)
            // Title/body may contain assistant/user text: lock screen
            // gets a generic version only (audit A5) — generic title
            // too, never the caller's [title], which a future caller
            // could fill with the task/request text.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, channel)
                    .setSmallIcon(R.drawable.ic_stat_notification)
                    .setContentTitle(
                        context.getString(
                            if (needsInput) R.string.ask_question_title
                            else R.string.notif_agent_done_title
                        )
                    )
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
            // Per-job request code: PendingIntent identity ignores extras,
            // so one fixed code would make every done notification open
            // whichever chat/job was posted last.
            .setContentIntent(
                openAppPendingIntent(context, doneId(jobId), chatId = chatId, jobId = jobId)
            )
        if (clearCheckpointOnDismiss || needsInput) {
            builder.setDeleteIntent(
                checkpointDismissPendingIntent(context, jobId, checkpointUpdatedAtMs)
            )
        }
        return builder.build()
    }

    /**
     * "Tap to resume" prompt after an FGS timeout / reboot (R5 §4, §6).
     * Tapping foregrounds the app, which is what legally lets the UI restart
     * the dataSync service — the receiver/worker never starts it directly.
     * Swipe-dismiss clears the checkpoint (BG-08 delete intent).
     */
    fun resumeNotification(
        context: Context,
        jobId: String?,
        chatId: String?,
        /** P3-BG-10: see [EXTRA_CHECKPOINT_UPDATED_AT]. */
        checkpointUpdatedAtMs: Long = 0L,
        /**
         * P3-BG-10: false for the ResumeCheckWorker FGS notification —
         * dismissing that transient foreground notification must never
         * clear a live checkpoint.
         */
        clearCheckpointOnDismiss: Boolean = true,
        /** Incomplete-finish variant: what paused and why. */
        title: String = "Work paused",
        body: String = "Tap to resume"
    ): Notification {
        // The clearCheckpointOnDismiss=false variant IS the
        // ResumeCheckWorker FGS notification (its only caller), so
        // it belongs on the FGS channel: agent_done is an alert
        // channel the user may have deleted (and P3-BG-09 keeps it
        // deleted), which left the worker's foreground notification
        // invisible while it ran. The alert variant keeps
        // agent_done. FGS channels are re-ensured at build time
        // (ensureChannels latches; see agentWorkNotification).
        val foregroundService = !clearCheckpointOnDismiss
        if (foregroundService) ensureFgsChannels(context)
        else ensureChannels(context)
        val channel = if (foregroundService) CHANNEL_AGENT_WORK
            else CHANNEL_AGENT_DONE
        val name = assistantName(context)
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setLargeIcon(AvatarStore.notificationLargeIcon(context, name = name))
            .setSubText(name)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            // Avatar/name stay off the lock screen (audit A5): the
            // public version is the generic prompt only.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, channel)
                    .setSmallIcon(R.drawable.ic_stat_notification)
                    .setContentTitle("Work paused")
                    .build()
            )
            // Re-posts (boot + dismiss-triggered re-prompt of the
            // remaining queue, P3-BG-10) replace in place without
            // alerting again. The terminal done/failed alert uses a
            // different builder without this, so it still alerts.
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(
                if (foregroundService) NotificationCompat.PRIORITY_LOW
                else NotificationCompat.PRIORITY_DEFAULT
            )
            .apply {
                if (foregroundService) {
                    // Show immediately; Android 12+ otherwise may
                    // delay FGS notifications by up to 10s.
                    setForegroundServiceBehavior(
                        NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE
                    )
                }
            }
            .setContentIntent(
                openAppPendingIntent(
                    context, resumeRequestCode(jobId),
                    chatId = chatId, jobId = jobId, resumeJob = true
                )
            )
        // P3-BG-10: no jobId (or FGS use) -> no delete intent at all;
        // a null-jobId dismiss used to clear whatever checkpoint
        // happened to exist.
        if (clearCheckpointOnDismiss && jobId != null) {
            builder.setDeleteIntent(
                checkpointDismissPendingIntent(context, jobId, checkpointUpdatedAtMs)
            )
        }
        return builder.build()
    }

    /**
     * Ongoing CallStyle notification for [LiveCallService] (R5 §5).
     * CallStyle + ongoing is non-dismissible on Android 14+; hang-up is the
     * CallStyle action, mute/unmute is the one custom action.
     */
    fun liveCallNotification(
        context: Context,
        muted: Boolean,
        startedAtWallMs: Long,
        mutePendingIntent: PendingIntent,
        endPendingIntent: PendingIntent,
        phase: LiveCallPhase = LiveCallPhase.LISTENING,
        /** Bridge detail (activity / spoken summary); wins over [phase] text. */
        statusTextOverride: String? = null,
        talkPendingIntent: PendingIntent? = null
    ): Notification {
        ensureFgsChannels(context)
        // CallStyle shows the person on the lock screen by design
        // (it is the caller), so the custom name + avatar belong
        // here; there is no separate public version to keep generic.
        val person = Person.Builder()
            .setName(assistantName(context))
            .setIcon(AvatarStore.personIcon(context))
            .setImportant(true)
            .build()
        // Backgroundে কল স্ক্রিন দেখা যায় না — নোটিফিকেশনই অবস্থা বলবে:
        // শুনছি/ভাবছে/বলছি/মিউট, কল স্ক্রিনের লেবেলের সঙ্গে মিলিয়ে।
        val statusText = statusTextOverride?.takeIf { it.isNotBlank() }
            ?: context.getString(
            when {
                phase == LiveCallPhase.SPEAKING -> R.string.call_speaking
                phase == LiveCallPhase.THINKING -> R.string.agent_thinking
                muted -> R.string.call_muted_status
                phase == LiveCallPhase.LISTENING -> R.string.call_listening
                phase == LiveCallPhase.ERROR -> R.string.call_error_status
                else -> R.string.call_idle_status
            }
        )
        return NotificationCompat.Builder(context, CHANNEL_LIVE_CALL)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(context.getString(R.string.notif_live_call_title))
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setWhen(startedAtWallMs)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setContentIntent(openAppPendingIntent(context, 1104, openLiveCall = true))
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(person, endPendingIntent))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(
                R.drawable.ic_stat_notification,
                context.getString(if (muted) R.string.call_unmute else R.string.call_mute),
                mutePendingIntent
            )
            .apply {
                if (talkPendingIntent != null) {
                    addAction(
                        R.drawable.ic_stat_notification,
                        "Talk / Resume",
                        talkPendingIntent,
                    )
                }
            }
            .build()
    }
}
