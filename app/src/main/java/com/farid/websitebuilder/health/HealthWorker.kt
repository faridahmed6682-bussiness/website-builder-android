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
 * [HealthScheduler.schedule] is called from MainActivity startup
 * (next to `HealthStore(context).load()`) and by the Health screen;
 * it is idempotent (KEEP), so calling it on every app start is safe.
 * KEEP also means a spec change in an app update (constraints,
 * backoff) does NOT replace an already-armed schedule — that is
 * deliberate: UPDATE would risk re-applying the initial delay on
 * every app start and postponing the check indefinitely.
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
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Throwable) {
            // Throwable, not just Exception: an Error from a probe/
            // store path must end as a bounded retry/failure, not
            // escape doWork and leave WorkManager to treat the run
            // as a crash with no backoff bookkeeping.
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

    private fun constraints(
        requireBatteryNotLow: Boolean = true,
    ): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        // A periodic sweep is never urgent enough to drain a low
        // battery. A runNow after keys were just added is different:
        // the user is in the app now, and deferring it until the
        // battery recovers defeats surfacing dead new keys early.
        .setRequiresBatteryNotLow(requireBatteryNotLow)
        .build()

    /**
     * Enqueue guarded: WorkManager.getInstance throws if its
     * auto-init provider was disabled/removed, and arming a health
     * check must never crash app startup or the Health screen.
     * Losing the schedule is recoverable (next start retries);
     * a startup crash loop is not.
     */
    private fun enqueue(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            // Schedule lost; next app start / Health screen retries.
        }
    }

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
        enqueue {
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(
                    PERIODIC_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
        }
    }

    /** One background check now (e.g. after keys are added in bulk). */
    fun runNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<HealthCheckWorker>()
            .setConstraints(constraints(requireBatteryNotLow = false))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
            .build()
        enqueue {
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(
                    ONE_TIME_WORK_NAME, ExistingWorkPolicy.KEEP, request,
                )
        }
    }
}
