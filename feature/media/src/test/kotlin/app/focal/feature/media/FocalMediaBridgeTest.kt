package app.focal.feature.media

import app.focal.engine.api.ActiveMediaSessionInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FocalMediaBridgeTest {

    @Before
    fun setUp() {
        FocalMediaBridge.clearAll()
    }

    @After
    fun tearDown() {
        FocalMediaBridge.clearAll()
    }

    private fun sampleMedia(
        title: String = "Deep Dive Podcast",
        domain: String = "youtube.com",
        isPlaying: Boolean = true,
        currentTimeSec: Float = 12f,
    ) = ActiveMediaSessionInfo(
        title = title,
        domain = domain,
        isPlaying = isPlaying,
        playbackRate = 1.0f,
        hasVideoElement = true,
        durationSec = 1800f,
        currentTimeSec = currentTimeSec,
    )

    @Test
    fun dismissBackgroundPlayingTab_hidesDockWithoutKillingSystemMediaOrResurrectingOnTimeUpdate() {
        FocalMediaBridge.onSelectedTabChanged("tab-article")
        FocalMediaBridge.updateActiveMedia("tab-audio", sampleMedia(currentTimeSec = 10f))

        assertEquals("tab-audio", FocalMediaBridge.activeMedia.value?.sessionTabId)
        assertEquals("tab-audio", FocalMediaBridge.dockMedia.value?.sessionTabId)

        // User swipes away the floating mini-player while reading another tab
        FocalMediaBridge.dismissMiniPlayer()

        // Dock pill is hidden immediately, while Media3 system session stays live
        assertNull(FocalMediaBridge.dockMedia.value)
        assertEquals("tab-audio", FocalMediaBridge.activeMedia.value?.sessionTabId)

        // Subsequent 1-second timeupdate ticks MUST NOT resurrect the dismissed mini-player
        FocalMediaBridge.updateActiveMedia("tab-audio", sampleMedia(currentTimeSec = 11f))
        FocalMediaBridge.updateActiveMedia("tab-audio", sampleMedia(currentTimeSec = 12f))
        assertNull(FocalMediaBridge.dockMedia.value)
        assertEquals(12f, FocalMediaBridge.activeMedia.value?.media?.currentTimeSec)

        // Switching to a third tab also keeps the dismissed audio hidden
        FocalMediaBridge.onSelectedTabChanged("tab-third")
        assertNull(FocalMediaBridge.dockMedia.value)
    }

    @Test
    fun dismissedTab_reappearsWhenNewTrackStartsOrMediaEndsAndRestarts() {
        FocalMediaBridge.onSelectedTabChanged("tab-article")
        FocalMediaBridge.updateActiveMedia("tab-audio", sampleMedia(title = "Episode 1"))
        FocalMediaBridge.dismissMiniPlayer()
        assertNull(FocalMediaBridge.dockMedia.value)

        // Next episode / track starts in the same tab -> mini-player reappears cleanly
        FocalMediaBridge.updateActiveMedia("tab-audio", sampleMedia(title = "Episode 2"))
        assertEquals("Episode 2", FocalMediaBridge.dockMedia.value?.media?.title)

        // Dismiss again, then end media and start fresh -> reappears cleanly
        FocalMediaBridge.dismissMiniPlayer()
        assertNull(FocalMediaBridge.dockMedia.value)
        FocalMediaBridge.updateActiveMedia("tab-audio", null)
        FocalMediaBridge.updateActiveMedia("tab-audio", sampleMedia(title = "Episode 2"))
        assertNotNull(FocalMediaBridge.dockMedia.value)
    }

    @Test
    fun dismissedPausedMedia_reappearsWhenExplicitlyResumed() {
        FocalMediaBridge.onSelectedTabChanged("tab-article")
        FocalMediaBridge.updateActiveMedia("tab-audio", sampleMedia(isPlaying = false))
        FocalMediaBridge.dismissMiniPlayer()
        assertNull(FocalMediaBridge.dockMedia.value)

        // Still paused -> stays hidden
        FocalMediaBridge.updateActiveMedia("tab-audio", sampleMedia(isPlaying = false, currentTimeSec = 25f))
        assertNull(FocalMediaBridge.dockMedia.value)

        // User explicitly hits Play again -> mini-player returns
        FocalMediaBridge.updateActiveMedia("tab-audio", sampleMedia(isPlaying = true, currentTimeSec = 26f))
        assertEquals("tab-audio", FocalMediaBridge.dockMedia.value?.sessionTabId)
    }

    @Test
    fun dismissingOneTab_stillAllowsDifferentPlayingTabToAppear() {
        FocalMediaBridge.onSelectedTabChanged("tab-article")
        FocalMediaBridge.updateActiveMedia("tab-audio-1", sampleMedia(title = "Music Stream"))
        FocalMediaBridge.dismissMiniPlayer()
        assertNull(FocalMediaBridge.dockMedia.value)

        FocalMediaBridge.updateActiveMedia("tab-audio-2", sampleMedia(title = "Keynote Video", domain = "vimeo.com"))
        assertEquals("tab-audio-2", FocalMediaBridge.dockMedia.value?.sessionTabId)
        assertEquals("Keynote Video", FocalMediaBridge.dockMedia.value?.media?.title)
    }

    @Test
    fun swipePhysics_supportsLeftAndRightThresholdsAndRejectsShortOrOppositeCancels() {
        val widthPx = 720
        val minThresholdPx = 216f // 72dp @ 3x
        val flingVelPx = 1950f // 650dp/s @ 3x
        val minFlingOffsetPx = 48f // 16dp @ 3x

        // Past 35% width (252px) left or right -> dismiss even at 0 velocity
        assertTrue(MediaMiniPlayerSwipePhysics.shouldDismiss(-260f, 0f, widthPx, minThresholdPx, flingVelPx, minFlingOffsetPx))
        assertTrue(MediaMiniPlayerSwipePhysics.shouldDismiss(260f, 0f, widthPx, minThresholdPx, flingVelPx, minFlingOffsetPx))

        // Quick aligned flick past 16dp -> dismiss
        assertTrue(MediaMiniPlayerSwipePhysics.shouldDismiss(-60f, -2200f, widthPx, minThresholdPx, flingVelPx, minFlingOffsetPx))
        assertTrue(MediaMiniPlayerSwipePhysics.shouldDismiss(60f, 2200f, widthPx, minThresholdPx, flingVelPx, minFlingOffsetPx))

        // Tiny drag without fling -> snap back
        assertFalse(MediaMiniPlayerSwipePhysics.shouldDismiss(-80f, -200f, widthPx, minThresholdPx, flingVelPx, minFlingOffsetPx))

        // Opposite-direction flick (user changed mind and pulled back) -> snap back
        assertFalse(MediaMiniPlayerSwipePhysics.shouldDismiss(-90f, 2400f, widthPx, minThresholdPx, flingVelPx, minFlingOffsetPx))

        // Exit target follows swipe direction past pill width
        assertTrue(MediaMiniPlayerSwipePhysics.dismissExitTargetPx(-120f, -500f, widthPx, 288f) <= -1000f)
        assertTrue(MediaMiniPlayerSwipePhysics.dismissExitTargetPx(120f, 500f, widthPx, 288f) >= 1000f)
    }

    @Test
    fun privateApertureMedia_isHiddenFromRegularDockAndRedactedForExternalMedia3() {
        FocalMediaBridge.onApertureChanged(isPrivateAperture = false)
        FocalMediaBridge.onSelectedTabChanged("regular-tab")
        FocalMediaBridge.updateActiveMedia(
            tabId = "private-tab",
            info = sampleMedia(title = "Confidential Lecture", domain = "secret.example.org", isPlaying = true),
            isPrivate = true,
        )

        // Regular aperture dock MUST NEVER expose private tab media
        assertNull(FocalMediaBridge.dockMedia.value)

        // Active system session stays alive for playback controls, but metadata is strictly redacted
        val active = FocalMediaBridge.activeMedia.value
        assertNotNull(active)
        assertEquals("private-tab", active?.sessionTabId)
        assertTrue(active?.isPrivate == true)
        assertEquals(
            "Private Media" to "Private Aperture",
            FocalMediaBridge.resolveExternalMediaMetadata(active),
        )

        // Entering Private Aperture reveals the private tab in the dock
        FocalMediaBridge.onApertureChanged(isPrivateAperture = true)
        assertEquals("private-tab", FocalMediaBridge.dockMedia.value?.sessionTabId)
        assertTrue(FocalMediaBridge.dockMedia.value?.isPrivate == true)

        // Switching back to Regular Aperture hides it again immediately
        FocalMediaBridge.onApertureChanged(isPrivateAperture = false)
        assertNull(FocalMediaBridge.dockMedia.value)
    }

    @Test
    fun dispatchCommands_respectExplicitTargetTabIdOverDifferentDockTabAndClearHandlersCleansUp() {
        var toggledTab: String? = null
        var toggledPlay: Boolean? = null
        var rateTab: String? = null
        var rateValue: Float? = null
        var pipTab: String? = null

        FocalMediaBridge.onTogglePlayPauseForTab = { tabId, play ->
            toggledTab = tabId
            toggledPlay = play
        }
        FocalMediaBridge.onPlaybackRateForTab = { tabId, rate ->
            rateTab = tabId
            rateValue = rate
        }
        FocalMediaBridge.onRequestPipForTab = { tabId ->
            pipTab = tabId
        }

        // Playing tab A dismissed from dock; paused tab B remains visible in dock
        FocalMediaBridge.updateActiveMedia("tab-playing", sampleMedia(title = "Live Stream", isPlaying = true))
        FocalMediaBridge.updateActiveMedia("tab-paused", sampleMedia(title = "Paused Clip", isPlaying = false))
        FocalMediaBridge.dismissMiniPlayer("tab-playing")

        assertEquals("tab-playing", FocalMediaBridge.activeMedia.value?.sessionTabId)
        assertEquals("tab-paused", FocalMediaBridge.dockMedia.value?.sessionTabId)

        // Media3 external command passes activeMedia.sessionTabId explicitly -> hits tab-playing, NOT tab-paused!
        FocalMediaBridge.dispatchTogglePlayPause(play = false, targetTabId = FocalMediaBridge.activeMedia.value?.sessionTabId)
        FocalMediaBridge.dispatchPlaybackRate(rate = 1.5f, targetTabId = FocalMediaBridge.activeMedia.value?.sessionTabId)
        FocalMediaBridge.dispatchRequestPip(targetTabId = "tab-playing")

        assertEquals("tab-playing", toggledTab)
        assertEquals(false, toggledPlay)
        assertEquals("tab-playing", rateTab)
        assertEquals(1.5f, rateValue)
        assertEquals("tab-playing", pipTab)

        // Clearing handlers prevents ViewModel leaks
        FocalMediaBridge.clearMediaHandlers()
        assertNull(FocalMediaBridge.onTogglePlayPauseForTab)
        assertNull(FocalMediaBridge.onPlaybackRateForTab)
        assertNull(FocalMediaBridge.onRequestPipForTab)
        assertNull(FocalMediaBridge.onTogglePlayPauseCommand)
        assertNull(FocalMediaBridge.onPlaybackRateCommand)
    }

    @Test
    fun mediaControllerAccessPolicy_allowsOwnAppSystemAndTrustedControllersAndBlocksUntrustedThirdParties() {
        // Own app with matching UID -> allowed
        assertTrue(
            FocalMediaBridge.isTrustedMediaController(
                ownPackageName = "app.focal",
                ownUid = 10234,
                callerPackageName = "app.focal",
                callerUid = 10234,
                isControllerTrusted = false,
                isSystemManagerTrusted = false,
            ),
        )
        // System UID (e.g. SystemUI / Bluetooth / Telecom < 10000) -> allowed
        assertTrue(
            FocalMediaBridge.isTrustedMediaController(
                ownPackageName = "app.focal",
                ownUid = 10234,
                callerPackageName = "com.android.systemui",
                callerUid = 1000,
                isControllerTrusted = false,
                isSystemManagerTrusted = false,
            ),
        )
        // Trusted media controller (e.g. Android Auto / Wear / NotificationListener) -> allowed
        assertTrue(
            FocalMediaBridge.isTrustedMediaController(
                ownPackageName = "app.focal",
                ownUid = 10234,
                callerPackageName = "com.google.android.projection.gearhead",
                callerUid = 10199,
                isControllerTrusted = true,
                isSystemManagerTrusted = false,
            ),
        )
        // Untrusted third-party app -> BLOCKED
        assertFalse(
            FocalMediaBridge.isTrustedMediaController(
                ownPackageName = "app.focal",
                ownUid = 10234,
                callerPackageName = "com.evil.spyware",
                callerUid = 10455,
                isControllerTrusted = false,
                isSystemManagerTrusted = false,
            ),
        )
        // Spoofed package name from a different app UID -> BLOCKED
        assertFalse(
            FocalMediaBridge.isTrustedMediaController(
                ownPackageName = "app.focal",
                ownUid = 10234,
                callerPackageName = "app.focal",
                callerUid = 10999,
                isControllerTrusted = false,
                isSystemManagerTrusted = false,
            ),
        )
    }
}
