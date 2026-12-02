package app.focal

import android.app.Application
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Looper
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.database.FocalDatabase
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.design.AppChromeTheme
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalTheme
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.IndexedDomParagraph
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.ReadableDocument
import app.focal.feature.reader.GlobalSettingsSheet
import app.focal.feature.reader.PageMenuAndSiteOverridesSheet
import app.focal.feature.reader.SettingsSubPage
import app.focal.feature.tabs.TabSwitcherSheet
import app.focal.sync.InMemorySyncStateStore
import app.focal.sync.PeerDevicePresence
import app.focal.sync.PresenceTabItem
import app.focal.sync.SyncConnectionStatus
import app.focal.sync.SyncRelaySessionManager
import app.focal.sync.SyncSessionUiState
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID

/**
 * Compose UI & ViewModel privacy verification for Multi-Device Tab Sync across:
 * - `GlobalSettingsSheet` → `SyncSettingsSubPage` (pairing, join URI paste, device name, custom relay, 2-tap unpair)
 * - `TabSwitcherSheet` (`Devices (N)` tray in regular mode, strict hiding in Private Aperture)
 * - `FocalAdaptiveSidebar` (`Other Devices` section in regular mode, strict hiding in Private Aperture)
 * - `PageMenuAndSiteOverridesSheet` (`Send Tab to Devices` action in regular mode, strict hiding in Private Aperture)
 * - `BrowserSessionViewModel.sendActiveTabToPairedDevices` refusing Private Aperture tabs
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class MultiDeviceSyncUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val samplePeerDevices = persistentListOf(
        PeerDevicePresence(
            senderId = "android-pixel-9",
            deviceName = "Pixel 9 Pro",
            platform = "android",
            tabs = listOf(
                PresenceTabItem(id = "t1", url = "https://kotlinlang.org/docs", title = "Kotlin Docs"),
                PresenceTabItem(id = "t2", url = "https://developer.android.com", title = "Android Developers"),
            ),
            lastUpdatedMs = 1_760_000_000_000L,
        ),
    )

    private val sampleSpaces = persistentListOf(
        SpaceEntity(
            id = "personal",
            name = "Personal",
            ambientHex = "#F4725E",
            sortOrder = 0,
            updatedAtEpochMs = 1_760_000_000_000L,
        ),
        SpaceEntity(
            id = "work",
            name = "Work",
            ambientHex = "#94A3B8",
            sortOrder = 1,
            updatedAtEpochMs = 1_760_000_000_000L,
        ),
    )

    private val sampleTab = TabMetadataEntity(
        id = "tab-1",
        spaceId = "personal",
        url = "https://focal.app",
        title = "Focal Browser",
        domain = "focal.app",
        createdAtEpochMs = 1_760_000_000_000L,
        lastActiveEpochMs = 1_760_000_000_000L,
    )

    @Test
    fun syncSettingsSubPageHandlesJoinUriDeviceNameRelayUrlAndTwoTapUnpair() {
        var stagedJoinUri: String? = null
        var savedDeviceName: String? = null
        var savedRelayUrl: String? = null
        var unpairedCount = 0

        val pairedState = SyncSessionUiState(
            status = SyncConnectionStatus.CONNECTED,
            pairingUri = "focal-pair://v1?secret=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            sasVerificationCode = "amber · beacon · crystal · 42",
            roomIdShort = "abcdef123456",
            deviceName = "Pixel 8",
            relayBaseUrl = "wss://relay.focal.app",
            isCustomRelay = false,
            peerDevices = samplePeerDevices,
        )

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                GlobalSettingsSheet(
                    settings = FocalBrowserSettings(),
                    appTheme = AppChromeTheme.DARK,
                    currentVersionName = "0.1.92",
                    spaces = sampleSpaces,
                    syncState = pairedState,
                    initialSubPage = SettingsSubPage.Root,
                    onUpdateSettings = {},
                    onUpdateAppTheme = {},
                    onStageIncomingPairingUri = { stagedJoinUri = it },
                    onSetSyncDeviceName = { savedDeviceName = it },
                    onSetSyncRelayUrl = { savedRelayUrl = it },
                    onUnpairSync = { unpairedCount += 1 },
                    onClearBrowsingData = {},
                    onCheckForUpdates = {},
                    onInstallUpdate = {},
                    onDismiss = {},
                )
            }
        }

        // Navigate from Root Hub into Sync & Devices sub-page
        composeRule.onNodeWithTag("settings_row_sync_devices").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("sync_sas_code", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("Pixel 9 Pro", useUnmergedTree = true).performScrollTo().assertIsDisplayed()

        // Paste & join existing room URI
        composeRule.onNodeWithTag("sync_join_uri_input")
            .performScrollTo()
            .performTextInput("focal-pair://v1?secret=BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB")
        composeRule.onNodeWithTag("sync_join_uri_button").performScrollTo().performClick()
        assertEquals(
            "focal-pair://v1?secret=BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB",
            stagedJoinUri,
        )

        // Update device name
        composeRule.onNodeWithTag("sync_device_name_input").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("sync_device_name_input").performTextInput("Pixel 9 Fold")
        composeRule.onNodeWithTag("sync_save_device_name_button").performScrollTo().performClick()
        assertEquals("Pixel 9 Fold", savedDeviceName)

        // Update custom relay URL
        composeRule.onNodeWithTag("sync_relay_url_input").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("sync_relay_url_input")
            .performTextInput("wss://focal-relay.user.workers.dev")
        composeRule.onNodeWithTag("sync_save_relay_url_button").performScrollTo().performClick()
        assertEquals("wss://focal-relay.user.workers.dev", savedRelayUrl)

        // Two-tap Unpair guard: first tap arms confirmation, second tap executes
        composeRule.onNodeWithTag("sync_unpair_button").performScrollTo().performClick()
        assertEquals(0, unpairedCount)
        composeRule.onNodeWithText("Confirm Unpair").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, unpairedCount)
    }

    @Test
    fun tabSwitcherShowsOtherDevicesTabsInRegularModeAndOpensOnTap() {
        var openedPeerUrl: String? = null

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                TabSwitcherSheet(
                    activeTabs = persistentListOf(sampleTab),
                    archivedTabs = persistentListOf(),
                    selectedTabId = sampleTab.id,
                    spaces = sampleSpaces,
                    activeSpaceId = "personal",
                    tabCountBySpace = persistentMapOf("personal" to 1),
                    isPrivateAperture = false,
                    peerDevices = samplePeerDevices,
                    onSelectTab = {},
                    onCloseTab = {},
                    onRestoreArchivedTab = {},
                    onOpenPeerTab = { openedPeerUrl = it },
                    onNewSearch = {},
                    onDone = {},
                )
            }
        }

        composeRule.onNodeWithTag("tab_switcher_other_devices_toggle").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("tab_switcher_other_devices_tray").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_switcher_peer_tab_android-pixel-9_t1").performClick()
        assertEquals("https://kotlinlang.org/docs", openedPeerUrl)
    }

    @Test
    fun tabSwitcherStrictlyHidesOtherDevicesInPrivateAperture() {
        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                TabSwitcherSheet(
                    activeTabs = persistentListOf(),
                    archivedTabs = persistentListOf(),
                    selectedTabId = null,
                    spaces = sampleSpaces,
                    activeSpaceId = "personal",
                    isPrivateAperture = true,
                    privateTabs = persistentListOf(sampleTab),
                    peerDevices = samplePeerDevices,
                    onSelectTab = {},
                    onCloseTab = {},
                    onRestoreArchivedTab = {},
                    onOpenPeerTab = {},
                    onNewSearch = {},
                    onDone = {},
                )
            }
        }

        composeRule.onAllNodesWithTag("tab_switcher_other_devices_toggle").assertCountEquals(0)
        composeRule.onAllNodesWithTag("tab_switcher_other_devices_tray").assertCountEquals(0)
    }

    @Test
    fun adaptiveSidebarShowsOtherDevicesInRegularMode() {
        var openedUrl: String? = null

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                FocalAdaptiveSidebar(
                    spaces = sampleSpaces,
                    activeSpaceId = "personal",
                    tabCountBySpace = persistentMapOf("personal" to 1),
                    displayedTabs = persistentListOf(sampleTab),
                    selectedTabId = sampleTab.id,
                    isPrivateAperture = false,
                    privateTabCount = 0,
                    collapsed = false,
                    expandedWidthDp = 260.dp,
                    peerDevices = samplePeerDevices,
                    onOpenPeerTab = { openedUrl = it },
                    onToggleCollapsed = {},
                    onOpenSearch = {},
                    onNewTab = {},
                    onSelectSpace = {},
                    onSelectPrivate = {},
                    onManageSpaces = {},
                    onSelectTab = {},
                    onCloseTab = {},
                    onOpenBookmarks = {},
                    onOpenHistory = {},
                    onOpenDownloads = {},
                    onOpenSettings = {},
                )
            }
        }

        composeRule.onNodeWithTag("adaptive_sidebar_other_devices_header").assertIsDisplayed()
        composeRule.onNodeWithTag("adaptive_sidebar_peer_tab_android-pixel-9_t2").performClick()
        assertEquals("https://developer.android.com", openedUrl)
    }

    @Test
    fun adaptiveSidebarStrictlyHidesOtherDevicesInPrivateAperture() {
        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                FocalAdaptiveSidebar(
                    spaces = sampleSpaces,
                    activeSpaceId = "personal",
                    tabCountBySpace = persistentMapOf("personal" to 1),
                    displayedTabs = persistentListOf(sampleTab),
                    selectedTabId = sampleTab.id,
                    isPrivateAperture = true,
                    privateTabCount = 1,
                    collapsed = false,
                    expandedWidthDp = 260.dp,
                    peerDevices = samplePeerDevices,
                    onOpenPeerTab = {},
                    onToggleCollapsed = {},
                    onOpenSearch = {},
                    onNewTab = {},
                    onSelectSpace = {},
                    onSelectPrivate = {},
                    onManageSpaces = {},
                    onSelectTab = {},
                    onCloseTab = {},
                    onOpenBookmarks = {},
                    onOpenHistory = {},
                    onOpenDownloads = {},
                    onOpenSettings = {},
                )
            }
        }

        composeRule.onAllNodesWithTag("adaptive_sidebar_other_devices_header").assertCountEquals(0)
    }

    @Test
    fun pageMenuShowsSendTabToDevicesOnlyOutsidePrivateAperture() {
        var sentRegular = false

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                PageMenuAndSiteOverridesSheet(
                    domain = "focal.app",
                    fullUrl = "https://focal.app/docs",
                    isPrivateAperture = false,
                    canGoBack = false,
                    canGoForward = false,
                    blockedCountInTab = 0L,
                    overrides = OriginOverrides(origin = "focal.app"),
                    onGoBack = {},
                    onGoForward = {},
                    onReload = {},
                    onCopyCleanLink = {},
                    onShareCleanLink = {},
                    onSaveBookmark = {},
                    onOpenReaderMode = {},
                    onSendTabToPairedDevices = { sentRegular = true },
                    pairedDevicesCount = 2,
                    onUpdateSiteOverrides = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithTag("page_menu_send_tab_row").assertIsDisplayed().performClick()
        assertTrue(sentRegular)
    }

    @Test
    fun pageMenuHidesSendTabToDevicesInPrivateAperture() {
        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                PageMenuAndSiteOverridesSheet(
                    domain = "focal.app",
                    fullUrl = "https://focal.app/docs",
                    isPrivateAperture = true,
                    canGoBack = false,
                    canGoForward = false,
                    blockedCountInTab = 0L,
                    overrides = OriginOverrides(origin = "focal.app"),
                    onGoBack = {},
                    onGoForward = {},
                    onReload = {},
                    onCopyCleanLink = {},
                    onShareCleanLink = {},
                    onSaveBookmark = {},
                    onOpenReaderMode = {},
                    onSendTabToPairedDevices = {},
                    pairedDevicesCount = 2,
                    onUpdateSiteOverrides = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onAllNodesWithTag("page_menu_send_tab_row").assertCountEquals(0)
    }

    @Test
    fun viewModelSendActiveTabStrictlyRefusesPrivateAperture() {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            FocalDatabase::class.java,
        ).allowMainThreadQueries().build()
        val syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        val engine = FakeSyncTestEngine()
        val vm = BrowserSessionViewModel(
            database = db,
            browserEngine = engine,
            syncManager = syncManager,
        )
        try {
            vm.openUrlInTab(url = "https://private.example.org", privateMode = true, forceNewTab = true)
            vm.setPrivateAperture(true)
            assertFalse(vm.sendActiveTabToPairedDevices())
        } finally {
            vm.viewModelScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(60L)
            db.close()
        }
    }
}

private class FakeSyncTestEngine : BrowserEngine {
    override fun warmup() = Unit

    override fun createSession(isPrivate: Boolean, spaceId: String?): EngineSession {
        return FakeSyncTestSession(
            sessionId = UUID.randomUUID().toString(),
            isPrivate = isPrivate,
            spaceId = spaceId,
        )
    }

    override fun clearEphemeralData() = Unit
    override fun shutdown() = Unit
}

private class FakeSyncTestSession(
    override val sessionId: String,
    override val isPrivate: Boolean,
    override val spaceId: String?,
) : EngineSession {
    private val _state = MutableStateFlow(
        EngineSessionState(
            sessionId = sessionId,
            isPrivate = isPrivate,
            spaceId = spaceId,
            url = "https://private.example.org",
            title = "Private",
        ),
    )
    override val state: StateFlow<EngineSessionState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<EngineSessionEvent>(extraBufferCapacity = 8)
    override val events: SharedFlow<EngineSessionEvent> = _events.asSharedFlow()

    override fun loadUrl(url: String, headers: Map<String, String>) {
        _state.value = _state.value.copy(url = url)
    }

    override fun reload() = Unit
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
    override fun capturePreviewBitmap(maxWidthPx: Int, onResult: (Bitmap?) -> Unit) = onResult(null)
    override fun setForegroundActive(active: Boolean) = Unit
    override fun saveNavigationState(): Bundle? = null
    override fun restoreNavigationState(stateBundle: Bundle): Boolean = false
    override fun dispose() = Unit
}
