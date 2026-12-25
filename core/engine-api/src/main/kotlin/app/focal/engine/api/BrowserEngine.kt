package app.focal.engine.api

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import java.net.URI
import java.util.Locale

enum class SiteThemeMode {
    AUTO,
    LIGHT,
    DARK,
    ;

    companion object {
        fun fromStorage(raw: String?): SiteThemeMode = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "LIGHT" -> LIGHT
            "DARK" -> DARK
            else -> AUTO
        }
    }
}

data class OriginOverrides(
    val origin: String,
    val blockAdsAndTrackers: Boolean = true,
    val siteThemeMode: SiteThemeMode = SiteThemeMode.AUTO,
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

/**
 * Pure-JVM canonical origin key normalizer shared across engine, UI, and repository layers.
 */
object OriginKeyNormalizer {
    private const val HTTP_PREFIX = "http://"
    private const val HTTPS_PREFIX = "https://"

    fun normalize(raw: String?): String =
        raw.orEmpty().trim().lowercase(Locale.ROOT).removePrefix("www.")

    fun normalizeFromUrl(url: String?): String {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val prefixLen = when {
            trimmed.startsWith(HTTPS_PREFIX, ignoreCase = true) -> HTTPS_PREFIX.length
            trimmed.startsWith(HTTP_PREFIX, ignoreCase = true) -> HTTP_PREFIX.length
            else -> return ""
        }
        if (trimmed.length <= prefixLen) return ""

        val uriHost = try {
            val parsed = URI(trimmed)
            if (parsed.port > 65535) return ""
            val host = parsed.host?.takeIf { it.isNotBlank() }
            if (host != null && host.startsWith('[') && !isValidBracketedIpv6Host(host)) {
                return ""
            }
            host
        } catch (_: Exception) {
            null
        }
        val rawHost = uriHost ?: extractAuthorityHostFallback(trimmed.substring(prefixLen)) ?: return ""
        return normalize(rawHost)
    }

    private fun extractAuthorityHostFallback(afterScheme: String): String? {
        val authorityEnd = findAuthorityEnd(afterScheme)
        val authority = afterScheme.substring(0, authorityEnd)
        if (authority.isEmpty()) return null
        val atIdx = authority.lastIndexOf('@')
        val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority
        if (hostPort.isEmpty()) return null

        for (ch in hostPort) {
            if (ch <= ' ' || ch == '\u007F' || ch.isWhitespace() || Character.isSpaceChar(ch)) return null
        }

        val (rawHost, rawPort) = splitHostAndPort(hostPort) ?: return null
        if (rawHost.isEmpty()) return null
        if (rawPort != null && !isValidOptionalPort(rawPort)) return null

        if (rawHost.startsWith('[')) {
            if (!isValidBracketedIpv6Host(rawHost)) return null
        } else {
            for (ch in rawHost) {
                if (!isValidRegularHostChar(ch)) return null
            }
        }
        return rawHost
    }

    private fun isValidBracketedIpv6Host(host: String): Boolean =
        host.startsWith('[') &&
            host.endsWith(']') &&
            host.length > 2 &&
            isValidIpv6Literal(host.substring(1, host.length - 1))

    private fun isValidIpv6Literal(inner: String): Boolean {
        if (inner.isEmpty() || !inner.contains(':')) return false
        val pctIdx = inner.indexOf('%')
        val addrPart = if (pctIdx >= 0) inner.substring(0, pctIdx) else inner
        val zonePart = if (pctIdx >= 0) inner.substring(pctIdx) else null
        if (addrPart.isEmpty() || !addrPart.contains(':')) return false
        for (ch in addrPart) {
            val ok = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' || ch == ':' || ch == '.'
            if (!ok) return false
        }
        if (zonePart != null) {
            if (!zonePart.startsWith("%25") || zonePart.length <= 3) return false
            for (i in 3 until zonePart.length) {
                val ch = zonePart[i]
                val ok = ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z' ||
                    ch == '-' || ch == '.' || ch == '_' || ch == '~'
                if (!ok) return false
            }
        }
        return true
    }

    private fun isValidRegularHostChar(ch: Char): Boolean =
        ch in 'a'..'z' ||
            ch in 'A'..'Z' ||
            ch in '0'..'9' ||
            ch == '-' ||
            ch == '.' ||
            ch == '_' ||
            (ch.code >= 0x80 && !ch.isWhitespace() && !Character.isSpaceChar(ch) && !ch.isISOControl())

    private fun findAuthorityEnd(afterScheme: String): Int {
        for (i in afterScheme.indices) {
            when (afterScheme[i]) {
                '/', '?', '#', '\\' -> return i
            }
        }
        return afterScheme.length
    }

    private fun splitHostAndPort(hostPort: String): Pair<String, String?>? {
        if (hostPort.startsWith('[')) {
            val closeIdx = hostPort.indexOf(']')
            if (closeIdx <= 1) return null
            val host = hostPort.substring(0, closeIdx + 1)
            val rest = hostPort.substring(closeIdx + 1)
            return when {
                rest.isEmpty() -> host to null
                rest.startsWith(':') -> host to rest.substring(1)
                else -> null
            }
        }
        val colonIdx = hostPort.indexOf(':')
        if (colonIdx < 0) return hostPort to null
        if (hostPort.indexOf(':', colonIdx + 1) >= 0) return null
        return hostPort.substring(0, colonIdx) to hostPort.substring(colonIdx + 1)
    }

    private fun isValidOptionalPort(port: String): Boolean {
        if (port.isEmpty()) return true
        for (ch in port) {
            if (ch !in '0'..'9') return false
        }
        val stripped = port.trimStart('0').ifEmpty { "0" }
        if (stripped.length > 5) return false
        val value = stripped.toIntOrNull() ?: return false
        return value in 0..65535
    }
}

/**
 * Synchronous, non-blocking, thread-safe lookup of persisted (or ephemeral Private Aperture)
 * per-origin overrides, used by browser engines before navigation without coupling to Room.
 */
fun interface OriginOverrideLookup {
    fun getOverridesForOrigin(rawOrigin: String): OriginOverrides?
}

enum class ReaderBlockKind {
    HEADING_1,
    HEADING_2,
    HEADING_3,
    QUOTE,
    LIST_ITEM,
    ORDERED_LIST_ITEM,
    PARAGRAPH,
}

data class ReaderBlock(
    val kind: ReaderBlockKind,
    val text: String,
    val orderIndex: Int? = null,
)

data class ReadableDocument(
    val url: String,
    val title: String,
    val byline: String?,
    val siteName: String?,
    val paragraphs: List<String>,
    val estimatedReadMinutes: Int,
    val blocks: List<ReaderBlock> = emptyList(),
) {
    val effectiveBlocks: List<ReaderBlock>
        get() = if (blocks.isNotEmpty()) {
            blocks
        } else {
            paragraphs.map { ReaderBlock(kind = ReaderBlockKind.PARAGRAPH, text = it) }
        }

    val isSubstantive: Boolean
        get() = effectiveBlocks.size >= 2 && effectiveBlocks.sumOf { it.text.length } >= 240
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
        /** The tab has shown no page yet, so it stays empty once the download starts. */
        val isFromEmptyTab: Boolean = false,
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

    /** The page called `window.close()`, or this window turned out to be an ad. */
    data object CloseWindowRequested : EngineSessionEvent

    /** Focal refused to open a window this page asked for because its address is an ad. */
    data class PopupBlocked(val domain: String) : EngineSessionEvent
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

/** Addresses are absolute. A page chooses all of these values, so check them before use. */
data class WebAppLinks(
    val manifestUrl: String? = null,
    val iconUrl: String? = null,
    val name: String? = null,
)

/** One entry of a tab's back/forward list, addressed by its signed distance from the current page. */
data class NavigationHistoryItem(
    val offset: Int,
    val title: String,
    val url: String,
)

/**
 * Blocking page prompt (`alert`, `confirm`, `prompt`, `beforeunload`, HTTP authentication) shown by
 * the host in Focal's own sheet. The renderer is suspended until exactly one answer is delivered.
 */
sealed interface PagePromptRequest {
    /** Page origin or server host shown to the user. Never page-controlled free text. */
    val source: String

    /** Answers the prompt negatively. Safe to call more than once. */
    fun dismiss()

    data class JavaScriptDialog(
        override val source: String,
        val kind: Kind,
        val message: String,
        val defaultValue: String = "",
        val onResult: (confirmed: Boolean, text: String?) -> Unit,
        /** Set once a page keeps opening dialogs. Stops them until the next page load. */
        val onBlockFurther: (() -> Unit)? = null,
    ) : PagePromptRequest {
        enum class Kind { ALERT, CONFIRM, PROMPT, BEFORE_UNLOAD }

        override fun dismiss() = onResult(false, null)
    }

    data class HttpAuthentication(
        override val source: String,
        val realm: String,
        val isSecure: Boolean,
        val onResult: (username: String, password: String) -> Unit,
        val onCancel: () -> Unit,
    ) : PagePromptRequest {
        override fun dismiss() = onCancel()
    }
}

/**
 * Window-level services a foreground tab needs from its host. Attached only while the tab is on
 * screen, so background tabs can never take over the display or block on a prompt nobody can see.
 */
interface EngineSessionUiHost {
    /** Shows [view] over the whole window. Call [requestExit] to leave (back gesture, tab switch). */
    fun onEnterFullscreen(view: View, requestExit: () -> Unit)

    /** Size of the fullscreen video in its own pixels. Not called for fullscreen content without video. */
    fun onFullscreenVideoSize(width: Int, height: Int) {}

    fun onExitFullscreen()

    fun onPagePrompt(request: PagePromptRequest)
}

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

    /** Deletes cookies and stored data for one site only. */
    fun clearSiteData(domain: String, isPrivate: Boolean, onDone: () -> Unit = {}) {
        onDone()
    }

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

    /**
     * Downloads for the tab's host, each delivered once. Unlike [events], these wait for a collector:
     * a file link from another app can answer before the new tab is on screen.
     */
    val downloadRequests: Flow<EngineSessionEvent.DownloadRequested>
        get() = events.filterIsInstance()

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

    /** Lets the user pinch to zoom on pages that turn it off. Turning it off applies from the next page load. */
    fun setZoomOnEveryPage(enabled: Boolean) {}
    fun setBottomChromeInsetPx(insetPx: Int) {}
    fun setPullToRefreshEnabled(enabled: Boolean) {}
    fun setExternalAppNavigationInterceptor(interceptor: ((ExternalAppNavigationRequest) -> Boolean)?) {}
    fun setElementZapperActive(active: Boolean) {}
    fun getHistoryBackPreview(): Bitmap? = null
    fun getHistoryForwardPreview(): Bitmap? = null

    fun getCookieHeader(url: String): String? = null

    /** Text of the link that points to [url], or of the control the user just used, plus the text around it. */
    fun describeLink(url: String, onResult: (String?) -> Unit) = onResult(null)

    /** What the current page says about itself as an app. */
    fun readWebAppLinks(onResult: (WebAppLinks) -> Unit) = onResult(WebAppLinks())

    /** Attaches fullscreen and prompt services while this session is the visible tab. */
    fun setUiHost(host: EngineSessionUiHost?) {}

    /** Calls [onReady] on the main thread once the page is ready to draw its current content. */
    fun whenReadyToDraw(onReady: () -> Unit) = onReady()

    /**
     * Enables real `window.open()` / `target="_blank"` windows. [handler] adopts the new session as
     * a tab. While `null`, such links open in this session, as before.
     */
    fun setPopupWindowHandler(handler: ((popup: EngineSession) -> Unit)?) {}

    /** Snapshot of the back/forward list, oldest first. The current page has `offset == 0`. */
    fun getNavigationHistory(): List<NavigationHistoryItem> = emptyList()

    fun goToHistoryOffset(offset: Int): Boolean = when {
        offset < 0 -> goBack()
        offset > 0 -> goForward()
        else -> false
    }

    fun setForegroundActive(active: Boolean) {}
    fun saveNavigationState(): Bundle? = null
    fun restoreNavigationState(state: Bundle): Boolean = false
    fun restoreNavigationState(state: Bundle, expectedUrl: String?): Boolean =
        restoreNavigationState(state)
    fun trimMemory() {}

    fun dispose()
}
