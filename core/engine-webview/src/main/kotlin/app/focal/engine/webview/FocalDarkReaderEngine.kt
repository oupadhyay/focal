package app.focal.engine.webview

import app.focal.engine.api.SiteThemeMode
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Perceptual HSL-based Dynamic Dark Mode engine inspired by Dark Reader's Dynamic Theme architecture.
 *
 * Why this replaces naive `color-scheme: dark` + `WebSettingsCompat.setAlgorithmicDarkeningAllowed`:
 * - Injecting `html { color-scheme: dark !important; }` actually **disables** Chromium WebView's
 *   `ALGORITHMIC_DARKENING` on Android 13+, causing light pages to briefly flash black and snap
 *   back to white while only unstyled scrollbars/icons change.
 * - Naive `filter: invert(1)` on `<html>` breaks `position: fixed` headers and inverts photos/hero
 *   backgrounds.
 * - Instead, [FocalDarkReaderEngine] inspects resolved computed colors (including CSS variables,
 *   cross-origin CDN stylesheets, Tailwind v4 `oklch(...)` / `color(srgb ...)` via 1x1 canvas
 *   fallback, gradients, borders, and dark monochrome inline SVGs), transforms them in perceptual
 *   HSL space onto Focal's calibrated OLED charcoal ramp (`#121417`–`#242830`), leaves photos,
 *   videos, canvases, and already-dark surfaces untouched, watches live SPA mutations via
 *   `MutationObserver`, and snapshots every touched inline property so disabling restores the
 *   original webpage instantaneously without reloading.
 */
object FocalDarkReaderEngine {

    const val BASE_STYLE_ID = "focal-dark-reader-base"
    const val CANVAS_DARK_HEX = "#121417"
    const val TEXT_LIGHT_HEX = "#E5E7EB"
    const val CANVAS_LIGHT_HEX = "#F8F9FA"
    const val TEXT_DARK_HEX = "#1A1D24"

    data class RgbaColor(
        val r: Int,
        val g: Int,
        val b: Int,
        val a: Double = 1.0,
    )

    data class HslColor(
        val h: Double,
        val s: Double,
        val l: Double,
    )

    /** Relative BT.709 luminance in `[0.0, 1.0]`. */
    fun relativeLuminance(r: Int, g: Int, b: Int): Double {
        return (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
    }

    /** WCAG 2.1 contrast ratio between two opaque RGB colors (`[1.0, 21.0]`). */
    fun wcagContrastRatio(c1: RgbaColor, c2: RgbaColor): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        val l1 = 0.2126 * channel(c1.r) + 0.7152 * channel(c1.g) + 0.0722 * channel(c1.b)
        val l2 = 0.2126 * channel(c2.r) + 0.7152 * channel(c2.g) + 0.0722 * channel(c2.b)
        val hi = max(l1, l2)
        val lo = min(l1, l2)
        return (hi + 0.05) / (lo + 0.05)
    }

    fun rgbToHsl(r: Int, g: Int, b: Int): HslColor {
        val rf = r / 255.0
        val gf = g / 255.0
        val bf = b / 255.0
        val maxC = max(rf, max(gf, bf))
        val minC = min(rf, min(gf, bf))
        val l = (maxC + minC) * 0.5
        val d = maxC - minC
        if (d < 1e-6) return HslColor(0.0, 0.0, l)
        val s = if (l > 0.5) d / (2.0 - maxC - minC) else d / (maxC + minC)
        val hRaw = when (maxC) {
            rf -> ((gf - bf) / d) + (if (gf < bf) 6.0 else 0.0)
            gf -> ((bf - rf) / d) + 2.0
            else -> ((rf - gf) / d) + 4.0
        }
        return HslColor((hRaw * 60.0) % 360.0, s.coerceIn(0.0, 1.0), l.coerceIn(0.0, 1.0))
    }

    fun hslToRgb(h: Double, s: Double, l: Double, a: Double = 1.0): RgbaColor {
        val c = (1.0 - abs(2.0 * l - 1.0)) * s
        val hh = (((h % 360.0) + 360.0) % 360.0) / 60.0
        val x = c * (1.0 - abs((hh % 2.0) - 1.0))
        val (r1, g1, b1) = when {
            hh < 1.0 -> Triple(c, x, 0.0)
            hh < 2.0 -> Triple(x, c, 0.0)
            hh < 3.0 -> Triple(0.0, c, x)
            hh < 4.0 -> Triple(0.0, x, c)
            hh < 5.0 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        val m = l - c * 0.5
        return RgbaColor(
            r = ((r1 + m) * 255.0).roundToInt().coerceIn(0, 255),
            g = ((g1 + m) * 255.0).roundToInt().coerceIn(0, 255),
            b = ((b1 + m) * 255.0).roundToInt().coerceIn(0, 255),
            a = a.coerceIn(0.0, 1.0),
        )
    }

    /**
     * Transforms a painted background color onto Focal's dark OLED surface ramp while preserving
     * relative card elevation and brand hues. Returns `null` if the surface is transparent or
     * already dark enough to remain untouched.
     */
    fun transformBackgroundRgb(color: RgbaColor): RgbaColor? {
        if (color.a <= 0.01) return null
        val y = relativeLuminance(color.r, color.g, color.b)
        val (h, s, l) = rgbToHsl(color.r, color.g, color.b)
        if (y <= 0.22 && l <= 0.28) return null

        return if (s <= 0.16) {
            val newL = (0.075 + (1.0 - l) * 0.24).coerceIn(0.075, 0.24)
            val newH = if (s < 0.04) 220.0 else h
            val newS = if (s < 0.04) 0.10 else min(s, 0.10)
            hslToRgb(newH, newS, newL, color.a)
        } else if (l > 0.62) {
            val newL = (0.12 + (1.0 - l) * 0.28).coerceIn(0.12, 0.24)
            val newS = min(s * 0.72, 0.55)
            hslToRgb(h, newS, newL, color.a)
        } else if (y > 0.34 || l > 0.45) {
            val newL = min(l * 0.68, 0.36).coerceAtLeast(0.16)
            val newS = min(s, 0.72)
            hslToRgb(h, newS, newL, color.a)
        } else {
            null
        }
    }

    /**
     * Transforms a text/foreground color so dark copy maps onto comfortable off-white and dark
     * colored links/headings brighten cleanly while preserving hue. Returns `null` if already light.
     */
    fun transformForegroundRgb(color: RgbaColor): RgbaColor? {
        if (color.a <= 0.01) return null
        val y = relativeLuminance(color.r, color.g, color.b)
        val (h, s, l) = rgbToHsl(color.r, color.g, color.b)
        if (y >= 0.48 && l >= 0.58) return null

        return if (s <= 0.18) {
            val newL = (0.90 - l * 0.44).coerceIn(0.64, 0.91)
            val newH = if (s < 0.04) 220.0 else h
            val newS = if (s < 0.04) 0.08 else min(s, 0.08)
            hslToRgb(newH, newS, newL, color.a)
        } else {
            val blueBoost = if (h in 205.0..265.0) 0.06 else 0.0
            val newL = (0.84 - l * 0.25 + blueBoost).coerceIn(0.68, 0.85)
            val newS = s.coerceIn(0.45, 0.82)
            hslToRgb(h, newS, newL, color.a)
        }
    }

    /**
     * Transforms border/divider colors into subtle dark hairlines without vanishing pitch-black borders.
     */
    fun transformBorderRgb(color: RgbaColor): RgbaColor? {
        if (color.a <= 0.01) return null
        val (h, s, l) = rgbToHsl(color.r, color.g, color.b)
        if (l in 0.16..0.34 && s <= 0.15) return null
        return if (l > 0.34) {
            val newL = (0.18 + (1.0 - l) * 0.18).coerceIn(0.18, 0.32)
            val newS = min(s * 0.65, 0.40)
            hslToRgb(if (s < 0.04) 220.0 else h, if (s < 0.04) 0.10 else newS, newL, color.a)
        } else {
            val newL = 0.28
            hslToRgb(if (s < 0.04) 220.0 else h, min(s, 0.35), newL, color.a)
        }
    }

    private fun hueMidLuminance(h: Double, s: Double): Double {
        val hh = (((h % 360.0) + 360.0) % 360.0) / 60.0
        val x = s * (1.0 - abs((hh % 2.0) - 1.0))
        val (r1, g1, b1) = when {
            hh < 1.0 -> Triple(s, x, 0.0)
            hh < 2.0 -> Triple(x, s, 0.0)
            hh < 3.0 -> Triple(0.0, s, x)
            hh < 4.0 -> Triple(0.0, x, s)
            hh < 5.0 -> Triple(x, 0.0, s)
            else -> Triple(s, 0.0, x)
        }
        val m = 0.5 - s * 0.5
        return 0.2126 * (r1 + m) + 0.7152 * (g1 + m) + 0.0722 * (b1 + m)
    }

    /**
     * Symmetric perceptual HSL transform lifting inherently dark surfaces onto Focal's crisp
     * alabaster/white ramp (`#F8F9FA`–`#EDEEEF`) while preserving relative elevation and brand
     * hues. Returns `null` if transparent or already light enough to remain untouched.
     */
    fun transformLightBackgroundRgb(color: RgbaColor): RgbaColor? {
        if (color.a <= 0.01) return null
        val y = relativeLuminance(color.r, color.g, color.b)
        val (h, s, l) = rgbToHsl(color.r, color.g, color.b)
        if (y >= 0.72 && l >= 0.68) return null
        val chroma = (max(color.r, max(color.g, color.b)) - min(color.r, min(color.g, color.b))) / 255.0

        return if (s <= 0.16 || chroma <= 0.10) {
            val newL = (0.995 - l * 0.42).coerceIn(0.82, 0.995)
            val newH = if (s < 0.04) 220.0 else h
            val newS = if (s < 0.04) 0.04 else min(s * 0.25, 0.12)
            hslToRgb(newH, newS, newL, color.a)
        } else if (l < 0.38) {
            val newL = (0.94 - l * 0.24).coerceIn(0.84, 0.94)
            val newS = min(s * 0.72, 0.58)
            hslToRgb(h, newS, newL, color.a)
        } else if (y < 0.58) {
            val newL = max(l * 1.45, 0.84).coerceAtMost(0.92)
            val newS = min(s * 0.68, 0.54)
            hslToRgb(h, newS, newL, color.a)
        } else {
            null
        }
    }

    /**
     * Symmetric perceptual HSL transform mapping light dark-mode copy onto high-contrast charcoal
     * and darkening pastel links/accents for WCAG AA+ readability on light canvases while
     * preserving hue. Returns `null` if transparent or already dark.
     */
    fun transformLightForegroundRgb(color: RgbaColor): RgbaColor? {
        if (color.a <= 0.01) return null
        val y = relativeLuminance(color.r, color.g, color.b)
        val (h, s, l) = rgbToHsl(color.r, color.g, color.b)
        if (y <= 0.42 && l <= 0.48) return null
        val chroma = (max(color.r, max(color.g, color.b)) - min(color.r, min(color.g, color.b))) / 255.0

        return if (s <= 0.18 || chroma <= 0.10) {
            val newL = (0.10 + (1.0 - l) * 0.42).coerceIn(0.10, 0.36)
            val newH = if (s < 0.04) 220.0 else h
            val newS = if (s < 0.04) 0.08 else min(s * 0.25, 0.12)
            hslToRgb(newH, newS, newL, color.a)
        } else {
            val newS = s.coerceIn(0.55, 0.88)
            val brightHueDrop = max(0.0, hueMidLuminance(h, newS) - 0.28) * 0.31
            val newL = (0.38 - max(l - 0.45, 0.0) * 0.14 - brightHueDrop).coerceIn(0.20, 0.38)
            hslToRgb(h, newS, newL, color.a)
        }
    }

    /**
     * Transforms dark or stark-white borders into crisp, visible light-mode hairlines without
     * vanishing against alabaster/white surfaces.
     */
    fun transformLightBorderRgb(color: RgbaColor): RgbaColor? {
        if (color.a <= 0.01) return null
        val (h, s, l) = rgbToHsl(color.r, color.g, color.b)
        val chroma = (max(color.r, max(color.g, color.b)) - min(color.r, min(color.g, color.b))) / 255.0
        if (l in 0.72..0.88 && (s <= 0.16 || chroma <= 0.10)) return null
        return if (l < 0.72) {
            val newL = (0.86 - l * 0.16).coerceIn(0.74, 0.86)
            val newH = if (s < 0.04) 220.0 else h
            val newS = if (s < 0.04 || chroma <= 0.10) 0.08 else min(s * 0.55, 0.38)
            hslToRgb(newH, newS, newL, color.a)
        } else {
            val newL = 0.78
            val newH = if (s < 0.04) 220.0 else h
            val newS = if (s < 0.04 || chroma <= 0.10) 0.08 else min(s * 0.45, 0.32)
            hslToRgb(newH, newS, newL, color.a)
        }
    }

    /**
     * Returns JavaScript that installs (idempotently) and enables Focal's Dynamic Dark Reader engine
     * on the active document in Dark mode.
     */
    fun buildEnableScript(): String = """
        (function() {
          $ENGINE_BOOTSTRAP_JS
          if (window.__focalDarkReader) {
            window.__focalDarkReader.enable();
          }
        })();
    """.trimIndent()

    /**
     * Returns JavaScript that installs (idempotently) and enables Focal's symmetric perceptual HSL
     * Light mode fallback on the active document.
     */
    fun buildEnableLightScript(): String = """
        (function() {
          $ENGINE_BOOTSTRAP_JS
          if (window.__focalDarkReader) {
            window.__focalDarkReader.enable('light');
          }
        })();
    """.trimIndent()

    /**
     * Dispatches the appropriate script for [mode]: [SiteThemeMode.DARK] enables dark mode,
     * [SiteThemeMode.LIGHT] enables perceptual light mode, and [SiteThemeMode.AUTO] disables.
     */
    fun buildEnableScript(mode: SiteThemeMode): String = when (mode) {
        SiteThemeMode.DARK -> buildEnableScript()
        SiteThemeMode.LIGHT -> buildEnableLightScript()
        SiteThemeMode.AUTO -> buildDisableScript()
    }

    /**
     * Returns a `DOCUMENT_START` script that themes the page before its first paint, or `null`
     * when [mode] is [SiteThemeMode.AUTO] or [origin] is blank.
     *
     * The script stays registered on the WebView across navigations and redirects, so it checks
     * that the live document is a top-level page of [origin] before doing anything. It waits for
     * `<head>` to be parsed (still before first paint) so the base stylesheet lands in the same
     * place as the later `onPageCommitVisible` injection.
     */
    fun buildDocumentStartScript(origin: String, mode: SiteThemeMode): String? {
        if (mode == SiteThemeMode.AUTO) return null
        val safeOrigin = origin.trim().lowercase()
        if (safeOrigin.isEmpty() || safeOrigin.any { it in "'\\\n\r\u2028\u2029" }) return null
        return """
            (function() {
              if (window.top !== window) return;
              const host = (location.hostname || '').toLowerCase().replace(/^www\./, '');
              if (host !== '$safeOrigin') return;
              function start() {
                ${buildEnableScript(mode)}
              }
              if (document.head) { start(); return; }
              const headObserver = new MutationObserver(function() {
                if (!document.head) return;
                headObserver.disconnect();
                start();
              });
              headObserver.observe(document, { childList: true, subtree: true });
            })();
        """.trimIndent()
    }

    /**
     * Returns JavaScript that cleanly disables Focal's Dynamic Dark Reader engine, disconnects its
     * MutationObserver, removes injected stylesheets, and restores every original inline style.
     */
    fun buildDisableScript(): String = """
        (function() {
          if (window.__focalDarkReader) {
            window.__focalDarkReader.disable();
          } else {
            const base = document.getElementById('$BASE_STYLE_ID');
            if (base) base.remove();
          }
        })();
    """.trimIndent()

    /**
     * Returns whether WebView's built-in `ALGORITHMIC_DARKENING` should be enabled.
     *
     * Kept `false` whenever JavaScript is enabled so Chromium's built-in darkening never fights
     * or double-inverts [FocalDarkReaderEngine], falling back to `true` only when the user has
     * explicitly disabled JavaScript on a site with Dark Web Pages enabled.
     */
    fun shouldUseNativeAlgorithmicDarkening(
        siteThemeMode: SiteThemeMode,
        javascriptEnabled: Boolean,
    ): Boolean = siteThemeMode == SiteThemeMode.DARK && !javascriptEnabled

    // Not a `const val`: the compiler would copy this 42 KB script into every builder that uses it.
    private val ENGINE_BOOTSTRAP_JS: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        """
        if (!window.__focalDarkReader) {
          (function() {
            const BASE_STYLE_ID = '$BASE_STYLE_ID';
            const SKIP_TAGS = new Set([
              'SCRIPT', 'STYLE', 'LINK', 'META', 'HEAD', 'TITLE', 'NOSCRIPT',
              'TEMPLATE', 'BR', 'WBR', 'SOURCE', 'TRACK', 'PARAM', 'BASE'
            ]);
            const MEDIA_TAGS = new Set([
              'IMG', 'VIDEO', 'PICTURE', 'CANVAS', 'IFRAME', 'AUDIO', 'OBJECT', 'EMBED'
            ]);
            const SVG_SHAPE_TAGS = new Set([
              'svg', 'path', 'circle', 'rect', 'polygon', 'line', 'polyline', 'ellipse', 'g', 'text', 'tspan'
            ]);
            const GRADIENT_COLOR_RE = /rgba?\([^)]+\)|hsla?\([^)]+\)|oklch\([^)]+\)|oklab\([^)]+\)|color\([^)]+\)/gi;
            const RGB_RE = /^rgba?\(\s*([\d.]+)[,\s]+([\d.]+)[,\s]+([\d.]+)(?:\s*[,\/]\s*([\d.]+%?))?\s*\)$/i;
            const HAS_WEAK_REF = typeof WeakRef === 'function';

            const state = {
              enabled: false,
              mode: 'dark',
              rootNeedsDark: true,
              rootNeedsLight: false,
              isApplying: false,
              origMap: new WeakMap(),
              appliedMap: new WeakMap(),
              overPhotoMap: new WeakMap(),
              trackedSet: new WeakSet(),
              trackedRefs: [],
              reevalSet: new WeakSet(),
              styleChangedSet: new WeakSet(),
              needsCompact: false,
              needsRootReeval: false,
              observers: new Set(),
              observedRoots: new WeakSet(),
              pendingQueue: [],
              pendingHead: 0,
              pendingSet: new WeakSet(),
              rafId: 0,
              parseCache: new Map(),
              bgCache: new Map(),
              fgCache: new Map(),
              borderCache: new Map(),
              canvasCtx: null,
              domReadyHandler: null,
              loadHandler: null,
              sheetLoadHandler: null,
              colorSchemeMql: null,
              colorSchemeHandler: null
            };

            function clearColorCaches() {
              state.bgCache.clear();
              state.fgCache.clear();
              state.borderCache.clear();
            }

            function clamp(v, lo, hi) { return v < lo ? lo : (v > hi ? hi : v); }

            function getCanvasCtx() {
              if (!state.canvasCtx) {
                try {
                  const c = document.createElement('canvas');
                  c.width = 1;
                  c.height = 1;
                  state.canvasCtx = c.getContext('2d', { willReadFrequently: true });
                } catch (_) {
                  state.canvasCtx = null;
                }
              }
              return state.canvasCtx;
            }

            function parseColor(raw) {
              if (!raw || raw === 'none' || raw === 'transparent' || raw === 'inherit' || raw === 'initial') {
                return null;
              }
              if (state.parseCache.has(raw)) return state.parseCache.get(raw);
              let parsed = null;
              const m = RGB_RE.exec(raw.trim());
              if (m) {
                let a = 1;
                if (m[4] !== undefined) {
                  a = m[4].endsWith('%') ? parseFloat(m[4]) / 100 : parseFloat(m[4]);
                }
                parsed = [
                  clamp(Math.round(parseFloat(m[1])), 0, 255),
                  clamp(Math.round(parseFloat(m[2])), 0, 255),
                  clamp(Math.round(parseFloat(m[3])), 0, 255),
                  clamp(isNaN(a) ? 1 : a, 0, 1)
                ];
              } else {
                const ctx = getCanvasCtx();
                if (ctx) {
                  try {
                    ctx.clearRect(0, 0, 1, 1);
                    ctx.fillStyle = 'rgba(0,0,0,0)';
                    ctx.fillStyle = raw;
                    ctx.fillRect(0, 0, 1, 1);
                    const d = ctx.getImageData(0, 0, 1, 1).data;
                    parsed = [d[0], d[1], d[2], d[3] / 255];
                  } catch (_) {
                    parsed = null;
                  }
                }
              }
              if (state.parseCache.size > 1024) state.parseCache.clear();
              state.parseCache.set(raw, parsed);
              return parsed;
            }

            function rgbToHsl(r, g, b) {
              const rf = r / 255, gf = g / 255, bf = b / 255;
              const maxC = Math.max(rf, gf, bf);
              const minC = Math.min(rf, gf, bf);
              const l = (maxC + minC) * 0.5;
              const d = maxC - minC;
              if (d < 1e-6) return [0, 0, l];
              const s = l > 0.5 ? d / (2 - maxC - minC) : d / (maxC + minC);
              let h = 0;
              if (maxC === rf) h = ((gf - bf) / d) + (gf < bf ? 6 : 0);
              else if (maxC === gf) h = ((bf - rf) / d) + 2;
              else h = ((rf - gf) / d) + 4;
              return [(h * 60) % 360, clamp(s, 0, 1), clamp(l, 0, 1)];
            }

            function hslToRgbaCss(h, s, l, a) {
              const c = (1 - Math.abs(2 * l - 1)) * s;
              const hh = (((h % 360) + 360) % 360) / 60;
              const x = c * (1 - Math.abs((hh % 2) - 1));
              let r1 = 0, g1 = 0, b1 = 0;
              if (hh < 1) { r1 = c; g1 = x; }
              else if (hh < 2) { r1 = x; g1 = c; }
              else if (hh < 3) { g1 = c; b1 = x; }
              else if (hh < 4) { g1 = x; b1 = c; }
              else if (hh < 5) { r1 = x; b1 = c; }
              else { r1 = c; b1 = x; }
              const m = l - c * 0.5;
              const r = clamp(Math.round((r1 + m) * 255), 0, 255);
              const g = clamp(Math.round((g1 + m) * 255), 0, 255);
              const b = clamp(Math.round((b1 + m) * 255), 0, 255);
              if (a >= 0.995) return 'rgb(' + r + ', ' + g + ', ' + b + ')';
              return 'rgba(' + r + ', ' + g + ', ' + b + ', ' + (Math.round(a * 1000) / 1000) + ')';
            }

            function luma(r, g, b) {
              return (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255;
            }

            function transformBgDark(c) {
              const y = luma(c[0], c[1], c[2]);
              const hsl = rgbToHsl(c[0], c[1], c[2]);
              const h = hsl[0], s = hsl[1], l = hsl[2];
              if (y <= 0.22 && l <= 0.28) return null;
              if (s <= 0.16) {
                const newL = clamp(0.075 + (1 - l) * 0.24, 0.075, 0.24);
                return hslToRgbaCss(s < 0.04 ? 220 : h, s < 0.04 ? 0.10 : Math.min(s, 0.10), newL, c[3]);
              } else if (l > 0.62) {
                const newL = clamp(0.12 + (1 - l) * 0.28, 0.12, 0.24);
                return hslToRgbaCss(h, Math.min(s * 0.72, 0.55), newL, c[3]);
              } else if (y > 0.34 || l > 0.45) {
                const newL = Math.max(0.16, Math.min(l * 0.68, 0.36));
                return hslToRgbaCss(h, Math.min(s, 0.72), newL, c[3]);
              }
              return null;
            }

            function hueMidLuma(h, s) {
              const hh = (((h % 360) + 360) % 360) / 60;
              const x = s * (1 - Math.abs((hh % 2) - 1));
              let r1 = 0, g1 = 0, b1 = 0;
              if (hh < 1) { r1 = s; g1 = x; }
              else if (hh < 2) { r1 = x; g1 = s; }
              else if (hh < 3) { g1 = s; b1 = x; }
              else if (hh < 4) { g1 = x; b1 = s; }
              else if (hh < 5) { r1 = x; b1 = s; }
              else { r1 = s; b1 = x; }
              const m = 0.5 - s * 0.5;
              return 0.2126 * (r1 + m) + 0.7152 * (g1 + m) + 0.0722 * (b1 + m);
            }

            function transformBgLight(c) {
              const y = luma(c[0], c[1], c[2]);
              const hsl = rgbToHsl(c[0], c[1], c[2]);
              const h = hsl[0], s = hsl[1], l = hsl[2];
              if (y >= 0.72 && l >= 0.68) return null;
              const chroma = (Math.max(c[0], c[1], c[2]) - Math.min(c[0], c[1], c[2])) / 255;
              if (s <= 0.16 || chroma <= 0.10) {
                const newL = clamp(0.995 - l * 0.42, 0.82, 0.995);
                return hslToRgbaCss(s < 0.04 ? 220 : h, s < 0.04 ? 0.04 : Math.min(s * 0.25, 0.12), newL, c[3]);
              } else if (l < 0.38) {
                const newL = clamp(0.94 - l * 0.24, 0.84, 0.94);
                return hslToRgbaCss(h, Math.min(s * 0.72, 0.58), newL, c[3]);
              } else if (y < 0.58) {
                const newL = Math.min(Math.max(l * 1.45, 0.84), 0.92);
                return hslToRgbaCss(h, Math.min(s * 0.68, 0.54), newL, c[3]);
              }
              return null;
            }

            function transformBg(raw) {
              if (state.bgCache.has(raw)) return state.bgCache.get(raw);
              const c = parseColor(raw);
              let out = null;
              if (c && c[3] > 0.01) {
                out = (state.mode === 'light') ? transformBgLight(c) : transformBgDark(c);
              }
              if (state.bgCache.size > 1024) state.bgCache.clear();
              state.bgCache.set(raw, out);
              return out;
            }

            function transformFgDark(c) {
              const y = luma(c[0], c[1], c[2]);
              const hsl = rgbToHsl(c[0], c[1], c[2]);
              const h = hsl[0], s = hsl[1], l = hsl[2];
              if (y >= 0.48 && l >= 0.58) return null;
              if (s <= 0.18) {
                const newL = clamp(0.90 - l * 0.44, 0.64, 0.91);
                return hslToRgbaCss(s < 0.04 ? 220 : h, s < 0.04 ? 0.08 : Math.min(s, 0.08), newL, c[3]);
              } else {
                const blueBoost = (h >= 205 && h <= 265) ? 0.06 : 0;
                const newL = clamp(0.84 - l * 0.25 + blueBoost, 0.68, 0.85);
                return hslToRgbaCss(h, clamp(s, 0.45, 0.82), newL, c[3]);
              }
            }

            function transformFgLight(c) {
              const y = luma(c[0], c[1], c[2]);
              const hsl = rgbToHsl(c[0], c[1], c[2]);
              const h = hsl[0], s = hsl[1], l = hsl[2];
              if (y <= 0.42 && l <= 0.48) return null;
              const chroma = (Math.max(c[0], c[1], c[2]) - Math.min(c[0], c[1], c[2])) / 255;
              if (s <= 0.18 || chroma <= 0.10) {
                const newL = clamp(0.10 + (1 - l) * 0.42, 0.10, 0.36);
                return hslToRgbaCss(s < 0.04 ? 220 : h, s < 0.04 ? 0.08 : Math.min(s * 0.25, 0.12), newL, c[3]);
              } else {
                const newS = clamp(s, 0.55, 0.88);
                const brightHueDrop = Math.max(0, hueMidLuma(h, newS) - 0.28) * 0.31;
                const newL = clamp(0.38 - Math.max(l - 0.45, 0) * 0.14 - brightHueDrop, 0.20, 0.38);
                return hslToRgbaCss(h, newS, newL, c[3]);
              }
            }

            function transformFg(raw) {
              if (state.fgCache.has(raw)) return state.fgCache.get(raw);
              const c = parseColor(raw);
              let out = null;
              if (c && c[3] > 0.01) {
                out = (state.mode === 'light') ? transformFgLight(c) : transformFgDark(c);
              }
              if (state.fgCache.size > 1024) state.fgCache.clear();
              state.fgCache.set(raw, out);
              return out;
            }

            function transformBorderDark(c) {
              const hsl = rgbToHsl(c[0], c[1], c[2]);
              const h = hsl[0], s = hsl[1], l = hsl[2];
              if (l >= 0.16 && l <= 0.34 && s <= 0.15) return null;
              if (l > 0.34) {
                const newL = clamp(0.18 + (1 - l) * 0.18, 0.18, 0.32);
                return hslToRgbaCss(s < 0.04 ? 220 : h, s < 0.04 ? 0.10 : Math.min(s * 0.65, 0.40), newL, c[3]);
              } else {
                return hslToRgbaCss(s < 0.04 ? 220 : h, Math.min(s, 0.35), 0.28, c[3]);
              }
            }

            function transformBorderLight(c) {
              const hsl = rgbToHsl(c[0], c[1], c[2]);
              const h = hsl[0], s = hsl[1], l = hsl[2];
              const chroma = (Math.max(c[0], c[1], c[2]) - Math.min(c[0], c[1], c[2])) / 255;
              if (l >= 0.72 && l <= 0.88 && (s <= 0.16 || chroma <= 0.10)) return null;
              if (l < 0.72) {
                const newL = clamp(0.86 - l * 0.16, 0.74, 0.86);
                return hslToRgbaCss(s < 0.04 ? 220 : h, (s < 0.04 || chroma <= 0.10) ? 0.08 : Math.min(s * 0.55, 0.38), newL, c[3]);
              } else {
                return hslToRgbaCss(s < 0.04 ? 220 : h, (s < 0.04 || chroma <= 0.10) ? 0.08 : Math.min(s * 0.45, 0.32), 0.78, c[3]);
              }
            }

            function transformBorder(raw) {
              if (state.borderCache.has(raw)) return state.borderCache.get(raw);
              const c = parseColor(raw);
              let out = null;
              if (c && c[3] > 0.01) {
                out = (state.mode === 'light') ? transformBorderLight(c) : transformBorderDark(c);
              }
              if (state.borderCache.size > 1024) state.borderCache.clear();
              state.borderCache.set(raw, out);
              return out;
            }

            function transformGradient(bgImg) {
              if (!bgImg || bgImg.indexOf('gradient(') === -1) return null;
              let changed = false;
              const replaced = bgImg.replace(GRADIENT_COLOR_RE, function(token) {
                const next = transformBg(token);
                if (next) {
                  changed = true;
                  return next;
                }
                return token;
              });
              return changed ? replaced : null;
            }

            function transformShadow(shadow) {
              if (state.mode === 'light') return null;
              if (!shadow || shadow === 'none') return null;
              let changed = false;
              const replaced = shadow.replace(GRADIENT_COLOR_RE, function(token) {
                const c = parseColor(token);
                if (c && c[3] > 0.05 && luma(c[0], c[1], c[2]) > 0.65) {
                  const next = transformBg(token);
                  if (next) {
                    changed = true;
                    return next;
                  }
                }
                return token;
              });
              return changed ? replaced : null;
            }

            function ensureBaseStyle(needsCanvasTransform) {
              let style = document.getElementById(BASE_STYLE_ID);
              if (!style) {
                style = document.createElement('style');
                style.id = BASE_STYLE_ID;
                (document.head || document.documentElement).appendChild(style);
              }
              if (state.mode === 'light') {
                const rootAndInputRules = needsCanvasTransform
                  ? 'html { background-color: $CANVAS_LIGHT_HEX !important; color: $TEXT_DARK_HEX; } ' +
                    'input:not([type="submit"]):not([type="button"]):not([type="reset"]):not([type="image"]):not([type="color"]):not([type="checkbox"]):not([type="radio"]):not([type="range"]), textarea, select { ' +
                    'background-color: #FFFFFF !important; color: $TEXT_DARK_HEX !important; border-color: #CBD5E1 !important; } ' +
                    'input::placeholder, textarea::placeholder { color: #64748B !important; } ' +
                    'hr { border-color: #E2E8F0 !important; } '
                  : '';
                style.textContent =
                  ':root { color-scheme: light !important; } ' +
                  rootAndInputRules;
                return;
              }
              const rootAndInputRules = needsCanvasTransform
                ? 'html { background-color: $CANVAS_DARK_HEX !important; color: $TEXT_LIGHT_HEX; } ' +
                  'input:not([type="submit"]):not([type="button"]):not([type="reset"]):not([type="image"]):not([type="color"]):not([type="checkbox"]):not([type="radio"]):not([type="range"]), textarea, select { ' +
                  'background-color: #1A1D24 !important; color: $TEXT_LIGHT_HEX !important; border-color: #323743 !important; } ' +
                  'input::placeholder, textarea::placeholder { color: #8E95A3 !important; } ' +
                  'hr { border-color: #2A2E37 !important; } '
                : '';
              style.textContent =
                ':root { color-scheme: dark !important; } ' +
                rootAndInputRules +
                '::selection { background-color: #35589A !important; color: #F4F5F7 !important; }';
            }

            function trackElement(el) {
              if (!el || state.trackedSet.has(el)) return;
              state.trackedSet.add(el);
              state.trackedRefs.push(HAS_WEAK_REF ? new WeakRef(el) : el);
              if (state.trackedRefs.length > 1024 && (state.trackedRefs.length % 256) === 0) {
                state.needsCompact = true;
              }
            }

            function compactTrackedRefs() {
              const refs = state.trackedRefs;
              let writeIdx = 0;
              for (let i = 0; i < refs.length; i++) {
                const entry = refs[i];
                const el = HAS_WEAK_REF ? entry.deref() : entry;
                if (el && el.isConnected && state.origMap.has(el)) {
                  refs[writeIdx++] = entry;
                } else if (el) {
                  state.trackedSet.delete(el);
                }
              }
              refs.length = writeIdx;
            }

            function forgetDetachedNode(node) {
              if (!node || node.nodeType !== 1) return;
              state.origMap.delete(node);
              state.appliedMap.delete(node);
              state.overPhotoMap.delete(node);
              state.trackedSet.delete(node);
              state.reevalSet.delete(node);
              state.styleChangedSet.delete(node);
              state.pendingSet.delete(node);
              if (node.querySelectorAll) {
                const descendants = node.querySelectorAll('*');
                for (let i = 0; i < descendants.length; i++) {
                  const d = descendants[i];
                  state.origMap.delete(d);
                  state.appliedMap.delete(d);
                  state.overPhotoMap.delete(d);
                  state.trackedSet.delete(d);
                  state.reevalSet.delete(d);
                  state.styleChangedSet.delete(d);
                  state.pendingSet.delete(d);
                }
              }
            }

            function restoreElement(el) {
              const orig = state.origMap.get(el);
              if (!orig || !el.style) return;
              for (const prop in orig) {
                const entry = orig[prop];
                if (entry[0]) {
                  el.style.setProperty(prop, entry[0], entry[1]);
                } else {
                  el.style.removeProperty(prop);
                }
              }
              state.origMap.delete(el);
              state.appliedMap.delete(el);
              state.trackedSet.delete(el);
            }

            function pruneExternallyMutatedStyleProps(el) {
              const applied = state.appliedMap.get(el);
              if (!applied || !el.style) return;
              const orig = state.origMap.get(el);
              for (const prop in applied) {
                if (el.style.getPropertyValue(prop) !== applied[prop]) {
                  delete applied[prop];
                  if (orig) delete orig[prop];
                }
              }
            }

            function isFocalApplied(el, applied, prop) {
              if (!applied || !(prop in applied) || !el.style) return false;
              return el.style.getPropertyValue(prop) === applied[prop];
            }

            function recordAndSet(el, prop, value) {
              if (!el || !el.style) return;
              let applied = state.appliedMap.get(el);
              if (applied && applied[prop] === value && el.style.getPropertyValue(prop) === value) return;
              let orig = state.origMap.get(el);
              if (!orig) {
                orig = Object.create(null);
                state.origMap.set(el, orig);
                trackElement(el);
              }
              if (!(prop in orig)) {
                orig[prop] = [el.style.getPropertyValue(prop), el.style.getPropertyPriority(prop)];
              }
              el.style.setProperty(prop, value, 'important');
              if (!applied) {
                applied = Object.create(null);
                state.appliedMap.set(el, applied);
              }
              applied[prop] = el.style.getPropertyValue(prop) || value;
            }

            function hasPhotoBackground(bgImg) {
              return !!bgImg && bgImg !== 'none' && bgImg.indexOf('url(') !== -1;
            }

            function isDarkNeutralColor(raw) {
              const c = parseColor(raw);
              if (!c || c[3] <= 0.05) return false;
              const hsl = rgbToHsl(c[0], c[1], c[2]);
              return hsl[2] < 0.32 && hsl[1] <= 0.18;
            }

            function isLightNeutralColor(raw) {
              const c = parseColor(raw);
              if (!c || c[3] <= 0.05) return false;
              const hsl = rgbToHsl(c[0], c[1], c[2]);
              const chroma = (Math.max(c[0], c[1], c[2]) - Math.min(c[0], c[1], c[2])) / 255;
              return hsl[2] > 0.72 && (hsl[1] <= 0.18 || chroma <= 0.10);
            }

            function analyzeElement(el) {
              if (state.mode === 'light' && !state.rootNeedsLight) return null;
              if (!el || el.nodeType !== 1 || !el.style) return null;
              const tag = el.tagName ? el.tagName.toUpperCase() : '';
              if (SKIP_TAGS.has(tag)) return null;
              if (MEDIA_TAGS.has(tag)) {
                state.overPhotoMap.set(el, true);
                return null;
              }

              const cs = window.getComputedStyle(el);
              if (!cs || cs.display === 'none') return null;

              const applied = state.appliedMap.get(el);
              const updates = [];
              const bgImg = cs.backgroundImage;
              const photoBg = hasPhotoBackground(bgImg);
              const isRootOrBody = (el === document.documentElement || el === document.body);
              const isClippedGradientText =
                cs.backgroundClip === 'text' ||
                cs.webkitBackgroundClip === 'text' ||
                (typeof cs.getPropertyValue === 'function' &&
                  (cs.getPropertyValue('background-clip') === 'text' ||
                    cs.getPropertyValue('-webkit-background-clip') === 'text'));

              const bg = cs.backgroundColor;
              const parsedBg = parseColor(bg);

              // Propagate overPhotoMap top-down BEFORE transforming backgrounds/gradients so
              // child gradient or translucent legibility scrims inside a photo hero stay intact
              // alongside their overlay text, while opaque nested cards lighten both bg and text.
              const hasOpaqueOwnBg = !!(parsedBg && parsedBg[3] >= 0.35);
              const parentEl = el.parentElement;
              const parentOverPhoto = !!(
                parentEl &&
                (state.overPhotoMap.get(parentEl) === true ||
                  (parentEl.tagName && MEDIA_TAGS.has(parentEl.tagName.toUpperCase())))
              );
              const overRawPhoto = photoBg || (parentOverPhoto && !hasOpaqueOwnBg);
              state.overPhotoMap.set(el, overRawPhoto);

              if (!overRawPhoto) {
                if (!isClippedGradientText && !isFocalApplied(el, applied, 'background-color')) {
                  if (state.mode === 'light') {
                    if (isRootOrBody && state.rootNeedsLight && (!parsedBg || parsedBg[3] <= 0.01)) {
                      updates.push(['background-color', '$CANVAS_LIGHT_HEX']);
                    } else {
                      const nextBg = transformBg(bg);
                      if (nextBg) updates.push(['background-color', nextBg]);
                    }
                  } else {
                    if (isRootOrBody && state.rootNeedsDark && (!parsedBg || parsedBg[3] <= 0.01)) {
                      updates.push(['background-color', '$CANVAS_DARK_HEX']);
                    } else {
                      const nextBg = transformBg(bg);
                      if (nextBg) updates.push(['background-color', nextBg]);
                    }
                  }
                }
                if (!isClippedGradientText && !isFocalApplied(el, applied, 'background-image')) {
                  const nextGrad = transformGradient(bgImg);
                  if (nextGrad) updates.push(['background-image', nextGrad]);
                }
              }

              if (!overRawPhoto && !isClippedGradientText && !isFocalApplied(el, applied, 'color')) {
                const nextFg = transformFg(cs.color);
                if (nextFg) updates.push(['color', nextFg]);
              }

              if (cs.borderTopWidth !== '0px' && !isFocalApplied(el, applied, 'border-top-color')) {
                const bTop = transformBorder(cs.borderTopColor);
                if (bTop) updates.push(['border-top-color', bTop]);
              }
              if (cs.borderRightWidth !== '0px' && !isFocalApplied(el, applied, 'border-right-color')) {
                const bRight = transformBorder(cs.borderRightColor);
                if (bRight) updates.push(['border-right-color', bRight]);
              }
              if (cs.borderBottomWidth !== '0px' && !isFocalApplied(el, applied, 'border-bottom-color')) {
                const bBottom = transformBorder(cs.borderBottomColor);
                if (bBottom) updates.push(['border-bottom-color', bBottom]);
              }
              if (cs.borderLeftWidth !== '0px' && !isFocalApplied(el, applied, 'border-left-color')) {
                const bLeft = transformBorder(cs.borderLeftColor);
                if (bLeft) updates.push(['border-left-color', bLeft]);
              }
              if (
                cs.outlineStyle !== 'none' &&
                cs.outlineWidth !== '0px' &&
                !isFocalApplied(el, applied, 'outline-color')
              ) {
                const nextOut = transformBorder(cs.outlineColor);
                if (nextOut) updates.push(['outline-color', nextOut]);
              }

              if (!isFocalApplied(el, applied, 'box-shadow')) {
                const nextShadow = transformShadow(cs.boxShadow);
                if (nextShadow) updates.push(['box-shadow', nextShadow]);
              }

              const lowerTag = el.tagName ? el.tagName.toLowerCase() : '';
              if (SVG_SHAPE_TAGS.has(lowerTag) && !overRawPhoto) {
                if (state.mode === 'light') {
                  if (!isFocalApplied(el, applied, 'fill')) {
                    const fill = cs.fill;
                    if (fill && fill !== 'none' && isLightNeutralColor(fill)) {
                      updates.push(['fill', '$TEXT_DARK_HEX']);
                    }
                  }
                  if (!isFocalApplied(el, applied, 'stroke')) {
                    const stroke = cs.stroke;
                    if (stroke && stroke !== 'none' && isLightNeutralColor(stroke)) {
                      updates.push(['stroke', '$TEXT_DARK_HEX']);
                    }
                  }
                } else {
                  if (!isFocalApplied(el, applied, 'fill')) {
                    const fill = cs.fill;
                    if (fill && fill !== 'none' && isDarkNeutralColor(fill)) {
                      updates.push(['fill', '$TEXT_LIGHT_HEX']);
                    }
                  }
                  if (!isFocalApplied(el, applied, 'stroke')) {
                    const stroke = cs.stroke;
                    if (stroke && stroke !== 'none' && isDarkNeutralColor(stroke)) {
                      updates.push(['stroke', '$TEXT_LIGHT_HEX']);
                    }
                  }
                }
              }

              return updates.length > 0 ? { el: el, updates: updates } : null;
            }

            // While the page loads, sites with `transition: background-color` would otherwise
            // animate from their original color to the themed one. Suspend transitions only for
            // the duration of one themed write; settled pages keep all of their animations.
            function processElements(elements) {
              if (!state.enabled || elements.length === 0) return;
              const base = document.getElementById(BASE_STYLE_ID);
              const sheet = (document.readyState !== 'complete' && base) ? base.sheet : null;
              let ruleIndex = -1;
              if (sheet) {
                try {
                  ruleIndex = sheet.insertRule(
                    '*, *::before, *::after { transition: none !important; }', sheet.cssRules.length);
                } catch (_) {}
              }
              try {
                applyThemeToElements(elements);
              } finally {
                if (ruleIndex >= 0) {
                  // Commit the new colors before transitions come back.
                  if (document.body) void document.body.offsetWidth;
                  try { sheet.deleteRule(ruleIndex); } catch (_) {}
                }
              }
            }

            function applyThemeToElements(elements) {

              // Perform any deferred class/theme restore and style-diff pruning inline inside the
              // rAF batch right before reading computed styles to eliminate white flashes.
              state.isApplying = true;
              try {
                for (let i = 0; i < elements.length; i++) {
                  const el = elements[i];
                  if (!el || !el.isConnected) continue;
                  if (state.reevalSet.has(el)) {
                    state.reevalSet.delete(el);
                    state.styleChangedSet.delete(el);
                    restoreElement(el);
                  } else if (state.styleChangedSet.has(el)) {
                    state.styleChangedSet.delete(el);
                    pruneExternallyMutatedStyleProps(el);
                  }
                }
              } finally {
                state.isApplying = false;
              }

              // Phase 1: Pure style reads (zero interleaved layout thrash)
              const batch = [];
              for (let i = 0; i < elements.length; i++) {
                const el = elements[i];
                if (!el || !el.isConnected) continue;
                const result = analyzeElement(el);
                if (result) batch.push(result);
              }
              if (batch.length === 0) return;
              // Phase 2: Batched style writes guarded against MutationObserver feedback
              state.isApplying = true;
              try {
                for (let i = 0; i < batch.length; i++) {
                  const item = batch[i];
                  for (let j = 0; j < item.updates.length; j++) {
                    recordAndSet(item.el, item.updates[j][0], item.updates[j][1]);
                  }
                }
              } finally {
                state.isApplying = false;
              }
            }

            function enqueueElement(el) {
              if (!el || state.pendingSet.has(el)) return;
              state.pendingSet.add(el);
              state.pendingQueue.push(el);
            }

            function enqueueRoot(root, syncFirstChunk) {
              if (!root || !state.enabled) return;
              // P0-2: Only attach a MutationObserver to Document or ShadowRoot (nodeType === 11),
              // never to dynamically inserted regular DOM elements.
              if (root === document || root.nodeType === 11) {
                observeRoot(root);
              }
              const collected = [];
              if (root === document) {
                if (document.documentElement) collected.push(document.documentElement);
                if (document.body) collected.push(document.body);
              } else if (root.nodeType === 1) {
                collected.push(root);
              }
              const list = root.querySelectorAll ? root.querySelectorAll('*') : [];
              for (let i = 0; i < list.length; i++) {
                const node = list[i];
                collected.push(node);
                if (node.shadowRoot) {
                  enqueueRoot(node.shadowRoot, false);
                }
              }
              if (syncFirstChunk) {
                const immediate = collected.slice(0, 420);
                processElements(immediate);
                for (let i = 420; i < collected.length; i++) {
                  enqueueElement(collected[i]);
                }
                scheduleFlush();
              } else {
                for (let i = 0; i < collected.length; i++) {
                  enqueueElement(collected[i]);
                }
                scheduleFlush();
              }
            }

            function scheduleFlush() {
              if (!state.enabled || state.rafId) return;
              const hasPending = state.pendingHead < state.pendingQueue.length;
              if (!hasPending && !state.needsRootReeval && !state.needsCompact) return;
              state.rafId = window.requestAnimationFrame(function() {
                state.rafId = 0;
                if (!state.enabled) return;
                if (state.needsRootReeval) {
                  state.needsRootReeval = false;
                  reevaluateRootDarkness();
                }
                if (state.pendingHead < state.pendingQueue.length) {
                  // While the page is still loading, clear the backlog in one frame so unthemed
                  // elements are never painted; afterwards keep the smaller jank-free chunks.
                  const chunkSize = document.readyState === 'complete' ? 350 : 4000;
                  const end = Math.min(state.pendingHead + chunkSize, state.pendingQueue.length);
                  const chunk = state.pendingQueue.slice(state.pendingHead, end);
                  state.pendingHead = end;
                  if (state.pendingHead >= state.pendingQueue.length) {
                    state.pendingQueue.length = 0;
                    state.pendingHead = 0;
                  }
                  for (let i = 0; i < chunk.length; i++) {
                    state.pendingSet.delete(chunk[i]);
                  }
                  processElements(chunk);
                }
                if (state.needsCompact) {
                  state.needsCompact = false;
                  compactTrackedRefs();
                }
                if (state.pendingHead < state.pendingQueue.length || state.needsRootReeval) {
                  scheduleFlush();
                }
              });
            }

            function observeRoot(root) {
              if (root !== document && (!root || root.nodeType !== 11)) return;
              const target = (root === document) ? document.documentElement : root;
              if (!target || state.observedRoots.has(target)) return;
              state.observedRoots.add(target);
              const observer = new MutationObserver(function(mutations) {
                if (!state.enabled || state.isApplying) return;
                if (state.mode === 'light' && !state.rootNeedsLight) {
                  for (let i = 0; i < mutations.length; i++) {
                    const m = mutations[i];
                    if (m.type === 'childList') {
                      // Decide as soon as <body> streams in rather than at DOMContentLoaded.
                      if (document.readyState === 'loading' && document.body && m.target.id !== BASE_STYLE_ID) {
                        state.needsRootReeval = true;
                      }
                    } else if (
                      m.type === 'attributes' &&
                      (m.target === document.documentElement || m.target === document.body) &&
                      (m.attributeName === 'data-theme' || m.attributeName === 'data-color-mode' || m.attributeName === 'class')
                    ) {
                      state.needsRootReeval = true;
                    }
                  }
                  if (state.needsRootReeval) {
                    scheduleFlush();
                  }
                  return;
                }
                let hasQueued = false;
                for (let i = 0; i < mutations.length; i++) {
                  const m = mutations[i];
                  if (m.type === 'childList') {
                    for (let j = 0; j < m.removedNodes.length; j++) {
                      const rem = m.removedNodes[j];
                      if (rem && rem.nodeType === 1) {
                        forgetDetachedNode(rem);
                        state.needsCompact = true;
                      }
                    }
                    for (let j = 0; j < m.addedNodes.length; j++) {
                      const n = m.addedNodes[j];
                      if (n && n.nodeType === 1 && n.id !== BASE_STYLE_ID) {
                        enqueueRoot(n, false);
                      }
                    }
                  } else if (m.type === 'attributes' && m.target && m.target.nodeType === 1 && m.target.id !== BASE_STYLE_ID) {
                    const attr = m.attributeName;
                    if (attr === 'style') {
                      state.styleChangedSet.add(m.target);
                    } else {
                      state.reevalSet.add(m.target);
                      if (
                        (m.target === document.documentElement || m.target === document.body) &&
                        (attr === 'data-theme' || attr === 'data-color-mode' || attr === 'class')
                      ) {
                        state.needsRootReeval = true;
                      }
                    }
                    enqueueElement(m.target);
                    hasQueued = true;
                  }
                }
                if (hasQueued || state.needsRootReeval || state.needsCompact) {
                  scheduleFlush();
                }
              });
              observer.observe(target, {
                childList: true,
                subtree: true,
                attributes: true,
                attributeFilter: ['style', 'class', 'data-theme', 'data-color-mode']
              });
              state.observers.add(observer);
            }

            function checkRootNeedsCanvasDark() {
              const base = document.getElementById(BASE_STYLE_ID);
              const prevDisabled = base ? base.disabled : false;
              const docEl = document.documentElement;
              const body = document.body;
              const hadDocOrig = !!(docEl && state.origMap.has(docEl));
              const hadBodyOrig = !!(body && state.origMap.has(body));
              let needsDark = true;
              const prevApplying = state.isApplying;
              state.isApplying = true;
              try {
                if (base) base.disabled = true;
                if (hadDocOrig) restoreElement(docEl);
                if (hadBodyOrig) restoreElement(body);
                const docBg = docEl ? parseColor(window.getComputedStyle(docEl).backgroundColor) : null;
                const bodyBg = body ? parseColor(window.getComputedStyle(body).backgroundColor) : null;
                const rootIsAlreadyDark = docBg && docBg[3] > 0.5 && luma(docBg[0], docBg[1], docBg[2]) <= 0.22;
                const bodyIsAlreadyDark = bodyBg && bodyBg[3] > 0.5 && luma(bodyBg[0], bodyBg[1], bodyBg[2]) <= 0.22;
                needsDark = !(rootIsAlreadyDark || bodyIsAlreadyDark);
              } finally {
                if (base) base.disabled = prevDisabled;
                state.isApplying = prevApplying;
              }
              return needsDark;
            }

            function checkRootNeedsCanvasLight() {
              const base = document.getElementById(BASE_STYLE_ID);
              const prevDisabled = base ? base.disabled : false;
              const docEl = document.documentElement;
              const body = document.body;
              const hadDocOrig = !!(docEl && state.origMap.has(docEl));
              const hadBodyOrig = !!(body && state.origMap.has(body));
              let needsLight = false;
              const prevApplying = state.isApplying;
              state.isApplying = true;
              try {
                if (base) base.disabled = true;
                if (hadDocOrig) restoreElement(docEl);
                if (hadBodyOrig) restoreElement(body);
                const docCs = docEl ? window.getComputedStyle(docEl) : null;
                const bodyCs = body ? window.getComputedStyle(body) : null;
                const docBg = docCs ? parseColor(docCs.backgroundColor) : null;
                const bodyBg = bodyCs ? parseColor(bodyCs.backgroundColor) : null;
                const docIsExplicitlyDark = !!(docBg && docBg[3] > 0.5 && luma(docBg[0], docBg[1], docBg[2]) <= 0.35);
                const bodyIsExplicitlyDark = !!(bodyBg && bodyBg[3] > 0.5 && luma(bodyBg[0], bodyBg[1], bodyBg[2]) <= 0.35);
                const docIsExplicitlyLight = !!(docBg && docBg[3] > 0.5 && luma(docBg[0], docBg[1], docBg[2]) >= 0.65);
                const bodyIsExplicitlyLight = !!(bodyBg && bodyBg[3] > 0.5 && luma(bodyBg[0], bodyBg[1], bodyBg[2]) >= 0.65);
                if (bodyIsExplicitlyLight) {
                  needsLight = false;
                } else if (bodyIsExplicitlyDark || docIsExplicitlyDark) {
                  needsLight = true;
                } else if (!docIsExplicitlyLight && body) {
                  const bodyFg = bodyCs ? parseColor(bodyCs.color) : null;
                  const hasLightBodyText = !!(bodyFg && bodyFg[3] > 0.5 && luma(bodyFg[0], bodyFg[1], bodyFg[2]) >= 0.72);
                  if (hasLightBodyText) {
                    const spaRoot =
                      document.querySelector('#__next, #root, #app, main') ||
                      body.firstElementChild;
                    if (spaRoot) {
                      if (state.origMap.has(spaRoot)) restoreElement(spaRoot);
                      const spaBg = parseColor(window.getComputedStyle(spaRoot).backgroundColor);
                      if (spaBg && spaBg[3] > 0.5 && luma(spaBg[0], spaBg[1], spaBg[2]) <= 0.35) {
                        needsLight = true;
                      }
                    }
                  }
                }
              } finally {
                if (base) base.disabled = prevDisabled;
                state.isApplying = prevApplying;
              }
              return needsLight;
            }

            function restoreTrackedElements() {
              state.pendingQueue.length = 0;
              state.pendingHead = 0;
              state.pendingSet = new WeakSet();
              state.reevalSet = new WeakSet();
              state.styleChangedSet = new WeakSet();
              const prevApplying = state.isApplying;
              state.isApplying = true;
              try {
                for (let i = 0; i < state.trackedRefs.length; i++) {
                  const entry = state.trackedRefs[i];
                  const el = HAS_WEAK_REF ? entry.deref() : entry;
                  if (el) restoreElement(el);
                }
              } finally {
                state.isApplying = prevApplying;
              }
              state.trackedRefs.length = 0;
              state.trackedSet = new WeakSet();
              state.origMap = new WeakMap();
              state.appliedMap = new WeakMap();
              state.overPhotoMap = new WeakMap();
            }

            function reevaluateRootDarkness() {
              if (!state.enabled) return;
              if (state.mode === 'light') {
                const prevNeedsLight = state.rootNeedsLight;
                state.rootNeedsLight = checkRootNeedsCanvasLight();
                ensureBaseStyle(state.rootNeedsLight);
                if (state.rootNeedsLight) {
                  enqueueRoot(document, true);
                } else if (prevNeedsLight || state.trackedRefs.length > 0) {
                  restoreTrackedElements();
                }
                return;
              }
              state.rootNeedsDark = checkRootNeedsCanvasDark();
              ensureBaseStyle(state.rootNeedsDark);
              enqueueRoot(document, true);
            }

            window.__focalDarkReader = {
              enable: function(requestedMode) {
                const nextMode = (requestedMode === 'light') ? 'light' : 'dark';
                if (state.enabled && state.mode !== nextMode) {
                  window.__focalDarkReader.disable();
                } else if (state.enabled && state.mode === nextMode) {
                  if (document.readyState !== 'complete' || (nextMode === 'light' && !state.rootNeedsLight)) {
                    reevaluateRootDarkness();
                  }
                  return;
                }
                clearColorCaches();
                state.mode = nextMode;
                state.enabled = true;
                if (nextMode === 'light') {
                  state.rootNeedsDark = false;
                  state.rootNeedsLight = checkRootNeedsCanvasLight();
                  ensureBaseStyle(state.rootNeedsLight);
                  if (state.rootNeedsLight) {
                    enqueueRoot(document, true);
                  } else {
                    observeRoot(document);
                  }
                } else {
                  state.rootNeedsLight = false;
                  state.rootNeedsDark = checkRootNeedsCanvasDark();
                  ensureBaseStyle(state.rootNeedsDark);
                  enqueueRoot(document, true);
                }
                if (!state.domReadyHandler && document.readyState === 'loading') {
                  state.domReadyHandler = function() {
                    state.domReadyHandler = null;
                    reevaluateRootDarkness();
                  };
                  document.addEventListener('DOMContentLoaded', state.domReadyHandler, { once: true });
                }
                if (!state.loadHandler && document.readyState !== 'complete') {
                  state.loadHandler = function() {
                    state.loadHandler = null;
                    reevaluateRootDarkness();
                  };
                  window.addEventListener('load', state.loadHandler, { once: true });
                }
                if (!state.sheetLoadHandler && document.readyState !== 'complete') {
                  // Late stylesheets can repaint already-visited elements; re-check them in the
                  // same frame instead of waiting for window 'load'.
                  state.sheetLoadHandler = function(e) {
                    const t = e.target;
                    if (!state.enabled || !t || t.tagName !== 'LINK' || !t.sheet) return;
                    state.needsRootReeval = true;
                    scheduleFlush();
                  };
                  document.addEventListener('load', state.sheetLoadHandler, true);
                }
                if (!state.colorSchemeHandler && typeof window.matchMedia === 'function') {
                  try {
                    const mql = window.matchMedia('(prefers-color-scheme: dark)');
                    if (mql) {
                      const handler = function() {
                        if (!state.enabled) return;
                        state.needsRootReeval = true;
                        scheduleFlush();
                      };
                      state.colorSchemeMql = mql;
                      state.colorSchemeHandler = handler;
                      if (typeof mql.addEventListener === 'function') {
                        mql.addEventListener('change', handler);
                      } else if (typeof mql.addListener === 'function') {
                        mql.addListener(handler);
                      }
                    }
                  } catch (_) {}
                }
              },
              disable: function() {
                state.enabled = false;
                state.mode = 'dark';
                state.rootNeedsDark = true;
                state.rootNeedsLight = false;
                state.needsCompact = false;
                state.needsRootReeval = false;
                clearColorCaches();
                if (state.rafId) {
                  window.cancelAnimationFrame(state.rafId);
                  state.rafId = 0;
                }
                state.observers.forEach(function(obs) {
                  try { obs.disconnect(); } catch (_) {}
                });
                state.observers.clear();
                state.observedRoots = new WeakSet();
                if (state.domReadyHandler) {
                  document.removeEventListener('DOMContentLoaded', state.domReadyHandler);
                  state.domReadyHandler = null;
                }
                if (state.loadHandler) {
                  window.removeEventListener('load', state.loadHandler);
                  state.loadHandler = null;
                }
                if (state.sheetLoadHandler) {
                  document.removeEventListener('load', state.sheetLoadHandler, true);
                  state.sheetLoadHandler = null;
                }
                if (state.colorSchemeMql && state.colorSchemeHandler) {
                  try {
                    if (typeof state.colorSchemeMql.removeEventListener === 'function') {
                      state.colorSchemeMql.removeEventListener('change', state.colorSchemeHandler);
                    } else if (typeof state.colorSchemeMql.removeListener === 'function') {
                      state.colorSchemeMql.removeListener(state.colorSchemeHandler);
                    }
                  } catch (_) {}
                }
                state.colorSchemeMql = null;
                state.colorSchemeHandler = null;
                const base = document.getElementById(BASE_STYLE_ID);
                if (base) base.remove();
                restoreTrackedElements();
              }
            };
          })();
        }
    """
    }
}
