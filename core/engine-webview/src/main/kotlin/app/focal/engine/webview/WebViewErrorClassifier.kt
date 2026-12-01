package app.focal.engine.webview

import android.net.http.SslError
import android.webkit.WebViewClient
import app.focal.engine.api.PageLoadError
import app.focal.engine.api.PageLoadErrorKind
import java.net.URI
import java.util.Locale

/**
 * Pure-JVM classifier translating Android Chromium `WebView` main-frame load errors,
 * TLS/SSL failures, and renderer crashes into typed [PageLoadError] values.
 *
 * Why `description` MUST be inspected before `errorCode`:
 * Android's Chromium `WebView` maps both transient network failures (e.g. `ERR_NETWORK_CHANGED`,
 * `ERR_INTERNET_DISCONNECTED`, `ERR_QUIC_PROTOCOL_ERROR`, `ERR_ADDRESS_UNREACHABLE`,
 * `ERR_TUNNEL_CONNECTION_FAILED`) AND non-transient/policy failures (e.g. `ERR_ABORTED`,
 * `ERR_CLEARTEXT_NOT_PERMITTED`, `ERR_BLOCKED_BY_CLIENT`, `ERR_BLOCKED_BY_ORB`,
 * `ERR_CACHE_MISS`, `ERR_UNKNOWN_URL_SCHEME`) onto `WebViewClient.ERROR_UNKNOWN` (`-1`).
 * Classifying the Chromium `ERR_*` token first avoids false auto-reloads on permanent errors
 * while enabling accurate offline/transient recovery for genuine flakes.
 *
 * Important HTTP error policy:
 * `WebViewClient.onReceivedHttpError` fires for normal HTTP 4xx/5xx server responses (e.g.
 * GitHub 404, Cloudflare 503 challenges, login 401/403 pages) that already render full server HTML.
 * Replacing those responses with a native error canvas would break custom server error pages and
 * interactive challenges, so `onReceivedHttpError` must NOT overwrite `EngineSessionState.loadError`
 * or trigger automatic reloads.
 */
object WebViewErrorClassifier {

    private val CHROMIUM_ERR_TOKEN_REGEX = Regex(
        """(?:net::)?(ERR_[A-Z0-9_]+)""",
        RegexOption.IGNORE_CASE,
    )

    private const val ERR_ABORTED = "ERR_ABORTED"
    private const val ERR_CACHE_MISS = "ERR_CACHE_MISS"

    private val OFFLINE_TOKENS: Set<String> = setOf(
        "ERR_INTERNET_DISCONNECTED",
        "ERR_ADDRESS_UNREACHABLE",
    )

    private val DNS_TOKENS: Set<String> = setOf(
        "ERR_NAME_NOT_RESOLVED",
        "ERR_DNS_TIMED_OUT",
        "ERR_NAME_RESOLUTION_FAILED",
    )

    private val TRANSIENT_TOKENS: Set<String> = setOf(
        "ERR_NETWORK_CHANGED",
        "ERR_CONNECTION_TIMED_OUT",
        "ERR_TIMED_OUT",
        "ERR_CONNECTION_RESET",
        "ERR_CONNECTION_CLOSED",
        "ERR_CONNECTION_ABORTED",
        "ERR_CONNECTION_REFUSED",
        "ERR_QUIC_PROTOCOL_ERROR",
        "ERR_TUNNEL_CONNECTION_FAILED",
        "ERR_SOCKET_NOT_CONNECTED",
        "ERR_PROXY_CONNECTION_FAILED",
        "ERR_HTTP2_PROTOCOL_ERROR",
    )

    private val NON_RETRYABLE_TOKENS: Set<String> = setOf(
        "ERR_CLEARTEXT_NOT_PERMITTED",
        "ERR_BLOCKED_BY_CLIENT",
        "ERR_BLOCKED_BY_RESPONSE",
        "ERR_BLOCKED_BY_ORB",
        "ERR_UNKNOWN_URL_SCHEME",
        "ERR_FILE_NOT_FOUND",
        "ERR_INVALID_URL",
        "ERR_TOO_MANY_REDIRECTS",
        "ERR_UNSAFE_REDIRECT",
        "ERR_UNSAFE_PORT",
        "ERR_CONTENT_DECODING_FAILED",
        "ERR_RESPONSE_HEADERS_TOO_BIG",
        "ERR_INSECURE_RESPONSE",
        "ERR_FAILED",
    )

    private val PERMANENT_INVALID_URL_TOKENS: Set<String> = setOf(
        "ERR_UNKNOWN_URL_SCHEME",
        "ERR_INVALID_URL",
        "ERR_UNSAFE_PORT",
    )

    /**
     * Returns `true` when [url] represents an internal WebView/Chromium error document or an
     * empty/blank commit URL that must never overwrite `EngineSessionState.url`, pollute History,
     * trigger Dark Reader, or be captured as a tab preview screenshot.
     *
     * Explicitly returns `false` for `about:blank` and valid `http(s)://` URLs.
     */
    fun isInternalErrorPageUrl(url: String?): Boolean {
        val trimmed = url?.trim() ?: return true
        if (trimmed.isEmpty()) return true
        val lower = trimmed.lowercase(Locale.ROOT)
        return lower.startsWith("chrome-error://") ||
            lower.startsWith("about:neterror") ||
            lower.startsWith("data:text/html")
    }

    /**
     * Extracts the canonical uppercase Chromium `ERR_*` token from an Android WebView
     * `WebResourceError.description` (e.g. `"net::ERR_NETWORK_CHANGED"` -> `"ERR_NETWORK_CHANGED"`),
     * or returns `""` if no recognizable Chromium error token is present.
     */
    fun extractChromiumErrorToken(description: CharSequence?): String {
        if (description.isNullOrBlank()) return ""
        val match = CHROMIUM_ERR_TOKEN_REGEX.find(description) ?: return ""
        return match.groupValues[1].uppercase(Locale.ROOT)
    }

    /**
     * Classifies a main-frame `onReceivedError` callback, returning `null` for benign cancelled
     * navigations (`net::ERR_ABORTED`) so user-cancelled or superseded loads do not flash an error
     * screen.
     */
    fun classifyMainFrameErrorOrNull(
        url: String,
        errorCode: Int,
        description: String?,
        method: String?,
        navigationGeneration: Long,
        nowEpochMs: Long,
    ): PageLoadError? {
        val token = extractChromiumErrorToken(description)
        if (token == ERR_ABORTED) return null
        return classifyMainFrameError(
            url = url,
            errorCode = errorCode,
            description = description,
            method = method,
            navigationGeneration = navigationGeneration,
            nowEpochMs = nowEpochMs,
        )
    }

    /**
     * Classifies a main-frame Chromium WebView load error into a [PageLoadError].
     *
     * Enforces strict POST safety: non-GET requests (POST, PUT, PATCH, DELETE, etc.) are NEVER
     * marked [PageLoadError.isAutoReloadEligible].
     */
    fun classifyMainFrameError(
        url: String,
        errorCode: Int,
        description: String?,
        method: String?,
        navigationGeneration: Long,
        nowEpochMs: Long,
    ): PageLoadError {
        val token = extractChromiumErrorToken(description)
        val normalizedMethod = method?.trim()?.uppercase(Locale.ROOT).orEmpty()
        val isGetMethod = normalizedMethod.isEmpty() || normalizedMethod == "GET"
        val isPostMethod = normalizedMethod == "POST"
        val domain = extractDomainPureJvm(url)
        val rawErrorName = when {
            token.isNotEmpty() -> "net::$token"
            !description.isNullOrBlank() -> description.trim()
            else -> fallbackErrorCodeName(errorCode)
        }

        val kind: PageLoadErrorKind
        val isRetryable: Boolean
        val baseAutoReloadEligible: Boolean
        var isPostResubmission = isPostMethod

        when {
            token == ERR_CACHE_MISS -> {
                kind = PageLoadErrorKind.NON_RETRYABLE_NETWORK
                isRetryable = true
                baseAutoReloadEligible = false
                isPostResubmission = true
            }

            token == ERR_ABORTED -> {
                kind = PageLoadErrorKind.NON_RETRYABLE_NETWORK
                isRetryable = true
                baseAutoReloadEligible = false
            }

            token in NON_RETRYABLE_TOKENS -> {
                kind = PageLoadErrorKind.NON_RETRYABLE_NETWORK
                isRetryable = token !in PERMANENT_INVALID_URL_TOKENS
                baseAutoReloadEligible = false
            }

            token in OFFLINE_TOKENS -> {
                kind = PageLoadErrorKind.OFFLINE
                isRetryable = true
                baseAutoReloadEligible = isGetMethod
            }

            token in DNS_TOKENS -> {
                kind = PageLoadErrorKind.DNS_FAILURE
                isRetryable = true
                baseAutoReloadEligible = isGetMethod
            }

            token in TRANSIENT_TOKENS -> {
                kind = PageLoadErrorKind.TRANSIENT_NETWORK
                isRetryable = true
                baseAutoReloadEligible = isGetMethod
            }

            token.startsWith("ERR_CERT_") || token.startsWith("ERR_SSL_") -> {
                kind = PageLoadErrorKind.SSL_ERROR
                isRetryable = true
                baseAutoReloadEligible = false
            }

            else -> {
                // Fallback to legacy WebViewClient.ERROR_* code when description carries no known ERR_* token.
                when (errorCode) {
                    WebViewClient.ERROR_HOST_LOOKUP -> {
                        kind = PageLoadErrorKind.DNS_FAILURE
                        isRetryable = true
                        baseAutoReloadEligible = isGetMethod
                    }

                    WebViewClient.ERROR_TIMEOUT,
                    WebViewClient.ERROR_CONNECT,
                    WebViewClient.ERROR_IO,
                    WebViewClient.ERROR_PROXY_AUTHENTICATION,
                    -> {
                        kind = PageLoadErrorKind.TRANSIENT_NETWORK
                        isRetryable = true
                        baseAutoReloadEligible = isGetMethod
                    }

                    WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> {
                        kind = PageLoadErrorKind.SSL_ERROR
                        isRetryable = true
                        baseAutoReloadEligible = false
                    }

                    WebViewClient.ERROR_TOO_MANY_REQUESTS -> {
                        kind = PageLoadErrorKind.NON_RETRYABLE_NETWORK
                        isRetryable = true
                        baseAutoReloadEligible = false
                    }

                    WebViewClient.ERROR_UNSUPPORTED_SCHEME,
                    WebViewClient.ERROR_BAD_URL,
                    -> {
                        kind = PageLoadErrorKind.NON_RETRYABLE_NETWORK
                        isRetryable = false
                        baseAutoReloadEligible = false
                    }

                    else -> {
                        // Includes ERROR_UNKNOWN with unknown description, ERROR_FILE_NOT_FOUND,
                        // ERROR_REDIRECT_LOOP, etc. Never blindly auto-reload unknown failures.
                        kind = PageLoadErrorKind.NON_RETRYABLE_NETWORK
                        isRetryable = true
                        baseAutoReloadEligible = false
                    }
                }
            }
        }

        return PageLoadError(
            url = url,
            domain = domain,
            errorCode = errorCode,
            rawErrorName = rawErrorName,
            kind = kind,
            isRetryable = isRetryable,
            isAutoReloadEligible = isGetMethod && baseAutoReloadEligible,
            isPostResubmission = isPostResubmission,
            navigationGeneration = navigationGeneration,
            occurredAtEpochMs = nowEpochMs,
        )
    }

    /**
     * Classifies a main-frame TLS/SSL certificate error (`onReceivedSslError`).
     * Always fail-closed and never eligible for automatic reload.
     */
    fun classifySslError(
        url: String,
        primaryError: Int,
        navigationGeneration: Long,
        nowEpochMs: Long,
    ): PageLoadError {
        val rawName = when (primaryError) {
            SslError.SSL_NOTYETVALID -> "SSL_CERT_NOT_YET_VALID"
            SslError.SSL_EXPIRED -> "SSL_CERT_EXPIRED"
            SslError.SSL_IDMISMATCH -> "SSL_IDMISMATCH"
            SslError.SSL_UNTRUSTED -> "SSL_CERT_UNTRUSTED"
            SslError.SSL_DATE_INVALID -> "SSL_DATE_INVALID"
            else -> "SSL_INVALID"
        }
        return PageLoadError(
            url = url,
            domain = extractDomainPureJvm(url),
            errorCode = primaryError,
            rawErrorName = rawName,
            kind = PageLoadErrorKind.SSL_ERROR,
            isRetryable = true,
            isAutoReloadEligible = false,
            isPostResubmission = false,
            navigationGeneration = navigationGeneration,
            occurredAtEpochMs = nowEpochMs,
        )
    }

    /**
     * Classifies a Chromium renderer process crash or Android LMKD background kill
     * (`onRenderProcessGone`). Never auto-reloaded by the network policy to prevent crash loops.
     */
    fun classifyRendererGone(
        url: String,
        didCrash: Boolean,
        navigationGeneration: Long,
        nowEpochMs: Long,
    ): PageLoadError {
        return PageLoadError(
            url = url,
            domain = extractDomainPureJvm(url),
            errorCode = if (didCrash) RENDERER_CRASHED_CODE else RENDERER_KILLED_CODE,
            rawErrorName = if (didCrash) "RENDERER_CRASHED" else "RENDERER_KILLED",
            kind = PageLoadErrorKind.RENDERER_CRASHED,
            isRetryable = true,
            isAutoReloadEligible = false,
            isPostResubmission = false,
            navigationGeneration = navigationGeneration,
            occurredAtEpochMs = nowEpochMs,
        )
    }

    /**
     * Diagnostic/telemetry classifier for HTTP status errors.
     *
     * Note: `WebViewClient.onReceivedHttpError` intentionally does NOT set
     * `EngineSessionState.loadError` because HTTP 4xx/5xx responses carry server-rendered HTML
     * (custom 404s, login walls, Cloudflare challenges). Always `isAutoReloadEligible = false`.
     */
    fun classifyHttpError(
        url: String,
        statusCode: Int,
        navigationGeneration: Long,
        nowEpochMs: Long,
    ): PageLoadError {
        return PageLoadError(
            url = url,
            domain = extractDomainPureJvm(url),
            errorCode = statusCode,
            rawErrorName = "HTTP_$statusCode",
            httpStatusCode = statusCode,
            kind = PageLoadErrorKind.HTTP_ERROR,
            isRetryable = statusCode >= 500 || statusCode == 408 || statusCode == 429,
            isAutoReloadEligible = false,
            isPostResubmission = false,
            navigationGeneration = navigationGeneration,
            occurredAtEpochMs = nowEpochMs,
        )
    }

    private fun fallbackErrorCodeName(errorCode: Int): String = when (errorCode) {
        WebViewClient.ERROR_UNKNOWN -> "ERROR_UNKNOWN"
        WebViewClient.ERROR_HOST_LOOKUP -> "ERROR_HOST_LOOKUP"
        WebViewClient.ERROR_UNSUPPORTED_AUTH_SCHEME -> "ERROR_UNSUPPORTED_AUTH_SCHEME"
        WebViewClient.ERROR_AUTHENTICATION -> "ERROR_AUTHENTICATION"
        WebViewClient.ERROR_PROXY_AUTHENTICATION -> "ERROR_PROXY_AUTHENTICATION"
        WebViewClient.ERROR_CONNECT -> "ERROR_CONNECT"
        WebViewClient.ERROR_IO -> "ERROR_IO"
        WebViewClient.ERROR_TIMEOUT -> "ERROR_TIMEOUT"
        WebViewClient.ERROR_REDIRECT_LOOP -> "ERROR_REDIRECT_LOOP"
        WebViewClient.ERROR_UNSUPPORTED_SCHEME -> "ERROR_UNSUPPORTED_SCHEME"
        WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> "ERROR_FAILED_SSL_HANDSHAKE"
        WebViewClient.ERROR_BAD_URL -> "ERROR_BAD_URL"
        WebViewClient.ERROR_FILE -> "ERROR_FILE"
        WebViewClient.ERROR_FILE_NOT_FOUND -> "ERROR_FILE_NOT_FOUND"
        WebViewClient.ERROR_TOO_MANY_REQUESTS -> "ERROR_TOO_MANY_REQUESTS"
        WebViewClient.ERROR_UNSAFE_RESOURCE -> "ERROR_UNSAFE_RESOURCE"
        else -> "ERROR_$errorCode"
    }

    internal fun extractDomainPureJvm(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return ""
        val host = try {
            URI(trimmed).host
        } catch (_: Exception) {
            null
        } ?: run {
            val afterScheme = trimmed.substringAfter("://", missingDelimiterValue = "")
            afterScheme
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
                .substringAfterLast('@')
                .substringBefore(':')
                .takeIf { it.isNotBlank() }
        }
        return host.orEmpty().lowercase(Locale.ROOT).removePrefix("www.")
    }

    private const val RENDERER_CRASHED_CODE = -100
    private const val RENDERER_KILLED_CODE = -101
}
