package app.focal.engine.webview

import android.webkit.WebView
import app.focal.engine.api.OriginKeyNormalizer
import app.focal.engine.api.SiteThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class WebViewSessionOriginRulesTest {

    @Test
    fun `ALLOWED_BRIDGE_ORIGIN_RULES uses valid WebViewCompat wildcard syntax`() {
        // Regression guard: Chromium OriginMatcher throws IllegalArgumentException on "https://*" / "http://*"
        // and requires "*" when registering WebMessageListeners across arbitrary web origins.
        assertEquals(setOf("*"), WebViewSession.ALLOWED_BRIDGE_ORIGIN_RULES)
        for (rule in WebViewSession.ALLOWED_BRIDGE_ORIGIN_RULES) {
            assertFalse("Illegal bare scheme wildcard: $rule", rule == "https://*" || rule == "http://*")
        }
    }

    @Test
    fun `isAllowedNavigationUrl permits http, https, and about blank while blocking unsafe schemes`() {
        assertTrue(WebViewSession.isAllowedNavigationUrl("https://google.com"))
        assertTrue(WebViewSession.isAllowedNavigationUrl("https://www.google.com/search?q=focal"))
        assertTrue(WebViewSession.isAllowedNavigationUrl("http://localhost:8080/test"))
        assertTrue(WebViewSession.isAllowedNavigationUrl("about:blank"))

        assertFalse(WebViewSession.isAllowedNavigationUrl(""))
        assertFalse(WebViewSession.isAllowedNavigationUrl("   "))
        assertFalse(WebViewSession.isAllowedNavigationUrl("javascript:alert(1)"))
        assertFalse(WebViewSession.isAllowedNavigationUrl("file:///etc/hosts"))
        assertFalse(WebViewSession.isAllowedNavigationUrl("content://media/external/images"))
        assertFalse(WebViewSession.isAllowedNavigationUrl("intent://scan/#Intent;end"))
    }

    @Test
    fun `isBlockedExternalScheme blocks dangerous local schemes while permitting safe app links`() {
        assertTrue(WebViewSession.isBlockedExternalScheme("javascript:alert(1)"))
        assertTrue(WebViewSession.isBlockedExternalScheme("file:///etc/hosts"))
        assertTrue(WebViewSession.isBlockedExternalScheme("content://media/external/1"))
        assertTrue(WebViewSession.isBlockedExternalScheme("data:text/html,hello"))
        assertTrue(WebViewSession.isBlockedExternalScheme("blob:https://example.com/1"))
        assertTrue(WebViewSession.isBlockedExternalScheme("about:blank"))
        assertTrue(WebViewSession.isBlockedExternalScheme("focal-pair://v1?secret=123"))

        assertFalse(WebViewSession.isBlockedExternalScheme("market://details?id=org.cris.aikyam"))
        assertFalse(WebViewSession.isBlockedExternalScheme("intent://details?id=org.cris.aikyam#Intent;scheme=market;end"))
        assertFalse(WebViewSession.isBlockedExternalScheme("mailto:test@example.com"))
        assertFalse(WebViewSession.isBlockedExternalScheme("tel:+15550100"))
        assertFalse(WebViewSession.isBlockedExternalScheme("upi://pay?pa=user@upi"))
    }

    @Test
    fun `paused live tabs bind renderer priority to app instead of waiving it`() {
        assertEquals(WebView.RENDERER_PRIORITY_BOUND, WebViewSession.PAUSED_RENDERER_PRIORITY)
        assertFalse(WebViewSession.PAUSED_RENDERER_WAIVED_WHEN_NOT_VISIBLE)
    }

    @Test
    fun `SiteThemeMode fromStorage parses case-insensitively with Turkish locale safety and AUTO fallback`() {
        assertEquals(SiteThemeMode.AUTO, SiteThemeMode.fromStorage("AUTO"))
        assertEquals(SiteThemeMode.AUTO, SiteThemeMode.fromStorage("auto"))
        assertEquals(SiteThemeMode.LIGHT, SiteThemeMode.fromStorage("LIGHT"))
        assertEquals(SiteThemeMode.LIGHT, SiteThemeMode.fromStorage("  light  "))
        assertEquals(SiteThemeMode.DARK, SiteThemeMode.fromStorage("DARK"))
        assertEquals(SiteThemeMode.DARK, SiteThemeMode.fromStorage("Dark"))
        assertEquals(SiteThemeMode.AUTO, SiteThemeMode.fromStorage(null))
        assertEquals(SiteThemeMode.AUTO, SiteThemeMode.fromStorage(""))
        assertEquals(SiteThemeMode.AUTO, SiteThemeMode.fromStorage("   "))
        assertEquals(SiteThemeMode.AUTO, SiteThemeMode.fromStorage("SEPIA"))
        assertEquals(SiteThemeMode.AUTO, SiteThemeMode.fromStorage("INVALID"))

        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals(SiteThemeMode.LIGHT, SiteThemeMode.fromStorage("light"))
            assertEquals(SiteThemeMode.DARK, SiteThemeMode.fromStorage("  dark  "))
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun `OriginKeyNormalizer normalize handles case, trim, locale, single www prefix, and degenerate keys`() {
        assertEquals("", OriginKeyNormalizer.normalize(null))
        assertEquals("", OriginKeyNormalizer.normalize(""))
        assertEquals("", OriginKeyNormalizer.normalize("   \t\n  "))
        assertEquals("", OriginKeyNormalizer.normalize("www."))
        assertEquals("", OriginKeyNormalizer.normalize("  WWW.  "))
        assertEquals("example.com", OriginKeyNormalizer.normalize("  WWW.Example.COM  "))
        assertEquals("example.com", OriginKeyNormalizer.normalize("EXAMPLE.COM"))
        assertEquals("example.com", OriginKeyNormalizer.normalize("www.example.com"))
        assertEquals("www.example.com", OriginKeyNormalizer.normalize("www.www.example.com"))
        assertEquals("mywww.example.com", OriginKeyNormalizer.normalize("mywww.example.com"))
        assertEquals("sub.www.example.com", OriginKeyNormalizer.normalize("sub.www.example.com"))
        assertEquals("news.ycombinator.com", OriginKeyNormalizer.normalize("News.YCombinator.COM"))

        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals("istanbul.com", OriginKeyNormalizer.normalize("WWW.ISTANBUL.COM"))
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun `OriginKeyNormalizer normalizeFromUrl and extractHostDomain handle valid http(s) edge cases`() {
        val validCases = listOf(
            "  https://WWW.ArsTechnica.com/gadgets?utm=1#top  " to "arstechnica.com",
            "HTTP://WWW.Example.COM/path" to "example.com",
            "https://user:pass@WWW.Example.com:8443/path" to "example.com",
            "https://user@foo@WWW.Example.com/path" to "example.com",
            "https://example.com:/path" to "example.com",
            "http://192.168.1.10:8080/admin" to "192.168.1.10",
            "http://LOCALHOST:3000/" to "localhost",
            "http://[::1]:8080/test" to "[::1]",
            "http://[2001:DB8::1]/a" to "[2001:db8::1]",
            "http://[2001:DB8::1]/a b" to "[2001:db8::1]",
            "https://WWW.XN--Mnchen-3ya.DE/page" to "xn--mnchen-3ya.de",
            "https://sub_domain.example.com/path" to "sub_domain.example.com",
            "https://WWW.Example.com/a b?q={1}|[2]^`3" to "example.com",
            "https://WWW.Example.com\\evil.com/path" to "example.com",
            "https://www.www.example.com/page" to "www.example.com",
            "https://news.ycombinator.com/item?id=1" to "news.ycombinator.com",
            "https://example.com:000080/" to "example.com",
            "https://example.com:000080/a b" to "example.com",
            "https://example.com:0000065535/a b" to "example.com",
            "https://example.com:000000/a b" to "example.com",
            "http://[fe80::1%25eth0]/" to "[fe80::1%25eth0]",
            "http://[fe80::1%25eth0]/a b" to "[fe80::1%25eth0]",
            "http://[::1]/" to "[::1]",
            "http://[::1]/a b" to "[::1]",
            "http://[::ffff:192.0.2.1]/" to "[::ffff:192.0.2.1]",
            "http://[::ffff:192.0.2.1]/a b" to "[::ffff:192.0.2.1]",
            "http://[FE80::1%25ETH0]/" to "[fe80::1%25eth0]",
            "http://[FE80::1%25ETH0]/a b" to "[fe80::1%25eth0]",
            "http://[::1%25eth_0-1.2~3]/" to "[::1%25eth_0-1.2~3]",
            "http://[::1%25eth_0-1.2~3]/a b" to "[::1%25eth_0-1.2~3]",
            "https://münchen.de/a b" to "münchen.de",
        )
        for ((input, expected) in validCases) {
            assertEquals("normalizeFromUrl($input)", expected, OriginKeyNormalizer.normalizeFromUrl(input))
            assertEquals("extractHostDomain($input)", expected, extractHostDomain(input))
        }
    }

    @Test
    fun `OriginKeyNormalizer normalizeFromUrl strictly rejects non-network schemes and malformed authorities`() {
        val rejectedCases = listOf(
            null,
            "",
            "   ",
            "https://",
            "http://",
            "https://www./",
            "https://www.:8080/",
            "about:blank",
            "data:text/html,hi",
            "javascript:void(0)",
            "mailto:a@b.com",
            "tel:+1555",
            "blob:https://example.com/1",
            "intent://x",
            "content://a/b",
            "focal://calm",
            "focal-pair://v1",
            "file:///etc/hosts",
            "file://localhost/etc/hosts",
            "chrome://settings",
            "view-source:https://example.com",
            "ftp://ftp.example.com/",
            "example.com",
            "not a url",
            "://bad",
            "https://exa mple.com/",
            "https://example.com:abc/",
            "https://example.com:99999/",
            "https://example.com:000065536/a b",
            "https://example.com:999999999999/a b",
            "https://[::1/",
            "https://[]/",
            "https://[invalid]/",
            "https://[hello:world!]/",
            "https://[hello:world!]/a b",
            "http://[fe80::1%2feth0]/",
            "https://[fe80::1%2feth0]/",
            "http://[fe80::1%2feth0]/a b",
            "https://[fe80::1%2feth0]/a b",
            "http://[fe80::1%eth0]/",
            "http://[fe80::1%eth0]/a b",
            "http://[::1%25]/",
            "http://[::1%25]/a b",
            "http://[fe80::1%25a%25b]/",
            "http://[fe80::1%25a%25b]/a b",
            "https://[::1]bad/",
            "https://a:80:90/",
            "https://example.com]/",
            "https://evil%2fexample.com/",
            "https://evil%2fexample.com/a b",
            "https://a,b.com/",
            "https://a;b.com/",
            "https://a\"b.com/",
            "https://a'b.com/",
            "https://a<b>.com/",
            "https://a{b}.com/",
            "https://a|b.com/",
            "https://a^b.com/",
            "https://a`b.com/",
            "https://exa\u00A0mple.com/a b",
            "https://user:pass@/",
            "https://:8080/",
        )
        for (input in rejectedCases) {
            assertEquals("Expected blank for: $input", "", OriginKeyNormalizer.normalizeFromUrl(input))
            if (input != null) {
                assertEquals("Expected blank extractHostDomain for: $input", "", extractHostDomain(input))
            }
        }
    }

    @Test
    fun `UserAgentRedispatchGuard bounds GET main-frame redispatches to one per chain`() {
        val guard = UserAgentRedispatchGuard()
        val desktopUa = "DesktopUA"
        val mobileUa = "MobileUA"

        // Non-main-frame, non-GET, and same-UA navigations must NOT redispatch OR burn chain budget
        assertFalse(guard.shouldRedispatch(false, "GET", true, "https://a.example/", desktopUa))
        assertFalse(guard.shouldRedispatch(true, "POST", true, "https://a.example/", desktopUa))
        assertFalse(guard.shouldRedispatch(true, "PUT", true, "https://a.example/", desktopUa))
        assertFalse(guard.shouldRedispatch(true, null, true, "https://a.example/", desktopUa))
        assertFalse(guard.shouldRedispatch(true, "GET", false, "https://hop-b.example/", mobileUa))

        // First real GET main-frame UA flip is permitted
        assertTrue(guard.shouldRedispatch(true, "GET", true, "https://desktop.example/p", desktopUa))

        // Same-URL repeat AND oscillating redirect in the same chain are both blocked
        assertFalse(guard.shouldRedispatch(true, "GET", true, "https://desktop.example/p", desktopUa))
        assertFalse(guard.shouldRedispatch(true, "GET", true, "https://mobile.example/p", mobileUa))
        assertFalse(guard.shouldRedispatch(true, "GET", true, "https://desktop.example/p", desktopUa))

        // Reset (onPageFinished / explicit navigation) re-enables the next chain
        guard.reset()
        assertTrue(guard.shouldRedispatch(true, "GET", true, "https://mobile.example/p", mobileUa))
    }

    @Test
    fun `resolveBackForwardTargetUrl falls back to originalUrl on chrome-error and blank history entries`() {
        assertEquals(
            "https://final.example/article",
            WebViewSession.resolveBackForwardTargetUrl(
                url = "https://final.example/article",
                originalUrl = "https://short.example/r",
            ),
        )
        assertEquals(
            "https://www.custom.example/page",
            WebViewSession.resolveBackForwardTargetUrl(
                url = "chrome-error://chromewebdata/",
                originalUrl = "https://www.custom.example/page",
            ),
        )
        assertEquals(
            "https://www.custom.example/page",
            WebViewSession.resolveBackForwardTargetUrl(
                url = "",
                originalUrl = "https://www.custom.example/page",
            ),
        )
        assertEquals(
            "https://www.custom.example/page",
            WebViewSession.resolveBackForwardTargetUrl(
                url = "about:blank",
                originalUrl = "https://www.custom.example/page",
            ),
        )
        assertEquals(
            "about:blank",
            WebViewSession.resolveBackForwardTargetUrl(
                url = "about:blank",
                originalUrl = "about:blank",
            ),
        )
        assertEquals(
            null,
            WebViewSession.resolveBackForwardTargetUrl(url = "  ", originalUrl = null),
        )
    }
}
