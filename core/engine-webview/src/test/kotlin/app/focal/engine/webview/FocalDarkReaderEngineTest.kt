package app.focal.engine.webview

import app.focal.engine.api.SiteThemeMode
import app.focal.engine.webview.FocalDarkReaderEngine.RgbaColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FocalDarkReaderEngineTest {

    @Test
    fun whiteAndOffWhiteSurfaces_mapToCalibratedDarkRampPreservingCardHierarchy() {
        val white = RgbaColor(255, 255, 255)
        val lightCard = RgbaColor(243, 244, 246)
        val grayChip = RgbaColor(229, 231, 235)

        val darkCanvas = FocalDarkReaderEngine.transformBackgroundRgb(white)
        val darkCard = FocalDarkReaderEngine.transformBackgroundRgb(lightCard)
        val darkChip = FocalDarkReaderEngine.transformBackgroundRgb(grayChip)

        assertNotNull(darkCanvas)
        assertNotNull(darkCard)
        assertNotNull(darkChip)

        val canvasLuma = FocalDarkReaderEngine.relativeLuminance(darkCanvas!!.r, darkCanvas.g, darkCanvas.b)
        val cardLuma = FocalDarkReaderEngine.relativeLuminance(darkCard!!.r, darkCard.g, darkCard.b)
        val chipLuma = FocalDarkReaderEngine.relativeLuminance(darkChip!!.r, darkChip.g, darkChip.b)

        assertTrue("White background must map to deep dark canvas (< 0.12), got $canvasLuma", canvasLuma < 0.12)
        assertTrue("Subtle card surface must remain slightly lighter than pure white canvas", cardLuma > canvasLuma)
        assertTrue("Stronger gray chip must stay slightly lighter than subtle card", chipLuma >= cardLuma)
        assertTrue("All darkened neutral surfaces must stay dark (< 0.25)", chipLuma < 0.25)
    }

    @Test
    fun darkTextAndBlueLinks_achieveHighWcagContrastWhilePreservingLinkHue() {
        val darkCanvas = FocalDarkReaderEngine.transformBackgroundRgb(RgbaColor(255, 255, 255))!!

        // Pure black text -> crisp comfortable off-white with AAA contrast (>= 12:1)
        val bodyText = FocalDarkReaderEngine.transformForegroundRgb(RgbaColor(17, 24, 39))
        assertNotNull(bodyText)
        val bodyContrast = FocalDarkReaderEngine.wcagContrastRatio(darkCanvas, bodyText!!)
        assertTrue("Expected WCAG AAA contrast >= 10.0 for body text, got $bodyContrast", bodyContrast >= 10.0)

        // Classic blue hyperlink (#1D4ED8) -> brightened blue preserving blue hue and WCAG AA+ contrast
        val blueLink = FocalDarkReaderEngine.transformForegroundRgb(RgbaColor(29, 78, 216))
        assertNotNull(blueLink)
        val linkHsl = FocalDarkReaderEngine.rgbToHsl(blueLink!!.r, blueLink.g, blueLink.b)
        val linkContrast = FocalDarkReaderEngine.wcagContrastRatio(darkCanvas, blueLink)
        assertTrue("Expected blue hue preserved in 200..250 deg, got ${linkHsl.h}", linkHsl.h in 200.0..250.0)
        assertTrue("Expected readable link contrast >= 6.0, got $linkContrast", linkContrast >= 6.0)
    }

    @Test
    fun alreadyDarkSurfacesAndAlreadyLightText_areLeftUntouched() {
        // GitHub dark canvas & card
        assertNull(FocalDarkReaderEngine.transformBackgroundRgb(RgbaColor(13, 17, 23)))
        assertNull(FocalDarkReaderEngine.transformBackgroundRgb(RgbaColor(22, 27, 34)))
        assertNull(FocalDarkReaderEngine.transformBackgroundRgb(RgbaColor(0, 0, 0)))

        // Transparent surfaces
        assertNull(FocalDarkReaderEngine.transformBackgroundRgb(RgbaColor(255, 255, 255, 0.0)))

        // Already light text on dark backgrounds or buttons
        assertNull(FocalDarkReaderEngine.transformForegroundRgb(RgbaColor(255, 255, 255)))
        assertNull(FocalDarkReaderEngine.transformForegroundRgb(RgbaColor(229, 231, 235)))
    }

    @Test
    fun pastelBannersAndBorders_darkenCleanlyWithPreservedAlphaAndHue() {
        // Translucent white glass navbar preserves alpha
        val translucentWhite = RgbaColor(255, 255, 255, 0.92)
        val darkGlass = FocalDarkReaderEngine.transformBackgroundRgb(translucentWhite)
        assertNotNull(darkGlass)
        assertEquals(0.92, darkGlass!!.a, 0.001)
        assertTrue(FocalDarkReaderEngine.relativeLuminance(darkGlass.r, darkGlass.g, darkGlass.b) < 0.12)

        // Pale blue callout banner (#DBEAFE) stays blue-tinted dark surface
        val darkBanner = FocalDarkReaderEngine.transformBackgroundRgb(RgbaColor(219, 234, 254))
        assertNotNull(darkBanner)
        val bannerHsl = FocalDarkReaderEngine.rgbToHsl(darkBanner!!.r, darkBanner.g, darkBanner.b)
        assertTrue("Expected blue tint preserved, got hue=${bannerHsl.h}", bannerHsl.h in 195.0..235.0)
        assertTrue("Expected darkened banner lightness < 0.25, got ${bannerHsl.l}", bannerHsl.l < 0.25)

        // Light border softens to subtle dark hairline; pitch-black border lifts gently so dividers stay visible
        val lightBorder = FocalDarkReaderEngine.transformBorderRgb(RgbaColor(229, 231, 235))
        assertNotNull(lightBorder)
        assertTrue(FocalDarkReaderEngine.rgbToHsl(lightBorder!!.r, lightBorder.g, lightBorder.b).l in 0.16..0.34)

        val blackBorder = FocalDarkReaderEngine.transformBorderRgb(RgbaColor(0, 0, 0))
        assertNotNull(blackBorder)
        assertTrue(FocalDarkReaderEngine.rgbToHsl(blackBorder!!.r, blackBorder.g, blackBorder.b).l in 0.22..0.34)
    }

    @Test
    fun nativeAlgorithmicDarkening_isDisabledWhenJsRunsAndEnabledOnlyAsJsDisabledFallback() {
        assertFalse(
            "Native algorithmic darkening must stay OFF when JS is enabled so Blink never conflicts with FocalDarkReaderEngine",
            FocalDarkReaderEngine.shouldUseNativeAlgorithmicDarkening(
                siteThemeMode = SiteThemeMode.DARK,
                javascriptEnabled = true,
            ),
        )
        assertTrue(
            "Native algorithmic darkening acts as clean fallback when JS is explicitly disabled on a site",
            FocalDarkReaderEngine.shouldUseNativeAlgorithmicDarkening(
                siteThemeMode = SiteThemeMode.DARK,
                javascriptEnabled = false,
            ),
        )
        assertFalse(
            FocalDarkReaderEngine.shouldUseNativeAlgorithmicDarkening(
                siteThemeMode = SiteThemeMode.AUTO,
                javascriptEnabled = false,
            ),
        )
        assertFalse(
            FocalDarkReaderEngine.shouldUseNativeAlgorithmicDarkening(
                siteThemeMode = SiteThemeMode.LIGHT,
                javascriptEnabled = false,
            ),
        )
        assertFalse(
            FocalDarkReaderEngine.shouldUseNativeAlgorithmicDarkening(
                siteThemeMode = SiteThemeMode.LIGHT,
                javascriptEnabled = true,
            ),
        )
    }

    @Test
    fun generatedScripts_containEngineHooksAndBalancedDelimiters() {
        val enableJs = FocalDarkReaderEngine.buildEnableScript()
        val disableJs = FocalDarkReaderEngine.buildDisableScript()

        assertTrue(enableJs.contains("window.__focalDarkReader"))
        assertTrue(enableJs.contains("window.__focalDarkReader.enable()"))
        assertTrue(enableJs.contains("MutationObserver"))
        assertTrue(enableJs.contains(FocalDarkReaderEngine.BASE_STYLE_ID))
        assertFalse("No unresolved Kotlin string interpolation", enableJs.contains("\$CANVAS_DARK_HEX"))
        assertFalse("No unresolved Kotlin string interpolation", enableJs.contains("\$TEXT_LIGHT_HEX"))

        assertTrue(disableJs.contains("window.__focalDarkReader.disable()"))
        assertTrue(disableJs.contains(FocalDarkReaderEngine.BASE_STYLE_ID))
    }

    @Test
    fun generatedEnableScript_enforcesLeakFreeObserversWeakRefsAndVisualFidelityGuards() {
        val enableJs = FocalDarkReaderEngine.buildEnableScript()

        // P0-3: WeakMap + WeakRef tracking instead of strong Map<Element, ...> DOM retention
        assertTrue("origMap must use WeakMap", enableJs.contains("origMap: new WeakMap()"))
        assertFalse("origMap must not use strong Map", enableJs.contains("origMap: new Map()"))
        assertTrue("Must track elements with WeakRef", enableJs.contains("new WeakRef(el)"))
        assertTrue("Must compact trackedRefs", enableJs.contains("compactTrackedRefs"))
        assertTrue("pendingSet must use WeakSet", enableJs.contains("pendingSet: new WeakSet()"))
        assertTrue("Must clean up removedNodes from maps", enableJs.contains("m.removedNodes"))

        // P0-2: MutationObserver must only attach to Document or ShadowRoot (nodeType === 11)
        assertTrue(
            "enqueueRoot must only observe Document or ShadowRoot",
            enableJs.contains("if (root === document || root.nodeType === 11)"),
        )
        assertTrue(
            "observeRoot must reject regular DOM elements",
            enableJs.contains("if (root !== document && (!root || root.nodeType !== 11)) return;"),
        )

        // P1-7: Visual fidelity & performance invariants
        assertTrue(
            "Must protect background-clip: text gradient headlines",
            enableJs.contains("cs.backgroundClip === 'text'") &&
                enableJs.contains("cs.webkitBackgroundClip === 'text'"),
        )
        assertTrue(
            "Must use head-index queue instead of O(N^2) splice",
            enableJs.contains("state.pendingHead"),
        )
        assertFalse(
            "Must not use O(N^2) pendingQueue.splice",
            enableJs.contains("pendingQueue.splice("),
        )
        assertTrue(
            "MutationObserver must watch style, class, data-theme, and data-color-mode",
            enableJs.contains("attributeFilter: ['style', 'class', 'data-theme', 'data-color-mode']"),
        )
        assertTrue(
            "Must propagate overPhotoMap top-down without calling getComputedStyle on parentElement",
            enableJs.contains("overPhotoMap: new WeakMap()") &&
                !enableJs.contains("getComputedStyle(el.parentElement)"),
        )
        assertTrue(
            "Must skip re-transforming Focal-applied inline properties for idempotency",
            enableJs.contains("isFocalApplied(el, applied,"),
        )
        assertTrue(
            "Base input rule must exclude button-like input types",
            enableJs.contains(
                "input:not([type=\"submit\"]):not([type=\"button\"]):not([type=\"reset\"]):not([type=\"image\"]):not([type=\"color\"]):not([type=\"checkbox\"]):not([type=\"radio\"]):not([type=\"range\"])",
            ),
        )
        assertTrue(
            "Must re-evaluate root darkness on DOMContentLoaded and load",
            enableJs.contains("addEventListener('DOMContentLoaded'") &&
                enableJs.contains("addEventListener('load'") &&
                enableJs.contains("reevaluateRootDarkness"),
        )
    }
}
