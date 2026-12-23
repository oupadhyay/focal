package app.focal.adblock

import android.util.Base64
import android.webkit.WebResourceResponse
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Decision produced by [AdblockController.checkNetworkRequest] for a subresource or navigation URL.
 *
 * @property matched `true` when the network request matched a blocking rule (and was not allowlisted).
 * @property important `true` when matched by an `$important` rule overriding `@@` exceptions.
 * @property redirectBody Optional surrogate `data:<mime>;base64,...` payload when matched by `$redirect=`.
 */
data class BlockDecision(
    val matched: Boolean,
    val important: Boolean = false,
    val redirectBody: String? = null,
) {
    companion object {
        /** Shared zero-allocation singleton returned on allowed requests. */
        val ALLOW = BlockDecision(matched = false)

        /** Shared zero-allocation singleton returned on standard non-redirect blocks. */
        val BLOCK = BlockDecision(matched = true, important = false, redirectBody = null)

        /** Shared zero-allocation singleton returned on `$important` non-redirect blocks. */
        val BLOCK_IMPORTANT = BlockDecision(matched = true, important = true, redirectBody = null)
    }
}

/**
 * Output of `"Where Does This Go"` URL canonicalization.
 *
 * @property cleanUrl Canonical URL with known cross-site tracking query parameters removed.
 * @property strippedParams Lowercase canonical names of stripped parameters in encounter order.
 */
data class CleanedUrlResult(
    val cleanUrl: String,
    val strippedParams: List<String>,
)

/**
 * Thread-safe ad/tracker network blocker, pre-paint cosmetic CSS provider, and URL cleaner.
 *
 * Designed to be invoked directly from `WebViewClient.shouldInterceptRequest` background
 * Chromium network worker threads without main-thread hops or GC churn.
 */
interface AdblockController {
    val totalBlockedCount: StateFlow<Long>

    /** Monotonic generation incremented whenever filter lists reload so WebView cosmetic CSS caches invalidate. */
    val filterRulesGeneration: StateFlow<Long>
        get() = DEFAULT_RULES_GENERATION

    fun checkNetworkRequest(requestUrl: String, sourceUrl: String, resourceType: String): BlockDecision

    /**
     * Evaluates a subresource or navigation URL, optionally including curated cookie-banner CMP
     * blocking rules when [includeCookieBanners] is `true`. Defaults to delegating to the 3-arg
     * overload so existing implementations and test doubles remain source-compatible.
     */
    fun checkNetworkRequest(
        requestUrl: String,
        sourceUrl: String,
        resourceType: String,
        includeCookieBanners: Boolean,
    ): BlockDecision = checkNetworkRequest(requestUrl, sourceUrl, resourceType)

    fun cosmeticCssForUrl(url: String): String

    /**
     * Computes pre-paint cosmetic hide CSS rules for [url], optionally including curated O(1)
     * cookie-banner CMP hide selectors when [includeCookieBanners] is `true`.
     */
    fun cosmeticCssForUrl(url: String, includeCookieBanners: Boolean): String = cosmeticCssForUrl(url)

    /**
     * Evaluates generic cosmetic hide rules against observed DOM `class` and `id` tokens on [url],
     * returning newline-delimited `selector { display: none !important; }` rules (or `""` when none
     * match or `$generichide` applies). Defaults to `""` so mocks and test doubles remain compatible.
     */
    fun cosmeticCssForClassesAndIds(
        url: String,
        classes: List<String>,
        ids: List<String>,
    ): String = ""

    /**
     * Evaluates generic cosmetic hide rules against observed DOM `class` and `id` tokens on [url],
     * optionally including curated cookie-banner CMP hide rules when [includeCookieBanners] is `true`.
     */
    fun cosmeticCssForClassesAndIds(
        url: String,
        classes: List<String>,
        ids: List<String>,
        includeCookieBanners: Boolean,
    ): String = cosmeticCssForClassesAndIds(url, classes, ids)

    fun cleanTrackingUrl(rawUrl: String): CleanedUrlResult

    /** Unwraps Google/Bing AMP viewer/cache URLs and AMP query flags into canonical publisher URLs. */
    fun deampUrl(rawUrl: String): DeAmpResult = AmpUrlCleaner.deampUrl(rawUrl)

    companion object {
        private val DEFAULT_RULES_GENERATION = kotlinx.coroutines.flow.MutableStateFlow(0L)
    }
}

/**
 * Zero-allocation static response constants and helpers for `WebViewClient.shouldInterceptRequest`.
 */
object AdblockWebResponses {
    /** Shared 0-byte payload constant for dummy blocked responses. */
    val EMPTY_RESPONSE_BYTES: ByteArray = ByteArray(0)

    /**
     * Permissive CORS headers so a page can read a `$redirect` surrogate from another origin.
     */
    val SURROGATE_HEADERS: Map<String, String> = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Methods" to "GET, POST, OPTIONS, HEAD",
        "Cache-Control" to "no-store",
    )

    /**
     * Stateless, lock-free [InputStream] that immediately signals EOF (`-1`).
     *
     * Unlike `ByteArrayInputStream`, `read()` has no `synchronized` monitor lock, eliminating
     * thread contention across concurrent Chromium network I/O workers, and `close()` is a safe no-op
     * so a single [WebResourceResponse] singleton can be reused across every blocked request.
     */
    object ZeroAllocationEmptyInputStream : InputStream() {
        override fun read(): Int = -1
        override fun read(b: ByteArray, off: Int, len: Int): Int = if (len == 0) 0 else -1
        override fun available(): Int = 0
        override fun close() = Unit
    }

    /**
     * Status and headers of a blocked request. The request must fail, as it does in other content
     * blockers: sites handle a failed request, but an empty `200 OK` breaks code that parses the body
     * (nba.com failed to parse one as JSON). An error status makes scripts, styles and
     * images fail. Without an `Access-Control-Allow-Origin` header, `fetch` and XHR to another origin
     * fail with a network error.
     *
     * A frame gets an empty page instead, because WebView would show its error page in the ad slot.
     */
    internal fun blockedStatus(isFrame: Boolean): Pair<Int, String> =
        if (isFrame) 200 to "OK" else 403 to "Blocked"

    internal val BLOCKED_HEADERS: Map<String, String> = mapOf("Cache-Control" to "no-store")

    /**
     * Shared blocked responses, created lazily (`PUBLICATION`) so JVM unit tests without Android
     * framework mocks can load [AdblockWebResponses] while Android reuses one instance of each.
     */
    private val blockedResource: WebResourceResponse by lazy(LazyThreadSafetyMode.PUBLICATION) {
        createBlockedResponse(mimeType = "text/plain", isFrame = false)
    }

    private val blockedFrame: WebResourceResponse by lazy(LazyThreadSafetyMode.PUBLICATION) {
        createBlockedResponse(mimeType = "text/html", isFrame = true)
    }

    private fun createBlockedResponse(mimeType: String, isFrame: Boolean): WebResourceResponse {
        val (status, reason) = blockedStatus(isFrame)
        return WebResourceResponse(mimeType, "utf-8", status, reason, BLOCKED_HEADERS, ZeroAllocationEmptyInputStream)
    }

    /**
     * Converts a [BlockDecision] into a [WebResourceResponse] for `shouldInterceptRequest`,
     * returning `null` when allowed (`matched == false`) so WebView proceeds with normal network I/O.
     */
    fun toWebResourceResponse(decision: BlockDecision, resourceType: String): WebResourceResponse? {
        if (!decision.matched) return null

        val isFrame =
            RustAdblockBridge.resourceTypeToCode(resourceType) == RustAdblockBridge.RESOURCE_TYPE_SUBDOCUMENT
        val blocked = if (isFrame) blockedFrame else blockedResource
        val redirectUri = decision.redirectBody
        if (redirectUri.isNullOrEmpty()) return blocked

        val parsed = parseBase64DataUri(redirectUri) ?: return blocked
        return WebResourceResponse(
            parsed.first,
            "utf-8",
            200,
            "OK",
            SURROGATE_HEADERS,
            ByteArrayInputStream(parsed.second),
        )
    }

    internal fun parseBase64DataUri(dataUri: String): Pair<String, ByteArray>? {
        if (!dataUri.startsWith("data:", ignoreCase = true)) return null
        val commaIdx = dataUri.indexOf(',')
        if (commaIdx <= 5) return null

        val header = dataUri.substring(5, commaIdx)
        val payload = dataUri.substring(commaIdx + 1)
        val isBase64 = header.endsWith(";base64", ignoreCase = true)
        val mimeType = header
            .substringBefore(';')
            .ifBlank { "text/plain" }

        val bytes = if (isBase64) {
            try {
                java.util.Base64.getDecoder().decode(payload)
            } catch (_: IllegalArgumentException) {
                try {
                    Base64.decode(payload, Base64.DEFAULT)
                } catch (_: Throwable) {
                    return null
                }
            }
        } else {
            payload.toByteArray(Charsets.UTF_8)
        }
        return mimeType to bytes
    }
}
