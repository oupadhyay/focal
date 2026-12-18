package app.focal.engine.api

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

data class OriginOverrides(
    val origin: String,
    val blockAdsAndTrackers: Boolean = true,
    val forceDarkWebSurface: Boolean = false,
    val overridePublisherFonts: Boolean = false,
    val pageZoomPercent: Int = 100,
    val javascriptEnabled: Boolean = true,
    val desktopSite: Boolean = false,
    val autoReaderMode: Boolean = false,
    val readerThemeId: String? = null,
    val readerUseSerif: Boolean? = null,
    val readerFontSizeSp: Int? = null,
    val readerLineHeight: Float? = null,
    val hiddenCssSelectors: List<String> = emptyList(),
)

data class ReadableDocument(
    val url: String,
    val title: String,
    val byline: String?,
    val siteName: String?,
    val paragraphs: List<String>,
    val estimatedReadMinutes: Int,
) {
    val isSubstantive: Boolean
        get() = paragraphs.size >= 2 && paragraphs.sumOf { it.length } >= 240
}

data class IndexedDomParagraph(
    val paraId: Int,
    val text: String,
    val tagName: String = "p",
)

data class ActiveMediaSessionInfo(
    val title: String,
    val domain: String,
    val isPlaying: Boolean,
    val playbackRate: Float = 1.0f,
    val hasVideoElement: Boolean = false,
    val durationSec: Float = 0f,
    val currentTimeSec: Float = 0f,
)

enum class PageTranslationPhase {
    ORIGINAL,
    DOWNLOADING_MODEL,
    TRANSLATING,
    TRANSLATED,
    FAILED,
}

data class PageTranslationStatus(
    val phase: PageTranslationPhase = PageTranslationPhase.ORIGINAL,
    val sourceLanguageCode: String? = null,
    val targetLanguageCode: String? = null,
    val errorMessage: String? = null,
)

enum class PageLoadErrorKind {
    OFFLINE,
    DNS_FAILURE,
    TRANSIENT_NETWORK,
    CAPTIVE_PORTAL,
    NON_RETRYABLE_NETWORK,
    SSL_ERROR,
    HTTP_ERROR,
    RENDERER_CRASHED,
}

data class PageLoadError(
    val url: String,
    val domain: String,
    val errorCode: Int,
    val rawErrorName: String = "",
    val httpStatusCode: Int? = null,
    val kind: PageLoadErrorKind,
    val isRetryable: Boolean,
    val isAutoReloadEligible: Boolean,
    val isPostResubmission: Boolean = false,
    val navigationGeneration: Long = 0L,
    val occurredAtEpochMs: Long = 0L,
)

data class FindInPageState(
    val query: String = "",
    val activeMatchOrdinal: Int = 0,
    val numberOfMatches: Int = 0,
    val isDoneCounting: Boolean = true,
)

data class EngineSessionState(
    val sessionId: String,
    val isPrivate: Boolean = false,
    val spaceId: String? = null,
    val url: String = "",
    val domain: String = "",
    val title: String = "",
    val favicon: Bitmap? = null,
    val loadProgress: Int = 0,
    val isLoading: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isHttps: Boolean = true,
    val isReaderEligible: Boolean = false,
    val pageLanguageTag: String? = null,
    val translationStatus: PageTranslationStatus = PageTranslationStatus(),
    val blockedTrackersInSession: Long = 0L,
    val hasUnsentFormDraft: Boolean = false,
    val currentScaleFactor: Float = 1.0f,
    val activeMedia: ActiveMediaSessionInfo? = null,
    val activeOverrides: OriginOverrides? = null,
    val findInPageState: FindInPageState = FindInPageState(),
    val isElementZapperActive: Boolean = false,
    val loadError: PageLoadError? = null,
)

data class EngineTelemetryState(
    val loadProgress: Int = 0,
    val currentScaleFactor: Float = 1.0f,
    val minScaleFactor: Float = 1.0f,
    val blockedTrackersInSession: Long = 0L,
)

sealed interface EngineSessionEvent {
    data class AnchorLongPressed(
        val rawUrl: String,
        val anchorTitle: String?,
        val touchXRatio: Float,
        val touchYRatio: Float,
        val imageUrl: String? = null,
    ) : EngineSessionEvent

    data class ScrollDeltaChanged(
        val scrollY: Int,
        val deltaY: Int,
        val timestampMs: Long = 0L,
        val isTouchActive: Boolean = false,
    ) : EngineSessionEvent

    data class ScrollTouchStateChanged(
        val isTouching: Boolean,
    ) : EngineSessionEvent

    data class PullToRefreshGesture(
        val rawPullDp: Float,
        val isActive: Boolean,
        val released: Boolean,
    ) : EngineSessionEvent

    data class NavigationCommitted(
        val url: String,
        val isMainFrame: Boolean,
    ) : EngineSessionEvent

    data class PageLoaded(
        val url: String,
    ) : EngineSessionEvent

    data class MainFrameLoadFailed(
        val error: PageLoadError,
    ) : EngineSessionEvent

    data class RenderProcessGone(
        val didCrash: Boolean,
        val lastUrl: String,
    ) : EngineSessionEvent

    data class DownloadRequested(
        val url: String,
        val mimeType: String?,
        val contentLength: Long,
        val userAgent: String? = null,
        val contentDisposition: String? = null,
        val refererUrl: String? = null,
        val suggestedFileName: String? = null,
    ) : EngineSessionEvent

    data class InlineDownloadReady(
        val tempFilePath: String,
        val fileName: String?,
        val mimeType: String?,
        val originDomain: String,
        val byteCount: Long,
    ) : EngineSessionEvent

    data class DownloadFailed(
        val fileName: String?,
        val reason: String,
    ) : EngineSessionEvent

    data class FileChooserRequested(
        val mimeTypes: List<String>,
        val allowMultiple: Boolean,
        val onResult: (List<Uri>?) -> Unit,
    ) : EngineSessionEvent

    data class SitePermissionRequested(
        val origin: String,
        val resources: List<String>,
        val onDecision: (Boolean) -> Unit,
    ) : EngineSessionEvent

    data class ElementZapped(
        val origin: String,
        val cssSelector: String,
    ) : EngineSessionEvent
}

/**
 * Main-frame navigation request offered synchronously to the host app so native Android App Links
 * (e.g., Google Play Store, YouTube, Spotify) and safe external URI schemes (`market://`, `intent://`,
 * `mailto:`, `tel:`) can be handed off cleanly before WebView renders a fallback page.
 */
data class ExternalAppNavigationRequest(
    val url: String,
    val currentUrl: String,
    val isCustomScheme: Boolean,
    val hasUserGesture: Boolean,
    val isRedirect: Boolean,
)

/**
 * Dual-seam Browser Engine abstraction (`System WebView` in v1 -> `Mozilla GeckoView` in Phase 2).
 */
interface BrowserEngine {
    /** Pre-warms engine Zygote and spare off-screen session on idle frame after first paint. */
    fun warmup()

    /** Creates an isolated session; when [isPrivate] is `true`, binds to ephemeral storage (`◎`). */
    fun createSession(isPrivate: Boolean = false, spaceId: String? = null): EngineSession

    /**
     * Creates a live Link Peek preview session that can be promoted instantaneously into a full
     * browser tab with zero network reload when the user taps Open or pulls up on the peek card.
     */
    fun createLinkPeekSession(isPrivate: Boolean = false, spaceId: String? = null): EngineSession =
        createSession(isPrivate = isPrivate, spaceId = spaceId)

    /** Hints the engine to speculatively prefetch [url] for faster navigation. */
    fun prefetchUrl(url: String) {}

    /** Pauses or resumes global JS/layout timers across all sessions when the app backgrounds without active media. */
    fun setGlobalTimersPaused(paused: Boolean) {}

    /** Releases standby pooled engine resources under Android memory pressure or backgrounding. */
    fun trimMemory() {}

    /**
     * Releases standby pooled engine resources according to Android's
     * [android.content.ComponentCallbacks2] trim [level].
     */
    fun trimMemory(level: Int) {
        trimMemory()
    }

    /** Wipes ephemeral cookies, `localStorage`, IndexedDB, and HTTP cache for Private Aperture `◎`. */
    fun clearEphemeralData()

    /** Wipes in-memory HTTPS-First HTTP-only fallback exceptions across regular and private sessions. */
    fun clearHttpsFirstExceptions() {}

    fun shutdown()
}

interface EngineSession {
    val sessionId: String
    val isPrivate: Boolean
    val spaceId: String?
    val state: StateFlow<EngineSessionState>
    val telemetry: StateFlow<EngineTelemetryState>
        get() = kotlinx.coroutines.flow.MutableStateFlow(EngineTelemetryState())
    val events: SharedFlow<EngineSessionEvent>

    fun loadUrl(url: String, headers: Map<String, String> = emptyMap())
    fun reload()
    fun retryFailedLoad(expectedGeneration: Long? = null): Boolean {
        reload()
        return true
    }
    fun stopLoading()
    fun goBack(): Boolean
    fun goForward(): Boolean

    fun setSiteOverrides(overrides: OriginOverrides)
    fun extractReadableArticle(onResult: (ReadableDocument) -> Unit)
    fun indexDomParagraphs(onResult: (List<IndexedDomParagraph>) -> Unit)
    fun scrollToGroundedParagraph(paraId: Int)
    fun checkHasUnsentFormInput(onResult: (Boolean) -> Unit)

    fun translatePageInPlace(targetLanguageCode: String? = null) {}
    fun restoreOriginalPageLanguage() {}
    fun capturePreviewBitmap(maxWidthPx: Int = 720, onResult: (Bitmap?) -> Unit) {
        onResult(null)
    }

    /**
     * Captures a viewport preview bitmap, optionally preferring hardware GPU
     * [android.view.PixelCopy] strictly when no overlay chrome obscures the WebView surface.
     */
    fun capturePreviewBitmap(
        maxWidthPx: Int = 720,
        preferHardwarePixelCopy: Boolean,
        onResult: (Bitmap?) -> Unit,
    ) {
        capturePreviewBitmap(maxWidthPx = maxWidthPx, onResult = onResult)
    }

    /**
     * Captures a high-resolution scrolling full-page screenshot stitched off the UI thread.
     * Falls back cleanly to a single viewport capture when the page fits within one screen.
     */
    fun captureFullPageScreenshot(maxHeightPx: Int = 12_000, onResult: (Bitmap?) -> Unit) {
        capturePreviewBitmap(maxWidthPx = 1080, onResult = onResult)
    }

    /**
     * Creates a native Android [android.print.PrintDocumentAdapter] for one-tap Print / Save as PDF.
     */
    fun createPrintAdapter(documentName: String): android.print.PrintDocumentAdapter? = null

    fun setPlaybackRate(rate: Float)
    fun setMediaPlaying(playing: Boolean)
    fun requestElementFullscreenOrPip()
    fun findInPage(query: String)
    fun findNext(forward: Boolean) {}
    fun clearFindInPage()

    fun setGlobalPrivacyControl(enabled: Boolean) {}
    fun setDeAmpEnabled(enabled: Boolean) {}
    fun setPasskeysEnabled(enabled: Boolean) {}
    fun setBlockCookieBanners(enabled: Boolean) {}
    fun setHttpsFirstEnabled(enabled: Boolean) {}
    fun setBottomChromeInsetPx(insetPx: Int) {}
    fun setPullToRefreshEnabled(enabled: Boolean) {}
    fun setExternalAppNavigationInterceptor(interceptor: ((ExternalAppNavigationRequest) -> Boolean)?) {}
    fun setElementZapperActive(active: Boolean) {}
    fun getHistoryBackPreview(): Bitmap? = null
    fun getHistoryForwardPreview(): Bitmap? = null

    fun getCookieHeader(url: String): String? = null

    fun setForegroundActive(active: Boolean) {}
    fun saveNavigationState(): Bundle? = null
    fun restoreNavigationState(state: Bundle): Boolean = false
    fun trimMemory() {}

    fun dispose()
}
