package app.focal

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import app.focal.engine.api.EngineSession
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

enum class NetworkValidationState {
    UNKNOWN,
    OFFLINE,
    CAPTIVE_PORTAL,
    UNVALIDATED,
    VALIDATED_ONLINE,
}

data class NetworkSnapshot(
    val state: NetworkValidationState = NetworkValidationState.VALIDATED_ONLINE,
    val networkHandle: Long = 0L,
    val isMetered: Boolean = false,
) {
    val isValidatedOnline: Boolean
        get() = state == NetworkValidationState.VALIDATED_ONLINE

    val isCaptivePortal: Boolean
        get() = state == NetworkValidationState.CAPTIVE_PORTAL

    val isOffline: Boolean
        get() = state == NetworkValidationState.OFFLINE

    companion object {
        val UNKNOWN = NetworkSnapshot(
            state = NetworkValidationState.UNKNOWN,
            networkHandle = 0L,
            isMetered = false,
        )
    }
}

interface ConnectivityObserver {
    val snapshot: StateFlow<NetworkSnapshot>
    fun startObserving()
    fun stopObserving()
}

/** Loads a failed page again when the connection returns, for windows without a [BrowserSessionViewModel]. */
internal suspend fun EngineSession.reloadWhenOnline(network: ConnectivityObserver) {
    state.map { current -> current.loadError?.takeIf { it.isAutoReloadEligible } }
        .distinctUntilChanged()
        .collectLatest { error ->
            if (error == null) return@collectLatest
            network.startObserving()
            try {
                network.snapshot.first { it.isOffline || it.isCaptivePortal }
                network.snapshot.first { it.isValidatedOnline }
                delay(RECONNECT_SETTLE_MS)
                retryFailedLoad(error.navigationGeneration)
            } finally {
                network.stopObserving()
            }
        }
}

private const val RECONNECT_SETTLE_MS = 400L

/**
 * Foreground-scoped [ConnectivityManager] observer that distinguishes real validated internet
 * (`NET_CAPABILITY_INTERNET && NET_CAPABILITY_VALIDATED && !NET_CAPABILITY_CAPTIVE_PORTAL`)
 * from offline states and hotel/airport captive portals without draining battery in the background.
 */
class AndroidNetworkConnectivityMonitor(
    context: Context,
) : ConnectivityObserver {

    private val appContext = context.applicationContext
    private val connectivityManager: ConnectivityManager? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        appContext.getSystemService(ConnectivityManager::class.java)
    }

    private val _snapshot = MutableStateFlow(NetworkSnapshot.UNKNOWN)
    override val snapshot: StateFlow<NetworkSnapshot> = _snapshot.asStateFlow()

    private val registered = AtomicBoolean(false)
    private val lock = Any()
    private var registeredCallback: ConnectivityManager.NetworkCallback? = null

    override fun startObserving() {
        if (!registered.compareAndSet(false, true)) return
        callbackExecutor.execute {
            synchronized(lock) {
                if (!registered.get()) return@execute
                _snapshot.value = readCurrentSnapshot()
                if (registeredCallback != null) return@execute
                val cm = connectivityManager ?: return@execute
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        updateFromNetwork(network, cm.getNetworkCapabilities(network))
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities,
                    ) {
                        updateFromNetwork(network, networkCapabilities)
                    }

                    override fun onLost(network: Network) {
                        // Re-read the active default network (handles seamless Wi-Fi <-> Cellular handoff
                        // where the old network's onLost fires after the new default is already active).
                        _snapshot.value = readCurrentSnapshot()
                    }

                    override fun onUnavailable() {
                        _snapshot.value = NetworkSnapshot(
                            state = NetworkValidationState.OFFLINE,
                            networkHandle = 0L,
                            isMetered = false,
                        )
                    }
                }
                val callbackRegistered = runCatching {
                    cm.registerDefaultNetworkCallback(callback)
                    true
                }.getOrDefault(false)
                if (callbackRegistered) {
                    registeredCallback = callback
                } else {
                    registered.set(false)
                }
            }
        }
    }

    override fun stopObserving() {
        if (!registered.compareAndSet(true, false)) return
        callbackExecutor.execute {
            synchronized(lock) {
                if (registered.get()) return@execute
                val cb = registeredCallback ?: return@execute
                registeredCallback = null
                runCatching {
                    connectivityManager?.unregisterNetworkCallback(cb)
                }
            }
        }
    }

    private fun updateFromNetwork(
        network: Network,
        capabilities: NetworkCapabilities?,
    ) {
        val cm = connectivityManager
        val active = cm?.activeNetwork
        if (active != null && active != network) {
            // Ignore callbacks from non-default secondary networks.
            return
        }
        _snapshot.value = classifyCapabilities(
            networkHandle = network.networkHandle,
            capabilities = capabilities,
        )
    }

    private fun readCurrentSnapshot(): NetworkSnapshot {
        val cm = connectivityManager ?: return NetworkSnapshot(
            state = NetworkValidationState.VALIDATED_ONLINE,
            networkHandle = 0L,
            isMetered = false,
        )
        return runCatching {
            val active = cm.activeNetwork
                ?: return NetworkSnapshot(state = NetworkValidationState.OFFLINE, networkHandle = 0L)
            val caps = cm.getNetworkCapabilities(active)
            classifyCapabilities(active.networkHandle, caps)
        }.getOrDefault(
            NetworkSnapshot(state = NetworkValidationState.VALIDATED_ONLINE, networkHandle = 0L),
        )
    }

    companion object {
        private val callbackExecutor: ExecutorService by lazy(LazyThreadSafetyMode.PUBLICATION) {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "focal-connectivity").apply { isDaemon = true }
            }
        }

        internal fun classifyCapabilities(
            networkHandle: Long,
            capabilities: NetworkCapabilities?,
        ): NetworkSnapshot {
            if (capabilities == null) {
                return NetworkSnapshot(
                    state = NetworkValidationState.OFFLINE,
                    networkHandle = 0L,
                    isMetered = false,
                )
            }
            val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (!hasInternet) {
                return NetworkSnapshot(
                    state = NetworkValidationState.OFFLINE,
                    networkHandle = networkHandle,
                    isMetered = false,
                )
            }
            val isMetered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val isCaptivePortal =
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            if (isCaptivePortal) {
                return NetworkSnapshot(
                    state = NetworkValidationState.CAPTIVE_PORTAL,
                    networkHandle = networkHandle,
                    isMetered = isMetered,
                )
            }
            val isValidated =
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val state = if (isValidated || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                NetworkValidationState.VALIDATED_ONLINE
            } else {
                NetworkValidationState.UNVALIDATED
            }
            return NetworkSnapshot(
                state = state,
                networkHandle = networkHandle,
                isMetered = isMetered,
            )
        }
    }
}
