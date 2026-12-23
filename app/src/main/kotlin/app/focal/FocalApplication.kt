package app.focal

import android.app.Application
import android.util.Log
import androidx.work.Configuration
import app.focal.adblock.AdblockController
import app.focal.adblock.AdblockFilterListManager
import app.focal.adblock.NativeAdblockController
import app.focal.ai.LocalSummarizer
import app.focal.ai.OnDeviceSummarizer
import app.focal.ai.cloud.AndroidKeyStoreCloudAiSettingsStore
import app.focal.ai.cloud.CloudAiConnectionManager
import app.focal.ai.cloud.CloudAiSettingsStore
import app.focal.ai.cloud.CloudPageAssistant
import app.focal.database.FocalDatabase
import app.focal.database.FocalDatabaseDefaults
import app.focal.design.FocalSettingsStore
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.OriginOverrideLookup
import app.focal.engine.webview.WebViewBrowserEngine
import app.focal.feature.tabs.AutoArchiveTabsWorker
import app.focal.sync.SyncRelaySessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-level container initializing Focal's 120Hz runtime graph lazily:
 * - Keeps `Application.onCreate()` near-zero (<2ms) so neither cold launcher starts nor headless
 *   background wakeups pay for thread-pool creation, Room database builders, Chromium WebView,
 *   `libfocal_adblock.so`, AndroidKeyStore, or OkHttp sync sockets before Frame 1 draws.
 * - [ensureInteractiveServicesStarted] is invoked once by `MainActivity` (immediately for external
 *   `ACTION_VIEW` URLs, or right after Frame 1 on cold launcher starts) to kick off deferred
 *   Chromium warmup, off-main-thread Rust `.dat` deserialization, Room defaults seeding, a fast
 *   foreground 24h archive sweep, and the 12h idle-only `AutoArchiveTabsWorker` registration.
 */
class FocalApplication : Application(), Configuration.Provider {

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(Log.WARN)
            .build()

    val applicationScope: CoroutineScope by lazy(LazyThreadSafetyMode.PUBLICATION) {
        CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    private val interactiveServicesStarted = AtomicBoolean(false)
    private val hasPrivateTabsFlag = AtomicBoolean(false)
    private val foregroundCustomTabCount = AtomicInteger(0)

    /** True whenever Private Aperture is active or any private tab (including hibernated) exists. */
    val hasPrivateTabs: Boolean
        get() = hasPrivateTabsFlag.get()

    fun setHasPrivateTabs(hasPrivate: Boolean) {
        hasPrivateTabsFlag.set(hasPrivate)
    }

    /** True while at least one [FocalCustomTabActivity] instance is started in the foreground. */
    val hasForegroundCustomTab: Boolean
        get() = foregroundCustomTabCount.get() > 0

    fun onCustomTabForegroundChanged(inForeground: Boolean) {
        if (inForeground) {
            foregroundCustomTabCount.incrementAndGet()
        } else {
            foregroundCustomTabCount.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
        }
    }

    private val nativeAdblockControllerLazy = lazy(LazyThreadSafetyMode.PUBLICATION) {
        NativeAdblockController(autoLoadNativeLibrary = false)
    }
    private val nativeAdblockController: NativeAdblockController
        get() = nativeAdblockControllerLazy.value

    val adblockController: AdblockController
        get() = nativeAdblockController

    val adblockFilterListManager: AdblockFilterListManager by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val compiledDir = File(filesDir, "adblock_compiled").apply { mkdirs() }
        AdblockFilterListManager(
            context = this,
            adblockController = nativeAdblockController,
            datCacheFile = File(compiledDir, NativeAdblockController.VERSIONED_CACHE_FILENAME),
        )
    }

    val database: FocalDatabase by lazy(LazyThreadSafetyMode.PUBLICATION) {
        FocalDatabase.getInstance(this)
    }

    private val privateOriginOverrideStoreLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PrivateOriginOverrideStore()
    }
    val privateOriginOverrideStore: PrivateOriginOverrideStore
        get() = privateOriginOverrideStoreLazy.value

    private val originOverrideRepositoryLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OriginOverrideRepository(
            dao = database.originOverrideDao(),
            scope = applicationScope,
        )
    }
    val originOverrideRepository: OriginOverrideRepository
        get() = originOverrideRepositoryLazy.value

    val browserEngine: BrowserEngine by lazy(LazyThreadSafetyMode.PUBLICATION) {
        WebViewBrowserEngine(
            context = this,
            adblockController = adblockController,
            regularOriginOverrideLookup = OriginOverrideLookup { rawOrigin ->
                if (originOverrideRepositoryLazy.isInitialized()) {
                    originOverrideRepositoryLazy.value.getOverridesForOrigin(rawOrigin)
                } else {
                    null
                }
            },
            privateOriginOverrideLookup = OriginOverrideLookup { rawOrigin ->
                if (privateOriginOverrideStoreLazy.isInitialized()) {
                    privateOriginOverrideStoreLazy.value.getOverridesForOrigin(rawOrigin)
                } else {
                    null
                }
            },
            onClearEphemeralData = {
                if (privateOriginOverrideStoreLazy.isInitialized()) {
                    privateOriginOverrideStoreLazy.value.clear()
                }
            },
        )
    }

    val localSummarizer: LocalSummarizer by lazy(LazyThreadSafetyMode.PUBLICATION) {
        OnDeviceSummarizer(appContext = this)
    }

    val cloudAiStore: CloudAiSettingsStore by lazy(LazyThreadSafetyMode.PUBLICATION) {
        AndroidKeyStoreCloudAiSettingsStore(this)
    }

    val cloudPageAssistant: CloudPageAssistant by lazy(LazyThreadSafetyMode.PUBLICATION) {
        CloudPageAssistant()
    }

    val cloudAiConnectionManager: CloudAiConnectionManager by lazy(LazyThreadSafetyMode.PUBLICATION) {
        CloudAiConnectionManager()
    }

    private val syncManagerLazy = lazy(LazyThreadSafetyMode.PUBLICATION) {
        SyncRelaySessionManager(
            context = this,
            autoConnectRestoredSession = false,
        )
    }

    val syncManager: SyncRelaySessionManager
        get() = syncManagerLazy.value

    /**
     * Returns [syncManager] only if it has already been initialized so cold-launch lifecycle
     * callbacks (`onStart`/`onStop`) never force OkHttp/SharedPreferences creation on Frame 1.
     */
    fun getSyncManagerIfInitialized(): SyncRelaySessionManager? =
        if (syncManagerLazy.isInitialized()) syncManagerLazy.value else null

    /**
     * Fast file-existence check (no SharedPreferences XML parse) indicating whether the user has
     * ever saved a desktop sync pairing on this device.
     */
    fun hasPersistedSyncPrefs(): Boolean {
        val prefsDir = File(applicationInfo.dataDir, "shared_prefs")
        return File(prefsDir, "focal_sync_e2ee_secure_prefs.xml").isFile
    }

    override fun onCreate() {
        super.onCreate()
        // Zero blocking work on Application.onCreate(): calling getSharedPreferences() only kicks
        // off Android's asynchronous SharedPreferencesImpl disk-loader thread so appearance,
        // cached IME height, and browser settings XMLs are already parsed in RAM before Frame 1.
        getSharedPreferences("focal_appearance_prefs", MODE_PRIVATE)
        getSharedPreferences("focal_launch_keyboard", MODE_PRIVATE)
        getSharedPreferences("focal_browser_settings", MODE_PRIVATE)
    }

    /**
     * Starts interactive browsing services exactly once when `BrowserActivity` launches into foreground.
     */
    fun ensureInteractiveServicesStarted(immediateAdblock: Boolean = false) {
        if (!interactiveServicesStarted.compareAndSet(false, true)) return

        browserEngine.warmup()
        originOverrideRepository.startHydration()
        app.focal.design.FaviconCache.onDiskIconWritten = { host ->
            FocalWidgets.requestPinnedSitesRefreshIfHostPinned(this, host)
        }
        applicationScope.launch(Dispatchers.IO) {
            launch {
                if (!immediateAdblock) {
                    delay(250L)
                }
                FocalDatabaseDefaults.seedIfEmpty(database)
                FocalWidgets.requestPinnedSitesRefresh(this@FocalApplication)
            }
            launch {
                // Keep Frame 1 + FocusEvent + Gboard reveal 100% uncontested on low-core devices,
                // unless launching directly into an external URL where adblock + cookie-banner blocking
                // should activate immediately before subresources load.
                if (!immediateAdblock) {
                    delay(450L)
                }
                runCatching { File(cacheDir, "focal_adblock_engine.dat").delete() }
                runCatching { File(cacheDir, "focal_adblock_engine_v2.dat").delete() }
                runCatching { File(cacheDir, NativeAdblockController.VERSIONED_CACHE_FILENAME).delete() }
                val compiledDir = File(filesDir, "adblock_compiled").apply { mkdirs() }
                nativeAdblockController.initializeOrLoadCache(
                    File(compiledDir, NativeAdblockController.VERSIONED_CACHE_FILENAME),
                )
                runCatching { adblockFilterListManager.recompileCachedListsIfEngineOutdated() }
            }
            launch {
                // Run a lightweight foreground 24h tidy sweep shortly after launch
                delay(4_000L)
                runCatching {
                    AutoArchiveTabsWorker.runSweepNow(database)
                }
            }
            launch {
                // Defer WorkManager DB init & periodic JobScheduler registrations past cold launch
                delay(10_000L)
                runCatching {
                    AutoArchiveTabsWorker.schedulePeriodicSweep(this@FocalApplication)
                }
                runCatching {
                    val autoUpdateFilters = FocalSettingsStore(this@FocalApplication)
                        .read()
                        .autoUpdateFilterListsEnabled
                    AdblockFilterListUpdateWorker.syncSchedule(this@FocalApplication, autoUpdateFilters)
                    if (autoUpdateFilters) {
                        adblockFilterListManager.ensureLoaded()
                        if (AdblockFilterListUpdateWorker.needsFirstDownload(adblockFilterListManager.state.value)) {
                            AdblockFilterListUpdateWorker.scheduleFirstDownload(this@FocalApplication)
                        }
                    }
                }
            }
        }
    }
}
