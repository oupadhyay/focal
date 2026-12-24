package app.focal

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.adblock.AdblockFilterListManager
import app.focal.adblock.NativeAdblockController
import app.focal.ai.GroundedPageSummary
import app.focal.ai.IndexedParagraph
import app.focal.ai.LocalSummarizer
import app.focal.ai.LocalSummarizerBackend
import app.focal.ai.cloud.CloudAiConnectionManager
import app.focal.ai.cloud.CloudPageAssistant
import app.focal.ai.cloud.InMemoryCloudAiSettingsStore
import app.focal.database.FocalDatabase
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.IndexedDomParagraph
import app.focal.engine.api.OriginKeyNormalizer
import app.focal.engine.api.OriginOverrideLookup
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.ReadableDocument
import app.focal.engine.api.SiteThemeMode
import app.focal.feature.media.FocalMediaBridge
import app.focal.sync.InMemorySyncStateStore
import app.focal.sync.SyncRelaySessionManager
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Robolectric + Compose regression tests verifying [FocalRootCoordinator] reads
 * [OriginOverrideRepository.overridesFlow] and [PrivateOriginOverrideStore.overridesFlow]
 * synchronously from their [StateFlow] values with zero transient `emptyMap()` frame that would
 * clobber pre-navigation or surviving session overrides back to clean defaults.
 *
 * Reuses the existing Compose Robolectric Sandbox (`sdk = 34`, `Application::class`,
 * `w412dp-h915dp-xxhdpi`) so zero additional sandboxes are created.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class FocalComposeOverrideClobberRegressionTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var database: FocalDatabase
    private lateinit var repoScope: CoroutineScope
    private lateinit var repo: OriginOverrideRepository
    private lateinit var privateStore: PrivateOriginOverrideStore
    private lateinit var engine: RecordingOverrideEngine
    private lateinit var syncManager: SyncRelaySessionManager
    private lateinit var vm: BrowserSessionViewModel

    private val persistedRegularOverrides = OriginOverrides(
        origin = "example.com",
        blockAdsAndTrackers = false,
        siteThemeMode = SiteThemeMode.DARK,
        overridePublisherFonts = true,
        pageZoomPercent = 135,
        javascriptEnabled = false,
        desktopSite = true,
        autoReaderMode = false,
        hiddenCssSelectors = listOf(".promo-banner"),
    )

    private val persistedPrivateOverrides = OriginOverrides(
        origin = "secret.example",
        blockAdsAndTrackers = false,
        siteThemeMode = SiteThemeMode.DARK,
        overridePublisherFonts = true,
        pageZoomPercent = 140,
        javascriptEnabled = false,
        desktopSite = true,
        autoReaderMode = false,
        hiddenCssSelectors = listOf(".tracker-box"),
    )

    private val distinctPrivateExampleOverrides = OriginOverrides(
        origin = "example.com",
        blockAdsAndTrackers = true,
        siteThemeMode = SiteThemeMode.LIGHT,
        overridePublisherFonts = false,
        pageZoomPercent = 160,
        javascriptEnabled = true,
        desktopSite = false,
        autoReaderMode = true,
        hiddenCssSelectors = listOf(".private-secret"),
    )

    @Before
    fun setUp() {
        FocalMediaBridge.clearAll()
        FocalMediaBridge.clearMediaHandlers()

        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            FocalDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
        // Warm Room before constructing BrowserSessionViewModel per project teardown invariant
        database.openHelper.writableDatabase

        val now = System.currentTimeMillis()
        runBlocking {
            database.spaceDao().upsertAll(
                listOf(
                    SpaceEntity("personal", "Personal", "#F4725E", 0, now, autoTidyEnabled = false),
                ),
            )
            database.tabMetadataDao().upsertAll(
                listOf(
                    TabMetadataEntity(
                        id = "tab-regular",
                        spaceId = "personal",
                        url = "https://www.example.com/article",
                        domain = "example.com",
                        title = "Example Article",
                        createdAtEpochMs = now - 10_000L,
                        lastActiveEpochMs = now - 10_000L,
                    ),
                ),
            )
        }

        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        repo = OriginOverrideRepository(dao = database.originOverrideDao(), scope = repoScope)
        runBlocking {
            assertTrue("Repository must hydrate cleanly", repo.awaitInitialHydration(timeoutMs = 2_000L))
            repo.update("example.com") { persistedRegularOverrides }
            withTimeout(2_000L) {
                while (database.originOverrideDao().getOverrideForOrigin("example.com") == null) {
                    delay(10L)
                }
            }
        }

        privateStore = PrivateOriginOverrideStore().apply {
            update("secret.example") { persistedPrivateOverrides }
        }

        engine = RecordingOverrideEngine(
            regularLookup = repo,
            privateLookup = privateStore,
        )
        syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        vm = BrowserSessionViewModel(
            browserEngine = engine,
            database = database,
            syncManager = syncManager,
            originOverrideRepository = repo,
        )
    }

    @After
    fun tearDown() {
        vm.liveSessions.value.values.forEach { runCatching { it.dispose() } }
        val jobs = listOfNotNull(
            vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job],
            repoScope.coroutineContext[kotlinx.coroutines.Job],
        )
        vm.viewModelScope.cancel()
        repoScope.cancel()
        engine.shutdown()
        FocalMediaBridge.clearAll()
        FocalMediaBridge.clearMediaHandlers()
        val deadlineNs = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadlineNs && jobs.any { !it.isCompleted }) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10L)
        }
        ShadowLooper.idleMainLooper()
        Thread.sleep(60L)
        database.close()
    }

    @Test
    fun preHydratedMount_andPrivateToRegularSwitch_neverClobbersRegularSessionWithDefaults() {
        val allRegularTabs = runBlocking { database.tabMetadataDao().getAllActiveTabsOnce() }
        vm.selectTab("tab-regular", allRegularTabs, captureOutgoingPreview = false)
        val regularSession = vm.getSession("tab-regular") as RecordingOverrideSession
        assertEquals(persistedRegularOverrides, regularSession.state.value.activeOverrides)
        regularSession.recordedSetSiteOverrides.clear()

        mountCoordinator(skipFirstFrameDeferral = true)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        assertTrue(
            "Frame 1 mount with pre-hydrated OriginOverrideRepository must NEVER push defaults; got=${regularSession.recordedSetSiteOverrides}",
            regularSession.recordedSetSiteOverrides.none { it == OriginOverrides(origin = "example.com") },
        )
        assertTrue(
            "Already-synchronized active session should need zero redundant setSiteOverrides calls; got=${regularSession.recordedSetSiteOverrides}",
            regularSession.recordedSetSiteOverrides.isEmpty(),
        )
        assertEquals(persistedRegularOverrides, regularSession.state.value.activeOverrides)

        // Open a Private Aperture tab with populated RAM-only private overrides
        vm.openUrlInTab("https://www.secret.example/private-doc", privateMode = true, forceNewTab = true)
        val privateTabId = vm.selectedTabId.value
        val privateSession = vm.getSession(privateTabId) as RecordingOverrideSession
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        assertTrue(
            "Private session must NEVER be clobbered with defaults; got=${privateSession.recordedSetSiteOverrides}",
            privateSession.recordedSetSiteOverrides.none { it == OriginOverrides(origin = "secret.example") },
        )
        assertEquals(persistedPrivateOverrides, privateSession.state.value.activeOverrides)

        // Switch from Private Aperture BACK to the live Regular tab
        regularSession.recordedSetSiteOverrides.clear()
        vm.selectTab("tab-regular", allRegularTabs, captureOutgoingPreview = false)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        assertTrue(
            "Switching Private -> Regular must NEVER clobber regular session with defaults; got=${regularSession.recordedSetSiteOverrides}",
            regularSession.recordedSetSiteOverrides.none { it == OriginOverrides(origin = "example.com") },
        )
        assertTrue(
            "Switching Private -> Regular must emit zero redundant setSiteOverrides; got=${regularSession.recordedSetSiteOverrides}",
            regularSession.recordedSetSiteOverrides.isEmpty(),
        )
        assertEquals(persistedRegularOverrides, regularSession.state.value.activeOverrides)
    }

    @Test
    fun switchingTabs_buildsTheScreenOnce() {
        val allRegularTabs = runBlocking { database.tabMetadataDao().getAllActiveTabsOnce() }
        vm.selectTab("tab-regular", allRegularTabs, captureOutgoingPreview = false)
        val first = vm.getSession("tab-regular") as RecordingOverrideSession
        mountCoordinator(skipFirstFrameDeferral = true)
        composeRule.waitForIdle()
        assertEquals(1, first.downloadCollectorsStarted.get())

        vm.openUrlInTab("https://www.example.org/", privateMode = false, forceNewTab = true)
        val second = vm.getSession(vm.selectedTabId.value) as RecordingOverrideSession
        composeRule.waitForIdle()
        assertEquals("A second copy of the screen would take downloads", 1, second.downloadCollectorsStarted.get())

        vm.openUrlInTab("https://www.secret.example/doc", privateMode = true, forceNewTab = true)
        val third = vm.getSession(vm.selectedTabId.value) as RecordingOverrideSession
        composeRule.waitForIdle()
        assertEquals(1, third.downloadCollectorsStarted.get())

        vm.selectTab("tab-regular", allRegularTabs, captureOutgoingPreview = false)
        composeRule.waitForIdle()
        assertEquals(2, first.downloadCollectorsStarted.get())
    }

    @Test
    fun privateApertureMount_withPopulatedStore_neverClobbersSessionOrTouchesRegularRepo() {
        vm.openUrlInTab("https://www.secret.example/doc", privateMode = true, forceNewTab = true)
        val privateSession = vm.getSession(vm.selectedTabId.value) as RecordingOverrideSession
        assertEquals(persistedPrivateOverrides, privateSession.state.value.activeOverrides)
        privateSession.recordedSetSiteOverrides.clear()

        val regularRepoAccessCount = AtomicInteger(0)
        mountCoordinator(
            skipFirstFrameDeferral = true,
            regularRepoProvider = {
                regularRepoAccessCount.incrementAndGet()
                repo
            },
        )
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        assertTrue(
            "Mounting in Private Aperture with populated PrivateOriginOverrideStore must NEVER push defaults; got=${privateSession.recordedSetSiteOverrides}",
            privateSession.recordedSetSiteOverrides.none { it == OriginOverrides(origin = "secret.example") },
        )
        assertTrue(
            "Already-synchronized private session should receive zero redundant setSiteOverrides calls; got=${privateSession.recordedSetSiteOverrides}",
            privateSession.recordedSetSiteOverrides.isEmpty(),
        )
        assertEquals(persistedPrivateOverrides, privateSession.state.value.activeOverrides)
        assertEquals(
            "Private Aperture composition must NEVER invoke originOverrideRepositoryProvider",
            0,
            regularRepoAccessCount.get(),
        )
    }

    @Test
    fun coldStartFrame1ToFrame2Transition_withPreHydratedRepo_neverClobbersSessionWithDefaults() {
        val allRegularTabs = runBlocking { database.tabMetadataDao().getAllActiveTabsOnce() }
        vm.selectTab("tab-regular", allRegularTabs, captureOutgoingPreview = false)
        val regularSession = vm.getSession("tab-regular") as RecordingOverrideSession
        assertEquals(persistedRegularOverrides, regularSession.state.value.activeOverrides)
        regularSession.recordedSetSiteOverrides.clear()

        val regularRepoAccessCount = AtomicInteger(0)
        val firstFrameRenderedCount = AtomicInteger(0)
        composeRule.mainClock.autoAdvance = false
        try {
            mountCoordinator(
                skipFirstFrameDeferral = false,
                regularRepoProvider = {
                    regularRepoAccessCount.incrementAndGet()
                    repo
                },
                onComposeFirstFrameRendered = {
                    firstFrameRenderedCount.incrementAndGet()
                },
            )

            // Frame 1 paused strictly BEFORE withFrameNanos releases postFirstFrameReady
            assertEquals(
                "Frame 1 must still be pending before clock advances",
                0,
                firstFrameRenderedCount.get(),
            )
            assertEquals(
                "Frame 1 must NEVER invoke originOverrideRepositoryProvider",
                0,
                regularRepoAccessCount.get(),
            )
            assertTrue(
                "Frame 1 must emit 0 setSiteOverrides calls; got=${regularSession.recordedSetSiteOverrides}",
                regularSession.recordedSetSiteOverrides.isEmpty(),
            )

            // Advance past Frame 1 -> Frame 2
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.mainClock.autoAdvance = true
            composeRule.mainClock.advanceTimeBy(300L)
            composeRule.waitForIdle()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }

        assertEquals(
            "Frame 1 callback must fire once on Frame 2",
            1,
            firstFrameRenderedCount.get(),
        )
        assertEquals(
            "Frame 2 must invoke originOverrideRepositoryProvider once",
            1,
            regularRepoAccessCount.get(),
        )
        assertTrue(
            "Frame 1 -> Frame 2 transition with pre-hydrated repo must NEVER clobber session with defaults; got=${regularSession.recordedSetSiteOverrides}",
            regularSession.recordedSetSiteOverrides.none { it == OriginOverrides(origin = "example.com") },
        )
        assertTrue(
            "Frame 1 -> Frame 2 transition should emit zero redundant setSiteOverrides; got=${regularSession.recordedSetSiteOverrides}",
            regularSession.recordedSetSiteOverrides.isEmpty(),
        )
        assertEquals(persistedRegularOverrides, regularSession.state.value.activeOverrides)
    }

    @Test
    fun togglingPrivateApertureOverLiveRegularTab_neverClobbersOrBleedsPrivateOverridesIntoRegularSession() {
        val allRegularTabs = runBlocking { database.tabMetadataDao().getAllActiveTabsOnce() }
        vm.selectTab("tab-regular", allRegularTabs, captureOutgoingPreview = false)
        val regularSession = vm.getSession("tab-regular") as RecordingOverrideSession
        assertEquals(persistedRegularOverrides, regularSession.state.value.activeOverrides)
        regularSession.recordedSetSiteOverrides.clear()

        val regularRepoAccessCount = AtomicInteger(0)
        mountCoordinator(
            skipFirstFrameDeferral = true,
            regularRepoProvider = {
                regularRepoAccessCount.incrementAndGet()
                repo
            },
        )
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()
        val repoAccessBefore = regularRepoAccessCount.get()
        assertTrue("Regular mount must resolve regular repository", repoAccessBefore >= 1)

        // Sub-case 4a: privateStore has NO entry for "example.com" -> toggling Private Aperture must NOT clobber to defaults
        vm.setPrivateAperture(true)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        assertTrue(
            "setPrivateAperture(true) over live Regular tab must emit 0 setSiteOverrides; got=${regularSession.recordedSetSiteOverrides}",
            regularSession.recordedSetSiteOverrides.isEmpty(),
        )
        assertEquals(persistedRegularOverrides, regularSession.state.value.activeOverrides)
        assertEquals(
            "Toggling Private Aperture over live Regular tab must not churn regularOverrideRepo",
            repoAccessBefore,
            regularRepoAccessCount.get(),
        )

        vm.openSearchSheet(forNewTab = true, privateMode = true)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        assertTrue(
            "openSearchSheet(privateMode=true) over live Regular tab must emit 0 setSiteOverrides; got=${regularSession.recordedSetSiteOverrides}",
            regularSession.recordedSetSiteOverrides.isEmpty(),
        )
        assertEquals(persistedRegularOverrides, regularSession.state.value.activeOverrides)

        // Sub-case 4b: privateStore HAS distinctPrivateExampleOverrides for "example.com" -> zero Private -> Regular bleed
        privateStore.update("example.com") { distinctPrivateExampleOverrides }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        assertTrue(
            "Updating privateStore while Private Search is open over Regular tab must emit 0 setSiteOverrides; got=${regularSession.recordedSetSiteOverrides}",
            regularSession.recordedSetSiteOverrides.isEmpty(),
        )
        assertEquals(persistedRegularOverrides, regularSession.state.value.activeOverrides)

        vm.setOverlaySheet(ActiveOverlaySheet.None)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        vm.setPrivateAperture(true)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        vm.openSearchSheet(forNewTab = true, privateMode = true)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        assertTrue(
            "Re-entering Private Aperture with populated privateStore must emit 0 setSiteOverrides on Regular tab; got=${regularSession.recordedSetSiteOverrides}",
            regularSession.recordedSetSiteOverrides.isEmpty(),
        )
        assertEquals(persistedRegularOverrides, regularSession.state.value.activeOverrides)

        // Sub-case 4c: PageMenu Site Controls toggle while isPrivateAperture == true over tab-regular routes strictly to Regular repo
        vm.setOverlaySheet(ActiveOverlaySheet.PageMenu)
        vm.setPrivateAperture(true)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Desktop Site").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        assertEquals(
            "PageMenu Desktop Site toggle over Regular tab must mutate Regular repo",
            false,
            repo.getOverridesForOrigin("example.com")?.desktopSite,
        )
        assertEquals(
            "PageMenu Desktop Site toggle over Regular tab must update Regular session",
            false,
            regularSession.state.value.activeOverrides?.desktopSite,
        )
        assertEquals(
            "PageMenu toggle over Regular tab must NEVER corrupt privateStore",
            distinctPrivateExampleOverrides,
            privateStore.getOverridesForOrigin("example.com"),
        )
    }

    @Test
    fun togglingRegularSpaceOverLivePrivateTab_neverReadsRegularRepoOrBleedsRegularOverridesIntoPrivateSession() {
        privateStore.update("example.com") { distinctPrivateExampleOverrides }
        vm.openUrlInTab("https://www.example.com/private-article", privateMode = true, forceNewTab = true)
        val privateSession = vm.getSession(vm.selectedTabId.value) as RecordingOverrideSession
        assertEquals(distinctPrivateExampleOverrides, privateSession.state.value.activeOverrides)
        privateSession.recordedSetSiteOverrides.clear()

        val regularRepoAccessCount = AtomicInteger(0)
        mountCoordinator(
            skipFirstFrameDeferral = true,
            regularRepoProvider = {
                regularRepoAccessCount.incrementAndGet()
                repo
            },
        )
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        // Trigger all 3 State S6 entry paths (Private session live while isPrivateAperture flips false)
        vm.selectSpace("personal")
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        vm.openSearchSheet(forNewTab = true, privateMode = false)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        vm.setPrivateAperture(false)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        assertEquals(
            "State S6 (live Private tab while peeking at Regular Space/Search) must NEVER access regular repo",
            0,
            regularRepoAccessCount.get(),
        )
        assertTrue(
            "State S6 must emit 0 setSiteOverrides on Private session; got=${privateSession.recordedSetSiteOverrides}",
            privateSession.recordedSetSiteOverrides.isEmpty(),
        )
        assertEquals(distinctPrivateExampleOverrides, privateSession.state.value.activeOverrides)
    }

    @Test
    fun elementZappedDuringApertureToggle_routesStrictlyToEmittingSessionStore() {
        // Sub-case 6a: Regular tab emits ElementZapped while isPrivateAperture == true
        val allRegularTabs = runBlocking { database.tabMetadataDao().getAllActiveTabsOnce() }
        vm.selectTab("tab-regular", allRegularTabs, captureOutgoingPreview = false)
        val regularSession = vm.getSession("tab-regular") as RecordingOverrideSession

        mountCoordinator(skipFirstFrameDeferral = true)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        vm.openSearchSheet(forNewTab = true, privateMode = true)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        regularSession.emitEvent(
            EngineSessionEvent.ElementZapped(
                origin = "example.com",
                cssSelector = ".late-regular-ad",
            ),
        )
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        assertTrue(
            "Regular session ElementZapped during Private Aperture toggle must persist to Regular repo",
            repo.getOverridesForOrigin("example.com")?.hiddenCssSelectors?.contains(".late-regular-ad") == true,
        )
        assertNull(
            "Regular session ElementZapped must NEVER pollute privateStore",
            privateStore.getOverridesForOrigin("example.com"),
        )
        assertTrue(
            "Regular session ElementZapped must apply to Regular activeSession",
            regularSession.state.value.activeOverrides?.hiddenCssSelectors?.contains(".late-regular-ad") == true,
        )

        // Sub-case 6b: Private tab emits ElementZapped while isPrivateAperture == false
        vm.openUrlInTab("https://www.secret.example/doc", privateMode = true, forceNewTab = true)
        val privateSession = vm.getSession(vm.selectedTabId.value) as RecordingOverrideSession
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        vm.setPrivateAperture(false)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        privateSession.emitEvent(
            EngineSessionEvent.ElementZapped(
                origin = "secret.example",
                cssSelector = ".late-private-banner",
            ),
        )
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        assertTrue(
            "Private session ElementZapped during Regular Space peek must persist to privateStore",
            privateStore.getOverridesForOrigin("secret.example")?.hiddenCssSelectors?.contains(".late-private-banner") == true,
        )
        assertNull(
            "Private session ElementZapped must NEVER write to Regular repo",
            repo.getOverridesForOrigin("secret.example"),
        )
        assertTrue(
            "Private session ElementZapped must apply to Private activeSession",
            privateSession.state.value.activeOverrides?.hiddenCssSelectors?.contains(".late-private-banner") == true,
        )
    }

    private fun mountCoordinator(
        skipFirstFrameDeferral: Boolean,
        regularRepoProvider: () -> OriginOverrideRepository? = { repo },
        onComposeFirstFrameRendered: () -> Unit = {},
    ) {
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        val adblock = NativeAdblockController(autoLoadNativeLibrary = false)
        val filterMgr = AdblockFilterListManager(
            context = appContext,
            adblockController = adblock,
            datCacheFile = File(tempFolder.root, "filters_${UUID.randomUUID()}.dat"),
        )
        val summarizer = object : LocalSummarizer {
            override fun detectActiveBackend() = LocalSummarizerBackend.LOCAL_SALIENT_EXTRACTOR
            override suspend fun summarizeAndGround(
                pageTitle: String,
                paragraphs: List<IndexedParagraph>,
                targetBullets: Int,
            ) = GroundedPageSummary(pageTitle, persistentListOf(), LocalSummarizerBackend.LOCAL_SALIENT_EXTRACTOR, 0L)
        }
        val cloudStore = InMemoryCloudAiSettingsStore()
        val cloudAssistant = CloudPageAssistant()
        val cloudConn = CloudAiConnectionManager()

        composeRule.setContent {
            FocalRootCoordinator(
                activity = composeRule.activity,
                sessionVm = vm,
                adblockControllerProvider = { adblock },
                adblockFilterListManagerProvider = { filterMgr },
                databaseProvider = { database },
                localSummarizerProvider = { summarizer },
                cloudAiStoreProvider = { cloudStore },
                cloudPageAssistantProvider = { cloudAssistant },
                cloudAiConnectionManagerProvider = { cloudConn },
                syncManagerProvider = { syncManager },
                getSyncManagerIfInitialized = { null },
                hasPersistedSyncPrefs = { false },
                originOverrideRepositoryProvider = regularRepoProvider,
                privateOriginOverrideStoreProvider = { privateStore },
                onStartInteractiveServicesAfterFirstFrame = {},
                onComposeFirstFrameRendered = onComposeFirstFrameRendered,
                skipFirstFrameDeferral = skipFirstFrameDeferral,
                isAppInForeground = true,
                isInPictureInPictureMode = false,
                externalIntentUri = null,
                onExternalUriConsumed = {},
                pendingLaunchMode = null,
                onLaunchModeConsumed = {},
                instantPendingInput = null,
                onInstantPendingInputConsumed = {},
                allowSearchAutoFocus = false,
                onEnterSystemPip = {},
                onRegisterHardwareKeyboardHandler = {},
                onSyncKeyboardTextInputFocus = {},
                onSyncStopSecurityState = { _, _ -> },
            )
        }
    }

    private class RecordingOverrideEngine(
        private val regularLookup: OriginOverrideLookup,
        private val privateLookup: OriginOverrideLookup,
    ) : BrowserEngine {
        override fun warmup() = Unit
        override fun createSession(isPrivate: Boolean, spaceId: String?): EngineSession =
            RecordingOverrideSession(
                isPrivate = isPrivate,
                spaceId = spaceId,
                overrideLookup = if (isPrivate) privateLookup else regularLookup,
            )
        override fun clearEphemeralData() = Unit
        override fun shutdown() = Unit
    }

    private class RecordingOverrideSession(
        override val isPrivate: Boolean,
        override val spaceId: String?,
        private val overrideLookup: OriginOverrideLookup,
    ) : EngineSession {
        override val sessionId: String = UUID.randomUUID().toString()
        private val _state = MutableStateFlow(
            EngineSessionState(
                sessionId = sessionId,
                isPrivate = isPrivate,
                spaceId = spaceId,
            ),
        )
        override val state: StateFlow<EngineSessionState> = _state.asStateFlow()
        private val _events = MutableSharedFlow<EngineSessionEvent>(extraBufferCapacity = 8)
        override val events: SharedFlow<EngineSessionEvent> = _events.asSharedFlow()

        val recordedSetSiteOverrides = mutableListOf<OriginOverrides>()

        val downloadCollectorsStarted = AtomicInteger(0)
        override val downloadRequests: Flow<EngineSessionEvent.DownloadRequested> = flow {
            downloadCollectorsStarted.incrementAndGet()
            awaitCancellation()
        }

        override fun loadUrl(url: String, headers: Map<String, String>) {
            val normalizedOrigin = OriginKeyNormalizer.normalizeFromUrl(url)
            val resolved = if (normalizedOrigin.isNotEmpty()) {
                overrideLookup.getOverridesForOrigin(normalizedOrigin)?.copy(origin = normalizedOrigin)
                    ?: OriginOverrides(origin = normalizedOrigin)
            } else {
                null
            }
            _state.value = _state.value.copy(
                url = url,
                domain = normalizedOrigin,
                title = url,
                activeOverrides = resolved,
            )
        }

        override fun setSiteOverrides(overrides: OriginOverrides) {
            recordedSetSiteOverrides += overrides
            _state.value = _state.value.copy(activeOverrides = overrides)
        }

        fun emitEvent(event: EngineSessionEvent) {
            assertTrue("Event buffer must accept test event", _events.tryEmit(event))
        }

        override fun reload() = Unit
        override fun stopLoading() = Unit
        override fun goBack(): Boolean = false
        override fun goForward(): Boolean = false
        override fun extractReadableArticle(onResult: (ReadableDocument) -> Unit) = Unit
        override fun indexDomParagraphs(onResult: (List<IndexedDomParagraph>) -> Unit) = onResult(emptyList())
        override fun scrollToGroundedParagraph(paraId: Int) = Unit
        override fun checkHasUnsentFormInput(onResult: (Boolean) -> Unit) = onResult(false)
        override fun setPlaybackRate(rate: Float) = Unit
        override fun setMediaPlaying(playing: Boolean) = Unit
        override fun requestElementFullscreenOrPip() = Unit
        override fun findInPage(query: String) = Unit
        override fun clearFindInPage() = Unit
        override fun dispose() = Unit
    }
}
