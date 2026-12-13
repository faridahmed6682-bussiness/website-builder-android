package com.farid.websitebuilder.bg

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters

/**
 * Boot / app-update receiver (R5 §6).
 *
 * It must NEVER start the dataSync or microphone foreground service:
 * Android 15 bans dataSync FGS starts from BOOT_COMPLETED, microphone
 * since Android 14, and background FGS starts generally throw. All this
 * receiver does is enqueue the resume check; if an unfinished job exists,
 * [ResumeCheckWorker] posts a "tap to resume" notification and the tap
 * foregrounds the app, which can then restart work legally.
 *
 * Manifest (owned by the integration slice, not this one):
 * ```
 * <receiver android:name=".bg.BootReceiver" android:exported="true">
 *     <intent-filter>
 *         <action android:name="android.intent.action.BOOT_COMPLETED" />
 *         <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />
 *     </intent-filter>
 * </receiver>
 * ```
 * plus RECEIVE_BOOT_COMPLETED (already declared).
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> enqueueResumeCheck(context)
            else -> Unit
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "bg-resume-check"

        /** Also callable after an FGS timeout / process restart. */
        fun enqueueResumeCheck(context: Context) {
            // No network constraint: the resume check only reads a local
            // checkpoint and posts a notification, so requiring CONNECTED
            // would strand the prompt indefinitely after an offline boot.
            val request = OneTimeWorkRequestBuilder<ResumeCheckWorker>()
                // Expedited with graceful demotion: never drop user-visible
                // work when the expedited quota is exhausted (R5 §8).
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}

/**
 * Checks the persisted agent checkpoint after boot/update. If a job was
 * interrupted (or is waiting on the user), post the resume prompt; the
 * actual resume happens in the UI after the tap. No FGS is started here.
 */
class ResumeCheckWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val checkpoint = AgentCheckpoint.load(applicationContext)
            ?: return Result.success() // nothing unfinished; stay silent

        // Boot/update means the process that owned a `running` turn is
        // gone: surface it as interrupted (persisted, so the resume tap
        // and the next launch agree) instead of leaving a stale `running`.
        if (checkpoint.state == AgentCheckpoint.STATE_RUNNING) {
            AgentCheckpoint.save(
                applicationContext,
                AgentJob(checkpoint.jobId, checkpoint.chatId, checkpoint.label),
                AgentCheckpoint.STATE_INTERRUPTED,
            )
        }

        val notification: Notification = when (checkpoint.state) {
            AgentCheckpoint.STATE_NEEDS_INPUT ->
                Notifications.agentDoneNotification(
                    applicationContext, checkpoint.jobId, checkpoint.chatId,
                    "একটি প্রশ্ন আছে", "উত্তর দিতে ট্যাপ করুন",
                    needsInput = true
                )
            else ->
                Notifications.resumeNotification(
                    applicationContext, checkpoint.jobId, checkpoint.chatId
                )
        }
        Notifications.notifySafe(
            applicationContext, Notifications.doneId(checkpoint.jobId), notification
        )
        return Result.success()
    }

    /**
     * Required because expedited work runs as an FGS before Android 12
     * (minSdk 26 keeps that path alive, R5 §8). On API 31+ this is unused.
     */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val checkpoint = AgentCheckpoint.load(applicationContext)
        val notification = Notifications.resumeNotification(
            applicationContext, checkpoint?.jobId, checkpoint?.chatId
        )
        // Explicit type matches WorkManager's SystemForegroundService
        // manifest type; typeless promotion is invalid on Android 14+.
        return ForegroundInfo(
            Notifications.ID_AGENT_WORK, notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }
}
