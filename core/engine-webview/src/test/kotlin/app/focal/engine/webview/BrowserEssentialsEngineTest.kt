package app.focal.engine.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserEssentialsEngineTest {

    @Test
    fun siteDataCleanerCoversWwwVariantAndParentDomains() {
        assertEquals(listOf("www.example.com", "example.com"), SiteDataCleaner.relatedHosts("www.example.com"))
        assertEquals(listOf("example.com", "www.example.com"), SiteDataCleaner.relatedHosts("example.com"))
        val expired = SiteDataCleaner.expiredCookies("sid", "a.example.com")
        assertTrue(expired.any { "Domain" !in it })
        assertTrue(expired.any { it.endsWith("Domain=a.example.com") })
        assertTrue(expired.any { it.endsWith("Domain=example.com") })
        assertTrue("A top-level domain is never targeted", expired.none { it.endsWith("Domain=com") })
        assertTrue(expired.all { "Max-Age=0" in it })
    }

    @Test
    fun cookieNamesIgnoreValuesAndBlanks() {
        assertEquals(listOf("a", "b"), SiteDataCleaner.cookieNames("a=1; b=x=y; a=2; "))
        assertEquals(emptyList<String>(), SiteDataCleaner.cookieNames(null))
    }

    @Test
    fun backForwardCacheScalesWithMemory() {
        val gib = 1024L * 1024L * 1024L
        assertEquals(0, WarmWebViewPool.backForwardCachePageLimit(isLowRamDevice = true, totalMemoryBytes = 16 * gib))
        assertEquals(0, WarmWebViewPool.backForwardCachePageLimit(isLowRamDevice = false, totalMemoryBytes = 2 * gib))
        assertEquals(1, WarmWebViewPool.backForwardCachePageLimit(isLowRamDevice = false, totalMemoryBytes = 6 * gib))
        assertEquals(2, WarmWebViewPool.backForwardCachePageLimit(isLowRamDevice = false, totalMemoryBytes = 12 * gib))
    }

    @Test
    fun fullscreenShapeIsReadFromTheVideoSize() {
        assertEquals(1920 to 1080, WebViewSession.parseFullscreenVideoSize("\"1920x1080\""))
        assertEquals(1080 to 1920, WebViewSession.parseFullscreenVideoSize("\"1080x1920\""))
        assertNull(WebViewSession.parseFullscreenVideoSize("\"0x0\""))
        assertNull(WebViewSession.parseFullscreenVideoSize("null"))
        assertNull(WebViewSession.parseFullscreenVideoSize(null))
    }
}
