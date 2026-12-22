package app.focal

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.database.BookmarkEntity
import app.focal.database.FocalDatabase
import app.focal.database.FocalDatabaseDefaults
import app.focal.database.SpaceEntity
import app.focal.sync.InMemorySyncStateStore
import app.focal.sync.SyncRelaySessionManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class FocalWidgetsTest {

    @Test
    fun bookmarkDao_getQuickSearchPinsOnce_isDeterministicAndExcludesFoldersAndUnpinned() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, FocalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.openHelper.writableDatabase
        try {
            runBlocking {
                FocalDatabaseDefaults.seedIfEmpty(db)
                // Add a folder and an unpinned bookmark and a null-url pinned row
                val now = System.currentTimeMillis()
                db.bookmarkDao().upsertAll(
                    listOf(
                        BookmarkEntity(
                            id = "folder-test",
                            spaceId = "personal",
                            isFolder = true,
                            isPinnedSquircle = true,
                            title = "Should Exclude Folder",
                            url = null,
                            sortOrder = -5,
                            createdAtEpochMs = now,
                            updatedAtEpochMs = now,
                        ),
                        BookmarkEntity(
                            id = "unpinned-test",
                            spaceId = "personal",
                            isFolder = false,
                            isPinnedSquircle = false,
                            title = "Unpinned Site",
                            url = "https://unpinned.example",
                            sortOrder = -10,
                            createdAtEpochMs = now,
                            updatedAtEpochMs = now,
                        ),
                    ),
                )

                val once = db.bookmarkDao().getQuickSearchPinsOnce(limit = 5)
                val observed = db.bookmarkDao().observeQuickSearchPins(limit = 5).first()

                assertEquals(5, once.size)
                assertEquals(once.map { it.id }, observed.map { it.id })
                // Preserves exact seeded order [IMDb, GitHub, HN, Wikipedia, Android]
                assertEquals(
                    listOf("IMDb", "GitHub", "HN", "Wikipedia", "Android"),
                    once.map { it.title },
                )
                assertTrue(once.all { !it.isFolder && it.isPinnedSquircle && !it.url.isNullOrBlank() })
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun quickLaunchWidget_isOneFixedHeightPillInAnyCell_andTargetsBrowserActivity() {
        val app = ApplicationProvider.getApplicationContext<Application>()

        // A tall launcher cell must not stretch the pill or paint an empty card around it
        val wideRoot = FocalQuickLaunchWidget.buildRemoteViews(app, appWidgetId = 7).apply(app, FrameLayout(app))
        layoutAt(wideRoot, widthDp = 405, heightDp = 106)
        assertNull("4x1 root must stay transparent", wideRoot.background)
        val pill = (wideRoot as ViewGroup).getChildAt(0)
        assertEquals(dp(56), pill.height)
        assertEquals(wideRoot.width, pill.width)
        assertEquals((wideRoot.height - pill.height) / 2, pill.top)

        // Request codes are distinct per action & per widgetId
        assertNotEquals(
            FocalQuickLaunchWidget.searchRequestCode(7),
            FocalQuickLaunchWidget.privateRequestCode(7),
        )
        assertNotEquals(
            FocalQuickLaunchWidget.searchRequestCode(7),
            FocalQuickLaunchWidget.searchRequestCode(8),
        )

        // Click search & private areas to inspect real PendingIntents
        wideRoot.findViewById<View>(R.id.focal_widget_search_area).performClick()
        val searchIntent = shadowOf(app).nextStartedActivity
        assertNotNull("Expected Search click to start BrowserActivity", searchIntent)
        assertEquals(BrowserActivity::class.java.name, searchIntent.component?.className)
        assertEquals(Intent.ACTION_MAIN, searchIntent.action)
        assertEquals(
            FocalQuickLaunchWidget.LAUNCH_MODE_SEARCH,
            searchIntent.getStringExtra(FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE),
        )

        wideRoot.findViewById<View>(R.id.focal_widget_private_button).performClick()
        val privateIntent = shadowOf(app).nextStartedActivity
        assertNotNull("Expected Private click to start BrowserActivity", privateIntent)
        assertEquals(BrowserActivity::class.java.name, privateIntent.component?.className)
        assertEquals(
            FocalQuickLaunchWidget.LAUNCH_MODE_PRIVATE,
            privateIntent.getStringExtra(FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE),
        )
    }

    @Test
    fun pinnedSitesWidget_adapts4vs5Slots_rendersIconsWithoutNetwork_andFiresDistinctBrowserActivityIntents() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val fallbackPins = FocalPinnedSitesWidget.mapBookmarksToPinnedSites(emptyList())
        assertEquals(5, fallbackPins.size)

        val pins = listOf(
            PinnedWidgetSite("IMDb", "https://www.imdb.com", "IM"),
            PinnedWidgetSite("GitHub", "https://github.com", "GH"),
            PinnedWidgetSite("HN", "https://news.ycombinator.com", "HN"),
            PinnedWidgetSite("Wikipedia", "https://en.wikipedia.org", "W"),
            PinnedWidgetSite("Linear", "https://linear.app", "LI"),
        )

        // Narrower than 260dp displays 4 slots and hides slot 4
        val compactOpts = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 240)
        }
        val compactRv = FocalPinnedSitesWidget.buildRemoteViews(app, appWidgetId = 12, pins = pins, options = compactOpts)
        val compactRoot = compactRv.apply(app, FrameLayout(app))
        assertEquals(View.VISIBLE, compactRoot.findViewById<View>(R.id.focal_widget_pin_slot_3).visibility)
        assertEquals(View.GONE, compactRoot.findViewById<View>(R.id.focal_widget_pin_slot_4).visibility)

        // >= 260dp displays all 5 slots with non-colliding PendingIntents
        val wideOpts = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 310)
        }
        val wideRv = FocalPinnedSitesWidget.buildRemoteViews(app, appWidgetId = 12, pins = pins, options = wideOpts)
        val wideRoot = wideRv.apply(app, FrameLayout(app))

        val slotIds = intArrayOf(
            R.id.focal_widget_pin_slot_0,
            R.id.focal_widget_pin_slot_1,
            R.id.focal_widget_pin_slot_2,
            R.id.focal_widget_pin_slot_3,
            R.id.focal_widget_pin_slot_4,
        )
        val iconIds = intArrayOf(
            R.id.focal_widget_pin_icon_0,
            R.id.focal_widget_pin_icon_1,
            R.id.focal_widget_pin_icon_2,
            R.id.focal_widget_pin_icon_3,
            R.id.focal_widget_pin_icon_4,
        )
        val labelIds = intArrayOf(
            R.id.focal_widget_pin_label_0,
            R.id.focal_widget_pin_label_1,
            R.id.focal_widget_pin_label_2,
            R.id.focal_widget_pin_label_3,
            R.id.focal_widget_pin_label_4,
        )

        val seenRequestCodes = HashSet<Int>()
        seenRequestCodes.add(FocalPinnedSitesWidget.searchRequestCode(12))
        seenRequestCodes.add(FocalPinnedSitesWidget.privateRequestCode(12))

        for (i in 0 until 5) {
            assertTrue(seenRequestCodes.add(FocalPinnedSitesWidget.pinSlotRequestCode(12, i)))
            val slot = wideRoot.findViewById<View>(slotIds[i])
            assertEquals(View.VISIBLE, slot.visibility)
            assertEquals(pins[i].title, wideRoot.findViewById<TextView>(labelIds[i]).text.toString())
            assertNotNull("Expected rendered drawable for slot $i", wideRoot.findViewById<ImageView>(iconIds[i]).drawable)

            slot.performClick()
            val launched = shadowOf(app).nextStartedActivity
            assertNotNull("Expected slot $i click to launch BrowserActivity", launched)
            assertEquals(BrowserActivity::class.java.name, launched.component?.className)
            assertEquals(Intent.ACTION_VIEW, launched.action)
            assertEquals(Uri.parse(pins[i].url), launched.data)
        }
        assertEquals("7 unique requestCodes (5 slots + Search + Private)", 7, seenRequestCodes.size)

        // Top-row Search & Private actions also target BrowserActivity
        wideRoot.findViewById<View>(R.id.focal_widget_search_area).performClick()
        val searchIntent = shadowOf(app).nextStartedActivity
        assertEquals(BrowserActivity::class.java.name, searchIntent.component?.className)
        assertEquals(
            FocalQuickLaunchWidget.LAUNCH_MODE_SEARCH,
            searchIntent.getStringExtra(FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE),
        )

        wideRoot.findViewById<View>(R.id.focal_widget_private_button).performClick()
        val privateIntent = shadowOf(app).nextStartedActivity
        assertEquals(BrowserActivity::class.java.name, privateIntent.component?.className)
        assertEquals(
            FocalQuickLaunchWidget.LAUNCH_MODE_PRIVATE,
            privateIntent.getStringExtra(FocalQuickLaunchWidget.EXTRA_LAUNCH_MODE),
        )
    }

    @Test
    fun pinnedSitesWidget_tilesFillTheCardForThreePins_andHideLabelsWhenShort() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pins = listOf(
            PinnedWidgetSite("GitHub", "https://github.com", "GH"),
            PinnedWidgetSite("Wikipedia", "https://en.wikipedia.org", "W"),
            PinnedWidgetSite("Watch", "https://www.youtube.com", "YT"),
        )
        fun build(heightDp: Int): View {
            val opts = Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 405)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, heightDp)
            }
            val root = FocalPinnedSitesWidget.buildRemoteViews(app, 12, pins, opts).apply(app, FrameLayout(app))
            layoutAt(root, widthDp = 405, heightDp = heightDp)
            return root
        }

        val tall = build(224)
        val row = tall.findViewById<ViewGroup>(R.id.focal_widget_pins_row)
        val first = tall.findViewById<View>(R.id.focal_widget_pin_slot_0)
        val third = tall.findViewById<View>(R.id.focal_widget_pin_slot_2)
        assertEquals("Row ends at the card padding", tall.height - dp(12), row.bottom)
        assertEquals("Tiles fill the row height", row.height, first.height)
        assertEquals("First tile starts at the row edge", 0, first.left)
        assertEquals("Last tile ends at the row edge", row.width, third.right)
        assertEquals(View.VISIBLE, tall.findViewById<View>(R.id.focal_widget_pin_label_0).visibility)

        val short = build(130)
        assertEquals(View.GONE, short.findViewById<View>(R.id.focal_widget_pin_label_0).visibility)
        val icon = short.findViewById<View>(R.id.focal_widget_pin_icon_0)
        assertTrue("Icon must fit inside a short tile", icon.top >= 0 && icon.bottom <= (icon.parent as View).height)
    }

    private fun dp(value: Int): Int =
        (value * ApplicationProvider.getApplicationContext<Application>().resources.displayMetrics.density).toInt()

    private fun layoutAt(view: View, widthDp: Int, heightDp: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(dp(widthDp), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dp(heightDp), View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, dp(widthDp), dp(heightDp))
    }

    @Test
    fun viewModel_deleteSpaceAndClearBrowsingData_invokePinnedSitesRefreshCallback() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, FocalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.openHelper.writableDatabase
        val now = System.currentTimeMillis()
        runBlocking {
            db.spaceDao().upsertAll(
                listOf(
                    SpaceEntity("personal", "Personal", "#F4725E", 0, now),
                    SpaceEntity("work", "Work", "#94A3B8", 1, now),
                ),
            )
        }
        val refreshCount = AtomicInteger(0)
        val syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        val vm = BrowserSessionViewModel(
            browserEngine = FakeCustomTabEngine(),
            database = db,
            syncManager = syncManager,
            onPinnedSitesChanged = { refreshCount.incrementAndGet() },
        )
        try {
            vm.deleteSpace("work")
            val deleteDeadline = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < deleteDeadline && refreshCount.get() < 1) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(10L)
            }
            assertTrue("Expected deleteSpace to trigger onPinnedSitesChanged", refreshCount.get() >= 1)

            val beforeClear = refreshCount.get()
            vm.clearBrowsingData(app)
            val clearDeadline = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < clearDeadline && refreshCount.get() <= beforeClear) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(10L)
            }
            assertTrue("Expected clearBrowsingData to trigger onPinnedSitesChanged", refreshCount.get() > beforeClear)
        } finally {
            val vmJob = vm.viewModelScope.coroutineContext[Job]
            vm.viewModelScope.cancel()
            val deadlineNs = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < deadlineNs && vmJob?.isCompleted == false) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(10L)
            }
            ShadowLooper.idleMainLooper()
            Thread.sleep(60L)
            db.close()
        }
    }
}
