package app.focal

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * Adaptive 4×1 Home-Screen Quick-Launch Widget for Focal:
 * - Tapping the Search pill launches straight into [BrowserActivity] with `SearchSheet` open.
 * - Tapping the Private Aperture (`◎`) button launches straight into a Private Aperture search.
 */
class FocalQuickLaunchWidget : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        for (widgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, widgetId)
        }
    }

    companion object {
        const val EXTRA_LAUNCH_MODE = "app.focal.extra.LAUNCH_MODE"
        const val LAUNCH_MODE_SEARCH = "search"
        const val LAUNCH_MODE_PRIVATE = "private"

        /** Followed by a tab id. Used by snoozed-tab notifications. */
        const val LAUNCH_MODE_TAB_PREFIX = "tab:"

        internal fun searchRequestCode(appWidgetId: Int): Int = 1000 + appWidgetId * 2

        internal fun privateRequestCode(appWidgetId: Int): Int = 1001 + appWidgetId * 2

        internal fun buildRemoteViews(
            context: Context,
            appWidgetId: Int,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.focal_quick_launch_widget)

            val searchIntent = Intent(context, BrowserActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                putExtra(EXTRA_LAUNCH_MODE, LAUNCH_MODE_SEARCH)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val searchPending = PendingIntent.getActivity(
                context,
                searchRequestCode(appWidgetId),
                searchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val privateIntent = Intent(context, BrowserActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                putExtra(EXTRA_LAUNCH_MODE, LAUNCH_MODE_PRIVATE)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val privatePending = PendingIntent.getActivity(
                context,
                privateRequestCode(appWidgetId),
                privateIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            views.setOnClickPendingIntent(R.id.focal_widget_search_area, searchPending)
            views.setOnClickPendingIntent(R.id.focal_widget_private_button, privatePending)
            return views
        }

        fun updateWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
        ) {
            val views = buildRemoteViews(context, appWidgetId)
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }
}
