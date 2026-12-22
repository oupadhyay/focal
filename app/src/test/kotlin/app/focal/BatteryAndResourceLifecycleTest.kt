package app.focal

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.focal.database.FocalDatabase
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.engine.api.ActiveMediaSessionInfo
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.IndexedDomParagraph
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.ReadableDocument
import app.focal.feature.media.FocalMediaBridge
import app.focal.feature.tabs.AutoArchiveTabsWorker
import app.focal.sync.InMemorySyncStateStore
import app.focal.sync.SyncRelaySessionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BatteryAndResourceLifecycleTest {

    private lateinit var database: FocalDatabase
    private lateinit var engine: RecordingBrowserEngine
    private lateinit var syncManager: SyncRelaySessionManager
    private var fakeClockMs: Long = 100_000L
    private val createdViewModels = mutableListOf<BrowserSessionViewModel>()

    @Before
    fun setUp() {
        FocalMediaBridge.clearAll()
        createdViewModels.clear()
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            FocalDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
        database.openHelper.writableDatabase
        engine = RecordingBrowserEngine()
        syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        fakeClockMs = 100_000L
    }

    @After
    fun tearDown() {
        val jobs = createdViewModels.mapNotNull { vm ->
            vm.viewModelScope.cancel()
            vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job]
        }
        createdViewModels.clear()
        val deadlineNs = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadlineNs && jobs.any { !it.isCompleted }) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            Thread.sleep(10L)
        }
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        Thread.sleep(50L)
        FocalMediaBridge.clearAll()
        database.close()
    }

    @Test
    fun backgroundWithoutMedia_pausesGlobalTimersAndResumesOnForeground() {
        val vm = createViewModel()
        vm.openUrlInTab("https://example.com")
        val tabId = vm.selectedTabId.value!!
        val session = engine.sessions.single()

        assertFalse(engine.timersPausedState)
        assertTrue(session.foregroundState)

        vm.onAppForegroundChanged(inForeground = false)
        assertTrue("Backgrounding without media must pause global WebView timers", engine.timersPausedState)
        assertFalse("Active tab must pause when app is backgrounded", session.foregroundState)

        // Prefetch must be ignored while backgrounded
        vm.prefetchUrl("https://news.ycombinator.com")
        assertTrue(engine.prefetchedUrls.isEmpty())

        vm.onAppForegroundChanged(inForeground = true)
        assertFalse("Returning to foreground must resume global WebView timers", engine.timersPausedState)
        assertTrue("Active tab must resume on foreground return", session.foregroundState)

        vm.prefetchUrl("https://news.ycombinator.com")
        assertEquals(listOf("https://news.ycombinator.com"), engine.prefetchedUrls)
        assertNotNull(vm.getSession(tabId))
    }

    @Test
    fun backgroundWithPlayingMedia_keepsTimersRunningUntilMediaPauses() = runBlocking {
        val vm = createViewModel()
        vm.openUrlInTab("https://music.example.com")
        val session = engine.sessions.single()

        // Start audio playback in the tab
        session.emitMedia(
            ActiveMediaSessionInfo(
                title = "Focus Mix",
                domain = "music.example.com",
                isPlaying = true,
            ),
        )
        delay(60L)

        vm.onAppForegroundChanged(inForeground = false)
        assertFalse(
            "Backgrounding while media is actively playing must keep global timers running",
            engine.timersPausedState,
        )

        // User pauses media from lockscreen/Bluetooth while Focal remains backgrounded
        session.emitMedia(
            ActiveMediaSessionInfo(
                title = "Focus Mix",
                domain = "music.example.com",
                isPlaying = false,
            ),
        )
        delay(80L)

        assertTrue(
            "Pausing background media must immediately pause global WebView timers",
            engine.timersPausedState,
        )
    }

    @Test
    fun trimMemoryUiHidden_trimsEngineStandbyPoolAndSessions() {
        val vm = createViewModel()
        vm.openUrlInTab("https://developer.android.com")
        val session = engine.sessions.single()

        vm.onTrimMemory(BrowserSessionViewModel.TRIM_MEMORY_LEGACY_RUNNING_MODERATE)
        assertEquals(0, engine.trimMemoryCalls)
        assertEquals(1, session.trimMemoryCalls)

        vm.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(1, engine.trimMemoryCalls)
        assertEquals(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, engine.lastTrimMemoryLevel)
        assertEquals(2, session.trimMemoryCalls)
    }

    @Test
    fun switchingAcrossSixTabs_keepsLiveSessionsWithoutReloadingOrRestoring() {
        val vm = createViewModel()
        val tabIds = mutableListOf<String>()
        val metas = mutableListOf<TabMetadataEntity>()
        val initialSessions = mutableMapOf<String, RecordingEngineSession>()

        for (i in 1..6) {
            val url = "https://tab$i.example.com/article"
            vm.openUrlInTab(url, privateMode = false, forceNewTab = true)
            val id = vm.selectedTabId.value!!
            tabIds += id
            metas += TabMetadataEntity(
                id = id,
                spaceId = "personal",
                url = url,
                domain = "tab$i.example.com",
                title = "Tab $i",
                lastActiveEpochMs = 1_000L + i,
                createdAtEpochMs = 1_000L + i,
            )
            initialSessions[id] = vm.getSession(id) as RecordingEngineSession
        }
        org.robolectric.shadows.ShadowLooper.idleMainLooper()

        assertEquals(6, vm.liveSessions.value.size)
        for (id in tabIds) {
            assertNotNull("Tab $id must remain live before switching", vm.getSession(id))
            assertFalse("Tab $id must not be disposed", initialSessions[id]!!.disposed)
        }

        // Switch across all 6 tabs repeatedly — none may be evicted, re-created, restored, or reloaded
        val visitOrder = listOf(0, 1, 2, 3, 4, 5, 0, 2, 4, 1, 3, 5, 0)
        for (idx in visitOrder) {
            vm.selectTab(tabIds[idx], metas)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }

        assertEquals("No replacement sessions should be created while within cap", 6, engine.sessions.size)
        for (id in tabIds) {
            val session = initialSessions[id]!!
            assertTrue("Tab $id must keep its exact live session instance", vm.liveSessions.value[id] === session)
            assertFalse("Tab $id must remain undisposed", session.disposed)
            assertEquals("Tab $id must only load its URL once", 1, session.loadUrlCalls)
            assertEquals("Tab $id must never call reload()", 0, session.reloadCalls)
            assertEquals("Tab $id must never call restoreNavigationState()", 0, session.restoreNavStateCalls)
        }

        // Opening a 7th tab hibernates only the least-recently-used tab (index 2; last 6 visits were 2, 4, 1, 3, 5, 0)
        vm.openUrlInTab("https://tab7.example.com", privateMode = false, forceNewTab = true)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(6, vm.liveSessions.value.size)
        assertTrue("Least-recently-used tab (index 2) must be hibernated on 7th tab", vm.liveSessions.value[tabIds[2]] == null)
        assertEquals(1, initialSessions[tabIds[2]]!!.saveNavStateCalls)
        assertTrue(initialSessions[tabIds[2]]!!.disposed)
    }

    @Test
    fun trimMemoryUiHidden_preservesLiveTabs_andBackgroundTrimKeepsMultipleRecentTabs() {
        val vm = createViewModel()
        val tabIds = mutableListOf<String>()
        for (i in 1..6) {
            vm.openUrlInTab("https://site$i.example.com", privateMode = false, forceNewTab = true)
            tabIds += vm.selectedTabId.value!!
        }
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(6, vm.liveSessions.value.size)

        // Switching away to another app (UI_HIDDEN) trims caches/pool without evicting live tabs
        vm.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(1, engine.trimMemoryCalls)
        assertEquals(
            "TRIM_MEMORY_UI_HIDDEN must preserve all live tabs so app-switching never forces reloads",
            6,
            vm.liveSessions.value.size,
        )

        // Moderate background pressure trims down to half (3 of 6), keeping the 3 most recent tabs
        vm.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(
            "TRIM_MEMORY_BACKGROUND should retain 3 most recent tabs instead of dropping to 1",
            setOf(tabIds[3], tabIds[4], tabIds[5]),
            vm.liveSessions.value.keys,
        )

        // Complete memory pressure retains only the active tab
        vm.onTrimMemory(BrowserSessionViewModel.TRIM_MEMORY_LEGACY_COMPLETE)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(setOf(tabIds[5]), vm.liveSessions.value.keys)
    }

    @Test
    fun liveWebViewCap_scalesWithDeviceRam_andTrimPolicyOnlyEvictsUnderPressure() {
        val gib = 1024L * 1024L * 1024L
        assertEquals(3, BrowserSessionViewModel.resolveMaxLiveWebViewSessions(totalMemBytes = 2L * gib, isLowRamDevice = true))
        assertEquals(3, BrowserSessionViewModel.resolveMaxLiveWebViewSessions(totalMemBytes = 8L * gib, isLowRamDevice = true))
        assertEquals(
            BrowserSessionViewModel.DEFAULT_MAX_LIVE_WEBVIEW_SESSIONS,
            BrowserSessionViewModel.resolveMaxLiveWebViewSessions(totalMemBytes = 0L, isLowRamDevice = false),
        )
        assertEquals(4, BrowserSessionViewModel.resolveMaxLiveWebViewSessions(totalMemBytes = 3_800L * 1024L * 1024L, isLowRamDevice = false))
        assertEquals(6, BrowserSessionViewModel.resolveMaxLiveWebViewSessions(totalMemBytes = 5_500L * 1024L * 1024L, isLowRamDevice = false))
        assertEquals(8, BrowserSessionViewModel.resolveMaxLiveWebViewSessions(totalMemBytes = 7_400L * 1024L * 1024L, isLowRamDevice = false))
        assertEquals(12, BrowserSessionViewModel.resolveMaxLiveWebViewSessions(totalMemBytes = 11_200L * 1024L * 1024L, isLowRamDevice = false))

        // Trim targets for a 12-tab flagship device
        assertEquals(12, BrowserSessionViewModel.resolveTrimTargetLiveSessions(BrowserSessionViewModel.TRIM_MEMORY_LEGACY_RUNNING_MODERATE, 12))
        assertEquals(12, BrowserSessionViewModel.resolveTrimTargetLiveSessions(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, 12))
        assertEquals(4, BrowserSessionViewModel.resolveTrimTargetLiveSessions(BrowserSessionViewModel.TRIM_MEMORY_LEGACY_RUNNING_LOW, 12))
        assertEquals(2, BrowserSessionViewModel.resolveTrimTargetLiveSessions(BrowserSessionViewModel.TRIM_MEMORY_LEGACY_RUNNING_CRITICAL, 12))
        assertEquals(4, BrowserSessionViewModel.resolveTrimTargetLiveSessions(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, 12))
        assertEquals(2, BrowserSessionViewModel.resolveTrimTargetLiveSessions(BrowserSessionViewModel.TRIM_MEMORY_LEGACY_MODERATE, 12))
        assertEquals(1, BrowserSessionViewModel.resolveTrimTargetLiveSessions(BrowserSessionViewModel.TRIM_MEMORY_LEGACY_COMPLETE, 12))

        // Trim targets for a 4-tab device never exceed baseCap or drop below 1
        assertEquals(4, BrowserSessionViewModel.resolveTrimTargetLiveSessions(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, 4))
        assertEquals(2, BrowserSessionViewModel.resolveTrimTargetLiveSessions(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, 4))
        assertEquals(1, BrowserSessionViewModel.resolveTrimTargetLiveSessions(BrowserSessionViewModel.TRIM_MEMORY_LEGACY_COMPLETE, 4))
        assertEquals(1, BrowserSessionViewModel.resolveTrimTargetLiveSessions(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, 1))

        // Explicit cap override (e.g. 2) is respected without an overly coarse fast-path skip
        val tightVm = BrowserSessionViewModel(
            browserEngine = engine,
            database = database,
            syncManager = syncManager,
            thumbnailDiskCache = null,
            monotonicClockMs = { fakeClockMs },
            maxLiveWebViewSessions = 2,
        ).also { createdViewModels += it }
        tightVm.openUrlInTab("https://a.example.com", forceNewTab = true)
        tightVm.openUrlInTab("https://b.example.com", forceNewTab = true)
        tightVm.openUrlInTab("https://c.example.com", forceNewTab = true)
        assertEquals(2, tightVm.liveSessions.value.size)
    }

    @Test
    fun capturePreviewForTabIfStale_throttlesRapidPageLoadedSnapshots() {
        val vm = createViewModel()
        vm.openUrlInTab("https://kotlinlang.org")
        val tabId = vm.selectedTabId.value!!
        val session = engine.sessions.single()

        // First capture populates the preview immediately
        vm.capturePreviewForTabIfStale(tabId)
        assertEquals(1, session.previewCaptureCalls)

        // Rapid SPA PageLoaded 3s later must be skipped
        fakeClockMs += 3_000L
        vm.capturePreviewForTabIfStale(tabId)
        assertEquals(1, session.previewCaptureCalls)

        // Once 15s throttle elapses, capture runs again
        fakeClockMs += BrowserSessionViewModel.PAGE_LOADED_PREVIEW_THROTTLE_MS
        vm.capturePreviewForTabIfStale(tabId)
        assertEquals(2, session.previewCaptureCalls)
    }

    @Test
    fun autoArchiveTabsWorker_uses12HourIdleCadenceAndArchivesOnlyOldNonDraftTabs() = runBlocking(Dispatchers.IO) {
        assertEquals(12L, AutoArchiveTabsWorker.SWEEP_INTERVAL_HOURS)
        assertEquals(2L, AutoArchiveTabsWorker.SWEEP_FLEX_HOURS)

        val now = System.currentTimeMillis()
        database.spaceDao().upsertSpace(
            SpaceEntity(
                id = "personal",
                name = "Personal",
                ambientHex = "#1A1B1E",
                sortOrder = 0,
                updatedAtEpochMs = now,
            ),
        )
        database.tabMetadataDao().upsertTab(
            TabMetadataEntity(
                id = "tab-old",
                spaceId = "personal",
                url = "https://old.example.com",
                domain = "old.example.com",
                title = "Old Tab",
                lastActiveEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS - 60_000L,
                createdAtEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS - 60_000L,
                hasUnsentFormDraft = false,
            ),
        )
        database.tabMetadataDao().upsertTab(
            TabMetadataEntity(
                id = "tab-draft",
                spaceId = "personal",
                url = "https://form.example.com",
                domain = "form.example.com",
                title = "Draft Tab",
                lastActiveEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS - 60_000L,
                createdAtEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS - 60_000L,
                hasUnsentFormDraft = true,
            ),
        )

        AutoArchiveTabsWorker.runSweepNow(database)

        val activeIds = database.tabMetadataDao().observeAllActiveTabs().first().map { it.id }
        assertEquals(listOf("tab-draft"), activeIds)
    }

    @Test
    fun autoArchiveTabsWorker_skipsOptedOutCategoriesAndKeepsTidiedTabsFor30Days() = runBlocking(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        database.spaceDao().upsertAll(
            listOf(
                SpaceEntity(
                    id = "personal",
                    name = "Personal",
                    ambientHex = "#F4725E",
                    sortOrder = 0,
                    updatedAtEpochMs = now,
                    autoTidyEnabled = true,
                ),
                SpaceEntity(
                    id = "reading",
                    name = "Reading",
                    ambientHex = "#4ADE80",
                    sortOrder = 1,
                    updatedAtEpochMs = now,
                    autoTidyEnabled = false,
                ),
            ),
        )
        val fortyEightHoursAgo = now - (48L * 60L * 60L * 1000L)
        val twoDaysAgo = now - (2L * 24L * 60L * 60L * 1000L)
        val thirtyOneDaysAgo = now - (31L * 24L * 60L * 60L * 1000L)

        database.tabMetadataDao().upsertAll(
            listOf(
                TabMetadataEntity(
                    id = "tab-personal-idle",
                    spaceId = "personal",
                    url = "https://news.example.com",
                    domain = "news.example.com",
                    title = "Idle Personal Tab",
                    lastActiveEpochMs = fortyEightHoursAgo,
                    createdAtEpochMs = fortyEightHoursAgo,
                ),
                TabMetadataEntity(
                    id = "tab-reading-kept",
                    spaceId = "reading",
                    url = "https://longread.example.com",
                    domain = "longread.example.com",
                    title = "Long Read",
                    lastActiveEpochMs = fortyEightHoursAgo,
                    createdAtEpochMs = fortyEightHoursAgo,
                ),
                TabMetadataEntity(
                    id = "tab-tidied-2d",
                    spaceId = "personal",
                    url = "https://two-days.example.com",
                    domain = "two-days.example.com",
                    title = "Tidied 2 Days Ago",
                    lastActiveEpochMs = twoDaysAgo,
                    createdAtEpochMs = twoDaysAgo,
                    isArchived = true,
                    archivedAtEpochMs = twoDaysAgo,
                ),
                TabMetadataEntity(
                    id = "tab-tidied-31d",
                    spaceId = "personal",
                    url = "https://expired.example.com",
                    domain = "expired.example.com",
                    title = "Expired 31 Days Ago",
                    lastActiveEpochMs = thirtyOneDaysAgo,
                    createdAtEpochMs = thirtyOneDaysAgo,
                    isArchived = true,
                    archivedAtEpochMs = thirtyOneDaysAgo,
                ),
            ),
        )

        AutoArchiveTabsWorker.runSweepNow(database)

        // Reading tab stays open; Personal idle tab was moved to Tidied
        val activeIds = database.tabMetadataDao().observeAllActiveTabs().first().map { it.id }
        assertEquals(listOf("tab-reading-kept"), activeIds)

        // Tidied tabs older than 1 day (2 days old) stay recoverable; only > 30 days is purged
        val archivedIds = database.tabMetadataDao()
            .observeArchivedTabs(now - TabMetadataEntity.ARCHIVE_RETENTION_MS)
            .first()
            .map { it.id }
            .toSet()
        assertTrue("Newly tidied tab must appear in Tidied tray", "tab-personal-idle" in archivedIds)
        assertTrue("2-day-old tidied tab must remain recoverable for 30 days", "tab-tidied-2d" in archivedIds)
        assertFalse("31-day-old tidied tab must be purged past 30-day retention", "tab-tidied-31d" in archivedIds)
    }

    @Test
    fun setSpaceAutoTidyEnabled_reEnablingGrantsFresh24hGraceWindow() = runBlocking {
        val now = System.currentTimeMillis()
        val threeDaysAgo = now - (3L * 24L * 60L * 60L * 1000L)
        database.spaceDao().upsertSpace(
            SpaceEntity(
                id = "reading",
                name = "Reading",
                ambientHex = "#4ADE80",
                sortOrder = 0,
                updatedAtEpochMs = threeDaysAgo,
                autoTidyEnabled = false,
            ),
        )
        database.tabMetadataDao().upsertTab(
            TabMetadataEntity(
                id = "tab-old-reading",
                spaceId = "reading",
                url = "https://essay.example.com",
                domain = "essay.example.com",
                title = "Saved Essay",
                lastActiveEpochMs = threeDaysAgo,
                createdAtEpochMs = threeDaysAgo,
            ),
        )

        val vm = createViewModel()
        vm.setSpaceAutoTidyEnabled("reading", enabled = true)
        delay(120L)

        // Space flag persisted, and an immediate sweep must NOT archive the tab yet (fresh 24h window)
        val updatedSpace = database.spaceDao().getAllSpacesOnce().single { it.id == "reading" }
        assertTrue(updatedSpace.autoTidyEnabled)

        AutoArchiveTabsWorker.runSweepNow(database)
        val activeIds = database.tabMetadataDao().observeAllActiveTabs().first().map { it.id }
        assertEquals(listOf("tab-old-reading"), activeIds)
    }

    @Test
    fun clearArchivedTabs_deletesSingleAndAllArchivedWithoutTouchingActiveTabs() = runBlocking {
        val now = System.currentTimeMillis()
        database.tabMetadataDao().upsertAll(
            listOf(
                TabMetadataEntity(
                    id = "tab-active-keep",
                    spaceId = "personal",
                    url = "https://github.com/oupadhyay/focal",
                    domain = "github.com",
                    title = "Active Tab",
                    lastActiveEpochMs = now,
                    createdAtEpochMs = now,
                    isArchived = false,
                ),
                TabMetadataEntity(
                    id = "tab-tidied-1",
                    spaceId = "personal",
                    url = "https://github.com",
                    domain = "github.com",
                    title = "General",
                    lastActiveEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS * 2,
                    createdAtEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS * 2,
                    isArchived = true,
                    archivedAtEpochMs = now - 3_600_000L,
                ),
                TabMetadataEntity(
                    id = "tab-tidied-2",
                    spaceId = "personal",
                    url = "https://en.wikipedia.org",
                    domain = "en.wikipedia.org",
                    title = "Wikipedia, the free encyclopedia",
                    lastActiveEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS * 2,
                    createdAtEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS * 2,
                    isArchived = true,
                    archivedAtEpochMs = now - 7_200_000L,
                ),
                TabMetadataEntity(
                    id = "tab-tidied-3",
                    spaceId = "reading",
                    url = "https://lwn.net",
                    domain = "lwn.net",
                    title = "LWN",
                    lastActiveEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS * 2,
                    createdAtEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS * 2,
                    isArchived = true,
                    archivedAtEpochMs = now - 10_800_000L,
                ),
            ),
        )

        val vm = createViewModel()

        // Guardrail: deleteArchivedTab must ignore active tab IDs
        vm.deleteArchivedTab("tab-active-keep")
        delay(100L)
        assertEquals(
            listOf("tab-active-keep"),
            database.tabMetadataDao().observeAllActiveTabs().first().map { it.id },
        )

        // Single archived tab delete removes only that tab
        vm.deleteArchivedTab("tab-tidied-1")
        delay(100L)
        val afterSingle = database.tabMetadataDao()
            .observeArchivedTabs(now - TabMetadataEntity.ARCHIVE_RETENTION_MS)
            .first()
            .map { it.id }
            .toSet()
        assertEquals(setOf("tab-tidied-2", "tab-tidied-3"), afterSingle)

        // Clear all wipes all remaining tidied tabs immediately while preserving active tabs
        vm.clearAllArchivedTabs()
        delay(120L)
        val afterClearAll = database.tabMetadataDao()
            .observeArchivedTabs(now - TabMetadataEntity.ARCHIVE_RETENTION_MS)
            .first()
        assertTrue("Expected all tidied tabs cleared immediately", afterClearAll.isEmpty())
        assertEquals(
            listOf("tab-active-keep"),
            database.tabMetadataDao().observeAllActiveTabs().first().map { it.id },
        )
    }

    private fun createViewModel(): BrowserSessionViewModel = BrowserSessionViewModel(
        browserEngine = engine,
        database = database,
        syncManager = syncManager,
        thumbnailDiskCache = null,
        monotonicClockMs = { fakeClockMs },
    ).also { createdViewModels += it }

    private class RecordingBrowserEngine : BrowserEngine {
        val sessions = mutableListOf<RecordingEngineSession>()
        val prefetchedUrls = mutableListOf<String>()
        var timersPausedState: Boolean = false
            private set
        var trimMemoryCalls: Int = 0
        var lastTrimMemoryLevel: Int? = null
            private set

        override fun warmup() = Unit

        override fun createSession(isPrivate: Boolean, spaceId: String?): EngineSession {
            val session = RecordingEngineSession(
                sessionId = UUID.randomUUID().toString(),
                isPrivate = isPrivate,
                spaceId = spaceId,
            )
            sessions += session
            return session
        }

        override fun prefetchUrl(url: String) {
            prefetchedUrls += url
        }

        override fun setGlobalTimersPaused(paused: Boolean) {
            timersPausedState = paused
        }

        override fun trimMemory(level: Int) {
            trimMemoryCalls += 1
            lastTrimMemoryLevel = level
        }

        override fun clearEphemeralData() = Unit

        override fun shutdown() = Unit
    }

    private class RecordingEngineSession(
        override val sessionId: String,
        override val isPrivate: Boolean,
        override val spaceId: String?,
    ) : EngineSession {
        private val _state = MutableStateFlow(
            EngineSessionState(
                sessionId = sessionId,
                isPrivate = isPrivate,
                spaceId = spaceId,
            ),
        )
        override val state: StateFlow<EngineSessionState> = _state.asStateFlow()

        private val _events = MutableSharedFlow<EngineSessionEvent>(extraBufferCapacity = 16)
        override val events: SharedFlow<EngineSessionEvent> = _events.asSharedFlow()

        var foregroundState: Boolean = true
            private set
        var trimMemoryCalls: Int = 0
        var previewCaptureCalls: Int = 0
        var loadUrlCalls: Int = 0
        var reloadCalls: Int = 0
        var saveNavStateCalls: Int = 0
        var restoreNavStateCalls: Int = 0
        var disposed: Boolean = false

        fun emitMedia(info: ActiveMediaSessionInfo?) {
            _state.value = _state.value.copy(activeMedia = info)
        }

        override fun loadUrl(url: String, headers: Map<String, String>) {
            loadUrlCalls += 1
            _state.value = _state.value.copy(url = url, domain = url.substringAfter("://").substringBefore("/"))
        }

        override fun reload() {
            reloadCalls += 1
        }
        override fun stopLoading() = Unit
        override fun goBack(): Boolean = false
        override fun goForward(): Boolean = false
        override fun setSiteOverrides(overrides: OriginOverrides) = Unit
        override fun extractReadableArticle(onResult: (ReadableDocument) -> Unit) = Unit
        override fun indexDomParagraphs(onResult: (List<IndexedDomParagraph>) -> Unit) = Unit
        override fun scrollToGroundedParagraph(paraId: Int) = Unit
        override fun checkHasUnsentFormInput(onResult: (Boolean) -> Unit) = onResult(false)
        override fun setPlaybackRate(rate: Float) = Unit
        override fun setMediaPlaying(playing: Boolean) = Unit
        override fun requestElementFullscreenOrPip() = Unit
        override fun findInPage(query: String) = Unit
        override fun clearFindInPage() = Unit

        override fun capturePreviewBitmap(maxWidthPx: Int, onResult: (Bitmap?) -> Unit) {
            previewCaptureCalls += 1
            onResult(Bitmap.createBitmap(8, 8, Bitmap.Config.RGB_565))
        }

        override fun setForegroundActive(active: Boolean) {
            foregroundState = active
        }

        override fun saveNavigationState(): android.os.Bundle {
            saveNavStateCalls += 1
            return android.os.Bundle().apply { putString("url", _state.value.url) }
        }

        override fun restoreNavigationState(stateBundle: android.os.Bundle): Boolean {
            restoreNavStateCalls += 1
            return true
        }

        override fun trimMemory() {
            trimMemoryCalls += 1
        }

        override fun dispose() {
            disposed = true
        }
    }
}
