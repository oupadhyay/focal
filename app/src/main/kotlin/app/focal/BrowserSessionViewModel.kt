package app.focal

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import app.focal.database.BookmarkEntity
import app.focal.database.FocalDatabase
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.design.FaviconCache
import app.focal.design.TabThumbnailDiskCache
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.PageLoadErrorKind
import app.focal.engine.api.ReadableDocument
import app.focal.feature.media.FocalMediaBridge
import app.focal.feature.reader.UpdateBannerState
import app.focal.sync.FocalSyncCrypto
import app.focal.sync.PairingConfirmationPreview
import app.focal.sync.PresenceTabItem
import app.focal.sync.SpaceBookmarkItem
import app.focal.sync.SpaceSyncModel
import app.focal.sync.SyncConnectionStatus
import app.focal.sync.SyncRelaySessionManager
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@Immutable
sealed interface ActiveOverlaySheet {
    data object None : ActiveOverlaySheet
    data object Search : ActiveOverlaySheet
    data object Bookmarks : ActiveOverlaySheet
    data object TabSwitcher : ActiveOverlaySheet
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
 * disk-cached WebView preview thumbnails for the YAB-style tab deck, Undo Close Tab,
 * local browsing history, Global Privacy Control propagation, automatic disposal
 * of 24h auto-archived tabs, intelligent foreground-only network auto-reload & renderer crash
 * recovery, multi-tab media routing, in-app update lifecycle, and explicit SAS-verified
 * E2EE pairing & Spaces/Presence continuity.
 */
@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class BrowserSessionViewModel(
    private val browserEngine: BrowserEngine,
    private val database: FocalDatabase,
    private val syncManager: SyncRelaySessionManager,
    private val thumbnailDiskCache: TabThumbnailDiskCache? = null,
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val connectivityObserver: ConnectivityObserver? = null,
) : ViewModel() {

    private val sessionLock = Any()
    // Access-ordered LRU map so excess background WebViews can hibernate cleanly (eldest first)
    private val sessionMap = LinkedHashMap<String, EngineSession>(8, 0.75f, true)
    private val hibernatedStates = ConcurrentHashMap<String, Bundle>()
    private val sessionJobs = ConcurrentHashMap<String, Job>()
    private val tabSpaceIds = ConcurrentHashMap<String, String>()
    private val persistedNonPrivateTabIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val closedTabIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val lastPreviewCapturedAtMs = ConcurrentHashMap<String, Long>()
    private val thumbnailsHydrated = AtomicBoolean(false)

    // Serialize all tab_metadata writes so closeTab/deleteTab never races with upsertTab/undoCloseTab (P0-3)
    private val tabDbDispatcher = Dispatchers.IO.limitedParallelism(1)

    // Network auto-reload & renderer crash recovery state
    private val autoReloadPolicy = NetworkAutoReloadPolicy()
    private val autoReloadJobs = ConcurrentHashMap<String, Job>()
    private val lastRendererCrashAtMs = ConcurrentHashMap<String, Long>()
    private val fallbackNetworkSnapshot = MutableStateFlow(NetworkSnapshot())
    val networkSnapshot: StateFlow<NetworkSnapshot>
        get() = connectivityObserver?.snapshot ?: fallbackNetworkSnapshot

    private val _activeAutoReloadUiState = MutableStateFlow<AutoReloadUiState?>(null)
    val activeAutoReloadUiState: StateFlow<AutoReloadUiState?> = _activeAutoReloadUiState.asStateFlow()

    @Volatile
    private var appInForeground: Boolean = true

    private val previewLock = Any()
    private val previewMap = LinkedHashMap<String, Bitmap>(16, 0.75f, true)

    private val privateTabLock = Any()
    private val privateTabMap = LinkedHashMap<String, TabMetadataEntity>()

    private val _liveSessions = MutableStateFlow<Map<String, EngineSession>>(emptyMap())
    val liveSessions: StateFlow<Map<String, EngineSession>> = _liveSessions.asStateFlow()

    private val _tabPreviews = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val tabPreviews: StateFlow<Map<String, Bitmap>> = _tabPreviews.asStateFlow()

    private val _privateTabs = MutableStateFlow<ImmutableList<TabMetadataEntity>>(persistentListOf())
    val privateTabs: StateFlow<ImmutableList<TabMetadataEntity>> = _privateTabs.asStateFlow()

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

    private val _pendingPairingRequest = MutableStateFlow<PendingPairingRequest?>(null)
    val pendingPairingRequest: StateFlow<PendingPairingRequest?> = _pendingPairingRequest.asStateFlow()

    private val _lastClosedTab = MutableStateFlow<ClosedTabRecord?>(null)
    val lastClosedTab: StateFlow<ClosedTabRecord?> = _lastClosedTab.asStateFlow()
    private var lastClosedTabDismissJob: Job? = null

    // ViewModel-hosted in-app updater state (survives Activity recreation & unknown-sources permission round-trip)
    private val _updateBannerState = MutableStateFlow<UpdateBannerState>(UpdateBannerState.Idle)
    val updateBannerState: StateFlow<UpdateBannerState> = _updateBannerState.asStateFlow()
    @Volatile
    private var availableReleaseInfo: FocalReleaseInfo? = null
    @Volatile
    private var verifiedUpdateApk: File? = null
    @Volatile
    private var verifiedUpdateSha256: String? = null
    private var updateDownloadJob: Job? = null

    @Volatile
    private var globalPrivacyControlEnabled: Boolean = true

    @Volatile
    private var lastPublishedSpacesModels: List<SpaceSyncModel>? = null

    @Volatile
    private var lastAppliedSnapshotKey: String? = null

    @Volatile
    private var lastAppliedSnapshotUpdatedAtMs: Long = 0L

    init {
        bindMultiTabMediaHandlers()
        connectivityObserver?.startObserving()
        observeNetworkConnectivity()
        observeArchivedTabsForLiveDisposal()
        observeIncomingSpacesSnapshots()
        observeOutboundPresenceTabs()
        observeOutboundSpacesSnapshots()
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

    private fun hydrateDiskCachedThumbnailsIfNeeded() {
        val cache = thumbnailDiskCache ?: return
        if (!thumbnailsHydrated.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            val activeTabs = runCatching {
                database.tabMetadataDao().observeAllActiveTabs().first()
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
            database.tabMetadataDao().observeArchivedTabIds().collect { archivedIds ->
                if (archivedIds.isEmpty()) return@collect
                var selectedWasArchived = false
                for (archivedId in archivedIds) {
                    val liveSession = getSession(archivedId)
                    val isLiveRegular = liveSession != null && !liveSession.isPrivate
                    val hadHibernated = hibernatedStates.remove(archivedId) != null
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
                        database.tabMetadataDao().observeAllActiveTabs().first()
                    }.getOrDefault(emptyList())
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

    /**
     * Applies inbound E2EE `SpacesSnapshotEvent` payloads atomically inside a Room transaction,
     * preserving local folder assignments, subtitles, and custom shortCodes while preventing
     * stale Activity-recreation replays and echo loops (`P1-4`).
     */
    private fun observeIncomingSpacesSnapshots() {
        viewModelScope.launch(Dispatchers.IO) {
            syncManager.incomingSpacesSnapshots.collect { snapshot ->
                val snapshotKey = "${snapshot.updatedAtMs}:${snapshot.spaces.hashCode()}"
                if (snapshotKey == lastAppliedSnapshotKey || snapshot.updatedAtMs < lastAppliedSnapshotUpdatedAtMs) {
                    return@collect
                }
                lastAppliedSnapshotKey = snapshotKey
                lastAppliedSnapshotUpdatedAtMs = snapshot.updatedAtMs

                val mergedPublishedModels = database.withTransaction {
                    val existingSpacesById = database.spaceDao().getAllSpacesOnce().associateBy { it.id }
                    val existingBookmarksById = database.bookmarkDao().getAllBookmarksOnce().associateBy { it.id }

                    val spaceEntities = snapshot.spaces.mapIndexed { idx, space ->
                        val existing = existingSpacesById[space.id]
                        val defaultHex = existing?.ambientHex ?: when (space.id.lowercase()) {
                            "personal" -> "#F4725E"
                            "work" -> "#94A3B8"
                            "reading" -> "#4ADE80"
                            else -> "#94A3B8"
                        }
                        SpaceEntity(
                            id = space.id,
                            name = space.label,
                            ambientHex = defaultHex,
                            sortOrder = idx,
                            updatedAtEpochMs = maxOf(snapshot.updatedAtMs, existing?.updatedAtEpochMs ?: 0L),
                            autoTidyEnabled = existing?.autoTidyEnabled ?: true,
                        )
                    }
                    val bookmarkEntities = snapshot.spaces.flatMap { space ->
                        space.bookmarks.mapIndexed { bmIdx, bm ->
                            val existing = existingBookmarksById[bm.id]
                            BookmarkEntity(
                                id = bm.id,
                                spaceId = space.id,
                                parentFolderId = existing?.parentFolderId,
                                isFolder = false,
                                isPinnedSquircle = bm.pinned == true,
                                shortCode = existing?.shortCode ?: bm.title.take(2).uppercase(),
                                title = bm.title,
                                subtitle = existing?.subtitle,
                                url = bm.url,
                                sortOrder = bmIdx,
                                createdAtEpochMs = existing?.createdAtEpochMs ?: bm.addedAtMs,
                                updatedAtEpochMs = maxOf(snapshot.updatedAtMs, existing?.updatedAtEpochMs ?: 0L),
                            )
                        }
                    }
                    if (spaceEntities.isNotEmpty()) {
                        database.spaceDao().upsertAll(spaceEntities)
                    }
                    if (bookmarkEntities.isNotEmpty()) {
                        database.bookmarkDao().upsertAll(bookmarkEntities)
                    }

                    val allSpacesAfter = database.spaceDao().getAllSpacesOnce()
                    val allBookmarksAfter = database.bookmarkDao().getAllBookmarksOnce()
                    buildSpaceSyncModels(allSpacesAfter, allBookmarksAfter)
                }
                // Structural echo suppression: prevents bouncing the inbound snapshot back without dropping user edits
                lastPublishedSpacesModels = mergedPublishedModels
            }
        }
    }

    /**
     * Broadcasts non-private active Android tabs to paired Desktop peers when connected (`P1-10`).
     * Private Aperture (`◎`) tabs are strictly excluded.
     */
    private fun observeOutboundPresenceTabs() {
        viewModelScope.launch(Dispatchers.IO) {
            combine(
                syncManager.state.map { it.status }.distinctUntilChanged(),
                database.tabMetadataDao().observeAllActiveTabs(),
                _selectedTabId,
            ) { status, activeTabs, currentSelectedId ->
                Triple(status, activeTabs, currentSelectedId)
            }
                .debounce(600L)
                .collect { (status, activeTabs, currentSelectedId) ->
                    if (status != SyncConnectionStatus.CONNECTED) return@collect
                    val presenceItems = activeTabs.take(24).map { tab ->
                        PresenceTabItem(
                            id = tab.id,
                            url = tab.url,
                            title = tab.title.ifBlank { tab.domain.ifBlank { tab.url } },
                            spaceId = tab.spaceId,
                            active = tab.id == currentSelectedId,
                            lastActiveMs = tab.lastActiveEpochMs,
                        )
                    }
                    syncManager.publishPresenceTabs(presenceItems)
                }
        }
    }

    /**
     * Broadcasts updated Spaces & Bookmarks snapshots over E2EE relay when connected (`P1-10`).
     */
    private fun observeOutboundSpacesSnapshots() {
        viewModelScope.launch(Dispatchers.IO) {
            combine(
                syncManager.state.map { it.status }.distinctUntilChanged(),
                database.spaceDao().observeSpaces(),
                database.bookmarkDao().observeAllBookmarks(),
            ) { status, spaces, bookmarks ->
                Triple(status, spaces, bookmarks)
            }
                .debounce(800L)
                .collect { (status, spaces, bookmarks) ->
                    if (status != SyncConnectionStatus.CONNECTED || spaces.isEmpty()) return@collect
                    val models = buildSpaceSyncModels(spaces, bookmarks)
                    if (models != lastPublishedSpacesModels) {
                        if (syncManager.publishSpacesSnapshot(models)) {
                            lastPublishedSpacesModels = models
                        }
                    }
                }
        }
    }

    private fun buildSpaceSyncModels(
        spaces: List<SpaceEntity>,
        bookmarks: List<BookmarkEntity>,
    ): List<SpaceSyncModel> {
        val bySpace = bookmarks
            .filter { !it.isFolder && !it.url.isNullOrBlank() }
            .groupBy { it.spaceId }
        return spaces.map { sp ->
            val items = bySpace[sp.id].orEmpty().map { bm ->
                SpaceBookmarkItem(
                    id = bm.id,
                    title = bm.title,
                    url = bm.url.orEmpty(),
                    pinned = bm.isPinnedSquircle,
                    addedAtMs = bm.createdAtEpochMs,
                )
            }
            SpaceSyncModel(
                id = sp.id,
                label = sp.name,
                bookmarks = items,
            )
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
        _overlaySheet.value = sheet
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
    }

    fun openTabSwitcher() {
        hydrateDiskCachedThumbnailsIfNeeded()
        val currentSelId = _selectedTabId.value
        getSession(currentSelId)?.setElementZapperActive(false)
        capturePreviewForTab(currentSelId)
        _pendingNewTabInSearch.value = false
        _overlaySheet.value = ActiveOverlaySheet.TabSwitcher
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
            capturePreviewForTabIfStale(_selectedTabId.value, minIntervalMs = 5_000L)
        } else {
            connectivityObserver?.startObserving()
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
        _overlaySheet.value = ActiveOverlaySheet.None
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
            browserEngine.trimMemory()
        }
        val targetCap = when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> 1
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> 2
            level >= TRIM_MEMORY_LEGACY_RUNNING_LOW -> 2
            else -> MAX_LIVE_WEBVIEW_SESSIONS
        }
        hibernateExcessBackgroundSessions(
            keepTabId = _selectedTabId.value,
            maxLiveCount = targetCap,
        )
        if (level >= TRIM_MEMORY_LEGACY_RUNNING_LOW) {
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
        browserEngine.setGlobalTimersPaused(paused = !appInForeground && !hasPlayingMedia)
    }

    private fun hibernateExcessBackgroundSessions(
        keepTabId: String?,
        maxLiveCount: Int = MAX_LIVE_WEBVIEW_SESSIONS,
    ) {
        val toHibernate = mutableListOf<Pair<String, EngineSession>>()
        synchronized(sessionLock) {
            if (sessionMap.size <= maxLiveCount) return
            val iter = sessionMap.entries.iterator()
            while (iter.hasNext() && sessionMap.size > maxLiveCount) {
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
                    hibernatedStates[tabId] = savedState
                }
            } else {
                hibernatedStates.remove(tabId)
            }
            autoReloadJobs.remove(tabId)?.cancel()
            sessionJobs.remove(tabId)?.cancel()
            FocalMediaBridge.clearIfOwnedBy(tabId)
            session.dispose()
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

    fun capturePreviewForTab(tabId: String?) {
        if (tabId.isNullOrBlank()) return
        val session = getSession(tabId) ?: return
        // Never overwrite valid tab thumbnails with a network error screen
        if (session.state.value.loadError != null) return
        lastPreviewCapturedAtMs[tabId] = monotonicClockMs()
        session.capturePreviewBitmap(maxWidthPx = 540) { bmp ->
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
        }
    }

    fun dismissTabSwitcher(activeSpaceTabs: List<TabMetadataEntity>) {
        if (_isPrivateAperture.value) {
            val currentPriv = _privateTabs.value
            val selId = _selectedTabId.value
            val validSelection = selId != null && currentPriv.any { it.id == selId }
            if (!validSelection) {
                val firstPriv = currentPriv.firstOrNull()
                activateTab(firstPriv?.id, activeSpaceTabs, dismissOverlay = true)
                return
            } else if (getSession(selId) == null) {
                // Wake hibernated / unloaded selected private tab instead of dismissing to blank canvas (P0-4)
                activateTab(selId, activeSpaceTabs, dismissOverlay = true)
                return
            }
        } else {
            val selId = _selectedTabId.value
            val validSelection = selId != null && activeSpaceTabs.any { it.id == selId }
            if (!validSelection) {
                val firstInSpace = activeSpaceTabs.firstOrNull()
                activateTab(firstInSpace?.id, activeSpaceTabs, dismissOverlay = true)
                return
            } else if (getSession(selId) == null) {
                // Wake hibernated / cold-restored selected regular tab instead of dismissing to blank canvas (P0-4)
                activateTab(selId, activeSpaceTabs, dismissOverlay = true)
                return
            }
        }
        _overlaySheet.value = ActiveOverlaySheet.None
    }

    fun openSearchSheet(forNewTab: Boolean = false, privateMode: Boolean? = null) {
        _pendingNewTabInSearch.value = forNewTab
        if (privateMode != null) {
            updatePrivateApertureState(privateMode)
        }
        _overlaySheet.value = ActiveOverlaySheet.Search
    }

    fun setPrivateAperture(enabled: Boolean) {
        updatePrivateApertureState(enabled)
    }

    fun selectSpace(spaceId: String) {
        updatePrivateApertureState(false)
        _activeSpaceId.value = spaceId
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

    /** Restores a single tidied tab back into its Space with a fresh 24-hour activity timestamp. */
    fun restoreArchivedTab(tabId: String) {
        if (tabId.isBlank()) return
        val now = System.currentTimeMillis()
        viewModelScope.launch(tabDbDispatcher) {
            database.tabMetadataDao().restoreArchivedTab(
                tabId = tabId,
                nowEpochMs = now,
            )
        }
    }

    /** Permanently deletes a single tidied tab from the 30-day archive without touching active tabs. */
    fun deleteArchivedTab(tabId: String) {
        if (tabId.isBlank()) return
        removePreviewBitmap(tabId)
        viewModelScope.launch(tabDbDispatcher) {
            val deleted = database.tabMetadataDao().deleteArchivedTab(tabId)
            if (deleted > 0) {
                thumbnailDiskCache?.delete(tabId)
            }
        }
    }

    /** Permanently clears all tidied (archived) tabs immediately without waiting for 30-day expiry. */
    fun clearAllArchivedTabs() {
        viewModelScope.launch(tabDbDispatcher) {
            val archivedIds = database.tabMetadataDao().getArchivedTabIdsOnce()
            if (archivedIds.isEmpty()) return@launch
            database.tabMetadataDao().deleteAllArchivedTabs()
            for (archivedId in archivedIds) {
                removePreviewBitmap(archivedId)
                thumbnailDiskCache?.delete(archivedId)
            }
        }
    }

    /**
     * Stages an incoming `focal-pair://` URI for explicit SAS & relay host user confirmation (`P0-6`).
     * Never auto-joins on deep-link Intent receipt or URL bar paste.
     */
    fun stageIncomingPairingUri(rawUri: String) {
        val trimmed = rawUri.trim()
        val result = runCatching { FocalSyncCrypto.previewPairingUri(trimmed) }
        _pendingPairingRequest.value = result.fold(
            onSuccess = { preview ->
                PendingPairingRequest(rawUri = trimmed, preview = preview)
            },
            onFailure = { err ->
                PendingPairingRequest(
                    rawUri = trimmed,
                    preview = null,
                    errorMessage = err.message ?: "Invalid or insecure pairing URI",
                )
            },
        )
    }

    fun confirmPendingPairing() {
        val preview = _pendingPairingRequest.value?.preview ?: run {
            _pendingPairingRequest.value = null
            return
        }
        _pendingPairingRequest.value = null
        runCatching {
            syncManager.joinFromPairingUri(preview.normalizedUri, connectRelay = true)
        }
        _overlaySheet.value = ActiveOverlaySheet.Bookmarks
    }

    fun dismissPendingPairing() {
        _pendingPairingRequest.value = null
    }

    fun startBootstrapPairing() {
        syncManager.bootstrapPairingSession(connectRelay = true)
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
    ) {
        _pendingNewTabInSearch.value = false
        val trimmedUrl = url.trim()
        if (trimmedUrl.startsWith("focal-pair://", ignoreCase = true)) {
            stageIncomingPairingUri(trimmedUrl)
            return
        }

        val now = System.currentTimeMillis()
        val currentSpace = _activeSpaceId.value
        val currentSelId = _selectedTabId.value
        val currentSelSession = getSession(currentSelId)

        val reuseCurrentTab = !openInBackground &&
            !forceNewTab &&
            currentSelId != null &&
            currentSelSession != null &&
            currentSelSession.isPrivate == privateMode

        val tabId = if (reuseCurrentTab) {
            currentSelSession?.setElementZapperActive(false)
            currentSelId!!
        } else {
            if (!openInBackground && currentSelId != null) {
                currentSelSession?.setElementZapperActive(false)
                capturePreviewForTab(currentSelId)
            }
            UUID.randomUUID().toString()
        }

        closedTabIds.remove(tabId)
        autoReloadJobs.remove(tabId)?.cancel()
        autoReloadPolicy.onLoadSucceeded(tabId)

        val session = getOrCreateRegisteredSession(
            tabId = tabId,
            isPrivate = privateMode,
            spaceId = currentSpace,
            createdAtEpochMs = now,
        )
        hibernatedStates.remove(tabId)
        session.loadUrl(trimmedUrl)

        if (!openInBackground) {
            _selectedTabId.value = tabId
            updatePrivateApertureState(privateMode)
            _overlaySheet.value = ActiveOverlaySheet.None
            FocalMediaBridge.onSelectedTabChanged(tabId)
            syncForegroundSession(tabId)
            hibernateExcessBackgroundSessions(keepTabId = tabId)
            refreshActiveAutoReloadUiState()
        } else {
            session.setForegroundActive(false)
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
                if (closedTabIds.contains(tabId)) return@launch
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
                _overlaySheet.value = ActiveOverlaySheet.None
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
            )
            if (!alreadyLive) {
                val savedBundle = hibernatedStates.remove(tabId)
                val restored = savedBundle != null && session.restoreNavigationState(savedBundle)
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
                _overlaySheet.value = ActiveOverlaySheet.None
            }
            FocalMediaBridge.onSelectedTabChanged(tabId)
            syncForegroundSession(tabId)
            hibernateExcessBackgroundSessions(keepTabId = tabId)
            triggerLazyRecoveryOnFocus(tabId)
            return
        }

        val meta = candidateRegularTabs.firstOrNull { it.id == tabId }
        if (meta != null) {
            closedTabIds.remove(meta.id)
            persistedNonPrivateTabIds.add(meta.id)
            val alreadyLive = getSession(meta.id) != null
            val session = getOrCreateRegisteredSession(
                tabId = meta.id,
                isPrivate = false,
                spaceId = meta.spaceId,
                createdAtEpochMs = meta.createdAtEpochMs,
            )
            if (!alreadyLive) {
                val savedBundle = hibernatedStates.remove(meta.id)
                val restored = savedBundle != null && session.restoreNavigationState(savedBundle)
                if (!restored) {
                    session.loadUrl(meta.url)
                }
            }
            _activeSpaceId.value = meta.spaceId
            _selectedTabId.value = meta.id
            updatePrivateApertureState(false)
            if (dismissOverlay) {
                _overlaySheet.value = ActiveOverlaySheet.None
            }
            FocalMediaBridge.onSelectedTabChanged(meta.id)
            syncForegroundSession(meta.id)
            hibernateExcessBackgroundSessions(keepTabId = meta.id)
            triggerLazyRecoveryOnFocus(meta.id)
            viewModelScope.launch(tabDbDispatcher) {
                if (closedTabIds.contains(meta.id)) return@launch
                database.tabMetadataDao().touchTab(meta.id, now)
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
                _overlaySheet.value = ActiveOverlaySheet.None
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
            if (activeSpaceTabs.size <= 1) return
            val currentIdx = activeSpaceTabs.indexOfFirst { it.id == _selectedTabId.value }.coerceAtLeast(0)
            val nextMeta = activeSpaceTabs[(currentIdx + delta).mod(activeSpaceTabs.size)]
            selectTab(nextMeta.id, activeSpaceTabs, captureOutgoingPreview = false)
        }
    }

    fun closeTab(tabId: String, activeSpaceTabs: List<TabMetadataEntity>) {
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
        if (!isClosingPrivate && snapshotUrl != null) {
            val now = System.currentTimeMillis()
            val baseMeta = existingRegularMeta
            val snapshotDomain = liveState?.domain?.takeIf { it.isNotBlank() }
                ?: baseMeta?.domain?.takeIf { it.isNotBlank() }
                ?: extractCleanDomain(snapshotUrl)
            val snapshotTitle = liveState?.title?.takeIf { it.isNotBlank() }
                ?: baseMeta?.title?.takeIf { it.isNotBlank() }
                ?: snapshotDomain.ifBlank { snapshotUrl }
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
                ),
            )
        }

        closedTabIds.add(tabId)
        autoReloadJobs.remove(tabId)?.cancel()
        autoReloadPolicy.onTabClosed(tabId)
        lastRendererCrashAtMs.remove(tabId)
        sessionJobs.remove(tabId)?.cancel()
        tabSpaceIds.remove(tabId)
        hibernatedStates.remove(tabId)
        val disposedSession = removeSessionInternal(tabId)
        disposedSession?.dispose()
        removePreviewBitmap(tabId)
        FocalMediaBridge.clearIfOwnedBy(tabId)

        val wasPrivate = removePrivateTabInMemory(tabId) || disposedSession?.isPrivate == true
        if (wasPrivate) {
            val remainingPrivate = _privateTabs.value
            if (remainingPrivate.isEmpty()) {
                browserEngine.clearEphemeralData()
            }
            if (_selectedTabId.value == tabId) {
                val nextId = remainingPrivate.firstOrNull()?.id
                activateTab(nextId, activeSpaceTabs, dismissOverlay = false)
            }
        } else {
            persistedNonPrivateTabIds.remove(tabId)
            viewModelScope.launch(tabDbDispatcher) {
                database.tabMetadataDao().deleteTab(tabId)
                thumbnailDiskCache?.delete(tabId)
            }
            if (_selectedTabId.value == tabId) {
                val remainingRegular = activeSpaceTabs.filter { it.id != tabId }
                val nextId = remainingRegular.firstOrNull()?.id
                activateTab(nextId, remainingRegular, dismissOverlay = false)
            }
        }
    }

    private fun setLastClosedTabWithExpiry(record: ClosedTabRecord) {
        lastClosedTabDismissJob?.cancel()
        _lastClosedTab.value = record
        lastClosedTabDismissJob = viewModelScope.launch {
            delay(UNDO_CLOSE_TAB_TIMEOUT_MS)
            if (_lastClosedTab.value === record) {
                _lastClosedTab.value = null
            }
        }
    }

    fun undoCloseTab() {
        val record = _lastClosedTab.value ?: return
        lastClosedTabDismissJob?.cancel()
        _lastClosedTab.value = null
        val meta = record.meta
        val now = System.currentTimeMillis()
        closedTabIds.remove(meta.id)
        val session = getOrCreateRegisteredSession(
            tabId = meta.id,
            isPrivate = record.isPrivate,
            spaceId = meta.spaceId,
            createdAtEpochMs = meta.createdAtEpochMs,
        )
        session.loadUrl(meta.url)

        if (record.isPrivate) {
            upsertPrivateTabInMemory(
                tabId = meta.id,
                spaceId = meta.spaceId,
                url = meta.url,
                domain = meta.domain,
                title = meta.title,
                nowEpochMs = now,
                hasUnsentFormDraft = meta.hasUnsentFormDraft,
                blockedTrackersCount = meta.blockedTrackersCount,
            )
            updatePrivateApertureState(true)
        } else {
            persistedNonPrivateTabIds.add(meta.id)
            _activeSpaceId.value = meta.spaceId
            updatePrivateApertureState(false)
            viewModelScope.launch(tabDbDispatcher) {
                if (closedTabIds.contains(meta.id)) return@launch
                database.tabMetadataDao().upsertTab(
                    meta.copy(
                        lastActiveEpochMs = now,
                        isArchived = false,
                        archivedAtEpochMs = null,
                    ),
                )
            }
        }
        _selectedTabId.value = meta.id
        FocalMediaBridge.onSelectedTabChanged(meta.id)
        syncForegroundSession(meta.id)
        hibernateExcessBackgroundSessions(keepTabId = meta.id)
        refreshActiveAutoReloadUiState()
    }

    fun dismissUndoCloseTab() {
        lastClosedTabDismissJob?.cancel()
        _lastClosedTab.value = null
    }

    fun setGlobalPrivacyControl(enabled: Boolean) {
        globalPrivacyControlEnabled = enabled
        val sessions = synchronized(sessionLock) { sessionMap.values.toList() }
        for (session in sessions) {
            session.setGlobalPrivacyControl(enabled)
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
     * Wipes local browsing history, disk-cached tab thumbnails, cached favicons, WebView
     * cookies/site storage, and Private Aperture ephemeral data.
     */
    fun clearBrowsingData(context: Context) {
        lastClosedTabDismissJob?.cancel()
        _lastClosedTab.value = null
        hibernatedStates.clear()
        lastPreviewCapturedAtMs.clear()
        synchronized(previewLock) {
            previewMap.clear()
            _tabPreviews.value = emptyMap()
        }
        browserEngine.clearEphemeralData()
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
        if (targetSpaceId.isBlank() || _isPrivateAperture.value) return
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
            if (closedTabIds.contains(tabId)) return@launch
            database.tabMetadataDao().moveTabToSpace(
                tabId = tabId,
                targetSpaceId = targetSpaceId,
                nowEpochMs = now,
            )
        }
        // Preserve `_selectedTabId` on the moved tab so tapping "View" or returning from
        // Bookmarks/Back lands on the tab the user just organized instead of an unseen old tab.
    }

    fun closeAllPrivateTabs(fallbackRegularTabs: List<TabMetadataEntity>) {
        if (_lastClosedTab.value?.isPrivate == true) {
            lastClosedTabDismissJob?.cancel()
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
            lastRendererCrashAtMs.remove(id)
            sessionJobs.remove(id)?.cancel()
            tabSpaceIds.remove(id)
            hibernatedStates.remove(id)
            removeSessionInternal(id)?.dispose()
            removePreviewBitmap(id)
            FocalMediaBridge.clearIfOwnedBy(id)
        }
        synchronized(privateTabLock) {
            privateTabMap.clear()
            _privateTabs.value = persistentListOf()
        }
        browserEngine.clearEphemeralData()

        updatePrivateApertureState(false)
        val fallbackId = fallbackRegularTabs.firstOrNull()?.id
        activateTab(
            tabId = fallbackId,
            candidateRegularTabs = fallbackRegularTabs,
            dismissOverlay = true,
        )
    }

    // --- ViewModel-hosted In-App Updater Lifecycle (P1-5) ---

    private fun FocalReleaseInfo.toAvailableState(): UpdateBannerState.Available =
        UpdateBannerState.Available(
            tagName = tagName,
            releaseName = releaseName,
            notes = notes,
            sizeBytes = apkAsset?.sizeBytes ?: 0L,
            isDownloading = false,
        )

    fun startInAppUpdate(context: Context) {
        val appContext = context.applicationContext
        val release = availableReleaseInfo ?: return
        val existingApk = verifiedUpdateApk
        if (existingApk != null && existingApk.isFile) {
            commitVerifiedUpdateApk(appContext, existingApk, release)
            return
        }
        updateDownloadJob?.cancel()
        val totalHint = release.apkAsset?.sizeBytes ?: 0L
        _updateBannerState.value = UpdateBannerState.Downloading(
            tagName = release.tagName,
            progress = 0f,
            downloadedBytes = 0L,
            totalBytes = totalHint,
        )
        lateinit var currentJob: Job
        currentJob = viewModelScope.launch {
            try {
                val verified = FocalReleaseUpdater.downloadAndVerifyApk(
                    context = appContext,
                    release = release,
                    onProgress = { downloaded, total ->
                        if (updateDownloadJob !== currentJob) return@downloadAndVerifyApk
                        val safeTotal = total.coerceAtLeast(0L)
                        val fraction = if (safeTotal > 0L) {
                            (downloaded.toFloat() / safeTotal.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        if (_updateBannerState.value is UpdateBannerState.Downloading) {
                            _updateBannerState.value = UpdateBannerState.Downloading(
                                tagName = release.tagName,
                                progress = fraction,
                                downloadedBytes = downloaded,
                                totalBytes = safeTotal,
                            )
                        }
                    },
                    onVerifying = {
                        if (updateDownloadJob === currentJob && _updateBannerState.value is UpdateBannerState.Downloading) {
                            _updateBannerState.value = UpdateBannerState.Verifying(release.tagName)
                        }
                    },
                )
                if (updateDownloadJob !== currentJob) return@launch
                when (verified) {
                    is VerifiedApkResult.Ready -> {
                        verifiedUpdateApk = verified.apkFile
                        verifiedUpdateSha256 = verified.sha256
                        commitVerifiedUpdateApk(appContext, verified.apkFile, release)
                    }
                    is VerifiedApkResult.Failed -> {
                        verifiedUpdateApk = null
                        verifiedUpdateSha256 = null
                        _updateBannerState.value = UpdateBannerState.Error(verified.message)
                    }
                }
            } catch (ce: CancellationException) {
                if (updateDownloadJob === currentJob) {
                    _updateBannerState.value = availableReleaseInfo?.toAvailableState() ?: UpdateBannerState.Idle
                }
                throw ce
            } finally {
                if (updateDownloadJob === currentJob) {
                    updateDownloadJob = null
                }
            }
        }
        updateDownloadJob = currentJob
    }

    private fun commitVerifiedUpdateApk(
        context: Context,
        apkFile: File,
        release: FocalReleaseInfo,
    ) {
        if (!FocalReleaseUpdater.canInstallPackages(context)) {
            _updateBannerState.value = UpdateBannerState.PermissionRequired(release.tagName)
        } else {
            _updateBannerState.value = UpdateBannerState.Installing(release.tagName)
            val expectedSha = verifiedUpdateSha256
            viewModelScope.launch {
                val result = FocalReleaseUpdater.commitPackageInstallerSession(
                    context = context,
                    apkFile = apkFile,
                    expectedSha256 = expectedSha,
                )
                result.onFailure { err ->
                    _updateBannerState.value = UpdateBannerState.Error(
                        err.message ?: "Unable to start in-app update installer",
                    )
                }
            }
        }
    }

    fun onInstallPermissionResult(context: Context) {
        val release = availableReleaseInfo ?: return
        val apkFile = verifiedUpdateApk
        if (FocalReleaseUpdater.canInstallPackages(context) && apkFile != null && apkFile.isFile) {
            commitVerifiedUpdateApk(context.applicationContext, apkFile, release)
        } else if (apkFile != null && apkFile.isFile) {
            _updateBannerState.value = UpdateBannerState.PermissionRequired(release.tagName)
        }
    }

    fun cancelInAppUpdate() {
        val jobToCancel = updateDownloadJob
        updateDownloadJob = null
        jobToCancel?.cancel()
        _updateBannerState.value = availableReleaseInfo?.toAvailableState() ?: UpdateBannerState.Idle
    }

    fun dismissUpdateBannerToAvailable() {
        if (_updateBannerState.value is UpdateBannerState.PermissionRequired) {
            _updateBannerState.value = availableReleaseInfo?.toAvailableState() ?: UpdateBannerState.Idle
        }
    }

    fun runManualUpdateCheck(context: Context, updateCheckStore: FocalUpdateCheckStore) {
        val appContext = context.applicationContext
        val prevJob = updateDownloadJob
        updateDownloadJob = null
        prevJob?.cancel()
        _updateBannerState.value = UpdateBannerState.Checking
        viewModelScope.launch {
            when (val result = FocalReleaseUpdater.checkLatestRelease(appContext)) {
                is ReleaseCheckResult.UpToDate -> {
                    updateCheckStore.recordCheckTimestamp(System.currentTimeMillis())
                    availableReleaseInfo = null
                    verifiedUpdateApk = null
                    verifiedUpdateSha256 = null
                    _updateBannerState.value = UpdateBannerState.UpToDate(result.currentVersion)
                }
                is ReleaseCheckResult.UpdateAvailable -> {
                    updateCheckStore.recordCheckTimestamp(System.currentTimeMillis())
                    if (availableReleaseInfo?.tagName != result.release.tagName) {
                        verifiedUpdateApk = null
                        verifiedUpdateSha256 = null
                    }
                    availableReleaseInfo = result.release
                    _updateBannerState.value = result.release.toAvailableState()
                }
                is ReleaseCheckResult.Failed -> {
                    _updateBannerState.value = UpdateBannerState.Error(result.message)
                }
            }
        }
    }

    fun runAutoUpdateCheckIfDue(
        context: Context,
        updateCheckStore: FocalUpdateCheckStore,
        autoCheckEnabled: Boolean,
    ) {
        if (!autoCheckEnabled || _isPrivateAperture.value) return
        val appContext = context.applicationContext
        val nowMs = System.currentTimeMillis()
        if (!FocalReleaseVersionMath.shouldAutoCheck(
                autoCheckEnabled = autoCheckEnabled,
                isPrivateAperture = _isPrivateAperture.value,
                lastCheckedEpochMs = updateCheckStore.readLastCheckEpochMs(),
                nowEpochMs = nowMs,
            )
        ) {
            return
        }
        val activeState = _updateBannerState.value
        if (activeState is UpdateBannerState.Downloading ||
            activeState is UpdateBannerState.Verifying ||
            activeState is UpdateBannerState.Installing
        ) {
            return
        }
        viewModelScope.launch {
            when (val result = FocalReleaseUpdater.checkLatestRelease(appContext)) {
                is ReleaseCheckResult.UpToDate -> {
                    updateCheckStore.recordCheckTimestamp(System.currentTimeMillis())
                    FocalReleaseUpdater.cleanupCachedUpdates(appContext)
                }
                is ReleaseCheckResult.UpdateAvailable -> {
                    updateCheckStore.recordCheckTimestamp(System.currentTimeMillis())
                    availableReleaseInfo = result.release
                    val curr = _updateBannerState.value
                    if (curr == UpdateBannerState.Idle || curr is UpdateBannerState.UpToDate) {
                        _updateBannerState.value = result.release.toAvailableState()
                    }
                }
                is ReleaseCheckResult.Failed -> Unit
            }
        }
    }

    fun onInstallStatusEvent(context: Context, event: FocalInstallEvent) {
        when (event) {
            FocalInstallEvent.Success -> {
                verifiedUpdateApk = null
                verifiedUpdateSha256 = null
                availableReleaseInfo = null
                _updateBannerState.value = UpdateBannerState.UpToDate(
                    FocalReleaseUpdater.currentAppVersionName(context),
                )
            }
            FocalInstallEvent.Cancelled -> {
                _updateBannerState.value = availableReleaseInfo?.toAvailableState() ?: UpdateBannerState.Idle
            }
            is FocalInstallEvent.Failed -> {
                _updateBannerState.value = UpdateBannerState.Error(event.message)
            }
            is FocalInstallEvent.PendingUserAction -> Unit
        }
    }

    fun reportUpdateError(message: String) {
        _updateBannerState.value = UpdateBannerState.Error(message)
    }

    // --- Session Registry & Observers ---

    private fun getOrCreateRegisteredSession(
        tabId: String,
        isPrivate: Boolean,
        spaceId: String,
        createdAtEpochMs: Long,
    ): EngineSession {
        synchronized(sessionLock) {
            sessionMap[tabId]?.let { return it }
            val created = browserEngine.createSession(isPrivate = isPrivate, spaceId = spaceId)
            created.setGlobalPrivacyControl(globalPrivacyControlEnabled)
            sessionMap[tabId] = created
            tabSpaceIds[tabId] = spaceId
            _liveSessions.value = LinkedHashMap(sessionMap)
            sessionJobs[tabId] = observeRegisteredSession(
                fixedTabId = tabId,
                session = created,
                fixedSpaceId = spaceId,
                fixedCreatedAtMs = createdAtEpochMs,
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

                        else -> Unit
                    }
                }
            }

            if (session.isPrivate) {
                // 3a. Private Aperture metadata stays strictly in RAM (P0-3)
                launch {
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
                            if (closedTabIds.contains(fixedTabId)) return@collect
                            upsertPrivateTabInMemory(
                                tabId = fixedTabId,
                                spaceId = tabSpaceIds[fixedTabId] ?: fixedSpaceId,
                                url = proj.url,
                                domain = proj.domain,
                                title = proj.title.ifBlank { proj.domain.ifBlank { proj.url } },
                                nowEpochMs = System.currentTimeMillis(),
                                hasUnsentFormDraft = proj.hasUnsentFormDraft,
                                blockedTrackersCount = proj.blockedTrackersCount,
                            )
                        }
                }
            } else {
                // 3b. Immediate dirty-form guard sync serialized on tabDbDispatcher
                launch(tabDbDispatcher) {
                    session.state
                        .map { it.hasUnsentFormDraft }
                        .distinctUntilChanged()
                        .drop(1)
                        .collect { dirty ->
                            if (!closedTabIds.contains(fixedTabId) && persistedNonPrivateTabIds.contains(fixedTabId)) {
                                database.tabMetadataDao().updateUnsentFormDraft(fixedTabId, dirty)
                            }
                        }
                }

                // 3c. Serialized debounced Room upsert bound to fixedTabId (cannot resurrect closed tabs, P0-3)
                launch(tabDbDispatcher) {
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
                            if (closedTabIds.contains(fixedTabId)) return@collect
                            persistedNonPrivateTabIds.add(fixedTabId)
                            database.tabMetadataDao().upsertTab(
                                TabMetadataEntity(
                                    id = fixedTabId,
                                    spaceId = tabSpaceIds[fixedTabId] ?: fixedSpaceId,
                                    url = proj.url,
                                    domain = proj.domain,
                                    title = proj.title.ifBlank { proj.domain.ifBlank { proj.url } },
                                    lastActiveEpochMs = System.currentTimeMillis(),
                                    createdAtEpochMs = fixedCreatedAtMs,
                                    hasUnsentFormDraft = proj.hasUnsentFormDraft,
                                    blockedTrackersCount = proj.blockedTrackersCount,
                                ),
                            )
                        }
                }
            }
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
    }

    private fun removePrivateTabInMemory(tabId: String): Boolean {
        return synchronized(privateTabLock) {
            val removed = privateTabMap.remove(tabId) != null
            if (removed) {
                _privateTabs.value = privateTabMap.values
                    .sortedByDescending { it.lastActiveEpochMs }
                    .toImmutableList()
            }
            removed
        }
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

    private fun extractCleanDomain(url: String): String {
        return runCatching {
            Uri.parse(url).host?.removePrefix("www.").orEmpty()
        }.getOrDefault("")
    }

    override fun onCleared() {
        connectivityObserver?.stopObserving()
        cancelAllAutoReloadJobs()
        lastClosedTabDismissJob?.cancel()
        updateDownloadJob?.cancel()
        for ((_, job) in sessionJobs) {
            job.cancel()
        }
        sessionJobs.clear()
        tabSpaceIds.clear()
        hibernatedStates.clear()
        lastPreviewCapturedAtMs.clear()
        lastRendererCrashAtMs.clear()

        synchronized(previewLock) {
            previewMap.clear()
            _tabPreviews.value = emptyMap()
        }

        val hadPrivateTabs = synchronized(privateTabLock) { privateTabMap.isNotEmpty() }
        browserEngine.setGlobalTimersPaused(paused = false)
        val sessionsToDispose = synchronized(sessionLock) {
            val all = sessionMap.values.toList()
            sessionMap.clear()
            _liveSessions.value = emptyMap()
            all
        }
        for (session in sessionsToDispose) {
            session.dispose()
        }
        if (hadPrivateTabs) {
            browserEngine.clearEphemeralData()
        }
        FocalMediaBridge.clearMediaHandlers()
        FocalMediaBridge.clearAll()
        FocalMediaBridge.releaseServiceConnection()
        super.onCleared()
    }

    companion object {
        private const val MAX_CACHED_TAB_PREVIEWS = 16
        private const val MAX_LIVE_WEBVIEW_SESSIONS = 4
        private const val UNDO_CLOSE_TAB_TIMEOUT_MS = 4_500L
        private const val RENDERER_CRASH_LOOP_WINDOW_MS = 60_000L
        const val PAGE_LOADED_PREVIEW_THROTTLE_MS = 15_000L
        // Numeric equivalents of legacy pre-API 34 foreground trim constants so API 29–33 devices
        // still reclaim background sessions & bitmap caches without compileSdk 35 deprecation warnings.
        internal const val TRIM_MEMORY_LEGACY_RUNNING_MODERATE = 5
        internal const val TRIM_MEMORY_LEGACY_RUNNING_LOW = 10

        fun factory(app: FocalApplication): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return BrowserSessionViewModel(
                        browserEngine = app.browserEngine,
                        database = app.database,
                        syncManager = app.syncManager,
                        thumbnailDiskCache = TabThumbnailDiskCache(app),
                        connectivityObserver = AndroidNetworkConnectivityMonitor(app),
                    ) as T
                }
            }
    }
}
