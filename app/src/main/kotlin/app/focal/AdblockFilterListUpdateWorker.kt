package app.focal

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.Operation
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.focal.adblock.FilterListRefreshSummary
import app.focal.design.FocalSettingsStore
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Background periodic `WorkManager` job refreshing enabled community and custom adblock filter
 * lists once every 24 hours over unmetered Wi-Fi when battery is not low.
 *
 * Reuses [FocalApplication.adblockFilterListManager] so downloads and native Rust `.dat`
 * recompilation share the existing mutex and atomic persistence path with foreground refreshes.
 * When all enabled lists return `304 Not Modified` (or byte-identical bodies) and the versioned
 * `.dat` cache exists, no native compilation runs.
 */
class AdblockFilterListUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            val autoUpdateEnabled = FocalSettingsStore(applicationContext).read().autoUpdateFilterListsEnabled
            val focalApp = applicationContext as? FocalApplication
            if (!autoUpdateEnabled || focalApp == null) {
                return Result.success()
            }
            val manager = focalApp.adblockFilterListManager
            manager.ensureLoaded()
            val enabledCount = manager.state.value.lists.count { it.isEnabled }
            executeRefresh(
                autoUpdateEnabled = autoUpdateEnabled,
                enabledListCount = enabledCount,
                runAttemptCount = runAttemptCount,
                refresh = { manager.refreshEnabledLists() },
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.success()
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "focal_adblock_filter_lists_auto_update_v1"
        const val UPDATE_INTERVAL_HOURS = 24L
        const val UPDATE_FLEX_HOURS = 4L
        const val INITIAL_DELAY_MINUTES = 15L
        const val BACKOFF_DELAY_MINUTES = 30L
        const val MAX_RETRY_ATTEMPTS = 3

        internal suspend fun executeRefresh(
            autoUpdateEnabled: Boolean,
            enabledListCount: Int,
            runAttemptCount: Int,
            refresh: suspend () -> FilterListRefreshSummary,
        ): ListenableWorker.Result {
            if (!autoUpdateEnabled || enabledListCount <= 0) {
                return ListenableWorker.Result.success()
            }
            val summary = refresh()
            return if (summary.failedCount > 0 && summary.updatedCount == 0 && runAttemptCount < MAX_RETRY_ATTEMPTS) {
                ListenableWorker.Result.retry()
            } else {
                ListenableWorker.Result.success()
            }
        }

        internal fun buildWorkRequest(): PeriodicWorkRequest {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresBatteryNotLow(true)
                .build()

            return PeriodicWorkRequestBuilder<AdblockFilterListUpdateWorker>(
                repeatInterval = UPDATE_INTERVAL_HOURS,
                repeatIntervalTimeUnit = TimeUnit.HOURS,
                flexTimeInterval = UPDATE_FLEX_HOURS,
                flexTimeIntervalUnit = TimeUnit.HOURS,
            )
                .setInitialDelay(INITIAL_DELAY_MINUTES, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    BACKOFF_DELAY_MINUTES,
                    TimeUnit.MINUTES,
                )
                .build()
        }

        fun schedulePeriodicUpdate(context: Context): Operation =
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                buildWorkRequest(),
            )

        fun cancelPeriodicUpdate(context: Context): Operation =
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME)

        fun syncSchedule(context: Context, enabled: Boolean): Operation =
            if (enabled) {
                schedulePeriodicUpdate(context)
            } else {
                cancelPeriodicUpdate(context)
            }
    }
}
