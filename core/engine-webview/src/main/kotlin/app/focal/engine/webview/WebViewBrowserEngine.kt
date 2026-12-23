package app.focal.engine.webview

import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.webkit.ProfileStore
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewFeature
import app.focal.adblock.AdblockController
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.OriginKeyNormalizer
import app.focal.engine.api.OriginOverrideLookup
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Production System `WebView` [BrowserEngine] implementation.
 *
 * Coordinates:
 * - [WarmWebViewPool] Zygote idle pre-warming (`< 220ms` cold launch).
 * - [AdblockController] native Rust filter matching across all sessions.
 * - Ephemeral Private Aperture (`◎`) `ProfileStore` (`"focal_ephemeral"` & `"focal_link_peek"`)
 *   lifecycle: wipes leftover disk-backed profiles on cold start after any prior crash/OOM and
 *   on explicit [clearEphemeralData] / [shutdown], while preserving open hibernated Private tabs.
 */
class WebViewBrowserEngine(
    context: Context,
    private val adblockController: AdblockController,
    private val regularOriginOverrideLookup: OriginOverrideLookup = OriginOverrideLookup { null },
    private val privateOriginOverrideLookup: OriginOverrideLookup = OriginOverrideLookup { null },
    private val onClearEphemeralData: () -> Unit = {},
) : BrowserEngine {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeSessions = ConcurrentHashMap<String, WebViewSession>()
    private val activePrivateSessionIds = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val warmPool = WarmWebViewPool(
        context = appContext,
        targetPoolSize = 1,
        activeSessionCountProvider = { activeSessions.size },
    )
    private val sharedAssetLoader: WebViewAssetLoader =
        WebViewSession.createRestrictedFontAssetLoader(appContext)
    private val sharedCosmeticCssCache =
        LruCache<String, String>(SHARED_COSMETIC_CSS_CACHE_MAX_ENTRIES)
    private val regularHttpOnlyHostCache = HttpOnlyHostCache()
    private val privateHttpOnlyHostCache = HttpOnlyHostCache()
    private val coldStartEphemeralSweepDone = AtomicBoolean(false)

    @Volatile
    private var globalTimersPaused: Boolean = false

    @Volatile
    private var nativeTimersActuallyPaused: Boolean = false

    override fun warmup() {
        warmPool.scheduleBackgroundProviderWarmup {
            sweepStaleEphemeralProfilesOnColdStart()
        }
    }

    @SuppressLint("RequiresFeature")
    override fun createSession(isPrivate: Boolean, spaceId: String?): EngineSession {
        if (isPrivate && warmPool.isFeatureSupportedCached(WebViewFeature.MULTI_PROFILE)) {
            runOnMainSyncOrPost {
                // If a private tab is opened before background warmup finishes its cold-start
                // sweep, wipe any leftover profiles from a prior crash/OOM before binding.
                if (activePrivateSessionIds.isEmpty() && coldStartEphemeralSweepDone.compareAndSet(false, true)) {
                    wipeEphemeralProfilesOnMain()
                }
                runCatching {
                    ProfileStore.getInstance().getOrCreateProfile(WebViewSession.EPHEMERAL_PROFILE_NAME)
                }
            }
        }

        val session = WebViewSession(
            appContext = appContext,
            pool = warmPool,
            adblockController = adblockController,
            isPrivate = isPrivate,
            spaceId = spaceId,
            onSessionDisposed = ::handleSessionDisposed,
            assetLoader = sharedAssetLoader,
            cosmeticCssCache = sharedCosmeticCssCache,
            httpOnlyHostCache = if (isPrivate) privateHttpOnlyHostCache else regularHttpOnlyHostCache,
            originOverrideLookup = if (isPrivate) privateOriginOverrideLookup else regularOriginOverrideLookup,
            popupSessionFactory = { createSession(isPrivate, spaceId) as WebViewSession },
        )

        activeSessions[session.sessionId] = session
        if (isPrivate) {
            activePrivateSessionIds.add(session.sessionId)
        }
        if (globalTimersPaused || nativeTimersActuallyPaused) {
            globalTimersPaused = false
            runOnMainSyncOrPost {
                if (!globalTimersPaused && !session.isDisposed) {
                    if (runCatching { session.webView.resumeTimers() }.isSuccess) {
                        nativeTimersActuallyPaused = false
                    }
                }
            }
        }
        return session
    }

    override fun prefetchUrl(url: String) {
        if (activePrivateSessionIds.isNotEmpty() || globalTimersPaused) return
        warmPool.prefetchUrl(url)
    }

    override fun setGlobalTimersPaused(paused: Boolean) {
        globalTimersPaused = paused
        runOnMainSyncOrPost {
            val desiredPaused = globalTimersPaused
            if (desiredPaused) {
                if (nativeTimersActuallyPaused) return@runOnMainSyncOrPost
                val liveWebView = findLiveWebViewForTimers() ?: return@runOnMainSyncOrPost
                if (runCatching { liveWebView.pauseTimers() }.isSuccess) {
                    nativeTimersActuallyPaused = true
                }
            } else {
                if (!nativeTimersActuallyPaused) return@runOnMainSyncOrPost
                val liveWebView = findLiveWebViewForTimers() ?: return@runOnMainSyncOrPost
                if (runCatching { liveWebView.resumeTimers() }.isSuccess) {
                    nativeTimersActuallyPaused = false
                }
            }
        }
    }

    private fun findLiveWebViewForTimers(): android.webkit.WebView? {
        val activeView = activeSessions.values
            .firstOrNull { !it.isDisposed }
            ?.webView
        return activeView ?: warmPool.peekStandbyWebView()
    }

    override fun trimMemory() {
        warmPool.trimPool()
    }

    @Suppress("DEPRECATION")
    override fun trimMemory(level: Int) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            if (activeSessions.isEmpty()) {
                // Keep the paused, renderer-waived standby WebView warm so warm ACTION_VIEW
                // tab launches hit the pool in < 150ms.
                return
            }
            warmPool.trimPool()
            return
        }
        val evictCosmeticCache = shouldEvictCosmeticCssCache(level)
        if (evictCosmeticCache || activeSessions.size >= 2) {
            warmPool.trimPool()
        }
        if (evictCosmeticCache) {
            sharedCosmeticCssCache.evictAll()
        }
    }

    private fun handleSessionDisposed(session: WebViewSession) {
        // Synchronously remove disposed session so setGlobalTimersPaused never picks a destroyed WebView.
        activeSessions.remove(session.sessionId)
        if (session.isPrivate) {
            activePrivateSessionIds.remove(session.sessionId)
            // Intentionally do NOT call clearEphemeralData() here: hibernating a background Private
            // tab disposes its WebView while other or hibernated Private tabs remain open.
            // BrowserSessionViewModel owns calling clearEphemeralData() when all private tabs close.
        }
    }

    private fun sweepStaleEphemeralProfilesOnColdStart() {
        if (activePrivateSessionIds.isNotEmpty()) return
        if (!coldStartEphemeralSweepDone.compareAndSet(false, true)) return
        runOnMainSyncOrPost {
            if (activePrivateSessionIds.isEmpty()) {
                wipeEphemeralProfilesOnMain()
            }
        }
    }

    @SuppressLint("RequiresFeature")
    override fun clearEphemeralData() {
        privateHttpOnlyHostCache.clear()
        onClearEphemeralData()
        runOnMainSyncOrPost {
            wipeEphemeralProfilesOnMain()
        }
    }

    @SuppressLint("RequiresFeature")
    override fun clearSiteData(domain: String, isPrivate: Boolean, onDone: () -> Unit) {
        val host = OriginKeyNormalizer.normalize(domain)
        if (host.isEmpty()) {
            onDone()
            return
        }
        runOnMainSyncOrPost {
            val privateProfile = if (isPrivate && warmPool.isFeatureSupportedCached(WebViewFeature.MULTI_PROFILE)) {
                runCatching { ProfileStore.getInstance().getProfile(WebViewSession.EPHEMERAL_PROFILE_NAME) }.getOrNull()
            } else {
                null
            }
            if (isPrivate && privateProfile == null) {
                // Without profile support private tabs store nothing, and the global storage
                // belongs to regular tabs.
                onDone()
                return@runOnMainSyncOrPost
            }
            val storage = privateProfile?.webStorage ?: WebStorage.getInstance()
            val cookies = privateProfile?.cookieManager ?: CookieManager.getInstance()
            val deletedBySite = warmPool.isFeatureSupportedCached(WebViewFeature.DELETE_BROWSING_DATA) &&
                runCatching { WebStorageCompat.deleteBrowsingDataForSite(storage, host, onDone) }.isSuccess
            if (!deletedBySite) {
                SiteDataCleaner.clearWithLegacyApis(host = host, storage = storage, cookies = cookies)
                onDone()
            }
        }
    }

    override fun clearHttpsFirstExceptions() {
        regularHttpOnlyHostCache.clear()
        privateHttpOnlyHostCache.clear()
    }

    @SuppressLint("RequiresFeature")
    private fun wipeEphemeralProfilesOnMain() {
        if (warmPool.isFeatureSupportedCached(WebViewFeature.MULTI_PROFILE)) {
            val store = runCatching { ProfileStore.getInstance() }.getOrNull() ?: return
            for (profileName in EPHEMERAL_PROFILE_NAMES) {
                try {
                    val profile = store.getProfile(profileName)
                    if (profile != null) {
                        profile.cookieManager.removeAllCookies(null)
                        profile.webStorage.deleteAllData()
                        store.deleteProfile(profileName)
                    }
                } catch (_: RuntimeException) {
                    // Profile may still have a tearing-down WebView; cookies/storage already cleared above.
                }
            }
        }
        // Pre-MULTI_PROFILE fallback WebViews disable domStorageEnabled, databaseEnabled,
        // cache, and document.cookie per-instance in WebViewSession, so we NEVER touch global
        // WebStorage.getInstance() or CookieManager.getInstance() here (preserving regular tabs).
    }

    override fun shutdown() {
        setGlobalTimersPaused(false)
        activeSessions.clear()
        sharedCosmeticCssCache.evictAll()
        regularHttpOnlyHostCache.clear()
        privateHttpOnlyHostCache.clear()
        warmPool.shutdown()
        activePrivateSessionIds.clear()
        clearEphemeralData()
    }

    private fun runOnMainSyncOrPost(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val SHARED_COSMETIC_CSS_CACHE_MAX_ENTRIES = 128
        private val EPHEMERAL_PROFILE_NAMES = arrayOf(
            WebViewSession.EPHEMERAL_PROFILE_NAME,
            WebViewSession.LINK_PEEK_PROFILE_NAME,
        )

        @Suppress("DEPRECATION")
        internal fun shouldEvictCosmeticCssCache(level: Int): Boolean =
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
    }
}
