package app.focal

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Captures any early user interaction that happens on Frame 1 before Jetpack Compose finishes
 * hydrating, so zero taps, toggles, or keystrokes are ever dropped during cold launch.
 */
internal data class InstantLaunchPendingInput(
    val typedText: String = "",
    val submittedQuery: String? = null,
    val tappedPinUrl: String? = null,
    val privateToggled: Boolean = false,
    val dismissedScrim: Boolean = false,
) {
    val hasAnyAction: Boolean
        get() = typedText.isNotEmpty() ||
            !submittedQuery.isNullOrBlank() ||
            !tappedPinUrl.isNullOrBlank() ||
            privateToggled ||
            dismissedScrim
}

/**
 * Pure Android framework Frame-1 launch shell rendering Focal's pixel-matched Concentric Smoked
 * Glass Search-First Sheet with ZERO Jetpack Compose, Material3, Coroutines, Room, ViewModel,
 * or custom TTF variable-font dependencies on the cold-launch critical path.
 *
 * Frame 1 paints in pure Zygote-preloaded `android.view.*` + `Canvas` primitives, then hands off
 * seamlessly (with zero visual jump and full input continuity) to `FocalComposeHost` as soon as
 * SurfaceFlinger commits Frame 1.
 */
internal class FocalInstantLaunchShellView(
    context: Context,
    private val onEarlyInteraction: () -> Unit,
) : FrameLayout(context) {

    private data class InstantPin(
        val title: String,
        val url: String,
        val mark: InstantBrandMark,
    )

    private enum class InstantBrandMark {
        IMDB,
        WIKIPEDIA,
        GITHUB,
        ARS_TECHNICA,
        REDDIT,
        DUCKDUCKGO,
        GOOGLE,
        GLOBE,
    }

    private data class Palette(
        val isDark: Boolean,
        val canvasBg: Int,
        val scrimBg: Int,
        val sheetBg: Int,
        val borderSpecular: Int,
        val pillSubtle: Int,
        val pillActive: Int,
        val inkOnPillActive: Int,
        val inkPrimary: Int,
        val inkSecondary: Int,
        val inkFaint: Int,
        val privateBtnBg: Int,
        val sheenTopAlpha: Int,
    )

    private val density: Float = resources.displayMetrics.density
    private val palette: Palette = resolvePalette(context)
    private val cachedImeHeightPx: Int = readCachedImeHeightPx(context)
    private val searchEngineMark: InstantBrandMark = readDefaultSearchEngineMark(context)

    private val cardWrapper: FrameLayout
    private val searchInput: EditText
    private val privateBtnView: InstantApertureButtonView

    private var submittedQuery: String? = null
    private var tappedPinUrl: String? = null
    private var privateToggled: Boolean = false
    private var dismissedScrim: Boolean = false
    private var latestNavBottomPx: Int = 0
    private var latestLiveImeBottomPx: Int = 0

    val canvasBackgroundColor: Int
        get() = palette.canvasBg

    val isDarkAppearance: Boolean
        get() = palette.isDark

    init {
        layoutParams = LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        setBackgroundColor(palette.canvasBg)
        // Absorb initial window focus so Frame 1 never blocks on EditText Editor/SpellChecker/IMM
        // IPC; tapping searchInput still focuses immediately and captures every keystroke.
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS

        // 52% dimmed scrim matching SearchSheet.kt
        val scrimView = View(context).apply {
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(palette.scrimBg)
            isClickable = true
            setOnClickListener {
                dismissedScrim = true
                onEarlyInteraction()
            }
        }
        addView(scrimView)

        cardWrapper = FrameLayout(context).apply {
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
            val horiz = dp(10f)
            setPadding(horiz, 0, horiz, cachedImeHeightPx + dp(8f))
        }

        val sheetCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            val pad = dp(12f)
            setPadding(pad, pad, pad, pad)
            background = InstantSmokedGlassCardDrawable(
                cornerRadiusPx = dpF(32f),
                fillColor = palette.sheetBg,
                borderSpecularColor = palette.borderSpecular,
                borderWidthPx = dpF(0.75f),
                sheenHeightPx = dpF(1.5f),
                sheenTopAlpha = palette.sheenTopAlpha,
            )
            isClickable = true // consume taps on empty glass so they don't hit scrim
            if (!palette.isDark) {
                elevation = dpF(16f)
            }
        }

        // Row 1: 5 Borderless Tonal Squircle Quick-Launch Tiles (exact match to DefaultSearchSquirclePins)
        val pinsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val gapPx = dp(7f)
        DEFAULT_PINS.forEachIndexed { index, pin ->
            val tile = buildPinTile(context, pin)
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index > 0) marginStart = gapPx
            }
            pinsRow.addView(tile, lp)
        }
        sheetCard.addView(pinsRow)

        // Row 2: Concentric 52dp Search Input Pill
        val inputPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(52f),
            ).apply {
                topMargin = dp(10f)
            }
            setPadding(dp(10f), 0, dp(9f), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(20f)
                setColor(palette.pillSubtle)
            }
        }

        // Search engine icon + subtle chevron
        val engineCluster = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5f), dp(5f), dp(5f), dp(5f))
            contentDescription = "Search engine"
        }
        engineCluster.addView(
            InstantBrandIconView(context, searchEngineMark, dpF(5f)),
            LinearLayout.LayoutParams(dp(18f), dp(18f)),
        )
        engineCluster.addView(
            InstantChevronDownView(context, palette.inkFaint),
            LinearLayout.LayoutParams(dp(11f), dp(11f)).apply {
                marginStart = dp(3f)
            },
        )
        inputPill.addView(
            engineCluster,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Real interactive native EditText (0ms cold input, seamless handoff to Compose BasicTextField)
        searchInput = EditText(context).apply {
            background = null
            setPadding(0, 0, 0, 0)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.inkPrimary)
            setHintTextColor(palette.inkFaint)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                textCursorDrawable = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setSize(dp(1.8f).coerceAtLeast(2), 0)
                    setColor(palette.inkPrimary)
                }
            }
            hint = "Search or enter address"
            contentDescription = "Search or enter address"
            isSingleLine = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            gravity = Gravity.CENTER_VERTICAL
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_SEARCH) {
                    val query = text?.toString().orEmpty().trim()
                    if (query.isNotEmpty()) {
                        submittedQuery = query
                        onEarlyInteraction()
                    }
                    true
                } else {
                    false
                }
            }
        }
        inputPill.addView(
            searchInput,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = dp(8f)
                marginEnd = dp(8f)
            },
        )

        // Right-aligned Private Aperture ◎ Toggle
        privateBtnView = InstantApertureButtonView(
            context = context,
            inactiveBg = palette.privateBtnBg,
            activeBg = palette.pillActive,
            inactiveInk = palette.inkSecondary,
            activeInk = palette.inkOnPillActive,
        ).apply {
            contentDescription = "Private mode off"
            isClickable = true
            setOnClickListener {
                privateToggled = !privateToggled
                setPrivateVisualActive(privateToggled)
                contentDescription = if (privateToggled) "Private mode on" else "Private mode off"
                onEarlyInteraction()
            }
        }
        inputPill.addView(
            privateBtnView,
            LinearLayout.LayoutParams(dp(36f), dp(36f)),
        )

        sheetCard.addView(inputPill)
        cardWrapper.addView(sheetCard)
        addView(cardWrapper)

        // Align identically with navigationBarsPadding() + zeroJumpImePadding()
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            latestNavBottomPx = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            latestLiveImeBottomPx = (imeBottom - latestNavBottomPx).coerceAtLeast(0)
            updateBottomPadding()
            insets
        }
    }

    private fun updateBottomPadding() {
        val effectiveImePx = maxOf(latestLiveImeBottomPx, cachedImeHeightPx)
        val horiz = dp(10f)
        val bottom = latestNavBottomPx + effectiveImePx + dp(8f)
        if (cardWrapper.paddingBottom != bottom) {
            cardWrapper.setPadding(horiz, 0, horiz, bottom)
        }
    }

    private fun buildPinTile(context: Context, pin: InstantPin): View {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4f), dp(11f), dp(4f), dp(11f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(18f)
                setColor(palette.pillSubtle)
            }
            isClickable = true
            setOnClickListener {
                tappedPinUrl = pin.url
                onEarlyInteraction()
            }

            addView(
                InstantBrandIconView(context, pin.mark, dpF(8f)),
                LinearLayout.LayoutParams(dp(28f), dp(28f)),
            )

            addView(
                TextView(context).apply {
                    text = pin.title
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(palette.inkSecondary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_HORIZONTAL
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(7f)
                },
            )
        }
    }

    /**
     * Snapshots and clears any user interactions collected during the Frame-1 native launch window.
     */
    fun consumePendingInput(): InstantLaunchPendingInput {
        val snapshot = InstantLaunchPendingInput(
            typedText = searchInput.text?.toString().orEmpty(),
            submittedQuery = submittedQuery,
            tappedPinUrl = tappedPinUrl,
            privateToggled = privateToggled,
            dismissedScrim = dismissedScrim,
        )
        submittedQuery = null
        tappedPinUrl = null
        privateToggled = false
        dismissedScrim = false
        return snapshot
    }

    private fun dp(value: Float): Int = (value * density).roundToInt()
    private fun dpF(value: Float): Float = value * density

    private class InstantSmokedGlassCardDrawable(
        private val cornerRadiusPx: Float,
        fillColor: Int,
        borderSpecularColor: Int,
        private val borderWidthPx: Float,
        private val sheenHeightPx: Float,
        private val sheenTopAlpha: Int,
    ) : Drawable() {

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = borderWidthPx
        }
        private val rect = RectF()
        private val borderRect = RectF()
        private val borderColor0 = borderSpecularColor
        private val borderColor1 = scaleAlpha(borderSpecularColor, 0.38f)
        private val borderColor2 = scaleAlpha(borderSpecularColor, 0.16f)

        override fun onBoundsChange(bounds: android.graphics.Rect) {
            super.onBoundsChange(bounds)
            rect.set(bounds)
            val halfStroke = borderWidthPx * 0.5f
            borderRect.set(
                bounds.left + halfStroke,
                bounds.top + halfStroke,
                bounds.right - halfStroke,
                bounds.bottom - halfStroke,
            )

            val h = rect.height().coerceAtLeast(1f)
            borderPaint.shader = LinearGradient(
                0f,
                rect.top,
                0f,
                rect.bottom,
                intArrayOf(borderColor0, borderColor1, borderColor2),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
            val sheenH = sheenHeightPx.coerceAtMost(h)
            sheenPaint.shader = LinearGradient(
                0f,
                rect.top,
                0f,
                rect.top + sheenH,
                Color.argb(sheenTopAlpha, 255, 255, 255),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP,
            )
        }

        override fun draw(canvas: Canvas) {
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint)
            if (sheenTopAlpha > 0 && sheenHeightPx > 0f) {
                canvas.drawRoundRect(
                    rect.left + cornerRadiusPx * 0.35f,
                    rect.top,
                    rect.right - cornerRadiusPx * 0.35f,
                    rect.top + sheenHeightPx,
                    sheenHeightPx,
                    sheenHeightPx,
                    sheenPaint,
                )
            }
            canvas.drawRoundRect(borderRect, cornerRadiusPx, cornerRadiusPx, borderPaint)
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        private fun scaleAlpha(argb: Int, factor: Float): Int {
            val a = (Color.alpha(argb) * factor).roundToInt().coerceIn(0, 255)
            return Color.argb(a, Color.red(argb), Color.green(argb), Color.blue(argb))
        }
    }

    private class InstantChevronDownView(
        context: Context,
        color: Int,
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.color = color
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            paint.strokeWidth = (min(w, h) * 0.14f).coerceAtLeast(1.4f)
            path.reset()
            path.moveTo(w * 0.27f, h * 0.40f)
            path.lineTo(w * 0.50f, h * 0.625f)
            path.lineTo(w * 0.73f, h * 0.40f)
            canvas.drawPath(path, paint)
        }
    }

    private class InstantApertureButtonView(
        context: Context,
        private val inactiveBg: Int,
        private val activeBg: Int,
        private val inactiveInk: Int,
        private val activeInk: Int,
    ) : View(context) {
        private var isActive = false
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = inactiveBg
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = inactiveInk
            strokeCap = Paint.Cap.ROUND
        }

        fun setPrivateVisualActive(active: Boolean) {
            isActive = active
            bgPaint.color = if (active) activeBg else inactiveBg
            ringPaint.color = if (active) activeInk else inactiveInk
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w * 0.5f
            val cy = h * 0.5f
            val radius = min(w, h) * 0.5f
            canvas.drawCircle(cx, cy, radius, bgPaint)

            // Match FocalGlyphs.Aperture inside 16dp optical box centered in 36dp circle
            val iconScale = min(w, h) * (16f / 36f) / 24f
            ringPaint.strokeWidth = (1.85f * iconScale).coerceAtLeast(1.6f)
            canvas.drawCircle(cx, cy, 8.2f * iconScale, ringPaint)
            canvas.drawCircle(cx, cy, 3.1f * iconScale, ringPaint)
        }
    }

    private class InstantBrandIconView(
        context: Context,
        private val mark: InstantBrandMark,
        private val cornerRadiusPx: Float,
    ) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val clipPath = Path()
        private val workPath = Path()
        private val boundsRect = RectF()
        private val workRect = RectF()

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            boundsRect.set(0f, 0f, w.toFloat(), h.toFloat())
            clipPath.reset()
            clipPath.addRoundRect(boundsRect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val save = canvas.save()
            canvas.clipPath(clipPath)

            when (mark) {
                InstantBrandMark.IMDB -> {
                    fillPaint.color = 0xFFF5C518.toInt()
                    canvas.drawRect(0f, 0f, w, h, fillPaint)
                    fillPaint.color = 0xFF121212.toInt()
                    val barTop = h * 0.27f
                    val barH = h * 0.46f
                    workRect.set(w * 0.17f, barTop, w * 0.30f, barTop + barH)
                    canvas.drawRoundRect(workRect, w * 0.03f, w * 0.03f, fillPaint)
                    workPath.reset()
                    workPath.moveTo(w * 0.38f, barTop + barH)
                    workPath.lineTo(w * 0.38f, barTop)
                    workPath.lineTo(w * 0.51f, barTop)
                    workPath.lineTo(w * 0.60f, barTop + barH * 0.48f)
                    workPath.lineTo(w * 0.69f, barTop)
                    workPath.lineTo(w * 0.82f, barTop)
                    workPath.lineTo(w * 0.82f, barTop + barH)
                    workPath.lineTo(w * 0.71f, barTop + barH)
                    workPath.lineTo(w * 0.71f, barTop + barH * 0.40f)
                    workPath.lineTo(w * 0.60f, barTop + barH * 0.86f)
                    workPath.lineTo(w * 0.49f, barTop + barH * 0.40f)
                    workPath.lineTo(w * 0.49f, barTop + barH)
                    workPath.close()
                    canvas.drawPath(workPath, fillPaint)
                }

                InstantBrandMark.WIKIPEDIA -> {
                    fillPaint.color = 0xFFF4F5F7.toInt()
                    canvas.drawRect(0f, 0f, w, h, fillPaint)
                    val sw = (w * 0.085f).coerceAtLeast(1.4f)
                    strokePaint.color = 0xFF141518.toInt()
                    strokePaint.strokeWidth = sw
                    strokePaint.strokeCap = Paint.Cap.ROUND
                    strokePaint.strokeJoin = Paint.Join.ROUND
                    workPath.reset()
                    workPath.moveTo(w * 0.16f, h * 0.28f)
                    workPath.lineTo(w * 0.33f, h * 0.74f)
                    workPath.lineTo(w * 0.50f, h * 0.36f)
                    workPath.lineTo(w * 0.67f, h * 0.74f)
                    workPath.lineTo(w * 0.84f, h * 0.28f)
                    canvas.drawPath(workPath, strokePaint)
                    strokePaint.strokeWidth = sw * 0.85f
                    canvas.drawLine(w * 0.11f, h * 0.28f, w * 0.23f, h * 0.28f, strokePaint)
                    canvas.drawLine(w * 0.77f, h * 0.28f, w * 0.89f, h * 0.28f, strokePaint)
                }

                InstantBrandMark.GITHUB -> {
                    fillPaint.color = 0xFF161B22.toInt()
                    canvas.drawRect(0f, 0f, w, h, fillPaint)
                    fillPaint.color = 0xFFF0F6FC.toInt()
                    workPath.reset()
                    workPath.moveTo(w * 0.25f, h * 0.44f)
                    workPath.lineTo(w * 0.23f, h * 0.20f)
                    workPath.lineTo(w * 0.40f, h * 0.30f)
                    workPath.lineTo(w * 0.60f, h * 0.30f)
                    workPath.lineTo(w * 0.77f, h * 0.20f)
                    workPath.lineTo(w * 0.75f, h * 0.44f)
                    workPath.close()
                    canvas.drawPath(workPath, fillPaint)
                    workRect.set(w * 0.21f, h * 0.28f, w * 0.79f, h * 0.72f)
                    canvas.drawOval(workRect, fillPaint)
                    workRect.set(w * 0.37f, h * 0.66f, w * 0.63f, h * 0.88f)
                    canvas.drawRoundRect(workRect, w * 0.08f, w * 0.08f, fillPaint)
                    strokePaint.color = 0xFFF0F6FC.toInt()
                    strokePaint.strokeWidth = w * 0.07f
                    strokePaint.strokeCap = Paint.Cap.ROUND
                    workRect.set(w * 0.16f, h * 0.58f, w * 0.44f, h * 0.82f)
                    canvas.drawArc(workRect, 100f, 120f, false, strokePaint)
                }

                InstantBrandMark.ARS_TECHNICA -> {
                    fillPaint.color = 0xFFFF4E00.toInt()
                    canvas.drawRect(0f, 0f, w, h, fillPaint)
                    fillPaint.color = Color.WHITE
                    workPath.reset()
                    workPath.moveTo(w * 0.56f, h * 0.18f)
                    workPath.lineTo(w * 0.76f, h * 0.18f)
                    workPath.lineTo(w * 0.44f, h * 0.82f)
                    workPath.lineTo(w * 0.24f, h * 0.82f)
                    workPath.close()
                    canvas.drawPath(workPath, fillPaint)
                    canvas.drawCircle(w * 0.68f, h * 0.70f, w * 0.09f, fillPaint)
                }

                InstantBrandMark.REDDIT -> {
                    fillPaint.color = 0xFFFF4500.toInt()
                    canvas.drawRect(0f, 0f, w, h, fillPaint)
                    strokePaint.color = Color.WHITE
                    strokePaint.strokeWidth = (w * 0.06f).coerceAtLeast(1.1f)
                    strokePaint.strokeCap = Paint.Cap.ROUND
                    canvas.drawLine(w * 0.50f, h * 0.36f, w * 0.60f, h * 0.20f, strokePaint)
                    canvas.drawLine(w * 0.60f, h * 0.20f, w * 0.72f, h * 0.23f, strokePaint)
                    fillPaint.color = Color.WHITE
                    canvas.drawCircle(w * 0.74f, h * 0.23f, w * 0.055f, fillPaint)
                    canvas.drawCircle(w * 0.23f, h * 0.52f, w * 0.085f, fillPaint)
                    canvas.drawCircle(w * 0.77f, h * 0.52f, w * 0.085f, fillPaint)
                    workRect.set(w * 0.22f, h * 0.36f, w * 0.78f, h * 0.80f)
                    canvas.drawOval(workRect, fillPaint)
                    fillPaint.color = 0xFFFF4500.toInt()
                    canvas.drawCircle(w * 0.39f, h * 0.55f, w * 0.055f, fillPaint)
                    canvas.drawCircle(w * 0.61f, h * 0.55f, w * 0.055f, fillPaint)
                }

                InstantBrandMark.DUCKDUCKGO -> {
                    fillPaint.color = 0xFFDE5833.toInt()
                    canvas.drawRect(0f, 0f, w, h, fillPaint)
                    fillPaint.color = Color.WHITE
                    canvas.drawCircle(w * 0.48f, h * 0.47f, w * 0.30f, fillPaint)
                    fillPaint.color = 0xFFFFB000.toInt()
                    workRect.set(w * 0.52f, h * 0.44f, w * 0.76f, h * 0.55f)
                    canvas.drawRoundRect(workRect, w * 0.05f, w * 0.05f, fillPaint)
                    fillPaint.color = 0xFF1E293B.toInt()
                    canvas.drawCircle(w * 0.45f, h * 0.40f, w * 0.045f, fillPaint)
                    fillPaint.color = 0xFF4CBA4A.toInt()
                    workRect.set(w * 0.36f, h * 0.68f, w * 0.60f, h * 0.79f)
                    canvas.drawRoundRect(workRect, w * 0.04f, w * 0.04f, fillPaint)
                }

                InstantBrandMark.GOOGLE -> {
                    fillPaint.color = Color.WHITE
                    canvas.drawRect(0f, 0f, w, h, fillPaint)
                    val sw = (w * 0.15f).coerceAtLeast(2f)
                    strokePaint.strokeWidth = sw
                    strokePaint.strokeCap = Paint.Cap.BUTT
                    workRect.set(w * 0.22f, h * 0.22f, w * 0.78f, h * 0.78f)
                    strokePaint.color = 0xFFEA4335.toInt()
                    canvas.drawArc(workRect, 215f, 100f, false, strokePaint)
                    strokePaint.color = 0xFFFBBC05.toInt()
                    canvas.drawArc(workRect, 135f, 82f, false, strokePaint)
                    strokePaint.color = 0xFF34A853.toInt()
                    canvas.drawArc(workRect, 45f, 92f, false, strokePaint)
                    strokePaint.color = 0xFF4285F4.toInt()
                    canvas.drawArc(workRect, -12f, 60f, false, strokePaint)
                    fillPaint.color = 0xFF4285F4.toInt()
                    canvas.drawRect(w * 0.50f, h * 0.43f, w * 0.82f, h * 0.43f + sw * 0.92f, fillPaint)
                }

                InstantBrandMark.GLOBE -> {
                    fillPaint.color = 0x22FFFFFF
                    canvas.drawRect(0f, 0f, w, h, fillPaint)
                    val cx = w * 0.5f
                    val cy = h * 0.5f
                    val r = min(w, h) * 0.34f
                    val sw = (min(w, h) * 0.075f).coerceAtLeast(1.2f)
                    strokePaint.color = 0xADF5F6F8.toInt()
                    strokePaint.strokeWidth = sw
                    canvas.drawCircle(cx, cy, r, strokePaint)
                    workRect.set(cx - r * 0.46f, cy - r, cx + r * 0.46f, cy + r)
                    canvas.drawOval(workRect, strokePaint)
                    canvas.drawLine(cx - r, cy, cx + r, cy, strokePaint)
                }
            }

            canvas.restoreToCount(save)
        }
    }

    companion object {
        private val DEFAULT_PINS = listOf(
            InstantPin("IMDb", "https://www.imdb.com", InstantBrandMark.IMDB),
            InstantPin("Wikipedia", "https://en.wikipedia.org", InstantBrandMark.WIKIPEDIA),
            InstantPin("GitHub", "https://github.com", InstantBrandMark.GITHUB),
            InstantPin("Ars", "https://arstechnica.com", InstantBrandMark.ARS_TECHNICA),
            InstantPin("Reddit", "https://www.reddit.com", InstantBrandMark.REDDIT),
        )

        private val DARK_PALETTE = Palette(
            isDark = true,
            canvasBg = 0xFF0A0B0D.toInt(),
            scrimBg = 0x85000000.toInt(),
            sheetBg = 0xFA16171B.toInt(),
            borderSpecular = 0x26FFFFFF,
            pillSubtle = 0x16FFFFFF,
            pillActive = 0xFFF4F5F7.toInt(),
            inkOnPillActive = 0xFF0B0C0E.toInt(),
            inkPrimary = 0xFFF5F6F8.toInt(),
            inkSecondary = 0xADF5F6F8.toInt(),
            inkFaint = 0x80F5F6F8.toInt(),
            privateBtnBg = 0x14F5F6F8,
            sheenTopAlpha = 15,
        )

        private val LIGHT_PALETTE = Palette(
            isDark = false,
            canvasBg = 0xFFF7F7F8.toInt(),
            scrimBg = 0x85000000.toInt(),
            sheetBg = 0xFAFCFCFD.toInt(),
            borderSpecular = 0x170F1115,
            pillSubtle = 0x0F0F1115,
            pillActive = 0xFF131417.toInt(),
            inkOnPillActive = 0xFFFFFFFF.toInt(),
            inkPrimary = 0xFF121316.toInt(),
            inkSecondary = 0xA3121316.toInt(),
            inkFaint = 0x80121316.toInt(),
            privateBtnBg = 0x14121316,
            sheenTopAlpha = 0,
        )

        private fun resolvePalette(context: Context): Palette {
            val prefs = context.applicationContext.getSharedPreferences(
                "focal_appearance_prefs",
                Context.MODE_PRIVATE,
            )
            val themeId = prefs.getString("app_chrome_theme", "dark").orEmpty().lowercase()
            val isDark = when (themeId) {
                "light" -> false
                "system" -> {
                    val nightMask = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                    nightMask == Configuration.UI_MODE_NIGHT_YES
                }
                else -> true
            }
            return if (isDark) DARK_PALETTE else LIGHT_PALETTE
        }

        private fun readCachedImeHeightPx(context: Context): Int {
            val cfg = context.resources.configuration
            val isLandscape = cfg.orientation == Configuration.ORIENTATION_LANDSCAPE
            val prefs = context.applicationContext.getSharedPreferences(
                "focal_launch_keyboard",
                Context.MODE_PRIVATE,
            )
            val key = if (isLandscape) "ime_height_landscape_px" else "ime_height_portrait_px"
            val stored = prefs.getInt(key, 0)
            if (stored <= 0) return 0
            val density = context.resources.displayMetrics.density
            val viewportHeightPx = (cfg.screenHeightDp * density).roundToInt()
            val minKeyboardPx = (120f * density).roundToInt()
            val maxAllowedPx = (viewportHeightPx * 0.65f).toInt()
            return if (stored in minKeyboardPx..maxAllowedPx) stored else 0
        }

        private fun readDefaultSearchEngineMark(context: Context): InstantBrandMark {
            val prefs = context.applicationContext.getSharedPreferences(
                "focal_browser_settings",
                Context.MODE_PRIVATE,
            )
            return when (prefs.getString("search_engine", "duckduckgo").orEmpty().lowercase()) {
                "google", "google_ai" -> InstantBrandMark.GOOGLE
                "duckduckgo" -> InstantBrandMark.DUCKDUCKGO
                else -> InstantBrandMark.GLOBE
            }
        }
    }
}
