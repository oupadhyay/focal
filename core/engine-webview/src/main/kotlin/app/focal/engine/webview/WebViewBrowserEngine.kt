package app.focal.engine.webview

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import app.focal.adblock.AdblockController
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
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
) : BrowserEngine {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val warmPool = WarmWebViewPool(appContext, targetPoolSize = 1)
    private val activeSessions = ConcurrentHashMap<String, WebViewSession>()
    private val activePrivateSessionIds = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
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
        if (isPrivate && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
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
        runOnMainSyncOrPost {
            wipeEphemeralProfilesOnMain()
        }
    }

    @SuppressLint("RequiresFeature")
    private fun wipeEphemeralProfilesOnMain() {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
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
        private val EPHEMERAL_PROFILE_NAMES = arrayOf(
            WebViewSession.EPHEMERAL_PROFILE_NAME,
            WebViewSession.LINK_PEEK_PROFILE_NAME,
        )
    }
}
