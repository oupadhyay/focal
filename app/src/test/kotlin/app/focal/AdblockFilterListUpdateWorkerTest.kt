package app.focal

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.focal.adblock.AdblockFilterListEntry
import app.focal.adblock.AdblockFilterListsState
import app.focal.adblock.FilterListRefreshSummary
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdblockFilterListUpdateWorkerTest {

    @Test
    fun buildWorkRequest_usesDailyUnmeteredBatterySafeConstraintsWithoutDeviceIdle() {
        val request = AdblockFilterListUpdateWorker.buildWorkRequest()
        val spec = request.workSpec

        assertEquals(TimeUnit.HOURS.toMillis(24L), spec.intervalDuration)
        assertEquals(TimeUnit.HOURS.toMillis(4L), spec.flexDuration)
        assertEquals(TimeUnit.MINUTES.toMillis(15L), spec.initialDelay)
        assertEquals(NetworkType.UNMETERED, spec.constraints.requiredNetworkType)
        assertTrue(spec.constraints.requiresBatteryNotLow())
        assertFalse(spec.constraints.requiresDeviceIdle())
    }

    /** The daily work first runs after about 20 hours, so a new installation needs its own download. */
    @Test
    fun firstDownload_startsWithoutDelayAndOnlyUntilAListWasDownloaded() {
        val spec = AdblockFilterListUpdateWorker.buildFirstDownloadRequest().workSpec
        assertEquals(0L, spec.initialDelay)
        assertFalse(spec.isPeriodic)
        assertEquals(NetworkType.UNMETERED, spec.constraints.requiredNetworkType)
        assertTrue(spec.constraints.requiresBatteryNotLow())

        fun list(id: String, isEnabled: Boolean, updatedAt: Long) = AdblockFilterListEntry(
            id = id,
            name = id,
            url = "https://example.com/$id.txt",
            isBuiltIn = true,
            isEnabled = isEnabled,
            lastUpdatedEpochMs = updatedAt,
        )
        val neverDownloaded = AdblockFilterListsState(
            lists = listOf(list("a", isEnabled = true, updatedAt = 0L), list("b", isEnabled = false, updatedAt = 5L)),
            // A failed attempt also sets this time
            lastRefreshEpochMs = 9L,
        )
        assertTrue(AdblockFilterListUpdateWorker.needsFirstDownload(neverDownloaded))
        val downloaded = neverDownloaded.copy(lists = listOf(list("a", isEnabled = true, updatedAt = 5L)))
        assertFalse(AdblockFilterListUpdateWorker.needsFirstDownload(downloaded))
        val allOff = neverDownloaded.copy(lists = listOf(list("a", isEnabled = false, updatedAt = 0L)))
        assertFalse(AdblockFilterListUpdateWorker.needsFirstDownload(allOff))
    }

    @Test
    fun executeRefresh_skipsWhenDisabledOrNoListsEnabled() = runBlocking {
        var refreshCalls = 0
        val disabledResult = AdblockFilterListUpdateWorker.executeRefresh(
            autoUpdateEnabled = false,
            enabledListCount = 4,
            runAttemptCount = 0,
            refresh = {
                refreshCalls++
                FilterListRefreshSummary(4, 0, 100, true)
            },
        )
        assertEquals(ListenableWorker.Result.success(), disabledResult)
        assertEquals(0, refreshCalls)

        val emptyResult = AdblockFilterListUpdateWorker.executeRefresh(
            autoUpdateEnabled = true,
            enabledListCount = 0,
            runAttemptCount = 0,
            refresh = {
                refreshCalls++
                FilterListRefreshSummary(0, 0, 0, false)
            },
        )
        assertEquals(ListenableWorker.Result.success(), emptyResult)
        assertEquals(0, refreshCalls)
    }

    @Test
    fun executeRefresh_retriesTotalFailureUpToCapAndAcceptsPartialSuccess() = runBlocking {
        val retryResult = AdblockFilterListUpdateWorker.executeRefresh(
            autoUpdateEnabled = true,
            enabledListCount = 4,
            runAttemptCount = 0,
            refresh = { FilterListRefreshSummary(updatedCount = 0, failedCount = 4, totalRulesCompiled = 0, engineReloaded = false) },
        )
        assertEquals(ListenableWorker.Result.retry(), retryResult)

        val cappedResult = AdblockFilterListUpdateWorker.executeRefresh(
            autoUpdateEnabled = true,
            enabledListCount = 4,
            runAttemptCount = AdblockFilterListUpdateWorker.MAX_RETRY_ATTEMPTS,
            refresh = { FilterListRefreshSummary(updatedCount = 0, failedCount = 4, totalRulesCompiled = 0, engineReloaded = false) },
        )
        assertEquals(ListenableWorker.Result.success(), cappedResult)

        val partialResult = AdblockFilterListUpdateWorker.executeRefresh(
            autoUpdateEnabled = true,
            enabledListCount = 4,
            runAttemptCount = 0,
            refresh = { FilterListRefreshSummary(updatedCount = 3, failedCount = 1, totalRulesCompiled = 42, engineReloaded = true) },
        )
        assertEquals(ListenableWorker.Result.success(), partialResult)
    }

    @Test
    fun syncSchedule_enqueuesAndCancelsUniquePeriodicWork() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(
                context,
                Configuration.Builder()
                    .setMinimumLoggingLevel(Log.WARN)
                    .build(),
            )
        }
        val workManager = WorkManager.getInstance(context)

        AdblockFilterListUpdateWorker.syncSchedule(context, enabled = true)
            .result
            .get(5, TimeUnit.SECONDS)
        val enqueued = workManager
            .getWorkInfosForUniqueWork(AdblockFilterListUpdateWorker.UNIQUE_WORK_NAME)
            .get(5, TimeUnit.SECONDS)
        assertEquals(1, enqueued.size)
        assertEquals(WorkInfo.State.ENQUEUED, enqueued.single().state)

        AdblockFilterListUpdateWorker.syncSchedule(context, enabled = false)
            .result
            .get(5, TimeUnit.SECONDS)
        val cancelled = workManager
            .getWorkInfosForUniqueWork(AdblockFilterListUpdateWorker.UNIQUE_WORK_NAME)
            .get(5, TimeUnit.SECONDS)
        assertTrue(cancelled.isEmpty() || cancelled.all { it.state == WorkInfo.State.CANCELLED })
    }
}
