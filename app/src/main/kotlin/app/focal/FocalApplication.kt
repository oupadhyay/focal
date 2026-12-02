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

    lateinit var adblockFilterListManager: AdblockFilterListManager
        private set

    lateinit var database: FocalDatabase
        private set

    lateinit var browserEngine: BrowserEngine
        private set

    lateinit var localSummarizer: LocalSummarizer
        private set

    lateinit var cloudAiStore: CloudAiSettingsStore
        private set

    lateinit var cloudPageAssistant: CloudPageAssistant
        private set

    lateinit var cloudAiConnectionManager: CloudAiConnectionManager
        private set

    lateinit var syncManager: SyncRelaySessionManager
        private set

    override fun onCreate() {
        super.onCreate()

        // Zero heavy I/O, JNI, WebView startup, or socket connections on headless background wakeups
        nativeAdblockController = NativeAdblockController(autoLoadNativeLibrary = false)
        adblockController = nativeAdblockController
        adblockFilterListManager = AdblockFilterListManager(
            context = this,
            adblockController = nativeAdblockController,
        )
        database = FocalDatabase.getInstance(this)
        browserEngine = WebViewBrowserEngine(
            context = this,
            adblockController = adblockController,
        )
        localSummarizer = OnDeviceSummarizer(appContext = this)
        cloudAiStore = AndroidKeyStoreCloudAiSettingsStore(this)
        cloudPageAssistant = CloudPageAssistant()
        cloudAiConnectionManager = CloudAiConnectionManager()
        syncManager = SyncRelaySessionManager(
            context = this,
            autoConnectRestoredSession = false,
        )
    }

    /**
     * Starts interactive browsing services exactly once when `MainActivity` launches into foreground.
     */
    fun ensureInteractiveServicesStarted() {
        if (!interactiveServicesStarted.compareAndSet(false, true)) return

        browserEngine.warmup()
        applicationScope.launch(Dispatchers.IO) {
            launch {
                FocalDatabaseDefaults.seedIfEmpty(database)
            }
            launch {
                // Keep Frame 1 + FocusEvent + Gboard reveal 100% uncontested on low-core devices
                delay(450L)
                runCatching { File(cacheDir, "focal_adblock_engine.dat").delete() }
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
