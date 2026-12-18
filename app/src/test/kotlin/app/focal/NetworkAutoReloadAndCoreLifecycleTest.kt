package app.focal

import android.graphics.Bitmap
import android.os.Bundle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.focal.database.FocalDatabase
import app.focal.database.TabMetadataEntity
import app.focal.engine.api.ActiveMediaSessionInfo
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.IndexedDomParagraph
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.PageLoadError
import app.focal.engine.api.PageLoadErrorKind
import app.focal.engine.api.ReadableDocument
import app.focal.feature.media.FocalMediaBridge
import app.focal.sync.InMemorySyncStateStore
import app.focal.sync.SyncRelaySessionManager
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NetworkAutoReloadAndCoreLifecycleTest {

    private lateinit var database: FocalDatabase
    private lateinit var engine: FakeBrowserEngine
    private lateinit var syncManager: SyncRelaySessionManager
    private lateinit var connectivity: FakeConnectivityObserver
    private var fakeClockMs: Long = 1_000_000L
    private val createdViewModels = mutableListOf<BrowserSessionViewModel>()

    @Before
    fun setUp() {
        FocalMediaBridge.clearAll()
        FocalMediaBridge.clearMediaHandlers()
        createdViewModels.clear()
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            FocalDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
        // Eagerly open SQLite & initialize Room's InvalidationTracker on the test thread so
        // tearDown()'s database.close() can never race with arch_disk_io's lazy onOpen() (AB-BA deadlock).
        database.openHelper.writableDatabase
        engine = FakeBrowserEngine()
        syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        connectivity = FakeConnectivityObserver()
        fakeClockMs = 1_000_000L
    }

    @After
    fun tearDown() {
        createdViewModels.forEach { it.viewModelScope.cancel() }
        createdViewModels.clear()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        Thread.sleep(50L)
        FocalMediaBridge.clearAll()
        FocalMediaBridge.clearMediaHandlers()
        database.close()
    }

    @Test
    fun offlineLoadFailure_autoReloadsWhenConnectivityReturns_andStopsObserverInBackground() = runBlocking {
        connectivity.emit(NetworkSnapshot(NetworkValidationState.OFFLINE, 0L))
        val vm = createVm()
        assertTrue("Foreground ViewModel should register connectivity observer", connectivity.observing)

        vm.openUrlInTab("https://example.com/news")
        val session = engine.sessions.single()
        delay(60L)

        // Emit offline failure
        session.emitLoadFailure(
            PageLoadError(
                url = "https://example.com/news",
                domain = "example.com",
                errorCode = -1,
                rawErrorName = "net::ERR_INTERNET_DISCONNECTED",
                kind = PageLoadErrorKind.OFFLINE,
                isRetryable = true,
                isAutoReloadEligible = true,
                navigationGeneration = 1L,
            ),
        )
        delay(80L)
        assertEquals(0, session.retryCalls.size)
        assertTrue(vm.activeAutoReloadUiState.value?.isWaitingForNetwork == true)

        // Backgrounding unregisters observer (battery contract)
        vm.onAppForegroundChanged(false)
        assertFalse(connectivity.observing)

        // Returning to foreground re-registers observer
        vm.onAppForegroundChanged(true)
        assertTrue(connectivity.observing)

        // Validated Wi-Fi comes online -> auto-reloads after 400ms debounce
        connectivity.emit(NetworkSnapshot(NetworkValidationState.VALIDATED_ONLINE, 42L))
        org.robolectric.shadows.ShadowLooper.idleMainLooper(600L, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals(listOf<Long?>(1L), session.retryCalls)
    }

    @Test
    fun renderProcessGone_recoversActiveTabOnce_andTripsCrashLoopBreakerOnRepeat() = runBlocking {
        val vm = createVm()
        vm.openUrlInTab("https://heavy-site.example.com")
        val tabId = vm.selectedTabId.value!!
        val firstSession = engine.sessions.last()
        delay(60L)

        // First renderer crash -> disposes dead WebView, creates fresh session, auto-reloads URL
        firstSession.emitRenderProcessGone(didCrash = true, lastUrl = "https://heavy-site.example.com")
        delay(100L)
        assertTrue(firstSession.disposed)
        val secondSession = vm.getSession(tabId) as FakeEngineSession
        assertTrue(secondSession !== firstSession)
        assertEquals("https://heavy-site.example.com", secondSession.lastLoadedUrl)

        // Second crash 5s later -> trips 60s crash-loop breaker (no infinite reload!)
        fakeClockMs += 5_000L
        secondSession.emitRenderProcessGone(didCrash = true, lastUrl = "https://heavy-site.example.com")
        delay(100L)
        assertTrue(secondSession.disposed)
        val thirdSession = vm.getSession(tabId) as FakeEngineSession
        assertNull("Crash-loop breaker must not auto-reload on repeat crash", thirdSession.lastLoadedUrl)
        assertEquals(PageLoadErrorKind.RENDERER_CRASHED, vm.activeAutoReloadUiState.value?.effectiveKind)
    }

    @Test
    fun dismissingSearchAfterTogglingPrivate_reconcilesApertureBackToRegularSession() {
        val vm = createVm()
        vm.openUrlInTab("https://example.com", privateMode = false)
        assertFalse(vm.isPrivateAperture.value)

        vm.openSearchSheet(forNewTab = true, privateMode = true)
        assertTrue(vm.isPrivateAperture.value)

        // Dismissing search without navigating must reconcile back to the active regular tab (P0-1)
        vm.setOverlaySheet(ActiveOverlaySheet.None)
        assertFalse(vm.isPrivateAperture.value)
    }

    @Test
    fun closingPrivateTab_neverRecordsUndoHistory_andBackgroundReLockExitsPrivateAperture() {
        val vm = createVm()
        vm.openUrlInTab("https://regular.example.com", privateMode = false)
        val regularTabId = vm.selectedTabId.value!!
        val regularMeta = TabMetadataEntity(
            id = regularTabId,
            spaceId = "personal",
            url = "https://regular.example.com",
            domain = "regular.example.com",
            title = "Regular",
            lastActiveEpochMs = 1_000L,
            createdAtEpochMs = 1_000L,
        )

        vm.openUrlInTab("https://secret.example.com", privateMode = true, forceNewTab = true)
        val privateTabId = vm.selectedTabId.value!!
        assertTrue(vm.isPrivateAperture.value)

        // Re-lock on background when biometric lock is enabled (Security P1-2)
        vm.reLockPrivateApertureOnBackground(
            biometricLockEnabled = true,
            fallbackRegularTabs = listOf(regularMeta),
        )
        assertFalse(vm.isPrivateAperture.value)
        assertEquals(regularTabId, vm.selectedTabId.value)
        assertEquals(1, vm.privateTabs.value.size)

        // Closing private tab must NOT populate _lastClosedTab (Logic P1-3)
        vm.closeTab(privateTabId, listOf(regularMeta))
        assertNull(vm.lastClosedTab.value)
        assertEquals(1, engine.clearEphemeralCalls)
    }

    @Test
    fun undoCloseRegularTab_isNotKilledByArchivedTabObserver() = runBlocking {
        val vm = createVm()
        vm.openUrlInTab("https://alpha.example.com", privateMode = false)
        val tabId = vm.selectedTabId.value!!
        delay(120L)
        val activeTabs = database.tabMetadataDao().observeAllActiveTabs().first()
        assertEquals(1, activeTabs.size)

        vm.closeTab(tabId, activeTabs)
        assertNotNull(vm.lastClosedTab.value)

        vm.undoCloseTab()
        delay(200L)

        val restoredTabId = vm.selectedTabId.value!!
        assertTrue("Undo must mint a fresh tab ID", restoredTabId != tabId)
        assertTrue("Original closed tab ID must stay tombstoned", tabId in vm.closedTabIds.value)
        assertFalse("Restored tab ID must not be tombstoned", restoredTabId in vm.closedTabIds.value)
        val restored = vm.getSession(restoredTabId) as? FakeEngineSession
        assertNotNull("Undone tab must remain alive and not killed by archive observer", restored)
        assertFalse(restored!!.disposed)
    }

    @Test
    fun closingActiveTab_wakesHibernatedFallbackSessionInsteadOfLeavingNull() {
        val vm = createVm()
        val tabs = mutableListOf<TabMetadataEntity>()
        val totalToOpen = BrowserSessionViewModel.DEFAULT_MAX_LIVE_WEBVIEW_SESSIONS + 1
        for (i in 1..totalToOpen) {
            vm.openUrlInTab("https://tab$i.example.com", privateMode = false, forceNewTab = true)
            val id = vm.selectedTabId.value!!
            tabs.add(
                TabMetadataEntity(
                    id = id,
                    spaceId = "personal",
                    url = "https://tab$i.example.com",
                    domain = "tab$i.example.com",
                    title = "Tab $i",
                    lastActiveEpochMs = 1_000L + i,
                    createdAtEpochMs = 1_000L + i,
                ),
            )
        }
        // Tab 1 was hibernated once live sessions exceeded DEFAULT_MAX_LIVE_WEBVIEW_SESSIONS
        assertNull(vm.getSession(tabs.first().id))

        // Close Tab 5 while Tab 1 is first candidate in list -> Tab 1 must be woken immediately (P0-4)
        val closingId = tabs.last().id
        val orderedWithHibernatedFirst = listOf(tabs.first(), tabs.last())
        vm.closeTab(closingId, orderedWithHibernatedFirst)

        assertEquals(tabs.first().id, vm.selectedTabId.value)
        assertNotNull("Hibernated fallback tab must be woken on closeTab", vm.getSession(tabs.first().id))
    }

    @Test
    fun resumingPausedBackgroundMedia_wakesTimersAndSessionBeforeCallingPlay() = runBlocking {
        val vm = createVm()
        vm.openUrlInTab("https://podcast.example.com", privateMode = false)
        val tabId = vm.selectedTabId.value!!
        val session = vm.getSession(tabId) as FakeEngineSession

        session.emitMedia(
            ActiveMediaSessionInfo(title = "Episode 1", domain = "podcast.example.com", isPlaying = false),
        )
        delay(60L)
        vm.onAppForegroundChanged(false)
        assertTrue(engine.timersPausedState)
        assertFalse(session.foregroundState)

        // Lockscreen Play command must wake timers & session BEFORE calling setMediaPlaying(true) (P1-6)
        FocalMediaBridge.onTogglePlayPauseForTab?.invoke(tabId, true)
        assertFalse(engine.timersPausedState)
        assertTrue(session.foregroundState)
        assertEquals(listOf(true), session.mediaPlayCommands)
    }

    @Test
    fun closeTab_inTabSwitcher_neverResurrectsGhostTabOrClobbersHibernatedTitle() = runBlocking {
        val vm = createVm()
        val now = System.currentTimeMillis()
        val analogId = "tab-analog"
        val googleId = "tab-google"
        val diaId = "tab-dia"

        val analogMeta = TabMetadataEntity(
            id = analogId,
            spaceId = "personal",
            url = "https://ugmonk.com/products/analog",
            domain = "ugmonk.com",
            title = "Analog Daily Focus Kit + 3 Refills (Walnut) - Ugmonk",
            lastActiveEpochMs = now - 30_000L,
            createdAtEpochMs = now - 60_000L,
            blockedTrackersCount = 4,
        )
        val googleMeta = TabMetadataEntity(
            id = googleId,
            spaceId = "personal",
            url = "https://www.google.com",
            domain = "google.com",
            title = "Google",
            lastActiveEpochMs = now - 20_000L,
            createdAtEpochMs = now - 50_000L,
        )
        val diaMeta = TabMetadataEntity(
            id = diaId,
            spaceId = "personal",
            url = "https://diabrowser.com/parallax",
            domain = "diabrowser.com",
            title = "Impossible Translations — Parallax, a Field Guide | Dia",
            lastActiveEpochMs = now - 10_000L,
            createdAtEpochMs = now - 40_000L,
            blockedTrackersCount = 1,
        )
        database.tabMetadataDao().upsertAll(listOf(analogMeta, googleMeta, diaMeta))

        // Select Google so Google is live & selected while Analog and Dia are cold/hibernated
        val initialOrdered = listOf(diaMeta, googleMeta, analogMeta)
        vm.selectTab(googleId, initialOrdered)
        assertEquals(googleId, vm.selectedTabId.value)
        assertNotNull(vm.getSession(googleId))
        assertNull(vm.getSession(analogId))

        // Enter TabSwitcher and close Dia first
        vm.openTabSwitcher()
        vm.closeTab(diaId, initialOrdered)
        assertTrue(diaId in vm.closedTabIds.value)
        delay(80L)

        // Now close Google while passing a STALE activeSpaceTabs snapshot that still includes Dia at index 0
        // (reproduces the focal-bug1.mp4 race where closing Google picked ghost Dia and resurrected it 750ms later)
        vm.closeTab(googleId, initialOrdered)
        assertTrue(diaId in vm.closedTabIds.value)
        assertTrue(googleId in vm.closedTabIds.value)
        assertEquals("Must skip closed ghost Dia and select Analog", analogId, vm.selectedTabId.value)
        assertNull("Ghost Dia must NEVER be woken or resurrected", vm.getSession(diaId))
        assertNull(
            "Hibernated replacement Analog must NOT eagerly wake/reload while TabSwitcher is still open",
            vm.getSession(analogId),
        )

        // Wait past the 500ms observeRegisteredSession debounce window -> neither Dia nor Google may resurrect
        delay(650L)
        val dbTabsAfterClose = database.tabMetadataDao().getAllActiveTabsOnce()
        assertEquals(listOf(analogId), dbTabsAfterClose.map { it.id })
        assertEquals(analogMeta.title, dbTabsAfterClose.single().title)
        assertEquals(4, dbTabsAfterClose.single().blockedTrackersCount)

        // Dismiss TabSwitcher -> Analog wakes lazily now and must preserve its saved title & tracker count
        // while initial loadUrl emits a blank title for the same document
        vm.dismissTabSwitcher(listOf(analogMeta))
        val wokenAnalog = vm.getSession(analogId) as? FakeEngineSession
        assertNotNull("dismissTabSwitcher must wake hibernated selected tab", wokenAnalog)
        delay(650L)
        val dbAfterWake = database.tabMetadataDao().getAllActiveTabsOnce().single { it.id == analogId }
        assertEquals(
            "Initial blank-title reload must NOT overwrite saved title with raw domain ugmonk.com",
            analogMeta.title,
            dbAfterWake.title,
        )
        assertEquals(4, dbAfterWake.blockedTrackersCount)

        // Navigating to a different document clears preserved metadata and persists the new page's title
        wokenAnalog!!.emitTitleAndUrl(url = "https://ugmonk.com/cart", domain = "ugmonk.com", title = "Your Cart - Ugmonk")
        delay(650L)
        val dbAfterNav = database.tabMetadataDao().getAllActiveTabsOnce().single { it.id == analogId }
        assertEquals("Your Cart - Ugmonk", dbAfterNav.title)
        assertEquals("https://ugmonk.com/cart", dbAfterNav.url)

        // Undo mints a fresh UUID for Google (keeping original googleId permanently tombstoned) and restores it cleanly
        vm.undoCloseTab()
        val restoredGoogleId = vm.selectedTabId.value!!
        assertTrue(restoredGoogleId != googleId)
        assertTrue(googleId in vm.closedTabIds.value)
        assertFalse(restoredGoogleId in vm.closedTabIds.value)
        delay(120L)
        val dbAfterUndo = database.tabMetadataDao().getAllActiveTabsOnce()
        assertTrue(dbAfterUndo.any { it.id == restoredGoogleId && it.url == "https://www.google.com" })
    }

    @Test
    fun tabThumbnailDiskCache_rejectsBlankDarkCanvas_whilePreservingPaintedPreview() {
        val appContext = ApplicationProvider.getApplicationContext<android.content.Context>()
        val cacheDir = java.io.File(appContext.cacheDir, "test_blank_thumbs_${System.nanoTime()}")
        val cache = app.focal.design.TabThumbnailDiskCache(cacheDir)
        try {
            val blankDark = android.graphics.Bitmap.createBitmap(180, 360, android.graphics.Bitmap.Config.RGB_565).apply {
                eraseColor(android.graphics.Color.rgb(38, 40, 44))
            }
            cache.save("tab-blank", blankDark, isPrivate = false)
            val blankFile = java.io.File(cacheDir, "tab-blank.webp")
            assertTrue(blankFile.exists())
            assertNull("Uniform blank dark-grey thumbnail must be rejected on load", cache.load("tab-blank"))
            assertFalse("Rejected blank thumbnail should be deleted from disk", blankFile.exists())

            val painted = android.graphics.Bitmap.createBitmap(180, 360, android.graphics.Bitmap.Config.RGB_565).apply {
                val canvas = android.graphics.Canvas(this)
                canvas.drawColor(android.graphics.Color.rgb(24, 26, 30))
                val paint = android.graphics.Paint().apply { color = android.graphics.Color.WHITE }
                canvas.drawRect(30f, 80f, 150f, 140f, paint)
            }
            cache.save("tab-painted", painted, isPrivate = false)
            val loaded = cache.load("tab-painted")
            assertNotNull("Real rendered thumbnail must load cleanly", loaded)
            loaded?.recycle()
            blankDark.recycle()
            painted.recycle()
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun externalLink_closeUndoRecloseLoop_neverResurrectsZombieTab() = runBlocking {
        val vm = createVm()
        // Pre-existing tab in Personal space
        vm.openUrlInTab("https://www.science.org/stop-it", privateMode = false, forceNewTab = true)
        val baseTabId = vm.selectedTabId.value!!
        delay(120L)

        // External link opens (like Discord -> Focal)
        vm.openUrlInTab(
            url = "https://www.espn.com/chess/story/game-4",
            privateMode = false,
            openInBackground = false,
            forceNewTab = true,
            skipOutgoingPreviewCapture = true,
        )
        var currentEspnId = vm.selectedTabId.value!!
        delay(120L)
        assertEquals(2, database.tabMetadataDao().getAllActiveTabsOnce().size)

        vm.openTabSwitcher()
        val seenClosedIds = mutableSetOf<String>()

        // Repeat Close -> Undo -> Close 4 times: every close must permanently tombstone its ID
        // and drop active count from 2 -> 1 without resurrecting a dark placeholder zombie.
        repeat(4) { cycle ->
            val beforeCloseTabs = database.tabMetadataDao().getAllActiveTabsOnce()
                .filterNot { it.id in vm.closedTabIds.value }
            assertEquals("Cycle $cycle: expected 2 live tabs before close", 2, beforeCloseTabs.size)

            vm.closeTab(currentEspnId, beforeCloseTabs)
            seenClosedIds += currentEspnId
            assertTrue("Cycle $cycle: closed ID must enter closedTabIds", currentEspnId in vm.closedTabIds.value)
            assertNull("Cycle $cycle: closed session must be disposed", vm.getSession(currentEspnId))
            assertEquals("Cycle $cycle: selection must fall back to base tab", baseTabId, vm.selectedTabId.value)
            assertNotNull("Cycle $cycle: Undo snackbar must populate", vm.lastClosedTab.value)

            delay(120L)
            val afterCloseDb = database.tabMetadataDao().getAllActiveTabsOnce()
            assertEquals("Cycle $cycle: DB must contain only base tab after close", listOf(baseTabId), afterCloseDb.map { it.id })

            if (cycle < 3) {
                vm.undoCloseTab()
                val restoredId = vm.selectedTabId.value!!
                assertTrue("Cycle $cycle: restored tab must have brand-new ID", restoredId !in seenClosedIds)
                assertTrue("Cycle $cycle: all prior closed IDs must remain tombstoned", vm.closedTabIds.value.containsAll(seenClosedIds))
                currentEspnId = restoredId
                delay(120L)
            }
        }

        // Wait past the 500ms observeRegisteredSession debounce window -> zero resurrection
        delay(650L)
        val finalDb = database.tabMetadataDao().getAllActiveTabsOnce()
        assertEquals(listOf(baseTabId), finalDb.map { it.id })
        assertTrue(vm.closedTabIds.value.containsAll(seenClosedIds))
    }

    @Test
    fun staleUndoSnackbar_expiresAfterOnTrimMemory_onForegroundResume_andOnExternalLinkOpen() = runBlocking {
        val vm = createVm()
        vm.openUrlInTab("https://www.orientwatchusa.com/products/bambino", privateMode = false, forceNewTab = true)
        val tabId = vm.selectedTabId.value!!
        delay(80L)

        // 1. Close tab -> trim memory copies ClosedTabRecord without Bundle -> expiry still works on foreground resume
        vm.closeTab(tabId, database.tabMetadataDao().getAllActiveTabsOnce())
        val initialRecord = vm.lastClosedTab.value
        assertNotNull(initialRecord)
        assertNotNull(initialRecord!!.savedNavigationState)

        vm.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        val trimmedRecord = vm.lastClosedTab.value
        assertNotNull("Trim should keep metadata before expiry", trimmedRecord)
        assertNull("Trim should strip heavy navigation Bundle", trimmedRecord!!.savedNavigationState)
        assertEquals("Trim copy must preserve monotonic recordId", initialRecord.recordId, trimmedRecord.recordId)

        // Simulate app staying in background past 4.5s timeout and returning to foreground
        vm.onAppForegroundChanged(false)
        fakeClockMs += 5_000L
        vm.onAppForegroundChanged(true)
        assertNull("Expired Undo snackbar must clear immediately on foreground resume", vm.lastClosedTab.value)

        // 2. Opening a fresh external link immediately clears any active Undo snackbar
        vm.openUrlInTab("https://www.orientwatchusa.com/products/v7", privateMode = false, forceNewTab = true)
        val tab2Id = vm.selectedTabId.value!!
        vm.closeTab(tab2Id, emptyList())
        assertNotNull(vm.lastClosedTab.value)

        vm.openUrlInTab("https://www.espn.com/chess", privateMode = false, openInBackground = false, forceNewTab = true)
        assertNull("Opening a foreground external link must dismiss stale Undo snackbar", vm.lastClosedTab.value)
    }

    @Test
    fun capturePreviewForTab_requests720pxAndOnlyAllowsHardwarePixelCopyWhenNoOverlayIsOpen() {
        val vm = createVm()
        vm.openUrlInTab("https://example.com", privateMode = false)
        val tabId = vm.selectedTabId.value!!
        val session = vm.getSession(tabId) as FakeEngineSession

        // When overlaySheet == None, preferHardwarePixelCopy = true is forwarded at 720px
        vm.setOverlaySheet(ActiveOverlaySheet.None)
        vm.capturePreviewForTab(tabId, preferHardwarePixelCopy = true)
        assertEquals(listOf(720 to true), session.previewCaptureCalls)

        // When TabSwitcher is already open, Window PixelCopy is strictly blocked to prevent hall-of-mirrors
        vm.showTabSwitcherSheet()
        vm.capturePreviewForTab(tabId, preferHardwarePixelCopy = true)
        assertEquals(listOf(720 to true, 720 to false), session.previewCaptureCalls)
    }

    @Test
    fun externalUrl_rapidDuplicateBurst_reusesSingleTabWithoutReloading() = runBlocking {
        val vm = createVm()
        vm.openExternalUrl("https://time.is")
        val firstTabId = requireNotNull(vm.selectedTabId.value)
        val firstSession = vm.getSession(firstTabId) as FakeEngineSession
        assertEquals(listOf("https://time.is"), firstSession.loadedUrls)

        // Second & third duplicate intents within the 2s burst window (with trailing slash / www variation)
        fakeClockMs += 150L
        vm.openExternalUrl("https://time.is/")
        fakeClockMs += 400L
        vm.openExternalUrl("https://www.time.is/")

        assertEquals("Rapid duplicate intents must stay on the original tab", firstTabId, vm.selectedTabId.value)
        assertEquals("Rapid duplicate intents must not spawn extra WebView sessions", 1, engine.sessions.size)
        assertEquals(
            "Rapid duplicate intents must not abort or reload the in-flight load",
            listOf("https://time.is"),
            firstSession.loadedUrls,
        )

        delay(120L)
        val rows = database.tabMetadataDao().getAllActiveTabsOnce()
        assertEquals("Only one tab row should exist in Room", listOf(firstTabId), rows.map { it.id })
    }

    @Test
    fun externalUrl_rapidDuplicateBurst_httpToHttpsUpgradeReusesTabAndLoadsHttps() = runBlocking {
        val vm = createVm()
        vm.openExternalUrl("http://time.is/")
        val firstTabId = requireNotNull(vm.selectedTabId.value)
        val firstSession = vm.getSession(firstTabId) as FakeEngineSession

        fakeClockMs += 250L
        vm.openExternalUrl("https://time.is/")
        assertEquals("HTTP->HTTPS burst duplicate should reuse the same tab", firstTabId, vm.selectedTabId.value)
        assertEquals(listOf("http://time.is/", "https://time.is/"), firstSession.loadedUrls)
        delay(120L)
        assertEquals(listOf(firstTabId), database.tabMetadataDao().getAllActiveTabsOnce().map { it.id })
    }

    @Test
    fun externalUrl_reopeningSameUrlAfterBurst_opensSecondTab() = runBlocking {
        val vm = createVm()
        vm.openExternalUrl("https://time.is/")
        val firstTabId = requireNotNull(vm.selectedTabId.value)
        delay(120L)

        // After the 2s burst window, reopening the same URL opens a second tab
        fakeClockMs += BrowserSessionViewModel.EXTERNAL_INTENT_DEDUP_WINDOW_MS
        vm.openExternalUrl("https://time.is/")
        val secondTabId = requireNotNull(vm.selectedTabId.value)
        assertTrue("Re-opening same URL after burst window must open a second tab", secondTabId != firstTabId)
        delay(120L)
        assertEquals(setOf(firstTabId, secondTabId), database.tabMetadataDao().getAllActiveTabsOnce().map { it.id }.toSet())
    }

    @Test
    fun externalUrl_withinBurst_opensNewRegularTabWhenNavigatedPrivateOrOtherSpace() = runBlocking {
        val vm = createVm()
        // 1. Private tab on time.is must never be reused by external intents
        vm.openUrlInTab("https://time.is/", privateMode = true)
        val privateId = requireNotNull(vm.selectedTabId.value)

        vm.openExternalUrl("https://time.is/")
        val regularId = requireNotNull(vm.selectedTabId.value)
        assertTrue("External link must not reuse a Private tab", regularId != privateId)
        assertFalse("External link must switch out of Private Aperture", vm.isPrivateAperture.value)

        // 2. If user navigated the live tab away from time.is within the burst window, don't clobber it
        val regularSession = vm.getSession(regularId) as FakeEngineSession
        regularSession.emitTitleAndUrl("https://example.org/other", "example.org", "Other")
        fakeClockMs += 200L
        vm.openExternalUrl("https://time.is/")
        val newRegularId = requireNotNull(vm.selectedTabId.value)
        assertTrue("Must not reuse a live tab that navigated to another URL", newRegularId != regularId)
        assertEquals("https://example.org/other", regularSession.state.value.url)

        // 3. Matching tab in a different Space must stay untouched when another Space is active
        vm.selectSpace("work")
        fakeClockMs += 200L
        vm.openExternalUrl("https://time.is/")
        val workTimeId = requireNotNull(vm.selectedTabId.value)
        assertTrue(workTimeId != newRegularId)
        assertEquals("work", vm.activeSpaceId.value)
        delay(120L)
        val allIds = database.tabMetadataDao().getAllActiveTabsOnce().map { it.id }.toSet()
        assertTrue("Personal space time.is tab must remain intact", newRegularId in allIds)
        assertTrue("Work space time.is tab must be persisted separately", workTimeId in allIds)
    }

    @Test
    fun externalUrl_coldStartWithExistingSameUrlInRoom_keepsPriorTabAndOpensSecondTab() = runBlocking {
        database.tabMetadataDao().upsertTab(
            TabMetadataEntity(
                id = "persisted-timeis-1",
                spaceId = "personal",
                url = "https://time.is/",
                domain = "time.is",
                title = "Time.is 09:38am",
                lastActiveEpochMs = 1_000L,
                createdAtEpochMs = 1_000L,
            ),
        )

        val vm = createVm()
        vm.openExternalUrl("https://time.is")
        val newTabId = requireNotNull(vm.selectedTabId.value)
        assertTrue(newTabId != "persisted-timeis-1")
        delay(150L)

        val rows = database.tabMetadataDao().getAllActiveTabsOnce()
        assertEquals(
            "Cold-start external open must keep the prior time.is tab and open a second tab",
            setOf(newTabId, "persisted-timeis-1"),
            rows.map { it.id }.toSet(),
        )
        assertFalse("Prior tab must not be tombstoned", "persisted-timeis-1" in vm.closedTabIds.value)
    }

    @Test
    fun externalUrl_closingTabImmediately_allowsFreshTabWithinBurstWindow() = runBlocking {
        val vm = createVm()
        vm.openExternalUrl("https://time.is/")
        val firstTabId = requireNotNull(vm.selectedTabId.value)
        delay(100L)

        vm.closeTab(firstTabId, database.tabMetadataDao().getAllActiveTabsOnce())
        assertNotNull(vm.lastClosedTab.value)

        fakeClockMs += 200L
        vm.openExternalUrl("https://time.is/")
        val secondTabId = requireNotNull(vm.selectedTabId.value)
        assertTrue("Re-opening a just-closed URL must mint a fresh tab ID", secondTabId != firstTabId)
        assertNotNull(vm.getSession(secondTabId))
        assertNull("Opening external URL must dismiss Undo snackbar", vm.lastClosedTab.value)
    }

    private fun createVm(): BrowserSessionViewModel = BrowserSessionViewModel(
        browserEngine = engine,
        database = database,
        syncManager = syncManager,
        thumbnailDiskCache = null,
        monotonicClockMs = { fakeClockMs },
        connectivityObserver = connectivity,
    ).also { createdViewModels += it }

    private class FakeConnectivityObserver : ConnectivityObserver {
        private val _snapshot = MutableStateFlow(
            NetworkSnapshot(NetworkValidationState.VALIDATED_ONLINE, 1L),
        )
        override val snapshot: StateFlow<NetworkSnapshot> = _snapshot.asStateFlow()
        var observing: Boolean = false
            private set

        override fun startObserving() {
            observing = true
        }

        override fun stopObserving() {
            observing = false
        }

        fun emit(next: NetworkSnapshot) {
            _snapshot.value = next
        }
    }

    private class FakeBrowserEngine : BrowserEngine {
        val sessions = mutableListOf<FakeEngineSession>()
        var timersPausedState: Boolean = false
        var clearEphemeralCalls: Int = 0

        override fun warmup() = Unit
        override fun createSession(isPrivate: Boolean, spaceId: String?): EngineSession {
            return FakeEngineSession(
                sessionId = UUID.randomUUID().toString(),
                isPrivate = isPrivate,
                spaceId = spaceId,
            ).also { sessions += it }
        }

        override fun setGlobalTimersPaused(paused: Boolean) {
            timersPausedState = paused
        }

        override fun clearEphemeralData() {
            clearEphemeralCalls += 1
        }

        override fun shutdown() = Unit
    }

    private class FakeEngineSession(
        override val sessionId: String,
        override val isPrivate: Boolean,
        override val spaceId: String?,
    ) : EngineSession {
        private val _state = MutableStateFlow(
            EngineSessionState(sessionId = sessionId, isPrivate = isPrivate, spaceId = spaceId),
        )
        override val state: StateFlow<EngineSessionState> = _state.asStateFlow()

        private val _events = MutableSharedFlow<EngineSessionEvent>(extraBufferCapacity = 16)
        override val events: SharedFlow<EngineSessionEvent> = _events.asSharedFlow()

        var disposed: Boolean = false
        var foregroundState: Boolean = true
        var lastLoadedUrl: String? = null
        val loadedUrls = mutableListOf<String>()
        val retryCalls = mutableListOf<Long?>()
        val mediaPlayCommands = mutableListOf<Boolean>()
        val previewCaptureCalls = mutableListOf<Pair<Int, Boolean>>()

        override fun capturePreviewBitmap(
            maxWidthPx: Int,
            preferHardwarePixelCopy: Boolean,
            onResult: (android.graphics.Bitmap?) -> Unit,
        ) {
            previewCaptureCalls += maxWidthPx to preferHardwarePixelCopy
            onResult(null)
        }

        fun emitMedia(info: ActiveMediaSessionInfo?) {
            _state.value = _state.value.copy(activeMedia = info)
        }

        fun emitTitleAndUrl(url: String, domain: String, title: String) {
            _state.value = _state.value.copy(url = url, domain = domain, title = title)
        }

        fun emitLoadFailure(error: PageLoadError) {
            _state.value = _state.value.copy(isLoading = false, loadError = error, url = error.url, domain = error.domain)
            _events.tryEmit(EngineSessionEvent.MainFrameLoadFailed(error))
        }

        fun emitRenderProcessGone(didCrash: Boolean, lastUrl: String) {
            _events.tryEmit(EngineSessionEvent.RenderProcessGone(didCrash = didCrash, lastUrl = lastUrl))
        }

        override fun loadUrl(url: String, headers: Map<String, String>) {
            lastLoadedUrl = url
            loadedUrls += url
            _state.value = _state.value.copy(
                url = url,
                domain = url.substringAfter("://").substringBefore("/"),
                loadError = null,
            )
        }

        override fun reload() = Unit

        override fun retryFailedLoad(expectedGeneration: Long?): Boolean {
            retryCalls += expectedGeneration
            _state.value = _state.value.copy(loadError = null)
            return true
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
        override fun setMediaPlaying(playing: Boolean) {
            mediaPlayCommands += playing
        }

        override fun requestElementFullscreenOrPip() = Unit
        override fun findInPage(query: String) = Unit
        override fun clearFindInPage() = Unit
        override fun setForegroundActive(active: Boolean) {
            foregroundState = active
        }

        override fun saveNavigationState(): Bundle = Bundle().apply { putString("url", _state.value.url) }
        override fun restoreNavigationState(state: Bundle): Boolean {
            val saved = state.getString("url").orEmpty()
            if (saved.isBlank()) return false
            _state.value = _state.value.copy(url = saved)
            return true
        }

        override fun dispose() {
            disposed = true
        }
    }
}
