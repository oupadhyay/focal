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
import app.focal.engine.api.BrowserEngine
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

/**
 * Process-level container initializing Focal's 120Hz runtime graph:
 * - Keeps `Application.onCreate()` ultra-lightweight so headless background wakeups (e.g.,
 *   `AutoArchiveTabsWorker` or home-screen widget broadcasts) never boot Chromium WebView,
 *   load `libfocal_adblock.so`, or open a sync WebSocket.
 * - [ensureInteractiveServicesStarted] is invoked once by `MainActivity` to kick off deferred
 *   Chromium warmup, off-main-thread Rust `.dat` deserialization, Room defaults seeding, a fast
 *   foreground 24h archive sweep, and the 12h idle-only `AutoArchiveTabsWorker` registration.
 */
class FocalApplication : Application(), Configuration.Provider {

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(Log.WARN)
            .build()

    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val interactiveServicesStarted = AtomicBoolean(false)
    private lateinit var nativeAdblockController: NativeAdblockController

    lateinit var adblockController: AdblockController
        private set

    val adblockFilterListManager: AdblockFilterListManager by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val compiledDir = File(filesDir, "adblock_compiled").apply { mkdirs() }
        AdblockFilterListManager(
            context = this,
            adblockController = nativeAdblockController,
            datCacheFile = File(compiledDir, NativeAdblockController.VERSIONED_CACHE_FILENAME),
        )
    }

    lateinit var database: FocalDatabase
        private set

    lateinit var browserEngine: BrowserEngine
        private set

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

    val syncManager: SyncRelaySessionManager by lazy(LazyThreadSafetyMode.PUBLICATION) {
        SyncRelaySessionManager(
            context = this,
            autoConnectRestoredSession = false,
        )
    }

    override fun onCreate() {
        super.onCreate()

        // Start XML loading for hot cold-start SharedPreferences immediately off the main thread
        applicationScope.launch(Dispatchers.IO) {
            runCatching { getSharedPreferences("focal_launch_keyboard", MODE_PRIVATE) }
            runCatching { getSharedPreferences("focal_browser_settings", MODE_PRIVATE) }
            runCatching { getSharedPreferences("focal_appearance_prefs", MODE_PRIVATE) }
        }

        // Zero heavy I/O, JNI, WebView startup, or socket connections on headless background wakeups
        nativeAdblockController = NativeAdblockController(autoLoadNativeLibrary = false)
        adblockController = nativeAdblockController
        database = FocalDatabase.getInstance(this)
        browserEngine = WebViewBrowserEngine(
            context = this,
            adblockController = adblockController,
        )
    }

    /**
     * Starts interactive browsing services exactly once when `MainActivity` launches into foreground.
     */
    fun ensureInteractiveServicesStarted(immediateAdblock: Boolean = false) {
        if (!interactiveServicesStarted.compareAndSet(false, true)) return

        browserEngine.warmup()
        applicationScope.launch(Dispatchers.IO) {
            launch {
                FocalDatabaseDefaults.seedIfEmpty(database)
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
            }
            launch {
                // Run a lightweight foreground 24h tidy sweep shortly after launch
                delay(4_000L)
                runCatching {
                    AutoArchiveTabsWorker.runSweepNow(database)
                }
            }
            launch {
                // Defer WorkManager DB init & 12h idle-only JobScheduler registration past cold launch
                delay(10_000L)
                runCatching {
                    AutoArchiveTabsWorker.schedulePeriodicSweep(this@FocalApplication)
                }
            }
        }
    }
}
