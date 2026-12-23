package app.focal

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.DateUtils
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.focal.database.FocalDatabase
import app.focal.database.TabMetadataEntity
import kotlinx.coroutines.CancellationException
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.TimeUnit

/** A moment a tab can be snoozed to. */
internal data class SnoozeOption(val label: String, val wakeAt: ZonedDateTime)

internal object SnoozeOptions {
    private val MORNING = LocalTime.of(9, 0)
    private val EVENING = LocalTime.of(18, 0)
    private const val LATER_TODAY_HOURS = 3L
    private const val LATEST_LATER_TODAY_HOUR = 21

    /** Choices for [now], soonest first. Two choices never share the same time. */
    fun forNow(now: ZonedDateTime): List<SnoozeOption> {
        fun at(day: ZonedDateTime, time: LocalTime) = day.with(time)
        val later = now.plusHours(LATER_TODAY_HOURS).withSecond(0).withNano(0)
        val options = buildList {
            if (later.toLocalDate() == now.toLocalDate() && later.hour <= LATEST_LATER_TODAY_HOUR) {
                add(SnoozeOption("Later Today", later))
            }
            if (now.toLocalTime().isBefore(EVENING.minusHours(1))) {
                add(SnoozeOption("This Evening", at(now, EVENING)))
            }
            add(SnoozeOption("Tomorrow", at(now.plusDays(1), MORNING)))
            if (now.dayOfWeek < DayOfWeek.SATURDAY) {
                add(
                    SnoozeOption(
                        "This Weekend",
                        at(now.with(TemporalAdjusters.next(DayOfWeek.SATURDAY)), MORNING),
                    ),
                )
            }
            add(SnoozeOption("Next Week", at(now.with(TemporalAdjusters.next(DayOfWeek.MONDAY)), MORNING)))
        }
        return options.distinctBy { it.wakeAt.toInstant() }.sortedBy { it.wakeAt.toInstant() }
    }

    fun formatWakeTime(context: Context, epochMs: Long): String = DateUtils.formatDateTime(
        context,
        epochMs,
        DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY or DateUtils.FORMAT_SHOW_TIME,
    )
}

/**
 * Brings snoozed tabs back when their time comes and tells the user.
 *
 * Android may run this late to save battery. Focal also wakes due tabs each time it opens
 * (`BrowserSessionViewModel.wakeDueSnoozedTabs`), so an open app never shows a tab late.
 */
class SnoozedTabsWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = try {
        val dao = FocalDatabase.getInstance(applicationContext).tabMetadataDao()
        dao.wakeDueSnoozedTabs(System.currentTimeMillis()).forEach { notifyTabIsBack(applicationContext, it) }
        // Appends after this run. Replacing the unique work here would cancel this worker.
        scheduleAt(applicationContext, dao.nextSnoozeWakeTime(), ExistingWorkPolicy.APPEND_OR_REPLACE)
        Result.success()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        Result.retry()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "focal_wake_snoozed_tabs"
        private const val CHANNEL_ID = "snoozed_tabs"
        private const val NOTIFICATION_ID = 7301

        /** Points the single pending job at the earliest snoozed tab, or removes it if there is none. */
        suspend fun reschedule(context: Context, database: FocalDatabase) {
            scheduleAt(context, database.tabMetadataDao().nextSnoozeWakeTime(), ExistingWorkPolicy.REPLACE)
        }

        private fun scheduleAt(context: Context, wakeAtEpochMs: Long?, policy: ExistingWorkPolicy) {
            val workManager = WorkManager.getInstance(context.applicationContext)
            if (wakeAtEpochMs == null) {
                if (policy == ExistingWorkPolicy.REPLACE) workManager.cancelUniqueWork(UNIQUE_WORK_NAME)
                return
            }
            val delayMs = (wakeAtEpochMs - System.currentTimeMillis()).coerceAtLeast(0L)
            workManager.enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                policy,
                OneTimeWorkRequestBuilder<SnoozedTabsWorker>()
                    .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                    .build(),
            )
        }

        fun canNotify(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

        /** Asks once a tab is snoozed. Without the permission the tab still comes back, silently. */
        fun requestNotificationPermission(activity: Activity) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || canNotify(activity)) return
            ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }

        private fun notifyTabIsBack(context: Context, tab: TabMetadataEntity) {
            if (!canNotify(context)) return
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Snoozed tabs", NotificationManager.IMPORTANCE_DEFAULT),
            )
            val open = PendingIntent.getActivity(
                context,
                tab.id.hashCode(),
                Intent(context, BrowserActivity::class.java)
                    .setAction("app.focal.action.OPEN_SNOOZED_TAB:${tab.id}")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE, FocalQuickLaunchWidget.LAUNCH_MODE_TAB_PREFIX + tab.id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.focal_widget_aperture_icon)
                .setContentTitle(tab.title.ifBlank { tab.domain })
                .setContentText("Snoozed tab · ${tab.domain}")
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            try {
                NotificationManagerCompat.from(context).notify(tab.id, NOTIFICATION_ID, notification)
            } catch (_: SecurityException) {
                // The permission was removed between the check and this call.
            }
        }
    }
}
