package app.focal.engine.webview

import android.content.res.Configuration
import app.focal.engine.api.SiteThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewSiteThemeContextResolutionTest {

    @Test
    fun resolve_mapsAllSiteThemeModesAcrossDayNightAndUndefinedSystemUiModes() {
        val daySystemUiMode = Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_NO
        val nightSystemUiMode = Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_YES
        val undefinedSystemUiMode = Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_UNDEFINED

        // AUTO tracks system night mode (undefined safely defaults to daytime light)
        assertEquals(
            ResolvedSiteThemeContext(
                targetMode = SiteThemeMode.AUTO,
                effectiveNightMode = Configuration.UI_MODE_NIGHT_NO,
                themeResId = WebViewSiteThemeContext.THEME_LIGHT_RES_ID,
                isDark = false,
            ),
            WebViewSiteThemeContext.resolve(SiteThemeMode.AUTO, daySystemUiMode),
        )
        assertEquals(
            ResolvedSiteThemeContext(
                targetMode = SiteThemeMode.AUTO,
                effectiveNightMode = Configuration.UI_MODE_NIGHT_YES,
                themeResId = WebViewSiteThemeContext.THEME_DARK_RES_ID,
                isDark = true,
            ),
            WebViewSiteThemeContext.resolve(SiteThemeMode.AUTO, nightSystemUiMode),
        )
        assertEquals(
            ResolvedSiteThemeContext(
                targetMode = SiteThemeMode.AUTO,
                effectiveNightMode = Configuration.UI_MODE_NIGHT_NO,
                themeResId = WebViewSiteThemeContext.THEME_LIGHT_RES_ID,
                isDark = false,
            ),
            WebViewSiteThemeContext.resolve(SiteThemeMode.AUTO, undefinedSystemUiMode),
        )

        // LIGHT forces UI_MODE_NIGHT_NO + light Material theme across all 3 system states
        listOf(daySystemUiMode, nightSystemUiMode, undefinedSystemUiMode).forEach { systemUiMode ->
            assertEquals(
                ResolvedSiteThemeContext(
                    targetMode = SiteThemeMode.LIGHT,
                    effectiveNightMode = Configuration.UI_MODE_NIGHT_NO,
                    themeResId = WebViewSiteThemeContext.THEME_LIGHT_RES_ID,
                    isDark = false,
                ),
                WebViewSiteThemeContext.resolve(SiteThemeMode.LIGHT, systemUiMode),
            )
        }

        // DARK forces UI_MODE_NIGHT_YES + dark Material theme across all 3 system states
        listOf(daySystemUiMode, nightSystemUiMode, undefinedSystemUiMode).forEach { systemUiMode ->
            assertEquals(
                ResolvedSiteThemeContext(
                    targetMode = SiteThemeMode.DARK,
                    effectiveNightMode = Configuration.UI_MODE_NIGHT_YES,
                    themeResId = WebViewSiteThemeContext.THEME_DARK_RES_ID,
                    isDark = true,
                ),
                WebViewSiteThemeContext.resolve(SiteThemeMode.DARK, systemUiMode),
            )
        }
    }

    @Test
    fun sanitizeIncomingUiMode_locksNightBitsToContextWhilePreservingUiModeType() {
        val incomingNormalNight = Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_YES
        val lightContext = Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_NO
        assertEquals(
            Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_NO,
            WebViewSiteThemeContext.sanitizeIncomingUiMode(incomingNormalNight, lightContext),
        )

        val incomingDeskDay = Configuration.UI_MODE_TYPE_DESK or Configuration.UI_MODE_NIGHT_NO
        val darkContext = Configuration.UI_MODE_NIGHT_YES
        assertEquals(
            Configuration.UI_MODE_TYPE_DESK or Configuration.UI_MODE_NIGHT_YES,
            WebViewSiteThemeContext.sanitizeIncomingUiMode(incomingDeskDay, darkContext),
        )

        // Undefined context night bits preserve incoming uiMode verbatim
        assertEquals(
            incomingNormalNight,
            WebViewSiteThemeContext.sanitizeIncomingUiMode(
                incomingUiMode = incomingNormalNight,
                contextUiMode = Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_UNDEFINED,
            ),
        )
    }

    @Test
    fun shouldReapply_memoizesStrictlyByHostIdentityModeSystemNightAndActiveWrapper() {
        data class EqualHostStub(val id: String)

        val hostA = EqualHostStub("activity")
        val hostACopy = EqualHostStub("activity") // equals(hostA) == true, but distinct instance (!==)

        assertFalse(
            "Exact same host reference, mode, systemNightMode, and active wrapper must hit O(1) fast path",
            WebViewSiteThemeContext.shouldReapply(
                previousBaseHost = hostA,
                nextBaseHost = hostA,
                previousMode = SiteThemeMode.LIGHT,
                nextMode = SiteThemeMode.LIGHT,
                previousSystemNightMode = Configuration.UI_MODE_NIGHT_YES,
                nextSystemNightMode = Configuration.UI_MODE_NIGHT_YES,
                hasActiveWrapper = true,
            ),
        )

        assertTrue(
            "Distinct host instance with equal hashCode/equals must force reapply (strict === check)",
            WebViewSiteThemeContext.shouldReapply(
                previousBaseHost = hostA,
                nextBaseHost = hostACopy,
                previousMode = SiteThemeMode.LIGHT,
                nextMode = SiteThemeMode.LIGHT,
                previousSystemNightMode = Configuration.UI_MODE_NIGHT_YES,
                nextSystemNightMode = Configuration.UI_MODE_NIGHT_YES,
                hasActiveWrapper = true,
            ),
        )

        assertTrue(
            "Changing SiteThemeMode must force reapply",
            WebViewSiteThemeContext.shouldReapply(
                previousBaseHost = hostA,
                nextBaseHost = hostA,
                previousMode = SiteThemeMode.LIGHT,
                nextMode = SiteThemeMode.DARK,
                previousSystemNightMode = Configuration.UI_MODE_NIGHT_YES,
                nextSystemNightMode = Configuration.UI_MODE_NIGHT_YES,
                hasActiveWrapper = true,
            ),
        )

        assertTrue(
            "Changing system night mode must force reapply",
            WebViewSiteThemeContext.shouldReapply(
                previousBaseHost = hostA,
                nextBaseHost = hostA,
                previousMode = SiteThemeMode.AUTO,
                nextMode = SiteThemeMode.AUTO,
                previousSystemNightMode = Configuration.UI_MODE_NIGHT_NO,
                nextSystemNightMode = Configuration.UI_MODE_NIGHT_YES,
                hasActiveWrapper = true,
            ),
        )

        assertTrue(
            "Missing active FocalSiteThemeContextWrapper must force reapply",
            WebViewSiteThemeContext.shouldReapply(
                previousBaseHost = hostA,
                nextBaseHost = hostA,
                previousMode = SiteThemeMode.LIGHT,
                nextMode = SiteThemeMode.LIGHT,
                previousSystemNightMode = Configuration.UI_MODE_NIGHT_YES,
                nextSystemNightMode = Configuration.UI_MODE_NIGHT_YES,
                hasActiveWrapper = false,
            ),
        )
    }
}
