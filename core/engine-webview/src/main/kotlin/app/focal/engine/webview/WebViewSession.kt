package app.focal.engine.webview

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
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
import app.focal.engine.api.EngineTelemetryState
import app.focal.engine.api.ExternalAppNavigationRequest
import app.focal.engine.api.FindInPageState
import app.focal.engine.api.IndexedDomParagraph
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.PageTranslationPhase
import app.focal.engine.api.PageTranslationStatus
import app.focal.engine.api.ReadableDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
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
    override val sessionId: String = UUID.randomUUID().toString(),
) : EngineSession {

    companion object {
        const val EPHEMERAL_PROFILE_NAME = "focal_ephemeral"
        const val LINK_PEEK_PROFILE_NAME = "focal_link_peek"
        const val JS_BRIDGE_NAME = "focalBridge"
        const val ASSET_LOADER_DOMAIN = "appassets.androidplatform.net"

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

        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
        private const val HISTORY_PREVIEW_MAX_WIDTH_PX = 420
        private const val HISTORY_SNAPSHOT_DEDUP_WINDOW_MS = 400L
        private const val COSMETIC_CSS_CACHE_MAX_ENTRIES = 128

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
    private val blobIoDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val blobTransferAssembler = BlobTransferAssembler(
        tempDir = File(appContext.cacheDir, "focal-blob-downloads"),
    )
    private val activeBridgeReplies = LinkedHashMap<String, JavaScriptReplyProxy>()
    private val dataUriFileNameHints = LinkedHashMap<String, String>()
    private val recentBlobDownloadAtMs = LinkedHashMap<String, Long>()
    private val translationGeneration = AtomicLong(0L)
    private var activeTranslationJob: Job? = null
    private val translationEngine: OnDeviceTranslationEngine by lazy { MlKitTranslationEngine() }
    private val documentScriptHandlers = mutableListOf<ScriptHandler>()
    private var gpcScriptHandler: ScriptHandler? = null
    private val historyFrames = HistoryFrameStore()
    private val cosmeticCssCache = LruCache<String, String>(COSMETIC_CSS_CACHE_MAX_ENTRIES)
    private var pendingFileChooserCallback: ValueCallback<Array<Uri>>? = null
    private val assetLoader: WebViewAssetLoader = run {
        val resourcesHandler = WebViewAssetLoader.ResourcesPathHandler(appContext.applicationContext)
        val restrictedFontHandler = WebViewAssetLoader.PathHandler { path ->
            if (path in ALLOWED_ASSET_FONT_PATHS) {
                resourcesHandler.handle(path)
            } else {
                null
            }
        }
        WebViewAssetLoader.Builder()
            .setDomain(ASSET_LOADER_DOMAIN)
            .addPathHandler("/res/", restrictedFontHandler)
            .build()
    }

    @Volatile
    private var currentOverrides = OriginOverrides(origin = "")

    @Volatile
    private var defaultMobileUserAgent: String = ""

    @Volatile
    private var gpcEnabled: Boolean = true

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
    private var hasInjectedDarkReader: Boolean = false
    private var lastHistorySnapshotUrl: String = ""
    private var lastHistorySnapshotAtMs: Long = 0L

    private var lastTouchXRatio: Float = 0.5f
    private var lastTouchYRatio: Float = 0.5f
    private var lastScrollY: Int = 0
    private var isTouchActive: Boolean = false
    private var suppressScrollEventsUntilMs: Long = 0L
    private var layoutChangeListener: View.OnLayoutChangeListener? = null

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
            val bound = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
                runCatching { WebViewCompat.setProfile(view, EPHEMERAL_PROFILE_NAME) }.isSuccess
            multiProfileBound = bound
            if (bound) {
                view.settings.domStorageEnabled = true
                view.settings.databaseEnabled = true
                runCatching {
                    val profile = ProfileStore.getInstance().getProfile(EPHEMERAL_PROFILE_NAME)
                    val cm = profile?.cookieManager
                    sessionCookieManager = cm
                    cm?.setAcceptThirdPartyCookies(view, false)
                }
            } else {
                // Pre-MULTI_PROFILE fallback: disable persistent DOM/WebSQL storage on this
                // private WebView so regular user profile storage is never polluted or wiped.
                sessionCookieManager = null
                view.settings.domStorageEnabled = false
                view.settings.databaseEnabled = false
                runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(view, false) }
            }
            view.settings.saveFormData = false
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
            !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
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
                                val dynamicCss = adblockController.cosmeticCssForClassesAndIds(
                                    url = verifiedUrl,
                                    classes = classes,
                                    ids = ids,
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
                                val cacheKey = "$originScheme://$originHost"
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
                                        val css = adblockController.cosmeticCssForUrl(verifiedUrl)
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
                                    val origin = _state.value.domain.ifBlank { originHost.removePrefix("www.") }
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

    private fun installDocumentStartScripts(view: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return

        if (isPrivate && !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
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
            if (dy != 0 || scrollY <= 0) {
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
            val trimmedUrl = url?.trim().orEmpty()
            val referer = _state.value.url.takeIf {
                isAllowedNavigationUrl(it) && !it.equals("about:blank", ignoreCase = true)
            }
            when {
                isAllowedNavigationUrl(trimmedUrl) && !trimmedUrl.equals("about:blank", ignoreCase = true) -> {
                    _events.tryEmit(
                        EngineSessionEvent.DownloadRequested(
                            url = trimmedUrl,
                            mimeType = mimeType,
                            contentLength = contentLength,
                            userAgent = userAgent,
                            contentDisposition = contentDisposition,
                            refererUrl = referer,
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
                    _events.tryEmit(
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
                                startBlobDownload(
                                    blobUrl = targetUrl,
                                    mimeType = null,
                                    contentDisposition = null,
                                    requireNonHtml = true,
                                )
                                return true
                            }
                            WebViewDownloadUrlRules.isDownloadableDataUriForNavigation(targetUrl) -> {
                                val hintName = dataUriFileNameHints.remove(
                                    WebViewDownloadUrlRules.dataUriHintKey(targetUrl),
                                )
                                val referer = _state.value.url.takeIf {
                                    isAllowedNavigationUrl(it) && !it.equals("about:blank", ignoreCase = true)
                                }
                                _events.tryEmit(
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
                        }
                    }
                    // Never allow non-HTTP(S) schemes to render inside WebView
                    return true
                }

                if (
                    request.isForMainFrame &&
                    !targetUrl.equals("about:blank", ignoreCase = true)
                ) {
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
                    captureHistorySnapshotIfNotRecent()?.let { snapshot ->
                        historyFrames.pushBack(snapshot)
                    }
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
                            startBlobDownload(
                                blobUrl = targetUrl,
                                mimeType = null,
                                contentDisposition = null,
                                requireNonHtml = true,
                            )
                        }
                        WebViewDownloadUrlRules.isDownloadableDataUriForNavigation(targetUrl) -> {
                            val hintName = dataUriFileNameHints.remove(
                                WebViewDownloadUrlRules.dataUriHintKey(targetUrl),
                            )
                            val referer = _state.value.url.takeIf {
                                isAllowedNavigationUrl(it) && !it.equals("about:blank", ignoreCase = true)
                            }
                            _events.tryEmit(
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
                val scheme = reqUrl.scheme?.lowercase(Locale.ROOT)
                if (scheme != "http" && scheme != "https") return null

                val requestUrl = reqUrl.toString()
                val sourceUrl = _state.value.url
                val resourceType = inferAdblockResourceType(req)

                val decision = adblockController.checkNetworkRequest(
                    requestUrl = requestUrl,
                    sourceUrl = sourceUrl,
                    resourceType = resourceType,
                )
                if (!decision.matched) return null

                val nextCount = sessionBlockedCount.incrementAndGet()
                _telemetry.update {
                    it.copy(blockedTrackersInSession = maxOf(it.blockedTrackersInSession, nextCount))
                }

                // Returns static singleton 200 empty WebResourceResponse (zero allocations per blocked tracker!)
                return AdblockWebResponses.toWebResourceResponse(decision)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (disposed.get()) return
                if (WebViewErrorClassifier.isInternalErrorPageUrl(url)) return

                val safeUrl = url.orEmpty()
                val nextDomain = extractHostDomain(safeUrl)
                navigationGeneration.incrementAndGet()
                failedLoadGeneration.set(-1L)
                if (!safeUrl.equals("about:blank", ignoreCase = true)) {
                    lastRequestedUrl = safeUrl
                }

                // P0-2: Reset site overrides to clean defaults when navigating to a different origin
                // so previous origin's desktop UA, JS disabled, zoom, dark surface, or hidden selectors
                // never bleed into the new host before DB overrides are resolved.
                var resetOverrides: OriginOverrides? = null
                if (
                    currentOverrides.origin.isNotBlank() &&
                    nextDomain.isNotBlank() &&
                    !currentOverrides.origin.equals(nextDomain, ignoreCase = true)
                ) {
                    val cleanDefaults = OriginOverrides(origin = nextDomain)
                    currentOverrides = cleanDefaults
                    resetOverrides = cleanDefaults
                    view?.settings?.let { settings ->
                        settings.javaScriptEnabled = cleanDefaults.javascriptEnabled
                        settings.textZoom = cleanDefaults.pageZoomPercent
                        settings.userAgentString = defaultMobileUserAgent
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                            runCatching {
                                WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, false)
                            }
                        }
                    }
                }

                lastAppliedBottomInsetPx = -1
                hasInjectedLiveOverrides = false
                hasInjectedDarkReader = false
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
                        activeOverrides = resetOverrides ?: prev.activeOverrides,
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
                if (!isErrorCommit && safeUrl.isNotBlank() && safeUrl != prevUrl) {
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
                // Fallback cosmetic & GPC injection if DocumentStartJavaScript was unavailable on older WebView APK
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    if (gpcEnabled) {
                        view?.evaluateJavascript(ElementZapperScripts.GLOBAL_PRIVACY_CONTROL_JS, null)
                    }
                    if (currentOverrides.blockAdsAndTrackers && safeUrl.isNotBlank()) {
                        val parsedUri = runCatching { Uri.parse(safeUrl) }.getOrNull()
                        val cacheKey = if (parsedUri?.scheme != null && parsedUri.host != null) {
                            "${parsedUri.scheme?.lowercase(Locale.ROOT)}://${parsedUri.host?.lowercase(Locale.ROOT)}"
                        } else {
                            safeUrl
                        }
                        val cachedCss = cosmeticCssCache.get(cacheKey)
                        if (cachedCss != null) {
                            if (cachedCss.isNotBlank()) {
                                injectCssRuleBlock(view, "focal-cosmetic-fallback", cachedCss)
                            }
                        } else {
                            sessionScope.launch(Dispatchers.Default) {
                                val css = adblockController.cosmeticCssForUrl(safeUrl)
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
                if (!safeUrl.equals("about:blank", ignoreCase = true)) {
                    lastCommittedNonErrorUrl = safeUrl
                }
                val totalBlocked = sessionBlockedCount.get()
                applyLiveOverridesJs(view, safeUrl)
                applyHiddenSelectorsForPage(view, safeUrl, onlyIfNonEmpty = false)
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

                val classified = WebViewErrorClassifier.classifyMainFrameErrorOrNull(
                    url = failingUrl,
                    errorCode = error.errorCode,
                    description = error.description?.toString(),
                    method = request.method,
                    navigationGeneration = gen,
                    nowEpochMs = System.currentTimeMillis(),
                ) ?: return

                failedLoadGeneration.set(gen)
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

                // Only show a full-page SSL error if the certificate belongs to the current
                // main-frame navigation target (never blank a page over a third-party tracker SSL error).
                val currentMainUrl = lastRequestedUrl
                    .ifBlank { _state.value.url }
                    .ifBlank { view?.url.orEmpty() }
                if (!isMatchingMainFrameSslUrl(failingUrl, currentMainUrl)) return

                val gen = navigationGeneration.get()
                if (lastUserCancelledGeneration.get() == gen) return

                val classified = WebViewErrorClassifier.classifySslError(
                    url = failingUrl,
                    primaryError = error.primaryError,
                    navigationGeneration = gen,
                    nowEpochMs = System.currentTimeMillis(),
                )
                failedLoadGeneration.set(gen)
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

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                if (disposed.get()) return true
                rendererGone = true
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
        if (!isAllowedNavigationUrl(url) || disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            val cleaned = if (currentOverrides.blockAdsAndTrackers) {
                adblockController.cleanTrackingUrl(url).cleanUrl
            } else {
                url
            }
            if (!isAllowedNavigationUrl(cleaned)) return@runOnMain
            val isBlankTarget = cleaned.equals("about:blank", ignoreCase = true)
            if (!isBlankTarget) {
                navigationGeneration.incrementAndGet()
                failedLoadGeneration.set(-1L)
                lastRequestedUrl = cleaned
                captureHistorySnapshotIfNotRecent()?.let { snapshot ->
                    historyFrames.pushBack(snapshot)
                }
                historyFrames.clearForward()
                cancelAndResetTranslation(resetState = false)
                _telemetry.update { it.copy(loadProgress = 8) }
                _state.update {
                    it.copy(
                        url = cleaned,
                        domain = extractHostDomain(cleaned),
                        isLoading = true,
                        loadProgress = 8,
                        isHttps = cleaned.startsWith("https://", ignoreCase = true),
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
                webView.loadUrl(cleaned)
            } else {
                webView.loadUrl(cleaned, mergedHeaders)
            }
        }
    }

    override fun reload() = runOnMain {
        if (disposed.get()) return@runOnMain
        if (_state.value.loadError != null) {
            retryFailedLoad(expectedGeneration = null)
            return@runOnMain
        }
        navigationGeneration.incrementAndGet()
        failedLoadGeneration.set(-1L)
        cancelAndResetTranslation(resetState = true)
        _state.update { it.copy(loadError = null) }
        val currentViewUrl = webView.url
        val fallbackUrl = lastRequestedUrl.ifBlank { _state.value.url }
        if (
            (WebViewErrorClassifier.isInternalErrorPageUrl(currentViewUrl) ||
                currentViewUrl.equals("about:blank", ignoreCase = true)) &&
            isAllowedNavigationUrl(fallbackUrl) &&
            !fallbackUrl.equals("about:blank", ignoreCase = true)
        ) {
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
        lastUserCancelledGeneration.set(navigationGeneration.get())
        runOnMain {
            if (!disposed.get()) webView.stopLoading()
        }
    }

    override fun goBack(): Boolean {
        if (disposed.get()) return false
        return if (webView.canGoBack()) {
            navigationGeneration.incrementAndGet()
            failedLoadGeneration.set(-1L)
            _state.update { it.copy(loadError = null) }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (_state.value.isElementZapperActive) {
                    setElementZapperActive(false)
                }
                captureHistorySnapshotIfNotRecent()?.let { snapshot ->
                    historyFrames.pushForward(snapshot)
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
            navigationGeneration.incrementAndGet()
            failedLoadGeneration.set(-1L)
            _state.update { it.copy(loadError = null) }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (_state.value.isElementZapperActive) {
                    setElementZapperActive(false)
                }
                captureHistorySnapshotIfNotRecent()?.let { snapshot ->
                    historyFrames.pushBack(snapshot)
                }
            }
            historyFrames.popForward()
            webView.goForward()
            true
        } else {
            false
        }
    }

    override fun setSiteOverrides(overrides: OriginOverrides) {
        currentOverrides = overrides
        _state.update { it.copy(activeOverrides = overrides) }
        runOnMain {
            if (disposed.get()) return@runOnMain
            webView.settings.javaScriptEnabled = overrides.javascriptEnabled
            webView.settings.textZoom = overrides.pageZoomPercent.coerceIn(75, 200)
            webView.settings.userAgentString = if (overrides.desktopSite) {
                DESKTOP_USER_AGENT
            } else {
                defaultMobileUserAgent
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                runCatching {
                    WebSettingsCompat.setAlgorithmicDarkeningAllowed(
                        webView.settings,
                        FocalDarkReaderEngine.shouldUseNativeAlgorithmicDarkening(
                            forceDarkWebSurface = overrides.forceDarkWebSurface,
                            javascriptEnabled = overrides.javascriptEnabled,
                        ),
                    )
                }
            }
            val activeUrl = webView.url
            applyLiveOverridesJs(webView, activeUrl)
            val activeHost = extractHostDomain(activeUrl.orEmpty())
            if (
                overrides.origin.isNotBlank() &&
                activeHost.isNotBlank() &&
                overrides.origin.equals(activeHost, ignoreCase = true)
            ) {
                applyHiddenSelectorsJs(webView, overrides.hiddenCssSelectors)
            }
        }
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

        val needsDark = matchesOrigin && ov.forceDarkWebSurface && ov.javascriptEnabled
        val needsFonts = matchesOrigin && ov.overridePublisherFonts

        // 1. Dynamic Dark Reader HSL engine (cleanly reversible without page reload)
        if (needsDark) {
            hasInjectedDarkReader = true
            target.evaluateJavascript(FocalDarkReaderEngine.buildEnableScript(), null)
        } else if (hasInjectedDarkReader) {
            hasInjectedDarkReader = false
            target.evaluateJavascript(FocalDarkReaderEngine.buildDisableScript(), null)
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
                val doc = try {
                    val decoded = unwrapEvaluateJavascriptString(rawJson)
                    val obj = JSONObject(decoded)
                    val arr = obj.optJSONArray("paragraphs") ?: JSONArray()
                    val paras = buildList(arr.length()) {
                        for (i in 0 until arr.length()) {
                            val p = arr.optString(i).trim()
                            if (p.isNotEmpty()) add(p)
                        }
                    }
                    val wordCount = paras.sumOf { it.split(Regex("\\s+")).size }
                    ReadableDocument(
                        url = currentState.url,
                        title = obj.optString("title").ifBlank { currentState.title },
                        byline = obj.optString("byline").takeIf { it.isNotBlank() },
                        siteName = obj.optString("siteName").ifBlank { currentState.domain },
                        paragraphs = paras,
                        estimatedReadMinutes = (wordCount / 215).coerceAtLeast(1),
                    )
                } catch (_: Exception) {
                    ReadableDocument(
                        url = currentState.url,
                        title = currentState.title.ifBlank { currentState.domain },
                        byline = null,
                        siteName = currentState.domain,
                        paragraphs = emptyList(),
                        estimatedReadMinutes = 1,
                    )
                }
                onResult(doc)
            }
        }
    }

    override fun scrollToGroundedParagraph(paraId: Int) {
        if (disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            val js = """
                (function() {
                  const target = document.querySelector('[data-focal-para-id="$paraId"]');
                  if (!target) return false;
                  target.scrollIntoView({ behavior: 'smooth', block: 'center' });
                  const prevTransition = target.style.transition;
                  const prevOutline = target.style.outline;
                  const prevOutlineOffset = target.style.outlineOffset;
                  const prevRadius = target.style.borderRadius;
                  target.style.transition = 'outline-color 220ms ease, background-color 320ms ease';
                  target.style.borderRadius = '8px';
                  target.style.outlineOffset = '6px';
                  target.style.outline = '1.5px solid rgba(245, 246, 248, 0.72)';
                  target.style.backgroundColor = 'rgba(245, 246, 248, 0.10)';
                  setTimeout(function() {
                    target.style.outline = prevOutline;
                    target.style.outlineOffset = prevOutlineOffset;
                    target.style.borderRadius = prevRadius;
                    target.style.backgroundColor = '';
                    setTimeout(function() { target.style.transition = prevTransition; }, 350);
                  }, 1200);
                  return true;
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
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
        if (disposed.get()) {
            onResult(null)
            return
        }
        runOnMain {
            onResult(captureSnapshotSync(maxWidthPx))
        }
    }

    private fun captureHistorySnapshotIfNotRecent(): Bitmap? {
        if (disposed.get()) return null
        if (_state.value.loadError != null || failedLoadGeneration.get() == navigationGeneration.get()) {
            return null
        }
        val currentUrl = _state.value.url
        if (
            currentUrl.isBlank() ||
            currentUrl.equals("about:blank", ignoreCase = true) ||
            WebViewErrorClassifier.isInternalErrorPageUrl(currentUrl)
        ) {
            return null
        }
        val nowMs = SystemClock.elapsedRealtime()
        if (
            lastHistorySnapshotAtMs > 0L &&
            currentUrl.equals(lastHistorySnapshotUrl, ignoreCase = true) &&
            (nowMs - lastHistorySnapshotAtMs) < HISTORY_SNAPSHOT_DEDUP_WINDOW_MS
        ) {
            return null
        }
        val snapshot = captureSnapshotSync(HISTORY_PREVIEW_MAX_WIDTH_PX) ?: return null
        lastHistorySnapshotUrl = currentUrl
        lastHistorySnapshotAtMs = nowMs
        return snapshot
    }

    private fun captureSnapshotSync(maxWidthPx: Int): Bitmap? {
        if (disposed.get()) return null
        if (_state.value.loadError != null || failedLoadGeneration.get() == navigationGeneration.get()) {
            return null
        }
        val currentUrl = _state.value.url
        val liveViewUrl = webView.url
        val viewW = webView.width
        val viewH = webView.height
        if (
            currentUrl.isBlank() ||
            currentUrl.equals("about:blank", ignoreCase = true) ||
            WebViewErrorClassifier.isInternalErrorPageUrl(currentUrl) ||
            (liveViewUrl != null && WebViewErrorClassifier.isInternalErrorPageUrl(liveViewUrl)) ||
            viewW <= 0 ||
            viewH <= 0
        ) {
            return null
        }
        return runCatching {
            val safeMaxW = maxWidthPx.coerceIn(180, 720)
            val scale = (safeMaxW.toFloat() / viewW.toFloat()).coerceAtMost(1f)
            val targetW = (viewW * scale).toInt().coerceAtLeast(1)
            val targetH = (viewH * scale).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565)
            val canvas = Canvas(bmp)
            canvas.scale(scale, scale)
            canvas.translate(-webView.scrollX.toFloat(), -webView.scrollY.toFloat())
            webView.draw(canvas)
            bmp
        }.getOrNull()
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
            val js = """
                (function() {
                  window.__focalPreferredPlaybackRate = $clamped;
                  document.querySelectorAll('video, audio').forEach(function(m) {
                    m.playbackRate = $clamped;
                  });
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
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
            val cmd = if (playing) "m.play().catch(function(){});" else "m.pause();"
            val js = """
                (function() {
                  const media = document.querySelectorAll('video, audio');
                  media.forEach(function(m) { $cmd });
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
            _state.update { s ->
                s.copy(activeMedia = s.activeMedia?.copy(isPlaying = playing))
            }
        }
    }

    override fun requestElementFullscreenOrPip() {
        if (disposed.get()) return
        runOnMain {
            if (disposed.get()) return@runOnMain
            val js = """
                (function() {
                  const v = document.querySelector('video');
                  if (v && v.requestPictureInPicture) {
                    v.requestPictureInPicture().catch(function(){});
                  }
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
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
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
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
                        webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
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

    override fun restoreNavigationState(state: Bundle): Boolean {
        if (disposed.get() || state.isEmpty || Looper.myLooper() != Looper.getMainLooper()) return false
        return runCatching {
            val restoredList = webView.restoreState(state)
            if (restoredList != null) {
                val restoredUrl = restoredList.currentItem?.url ?: webView.url.orEmpty()
                val restoredTitle = restoredList.currentItem?.title ?: webView.title.orEmpty()
                if (restoredUrl.isNotBlank() && !WebViewErrorClassifier.isInternalErrorPageUrl(restoredUrl)) {
                    lastCommittedNonErrorUrl = restoredUrl
                    lastRequestedUrl = restoredUrl
                    _state.update { prev ->
                        prev.copy(
                            url = restoredUrl,
                            domain = extractHostDomain(restoredUrl),
                            title = restoredTitle.ifBlank { prev.title },
                            isHttps = restoredUrl.startsWith("https://", ignoreCase = true),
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
    }

    private fun applyHiddenSelectorsJs(view: WebView?, selectors: List<String>) {
        if (disposed.get()) return
        val target = view ?: return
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
        translationGeneration.incrementAndGet()
        sessionScope.cancel()
        blobTransferAssembler.cancelAll()
        historyFrames.clear()
        cosmeticCssCache.evictAll()
        lastHistorySnapshotUrl = ""
        lastHistorySnapshotAtMs = 0L
        runOnMain {
            activeBridgeReplies.clear()
            dataUriFileNameHints.clear()
            recentBlobDownloadAtMs.clear()
            cancelPendingFileChooser()
            hrefMessageHandler.removeCallbacksAndMessages(null)
            activeTranslationJob?.cancel()
            activeTranslationJob = null
            runCatching { gpcScriptHandler?.remove() }
            gpcScriptHandler = null
            documentScriptHandlers.forEach { handler -> runCatching { handler.remove() } }
            documentScriptHandlers.clear()
            layoutChangeListener?.let { listener ->
                runCatching { webView.removeOnLayoutChangeListener(listener) }
            }
            layoutChangeListener = null
            (webView as? FocalWebView)?.apply {
                pullToRefreshEnabled = false
                onPullToRefreshGesture = null
            }
            runCatching { webView.webViewClient = WebViewClient() }
            runCatching { webView.webChromeClient = null }
            runCatching { webView.setDownloadListener(null) }
            runCatching { webView.setFindListener(null) }
            runCatching { webView.setOnScrollChangeListener(null) }
            runCatching { webView.setOnTouchListener(null) }
            runCatching { webView.setOnLongClickListener(null) }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                runCatching { WebViewCompat.removeWebMessageListener(webView, JS_BRIDGE_NAME) }
            }
            runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
            runCatching {
                (webView.context as? MutableContextWrapper)?.baseContext =
                    webView.context.applicationContext
            }
            runCatching { webView.stopLoading() }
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
 * Full-bleed Compose host for [WebViewSession].
 * Never resizes during scroll (`Modifier.fillMaxSize()`), preserving `0.0ms` layout pass at 120Hz.
 */
@Composable
fun WebEngineSurface(
    session: EngineSession,
    modifier: Modifier = Modifier,
) {
    val webSession = session as? WebViewSession ?: return
    val hostContext = LocalContext.current
    key(webSession.sessionId) {
        AndroidView(
            modifier = modifier,
            factory = {
                val view = webSession.webView
                (view.parent as? ViewGroup)?.removeView(view)
                val unwrappedHost = (hostContext as? MutableContextWrapper)?.baseContext ?: hostContext
                (view.context as? MutableContextWrapper)?.let { wrapper ->
                    if (wrapper.baseContext !== unwrappedHost) {
                        wrapper.baseContext = unwrappedHost
                    }
                }
                view.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                view
            },
            update = { view ->
                val unwrappedHost = (hostContext as? MutableContextWrapper)?.baseContext ?: hostContext
                (view.context as? MutableContextWrapper)?.let { wrapper ->
                    if (wrapper.baseContext !== unwrappedHost) {
                        wrapper.baseContext = unwrappedHost
                    }
                }
            },
            onRelease = { view ->
                (view.context as? MutableContextWrapper)?.baseContext = view.context.applicationContext
            },
        )
    }
}

private fun verifySameOriginUrl(
    reportedUrl: String,
    sourceOrigin: Uri,
    originScheme: String,
    originHost: String,
): String {
    if (reportedUrl.isNotBlank()) {
        try {
            val parsed = Uri.parse(reportedUrl)
            if (
                parsed.scheme?.lowercase() == originScheme &&
                parsed.host?.lowercase() == originHost
            ) {
                return reportedUrl
            }
        } catch (_: Exception) {
        }
    }
    return sourceOrigin.toString()
}

private fun jsonArrayToStringList(arr: JSONArray?, limit: Int): List<String> {
    if (arr == null || arr.length() == 0) return emptyList()
    val count = minOf(arr.length(), limit)
    return buildList(count) {
        for (i in 0 until count) {
            val token = arr.optString(i).trim()
            if (token.isNotEmpty()) add(token)
        }
    }
}

private fun extractHostDomain(url: String): String {
    if (url.isBlank()) return ""
    return try {
        Uri.parse(url).host?.removePrefix("www.").orEmpty()
    } catch (_: Exception) {
        ""
    }
}

private fun inferAdblockResourceType(request: WebResourceRequest): String {
    if (request.isForMainFrame) return "main_frame"
    val headers = request.requestHeaders
    val secFetchDest = headers?.entries
        ?.firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }
        ?.value
        ?.trim()
        ?.lowercase(Locale.ROOT)
    when (secFetchDest) {
        "document" -> return "main_frame"
        "iframe", "frame", "fencedframe", "object", "embed" -> return "subdocument"
        "script", "worker", "sharedworker", "serviceworker" -> return "script"
        "style" -> return "stylesheet"
        "image" -> return "image"
        "font" -> return "font"
        "audio", "video", "track" -> return "media"
        "empty" -> return "xmlhttprequest"
    }

    val accept = headers?.entries
        ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
        ?.value
        ?.lowercase(Locale.ROOT)
        .orEmpty()
    val path = request.url?.path?.lowercase(Locale.ROOT).orEmpty()
    return when {
        accept.contains("text/css") || path.endsWith(".css") -> "stylesheet"
        path.endsWith(".js") || path.endsWith(".mjs") || accept.contains("javascript") -> "script"
        path.endsWith(".woff2") || path.endsWith(".woff") || path.endsWith(".ttf") || path.endsWith(".otf") -> "font"
        path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".m3u8") ||
            path.endsWith(".mp3") || path.endsWith(".ogg") ||
            accept.contains("audio/") || accept.contains("video/") -> "media"
        path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
            path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".svg") ||
            path.endsWith(".avif") || path.endsWith(".ico") ||
            (accept.contains("image/") && !accept.contains("text/html")) -> "image"
        accept.contains("text/html") -> "subdocument"
        accept.contains("application/json") ||
            headers?.keys?.any { it.equals("X-Requested-With", ignoreCase = true) } == true -> "xmlhttprequest"
        else -> "other"
    }
}

private fun unwrapEvaluateJavascriptString(raw: String?): String {
    if (raw.isNullOrBlank() || raw == "null") return "{}"
    return if (raw.startsWith("\"") && raw.endsWith("\"")) {
        JSONArray("[$raw]").getString(0)
    } else {
        raw
    }
}

private fun <T> parseEvaluateJsJsonArray(
    raw: String?,
    mapper: (JSONObject) -> T,
): List<T> {
    return try {
        val unwrapped = unwrapEvaluateJavascriptString(raw)
        val arr = JSONArray(unwrapped)
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                add(mapper(obj))
            }
        }
    } catch (_: Exception) {
        emptyList()
    }
}

private const val FOCAL_EPHEMERAL_COOKIE_SHIELD_JS = """
(function() {
  if (location.protocol !== 'https:' && location.protocol !== 'http:') return;
  try {
    Object.defineProperty(document, 'cookie', {
      get: function() { return ''; },
      set: function() { return true; },
      configurable: false
    });
  } catch (_) {}
})();
"""

private fun buildDocumentStartBootstrapJs(sessionToken: String): String {
    val quotedToken = JSONObject.quote(sessionToken)
    return """
(function() {
  const bridge = window.focalBridge;
  if (!bridge) return;
  try { delete window.focalBridge; } catch (_) {}
  if (location.protocol !== 'https:' && location.protocol !== 'http:') return;
  const TOKEN = $quotedToken;

  function postBridge(payload) {
    try {
      payload.token = TOKEN;
      bridge.postMessage(JSON.stringify(payload));
    } catch (_) {}
  }

$FOCAL_BLOB_DOWNLOAD_HOOK_JS

  bridge.onmessage = function(event) {
    try {
      const msg = JSON.parse(event.data);
      if (msg.type === 'cosmetic_css' && msg.css) {
        let style = document.getElementById('focal-cosmetic-css');
        if (!style) {
          style = document.createElement('style');
          style.id = 'focal-cosmetic-css';
          (document.head || document.documentElement).appendChild(style);
        }
        style.textContent = msg.css;
      } else if (msg.type === 'cosmetic_dynamic_css' && msg.css) {
        let style = document.getElementById('focal-cosmetic-dynamic-css');
        if (!style) {
          style = document.createElement('style');
          style.id = 'focal-cosmetic-dynamic-css';
          (document.head || document.documentElement).appendChild(style);
        }
        style.textContent = msg.css;
      } else if (msg.type === 'export_blob' && msg.transferId && msg.url) {
        handleExportBlob(msg.transferId, msg.url, !!msg.requireNonHtml);
      }
    } catch (_) {}
  };

  postBridge({ type: 'doc_start', url: location.href, frameId: FRAME_ID });

  document.addEventListener('DOMContentLoaded', function() {
    if (window !== window.top) return;
    try {
      const paras = document.querySelectorAll('article p, main p, p');
      let chars = 0;
      for (let i = 0; i < Math.min(paras.length, 25); i++) {
        chars += (paras[i].textContent || '').trim().length;
      }
      const iconNode = document.querySelector(
        'link[rel="apple-touch-icon"], link[rel="apple-touch-icon-precomposed"], link[rel="icon"][sizes*="192"], link[rel="icon"][sizes*="128"], link[rel="icon"][sizes*="64"], link[rel="icon"][sizes*="32"], link[rel="icon"], link[rel="shortcut icon"]'
      );
      postBridge({
        type: 'page_meta',
        readerEligible: chars >= 480,
        lang: document.documentElement.lang || '',
        iconUrl: (iconNode && iconNode.href) ? iconNode.href : ''
      });

      const classSet = new Set();
      const idSet = new Set();
      const allEls = document.querySelectorAll('[class], [id]');
      for (let i = 0; i < Math.min(allEls.length, 1200); i++) {
        const el = allEls[i];
        if (el.id && idSet.size < 400) idSet.add(el.id);
        if (el.classList && classSet.size < 400) {
          for (let j = 0; j < el.classList.length && classSet.size < 400; j++) {
            classSet.add(el.classList[j]);
          }
        }
      }
      if (classSet.size > 0 || idSet.size > 0) {
        postBridge({
          type: 'dom_classes_ids',
          url: location.href,
          classes: Array.from(classSet),
          ids: Array.from(idSet)
        });
      }
    } catch (_) {}
  }, { once: true });

  window.__focalFormDirty = false;
  function checkEditable(el) {
    if (!el) return false;
    const tag = (el.tagName || '').toLowerCase();
    if (tag === 'textarea') return (el.value || '').trim().length > 0;
    if (tag === 'input') {
      const t = (el.type || 'text').toLowerCase();
      if (['hidden', 'submit', 'button', 'checkbox', 'radio', 'range', 'reset', 'file', 'image', 'color'].indexOf(t) >= 0) return false;
      return (el.value || '').trim().length > 0;
    }
    if (el.isContentEditable) return (el.textContent || '').trim().length > 0;
    return false;
  }
  function scanAnyEditableDirty() {
    const nodes = document.querySelectorAll('textarea, input, [contenteditable=""], [contenteditable="true"], [contenteditable="plaintext-only"]');
    for (let i = 0; i < nodes.length; i++) {
      if (checkEditable(nodes[i])) return true;
    }
    return false;
  }
  function notifyDirty(val) {
    if (window.__focalFormDirty === val) return;
    window.__focalFormDirty = val;
    postBridge({ type: 'form_dirty', dirty: val });
  }
  function handleEditableMutation(e) {
    if (!e || !e.isTrusted) return;
    if (checkEditable(e.target)) {
      notifyDirty(true);
    } else if (window.__focalFormDirty) {
      notifyDirty(scanAnyEditableDirty());
    }
  }
  document.addEventListener('input', handleEditableMutation, { capture: true, passive: true });
  document.addEventListener('change', handleEditableMutation, { capture: true, passive: true });
  document.addEventListener('reset', function(e) {
    if (e && !e.isTrusted) return;
    setTimeout(function() { notifyDirty(scanAnyEditableDirty()); }, 0);
  }, { capture: true, passive: true });
  document.addEventListener('submit', function(e) {
    if (e && !e.isTrusted) return;
    notifyDirty(false);
  }, { capture: true, passive: true });

  window.__focalPreferredPlaybackRate = window.__focalPreferredPlaybackRate || 1.0;
  function isRealMediaElement(el) {
    if (!el || !el.tagName) return false;
    const tag = el.tagName.toLowerCase();
    if (tag !== 'video' && tag !== 'audio') return false;
    if (typeof HTMLMediaElement !== 'undefined' && !(el instanceof HTMLMediaElement)) return false;
    return document.contains(el);
  }
  function reportMedia(el, playing) {
    if (!isRealMediaElement(el)) return;
    if (window.__focalPreferredPlaybackRate && Math.abs(el.playbackRate - window.__focalPreferredPlaybackRate) > 0.02) {
      el.playbackRate = window.__focalPreferredPlaybackRate;
    }
    postBridge({
      type: 'media_state',
      active: true,
      playing: playing,
      rate: el.playbackRate || 1.0,
      hasVideo: el.tagName.toLowerCase() === 'video',
      duration: Number.isFinite(el.duration) ? el.duration : 0,
      currentTime: el.currentTime || 0,
      title: document.title || ''
    });
  }
  function reportMediaInactive() {
    const all = document.querySelectorAll('video, audio');
    for (let i = 0; i < all.length; i++) {
      const m = all[i];
      if (isRealMediaElement(m) && !m.paused && !m.ended && m.readyState > 0) {
        reportMedia(m, true);
        return;
      }
    }
    postBridge({ type: 'media_state', active: false, playing: false });
  }
  document.addEventListener('play', function(e) {
    if (isRealMediaElement(e.target)) reportMedia(e.target, true);
  }, true);
  document.addEventListener('pause', function(e) {
    if (isRealMediaElement(e.target)) reportMedia(e.target, false);
  }, true);
  document.addEventListener('ratechange', function(e) {
    if (isRealMediaElement(e.target)) reportMedia(e.target, !e.target.paused);
  }, true);
  document.addEventListener('ended', function(e) {
    const t = (e.target && e.target.tagName || '').toLowerCase();
    if (t === 'video' || t === 'audio') reportMediaInactive();
  }, true);
  document.addEventListener('emptied', function(e) {
    const t = (e.target && e.target.tagName || '').toLowerCase();
    if (t === 'video' || t === 'audio') reportMediaInactive();
  }, true);

  window.addEventListener('__focal_zapper_event', function(e) {
    try {
      if (!window.__focalZapperActive) return;
      const sel = e && e.detail && typeof e.detail.selector === 'string' ? e.detail.selector : '';
      if (!sel) return;
      postBridge({ type: 'element_zapped', selector: sel });
    } catch (_) {}
  });
})();
"""
}

private const val FOCAL_INDEX_PARAGRAPHS_JS = """
(function() {
  try {
    document.querySelectorAll('[data-focal-para-id]').forEach(function(el) {
      el.removeAttribute('data-focal-para-id');
    });
  } catch (_) {}
  const body = document.body;
  if (!body) return JSON.stringify([]);
  const candidates = Array.from(document.querySelectorAll('article, main, [role="main"], .post-content, .article-body, .entry-content'));
  let root = body;
  let bestScore = -1;
  candidates.forEach(function(el) {
    const textLen = (el.innerText || '').length;
    if (textLen < 200) return;
    const linkLen = Array.from(el.querySelectorAll('a')).reduce(function(acc, a) {
      return acc + (a.innerText || '').length;
    }, 0);
    const density = textLen > 0 ? (linkLen / textLen) : 1;
    const score = textLen * (1 - Math.min(density, 0.85));
    if (score > bestScore) { bestScore = score; root = el; }
  });
  const SKIP = 'nav, aside, footer, header nav, form, button, [role="navigation"], [role="complementary"], [aria-hidden="true"], [hidden], script, style, noscript, template, .byline, .share, .social, .related, .comments, #comments';
  const selector = 'h1, h2, h3, h4, p, li, blockquote, pre, figcaption, dd, td';
  const nodes = root.querySelectorAll(selector);
  const results = [];
  let nextId = 0;
  let totalChars = 0;
  const MAX_BLOCKS = 400;
  const MAX_CHARS = 200000;
  for (let i = 0; i < nodes.length && nextId < MAX_BLOCKS && totalChars < MAX_CHARS; i++) {
    const el = nodes[i];
    const tag = (el.tagName || 'p').toLowerCase();
    try {
      if (el.closest(SKIP)) continue;
    } catch (_) {}
    if ((tag === 'li' || tag === 'blockquote' || tag === 'dd' || tag === 'td') && el.querySelector('p, li, blockquote, pre')) continue;
    if (el.offsetParent === null && getComputedStyle(el).position !== 'fixed') continue;
    const isHeading = tag.length === 2 && tag.charAt(0) === 'h';
    const text = (el.innerText || '').replace(/\s+/g, ' ').trim();
    if (isHeading ? text.length < 3 || text.length > 200 : text.length < 24) continue;
    el.setAttribute('data-focal-para-id', String(nextId));
    results.push({ id: nextId, text: text.slice(0, 4000), tag: tag });
    totalChars += Math.min(text.length, 4000);
    nextId++;
  }
  return JSON.stringify(results);
})();
"""

private const val FOCAL_EXTRACT_READABLE_JS = """
(function() {
  const candidates = Array.from(document.querySelectorAll('article, main, [role="main"], .post-content, .article-body'));
  let bestRoot = candidates[0] || document.body;
  let bestScore = -1;
  candidates.forEach(function(el) {
    const textLen = (el.innerText || '').length;
    const linkLen = Array.from(el.querySelectorAll('a')).reduce(function(acc, a) {
      return acc + (a.innerText || '').length;
    }, 0);
    const linkDensity = textLen > 0 ? (linkLen / textLen) : 1;
    const score = textLen * (1 - Math.min(linkDensity, 0.85));
    if (score > bestScore) {
      bestScore = score;
      bestRoot = el;
    }
  });
  const paras = [];
  const SKIP = 'nav, aside, footer, form, [role="navigation"], [aria-hidden="true"], [hidden]';
  if (bestRoot) {
    bestRoot.querySelectorAll('h1, h2, h3, h4, p, li, blockquote').forEach(function(el) {
      try { if (el.closest(SKIP)) return; } catch (_) {}
      const tag = (el.tagName || 'p').toLowerCase();
      if ((tag === 'li' || tag === 'blockquote') && el.querySelector('p, li, blockquote')) return;
      const isHeading = tag.length === 2 && tag.charAt(0) === 'h';
      const t = (el.innerText || '').replace(/\s+/g, ' ').trim();
      if (isHeading ? (t.length >= 3 && t.length <= 200) : t.length >= 30) {
        paras.push(tag === 'li' ? ('• ' + t) : t);
      }
    });
  }
  const bylineMeta = document.querySelector('meta[name="author"], [rel="author"], .byline, .author');
  const siteMeta = document.querySelector('meta[property="og:site_name"]');
  return JSON.stringify({
    title: document.title || '',
    byline: bylineMeta ? (bylineMeta.getAttribute('content') || bylineMeta.innerText || '').trim() : '',
    siteName: siteMeta ? (siteMeta.getAttribute('content') || '').trim() : location.hostname.replace(/^www\./, ''),
    paragraphs: paras
  });
})();
"""
