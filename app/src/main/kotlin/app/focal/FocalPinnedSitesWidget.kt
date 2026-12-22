package app.focal

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import app.focal.database.BookmarkEntity
import app.focal.database.FocalDatabase
import app.focal.design.BuiltInFaviconBitmapRenderer
import app.focal.design.FaviconCache
import app.focal.feature.search.DefaultSearchSquirclePins
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Pure-data representation of a single pinned site rendered inside [FocalPinnedSitesWidget].
 */
internal data class PinnedWidgetSite(
    val title: String,
    val url: String,
    val shortCode: String = "",
)

/**
 * Adaptive 4×2 Home-Screen Widget combining Focal's Search + Private Aperture bar with up to 5
 * pinned-site squircle tiles backed by Room `BookmarkDao.getQuickSearchPinsOnce()`.
 *
 * Headless updates strictly stay off the interactive cold-start graph (never calling
 * `ensureInteractiveServicesStarted()`) and perform zero network I/O by relying on
 * [BuiltInFaviconBitmapRenderer] + [FaviconCache.loadLocalBitmapOnly].
 */
class FocalPinnedSitesWidget : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        if (appWidgetIds.isEmpty()) return
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val focalApp = appContext as? FocalApplication
        if (focalApp != null) {
            focalApp.applicationScope.launch(Dispatchers.IO) {
                try {
                    updateWidgetsHeadless(appContext, appWidgetManager, appWidgetIds, focalApp.database)
                } finally {
                    pendingResult.finish()
                }
            }
        } else {
            try {
                val fallbackPins = defaultFallbackPins()
                for (widgetId in appWidgetIds) {
                    val options = runCatching { appWidgetManager.getAppWidgetOptions(widgetId) }.getOrNull()
                    val views = buildRemoteViews(appContext, widgetId, fallbackPins, options)
                    appWidgetManager.updateAppWidget(widgetId, views)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val focalApp = appContext as? FocalApplication
        if (focalApp != null) {
            focalApp.applicationScope.launch(Dispatchers.IO) {
                try {
                    val pins = loadPinnedSitesHeadless(focalApp.database)
                    val views = buildRemoteViews(appContext, appWidgetId, pins, newOptions)
                    appWidgetManager.updateAppWidget(appWidgetId, views)
                } finally {
                    pendingResult.finish()
                }
            }
        } else {
            try {
                val views = buildRemoteViews(appContext, appWidgetId, defaultFallbackPins(), newOptions)
                appWidgetManager.updateAppWidget(appWidgetId, views)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val MAX_SLOTS: Int = 5
        internal const val FIVE_SLOT_MIN_WIDTH_DP: Int = 260
        internal const val LABEL_MIN_HEIGHT_DP: Int = 150

        private val slotContainerIds = intArrayOf(
            R.id.focal_widget_pin_slot_0,
            R.id.focal_widget_pin_slot_1,
            R.id.focal_widget_pin_slot_2,
            R.id.focal_widget_pin_slot_3,
            R.id.focal_widget_pin_slot_4,
        )

        private val slotIconIds = intArrayOf(
            R.id.focal_widget_pin_icon_0,
            R.id.focal_widget_pin_icon_1,
            R.id.focal_widget_pin_icon_2,
            R.id.focal_widget_pin_icon_3,
            R.id.focal_widget_pin_icon_4,
        )

        private val slotLabelIds = intArrayOf(
            R.id.focal_widget_pin_label_0,
            R.id.focal_widget_pin_label_1,
            R.id.focal_widget_pin_label_2,
            R.id.focal_widget_pin_label_3,
            R.id.focal_widget_pin_label_4,
        )

        internal fun pinSlotRequestCode(appWidgetId: Int, slotIndex: Int): Int =
            2000 + appWidgetId * 10 + slotIndex

        internal fun searchRequestCode(appWidgetId: Int): Int =
            2000 + appWidgetId * 10 + 5

        internal fun privateRequestCode(appWidgetId: Int): Int =
            2000 + appWidgetId * 10 + 6

        internal fun resolveVisibleSlotCount(options: Bundle?): Int {
            val minWidthDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) ?: 0
            return if (minWidthDp in 1 until FIVE_SLOT_MIN_WIDTH_DP) 4 else MAX_SLOTS
        }

        /** Portrait widget height is reported as `MAX_HEIGHT`; short widgets show icons only. */
        internal fun shouldHideSiteLabels(options: Bundle?): Boolean {
            val heightDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0) ?: 0
            return heightDp in 1 until LABEL_MIN_HEIGHT_DP
        }

        internal fun defaultFallbackPins(): List<PinnedWidgetSite> =
            DefaultSearchSquirclePins.take(MAX_SLOTS).map { pin ->
                PinnedWidgetSite(
                    title = pin.title,
                    url = pin.url,
                    shortCode = pin.shortCode,
                )
            }

        internal fun mapBookmarksToPinnedSites(bookmarks: List<BookmarkEntity>): List<PinnedWidgetSite> {
            val mapped = bookmarks.mapNotNull { entity ->
                val safeUrl = entity.url?.trim()?.takeIf {
                    it.startsWith("https://", ignoreCase = true) ||
                        it.startsWith("http://", ignoreCase = true)
                } ?: return@mapNotNull null
                val resolvedTitle = entity.title.trim().ifEmpty {
                    FaviconCache.normalizeHost(safeUrl).ifEmpty { safeUrl }
                }
                PinnedWidgetSite(
                    title = resolvedTitle,
                    url = safeUrl,
                    shortCode = entity.shortCode?.trim().orEmpty(),
                )
            }.take(MAX_SLOTS)
            return mapped.ifEmpty { defaultFallbackPins() }
        }

        internal suspend fun loadPinnedSitesHeadless(database: FocalDatabase): List<PinnedWidgetSite> {
            val entities = runCatching {
                database.bookmarkDao().getQuickSearchPinsOnce(limit = MAX_SLOTS)
            }.getOrDefault(emptyList())
            return mapBookmarksToPinnedSites(entities)
        }

        internal suspend fun updateWidgetsHeadless(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetIds: IntArray,
            database: FocalDatabase,
        ) {
            val pins = loadPinnedSitesHeadless(database)
            for (widgetId in appWidgetIds) {
                val options = runCatching { appWidgetManager.getAppWidgetOptions(widgetId) }.getOrNull()
                val views = buildRemoteViews(context, widgetId, pins, options)
                appWidgetManager.updateAppWidget(widgetId, views)
            }
        }

        internal fun buildRemoteViews(
            context: Context,
            appWidgetId: Int,
            pins: List<PinnedWidgetSite>,
            options: Bundle? = null,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.focal_pinned_sites_widget)
            val isDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES

            // Top row Search & Private Aperture actions with dedicated non-overlapping requestCodes (+5, +6)
            val searchIntent = Intent(context, BrowserActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                putExtra(FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE, FocalQuickLaunchWidget.LAUNCH_MODE_SEARCH)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            views.setOnClickPendingIntent(
                R.id.focal_widget_search_area,
                PendingIntent.getActivity(
                    context,
                    searchRequestCode(appWidgetId),
                    searchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )

            val privateIntent = Intent(context, BrowserActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                putExtra(FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE, FocalQuickLaunchWidget.LAUNCH_MODE_PRIVATE)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            views.setOnClickPendingIntent(
                R.id.focal_widget_private_button,
                PendingIntent.getActivity(
                    context,
                    privateRequestCode(appWidgetId),
                    privateIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )

            // Bottom row: 4 or 5 pinned-site squircle tiles with distinct Intent.data + per-slot requestCode
            val visibleSlotCount = resolveVisibleSlotCount(options)
            val labelVisibility = if (shouldHideSiteLabels(options)) View.GONE else View.VISIBLE
            val displayedPins = pins.take(visibleSlotCount)
            for (slotIndex in 0 until MAX_SLOTS) {
                val containerId = slotContainerIds[slotIndex]
                val pin = displayedPins.getOrNull(slotIndex)
                if (pin == null) {
                    views.setViewVisibility(containerId, View.GONE)
                    continue
                }
                views.setViewVisibility(containerId, View.VISIBLE)
                views.setTextViewText(slotLabelIds[slotIndex], pin.title)
                views.setViewVisibility(slotLabelIds[slotIndex], labelVisibility)
                views.setContentDescription(containerId, pin.title)

                val tileBitmap = BuiltInFaviconBitmapRenderer.renderTileBitmap(
                    context = context,
                    urlOrDomain = pin.url,
                    title = pin.title,
                    shortCode = pin.shortCode,
                    sizePx = BuiltInFaviconBitmapRenderer.DEFAULT_TILE_SIZE_PX,
                    isDarkTheme = isDark,
                )
                views.setImageViewBitmap(slotIconIds[slotIndex], tileBitmap)

                val openPinIntent = Intent(context, BrowserActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    data = Uri.parse(pin.url)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                val openPinPending = PendingIntent.getActivity(
                    context,
                    pinSlotRequestCode(appWidgetId, slotIndex),
                    openPinIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                views.setOnClickPendingIntent(containerId, openPinPending)
            }

            return views
        }
    }
}

/**
 * Lightweight coordinator refreshing placed [FocalPinnedSitesWidget] instances on bookmark or
 * favicon mutations. Short-circuits immediately with zero DB or bitmap work when no 4×2 widget
 * is placed on the launcher.
 */
object FocalWidgets {

    fun requestPinnedSitesRefresh(context: Context) {
        val appContext = context.applicationContext
        val manager = runCatching { AppWidgetManager.getInstance(appContext) }.getOrNull() ?: return
        val widgetIds = runCatching {
            manager.getAppWidgetIds(ComponentName(appContext, FocalPinnedSitesWidget::class.java))
        }.getOrNull()
        if (widgetIds == null || widgetIds.isEmpty()) return

        val focalApp = appContext as? FocalApplication
        if (focalApp != null) {
            focalApp.applicationScope.launch(Dispatchers.IO) {
                FocalPinnedSitesWidget.updateWidgetsHeadless(
                    context = appContext,
                    appWidgetManager = manager,
                    appWidgetIds = widgetIds,
                    database = focalApp.database,
                )
            }
        } else {
            val updateIntent = Intent(appContext, FocalPinnedSitesWidget::class.java).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, widgetIds)
            }
            runCatching { appContext.sendBroadcast(updateIntent) }
        }
    }

    /**
     * Refreshes placed 4×2 widgets only if [writtenHost] matches one of the currently pinned
     * quick-search sites, avoiding unnecessary widget redraws during normal browsing.
     */
    fun requestPinnedSitesRefreshIfHostPinned(context: Context, writtenHost: String) {
        val normalized = FaviconCache.normalizeHost(writtenHost)
        if (normalized.isEmpty()) return
        val appContext = context.applicationContext
        val manager = runCatching { AppWidgetManager.getInstance(appContext) }.getOrNull() ?: return
        val widgetIds = runCatching {
            manager.getAppWidgetIds(ComponentName(appContext, FocalPinnedSitesWidget::class.java))
        }.getOrNull()
        if (widgetIds == null || widgetIds.isEmpty()) return

        val focalApp = appContext as? FocalApplication ?: return
        focalApp.applicationScope.launch(Dispatchers.IO) {
            val pins = FocalPinnedSitesWidget.loadPinnedSitesHeadless(focalApp.database)
            val matches = pins.any { FaviconCache.normalizeHost(it.url) == normalized }
            if (matches) {
                for (widgetId in widgetIds) {
                    val options = runCatching { manager.getAppWidgetOptions(widgetId) }.getOrNull()
                    val views = FocalPinnedSitesWidget.buildRemoteViews(appContext, widgetId, pins, options)
                    manager.updateAppWidget(widgetId, views)
                }
            }
        }
    }
}
