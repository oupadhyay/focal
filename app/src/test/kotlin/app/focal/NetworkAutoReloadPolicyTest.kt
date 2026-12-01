package app.focal

import app.focal.engine.api.PageLoadError
import app.focal.engine.api.PageLoadErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkAutoReloadPolicyTest {

    private val onlineWifi = NetworkSnapshot(
        state = NetworkValidationState.VALIDATED_ONLINE,
        networkHandle = 101L,
        isMetered = false,
    )
    private val onlineCell = NetworkSnapshot(
        state = NetworkValidationState.VALIDATED_ONLINE,
        networkHandle = 202L,
        isMetered = true,
    )
    private val offline = NetworkSnapshot(
        state = NetworkValidationState.OFFLINE,
        networkHandle = 0L,
        isMetered = false,
    )
    private val captivePortal = NetworkSnapshot(
        state = NetworkValidationState.CAPTIVE_PORTAL,
        networkHandle = 303L,
        isMetered = false,
    )

    private fun sampleError(
        url: String = "https://example.com/article",
        kind: PageLoadErrorKind = PageLoadErrorKind.TRANSIENT_NETWORK,
        rawName: String = "net::ERR_NETWORK_CHANGED",
        isAutoReloadEligible: Boolean = true,
        isPostResubmission: Boolean = false,
        generation: Long = 1L,
    ): PageLoadError = PageLoadError(
        url = url,
        domain = "example.com",
        errorCode = -1,
        rawErrorName = rawName,
        kind = kind,
        isRetryable = true,
        isAutoReloadEligible = isAutoReloadEligible,
        isPostResubmission = isPostResubmission,
        navigationGeneration = generation,
        occurredAtEpochMs = 1_000L,
    )

    @Test
    fun offlineFailure_doesNotPollAndReloadsOnceValidatedOnline() {
        val policy = NetworkAutoReloadPolicy()
        val err = sampleError(kind = PageLoadErrorKind.OFFLINE, rawName = "net::ERR_INTERNET_DISCONNECTED")

        val (d1, ui1) = policy.onMainFrameLoadFailed("tab1", err, offline, appInForeground = true, isActiveTab = true)
        assertEquals(AutoReloadDecision.DoNothing, d1)
        assertEquals(PageLoadErrorKind.OFFLINE, ui1.effectiveKind)
        assertTrue(ui1.isWaitingForNetwork)

        // Captive portal must still wait (never auto-reload behind sign-in wall)
        val (d2, ui2) = policy.onConnectivityChanged("tab1", captivePortal, appInForeground = true)
        assertEquals(AutoReloadDecision.DoNothing, d2)
        assertEquals(PageLoadErrorKind.CAPTIVE_PORTAL, ui2?.effectiveKind)
        assertTrue(ui2?.isWaitingForNetwork == true)

        // Validated online triggers single debounced retry
        val (d3, ui3) = policy.onConnectivityChanged("tab1", onlineWifi, appInForeground = true)
        assertTrue(d3 is AutoReloadDecision.ScheduleRetry)
        val sched = d3 as AutoReloadDecision.ScheduleRetry
        assertEquals(NetworkAutoReloadPolicy.CONNECTIVITY_RECOVERY_DEBOUNCE_MS, sched.delayMs)
        assertEquals(1L, sched.expectedGeneration)
        assertTrue(ui3?.isRetryScheduled == true)
    }

    @Test
    fun transientError_usesFastThenBackedOffRetries_andStopsUntilNetworkSwitch() {
        val policy = NetworkAutoReloadPolicy()

        // Attempt 1: fast 900ms for ERR_NETWORK_CHANGED
        val (d1, _) = policy.onMainFrameLoadFailed(
            "tab1",
            sampleError(generation = 1L, rawName = "net::ERR_NETWORK_CHANGED"),
            onlineWifi,
            appInForeground = true,
            isActiveTab = true,
        )
        assertEquals(NetworkAutoReloadPolicy.FAST_TRANSIENT_RETRY_DELAY_MS, (d1 as AutoReloadDecision.ScheduleRetry).delayMs)
        assertTrue(policy.markRetryExecuting("tab1", expectedGeneration = 1L, network = onlineWifi).first)

        // Attempt 2: backed off 3500ms on same Wi-Fi handle
        val (d2, _) = policy.onMainFrameLoadFailed(
            "tab1",
            sampleError(generation = 2L, rawName = "net::ERR_CONNECTION_TIMED_OUT"),
            onlineWifi,
            appInForeground = true,
            isActiveTab = true,
        )
        assertEquals(NetworkAutoReloadPolicy.SECOND_RETRY_DELAY_MS, (d2 as AutoReloadDecision.ScheduleRetry).delayMs)
        assertTrue(policy.markRetryExecuting("tab1", expectedGeneration = 2L, network = onlineWifi).first)

        // Attempt 3 on same network handle: STOPS (no infinite loop!)
        val (d3, _) = policy.onMainFrameLoadFailed(
            "tab1",
            sampleError(generation = 3L, rawName = "net::ERR_CONNECTION_TIMED_OUT"),
            onlineWifi,
            appInForeground = true,
            isActiveTab = true,
        )
        assertEquals(AutoReloadDecision.DoNothing, d3)

        // Switching to cellular handle unlocks a fresh retry
        val (d4, _) = policy.onConnectivityChanged("tab1", onlineCell, appInForeground = true)
        assertTrue(d4 is AutoReloadDecision.ScheduleRetry)
        assertEquals(3L, (d4 as AutoReloadDecision.ScheduleRetry).expectedGeneration)
    }

    @Test
    fun dnsFailure_retriesAtMostOnceOnStableNetwork_toPreventDeadDomainLoop() {
        val policy = NetworkAutoReloadPolicy()
        val dnsErr1 = sampleError(
            url = "https://nonexistent-domain-12345.invalid/",
            kind = PageLoadErrorKind.DNS_FAILURE,
            rawName = "net::ERR_NAME_NOT_RESOLVED",
            generation = 1L,
        )

        val (d1, _) = policy.onMainFrameLoadFailed("tab1", dnsErr1, onlineWifi, appInForeground = true, isActiveTab = true)
        assertEquals(NetworkAutoReloadPolicy.DNS_FIRST_RETRY_DELAY_MS, (d1 as AutoReloadDecision.ScheduleRetry).delayMs)
        assertTrue(policy.markRetryExecuting("tab1", expectedGeneration = 1L, network = onlineWifi).first)

        val dnsErr2 = dnsErr1.copy(navigationGeneration = 2L)
        val (d2, _) = policy.onMainFrameLoadFailed("tab1", dnsErr2, onlineWifi, appInForeground = true, isActiveTab = true)
        assertEquals(AutoReloadDecision.DoNothing, d2)
    }

    @Test
    fun hardCeilingOfFourAutoAttempts_isNeverExceeded() {
        val policy = NetworkAutoReloadPolicy()
        var gen = 1L
        val handles = listOf(10L, 20L, 30L, 40L, 50L)

        for (i in 0 until 4) {
            val snap = NetworkSnapshot(NetworkValidationState.VALIDATED_ONLINE, networkHandle = handles[i])
            val (d, _) = policy.onMainFrameLoadFailed(
                "tab1",
                sampleError(generation = gen),
                snap,
                appInForeground = true,
                isActiveTab = true,
            )
            assertTrue("Attempt ${i + 1} should schedule", d is AutoReloadDecision.ScheduleRetry)
            assertTrue(policy.markRetryExecuting("tab1", expectedGeneration = gen, network = snap).first)
            gen++
        }

        // 5th attempt even on brand-new network handle must be blocked by HARD_MAX_AUTO_ATTEMPTS = 4
        val newNet = NetworkSnapshot(NetworkValidationState.VALIDATED_ONLINE, networkHandle = handles[4])
        val (d5, _) = policy.onMainFrameLoadFailed(
            "tab1",
            sampleError(generation = gen),
            newNet,
            appInForeground = true,
            isActiveTab = true,
        )
        assertEquals(AutoReloadDecision.DoNothing, d5)
        val (d6, _) = policy.onConnectivityChanged("tab1", onlineCell, appInForeground = true)
        assertEquals(AutoReloadDecision.DoNothing, d6)
    }

    @Test
    fun postResubmissionAndSslErrors_neverAutoReload() {
        val policy = NetworkAutoReloadPolicy()
        val postErr = sampleError(
            kind = PageLoadErrorKind.NON_RETRYABLE_NETWORK,
            rawName = "net::ERR_CACHE_MISS",
            isAutoReloadEligible = false,
            isPostResubmission = true,
        )
        val (dPost, _) = policy.onMainFrameLoadFailed("tab1", postErr, onlineWifi, appInForeground = true, isActiveTab = true)
        assertEquals(AutoReloadDecision.DoNothing, dPost)
        assertEquals(AutoReloadDecision.DoNothing, policy.onConnectivityChanged("tab1", onlineCell, appInForeground = true).first)

        val sslErr = sampleError(
            kind = PageLoadErrorKind.SSL_ERROR,
            rawName = "SSL_DATE_INVALID",
            isAutoReloadEligible = false,
        )
        val (dSsl, _) = policy.onMainFrameLoadFailed("tab2", sslErr, onlineWifi, appInForeground = true, isActiveTab = true)
        assertEquals(AutoReloadDecision.DoNothing, dSsl)
    }

    @Test
    fun userCancel_suppressesAllAutoRetriesUntilManualRetry() {
        val policy = NetworkAutoReloadPolicy()
        val (d1, _) = policy.onMainFrameLoadFailed("tab1", sampleError(generation = 1L), onlineWifi, appInForeground = true, isActiveTab = true)
        assertTrue(d1 is AutoReloadDecision.ScheduleRetry)

        val cancelledUi = policy.onUserCancelledAutoRetry("tab1")
        assertTrue(cancelledUi?.isUserCancelled == true)
        assertFalse(policy.markRetryExecuting("tab1", expectedGeneration = 1L, network = onlineWifi).first)
        assertEquals(AutoReloadDecision.DoNothing, policy.onConnectivityChanged("tab1", onlineCell, appInForeground = true).first)

        // Manual retry resets episode cleanly
        policy.onManualRetryStarted("tab1")
        val (dAfterManual, _) = policy.onMainFrameLoadFailed("tab1", sampleError(generation = 2L), onlineCell, appInForeground = true, isActiveTab = true)
        assertTrue(dAfterManual is AutoReloadDecision.ScheduleRetry)
    }

    @Test
    fun backgroundTabOrBackgroundApp_neverAutoReloadsUntilFocused() {
        val policy = NetworkAutoReloadPolicy()
        val (dBgTab, _) = policy.onMainFrameLoadFailed(
            "bgTab",
            sampleError(generation = 5L),
            onlineWifi,
            appInForeground = true,
            isActiveTab = false,
        )
        assertEquals(AutoReloadDecision.DoNothing, dBgTab)

        // Focusing bgTab in foreground triggers lazy recovery immediately
        val (dFocus, _) = policy.onActiveTabOrForegroundResumed("bgTab", onlineWifi, appInForeground = true)
        assertTrue(dFocus is AutoReloadDecision.ScheduleRetry)
        assertEquals(5L, (dFocus as AutoReloadDecision.ScheduleRetry).expectedGeneration)
    }
}
