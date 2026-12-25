package app.focal

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import app.focal.database.FocalDatabase
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.design.FaviconCache
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalSettingsStore
import app.focal.design.SpaceAmbientPalette
import app.focal.design.TabThumbnailDiskCache
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.OriginKeyNormalizer
import app.focal.engine.api.PageLoadErrorKind
import app.focal.engine.api.ReadableDocument
import app.focal.feature.media.FocalMediaBridge
import app.focal.feature.reader.UpdateBannerState
import app.focal.sync.PairingConfirmationPreview
import app.focal.sync.SyncRelaySessionManager
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

private val closedTabRecordSeq = AtomicLong(0L)
private fun nextClosedTabRecordId(): Long = closedTabRecordSeq.incrementAndGet()

@Immutable
sealed interface ActiveOverlaySheet {
    data object None : ActiveOverlaySheet
    data object Search : ActiveOverlaySheet
    data object Bookmarks : ActiveOverlaySheet
    data object TabSwitcher : ActiveOverlaySheet
    data object SnoozeTab : ActiveOverlaySheet
    data object PageMenu : ActiveOverlaySheet
    data object History : ActiveOverlaySheet
    data object Downloads : ActiveOverlaySheet
    data object GlobalSettings : ActiveOverlaySheet
    data class Reader(val document: ReadableDocument) : ActiveOverlaySheet
    data object PinchSummary : ActiveOverlaySheet
    data class LinkPeek(val rawUrl: String, val imageUrl: String? = null) : ActiveOverlaySheet
}

@Immutable
data class ClosedTabRecord(
    val meta: TabMetadataEntity,
    val isPrivate: Boolean,
    val savedNavigationState: Bundle? = null,
    val savedPreviewBitmap: Bitmap? = null,
    val recordId: Long = nextClosedTabRecordId(),
)

@Immutable
data class PendingPairingRequest(
    val rawUri: String,
    val preview: PairingConfirmationPreview? = null,
    val errorMessage: String? = null,
)

private data class TabPersistenceProjection(
    val url: String,
    val domain: String,
    val title: String,
    val hasUnsentFormDraft: Boolean,
    val blockedTrackersCount: Int,
)

/**
 * Configuration-surviving ViewModel managing Focal's live [EngineSession] pool,
 * isolated in-memory Private Aperture (`◎`) tabs, serialized debounced Room tab persistence,
 * disk-cached WebView preview thumbnails for the YAB-style tab deck, Undo Close Tab with
 * back/forward history preservation, Custom Spaces CRUD, instant LinkPeek tab promotion,
 * local browsing history, Global Privacy Control / De-AMP / Passkeys propagation, automatic
 * disposal of 24h auto-archived tabs, intelligent foreground-only network auto-reload & renderer
 * crash recovery, multi-tab media routing, in-app update lifecycle, and explicit SAS-verified
 * E2EE pairing & Spaces/Presence continuity.
 */
@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class BrowserSessionViewModel private constructor(
    private val browserEngineProvider: () -> BrowserEngine,
    private val databaseProvider: () -> FocalDatabase,
    private val syncManagerProvider: () -> SyncRelaySessionManager,
    private val thumbnailDiskCacheProvider: () -> TabThumbnailDiskCache?,
    private val monotonicClockMs: () -> Long,
    private val connectivityObserverProvider: () -> ConnectivityObserver?,
    initialSettings: FocalBrowserSettings,
    private val deferBackgroundObservers: Boolean,
    private val hasPersistedSyncPairing: () -> Boolean,
    private val maxLiveWebViewSessionsProvider: () -> Int = { DEFAULT_MAX_LIVE_WEBVIEW_SESSIONS },
    private val onHasPrivateTabsChanged: (Boolean) -> Unit = {},
    private val hasOtherForegroundHost: () -> Boolean = { false },
    private val originOverrideRepositoryProvider: () -> OriginOverrideRepository? = { null },
    private val initialOverrideHydrationTimeoutMs: Long = OriginOverrideRepository.DEFAULT_HYDRATION_TIMEOUT_MS,
    private val onPinnedSitesChanged: () -> Unit = {},
    private val onSnoozeScheduleChanged: suspend () -> Unit = {},
) : ViewModel() {

    constructor(
        browserEngine: BrowserEngine,
        database: FocalDatabase,
        syncManager: SyncRelaySessionManager,
        thumbnailDiskCache: TabThumbnailDiskCache? = null,
        monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
        connectivityObserver: ConnectivityObserver? = null,
        initialSettings: FocalBrowserSettings = FocalBrowserSettings(),
        maxLiveWebViewSessions: Int = DEFAULT_MAX_LIVE_WEBVIEW_SESSIONS,
        onHasPrivateTabsChanged: (Boolean) -> Unit = {},
        hasOtherForegroundHost: () -> Boolean = { false },
        originOverrideRepository: OriginOverrideRepository? = null,
        initialOverrideHydrationTimeoutMs: Long = OriginOverrideRepository.DEFAULT_HYDRATION_TIMEOUT_MS,
        onPinnedSitesChanged: () -> Unit = {},
        onSnoozeScheduleChanged: suspend () -> Unit = {},
    ) : this(
        browserEngineProvider = { browserEngine },
        databaseProvider = { database },
        syncManagerProvider = { syncManager },
        thumbnailDiskCacheProvider = { thumbnailDiskCache },
        monotonicClockMs = monotonicClockMs,
        connectivityObserverProvider = { connectivityObserver },
        initialSettings = initialSettings,
        deferBackgroundObservers = false,
        hasPersistedSyncPairing = { true },
        maxLiveWebViewSessionsProvider = { maxLiveWebViewSessions },
        onHasPrivateTabsChanged = onHasPrivateTabsChanged,
        hasOtherForegroundHost = hasOtherForegroundHost,
        originOverrideRepositoryProvider = { originOverrideRepository },
        initialOverrideHydrationTimeoutMs = initialOverrideHydrationTimeoutMs,
        onPinnedSitesChanged = onPinnedSitesChanged,
        onSnoozeScheduleChanged = onSnoozeScheduleChanged,
    )

    private val browserEngine: BrowserEngine
        get() = browserEngineProvider()

    private val database: FocalDatabase
        get() = databaseProvider()

    private val thumbnailDiskCache: TabThumbnailDiskCache? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        thumbnailDiskCacheProvider()
    }

    private val connectivityObserverLazy = lazy(LazyThreadSafetyMode.PUBLICATION) {
        connectivityObserverProvider()
    }
    private val connectivityObserver: ConnectivityObserver?
        get() = connectivityObserverLazy.value

    private val maxLiveWebViewSessionsLazy = lazy(LazyThreadSafetyMode.PUBLICATION) {
        maxLiveWebViewSessionsProvider().coerceAtLeast(MIN_LIVE_WEBVIEW_SESSIONS)
    }
    internal val maxLiveWebViewSessions: Int
        get() = maxLiveWebViewSessionsLazy.value

    val initialBrowserSettings: FocalBrowserSettings = initialSettings

    private val sessionLock = Any()
    // Access-ordered LRU map so excess background WebViews can hibernate cleanly (eldest first)
    private val sessionMap = LinkedHashMap<String, EngineSession>(16, 0.75f, true)
    private val hibernatedLock = Any()
    private val hibernatedStates = LinkedHashMap<String, Bundle>(16, 0.75f, true)
    private val sessionJobs = ConcurrentHashMap<String, Job>()
    private val tabSpaceIds = ConcurrentHashMap<String, String>()
    private val persistedNonPrivateTabIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val closedTabIdSet: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val lastPreviewCapturedAtMs = ConcurrentHashMap<String, Long>()
    private val thumbnailsHydrated = AtomicBoolean(false)

    // Strictly serialize all tab_metadata & space writes across suspend boundaries (deleteTab vs upsertTab)
    private val tabDbDispatcher by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Dispatchers.IO.limitedParallelism(1)
    }
    private val tabDbMutex = Mutex()

    // Network auto-reload & renderer crash recovery state
    private val autoReloadPolicy = NetworkAutoReloadPolicy()
    private val autoReloadJobs = ConcurrentHashMap<String, Job>()
    private val pendingHydratedLoadJobs = ConcurrentHashMap<String, Job>()
    private val lastRendererCrashAtMs = ConcurrentHashMap<String, Long>()
    private val fallbackNetworkSnapshot = MutableStateFlow(NetworkSnapshot())
    val networkSnapshot: StateFlow<NetworkSnapshot>
        get() = if (connectivityObserverLazy.isInitialized()) {
            connectivityObserver?.snapshot ?: fallbackNetworkSnapshot
        } else if (!deferBackgroundObservers) {
            connectivityObserver?.snapshot ?: fallbackNetworkSnapshot
        } else {
            fallbackNetworkSnapshot
        }

    private val _activeAutoReloadUiState = MutableStateFlow<AutoReloadUiState?>(null)
    val activeAutoReloadUiState: StateFlow<AutoReloadUiState?> = _activeAutoReloadUiState.asStateFlow()

    @Volatile
    private var appInForeground: Boolean = true

    private val previewLock = Any()
    private val previewMap = LinkedHashMap<String, Bitmap>(8, 0.75f, true)
    private var previewEvictionJob: Job? = null

    private val privateTabLock = Any()
    private val privateTabMap = LinkedHashMap<String, TabMetadataEntity>()

    private val _liveSessions = MutableStateFlow<Map<String, EngineSession>>(emptyMap())
    val liveSessions: StateFlow<Map<String, EngineSession>> = _liveSessions.asStateFlow()

    private val _tabPreviews = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val tabPreviews: StateFlow<Map<String, Bitmap>> = _tabPreviews.asStateFlow()

    private val _privateTabs = MutableStateFlow<ImmutableList<TabMetadataEntity>>(persistentListOf())
    val privateTabs: StateFlow<ImmutableList<TabMetadataEntity>> = _privateTabs.asStateFlow()

    private val _closedTabIds = MutableStateFlow<PersistentSet<String>>(persistentSetOf())
    val closedTabIds: StateFlow<ImmutableSet<String>> = _closedTabIds.asStateFlow()

    private val _selectedTabId = MutableStateFlow<String?>(null)
    val selectedTabId: StateFlow<String?> = _selectedTabId.asStateFlow()

    private val _isPrivateAperture = MutableStateFlow(false)
    val isPrivateAperture: StateFlow<Boolean> = _isPrivateAperture.asStateFlow()

    private val _activeSpaceId = MutableStateFlow("personal")
    val activeSpaceId: StateFlow<String> = _activeSpaceId.asStateFlow()

    // Open Search-First Sheet immediately on cold launch so thumb-typing begins in 0ms
    private val _overlaySheet = MutableStateFlow<ActiveOverlaySheet>(ActiveOverlaySheet.Search)
    val overlaySheet: StateFlow<ActiveOverlaySheet> = _overlaySheet.asStateFlow()

    private val _pendingNewTabInSearch = MutableStateFlow(false)
    val pendingNewTabInSearch: StateFlow<Boolean> = _pendingNewTabInSearch.asStateFlow()

    private val syncCoordinator = BrowserSyncCoordinator(
        scope = viewModelScope,
        databaseProvider = databaseProvider,
        syncManagerProvider = syncManagerProvider,
        selectedTabIdFlow = _selectedTabId,
        onPairingConfirmed = {
            if (_overlaySheet.value != ActiveOverlaySheet.GlobalSettings) {
                updateOverlaySheet(ActiveOverlaySheet.Bookmarks)
            }
        },
        hasPersistedPairing = hasPersistedSyncPairing,
        onPinnedSitesChanged = onPinnedSitesChanged,
    )
    val pendingPairingRequest: StateFlow<PendingPairingRequest?>
        get() = syncCoordinator.pendingPairingRequest

    private val _lastClosedTab = MutableStateFlow<ClosedTabRecord?>(null)
    val lastClosedTab: StateFlow<ClosedTabRecord?> = _lastClosedTab.asStateFlow()
    private var lastClosedTabDismissJob: Job? = null

    @Volatile
    private var lastClosedTabExpiresAtMs: Long = 0L

    /** Tab opened by a page (`window.open`, `target="_blank"`) to the tab that opened it. */
    private val _popupOpeners = MutableStateFlow<Map<String, String>>(emptyMap())
    val popupOpeners: StateFlow<Map<String, String>> = _popupOpeners.asStateFlow()

    private var lastExternalOpenTabId: String? = null
    private var lastExternalOpenUrl: String? = null
    private var lastExternalOpenAtMs: Long = 0L

    private val updaterCoordinator = BrowserUpdaterCoordinator(
        scope = viewModelScope,
        isPrivateApertureProvider = { _isPrivateAperture.value },
    )
    val updateBannerState: StateFlow<UpdateBannerState>
        get() = updaterCoordinator.updateBannerState

    @Volatile
    private var globalPrivacyControlEnabled: Boolean = initialSettings.globalPrivacyControlEnabled

    @Volatile
    private var deAmpEnabled: Boolean = initialSettings.deAmpEnabled

    @Volatile
    private var passkeysEnabled: Boolean = initialSettings.passkeysEnabled

    @Volatile
    private var blockCookieBannersEnabled: Boolean = initialSettings.blockCookieBanners

    @Volatile
    private var httpsFirstEnabled: Boolean = initialSettings.httpsFirstEnabled

    @Volatile
    private var zoomOnEveryPage: Boolean = initialSettings.zoomOnEveryPage

    init {
        bindMultiTabMediaHandlers()
        if (deferBackgroundObservers) {
            viewModelScope.launch {
                delay(350L)
                connectivityObserver?.startObserving()
                observeNetworkConnectivity()
                observeArchivedTabsForLiveDisposal()
            }
            syncCoordinator.startObservingIfPairedDeferred(delayMs = 1_200L)
        } else {
            connectivityObserver?.startObserving()
            observeNetworkConnectivity()
            observeArchivedTabsForLiveDisposal()
            syncCoordinator.startObserving()
        }
    }

    private fun bindMultiTabMediaHandlers() {
        FocalMediaBridge.onTogglePlayPauseForTab = { tabId, play ->
            val session = getSession(tabId)
            if (session != null) {
                if (play) {
                    // Wake Chromium timers & WebView renderer BEFORE invoking m.play() on paused background media (P1-6)
                    browserEngine.setGlobalTimersPaused(paused = false)
                    session.setForegroundActive(true)
                }
                session.setMediaPlaying(play)
            }
        }
        FocalMediaBridge.onPlaybackRateForTab = { tabId, rate ->
            getSession(tabId)?.setPlaybackRate(rate)
        }
        FocalMediaBridge.onRequestPipForTab = { tabId ->
            getSession(tabId)?.requestElementFullscreenOrPip()
        }
    }

    private fun observeNetworkConnectivity() {
        val observer = connectivityObserver ?: return
        viewModelScope.launch {
            observer.snapshot
                .drop(1)
                .distinctUntilChanged()
                .collect { network ->
                    if (!network.isValidatedOnline) {
                        cancelAllAutoReloadJobs()
                    }
                    val activeId = _selectedTabId.value
                    val (decision, uiState) = autoReloadPolicy.onConnectivityChanged(
                        activeTabId = activeId,
                        network = network,
                        appInForeground = appInForeground,
                    )
                    _activeAutoReloadUiState.value = uiState
                    if (activeId != null && decision is AutoReloadDecision.ScheduleRetry) {
                        scheduleAutoReload(activeId, decision)
                    }
                }
        }
    }

    private fun scheduleAutoReload(tabId: String, decision: AutoReloadDecision.ScheduleRetry) {
        autoReloadJobs.remove(tabId)?.cancel()
        autoReloadJobs[tabId] = viewModelScope.launch {
            if (decision.delayMs > 0L) {
                delay(decision.delayMs)
            }
            if (!appInForeground || _selectedTabId.value != tabId) return@launch
            val network = networkSnapshot.value
            val (shouldRun, uiState) = autoReloadPolicy.markRetryExecuting(
                tabId = tabId,
                expectedGeneration = decision.expectedGeneration,
                network = network,
            )
            if (_selectedTabId.value == tabId) {
                _activeAutoReloadUiState.value = uiState
            }
            if (!shouldRun) return@launch
            val session = getSession(tabId) ?: return@launch
            val started = session.retryFailedLoad(expectedGeneration = decision.expectedGeneration)
            if (!started && _selectedTabId.value == tabId) {
                _activeAutoReloadUiState.value = autoReloadPolicy.getUiState(tabId, networkSnapshot.value)
            }
        }
    }

    private fun cancelAllAutoReloadJobs() {
        val jobs = autoReloadJobs.values.toList()
        autoReloadJobs.clear()
        for (job in jobs) {
            job.cancel()
        }
    }

    private fun refreshActiveAutoReloadUiState() {
        _activeAutoReloadUiState.value = autoReloadPolicy.getUiState(
            tabId = _selectedTabId.value,
            network = networkSnapshot.value,
        )
    }

    /**
     * Reloads the active tab cleanly: if it is currently showing a network/SSL/crash error state,
     * resets the auto-reload episode budget and executes a direct non-history-polluting retry.
     */
    /** Deletes cookies and storage for the current site only, then loads the page again. */
    fun clearActiveSiteData() {
        val activeId = _selectedTabId.value ?: return
        val session = getSession(activeId) ?: return
        val domain = session.state.value.domain
        if (domain.isBlank()) return
        browserEngine.clearSiteData(domain, session.isPrivate) {
            if (getSession(activeId) === session) session.reload()
        }
    }

    fun reloadActiveTab() {
        val activeId = _selectedTabId.value ?: return
        val session = getSession(activeId) ?: return
        autoReloadJobs.remove(activeId)?.cancel()
        if (session.state.value.loadError != null || autoReloadPolicy.hasPendingError(activeId)) {
            autoReloadPolicy.onManualRetryStarted(activeId)
            _activeAutoReloadUiState.value = null
            if (!session.retryFailedLoad(expectedGeneration = null)) {
                session.reload()
            }
        } else {
            session.reload()
        }
    }

    /**
     * Stops automatic retry timers for the active tab's current failure episode while keeping
     * manual Retry available.
     */
    fun cancelActiveAutoReload() {
        val activeId = _selectedTabId.value ?: return
        autoReloadJobs.remove(activeId)?.cancel()
        _activeAutoReloadUiState.value = autoReloadPolicy.onUserCancelledAutoRetry(activeId)
    }

    private fun markTabClosed(tabId: String) {
        closedTabIdSet.add(tabId)
        _closedTabIds.update { current ->
            if (tabId in current) current else current.add(tabId)
        }
    }

    private fun hydrateDiskCachedThumbnailsIfNeeded() {
        val cache = thumbnailDiskCache ?: return
        if (!thumbnailsHydrated.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            val activeTabs = runCatching {
                database.tabMetadataDao().getAllActiveTabsOnce()
            }.getOrDefault(emptyList())
            val activeIds = activeTabs.map { it.id }
            val loaded = cache.loadRecentForTabs(activeIds, maxCount = MAX_CACHED_TAB_PREVIEWS)
            cache.pruneExcept(activeIds.toSet())
            if (loaded.isNotEmpty()) {
                synchronized(previewLock) {
                    for ((tabId, bmp) in loaded) {
                        if (!previewMap.containsKey(tabId)) {
                            previewMap[tabId] = bmp
                        }
                    }
                    while (previewMap.size > MAX_CACHED_TAB_PREVIEWS) {
                        val eldestKey = previewMap.entries.firstOrNull()?.key ?: break
                        previewMap.remove(eldestKey)
                    }
                    _tabPreviews.value = LinkedHashMap(previewMap)
                }
            }
        }
    }

    /**
     * Observes ONLY explicitly archived tab IDs (`WHERE isArchived = 1`) and disposes any matching
     * non-private live or hibernated session (`P0-3`), never killing freshly opened or undone tabs.
     */
    private fun observeArchivedTabsForLiveDisposal() {
        viewModelScope.launch {
            database.tabMetadataDao().observeArchivedTabIds()
                .catch { err ->
                    if (err !is IllegalStateException ||
                        (database.isOpen && err.message?.contains("closed", ignoreCase = true) != true)
                    ) {
                        throw err
                    }
                }
                .collect { archivedIds ->
                if (archivedIds.isEmpty()) return@collect
                var selectedWasArchived = false
                for (archivedId in archivedIds) {
                    val liveSession = getSession(archivedId)
                    val isLiveRegular = liveSession != null && !liveSession.isPrivate
                    val hadHibernated = removeHibernatedState(archivedId) != null
                    val wasTracked = persistedNonPrivateTabIds.remove(archivedId)
                    if (!isLiveRegular && !hadHibernated && !wasTracked) continue

                    tabSpaceIds.remove(archivedId)
                    sessionJobs.remove(archivedId)?.cancel()
                    autoReloadJobs.remove(archivedId)?.cancel()
                    autoReloadPolicy.onTabClosed(archivedId)
                    if (isLiveRegular) {
                        removeSessionInternal(archivedId)?.dispose()
                    }
                    removePreviewBitmap(archivedId)
                    thumbnailDiskCache?.let { cache ->
                        viewModelScope.launch(Dispatchers.IO) { cache.delete(archivedId) }
                    }
                    FocalMediaBridge.clearIfOwnedBy(archivedId)

                    if (_selectedTabId.value == archivedId) {
                        selectedWasArchived = true
                    }
                }
                if (selectedWasArchived) {
                    val remainingActive = runCatching {
                        database.tabMetadataDao().getAllActiveTabsOnce()
                    }.getOrDefault(emptyList())
                        .filterNot { closedTabIdSet.contains(it.id) }
                    val nextTab = remainingActive.firstOrNull {
                        it.spaceId == _activeSpaceId.value
                    } ?: remainingActive.firstOrNull()
                    activateTab(
                        tabId = nextTab?.id,
                        candidateRegularTabs = remainingActive,
                        dismissOverlay = false,
                    )
                }
            }
        }
    }

    fun getSession(tabId: String?): EngineSession? {
        if (tabId == null) return null
        return synchronized(sessionLock) { sessionMap[tabId] }
    }

    fun setOverlaySheet(sheet: ActiveOverlaySheet) {
        if (sheet != ActiveOverlaySheet.Search) {
            _pendingNewTabInSearch.value = false
        }
        if (sheet == ActiveOverlaySheet.None) {
            reconcileApertureAndSpaceToSelectedTab()
        }
        updateOverlaySheet(sheet)
    }

    private fun updateOverlaySheet(next: ActiveOverlaySheet) {
        val previous = _overlaySheet.value
        _overlaySheet.value = next
        if (next == ActiveOverlaySheet.TabSwitcher) {
            previewEvictionJob?.cancel()
            previewEvictionJob = null
        } else if (previous == ActiveOverlaySheet.TabSwitcher) {
            scheduleTabPreviewEvictionIfDismissed()
        }
    }

    private fun scheduleTabPreviewEvictionIfDismissed() {
        previewEvictionJob?.cancel()
        previewEvictionJob = viewModelScope.launch {
            // Wait past TabSwitcher exit & viewport GPU tile settle before reclaiming bitmap RAM
            delay(450L)
            if (_overlaySheet.value != ActiveOverlaySheet.TabSwitcher) {
                clearInMemoryTabPreviews()
            }
        }
    }

    /**
     * Reads a tab's cached in-memory preview [Bitmap] without subscribing to `_tabPreviews`,
     * used for frame-0 adaptive glass polarity and flash-free tab-switch / Undo transitions.
     */
    fun getCachedPreviewBitmap(tabId: String?): Bitmap? {
        if (tabId.isNullOrBlank()) return null
        return synchronized(previewLock) {
            previewMap[tabId]?.takeUnless { it.isRecycled }
        }
    }

    private fun clearInMemoryTabPreviews() {
        synchronized(previewLock) {
            if (previewMap.isEmpty()) return
            previewMap.clear()
            _tabPreviews.value = emptyMap()
        }
        thumbnailsHydrated.set(false)
    }

    /**
     * Ensures `_isPrivateAperture` and `_activeSpaceId` always match the live tab displayed beneath
     * dismissed overlays (`P0-1`), preventing Private-chrome/Regular-session or Regular-chrome/Private-session desyncs.
     */
    private fun reconcileApertureAndSpaceToSelectedTab() {
        val selId = _selectedTabId.value ?: return
        val liveSession = getSession(selId)
        if (liveSession != null) {
            updatePrivateApertureState(liveSession.isPrivate)
            if (!liveSession.isPrivate) {
                tabSpaceIds[selId]?.let { _activeSpaceId.value = it }
            }
            return
        }
        val isPrivateMeta = synchronized(privateTabLock) { privateTabMap.containsKey(selId) }
        if (isPrivateMeta) {
            updatePrivateApertureState(true)
        } else {
            updatePrivateApertureState(false)
            tabSpaceIds[selId]?.let { _activeSpaceId.value = it }
        }
    }

    private fun updatePrivateApertureState(enabled: Boolean) {
        _isPrivateAperture.value = enabled
        FocalMediaBridge.onApertureChanged(enabled)
        val hasAnyPrivate = enabled || synchronized(privateTabLock) { privateTabMap.isNotEmpty() }
        onHasPrivateTabsChanged(hasAnyPrivate)
    }

    fun prepareTabSwitcherOpening() {
        previewEvictionJob?.cancel()
        previewEvictionJob = null
        hydrateDiskCachedThumbnailsIfNeeded()
        getSession(_selectedTabId.value)?.setElementZapperActive(false)
    }

    fun showTabSwitcherSheet() {
        _pendingNewTabInSearch.value = false
        updateOverlaySheet(ActiveOverlaySheet.TabSwitcher)
    }

    fun openTabSwitcher() {
        prepareTabSwitcherOpening()
        capturePreviewForTab(_selectedTabId.value, preferHardwarePixelCopy = false)
        showTabSwitcherSheet()
    }

    /**
     * Coordinates WebView `onResume`/`onPause`, global JS timers (`pauseTimers`/`resumeTimers`),
     * foreground-only [ConnectivityObserver] registration, and Chromium renderer priority when
     * the app moves between foreground and background (preserving background audio/video playback).
     */
    fun onAppForegroundChanged(inForeground: Boolean) {
        appInForeground = inForeground
        if (!inForeground) {
            cancelAllAutoReloadJobs()
            connectivityObserver?.stopObserving()
            if (_overlaySheet.value == ActiveOverlaySheet.None) {
                capturePreviewForTabIfStale(_selectedTabId.value, minIntervalMs = 5_000L)
            }
        } else {
            connectivityObserver?.startObserving()
            wakeDueSnoozedTabs()
            if (_lastClosedTab.value != null && monotonicClockMs() >= lastClosedTabExpiresAtMs) {
                dismissUndoCloseTab()
            }
        }
        syncForegroundSession(activeTabId = if (inForeground) _selectedTabId.value else null)
        if (inForeground) {
            val activeId = _selectedTabId.value
            val (decision, uiState) = autoReloadPolicy.onActiveTabOrForegroundResumed(
                activeTabId = activeId,
                network = networkSnapshot.value,
                appInForeground = true,
            )
            _activeAutoReloadUiState.value = uiState
            if (activeId != null && decision is AutoReloadDecision.ScheduleRetry) {
                scheduleAutoReload(activeId, decision)
            }
        }
    }

    /**
     * Re-locks Private Aperture on background (`onStop`) when Biometric Private Lock is enabled,
     * stepping the visible viewport out of Private Aperture while preserving Private tabs in RAM
     * behind biometric authentication upon return.
     */
    fun reLockPrivateApertureOnBackground(
        biometricLockEnabled: Boolean,
        fallbackRegularTabs: List<TabMetadataEntity>,
    ) {
        if (!biometricLockEnabled || !_isPrivateAperture.value) return
        updatePrivateApertureState(false)
        val fallbackId = fallbackRegularTabs.firstOrNull { it.spaceId == _activeSpaceId.value }?.id
            ?: fallbackRegularTabs.firstOrNull()?.id
        if (fallbackId != null) {
            val meta = fallbackRegularTabs.firstOrNull { it.id == fallbackId }
            if (meta != null) {
                _activeSpaceId.value = meta.spaceId
            }
        }
        _selectedTabId.value = fallbackId
        FocalMediaBridge.onSelectedTabChanged(fallbackId)
        updateOverlaySheet(ActiveOverlaySheet.None)
        refreshActiveAutoReloadUiState()
    }

    /**
     * Reclaims native Chromium renderer, standby pooled WebViews, favicon, and bitmap memory under
     * Android memory pressure.
     */
    fun onTrimMemory(level: Int) {
        val live = synchronized(sessionLock) { sessionMap.values.toList() }
        for (session in live) {
            session.trimMemory()
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            browserEngine.trimMemory(level)
        }
        if (live.size > MIN_LIVE_WEBVIEW_SESSIONS) {
            val targetCap = resolveTrimTargetLiveSessions(
                level = level,
                baseCap = maxLiveWebViewSessions,
            )
            hibernateExcessBackgroundSessions(
                keepTabId = _selectedTabId.value,
                maxLiveCount = targetCap,
            )
        }
        val maxHibernatedToKeep = when {
            level >= TRIM_MEMORY_LEGACY_COMPLETE -> 0
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> 4
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> 6
            level >= TRIM_MEMORY_LEGACY_RUNNING_LOW -> 6
            else -> MAX_HIBERNATED_STATES
        }
        trimHibernatedStates(maxHibernatedToKeep)
        if (level >= TRIM_MEMORY_LEGACY_RUNNING_LOW) {
            // Reclaim any short-lived closed-tab navigation Bundle & preview under memory pressure
            _lastClosedTab.value?.let { existing ->
                if (existing.savedNavigationState != null || existing.savedPreviewBitmap != null) {
                    _lastClosedTab.value = existing.copy(
                        savedNavigationState = null,
                        savedPreviewBitmap = null,
                    )
                }
            }
            FaviconCache.trimMemory()
            val activeId = _selectedTabId.value
            synchronized(previewLock) {
                val iter = previewMap.entries.iterator()
                while (iter.hasNext() && previewMap.size > 4) {
                    val entry = iter.next()
                    if (entry.key != activeId) {
                        iter.remove()
                    }
                }
                _tabPreviews.value = LinkedHashMap(previewMap)
            }
        }
    }

    fun prefetchUrl(url: String) {
        if (_isPrivateAperture.value || _privateTabs.value.isNotEmpty() || !appInForeground) return
        browserEngine.prefetchUrl(url)
    }

    /**
     * Spawns a promotable live preview [EngineSession] for `LinkPeekSheet` so promoting the peek
     * card into a foreground or background tab transfers the already-loaded WebView instantaneously
     * with zero page reload.
     */
    fun createLinkPeekSession(url: String, isPrivate: Boolean): EngineSession {
        val cleanUrl = url.trim()
        val session = browserEngine.createLinkPeekSession(
            isPrivate = isPrivate,
            spaceId = _activeSpaceId.value,
        )
        session.setGlobalPrivacyControl(globalPrivacyControlEnabled)
        session.setDeAmpEnabled(deAmpEnabled)
        session.setPasskeysEnabled(passkeysEnabled)
        session.setBlockCookieBanners(blockCookieBannersEnabled)
        session.setHttpsFirstEnabled(httpsFirstEnabled)
        session.setZoomOnEveryPage(zoomOnEveryPage)
        if (cleanUrl.isNotBlank()) {
            session.loadUrl(cleanUrl)
        }
        return session
    }

    /**
     * Adopts a live `LinkPeekSheet` [EngineSession] directly into the tab registry without
     * reloading its URL.
     */
    fun promoteLinkPeekSession(
        session: EngineSession,
        fallbackUrl: String,
        openInBackground: Boolean,
    ): String = adoptLiveSession(session, fallbackUrl, openInBackground)

    private fun adoptPopupWindow(openerTabId: String, popup: EngineSession) {
        if (closedTabIdSet.contains(openerTabId) || getSession(openerTabId) == null) {
            popup.dispose()
            return
        }
        val openerIsVisible = _selectedTabId.value == openerTabId
        val tabId = adoptLiveSession(
            session = popup,
            fallbackUrl = "",
            openInBackground = !openerIsVisible,
            spaceId = tabSpaceIds[openerTabId] ?: _activeSpaceId.value,
        )
        _popupOpeners.update { it + (tabId to openerTabId) }
    }

    /** Closes a page-opened tab without an Undo entry and returns to the tab that opened it. */
    fun closePopupWindow(tabId: String) {
        val openerTabId = _popupOpeners.value[tabId] ?: return
        if (getSession(openerTabId) != null) {
            // A page goes blank as soon as it closes itself, so switch before any database read.
            closeTab(tabId, emptyList(), offerUndo = false)
            return
        }
        viewModelScope.launch {
            val regularTabs = if (getSession(tabId)?.isPrivate == true) {
                emptyList()
            } else {
                runCatching { database.tabMetadataDao().getAllActiveTabsOnce() }.getOrDefault(emptyList())
            }
            closeTab(tabId, regularTabs, offerUndo = false)
        }
    }

    private fun adoptLiveSession(
        session: EngineSession,
        fallbackUrl: String,
        openInBackground: Boolean,
        spaceId: String = _activeSpaceId.value,
    ): String {
        val now = System.currentTimeMillis()
        val currentSpace = spaceId
        val currentSelId = _selectedTabId.value
        if (!openInBackground) {
            dismissUndoCloseTab()
            if (currentSelId != null) {
                getSession(currentSelId)?.setElementZapperActive(false)
                capturePreviewForTab(currentSelId)
            }
        }

        val tabId = UUID.randomUUID().toString()
        val liveState = session.state.value
        val resolvedUrl = liveState.url.takeIf { it.isNotBlank() && it != "about:blank" }
            ?: fallbackUrl.trim()
        val resolvedDomain = liveState.domain.ifBlank { extractCleanDomain(resolvedUrl) }
        val resolvedTitle = liveState.title.ifBlank { resolvedDomain.ifBlank { resolvedUrl } }
        val blockedCount = session.telemetry.value.blockedTrackersInSession
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()

        session.setGlobalPrivacyControl(globalPrivacyControlEnabled)
        session.setDeAmpEnabled(deAmpEnabled)
        session.setPasskeysEnabled(passkeysEnabled)
        session.setBlockCookieBanners(blockCookieBannersEnabled)
        session.setHttpsFirstEnabled(httpsFirstEnabled)
        session.setZoomOnEveryPage(zoomOnEveryPage)

        synchronized(sessionLock) {
            sessionMap[tabId] = session
            tabSpaceIds[tabId] = currentSpace
            _liveSessions.value = LinkedHashMap(sessionMap)
            sessionJobs[tabId] = observeRegisteredSession(
                fixedTabId = tabId,
                session = session,
                fixedSpaceId = currentSpace,
                fixedCreatedAtMs = now,
                initialSavedUrl = resolvedUrl,
                initialSavedTitle = resolvedTitle,
                initialBlockedTrackersCount = blockedCount,
            )
        }
        session.setPopupWindowHandler { popup -> adoptPopupWindow(tabId, popup) }

        if (!openInBackground) {
            _selectedTabId.value = tabId
            updatePrivateApertureState(session.isPrivate)
            updateOverlaySheet(ActiveOverlaySheet.None)
            FocalMediaBridge.onSelectedTabChanged(tabId)
            syncForegroundSession(tabId)
            hibernateExcessBackgroundSessions(keepTabId = tabId)
            refreshActiveAutoReloadUiState()
        } else {
            session.setForegroundActive(false)
            updateOverlaySheet(ActiveOverlaySheet.None)
            hibernateExcessBackgroundSessions(keepTabId = _selectedTabId.value)
        }

        // A window that has no address yet is stored by observeRegisteredSession once it loads one.
        if (resolvedUrl.isBlank()) return tabId

        if (session.isPrivate) {
            upsertPrivateTabInMemory(
                tabId = tabId,
                spaceId = currentSpace,
                url = resolvedUrl,
                domain = resolvedDomain,
                title = resolvedTitle,
                nowEpochMs = now,
                hasUnsentFormDraft = liveState.hasUnsentFormDraft,
                blockedTrackersCount = blockedCount,
            )
        } else {
            persistedNonPrivateTabIds.add(tabId)
            viewModelScope.launch(tabDbDispatcher) {
                tabDbMutex.withLock {
                    if (closedTabIdSet.contains(tabId)) return@withLock
                    database.tabMetadataDao().upsertTab(
                        TabMetadataEntity(
                            id = tabId,
                            spaceId = currentSpace,
                            url = resolvedUrl,
                            domain = resolvedDomain,
                            title = resolvedTitle,
                            lastActiveEpochMs = now,
                            createdAtEpochMs = now,
                            hasUnsentFormDraft = liveState.hasUnsentFormDraft,
                            blockedTrackersCount = blockedCount,
                        ),
                    )
                }
            }
        }
        return tabId
    }

    private fun syncForegroundSession(activeTabId: String?) {
        val snapshot = synchronized(sessionLock) { sessionMap.entries.toList() }
        var hasPlayingMedia = FocalMediaBridge.activeMedia.value?.media?.isPlaying == true
        for ((id, session) in snapshot) {
            val isMediaPlaying = session.state.value.activeMedia?.isPlaying == true
            if (isMediaPlaying) {
                hasPlayingMedia = true
            }
            session.setForegroundActive((appInForeground && id == activeTabId) || isMediaPlaying)
        }
        val anyHostForeground = appInForeground || hasOtherForegroundHost()
        browserEngine.setGlobalTimersPaused(paused = !anyHostForeground && !hasPlayingMedia)
    }

    private fun hibernateExcessBackgroundSessions(
        keepTabId: String?,
        maxLiveCount: Int? = null,
    ) {
        val hasMultipleSessions = synchronized(sessionLock) { sessionMap.size > MIN_LIVE_WEBVIEW_SESSIONS }
        if (!hasMultipleSessions) return
        val resolvedCap = (maxLiveCount ?: maxLiveWebViewSessions).coerceAtLeast(MIN_LIVE_WEBVIEW_SESSIONS)
        val toHibernate = mutableListOf<Pair<String, EngineSession>>()
        synchronized(sessionLock) {
            if (sessionMap.size <= resolvedCap) return
            val iter = sessionMap.entries.iterator()
            while (iter.hasNext() && sessionMap.size > resolvedCap) {
                val (candidateId, candidateSession) = iter.next()
                if (candidateId == keepTabId) continue
                // Never hibernate a tab actively playing background audio/video
                if (candidateSession.state.value.activeMedia?.isPlaying == true) continue
                iter.remove()
                toHibernate += candidateId to candidateSession
            }
            if (toHibernate.isNotEmpty()) {
                _liveSessions.value = LinkedHashMap(sessionMap)
            }
        }
        for ((tabId, session) in toHibernate) {
            // Skip saving broken chrome-error:// WebView Bundles so waking the tab reloads cleanly
            if (session.state.value.loadError == null) {
                val savedState = runCatching { session.saveNavigationState() }.getOrNull()
                if (savedState != null) {
                    putHibernatedState(tabId, savedState)
                }
            } else {
                removeHibernatedState(tabId)
            }
            autoReloadJobs.remove(tabId)?.cancel()
            pendingHydratedLoadJobs.remove(tabId)?.cancel()
            sessionJobs.remove(tabId)?.cancel()
            FocalMediaBridge.clearIfOwnedBy(tabId)
            disposeSessionDeferred(session)
        }
    }

    private fun disposeSessionDeferred(session: EngineSession) {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null) {
            Handler(mainLooper).post {
                runCatching { session.dispose() }
            }
        } else {
            runCatching { session.dispose() }
        }
    }

    private fun putHibernatedState(tabId: String, bundle: Bundle) {
        synchronized(hibernatedLock) {
            hibernatedStates[tabId] = bundle
            while (hibernatedStates.size > MAX_HIBERNATED_STATES) {
                val eldestKey = hibernatedStates.entries.firstOrNull()?.key ?: break
                hibernatedStates.remove(eldestKey)
            }
        }
    }

    private fun getHibernatedState(tabId: String): Bundle? = synchronized(hibernatedLock) {
        hibernatedStates[tabId]
    }

    private fun removeHibernatedState(tabId: String): Bundle? = synchronized(hibernatedLock) {
        hibernatedStates.remove(tabId)
    }

    private fun clearHibernatedStates() {
        synchronized(hibernatedLock) {
            hibernatedStates.clear()
        }
    }

    private fun trimHibernatedStates(maxRetained: Int) {
        synchronized(hibernatedLock) {
            while (hibernatedStates.size > maxRetained) {
                val eldestKey = hibernatedStates.entries.firstOrNull()?.key ?: break
                hibernatedStates.remove(eldestKey)
            }
        }
    }

    fun capturePreviewForTabIfStale(
        tabId: String?,
        minIntervalMs: Long = PAGE_LOADED_PREVIEW_THROTTLE_MS,
    ) {
        if (tabId.isNullOrBlank()) return
        val nowMs = monotonicClockMs()
        val hasExisting = synchronized(previewLock) { previewMap.containsKey(tabId) }
        val lastMs = lastPreviewCapturedAtMs[tabId] ?: 0L
        if (hasExisting && (nowMs - lastMs) < minIntervalMs) return
        capturePreviewForTab(tabId)
    }

    fun capturePreviewForTab(
        tabId: String?,
        preferHardwarePixelCopy: Boolean = false,
        onComplete: (() -> Unit)? = null,
    ) {
        if (tabId.isNullOrBlank()) {
            onComplete?.invoke()
            return
        }
        val session = getSession(tabId)
        // Never overwrite valid tab thumbnails with a network error screen
        if (session == null || session.state.value.loadError != null) {
            onComplete?.invoke()
            return
        }
        // Strict zero-hall-of-mirrors guard: Window PixelCopy is ONLY allowed when zero Compose
        // overlay sheets cover the WebView viewport.
        val allowHardwarePixelCopy = preferHardwarePixelCopy &&
            _overlaySheet.value == ActiveOverlaySheet.None
        lastPreviewCapturedAtMs[tabId] = monotonicClockMs()
        session.capturePreviewBitmap(
            maxWidthPx = TAB_PREVIEW_MAX_WIDTH_PX,
            preferHardwarePixelCopy = allowHardwarePixelCopy,
        ) { bmp ->
            if (bmp != null) {
                putPreviewBitmap(tabId, bmp)
                if (!session.isPrivate) {
                    thumbnailDiskCache?.let { cache ->
                        viewModelScope.launch(Dispatchers.IO) {
                            cache.save(tabId = tabId, bitmap = bmp, isPrivate = false)
                        }
                    }
                }
            }
            onComplete?.invoke()
        }
    }

    suspend fun capturePreviewForTabSuspend(
        tabId: String?,
        preferHardwarePixelCopy: Boolean = false,
        timeoutMs: Long = 140L,
    ) {
        if (tabId.isNullOrBlank()) return
        val session = getSession(tabId) ?: return
        if (session.state.value.loadError != null) return
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Unit> { cont ->
                capturePreviewForTab(
                    tabId = tabId,
                    preferHardwarePixelCopy = preferHardwarePixelCopy,
                ) {
                    if (cont.isActive) {
                        cont.resume(Unit)
                    }
                }
            }
        }
    }

    fun dismissTabSwitcher(activeSpaceTabs: List<TabMetadataEntity>) {
        val liveActiveSpaceTabs = activeSpaceTabs.filterNot { closedTabIdSet.contains(it.id) }
        if (_isPrivateAperture.value) {
            val currentPriv = _privateTabs.value
            val selId = _selectedTabId.value
            val validSelection = selId != null && currentPriv.any { it.id == selId }
            if (!validSelection) {
                val firstPriv = currentPriv.firstOrNull()
                activateTab(firstPriv?.id, liveActiveSpaceTabs, dismissOverlay = true)
                return
            } else if (getSession(selId) == null) {
                // Wake hibernated / unloaded selected private tab instead of dismissing to blank canvas (P0-4)
                activateTab(selId, liveActiveSpaceTabs, dismissOverlay = true)
                return
            }
        } else {
            val selId = _selectedTabId.value
            val validSelection = selId != null && liveActiveSpaceTabs.any { it.id == selId }
            if (!validSelection) {
                val firstInSpace = liveActiveSpaceTabs.firstOrNull()
                activateTab(firstInSpace?.id, liveActiveSpaceTabs, dismissOverlay = true)
                return
            } else if (getSession(selId) == null) {
                // Wake hibernated / cold-restored selected regular tab instead of dismissing to blank canvas (P0-4)
                activateTab(selId, liveActiveSpaceTabs, dismissOverlay = true)
                return
            }
        }
        updateOverlaySheet(ActiveOverlaySheet.None)
    }

    fun openSearchSheet(forNewTab: Boolean = false, privateMode: Boolean? = null) {
        _pendingNewTabInSearch.value = forNewTab
        if (privateMode != null) {
            updatePrivateApertureState(privateMode)
        }
        updateOverlaySheet(ActiveOverlaySheet.Search)
    }

    fun setPrivateAperture(enabled: Boolean) {
        updatePrivateApertureState(enabled)
    }

    fun selectSpace(spaceId: String) {
        updatePrivateApertureState(false)
        _activeSpaceId.value = spaceId
    }

    /**
     * Switches to regular Space [spaceId] from the always-visible tablet/foldable sidebar and
     * immediately reconciles the visible viewport tab so a Private Aperture WebView is never left
     * exposed under regular chrome (`FLAG_SECURE` / visual isolation invariant).
     */
    fun selectSpaceAndSyncTab(spaceId: String, allRegularTabs: List<TabMetadataEntity>) {
        updatePrivateApertureState(false)
        _activeSpaceId.value = spaceId
        val spaceTabs = allRegularTabs.filter {
            it.spaceId == spaceId && !closedTabIdSet.contains(it.id)
        }
        val selId = _selectedTabId.value
        val currentBelongsToSpace = selId != null &&
            !closedTabIdSet.contains(selId) &&
            getSession(selId)?.isPrivate != true &&
            spaceTabs.any { it.id == selId }
        if (!currentBelongsToSpace) {
            activateTab(spaceTabs.firstOrNull()?.id, spaceTabs, dismissOverlay = false)
        }
    }

    /**
     * Enters Private Aperture from the always-visible tablet/foldable sidebar and reconciles the
     * visible viewport tab to the top Private tab (or empty Private launch canvas if none exist).
     */
    fun enterPrivateApertureAndSyncTab(allRegularTabs: List<TabMetadataEntity>) {
        updatePrivateApertureState(true)
        val privTabs = _privateTabs.value
        val selId = _selectedTabId.value
        val currentIsPrivate = selId != null && privTabs.any { it.id == selId }
        if (!currentIsPrivate) {
            activateTab(privTabs.firstOrNull()?.id, allRegularTabs, dismissOverlay = false)
        }
    }

    /**
     * Enables or disables automatic 24h tab tidying for a specific category ([spaceId]).
     *
     * When turning auto-tidy back on, active tabs in that category have their `lastActiveEpochMs`
     * refreshed so long-open tabs receive a fresh 24-hour grace period instead of being archived
     * immediately on the next sweep.
     */
    fun setSpaceAutoTidyEnabled(spaceId: String, enabled: Boolean) {
        if (spaceId.isBlank()) return
        val now = System.currentTimeMillis()
        viewModelScope.launch(tabDbDispatcher) {
            tabDbMutex.withLock {
                database.spaceDao().updateAutoTidyEnabled(
                    spaceId = spaceId,
                    enabled = enabled,
                    nowEpochMs = now,
                )
                if (enabled) {
                    database.tabMetadataDao().touchActiveTabsInSpace(
                        spaceId = spaceId,
                        nowEpochMs = now,
                    )
                }
            }
        }
    }

    /** Creates a custom Space with a normalized smoked-glass ambient hex and appends it at the end. */
    fun createSpace(
        name: String,
        ambientHex: String,
        autoTidyEnabled: Boolean = true,
    ) {
        val cleanName = name.trim().take(24)
        if (cleanName.isEmpty()) return
        val normalizedHex = SpaceAmbientPalette.normalizeHexOrNull(ambientHex)
            ?: SpaceAmbientPalette.Swatches.first().hex
        val now = System.currentTimeMillis()
        val id = "space-${UUID.randomUUID().toString().take(8)}"
        viewModelScope.launch(tabDbDispatcher) {
            tabDbMutex.withLock {
                val existing = database.spaceDao().getAllSpacesOnce()
                val nextSort = (existing.maxOfOrNull { it.sortOrder } ?: -1) + 1
                database.spaceDao().upsertSpace(
                    SpaceEntity(
                        id = id,
                        name = cleanName,
                        ambientHex = normalizedHex,
                        sortOrder = nextSort,
                        updatedAtEpochMs = now,
                        autoTidyEnabled = autoTidyEnabled,
                    ),
                )
            }
        }
    }

    /** Renames, recolors, or updates Auto-Tidy for an existing Space. */
    fun updateSpace(
        spaceId: String,
        name: String,
        ambientHex: String,
        autoTidyEnabled: Boolean,
    ) {
        val cleanName = name.trim().take(24)
        if (spaceId.isBlank() || cleanName.isEmpty()) return
        val normalizedHex = SpaceAmbientPalette.normalizeHexOrNull(ambientHex)
            ?: SpaceAmbientPalette.Swatches.first().hex
        val now = System.currentTimeMillis()
        viewModelScope.launch(tabDbDispatcher) {
            tabDbMutex.withLock {
                val previous = database.spaceDao().getSpaceByIdOnce(spaceId)
                database.spaceDao().updateSpaceDetails(
                    spaceId = spaceId,
                    name = cleanName,
                    ambientHex = normalizedHex,
                    autoTidyEnabled = autoTidyEnabled,
                    nowEpochMs = now,
                )
                if (previous != null && !previous.autoTidyEnabled && autoTidyEnabled) {
                    database.tabMetadataDao().touchActiveTabsInSpace(
                        spaceId = spaceId,
                        nowEpochMs = now,
                    )
                }
            }
        }
    }

    /** Persists a new ordering of Space IDs atomically. */
    fun reorderSpaces(orderedSpaceIds: List<String>) {
        if (orderedSpaceIds.size < 2) return
        val now = System.currentTimeMillis()
        viewModelScope.launch(tabDbDispatcher) {
            tabDbMutex.withLock {
                database.spaceDao().reorderSpaces(orderedSpaceIds, now)
            }
        }
    }

    /**
     * Deletes [spaceId] inside a Room transaction, reassigning its bookmarks and tabs to a surviving
     * fallback Space so no data is ever orphaned. Never allows deleting the last remaining Space.
     */
    fun deleteSpace(spaceId: String) {
        if (spaceId.isBlank()) return
        val now = System.currentTimeMillis()
        viewModelScope.launch(tabDbDispatcher) {
            tabDbMutex.withLock {
                val allSpaces = database.spaceDao().getAllSpacesOnce()
                if (allSpaces.size <= 1) return@withLock
                if (allSpaces.none { it.id == spaceId }) return@withLock
                val fallbackSpaceId = allSpaces.first { it.id != spaceId }.id

                database.withTransaction {
                    database.bookmarkDao().reassignSpace(
                        fromSpaceId = spaceId,
                        targetSpaceId = fallbackSpaceId,
                        nowEpochMs = now,
                    )
                    database.tabMetadataDao().reassignSpace(
                        fromSpaceId = spaceId,
                        targetSpaceId = fallbackSpaceId,
                    )
                    database.spaceDao().deleteSpace(spaceId)
                }

                // Update in-memory tab -> Space mappings, active Space, and pending Undo record
                for (entry in tabSpaceIds.entries) {
                    if (entry.value == spaceId) {
                        tabSpaceIds[entry.key] = fallbackSpaceId
                    }
                }
                if (_activeSpaceId.value == spaceId) {
                    _activeSpaceId.value = fallbackSpaceId
                }
                _lastClosedTab.value?.let { closed ->
                    if (closed.meta.spaceId == spaceId) {
                        _lastClosedTab.value = closed.copy(
                            meta = closed.meta.copy(spaceId = fallbackSpaceId),
                        )
                    }
                }
                runCatching { onPinnedSitesChanged() }
            }
        }
    }

    /** Restores a single tidied tab back into its Space with a fresh 24-hour activity timestamp. */
    fun restoreArchivedTab(tabId: String) {
        if (tabId.isBlank()) return
        val now = System.currentTimeMillis()
        viewModelScope.launch(tabDbDispatcher) {
            tabDbMutex.withLock {
                database.tabMetadataDao().restoreArchivedTab(
                    tabId = tabId,
                    nowEpochMs = now,
                )
            }
        }
    }

    /**
     * Closes a regular tab and stores it as snoozed until [untilEpochMs]. Private tabs exist only in
     * memory, so they cannot be snoozed.
     *
     * The stored row gets a new id, like Undo Close Tab, so a late page update from the closing
     * session cannot reopen it.
     */
    fun snoozeTab(tabId: String, activeSpaceTabs: List<TabMetadataEntity>, untilEpochMs: Long): Boolean {
        if (closedTabIdSet.contains(tabId)) return false
        if (synchronized(privateTabLock) { privateTabMap.containsKey(tabId) }) return false
        val session = getSession(tabId)
        if (session?.isPrivate == true) return false
        val live = session?.state?.value
        val stored = activeSpaceTabs.firstOrNull { it.id == tabId }
        val url = live?.url?.takeIf { it.isNotBlank() && it != "about:blank" }
            ?: stored?.url?.takeIf { it.isNotBlank() && it != "about:blank" }
            ?: return false
        val now = System.currentTimeMillis()
        val domain = extractCleanDomain(url)
        val snoozed = TabMetadataEntity(
            id = UUID.randomUUID().toString(),
            spaceId = tabSpaceIds[tabId] ?: stored?.spaceId ?: _activeSpaceId.value,
            url = url,
            domain = domain,
            title = live?.title?.takeIf { it.isNotBlank() } ?: stored?.title?.takeIf { it.isNotBlank() } ?: domain,
            lastActiveEpochMs = now,
            createdAtEpochMs = stored?.createdAtEpochMs ?: now,
            isArchived = true,
            archivedAtEpochMs = now,
            snoozedUntilEpochMs = untilEpochMs,
        )
        // Store first, so a crash in between can leave a duplicate but never lose the tab.
        viewModelScope.launch(tabDbDispatcher) {
            tabDbMutex.withLock { database.tabMetadataDao().upsertTab(snoozed) }
            runCatching { onSnoozeScheduleChanged() }
        }
        closeTab(tabId, activeSpaceTabs, offerUndo = false)
        return true
    }

    /** Used when the user closes the picture-in-picture window. */
    fun pauseActiveMedia() {
        FocalMediaBridge.dispatchTogglePlayPause(play = false, targetTabId = _selectedTabId.value)
    }

    /** Reopens tabs whose snooze ended while Android held back the background job. */
    private fun wakeDueSnoozedTabs() {
        viewModelScope.launch(tabDbDispatcher) {
            if (deferBackgroundObservers) delay(SNOOZE_CHECK_DELAY_MS)
            try {
                tabDbMutex.withLock { database.tabMetadataDao().wakeDueSnoozedTabs(System.currentTimeMillis()) }
            } catch (_: IllegalStateException) {
                // The database closed while this waited. The background job wakes the tabs instead.
            }
        }
    }

    /** Permanently deletes a single tidied tab from the 30-day archive without touching active tabs. */
    fun deleteArchivedTab(tabId: String) {
        if (tabId.isBlank()) return
        removePreviewBitmap(tabId)
        viewModelScope.launch(tabDbDispatcher) {
            tabDbMutex.withLock {
                val deleted = database.tabMetadataDao().deleteArchivedTab(tabId)
                if (deleted > 0) {
                    thumbnailDiskCache?.delete(tabId)
                }
            }
        }
    }

    /** Permanently clears all tidied (archived) tabs immediately without waiting for 30-day expiry. */
    fun clearAllArchivedTabs() {
        viewModelScope.launch(tabDbDispatcher) {
            tabDbMutex.withLock {
                val archivedIds = database.tabMetadataDao().getArchivedTabIdsOnce()
                if (archivedIds.isEmpty()) return@withLock
                database.tabMetadataDao().deleteAllArchivedTabs()
                for (archivedId in archivedIds) {
                    removePreviewBitmap(archivedId)
                    thumbnailDiskCache?.delete(archivedId)
                }
            }
        }
    }

    /**
     * Stages an incoming `focal-pair://` URI for explicit SAS & relay host user confirmation (`P0-6`).
     * Never auto-joins on deep-link Intent receipt or URL bar paste.
     */
    fun stageIncomingPairingUri(rawUri: String) {
        syncCoordinator.stageIncomingPairingUri(rawUri)
    }

    fun confirmPendingPairing() {
        syncCoordinator.confirmPendingPairing()
    }

    fun dismissPendingPairing() {
        syncCoordinator.dismissPendingPairing()
    }

    fun startBootstrapPairing() {
        syncCoordinator.startBootstrapPairing()
    }

    fun setSyncDeviceName(rawName: String): String = syncCoordinator.setDeviceName(rawName)

    fun setSyncRelayBaseUrl(rawUrl: String?): Result<String> = syncCoordinator.setCustomRelayBaseUrl(rawUrl)

    fun reconnectSync(): Boolean = syncCoordinator.reconnect()

    fun unpairSync() {
        syncCoordinator.unpair()
    }

    fun dismissIncomingHandoff() {
        syncCoordinator.dismissIncomingHandoff()
    }

    /**
     * Sends the active non-private tab to all paired devices as an E2EE continuity handoff.
     * Strictly refuses Private Aperture tabs (`isPrivateAperture` or `session.isPrivate`).
     */
    fun sendActiveTabToPairedDevices(
        cleanedUrlOverride: String? = null,
        strippedParams: List<String>? = null,
    ): Boolean {
        if (_isPrivateAperture.value) return false
        val currentId = _selectedTabId.value ?: return false
        val session = getSession(currentId) ?: return false
        if (session.isPrivate) return false
        val state = session.state.value
        val targetUrl = cleanedUrlOverride?.trim()?.takeIf { it.isNotBlank() } ?: state.url.trim()
        if (targetUrl.isBlank() || targetUrl == "about:blank") return false
        val title = state.title.ifBlank { state.domain.ifBlank { targetUrl } }
        return syncCoordinator.sendTabHandoff(
            url = targetUrl,
            title = title,
            spaceId = _activeSpaceId.value,
            strippedParams = strippedParams,
        )
    }

    /**
     * Opens an external `ACTION_VIEW`/`ACTION_SEND` URL in a new Regular (non-private) tab while
     * suppressing rapid duplicate bursts within [EXTERNAL_INTENT_DEDUP_WINDOW_MS] (same URL in the
     * active Space, still open and on the same page) so duplicate intents do not spawn a second tab
     * or abort an in-flight load. Reopening the same URL after the burst window opens a new tab.
     */
    fun openExternalUrl(url: String) {
        _pendingNewTabInSearch.value = false
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) return
        if (trimmedUrl.startsWith("focal-pair://", ignoreCase = true)) {
            stageIncomingPairingUri(trimmedUrl)
            return
        }

        val nowMono = monotonicClockMs()
        val currentSpace = _activeSpaceId.value
        val recentTabId = lastExternalOpenTabId
        val recentUrl = lastExternalOpenUrl
        val elapsedSinceLastMs = nowMono - lastExternalOpenAtMs
        if (
            recentTabId != null &&
            recentUrl != null &&
            !closedTabIdSet.contains(recentTabId) &&
            (tabSpaceIds[recentTabId] ?: currentSpace) == currentSpace &&
            elapsedSinceLastMs in 0L until EXTERNAL_INTENT_DEDUP_WINDOW_MS &&
            FocalExternalIntentAndDownloadMath.isSameExternalDestination(
                existingUrl = recentUrl,
                incomingUrl = trimmedUrl,
            )
        ) {
            val recentSession = getSession(recentTabId)
            if (recentSession != null && !recentSession.isPrivate) {
                val liveUrl = recentSession.state.value.url.takeIf { it.isNotBlank() && it != "about:blank" }
                val stillOnSamePage = liveUrl == null ||
                    FocalExternalIntentAndDownloadMath.isSameExternalDestination(liveUrl, trimmedUrl)
                if (stillOnSamePage) {
                    dismissUndoCloseTab()
                    if (_selectedTabId.value != recentTabId) {
                        getSession(_selectedTabId.value)?.setElementZapperActive(false)
                    }
                    focusExistingRegularTab(recentTabId, spaceId = tabSpaceIds[recentTabId] ?: currentSpace)
                    val isBurstSchemeUpgrade = recentUrl.startsWith("http://", ignoreCase = true) &&
                        trimmedUrl.startsWith("https://", ignoreCase = true)
                    if (isBurstSchemeUpgrade) {
                        autoReloadJobs.remove(recentTabId)?.cancel()
                        autoReloadPolicy.onLoadSucceeded(recentTabId)
                        pendingHydratedLoadJobs.remove(recentTabId)?.cancel()
                        lastExternalOpenUrl = trimmedUrl
                        lastExternalOpenAtMs = nowMono
                        val repo = originOverrideRepositoryProvider()
                        if (repo == null || repo.isHydrated) {
                            recentSession.loadUrl(trimmedUrl)
                        } else {
                            scheduleHydratedLoad(
                                tabId = recentTabId,
                                session = recentSession,
                                targetUrl = trimmedUrl,
                                repo = repo,
                                allowOverwriteLiveUrl = true,
                            )
                        }
                    }
                    return
                }
            }
        }

        val repo = originOverrideRepositoryProvider()
        val deferLoadUntilHydrated = repo != null && !repo.isHydrated
        val createdTabId = openUrlInTabInternal(
            url = trimmedUrl,
            privateMode = false,
            openInBackground = false,
            forceNewTab = true,
            skipOutgoingPreviewCapture = true,
            deferInitialLoad = deferLoadUntilHydrated,
        )
        if (createdTabId != null) {
            lastExternalOpenTabId = createdTabId
            lastExternalOpenUrl = trimmedUrl
            lastExternalOpenAtMs = nowMono
            if (deferLoadUntilHydrated) {
                getSession(createdTabId)?.let { createdSession ->
                    scheduleHydratedLoad(
                        tabId = createdTabId,
                        session = createdSession,
                        targetUrl = trimmedUrl,
                        repo = repo!!,
                        allowOverwriteLiveUrl = false,
                    )
                }
            }
        }
    }

    private fun scheduleHydratedLoad(
        tabId: String,
        session: EngineSession,
        targetUrl: String,
        repo: OriginOverrideRepository,
        allowOverwriteLiveUrl: Boolean,
    ) {
        pendingHydratedLoadJobs.remove(tabId)?.cancel()
        val job = viewModelScope.launch {
            val hydrated = repo.awaitInitialHydration(timeoutMs = initialOverrideHydrationTimeoutMs)
            if (closedTabIdSet.contains(tabId) || getSession(tabId) !== session) {
                return@launch
            }
            val liveUrl = session.state.value.url
            if (!allowOverwriteLiveUrl && liveUrl.isNotBlank() && !liveUrl.equals("about:blank", ignoreCase = true)) {
                return@launch
            }
            session.loadUrl(targetUrl)

            if (!hydrated) {
                val lateHydrated = repo.awaitInitialHydration(timeoutMs = LATE_HYDRATION_FOLLOWUP_TIMEOUT_MS)
                if (!lateHydrated || closedTabIdSet.contains(tabId) || getSession(tabId) !== session) {
                    return@launch
                }
                val currentUrl = session.state.value.url
                    .takeIf { it.isNotBlank() && !it.equals("about:blank", ignoreCase = true) }
                    ?: targetUrl
                val currentOrigin = OriginKeyNormalizer.normalizeFromUrl(currentUrl)
                if (currentOrigin.isNotEmpty()) {
                    repo.getOverridesForOrigin(currentOrigin)?.let(session::setSiteOverrides)
                }
            }
        }
        pendingHydratedLoadJobs[tabId] = job
        job.invokeOnCompletion {
            pendingHydratedLoadJobs.remove(tabId, job)
        }
    }

    private fun focusExistingRegularTab(tabId: String, spaceId: String) {
        _activeSpaceId.value = spaceId
        _selectedTabId.value = tabId
        updatePrivateApertureState(false)
        updateOverlaySheet(ActiveOverlaySheet.None)
        FocalMediaBridge.onSelectedTabChanged(tabId)
        syncForegroundSession(tabId)
        refreshActiveAutoReloadUiState()
    }

    /**
     * Opens or navigates [url] in the active or new tab:
     * - Intercepts `focal-pair://` URIs into SAS confirmation (`P0-6`).
     * - Reuses the current private `selectedTabId` during normal Private Aperture navigation (`P0-3`).
     * - Keeps private tab metadata 100% in RAM (`_privateTabs`) without touching SQLite (`P0-3`).
     */
    fun openUrlInTab(
        url: String,
        privateMode: Boolean = _isPrivateAperture.value,
        openInBackground: Boolean = false,
        forceNewTab: Boolean = _pendingNewTabInSearch.value,
        skipOutgoingPreviewCapture: Boolean = false,
    ) {
        openUrlInTabInternal(
            url = url,
            privateMode = privateMode,
            openInBackground = openInBackground,
            forceNewTab = forceNewTab,
            skipOutgoingPreviewCapture = skipOutgoingPreviewCapture,
            deferInitialLoad = false,
        )
    }

    private fun openUrlInTabInternal(
        url: String,
        privateMode: Boolean,
        openInBackground: Boolean,
        forceNewTab: Boolean,
        skipOutgoingPreviewCapture: Boolean,
        deferInitialLoad: Boolean,
    ): String? {
        _pendingNewTabInSearch.value = false
        val trimmedUrl = url.trim()
        if (trimmedUrl.startsWith("focal-pair://", ignoreCase = true)) {
            stageIncomingPairingUri(trimmedUrl)
            return null
        }

        val now = System.currentTimeMillis()
        val currentSpace = _activeSpaceId.value
        val currentSelId = _selectedTabId.value
        val currentSelSession = getSession(currentSelId)

        if (!openInBackground) {
            dismissUndoCloseTab()
        }

        val reuseCurrentTab = !openInBackground &&
            !forceNewTab &&
            currentSelId != null &&
            !closedTabIdSet.contains(currentSelId) &&
            currentSelSession != null &&
            currentSelSession.isPrivate == privateMode

        val tabId = if (reuseCurrentTab) {
            currentSelSession?.setElementZapperActive(false)
            currentSelId!!
        } else {
            if (!openInBackground && currentSelId != null) {
                currentSelSession?.setElementZapperActive(false)
                if (!skipOutgoingPreviewCapture) {
                    capturePreviewForTabIfStale(currentSelId, minIntervalMs = 5_000L)
                }
            }
            UUID.randomUUID().toString()
        }

        autoReloadJobs.remove(tabId)?.cancel()
        autoReloadPolicy.onLoadSucceeded(tabId)
        pendingHydratedLoadJobs.remove(tabId)?.cancel()

        val session = getOrCreateRegisteredSession(
            tabId = tabId,
            isPrivate = privateMode,
            spaceId = currentSpace,
            createdAtEpochMs = now,
        )
        removeHibernatedState(tabId)

        if (!openInBackground) {
            _selectedTabId.value = tabId
            updatePrivateApertureState(privateMode)
            updateOverlaySheet(ActiveOverlaySheet.None)
            FocalMediaBridge.onSelectedTabChanged(tabId)
            // Promote renderer priority to IMPORTANT before initiating navigation for faster first paint
            syncForegroundSession(tabId)
            if (!deferInitialLoad) {
                session.loadUrl(trimmedUrl)
            }
            hibernateExcessBackgroundSessions(keepTabId = tabId)
            refreshActiveAutoReloadUiState()
        } else {
            session.setForegroundActive(false)
            if (!deferInitialLoad) {
                session.loadUrl(trimmedUrl)
            }
            hibernateExcessBackgroundSessions(keepTabId = _selectedTabId.value)
        }

        val domain = extractCleanDomain(trimmedUrl)
        if (privateMode) {
            upsertPrivateTabInMemory(
                tabId = tabId,
                spaceId = currentSpace,
                url = trimmedUrl,
                domain = domain,
                title = domain.ifBlank { trimmedUrl },
                nowEpochMs = now,
            )
        } else if (!reuseCurrentTab) {
            persistedNonPrivateTabIds.add(tabId)
            viewModelScope.launch(tabDbDispatcher) {
                tabDbMutex.withLock {
                    if (closedTabIdSet.contains(tabId)) return@withLock
                    database.tabMetadataDao().upsertTab(
                        TabMetadataEntity(
                            id = tabId,
                            spaceId = currentSpace,
                            url = trimmedUrl,
                            domain = domain,
                            title = domain.ifBlank { trimmedUrl },
                            lastActiveEpochMs = now,
                            createdAtEpochMs = now,
                        ),
                    )
                }
            }
        }
        return tabId
    }

    fun selectTab(
        tabId: String,
        activeSpaceTabs: List<TabMetadataEntity>,
        captureOutgoingPreview: Boolean = true,
    ) {
        val currentSelId = _selectedTabId.value
        if (currentSelId != null && currentSelId != tabId) {
            getSession(currentSelId)?.setElementZapperActive(false)
            if (captureOutgoingPreview) {
                capturePreviewForTab(currentSelId)
            }
        }
        activateTab(
            tabId = tabId,
            candidateRegularTabs = activeSpaceTabs,
            dismissOverlay = true,
        )
    }

    /**
     * Centralized tab activation helper invoked by `selectTab`, `closeTab`, `closeAllPrivateTabs`,
     * `moveTabToSpace`, `observeArchivedTabsForLiveDisposal`, and `dismissTabSwitcher` (`P0-4`).
     * Always wakes hibernated or cold-restored sessions, synchronizes aperture/space/foreground
     * state, and lazily triggers auto-reload if a newly focused tab failed while offline.
     */
    private fun activateTab(
        tabId: String?,
        candidateRegularTabs: List<TabMetadataEntity>,
        dismissOverlay: Boolean,
    ) {
        if (tabId == null) {
            _selectedTabId.value = null
            FocalMediaBridge.onSelectedTabChanged(null)
            syncForegroundSession(null)
            _activeAutoReloadUiState.value = null
            if (dismissOverlay) {
                updateOverlaySheet(ActiveOverlaySheet.None)
            }
            return
        }
        // Never resurrect a tab that has already been closed (only explicit undoCloseTab/openUrlInTab clears it)
        if (closedTabIdSet.contains(tabId)) {
            if (dismissOverlay) {
                dismissTabSwitcher(candidateRegularTabs)
            }
            return
        }

        val now = System.currentTimeMillis()
        val privateMeta = synchronized(privateTabLock) { privateTabMap[tabId] }
        if (privateMeta != null) {
            val alreadyLive = getSession(tabId) != null
            val session = getOrCreateRegisteredSession(
                tabId = tabId,
                isPrivate = true,
                spaceId = privateMeta.spaceId,
                createdAtEpochMs = privateMeta.createdAtEpochMs,
                initialSavedUrl = privateMeta.url,
                initialSavedTitle = privateMeta.title,
                initialBlockedTrackersCount = privateMeta.blockedTrackersCount,
            )
            if (!alreadyLive) {
                val savedBundle = removeHibernatedState(tabId)
                val restored = savedBundle != null &&
                    session.restoreNavigationState(savedBundle, expectedUrl = privateMeta.url)
                if (!restored && (session.state.value.url.isBlank() || session.state.value.url == "about:blank")) {
                    session.loadUrl(privateMeta.url)
                }
            }
            upsertPrivateTabInMemory(
                tabId = privateMeta.id,
                spaceId = privateMeta.spaceId,
                url = privateMeta.url,
                domain = privateMeta.domain,
                title = privateMeta.title,
                nowEpochMs = now,
                hasUnsentFormDraft = privateMeta.hasUnsentFormDraft,
                blockedTrackersCount = privateMeta.blockedTrackersCount,
            )
            _selectedTabId.value = tabId
            updatePrivateApertureState(true)
            if (dismissOverlay) {
                updateOverlaySheet(ActiveOverlaySheet.None)
            }
            FocalMediaBridge.onSelectedTabChanged(tabId)
            syncForegroundSession(tabId)
            hibernateExcessBackgroundSessions(keepTabId = tabId)
            triggerLazyRecoveryOnFocus(tabId)
            return
        }

        val meta = candidateRegularTabs.firstOrNull { it.id == tabId && !closedTabIdSet.contains(it.id) }
        if (meta != null) {
            persistedNonPrivateTabIds.add(meta.id)
            val alreadyLive = getSession(meta.id) != null
            val session = getOrCreateRegisteredSession(
                tabId = meta.id,
                isPrivate = false,
                spaceId = meta.spaceId,
                createdAtEpochMs = meta.createdAtEpochMs,
                initialSavedUrl = meta.url,
                initialSavedTitle = meta.title,
                initialBlockedTrackersCount = meta.blockedTrackersCount,
            )
            if (!alreadyLive) {
                val savedBundle = removeHibernatedState(meta.id)
                val restored = savedBundle != null &&
                    session.restoreNavigationState(savedBundle, expectedUrl = meta.url)
                if (!restored) {
                    session.loadUrl(meta.url)
                }
            }
            _activeSpaceId.value = meta.spaceId
            _selectedTabId.value = meta.id
            updatePrivateApertureState(false)
            if (dismissOverlay) {
                updateOverlaySheet(ActiveOverlaySheet.None)
            }
            FocalMediaBridge.onSelectedTabChanged(meta.id)
            syncForegroundSession(meta.id)
            hibernateExcessBackgroundSessions(keepTabId = meta.id)
            triggerLazyRecoveryOnFocus(meta.id)
            viewModelScope.launch(tabDbDispatcher) {
                tabDbMutex.withLock {
                    if (closedTabIdSet.contains(meta.id)) return@withLock
                    database.tabMetadataDao().touchTab(meta.id, now)
                }
            }
            return
        }

        // Fallback if tabId is already live in sessionMap (e.g. from another space)
        val liveFallback = getSession(tabId)
        if (liveFallback != null) {
            _selectedTabId.value = tabId
            updatePrivateApertureState(liveFallback.isPrivate)
            if (!liveFallback.isPrivate) {
                tabSpaceIds[tabId]?.let { _activeSpaceId.value = it }
            }
            if (dismissOverlay) {
                updateOverlaySheet(ActiveOverlaySheet.None)
            }
            FocalMediaBridge.onSelectedTabChanged(tabId)
            syncForegroundSession(tabId)
            triggerLazyRecoveryOnFocus(tabId)
        }
    }

    private fun triggerLazyRecoveryOnFocus(tabId: String) {
        val (decision, uiState) = autoReloadPolicy.onActiveTabOrForegroundResumed(
            activeTabId = tabId,
            network = networkSnapshot.value,
            appInForeground = appInForeground,
        )
        _activeAutoReloadUiState.value = uiState
        if (decision is AutoReloadDecision.ScheduleRetry) {
            scheduleAutoReload(tabId, decision)
        }
    }

    fun stepToAdjacentTab(delta: Int, activeSpaceTabs: List<TabMetadataEntity>) {
        if (_isPrivateAperture.value) {
            val pTabs = _privateTabs.value
            if (pTabs.size <= 1) return
            val currentIdx = pTabs.indexOfFirst { it.id == _selectedTabId.value }.coerceAtLeast(0)
            val nextMeta = pTabs[(currentIdx + delta).mod(pTabs.size)]
            selectTab(nextMeta.id, activeSpaceTabs, captureOutgoingPreview = false)
        } else {
            val liveTabs = activeSpaceTabs.filterNot { closedTabIdSet.contains(it.id) }
            if (liveTabs.size <= 1) return
            val currentIdx = liveTabs.indexOfFirst { it.id == _selectedTabId.value }.coerceAtLeast(0)
            val nextMeta = liveTabs[(currentIdx + delta).mod(liveTabs.size)]
            selectTab(nextMeta.id, liveTabs, captureOutgoingPreview = false)
        }
    }

    fun closeTab(
        tabId: String,
        activeSpaceTabs: List<TabMetadataEntity>,
        offerUndo: Boolean = true,
    ) {
        // Idempotent guard: never overwrite Undo state or re-dispose an already-closed tab
        if (closedTabIdSet.contains(tabId)) return
        val existingPrivateMeta = synchronized(privateTabLock) { privateTabMap[tabId] }
        val existingRegularMeta = activeSpaceTabs.firstOrNull { it.id == tabId }
        val liveSessionBeforeDispose = getSession(tabId)
        val liveState = liveSessionBeforeDispose?.state?.value
        val isClosingPrivate = existingPrivateMeta != null || liveSessionBeforeDispose?.isPrivate == true
        val existingSpaceId = tabSpaceIds[tabId]
            ?: existingPrivateMeta?.spaceId
            ?: existingRegularMeta?.spaceId
            ?: _activeSpaceId.value

        val snapshotUrl = liveState?.url?.takeIf { it.isNotBlank() && it != "about:blank" }
            ?: existingPrivateMeta?.url?.takeIf { it.isNotBlank() && it != "about:blank" }
            ?: existingRegularMeta?.url?.takeIf { it.isNotBlank() && it != "about:blank" }

        // Strict zero-trace privacy: NEVER store closed Private Aperture tabs in Undo history (P1-3)
        if (offerUndo && !isClosingPrivate && snapshotUrl != null) {
            val now = System.currentTimeMillis()
            val baseMeta = existingRegularMeta
            val snapshotDomain = liveState?.domain?.takeIf { it.isNotBlank() }
                ?: baseMeta?.domain?.takeIf { it.isNotBlank() }
                ?: extractCleanDomain(snapshotUrl)
            val snapshotTitle = liveState?.title?.takeIf { it.isNotBlank() }
                ?: baseMeta?.title?.takeIf { it.isNotBlank() }
                ?: snapshotDomain.ifBlank { snapshotUrl }
            // Preserve short-lived WebView back/forward navigation Bundle & preview so Undo restores seamlessly
            val savedNavState = if (liveState?.loadError == null) {
                runCatching { liveSessionBeforeDispose?.saveNavigationState() }.getOrNull()
                    ?: getHibernatedState(tabId)
            } else {
                null
            }
            val savedPreview = synchronized(previewLock) {
                previewMap[tabId]?.takeUnless { it.isRecycled }
            }
            setLastClosedTabWithExpiry(
                ClosedTabRecord(
                    meta = TabMetadataEntity(
                        id = tabId,
                        spaceId = existingSpaceId,
                        url = snapshotUrl,
                        domain = snapshotDomain,
                        title = snapshotTitle,
                        lastActiveEpochMs = now,
                        createdAtEpochMs = baseMeta?.createdAtEpochMs ?: now,
                        hasUnsentFormDraft = baseMeta?.hasUnsentFormDraft ?: false,
                        blockedTrackersCount = baseMeta?.blockedTrackersCount ?: 0,
                    ),
                    isPrivate = false,
                    savedNavigationState = savedNavState,
                    savedPreviewBitmap = savedPreview,
                ),
            )
        }

        markTabClosed(tabId)
        val openerTabId = _popupOpeners.value[tabId]?.takeUnless { closedTabIdSet.contains(it) }
        _popupOpeners.update { openers ->
            openers.filterNot { (popupId, openerId) -> popupId == tabId || openerId == tabId }
        }
        if (lastExternalOpenTabId == tabId) {
            lastExternalOpenTabId = null
            lastExternalOpenUrl = null
        }
        autoReloadJobs.remove(tabId)?.cancel()
        autoReloadPolicy.onTabClosed(tabId)
        pendingHydratedLoadJobs.remove(tabId)?.cancel()
        lastRendererCrashAtMs.remove(tabId)
        sessionJobs.remove(tabId)?.cancel()
        tabSpaceIds.remove(tabId)
        removeHibernatedState(tabId)
        val disposedSession = removeSessionInternal(tabId)
        val inTabSwitcher = _overlaySheet.value == ActiveOverlaySheet.TabSwitcher
        val returnsToVisibleOpener = !inTabSwitcher && _selectedTabId.value == tabId &&
            openerTabId?.let(::getSession) != null
        if (returnsToVisibleOpener && disposedSession != null) {
            // Keep the closing page on screen until its opener has replaced it. Without this the
            // user sees one empty dark frame.
            viewModelScope.launch {
                try {
                    delay(POPUP_DISPOSE_DELAY_MS)
                } finally {
                    disposedSession.dispose()
                }
            }
        } else {
            disposedSession?.dispose()
        }
        removePreviewBitmap(tabId)
        FocalMediaBridge.clearIfOwnedBy(tabId)

        val wasPrivate = removePrivateTabInMemory(tabId) || disposedSession?.isPrivate == true
        if (wasPrivate) {
            val remainingPrivate = _privateTabs.value
            if (remainingPrivate.isEmpty()) {
                browserEngine.clearEphemeralData()
            }
            if (_selectedTabId.value == tabId) {
                val nextId = remainingPrivate.firstOrNull { it.id == openerTabId }?.id
                    ?: remainingPrivate.firstOrNull()?.id
                if (inTabSwitcher) {
                    // Defer waking hibernated replacement tab until the user selects a card or exits TabSwitcher
                    _selectedTabId.value = nextId
                    FocalMediaBridge.onSelectedTabChanged(nextId)
                    syncForegroundSession(nextId)
                    refreshActiveAutoReloadUiState()
                } else {
                    activateTab(nextId, activeSpaceTabs, dismissOverlay = false)
                }
            }
        } else {
            persistedNonPrivateTabIds.remove(tabId)
            viewModelScope.launch(tabDbDispatcher) {
                tabDbMutex.withLock {
                    database.tabMetadataDao().deleteTab(tabId)
                    thumbnailDiskCache?.delete(tabId)
                }
            }
            if (_selectedTabId.value == tabId) {
                val remainingRegular = activeSpaceTabs.filter {
                    it.id != tabId && !closedTabIdSet.contains(it.id)
                }
                val nextId = openerTabId?.takeIf { id ->
                    getSession(id)?.isPrivate == false || remainingRegular.any { it.id == id }
                } ?: remainingRegular.firstOrNull()?.id
                if (inTabSwitcher) {
                    // Defer waking/touching hibernated replacement tab while TabSwitcher is open so closing
                    // cards never reloads background pages, clobbers titles, or reorders the deck under the finger.
                    _selectedTabId.value = nextId
                    FocalMediaBridge.onSelectedTabChanged(nextId)
                    syncForegroundSession(nextId)
                    refreshActiveAutoReloadUiState()
                } else {
                    activateTab(nextId, remainingRegular, dismissOverlay = false)
                }
            }
        }
    }

    private fun setLastClosedTabWithExpiry(record: ClosedTabRecord) {
        lastClosedTabDismissJob?.cancel()
        val targetRecordId = record.recordId
        lastClosedTabExpiresAtMs = monotonicClockMs() + UNDO_CLOSE_TAB_TIMEOUT_MS
        _lastClosedTab.value = record
        lastClosedTabDismissJob = viewModelScope.launch {
            delay(UNDO_CLOSE_TAB_TIMEOUT_MS)
            if (_lastClosedTab.value?.recordId == targetRecordId) {
                lastClosedTabExpiresAtMs = 0L
                _lastClosedTab.value = null
            }
        }
    }

    fun undoCloseTab() {
        val record = _lastClosedTab.value ?: return
        lastClosedTabDismissJob?.cancel()
        lastClosedTabExpiresAtMs = 0L
        _lastClosedTab.value = null
        val meta = record.meta
        val now = System.currentTimeMillis()
        // Mint a fresh UUID on restore so closedTabIdSet / _closedTabIds remain strictly monotonic
        // tombstones that can never collide with in-flight Room deletes, thumbnail cache deletes,
        // or TabSwitcherSheet swipe-close animation keys.
        val restoredTabId = UUID.randomUUID().toString()
        val restoredMeta = meta.copy(
            id = restoredTabId,
            lastActiveEpochMs = now,
            isArchived = false,
            archivedAtEpochMs = null,
        )
        val restoredPreview = record.savedPreviewBitmap?.takeUnless { it.isRecycled }
        if (restoredPreview != null) {
            putPreviewBitmap(restoredTabId, restoredPreview)
            if (!record.isPrivate) {
                thumbnailDiskCache?.let { cache ->
                    viewModelScope.launch(Dispatchers.IO) {
                        cache.save(tabId = restoredTabId, bitmap = restoredPreview, isPrivate = false)
                    }
                }
            }
        }
        val session = getOrCreateRegisteredSession(
            tabId = restoredTabId,
            isPrivate = record.isPrivate,
            spaceId = restoredMeta.spaceId,
            createdAtEpochMs = restoredMeta.createdAtEpochMs,
            initialSavedUrl = restoredMeta.url,
            initialSavedTitle = restoredMeta.title,
            initialBlockedTrackersCount = restoredMeta.blockedTrackersCount,
        )
        val restoredHistory = record.savedNavigationState?.let { savedBundle ->
            runCatching {
                session.restoreNavigationState(savedBundle, expectedUrl = restoredMeta.url)
            }.getOrDefault(false)
        } ?: false
        if (!restoredHistory) {
            session.loadUrl(restoredMeta.url)
        }

        if (record.isPrivate) {
            upsertPrivateTabInMemory(
                tabId = restoredTabId,
                spaceId = restoredMeta.spaceId,
                url = restoredMeta.url,
                domain = restoredMeta.domain,
                title = restoredMeta.title,
                nowEpochMs = now,
                hasUnsentFormDraft = restoredMeta.hasUnsentFormDraft,
                blockedTrackersCount = restoredMeta.blockedTrackersCount,
            )
            updatePrivateApertureState(true)
        } else {
            persistedNonPrivateTabIds.add(restoredTabId)
            _activeSpaceId.value = restoredMeta.spaceId
            updatePrivateApertureState(false)
            viewModelScope.launch(tabDbDispatcher) {
                tabDbMutex.withLock {
                    if (closedTabIdSet.contains(restoredTabId)) return@withLock
                    database.tabMetadataDao().upsertTab(restoredMeta)
                }
            }
        }
        _selectedTabId.value = restoredTabId
        FocalMediaBridge.onSelectedTabChanged(restoredTabId)
        syncForegroundSession(restoredTabId)
        hibernateExcessBackgroundSessions(keepTabId = restoredTabId)
        refreshActiveAutoReloadUiState()
    }

    fun dismissUndoCloseTab() {
        lastClosedTabDismissJob?.cancel()
        lastClosedTabExpiresAtMs = 0L
        _lastClosedTab.value = null
    }

    fun setGlobalPrivacyControl(enabled: Boolean) {
        globalPrivacyControlEnabled = enabled
        val sessions = synchronized(sessionLock) { sessionMap.values.toList() }
        for (session in sessions) {
            session.setGlobalPrivacyControl(enabled)
        }
    }

    fun setDeAmpEnabled(enabled: Boolean) {
        deAmpEnabled = enabled
        val sessions = synchronized(sessionLock) { sessionMap.values.toList() }
        for (session in sessions) {
            session.setDeAmpEnabled(enabled)
        }
    }

    fun setPasskeysEnabled(enabled: Boolean) {
        passkeysEnabled = enabled
        val sessions = synchronized(sessionLock) { sessionMap.values.toList() }
        for (session in sessions) {
            session.setPasskeysEnabled(enabled)
        }
    }

    fun setBlockCookieBanners(enabled: Boolean) {
        blockCookieBannersEnabled = enabled
        val sessions = synchronized(sessionLock) { sessionMap.values.toList() }
        for (session in sessions) {
            session.setBlockCookieBanners(enabled)
        }
    }

    fun setHttpsFirstEnabled(enabled: Boolean) {
        httpsFirstEnabled = enabled
        val sessions = synchronized(sessionLock) { sessionMap.values.toList() }
        for (session in sessions) {
            session.setHttpsFirstEnabled(enabled)
        }
    }

    fun setZoomOnEveryPage(enabled: Boolean) {
        zoomOnEveryPage = enabled
        val sessions = synchronized(sessionLock) { sessionMap.values.toList() }
        for (session in sessions) {
            session.setZoomOnEveryPage(enabled)
        }
    }

    /**
     * Records a completed non-private page visit in local Room history via a single SQLite transaction.
     * Strictly no-op for Private Aperture (`◎`) tabs or non-HTTP(S) URLs.
     */
    fun recordHistoryVisit(
        url: String,
        title: String,
        isPrivate: Boolean,
    ) {
        if (isPrivate) return
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank() || cleanUrl == "about:blank") return
        val isHttp = cleanUrl.startsWith("https://", ignoreCase = true) ||
            cleanUrl.startsWith("http://", ignoreCase = true)
        if (!isHttp) return

        viewModelScope.launch(Dispatchers.IO) {
            val domain = extractCleanDomain(cleanUrl)
            database.historyDao().recordHistoryVisit(
                url = cleanUrl,
                domain = domain,
                title = title.trim(),
                visitedAtEpochMs = System.currentTimeMillis(),
            )
        }
    }

    /**
     * Wipes local browsing history, disk-cached tab thumbnails, cached favicons, in-memory
     * HTTPS-First HTTP-only fallback exceptions, WebView cookies/site storage, and Private
     * Aperture ephemeral data.
     */
    fun clearBrowsingData(context: Context) {
        lastClosedTabDismissJob?.cancel()
        lastClosedTabExpiresAtMs = 0L
        _lastClosedTab.value = null
        previewEvictionJob?.cancel()
        previewEvictionJob = null
        clearHibernatedStates()
        lastPreviewCapturedAtMs.clear()
        synchronized(previewLock) {
            previewMap.clear()
            _tabPreviews.value = emptyMap()
        }
        thumbnailsHydrated.set(false)
        browserEngine.clearEphemeralData()
        browserEngine.clearHttpsFirstExceptions()
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        }
        runCatching {
            WebStorage.getInstance().deleteAllData()
        }
        val appContext = context.applicationContext
        viewModelScope.launch(Dispatchers.IO) {
            database.historyDao().clearAll()
            thumbnailDiskCache?.clearAll()
            FaviconCache.clearAll(appContext)
            runCatching { onPinnedSitesChanged() }
            FocalWidgets.requestPinnedSitesRefresh(appContext)
        }
    }

    /**
     * Moves a regular (non-private) tab into [targetSpaceId], preserving its live WebView session,
     * preview bitmap, and updating [tabSpaceIds] so future navigations persist under the new group.
     */
    fun moveTabToSpace(
        tabId: String,
        targetSpaceId: String,
        activeSpaceTabs: List<TabMetadataEntity>,
    ) {
        if (targetSpaceId.isBlank() || _isPrivateAperture.value || closedTabIdSet.contains(tabId)) return
        val isPrivateTab = synchronized(privateTabLock) { privateTabMap.containsKey(tabId) } ||
            getSession(tabId)?.isPrivate == true
        if (isPrivateTab) return

        val existingTab = activeSpaceTabs.firstOrNull { it.id == tabId }
        val currentSpace = existingTab?.spaceId ?: tabSpaceIds[tabId]
        if (currentSpace == targetSpaceId) return

        val now = System.currentTimeMillis()
        tabSpaceIds[tabId] = targetSpaceId
        persistedNonPrivateTabIds.add(tabId)
        viewModelScope.launch(tabDbDispatcher) {
            tabDbMutex.withLock {
                if (closedTabIdSet.contains(tabId)) return@withLock
                database.tabMetadataDao().moveTabToSpace(
                    tabId = tabId,
                    targetSpaceId = targetSpaceId,
                    nowEpochMs = now,
                )
            }
        }
        // Preserve `_selectedTabId` on the moved tab so tapping "View" or returning from
        // Bookmarks/Back lands on the tab the user just organized instead of an unseen old tab.
    }

    fun closeAllPrivateTabs(fallbackRegularTabs: List<TabMetadataEntity>) {
        if (_lastClosedTab.value?.isPrivate == true) {
            lastClosedTabDismissJob?.cancel()
            lastClosedTabExpiresAtMs = 0L
            _lastClosedTab.value = null
        }
        val privateSessionIds = synchronized(sessionLock) {
            sessionMap.filterValues { it.isPrivate }.keys.toList()
        }
        val privateMetaIds = synchronized(privateTabLock) {
            privateTabMap.keys.toList()
        }
        val allPrivateIds = (privateSessionIds + privateMetaIds).toSet()

        for (id in allPrivateIds) {
            autoReloadJobs.remove(id)?.cancel()
            autoReloadPolicy.onTabClosed(id)
            pendingHydratedLoadJobs.remove(id)?.cancel()
            lastRendererCrashAtMs.remove(id)
            sessionJobs.remove(id)?.cancel()
            tabSpaceIds.remove(id)
            removeHibernatedState(id)
            removeSessionInternal(id)?.dispose()
            removePreviewBitmap(id)
            FocalMediaBridge.clearIfOwnedBy(id)
        }
        synchronized(privateTabLock) {
            privateTabMap.clear()
            _privateTabs.value = persistentListOf()
        }
        onHasPrivateTabsChanged(false)
        browserEngine.clearEphemeralData()

        updatePrivateApertureState(false)
        val liveFallbackRegularTabs = fallbackRegularTabs.filterNot { closedTabIdSet.contains(it.id) }
        val fallbackId = liveFallbackRegularTabs.firstOrNull()?.id
        activateTab(
            tabId = fallbackId,
            candidateRegularTabs = liveFallbackRegularTabs,
            dismissOverlay = true,
        )
    }

    // --- ViewModel-hosted In-App Updater Lifecycle (delegated to BrowserUpdaterCoordinator) ---

    fun startInAppUpdate(context: Context) {
        updaterCoordinator.startInAppUpdate(context)
    }

    fun onInstallPermissionResult(context: Context) {
        updaterCoordinator.onInstallPermissionResult(context)
    }

    fun cancelInAppUpdate() {
        updaterCoordinator.cancelInAppUpdate()
    }

    fun dismissUpdateBannerToAvailable() {
        updaterCoordinator.dismissUpdateBannerToAvailable()
    }

    fun runManualUpdateCheck(context: Context, updateCheckStore: FocalUpdateCheckStore) {
        updaterCoordinator.runManualUpdateCheck(context, updateCheckStore)
    }

    fun runAutoUpdateCheckIfDue(
        context: Context,
        updateCheckStore: FocalUpdateCheckStore,
        autoCheckEnabled: Boolean,
    ) {
        updaterCoordinator.runAutoUpdateCheckIfDue(context, updateCheckStore, autoCheckEnabled)
    }

    fun onInstallStatusEvent(context: Context, event: FocalInstallEvent) {
        updaterCoordinator.onInstallStatusEvent(context, event)
    }

    fun reportUpdateError(message: String) {
        updaterCoordinator.reportUpdateError(message)
    }

    // --- Session Registry & Observers ---

    private fun getOrCreateRegisteredSession(
        tabId: String,
        isPrivate: Boolean,
        spaceId: String,
        createdAtEpochMs: Long,
        initialSavedUrl: String? = null,
        initialSavedTitle: String? = null,
        initialBlockedTrackersCount: Int = 0,
    ): EngineSession {
        synchronized(sessionLock) {
            sessionMap[tabId]?.let { return it }
            val created = browserEngine.createSession(isPrivate = isPrivate, spaceId = spaceId)
            created.setGlobalPrivacyControl(globalPrivacyControlEnabled)
            created.setDeAmpEnabled(deAmpEnabled)
            created.setPasskeysEnabled(passkeysEnabled)
            created.setBlockCookieBanners(blockCookieBannersEnabled)
            created.setHttpsFirstEnabled(httpsFirstEnabled)
            created.setZoomOnEveryPage(zoomOnEveryPage)
            created.setPopupWindowHandler { popup -> adoptPopupWindow(tabId, popup) }
            sessionMap[tabId] = created
            tabSpaceIds[tabId] = spaceId
            _liveSessions.value = LinkedHashMap(sessionMap)
            sessionJobs[tabId] = observeRegisteredSession(
                fixedTabId = tabId,
                session = created,
                fixedSpaceId = spaceId,
                fixedCreatedAtMs = createdAtEpochMs,
                initialSavedUrl = initialSavedUrl,
                initialSavedTitle = initialSavedTitle,
                initialBlockedTrackersCount = initialBlockedTrackersCount,
            )
            return created
        }
    }

    private fun handleRenderProcessGone(
        tabId: String,
        deadSession: EngineSession,
        lastUrl: String,
        spaceId: String,
        createdAtEpochMs: Long,
    ) {
        val isPrivate = deadSession.isPrivate
        autoReloadJobs.remove(tabId)?.cancel()
        autoReloadPolicy.onTabClosed(tabId)
        pendingHydratedLoadJobs.remove(tabId)?.cancel()
        sessionJobs.remove(tabId)?.cancel()
        FocalMediaBridge.clearIfOwnedBy(tabId)
        val removed = synchronized(sessionLock) {
            if (sessionMap[tabId] === deadSession) {
                sessionMap.remove(tabId).also {
                    _liveSessions.value = LinkedHashMap(sessionMap)
                }
            } else {
                null
            }
        }
        (removed ?: deadSession).dispose()

        // Background tab renderer death: leave metadata intact so selectTab() spawns a clean WebView on demand
        if (_selectedTabId.value != tabId) return

        val nowMs = monotonicClockMs()
        val previousCrashMs = lastRendererCrashAtMs[tabId]
        val isCrashLoop = previousCrashMs != null && (nowMs - previousCrashMs) < RENDERER_CRASH_LOOP_WINDOW_MS
        lastRendererCrashAtMs[tabId] = nowMs

        val cleanLastUrl = lastUrl.trim()
        val canAutoRecover = !isCrashLoop &&
            (cleanLastUrl.startsWith("https://", ignoreCase = true) ||
                cleanLastUrl.startsWith("http://", ignoreCase = true))

        val fresh = getOrCreateRegisteredSession(
            tabId = tabId,
            isPrivate = isPrivate,
            spaceId = tabSpaceIds[tabId] ?: spaceId,
            createdAtEpochMs = createdAtEpochMs,
        )
        syncForegroundSession(if (appInForeground) tabId else null)
        if (canAutoRecover) {
            fresh.loadUrl(cleanLastUrl)
            _activeAutoReloadUiState.value = null
        } else {
            _activeAutoReloadUiState.value = AutoReloadUiState(
                tabId = tabId,
                url = cleanLastUrl,
                navigationGeneration = 0L,
                effectiveKind = PageLoadErrorKind.RENDERER_CRASHED,
                isWaitingForNetwork = false,
                isAutoRetrying = false,
                isRetryScheduled = false,
            )
        }
    }

    private fun observeRegisteredSession(
        fixedTabId: String,
        session: EngineSession,
        fixedSpaceId: String,
        fixedCreatedAtMs: Long,
        initialSavedUrl: String? = null,
        initialSavedTitle: String? = null,
        initialBlockedTrackersCount: Int = 0,
    ): Job {
        return viewModelScope.launch {
            // 1. Track media across ALL live sessions with Private Aperture redaction flag (P1-3, P1-11)
            launch {
                session.state
                    .map { it.activeMedia }
                    .distinctUntilChanged()
                    .collect { mediaInfo ->
                        FocalMediaBridge.updateActiveMedia(
                            tabId = fixedTabId,
                            info = mediaInfo,
                            isPrivate = session.isPrivate,
                        )
                        if (!appInForeground) {
                            syncForegroundSession(activeTabId = null)
                        }
                    }
            }

            // 2. Observe network load failures, load success, and renderer process crashes
            launch {
                session.events.collect { event ->
                    when (event) {
                        is EngineSessionEvent.MainFrameLoadFailed -> {
                            autoReloadJobs.remove(fixedTabId)?.cancel()
                            val (decision, uiState) = autoReloadPolicy.onMainFrameLoadFailed(
                                tabId = fixedTabId,
                                error = event.error,
                                network = networkSnapshot.value,
                                appInForeground = appInForeground,
                                isActiveTab = _selectedTabId.value == fixedTabId,
                            )
                            if (_selectedTabId.value == fixedTabId) {
                                _activeAutoReloadUiState.value = uiState
                            }
                            if (decision is AutoReloadDecision.ScheduleRetry) {
                                scheduleAutoReload(fixedTabId, decision)
                            }
                        }

                        is EngineSessionEvent.PageLoaded -> {
                            autoReloadJobs.remove(fixedTabId)?.cancel()
                            autoReloadPolicy.onLoadSucceeded(fixedTabId)
                            if (_selectedTabId.value == fixedTabId) {
                                _activeAutoReloadUiState.value = null
                            }
                        }

                        is EngineSessionEvent.RenderProcessGone -> {
                            handleRenderProcessGone(
                                tabId = fixedTabId,
                                deadSession = session,
                                lastUrl = event.lastUrl,
                                spaceId = fixedSpaceId,
                                createdAtEpochMs = fixedCreatedAtMs,
                            )
                        }

                        EngineSessionEvent.CloseWindowRequested -> closePopupWindow(fixedTabId)

                        else -> Unit
                    }
                }
            }

            if (session.isPrivate) {
                // 3a. Private Aperture metadata stays strictly in RAM (P0-3)
                launch {
                    var preservedUrl = initialSavedUrl?.trim().orEmpty()
                    var preservedTitle = initialSavedTitle?.trim().orEmpty()
                    var preservedBlocked = initialBlockedTrackersCount.coerceAtLeast(0)
                    combine(
                        session.state,
                        session.telemetry.map { it.blockedTrackersInSession }.distinctUntilChanged(),
                    ) { st, blocked ->
                        TabPersistenceProjection(
                            url = st.url,
                            domain = st.domain,
                            title = st.title,
                            hasUnsentFormDraft = st.hasUnsentFormDraft,
                            blockedTrackersCount = blocked.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        )
                    }
                        .filter { it.url.isNotBlank() && it.url != "about:blank" }
                        .distinctUntilChanged()
                        .debounce(200L)
                        .collect { proj ->
                            if (closedTabIdSet.contains(fixedTabId)) return@collect
                            if (preservedUrl.isNotBlank() && !urlsReferToSameDocument(proj.url, preservedUrl)) {
                                preservedUrl = ""
                                preservedTitle = ""
                                preservedBlocked = 0
                            }
                            val resolvedTitle = resolvePreservedTitle(
                                proj = proj,
                                preservedTitle = preservedTitle,
                            ).also { resolved ->
                                if (!isGenericDomainTitle(resolved, proj.domain, proj.url)) {
                                    preservedTitle = resolved
                                    preservedUrl = proj.url
                                }
                            }
                            val resolvedBlocked = maxOf(proj.blockedTrackersCount, preservedBlocked)
                            upsertPrivateTabInMemory(
                                tabId = fixedTabId,
                                spaceId = tabSpaceIds[fixedTabId] ?: fixedSpaceId,
                                url = proj.url,
                                domain = proj.domain,
                                title = resolvedTitle,
                                nowEpochMs = System.currentTimeMillis(),
                                hasUnsentFormDraft = proj.hasUnsentFormDraft,
                                blockedTrackersCount = resolvedBlocked,
                            )
                        }
                }
            } else {
                // 3b. Immediate dirty-form guard sync serialized via tabDbMutex
                launch(tabDbDispatcher) {
                    session.state
                        .map { it.hasUnsentFormDraft }
                        .distinctUntilChanged()
                        .drop(1)
                        .collect { dirty ->
                            tabDbMutex.withLock {
                                if (!closedTabIdSet.contains(fixedTabId) && persistedNonPrivateTabIds.contains(fixedTabId)) {
                                    database.tabMetadataDao().updateUnsentFormDraft(fixedTabId, dirty)
                                }
                            }
                        }
                }

                // 3c. Strictly serialized debounced Room upsert bound to fixedTabId (cannot resurrect closed tabs
                //     or clobber saved title/tracker count while a woken hibernated tab reloads the same URL)
                launch(tabDbDispatcher) {
                    var preservedUrl = initialSavedUrl?.trim().orEmpty()
                    var preservedTitle = initialSavedTitle?.trim().orEmpty()
                    var preservedBlocked = initialBlockedTrackersCount.coerceAtLeast(0)
                    combine(
                        session.state,
                        session.telemetry.map { it.blockedTrackersInSession }.distinctUntilChanged(),
                    ) { st, blocked ->
                        TabPersistenceProjection(
                            url = st.url,
                            domain = st.domain,
                            title = st.title,
                            hasUnsentFormDraft = st.hasUnsentFormDraft,
                            blockedTrackersCount = blocked.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        )
                    }
                        .filter { it.url.isNotBlank() && it.url != "about:blank" }
                        .distinctUntilChanged()
                        .debounce(500L)
                        .collect { proj ->
                            if (preservedUrl.isNotBlank() && !urlsReferToSameDocument(proj.url, preservedUrl)) {
                                preservedUrl = ""
                                preservedTitle = ""
                                preservedBlocked = 0
                            }
                            val resolvedTitle = resolvePreservedTitle(
                                proj = proj,
                                preservedTitle = preservedTitle,
                            ).also { resolved ->
                                if (!isGenericDomainTitle(resolved, proj.domain, proj.url)) {
                                    preservedTitle = resolved
                                    preservedUrl = proj.url
                                }
                            }
                            val resolvedBlocked = maxOf(proj.blockedTrackersCount, preservedBlocked)
                            tabDbMutex.withLock {
                                if (closedTabIdSet.contains(fixedTabId)) return@withLock
                                persistedNonPrivateTabIds.add(fixedTabId)
                                database.tabMetadataDao().upsertTab(
                                    TabMetadataEntity(
                                        id = fixedTabId,
                                        spaceId = tabSpaceIds[fixedTabId] ?: fixedSpaceId,
                                        url = proj.url,
                                        domain = proj.domain,
                                        title = resolvedTitle,
                                        lastActiveEpochMs = System.currentTimeMillis(),
                                        createdAtEpochMs = fixedCreatedAtMs,
                                        hasUnsentFormDraft = proj.hasUnsentFormDraft,
                                        blockedTrackersCount = resolvedBlocked,
                                    ),
                                )
                            }
                        }
                }
            }
        }
    }

    private fun urlsReferToSameDocument(urlA: String, urlB: String): Boolean {
        val normA = normalizeDocumentKey(urlA)
        val normB = normalizeDocumentKey(urlB)
        return normA.isNotBlank() && normA == normB
    }

    private fun normalizeDocumentKey(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return ""
        return runCatching {
            val uri = Uri.parse(trimmed)
            val host = OriginKeyNormalizer.normalize(uri.host)
            val path = uri.encodedPath.orEmpty().trimEnd('/')
            val query = uri.encodedQuery?.let { "?$it" }.orEmpty()
            if (host.isNotBlank()) "$host$path$query" else trimmed.trimEnd('/')
        }.getOrDefault(trimmed.trimEnd('/'))
    }

    private fun isGenericDomainTitle(candidate: String, domain: String, url: String): Boolean {
        val clean = candidate.trim()
        if (clean.isBlank()) return true
        val normDomain = OriginKeyNormalizer.normalize(domain)
        val stripped = clean
            .lowercase(Locale.ROOT)
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("www.")
            .trimEnd('/')
        return clean.equals(domain, ignoreCase = true) ||
            clean.equals(url, ignoreCase = true) ||
            (normDomain.isNotBlank() && stripped == normDomain)
    }

    private fun resolvePreservedTitle(
        proj: TabPersistenceProjection,
        preservedTitle: String,
    ): String {
        val incoming = proj.title.trim()
        return when {
            !isGenericDomainTitle(incoming, proj.domain, proj.url) -> incoming
            preservedTitle.isNotBlank() -> preservedTitle
            else -> incoming.ifBlank { proj.domain.ifBlank { proj.url } }
        }
    }

    private fun removeSessionInternal(tabId: String): EngineSession? {
        return synchronized(sessionLock) {
            val removed = sessionMap.remove(tabId)
            if (removed != null) {
                _liveSessions.value = LinkedHashMap(sessionMap)
            }
            removed
        }
    }

    private fun upsertPrivateTabInMemory(
        tabId: String,
        spaceId: String,
        url: String,
        domain: String,
        title: String,
        nowEpochMs: Long,
        hasUnsentFormDraft: Boolean = false,
        blockedTrackersCount: Int = 0,
    ) {
        synchronized(privateTabLock) {
            val existing = privateTabMap[tabId]
            privateTabMap[tabId] = TabMetadataEntity(
                id = tabId,
                spaceId = spaceId,
                url = url,
                domain = domain,
                title = title,
                lastActiveEpochMs = nowEpochMs,
                createdAtEpochMs = existing?.createdAtEpochMs ?: nowEpochMs,
                hasUnsentFormDraft = hasUnsentFormDraft,
                blockedTrackersCount = blockedTrackersCount,
            )
            _privateTabs.value = privateTabMap.values
                .sortedByDescending { it.lastActiveEpochMs }
                .toImmutableList()
        }
        onHasPrivateTabsChanged(true)
    }

    private fun removePrivateTabInMemory(tabId: String): Boolean {
        var remainingPrivate = false
        val removed = synchronized(privateTabLock) {
            val didRemove = privateTabMap.remove(tabId) != null
            if (didRemove) {
                _privateTabs.value = privateTabMap.values
                    .sortedByDescending { it.lastActiveEpochMs }
                    .toImmutableList()
            }
            remainingPrivate = privateTabMap.isNotEmpty()
            didRemove
        }
        if (removed) {
            onHasPrivateTabsChanged(remainingPrivate || _isPrivateAperture.value)
        }
        return removed
    }

    private fun putPreviewBitmap(tabId: String, bitmap: Bitmap) {
        synchronized(previewLock) {
            previewMap[tabId] = bitmap
            while (previewMap.size > MAX_CACHED_TAB_PREVIEWS) {
                val eldestKey = previewMap.entries.firstOrNull()?.key ?: break
                previewMap.remove(eldestKey)
            }
            _tabPreviews.value = LinkedHashMap(previewMap)
        }
    }

    private fun removePreviewBitmap(tabId: String) {
        lastPreviewCapturedAtMs.remove(tabId)
        synchronized(previewLock) {
            if (previewMap.remove(tabId) != null) {
                _tabPreviews.value = LinkedHashMap(previewMap)
            }
        }
    }

    private fun extractCleanDomain(url: String): String =
        OriginKeyNormalizer.normalizeFromUrl(url)

    override fun onCleared() {
        if (connectivityObserverLazy.isInitialized()) {
            connectivityObserver?.stopObserving()
        }
        cancelAllAutoReloadJobs()
        for ((_, job) in pendingHydratedLoadJobs) {
            job.cancel()
        }
        pendingHydratedLoadJobs.clear()
        lastClosedTabDismissJob?.cancel()
        lastClosedTabExpiresAtMs = 0L
        _lastClosedTab.value = null
        lastExternalOpenTabId = null
        lastExternalOpenUrl = null
        lastExternalOpenAtMs = 0L
        previewEvictionJob?.cancel()
        previewEvictionJob = null
        updaterCoordinator.clear()
        for ((_, job) in sessionJobs) {
            job.cancel()
        }
        sessionJobs.clear()
        tabSpaceIds.clear()
        clearHibernatedStates()
        lastPreviewCapturedAtMs.clear()
        lastRendererCrashAtMs.clear()

        synchronized(previewLock) {
            previewMap.clear()
            _tabPreviews.value = emptyMap()
        }
        thumbnailsHydrated.set(false)

        val hadPrivateTabs = synchronized(privateTabLock) { privateTabMap.isNotEmpty() }
        val sessionsToDispose = synchronized(sessionLock) {
            val all = sessionMap.values.toList()
            sessionMap.clear()
            _liveSessions.value = emptyMap()
            all
        }
        if (sessionsToDispose.isNotEmpty() || hadPrivateTabs) {
            browserEngine.setGlobalTimersPaused(paused = false)
        }
        for (session in sessionsToDispose) {
            session.dispose()
        }
        if (hadPrivateTabs) {
            browserEngine.clearEphemeralData()
        }
        onHasPrivateTabsChanged(false)
        FocalMediaBridge.clearMediaHandlers()
        FocalMediaBridge.clearAll()
        FocalMediaBridge.releaseServiceConnection()
        super.onCleared()
    }

    companion object {
        private const val TAB_PREVIEW_MAX_WIDTH_PX = 720
        private const val MAX_CACHED_TAB_PREVIEWS = 6
        internal const val DEFAULT_MAX_LIVE_WEBVIEW_SESSIONS = 6
        private const val MIN_LIVE_WEBVIEW_SESSIONS = 1
        private const val LOW_RAM_MAX_LIVE_WEBVIEW_SESSIONS = 3
        private const val STANDARD_4GB_MAX_LIVE_WEBVIEW_SESSIONS = 4
        private const val STANDARD_6GB_MAX_LIVE_WEBVIEW_SESSIONS = 6
        private const val STANDARD_8GB_MAX_LIVE_WEBVIEW_SESSIONS = 8
        private const val HIGH_RAM_MAX_LIVE_WEBVIEW_SESSIONS = 12
        private const val MIB_BYTES = 1024L * 1024L
        private const val GIB_BYTES = 1024L * MIB_BYTES
        private const val MAX_HIBERNATED_STATES = 10
        private const val UNDO_CLOSE_TAB_TIMEOUT_MS = 4_500L
        private const val POPUP_DISPOSE_DELAY_MS = 250L

        /** Keeps the snoozed-tab check away from the first frames of a cold start. */
        private const val SNOOZE_CHECK_DELAY_MS = 1_500L
        internal const val EXTERNAL_INTENT_DEDUP_WINDOW_MS = 2_000L
        private const val LATE_HYDRATION_FOLLOWUP_TIMEOUT_MS = 5_000L
        private const val RENDERER_CRASH_LOOP_WINDOW_MS = 60_000L
        const val PAGE_LOADED_PREVIEW_THROTTLE_MS = 15_000L
        // Numeric equivalents of legacy pre-API 34 trim constants so API 29–33 devices still
        // reclaim background sessions & bitmap caches without compileSdk 35 deprecation warnings.
        internal const val TRIM_MEMORY_LEGACY_RUNNING_MODERATE = 5
        internal const val TRIM_MEMORY_LEGACY_RUNNING_LOW = 10
        internal const val TRIM_MEMORY_LEGACY_RUNNING_CRITICAL = 15
        internal const val TRIM_MEMORY_LEGACY_MODERATE = 60
        internal const val TRIM_MEMORY_LEGACY_COMPLETE = 80

        /**
         * Scales the live WebView LRU cap with physical device RAM so switching across recent tabs
         * stays instant instead of forcing `WebView.restoreState()` reloads. Thresholds leave room
         * for Android kernel/GPU RAM carveouts below advertised device RAM.
         */
        internal fun resolveMaxLiveWebViewSessions(
            totalMemBytes: Long,
            isLowRamDevice: Boolean,
        ): Int = when {
            isLowRamDevice -> LOW_RAM_MAX_LIVE_WEBVIEW_SESSIONS
            totalMemBytes <= 0L -> DEFAULT_MAX_LIVE_WEBVIEW_SESSIONS
            totalMemBytes >= 10L * GIB_BYTES -> HIGH_RAM_MAX_LIVE_WEBVIEW_SESSIONS
            totalMemBytes >= 6L * GIB_BYTES -> STANDARD_8GB_MAX_LIVE_WEBVIEW_SESSIONS
            totalMemBytes >= 4L * GIB_BYTES + 512L * MIB_BYTES -> STANDARD_6GB_MAX_LIVE_WEBVIEW_SESSIONS
            else -> STANDARD_4GB_MAX_LIVE_WEBVIEW_SESSIONS
        }

        private fun resolveDeviceMaxLiveWebViewSessions(context: Context): Int = runCatching {
            val am = context.getSystemService(ActivityManager::class.java)
                ?: return DEFAULT_MAX_LIVE_WEBVIEW_SESSIONS
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            resolveMaxLiveWebViewSessions(
                totalMemBytes = memInfo.totalMem,
                isLowRamDevice = am.isLowRamDevice,
            )
        }.getOrDefault(DEFAULT_MAX_LIVE_WEBVIEW_SESSIONS)

        /**
         * Computes the live-session cap for [onTrimMemory]. `TRIM_MEMORY_UI_HIDDEN` only signals
         * that the user moved to another app (not memory pressure), so it keeps [baseCap] intact
         * while standby WebViews, preview bitmaps, favicons, and Undo bundles are still trimmed.
         */
        internal fun resolveTrimTargetLiveSessions(level: Int, baseCap: Int): Int {
            val safeBase = baseCap.coerceAtLeast(MIN_LIVE_WEBVIEW_SESSIONS)
            val moderateCap = minOf(safeBase, (safeBase / 2).coerceIn(2, 4))
            val tightCap = minOf(safeBase, 2)
            return when {
                level >= TRIM_MEMORY_LEGACY_COMPLETE -> MIN_LIVE_WEBVIEW_SESSIONS
                level >= TRIM_MEMORY_LEGACY_MODERATE -> tightCap
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> moderateCap
                level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> safeBase
                level >= TRIM_MEMORY_LEGACY_RUNNING_CRITICAL -> tightCap
                level >= TRIM_MEMORY_LEGACY_RUNNING_LOW -> moderateCap
                else -> safeBase
            }
        }

        fun factory(app: FocalApplication): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return BrowserSessionViewModel(
                        browserEngineProvider = { app.browserEngine },
                        databaseProvider = { app.database },
                        syncManagerProvider = { app.syncManager },
                        thumbnailDiskCacheProvider = { TabThumbnailDiskCache(app) },
                        monotonicClockMs = { System.nanoTime() / 1_000_000L },
                        connectivityObserverProvider = { AndroidNetworkConnectivityMonitor(app) },
                        initialSettings = FocalSettingsStore(app).read(),
                        deferBackgroundObservers = true,
                        hasPersistedSyncPairing = {
                            FocalFeatureFlags.CLOUD_SYNC_RELAY_ENABLED && app.hasPersistedSyncPrefs()
                        },
                        maxLiveWebViewSessionsProvider = { resolveDeviceMaxLiveWebViewSessions(app) },
                        onHasPrivateTabsChanged = app::setHasPrivateTabs,
                        hasOtherForegroundHost = { app.hasForegroundCustomTab },
                        originOverrideRepositoryProvider = { app.originOverrideRepository },
                        onPinnedSitesChanged = { FocalWidgets.requestPinnedSitesRefresh(app) },
                        onSnoozeScheduleChanged = { SnoozedTabsWorker.reschedule(app, app.database) },
                    ) as T
                }
            }
    }
}
