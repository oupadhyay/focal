package app.focal

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews

/**
 * Adaptive 4×1 Home-Screen Quick-Launch Widget for Focal:
 * - Tapping the Search pill launches straight into [BrowserActivity] with `SearchSheet` open.
 * - Tapping the Private Aperture (`◎`) action launches straight into a Private Aperture search,
 *   compacting its text label to a crisp `◎` button on narrow launcher widths.
 */
class FocalQuickLaunchWidget : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        for (widgetId in appWidgetIds) {
            val options = runCatching { appWidgetManager.getAppWidgetOptions(widgetId) }.getOrNull()
            updateWidget(context, appWidgetManager, widgetId, options)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        updateWidget(context, appWidgetManager, appWidgetId, newOptions)
    }

    companion object {
        const val EXTRA_LAUNCH_MODE = "app.focal.extra.LAUNCH_MODE"
        const val LAUNCH_MODE_SEARCH = "search"
        const val LAUNCH_MODE_PRIVATE = "private"
        internal const val NARROW_COMPACT_WIDTH_DP = 230

        internal fun searchRequestCode(appWidgetId: Int): Int = 1000 + appWidgetId * 2

        internal fun privateRequestCode(appWidgetId: Int): Int = 1001 + appWidgetId * 2

        internal fun shouldCollapsePrivateLabel(options: Bundle?): Boolean {
            val minWidthDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) ?: 0
            return minWidthDp in 1 until NARROW_COMPACT_WIDTH_DP
        }

        internal fun buildRemoteViews(
            context: Context,
            appWidgetId: Int,
            options: Bundle? = null,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.focal_quick_launch_widget)
            val compactPrivate = shouldCollapsePrivateLabel(options)
            views.setViewVisibility(
                R.id.focal_widget_private_label,
                if (compactPrivate) View.GONE else View.VISIBLE,
            )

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
            options: Bundle? = null,
        ) {
            val resolvedOptions = options
                ?: runCatching { appWidgetManager.getAppWidgetOptions(appWidgetId) }.getOrNull()
            val views = buildRemoteViews(context, appWidgetId, resolvedOptions)
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }
}
