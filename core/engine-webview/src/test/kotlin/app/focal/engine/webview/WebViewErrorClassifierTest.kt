package app.focal.engine.webview

import android.net.http.SslError
import android.webkit.WebViewClient
import app.focal.engine.api.PageLoadErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewErrorClassifierTest {

    @Test
    fun isInternalErrorPageUrl_identifiesChromiumAndErrorStubUrlsWhilePermittingRealPagesAndAboutBlank() {
        assertTrue(WebViewErrorClassifier.isInternalErrorPageUrl("chrome-error://chromewebdata/"))
        assertTrue(WebViewErrorClassifier.isInternalErrorPageUrl("CHROME-ERROR://chromewebdata/"))
        assertTrue(WebViewErrorClassifier.isInternalErrorPageUrl("about:neterror?e=dnsNotFound"))
        assertTrue(WebViewErrorClassifier.isInternalErrorPageUrl("data:text/html;charset=utf-8;base64,PGh0bWw+"))
        assertTrue(WebViewErrorClassifier.isInternalErrorPageUrl("data:text/html,<h1>Error</h1>"))
        assertTrue(WebViewErrorClassifier.isInternalErrorPageUrl(""))
        assertTrue(WebViewErrorClassifier.isInternalErrorPageUrl("   "))
        assertTrue(WebViewErrorClassifier.isInternalErrorPageUrl(null))

        assertFalse(WebViewErrorClassifier.isInternalErrorPageUrl("about:blank"))
        assertFalse(WebViewErrorClassifier.isInternalErrorPageUrl("https://www.example.com/article"))
        assertFalse(WebViewErrorClassifier.isInternalErrorPageUrl("http://localhost:8080/"))
    }

    @Test
    fun extractChromiumErrorToken_normalizesCanonicalTokens() {
        assertEquals(
            "ERR_NETWORK_CHANGED",
            WebViewErrorClassifier.extractChromiumErrorToken("net::ERR_NETWORK_CHANGED"),
        )
        assertEquals(
            "ERR_INTERNET_DISCONNECTED",
            WebViewErrorClassifier.extractChromiumErrorToken("ERR_INTERNET_DISCONNECTED"),
        )
        assertEquals(
            "ERR_QUIC_PROTOCOL_ERROR",
            WebViewErrorClassifier.extractChromiumErrorToken("Chromium failed: net::err_quic_protocol_error (details)"),
        )
        assertEquals("", WebViewErrorClassifier.extractChromiumErrorToken(null))
        assertEquals("", WebViewErrorClassifier.extractChromiumErrorToken(""))
        assertEquals("", WebViewErrorClassifier.extractChromiumErrorToken("Connection failed without token"))
    }

    @Test
    fun errorUnknown_withErrAborted_isIgnoredByClassifyOrNull() {
        val ignored = WebViewErrorClassifier.classifyMainFrameErrorOrNull(
            url = "https://example.com/",
            errorCode = WebViewClient.ERROR_UNKNOWN,
            description = "net::ERR_ABORTED",
            method = "GET",
            navigationGeneration = 4L,
            nowEpochMs = 1_000L,
        )
        assertNull("ERR_ABORTED must be ignored so cancelled loads do not show error screens", ignored)
    }

    @Test
    fun errorUnknown_withOfflineTokens_classifiesAsOfflineAndAutoReloadEligibleForGet() {
        val offlineTokens = listOf("net::ERR_INTERNET_DISCONNECTED", "net::ERR_ADDRESS_UNREACHABLE")
        for (desc in offlineTokens) {
            val err = WebViewErrorClassifier.classifyMainFrameErrorOrNull(
                url = "https://www.example.org/news",
                errorCode = WebViewClient.ERROR_UNKNOWN,
                description = desc,
                method = "GET",
                navigationGeneration = 7L,
                nowEpochMs = 2_000L,
            )
            assertNotNull(err)
            assertEquals("Expected OFFLINE for $desc", PageLoadErrorKind.OFFLINE, err!!.kind)
            assertEquals("example.org", err.domain)
            assertEquals(desc, err.rawErrorName)
            assertTrue("Expected retryable for $desc", err.isRetryable)
            assertTrue("Expected auto-reload eligible for GET $desc", err.isAutoReloadEligible)
            assertFalse(err.isPostResubmission)
            assertEquals(7L, err.navigationGeneration)
            assertEquals(2_000L, err.occurredAtEpochMs)
        }
    }

    @Test
    fun errorUnknown_withDnsTokens_classifiesAsDnsFailureAndAutoReloadEligibleForGet() {
        val dnsTokens = listOf(
            "net::ERR_NAME_NOT_RESOLVED",
            "net::ERR_DNS_TIMED_OUT",
            "net::ERR_NAME_RESOLUTION_FAILED",
        )
        for (desc in dnsTokens) {
            val err = WebViewErrorClassifier.classifyMainFrameError(
                url = "https://docs.focal.app/guide",
                errorCode = WebViewClient.ERROR_UNKNOWN,
                description = desc,
                method = "GET",
                navigationGeneration = 3L,
                nowEpochMs = 3_000L,
            )
            assertEquals("Expected DNS_FAILURE for $desc", PageLoadErrorKind.DNS_FAILURE, err.kind)
            assertTrue(err.isRetryable)
            assertTrue(err.isAutoReloadEligible)
            assertFalse(err.isPostResubmission)
        }
    }

    @Test
    fun errorUnknown_withTransientAllowlistTokens_classifiesAsTransientAndAutoReloadEligibleForGet() {
        val transientTokens = listOf(
            "net::ERR_NETWORK_CHANGED",
            "net::ERR_CONNECTION_TIMED_OUT",
            "net::ERR_TIMED_OUT",
            "net::ERR_CONNECTION_RESET",
            "net::ERR_CONNECTION_CLOSED",
            "net::ERR_CONNECTION_ABORTED",
            "net::ERR_CONNECTION_REFUSED",
            "net::ERR_QUIC_PROTOCOL_ERROR",
            "net::ERR_TUNNEL_CONNECTION_FAILED",
            "net::ERR_SOCKET_NOT_CONNECTED",
            "net::ERR_PROXY_CONNECTION_FAILED",
            "net::ERR_HTTP2_PROTOCOL_ERROR",
        )
        for (desc in transientTokens) {
            val err = WebViewErrorClassifier.classifyMainFrameError(
                url = "https://github.com/oupadhyay/focal",
                errorCode = WebViewClient.ERROR_UNKNOWN,
                description = desc,
                method = null,
                navigationGeneration = 10L,
                nowEpochMs = 4_000L,
            )
            assertEquals("Expected TRANSIENT_NETWORK for $desc", PageLoadErrorKind.TRANSIENT_NETWORK, err.kind)
            assertTrue("Expected retryable for $desc", err.isRetryable)
            assertTrue("Expected auto-reload eligible for default/GET $desc", err.isAutoReloadEligible)
            assertFalse(err.isPostResubmission)
        }
    }

    @Test
    fun errorUnknown_withNonRetryableDenylistTokens_neverAutoReloads() {
        val denylistTokens = listOf(
            "net::ERR_CLEARTEXT_NOT_PERMITTED",
            "net::ERR_BLOCKED_BY_CLIENT",
            "net::ERR_BLOCKED_BY_RESPONSE",
            "net::ERR_BLOCKED_BY_ORB",
            "net::ERR_UNKNOWN_URL_SCHEME",
            "net::ERR_FILE_NOT_FOUND",
            "net::ERR_INVALID_URL",
            "net::ERR_TOO_MANY_REDIRECTS",
            "net::ERR_UNSAFE_REDIRECT",
            "net::ERR_UNSAFE_PORT",
            "net::ERR_CONTENT_DECODING_FAILED",
            "net::ERR_RESPONSE_HEADERS_TOO_BIG",
            "net::ERR_INSECURE_RESPONSE",
            "net::ERR_FAILED",
        )
        for (desc in denylistTokens) {
            val err = WebViewErrorClassifier.classifyMainFrameError(
                url = "http://insecure.example.com/",
                errorCode = WebViewClient.ERROR_UNKNOWN,
                description = desc,
                method = "GET",
                navigationGeneration = 5L,
                nowEpochMs = 5_000L,
            )
            assertEquals(
                "Expected NON_RETRYABLE_NETWORK for $desc",
                PageLoadErrorKind.NON_RETRYABLE_NETWORK,
                err.kind,
            )
            assertFalse("Denylisted error $desc must NEVER auto-reload", err.isAutoReloadEligible)
        }
    }

    @Test
    fun errCacheMiss_marksPostResubmissionAndBlocksAutoReload() {
        val err = WebViewErrorClassifier.classifyMainFrameError(
            url = "https://shop.example.com/checkout",
            errorCode = WebViewClient.ERROR_UNKNOWN,
            description = "net::ERR_CACHE_MISS",
            method = "GET",
            navigationGeneration = 12L,
            nowEpochMs = 6_000L,
        )
        assertEquals(PageLoadErrorKind.NON_RETRYABLE_NETWORK, err.kind)
        assertTrue(err.isRetryable)
        assertFalse(err.isAutoReloadEligible)
        assertTrue(err.isPostResubmission)
    }

    @Test
    fun nonGetMethods_forceAutoReloadFalseEvenForTransientOfflineAndDnsErrors() {
        val transientDescs = listOf(
            "net::ERR_NETWORK_CHANGED",
            "net::ERR_INTERNET_DISCONNECTED",
            "net::ERR_NAME_NOT_RESOLVED",
        )
        val nonGetMethods = listOf("POST", "PUT", "PATCH", "DELETE", "post")
        for (desc in transientDescs) {
            for (method in nonGetMethods) {
                val err = WebViewErrorClassifier.classifyMainFrameError(
                    url = "https://bank.example.com/transfer",
                    errorCode = WebViewClient.ERROR_UNKNOWN,
                    description = desc,
                    method = method,
                    navigationGeneration = 9L,
                    nowEpochMs = 7_000L,
                )
                assertFalse(
                    "Non-GET method $method must NEVER auto-reload on $desc",
                    err.isAutoReloadEligible,
                )
                assertEquals(
                    "Only POST should mark isPostResubmission",
                    method.equals("POST", ignoreCase = true),
                    err.isPostResubmission,
                )
            }
        }
    }

    @Test
    fun fallbackErrorCodes_withoutChromiumDescriptionToken_classifyAccurately() {
        val hostLookup = WebViewErrorClassifier.classifyMainFrameError(
            url = "https://example.com/",
            errorCode = WebViewClient.ERROR_HOST_LOOKUP,
            description = null,
            method = "GET",
            navigationGeneration = 1L,
            nowEpochMs = 100L,
        )
        assertEquals(PageLoadErrorKind.DNS_FAILURE, hostLookup.kind)
        assertTrue(hostLookup.isAutoReloadEligible)

        for (code in listOf(
            WebViewClient.ERROR_TIMEOUT,
            WebViewClient.ERROR_CONNECT,
            WebViewClient.ERROR_IO,
            WebViewClient.ERROR_PROXY_AUTHENTICATION,
        )) {
            val err = WebViewErrorClassifier.classifyMainFrameError(
                url = "https://example.com/",
                errorCode = code,
                description = "",
                method = "GET",
                navigationGeneration = 2L,
                nowEpochMs = 200L,
            )
            assertEquals("Expected TRANSIENT_NETWORK for code=$code", PageLoadErrorKind.TRANSIENT_NETWORK, err.kind)
            assertTrue(err.isAutoReloadEligible)
        }

        val sslHandshake = WebViewErrorClassifier.classifyMainFrameError(
            url = "https://expired.badssl.com/",
            errorCode = WebViewClient.ERROR_FAILED_SSL_HANDSHAKE,
            description = "",
            method = "GET",
            navigationGeneration = 3L,
            nowEpochMs = 300L,
        )
        assertEquals(PageLoadErrorKind.SSL_ERROR, sslHandshake.kind)
        assertFalse(sslHandshake.isAutoReloadEligible)

        for (code in listOf(
            WebViewClient.ERROR_UNKNOWN,
            WebViewClient.ERROR_TOO_MANY_REQUESTS,
            WebViewClient.ERROR_UNSUPPORTED_SCHEME,
            WebViewClient.ERROR_BAD_URL,
            WebViewClient.ERROR_FILE_NOT_FOUND,
            WebViewClient.ERROR_REDIRECT_LOOP,
        )) {
            val err = WebViewErrorClassifier.classifyMainFrameError(
                url = "https://example.com/",
                errorCode = code,
                description = "unrecognized description",
                method = "GET",
                navigationGeneration = 4L,
                nowEpochMs = 400L,
            )
            assertEquals(
                "Expected NON_RETRYABLE_NETWORK for code=$code",
                PageLoadErrorKind.NON_RETRYABLE_NETWORK,
                err.kind,
            )
            assertFalse("Fallback code=$code must not auto-reload", err.isAutoReloadEligible)
        }
    }

    @Test
    fun classifySslError_andRendererGone_andHttpError_neverAutoReload() {
        val ssl = WebViewErrorClassifier.classifySslError(
            url = "https://expired.badssl.com/",
            primaryError = SslError.SSL_EXPIRED,
            navigationGeneration = 6L,
            nowEpochMs = 600L,
        )
        assertEquals(PageLoadErrorKind.SSL_ERROR, ssl.kind)
        assertEquals("SSL_CERT_EXPIRED", ssl.rawErrorName)
        assertTrue(ssl.isRetryable)
        assertFalse(ssl.isAutoReloadEligible)

        val certToken = WebViewErrorClassifier.classifyMainFrameError(
            url = "https://self-signed.badssl.com/",
            errorCode = WebViewClient.ERROR_UNKNOWN,
            description = "net::ERR_CERT_AUTHORITY_INVALID",
            method = "GET",
            navigationGeneration = 7L,
            nowEpochMs = 700L,
        )
        assertEquals(PageLoadErrorKind.SSL_ERROR, certToken.kind)
        assertFalse(certToken.isAutoReloadEligible)

        val crash = WebViewErrorClassifier.classifyRendererGone(
            url = "https://heavy-app.example.com/",
            didCrash = true,
            navigationGeneration = 8L,
            nowEpochMs = 800L,
        )
        assertEquals(PageLoadErrorKind.RENDERER_CRASHED, crash.kind)
        assertEquals("RENDERER_CRASHED", crash.rawErrorName)
        assertTrue(crash.isRetryable)
        assertFalse(crash.isAutoReloadEligible)

        val killed = WebViewErrorClassifier.classifyRendererGone(
            url = "https://heavy-app.example.com/",
            didCrash = false,
            navigationGeneration = 8L,
            nowEpochMs = 801L,
        )
        assertEquals(PageLoadErrorKind.RENDERER_CRASHED, killed.kind)
        assertEquals("RENDERER_KILLED", killed.rawErrorName)
        assertFalse(killed.isAutoReloadEligible)

        val http503 = WebViewErrorClassifier.classifyHttpError(
            url = "https://example.com/",
            statusCode = 503,
            navigationGeneration = 9L,
            nowEpochMs = 900L,
        )
        assertEquals(PageLoadErrorKind.HTTP_ERROR, http503.kind)
        assertEquals(503, http503.httpStatusCode)
        assertFalse(http503.isAutoReloadEligible)
    }

    @Test
    fun normalizeTrustedPermissionOrigin_deniesOpaqueAndHttpWhilePreservingSchemeHostPort() {
        assertNull(WebViewSession.normalizeTrustedPermissionOrigin(null))
        assertNull(WebViewSession.normalizeTrustedPermissionOrigin(""))
        assertNull(WebViewSession.normalizeTrustedPermissionOrigin("null"))
        assertNull(WebViewSession.normalizeTrustedPermissionOrigin("about:blank"))
        assertNull(WebViewSession.normalizeTrustedPermissionOrigin("data:text/html,hi"))
        assertNull(WebViewSession.normalizeTrustedPermissionOrigin("blob:https://example.com/123"))
        assertNull(WebViewSession.normalizeTrustedPermissionOrigin("file:///etc/hosts"))
        assertNull(WebViewSession.normalizeTrustedPermissionOrigin("http://example.com/cam"))

        assertEquals(
            "https://meet.google.com",
            WebViewSession.normalizeTrustedPermissionOrigin("https://Meet.Google.com:443/room"),
        )
        assertEquals(
            "https://internal.example.com:8443",
            WebViewSession.normalizeTrustedPermissionOrigin("https://internal.example.com:8443/call"),
        )
        assertEquals(
            "http://localhost:3000",
            WebViewSession.normalizeTrustedPermissionOrigin("http://localhost:3000/test"),
        )
        assertEquals(
            "http://127.0.0.1:8080",
            WebViewSession.normalizeTrustedPermissionOrigin("http://127.0.0.1:8080/"),
        )
    }
}
