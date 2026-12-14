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
 * receiver does is post the resume prompt; the tap foregrounds the app,
 * which can then restart work legally.
 *
 * BG-16: the check is just a prefs read + notify, so it runs directly
 * in [onReceive] (well within the broadcast budget) instead of through
 * expedited WorkManager work that quota demotion + Doze could defer
 * for hours after boot. [enqueueResumeCheck] remains for non-boot
 * callers and is now guarded — a WorkManager init/DB failure must not
 * crash inside onReceive. Expired checkpoints (>48h, BG-08) are
 * cleared silently by [AgentCheckpoint.load] and never re-posted.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val posted = runCatching {
                    ResumeCheckWorker.postResumePrompts(context.applicationContext)
                }.isSuccess
                if (!posted) enqueueResumeCheck(context)
            }
            else -> Unit
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "bg-resume-check"

        /** Also callable after an FGS timeout / process restart. Guarded (BG-16). */
        fun enqueueResumeCheck(context: Context) {
            runCatching {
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
}

/**
 * BG-08: swipe-dismiss target for resume / needs-input / failed
 * prompts. Clears the checkpoint (and any persisted queue entry) for
 * the dismissed job only, so ignoring a prompt is a permanent "no"
 * instead of a re-post on every boot/update.
 *
 * Manifest (owned by the manifest slice — must be declared or the
 * delete intent is a no-op):
 * ```
 * <receiver android:name=".bg.CheckpointDismissReceiver" android:exported="false" />
 * ```
 * Explicit intents only; no intent-filter needed.
 */
class CheckpointDismissReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_DISMISS_CHECKPOINT) return
        val jobId = intent.getStringExtra(Notifications.EXTRA_JOB_ID)
        runCatching {
            val appContext = context.applicationContext
            val checkpoint = AgentCheckpoint.load(appContext)
            if (jobId == null || checkpoint?.jobId == jobId) {
                AgentCheckpoint.clear(appContext)
            }
            if (jobId != null) AgentCheckpoint.removeQueued(appContext, jobId)
        }
    }

    companion object {
        const val ACTION_DISMISS_CHECKPOINT =
            "com.farid.websitebuilder.bg.DISMISS_CHECKPOINT"
    }
}

/**
 * Checks the persisted agent checkpoint after boot/update. If a job was
 * interrupted (or is waiting on the user), post the resume prompt; the
 * actual resume happens in the UI after the tap. No FGS is started here.
 * Also surfaces persisted queued/deferred jobs (BG-05) that never got
 * the single checkpoint slot.
 */
class ResumeCheckWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        postResumePrompts(applicationContext)
        return Result.success()
    }

    /**
     * Required because expedited work runs as an FGS before Android 12
     * (minSdk 26 keeps that path alive, R5 §8). On API 31+ this is unused.
     * BG-16: own notification id — reusing ID_AGENT_WORK could replace
     * the agent service's progress notification on pre-API-31.
     */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val checkpoint = AgentCheckpoint.load(applicationContext)
        val notification = Notifications.resumeNotification(
            applicationContext, checkpoint?.jobId, checkpoint?.chatId
        )
        // Explicit type matches WorkManager's SystemForegroundService
        // manifest type; typeless promotion is invalid on Android 14+.
        return ForegroundInfo(
            Notifications.ID_RESUME_CHECK, notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    companion object {
        /**
         * Post resume / needs-input prompts for the checkpoint plus any
         * persisted queued or deferred jobs (BG-05). Shared by the boot
         * receiver (direct, BG-16) and this worker. Expired entries
         * are dropped by [AgentCheckpoint.load] / [AgentCheckpoint.loadQueue].
         */
        fun postResumePrompts(context: Context) {
            val checkpoint = AgentCheckpoint.load(context)
            val queued = AgentCheckpoint.loadQueue(context)
            if (checkpoint == null && queued.isEmpty()) return

            // Boot/update means the process that owned a `running` turn is
            // gone: surface it as interrupted (persisted, so the resume tap
            // and the next launch agree) instead of leaving a stale `running`.
            if (checkpoint != null &&
                checkpoint.state == AgentCheckpoint.STATE_RUNNING
            ) {
                AgentCheckpoint.save(
                    context,
                    AgentJob(checkpoint.jobId, checkpoint.chatId, checkpoint.label),
                    AgentCheckpoint.STATE_INTERRUPTED,
                )
            }

            val prompted = mutableSetOf<String>()
            if (checkpoint != null) {
                postPrompt(
                    context, checkpoint.jobId, checkpoint.chatId, checkpoint.state
                )
                prompted.add(checkpoint.jobId)
            }
            // Queued/deferred jobs that never held the checkpoint slot:
            // offer each one too (capped so a long queue cannot spam).
            for (entry in queued) {
                if (prompted.size >= MAX_PROMPTS) break
                if (!prompted.add(entry.job.jobId)) continue
                postPrompt(context, entry.job.jobId, entry.job.chatId, entry.state)
            }
        }

        private const val MAX_PROMPTS = 3

        private fun postPrompt(
            context: Context,
            jobId: String,
            chatId: String?,
            state: String
        ) {
            val notification: Notification = when (state) {
                AgentCheckpoint.STATE_NEEDS_INPUT ->
                    Notifications.agentDoneNotification(
                        context, jobId, chatId,
                        "একটি প্রশ্ন আছে", "উত্তর দিতে ট্যাপ করুন",
                        needsInput = true,
                        clearCheckpointOnDismiss = true
                    )
                else ->
                    Notifications.resumeNotification(context, jobId, chatId)
            }
            Notifications.notifySafe(context, Notifications.doneId(jobId), notification)
        }
    }
}
