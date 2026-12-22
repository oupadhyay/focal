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
                javascriptEnabled = true,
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

    @Test
    fun lightMode_darkSurfacesLiftToAlabasterPreservingElevationHierarchy() {
        val darkCanvas = RgbaColor(13, 17, 23)     // #0D1117
        val darkCard = RgbaColor(22, 27, 34)       // #161B22
        val darkElevated = RgbaColor(33, 38, 45)   // #21262D

        val lightCanvas = FocalDarkReaderEngine.transformLightBackgroundRgb(darkCanvas)
        val lightCard = FocalDarkReaderEngine.transformLightBackgroundRgb(darkCard)
        val lightElevated = FocalDarkReaderEngine.transformLightBackgroundRgb(darkElevated)

        assertNotNull(lightCanvas)
        assertNotNull(lightCard)
        assertNotNull(lightElevated)

        val canvasLuma = FocalDarkReaderEngine.relativeLuminance(lightCanvas!!.r, lightCanvas.g, lightCanvas.b)
        val cardLuma = FocalDarkReaderEngine.relativeLuminance(lightCard!!.r, lightCard.g, lightCard.b)
        val elevatedLuma = FocalDarkReaderEngine.relativeLuminance(lightElevated!!.r, lightElevated.g, lightElevated.b)

        assertTrue("Dark canvas must lift to crisp alabaster/white (>= 0.90), got $canvasLuma", canvasLuma >= 0.90)
        assertTrue("Card must remain subtly distinct from canvas ($canvasLuma > $cardLuma)", canvasLuma > cardLuma)
        assertTrue("Elevated surface must preserve relative hierarchy ($cardLuma > $elevatedLuma)", cardLuma > elevatedLuma)
        assertTrue("All lightened surfaces must stay >= 0.80 luma, got $elevatedLuma", elevatedLuma >= 0.80)
        assertTrue(lightCanvas.r > 210 && lightCanvas.g > 210 && lightCanvas.b > 210)
        assertTrue(lightCard.r > 210 && lightCard.g > 210 && lightCard.b > 210)
        assertTrue(lightElevated.r > 210 && lightElevated.g > 210 && lightElevated.b > 210)
    }

    @Test
    fun lightMode_lightTextAndBlueLinksAchieveHighContrastWhilePreservingBlueHue() {
        val lightCanvas = FocalDarkReaderEngine.transformLightBackgroundRgb(RgbaColor(13, 17, 23))!!

        // Body text (#E5E7EB, #FFFFFF, #E6EDF3) -> high-contrast charcoal (>= 10.0 WCAG, r/g/b < 65)
        listOf(
            RgbaColor(229, 231, 235),
            RgbaColor(255, 255, 255),
            RgbaColor(230, 237, 243),
        ).forEach { lightCopy ->
            val charcoal = FocalDarkReaderEngine.transformLightForegroundRgb(lightCopy)
            assertNotNull("Expected light foreground $lightCopy to darken", charcoal)
            val contrast = FocalDarkReaderEngine.wcagContrastRatio(lightCanvas, charcoal!!)
            assertTrue("Expected WCAG contrast >= 10.0 for $lightCopy, got $contrast", contrast >= 10.0)
            assertTrue("Expected charcoal r,g,b < 65 for $lightCopy, got $charcoal", charcoal.r < 65 && charcoal.g < 65 && charcoal.b < 65)
        }

        // Dark-mode blue links (#93C5FD, #79C0FF) -> readable blue preserving hue 200..250 deg & >= 4.5 WCAG
        listOf(
            RgbaColor(147, 197, 253),
            RgbaColor(121, 192, 255),
        ).forEach { pastelBlue ->
            val link = FocalDarkReaderEngine.transformLightForegroundRgb(pastelBlue)
            assertNotNull("Expected pastel blue link $pastelBlue to darken", link)
            val hsl = FocalDarkReaderEngine.rgbToHsl(link!!.r, link.g, link.b)
            val contrast = FocalDarkReaderEngine.wcagContrastRatio(lightCanvas, link)
            assertTrue("Expected blue hue in 200..250 deg for $pastelBlue, got ${hsl.h}", hsl.h in 200.0..250.0)
            assertTrue("Expected WCAG contrast >= 4.5 for $pastelBlue, got $contrast", contrast >= 4.5)
        }
    }

    @Test
    fun lightMode_darkAndWhiteBordersMapToVisibleLightHairlines() {
        val darkBorder = FocalDarkReaderEngine.transformLightBorderRgb(RgbaColor(48, 54, 61))
        val whiteBorder = FocalDarkReaderEngine.transformLightBorderRgb(RgbaColor(255, 255, 255))

        assertNotNull(darkBorder)
        assertNotNull(whiteBorder)

        val darkHsl = FocalDarkReaderEngine.rgbToHsl(darkBorder!!.r, darkBorder.g, darkBorder.b)
        val whiteHsl = FocalDarkReaderEngine.rgbToHsl(whiteBorder!!.r, whiteBorder.g, whiteBorder.b)
        assertTrue("Dark border should map to crisp hairline lightness 0.72..0.88, got ${darkHsl.l}", darkHsl.l in 0.72..0.88)
        assertTrue("White border should map to crisp hairline lightness 0.72..0.88, got ${whiteHsl.l}", whiteHsl.l in 0.72..0.88)
        assertTrue("White border must not vanish into white canvas", whiteBorder.r < 230 && whiteBorder.g < 230 && whiteBorder.b < 230)
    }

    @Test
    fun lightMode_alreadyLightSurfacesDarkTextAndTransparentAlphaAreProtected() {
        // Already-light surfaces untouched
        assertNull(FocalDarkReaderEngine.transformLightBackgroundRgb(RgbaColor(255, 255, 255)))
        assertNull(FocalDarkReaderEngine.transformLightBackgroundRgb(RgbaColor(249, 250, 251)))
        assertNull(FocalDarkReaderEngine.transformLightBackgroundRgb(RgbaColor(243, 244, 246)))

        // Already-dark foregrounds untouched
        assertNull(FocalDarkReaderEngine.transformLightForegroundRgb(RgbaColor(17, 24, 39)))
        assertNull(FocalDarkReaderEngine.transformLightForegroundRgb(RgbaColor(0, 0, 0)))

        // Transparent surface untouched; translucent dark glass preserves alpha +/- 0.001
        assertNull(FocalDarkReaderEngine.transformLightBackgroundRgb(RgbaColor(18, 20, 23, 0.0)))
        val translucent = FocalDarkReaderEngine.transformLightBackgroundRgb(RgbaColor(18, 20, 23, 0.85))
        assertNotNull(translucent)
        assertEquals(0.85, translucent!!.a, 0.001)
        assertTrue(FocalDarkReaderEngine.relativeLuminance(translucent.r, translucent.g, translucent.b) >= 0.85)
    }

    @Test
    fun lightAndModeDispatchedScripts_haveZeroUnresolvedInterpolationsBalancedDelimitersAndRequiredHooks() {
        val darkJs = FocalDarkReaderEngine.buildEnableScript(SiteThemeMode.DARK)
        val lightJs = FocalDarkReaderEngine.buildEnableLightScript()
        val lightViaModeJs = FocalDarkReaderEngine.buildEnableScript(SiteThemeMode.LIGHT)
        val autoViaModeJs = FocalDarkReaderEngine.buildEnableScript(SiteThemeMode.AUTO)

        assertEquals(FocalDarkReaderEngine.buildEnableScript(), darkJs)
        assertEquals(lightJs, lightViaModeJs)
        assertEquals(FocalDarkReaderEngine.buildDisableScript(), autoViaModeJs)

        assertTrue(lightJs.contains("window.__focalDarkReader.enable('light')"))
        assertTrue(lightJs.contains(FocalDarkReaderEngine.CANVAS_LIGHT_HEX))
        assertTrue(lightJs.contains(FocalDarkReaderEngine.TEXT_DARK_HEX))
        assertTrue(lightJs.contains("checkRootNeedsCanvasLight"))
        assertTrue(lightJs.contains("restoreTrackedElements"))
        assertTrue(lightJs.contains("matchMedia"))
        assertTrue(lightJs.contains("reevaluateRootDarkness"))
        assertTrue(lightJs.contains("!isClippedGradientText && !isFocalApplied(el, applied, 'background-color')"))

        assertTrue(lightJs.contains("const overRawPhoto = photoBg || (parentOverPhoto && !hasOpaqueOwnBg);"))
        assertTrue(lightJs.contains("if (!overRawPhoto) {"))
        assertTrue(lightJs.contains("if (mql) {"))
        assertTrue(lightJs.contains("hueMidLuma("))

        listOf(darkJs, lightJs, autoViaModeJs).forEach { script ->
            assertFalse("Unresolved Kotlin interpolation in script", script.contains("\$CANVAS_DARK_HEX"))
            assertFalse("Unresolved Kotlin interpolation in script", script.contains("\$TEXT_LIGHT_HEX"))
            assertFalse("Unresolved Kotlin interpolation in script", script.contains("\$CANVAS_LIGHT_HEX"))
            assertFalse("Unresolved Kotlin interpolation in script", script.contains("\$TEXT_DARK_HEX"))
            assertFalse("Unresolved Kotlin interpolation in script", script.contains("\$BASE_STYLE_ID"))
            assertBalancedJsDelimiters(script)
        }
    }

    @Test
    fun lightMode_saturatedIndigoVioletBlurpleButtonsLiftAboveWcagContrastWhileBrightYellowsStayUntouched() {
        val whiteOnButton = FocalDarkReaderEngine.transformLightForegroundRgb(RgbaColor(255, 255, 255))!!
        val darkCtaButtons = listOf(
            "indigo-600" to RgbaColor(0x4F, 0x46, 0xE5),
            "stripe-blurple" to RgbaColor(0x63, 0x5B, 0xFF),
            "twitch-purple" to RgbaColor(0x91, 0x46, 0xFF),
            "discord-blurple" to RgbaColor(0x58, 0x65, 0xF2),
            "indigo-500" to RgbaColor(0x63, 0x66, 0xF1),
            "violet-500" to RgbaColor(0x8B, 0x5C, 0xF6),
            "purple-500" to RgbaColor(0xA8, 0x55, 0xF7),
            "pure-blue" to RgbaColor(0x00, 0x00, 0xFF),
        )
        for ((name, bg) in darkCtaButtons) {
            val lifted = FocalDarkReaderEngine.transformLightBackgroundRgb(bg)
            assertNotNull("Expected $name ($bg) to lift in LIGHT mode", lifted)
            val cr = FocalDarkReaderEngine.wcagContrastRatio(lifted!!, whiteOnButton)
            assertTrue("Expected $name contrast >= 7.0 against charcoal ink, got $cr (lifted=$lifted)", cr >= 7.0)
        }

        // Bright yellows / ambers already have high luminance (y >= 0.58) and remain untouched
        assertNull(FocalDarkReaderEngine.transformLightBackgroundRgb(RgbaColor(255, 255, 0)))
        assertNull(FocalDarkReaderEngine.transformLightBackgroundRgb(RgbaColor(0xF5, 0x9E, 0x0B)))
    }

    @Test
    fun lightMode_full360HueSweepAndTailwindAccentsClearWcagAaOnCanvasAndCard() {
        val lightCanvas = RgbaColor(0xF8, 0xF9, 0xFA)
        val lightCard = FocalDarkReaderEngine.transformLightBackgroundRgb(RgbaColor(0x16, 0x1B, 0x22))!!

        val namedAccents = listOf(
            "sky-400" to RgbaColor(0x38, 0xBD, 0xF8),
            "lime-400" to RgbaColor(0xA3, 0xE6, 0x35),
            "yellow-400" to RgbaColor(0xFA, 0xCC, 0x15),
            "amber-39.9" to FocalDarkReaderEngine.hslToRgb(39.9, 0.85, 0.65),
            "cyan-180" to FocalDarkReaderEngine.hslToRgb(180.0, 0.80, 0.50),
        )
        for ((name, color) in namedAccents) {
            val fg = FocalDarkReaderEngine.transformLightForegroundRgb(color) ?: color
            val crCanvas = FocalDarkReaderEngine.wcagContrastRatio(lightCanvas, fg)
            val crCard = FocalDarkReaderEngine.wcagContrastRatio(lightCard, fg)
            assertTrue("Expected $name >= 4.5 on #F8F9FA, got $crCanvas (fg=$fg)", crCanvas >= 4.5)
            assertTrue("Expected $name >= 4.5 on lightened #161B22 card, got $crCard (fg=$fg)", crCard >= 4.5)
        }

        val failures = mutableListOf<String>()
        for (hStep in 0 until 36) {
            val h = hStep * 10.0
            for (l in listOf(0.50, 0.65, 0.80)) {
                val input = FocalDarkReaderEngine.hslToRgb(h, 0.80, l)
                val out = FocalDarkReaderEngine.transformLightForegroundRgb(input) ?: input
                val crCanvas = FocalDarkReaderEngine.wcagContrastRatio(lightCanvas, out)
                if (crCanvas < 4.5) {
                    failures += "hsl($h,0.8,$l)->$out crCanvas=${"%.2f".format(crCanvas)}"
                }
            }
        }
        assertTrue("Expected 0 light-mode foreground colors below 4.5:1 on #F8F9FA, got: $failures", failures.isEmpty())
    }

    @Test
    fun documentStartScript_isGatedToTopLevelPagesOfTheSavedOrigin() {
        assertNull(FocalDarkReaderEngine.buildDocumentStartScript("example.com", SiteThemeMode.AUTO))
        assertNull(FocalDarkReaderEngine.buildDocumentStartScript("", SiteThemeMode.DARK))
        assertNull(FocalDarkReaderEngine.buildDocumentStartScript("a'||alert(1)||'", SiteThemeMode.DARK))

        val dark = FocalDarkReaderEngine.buildDocumentStartScript("Example.com", SiteThemeMode.DARK)!!
        assertTrue(dark.contains("if (window.top !== window) return;"))
        assertTrue(dark.contains("if (host !== 'example.com') return;"))
        assertTrue(dark.contains("window.__focalDarkReader.enable();"))
        assertBalancedJsDelimiters(dark)

        val light = FocalDarkReaderEngine.buildDocumentStartScript("example.com", SiteThemeMode.LIGHT)!!
        assertTrue(light.contains("window.__focalDarkReader.enable('light');"))
        assertBalancedJsDelimiters(light)
    }

    private fun assertBalancedJsDelimiters(script: String) {
        val stack = ArrayDeque<Char>()
        var inSingleQuote = false
        var inDoubleQuote = false
        var inLineComment = false
        var inRegex = false
        var escaped = false
        var prevNonSpace = '\u0000'
        var i = 0
        while (i < script.length) {
            val ch = script[i]
            val next = if (i + 1 < script.length) script[i + 1] else '\u0000'
            if (inLineComment) {
                if (ch == '\n') inLineComment = false
                i++
                continue
            }
            if (inSingleQuote) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '\'') {
                    inSingleQuote = false
                }
                i++
                continue
            }
            if (inDoubleQuote) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inDoubleQuote = false
                }
                i++
                continue
            }
            if (inRegex) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '/') {
                    inRegex = false
                }
                i++
                continue
            }
            if (ch == '/' && next == '/') {
                inLineComment = true
                i += 2
                continue
            }
            if (ch == '\'') {
                inSingleQuote = true
                i++
                continue
            }
            if (ch == '"') {
                inDoubleQuote = true
                i++
                continue
            }
            if (ch == '/' && (prevNonSpace == '=' || prevNonSpace == '(' || prevNonSpace == ',' || prevNonSpace == ':' || prevNonSpace == '!')) {
                inRegex = true
                i++
                continue
            }
            when (ch) {
                '{', '(', '[' -> stack.addLast(ch)
                '}' -> assertEquals("Unmatched '}'", '{', stack.removeLastOrNull())
                ')' -> assertEquals("Unmatched ')'", '(', stack.removeLastOrNull())
                ']' -> assertEquals("Unmatched ']'", '[', stack.removeLastOrNull())
            }
            if (!ch.isWhitespace()) prevNonSpace = ch
            i++
        }
        assertFalse("Unterminated single-quoted string", inSingleQuote)
        assertFalse("Unterminated double-quoted string", inDoubleQuote)
        assertFalse("Unterminated regex literal", inRegex)
        assertTrue("Unclosed delimiters remaining: $stack", stack.isEmpty())
    }
}
