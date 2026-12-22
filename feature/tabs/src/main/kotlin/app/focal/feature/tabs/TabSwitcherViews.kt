package app.focal.feature.tabs

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.focal.database.TabMetadataEntity
import app.focal.design.FocalGlyphs
import app.focal.design.FocalMotion
import app.focal.design.FocalTheme
import app.focal.design.SiteFavicon
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.absoluteValue
import kotlin.math.sign

/**
 * Single-pill mutual exclusion state for Concept 2's pinned right-hand header controls.
 */
internal enum class ExpandedHeaderPill {
    NONE,
    VIEW,
    AUTO_TIDY,
    CLOSE_ALL_PRIVATE,
}

/**
 * Compact `32.dp` animated icon pill for Concept 2's Tab Switcher header.
 *
 * Rests as a crisp `32.dp` icon circle; tapping toggles immediately and expands horizontally via
 * [FocalMotion.smartPillSpring] to flash [expandedLabel], then smoothly collapses back while the
 * scrollable Space strip reclaims width.
 */
@Composable
internal fun ExpandableHeaderPill(
    icon: ImageVector,
    iconKey: Any,
    expanded: Boolean,
    expandedLabel: String,
    backgroundColor: Color,
    borderColor: Color,
    contentColor: Color,
    contentDescriptionText: String,
    role: Role = Role.Button,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val typography = FocalTheme.typography
    val animatedBg by animateColorAsState(
        targetValue = backgroundColor,
        animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
        label = "HeaderPillBg",
    )
    val animatedBorder by animateColorAsState(
        targetValue = borderColor,
        animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
        label = "HeaderPillBorder",
    )
    val animatedContent by animateColorAsState(
        targetValue = contentColor,
        animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
        label = "HeaderPillContent",
    )
    val horizontalPad by animateDpAsState(
        targetValue = if (expanded) 10.dp else 0.dp,
        animationSpec = FocalMotion.smartPillSpring(),
        label = "HeaderPillPad",
    )

    Row(
        modifier = modifier
            .height(32.dp)
            .defaultMinSize(minWidth = 32.dp)
            .clip(CircleShape)
            .background(animatedBg)
            .then(
                if (animatedBorder.alpha > 0.005f) {
                    Modifier.border(1.dp, animatedBorder, CircleShape)
                } else {
                    Modifier
                },
            )
            .semantics {
                contentDescription = contentDescriptionText
            }
            .clickable(enabled = enabled, role = role, onClick = onClick)
            .animateContentSize(animationSpec = FocalMotion.smartPillSpring())
            .padding(horizontal = horizontalPad),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        AnimatedContent(
            targetState = iconKey to icon,
            transitionSpec = {
                fadeIn(animationSpec = tween(150)) togetherWith fadeOut(animationSpec = tween(110))
            },
            label = "HeaderPillIconCrossfade",
        ) { (_, targetIcon) ->
            Icon(
                imageVector = targetIcon,
                contentDescription = null,
                tint = animatedContent,
                modifier = Modifier.size(14.dp),
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandHorizontally(
                animationSpec = FocalMotion.smartPillSpring(),
                expandFrom = Alignment.Start,
            ) + fadeIn(animationSpec = tween(150)),
            exit = shrinkHorizontally(
                animationSpec = FocalMotion.smartPillSpring(),
                shrinkTowards = Alignment.Start,
            ) + fadeOut(animationSpec = tween(110)),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.width(5.dp))
                Text(
                    text = expandedLabel,
                    style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                    color = animatedContent,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

/**
 * 2-column Grid Tab Switcher view with live preview thumbnails, active selection border, `×` close,
 * horizontal swipe-to-close, and long-press drag-to-Space parity.
 */
@Composable
internal fun TabSwitcherGridView(
    tabs: ImmutableList<TabMetadataEntity>,
    selectedTabId: String?,
    tabPreviews: ImmutableMap<String, Bitmap>,
    cardGlassTint: State<Color>,
    effectiveNowEpochMs: Long,
    isPrivateAperture: Boolean,
    autoTidyEnabled: Boolean,
    canDragBetweenGroups: Boolean,
    draggingTabId: String?,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onLongPressDragStart: (TabMetadataEntity, Offset) -> Unit,
    onLongPressDrag: (Offset) -> Unit,
    onLongPressDragEnd: (TabMetadataEntity, Offset?) -> Unit,
    onLongPressDragCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = modifier
            .fillMaxSize()
            .testTag("tab_switcher_grid_view"),
        userScrollEnabled = draggingTabId == null,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        items(
            items = tabs,
            key = { it.id },
        ) { tab ->
            SwipeAndDragTabItem(
                tab = tab,
                canDragBetweenGroups = canDragBetweenGroups,
                isAnyTabDragging = draggingTabId != null,
                isThisTabBeingDragged = draggingTabId == tab.id,
                onSwipeClose = { onCloseTab(tab.id) },
                onLongPressDragStart = { rootPos -> onLongPressDragStart(tab, rootPos) },
                onLongPressDrag = onLongPressDrag,
                onLongPressDragEnd = { rootPos -> onLongPressDragEnd(tab, rootPos) },
                onLongPressDragCancel = onLongPressDragCancel,
                modifier = Modifier.animateItem(),
            ) {
                TabGridCard(
                    tab = tab,
                    isSelectedTab = tab.id == selectedTabId,
                    isPrivateAperture = isPrivateAperture,
                    autoTidyEnabled = autoTidyEnabled,
                    previewBitmap = tabPreviews[tab.id],
                    cardGlassTint = cardGlassTint,
                    effectiveNowEpochMs = effectiveNowEpochMs,
                    onTapCard = { onSelectTab(tab.id) },
                    onCloseTab = { onCloseTab(tab.id) },
                )
            }
        }
    }
}

@Composable
private fun TabGridCard(
    tab: TabMetadataEntity,
    isSelectedTab: Boolean,
    isPrivateAperture: Boolean,
    autoTidyEnabled: Boolean,
    previewBitmap: Bitmap?,
    cardGlassTint: State<Color>,
    effectiveNowEpochMs: Long,
    onTapCard: () -> Unit,
    onCloseTab: () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val haptics = LocalHapticFeedback.current
    val cardShape = remember { RoundedCornerShape(16.dp) }
    val displayTitle = tab.title.ifBlank { tab.domain.ifBlank { tab.url } }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // Compact header: favicon + 1-line title + × close
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SiteFavicon(
                urlOrDomain = tab.url.ifBlank { tab.domain },
                allowNetworkFetch = !isPrivateAperture,
                size = 16.dp,
                cornerRadius = 4.dp,
                isPrivate = isPrivateAperture,
            )
            Text(
                text = displayTitle,
                style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                color = colors.inkPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(colors.surfacePillSubtle)
                    .testTag("tab_grid_close_${tab.id}")
                    .clickable(role = Role.Button) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onCloseTab()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = FocalGlyphs.Close,
                    contentDescription = "Close $displayTitle",
                    tint = colors.inkSecondary,
                    modifier = Modifier.size(11.dp),
                )
            }
        }

        // Rounded 168.dp preview body
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(168.dp)
                .clip(cardShape)
                .background(cardGlassTint.value)
                .border(
                    width = if (isSelectedTab) 1.5.dp else 0.75.dp,
                    color = if (isSelectedTab) colors.inkPrimary else colors.borderSpecular,
                    shape = cardShape,
                )
                .testTag("tab_grid_card_${tab.id}")
                .semantics { selected = isSelectedTab }
                .clickable(onClick = onTapCard),
        ) {
            if (previewBitmap != null && !previewBitmap.isRecycled) {
                val imageBitmap = remember(previewBitmap) { previewBitmap.asImageBitmap() }
                Image(
                    bitmap = imageBitmap,
                    contentDescription = displayTitle,
                    contentScale = ContentScale.Crop,
                    alignment = Alignment.TopCenter,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                CompactOpticalFallbackTabCard(
                    tab = tab,
                    nowEpochMs = effectiveNowEpochMs,
                    isPrivate = isPrivateAperture,
                    autoTidyEnabled = autoTidyEnabled,
                )
            }
        }
    }
}

@Composable
private fun CompactOpticalFallbackTabCard(
    tab: TabMetadataEntity,
    nowEpochMs: Long,
    isPrivate: Boolean,
    autoTidyEnabled: Boolean,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.SpaceBetween,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(2.dp))
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.surfacePillSubtle),
                contentAlignment = Alignment.Center,
            ) {
                SiteFavicon(
                    urlOrDomain = tab.url.ifBlank { tab.domain },
                    allowNetworkFetch = !isPrivate,
                    size = 20.dp,
                    cornerRadius = 5.dp,
                    isPrivate = isPrivate,
                )
            }
            Text(
                text = tab.title.ifBlank { tab.domain.ifBlank { tab.url } },
                style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                color = colors.inkPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            Text(
                text = tab.domain.ifBlank { tab.url },
                style = typography.captionMetadata,
                color = colors.inkFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TabTtlOrDraftBadge(
                tab = tab,
                nowEpochMs = nowEpochMs,
                isPrivate = isPrivate,
                autoTidyEnabled = autoTidyEnabled,
            )
        }
    }
}

/**
 * Compact List Tab Switcher view with mini thumbnails + overlaid favicon badges, title/domain,
 * Draft/Kept indicator, `×` close, horizontal swipe-to-close, and long-press drag-to-Space parity.
 */
@Composable
internal fun TabSwitcherListView(
    tabs: ImmutableList<TabMetadataEntity>,
    selectedTabId: String?,
    tabPreviews: ImmutableMap<String, Bitmap>,
    cardGlassTint: State<Color>,
    effectiveNowEpochMs: Long,
    isPrivateAperture: Boolean,
    autoTidyEnabled: Boolean,
    canDragBetweenGroups: Boolean,
    draggingTabId: String?,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onLongPressDragStart: (TabMetadataEntity, Offset) -> Unit,
    onLongPressDrag: (Offset) -> Unit,
    onLongPressDragEnd: (TabMetadataEntity, Offset?) -> Unit,
    onLongPressDragCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("tab_switcher_list_view"),
        userScrollEnabled = draggingTabId == null,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(
            items = tabs,
            key = { it.id },
        ) { tab ->
            SwipeAndDragTabItem(
                tab = tab,
                canDragBetweenGroups = canDragBetweenGroups,
                isAnyTabDragging = draggingTabId != null,
                isThisTabBeingDragged = draggingTabId == tab.id,
                onSwipeClose = { onCloseTab(tab.id) },
                onLongPressDragStart = { rootPos -> onLongPressDragStart(tab, rootPos) },
                onLongPressDrag = onLongPressDrag,
                onLongPressDragEnd = { rootPos -> onLongPressDragEnd(tab, rootPos) },
                onLongPressDragCancel = onLongPressDragCancel,
                modifier = Modifier.animateItem(),
            ) {
                TabListRow(
                    tab = tab,
                    isSelectedTab = tab.id == selectedTabId,
                    isPrivateAperture = isPrivateAperture,
                    autoTidyEnabled = autoTidyEnabled,
                    previewBitmap = tabPreviews[tab.id],
                    cardGlassTint = cardGlassTint,
                    effectiveNowEpochMs = effectiveNowEpochMs,
                    onTapRow = { onSelectTab(tab.id) },
                    onCloseTab = { onCloseTab(tab.id) },
                )
            }
        }
    }
}

@Composable
private fun TabListRow(
    tab: TabMetadataEntity,
    isSelectedTab: Boolean,
    isPrivateAperture: Boolean,
    autoTidyEnabled: Boolean,
    previewBitmap: Bitmap?,
    cardGlassTint: State<Color>,
    effectiveNowEpochMs: Long,
    onTapRow: () -> Unit,
    onCloseTab: () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val haptics = LocalHapticFeedback.current
    val rowShape = remember { RoundedCornerShape(14.dp) }
    val thumbShape = remember { RoundedCornerShape(8.dp) }
    val displayTitle = tab.title.ifBlank { tab.domain.ifBlank { tab.url } }
    val displayDomain = tab.domain.ifBlank { tab.url }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(rowShape)
            .background(if (isSelectedTab) colors.surfacePillSubtle else cardGlassTint.value)
            .border(
                width = if (isSelectedTab) 1.25.dp else 0.75.dp,
                color = if (isSelectedTab) colors.inkPrimary.copy(alpha = 0.75f) else colors.borderSpecular,
                shape = rowShape,
            )
            .testTag("tab_list_row_${tab.id}")
            .semantics { selected = isSelectedTab }
            .clickable(onClick = onTapRow)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Leading 36×44.dp mini thumbnail with overlaid bottom-right 15.dp circular favicon badge
        Box(
            modifier = Modifier
                .size(width = 36.dp, height = 44.dp)
                .clip(thumbShape)
                .background(colors.surfacePillSubtle)
                .border(0.5.dp, colors.borderSpecular, thumbShape),
            contentAlignment = Alignment.Center,
        ) {
            if (previewBitmap != null && !previewBitmap.isRecycled) {
                val imageBitmap = remember(previewBitmap) { previewBitmap.asImageBitmap() }
                Image(
                    bitmap = imageBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    alignment = Alignment.TopCenter,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                val monogram = displayDomain
                    .removePrefix("www.")
                    .firstOrNull { it.isLetterOrDigit() }
                    ?.uppercaseChar()
                    ?.toString()
                    ?: "•"
                Text(
                    text = monogram,
                    style = typography.controlPillLabel.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.inkSecondary,
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(2.dp)
                    .size(15.dp)
                    .clip(CircleShape)
                    .background(colors.canvasBackground)
                    .border(0.5.dp, colors.borderSpecular, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                SiteFavicon(
                    urlOrDomain = tab.url.ifBlank { tab.domain },
                    allowNetworkFetch = !isPrivateAperture,
                    size = 12.dp,
                    cornerRadius = 6.dp,
                    isPrivate = isPrivateAperture,
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = displayTitle,
                style = typography.bodyCompact.copy(fontWeight = FontWeight.Medium),
                color = colors.inkPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = displayDomain,
                    style = typography.captionMetadata,
                    color = colors.inkSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (tab.hasUnsentFormDraft || !autoTidyEnabled || isPrivateAperture) {
                    TabTtlOrDraftBadge(
                        tab = tab,
                        nowEpochMs = effectiveNowEpochMs,
                        isPrivate = isPrivateAperture,
                        autoTidyEnabled = autoTidyEnabled,
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(colors.surfacePillSubtle)
                .testTag("tab_list_close_${tab.id}")
                .clickable(role = Role.Button) {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCloseTab()
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = FocalGlyphs.Close,
                contentDescription = "Close $displayTitle",
                tint = colors.inkSecondary,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

/**
 * Unified gesture wrapper for Grid & List items combining:
 * - Long-press (`260L` ms) drag-to-Space via [detectTabLongPressDrag]
 * - Bidirectional horizontal swipe-to-close on [PointerEventPass.Main] yielding cleanly to
 *   vertical scroll whenever `abs(totalDy) > abs(totalDx)`
 * - [DisposableEffect] pending-close flush on Space/view switch mid-dismissal animation
 */
@Composable
private fun SwipeAndDragTabItem(
    tab: TabMetadataEntity,
    canDragBetweenGroups: Boolean,
    isAnyTabDragging: Boolean,
    isThisTabBeingDragged: Boolean,
    onSwipeClose: () -> Unit,
    onLongPressDragStart: (Offset) -> Unit,
    onLongPressDrag: (Offset) -> Unit,
    onLongPressDragEnd: (Offset?) -> Unit,
    onLongPressDragCancel: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val dismissThresholdPx = with(density) { 88.dp.toPx() }
    val offsetXAnim = remember(tab.id) { Animatable(0f) }
    var itemCoords by remember(tab.id) { mutableStateOf<LayoutCoordinates?>(null) }
    var swipeAnimJob by remember(tab.id) { mutableStateOf<Job?>(null) }
    var pendingCloseFlush by remember(tab.id) { mutableStateOf<(() -> Unit)?>(null) }

    val latestOnSwipeClose = rememberUpdatedState(onSwipeClose)
    val latestIsAnyDragging = rememberUpdatedState(isAnyTabDragging)
    val latestOnDragStart = rememberUpdatedState(onLongPressDragStart)
    val latestOnDrag = rememberUpdatedState(onLongPressDrag)
    val latestOnDragEnd = rememberUpdatedState(onLongPressDragEnd)
    val latestOnDragCancel = rememberUpdatedState(onLongPressDragCancel)

    DisposableEffect(tab.id) {
        onDispose {
            pendingCloseFlush?.invoke()
            pendingCloseFlush = null
        }
    }

    Box(
        modifier = modifier
            .onGloballyPositioned { coords -> itemCoords = coords }
            .then(
                if (canDragBetweenGroups) {
                    Modifier.pointerInput(tab.id, canDragBetweenGroups) {
                        detectTabLongPressDrag(
                            longPressTimeoutMs = 260L,
                            onDragStart = { localPos ->
                                swipeAnimJob?.cancel()
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    offsetXAnim.snapTo(0f)
                                }
                                val origin = itemCoords?.takeIf { it.isAttached }?.positionInRoot() ?: Offset.Zero
                                latestOnDragStart.value(origin + localPos)
                            },
                            onDrag = { localPos ->
                                val origin = itemCoords?.takeIf { it.isAttached }?.positionInRoot() ?: Offset.Zero
                                latestOnDrag.value(origin + localPos)
                            },
                            onDragEnd = { localPos ->
                                val origin = itemCoords?.takeIf { it.isAttached }?.positionInRoot()
                                latestOnDragEnd.value(origin?.let { it + localPos })
                            },
                            onDragCancel = {
                                latestOnDragCancel.value()
                            },
                        )
                    }
                } else {
                    Modifier
                },
            )
            .pointerInput(tab.id, dismissThresholdPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val touchSlop = viewConfiguration.touchSlop
                    val velocityTracker = VelocityTracker()
                    velocityTracker.addPointerInputChange(down)
                    var totalDx = 0f
                    var totalDy = 0f
                    var swipingHorizontal = false
                    var cancelled = false

                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id }
                            ?: event.changes.firstOrNull()
                            ?: break

                        if (latestIsAnyDragging.value || (!swipingHorizontal && change.isConsumed)) {
                            cancelled = true
                            break
                        }
                        if (!change.pressed) {
                            velocityTracker.addPointerInputChange(change)
                            if (swipingHorizontal) {
                                change.consume()
                            }
                            break
                        }

                        val delta = change.position - change.previousPosition
                        totalDx += delta.x
                        totalDy += delta.y
                        velocityTracker.addPointerInputChange(change)

                        if (!swipingHorizontal) {
                            val absDx = totalDx.absoluteValue
                            val absDy = totalDy.absoluteValue
                            if (absDx > touchSlop || absDy > touchSlop) {
                                if (absDy > absDx) {
                                    // Yield cleanly to vertical LazyGrid / LazyColumn scroll
                                    cancelled = true
                                    break
                                }
                                swipingHorizontal = true
                                val slopAdjusted = totalDx - sign(totalDx) * touchSlop
                                swipeAnimJob?.cancel()
                                swipeAnimJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    offsetXAnim.snapTo(slopAdjusted)
                                }
                                change.consume()
                            }
                        } else {
                            change.consume()
                            val nextX = offsetXAnim.value + delta.x
                            swipeAnimJob?.cancel()
                            swipeAnimJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                offsetXAnim.snapTo(nextX)
                            }
                        }
                    }

                    if (swipingHorizontal && !cancelled) {
                        val vx = velocityTracker.calculateVelocity().x
                        val currentX = offsetXAnim.value
                        val shouldClose = currentX.absoluteValue >= dismissThresholdPx ||
                            (vx.absoluteValue > 900f && currentX.absoluteValue >= dismissThresholdPx * 0.35f)
                        if (shouldClose) {
                            val direction = if (currentX != 0f) sign(currentX) else sign(vx).takeIf { it != 0f } ?: 1f
                            val exitTarget = direction * maxOf(size.width.toFloat(), dismissThresholdPx * 2.4f)
                            var dispatched = false
                            val flushOnce = {
                                if (!dispatched) {
                                    dispatched = true
                                    pendingCloseFlush = null
                                    latestOnSwipeClose.value()
                                }
                            }
                            pendingCloseFlush = flushOnce
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            swipeAnimJob?.cancel()
                            swipeAnimJob = scope.launch {
                                try {
                                    offsetXAnim.animateTo(
                                        targetValue = exitTarget,
                                        animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
                                    )
                                } finally {
                                    flushOnce()
                                }
                            }
                        } else {
                            swipeAnimJob?.cancel()
                            swipeAnimJob = scope.launch {
                                offsetXAnim.animateTo(
                                    targetValue = 0f,
                                    animationSpec = FocalMotion.tabScrubSnapSpring(),
                                )
                            }
                        }
                    } else if (offsetXAnim.value != 0f) {
                        swipeAnimJob?.cancel()
                        swipeAnimJob = scope.launch {
                            offsetXAnim.animateTo(
                                targetValue = 0f,
                                animationSpec = FocalMotion.tabScrubSnapSpring(),
                            )
                        }
                    }
                }
            }
            .graphicsLayer {
                val tx = offsetXAnim.value
                translationX = tx
                val swipeFraction = (tx.absoluteValue / (dismissThresholdPx * 2.2f)).coerceIn(0f, 1f)
                val baseAlpha = (1f - swipeFraction * 0.72f).coerceIn(0f, 1f)
                alpha = if (isThisTabBeingDragged) baseAlpha * 0.24f else baseAlpha
            },
    ) {
        content()
    }
}
