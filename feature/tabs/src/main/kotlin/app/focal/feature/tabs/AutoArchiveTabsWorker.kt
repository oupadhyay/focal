package app.focal.feature.tabs

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.focal.database.FocalDatabase
import app.focal.database.TabMetadataEntity
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Background 24h Tab Auto-Tidy Worker (`WorkManager`).
 *
 * Moves idle tabs (`lastActiveEpochMs <= now - 24h`) into the zero-RAM Tidied Tray while
 * **strictly excluding** any tab with `hasUnsentFormDraft == true` (`<input>`, `<textarea>`,
 * or `[contenteditable]` modified by the user) and any category/space with
 * `SpaceEntity.autoTidyEnabled == false`. Tidied tabs remain restorable for 30 days
 * (`TabMetadataEntity.ARCHIVE_RETENTION_MS`) before automatic pruning.
 */
class AutoArchiveTabsWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            runSweepNow(FocalDatabase.getInstance(applicationContext))
            Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "focal_auto_archive_tabs_24h"
        const val SWEEP_INTERVAL_HOURS = 12L
        const val SWEEP_FLEX_HOURS = 2L

        suspend fun runSweepNow(database: FocalDatabase) {
            val nowMs = System.currentTimeMillis()
            val archiveCutoffMs = nowMs - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS
            val purgeCutoffMs = nowMs - TabMetadataEntity.ARCHIVE_RETENTION_MS

            val tabDao = database.tabMetadataDao()
            tabDao.autoArchiveIdleTabsExcludingDrafts(
                cutoffEpochMs = archiveCutoffMs,
                nowEpochMs = nowMs,
            )
            tabDao.purgeExpiredArchives(olderThanEpochMs = purgeCutoffMs)
        }

        fun schedulePeriodicSweep(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .setRequiresDeviceIdle(true)
                .build()

            val request = PeriodicWorkRequestBuilder<AutoArchiveTabsWorker>(
                repeatInterval = SWEEP_INTERVAL_HOURS,
                repeatIntervalTimeUnit = TimeUnit.HOURS,
                flexTimeInterval = SWEEP_FLEX_HOURS,
                flexTimeIntervalUnit = TimeUnit.HOURS,
            )
                .setInitialDelay(SWEEP_INTERVAL_HOURS, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }
    }
}
