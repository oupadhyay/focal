package app.focal

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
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
import app.focal.design.AdaptiveGlassController
import app.focal.design.AppChromeTheme
import app.focal.design.FocalTheme
import app.focal.design.GlassLuminanceState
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
import app.focal.feature.reader.PageMenuAndSiteOverridesSheet
import app.focal.sync.InMemorySyncStateStore
import app.focal.sync.SyncRelaySessionManager
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

/**
 * Robolectric 4.14.1 + Compose UI tests covering Feature F9:
 * - 3-way `Site Theme` (`Auto · Light · Dark`) segmented pill with `onMutateSiteOverrides` AND
 *   legacy `onUpdateSiteOverrides` fallback, repeat-tap idempotence, and `App Theme` non-collision.
 * - Exhaustive 6-state `(SiteThemeMode × javascriptEnabled)` truth table for
 *   `site_theme_js_required_note` plus live JS/mode toggles.
 * - [GlassLuminanceCache] unit invariants (AUTO-only preview bitmap guard, mode & cross-origin
 *   isolation, Private Aperture RAM-only isolation & clear, bounded LRU eviction) AND end-to-end
 *   [FocalRootCoordinator] `web_bottom_dock_backdrop` pixel polarity verification.
 *
 * Reuses existing Compose Sandbox #4 (`sdk = 34`, `Application::class`, `w412dp-h915dp-xxhdpi`)
 * so ZERO additional Robolectric sandboxes are allocated.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class SiteThemeControlsAndGlassCacheTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private var createdDb: FocalDatabase? = null
    private var createdVm: BrowserSessionViewModel? = null
    private var createdScope: CoroutineScope? = null

    @Before
    fun setUp() {
        FocalMediaBridge.clearAll()
        FocalMediaBridge.clearMediaHandlers()
    }

    @After
    fun tearDown() {
        createdVm?.let { vm ->
            vm.liveSessions.value.values.forEach { runCatching { it.dispose() } }
            vm.viewModelScope.cancel()
        }
        createdVm = null
        createdScope?.cancel()
        createdScope = null
        FocalMediaBridge.clearAll()
        FocalMediaBridge.clearMediaHandlers()
        ShadowLooper.idleMainLooper()
        createdDb?.let { db ->
            Thread.sleep(60L)
            db.close()
        }
        createdDb = null
    }

    @Test
    fun siteThemeSegmentedPill_updatesViaAtomicMutatorAndLegacyFallbackIdempotently() {
        var latestAtomic = OriginOverrides(origin = "github.com")
        var atomicMutationCount = 0

        composeRule.setContent {
            var overrides by remember { mutableStateOf(OriginOverrides(origin = "github.com")) }
            FocalTheme(darkGlass = true) {
                PageMenuAndSiteOverridesSheet(
                    domain = "github.com",
                    fullUrl = "https://github.com/oupadhyay/focal",
                    isPrivateAperture = false,
                    canGoBack = false,
                    canGoForward = false,
                    blockedCountInTab = 0L,
                    overrides = overrides,
                    appTheme = AppChromeTheme.DARK,
                    onGoBack = {},
                    onGoForward = {},
                    onReload = {},
                    onCopyCleanLink = {},
                    onShareCleanLink = {},
                    onSaveBookmark = {},
                    onOpenBookmarks = {},
                    onOpenReaderMode = {},
                    onUpdateSiteOverrides = { error("Expected atomic onMutateSiteOverrides path") },
                    onMutateSiteOverrides = { transform ->
                        atomicMutationCount++
                        val next = transform(overrides)
                        overrides = next
                        latestAtomic = next
                    },
                    onUpdateAppTheme = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onAllNodesWithText("Site Settings")[0].performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Dark Web Pages").assertDoesNotExist()
        composeRule.onNodeWithText("Site Theme").assertIsDisplayed()
        composeRule.onNodeWithTag("site_theme_segmented_pill").assertIsDisplayed()
        composeRule.onNodeWithTag("site_theme_option_auto").assertIsSelected()
        composeRule.onNodeWithTag("site_theme_option_light").assertIsNotSelected()
        composeRule.onNodeWithTag("site_theme_option_dark").assertIsNotSelected()

        // F9-T2-04: Tapping already-selected Auto must short-circuit with zero callback invocations
        composeRule.onNodeWithTag("site_theme_option_auto").performClick()
        composeRule.waitForIdle()
        assertEquals(SiteThemeMode.AUTO, latestAtomic.siteThemeMode)
        assertEquals(0, atomicMutationCount)

        // F9-T1-02: Light -> repeat Light (zero callback invocation) -> Dark -> Auto
        composeRule.onNodeWithTag("site_theme_option_light").performClick()
        composeRule.waitForIdle()
        assertEquals(SiteThemeMode.LIGHT, latestAtomic.siteThemeMode)
        composeRule.onNodeWithTag("site_theme_option_light").assertIsSelected()
        assertEquals(1, atomicMutationCount)

        composeRule.onNodeWithTag("site_theme_option_light").performClick()
        composeRule.waitForIdle()
        assertEquals(SiteThemeMode.LIGHT, latestAtomic.siteThemeMode)
        assertEquals(1, atomicMutationCount)

        composeRule.onNodeWithTag("site_theme_option_dark").performClick()
        composeRule.waitForIdle()
        assertEquals(SiteThemeMode.DARK, latestAtomic.siteThemeMode)
        composeRule.onNodeWithTag("site_theme_option_dark").assertIsSelected()
        assertEquals(2, atomicMutationCount)

        composeRule.onNodeWithTag("site_theme_option_auto").performClick()
        composeRule.waitForIdle()
        assertEquals(SiteThemeMode.AUTO, latestAtomic.siteThemeMode)
        composeRule.onNodeWithTag("site_theme_option_auto").assertIsSelected()
        assertEquals(3, atomicMutationCount)
    }

    @Test
    fun siteThemeSegmentedPill_supportsLegacyOnUpdateSiteOverridesFallbackAndIndependentAppTheme() {
        var latestOverrides = OriginOverrides(origin = "example.com")
        var legacyInvocationCount = 0
        var latestAppTheme = AppChromeTheme.DARK

        composeRule.setContent {
            var overrides by remember { mutableStateOf(OriginOverrides(origin = "example.com")) }
            var appTheme by remember { mutableStateOf(AppChromeTheme.DARK) }
            FocalTheme(darkGlass = appTheme.resolveDarkUi(isSystemInDarkTheme = true)) {
                PageMenuAndSiteOverridesSheet(
                    domain = "example.com",
                    fullUrl = "https://example.com/",
                    isPrivateAperture = false,
                    canGoBack = false,
                    canGoForward = false,
                    blockedCountInTab = 0L,
                    overrides = overrides,
                    appTheme = appTheme,
                    onGoBack = {},
                    onGoForward = {},
                    onReload = {},
                    onCopyCleanLink = {},
                    onShareCleanLink = {},
                    onSaveBookmark = {},
                    onOpenBookmarks = {},
                    onOpenReaderMode = {},
                    onUpdateSiteOverrides = { next ->
                        legacyInvocationCount++
                        overrides = next
                        latestOverrides = next
                    },
                    onUpdateAppTheme = { next ->
                        appTheme = next
                        latestAppTheme = next
                    },
                    onDismiss = {},
                )
            }
        }

        composeRule.onAllNodesWithText("Site Settings")[0].performClick()
        composeRule.waitForIdle()

        // F9-T1-03 & V030-T3-08: Interleaved Site Theme & App Theme clicks mutate strictly independently
        composeRule.onNodeWithTag("app_theme_segmented_pill").assertIsDisplayed()
        composeRule.onNodeWithTag("app_theme_option_dark").assertIsSelected()
        composeRule.onNodeWithTag("site_theme_option_auto").assertIsSelected()

        // Repeat tap on already-selected Auto must not invoke legacy callback
        composeRule.onNodeWithTag("site_theme_option_auto").performClick()
        composeRule.waitForIdle()
        assertEquals(0, legacyInvocationCount)

        composeRule.onNodeWithTag("site_theme_option_light").performClick()
        composeRule.waitForIdle()
        assertEquals(SiteThemeMode.LIGHT, latestOverrides.siteThemeMode)
        assertEquals(AppChromeTheme.DARK, latestAppTheme)
        assertEquals(1, legacyInvocationCount)

        composeRule.onNodeWithTag("site_theme_option_light").performClick()
        composeRule.waitForIdle()
        assertEquals(1, legacyInvocationCount)

        composeRule.onNodeWithTag("app_theme_option_light").performClick()
        composeRule.waitForIdle()
        assertEquals(SiteThemeMode.LIGHT, latestOverrides.siteThemeMode)
        assertEquals(AppChromeTheme.LIGHT, latestAppTheme)
        composeRule.onNodeWithTag("app_theme_option_light").assertIsSelected()

        composeRule.onNodeWithTag("site_theme_option_dark").performClick()
        composeRule.waitForIdle()
        assertEquals(SiteThemeMode.DARK, latestOverrides.siteThemeMode)
        assertEquals(AppChromeTheme.LIGHT, latestAppTheme)
        assertEquals(2, legacyInvocationCount)

        composeRule.onNodeWithTag("app_theme_option_system").performClick()
        composeRule.waitForIdle()
        assertEquals(SiteThemeMode.DARK, latestOverrides.siteThemeMode)
        assertEquals(AppChromeTheme.SYSTEM, latestAppTheme)
    }

    @Test
    fun siteThemeJsRequiredNote_strictSixStateTruthTableAndLiveToggles() {
        var overridesState by mutableStateOf(
            OriginOverrides(origin = "docs.example", siteThemeMode = SiteThemeMode.AUTO, javascriptEnabled = true),
        )

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                PageMenuAndSiteOverridesSheet(
                    domain = "docs.example",
                    fullUrl = "https://docs.example/guide",
                    isPrivateAperture = false,
                    canGoBack = false,
                    canGoForward = false,
                    blockedCountInTab = 0L,
                    overrides = overridesState,
                    appTheme = AppChromeTheme.DARK,
                    onGoBack = {},
                    onGoForward = {},
                    onReload = {},
                    onCopyCleanLink = {},
                    onShareCleanLink = {},
                    onSaveBookmark = {},
                    onOpenBookmarks = {},
                    onOpenReaderMode = {},
                    onUpdateSiteOverrides = { overridesState = it },
                    onMutateSiteOverrides = { transform -> overridesState = transform(overridesState) },
                    onUpdateAppTheme = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onAllNodesWithText("Site Settings")[0].performClick()
        composeRule.waitForIdle()

        // Exhaustive 6-combination truth table (F9-T1-04, F9-T2-01)
        val combos = listOf(
            SiteThemeMode.AUTO to true,
            SiteThemeMode.AUTO to false,
            SiteThemeMode.LIGHT to true,
            SiteThemeMode.LIGHT to false,
            SiteThemeMode.DARK to true,
            SiteThemeMode.DARK to false,
        )
        combos.forEach { (mode, jsEnabled) ->
            overridesState = OriginOverrides(
                origin = "docs.example",
                siteThemeMode = mode,
                javascriptEnabled = jsEnabled,
            )
            composeRule.waitForIdle()
            if (mode == SiteThemeMode.LIGHT && !jsEnabled) {
                composeRule.onNodeWithTag("site_theme_js_required_note").assertIsDisplayed()
            } else {
                composeRule.onNodeWithTag("site_theme_js_required_note").assertDoesNotExist()
            }
        }

        // F9-T2-02: Start (LIGHT, js=true), toggle JavaScript OFF -> note appears, toggle ON -> disappears
        overridesState = OriginOverrides(origin = "docs.example", siteThemeMode = SiteThemeMode.LIGHT, javascriptEnabled = true)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("site_theme_js_required_note").assertDoesNotExist()

        composeRule.onNodeWithText("JavaScript").performClick()
        composeRule.waitForIdle()
        assertFalse(overridesState.javascriptEnabled)
        composeRule.onNodeWithTag("site_theme_js_required_note").assertIsDisplayed()

        composeRule.onNodeWithText("JavaScript").performClick()
        composeRule.waitForIdle()
        assertTrue(overridesState.javascriptEnabled)
        composeRule.onNodeWithTag("site_theme_js_required_note").assertDoesNotExist()

        // F9-T2-03: Start (LIGHT, js=false), switch Light -> Dark -> Auto -> note vanishes immediately
        overridesState = OriginOverrides(origin = "docs.example", siteThemeMode = SiteThemeMode.LIGHT, javascriptEnabled = false)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("site_theme_js_required_note").assertIsDisplayed()

        composeRule.onNodeWithTag("site_theme_option_dark").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("site_theme_js_required_note").assertDoesNotExist()

        composeRule.onNodeWithTag("site_theme_option_auto").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("site_theme_js_required_note").assertDoesNotExist()
    }

    @Test
    fun glassLuminanceCache_enforcesAutoOnlyPreviewGuardModeIsolationPrivacyAndBoundedEviction() {
        val cache = GlassLuminanceCache()
        val darkSample = GlassLuminanceState(
            isDarkGlass = true,
            medianLuminance = 0.07f,
            lightStatusBarIcons = true,
            sampledSurfaceArgb = Color.rgb(13, 17, 23),
        )
        val lightSample = GlassLuminanceState(
            isDarkGlass = false,
            medianLuminance = 0.95f,
            lightStatusBarIcons = false,
            sampledSurfaceArgb = Color.rgb(248, 249, 250),
        )
        val darkPreview = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(13, 17, 23))
        }
        try {
            // 1. AUTO-only preview bitmap fallback: used for AUTO, strictly skipped for LIGHT and DARK
            var previewSampleCount = 0
            val previewSampler: (Bitmap) -> GlassLuminanceState? = {
                previewSampleCount++
                darkSample
            }
            assertEquals(
                darkSample,
                cache.resolve("tab-1", "example.com", isPrivate = false, siteThemeMode = SiteThemeMode.AUTO, previewBitmap = darkPreview, samplePreview = previewSampler),
            )
            assertEquals(1, previewSampleCount)

            assertNull(
                "LIGHT mode must NEVER sample stale AUTO preview bitmap",
                cache.resolve("tab-1", "example.com", isPrivate = false, siteThemeMode = SiteThemeMode.LIGHT, previewBitmap = darkPreview, samplePreview = previewSampler),
            )
            assertNull(
                "DARK mode must NEVER sample stale AUTO preview bitmap",
                cache.resolve("tab-1", "example.com", isPrivate = false, siteThemeMode = SiteThemeMode.DARK, previewBitmap = darkPreview, samplePreview = previewSampler),
            )
            assertEquals("Preview sampler must not even be invoked for LIGHT/DARK", 1, previewSampleCount)

            // 2. Mode & cross-origin isolation on the same tabId
            cache.record("tab-1", "WWW.Example.COM", isPrivate = false, siteThemeMode = SiteThemeMode.AUTO, state = darkSample)
            cache.record("tab-1", "example.com", isPrivate = false, siteThemeMode = SiteThemeMode.LIGHT, state = lightSample)
            assertEquals(darkSample, cache.resolve("tab-1", "example.com", isPrivate = false, siteThemeMode = SiteThemeMode.AUTO))
            assertEquals(lightSample, cache.resolve("tab-1", "example.com", isPrivate = false, siteThemeMode = SiteThemeMode.LIGHT))
            assertNull(cache.resolve("tab-1", "example.com", isPrivate = false, siteThemeMode = SiteThemeMode.DARK))
            assertNull(
                "Cross-origin navigation on same tabId must NOT hit prior origin's cached luminance",
                cache.resolve("tab-1", "other.example", isPrivate = false, siteThemeMode = SiteThemeMode.AUTO),
            )

            // 3. Domain cache reuse across different tabIds for matching (normalizedOrigin, siteThemeMode)
            assertEquals(lightSample, cache.resolve("tab-new", "WWW.Example.COM", isPrivate = false, siteThemeMode = SiteThemeMode.LIGHT))
            assertNull(cache.resolve("tab-new", "example.com", isPrivate = false, siteThemeMode = SiteThemeMode.DARK))

            // 4. Private Aperture isolation: never pollutes domainCache, wiped cleanly by clearPrivate()
            val domainCountBeforePrivate = cache.domainEntryCount
            cache.record("priv-1", "secret.example", isPrivate = true, siteThemeMode = SiteThemeMode.DARK, state = darkSample)
            assertEquals(domainCountBeforePrivate, cache.domainEntryCount)
            assertEquals(1, cache.privateTabEntryCount)
            assertEquals(darkSample, cache.resolve("priv-1", "secret.example", isPrivate = true, siteThemeMode = SiteThemeMode.DARK))
            assertNull(
                "Private Aperture domain must NEVER leak into regular mode",
                cache.resolve("reg-other", "secret.example", isPrivate = false, siteThemeMode = SiteThemeMode.DARK),
            )
            cache.clearPrivate()
            assertEquals(0, cache.privateTabEntryCount)
            assertNull(cache.resolve("priv-1", "secret.example", isPrivate = true, siteThemeMode = SiteThemeMode.DARK))

            // 5. Pending polarity defaults respect explicit LIGHT/DARK
            assertFalse(GlassLuminanceCache.defaultPendingDarkGlass(SiteThemeMode.LIGHT, appDarkUi = true, activeSessionIsPrivate = true))
            assertTrue(GlassLuminanceCache.defaultPendingDarkGlass(SiteThemeMode.DARK, appDarkUi = false, activeSessionIsPrivate = false))
            assertTrue(GlassLuminanceCache.defaultPendingDarkGlass(SiteThemeMode.AUTO, appDarkUi = true, activeSessionIsPrivate = false))
            assertFalse(GlassLuminanceCache.defaultPendingDarkGlass(SiteThemeMode.AUTO, appDarkUi = false, activeSessionIsPrivate = false))
            assertTrue(GlassLuminanceCache.defaultPendingDarkGlass(SiteThemeMode.AUTO, appDarkUi = false, activeSessionIsPrivate = true))

            // 6. High-cardinality churn (>32 origins) stays strictly bounded
            for (i in 0 until 45) {
                cache.record("tab-churn-$i", "site-$i.example", isPrivate = false, siteThemeMode = SiteThemeMode.AUTO, state = darkSample)
            }
            assertTrue("regularTabEntryCount must stay <= 24, got ${cache.regularTabEntryCount}", cache.regularTabEntryCount <= 24)
            assertTrue("domainEntryCount must stay <= 32, got ${cache.domainEntryCount}", cache.domainEntryCount <= 32)
        } finally {
            darkPreview.recycle()
        }
    }

    @Test
    fun focalRootCoordinator_siteThemeTransitionsAndPrivateApertureGlassStayIsolatedAndUnpoisoned() {
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(appContext, FocalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        createdDb = db
        // Warm Room before constructing BrowserSessionViewModel per project teardown invariant
        db.openHelper.writableDatabase

        val now = System.currentTimeMillis()
        runBlocking {
            db.spaceDao().upsertAll(listOf(SpaceEntity("personal", "Personal", "#F4725E", 0, now, autoTidyEnabled = false)))
            db.tabMetadataDao().upsertAll(
                listOf(
                    TabMetadataEntity(
                        id = "tab-regular",
                        spaceId = "personal",
                        url = "https://www.example.com/article",
                        domain = "example.com",
                        title = "Example",
                        createdAtEpochMs = now - 5_000L,
                        lastActiveEpochMs = now - 5_000L,
                    ),
                ),
            )
        }

        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        createdScope = repoScope
        val repo = OriginOverrideRepository(dao = db.originOverrideDao(), scope = repoScope)
        runBlocking { assertTrue(repo.awaitInitialHydration(timeoutMs = 2_000L)) }
        val privateStore = PrivateOriginOverrideStore()

        val darkPreviewBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(13, 17, 23))
        }
        val engine = PreviewBearingFakeEngine(
            regularLookup = repo,
            privateLookup = privateStore,
            previewBitmapProvider = { darkPreviewBitmap },
        )
        val syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        val vm = BrowserSessionViewModel(
            browserEngine = engine,
            database = db,
            syncManager = syncManager,
            originOverrideRepository = repo,
        )
        createdVm = vm

        try {
            val allRegularTabs = runBlocking { db.tabMetadataDao().getAllActiveTabsOnce() }
            vm.selectTab("tab-regular", allRegularTabs, captureOutgoingPreview = false)
            vm.setOverlaySheet(ActiveOverlaySheet.None)
            // Populate dark cached preview bitmap for tab-regular while in AUTO
            vm.capturePreviewForTab("tab-regular")
            assertNotNull("Expected dark preview bitmap cached on ViewModel", vm.getCachedPreviewBitmap("tab-regular"))

            val adblock = NativeAdblockController(autoLoadNativeLibrary = false)
            val filterMgr = AdblockFilterListManager(
                context = appContext,
                adblockController = adblock,
                datCacheFile = File(tempFolder.root, "glass_filters_${UUID.randomUUID()}.dat"),
            )
            val summarizer = object : LocalSummarizer {
                override fun detectActiveBackend() = LocalSummarizerBackend.LOCAL_SALIENT_EXTRACTOR
                override suspend fun summarizeAndGround(
                    pageTitle: String,
                    paragraphs: List<IndexedParagraph>,
                    targetBullets: Int,
                ) = GroundedPageSummary(pageTitle, persistentListOf(), LocalSummarizerBackend.LOCAL_SALIENT_EXTRACTOR, 0L)
            }

            composeRule.setContent {
                FocalRootCoordinator(
                    activity = composeRule.activity,
                    sessionVm = vm,
                    adblockControllerProvider = { adblock },
                    adblockFilterListManagerProvider = { filterMgr },
                    databaseProvider = { db },
                    localSummarizerProvider = { summarizer },
                    cloudAiStoreProvider = { InMemoryCloudAiSettingsStore() },
                    cloudPageAssistantProvider = { CloudPageAssistant() },
                    cloudAiConnectionManagerProvider = { CloudAiConnectionManager() },
                    syncManagerProvider = { syncManager },
                    getSyncManagerIfInitialized = { null },
                    hasPersistedSyncPrefs = { false },
                    originOverrideRepositoryProvider = { repo },
                    privateOriginOverrideStoreProvider = { privateStore },
                    onStartInteractiveServicesAfterFirstFrame = {},
                    onComposeFirstFrameRendered = {},
                    skipFirstFrameDeferral = true,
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

            fun sampleBottomDockBackdropLuma(): Double {
                composeRule.waitForIdle()
                composeRule.mainClock.advanceTimeBy(300L)
                composeRule.waitForIdle()
                val bounds = composeRule.onNodeWithTag("web_bottom_dock_backdrop")
                    .fetchSemanticsNode()
                    .boundsInWindow
                val decorView = composeRule.activity.window.decorView
                val bmp = Bitmap.createBitmap(
                    decorView.width.coerceAtLeast(1),
                    decorView.height.coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888,
                )
                return try {
                    val canvas = Canvas(bmp)
                    composeRule.activity.runOnUiThread {
                        decorView.draw(canvas)
                    }
                    val sx = (bounds.left + 8f).toInt().coerceIn(0, bmp.width - 1)
                    val sy = (bounds.bottom - 8f).toInt().coerceIn(0, bmp.height - 1)
                    val px = bmp.getPixel(sx, sy)
                    (0.2126 * Color.red(px) + 0.7152 * Color.green(px) + 0.0722 * Color.blue(px)) / 255.0
                } finally {
                    bmp.recycle()
                }
            }

            // 1. AUTO with dark preview bitmap -> settles into GlassLuminanceCache (sampledSurfaceArgb != null)
            val autoLuma = sampleBottomDockBackdropLuma()
            assertTrue("Expected dark bottom dock backdrop under AUTO with dark preview, got luma=$autoLuma", autoLuma < 0.20)

            // Pause live PixelCopy settling (fake session has no WebView surface) while keeping the
            // settled AUTO dark glassState active on the outgoing frame to prove zero Bug-G1 poisoning.
            val regularSession = vm.getSession("tab-regular") as PreviewBearingFakeSession
            regularSession.setLoading(true)

            // 2. Switch example.com AUTO -> LIGHT -> must NOT reuse dark AUTO preview or poison LIGHT cache!
            repo.update("example.com") { it.copy(siteThemeMode = SiteThemeMode.LIGHT) }
            val lightLuma = sampleBottomDockBackdropLuma()
            assertTrue("Expected light bottom dock backdrop (#F6F6F8) after AUTO -> LIGHT, got luma=$lightLuma", lightLuma > 0.85)

            // 3. Switch example.com LIGHT -> DARK -> bottom dock backdrop snaps back dark
            repo.update("example.com") { it.copy(siteThemeMode = SiteThemeMode.DARK) }
            val darkLuma = sampleBottomDockBackdropLuma()
            assertTrue("Expected dark bottom dock backdrop (#0A0A0A) after LIGHT -> DARK, got luma=$darkLuma", darkLuma < 0.20)

            // 4. Switch example.com DARK -> LIGHT again -> still light (proves zero stale dark poisoning)
            repo.update("example.com") { it.copy(siteThemeMode = SiteThemeMode.LIGHT) }
            val secondLightLuma = sampleBottomDockBackdropLuma()
            assertTrue("Expected light bottom dock backdrop after DARK -> LIGHT, got luma=$secondLightLuma", secondLightLuma > 0.85)

            // 5. Switch example.com LIGHT -> AUTO -> restores cached AUTO dark sample immediately
            repo.update("example.com") { it.copy(siteThemeMode = SiteThemeMode.AUTO) }
            val backToAutoLuma = sampleBottomDockBackdropLuma()
            assertTrue("Expected cached AUTO dark backdrop restored on LIGHT -> AUTO, got luma=$backToAutoLuma", backToAutoLuma < 0.20)

            // 6. Private Aperture on secret.example: AUTO -> LIGHT -> DARK updates polarity with ZERO Room writes
            vm.openUrlInTab("https://secret.example/private", privateMode = true, forceNewTab = true)
            (vm.getSession(vm.selectedTabId.value) as PreviewBearingFakeSession).setLoading(true)
            privateStore.update("secret.example") { it.copy(siteThemeMode = SiteThemeMode.LIGHT) }
            val privateLightLuma = sampleBottomDockBackdropLuma()
            assertTrue("Private tab LIGHT mode must update bottom dock backdrop to light, got luma=$privateLightLuma", privateLightLuma > 0.85)

            privateStore.update("secret.example") { it.copy(siteThemeMode = SiteThemeMode.DARK) }
            val privateDarkLuma = sampleBottomDockBackdropLuma()
            assertTrue("Private tab DARK mode must update bottom dock backdrop to dark, got luma=$privateDarkLuma", privateDarkLuma < 0.20)

            // Verify zero Room rows ever written for secret.example
            val persistedSecret = runBlocking { db.originOverrideDao().getOverrideForOrigin("secret.example") }
            assertNull("Private Aperture site theme toggles must NEVER write to Room", persistedSecret)
        } finally {
            darkPreviewBitmap.recycle()
        }
    }

    @Test
    fun adaptiveGlassController_monotonicSampleGenerationDiscardsStaleInFlightReadbacks() {
        val controller = AdaptiveGlassController()
        try {
            val gen0 = controller.currentSampleGeneration()
            // Simulate switching AUTO -> LIGHT while an older AUTO dark PixelCopy is still in flight
            controller.resetSurfaceForPendingSample(defaultDarkGlass = false)
            val gen1 = controller.currentSampleGeneration()
            assertTrue("resetSurfaceForPendingSample must advance sampleGeneration", gen1 > gen0)
            assertFalse(controller.state.value.isDarkGlass)
            assertNull(controller.state.value.sampledSurfaceArgb)

            val appliedStale = controller.applyMeasuredLuminanceIfCurrent(
                expectedGeneration = gen0,
                medianLuminance = 0.06f,
                sampledSurfaceArgb = Color.rgb(60, 10, 80),
            )
            assertFalse("Stale outgoing PixelCopy readback must be discarded", appliedStale)
            assertFalse("Discarded stale readback must not flip LIGHT pending glass dark", controller.state.value.isDarkGlass)
            assertNull("Discarded stale readback must not populate sampledSurfaceArgb", controller.state.value.sampledSurfaceArgb)

            // Current-generation readback applies cleanly
            val appliedFresh = controller.applyMeasuredLuminanceIfCurrent(
                expectedGeneration = gen1,
                medianLuminance = 0.94f,
                sampledSurfaceArgb = Color.rgb(248, 249, 250),
            )
            assertTrue("Current-generation readback must apply", appliedFresh)
            assertEquals(Color.rgb(248, 249, 250), controller.state.value.sampledSurfaceArgb)

            // applyCachedState, resetToDarkOled, and invalidateInFlightSamples all invalidate prior epochs
            val genBeforeCache = controller.currentSampleGeneration()
            controller.applyCachedState(
                GlassLuminanceState(
                    isDarkGlass = false,
                    medianLuminance = 0.95f,
                    lightStatusBarIcons = false,
                    sampledSurfaceArgb = Color.WHITE,
                ),
            )
            assertFalse(controller.applyMeasuredLuminanceIfCurrent(genBeforeCache, 0.05f, Color.BLACK))
            assertEquals(Color.WHITE, controller.state.value.sampledSurfaceArgb)

            val genBeforeInvalidate = controller.currentSampleGeneration()
            controller.invalidateInFlightSamples()
            assertFalse(controller.applyMeasuredLuminanceIfCurrent(genBeforeInvalidate, 0.05f, Color.BLACK))

            val genBeforeReset = controller.currentSampleGeneration()
            controller.resetToDarkOled()
            assertFalse(controller.applyMeasuredLuminanceIfCurrent(genBeforeReset, 0.95f, Color.WHITE))
            assertTrue(controller.state.value.isDarkGlass)
            assertNull(controller.state.value.sampledSurfaceArgb)
        } finally {
            controller.close()
        }
    }

    @Test
    fun pageMenuAutoToLightDismiss_neverFlashesStaleDarkCoverOrPoisonsLightDomainCache() {
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(appContext, FocalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.openHelper.writableDatabase
        createdDb = db

        val now = System.currentTimeMillis()
        runBlocking {
            db.spaceDao().upsertSpace(
                SpaceEntity(
                    id = "personal",
                    name = "Personal",
                    ambientHex = "#242830",
                    sortOrder = 0,
                    updatedAtEpochMs = now,
                ),
            )
            db.tabMetadataDao().upsertTab(
                TabMetadataEntity(
                    id = "tab-1",
                    spaceId = "personal",
                    url = "https://www.example.com/article-1",
                    domain = "example.com",
                    title = "Article 1",
                    lastActiveEpochMs = now,
                    createdAtEpochMs = now,
                ),
            )
            db.tabMetadataDao().upsertTab(
                TabMetadataEntity(
                    id = "tab-2",
                    spaceId = "personal",
                    url = "https://www.example.com/article-2",
                    domain = "example.com",
                    title = "Article 2",
                    lastActiveEpochMs = now - 1_000L,
                    createdAtEpochMs = now - 1_000L,
                ),
            )
        }

        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        createdScope = repoScope
        val repo = OriginOverrideRepository(dao = db.originOverrideDao(), scope = repoScope)
        runBlocking { assertTrue(repo.awaitInitialHydration(timeoutMs = 2_000L)) }
        val privateStore = PrivateOriginOverrideStore()

        // Distinct dark-purple AUTO preview (#3C0A50) so any stale cover flash or cache leak is unmistakable
        val purpleColor = Color.rgb(60, 10, 80)
        val purplePreview = Bitmap.createBitmap(160, 240, Bitmap.Config.ARGB_8888).apply {
            eraseColor(purpleColor)
        }
        val engine = PreviewBearingFakeEngine(
            regularLookup = repo,
            privateLookup = privateStore,
            previewBitmapProvider = { purplePreview.copy(Bitmap.Config.ARGB_8888, false) },
        )
        val syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        val vm = BrowserSessionViewModel(
            browserEngine = engine,
            database = db,
            syncManager = syncManager,
            originOverrideRepository = repo,
        )
        createdVm = vm

        try {
            val allTabs = runBlocking { db.tabMetadataDao().getAllActiveTabsOnce() }
            vm.selectTab("tab-1", allTabs, captureOutgoingPreview = false)
            vm.setOverlaySheet(ActiveOverlaySheet.None)
            vm.capturePreviewForTab("tab-1")
            assertNotNull(vm.getCachedPreviewBitmap("tab-1"))

            val adblock = NativeAdblockController(autoLoadNativeLibrary = false)
            val filterMgr = AdblockFilterListManager(
                context = appContext,
                adblockController = adblock,
                datCacheFile = File(tempFolder.root, "poison_filters_${UUID.randomUUID()}.dat"),
            )
            val summarizer = object : LocalSummarizer {
                override fun detectActiveBackend() = LocalSummarizerBackend.LOCAL_SALIENT_EXTRACTOR
                override suspend fun summarizeAndGround(
                    pageTitle: String,
                    paragraphs: List<IndexedParagraph>,
                    targetBullets: Int,
                ) = GroundedPageSummary(pageTitle, persistentListOf(), LocalSummarizerBackend.LOCAL_SALIENT_EXTRACTOR, 0L)
            }

            composeRule.setContent {
                FocalRootCoordinator(
                    activity = composeRule.activity,
                    sessionVm = vm,
                    adblockControllerProvider = { adblock },
                    adblockFilterListManagerProvider = { filterMgr },
                    databaseProvider = { db },
                    localSummarizerProvider = { summarizer },
                    cloudAiStoreProvider = { InMemoryCloudAiSettingsStore() },
                    cloudPageAssistantProvider = { CloudPageAssistant() },
                    cloudAiConnectionManagerProvider = { CloudAiConnectionManager() },
                    syncManagerProvider = { syncManager },
                    getSyncManagerIfInitialized = { null },
                    hasPersistedSyncPrefs = { false },
                    originOverrideRepositoryProvider = { repo },
                    privateOriginOverrideStoreProvider = { privateStore },
                    onStartInteractiveServicesAfterFirstFrame = {},
                    onComposeFirstFrameRendered = {},
                    skipFirstFrameDeferral = true,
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

            fun sampleDockPixel(): Int {
                composeRule.waitForIdle()
                val bounds = composeRule.onNodeWithTag("web_bottom_dock_backdrop")
                    .fetchSemanticsNode()
                    .boundsInWindow
                val decorView = composeRule.activity.window.decorView
                val bmp = Bitmap.createBitmap(
                    decorView.width.coerceAtLeast(1),
                    decorView.height.coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888,
                )
                return try {
                    val canvas = Canvas(bmp)
                    composeRule.activity.runOnUiThread { decorView.draw(canvas) }
                    val sx = (bounds.left + 8f).toInt().coerceIn(0, bmp.width - 1)
                    val sy = (bounds.bottom - 8f).toInt().coerceIn(0, bmp.height - 1)
                    bmp.getPixel(sx, sy)
                } finally {
                    bmp.recycle()
                }
            }

            fun isPurpleTint(px: Int): Boolean {
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                return r > g + 20 && b > g + 30
            }

            composeRule.waitForIdle()
            // Open PageMenu -> Site Settings -> select Light (isLoading remains false throughout!)
            vm.setOverlaySheet(ActiveOverlaySheet.PageMenu)
            composeRule.waitForIdle()
            composeRule.onAllNodesWithText("Site Settings")[0].performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("site_theme_option_light").performClick()
            composeRule.waitForIdle()
            assertEquals(SiteThemeMode.LIGHT, repo.getOverridesForOrigin("example.com")?.siteThemeMode)

            // Dismiss PageMenu via top backdrop scrim click
            composeRule.onRoot().performTouchInput {
                click(Offset(center.x, 40f))
            }
            composeRule.waitForIdle()
            assertEquals(ActiveOverlaySheet.None, vm.overlaySheet.value)

            // Must NOT show stale purple AUTO web_transition_cover at 32ms or 90ms after dismissal
            composeRule.mainClock.advanceTimeBy(32L)
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("web_transition_cover").assertDoesNotExist()
            composeRule.mainClock.advanceTimeBy(60L)
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("web_transition_cover").assertDoesNotExist()

            val dockAfterDismiss = sampleDockPixel()
            assertFalse(
                "tab-1 bottom dock must NEVER inherit stale dark-purple AUTO preview after AUTO->LIGHT dismiss (rgb=${Color.red(dockAfterDismiss)},${Color.green(dockAfterDismiss)},${Color.blue(dockAfterDismiss)})",
                isPurpleTint(dockAfterDismiss),
            )

            // Wait past settled sample delay and switch to tab-2 on same origin; domainCache must stay unpoisoned
            composeRule.mainClock.advanceTimeBy(450L)
            composeRule.waitForIdle()
            vm.selectTab("tab-2", allTabs, captureOutgoingPreview = false)
            composeRule.waitForIdle()
            composeRule.mainClock.advanceTimeBy(200L)
            val tab2DockPx = sampleDockPixel()
            assertFalse(
                "tab-2 on same origin under LIGHT must NOT inherit poisoned purple AUTO color (rgb=${Color.red(tab2DockPx)},${Color.green(tab2DockPx)},${Color.blue(tab2DockPx)})",
                isPurpleTint(tab2DockPx),
            )
        } finally {
            purplePreview.recycle()
        }
    }

    private class PreviewBearingFakeEngine(
        private val regularLookup: OriginOverrideLookup,
        private val privateLookup: OriginOverrideLookup,
        private val previewBitmapProvider: () -> Bitmap,
    ) : BrowserEngine {
        override fun warmup() = Unit
        override fun createSession(isPrivate: Boolean, spaceId: String?): EngineSession =
            PreviewBearingFakeSession(
                isPrivate = isPrivate,
                spaceId = spaceId,
                overrideLookup = if (isPrivate) privateLookup else regularLookup,
                previewBitmapProvider = previewBitmapProvider,
            )
        override fun clearEphemeralData() = Unit
        override fun shutdown() = Unit
    }

    private class PreviewBearingFakeSession(
        override val isPrivate: Boolean,
        override val spaceId: String?,
        private val overrideLookup: OriginOverrideLookup,
        private val previewBitmapProvider: () -> Bitmap,
    ) : EngineSession {
        override val sessionId: String = UUID.randomUUID().toString()
        private val _state = MutableStateFlow(
            EngineSessionState(sessionId = sessionId, isPrivate = isPrivate, spaceId = spaceId),
        )
        override val state: StateFlow<EngineSessionState> = _state.asStateFlow()
        private val _events = MutableSharedFlow<EngineSessionEvent>(extraBufferCapacity = 8)
        override val events: SharedFlow<EngineSessionEvent> = _events.asSharedFlow()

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
                isLoading = false,
                activeOverrides = resolved,
            )
        }

        override fun setSiteOverrides(overrides: OriginOverrides) {
            _state.value = _state.value.copy(activeOverrides = overrides)
        }

        fun setLoading(loading: Boolean) {
            _state.value = _state.value.copy(isLoading = loading)
        }

        override fun capturePreviewBitmap(
            maxWidthPx: Int,
            preferHardwarePixelCopy: Boolean,
            onCaptured: (Bitmap?) -> Unit,
        ) {
            onCaptured(previewBitmapProvider().copy(Bitmap.Config.ARGB_8888, false))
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
