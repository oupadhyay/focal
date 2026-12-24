package app.focal.feature.reader

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.focal.database.SpaceEntity
import app.focal.design.AppChromeTheme
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalGeometry
import app.focal.design.FocalGlyphs
import app.focal.design.FocalGroupedCard
import app.focal.design.FocalHairlineDivider
import app.focal.design.FocalMenuRow
import app.focal.design.FocalMotion
import app.focal.design.FocalSheetGrabber
import app.focal.design.FocalTheme
import app.focal.design.GestureLeaseOwner
import app.focal.design.GestureLeaseToken
import app.focal.design.LocalGestureLeaseController
import app.focal.design.LocalHighlightedRowTitle
import app.focal.design.consumeClicks
import app.focal.design.focalSheetEntrance
import app.focal.design.shaders.SmokedGlassBox
import app.focal.sync.SyncSessionUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Decoupled UI state for Focal's native in-app GitHub Releases self-updater.
 */
@Immutable
sealed interface UpdateBannerState {
    data object Idle : UpdateBannerState
    data object Checking : UpdateBannerState
    data class UpToDate(val currentVersion: String) : UpdateBannerState
    data class Available(
        val tagName: String,
        val releaseName: String,
        val notes: String,
        val sizeBytes: Long = 0L,
        val isDownloading: Boolean = false,
    ) : UpdateBannerState
    data class Downloading(
        val tagName: String,
        val progress: Float,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : UpdateBannerState
    data class Verifying(val tagName: String) : UpdateBannerState
    data class PermissionRequired(val tagName: String) : UpdateBannerState
    data class Installing(val tagName: String) : UpdateBannerState
    data class Error(val message: String) : UpdateBannerState
}

/**
 * Navigation destinations inside [GlobalSettingsSheet], keeping the root Settings hub compact
 * with dedicated sub-pages for Search Engine, Appearance (including Spaces Manager), Sync &
 * Devices, AI (Engine / Connections / Privacy), Privacy & Security (including Adblock Filter Lists),
 * and About.
 */
enum class SettingsSubPage(
    val title: String,
    val parent: SettingsSubPage? = null,
) {
    Root("Settings", parent = null),
    SearchEngine("Search Engine", parent = Root),
    Appearance("Appearance", parent = Root),
    SpacesManager("Spaces", parent = Appearance),
    PageMenu("Page Menu", parent = Appearance),
    Downloads("Downloads", parent = Root),
    SyncAndDevices("Sync & Devices", parent = Root),
    Ai("AI", parent = Root),
    AiEngine("Engine", parent = Ai),
    AiConnections("Connections", parent = Ai),
    AiPrivacy("Privacy", parent = Ai),
    PrivacyAndSecurity("Privacy & Security", parent = Root),
    AdblockFilters("Adblock Filter Lists", parent = PrivacyAndSecurity),
    About("About", parent = Root),
    ;

    val depth: Int
        get() = when {
            parent == null -> 0
            parent.parent == null -> 1
            else -> 2
        }
}

/**
 * Global Browser Settings Smoked Glass Sheet.
 *
 * Displays a compact root hub (`Search Engine`, `Appearance`, `Sync & Devices`, `AI`,
 * `Privacy & Security`, `About`) that transitions smoothly into dedicated sub-pages.
 */
@Composable
fun GlobalSettingsSheet(
    settings: FocalBrowserSettings,
    appTheme: AppChromeTheme,
    currentVersionName: String,
    totalBlockedTrackers: Long = 0L,
    biometricAvailable: Boolean = true,
    updateState: UpdateBannerState = UpdateBannerState.Idle,
    spaces: List<SpaceEntity> = emptyList(),
    aiSettingsState: AiSettingsUiState = AiSettingsUiState(),
    adblockFiltersState: AdblockFiltersUiState = AdblockFiltersUiState(),
    passkeyStatus: PasskeyStatusUiInfo? = null,
    syncState: SyncSessionUiState = SyncSessionUiState(),
    syncStatusMessage: String? = null,
    syncEnabled: Boolean = true,
    currentSubPage: SettingsSubPage? = null,
    onSubPageChange: ((SettingsSubPage) -> Unit)? = null,
    initialSubPage: SettingsSubPage = SettingsSubPage.Root,
    onUpdateSettings: (FocalBrowserSettings) -> Unit,
    onUpdateAppTheme: (AppChromeTheme) -> Unit,
    activeAppIcon: app.focal.design.FocalAppIconVariant = app.focal.design.FocalAppIconVariant.OBSIDIAN,
    onSelectAppIcon: ((app.focal.design.FocalAppIconVariant) -> Unit)? = null,
    onSetDefaultBrowser: (() -> Unit)? = null,
    onToggleSpaceAutoTidy: (spaceId: String, enabled: Boolean) -> Unit = { _, _ -> },
    onCreateSpace: ((name: String, ambientHex: String, autoTidyEnabled: Boolean) -> Unit)? = null,
    onUpdateSpace: ((spaceId: String, name: String, ambientHex: String, autoTidyEnabled: Boolean) -> Unit)? = null,
    onReorderSpaces: ((orderedSpaceIds: List<String>) -> Unit)? = null,
    onDeleteSpace: ((spaceId: String) -> Unit)? = null,
    onStartSyncPairing: () -> Unit = {},
    onStageIncomingPairingUri: (String) -> Unit = {},
    onSetSyncDeviceName: (String) -> Unit = {},
    onSetSyncRelayUrl: (String) -> Unit = {},
    onReconnectSync: () -> Unit = {},
    onUnpairSync: () -> Unit = {},
    onOpenPeerTab: ((String) -> Unit)? = null,
    onToggleFilterList: ((listId: String, enabled: Boolean) -> Unit)? = null,
    onAddCustomFilterList: ((name: String, url: String) -> Unit)? = null,
    onRemoveCustomFilterList: ((listId: String) -> Unit)? = null,
    onRefreshFilterLists: (() -> Unit)? = null,
    onOpenPasskeySystemSettings: (() -> Unit)? = null,
    onSetAiEngineModeCloud: (Boolean) -> Unit = {},
    onSetActiveAiProvider: (String) -> Unit = {},
    onSetReserveGeminiForDeepAnalysis: (Boolean) -> Unit = {},
    onConnectGeminiKey: (String) -> Unit = {},
    onDisconnectGemini: () -> Unit = {},
    onOpenGeminiKeyPage: () -> Unit = {},
    onStartOpenRouterOAuth: () -> Unit = {},
    onConnectOpenRouterKey: (String) -> Unit = {},
    onDisconnectOpenRouter: () -> Unit = {},
    onSelectOpenRouterModel: (String) -> Unit = {},
    onOpenOpenRouterPrivacyPage: () -> Unit = {},
    downloadFolderLabel: String = "Downloads",
    onChooseDownloadFolder: (() -> Unit)? = null,
    onClearBrowsingData: () -> Unit,
    onCheckForUpdates: () -> Unit,
    onInstallUpdate: () -> Unit,
    onCancelUpdate: () -> Unit = {},
    onGrantInstallPermission: () -> Unit = {},
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val gestureLease = LocalGestureLeaseController.current
    val sheetGlassTint = rememberUpdatedState(colors.effectiveSheetGlass)
    val latestOnDismiss by rememberUpdatedState(onDismiss)

    var internalSubPage by remember(initialSubPage) { mutableStateOf(initialSubPage) }
    val rawSubPage = currentSubPage ?: internalSubPage
    val activeSubPage = if (!syncEnabled && rawSubPage == SettingsSubPage.SyncAndDevices) {
        SettingsSubPage.Root
    } else {
        rawSubPage
    }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var highlightedRowTitle by remember { mutableStateOf<String?>(null) }
    val focusManager = LocalFocusManager.current
    val navigateSubPage: (SettingsSubPage) -> Unit = { target ->
        highlightedRowTitle = null
        val safeTarget = if (!syncEnabled && target == SettingsSubPage.SyncAndDevices) {
            SettingsSubPage.Root
        } else {
            target
        }
        if (onSubPageChange != null) {
            onSubPageChange(safeTarget)
        } else {
            internalSubPage = safeTarget
        }
    }

    var internalDismissDragPx by remember { mutableFloatStateOf(0f) }
    val dismissSettleScope = rememberCoroutineScope()
    val dismissSettleAnim = remember { Animatable(0f) }

    var clearedGeneration by remember { mutableIntStateOf(0) }
    var showClearedConfirmation by remember { mutableStateOf(false) }

    LaunchedEffect(clearedGeneration) {
        if (clearedGeneration > 0) {
            showClearedConfirmation = true
            delay(2_000L)
            showClearedConfirmation = false
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        // Keep backdrop dismiss scrim as a sibling behind the sheet so clickable mergeDescendants
        // never swallows non-clickable descendant testTags (e.g., segmented pills & section controls).
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.52f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        )
        SmokedGlassBox(
            shape = FocalGeometry.SheetOuterShape,
            glassTintState = sheetGlassTint,
            borderSpecular = colors.borderSpecular,
            modifier = Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                .widthIn(max = 580.dp)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp)
                .navigationBarsPadding()
                .imePadding()
                .testTag("global_settings_sheet")
                .focalSheetEntrance(riseDp = 18.dp)
                .shadow(
                    elevation = 24.dp,
                    shape = FocalGeometry.SheetOuterShape,
                    ambientColor = Color.Black.copy(alpha = 0.45f),
                    spotColor = Color.Black.copy(alpha = 0.55f),
                )
                .graphicsLayer {
                    translationY = (internalDismissDragPx + dismissSettleAnim.value).coerceAtLeast(0f)
                }
                .pointerInput(gestureLease) {
                    var dragLeaseToken: GestureLeaseToken? = null
                    try {
                        detectVerticalDragGestures(
                            onDragStart = {
                                dragLeaseToken = gestureLease?.tryAcquire(GestureLeaseOwner.SHEET_DRAG)
                                val pendingSettle = dismissSettleAnim.value
                                if (pendingSettle > 0f) {
                                    internalDismissDragPx += pendingSettle
                                    dismissSettleScope.launch { dismissSettleAnim.snapTo(0f) }
                                }
                            },
                            onDragEnd = {
                                val stillValid = gestureLease == null || gestureLease.isValid(dragLeaseToken)
                                gestureLease?.release(dragLeaseToken)
                                dragLeaseToken = null
                                val dragged = internalDismissDragPx
                                internalDismissDragPx = 0f
                                if (stillValid && dragged > 120.dp.toPx()) {
                                    latestOnDismiss()
                                } else if (dragged > 0f) {
                                    dismissSettleScope.launch {
                                        dismissSettleAnim.snapTo(dragged)
                                        dismissSettleAnim.animateTo(
                                            targetValue = 0f,
                                            animationSpec = FocalMotion.spacesSheetSpring(),
                                        )
                                    }
                                }
                            },
                            onDragCancel = {
                                gestureLease?.release(dragLeaseToken)
                                dragLeaseToken = null
                                val dragged = internalDismissDragPx
                                internalDismissDragPx = 0f
                                if (dragged > 0f) {
                                    dismissSettleScope.launch {
                                        dismissSettleAnim.snapTo(dragged)
                                        dismissSettleAnim.animateTo(
                                            targetValue = 0f,
                                            animationSpec = FocalMotion.spacesSheetSpring(),
                                        )
                                    }
                                }
                            },
                            onVerticalDrag = { change, dragAmount ->
                                if (gestureLease != null && !gestureLease.isValid(dragLeaseToken)) {
                                    internalDismissDragPx = 0f
                                    return@detectVerticalDragGestures
                                }
                                if (dragAmount > 0f || internalDismissDragPx > 0f) {
                                    change.consume()
                                    internalDismissDragPx = (internalDismissDragPx + dragAmount).coerceAtLeast(0f)
                                }
                            },
                        )
                    } finally {
                        gestureLease?.release(dragLeaseToken)
                    }
                }
                .consumeClicks(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                FocalSheetGrabber(
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )

                // Header Row (`Settings` or `← SubPageTitle` · `Done`)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        if (activeSubPage == SettingsSubPage.Root) {
                            Icon(
                                imageVector = FocalGlyphs.Sliders,
                                contentDescription = null,
                                tint = colors.inkPrimary,
                                modifier = Modifier.size(18.dp),
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .testTag("settings_subpage_back")
                                    .clickable(role = Role.Button) {
                                        navigateSubPage(activeSubPage.parent ?: SettingsSubPage.Root)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(30.dp)
                                        .clip(CircleShape)
                                        .background(colors.inkPrimary.copy(alpha = 0.08f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = FocalGlyphs.ArrowLeft,
                                        contentDescription = "Back",
                                        tint = colors.inkPrimary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                        Text(
                            text = activeSubPage.title,
                            style = typography.sheetTitle,
                            color = colors.inkPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Spacer(Modifier.width(8.dp))

                    SettingsPillButton(
                        label = "Done",
                        active = false,
                        onClick = onDismiss,
                    )
                }

                // Animated Hub <-> Sub-Page Body
                AnimatedContent(
                    targetState = activeSubPage,
                    transitionSpec = {
                        val enteringSubPage = targetState.depth > initialState.depth
                        if (enteringSubPage) {
                            (slideInHorizontally(
                                animationSpec = tween(190, easing = FastOutSlowInEasing),
                                initialOffsetX = { it / 5 },
                            ) + fadeIn(tween(160))) togetherWith
                                (slideOutHorizontally(
                                    animationSpec = tween(150, easing = FastOutSlowInEasing),
                                    targetOffsetX = { -it / 6 },
                                ) + fadeOut(tween(115)))
                        } else {
                            (slideInHorizontally(
                                animationSpec = tween(190, easing = FastOutSlowInEasing),
                                initialOffsetX = { -it / 5 },
                            ) + fadeIn(tween(160))) togetherWith
                                (slideOutHorizontally(
                                    animationSpec = tween(150, easing = FastOutSlowInEasing),
                                    targetOffsetX = { it / 6 },
                                ) + fadeOut(tween(115)))
                        } using SizeTransform(clip = false)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    label = "FocalSettingsSubPage",
                ) { page ->
                    CompositionLocalProvider(
                        LocalHighlightedRowTitle provides highlightedRowTitle.takeIf { page != SettingsSubPage.Root },
                    ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        when (page) {
                            SettingsSubPage.Root -> {
                                SettingsSearchField(query = searchQuery, onQueryChange = { searchQuery = it })
                                if (searchQuery.isNotBlank()) {
                                    SettingsSearchResults(
                                        query = searchQuery,
                                        isAvailable = { entry ->
                                            when (entry.title) {
                                                "Manage Spaces" -> onCreateSpace != null
                                                "Auto-Tidy by Category" -> spaces.isNotEmpty()
                                                "App Icon" -> onSelectAppIcon != null
                                                else -> true
                                            }
                                        },
                                        onOpen = { entry ->
                                            focusManager.clearFocus()
                                            navigateSubPage(entry.page)
                                            highlightedRowTitle = entry.title
                                        },
                                    )
                                } else SettingsRootHub(
                                    settings = settings,
                                    appTheme = appTheme,
                                    currentVersionName = currentVersionName,
                                    biometricAvailable = biometricAvailable,
                                    updateState = updateState,
                                    spaces = spaces,
                                    syncState = syncState,
                                    syncEnabled = syncEnabled,
                                    aiSubtitle = aiSettingsState.summarySubtitle,
                                    onSelectPage = navigateSubPage,
                                    onSetDefaultBrowser = onSetDefaultBrowser,
                                )
                            }

                            SettingsSubPage.SearchEngine -> {
                                SearchEngineSubPage(
                                    settings = settings,
                                    onUpdateSettings = onUpdateSettings,
                                )
                            }

                            SettingsSubPage.Appearance -> {
                                AppearanceSubPage(
                                    settings = settings,
                                    appTheme = appTheme,
                                    spaces = spaces,
                                    onUpdateSettings = onUpdateSettings,
                                    onUpdateAppTheme = onUpdateAppTheme,
                                    onToggleSpaceAutoTidy = onToggleSpaceAutoTidy,
                                    onOpenSpacesManager = if (onCreateSpace != null) {
                                        { navigateSubPage(SettingsSubPage.SpacesManager) }
                                    } else {
                                        null
                                    },
                                    onOpenPageMenuSettings = { navigateSubPage(SettingsSubPage.PageMenu) },
                                    activeAppIcon = activeAppIcon,
                                    onSelectAppIcon = onSelectAppIcon,
                                )
                            }

                            SettingsSubPage.PageMenu -> {
                                PageMenuSettingsSubPage(settings = settings, onUpdateSettings = onUpdateSettings)
                            }

                            SettingsSubPage.Downloads -> {
                                DownloadsSettingsSubPage(
                                    settings = settings,
                                    aiState = aiSettingsState,
                                    folderLabel = downloadFolderLabel,
                                    onUpdateSettings = onUpdateSettings,
                                    onChooseFolder = onChooseDownloadFolder ?: {},
                                    onOpenAiPage = navigateSubPage,
                                )
                            }

                            SettingsSubPage.SpacesManager -> {
                                SpacesManagerSubPage(
                                    spaces = spaces,
                                    onCreateSpace = onCreateSpace ?: { _, _, _ -> },
                                    onUpdateSpace = onUpdateSpace ?: { _, _, _, _ -> },
                                    onReorderSpaces = onReorderSpaces ?: {},
                                    onDeleteSpace = onDeleteSpace ?: {},
                                )
                            }

                            SettingsSubPage.SyncAndDevices -> {
                                if (syncEnabled) {
                                    SyncSettingsSubPage(
                                        syncState = syncState,
                                        statusMessage = syncStatusMessage,
                                        onStartOrRotatePairing = onStartSyncPairing,
                                        onStageIncomingPairingUri = onStageIncomingPairingUri,
                                        onSetDeviceName = onSetSyncDeviceName,
                                        onSetRelayUrl = onSetSyncRelayUrl,
                                        onReconnect = onReconnectSync,
                                        onUnpair = onUnpairSync,
                                        onOpenPeerTab = onOpenPeerTab,
                                    )
                                } else {
                                    SettingsRootHub(
                                        settings = settings,
                                        appTheme = appTheme,
                                        currentVersionName = currentVersionName,
                                        biometricAvailable = biometricAvailable,
                                        updateState = updateState,
                                        spaces = spaces,
                                        syncState = syncState,
                                        syncEnabled = false,
                                        aiSubtitle = aiSettingsState.summarySubtitle,
                                        onSelectPage = navigateSubPage,
                                        onSetDefaultBrowser = onSetDefaultBrowser,
                                    )
                                }
                            }

                            SettingsSubPage.Ai -> {
                                AiSettingsHubPage(
                                    state = aiSettingsState,
                                    onSelectPage = navigateSubPage,
                                )
                            }

                            SettingsSubPage.AiEngine -> {
                                AiEngineSubPage(
                                    state = aiSettingsState,
                                    onSetEngineModeCloud = onSetAiEngineModeCloud,
                                    onSetReserveGeminiForDeepAnalysis = onSetReserveGeminiForDeepAnalysis,
                                    onSelectOpenRouterModel = onSelectOpenRouterModel,
                                    onOpenConnections = { navigateSubPage(SettingsSubPage.AiConnections) },
                                )
                            }

                            SettingsSubPage.AiConnections -> {
                                AiConnectionsSubPage(
                                    state = aiSettingsState,
                                    onSetActiveProvider = onSetActiveAiProvider,
                                    onConnectGeminiKey = onConnectGeminiKey,
                                    onDisconnectGemini = onDisconnectGemini,
                                    onOpenGeminiKeyPage = onOpenGeminiKeyPage,
                                    onStartOpenRouterOAuth = onStartOpenRouterOAuth,
                                    onConnectOpenRouterKey = onConnectOpenRouterKey,
                                    onDisconnectOpenRouter = onDisconnectOpenRouter,
                                )
                            }

                            SettingsSubPage.AiPrivacy -> {
                                AiPrivacySubPage(
                                    onOpenOpenRouterPrivacyPage = onOpenOpenRouterPrivacyPage,
                                )
                            }

                            SettingsSubPage.PrivacyAndSecurity -> {
                                PrivacyAndSecuritySubPage(
                                    settings = settings,
                                    biometricAvailable = biometricAvailable,
                                    showClearedConfirmation = showClearedConfirmation,
                                    adblockFiltersState = adblockFiltersState,
                                    passkeyStatus = passkeyStatus,
                                    onUpdateSettings = onUpdateSettings,
                                    onOpenAdblockFilters = if (onToggleFilterList != null || adblockFiltersState.lists.isNotEmpty()) {
                                        { navigateSubPage(SettingsSubPage.AdblockFilters) }
                                    } else {
                                        null
                                    },
                                    onOpenPasskeySystemSettings = onOpenPasskeySystemSettings,
                                    onClearBrowsingData = {
                                        onClearBrowsingData()
                                        clearedGeneration += 1
                                    },
                                )
                            }

                            SettingsSubPage.AdblockFilters -> {
                                AdblockFiltersSubPage(
                                    settings = settings,
                                    filtersState = adblockFiltersState,
                                    onUpdateSettings = onUpdateSettings,
                                    onToggleFilterList = onToggleFilterList ?: { _, _ -> },
                                    onAddCustomFilterList = onAddCustomFilterList ?: { _, _ -> },
                                    onRemoveCustomFilterList = onRemoveCustomFilterList ?: {},
                                    onRefreshFilterLists = onRefreshFilterLists ?: {},
                                )
                            }

                            SettingsSubPage.About -> {
                                AboutSubPage(
                                    settings = settings,
                                    currentVersionName = currentVersionName,
                                    totalBlockedTrackers = totalBlockedTrackers,
                                    updateState = updateState,
                                    onUpdateSettings = onUpdateSettings,
                                    onCheckForUpdates = onCheckForUpdates,
                                    onInstallUpdate = onInstallUpdate,
                                    onCancelUpdate = onCancelUpdate,
                                    onGrantInstallPermission = onGrantInstallPermission,
                                )
                            }
                        }
                    }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsRootHub(
    settings: FocalBrowserSettings,
    appTheme: AppChromeTheme,
    currentVersionName: String,
    biometricAvailable: Boolean,
    updateState: UpdateBannerState,
    spaces: List<SpaceEntity>,
    syncState: SyncSessionUiState,
    syncEnabled: Boolean = true,
    aiSubtitle: String,
    onSelectPage: (SettingsSubPage) -> Unit,
    onSetDefaultBrowser: (() -> Unit)? = null,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography

    val appearanceSummary = remember(appTheme, settings.externalAppLinksMode, spaces) {
        val disabledTidyCount = spaces.count { !it.autoTidyEnabled }
        when {
            spaces.isNotEmpty() && disabledTidyCount > 0 -> {
                val tidyNote = if (disabledTidyCount == spaces.size) {
                    "Auto-tidy off"
                } else {
                    "Custom tidying"
                }
                "${appTheme.label} · $tidyNote"
            }
            else -> "${appTheme.label} · ${settings.externalAppLinksMode.label} app links"
        }
    }

    val syncSubtitle = remember(syncState) {
        formatSyncHubSubtitle(syncState)
    }

    val privacySummary = remember(
        settings.globalPrivacyControlEnabled,
        settings.blockCookieBanners,
        settings.httpsFirstEnabled,
        settings.biometricPrivateLockEnabled,
        biometricAvailable,
    ) {
        buildString {
            append(if (settings.globalPrivacyControlEnabled) "GPC on" else "GPC off")
            if (settings.httpsFirstEnabled) {
                append(" · HTTPS-First")
            }
            if (settings.blockCookieBanners) {
                append(" · Cookie shield")
            }
            if (biometricAvailable && settings.biometricPrivateLockEnabled) {
                append(" · Private lock")
            }
        }
    }

    val aboutSubtitle = remember(currentVersionName, updateState) {
        when (updateState) {
            is UpdateBannerState.Available -> "Focal v$currentVersionName · ${updateState.tagName} available"
            is UpdateBannerState.Downloading -> {
                val pct = (updateState.progress.coerceIn(0f, 1f) * 100f).toInt()
                "Downloading ${updateState.tagName} · $pct%"
            }
            is UpdateBannerState.Verifying -> "Verifying ${updateState.tagName}…"
            is UpdateBannerState.Installing -> "Installing ${updateState.tagName}…"
            is UpdateBannerState.PermissionRequired -> "Focal v$currentVersionName · Install permission needed"
            is UpdateBannerState.UpToDate -> "Focal v$currentVersionName · Up to date"
            else -> "Focal v$currentVersionName"
        }
    }

    val aboutBadgeLabel = when (updateState) {
        is UpdateBannerState.Available -> "Update"
        is UpdateBannerState.PermissionRequired -> "Action"
        is UpdateBannerState.Downloading -> "${(updateState.progress.coerceIn(0f, 1f) * 100f).toInt()}%"
        else -> null
    }

    if (onSetDefaultBrowser != null) {
        FocalGroupedCard {
            FocalMenuRow(
                title = "Set as Default Browser",
                subtitle = "Open links from other apps in Focal",
                icon = FocalGlyphs.ExternalArrow,
                showChevron = true,
                onClick = onSetDefaultBrowser,
                modifier = Modifier.testTag("settings_row_default_browser"),
            )
        }
    }

    FocalGroupedCard {
        FocalMenuRow(
            title = SettingsSubPage.SearchEngine.title,
            subtitle = settings.searchEngine.displayName,
            icon = FocalGlyphs.Search,
            showChevron = true,
            onClick = { onSelectPage(SettingsSubPage.SearchEngine) },
            modifier = Modifier.testTag("settings_row_search_engine"),
        )

        FocalHairlineDivider()

        FocalMenuRow(
            title = SettingsSubPage.Appearance.title,
            subtitle = appearanceSummary,
            icon = FocalGlyphs.Moon,
            showChevron = true,
            onClick = { onSelectPage(SettingsSubPage.Appearance) },
            modifier = Modifier.testTag("settings_row_appearance"),
        )

        FocalHairlineDivider()

        FocalMenuRow(
            title = SettingsSubPage.Downloads.title,
            subtitle = if (settings.askBeforeSaving) "Asks for name and folder" else "Saves without asking",
            icon = FocalGlyphs.Download,
            showChevron = true,
            onClick = { onSelectPage(SettingsSubPage.Downloads) },
            modifier = Modifier.testTag("settings_row_downloads"),
        )

        FocalHairlineDivider()

        if (syncEnabled) {
            FocalMenuRow(
                title = SettingsSubPage.SyncAndDevices.title,
                subtitle = syncSubtitle,
                icon = FocalGlyphs.Smartphone,
                showChevron = true,
                onClick = { onSelectPage(SettingsSubPage.SyncAndDevices) },
                modifier = Modifier.testTag("settings_row_sync_devices"),
            )

            FocalHairlineDivider()
        }

        FocalMenuRow(
            title = SettingsSubPage.Ai.title,
            subtitle = aiSubtitle,
            icon = FocalGlyphs.Sparkles,
            showChevron = true,
            onClick = { onSelectPage(SettingsSubPage.Ai) },
            modifier = Modifier.testTag("settings_row_ai"),
        )

        FocalHairlineDivider()

        FocalMenuRow(
            title = SettingsSubPage.PrivacyAndSecurity.title,
            subtitle = privacySummary,
            icon = FocalGlyphs.Shield,
            showChevron = true,
            onClick = { onSelectPage(SettingsSubPage.PrivacyAndSecurity) },
            modifier = Modifier.testTag("settings_row_privacy_security"),
        )

        FocalHairlineDivider()

        FocalMenuRow(
            title = SettingsSubPage.About.title,
            subtitle = aboutSubtitle,
            icon = FocalGlyphs.Aperture,
            showChevron = true,
            onClick = { onSelectPage(SettingsSubPage.About) },
            trailingContent = if (aboutBadgeLabel != null) {
                {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(colors.surfacePillActive)
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = aboutBadgeLabel,
                            style = typography.captionMetadata.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.inkOnPillActive,
                            maxLines = 1,
                        )
                    }
                }
            } else {
                null
            },
            modifier = Modifier.testTag("settings_row_about"),
        )
    }
}
