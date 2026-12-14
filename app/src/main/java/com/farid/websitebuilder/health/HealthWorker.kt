package com.farid.websitebuilder.health

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/**
 * Periodic background API health check (default every 6 hours).
 *
 * Silent by design: results land in [HealthStore]/[HealthGate] and the
 * status screen; no notification is posted for dead keys/lanes (the
 * Router simply skips them, and the Keys screen shows disabled keys).
 * The checker self-limits (lanes first, 40 keys, 8-minute deadline) to
 * finish well inside WorkManager's execution limit, and an overlapping
 * manual check makes this run a no-op success instead of a double probe.
 * The worker itself never starts a foreground service and needs no
 * manifest entry — WorkManager's own components come from the library.
 *
 * COORDINATOR HOOK: call [HealthScheduler.schedule] once from
 * App.onCreate (next to `HealthStore(context).load()`). It is idempotent
 * (KEEP), so calling it on every app start is safe and also re-arms the
 * schedule after an app update. The Health screen calls it too, so the
 * feature self-arms even before that hook is wired.
 */
class HealthCheckWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            ApiHealthChecker(applicationContext).checkAll()
            // Dead keys/lanes are a successful check, not failed work:
            // retrying immediately would only re-probe the same verdicts.
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Unexpected local failure (prefs/Keystore): one backoff retry,
            // then wait for the next periodic window.
            if (runAttemptCount < 1) Result.retry() else Result.failure()
        }
    }
}

object HealthScheduler {
    const val PERIODIC_WORK_NAME = "wba-api-health-periodic"
    const val ONE_TIME_WORK_NAME = "wba-api-health-now"
    const val PERIOD_HOURS = 6L

    private fun constraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        // A health sweep is never urgent enough to drain a low battery.
        .setRequiresBatteryNotLow(true)
        .build()

    /**
     * Arm the 6-hourly check. First run is delayed 15 minutes so app
     * startup / a just-finished manual check is not immediately repeated;
     * the status screen auto-checks sooner when data is stale.
     */
    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<HealthCheckWorker>(
            PERIOD_HOURS, TimeUnit.HOURS,
        )
            .setConstraints(constraints())
            .setInitialDelay(15, TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
    }

    /** One background check now (e.g. after keys are added in bulk). */
    fun runNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<HealthCheckWorker>()
            .setConstraints(constraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(ONE_TIME_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    fun cancel(context: Context) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
        workManager.cancelUniqueWork(ONE_TIME_WORK_NAME)
    }
}
