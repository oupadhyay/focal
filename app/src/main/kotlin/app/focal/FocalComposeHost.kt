package app.focal

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.focal.adblock.AdblockController
import app.focal.adblock.AdblockFilterListManager
import app.focal.ai.LocalSummarizer
import app.focal.ai.cloud.CloudAiConnectionManager
import app.focal.ai.cloud.CloudAiSettingsStore
import app.focal.ai.cloud.CloudPageAssistant
import app.focal.database.DownloadRecordEntity
import app.focal.database.DownloadRecordStatus
import app.focal.database.FocalDatabase
import app.focal.database.TabMetadataEntity
import app.focal.design.AdaptiveGlassController
import app.focal.design.ExternalAppLinksMode
import app.focal.design.FocalAppearanceStore
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalGlyphs
import app.focal.design.FocalMotion
import app.focal.design.FocalSettingsStore
import app.focal.design.FocalTheme
import app.focal.design.GestureLeaseController
import app.focal.design.GestureLeaseOwner
import app.focal.design.GlassLuminanceState
import app.focal.design.LocalGestureLeaseController
import app.focal.design.ReaderPaperPalette
import app.focal.design.shaders.SmokedGlassBox
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.OriginKeyNormalizer
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.PageTranslationPhase
import app.focal.engine.api.SiteThemeMode
import app.focal.engine.webview.OAuthUrlDetector
import app.focal.engine.webview.PasskeySupportHelper
import app.focal.feature.browser.awaitReadyToDraw
import app.focal.feature.browser.BrowserViewportScreen
import app.focal.feature.browser.NetworkErrorRecoveryUi
import app.focal.feature.browser.PullToRefreshPhysics
import app.focal.feature.browser.ScrollVelocityBarController
import app.focal.feature.browser.collectForSelectedTab
import app.focal.feature.media.FocalMediaBridge
import app.focal.feature.reader.AdblockFilterListUiItem
import app.focal.feature.reader.AdblockFiltersUiState
import app.focal.feature.browser.PageAssistantUiState
import app.focal.feature.reader.AiSettingsUiState
import app.focal.feature.reader.PageMenuTab
import app.focal.feature.reader.PasskeyStatusUiInfo
import app.focal.feature.reader.ReaderDefaultsStore
import app.focal.feature.reader.ReaderSitePreferencesResolver
import app.focal.feature.reader.SettingsSubPage
import app.focal.feature.search.DefaultSearchSquirclePins
import app.focal.feature.search.QuickSquirclePin
import app.focal.sync.SyncRelaySessionManager
import app.focal.sync.SyncSessionUiState
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Compose-side reactive state bridge held only after `FocalComposeHost` attaches on Frame 2,
 * keeping `MainActivity` 100% free of `androidx.compose.*` imports and Snapshot classloads on Frame 1.
 */
internal class FocalComposeHostBridge(
    initialExternalUri: String?,
    initialLaunchMode: String?,
    initialInPipMode: Boolean,
    initialInForeground: Boolean,
    initialAllowSearchAutoFocus: Boolean,
) {
    var pendingExternalUri by mutableStateOf(initialExternalUri)
    var pendingLaunchMode by mutableStateOf(initialLaunchMode)
    var isInPipMode by mutableStateOf(initialInPipMode)
    var isAppInForeground by mutableStateOf(initialInForeground)
    var allowSearchAutoFocus by mutableStateOf(initialAllowSearchAutoFocus)
    var instantPendingInput by mutableStateOf<InstantLaunchPendingInput?>(null)

    @Volatile
    var biometricLockEnabledForStop: Boolean = false

    @Volatile
    var latestRegularTabsForStop: List<TabMetadataEntity> = emptyList()
}

internal fun attachFocalComposeContent(
    activity: ComponentActivity,
    rootContainer: FrameLayout,
    instantShell: FocalInstantLaunchShellView?,
    bridge: FocalComposeHostBridge,
    sessionVm: BrowserSessionViewModel,
    focalApp: FocalApplication,
    skipFirstFrameDeferral: Boolean,
    onComposeFirstFrameRendered: () -> Unit,
    onEnterSystemPip: () -> Unit,
    onSetAutoPip: (videoWidth: Int, videoHeight: Int) -> Unit,
    onRegisterHardwareKeyboardHandler: (((FocalKeyboardAction) -> Boolean)?) -> Unit,
    onSyncKeyboardTextInputFocus: (Boolean) -> Unit,
): ComposeView {
    val composeView = ComposeView(activity).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent {
            FocalRootCoordinator(
                activity = activity,
                sessionVm = sessionVm,
                adblockControllerProvider = { focalApp.adblockController },
                adblockFilterListManagerProvider = { focalApp.adblockFilterListManager },
                databaseProvider = { focalApp.database },
                localSummarizerProvider = { focalApp.localSummarizer },
                cloudAiStoreProvider = { focalApp.cloudAiStore },
                cloudPageAssistantProvider = { focalApp.cloudPageAssistant },
                cloudAiConnectionManagerProvider = { focalApp.cloudAiConnectionManager },
                syncManagerProvider = { focalApp.syncManager },
                getSyncManagerIfInitialized = { focalApp.getSyncManagerIfInitialized() },
                hasPersistedSyncPrefs = { focalApp.hasPersistedSyncPrefs() },
                onStartInteractiveServicesAfterFirstFrame = {
                    focalApp.ensureInteractiveServicesStarted(immediateAdblock = false)
                },
                onComposeFirstFrameRendered = onComposeFirstFrameRendered,
                skipFirstFrameDeferral = skipFirstFrameDeferral,
                isAppInForeground = bridge.isAppInForeground,
                isInPictureInPictureMode = bridge.isInPipMode,
                externalIntentUri = bridge.pendingExternalUri,
                onExternalUriConsumed = { bridge.pendingExternalUri = null },
                pendingLaunchMode = bridge.pendingLaunchMode,
                onLaunchModeConsumed = { bridge.pendingLaunchMode = null },
                instantPendingInput = bridge.instantPendingInput,
                onInstantPendingInputConsumed = { bridge.instantPendingInput = null },
                allowSearchAutoFocus = bridge.allowSearchAutoFocus,
                onEnterSystemPip = onEnterSystemPip,
                onSetAutoPip = onSetAutoPip,
                onRegisterHardwareKeyboardHandler = onRegisterHardwareKeyboardHandler,
                onSyncKeyboardTextInputFocus = onSyncKeyboardTextInputFocus,
                onSyncStopSecurityState = { biometricEnabled, regularTabs ->
                    bridge.biometricLockEnabledForStop = biometricEnabled
                    bridge.latestRegularTabsForStop = regularTabs
                },
                originOverrideRepositoryProvider = { focalApp.originOverrideRepository },
                privateOriginOverrideStoreProvider = { focalApp.privateOriginOverrideStore },
            )
        }
    }
    if (instantShell != null && rootContainer.indexOfChild(instantShell) >= 0) {
        rootContainer.addView(composeView, 0)
    } else {
        rootContainer.addView(composeView)
    }
    return composeView
}

@Composable
internal fun FocalRootCoordinator(
    activity: ComponentActivity,
    sessionVm: BrowserSessionViewModel,
    adblockControllerProvider: () -> AdblockController,
    adblockFilterListManagerProvider: () -> AdblockFilterListManager,
    databaseProvider: () -> FocalDatabase,
    localSummarizerProvider: () -> LocalSummarizer,
    cloudAiStoreProvider: () -> CloudAiSettingsStore,
    cloudPageAssistantProvider: () -> CloudPageAssistant,
    cloudAiConnectionManagerProvider: () -> CloudAiConnectionManager,
    syncManagerProvider: () -> SyncRelaySessionManager,
    getSyncManagerIfInitialized: () -> SyncRelaySessionManager?,
    hasPersistedSyncPrefs: () -> Boolean,
    onStartInteractiveServicesAfterFirstFrame: () -> Unit,
    onComposeFirstFrameRendered: () -> Unit,
    skipFirstFrameDeferral: Boolean,
    isAppInForeground: Boolean,
    isInPictureInPictureMode: Boolean,
    externalIntentUri: String?,
    onExternalUriConsumed: () -> Unit,
    pendingLaunchMode: String?,
    onLaunchModeConsumed: () -> Unit,
    instantPendingInput: InstantLaunchPendingInput?,
    onInstantPendingInputConsumed: () -> Unit,
    allowSearchAutoFocus: Boolean,
    onEnterSystemPip: () -> Unit,
    onSetAutoPip: (videoWidth: Int, videoHeight: Int) -> Unit = { _, _ -> },
    onRegisterHardwareKeyboardHandler: (((FocalKeyboardAction) -> Boolean)?) -> Unit,
    onSyncKeyboardTextInputFocus: (Boolean) -> Unit,
    onSyncStopSecurityState: (biometricEnabled: Boolean, regularTabs: List<TabMetadataEntity>) -> Unit,
    originOverrideRepositoryProvider: () -> OriginOverrideRepository? = { null },
    privateOriginOverrideStoreProvider: () -> PrivateOriginOverrideStore? = { null },
) {
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    // On pure launcher cold starts, render SearchSheet first frame before opening Room/WebView/Adblock
    // and immediately detach the native Frame-1 shell once Compose's first frame is ready.
    var postFirstFrameReady by remember { mutableStateOf(skipFirstFrameDeferral) }
    LaunchedEffect(Unit) {
        if (!postFirstFrameReady) {
            withFrameNanos { }
            onComposeFirstFrameRendered()
            postFirstFrameReady = true
            onStartInteractiveServicesAfterFirstFrame()
        } else {
            onComposeFirstFrameRendered()
        }
    }

    // Off-thread 16x16 PixelCopy AdaptiveGlassController (0.44f / 0.52f hysteresis)
    val adaptiveGlass = remember { AdaptiveGlassController(initialDarkGlass = true) }
    val glassState by adaptiveGlass.state.collectAsStateWithLifecycle()

    DisposableEffect(adaptiveGlass) {
        onDispose { adaptiveGlass.close() }
    }

    // Configuration-surviving session state from BrowserSessionViewModel (P0-3)
    val liveSessions by sessionVm.liveSessions.collectAsStateWithLifecycle()
    val privateTabs by sessionVm.privateTabs.collectAsStateWithLifecycle()
    val selectedTabId by sessionVm.selectedTabId.collectAsStateWithLifecycle()
    val isPrivateAperture by sessionVm.isPrivateAperture.collectAsStateWithLifecycle()
    val activeSpaceId by sessionVm.activeSpaceId.collectAsStateWithLifecycle()
    val overlaySheet by sessionVm.overlaySheet.collectAsStateWithLifecycle()
    val pendingNewTabInSearch by sessionVm.pendingNewTabInSearch.collectAsStateWithLifecycle()
    val pendingPairingRequest by sessionVm.pendingPairingRequest.collectAsStateWithLifecycle()
    val lastClosedTab by sessionVm.lastClosedTab.collectAsStateWithLifecycle()
    val closedTabIds by sessionVm.closedTabIds.collectAsStateWithLifecycle()
    val activeAutoReloadUiState by sessionVm.activeAutoReloadUiState.collectAsStateWithLifecycle()

    // Defer Room SQLite open & reactive Flow subscriptions until Frame 2 on cold launcher starts
    val spaces by remember(databaseProvider, postFirstFrameReady) {
        if (!postFirstFrameReady) flowOf(emptyList()) else databaseProvider().spaceDao().observeSpaces()
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val allBookmarks by remember(databaseProvider, postFirstFrameReady) {
        if (!postFirstFrameReady) flowOf(emptyList()) else databaseProvider().bookmarkDao().observeAllBookmarks()
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val quickSearchBookmarks by remember(databaseProvider, postFirstFrameReady) {
        if (!postFirstFrameReady) flowOf(emptyList()) else databaseProvider().bookmarkDao().observeQuickSearchPins(limit = 5)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val quickSearchPinsSignature = remember(quickSearchBookmarks) {
        quickSearchBookmarks.joinToString("|") { bm ->
            "${bm.id}:${bm.title}:${bm.url.orEmpty()}:${bm.shortCode}:${bm.sortOrder}"
        }
    }
    LaunchedEffect(postFirstFrameReady, quickSearchPinsSignature) {
        if (postFirstFrameReady && quickSearchBookmarks.isNotEmpty()) {
            FocalWidgets.requestPinnedSitesRefresh(context)
        }
    }

    val rawAllActiveTabs by remember(databaseProvider, postFirstFrameReady) {
        if (!postFirstFrameReady) flowOf(emptyList()) else databaseProvider().tabMetadataDao().observeAllActiveTabs()
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    // Exclude closed tab IDs synchronously on frame 0 so stale Room emissions can never leave ghost cards
    val allActiveTabs = remember(rawAllActiveTabs, closedTabIds) {
        if (closedTabIds.isEmpty()) {
            rawAllActiveTabs
        } else {
            rawAllActiveTabs.filterNot { it.id in closedTabIds }
        }
    }

    val immutableSpaces = remember(spaces) { spaces.toImmutableList() }
    val immutableAllBookmarks = remember(allBookmarks) { allBookmarks.toImmutableList() }
    val immutableAllActiveTabs = remember(allActiveTabs) { allActiveTabs.toImmutableList() }
    // Derive active space tabs synchronously from allActiveTabs so space switches never flash stale cards (P2-2)
    val immutableActiveTabs = remember(allActiveTabs, activeSpaceId) {
        allActiveTabs.filter { it.spaceId == activeSpaceId }.toImmutableList()
    }
    val tabCountBySpace = remember(allActiveTabs) {
        allActiveTabs.groupingBy { it.spaceId }.eachCount().toImmutableMap()
    }

    // Only instantiate SyncRelaySessionManager/OkHttp when cloud sync is enabled and paired or Sync/Bookmarks/Settings UI opens
    var syncPrefsPresent by remember { mutableStateOf(false) }
    LaunchedEffect(postFirstFrameReady) {
        if (FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED && postFirstFrameReady && !syncPrefsPresent) {
            delay(1_200L)
            syncPrefsPresent = withContext(Dispatchers.IO) { hasPersistedSyncPrefs() }
        }
    }
    val shouldObserveSync = FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED && (
        getSyncManagerIfInitialized() != null ||
            syncPrefsPresent ||
            overlaySheet == ActiveOverlaySheet.GlobalSettings ||
            overlaySheet == ActiveOverlaySheet.Bookmarks ||
            pendingPairingRequest != null
        )
    val syncUiState by remember(syncManagerProvider, shouldObserveSync) {
        if (shouldObserveSync) syncManagerProvider().state else flowOf(SyncSessionUiState())
    }.collectAsStateWithLifecycle(initialValue = SyncSessionUiState())
    val mediaBridgeState by FocalMediaBridge.activeMedia.collectAsStateWithLifecycle()
    val dockMediaState by FocalMediaBridge.dockMedia.collectAsStateWithLifecycle()
    val latestIsAppInForeground by rememberUpdatedState(isAppInForeground)

    // Connect MediaSessionService lazily when tab audio/video activates, and unbind cleanly once
    // media clears (5s grace) or remains paused in background (60s grace) so Android stops the service.
    LaunchedEffect(context) {
        combine(
            FocalMediaBridge.activeMedia,
            snapshotFlow { latestIsAppInForeground },
        ) { media, inFg ->
            Triple(media != null, media?.media?.isPlaying == true, inFg)
        }
            .distinctUntilChanged()
            .collectLatest { (hasMedia, isPlaying, inFg) ->
                if (hasMedia) {
                    FocalMediaBridge.ensureServiceConnected(context)
                    if (!isPlaying && !inFg) {
                        delay(60_000L)
                        FocalMediaBridge.releaseServiceConnection()
                    }
                } else {
                    delay(5_000L)
                    FocalMediaBridge.releaseServiceConnection()
                }
            }
    }

    val activeSession: EngineSession? = selectedTabId?.let { liveSessions[it] }
    // Protect Private Aperture from Android Recents snapshots & screen recording (Security P1-4 / P0 #4)
    val shouldSecureWindow = isPrivateAperture || activeSession?.isPrivate == true
    DisposableEffect(activity, shouldSecureWindow) {
        if (shouldSecureWindow) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    // Key state collection by sessionId so switching tabs never leaks the prior tab's state for 1 frame (P0-2)
    val activeSessionState = activeSession?.state.collectForSelectedTab()

    // Global browser settings (reuse ViewModel snapshot to avoid duplicate SharedPreferences reads on Frame 1)
    val settingsStore = remember(context) { FocalSettingsStore(context) }
    var browserSettings by remember(sessionVm) {
        mutableStateOf(sessionVm.initialBrowserSettings)
    }
    val updateBrowserSettings: (FocalBrowserSettings) -> Unit = { updated ->
        val previous = browserSettings
        browserSettings = updated
        settingsStore.write(updated)
        if (updated.autoUpdateFilterListsEnabled != previous.autoUpdateFilterListsEnabled) {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    AdblockFilterListUpdateWorker.syncSchedule(
                        context = context,
                        enabled = settingsStore.read().autoUpdateFilterListsEnabled,
                    )
                }
            }
        }
    }
    LaunchedEffect(browserSettings.biometricPrivateLockEnabled, allActiveTabs) {
        onSyncStopSecurityState(browserSettings.biometricPrivateLockEnabled, allActiveTabs)
    }
    LaunchedEffect(browserSettings.globalPrivacyControlEnabled) {
        sessionVm.setGlobalPrivacyControl(browserSettings.globalPrivacyControlEnabled)
    }
    LaunchedEffect(browserSettings.deAmpEnabled) {
        sessionVm.setDeAmpEnabled(browserSettings.deAmpEnabled)
    }
    LaunchedEffect(browserSettings.passkeysEnabled) {
        sessionVm.setPasskeysEnabled(browserSettings.passkeysEnabled)
    }
    LaunchedEffect(browserSettings.blockCookieBanners) {
        sessionVm.setBlockCookieBanners(browserSettings.blockCookieBanners)
    }
    LaunchedEffect(browserSettings.httpsFirstEnabled) {
        sessionVm.setHttpsFirstEnabled(browserSettings.httpsFirstEnabled)
    }

    // Live system DownloadManager progress & completion monitor (lazily allocated after Frame 1)
    val downloadProgressMonitorLazy = remember(context, databaseProvider, scope) {
        lazy(LazyThreadSafetyMode.NONE) {
            DownloadProgressMonitor(
                context = context,
                downloadRecordDao = databaseProvider().downloadRecordDao(),
                scope = scope,
            )
        }
    }
    val activeHttpDownloadJobs = remember { ConcurrentHashMap<String, Job>() }
    LaunchedEffect(downloadProgressMonitorLazy) {
        delay(1_000L)
        downloadProgressMonitorLazy.value.start()
    }
    DisposableEffect(downloadProgressMonitorLazy) {
        onDispose {
            if (downloadProgressMonitorLazy.isInitialized()) {
                downloadProgressMonitorLazy.value.stop()
            }
            for ((_, job) in activeHttpDownloadJobs) {
                job.cancel()
            }
            activeHttpDownloadJobs.clear()
        }
    }

    // Community & custom Adblock Filter Lists state + Passkeys/WebAuthn diagnostics (strictly gated on GlobalSettings)
    val isGlobalSettingsOpen = overlaySheet == ActiveOverlaySheet.GlobalSettings
    var filterListStatusMessage by remember { mutableStateOf<String?>(null) }
    var syncStatusMessage by remember { mutableStateOf<String?>(null) }
    val adblockFiltersUiState = if (isGlobalSettingsOpen) {
        val filterListManager = remember(adblockFilterListManagerProvider) { adblockFilterListManagerProvider() }
        val adblockFilterListsState by filterListManager.state.collectAsStateWithLifecycle()
        remember(adblockFilterListsState, filterListStatusMessage) {
            AdblockFiltersUiState(
                lists = adblockFilterListsState.lists.map { entry ->
                    AdblockFilterListUiItem(
                        id = entry.id,
                        name = entry.name,
                        url = entry.url,
                        isBuiltIn = entry.isBuiltIn,
                        enabled = entry.isEnabled,
                        ruleCount = entry.ruleCount,
                        lastUpdatedEpochMs = entry.lastUpdatedEpochMs,
                        lastError = entry.lastError,
                    )
                },
                totalActiveRules = adblockFilterListsState.totalCustomRuleCount,
                isRefreshing = adblockFilterListsState.isUpdating,
                statusMessage = filterListStatusMessage ?: adblockFilterListsState.lastError,
            )
        }
    } else {
        AdblockFiltersUiState()
    }
    var passkeyStatusUiInfo by remember {
        mutableStateOf(
            PasskeyStatusUiInfo(
                androidApiLevel = Build.VERSION.SDK_INT,
                isAndroid14OrHigher = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                isActiveForRegularTabs = browserSettings.passkeysEnabled,
                hasSetOriginPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                summaryLabel = if (browserSettings.passkeysEnabled) "Checking…" else "Disabled",
                detailLabel = if (browserSettings.passkeysEnabled) {
                    "Inspecting Credential Manager & WebView WebAuthn support…"
                } else {
                    "Passkeys disabled in Focal Privacy & Security settings"
                },
            ),
        )
    }
    LaunchedEffect(isGlobalSettingsOpen, browserSettings.passkeysEnabled) {
        if (!isGlobalSettingsOpen) return@LaunchedEffect
        passkeyStatusUiInfo = withContext(Dispatchers.IO) {
            val snap = PasskeySupportHelper.inspectDiagnostics(
                context = context,
                passkeysEnabled = browserSettings.passkeysEnabled,
            )
            val detail = buildString {
                append(if (snap.webViewSupportsWebAuthentication) "WebView WebAuthn supported" else "Update Android System WebView for WebAuthn")
                append(" · ")
                append(if (snap.supportsThirdPartyCredentialProviders) "Android 14+ providers enabled" else "API ${snap.apiLevel} Credential Manager")
                append(" · ")
                append(if (snap.autofillServiceEnabled) "Autofill active" else "No autofill provider selected")
            }
            PasskeyStatusUiInfo(
                androidApiLevel = snap.apiLevel,
                isAndroid14OrHigher = snap.supportsThirdPartyCredentialProviders,
                webViewWebAuthnSupported = snap.webViewSupportsWebAuthentication,
                isActiveForRegularTabs = browserSettings.passkeysEnabled && snap.webViewSupportsWebAuthentication,
                hasSetOriginPermission = snap.supportsThirdPartyCredentialProviders,
                autofillEnabled = snap.autofillServiceEnabled,
                summaryLabel = snap.effectiveWebAuthnModeLabel,
                detailLabel = detail,
            )
        }
    }

    // ViewModel-hosted in-app updater state (survives Activity recreation & unknown-sources permission flow, P1-5)
    val updateCheckStoreLazy = remember(context) {
        lazy(LazyThreadSafetyMode.NONE) { FocalUpdateCheckStore(context) }
    }
    val updateBannerState by sessionVm.updateBannerState.collectAsStateWithLifecycle()
    var dismissedUpdatePillTag by remember(updateCheckStoreLazy) {
        mutableStateOf<String?>(null)
    }

    val installPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) {
        sessionVm.onInstallPermissionResult(context)
    }

    val requestInstallPermission: () -> Unit = {
        runCatching {
            installPermissionLauncher.launch(
                FocalReleaseUpdater.createUnknownSourcesSettingsIntent(context),
            )
        }.onFailure {
            sessionVm.reportUpdateError("Open Android Settings to allow Focal installs")
        }
    }

    val startInAppUpdate: () -> Unit = {
        sessionVm.startInAppUpdate(context)
    }

    val cancelInAppUpdate: () -> Unit = {
        sessionVm.cancelInAppUpdate()
    }

    val runManualUpdateCheck: () -> Unit = {
        sessionVm.runManualUpdateCheck(context, updateCheckStoreLazy.value)
    }

    // Receive Android PackageInstaller.Session callbacks cleanly inside Focal
    LaunchedEffect(activity) {
        FocalUpdateInstallStatusBus.events.collect { event ->
            when (event) {
                is FocalInstallEvent.PendingUserAction -> {
                    runCatching {
                        activity.startActivity(event.confirmIntent)
                    }.onFailure { err ->
                        sessionVm.reportUpdateError(
                            err.message ?: "Unable to open Android update prompt",
                        )
                    }
                }
                else -> sessionVm.onInstallStatusEvent(context, event)
            }
        }
    }

    // Hydrate dismissed update tag lazily only when an update banner actually activates
    LaunchedEffect(updateBannerState) {
        if (
            dismissedUpdatePillTag == null &&
            (updateBannerState is app.focal.feature.reader.UpdateBannerState.Available ||
                updateBannerState is app.focal.feature.reader.UpdateBannerState.PermissionRequired)
        ) {
            dismissedUpdatePillTag = withContext(Dispatchers.IO) {
                updateCheckStoreLazy.value.readDismissedTag()
            }
        }
    }

    // Quiet daily auto-check: strictly deferred past cold launch & disabled inside Private Aperture ◎
    LaunchedEffect(browserSettings.autoCheckUpdatesEnabled, isPrivateAperture) {
        if (!browserSettings.autoCheckUpdatesEnabled || isPrivateAperture) return@LaunchedEffect
        delay(8_000L)
        if (!browserSettings.autoCheckUpdatesEnabled || isPrivateAperture) return@LaunchedEffect
        if (dismissedUpdatePillTag == null) {
            dismissedUpdatePillTag = withContext(Dispatchers.IO) {
                updateCheckStoreLazy.value.readDismissedTag()
            }
        }
        sessionVm.runAutoUpdateCheckIfDue(
            context = context,
            updateCheckStore = updateCheckStoreLazy.value,
            autoCheckEnabled = browserSettings.autoCheckUpdatesEnabled,
        )
    }

    val requestPrivateAperture: (Boolean, () -> Unit) -> Unit = { enablePrivate, onApproved ->
        if (!enablePrivate || isPrivateAperture || !browserSettings.biometricPrivateLockEnabled) {
            onApproved()
        } else {
            FocalBiometricLock.authenticatePrivateAperture(
                activity = activity,
                onAuthenticated = onApproved,
                onCancelledOrFailed = {},
            )
        }
    }

    // Active session's true privacy boundary (falls back to aperture chrome mode when no tab is live).
    // Keeping this distinct from `isPrivateAperture` guarantees toggling `◎ Private` in Tab Switcher
    // or Search over a live Regular tab never swaps stores, clobbers overrides, or bleeds Private
    // overrides into the Regular WebViewSession — while still guaranteeing zero Room access whenever
    // Private Aperture has no tab or a Private tab is active (even while peeking at a Regular Space).
    val activeSessionIsPrivate = activeSession?.isPrivate ?: isPrivateAperture
    val currentOrigin = OriginKeyNormalizer.normalize(activeSessionState?.domain)
    val regularOverrideRepo = if (!postFirstFrameReady || activeSessionIsPrivate) {
        null
    } else {
        remember(originOverrideRepositoryProvider) { originOverrideRepositoryProvider() }
    }
    val regularOverridesByOrigin = regularOverrideRepo?.overridesFlow.collectForSelectedTab().orEmpty()
    val privateOverrideStore = remember(privateOriginOverrideStoreProvider) {
        privateOriginOverrideStoreProvider() ?: PrivateOriginOverrideStore()
    }
    val privateOverridesByOrigin by privateOverrideStore.overridesFlow.collectAsStateWithLifecycle()

    val effectiveOverrides = remember(
        currentOrigin,
        regularOverridesByOrigin,
        activeSessionIsPrivate,
        privateOverridesByOrigin,
    ) {
        if (currentOrigin.isBlank()) {
            OriginOverrides(origin = "")
        } else if (activeSessionIsPrivate) {
            privateOverridesByOrigin[currentOrigin] ?: OriginOverrides(origin = currentOrigin)
        } else {
            regularOverridesByOrigin[currentOrigin] ?: OriginOverrides(origin = currentOrigin)
        }
    }

    val readerDefaultsStoreLazy = remember(context) {
        lazy(LazyThreadSafetyMode.NONE) { ReaderDefaultsStore(context) }
    }
    var globalReaderDefaults by remember(readerDefaultsStoreLazy) {
        mutableStateOf(app.focal.feature.reader.ReaderPreferences())
    }
    var readerDefaultsLoaded by remember(readerDefaultsStoreLazy) { mutableStateOf(false) }
    LaunchedEffect(overlaySheet is ActiveOverlaySheet.Reader, readerDefaultsStoreLazy) {
        if (overlaySheet is ActiveOverlaySheet.Reader && !readerDefaultsLoaded) {
            readerDefaultsLoaded = true
            globalReaderDefaults = withContext(Dispatchers.IO) { readerDefaultsStoreLazy.value.read() }
        }
    }
    var privateReaderPrefsOverride by remember(activeSessionIsPrivate) {
        mutableStateOf<app.focal.feature.reader.ReaderPreferences?>(null)
    }
    val effectiveReaderPrefs = remember(
        effectiveOverrides,
        globalReaderDefaults,
        activeSessionIsPrivate,
        privateReaderPrefsOverride,
    ) {
        if (activeSessionIsPrivate && privateReaderPrefsOverride != null) {
            privateReaderPrefsOverride!!
        } else {
            ReaderSitePreferencesResolver.resolve(effectiveOverrides, globalReaderDefaults)
        }
    }

    val appearanceStore = remember(context) { FocalAppearanceStore(context) }
    var appChromeTheme by remember(appearanceStore) {
        mutableStateOf(appearanceStore.readTheme())
    }
    val isSystemDark = isSystemInDarkTheme()
    val appDarkUi = appChromeTheme.resolveDarkUi(isSystemDark)

    val mutateSiteOverrides: (
        rawOrigin: String,
        isPrivateSession: Boolean,
        transform: (OriginOverrides) -> OriginOverrides,
    ) -> OriginOverrides? = { rawOrigin, isPriv, transform ->
        val normalizedOrigin = OriginKeyNormalizer.normalize(rawOrigin)
        if (normalizedOrigin.isEmpty()) {
            null
        } else {
            // Defense-in-depth: never read or write visited domain names to SQLite during Private Aperture ◎ sessions (P0-1)
            val updated = if (isPriv) {
                privateOverrideStore.update(normalizedOrigin, transform)
            } else {
                originOverrideRepositoryProvider()?.update(normalizedOrigin, transform)
                    ?: transform(OriginOverrides(origin = normalizedOrigin)).copy(origin = normalizedOrigin)
            }
            val activeNorm = OriginKeyNormalizer.normalize(activeSession?.state?.value?.domain)
            if (
                activeSession != null &&
                activeSession.isPrivate == isPriv &&
                (activeNorm.isEmpty() || activeNorm == normalizedOrigin)
            ) {
                activeSession.setSiteOverrides(updated)
            }
            updated
        }
    }

    // Find in Page active state (auto-dismissed when switching tabs)
    var isFindInPageOpen by remember { mutableStateOf(false) }
    LaunchedEffect(selectedTabId) {
        isFindInPageOpen = false
    }

    // Native File Upload Picker plumbing for WebChromeClient.onShowFileChooser
    var pendingFileChooserCallback by remember { mutableStateOf<((List<Uri>?) -> Unit)?>(null) }
    val completePendingFileChooser: (List<Uri>?) -> Unit = { uris ->
        val callback = pendingFileChooserCallback
        pendingFileChooserCallback = null
        callback?.invoke(uris)
    }
    val openSingleDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        completePendingFileChooser(uri?.let(::listOf))
    }
    val openMultipleDocumentsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        completePendingFileChooser(uris.takeIf { it.isNotEmpty() })
    }
    // Folder picker for downloads
    var pendingFolderPick by remember { mutableStateOf<((treeUri: String) -> Unit)?>(null) }
    val openFolderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val onPicked = pendingFolderPick
        pendingFolderPick = null
        if (uri != null && onPicked != null) {
            onPicked(DownloadFolders.remember(context, uri, keep = browserSettings.downloadFolderUri))
        }
    }
    val pickDownloadFolder: ((String) -> Unit) -> Unit = { onPicked ->
        pendingFolderPick = onPicked
        runCatching { openFolderLauncher.launch(null) }.onFailure { pendingFolderPick = null }
    }
    val downloadPrompts = remember { DownloadPromptQueue() }
    var renamingDownload by remember { mutableStateOf<DownloadRecordEntity?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            pendingFileChooserCallback?.invoke(null)
            pendingFileChooserCallback = null
        }
    }

    // Native Site Permission Prompt Sheet (Camera, Mic, Location, Protected Media) + OS runtime permission grant
    var pendingSitePermission by remember {
        mutableStateOf<EngineSessionEvent.SitePermissionRequested?>(null)
    }
    var pendingOsPermissionRequest by remember {
        mutableStateOf<EngineSessionEvent.SitePermissionRequested?>(null)
    }
    val siteOsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grantResults ->
        val pending = pendingOsPermissionRequest
        pendingOsPermissionRequest = null
        if (pending != null) {
            val allSatisfied = SiteRuntimePermissionMath.areSiteResourcesSatisfied(pending.resources) { perm ->
                grantResults[perm] == true ||
                    ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
            }
            pending.onDecision(allSatisfied)
        }
    }
    val resolvePendingSitePermission: (Boolean) -> Unit = { allow ->
        val pending = pendingSitePermission
        pendingSitePermission = null
        if (pending != null) {
            if (!allow) {
                pending.onDecision(false)
            } else {
                val missingPermissions = SiteRuntimePermissionMath.missingAndroidPermissions(pending.resources) { perm ->
                    ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
                }
                if (missingPermissions.isEmpty()) {
                    pending.onDecision(true)
                } else {
                    pendingOsPermissionRequest?.onDecision?.invoke(false)
                    pendingOsPermissionRequest = pending
                    runCatching {
                        siteOsPermissionLauncher.launch(missingPermissions.toTypedArray())
                    }.onFailure {
                        val failed = pendingOsPermissionRequest
                        pendingOsPermissionRequest = null
                        failed?.onDecision?.invoke(false)
                    }
                }
            }
        }
    }
    DisposableEffect(activeSession) {
        onDispose {
            val pending = pendingSitePermission
            pendingSitePermission = null
            pending?.onDecision?.invoke(false)
            val pendingOs = pendingOsPermissionRequest
            pendingOsPermissionRequest = null
            pendingOs?.onDecision?.invoke(false)
        }
    }

    // Sticky per-domain Auto-Reader Mode: auto-opens Reader when an eligible article finishes loading
    var dismissedAutoReaderUrls by remember { mutableStateOf<Set<String>>(emptySet()) }
    val latestActiveSessionRef by rememberUpdatedState(activeSession)
    val latestOverlaySheetForReader by rememberUpdatedState(overlaySheet)
    val latestActiveUrlForReader by rememberUpdatedState(activeSessionState?.url.orEmpty())
    LaunchedEffect(
        activeSession,
        activeSessionIsPrivate,
        activeSessionState?.url,
        activeSessionState?.isLoading,
        activeSessionState?.isReaderEligible,
        activeSessionState?.loadError,
        effectiveOverrides.autoReaderMode,
        overlaySheet == ActiveOverlaySheet.None,
    ) {
        val session = activeSession ?: return@LaunchedEffect
        val pageUrl = activeSessionState?.url.orEmpty()
        if (
            session.isPrivate == activeSessionIsPrivate &&
            activeSessionState?.loadError == null &&
            ReaderSitePreferencesResolver.shouldAutoOpenReader(
                autoReaderEnabled = effectiveOverrides.autoReaderMode,
                isReaderEligible = activeSessionState?.isReaderEligible == true,
                isPageLoading = activeSessionState?.isLoading != false,
                currentUrl = pageUrl,
                dismissedUrlsInSession = dismissedAutoReaderUrls,
                isOverlayCurrentlyOpen = overlaySheet != ActiveOverlaySheet.None,
            )
        ) {
            delay(180L)
            session.extractReadableArticle { doc ->
                // Guard async JS callback against tab switch, navigation, error, or user opening another sheet (P2-4)
                if (
                    latestActiveSessionRef !== session ||
                    latestOverlaySheetForReader != ActiveOverlaySheet.None ||
                    latestActiveUrlForReader != pageUrl ||
                    session.state.value.loadError != null
                ) {
                    return@extractReadableArticle
                }
                if (doc.isSubstantive) {
                    sessionVm.setOverlaySheet(ActiveOverlaySheet.Reader(doc))
                } else {
                    dismissedAutoReaderUrls = dismissedAutoReaderUrls + pageUrl
                }
            }
        }
    }

    LaunchedEffect(
        activeSession,
        effectiveOverrides,
        currentOrigin,
        activeSessionIsPrivate,
        postFirstFrameReady,
        regularOverrideRepo,
    ) {
        val awaitingHydration = !activeSessionIsPrivate && (
            !postFirstFrameReady ||
                regularOverrideRepo == null ||
                (!regularOverrideRepo.isHydrated && !regularOverridesByOrigin.containsKey(currentOrigin))
            )
        if (
            !awaitingHydration &&
            activeSession != null &&
            activeSession.isPrivate == activeSessionIsPrivate &&
            currentOrigin.isNotBlank() &&
            OriginKeyNormalizer.normalize(effectiveOverrides.origin) == currentOrigin &&
            activeSession.state.value.activeOverrides != effectiveOverrides
        ) {
            activeSession.setSiteOverrides(effectiveOverrides)
        }
    }

    // Gesture & Shader FloatStates (read strictly inside Modifier.graphicsLayer for 0 recompositions)
    val pinchProgressState = remember { mutableFloatStateOf(0f) }
    val pinchCenterYState = remember { mutableFloatStateOf(0.5f) }
    val predictiveBackProgressState = remember { mutableFloatStateOf(0f) }
    val predictiveBackSwipeEdgeState = remember { mutableIntStateOf(0) }
    val bottomBarScrollHideState = remember { mutableFloatStateOf(0f) }
    var bottomBarHiddenTarget by remember { mutableStateOf(false) }
    val scrollBarController = remember { ScrollVelocityBarController() }
    var bottomBarSnapJob by remember { mutableStateOf<Job?>(null) }
    var bottomBarSettleTimerJob by remember { mutableStateOf<Job?>(null) }
    var isWebViewTouchScrolling by remember { mutableStateOf(false) }

    val revealBottomBarSmoothly: () -> Unit = {
        bottomBarSettleTimerJob?.cancel()
        bottomBarSnapJob?.cancel()
        scrollBarController.reset()
        bottomBarHiddenTarget = false
        if (bottomBarScrollHideState.floatValue > 0.001f) {
            bottomBarSnapJob = scope.launch {
                Animatable(bottomBarScrollHideState.floatValue).animateTo(
                    targetValue = 0f,
                    animationSpec = FocalMotion.smartPillSpring(),
                ) {
                    bottomBarScrollHideState.floatValue = value
                }
                scrollBarController.syncFraction(0f, hidden = false)
            }
        } else {
            bottomBarScrollHideState.floatValue = 0f
        }
    }

    val scheduleBottomBarSettle: () -> Unit = {
        bottomBarSettleTimerJob?.cancel()
        bottomBarSettleTimerJob = scope.launch {
            delay(90L)
            if (isWebViewTouchScrolling) return@launch
            val plan = scrollBarController.computeSettlePlan(density = density.density) ?: return@launch
            bottomBarSnapJob?.cancel()
            bottomBarSnapJob = scope.launch {
                Animatable(bottomBarScrollHideState.floatValue).animateTo(
                    targetValue = plan.targetFraction,
                    animationSpec = spring(
                        dampingRatio = 0.92f,
                        stiffness = plan.springStiffness,
                    ),
                    initialVelocity = plan.initialVelocityFractionPerSec,
                ) {
                    bottomBarScrollHideState.floatValue = value
                }
                scrollBarController.syncFraction(plan.targetFraction, hidden = plan.targetHidden)
                bottomBarHiddenTarget = plan.targetHidden
            }
        }
    }

    val accessibilityManager = remember(context) {
        context.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE)
            as? android.view.accessibility.AccessibilityManager
    }

    LaunchedEffect(
        activeSession?.sessionId,
        activeSessionState?.isLoading,
        isFindInPageOpen,
        overlaySheet != ActiveOverlaySheet.None,
        browserSettings.fullHideBottomBarOnScroll,
    ) {
        if (activeSessionState?.isLoading == true || overlaySheet != ActiveOverlaySheet.None || isFindInPageOpen || !browserSettings.fullHideBottomBarOnScroll) {
            isWebViewTouchScrolling = false
            revealBottomBarSmoothly()
        }
    }

    val haptics = LocalHapticFeedback.current
    val pullToRefreshProgressState = remember { mutableFloatStateOf(0f) }
    var isPullRefreshing by remember { mutableStateOf(false) }
    var pullToRefreshAnimJob by remember { mutableStateOf<Job?>(null) }
    var pullToRefreshHapticSent by remember { mutableStateOf(false) }

    val resetPullToRefresh: () -> Unit = {
        pullToRefreshAnimJob?.cancel()
        pullToRefreshHapticSent = false
        isPullRefreshing = false
        pullToRefreshProgressState.floatValue = 0f
    }

    LaunchedEffect(activeSession?.sessionId) {
        resetPullToRefresh()
    }

    val assistantControllerLazy = remember(
        localSummarizerProvider,
        cloudPageAssistantProvider,
        cloudAiConnectionManagerProvider,
        cloudAiStoreProvider,
    ) {
        lazy(LazyThreadSafetyMode.NONE) {
            PageAssistantController(
                scope = scope,
                localSummarizer = localSummarizerProvider(),
                cloudAssistant = cloudPageAssistantProvider(),
                connectionManager = cloudAiConnectionManagerProvider(),
                settingsStore = cloudAiStoreProvider(),
                deferInitialSettingsLoad = true,
            )
        }
    }
    val shouldObserveAssistant = assistantControllerLazy.isInitialized() ||
        overlaySheet == ActiveOverlaySheet.PinchSummary ||
        overlaySheet == ActiveOverlaySheet.GlobalSettings
    val assistantUiState by remember(assistantControllerLazy, shouldObserveAssistant) {
        if (shouldObserveAssistant) assistantControllerLazy.value.uiState else flowOf(PageAssistantUiState())
    }.collectAsStateWithLifecycle(initialValue = PageAssistantUiState())
    val aiSettingsUiState by remember(assistantControllerLazy, shouldObserveAssistant) {
        if (shouldObserveAssistant) assistantControllerLazy.value.settingsUiState else flowOf(AiSettingsUiState())
    }.collectAsStateWithLifecycle(initialValue = AiSettingsUiState())

    var settingsSubPage by remember { mutableStateOf(SettingsSubPage.Root) }
    var pageMenuTab by remember { mutableStateOf(PageMenuTab.MENU) }
    LaunchedEffect(overlaySheet) {
        if (overlaySheet != ActiveOverlaySheet.PageMenu) {
            pageMenuTab = PageMenuTab.MENU
        }
    }
    val openGlobalSettings: (SettingsSubPage) -> Unit = { targetPage ->
        syncStatusMessage = null
        settingsSubPage = targetPage
        assistantControllerLazy.value.refreshSettingsUi()
        sessionVm.setOverlaySheet(ActiveOverlaySheet.GlobalSettings)
    }
    var openRouterOAuthTabId by remember { mutableStateOf<String?>(null) }
    var bookmarksOpenedFromSwitcher by remember { mutableStateOf(false) }

    val cancelActiveSummarization: () -> Unit = {
        if (assistantControllerLazy.isInitialized()) {
            assistantControllerLazy.value.cancelAll()
        }
    }
    val triggerSummarizeActivePage: (Boolean) -> Unit = { animatePinch ->
        val session = activeSession
        if (session != null) {
            sessionVm.setOverlaySheet(ActiveOverlaySheet.PinchSummary)
            if (animatePinch) {
                scope.launch {
                    Animatable(pinchProgressState.floatValue).animateTo(
                        targetValue = 1f,
                        animationSpec = FocalMotion.pinchSnapSpring(),
                    ) {
                        pinchProgressState.floatValue = value
                    }
                }
            }
            assistantControllerLazy.value.startForSession(session)
        }
    }
    LaunchedEffect(activeSession?.sessionId) {
        cancelActiveSummarization()
    }

    // Translate active page in place using 100% on-device ML Kit (zero external proxy tabs)
    val translateActivePage: () -> Unit = {
        val session = activeSession
        val rawUrl = activeSessionState?.url.orEmpty()
        if (session != null && rawUrl.isNotBlank() && rawUrl != "about:blank") {
            when (activeSessionState?.translationStatus?.phase ?: PageTranslationPhase.ORIGINAL) {
                PageTranslationPhase.ORIGINAL,
                PageTranslationPhase.FAILED,
                -> session.translatePageInPlace(targetLanguageCode = Locale.getDefault().language)

                PageTranslationPhase.DOWNLOADING_MODEL,
                PageTranslationPhase.TRANSLATING,
                PageTranslationPhase.TRANSLATED,
                -> session.restoreOriginalPageLanguage()
            }
        }
    }

    // Handle external VIEW / focal-pair:// intents with explicit SAS confirmation (P0-6)
    // Always open external app links in a new Regular tab (deduplicating rapid bursts) so external apps can never hijack Private Aperture (Security P2-4)
    LaunchedEffect(externalIntentUri) {
        val uri = externalIntentUri ?: return@LaunchedEffect
        onExternalUriConsumed()
        if (uri.trim().startsWith("focal-pair://", ignoreCase = true)) {
            if (FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED) {
                sessionVm.stageIncomingPairingUri(uri)
            }
        } else {
            sessionVm.openExternalUrl(url = uri)
        }
    }

    // Handle Home-Screen Quick-Launch Widget & App Shortcut deep launch modes
    val latestRequestPrivateAperture by rememberUpdatedState(requestPrivateAperture)
    LaunchedEffect(pendingLaunchMode) {
        val mode = pendingLaunchMode ?: return@LaunchedEffect
        // Clearing the mode restarts this effect, which cancels it at the next suspension point.
        if (mode.startsWith(FocalQuickLaunchWidget.LAUNCH_MODE_TAB_PREFIX)) {
            val tabId = mode.removePrefix(FocalQuickLaunchWidget.LAUNCH_MODE_TAB_PREFIX)
            val openTabs = withContext(Dispatchers.IO) { databaseProvider().tabMetadataDao().getAllActiveTabsOnce() }
            if (openTabs.any { it.id == tabId }) sessionVm.selectTab(tabId, openTabs)
        }
        onLaunchModeConsumed()
        when (mode) {
            FocalQuickLaunchWidget.LAUNCH_MODE_SEARCH -> {
                sessionVm.openSearchSheet(forNewTab = false, privateMode = false)
            }
            FocalQuickLaunchWidget.LAUNCH_MODE_PRIVATE -> {
                latestRequestPrivateAperture(true) {
                    sessionVm.openSearchSheet(forNewTab = true, privateMode = true)
                }
            }
        }
    }

    // Replay any early taps, toggles, or typing captured on the Frame-1 native launch shell
    var instantTypedSearchQuery by remember { mutableStateOf("") }
    LaunchedEffect(overlaySheet) {
        if (overlaySheet != ActiveOverlaySheet.Search && instantTypedSearchQuery.isNotEmpty()) {
            instantTypedSearchQuery = ""
        }
    }
    LaunchedEffect(instantPendingInput) {
        val input = instantPendingInput ?: return@LaunchedEffect
        onInstantPendingInputConsumed()
        val applyPrivateFirst = input.privateToggled && !isPrivateAperture
        val executeAction: (Boolean) -> Unit = { effectivePriv ->
            when {
                !input.tappedPinUrl.isNullOrBlank() -> {
                    sessionVm.openUrlInTab(
                        url = input.tappedPinUrl,
                        privateMode = effectivePriv,
                        openInBackground = false,
                    )
                }
                !input.submittedQuery.isNullOrBlank() -> {
                    val raw = input.submittedQuery.trim()
                    val targetUrl = if (
                        raw.startsWith("http://", ignoreCase = true) ||
                        raw.startsWith("https://", ignoreCase = true)
                    ) {
                        raw
                    } else if ('.' in raw && !raw.any { it.isWhitespace() }) {
                        "https://$raw"
                    } else {
                        browserSettings.buildSearchUrl(raw)
                    }
                    sessionVm.openUrlInTab(
                        url = targetUrl,
                        privateMode = effectivePriv,
                        openInBackground = false,
                    )
                }
                input.dismissedScrim -> {
                    sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                }
                input.typedText.isNotEmpty() -> {
                    instantTypedSearchQuery = input.typedText
                }
            }
        }
        if (applyPrivateFirst) {
            latestRequestPrivateAperture(true) {
                sessionVm.setPrivateAperture(true)
                executeAction(true)
            }
        } else {
            executeAction(isPrivateAperture)
        }
    }


    val hasLoadedWebUrl = activeSession != null &&
        !activeSessionState?.url.isNullOrBlank() &&
        activeSessionState?.url != "about:blank"
    val popupOpeners by sessionVm.popupOpeners.collectAsStateWithLifecycle()
    val isPageOpenedTab = selectedTabId?.let(popupOpeners::containsKey) == true
    // A window written with `document.write` has content but no address.
    val hasPageContent = activeSession != null && (hasLoadedWebUrl || isPageOpenedTab)

    val activeErrorRecovery: NetworkErrorRecoveryUi? = remember(
        selectedTabId,
        activeSessionState?.loadError,
        activeSessionState?.canGoBack,
        activeAutoReloadUiState,
    ) {
        val loadErr = activeSessionState?.loadError
        val autoUi = activeAutoReloadUiState?.takeIf { it.tabId == selectedTabId }
        when {
            loadErr != null -> NetworkErrorRecoveryUi(
                url = loadErr.url,
                domain = loadErr.domain,
                effectiveKind = autoUi?.effectiveKind ?: loadErr.kind,
                rawErrorName = loadErr.rawErrorName,
                isPostResubmission = loadErr.isPostResubmission,
                isWaitingForNetwork = autoUi?.isWaitingForNetwork == true,
                isAutoRetrying = autoUi?.isAutoRetrying == true,
                isRetryScheduled = autoUi?.isRetryScheduled == true,
                attemptCount = autoUi?.attemptCount ?: 0,
                maxAttempts = autoUi?.maxAttempts ?: NetworkAutoReloadPolicy.HARD_MAX_AUTO_ATTEMPTS,
                canGoBack = activeSessionState?.canGoBack == true,
            )
            autoUi != null && autoUi.effectiveKind == app.focal.engine.api.PageLoadErrorKind.RENDERER_CRASHED ->
                NetworkErrorRecoveryUi(
                    url = autoUi.url,
                    domain = OriginKeyNormalizer.normalizeFromUrl(autoUi.url),
                    effectiveKind = autoUi.effectiveKind,
                    canGoBack = activeSessionState?.canGoBack == true,
                )
            else -> null
        }
    }
    val hasActiveLoadError = activeErrorRecovery != null

    LaunchedEffect(
        activeSession,
        hasLoadedWebUrl,
        hasActiveLoadError,
        overlaySheet == ActiveOverlaySheet.None,
        isInPictureInPictureMode,
        isFindInPageOpen,
        activeSessionState?.isElementZapperActive,
    ) {
        val enabled = hasLoadedWebUrl &&
            overlaySheet == ActiveOverlaySheet.None &&
            !isInPictureInPictureMode &&
            !isFindInPageOpen &&
            activeSessionState?.isElementZapperActive != true
        activeSession?.setPullToRefreshEnabled(enabled)
        if (!enabled) {
            resetPullToRefresh()
        }
    }

    // External Android App Links (`https://play.google.com/...`, YouTube, Spotify, `market://`, `intent://`)
    var pendingExternalAppPrompt by remember { mutableStateOf<PendingExternalAppPrompt?>(null) }
    val bypassedExternalHosts = remember(activeSession?.sessionId) { LinkedHashSet<String>() }
    val latestBrowserSettings by rememberUpdatedState(browserSettings)
    val latestIsPrivateAperture by rememberUpdatedState(isPrivateAperture)
    val latestUpdateBrowserSettings by rememberUpdatedState(updateBrowserSettings)

    LaunchedEffect(activeSession?.sessionId) {
        pendingExternalAppPrompt = null
    }

    LaunchedEffect(browserSettings.externalAppLinksMode) {
        if (browserSettings.externalAppLinksMode == ExternalAppLinksMode.ALWAYS) {
            bypassedExternalHosts.clear()
        }
    }

    val currentLoadedUrl = activeSessionState?.url.orEmpty()
    var currentPageExternalApp by remember { mutableStateOf<ExternalAppResolution?>(null) }
    LaunchedEffect(currentLoadedUrl, hasLoadedWebUrl, hasActiveLoadError) {
        if (
            !hasLoadedWebUrl ||
            hasActiveLoadError ||
            currentLoadedUrl.isBlank() ||
            OAuthUrlDetector.isAuthOrOAuthUrl(currentLoadedUrl)
        ) {
            currentPageExternalApp = null
        } else {
            currentPageExternalApp = withContext(Dispatchers.Default) {
                ExternalAppLinkResolver.resolveForUrl(context, currentLoadedUrl)
                    ?.takeIf { it.hasMatchingApp }
            }
        }
    }

    val openResolvedAppFromUserAction: (ExternalAppResolution) -> Unit = { resolution ->
        if (latestIsPrivateAperture || activeSession?.isPrivate == true) {
            pendingExternalAppPrompt = PendingExternalAppPrompt(
                resolution = resolution,
                onStayInBrowser = {},
            )
        } else {
            ExternalAppLinkResolver.launch(context, resolution)
        }
    }

    // Fullscreen video, page dialogs and HTTP sign-in for the visible tab only
    val pageUiHost = remember { PageUiHostState() }
    DisposableEffect(activeSession) {
        activeSession?.setUiHost(pageUiHost)
        onDispose {
            activeSession?.setUiHost(null)
            pageUiHost.reset()
        }
    }
    val latestImmutableActiveTabs by rememberUpdatedState(immutableActiveTabs)
    val latestOpenRouterOAuthTabId by rememberUpdatedState(openRouterOAuthTabId)

    DisposableEffect(activeSession) {
        val session = activeSession
        session?.setExternalAppNavigationInterceptor { req ->
            if (CloudAiConnectionManager.isOpenRouterCallbackUrl(req.url)) {
                val oauthTabId = latestOpenRouterOAuthTabId
                openRouterOAuthTabId = null
                assistantControllerLazy.value.handleOpenRouterCallback(req.url) { _ -> }
                if (oauthTabId != null) {
                    sessionVm.closeTab(oauthTabId, latestImmutableActiveTabs)
                } else if (session.state.value.canGoBack) {
                    session.goBack()
                }
                openGlobalSettings(SettingsSubPage.AiConnections)
                return@setExternalAppNavigationInterceptor true
            }

            val mode = latestBrowserSettings.externalAppLinksMode
            val isPrivate = session.isPrivate || latestIsPrivateAperture

            if (req.isCustomScheme) {
                val resolution = ExternalAppLinkResolver.resolveForUrl(context, req.url)
                    ?: return@setExternalAppNavigationInterceptor true
                if (!resolution.hasMatchingApp) {
                    val fallback = resolution.fallbackHttpUrl
                    if (!fallback.isNullOrBlank()) {
                        session.loadUrl(fallback)
                    }
                    return@setExternalAppNavigationInterceptor true
                }
                if (mode == ExternalAppLinksMode.NEVER && !req.hasUserGesture) {
                    return@setExternalAppNavigationInterceptor true
                }
                // Security P1-5: require explicit user gesture for automatic ALWAYS handoffs
                if (
                    mode == ExternalAppLinksMode.ALWAYS &&
                    !isPrivate &&
                    req.hasUserGesture
                ) {
                    val launched = ExternalAppLinkResolver.launch(context, resolution)
                    if (!launched && !resolution.fallbackHttpUrl.isNullOrBlank()) {
                        session.loadUrl(resolution.fallbackHttpUrl)
                    }
                    return@setExternalAppNavigationInterceptor true
                }
                pendingExternalAppPrompt = PendingExternalAppPrompt(
                    resolution = resolution,
                    onStayInBrowser = {
                        val fallback = resolution.fallbackHttpUrl
                        if (!fallback.isNullOrBlank()) {
                            session.loadUrl(fallback)
                        }
                    },
                )
                return@setExternalAppNavigationInterceptor true
            }

            // HTTPS / HTTP native App Link handoff (e.g. play.google.com, YouTube, Spotify, Maps)
            if (mode == ExternalAppLinksMode.NEVER) {
                return@setExternalAppNavigationInterceptor false
            }
            if (OAuthUrlDetector.isAuthOrOAuthUrl(req.url)) {
                return@setExternalAppNavigationInterceptor false
            }
            if (ExternalAppLinkResolver.isSameSiteHost(req.currentUrl, req.url)) {
                return@setExternalAppNavigationInterceptor false
            }
            val targetHost = ExternalAppLinkResolver.normalizeHostForComparison(req.url)
            if (targetHost != null && targetHost in bypassedExternalHosts) {
                return@setExternalAppNavigationInterceptor false
            }

            val resolution = ExternalAppLinkResolver.resolveForUrl(context, req.url)
            if (resolution == null || !resolution.hasMatchingApp) {
                return@setExternalAppNavigationInterceptor false
            }

            // Security P1-5: require explicit user gesture for automatic ALWAYS handoffs
            if (
                mode == ExternalAppLinksMode.ALWAYS &&
                !isPrivate &&
                req.hasUserGesture
            ) {
                if (ExternalAppLinkResolver.launch(context, resolution)) {
                    return@setExternalAppNavigationInterceptor true
                }
                return@setExternalAppNavigationInterceptor false
            }

            pendingExternalAppPrompt = PendingExternalAppPrompt(
                resolution = resolution,
                onStayInBrowser = {
                    if (targetHost != null) {
                        bypassedExternalHosts += targetHost
                    }
                    session.loadUrl(req.url)
                },
            )
            true
        }
        onDispose {
            session?.setExternalAppNavigationInterceptor(null)
        }
    }

    val statusStripFollowsPage =
        hasPageContent && !hasActiveLoadError && !isPrivateAperture && !activeSessionIsPrivate

    // Keep system status bar icons contrasted against Reader paper or top app chrome canvas,
    // and bottom navigation bar icons contrasted against Reader paper, live page bottom bar, or app chrome.
    val lightStatusBarIcons = when {
        overlaySheet is ActiveOverlaySheet.Reader -> {
            effectiveReaderPrefs.theme.id == ReaderPaperPalette.Obsidian.id
        }
        overlaySheet == ActiveOverlaySheet.None && statusStripFollowsPage -> glassState.lightStatusBarIcons
        else -> appDarkUi || isPrivateAperture
    }
    val lightNavigationBarIcons = when {
        overlaySheet is ActiveOverlaySheet.Reader -> {
            effectiveReaderPrefs.theme.id == ReaderPaperPalette.Obsidian.id
        }
        overlaySheet == ActiveOverlaySheet.None && statusStripFollowsPage -> {
            glassState.lightStatusBarIcons
        }
        else -> appDarkUi || isPrivateAperture
    }
    LaunchedEffect(lightStatusBarIcons, lightNavigationBarIcons) {
        val insetsController = WindowCompat.getInsetsController(activity.window, view)
        insetsController.isAppearanceLightStatusBars = !lightStatusBarIcons
        insetsController.isAppearanceLightNavigationBars = !lightNavigationBarIcons
    }

    val latestOverlaySheet by rememberUpdatedState(overlaySheet)
    val latestIsInPip by rememberUpdatedState(isInPictureInPictureMode)
    val latestHasLoadedWebUrl by rememberUpdatedState(hasPageContent)
    val latestHasActiveLoadError by rememberUpdatedState(hasActiveLoadError)
    val latestCurrentOrigin by rememberUpdatedState(currentOrigin)
    val latestMutateSiteOverrides by rememberUpdatedState(mutateSiteOverrides)

    val computeCleanWebSampleRect: () -> Rect? = {
        val rootInsets = ViewCompat.getRootWindowInsets(view)
        val statusTopPx = rootInsets?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
        val navBottomPx = rootInsets?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
        val dockClearancePx = with(density) { 140.dp.roundToPx() }
        val stripHeightPx = with(density) { 48.dp.roundToPx() }
        val horizontalInsetPx = with(density) { 16.dp.roundToPx() }
        AdaptiveGlassController.computeUnobstructedSampleRect(
            viewportWidthPx = view.width,
            viewportHeightPx = view.height,
            statusBarTopPx = statusTopPx,
            navigationBarBottomPx = navBottomPx,
            dockClearancePx = dockClearancePx,
            stripHeightPx = stripHeightPx,
            horizontalInsetPx = horizontalInsetPx,
        )
    }

    var settleSampleJob by remember { mutableStateOf<Job?>(null) }
    val scheduleSettledGlassSample: (Long) -> Unit = { delayMs ->
        settleSampleJob?.cancel()
        settleSampleJob = scope.launch {
            // The transition cover stays up until the page can draw. Sampling sooner reads the cover.
            latestActiveSessionRef?.awaitReadyToDraw()
            // The second read corrects a first one taken during a fade or before a late paint.
            for (waitMs in longArrayOf(delayMs, GLASS_CONFIRM_DELAY_MS)) {
                delay(waitMs)
                if (!latestHasLoadedWebUrl || latestHasActiveLoadError) {
                    adaptiveGlass.resetToDarkOled()
                    return@launch
                }
                if (latestOverlaySheet == ActiveOverlaySheet.None && !latestIsInPip) {
                    computeCleanWebSampleRect()?.let { rect ->
                        adaptiveGlass.onNavigationCommitted(activity.window, rect)
                    }
                }
            }
        }
    }

    val glassCache = remember { GlassLuminanceCache() }
    val appliedGlassContextHolder = remember {
        object {
            var value: GlassSampleContext? = null
        }
    }
    LaunchedEffect(privateTabs.isEmpty()) {
        if (privateTabs.isEmpty()) {
            glassCache.clearPrivate()
        }
    }

    // Apply cached/preview-sampled glass polarity FIRST on tab switch, Undo restore, site theme
    // change, or modal overlay dismissal (zero outgoing-tab/mode color bleed or 300-800ms theme lag),
    // then confirm with a fast settled PixelCopy readback.
    LaunchedEffect(
        selectedTabId,
        currentOrigin,
        activeSessionIsPrivate,
        hasPageContent,
        hasActiveLoadError,
        overlaySheet == ActiveOverlaySheet.None,
        overlaySheet is ActiveOverlaySheet.PageMenu,
        effectiveOverrides.siteThemeMode,
        isInPictureInPictureMode,
    ) {
        if (!hasPageContent || hasActiveLoadError) {
            settleSampleJob?.cancel()
            appliedGlassContextHolder.value = null
            adaptiveGlass.resetToDarkOled()
        } else if (
            activeSession.isPrivate == activeSessionIsPrivate &&
            overlaySheet == ActiveOverlaySheet.None &&
            !isInPictureInPictureMode
        ) {
            val tabId = selectedTabId
            val themeMode = effectiveOverrides.siteThemeMode
            val normalizedOrigin = OriginKeyNormalizer.normalize(currentOrigin)
            val previewBitmap = if (themeMode == SiteThemeMode.AUTO) {
                sessionVm.getCachedPreviewBitmap(tabId)
            } else {
                null
            }
            val cached = glassCache.resolve(
                tabId = tabId,
                rawOrigin = normalizedOrigin,
                isPrivate = activeSessionIsPrivate,
                siteThemeMode = themeMode,
                previewBitmap = previewBitmap,
            )
            if (cached != null) {
                adaptiveGlass.applyCachedState(cached)
            } else {
                adaptiveGlass.resetSurfaceForPendingSample(
                    defaultDarkGlass = GlassLuminanceCache.defaultPendingDarkGlass(
                        siteThemeMode = themeMode,
                        appDarkUi = appDarkUi,
                        activeSessionIsPrivate = activeSessionIsPrivate,
                    ),
                )
            }
            appliedGlassContextHolder.value = tabId?.let {
                GlassSampleContext(
                    tabId = it,
                    normalizedOrigin = normalizedOrigin,
                    isPrivate = activeSessionIsPrivate,
                    siteThemeMode = themeMode,
                )
            }
            if (activeSessionState?.isLoading != true) {
                // Schedule strictly past web_transition_cover hold+fadeOut (~220ms) and overlay
                // exit fadeOut (~130ms) so PixelCopy always samples the live unobstructed WebView.
                scheduleSettledGlassSample(280L)
            }
        } else {
            // Cancel pending samples and invalidate any in-flight PixelCopy while an overlay
            // or Picture-in-Picture is active so stale readbacks cannot poison glassCache.
            settleSampleJob?.cancel()
            appliedGlassContextHolder.value = null
            adaptiveGlass.invalidateInFlightSamples()
            // Keep the live dock behind PageMenu synchronized when the user toggles Site Theme
            // so frame 0 of sheet dismissal never flashes a stale AUTO surface color.
            if (
                overlaySheet is ActiveOverlaySheet.PageMenu &&
                activeSession.isPrivate == activeSessionIsPrivate &&
                !isInPictureInPictureMode
            ) {
                val tabId = selectedTabId
                val themeMode = effectiveOverrides.siteThemeMode
                val normalizedOrigin = OriginKeyNormalizer.normalize(currentOrigin)
                val previewBitmap = if (themeMode == SiteThemeMode.AUTO) {
                    sessionVm.getCachedPreviewBitmap(tabId)
                } else {
                    null
                }
                val cached = glassCache.resolve(
                    tabId = tabId,
                    rawOrigin = normalizedOrigin,
                    isPrivate = activeSessionIsPrivate,
                    siteThemeMode = themeMode,
                    previewBitmap = previewBitmap,
                )
                if (cached != null) {
                    adaptiveGlass.applyCachedState(cached)
                } else {
                    adaptiveGlass.resetSurfaceForPendingSample(
                        defaultDarkGlass = GlassLuminanceCache.defaultPendingDarkGlass(
                            siteThemeMode = themeMode,
                            appDarkUi = appDarkUi,
                            activeSessionIsPrivate = activeSessionIsPrivate,
                        ),
                    )
                }
            }
        }
    }

    // A page can finish before this host collects its events, for example a cached page restored on
    // a cold start. The loading state cannot be missed, so sample from it when no sample exists.
    LaunchedEffect(activeSession, activeSessionState?.isLoading, hasPageContent) {
        if (
            hasPageContent &&
            activeSessionState?.isLoading == false &&
            overlaySheet == ActiveOverlaySheet.None &&
            adaptiveGlass.state.value.sampledSurfaceArgb == null
        ) {
            scheduleSettledGlassSample(280L)
        }
    }

    // Record settled live PixelCopy samples AFTER restore/reset, verifying glassState matches the
    // currently applied (tab, origin, aperture, siteThemeMode) context so stale outgoing samples
    // can never poison incoming LIGHT or tab cache entries.
    LaunchedEffect(
        glassState,
        selectedTabId,
        currentOrigin,
        activeSessionIsPrivate,
        effectiveOverrides.siteThemeMode,
        overlaySheet == ActiveOverlaySheet.None,
        isInPictureInPictureMode,
        hasLoadedWebUrl,
        hasActiveLoadError,
        activeSessionState?.isLoading,
    ) {
        val tabId = selectedTabId ?: return@LaunchedEffect
        val themeMode = effectiveOverrides.siteThemeMode
        val normalizedOrigin = OriginKeyNormalizer.normalize(currentOrigin)
        val currentContext = GlassSampleContext(
            tabId = tabId,
            normalizedOrigin = normalizedOrigin,
            isPrivate = activeSessionIsPrivate,
            siteThemeMode = themeMode,
        )
        if (
            activeSession != null &&
            activeSession.isPrivate == activeSessionIsPrivate &&
            overlaySheet == ActiveOverlaySheet.None &&
            !isInPictureInPictureMode &&
            hasLoadedWebUrl &&
            !hasActiveLoadError &&
            activeSessionState?.isLoading != true &&
            appliedGlassContextHolder.value == currentContext &&
            adaptiveGlass.state.value == glassState &&
            adaptiveGlass.state.value.sampledSurfaceArgb != null
        ) {
            glassCache.record(
                tabId = tabId,
                rawOrigin = normalizedOrigin,
                isPrivate = activeSessionIsPrivate,
                siteThemeMode = themeMode,
                state = glassState,
            )
        }
    }

    var downloadBannerNotice by remember { mutableStateOf<DownloadBannerNotice?>(null) }
    LaunchedEffect(downloadBannerNotice) {
        val notice = downloadBannerNotice ?: return@LaunchedEffect
        if (!notice.isInProgress) {
            delay(if (notice.savedRecord != null) 6_000L else 4_200L)
            if (downloadBannerNotice === notice) {
                downloadBannerNotice = null
            }
        }
    }

    val downloadPlanner = remember(context, scope, downloadPrompts) {
        DownloadPlanner(
            context = context,
            scope = scope,
            queue = downloadPrompts,
            settings = { latestBrowserSettings },
            aiSettings = cloudAiStoreProvider,
            assistant = cloudPageAssistantProvider,
        )
    }
    // A failed download that is started again goes to the folder chosen the first time.
    val downloadFolders = remember { mutableMapOf<String, DownloadFolder>() }

    LaunchedEffect(activeSession) {
        val session = activeSession ?: return@LaunchedEffect
        session.downloadRequests.collect { event ->
            val isPriv = session.isPrivate || latestIsPrivateAperture
            val proposedName = BrowserDownloadManager.proposeFileName(event)
            val isInlineData = event.url.trim().startsWith("data:", ignoreCase = true)
            val showProgressBanner = { name: String ->
                downloadBannerNotice = DownloadBannerNotice(
                    fileName = name,
                    isInProgress = true,
                )
            }
            if (!isInlineData && !latestBrowserSettings.askBeforeSaving) showProgressBanner(proposedName)
            val closeEmptyTab: suspend () -> Unit = {
                // Not earlier: a closed session no longer supplies cookies.
                withContext(Dispatchers.Main.immediate) {
                    // The user can be in another tab by now, for example when several sheets wait.
                    val emptyTabId = liveSessions.entries.firstOrNull { it.value === session }?.key
                    if (emptyTabId != null) {
                        sessionVm.closeTab(emptyTabId, latestImmutableActiveTabs, offerUndo = false)
                    }
                }
            }
            val recordId = "dl-${UUID.randomUUID()}"
            val originDomain = runCatching {
                Uri.parse(event.url.trim()).host?.removePrefix("www.").orEmpty()
            }.getOrDefault("")
            val job = scope.launch(Dispatchers.IO) {
                try {
                    val plan = withContext(Dispatchers.Main.immediate) {
                        downloadPlanner.plan(
                            request = DownloadPlanRequest(
                                proposedName = proposedName,
                                mimeType = event.mimeType,
                                sizeBytes = event.contentLength,
                                url = event.url.trim().takeUnless { isInlineData }.orEmpty(),
                                sourceDomain = originDomain.ifBlank { session.state.value.domain },
                                isPrivate = isPriv,
                            ),
                            session = session,
                        ).also { if (it != null && !isInlineData) showProgressBanner(it.fileName ?: proposedName) }
                    }
                    if (plan == null) {
                        if (event.isFromEmptyTab && !isPriv) closeEmptyTab()
                        return@launch
                    }
                    val initialName = plan.fileName ?: proposedName
                    downloadFolders[recordId] = plan.folder
                    val hasSessionCookies = !isInlineData && !session.getCookieHeader(event.url.trim()).isNullOrBlank()
                    if (!isPriv && !isInlineData && hasSessionCookies) {
                        databaseProvider().downloadRecordDao().upsert(
                            DownloadRecordEntity(
                                id = recordId,
                                url = event.url.trim(),
                                fileName = initialName,
                                mimeType = event.mimeType,
                                originDomain = originDomain,
                                downloadManagerId = -1L,
                                createdAtEpochMs = System.currentTimeMillis(),
                                status = DownloadRecordStatus.RUNNING,
                                bytesDownloaded = 0L,
                                totalBytes = event.contentLength,
                            ),
                        )
                    }
                    val outcome = BrowserDownloadManager.handleDownloadRequest(
                        context = context,
                        event = event,
                        cookieProvider = { targetUrl -> session.getCookieHeader(targetUrl) },
                        isPrivateSession = isPriv,
                        plan = plan,
                        recordId = recordId,
                        onProgress = if (!isPriv && !isInlineData) {
                            { bytesDown, totalBytes ->
                                scope.launch(Dispatchers.IO) {
                                    databaseProvider().downloadRecordDao().updateRunningProgress(
                                        id = recordId,
                                        bytesDownloaded = bytesDown,
                                        totalBytes = totalBytes,
                                    )
                                }
                            }
                        } else {
                            null
                        },
                        isCancelled = { !coroutineContext.isActive },
                    )
                    when (outcome) {
                        is BrowserDownloadOutcome.Started -> {
                            if (!isPriv) {
                                databaseProvider().downloadRecordDao().upsert(outcome.record)
                                downloadProgressMonitorLazy.value.notifyDownloadEnqueued()
                            }
                            withContext(Dispatchers.Main.immediate) {
                                downloadBannerNotice = DownloadBannerNotice(
                                    fileName = outcome.record.fileName,
                                    isCompleted = false,
                                    isInProgress = false,
                                )
                            }
                        }
                        is BrowserDownloadOutcome.Completed -> {
                            if (!isPriv) {
                                databaseProvider().downloadRecordDao().upsert(outcome.record)
                            }
                            withContext(Dispatchers.Main.immediate) {
                                downloadBannerNotice = DownloadBannerNotice(
                                    fileName = outcome.record.fileName,
                                    isCompleted = true,
                                    isInProgress = false,
                                    savedRecord = outcome.record,
                                )
                            }
                        }
                        is BrowserDownloadOutcome.Failed -> {
                            if (!isPriv && !isInlineData) {
                                databaseProvider().downloadRecordDao().upsert(
                                    DownloadRecordEntity(
                                        id = recordId,
                                        url = event.url.trim(),
                                        fileName = outcome.fileName.orEmpty().ifBlank { initialName },
                                        mimeType = event.mimeType,
                                        originDomain = originDomain,
                                        downloadManagerId = -1L,
                                        createdAtEpochMs = System.currentTimeMillis(),
                                        status = DownloadRecordStatus.FAILED,
                                        failureReason = outcome.reason,
                                    ),
                                )
                            }
                            withContext(Dispatchers.Main.immediate) {
                                downloadBannerNotice = DownloadBannerNotice(
                                    fileName = outcome.fileName.orEmpty().ifBlank { initialName },
                                    errorMessage = outcome.reason,
                                )
                            }
                        }
                    }
                    if (event.isFromEmptyTab && !isPriv && outcome !is BrowserDownloadOutcome.Failed) closeEmptyTab()
                } catch (ce: CancellationException) {
                    if (!isPriv) {
                        withContext(NonCancellable + Dispatchers.IO) {
                            databaseProvider().downloadRecordDao().updateProgressAndStatus(
                                id = recordId,
                                status = DownloadRecordStatus.CANCELLED,
                                bytesDownloaded = 0L,
                                totalBytes = -1L,
                            )
                        }
                    }
                    throw ce
                } finally {
                    activeHttpDownloadJobs.remove(recordId)
                }
            }
            activeHttpDownloadJobs[recordId] = job
        }
    }

    // Sync active EngineSession UI events (Link Peek, Scroll Luminance, Navigation, PageLoaded, Downloads, Uploads, Permissions, Zapper)
    LaunchedEffect(activeSession) {
        val session = activeSession ?: return@LaunchedEffect

        session.events.collect { event ->
            when (event) {
                is EngineSessionEvent.AnchorLongPressed -> {
                    sessionVm.setOverlaySheet(
                        ActiveOverlaySheet.LinkPeek(
                            rawUrl = event.rawUrl,
                            imageUrl = event.imageUrl,
                        ),
                    )
                }
                is EngineSessionEvent.ScrollTouchStateChanged -> {
                    isWebViewTouchScrolling = event.isTouching
                    if (event.isTouching) {
                        bottomBarSettleTimerJob?.cancel()
                        bottomBarSnapJob?.cancel()
                        scrollBarController.syncFraction(
                            fraction = bottomBarScrollHideState.floatValue,
                            hidden = bottomBarHiddenTarget,
                        )
                    } else {
                        scheduleBottomBarSettle()
                    }
                }
                is EngineSessionEvent.ScrollDeltaChanged -> {
                    if (accessibilityManager?.isTouchExplorationEnabled == true) {
                        if (bottomBarScrollHideState.floatValue > 0f) {
                            revealBottomBarSmoothly()
                        }
                    } else {
                        bottomBarSnapJob?.cancel()
                        val eventTimeMs = if (event.timestampMs > 0L) event.timestampMs else SystemClock.uptimeMillis()
                        val step = scrollBarController.onScrollDelta(
                            scrollY = event.scrollY,
                            deltaY = event.deltaY,
                            timestampMs = eventTimeMs,
                            density = density.density,
                        )
                        bottomBarScrollHideState.floatValue = step.fraction
                        if (bottomBarHiddenTarget != step.settledHidden) {
                            bottomBarHiddenTarget = step.settledHidden
                        }
                        if (!event.isTouchActive && !isWebViewTouchScrolling) {
                            scheduleBottomBarSettle()
                        } else {
                            bottomBarSettleTimerJob?.cancel()
                        }
                    }
                    if (
                        latestOverlaySheet == ActiveOverlaySheet.None &&
                        !latestIsInPip &&
                        latestHasLoadedWebUrl &&
                        !latestHasActiveLoadError &&
                        adaptiveGlass.canSampleOnScrollNow() &&
                        AdaptiveGlassController.shouldSampleOnScroll(
                            fullHideBottomBarOnScroll = latestBrowserSettings.fullHideBottomBarOnScroll,
                            bottomBarHideFraction = bottomBarScrollHideState.floatValue,
                        )
                    ) {
                        computeCleanWebSampleRect()?.let { rect ->
                            adaptiveGlass.onViewportScrolled(activity.window, rect)
                        }
                    }
                }
                is EngineSessionEvent.PullToRefreshGesture -> {
                    if (event.isActive) {
                        pullToRefreshAnimJob?.cancel()
                        isPullRefreshing = false
                        val progress = PullToRefreshPhysics.progressForRawPullDp(event.rawPullDp)
                        pullToRefreshProgressState.floatValue = progress
                        if (progress >= 1f && !pullToRefreshHapticSent) {
                            pullToRefreshHapticSent = true
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        } else if (progress < 0.88f) {
                            pullToRefreshHapticSent = false
                        }
                    } else {
                        pullToRefreshHapticSent = false
                        pullToRefreshAnimJob?.cancel()
                        if (event.released && PullToRefreshPhysics.shouldTriggerRefresh(event.rawPullDp)) {
                            isPullRefreshing = true
                            sessionVm.reloadActiveTab()
                            pullToRefreshAnimJob = scope.launch {
                                Animatable(pullToRefreshProgressState.floatValue).animateTo(
                                    targetValue = PullToRefreshPhysics.REFRESH_HOLD_PROGRESS,
                                    animationSpec = FocalMotion.smartPillSpring(),
                                ) {
                                    pullToRefreshProgressState.floatValue = value
                                }
                                val startMs = SystemClock.uptimeMillis()
                                delay(420L)
                                while (
                                    session.state.value.isLoading &&
                                    (SystemClock.uptimeMillis() - startMs) < 4_500L
                                ) {
                                    delay(90L)
                                }
                                Animatable(pullToRefreshProgressState.floatValue).animateTo(
                                    targetValue = 0f,
                                    animationSpec = FocalMotion.smartPillSpring(),
                                ) {
                                    pullToRefreshProgressState.floatValue = value
                                }
                                isPullRefreshing = false
                            }
                        } else {
                            isPullRefreshing = false
                            pullToRefreshAnimJob = scope.launch {
                                Animatable(pullToRefreshProgressState.floatValue).animateTo(
                                    targetValue = 0f,
                                    animationSpec = FocalMotion.smartPillSpring(),
                                ) {
                                    pullToRefreshProgressState.floatValue = value
                                }
                            }
                        }
                    }
                }
                is EngineSessionEvent.NavigationCommitted -> {
                    isWebViewTouchScrolling = false
                    revealBottomBarSmoothly()
                    // Debounced post-paint sample past WebView's transient blank canvas
                    scheduleSettledGlassSample(180L)
                }
                is EngineSessionEvent.PageLoaded -> {
                    sessionVm.recordHistoryVisit(
                        url = event.url,
                        title = session.state.value.title,
                        isPrivate = session.isPrivate,
                    )
                    // Coalesced settled re-sample after DOM/CSS/SPA hydration (cancels any pending NavigationCommitted sample)
                    scheduleSettledGlassSample(180L)
                }
                is EngineSessionEvent.MainFrameLoadFailed -> {
                    settleSampleJob?.cancel()
                    adaptiveGlass.resetToDarkOled()
                }
                is EngineSessionEvent.RenderProcessGone -> {
                    settleSampleJob?.cancel()
                    adaptiveGlass.resetToDarkOled()
                }
                is EngineSessionEvent.DownloadRequested -> Unit // Collected from downloadRequests below.
                is EngineSessionEvent.InlineDownloadReady -> {
                    val isPriv = session.isPrivate || latestIsPrivateAperture
                    scope.launch(Dispatchers.IO) {
                        val plan = withContext(Dispatchers.Main.immediate) {
                            downloadPlanner.plan(
                                request = DownloadPlanRequest(
                                    proposedName = DownloadFileNameSanitizer.sanitizeAndResolve(
                                        preferredName = event.fileName,
                                        mimeType = event.mimeType,
                                    ),
                                    mimeType = event.mimeType,
                                    sizeBytes = event.byteCount,
                                    url = "",
                                    sourceDomain = event.originDomain,
                                    isPrivate = isPriv,
                                ),
                                session = session,
                            )
                        }
                        if (plan == null) {
                            runCatching { File(event.tempFilePath).delete() }
                            return@launch
                        }
                        val outcome = BrowserDownloadManager.handleInlineBlobReady(
                            context = context,
                            event = event,
                            plan = plan,
                        )
                        when (outcome) {
                            is BrowserDownloadOutcome.Completed -> {
                                if (!isPriv) {
                                    databaseProvider().downloadRecordDao().upsert(outcome.record)
                                }
                                withContext(Dispatchers.Main.immediate) {
                                    downloadBannerNotice = DownloadBannerNotice(
                                        fileName = outcome.record.fileName,
                                        isCompleted = true,
                                        isInProgress = false,
                                        savedRecord = outcome.record,
                                    )
                                }
                            }
                            is BrowserDownloadOutcome.Failed -> {
                                withContext(Dispatchers.Main.immediate) {
                                    downloadBannerNotice = DownloadBannerNotice(
                                        fileName = outcome.fileName.orEmpty().ifBlank { "file" },
                                        errorMessage = outcome.reason,
                                    )
                                }
                            }
                            is BrowserDownloadOutcome.Started -> Unit
                        }
                    }
                }
                is EngineSessionEvent.DownloadFailed -> {
                    downloadBannerNotice = DownloadBannerNotice(
                        fileName = event.fileName.orEmpty().ifBlank { "file" },
                        errorMessage = event.reason,
                    )
                }
                is EngineSessionEvent.FileChooserRequested -> {
                    pendingFileChooserCallback?.invoke(null)
                    pendingFileChooserCallback = event.onResult
                    val mimeArray = event.mimeTypes
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                        .ifEmpty { listOf("*/*") }
                        .toTypedArray()
                    runCatching {
                        if (event.allowMultiple) {
                            openMultipleDocumentsLauncher.launch(mimeArray)
                        } else {
                            openSingleDocumentLauncher.launch(mimeArray)
                        }
                    }.onFailure {
                        completePendingFileChooser(null)
                    }
                }
                is EngineSessionEvent.SitePermissionRequested -> {
                    pendingSitePermission?.onDecision?.invoke(false)
                    pendingOsPermissionRequest?.onDecision?.invoke(false)
                    pendingOsPermissionRequest = null
                    pendingSitePermission = event
                }
                is EngineSessionEvent.PopupBlocked -> {
                    downloadBannerNotice = DownloadBannerNotice(
                        fileName = "Pop-up",
                        isCompleted = true,
                        customMessage = "Blocked a pop-up ad from ${event.domain.ifBlank { "this page" }}",
                    )
                }
                // The ViewModel closes page-opened tabs, including tabs in the background.
                EngineSessionEvent.CloseWindowRequested -> Unit
                is EngineSessionEvent.ElementZapped -> {
                    val selector = event.cssSelector.trim()
                    if (selector.isNotEmpty()) {
                        val targetOrigin = OriginKeyNormalizer.normalize(
                            event.origin.ifBlank { latestCurrentOrigin },
                        )
                        if (targetOrigin.isNotEmpty()) {
                            val isPriv = session.isPrivate
                            latestMutateSiteOverrides(targetOrigin, isPriv) { current ->
                                current.copy(
                                    hiddenCssSelectors = (current.hiddenCssSelectors + selector).distinct(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Lease-based exclusivity across tab scrub, Pinch-to-Summarize, sheet drags, and Predictive Back
    val gestureLeaseController = remember { GestureLeaseController() }

    // Android 14–16 Predictive Back Handler: shrinks & translates active sheet or web page 1:1 with finger (P1-5)
    val canInterceptBack = pageUiHost.isBlocking ||
        downloadPrompts.current != null ||
        renamingDownload != null ||
        pendingPairingRequest != null ||
        pendingSitePermission != null ||
        pendingExternalAppPrompt != null ||
        overlaySheet != ActiveOverlaySheet.None ||
        isFindInPageOpen ||
        (activeSessionState?.isElementZapperActive == true) ||
        (activeSessionState?.canGoBack == true) ||
        isPageOpenedTab
    PredictiveBackHandler(enabled = canInterceptBack) { backFlow ->
        val backToken = gestureLeaseController.preemptForSystem(GestureLeaseOwner.PREDICTIVE_BACK)
        try {
            backFlow.collect { backEvent ->
                predictiveBackSwipeEdgeState.intValue = backEvent.swipeEdge
                predictiveBackProgressState.floatValue = backEvent.progress
            }
            predictiveBackProgressState.floatValue = 0f
            when {
                pageUiHost.handleBack() -> Unit
                downloadPrompts.current != null -> downloadPrompts.answer(null)
                renamingDownload != null -> renamingDownload = null
                pendingPairingRequest != null -> sessionVm.dismissPendingPairing()
                pendingSitePermission != null -> resolvePendingSitePermission(false)
                pendingExternalAppPrompt != null -> pendingExternalAppPrompt = null
                overlaySheet == ActiveOverlaySheet.GlobalSettings && settingsSubPage.parent != null -> {
                    settingsSubPage = settingsSubPage.parent ?: SettingsSubPage.Root
                }
                overlaySheet == ActiveOverlaySheet.PageMenu && pageMenuTab != PageMenuTab.MENU -> {
                    pageMenuTab = PageMenuTab.MENU
                }
                overlaySheet == ActiveOverlaySheet.PinchSummary && assistantUiState.isCollapsedForCitation -> {
                    if (assistantControllerLazy.isInitialized()) assistantControllerLazy.value.restoreFromCitation()
                }
                overlaySheet == ActiveOverlaySheet.TabSwitcher -> {
                    sessionVm.dismissTabSwitcher(immutableActiveTabs)
                }
                overlaySheet != ActiveOverlaySheet.None -> {
                    if (overlaySheet == ActiveOverlaySheet.PinchSummary) {
                        cancelActiveSummarization()
                        pinchProgressState.floatValue = 0f
                    }
                    if (overlaySheet is ActiveOverlaySheet.Reader) {
                        activeSessionState?.url?.takeIf { it.isNotBlank() }?.let { url ->
                            dismissedAutoReaderUrls = dismissedAutoReaderUrls + url
                        }
                    }
                    sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                }
                isFindInPageOpen -> {
                    isFindInPageOpen = false
                    activeSession?.clearFindInPage()
                }
                activeSessionState?.isElementZapperActive == true -> {
                    activeSession?.setElementZapperActive(false)
                }
                activeSessionState?.canGoBack != true && isPageOpenedTab -> {
                    selectedTabId?.let(sessionVm::closePopupWindow)
                }
                else -> activeSession?.goBack()
            }
        } catch (_: CancellationException) {
            predictiveBackProgressState.floatValue = 0f
        } finally {
            gestureLeaseController.release(backToken)
        }
    }

    val searchPins = remember(quickSearchBookmarks) {
        if (quickSearchBookmarks.isEmpty()) {
            DefaultSearchSquirclePins
        } else {
            quickSearchBookmarks.mapNotNull { b ->
                val url = b.url ?: return@mapNotNull null
                QuickSquirclePin(
                    id = b.id,
                    shortCode = b.shortCode ?: b.title.take(2).uppercase(),
                    title = b.title,
                    url = url,
                )
            }.toImmutableList()
        }
    }

    val displayedTabCount = if (isPrivateAperture) {
        privateTabs.size.coerceAtLeast(if (activeSession?.isPrivate == true) 1 else 0)
    } else {
        immutableActiveTabs.size.coerceAtLeast(if (activeSession != null && !activeSession.isPrivate) 1 else 0)
    }

    val historyBackPreview = remember(
        activeSession?.sessionId,
        activeSessionState?.url,
        activeSessionState?.canGoBack,
    ) {
        if (activeSessionState?.canGoBack == true) {
            activeSession?.getHistoryBackPreview()
        } else {
            null
        }
    }

    val totalBlockedTrackers = remember(allActiveTabs, privateTabs, activeSessionState?.blockedTrackersInSession) {
        val persistedSum = allActiveTabs.sumOf { it.blockedTrackersCount.toLong() } +
            privateTabs.sumOf { it.blockedTrackersCount.toLong() }
        val activeSessionCount = activeSessionState?.blockedTrackersInSession ?: 0L
        maxOf(persistedSum, activeSessionCount)
    }

    val saveImageToDownloads: (String) -> Unit = { imageUrl ->
        val sessionSnapshot = activeSession
        val isPriv = sessionSnapshot?.isPrivate == true || isPrivateAperture
        val referer = sessionSnapshot?.state?.value?.url
        scope.launch(Dispatchers.IO) {
            val event = EngineSessionEvent.DownloadRequested(
                url = imageUrl,
                mimeType = inferImageMimeType(imageUrl),
                contentLength = -1L,
                refererUrl = referer,
            )
            val plan = withContext(Dispatchers.Main.immediate) {
                downloadPlanner.plan(
                    request = DownloadPlanRequest(
                        proposedName = BrowserDownloadManager.proposeFileName(event),
                        mimeType = event.mimeType,
                        sizeBytes = -1L,
                        url = imageUrl.takeUnless { it.startsWith("data:", ignoreCase = true) }.orEmpty(),
                        sourceDomain = sessionSnapshot?.state?.value?.domain.orEmpty(),
                        isPrivate = isPriv,
                    ),
                    session = sessionSnapshot,
                )
            } ?: return@launch
            val outcome = BrowserDownloadManager.handleDownloadRequest(
                context = context,
                event = event,
                cookieProvider = { targetUrl -> sessionSnapshot?.getCookieHeader(targetUrl) },
                isPrivateSession = isPriv,
                plan = plan,
            )
            when (outcome) {
                is BrowserDownloadOutcome.Started -> {
                    if (!isPriv) {
                        databaseProvider().downloadRecordDao().upsert(outcome.record)
                        downloadProgressMonitorLazy.value.notifyDownloadEnqueued()
                    }
                    withContext(Dispatchers.Main.immediate) {
                        downloadBannerNotice = DownloadBannerNotice(
                            fileName = outcome.record.fileName,
                            isCompleted = false,
                        )
                    }
                }
                is BrowserDownloadOutcome.Completed -> {
                    if (!isPriv) {
                        databaseProvider().downloadRecordDao().upsert(outcome.record)
                    }
                    withContext(Dispatchers.Main.immediate) {
                        downloadBannerNotice = DownloadBannerNotice(
                            fileName = outcome.record.fileName,
                            isCompleted = true,
                            savedRecord = outcome.record,
                        )
                    }
                }
                is BrowserDownloadOutcome.Failed -> {
                    withContext(Dispatchers.Main.immediate) {
                        downloadBannerNotice = DownloadBannerNotice(
                            fileName = outcome.fileName.orEmpty().ifBlank { "image" },
                            errorMessage = outcome.reason,
                        )
                    }
                }
            }
        }
    }

    val cancelDownloadRecord: (DownloadRecordEntity) -> Unit = { record ->
        activeHttpDownloadJobs.remove(record.id)?.cancel()
        if (record.downloadManagerId >= 0L) {
            BrowserDownloadManager.cancelSystemDownload(context, record.downloadManagerId)
        }
        scope.launch(Dispatchers.IO) {
            databaseProvider().downloadRecordDao().updateProgressAndStatus(
                id = record.id,
                status = DownloadRecordStatus.CANCELLED,
                bytesDownloaded = record.bytesDownloaded,
                totalBytes = record.totalBytes,
            )
        }
    }

    val retryDownloadRecord: (DownloadRecordEntity) -> Unit = { record ->
        val rawUrl = record.url.trim()
        if (rawUrl.startsWith("https://", ignoreCase = true) || rawUrl.startsWith("http://", ignoreCase = true)) {
            val recordId = record.id
            downloadBannerNotice = DownloadBannerNotice(
                fileName = record.fileName.ifBlank { "file" },
                isInProgress = true,
            )
            val job = scope.launch(Dispatchers.IO) {
                try {
                    databaseProvider().downloadRecordDao().upsert(
                        record.copy(
                            status = DownloadRecordStatus.RUNNING,
                            bytesDownloaded = 0L,
                            totalBytes = -1L,
                            failureReason = "",
                            createdAtEpochMs = System.currentTimeMillis(),
                        ),
                    )
                    // Privacy P0 #5: Room download records are strictly non-private; NEVER read
                    // cookies from an active Private Aperture EngineSession when retrying them.
                    val regularCookieProvider: (String) -> String? = { targetUrl ->
                        runCatching {
                            android.webkit.CookieManager.getInstance().getCookie(targetUrl)
                        }.getOrNull()?.takeIf { it.isNotBlank() }
                    }
                    val outcome = BrowserDownloadManager.handleDownloadRequest(
                        context = context,
                        event = EngineSessionEvent.DownloadRequested(
                            url = rawUrl,
                            mimeType = record.mimeType,
                            suggestedFileName = record.fileName.takeIf { it.isNotBlank() },
                            contentLength = -1L,
                        ),
                        cookieProvider = regularCookieProvider,
                        isPrivateSession = false,
                        plan = DownloadPlan(
                            fileName = record.fileName.takeIf { it.isNotBlank() },
                            folder = downloadFolders[recordId]
                                ?: DownloadFolders.resolve(context, latestBrowserSettings.downloadFolderUri),
                        ),
                        recordId = recordId,
                        onProgress = { bytesDown, totalBytes ->
                            scope.launch(Dispatchers.IO) {
                                databaseProvider().downloadRecordDao().updateRunningProgress(
                                    id = recordId,
                                    bytesDownloaded = bytesDown,
                                    totalBytes = totalBytes,
                                )
                            }
                        },
                        isCancelled = { !coroutineContext.isActive },
                    )
                    when (outcome) {
                        is BrowserDownloadOutcome.Started -> {
                            databaseProvider().downloadRecordDao().upsert(outcome.record)
                            downloadProgressMonitorLazy.value.notifyDownloadEnqueued()
                            withContext(Dispatchers.Main.immediate) {
                                downloadBannerNotice = DownloadBannerNotice(
                                    fileName = outcome.record.fileName,
                                    isCompleted = false,
                                )
                            }
                        }
                        is BrowserDownloadOutcome.Completed -> {
                            databaseProvider().downloadRecordDao().upsert(outcome.record)
                            withContext(Dispatchers.Main.immediate) {
                                downloadBannerNotice = DownloadBannerNotice(
                                    fileName = outcome.record.fileName,
                                    isCompleted = true,
                                    savedRecord = outcome.record,
                                )
                            }
                        }
                        is BrowserDownloadOutcome.Failed -> {
                            databaseProvider().downloadRecordDao().upsert(
                                record.copy(
                                    status = DownloadRecordStatus.FAILED,
                                    failureReason = outcome.reason,
                                ),
                            )
                            withContext(Dispatchers.Main.immediate) {
                                downloadBannerNotice = DownloadBannerNotice(
                                    fileName = outcome.fileName.orEmpty().ifBlank { record.fileName },
                                    errorMessage = outcome.reason,
                                )
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        databaseProvider().downloadRecordDao().updateProgressAndStatus(
                            id = recordId,
                            status = DownloadRecordStatus.CANCELLED,
                            bytesDownloaded = 0L,
                            totalBytes = -1L,
                        )
                    }
                    throw ce
                } finally {
                    activeHttpDownloadJobs.remove(recordId)
                }
            }
            activeHttpDownloadJobs[recordId] = job
        }
    }

    val printOrSavePdfActivePage: () -> Unit = {
        val session = activeSession
        if (session != null) {
            val title = session.state.value.title.ifBlank { session.state.value.domain }
            val started = BrowserPageExportManager.printOrSavePdf(
                activity = activity,
                session = session,
                pageTitle = title,
            )
            if (!started) {
                downloadBannerNotice = DownloadBannerNotice(
                    fileName = "Save as PDF",
                    errorMessage = "Print service unavailable on this device",
                )
            }
        }
    }

    val captureFullPageScreenshotActivePage: () -> Unit = {
        val session = activeSession
        if (session != null) {
            val title = session.state.value.title.ifBlank { session.state.value.domain }
            val originDomain = session.state.value.domain
            val isPriv = session.isPrivate || isPrivateAperture
            downloadBannerNotice = DownloadBannerNotice(
                fileName = "Full-page screenshot",
                isInProgress = true,
            )
            session.captureFullPageScreenshot { stitchedBitmap ->
                if (stitchedBitmap == null) {
                    downloadBannerNotice = DownloadBannerNotice(
                        fileName = "Full-page screenshot",
                        errorMessage = "Could not capture full page",
                    )
                } else if (!scope.isActive) {
                    runCatching { if (!stitchedBitmap.isRecycled) stitchedBitmap.recycle() }
                } else {
                    scope.launch {
                        val saved = BrowserPageExportManager.saveFullPageScreenshot(
                            context = context,
                            bitmap = stitchedBitmap,
                            pageTitle = title,
                        )
                        if (saved == null) {
                            downloadBannerNotice = DownloadBannerNotice(
                                fileName = "Full-page screenshot",
                                errorMessage = "Could not save screenshot to Pictures/Focal",
                            )
                        } else {
                            val record = DownloadRecordEntity(
                                id = "shot-${UUID.randomUUID()}",
                                url = saved.contentUri,
                                fileName = saved.displayName,
                                mimeType = "image/png",
                                originDomain = originDomain,
                                downloadManagerId = -1L,
                                createdAtEpochMs = System.currentTimeMillis(),
                                status = DownloadRecordStatus.COMPLETED,
                                bytesDownloaded = saved.byteCount,
                                totalBytes = saved.byteCount,
                                localUri = saved.contentUri,
                            )
                            if (!isPriv) {
                                withContext(Dispatchers.IO) {
                                    databaseProvider().downloadRecordDao().upsert(record)
                                }
                            }
                            downloadBannerNotice = DownloadBannerNotice(
                                fileName = saved.displayName,
                                isCompleted = true,
                                savedRecord = record,
                            )
                        }
                    }
                }
            }
        }
    }

    val openPasskeySystemSettings: () -> Unit = {
        val opened = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                activity.startActivity(Intent(Settings.ACTION_CREDENTIAL_PROVIDER))
                true
            }.getOrDefault(false) || runCatching {
                activity.startActivity(
                    Intent(Settings.ACTION_CREDENTIAL_PROVIDER).apply {
                        data = Uri.parse("package:${context.packageName}")
                    },
                )
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (!opened) {
            runCatching {
                activity.startActivity(Intent(Settings.ACTION_SYNC_SETTINGS))
            }.onFailure {
                runCatching { activity.startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }
        }
    }

    var sidebarCollapsed by remember { mutableStateOf(false) }

    // Register hardware keyboard shortcut dispatcher for physical/foldable/tablet keyboards
    val latestKeyboardHandler = rememberUpdatedState<(FocalKeyboardAction) -> Boolean> { action ->
        when (action) {
            FocalKeyboardAction.FocusSearch -> {
                sessionVm.openSearchSheet(forNewTab = false)
                true
            }
            FocalKeyboardAction.NewTab -> {
                sessionVm.openSearchSheet(forNewTab = true, privateMode = false)
                true
            }
            FocalKeyboardAction.NewPrivateTab -> {
                requestPrivateAperture(true) {
                    sessionVm.openSearchSheet(forNewTab = true, privateMode = true)
                }
                true
            }
            FocalKeyboardAction.CloseCurrentTab -> {
                val closingId = selectedTabId
                if (closingId != null) {
                    sessionVm.closeTab(closingId, immutableActiveTabs)
                    true
                } else {
                    false
                }
            }
            FocalKeyboardAction.UndoCloseTab -> {
                val closed = lastClosedTab
                if (closed != null) {
                    if (closed.isPrivate) {
                        requestPrivateAperture(true) { sessionVm.undoCloseTab() }
                    } else {
                        sessionVm.undoCloseTab()
                    }
                    true
                } else {
                    false
                }
            }
            FocalKeyboardAction.FindInPage -> {
                if (activeSession != null) {
                    sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                    isFindInPageOpen = true
                    true
                } else {
                    false
                }
            }
            FocalKeyboardAction.Reload -> {
                if (activeSession != null) {
                    sessionVm.reloadActiveTab()
                    true
                } else {
                    false
                }
            }
            FocalKeyboardAction.NextTab -> {
                sessionVm.stepToAdjacentTab(+1, immutableActiveTabs)
                true
            }
            FocalKeyboardAction.PreviousTab -> {
                sessionVm.stepToAdjacentTab(-1, immutableActiveTabs)
                true
            }
            FocalKeyboardAction.NavigateBack -> {
                if (activeSessionState?.canGoBack == true) {
                    activeSession?.goBack()
                    true
                } else {
                    false
                }
            }
            FocalKeyboardAction.NavigateForward -> {
                if (activeSessionState?.canGoForward == true) {
                    activeSession?.goForward()
                    true
                } else {
                    false
                }
            }
            is FocalKeyboardAction.SelectTabAtIndex -> {
                val tabs = if (isPrivateAperture) privateTabs else immutableActiveTabs
                val target = if (action.index < 0) {
                    tabs.lastOrNull()
                } else {
                    tabs.getOrNull(action.index)
                }
                if (target != null) {
                    sessionVm.selectTab(target.id, immutableActiveTabs)
                    true
                } else {
                    false
                }
            }
            FocalKeyboardAction.OpenBookmarks -> {
                bookmarksOpenedFromSwitcher = false
                sessionVm.setOverlaySheet(ActiveOverlaySheet.Bookmarks)
                true
            }
            FocalKeyboardAction.OpenHistory -> {
                sessionVm.setOverlaySheet(ActiveOverlaySheet.History)
                true
            }
            FocalKeyboardAction.OpenDownloads -> {
                sessionVm.setOverlaySheet(ActiveOverlaySheet.Downloads)
                true
            }
            FocalKeyboardAction.PrintOrSavePdf -> {
                if (activeSession != null) {
                    printOrSavePdfActivePage()
                    true
                } else {
                    false
                }
            }
            FocalKeyboardAction.OpenSettings -> {
                openGlobalSettings(SettingsSubPage.Root)
                true
            }
            FocalKeyboardAction.ToggleSidebar -> {
                sidebarCollapsed = !sidebarCollapsed
                true
            }
            FocalKeyboardAction.DismissOrStop -> {
                when {
                    pageUiHost.handleBack() -> true
                    pendingPairingRequest != null -> {
                        sessionVm.dismissPendingPairing()
                        true
                    }
                    pendingSitePermission != null -> {
                        resolvePendingSitePermission(false)
                        true
                    }
                    pendingExternalAppPrompt != null -> {
                        pendingExternalAppPrompt = null
                        true
                    }
                    isFindInPageOpen -> {
                        isFindInPageOpen = false
                        activeSession?.clearFindInPage()
                        true
                    }
                    overlaySheet == ActiveOverlaySheet.GlobalSettings && settingsSubPage.parent != null -> {
                        settingsSubPage = settingsSubPage.parent ?: SettingsSubPage.Root
                        true
                    }
                    overlaySheet == ActiveOverlaySheet.PageMenu && pageMenuTab != PageMenuTab.MENU -> {
                        pageMenuTab = PageMenuTab.MENU
                        true
                    }
                    overlaySheet == ActiveOverlaySheet.PinchSummary && assistantUiState.isCollapsedForCitation -> {
                        if (assistantControllerLazy.isInitialized()) assistantControllerLazy.value.restoreFromCitation()
                        true
                    }
                    overlaySheet == ActiveOverlaySheet.TabSwitcher -> {
                        sessionVm.dismissTabSwitcher(immutableActiveTabs)
                        true
                    }
                    overlaySheet != ActiveOverlaySheet.None -> {
                        if (overlaySheet == ActiveOverlaySheet.PinchSummary) {
                            cancelActiveSummarization()
                            pinchProgressState.floatValue = 0f
                        }
                        if (overlaySheet is ActiveOverlaySheet.Reader) {
                            activeSessionState?.url?.takeIf { it.isNotBlank() }?.let { url ->
                                dismissedAutoReaderUrls = dismissedAutoReaderUrls + url
                            }
                        }
                        sessionVm.setOverlaySheet(ActiveOverlaySheet.None)
                        true
                    }
                    activeSessionState?.isElementZapperActive == true -> {
                        activeSession?.setElementZapperActive(false)
                        true
                    }
                    activeSessionState?.isLoading == true -> {
                        activeSession?.stopLoading()
                        true
                    }
                    else -> false
                }
            }
        }
    }
    LaunchedEffect(overlaySheet, isFindInPageOpen) {
        val textEntryActive = isFindInPageOpen ||
            overlaySheet == ActiveOverlaySheet.Search ||
            overlaySheet == ActiveOverlaySheet.GlobalSettings ||
            overlaySheet == ActiveOverlaySheet.History ||
            overlaySheet == ActiveOverlaySheet.Bookmarks ||
            overlaySheet == ActiveOverlaySheet.PinchSummary
        onSyncKeyboardTextInputFocus(textEntryActive)
    }
    DisposableEffect(Unit) {
        onRegisterHardwareKeyboardHandler { action -> latestKeyboardHandler.value(action) }
        onDispose {
            onRegisterHardwareKeyboardHandler(null)
            onSyncKeyboardTextInputFocus(false)
        }
    }

    FocalTheme(
        darkGlass = appDarkUi,
        isPrivateAperture = isPrivateAperture,
    ) {
        CompositionLocalProvider(LocalGestureLeaseController provides gestureLeaseController) {
            val configuration = LocalConfiguration.current
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(FocalTheme.colors.canvasBackground),
            ) {
                val windowPosture = rememberFocalWindowPosture(
                    activity = activity,
                    windowWidthDp = configuration.screenWidthDp.toFloat(),
                    windowHeightDp = configuration.screenHeightDp.toFloat(),
                )
                val showSidebar = windowPosture.showAdaptiveSidebar && !isInPictureInPictureMode
                val displayedSidebarTabs = if (isPrivateAperture) privateTabs else immutableActiveTabs
                val sidebarPeerDevices = remember(syncUiState.peerDevices, isPrivateAperture) {
                    if (isPrivateAperture || !FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED) {
                        persistentListOf()
                    } else {
                        syncUiState.peerDevices.toImmutableList()
                    }
                }
                val shouldComposeViewport = postFirstFrameReady ||
                    hasLoadedWebUrl ||
                    overlaySheet != ActiveOverlaySheet.Search

                Box(modifier = Modifier.fillMaxSize()) {
                    Row(modifier = Modifier.fillMaxSize()) {
                        if (showSidebar && postFirstFrameReady) {
                            FocalAdaptiveSidebar(
                                spaces = immutableSpaces,
                                activeSpaceId = activeSpaceId,
                                tabCountBySpace = tabCountBySpace,
                                displayedTabs = displayedSidebarTabs,
                                selectedTabId = selectedTabId,
                                isPrivateAperture = isPrivateAperture,
                                privateTabCount = privateTabs.size,
                                collapsed = sidebarCollapsed,
                                expandedWidthDp = windowPosture.expandedSidebarWidthDp.dp,
                                collapsedWidthDp = windowPosture.collapsedSidebarWidthDp.dp,
                                peerDevices = sidebarPeerDevices,
                                onOpenPeerTab = { url ->
                                    sessionVm.openUrlInTab(
                                        url = url,
                                        privateMode = false,
                                        openInBackground = false,
                                        forceNewTab = true,
                                    )
                                },
                                onToggleCollapsed = { sidebarCollapsed = !sidebarCollapsed },
                                onOpenSearch = { sessionVm.openSearchSheet(forNewTab = false) },
                                onNewTab = {
                                    sessionVm.openSearchSheet(
                                        forNewTab = true,
                                        privateMode = isPrivateAperture,
                                    )
                                },
                                onSelectSpace = { spaceId ->
                                    sessionVm.selectSpaceAndSyncTab(spaceId, allActiveTabs)
                                },
                                onSelectPrivate = {
                                    requestPrivateAperture(true) {
                                        sessionVm.enterPrivateApertureAndSyncTab(allActiveTabs)
                                    }
                                },
                                onManageSpaces = { openGlobalSettings(SettingsSubPage.SpacesManager) },
                                onSelectTab = { tabId -> sessionVm.selectTab(tabId, immutableActiveTabs) },
                                onCloseTab = { tabId -> sessionVm.closeTab(tabId, immutableActiveTabs) },
                                onOpenBookmarks = {
                                    bookmarksOpenedFromSwitcher = false
                                    sessionVm.setOverlaySheet(ActiveOverlaySheet.Bookmarks)
                                },
                                onOpenHistory = { sessionVm.setOverlaySheet(ActiveOverlaySheet.History) },
                                onOpenDownloads = { sessionVm.setOverlaySheet(ActiveOverlaySheet.Downloads) },
                                onOpenSettings = { openGlobalSettings(SettingsSubPage.Root) },
                            )
                            if (windowPosture.hingeGapDp > 0f && !sidebarCollapsed) {
                                Spacer(Modifier.width(windowPosture.hingeGapDp.dp))
                            }
                        }

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .background(FocalTheme.colors.canvasBackground),
                        ) {
                            var isCapturingCleanTabPreview by remember { mutableStateOf(false) }
                            var tabSwitcherOpenJob by remember { mutableStateOf<Job?>(null) }
                            DisposableEffect(Unit) {
                                onDispose { tabSwitcherOpenJob?.cancel() }
                            }
                            val viewportUndoRecord = lastClosedTab?.takeIf {
                                !isInPictureInPictureMode &&
                                    !isCapturingCleanTabPreview &&
                                    overlaySheet == ActiveOverlaySheet.None &&
                                    it.isPrivate == isPrivateAperture
                            }
                            val deviceLangForPills = remember { Locale.getDefault().language.lowercase() }
                            val hasViewportFloatingOverlays = (dockMediaState?.media != null) ||
                                (activeSessionState?.activeMedia != null && !(mediaBridgeState != null && dockMediaState == null)) ||
                                (activeSessionState?.isReaderEligible == true) ||
                                (
                                    !activeSessionState?.pageLanguageTag.isNullOrBlank() &&
                                        activeSessionState?.pageLanguageTag?.substringBefore('-')?.lowercase()
                                            .let { tag -> !tag.isNullOrBlank() && tag != "und" && tag != deviceLangForPills }
                                    ) ||
                                (
                                    activeSessionState?.translationStatus?.phase != null &&
                                        activeSessionState.translationStatus.phase != PageTranslationPhase.ORIGINAL
                                    ) ||
                                (!currentPageExternalApp?.pillLabel.isNullOrBlank()) ||
                                (activeSessionState?.isElementZapperActive == true) ||
                                isPullRefreshing ||
                                (pullToRefreshProgressState.floatValue > 0.01f) ||
                                (viewportUndoRecord != null)

                            if (shouldComposeViewport) {
                                // Shared viewport GraphicsLayer for SmokedGlassBox live refraction across bars & modal sheets (P1-4)
                                val viewportBackdropLayer = rememberGraphicsLayer()
                                BrowserViewportScreen(
                                    activeSession = activeSession,
                                    tabCount = displayedTabCount,
                                    isPrivateAperture = isPrivateAperture,
                                    adaptiveBottomBarDarkGlass = glassState.isDarkGlass,
                                    statusStripFollowsPage = statusStripFollowsPage,
                                    isPageOpenedTab = isPageOpenedTab,
                                    isOverlaySheetOpen = overlaySheet != ActiveOverlaySheet.None,
                                    isInPictureInPictureMode = isInPictureInPictureMode,
                                    backdropGraphicsLayer = viewportBackdropLayer,
                                    continuityHandoff = if (isPrivateAperture || !FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED) {
                                        null
                                    } else {
                                        syncUiState.incomingHandoff
                                    },
                                    mediaMiniPlayerInfo = dockMediaState?.media,
                                    isMediaMiniPlayerSuppressed = mediaBridgeState != null && dockMediaState == null,
                                    isMediaFromBackgroundTab = dockMediaState != null && dockMediaState?.sessionTabId != selectedTabId,
                                    pinchProgressState = pinchProgressState,
                                    pinchCenterYState = pinchCenterYState,
                                    predictiveBackProgressState = predictiveBackProgressState,
                                    bottomBarScrollHideFraction = bottomBarScrollHideState,
                                    onOpenSearchSheet = {
                                        sessionVm.openSearchSheet(forNewTab = false)
                                    },
                                    onOpenTabSwitcher = {
                                        if (overlaySheet == ActiveOverlaySheet.None && tabSwitcherOpenJob?.isActive != true) {
                                            val targetTabId = selectedTabId
                                            sessionVm.prepareTabSwitcherOpening()
                                            if (hasLoadedWebUrl && !hasActiveLoadError && targetTabId != null && !isFindInPageOpen) {
                                                val needsOverlayHideFrame = hasViewportFloatingOverlays
                                                tabSwitcherOpenJob = scope.launch {
                                                    try {
                                                        if (needsOverlayHideFrame) {
                                                            isCapturingCleanTabPreview = true
                                                            // Wait 2 vsync frames so Compose commits the clean unobstructed surface
                                                            withFrameNanos { }
                                                            withFrameNanos { }
                                                        }
                                                        sessionVm.capturePreviewForTabSuspend(
                                                            tabId = targetTabId,
                                                            preferHardwarePixelCopy = true,
                                                            timeoutMs = 140L,
                                                        )
                                                    } finally {
                                                        isCapturingCleanTabPreview = false
                                                    }
                                                    if (latestOverlaySheet == ActiveOverlaySheet.None) {
                                                        sessionVm.showTabSwitcherSheet()
                                                    }
                                                }
                                            } else {
                                                sessionVm.showTabSwitcherSheet()
                                            }
                                        }
                                    },
                                    onCloseCurrentTab = {
                                        val closingId = selectedTabId
                                        if (closingId != null) {
                                            sessionVm.closeTab(closingId, immutableActiveTabs)
                                        }
                                    },
                                    onOpenNewTab = {
                                        sessionVm.openSearchSheet(
                                            forNewTab = true,
                                            privateMode = isPrivateAperture,
                                        )
                                    },
                                    onReopenClosedTab = if (lastClosedTab != null && !isPrivateAperture) {
                                        { sessionVm.undoCloseTab() }
                                    } else {
                                        null
                                    },
                                    onOpenNewPrivateTab = {
                                        requestPrivateAperture(true) {
                                            sessionVm.openSearchSheet(forNewTab = true, privateMode = true)
                                        }
                                    },
                                    onStepToAdjacentTab = { delta ->
                                        sessionVm.stepToAdjacentTab(delta, immutableActiveTabs)
                                    },
                                    onOpenPageMenu = {
                                        sessionVm.setOverlaySheet(ActiveOverlaySheet.PageMenu)
                                    },
                                    onOpenReaderMode = {
                                        activeSession?.extractReadableArticle { doc ->
                                            sessionVm.setOverlaySheet(ActiveOverlaySheet.Reader(doc))
                                        }
                                    },
                                    onTranslatePage = translateActivePage,
                                    onPinchSnapSummarize = {
                                        triggerSummarizeActivePage(true)
                                    },
                                    onPinchSnapCancelled = {
                                        scope.launch {
                                            Animatable(pinchProgressState.floatValue).animateTo(
                                                targetValue = 0f,
                                                animationSpec = FocalMotion.pinchSnapSpring(),
                                            ) {
                                                pinchProgressState.floatValue = value
                                            }
                                        }
                                    },
                                    onOpenContinuityHandoff = { handoff ->
                                        syncManagerProvider().dismissIncomingHandoff()
                                        sessionVm.openUrlInTab(
                                            url = handoff.url,
                                            privateMode = isPrivateAperture,
                                            openInBackground = false,
                                            forceNewTab = false,
                                        )
                                    },
                                    onToggleMediaPlayPause = { play ->
                                        FocalMediaBridge.dispatchTogglePlayPause(
                                            play = play,
                                            targetTabId = dockMediaState?.sessionTabId,
                                        )
                                    },
                                    onCycleMediaPlaybackRate = { rate ->
                                        FocalMediaBridge.dispatchPlaybackRate(
                                            rate = rate,
                                            targetTabId = dockMediaState?.sessionTabId,
                                        )
                                    },
                                    onEnterPictureInPicture = {
                                        FocalMediaBridge.dispatchRequestPip(targetTabId = dockMediaState?.sessionTabId)
                                        onEnterSystemPip()
                                    },
                                    onFocusMediaTab = dockMediaState
                                        ?.takeIf { it.sessionTabId != selectedTabId }
                                        ?.let { mediaTarget ->
                                            {
                                                if (mediaTarget.isPrivate) {
                                                    requestPrivateAperture(true) {
                                                        sessionVm.selectTab(mediaTarget.sessionTabId, allActiveTabs)
                                                    }
                                                } else {
                                                    sessionVm.selectTab(mediaTarget.sessionTabId, allActiveTabs)
                                                }
                                            }
                                        },
                                    onDismissMediaMiniPlayer = {
                                        FocalMediaBridge.dismissMiniPlayer(dockMediaState?.sessionTabId)
                                    },
                                    fullHideBottomBarOnScroll = browserSettings.fullHideBottomBarOnScroll,
                                    isBottomBarHidden = bottomBarHiddenTarget,
                                    adaptiveSurfaceColor = glassState.sampledSurfaceArgb?.let(::Color),
                                    isFindInPageOpen = isFindInPageOpen,
                                    onFindQueryChange = { query ->
                                        activeSession?.findInPage(query)
                                    },
                                    onFindNext = { forward ->
                                        activeSession?.findNext(forward)
                                    },
                                    onCloseFindInPage = {
                                        isFindInPageOpen = false
                                        activeSession?.clearFindInPage()
                                    },
                                    onExitElementZapper = {
                                        activeSession?.setElementZapperActive(false)
                                    },
                                    onBottomChromeInsetChanged = { insetPx ->
                                        activeSession?.setBottomChromeInsetPx(insetPx)
                                    },
                                    historyBackPreview = historyBackPreview,
                                    predictiveBackSwipeEdgeState = predictiveBackSwipeEdgeState,
                                    pullToRefreshProgressState = pullToRefreshProgressState,
                                    isPullRefreshing = isPullRefreshing,
                                    openInAppLabel = currentPageExternalApp?.pillLabel,
                                    onOpenInApp = {
                                        currentPageExternalApp?.let(openResolvedAppFromUserAction)
                                    },
                                    errorRecovery = activeErrorRecovery,
                                    onRetryFailedLoad = { sessionVm.reloadActiveTab() },
                                    onCancelAutoReload = { sessionVm.cancelActiveAutoReload() },
                                    onErrorGoBack = { activeSession?.goBack() },
                                    hideViewportFloatingOverlays = isCapturingCleanTabPreview,
                                    transitionPreviewBitmap = remember(
                                        selectedTabId,
                                        overlaySheet == ActiveOverlaySheet.None,
                                        effectiveOverrides.siteThemeMode,
                                    ) {
                                        if (effectiveOverrides.siteThemeMode == SiteThemeMode.AUTO) {
                                            sessionVm.getCachedPreviewBitmap(selectedTabId)
                                        } else {
                                            null
                                        }
                                    },
                                )
                            }

                            // Viewport-level Undo Close Tab pill (surfaces after Ctrl+W or bottom-bar close)
                            androidx.compose.animation.AnimatedVisibility(
                                visible = viewportUndoRecord != null,
                                enter = fadeIn(tween(150)),
                                exit = fadeOut(tween(150)),
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .navigationBarsPadding()
                                    .padding(horizontal = 20.dp, vertical = 78.dp),
                            ) {
                                if (viewportUndoRecord != null) {
                                    val colors = FocalTheme.colors
                                    val typography = FocalTheme.typography
                                    val barGlass = rememberUpdatedState(colors.effectiveBarGlass)
                                    val title = viewportUndoRecord.meta.title
                                        .ifBlank { viewportUndoRecord.meta.domain.ifBlank { "Tab" } }
                                    SmokedGlassBox(
                                        shape = CircleShape,
                                        glassTintState = barGlass,
                                        borderSpecular = colors.borderSpecular,
                                        modifier = Modifier
                                            .testTag("viewport_undo_close_tab_pill")
                                            .shadow(
                                                elevation = 16.dp,
                                                shape = CircleShape,
                                                ambientColor = Color.Black.copy(alpha = 0.4f),
                                                spotColor = Color.Black.copy(alpha = 0.5f),
                                            ),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Icon(
                                                imageVector = FocalGlyphs.Undo,
                                                contentDescription = null,
                                                tint = colors.inkSecondary,
                                                modifier = Modifier.size(14.dp),
                                            )
                                            Text(
                                                text = "Closed · $title",
                                                style = typography.controlPillLabel,
                                                color = colors.inkPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            Box(
                                                modifier = Modifier
                                                    .clip(CircleShape)
                                                    .background(colors.surfacePillActive)
                                                    .clickable { sessionVm.undoCloseTab() }
                                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                                            ) {
                                                Text(
                                                    text = "Undo",
                                                    style = typography.captionMetadata.copy(fontWeight = FontWeight.SemiBold),
                                                    color = colors.inkOnPillActive,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Active Floating Sheet Layer (extracted to FocalOverlaySheetRouter)
                    if (!isInPictureInPictureMode) {
                        FocalOverlaySheetRouter(
                            activity = activity,
                            sessionVm = sessionVm,
                            adblockControllerProvider = adblockControllerProvider,
                            databaseProvider = databaseProvider,
                            overlaySheet = overlaySheet,
                            isPrivateAperture = isPrivateAperture,
                            activeSessionIsPrivate = activeSessionIsPrivate,
                            activeSpaceId = activeSpaceId,
                            selectedTabId = selectedTabId,
                            activeSession = activeSession,
                            activeSessionState = activeSessionState,
                            pendingNewTabInSearch = pendingNewTabInSearch,
                            immutableSpaces = immutableSpaces,
                            immutableAllBookmarks = immutableAllBookmarks,
                            immutableAllActiveTabs = immutableAllActiveTabs,
                            immutableActiveTabs = immutableActiveTabs,
                            allActiveTabs = allActiveTabs,
                            privateTabs = privateTabs,
                            tabCountBySpace = tabCountBySpace,
                            searchPins = searchPins,
                            syncUiState = syncUiState,
                            syncStatusMessage = syncStatusMessage,
                            browserSettings = browserSettings,
                            appChromeTheme = appChromeTheme,
                            totalBlockedTrackers = totalBlockedTrackers,
                            updateBannerState = updateBannerState,
                            dismissedUpdatePillTag = dismissedUpdatePillTag,
                            downloadBannerNotice = downloadBannerNotice,
                            onRenameDownload = { renamingDownload = it },
                            onChooseDownloadFolder = {
                                pickDownloadFolder { picked ->
                                    updateBrowserSettings(latestBrowserSettings.copy(downloadFolderUri = picked))
                                }
                            },
                            aiSettingsUiState = aiSettingsUiState,
                            assistantUiState = assistantUiState,
                            assistantControllerProvider = { assistantControllerLazy.value },
                            adblockFiltersUiState = adblockFiltersUiState,
                            passkeyStatusUiInfo = passkeyStatusUiInfo,
                            settingsSubPage = settingsSubPage,
                            pageMenuTab = pageMenuTab,
                            currentOrigin = currentOrigin,
                            effectiveOverrides = effectiveOverrides,
                            effectiveReaderPrefs = effectiveReaderPrefs,
                            currentPageExternalApp = currentPageExternalApp,
                            lastClosedTab = lastClosedTab,
                            bookmarksOpenedFromSwitcher = bookmarksOpenedFromSwitcher,
                            pendingSitePermission = pendingSitePermission,
                            pendingExternalAppPrompt = pendingExternalAppPrompt,
                            pendingPairingRequest = pendingPairingRequest,
                            predictiveBackProgressState = predictiveBackProgressState,
                            predictiveBackSwipeEdgeState = predictiveBackSwipeEdgeState,
                            pinchProgressState = pinchProgressState,
                            onSettingsSubPageChange = { settingsSubPage = it },
                            onPageMenuTabChange = { pageMenuTab = it },
                            onBookmarksOpenedFromSwitcherChange = { bookmarksOpenedFromSwitcher = it },
                            onOpenGlobalSettings = openGlobalSettings,
                            onUpdateBrowserSettings = updateBrowserSettings,
                            onUpdateAppTheme = { nextTheme ->
                                appChromeTheme = nextTheme
                                appearanceStore.writeTheme(nextTheme)
                            },
                            onRequestPrivateAperture = requestPrivateAperture,
                            onMutateSiteOverrides = { transform ->
                                mutateSiteOverrides(currentOrigin, activeSessionIsPrivate, transform)
                            },
                            onUpdateReaderPreferences = { updatedPrefs ->
                                if (activeSessionIsPrivate) {
                                    privateReaderPrefsOverride = updatedPrefs
                                } else {
                                    globalReaderDefaults = updatedPrefs
                                    readerDefaultsStoreLazy.value.write(updatedPrefs)
                                }
                            },
                            onDismissAutoReaderForUrl = { url ->
                                dismissedAutoReaderUrls = dismissedAutoReaderUrls + url
                            },
                            onClearAutoReaderDismissalForUrl = { url ->
                                dismissedAutoReaderUrls = dismissedAutoReaderUrls - url
                            },
                            onOpenFindInPage = { isFindInPageOpen = true },
                            onTranslateActivePage = translateActivePage,
                            onSummarizeActivePage = triggerSummarizeActivePage,
                            onCancelActiveSummarization = cancelActiveSummarization,
                            onPrintOrSavePdf = printOrSavePdfActivePage,
                            onCaptureFullPageScreenshot = captureFullPageScreenshotActivePage,
                            onSendActiveTabToPairedDevices = {
                                val rawUrl = activeSessionState?.url.orEmpty()
                                val cleaned = if (rawUrl.isNotBlank() && rawUrl != "about:blank") {
                                    adblockControllerProvider().cleanTrackingUrl(rawUrl)
                                } else {
                                    null
                                }
                                val sent = sessionVm.sendActiveTabToPairedDevices(
                                    cleanedUrlOverride = cleaned?.cleanUrl,
                                    strippedParams = cleaned?.strippedParams,
                                )
                                downloadBannerNotice = if (sent) {
                                    DownloadBannerNotice(
                                        fileName = "Tab Sync",
                                        isCompleted = true,
                                        customMessage = "Sent tab to paired devices",
                                    )
                                } else {
                                    DownloadBannerNotice(
                                        fileName = "Tab Sync",
                                        errorMessage = "Could not send tab",
                                        customMessage = "Couldn't send tab — check sync connection",
                                    )
                                }
                            },
                            onSetSyncDeviceName = { name ->
                                val saved = sessionVm.setSyncDeviceName(name)
                                syncStatusMessage = "Device name saved as \"$saved\""
                            },
                            onSetSyncRelayUrl = { rawUrl ->
                                val result = sessionVm.setSyncRelayBaseUrl(rawUrl)
                                syncStatusMessage = result.fold(
                                    onSuccess = { url -> "Relay set to $url" },
                                    onFailure = { err -> err.message ?: "Relay URL must use wss:// or https://" },
                                )
                            },
                            onSaveImageToDownloads = saveImageToDownloads,
                            onCancelDownload = cancelDownloadRecord,
                            onRetryDownload = retryDownloadRecord,
                            onToggleFilterList = { listId, enabled ->
                                filterListStatusMessage = null
                                scope.launch {
                                    adblockFilterListManagerProvider().setListEnabled(listId, enabled)
                                }
                            },
                            onAddCustomFilterList = { name, url ->
                                scope.launch {
                                    val added = adblockFilterListManagerProvider().addCustomList(name, url)
                                    filterListStatusMessage = added.fold(
                                        onSuccess = { "Added ${it.name} — tap Update Lists to download" },
                                        onFailure = { it.message ?: "Could not add filter list" },
                                    )
                                }
                            },
                            onRemoveCustomFilterList = { listId ->
                                filterListStatusMessage = null
                                scope.launch {
                                    adblockFilterListManagerProvider().removeCustomList(listId)
                                }
                            },
                            onRefreshFilterLists = {
                                filterListStatusMessage = null
                                scope.launch {
                                    val summary = adblockFilterListManagerProvider().refreshEnabledLists()
                                    filterListStatusMessage = when {
                                        summary.failedCount > 0 && summary.updatedCount == 0 ->
                                            summary.firstError ?: "Failed to update filter lists"
                                        summary.totalRulesCompiled > 0 && !summary.engineReloaded ->
                                            "All lists up to date (${String.format(Locale.getDefault(), "%,d", summary.totalRulesCompiled)} rules)"
                                        summary.totalRulesCompiled > 0 ->
                                            "Compiled ${String.format(Locale.getDefault(), "%,d", summary.totalRulesCompiled)} rules"
                                        else -> "Core rules active"
                                    }
                                }
                            },
                            onOpenPasskeySystemSettings = openPasskeySystemSettings,
                            onOpenResolvedAppFromUserAction = openResolvedAppFromUserAction,
                            onOpenRouterOAuthTabStarted = { tabId -> openRouterOAuthTabId = tabId },
                            onRunManualUpdateCheck = runManualUpdateCheck,
                            onStartInAppUpdate = startInAppUpdate,
                            onCancelInAppUpdate = cancelInAppUpdate,
                            onRequestInstallPermission = requestInstallPermission,
                            onDismissUpdatePill = { tag ->
                                dismissedUpdatePillTag = tag
                                updateCheckStoreLazy.value.dismissTag(tag)
                                sessionVm.dismissUpdateBannerToAvailable()
                            },
                            onDismissDownloadBanner = { downloadBannerNotice = null },
                            onResolvePendingSitePermission = resolvePendingSitePermission,
                            onConfirmExternalAppPrompt = { rememberAlways ->
                                val prompt = pendingExternalAppPrompt
                                pendingExternalAppPrompt = null
                                if (prompt != null) {
                                    if (rememberAlways && !isPrivateAperture && activeSession?.isPrivate != true) {
                                        bypassedExternalHosts.clear()
                                        latestUpdateBrowserSettings(
                                            latestBrowserSettings.copy(
                                                externalAppLinksMode = ExternalAppLinksMode.ALWAYS,
                                            ),
                                        )
                                    }
                                    val launched = ExternalAppLinkResolver.launch(context, prompt.resolution)
                                    if (!launched) {
                                        prompt.onStayInBrowser()
                                    }
                                }
                            },
                            onStayInBrowserExternalAppPrompt = {
                                val prompt = pendingExternalAppPrompt
                                pendingExternalAppPrompt = null
                                prompt?.onStayInBrowser()
                            },
                            onDismissExternalAppPrompt = {
                                pendingExternalAppPrompt = null
                            },
                            instantTypedSearchQuery = instantTypedSearchQuery,
                            allowSearchAutoFocus = allowSearchAutoFocus,
                        )
                    }

                    val autoPipSize = pageUiHost.fullscreenVideoSize?.takeIf {
                        browserSettings.autoPictureInPicture &&
                            !isPrivateAperture &&
                            activeSession?.isPrivate != true &&
                            // Players inside another site's frame do not report their state.
                            activeSessionState?.activeMedia?.isPlaying != false
                    }
                    LaunchedEffect(autoPipSize) {
                        onSetAutoPip(autoPipSize?.first ?: 0, autoPipSize?.second ?: 0)
                    }
                    PageFullscreenLayer(
                        activity = activity,
                        state = pageUiHost,
                        isInPictureInPictureMode = isInPictureInPictureMode,
                    )
                    if (!isInPictureInPictureMode) {
                        downloadPrompts.current?.let { prompt ->
                            val remembered = remember(prompt) {
                                DownloadFolders.remembered(context).map { it.second }
                            }
                            DownloadSaveSheet(
                                prompt = prompt,
                                waitingCount = downloadPrompts.waitingCount,
                                rememberedFolders = remembered,
                                onPickFolder = { onPicked ->
                                    pickDownloadFolder { onPicked(DownloadFolders.resolve(context, it)) }
                                },
                                onAnswer = downloadPrompts::answer,
                                onCancelAll = downloadPrompts::cancelAll,
                            )
                        }
                        renamingDownload?.let { record ->
                            DownloadRenameSheet(
                                fileName = record.fileName,
                                onRename = { newName ->
                                    renamingDownload = null
                                    scope.launch(Dispatchers.IO) {
                                        val renamed = BrowserDownloadManager.renameDownloadedFile(context, record, newName)
                                        if (renamed != null) {
                                            databaseProvider().downloadRecordDao().upsert(renamed)
                                        } else {
                                            withContext(Dispatchers.Main.immediate) {
                                                downloadBannerNotice = DownloadBannerNotice(
                                                    fileName = record.fileName,
                                                    isCompleted = true,
                                                    customMessage = "Android can't rename this file",
                                                )
                                            }
                                        }
                                    }
                                },
                                onCancel = { renamingDownload = null },
                            )
                        }
                        pageUiHost.prompt?.let { request ->
                            PagePromptSheet(request = request, onAnswer = pageUiHost::answerPrompt)
                        }
                    }
                }
            }
        }
    }
}

private data class GlassSampleContext(
    val tabId: String,
    val normalizedOrigin: String,
    val isPrivate: Boolean,
    val siteThemeMode: SiteThemeMode,
)

private const val GLASS_CONFIRM_DELAY_MS = 900L
