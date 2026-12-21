package app.focal.engine.webview

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.OutcomeReceiverCompat
import androidx.webkit.PrefetchException
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewStartUpConfig
import app.focal.engine.api.SiteThemeMode
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Off-screen System `WebView` Zygote pre-warmer (`size = 1`).
 *
 * Defers warmup past initial window focus and SearchSheet/IME reveal, runs heavy Chromium provider
 * startup off the main thread via [WebViewCompat.startUpWebView], and then inflates a pooled
 * [WebView] on a subsequent main-looper idle slot so cold launch never stalls `FocusEvent` while
 * tab creation acquires an already-warm `WebView` via [MutableContextWrapper] in `< 2ms`.
 */
class WarmWebViewPool(
    context: Context,
    private val targetPoolSize: Int = 1,
    private val activeSessionCountProvider: () -> Int = { 0 },
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var warmupExecutor: ExecutorService? = null
    private val prefetchCallbackExecutor = Executor { command -> command.run() }

    @androidx.annotation.OptIn(Profile.ExperimentalUrlPrefetch::class)
    private val noopPrefetchReceiver: OutcomeReceiverCompat<Void?, PrefetchException> by lazy(
        LazyThreadSafetyMode.NONE,
    ) {
        object : OutcomeReceiverCompat<Void?, PrefetchException> {
            override fun onResult(result: Void?) = Unit
            override fun onError(error: PrefetchException) = Unit
        }
    }

    private val pool = ArrayDeque<WebView>(targetPoolSize)
    private val supportedFeatureCache = ConcurrentHashMap<String, Boolean>()
    private val poolGeneration = AtomicInteger(0)
    private val scheduledGeneration = AtomicInteger(-1)
    private val providerWarmupScheduled = AtomicBoolean(false)
    private val providerWarmed = AtomicBoolean(false)
    private val chromiumInitialized = AtomicBoolean(false)
    private val shutDown = AtomicBoolean(false)

    private fun shouldReplenish(): Boolean =
        !shutDown.get() && activeSessionCountProvider() < MAX_ACTIVE_SESSIONS_FOR_STANDBY

    internal fun isFeatureSupportedCached(feature: String): Boolean {
        supportedFeatureCache[feature]?.let { return it }
        val supported = runCatching { WebViewFeature.isFeatureSupported(feature) }.getOrDefault(false)
        if (chromiumInitialized.get()) {
            supportedFeatureCache[feature] = supported
        }
        return supported
    }

    /**
     * Cold-launch provider warmup: loads Chromium's WebView APK & native binaries strictly on a
     * low-priority background daemon thread (`setShouldRunUiThreadStartUpTasks(false)`) after a
     * short delay past Frame 1, keeping 0ms of synchronous Chromium initialization or CPU contention
     * off the main thread during initial `FocusEvent` and `SearchSheet` / IME launch.
     */
    @androidx.annotation.OptIn(WebViewCompat.ExperimentalAsyncStartUp::class)
    fun scheduleBackgroundProviderWarmup(onWarmupComplete: (() -> Unit)? = null) {
        if (shutDown.get() || providerWarmed.get()) return
        if (!providerWarmupScheduled.compareAndSet(false, true)) return

        mainHandler.postDelayed({
            if (shutDown.get() || !providerWarmed.compareAndSet(false, true)) return@postDelayed
            val executor = Executors.newSingleThreadExecutor { runnable ->
                Thread({
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                    runnable.run()
                }, "focal-webview-warmup").apply { isDaemon = true }
            }
            warmupExecutor = executor

            val finishWarmup = { startupSucceeded: Boolean ->
                if (startupSucceeded) {
                    chromiumInitialized.set(true)
                }
                runCatching { executor.shutdown() }
                if (warmupExecutor === executor) {
                    warmupExecutor = null
                }
                if (!shutDown.get()) {
                    if (shouldReplenish()) {
                        scheduleIdleWarmup(delayMs = INITIAL_WARMUP_DELAY_MS)
                    }
                    if (onWarmupComplete != null) {
                        mainHandler.post {
                            if (!shutDown.get()) onWarmupComplete()
                        }
                    }
                }
            }

            try {
                val config = WebViewStartUpConfig.Builder(executor)
                    .setShouldRunUiThreadStartUpTasks(false)
                    .build()
                WebViewCompat.startUpWebView(config) {
                    // Background Chromium package & native binary warmup finished with zero UI-thread stall.
                    finishWarmup(true)
                }
            } catch (_: Throwable) {
                // Headless JVM / older WebView APKs fall back cleanly to on-demand WebView creation
                finishWarmup(false)
            }
        }, PROVIDER_WARMUP_DELAY_MS)
    }

    /**
     * Speculatively prefetches an `https://` [url] into Chromium's default profile when supported.
     * Always dispatched on the main thread and safely wrapped so older WebViews or headless tests
     * remain no-ops.
     */
    @SuppressLint("RequiresFeature")
    @androidx.annotation.OptIn(Profile.ExperimentalUrlPrefetch::class)
    fun prefetchUrl(url: String) {
        if (shutDown.get()) return
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return
        if (!isFeatureSupportedCached(WebViewFeature.PROFILE_URL_PREFETCH)) return

        val task = Runnable {
            if (shutDown.get()) return@Runnable
            runCatching {
                val store = ProfileStore.getInstance()
                val profile = store.getProfile(Profile.DEFAULT_PROFILE_NAME)
                    ?: store.getOrCreateProfile(Profile.DEFAULT_PROFILE_NAME)
                profile.prefetchUrlAsync(
                    trimmed,
                    null,
                    prefetchCallbackExecutor,
                    noopPrefetchReceiver,
                )
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run()
        } else {
            mainHandler.post(task)
        }
    }

    /**
     * Replenishes the standby `WebView` pool on an idle main-looper slot once Chromium has
     * already been initialized (subsequent inflations take `< 15ms`), while skipping standby
     * creation once two or more live sessions already exist.
     */
    fun scheduleIdleWarmup(delayMs: Long = REPLENISH_WARMUP_DELAY_MS) {
        if (!shouldReplenish()) return
        val expectedGen = poolGeneration.get()
        while (true) {
            val currentScheduled = scheduledGeneration.get()
            if (currentScheduled == expectedGen) return
            if (scheduledGeneration.compareAndSet(currentScheduled, expectedGen)) break
        }

        mainHandler.postDelayed({
            if (!shouldReplenish() || poolGeneration.get() != expectedGen || pool.size >= targetPoolSize) {
                scheduledGeneration.compareAndSet(expectedGen, -1)
                return@postDelayed
            }
            enqueueIdleInflateOnMain(expectedGen)
        }, delayMs.coerceAtLeast(0L))
    }

    private fun enqueueIdleInflateOnMain(expectedGen: Int) {
        mainHandler.post {
            if (!shouldReplenish() || poolGeneration.get() != expectedGen || pool.size >= targetPoolSize) {
                scheduledGeneration.compareAndSet(expectedGen, -1)
                return@post
            }
            Looper.myQueue().addIdleHandler {
                scheduledGeneration.compareAndSet(expectedGen, -1)
                if (shouldReplenish() && poolGeneration.get() == expectedGen && pool.size < targetPoolSize) {
                    var standby: WebView? = null
                    try {
                        WebViewCompat.getCurrentWebViewPackage(appContext)
                        val themedBase = WebViewSiteThemeContext.wrap(
                            baseHost = appContext,
                            siteThemeMode = SiteThemeMode.AUTO,
                            systemUiMode = appContext.resources.configuration.uiMode,
                        )
                        standby = createConfiguredWebView(
                            wrapper = MutableContextWrapper(themedBase),
                            isPrivate = false,
                        )
                        // Re-check generation and replenish eligibility after inflation so an in-flight
                        // prewarm from an older generation (e.g., concurrent trimPool() or shutdown())
                        // is destroyed instead of inserted into the pool.
                        if (!shouldReplenish() || poolGeneration.get() != expectedGen || pool.size >= targetPoolSize) {
                            runCatching { standby.destroy() }
                        } else {
                            // Keep idle standby WebView paused and renderer-waived until handed to a live tab
                            runCatching { standby.onPause() }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                runCatching {
                                    standby.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
                                }
                            }
                            pool.addLast(standby)
                        }
                    } catch (_: Throwable) {
                        // Headless JVM test environments may not provide a system WebView APK
                        runCatching { standby?.destroy() }
                    }
                }
                false
            }
        }
    }

    /**
     * Returns a standby pooled [WebView] without removing it from the pool.
     * Must be invoked on the main thread.
     */
    internal fun peekStandbyWebView(): WebView? {
        if (shutDown.get() || Looper.myLooper() != Looper.getMainLooper()) return null
        return pool.peekFirst()
    }

    /**
     * Releases any idle standby WebViews from the pool under memory pressure or backgrounding.
     */
    fun trimPool() {
        if (shutDown.get()) return
        val invalidatedGen = poolGeneration.incrementAndGet()
        val task = Runnable {
            if (poolGeneration.get() == invalidatedGen) {
                scheduledGeneration.compareAndSet(invalidatedGen - 1, -1)
            }
            while (pool.isNotEmpty()) {
                runCatching { pool.pollFirst()?.destroy() }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run()
        } else {
            mainHandler.post(task)
        }
    }

    /**
     * Acquires a pre-warmed [WebView] bound to [hostContext] on the main thread,
     * and queues an asynchronous idle replenishment for the next tab.
     */
    fun acquire(hostContext: Context): WebView {
        val unwrappedHost = WebViewSiteThemeContext.unwrapHostContext(hostContext)
        val themedBase = WebViewSiteThemeContext.wrap(
            baseHost = unwrappedHost,
            siteThemeMode = SiteThemeMode.AUTO,
            systemUiMode = appContext.resources.configuration.uiMode,
        )
        val warm = pool.pollFirst()
        if (warm != null) {
            (warm.context as? MutableContextWrapper)?.let { wrapper ->
                if (wrapper !== unwrappedHost) {
                    wrapper.baseContext = themedBase
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    warm.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                }
            }
            runCatching { warm.onResume() }
            if (shouldReplenish()) {
                scheduleIdleWarmup(delayMs = REPLENISH_WARMUP_DELAY_MS)
            }
            return warm
        }
        providerWarmed.set(true)
        val fresh = createConfiguredWebView(
            wrapper = MutableContextWrapper(themedBase),
            isPrivate = false,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                fresh.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
        }
        if (shouldReplenish()) {
            scheduleIdleWarmup(delayMs = REPLENISH_WARMUP_DELAY_MS)
        }
        return fresh
    }

    /**
     * Creates an unpooled [WebView] strictly for Private Aperture `◎` (`"focal_ephemeral"`),
     * ensuring private profile assignment happens before any navigation or shared state.
     */
    fun createIsolatedWebView(hostContext: Context): WebView {
        val unwrappedHost = WebViewSiteThemeContext.unwrapHostContext(hostContext)
        val themedBase = WebViewSiteThemeContext.wrap(
            baseHost = unwrappedHost,
            siteThemeMode = SiteThemeMode.AUTO,
            systemUiMode = appContext.resources.configuration.uiMode,
        )
        providerWarmed.set(true)
        return createConfiguredWebView(
            wrapper = MutableContextWrapper(themedBase),
            isPrivate = true,
        )
    }

    @SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
    @androidx.annotation.OptIn(
        WebSettingsCompat.ExperimentalBackForwardCache::class,
        WebSettingsCompat.ExperimentalSpeculativeLoading::class,
    )
    private fun createConfiguredWebView(
        wrapper: MutableContextWrapper,
        isPrivate: Boolean = false,
    ): WebView {
        return FocalWebView(wrapper).apply {
            chromiumInitialized.set(true)
            // Programmatic WebViews lack XML resource IDs, which causes Android's default AUTO
            // heuristic to skip OS Autofill unless explicitly marked IMPORTANT_FOR_AUTOFILL_YES.
            importantForAutofill = if (isPrivate) {
                android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            } else {
                android.view.View.IMPORTANT_FOR_AUTOFILL_YES
            }
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = WebView.OVER_SCROLL_NEVER

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                mediaPlaybackRequiresUserGesture = true
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
                setSupportZoom(true)
                mixedContentMode = if (isPrivate) {
                    WebSettings.MIXED_CONTENT_NEVER_ALLOW
                } else {
                    WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                }

                // Privacy hardening: disable Google SafeBrowsing telemetry (replaced by local adblock-rust)
                if (isFeatureSupportedCached(WebViewFeature.SAFE_BROWSING_ENABLE)) {
                    runCatching { WebSettingsCompat.setSafeBrowsingEnabled(this, false) }
                }

                // Disable Chromium BFCache so navigated-away documents do not pin frozen
                // renderer heaps in memory across mobile sessions.
                if (isFeatureSupportedCached(WebViewFeature.BACK_FORWARD_CACHE)) {
                    runCatching { WebSettingsCompat.setBackForwardCacheEnabled(this, false) }
                }

                // Disable Chromium Speculative Loading (prerender) so hidden renderer pages are
                // never pre-allocated in the background.
                if (isFeatureSupportedCached(WebViewFeature.SPECULATIVE_LOADING)) {
                    runCatching {
                        WebSettingsCompat.setSpeculativeLoadingStatus(
                            this,
                            WebSettingsCompat.SPECULATIVE_LOADING_DISABLED,
                        )
                    }
                }

                // Android 14+ Credential Manager WebAuthn passkeys (strictly disabled in Private Aperture)
                PasskeySupportHelper.applyWebAuthnSupport(
                    settings = this,
                    isPrivate = isPrivate,
                    passkeysEnabled = !isPrivate,
                )
            }
        }
    }

    fun shutdown() {
        if (shutDown.compareAndSet(false, true)) {
            poolGeneration.incrementAndGet()
            scheduledGeneration.set(-1)
            mainHandler.removeCallbacksAndMessages(null)
            runCatching { warmupExecutor?.shutdownNow() }
            warmupExecutor = null
            mainHandler.post {
                while (pool.isNotEmpty()) {
                    runCatching { pool.pollFirst()?.destroy() }
                }
            }
        }
    }

    companion object {
        private const val PROVIDER_WARMUP_DELAY_MS = 750L
        private const val INITIAL_WARMUP_DELAY_MS = 250L
        private const val REPLENISH_WARMUP_DELAY_MS = 400L
        private const val MAX_ACTIVE_SESSIONS_FOR_STANDBY = 2
    }
}
