package app.focal.engine.webview

import android.content.ComponentCallbacks2
import android.webkit.WebViewClient
import app.focal.engine.api.PageLoadErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpsFirstPolicyTest {

    @Test
    fun tryBuildUpgrade_upgradesEligibleHttpUrlsAndDropsExplicitPort80() {
        val basic = HttpsFirstPolicy.tryBuildUpgrade("http://openrouter.ai/universe?ref=a%20b#top")
        assertNotNull(basic)
        assertEquals("http://openrouter.ai/universe?ref=a%20b#top", basic!!.originalHttpUrl)
        assertEquals("https://openrouter.ai/universe?ref=a%20b#top", basic.upgradedHttpsUrl)
        assertEquals("openrouter.ai", basic.hostKey)

        val port80 = HttpsFirstPolicy.tryBuildUpgrade("HTTP://Example.COM:80/path?x=1#frag")
        assertNotNull(port80)
        assertEquals("https://Example.COM/path?x=1#frag", port80!!.upgradedHttpsUrl)
        assertEquals("example.com", port80.hostKey)

        val userInfo = HttpsFirstPolicy.tryBuildUpgrade("http://user:pass@example.com:80/secure")
        assertNotNull(userInfo)
        assertEquals("https://user:pass@example.com/secure", userInfo!!.upgradedHttpsUrl)

        val trailingDot = HttpsFirstPolicy.tryBuildUpgrade("http://example.com./")
        assertNotNull(trailingDot)
        assertEquals("example.com", trailingDot!!.hostKey)
    }

    @Test
    fun tryBuildUpgrade_skipsNonHttpAlreadyHttpsCustomPortsAndMalformed() {
        val skipped = listOf(
            "",
            "   ",
            "about:blank",
            "javascript:alert(1)",
            "file:///etc/hosts",
            "https://example.com/already",
            "http://",
            "http://example.com:8080/app",
            "http://example.com:443/weird",
            "http://example.com:3000",
        )
        for (url in skipped) {
            assertNull("Expected no upgrade for $url", HttpsFirstPolicy.tryBuildUpgrade(url))
        }
    }

    @Test
    fun isExcludedHost_skipsLocalSingleLabelLoopbackAndPrivateIpsOnly() {
        val excluded = listOf(
            "",
            "localhost",
            "LOCALHOST",
            "app.localhost",
            "printer.local",
            "intranet",
            "router",
            "127.0.0.1",
            "127.0.1.1",
            "127.255.255.254",
            "0.0.0.0",
            "10.0.0.1",
            "10.255.0.1",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.0.1",
            "192.168.1.254",
            "169.254.1.1",
            "100.64.0.1",
            "100.127.255.254",
            "[::1]",
            "::1",
            "0:0:0:0:0:0:0:1",
            "[::]",
            "[fe80::1]",
            "[fe80::1%25wlan0]",
            "[febf::abcd]",
            "[fc00::1]",
            "[fd12:3456:789a::1]",
            "[::ffff:192.168.1.1]",
            "[::ffff:127.0.0.1]",
            "[::ffff:10.0.0.5]",
        )
        for (host in excluded) {
            assertTrue("Expected excluded host: $host", HttpsFirstPolicy.isExcludedHost(host))
            if (host.isNotEmpty() && !host.contains(' ')) {
                val urlHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
                assertNull("Expected no upgrade for http://$urlHost/", HttpsFirstPolicy.tryBuildUpgrade("http://$urlHost/"))
            }
        }

        val allowed = listOf(
            "example.com",
            "1.1.1.1",
            "93.184.216.34",
            "172.15.255.255",
            "172.32.0.1",
            "192.167.0.1",
            "192.169.0.1",
            "100.63.255.255",
            "100.128.0.1",
            "[2606:4700:4700::1111]",
            "[::ffff:1.1.1.1]",
            "local.example.com",
            "localhost.example.org",
        )
        for (host in allowed) {
            assertFalse("Expected upgradeable host: $host", HttpsFirstPolicy.isExcludedHost(host))
            assertNotNull("Expected upgrade for http://$host/", HttpsFirstPolicy.tryBuildUpgrade("http://$host/"))
        }
    }

    @Test
    fun matchesPendingUpgrade_andRedirectBackToHttp_scopeStrictlyToSameHostOrWwwAlias() {
        val pending = HttpsFirstPolicy.PendingUpgrade(
            originalHttpUrl = "http://legacy.example/page",
            upgradedHttpsUrl = "https://legacy.example/page",
            hostKey = "legacy.example",
        )

        assertTrue(HttpsFirstPolicy.matchesPendingUpgrade("https://legacy.example/page", pending))
        assertTrue(HttpsFirstPolicy.matchesPendingUpgrade("https://www.legacy.example/other", pending))
        assertFalse(HttpsFirstPolicy.matchesPendingUpgrade("http://legacy.example/page", pending))
        assertFalse(HttpsFirstPolicy.matchesPendingUpgrade("https://accounts.google.com/", pending))
        assertFalse(HttpsFirstPolicy.matchesPendingUpgrade("https://evil-legacy.example/", pending))
        assertFalse(HttpsFirstPolicy.matchesPendingUpgrade("https://sub.legacy.example/", pending))

        assertTrue(HttpsFirstPolicy.isRedirectBackToHttp("http://legacy.example/page", pending))
        assertTrue(HttpsFirstPolicy.isRedirectBackToHttp("http://www.legacy.example/", pending))
        assertFalse(HttpsFirstPolicy.isRedirectBackToHttp("https://legacy.example/page", pending))
        assertFalse(HttpsFirstPolicy.isRedirectBackToHttp("http://other.example/", pending))
    }

    @Test
    fun shouldFallbackOnError_fallsBackOnTlsAndConnectFailuresButNotOfflineDnsOrNetworkChanged() {
        assertTrue(
            HttpsFirstPolicy.shouldFallbackOnError(
                WebViewClient.ERROR_UNKNOWN,
                "net::ERR_CONNECTION_REFUSED",
                PageLoadErrorKind.TRANSIENT_NETWORK,
            ),
        )
        assertTrue(
            HttpsFirstPolicy.shouldFallbackOnError(
                WebViewClient.ERROR_TIMEOUT,
                "net::ERR_CONNECTION_TIMED_OUT",
                PageLoadErrorKind.TRANSIENT_NETWORK,
            ),
        )
        assertTrue(
            HttpsFirstPolicy.shouldFallbackOnError(
                WebViewClient.ERROR_FAILED_SSL_HANDSHAKE,
                "net::ERR_SSL_PROTOCOL_ERROR",
                PageLoadErrorKind.SSL_ERROR,
            ),
        )
        assertTrue(
            HttpsFirstPolicy.shouldFallbackOnError(
                WebViewClient.ERROR_UNKNOWN,
                "net::ERR_CERT_AUTHORITY_INVALID",
                PageLoadErrorKind.SSL_ERROR,
            ),
        )
        assertTrue(
            HttpsFirstPolicy.shouldFallbackOnError(
                WebViewClient.ERROR_UNKNOWN,
                "net::ERR_EMPTY_RESPONSE",
                PageLoadErrorKind.NON_RETRYABLE_NETWORK,
            ),
        )
        assertTrue(
            HttpsFirstPolicy.shouldFallbackOnError(
                WebViewClient.ERROR_UNKNOWN,
                "net::ERR_TOO_MANY_REDIRECTS",
                PageLoadErrorKind.NON_RETRYABLE_NETWORK,
            ),
        )
        assertTrue(
            HttpsFirstPolicy.shouldFallbackOnError(
                WebViewClient.ERROR_UNKNOWN,
                "net::ERR_INSECURE_RESPONSE",
                PageLoadErrorKind.NON_RETRYABLE_NETWORK,
            ),
        )

        assertFalse(
            HttpsFirstPolicy.shouldFallbackOnError(
                WebViewClient.ERROR_UNKNOWN,
                "net::ERR_ABORTED",
                PageLoadErrorKind.NON_RETRYABLE_NETWORK,
            ),
        )
        assertFalse(
            HttpsFirstPolicy.shouldFallbackOnError(
                WebViewClient.ERROR_UNKNOWN,
                "net::ERR_NETWORK_CHANGED",
                PageLoadErrorKind.TRANSIENT_NETWORK,
            ),
        )
        assertFalse(
            HttpsFirstPolicy.shouldFallbackOnError(
                WebViewClient.ERROR_UNKNOWN,
                "net::ERR_INTERNET_DISCONNECTED",
                PageLoadErrorKind.OFFLINE,
            ),
        )
        assertFalse(
            HttpsFirstPolicy.shouldFallbackOnError(
                WebViewClient.ERROR_HOST_LOOKUP,
                "net::ERR_NAME_NOT_RESOLVED",
                PageLoadErrorKind.DNS_FAILURE,
            ),
        )
        assertFalse(
            HttpsFirstPolicy.shouldFallbackOnError(
                WebViewClient.ERROR_UNKNOWN,
                "net::ERR_BLOCKED_BY_CLIENT",
                PageLoadErrorKind.NON_RETRYABLE_NETWORK,
            ),
        )
        assertFalse(
            HttpsFirstPolicy.shouldFallbackOnError(
                WebViewClient.ERROR_BAD_URL,
                "net::ERR_INVALID_URL",
                PageLoadErrorKind.NON_RETRYABLE_NETWORK,
            ),
        )
    }

    @Test
    fun httpOnlyHostCache_enforcesTtlLruIsolationAndClear() {
        var nowMs = 10_000L
        val regular = HttpOnlyHostCache(maxEntries = 2, ttlMs = 60_000L, clockMs = { nowMs })
        val privateCache = HttpOnlyHostCache(maxEntries = 2, ttlMs = 60_000L, clockMs = { nowMs })

        regular.markHttpOnly("Legacy.Example.")
        assertTrue(regular.isHttpOnly("legacy.example"))
        assertFalse("Private cache must be isolated from regular cache", privateCache.isHttpOnly("legacy.example"))

        privateCache.markHttpOnly("secret-http.example")
        assertTrue(privateCache.isHttpOnly("secret-http.example"))
        assertFalse(regular.isHttpOnly("secret-http.example"))

        // LRU eviction when exceeding maxEntries=2
        nowMs += 1_000L
        regular.markHttpOnly("second.example")
        assertTrue(regular.isHttpOnly("legacy.example")) // touches legacy.example as MRU
        regular.markHttpOnly("third.example")
        assertTrue(regular.isHttpOnly("legacy.example"))
        assertTrue(regular.isHttpOnly("third.example"))
        assertFalse("Least-recently-used entry must be evicted", regular.isHttpOnly("second.example"))

        // TTL expiry
        nowMs += 60_000L
        assertFalse("Expired entry must be evicted", regular.isHttpOnly("legacy.example"))

        // Clear
        privateCache.clear()
        assertFalse(privateCache.isHttpOnly("secret-http.example"))
    }

    @Test
    @Suppress("DEPRECATION")
    fun webViewBrowserEngine_shouldEvictCosmeticCssCacheOnlyUnderRealMemoryPressure() {
        assertFalse(WebViewBrowserEngine.shouldEvictCosmeticCssCache(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertFalse(WebViewBrowserEngine.shouldEvictCosmeticCssCache(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
        assertTrue(WebViewBrowserEngine.shouldEvictCosmeticCssCache(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertTrue(WebViewBrowserEngine.shouldEvictCosmeticCssCache(ComponentCallbacks2.TRIM_MEMORY_MODERATE))
        assertTrue(WebViewBrowserEngine.shouldEvictCosmeticCssCache(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
        assertTrue(WebViewBrowserEngine.shouldEvictCosmeticCssCache(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertTrue(WebViewBrowserEngine.shouldEvictCosmeticCssCache(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
    }
}
