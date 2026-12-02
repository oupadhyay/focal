package app.focal.engine.webview

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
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
import java.util.ArrayDeque
import java.util.concurrent.Executor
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
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val warmupExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            runnable.run()
        }, "focal-webview-warmup").apply { isDaemon = true }
    }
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
    private val poolGeneration = AtomicInteger(0)
    private val scheduledGeneration = AtomicInteger(-1)
    private val providerWarmupScheduled = AtomicBoolean(false)
    private val providerWarmed = AtomicBoolean(false)
    private val shutDown = AtomicBoolean(false)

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
            try {
                val config = WebViewStartUpConfig.Builder(warmupExecutor)
                    .setShouldRunUiThreadStartUpTasks(false)
                    .build()
                WebViewCompat.startUpWebView(config) {
                    // Background Chromium package & native binary warmup finished with zero UI-thread stall.
                    if (onWarmupComplete != null && !shutDown.get()) {
                        mainHandler.post {
                            if (!shutDown.get()) onWarmupComplete()
                        }
                    }
                }
            } catch (_: Throwable) {
                // Headless JVM / older WebView APKs fall back cleanly to on-demand WebView creation
                if (onWarmupComplete != null && !shutDown.get()) {
                    mainHandler.post {
                        if (!shutDown.get()) onWarmupComplete()
                    }
                }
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
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROFILE_URL_PREFETCH)) return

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
     * already been initialized by a live tab (subsequent inflations take `< 15ms`).
     */
    fun scheduleIdleWarmup(delayMs: Long = REPLENISH_WARMUP_DELAY_MS) {
        if (shutDown.get()) return
        val expectedGen = poolGeneration.get()
        while (true) {
            val currentScheduled = scheduledGeneration.get()
            if (currentScheduled == expectedGen) return
            if (scheduledGeneration.compareAndSet(currentScheduled, expectedGen)) break
        }

        mainHandler.postDelayed({
            if (shutDown.get() || poolGeneration.get() != expectedGen || pool.size >= targetPoolSize) {
                scheduledGeneration.compareAndSet(expectedGen, -1)
                return@postDelayed
            }
            enqueueIdleInflateOnMain(expectedGen)
        }, delayMs.coerceAtLeast(0L))
    }

    private fun enqueueIdleInflateOnMain(expectedGen: Int) {
        mainHandler.post {
            if (shutDown.get() || poolGeneration.get() != expectedGen || pool.size >= targetPoolSize) {
                scheduledGeneration.compareAndSet(expectedGen, -1)
                return@post
            }
            Looper.myQueue().addIdleHandler {
                scheduledGeneration.compareAndSet(expectedGen, -1)
                if (!shutDown.get() && poolGeneration.get() == expectedGen && pool.size < targetPoolSize) {
                    var standby: WebView? = null
                    try {
                        WebViewCompat.getCurrentWebViewPackage(appContext)
                        standby = createConfiguredWebView(
                            wrapper = MutableContextWrapper(appContext),
                            isPrivate = false,
                        )
                        // Re-check generation after inflation so an in-flight prewarm from an older
                        // generation (e.g., concurrent trimPool() or shutdown()) is destroyed instead
                        // of inserted into the pool.
                        if (shutDown.get() || poolGeneration.get() != expectedGen || pool.size >= targetPoolSize) {
                            runCatching { standby.destroy() }
                        } else {
                            // Keep idle standby WebView paused until handed to a live tab
                            runCatching { standby.onPause() }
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
        val unwrappedHost = (hostContext as? MutableContextWrapper)?.baseContext ?: hostContext
        val warm = pool.pollFirst()
        if (warm != null) {
            (warm.context as? MutableContextWrapper)?.let { wrapper ->
                if (wrapper !== unwrappedHost) {
                    wrapper.baseContext = unwrappedHost
                }
            }
            runCatching { warm.onResume() }
            scheduleIdleWarmup(delayMs = REPLENISH_WARMUP_DELAY_MS)
            return warm
        }
        providerWarmed.set(true)
        val fresh = createConfiguredWebView(
            wrapper = MutableContextWrapper(unwrappedHost),
            isPrivate = false,
        )
        scheduleIdleWarmup(delayMs = REPLENISH_WARMUP_DELAY_MS)
        return fresh
    }

    /**
     * Creates an unpooled [WebView] strictly for Private Aperture `◎` (`"focal_ephemeral"`),
     * ensuring private profile assignment happens before any navigation or shared state.
     */
    fun createIsolatedWebView(hostContext: Context): WebView {
        val unwrappedHost = (hostContext as? MutableContextWrapper)?.baseContext ?: hostContext
        providerWarmed.set(true)
        return createConfiguredWebView(
            wrapper = MutableContextWrapper(unwrappedHost),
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
                if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
                    runCatching { WebSettingsCompat.setSafeBrowsingEnabled(this, false) }
                }

                // Instant back/forward restoration via Chromium BFCache (disabled for Private Aperture
                // so private pages are never retained in BFCache memory across navigations).
                if (WebViewFeature.isFeatureSupported(WebViewFeature.BACK_FORWARD_CACHE)) {
                    runCatching { WebSettingsCompat.setBackForwardCacheEnabled(this, !isPrivate) }
                }

                // Chromium Speculative Loading (prerender hints) — disabled for Private Aperture so
                // speculative prefetch/prerender never leaks or retains private browsing state.
                if (WebViewFeature.isFeatureSupported(WebViewFeature.SPECULATIVE_LOADING)) {
                    runCatching {
                        WebSettingsCompat.setSpeculativeLoadingStatus(
                            this,
                            if (isPrivate) {
                                WebSettingsCompat.SPECULATIVE_LOADING_DISABLED
                            } else {
                                WebSettingsCompat.SPECULATIVE_LOADING_PRERENDER_ENABLED
                            },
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
            warmupExecutor.shutdownNow()
            mainHandler.post {
                while (pool.isNotEmpty()) {
                    runCatching { pool.pollFirst()?.destroy() }
                }
            }
        }
    }

    companion object {
        private const val PROVIDER_WARMUP_DELAY_MS = 750L
        private const val REPLENISH_WARMUP_DELAY_MS = 400L
    }
}
