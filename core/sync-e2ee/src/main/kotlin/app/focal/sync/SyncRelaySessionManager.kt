package app.focal.sync

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class SyncConnectionStatus {
    UNPAIRED,
    PAIRING_READY,
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
}

data class PeerDevicePresence(
    val senderId: String,
    val deviceName: String,
    val platform: String,
    val tabs: List<PresenceTabItem>,
    val lastUpdatedMs: Long,
) {
    val isDesktop: Boolean
        get() = platform.equals("desktop", ignoreCase = true)
}

data class SyncSessionUiState(
    val status: SyncConnectionStatus = SyncConnectionStatus.UNPAIRED,
    val pairingUri: String? = null,
    val sasVerificationCode: String? = null,
    val roomIdShort: String? = null,
    val deviceName: String = "",
    val relayBaseUrl: String = SyncRelaySessionManager.DEFAULT_RELAY_BASE_URL,
    val isCustomRelay: Boolean = false,
    val peerDeviceName: String? = null,
    val peerDevices: List<PeerDevicePresence> = emptyList(),
    val incomingHandoff: SyncEvent.TabHandoffEvent? = null,
    val desktopPresenceTabs: List<PresenceTabItem> = emptyList(),
    val latestSpacesSnapshot: SyncEvent.SpacesSnapshotEvent? = null,
) {
    val isPaired: Boolean
        get() = status != SyncConnectionStatus.UNPAIRED

    val totalPeerTabsCount: Int
        get() = peerDevices.sumOf { it.tabs.size }
}

@Serializable
data class PersistedSyncSessionState(
    val deviceId: String,
    val secretBase64Url: String? = null,
    val relayBaseUrl: String? = null,
    val outboundSeq: Long = 1L,
    val replaySnapshot: Map<String, Long> = emptyMap(),
    val customDeviceName: String? = null,
    val preferredRelayBaseUrl: String? = null,
)

interface SyncStateStore {
    fun load(): PersistedSyncSessionState?
    fun save(state: PersistedSyncSessionState)
    fun clear()
}

class InMemorySyncStateStore(
    initialState: PersistedSyncSessionState? = null,
) : SyncStateStore {
    @Volatile
    private var snapshot: PersistedSyncSessionState? = initialState

    override fun load(): PersistedSyncSessionState? = snapshot

    override fun save(state: PersistedSyncSessionState) {
        snapshot = state
    }

    override fun clear() {
        snapshot = null
    }
}

/**
 * Hardware-backed `AndroidKeyStore` (`AES-256-GCM`) encrypted `MODE_PRIVATE` preference store
 * persisting pairing secret, `deviceId`, `outboundSeq`, and `ReplayTracker` state across restarts.
 */
class AndroidKeyStoreSyncStateStore(
    context: Context,
) : SyncStateStore {

    companion object {
        private const val PREFS_NAME = "focal_sync_e2ee_secure_prefs"
        private const val KEY_PAYLOAD = "encrypted_session_v1"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "focal_sync_session_aes256_v1"
    }

    private val appContext = context.applicationContext
    private val prefs by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Synchronized
    override fun load(): PersistedSyncSessionState? {
        val encoded = prefs.getString(KEY_PAYLOAD, null) ?: return null
        return try {
            val packed = FocalSyncCrypto.base64UrlToBytes(encoded)
            if (packed.size < 1 + 12 + 16) return null
            val ivLen = packed[0].toInt() and 0xFF
            if (ivLen !in 12..16 || packed.size <= 1 + ivLen + 16) return null
            val iv = packed.copyOfRange(1, 1 + ivLen)
            val ciphertext = packed.copyOfRange(1 + ivLen, packed.size)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(128, iv))
            val plaintext = cipher.doFinal(ciphertext)
            FocalSyncCrypto.wireJson.decodeFromString<PersistedSyncSessionState>(
                String(plaintext, StandardCharsets.UTF_8),
            )
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    override fun save(state: PersistedSyncSessionState) {
        try {
            val plaintext = FocalSyncCrypto.wireJson
                .encodeToString(state)
                .toByteArray(StandardCharsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext)

            val packed = ByteArray(1 + iv.size + ciphertext.size)
            packed[0] = iv.size.toByte()
            System.arraycopy(iv, 0, packed, 1, iv.size)
            System.arraycopy(ciphertext, 0, packed, 1 + iv.size, ciphertext.size)

            prefs.edit()
                .putString(KEY_PAYLOAD, FocalSyncCrypto.bytesToBase64Url(packed))
                .apply()
        } catch (_: Exception) {
            // Preserve in-memory operation if keystore is temporarily unavailable
        }
    }

    @Synchronized
    override fun clear() {
        prefs.edit().remove(KEY_PAYLOAD).apply()
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}

/**
 * Coordinates Focal's Zero-Account E2EE WebSocket relay session (`Focal Bridge`).
 * Routes opaque `base64url(12B IV || ciphertext || 16B tag)` frames over `/v1/rooms/{roomId}`,
 * persists cryptographic session + anti-replay state across app restarts, and reconnects with
 * bounded exponential backoff.
 */
class SyncRelaySessionManager(
    context: Context? = null,
    private val defaultRelayBaseUrl: String = DEFAULT_RELAY_BASE_URL,
    deviceId: String? = null,
    private val stateStore: SyncStateStore = if (context != null) {
        AndroidKeyStoreSyncStateStore(context)
    } else {
        InMemorySyncStateStore()
    },
    private val autoConnectRestoredSession: Boolean = context != null,
    private val allowInsecureLocalhost: Boolean = false,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    companion object {
        const val DEFAULT_RELAY_BASE_URL = "wss://relay.focal.app"
        const val MAX_DEVICE_NAME_LENGTH = 32
        const val MAX_PEER_DEVICES = 16
        const val MAX_TABS_PER_PEER = 24
        internal const val PERSIST_DEBOUNCE_MS = 250L
        internal const val BACKGROUND_DISCONNECT_GRACE_MS = 30_000L
        internal const val MAX_INCOMING_WIRE_FRAME_BYTES = 64 * 1024
        private const val MAX_SYNC_URL_LENGTH = 8_192

        internal fun isSafeSyncHttpUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_SYNC_URL_LENGTH) return false
            if (trimmed.any { it.isISOControl() }) return false
            val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase() ?: return false
            if (scheme != "http" && scheme != "https") return false
            val host = uri.host?.trim()
            return !host.isNullOrBlank()
        }

        internal fun sanitizeDeviceName(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            return raw.filterNot { it.isISOControl() }
                .trim()
                .take(MAX_DEVICE_NAME_LENGTH)
        }
    }

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .pingInterval(25, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val usesAsyncPersistence: Boolean = stateStore !is InMemorySyncStateStore
    private val stateLock = Any()
    private val persistMutex = Mutex()
    private val replayTracker = ReplayTracker()
    private val peerDevicesBySenderId = LinkedHashMap<String, PeerDevicePresence>()
    private val outboundSeq = AtomicLong(1L)
    private val connectionGeneration = AtomicLong(0L)
    private val reconnectAttempt = AtomicInteger(0)

    private val explicitDeviceId: String? = deviceId?.takeIf { it.isNotBlank() }

    @Volatile
    private var _deviceId: String = explicitDeviceId ?: "android-${UUID.randomUUID().toString().take(8)}"

    val deviceId: String
        get() = _deviceId

    @Volatile
    private var stateMutatedByUser: Boolean = false

    @Volatile
    private var activeSecretBase64Url: String? = null

    @Volatile
    private var activeRelayBaseUrl: String = defaultRelayBaseUrl

    @Volatile
    private var preferredRelayBaseUrl: String? = null

    @Volatile
    private var customDeviceName: String? = null

    @Volatile
    private var activeKeys: DerivedFocalKeys? = null

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var manualDisconnect: Boolean = false

    @Volatile
    private var suspendedForBackground: Boolean = false

    @Volatile
    private var appInForeground: Boolean = true

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var backgroundDisconnectJob: Job? = null

    @Volatile
    private var debouncedPersistJob: Job? = null

    private val _state = MutableStateFlow(
        SyncSessionUiState(
            deviceName = defaultAndroidDeviceName(),
            relayBaseUrl = defaultRelayBaseUrl,
            isCustomRelay = false,
        ),
    )
    val state: StateFlow<SyncSessionUiState> = _state.asStateFlow()

    private val _incomingSpacesSnapshots = MutableSharedFlow<SyncEvent.SpacesSnapshotEvent>(
        replay = 1,
        extraBufferCapacity = 8,
    )
    val incomingSpacesSnapshots: SharedFlow<SyncEvent.SpacesSnapshotEvent> =
        _incomingSpacesSnapshots.asSharedFlow()

    private val initJob: Job

    init {
        if (!usesAsyncPersistence) {
            val restored = stateStore.load()
            val restoredDeviceId = restored?.deviceId?.takeIf { it.isNotBlank() }
            if (explicitDeviceId == null && restoredDeviceId != null) {
                _deviceId = restoredDeviceId
            }
            if (restored != null) {
                val pendingAutoConnect = applyRestoredStateLocked(restored)
                if (pendingAutoConnect != null) {
                    connectWebSocket(pendingAutoConnect.first, pendingAutoConnect.second)
                }
            } else {
                persistCurrentState(immediate = true)
            }
            initJob = CompletableDeferred(Unit)
        } else {
            // Defer AndroidKeyStore / SharedPreferences hydration and first-launch TEE key
            // generation strictly off the main thread during Application.onCreate().
            initJob = scope.launch(Dispatchers.IO) {
                val restored = stateStore.load()
                var pendingAutoConnect: Pair<String, DerivedFocalKeys>? = null
                var initialSnapshotToSave: PersistedSyncSessionState? = null
                synchronized(stateLock) {
                    if (stateMutatedByUser) return@launch
                    val restoredDeviceId = restored?.deviceId?.takeIf { it.isNotBlank() }
                    if (explicitDeviceId == null && restoredDeviceId != null) {
                        _deviceId = restoredDeviceId
                    }
                    if (restored != null) {
                        pendingAutoConnect = applyRestoredStateLocked(restored)
                    } else {
                        initialSnapshotToSave = buildPersistedSnapshotLocked()
                    }
                }
                initialSnapshotToSave?.let { snapshot ->
                    persistMutex.withLock {
                        if (!stateMutatedByUser) {
                            stateStore.save(snapshot)
                        }
                    }
                }
                pendingAutoConnect?.let { (relayUrl, keys) ->
                    connectWebSocket(relayUrl, keys)
                }
            }
        }
    }

    /** Suspends until asynchronous KeyStore/disk state hydration completes. */
    suspend fun awaitInitialized() {
        initJob.join()
    }

    val currentOutboundSeq: Long
        get() = outboundSeq.get()

    fun currentDeviceName(): String = synchronized(stateLock) { effectiveDeviceNameLocked() }

    /**
     * Generates a fresh 32-byte secret + `focal-pair://v1?secret=...` pairing link and SAS words.
     * Embeds `&relay=...` automatically whenever a custom relay URL is active so joining devices
     * connect to the exact same Cloudflare Worker relay with zero extra configuration.
     */
    fun bootstrapPairingSession(
        connectRelay: Boolean = false,
        customRelayUrl: String? = null,
    ): DerivedFocalKeys {
        val validatedOverride = customRelayUrl?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                ""
            } else {
                FocalSyncCrypto.validateRelayUrl(
                    rawUrl = trimmed,
                    allowInsecureLocalhost = allowInsecureLocalhost,
                )
            }
        }
        val secret = FocalSyncCrypto.generatePairingSecret()
        val secretB64 = FocalSyncCrypto.bytesToBase64Url(secret)
        val keys = FocalSyncCrypto.deriveFocalKeys(secret)
        val effectiveRelay: String
        val customRelayParam: String?
        val resolvedName: String
        synchronized(stateLock) {
            stateMutatedByUser = true
            if (validatedOverride != null) {
                preferredRelayBaseUrl = validatedOverride.takeIf { it.isNotEmpty() && isCustomRelayUrl(it) }
            }
            effectiveRelay = preferredRelayBaseUrl ?: defaultRelayBaseUrl
            customRelayParam = effectiveRelay.takeIf { isCustomRelayUrl(it) }
            activeSecretBase64Url = secretB64
            activeRelayBaseUrl = effectiveRelay
            activeKeys = keys
            replayTracker.clear()
            peerDevicesBySenderId.clear()
            outboundSeq.set(1L)
            resolvedName = effectiveDeviceNameLocked()
        }
        val uri = FocalSyncCrypto.formatPairingUri(secret, customRelayParam)
        persistCurrentState(immediate = true)

        _state.value = SyncSessionUiState(
            status = SyncConnectionStatus.PAIRING_READY,
            pairingUri = uri,
            sasVerificationCode = keys.sas,
            roomIdShort = keys.roomId.take(12),
            deviceName = resolvedName,
            relayBaseUrl = effectiveRelay,
            isCustomRelay = customRelayParam != null,
        )

        if (connectRelay) {
            connectWebSocket(effectiveRelay, keys)
        }
        return keys
    }

    /**
     * Joins an existing room after explicit user SAS confirmation (`P0-6`).
     */
    fun joinFromPairingUri(pairingUri: String, connectRelay: Boolean = true): DerivedFocalKeys {
        val parsed = FocalSyncCrypto.parsePairingUri(
            uri = pairingUri,
            allowInsecureLocalhost = allowInsecureLocalhost,
        )
        val keys = FocalSyncCrypto.deriveFocalKeys(parsed.secret)
        val effectiveRelay = parsed.relayUrl ?: defaultRelayBaseUrl
        val isCustom = isCustomRelayUrl(effectiveRelay)
        val resolvedName: String
        synchronized(stateLock) {
            stateMutatedByUser = true
            activeSecretBase64Url = parsed.secretBase64Url
            activeRelayBaseUrl = effectiveRelay
            preferredRelayBaseUrl = effectiveRelay.takeIf { isCustom }
            activeKeys = keys
            replayTracker.clear()
            peerDevicesBySenderId.clear()
            outboundSeq.set(1L)
            resolvedName = effectiveDeviceNameLocked()
        }
        persistCurrentState(immediate = true)

        _state.value = SyncSessionUiState(
            status = SyncConnectionStatus.PAIRING_READY,
            pairingUri = FocalSyncCrypto.formatPairingUri(
                parsed.secret,
                effectiveRelay.takeIf { isCustom },
            ),
            sasVerificationCode = keys.sas,
            roomIdShort = keys.roomId.take(12),
            deviceName = resolvedName,
            relayBaseUrl = effectiveRelay,
            isCustomRelay = isCustom,
        )

        if (connectRelay) {
            connectWebSocket(effectiveRelay, keys)
        }
        return keys
    }

    /**
     * Sets a custom display name for this device (persisted across restarts).
     * Passing a blank string reverts to the Android device model name (`Build.MODEL`).
     */
    fun setDeviceName(rawName: String): String {
        val cleaned = sanitizeDeviceName(rawName)
        val resolved = synchronized(stateLock) {
            stateMutatedByUser = true
            customDeviceName = cleaned.ifBlank { null }
            effectiveDeviceNameLocked()
        }
        persistCurrentState(immediate = true)
        _state.update { it.copy(deviceName = resolved) }
        return resolved
    }

    /**
     * Configures a custom Cloudflare Worker `wss://` (or `https://`) relay URL.
     * Passing null or blank resets to [defaultRelayBaseUrl].
     * When already paired, updates the pairing link with `&relay=...` and reconnects live.
     */
    fun setCustomRelayBaseUrl(
        rawUrl: String?,
        reconnectIfPaired: Boolean = true,
    ): Result<String> {
        val trimmed = rawUrl?.trim().orEmpty()
        val validated = if (trimmed.isEmpty()) {
            defaultRelayBaseUrl
        } else {
            try {
                FocalSyncCrypto.validateRelayUrl(
                    rawUrl = trimmed,
                    allowInsecureLocalhost = allowInsecureLocalhost,
                )
            } catch (e: FocalCryptoException) {
                return Result.failure(e)
            }
        }
        val isCustom = isCustomRelayUrl(validated)
        val keysToReconnect: DerivedFocalKeys?
        val updatedPairingUri: String?
        synchronized(stateLock) {
            stateMutatedByUser = true
            preferredRelayBaseUrl = validated.takeIf { isCustom }
            activeRelayBaseUrl = validated
            peerDevicesBySenderId.clear()
            val savedSecret = activeSecretBase64Url
            updatedPairingUri = if (!savedSecret.isNullOrBlank()) {
                runCatching {
                    val secretBytes = FocalSyncCrypto.base64UrlToBytes(savedSecret)
                    FocalSyncCrypto.formatPairingUri(secretBytes, validated.takeIf { isCustom })
                }.getOrNull()
            } else {
                null
            }
            val wasLiveOrConnecting = webSocket != null ||
                _state.value.status != SyncConnectionStatus.PAIRING_READY
            keysToReconnect = activeKeys?.takeIf {
                reconnectIfPaired && !manualDisconnect && !suspendedForBackground && wasLiveOrConnecting
            }
        }
        persistCurrentState(immediate = true)
        _state.update { current ->
            current.copy(
                relayBaseUrl = validated,
                isCustomRelay = isCustom,
                pairingUri = updatedPairingUri ?: current.pairingUri,
                peerDeviceName = null,
                peerDevices = emptyList(),
                desktopPresenceTabs = emptyList(),
            )
        }
        if (keysToReconnect != null) {
            connectWebSocket(validated, keysToReconnect)
        }
        return Result.success(validated)
    }

    /**
     * Reconnects the WebSocket relay for an already-paired session (e.g., after network drop
     * or manual disconnect). Returns `false` if no pairing secret is active.
     */
    fun reconnect(): Boolean {
        val (keys, relayUrl) = synchronized(stateLock) {
            activeKeys to activeRelayBaseUrl
        }
        if (keys == null) return false
        connectWebSocket(relayUrl, keys)
        return true
    }

    fun sendEvent(event: SyncEvent): Boolean {
        val keys = activeKeys ?: return false
        val ws = webSocket ?: return false
        val nextSeq = outboundSeq.getAndIncrement()
        persistCurrentState(immediate = false)
        val envelope = EncryptedEnvelope(
            seq = nextSeq,
            senderId = deviceId,
            timestampMs = System.currentTimeMillis(),
            event = event,
        )
        val wireFrame = FocalSyncCrypto.encryptEnvelope(
            envelope = envelope,
            symKey = keys.symKey,
            roomId = keys.roomId,
        )
        return ws.send(wireFrame)
    }

    fun publishPresenceTabs(
        tabs: List<PresenceTabItem>,
        deviceName: String = currentDeviceName(),
    ): Boolean {
        val safeTabs = tabs.asSequence()
            .filter { isSafeSyncHttpUrl(it.url) }
            .take(MAX_TABS_PER_PEER)
            .toList()
        return sendEvent(
            SyncEvent.PresenceTabsEvent(
                deviceName = sanitizeDeviceName(deviceName).ifBlank { currentDeviceName() },
                platform = "android",
                tabs = safeTabs,
            ),
        )
    }

    /**
     * Sends a single non-private HTTP(S) tab to all paired devices (Android phones, tablets,
     * and Desktop Focal Bridge) as a continuity handoff card.
     */
    fun publishTabHandoff(
        url: String,
        title: String,
        spaceId: String? = null,
        strippedParams: List<String>? = null,
    ): Boolean {
        if (!isSafeSyncHttpUrl(url)) return false
        val cleanUrl = url.trim()
        val cleanTitle = title.filterNot { it.isISOControl() }.trim().take(200).ifBlank { cleanUrl }
        return sendEvent(
            SyncEvent.TabHandoffEvent(
                url = cleanUrl,
                title = cleanTitle,
                strippedParams = strippedParams?.takeIf { it.isNotEmpty() },
                spaceId = spaceId?.takeIf { it.isNotBlank() },
                sourceDeviceName = currentDeviceName(),
            ),
        )
    }

    fun publishSpacesSnapshot(
        spaces: List<SpaceSyncModel>,
        updatedAtMs: Long = System.currentTimeMillis(),
    ): Boolean {
        return sendEvent(
            SyncEvent.SpacesSnapshotEvent(
                spaces = spaces,
                updatedAtMs = updatedAtMs,
            ),
        )
    }

    fun dismissIncomingHandoff() {
        _state.update { it.copy(incomingHandoff = null) }
    }

    fun handleIncomingEncryptedWireFrame(wireFrame: String) {
        if (wireFrame.isEmpty() || wireFrame.length > MAX_INCOMING_WIRE_FRAME_BYTES) return
        if (wireFrame.toByteArray(StandardCharsets.UTF_8).size > MAX_INCOMING_WIRE_FRAME_BYTES) return
        val keys = activeKeys ?: return
        try {
            val envelope = FocalSyncCrypto.decryptEnvelope(
                wireFrame = wireFrame,
                symKey = keys.symKey,
                roomId = keys.roomId,
                replayTracker = replayTracker,
            )
            persistCurrentState(immediate = false)
            if (envelope.senderId == deviceId) return

            when (val ev = envelope.event) {
                is SyncEvent.TabHandoffEvent -> {
                    if (!isSafeSyncHttpUrl(ev.url)) return
                    val sanitizedSource = sanitizeDeviceName(ev.sourceDeviceName).ifBlank { null }
                    val sanitizedHandoff = ev.copy(
                        url = ev.url.trim(),
                        title = ev.title.filterNot { it.isISOControl() }.trim().take(200),
                        sourceDeviceName = sanitizedSource,
                    )
                    _state.update {
                        it.copy(
                            incomingHandoff = sanitizedHandoff,
                            peerDeviceName = sanitizedSource ?: it.peerDeviceName,
                        )
                    }
                }
                is SyncEvent.PresenceTabsEvent -> {
                    val normalizedPlatform = ev.platform.trim().lowercase().ifBlank { "android" }
                    val fallbackPeerName = if (normalizedPlatform == "desktop") {
                        "Desktop"
                    } else {
                        "Android Device"
                    }
                    val sanitizedPeerName = sanitizeDeviceName(ev.deviceName).ifBlank { fallbackPeerName }
                    val safeTabs = ev.tabs.asSequence()
                        .filter { isSafeSyncHttpUrl(it.url) }
                        .take(MAX_TABS_PER_PEER)
                        .map { item ->
                            val cleanUrl = item.url.trim()
                            item.copy(
                                url = cleanUrl,
                                title = item.title.filterNot { it.isISOControl() }.trim().take(160)
                                    .ifBlank { cleanUrl },
                            )
                        }
                        .toList()
                    val peerSnapshot = PeerDevicePresence(
                        senderId = envelope.senderId,
                        deviceName = sanitizedPeerName,
                        platform = normalizedPlatform,
                        tabs = safeTabs,
                        lastUpdatedMs = envelope.timestampMs,
                    )
                    val sortedPeers = synchronized(stateLock) {
                        peerDevicesBySenderId[envelope.senderId] = peerSnapshot
                        while (peerDevicesBySenderId.size > MAX_PEER_DEVICES) {
                            val oldestSender = peerDevicesBySenderId.values
                                .minByOrNull { it.lastUpdatedMs }
                                ?.senderId
                                ?: break
                            peerDevicesBySenderId.remove(oldestSender)
                        }
                        peerDevicesBySenderId.values.sortedByDescending { it.lastUpdatedMs }
                    }
                    val desktopTabs = sortedPeers.firstOrNull { it.isDesktop }?.tabs.orEmpty()
                    _state.update {
                        it.copy(
                            peerDeviceName = sanitizedPeerName,
                            peerDevices = sortedPeers,
                            desktopPresenceTabs = desktopTabs,
                        )
                    }
                }
                is SyncEvent.SpacesSnapshotEvent -> {
                    val sanitizedSpaces = ev.spaces.map { space ->
                        space.copy(
                            bookmarks = space.bookmarks.filter { isSafeSyncHttpUrl(it.url) },
                        )
                    }
                    val sanitizedSnapshot = ev.copy(spaces = sanitizedSpaces)
                    _state.update { it.copy(latestSpacesSnapshot = sanitizedSnapshot) }
                    _incomingSpacesSnapshots.tryEmit(sanitizedSnapshot)
                }
            }
        } catch (_: FocalCryptoException) {
            // Silently drop unauthenticated or replayed relay frames
        }
    }

    private fun applyRestoredStateLocked(
        restored: PersistedSyncSessionState,
    ): Pair<String, DerivedFocalKeys>? {
        outboundSeq.set(restored.outboundSeq.coerceAtLeast(1L))
        replayTracker.restore(restored.replaySnapshot)
        customDeviceName = sanitizeDeviceName(restored.customDeviceName).ifBlank { null }
        val restoredPreferredRelay = restored.preferredRelayBaseUrl
            ?.takeIf { it.isNotBlank() }
            ?.let { candidate ->
                runCatching {
                    FocalSyncCrypto.validateRelayUrl(
                        rawUrl = candidate,
                        allowInsecureLocalhost = allowInsecureLocalhost,
                    )
                }.getOrNull()
            }
            ?.takeIf { isCustomRelayUrl(it) }
        preferredRelayBaseUrl = restoredPreferredRelay
        val resolvedName = effectiveDeviceNameLocked()

        val savedSecretB64 = restored.secretBase64Url
        if (!savedSecretB64.isNullOrBlank()) {
            try {
                val secretBytes = FocalSyncCrypto.base64UrlToBytes(savedSecretB64)
                if (secretBytes.size == FocalSyncCrypto.SECRET_BYTE_LENGTH) {
                    val keys = FocalSyncCrypto.deriveFocalKeys(secretBytes)
                    val validatedSavedRelay = restored.relayBaseUrl
                        ?.takeIf { it.isNotBlank() }
                        ?.let { candidate ->
                            runCatching {
                                FocalSyncCrypto.validateRelayUrl(
                                    rawUrl = candidate,
                                    allowInsecureLocalhost = allowInsecureLocalhost,
                                )
                            }.getOrNull()
                        }
                    val relayUrl = validatedSavedRelay ?: restoredPreferredRelay ?: defaultRelayBaseUrl
                    val customRelay = relayUrl.takeIf { isCustomRelayUrl(it) }
                    activeSecretBase64Url = savedSecretB64
                    activeRelayBaseUrl = relayUrl
                    if (customRelay != null && preferredRelayBaseUrl == null) {
                        preferredRelayBaseUrl = customRelay
                    }
                    activeKeys = keys
                    _state.value = SyncSessionUiState(
                        status = SyncConnectionStatus.PAIRING_READY,
                        pairingUri = FocalSyncCrypto.formatPairingUri(secretBytes, customRelay),
                        sasVerificationCode = keys.sas,
                        roomIdShort = keys.roomId.take(12),
                        deviceName = resolvedName,
                        relayBaseUrl = relayUrl,
                        isCustomRelay = customRelay != null,
                    )
                    if (autoConnectRestoredSession && !manualDisconnect) {
                        return relayUrl to keys
                    }
                    return null
                }
            } catch (_: Exception) {
                // Ignore corrupted persisted secret and start unpaired
            }
        }
        val unpairedRelay = restoredPreferredRelay ?: defaultRelayBaseUrl
        activeRelayBaseUrl = unpairedRelay
        _state.value = SyncSessionUiState(
            status = SyncConnectionStatus.UNPAIRED,
            deviceName = resolvedName,
            relayBaseUrl = unpairedRelay,
            isCustomRelay = isCustomRelayUrl(unpairedRelay),
        )
        return null
    }

    private fun connectWebSocket(relayBaseUrl: String, keys: DerivedFocalKeys) {
        manualDisconnect = false
        suspendedForBackground = false
        backgroundDisconnectJob?.cancel()
        backgroundDisconnectJob = null
        activeRelayBaseUrl = relayBaseUrl
        reconnectAttempt.set(0)
        reconnectJob?.cancel()
        openWebSocketInternal(relayBaseUrl, keys)
    }

    /**
     * Suspends the OkHttp WebSocket keepalive after [backgroundGraceMs] when Focal is backgrounded
     * (eliminating 25s cellular/Wi-Fi radio wakeups while idle), and reconnects automatically when
     * the user returns to foreground (only when already paired).
     */
    fun onAppForegroundChanged(
        inForeground: Boolean,
        backgroundGraceMs: Long = BACKGROUND_DISCONNECT_GRACE_MS,
    ) {
        appInForeground = inForeground
        if (inForeground) {
            backgroundDisconnectJob?.cancel()
            backgroundDisconnectJob = null
            scope.launch(Dispatchers.IO) {
                initJob.join()
                if (!appInForeground) return@launch
                val (keys, relayUrl, shouldReconnect) = synchronized(stateLock) {
                    val k = activeKeys
                    val needConnect = k != null && !manualDisconnect && (suspendedForBackground || webSocket == null)
                    Triple(k, activeRelayBaseUrl, needConnect)
                }
                if (shouldReconnect && keys != null) {
                    connectWebSocket(relayUrl, keys)
                }
            }
        } else {
            backgroundDisconnectJob?.cancel()
            backgroundDisconnectJob = null
            if (backgroundGraceMs <= 0L) {
                suspendForBackgroundNow()
                return
            }
            val hasPairedSession = synchronized(stateLock) { activeKeys != null && !manualDisconnect }
            if (!hasPairedSession) return
            backgroundDisconnectJob = scope.launch(Dispatchers.IO) {
                delay(backgroundGraceMs)
                if (appInForeground) return@launch
                suspendForBackgroundNow()
            }
        }
    }

    private fun suspendForBackgroundNow() {
        val shouldSuspend = synchronized(stateLock) { activeKeys != null && !manualDisconnect }
        if (!shouldSuspend) return
        suspendedForBackground = true
        connectionGeneration.incrementAndGet()
        reconnectJob?.cancel()
        reconnectJob = null
        webSocket?.close(1000, "App backgrounded")
        webSocket = null
        _state.update { current ->
            if (current.status == SyncConnectionStatus.CONNECTED ||
                current.status == SyncConnectionStatus.CONNECTING
            ) {
                current.copy(status = SyncConnectionStatus.DISCONNECTED)
            } else {
                current
            }
        }
    }

    private fun openWebSocketInternal(relayBaseUrl: String, keys: DerivedFocalKeys) {
        val generation = connectionGeneration.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            webSocket?.cancel()
            _state.update { it.copy(status = SyncConnectionStatus.CONNECTING) }
            val wsBase = relayBaseUrl.trimEnd('/')
                .replaceFirst("^https://".toRegex(RegexOption.IGNORE_CASE), "wss://")
                .replaceFirst("^http://".toRegex(RegexOption.IGNORE_CASE), "ws://")
            val authToken = FocalSyncCrypto.createV2WebSocketAuthToken(keys)
            val keyProof = FocalSyncCrypto.bytesToBase64Url(keys.roomAuthKey)
            val protocolsHeader = FocalSyncCrypto.buildV2WebSocketProtocols(
                keys = keys,
                authTokenOverride = authToken,
                includeKeyProof = true,
            ).joinToString(", ")
            val request = Request.Builder()
                .url("$wsBase/v2/rooms/${keys.roomIdV2}")
                .header("Sec-WebSocket-Protocol", protocolsHeader)
                .header("X-Focal-Auth", authToken)
                .header("X-Focal-Room-Key", keyProof)
                .header("X-Focal-Device-Tag", _deviceId)
                .build()

            webSocket = okHttpClient.newWebSocket(
                request,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (connectionGeneration.get() != generation) return
                        reconnectAttempt.set(0)
                        _state.update { it.copy(status = SyncConnectionStatus.CONNECTED) }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (connectionGeneration.get() != generation) return
                        if (text.length > MAX_INCOMING_WIRE_FRAME_BYTES + 16) return
                        handleIncomingEncryptedWireFrame(text.trim())
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (connectionGeneration.get() != generation) return
                        _state.update { it.copy(status = SyncConnectionStatus.DISCONNECTED) }
                        if (!manualDisconnect && !suspendedForBackground && code != 1000) {
                            scheduleExponentialBackoffReconnect(generation)
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (connectionGeneration.get() != generation) return
                        _state.update { it.copy(status = SyncConnectionStatus.DISCONNECTED) }
                        if (!manualDisconnect && !suspendedForBackground) {
                            scheduleExponentialBackoffReconnect(generation)
                        }
                    }
                },
            )
        }
    }

    private fun scheduleExponentialBackoffReconnect(expectedGeneration: Long) {
        val attempt = reconnectAttempt.getAndIncrement().coerceAtMost(5)
        val baseDelayMs = (1_000L shl attempt).coerceAtMost(30_000L)
        val jitterMs = (System.nanoTime() and 0xFFL)
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            delay(baseDelayMs + jitterMs)
            if (!manualDisconnect && !suspendedForBackground && connectionGeneration.get() == expectedGeneration) {
                val keys = activeKeys ?: return@launch
                openWebSocketInternal(activeRelayBaseUrl, keys)
            }
        }
    }

    fun disconnect() {
        val hadPendingPersist: Boolean
        synchronized(stateLock) {
            manualDisconnect = true
            suspendedForBackground = false
            hadPendingPersist = debouncedPersistJob?.isActive == true
        }
        connectionGeneration.incrementAndGet()
        backgroundDisconnectJob?.cancel()
        backgroundDisconnectJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        webSocket?.close(1000, "Client closed")
        webSocket = null
        if (hadPendingPersist && usesAsyncPersistence) {
            persistCurrentState(immediate = true)
        }
        if (activeKeys != null) {
            _state.update { it.copy(status = SyncConnectionStatus.DISCONNECTED) }
        }
    }

    fun unpair() {
        disconnect()
        val resolvedName: String
        val preservedRelay: String
        synchronized(stateLock) {
            stateMutatedByUser = true
            activeKeys = null
            activeSecretBase64Url = null
            replayTracker.clear()
            peerDevicesBySenderId.clear()
            outboundSeq.set(1L)
            preservedRelay = preferredRelayBaseUrl ?: defaultRelayBaseUrl
            activeRelayBaseUrl = preservedRelay
            resolvedName = effectiveDeviceNameLocked()
        }
        persistCurrentState(immediate = true)
        _state.value = SyncSessionUiState(
            status = SyncConnectionStatus.UNPAIRED,
            deviceName = resolvedName,
            relayBaseUrl = preservedRelay,
            isCustomRelay = isCustomRelayUrl(preservedRelay),
        )
    }

    private fun persistCurrentState(immediate: Boolean = false) {
        if (!usesAsyncPersistence) {
            stateStore.save(buildPersistedSnapshot())
            return
        }
        if (immediate) {
            synchronized(stateLock) {
                debouncedPersistJob?.cancel()
                debouncedPersistJob = null
            }
            scope.launch(Dispatchers.IO) {
                initJob.join()
                persistMutex.withLock {
                    stateStore.save(buildPersistedSnapshot())
                }
            }
        } else {
            synchronized(stateLock) {
                debouncedPersistJob?.cancel()
                debouncedPersistJob = scope.launch(Dispatchers.IO) {
                    delay(PERSIST_DEBOUNCE_MS)
                    initJob.join()
                    persistMutex.withLock {
                        stateStore.save(buildPersistedSnapshot())
                    }
                }
            }
        }
    }

    private fun buildPersistedSnapshot(): PersistedSyncSessionState = synchronized(stateLock) {
        buildPersistedSnapshotLocked()
    }

    private fun buildPersistedSnapshotLocked(): PersistedSyncSessionState {
        return PersistedSyncSessionState(
            deviceId = _deviceId,
            secretBase64Url = activeSecretBase64Url,
            relayBaseUrl = activeRelayBaseUrl.takeIf { activeSecretBase64Url != null },
            outboundSeq = outboundSeq.get(),
            replaySnapshot = replayTracker.snapshot(),
            customDeviceName = customDeviceName,
            preferredRelayBaseUrl = preferredRelayBaseUrl,
        )
    }

    private fun isCustomRelayUrl(url: String): Boolean {
        return !url.trimEnd('/').equals(defaultRelayBaseUrl.trimEnd('/'), ignoreCase = true)
    }

    private fun effectiveDeviceNameLocked(): String {
        return customDeviceName?.takeIf { it.isNotBlank() } ?: defaultAndroidDeviceName()
    }

    private fun defaultAndroidDeviceName(): String {
        return try {
            Build.MODEL?.takeIf { it.isNotBlank() } ?: "Focal Android"
        } catch (_: Throwable) {
            "Focal Android"
        }
    }
}
