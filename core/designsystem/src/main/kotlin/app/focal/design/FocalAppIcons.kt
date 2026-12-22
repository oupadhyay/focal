package app.focal.design

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/**
 * Adaptive alternate launcher icon variants supported by Focal (`v0.3.1+`).
 *
 * Each variant maps 1:1 to a manifest `<activity-alias>` targeting `.BrowserActivity`.
 * [OBSIDIAN] retains the legacy `.MainActivity` alias so existing home-screen icons upgrade
 * seamlessly without disappearing.
 */
enum class FocalAppIconVariant(
    val id: String,
    val label: String,
    val aliasClassName: String,
    val fieldColor: Color,
    val bevelColor: Color,
    val hourglassFill: Color,
    val hourglassStroke: Color,
    val lensArcColor: Color,
    val focalDotColor: Color,
    val isBlueprintStyle: Boolean = false,
) {
    OBSIDIAN(
        id = "obsidian",
        label = "Obsidian",
        aliasClassName = "app.focal.MainActivity",
        fieldColor = Color(0xFF0A0B0E),
        bevelColor = Color(0xFF14161C),
        hourglassFill = Color(0x24F5F6F8),
        hourglassStroke = Color(0x38F5F6F8),
        lensArcColor = Color(0xFFF5F6F8),
        focalDotColor = Color(0xFFFFFFFF),
    ),
    ALABASTER(
        id = "alabaster",
        label = "Alabaster",
        aliasClassName = "app.focal.MainActivityAlabaster",
        fieldColor = Color(0xFFF5F5F7),
        bevelColor = Color(0xFFEAECEF),
        hourglassFill = Color(0x1412141A),
        hourglassStroke = Color(0x2812141A),
        lensArcColor = Color(0xFF12141A),
        focalDotColor = Color(0xFF0A0B0E),
    ),
    APERTURE_CORAL(
        id = "aperture_coral",
        label = "Coral",
        aliasClassName = "app.focal.MainActivityApertureCoral",
        fieldColor = Color(0xFF0A0B0E),
        bevelColor = Color(0xFF171416),
        hourglassFill = Color(0x24F26C63),
        hourglassStroke = Color(0x48F26C63),
        lensArcColor = Color(0xFFF5F6F8),
        focalDotColor = Color(0xFFF26C63),
    ),
    COBALT_LENS(
        id = "cobalt_lens",
        label = "Cobalt",
        aliasClassName = "app.focal.MainActivityCobaltLens",
        fieldColor = Color(0xFF070E1D),
        bevelColor = Color(0xFF0B162C),
        hourglassFill = Color(0x28A8C7FF),
        hourglassStroke = Color(0x4DA8C7FF),
        lensArcColor = Color(0xFFA8C7FF),
        focalDotColor = Color(0xFFE8F1FF),
    ),
    EMERALD_PRISM(
        id = "emerald_prism",
        label = "Emerald",
        aliasClassName = "app.focal.MainActivityEmeraldPrism",
        fieldColor = Color(0xFF071A14),
        bevelColor = Color(0xFF0D261E),
        hourglassFill = Color(0x244ADE80),
        hourglassStroke = Color(0x454ADE80),
        lensArcColor = Color(0xFFECFDF5),
        focalDotColor = Color(0xFF4ADE80),
    ),
    BLUEPRINT(
        id = "blueprint",
        label = "Blueprint",
        aliasClassName = "app.focal.MainActivityBlueprint",
        fieldColor = Color(0xFF0F2D6B),
        bevelColor = Color(0xFF173E8C),
        hourglassFill = Color(0x14FFFFFF),
        hourglassStroke = Color(0x8CFFFFFF),
        lensArcColor = Color(0xFFFFFFFF),
        focalDotColor = Color(0xFFFFFFFF),
        isBlueprintStyle = true,
    );

    companion object {
        fun fromId(id: String?): FocalAppIconVariant =
            entries.firstOrNull { it.id == id } ?: OBSIDIAN

        fun fromAliasClassName(className: String?): FocalAppIconVariant? =
            entries.firstOrNull { it.aliasClassName == className }
    }
}

/**
 * Live pure-Compose vector preview matching Focal's `108×108` adaptive launcher icon XML layers
 * verbatim, cropped cleanly to the launcher's 72dp inner viewport (`18..90` in `108×108` space).
 */
@Composable
fun FocalAppIconVectorPreview(
    variant: FocalAppIconVariant,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier = modifier
            .size(54.dp)
            .clip(RoundedCornerShape(14.dp)),
    ) {
        drawFocalAppIconVariant(variant)
    }
}

private fun DrawScope.drawFocalAppIconVariant(variant: FocalAppIconVariant) {
    // Map the inner 76x76 launcher crop (16..92 of the 108x108 adaptive canvas) onto this Canvas
    val cropOrigin = 16f
    val cropSpan = 76f
    val sx = size.width / cropSpan
    val sy = size.height / cropSpan
    val unitScale = minOf(sx, sy)
    fun x(vx: Float): Float = (vx - cropOrigin) * sx
    fun y(vy: Float): Float = (vy - cropOrigin) * sy

    // Field background
    drawRect(color = variant.fieldColor)

    // Subtle inner optical bevel plate (center 54,54 radius 39)
    drawCircle(
        color = variant.bevelColor,
        radius = 39f * unitScale,
        center = Offset(x(54f), y(54f)),
    )

    if (variant.isBlueprintStyle) {
        // Blueprint cyanotype registration ring & drafting axes
        val axisColor = Color(0x3DFFFFFF)
        val axisWidth = 1.0f * unitScale
        drawLine(axisColor, Offset(x(54f), y(23f)), Offset(x(54f), y(32f)), axisWidth, StrokeCap.Round)
        drawLine(axisColor, Offset(x(54f), y(76f)), Offset(x(54f), y(85f)), axisWidth, StrokeCap.Round)
        drawLine(axisColor, Offset(x(23f), y(54f)), Offset(x(32f), y(54f)), axisWidth, StrokeCap.Round)
        drawLine(axisColor, Offset(x(76f), y(54f)), Offset(x(85f), y(54f)), axisWidth, StrokeCap.Round)
        drawCircle(
            color = Color(0x2EFFFFFF),
            radius = 33f * unitScale,
            center = Offset(x(54f), y(54f)),
            style = Stroke(width = 0.9f * unitScale),
        )
    }

    // Hourglass body: M36.5,31 Q54,34 71.5,31 C60.5,43.5 60.5,64.5 71.5,77 Q54,74 36.5,77 C47.5,64.5 47.5,43.5 36.5,31 Z
    val hourglass = Path().apply {
        moveTo(x(36.5f), y(31f))
        quadraticTo(x(54f), y(34f), x(71.5f), y(31f))
        cubicTo(x(60.5f), y(43.5f), x(60.5f), y(64.5f), x(71.5f), y(77f))
        quadraticTo(x(54f), y(74f), x(36.5f), y(77f))
        cubicTo(x(47.5f), y(64.5f), x(47.5f), y(43.5f), x(36.5f), y(31f))
        close()
    }
    drawPath(hourglass, color = variant.hourglassFill)
    drawPath(
        path = hourglass,
        color = variant.hourglassStroke,
        style = Stroke(
            width = (if (variant.isBlueprintStyle) 1.2f else 1.0f) * unitScale,
            join = StrokeJoin.Round,
        ),
    )

    // Left biconcave lens arc
    val leftArc = Path().apply {
        moveTo(x(31f), y(31f))
        cubicTo(x(45.5f), y(43.5f), x(45.5f), y(64.5f), x(31f), y(77f))
        cubicTo(x(39.5f), y(63f), x(39.5f), y(45f), x(31f), y(31f))
        close()
    }
    // Right biconcave lens arc
    val rightArc = Path().apply {
        moveTo(x(77f), y(31f))
        cubicTo(x(62.5f), y(43.5f), x(62.5f), y(64.5f), x(77f), y(77f))
        cubicTo(x(68.5f), y(63f), x(68.5f), y(45f), x(77f), y(31f))
        close()
    }

    if (variant.isBlueprintStyle) {
        val hairline = Stroke(width = 2.0f * unitScale, join = StrokeJoin.Round)
        drawPath(leftArc, color = variant.lensArcColor, style = hairline)
        drawPath(rightArc, color = variant.lensArcColor, style = hairline)
        // Focal reticle ring + center dot
        drawCircle(
            color = Color(0xCCFFFFFF),
            radius = 7f * unitScale,
            center = Offset(x(54f), y(54f)),
            style = Stroke(width = 1.4f * unitScale),
        )
        drawCircle(
            color = variant.focalDotColor,
            radius = 2.5f * unitScale,
            center = Offset(x(54f), y(54f)),
        )
    } else {
        drawPath(leftArc, color = variant.lensArcColor)
        drawPath(rightArc, color = variant.lensArcColor)
        drawCircle(
            color = variant.focalDotColor,
            radius = 4.5f * unitScale,
            center = Offset(x(54f), y(54f)),
        )
    }
}
