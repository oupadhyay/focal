package app.focal

import android.content.Intent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.focal.adblock.AdblockController
import app.focal.ai.cloud.CloudAiConnectionManager
import app.focal.database.BookmarkEntity
import app.focal.database.DownloadRecordEntity
import app.focal.database.FocalDatabase
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.database.escapeSqlLikePattern
import app.focal.design.AppChromeTheme
import app.focal.design.ExternalAppLinksMode
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalMotion
import app.focal.design.shaders.LocalFocalBackdropLayer
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.PageTranslationStatus
import app.focal.engine.webview.OAuthUrlDetector
import app.focal.feature.browser.LinkPeekSheet
import app.focal.feature.browser.PageAssistantSheet
import app.focal.feature.browser.PageAssistantUiState
import app.focal.feature.browser.collectForSelectedTab
import app.focal.feature.reader.AdblockFiltersUiState
import app.focal.feature.reader.AiSettingsUiState
import app.focal.feature.reader.GlobalSettingsSheet
import app.focal.feature.reader.PageMenuAndSiteOverridesSheet
import app.focal.feature.reader.PageMenuTab
import app.focal.feature.reader.PasskeyStatusUiInfo
import app.focal.feature.reader.ReaderModeView
import app.focal.feature.reader.ReaderPreferences
import app.focal.feature.reader.ReaderSitePreferencesResolver
import app.focal.feature.reader.SettingsSubPage
import app.focal.feature.reader.UpdateBannerState
import app.focal.feature.search.QuickSquirclePin
import app.focal.feature.search.SearchSheet
import app.focal.feature.spaces.BookmarksSheet
import app.focal.feature.spaces.BookmarksSheetUiState
import app.focal.feature.spaces.DownloadsSheet
import app.focal.feature.spaces.HistorySheet
import app.focal.feature.tabs.TabSwitcherSheet
import app.focal.sync.SyncConnectionStatus
import app.focal.sync.SyncSessionUiState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Modularized Overlay Sheet Router extracted from `MainActivity.kt`.
 *
 * Couples all 10 Smoked Glass overlay screens (`Search`, `Bookmarks`, `TabSwitcher`, `PageMenu`,
 * `History`, `Downloads`, `GlobalSettings`, `Reader`, `PinchSummary`, `LinkPeek`) + floating
 * update/download pills and security confirmation modals 1:1 with Android's Predictive Back gesture.
 */
@Composable
internal fun FocalOverlaySheetRouter(
    activity: ComponentActivity,
    sessionVm: BrowserSessionViewModel,
    adblockControllerProvider: () -> AdblockController,
    databaseProvider: () -> FocalDatabase,
    overlaySheet: ActiveOverlaySheet,
    isPrivateAperture: Boolean,
    activeSessionIsPrivate: Boolean,
    activeSpaceId: String,
    selectedTabId: String?,
    activeSession: EngineSession?,
    activeSessionState: EngineSessionState?,
    pendingNewTabInSearch: Boolean,
    immutableSpaces: ImmutableList<SpaceEntity>,
    immutableAllBookmarks: ImmutableList<BookmarkEntity>,
    immutableAllActiveTabs: ImmutableList<TabMetadataEntity>,
    immutableActiveTabs: ImmutableList<TabMetadataEntity>,
    allActiveTabs: List<TabMetadataEntity>,
    privateTabs: ImmutableList<TabMetadataEntity>,
    tabCountBySpace: ImmutableMap<String, Int>,
    searchPins: ImmutableList<QuickSquirclePin>,
    syncUiState: SyncSessionUiState,
    syncStatusMessage: String?,
    browserSettings: FocalBrowserSettings,
    appChromeTheme: AppChromeTheme,
    totalBlockedTrackers: Long,
    updateBannerState: UpdateBannerState,
    dismissedUpdatePillTag: String?,
    downloadBannerNotice: DownloadBannerNotice?,
    onRenameDownload: (DownloadRecordEntity) -> Unit,
    onChooseDownloadFolder: () -> Unit,
    aiSettingsUiState: AiSettingsUiState,
    assistantUiState: PageAssistantUiState,
    assistantControllerProvider: () -> PageAssistantController,
    adblockFiltersUiState: AdblockFiltersUiState,
    passkeyStatusUiInfo: PasskeyStatusUiInfo,
    settingsSubPage: SettingsSubPage,
    pageMenuTab: PageMenuTab,
    currentOrigin: String,
    effectiveOverrides: OriginOverrides,
    effectiveReaderPrefs: ReaderPreferences,
    currentPageExternalApp: ExternalAppResolution?,
    lastClosedTab: ClosedTabRecord?,
    bookmarksOpenedFromSwitcher: Boolean,
    pendingSitePermission: EngineSessionEvent.SitePermissionRequested?,
    onAddToHomeScreen: (HomeScreenRequest) -> Unit,
    pendingExternalAppPrompt: PendingExternalAppPrompt?,
    pendingPairingRequest: PendingPairingRequest?,
    predictiveBackProgressState: MutableFloatState,
    predictiveBackSwipeEdgeState: MutableIntState,
    pinchProgressState: MutableFloatState,
    onSettingsSubPageChange: (SettingsSubPage) -> Unit,
    onPageMenuTabChange: (PageMenuTab) -> Unit,
    onBookmarksOpenedFromSwitcherChange: (Boolean) -> Unit,
    onOpenGlobalSettings: (SettingsSubPage) -> Unit,
    onUpdateBrowserSettings: (FocalBrowserSettings) -> Unit,
    onUpdateAppTheme: (AppChromeTheme) -> Unit,
    onRequestPrivateAperture: (Boolean, () -> Unit) -> Unit,
    onMutateSiteOverrides: ((OriginOverrides) -> OriginOverrides) -> OriginOverrides?,
    onUpdateReaderPreferences: (ReaderPreferences) -> Unit,
    onDismissAutoReaderForUrl: (String) -> Unit,
    onClearAutoReaderDismissalForUrl: (String) -> Unit,
    onOpenFindInPage: () -> Unit,
    onTranslateActivePage: () -> Unit,
    onSummarizeActivePage: (fromPinch: Boolean) -> Unit,
    onCancelActiveSummarization: () -> Unit,
    onPrintOrSavePdf: () -> Unit,
    onCaptureFullPageScreenshot: () -> Unit,
    onSendActiveTabToPairedDevices: () -> Unit,
    onSetSyncDeviceName: (String) -> Unit,
    onSetSyncRelayUrl: (String) -> Unit,
    onSaveImageToDownloads: (String) -> Unit,
    onCancelDownload: (DownloadRecordEntity) -> Unit,
    onRetryDownload: (DownloadRecordEntity) -> Unit,
    onToggleFilterList: (String, Boolean) -> Unit,
    onAddCustomFilterList: (String, String) -> Unit,
    onRemoveCustomFilterList: (String) -> Unit,
    onRefreshFilterLists: () -> Unit,
    onOpenPasskeySystemSettings: () -> Unit,
    onOpenResolvedAppFromUserAction: (ExternalAppResolution) -> Unit,
    onOpenRouterOAuthTabStarted: (String?) -> Unit,
    onRunManualUpdateCheck: () -> Unit,
    onStartInAppUpdate: () -> Unit,
    onCancelInAppUpdate: () -> Unit,
    onRequestInstallPermission: () -> Unit,
    onDismissUpdatePill: (String) -> Unit,
    onDismissDownloadBanner: () -> Unit,
    onResolvePendingSitePermission: (Boolean) -> Unit,
    onConfirmExternalAppPrompt: (rememberAlways: Boolean) -> Unit,
    onStayInBrowserExternalAppPrompt: () -> Unit,
    onDismissExternalAppPrompt: () -> Unit,
    instantTypedSearchQuery: String = "",
    allowSearchAutoFocus: Boolean = true,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Scrim-backed modal sheets sit over a 52% dimmed backdrop where smokedGlassSurface
    // matches visually without forcing an offscreen 28.dp full-viewport blur pass on cold start.
    CompositionLocalProvider(LocalFocalBackdropLayer provides null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val backP = predictiveBackProgressState.floatValue
                    if (backP > 0f) {
                        val edgeSign = if (predictiveBackSwipeEdgeState.intValue == 0) 1f else -1f
                        scaleX = 1f - backP * 0.08f
                        scaleY = 1f - backP * 0.08f
                        translationX = edgeSign * backP * 24.dp.toPx()
                        translationY = backP * 12.dp.toPx()
                        alpha = 1f - backP * 0.25f
                    } else {
                        scaleX = 1f
                        scaleY = 1f
                        translationX = 0f
                        translationY = 0f
                        alpha = 1f
                    }
                },
        ) {
            var hasLeftInitialSearch by remember { mutableStateOf(overlaySheet != ActiveOverlaySheet.Search) }
            LaunchedEffect(overlaySheet) {
                if (overlaySheet != ActiveOverlaySheet.Search) {
                    hasLeftInitialSearch = true
                }
            }

            AnimatedContent(
                targetState = overlaySheet,
                contentKey = { sheet ->
                    when (sheet) {
                        ActiveOverlaySheet.None -> "none"
                        ActiveOverlaySheet.Search -> "search"
                        ActiveOverlaySheet.Bookmarks -> "bookmarks"
                        ActiveOverlaySheet.TabSwitcher -> "tab_switcher"
                        ActiveOverlaySheet.SnoozeTab -> "snooze_tab"
                        ActiveOverlaySheet.PageMenu -> "page_menu"
                        ActiveOverlaySheet.History -> "history"
                        ActiveOverlaySheet.Downloads -> "downloads"
                        ActiveOverlaySheet.GlobalSettings -> "global_settings"
                        ActiveOverlaySheet.PinchSummary -> "pinch_summary"
                        is ActiveOverlaySheet.Reader -> "reader:${sheet.document.url}"
                        is ActiveOverlaySheet.LinkPeek -> "link:${sheet.rawUrl}:${sheet.imageUrl.orEmpty()}"
                    }
                },
                transitionSpec = {
                    val enteringTabSwitcher = targetState == ActiveOverlaySheet.TabSwitcher
                    val exitingTabSwitcher = initialState == ActiveOverlaySheet.TabSwitcher
                    val enteringReader = targetState is ActiveOverlaySheet.Reader
                    val exitingReader = initialState is ActiveOverlaySheet.Reader
                    val enter = when {
                        targetState == ActiveOverlaySheet.None -> fadeIn(animationSpec = tween(1))
                        enteringTabSwitcher && initialState == ActiveOverlaySheet.None -> {
                            // Fast opaque opacity ramp avoids translucent double-exposure over live WebView
                            fadeIn(
                                animationSpec = tween(55, easing = FastOutSlowInEasing),
                            ) + scaleIn(
                                initialScale = 0.965f,
                                animationSpec = FocalMotion.spacesSheetSpring(),
                            )
                        }
                        enteringReader && initialState == ActiveOverlaySheet.None -> {
                            fadeIn(
                                animationSpec = tween(165, easing = FastOutSlowInEasing),
                            ) + scaleIn(
                                initialScale = 0.98f,
                                animationSpec = FocalMotion.spacesSheetSpring(),
                            )
                        }
                        else -> fadeIn(animationSpec = tween(155, easing = FastOutSlowInEasing))
                    }
                    val exit = when {
                        initialState == ActiveOverlaySheet.None -> fadeOut(animationSpec = tween(1))
                        exitingTabSwitcher && targetState == ActiveOverlaySheet.None -> {
                            fadeOut(
                                animationSpec = tween(75, easing = FastOutSlowInEasing),
                            ) + scaleOut(
                                targetScale = 1.015f,
                                animationSpec = tween(75, easing = FastOutSlowInEasing),
                            )
                        }
                        exitingReader && targetState == ActiveOverlaySheet.None -> {
                            fadeOut(
                                animationSpec = tween(130, easing = FastOutSlowInEasing),
                            ) + scaleOut(
                                targetScale = 0.985f,
                                animationSpec = tween(130, easing = FastOutSlowInEasing),
                            )
                        }
                        else -> fadeOut(animationSpec = tween(120, easing = FastOutSlowInEasing))
                    }
                    (enter togetherWith exit).using(SizeTransform(clip = false))
                },
                label = "FocalActiveOverlaySheet",
            ) { currentOverlay ->
                when (currentOverlay) {
                    ActiveOverlaySheet.None -> Unit

                    ActiveOverlaySheet.Search -> {
                        val liveHasInstantTypedQuery = instantTypedSearchQuery.isNotEmpty()
                        val livePrefillQuery = when {
                            liveHasInstantTypedQuery -> instantTypedSearchQuery
                            pendingNewTabInSearch || activeSession?.isPrivate != isPrivateAperture -> ""
                            else -> activeSessionState?.url?.takeIf { it != "about:blank" }.orEmpty()
                        }
                        // Latch SearchSheet prefill & New Tab mode while active so dismissing Search
                        // (which resets pendingNewTabInSearch = false) never flashes the underlying tab
                        // URL or scrim during the 120ms exit fade animation.
                        var latchedPrefillQuery by remember { mutableStateOf(livePrefillQuery) }
                        var latchedHasInstantTypedQuery by remember { mutableStateOf(liveHasInstantTypedQuery) }
                        var latchedIsNewTabMode by remember { mutableStateOf(pendingNewTabInSearch) }
                        if (overlaySheet == ActiveOverlaySheet.Search) {
                            latchedPrefillQuery = livePrefillQuery
                            latchedHasInstantTypedQuery = liveHasInstantTypedQuery
                            latchedIsNewTabMode = pendingNewTabInSearch
                        }
                        val hasInstantTypedQuery = latchedHasInstantTypedQuery
                        val prefillQuery = latchedPrefillQuery
                        // Avoid a 200-row Room history scan on Frame 1 before the user starts typing
                        var historyReady by remember(isPrivateAperture, prefillQuery.isNotEmpty()) {
                            mutableStateOf(prefillQuery.isNotEmpty())
                        }
                        LaunchedEffect(isPrivateAperture, historyReady) {
                            if (!isPrivateAperture && !historyReady) {
                                delay(300L)
                                historyReady = true
                            }
                        }
                        val searchHistory by remember(databaseProvider, isPrivateAperture, historyReady) {
                            if (isPrivateAperture || !historyReady) {
                                flowOf(emptyList())
                            } else {
                                databaseProvider().historyDao().observeRecentHistory(limit = 200)
                            }
                        }.collectAsStateWithLifecycle(initialValue = emptyList())
                        val immutableSearchHistory = remember(searchHistory) {
                            searchHistory.toImmutableList()
                        }
                        // The current tab is already on screen, so "Switch" must never offer it.
                        val switchableTabs = remember(
                            isPrivateAperture,
                            privateTabs,
                            immutableAllActiveTabs,
                            selectedTabId,
                        ) {
                            (if (isPrivateAperture) privateTabs else immutableAllActiveTabs)
                                .filterNot { it.id == selectedTabId }
                                .toImmutableList()
                        }
                        SearchSheet(
                            initialQuery = prefillQuery,
                            isPrivateAperture = isPrivateAperture,
                            pins = searchPins,
                            continuityHandoff = if (isPrivateAperture || !FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED) {
                                null
                            } else {
                                syncUiState.incomingHandoff
                            },
                            onTogglePrivateAperture = { priv ->
                                onRequestPrivateAperture(priv) {
                                    sessionVm.setPrivateAperture(priv)
                                }
                            },
                            onNavigateToUrl = { targetUrl, priv ->
                                if (FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED && !priv && syncUiState.incomingHandoff?.url == targetUrl) {
                                    sessionVm.dismissIncomingHandoff()
                                }
                                sessionVm.openUrlInTab(
                                    url = targetUrl,
                                    privateMode = priv,
                                    openInBackground = false,
                                )
                            },
                            onDismiss = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                            animateEntrance = hasLeftInitialSearch,
                            selectInitialQuery = !hasInstantTypedQuery,
                            allowAutoFocus = allowSearchAutoFocus,
                            isNewTabMode = latchedIsNewTabMode,
                            openTabs = switchableTabs,
                            bookmarks = immutableAllBookmarks,
                            historyEntries = immutableSearchHistory,
                            spaces = immutableSpaces,
                            browserSettings = browserSettings,
                            onSwitchToTab = { tabId ->
                                sessionVm.selectTab(tabId, allActiveTabs)
                            },
                            onSelectSearchEngine = { preset ->
                                onUpdateBrowserSettings(browserSettings.copy(searchEngine = preset))
                            },
                            onOpenGlobalSettings = {
                                onOpenGlobalSettings(SettingsSubPage.Root)
                            },
                            onPrefetchUrl = { url ->
                                sessionVm.prefetchUrl(url)
                            },
                        )
                    }

                    ActiveOverlaySheet.Bookmarks -> {
                        val bookmarksUiState = remember(
                            immutableSpaces,
                            activeSpaceId,
                            immutableAllBookmarks,
                            syncUiState,
                        ) {
                            BookmarksSheetUiState(
                                spaces = immutableSpaces,
                                activeSpaceId = activeSpaceId,
                                allBookmarks = immutableAllBookmarks,
                                syncState = syncUiState,
                            )
                        }
                        BookmarksSheet(
                            uiState = bookmarksUiState,
                            onOpenUrl = { url ->
                                val openInNewTab = bookmarksOpenedFromSwitcher
                                onBookmarksOpenedFromSwitcherChange(false)
                                sessionVm.openUrlInTab(
                                    url = url,
                                    privateMode = isPrivateAperture,
                                    openInBackground = false,
                                    forceNewTab = openInNewTab,
                                )
                            },
                            onDeleteBookmark = { bookmarkId ->
                                scope.launch(Dispatchers.IO) {
                                    databaseProvider().bookmarkDao().deleteBookmark(bookmarkId)
                                    FocalWidgets.requestPinnedSitesRefresh(context)
                                }
                            },
                            onCreateFolder = { spaceId, folderName ->
                                val now = System.currentTimeMillis()
                                scope.launch(Dispatchers.IO) {
                                    databaseProvider().bookmarkDao().upsertBookmark(
                                        BookmarkEntity(
                                            id = "folder-${UUID.randomUUID()}",
                                            spaceId = spaceId,
                                            isFolder = true,
                                            title = folderName,
                                            subtitle = "Empty folder",
                                            createdAtEpochMs = now,
                                            updatedAtEpochMs = now,
                                        ),
                                    )
                                }
                            },
                            onStartE2eePairing = {
                                if (FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED) {
                                    sessionVm.startBootstrapPairing()
                                }
                            },
                            onJoinPairingUri = { uri ->
                                if (FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED) {
                                    sessionVm.stageIncomingPairingUri(uri)
                                }
                            },
                            onOpenSyncSettings = if (FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED) {
                                { onOpenGlobalSettings(SettingsSubPage.SyncAndDevices) }
                            } else {
                                null
                            },
                            syncEnabled = FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED,
                            onDismiss = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                        )
                    }

                    ActiveOverlaySheet.TabSwitcher -> {
                        // Collect TabSwitcher reactive state directly inside this scope (alongside tabPreviews)
                        // so closing, undoing, or switching spaces updates deck cards & Space badges immediately
                        // without depending on outer multi-hop lambda captures across AnimatedContent.
                        val tabPreviews by sessionVm.tabPreviews.collectAsStateWithLifecycle()
                        val immutableTabPreviews = remember(tabPreviews) { tabPreviews.toImmutableMap() }
                        val liveClosedTabIds by sessionVm.closedTabIds.collectAsStateWithLifecycle()
                        val liveSelectedTabId by sessionVm.selectedTabId.collectAsStateWithLifecycle()
                        val liveLastClosedTab by sessionVm.lastClosedTab.collectAsStateWithLifecycle()
                        val liveActiveSpaceId by sessionVm.activeSpaceId.collectAsStateWithLifecycle()
                        val liveIsPrivateAperture by sessionVm.isPrivateAperture.collectAsStateWithLifecycle()
                        val livePrivateTabs by sessionVm.privateTabs.collectAsStateWithLifecycle()
                        val rawSwitcherAllTabs by remember(databaseProvider) {
                            databaseProvider().tabMetadataDao().observeAllActiveTabs()
                        }.collectAsStateWithLifecycle(initialValue = allActiveTabs)
                        val switcherAllTabs = remember(rawSwitcherAllTabs, liveClosedTabIds) {
                            if (liveClosedTabIds.isEmpty()) {
                                rawSwitcherAllTabs
                            } else {
                                rawSwitcherAllTabs.filterNot { it.id in liveClosedTabIds }
                            }
                        }
                        val switcherActiveTabs = remember(switcherAllTabs, liveActiveSpaceId) {
                            switcherAllTabs.filter { it.spaceId == liveActiveSpaceId }.toImmutableList()
                        }
                        val switcherTabCountBySpace = remember(switcherAllTabs) {
                            switcherAllTabs.groupingBy { it.spaceId }.eachCount().toImmutableMap()
                        }
                        val immutablePeerDevices = remember(syncUiState.peerDevices, liveIsPrivateAperture) {
                            if (liveIsPrivateAperture || !FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED) {
                                persistentListOf()
                            } else {
                                syncUiState.peerDevices.toImmutableList()
                            }
                        }
                        val archivedTabs by remember(databaseProvider) {
                            val retentionStart = System.currentTimeMillis() - TabMetadataEntity.ARCHIVE_RETENTION_MS
                            databaseProvider().tabMetadataDao().observeArchivedTabs(retentionStart)
                        }.collectAsStateWithLifecycle(initialValue = emptyList())
                        val snoozedTabs by remember(databaseProvider) {
                            databaseProvider().tabMetadataDao().observeSnoozedTabs()
                        }.collectAsStateWithLifecycle(initialValue = emptyList())
                        val immutableArchivedTabs = remember(archivedTabs) {
                            archivedTabs.toImmutableList()
                        }
                        // Strict aperture isolation on Undo Close Tab pill (Security P1-2 / Logic P1-3)
                        val undoClosedRecord = liveLastClosedTab?.takeIf { it.isPrivate == liveIsPrivateAperture }
                        val undoClosedTitle = undoClosedRecord?.let { rec ->
                            rec.meta.title.ifBlank { rec.meta.domain.ifBlank { rec.meta.url } }
                        }
                        TabSwitcherSheet(
                            activeTabs = switcherActiveTabs,
                            archivedTabs = immutableArchivedTabs,
                            snoozedTabs = snoozedTabs.toImmutableList(),
                            formatSnoozeTime = { epochMs -> SnoozeOptions.formatWakeTime(context, epochMs) },
                            selectedTabId = liveSelectedTabId,
                            spaces = immutableSpaces,
                            activeSpaceId = liveActiveSpaceId,
                            tabCountBySpace = switcherTabCountBySpace,
                            tabPreviews = immutableTabPreviews,
                            isPrivateAperture = liveIsPrivateAperture,
                            privateTabs = livePrivateTabs,
                            peerDevices = immutablePeerDevices,
                            onSelectSpace = { nextSpaceId ->
                                sessionVm.selectSpace(nextSpaceId)
                            },
                            onTogglePrivateMode = { priv ->
                                onRequestPrivateAperture(priv) {
                                    sessionVm.setPrivateAperture(priv)
                                }
                            },
                            onToggleSpaceAutoTidy = { spaceId, enabled ->
                                sessionVm.setSpaceAutoTidyEnabled(spaceId, enabled)
                            },
                            searchableTabs = switcherAllTabs.toImmutableList(),
                            onSelectTab = { tabId ->
                                sessionVm.selectTab(
                                    tabId = tabId,
                                    activeSpaceTabs = switcherAllTabs,
                                    captureOutgoingPreview = false,
                                )
                            },
                            onCloseTab = { tabId ->
                                sessionVm.closeTab(tabId, switcherActiveTabs)
                            },
                            onMoveTabToSpace = { tabId, targetSpaceId ->
                                sessionVm.moveTabToSpace(tabId, targetSpaceId, switcherActiveTabs)
                            },
                            onCloseAllPrivateTabs = {
                                sessionVm.closeAllPrivateTabs(switcherActiveTabs)
                            },
                            onRestoreArchivedTab = { archivedId ->
                                sessionVm.restoreArchivedTab(archivedId)
                            },
                            onDeleteArchivedTab = { archivedId ->
                                sessionVm.deleteArchivedTab(archivedId)
                            },
                            onClearAllArchivedTabs = {
                                sessionVm.clearAllArchivedTabs()
                            },
                            onOpenPeerTab = { url ->
                                sessionVm.openUrlInTab(
                                    url = url,
                                    privateMode = false,
                                    openInBackground = false,
                                    forceNewTab = true,
                                )
                            },
                            onOpenSyncSettings = if (FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED) {
                                { onOpenGlobalSettings(SettingsSubPage.SyncAndDevices) }
                            } else {
                                null
                            },
                            onOpenBookmarks = {
                                onBookmarksOpenedFromSwitcherChange(true)
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.Bookmarks)
                            },
                            onNewSearch = { priv ->
                                onRequestPrivateAperture(priv) {
                                    sessionVm.openSearchSheet(forNewTab = true, privateMode = priv)
                                }
                            },
                            onDone = {
                                sessionVm.dismissTabSwitcher(switcherActiveTabs)
                            },
                            lastClosedTabTitle = undoClosedTitle,
                            onUndoCloseTab = {
                                if (undoClosedRecord?.isPrivate == true) {
                                    onRequestPrivateAperture(true) {
                                        sessionVm.undoCloseTab()
                                    }
                                } else {
                                    sessionVm.undoCloseTab()
                                }
                            },
                            onDismissUndoCloseTab = {
                                sessionVm.dismissUndoCloseTab()
                            },
                            onManageSpaces = {
                                onOpenGlobalSettings(SettingsSubPage.SpacesManager)
                            },
                            viewMode = browserSettings.tabSwitcherViewMode,
                            onChangeViewMode = { nextMode ->
                                onUpdateBrowserSettings(browserSettings.copy(tabSwitcherViewMode = nextMode))
                            },
                        )
                    }

                    ActiveOverlaySheet.SnoozeTab -> {
                        SnoozeTabSheet(
                            pageTitle = activeSessionState?.title?.ifBlank { null } ?: activeSessionState?.domain ?: "this tab",
                            onSnoozeUntil = { epochMs ->
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                if (selectedTabId != null &&
                                    sessionVm.snoozeTab(selectedTabId, immutableActiveTabs, epochMs)
                                ) {
                                    Toast.makeText(
                                        context,
                                        "Tab returns ${SnoozeOptions.formatWakeTime(context, epochMs)}",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                    SnoozedTabsWorker.requestNotificationPermission(activity)
                                }
                            },
                            onDismiss = { sessionVm.setOverlaySheet(ActiveOverlaySheet.None) },
                        )
                    }

                    ActiveOverlaySheet.PageMenu -> {
                        val adblock = adblockControllerProvider()
                        val rawUrl = activeSessionState?.url.orEmpty()
                        val cleanedCurrentUrl = remember(rawUrl) {
                            if (rawUrl.isBlank() || rawUrl == "about:blank") {
                                ""
                            } else {
                                adblock.cleanTrackingUrl(rawUrl).cleanUrl
                            }
                        }
                        val existingBookmark = remember(immutableAllBookmarks, cleanedCurrentUrl) {
                            val normalized = cleanedCurrentUrl.trim().trimEnd('/').lowercase()
                            if (normalized.isBlank()) {
                                null
                            } else {
                                immutableAllBookmarks.firstOrNull { bm ->
                                    !bm.isFolder &&
                                        bm.url.orEmpty().trim().trimEnd('/').lowercase() == normalized
                                }
                            }
                        }
                        val sessionTelemetry = activeSession?.telemetry.collectForSelectedTab()
                        val canSendTabToDevices = FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED &&
                            !isPrivateAperture &&
                            activeSession?.isPrivate != true &&
                            syncUiState.status == SyncConnectionStatus.CONNECTED &&
                            cleanedCurrentUrl.isNotBlank()
                        PageMenuAndSiteOverridesSheet(
                            domain = activeSessionState?.domain.orEmpty(),
                            fullUrl = rawUrl,
                            favicon = activeSessionState?.favicon,
                            isPrivateAperture = isPrivateAperture || activeSessionIsPrivate,
                            canGoBack = activeSessionState?.canGoBack == true,
                            canGoForward = activeSessionState?.canGoForward == true,
                            blockedCountInTab = sessionTelemetry?.blockedTrackersInSession ?: 0L,
                            overrides = effectiveOverrides,
                            appTheme = appChromeTheme,
                            translationStatus = activeSessionState?.translationStatus ?: PageTranslationStatus(),
                            isCurrentPageBookmarked = existingBookmark != null,
                            isLoading = activeSessionState?.isLoading == true,
                            onStopLoading = { activeSession?.stopLoading() },
                            historyProvider = { activeSession?.getNavigationHistory().orEmpty() },
                            onGoToHistoryOffset = { offset ->
                                activeSession?.goToHistoryOffset(offset)
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                            onAddToHomeScreen = if (
                                !isPrivateAperture &&
                                !activeSessionIsPrivate &&
                                cleanedCurrentUrl.isNotBlank() &&
                                FocalHomeScreenShortcut.isSupported(context)
                            ) {
                                {
                                    onAddToHomeScreen(
                                        HomeScreenRequest(
                                            session = activeSession,
                                            pageUrl = cleanedCurrentUrl,
                                            title = activeSessionState?.title.orEmpty(),
                                            favicon = activeSessionState?.favicon,
                                        ),
                                    )
                                    sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                }
                            } else {
                                null
                            },
                            onClearSiteData = {
                                sessionVm.clearActiveSiteData()
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                            currentTab = pageMenuTab,
                            onTabChange = onPageMenuTabChange,
                            onGoBack = {
                                activeSession?.goBack()
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                            onGoForward = {
                                activeSession?.goForward()
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                            onReload = {
                                sessionVm.reloadActiveTab()
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                            onCopyCleanLink = {
                                val cleaned = adblock.cleanTrackingUrl(rawUrl).cleanUrl
                                copyTextToClipboard(
                                    context = context,
                                    label = "Clean URL",
                                    text = cleaned,
                                    isSensitive = isPrivateAperture || activeSession?.isPrivate == true,
                                )
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                            onShareCleanLink = {
                                val cleaned = adblock.cleanTrackingUrl(rawUrl).cleanUrl
                                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, cleaned)
                                }
                                context.startActivity(Intent.createChooser(shareIntent, null))
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                            onSaveBookmark = {
                                if (cleanedCurrentUrl.isNotBlank()) {
                                    val currentSaved = existingBookmark
                                    if (currentSaved != null) {
                                        scope.launch(Dispatchers.IO) {
                                            databaseProvider().bookmarkDao().deleteBookmark(currentSaved.id)
                                            FocalWidgets.requestPinnedSitesRefresh(context)
                                        }
                                    } else {
                                        val now = System.currentTimeMillis()
                                        scope.launch(Dispatchers.IO) {
                                            databaseProvider().bookmarkDao().upsertBookmark(
                                                BookmarkEntity(
                                                    id = "bm-${UUID.randomUUID()}",
                                                    spaceId = activeSpaceId,
                                                    title = activeSessionState?.title?.ifBlank { cleanedCurrentUrl }
                                                        ?: cleanedCurrentUrl,
                                                    url = cleanedCurrentUrl,
                                                    createdAtEpochMs = now,
                                                    updatedAtEpochMs = now,
                                                ),
                                            )
                                            FocalWidgets.requestPinnedSitesRefresh(context)
                                        }
                                    }
                                }
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                            onOpenBookmarks = {
                                onBookmarksOpenedFromSwitcherChange(false)
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.Bookmarks)
                            },
                            onOpenReaderMode = {
                                activeSession?.extractReadableArticle { doc ->
                                    sessionVm.setOverlaySheet(ActiveOverlaySheet.Reader(doc))
                                }
                            },
                            onSummarizePage = {
                                onSummarizeActivePage(false)
                            },
                            onTranslatePage = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                onTranslateActivePage()
                            },
                            onFindInPage = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                onOpenFindInPage()
                            },
                            onToggleElementZapper = {
                                val nextActive = activeSessionState?.isElementZapperActive != true
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                activeSession?.setElementZapperActive(nextActive)
                            },
                            onPrintOrSavePdf = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                onPrintOrSavePdf()
                            },
                            onCaptureFullPageScreenshot = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                onCaptureFullPageScreenshot()
                            },
                            onSendTabToPairedDevices = if (canSendTabToDevices) {
                                {
                                    sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                    onSendActiveTabToPairedDevices()
                                }
                            } else {
                                null
                            },
                            pairedDevicesCount = syncUiState.peerDevices.size,
                            menuLayout = browserSettings.pageMenuLayout,
                            onSnoozeTab = if (
                                !isPrivateAperture && !activeSessionIsPrivate && cleanedCurrentUrl.isNotBlank()
                            ) {
                                { sessionVm.setOverlaySheet(ActiveOverlaySheet.SnoozeTab) }
                            } else {
                                null
                            },
                            onOpenHistory = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.History)
                            },
                            onOpenDownloads = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.Downloads)
                            },
                            onOpenGlobalSettings = {
                                onOpenGlobalSettings(SettingsSubPage.Root)
                            },
                            openInAppLabel = currentPageExternalApp?.actionLabel,
                            onOpenInApp = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                currentPageExternalApp?.let(onOpenResolvedAppFromUserAction)
                            },
                            onResetHiddenElements = {
                                onMutateSiteOverrides { cur ->
                                    cur.copy(hiddenCssSelectors = emptyList())
                                }
                            },
                            onUpdateSiteOverrides = { updated ->
                                if (updated.autoReaderMode && rawUrl.isNotBlank()) {
                                    onClearAutoReaderDismissalForUrl(rawUrl)
                                }
                                onMutateSiteOverrides { updated }
                            },
                            onMutateSiteOverrides = { transform ->
                                val updated = onMutateSiteOverrides(transform)
                                if (updated?.autoReaderMode == true && rawUrl.isNotBlank()) {
                                    onClearAutoReaderDismissalForUrl(rawUrl)
                                }
                            },
                            onUpdateAppTheme = onUpdateAppTheme,
                            onDismiss = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                        )
                    }

                    ActiveOverlaySheet.History -> {
                        val db = databaseProvider()
                        var historySearchQuery by remember { mutableStateOf("") }
                        val trimmedHistoryQuery = historySearchQuery.trim()
                        val recentHistory by remember(db) {
                            db.historyDao().observeRecentHistory(limit = 200)
                        }.collectAsStateWithLifecycle(initialValue = emptyList())
                        val searchedHistory by remember(db, trimmedHistoryQuery) {
                            if (trimmedHistoryQuery.isEmpty()) {
                                flowOf(emptyList())
                            } else {
                                db.historyDao().observeMatchingHistory(
                                    escapedQuery = escapeSqlLikePattern(trimmedHistoryQuery),
                                    limit = 200,
                                )
                            }
                        }.collectAsStateWithLifecycle(initialValue = emptyList())
                        val displayedHistory = if (trimmedHistoryQuery.isEmpty()) {
                            recentHistory
                        } else {
                            searchedHistory
                        }
                        val immutableHistory = remember(displayedHistory) {
                            displayedHistory.toImmutableList()
                        }
                        HistorySheet(
                            entries = immutableHistory,
                            searchQuery = historySearchQuery,
                            onSearchQueryChange = { historySearchQuery = it },
                            hasAnyHistory = recentHistory.isNotEmpty(),
                            onOpenUrl = { url ->
                                sessionVm.openUrlInTab(
                                    url = url,
                                    privateMode = isPrivateAperture,
                                    openInBackground = false,
                                    forceNewTab = false,
                                )
                            },
                            onDeleteEntry = { entryId ->
                                scope.launch(Dispatchers.IO) {
                                    db.historyDao().deleteById(entryId)
                                }
                            },
                            onClearAllHistory = {
                                scope.launch(Dispatchers.IO) {
                                    db.historyDao().clearAll()
                                }
                            },
                            onDismiss = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                        )
                    }

                    ActiveOverlaySheet.Downloads -> {
                        val db = databaseProvider()
                        val recentDownloads by remember(db) {
                            db.downloadRecordDao().observeRecentDownloads(limit = 100)
                        }.collectAsStateWithLifecycle(initialValue = emptyList())
                        val immutableDownloads = remember(recentDownloads) {
                            recentDownloads.toImmutableList()
                        }
                        DownloadsSheet(
                            downloads = immutableDownloads,
                            onOpenDownload = { record ->
                                val openedLocally = BrowserDownloadManager.openDownloadedFileOrFallback(
                                    context = context,
                                    record = record,
                                )
                                val isHttpUrl = record.url.startsWith("https://", ignoreCase = true) ||
                                    record.url.startsWith("http://", ignoreCase = true)
                                if (!openedLocally && isHttpUrl) {
                                    sessionVm.openUrlInTab(
                                        url = record.url,
                                        privateMode = isPrivateAperture,
                                        openInBackground = false,
                                        forceNewTab = true,
                                    )
                                }
                            },
                            onShareDownload = { record ->
                                BrowserDownloadManager.shareDownloadedFileOrUrl(
                                    context = context,
                                    record = record,
                                )
                            },
                            onDeleteDownload = { downloadId ->
                                scope.launch(Dispatchers.IO) {
                                    db.downloadRecordDao().deleteById(downloadId)
                                }
                            },
                            onClearAll = {
                                scope.launch(Dispatchers.IO) {
                                    db.downloadRecordDao().clearAll()
                                }
                            },
                            onCancelDownload = onCancelDownload,
                            onRetryDownload = onRetryDownload,
                            onRenameDownload = onRenameDownload,
                            onDismiss = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                        )
                    }

                    ActiveOverlaySheet.GlobalSettings -> {
                        val biometricAvailable = remember(context) {
                            FocalBiometricLock.isDeviceAuthenticationAvailable(context)
                        }
                        val appVersionName = remember(context) {
                            FocalReleaseUpdater.currentAppVersionName(context)
                        }
                        var activeAppIcon by remember(context) {
                            mutableStateOf(FocalAppIconManager.getActiveVariant(context))
                        }
                        GlobalSettingsSheet(
                            settings = browserSettings,
                            appTheme = appChromeTheme,
                            currentVersionName = appVersionName,
                            totalBlockedTrackers = totalBlockedTrackers,
                            biometricAvailable = biometricAvailable,
                            updateState = updateBannerState,
                            spaces = immutableSpaces,
                            aiSettingsState = aiSettingsUiState,
                            adblockFiltersState = adblockFiltersUiState,
                            passkeyStatus = passkeyStatusUiInfo,
                            syncState = syncUiState,
                            syncStatusMessage = syncStatusMessage,
                            syncEnabled = FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED,
                            currentSubPage = settingsSubPage,
                            onSubPageChange = onSettingsSubPageChange,
                            onUpdateSettings = { updated ->
                                // Security P1-2: require biometric auth before disabling Private Aperture lock
                                if (browserSettings.biometricPrivateLockEnabled && !updated.biometricPrivateLockEnabled) {
                                    FocalBiometricLock.authenticatePrivateAperture(
                                        activity = activity,
                                        onAuthenticated = { onUpdateBrowserSettings(updated) },
                                        onCancelledOrFailed = {},
                                    )
                                } else {
                                    onUpdateBrowserSettings(updated)
                                }
                            },
                            downloadFolderLabel = remember(browserSettings.downloadFolderUri) {
                                DownloadFolders.resolve(context, browserSettings.downloadFolderUri).label
                            },
                            onChooseDownloadFolder = onChooseDownloadFolder,
                            onUpdateAppTheme = onUpdateAppTheme,
                            onSetDefaultBrowser = rememberDefaultBrowserRequest(),
                            activeAppIcon = activeAppIcon,
                            onSelectAppIcon = { target ->
                                if (FocalAppIconManager.applyVariant(context, target)) {
                                    activeAppIcon = target
                                }
                            },
                            onToggleSpaceAutoTidy = { spaceId, enabled ->
                                sessionVm.setSpaceAutoTidyEnabled(spaceId, enabled)
                            },
                            onCreateSpace = { name, hex, autoTidy ->
                                sessionVm.createSpace(name, hex, autoTidy)
                            },
                            onUpdateSpace = { spaceId, name, hex, autoTidy ->
                                sessionVm.updateSpace(spaceId, name, hex, autoTidy)
                            },
                            onReorderSpaces = { orderedIds ->
                                sessionVm.reorderSpaces(orderedIds)
                            },
                            onDeleteSpace = { spaceId ->
                                sessionVm.deleteSpace(spaceId)
                            },
                            onStartSyncPairing = {
                                sessionVm.startBootstrapPairing()
                            },
                            onStageIncomingPairingUri = { uri ->
                                sessionVm.stageIncomingPairingUri(uri)
                            },
                            onSetSyncDeviceName = onSetSyncDeviceName,
                            onSetSyncRelayUrl = onSetSyncRelayUrl,
                            onReconnectSync = {
                                sessionVm.reconnectSync()
                            },
                            onUnpairSync = {
                                sessionVm.unpairSync()
                            },
                            onOpenPeerTab = { url ->
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                sessionVm.openUrlInTab(
                                    url = url,
                                    privateMode = false,
                                    openInBackground = false,
                                    forceNewTab = true,
                                )
                            },
                            onToggleFilterList = onToggleFilterList,
                            onAddCustomFilterList = onAddCustomFilterList,
                            onRemoveCustomFilterList = onRemoveCustomFilterList,
                            onRefreshFilterLists = onRefreshFilterLists,
                            onOpenPasskeySystemSettings = onOpenPasskeySystemSettings,
                            onSetAiEngineModeCloud = { assistantControllerProvider().setEngineModeCloud(it) },
                            onSetActiveAiProvider = { assistantControllerProvider().setActiveProvider(it) },
                            onSetReserveGeminiForDeepAnalysis = { assistantControllerProvider().setReserveGeminiForDeepAnalysis(it) },
                            onConnectGeminiKey = { assistantControllerProvider().connectGeminiKey(it) },
                            onDisconnectGemini = { assistantControllerProvider().disconnectGemini() },
                            onOpenGeminiKeyPage = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                sessionVm.openUrlInTab(
                                    url = CloudAiConnectionManager.GEMINI_GET_KEY_URL,
                                    privateMode = false,
                                    forceNewTab = true,
                                )
                            },
                            onStartOpenRouterOAuth = {
                                val authUrl = assistantControllerProvider().startOpenRouterOAuth()
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                sessionVm.openUrlInTab(
                                    url = authUrl,
                                    privateMode = false,
                                    forceNewTab = true,
                                )
                                onOpenRouterOAuthTabStarted(sessionVm.selectedTabId.value)
                            },
                            onConnectOpenRouterKey = { assistantControllerProvider().connectOpenRouterKey(it) },
                            onDisconnectOpenRouter = { assistantControllerProvider().disconnectOpenRouter() },
                            onSelectOpenRouterModel = { assistantControllerProvider().selectOpenRouterModel(it) },
                            onOpenOpenRouterPrivacyPage = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                sessionVm.openUrlInTab(
                                    url = CloudAiConnectionManager.OPENROUTER_PRIVACY_URL,
                                    privateMode = false,
                                    forceNewTab = true,
                                )
                            },
                            onClearBrowsingData = {
                                sessionVm.clearBrowsingData(context)
                            },
                            onCheckForUpdates = onRunManualUpdateCheck,
                            onInstallUpdate = onStartInAppUpdate,
                            onCancelUpdate = onCancelInAppUpdate,
                            onGrantInstallPermission = onRequestInstallPermission,
                            onDismiss = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                        )
                    }

                    is ActiveOverlaySheet.Reader -> {
                        val readerPageUrl = activeSessionState?.url.orEmpty()
                        ReaderModeView(
                            document = currentOverlay.document,
                            siteDomain = currentOrigin,
                            initialPreferences = effectiveReaderPrefs,
                            autoReaderEnabled = effectiveOverrides.autoReaderMode,
                            canPersistForDomain = !activeSessionIsPrivate && currentOrigin.isNotBlank(),
                            isPrivate = activeSessionIsPrivate,
                            onPreferencesChanged = { updatedPrefs ->
                                onUpdateReaderPreferences(updatedPrefs)
                                if (!activeSessionIsPrivate) {
                                    onMutateSiteOverrides { cur ->
                                        ReaderSitePreferencesResolver.applyToOverrides(
                                            baseOverrides = cur,
                                            preferences = updatedPrefs,
                                        )
                                    }
                                }
                            },
                            onToggleAutoReader = { enabled ->
                                if (enabled && readerPageUrl.isNotBlank()) {
                                    onClearAutoReaderDismissalForUrl(readerPageUrl)
                                }
                                onMutateSiteOverrides { cur ->
                                    cur.copy(autoReaderMode = enabled)
                                }
                            },
                            onCopyMarkdown = { markdown ->
                                copyTextToClipboard(
                                    context = context,
                                    label = "Article",
                                    text = markdown,
                                    isSensitive = activeSessionIsPrivate,
                                )
                            },
                            onCloseReader = {
                                if (readerPageUrl.isNotBlank()) {
                                    onDismissAutoReaderForUrl(readerPageUrl)
                                }
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                        )
                    }

                    ActiveOverlaySheet.PinchSummary -> {
                        val assistant = assistantControllerProvider()
                        val unpinchAndClose: () -> Unit = {
                            onCancelActiveSummarization()
                            sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            scope.launch {
                                Animatable(pinchProgressState.floatValue).animateTo(
                                    targetValue = 0f,
                                    animationSpec = FocalMotion.pinchSnapSpring(),
                                ) {
                                    pinchProgressState.floatValue = value
                                }
                            }
                        }

                        PageAssistantSheet(
                            state = assistantUiState,
                            onJumpToParagraph = { paraId ->
                                assistant.collapseForCitation(paraId)
                                scope.launch {
                                    Animatable(pinchProgressState.floatValue).animateTo(
                                        targetValue = 0f,
                                        animationSpec = FocalMotion.pinchSnapSpring(),
                                    ) {
                                        pinchProgressState.floatValue = value
                                    }
                                }
                                activeSession?.scrollToGroundedParagraph(paraId)
                            },
                            onRestoreFromCitation = {
                                assistant.restoreFromCitation()
                            },
                            onAskFollowUp = { question ->
                                assistant.askFollowUp(question)
                            },
                            onRetry = { assistant.retrySummary() },
                            onRetryTurn = { turnId -> assistant.retryTurn(turnId) },
                            onUseOnDevice = { assistant.useOnDevice() },
                            onConsentPrivateCloudOnce = { assistant.consentPrivateCloudOnce() },
                            onDeclinePrivateCloud = { assistant.declinePrivateCloud() },
                            onOpenAiSettings = {
                                onCancelActiveSummarization()
                                pinchProgressState.floatValue = 0f
                                onOpenGlobalSettings(SettingsSubPage.Ai)
                            },
                            onOpenOpenRouterPrivacy = {
                                unpinchAndClose()
                                sessionVm.openUrlInTab(
                                    url = CloudAiConnectionManager.OPENROUTER_PRIVACY_URL,
                                    privateMode = false,
                                    forceNewTab = true,
                                )
                            },
                            onDismissConnectPrompt = { assistant.dismissConnectPrompt() },
                            onRunDeepAnalysis = { assistant.runDeepAnalysis() },
                            onToggleOneOffHydrogenFollowUp = { assistant.toggleOneOffHydrogenFollowUp() },
                            onDismiss = unpinchAndClose,
                        )
                    }

                    is ActiveOverlaySheet.LinkPeek -> {
                        val adblock = adblockControllerProvider()
                        val rawCleaned = remember(currentOverlay.rawUrl) {
                            adblock.cleanTrackingUrl(currentOverlay.rawUrl)
                        }
                        val effectiveCleaned = remember(rawCleaned, browserSettings.deAmpEnabled) {
                            if (!browserSettings.deAmpEnabled) {
                                rawCleaned to false
                            } else {
                                val deAmped = adblock.deampUrl(rawCleaned.cleanUrl)
                                if (deAmped.wasDeAmped) {
                                    rawCleaned.copy(cleanUrl = deAmped.url) to true
                                } else {
                                    rawCleaned to false
                                }
                            }
                        }
                        val cleaned = effectiveCleaned.first
                        val wasDeAmped = effectiveCleaned.second
                        val normalizedRaw = currentOverlay.rawUrl.trim()
                        val normalizedImage = currentOverlay.imageUrl?.trim()?.takeIf { it.isNotBlank() }
                        val isImageOnly = normalizedImage != null && normalizedRaw == normalizedImage
                        val isAuthOrOAuth = !isImageOnly && (
                            OAuthUrlDetector.isAuthOrOAuthUrl(normalizedRaw) ||
                                OAuthUrlDetector.isAuthOrOAuthUrl(cleaned.cleanUrl)
                            )
                        // Phase-2 Perf #2 + Privacy P0: Only directly promote live sessions when
                        // already inside Private Aperture (shared ephemeral profile). In Regular
                        // mode, keep unconfirmed peeks strictly isolated in `focal_link_peek` so
                        // long-pressing untrusted links never sends default cookies or breaks
                        // "Open in Private Tab".
                        val peekSession = remember(cleaned.cleanUrl, isPrivateAperture, isImageOnly, isAuthOrOAuth) {
                            if (!isPrivateAperture || isImageOnly || isAuthOrOAuth) {
                                null
                            } else {
                                sessionVm.createLinkPeekSession(
                                    url = cleaned.cleanUrl,
                                    isPrivate = true,
                                )
                            }
                        }

                        var peekExternalApp by remember(cleaned.cleanUrl) {
                            mutableStateOf<ExternalAppResolution?>(null)
                        }
                        LaunchedEffect(cleaned.cleanUrl) {
                            peekExternalApp = if (OAuthUrlDetector.isAuthOrOAuthUrl(cleaned.cleanUrl)) {
                                null
                            } else {
                                withContext(Dispatchers.Default) {
                                    ExternalAppLinkResolver.resolveForUrl(context, cleaned.cleanUrl)
                                        ?.takeIf { it.hasMatchingApp }
                                }
                            }
                        }
                        LinkPeekSheet(
                            rawUrl = currentOverlay.rawUrl,
                            cleanedResult = cleaned,
                            adblockController = adblock,
                            imageUrl = currentOverlay.imageUrl,
                            gpcEnabled = browserSettings.globalPrivacyControlEnabled,
                            blockCookieBanners = browserSettings.blockCookieBanners,
                            peekSession = peekSession,
                            wasDeAmped = wasDeAmped,
                            onPromoteSession = { livePeekSession, openInBackground ->
                                sessionVm.promoteLinkPeekSession(
                                    session = livePeekSession,
                                    fallbackUrl = cleaned.cleanUrl,
                                    openInBackground = openInBackground,
                                )
                            },
                            onOpenInBackgroundTab = { cleanUrl ->
                                sessionVm.openUrlInTab(
                                    url = cleanUrl,
                                    privateMode = isPrivateAperture,
                                    openInBackground = true,
                                    forceNewTab = true,
                                )
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                            onExpandFullTab = { cleanUrl ->
                                sessionVm.openUrlInTab(
                                    url = cleanUrl,
                                    privateMode = isPrivateAperture,
                                    openInBackground = false,
                                    forceNewTab = false,
                                )
                            },
                            onOpenInPrivateTab = { cleanUrl ->
                                onRequestPrivateAperture(true) {
                                    sessionVm.openUrlInTab(
                                        url = cleanUrl,
                                        privateMode = true,
                                        openInBackground = false,
                                        forceNewTab = true,
                                    )
                                }
                            },
                            onCopyLink = { targetUrl ->
                                copyTextToClipboard(
                                    context = context,
                                    label = "Clean URL",
                                    text = targetUrl,
                                    isSensitive = isPrivateAperture || activeSession?.isPrivate == true,
                                )
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                            onShareLink = { targetUrl ->
                                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, targetUrl)
                                }
                                context.startActivity(Intent.createChooser(shareIntent, null))
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                            onSaveImage = { imgUrl ->
                                onSaveImageToDownloads(imgUrl)
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                            openInAppLabel = peekExternalApp?.actionLabel,
                            onOpenInApp = peekExternalApp?.let { resolvedApp ->
                                {
                                    sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                                    onOpenResolvedAppFromUserAction(resolvedApp)
                                }
                            },
                            onDismiss = {
                                sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                            },
                        )
                    }
                }
            }

            // Non-intrusive Smoked Glass Update Pill when a newer GitHub Release is ready
            val shouldShowUpdatePill = !isPrivateAperture &&
                overlaySheet == ActiveOverlaySheet.None &&
                when (val state = updateBannerState) {
                    is UpdateBannerState.Available -> state.tagName != dismissedUpdatePillTag
                    is UpdateBannerState.PermissionRequired -> state.tagName != dismissedUpdatePillTag
                    is UpdateBannerState.Downloading,
                    is UpdateBannerState.Verifying,
                    is UpdateBannerState.Installing,
                    -> true
                    else -> false
                }
            if (shouldShowUpdatePill) {
                FocalUpdateAvailablePill(
                    updateState = updateBannerState,
                    onStartUpdate = onStartInAppUpdate,
                    onCancelUpdate = onCancelInAppUpdate,
                    onGrantPermission = onRequestInstallPermission,
                    onDismissPill = onDismissUpdatePill,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 10.dp, start = 16.dp, end = 16.dp),
                )
            } else if (
                overlaySheet == ActiveOverlaySheet.None &&
                downloadBannerNotice != null
            ) {
                FocalDownloadStartedPill(
                    notice = downloadBannerNotice,
                    showDownloadsButton = !isPrivateAperture,
                    onOpenFile = { record ->
                        onDismissDownloadBanner()
                        BrowserDownloadManager.openDownloadedFileOrFallback(context, record)
                    },
                    onOpenDownloads = {
                        onDismissDownloadBanner()
                        sessionVm.setOverlaySheet(ActiveOverlaySheet.Downloads)
                    },
                    onDismiss = onDismissDownloadBanner,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 10.dp, start = 16.dp, end = 16.dp),
                )
            }

            // Native Site Permission Confirmation Sheet (Camera, Mic, Location, Protected Media)
            if (pendingSitePermission != null) {
                SitePermissionPromptSheet(
                    origin = pendingSitePermission.origin,
                    resources = pendingSitePermission.resources,
                    onAllow = { onResolvePendingSitePermission(true) },
                    onDeny = { onResolvePendingSitePermission(false) },
                )
            }

            // Native External App Handoff Confirmation Sheet (Play Store, YouTube, Spotify, UPI, etc.)
            if (pendingExternalAppPrompt != null) {
                val promptResolution = pendingExternalAppPrompt.resolution
                ExternalAppPromptSheet(
                    appName = promptResolution.promptAppName,
                    displayUrl = ExternalAppLinkResolver.formatDisplayUrl(
                        rawUrl = promptResolution.url,
                        fallbackIntent = promptResolution.launchIntent,
                    ),
                    isPrivateAperture = isPrivateAperture,
                    canRememberAlways = !isPrivateAperture && activeSession?.isPrivate != true &&
                        browserSettings.externalAppLinksMode != ExternalAppLinksMode.ALWAYS,
                    onOpenApp = onConfirmExternalAppPrompt,
                    onStayInBrowser = onStayInBrowserExternalAppPrompt,
                    onDismiss = onDismissExternalAppPrompt,
                )
            }

            // Explicit SAS & Relay Host Confirmation Sheet for focal-pair:// intents (P0-6)
            if (FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED && pendingPairingRequest != null) {
                IncomingPairingConfirmationModal(
                    request = pendingPairingRequest,
                    onConfirmAndPair = { sessionVm.confirmPendingPairing() },
                    onCancel = { sessionVm.dismissPendingPairing() },
                )
            }
        }
    }
}
