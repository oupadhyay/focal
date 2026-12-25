package app.focal.engine.webview

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ProfileStore
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.focal.adblock.AdblockController
import app.focal.adblock.AdblockWebResponses
import app.focal.adblock.NativeAdblockController
import app.focal.design.FaviconCache
import app.focal.engine.api.ActiveMediaSessionInfo
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.EngineSessionUiHost
import app.focal.engine.api.EngineTelemetryState
import app.focal.engine.api.ExternalAppNavigationRequest
import app.focal.engine.api.FindInPageState
import app.focal.engine.api.IndexedDomParagraph
import app.focal.engine.api.NavigationHistoryItem
import app.focal.engine.api.OriginKeyNormalizer
import app.focal.engine.api.OriginOverrideLookup
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.PagePromptRequest
import app.focal.engine.api.PageTranslationPhase
import app.focal.engine.api.PageTranslationStatus
import app.focal.engine.api.ReadableDocument
import app.focal.engine.api.SiteThemeMode
import app.focal.engine.api.WebAppLinks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * System `WebView` (`androidx.webkit:webkit:1.13+`) implementation of [EngineSession].
 *
 * Key 120Hz & Privacy capabilities:
 * - **`shouldInterceptRequest`**: Wired directly to [AdblockController.checkNetworkRequest] on
 *   Chromium's background network I/O worker thread, returning [AdblockWebResponses]'s zero-alloc
 *   static `200` singleton `WebResourceResponse` when blocked, plus [WebViewAssetLoader] serving
 *   only the 2 bundled `Allo` and `Switzer` variable fonts with CORS headers.
 * - **`WebViewCompat.addDocumentStartJavaScript`**: Pre-paint cosmetic CSS injection, live
 *   per-origin overrides (`Allo + Switzer` fonts, dark surface), dirty-form tracking
 *   (`window.__focalFormDirty`), and `<video>`/`<audio>` playback rate hooks inside a private
 *   lexical closure (`delete window.focalBridge`) authenticated by a per-session token.
 * - **Private Aperture `◎` Isolation**: Assigns `"focal_ephemeral"` profile via `ProfileStore`
 *   when `WebViewFeature.MULTI_PROFILE` is supported, and isolates fallback WebViews without
 *   ever touching global user storage.
 * - **Grounded Summarizer & Reader Hooks**: Tags substantive paragraphs with `data-focal-para-id`,
 *   smooth-scrolls & pulses grounded source paragraphs, and extracts structured Reader articles.
 */
@SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
class WebViewSession internal constructor(
    private val appContext: Context,
    private val pool: WarmWebViewPool,
    private val adblockController: AdblockController,
    override val isPrivate: Boolean,
    override val spaceId: String?,
    private val onSessionDisposed: (WebViewSession) -> Unit,
    private val assetLoader: WebViewAssetLoader = createRestrictedFontAssetLoader(appContext),
    private val cosmeticCssCache: LruCache<String, String> = LruCache(COSMETIC_CSS_CACHE_MAX_ENTRIES),
    private val httpOnlyHostCache: HttpOnlyHostCache = HttpOnlyHostCache(),
    private val originOverrideLookup: OriginOverrideLookup = OriginOverrideLookup { null },
    override val sessionId: String = UUID.randomUUID().toString(),
    private val popupSessionFactory: (() -> WebViewSession)? = null,
) : EngineSession {

    companion object {
        const val EPHEMERAL_PROFILE_NAME = "focal_ephemeral"
        const val LINK_PEEK_PROFILE_NAME = "focal_link_peek"
        const val JS_BRIDGE_NAME = "focalBridge"
        const val ASSET_LOADER_DOMAIN = "appassets.androidplatform.net"
        val TAB_PREVIEW_BITMAP_CONFIG: Bitmap.Config = Bitmap.Config.RGB_565

        // Only expose the two bundled editorial font resources under `/res/`; never expose
        // arbitrary Android resources (strings, drawables, XML) to untrusted web pages.
        private val ALLOWED_ASSET_FONT_PATHS: Set<String> = setOf(
            "font/allo_variable.ttf",
            "font/switzer_variable.ttf",
        )

        // WebViewCompat.addWebMessageListener and addDocumentStartJavaScript only accept "*"
        // for arbitrary web hosts (bare scheme wildcards without a domain are rejected by
        // Chromium's OriginMatcher with IllegalArgumentException). All bridge callbacks strictly
        // enforce sourceOrigin.scheme in {"https", "http"}, non-blank sourceOrigin.host, and a
        // per-session secret token injected only via document-start script.
        val ALLOWED_BRIDGE_ORIGIN_RULES: Set<String> = setOf("*")

        private const val HISTORY_PREVIEW_MAX_WIDTH_PX = WebViewSnapshotHelper.HISTORY_PREVIEW_MAX_WIDTH_PX
        private const val HISTORY_SNAPSHOT_DEDUP_WINDOW_MS = 400L
        private const val COSMETIC_CSS_CACHE_MAX_ENTRIES = 128
        private const val POPUP_ADOPT_FALLBACK_MS = 600L
        private const val FULLSCREEN_SHAPE_ATTEMPTS = 8
        private const val FULLSCREEN_SHAPE_RETRY_MS = 120L

        /** `"1920x1080"` from [FOCAL_FULLSCREEN_SIZE_JS] to width and height, or `null` if unknown. */
        internal fun parseFullscreenVideoSize(rawJsResult: String?): Pair<Int, Int>? {
            val parts = rawJsResult?.trim('"')?.split('x') ?: return null
            val width = parts.getOrNull(0)?.toIntOrNull() ?: return null
            val height = parts.getOrNull(1)?.toIntOrNull() ?: return null
            return if (width <= 0 || height <= 0) null else width to height
        }

        // Keep paused live tabs bound to Focal's own process priority (not WAIVED) so briefly
        // switching apps does not drop the shared Chromium renderer to CACHED_EMPTY and let lmkd
        // kill it while Focal itself stays alive (which would force background tabs to reload).
        internal const val PAUSED_RENDERER_PRIORITY = WebView.RENDERER_PRIORITY_BOUND
        internal const val PAUSED_RENDERER_WAIVED_WHEN_NOT_VISIBLE = false

        internal fun createRestrictedFontAssetLoader(appContext: Context): WebViewAssetLoader {
            val resourcesHandler = WebViewAssetLoader.ResourcesPathHandler(appContext.applicationContext)
            val restrictedFontHandler = WebViewAssetLoader.PathHandler { path ->
                if (path in ALLOWED_ASSET_FONT_PATHS) {
                    resourcesHandler.handle(path)
                } else {
                    null
                }
            }
            return WebViewAssetLoader.Builder()
                .setDomain(ASSET_LOADER_DOMAIN)
                .addPathHandler("/res/", restrictedFontHandler)
                .build()
        }

        /**
         * Returns `true` when [newUrl] and [previousUrl] have the identical scheme, host, path,
         * and query string and differ only by their `#fragment` component (e.g., SPA hash routes).
         */
        internal fun isFragmentOnlyChange(previousUrl: String, newUrl: String): Boolean {
            if (previousUrl.isBlank() || newUrl.isBlank()) return false
            if (previousUrl == newUrl) return false
            return previousUrl.substringBefore('#') == newUrl.substringBefore('#')
        }

        /**
         * Permits only `https://`, `http://`, and `about:blank`, blocking `file://`,
         * `content://`, `javascript:`, `data:`, and custom intent schemes from loading in WebView.
         */
        fun isAllowedNavigationUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return false
            if (trimmed.equals("about:blank", ignoreCase = true)) return true
            return trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true)
        }

        /**
         * Resolves the effective target URL for a `WebBackForwardList` item, preferring a valid
         * HTTP(S) `url` and falling back to `originalUrl` when `url` is blank or an internal error
         * page (such as `chrome-error://chromewebdata/`).
         */
        fun resolveBackForwardTargetUrl(url: String?, originalUrl: String?): String? =
            url?.takeIf { OriginKeyNormalizer.normalizeFromUrl(it).isNotEmpty() }
                ?: originalUrl?.takeIf { OriginKeyNormalizer.normalizeFromUrl(it).isNotEmpty() }
                ?: url?.takeIf { it.isNotBlank() }
                ?: originalUrl?.takeIf { it.isNotBlank() }

        private val BLOCKED_EXTERNAL_SCHEMES: Set<String> = setOf(
            "javascript",
            "file",
            "content",
            "data",
            "blob",
            "about",
            "chrome",
            "view-source",
            "focal-pair",
        )

        /**
         * Returns `true` for schemes that must never be forwarded to external Android apps.
         */
        fun isBlockedExternalScheme(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            val colonIdx = trimmed.indexOf(':')
            if (colonIdx <= 0) return true
            val scheme = trimmed.substring(0, colonIdx).lowercase(Locale.ROOT)
            return scheme in BLOCKED_EXTERNAL_SCHEMES
        }

        /**
         * Validates and normalizes a WebView permission or geolocation origin into canonical
         * `scheme://host[:port]` form. Returns `null` for opaque (`null`, `"null"`, `about:`,
         * `data:`, `blob:`, `file:`) and non-HTTPS origins (except `http://localhost` /
         * `http://127.0.0.1` / `http://[::1]` for local development).
         */
        internal fun normalizeTrustedPermissionOrigin(rawOrigin: String?): String? {
            val trimmed = rawOrigin?.trim() ?: return null
            if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return null
            val uri = try {
                URI(trimmed)
            } catch (_: Exception) {
                return null
            }
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
            val isAllowedScheme = when (scheme) {
                "https" -> true
                "http" -> host == "localhost" || host == "127.0.0.1" || host == "[::1]" || host == "::1"
                else -> false
            }
            if (!isAllowedScheme) return null
            val port = uri.port
            val isDefaultPort = (scheme == "https" && port == 443) || (scheme == "http" && port == 80)
            val portSuffix = if (port > 0 && !isDefaultPort) ":$port" else ""
            return "$scheme://$host$portSuffix"
        }
    }

    private data class PendingImageAnchorHit(
        val imageExtra: String?,
        val touchXRatio: Float,
        val touchYRatio: Float,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val weakSelf = WeakReference(this)
    private val hrefMessageHandler = Handler(
        Looper.getMainLooper(),
        Handler.Callback { msg ->
            val session = weakSelf.get() ?: return@Callback true
            if (session.disposed.get()) return@Callback true
            val hitMeta = msg.obj as? PendingImageAnchorHit
            val bundle = msg.data
            val hrefUrl = bundle?.getString("url")?.trim().orEmpty()
            val anchorTitle = bundle?.getString("title")?.trim()?.takeIf { it.isNotBlank() }
            val srcUrl = bundle?.getString("src")?.trim().orEmpty()
            val fallbackImageUrl = hitMeta?.imageExtra?.trim().orEmpty()
            val resolvedImageUrl = when {
                srcUrl.isNotBlank() && isAllowedNavigationUrl(srcUrl) -> srcUrl
                fallbackImageUrl.isNotBlank() && isAllowedNavigationUrl(fallbackImageUrl) -> fallbackImageUrl
                else -> null
            }
            val resolvedLinkUrl = when {
                hrefUrl.isNotBlank() && isAllowedNavigationUrl(hrefUrl) -> hrefUrl
                resolvedImageUrl != null -> resolvedImageUrl
                else -> null
            }
            if (resolvedLinkUrl != null) {
                session._events.tryEmit(
                    EngineSessionEvent.AnchorLongPressed(
                        rawUrl = resolvedLinkUrl,
                        anchorTitle = anchorTitle,
                        touchXRatio = hitMeta?.touchXRatio ?: session.lastTouchXRatio,
                        touchYRatio = hitMeta?.touchYRatio ?: session.lastTouchYRatio,
                        imageUrl = resolvedImageUrl,
                    ),
                )
            }
            true
        },
    )
    private val disposed = AtomicBoolean(false)
    internal val isDisposed: Boolean
        get() = disposed.get()

    private val bridgeSessionToken: String = UUID.randomUUID().toString().replace("-", "")
    private val sessionBlockedCount = AtomicLong(0L)
    private val navigationGeneration = AtomicLong(0L)
    private val lastUserCancelledGeneration = AtomicLong(-1L)
    private val failedLoadGeneration = AtomicLong(-1L)
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val blobIoDispatcher by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Dispatchers.IO.limitedParallelism(1)
    }
    private val blobTransferAssemblerLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        BlobTransferAssembler(
            tempDir = File(appContext.cacheDir, "focal-blob-downloads"),
        )
    }
    private val blobTransferAssembler: BlobTransferAssembler
        get() = blobTransferAssemblerLazy.value
    private val activeBridgeReplies = LinkedHashMap<String, JavaScriptReplyProxy>()
    private val dataUriFileNameHints = LinkedHashMap<String, String>()
    private val recentBlobDownloadAtMs = LinkedHashMap<String, Long>()
    private val translationGeneration = AtomicLong(0L)
    private var activeTranslationJob: Job? = null
    private val translationEngine: OnDeviceTranslationEngine by lazy { SlimOnDeviceTranslationEngine(appContext) }
    private val documentScriptHandlers = mutableListOf<ScriptHandler>()
    private var gpcScriptHandler: ScriptHandler? = null
    private var cookieBannerScriptHandler: ScriptHandler? = null
    private var adWallScriptHandler: ScriptHandler? = null
    private var zoomScriptHandler: ScriptHandler? = null
    private var siteThemeScriptHandler: ScriptHandler? = null
    private var siteThemeScriptKey: Pair<String, SiteThemeMode>? = null
    private val historyFrames = HistoryFrameStore()
    private val lastObservedRulesGeneration = AtomicLong(adblockController.filterRulesGeneration.value)
    private val recentDeAmpedUrls = LinkedHashMap<String, Long>()
    private val uaRedispatchGuard = UserAgentRedispatchGuard()
    private var pendingFileChooserCallback: ValueCallback<Array<Uri>>? = null

    // Main thread only.
    private val pagePrompts = PagePromptQueue(
        scheduleHostTimeout = { delayMs, action -> mainHandler.postDelayed(action, delayMs) },
    )
    private var uiHost: EngineSessionUiHost? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var popupWindowHandler: ((EngineSession) -> Unit)? = null
    private var foregroundActive: Boolean = false

    /** Page that opened this window with `window.open()`, until its first address is checked. */
    private var uncheckedPopupOpenerUrl: String? = null

    /** Runs once with the ad verdict on this window's first address. */
    private var onPopupChecked: ((isAd: Boolean) -> Unit)? = null

    @Volatile
    private var currentOverrides = OriginOverrides(origin = "")

    @Volatile
    private var defaultMobileUserAgent: String = ""

    @Volatile
    private var gpcEnabled: Boolean = true

    @Volatile
    private var deAmpEnabled: Boolean = true

    @Volatile
    private var passkeysEnabled: Boolean = true

    @Volatile
    private var blockCookieBannersEnabled: Boolean = true

    @Volatile
    private var httpsFirstEnabled: Boolean = true

    @Volatile
    private var zoomOnEveryPage: Boolean = false

    @Volatile
    private var pendingHttpsUpgrade: HttpsFirstPolicy.PendingUpgrade? = null

    @Volatile
    private var httpsUpgradeTimeoutJob: Job? = null

    @Volatile
    private var lastFallbackUpgradedUrl: String? = null

    @Volatile
    private var multiProfileBound: Boolean = false

    @Volatile
    private var sessionCookieManager: CookieManager? = null

    @Volatile
    private var isWebViewPaused: Boolean = false

    @Volatile
    private var rendererGone: Boolean = false

    @Volatile
    private var lastCommittedNonErrorUrl: String = ""
    @Volatile
    private var pageMinScaleFactor: Float = 0f

    @Volatile
    private var lastRequestedUrl: String = ""

    @Volatile
    private var externalAppNavigationInterceptor: ((ExternalAppNavigationRequest) -> Boolean)? = null

    @Volatile
    private var bottomChromeInsetPx: Int = 0
    private var lastAppliedBottomInsetPx: Int = -1
    private var hasInjectedLiveOverrides: Boolean = false
    private var appliedDynamicThemeMode: SiteThemeMode? = null
    private var attachedHostContext: Context? = null
    private var appliedSiteThemeHost: Context? = null
    private var appliedSiteThemeMode: SiteThemeMode? = null
    private var appliedSiteThemeSystemNightMode: Int = Configuration.UI_MODE_NIGHT_UNDEFINED
    private var hasAppliedHiddenSelectors: Boolean = false
    private var lastHistorySnapshotUrl: String = ""
    private var lastHistorySnapshotAtMs: Long = 0L

    private var lastTouchXRatio: Float = 0.5f
    private var lastTouchYRatio: Float = 0.5f
    private var lastScrollY: Int = 0
    private var lastReportedScrollY: Int = 0
    private var isTouchActive: Boolean = false
    private var suppressScrollEventsUntilMs: Long = 0L
    private var layoutChangeListener: View.OnLayoutChangeListener? = null

    private fun isCookieBannerBlockingActive(): Boolean =
        blockCookieBannersEnabled && currentOverrides.blockAdsAndTrackers

    private val _state = MutableStateFlow(
        EngineSessionState(
            sessionId = sessionId,
            isPrivate = isPrivate,
            spaceId = spaceId,
        ),
    )
    override val state: StateFlow<EngineSessionState> = _state.asStateFlow()

    private val _telemetry = MutableStateFlow(EngineTelemetryState())
    override val telemetry: StateFlow<EngineTelemetryState> = _telemetry.asStateFlow()

    private val _events = MutableSharedFlow<EngineSessionEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<EngineSessionEvent> = _events.asSharedFlow()
    private val pendingDownloads = Channel<EngineSessionEvent.DownloadRequested>(
        capacity = 8,
        onBufferOverflow = BufferOverflow.DROP_LATEST,
    )
    override val downloadRequests: Flow<EngineSessionEvent.DownloadRequested> = pendingDownloads.receiveAsFlow()

    val webView: WebView = (if (isPrivate) {
        pool.createIsolatedWebView(appContext)
    } else {
        pool.acquire(appContext)
    }).apply {
        defaultMobileUserAgent = settings.userAgentString.orEmpty()
        configureIsolationAndStorage(this)
        installWebMessageBridge(this)
        installDocumentStartScripts(this)
        installTouchAndScrollListeners(this)
        installClients(this)
    }

    init {
        runOnMain {
            applySiteThemeContextOnMain(
                targetView = webView,
                siteThemeMode = currentOverrides.siteThemeMode,
                dispatchConfigurationChange = true,
            )
        }
        (webView as? FocalWebView)?.onHostConfigurationChanged = { newConfig ->
            if (!disposed.get()) {
                applySiteThemeContextOnMain(
                    targetView = webView,
                    siteThemeMode = currentOverrides.siteThemeMode,
                    dispatchConfigurationChange = false,
                    overrideSystemUiMode = newConfig.uiMode,
                )
            }
        }
    }

    @SuppressLint("WebViewApiAvailability")
    private fun configureIsolationAndStorage(view: WebView) {
        view.settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            mediaPlaybackRequiresUserGesture = true
        }
        if (isPrivate) {
            view.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            val bound = pool.isFeatureSupportedCached(WebViewFeature.MULTI_PROFILE) &&
                runCatching { WebViewCompat.setProfile(view, EPHEMERAL_PROFILE_NAME) }.isSuccess
            multiProfileBound = bound
            if (bound) {
                view.settings.domStorageEnabled = true
                runCatching {
                    val profile = ProfileStore.getInstance().getProfile(EPHEMERAL_PROFILE_NAME)
                    val cm = profile?.cookieManager
                    sessionCookieManager = cm
                    cm?.setAcceptThirdPartyCookies(view, false)
                }
            } else {
                // Pre-MULTI_PROFILE fallback: disable persistent DOM storage on this
                // private WebView so regular user profile storage is never polluted or wiped.
                sessionCookieManager = null
                view.settings.domStorageEnabled = false
                runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(view, false) }
            }
            view.settings.cacheMode = WebSettings.LOAD_NO_CACHE
            view.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        } else {
            multiProfileBound = false
            view.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_YES
            runCatching {
                val cm = CookieManager.getInstance()
                sessionCookieManager = cm
                cm.setAcceptThirdPartyCookies(view, false)
            }
        }
    }

    private fun installWebMessageBridge(view: WebView) {
        // Gate bridge registration on DOCUMENT_START_SCRIPT so focalBridge is never exposed
        // globally without the document-start closure deleting window.focalBridge and binding
        // the per-session secret token.
        if (
            !pool.isFeatureSupportedCached(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !pool.isFeatureSupportedCached(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) {
            return
        }

        runCatching {
            WebViewCompat.addWebMessageListener(
                view,
                JS_BRIDGE_NAME,
                ALLOWED_BRIDGE_ORIGIN_RULES,
            ) { _, message: WebMessageCompat, sourceOrigin: Uri, isMainFrame: Boolean, replyProxy: JavaScriptReplyProxy ->
                if (disposed.get()) return@addWebMessageListener
                val originScheme = sourceOrigin.scheme?.lowercase(Locale.ROOT)
                val originHost = sourceOrigin.host?.lowercase(Locale.ROOT)
                if ((originScheme != "https" && originScheme != "http") || originHost.isNullOrBlank()) {
                    return@addWebMessageListener
                }

                val raw = message.data ?: return@addWebMessageListener

                // Offload chunked `blob:` download frames off the main thread onto a FIFO IO dispatcher
                // so large encrypted PDFs (e.g., e-Aadhaar) never stall UI rendering and preserve order.
                if (
                    raw.contains("\"blob_chunk\"") ||
                    raw.contains("\"blob_error\"") ||
                    raw.contains("\"blob_skip\"") ||
                    raw.contains("\"blob_miss\"")
                ) {
                    sessionScope.launch(blobIoDispatcher) {
                        handleBlobBridgeMessage(raw)
                    }
                    return@addWebMessageListener
                }

                // Offload parsing of large `dom_classes_ids` JSON payloads off the main thread.
                if (raw.contains("\"dom_classes_ids\"")) {
                    if (currentOverrides.blockAdsAndTrackers) {
                        sessionScope.launch(Dispatchers.Default) {
                            try {
                                val json = JSONObject(raw)
                                if (json.optString("token") != bridgeSessionToken) return@launch
                                if (json.optString("type") != "dom_classes_ids") return@launch
                                val verifiedUrl = verifySameOriginUrl(
                                    reportedUrl = json.optString("url", ""),
                                    sourceOrigin = sourceOrigin,
                                    originScheme = originScheme,
                                    originHost = originHost,
                                )
                                val classes = jsonArrayToStringList(json.optJSONArray("classes"), limit = 512)
                                val ids = jsonArrayToStringList(json.optJSONArray("ids"), limit = 512)
                                if (classes.isEmpty() && ids.isEmpty()) return@launch
                                val includeCookieBanners = isCookieBannerBlockingActive()
                                val dynamicCss = adblockController.cosmeticCssForClassesAndIds(
                                    url = verifiedUrl,
                                    classes = classes,
                                    ids = ids,
                                    includeCookieBanners = includeCookieBanners,
                                )
                                if (dynamicCss.isNotBlank() && !disposed.get()) {
                                    val reply = JSONObject()
                                        .put("type", "cosmetic_dynamic_css")
                                        .put("css", dynamicCss)
                                        .toString()
                                    runOnMain {
                                        if (!disposed.get()) {
                                            runCatching { replyProxy.postMessage(reply) }
                                        }
                                    }
                                }
                            } catch (_: Exception) {
                                // Ignore malformed guest-page bridge frames
                            }
                        }
                    }
                    return@addWebMessageListener
                }

                try {
                    val json = JSONObject(raw)
                    if (json.optString("token") != bridgeSessionToken) {
                        return@addWebMessageListener
                    }
                    when (json.optString("type")) {
                        "doc_start" -> {
                            val frameId = json.optString("frameId", "").trim()
                                .ifEmpty { if (isMainFrame) "main" else UUID.randomUUID().toString() }
                            if (isMainFrame) {
                                activeBridgeReplies.clear()
                            } else if (activeBridgeReplies.size >= 12) {
                                activeBridgeReplies.keys.firstOrNull { it != "main" }?.let {
                                    activeBridgeReplies.remove(it)
                                }
                            }
                            activeBridgeReplies[frameId] = replyProxy

                            val verifiedUrl = verifySameOriginUrl(
                                reportedUrl = json.optString("url", ""),
                                sourceOrigin = sourceOrigin,
                                originScheme = originScheme,
                                originHost = originHost,
                            )
                            if (currentOverrides.blockAdsAndTrackers) {
                                val currentGen = adblockController.filterRulesGeneration.value
                                if (lastObservedRulesGeneration.getAndSet(currentGen) != currentGen) {
                                    cosmeticCssCache.evictAll()
                                }
                                val includeCookieBanners = isCookieBannerBlockingActive()
                                val cacheKey = "$originScheme://$originHost|cb=${if (includeCookieBanners) 1 else 0}"
                                val cachedCss = cosmeticCssCache.get(cacheKey)
                                if (cachedCss != null) {
                                    if (cachedCss.isNotBlank()) {
                                        val reply = JSONObject()
                                            .put("type", "cosmetic_css")
                                            .put("css", cachedCss)
                                            .toString()
                                        runCatching { replyProxy.postMessage(reply) }
                                    }
                                } else {
                                    sessionScope.launch(Dispatchers.Default) {
                                        val css = adblockController.cosmeticCssForUrl(
                                            url = verifiedUrl,
                                            includeCookieBanners = includeCookieBanners,
                                        )
                                        val engineReady =
                                            (adblockController as? NativeAdblockController)?.isNativeEngineActive
                                                ?: true
                                        if (engineReady || css.isNotEmpty()) {
                                            cosmeticCssCache.put(cacheKey, css)
                                        }
                                        if (css.isNotBlank() && !disposed.get()) {
                                            val reply = JSONObject()
                                                .put("type", "cosmetic_css")
                                                .put("css", css)
                                                .toString()
                                            runOnMain {
                                                if (!disposed.get()) {
                                                    runCatching { replyProxy.postMessage(reply) }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        "download_hint" -> {
                            val hintKey = json.optString("hintKey", "").trim()
                            val fileName = json.optString("fileName", "").trim()
                            if (hintKey.isNotEmpty() && fileName.isNotEmpty() && fileName.length <= 240) {
                                if (dataUriFileNameHints.size >= 24) {
                                    dataUriFileNameHints.keys.firstOrNull()?.let {
                                        dataUriFileNameHints.remove(it)
                                    }
                                }
                                dataUriFileNameHints[hintKey] = fileName
                            }
                        }
                        "form_dirty" -> {
                            if (isMainFrame) {
                                val dirty = json.optBoolean("dirty", false)
                                _state.update { it.copy(hasUnsentFormDraft = dirty) }
                            }
                        }
                        "page_meta" -> {
                            if (isMainFrame) {
                                val readerEligible = json.optBoolean("readerEligible", false)
                                val lang = json.optString("lang").takeIf { it.isNotBlank() }
                                val iconUrl = json.optString("iconUrl").takeIf { it.isNotBlank() }
                                if (iconUrl != null) {
                                    FaviconCache.prefetchExplicitIconUrl(
                                        pageUrlOrDomain = sourceOrigin.toString(),
                                        iconUrl = iconUrl,
                                        appContext = appContext,
                                        isPrivate = isPrivate,
                                    )
                                }
                                _state.update {
                                    it.copy(
                                        isReaderEligible = readerEligible,
                                        pageLanguageTag = lang,
                                    )
                                }
                            }
                        }
                        "media_state" -> {
                            if (isMainFrame) {
                                val playing = json.optBoolean("playing", false)
                                val active = json.optBoolean("active", true)
                                if (!active) {
                                    _state.update { it.copy(activeMedia = null) }
                                } else {
                                    val mediaTitle = json.optString("title").ifBlank { _state.value.title }
                                    val rate = json.optDouble("rate", 1.0).toFloat()
                                    val hasVideo = json.optBoolean("hasVideo", false)
                                    val duration = json.optDouble("duration", 0.0).toFloat()
                                    val currentTime = json.optDouble("currentTime", 0.0).toFloat()
                                    _state.update { current ->
                                        current.copy(
                                            activeMedia = ActiveMediaSessionInfo(
                                                title = mediaTitle,
                                                domain = current.domain,
                                                isPlaying = playing,
                                                playbackRate = rate,
                                                hasVideoElement = hasVideo,
                                                durationSec = duration,
                                                currentTimeSec = currentTime,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                        "element_zapped" -> {
                            if (isMainFrame && _state.value.isElementZapperActive) {
                                val rawSelector = json.optString("selector", "")
                                val sanitized = ElementZapperScripts.sanitizeSelector(rawSelector)
                                if (sanitized != null) {
                                    hasAppliedHiddenSelectors = true
                                    val origin = OriginKeyNormalizer.normalize(
                                        _state.value.domain.ifBlank { originHost },
                                    )
                                    _events.tryEmit(
                                        EngineSessionEvent.ElementZapped(
                                            origin = origin,
                                            cssSelector = sanitized,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Ignore malformed guest-page bridge frames
                }
            }
        }
    }

    private fun syncCookieBannerScriptHandler(view: WebView) {
        if (!pool.isFeatureSupportedCached(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        if (isCookieBannerBlockingActive()) {
            if (cookieBannerScriptHandler == null) {
                runCatching {
                    cookieBannerScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                        view,
                        CookieBannerRemoverScripts.COOKIE_BANNER_REMOVER_JS,
                        ALLOWED_BRIDGE_ORIGIN_RULES,
                    )
                }
            }
        } else {
            runCatching { cookieBannerScriptHandler?.remove() }
            cookieBannerScriptHandler = null
        }
    }

    private fun syncAdWallScriptHandler(view: WebView) {
        if (!pool.isFeatureSupportedCached(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        if (currentOverrides.blockAdsAndTrackers) {
            if (adWallScriptHandler == null) {
                runCatching {
                    adWallScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                        view,
                        FOCAL_AD_WALL_GUARD_JS,
                        ALLOWED_BRIDGE_ORIGIN_RULES,
                    )
                }
            }
        } else {
            runCatching { adWallScriptHandler?.remove() }
            adWallScriptHandler = null
        }
    }

    private fun syncZoomScriptHandler(view: WebView) {
        if (!pool.isFeatureSupportedCached(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        if (zoomOnEveryPage) {
            if (zoomScriptHandler == null) {
                runCatching {
                    zoomScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                        view,
                        FOCAL_ZOOM_ON_EVERY_PAGE_JS,
                        ALLOWED_BRIDGE_ORIGIN_RULES,
                    )
                }
            }
        } else {
            runCatching { zoomScriptHandler?.remove() }
            zoomScriptHandler = null
        }
    }

    /**
     * Registers the saved Site Theme as a document-start script so reloads and navigations paint
     * themed from the first frame. `onPageCommitVisible` stays as the fallback for redirects and
     * older WebViews.
     */
    private fun syncSiteThemeScriptHandler(overrides: OriginOverrides) {
        if (!pool.isFeatureSupportedCached(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        val key = (overrides.origin to overrides.siteThemeMode).takeIf {
            overrides.javascriptEnabled &&
                overrides.origin.isNotBlank() &&
                overrides.siteThemeMode != SiteThemeMode.AUTO
        }
        if (key == siteThemeScriptKey) return
        runCatching { siteThemeScriptHandler?.remove() }
        siteThemeScriptHandler = null
        siteThemeScriptKey = key
        val script = key?.let { (origin, mode) ->
            FocalDarkReaderEngine.buildDocumentStartScript(origin, mode)
        } ?: return
        runCatching {
            siteThemeScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                webView,
                script,
                ALLOWED_BRIDGE_ORIGIN_RULES,
            )
        }
    }

    private fun installDocumentStartScripts(view: WebView) {
        if (!pool.isFeatureSupportedCached(WebViewFeature.DOCUMENT_START_SCRIPT)) return

        if (isPrivate && !pool.isFeatureSupportedCached(WebViewFeature.MULTI_PROFILE)) {
            runCatching {
                documentScriptHandlers += WebViewCompat.addDocumentStartJavaScript(
                    view,
                    FOCAL_EPHEMERAL_COOKIE_SHIELD_JS,
                    ALLOWED_BRIDGE_ORIGIN_RULES,
                )
            }
        }

        if (gpcEnabled) {
            runCatching {
                gpcScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                    view,
                    ElementZapperScripts.GLOBAL_PRIVACY_CONTROL_JS,
                    ALLOWED_BRIDGE_ORIGIN_RULES,
                )
            }
        }

        syncCookieBannerScriptHandler(view)
        syncAdWallScriptHandler(view)
        syncZoomScriptHandler(view)

        // Single unified document-start IIFE that captures `window.focalBridge` into a private
        // lexical closure, deletes `window.focalBridge`, and signs frames with `bridgeSessionToken`.
        runCatching {
            documentScriptHandlers += WebViewCompat.addDocumentStartJavaScript(
                view,
                buildDocumentStartBootstrapJs(bridgeSessionToken),
                ALLOWED_BRIDGE_ORIGIN_RULES,
            )
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installTouchAndScrollListeners(view: WebView) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val w = v.width.coerceAtLeast(1).toFloat()
                    val h = v.height.coerceAtLeast(1).toFloat()
                    lastTouchXRatio = (event.x / w).coerceIn(0f, 1f)
                    lastTouchYRatio = (event.y / h).coerceIn(0f, 1f)
                    if (!isTouchActive) {
                        isTouchActive = true
                        _events.tryEmit(EngineSessionEvent.ScrollTouchStateChanged(isTouching = true))
                    }
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL,
                -> {
                    if (isTouchActive) {
                        isTouchActive = false
                        _events.tryEmit(EngineSessionEvent.ScrollTouchStateChanged(isTouching = false))
                    }
                }
            }
            false
        }

        val onLayoutChange = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if ((bottom - top) != (oldBottom - oldTop)) {
                // Ignore synthetic Chromium scroll-clamp callbacks triggered by viewport bottom-bar/IME resize
                suppressScrollEventsUntilMs = SystemClock.uptimeMillis() + 140L
            }
        }
        layoutChangeListener = onLayoutChange
        view.addOnLayoutChangeListener(onLayoutChange)

        view.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            val dy = scrollY - oldScrollY
            lastScrollY = scrollY
            val nowMs = SystemClock.uptimeMillis()
            if (nowMs < suppressScrollEventsUntilMs) {
                return@setOnScrollChangeListener
            }
            if (dy == 0 && scrollY <= 0 && lastReportedScrollY <= 0) {
                return@setOnScrollChangeListener
            }
            if (dy != 0 || scrollY <= 0) {
                lastReportedScrollY = scrollY
                _events.tryEmit(
                    EngineSessionEvent.ScrollDeltaChanged(
                        scrollY = scrollY,
                        deltaY = dy,
                        timestampMs = nowMs,
                        isTouchActive = isTouchActive,
                    ),
                )
            }
        }

        (view as? FocalWebView)?.onPullToRefreshGesture = { rawPullDp, isActive, released ->
            _events.tryEmit(
                EngineSessionEvent.PullToRefreshGesture(
                    rawPullDp = rawPullDp,
                    isActive = isActive,
                    released = released,
                ),
            )
        }

        view.setFindListener { activeMatchOrdinal, numberOfMatches, isDoneCounting ->
            _state.update { current ->
                if (current.findInPageState.query.isBlank()) {
                    current.copy(findInPageState = FindInPageState())
                } else {
                    current.copy(
                        findInPageState = current.findInPageState.copy(
                            activeMatchOrdinal = activeMatchOrdinal,
                            numberOfMatches = numberOfMatches,
                            isDoneCounting = isDoneCounting,
                        ),
                    )
                }
            }
        }

        view.setOnLongClickListener { webViewInstance ->
            if (_state.value.isElementZapperActive) return@setOnLongClickListener false
            val targetView = (webViewInstance as? WebView) ?: view
            val hit = targetView.hitTestResult
            when (hit.type) {
                WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                    val targetUrl = hit.extra
                    if (!targetUrl.isNullOrBlank() && isAllowedNavigationUrl(targetUrl)) {
                        _events.tryEmit(
                            EngineSessionEvent.AnchorLongPressed(
                                rawUrl = targetUrl,
                                anchorTitle = null,
                                touchXRatio = lastTouchXRatio,
                                touchYRatio = lastTouchYRatio,
                                imageUrl = null,
                            ),
                        )
                        true
                    } else {
                        false
                    }
                }
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                    val msg = Message.obtain(hrefMessageHandler).apply {
                        obj = PendingImageAnchorHit(
                            imageExtra = hit.extra,
                            touchXRatio = lastTouchXRatio,
                            touchYRatio = lastTouchYRatio,
                        )
                    }
                    targetView.requestFocusNodeHref(msg)
                    true
                }
                WebView.HitTestResult.IMAGE_TYPE -> {
                    val imageUrl = hit.extra
                    if (!imageUrl.isNullOrBlank() && isAllowedNavigationUrl(imageUrl)) {
                        _events.tryEmit(
                            EngineSessionEvent.AnchorLongPressed(
                                rawUrl = imageUrl,
                                anchorTitle = null,
                                touchXRatio = lastTouchXRatio,
                                touchYRatio = lastTouchYRatio,
                                imageUrl = imageUrl,
                            ),
                        )
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }

        view.setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
            if (disposed.get()) return@setDownloadListener
            uaRedispatchGuard.reset()
            val trimmedUrl = url?.trim().orEmpty()
            val referer = _state.value.url.takeIf {
                isAllowedNavigationUrl(it) && !it.equals("about:blank", ignoreCase = true)
            }
            when {
                isAllowedNavigationUrl(trimmedUrl) && !trimmedUrl.equals("about:blank", ignoreCase = true) -> {
                    emitDownload(
                        EngineSessionEvent.DownloadRequested(
                            url = trimmedUrl,
                            mimeType = mimeType,
                            contentLength = contentLength,
                            userAgent = userAgent,
                            contentDisposition = contentDisposition,
                            refererUrl = referer,
                            isFromEmptyTab = view.copyBackForwardList().size == 0,
                        ),
                    )
                }
                WebViewDownloadUrlRules.isBlobUrl(trimmedUrl) -> {
                    startBlobDownload(
                        blobUrl = trimmedUrl,
                        mimeType = mimeType,
                        contentDisposition = contentDisposition,
                        requireNonHtml = false,
                    )
                }
                WebViewDownloadUrlRules.isDataUrl(trimmedUrl) -> {
                    val hintName = dataUriFileNameHints.remove(
                        WebViewDownloadUrlRules.dataUriHintKey(trimmedUrl),
                    )
                    emitDownload(
                        EngineSessionEvent.DownloadRequested(
                            url = trimmedUrl,
                            mimeType = mimeType,
                            contentLength = contentLength,
                            userAgent = userAgent,
                            contentDisposition = contentDisposition,
                            refererUrl = referer,
                            suggestedFileName = hintName,
                        ),
                    )
                }
            }
        }
    }

    private fun installClients(view: WebView) {
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val targetUrl = request?.url?.toString() ?: return true
                val isAllowedWeb = isAllowedNavigationUrl(targetUrl)
                if (!isAllowedWeb) {
                    if (request.isForMainFrame) {
                        when {
                            WebViewDownloadUrlRules.isBlobUrl(targetUrl) -> {
                                uaRedispatchGuard.reset()
                                startBlobDownload(
                                    blobUrl = targetUrl,
                                    mimeType = null,
                                    contentDisposition = null,
                                    requireNonHtml = true,
                                )
                                return true
                            }
                            WebViewDownloadUrlRules.isDownloadableDataUriForNavigation(targetUrl) -> {
                                uaRedispatchGuard.reset()
                                val hintName = dataUriFileNameHints.remove(
                                    WebViewDownloadUrlRules.dataUriHintKey(targetUrl),
                                )
                                val referer = _state.value.url.takeIf {
                                    isAllowedNavigationUrl(it) && !it.equals("about:blank", ignoreCase = true)
                                }
                                emitDownload(
                                    EngineSessionEvent.DownloadRequested(
                                        url = targetUrl,
                                        mimeType = null,
                                        contentLength = -1L,
                                        userAgent = view?.settings?.userAgentString,
                                        contentDisposition = null,
                                        refererUrl = referer,
                                        suggestedFileName = hintName,
                                    ),
                                )
                                return true
                            }
                            !isBlockedExternalScheme(targetUrl) -> {
                                uaRedispatchGuard.reset()
                                externalAppNavigationInterceptor?.invoke(
                                    ExternalAppNavigationRequest(
                                        url = targetUrl,
                                        currentUrl = _state.value.url,
                                        isCustomScheme = true,
                                        hasUserGesture = request.hasGesture(),
                                        isRedirect = request.isRedirect,
                                    ),
                                )
                            }
                            request.isRedirect -> {
                                uaRedispatchGuard.reset()
                            }
                        }
                    }
                    // Never allow non-HTTP(S) schemes to render inside WebView
                    return true
                }

                if (
                    request.isForMainFrame &&
                    !targetUrl.equals("about:blank", ignoreCase = true)
                ) {
                    if (blockIfAdPopup(targetUrl)) return true
                    val handledExternally = externalAppNavigationInterceptor?.invoke(
                        ExternalAppNavigationRequest(
                            url = targetUrl,
                            currentUrl = _state.value.url,
                            isCustomScheme = false,
                            hasUserGesture = request.hasGesture(),
                            isRedirect = request.isRedirect,
                        ),
                    ) == true
                    if (handledExternally) {
                        clearPendingHttpsUpgrade()
                        uaRedispatchGuard.reset()
                        return true
                    }

                    val targetView = view ?: webView
                    val applied = applyPreNavigationOverridesForUrl(targetUrl, targetView = targetView)

                    val activePending = pendingHttpsUpgrade
                    if (activePending != null) {
                        if (HttpsFirstPolicy.isRedirectBackToHttp(targetUrl, activePending)) {
                            clearPendingHttpsUpgrade()
                            httpOnlyHostCache.markHttpOnly(activePending.hostKey)
                            val targetHostKey = HttpsFirstPolicy.normalizeHostKeyFromUrl(targetUrl)
                            if (targetHostKey.isNotEmpty() && targetHostKey != activePending.hostKey) {
                                httpOnlyHostCache.markHttpOnly(targetHostKey)
                            }
                            return false
                        }
                        if (!HttpsFirstPolicy.matchesPendingUpgrade(targetUrl, activePending)) {
                            clearPendingHttpsUpgrade()
                        }
                    }

                    // De-AMP Google/Bing AMP viewer & CDN cache links cleanly to canonical publisher URLs
                    if (currentOverrides.blockAdsAndTrackers && deAmpEnabled) {
                        val deamped = maybeDeAmpUrlLoopSafe(targetUrl)
                        if (deamped != null && !deamped.equals(targetUrl, ignoreCase = true)) {
                            loadUrlInternal(
                                rawUrl = deamped,
                                headers = emptyMap(),
                                allowHttpsUpgrade = true,
                                skipHistorySnapshot = request.isRedirect,
                                resetUaRedispatchGuard = false,
                            )
                            return true
                        }
                    }

                    if (
                        httpsFirstEnabled &&
                        request.method.equals("GET", ignoreCase = true) &&
                        targetUrl.startsWith("http://", ignoreCase = true)
                    ) {
                        val candidate = HttpsFirstPolicy.tryBuildUpgrade(targetUrl)
                        if (candidate != null && !httpOnlyHostCache.isHttpOnly(candidate.hostKey)) {
                            loadUrlInternal(
                                rawUrl = targetUrl,
                                headers = emptyMap(),
                                allowHttpsUpgrade = true,
                                skipHistorySnapshot = request.isRedirect,
                                resetUaRedispatchGuard = false,
                            )
                            return true
                        }
                    }

                    if (
                        applied != null &&
                        uaRedispatchGuard.shouldRedispatch(
                            isForMainFrame = request.isForMainFrame,
                            method = request.method,
                            userAgentChanged = applied.userAgentChanged,
                            targetUrl = targetUrl,
                            effectiveUserAgent = applied.effectiveUserAgent,
                        )
                    ) {
                        if (
                            !request.isRedirect &&
                            request.hasGesture() &&
                            Looper.myLooper() == Looper.getMainLooper() &&
                            !targetUrl.equals(_state.value.url, ignoreCase = true)
                        ) {
                            captureHistorySnapshotAsyncIfNotRecent()
                            historyFrames.clearForward()
                        }
                        lastRequestedUrl = targetUrl
                        val headers = if (gpcEnabled) mapOf("Sec-GPC" to "1") else emptyMap()
                        if (headers.isEmpty()) {
                            targetView.loadUrl(targetUrl)
                        } else {
                            targetView.loadUrl(targetUrl, headers)
                        }
                        return true
                    }
                }

                if (
                    request.isForMainFrame &&
                    !request.isRedirect &&
                    request.hasGesture() &&
                    Looper.myLooper() == Looper.getMainLooper() &&
                    !targetUrl.equals(_state.value.url, ignoreCase = true)
                ) {
                    captureHistorySnapshotAsyncIfNotRecent()
                    historyFrames.clearForward()
                }
                return false
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                val targetUrl = url ?: return true
                if (!isAllowedNavigationUrl(targetUrl)) {
                    when {
                        WebViewDownloadUrlRules.isBlobUrl(targetUrl) -> {
                            uaRedispatchGuard.reset()
                            startBlobDownload(
                                blobUrl = targetUrl,
                                mimeType = null,
                                contentDisposition = null,
                                requireNonHtml = true,
                            )
                        }
                        WebViewDownloadUrlRules.isDownloadableDataUriForNavigation(targetUrl) -> {
                            uaRedispatchGuard.reset()
                            val hintName = dataUriFileNameHints.remove(
                                WebViewDownloadUrlRules.dataUriHintKey(targetUrl),
                            )
                            val referer = _state.value.url.takeIf {
                                isAllowedNavigationUrl(it) && !it.equals("about:blank", ignoreCase = true)
                            }
                            emitDownload(
                                EngineSessionEvent.DownloadRequested(
                                    url = targetUrl,
                                    mimeType = null,
                                    contentLength = -1L,
                                    userAgent = view?.settings?.userAgentString,
                                    contentDisposition = null,
                                    refererUrl = referer,
                                    suggestedFileName = hintName,
                                ),
                            )
                        }
                        !isBlockedExternalScheme(targetUrl) -> {
                            uaRedispatchGuard.reset()
                            externalAppNavigationInterceptor?.invoke(
                                ExternalAppNavigationRequest(
                                    url = targetUrl,
                                    currentUrl = _state.value.url,
                                    isCustomScheme = true,
                                    hasUserGesture = true,
                                    isRedirect = false,
                                ),
                            )
                        }
                    }
                    return true
                }
                if (!targetUrl.equals("about:blank", ignoreCase = true)) {
                    applyPreNavigationOverridesForUrl(targetUrl, targetView = view ?: webView)
                }
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                if (disposed.get()) return null
                val req = request ?: return null
                val reqUrl = req.url ?: return null

                // Serve ONLY the 2 bundled Allo & Switzer variable fonts via restricted WebViewAssetLoader with CORS
                if (reqUrl.host.equals(ASSET_LOADER_DOMAIN, ignoreCase = true)) {
                    val assetResp = assetLoader.shouldInterceptRequest(reqUrl)
                        ?: return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            404,
                            "Not Found",
                            emptyMap(),
                            AdblockWebResponses.ZeroAllocationEmptyInputStream,
                        )
                    val headers = HashMap<String, String>()
                    assetResp.responseHeaders?.let { headers.putAll(it) }
                    headers["Access-Control-Allow-Origin"] = "*"
                    headers["Cache-Control"] = "public, max-age=31536000, immutable"
                    val mime = if (reqUrl.path?.endsWith(".ttf", ignoreCase = true) == true) {
                        "font/ttf"
                    } else {
                        assetResp.mimeType ?: "application/octet-stream"
                    }
                    val status = assetResp.statusCode.takeIf { it in 100..599 } ?: 200
                    val reason = assetResp.reasonPhrase?.takeIf { it.isNotBlank() } ?: "OK"
                    return WebResourceResponse(
                        mime,
                        assetResp.encoding,
                        status,
                        reason,
                        headers,
                        assetResp.data,
                    )
                }

                // Never block top-level user navigation frames here; block subresources on background I/O thread
                if (req.isForMainFrame) return null
                if (!currentOverrides.blockAdsAndTrackers) return null

                // Short-circuit non-network URIs (`data:`, `blob:`, `about:`, `javascript:`, etc.)
                // before invoking JNI so inline assets never cross FFI.
                val scheme = reqUrl.scheme
                if (!scheme.equals("https", ignoreCase = true) && !scheme.equals("http", ignoreCase = true)) {
                    return null
                }

                val requestUrl = reqUrl.toString()
                val sourceUrl = _state.value.url
                val resourceType = inferAdblockResourceType(req)

                val decision = adblockController.checkNetworkRequest(
                    requestUrl = requestUrl,
                    sourceUrl = sourceUrl,
                    resourceType = resourceType,
                    includeCookieBanners = isCookieBannerBlockingActive(),
                )
                if (!decision.matched) return null

                val nextCount = sessionBlockedCount.incrementAndGet()
                _telemetry.update {
                    it.copy(blockedTrackersInSession = maxOf(it.blockedTrackersInSession, nextCount))
                }

                // Shared response objects: no allocation for each blocked request
                return AdblockWebResponses.toWebResourceResponse(decision, resourceType)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (disposed.get()) return
                if (WebViewErrorClassifier.isInternalErrorPageUrl(url)) return

                val safeUrl = url.orEmpty()
                if (blockIfAdPopup(safeUrl)) return
                pagePrompts.onNewPage()
                val nextDomain = extractHostDomain(safeUrl)
                navigationGeneration.incrementAndGet()
                failedLoadGeneration.set(-1L)
                if (!safeUrl.equals("about:blank", ignoreCase = true)) {
                    lastRequestedUrl = safeUrl
                    val activePending = pendingHttpsUpgrade
                    if (activePending != null && !HttpsFirstPolicy.matchesPendingUpgrade(safeUrl, activePending)) {
                        clearPendingHttpsUpgrade()
                    }
                }

                // Resolve persisted (or Private RAM-only) overrides for the incoming origin,
                // falling back cleanly to defaults for unconfigured origins so prior origins
                // never bleed across navigations.
                val syncedOverrides = if (nextDomain.isNotEmpty()) {
                    applyPreNavigationOverridesForUrl(safeUrl, targetView = view ?: webView)?.overrides
                } else {
                    null
                }

                lastAppliedBottomInsetPx = -1
                hasInjectedLiveOverrides = false
                appliedDynamicThemeMode = null
                hasAppliedHiddenSelectors = false
                cancelAndResetTranslation(resetState = false)
                sessionBlockedCount.set(0L)
                _telemetry.update {
                    it.copy(
                        loadProgress = 10,
                        blockedTrackersInSession = 0L,
                    )
                }
                _state.update { prev ->
                    prev.copy(
                        url = safeUrl,
                        domain = nextDomain,
                        favicon = favicon ?: if (prev.domain == nextDomain) prev.favicon else null,
                        isLoading = true,
                        loadProgress = 10,
                        isHttps = safeUrl.startsWith("https://", ignoreCase = true),
                        blockedTrackersInSession = 0L,
                        hasUnsentFormDraft = false,
                        isReaderEligible = false,
                        pageLanguageTag = null,
                        translationStatus = PageTranslationStatus(),
                        activeMedia = null,
                        activeOverrides = syncedOverrides ?: prev.activeOverrides,
                        findInPageState = FindInPageState(),
                        isElementZapperActive = false,
                        loadError = null,
                        canGoBack = view?.canGoBack() == true,
                        canGoForward = view?.canGoForward() == true,
                    )
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                if (disposed.get()) return
                val safeUrl = url ?: view?.url.orEmpty()
                val prevUrl = _state.value.url
                val isErrorCommit = WebViewErrorClassifier.isInternalErrorPageUrl(safeUrl) ||
                    failedLoadGeneration.get() == navigationGeneration.get()
                if (!isErrorCommit && safeUrl.isNotBlank() && !safeUrl.equals("about:blank", ignoreCase = true)) {
                    lastCommittedNonErrorUrl = safeUrl
                }
                _state.update { current ->
                    if (!isErrorCommit && safeUrl.isNotBlank()) {
                        current.copy(
                            url = safeUrl,
                            domain = extractHostDomain(safeUrl),
                            isHttps = safeUrl.startsWith("https://", ignoreCase = true),
                            canGoBack = view?.canGoBack() == true,
                            canGoForward = view?.canGoForward() == true,
                        )
                    } else {
                        current.copy(
                            canGoBack = view?.canGoBack() == true,
                            canGoForward = view?.canGoForward() == true,
                        )
                    }
                }
                if (
                    !isErrorCommit &&
                    safeUrl.isNotBlank() &&
                    safeUrl != prevUrl &&
                    !isFragmentOnlyChange(prevUrl, safeUrl)
                ) {
                    _events.tryEmit(EngineSessionEvent.NavigationCommitted(url = safeUrl, isMainFrame = true))
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                if (disposed.get()) return
                val safeUrl = url.orEmpty()
                if (
                    WebViewErrorClassifier.isInternalErrorPageUrl(safeUrl) ||
                    failedLoadGeneration.get() == navigationGeneration.get()
                ) {
                    return
                }
                if (!safeUrl.equals("about:blank", ignoreCase = true)) {
                    lastCommittedNonErrorUrl = safeUrl
                    val activePending = pendingHttpsUpgrade
                    if (
                        activePending != null &&
                        (HttpsFirstPolicy.matchesPendingUpgrade(safeUrl, activePending) ||
                            safeUrl.equals(lastRequestedUrl, ignoreCase = true))
                    ) {
                        clearPendingHttpsUpgrade()
                    }
                    if (pendingHttpsUpgrade == null && !safeUrl.equals(lastFallbackUpgradedUrl, ignoreCase = true)) {
                        lastFallbackUpgradedUrl = null
                    }
                }
                pageMinScaleFactor = 0f
                _telemetry.update { it.copy(currentScaleFactor = 1f, minScaleFactor = 1f) }
                if (_state.value.isElementZapperActive) {
                    _state.update { it.copy(isElementZapperActive = false) }
                }
                applyLiveOverridesJs(view, safeUrl)
                applyHiddenSelectorsForPage(view, safeUrl, onlyIfNonEmpty = true)
                if (bottomChromeInsetPx > 0) {
                    applyBottomChromeInsetJs(view, bottomChromeInsetPx)
                }
                // Fallback cosmetic, cookie banner & GPC injection if DocumentStartJavaScript was unavailable on older WebView APK
                if (!pool.isFeatureSupportedCached(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    if (gpcEnabled) {
                        view?.evaluateJavascript(ElementZapperScripts.GLOBAL_PRIVACY_CONTROL_JS, null)
                    }
                    if (zoomOnEveryPage) {
                        view?.evaluateJavascript(FOCAL_ZOOM_ON_EVERY_PAGE_JS, null)
                    }
                    if (isCookieBannerBlockingActive() && safeUrl.isNotBlank() && !safeUrl.equals("about:blank", ignoreCase = true)) {
                        view?.evaluateJavascript(CookieBannerRemoverScripts.RUN_COOKIE_BANNER_ONCE_JS, null)
                    }
                    if (currentOverrides.blockAdsAndTrackers && safeUrl.isNotBlank()) {
                        val currentGen = adblockController.filterRulesGeneration.value
                        if (lastObservedRulesGeneration.getAndSet(currentGen) != currentGen) {
                            cosmeticCssCache.evictAll()
                        }
                        val includeCookieBanners = isCookieBannerBlockingActive()
                        val parsedUri = runCatching { Uri.parse(safeUrl) }.getOrNull()
                        val baseKey = if (parsedUri?.scheme != null && parsedUri.host != null) {
                            "${parsedUri.scheme?.lowercase(Locale.ROOT)}://${parsedUri.host?.lowercase(Locale.ROOT)}"
                        } else {
                            safeUrl
                        }
                        val cacheKey = "$baseKey|cb=${if (includeCookieBanners) 1 else 0}"
                        val cachedCss = cosmeticCssCache.get(cacheKey)
                        if (cachedCss != null) {
                            if (cachedCss.isNotBlank()) {
                                injectCssRuleBlock(view, "focal-cosmetic-fallback", cachedCss)
                            }
                        } else {
                            sessionScope.launch(Dispatchers.Default) {
                                val css = adblockController.cosmeticCssForUrl(
                                    url = safeUrl,
                                    includeCookieBanners = includeCookieBanners,
                                )
                                val engineReady =
                                    (adblockController as? NativeAdblockController)?.isNativeEngineActive
                                        ?: true
                                if (engineReady || css.isNotEmpty()) {
                                    cosmeticCssCache.put(cacheKey, css)
                                }
                                if (css.isNotBlank() && !disposed.get()) {
                                    runOnMain {
                                        if (!disposed.get()) {
                                            injectCssRuleBlock(view, "focal-cosmetic-fallback", css)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                _events.tryEmit(EngineSessionEvent.NavigationCommitted(url = safeUrl, isMainFrame = true))
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (disposed.get()) return
                val safeUrl = url ?: view?.url.orEmpty()
                val viewUrl = view?.url
                if (
                    WebViewErrorClassifier.isInternalErrorPageUrl(safeUrl) ||
                    (viewUrl != null && WebViewErrorClassifier.isInternalErrorPageUrl(viewUrl)) ||
                    failedLoadGeneration.get() == navigationGeneration.get()
                ) {
                    return
                }
                failedLoadGeneration.set(-1L)
                uaRedispatchGuard.reset()
                if (!safeUrl.equals("about:blank", ignoreCase = true)) {
                    lastCommittedNonErrorUrl = safeUrl
                    val activePending = pendingHttpsUpgrade
                    if (
                        activePending != null &&
                        (HttpsFirstPolicy.matchesPendingUpgrade(safeUrl, activePending) ||
                            safeUrl.equals(lastRequestedUrl, ignoreCase = true))
                    ) {
                        clearPendingHttpsUpgrade()
                    }
                    if (pendingHttpsUpgrade == null && !safeUrl.equals(lastFallbackUpgradedUrl, ignoreCase = true)) {
                        lastFallbackUpgradedUrl = null
                    }
                }
                val totalBlocked = sessionBlockedCount.get()
                applyLiveOverridesJs(view, safeUrl)
                applyHiddenSelectorsForPage(view, safeUrl, onlyIfNonEmpty = !hasAppliedHiddenSelectors)
                val insetPx = bottomChromeInsetPx
                if (insetPx > 0 || lastAppliedBottomInsetPx > 0) {
                    applyBottomChromeInsetJs(view, insetPx)
                }
                lastAppliedBottomInsetPx = insetPx
                _telemetry.update {
                    it.copy(
                        loadProgress = 100,
                        blockedTrackersInSession = maxOf(it.blockedTrackersInSession, totalBlocked),
                    )
                }
                val resolvedTitle = view?.title
                    ?.trim()
                    ?.takeIf { t ->
                        t.isNotBlank() &&
                            !t.equals("Webpage not available", ignoreCase = true) &&
                            !WebViewErrorClassifier.isInternalErrorPageUrl(t)
                    }
                _state.update {
                    it.copy(
                        url = safeUrl,
                        domain = extractHostDomain(safeUrl),
                        title = resolvedTitle ?: it.title,
                        isLoading = false,
                        loadProgress = 100,
                        blockedTrackersInSession = totalBlocked,
                        loadError = null,
                        canGoBack = view?.canGoBack() == true,
                        canGoForward = view?.canGoForward() == true,
                    )
                }
                _events.tryEmit(EngineSessionEvent.PageLoaded(url = safeUrl))
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (disposed.get() || request == null || error == null) return
                if (!request.isForMainFrame) return

                val gen = navigationGeneration.get()
                if (lastUserCancelledGeneration.get() == gen) return

                val failingUrl = request.url?.toString()?.takeIf {
                    it.isNotBlank() && !WebViewErrorClassifier.isInternalErrorPageUrl(it)
                } ?: lastRequestedUrl.takeIf {
                    it.isNotBlank() && !WebViewErrorClassifier.isInternalErrorPageUrl(it)
                } ?: _state.value.url.takeIf {
                    it.isNotBlank() && !WebViewErrorClassifier.isInternalErrorPageUrl(it)
                } ?: return

                val description = error.description?.toString()
                val activePending = pendingHttpsUpgrade
                if (
                    activePending == null &&
                    lastFallbackUpgradedUrl != null &&
                    failingUrl.equals(lastFallbackUpgradedUrl, ignoreCase = true) &&
                    lastRequestedUrl.startsWith("http://", ignoreCase = true)
                ) {
                    return
                }

                val classified = WebViewErrorClassifier.classifyMainFrameErrorOrNull(
                    url = failingUrl,
                    errorCode = error.errorCode,
                    description = description,
                    method = request.method,
                    navigationGeneration = gen,
                    nowEpochMs = System.currentTimeMillis(),
                ) ?: return

                if (activePending != null && HttpsFirstPolicy.matchesPendingUpgrade(failingUrl, activePending)) {
                    if (HttpsFirstPolicy.shouldFallbackOnError(error.errorCode, description, classified.kind)) {
                        fallbackPendingHttpsUpgradeToHttp(activePending, extraHostUrl = failingUrl)
                        return
                    }
                    // Clear pending on non-fallback errors (e.g., OFFLINE, DNS_FAILURE, ERR_NETWORK_CHANGED)
                    // without caching HTTP-only so the 3 s watchdog never fires over the error canvas.
                    clearPendingHttpsUpgrade()
                }

                failedLoadGeneration.set(gen)
                uaRedispatchGuard.reset()
                val domain = classified.domain.ifBlank { extractHostDomain(failingUrl) }
                _telemetry.update { it.copy(loadProgress = 100) }
                _state.update { prev ->
                    prev.copy(
                        url = failingUrl,
                        domain = domain,
                        isHttps = failingUrl.startsWith("https://", ignoreCase = true),
                        isLoading = false,
                        loadProgress = 100,
                        loadError = classified,
                        canGoBack = view?.canGoBack() == true,
                        canGoForward = view?.canGoForward() == true,
                    )
                }
                _events.tryEmit(EngineSessionEvent.MainFrameLoadFailed(classified))
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?,
            ) {
                // Fail-closed: NEVER proceed past TLS/SSL certificate validation failures.
                runCatching { handler?.cancel() }
                if (disposed.get() || error == null) return

                val failingUrl = error.url?.trim().orEmpty()
                if (failingUrl.isEmpty() || WebViewErrorClassifier.isInternalErrorPageUrl(failingUrl)) return

                val gen = navigationGeneration.get()
                if (lastUserCancelledGeneration.get() == gen) return

                val activePending = pendingHttpsUpgrade
                if (activePending != null && HttpsFirstPolicy.matchesPendingUpgrade(failingUrl, activePending)) {
                    fallbackPendingHttpsUpgradeToHttp(activePending, extraHostUrl = failingUrl)
                    return
                }

                // Only show a full-page SSL error if the certificate belongs to the current
                // main-frame navigation target (never blank a page over a third-party tracker SSL error).
                val currentMainUrl = lastRequestedUrl
                    .ifBlank { _state.value.url }
                    .ifBlank { view?.url.orEmpty() }
                if (!isMatchingMainFrameSslUrl(failingUrl, currentMainUrl)) return

                val classified = WebViewErrorClassifier.classifySslError(
                    url = failingUrl,
                    primaryError = error.primaryError,
                    navigationGeneration = gen,
                    nowEpochMs = System.currentTimeMillis(),
                )
                failedLoadGeneration.set(gen)
                uaRedispatchGuard.reset()
                val domain = classified.domain.ifBlank { extractHostDomain(failingUrl) }
                _telemetry.update { it.copy(loadProgress = 100) }
                _state.update { prev ->
                    prev.copy(
                        url = failingUrl,
                        domain = domain,
                        isHttps = failingUrl.startsWith("https://", ignoreCase = true),
                        isLoading = false,
                        loadProgress = 100,
                        loadError = classified,
                        canGoBack = view?.canGoBack() == true,
                        canGoForward = view?.canGoForward() == true,
                    )
                }
                _events.tryEmit(EngineSessionEvent.MainFrameLoadFailed(classified))
            }

            // Note: onReceivedHttpError is intentionally NOT overridden to set `loadError`, because
            // HTTP 4xx/5xx responses (GitHub 404, login 401/403, Cloudflare 503 challenges) carry
            // full server-rendered HTML that must remain visible to the user and never auto-reload.

            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?,
            ) {
                val auth = handler ?: return
                val serverHost = host.orEmpty()
                val requestedUrl = lastRequestedUrl.ifBlank { _state.value.url }
                val shown = !disposed.get() && serverHost.isNotBlank() && pagePrompts.offerAuthentication(
                    source = serverHost,
                    realm = realm.orEmpty(),
                    isSecure = requestedUrl.startsWith("https://", ignoreCase = true),
                    onCredentials = { user, password -> auth.proceed(user, password) },
                    onCancel = { auth.cancel() },
                )
                if (!shown) auth.cancel()
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                if (disposed.get()) return true
                rendererGone = true
                clearPendingHttpsUpgrade()
                uaRedispatchGuard.reset()
                val didCrash = detail?.didCrash() == true
                val lastUrl = lastCommittedNonErrorUrl
                    .ifBlank { lastRequestedUrl }
                    .ifBlank { _state.value.url }
                    .takeUnless { WebViewErrorClassifier.isInternalErrorPageUrl(it) }
                    .orEmpty()
                val gen = navigationGeneration.get()
                val classified = WebViewErrorClassifier.classifyRendererGone(
                    url = lastUrl,
                    didCrash = didCrash,
                    navigationGeneration = gen,
                    nowEpochMs = System.currentTimeMillis(),
                )
                failedLoadGeneration.set(gen)
                _telemetry.update { it.copy(loadProgress = 100) }
                _state.update { prev ->
                    prev.copy(
                        url = lastUrl.ifBlank { prev.url },
                        domain = classified.domain.ifBlank { prev.domain },
                        isLoading = false,
                        loadProgress = 100,
                        activeMedia = null,
                        loadError = classified,
                    )
                }
                _events.tryEmit(
                    EngineSessionEvent.RenderProcessGone(
                        didCrash = didCrash,
                        lastUrl = lastUrl,
                    ),
                )
                // Always return true so renderer crashes or LMKD kills never crash the Focal host process.
                return true
            }

            override fun onScaleChanged(view: WebView?, oldScale: Float, newScale: Float) {
                if (disposed.get()) return
                val baseScale = view?.resources?.displayMetrics?.density ?: 1f
                val normalized = (newScale / baseScale.coerceAtLeast(0.5f)).coerceAtLeast(0.15f)
                val prevMin = pageMinScaleFactor
                val nextMin = if (prevMin <= 0f) normalized else minOf(prevMin, normalized)
                pageMinScaleFactor = nextMin
                _telemetry.update { it.copy(currentScaleFactor = normalized, minScaleFactor = nextMin) }
            }
        }

        view.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap = DefaultVideoPoster.provide()

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (disposed.get()) return
                if (failedLoadGeneration.get() == navigationGeneration.get()) return
                _telemetry.update { it.copy(loadProgress = newProgress) }
                val loading = newProgress < 100
                if (_state.value.isLoading != loading) {
                    _state.update {
                        it.copy(
                            isLoading = loading,
                            loadProgress = if (loading) 10 else 100,
                            blockedTrackersInSession = sessionBlockedCount.get(),
                        )
                    }
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (disposed.get()) return
                if (failedLoadGeneration.get() == navigationGeneration.get()) return
                val currentViewUrl = view?.url
                if (currentViewUrl != null && WebViewErrorClassifier.isInternalErrorPageUrl(currentViewUrl)) {
                    return
                }
                val safeTitle = title?.trim().orEmpty()
                if (
                    safeTitle.isEmpty() ||
                    safeTitle.equals("Webpage not available", ignoreCase = true) ||
                    WebViewErrorClassifier.isInternalErrorPageUrl(safeTitle)
                ) {
                    return
                }
                _state.update { it.copy(title = safeTitle) }
            }

            override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                if (disposed.get()) return
                if (failedLoadGeneration.get() == navigationGeneration.get()) return
                if (icon != null && !icon.isRecycled && icon.width > 0 && icon.height > 0) {
                    val safeCopy = runCatching { icon.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: icon
                    _state.update { it.copy(favicon = safeCopy) }
                    val currentUrl = view?.url ?: _state.value.url
                    if (!WebViewErrorClassifier.isInternalErrorPageUrl(currentUrl)) {
                        FaviconCache.onLiveIconReceived(
                            urlOrDomain = currentUrl,
                            bitmap = safeCopy,
                            appContext = appContext,
                            isPrivate = isPrivate,
                        )
                    }
                }
            }

            override fun onReceivedTouchIconUrl(view: WebView?, url: String?, precomposed: Boolean) {
                if (disposed.get()) return
                if (!url.isNullOrBlank()) {
                    val currentUrl = view?.url ?: _state.value.url
                    if (!WebViewErrorClassifier.isInternalErrorPageUrl(currentUrl)) {
                        FaviconCache.prefetchExplicitIconUrl(
                            pageUrlOrDomain = currentUrl,
                            iconUrl = url,
                            appContext = appContext,
                            isPrivate = isPrivate,
                        )
                    }
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                val callback = filePathCallback ?: return false
                cancelPendingFileChooser()
                if (disposed.get()) return false

                val mimeTypes = fileChooserParams?.acceptTypes
                    ?.mapNotNull { it?.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.distinct()
                    .orEmpty()
                val allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE

                pendingFileChooserCallback = callback
                val completed = AtomicBoolean(false)
                val onResult: (List<Uri>?) -> Unit = { uris ->
                    if (completed.compareAndSet(false, true)) {
                        runOnMain {
                            if (pendingFileChooserCallback === callback) {
                                pendingFileChooserCallback = null
                                val payload = uris?.takeIf { it.isNotEmpty() }?.toTypedArray()
                                runCatching { callback.onReceiveValue(payload) }
                            }
                        }
                    }
                }

                val emitted = _events.subscriptionCount.value > 0 && _events.tryEmit(
                    EngineSessionEvent.FileChooserRequested(
                        mimeTypes = mimeTypes,
                        allowMultiple = allowMultiple,
                        onResult = onResult,
                    ),
                )
                if (!emitted) {
                    if (pendingFileChooserCallback === callback) {
                        pendingFileChooserCallback = null
                    }
                    return false
                }
                return true
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                val host = uiHost
                if (view == null || callback == null || host == null || disposed.get() || fullscreenCallback != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                fullscreenCallback = callback
                host.onEnterFullscreen(view) { runOnMain { exitFullscreen() } }
                readFullscreenShape(callback, attemptsLeft = FULLSCREEN_SHAPE_ATTEMPTS)
            }

            /** The page sets `fullscreenElement` a moment after this callback, so ask a few times. */
            private fun readFullscreenShape(callback: CustomViewCallback, attemptsLeft: Int) {
                if (disposed.get() || fullscreenCallback !== callback) return
                webView.evaluateJavascript(FOCAL_FULLSCREEN_SIZE_JS) { raw ->
                    if (fullscreenCallback !== callback) return@evaluateJavascript
                    val size = parseFullscreenVideoSize(raw)
                    if (size != null) {
                        uiHost?.onFullscreenVideoSize(size.first, size.second)
                    } else if (attemptsLeft > 1) {
                        mainHandler.postDelayed(
                            { readFullscreenShape(callback, attemptsLeft - 1) },
                            FULLSCREEN_SHAPE_RETRY_MS,
                        )
                    }
                }
            }

            override fun onHideCustomView() = exitFullscreen()

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean =
                offerDialog(url, PagePromptRequest.JavaScriptDialog.Kind.ALERT, message, result)

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean =
                offerDialog(url, PagePromptRequest.JavaScriptDialog.Kind.CONFIRM, message, result)

            override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                // A tab nobody can see must not block its own navigation.
                if (uiHost == null) {
                    if (result == null) return false
                    result.confirm()
                    return true
                }
                return offerDialog(url, PagePromptRequest.JavaScriptDialog.Kind.BEFORE_UNLOAD, message, result)
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?,
            ): Boolean {
                val answer = result ?: return false
                val shown = !disposed.get() && pagePrompts.offerDialog(
                    source = dialogSource(url),
                    kind = PagePromptRequest.JavaScriptDialog.Kind.PROMPT,
                    message = message.orEmpty(),
                    defaultValue = defaultValue.orEmpty(),
                ) { confirmed, text ->
                    if (confirmed) answer.confirm(text.orEmpty()) else answer.cancel()
                }
                if (!shown) answer.cancel()
                return true
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean = openPopupWindow(view, isUserGesture, resultMsg)

            override fun onCloseWindow(window: WebView?) {
                if (disposed.get()) return
                _events.tryEmit(EngineSessionEvent.CloseWindowRequested)
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                val req = request ?: return
                if (disposed.get()) {
                    runCatching { req.deny() }
                    return
                }
                val resources = req.resources ?: emptyArray()
                if (resources.isEmpty()) {
                    runCatching { req.deny() }
                    return
                }
                val trustedOrigin = normalizeTrustedPermissionOrigin(req.origin?.toString())
                if (trustedOrigin == null) {
                    runCatching { req.deny() }
                    return
                }
                val labels = resources.map { resource ->
                    when (resource) {
                        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> "Camera"
                        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> "Microphone"
                        PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> "Protected Media"
                        PermissionRequest.RESOURCE_MIDI_SYSEX -> "MIDI"
                        else -> resource
                    }
                }.distinct()
                val decided = AtomicBoolean(false)
                val emitted = _events.subscriptionCount.value > 0 && _events.tryEmit(
                    EngineSessionEvent.SitePermissionRequested(
                        origin = trustedOrigin,
                        resources = labels,
                        onDecision = { granted ->
                            if (decided.compareAndSet(false, true)) {
                                runOnMain {
                                    if (disposed.get()) {
                                        runCatching { req.deny() }
                                    } else {
                                        runCatching {
                                            if (granted) req.grant(resources) else req.deny()
                                        }
                                    }
                                }
                            }
                        },
                    ),
                )
                if (!emitted && decided.compareAndSet(false, true)) {
                    runCatching { req.deny() }
                }
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?,
            ) {
                val cb = callback ?: return
                val rawOrigin = origin.orEmpty()
                val trustedOrigin = normalizeTrustedPermissionOrigin(origin)
                if (disposed.get() || trustedOrigin == null) {
                    runCatching { cb.invoke(rawOrigin, false, false) }
                    return
                }
                val decided = AtomicBoolean(false)
                val emitted = _events.subscriptionCount.value > 0 && _events.tryEmit(
                    EngineSessionEvent.SitePermissionRequested(
                        origin = trustedOrigin,
                        resources = listOf("Location"),
                        onDecision = { granted ->
                            if (decided.compareAndSet(false, true)) {
                                runOnMain {
                                    val allow = granted && !disposed.get()
                                    runCatching { cb.invoke(rawOrigin, allow, false) }
                                }
                            }
                        },
                    ),
                )
                if (!emitted && decided.compareAndSet(false, true)) {
                    runCatching { cb.invoke(rawOrigin, false, false) }
                }
            }
        }
    }

    private fun dialogSource(url: String?): String =
        extractHostDomain(url.orEmpty()).ifBlank { _state.value.domain }

    private fun offerDialog(
        url: String?,
        kind: PagePromptRequest.JavaScriptDialog.Kind,
        message: String?,
        result: JsResult?,
    ): Boolean {
        val answer = result ?: return false
        val shown = !disposed.get() && pagePrompts.offerDialog(
            source = dialogSource(url),
            kind = kind,
            message = message.orEmpty(),
            defaultValue = "",
        ) { confirmed, _ ->
            if (confirmed) answer.confirm() else answer.cancel()
        }
        if (!shown) answer.cancel()
        return true
    }

    private fun exitFullscreen() {
        val callback = fullscreenCallback ?: return
        fullscreenCallback = null
        uiHost?.onExitFullscreen()
        runCatching { callback.onCustomViewHidden() }
    }

    /**
     * Opens a `target="_blank"` link or a tap-driven `window.open()` as a real window, so the page
     * keeps its `opener` and Back returns to it. Windows opened without a tap are refused.
     */
    private fun openPopupWindow(view: WebView?, isUserGesture: Boolean, resultMsg: Message?): Boolean {
        val handler = popupWindowHandler ?: return false
        val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
        if (disposed.get() || !isUserGesture) return false
        val openerUrl = _state.value.url
        val linkUrl = runCatching { view?.hitTestResult }.getOrNull()
            ?.takeIf { it.type == WebView.HitTestResult.SRC_ANCHOR_TYPE }
            ?.extra
            ?.trim()
            .orEmpty()
        if (linkUrl.isNotEmpty() && !isBlockedExternalScheme(linkUrl)) {
            val openedInApp = externalAppNavigationInterceptor?.invoke(
                ExternalAppNavigationRequest(
                    url = linkUrl,
                    currentUrl = openerUrl,
                    isCustomScheme = !isAllowedNavigationUrl(linkUrl),
                    hasUserGesture = true,
                    isRedirect = false,
                ),
            ) == true
            if (openedInApp) return false
        }
        val popup = popupSessionFactory?.invoke() ?: return false
        if (linkUrl.isNotEmpty()) {
            // A visible link names its target, so it opens at once.
            handler(popup)
        } else {
            // A script can hide an ad behind any tap. Show the window once its first address is
            // known, or after a short wait for windows the page fills in itself.
            popup.uncheckedPopupOpenerUrl = openerUrl
            val adopted = AtomicBoolean(false)
            val adopt = Runnable {
                if (adopted.compareAndSet(false, true) && !popup.isDisposed) handler(popup)
            }
            popup.onPopupChecked = { isAd ->
                if (!isAd) {
                    mainHandler.post(adopt)
                } else {
                    if (!disposed.get()) {
                        _events.tryEmit(EngineSessionEvent.PopupBlocked(extractHostDomain(openerUrl)))
                    }
                    if (adopted.compareAndSet(false, true)) {
                        mainHandler.post { popup.dispose() }
                    } else {
                        popup._events.tryEmit(EngineSessionEvent.CloseWindowRequested)
                    }
                }
            }
            mainHandler.postDelayed(adopt, POPUP_ADOPT_FALLBACK_MS)
        }
        if (popup.isDisposed) return false
        transport.webView = popup.webView
        resultMsg.sendToTarget()
        return true
    }

    /** Stops this window when the first address a script sends it to is on the ad block lists. */
    private fun blockIfAdPopup(targetUrl: String): Boolean {
        val openerUrl = uncheckedPopupOpenerUrl ?: return false
        if (!targetUrl.startsWith("http://", ignoreCase = true) && !targetUrl.startsWith("https://", ignoreCase = true)) {
            return false
        }
        uncheckedPopupOpenerUrl = null
        val isAd = resolveOverridesForUrl(openerUrl)?.blockAdsAndTrackers != false &&
            adblockController.checkNetworkRequest(
                requestUrl = targetUrl,
                sourceUrl = openerUrl,
                resourceType = "subdocument",
                includeCookieBanners = false,
            ).matched
        if (isAd) runCatching { webView.stopLoading() }
        val onChecked = onPopupChecked
        onPopupChecked = null
        onChecked?.invoke(isAd)
        return isAd
    }

    override fun setUiHost(host: EngineSessionUiHost?) {
        runOnMain {
            if (uiHost === host) return@runOnMain
            exitFullscreen()
            uiHost = host.takeUnless { disposed.get() }
            uiHost?.let(pagePrompts::attach) ?: pagePrompts.detach()
        }
    }

    private fun emitDownload(request: EngineSessionEvent.DownloadRequested) {
        _events.tryEmit(request)
        pendingDownloads.trySend(request)
    }

    override fun whenReadyToDraw(onReady: () -> Unit) {
        runOnMain {
            if (disposed.get()) return@runOnMain onReady()
            webView.postVisualStateCallback(
                0L,
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) = onReady()
                },
            )
        }
    }

    override fun setPopupWindowHandler(handler: ((popup: EngineSession) -> Unit)?) {
        runOnMain {
            if (disposed.get()) return@runOnMain
            popupWindowHandler = handler
            // Without a handler WebView must keep opening such links in this tab.
            webView.settings.setSupportMultipleWindows(handler != null && popupSessionFactory != null)
        }
    }

    private fun isMatchingMainFrameSslUrl(sslUrl: String, candidateMainUrl: String): Boolean {
        if (sslUrl.isBlank() || candidateMainUrl.isBlank()) return false
        if (sslUrl.equals(candidateMainUrl, ignoreCase = true)) return true
        val a = runCatching { Uri.parse(sslUrl) }.getOrNull() ?: return false
        val b = runCatching { Uri.parse(candidateMainUrl) }.getOrNull() ?: return false
        val schemeA = a.scheme?.lowercase(Locale.ROOT) ?: return false
        val schemeB = b.scheme?.lowercase(Locale.ROOT) ?: return false
        val hostA = a.host?.lowercase(Locale.ROOT) ?: return false
        val hostB = b.host?.lowercase(Locale.ROOT) ?: return false
        if (schemeA != schemeB || hostA != hostB || a.port != b.port) return false
        val pathA = a.path.orEmpty().ifEmpty { "/" }
        val pathB = b.path.orEmpty().ifEmpty { "/" }
        return pathA == pathB || _state.value.isLoading
    }

    override fun loadUrl(url: String, headers: Map<String, String>) {
        loadUrlInternal(
            rawUrl = url,
            headers = headers,
            allowHttpsUpgrade = true,
            skipHistorySnapshot = false,
            resetUaRedispatchGuard = true,
        )
    }

    private fun loadUrlInternal(
        rawUrl: String,
        headers: Map<String, String>,
        allowHttpsUpgrade: Boolean,
        skipHistorySnapshot: Boolean,
        resetUaRedispatchGuard: Boolean = true,
    ) {
        if (!isAllowedNavigationUrl(rawUrl) || disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            if (resetUaRedispatchGuard) {
                uaRedispatchGuard.reset()
            }
            clearPendingHttpsUpgrade()
            if (allowHttpsUpgrade) {
                lastFallbackUpgradedUrl = null
            }
            val initialApplied = applyPreNavigationOverridesForUrl(rawUrl, targetView = webView)
            val deamped = if (currentOverrides.blockAdsAndTrackers && deAmpEnabled) {
                maybeDeAmpUrlLoopSafe(rawUrl) ?: rawUrl
            } else {
                rawUrl
            }
            val cleaned = if (currentOverrides.blockAdsAndTrackers) {
                adblockController.cleanTrackingUrl(deamped).cleanUrl
            } else {
                deamped
            }
            if (!isAllowedNavigationUrl(cleaned)) return@runOnMain
            val isBlankTarget = cleaned.equals("about:blank", ignoreCase = true)
            val upgrade = if (allowHttpsUpgrade && httpsFirstEnabled && !isBlankTarget) {
                HttpsFirstPolicy.tryBuildUpgrade(cleaned)?.takeUnless { candidate ->
                    httpOnlyHostCache.isHttpOnly(candidate.hostKey)
                }?.copy(headers = headers)
            } else {
                null
            }
            val targetUrl = upgrade?.upgradedHttpsUrl ?: cleaned
            if (!isBlankTarget) {
                val finalOrigin = OriginKeyNormalizer.normalizeFromUrl(targetUrl)
                if (finalOrigin.isNotEmpty() && finalOrigin != initialApplied?.overrides?.origin) {
                    applyPreNavigationOverridesForUrl(targetUrl, targetView = webView)
                }
                navigationGeneration.incrementAndGet()
                failedLoadGeneration.set(-1L)
                lastRequestedUrl = targetUrl
                if (!skipHistorySnapshot) {
                    captureHistorySnapshotAsyncIfNotRecent()
                }
                historyFrames.clearForward()
                cancelAndResetTranslation(resetState = false)
                if (upgrade != null) {
                    pendingHttpsUpgrade = upgrade
                    scheduleHttpsUpgradeTimeout(upgrade)
                }
                _telemetry.update { it.copy(loadProgress = 8) }
                _state.update {
                    it.copy(
                        url = targetUrl,
                        domain = extractHostDomain(targetUrl),
                        isLoading = true,
                        loadProgress = 8,
                        isHttps = targetUrl.startsWith("https://", ignoreCase = true),
                        pageLanguageTag = null,
                        translationStatus = PageTranslationStatus(),
                        findInPageState = FindInPageState(),
                        isElementZapperActive = false,
                        loadError = null,
                    )
                }
            }
            val mergedHeaders = if (gpcEnabled && !isBlankTarget) {
                val hasGpc = headers.keys.any { it.equals("Sec-GPC", ignoreCase = true) }
                if (hasGpc) headers else headers + ("Sec-GPC" to "1")
            } else {
                headers
            }
            if (mergedHeaders.isEmpty()) {
                webView.loadUrl(targetUrl)
            } else {
                webView.loadUrl(targetUrl, mergedHeaders)
            }
        }
    }

    private fun clearPendingHttpsUpgrade() {
        pendingHttpsUpgrade = null
        httpsUpgradeTimeoutJob?.cancel()
        httpsUpgradeTimeoutJob = null
    }

    private fun scheduleHttpsUpgradeTimeout(pending: HttpsFirstPolicy.PendingUpgrade) {
        httpsUpgradeTimeoutJob?.cancel()
        httpsUpgradeTimeoutJob = sessionScope.launch {
            delay(HttpsFirstPolicy.FALLBACK_TIMEOUT_MS)
            if (!disposed.get() && pendingHttpsUpgrade === pending) {
                fallbackPendingHttpsUpgradeToHttp(pending, extraHostUrl = null)
            }
        }
    }

    private fun fallbackPendingHttpsUpgradeToHttp(
        pending: HttpsFirstPolicy.PendingUpgrade,
        extraHostUrl: String?,
    ) {
        runOnMain {
            if (disposed.get() || pendingHttpsUpgrade !== pending) return@runOnMain
            clearPendingHttpsUpgrade()
            lastFallbackUpgradedUrl = pending.upgradedHttpsUrl
            httpOnlyHostCache.markHttpOnly(pending.hostKey)
            val extraHost = HttpsFirstPolicy.normalizeHostKeyFromUrl(extraHostUrl)
            if (extraHost.isNotEmpty() && extraHost != pending.hostKey) {
                httpOnlyHostCache.markHttpOnly(extraHost)
            }
            runCatching { webView.stopLoading() }
            loadUrlInternal(
                rawUrl = pending.originalHttpUrl,
                headers = pending.headers,
                allowHttpsUpgrade = false,
                skipHistorySnapshot = true,
                resetUaRedispatchGuard = false,
            )
        }
    }

    override fun reload() = runOnMain {
        if (disposed.get()) return@runOnMain
        clearPendingHttpsUpgrade()
        if (_state.value.loadError != null) {
            retryFailedLoad(expectedGeneration = null)
            return@runOnMain
        }
        uaRedispatchGuard.reset()
        navigationGeneration.incrementAndGet()
        failedLoadGeneration.set(-1L)
        cancelAndResetTranslation(resetState = true)
        _state.update { it.copy(loadError = null) }
        val currentViewUrl = webView.url
        val fallbackUrl = lastRequestedUrl.ifBlank { _state.value.url }
        val useFallbackLoad = (WebViewErrorClassifier.isInternalErrorPageUrl(currentViewUrl) ||
            currentViewUrl.equals("about:blank", ignoreCase = true)) &&
            isAllowedNavigationUrl(fallbackUrl) &&
            !fallbackUrl.equals("about:blank", ignoreCase = true)
        val effectiveTargetUrl = if (useFallbackLoad) {
            fallbackUrl
        } else {
            currentViewUrl?.takeIf { it.isNotBlank() } ?: fallbackUrl
        }
        applyPreNavigationOverridesForUrl(effectiveTargetUrl, targetView = webView)
        if (useFallbackLoad) {
            val headers = if (gpcEnabled) mapOf("Sec-GPC" to "1") else emptyMap()
            if (headers.isEmpty()) {
                webView.loadUrl(fallbackUrl)
            } else {
                webView.loadUrl(fallbackUrl, headers)
            }
        } else {
            webView.reload()
        }
    }

    override fun retryFailedLoad(expectedGeneration: Long?): Boolean {
        if (disposed.get()) return false
        clearPendingHttpsUpgrade()
        val err = _state.value.loadError ?: return false
        if (expectedGeneration != null && err.navigationGeneration != expectedGeneration) {
            return false
        }
        val targetUrl = err.url
        if (!isAllowedNavigationUrl(targetUrl) || targetUrl.equals("about:blank", ignoreCase = true)) {
            return false
        }

        val nextGen = navigationGeneration.incrementAndGet()
        failedLoadGeneration.set(-1L)
        lastRequestedUrl = targetUrl
        _telemetry.update { it.copy(loadProgress = 8) }
        _state.update {
            it.copy(
                url = targetUrl,
                domain = extractHostDomain(targetUrl),
                isLoading = true,
                loadProgress = 8,
                isHttps = targetUrl.startsWith("https://", ignoreCase = true),
                loadError = null,
            )
        }

        runOnMain {
            if (disposed.get() || navigationGeneration.get() != nextGen) return@runOnMain
            uaRedispatchGuard.reset()
            applyPreNavigationOverridesForUrl(targetUrl, targetView = webView)
            cancelAndResetTranslation(resetState = false)
            // Load err.url directly WITHOUT calling webView.reload() so first-load failures or
            // chrome-error:// commits reload the target URL instead of about:blank / chrome-error://,
            // and do NOT mutate historyFrames.
            val headers = if (gpcEnabled) mapOf("Sec-GPC" to "1") else emptyMap()
            runCatching {
                if (headers.isEmpty()) {
                    webView.loadUrl(targetUrl)
                } else {
                    webView.loadUrl(targetUrl, headers)
                }
            }
        }
        return true
    }

    override fun stopLoading() {
        clearPendingHttpsUpgrade()
        lastUserCancelledGeneration.set(navigationGeneration.get())
        runOnMain {
            uaRedispatchGuard.reset()
            if (!disposed.get()) webView.stopLoading()
        }
    }

    private fun peekBackForwardTargetUrl(step: Int): String? {
        val list = runCatching { webView.copyBackForwardList() }.getOrNull() ?: return null
        val targetIndex = list.currentIndex + step
        if (targetIndex !in 0 until list.size) return null
        val item = runCatching { list.getItemAtIndex(targetIndex) }.getOrNull() ?: return null
        return resolveBackForwardTargetUrl(url = item.url, originalUrl = item.originalUrl)
    }

    override fun goBack(): Boolean {
        if (disposed.get()) return false
        return if (webView.canGoBack()) {
            clearPendingHttpsUpgrade()
            uaRedispatchGuard.reset()
            peekBackForwardTargetUrl(step = -1)?.let { targetUrl ->
                applyPreNavigationOverridesForUrl(targetUrl, targetView = webView)
            }
            navigationGeneration.incrementAndGet()
            failedLoadGeneration.set(-1L)
            _state.update { it.copy(loadError = null) }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (_state.value.isElementZapperActive) {
                    setElementZapperActive(false)
                }
            }
            historyFrames.popBack()
            webView.goBack()
            true
        } else {
            false
        }
    }

    override fun goForward(): Boolean {
        if (disposed.get()) return false
        return if (webView.canGoForward()) {
            clearPendingHttpsUpgrade()
            uaRedispatchGuard.reset()
            peekBackForwardTargetUrl(step = +1)?.let { targetUrl ->
                applyPreNavigationOverridesForUrl(targetUrl, targetView = webView)
            }
            navigationGeneration.incrementAndGet()
            failedLoadGeneration.set(-1L)
            _state.update { it.copy(loadError = null) }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (_state.value.isElementZapperActive) {
                    setElementZapperActive(false)
                }
                captureHistorySnapshotAsyncIfNotRecent(pushToForward = false)
            }
            historyFrames.popForward()
            webView.goForward()
            true
        } else {
            false
        }
    }

    override fun getNavigationHistory(): List<NavigationHistoryItem> {
        if (disposed.get() || Looper.myLooper() != Looper.getMainLooper()) return emptyList()
        val list = runCatching { webView.copyBackForwardList() }.getOrNull() ?: return emptyList()
        return (0 until list.size).mapNotNull { index ->
            val item = list.getItemAtIndex(index) ?: return@mapNotNull null
            val url = resolveBackForwardTargetUrl(url = item.url, originalUrl = item.originalUrl)
                ?: return@mapNotNull null
            NavigationHistoryItem(
                offset = index - list.currentIndex,
                title = item.title?.trim().orEmpty().ifBlank { extractHostDomain(url).ifBlank { url } },
                url = url,
            )
        }
    }

    override fun goToHistoryOffset(offset: Int): Boolean {
        if (offset == -1) return goBack()
        if (offset == 1) return goForward()
        if (offset == 0 || disposed.get() || !webView.canGoBackOrForward(offset)) return false
        clearPendingHttpsUpgrade()
        uaRedispatchGuard.reset()
        peekBackForwardTargetUrl(step = offset)?.let { targetUrl ->
            applyPreNavigationOverridesForUrl(targetUrl, targetView = webView)
        }
        navigationGeneration.incrementAndGet()
        failedLoadGeneration.set(-1L)
        _state.update { it.copy(loadError = null) }
        if (_state.value.isElementZapperActive) setElementZapperActive(false)
        // The stored swipe previews belong to the direct neighbours only.
        historyFrames.clear()
        webView.goBackOrForward(offset)
        return true
    }

    private data class AppliedOriginOverrides(
        val overrides: OriginOverrides,
        val userAgentChanged: Boolean,
        val effectiveUserAgent: String,
    )

    private fun resolveDesiredUserAgent(desktopSite: Boolean): String =
        if (desktopSite) BrowserIdentity.desktopUserAgent(defaultMobileUserAgent) else defaultMobileUserAgent

    private fun resolveOverridesForUrl(url: String?): OriginOverrides? {
        val origin = OriginKeyNormalizer.normalizeFromUrl(url)
        if (origin.isEmpty()) return null
        return originOverrideLookup.getOverridesForOrigin(origin)?.copy(origin = origin)
            ?: OriginOverrides(origin = origin)
    }

    private fun applyPreNavigationOverridesForUrl(
        url: String?,
        targetView: WebView = webView,
    ): AppliedOriginOverrides? {
        val resolved = resolveOverridesForUrl(url) ?: return null
        return applyOriginOverrides(
            overrides = resolved,
            applyLiveDomScripts = false,
            targetView = targetView,
        )
    }

    fun attachHostContext(hostContext: Context) {
        if (disposed.get()) return
        val unwrappedHost = WebViewSiteThemeContext.unwrapHostContext(hostContext)
        runOnMain {
            if (disposed.get()) return@runOnMain
            attachedHostContext = unwrappedHost
            applySiteThemeContextOnMain(
                targetView = webView,
                siteThemeMode = currentOverrides.siteThemeMode,
                dispatchConfigurationChange = true,
            )
        }
    }

    fun detachHostContext() {
        if (disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            attachedHostContext = null
            applySiteThemeContextOnMain(
                targetView = webView,
                siteThemeMode = currentOverrides.siteThemeMode,
                dispatchConfigurationChange = true,
            )
        }
    }

    private fun applySiteThemeContextOnMain(
        targetView: WebView,
        siteThemeMode: SiteThemeMode,
        dispatchConfigurationChange: Boolean,
        overrideSystemUiMode: Int? = null,
    ) {
        if (disposed.get()) return
        val wrapper = targetView.context as? MutableContextWrapper ?: return
        val isPrimaryWebView = targetView === webView
        val baseHost = if (isPrimaryWebView) {
            attachedHostContext ?: appContext
        } else {
            WebViewSiteThemeContext.unwrapHostContext(wrapper)
        }
        val systemNightMode = WebViewSiteThemeContext.normalizeSystemNightMode(
            overrideSystemUiMode ?: appContext.resources.configuration.uiMode,
        )
        if (
            isPrimaryWebView &&
            !WebViewSiteThemeContext.shouldReapply(
                previousBaseHost = appliedSiteThemeHost,
                nextBaseHost = baseHost,
                previousMode = appliedSiteThemeMode,
                nextMode = siteThemeMode,
                previousSystemNightMode = appliedSiteThemeSystemNightMode,
                nextSystemNightMode = systemNightMode,
                hasActiveWrapper = wrapper.baseContext is FocalSiteThemeContextWrapper,
            )
        ) {
            return
        }

        val resolved = WebViewSiteThemeContext.resolve(
            siteThemeMode = siteThemeMode,
            systemUiMode = systemNightMode,
        )
        val wrapped = WebViewSiteThemeContext.buildWrappedContext(
            baseHost = baseHost,
            resolved = resolved,
        )
        wrapper.baseContext = wrapped
        if (isPrimaryWebView) {
            appliedSiteThemeHost = baseHost
            appliedSiteThemeMode = siteThemeMode
            appliedSiteThemeSystemNightMode = systemNightMode
        }

        if (dispatchConfigurationChange) {
            val effectiveConfig = WebViewSiteThemeContext.buildEffectiveConfiguration(wrapped)
            val focalView = targetView as? FocalWebView
            if (focalView != null) {
                focalView.isDispatchingSiteThemeConfig = true
                try {
                    targetView.dispatchConfigurationChanged(effectiveConfig)
                } finally {
                    focalView.isDispatchingSiteThemeConfig = false
                }
            } else {
                targetView.dispatchConfigurationChanged(effectiveConfig)
            }
        }
    }

    /** Empties the back/forward cache. It stays on for the visible regular tab. */
    private fun dropCachedPages() {
        if (isPrivate || !foregroundActive) return
        pool.setBackForwardCacheActive(webView.settings, active = false)
        pool.setBackForwardCacheActive(webView.settings, active = true)
    }

    private fun applyOriginOverrides(
        overrides: OriginOverrides,
        applyLiveDomScripts: Boolean,
        targetView: WebView = webView,
    ): AppliedOriginOverrides {
        val normalizedOrigin = OriginKeyNormalizer.normalize(overrides.origin)
        val normalized = if (overrides.origin == normalizedOrigin) {
            overrides
        } else {
            overrides.copy(origin = normalizedOrigin)
        }
        if (disposed.get()) {
            return AppliedOriginOverrides(
                overrides = normalized,
                userAgentChanged = false,
                effectiveUserAgent = resolveDesiredUserAgent(normalized.desktopSite),
            )
        }
        val previous = currentOverrides
        currentOverrides = normalized
        _state.update { it.copy(activeOverrides = normalized) }

        val desiredUa = resolveDesiredUserAgent(normalized.desktopSite)
        var uaChanged = false
        runOnMain {
            if (disposed.get()) return@runOnMain
            // Cached pages of this site still have the old theme, zoom and fonts.
            if (previous.origin == normalized.origin && previous != normalized) dropCachedPages()
            // 1. Sync themed WebView Context + dispatch merged Configuration BEFORE settings/JS
            //    so Chromium DarkModeHelper & Blink prefers-color-scheme update first.
            applySiteThemeContextOnMain(
                targetView = targetView,
                siteThemeMode = normalized.siteThemeMode,
                dispatchConfigurationChange = true,
            )
            if (targetView !== webView) {
                applySiteThemeContextOnMain(
                    targetView = webView,
                    siteThemeMode = normalized.siteThemeMode,
                    dispatchConfigurationChange = true,
                )
            }
            // 2. Pre-JS-off teardown: cleanly restore FocalDarkReaderEngine DOM edits while JS
            //    is still enabled before applySettingsForOverrides sets javaScriptEnabled = false.
            if (
                applyLiveDomScripts &&
                appliedDynamicThemeMode != null &&
                !normalized.javascriptEnabled &&
                targetView.settings.javaScriptEnabled
            ) {
                appliedDynamicThemeMode = null
                targetView.evaluateJavascript(FocalDarkReaderEngine.buildDisableScript(), null)
            }
            // 3. Sync document-start handlers & WebSettings (including ALGORITHMIC_DARKENING gate)
            syncSiteThemeScriptHandler(normalized)
            syncCookieBannerScriptHandler(targetView)
            syncAdWallScriptHandler(targetView)
            uaChanged = applySettingsForOverrides(targetView, normalized, desiredUa)
            if (targetView !== webView) {
                syncCookieBannerScriptHandler(webView)
                syncAdWallScriptHandler(webView)
                applySettingsForOverrides(webView, normalized, desiredUa)
            }
            // 4. Apply live DOM scripts (FocalDarkReaderEngine DARK/LIGHT/disable + fonts + hidden selectors)
            if (applyLiveDomScripts) {
                val activeUrl = targetView.url
                applyLiveOverridesJs(targetView, activeUrl)
                val activeHost = extractHostDomain(activeUrl.orEmpty())
                if (
                    normalized.origin.isNotBlank() &&
                    activeHost.isNotBlank() &&
                    normalized.origin.equals(activeHost, ignoreCase = true)
                ) {
                    applyHiddenSelectorsJs(targetView, normalized.hiddenCssSelectors)
                }
            }
        }
        return AppliedOriginOverrides(
            overrides = normalized,
            userAgentChanged = uaChanged,
            effectiveUserAgent = desiredUa,
        )
    }

    private fun applySettingsForOverrides(
        view: WebView,
        overrides: OriginOverrides,
        desiredUa: String,
    ): Boolean {
        val settings = view.settings
        if (settings.javaScriptEnabled != overrides.javascriptEnabled) {
            settings.javaScriptEnabled = overrides.javascriptEnabled
        }
        val desiredZoom = overrides.pageZoomPercent.coerceIn(75, 200)
        if (settings.textZoom != desiredZoom) {
            settings.textZoom = desiredZoom
        }
        var uaChanged = false
        if (settings.userAgentString != desiredUa) {
            uaChanged = true
            BrowserIdentity.apply(settings, desiredUa, overrides.desktopSite, pool::isFeatureSupportedCached)
        }
        if (pool.isFeatureSupportedCached(WebViewFeature.ALGORITHMIC_DARKENING)) {
            runCatching {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(
                    settings,
                    FocalDarkReaderEngine.shouldUseNativeAlgorithmicDarkening(
                        siteThemeMode = overrides.siteThemeMode,
                        javascriptEnabled = overrides.javascriptEnabled,
                    ),
                )
            }
        }
        return uaChanged
    }

    override fun setSiteOverrides(overrides: OriginOverrides) {
        if (disposed.get()) return
        applyOriginOverrides(
            overrides = overrides,
            applyLiveDomScripts = true,
            targetView = webView,
        )
    }

    private fun applyLiveOverridesJs(view: WebView?, pageUrl: String? = null) {
        if (disposed.get()) return
        val target = view ?: return
        val ov = currentOverrides
        val effectiveUrl = pageUrl?.takeIf { it.isNotBlank() } ?: target.url.orEmpty()
        if (WebViewErrorClassifier.isInternalErrorPageUrl(effectiveUrl)) return
        val pageDomain = extractHostDomain(effectiveUrl)
        val matchesOrigin = ov.origin.isBlank() ||
            pageDomain.isBlank() ||
            ov.origin.equals(pageDomain, ignoreCase = true)

        val desiredDynamicThemeMode = if (
            matchesOrigin &&
            ov.javascriptEnabled &&
            ov.siteThemeMode != SiteThemeMode.AUTO
        ) {
            ov.siteThemeMode
        } else {
            null
        }
        val needsFonts = matchesOrigin && ov.overridePublisherFonts

        // 1. Dynamic Dark/Light Reader HSL engine (cleanly reversible without page reload)
        when (desiredDynamicThemeMode) {
            SiteThemeMode.DARK -> {
                appliedDynamicThemeMode = SiteThemeMode.DARK
                target.evaluateJavascript(FocalDarkReaderEngine.buildEnableScript(), null)
            }
            SiteThemeMode.LIGHT -> {
                appliedDynamicThemeMode = SiteThemeMode.LIGHT
                target.evaluateJavascript(FocalDarkReaderEngine.buildEnableLightScript(), null)
            }
            else -> {
                if (appliedDynamicThemeMode != null) {
                    appliedDynamicThemeMode = null
                    target.evaluateJavascript(FocalDarkReaderEngine.buildDisableScript(), null)
                }
            }
        }

        // 2. Editorial Font overrides (independent stylesheet so toggling fonts never disturbs dark mode)
        if (!needsFonts) {
            if (!hasInjectedLiveOverrides) return
            hasInjectedLiveOverrides = false
            val clearJs = """
                (function() {
                  const style = document.getElementById('focal-live-site-overrides');
                  if (style) style.textContent = '';
                })();
            """.trimIndent()
            target.evaluateJavascript(clearJs, null)
            return
        }
        hasInjectedLiveOverrides = true
        val js = """
            (function() {
              const id = 'focal-live-site-overrides';
              let style = document.getElementById(id);
              if (!style) {
                style = document.createElement('style');
                style.id = id;
                (document.head || document.documentElement).appendChild(style);
              }
              let css = '';
              css += "@font-face { font-family: 'FocalAllo'; src: url('https://$ASSET_LOADER_DOMAIN/res/font/allo_variable.ttf') format('truetype'); font-weight: 100 900; font-display: swap; } ";
              css += "@font-face { font-family: 'FocalSwitzer'; src: url('https://$ASSET_LOADER_DOMAIN/res/font/switzer_variable.ttf') format('truetype'); font-weight: 100 900; font-display: swap; } ";
              css += "h1, h2, h3, h4, h5, h6 { font-family: 'FocalAllo', system-ui, -apple-system, sans-serif !important; font-variation-settings: 'ROND' 0, 'opsz' 28 !important; letter-spacing: -0.02em !important; } ";
              css += "body, p, li, article, blockquote { font-family: 'FocalSwitzer', system-ui, -apple-system, sans-serif !important; line-height: 1.62 !important; } ";
              style.textContent = css;
            })();
        """.trimIndent()
        target.evaluateJavascript(js, null)
    }

    private fun injectCssRuleBlock(view: WebView?, styleId: String, css: String) {
        if (disposed.get()) return
        val target = view ?: return
        val escapedCss = JSONObject.quote(css)
        val js = """
            (function() {
              let s = document.getElementById('$styleId');
              if (!s) {
                s = document.createElement('style');
                s.id = '$styleId';
                (document.head || document.documentElement).appendChild(s);
              }
              s.textContent = $escapedCss;
            })();
        """.trimIndent()
        target.evaluateJavascript(js, null)
    }

    override fun indexDomParagraphs(onResult: (List<IndexedDomParagraph>) -> Unit) {
        if (disposed.get()) {
            onResult(emptyList())
            return
        }
        runOnMain {
            if (disposed.get()) {
                onResult(emptyList())
                return@runOnMain
            }
            webView.evaluateJavascript(FOCAL_INDEX_PARAGRAPHS_JS) { rawJson ->
                val list = parseEvaluateJsJsonArray(rawJson) { obj ->
                    IndexedDomParagraph(
                        paraId = obj.optInt("id", 0),
                        text = obj.optString("text", ""),
                        tagName = obj.optString("tag", "p"),
                    )
                }
                onResult(list)
            }
        }
    }

    override fun extractReadableArticle(onResult: (ReadableDocument) -> Unit) {
        if (disposed.get()) {
            val s = _state.value
            onResult(
                ReadableDocument(
                    url = s.url,
                    title = s.title.ifBlank { s.domain },
                    byline = null,
                    siteName = s.domain,
                    paragraphs = emptyList(),
                    estimatedReadMinutes = 1,
                ),
            )
            return
        }
        runOnMain {
            if (disposed.get()) {
                val s = _state.value
                onResult(
                    ReadableDocument(
                        url = s.url,
                        title = s.title.ifBlank { s.domain },
                        byline = null,
                        siteName = s.domain,
                        paragraphs = emptyList(),
                        estimatedReadMinutes = 1,
                    ),
                )
                return@runOnMain
            }
            webView.evaluateJavascript(FOCAL_EXTRACT_READABLE_JS) { rawJson ->
                val currentState = _state.value
                val doc = ReadableDocumentParser.parse(
                    rawEvalResult = rawJson,
                    url = currentState.url,
                    fallbackTitle = currentState.title,
                    fallbackSiteName = currentState.domain,
                )
                onResult(doc)
            }
        }
    }

    override fun scrollToGroundedParagraph(paraId: Int) {
        if (disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            webView.evaluateJavascript(buildScrollToGroundedParagraphJs(paraId), null)
        }
    }

    override fun checkHasUnsentFormInput(onResult: (Boolean) -> Unit) {
        if (disposed.get()) {
            onResult(false)
            return
        }
        runOnMain {
            if (disposed.get()) {
                onResult(false)
                return@runOnMain
            }
            webView.evaluateJavascript("(function(){ return !!window.__focalFormDirty; })()") { raw ->
                val dirty = raw?.trim().equals("true", ignoreCase = true)
                _state.update { it.copy(hasUnsentFormDraft = dirty) }
                onResult(dirty)
            }
        }
    }

    override fun translatePageInPlace(targetLanguageCode: String?) {
        if (disposed.get()) return
        val currentUrl = _state.value.url
        if (currentUrl.isBlank() || currentUrl.equals("about:blank", ignoreCase = true)) return
        val targetLang = DomTranslationBatcher.normalizeLanguageCode(
            targetLanguageCode ?: Locale.getDefault().language,
        ) ?: "en"

        runOnMain {
            if (disposed.get()) return@runOnMain
            val gen = translationGeneration.incrementAndGet()
            activeTranslationJob?.cancel()
            _state.update {
                it.copy(
                    translationStatus = PageTranslationStatus(
                        phase = PageTranslationPhase.TRANSLATING,
                        targetLanguageCode = targetLang,
                    ),
                )
            }

            activeTranslationJob = sessionScope.launch {
                try {
                    val rawCollected = evaluateJsSuspend(
                        InPlaceDomTranslationScripts.buildCollectScript(gen),
                    )
                    if (translationGeneration.get() != gen || disposed.get()) return@launch

                    val parsed = JSONObject(unwrapEvaluateJavascriptString(rawCollected))
                    val htmlLang = parsed.optString("htmlLang", "")
                    val rawSegments = parsed.optJSONArray("segments") ?: JSONArray()
                    val segments = buildList(rawSegments.length()) {
                        for (i in 0 until rawSegments.length()) {
                            val obj = rawSegments.optJSONObject(i) ?: continue
                            val text = obj.optString("text", "")
                            if (text.isNotEmpty()) {
                                add(DomTextSegment(id = obj.optInt("id", i), text = text))
                            }
                        }
                    }

                    if (segments.isEmpty()) {
                        _state.update {
                            it.copy(
                                translationStatus = PageTranslationStatus(
                                    phase = PageTranslationPhase.ORIGINAL,
                                    targetLanguageCode = targetLang,
                                ),
                            )
                        }
                        return@launch
                    }

                    val sampleBuilder = StringBuilder(1_600)
                    for (seg in segments) {
                        if (sampleBuilder.length >= 1_500) break
                        if (sampleBuilder.isNotEmpty()) sampleBuilder.append('\n')
                        sampleBuilder.append(seg.text.trim())
                    }
                    val sample = sampleBuilder.toString().take(1_500)

                    val detectedLang = runCatching { translationEngine.identifyLanguage(sample) }.getOrNull()
                        ?: DomTranslationBatcher.normalizeLanguageCode(htmlLang)

                    if (translationGeneration.get() != gen || disposed.get()) return@launch

                    if (detectedLang == null) {
                        _state.update {
                            it.copy(
                                translationStatus = PageTranslationStatus(
                                    phase = PageTranslationPhase.FAILED,
                                    targetLanguageCode = targetLang,
                                    errorMessage = "Unsupported language",
                                ),
                            )
                        }
                        return@launch
                    }

                    if (detectedLang == targetLang) {
                        _state.update {
                            it.copy(
                                translationStatus = PageTranslationStatus(
                                    phase = PageTranslationPhase.ORIGINAL,
                                    sourceLanguageCode = detectedLang,
                                    targetLanguageCode = targetLang,
                                ),
                            )
                        }
                        return@launch
                    }

                    val pieces = DomTranslationBatcher.splitSurrogateSafe(segments)
                    val pieceBatches = DomTranslationBatcher.groupIntoBatches(pieces)
                    val textBatches = pieceBatches.map { batch -> batch.map { it.coreText } }
                    val assembler = DomTranslationBatcher.ProgressiveAssembler(pieces)

                    translationEngine.translateBatches(
                        sourceLanguage = detectedLang,
                        targetLanguage = targetLang,
                        batches = textBatches,
                        onDownloadingModel = {
                            if (translationGeneration.get() == gen && !disposed.get()) {
                                _state.update {
                                    it.copy(
                                        translationStatus = PageTranslationStatus(
                                            phase = PageTranslationPhase.DOWNLOADING_MODEL,
                                            sourceLanguageCode = detectedLang,
                                            targetLanguageCode = targetLang,
                                        ),
                                    )
                                }
                            }
                        },
                        onTranslating = {
                            if (translationGeneration.get() == gen && !disposed.get()) {
                                _state.update {
                                    it.copy(
                                        translationStatus = PageTranslationStatus(
                                            phase = PageTranslationPhase.TRANSLATING,
                                            sourceLanguageCode = detectedLang,
                                            targetLanguageCode = targetLang,
                                        ),
                                    )
                                }
                            }
                        },
                        onBatchTranslated = { batchIndex, translatedTexts ->
                            if (translationGeneration.get() != gen || disposed.get()) return@translateBatches
                            val readySegments = assembler.acceptBatch(pieceBatches[batchIndex], translatedTexts)
                            if (readySegments.isNotEmpty()) {
                                val applyScript = InPlaceDomTranslationScripts.buildApplyScript(gen, readySegments)
                                runOnMain {
                                    if (translationGeneration.get() == gen && !disposed.get()) {
                                        webView.evaluateJavascript(applyScript, null)
                                    }
                                }
                            }
                        },
                    )

                    if (translationGeneration.get() == gen && !disposed.get()) {
                        _state.update {
                            it.copy(
                                translationStatus = PageTranslationStatus(
                                    phase = PageTranslationPhase.TRANSLATED,
                                    sourceLanguageCode = detectedLang,
                                    targetLanguageCode = targetLang,
                                ),
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    if (translationGeneration.get() == gen && !disposed.get()) {
                        _state.update {
                            it.copy(
                                translationStatus = PageTranslationStatus(
                                    phase = PageTranslationPhase.FAILED,
                                    targetLanguageCode = targetLang,
                                    errorMessage = t.message ?: "Translation failed",
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    override fun restoreOriginalPageLanguage() {
        if (disposed.get()) return
        runOnMain {
            cancelAndResetTranslation(resetState = true)
            if (!disposed.get()) {
                webView.evaluateJavascript(InPlaceDomTranslationScripts.RESTORE_ORIGINAL_SCRIPT, null)
            }
        }
    }

    override fun capturePreviewBitmap(maxWidthPx: Int, onResult: (Bitmap?) -> Unit) {
        capturePreviewBitmap(
            maxWidthPx = maxWidthPx,
            preferHardwarePixelCopy = false,
            onResult = onResult,
        )
    }

    override fun capturePreviewBitmap(
        maxWidthPx: Int,
        preferHardwarePixelCopy: Boolean,
        onResult: (Bitmap?) -> Unit,
    ) {
        if (disposed.get()) {
            onResult(null)
            return
        }
        runOnMain {
            WebViewSnapshotHelper.captureViewportThumbnailAsync(
                webView = webView,
                maxWidthPx = maxWidthPx.coerceAtMost(WebViewSnapshotHelper.THUMBNAIL_MAX_WIDTH_PX),
                preferHardwarePixelCopy = preferHardwarePixelCopy,
                config = TAB_PREVIEW_BITMAP_CONFIG,
                scope = sessionScope,
                canCapture = ::isSnapshotCaptureEligible,
                isAlive = { !disposed.get() },
                onResult = onResult,
            )
        }
    }

    override fun captureFullPageScreenshot(maxHeightPx: Int, onResult: (Bitmap?) -> Unit) {
        if (disposed.get()) {
            onResult(null)
            return
        }
        runOnMain {
            WebViewSnapshotHelper.captureFullPageScreenshotAsync(
                webView = webView,
                maxHeightPx = maxHeightPx,
                scope = sessionScope,
                canCapture = ::isSnapshotCaptureEligible,
                isAlive = { !disposed.get() },
                onResult = onResult,
            )
        }
    }

    override fun createPrintAdapter(documentName: String): android.print.PrintDocumentAdapter? {
        if (disposed.get() || Looper.myLooper() != Looper.getMainLooper()) return null
        val safeName = documentName.trim().ifBlank { "Focal Page" }.take(80)
        return runCatching { webView.createPrintDocumentAdapter(safeName) }.getOrNull()
    }

    private fun isSnapshotCaptureEligible(): Boolean {
        if (disposed.get()) return false
        if (_state.value.loadError != null || failedLoadGeneration.get() == navigationGeneration.get()) {
            return false
        }
        val currentUrl = _state.value.url
        val liveViewUrl = if (Looper.myLooper() == Looper.getMainLooper()) webView.url else null
        if (
            currentUrl.isBlank() ||
            currentUrl.equals("about:blank", ignoreCase = true) ||
            WebViewErrorClassifier.isInternalErrorPageUrl(currentUrl) ||
            (liveViewUrl != null && WebViewErrorClassifier.isInternalErrorPageUrl(liveViewUrl))
        ) {
            return false
        }
        return webView.width > 0 && webView.height > 0
    }

    private fun captureHistorySnapshotAsyncIfNotRecent(pushToForward: Boolean = false) {
        if (!isSnapshotCaptureEligible()) return
        val currentUrl = _state.value.url
        val nowMs = SystemClock.elapsedRealtime()
        if (
            lastHistorySnapshotAtMs > 0L &&
            currentUrl.equals(lastHistorySnapshotUrl, ignoreCase = true) &&
            (nowMs - lastHistorySnapshotAtMs) < HISTORY_SNAPSHOT_DEDUP_WINDOW_MS
        ) {
            return
        }
        lastHistorySnapshotUrl = currentUrl
        lastHistorySnapshotAtMs = nowMs
        WebViewSnapshotHelper.captureViewportThumbnailAsync(
            webView = webView,
            maxWidthPx = HISTORY_PREVIEW_MAX_WIDTH_PX,
            preferHardwarePixelCopy = false,
            config = Bitmap.Config.RGB_565,
            scope = sessionScope,
            canCapture = { !disposed.get() },
            isAlive = { !disposed.get() },
            onResult = { snapshot ->
                if (snapshot != null) {
                    if (!disposed.get()) {
                        if (pushToForward) {
                            historyFrames.pushForward(snapshot)
                        } else {
                            historyFrames.pushBack(snapshot)
                        }
                    } else if (!snapshot.isRecycled) {
                        snapshot.recycle()
                    }
                }
            },
        )
    }

    private fun maybeDeAmpUrlLoopSafe(rawUrl: String): String? {
        val result = adblockController.deampUrl(rawUrl)
        if (!result.wasDeAmped || result.url.equals(rawUrl, ignoreCase = true)) return null
        val nowMs = SystemClock.elapsedRealtime()
        val lastSeen = recentDeAmpedUrls[rawUrl]
        if (lastSeen != null && (nowMs - lastSeen) < 6_000L) {
            // Publisher redirected canonical URL back to AMP within 6s: avoid redirect loops
            return null
        }
        if (recentDeAmpedUrls.size >= 16) {
            recentDeAmpedUrls.keys.firstOrNull()?.let { recentDeAmpedUrls.remove(it) }
        }
        recentDeAmpedUrls[rawUrl] = nowMs
        return result.url
    }

    private fun cancelAndResetTranslation(resetState: Boolean) {
        translationGeneration.incrementAndGet()
        activeTranslationJob?.cancel()
        activeTranslationJob = null
        if (resetState) {
            _state.update { it.copy(translationStatus = PageTranslationStatus()) }
        }
    }

    private suspend fun evaluateJsSuspend(script: String): String? =
        suspendCancellableCoroutine { cont ->
            runOnMain {
                if (disposed.get() || !cont.isActive) {
                    if (cont.isActive) cont.resume(null)
                    return@runOnMain
                }
                webView.evaluateJavascript(script) { result ->
                    if (cont.isActive) cont.resume(result)
                }
            }
        }

    override fun setPlaybackRate(rate: Float) {
        if (disposed.get()) return
        val clamped = rate.coerceIn(0.5f, 3.0f)
        runOnMain {
            if (disposed.get()) return@runOnMain
            webView.evaluateJavascript(buildSetPlaybackRateJs(clamped), null)
            _state.update { s ->
                s.copy(activeMedia = s.activeMedia?.copy(playbackRate = clamped))
            }
        }
    }

    override fun setMediaPlaying(playing: Boolean) {
        if (disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            // P1-3: If resuming playback on a background-paused WebView, wake the WebView and
            // restore IMPORTANT renderer priority BEFORE calling m.play() so Chromium executes it.
            if (playing && isWebViewPaused) {
                isWebViewPaused = false
                runCatching { webView.onResume() }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching {
                        webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                    }
                }
            }
            webView.evaluateJavascript(buildSetMediaPlayingJs(playing), null)
            _state.update { s ->
                s.copy(activeMedia = s.activeMedia?.copy(isPlaying = playing))
            }
        }
    }

    override fun requestElementFullscreenOrPip() {
        if (disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            webView.evaluateJavascript(FOCAL_REQUEST_PIP_JS, null)
        }
    }

    override fun findInPage(query: String) {
        runOnMain {
            if (disposed.get()) return@runOnMain
            if (query.isBlank()) {
                _state.update { it.copy(findInPageState = FindInPageState()) }
                webView.clearMatches()
            } else {
                _state.update {
                    it.copy(
                        findInPageState = FindInPageState(
                            query = query,
                            activeMatchOrdinal = 0,
                            numberOfMatches = 0,
                            isDoneCounting = false,
                        ),
                    )
                }
                webView.findAllAsync(query)
            }
        }
    }

    override fun findNext(forward: Boolean) {
        runOnMain {
            if (disposed.get()) return@runOnMain
            if (_state.value.findInPageState.query.isNotBlank()) {
                webView.findNext(forward)
            }
        }
    }

    override fun clearFindInPage() {
        runOnMain {
            if (disposed.get()) return@runOnMain
            _state.update { it.copy(findInPageState = FindInPageState()) }
            webView.clearMatches()
        }
    }

    override fun setGlobalPrivacyControl(enabled: Boolean) {
        gpcEnabled = enabled
        if (disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            if (pool.isFeatureSupportedCached(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                if (enabled) {
                    if (gpcScriptHandler == null) {
                        runCatching {
                            gpcScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                                webView,
                                ElementZapperScripts.GLOBAL_PRIVACY_CONTROL_JS,
                                ALLOWED_BRIDGE_ORIGIN_RULES,
                            )
                        }
                    }
                } else {
                    runCatching { gpcScriptHandler?.remove() }
                    gpcScriptHandler = null
                }
            }
            webView.evaluateJavascript(ElementZapperScripts.buildGpcToggleScript(enabled), null)
        }
    }

    override fun setDeAmpEnabled(enabled: Boolean) {
        deAmpEnabled = enabled
    }

    override fun setPasskeysEnabled(enabled: Boolean) {
        passkeysEnabled = enabled
        if (disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            PasskeySupportHelper.applyWebAuthnSupport(
                settings = webView.settings,
                isPrivate = isPrivate,
                passkeysEnabled = enabled,
            )
        }
    }

    override fun setBlockCookieBanners(enabled: Boolean) {
        blockCookieBannersEnabled = enabled
        cosmeticCssCache.evictAll()
        if (disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            syncCookieBannerScriptHandler(webView)
            if (isCookieBannerBlockingActive()) {
                val currentUrl = webView.url ?: _state.value.url
                if (
                    currentUrl.isNotBlank() &&
                    !currentUrl.equals("about:blank", ignoreCase = true) &&
                    !WebViewErrorClassifier.isInternalErrorPageUrl(currentUrl)
                ) {
                    webView.evaluateJavascript(CookieBannerRemoverScripts.RUN_COOKIE_BANNER_ONCE_JS, null)
                }
            } else {
                runCatching {
                    webView.evaluateJavascript(
                        "(function(){ if (typeof window.__focalCancelCookieRemover === 'function') window.__focalCancelCookieRemover(); })();",
                        null,
                    )
                }
            }
        }
    }

    override fun setHttpsFirstEnabled(enabled: Boolean) {
        httpsFirstEnabled = enabled
        if (!enabled) {
            clearPendingHttpsUpgrade()
        }
    }

    override fun setZoomOnEveryPage(enabled: Boolean) {
        val changed = zoomOnEveryPage != enabled
        zoomOnEveryPage = enabled
        if (!changed || disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            syncZoomScriptHandler(webView)
            if (enabled) webView.evaluateJavascript(FOCAL_ZOOM_ON_EVERY_PAGE_JS, null)
        }
    }

    override fun setBottomChromeInsetPx(insetPx: Int) {
        val clamped = insetPx.coerceIn(0, 600)
        bottomChromeInsetPx = clamped
        if (disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            if (lastAppliedBottomInsetPx == clamped) return@runOnMain
            lastAppliedBottomInsetPx = clamped
            applyBottomChromeInsetJs(webView, clamped)
        }
    }

    override fun setPullToRefreshEnabled(enabled: Boolean) {
        if (disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            (webView as? FocalWebView)?.pullToRefreshEnabled = enabled
        }
    }

    override fun setExternalAppNavigationInterceptor(
        interceptor: ((ExternalAppNavigationRequest) -> Boolean)?,
    ) {
        externalAppNavigationInterceptor = if (disposed.get()) null else interceptor
    }

    override fun setElementZapperActive(active: Boolean) {
        if (disposed.get()) return
        _state.update { it.copy(isElementZapperActive = active) }
        runOnMain {
            if (disposed.get()) return@runOnMain
            webView.evaluateJavascript(ElementZapperScripts.buildZapperModeToggleScript(active), null)
        }
    }

    override fun getHistoryBackPreview(): Bitmap? {
        if (disposed.get()) return null
        return historyFrames.peekBack()?.takeUnless { it.isRecycled }
    }

    override fun getHistoryForwardPreview(): Bitmap? {
        if (disposed.get()) return null
        return historyFrames.peekForward()?.takeUnless { it.isRecycled }
    }

    override fun setForegroundActive(active: Boolean) {
        if (disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            if (!active) {
                historyFrames.clear()
                lastHistorySnapshotUrl = ""
                lastHistorySnapshotAtMs = 0L
            }
            foregroundActive = active
            pool.setBackForwardCacheActive(webView.settings, active = active && !isPrivate)
            val keepAlive = active || _state.value.activeMedia?.isPlaying == true
            if (keepAlive) {
                isWebViewPaused = false
                runCatching { webView.onResume() }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching {
                        webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                    }
                }
            } else {
                isWebViewPaused = true
                runCatching { webView.onPause() }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching {
                        webView.setRendererPriorityPolicy(
                            PAUSED_RENDERER_PRIORITY,
                            PAUSED_RENDERER_WAIVED_WHEN_NOT_VISIBLE,
                        )
                    }
                }
            }
        }
    }

    override fun saveNavigationState(): Bundle? {
        if (disposed.get() || Looper.myLooper() != Looper.getMainLooper()) return null
        return runCatching {
            val bundle = Bundle()
            if (webView.saveState(bundle) != null && !bundle.isEmpty) bundle else null
        }.getOrNull()
    }

    override fun restoreNavigationState(state: Bundle): Boolean =
        restoreNavigationState(state = state, expectedUrl = null)

    override fun restoreNavigationState(state: Bundle, expectedUrl: String?): Boolean {
        if (disposed.get() || state.isEmpty || Looper.myLooper() != Looper.getMainLooper()) return false
        return runCatching {
            uaRedispatchGuard.reset()
            val validExpectedUrl = expectedUrl
                ?.trim()
                ?.takeIf { it.isNotEmpty() && !WebViewErrorClassifier.isInternalErrorPageUrl(it) }
            val preApplied = if (validExpectedUrl != null) {
                applyPreNavigationOverridesForUrl(validExpectedUrl, targetView = webView)
            } else {
                null
            }
            val restoredList = webView.restoreState(state)
            if (restoredList != null) {
                val restoredUrl = restoredList.currentItem?.url?.takeIf { it.isNotBlank() }
                    ?: webView.url?.takeIf { it.isNotBlank() }
                    ?: validExpectedUrl.orEmpty()
                val restoredTitle = restoredList.currentItem?.title ?: webView.title.orEmpty()
                val restoredOrigin = extractHostDomain(restoredUrl)
                val finalApplied = if (
                    restoredOrigin.isNotEmpty() &&
                    restoredOrigin != preApplied?.overrides?.origin
                ) {
                    applyPreNavigationOverridesForUrl(restoredUrl, targetView = webView)
                } else {
                    preApplied
                }
                if (restoredUrl.isNotBlank() && !WebViewErrorClassifier.isInternalErrorPageUrl(restoredUrl)) {
                    lastCommittedNonErrorUrl = restoredUrl
                    lastRequestedUrl = restoredUrl
                    _telemetry.update { it.copy(loadProgress = 8) }
                    _state.update { prev ->
                        prev.copy(
                            url = restoredUrl,
                            domain = restoredOrigin,
                            title = restoredTitle.ifBlank { prev.title },
                            isLoading = true,
                            loadProgress = 8,
                            isHttps = restoredUrl.startsWith("https://", ignoreCase = true),
                            activeOverrides = finalApplied?.overrides ?: prev.activeOverrides,
                            loadError = null,
                            canGoBack = webView.canGoBack(),
                            canGoForward = webView.canGoForward(),
                        )
                    }
                }
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    override fun trimMemory() {
        historyFrames.clear()
        cosmeticCssCache.evictAll()
        lastHistorySnapshotUrl = ""
        lastHistorySnapshotAtMs = 0L
        if (disposed.get() || isPrivate) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            // Off then on drops the frozen pages and keeps the cache ready for the next navigation.
            dropCachedPages()
        }
    }

    private fun applyHiddenSelectorsJs(view: WebView?, selectors: List<String>) {
        if (disposed.get()) return
        val target = view ?: return
        if (selectors.isEmpty()) {
            if (!hasAppliedHiddenSelectors) return
            hasAppliedHiddenSelectors = false
        } else {
            hasAppliedHiddenSelectors = true
        }
        target.evaluateJavascript(ElementZapperScripts.buildHiddenSelectorsCssScript(selectors), null)
    }

    private fun applyHiddenSelectorsForPage(
        view: WebView?,
        pageUrl: String,
        onlyIfNonEmpty: Boolean,
    ) {
        if (disposed.get()) return
        val target = view ?: return
        val ov = currentOverrides
        val pageDomain = extractHostDomain(pageUrl)
        val matchesOrigin = ov.origin.isBlank() ||
            pageDomain.isBlank() ||
            ov.origin.equals(pageDomain, ignoreCase = true)
        val selectors = if (matchesOrigin) ov.hiddenCssSelectors else emptyList()
        if (onlyIfNonEmpty && selectors.isEmpty()) return
        applyHiddenSelectorsJs(target, selectors)
    }

    private fun applyBottomChromeInsetJs(view: WebView?, insetPx: Int) {
        if (disposed.get()) return
        val target = view ?: return
        val currentUrl = target.url ?: _state.value.url
        if (
            currentUrl.isBlank() ||
            currentUrl.equals("about:blank", ignoreCase = true) ||
            WebViewErrorClassifier.isInternalErrorPageUrl(currentUrl)
        ) {
            return
        }
        val density = target.resources?.displayMetrics?.density?.coerceAtLeast(1f) ?: 1f
        val cssPx = if (insetPx <= 0) 0 else kotlin.math.round(insetPx / density).toInt()
        target.evaluateJavascript(ElementZapperScripts.buildBottomInsetCssScript(cssPx), null)
    }

    override fun getCookieHeader(url: String): String? {
        if (disposed.get() || !isAllowedNavigationUrl(url)) return null
        val cm = sessionCookieManager ?: return null
        return runCatching { cm.getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    override fun describeLink(url: String, onResult: (String?) -> Unit) {
        runOnMain {
            if (disposed.get()) return@runOnMain onResult(null)
            webView.evaluateJavascript(describeLinkJs(url)) { raw ->
                val text = runCatching { org.json.JSONTokener(raw).nextValue() as? String }.getOrNull()
                onResult(text?.takeIf { it.isNotBlank() })
            }
        }
    }

    override fun readWebAppLinks(onResult: (WebAppLinks) -> Unit) {
        runOnMain {
            if (disposed.get()) return@runOnMain onResult(WebAppLinks())
            webView.evaluateJavascript(FOCAL_WEB_APP_LINKS_JS) { raw ->
                val links = runCatching {
                    val json = org.json.JSONObject(org.json.JSONTokener(raw).nextValue() as String)
                    fun text(key: String) = json.optString(key).takeIf { it.isNotBlank() }
                    WebAppLinks(manifestUrl = text("manifest"), iconUrl = text("icon"), name = text("name"))
                }.getOrDefault(WebAppLinks())
                onResult(links)
            }
        }
    }

    private fun startBlobDownload(
        blobUrl: String,
        mimeType: String?,
        contentDisposition: String?,
        requireNonHtml: Boolean,
    ) {
        if (disposed.get()) return
        val nowMs = SystemClock.uptimeMillis()
        recentBlobDownloadAtMs.entries.removeAll { (_, ts) -> nowMs - ts > 15_000L }
        val lastAt = recentBlobDownloadAtMs[blobUrl]
        if (lastAt != null && nowMs - lastAt < 1_500L) {
            return
        }
        recentBlobDownloadAtMs[blobUrl] = nowMs

        val dispositionName = extractDispositionFileNameHint(contentDisposition)
        val originDomain = WebViewDownloadUrlRules.extractOriginDomainFromBlobUrl(
            blobUrl = blobUrl,
            fallbackUrl = _state.value.url,
        )
        val proxies = activeBridgeReplies.values.toList()
        if (proxies.isEmpty()) {
            _events.tryEmit(
                EngineSessionEvent.DownloadFailed(
                    fileName = dispositionName,
                    reason = "Page bridge unavailable for blob download",
                ),
            )
            return
        }

        val transferId = blobTransferAssembler.beginTransfer(
            blobUrl = blobUrl,
            suggestedFileName = dispositionName,
            mimeType = mimeType,
            originDomain = originDomain,
        )
        val requestMsg = JSONObject()
            .put("type", "export_blob")
            .put("transferId", transferId)
            .put("url", blobUrl)
            .put("requireNonHtml", requireNonHtml)
            .toString()

        var sentCount = 0
        proxies.forEach { proxy ->
            if (runCatching { proxy.postMessage(requestMsg) }.isSuccess) {
                sentCount++
            }
        }
        if (sentCount == 0) {
            blobTransferAssembler.failIfStillPending(transferId, "Could not reach page frame")?.let { failed ->
                _events.tryEmit(
                    EngineSessionEvent.DownloadFailed(
                        fileName = failed.fileName,
                        reason = failed.reason,
                    ),
                )
            }
            return
        }

        // If no frame claims chunk 0 within 10s (e.g., revoked before document-start hook), fail cleanly.
        sessionScope.launch(blobIoDispatcher) {
            delay(10_000L)
            if (disposed.get()) return@launch
            blobTransferAssembler.failIfUnstarted(
                transferId = transferId,
                reason = "Blob expired before download could start",
            )?.let { failed ->
                _events.tryEmit(
                    EngineSessionEvent.DownloadFailed(
                        fileName = failed.fileName,
                        reason = failed.reason,
                    ),
                )
            }
        }
    }

    private fun handleBlobBridgeMessage(raw: String) {
        if (disposed.get()) return
        try {
            val json = JSONObject(raw)
            if (json.optString("token") != bridgeSessionToken) return
            val transferId = json.optString("transferId", "").trim()
            if (transferId.isEmpty()) return
            val frameId = json.optString("frameId", "").trim()

            when (json.optString("type")) {
                "blob_chunk" -> {
                    val result = blobTransferAssembler.appendChunk(
                        transferId = transferId,
                        frameId = frameId,
                        chunkIndex = json.optInt("index", -1),
                        totalChunks = json.optInt("total", -1),
                        base64Data = json.optString("data", ""),
                        reportedFileName = json.optString("fileName", "").takeIf { it.isNotBlank() },
                        reportedMimeType = json.optString("mimeType", "").takeIf { it.isNotBlank() },
                    )
                    when (result) {
                        is BlobTransferAssembler.ChunkResult.Completed -> {
                            _events.tryEmit(
                                EngineSessionEvent.InlineDownloadReady(
                                    tempFilePath = result.tempFile.absolutePath,
                                    fileName = result.fileName,
                                    mimeType = result.mimeType,
                                    originDomain = result.originDomain,
                                    byteCount = result.byteCount,
                                ),
                            )
                        }
                        is BlobTransferAssembler.ChunkResult.Failed -> {
                            _events.tryEmit(
                                EngineSessionEvent.DownloadFailed(
                                    fileName = result.fileName,
                                    reason = result.reason,
                                ),
                            )
                        }
                        BlobTransferAssembler.ChunkResult.InProgress,
                        BlobTransferAssembler.ChunkResult.Ignored,
                        -> Unit
                    }
                }
                "blob_error" -> {
                    val fatal = json.optBoolean("fatal", true)
                    val reason = json.optString("reason", "Download failed")
                    blobTransferAssembler.reportError(
                        transferId = transferId,
                        frameId = frameId,
                        reason = reason,
                        fatal = fatal,
                    )?.let { failed ->
                        _events.tryEmit(
                            EngineSessionEvent.DownloadFailed(
                                fileName = failed.fileName,
                                reason = failed.reason,
                            ),
                        )
                    }
                }
                "blob_skip" -> {
                    blobTransferAssembler.cancelIfSkipped(transferId = transferId, frameId = frameId)
                }
                "blob_miss" -> {
                    // Another frame may own the blob; unstarted watchdog handles total miss cleanly.
                }
            }
        } catch (_: Exception) {
            // Ignore malformed guest-page bridge frames
        }
    }

    private fun extractDispositionFileNameHint(contentDisposition: String?): String? {
        if (contentDisposition.isNullOrBlank()) return null
        val ext = Regex("""filename\*\s*=\s*(?:[^']*''?)([^;\r\n]+)""", RegexOption.IGNORE_CASE)
            .find(contentDisposition)?.groupValues?.getOrNull(1)
        val raw = if (!ext.isNullOrBlank()) {
            runCatching { Uri.decode(ext.trim().trim('"', '\'')) }.getOrNull() ?: ext.trim()
        } else {
            val std = Regex("""filename\s*=\s*(?:"([^"\r\n]+)"|([^;\r\n]+))""", RegexOption.IGNORE_CASE)
                .find(contentDisposition)
            (std?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
                ?: std?.groupValues?.getOrNull(2))
                ?.trim()
                ?.trim('"', '\'')
        }
        return raw
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.startsWith(".") }
    }

    private fun cancelPendingFileChooser() {
        val stale = pendingFileChooserCallback ?: return
        pendingFileChooserCallback = null
        runCatching { stale.onReceiveValue(null) }
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        // Remove synchronously from engine's active session registry before tearing down WebView.
        onSessionDisposed(this)
        externalAppNavigationInterceptor = null
        clearPendingHttpsUpgrade()
        translationGeneration.incrementAndGet()
        sessionScope.cancel()
        if (blobTransferAssemblerLazy.isInitialized()) {
            blobTransferAssembler.cancelAll()
        }
        historyFrames.clear()
        lastHistorySnapshotUrl = ""
        lastHistorySnapshotAtMs = 0L
        runOnMain {
            activeBridgeReplies.clear()
            dataUriFileNameHints.clear()
            recentBlobDownloadAtMs.clear()
            cancelPendingFileChooser()
            exitFullscreen()
            uiHost = null
            popupWindowHandler = null
            pagePrompts.close()
            hrefMessageHandler.removeCallbacksAndMessages(null)
            activeTranslationJob?.cancel()
            activeTranslationJob = null
            runCatching { gpcScriptHandler?.remove() }
            gpcScriptHandler = null
            runCatching { cookieBannerScriptHandler?.remove() }
            cookieBannerScriptHandler = null
            runCatching { adWallScriptHandler?.remove() }
            adWallScriptHandler = null
            runCatching { zoomScriptHandler?.remove() }
            zoomScriptHandler = null
            runCatching { siteThemeScriptHandler?.remove() }
            siteThemeScriptHandler = null
            siteThemeScriptKey = null
            documentScriptHandlers.forEach { handler -> runCatching { handler.remove() } }
            documentScriptHandlers.clear()
            layoutChangeListener?.let { listener ->
                runCatching { webView.removeOnLayoutChangeListener(listener) }
            }
            layoutChangeListener = null
            (webView as? FocalWebView)?.apply {
                pullToRefreshEnabled = false
                onPullToRefreshGesture = null
                onHostConfigurationChanged = null
            }
            appliedDynamicThemeMode = null
            attachedHostContext = null
            appliedSiteThemeHost = null
            appliedSiteThemeMode = null
            appliedSiteThemeSystemNightMode = Configuration.UI_MODE_NIGHT_UNDEFINED
            runCatching { webView.webViewClient = WebViewClient() }
            runCatching { webView.webChromeClient = null }
            runCatching { webView.setDownloadListener(null) }
            runCatching { webView.setFindListener(null) }
            runCatching { webView.setOnScrollChangeListener(null) }
            runCatching { webView.setOnTouchListener(null) }
            runCatching { webView.setOnLongClickListener(null) }
            if (pool.isFeatureSupportedCached(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                runCatching { WebViewCompat.removeWebMessageListener(webView, JS_BRIDGE_NAME) }
            }
            runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
            runCatching {
                (webView.context as? MutableContextWrapper)?.baseContext = appContext
            }
            runCatching { webView.stopLoading() }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
                }
            }
            if (isPrivate) {
                runCatching { webView.clearHistory() }
                if (multiProfileBound) {
                    // Only clear HTTP disk cache when isolated to a ProfileStore profile;
                    // on pre-MULTI_PROFILE WebViews clearCache(true) wipes the global regular cache.
                    runCatching { webView.clearCache(true) }
                }
                runCatching { webView.clearFormData() }
            }
            runCatching { webView.destroy() }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}

/**
 * Pure-Kotlin per-navigation loop guard bounding User-Agent re-dispatch in
 * `WebViewClient.shouldOverrideUrlLoading()` to at most one `GET` main-frame re-dispatch
 * per navigation chain so mobile<->desktop redirect loops can never ping-pong.
 */
internal class UserAgentRedispatchGuard {
    private var redispatchCountInChain: Int = 0
    private var lastRedispatchedUrl: String? = null
    private var lastRedispatchedUa: String? = null

    fun shouldRedispatch(
        isForMainFrame: Boolean,
        method: String?,
        userAgentChanged: Boolean,
        targetUrl: String,
        effectiveUserAgent: String,
    ): Boolean {
        if (!isForMainFrame) return false
        if (!method.equals("GET", ignoreCase = true)) return false
        if (!userAgentChanged) return false
        if (redispatchCountInChain >= MAX_REDISPATCHES_PER_CHAIN) return false
        if (
            lastRedispatchedUrl.equals(targetUrl, ignoreCase = true) &&
            lastRedispatchedUa == effectiveUserAgent
        ) {
            return false
        }
        redispatchCountInChain += 1
        lastRedispatchedUrl = targetUrl
        lastRedispatchedUa = effectiveUserAgent
        return true
    }

    fun reset() {
        redispatchCountInChain = 0
        lastRedispatchedUrl = null
        lastRedispatchedUa = null
    }

    companion object {
        const val MAX_REDISPATCHES_PER_CHAIN: Int = 1
    }
}
