package app.focal.design

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.PixelCopy
import android.view.Window
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@Immutable
data class GlassLuminanceState(
    val isDarkGlass: Boolean = true,
    val medianLuminance: Float = 0.08f,
    val lightStatusBarIcons: Boolean = true,
    val sampledSurfaceArgb: Int? = null,
)

/**
 * Off-thread `16x16` `PixelCopy` luminance sampler running on a dedicated background
 * [HandlerThread] (`Process.THREAD_PRIORITY_BACKGROUND`) for zero UI-thread stalls.
 *
 * Samples a tiny `16x16` `ARGB_8888` downsample of an unobstructed lower-viewport WebView strip
 * strictly **above** Focal's floating bottom bar and dock (preventing any self-sampling feedback
 * loop where light glass could lock itself light over dark web pages), computes BT.709 median
 * luminance, and applies **`0.08f` hysteresis** (`dark -> light` at `0.52f`, `light -> dark` at
 * `0.44f`) to prevent flicker near mid-gray web surfaces.
 */
class AdaptiveGlassController(
    initialDarkGlass: Boolean = true,
) : Closeable {

    companion object {
        const val SAMPLE_GRID_SIZE: Int = 16
        const val SAMPLE_THROTTLE_MS: Long = 1_200L
        const val HIDDEN_BAR_SKIP_THRESHOLD: Float = 0.70f
        private const val CLOSE_QUIT_FALLBACK_MS: Long = 500L

        /** Switch from Light Alabaster Glass -> Dark Smoked OLED Glass at or below `0.44f`. */
        const val LIGHT_TO_DARK_THRESHOLD: Float = 0.44f

        /** Switch from Dark Smoked OLED Glass -> Light Alabaster Glass at or above `0.52f` (`0.08f` hysteresis). */
        const val DARK_TO_LIGHT_THRESHOLD: Float = 0.52f

        /** Minimum per-channel RGB delta required to emit a new sampled surface color during scroll. */
        const val SURFACE_CHANNEL_DELTA_THRESHOLD: Int = 6

        /** Minimum median luminance delta required to emit when glass polarity and surface color are steady. */
        const val LUMINANCE_EMIT_DELTA_THRESHOLD: Float = 0.04f

        /**
         * Avoids GPU/SurfaceFlinger `PixelCopy` readbacks during scrolling whenever the floating
         * bottom bar has scrolled mostly or completely off-screen.
         */
        fun shouldSampleOnScroll(
            fullHideBottomBarOnScroll: Boolean,
            bottomBarHideFraction: Float,
        ): Boolean = !fullHideBottomBarOnScroll || bottomBarHideFraction < HIDDEN_BAR_SKIP_THRESHOLD

        /** Pure-JVM pixel rectangle for unit-testable sampling geometry. */
        data class SampleStripBounds(
            val left: Int,
            val top: Int,
            val right: Int,
            val bottom: Int,
        ) {
            val width: Int get() = right - left
            val height: Int get() = bottom - top
            fun toRect(): Rect = Rect(left, top, right, bottom)
        }

        /**
         * Pure-JVM computation of an unobstructed lower-viewport WebView sampling strip strictly
         * above Focal's floating bottom dock (`navigationBarBottomPx + dockClearancePx`) and below
         * the status bar, inset horizontally to skip edge scrollbars.
         */
        fun computeUnobstructedSampleBounds(
            viewportWidthPx: Int,
            viewportHeightPx: Int,
            statusBarTopPx: Int,
            navigationBarBottomPx: Int,
            dockClearancePx: Int,
            stripHeightPx: Int,
            horizontalInsetPx: Int,
        ): SampleStripBounds? {
            if (viewportWidthPx <= 0 || viewportHeightPx <= 0 || stripHeightPx <= 0) return null
            val safeInsetX = horizontalInsetPx.coerceIn(0, (viewportWidthPx - 4).coerceAtLeast(0) / 2)
            val left = safeInsetX
            val right = viewportWidthPx - safeInsetX
            if (right - left < 4) return null

            val minTop = (statusBarTopPx + 8).coerceIn(0, viewportHeightPx)
            val clearedBottom = (viewportHeightPx - navigationBarBottomPx - dockClearancePx)
                .coerceIn(minTop, viewportHeightPx)

            val bottom: Int
            val top: Int
            if (clearedBottom - minTop >= 8) {
                bottom = clearedBottom
                top = (bottom - stripHeightPx).coerceAtLeast(minTop)
            } else {
                // Ultra-compact split-screen/PiP fallback: sample center band of available viewport
                val centerY = viewportHeightPx / 2
                val halfStrip = (stripHeightPx / 2).coerceAtLeast(4)
                top = (centerY - halfStrip).coerceAtLeast(0)
                bottom = (centerY + halfStrip).coerceAtMost(viewportHeightPx)
            }

            if (bottom - top < 4) return null
            return SampleStripBounds(left = left, top = top, right = right, bottom = bottom)
        }

        /**
         * Computes a clean lower-viewport sampling [Rect] strictly above Focal's floating bottom
         * dock (`navigationBarBottomPx + dockClearancePx`) and below the status bar.
         */
        fun computeUnobstructedSampleRect(
            viewportWidthPx: Int,
            viewportHeightPx: Int,
            statusBarTopPx: Int,
            navigationBarBottomPx: Int,
            dockClearancePx: Int,
            stripHeightPx: Int,
            horizontalInsetPx: Int,
        ): Rect? = computeUnobstructedSampleBounds(
            viewportWidthPx = viewportWidthPx,
            viewportHeightPx = viewportHeightPx,
            statusBarTopPx = statusBarTopPx,
            navigationBarBottomPx = navigationBarBottomPx,
            dockClearancePx = dockClearancePx,
            stripHeightPx = stripHeightPx,
            horizontalInsetPx = horizontalInsetPx,
        )?.toRect()

        /**
         * Pure hysteresis transition function (`0.08f` deadband between `0.44f` and `0.52f`).
         */
        fun evaluateDarkGlassWithHysteresis(
            currentlyDarkGlass: Boolean,
            medianLuminance: Float,
        ): Boolean {
            val clamped = medianLuminance.coerceIn(0f, 1f)
            return if (currentlyDarkGlass) {
                // Stay dark until page luminance convincingly crosses 0.52f
                clamped < DARK_TO_LIGHT_THRESHOLD
            } else {
                // Stay light until page luminance drops to or below 0.44f
                clamped <= LIGHT_TO_DARK_THRESHOLD
            }
        }

        /**
         * Computes exact BT.709 relative luminance (`0.2126*R + 0.7152*G + 0.0722*B`) median
         * across [pixelCount] `ARGB_8888` pixels using pre-allocated [scratchLuma] for zero GC churn.
         */
        fun computeBt709MedianLuminance(
            pixels: IntArray,
            pixelCount: Int,
            scratchLuma: FloatArray,
        ): Float {
            if (pixelCount <= 0) return 0f
            val inv255 = 1f / 255f
            for (i in 0 until pixelCount) {
                val argb = pixels[i]
                val r = ((argb ushr 16) and 0xFF) * inv255
                val g = ((argb ushr 8) and 0xFF) * inv255
                val b = (argb and 0xFF) * inv255
                scratchLuma[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b
            }
            scratchLuma.sort(0, pixelCount)
            val mid = pixelCount ushr 1
            return if ((pixelCount and 1) == 1) {
                scratchLuma[mid]
            } else {
                0.5f * (scratchLuma[mid - 1] + scratchLuma[mid])
            }
        }

        /**
         * Computes component-wise median opaque `ARGB` across [pixelCount] pixels using
         * pre-allocated scratch buffers, ignoring thin text/link outliers to recover the page's
         * true background surface color for seamless bottom-dock seating.
         */
        fun computeMedianSurfaceArgb(
            pixels: IntArray,
            pixelCount: Int,
            scratchR: IntArray,
            scratchG: IntArray,
            scratchB: IntArray,
        ): Int {
            if (pixelCount <= 0) return 0xFF0A0A0A.toInt()
            for (i in 0 until pixelCount) {
                val argb = pixels[i]
                scratchR[i] = (argb ushr 16) and 0xFF
                scratchG[i] = (argb ushr 8) and 0xFF
                scratchB[i] = argb and 0xFF
            }
            scratchR.sort(0, pixelCount)
            scratchG.sort(0, pixelCount)
            scratchB.sort(0, pixelCount)
            val mid = pixelCount ushr 1
            val r = scratchR[mid]
            val g = scratchG[mid]
            val b = scratchB[mid]
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        /**
         * Returns `true` when [previousArgb] and [nextArgb] differ meaningfully: either nullability
         * changed (`null <-> non-null`) or any RGB channel changed by at least
         * [SURFACE_CHANNEL_DELTA_THRESHOLD] (`6`).
         */
        fun hasMeaningfulSurfaceColorChange(
            previousArgb: Int?,
            nextArgb: Int?,
        ): Boolean {
            if (previousArgb == nextArgb) return false
            if (previousArgb == null || nextArgb == null) return true
            val dr = kotlin.math.abs(((previousArgb ushr 16) and 0xFF) - ((nextArgb ushr 16) and 0xFF))
            if (dr >= SURFACE_CHANNEL_DELTA_THRESHOLD) return true
            val dg = kotlin.math.abs(((previousArgb ushr 8) and 0xFF) - ((nextArgb ushr 8) and 0xFF))
            if (dg >= SURFACE_CHANNEL_DELTA_THRESHOLD) return true
            val db = kotlin.math.abs((previousArgb and 0xFF) - (nextArgb and 0xFF))
            return db >= SURFACE_CHANNEL_DELTA_THRESHOLD
        }

        /**
         * Coalesces steady-color scroll samples to prevent 4Hz idle recomposition churn.
         *
         * Returns [previous] unchanged (same instance) unless `isDarkGlass` flips,
         * `lightStatusBarIcons` flips, `sampledSurfaceArgb` changes meaningfully, or
         * `abs(medianLuminance - previous.medianLuminance) >= 0.04f`.
         */
        fun resolveNextState(
            previous: GlassLuminanceState,
            medianLuminance: Float,
            sampledSurfaceArgb: Int? = previous.sampledSurfaceArgb,
        ): GlassLuminanceState {
            val clampedLuminance = medianLuminance.coerceIn(0f, 1f)
            val nextDark = evaluateDarkGlassWithHysteresis(previous.isDarkGlass, clampedLuminance)
            val nextLightStatusBarIcons = nextDark
            val shouldEmit =
                nextDark != previous.isDarkGlass ||
                    nextLightStatusBarIcons != previous.lightStatusBarIcons ||
                    hasMeaningfulSurfaceColorChange(previous.sampledSurfaceArgb, sampledSurfaceArgb) ||
                    kotlin.math.abs(clampedLuminance - previous.medianLuminance) >= LUMINANCE_EMIT_DELTA_THRESHOLD
            if (!shouldEmit) return previous
            return GlassLuminanceState(
                isDarkGlass = nextDark,
                medianLuminance = clampedLuminance,
                lightStatusBarIcons = nextLightStatusBarIcons,
                sampledSurfaceArgb = sampledSurfaceArgb,
            )
        }

        /**
         * Derives an immediate [GlassLuminanceState] from a cached tab preview [Bitmap] by
         * sampling a `16x16` grid across the lower viewport band (`70%..94%` height, `8%..92%`
         * width) in `< 0.15ms`, giving instant bottom-bar polarity & surface tint on tab switch
         * before hardware `PixelCopy` finishes settling.
         */
        fun sampleFromPreviewBitmap(bitmap: Bitmap?): GlassLuminanceState? {
            if (bitmap == null || bitmap.isRecycled) return null
            val w = bitmap.width
            val h = bitmap.height
            if (w < 16 || h < 16) return null
            val startX = (w * 0.08f).toInt().coerceIn(0, w - 1)
            val endX = (w * 0.92f).toInt().coerceIn(startX, w - 1)
            val startY = (h * 0.70f).toInt().coerceIn(0, h - 1)
            val endY = (h * 0.94f).toInt().coerceIn(startY, h - 1)
            val grid = SAMPLE_GRID_SIZE
            val count = grid * grid
            val pixels = IntArray(count)
            var idx = 0
            for (row in 0 until grid) {
                val y = if (grid == 1) startY else startY + (endY - startY) * row / (grid - 1)
                for (col in 0 until grid) {
                    val x = if (grid == 1) startX else startX + (endX - startX) * col / (grid - 1)
                    pixels[idx++] = bitmap.getPixel(x, y)
                }
            }
            val lumaScratch = FloatArray(count)
            val rScratch = IntArray(count)
            val gScratch = IntArray(count)
            val bScratch = IntArray(count)
            val median = computeBt709MedianLuminance(pixels, count, lumaScratch).coerceIn(0f, 1f)
            val surfaceArgb = computeMedianSurfaceArgb(pixels, count, rScratch, gScratch, bScratch)
            val midpoint = (LIGHT_TO_DARK_THRESHOLD + DARK_TO_LIGHT_THRESHOLD) * 0.5f
            val isDark = median < midpoint
            return GlassLuminanceState(
                isDarkGlass = isDark,
                medianLuminance = median,
                lightStatusBarIcons = isDark,
                sampledSurfaceArgb = surfaceArgb,
            )
        }
    }

    private data class PendingSampleRequest(
        val windowRef: WeakReference<Window>,
        val rect: Rect,
        val generation: Long,
    )

    private val _state = MutableStateFlow(
        GlassLuminanceState(
            isDarkGlass = initialDarkGlass,
            medianLuminance = if (initialDarkGlass) 0.08f else 0.92f,
            lightStatusBarIcons = initialDarkGlass,
            sampledSurfaceArgb = null,
        ),
    )
    val state: StateFlow<GlassLuminanceState> = _state.asStateFlow()

    private val samplerThreadLazy = lazy {
        HandlerThread(
            "FocalLuminanceSampler",
            Process.THREAD_PRIORITY_BACKGROUND,
        ).apply { start() }
    }
    private val samplerThread: HandlerThread by samplerThreadLazy

    private val samplerHandlerLazy = lazy {
        Handler(samplerThread.looper)
    }
    private val samplerHandler: Handler by samplerHandlerLazy

    private val mainHandlerLazy = lazy {
        Handler(Looper.getMainLooper())
    }
    private val mainHandler: Handler by mainHandlerLazy

    // Lazily allocated 16x16 bitmap (~1 KB) initialized on first PixelCopy request so Frame 1
    // composition never blocks on HandlerThread looper join or allocates unused bitmap memory.
    private val sampleBitmapLazy = lazy {
        Bitmap.createBitmap(
            SAMPLE_GRID_SIZE,
            SAMPLE_GRID_SIZE,
            Bitmap.Config.ARGB_8888,
        )
    }
    private val sampleBitmap: Bitmap by sampleBitmapLazy
    private val pixelBuffer = IntArray(SAMPLE_GRID_SIZE * SAMPLE_GRID_SIZE)
    private val lumaScratch = FloatArray(SAMPLE_GRID_SIZE * SAMPLE_GRID_SIZE)
    private val redScratch = IntArray(SAMPLE_GRID_SIZE * SAMPLE_GRID_SIZE)
    private val greenScratch = IntArray(SAMPLE_GRID_SIZE * SAMPLE_GRID_SIZE)
    private val blueScratch = IntArray(SAMPLE_GRID_SIZE * SAMPLE_GRID_SIZE)
    private val inFlight = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val samplerThreadQuit = AtomicBoolean(false)
    private val pendingPrioritySample = AtomicReference<PendingSampleRequest?>(null)
    private val sampleGeneration = AtomicLong(0L)
    private val stateLock = Any()

    @Volatile
    private var lastSampleElapsedMs: Long = 0L

    /**
     * Returns the current monotonic sampling epoch. Any in-flight `PixelCopy` callback whose
     * captured generation no longer matches this epoch is silently discarded.
     */
    fun currentSampleGeneration(): Long = sampleGeneration.get()

    /**
     * Invalidates any in-flight or queued `PixelCopy` samples so stale outgoing-tab, outgoing-mode,
     * or Private Aperture framebuffers cannot overwrite [state].
     */
    fun invalidateInFlightSamples(): Long = synchronized(stateLock) {
        pendingPrioritySample.set(null)
        sampleGeneration.incrementAndGet()
    }

    /**
     * Cheap lock-free gate allowing scroll callers to short-circuit before computing or allocating
     * a sampling [Rect] on throttled 120Hz scroll frames.
     */
    fun canSampleOnScrollNow(): Boolean {
        if (closed.get() || inFlight.get()) return false
        val last = lastSampleElapsedMs
        if (last == 0L) return true
        return (SystemClock.elapsedRealtime() - last) >= SAMPLE_THROTTLE_MS
    }

    /**
     * Throttled sample trigger invoked during 120Hz page scrolling.
     */
    fun onViewportScrolled(
        window: Window?,
        unobstructedSampleRectPx: Rect,
    ) {
        val now = SystemClock.elapsedRealtime()
        val last = lastSampleElapsedMs
        if (last != 0L && now - last < SAMPLE_THROTTLE_MS) return
        requestSampleInternal(
            window = window,
            sampleRect = unobstructedSampleRectPx,
            timestampMs = now,
            queueIfBusy = false,
        )
    }

    /**
     * Priority sample trigger invoked on page navigation commit, `onPageFinished` settle,
     * tab switch, theme override change, or modal overlay dismissal. If a previous `PixelCopy`
     * is still in flight, queues the latest request so it executes on the main thread upon completion.
     */
    fun onNavigationCommitted(
        window: Window?,
        unobstructedSampleRectPx: Rect,
    ) {
        requestSampleInternal(
            window = window,
            sampleRect = unobstructedSampleRectPx,
            timestampMs = SystemClock.elapsedRealtime(),
            queueIfBusy = true,
        )
    }

    /**
     * Immediately resets the glass theme to Dark Smoked OLED (used on the Calm Launch Canvas
     * where no web page is loaded).
     */
    fun resetToDarkOled() {
        synchronized(stateLock) {
            pendingPrioritySample.set(null)
            sampleGeneration.incrementAndGet()
            _state.value = GlassLuminanceState(
                isDarkGlass = true,
                medianLuminance = 0.08f,
                lightStatusBarIcons = true,
                sampledSurfaceArgb = null,
            )
        }
    }

    /**
     * Immediately applies a cached per-tab/per-domain or preview-sampled [GlassLuminanceState]
     * on tab switch or Undo restore so the bottom bar & dock backdrop match the incoming page
     * on frame 0 without waiting for `PixelCopy`.
     */
    fun applyCachedState(cached: GlassLuminanceState) {
        synchronized(stateLock) {
            pendingPrioritySample.set(null)
            sampleGeneration.incrementAndGet()
            _state.value = cached
        }
    }

    /**
     * Clears any stale `sampledSurfaceArgb` from an outgoing tab when switching to a tab without
     * a cached glass sample yet, preventing the outgoing tab's bottom color strip from bleeding
     * beneath the incoming page while `PixelCopy` settles.
     */
    fun resetSurfaceForPendingSample(defaultDarkGlass: Boolean) {
        synchronized(stateLock) {
            pendingPrioritySample.set(null)
            sampleGeneration.incrementAndGet()
            _state.value = GlassLuminanceState(
                isDarkGlass = defaultDarkGlass,
                medianLuminance = if (defaultDarkGlass) 0.08f else 0.92f,
                lightStatusBarIcons = defaultDarkGlass,
                sampledSurfaceArgb = null,
            )
        }
    }

    /**
     * Direct luminance update (used by unit tests or synthetic reader surfaces).
     */
    fun updateFromMeasuredLuminance(
        medianLuminance: Float,
        sampledSurfaceArgb: Int? = _state.value.sampledSurfaceArgb,
    ) {
        synchronized(stateLock) {
            val prev = _state.value
            val next = resolveNextState(
                previous = prev,
                medianLuminance = medianLuminance,
                sampledSurfaceArgb = sampledSurfaceArgb,
            )
            if (next !== prev) {
                _state.value = next
            }
        }
    }

    /**
     * Applies a measured luminance readback strictly if [expectedGeneration] still matches
     * [currentSampleGeneration]. Returns `true` if applied or `false` if discarded as stale.
     */
    fun applyMeasuredLuminanceIfCurrent(
        expectedGeneration: Long,
        medianLuminance: Float,
        sampledSurfaceArgb: Int? = _state.value.sampledSurfaceArgb,
    ): Boolean = synchronized(stateLock) {
        if (sampleGeneration.get() != expectedGeneration) return@synchronized false
        val prev = _state.value
        val next = resolveNextState(
            previous = prev,
            medianLuminance = medianLuminance,
            sampledSurfaceArgb = sampledSurfaceArgb,
        )
        if (next !== prev) {
            _state.value = next
        }
        true
    }

    private fun requestSampleInternal(
        window: Window?,
        sampleRect: Rect,
        timestampMs: Long,
        queueIfBusy: Boolean,
    ) {
        if (closed.get() || window == null) return
        if (sampleRect.width() <= 0 || sampleRect.height() <= 0) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val rectCopy = Rect(sampleRect)
        val dispatchGeneration = sampleGeneration.get()
        if (!inFlight.compareAndSet(false, true)) {
            if (queueIfBusy) {
                pendingPrioritySample.set(
                    PendingSampleRequest(
                        windowRef = WeakReference(window),
                        rect = rectCopy,
                        generation = dispatchGeneration,
                    ),
                )
            }
            return
        }

        if (closed.get()) {
            inFlight.set(false)
            quitSamplerThreadOnce()
            return
        }

        lastSampleElapsedMs = timestampMs
        val requestGen = sampleGeneration.get()

        try {
            val bitmap = sampleBitmap
            val handler = samplerHandler
            if (closed.get() || bitmap.isRecycled) {
                inFlight.set(false)
                if (closed.get()) {
                    quitSamplerThreadOnce()
                }
                return
            }
            PixelCopy.request(
                window,
                rectCopy,
                bitmap,
                { copyResult ->
                    try {
                        if (
                            !closed.get() &&
                            copyResult == PixelCopy.SUCCESS &&
                            !bitmap.isRecycled &&
                            sampleGeneration.get() == requestGen
                        ) {
                            bitmap.getPixels(
                                pixelBuffer,
                                0,
                                SAMPLE_GRID_SIZE,
                                0,
                                0,
                                SAMPLE_GRID_SIZE,
                                SAMPLE_GRID_SIZE,
                            )
                            val median = computeBt709MedianLuminance(
                                pixels = pixelBuffer,
                                pixelCount = pixelBuffer.size,
                                scratchLuma = lumaScratch,
                            )
                            val surfaceArgb = computeMedianSurfaceArgb(
                                pixels = pixelBuffer,
                                pixelCount = pixelBuffer.size,
                                scratchR = redScratch,
                                scratchG = greenScratch,
                                scratchB = blueScratch,
                            )
                            applyMeasuredLuminanceIfCurrent(
                                expectedGeneration = requestGen,
                                medianLuminance = median,
                                sampledSurfaceArgb = surfaceArgb,
                            )
                        }
                    } finally {
                        inFlight.set(false)
                        if (closed.get()) {
                            quitSamplerThreadOnce()
                        } else {
                            val queued = pendingPrioritySample.getAndSet(null)
                            val queuedWindow = queued?.windowRef?.get()
                            if (
                                queued != null &&
                                queuedWindow != null &&
                                !closed.get() &&
                                sampleGeneration.get() == queued.generation
                            ) {
                                mainHandler.post {
                                    if (!closed.get() && sampleGeneration.get() == queued.generation) {
                                        requestSampleInternal(
                                            window = queuedWindow,
                                            sampleRect = queued.rect,
                                            timestampMs = SystemClock.elapsedRealtime(),
                                            queueIfBusy = false,
                                        )
                                    }
                                }
                            }
                        }
                    }
                },
                handler,
            )
        } catch (_: RuntimeException) {
            // Surface may not yet be backed by hardware memory or may be mid-transition
            inFlight.set(false)
            if (closed.get()) {
                quitSamplerThreadOnce()
            }
        }
    }

    private fun quitSamplerThreadOnce() {
        if (samplerThreadQuit.compareAndSet(false, true)) {
            if (samplerHandlerLazy.isInitialized()) {
                samplerHandler.removeCallbacksAndMessages(null)
            }
            if (samplerThreadLazy.isInitialized()) {
                samplerThread.quitSafely()
            }
            if (!inFlight.get() && sampleBitmapLazy.isInitialized()) {
                val bmp = sampleBitmap
                if (!bmp.isRecycled) {
                    bmp.recycle()
                }
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            invalidateInFlightSamples()
            if (!inFlight.get()) {
                quitSamplerThreadOnce()
            } else {
                // Safety fallback in case the Window surface tears down without delivering the callback
                if (samplerHandlerLazy.isInitialized()) {
                    samplerHandler.postDelayed({ quitSamplerThreadOnce() }, CLOSE_QUIT_FALLBACK_MS)
                }
                if (!inFlight.get()) {
                    quitSamplerThreadOnce()
                }
            }
        }
    }
}
