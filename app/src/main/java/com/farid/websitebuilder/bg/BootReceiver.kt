package com.farid.websitebuilder.bg

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.farid.websitebuilder.chat.BuildEventType
import com.farid.websitebuilder.chat.BuildPhase
import com.farid.websitebuilder.chat.SessionStore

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
                    // Boot/update: the process that owned any running
                    // turn is gone (P4-BG-01 owner-dead variant).
                    ResumeCheckWorker.postResumePrompts(
                        context.applicationContext, ownerDead = true
                    )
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
                // P5-BG-09: REPLACE, not KEEP — a check enqueued
                // during a live turn (queued entries skipped) must
                // not block a later check that would prompt them.
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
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
 * Declared exported=false in the manifest; explicit intents only,
 * no intent-filter. P5-BG-02: the dismiss is tombstoned in
 * [AgentCheckpoint] and routed into the live [AgentWorkService], so
 * a later queue persist cannot resurrect the dismissed prompt.
 */
class CheckpointDismissReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_DISMISS_CHECKPOINT) return
        // P3-BG-10: a null-jobId dismiss must clear nothing — it used
        // to clear whatever checkpoint happened to exist.
        val jobId = intent.getStringExtra(Notifications.EXTRA_JOB_ID)
            ?.takeIf { it.isNotBlank() } ?: return
        val promptedAtMs = intent.getLongExtra(
            Notifications.EXTRA_CHECKPOINT_UPDATED_AT, 0L
        )
        runCatching {
            val appContext = context.applicationContext
            // P5-BG-02: tombstone + slot/queue clear atomically in
            // AgentCheckpoint, then route into the live service so
            // its in-memory queues drop the job too. Clearing only
            // the persisted copy let the next service persist
            // resurrect the dismissed prompt (dismiss resurrection).
            val result = AgentCheckpoint.dismissJob(
                appContext, jobId, promptedAtMs
            )
            AgentWorkService.dismissJob(appContext, jobId, result.cutoffMs)
            if (!result.changed) return@runCatching
            // P5-BG-15: let core/App drop the in-memory stashed turn
            // for this job/send as well (broadcast wiring in App).
            appContext.sendBroadcast(
                Intent(AgentWorkService.ACTION_CHECKPOINT_DISMISSED)
                    .setPackage(appContext.packageName)
                    .putExtra(AgentWorkService.EXTRA_JOB_ID, jobId)
                    .putExtra(
                        AgentWorkService.EXTRA_CHAT_ID,
                        result.dismissedChatIds.firstOrNull()
                    )
                    .putExtra(AgentWorkService.EXTRA_SEND_ID, result.sendId)
            )
            // P3-BG-10: dismissing is a permanent "no" for this job,
            // so its persisted turn text goes too — per-job entry
            // always (P5-BG-03), the legacy chat slot only when no
            // remaining checkpoint/queue entry for the same chat
            // still needs it.
            PendingTurnStore.clearForJobAsync(
                appContext, jobId,
                result.dismissedChatIds.firstOrNull(), result.sendId
            )
            for (chatId in result.dismissedChatIds) {
                if (chatId !in result.remainingChatIds) {
                    PendingTurnStore.clearAsync(appContext, chatId)
                }
            }
            // P3-BG-10: surface the next queued jobs past the prompt
            // cap now that one prompt is gone, instead of waiting for
            // the next boot/update (where the 48h expiry may win).
            // P4-BG-01: LIVE variant — dismissing a prompt while a
            // turn runs must never flip that turn's checkpoint to
            // interrupted or prompt for the running/queued jobs.
            ResumeCheckWorker.postResumePrompts(appContext)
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
        // A throw here (prefs/DB hiccup right after boot) used to
        // fail the work outright: the resume prompt then waited for
        // the next boot/update/process-start, and the 48h expiry
        // could win. Retry a bounded number of times with
        // WorkManager's backoff instead; re-posts are
        // onlyAlertOnce, so a partial first attempt cannot spam.
        return runCatching { postResumePrompts(applicationContext) }
            .fold(
                onSuccess = { Result.success() },
                onFailure = {
                    if (runAttemptCount < MAX_ATTEMPTS) Result.retry()
                    else Result.failure()
                },
            )
    }

    /**
     * Required because expedited work runs as an FGS before Android 12
     * (minSdk 26 keeps that path alive, R5 §8). On API 31+ this is unused.
     * BG-16: own notification id — reusing ID_AGENT_WORK could replace
     * the agent service's progress notification on pre-API-31.
     */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val checkpoint = AgentCheckpoint.load(applicationContext)
        // P3-BG-10: no delete intent on the worker FGS notification —
        // dismissing it must not clear a live checkpoint.
        val notification = Notifications.resumeNotification(
            applicationContext, checkpoint?.jobId, checkpoint?.chatId,
            clearCheckpointOnDismiss = false
        )
        // Explicit type matches WorkManager's SystemForegroundService
        // manifest type; typeless promotion is invalid on Android 14+.
        return ForegroundInfo(
            Notifications.ID_RESUME_CHECK, notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    companion object {
        private const val MAX_ATTEMPTS = 3

        /**
         * Post resume / needs-input prompts for the checkpoint plus
         * any persisted queued or deferred jobs (BG-05).
         *
         * P4-BG-01: two variants. [ownerDead] = true only when the
         * process/turn that owned a `running` checkpoint is known
         * gone (boot, app update, FGS timeout): a running checkpoint
         * is converted to interrupted and queued jobs are prompted.
         * The default LIVE variant (dismiss re-prompt, resume-check
         * worker, process start) never converts a checkpoint whose
         * turn is still running in this process and never prompts
         * for the running job or for queued jobs that will run
         * automatically behind it — the old unconditional conversion
         * flipped a live turn to interrupted and posted a spurious
         * resume prompt for it whenever any old prompt was dismissed
         * mid-turn. Deferred needs-input/interrupted outcomes are
         * finished jobs and are prompted in both variants.
         */
        fun postResumePrompts(
            context: Context,
            ownerDead: Boolean = false,
            /** Jobs whose prompt the caller just posted (finish tail). */
            excludeJobIds: Set<String> = emptySet(),
        ) = postResumePromptsInternal(context, ownerDead, excludeJobIds, depth = 0)

        private fun postResumePromptsInternal(
            context: Context,
            ownerDead: Boolean,
            excludeJobIds: Set<String>,
            depth: Int,
        ) {
            var checkpoint = AgentCheckpoint.load(context)
            val queued = AgentCheckpoint.loadQueue(context)
            if (checkpoint == null && queued.isEmpty()) return
            val serviceState = AgentWorkService.state.value
            val turnRunning = serviceState.running

            if (checkpoint != null &&
                checkpoint.state == AgentCheckpoint.STATE_RUNNING
            ) {
                if (turnRunning &&
                    checkpoint.jobId == serviceState.jobId
                ) {
                    // Live turn owns this checkpoint: leave it (and
                    // its state) entirely alone. This holds even for
                    // ownerDead callers: boot/update delivery can
                    // race the user opening the app and starting a
                    // turn, and converting THAT turn's checkpoint to
                    // interrupted + prompting it was the same bug
                    // P4-BG-01 fixed for the live variant. (The FGS
                    // timeout path publishes idle before calling, so
                    // its dead job is not "running" here.)
                    checkpoint = null
                } else if (depth < 2 && checkpointChangedSince(
                        context, checkpoint,
                    )
                ) {
                    // The slot moved between our snapshot and the
                    // conversion save below (a turn just started /
                    // finished): saving the stale job as interrupted
                    // would overwrite the newer checkpoint. Re-read
                    // everything and decide again, bounded.
                    postResumePromptsInternal(
                        context, ownerDead, excludeJobIds, depth + 1,
                    )
                    return
                } else {
                    // Owner is gone (boot/update/timeout, or a worker
                    // after process death): surface as interrupted,
                    // persisted so the resume tap and the next launch
                    // agree, instead of leaving a stale `running`.
                    AgentCheckpoint.save(
                        context,
                        AgentJob(
                            checkpoint.jobId, checkpoint.chatId,
                            checkpoint.label, checkpoint.sendId
                        ),
                        AgentCheckpoint.STATE_INTERRUPTED,
                    )
                    // Reload so the prompt carries the post-save
                    // updatedAtMs (P3-BG-10 dismiss guard).
                    checkpoint = AgentCheckpoint.load(context) ?: checkpoint
                    // Build checkpoint: the dead process's build is
                    // interrupted/resumable with its plan, files,
                    // tool calls and phase intact for the resume.
                    checkpoint?.let { interrupted ->
                        interrupted.chatId?.takeIf { it.isNotBlank() }
                            ?.let { chatId ->
                                runCatching {
                                    SessionStore(context)
                                        .markBuildInterrupted(
                                            chatId, interrupted.jobId,
                                            errorMessage =
                                                "App stopped during the build.",
                                        )
                                }
                                Log.i(
                                    "BuildCheckpoint",
                                    "${BuildEventType.CHECKPOINT_SAVED} " +
                                        "chat=$chatId " +
                                        "turn=${interrupted.jobId} " +
                                        BuildPhase.INTERRUPTED.wire,
                                )
                            }
                    }
                }
            }

            // P5-BG-09: the running/excluded jobs are skipped WITHOUT
            // counting against MAX_PROMPTS (the live variant used to
            // post only 2 real prompts while a turn ran).
            val skipped = mutableSetOf<String>()
            skipped.addAll(excludeJobIds)
            if (turnRunning) {
                // Never prompt for the job that is running right
                // now, whichever variant the caller asked for.
                serviceState.jobId?.let { skipped.add(it) }
            }
            var promptedCount = 0
            if (checkpoint != null && checkpoint.jobId !in skipped) {
                skipped.add(checkpoint.jobId)
                // Only a prompt that actually posted counts against
                // the cap: a checkpoint prompt dropped because its
                // channel was deleted / permission denied must not
                // starve queued needs-input prompts on a channel
                // that can still post.
                if (postPrompt(
                        context, checkpoint.jobId, checkpoint.chatId,
                        checkpoint.state, checkpoint.updatedAtMs
                    )
                ) {
                    promptedCount++
                }
            }
            // Queued/deferred jobs that never held the checkpoint
            // slot: offer each one too (capped so a long queue cannot
            // spam; dismissing one re-prompts the rest, P3-BG-10, and
            // a resume tap promotes its entry out of the queue via
            // AgentCheckpoint.promoteQueued, P4-BG-02). Still-queued
            // jobs behind a live turn run automatically — prompting
            // them mid-turn would be a dead tap, so the live variant
            // skips them until the turn ends.
            for (entry in queued) {
                if (promptedCount >= MAX_PROMPTS) break
                // Still-queued jobs behind a live turn run
                // automatically (the service rehydrated them into
                // its pending queue); prompting them is a dead tap
                // in every variant.
                if (entry.state == AgentCheckpoint.STATE_QUEUED &&
                    turnRunning
                ) continue
                if (!skipped.add(entry.job.jobId)) continue
                if (postPrompt(
                        context, entry.job.jobId, entry.job.chatId,
                        entry.state, entry.updatedAtMs
                    )
                ) {
                    promptedCount++
                }
            }
        }

        /**
         * P4-BG-02/11: process-start surfacing for App wiring —
         * replaces a running-only check. An already-interrupted
         * checkpoint (e.g. its boot prompt was dropped because
         * notifications were denied or the channel deleted) and
         * persisted queued/deferred jobs are re-offered when the
         * user opens the app, not only at the next boot/update.
         * Live variant: a turn already running in this process is
         * never converted or prompted.
         */
        fun surfaceAtProcessStart(context: Context) {
            postResumePrompts(context, ownerDead = false)
        }

        /** True when the checkpoint slot no longer holds [snapshot]. */
        private fun checkpointChangedSince(
            context: Context,
            snapshot: AgentCheckpoint.Checkpoint,
        ): Boolean {
            val fresh = AgentCheckpoint.load(context) ?: return true
            return fresh.jobId != snapshot.jobId ||
                fresh.updatedAtMs != snapshot.updatedAtMs ||
                fresh.state != snapshot.state
        }

        private const val MAX_PROMPTS = 3

        /**
         * Post one resume / needs-input prompt. Process-start
         * surfacing goes through [surfaceAtProcessStart] (App wiring);
         * this stays public for single-job re-posts (e.g. App
         * re-offering a deferred prompt after a resume tap that
         * arrived while another turn was running, P5-BG-06).
         */
        /**
         * Returns whether the prompt actually posted (false =
         * permission/channel would have dropped it, or the job was
         * dismissed after the caller's snapshot was taken).
         */
        fun postPrompt(
            context: Context,
            jobId: String,
            chatId: String?,
            state: String,
            updatedAtMs: Long = 0L
        ): Boolean {
            // A dismiss landing after the caller's queue/checkpoint
            // snapshot must not be resurrected by this re-post
            // (P5-BG-02 tombstone, checked at post time).
            if (updatedAtMs > 0L &&
                AgentCheckpoint.isDismissed(context, jobId, updatedAtMs)
            ) {
                return false
            }
            val notification: Notification = when (state) {
                AgentCheckpoint.STATE_NEEDS_INPUT ->
                    Notifications.agentDoneNotification(
                        context, jobId, chatId,
                        "There is a question", "Tap to answer",
                        needsInput = true,
                        clearCheckpointOnDismiss = true,
                        checkpointUpdatedAtMs = updatedAtMs,
                        // P4-BG-01: re-posts (dismiss re-prompt) must
                        // not re-heads-up still-visible HIGH prompts.
                        onlyAlertOnce = true
                    )
                else ->
                    Notifications.resumeNotification(
                        context, jobId, chatId,
                        checkpointUpdatedAtMs = updatedAtMs
                    )
            }
            return Notifications.notifySafe(
                context, Notifications.doneId(jobId), notification
            )
        }
    }
}
