package app.focal

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Color
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.adblock.NativeAdblockController
import app.focal.engine.api.OriginKeyNormalizer
import app.focal.engine.api.OriginOverrideLookup
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.SiteThemeMode
import app.focal.engine.webview.FocalDarkReaderEngine
import app.focal.engine.webview.WebEngineSurface
import app.focal.engine.webview.WebViewBrowserEngine
import app.focal.engine.webview.WebViewSession
import app.focal.feature.media.FocalMediaBridge
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.ConcurrentHashMap

/**
 * Robolectric 4.14.1 + Compose tests verifying Feature F7:
 * - Tri-state `SiteThemeMode` (`AUTO`, `LIGHT`, `DARK`) themed `ContextThemeWrapper` + sparse
 *   night-mode-only `Configuration(uiMode)` ownership inside [WebViewSession] and `WarmWebViewPool`.
 * - [WebEngineSurface] host-context delegation, 120Hz zero-allocation memoization, normal detach
 *   vs. LinkPeek reparenting, rapid tab switching, rotation/host-config protection, JS-off teardown,
 *   disposed-session safety, and pre-navigation `loadUrl`/`goBack`/`goForward` switching.
 *
 * Reuses existing Compose Sandbox #4 (`sdk = 34`, `Application::class`, `w412dp-h915dp-xxhdpi`)
 * so ZERO additional Robolectric sandboxes are allocated.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class WebViewSiteThemeContextTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val createdSessions = mutableListOf<WebViewSession>()
    private val createdEngines = mutableListOf<WebViewBrowserEngine>()

    @Before
    fun setUp() {
        FocalMediaBridge.clearAll()
        FocalMediaBridge.clearMediaHandlers()
    }

    @After
    fun tearDown() {
        createdSessions.forEach { runCatching { it.dispose() } }
        createdSessions.clear()
        createdEngines.forEach { runCatching { it.shutdown() } }
        createdEngines.clear()
        FocalMediaBridge.clearAll()
        FocalMediaBridge.clearMediaHandlers()
        ShadowLooper.idleMainLooper()
        RuntimeEnvironment.setQualifiers("+notnight")
    }

    private fun createEngine(
        regularLookup: OriginOverrideLookup = OriginOverrideLookup { null },
        privateLookup: OriginOverrideLookup = OriginOverrideLookup { null },
    ): WebViewBrowserEngine {
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        return WebViewBrowserEngine(
            context = appContext,
            adblockController = NativeAdblockController(autoLoadNativeLibrary = false),
            regularOriginOverrideLookup = regularLookup,
            privateOriginOverrideLookup = privateLookup,
        ).also { createdEngines += it }
    }

    private fun createSession(
        engine: WebViewBrowserEngine,
        isPrivate: Boolean = false,
    ): WebViewSession = (engine.createSession(isPrivate = isPrivate, spaceId = "personal") as WebViewSession)
        .also { createdSessions += it }

    private fun nightMaskOf(context: Context): Int =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK

    private fun resolveIsLightTheme(context: Context): Boolean {
        val ta = context.theme.obtainStyledAttributes(intArrayOf(android.R.attr.isLightTheme))
        return try {
            ta.getBoolean(0, false)
        } finally {
            ta.recycle()
        }
    }

    private fun resolveWindowBackgroundColor(context: Context): Int {
        val tv = TypedValue()
        assertTrue("Theme must define android.R.attr.windowBackground", context.theme.resolveAttribute(android.R.attr.windowBackground, tv, true))
        return if (tv.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
            tv.data
        } else {
            context.resources.getColor(tv.resourceId, context.theme)
        }
    }

    private fun countContextWrappersUntilBase(context: Context, targetBase: Context): Int {
        var current: Context? = context
        var depth = 0
        while (current != null && current !== targetBase && depth < 16) {
            current = (current as? ContextWrapper)?.baseContext
            depth++
        }
        assertSame("Expected base host in ContextWrapper chain within depth $depth", targetBase, current)
        return depth
    }

    private fun containsContextInChain(context: Context, needle: Context): Boolean {
        var current: Context? = context
        var hops = 0
        while (current != null && hops < 16) {
            if (current === needle) return true
            current = (current as? ContextWrapper)?.baseContext
            hops++
        }
        return false
    }

    @Test
    fun siteThemeModeLight_overridesNightSystemAndDarkThemeFocalWithoutMutatingHost() {
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        RuntimeEnvironment.setQualifiers("+night")
        try {
            assertEquals(
                "Precondition: +night qualifier must put appContext into UI_MODE_NIGHT_YES",
                Configuration.UI_MODE_NIGHT_YES,
                nightMaskOf(appContext),
            )
            val darkHost = ContextThemeWrapper(composeRule.activity, R.style.Theme_Focal)
            assertFalse("Theme.Focal host must report isLightTheme=false", resolveIsLightTheme(darkHost))
            assertEquals("Theme.Focal windowBackground must remain black", Color.BLACK, resolveWindowBackgroundColor(darkHost))

            val engine = createEngine()
            val session = createSession(engine)
            session.attachHostContext(darkHost)
            session.setSiteOverrides(
                OriginOverrides(origin = "example.com", siteThemeMode = SiteThemeMode.LIGHT),
            )
            ShadowLooper.idleMainLooper()

            val webConfig = session.webView.context.resources.configuration
            assertEquals(
                "SiteThemeMode.LIGHT must override UI_MODE_NIGHT_YES -> UI_MODE_NIGHT_NO",
                Configuration.UI_MODE_NIGHT_NO,
                webConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK,
            )
            assertTrue(
                "SiteThemeMode.LIGHT must override android:isLightTheme to true for Chromium DarkModeHelper",
                resolveIsLightTheme(session.webView.context),
            )
            assertEquals(
                "Sparse Configuration override must preserve host screenWidthDp",
                412,
                webConfig.screenWidthDp,
            )
            assertEquals(
                "Sparse Configuration override must preserve host orientation",
                darkHost.resources.configuration.orientation,
                webConfig.orientation,
            )
            assertEquals(
                "Sparse Configuration override must preserve host fontScale",
                darkHost.resources.configuration.fontScale,
                webConfig.fontScale,
                0.001f,
            )
            assertEquals(
                "Sparse Configuration override must preserve UI_MODE_TYPE_MASK",
                darkHost.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK,
                webConfig.uiMode and Configuration.UI_MODE_TYPE_MASK,
            )

            // Host Activity & Theme.Focal launch background remain completely untouched
            assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(appContext))
            assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(darkHost))
            assertFalse(resolveIsLightTheme(darkHost))
            assertEquals(Color.BLACK, resolveWindowBackgroundColor(darkHost))
        } finally {
            RuntimeEnvironment.setQualifiers("+notnight")
        }
    }

    @Test
    fun siteThemeModeDark_setsNightModeDarkThemeAndDispatchesDarkReaderScript() {
        val engine = createEngine()
        val session = createSession(engine)
        session.attachHostContext(composeRule.activity)
        session.loadUrl("https://example.com/")
        ShadowLooper.idleMainLooper()

        session.setSiteOverrides(
            OriginOverrides(
                origin = "example.com",
                siteThemeMode = SiteThemeMode.DARK,
                javascriptEnabled = true,
            ),
        )
        ShadowLooper.idleMainLooper()

        assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(session.webView.context))
        assertFalse(resolveIsLightTheme(session.webView.context))
        val evalJs = shadowOf(session.webView).lastEvaluatedJavascript.orEmpty()
        assertTrue(
            "Expected FocalDarkReaderEngine.enable() dispatch for DARK + JS=on, got: $evalJs",
            evalJs.contains("window.__focalDarkReader.enable()"),
        )
    }

    @Test
    fun siteThemeModeAuto_tracksSystemDayAndNightEvenUnderDarkThemeFocal() {
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        assertEquals(Configuration.UI_MODE_NIGHT_NO, nightMaskOf(appContext))
        val darkThemeFocalHost = ContextThemeWrapper(composeRule.activity, R.style.Theme_Focal)
        assertFalse("Host Theme.Focal itself is always dark", resolveIsLightTheme(darkThemeFocalHost))

        val engine = createEngine()
        val daySession = createSession(engine)
        daySession.attachHostContext(darkThemeFocalHost)
        ShadowLooper.idleMainLooper()
        assertEquals(
            "AUTO under daytime system must wrap WebView in UI_MODE_NIGHT_NO",
            Configuration.UI_MODE_NIGHT_NO,
            nightMaskOf(daySession.webView.context),
        )
        assertTrue(
            "AUTO under daytime system must escape Theme.Focal and set isLightTheme=true",
            resolveIsLightTheme(daySession.webView.context),
        )

        RuntimeEnvironment.setQualifiers("+night")
        try {
            assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(appContext))
            val nightSession = createSession(engine)
            nightSession.attachHostContext(darkThemeFocalHost)
            ShadowLooper.idleMainLooper()
            assertEquals(
                "AUTO under night system must wrap WebView in UI_MODE_NIGHT_YES",
                Configuration.UI_MODE_NIGHT_YES,
                nightMaskOf(nightSession.webView.context),
            )
            assertFalse(
                "AUTO under night system must set isLightTheme=false",
                resolveIsLightTheme(nightSession.webView.context),
            )
        } finally {
            RuntimeEnvironment.setQualifiers("+notnight")
        }
    }

    @Test
    fun webEngineSurface_delegatesToSessionAndPreservesThemeAcrossRecompositions() {
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        RuntimeEnvironment.setQualifiers("+night")
        try {
            assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(appContext))
            val engine = createEngine()
            val session = createSession(engine)
            session.setSiteOverrides(OriginOverrides(origin = "example.com", siteThemeMode = SiteThemeMode.LIGHT))

            var recomposeTick by mutableIntStateOf(0)
            composeRule.setContent {
                val tick = recomposeTick
                if (tick >= 0) {
                    WebEngineSurface(session = session)
                }
            }
            composeRule.waitForIdle()

            val wrapper = session.webView.context as MutableContextWrapper
            val initialBase = wrapper.baseContext
            assertEquals(Configuration.UI_MODE_NIGHT_NO, nightMaskOf(session.webView.context))
            assertTrue(resolveIsLightTheme(session.webView.context))

            // 6 consecutive recompositions must keep LIGHT active AND preserve exact baseContext ref (0 allocations)
            repeat(6) {
                recomposeTick++
                composeRule.waitForIdle()
                assertEquals(Configuration.UI_MODE_NIGHT_NO, nightMaskOf(session.webView.context))
                assertTrue(resolveIsLightTheme(session.webView.context))
                assertSame("120Hz recomposition must hit O(1) memoization fast path", initialBase, wrapper.baseContext)
            }

            // Live switch LIGHT -> DARK -> AUTO
            session.setSiteOverrides(OriginOverrides(origin = "example.com", siteThemeMode = SiteThemeMode.DARK))
            composeRule.waitForIdle()
            assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(session.webView.context))
            assertFalse(resolveIsLightTheme(session.webView.context))
            assertNotSame(initialBase, wrapper.baseContext)

            session.setSiteOverrides(OriginOverrides(origin = "example.com", siteThemeMode = SiteThemeMode.AUTO))
            composeRule.waitForIdle()
            assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(session.webView.context))
            assertFalse(resolveIsLightTheme(session.webView.context))
        } finally {
            RuntimeEnvironment.setQualifiers("+notnight")
        }
    }

    @Test
    fun repeatedModeToggles_keepWrapperDepthStrictlyBoundedAndReturnToNightOnAuto() {
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        RuntimeEnvironment.setQualifiers("+night")
        try {
            assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(appContext))
            val engine = createEngine()
            val session = createSession(engine)
            val activity = composeRule.activity
            session.attachHostContext(activity)

            val cycle = listOf(
                SiteThemeMode.AUTO,
                SiteThemeMode.LIGHT,
                SiteThemeMode.DARK,
                SiteThemeMode.LIGHT,
                SiteThemeMode.AUTO,
            )
            repeat(10) {
                cycle.forEach { mode ->
                    session.setSiteOverrides(OriginOverrides(origin = "toggle.example", siteThemeMode = mode))
                    ShadowLooper.idleMainLooper()
                    val expectedNight = if (mode == SiteThemeMode.LIGHT) {
                        Configuration.UI_MODE_NIGHT_NO
                    } else {
                        Configuration.UI_MODE_NIGHT_YES
                    }
                    assertEquals("Mode $mode must yield night=$expectedNight", expectedNight, nightMaskOf(session.webView.context))
                    assertEquals(
                        "Wrapper depth must remain strictly 2 (MutableContextWrapper -> FocalSiteThemeContextWrapper -> Activity)",
                        2,
                        countContextWrappersUntilBase(session.webView.context, activity),
                    )
                }
            }
            assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(session.webView.context))
        } finally {
            RuntimeEnvironment.setQualifiers("+notnight")
        }
    }

    @Test
    fun detachReleasesActivityReferenceWhileLinkPeekReparentPreservesTheme() {
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        RuntimeEnvironment.setQualifiers("+night")
        try {
            val engine = createEngine()
            val session = createSession(engine)
            session.setSiteOverrides(OriginOverrides(origin = "peek.example", siteThemeMode = SiteThemeMode.LIGHT))
            val activity = composeRule.activity

            var showSurface by mutableStateOf(true)
            composeRule.setContent {
                if (showSurface) {
                    WebEngineSurface(session = session)
                }
            }
            composeRule.waitForIdle()
            assertTrue("Mounted WebEngineSurface must chain host Activity", containsContextInChain(session.webView.context, activity))
            assertEquals(Configuration.UI_MODE_NIGHT_NO, nightMaskOf(session.webView.context))

            // Normal detach: releases Activity reference back to appContext while keeping LIGHT
            showSurface = false
            composeRule.waitForIdle()
            assertFalse("Normal detach must drop Activity reference to prevent leaks", containsContextInChain(session.webView.context, activity))
            assertTrue("Normal detach must rebase onto appContext", containsContextInChain(session.webView.context, appContext))
            assertEquals(Configuration.UI_MODE_NIGHT_NO, nightMaskOf(session.webView.context))

            // Re-mount, then simulate LinkPeek promotion reparenting BEFORE old WebEngineSurface releases
            showSurface = true
            composeRule.waitForIdle()
            assertTrue(containsContextInChain(session.webView.context, activity))

            val promotedHost = FrameLayout(activity)
            (session.webView.parent as? android.view.ViewGroup)?.removeView(session.webView)
            promotedHost.addView(session.webView)

            showSurface = false
            composeRule.waitForIdle()
            assertTrue(
                "Reparented LinkPeek promotion must NOT detach Activity when WebView already moved to promoted host",
                containsContextInChain(session.webView.context, activity),
            )
            assertEquals(
                "Reparented LinkPeek promotion must preserve LIGHT uiMode",
                Configuration.UI_MODE_NIGHT_NO,
                nightMaskOf(session.webView.context),
            )
            promotedHost.removeView(session.webView)
        } finally {
            RuntimeEnvironment.setQualifiers("+notnight")
        }
    }

    @Test
    fun rapidTabSwitchingInWebEngineSurface_isolatesLightAndAutoSessions() {
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        RuntimeEnvironment.setQualifiers("+night")
        try {
            assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(appContext))
            val engine = createEngine()
            val lightSession = createSession(engine).apply {
                setSiteOverrides(OriginOverrides(origin = "site-light.example", siteThemeMode = SiteThemeMode.LIGHT))
            }
            val autoSession = createSession(engine).apply {
                setSiteOverrides(OriginOverrides(origin = "site-auto.example", siteThemeMode = SiteThemeMode.AUTO))
            }

            var activeSession by mutableStateOf<WebViewSession>(lightSession)
            composeRule.setContent {
                WebEngineSurface(session = activeSession)
            }
            composeRule.waitForIdle()

            repeat(5) {
                activeSession = lightSession
                composeRule.waitForIdle()
                assertEquals(Configuration.UI_MODE_NIGHT_NO, nightMaskOf(lightSession.webView.context))
                assertTrue(resolveIsLightTheme(lightSession.webView.context))

                activeSession = autoSession
                composeRule.waitForIdle()
                assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(autoSession.webView.context))
                assertFalse(resolveIsLightTheme(autoSession.webView.context))
            }
        } finally {
            RuntimeEnvironment.setQualifiers("+notnight")
        }
    }

    @Test
    fun hostConfigurationChangeDuringRotation_neverClobbersLockedLightModeAndUpdatesAuto() {
        val engine = createEngine()
        val session = createSession(engine)
        session.attachHostContext(composeRule.activity)

        // 1. Lock session to LIGHT; dispatch synthetic landscape + UI_MODE_NIGHT_YES config
        session.setSiteOverrides(OriginOverrides(origin = "locked.example", siteThemeMode = SiteThemeMode.LIGHT))
        ShadowLooper.idleMainLooper()
        assertEquals(Configuration.UI_MODE_NIGHT_NO, nightMaskOf(session.webView.context))

        val incomingNightRotation = Configuration(composeRule.activity.resources.configuration).apply {
            orientation = Configuration.ORIENTATION_LANDSCAPE
            uiMode = Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_YES
        }
        session.webView.dispatchConfigurationChanged(incomingNightRotation)
        assertEquals(
            "Host rotation/night config dispatch must NEVER clobber locked LIGHT mode",
            Configuration.UI_MODE_NIGHT_NO,
            nightMaskOf(session.webView.context),
        )
        assertTrue(resolveIsLightTheme(session.webView.context))

        // 2. Switch to AUTO under daytime (+notnight), then dispatch live OS flip to UI_MODE_NIGHT_YES
        session.setSiteOverrides(OriginOverrides(origin = "auto.example", siteThemeMode = SiteThemeMode.AUTO))
        ShadowLooper.idleMainLooper()
        assertEquals(Configuration.UI_MODE_NIGHT_NO, nightMaskOf(session.webView.context))

        val incomingOsNightFlip = Configuration(composeRule.activity.resources.configuration).apply {
            uiMode = Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_YES
        }
        session.webView.dispatchConfigurationChanged(incomingOsNightFlip)
        assertEquals(
            "AUTO session must track incoming OS night flip synchronously without recursion",
            Configuration.UI_MODE_NIGHT_YES,
            nightMaskOf(session.webView.context),
        )
        assertFalse(resolveIsLightTheme(session.webView.context))
    }

    @Test
    fun jsOffTransitionAndZeroReloadModeSwitching_dispatchesExpectedScriptsAndSettings() {
        val engine = createEngine()
        val session = createSession(engine)
        session.attachHostContext(composeRule.activity)
        session.loadUrl("https://example.com/")
        ShadowLooper.idleMainLooper()
        val shadowWv = shadowOf(session.webView)

        // (AUTO, JS=on) -> (LIGHT, JS=on): dispatches enable('light') & UI_MODE_NIGHT_NO
        session.setSiteOverrides(
            OriginOverrides(origin = "example.com", siteThemeMode = SiteThemeMode.LIGHT, javascriptEnabled = true),
        )
        ShadowLooper.idleMainLooper()
        assertEquals(Configuration.UI_MODE_NIGHT_NO, nightMaskOf(session.webView.context))
        assertTrue(session.webView.settings.javaScriptEnabled)
        assertTrue(
            "Expected enable('light') on (LIGHT, JS=on), got: ${shadowWv.lastEvaluatedJavascript}",
            shadowWv.lastEvaluatedJavascript.orEmpty().contains("window.__focalDarkReader.enable('light')"),
        )

        // (LIGHT, JS=on) -> (LIGHT, JS=off): MUST dispatch disable() BEFORE javaScriptEnabled becomes false
        session.setSiteOverrides(
            OriginOverrides(origin = "example.com", siteThemeMode = SiteThemeMode.LIGHT, javascriptEnabled = false),
        )
        ShadowLooper.idleMainLooper()
        assertEquals(Configuration.UI_MODE_NIGHT_NO, nightMaskOf(session.webView.context))
        assertFalse(session.webView.settings.javaScriptEnabled)
        assertTrue(
            "Expected pre-JS-off buildDisableScript() teardown, got: ${shadowWv.lastEvaluatedJavascript}",
            shadowWv.lastEvaluatedJavascript.orEmpty().contains("window.__focalDarkReader.disable()"),
        )
        assertFalse(FocalDarkReaderEngine.shouldUseNativeAlgorithmicDarkening(SiteThemeMode.LIGHT, false))

        // (LIGHT, JS=off) -> (DARK, JS=off): switches uiMode to NIGHT, keeps JS off (no JS eval required)
        session.setSiteOverrides(
            OriginOverrides(origin = "example.com", siteThemeMode = SiteThemeMode.DARK, javascriptEnabled = false),
        )
        ShadowLooper.idleMainLooper()
        assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(session.webView.context))
        assertFalse(session.webView.settings.javaScriptEnabled)
        assertTrue(FocalDarkReaderEngine.shouldUseNativeAlgorithmicDarkening(SiteThemeMode.DARK, false))

        // (DARK, JS=off) -> (DARK, JS=on): re-enables JS & dispatches zero-arg enable()
        session.setSiteOverrides(
            OriginOverrides(origin = "example.com", siteThemeMode = SiteThemeMode.DARK, javascriptEnabled = true),
        )
        ShadowLooper.idleMainLooper()
        assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(session.webView.context))
        assertTrue(session.webView.settings.javaScriptEnabled)
        assertTrue(
            "Expected zero-arg enable() on (DARK, JS=on), got: ${shadowWv.lastEvaluatedJavascript}",
            shadowWv.lastEvaluatedJavascript.orEmpty().contains("window.__focalDarkReader.enable()"),
        )

        // (DARK, JS=on) -> (AUTO, JS=on): dispatches disable() without reload
        session.setSiteOverrides(
            OriginOverrides(origin = "example.com", siteThemeMode = SiteThemeMode.AUTO, javascriptEnabled = true),
        )
        ShadowLooper.idleMainLooper()
        assertTrue(
            "Expected disable() on DARK -> AUTO, got: ${shadowWv.lastEvaluatedJavascript}",
            shadowWv.lastEvaluatedJavascript.orEmpty().contains("window.__focalDarkReader.disable()"),
        )
    }

    @Test
    fun disposedSession_ignoresSetSiteOverridesAttachAndDetachSafely() {
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        val engine = createEngine()
        val session = createSession(engine)
        session.attachHostContext(composeRule.activity)
        session.dispose()
        ShadowLooper.idleMainLooper()

        // All post-dispose operations must be safe no-ops and leave baseContext reset to appContext
        session.setSiteOverrides(OriginOverrides(origin = "example.com", siteThemeMode = SiteThemeMode.LIGHT))
        session.attachHostContext(composeRule.activity)
        session.detachHostContext()
        ShadowLooper.idleMainLooper()

        val wrapper = session.webView.context as MutableContextWrapper
        assertSame("Disposed WebView baseContext must remain appContext", appContext, wrapper.baseContext)
    }

    @Test
    fun preNavigationOverrides_switchWebViewUiModeAcrossLoadUrlBackForward() {
        val overrides = ConcurrentHashMap<String, OriginOverrides>()
        overrides["site-a.example"] = OriginOverrides(origin = "site-a.example", siteThemeMode = SiteThemeMode.LIGHT)
        overrides["site-b.example"] = OriginOverrides(origin = "site-b.example", siteThemeMode = SiteThemeMode.DARK)

        val engine = createEngine(
            regularLookup = OriginOverrideLookup { raw -> overrides[OriginKeyNormalizer.normalize(raw)] },
        )
        val session = createSession(engine)
        val shadowWv = shadowOf(session.webView)

        session.loadUrl("https://site-a.example/page1")
        shadowWv.pushEntryToHistory("https://site-a.example/page1")
        assertEquals(Configuration.UI_MODE_NIGHT_NO, nightMaskOf(session.webView.context))
        assertTrue(resolveIsLightTheme(session.webView.context))

        session.loadUrl("https://site-b.example/page2")
        shadowWv.pushEntryToHistory("https://site-b.example/page2")
        assertEquals(Configuration.UI_MODE_NIGHT_YES, nightMaskOf(session.webView.context))
        assertFalse(resolveIsLightTheme(session.webView.context))

        assertTrue("goBack must succeed with 2 entries in history", session.goBack())
        assertEquals(
            "goBack() must switch WebView uiMode synchronously to site-a.example (LIGHT)",
            Configuration.UI_MODE_NIGHT_NO,
            nightMaskOf(session.webView.context),
        )
        assertTrue(resolveIsLightTheme(session.webView.context))

        assertTrue("goForward must succeed after goBack", session.goForward())
        assertEquals(
            "goForward() must switch WebView uiMode synchronously to site-b.example (DARK)",
            Configuration.UI_MODE_NIGHT_YES,
            nightMaskOf(session.webView.context),
        )
        assertFalse(resolveIsLightTheme(session.webView.context))
    }
}
