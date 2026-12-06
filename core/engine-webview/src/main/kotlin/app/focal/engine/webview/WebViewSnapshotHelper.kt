package app.focal.engine.webview

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.PixelCopy
import android.view.Window
import android.webkit.WebView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Off-main-thread GPU `PixelCopy` thumbnail and full-page scrolling screenshot capture helper.
 *
 * - Tab thumbnails and history previews capture directly from the compositor `Window` surface
 *   via `PixelCopy.request(...)` on a dedicated daemon [HandlerThread] (`0ms` main-thread
 *   software `webView.draw(canvas)` stall at 120Hz!), scaling to `RGB_565` off-thread on
 *   [Dispatchers.Default]. Thread-safety invariant: **no `WebView` method is ever invoked on
 *   `focal-pixelcopy`**; only thread-safe [isAlive] runs on the callback thread while [canCapture]
 *   and `onResult` always execute strictly on the main thread.
 * - Full-page screenshots stitch clean WebView-only `Canvas` tiles (with zero stamped Focal
 *   chrome, menus, or overlay pills), temporarily hiding `position: fixed`/`sticky` headers after
 *   tile 0, stopping immediately on inner-scroll containers where `webView.scrollY` stops
 *   advancing, and always restoring scroll position & CSS even on coroutine cancellation.
 * - Falls back gracefully to software `Canvas` draw when the WebView is detached or running in
 *   headless/Robolectric tests without a real hardware `Window`.
 */
internal object WebViewSnapshotHelper {

    const val THUMBNAIL_MAX_WIDTH_PX: Int = 360
    const val HISTORY_PREVIEW_MAX_WIDTH_PX: Int = 360
    private const val MAX_STITCHED_PIXELS: Long = 16_000_000L // ~64 MB peak ARGB_8888 safety cap
    private const val MAX_STITCH_TILES: Int = 18
    private const val TILE_SETTLE_DELAY_MS: Long = 90L
    private const val JS_BRIDGE_TIMEOUT_MS: Long = 1_500L

    private val pixelCopyHandler: Handler by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val thread = HandlerThread("focal-pixelcopy").apply {
            isDaemon = true
            start()
        }
        Handler(thread.looper)
    }

    private val mainHandler: Handler by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        Handler(Looper.getMainLooper())
    }

    fun findHostWindow(context: Context): Window? {
        var current: Context? = context
        var depth = 0
        while (current != null && depth < 12) {
            if (current is Activity) {
                return current.window
            }
            current = (current as? ContextWrapper)?.baseContext
            depth++
        }
        return null
    }

    /**
     * Captures a scaled thumbnail bitmap using async `PixelCopy` on the compositor surface when
     * attached to an Activity [Window], falling back cleanly to [captureSoftwareFallback].
     *
     * Must be invoked on the main thread. [isAlive] must be safe to invoke from any thread (e.g.
     * an `AtomicBoolean` check), whereas [canCapture] and [onResult] are guaranteed to execute
     * exclusively on the main thread.
     */
    fun captureViewportThumbnailAsync(
        webView: WebView,
        maxWidthPx: Int = THUMBNAIL_MAX_WIDTH_PX,
        scope: CoroutineScope,
        canCapture: () -> Boolean,
        isAlive: () -> Boolean = { true },
        onResult: (Bitmap?) -> Unit,
    ) {
        if (!isAlive() || !canCapture()) {
            onResult(null)
            return
        }
        if (!webView.isAttachedToWindow || webView.width <= 0 || webView.height <= 0) {
            onResult(null)
            return
        }
        val viewW = webView.width
        val viewH = webView.height

        val safeMaxW = maxWidthPx.coerceIn(180, THUMBNAIL_MAX_WIDTH_PX)
        val scale = (safeMaxW.toFloat() / viewW.toFloat()).coerceAtMost(1f)
        val targetW = (viewW * scale).roundToInt().coerceAtLeast(1)
        val targetH = (viewH * scale).roundToInt().coerceAtLeast(1)

        val window = findHostWindow(webView.context)
        val visibleRect = if (window != null) computeVisibleWindowRect(webView, window) else null

        if (window != null && visibleRect != null) {
            val rawBitmap = runCatching {
                Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            }.getOrNull()

            if (rawBitmap != null) {
                val requestStarted = runCatching {
                    PixelCopy.request(
                        window,
                        visibleRect,
                        rawBitmap,
                        { copyResult ->
                            // Runs on `focal-pixelcopy` HandlerThread: NEVER touch WebView methods here!
                            if (copyResult == PixelCopy.SUCCESS && isAlive()) {
                                if (!scope.isActive) {
                                    rawBitmap.recycle()
                                    mainHandler.post { onResult(null) }
                                    return@request
                                }
                                val conversionJob = scope.launch(Dispatchers.Default) {
                                    var converted: Bitmap? = null
                                    try {
                                        converted = convertToCompactRgb565(rawBitmap)
                                    } finally {
                                        if (converted == null && !rawBitmap.isRecycled) {
                                            rawBitmap.recycle()
                                        }
                                    }
                                    val compact = converted ?: return@launch
                                    if (isEffectivelyBlankBitmap(compact)) {
                                        if (!compact.isRecycled) compact.recycle()
                                        mainHandler.post { onResult(null) }
                                        return@launch
                                    }
                                    val posted = mainHandler.post {
                                        if (isAlive() && canCapture()) {
                                            onResult(compact)
                                        } else {
                                            if (!compact.isRecycled) compact.recycle()
                                            onResult(null)
                                        }
                                    }
                                    if (!posted && !compact.isRecycled) {
                                        compact.recycle()
                                    }
                                }
                                if (conversionJob.isCancelled && !rawBitmap.isRecycled) {
                                    rawBitmap.recycle()
                                }
                            } else {
                                if (!rawBitmap.isRecycled) rawBitmap.recycle()
                                mainHandler.post {
                                    onResult(
                                        if (isAlive() && canCapture()) {
                                            captureSoftwareFallback(webView, safeMaxW)
                                        } else {
                                            null
                                        },
                                    )
                                }
                            }
                        },
                        pixelCopyHandler,
                    )
                    true
                }.getOrDefault(false)

                if (requestStarted) {
                    return
                }
                rawBitmap.recycle()
            }
        }

        onResult(captureSoftwareFallback(webView, safeMaxW))
    }

    /**
     * Captures a high-resolution scrolling full-page screenshot stitched off-thread into a single
     * `ARGB_8888` [Bitmap], rendering directly from the [WebView] so browser chrome, menus, and
     * overlay pills are never stamped onto the captured page.
     *
     * Always restores the user's original scroll position and fixed-header CSS, even if cancelled.
     */
    fun captureFullPageScreenshotAsync(
        webView: WebView,
        maxHeightPx: Int,
        scope: CoroutineScope,
        canCapture: () -> Boolean,
        isAlive: () -> Boolean = { true },
        onResult: (Bitmap?) -> Unit,
    ) {
        scope.launch(Dispatchers.Main.immediate) {
            if (!isAlive() || !canCapture()) {
                onResult(null)
                return@launch
            }
            val viewW = webView.width
            val viewH = webView.height
            if (viewW <= 0 || viewH <= 0) {
                onResult(null)
                return@launch
            }

            val savedScrollX = webView.scrollX
            val savedScrollY = webView.scrollY
            val metrics = withTimeoutOrNull(JS_BRIDGE_TIMEOUT_MS) { queryScrollMetrics(webView) }
            val effectiveContentH = metrics?.totalHeightPx?.coerceAtLeast(viewH) ?: viewH

            // Cap output dimensions to protect against OOM on infinite-scroll feeds
            val clampedMaxH = maxHeightPx.coerceIn(viewH, 14_000)
            val widthBudgetScale = if (viewW > 1080) 1080f / viewW.toFloat() else 1f
            val baseOutW = (viewW * widthBudgetScale).roundToInt().coerceAtLeast(1)
            val pixelCapMaxH = (MAX_STITCHED_PIXELS / baseOutW.toLong()).toInt().coerceAtLeast(viewH)
            val desiredTotalSrcH = minOf(effectiveContentH, clampedMaxH)
            val desiredOutH = minOf((desiredTotalSrcH * widthBudgetScale).roundToInt(), pixelCapMaxH)
                .coerceAtLeast(1)
            val finalSrcH = minOf(
                desiredTotalSrcH,
                ceil(desiredOutH / widthBudgetScale).toInt().coerceAtLeast(viewH),
            )

            // Single-screen fast path: zero scroll flicker and zero stamped window chrome
            if (finalSrcH <= (viewH * 1.06f).roundToInt()) {
                val single = captureCleanWebViewTile(webView, widthBudgetScale)
                onResult(single)
                return@launch
            }

            val tiles = mutableListOf<Bitmap>()
            var unfixInjected = false
            try {
                var currentY = 0
                var prevActualScrollY = -1
                var tileCount = 0
                while (currentY < finalSrcH && tileCount < MAX_STITCH_TILES && isAlive() && canCapture()) {
                    val maxScrollY = (effectiveContentH - viewH).coerceAtLeast(0)
                    val targetScrollY = currentY.coerceAtMost(maxScrollY)

                    if (tileCount == 1 && !unfixInjected) {
                        unfixInjected = true
                        withTimeoutOrNull(JS_BRIDGE_TIMEOUT_MS) {
                            evaluateJsQuiet(webView, UNFIX_STICKY_HEADERS_JS)
                        }
                    }

                    webView.scrollTo(savedScrollX, targetScrollY)
                    delay(TILE_SETTLE_DELAY_MS)
                    if (!isAlive() || !canCapture()) break

                    val actualScrollY = webView.scrollY
                    if (tileCount > 0 && actualScrollY <= prevActualScrollY) {
                        // Inner-scroll SPA or zoomed page cannot scroll WebView further: avoid duplicate tiles
                        break
                    }
                    prevActualScrollY = actualScrollY

                    val tileBmp = captureCleanWebViewTile(webView, widthBudgetScale) ?: break
                    val overlapSrcY = (currentY - actualScrollY).coerceIn(0, (viewH - 1).coerceAtLeast(0))
                    val remainingSrcH = (finalSrcH - currentY).coerceAtLeast(1)
                    val sliceSrcH = minOf(viewH - overlapSrcY, remainingSrcH)

                    val cropped = if (overlapSrcY > 0 || sliceSrcH < viewH) {
                        val cropTop = (overlapSrcY * widthBudgetScale).roundToInt()
                            .coerceIn(0, (tileBmp.height - 1).coerceAtLeast(0))
                        val cropH = (sliceSrcH * widthBudgetScale).roundToInt()
                            .coerceIn(1, (tileBmp.height - cropTop).coerceAtLeast(1))
                        val sliced = Bitmap.createBitmap(tileBmp, 0, cropTop, tileBmp.width, cropH)
                        if (sliced !== tileBmp) tileBmp.recycle()
                        sliced
                    } else {
                        tileBmp
                    }

                    tiles += cropped
                    currentY = actualScrollY + viewH
                    tileCount++
                    if (actualScrollY >= maxScrollY || currentY >= finalSrcH) break
                }

                if (tiles.isEmpty()) {
                    onResult(null)
                    return@launch
                }

                val stitched = withContext(Dispatchers.Default) {
                    val outW = tiles.first().width
                    val totalH = tiles.sumOf { it.height }.coerceAtLeast(1)
                    val result = Bitmap.createBitmap(outW, totalH, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(result)
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                    var drawY = 0f
                    for (tile in tiles) {
                        canvas.drawBitmap(tile, 0f, drawY, paint)
                        drawY += tile.height
                        tile.recycle()
                    }
                    result
                }
                tiles.clear()
                onResult(stitched)
            } catch (ce: CancellationException) {
                tiles.forEach { runCatching { if (!it.isRecycled) it.recycle() } }
                tiles.clear()
                throw ce
            } catch (_: Throwable) {
                tiles.forEach { runCatching { if (!it.isRecycled) it.recycle() } }
                tiles.clear()
                onResult(null)
            } finally {
                // Non-suspending cleanup guarantees sticky headers & scroll position always restore even on cancel
                if (unfixInjected && isAlive()) {
                    runCatching { webView.evaluateJavascript(RESTORE_STICKY_HEADERS_JS, null) }
                }
                if (isAlive()) {
                    runCatching { webView.scrollTo(savedScrollX, savedScrollY) }
                }
            }
        }
    }

    /**
     * Renders only the [WebView] content (excluding Activity overlays, floating bottom bar, and
     * banners) at full target width into an `ARGB_8888` tile bitmap.
     */
    private fun captureCleanWebViewTile(
        webView: WebView,
        scale: Float,
    ): Bitmap? {
        val viewW = webView.width
        val viewH = webView.height
        if (viewW <= 0 || viewH <= 0) return null
        val targetW = (viewW * scale).roundToInt().coerceAtLeast(1)
        val targetH = (viewH * scale).roundToInt().coerceAtLeast(1)
        return runCatching {
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.scale(scale, scale)
            canvas.translate(-webView.scrollX.toFloat(), -webView.scrollY.toFloat())
            webView.draw(canvas)
            bmp
        }.getOrNull()
    }

    private data class PageScrollMetrics(
        val totalHeightPx: Int,
    )

    private suspend fun queryScrollMetrics(webView: WebView): PageScrollMetrics? =
        suspendCancellableCoroutine { cont ->
            val script = """
                (function() {
                  var dpr = window.devicePixelRatio || 1;
                  var vvScale = (window.visualViewport && window.visualViewport.scale) ? window.visualViewport.scale : 1;
                  var docH = Math.max(
                    document.documentElement ? document.documentElement.scrollHeight : 0,
                    document.body ? document.body.scrollHeight : 0
                  );
                  return Math.round(docH * dpr * vvScale);
                })();
            """.trimIndent()
            runCatching {
                webView.evaluateJavascript(script) { raw ->
                    val parsed = raw?.trim()?.trim('"')?.toDoubleOrNull()?.roundToInt()
                    if (cont.isActive) {
                        cont.resume(parsed?.takeIf { it > 0 }?.let(::PageScrollMetrics))
                    }
                }
            }.onFailure {
                if (cont.isActive) cont.resume(null)
            }
        }

    private suspend fun evaluateJsQuiet(webView: WebView, script: String) {
        suspendCancellableCoroutine<Unit> { cont ->
            runCatching {
                webView.evaluateJavascript(script) {
                    if (cont.isActive) cont.resume(Unit)
                }
            }.onFailure {
                if (cont.isActive) cont.resume(Unit)
            }
        }
    }

    private fun computeVisibleWindowRect(webView: WebView, window: Window): Rect? {
        if (!webView.isAttachedToWindow || !webView.isLaidOut) return null
        val decor = window.decorView
        val decorW = decor.width
        val decorH = decor.height
        if (decorW <= 0 || decorH <= 0) return null

        val loc = IntArray(2)
        webView.getLocationInWindow(loc)
        val left = loc[0].coerceIn(0, decorW)
        val top = loc[1].coerceIn(0, decorH)
        val right = (loc[0] + webView.width).coerceIn(0, decorW)
        val bottom = (loc[1] + webView.height).coerceIn(0, decorH)
        if (right <= left || bottom <= top) return null
        return Rect(left, top, right, bottom)
    }

    private fun convertToCompactRgb565(source: Bitmap): Bitmap {
        return try {
            val rgb565 = source.copy(Bitmap.Config.RGB_565, false)
            if (rgb565 != null) {
                source.recycle()
                rgb565
            } else {
                source
            }
        } catch (_: Throwable) {
            source
        }
    }

    private const val MIN_BLANK_CHECK_DIM_PX = 32
    private const val BLANK_CHANNEL_TOLERANCE = 10

    /**
     * Returns `true` when an interior 10x16 sample grid across [bitmap] is effectively a flat solid
     * color (such as an unpainted dark-grey WebView canvas captured before first paint).
     */
    internal fun isEffectivelyBlankBitmap(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled) return true
        val w = bitmap.width
        val h = bitmap.height
        if (w < MIN_BLANK_CHECK_DIM_PX || h < MIN_BLANK_CHECK_DIM_PX) return false
        val startX = (w * 0.08f).toInt().coerceIn(0, w - 1)
        val endX = (w * 0.92f).toInt().coerceIn(startX, w - 1)
        val startY = (h * 0.08f).toInt().coerceIn(0, h - 1)
        val endY = (h * 0.92f).toInt().coerceIn(startY, h - 1)
        val cols = 10
        val rows = 16
        var minR = 255
        var maxR = 0
        var minG = 255
        var maxG = 0
        var minB = 255
        var maxB = 0
        for (row in 0 until rows) {
            val y = if (rows == 1) startY else startY + (endY - startY) * row / (rows - 1)
            for (col in 0 until cols) {
                val x = if (cols == 1) startX else startX + (endX - startX) * col / (cols - 1)
                val px = bitmap.getPixel(x, y)
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                if (r < minR) minR = r
                if (r > maxR) maxR = r
                if (g < minG) minG = g
                if (g > maxG) maxG = g
                if (b < minB) minB = b
                if (b > maxB) maxB = b
                if (
                    (maxR - minR) > BLANK_CHANNEL_TOLERANCE ||
                    (maxG - minG) > BLANK_CHANNEL_TOLERANCE ||
                    (maxB - minB) > BLANK_CHANNEL_TOLERANCE
                ) {
                    return false
                }
            }
        }
        return true
    }

    fun captureSoftwareFallback(
        webView: WebView,
        maxWidthPx: Int = THUMBNAIL_MAX_WIDTH_PX,
        config: Bitmap.Config = Bitmap.Config.RGB_565,
    ): Bitmap? {
        if (!webView.isAttachedToWindow || webView.width <= 0 || webView.height <= 0) return null
        val viewW = webView.width
        val viewH = webView.height
        return runCatching {
            val safeMaxW = maxWidthPx.coerceIn(180, THUMBNAIL_MAX_WIDTH_PX)
            val scale = (safeMaxW.toFloat() / viewW.toFloat()).coerceAtMost(1f)
            val targetW = (viewW * scale).toInt().coerceAtLeast(1)
            val targetH = (viewH * scale).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(targetW, targetH, config)
            val canvas = Canvas(bmp)
            canvas.scale(scale, scale)
            canvas.translate(-webView.scrollX.toFloat(), -webView.scrollY.toFloat())
            webView.draw(canvas)
            if (isEffectivelyBlankBitmap(bmp)) {
                bmp.recycle()
                null
            } else {
                bmp
            }
        }.getOrNull()
    }

    private const val UNFIX_STICKY_HEADERS_JS = """
        (function() {
          try {
            var style = document.getElementById('__focal_shot_unfix');
            if (!style) {
              style = document.createElement('style');
              style.id = '__focal_shot_unfix';
              style.textContent = '*[data-focal-shot-hide="1"] { visibility: hidden !important; }';
              (document.head || document.documentElement).appendChild(style);
            }
            var all = document.querySelectorAll('header, nav, [style*="fixed"], [style*="sticky"], body > div, body > aside');
            for (var i = 0; i < all.length && i < 400; i++) {
              var cs = window.getComputedStyle(all[i]);
              if (cs && (cs.position === 'fixed' || cs.position === 'sticky')) {
                all[i].setAttribute('data-focal-shot-hide', '1');
              }
            }
          } catch (_) {}
        })();
    """

    private const val RESTORE_STICKY_HEADERS_JS = """
        (function() {
          try {
            var hidden = document.querySelectorAll('[data-focal-shot-hide="1"]');
            for (var i = 0; i < hidden.length; i++) {
              hidden[i].removeAttribute('data-focal-shot-hide');
            }
            var style = document.getElementById('__focal_shot_unfix');
            if (style && style.parentNode) style.parentNode.removeChild(style);
          } catch (_) {}
        })();
    """
}
