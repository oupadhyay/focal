package app.focal

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.focal.adblock.AdblockFilterListsState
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
 *
 * WorkManager runs flexible periodic work at the end of each period, so the first daily refresh comes
 * 20 hours or more after installation. Until then only the small built-in rules would apply, so a new
 * installation also gets a one-time download as soon as the same network and battery limits allow it.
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
        const val FIRST_DOWNLOAD_WORK_NAME = "focal_adblock_filter_lists_first_download_v1"
        const val UPDATE_INTERVAL_HOURS = 24L
        const val UPDATE_FLEX_HOURS = 4L
        const val INITIAL_DELAY_MINUTES = 15L
        const val BACKOFF_DELAY_MINUTES = 30L
        const val FIRST_DOWNLOAD_BACKOFF_MINUTES = 2L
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

        internal fun needsFirstDownload(state: AdblockFilterListsState): Boolean {
            val enabled = state.lists.filter { it.isEnabled }
            return enabled.isNotEmpty() && enabled.none { it.lastUpdatedEpochMs > 0L }
        }

        private fun buildConstraints(): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresBatteryNotLow(true)
                .build()

        internal fun buildFirstDownloadRequest(): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<AdblockFilterListUpdateWorker>()
                .setConstraints(buildConstraints())
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    FIRST_DOWNLOAD_BACKOFF_MINUTES,
                    TimeUnit.MINUTES,
                )
                .build()

        internal fun buildWorkRequest(): PeriodicWorkRequest =
            PeriodicWorkRequestBuilder<AdblockFilterListUpdateWorker>(
                repeatInterval = UPDATE_INTERVAL_HOURS,
                repeatIntervalTimeUnit = TimeUnit.HOURS,
                flexTimeInterval = UPDATE_FLEX_HOURS,
                flexTimeIntervalUnit = TimeUnit.HOURS,
            )
                .setInitialDelay(INITIAL_DELAY_MINUTES, TimeUnit.MINUTES)
                .setConstraints(buildConstraints())
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    BACKOFF_DELAY_MINUTES,
                    TimeUnit.MINUTES,
                )
                .build()

        fun scheduleFirstDownload(context: Context): Operation =
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                FIRST_DOWNLOAD_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                buildFirstDownloadRequest(),
            )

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
                WorkManager.getInstance(context.applicationContext).cancelUniqueWork(FIRST_DOWNLOAD_WORK_NAME)
                cancelPeriodicUpdate(context)
            }
    }
}
