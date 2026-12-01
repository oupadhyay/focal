package app.focal

import androidx.compose.runtime.Immutable
import app.focal.engine.api.PageLoadError
import app.focal.engine.api.PageLoadErrorKind

@Immutable
data class AutoReloadUiState(
    val tabId: String,
    val url: String,
    val navigationGeneration: Long,
    val effectiveKind: PageLoadErrorKind,
    val isWaitingForNetwork: Boolean = false,
    val isAutoRetrying: Boolean = false,
    val isRetryScheduled: Boolean = false,
    val isUserCancelled: Boolean = false,
    val attemptCount: Int = 0,
    val maxAttempts: Int = NetworkAutoReloadPolicy.HARD_MAX_AUTO_ATTEMPTS,
    val nextRetryDelayMs: Long? = null,
)

sealed interface AutoReloadDecision {
    data object DoNothing : AutoReloadDecision
    data class ScheduleRetry(
        val delayMs: Long,
        val expectedGeneration: Long,
        val attemptNumber: Int,
        val reason: String,
    ) : AutoReloadDecision
}

/**
 * Pure-JVM, deterministic state machine governing Focal's intelligent network auto-reload policy.
 *
 * Design guarantees:
 * 1. **Zero battery drain offline / on captive portals**: never schedules blind timers while
 *    offline or behind a Wi-Fi captive portal; waits passively for a validated connectivity event.
 * 2. **Strict POST & security safety**: never auto-reloads non-GET requests, `ERR_CACHE_MISS`,
 *    SSL certificate errors, renderer crash loops, or non-retryable Chromium errors.
 * 3. **Anti-loop ceiling**:
 *    - Transient network errors on an already-validated network: at most 2 backed-off retries
 *      (`900ms` for network-change/reset/QUIC or `1500ms` for timeouts -> `3500ms`), then pauses.
 *    - DNS failures (`ERR_NAME_NOT_RESOLVED`) on a stable validated network: at most 1 quick retry
 *      (`1200ms`) so typoed/dead domains never loop.
 *    - A genuine offline -> validated-online transition or `networkHandle` change unlocks 1 fresh
 *      retry (debounced `400ms`), up to [HARD_MAX_AUTO_ATTEMPTS] (`4`) per URL failure episode.
 * 4. **User agency**: cancelling auto-retry suppresses automatic retries for the current failure
 *    episode until the user taps Retry manually or navigates away.
 */
class NetworkAutoReloadPolicy {

    private data class EpisodeState(
        val url: String,
        var latestGeneration: Long,
        var error: PageLoadError,
        var totalAutoAttempts: Int = 0,
        var sameNetworkAttempts: Int = 0,
        var lastNetworkHandle: Long = 0L,
        var wasOfflineOrCaptive: Boolean = false,
        var userCancelled: Boolean = false,
        var retryScheduled: Boolean = false,
        var currentlyRetrying: Boolean = false,
        var nextRetryDelayMs: Long? = null,
    )

    private val episodes = HashMap<String, EpisodeState>()

    @Synchronized
    fun onLoadSucceeded(tabId: String) {
        episodes.remove(tabId)
    }

    @Synchronized
    fun onTabClosed(tabId: String) {
        episodes.remove(tabId)
    }

    @Synchronized
    fun onUserCancelledAutoRetry(tabId: String): AutoReloadUiState? {
        val ep = episodes[tabId] ?: return null
        ep.userCancelled = true
        ep.retryScheduled = false
        ep.currentlyRetrying = false
        ep.nextRetryDelayMs = null
        return buildUiState(tabId, ep, currentNetwork = null)
    }

    @Synchronized
    fun onManualRetryStarted(tabId: String) {
        // Fresh manual retry resets the episode budget so subsequent flakes can recover cleanly.
        episodes.remove(tabId)
    }

    @Synchronized
    fun onMainFrameLoadFailed(
        tabId: String,
        error: PageLoadError,
        network: NetworkSnapshot,
        appInForeground: Boolean,
        isActiveTab: Boolean,
    ): Pair<AutoReloadDecision, AutoReloadUiState> {
        val existing = episodes[tabId]
        val ep = if (existing != null && existing.url == error.url) {
            existing.apply {
                latestGeneration = error.navigationGeneration
                this.error = error
                retryScheduled = false
                currentlyRetrying = false
                nextRetryDelayMs = null
                if (!network.isValidatedOnline) {
                    wasOfflineOrCaptive = true
                }
            }
        } else {
            EpisodeState(
                url = error.url,
                latestGeneration = error.navigationGeneration,
                error = error,
                lastNetworkHandle = network.networkHandle,
                wasOfflineOrCaptive = !network.isValidatedOnline,
            ).also { episodes[tabId] = it }
        }

        if (!error.isAutoReloadEligible || ep.userCancelled) {
            return AutoReloadDecision.DoNothing to buildUiState(tabId, ep, network)
        }

        if (!appInForeground || !isActiveTab) {
            return AutoReloadDecision.DoNothing to buildUiState(tabId, ep, network)
        }

        if (!network.isValidatedOnline) {
            ep.wasOfflineOrCaptive = true
            return AutoReloadDecision.DoNothing to buildUiState(tabId, ep, network)
        }

        if (ep.totalAutoAttempts >= HARD_MAX_AUTO_ATTEMPTS) {
            return AutoReloadDecision.DoNothing to buildUiState(tabId, ep, network)
        }

        // Handle network switch between retries (e.g., Wi-Fi -> 5G mid-retry)
        if (ep.lastNetworkHandle != 0L && network.networkHandle != 0L && ep.lastNetworkHandle != network.networkHandle) {
            ep.lastNetworkHandle = network.networkHandle
            ep.sameNetworkAttempts = 0
        } else if (ep.lastNetworkHandle == 0L && network.networkHandle != 0L) {
            ep.lastNetworkHandle = network.networkHandle
        }

        val maxSameNetwork = when (error.kind) {
            PageLoadErrorKind.DNS_FAILURE -> MAX_SAME_NETWORK_DNS_ATTEMPTS
            PageLoadErrorKind.OFFLINE -> 1 // If OS says validated online right after ERR_INTERNET_DISCONNECTED, try once
            PageLoadErrorKind.TRANSIENT_NETWORK -> MAX_SAME_NETWORK_TRANSIENT_ATTEMPTS
            else -> 0
        }

        if (ep.sameNetworkAttempts >= maxSameNetwork) {
            return AutoReloadDecision.DoNothing to buildUiState(tabId, ep, network)
        }

        val delayMs = computeBackoffDelayMs(error, ep.sameNetworkAttempts)
        ep.retryScheduled = true
        ep.nextRetryDelayMs = delayMs
        val decision = AutoReloadDecision.ScheduleRetry(
            delayMs = delayMs,
            expectedGeneration = error.navigationGeneration,
            attemptNumber = ep.totalAutoAttempts + 1,
            reason = "transient_${error.kind.name.lowercase()}",
        )
        return decision to buildUiState(tabId, ep, network)
    }

    @Synchronized
    fun onConnectivityChanged(
        activeTabId: String?,
        network: NetworkSnapshot,
        appInForeground: Boolean,
    ): Pair<AutoReloadDecision, AutoReloadUiState?> {
        // Track offline/captive transitions across all failing tabs so background tabs also unlock on focus.
        for ((_, ep) in episodes) {
            if (!network.isValidatedOnline) {
                ep.wasOfflineOrCaptive = true
                ep.retryScheduled = false
                ep.nextRetryDelayMs = null
            }
        }

        val tabId = activeTabId ?: return AutoReloadDecision.DoNothing to null
        val ep = episodes[tabId] ?: return AutoReloadDecision.DoNothing to null

        if (!network.isValidatedOnline || !appInForeground || !ep.error.isAutoReloadEligible || ep.userCancelled) {
            return AutoReloadDecision.DoNothing to buildUiState(tabId, ep, network)
        }

        if (ep.currentlyRetrying || ep.retryScheduled) {
            return AutoReloadDecision.DoNothing to buildUiState(tabId, ep, network)
        }

        if (ep.totalAutoAttempts >= HARD_MAX_AUTO_ATTEMPTS) {
            return AutoReloadDecision.DoNothing to buildUiState(tabId, ep, network)
        }

        val handleChanged = network.networkHandle != 0L &&
            ep.lastNetworkHandle != 0L &&
            network.networkHandle != ep.lastNetworkHandle
        val recoveredFromOffline = ep.wasOfflineOrCaptive

        if (!recoveredFromOffline && !handleChanged) {
            return AutoReloadDecision.DoNothing to buildUiState(tabId, ep, network)
        }

        ep.wasOfflineOrCaptive = false
        ep.lastNetworkHandle = network.networkHandle
        ep.sameNetworkAttempts = 0
        ep.retryScheduled = true
        ep.nextRetryDelayMs = CONNECTIVITY_RECOVERY_DEBOUNCE_MS

        val decision = AutoReloadDecision.ScheduleRetry(
            delayMs = CONNECTIVITY_RECOVERY_DEBOUNCE_MS,
            expectedGeneration = ep.latestGeneration,
            attemptNumber = ep.totalAutoAttempts + 1,
            reason = if (recoveredFromOffline) "network_reconnected" else "network_switched",
        )
        return decision to buildUiState(tabId, ep, network)
    }

    @Synchronized
    fun onActiveTabOrForegroundResumed(
        activeTabId: String?,
        network: NetworkSnapshot,
        appInForeground: Boolean,
    ): Pair<AutoReloadDecision, AutoReloadUiState?> {
        val tabId = activeTabId ?: return AutoReloadDecision.DoNothing to null
        val ep = episodes[tabId] ?: return AutoReloadDecision.DoNothing to null

        if (!appInForeground || !network.isValidatedOnline || !ep.error.isAutoReloadEligible || ep.userCancelled) {
            return AutoReloadDecision.DoNothing to buildUiState(tabId, ep, network)
        }

        if (ep.currentlyRetrying || ep.retryScheduled || ep.totalAutoAttempts >= HARD_MAX_AUTO_ATTEMPTS) {
            return AutoReloadDecision.DoNothing to buildUiState(tabId, ep, network)
        }

        val handleChanged = network.networkHandle != 0L &&
            ep.lastNetworkHandle != 0L &&
            network.networkHandle != ep.lastNetworkHandle
        val recovered = ep.wasOfflineOrCaptive || handleChanged || ep.totalAutoAttempts == 0
        if (!recovered) {
            return AutoReloadDecision.DoNothing to buildUiState(tabId, ep, network)
        }

        ep.wasOfflineOrCaptive = false
        if (network.networkHandle != 0L) {
            ep.lastNetworkHandle = network.networkHandle
        }
        ep.sameNetworkAttempts = 0
        ep.retryScheduled = true
        ep.nextRetryDelayMs = CONNECTIVITY_RECOVERY_DEBOUNCE_MS

        val decision = AutoReloadDecision.ScheduleRetry(
            delayMs = CONNECTIVITY_RECOVERY_DEBOUNCE_MS,
            expectedGeneration = ep.latestGeneration,
            attemptNumber = ep.totalAutoAttempts + 1,
            reason = "foreground_or_tab_focus_recovery",
        )
        return decision to buildUiState(tabId, ep, network)
    }

    /**
     * Marks a scheduled auto-retry as actively executing right before calling `session.retryFailedLoad()`.
     * Returns `false` if the episode was cancelled, cleared, or superseded by a newer navigation generation.
     */
    @Synchronized
    fun markRetryExecuting(
        tabId: String,
        expectedGeneration: Long,
        network: NetworkSnapshot,
    ): Pair<Boolean, AutoReloadUiState?> {
        val ep = episodes[tabId] ?: return false to null
        if (ep.userCancelled || ep.latestGeneration != expectedGeneration) {
            return false to buildUiState(tabId, ep, network)
        }
        if (!network.isValidatedOnline || ep.totalAutoAttempts >= HARD_MAX_AUTO_ATTEMPTS) {
            ep.retryScheduled = false
            ep.nextRetryDelayMs = null
            return false to buildUiState(tabId, ep, network)
        }
        ep.retryScheduled = false
        ep.currentlyRetrying = true
        ep.nextRetryDelayMs = null
        ep.totalAutoAttempts += 1
        ep.sameNetworkAttempts += 1
        if (network.networkHandle != 0L) {
            ep.lastNetworkHandle = network.networkHandle
        }
        return true to buildUiState(tabId, ep, network)
    }

    @Synchronized
    fun getUiState(tabId: String?, network: NetworkSnapshot): AutoReloadUiState? {
        if (tabId == null) return null
        val ep = episodes[tabId] ?: return null
        return buildUiState(tabId, ep, network)
    }

    @Synchronized
    fun hasPendingError(tabId: String): Boolean = episodes.containsKey(tabId)

    private fun buildUiState(
        tabId: String,
        ep: EpisodeState,
        currentNetwork: NetworkSnapshot?,
    ): AutoReloadUiState {
        val effectiveKind = when {
            ep.error.kind == PageLoadErrorKind.SSL_ERROR -> PageLoadErrorKind.SSL_ERROR
            ep.error.kind == PageLoadErrorKind.RENDERER_CRASHED -> PageLoadErrorKind.RENDERER_CRASHED
            ep.error.kind == PageLoadErrorKind.NON_RETRYABLE_NETWORK -> PageLoadErrorKind.NON_RETRYABLE_NETWORK
            currentNetwork?.isCaptivePortal == true -> PageLoadErrorKind.CAPTIVE_PORTAL
            currentNetwork?.isOffline == true -> PageLoadErrorKind.OFFLINE
            else -> ep.error.kind
        }
        val waitingForNetwork = ep.error.isAutoReloadEligible &&
            !ep.userCancelled &&
            currentNetwork != null &&
            !currentNetwork.isValidatedOnline
        return AutoReloadUiState(
            tabId = tabId,
            url = ep.url,
            navigationGeneration = ep.latestGeneration,
            effectiveKind = effectiveKind,
            isWaitingForNetwork = waitingForNetwork,
            isAutoRetrying = ep.currentlyRetrying,
            isRetryScheduled = ep.retryScheduled,
            isUserCancelled = ep.userCancelled,
            attemptCount = ep.totalAutoAttempts,
            maxAttempts = HARD_MAX_AUTO_ATTEMPTS,
            nextRetryDelayMs = ep.nextRetryDelayMs,
        )
    }

    private fun computeBackoffDelayMs(error: PageLoadError, sameNetworkAttemptIdx: Int): Long {
        if (sameNetworkAttemptIdx > 0) {
            return SECOND_RETRY_DELAY_MS
        }
        return when (error.kind) {
            PageLoadErrorKind.DNS_FAILURE -> DNS_FIRST_RETRY_DELAY_MS
            PageLoadErrorKind.OFFLINE -> FAST_TRANSIENT_RETRY_DELAY_MS
            PageLoadErrorKind.TRANSIENT_NETWORK -> {
                val raw = error.rawErrorName
                if (
                    raw.contains("NETWORK_CHANGED", ignoreCase = true) ||
                    raw.contains("CONNECTION_RESET", ignoreCase = true) ||
                    raw.contains("QUIC_PROTOCOL_ERROR", ignoreCase = true) ||
                    raw.contains("CONNECTION_ABORTED", ignoreCase = true)
                ) {
                    FAST_TRANSIENT_RETRY_DELAY_MS
                } else {
                    STANDARD_TRANSIENT_RETRY_DELAY_MS
                }
            }
            else -> STANDARD_TRANSIENT_RETRY_DELAY_MS
        }
    }

    companion object {
        const val HARD_MAX_AUTO_ATTEMPTS = 4
        const val MAX_SAME_NETWORK_TRANSIENT_ATTEMPTS = 2
        const val MAX_SAME_NETWORK_DNS_ATTEMPTS = 1
        const val CONNECTIVITY_RECOVERY_DEBOUNCE_MS = 400L
        const val FAST_TRANSIENT_RETRY_DELAY_MS = 900L
        const val DNS_FIRST_RETRY_DELAY_MS = 1_200L
        const val STANDARD_TRANSIENT_RETRY_DELAY_MS = 1_500L
        const val SECOND_RETRY_DELAY_MS = 3_500L
    }
}
