package app.focal.engine.webview

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserIdentityTest {
    private val phoneDefault =
        "Mozilla/5.0 (Linux; Android 16; Pixel 9 Pro XL Build/BP4A.251205.006; wv) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Version/4.0 Chrome/143.0.7499.34 Mobile Safari/537.36"

    @Test
    fun phoneModelBuildAndWebViewMarkAreRemoved() {
        assertEquals(
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Mobile Safari/537.36",
            BrowserIdentity.mobileUserAgent(phoneDefault),
        )
    }

    @Test
    fun tabletsStayTabletsAndRepeatedUseChangesNothing() {
        val tablet = BrowserIdentity.mobileUserAgent(phoneDefault.replace("Mobile ", ""))
        assertEquals(
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36",
            tablet,
        )
        assertEquals(tablet, BrowserIdentity.mobileUserAgent(tablet))
    }

    @Test
    fun desktopFollowsTheEngineVersion() {
        assertEquals(
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36",
            BrowserIdentity.desktopUserAgent(BrowserIdentity.mobileUserAgent(phoneDefault)),
        )
    }

    @Test
    fun unknownUserAgentIsKept() {
        assertEquals("user", BrowserIdentity.mobileUserAgent("user"))
        assertEquals("", BrowserIdentity.mobileUserAgent(""))
    }
}
