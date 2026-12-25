package app.focal

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.adblock.NativeAdblockController
import app.focal.database.BookmarkEntity
import app.focal.database.DownloadRecordEntity
import app.focal.database.HistoryEntryEntity
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.design.AppChromeTheme
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalTheme
import app.focal.design.SearchEnginePreset
import app.focal.engine.api.ActiveMediaSessionInfo
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.FindInPageState
import app.focal.engine.api.IndexedDomParagraph
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.ReadableDocument
import app.focal.ai.cloud.AssistantBlock
import app.focal.ai.cloud.ParsedAssistantResponse
import app.focal.feature.browser.AssistantTurnUi
import app.focal.feature.browser.FindInPageBar
import app.focal.feature.browser.FocalPullToRefreshPuck
import app.focal.feature.browser.LinkPeekSheet
import app.focal.feature.browser.PageAssistantSheet
import app.focal.feature.browser.PageAssistantUiState
import app.focal.feature.media.FocalMediaBridge
import app.focal.feature.reader.AiSettingsUiState
import app.focal.feature.reader.GlobalSettingsSheet
import app.focal.feature.reader.PageMenuAndSiteOverridesSheet
import app.focal.feature.reader.UpdateBannerState
import app.focal.feature.search.SearchSheet
import app.focal.feature.spaces.BookmarksSheet
import app.focal.feature.spaces.BookmarksSheetUiState
import app.focal.feature.spaces.DownloadsSheet
import app.focal.feature.spaces.HistorySheet
import app.focal.feature.tabs.TabSwitcherSheet
import app.focal.sync.PresenceTabItem
import app.focal.sync.SyncConnectionStatus
import app.focal.sync.SyncSessionUiState
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * Local VM Android UI & Native Skia Screenshot Harness (`Robolectric 4.14` + `Compose UI Test`).
 *
 * Runs on JVM + native Linux `libhwui` without requiring `/dev/kvm`, rendering real 412x915dp
 * phone viewports to `app/build/outputs/robolectric-snapshots/` PNG files in seconds.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class FocalComposeUiHarnessTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun searchSheet_hasNoPermanentHint_activatesGitDoubleSpaceChip_andNavigatesToGoogleDotCom() {
        var navigatedUrl: String? = null
        var navigatedPrivate: Boolean? = null

        composeRule.setContent {
            var isPrivate by remember { mutableStateOf(false) }
            FocalTheme(darkGlass = true, isPrivateAperture = isPrivate) {
                SearchSheet(
                    initialQuery = "",
                    isPrivateAperture = isPrivate,
                    onTogglePrivateAperture = { isPrivate = it },
                    onNavigateToUrl = { url, priv ->
                        navigatedUrl = url
                        navigatedPrivate = priv
                    },
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()

        // Verify 5 borderless squircle favicon tiles render with zero permanent command hint clutter
        composeRule.onNodeWithText("IMDb").assertIsDisplayed()
        composeRule.onNodeWithText("Wikipedia").assertIsDisplayed()
        composeRule.onNodeWithText("GitHub").assertIsDisplayed()
        composeRule.onNodeWithText("Ars").assertIsDisplayed()
        composeRule.onNodeWithText("Reddit").assertIsDisplayed()
        composeRule.onNodeWithText("for site search", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("IM").assertDoesNotExist()
        composeRule.onNodeWithText("GH").assertDoesNotExist()

        val cleanSnap = composeRule.captureSnapshotPng("01a_search_sheet_clean.png")
        assertTrue(cleanSnap.length() > 1_000L)

        // Verify typing "git  " activates the GitHub site chip & radial glow
        composeRule.onNode(hasSetTextAction()).performTextInput("git  ")
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Remove GitHub filter").assertIsDisplayed()

        val chipSnap = composeRule.captureSnapshotPng("01b_search_sheet_github_chip.png")
        assertTrue(chipSnap.length() > 1_000L)

        // Dismiss chip and verify offline inline unit conversion card renders cleanly with tap-to-copy
        composeRule.onNodeWithContentDescription("Remove GitHub filter").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasSetTextAction()).performTextClearance()
        composeRule.onNode(hasSetTextAction()).performTextInput("180 lbs in kg")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("81.65 kg").assertIsDisplayed()
        composeRule.onNodeWithText("180 lb → kg").assertIsDisplayed()

        val inlineAnswerSnap = composeRule.captureSnapshotPng("01c_search_sheet_inline_answer.png")
        assertTrue(inlineAnswerSnap.length() > 1_000L)

        // Verify typing "google.com" clears inline answer and Go resolves cleanly to https://google.com
        composeRule.onNode(hasSetTextAction()).performTextClearance()
        composeRule.onNode(hasSetTextAction()).performTextInput("google.com")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("81.65 kg").assertDoesNotExist()
        composeRule.onNodeWithText("Go").performClick()
        assertEquals("https://google.com", navigatedUrl)
        assertEquals(false, navigatedPrivate)
    }

    @Test
    fun bookmarksSheet_rendersZeroPinnedTabsAndCleanBookmarksList() {
        val now = 1_763_400_000_000L
        val uiState = BookmarksSheetUiState(
            spaces = persistentListOf(
                SpaceEntity("personal", "Personal", "#F4725E", 0, now),
                SpaceEntity("work", "Work", "#94A3B8", 1, now),
                SpaceEntity("reading", "Reading", "#4ADE80", 2, now),
            ),
            activeSpaceId = "work",
            allBookmarks = persistentListOf(
                BookmarkEntity("b1", "work", title = "Jetpack Compose Architecture", url = "https://developer.android.com/jetpack/compose", createdAtEpochMs = now, updatedAtEpochMs = now + 3_000L),
                BookmarkEntity("b2", "work", title = "GitHub", url = "https://github.com", createdAtEpochMs = now, updatedAtEpochMs = now + 2_000L),
                BookmarkEntity("b3", "reading", title = "Stratechery", url = "https://stratechery.com", createdAtEpochMs = now, updatedAtEpochMs = now + 1_000L),
                BookmarkEntity("f1", "reading", isFolder = true, title = "Longform Queue", subtitle = "Browser engines · Typography", createdAtEpochMs = now, updatedAtEpochMs = now),
            ),
            syncState = SyncSessionUiState(
                status = SyncConnectionStatus.CONNECTED,
                peerDeviceName = "MacBook Pro",
                sasVerificationCode = "amber · lens · prism · quartz",
                desktopPresenceTabs = listOf(
                    PresenceTabItem(id = "dt1", url = "https://arstechnica.com", title = "Ars Technica"),
                ),
            ),
        )

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                BookmarksSheet(
                    uiState = uiState,
                    onOpenUrl = {},
                    onDeleteBookmark = {},
                    onCreateFolder = { _, _ -> },
                    onStartE2eePairing = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Bookmarks").assertIsDisplayed()
        composeRule.onNodeWithText("All").assertIsDisplayed()
        composeRule.onNodeWithText("Jetpack Compose Architecture").assertIsDisplayed()
        composeRule.onNodeWithText("GitHub").assertIsDisplayed()
        composeRule.onNodeWithText("Stratechery").assertIsDisplayed()
        composeRule.onNodeWithText("Pinned").assertDoesNotExist()

        val snap = composeRule.captureSnapshotPng("02_bookmarks_sheet_clean.png")
        assertTrue(snap.length() > 1_000L)
    }

    @Test
    fun tabSwitcherSheet_rendersYabStackedPreviewDeckAndTopGroups() {
        val now = 1_763_400_000_000L
        val spaces = persistentListOf(
            SpaceEntity("personal", "Personal", "#F4725E", 0, now),
            SpaceEntity("work", "Work", "#94A3B8", 1, now),
            SpaceEntity("reading", "Reading", "#4ADE80", 2, now),
        )
        val tabs = persistentListOf(
            TabMetadataEntity(
                id = "t1",
                spaceId = "personal",
                url = "https://www.google.com/search?q=focal",
                domain = "google.com",
                title = "focal - Google Search",
                lastActiveEpochMs = now - 60_000L,
                createdAtEpochMs = now - 120_000L,
                blockedTrackersCount = 4,
            ),
            TabMetadataEntity(
                id = "t2",
                spaceId = "personal",
                url = "https://github.com/oupadhyay/focal",
                domain = "github.com",
                title = "oupadhyay/focal: Native 120Hz Android Browser",
                lastActiveEpochMs = now - 300_000L,
                createdAtEpochMs = now - 600_000L,
                blockedTrackersCount = 2,
            ),
            TabMetadataEntity(
                id = "t3",
                spaceId = "personal",
                url = "https://stratechery.com",
                domain = "stratechery.com",
                title = "Stratechery by Ben Thompson",
                lastActiveEpochMs = now - 900_000L,
                createdAtEpochMs = now - 1_200_000L,
                blockedTrackersCount = 1,
            ),
        )

        fun mockPageBitmap(bgColor: Int, headerColor: Int): Bitmap {
            val bmp = Bitmap.createBitmap(360, 680, Bitmap.Config.RGB_565)
            val canvas = Canvas(bmp)
            canvas.drawColor(bgColor)
            val paint = android.graphics.Paint().apply { color = headerColor }
            canvas.drawRect(0f, 0f, 360f, 110f, paint)
            paint.color = android.graphics.Color.argb(60, 128, 128, 128)
            canvas.drawRoundRect(24f, 140f, 336f, 260f, 18f, 18f, paint)
            canvas.drawRoundRect(24f, 290f, 336f, 440f, 18f, 18f, paint)
            return bmp
        }

        val previews = persistentMapOf(
            "t1" to mockPageBitmap(android.graphics.Color.WHITE, android.graphics.Color.rgb(241, 243, 246)),
            "t2" to mockPageBitmap(android.graphics.Color.rgb(18, 22, 28), android.graphics.Color.rgb(28, 34, 42)),
            "t3" to mockPageBitmap(android.graphics.Color.rgb(247, 244, 236), android.graphics.Color.rgb(232, 226, 214)),
        )

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(FocalTheme.colors.canvasBackground),
                ) {
                    TabSwitcherSheet(
                        activeTabs = tabs,
                        archivedTabs = persistentListOf(),
                        selectedTabId = "t1",
                        spaces = spaces,
                        activeSpaceId = "personal",
                        tabCountBySpace = persistentMapOf("personal" to 3, "work" to 1),
                        tabPreviews = previews,
                        isPrivateAperture = false,
                        nowEpochMs = now,
                        onSelectSpace = {},
                        onTogglePrivateMode = {},
                        onSelectTab = {},
                        onCloseTab = {},
                        onRestoreArchivedTab = {},
                        onOpenBookmarks = {},
                        onNewSearch = {},
                        onDone = {},
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Personal").assertIsDisplayed()
        composeRule.onNodeWithText("Work").assertIsDisplayed()
        composeRule.onNodeWithText("Reading").assertIsDisplayed()
        composeRule.onNodeWithText("Private").assertIsDisplayed()
        composeRule.onAllNodesWithText("focal - Google Search")[0].assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Bookmarks").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("New Tab").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Done").assertIsDisplayed()

        val tabSnap = composeRule.captureSnapshotPng("03_tab_switcher_clean.png")
        assertTrue(tabSnap.length() > 1_000L)
    }

    @Test
    fun tabSwitcherSheet_longPressDragMovesTabBetweenGroups() {
        val now = 1_763_400_000_000L
        val spaces = persistentListOf(
            SpaceEntity("personal", "Personal", "#F4725E", 0, now),
            SpaceEntity("work", "Work", "#94A3B8", 1, now),
            SpaceEntity("reading", "Reading", "#4ADE80", 2, now),
        )
        val initialTabs = listOf(
            TabMetadataEntity(
                id = "t1",
                spaceId = "personal",
                url = "https://stratechery.com",
                domain = "stratechery.com",
                title = "Stratechery by Ben Thompson",
                lastActiveEpochMs = now - 60_000L,
                createdAtEpochMs = now - 120_000L,
            ),
            TabMetadataEntity(
                id = "t2",
                spaceId = "personal",
                url = "https://github.com/oupadhyay/focal",
                domain = "github.com",
                title = "oupadhyay/focal",
                lastActiveEpochMs = now - 300_000L,
                createdAtEpochMs = now - 600_000L,
            ),
        )

        val previewBmp = Bitmap.createBitmap(360, 680, Bitmap.Config.RGB_565).apply {
            val canvas = Canvas(this)
            canvas.drawColor(android.graphics.Color.WHITE)
            val paint = android.graphics.Paint().apply { color = android.graphics.Color.rgb(245, 240, 230) }
            canvas.drawRect(0f, 0f, 360f, 110f, paint)
            paint.color = android.graphics.Color.rgb(225, 145, 45)
            canvas.drawCircle(52f, 55f, 24f, paint)
        }

        val movedRecords = mutableListOf<Pair<String, String>>()
        val selectedRecords = mutableListOf<String>()
        var currentActiveSpace = "personal"

        composeRule.setContent {
            var allTabs by remember { mutableStateOf(initialTabs) }
            var activeSpaceId by remember { mutableStateOf("personal") }
            val activeSpaceTabs = remember(allTabs, activeSpaceId) {
                allTabs.filter { it.spaceId == activeSpaceId }.toImmutableList()
            }
            val counts = remember(allTabs) {
                allTabs.groupingBy { it.spaceId }.eachCount().toImmutableMap()
            }

            FocalTheme(darkGlass = true) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(FocalTheme.colors.canvasBackground),
                ) {
                    TabSwitcherSheet(
                        activeTabs = activeSpaceTabs,
                        archivedTabs = persistentListOf(),
                        selectedTabId = "t1",
                        spaces = spaces,
                        activeSpaceId = activeSpaceId,
                        tabCountBySpace = counts,
                        tabPreviews = persistentMapOf("t1" to previewBmp),
                        isPrivateAperture = false,
                        nowEpochMs = now,
                        onSelectSpace = { next ->
                            activeSpaceId = next
                            currentActiveSpace = next
                        },
                        onTogglePrivateMode = {},
                        onSelectTab = { id -> selectedRecords += id },
                        onCloseTab = {},
                        onMoveTabToSpace = { tabId, targetSpace ->
                            movedRecords += tabId to targetSpace
                            allTabs = allTabs.map { tab ->
                                if (tab.id == tabId) tab.copy(spaceId = targetSpace) else tab
                            }
                        },
                        onRestoreArchivedTab = {},
                        onOpenBookmarks = {},
                        onNewSearch = {},
                        onDone = {},
                    )
                }
            }
        }

        composeRule.waitForIdle()
        val frontCard = composeRule.onNodeWithTag("front_tab_card")
        val cardBounds = frontCard.fetchSemanticsNode().boundsInRoot
        val workBounds = composeRule.onNodeWithText("Work").fetchSemanticsNode().boundsInRoot
        val targetInCardLocal = Offset(
            x = workBounds.center.x - cardBounds.left,
            y = workBounds.center.y - cardBounds.top,
        )

        // 1. Press and hold past 260ms threshold at card center: ghost card must lift centered directly under finger
        frontCard.performTouchInput {
            down(center)
            advanceEventTime(340L)
            moveTo(center + Offset(0f, -2f))
        }
        composeRule.waitForIdle()
        val pickupGhost = composeRule.onNodeWithTag("drag_ghost_card")
        pickupGhost.assertIsDisplayed()
        val pickupGhostBounds = pickupGhost.fetchSemanticsNode().boundsInRoot
        val expectedPressRootX = cardBounds.center.x
        val expectedPressRootY = cardBounds.center.y - 2f
        assertTrue(
            "Expected lifted ghost X (${pickupGhostBounds.center.x}) within 8px of finger ($expectedPressRootX)",
            kotlin.math.abs(pickupGhostBounds.center.x - expectedPressRootX) <= 8f,
        )
        assertTrue(
            "Expected lifted ghost Y (${pickupGhostBounds.center.y}) within 8px of finger ($expectedPressRootY)",
            kotlin.math.abs(pickupGhostBounds.center.y - expectedPressRootY) <= 8f,
        )
        val pickupSnap = composeRule.captureSnapshotPng("03c_tab_switcher_long_press_pickup.png")
        assertTrue(pickupSnap.length() > 1_000L)

        // 2. Drag up onto the "Work" group pill
        frontCard.performTouchInput {
            advanceEventTime(40L)
            moveTo(targetInCardLocal)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Move to Work").assertIsDisplayed()

        // Capture mid-drag visual snapshot to inspect floating ghost card + highlighted Work drop pill
        val midDragSnap = composeRule.captureSnapshotPng("03b_tab_switcher_drag_to_group.png")
        assertTrue(midDragSnap.length() > 1_000L)

        // Release onto Work — moves tab without accidentally triggering tab selection
        frontCard.performTouchInput {
            up()
        }
        composeRule.waitForIdle()

        assertEquals(listOf("t1" to "work"), movedRecords)
        assertTrue("Releasing drag must not trigger onSelectTab", selectedRecords.isEmpty())
        composeRule.onNodeWithText("Moved to Work").assertIsDisplayed()
        composeRule.onNodeWithText("View").assertIsDisplayed()

        // Tap 1-tap View jump on confirmation pill and verify tab is live inside Work
        composeRule.onNodeWithText("View").performClick()
        composeRule.waitForIdle()
        assertEquals("work", currentActiveSpace)
        composeRule.onAllNodesWithText("Stratechery by Ben Thompson")[0].assertIsDisplayed()
    }

    @Test
    fun pageMenuSheet_rendersLensAndYabGradeActionsAndSiteSettings() {
        var latestAppTheme = AppChromeTheme.DARK

        composeRule.setContent {
            var overrides by remember {
                mutableStateOf(OriginOverrides(origin = "github.com"))
            }
            var appTheme by remember { mutableStateOf(AppChromeTheme.DARK) }
            FocalTheme(darkGlass = appTheme.resolveDarkUi(isSystemInDarkTheme = true)) {
                PageMenuAndSiteOverridesSheet(
                    domain = "github.com",
                    fullUrl = "https://github.com/oupadhyay/focal",
                    isPrivateAperture = false,
                    canGoBack = true,
                    canGoForward = false,
                    blockedCountInTab = 7L,
                    overrides = overrides,
                    appTheme = appTheme,
                    onGoBack = {},
                    onGoForward = {},
                    onReload = {},
                    onCopyCleanLink = {},
                    onShareCleanLink = {},
                    onSaveBookmark = {},
                    onOpenBookmarks = {},
                    onOpenReaderMode = {},
                    onUpdateSiteOverrides = { overrides = it },
                    onUpdateAppTheme = { next ->
                        appTheme = next
                        latestAppTheme = next
                    },
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("github.com").assertIsDisplayed()
        composeRule.onNodeWithText("Bookmarks").assertIsDisplayed()
        composeRule.onNodeWithText("Pin").assertDoesNotExist()
        composeRule.onNodeWithText("focal://calm").assertDoesNotExist()

        val actionsSnap = composeRule.captureSnapshotPng("04a_page_menu_actions.png")
        assertTrue(actionsSnap.length() > 1_000L)

        // Switch to Site Settings subtab and verify per-site Site Theme pill + independent App Theme (Rule C1)
        composeRule.onAllNodesWithText("Site Settings")[0].performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Block Ads & Trackers").assertIsDisplayed()
        composeRule.onNodeWithText("Dark Web Pages").assertDoesNotExist()
        composeRule.onNodeWithText("Site Theme").assertIsDisplayed()
        composeRule.onNodeWithTag("site_theme_segmented_pill").assertIsDisplayed()
        composeRule.onNodeWithTag("site_theme_option_auto").assertIsDisplayed()
        composeRule.onNodeWithTag("site_theme_option_light").assertIsDisplayed()
        composeRule.onNodeWithTag("site_theme_option_dark").assertIsDisplayed()
        composeRule.onNodeWithTag("site_theme_js_required_note").assertDoesNotExist()
        composeRule.onNodeWithText("Editorial Fonts").assertIsDisplayed()
        composeRule.onNodeWithText("App Theme").assertIsDisplayed()
        composeRule.onNodeWithTag("app_theme_segmented_pill").assertIsDisplayed()
        composeRule.onNodeWithTag("app_theme_option_dark").assertIsDisplayed()
        composeRule.onNodeWithTag("app_theme_option_light").assertIsDisplayed()
        composeRule.onNodeWithTag("app_theme_option_system").assertIsDisplayed()

        val settingsSnap = composeRule.captureSnapshotPng("04b_page_menu_site_settings.png")
        assertTrue(settingsSnap.length() > 1_000L)

        // Switching App Theme updates callback cleanly across Light -> System -> Dark without colliding with Site Theme
        composeRule.onNodeWithTag("app_theme_option_light").performClick()
        composeRule.waitForIdle()
        assertEquals(AppChromeTheme.LIGHT, latestAppTheme)

        composeRule.onNodeWithTag("app_theme_option_system").performClick()
        composeRule.waitForIdle()
        assertEquals(AppChromeTheme.SYSTEM, latestAppTheme)

        composeRule.onNodeWithTag("app_theme_option_dark").performClick()
        composeRule.waitForIdle()
        assertEquals(AppChromeTheme.DARK, latestAppTheme)
    }

    @Test
    fun browserViewport_lightPageAdaptsOnlyBottomBarNotEntireUi() {
        val loadedLightPageSession = FakeLoadedEngineSession(
            url = "https://stratechery.com",
            domain = "stratechery.com",
            title = "Stratechery",
        )

        composeRule.setContent {
            val pinchProgress = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
            val pinchCenterY = remember { androidx.compose.runtime.mutableFloatStateOf(0.5f) }
            val backProgress = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
            val scrollHide = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }

            // App chrome stays Dark Smoked OLED while light webpage switches ONLY the floating bottom bar
            FocalTheme(darkGlass = true) {
                app.focal.feature.browser.BrowserViewportScreen(
                    activeSession = loadedLightPageSession,
                    tabCount = 5,
                    isPrivateAperture = false,
                    adaptiveBottomBarDarkGlass = false,
                    isOverlaySheetOpen = false,
                    continuityHandoff = null,
                    mediaMiniPlayerInfo = null,
                    pinchProgressState = pinchProgress,
                    pinchCenterYState = pinchCenterY,
                    predictiveBackProgressState = backProgress,
                    bottomBarScrollHideFraction = scrollHide,
                    onOpenSearchSheet = {},
                    onOpenTabSwitcher = {},
                    onCloseCurrentTab = {},
                    onOpenNewPrivateTab = {},
                    onStepToAdjacentTab = {},
                    onOpenPageMenu = {},
                    onOpenReaderMode = {},
                    onPinchSnapSummarize = {},
                    onPinchSnapCancelled = {},
                    onOpenContinuityHandoff = {},
                    onToggleMediaPlayPause = {},
                    onCycleMediaPlaybackRate = {},
                    onEnterPictureInPicture = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("stratechery.com").assertIsDisplayed()

        val bitmap = composeRule.captureSnapshotBitmap("07_light_bottom_bar_on_dark_chrome.png")
        // Upper chrome canvas stays Dark Smoked OLED (#050507 -> low luminance)
        val topPixel = bitmap.getPixel(bitmap.width / 2, 24)
        val topLuma = (0.299 * android.graphics.Color.red(topPixel) +
            0.587 * android.graphics.Color.green(topPixel) +
            0.114 * android.graphics.Color.blue(topPixel))
        // Bottom center pill adapts to Light Alabaster frosted glass (high luminance)
        val bottomPillY = (bitmap.height - 108).coerceIn(0, bitmap.height - 1)
        val bottomPillPixel = bitmap.getPixel(bitmap.width / 2, bottomPillY)
        val bottomPillLuma = (0.299 * android.graphics.Color.red(bottomPillPixel) +
            0.587 * android.graphics.Color.green(bottomPillPixel) +
            0.114 * android.graphics.Color.blue(bottomPillPixel))

        assertTrue("Expected dark top app chrome canvas (< 40 luma), got $topLuma", topLuma < 40.0)
        assertTrue("Expected light alabaster adaptive bottom bar (> 170 luma), got $bottomPillLuma", bottomPillLuma > 170.0)
    }

    @Test
    fun browserViewport_rendersCalmEmblemAndThreeCapsuleBottomBar() {
        composeRule.setContent {
            val pinchProgress = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
            val pinchCenterY = remember { androidx.compose.runtime.mutableFloatStateOf(0.5f) }
            val backProgress = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
            val scrollHide = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }

            FocalTheme(darkGlass = true) {
                app.focal.feature.browser.BrowserViewportScreen(
                    activeSession = null,
                    tabCount = 2,
                    isPrivateAperture = false,
                    isOverlaySheetOpen = false,
                    continuityHandoff = null,
                    mediaMiniPlayerInfo = null,
                    pinchProgressState = pinchProgress,
                    pinchCenterYState = pinchCenterY,
                    predictiveBackProgressState = backProgress,
                    bottomBarScrollHideFraction = scrollHide,
                    onOpenSearchSheet = {},
                    onOpenTabSwitcher = {},
                    onCloseCurrentTab = {},
                    onOpenNewPrivateTab = {},
                    onStepToAdjacentTab = {},
                    onOpenPageMenu = {},
                    onOpenReaderMode = {},
                    onPinchSnapSummarize = {},
                    onPinchSnapCancelled = {},
                    onOpenContinuityHandoff = {},
                    onToggleMediaPlayPause = {},
                    onCycleMediaPlaybackRate = {},
                    onEnterPictureInPicture = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Focal").assertIsDisplayed()
        composeRule.onNodeWithText("Search or enter address").assertIsDisplayed()

        val viewportSnap = composeRule.captureSnapshotPng("06_calm_viewport_and_bottom_bar.png")
        assertTrue(viewportSnap.length() > 1_000L)
    }

    @Test
    fun browserViewport_backgroundMediaMiniPlayer_supportsControlsJumpAndSwipeDismiss() {
        FocalMediaBridge.clearAll()
        try {
            val activeArticleTabId = "tab-article"
            val backgroundAudioTabId = "tab-audio"
            val loadedArticleSession = FakeLoadedEngineSession(
                url = "https://stratechery.com",
                domain = "stratechery.com",
                title = "Stratechery",
            )
            FocalMediaBridge.onSelectedTabChanged(activeArticleTabId)
            FocalMediaBridge.updateActiveMedia(
                backgroundAudioTabId,
                ActiveMediaSessionInfo(
                    title = "Acquired — TSMC Part II",
                    domain = "youtube.com",
                    isPlaying = true,
                    playbackRate = 1.0f,
                    hasVideoElement = true,
                ),
            )

            var toggledPlayValue: Boolean? = null
            var cycledRateValue: Float? = null
            var jumpedToTabId: String? = null

            composeRule.setContent {
                val pinchProgress = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
                val pinchCenterY = remember { androidx.compose.runtime.mutableFloatStateOf(0.5f) }
                val backProgress = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
                val scrollHide = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
                val activeBridge by FocalMediaBridge.activeMedia.collectAsState()
                val dockBridge by FocalMediaBridge.dockMedia.collectAsState()

                FocalTheme(darkGlass = true) {
                    app.focal.feature.browser.BrowserViewportScreen(
                        activeSession = loadedArticleSession,
                        tabCount = 2,
                        isPrivateAperture = false,
                        adaptiveBottomBarDarkGlass = true,
                        isOverlaySheetOpen = false,
                        continuityHandoff = null,
                        mediaMiniPlayerInfo = dockBridge?.media,
                        isMediaMiniPlayerSuppressed = activeBridge != null && dockBridge == null,
                        isMediaFromBackgroundTab = dockBridge != null && dockBridge?.sessionTabId != activeArticleTabId,
                        pinchProgressState = pinchProgress,
                        pinchCenterYState = pinchCenterY,
                        predictiveBackProgressState = backProgress,
                        bottomBarScrollHideFraction = scrollHide,
                        onOpenSearchSheet = {},
                        onOpenTabSwitcher = {},
                        onCloseCurrentTab = {},
                        onOpenNewPrivateTab = {},
                        onStepToAdjacentTab = {},
                        onOpenPageMenu = {},
                        onOpenReaderMode = {},
                        onPinchSnapSummarize = {},
                        onPinchSnapCancelled = {},
                        onOpenContinuityHandoff = {},
                        onToggleMediaPlayPause = { toggledPlayValue = it },
                        onCycleMediaPlaybackRate = { cycledRateValue = it },
                        onEnterPictureInPicture = {},
                        onFocusMediaTab = dockBridge?.sessionTabId
                            ?.takeIf { it != activeArticleTabId }
                            ?.let { target -> { jumpedToTabId = target } },
                        onDismissMediaMiniPlayer = { FocalMediaBridge.dismissMiniPlayer() },
                    )
                }
            }

            composeRule.waitForIdle()
            composeRule.onNodeWithTag("media_mini_player_dock").assertIsDisplayed()
            composeRule.onNodeWithText("Acquired — TSMC Part II").assertIsDisplayed()
            composeRule.onNodeWithText("Other tab · youtube.com").assertIsDisplayed()

            val miniPlayerSnap = composeRule.captureSnapshotPng("08_media_mini_player_background_tab.png")
            assertTrue(miniPlayerSnap.length() > 1_000L)

            // Tapping Play/Pause, speed pill, and background-tab title still works cleanly
            composeRule.onNodeWithContentDescription("Pause").performClick()
            composeRule.onNodeWithText("1.0×").performClick()
            composeRule.onNodeWithContentDescription("Switch to playing tab").performClick()
            composeRule.waitForIdle()
            assertEquals(false, toggledPlayValue)
            assertEquals(1.25f, cycledRateValue)
            assertEquals(backgroundAudioTabId, jumpedToTabId)

            // Swipe left dismisses the floating mini-player cleanly without killing system Media3 state
            composeRule.onNodeWithTag("media_mini_player_dock").performTouchInput {
                swipeLeft(startX = right - 12f, endX = left - 120f, durationMillis = 120L)
            }
            composeRule.mainClock.advanceTimeBy(400L)
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("media_mini_player_dock").assertDoesNotExist()
            assertEquals(null, FocalMediaBridge.dockMedia.value)
            assertEquals(backgroundAudioTabId, FocalMediaBridge.activeMedia.value?.sessionTabId)

            // New track starts -> mini-player returns, and swipe right also dismisses cleanly
            FocalMediaBridge.updateActiveMedia(
                backgroundAudioTabId,
                ActiveMediaSessionInfo(
                    title = "Next Episode — NVIDIA",
                    domain = "youtube.com",
                    isPlaying = true,
                    playbackRate = 1.25f,
                    hasVideoElement = true,
                ),
            )
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("media_mini_player_dock").assertIsDisplayed()
            composeRule.onNodeWithTag("media_mini_player_dock").performTouchInput {
                swipeRight(startX = left + 12f, endX = right + 120f, durationMillis = 120L)
            }
            composeRule.mainClock.advanceTimeBy(400L)
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("media_mini_player_dock").assertDoesNotExist()
            assertEquals(null, FocalMediaBridge.dockMedia.value)
            assertEquals(backgroundAudioTabId, FocalMediaBridge.activeMedia.value?.sessionTabId)
        } finally {
            FocalMediaBridge.clearAll()
        }
    }

    @Test
    fun searchSheet_liveLocalSuggestions_switchesOpenTab_andUsesConfiguredSearchEngine() {
        var switchedTabId: String? = null
        var navigatedUrl: String? = null
        val now = System.currentTimeMillis()
        val spaces = persistentListOf(
            SpaceEntity("personal", "Personal", "#F4725E", 0, now),
            SpaceEntity("work", "Work", "#94A3B8", 1, now),
        )
        val openTabs = persistentListOf(
            TabMetadataEntity(
                id = "tab-ars",
                spaceId = "work",
                url = "https://arstechnica.com/gadgets/2026/focal-preview/",
                domain = "arstechnica.com",
                title = "Ars Technica · Mobile Optical Glass",
                lastActiveEpochMs = now,
                createdAtEpochMs = now - 5_000L,
            ),
        )
        val bookmarks = persistentListOf(
            BookmarkEntity(
                id = "bm-ars-home",
                spaceId = "personal",
                title = "Ars Technica Homepage",
                url = "https://arstechnica.com",
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            ),
        )
        val history = persistentListOf(
            HistoryEntryEntity(
                id = "hist-1",
                url = "https://arstechnica.com/science/",
                domain = "arstechnica.com",
                title = "Ars Science Desk",
                visitedAtEpochMs = now - 60_000L,
                visitCount = 4,
            ),
        )

        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                SearchSheet(
                    initialQuery = "",
                    isPrivateAperture = false,
                    onTogglePrivateAperture = {},
                    onNavigateToUrl = { url, _ -> navigatedUrl = url },
                    onDismiss = {},
                    openTabs = openTabs,
                    bookmarks = bookmarks,
                    historyEntries = history,
                    spaces = spaces,
                    browserSettings = FocalBrowserSettings(searchEngine = SearchEnginePreset.KAGI),
                    onSwitchToTab = { switchedTabId = it },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNode(hasSetTextAction()).performTextInput("ars")
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Switch").assertIsDisplayed()
        composeRule.onNodeWithText("Ars Technica · Mobile Optical Glass").assertIsDisplayed()
        val snap = composeRule.captureSnapshotPng("09_search_local_suggestions.png")
        assertTrue(snap.length() > 1_000L)

        composeRule.onNodeWithText("Ars Technica · Mobile Optical Glass").performClick()
        composeRule.waitForIdle()
        assertEquals("tab-ars", switchedTabId)

        // Verify configured Kagi search engine is used for plain-text queries
        composeRule.onNode(hasSetTextAction()).performTextClearance()
        composeRule.onNode(hasSetTextAction()).performTextInput("focal optical browser")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Go").performClick()
        composeRule.waitForIdle()
        assertTrue(
            "Expected Kagi search URL, got $navigatedUrl",
            navigatedUrl?.startsWith("https://kagi.com/search?q=") == true,
        )
    }

    @Test
    fun findInPageBar_displaysMatchCount_andInvokesNavigationCallbacks() {
        var prevClicks = 0
        var nextClicks = 0
        var closeClicks = 0
        val findFlow = MutableStateFlow(FindInPageState())

        composeRule.setContent {
            val currentFindState by findFlow.collectAsState()
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(FocalTheme.colors.canvasBackground),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    FindInPageBar(
                        findState = currentFindState,
                        onQueryChange = { q ->
                            findFlow.value = if (q.isBlank()) {
                                FindInPageState()
                            } else {
                                FindInPageState(
                                    query = q,
                                    activeMatchOrdinal = 1,
                                    numberOfMatches = 7,
                                    isDoneCounting = true,
                                )
                            }
                        },
                        onFindPrevious = { prevClicks++ },
                        onFindNext = { nextClicks++ },
                        onClose = { closeClicks++ },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("find_in_page_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("find_in_page_input").performTextInput("optical")
        composeRule.waitForIdle()

        composeRule.onNodeWithText("optical").assertIsDisplayed()
        composeRule.onNodeWithText("2/7").assertIsDisplayed()

        val snap = composeRule.captureSnapshotPng("10_find_in_page_bar.png")
        assertTrue(snap.length() > 1_000L)

        composeRule.onNodeWithContentDescription("Previous match").performClick()
        composeRule.onNodeWithContentDescription("Next match").performClick()
        composeRule.onNodeWithContentDescription("Close find").performClick()
        composeRule.waitForIdle()

        assertEquals(1, prevClicks)
        assertEquals(1, nextClicks)
        assertEquals(1, closeClicks)
    }

    @Test
    fun linkPeekSheet_oauthBypass_andImageOnlySaveCard_renderCleanlyWithoutPreviewWebView() {
        val adblock = NativeAdblockController(autoLoadNativeLibrary = false)
        val oauthUrl = "https://accounts.google.com/o/oauth2/v2/auth?client_id=abc123"
        val imageUrl = "https://images.example.com/hero/camera-lens.webp"
        var savedImageUrl: String? = null
        var openedDirectUrl: String? = null

        composeRule.setContent {
            var mode by remember { mutableStateOf("oauth") }
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                if (mode == "oauth") {
                    LinkPeekSheet(
                        rawUrl = oauthUrl,
                        cleanedResult = adblock.cleanTrackingUrl(oauthUrl),
                        adblockController = adblock,
                        onOpenInBackgroundTab = {},
                        onExpandFullTab = {
                            openedDirectUrl = it
                            mode = "image"
                        },
                        onDismiss = {},
                    )
                } else {
                    LinkPeekSheet(
                        rawUrl = imageUrl,
                        cleanedResult = adblock.cleanTrackingUrl(imageUrl),
                        adblockController = adblock,
                        imageUrl = imageUrl,
                        onOpenInBackgroundTab = {},
                        onExpandFullTab = {},
                        onSaveImage = { savedImageUrl = it },
                        onDismiss = {},
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Direct Sign-In").assertIsDisplayed()
        composeRule.onNodeWithText("Sign-in link — opens directly to keep your session intact").assertIsDisplayed()
        val oauthSnap = composeRule.captureSnapshotPng("11a_link_peek_oauth_bypass.png")
        assertTrue(oauthSnap.length() > 1_000L)

        composeRule.onNodeWithText("Open").performClick()
        composeRule.waitForIdle()
        assertEquals(oauthUrl, openedDirectUrl)

        composeRule.onNodeWithText("Save Image").assertIsDisplayed()
        val imageSnap = composeRule.captureSnapshotPng("11b_link_peek_image_save.png")
        assertTrue(imageSnap.length() > 1_000L)

        composeRule.onNodeWithText("Save Image").performClick()
        composeRule.waitForIdle()
        assertEquals(imageUrl, savedImageUrl)
    }

    @Test
    fun historySheet_groupsByDay_filtersLocally_andOpensSelectedEntry() {
        // Calendar days, not hours before now: 25 hours ago is not "Yesterday" just after midnight
        val zone = java.time.ZoneId.systemDefault()
        val today = java.time.LocalDate.now(zone)
        fun noonDaysAgo(days: Long) = today.minusDays(days).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        var openedUrl: String? = null
        val entries = persistentListOf(
            HistoryEntryEntity(
                id = "h1",
                url = "https://github.com/oupadhyay/focal",
                domain = "github.com",
                title = "oupadhyay/focal · Android Browser",
                visitedAtEpochMs = today.atStartOfDay(zone).toInstant().toEpochMilli(),
                visitCount = 5,
            ),
            HistoryEntryEntity(
                id = "h2",
                url = "https://arstechnica.com/gadgets/",
                domain = "arstechnica.com",
                title = "Ars Technica Gadgets",
                visitedAtEpochMs = noonDaysAgo(1),
                visitCount = 2,
            ),
            HistoryEntryEntity(
                id = "h3",
                url = "https://en.wikipedia.org/wiki/Optical_glass",
                domain = "en.wikipedia.org",
                title = "Optical glass — Wikipedia",
                visitedAtEpochMs = noonDaysAgo(5),
                visitCount = 1,
            ),
        )

        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                HistorySheet(
                    entries = entries,
                    onOpenUrl = { openedUrl = it },
                    onDeleteEntry = {},
                    onClearAllHistory = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("History").assertIsDisplayed()
        composeRule.onNodeWithText("Today").assertIsDisplayed()
        composeRule.onNodeWithText("Yesterday").assertIsDisplayed()
        composeRule.onNodeWithText("Earlier").assertIsDisplayed()
        val snap = composeRule.captureSnapshotPng("12_history_sheet.png")
        assertTrue(snap.length() > 1_000L)

        composeRule.onNodeWithText("oupadhyay/focal · Android Browser").performClick()
        composeRule.waitForIdle()
        assertEquals("https://github.com/oupadhyay/focal", openedUrl)
    }

    @Test
    fun downloadsSheet_displaysSavedFiles_andWiresOpenAction() {
        val now = System.currentTimeMillis()
        var openedDownloadId: String? = null
        val downloads = persistentListOf(
            DownloadRecordEntity(
                id = "dl-1",
                url = "https://example.com/focal-spec.pdf",
                fileName = "focal-spec.pdf",
                mimeType = "application/pdf",
                originDomain = "example.com",
                downloadManagerId = 42L,
                createdAtEpochMs = now - 120_000L,
            ),
            DownloadRecordEntity(
                id = "dl-2",
                url = "https://images.example.com/lens-wallpaper.png",
                fileName = "lens-wallpaper.png",
                mimeType = "image/png",
                originDomain = "images.example.com",
                downloadManagerId = 43L,
                createdAtEpochMs = now - 3_600_000L,
            ),
        )

        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                DownloadsSheet(
                    downloads = downloads,
                    onOpenDownload = { openedDownloadId = it.id },
                    onShareDownload = {},
                    onDeleteDownload = {},
                    onClearAll = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Downloads").assertIsDisplayed()
        composeRule.onNodeWithText("focal-spec.pdf").assertIsDisplayed()
        composeRule.onNodeWithText("lens-wallpaper.png").assertIsDisplayed()
        val snap = composeRule.captureSnapshotPng("13_downloads_sheet.png")
        assertTrue(snap.length() > 1_000L)

        composeRule.onNodeWithText("focal-spec.pdf").performClick()
        composeRule.waitForIdle()
        assertEquals("dl-1", openedDownloadId)
    }

    @Test
    fun focalDownloadStartedPill_savedPdfShowsOneTapOpenAction() {
        val savedRecord = DownloadRecordEntity(
            id = "dl-aadhaar",
            url = "content://media/external/downloads/999",
            fileName = "EAadhaar_1234.pdf",
            mimeType = "application/pdf",
            originDomain = "myaadhaar.uidai.gov.in",
            downloadManagerId = -1L,
            createdAtEpochMs = System.currentTimeMillis(),
        )
        var openedRecord: DownloadRecordEntity? = null

        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                FocalDownloadStartedPill(
                    notice = DownloadBannerNotice(
                        fileName = savedRecord.fileName,
                        isCompleted = true,
                        savedRecord = savedRecord,
                    ),
                    showDownloadsButton = true,
                    onOpenFile = { openedRecord = it },
                    onOpenDownloads = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Saved EAadhaar_1234.pdf").assertIsDisplayed()
        composeRule.onNodeWithTag("download_open_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(savedRecord, openedRecord)
    }

    @Test
    fun globalSettingsSheet_subPages_searchEngine_appearanceTabTidying_andPrivacy() {
        val now = 1_760_000_000_000L
        var latestSettings = FocalBrowserSettings()
        var clearDataCount = 0
        var installClicked = false
        val toggledSpaces = mutableListOf<Pair<String, Boolean>>()

        composeRule.setContent {
            var currentSettings by remember { mutableStateOf(latestSettings) }
            var currentSpaces by remember {
                mutableStateOf(
                    listOf(
                        SpaceEntity("personal", "Personal", "#F4725E", 0, now, autoTidyEnabled = true),
                        SpaceEntity("work", "Work", "#94A3B8", 1, now, autoTidyEnabled = true),
                        SpaceEntity("reading", "Reading", "#4ADE80", 2, now, autoTidyEnabled = true),
                    ),
                )
            }
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                GlobalSettingsSheet(
                    settings = currentSettings,
                    appTheme = AppChromeTheme.DARK,
                    currentVersionName = "0.1.80",
                    totalBlockedTrackers = 128L,
                    biometricAvailable = true,
                    updateState = UpdateBannerState.Available(
                        tagName = "v0.1.81",
                        releaseName = "Focal 0.1.81",
                        notes = "Sub-page Settings + per-category tab tidying",
                    ),
                    spaces = currentSpaces,
                    onUpdateSettings = {
                        currentSettings = it
                        latestSettings = it
                    },
                    onUpdateAppTheme = {},
                    onToggleSpaceAutoTidy = { spaceId, enabled ->
                        toggledSpaces += spaceId to enabled
                        currentSpaces = currentSpaces.map { sp ->
                            if (sp.id == spaceId) sp.copy(autoTidyEnabled = enabled) else sp
                        }
                    },
                    onClearBrowsingData = { clearDataCount++ },
                    onCheckForUpdates = {},
                    onInstallUpdate = { installClicked = true },
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        // Root hub displays the five compact sub-page rows
        composeRule.onNodeWithText("Settings").assertIsDisplayed()
        composeRule.onNodeWithText("Search Engine").assertIsDisplayed()
        composeRule.onNodeWithText("Appearance").assertIsDisplayed()
        composeRule.onNodeWithText("AI").assertIsDisplayed()
        composeRule.onNodeWithText("Privacy & Security").assertIsDisplayed()
        composeRule.onNodeWithText("About").assertIsDisplayed()
        val snap = composeRule.captureSnapshotPng("14_global_settings_sheet.png")
        assertTrue(snap.length() > 1_000L)

        // 1. Navigate into Search Engine sub-page and select Kagi
        composeRule.onNodeWithTag("settings_row_search_engine").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("DuckDuckGo").assertIsDisplayed()
        composeRule.onNodeWithText("Kagi").assertIsDisplayed()
        composeRule.onNodeWithText("Kagi").performClick()
        composeRule.waitForIdle()
        assertEquals(SearchEnginePreset.KAGI, latestSettings.searchEngine)

        // Back to Root hub -> Navigate into Appearance & verify Tab View + per-category Tab Tidying
        composeRule.onNodeWithTag("settings_subpage_back").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_row_appearance").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("App Theme").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_tab_view_selector").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_tab_view_grid").performClick()
        composeRule.waitForIdle()
        assertEquals(app.focal.design.TabSwitcherViewMode.GRID, latestSettings.tabSwitcherViewMode)
        composeRule.onNodeWithTag("settings_tab_view_stack").performClick()
        composeRule.waitForIdle()
        assertEquals(app.focal.design.TabSwitcherViewMode.STACK, latestSettings.tabSwitcherViewMode)
        composeRule.onNodeWithText("Hide Bar on Scroll").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Open Links in Apps").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Auto-Tidy by Category").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("24h · Kept 30d").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("auto_tidy_space_row_reading").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("reading" to false), toggledSpaces)
        composeRule.onNodeWithText("Kept open").performScrollTo().assertIsDisplayed()
        val appearanceSnap = composeRule.captureSnapshotPng("20_settings_appearance_tab_tidying.png")
        assertTrue(appearanceSnap.length() > 1_000L)

        // Back to Root hub -> Navigate into AI hub & verify Engine / Connections / Privacy sub-pages
        composeRule.onNodeWithTag("settings_subpage_back").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_row_ai").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_settings_row_engine").assertIsDisplayed()
        composeRule.onNodeWithTag("ai_settings_row_connections").assertIsDisplayed()
        composeRule.onNodeWithTag("ai_settings_row_privacy").assertIsDisplayed()
        val aiSnap = composeRule.captureSnapshotPng("21_settings_ai_subpage.png")
        assertTrue(aiSnap.length() > 1_000L)

        // AI -> Engine sub-page
        composeRule.onNodeWithTag("ai_settings_row_engine").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Cloud (Free)").assertIsDisplayed()
        composeRule.onNodeWithText("Gemma 4 31B").assertIsDisplayed()
        composeRule.onNodeWithTag("ai_gemini_reserve_deep_toggle").assertIsDisplayed()
        val aiEngineSnap = composeRule.captureSnapshotPng("21a_settings_ai_engine.png")
        assertTrue(aiEngineSnap.length() > 1_000L)
        composeRule.onNodeWithTag("settings_subpage_back").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_settings_row_connections").assertIsDisplayed()

        // AI -> Connections sub-page
        composeRule.onNodeWithTag("ai_settings_row_connections").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Gemini 4 Hydrogen").assertIsDisplayed()
        composeRule.onNodeWithText("Sign in with OpenRouter").assertIsDisplayed()
        val aiConnectionsSnap = composeRule.captureSnapshotPng("21b_settings_ai_connections.png")
        assertTrue(aiConnectionsSnap.length() > 1_000L)
        composeRule.onNodeWithTag("settings_subpage_back").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_settings_row_privacy").assertIsDisplayed()

        // AI -> Privacy sub-page (includes OpenRouter ZDR / safety-retention copy & link)
        composeRule.onNodeWithTag("ai_settings_row_privacy").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Ask before sending private tabs").assertIsDisplayed()
        composeRule.onNodeWithText("Strict ZDR-only", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("ai_openrouter_privacy_button").assertIsDisplayed()
        val aiPrivacySnap = composeRule.captureSnapshotPng("21c_settings_ai_privacy.png")
        assertTrue(aiPrivacySnap.length() > 1_000L)

        // Pop Privacy -> AI hub -> Root hub
        composeRule.onNodeWithTag("settings_subpage_back").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ai_settings_row_engine").assertIsDisplayed()

        // Back to Root hub -> Navigate into Privacy & Security & verify 2-step Clear Browsing Data confirm
        composeRule.onNodeWithTag("settings_subpage_back").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_row_privacy_security").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Global Privacy Control").assertIsDisplayed()
        composeRule.onNodeWithText("Clear Browsing Data").performClick()
        composeRule.waitForIdle()
        assertEquals(0, clearDataCount)
        composeRule.onNodeWithTag("clear_browsing_data_confirm_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, clearDataCount)
    }

    @Test
    fun inAppUpdater_floatingPillAndSettingsProgress_supportUpdateCancelAndAutoCheckToggle() {
        var latestSettings = FocalBrowserSettings()
        var startedCount = 0
        var cancelledCount = 0
        var grantPermissionCount = 0
        var dismissedTag = ""

        var pillState by mutableStateOf<UpdateBannerState>(
            UpdateBannerState.Available(
                tagName = "v0.1.72",
                releaseName = "Focal v0.1.72",
                notes = "Native in-app self-updater + physics tab swiping",
                sizeBytes = 27_000_000L,
            ),
        )

        composeRule.setContent {
            var currentSettings by remember { mutableStateOf(latestSettings) }
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                Box(modifier = Modifier.fillMaxSize()) {
                    GlobalSettingsSheet(
                        settings = currentSettings,
                        appTheme = AppChromeTheme.DARK,
                        currentVersionName = "0.1.71",
                        totalBlockedTrackers = 42L,
                        biometricAvailable = true,
                        updateState = pillState,
                        onUpdateSettings = {
                            currentSettings = it
                            latestSettings = it
                        },
                        onUpdateAppTheme = {},
                        onClearBrowsingData = {},
                        onCheckForUpdates = {},
                        onInstallUpdate = { startedCount++ },
                        onCancelUpdate = { cancelledCount++ },
                        onGrantInstallPermission = { grantPermissionCount++ },
                        onDismiss = {},
                    )
                    FocalUpdateAvailablePill(
                        updateState = pillState,
                        onStartUpdate = { startedCount++ },
                        onCancelUpdate = { cancelledCount++ },
                        onGrantPermission = { grantPermissionCount++ },
                        onDismissPill = { dismissedTag = it },
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }
            }
        }

        composeRule.waitForIdle()
        // Open About sub-page inside Settings so update details & progress are visible alongside floating pill
        composeRule.onNodeWithTag("settings_row_about").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("floating_update_pill").assertIsDisplayed()
        composeRule.onNodeWithText("Focal v0.1.72 ready").assertIsDisplayed()
        composeRule.onNodeWithText("Update").performClick()
        composeRule.waitForIdle()
        assertEquals(1, startedCount)

        // Transition to active streaming download progress & cancel
        pillState = UpdateBannerState.Downloading(
            tagName = "v0.1.72",
            progress = 0.56f,
            downloadedBytes = 15_120_000L,
            totalBytes = 27_000_000L,
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Updating v0.1.72 · 56%").assertIsDisplayed()
        val snap = composeRule.captureSnapshotPng("17_in_app_update_progress.png")
        assertTrue(snap.length() > 1_000L)

        composeRule.onNodeWithContentDescription("Cancel update").performClick()
        composeRule.waitForIdle()
        assertEquals(1, cancelledCount)

        // Transition to unknown-sources permission prompt
        pillState = UpdateBannerState.PermissionRequired(tagName = "v0.1.72")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Allow").performClick()
        composeRule.waitForIdle()
        assertEquals(1, grantPermissionCount)

        composeRule.onNodeWithContentDescription("Dismiss update notice").performClick()
        composeRule.waitForIdle()
        assertEquals("v0.1.72", dismissedTag)

        // Toggle Auto-Check for Updates switch off in About sub-page
        composeRule.onNodeWithText("Auto-Check for Updates").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertFalse(latestSettings.autoCheckUpdatesEnabled)

        // Verify UpToDate combines version number, "Up to date", and "Check Again" onto one row
        pillState = UpdateBannerState.UpToDate(currentVersion = "0.1.72")
        composeRule.waitForIdle()
        val upToDateSnap = composeRule.captureSnapshotPng("17b_settings_up_to_date.png")
        assertTrue(upToDateSnap.length() > 1_000L)
        composeRule.onNodeWithText("Up to date").assertIsDisplayed()
        composeRule.onNodeWithText("Check Again").assertIsDisplayed()
        val versionBounds = composeRule
            .onNodeWithText("Focal v0.1.71", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val upToDateBounds = composeRule
            .onNodeWithText("Up to date", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val checkAgainBounds = composeRule
            .onNodeWithText("Check Again", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(
            "Expected Focal version and 'Up to date' to share a single line (versionCenterY=${versionBounds.center.y}, upToDateCenterY=${upToDateBounds.center.y})",
            kotlin.math.abs(versionBounds.center.y - upToDateBounds.center.y) < 8f,
        )
        assertTrue(
            "Expected Focal version and 'Check Again' pill to share a single header row (versionCenterY=${versionBounds.center.y}, checkAgainCenterY=${checkAgainBounds.center.y})",
            kotlin.math.abs(versionBounds.center.y - checkAgainBounds.center.y) < 48f,
        )
    }

    @Test
    fun tabSwitcher_categoryAutoTidyToggleAndTidied30DayCaption() {
        val now = 1_760_000_000_000L
        val toggled = mutableListOf<Pair<String, Boolean>>()
        val archived = persistentListOf(
            TabMetadataEntity(
                id = "arch-1",
                spaceId = "personal",
                url = "https://developer.android.com",
                domain = "developer.android.com",
                title = "Android Developers",
                lastActiveEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS * 2,
                createdAtEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS * 2,
                isArchived = true,
                archivedAtEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS,
            ),
        )
        val active = persistentListOf(
            TabMetadataEntity(
                id = "t-read-1",
                spaceId = "reading",
                url = "https://lwn.net",
                domain = "lwn.net",
                title = "Kernel Notes",
                lastActiveEpochMs = now - 3_600_000L,
                createdAtEpochMs = now - 3_600_000L,
            ),
        )

        composeRule.setContent {
            var spaces by remember {
                mutableStateOf(
                    listOf(
                        SpaceEntity("personal", "Personal", "#F4725E", 0, now, autoTidyEnabled = true),
                        SpaceEntity("reading", "Reading", "#4ADE80", 1, now, autoTidyEnabled = true),
                    ).toImmutableList(),
                )
            }
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                TabSwitcherSheet(
                    activeTabs = active,
                    archivedTabs = archived,
                    selectedTabId = "t-read-1",
                    spaces = spaces,
                    activeSpaceId = "reading",
                    tabCountBySpace = persistentMapOf("reading" to 1),
                    isPrivateAperture = false,
                    nowEpochMs = now,
                    onToggleSpaceAutoTidy = { spaceId, enabled ->
                        toggled += spaceId to enabled
                        spaces = spaces.map { sp ->
                            if (sp.id == spaceId) sp.copy(autoTidyEnabled = enabled) else sp
                        }.toImmutableList()
                    },
                    onSelectTab = {},
                    onCloseTab = {},
                    onRestoreArchivedTab = {},
                    onNewSearch = {},
                    onDone = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tab_switcher_auto_tidy_toggle").assertIsDisplayed()
        composeRule.onNodeWithText("Auto-tidy on").assertDoesNotExist()
        composeRule.onNodeWithTag("tab_switcher_auto_tidy_toggle").performClick()
        composeRule.waitForIdle()

        assertEquals(listOf("reading" to false), toggled)
        composeRule.onNodeWithText("Auto-tidy off").assertIsDisplayed()
        composeRule.onNodeWithText("Kept").assertIsDisplayed()

        // Flashed label auto-collapses smoothly back to compact icon-only pill
        composeRule.mainClock.advanceTimeBy(2_000L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Auto-tidy off").assertDoesNotExist()

        composeRule.onNodeWithText("Tidied (1)").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tidied after 24h · Kept for 30 days").assertIsDisplayed()
        composeRule.onNodeWithText("Clear all").assertIsDisplayed()
    }

    @Test
    fun tabSwitcher_emptyPrivatePage_keepsTapsFromThePageBehind() {
        var pageTaps = 0
        composeRule.setContent {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().clickable { pageTaps++ })
                FocalTheme(darkGlass = true, isPrivateAperture = true) {
                    TabSwitcherSheet(
                        activeTabs = persistentListOf(),
                        archivedTabs = persistentListOf(),
                        selectedTabId = null,
                        spaces = persistentListOf(SpaceEntity("personal", "Personal", "#F4725E", 0, 0L)),
                        activeSpaceId = "personal",
                        tabCountBySpace = persistentMapOf(),
                        isPrivateAperture = true,
                        nowEpochMs = 0L,
                        onSelectTab = {},
                        onCloseTab = {},
                        onRestoreArchivedTab = {},
                        onNewSearch = {},
                        onDone = {},
                    )
                }
            }
        }
        composeRule.onNodeWithText("No Private Tabs").performTouchInput { click() }
        composeRule.waitForIdle()
        assertEquals(0, pageTaps)
    }

    @Test
    fun tabSwitcher_tidiedTabsTray_supportsSingleRemoveAndTwoStepClearAll() {
        val now = 1_763_400_000_000L
        val deletedIds = mutableListOf<String>()
        var clearedAllCount = 0
        val spaces = persistentListOf(
            SpaceEntity("personal", "Personal", "#F4725E", 0, now, autoTidyEnabled = true),
            SpaceEntity("work", "Work", "#94A3B8", 1, now, autoTidyEnabled = true),
            SpaceEntity("reading", "Reading", "#4ADE80", 2, now, autoTidyEnabled = true),
        )
        val active = persistentListOf(
            TabMetadataEntity(
                id = "t-active-1",
                spaceId = "personal",
                url = "https://github.com/oupadhyay/focal",
                domain = "github.com",
                title = "Focal Browser",
                lastActiveEpochMs = now,
                createdAtEpochMs = now,
            ),
        )
        val initialArchived = listOf(
            TabMetadataEntity(
                id = "arch-1",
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
                id = "arch-2",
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
                id = "arch-3",
                spaceId = "personal",
                url = "https://github.com/oupadhyay/focal/pull/12",
                domain = "github.com",
                title = "Fix bottom viewport clearance for fixed web chrome",
                lastActiveEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS * 2,
                createdAtEpochMs = now - TabMetadataEntity.AUTO_ARCHIVE_WINDOW_MS * 2,
                isArchived = true,
                archivedAtEpochMs = now - 10_800_000L,
            ),
        )

        composeRule.setContent {
            var archived by remember { mutableStateOf(initialArchived.toImmutableList()) }
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                TabSwitcherSheet(
                    activeTabs = active,
                    archivedTabs = archived,
                    selectedTabId = "t-active-1",
                    spaces = spaces,
                    activeSpaceId = "personal",
                    tabCountBySpace = persistentMapOf("personal" to 3, "reading" to 5),
                    isPrivateAperture = false,
                    nowEpochMs = now,
                    onToggleSpaceAutoTidy = { _, _ -> },
                    onSelectTab = {},
                    onCloseTab = {},
                    onRestoreArchivedTab = {},
                    onDeleteArchivedTab = { id ->
                        deletedIds += id
                        archived = archived.filterNot { it.id == id }.toImmutableList()
                    },
                    onClearAllArchivedTabs = {
                        clearedAllCount += 1
                        archived = persistentListOf()
                    },
                    onNewSearch = {},
                    onDone = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tidied (3)").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tidied after 24h · Kept for 30 days").assertIsDisplayed()
        composeRule.onNodeWithText("Clear all").assertIsDisplayed()

        val tidiedSnap = composeRule.captureSnapshotPng("23_tab_switcher_tidied_clear.png")
        assertTrue(tidiedSnap.length() > 1_000L)

        // Remove a single tidied tab via per-row × button
        composeRule.onNodeWithTag("tab_switcher_delete_tidied_arch-1").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("arch-1"), deletedIds)
        composeRule.onNodeWithText("Tidied (2)").assertIsDisplayed()

        // First tap on "Clear all" arms 2-step inline confirmation without wiping yet
        composeRule.onNodeWithTag("tab_switcher_clear_all_tidied").performClick()
        composeRule.waitForIdle()
        assertEquals(0, clearedAllCount)
        composeRule.onNodeWithText("Confirm clear").assertIsDisplayed()

        // Second tap confirms and clears all remaining tidied tabs immediately
        composeRule.onNodeWithTag("tab_switcher_clear_all_tidied").performClick()
        composeRule.waitForIdle()
        assertEquals(1, clearedAllCount)
        composeRule.onNodeWithText("Tidied after 24h · Kept for 30 days").assertDoesNotExist()
    }

    @Test
    fun tabSwitcher_displaysUndoCloseTabPill_andRestoresTabOnTap() {
        var undoTapped = false
        val now = System.currentTimeMillis()
        val spaces = persistentListOf(
            SpaceEntity("personal", "Personal", "#F4725E", 0, now),
            SpaceEntity("work", "Work", "#94A3B8", 1, now),
        )
        val activeTabs = persistentListOf(
            TabMetadataEntity(
                id = "tab-1",
                spaceId = "personal",
                url = "https://github.com/oupadhyay/focal",
                domain = "github.com",
                title = "Focal Browser",
                lastActiveEpochMs = now,
                createdAtEpochMs = now,
            ),
        )

        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                TabSwitcherSheet(
                    activeTabs = activeTabs,
                    archivedTabs = persistentListOf(),
                    selectedTabId = "tab-1",
                    spaces = spaces,
                    activeSpaceId = "personal",
                    tabCountBySpace = persistentMapOf("personal" to 1, "work" to 0),
                    onSelectTab = {},
                    onCloseTab = {},
                    onRestoreArchivedTab = {},
                    onNewSearch = {},
                    onDone = {},
                    lastClosedTabTitle = "Ars Technica",
                    onUndoCloseTab = { undoTapped = true },
                    onDismissUndoCloseTab = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Undo").assertIsDisplayed()
        val snap = composeRule.captureSnapshotPng("15_tab_switcher_undo_pill.png")
        assertTrue(snap.length() > 1_000L)

        composeRule.onNodeWithText("Undo").performClick()
        composeRule.waitForIdle()
        assertTrue(undoTapped)
    }

    @Test
    fun sitePermissionPromptSheet_rendersOriginAndResources_andDispatchesDecision() {
        var decision: Boolean? = null

        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                SitePermissionPromptSheet(
                    origin = "meet.example.com",
                    resources = listOf("Camera", "Microphone"),
                    onAllow = { decision = true },
                    onDeny = { decision = false },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Allow Camera & Microphone?").assertIsDisplayed()
        composeRule.onNodeWithText("meet.example.com").assertIsDisplayed()
        val snap = composeRule.captureSnapshotPng("16_site_permission_prompt.png")
        assertTrue(snap.length() > 1_000L)

        composeRule.onNodeWithText("Allow").performClick()
        composeRule.waitForIdle()
        assertEquals(true, decision)
    }

    @Test
    fun searchSheet_inlineSearchEngineSwitcher_selectsGoogleAiAndBuildsUdm50Url() {
        var navigatedUrl: String? = null
        var openedGlobalSettings = false

        composeRule.setContent {
            var settings by remember { mutableStateOf(FocalBrowserSettings()) }
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                SearchSheet(
                    initialQuery = "",
                    isPrivateAperture = false,
                    onTogglePrivateAperture = {},
                    onNavigateToUrl = { url, _ -> navigatedUrl = url },
                    onDismiss = {},
                    browserSettings = settings,
                    onSelectSearchEngine = { preset ->
                        settings = settings.copy(searchEngine = preset)
                    },
                    onOpenGlobalSettings = { openedGlobalSettings = true },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("search_engine_switcher_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("search_engine_picker_strip").assertIsDisplayed()
        composeRule.onNodeWithText("Default Search Engine").assertIsDisplayed()
        composeRule.onNodeWithText("DuckDuckGo").assertIsDisplayed()
        composeRule.onNodeWithText("Google").assertIsDisplayed()
        composeRule.onNodeWithText("Google AI").assertIsDisplayed()
        composeRule.onNodeWithText("Kagi").assertIsDisplayed()
        composeRule.onNodeWithText("Brave").assertIsDisplayed()
        composeRule.onNodeWithText("Perplexity").assertIsDisplayed()
        composeRule.onNodeWithText("Custom").assertIsDisplayed()

        val pickerSnap = composeRule.captureSnapshotPng("09b_search_engine_picker.png")
        assertTrue(pickerSnap.length() > 1_000L)

        composeRule.onNodeWithText("Google AI").performClick()
        composeRule.waitForIdle()

        composeRule.onNode(hasSetTextAction()).performTextInput("pepto bismol")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Go").performClick()
        composeRule.waitForIdle()

        assertEquals("https://www.google.com/search?udm=50&q=pepto+bismol", navigatedUrl)
        assertEquals(false, openedGlobalSettings)
    }

    @Test
    fun browserViewport_loadedWebPage_reservesBottomClearanceAboveFloatingDock() {
        val fakeSession = FakeLoadedEngineSession(
            url = "https://www.google.com/search?udm=50&q=ai+mode",
            domain = "google.com",
            title = "Google AI Mode",
        )
        var barHiddenState by mutableStateOf(false)

        composeRule.setContent {
            val pinch = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
            val pinchY = remember { androidx.compose.runtime.mutableFloatStateOf(0.5f) }
            val backProg = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
            val scrollHide = remember { androidx.compose.runtime.mutableFloatStateOf(if (barHiddenState) 1f else 0f) }

            FocalTheme(darkGlass = true, isPrivateAperture = true) {
                app.focal.feature.browser.BrowserViewportScreen(
                    activeSession = fakeSession,
                    tabCount = 1,
                    isPrivateAperture = true,
                    adaptiveBottomBarDarkGlass = true,
                    adaptiveSurfaceColor = androidx.compose.ui.graphics.Color(0xFF1F1F23),
                    continuityHandoff = null,
                    mediaMiniPlayerInfo = null,
                    pinchProgressState = pinch,
                    pinchCenterYState = pinchY,
                    predictiveBackProgressState = backProg,
                    bottomBarScrollHideFraction = scrollHide,
                    fullHideBottomBarOnScroll = true,
                    isBottomBarHidden = barHiddenState,
                    onOpenSearchSheet = {},
                    onOpenTabSwitcher = {},
                    onCloseCurrentTab = {},
                    onOpenNewPrivateTab = {},
                    onStepToAdjacentTab = {},
                    onOpenPageMenu = {},
                    onOpenReaderMode = {},
                    onPinchSnapSummarize = {},
                    onPinchSnapCancelled = {},
                    onOpenContinuityHandoff = {},
                    onToggleMediaPlayPause = {},
                    onCycleMediaPlaybackRate = {},
                    onEnterPictureInPicture = {},
                )
            }
        }

        composeRule.waitForIdle()
        val dockedViewportBounds = composeRule.onNodeWithTag("web_engine_viewport_host")
            .fetchSemanticsNode().boundsInRoot
        val bottomBarTabsBounds = composeRule.onNodeWithContentDescription("Open Tabs")
            .fetchSemanticsNode().boundsInRoot

        assertTrue(
            "WebView bottom (${dockedViewportBounds.bottom}) must sit strictly above floating bottom bar top (${bottomBarTabsBounds.top}) so Google AI Mode composer is never covered",
            dockedViewportBounds.bottom <= bottomBarTabsBounds.top + 1f,
        )

        // When scrolled down and fullHideBottomBarOnScroll hides the bar, WebView expands down cleanly
        barHiddenState = true
        composeRule.waitForIdle()
        val expandedViewportBounds = composeRule.onNodeWithTag("web_engine_viewport_host")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "WebView bottom should expand down when bottom bar is hidden (${expandedViewportBounds.bottom} > ${dockedViewportBounds.bottom})",
            expandedViewportBounds.bottom > dockedViewportBounds.bottom + 100f,
        )
    }

    @Test
    fun tabSwitcherSheet_fastHorizontalFling_glidesAcrossMultipleTabsWithPhysics() {
        val now = System.currentTimeMillis()
        val spaces = persistentListOf(
            SpaceEntity("personal", "Personal", "#F4725E", 0, now),
        )
        // activeTabs are newest-first; deckTabs reverses them so tab-0 sits on the far right (index 6)
        val activeTabs = (0..6).map { idx ->
            TabMetadataEntity(
                id = "tab-$idx",
                spaceId = "personal",
                url = "https://site$idx.example.com",
                domain = "site$idx.example.com",
                title = "Tab Number $idx",
                lastActiveEpochMs = now - idx * 60_000L,
                createdAtEpochMs = now - idx * 60_000L,
            )
        }.toImmutableList()

        var selectedTabIdResult: String? = null
        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                TabSwitcherSheet(
                    activeTabs = activeTabs,
                    archivedTabs = persistentListOf(),
                    selectedTabId = "tab-0",
                    spaces = spaces,
                    activeSpaceId = "personal",
                    tabCountBySpace = persistentMapOf("personal" to activeTabs.size),
                    onSelectTab = { selectedTabIdResult = it },
                    onCloseTab = {},
                    onRestoreArchivedTab = {},
                    onNewSearch = {},
                    onDone = {},
                )
            }
        }

        composeRule.waitForIdle()
        // Starting on tab-0 (rightmost card, deckIndex = 6); swipe right rapidly to fling left across multiple cards
        composeRule.onNodeWithTag("front_tab_card").performTouchInput {
            swipeRight(
                startX = width * 0.12f,
                endX = width * 0.96f,
                durationMillis = 70L,
            )
        }
        composeRule.waitForIdle()

        // Tap whichever front card we landed on and verify we moved at least 2 tabs (not clamped to 1!)
        composeRule.onNodeWithTag("front_tab_card").performClick()
        composeRule.waitForIdle()

        val landedIdx = selectedTabIdResult?.removePrefix("tab-")?.toIntOrNull() ?: -1
        assertTrue(
            "Expected fast physics fling to glide >= 2 tabs from tab-0, but landed on $selectedTabIdResult",
            landedIdx >= 2,
        )
    }

    @Test
    fun pullToRefreshPuck_rendersArmedAndRefreshingStatesCleanly() {
        val progressState = androidx.compose.runtime.mutableFloatStateOf(0f)
        var refreshing by mutableStateOf(false)

        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(FocalTheme.colors.canvasBackground),
                ) {
                    FocalPullToRefreshPuck(
                        pullProgressState = progressState,
                        isRefreshing = refreshing,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }
            }
        }

        // Idle: puck is completely hidden (zero overhead)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pull_to_refresh_puck").assertDoesNotExist()

        // Armed (>= 1.0f): puck is visible & snaps to active contrast pill
        progressState.floatValue = 1.05f
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pull_to_refresh_puck").assertIsDisplayed()
        val snap = composeRule.captureSnapshotPng("18_pull_to_refresh_puck.png")
        assertTrue(snap.length() > 1_000L)

        // Refreshing hold state
        refreshing = true
        progressState.floatValue = 0.56f
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pull_to_refresh_puck").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Refreshing page").assertIsDisplayed()
    }

    @Test
    fun externalAppPromptSheet_rendersPlayStoreHandoffAndAlwaysToggleCleanly() {
        var openedRememberAlways: Boolean? = null
        var stayClicks = 0

        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                ExternalAppPromptSheet(
                    appName = "Google Play Store",
                    displayUrl = "play.google.com/store/apps/details?id=org.cris.aikyam",
                    isPrivateAperture = false,
                    canRememberAlways = true,
                    onOpenApp = { rememberAlways -> openedRememberAlways = rememberAlways },
                    onStayInBrowser = { stayClicks += 1 },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("external_app_prompt_sheet").assertIsDisplayed()
        composeRule.onNodeWithText("Open in Google Play Store?").assertIsDisplayed()
        composeRule.onNodeWithText("play.google.com/store/apps/details?id=org.cris.aikyam").assertIsDisplayed()
        composeRule.onNodeWithText("Always open links in apps (all sites)").assertIsDisplayed()
        composeRule.onNodeWithText("Stay in Focal").assertIsDisplayed()
        composeRule.onNodeWithText("Open").assertIsDisplayed()

        val snap = composeRule.captureSnapshotPng("19_external_app_prompt_sheet.png")
        assertTrue(snap.length() > 1_000L)

        composeRule.onNodeWithText("Always open links in apps (all sites)").performClick()
        composeRule.onNodeWithText("Open").performClick()
        composeRule.waitForIdle()
        assertEquals(true, openedRememberAlways)

        composeRule.onNodeWithText("Stay in Focal").performClick()
        composeRule.waitForIdle()
        assertEquals(1, stayClicks)
    }

    @Test
    fun pageAssistantSheet_rendersCloudSummaryFollowUpsCitationPeekAndPrivateConsent() {
        var jumpedParaId = -1
        var askedQuestion = ""
        var consentedOnce = false
        var deepAnalysisRuns = 0
        var oneOffDeepToggles = 0

        var sheetState by mutableStateOf(
            PageAssistantUiState(
                pageTitle = "Statement on NIST structured-lattice PQC standards",
                pageDomain = "cirg.org",
                paragraphCount = 24,
                engineLabel = "Gemma 4 31B · Free",
                isCloud = true,
                canRunDeepAnalysis = true,
                geminiUsageToday = 3,
                geminiDailyLimitHint = 20,
                canToggleOneOffHydrogenFollowUp = true,
                phase = PageAssistantUiState.Phase.READY,
                cloudSummary = ParsedAssistantResponse(
                    blocks = listOf(
                        AssistantBlock(
                            kind = AssistantBlock.Kind.TLDR,
                            text = "CIRG advises pairing NIST lattice standards with hybrid deployments and backup schemes.",
                            citations = listOf(1),
                        ),
                        AssistantBlock(AssistantBlock.Kind.HEADING, "Key points"),
                        AssistantBlock(
                            kind = AssistantBlock.Kind.BULLET,
                            text = "Structured-lattice assumptions remain relatively young compared to classical schemes.",
                            citations = listOf(3),
                        ),
                    ),
                    suggestedQuestions = listOf("Which backup algorithms are suggested?"),
                ),
                turns = listOf(
                    AssistantTurnUi(
                        id = 1,
                        question = "What is the main recommendation?",
                        response = ParsedAssistantResponse(
                            blocks = listOf(
                                AssistantBlock(
                                    kind = AssistantBlock.Kind.PARAGRAPH,
                                    text = "Deploy hybrid key exchange rather than replacing classical primitives outright.",
                                    citations = listOf(5),
                                ),
                            ),
                            suggestedQuestions = emptyList(),
                        ),
                    ),
                ),
                suggestedQuestions = listOf("Which backup algorithms are suggested?"),
                canAskFollowUp = true,
                hasConnectedProvider = true,
            ),
        )

        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                PageAssistantSheet(
                    state = sheetState,
                    onJumpToParagraph = { paraId ->
                        jumpedParaId = paraId
                        sheetState = sheetState.copy(isCollapsedForCitation = true, activeCitationParaId = paraId)
                    },
                    onRestoreFromCitation = {
                        sheetState = sheetState.copy(isCollapsedForCitation = false)
                    },
                    onAskFollowUp = { askedQuestion = it },
                    onRetry = {},
                    onRetryTurn = {},
                    onUseOnDevice = {},
                    onConsentPrivateCloudOnce = { consentedOnce = true },
                    onDeclinePrivateCloud = {},
                    onOpenAiSettings = {},
                    onOpenOpenRouterPrivacy = {},
                    onDismissConnectPrompt = {},
                    onRunDeepAnalysis = { deepAnalysisRuns += 1 },
                    onToggleOneOffHydrogenFollowUp = {
                        oneOffDeepToggles += 1
                        sheetState = sheetState.copy(
                            useHydrogenForNextFollowUp = !sheetState.useHydrogenForNextFollowUp,
                        )
                    },
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        val assistantSnap = composeRule.captureSnapshotPng("22_page_assistant_cloud_qa.png")
        assertTrue(assistantSnap.length() > 1_000L)
        composeRule.onNodeWithTag("page_assistant_sheet").assertIsDisplayed()
        composeRule.onNodeWithText("Gemma 4 31B · Free").assertIsDisplayed()
        composeRule.onNodeWithText("TL;DR").assertIsDisplayed()
        composeRule.onNodeWithText("What is the main recommendation?").assertIsDisplayed()

        // Verify one-off Hydrogen Deep Analysis card & 1x Deep follow-up toggle
        composeRule.onNodeWithTag("assistant_deep_analysis_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("One-off deeper reasoning · 3/20 today").assertIsDisplayed()
        composeRule.onNodeWithTag("assistant_deep_analysis_button").performClick()
        composeRule.onNodeWithTag("assistant_followup_hydrogen_toggle").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, deepAnalysisRuns)
        assertEquals(1, oneOffDeepToggles)
        assertTrue(sheetState.useHydrogenForNextFollowUp)

        // Tapping §2 citation collapses to peek bar without losing the conversation
        composeRule.onNodeWithText("§2").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(1, jumpedParaId)
        composeRule.onNodeWithTag("assistant_citation_peek_bar").assertIsDisplayed()
        composeRule.onNodeWithText("Back to summary").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("page_assistant_sheet").assertIsDisplayed()

        // Tapping suggested follow-up chip submits question
        composeRule.onNodeWithText("Which backup algorithms are suggested?").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals("Which backup algorithms are suggested?", askedQuestion)

        // Verify private-tab one-tap consent card
        sheetState = sheetState.copy(privateConsentProviderLabel = "Gemini 4 Hydrogen · Deep analysis")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("assistant_private_send_once").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertTrue(consentedOnce)
    }

    @Test
    fun openInAppSmartPillAndPageMenuRow_invokeExternalAppHandoffCleanly() {
        var pillClicks = 0
        var menuClicks = 0

        composeRule.setContent {
            var showMenu by remember { mutableStateOf(false) }
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                if (!showMenu) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        app.focal.feature.browser.SmartContextualPillsRow(
                            visible = true,
                            showReaderPill = false,
                            showTranslatePill = false,
                            onOpenReader = {},
                            onTriggerTranslate = {},
                            openInAppLabel = "Open in Play Store",
                            onOpenInApp = {
                                pillClicks += 1
                                showMenu = true
                            },
                            modifier = Modifier.align(Alignment.BottomEnd),
                        )
                    }
                } else {
                    PageMenuAndSiteOverridesSheet(
                        domain = "play.google.com",
                        fullUrl = "https://play.google.com/store/apps/details?id=org.cris.aikyam",
                        canGoBack = false,
                        canGoForward = false,
                        blockedCountInTab = 0L,
                        overrides = OriginOverrides(origin = "play.google.com"),
                        onGoBack = {},
                        onGoForward = {},
                        onReload = {},
                        onCopyCleanLink = {},
                        onShareCleanLink = {},
                        onSaveBookmark = {},
                        onOpenReaderMode = {},
                        openInAppLabel = "Open in Google Play Store",
                        onOpenInApp = { menuClicks += 1 },
                        onUpdateSiteOverrides = {},
                        onDismiss = {},
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("smart_pill_open_in_app").assertIsDisplayed()
        composeRule.onNodeWithText("Open in Play Store").assertIsDisplayed()
        composeRule.onNodeWithTag("smart_pill_open_in_app").performClick()
        composeRule.waitForIdle()
        assertEquals(1, pillClicks)

        composeRule.onNodeWithText("Open in Google Play Store").assertIsDisplayed()
        composeRule.onNodeWithText("Open in Google Play Store").performClick()
        composeRule.waitForIdle()
        assertEquals(1, menuClicks)
    }

    @Test
    fun historyDao_observeMatchingHistory_queriesBeyondRecent200AndEscapesLikeWildcards() = kotlinx.coroutines.runBlocking {
        val db = androidx.room.Room.inMemoryDatabaseBuilder(
            composeRule.activity.applicationContext,
            app.focal.database.FocalDatabase::class.java,
        ).allowMainThreadQueries().build()
        try {
            val dao = db.historyDao()
            val baseTime = 1_700_000_000_000L
            // Insert 205 rows so row 0 is outside the 200-row recent window
            dao.recordHistoryVisit(
                url = "https://archive.example.org/ancient-needle",
                domain = "archive.example.org",
                title = "Ancient Needle Beyond 200",
                visitedAtEpochMs = baseTime,
            )
            dao.recordHistoryVisit(
                url = "https://shop.example.org/promo",
                domain = "shop.example.org",
                title = "Save 50%_off today",
                visitedAtEpochMs = baseTime + 1_000L,
            )
            for (i in 2..204) {
                dao.recordHistoryVisit(
                    url = "https://recent$i.example.com/page",
                    domain = "recent$i.example.com",
                    title = "Recent Page $i",
                    visitedAtEpochMs = baseTime + i * 1_000L,
                )
            }

            val recent = dao.observeRecentHistory(limit = 200).first()
            assertEquals(200, recent.size)
            assertFalse(
                "Row 0 should not be in the top-200 recent slice",
                recent.any { it.url == "https://archive.example.org/ancient-needle" },
            )

            // Full-table SQLite query finds the older row beyond 200
            val foundNeedle = dao.observeMatchingHistory(
                app.focal.database.escapeSqlLikePattern("ancient-needle"),
                limit = 200,
            ).first()
            assertEquals(1, foundNeedle.size)
            assertEquals("Ancient Needle Beyond 200", foundNeedle.single().title)

            // Wildcard characters % and _ must match literally rather than matching every row
            val literalWildcard = dao.observeMatchingHistory(
                app.focal.database.escapeSqlLikePattern("50%_off"),
                limit = 200,
            ).first()
            assertEquals(1, literalWildcard.size)
            assertEquals("Save 50%_off today", literalWildcard.single().title)

            val nonMatchingWildcard = dao.observeMatchingHistory(
                app.focal.database.escapeSqlLikePattern("___"),
                limit = 200,
            ).first()
            assertTrue("Escaped underscores must not match ordinary titles", nonMatchingWildcard.isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun historySheet_controlledSearch_keepsSearchInputVisibleWhenQueryHasZeroMatches() {
        var query by mutableStateOf("nonexistent-site")

        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                HistorySheet(
                    entries = persistentListOf(),
                    searchQuery = query,
                    onSearchQueryChange = { query = it },
                    hasAnyHistory = true,
                    onOpenUrl = {},
                    onDeleteEntry = {},
                    onClearAllHistory = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("history_search_input").assertIsDisplayed()
        composeRule.onNodeWithText("No matching history").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Clear search").performClick()
        composeRule.waitForIdle()
        assertEquals("", query)
    }

    @Test
    fun focalBottomBar_loadProgressHairlineDoesNotShiftDomain_andScrubMirrorsInRtl() {
        var isLoadingState by mutableStateOf(false)
        var loadProgressState by mutableStateOf(0)
        val rtlSteps = mutableListOf<Int>()

        composeRule.setContent {
            val scrubOffset = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Rtl,
            ) {
                FocalTheme(darkGlass = true, isPrivateAperture = false) {
                    app.focal.feature.browser.FocalBottomBar(
                        domainOrHint = "arstechnica.com",
                        pageUrl = "https://arstechnica.com",
                        isHttps = true,
                        isLoading = isLoadingState,
                        loadProgress = loadProgressState,
                        tabCount = 4,
                        isPrivateAperture = false,
                        scrubOffsetPxState = scrubOffset,
                        onTapCenterSearch = {},
                        onOpenTabSwitcher = {},
                        onCloseCurrentTab = {},
                        onOpenNewPrivateTab = {},
                        onStepToAdjacentTab = { rtlSteps += it },
                        onOpenPageMenu = {},
                    )
                }
            }
        }

        composeRule.waitForIdle()
        val idleBounds = composeRule.onNodeWithText("arstechnica.com", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot

        isLoadingState = true
        loadProgressState = 48
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("load_progress_hairline", useUnmergedTree = true).assertIsDisplayed()
        val loadingBounds = composeRule.onNodeWithText("arstechnica.com", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot

        assertTrue(
            "Domain text must not shift vertically when LoadProgressHairline appears (idle=${idleBounds.top}, loading=${loadingBounds.top})",
            kotlin.math.abs(idleBounds.top - loadingBounds.top) <= 0.5f &&
                kotlin.math.abs(idleBounds.bottom - loadingBounds.bottom) <= 0.5f,
        )

        // In RTL, dragging right advances to the next tab (+1), mirroring LTR's -1
        composeRule.onNodeWithTag("bottom_bar_center_pill").performTouchInput {
            swipeRight(
                startX = width * 0.15f,
                endX = width * 0.90f,
                durationMillis = 120L,
            )
        }
        composeRule.waitForIdle()
        assertTrue("Expected positive step delta when swiping right in RTL, got $rtlSteps", rtlSteps.any { it > 0 })
    }

    @Test
    fun focalBottomBar_longPressOffersPaste_andATapStillOpensSearch() {
        val clipboard = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSystemService(android.content.ClipboardManager::class.java)
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("text", "focal browser"))
        var searches = 0
        val steps = mutableListOf<Int>()
        val pasted = mutableListOf<String>()
        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                app.focal.feature.browser.FocalBottomBar(
                    domainOrHint = "arstechnica.com",
                    isHttps = true,
                    isLoading = false,
                    tabCount = 4,
                    isPrivateAperture = false,
                    scrubOffsetPxState = remember { androidx.compose.runtime.mutableFloatStateOf(0f) },
                    onTapCenterSearch = { searches++ },
                    onPasteText = { pasted += it },
                    onOpenTabSwitcher = {},
                    onCloseCurrentTab = {},
                    onOpenNewPrivateTab = {},
                    onStepToAdjacentTab = { steps += it },
                    onOpenPageMenu = {},
                )
            }
        }
        val pill = composeRule.onNodeWithTag("bottom_bar_center_pill")

        pill.performTouchInput { longClick() }
        composeRule.onNodeWithText("Paste and Search").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("focal browser"), pasted)
        composeRule.onNodeWithText("Paste and Search").assertDoesNotExist()
        assertEquals("A long press must not open search", 0, searches)

        pill.performTouchInput { click() }
        composeRule.waitForIdle()
        assertEquals(1, searches)

        // A slow swipe still changes tabs
        pill.performTouchInput { swipeRight(startX = width * 0.15f, endX = width * 0.90f, durationMillis = 1_200L) }
        composeRule.waitForIdle()
        assertTrue("Expected a tab step, got $steps", steps.isNotEmpty())
        composeRule.onNodeWithText("Paste and Search").assertDoesNotExist()

        // An empty clipboard shows an item that does nothing
        clipboard.clearPrimaryClip()
        pill.performTouchInput { longClick() }
        composeRule.onNodeWithText("Nothing to Paste").assertIsNotEnabled()
    }

    @Test
    fun tabSwitcherSheet_tidiedOverflow_togglesShowAllAndShowLess() {
        val now = System.currentTimeMillis()
        val spaces = persistentListOf(
            SpaceEntity("personal", "Personal", "#F4725E", 0, now),
        )
        val activeTabs = persistentListOf(
            TabMetadataEntity(
                id = "active-1",
                spaceId = "personal",
                url = "https://example.com",
                domain = "example.com",
                title = "Active Tab",
                lastActiveEpochMs = now,
                createdAtEpochMs = now,
            ),
        )
        val tidiedTabs = (1..10).map { idx ->
            TabMetadataEntity(
                id = "tidied-$idx",
                spaceId = "personal",
                url = "https://tidied$idx.example.com",
                domain = "tidied$idx.example.com",
                title = "Tidied Article $idx",
                isArchived = true,
                archivedAtEpochMs = now - idx * 3_600_000L,
                lastActiveEpochMs = now - idx * 3_600_000L,
                createdAtEpochMs = now - idx * 3_600_000L,
            )
        }.toImmutableList()

        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                TabSwitcherSheet(
                    activeTabs = activeTabs,
                    archivedTabs = tidiedTabs,
                    selectedTabId = "active-1",
                    spaces = spaces,
                    activeSpaceId = "personal",
                    tabCountBySpace = persistentMapOf("personal" to 1),
                    onSelectTab = {},
                    onCloseTab = {},
                    onRestoreArchivedTab = {},
                    onNewSearch = {},
                    onDone = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tidied (10)").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("tab_switcher_toggle_all_tidied").assertIsDisplayed()
        composeRule.onNodeWithText("Show all (10)").assertIsDisplayed()
        assertTrue(
            "10th tidied tab should be hidden until Show all is tapped",
            composeRule.onAllNodesWithText("tidied10.example.com — Tidied Article 10").fetchSemanticsNodes().isEmpty(),
        )

        composeRule.onNodeWithTag("tab_switcher_toggle_all_tidied").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Show less").assertIsDisplayed()
        assertTrue(
            "10th tidied tab should be present once Show all is expanded",
            composeRule.onAllNodesWithText("tidied10.example.com — Tidied Article 10").fetchSemanticsNodes().isNotEmpty(),
        )

        composeRule.onNodeWithTag("tab_switcher_toggle_all_tidied").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Show all (10)").assertIsDisplayed()
    }

    @Test
    fun pageMenuAndSiteOverridesSheet_controlledTabState_supportsBackPopFromSiteSettingsToActions() {
        var currentTab by mutableStateOf(app.focal.feature.reader.PageMenuTab.MENU)
        var dismissed = false

        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                PageMenuAndSiteOverridesSheet(
                    domain = "developer.android.com",
                    fullUrl = "https://developer.android.com/jetpack/compose",
                    canGoBack = false,
                    canGoForward = false,
                    blockedCountInTab = 3L,
                    overrides = OriginOverrides(origin = "developer.android.com"),
                    currentTab = currentTab,
                    onTabChange = { currentTab = it },
                    onGoBack = {},
                    onGoForward = {},
                    onReload = {},
                    onCopyCleanLink = {},
                    onShareCleanLink = {},
                    onSaveBookmark = {},
                    onOpenReaderMode = {},
                    onUpdateSiteOverrides = {},
                    onDismiss = { dismissed = true },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Site Settings").performClick()
        composeRule.waitForIdle()
        assertEquals(app.focal.feature.reader.PageMenuTab.SITE_OVERRIDES, currentTab)
        composeRule.onNodeWithText("Block Ads & Trackers").assertIsDisplayed()

        // Predictive Back pops Site Settings -> Actions without dismissing sheet
        currentTab = app.focal.feature.reader.PageMenuTab.MENU
        composeRule.waitForIdle()
        assertFalse(dismissed)
        composeRule.onNodeWithText("Find in Page").assertIsDisplayed()
    }

    @Test
    fun linkPeekSheet_fastDownwardFlingOnDragHandle_dismissesWithoutFullDistance() {
        var dismissed = false
        val adblock = NativeAdblockController()
        val clean = adblock.cleanTrackingUrl("https://arstechnica.com/science/?utm_source=test")

        composeRule.setContent {
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                LinkPeekSheet(
                    rawUrl = "https://arstechnica.com/science/?utm_source=test",
                    cleanedResult = clean,
                    adblockController = adblock,
                    onOpenInBackgroundTab = {},
                    onExpandFullTab = {},
                    onDismiss = { dismissed = true },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("link_peek_drag_handle", useUnmergedTree = true).performTouchInput {
            // Short 65dp downward flick (< 110dp distance threshold) in 40ms (~1625 dp/s > 950 dp/s)
            val travelPx = 65f * density
            swipeDown(
                startY = centerY,
                endY = centerY + travelPx,
                durationMillis = 40L,
            )
        }
        composeRule.waitForIdle()
        assertTrue("Fast downward flick on LinkPeekSheet grabber should dismiss", dismissed)
    }

    @Test
    fun tabSwitcher_swipeUpClose_dismissesFrontCardAndFocusesAdjacentTab() {
        val now = 1_763_400_000_000L
        val spaces = persistentListOf(
            SpaceEntity("personal", "Personal", "#F4725E", 0, now),
            SpaceEntity("work", "Work", "#94A3B8", 1, now),
        )
        val initialTabs = listOf(
            TabMetadataEntity(
                id = "tab-top",
                spaceId = "personal",
                url = "https://diabrowser.com/parallax",
                domain = "diabrowser.com",
                title = "Impossible Translations",
                lastActiveEpochMs = now,
                createdAtEpochMs = now - 10_000L,
            ),
            TabMetadataEntity(
                id = "tab-mid",
                spaceId = "personal",
                url = "https://ugmonk.com/analog",
                domain = "ugmonk.com",
                title = "Analog Daily Focus Kit",
                lastActiveEpochMs = now - 60_000L,
                createdAtEpochMs = now - 70_000L,
            ),
            TabMetadataEntity(
                id = "tab-old",
                spaceId = "personal",
                url = "https://google.com",
                domain = "google.com",
                title = "Google",
                lastActiveEpochMs = now - 120_000L,
                createdAtEpochMs = now - 130_000L,
            ),
        )
        val closedIds = mutableListOf<String>()
        var tappedTabId: String? = null

        composeRule.setContent {
            var tabs by remember { mutableStateOf(initialTabs) }
            var selectedId by remember { mutableStateOf("tab-top") }
            FocalTheme(darkGlass = true) {
                TabSwitcherSheet(
                    activeTabs = tabs.toImmutableList(),
                    archivedTabs = persistentListOf(),
                    selectedTabId = selectedId,
                    spaces = spaces,
                    activeSpaceId = "personal",
                    tabCountBySpace = persistentMapOf("personal" to tabs.size),
                    nowEpochMs = now,
                    onSelectTab = { tappedTabId = it },
                    onCloseTab = { id ->
                        closedIds += id
                        tabs = tabs.filterNot { it.id == id }
                        if (selectedId == id) {
                            selectedId = tabs.firstOrNull()?.id.orEmpty()
                        }
                    },
                    onRestoreArchivedTab = {},
                    onNewSearch = {},
                    onDone = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("front_tab_card").performTouchInput {
            swipeUp(
                startY = height * 0.78f,
                endY = height * 0.08f,
                durationMillis = 120L,
            )
        }
        composeRule.waitForIdle()

        assertEquals(listOf("tab-top"), closedIds)
        composeRule.onAllNodesWithText("Impossible Translations").let { nodes ->
            assertTrue("Closed card must no longer be present in deck", nodes.fetchSemanticsNodes().isEmpty())
        }
        // Tapping the newly focused front card must select the adjacent surviving tab ("tab-mid")
        composeRule.onNodeWithTag("front_tab_card").performClick()
        composeRule.waitForIdle()
        assertEquals("tab-mid", tappedTabId)
    }

    @Test
    fun tabSwitcherSheet_undoRestoredTab_focusesRestoredCard_andAllowsImmediateReclose() {
        val now = 1_763_400_000_000L
        val spaces = persistentListOf(
            SpaceEntity("personal", "Personal", "#F4725E", 0, now),
            SpaceEntity("work", "Work", "#94A3B8", 1, now),
        )
        val initialTabs = listOf(
            TabMetadataEntity(
                id = "tab-espn-v1",
                spaceId = "personal",
                url = "https://www.espn.com/chess/story/game-4",
                domain = "espn.com",
                title = "Sindarov impresses in game 4 draw",
                lastActiveEpochMs = now,
                createdAtEpochMs = now - 5_000L,
                blockedTrackersCount = 6,
            ),
            TabMetadataEntity(
                id = "tab-science",
                spaceId = "personal",
                url = "https://www.science.org/stop-it",
                domain = "science.org",
                title = "Stop It. Just Stop It",
                lastActiveEpochMs = now - 60_000L,
                createdAtEpochMs = now - 120_000L,
            ),
        )

        val closedIds = mutableListOf<String>()
        var tappedTabId: String? = null
        var restoreCounter = 0

        composeRule.setContent {
            var liveTabs by remember { mutableStateOf(initialTabs) }
            var selectedId by remember { mutableStateOf<String?>("tab-espn-v1") }
            var lastClosed by remember { mutableStateOf<TabMetadataEntity?>(null) }

            FocalTheme(darkGlass = true) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(FocalTheme.colors.canvasBackground),
                ) {
                    TabSwitcherSheet(
                        activeTabs = liveTabs.toImmutableList(),
                        archivedTabs = persistentListOf(),
                        selectedTabId = selectedId,
                        spaces = spaces,
                        activeSpaceId = "personal",
                        tabCountBySpace = persistentMapOf("personal" to liveTabs.size),
                        isPrivateAperture = false,
                        nowEpochMs = now,
                        onSelectTab = { tappedTabId = it },
                        onCloseTab = { id ->
                            closedIds += id
                            val closing = liveTabs.firstOrNull { it.id == id }
                            lastClosed = closing
                            liveTabs = liveTabs.filterNot { it.id == id }
                            if (selectedId == id) {
                                selectedId = liveTabs.firstOrNull()?.id
                            }
                        },
                        onRestoreArchivedTab = {},
                        onNewSearch = {},
                        onDone = {},
                        lastClosedTabTitle = lastClosed?.title,
                        onUndoCloseTab = {
                            val rec = lastClosed
                            if (rec != null) {
                                restoreCounter += 1
                                val freshId = "tab-espn-restored-$restoreCounter"
                                val restored = rec.copy(
                                    id = freshId,
                                    lastActiveEpochMs = now + restoreCounter * 1_000L,
                                )
                                lastClosed = null
                                liveTabs = listOf(restored) + liveTabs
                                selectedId = freshId
                            }
                        },
                        onDismissUndoCloseTab = { lastClosed = null },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        // 1. Swipe up to close ESPN
        composeRule.onNodeWithTag("front_tab_card").performTouchInput {
            swipeUp(startY = height * 0.78f, endY = height * 0.08f, durationMillis = 120L)
        }
        composeRule.waitForIdle()
        assertEquals(listOf("tab-espn-v1"), closedIds)

        // 2. Tap Undo inside TabSwitcher -> restored ESPN card MUST become front_tab_card immediately
        composeRule.onNodeWithText("Undo").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("front_tab_card").performClick()
        composeRule.waitForIdle()
        assertEquals(
            "Tapping Undo in TabSwitcher must immediately focus the restored tab card",
            "tab-espn-restored-1",
            tappedTabId,
        )

        // 3. Swipe up again on the restored card -> must close cleanly without snapping back as a zombie
        tappedTabId = null
        composeRule.onNodeWithTag("front_tab_card").performTouchInput {
            swipeUp(startY = height * 0.78f, endY = height * 0.08f, durationMillis = 120L)
        }
        composeRule.waitForIdle()
        assertEquals(listOf("tab-espn-v1", "tab-espn-restored-1"), closedIds)
        composeRule.onNodeWithTag("front_tab_card").performClick()
        composeRule.waitForIdle()
        assertEquals("tab-science", tappedTabId)
    }

    @Test
    fun searchSheet_newTabMode_usesOpaqueCanvasBackdropHidingUnderlyingArticle() {
        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(androidx.compose.ui.graphics.Color.White),
                ) {
                    SearchSheet(
                        initialQuery = "",
                        isPrivateAperture = false,
                        isNewTabMode = true,
                        onTogglePrivateAperture = {},
                        onNavigateToUrl = { _, _ -> },
                        onDismiss = {},
                        animateEntrance = false,
                        allowAutoFocus = false,
                    )
                }
            }
        }

        composeRule.waitForIdle()
        val bmp = composeRule.captureSnapshotBitmap("08_search_sheet_new_tab_opaque.png")
        // Top region behind SearchSheet must be opaque dark canvasBackground, NOT translucent white article
        val topPx = bmp.getPixel(bmp.width / 2, (bmp.height * 0.15f).toInt())
        val luma = 0.299 * android.graphics.Color.red(topPx) +
            0.587 * android.graphics.Color.green(topPx) +
            0.114 * android.graphics.Color.blue(topPx)
        assertTrue(
            "Expected opaque dark canvas backdrop in New Tab SearchSheet (< 25 luma), got $luma",
            luma < 25.0,
        )
    }

    @Test
    @Config(sdk = [34], application = FocalApplication::class, qualifiers = "w412dp-h915dp-xxhdpi")
    fun mainActivity_coldLaunch_mountsCalmCanvasWithoutCrash() {
        ActivityScenario.launch(BrowserActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                assertTrue(decor.width > 0 && decor.height > 0)
                val bmp = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
                decor.draw(Canvas(bmp))
                val outDir = File("build/outputs/robolectric-snapshots").apply { mkdirs() }
                val outFile = File(outDir, "05_main_activity_calm_canvas.png")
                FileOutputStream(outFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                assertTrue(outFile.length() > 1_000L)
            }
        }
    }

    private fun AndroidComposeTestRule<*, ComponentActivity>.captureSnapshotPng(fileName: String): File {
        captureSnapshotBitmap(fileName)
        return File("build/outputs/robolectric-snapshots", fileName)
    }

    private fun AndroidComposeTestRule<*, ComponentActivity>.captureSnapshotBitmap(fileName: String): Bitmap {
        waitForIdle()
        val decorView = activity.window.decorView
        val width = decorView.width.coerceAtLeast(1)
        val height = decorView.height.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        activity.runOnUiThread {
            decorView.draw(canvas)
        }
        val outDir = File("build/outputs/robolectric-snapshots")
        outDir.mkdirs()
        val outFile = File(outDir, fileName)
        FileOutputStream(outFile).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        assertTrue(outFile.length() > 1_000L)
        return bitmap
    }

    private class FakeLoadedEngineSession(
        url: String,
        domain: String,
        title: String,
    ) : EngineSession {
        override val sessionId: String = "fake-light-session"
        override val isPrivate: Boolean = false
        override val spaceId: String = "personal"
        override val state: StateFlow<EngineSessionState> = MutableStateFlow(
            EngineSessionState(
                sessionId = sessionId,
                spaceId = spaceId,
                url = url,
                domain = domain,
                title = title,
                isHttps = true,
            ),
        )
        override val events: SharedFlow<EngineSessionEvent> = MutableSharedFlow()

        override fun loadUrl(url: String, headers: Map<String, String>) {}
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
