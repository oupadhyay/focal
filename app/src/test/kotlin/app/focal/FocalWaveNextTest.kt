package app.focal

import android.app.DownloadManager
import android.graphics.Bitmap
import android.os.Bundle
import android.view.KeyEvent
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.focal.database.BookmarkEntity
import app.focal.database.DownloadRecordStatus
import app.focal.database.FocalDatabase
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.IndexedDomParagraph
import app.focal.engine.api.OriginOverrides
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * End-to-end JVM + Robolectric verification for Focal's Daily-Driver, Phase-2 Performance, and
 * Tech-Debt wave:
 * - Undo Close Tab back/forward Bundle preservation & privacy/memory-trim invariants
 * - Custom Spaces CRUD (create, rename/recolor, reorder, safe delete with tab/bookmark reassignment)
 * - Instant `LinkPeekSheet` -> Tab live `EngineSession` promotion without reloading
 * - Hardware keyboard shortcut resolution (`FocalKeyboardShortcuts`)
 * - Foldable Book/Tabletop & tablet adaptive layout math (`FocalWindowPosture`)
 * - Live `DownloadManager` status/error mapping (`DownloadProgressMonitor`)
 * - Page PDF/Screenshot export title sanitization (`BrowserPageExportManager`)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FocalWaveNextTest {

    private lateinit var database: FocalDatabase
    private lateinit var engine: WaveTestEngine
    private lateinit var syncManager: SyncRelaySessionManager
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
        engine = WaveTestEngine()
        syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
    }

    @After
    fun tearDown() {
        createdViewModels.forEach { vm ->
            vm.viewModelScope.cancel()
        }
        createdViewModels.clear()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        Thread.sleep(60L)
        FocalMediaBridge.clearAll()
        database.close()
    }

    @Test
    fun undoCloseTab_preservesBackForwardNavigationBundle_andFallsBackCleanly() = runBlocking {
        val vm = createViewModel()
        vm.openUrlInTab("https://developer.android.com/guide")
        val tabId = vm.selectedTabId.value!!
        val originalSession = engine.sessions.single()
        originalSession.savedBundleToReturn = Bundle().apply {
            putString("history_stack", "https://example.com -> https://developer.android.com/guide")
            putString("url", "https://developer.android.com/guide")
        }

        // Closing a regular tab saves its navigation Bundle into lastClosedTab
        vm.closeTab(tabId, activeSpaceTabs = emptyList())
        val closed = vm.lastClosedTab.value
        assertNotNull("Closing a regular tab must populate lastClosedTab", closed)
        assertEquals(tabId, closed!!.meta.id)
        assertFalse(closed.isPrivate)
        assertEquals(
            "https://example.com -> https://developer.android.com/guide",
            closed.savedNavigationState?.getString("history_stack"),
        )
        assertEquals(1, originalSession.saveNavStateCalls)

        // Undo restores the saved Bundle into a fresh tab ID without calling loadUrl() a second time
        engine.nextSessionRestoreResult = true
        vm.undoCloseTab()
        val restoredTabId = vm.selectedTabId.value!!
        assertTrue("Undo must mint a fresh UUID so closed tab IDs stay permanently tombstoned", restoredTabId != tabId)
        assertTrue("Closed tab ID must remain tombstoned after Undo", tabId in vm.closedTabIds.value)
        assertFalse("Fresh restored tab ID must not be in closedTabIds", restoredTabId in vm.closedTabIds.value)
        val restoredSession = vm.getSession(restoredTabId) as WaveTestSession
        assertNull(vm.lastClosedTab.value)
        assertEquals(1, restoredSession.restoreNavStateCalls)
        assertEquals(
            "https://example.com -> https://developer.android.com/guide",
            restoredSession.lastRestoredBundle?.getString("history_stack"),
        )
        assertTrue(
            "When restoreNavigationState succeeds, undoCloseTab must NOT reload from scratch",
            restoredSession.loadedUrls.isEmpty(),
        )

        // If restoreNavigationState returns false (e.g. corrupt/expired bundle), fall back to loadUrl()
        restoredSession.savedBundleToReturn = Bundle().apply { putString("history_stack", "stale") }
        vm.closeTab(restoredTabId, activeSpaceTabs = emptyList())
        assertTrue(restoredTabId in vm.closedTabIds.value)
        engine.nextSessionRestoreResult = false
        vm.undoCloseTab()
        val fallbackTabId = vm.selectedTabId.value!!
        assertTrue(fallbackTabId != restoredTabId)
        val fallbackSession = vm.getSession(fallbackTabId) as WaveTestSession
        assertEquals(1, fallbackSession.restoreNavStateCalls)
        assertEquals(listOf("https://developer.android.com/guide"), fallbackSession.loadedUrls)
        delay(80L)
    }

    @Test
    fun undoCloseTab_neverRetainsPrivateTabs_andReleasesBundleOnTrimMemoryAndClearData() {
        val vm = createViewModel()

        // 1. Private Aperture tab must NEVER leave an Undo record behind
        vm.openUrlInTab("https://private.example.com/secret", privateMode = true)
        val privateTabId = vm.selectedTabId.value!!
        vm.closeTab(privateTabId, activeSpaceTabs = emptyList())
        assertNull("Private tabs must never populate Undo Close Tab", vm.lastClosedTab.value)

        // 2. Under memory trim pressure, heavy WebView Bundle is reclaimed while keeping URL metadata
        vm.openUrlInTab("https://kotlinlang.org", privateMode = false)
        val regularTabId = vm.selectedTabId.value!!
        val session = vm.getSession(regularTabId) as WaveTestSession
        session.savedBundleToReturn = Bundle().apply { putString("k", "v") }
        vm.closeTab(regularTabId, activeSpaceTabs = emptyList())
        assertNotNull(vm.lastClosedTab.value?.savedNavigationState)

        vm.onTrimMemory(BrowserSessionViewModel.TRIM_MEMORY_LEGACY_RUNNING_LOW)
        assertNotNull("Metadata stays available for fallback URL restore", vm.lastClosedTab.value)
        assertNull(
            "Memory trim must release saved WebView Bundle RAM",
            vm.lastClosedTab.value?.savedNavigationState,
        )

        // 3. Clearing browsing data wipes Undo record completely
        vm.clearBrowsingData(ApplicationProvider.getApplicationContext())
        assertNull(vm.lastClosedTab.value)
    }

    @Test
    fun customSpacesCrud_createsUpdatesReordersDeletesAndEnforcesMinimumOneSpace() = runBlocking {
        val now = System.currentTimeMillis()
        database.spaceDao().upsertAll(
            listOf(
                SpaceEntity("personal", "Personal", "#F4725E", sortOrder = 0, updatedAtEpochMs = now),
                SpaceEntity("work", "Work", "#94A3B8", sortOrder = 1, updatedAtEpochMs = now),
            ),
        )
        val vm = createViewModel()

        // 1. Create custom Space
        vm.createSpace(name = "  Research  ", ambientHex = "#38bdf8", autoTidyEnabled = false)
        delay(120L)
        val afterCreate = database.spaceDao().getAllSpacesOnce()
        assertEquals(3, afterCreate.size)
        val created = afterCreate.last()
        assertEquals("Research", created.name)
        assertEquals("#38BDF8", created.ambientHex)
        assertFalse(created.autoTidyEnabled)
        assertEquals(2, created.sortOrder)

        // 2. Rename, recolor, and toggle Auto-Tidy
        vm.updateSpace(
            spaceId = created.id,
            name = "Deep Research",
            ambientHex = "#4ADE80",
            autoTidyEnabled = true,
        )
        delay(120L)
        val updated = database.spaceDao().getSpaceByIdOnce(created.id)!!
        assertEquals("Deep Research", updated.name)
        assertEquals("#4ADE80", updated.ambientHex)
        assertTrue(updated.autoTidyEnabled)

        // 3. Reorder Spaces
        vm.reorderSpaces(listOf(created.id, "work", "personal"))
        delay(120L)
        val reorderedIds = database.spaceDao().getAllSpacesOnce().map { it.id }
        assertEquals(listOf(created.id, "work", "personal"), reorderedIds)

        // 4. Delete active Space: bookmarks & tabs reassign atomically to fallback Space
        database.bookmarkDao().upsertBookmark(
            BookmarkEntity(
                id = "bm-research",
                spaceId = created.id,
                isFolder = false,
                isPinnedSquircle = false,
                title = "Paper",
                url = "https://arxiv.org",
                sortOrder = 0,
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            ),
        )
        database.tabMetadataDao().upsertTab(
            TabMetadataEntity(
                id = "tab-research",
                spaceId = created.id,
                url = "https://arxiv.org/abs/1234",
                domain = "arxiv.org",
                title = "Paper Tab",
                lastActiveEpochMs = now,
                createdAtEpochMs = now,
            ),
        )
        vm.selectSpace(created.id)
        assertEquals(created.id, vm.activeSpaceId.value)

        vm.deleteSpace(created.id)
        delay(150L)
        val remainingSpaces = database.spaceDao().getAllSpacesOnce()
        assertEquals(listOf("work", "personal"), remainingSpaces.map { it.id })
        assertEquals("work", vm.activeSpaceId.value)
        assertEquals(
            "work",
            database.bookmarkDao().getAllBookmarksOnce().single { it.id == "bm-research" }.spaceId,
        )
        assertEquals(
            "work",
            database.tabMetadataDao().observeAllActiveTabs().first().single { it.id == "tab-research" }.spaceId,
        )

        // 5. Minimum 1 Space invariant: cannot delete the final surviving Space
        vm.deleteSpace("work")
        delay(120L)
        assertEquals(listOf("personal"), database.spaceDao().getAllSpacesOnce().map { it.id })

        vm.deleteSpace("personal")
        delay(120L)
        assertEquals(
            "Last remaining Space must never be deleted",
            listOf("personal"),
            database.spaceDao().getAllSpacesOnce().map { it.id },
        )
    }

    @Test
    fun linkPeekPromotion_adoptsLiveSessionWithoutReloading_andPropagatesDeAmpAndPasskeys() = runBlocking {
        val vm = createViewModel()
        vm.setGlobalPrivacyControl(true)
        vm.setDeAmpEnabled(true)
        vm.setPasskeysEnabled(false)
        vm.setBlockCookieBanners(false)
        vm.setHttpsFirstEnabled(false)
        vm.setZoomOnEveryPage(true)

        // 1. Foreground promotion reuses exact same EngineSession with zero extra loadUrl() calls
        val peekSession = vm.createLinkPeekSession("https://news.ycombinator.com", isPrivate = false) as WaveTestSession
        assertEquals(listOf("https://news.ycombinator.com"), peekSession.loadedUrls)
        assertEquals(true, peekSession.gpcEnabled)
        assertEquals(true, peekSession.deAmpEnabled)
        assertEquals(false, peekSession.passkeysEnabled)
        assertEquals(false, peekSession.blockCookieBannersEnabled)
        assertEquals(false, peekSession.httpsFirstEnabled)
        assertEquals(true, peekSession.zoomOnEveryPage)

        val fgTabId = vm.promoteLinkPeekSession(
            session = peekSession,
            fallbackUrl = "https://news.ycombinator.com",
            openInBackground = false,
        )
        assertSame("Foreground promotion must reuse exact live session", peekSession, vm.getSession(fgTabId))
        assertEquals(fgTabId, vm.selectedTabId.value)
        assertTrue(peekSession.foregroundState)
        assertEquals(
            "Promoting live LinkPeek session must NEVER reload the URL",
            listOf("https://news.ycombinator.com"),
            peekSession.loadedUrls,
        )

        // 2. Background promotion adopts session paused without switching active tab
        val bgPeek = vm.createLinkPeekSession("https://lwn.net", isPrivate = false) as WaveTestSession
        val bgTabId = vm.promoteLinkPeekSession(
            session = bgPeek,
            fallbackUrl = "https://lwn.net",
            openInBackground = true,
        )
        assertSame(bgPeek, vm.getSession(bgTabId))
        assertEquals(fgTabId, vm.selectedTabId.value)
        assertFalse(bgPeek.foregroundState)
        assertEquals(listOf("https://lwn.net"), bgPeek.loadedUrls)

        // 3. Toggling De-AMP, Passkeys, Cookie Banner Blocking, and HTTPS-First updates all live sessions immediately
        vm.setDeAmpEnabled(false)
        vm.setPasskeysEnabled(true)
        vm.setBlockCookieBanners(true)
        vm.setHttpsFirstEnabled(true)
        vm.setZoomOnEveryPage(false)
        assertEquals(false, peekSession.deAmpEnabled)
        assertEquals(true, peekSession.passkeysEnabled)
        assertEquals(true, peekSession.blockCookieBannersEnabled)
        assertEquals(true, peekSession.httpsFirstEnabled)
        assertEquals(false, bgPeek.deAmpEnabled)
        assertEquals(true, bgPeek.passkeysEnabled)
        assertEquals(true, bgPeek.blockCookieBannersEnabled)
        assertEquals(true, bgPeek.httpsFirstEnabled)
        assertEquals(false, peekSession.zoomOnEveryPage)
        assertEquals(false, bgPeek.zoomOnEveryPage)

        // 4. Clearing browsing data wipes in-memory HTTPS-First HTTP-only host exceptions
        assertEquals(0, engine.clearHttpsFirstExceptionsCalls)
        vm.clearBrowsingData(ApplicationProvider.getApplicationContext())
        assertEquals(1, engine.clearHttpsFirstExceptionsCalls)
    }

    @Test
    fun keyboardShortcuts_resolvesAllNavigationAndChromeBindings_andPreservesTextEditing() {
        assertEquals(
            FocalKeyboardAction.FocusSearch,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_L, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.FocusSearch,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_D, isCtrlPressed = false, isAltPressed = true, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.NewTab,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_T, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.UndoCloseTab,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_T, isCtrlPressed = true, isAltPressed = false, isShiftPressed = true),
        )
        assertEquals(
            FocalKeyboardAction.NewPrivateTab,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_N, isCtrlPressed = true, isAltPressed = false, isShiftPressed = true),
        )
        assertEquals(
            FocalKeyboardAction.CloseCurrentTab,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_W, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.FindInPage,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_F, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.Reload,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_R, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.Reload,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_F5, isCtrlPressed = false, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.NextTab,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_TAB, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.PreviousTab,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_TAB, isCtrlPressed = true, isAltPressed = false, isShiftPressed = true),
        )
        assertEquals(
            FocalKeyboardAction.NavigateBack,
            FocalKeyboardShortcuts.resolve(
                KeyEvent.KEYCODE_DPAD_LEFT,
                isCtrlPressed = false,
                isAltPressed = true,
                isShiftPressed = false,
                hasTextInputFocus = false,
            ),
        )
        assertNull(
            "Alt+Left must yield to text cursor navigation when an input field is focused",
            FocalKeyboardShortcuts.resolve(
                KeyEvent.KEYCODE_DPAD_LEFT,
                isCtrlPressed = false,
                isAltPressed = true,
                isShiftPressed = false,
                hasTextInputFocus = true,
            ),
        )
        assertEquals(
            FocalKeyboardAction.NavigateForward,
            FocalKeyboardShortcuts.resolve(
                KeyEvent.KEYCODE_DPAD_RIGHT,
                isCtrlPressed = false,
                isAltPressed = true,
                isShiftPressed = false,
                hasTextInputFocus = false,
            ),
        )
        assertEquals(
            FocalKeyboardAction.SelectTabAtIndex(0),
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_1, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.SelectTabAtIndex(-1),
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_9, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.OpenBookmarks,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_B, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.OpenHistory,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_H, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.OpenDownloads,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_J, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.PrintOrSavePdf,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_P, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.OpenSettings,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_COMMA, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.ToggleSidebar,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_BACKSLASH, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
        )
        assertEquals(
            FocalKeyboardAction.DismissOrStop,
            FocalKeyboardShortcuts.resolve(KeyEvent.KEYCODE_ESCAPE, isCtrlPressed = false, isAltPressed = false, isShiftPressed = false),
        )
        // Meta/Cmd modifier works identically for Apple Bluetooth keyboards
        assertEquals(
            FocalKeyboardAction.FocusSearch,
            FocalKeyboardShortcuts.resolve(
                KeyEvent.KEYCODE_L,
                isCtrlPressed = false,
                isAltPressed = false,
                isShiftPressed = false,
                isMetaPressed = true,
            ),
        )

        // Standard text-editing shortcuts must pass through untouched
        for (editKey in listOf(
            KeyEvent.KEYCODE_A,
            KeyEvent.KEYCODE_C,
            KeyEvent.KEYCODE_V,
            KeyEvent.KEYCODE_X,
            KeyEvent.KEYCODE_Z,
        )) {
            assertNull(
                "Text editing shortcut must pass through",
                FocalKeyboardShortcuts.resolve(editKey, isCtrlPressed = true, isAltPressed = false, isShiftPressed = false),
            )
        }

        // KeyEvent repeat suppression: repeated Ctrl+W ignored, repeated Ctrl+Tab allowed
        val repeatClose = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W, 1, KeyEvent.META_CTRL_ON)
        assertNull(FocalKeyboardShortcuts.resolve(repeatClose))
        val repeatNextTab = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, 1, KeyEvent.META_CTRL_ON)
        assertEquals(FocalKeyboardAction.NextTab, FocalKeyboardShortcuts.resolve(repeatNextTab))
        val keyUpEvent = KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_L, 0, KeyEvent.META_CTRL_ON)
        assertNull(FocalKeyboardShortcuts.resolve(keyUpEvent))
    }

    @Test
    fun windowPosture_adaptsAcrossPhoneTabletFoldableBookAndTabletop() {
        val phone = FocalWindowPosture.compute(windowWidthDp = 412f, windowHeightDp = 915f)
        assertFalse(phone.showAdaptiveSidebar)
        assertFalse(phone.isBookPosture)
        assertFalse(phone.isTabletopPosture)
        assertEquals(0f, phone.hingeGapDp, 0.01f)

        val tablet = FocalWindowPosture.compute(windowWidthDp = 840f, windowHeightDp = 1180f)
        assertTrue(tablet.showAdaptiveSidebar)
        assertEquals(FocalWindowPosture.DEFAULT_SIDEBAR_WIDTH_DP, tablet.expandedSidebarWidthDp, 0.01f)
        assertFalse(tablet.isBookPosture)
        assertEquals(0f, tablet.hingeGapDp, 0.01f)

        val bookFold = FocalWindowPosture.compute(
            windowWidthDp = 840f,
            windowHeightDp = 920f,
            hasFoldingFeature = true,
            foldIsVertical = true,
            foldIsSeparating = true,
            foldIsHalfOpened = true,
            foldLeftDp = 300f,
            foldRightDp = 312f,
            foldTopDp = 0f,
        )
        assertTrue(bookFold.showAdaptiveSidebar)
        assertTrue(bookFold.isBookPosture)
        assertEquals(300f, bookFold.expandedSidebarWidthDp, 0.01f)
        assertEquals(12f, bookFold.hingeGapDp, 0.01f)

        val wideBookFold = FocalWindowPosture.compute(
            windowWidthDp = 1000f,
            windowHeightDp = 900f,
            hasFoldingFeature = true,
            foldIsVertical = true,
            foldIsSeparating = true,
            foldLeftDp = 480f,
            foldRightDp = 496f,
        )
        assertEquals(FocalWindowPosture.MAX_BOOK_SIDEBAR_WIDTH_DP, wideBookFold.expandedSidebarWidthDp, 0.01f)

        val tabletop = FocalWindowPosture.compute(
            windowWidthDp = 840f,
            windowHeightDp = 900f,
            hasFoldingFeature = true,
            foldIsVertical = false,
            foldIsSeparating = true,
            foldIsHalfOpened = true,
            foldTopDp = 440f,
        )
        assertTrue(tabletop.isTabletopPosture)
        assertFalse(tabletop.isBookPosture)
        assertEquals(440f, tabletop.tabletopFoldTopDp, 0.01f)
    }

    @Test
    fun downloadProgressMonitor_mapsSystemDownloadManagerStatesAndErrorsAccurately() {
        assertEquals(
            DownloadRecordStatus.PENDING to "",
            DownloadProgressMonitor.mapDownloadManagerStatus(DownloadManager.STATUS_PENDING),
        )
        assertEquals(
            DownloadRecordStatus.RUNNING to "",
            DownloadProgressMonitor.mapDownloadManagerStatus(DownloadManager.STATUS_RUNNING),
        )
        assertEquals(
            DownloadRecordStatus.PAUSED to "",
            DownloadProgressMonitor.mapDownloadManagerStatus(DownloadManager.STATUS_PAUSED),
        )
        assertEquals(
            DownloadRecordStatus.COMPLETED to "",
            DownloadProgressMonitor.mapDownloadManagerStatus(DownloadManager.STATUS_SUCCESSFUL),
        )
        assertEquals(
            DownloadRecordStatus.FAILED to "Not enough storage space",
            DownloadProgressMonitor.mapDownloadManagerStatus(
                DownloadManager.STATUS_FAILED,
                DownloadManager.ERROR_INSUFFICIENT_SPACE,
            ),
        )
        assertEquals(
            DownloadRecordStatus.FAILED to "Network transfer error",
            DownloadProgressMonitor.mapDownloadManagerStatus(
                DownloadManager.STATUS_FAILED,
                DownloadManager.ERROR_HTTP_DATA_ERROR,
            ),
        )
        assertEquals(
            DownloadRecordStatus.FAILED to "Server returned HTTP 404",
            DownloadProgressMonitor.mapDownloadManagerStatus(DownloadManager.STATUS_FAILED, 404),
        )
        assertEquals(
            "Cannot resume",
            DownloadProgressMonitor.formatFailureReason(DownloadManager.ERROR_CANNOT_RESUME),
        )
    }

    @Test
    fun pageExportSanitizer_cleansIllegalCharactersAndLimitsLength() {
        assertEquals(
            "Quarterly_Report_2026",
            BrowserPageExportManager.sanitizeExportTitle("  ..Quarterly:Report/2026?  "),
        )
        assertEquals(
            "Focal Page",
            BrowserPageExportManager.sanitizeExportTitle("   "),
        )
        val longTitle = "A".repeat(120)
        assertEquals(64, BrowserPageExportManager.sanitizeExportTitle(longTitle).length)
    }

    @Test
    fun sidebarSpaceSwitch_reconcilesViewportTabSoPrivateWebViewNeverLeaksIntoRegularChrome() {
        val vm = createViewModel()
        vm.openUrlInTab("https://private.example.com", privateMode = true)
        val privateTabId = vm.selectedTabId.value!!
        assertTrue(vm.isPrivateAperture.value)
        assertTrue(vm.getSession(privateTabId)?.isPrivate == true)

        // Switching to a regular Space via sidebar MUST NOT leave the Private WebView visible
        vm.selectSpaceAndSyncTab(spaceId = "personal", allRegularTabs = emptyList())
        assertFalse(vm.isPrivateAperture.value)
        assertNull("Private WebView must be deselected when switching to an empty regular Space", vm.selectedTabId.value)

        // Opening a regular tab and switching back to Private Aperture switches viewport to the Private tab
        vm.openUrlInTab("https://kotlinlang.org", privateMode = false)
        val regularTabId = vm.selectedTabId.value!!
        assertFalse(vm.isPrivateAperture.value)
        val regularMeta = TabMetadataEntity(
            id = regularTabId,
            spaceId = "personal",
            url = "https://kotlinlang.org",
            domain = "kotlinlang.org",
            title = "Kotlin",
            lastActiveEpochMs = System.currentTimeMillis(),
            createdAtEpochMs = System.currentTimeMillis(),
        )
        vm.enterPrivateApertureAndSyncTab(allRegularTabs = listOf(regularMeta))
        assertTrue(vm.isPrivateAperture.value)
        assertEquals(privateTabId, vm.selectedTabId.value)
    }

    @Test
    fun coldStartInitialSettings_honorsUserOptOutsBeforeFirstNavigation() {
        val optOutVm = BrowserSessionViewModel(
            browserEngine = engine,
            database = database,
            syncManager = syncManager,
            thumbnailDiskCache = null,
            initialSettings = app.focal.design.FocalBrowserSettings(
                globalPrivacyControlEnabled = false,
                deAmpEnabled = false,
                passkeysEnabled = false,
                blockCookieBanners = false,
                httpsFirstEnabled = false,
                zoomOnEveryPage = true,
            ),
        ).also { createdViewModels += it }

        optOutVm.openUrlInTab("https://example.com")
        val session = optOutVm.getSession(optOutVm.selectedTabId.value!!) as WaveTestSession
        assertFalse(session.gpcEnabled)
        assertFalse(session.deAmpEnabled)
        assertFalse(session.passkeysEnabled)
        assertFalse(session.blockCookieBannersEnabled)
        assertFalse(session.httpsFirstEnabled)
        assertTrue(session.zoomOnEveryPage)
    }

    private fun createViewModel(): BrowserSessionViewModel = BrowserSessionViewModel(
        browserEngine = engine,
        database = database,
        syncManager = syncManager,
        thumbnailDiskCache = null,
    ).also { createdViewModels += it }

    private class WaveTestEngine : BrowserEngine {
        val sessions = mutableListOf<WaveTestSession>()
        var nextSessionRestoreResult: Boolean = true
        var clearHttpsFirstExceptionsCalls: Int = 0

        override fun warmup() = Unit

        override fun createSession(isPrivate: Boolean, spaceId: String?): EngineSession {
            val session = WaveTestSession(
                sessionId = UUID.randomUUID().toString(),
                isPrivate = isPrivate,
                spaceId = spaceId,
                restoreResult = nextSessionRestoreResult,
            )
            sessions += session
            return session
        }

        override fun createLinkPeekSession(isPrivate: Boolean, spaceId: String?): EngineSession =
            createSession(isPrivate = isPrivate, spaceId = spaceId)

        override fun prefetchUrl(url: String) = Unit
        override fun clearHttpsFirstExceptions() {
            clearHttpsFirstExceptionsCalls += 1
        }
        override fun clearEphemeralData() = Unit
        override fun shutdown() = Unit
    }

    private class WaveTestSession(
        override val sessionId: String,
        override val isPrivate: Boolean,
        override val spaceId: String?,
        private val restoreResult: Boolean = true,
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

        val loadedUrls = mutableListOf<String>()
        var foregroundState: Boolean = true
            private set
        var gpcEnabled: Boolean = true
            private set
        var deAmpEnabled: Boolean = true
            private set
        var passkeysEnabled: Boolean = true
            private set
        var blockCookieBannersEnabled: Boolean = true
            private set
        var httpsFirstEnabled: Boolean = true
            private set
        var zoomOnEveryPage: Boolean = false
            private set
        var savedBundleToReturn: Bundle? = null
        var saveNavStateCalls: Int = 0
        var restoreNavStateCalls: Int = 0
        var lastRestoredBundle: Bundle? = null

        override fun loadUrl(url: String, headers: Map<String, String>) {
            loadedUrls += url
            _state.value = _state.value.copy(
                url = url,
                domain = url.substringAfter("://").substringBefore("/"),
                title = url.substringAfter("://").substringBefore("/"),
            )
        }

        override fun reload() = Unit
        override fun stopLoading() = Unit
        override fun goBack(): Boolean = false
        override fun goForward(): Boolean = false
        override fun setSiteOverrides(overrides: OriginOverrides) = Unit
        override fun setGlobalPrivacyControl(enabled: Boolean) {
            gpcEnabled = enabled
        }

        override fun setDeAmpEnabled(enabled: Boolean) {
            deAmpEnabled = enabled
        }

        override fun setPasskeysEnabled(enabled: Boolean) {
            passkeysEnabled = enabled
        }

        override fun setBlockCookieBanners(enabled: Boolean) {
            blockCookieBannersEnabled = enabled
        }

        override fun setHttpsFirstEnabled(enabled: Boolean) {
            httpsFirstEnabled = enabled
        }

        override fun setZoomOnEveryPage(enabled: Boolean) {
            zoomOnEveryPage = enabled
        }

        override fun saveNavigationState(): Bundle? {
            saveNavStateCalls += 1
            return savedBundleToReturn
        }

        override fun restoreNavigationState(stateBundle: Bundle): Boolean {
            restoreNavStateCalls += 1
            lastRestoredBundle = stateBundle
            if (restoreResult) {
                stateBundle.getString("url")?.let { restoredUrl ->
                    _state.value = _state.value.copy(
                        url = restoredUrl,
                        domain = restoredUrl.substringAfter("://").substringBefore("/"),
                    )
                }
            }
            return restoreResult
        }

        override fun extractReadableArticle(onResult: (ReadableDocument) -> Unit) = Unit
        override fun indexDomParagraphs(onResult: (List<IndexedDomParagraph>) -> Unit) = Unit
        override fun scrollToGroundedParagraph(paraId: Int) = Unit
        override fun checkHasUnsentFormInput(onResult: (Boolean) -> Unit) = onResult(false)
        override fun setPlaybackRate(rate: Float) = Unit
        override fun setMediaPlaying(playing: Boolean) = Unit
        override fun requestElementFullscreenOrPip() = Unit
        override fun findInPage(query: String) = Unit
        override fun clearFindInPage() = Unit
        override fun capturePreviewBitmap(maxWidthPx: Int, onResult: (Bitmap?) -> Unit) = onResult(null)
        override fun setForegroundActive(active: Boolean) {
            foregroundState = active
        }

        override fun dispose() = Unit
    }
}
