package app.focal.design

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import java.util.Locale

/**
 * Pure-`android.graphics.Canvas` renderer producing crisp `<= 96×96` `ARGB_8888` squircle bitmaps
 * for Android `RemoteViews` widgets with **zero network I/O** and **zero Compose initialization**.
 *
 * Kept strictly free of eager top-level `Paint` / `Path` / `Color` static fields so pure-JVM
 * unit tests in `:core:designsystem` can invoke [resolveMonogramText] without Android runtime stubs.
 */
object BuiltInFaviconBitmapRenderer {
    const val DEFAULT_TILE_SIZE_PX: Int = 96
    const val MAX_TILE_SIZE_PX: Int = 96

    private val monogramPalette = intArrayOf(
        0xFF2B3445.toInt(),
        0xFF3A2D46.toInt(),
        0xFF213C37.toInt(),
        0xFF423228.toInt(),
        0xFF25374B.toInt(),
        0xFF3E2B35.toInt(),
    )

    /**
     * Pure-JVM monogram extractor choosing an explicit 1–2 character [shortCode] when provided,
     * else deriving 1–2 uppercase alphanumeric characters from [title] or normalized host.
     */
    fun resolveMonogramText(
        title: String,
        urlOrDomain: String,
        shortCode: String? = null,
    ): String {
        val explicit = shortCode?.trim().orEmpty().filter { it.isLetterOrDigit() }
        if (explicit.isNotEmpty()) {
            return explicit.take(2).uppercase(Locale.ROOT)
        }
        val cleanTitle = title.trim()
        val words = cleanTitle
            .split(Regex("[\\s\\-_/|·•:]+"))
            .map { word -> word.filter { it.isLetterOrDigit() } }
            .filter { it.isNotEmpty() }
        if (words.size >= 2) {
            return "${words[0][0]}${words[1][0]}".uppercase(Locale.ROOT)
        }
        if (words.size == 1) {
            return words[0].take(2).uppercase(Locale.ROOT)
        }
        val host = FaviconCache.normalizeHost(urlOrDomain)
        val primaryLabel = host.substringBefore('.').filter { it.isLetterOrDigit() }
        if (primaryLabel.isNotEmpty()) {
            return primaryLabel.take(2).uppercase(Locale.ROOT)
        }
        return "•"
    }

    /**
     * Resolves a zero-network squircle tile bitmap for a pinned site:
     * 1. Cached RAM/disk favicon via [FaviconCache.loadLocalBitmapOnly] (clipped to squircle).
     * 2. Built-in vector brand mark across all 11 [BuiltInFaviconMark] values.
     * 3. Deterministic monogram fallback via [resolveMonogramText].
     */
    fun renderTileBitmap(
        context: Context,
        urlOrDomain: String,
        title: String,
        shortCode: String? = null,
        sizePx: Int = DEFAULT_TILE_SIZE_PX,
        isDarkTheme: Boolean = true,
    ): Bitmap {
        val clampedSize = sizePx.coerceIn(24, MAX_TILE_SIZE_PX)
        val local = FaviconCache.loadLocalBitmapOnly(context, urlOrDomain)
        if (local != null && !local.isRecycled && local.width > 0 && local.height > 0) {
            return clipToSquircleBitmap(local, clampedSize)
        }
        val builtIn = FaviconCache.resolveBuiltInMark(urlOrDomain)
        if (builtIn != null) {
            return renderBuiltInMarkBitmap(builtIn, clampedSize)
        }
        val monogram = resolveMonogramText(title = title, urlOrDomain = urlOrDomain, shortCode = shortCode)
        val seedKey = FaviconCache.normalizeHost(urlOrDomain).ifEmpty { title.lowercase(Locale.ROOT) }
        return renderMonogramBitmap(
            monogram = monogram,
            seedKey = seedKey,
            sizePx = clampedSize,
            isDarkTheme = isDarkTheme,
        )
    }

    /**
     * Center-crops [source] into a rounded-squircle `ARGB_8888` bitmap bounded at [sizePx] <= 96px.
     */
    fun clipToSquircleBitmap(
        source: Bitmap,
        sizePx: Int = DEFAULT_TILE_SIZE_PX,
    ): Bitmap {
        val clamped = sizePx.coerceIn(24, MAX_TILE_SIZE_PX)
        val output = Bitmap.createBitmap(clamped, clamped, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val radius = clamped * 0.24f
        val clipPath = Path().apply {
            addRoundRect(RectF(0f, 0f, clamped.toFloat(), clamped.toFloat()), radius, radius, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(clipPath)
        val srcW = source.width
        val srcH = source.height
        val cropSide = minOf(srcW, srcH).coerceAtLeast(1)
        val left = (srcW - cropSide) / 2
        val top = (srcH - cropSide) / 2
        val srcRect = Rect(left, top, left + cropSide, top + cropSide)
        val dstRect = Rect(0, 0, clamped, clamped)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(source, srcRect, dstRect, paint)
        canvas.restore()
        return output
    }

    /**
     * Renders any of Focal's 11 [BuiltInFaviconMark] vector brand marks onto a rounded-squircle
     * `ARGB_8888` bitmap with pure `android.graphics.Canvas` primitives.
     */
    fun renderBuiltInMarkBitmap(
        mark: BuiltInFaviconMark,
        sizePx: Int = DEFAULT_TILE_SIZE_PX,
    ): Bitmap {
        val clamped = sizePx.coerceIn(24, MAX_TILE_SIZE_PX)
        val output = Bitmap.createBitmap(clamped, clamped, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val w = clamped.toFloat()
        val h = clamped.toFloat()
        val radius = clamped * 0.24f
        val clipPath = Path().apply {
            addRoundRect(RectF(0f, 0f, w, h), radius, radius, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(clipPath)
        drawBuiltInMarkOnCanvas(canvas, mark, w, h)
        canvas.restore()
        return output
    }

    /**
     * Renders a crisp rounded-squircle monogram tile when neither a local favicon nor a built-in
     * mark is available.
     */
    fun renderMonogramBitmap(
        monogram: String,
        seedKey: String,
        sizePx: Int = DEFAULT_TILE_SIZE_PX,
        isDarkTheme: Boolean = true,
    ): Bitmap {
        val clamped = sizePx.coerceIn(24, MAX_TILE_SIZE_PX)
        val output = Bitmap.createBitmap(clamped, clamped, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val w = clamped.toFloat()
        val h = clamped.toFloat()
        val radius = clamped * 0.24f
        val rect = RectF(0f, 0f, w, h)

        val hash = seedKey.fold(17) { acc, ch -> acc * 31 + ch.code }
        val paletteIdx = ((hash % monogramPalette.size) + monogramPalette.size) % monogramPalette.size
        val bgColor = if (isDarkTheme) {
            monogramPalette[paletteIdx]
        } else {
            blendTowardLight(monogramPalette[paletteIdx])
        }
        val fgColor = if (isDarkTheme) 0xFFF4F6FA.toInt() else 0xFF141821.toInt()

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = bgColor
        }
        canvas.drawRoundRect(rect, radius, radius, bgPaint)

        val label = monogram.trim().ifEmpty { "•" }.take(2)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fgColor
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            textSize = if (label.length >= 2) clamped * 0.38f else clamped * 0.46f
        }
        val fm = textPaint.fontMetrics
        val baseline = (h / 2f) - ((fm.ascent + fm.descent) / 2f)
        canvas.drawText(label, w / 2f, baseline, textPaint)
        return output
    }

    private fun blendTowardLight(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val lr = ((r * 0.22f) + (235f * 0.78f)).toInt().coerceIn(0, 255)
        val lg = ((g * 0.22f) + (238f * 0.78f)).toInt().coerceIn(0, 255)
        val lb = ((b * 0.22f) + (244f * 0.78f)).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (lr shl 16) or (lg shl 8) or lb
    }

    private fun fillPaint(argb: Int): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = argb
    }

    private fun strokePaint(
        argb: Int,
        strokeWidth: Float,
        cap: Paint.Cap = Paint.Cap.ROUND,
        join: Paint.Join = Paint.Join.ROUND,
    ): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = argb
        this.strokeWidth = strokeWidth
        strokeCap = cap
        strokeJoin = join
    }

    private fun drawBuiltInMarkOnCanvas(
        canvas: Canvas,
        mark: BuiltInFaviconMark,
        w: Float,
        h: Float,
    ) {
        val cx = w / 2f
        val cy = h / 2f
        when (mark) {
            BuiltInFaviconMark.IMDB -> {
                canvas.drawRect(0f, 0f, w, h, fillPaint(0xFFF5C518.toInt()))
                val ink = fillPaint(0xFF121212.toInt())
                val barTop = h * 0.27f
                val barH = h * 0.46f
                canvas.drawRoundRect(
                    RectF(w * 0.17f, barTop, w * 0.30f, barTop + barH),
                    w * 0.03f,
                    w * 0.03f,
                    ink,
                )
                val mPath = Path().apply {
                    moveTo(w * 0.38f, barTop + barH)
                    lineTo(w * 0.38f, barTop)
                    lineTo(w * 0.51f, barTop)
                    lineTo(w * 0.60f, barTop + barH * 0.48f)
                    lineTo(w * 0.69f, barTop)
                    lineTo(w * 0.82f, barTop)
                    lineTo(w * 0.82f, barTop + barH)
                    lineTo(w * 0.71f, barTop + barH)
                    lineTo(w * 0.71f, barTop + barH * 0.40f)
                    lineTo(w * 0.60f, barTop + barH * 0.86f)
                    lineTo(w * 0.49f, barTop + barH * 0.40f)
                    lineTo(w * 0.49f, barTop + barH)
                    close()
                }
                canvas.drawPath(mPath, ink)
            }

            BuiltInFaviconMark.GITHUB -> {
                canvas.drawRect(0f, 0f, w, h, fillPaint(0xFF161B22.toInt()))
                val fg = fillPaint(0xFFF0F6FC.toInt())
                val ears = Path().apply {
                    moveTo(w * 0.25f, h * 0.44f)
                    lineTo(w * 0.23f, h * 0.20f)
                    lineTo(w * 0.40f, h * 0.30f)
                    lineTo(w * 0.60f, h * 0.30f)
                    lineTo(w * 0.77f, h * 0.20f)
                    lineTo(w * 0.75f, h * 0.44f)
                    close()
                }
                canvas.drawPath(ears, fg)
                canvas.drawOval(RectF(w * 0.21f, h * 0.28f, w * 0.79f, h * 0.72f), fg)
                canvas.drawRoundRect(
                    RectF(w * 0.37f, h * 0.66f, w * 0.63f, h * 0.88f),
                    w * 0.08f,
                    w * 0.08f,
                    fg,
                )
                canvas.drawArc(
                    RectF(w * 0.16f, h * 0.58f, w * 0.44f, h * 0.82f),
                    100f,
                    120f,
                    false,
                    strokePaint(0xFFF0F6FC.toInt(), w * 0.07f, cap = Paint.Cap.ROUND),
                )
            }

            BuiltInFaviconMark.HACKER_NEWS -> {
                canvas.drawRect(0f, 0f, w, h, fillPaint(0xFFFF6600.toInt()))
                val sw = (w * 0.105f).coerceAtLeast(1.6f)
                val whiteStroke = strokePaint(0xFFFFFFFF.toInt(), sw, cap = Paint.Cap.SQUARE)
                canvas.drawLine(w * 0.29f, h * 0.24f, w * 0.50f, h * 0.53f, whiteStroke)
                canvas.drawLine(w * 0.71f, h * 0.24f, w * 0.50f, h * 0.53f, whiteStroke)
                canvas.drawLine(w * 0.50f, h * 0.51f, w * 0.50f, h * 0.78f, whiteStroke)
            }

            BuiltInFaviconMark.WIKIPEDIA -> {
                canvas.drawRect(0f, 0f, w, h, fillPaint(0xFFF4F5F7.toInt()))
                val sw = (w * 0.085f).coerceAtLeast(1.4f)
                val inkStroke = strokePaint(0xFF141518.toInt(), sw, cap = Paint.Cap.ROUND, join = Paint.Join.ROUND)
                val wPath = Path().apply {
                    moveTo(w * 0.16f, h * 0.28f)
                    lineTo(w * 0.33f, h * 0.74f)
                    lineTo(w * 0.50f, h * 0.36f)
                    lineTo(w * 0.67f, h * 0.74f)
                    lineTo(w * 0.84f, h * 0.28f)
                }
                canvas.drawPath(wPath, inkStroke)
                val serifStroke = strokePaint(0xFF141518.toInt(), sw * 0.85f, cap = Paint.Cap.ROUND)
                canvas.drawLine(w * 0.11f, h * 0.28f, w * 0.23f, h * 0.28f, serifStroke)
                canvas.drawLine(w * 0.77f, h * 0.28f, w * 0.89f, h * 0.28f, serifStroke)
            }

            BuiltInFaviconMark.ANDROID_DEV -> {
                canvas.drawRect(0f, 0f, w, h, fillPaint(0xFF0F1F17.toInt()))
                val green = 0xFF3DDC84.toInt()
                val antStroke = strokePaint(green, (w * 0.065f).coerceAtLeast(1.2f), cap = Paint.Cap.ROUND)
                canvas.drawLine(w * 0.34f, h * 0.42f, w * 0.22f, h * 0.23f, antStroke)
                canvas.drawLine(w * 0.66f, h * 0.42f, w * 0.78f, h * 0.23f, antStroke)
                canvas.drawArc(
                    RectF(w * 0.18f, h * 0.34f, w * 0.82f, h * 0.98f),
                    180f,
                    180f,
                    true,
                    fillPaint(green),
                )
                val eyePaint = fillPaint(0xFF0F1F17.toInt())
                canvas.drawCircle(w * 0.37f, h * 0.52f, w * 0.048f, eyePaint)
                canvas.drawCircle(w * 0.63f, h * 0.52f, w * 0.048f, eyePaint)
            }

            BuiltInFaviconMark.REDDIT -> {
                canvas.drawRect(0f, 0f, w, h, fillPaint(0xFFFF4500.toInt()))
                val whiteFill = fillPaint(0xFFFFFFFF.toInt())
                val antStroke = strokePaint(0xFFFFFFFF.toInt(), (w * 0.06f).coerceAtLeast(1.1f), cap = Paint.Cap.ROUND)
                canvas.drawLine(w * 0.50f, h * 0.36f, w * 0.60f, h * 0.20f, antStroke)
                canvas.drawLine(w * 0.60f, h * 0.20f, w * 0.72f, h * 0.23f, antStroke)
                canvas.drawCircle(w * 0.74f, h * 0.23f, w * 0.055f, whiteFill)
                canvas.drawCircle(w * 0.23f, h * 0.52f, w * 0.085f, whiteFill)
                canvas.drawCircle(w * 0.77f, h * 0.52f, w * 0.085f, whiteFill)
                canvas.drawOval(RectF(w * 0.22f, h * 0.36f, w * 0.78f, h * 0.80f), whiteFill)
                val eyeFill = fillPaint(0xFFFF4500.toInt())
                canvas.drawCircle(w * 0.39f, h * 0.55f, w * 0.055f, eyeFill)
                canvas.drawCircle(w * 0.61f, h * 0.55f, w * 0.055f, eyeFill)
            }

            BuiltInFaviconMark.YOUTUBE -> {
                canvas.drawRect(0f, 0f, w, h, fillPaint(0xFF18181B.toInt()))
                canvas.drawRoundRect(
                    RectF(w * 0.12f, h * 0.23f, w * 0.88f, h * 0.77f),
                    w * 0.16f,
                    w * 0.16f,
                    fillPaint(0xFFFF0033.toInt()),
                )
                val play = Path().apply {
                    moveTo(w * 0.42f, h * 0.36f)
                    lineTo(w * 0.64f, h * 0.50f)
                    lineTo(w * 0.42f, h * 0.64f)
                    close()
                }
                canvas.drawPath(play, fillPaint(0xFFFFFFFF.toInt()))
            }

            BuiltInFaviconMark.ARS_TECHNICA -> {
                canvas.drawRect(0f, 0f, w, h, fillPaint(0xFFFF4E00.toInt()))
                val whiteFill = fillPaint(0xFFFFFFFF.toInt())
                val slash = Path().apply {
                    moveTo(w * 0.56f, h * 0.18f)
                    lineTo(w * 0.76f, h * 0.18f)
                    lineTo(w * 0.44f, h * 0.82f)
                    lineTo(w * 0.24f, h * 0.82f)
                    close()
                }
                canvas.drawPath(slash, whiteFill)
                canvas.drawCircle(w * 0.68f, h * 0.70f, w * 0.09f, whiteFill)
            }

            BuiltInFaviconMark.RUST_DOCS -> {
                canvas.drawRect(0f, 0f, w, h, fillPaint(0xFF1E1B18.toInt()))
                val copper = 0xFFDEA584.toInt()
                val ringSw = (w * 0.12f).coerceAtLeast(1.8f)
                canvas.drawCircle(cx, cy, w * 0.28f, strokePaint(copper, ringSw))
                val copperFill = fillPaint(copper)
                val toothR = w * 0.36f
                val diag = toothR * 0.7071f
                val offsets = floatArrayOf(
                    0f, -toothR,
                    0f, toothR,
                    -toothR, 0f,
                    toothR, 0f,
                    -diag, -diag,
                    diag, -diag,
                    -diag, diag,
                    diag, diag,
                )
                var i = 0
                while (i < offsets.size) {
                    canvas.drawCircle(cx + offsets[i], cy + offsets[i + 1], w * 0.055f, copperFill)
                    i += 2
                }
                canvas.drawCircle(cx, cy, w * 0.10f, copperFill)
            }

            BuiltInFaviconMark.GOOGLE -> {
                canvas.drawRect(0f, 0f, w, h, fillPaint(0xFFFFFFFF.toInt()))
                val sw = (w * 0.15f).coerceAtLeast(2f)
                val box = RectF(w * 0.22f, h * 0.22f, w * 0.78f, h * 0.78f)
                canvas.drawArc(box, 215f, 100f, false, strokePaint(0xFFEA4335.toInt(), sw, cap = Paint.Cap.BUTT))
                canvas.drawArc(box, 135f, 82f, false, strokePaint(0xFFFBBC05.toInt(), sw, cap = Paint.Cap.BUTT))
                canvas.drawArc(box, 45f, 92f, false, strokePaint(0xFF34A853.toInt(), sw, cap = Paint.Cap.BUTT))
                canvas.drawArc(box, -12f, 60f, false, strokePaint(0xFF4285F4.toInt(), sw, cap = Paint.Cap.BUTT))
                canvas.drawRect(
                    w * 0.50f,
                    h * 0.43f,
                    w * 0.82f,
                    h * 0.43f + sw * 0.92f,
                    fillPaint(0xFF4285F4.toInt()),
                )
            }

            BuiltInFaviconMark.DUCKDUCKGO -> {
                canvas.drawRect(0f, 0f, w, h, fillPaint(0xFFDE5833.toInt()))
                canvas.drawCircle(w * 0.48f, h * 0.47f, w * 0.30f, fillPaint(0xFFFFFFFF.toInt()))
                canvas.drawRoundRect(
                    RectF(w * 0.52f, h * 0.44f, w * 0.76f, h * 0.55f),
                    w * 0.05f,
                    w * 0.05f,
                    fillPaint(0xFFFFB000.toInt()),
                )
                canvas.drawCircle(w * 0.45f, h * 0.40f, w * 0.045f, fillPaint(0xFF1E293B.toInt()))
                canvas.drawRoundRect(
                    RectF(w * 0.36f, h * 0.68f, w * 0.60f, h * 0.79f),
                    w * 0.04f,
                    w * 0.04f,
                    fillPaint(0xFF4CBA4A.toInt()),
                )
            }
        }
    }
}
