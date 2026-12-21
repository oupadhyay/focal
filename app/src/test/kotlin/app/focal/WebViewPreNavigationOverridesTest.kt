package app.focal

import android.app.Application
import android.content.Context
import android.net.Uri
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Bundle
import android.webkit.TestWebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.focal.adblock.AdblockController
import app.focal.adblock.BlockDecision
import app.focal.adblock.CleanedUrlResult
import app.focal.database.FocalDatabase
import app.focal.database.OriginOverrideDao
import app.focal.database.OriginOverrideEntity
import app.focal.design.FocalBrowserSettings
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.ExternalAppNavigationRequest
import app.focal.engine.api.OriginKeyNormalizer
import app.focal.engine.api.OriginOverrideLookup
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.SiteThemeMode
import app.focal.engine.webview.WebViewBrowserEngine
import app.focal.engine.webview.WebViewSession
import app.focal.feature.media.FocalMediaBridge
import app.focal.sync.InMemorySyncStateStore
import app.focal.sync.SyncRelaySessionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebViewPreNavigationOverridesTest {

    private val createdSessions = mutableListOf<EngineSession>()
    private val createdEngines = mutableListOf<BrowserEngine>()
    private val createdViewModels = mutableListOf<BrowserSessionViewModel>()
    private val createdScopes = mutableListOf<CoroutineScope>()
    private val createdDbs = mutableListOf<FocalDatabase>()

    @Before
    fun setUp() {
        FocalMediaBridge.clearAll()
        FocalMediaBridge.clearMediaHandlers()
    }

    @After
    fun tearDown() {
        createdSessions.forEach { runCatching { it.dispose() } }
        createdSessions.clear()
        createdEngines.forEach { runCatching { it.shutdown() } }
        createdEngines.clear()
        createdViewModels.forEach { vm ->
            vm.liveSessions.value.values.forEach { runCatching { it.dispose() } }
            vm.viewModelScope.cancel()
        }
        createdViewModels.clear()
        createdScopes.forEach { it.cancel() }
        createdScopes.clear()
        FocalMediaBridge.clearAll()
        FocalMediaBridge.clearMediaHandlers()
        ShadowLooper.idleMainLooper()
        if (createdDbs.isNotEmpty()) {
            Thread.sleep(60L)
            createdDbs.forEach { it.close() }
            createdDbs.clear()
        }
    }

    @Test
    fun loadUrl_appliesAllPersistedOverridesBeforeDispatchAndHandlesDeAmpHostRewrite() {
        val overrides = ConcurrentHashMap<String, OriginOverrides>()
        overrides["example.com"] = OriginOverrides(
            origin = "example.com",
            blockAdsAndTrackers = false,
            siteThemeMode = SiteThemeMode.DARK,
            overridePublisherFonts = true,
            pageZoomPercent = 125,
            javascriptEnabled = false,
            desktopSite = true,
            autoReaderMode = true,
            hiddenCssSelectors = listOf(".ad"),
        )
        overrides["publisher.example"] = OriginOverrides(
            origin = "publisher.example",
            blockAdsAndTrackers = true,
            siteThemeMode = SiteThemeMode.LIGHT,
            pageZoomPercent = 140,
            desktopSite = true,
        )

        val engine = createEngine(regularLookup = mapLookup(overrides))
        val session = trackSession(engine.createSession(isPrivate = false, spaceId = "personal")) as WebViewSession
        val mobileUa = session.webView.settings.userAgentString

        session.loadUrl("https://WWW.Example.COM/article")

        assertNotEquals("Desktop UA must be applied synchronously before load", mobileUa, session.webView.settings.userAgentString)
        assertTrue(session.webView.settings.userAgentString.contains("X11; Linux x86_64"))
        assertFalse(session.webView.settings.javaScriptEnabled)
        assertEquals(125, session.webView.settings.textZoom)
        assertEquals("example.com", session.state.value.domain)
        val active = session.state.value.activeOverrides
        assertNotNull(active)
        assertEquals(SiteThemeMode.DARK, active!!.siteThemeMode)
        assertFalse(active.blockAdsAndTrackers)
        assertTrue(active.overridePublisherFonts)
        assertTrue(active.autoReaderMode)
        assertEquals(listOf(".ad"), active.hiddenCssSelectors)

        // Google AMP viewer URL rewrites host from google.com -> publisher.example;
        // loadUrlInternal must re-resolve overrides for publisher.example before dispatching.
        session.loadUrl("https://www.google.com/amp/s/publisher.example/story")
        assertEquals("publisher.example", session.state.value.domain)
        assertEquals(140, session.webView.settings.textZoom)
        assertTrue(session.webView.settings.javaScriptEnabled)
        assertTrue(session.webView.settings.userAgentString.contains("X11; Linux x86_64"))
        assertEquals(SiteThemeMode.LIGHT, session.state.value.activeOverrides?.siteThemeMode)
    }

    @Test
    fun shouldOverrideUrlLoading_getWithUaChange_reDispatchesOnceWithSecGpcAndLoopGuard() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val overrides = ConcurrentHashMap<String, OriginOverrides>()
        overrides["desktop.example"] = OriginOverrides(
            origin = "desktop.example",
            desktopSite = true,
            pageZoomPercent = 120,
        )

        val engine = createEngine(regularLookup = mapLookup(overrides))
        val session = trackSession(engine.createSession(isPrivate = false, spaceId = "personal")) as WebViewSession
        session.setGlobalPrivacyControl(true)
        val recordingView = RecordingWebView(context)
        val initialMobileUa = recordingView.settings.userAgentString

        // 1st hop: mobile -> desktop GET triggers exactly 1 redispatch with Desktop UA & Sec-GPC: 1
        val firstHandled = session.webView.webViewClient.shouldOverrideUrlLoading(
            recordingView,
            fakeWebResourceRequest(url = "https://desktop.example/p", method = "GET", isForMainFrame = true),
        )
        assertTrue("First GET UA flip must re-dispatch", firstHandled)
        assertEquals(1, recordingView.loadCalls.size)
        val firstCall = recordingView.loadCalls.single()
        assertEquals("https://desktop.example/p", firstCall.url)
        assertEquals("1", firstCall.headers?.get("Sec-GPC"))
        assertNotEquals(initialMobileUa, firstCall.uaAtDispatch)
        assertTrue("Desktop UA must be set BEFORE loadUrl fires", firstCall.uaAtDispatch!!.contains("X11; Linux x86_64"))
        assertEquals(120, recordingView.settings.textZoom)

        // Same-URL repeat BEFORE onPageFinished must NOT redispatch
        val sameUrlRepeat = session.webView.webViewClient.shouldOverrideUrlLoading(
            recordingView,
            fakeWebResourceRequest(url = "https://desktop.example/p", method = "GET", isForMainFrame = true, isRedirect = true),
        )
        assertFalse("Same-URL repeat must not re-dispatch", sameUrlRepeat)
        assertEquals(1, recordingView.loadCalls.size)

        // Oscillating redirect desktop -> mobile -> desktop BEFORE onPageFinished must NOT ping-pong
        val backToMobile = session.webView.webViewClient.shouldOverrideUrlLoading(
            recordingView,
            fakeWebResourceRequest(url = "https://mobile.example/p", method = "GET", isForMainFrame = true, isRedirect = true),
        )
        assertFalse("Oscillating UA flip in same chain must be blocked by loop guard", backToMobile)
        assertEquals(1, recordingView.loadCalls.size)
        assertEquals(initialMobileUa, recordingView.settings.userAgentString)

        val backToDesktop = session.webView.webViewClient.shouldOverrideUrlLoading(
            recordingView,
            fakeWebResourceRequest(url = "https://desktop.example/p", method = "GET", isForMainFrame = true, isRedirect = true),
        )
        assertFalse("Second flip in same chain must stay blocked", backToDesktop)
        assertEquals(1, recordingView.loadCalls.size)

        // onPageStarted MUST NOT reset loop guard
        session.webView.webViewClient.onPageStarted(recordingView, "https://desktop.example/p", null)
        val afterStartOscillation = session.webView.webViewClient.shouldOverrideUrlLoading(
            recordingView,
            fakeWebResourceRequest(url = "https://mobile.example/p", method = "GET", isForMainFrame = true, isRedirect = true),
        )
        assertFalse("onPageStarted must NOT reset loop guard", afterStartOscillation)
        assertEquals(1, recordingView.loadCalls.size)

        // Non-error onPageFinished resets loop guard -> next legitimate link tap re-dispatches cleanly
        session.webView.webViewClient.onPageFinished(recordingView, "https://mobile.example/p")
        val nextTapHandled = session.webView.webViewClient.shouldOverrideUrlLoading(
            recordingView,
            fakeWebResourceRequest(url = "https://desktop.example/next", method = "GET", isForMainFrame = true, hasGesture = true),
        )
        assertTrue("After onPageFinished, next GET UA flip must re-dispatch cleanly", nextTapHandled)
        assertEquals(2, recordingView.loadCalls.size)
        assertEquals("https://desktop.example/next", recordingView.loadCalls.last().url)
    }

    @Test
    fun uaRedispatchGuard_recoversAfterDownloadAbortStopLoadingAndMainFrameErrorsWithoutWeakeningLoopGuard() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val overrides = ConcurrentHashMap<String, OriginOverrides>()
        overrides["desktop.example"] = OriginOverrides(
            origin = "desktop.example",
            desktopSite = true,
            pageZoomPercent = 120,
        )

        val engine = createEngine(regularLookup = mapLookup(overrides))
        val session = trackSession(engine.createSession(isPrivate = false, spaceId = "personal")) as WebViewSession
        val recordingView = RecordingWebView(context)
        val mobileUa = recordingView.settings.userAgentString

        // (a) Download-aborted navigation: mobile -> desktop.example/report.pdf re-dispatches with Desktop UA,
        // then DownloadListener fires (no onPageFinished!). Guard MUST reset so next mobile link re-dispatches cleanly.
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://desktop.example/report.pdf", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(1, recordingView.loadCalls.size)
        assertTrue(recordingView.loadCalls.last().uaAtDispatch!!.contains("X11; Linux x86_64"))

        val downloadListener = shadowOf(session.webView).downloadListener
        assertNotNull("DownloadListener must be installed on WebViewSession", downloadListener)
        downloadListener.onDownloadStart(
            "https://desktop.example/report.pdf",
            recordingView.settings.userAgentString,
            "attachment; filename=\"report.pdf\"",
            "application/pdf",
            4096L,
        )

        // Next link tap to mobile news.example MUST re-dispatch back to Mobile UA
        assertTrue(
            "After DownloadListener abort, uaRedispatchGuard must reset for the next UA-flip link tap",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://news.example/story", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(2, recordingView.loadCalls.size)
        assertEquals(mobileUa, recordingView.loadCalls.last().uaAtDispatch)

        // Redirect-loop protection MUST remain intact within this new navigation chain
        assertFalse(
            "Loop guard must still block an immediate redirect flip in the same chain",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://desktop.example/bounce", method = "GET", isForMainFrame = true, isRedirect = true),
            ),
        )
        assertEquals(2, recordingView.loadCalls.size)

        // (b) stopLoading() aborts an in-flight navigation -> guard MUST reset for next link tap
        session.stopLoading()
        assertTrue(
            "After stopLoading(), uaRedispatchGuard must reset for the next UA-flip link tap",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://mobile.example/after-stop", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(3, recordingView.loadCalls.size)
        assertEquals(mobileUa, recordingView.loadCalls.last().uaAtDispatch)

        // (c) Subframe onReceivedError MUST NOT reset guard, whereas main-frame non-fallback onReceivedError MUST reset it
        // Simulate Chromium starting the navigation (advances navigationGeneration past stopLoading without resetting guard)
        session.webView.webViewClient.onPageStarted(recordingView, "https://mobile.example/after-stop", null)
        session.webView.webViewClient.onReceivedError(
            recordingView,
            fakeWebResourceRequest(url = "https://sub.example/pixel.png", method = "GET", isForMainFrame = false),
            TestWebResourceError(WebViewClient.ERROR_HOST_LOOKUP, "net::ERR_NAME_NOT_RESOLVED"),
        )
        assertFalse(
            "Subframe error must NOT reset uaRedispatchGuard",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://desktop.example/still-blocked", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(3, recordingView.loadCalls.size)

        // Now deliver a main-frame non-fallback error -> guard resets!
        session.webView.webViewClient.onReceivedError(
            recordingView,
            fakeWebResourceRequest(url = "https://desktop.example/still-blocked", method = "GET", isForMainFrame = true),
            TestWebResourceError(WebViewClient.ERROR_HOST_LOOKUP, "net::ERR_NAME_NOT_RESOLVED"),
        )
        assertTrue(
            "Main-frame onReceivedError must reset uaRedispatchGuard for the next UA-flip tap",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://mobile.example/after-err", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(4, recordingView.loadCalls.size)
        assertEquals(mobileUa, recordingView.loadCalls.last().uaAtDispatch)

        // (d) Third-party SSL error MUST NOT reset guard, whereas matching main-frame SSL error MUST reset it
        // Complete the navigation from step (c) cleanly before starting the SSL error test chain
        session.webView.webViewClient.onPageStarted(recordingView, "https://mobile.example/after-err", null)
        session.webView.webViewClient.onPageFinished(recordingView, "https://mobile.example/after-err")
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://desktop.example/ssl-target", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(5, recordingView.loadCalls.size)
        session.webView.webViewClient.onPageStarted(recordingView, "https://desktop.example/ssl-target", null)

        @Suppress("DEPRECATION")
        val thirdPartyCert = SslCertificate("tracker.example", "Test CA", "2026-01-01", "2027-01-01")
        session.webView.webViewClient.onReceivedSslError(
            recordingView,
            null,
            SslError(SslError.SSL_UNTRUSTED, thirdPartyCert, "https://tracker.example/beacon.js"),
        )
        assertFalse(
            "Third-party non-main-frame SSL error must NOT reset uaRedispatchGuard",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://mobile.example/ssl-blocked", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(5, recordingView.loadCalls.size)

        @Suppress("DEPRECATION")
        val mainFrameCert = SslCertificate("desktop.example", "Test CA", "2026-01-01", "2027-01-01")
        session.webView.webViewClient.onReceivedSslError(
            recordingView,
            null,
            SslError(SslError.SSL_UNTRUSTED, mainFrameCert, "https://desktop.example/ssl-target"),
        )
        assertTrue(
            "Matching main-frame onReceivedSslError must reset uaRedispatchGuard",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://desktop.example/after-ssl", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(6, recordingView.loadCalls.size)
    }

    @Test
    fun uaRedispatchGuard_recoversAfterShouldOverrideAbortsAndUnhandledDownloadWithoutWeakeningLoopGuard() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val overrides = ConcurrentHashMap<String, OriginOverrides>()
        overrides["desktop.example"] = OriginOverrides(
            origin = "desktop.example",
            desktopSite = true,
            pageZoomPercent = 120,
        )

        val engine = createEngine(regularLookup = mapLookup(overrides))
        val session = trackSession(engine.createSession(isPrivate = false, spaceId = "personal")) as WebViewSession
        val recordingView = RecordingWebView(context)
        val mobileUa = recordingView.settings.userAgentString
        val downloadListener = shadowOf(session.webView).downloadListener!!

        // (1) handledExternally == true (HTTP(S) Android App Link)
        // Start: UA=Mobile, guard=0, calls=0
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://desktop.example/share", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(1, recordingView.loadCalls.size)
        assertTrue(recordingView.loadCalls.last().uaAtDispatch!!.contains("X11; Linux x86_64"))
        // UA=Desktop, guard=1

        session.setExternalAppNavigationInterceptor { req ->
            !req.isCustomScheme && req.url.startsWith("https://open.spotify.com/")
        }
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(
                    url = "https://open.spotify.com/track/123",
                    method = "GET",
                    isForMainFrame = true,
                    isRedirect = true,
                ),
            ),
        )
        session.setExternalAppNavigationInterceptor(null)
        assertEquals(1, recordingView.loadCalls.size)
        // UA=Desktop, guard=0 after reset

        assertTrue(
            "After handledExternally abort, uaRedispatchGuard must reset for next UA-flip link tap",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://news.example/story", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(2, recordingView.loadCalls.size)
        assertEquals(mobileUa, recordingView.loadCalls.last().uaAtDispatch)
        // UA=Mobile, guard=1

        // Loop guard still intact within this chain
        assertFalse(
            "Loop guard must still block immediate redirect flip in same chain",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(
                    url = "https://desktop.example/loop1",
                    method = "GET",
                    isForMainFrame = true,
                    isRedirect = true,
                ),
            ),
        )
        assertEquals(2, recordingView.loadCalls.size)
        // UA=Desktop (applied before guard rejected), guard=1

        // (2) Main-frame custom external schemes (mailto: with interceptor AND intent:// with null interceptor)
        val customReqs = mutableListOf<ExternalAppNavigationRequest>()
        session.setExternalAppNavigationInterceptor { req ->
            customReqs += req
            true
        }
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(
                    url = "mailto:support@example.com",
                    method = "GET",
                    isForMainFrame = true,
                    isRedirect = true,
                ),
            ),
        )
        assertEquals(1, customReqs.size)
        assertTrue(customReqs.single().isCustomScheme)
        session.setExternalAppNavigationInterceptor(null)
        // UA=Desktop, guard=0

        assertTrue(
            "After custom scheme mailto: abort, uaRedispatchGuard must reset",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://mobile.example/after-mailto", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(3, recordingView.loadCalls.size)
        assertEquals(mobileUa, recordingView.loadCalls.last().uaAtDispatch)
        // UA=Mobile, guard=1

        // Unhandled custom scheme (null interceptor) must also reset
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(
                    url = "intent://details?id=app.focal#Intent;scheme=market;end",
                    method = "GET",
                    isForMainFrame = true,
                    isRedirect = true,
                ),
            ),
        )
        // UA=Mobile, guard=0

        assertTrue(
            "After unhandled intent:// custom scheme abort, uaRedispatchGuard must reset",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://desktop.example/after-intent", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(4, recordingView.loadCalls.size)
        assertTrue(recordingView.loadCalls.last().uaAtDispatch!!.contains("X11; Linux x86_64"))
        // UA=Desktop, guard=1

        // (3) Main-frame downloadable data: URI & main-frame blob: download in shouldOverrideUrlLoading
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(
                    url = "data:application/pdf;base64,JVBERi0xLjQ=",
                    method = "GET",
                    isForMainFrame = true,
                    isRedirect = true,
                ),
            ),
        )
        assertEquals(4, recordingView.loadCalls.size)
        // UA=Desktop, guard=0

        assertTrue(
            "After downloadable data: URI abort, uaRedispatchGuard must reset",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://mobile.example/after-data", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(5, recordingView.loadCalls.size)
        assertEquals(mobileUa, recordingView.loadCalls.last().uaAtDispatch)
        // UA=Mobile, guard=1

        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(
                    url = "blob:https://desktop.example/550e8400-e29b-41d4-a716-446655440000",
                    method = "GET",
                    isForMainFrame = true,
                    isRedirect = true,
                ),
            ),
        )
        assertEquals(5, recordingView.loadCalls.size)
        // UA=Mobile, guard=0

        assertTrue(
            "After main-frame blob: download abort, uaRedispatchGuard must reset",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://desktop.example/after-blob", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(6, recordingView.loadCalls.size)
        assertTrue(recordingView.loadCalls.last().uaAtDispatch!!.contains("X11; Linux x86_64"))
        // UA=Desktop, guard=1

        // (4) Unhandled DownloadListener URL (misses all 3 when branches)
        downloadListener.onDownloadStart(
            "ftp://files.example/archive.bin",
            recordingView.settings.userAgentString,
            null,
            "application/octet-stream",
            1024L,
        )
        // UA=Desktop, guard=0

        assertTrue(
            "After unhandled DownloadListener fallback, uaRedispatchGuard must reset",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://mobile.example/after-unhandled-dl", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(7, recordingView.loadCalls.size)
        assertEquals(mobileUa, recordingView.loadCalls.last().uaAtDispatch)
        // UA=Mobile, guard=1

        // (5) Negative loop-guard preservation proofs + positive request.isRedirect blocked-scheme reset
        // Non-redirect blocked scheme (javascript:void(0)) MUST NOT reset guard
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(
                    url = "javascript:void(0)",
                    method = "GET",
                    isForMainFrame = true,
                    isRedirect = false,
                ),
            ),
        )
        assertFalse(
            "Non-redirect javascript:void(0) must NOT weaken uaRedispatchGuard",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(
                    url = "https://desktop.example/blocked-after-js",
                    method = "GET",
                    isForMainFrame = true,
                    isRedirect = true,
                ),
            ),
        )
        assertEquals(7, recordingView.loadCalls.size)
        // UA=Desktop, guard=1

        // Subframe non-HTTP(S) schemes & redirect to blocked scheme MUST NOT reset main-frame guard
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "mailto:sub@example.com", method = "GET", isForMainFrame = false),
            ),
        )
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(
                    url = "blob:https://desktop.example/sub-blob",
                    method = "GET",
                    isForMainFrame = false,
                ),
            ),
        )
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(
                    url = "data:application/pdf;base64,AA==",
                    method = "GET",
                    isForMainFrame = false,
                ),
            ),
        )
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(
                    url = "file:///etc/passwd",
                    method = "GET",
                    isForMainFrame = false,
                    isRedirect = true,
                ),
            ),
        )
        assertFalse(
            "Subframe non-HTTP(S) aborts must NOT reset main-frame uaRedispatchGuard",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(
                    url = "https://mobile.example/blocked-after-subframe",
                    method = "GET",
                    isForMainFrame = true,
                    isRedirect = true,
                ),
            ),
        )
        assertEquals(7, recordingView.loadCalls.size)
        // UA=Mobile, guard=1

        // Main-frame request.isRedirect == true to blocked scheme (file:///) MUST reset guard
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(
                    url = "file:///etc/passwd",
                    method = "GET",
                    isForMainFrame = true,
                    isRedirect = true,
                ),
            ),
        )
        // UA=Mobile, guard=0

        assertTrue(
            "Main-frame redirect to blocked scheme must reset uaRedispatchGuard",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://desktop.example/after-blocked-redirect", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(8, recordingView.loadCalls.size)
        assertTrue(recordingView.loadCalls.last().uaAtDispatch!!.contains("X11; Linux x86_64"))
        // UA=Desktop, guard=1

        // (6) Deprecated 2-arg shouldOverrideUrlLoading(view, url) parity
        @Suppress("DEPRECATION")
        assertTrue(session.webView.webViewClient.shouldOverrideUrlLoading(recordingView, "javascript:void(0)"))
        assertFalse(
            "2-arg blocked javascript: must NOT reset uaRedispatchGuard",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://mobile.example/blocked-after-2arg-js", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(8, recordingView.loadCalls.size)
        // UA=Mobile, guard=1

        @Suppress("DEPRECATION")
        assertTrue(session.webView.webViewClient.shouldOverrideUrlLoading(recordingView, "mailto:legacy@example.com"))
        assertTrue(
            "2-arg custom scheme mailto: must reset uaRedispatchGuard",
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "https://desktop.example/after-2arg-mailto", method = "GET", isForMainFrame = true),
            ),
        )
        assertEquals(9, recordingView.loadCalls.size)
    }

    @Test
    fun shouldOverrideUrlLoading_multiHopRedirectSameUaThenUaFlip_allowsOneRedispatch() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val overrides = ConcurrentHashMap<String, OriginOverrides>()
        overrides["hop-b.example"] = OriginOverrides(
            origin = "hop-b.example",
            desktopSite = false,
            pageZoomPercent = 90,
        )
        overrides["hop-c.example"] = OriginOverrides(
            origin = "hop-c.example",
            desktopSite = true,
            siteThemeMode = SiteThemeMode.LIGHT,
            pageZoomPercent = 125,
        )

        val engine = createEngine(regularLookup = mapLookup(overrides))
        val session = trackSession(engine.createSession(isPrivate = false, spaceId = "personal")) as WebViewSession
        val recordingView = RecordingWebView(context)

        // Hop 1: hop-a (mobile) -> hop-b (mobile, zoom=90): same UA -> no redispatch, budget intact
        val hop1 = session.webView.webViewClient.shouldOverrideUrlLoading(
            recordingView,
            fakeWebResourceRequest(url = "https://hop-b.example/r", method = "GET", isForMainFrame = true, isRedirect = true),
        )
        assertFalse(hop1)
        assertEquals(90, recordingView.settings.textZoom)
        assertEquals(0, recordingView.loadCalls.size)

        // Hop 2: hop-b (mobile) -> hop-c (desktop, LIGHT, zoom=125): 1st UA flip -> redispatches once
        val hop2 = session.webView.webViewClient.shouldOverrideUrlLoading(
            recordingView,
            fakeWebResourceRequest(url = "https://hop-c.example/final", method = "GET", isForMainFrame = true, isRedirect = true),
        )
        assertTrue(hop2)
        assertEquals(1, recordingView.loadCalls.size)
        assertTrue(recordingView.loadCalls.single().uaAtDispatch!!.contains("X11; Linux x86_64"))
        assertEquals(125, recordingView.settings.textZoom)
        assertEquals(SiteThemeMode.LIGHT, session.state.value.activeOverrides?.siteThemeMode)

        // Hop 3: hop-c -> hop-a (mobile): 2nd UA flip in same chain blocked
        val hop3 = session.webView.webViewClient.shouldOverrideUrlLoading(
            recordingView,
            fakeWebResourceRequest(url = "https://hop-a.example/back", method = "GET", isForMainFrame = true, isRedirect = true),
        )
        assertFalse(hop3)
        assertEquals(1, recordingView.loadCalls.size)
    }

    @Test
    fun shouldOverrideUrlLoading_postAndNonMainFrameAndSpecialSchemes_safeGuards() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val overrides = ConcurrentHashMap<String, OriginOverrides>()
        overrides["desktop.example"] = OriginOverrides(
            origin = "desktop.example",
            desktopSite = true,
            pageZoomPercent = 135,
            javascriptEnabled = false,
            siteThemeMode = SiteThemeMode.DARK,
        )

        val engine = createEngine(regularLookup = mapLookup(overrides))
        val session = trackSession(engine.createSession(isPrivate = false, spaceId = "personal")) as WebViewSession
        val recordingView = RecordingWebView(context).apply {
            settings.javaScriptEnabled = true
        }
        val mobileUa = recordingView.settings.userAgentString

        // (1) Subframe GET to desktop.example MUST NOT mutate main-frame settings or redispatch
        val subframeHandled = session.webView.webViewClient.shouldOverrideUrlLoading(
            recordingView,
            fakeWebResourceRequest(url = "https://desktop.example/frame", method = "GET", isForMainFrame = false),
        )
        assertFalse(subframeHandled)
        assertEquals(mobileUa, recordingView.settings.userAgentString)
        assertEquals(100, recordingView.settings.textZoom)
        assertTrue(recordingView.settings.javaScriptEnabled)
        assertNull(session.state.value.activeOverrides)
        assertTrue(recordingView.loadCalls.isEmpty())

        // (2) Special / non-HTTP(S) schemes MUST NOT mutate overrides; unsafe schemes return true
        assertFalse(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "about:blank", method = "GET", isForMainFrame = true),
            ),
        )
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "javascript:alert(1)", method = "GET", isForMainFrame = true),
            ),
        )
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "file:///etc/passwd", method = "GET", isForMainFrame = true),
            ),
        )
        assertTrue(
            session.webView.webViewClient.shouldOverrideUrlLoading(
                recordingView,
                fakeWebResourceRequest(url = "mailto:test@example.com", method = "GET", isForMainFrame = true),
            ),
        )
        assertNull(session.state.value.activeOverrides)
        assertEquals(mobileUa, recordingView.settings.userAgentString)

        // (3) POST request applies overrides for subsequent requests WITHOUT calling loadUrl (preserves POST body!)
        val postHandled = session.webView.webViewClient.shouldOverrideUrlLoading(
            recordingView,
            fakeWebResourceRequest(url = "https://desktop.example/submit", method = "POST", isForMainFrame = true),
        )
        assertFalse("POST must NEVER re-dispatch via loadUrl()", postHandled)
        assertTrue("POST must not call loadUrl()", recordingView.loadCalls.isEmpty())
        assertTrue(recordingView.settings.userAgentString.contains("X11; Linux x86_64"))
        assertEquals(135, recordingView.settings.textZoom)
        assertFalse(recordingView.settings.javaScriptEnabled)
    }

    @Test
    fun goBackAndGoForward_peekCopyBackForwardListAndApplyOverridesBeforeNavigation() {
        val overrides = ConcurrentHashMap<String, OriginOverrides>()
        overrides["site-a.example"] = OriginOverrides(
            origin = "site-a.example",
            desktopSite = true,
            pageZoomPercent = 125,
            javascriptEnabled = true,
            siteThemeMode = SiteThemeMode.DARK,
        )
        overrides["site-b.example"] = OriginOverrides(
            origin = "site-b.example",
            desktopSite = false,
            pageZoomPercent = 90,
            javascriptEnabled = false,
            siteThemeMode = SiteThemeMode.LIGHT,
        )

        val engine = createEngine(regularLookup = mapLookup(overrides))
        val session = trackSession(engine.createSession(isPrivate = false, spaceId = "personal")) as WebViewSession
        val mobileUa = session.webView.settings.userAgentString
        val shadowWebView = shadowOf(session.webView)

        // Boundary safety on empty history
        assertFalse(session.goBack())
        assertFalse(session.goForward())

        shadowWebView.pushEntryToHistory("https://www.site-a.example/one")
        shadowWebView.pushEntryToHistory("https://SITE-B.example/two")
        assertFalse("At tail of history, goForward returns false safely", session.goForward())

        // goBack() peeks site-a.example and applies overrides synchronously
        assertTrue(session.goBack())
        assertTrue(session.webView.settings.userAgentString.contains("X11; Linux x86_64"))
        assertEquals(125, session.webView.settings.textZoom)
        assertTrue(session.webView.settings.javaScriptEnabled)
        assertEquals(SiteThemeMode.DARK, session.state.value.activeOverrides?.siteThemeMode)

        // Boundary at index 0
        assertFalse("At index 0, goBack returns false without throwing", session.goBack())

        // goForward() peeks site-b.example and applies overrides synchronously
        assertTrue(session.goForward())
        assertEquals(mobileUa, session.webView.settings.userAgentString)
        assertEquals(90, session.webView.settings.textZoom)
        assertFalse(session.webView.settings.javaScriptEnabled)
        assertEquals(SiteThemeMode.LIGHT, session.state.value.activeOverrides?.siteThemeMode)

        // Error-page history entry (chrome-error://chromewebdata/) resolves back to originalUrl for override lookup
        assertEquals(
            "https://www.site-a.example/one",
            WebViewSession.resolveBackForwardTargetUrl(
                url = "chrome-error://chromewebdata/",
                originalUrl = "https://www.site-a.example/one",
            ),
        )
        val resolvedOrigin = OriginKeyNormalizer.normalizeFromUrl(
            WebViewSession.resolveBackForwardTargetUrl(
                url = "chrome-error://chromewebdata/",
                originalUrl = "https://www.site-a.example/one",
            ),
        )
        assertEquals("site-a.example", resolvedOrigin)

        // Disposed session returns false safely
        session.dispose()
        assertFalse(session.goBack())
        assertFalse(session.goForward())
    }

    @Test
    fun reloadAndRetryFailedLoad_reconsultLookupForLatestOverrides() {
        val overrides = ConcurrentHashMap<String, OriginOverrides>()
        val engine = createEngine(regularLookup = mapLookup(overrides))
        val session = trackSession(engine.createSession(isPrivate = false, spaceId = "personal")) as WebViewSession

        session.loadUrl("https://reload.example/page")
        assertEquals(100, session.webView.settings.textZoom)

        // Update persisted override externally -> reload() reconsults lookup synchronously
        overrides["reload.example"] = OriginOverrides(
            origin = "reload.example",
            desktopSite = true,
            pageZoomPercent = 130,
            siteThemeMode = SiteThemeMode.DARK,
        )
        session.reload()
        assertTrue(session.webView.settings.userAgentString.contains("X11; Linux x86_64"))
        assertEquals(130, session.webView.settings.textZoom)
        assertEquals(SiteThemeMode.DARK, session.state.value.activeOverrides?.siteThemeMode)

        // Simulate main-frame SSL failure to populate loadError, update override -> retryFailedLoad() reconsults lookup
        @Suppress("DEPRECATION")
        val dummyCert = SslCertificate("reload.example", "Test CA", "2026-01-01", "2027-01-01")
        session.webView.webViewClient.onReceivedSslError(
            session.webView,
            null,
            SslError(SslError.SSL_UNTRUSTED, dummyCert, "https://reload.example/page"),
        )
        assertNotNull(session.state.value.loadError)

        overrides["reload.example"] = OriginOverrides(
            origin = "reload.example",
            desktopSite = false,
            pageZoomPercent = 140,
            siteThemeMode = SiteThemeMode.LIGHT,
        )
        assertTrue(session.retryFailedLoad())
        assertEquals(140, session.webView.settings.textZoom)
        assertEquals(SiteThemeMode.LIGHT, session.state.value.activeOverrides?.siteThemeMode)
    }

    @Test
    fun restoreNavigationState_both1ArgAnd2ArgOverloads_applyOverridesWithoutReloadAndRespectPrivateIsolation() = runBlocking {
        val regularOverrides = ConcurrentHashMap<String, OriginOverrides>()
        regularOverrides["saved.example"] = OriginOverrides(
            origin = "saved.example",
            desktopSite = true,
            pageZoomPercent = 145,
            javascriptEnabled = false,
            siteThemeMode = SiteThemeMode.DARK,
        )
        val privateStore = PrivateOriginOverrideStore()

        val engine = createEngine(
            regularLookup = mapLookup(regularOverrides),
            privateLookup = privateStore,
            onClearEphemeral = privateStore::clear,
        )

        // Capture a real Robolectric WebView navigation state bundle
        val sourceSession = trackSession(engine.createSession(isPrivate = false, spaceId = "personal")) as WebViewSession
        shadowOf(sourceSession.webView).pushEntryToHistory("https://WWW.Saved.EXAMPLE/doc")
        val savedBundle = sourceSession.saveNavigationState()
        assertNotNull("Expected non-null saved navigation bundle", savedBundle)

        // (a) 2-arg restore into regular session applies overrides synchronously without calling session.loadUrl
        val regular2Arg = trackSession(engine.createSession(isPrivate = false, spaceId = "personal")) as WebViewSession
        assertTrue(regular2Arg.restoreNavigationState(savedBundle!!, expectedUrl = "https://WWW.Saved.EXAMPLE/doc"))
        assertNull("restoreNavigationState must NOT dispatch WebViewSession.loadUrl() headers", shadowOf(regular2Arg.webView).lastAdditionalHttpHeaders)
        assertTrue(regular2Arg.webView.copyBackForwardList().size > 0)
        assertTrue(regular2Arg.webView.settings.userAgentString.contains("X11; Linux x86_64"))
        assertEquals(145, regular2Arg.webView.settings.textZoom)
        assertFalse(regular2Arg.webView.settings.javaScriptEnabled)
        assertEquals(SiteThemeMode.DARK, regular2Arg.state.value.activeOverrides?.siteThemeMode)
        assertEquals("saved.example", regular2Arg.state.value.domain)

        // (b) 1-arg restore reconciles overrides from restoredList.currentItem?.url
        val regular1Arg = trackSession(engine.createSession(isPrivate = false, spaceId = "personal")) as WebViewSession
        assertTrue(regular1Arg.restoreNavigationState(savedBundle))
        assertNull(shadowOf(regular1Arg.webView).lastAdditionalHttpHeaders)
        assertTrue(regular1Arg.webView.copyBackForwardList().size > 0)
        assertTrue(regular1Arg.webView.settings.userAgentString.contains("X11; Linux x86_64"))
        assertEquals(145, regular1Arg.webView.settings.textZoom)
        assertEquals(SiteThemeMode.DARK, regular1Arg.state.value.activeOverrides?.siteThemeMode)

        // (c) Private session restore NEVER reads regular overrides (stays at clean defaults)
        val privateRestored = trackSession(engine.createSession(isPrivate = true, spaceId = "personal")) as WebViewSession
        val privateMobileUa = privateRestored.webView.settings.userAgentString
        assertTrue(privateRestored.restoreNavigationState(savedBundle, expectedUrl = "https://WWW.Saved.EXAMPLE/doc"))
        assertEquals(privateMobileUa, privateRestored.webView.settings.userAgentString)
        assertEquals(100, privateRestored.webView.settings.textZoom)
        assertTrue(privateRestored.webView.settings.javaScriptEnabled)
        assertEquals(SiteThemeMode.AUTO, privateRestored.state.value.activeOverrides?.siteThemeMode)

        // (d) Empty bundle & disposed session return false cleanly
        assertFalse(regular1Arg.restoreNavigationState(Bundle(), expectedUrl = "https://saved.example/doc"))
        regular1Arg.dispose()
        assertFalse(regular1Arg.restoreNavigationState(savedBundle, expectedUrl = "https://saved.example/doc"))

        // (e) End-to-end BrowserSessionViewModel undoCloseTab & hibernated wake (maxLiveWebViewSessions = 1)
        val db = createInMemoryDb()
        val vm = createViewModel(
            engine = engine,
            db = db,
            maxLiveWebViewSessions = 1,
        )
        vm.openUrlInTab("https://www.saved.example/doc")
        val firstTabId = vm.selectedTabId.value!!
        val firstWebSession = vm.getSession(firstTabId) as WebViewSession
        shadowOf(firstWebSession.webView).pushEntryToHistory("https://www.saved.example/doc")

        // Opening a 2nd tab with cap = 1 hibernates the 1st tab cleanly
        vm.openUrlInTab("https://second.example/page", forceNewTab = true)
        assertNull("1st tab must be hibernated when live session cap = 1", vm.getSession(firstTabId))

        // Waking 1st tab via selectTab restores via 2-arg restoreNavigationState(bundle, expectedUrl)
        val regularTabs = withTimeout(2_000L) {
            while (db.tabMetadataDao().getAllActiveTabsOnce().none { it.id == firstTabId }) {
                delay(10L)
            }
            db.tabMetadataDao().getAllActiveTabsOnce()
        }
        vm.selectTab(firstTabId, regularTabs)
        val wokenSession = vm.getSession(firstTabId) as WebViewSession
        assertEquals(145, wokenSession.webView.settings.textZoom)
        assertEquals(SiteThemeMode.DARK, wokenSession.state.value.activeOverrides?.siteThemeMode)

        // Close & undoCloseTab also restores overrides cleanly
        shadowOf(wokenSession.webView).pushEntryToHistory("https://www.saved.example/doc")
        vm.closeTab(firstTabId, regularTabs)
        vm.undoCloseTab()
        val undoneSession = vm.getSession(vm.selectedTabId.value) as WebViewSession
        assertEquals(145, undoneSession.webView.settings.textZoom)
        assertEquals(SiteThemeMode.DARK, undoneSession.state.value.activeOverrides?.siteThemeMode)
    }

    @Test
    fun onPageStarted_resolvesPersistedOverridesAndResetsToDefaultsOnUncustomizedOrigin() {
        val overrides = ConcurrentHashMap<String, OriginOverrides>()
        overrides["custom.example"] = OriginOverrides(
            origin = "custom.example",
            blockAdsAndTrackers = false,
            siteThemeMode = SiteThemeMode.DARK,
            overridePublisherFonts = true,
            pageZoomPercent = 150,
            javascriptEnabled = false,
            desktopSite = true,
            hiddenCssSelectors = listOf(".ad"),
        )
        overrides["other-custom.example"] = OriginOverrides(
            origin = "other-custom.example",
            siteThemeMode = SiteThemeMode.LIGHT,
            pageZoomPercent = 110,
        )

        val engine = createEngine(regularLookup = mapLookup(overrides))
        val session = trackSession(engine.createSession(isPrivate = false, spaceId = "personal")) as WebViewSession
        val mobileUa = session.webView.settings.userAgentString

        session.webView.webViewClient.onPageStarted(session.webView, "https://WWW.Custom.EXAMPLE/a", null)
        assertTrue(session.webView.settings.userAgentString.contains("X11; Linux x86_64"))
        assertFalse(session.webView.settings.javaScriptEnabled)
        assertEquals(150, session.webView.settings.textZoom)
        assertEquals(SiteThemeMode.DARK, session.state.value.activeOverrides?.siteThemeMode)
        assertEquals(listOf(".ad"), session.state.value.activeOverrides?.hiddenCssSelectors)

        // Cross-origin to another customized origin resolves persisted overrides (NOT wiped to defaults!)
        session.webView.webViewClient.onPageStarted(session.webView, "https://other-custom.example/b", null)
        assertEquals(mobileUa, session.webView.settings.userAgentString)
        assertTrue(session.webView.settings.javaScriptEnabled)
        assertEquals(110, session.webView.settings.textZoom)
        assertEquals(SiteThemeMode.LIGHT, session.state.value.activeOverrides?.siteThemeMode)

        // Cross-origin to uncustomized origin resets ALL fields cleanly to defaults (zero bleed)
        session.webView.webViewClient.onPageStarted(session.webView, "https://plain.example/c", null)
        assertEquals(mobileUa, session.webView.settings.userAgentString)
        assertTrue(session.webView.settings.javaScriptEnabled)
        assertEquals(100, session.webView.settings.textZoom)
        val plainOv = session.state.value.activeOverrides!!
        assertEquals("plain.example", plainOv.origin)
        assertEquals(SiteThemeMode.AUTO, plainOv.siteThemeMode)
        assertTrue(plainOv.blockAdsAndTrackers)
        assertFalse(plainOv.desktopSite)
        assertFalse(plainOv.overridePublisherFonts)
        assertTrue(plainOv.hiddenCssSelectors.isEmpty())
    }

    @Test
    fun backgroundTab_appliesOverridesSynchronouslyWithoutForegroundCompose() = runBlocking {
        val db = createInMemoryDb()
        val repoScope = createScope()
        val repo = OriginOverrideRepository(dao = db.originOverrideDao(), scope = repoScope)
        assertTrue(repo.awaitInitialHydration(timeoutMs = 2_000L))
        repo.update("bg.example") {
            it.copy(
                desktopSite = true,
                pageZoomPercent = 150,
                javascriptEnabled = false,
                siteThemeMode = SiteThemeMode.DARK,
            )
        }

        val engine = createEngine(regularLookup = repo)
        val vm = createViewModel(engine = engine, db = db, repo = repo)

        vm.openUrlInTab("https://fg.example/home")
        val fgTabId = vm.selectedTabId.value!!

        vm.openUrlInTab("https://www.bg.example/page", openInBackground = true)
        assertEquals("Foreground selection must stay on fg.example", fgTabId, vm.selectedTabId.value)

        val bgSession = vm.liveSessions.value
            .entries
            .single { it.key != fgTabId }
            .value as WebViewSession
        assertTrue(bgSession.webView.settings.userAgentString.contains("X11; Linux x86_64"))
        assertEquals(150, bgSession.webView.settings.textZoom)
        assertFalse(bgSession.webView.settings.javaScriptEnabled)
        assertEquals(SiteThemeMode.DARK, bgSession.state.value.activeOverrides?.siteThemeMode)
    }

    @Test
    fun coldStartExternalIntent_awaitsBoundedHydration_handlesBurstUpgradeAndTimeoutFallback() = runBlocking {
        val db = createInMemoryDb()

        // (a) Cold external intent waits for unhydrated repo, then loads ONCE with hydrated overrides
        val gateA = CompletableDeferred<List<OriginOverrideEntity>>()
        val daoA = GatedLookupDao(onGetAllOnce = { gateA.await() })
        val repoA = OriginOverrideRepository(dao = daoA, scope = createScope())
        val realEngineA = createEngine(regularLookup = repoA)
        val countingEngineA = CountingLoadEngine(realEngineA)
        var monoClockA = 1_000L
        val vmA = createViewModel(
            engine = countingEngineA,
            db = db,
            repo = repoA,
            monotonicClockMs = { monoClockA },
            initialOverrideHydrationTimeoutMs = 500L,
        )

        vmA.openExternalUrl("https://www.saved.example/story")
        ShadowLooper.idleMainLooper()
        val sessionA = countingEngineA.lastSession!!
        assertEquals("Must not dispatch loadUrl while hydration is in flight", 0, sessionA.loadUrls.size)

        gateA.complete(
            listOf(
                OriginOverrideEntity(
                    origin = "saved.example",
                    desktopSite = true,
                    pageZoomPercent = 135,
                    siteThemeMode = "DARK",
                    updatedAtEpochMs = 500L,
                ),
            ),
        )
        withTimeout(2_000L) {
            while (sessionA.loadUrls.isEmpty()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertEquals(listOf("https://www.saved.example/story"), sessionA.loadUrls)
        val webA = sessionA.delegate as WebViewSession
        assertTrue(webA.webView.settings.userAgentString.contains("X11; Linux x86_64"))
        assertEquals(135, webA.webView.settings.textZoom)
        assertEquals(SiteThemeMode.DARK, webA.state.value.activeOverrides?.siteThemeMode)

        // (b) Burst http:// -> https:// upgrade during hydration cancels pending HTTP and loads HTTPS ONCE
        val gateB = CompletableDeferred<List<OriginOverrideEntity>>()
        val daoB = GatedLookupDao(onGetAllOnce = { gateB.await() })
        val repoB = OriginOverrideRepository(dao = daoB, scope = createScope())
        val realEngineB = createEngine(regularLookup = repoB)
        val countingEngineB = CountingLoadEngine(realEngineB)
        var monoClockB = 5_000L
        val vmB = createViewModel(
            engine = countingEngineB,
            db = db,
            repo = repoB,
            monotonicClockMs = { monoClockB },
            initialOverrideHydrationTimeoutMs = 500L,
        )

        vmB.openExternalUrl("http://saved.example/story")
        monoClockB += 50L
        vmB.openExternalUrl("https://saved.example/story")
        ShadowLooper.idleMainLooper()
        assertEquals("Only one tab must be created on burst upgrade", 1, countingEngineB.createdSessions.size)
        val sessionB = countingEngineB.lastSession!!
        assertEquals(0, sessionB.loadUrls.size)

        gateB.complete(
            listOf(
                OriginOverrideEntity(
                    origin = "saved.example",
                    desktopSite = true,
                    pageZoomPercent = 125,
                    updatedAtEpochMs = 600L,
                ),
            ),
        )
        withTimeout(2_000L) {
            while (sessionB.loadUrls.isEmpty()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertEquals("Superseded HTTP load must be cancelled; only HTTPS loads once", listOf("https://saved.example/story"), sessionB.loadUrls)
        assertEquals(125, (sessionB.delegate as WebViewSession).webView.settings.textZoom)

        // (c) Timeout fallback loads immediately after bounded timeout, then late-applies once hydration completes
        val gateC = CompletableDeferred<List<OriginOverrideEntity>>()
        val daoC = GatedLookupDao(onGetAllOnce = { gateC.await() })
        val repoC = OriginOverrideRepository(dao = daoC, scope = createScope())
        val realEngineC = createEngine(regularLookup = repoC)
        val countingEngineC = CountingLoadEngine(realEngineC)
        val vmC = createViewModel(
            engine = countingEngineC,
            db = db,
            repo = repoC,
            initialOverrideHydrationTimeoutMs = 40L,
        )

        vmC.openExternalUrl("https://slow.example/article")
        val sessionC = countingEngineC.lastSession!!
        withTimeout(2_000L) {
            while (sessionC.loadUrls.isEmpty()) {
                ShadowLooper.idleMainLooper(20L, TimeUnit.MILLISECONDS)
                delay(10L)
            }
        }
        assertEquals(listOf("https://slow.example/article"), sessionC.loadUrls)
        val webC = sessionC.delegate as WebViewSession
        assertEquals(100, webC.webView.settings.textZoom)

        // Hydration finishes late -> late override application updates session cleanly
        gateC.complete(
            listOf(
                OriginOverrideEntity(
                    origin = "slow.example",
                    desktopSite = true,
                    pageZoomPercent = 140,
                    siteThemeMode = "DARK",
                    updatedAtEpochMs = 700L,
                ),
            ),
        )
        withTimeout(2_000L) {
            while (webC.webView.settings.textZoom != 140) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertEquals(140, webC.webView.settings.textZoom)
        assertEquals(SiteThemeMode.DARK, webC.state.value.activeOverrides?.siteThemeMode)

        // (d) Timeout fallback where tab redirects to destination origin AND moves to background before late hydration
        val gateD = CompletableDeferred<List<OriginOverrideEntity>>()
        val daoD = GatedLookupDao(onGetAllOnce = { gateD.await() })
        val repoD = OriginOverrideRepository(dao = daoD, scope = createScope())
        val realEngineD = createEngine(regularLookup = repoD)
        val countingEngineD = CountingLoadEngine(realEngineD)
        val vmD = createViewModel(
            engine = countingEngineD,
            db = db,
            repo = repoD,
            initialOverrideHydrationTimeoutMs = 40L,
        )

        vmD.openExternalUrl("https://t.co/shortlink")
        val sessionD = countingEngineD.lastSession!!
        withTimeout(2_000L) {
            while (sessionD.loadUrls.isEmpty()) {
                ShadowLooper.idleMainLooper(20L, TimeUnit.MILLISECONDS)
                delay(10L)
            }
        }
        assertEquals(listOf("https://t.co/shortlink"), sessionD.loadUrls)
        val webD = sessionD.delegate as WebViewSession

        // Simulate redirect to destination origin, then move redirected tab into background
        webD.webView.webViewClient.onPageStarted(webD.webView, "https://www.destination.example/story", null)
        vmD.openUrlInTab("https://foreground.example/home", forceNewTab = true)

        gateD.complete(
            listOf(
                OriginOverrideEntity(
                    origin = "destination.example",
                    desktopSite = true,
                    pageZoomPercent = 145,
                    siteThemeMode = "DARK",
                    updatedAtEpochMs = 800L,
                ),
            ),
        )
        withTimeout(2_000L) {
            while (webD.webView.settings.textZoom != 145) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertEquals(145, webD.webView.settings.textZoom)
        assertTrue(webD.webView.settings.userAgentString.contains("X11; Linux x86_64"))
        assertEquals(SiteThemeMode.DARK, webD.state.value.activeOverrides?.siteThemeMode)
    }

    @Test
    fun customTabViewModel_appliesOverridesOnBothHydratedAndColdStartUnhydratedLaunch() = runBlocking {
        val db = createInMemoryDb()

        // (a) Pre-hydrated Custom Tab launch loads synchronously with persisted overrides
        val repoHydrated = OriginOverrideRepository(dao = db.originOverrideDao(), scope = createScope())
        assertTrue(repoHydrated.awaitInitialHydration(timeoutMs = 2_000L))
        repoHydrated.update("customtab.example") {
            it.copy(desktopSite = true, pageZoomPercent = 130, siteThemeMode = SiteThemeMode.DARK)
        }
        val engineHydrated = CountingLoadEngine(createEngine(regularLookup = repoHydrated))
        val storeHydrated = ViewModelStore()
        val vmHydrated = ViewModelProvider(
            storeHydrated,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    FocalCustomTabViewModel(engineHydrated, repoHydrated) as T
            },
        )[FocalCustomTabViewModel::class.java]
        try {
            val s = vmHydrated.ensureSession("https://www.customtab.example/doc", FocalBrowserSettings()) as CountingLoadSession
            assertEquals(listOf("https://www.customtab.example/doc"), s.loadUrls)
            val web = s.delegate as WebViewSession
            assertTrue(web.webView.settings.userAgentString.contains("X11; Linux x86_64"))
            assertEquals(130, web.webView.settings.textZoom)
            assertEquals(SiteThemeMode.DARK, web.state.value.activeOverrides?.siteThemeMode)
            assertTrue("Custom Tabs must create zero Room tab_metadata rows", db.tabMetadataDao().getAllActiveTabsOnce().isEmpty())
        } finally {
            storeHydrated.clear()
        }

        // (b) Cold-start unhydrated Custom Tab launch awaits hydration, loads ONCE, and cancels on clear
        val gate = CompletableDeferred<List<OriginOverrideEntity>>()
        val repoCold = OriginOverrideRepository(
            dao = GatedLookupDao(onGetAllOnce = { gate.await() }),
            scope = createScope(),
        )
        val engineCold = CountingLoadEngine(createEngine(regularLookup = repoCold))
        val storeCold = ViewModelStore()
        val vmCold = ViewModelProvider(
            storeCold,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    FocalCustomTabViewModel(engineCold, repoCold, initialHydrationTimeoutMs = 500L) as T
            },
        )[FocalCustomTabViewModel::class.java]
        try {
            val s = vmCold.ensureSession("https://www.customtab.example/cold", FocalBrowserSettings()) as CountingLoadSession
            ShadowLooper.idleMainLooper()
            assertEquals("Cold Custom Tab must wait for hydration before first loadUrl", 0, s.loadUrls.size)

            gate.complete(
                listOf(
                    OriginOverrideEntity(
                        origin = "customtab.example",
                        desktopSite = true,
                        pageZoomPercent = 145,
                        siteThemeMode = "LIGHT",
                        updatedAtEpochMs = 800L,
                    ),
                ),
            )
            withTimeout(2_000L) {
                while (s.loadUrls.isEmpty()) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            assertEquals(listOf("https://www.customtab.example/cold"), s.loadUrls)
            val web = s.delegate as WebViewSession
            assertEquals(145, web.webView.settings.textZoom)
            assertEquals(SiteThemeMode.LIGHT, web.state.value.activeOverrides?.siteThemeMode)
        } finally {
            storeCold.clear()
        }

        // (c) Clearing CustomTabViewModel while hydration is still blocked cancels pending load cleanly
        val neverGate = CompletableDeferred<List<OriginOverrideEntity>>()
        val repoCancel = OriginOverrideRepository(
            dao = GatedLookupDao(onGetAllOnce = { neverGate.await() }),
            scope = createScope(),
        )
        val engineCancel = CountingLoadEngine(createEngine(regularLookup = repoCancel))
        val storeCancel = ViewModelStore()
        val vmCancel = ViewModelProvider(
            storeCancel,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    FocalCustomTabViewModel(engineCancel, repoCancel, initialHydrationTimeoutMs = 500L) as T
            },
        )[FocalCustomTabViewModel::class.java]
        val cancelledSession = vmCancel.ensureSession("https://www.cancel.example/doc", FocalBrowserSettings()) as CountingLoadSession
        try {
            storeCancel.clear()
            neverGate.complete(emptyList())
            ShadowLooper.idleMainLooper()
            delay(30L)
            ShadowLooper.idleMainLooper()
            assertTrue("Cancelled Custom Tab must not dispatch loadUrl after onCleared", cancelledSession.loadUrls.isEmpty())
        } finally {
            storeCancel.clear()
        }

        // (d) Late hydration after >timeout redirect / De-AMP still applies destination origin's overrides!
        val lateGate = CompletableDeferred<List<OriginOverrideEntity>>()
        val repoLate = OriginOverrideRepository(
            dao = GatedLookupDao(onGetAllOnce = { lateGate.await() }),
            scope = createScope(),
        )
        val engineLate = CountingLoadEngine(createEngine(regularLookup = repoLate))
        val storeLate = ViewModelStore()
        val vmLate = ViewModelProvider(
            storeLate,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    FocalCustomTabViewModel(engineLate, repoLate, initialHydrationTimeoutMs = 20L) as T
            },
        )[FocalCustomTabViewModel::class.java]
        try {
            val s = vmLate.ensureSession("https://t.co/shortlink", FocalBrowserSettings()) as CountingLoadSession
            withTimeout(2_000L) {
                while (s.loadUrls.isEmpty()) {
                    ShadowLooper.idleMainLooper(20L, TimeUnit.MILLISECONDS)
                    delay(10L)
                }
            }
            // Simulate redirect from t.co -> www.destination.example before late hydration finishes
            val web = s.delegate as WebViewSession
            web.webView.webViewClient.onPageStarted(web.webView, "https://www.destination.example/story", null)

            lateGate.complete(
                listOf(
                    OriginOverrideEntity(
                        origin = "destination.example",
                        desktopSite = true,
                        pageZoomPercent = 140,
                        siteThemeMode = "DARK",
                        updatedAtEpochMs = 900L,
                    ),
                ),
            )
            withTimeout(2_000L) {
                while (web.state.value.activeOverrides?.siteThemeMode != SiteThemeMode.DARK) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            assertEquals(140, web.webView.settings.textZoom)
            assertTrue(web.webView.settings.userAgentString.contains("X11; Linux x86_64"))
            assertEquals(SiteThemeMode.DARK, web.state.value.activeOverrides?.siteThemeMode)
        } finally {
            storeLate.clear()
        }
    }

    @Test
    fun privateAperture_zeroRoomLookupIsolationAndEphemeralWipe() = runBlocking {
        val db = createInMemoryDb()
        val repo = OriginOverrideRepository(dao = db.originOverrideDao(), scope = createScope())
        assertTrue(repo.awaitInitialHydration(timeoutMs = 2_000L))
        repo.update("shared.example") {
            it.copy(
                desktopSite = true,
                siteThemeMode = SiteThemeMode.DARK,
                pageZoomPercent = 150,
                javascriptEnabled = false,
            )
        }
        withTimeout(2_000L) {
            while (db.originOverrideDao().getOverrideForOrigin("shared.example") == null) {
                delay(10L)
            }
        }

        val privateStore = PrivateOriginOverrideStore()
        val engine = createEngine(
            regularLookup = repo,
            privateLookup = privateStore,
            onClearEphemeral = privateStore::clear,
        )
        val vm = createViewModel(engine = engine, db = db, repo = repo)

        // Private tab on shared.example MUST use clean defaults (zero Room bleed!)
        vm.openUrlInTab("https://www.shared.example/page", privateMode = true, forceNewTab = true)
        val privSession = vm.getSession(vm.selectedTabId.value) as WebViewSession
        assertFalse(privSession.webView.settings.userAgentString.contains("X11; Linux x86_64"))
        assertEquals(100, privSession.webView.settings.textZoom)
        assertTrue(privSession.webView.settings.javaScriptEnabled)
        assertEquals(SiteThemeMode.AUTO, privSession.state.value.activeOverrides?.siteThemeMode)

        // RAM-only private override applies across loadUrl, shouldOverrideUrlLoading, and goBack with 0 Room writes
        privateStore.update("  WWW.Secret.ORG ") {
            it.copy(desktopSite = true, pageZoomPercent = 130, siteThemeMode = SiteThemeMode.DARK)
        }
        privSession.loadUrl("https://secret.org/home")
        assertTrue(privSession.webView.settings.userAgentString.contains("X11; Linux x86_64"))
        assertEquals(130, privSession.webView.settings.textZoom)
        assertEquals(SiteThemeMode.DARK, privSession.state.value.activeOverrides?.siteThemeMode)

        // goBack to secret.org applies RAM-only private override
        shadowOf(privSession.webView).pushEntryToHistory("https://secret.org/home")
        shadowOf(privSession.webView).pushEntryToHistory("https://shared.example/page")
        assertTrue(privSession.goBack())
        assertEquals(130, privSession.webView.settings.textZoom)

        // Closing all private tabs wipes PrivateOriginOverrideStore while Room keeps shared.example only
        vm.closeAllPrivateTabs(emptyList())
        assertNull(privateStore.getOverridesForOrigin("secret.org"))
        val roomRows = db.originOverrideDao().getAllOverridesOnce()
        assertEquals(listOf("shared.example"), roomRows.map { it.origin })
    }

    private fun mapLookup(map: Map<String, OriginOverrides>): OriginOverrideLookup =
        OriginOverrideLookup { raw -> map[OriginKeyNormalizer.normalize(raw)] }

    private fun createEngine(
        regularLookup: OriginOverrideLookup = OriginOverrideLookup { null },
        privateLookup: OriginOverrideLookup = OriginOverrideLookup { null },
        onClearEphemeral: () -> Unit = {},
    ): WebViewBrowserEngine {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return WebViewBrowserEngine(
            context = context,
            adblockController = NoOpAdblockController,
            regularOriginOverrideLookup = regularLookup,
            privateOriginOverrideLookup = privateLookup,
            onClearEphemeralData = onClearEphemeral,
        ).also { createdEngines += it }
    }

    private fun trackSession(session: EngineSession): EngineSession {
        createdSessions += session
        return session
    }

    private fun createScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default).also { createdScopes += it }

    private fun createInMemoryDb(): FocalDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return Room.inMemoryDatabaseBuilder(context, FocalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
            .also {
                it.openHelper.writableDatabase
                createdDbs += it
            }
    }

    private fun createViewModel(
        engine: BrowserEngine,
        db: FocalDatabase,
        repo: OriginOverrideRepository? = null,
        monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
        maxLiveWebViewSessions: Int = BrowserSessionViewModel.DEFAULT_MAX_LIVE_WEBVIEW_SESSIONS,
        initialOverrideHydrationTimeoutMs: Long = OriginOverrideRepository.DEFAULT_HYDRATION_TIMEOUT_MS,
    ): BrowserSessionViewModel {
        val syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        return BrowserSessionViewModel(
            browserEngine = engine,
            database = db,
            syncManager = syncManager,
            monotonicClockMs = monotonicClockMs,
            maxLiveWebViewSessions = maxLiveWebViewSessions,
            originOverrideRepository = repo,
            initialOverrideHydrationTimeoutMs = initialOverrideHydrationTimeoutMs,
        ).also { createdViewModels += it }
    }

    private fun fakeWebResourceRequest(
        url: String,
        method: String = "GET",
        isForMainFrame: Boolean = true,
        isRedirect: Boolean = false,
        hasGesture: Boolean = false,
    ): WebResourceRequest = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame(): Boolean = isForMainFrame
        override fun isRedirect(): Boolean = isRedirect
        override fun hasGesture(): Boolean = hasGesture
        override fun getMethod(): String = method
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }

    private class RecordingWebView(context: Context) : WebView(context) {
        data class LoadCall(
            val url: String,
            val headers: Map<String, String>?,
            val uaAtDispatch: String?,
        )

        val loadCalls = mutableListOf<LoadCall>()

        override fun loadUrl(url: String) {
            loadCalls += LoadCall(url = url, headers = null, uaAtDispatch = settings.userAgentString)
            super.loadUrl(url)
        }

        override fun loadUrl(url: String, additionalHttpHeaders: MutableMap<String, String>) {
            loadCalls += LoadCall(
                url = url,
                headers = additionalHttpHeaders.toMap(),
                uaAtDispatch = settings.userAgentString,
            )
            super.loadUrl(url, additionalHttpHeaders)
        }
    }

    private class CountingLoadEngine(
        private val delegate: BrowserEngine,
    ) : BrowserEngine by delegate {
        val createdSessions = mutableListOf<CountingLoadSession>()
        val lastSession: CountingLoadSession?
            get() = createdSessions.lastOrNull()

        override fun createSession(isPrivate: Boolean, spaceId: String?): EngineSession {
            val wrapped = CountingLoadSession(delegate.createSession(isPrivate = isPrivate, spaceId = spaceId))
            createdSessions += wrapped
            return wrapped
        }
    }

    private class CountingLoadSession(
        val delegate: EngineSession,
    ) : EngineSession by delegate {
        val loadUrls = mutableListOf<String>()

        override fun loadUrl(url: String, headers: Map<String, String>) {
            loadUrls += url
            delegate.loadUrl(url, headers)
        }
    }

    private class GatedLookupDao(
        private val onGetAllOnce: suspend () -> List<OriginOverrideEntity>,
    ) : OriginOverrideDao() {
        override fun observeAllOverrides(): Flow<List<OriginOverrideEntity>> = emptyFlow()
        override suspend fun getAllOverridesOnce(): List<OriginOverrideEntity> = onGetAllOnce()
        override fun observeOverrideForOriginRaw(origin: String): Flow<OriginOverrideEntity?> = flowOf(null)
        override suspend fun getOverrideForOriginRaw(origin: String): OriginOverrideEntity? = null
        override suspend fun upsertOverrideRaw(overrideEntity: OriginOverrideEntity) = Unit
        override suspend fun deleteOverrideRaw(origin: String) = Unit
    }

    private object NoOpAdblockController : AdblockController {
        override val totalBlockedCount: StateFlow<Long> = MutableStateFlow(0L)
        override fun checkNetworkRequest(requestUrl: String, sourceUrl: String, resourceType: String): BlockDecision =
            BlockDecision.ALLOW
        override fun cosmeticCssForUrl(url: String): String = ""
        override fun cleanTrackingUrl(rawUrl: String): CleanedUrlResult =
            CleanedUrlResult(cleanUrl = rawUrl, strippedParams = emptyList())
    }
}
