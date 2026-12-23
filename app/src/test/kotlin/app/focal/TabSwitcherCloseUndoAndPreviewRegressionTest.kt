package app.focal

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.adblock.AdblockFilterListManager
import app.focal.adblock.NativeAdblockController
import app.focal.ai.GroundedPageSummary
import app.focal.ai.IndexedParagraph
import app.focal.ai.LocalSummarizer
import app.focal.ai.LocalSummarizerBackend
import app.focal.ai.cloud.CloudAiConnectionManager
import app.focal.ai.cloud.CloudPageAssistant
import app.focal.ai.cloud.InMemoryCloudAiSettingsStore
import app.focal.database.FocalDatabase
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.design.AdaptiveGlassController
import app.focal.design.FocalTheme
import app.focal.design.TabThumbnailDiskCache
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.IndexedDomParagraph
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.ReadableDocument
import app.focal.feature.tabs.TabSwitcherSheet
import app.focal.sync.InMemorySyncStateStore
import app.focal.sync.SyncRelaySessionManager
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.UUID

/**
 * End-to-end Robolectric + Compose regression tests for the v0.2.4 Tab Switcher close/undo,
 * ghost-card snap-back, preview preservation, chromatic minimalist thumbnail, and instant
 * adaptive glass fixes.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class TabSwitcherCloseUndoAndPreviewRegressionTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var database: FocalDatabase
    private lateinit var engine: RegressionBrowserEngine
    private lateinit var syncManager: SyncRelaySessionManager
    private lateinit var vm: BrowserSessionViewModel

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            FocalDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
        // Open SQLite before the ViewModel exists so teardown never races Room's lazy open.
        database.openHelper.writableDatabase
        val now = System.currentTimeMillis()
        runBlocking {
            database.spaceDao().upsertAll(
                listOf(
                    SpaceEntity("personal", "Personal", "#F4725E", 0, now, autoTidyEnabled = false),
                    SpaceEntity("work", "Work", "#94A3B8", 1, now, autoTidyEnabled = true),
                    SpaceEntity("reading", "Reading", "#60A5FA", 2, now, autoTidyEnabled = true),
                ),
            )
            database.tabMetadataDao().upsertAll(
                listOf(
                    TabMetadataEntity("tab-s", "personal", "https://www.science.org/stop-it", "science.org", "Stop It. Just Stop It", now - 30_000L, now - 30_000L),
                    TabMetadataEntity("tab-diptyque", "personal", "https://us.diptyqueparis.com/orpheon", "us.diptyqueparis.com", "Orphéon Eau de Toilette | Diptyque Paris", now - 20_000L, now - 20_000L),
                    TabMetadataEntity("tab-222", "personal", "https://rsvp.222.place/", "rsvp.222.place", "222", now - 10_000L, now - 10_000L),
                ),
            )
        }
        engine = RegressionBrowserEngine()
        syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        vm = BrowserSessionViewModel(
            browserEngine = engine,
            database = database,
            syncManager = syncManager,
        )
        vm.selectTab(
            "tab-222",
            runBlocking { database.tabMetadataDao().getAllActiveTabsOnce() },
            captureOutgoingPreview = false,
        )
    }

    @After
    fun tearDown() {
        // Let in-flight tab writes finish before closing Room, or they leak into the next Compose test.
        val vmJob = vm.viewModelScope.coroutineContext[Job]
        vm.viewModelScope.cancel()
        val deadlineNs = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadlineNs && vmJob?.isCompleted == false) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10L)
        }
        ShadowLooper.idleMainLooper()
        Thread.sleep(60L)
        database.close()
    }

    @Test
    fun snoozeTab_closesTheTabStoresItAndWakesItOnlyWhenDue() {
        val dao = database.tabMetadataDao()
        val tabs = runBlocking { dao.getAllActiveTabsOnce() }
        val wakeAt = System.currentTimeMillis() + 3_600_000L

        assertTrue(vm.snoozeTab("tab-222", tabs, wakeAt))
        assertFalse("A closed tab cannot be snoozed twice", vm.snoozeTab("tab-222", tabs, wakeAt))
        awaitDb { dao.nextSnoozeWakeTime() == wakeAt && dao.getAllActiveTabsOnce().none { it.id == "tab-222" } }

        val snoozed = runBlocking { dao.observeSnoozedTabs().first().single() }
        assertEquals("https://rsvp.222.place/", snoozed.url)
        assertEquals("personal", snoozed.spaceId)
        runBlocking {
            assertEquals(2, dao.getAllActiveTabsOnce().size)
            assertTrue("Snoozed tabs are not tidied tabs", dao.observeArchivedTabs(0L).first().isEmpty())
            assertEquals(0, dao.deleteAllArchivedTabs())
            assertEquals(0, dao.purgeExpiredArchives(Long.MAX_VALUE))

            assertTrue(dao.wakeDueSnoozedTabs(wakeAt - 1L).isEmpty())
            assertEquals(snoozed.id, dao.wakeDueSnoozedTabs(wakeAt).single().id)
            assertTrue("A tab wakes once", dao.wakeDueSnoozedTabs(wakeAt).isEmpty())
            assertNull(dao.nextSnoozeWakeTime())
            assertTrue(dao.getAllActiveTabsOnce().any { it.id == snoozed.id && it.snoozedUntilEpochMs == null })
        }
    }

    @Test
    fun snoozeTab_refusesPrivateTabs() {
        vm.enterPrivateApertureAndSyncTab(emptyList())
        vm.openUrlInTab("https://example.com/", privateMode = true)
        val privateId = checkNotNull(vm.selectedTabId.value)
        assertFalse(vm.snoozeTab(privateId, emptyList(), System.currentTimeMillis() + 60_000L))
        assertNull(runBlocking { database.tabMetadataDao().nextSnoozeWakeTime() })
    }

    private fun awaitDb(condition: suspend () -> Boolean) {
        val deadlineNs = System.nanoTime() + 5_000_000_000L
        while (!runBlocking { condition() }) {
            assertTrue("Timed out waiting for the database", System.nanoTime() < deadlineNs)
            ShadowLooper.idleMainLooper()
            Thread.sleep(10L)
        }
    }

    /** Clearing the launch request used to cancel the tab lookup, so the notification opened Search. */
    @Test
    fun rootCoordinator_snoozeNotificationOpensItsTab() {
        var launchMode by mutableStateOf<String?>(FocalQuickLaunchWidget.LAUNCH_MODE_TAB_PREFIX + "tab-s")
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        val adblock = NativeAdblockController(autoLoadNativeLibrary = false)
        val filterMgr = AdblockFilterListManager(
            context = appContext,
            adblockController = adblock,
            datCacheFile = File(tempFolder.root, "filters.dat"),
        )
        val summarizer = object : LocalSummarizer {
            override fun detectActiveBackend() = LocalSummarizerBackend.LOCAL_SALIENT_EXTRACTOR
            override suspend fun summarizeAndGround(
                pageTitle: String,
                paragraphs: List<IndexedParagraph>,
                targetBullets: Int,
            ) = GroundedPageSummary(pageTitle, persistentListOf(), LocalSummarizerBackend.LOCAL_SALIENT_EXTRACTOR, 0L)
        }
        val cloudStore = InMemoryCloudAiSettingsStore()
        val cloudAssistant = CloudPageAssistant()
        val cloudConn = CloudAiConnectionManager()

        composeRule.setContent {
            FocalRootCoordinator(
                activity = composeRule.activity,
                sessionVm = vm,
                adblockControllerProvider = { adblock },
                adblockFilterListManagerProvider = { filterMgr },
                databaseProvider = { database },
                localSummarizerProvider = { summarizer },
                cloudAiStoreProvider = { cloudStore },
                cloudPageAssistantProvider = { cloudAssistant },
                cloudAiConnectionManagerProvider = { cloudConn },
                syncManagerProvider = { syncManager },
                getSyncManagerIfInitialized = { null },
                hasPersistedSyncPrefs = { false },
                onStartInteractiveServicesAfterFirstFrame = {},
                onComposeFirstFrameRendered = {},
                skipFirstFrameDeferral = true,
                isAppInForeground = true,
                isInPictureInPictureMode = false,
                externalIntentUri = null,
                onExternalUriConsumed = {},
                pendingLaunchMode = launchMode,
                onLaunchModeConsumed = { launchMode = null },
                instantPendingInput = null,
                onInstantPendingInputConsumed = {},
                allowSearchAutoFocus = false,
                onEnterSystemPip = {},
                onRegisterHardwareKeyboardHandler = {},
                onSyncKeyboardTextInputFocus = {},
                onSyncStopSecurityState = { _, _ -> },
            )
        }

        awaitDb { vm.selectedTabId.value == "tab-s" && launchMode == null }
        assertEquals(ActiveOverlaySheet.None, vm.overlaySheet.value)
    }

    @Test
    fun rootCoordinator_swipeUpClose_undoRestoresPreview_andRecloseNeverSnapBack() {
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        val adblock = NativeAdblockController(autoLoadNativeLibrary = false)
        val filterMgr = AdblockFilterListManager(
            context = appContext,
            adblockController = adblock,
            datCacheFile = File(tempFolder.root, "filters.dat"),
        )
        val summarizer = object : LocalSummarizer {
            override fun detectActiveBackend() = LocalSummarizerBackend.LOCAL_SALIENT_EXTRACTOR
            override suspend fun summarizeAndGround(
                pageTitle: String,
                paragraphs: List<IndexedParagraph>,
                targetBullets: Int,
            ) = GroundedPageSummary(pageTitle, persistentListOf(), LocalSummarizerBackend.LOCAL_SALIENT_EXTRACTOR, 0L)
        }
        val cloudStore = InMemoryCloudAiSettingsStore()
        val cloudAssistant = CloudPageAssistant()
        val cloudConn = CloudAiConnectionManager()

        composeRule.setContent {
            FocalRootCoordinator(
                activity = composeRule.activity,
                sessionVm = vm,
                adblockControllerProvider = { adblock },
                adblockFilterListManagerProvider = { filterMgr },
                databaseProvider = { database },
                localSummarizerProvider = { summarizer },
                cloudAiStoreProvider = { cloudStore },
                cloudPageAssistantProvider = { cloudAssistant },
                cloudAiConnectionManagerProvider = { cloudConn },
                syncManagerProvider = { syncManager },
                getSyncManagerIfInitialized = { null },
                hasPersistedSyncPrefs = { false },
                onStartInteractiveServicesAfterFirstFrame = {},
                onComposeFirstFrameRendered = {},
                skipFirstFrameDeferral = true,
                isAppInForeground = true,
                isInPictureInPictureMode = false,
                externalIntentUri = null,
                onExternalUriConsumed = {},
                pendingLaunchMode = null,
                onLaunchModeConsumed = {},
                instantPendingInput = null,
                onInstantPendingInputConsumed = {},
                allowSearchAutoFocus = false,
                onEnterSystemPip = {},
                onRegisterHardwareKeyboardHandler = {},
                onSyncKeyboardTextInputFocus = {},
                onSyncStopSecurityState = { _, _ -> },
            )
        }

        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.waitForIdle()

        // 1. Open Tab Switcher from bottom bar badge [3]
        composeRule.onNode(hasContentDescription("Open Tabs")).performClick()
        composeRule.mainClock.advanceTimeBy(500L)
        composeRule.waitForIdle()
        assertNotNull("Opening Tab Switcher should capture 222 preview", vm.getCachedPreviewBitmap("tab-222"))

        // 2. Swipe right to Diptyque and left back to 222 (exact user video gesture sequence)
        composeRule.onNodeWithTag("front_tab_card").performTouchInput {
            swipeRight(startX = width * 0.20f, endX = width * 0.85f, durationMillis = 120L)
        }
        composeRule.mainClock.advanceTimeBy(350L)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("front_tab_card").performTouchInput {
            swipeLeft(startX = width * 0.85f, endX = width * 0.20f, durationMillis = 120L)
        }
        composeRule.mainClock.advanceTimeBy(350L)
        composeRule.waitForIdle()

        // 3. Swipe up to close 222 -> Personal 3 drops to 2 and 222 NEVER snaps back even after 600ms
        composeRule.onNodeWithTag("front_tab_card").performTouchInput {
            swipeUp(startY = height * 0.78f, endY = height * 0.08f, durationMillis = 120L)
        }
        composeRule.mainClock.advanceTimeBy(600L)
        composeRule.waitForIdle()

        assertTrue("tab-222 must be closed in ViewModel", "tab-222" in vm.closedTabIds.value)
        assertEquals("tab-diptyque", vm.selectedTabId.value)
        assertTrue(
            "Personal badge must decrement from 3 to 2 immediately",
            composeRule.onAllNodesWithText("2").fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "222 card must stay removed past 600ms without ghost snap-back",
            composeRule.onAllNodesWithText("rsvp.222.place").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "Undo pill must be shown",
            composeRule.onAllNodesWithText("Undo").fetchSemanticsNodes().isNotEmpty(),
        )
        assertNotNull(
            "ClosedTabRecord must preserve non-private preview bitmap for instant Undo",
            vm.lastClosedTab.value?.savedPreviewBitmap,
        )

        // 4. Tap Undo -> restored tab immediately gets preserved preview bitmap (not blank fallback!)
        composeRule.onNodeWithText("Undo").performClick()
        composeRule.mainClock.advanceTimeBy(400L)
        composeRule.waitForIdle()

        val restoredId = vm.selectedTabId.value
        assertNotNull(restoredId)
        assertTrue("Restored tab must mint a fresh UUID", restoredId != "tab-222")
        assertNotNull(
            "Undo restore must immediately populate preview bitmap for restored tab",
            vm.getCachedPreviewBitmap(restoredId),
        )
        // The restored tab reaches the badge through Room, which writes on a real background thread.
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText("3").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(
            "Personal badge must increment back to 3 after Undo",
            composeRule.onAllNodesWithText("3").fetchSemanticsNodes().isNotEmpty(),
        )

        // 5. Swipe up on restored 222 card -> closes cleanly with zero zombie snap-back, then tapping front opens Diptyque
        composeRule.onNodeWithTag("front_tab_card").performTouchInput {
            swipeUp(startY = height * 0.78f, endY = height * 0.08f, durationMillis = 120L)
        }
        composeRule.mainClock.advanceTimeBy(600L)
        composeRule.waitForIdle()

        assertTrue("Restored tab must be closed", restoredId!! in vm.closedTabIds.value)
        assertTrue(
            "Restored 222 card must stay removed with zero ghost snap-back",
            composeRule.onAllNodesWithText("rsvp.222.place").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "Personal badge must be 2 after re-close",
            composeRule.onAllNodesWithText("2").fetchSemanticsNodes().isNotEmpty(),
        )

        // Tapping promoted front card opens Diptyque cleanly
        composeRule.onNodeWithTag("front_tab_card").performClick()
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.waitForIdle()
        assertEquals("tab-diptyque", vm.selectedTabId.value)
        assertEquals(ActiveOverlaySheet.None, vm.overlaySheet.value)
    }

    @Test
    fun tabSwitcherSheet_optimisticClose_removesCardAndUpdatesCountEvenIfUpstreamLags() {
        val now = 1_763_400_000_000L
        val spaces = persistentListOf(
            SpaceEntity("personal", "Personal", "#F4725E", 0, now, autoTidyEnabled = false),
            SpaceEntity("work", "Work", "#94A3B8", 1, now),
        )
        val staticTabs = persistentListOf(
            TabMetadataEntity("t-222", "personal", "https://rsvp.222.place/", "rsvp.222.place", "222", now, now - 10_000L),
            TabMetadataEntity("t-dip", "personal", "https://us.diptyqueparis.com/", "us.diptyqueparis.com", "Diptyque", now - 1_000L, now - 20_000L),
            TabMetadataEntity("t-sci", "personal", "https://www.science.org/", "science.org", "Science", now - 2_000L, now - 30_000L),
        )
        val closedIds = mutableListOf<String>()
        var tappedId: String? = null

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(FocalTheme.colors.canvasBackground),
                ) {
                    // Intentionally static upstream props to simulate stale/lagging upstream emission
                    TabSwitcherSheet(
                        activeTabs = staticTabs,
                        archivedTabs = persistentListOf(),
                        selectedTabId = "t-222",
                        spaces = spaces,
                        activeSpaceId = "personal",
                        tabCountBySpace = persistentMapOf("personal" to 3),
                        isPrivateAperture = false,
                        nowEpochMs = now,
                        onSelectTab = { tappedId = it },
                        onCloseTab = { closedIds += it },
                        onRestoreArchivedTab = {},
                        onNewSearch = {},
                        onDone = {},
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("front_tab_card").performTouchInput {
            swipeUp(startY = height * 0.78f, endY = height * 0.08f, durationMillis = 120L)
        }
        composeRule.mainClock.advanceTimeBy(600L)
        composeRule.waitForIdle()

        assertEquals(listOf("t-222"), closedIds)
        assertTrue(
            "Closed card must remain gone even if upstream activeTabs never updates (zero 180ms snap-back)",
            composeRule.onAllNodesWithText("rsvp.222.place").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "Space pill count must optimistically drop from 3 to 2 on frame 0",
            composeRule.onAllNodesWithText("2").fetchSemanticsNodes().isNotEmpty(),
        )

        // Tapping the newly promoted front card selects Diptyque (NOT the closed ghost 222)
        composeRule.onNodeWithTag("front_tab_card").performClick()
        composeRule.waitForIdle()
        assertEquals("t-dip", tappedId)
    }

    @Test
    fun viewModel_idempotentCloseTab_andClosedTabFallbackWakesHibernatedSurvivor() {
        val allTabs = runBlocking { database.tabMetadataDao().getAllActiveTabsOnce() }
        // tab-diptyque is NOT live in sessionMap (simulating hibernated / cold-restored tab)
        assertNull(vm.getSession("tab-diptyque"))

        vm.showTabSwitcherSheet()
        vm.closeTab("tab-222", allTabs)
        val firstRecordId = vm.lastClosedTab.value?.recordId
        assertNotNull(firstRecordId)
        assertEquals("tab-diptyque", vm.selectedTabId.value)

        // Duplicate closeTab on already-closed tab-222 must be a strict idempotent no-op
        vm.closeTab("tab-222", allTabs)
        assertEquals(firstRecordId, vm.lastClosedTab.value?.recordId)

        // If a stale tap somehow targets closed tab-222, activateTab delegates to dismissTabSwitcher
        // which wakes hibernated tab-diptyque cleanly instead of leaving a dead viewport
        vm.selectTab("tab-222", allTabs, captureOutgoingPreview = false)
        assertEquals(ActiveOverlaySheet.None, vm.overlaySheet.value)
        assertEquals("tab-diptyque", vm.selectedTabId.value)
        assertNotNull(
            "Hibernated surviving tab-diptyque must be woken when dismissing via closed-tab fallback",
            vm.getSession("tab-diptyque"),
        )
    }

    @Test
    fun chromaticMinimalistPreviews_arePreservedOnDisk_andDriveInstantGlassPolarity() {
        val cache = TabThumbnailDiskCache(File(tempFolder.root, "thumbs_v3"))

        // 1. Minimalist dark forest-green page (like rsvp.222.place #0B2418) MUST NOT be discarded as blank
        val darkGreenPage = Bitmap.createBitmap(360, 720, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF0B2418.toInt())
        }
        cache.save("tab-222-green", darkGreenPage, isPrivate = false)
        val loadedGreen = cache.load("tab-222-green")
        assertNotNull("Chromatic dark-green minimalist page thumbnail must be preserved on disk", loadedGreen)

        val sampledDark = AdaptiveGlassController.sampleFromPreviewBitmap(loadedGreen)
        assertNotNull(sampledDark)
        assertTrue("Dark-green page preview must yield dark glass polarity immediately", sampledDark!!.isDarkGlass)
        assertNotNull(sampledDark.sampledSurfaceArgb)

        // 2. Light white page preview (like Diptyque) yields light glass polarity immediately
        val lightPage = Bitmap.createBitmap(360, 720, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFFFAFAFA.toInt())
            val c = Canvas(this)
            val p = Paint().apply { color = 0xFF111111.toInt() }
            c.drawRect(80f, 120f, 280f, 180f, p)
        }
        cache.save("tab-diptyque-light", lightPage, isPrivate = false)
        val loadedLight = cache.load("tab-diptyque-light")
        assertNotNull("Rendered light page thumbnail must be preserved on disk", loadedLight)

        val sampledLight = AdaptiveGlassController.sampleFromPreviewBitmap(loadedLight)
        assertNotNull(sampledLight)
        assertFalse("Light page preview must yield light Alabaster glass polarity immediately", sampledLight!!.isDarkGlass)

        // 3. Flat unpainted achromatic canvases (pure white / pure black / neutral gray) are still rejected as blank
        val flatWhite = Bitmap.createBitmap(360, 720, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFFFFFFFF.toInt())
        }
        cache.save("tab-blank-white", flatWhite, isPrivate = false)
        assertNull("Flat unpainted white WebView canvas must still be rejected", cache.load("tab-blank-white"))

        val flatBlack = Bitmap.createBitmap(360, 720, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF000000.toInt())
        }
        cache.save("tab-blank-black", flatBlack, isPrivate = false)
        assertNull("Flat unpainted black WebView canvas must still be rejected", cache.load("tab-blank-black"))

        val flatGray = Bitmap.createBitmap(360, 720, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF1E1E1E.toInt())
        }
        cache.save("tab-blank-gray", flatGray, isPrivate = false)
        assertNull("Flat neutral gray blank canvas must still be rejected", cache.load("tab-blank-gray"))
    }

    private class RegressionBrowserEngine : BrowserEngine {
        override fun warmup() {}
        override fun createSession(isPrivate: Boolean, spaceId: String?): EngineSession =
            RegressionEngineSession(isPrivate, spaceId ?: "personal")
        override fun clearEphemeralData() {}
        override fun shutdown() {}
        override fun prefetchUrl(url: String) {}
        override fun setGlobalTimersPaused(paused: Boolean) {}
        override fun trimMemory(level: Int) {}
    }

    private class RegressionEngineSession(
        override val isPrivate: Boolean,
        override val spaceId: String,
    ) : EngineSession {
        override val sessionId: String = UUID.randomUUID().toString()
        private val _state = MutableStateFlow(EngineSessionState(sessionId = sessionId, spaceId = spaceId))
        override val state: StateFlow<EngineSessionState> = _state.asStateFlow()
        private val _events = MutableSharedFlow<EngineSessionEvent>(extraBufferCapacity = 8)
        override val events: SharedFlow<EngineSessionEvent> = _events.asSharedFlow()

        override fun loadUrl(url: String, headers: Map<String, String>) {
            _state.value = _state.value.copy(
                url = url,
                domain = url.substringAfter("://").substringBefore("/"),
                title = url,
            )
        }

        override fun capturePreviewBitmap(
            maxWidthPx: Int,
            preferHardwarePixelCopy: Boolean,
            onResult: (Bitmap?) -> Unit,
        ) {
            val bmp = Bitmap.createBitmap(180, 360, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(0xFF0B2418.toInt())
            onResult(bmp)
        }

        override fun reload() {}
        override fun stopLoading() {}
        override fun goBack(): Boolean = false
        override fun goForward(): Boolean = false
        override fun setSiteOverrides(overrides: OriginOverrides) {}
        override fun extractReadableArticle(onResult: (ReadableDocument) -> Unit) {}
        override fun indexDomParagraphs(onResult: (List<IndexedDomParagraph>) -> Unit) {}
        override fun scrollToGroundedParagraph(paraId: Int) {}
        override fun checkHasUnsentFormInput(onResult: (Boolean) -> Unit) = onResult(false)
        override fun setPlaybackRate(rate: Float) {}
        override fun setMediaPlaying(playing: Boolean) {}
        override fun requestElementFullscreenOrPip() {}
        override fun findInPage(query: String) {}
        override fun clearFindInPage() {}
        override fun dispose() {}
    }
}
