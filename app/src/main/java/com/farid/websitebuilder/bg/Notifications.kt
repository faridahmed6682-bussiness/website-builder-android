package com.farid.websitebuilder.bg

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import com.farid.websitebuilder.R

/**
 * Notification channels + builders for background work (R5 §7).
 *
 * Channels: agent_work (LOW, ongoing progress), agent_done (DEFAULT,
 * done / failed / needs-input / resume), live_call (HIGH, CallStyle ongoing).
 * Importance is user-controlled after first creation, so these are set once
 * here and never re-created with different values.
 *
 * Every PendingIntent is explicit + FLAG_IMMUTABLE; content intents go
 * straight to the launcher activity (no trampoline receiver/service, which
 * Android 12+ blocks).
 */
object Notifications {

    const val CHANNEL_AGENT_WORK = "agent_work"
    const val CHANNEL_AGENT_DONE = "agent_done"
    const val CHANNEL_LIVE_CALL = "live_call"

    const val ID_AGENT_WORK = 1001
    const val ID_LIVE_CALL = 1002

    // Extras the UI can read from the launch intent to deep-link.
    const val EXTRA_CHAT_ID = "bg_chat_id"
    const val EXTRA_JOB_ID = "bg_job_id"
    const val EXTRA_OPEN_LIVE_CALL = "bg_open_live_call"
    const val EXTRA_RESUME_JOB = "bg_resume_job"

    /** Done-alert ids are derived from the job so updates replace, not stack. */
    fun doneId(jobId: String): Int = 2000 + (jobId.hashCode() and 0x3FF)

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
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
                CHANNEL_AGENT_DONE,
                context.getString(R.string.channel_agent_done_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.channel_agent_done_desc)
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
    }

    /** True when a normal (non-FGS) notification will actually be shown. */
    fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) return false
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /** Post if allowed; silently no-op when the user denied notifications. */
    fun notifySafe(context: Context, id: Int, notification: Notification) {
        if (!canPost(context)) return
        try {
            NotificationManagerCompat.from(context).notify(id, notification)
        } catch (_: SecurityException) {
            // Permission revoked between check and post; work still ran.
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

    /**
     * Content intent straight to the launcher activity. Resolved via the
     * package manager so bg/ never compiles against the ui/ slice.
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
            chatId?.let { putExtra(EXTRA_CHAT_ID, it) }
            jobId?.let { putExtra(EXTRA_JOB_ID, it) }
            if (openLiveCall) putExtra(EXTRA_OPEN_LIVE_CALL, true)
            if (resumeJob) putExtra(EXTRA_RESUME_JOB, true)
            // Extra deep-link values (e.g. FCM data payload as push_*).
            for ((key, value) in extras) putExtra(key, value)
        }
        return PendingIntent.getActivity(
            context, requestCode, intent,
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
        ensureChannels(context)
        return NotificationCompat.Builder(context, CHANNEL_AGENT_WORK)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(context.getString(R.string.notif_agent_working_title))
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
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle(context.getString(R.string.notif_agent_working_title))
                    .build()
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            // Show immediately; Android 12+ otherwise may delay FGS
            // notifications by up to 10s.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppPendingIntent(context, 1101, chatId = chatId))
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                context.getString(R.string.stop),
                stopPendingIntent
            )
            .build()
    }

    /**
     * Terminal alert for an agent job: done, failed, or waiting on the user.
     * [needsInput] raises priority — the job cannot continue without a tap.
     */
    fun agentDoneNotification(
        context: Context,
        jobId: String,
        chatId: String?,
        title: String,
        body: String,
        needsInput: Boolean = false
    ): Notification {
        ensureChannels(context)
        return NotificationCompat.Builder(context, CHANNEL_AGENT_DONE)
            .setSmallIcon(
                if (needsInput) android.R.drawable.ic_dialog_alert
                else android.R.drawable.stat_sys_download_done
            )
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            // Body may contain assistant/user text: lock screen gets a
            // generic version only (audit A5).
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL_AGENT_DONE)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(title)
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
            .build()
    }

    /**
     * "Tap to resume" prompt after an FGS timeout / reboot (R5 §4, §6).
     * Tapping foregrounds the app, which is what legally lets the UI restart
     * the dataSync service — the receiver/worker never starts it directly.
     */
    fun resumeNotification(context: Context, jobId: String?, chatId: String?): Notification {
        ensureChannels(context)
        return NotificationCompat.Builder(context, CHANNEL_AGENT_DONE)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("কাজ থামানো হয়েছে")
            .setContentText("চালিয়ে যেতে ট্যাপ করুন")
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(
                openAppPendingIntent(
                    // Distinct range from doneId() so a resume prompt and a
                    // done alert for the same job never share a PendingIntent.
                    context, 5000 + ((jobId?.hashCode() ?: 0) and 0x3FF),
                    chatId = chatId, jobId = jobId, resumeJob = true
                )
            )
            .build()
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
        statusTextOverride: String? = null
    ): Notification {
        ensureChannels(context)
        val person = Person.Builder()
            .setName(context.getString(R.string.call_assistant))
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
            .setSmallIcon(android.R.drawable.sym_call_outgoing)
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
            .addAction(
                if (muted) android.R.drawable.stat_notify_call_mute
                else android.R.drawable.ic_btn_speak_now,
                context.getString(if (muted) R.string.call_unmute else R.string.call_mute),
                mutePendingIntent
            )
            .build()
    }
}
