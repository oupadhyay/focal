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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Off-main-thread GPU `PixelCopy` thumbnail and full-page scrolling screenshot capture helper.
 *
 * - Tab thumbnails and history previews capture directly from the compositor `Window` surface
 *   via `PixelCopy.request(...)` on a dedicated daemon [HandlerThread] (`0ms` main-thread
 *   software `webView.draw(canvas)` stall at 120Hz!), scaling to `RGB_565` off-thread on
 *   [Dispatchers.Default].
 * - Full-page screenshots stitch viewport tiles asynchronously while temporarily un-fixing
 *   `position: fixed`/`sticky` chrome after tile 0, always restoring scroll position and CSS.
 * - Falls back gracefully to software `Canvas` draw when the WebView is detached or running in
 *   headless/Robolectric tests without a real hardware `Window`.
 */
internal object WebViewSnapshotHelper {

    private const val MAX_STITCHED_PIXELS: Long = 16_000_000L // ~64 MB peak ARGB_8888 safety cap
    private const val MAX_STITCH_TILES: Int = 18
    private const val TILE_SETTLE_DELAY_MS: Long = 90L

    private val pixelCopyHandler: Handler by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val thread = HandlerThread("focal-pixelcopy").apply {
            isDaemon = true
            start()
        }
        Handler(thread.looper)
    }

    private val mainHandler = Handler(Looper.getMainLooper())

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
     */
    fun captureViewportThumbnailAsync(
        webView: WebView,
        maxWidthPx: Int,
        scope: CoroutineScope,
        canCapture: () -> Boolean,
        onResult: (Bitmap?) -> Unit,
    ) {
        if (!canCapture()) {
            onResult(null)
            return
        }
        val viewW = webView.width
        val viewH = webView.height
        if (viewW <= 0 || viewH <= 0) {
            onResult(null)
            return
        }

        val safeMaxW = maxWidthPx.coerceIn(180, 1080)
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
                            if (copyResult == PixelCopy.SUCCESS && canCapture()) {
                                scope.launch(Dispatchers.Default) {
                                    val compact = convertToCompactRgb565(rawBitmap)
                                    mainHandler.post { onResult(compact) }
                                }
                            } else {
                                rawBitmap.recycle()
                                mainHandler.post {
                                    onResult(
                                        if (canCapture()) captureSoftwareFallback(webView, safeMaxW) else null,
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
     * `ARGB_8888` [Bitmap], always restoring the user's original scroll position and fixed-header CSS.
     */
    fun captureFullPageScreenshotAsync(
        webView: WebView,
        maxHeightPx: Int,
        scope: CoroutineScope,
        canCapture: () -> Boolean,
        onResult: (Bitmap?) -> Unit,
    ) {
        scope.launch(Dispatchers.Main.immediate) {
            if (!canCapture()) {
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
            val metrics = queryScrollMetrics(webView)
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

            // Single-screen fast path: zero scroll flicker!
            if (finalSrcH <= (viewH * 1.06f).roundToInt()) {
                val single = captureSingleHighResTile(webView, widthBudgetScale)
                onResult(single)
                return@launch
            }

            val tiles = mutableListOf<Pair<Int, Bitmap>>()
            var unfixInjected = false
            try {
                var currentY = 0
                var tileCount = 0
                while (currentY < finalSrcH && tileCount < MAX_STITCH_TILES && canCapture()) {
                    val maxScrollY = (effectiveContentH - viewH).coerceAtLeast(0)
                    val targetScrollY = currentY.coerceAtMost(maxScrollY)

                    if (tileCount == 1 && !unfixInjected) {
                        unfixInjected = true
                        evaluateJsQuiet(webView, UNFIX_STICKY_HEADERS_JS)
                    }

                    webView.scrollTo(savedScrollX, targetScrollY)
                    delay(TILE_SETTLE_DELAY_MS)
                    if (!canCapture()) break

                    val tileBmp = captureSingleHighResTile(webView, widthBudgetScale) ?: break
                    val overlapSrcY = (currentY - targetScrollY).coerceAtLeast(0)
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

                    tiles += (currentY to cropped)
                    currentY += sliceSrcH
                    tileCount++
                    if (targetScrollY >= maxScrollY && currentY >= finalSrcH) break
                }

                if (tiles.isEmpty()) {
                    onResult(null)
                    return@launch
                }

                val stitched = withContext(Dispatchers.Default) {
                    val outW = tiles.first().second.width
                    val totalH = tiles.sumOf { it.second.height }.coerceAtLeast(1)
                    val result = Bitmap.createBitmap(outW, totalH, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(result)
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                    var drawY = 0f
                    for ((_, tile) in tiles) {
                        canvas.drawBitmap(tile, 0f, drawY, paint)
                        drawY += tile.height
                        tile.recycle()
                    }
                    result
                }
                tiles.clear()
                onResult(stitched)
            } catch (_: Throwable) {
                tiles.forEach { runCatching { it.second.recycle() } }
                tiles.clear()
                onResult(null)
            } finally {
                if (unfixInjected) {
                    evaluateJsQuiet(webView, RESTORE_STICKY_HEADERS_JS)
                }
                runCatching { webView.scrollTo(savedScrollX, savedScrollY) }
            }
        }
    }

    private suspend fun captureSingleHighResTile(
        webView: WebView,
        scale: Float,
    ): Bitmap? {
        val viewW = webView.width
        val viewH = webView.height
        if (viewW <= 0 || viewH <= 0) return null
        val targetW = (viewW * scale).roundToInt().coerceAtLeast(1)
        val targetH = (viewH * scale).roundToInt().coerceAtLeast(1)

        val window = findHostWindow(webView.context)
        val visibleRect = if (window != null) computeVisibleWindowRect(webView, window) else null
        if (window != null && visibleRect != null) {
            val copied = suspendCancellableCoroutine<Bitmap?> { cont ->
                val bmp = runCatching {
                    Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                }.getOrNull()
                if (bmp == null) {
                    cont.resume(null)
                    return@suspendCancellableCoroutine
                }
                val started = runCatching {
                    PixelCopy.request(
                        window,
                        visibleRect,
                        bmp,
                        { code ->
                            if (code == PixelCopy.SUCCESS) {
                                if (cont.isActive) cont.resume(bmp) else bmp.recycle()
                            } else {
                                bmp.recycle()
                                if (cont.isActive) cont.resume(null)
                            }
                        },
                        pixelCopyHandler,
                    )
                    true
                }.getOrDefault(false)
                if (!started) {
                    bmp.recycle()
                    if (cont.isActive) cont.resume(null)
                }
            }
            if (copied != null) return copied
        }

        return captureSoftwareFallback(webView, maxWidthPx = targetW, config = Bitmap.Config.ARGB_8888)
    }

    private data class PageScrollMetrics(
        val totalHeightPx: Int,
    )

    private suspend fun queryScrollMetrics(webView: WebView): PageScrollMetrics? =
        suspendCancellableCoroutine { cont ->
            val script = """
                (function() {
                  var dpr = window.devicePixelRatio || 1;
                  var docH = Math.max(
                    document.documentElement ? document.documentElement.scrollHeight : 0,
                    document.body ? document.body.scrollHeight : 0
                  );
                  return Math.round(docH * dpr);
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

    fun captureSoftwareFallback(
        webView: WebView,
        maxWidthPx: Int,
        config: Bitmap.Config = Bitmap.Config.RGB_565,
    ): Bitmap? {
        val viewW = webView.width
        val viewH = webView.height
        if (viewW <= 0 || viewH <= 0) return null
        return runCatching {
            val safeMaxW = maxWidthPx.coerceIn(180, 1080)
            val scale = (safeMaxW.toFloat() / viewW.toFloat()).coerceAtMost(1f)
            val targetW = (viewW * scale).toInt().coerceAtLeast(1)
            val targetH = (viewH * scale).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(targetW, targetH, config)
            val canvas = Canvas(bmp)
            canvas.scale(scale, scale)
            canvas.translate(-webView.scrollX.toFloat(), -webView.scrollY.toFloat())
            webView.draw(canvas)
            bmp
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
