package app.focal.design

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * Focal's Locked Visual Identity: Achromatic Optical Smoked Glass.
 *
 * Zero brand accent color is permitted anywhere in browser chrome (toolbars, pills, toggles,
 * badges, or sheets). Chromatic color is strictly scoped to:
 * 1. Contextual Double-Space Site Search Chips ([ContextualSitePalette])
 * 2. Contextual Space Ambient Backdrops ([SpaceAmbientPalette])
 * 3. Distraction-Free Reader Paper Swatches ([ReaderPaperPalette])
 * 4. Quiet Semantic Status Pills ([TabTidyPillPalette])
 */
@Immutable
data class FocalColorTokens(
    val isDarkGlass: Boolean,
    val isPrivateAperture: Boolean,
    val canvasBackground: Color,
    val surfaceGlassBar: Color,
    val surfaceGlassSheet: Color,
    val surfaceGlassPrivate: Color,
    val surfacePillSubtle: Color,
    val surfacePillActive: Color,
    val inkOnPillActive: Color,
    val borderSpecular: Color,
    val inkPrimary: Color,
    val inkSecondary: Color,
    val inkFaint: Color,
) {
    /** Effective sheet background accounting for Private Aperture `◎` obsidian override. */
    val effectiveSheetGlass: Color
        get() = if (isPrivateAperture) surfaceGlassPrivate else surfaceGlassSheet

    /** Effective bar background accounting for Private Aperture `◎` obsidian override. */
    val effectiveBarGlass: Color
        get() = if (isPrivateAperture) surfaceGlassPrivate else surfaceGlassBar
}

object FocalPalettes {
    /**
     * Dark Smoked OLED Glass (`luminance < 0.45`, hysteresis exit at `>= 0.52`).
     */
    val DarkSmokedOled = FocalColorTokens(
        isDarkGlass = true,
        isPrivateAperture = false,
        canvasBackground = Color(0xFF0A0B0D),
        // rgba(22, 23, 27, 0.88)
        surfaceGlassBar = Color(0xE016171B),
        // rgba(22, 23, 27, 0.98) — rich velvety smoked sheet, readable over bright pages
        surfaceGlassSheet = Color(0xFA16171B),
        // rgba(10, 11, 14, 0.98)
        surfaceGlassPrivate = Color(0xFA0A0B0E),
        // rgba(255, 255, 255, 0.085) — borderless tonal card fill
        surfacePillSubtle = Color(0x16FFFFFF),
        surfacePillActive = Color(0xFFF4F5F7),
        inkOnPillActive = Color(0xFF0B0C0E),
        // Top-edge specular highlight rgba(255, 255, 255, 0.15)
        borderSpecular = Color(0x26FFFFFF),
        inkPrimary = Color(0xFFF5F6F8),
        // rgba(245, 246, 248, 0.68)
        inkSecondary = Color(0xADF5F6F8),
        // rgba(245, 246, 248, 0.50) — WCAG AA contrast on dark glass
        inkFaint = Color(0x80F5F6F8),
    )

    /**
     * Light Alabaster Frosted Glass (`luminance >= 0.45`, hysteresis exit at `<= 0.44`).
     */
    val LightAlabaster = FocalColorTokens(
        isDarkGlass = false,
        isPrivateAperture = false,
        canvasBackground = Color(0xFFF7F7F8),
        // rgba(246, 247, 249, 0.90)
        surfaceGlassBar = Color(0xE6F6F7F9),
        // rgba(252, 252, 253, 0.98)
        surfaceGlassSheet = Color(0xFAFCFCFD),
        // rgba(14, 15, 19, 0.98) — Always dark obsidian when Private Aperture ◎ is armed
        surfaceGlassPrivate = Color(0xFA0E0F13),
        // rgba(15, 17, 21, 0.06)
        surfacePillSubtle = Color(0x0F0F1115),
        surfacePillActive = Color(0xFF131417),
        inkOnPillActive = Color(0xFFFFFFFF),
        // rgba(15, 17, 21, 0.09)
        borderSpecular = Color(0x170F1115),
        inkPrimary = Color(0xFF121316),
        // rgba(18, 19, 22, 0.64)
        inkSecondary = Color(0xA3121316),
        // rgba(18, 19, 22, 0.50) — WCAG AA contrast on light glass
        inkFaint = Color(0x80121316),
    )

    /**
     * Dedicated Private Obsidian Glass tokens when Private Aperture `◎` is active,
     * forcing crisp silver-white ink on deep obsidian regardless of page luminance.
     */
    val PrivateObsidian = DarkSmokedOled.copy(
        isPrivateAperture = true,
        canvasBackground = Color(0xFF060709),
        surfaceGlassBar = Color(0xF50A0B0E),
        surfaceGlassSheet = Color(0xFB0A0B0E),
    )
}

/**
 * Contextual Double-Space Site Search Chip palette (strictly confined inside the search input pill).
 */
@Immutable
data class SiteChipColors(
    val badgeBackground: Color,
    val badgeForeground: Color,
    val radialInputGlow: Color,
)

object ContextualSitePalette {
    val IMDb = SiteChipColors(
        badgeBackground = Color(0xFFF5C518),
        badgeForeground = Color(0xFF111113),
        radialInputGlow = Color(0x38F5C518), // 22% radial input glow
    )
    val Wikipedia = SiteChipColors(
        badgeBackground = Color(0xFFF1F5F9),
        badgeForeground = Color(0xFF0F172A),
        radialInputGlow = Color(0x29F1F5F9), // Crisp monochrome
    )
    val Reddit = SiteChipColors(
        badgeBackground = Color(0xFFFF5700),
        badgeForeground = Color(0xFFFFFFFF),
        radialInputGlow = Color(0x38FF5700),
    )
    val YouTube = SiteChipColors(
        badgeBackground = Color(0xFFFF3B30),
        badgeForeground = Color(0xFFFFFFFF),
        radialInputGlow = Color(0x38FF3B30),
    )
    val GitHub = SiteChipColors(
        badgeBackground = Color(0xFFE4E4E7),
        badgeForeground = Color(0xFF09090B),
        radialInputGlow = Color(0x26E4E4E7), // Crisp monochrome
    )
    val Neutral = SiteChipColors(
        badgeBackground = Color(0xFFE4E4E7),
        badgeForeground = Color(0xFF0B0C0E),
        radialInputGlow = Color(0x22FFFFFF),
    )
}

/**
 * Contextual Space Ambient Backdrop tokens for GPU `spaceAmbient` uniform interpolation.
 * Foreground controls remain 100% achromatic.
 */
@Immutable
data class SpaceAmbientColor(
    val key: String,
    val dotColor: Color,
    val darkAmbientUniform: Color,
    val lightAmbientUniform: Color,
) {
    fun ambientFor(isDarkGlass: Boolean): Color =
        if (isDarkGlass) darkAmbientUniform else lightAmbientUniform
}

object SpaceAmbientPalette {
    val None = SpaceAmbientColor(
        key = "none",
        dotColor = Color.Transparent,
        darkAmbientUniform = Color(0f, 0f, 0f, 0f),
        lightAmbientUniform = Color(0f, 0f, 0f, 0f),
    )

    /** Warm rose-smoke (`#F4725E`) */
    val Personal = SpaceAmbientColor(
        key = "personal",
        dotColor = Color(0xFFF4725E),
        darkAmbientUniform = Color(0xFFF4725E).copy(alpha = 0.19f),
        lightAmbientUniform = Color(0xFFF4725E).copy(alpha = 0.16f),
    )

    /** Cool slate-smoke (`#94A3B8`) */
    val Work = SpaceAmbientColor(
        key = "work",
        dotColor = Color(0xFF94A3B8),
        darkAmbientUniform = Color(0xFF94A3B8).copy(alpha = 0.18f),
        lightAmbientUniform = Color(0xFF64748B).copy(alpha = 0.15f),
    )

    /** Sage-emerald smoke (`#4ADE80`) */
    val Reading = SpaceAmbientColor(
        key = "reading",
        dotColor = Color(0xFF4ADE80),
        darkAmbientUniform = Color(0xFF4ADE80).copy(alpha = 0.16f),
        lightAmbientUniform = Color(0xFF22C55E).copy(alpha = 0.14f),
    )

    /** Curated smoked-glass optical ambient swatches for Custom Spaces Manager. */
    @Immutable
    data class AmbientSwatch(
        val hex: String,
        val label: String,
    )

    val Swatches: List<AmbientSwatch> = listOf(
        AmbientSwatch("#F4725E", "Rose"),
        AmbientSwatch("#94A3B8", "Slate"),
        AmbientSwatch("#4ADE80", "Sage"),
        AmbientSwatch("#60A5FA", "Cobalt"),
        AmbientSwatch("#A78BFA", "Violet"),
        AmbientSwatch("#F59E0B", "Amber"),
        AmbientSwatch("#2DD4BF", "Teal"),
        AmbientSwatch("#F472B6", "Blush"),
    )

    fun normalizeHexOrNull(rawHex: String?): String? {
        val cleaned = rawHex?.trim()?.removePrefix("#")?.uppercase() ?: return null
        if (cleaned.length != 6 || cleaned.any { it !in '0'..'9' && it !in 'A'..'F' }) return null
        return "#$cleaned"
    }

    fun fromKeyOrHex(keyOrId: String, fallbackHex: String? = null): SpaceAmbientColor {
        val normalizedHex = normalizeHexOrNull(fallbackHex)
        if (normalizedHex != null) {
            return when (normalizedHex) {
                "#F4725E" -> Personal.copy(key = keyOrId)
                "#94A3B8" -> Work.copy(key = keyOrId)
                "#4ADE80" -> Reading.copy(key = keyOrId)
                else -> {
                    val parsed = Color(0xFF000000 or normalizedHex.substring(1).toLong(16))
                    SpaceAmbientColor(
                        key = keyOrId,
                        dotColor = parsed,
                        darkAmbientUniform = parsed.copy(alpha = 0.17f),
                        lightAmbientUniform = parsed.copy(alpha = 0.14f),
                    )
                }
            }
        }
        return when (keyOrId.lowercase()) {
            "personal" -> Personal
            "work" -> Work
            "reading" -> Reading
            else -> Work.copy(key = keyOrId)
        }
    }
}

/**
 * 5 Distraction-Free Reader Mode Paper Swatches.
 */
@Immutable
data class ReaderPaperThemeColors(
    val id: String,
    val label: String,
    val background: Color,
    val primaryInk: Color,
    val secondaryInk: Color,
    val divider: Color,
)

object ReaderPaperPalette {
    val Obsidian = ReaderPaperThemeColors(
        id = "obsidian",
        label = "Obsidian",
        background = Color(0xFF0D0E11),
        primaryInk = Color(0xFFF3F4F6),
        secondaryInk = Color(0xFF9CA3AF),
        divider = Color(0x1FFFFFFF),
    )
    val Paper = ReaderPaperThemeColors(
        id = "paper",
        label = "Paper",
        background = Color(0xFFF7F5EE),
        primaryInk = Color(0xFF191918),
        secondaryInk = Color(0xFF57534E),
        divider = Color(0x1A191918),
    )
    val Sepia = ReaderPaperThemeColors(
        id = "sepia",
        label = "Sepia",
        background = Color(0xFFEFE6D5),
        primaryInk = Color(0xFF2C2217),
        secondaryInk = Color(0xFF6B5742),
        divider = Color(0x1F2C2217),
    )
    val Alabaster = ReaderPaperThemeColors(
        id = "alabaster",
        label = "Alabaster",
        background = Color(0xFFFFFFFF),
        primaryInk = Color(0xFF111827),
        secondaryInk = Color(0xFF4B5563),
        divider = Color(0x17111827),
    )
    val Sage = ReaderPaperThemeColors(
        id = "sage",
        label = "Sage",
        background = Color(0xFFE6EFE9),
        primaryInk = Color(0xFF16261D),
        secondaryInk = Color(0xFF435E4F),
        divider = Color(0x1C16261D),
    )

    val All: List<ReaderPaperThemeColors> = listOf(Obsidian, Paper, Sepia, Alabaster, Sage)
}

/**
 * Quiet Semantic Status Pill tokens (strictly scoped to stateful header indicators such as
 * Tab Switcher's Auto-Tidy pill; keeps `[View]` and Private `[Close All]` strictly achromatic).
 */
@Immutable
data class SemanticPillColors(
    val background: Color,
    val border: Color,
    val content: Color,
)

object TabTidyPillPalette {
    val DarkOn = SemanticPillColors(
        background = Color(0x2934D399),
        border = Color(0x6134D399),
        content = Color(0xFF5EEAD4),
    )
    val DarkOff = SemanticPillColors(
        background = Color(0x29FBBF24),
        border = Color(0x6BFBBF24),
        content = Color(0xFFFCD34D),
    )
    val LightOn = SemanticPillColors(
        background = Color(0x1F0D9488),
        border = Color(0x570D9488),
        content = Color(0xFF0F766E),
    )
    val LightOff = SemanticPillColors(
        background = Color(0x21D97706),
        border = Color(0x5CD97706),
        content = Color(0xFFB45309),
    )

    fun resolve(isDarkGlass: Boolean, autoTidyEnabled: Boolean): SemanticPillColors = when {
        isDarkGlass && autoTidyEnabled -> DarkOn
        isDarkGlass -> DarkOff
        autoTidyEnabled -> LightOn
        else -> LightOff
    }
}
