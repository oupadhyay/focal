package app.focal

import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowLayoutInfo
import kotlinx.coroutines.delay

/**
 * Pure-value representation of Focal's adaptive window class & foldable posture derived from
 * viewport dimensions and Jetpack WindowManager [FoldingFeature] geometry.
 *
 * - Phones (`< 600.dp` width): [showAdaptiveSidebar] is `false`, keeping Focal's bottom-bar
 *   one-handed phone ergonomics untouched.
 * - Unfolded foldables & tablets (`>= 600.dp` width): [showAdaptiveSidebar] is `true`, exposing
 *   a collapsible Smoked Glass left Space/Tab sidebar that automatically aligns cleanly to any
 *   vertical separating/book-posture hinge crease.
 */
@Immutable
data class FocalWindowPosture(
    val windowWidthDp: Float,
    val windowHeightDp: Float,
    val showAdaptiveSidebar: Boolean,
    val expandedSidebarWidthDp: Float,
    val collapsedSidebarWidthDp: Float = COLLAPSED_SIDEBAR_WIDTH_DP,
    val hingeGapDp: Float = 0f,
    val isBookPosture: Boolean = false,
    val isTabletopPosture: Boolean = false,
    val tabletopFoldTopDp: Float = 0f,
) {
    companion object {
        const val EXPANDED_WIDTH_BREAKPOINT_DP: Float = 600f
        const val DEFAULT_SIDEBAR_WIDTH_DP: Float = 264f
        const val COLLAPSED_SIDEBAR_WIDTH_DP: Float = 56f
        const val MIN_BOOK_SIDEBAR_WIDTH_DP: Float = 220f
        const val MAX_BOOK_SIDEBAR_WIDTH_DP: Float = 320f

        fun compute(
            windowWidthDp: Float,
            windowHeightDp: Float,
            hasFoldingFeature: Boolean = false,
            foldIsVertical: Boolean = false,
            foldIsSeparating: Boolean = false,
            foldIsHalfOpened: Boolean = false,
            foldLeftDp: Float = 0f,
            foldRightDp: Float = 0f,
            foldTopDp: Float = 0f,
        ): FocalWindowPosture {
            val isExpanded = windowWidthDp >= EXPANDED_WIDTH_BREAKPOINT_DP
            val isBook = isExpanded && hasFoldingFeature && foldIsVertical &&
                (foldIsSeparating || foldIsHalfOpened)
            val isTabletop = hasFoldingFeature && !foldIsVertical && foldIsHalfOpened && foldTopDp > 0f

            val rawHingeGap = if (isBook) (foldRightDp - foldLeftDp).coerceAtLeast(0f) else 0f
            val sidebarWidth = if (isBook && foldLeftDp >= MIN_BOOK_SIDEBAR_WIDTH_DP) {
                foldLeftDp.coerceIn(MIN_BOOK_SIDEBAR_WIDTH_DP, MAX_BOOK_SIDEBAR_WIDTH_DP)
            } else {
                DEFAULT_SIDEBAR_WIDTH_DP
            }

            return FocalWindowPosture(
                windowWidthDp = windowWidthDp,
                windowHeightDp = windowHeightDp,
                showAdaptiveSidebar = isExpanded,
                expandedSidebarWidthDp = sidebarWidth,
                collapsedSidebarWidthDp = COLLAPSED_SIDEBAR_WIDTH_DP,
                hingeGapDp = rawHingeGap,
                isBookPosture = isBook,
                isTabletopPosture = isTabletop,
                tabletopFoldTopDp = if (isTabletop) foldTopDp else 0f,
            )
        }
    }
}

@Composable
internal fun rememberFocalWindowPosture(
    activity: Activity?,
    windowWidthDp: Float,
    windowHeightDp: Float,
): FocalWindowPosture {
    val density = LocalDensity.current.density.coerceAtLeast(1f)
    var layoutInfo by remember { mutableStateOf<WindowLayoutInfo?>(null) }

    LaunchedEffect(activity) {
        if (activity == null) return@LaunchedEffect
        delay(250L)
        runCatching {
            WindowInfoTracker.getOrCreate(activity)
                .windowLayoutInfo(activity)
                .collect { info -> layoutInfo = info }
        }
    }

    return remember(windowWidthDp, windowHeightDp, layoutInfo, density) {
        val fold = layoutInfo?.displayFeatures
            ?.filterIsInstance<FoldingFeature>()
            ?.firstOrNull()
        if (fold == null) {
            FocalWindowPosture.compute(
                windowWidthDp = windowWidthDp,
                windowHeightDp = windowHeightDp,
            )
        } else {
            FocalWindowPosture.compute(
                windowWidthDp = windowWidthDp,
                windowHeightDp = windowHeightDp,
                hasFoldingFeature = true,
                foldIsVertical = fold.orientation == FoldingFeature.Orientation.VERTICAL,
                foldIsSeparating = fold.isSeparating,
                foldIsHalfOpened = fold.state == FoldingFeature.State.HALF_OPENED,
                foldLeftDp = fold.bounds.left / density,
                foldRightDp = fold.bounds.right / density,
                foldTopDp = fold.bounds.top / density,
            )
        }
    }
}
