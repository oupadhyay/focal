package app.focal

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BadParcelableException
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsSessionToken
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.database.FocalDatabase
import app.focal.design.FocalBrowserSettings
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.EngineTelemetryState
import app.focal.engine.api.IndexedDomParagraph
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.ReadableDocument
import app.focal.sync.InMemorySyncStateStore
import app.focal.sync.SyncRelaySessionManager
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.UUID

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class FocalCustomTabsTest {

    @Test
    fun manifest_declaresRouterCustomTabActivityAndServiceWithExpectedFlags() {
        val app = ApplicationProvider.getApplicationContext<FocalApplication>()
        val pm = app.packageManager

        val routerInfo = pm.getActivityInfo(
            ComponentName(app, FocalIntentRouterActivity::class.java),
            0,
        )
        assertTrue("FocalIntentRouterActivity must be exported", routerInfo.exported)
        assertEquals(ActivityInfo.LAUNCH_MULTIPLE, routerInfo.launchMode)
        assertTrue(
            "FocalIntentRouterActivity must be excluded from Recents",
            (routerInfo.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS) != 0,
        )
        assertTrue(
            "FocalIntentRouterActivity must set noHistory",
            (routerInfo.flags and ActivityInfo.FLAG_NO_HISTORY) != 0,
        )

        val customTabInfo = pm.getActivityInfo(
            ComponentName(app, FocalCustomTabActivity::class.java),
            0,
        )
        assertFalse("FocalCustomTabActivity must not be exported directly", customTabInfo.exported)
        val webAppInfo = pm.getActivityInfo(ComponentName(app, FocalWebAppActivity::class.java), 0)
        assertFalse("FocalWebAppActivity must not be exported", webAppInfo.exported)
        assertEquals("One window for each app", ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING, webAppInfo.documentLaunchMode)
        assertEquals(ActivityInfo.LAUNCH_MULTIPLE, customTabInfo.launchMode)

        val pairMatches = pm.queryIntentActivities(
            Intent(Intent.ACTION_VIEW, Uri.parse("focal-pair://v1?secret=abc")),
            PackageManager.MATCH_DEFAULT_ONLY,
        )
        assertTrue(
            "focal-pair:// must remain on BrowserActivity",
            pairMatches.any { it.activityInfo?.name == BrowserActivity::class.java.name },
        )

        val serviceMatches = pm.queryIntentServices(
            Intent(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION).setPackage(app.packageName),
            0,
        )
        val serviceInfo = serviceMatches.firstOrNull {
            it.serviceInfo?.name == FocalCustomTabsService::class.java.name
        }?.serviceInfo
        assertNotNull("FocalCustomTabsService must advertise ACTION_CUSTOM_TABS_CONNECTION", serviceInfo)
        assertTrue("FocalCustomTabsService must be exported", serviceInfo?.exported == true)
    }

    @Test
    fun router_sessionlessCustomTabIntent_routesToCustomTabInCallerTaskWithoutCopyingExtras() {
        val uri = Uri.parse("https://example.com/article?id=42")
        val incoming = CustomTabsIntent.Builder().build().intent.apply {
            data = uri
            putExtra("untrusted_caller_extra", "secret")
        }
        assertTrue(
            "CustomTabsIntent.Builder().build() sets EXTRA_SESSION with a null binder",
            incoming.hasExtra(CustomTabsIntent.EXTRA_SESSION),
        )

        val controller = Robolectric.buildActivity(FocalIntentRouterActivity::class.java, incoming).create()
        val activity = controller.get()
        assertTrue("Router must finish unconditionally in onCreate", activity.isFinishing)

        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("Expected FocalCustomTabActivity to start", started)
        assertEquals(FocalCustomTabActivity::class.java.name, started.component?.className)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(uri, started.data)
        assertEquals(
            "Custom Tab must stay inside caller's task (no FLAG_ACTIVITY_NEW_TASK)",
            0,
            started.flags and Intent.FLAG_ACTIVITY_NEW_TASK,
        )
        assertFalse(
            "Caller extras must not be copied onto forwarded intent",
            started.hasExtra("untrusted_caller_extra"),
        )
    }

    @Test
    fun router_standardHttpActionView_routesToBrowserActivityWithNewTaskAndStripsExtras() {
        val uri = Uri.parse("http://example.com/open")
        val incoming = Intent(Intent.ACTION_VIEW, uri).apply {
            putExtra("caller_blob", "drop-me")
        }

        val controller = Robolectric.buildActivity(FocalIntentRouterActivity::class.java, incoming).create()
        val activity = controller.get()
        assertTrue(activity.isFinishing)

        val started = shadowOf(activity).nextStartedActivity
        assertNotNull(started)
        assertEquals(BrowserActivity::class.java.name, started.component?.className)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(uri, started.data)
        assertTrue(
            "Standard ACTION_VIEW must route to BrowserActivity with FLAG_ACTIVITY_NEW_TASK",
            (started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0,
        )
        assertFalse(started.hasExtra("caller_blob"))
    }

    @Test
    fun router_rejectsNonHttpSchemesAndNullDataWithoutStartingActivity() {
        val invalidIntents = listOf(
            Intent(Intent.ACTION_VIEW, Uri.parse("file:///etc/passwd")),
            Intent(Intent.ACTION_VIEW, Uri.parse("javascript:alert(1)")),
            Intent(Intent.ACTION_VIEW, Uri.parse("content://media/external/images/1")),
            Intent(Intent.ACTION_VIEW, Uri.parse("focal-pair://v1?secret=xyz")),
            Intent(Intent.ACTION_VIEW),
            Intent(Intent.ACTION_MAIN, Uri.parse("https://example.com")),
        )
        for (incoming in invalidIntents) {
            val activity = Robolectric.buildActivity(FocalIntentRouterActivity::class.java, incoming)
                .create()
                .get()
            assertTrue(activity.isFinishing)
            assertNull("Must not start activity for $incoming", shadowOf(activity).nextStartedActivity)
        }
    }

    @Test
    fun router_badParcelableInHasExtra_doesNotCrashAndFallsBackToBrowserActivity() {
        val uri = Uri.parse("https://example.com/safe")
        val poisoned = object : Intent(ACTION_VIEW, uri) {
            override fun hasExtra(name: String?): Boolean {
                throw BadParcelableException("ClassNotFoundException: evil.Parcelable")
            }
        }
        val app = ApplicationProvider.getApplicationContext<FocalApplication>()
        val target = FocalIntentRouting.buildTargetIntent(app, poisoned)
        assertNotNull(target)
        assertEquals(BrowserActivity::class.java.name, target?.component?.className)
        assertEquals(uri, target?.data)
        assertTrue((target!!.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
    }

    @Test
    fun router_quickWindowOpensPlainLinksInTheirOwnTask() {
        val app = ApplicationProvider.getApplicationContext<FocalApplication>()
        val uri = Uri.parse("https://example.com/a")
        val plain = Intent(Intent.ACTION_VIEW, uri)
        val target = FocalIntentRouting.buildTargetIntent(app, plain, useQuickWindow = true)
        assertEquals(FocalCustomTabActivity::class.java.name, target?.component?.className)
        val ownTask = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT
        assertEquals(ownTask, target!!.flags and ownTask)

        val file = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf")
        assertEquals(
            "Downloads need the full browser",
            BrowserActivity::class.java.name,
            FocalIntentRouting.buildTargetIntent(app, file, useQuickWindow = true)?.component?.className,
        )
        assertEquals(
            BrowserActivity::class.java.name,
            FocalIntentRouting.buildTargetIntent(app, plain)?.component?.className,
        )
    }

    @Test
    fun router_ignoresLaunchedFromHistoryIntentWithoutStartingActivity() {
        val incoming = Intent(Intent.ACTION_VIEW, Uri.parse("https://time.is/")).apply {
            addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        }
        val activity = Robolectric.buildActivity(FocalIntentRouterActivity::class.java, incoming)
            .create()
            .get()
        assertTrue("Router must still finish for history-replayed intents", activity.isFinishing)
        assertNull(
            "Router must not forward FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY intents to BrowserActivity",
            shadowOf(activity).nextStartedActivity,
        )

        val recreated = Robolectric.buildActivity(
            FocalIntentRouterActivity::class.java,
            Intent(Intent.ACTION_VIEW, Uri.parse("https://time.is/")),
        ).create(android.os.Bundle()).get()
        assertTrue("Recreated router must still finish", recreated.isFinishing)
        assertNull(
            "Recreated router must not re-dispatch ACTION_VIEW",
            shadowOf(recreated).nextStartedActivity,
        )
    }

    @Test
    fun customTabActivity_tryBeginMainHandoff_isSingleShotAndResetsOnFailure() {
        val app = ApplicationProvider.getApplicationContext<FocalApplication>()
        val activity = FocalCustomTabActivity()

        val first = activity.tryBeginMainHandoff(app, "https://time.is/")
        assertNotNull("First Open-in-Focal handoff should build a BrowserActivity intent", first)
        assertEquals(BrowserActivity::class.java.name, first?.component?.className)
        assertEquals(Intent.ACTION_VIEW, first?.action)
        assertEquals(Uri.parse("https://time.is/"), first?.data)
        assertTrue((first!!.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)

        assertNull(
            "Second rapid Open-in-Focal tap before finish() must be ignored",
            activity.tryBeginMainHandoff(app, "https://time.is/"),
        )

        activity.resetMainHandoffAfterFailure()
        assertNotNull(
            "Handoff gate should reopen if startActivity fails so the user can retry",
            activity.tryBeginMainHandoff(app, "https://time.is/"),
        )
    }

    @Test
    fun customTabsPolicy_gatesPrefetchOnHttpsHostPrivateTabsAndLowMemory() {
        assertTrue(FocalCustomTabsPolicy.isPrefetchAllowed("https://example.com", hasPrivateTabs = false, isLowMemory = false))
        assertTrue(FocalCustomTabsPolicy.isPrefetchAllowed("  HTTPS://sub.example.org/path?a=1 ", hasPrivateTabs = false, isLowMemory = false))
        assertFalse(FocalCustomTabsPolicy.isPrefetchAllowed("http://example.com", hasPrivateTabs = false, isLowMemory = false))
        assertFalse(FocalCustomTabsPolicy.isPrefetchAllowed("javascript:alert(1)", hasPrivateTabs = false, isLowMemory = false))
        assertFalse(FocalCustomTabsPolicy.isPrefetchAllowed("https://", hasPrivateTabs = false, isLowMemory = false))
        assertFalse(FocalCustomTabsPolicy.isPrefetchAllowed(null, hasPrivateTabs = false, isLowMemory = false))
        assertFalse(FocalCustomTabsPolicy.isPrefetchAllowed("https://example.com", hasPrivateTabs = true, isLowMemory = false))
        assertFalse(FocalCustomTabsPolicy.isPrefetchAllowed("https://example.com", hasPrivateTabs = false, isLowMemory = true))
    }

    @Test
    fun customTabsService_warmsEngineAndRespectsPrivateAndLowMemoryGuards() {
        val app = ApplicationProvider.getApplicationContext<FocalApplication>()
        app.setHasPrivateTabs(false)
        val fakeEngine = FakeCustomTabEngine()
        val service = Robolectric.buildService(TestableCustomTabsService::class.java).create().get()
        service.engineOverride = fakeEngine
        service.lowMemoryOverride = false

        assertNotNull(service.onBind(Intent(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION)))
        assertTrue(service.invokeNewSession())
        assertTrue(service.invokeWarmup())
        assertEquals(1, fakeEngine.warmupCalls)

        val uri = Uri.parse("https://example.com/news")
        assertTrue(service.invokeMayLaunchUrl(uri))
        assertEquals(listOf("https://example.com/news"), fakeEngine.prefetchedUrls)

        // Private tabs present blocks prefetch
        app.setHasPrivateTabs(true)
        assertFalse(service.invokeMayLaunchUrl(Uri.parse("https://example.com/blocked-private")))
        assertEquals(listOf("https://example.com/news"), fakeEngine.prefetchedUrls)

        // Low memory blocks prefetch
        app.setHasPrivateTabs(false)
        service.lowMemoryOverride = true
        assertFalse(service.invokeMayLaunchUrl(Uri.parse("https://example.com/blocked-lowmem")))
        assertEquals(listOf("https://example.com/news"), fakeEngine.prefetchedUrls)

        // Non-HTTPS rejected even when allowed
        service.lowMemoryOverride = false
        assertFalse(service.invokeMayLaunchUrl(Uri.parse("http://example.com/insecure")))
        assertEquals(listOf("https://example.com/news"), fakeEngine.prefetchedUrls)
        app.setHasPrivateTabs(false)
    }

    @Test
    fun customTabsService_isDeviceLowMemoryReadsActivityManagerMemoryInfo() {
        val app = ApplicationProvider.getApplicationContext<FocalApplication>()
        val am = app.getSystemService(ActivityManager::class.java)!!
        shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { lowMemory = true })
        assertTrue(FocalCustomTabsService.isDeviceLowMemory(app))
        shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { lowMemory = false })
        assertFalse(FocalCustomTabsService.isDeviceLowMemory(app))
    }

    @Test
    fun browserSessionViewModel_updatesHasPrivateTabsCallbackIncludingHibernatedPrivateTabs() {
        val app = ApplicationProvider.getApplicationContext<FocalApplication>()
        val engine = FakeCustomTabEngine()
        val db = Room.inMemoryDatabaseBuilder(app, FocalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.openHelper.writableDatabase
        val syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        var reportedPrivate = false
        val vm = BrowserSessionViewModel(
            browserEngine = engine,
            database = db,
            syncManager = syncManager,
            maxLiveWebViewSessions = 1,
            onHasPrivateTabsChanged = { reportedPrivate = it },
        )
        try {
            assertFalse(reportedPrivate)
            vm.openUrlInTab("https://private.example", privateMode = true)
            val privateTabId = requireNotNull(vm.selectedTabId.value)
            assertTrue("Opening a private tab must report hasPrivateTabs=true", reportedPrivate)

            // Opening a regular tab hibernates the single live private WebView (cap=1),
            // yet the private tab metadata still exists in RAM so prefetch must remain blocked.
            vm.openUrlInTab("https://public.example", privateMode = false, forceNewTab = true)
            assertNull("Private WebView should be hibernated under cap=1", vm.liveSessions.value[privateTabId])
            assertTrue("Hibernated private tab must keep hasPrivateTabs=true", reportedPrivate)

            vm.closeTab(privateTabId, emptyList())
            assertFalse("Closing the last private tab must reset hasPrivateTabs=false", reportedPrivate)
        } finally {
            vm.viewModelScope.cancel()
            ShadowLooper.idleMainLooper()
            Thread.sleep(60L)
            db.close()
        }
    }

    @Test
    fun browserSessionViewModel_keepsGlobalTimersRunningWhenCustomTabIsForeground() {
        val app = ApplicationProvider.getApplicationContext<FocalApplication>()
        val engine = FakeCustomTabEngine()
        val db = Room.inMemoryDatabaseBuilder(app, FocalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.openHelper.writableDatabase
        val syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        var customTabForeground = true
        val vm = BrowserSessionViewModel(
            browserEngine = engine,
            database = db,
            syncManager = syncManager,
            hasOtherForegroundHost = { customTabForeground },
        )
        try {
            vm.openUrlInTab("https://example.com")
            vm.onAppForegroundChanged(inForeground = false)
            assertFalse(
                "BrowserActivity.onStop must not pause global WebView timers while a Custom Tab is foreground",
                engine.timersPaused,
            )
            customTabForeground = false
            vm.onAppForegroundChanged(inForeground = false)
            assertTrue(
                "Global WebView timers should pause once neither BrowserActivity nor a Custom Tab is foreground",
                engine.timersPaused,
            )
        } finally {
            val vmJob = vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job]
            vm.viewModelScope.cancel()
            val deadlineNs = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < deadlineNs && vmJob?.isCompleted == false) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(10L)
            }
            ShadowLooper.idleMainLooper()
            Thread.sleep(60L)
            db.close()
        }
    }

    @Test
    fun customTabViewModel_appliesSettingsLoadsOnceAndDisposesOnClear() {
        val engine = FakeCustomTabEngine()
        val vm = TestableCustomTabViewModel(engine)
        val settings = FocalBrowserSettings(
            globalPrivacyControlEnabled = false,
            deAmpEnabled = false,
            passkeysEnabled = false,
            blockCookieBanners = false,
            httpsFirstEnabled = false,
            zoomOnEveryPage = true,
        )

        val first = vm.ensureSession("https://example.com/start", settings) as FakeCustomTabSession
        assertFalse(first.isPrivate)
        assertNull(first.spaceId)
        assertEquals(listOf("https://example.com/start"), first.loadedUrls)
        assertEquals(false, first.gpcEnabled)
        assertEquals(false, first.deAmpEnabled)
        assertEquals(false, first.passkeysEnabled)
        assertEquals(false, first.blockCookieBannersEnabled)
        assertEquals(false, first.httpsFirstEnabled)
        assertEquals(true, first.zoomOnEveryPage)

        // Calling again (e.g., after configuration change) reuses session without reloading
        val second = vm.ensureSession("https://example.com/start", FocalBrowserSettings())
        assertSame(first, second)
        assertEquals(listOf("https://example.com/start"), first.loadedUrls)
        assertFalse(first.disposed)

        vm.clearForTest()
        assertTrue("Session must be disposed when ViewModel clears", first.disposed)
        assertNull(vm.session)
    }

    class TestableCustomTabsService : FocalCustomTabsService() {
        var engineOverride: BrowserEngine? = null
        var lowMemoryOverride: Boolean? = null

        override fun resolveBrowserEngine(): BrowserEngine? = engineOverride ?: super.resolveBrowserEngine()

        override fun resolveIsLowMemory(): Boolean = lowMemoryOverride ?: super.resolveIsLowMemory()

        fun invokeNewSession(): Boolean =
            newSession(CustomTabsSessionToken.createMockSessionTokenForTesting())

        fun invokeWarmup(): Boolean = onWarmup(0L)

        fun invokeMayLaunchUrl(url: Uri?): Boolean = mayLaunchUrlForPolicy(url)
    }

    private class TestableCustomTabViewModel(engine: BrowserEngine) : FocalCustomTabViewModel(engine) {
        fun clearForTest() = onCleared()
    }
}

internal class FakeCustomTabEngine : BrowserEngine {
    var warmupCalls: Int = 0
    var timersPaused: Boolean = false
    val prefetchedUrls = mutableListOf<String>()
    val sessions = mutableListOf<FakeCustomTabSession>()

    override fun warmup() {
        warmupCalls += 1
    }

    override fun setGlobalTimersPaused(paused: Boolean) {
        timersPaused = paused
    }

    override fun createSession(isPrivate: Boolean, spaceId: String?): EngineSession {
        val session = FakeCustomTabSession(
            sessionId = UUID.randomUUID().toString(),
            isPrivate = isPrivate,
            spaceId = spaceId,
        )
        sessions += session
        return session
    }

    override fun prefetchUrl(url: String) {
        prefetchedUrls += url
    }

    override fun clearEphemeralData() = Unit
    override fun shutdown() = Unit
}

internal class FakeCustomTabSession(
    override val sessionId: String = "ct-session",
    override val isPrivate: Boolean = false,
    override val spaceId: String? = null,
) : EngineSession {
    val mutableState = MutableStateFlow(
        EngineSessionState(sessionId = sessionId, isPrivate = isPrivate, spaceId = spaceId),
    )
    override val state: StateFlow<EngineSessionState> = mutableState.asStateFlow()

    val mutableTelemetry = MutableStateFlow(EngineTelemetryState())
    override val telemetry: StateFlow<EngineTelemetryState> = mutableTelemetry.asStateFlow()

    private val mutableEvents = MutableSharedFlow<EngineSessionEvent>(extraBufferCapacity = 8)
    override val events: SharedFlow<EngineSessionEvent> = mutableEvents.asSharedFlow()

    val loadedUrls = mutableListOf<String>()
    var gpcEnabled: Boolean = true
        private set
    var deAmpEnabled: Boolean = true
        private set
    var passkeysEnabled: Boolean = true
        private set
    var blockCookieBannersEnabled: Boolean = true
        private set
    var httpsFirstEnabled: Boolean = true
        private set
    var zoomOnEveryPage: Boolean = false
        private set
    var retryCalls: Int = 0
    var goBackCalls: Int = 0
    var disposed: Boolean = false
    var popupHandler: ((EngineSession) -> Unit)? = null

    override fun setPopupWindowHandler(handler: ((EngineSession) -> Unit)?) { popupHandler = handler }

    override fun loadUrl(url: String, headers: Map<String, String>) {
        loadedUrls += url
        mutableState.value = mutableState.value.copy(
            url = url,
            domain = url.substringAfter("://").substringBefore("/"),
            isHttps = url.startsWith("https://", ignoreCase = true),
            isLoading = true,
            loadProgress = 10,
            loadError = null,
        )
    }

    override fun reload() = Unit
    override fun retryFailedLoad(expectedGeneration: Long?): Boolean {
        retryCalls += 1
        return true
    }

    override fun stopLoading() = Unit
    override fun goBack(): Boolean {
        goBackCalls += 1
        return mutableState.value.canGoBack
    }

    override fun goForward(): Boolean = false
    override fun setSiteOverrides(overrides: OriginOverrides) = Unit
    override fun extractReadableArticle(onResult: (ReadableDocument) -> Unit) = Unit
    override fun indexDomParagraphs(onResult: (List<IndexedDomParagraph>) -> Unit) = Unit
    override fun scrollToGroundedParagraph(paraId: Int) = Unit
    override fun checkHasUnsentFormInput(onResult: (Boolean) -> Unit) = onResult(false)
    override fun setPlaybackRate(rate: Float) = Unit
    override fun setMediaPlaying(playing: Boolean) = Unit
    override fun requestElementFullscreenOrPip() = Unit
    override fun findInPage(query: String) = Unit
    override fun clearFindInPage() = Unit
    override fun setGlobalPrivacyControl(enabled: Boolean) { gpcEnabled = enabled }
    override fun setDeAmpEnabled(enabled: Boolean) { deAmpEnabled = enabled }
    override fun setPasskeysEnabled(enabled: Boolean) { passkeysEnabled = enabled }
    override fun setBlockCookieBanners(enabled: Boolean) { blockCookieBannersEnabled = enabled }
    override fun setHttpsFirstEnabled(enabled: Boolean) { httpsFirstEnabled = enabled }
    override fun setZoomOnEveryPage(enabled: Boolean) { zoomOnEveryPage = enabled }
    override fun dispose() { disposed = true }
}
