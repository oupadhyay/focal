package app.focal.engine.webview

import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
