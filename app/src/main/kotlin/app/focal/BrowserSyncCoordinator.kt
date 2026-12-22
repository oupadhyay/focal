package app.focal

import androidx.room.withTransaction
import app.focal.database.BookmarkEntity
import app.focal.database.FocalDatabase
import app.focal.database.SpaceEntity
import app.focal.design.SpaceAmbientPalette
import app.focal.sync.FocalSyncCrypto
import app.focal.sync.PresenceTabItem
import app.focal.sync.SpaceBookmarkItem
import app.focal.sync.SpaceSyncModel
import app.focal.sync.SyncConnectionStatus
import app.focal.sync.SyncRelaySessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay

/**
 * ViewModel-owned coordinator managing E2EE Spaces/Bookmarks snapshots, Desktop presence tab
 * broadcasting, and SAS-verified pairing confirmation flows.
 */
@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
internal class BrowserSyncCoordinator(
    private val scope: CoroutineScope,
    private val databaseProvider: () -> FocalDatabase,
    private val syncManagerProvider: () -> SyncRelaySessionManager,
    private val selectedTabIdFlow: StateFlow<String?>,
    private val onPairingConfirmed: () -> Unit,
    private val hasPersistedPairing: () -> Boolean = { true },
    private val onPinnedSitesChanged: () -> Unit = {},
) {
    private val database: FocalDatabase
        get() = databaseProvider()

    private val syncManager: SyncRelaySessionManager
        get() = syncManagerProvider()

    private val observingStarted = AtomicBoolean(false)

    private val _pendingPairingRequest = MutableStateFlow<PendingPairingRequest?>(null)
    val pendingPairingRequest: StateFlow<PendingPairingRequest?> = _pendingPairingRequest.asStateFlow()

    @Volatile
    private var lastPublishedSpacesModels: List<SpaceSyncModel>? = null

    @Volatile
    private var lastAppliedSnapshotKey: String? = null

    @Volatile
    private var lastAppliedSnapshotUpdatedAtMs: Long = 0L

    fun startObserving() {
        if (!observingStarted.compareAndSet(false, true)) return
        observeIncomingSpacesSnapshots()
        observeOutboundPresenceTabs()
        observeOutboundSpacesSnapshots()
    }

    fun startObservingIfPairedDeferred(delayMs: Long = 1_200L) {
        scope.launch(Dispatchers.IO) {
            if (delayMs > 0L) delay(delayMs)
            if (hasPersistedPairing()) {
                startObserving()
            }
        }
    }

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
        startObserving()
        runCatching {
            syncManager.joinFromPairingUri(preview.normalizedUri, connectRelay = true)
        }
        onPairingConfirmed()
    }

    fun dismissPendingPairing() {
        _pendingPairingRequest.value = null
    }

    fun startBootstrapPairing() {
        startObserving()
        syncManager.bootstrapPairingSession(connectRelay = true)
    }

    fun setDeviceName(rawName: String): String {
        startObserving()
        return syncManager.setDeviceName(rawName)
    }

    fun setCustomRelayBaseUrl(rawUrl: String?): Result<String> {
        startObserving()
        return syncManager.setCustomRelayBaseUrl(rawUrl)
    }

    fun reconnect(): Boolean {
        startObserving()
        return syncManager.reconnect()
    }

    fun unpair() {
        syncManager.unpair()
    }

    fun dismissIncomingHandoff() {
        syncManager.dismissIncomingHandoff()
    }

    fun sendTabHandoff(
        url: String,
        title: String,
        spaceId: String? = null,
        strippedParams: List<String>? = null,
    ): Boolean {
        startObserving()
        return syncManager.publishTabHandoff(
            url = url,
            title = title,
            spaceId = spaceId,
            strippedParams = strippedParams,
        )
    }

    /**
     * Applies inbound E2EE `SpacesSnapshotEvent` payloads atomically inside a Room transaction,
     * preserving local folder assignments, subtitles, and custom shortCodes while preventing
     * stale Activity-recreation replays and echo loops (`P1-4`).
     */
    private fun observeIncomingSpacesSnapshots() {
        scope.launch(Dispatchers.IO) {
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
                        val remoteHex = SpaceAmbientPalette.normalizeHexOrNull(space.ambientHex)
                        val defaultHex = remoteHex ?: existing?.ambientHex ?: when (space.id.lowercase()) {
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
                if (snapshot.spaces.any { it.bookmarks.isNotEmpty() }) {
                    runCatching { onPinnedSitesChanged() }
                }
            }
        }
    }

    /**
     * Broadcasts non-private active Android tabs to all paired Android & Desktop peers when
     * connected (`P1-10`). Private Aperture (`◎`) tabs are strictly excluded.
     */
    private fun observeOutboundPresenceTabs() {
        scope.launch(Dispatchers.IO) {
            syncManager.state
                .map { it.status to it.deviceName }
                .distinctUntilChanged()
                .flatMapLatest { (status, deviceName) ->
                    if (status != SyncConnectionStatus.CONNECTED) {
                        emptyFlow()
                    } else {
                        combine(
                            database.tabMetadataDao().observeAllActiveTabs(),
                            selectedTabIdFlow,
                        ) { activeTabs, currentSelectedId ->
                            Triple(deviceName, activeTabs, currentSelectedId)
                        }
                    }
                }
                .debounce(600L)
                .catch { err ->
                    if (err !is IllegalStateException ||
                        (database.isOpen && err.message?.contains("closed", ignoreCase = true) != true)
                    ) {
                        throw err
                    }
                }
                .collect { (deviceName, activeTabs, currentSelectedId) ->
                    if (syncManager.state.value.status != SyncConnectionStatus.CONNECTED) return@collect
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
                    syncManager.publishPresenceTabs(
                        tabs = presenceItems,
                        deviceName = deviceName,
                    )
                }
        }
    }

    /**
     * Broadcasts updated Spaces & Bookmarks snapshots over E2EE relay when connected (`P1-10`).
     */
    private fun observeOutboundSpacesSnapshots() {
        scope.launch(Dispatchers.IO) {
            syncManager.state
                .map { it.status }
                .distinctUntilChanged()
                .flatMapLatest { status ->
                    if (status != SyncConnectionStatus.CONNECTED) {
                        emptyFlow()
                    } else {
                        combine(
                            database.spaceDao().observeSpaces(),
                            database.bookmarkDao().observeAllBookmarks(),
                        ) { spaces, bookmarks ->
                            spaces to bookmarks
                        }
                    }
                }
                .debounce(800L)
                .catch { err ->
                    if (err !is IllegalStateException ||
                        (database.isOpen && err.message?.contains("closed", ignoreCase = true) != true)
                    ) {
                        throw err
                    }
                }
                .collect { (spaces, bookmarks) ->
                    if (syncManager.state.value.status != SyncConnectionStatus.CONNECTED || spaces.isEmpty()) return@collect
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
                ambientHex = sp.ambientHex,
            )
        }
    }
}
