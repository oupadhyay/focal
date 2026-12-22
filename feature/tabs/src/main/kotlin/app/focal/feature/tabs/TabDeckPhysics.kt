package app.focal.feature.tabs

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import app.focal.database.TabMetadataEntity
import kotlinx.coroutines.Job
import kotlin.math.absoluteValue
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal data class ActiveTabDragState(
    val tab: TabMetadataEntity,
    val hoveredSpaceId: String?,
)

internal data class TabMovedBanner(
    val spaceId: String,
    val spaceName: String,
    val ambientHex: String?,
)

internal enum class DeckDragMode {
    UNDECIDED,
    HORIZONTAL_SCRUB,
    VERTICAL_CLOSE,
}

internal class DeckInteractionState {
    var cardWidthPx: Float = 0f
    var cardHeightPx: Float = 0f
    var isGestureActive: Boolean = false
    var suppressNextCardClick: Boolean = false
    var activeDeckAnimJob: Job? = null
    var activeLiftAnimJob: Job? = null
    var pendingSwipeCloseTabId: String? = null
    var pendingSwipeCloseFlush: (() -> Unit)? = null
}

internal data class TabDeckCardVisuals(
    val translationX: Float,
    val translationY: Float,
    val scale: Float,
    val rotationY: Float,
    val veilAlpha: Float,
    val alpha: Float,
    val titleAlpha: Float,
    val zIndex: Float,
)

/**
 * Pure JVM physics & continuous depth-curve engine for the 120Hz stacked tab card deck.
 *
 * Drives multi-tab momentum flings (no 1-tab clamp), smooth C1 rubber-band edge resistance,
 * and continuous GPU-only depth transforms (`translationX/Y`, `scale`, `rotationY`, `veilAlpha`,
 * `alpha`) without triggering recompositions.
 */
internal object TabDeckPhysics {
    const val MAX_EDGE_OVERSHOOT_CARDS: Float = 0.38f
    const val MOMENTUM_PROJECTION_SEC: Float = 0.28f
    const val FLICK_VELOCITY_THRESHOLD_FOCUS_PER_SEC: Float = 0.8f
    const val SNAP_BACK_DISPLACEMENT_THRESHOLD: Float = 0.25f
    const val MAX_ROTATION_Y_DEGREES: Float = 3.5f

    fun rubberBand(overshoot: Float, maxRange: Float): Float {
        if (maxRange <= 0f || overshoot == 0f) return 0f
        val absOvershoot = overshoot.absoluteValue
        val resisted = maxRange * (1f - 1f / (1f + absOvershoot / maxRange))
        return if (overshoot > 0f) resisted else -resisted
    }

    fun resistedFocus(rawFocus: Float, maxFocus: Float, stepPx: Float): Float {
        val clampedMax = maxFocus.coerceAtLeast(0f)
        val safeStep = stepPx.coerceAtLeast(1f)
        val maxOvershootPx = safeStep * MAX_EDGE_OVERSHOOT_CARDS
        return when {
            rawFocus < 0f -> rubberBand(rawFocus * safeStep, maxOvershootPx) / safeStep
            rawFocus > clampedMax -> clampedMax + rubberBand((rawFocus - clampedMax) * safeStep, maxOvershootPx) / safeStep
            else -> rawFocus
        }
    }

    fun projectFlingTargetFocus(
        anchorFocus: Float,
        currentFocus: Float,
        velocityXpxPerSec: Float,
        stepPx: Float,
        maxFocus: Float,
    ): Int {
        val maxIndex = maxFocus.toInt().coerceAtLeast(0)
        if (maxIndex == 0) return 0

        val safeStep = stepPx.coerceAtLeast(1f)
        val anchorIndex = anchorFocus.roundToInt().coerceIn(0, maxIndex)
        val velocityFocusPerSec = -velocityXpxPerSec / safeStep
        val absVelFocus = velocityFocusPerSec.absoluteValue

        if (absVelFocus >= FLICK_VELOCITY_THRESHOLD_FOCUS_PER_SEC) {
            val projected = currentFocus + velocityFocusPerSec * MOMENTUM_PROJECTION_SEC
            val committed = if (velocityFocusPerSec > 0f) {
                val rounded = floor(projected + 0.5f).toInt()
                val minForward = floor(currentFocus).toInt() + 1
                maxOf(rounded, minForward)
            } else {
                val rounded = ceil(projected - 0.5f).toInt()
                val minBackward = ceil(currentFocus).toInt() - 1
                minOf(rounded, minBackward)
            }
            return committed.coerceIn(0, maxIndex)
        }

        val displacement = currentFocus - anchorFocus
        if (displacement.absoluteValue < SNAP_BACK_DISPLACEMENT_THRESHOLD) {
            return anchorIndex
        }

        val nearest = currentFocus.roundToInt()
        val resolved = if (nearest == anchorIndex) {
            anchorIndex + if (displacement > 0f) 1 else -1
        } else {
            nearest
        }
        return resolved.coerceIn(0, maxIndex)
    }

    fun computeCardVisuals(
        depth: Float,
        cardWidthPx: Float,
        density: Float,
    ): TabDeckCardVisuals {
        val clampedDepth = depth.coerceIn(-3.6f, 3.6f)
        val absDepth = clampedDepth.absoluteValue
        val safeWidth = cardWidthPx.coerceAtLeast(0f)
        val safeDensity = density.coerceAtLeast(0.5f)

        val translationX = if (clampedDepth == 0f || safeWidth == 0f) {
            0f
        } else {
            -safeWidth * (0.20f * clampedDepth) / (1f + 0.38f * absDepth)
        }
        val translationY = absDepth * 7f * safeDensity
        val scale = (1f / (1f + absDepth * 0.082f)).coerceIn(0.76f, 1f)
        val rotationY = if (clampedDepth == 0f) {
            0f
        } else {
            (-MAX_ROTATION_Y_DEGREES * (clampedDepth / (1f + 0.65f * absDepth)))
                .coerceIn(-MAX_ROTATION_Y_DEGREES, MAX_ROTATION_Y_DEGREES)
        }
        val veilAlpha = (absDepth * 0.24f).coerceIn(0f, 0.54f)
        val alpha = (1f - (absDepth - 2.2f).coerceAtLeast(0f)).coerceIn(0f, 1f)
        val titleAlpha = titleAlphaForDepth(clampedDepth)
        val zIndex = 100f - absDepth * 10f

        return TabDeckCardVisuals(
            translationX = translationX,
            translationY = translationY,
            scale = scale,
            rotationY = rotationY,
            veilAlpha = veilAlpha,
            alpha = alpha,
            titleAlpha = titleAlpha,
            zIndex = zIndex,
        )
    }

    fun titleAlphaForDepth(depth: Float): Float =
        (1f - depth.absoluteValue * 2.2f).coerceIn(0f, 1f)

    /**
     * Returns the deck index of the neighbor card that naturally promotes into the active front
     * slot while card [closingIndex] is being swiped upward to close, or `-1` if none exists.
     */
    fun promotedNextIndexForSwipeClose(
        closingIndex: Int,
        tabCount: Int,
    ): Int {
        if (closingIndex !in 0 until tabCount || tabCount <= 1) return -1
        return if (closingIndex == tabCount - 1) closingIndex - 1 else closingIndex + 1
    }

    /**
     * Computes the continuous GPU depth for card [pageIndex] while card [closingIndex] is swiped
     * upward with normalized progress [liftProgress] in `0f..1f`.
     *
     * Smoothly glides the exposed neighbor card from `depth = ±1f` to `0f` (full scale, zero veil,
     * full header title & `×` opacity) with zero recompositions and zero double-jump when the
     * closing card leaves the deck.
     */
    fun computeEffectiveDepthForSwipeClose(
        focus: Float,
        pageIndex: Int,
        closingIndex: Int,
        tabCount: Int,
        liftProgress: Float,
    ): Float {
        val baseDepth = focus - pageIndex
        if (closingIndex !in 0 until tabCount || tabCount <= 1 || pageIndex == closingIndex) {
            return baseDepth
        }
        val p = liftProgress.coerceIn(0f, 1f)
        if (p <= 0f) return baseDepth
        return if (closingIndex == tabCount - 1) {
            if (pageIndex < closingIndex) baseDepth - p else baseDepth
        } else {
            if (pageIndex > closingIndex) baseDepth + p else baseDepth
        }
    }
}

internal fun clipDropTargetToViewport(
    pillBoundsInRoot: Rect,
    viewportBoundsInRoot: Rect,
    minVisibleWidthPx: Float,
): Rect? {
    if (viewportBoundsInRoot.width <= 0f || viewportBoundsInRoot.height <= 0f) return null
    val left = maxOf(pillBoundsInRoot.left, viewportBoundsInRoot.left)
    val right = minOf(pillBoundsInRoot.right, viewportBoundsInRoot.right)
    val top = maxOf(pillBoundsInRoot.top, viewportBoundsInRoot.top)
    val bottom = minOf(pillBoundsInRoot.bottom, viewportBoundsInRoot.bottom)
    val visibleWidth = right - left
    if (visibleWidth < minVisibleWidthPx || bottom <= top) return null
    return Rect(left = left, top = top, right = right, bottom = bottom)
}

internal fun resolveHoveredDropSpaceId(
    pointerInRoot: Offset,
    dropTargets: Map<String, Rect>,
    validTargetIds: Set<String>,
    slopHorizontalPx: Float,
    slopVerticalPx: Float,
    maxRightPx: Float = Float.POSITIVE_INFINITY,
): String? {
    if (pointerInRoot.x > maxRightPx) return null
    var bestId: String? = null
    var bestDistX = Float.MAX_VALUE
    for (spaceId in validTargetIds) {
        val rect = dropTargets[spaceId] ?: continue
        if (rect.width <= 0f || rect.height <= 0f) continue
        val left = rect.left - slopHorizontalPx
        val right = (rect.right + slopHorizontalPx).coerceAtMost(maxRightPx)
        if (right < left) continue
        // Extend upward to top of screen so dragging near status bar over a group still hits cleanly
        val top = (rect.top - slopVerticalPx).coerceAtMost(0f)
        val bottom = rect.bottom + slopVerticalPx
        if (pointerInRoot.x in left..right && pointerInRoot.y in top..bottom) {
            val centerDistX = (pointerInRoot.x - rect.center.x).absoluteValue
            if (centerDistX < bestDistX) {
                bestDistX = centerDistX
                bestId = spaceId
            }
        }
    }
    return bestId
}

internal suspend fun PointerInputScope.detectTabLongPressDrag(
    longPressTimeoutMs: Long = 260L,
    onDragStart: (downLocalOffset: Offset) -> Unit,
    onDrag: (currentLocalOffset: Offset) -> Unit,
    onDragEnd: (finalLocalOffset: Offset) -> Unit,
    onDragCancel: () -> Unit,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val touchSlop = viewConfiguration.touchSlop
        var lastPosition = down.position

        val cancelledBeforeLongPress = withTimeoutOrNull(longPressTimeoutMs) {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                if (!change.pressed || change.isConsumed) {
                    return@withTimeoutOrNull true
                }
                if ((change.position - down.position).getDistance() > touchSlop) {
                    return@withTimeoutOrNull true
                }
                lastPosition = change.position
            }
        }
        if (cancelledBeforeLongPress != null) return@awaitEachGesture

        onDragStart(lastPosition)
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.firstOrNull { it.id == down.id }
                    ?: event.changes.firstOrNull()
                    ?: break
                lastPosition = change.position
                change.consume()
                if (!change.pressed) {
                    onDragEnd(lastPosition)
                    return@awaitEachGesture
                }
                onDrag(lastPosition)
            }
            onDragCancel()
        } catch (t: Throwable) {
            onDragCancel()
            throw t
        }
    }
}
