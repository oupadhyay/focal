package app.focal.feature.tabs

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.design.FocalGlyphs
import app.focal.design.FocalMotion
import app.focal.design.FocalTheme
import app.focal.design.SpaceAmbientPalette
import app.focal.design.TabSwitcherViewMode
import app.focal.design.TabTidyPillPalette
import app.focal.design.consumeClicks
import app.focal.design.shaders.SmokedGlassBox
import app.focal.sync.PeerDevicePresence
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.math.absoluteValue
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Screen 06 · YAB-Style Tab Switcher with Top Space Groups and Switchable Stack / Grid / List Views.
 *
 * Layout:
 * - **Concept 2 Single-Row Header**: Horizontally scrollable Space groups (`Personal`, `Work`,
 *   `Reading`, custom spaces) + `Private ◎` with right-edge fade mask, paired with compact `32.dp`
 *   pinned `[View]` and `[Auto-tidy]` (or Private `[Close All]`) expandable pills on the right.
 * - **Center View (`Stack` / `Grid` / `List`)**: Switchable 120Hz stacked card deck
 *   ([TabDeckPhysics]), 2-column live-preview Grid, or compact List rows — all sharing full close,
 *   swipe-to-close, Undo, and press-and-hold drag-to-Space parity.
 * - **Bottom 3-Button YAB Dock**: Circular **Bookmarks** button (left), wide **`+`** New Tab
 *   capsule (center), and circular **`✓`** Done button (right).
 */
@Composable
fun TabSwitcherSheet(
    activeTabs: ImmutableList<TabMetadataEntity>,
    archivedTabs: ImmutableList<TabMetadataEntity>,
    selectedTabId: String?,
    spaces: ImmutableList<SpaceEntity> = persistentListOf(),
    activeSpaceId: String = "personal",
    tabCountBySpace: ImmutableMap<String, Int> = persistentMapOf(),
    tabPreviews: ImmutableMap<String, Bitmap> = persistentMapOf(),
    isPrivateAperture: Boolean = false,
    privateTabs: ImmutableList<TabMetadataEntity> = persistentListOf(),
    peerDevices: ImmutableList<PeerDevicePresence> = persistentListOf(),
    nowEpochMs: Long = -1L,
    onSelectSpace: (String) -> Unit = {},
    onTogglePrivateMode: (Boolean) -> Unit = {},
    onToggleSpaceAutoTidy: ((spaceId: String, enabled: Boolean) -> Unit)? = null,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onMoveTabToSpace: (tabId: String, targetSpaceId: String) -> Unit = { _, _ -> },
    onCloseAllPrivateTabs: () -> Unit = {},
    onRestoreArchivedTab: (String) -> Unit,
    onDeleteArchivedTab: (String) -> Unit = {},
    onClearAllArchivedTabs: () -> Unit = {},
    snoozedTabs: ImmutableList<TabMetadataEntity> = persistentListOf(),
    formatSnoozeTime: (epochMs: Long) -> String = { "" },
    onOpenPeerTab: ((url: String) -> Unit)? = null,
    onOpenSyncSettings: (() -> Unit)? = null,
    onOpenBookmarks: () -> Unit = {},
    onNewSearch: (isPrivate: Boolean) -> Unit,
    onDone: () -> Unit,
    lastClosedTabTitle: String? = null,
    onUndoCloseTab: (() -> Unit)? = null,
    onDismissUndoCloseTab: () -> Unit = {},
    onManageSpaces: (() -> Unit)? = null,
    viewMode: TabSwitcherViewMode = TabSwitcherViewMode.STACK,
    onChangeViewMode: ((TabSwitcherViewMode) -> Unit)? = null,
    searchableTabs: ImmutableList<TabMetadataEntity> = activeTabs,
    modifier: Modifier = Modifier,
) {
    var isTabSearchOpen by remember { mutableStateOf(false) }
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val effectiveNowEpochMs = remember(nowEpochMs) {
        if (nowEpochMs > 0L) nowEpochMs else System.currentTimeMillis()
    }

    // Instant local optimistic close tombstones (monotonically unique because undoCloseTab mints a
    // fresh UUID) so swiping up/horizontally or tapping × removes the card and decrements Space
    // badges on frame 0 with zero waiting on upstream Room/Router propagation.
    var locallyClosedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var locallyClosedSpaceByTabId by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    val effectiveActiveTabs = remember(activeTabs, locallyClosedIds) {
        if (locallyClosedIds.isEmpty()) {
            activeTabs
        } else {
            activeTabs.filterNot { it.id in locallyClosedIds }.toImmutableList()
        }
    }
    val effectivePrivateTabs = remember(privateTabs, locallyClosedIds) {
        if (locallyClosedIds.isEmpty()) {
            privateTabs
        } else {
            privateTabs.filterNot { it.id in locallyClosedIds }.toImmutableList()
        }
    }
    val effectiveTabCountBySpace = remember(tabCountBySpace, activeTabs, locallyClosedIds, locallyClosedSpaceByTabId) {
        if (locallyClosedIds.isEmpty()) {
            tabCountBySpace
        } else {
            val stillInUpstreamBySpace = mutableMapOf<String, Int>()
            for (tab in activeTabs) {
                if (tab.id in locallyClosedIds) {
                    val spaceId = locallyClosedSpaceByTabId[tab.id] ?: tab.spaceId
                    stillInUpstreamBySpace[spaceId] = (stillInUpstreamBySpace[spaceId] ?: 0) + 1
                }
            }
            if (stillInUpstreamBySpace.isEmpty()) {
                tabCountBySpace
            } else {
                tabCountBySpace.mapValues { (spaceId, count) ->
                    (count - (stillInUpstreamBySpace[spaceId] ?: 0)).coerceAtLeast(0)
                }.toImmutableMap()
            }
        }
    }

    val displayedTabs = if (isPrivateAperture) effectivePrivateTabs else effectiveActiveTabs
    val activeSpace = spaces.firstOrNull { it.id == activeSpaceId } ?: spaces.firstOrNull()
    val canDragBetweenGroups = !isPrivateAperture && spaces.any { it.id != activeSpaceId }

    var sheetRootCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val rawSpacePillBounds = remember { mutableMapOf<String, Rect>() }
    var stripViewportBoundsInRoot by remember { mutableStateOf<Rect?>(null) }
    val spaceDropTargets = remember { mutableStateMapOf<String, Rect>() }
    val dragPointerInRootState = remember { mutableStateOf(Offset.Zero) }
    var activeTabDrag by remember { mutableStateOf<ActiveTabDragState?>(null) }
    var movedBanner by remember { mutableStateOf<TabMovedBanner?>(null) }
    var displayedClosedTabTitle by remember { mutableStateOf(lastClosedTabTitle) }
    if (lastClosedTabTitle != null) {
        displayedClosedTabTitle = lastClosedTabTitle
    }

    val dropSlopHorizontalPx = with(density) { 8.dp.toPx() }
    val dropSlopVerticalPx = with(density) { 22.dp.toPx() }
    val minDropVisibleWidthPx = with(density) { 12.dp.toPx() }

    fun recomputeClippedDropTargets() {
        val viewport = stripViewportBoundsInRoot
        val currentIds = spaces.mapTo(HashSet()) { it.id }
        val staleKeys = spaceDropTargets.keys.filter { it !in currentIds }
        for (stale in staleKeys) {
            spaceDropTargets.remove(stale)
        }
        for ((spaceId, rawRect) in rawSpacePillBounds) {
            if (spaceId !in currentIds) continue
            val clipped = if (viewport != null && viewport.width > 0f && viewport.height > 0f) {
                clipDropTargetToViewport(
                    pillBoundsInRoot = rawRect,
                    viewportBoundsInRoot = viewport,
                    minVisibleWidthPx = minDropVisibleWidthPx,
                )
            } else {
                rawRect.takeIf { it.width >= minDropVisibleWidthPx && it.height > 0f }
            }
            if (clipped != null) {
                spaceDropTargets[spaceId] = clipped
            } else {
                // Never store Rect.Zero (resolveHoveredDropSpaceId's top<=0 clamp would turn it into a phantom hit box)
                spaceDropTargets.remove(spaceId)
            }
        }
    }

    val validDropTargetIds = remember(spaces, activeSpaceId, isPrivateAperture) {
        if (isPrivateAperture) {
            emptySet()
        } else {
            spaces.asSequence().map { it.id }.filter { it != activeSpaceId }.toSet()
        }
    }
    val latestValidDropTargetIds = rememberUpdatedState(validDropTargetIds)
    val latestSpaces = rememberUpdatedState(spaces)
    val latestActiveTabsRaw = rememberUpdatedState(activeTabs)
    val latestOnMoveTabToSpace = rememberUpdatedState(onMoveTabToSpace)
    val latestOnCloseTab = rememberUpdatedState(onCloseTab)
    val commitCloseTab: (String) -> Unit = { closingId ->
        if (closingId !in locallyClosedIds) {
            val closingSpaceId = latestActiveTabsRaw.value.firstOrNull { it.id == closingId }?.spaceId
            locallyClosedIds = locallyClosedIds + closingId
            if (closingSpaceId != null) {
                locallyClosedSpaceByTabId = locallyClosedSpaceByTabId + (closingId to closingSpaceId)
            }
            latestOnCloseTab.value(closingId)
        }
    }
    val latestCommitCloseTab = rememberUpdatedState(commitCloseTab)
    val latestIsDraggingTab = rememberUpdatedState(activeTabDrag != null)

    var expandedHeaderPill by remember { mutableStateOf(ExpandedHeaderPill.NONE) }
    var pillFlashGeneration by remember { mutableIntStateOf(0) }
    var flashedViewModeLabel by remember { mutableStateOf(viewMode.label) }
    var flashedTidyLabel by remember { mutableStateOf("Auto-tidy on") }

    LaunchedEffect(expandedHeaderPill, pillFlashGeneration) {
        when (expandedHeaderPill) {
            ExpandedHeaderPill.NONE -> Unit
            ExpandedHeaderPill.VIEW, ExpandedHeaderPill.AUTO_TIDY -> {
                delay(1_800L)
                expandedHeaderPill = ExpandedHeaderPill.NONE
            }
            ExpandedHeaderPill.CLOSE_ALL_PRIVATE -> {
                delay(3_000L)
                expandedHeaderPill = ExpandedHeaderPill.NONE
            }
        }
    }

    LaunchedEffect(activeSpaceId, isPrivateAperture) {
        activeTabDrag = null
        expandedHeaderPill = ExpandedHeaderPill.NONE
    }
    LaunchedEffect(activeTabDrag != null) {
        if (activeTabDrag != null) {
            expandedHeaderPill = ExpandedHeaderPill.NONE
        }
    }

    fun resolveDropSpace(rootPos: Offset): String? = resolveHoveredDropSpaceId(
        pointerInRoot = rootPos,
        dropTargets = spaceDropTargets,
        validTargetIds = latestValidDropTargetIds.value,
        slopHorizontalPx = dropSlopHorizontalPx,
        slopVerticalPx = dropSlopVerticalPx,
        maxRightPx = stripViewportBoundsInRoot?.right ?: Float.POSITIVE_INFINITY,
    )

    fun handleTabDragStart(tab: TabMetadataEntity, rootPos: Offset) {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        expandedHeaderPill = ExpandedHeaderPill.NONE
        movedBanner = null
        dragPointerInRootState.value = rootPos
        activeTabDrag = ActiveTabDragState(
            tab = tab,
            hoveredSpaceId = resolveDropSpace(rootPos),
        )
    }

    fun handleTabDragMove(rootPos: Offset) {
        dragPointerInRootState.value = rootPos
        val current = activeTabDrag ?: return
        val nextHover = resolveDropSpace(rootPos)
        if (nextHover != current.hoveredSpaceId) {
            if (nextHover != null) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
            activeTabDrag = current.copy(hoveredSpaceId = nextHover)
        }
    }

    fun handleTabDragEnd(tab: TabMetadataEntity, rootPos: Offset?) {
        val finalPos = rootPos ?: dragPointerInRootState.value
        val targetSpaceId = resolveDropSpace(finalPos) ?: activeTabDrag?.hoveredSpaceId
        activeTabDrag = null
        if (targetSpaceId != null) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            latestOnMoveTabToSpace.value(tab.id, targetSpaceId)
            val destSpace = latestSpaces.value.firstOrNull { it.id == targetSpaceId }
            if (destSpace != null) {
                movedBanner = TabMovedBanner(
                    spaceId = destSpace.id,
                    spaceName = destSpace.name,
                    ambientHex = destSpace.ambientHex,
                )
            }
        }
    }

    fun handleTabDragCancel() {
        activeTabDrag = null
    }

    LaunchedEffect(movedBanner) {
        if (movedBanner != null) {
            delay(2_400L)
            movedBanner = null
        }
    }

    val hoveredDropSpace = activeTabDrag?.hoveredSpaceId?.let { hoveredId ->
        spaces.firstOrNull { it.id == hoveredId }
    }
    val ambientSpec = if (isPrivateAperture) {
        SpaceAmbientPalette.None
    } else {
        val displaySpace = hoveredDropSpace ?: activeSpace
        SpaceAmbientPalette.fromKeyOrHex(
            keyOrId = displaySpace?.id ?: activeSpaceId,
            fallbackHex = displaySpace?.ambientHex,
        )
    }
    val animatedAmbient by animateColorAsState(
        targetValue = ambientSpec.ambientFor(colors.isDarkGlass),
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "FocalTabDeckAmbient",
    )
    val dockGlassTint = rememberUpdatedState(colors.effectiveBarGlass)
    val cardGlassTint = rememberUpdatedState(
        if (isPrivateAperture) colors.surfaceGlassPrivate else colors.effectiveSheetGlass,
    )

    var archiveExpanded by remember(activeSpaceId, isPrivateAperture) { mutableStateOf(false) }
    var otherDevicesExpanded by remember(activeSpaceId, isPrivateAperture) { mutableStateOf(false) }
    var snoozedExpanded by remember(activeSpaceId, isPrivateAperture) { mutableStateOf(false) }
    val totalPeerTabsCount = remember(peerDevices, isPrivateAperture) {
        if (isPrivateAperture) 0 else peerDevices.sumOf { it.tabs.size }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            // An empty group has no card deck to stop touches, and the page is right behind it.
            .consumeClicks()
            .onGloballyPositioned { coords -> sheetRootCoords = coords }
            .background(colors.canvasBackground)
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        animatedAmbient.copy(alpha = animatedAmbient.alpha * 0.85f),
                        Color.Transparent,
                        Color.Transparent,
                    ),
                ),
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                .navigationBarsPadding(),
        ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // 1. Concept 2 Single-Row Header: Scrollable Space Strip + Pinned Animated Action Pills
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp, bottom = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val isDraggingNow = activeTabDrag != null
                val canToggleActiveSpaceTidy = !isPrivateAperture && activeSpace != null && onToggleSpaceAutoTidy != null
                val canCloseAllPrivate = isPrivateAperture && effectivePrivateTabs.isNotEmpty()
                val hasOtherDeviceTabs = !isPrivateAperture && totalPeerTabsCount > 0 && onOpenPeerTab != null
                val showContextualSubRow = !isPrivateAperture &&
                    (archivedTabs.isNotEmpty() || snoozedTabs.isNotEmpty() || hasOtherDeviceTabs)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TopTabGroupsStrip(
                        spaces = spaces,
                        activeSpaceId = activeSpaceId,
                        tabCountBySpace = effectiveTabCountBySpace,
                        isPrivateAperture = isPrivateAperture,
                        privateTabCount = effectivePrivateTabs.size,
                        isDraggingTab = isDraggingNow,
                        hoveredDropSpaceId = activeTabDrag?.hoveredSpaceId,
                        onSpacePillBoundsChanged = { spaceId, rectInRoot ->
                            rawSpacePillBounds[spaceId] = rectInRoot
                            recomputeClippedDropTargets()
                        },
                        onStripViewportBoundsChanged = { viewportRect ->
                            stripViewportBoundsInRoot = viewportRect
                            recomputeClippedDropTargets()
                        },
                        onSelectSpace = { spaceId ->
                            movedBanner = null
                            onTogglePrivateMode(false)
                            onSelectSpace(spaceId)
                        },
                        onSelectPrivate = {
                            movedBanner = null
                            onTogglePrivateMode(true)
                        },
                        onManageSpaces = onManageSpaces,
                        modifier = Modifier.weight(1f),
                    )

                    if (onChangeViewMode != null || canToggleActiveSpaceTidy || canCloseAllPrivate) {
                        Row(
                            modifier = Modifier.graphicsLayer {
                                alpha = if (isDraggingNow) 0.35f else 1f
                            },
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (onChangeViewMode != null) {
                                val viewExpanded = expandedHeaderPill == ExpandedHeaderPill.VIEW
                                val viewIcon = when (viewMode) {
                                    TabSwitcherViewMode.STACK -> FocalGlyphs.Stack
                                    TabSwitcherViewMode.GRID -> FocalGlyphs.Grid
                                    TabSwitcherViewMode.LIST -> FocalGlyphs.List
                                }
                                ExpandableHeaderPill(
                                    icon = viewIcon,
                                    iconKey = viewMode,
                                    expanded = viewExpanded,
                                    expandedLabel = flashedViewModeLabel,
                                    backgroundColor = colors.surfacePillSubtle,
                                    borderColor = if (viewExpanded) colors.borderSpecular else Color.Transparent,
                                    contentColor = colors.inkPrimary,
                                    contentDescriptionText = "Tab view: ${viewMode.label}",
                                    role = Role.Button,
                                    enabled = !isDraggingNow,
                                    onClick = {
                                        val nextMode = viewMode.next()
                                        flashedViewModeLabel = nextMode.label
                                        expandedHeaderPill = ExpandedHeaderPill.VIEW
                                        pillFlashGeneration++
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onChangeViewMode(nextMode)
                                    },
                                    modifier = Modifier.testTag("tab_switcher_view_mode_toggle"),
                                )
                            }

                            if (canToggleActiveSpaceTidy) {
                                val currentSpace = activeSpace!!
                                val tidyOn = currentSpace.autoTidyEnabled
                                val tidyExpanded = expandedHeaderPill == ExpandedHeaderPill.AUTO_TIDY
                                val pillColors = TabTidyPillPalette.resolve(
                                    isDarkGlass = colors.isDarkGlass,
                                    autoTidyEnabled = tidyOn,
                                )
                                ExpandableHeaderPill(
                                    icon = if (tidyOn) FocalGlyphs.Clock else FocalGlyphs.Pin,
                                    iconKey = tidyOn,
                                    expanded = tidyExpanded,
                                    expandedLabel = flashedTidyLabel,
                                    backgroundColor = pillColors.background,
                                    borderColor = pillColors.border,
                                    contentColor = pillColors.content,
                                    contentDescriptionText = if (tidyOn) {
                                        "Auto-tidy after 24 hours, on"
                                    } else {
                                        "Auto-tidy after 24 hours, off"
                                    },
                                    role = Role.Switch,
                                    enabled = !isDraggingNow,
                                    onClick = {
                                        val nextEnabled = !tidyOn
                                        flashedTidyLabel = if (nextEnabled) "Auto-tidy on" else "Auto-tidy off"
                                        expandedHeaderPill = ExpandedHeaderPill.AUTO_TIDY
                                        pillFlashGeneration++
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onToggleSpaceAutoTidy?.invoke(currentSpace.id, nextEnabled)
                                    },
                                    modifier = Modifier.testTag("tab_switcher_auto_tidy_toggle"),
                                )
                            } else if (canCloseAllPrivate) {
                                val confirmingCloseAll = expandedHeaderPill == ExpandedHeaderPill.CLOSE_ALL_PRIVATE
                                ExpandableHeaderPill(
                                    icon = FocalGlyphs.Trash,
                                    iconKey = confirmingCloseAll,
                                    expanded = confirmingCloseAll,
                                    expandedLabel = "Confirm Close All",
                                    backgroundColor = if (confirmingCloseAll) {
                                        colors.surfacePillActive
                                    } else {
                                        colors.surfacePillSubtle
                                    },
                                    borderColor = Color.Transparent,
                                    contentColor = if (confirmingCloseAll) {
                                        colors.inkOnPillActive
                                    } else {
                                        colors.inkPrimary
                                    },
                                    contentDescriptionText = if (confirmingCloseAll) {
                                        "Confirm close all private tabs"
                                    } else {
                                        "Close all private tabs"
                                    },
                                    role = Role.Button,
                                    enabled = !isDraggingNow,
                                    onClick = {
                                        if (confirmingCloseAll) {
                                            expandedHeaderPill = ExpandedHeaderPill.NONE
                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                            onCloseAllPrivateTabs()
                                        } else {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            expandedHeaderPill = ExpandedHeaderPill.CLOSE_ALL_PRIVATE
                                            pillFlashGeneration++
                                        }
                                    },
                                    modifier = Modifier.testTag("tab_switcher_private_close_all"),
                                )
                            }
                        }
                    }
                }

                // Zero-height contextual sub-row: rendered strictly when Tidied or Other Devices is non-empty.
                if (showContextualSubRow) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp)
                            .testTag("tab_switcher_contextual_subrow")
                            .graphicsLayer { alpha = if (isDraggingNow) 0f else 1f },
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (archivedTabs.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(colors.surfacePillSubtle)
                                    .testTag("tab_switcher_tidied_toggle")
                                    .clickable(enabled = !isDraggingNow) {
                                        val next = !archiveExpanded
                                        archiveExpanded = next
                                        if (next) {
                                            otherDevicesExpanded = false
                                            snoozedExpanded = false
                                        }
                                    }
                                    .padding(horizontal = 11.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(
                                    imageVector = FocalGlyphs.Clock,
                                    contentDescription = null,
                                    tint = colors.inkSecondary,
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = "Tidied (${archivedTabs.size})",
                                    style = typography.captionMetadata,
                                    color = colors.inkSecondary,
                                )
                                Icon(
                                    imageVector = if (archiveExpanded) FocalGlyphs.ChevronDown else FocalGlyphs.ChevronRight,
                                    contentDescription = null,
                                    tint = colors.inkFaint,
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                        }
                        if (snoozedTabs.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(colors.surfacePillSubtle)
                                    .testTag("tab_switcher_snoozed_toggle")
                                    .clickable(enabled = !isDraggingNow) {
                                        val next = !snoozedExpanded
                                        snoozedExpanded = next
                                        if (next) {
                                            archiveExpanded = false
                                            otherDevicesExpanded = false
                                        }
                                    }
                                    .padding(horizontal = 11.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(
                                    imageVector = FocalGlyphs.Moon,
                                    contentDescription = null,
                                    tint = colors.inkSecondary,
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = "Snoozed (${snoozedTabs.size})",
                                    style = typography.captionMetadata,
                                    color = colors.inkSecondary,
                                )
                                Icon(
                                    imageVector = if (snoozedExpanded) FocalGlyphs.ChevronDown else FocalGlyphs.ChevronRight,
                                    contentDescription = null,
                                    tint = colors.inkFaint,
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                        }
                        if (hasOtherDeviceTabs) {
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(
                                        if (otherDevicesExpanded) {
                                            colors.surfacePillActive
                                        } else {
                                            colors.surfacePillSubtle
                                        },
                                    )
                                    .testTag("tab_switcher_other_devices_toggle")
                                    .clickable(enabled = !isDraggingNow) {
                                        val next = !otherDevicesExpanded
                                        otherDevicesExpanded = next
                                        if (next) {
                                            archiveExpanded = false
                                            snoozedExpanded = false
                                        }
                                    }
                                    .padding(horizontal = 11.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(
                                    imageVector = FocalGlyphs.Smartphone,
                                    contentDescription = null,
                                    tint = if (otherDevicesExpanded) {
                                        colors.inkOnPillActive
                                    } else {
                                        colors.inkSecondary
                                    },
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = "Devices ($totalPeerTabsCount)",
                                    style = typography.captionMetadata.copy(
                                        fontWeight = if (otherDevicesExpanded) FontWeight.Medium else FontWeight.Normal,
                                    ),
                                    color = if (otherDevicesExpanded) {
                                        colors.inkOnPillActive
                                    } else {
                                        colors.inkSecondary
                                    },
                                )
                                Icon(
                                    imageVector = if (otherDevicesExpanded) {
                                        FocalGlyphs.ChevronDown
                                    } else {
                                        FocalGlyphs.ChevronRight
                                    },
                                    contentDescription = null,
                                    tint = if (otherDevicesExpanded) {
                                        colors.inkOnPillActive
                                    } else {
                                        colors.inkFaint
                                    },
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                        }
                    }

                    LaunchedEffect(archivedTabs.isEmpty()) {
                        if (archivedTabs.isEmpty()) {
                            archiveExpanded = false
                        }
                    }

                    LaunchedEffect(snoozedTabs.isEmpty()) {
                        if (snoozedTabs.isEmpty()) snoozedExpanded = false
                    }

                    LaunchedEffect(totalPeerTabsCount == 0) {
                        if (totalPeerTabsCount == 0) {
                            otherDevicesExpanded = false
                        }
                    }

                    TidiedTabsTray(
                        visible = !isPrivateAperture && !isDraggingNow && archiveExpanded && archivedTabs.isNotEmpty(),
                        archivedTabs = archivedTabs,
                        isDraggingNow = isDraggingNow,
                        onCollapseTray = { archiveExpanded = false },
                        onRestoreArchivedTab = { archivedId ->
                            if (archivedId in locallyClosedIds) {
                                locallyClosedIds = locallyClosedIds - archivedId
                                locallyClosedSpaceByTabId = locallyClosedSpaceByTabId - archivedId
                            }
                            onRestoreArchivedTab(archivedId)
                        },
                        onDeleteArchivedTab = onDeleteArchivedTab,
                        onClearAllArchivedTabs = onClearAllArchivedTabs,
                    )

                    SnoozedTabsTray(
                        visible = !isDraggingNow && snoozedExpanded && snoozedTabs.isNotEmpty(),
                        snoozedTabs = snoozedTabs,
                        formatSnoozeTime = formatSnoozeTime,
                        onOpenNow = onRestoreArchivedTab,
                        onDelete = onDeleteArchivedTab,
                    )

                    if (onOpenPeerTab != null) {
                        OtherDevicesTabsTray(
                            visible = hasOtherDeviceTabs && !isDraggingNow && otherDevicesExpanded,
                            peerDevices = peerDevices,
                            onOpenPeerTab = { url ->
                                otherDevicesExpanded = false
                                onOpenPeerTab(url)
                            },
                            onOpenSyncSettings = onOpenSyncSettings,
                        )
                    }
                }
            }

            // 2. Center Full-Height YAB-Style Stacked Card Deck
            if (displayedTabs.isEmpty()) {
                val emptyGroupName = activeSpace?.name ?: "this group"
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(54.dp)
                            .clip(CircleShape)
                            .background(colors.surfacePillSubtle),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (isPrivateAperture) FocalGlyphs.Aperture else FocalGlyphs.Plus,
                            contentDescription = null,
                            tint = colors.inkSecondary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = if (isPrivateAperture) "No Private Tabs" else "No Tabs in $emptyGroupName",
                        style = typography.sheetTitle,
                        color = colors.inkPrimary,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (isPrivateAperture) {
                            "Ephemeral tabs never touch history or disk"
                        } else {
                            "Tap + below to start browsing"
                        },
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                AnimatedContent(
                    targetState = viewMode,
                    transitionSpec = {
                        fadeIn(animationSpec = tween(durationMillis = 180)) togetherWith
                            fadeOut(animationSpec = tween(durationMillis = 120))
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    label = "FocalTabSwitcherViewMode",
                ) { activeViewMode ->
                    when (activeViewMode) {
                        TabSwitcherViewMode.GRID -> {
                            TabSwitcherGridView(
                                tabs = displayedTabs,
                                selectedTabId = selectedTabId,
                                tabPreviews = tabPreviews,
                                cardGlassTint = cardGlassTint,
                                effectiveNowEpochMs = effectiveNowEpochMs,
                                isPrivateAperture = isPrivateAperture,
                                autoTidyEnabled = activeSpace?.autoTidyEnabled != false,
                                canDragBetweenGroups = canDragBetweenGroups,
                                draggingTabId = activeTabDrag?.tab?.id,
                                onSelectTab = onSelectTab,
                                onCloseTab = { closingId -> commitCloseTab(closingId) },
                                onLongPressDragStart = ::handleTabDragStart,
                                onLongPressDrag = ::handleTabDragMove,
                                onLongPressDragEnd = ::handleTabDragEnd,
                                onLongPressDragCancel = ::handleTabDragCancel,
                            )
                        }

                        TabSwitcherViewMode.LIST -> {
                            TabSwitcherListView(
                                tabs = displayedTabs,
                                selectedTabId = selectedTabId,
                                tabPreviews = tabPreviews,
                                cardGlassTint = cardGlassTint,
                                effectiveNowEpochMs = effectiveNowEpochMs,
                                isPrivateAperture = isPrivateAperture,
                                autoTidyEnabled = activeSpace?.autoTidyEnabled != false,
                                canDragBetweenGroups = canDragBetweenGroups,
                                draggingTabId = activeTabDrag?.tab?.id,
                                onSelectTab = onSelectTab,
                                onCloseTab = { closingId -> commitCloseTab(closingId) },
                                onLongPressDragStart = ::handleTabDragStart,
                                onLongPressDrag = ::handleTabDragMove,
                                onLongPressDragEnd = ::handleTabDragEnd,
                                onLongPressDragCancel = ::handleTabDragCancel,
                            )
                        }

                        TabSwitcherViewMode.STACK -> {
                key(activeSpaceId, isPrivateAperture) {
                    val deckTabs = remember(displayedTabs) { displayedTabs.reversed() }
                    val deckTabIds = remember(deckTabs) { deckTabs.map { it.id } }
                    val initialIdx = remember(activeSpaceId, isPrivateAperture) {
                        val match = deckTabs.indexOfFirst { it.id == selectedTabId }
                        if (match >= 0) match else (deckTabs.size - 1).coerceAtLeast(0)
                    }
                    val focusAnim = remember(activeSpaceId, isPrivateAperture) {
                        Animatable(initialIdx.toFloat())
                    }
                    var focusedTabId by remember(activeSpaceId, isPrivateAperture) {
                        mutableStateOf(deckTabs.getOrNull(initialIdx)?.id)
                    }
                    var previousDeckTabIds by remember(activeSpaceId, isPrivateAperture) {
                        mutableStateOf(deckTabIds)
                    }
                    val swipeUpLiftAnim = remember(activeSpaceId, isPrivateAperture) {
                        Animatable(0f)
                    }
                    val swipeUpTargetTabIdState = remember(activeSpaceId, isPrivateAperture) {
                        mutableStateOf<String?>(null)
                    }
                    val interactionState = remember(activeSpaceId, isPrivateAperture) {
                        DeckInteractionState()
                    }
                    val latestDeckTabs = rememberUpdatedState(deckTabs)
                    val dismissThresholdPx = with(density) { 112.dp.toPx() }
                    val fallbackStepPx = with(density) { 180.dp.toPx() }
                    val cardHorizontalPaddingPx = with(density) { 48.dp.roundToPx() }

                    // Flush any committed off-screen swipe-up close if the user switches space or leaves TabSwitcher mid-animation
                    DisposableEffect(activeSpaceId, isPrivateAperture) {
                        onDispose {
                            interactionState.pendingSwipeCloseFlush?.invoke()
                        }
                    }

                    // Keep focus anchored to the user's focused tab across reorders, immediately focus
                    // newly restored/added tabs (e.g., Undo Close Tab or Restore Tidied Tab), snap
                    // seamlessly onto the already-promoted neighbor after a swipe-up close, and reset
                    // swipe-up lift state only AFTER the closed tab leaves deckTabs (zero snap-back flash).
                    LaunchedEffect(deckTabIds, selectedTabId) {
                        val prevIds = previousDeckTabIds
                        val currentSwipeTarget = swipeUpTargetTabIdState.value
                        if (currentSwipeTarget != null && currentSwipeTarget !in deckTabIds) {
                            val prevClosingIdx = prevIds.indexOf(currentSwipeTarget)
                            val promotedNewIdx = if (prevClosingIdx >= 0 && deckTabIds.isNotEmpty()) {
                                if (prevClosingIdx == prevIds.lastIndex) {
                                    (prevClosingIdx - 1).coerceIn(0, deckTabIds.lastIndex)
                                } else {
                                    prevClosingIdx.coerceIn(0, deckTabIds.lastIndex)
                                }
                            } else {
                                -1
                            }
                            interactionState.activeLiftAnimJob?.cancel()
                            swipeUpTargetTabIdState.value = null
                            swipeUpLiftAnim.snapTo(0f)
                            if (interactionState.pendingSwipeCloseTabId == currentSwipeTarget) {
                                interactionState.pendingSwipeCloseTabId = null
                                interactionState.pendingSwipeCloseFlush = null
                            }
                            if (promotedNewIdx >= 0) {
                                focusedTabId = deckTabIds[promotedNewIdx]
                                interactionState.activeDeckAnimJob?.cancel()
                                focusAnim.snapTo(promotedNewIdx.toFloat())
                            }
                        }

                        val newlyAddedIds = if (prevIds == deckTabIds) {
                            emptyList()
                        } else {
                            deckTabIds.filter { it !in prevIds }
                        }
                        previousDeckTabIds = deckTabIds

                        if (!interactionState.isGestureActive && deckTabIds.isNotEmpty()) {
                            val maxFocus = (deckTabIds.size - 1).coerceAtLeast(0).toFloat()
                            val newlyAddedSelectedId = selectedTabId?.takeIf { it in newlyAddedIds }
                            val restoredOrAddedTabId = when {
                                newlyAddedSelectedId != null -> newlyAddedSelectedId
                                newlyAddedIds.size == 1 -> newlyAddedIds.single()
                                else -> null
                            }
                            val targetFocus = if (restoredOrAddedTabId != null) {
                                focusedTabId = restoredOrAddedTabId
                                deckTabIds.indexOf(restoredOrAddedTabId)
                                    .coerceIn(0, deckTabIds.lastIndex)
                                    .toFloat()
                            } else {
                                val preservedIdx = focusedTabId?.let { id -> deckTabIds.indexOf(id) } ?: -1
                                if (preservedIdx >= 0) {
                                    preservedIdx.toFloat()
                                } else {
                                    val clampedIdx = focusAnim.value.roundToInt().coerceIn(0, deckTabIds.lastIndex)
                                    focusedTabId = deckTabIds[clampedIdx]
                                    clampedIdx.toFloat().coerceIn(0f, maxFocus)
                                }
                            }
                            if ((targetFocus - focusAnim.value).absoluteValue > 0.01f) {
                                interactionState.activeDeckAnimJob?.cancel()
                                interactionState.activeDeckAnimJob = scope.launch {
                                    focusAnim.animateTo(
                                        targetValue = targetFocus,
                                        animationSpec = spring(
                                            stiffness = 380f,
                                            dampingRatio = Spring.DampingRatioNoBouncy,
                                        ),
                                    )
                                }
                            }
                        }
                    }

                    // Crisp mechanical haptic detents as cards glide past center during drags & flings
                    LaunchedEffect(activeSpaceId, isPrivateAperture, deckTabs.size) {
                        val maxIdx = (deckTabs.size - 1).coerceAtLeast(0)
                        snapshotFlow { focusAnim.value.roundToInt().coerceIn(0, maxIdx) }
                            .distinctUntilChanged()
                            .drop(1)
                            .collect {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                    }

                    val frontCardIndex by remember(deckTabs.size) {
                        derivedStateOf {
                            focusAnim.value.roundToInt().coerceIn(0, (deckTabs.size - 1).coerceAtLeast(0))
                        }
                    }
                    val activeSwipeTargetId = swipeUpTargetTabIdState.value
                    val activeSwipeClosingIndex = remember(activeSwipeTargetId, deckTabIds) {
                        if (activeSwipeTargetId == null) -1 else deckTabIds.indexOf(activeSwipeTargetId)
                    }
                    val promotedNextCardIndex = remember(activeSwipeClosingIndex, deckTabs.size) {
                        TabDeckPhysics.promotedNextIndexForSwipeClose(
                            closingIndex = activeSwipeClosingIndex,
                            tabCount = deckTabs.size,
                        )
                    }
                    val latestDeckSize = rememberUpdatedState(deckTabs.size)
                    val latestSwipeClosingIndex = rememberUpdatedState(activeSwipeClosingIndex)
                    val minVisibleIndex = (frontCardIndex - 3).coerceAtLeast(0)
                    val maxVisibleIndex = (frontCardIndex + 3).coerceAtMost(deckTabs.lastIndex)
                    val focusProvider = remember(focusAnim) { { focusAnim.value } }
                    val effectiveDepthProvider = remember(focusAnim, swipeUpLiftAnim, dismissThresholdPx) {
                        { pageIndex: Int ->
                            val closingIdx = latestSwipeClosingIndex.value
                            val liftY = swipeUpLiftAnim.value.coerceAtMost(0f)
                            val liftProgress = (-liftY / (dismissThresholdPx * 1.25f)).coerceIn(0f, 1f)
                            TabDeckPhysics.computeEffectiveDepthForSwipeClose(
                                focus = focusAnim.value,
                                pageIndex = pageIndex,
                                closingIndex = closingIdx,
                                tabCount = latestDeckSize.value,
                                liftProgress = liftProgress,
                            )
                        }
                    }
                    val swipeUpLiftProvider = remember(swipeUpLiftAnim, swipeUpTargetTabIdState) {
                        { tabId: String ->
                            if (swipeUpTargetTabIdState.value == tabId) {
                                swipeUpLiftAnim.value.coerceAtMost(0f)
                            } else {
                                0f
                            }
                        }
                    }

                    Layout(
                        content = {
                            for (pageIndex in minVisibleIndex..maxVisibleIndex) {
                                val tab = deckTabs[pageIndex]
                                key(tab.id) {
                                    TabDeckCard(
                                        tab = tab,
                                        pageIndex = pageIndex,
                                        isFrontCard = pageIndex == frontCardIndex,
                                        isPromotedNextCard = pageIndex == promotedNextCardIndex,
                                        isSelectedTab = tab.id == selectedTabId,
                                        isPrivateAperture = isPrivateAperture,
                                        autoTidyEnabled = activeSpace?.autoTidyEnabled ?: true,
                                        canDragBetweenGroups = canDragBetweenGroups,
                                        isThisTabBeingDragged = activeTabDrag?.tab?.id == tab.id,
                                        previewBitmap = tabPreviews[tab.id],
                                        cardGlassTint = cardGlassTint,
                                        effectiveNowEpochMs = effectiveNowEpochMs,
                                        dismissThresholdPx = dismissThresholdPx,
                                        focusProvider = focusProvider,
                                        effectiveDepthProvider = effectiveDepthProvider,
                                        swipeUpLiftProvider = swipeUpLiftProvider,
                                        onTapCard = {
                                            if (interactionState.suppressNextCardClick) {
                                                interactionState.suppressNextCardClick = false
                                            } else if (activeTabDrag == null && interactionState.pendingSwipeCloseTabId != tab.id) {
                                                if (pageIndex == frontCardIndex) {
                                                    onSelectTab(tab.id)
                                                } else {
                                                    focusedTabId = tab.id
                                                    interactionState.activeDeckAnimJob?.cancel()
                                                    interactionState.activeDeckAnimJob = scope.launch {
                                                        focusAnim.animateTo(
                                                            targetValue = pageIndex.toFloat(),
                                                            animationSpec = spring(
                                                                stiffness = 380f,
                                                                dampingRatio = Spring.DampingRatioNoBouncy,
                                                            ),
                                                        )
                                                    }
                                                }
                                            }
                                        },
                                        onCloseTab = {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            commitCloseTab(tab.id)
                                        },
                                        onLongPressDragStart = { rootPos ->
                                            interactionState.pendingSwipeCloseFlush?.invoke()
                                            interactionState.activeLiftAnimJob?.cancel()
                                            swipeUpTargetTabIdState.value = null
                                            interactionState.activeLiftAnimJob = scope.launch(
                                                start = CoroutineStart.UNDISPATCHED,
                                            ) {
                                                swipeUpLiftAnim.snapTo(0f)
                                            }
                                            handleTabDragStart(tab, rootPos)
                                        },
                                        onLongPressDrag = { rootPos ->
                                            handleTabDragMove(rootPos)
                                        },
                                        onLongPressDragEnd = { rootPos ->
                                            handleTabDragEnd(tab, rootPos)
                                        },
                                        onLongPressDragCancel = {
                                            handleTabDragCancel()
                                        },
                                        modifier = Modifier.layoutId(pageIndex),
                                    )
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = 14.dp, bottom = 16.dp)
                            .onSizeChanged { size ->
                                interactionState.cardWidthPx = (size.width - cardHorizontalPaddingPx * 2)
                                    .coerceAtLeast(1)
                                    .toFloat()
                                interactionState.cardHeightPx = size.height.coerceAtLeast(1).toFloat()
                            }
                            .pointerInput(activeSpaceId, isPrivateAperture) {
                                val velocityTracker = VelocityTracker()
                                val touchSlop = viewConfiguration.touchSlop
                                fun resolveStepPx(): Float =
                                    (interactionState.cardWidthPx * 0.72f)
                                        .takeIf { it > 1f }
                                        ?: fallbackStepPx

                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    if (latestIsDraggingTab.value) return@awaitEachGesture
                                    // Flush any in-flight off-screen swipe-up exit so rapid-fire closing stays instant
                                    val flushedClosingId = interactionState.pendingSwipeCloseTabId
                                    if (flushedClosingId != null) {
                                        interactionState.pendingSwipeCloseFlush?.invoke()
                                    }
                                    val currentDeckTabs = latestDeckTabs.value.let { list ->
                                        if (flushedClosingId != null) {
                                            list.filterNot { it.id == flushedClosingId }
                                        } else {
                                            list
                                        }
                                    }
                                    if (currentDeckTabs.isEmpty()) return@awaitEachGesture

                                    val wasActivelyFlinging = focusAnim.isRunning &&
                                        (focusAnim.value - focusAnim.targetValue).absoluteValue > 0.15f
                                    interactionState.suppressNextCardClick = wasActivelyFlinging
                                    if (focusAnim.isRunning) {
                                        interactionState.activeDeckAnimJob?.cancel()
                                        interactionState.activeDeckAnimJob = scope.launch(
                                            start = CoroutineStart.UNDISPATCHED,
                                        ) {
                                            focusAnim.stop()
                                        }
                                    }

                                    velocityTracker.resetTracking()
                                    velocityTracker.addPointerInputChange(down)

                                    val anchorFocus = focusAnim.value
                                    val anchorIndex = anchorFocus.roundToInt()
                                        .coerceIn(0, (currentDeckTabs.size - 1).coerceAtLeast(0))
                                    val anchorTabId = currentDeckTabs.getOrNull(anchorIndex)?.id
                                    var totalDx = 0f
                                    var totalDy = 0f
                                    var dragMode = DeckDragMode.UNDECIDED
                                    var rawFocus = anchorFocus
                                    var swipeUpLiftPx = 0f
                                    var gestureCancelled = false

                                    try {
                                        while (true) {
                                            val event = awaitPointerEvent(PointerEventPass.Main)
                                            val change = event.changes.firstOrNull { it.id == down.id }
                                                ?: event.changes.firstOrNull()
                                                ?: break

                                            // Yield immediately when long-press drag-to-group takes ownership
                                            if (latestIsDraggingTab.value ||
                                                (dragMode == DeckDragMode.UNDECIDED && change.isConsumed)
                                            ) {
                                                gestureCancelled = true
                                                break
                                            }

                                            if (!change.pressed) {
                                                velocityTracker.addPointerInputChange(change)
                                                if (dragMode != DeckDragMode.UNDECIDED || wasActivelyFlinging) {
                                                    change.consume()
                                                }
                                                break
                                            }

                                            val delta = change.position - change.previousPosition
                                            totalDx += delta.x
                                            totalDy += delta.y
                                            velocityTracker.addPointerInputChange(change)

                                            if (dragMode == DeckDragMode.UNDECIDED) {
                                                val absDx = totalDx.absoluteValue
                                                val absDy = totalDy.absoluteValue
                                                if (absDx > touchSlop || absDy > touchSlop) {
                                                    if (absDx >= absDy * 0.9f) {
                                                        dragMode = DeckDragMode.HORIZONTAL_SCRUB
                                                        interactionState.isGestureActive = true
                                                        interactionState.suppressNextCardClick = false
                                                        val stepPx = resolveStepPx()
                                                        val maxFocus = (latestDeckTabs.value.size - 1)
                                                            .coerceAtLeast(0)
                                                            .toFloat()
                                                        val slopAdjustedDx = totalDx - sign(totalDx) * touchSlop
                                                        rawFocus = anchorFocus - slopAdjustedDx / stepPx
                                                        val resisted = TabDeckPhysics.resistedFocus(
                                                            rawFocus = rawFocus,
                                                            maxFocus = maxFocus,
                                                            stepPx = stepPx,
                                                        )
                                                        interactionState.activeDeckAnimJob?.cancel()
                                                        interactionState.activeDeckAnimJob = scope.launch(
                                                            start = CoroutineStart.UNDISPATCHED,
                                                        ) {
                                                            focusAnim.snapTo(resisted)
                                                        }
                                                        change.consume()
                                                    } else if (totalDy < -touchSlop && anchorTabId != null) {
                                                        dragMode = DeckDragMode.VERTICAL_CLOSE
                                                        interactionState.isGestureActive = true
                                                        interactionState.suppressNextCardClick = false
                                                        swipeUpTargetTabIdState.value = anchorTabId
                                                        swipeUpLiftPx = (totalDy + touchSlop).coerceAtMost(0f)
                                                        interactionState.activeLiftAnimJob?.cancel()
                                                        interactionState.activeLiftAnimJob = scope.launch(
                                                            start = CoroutineStart.UNDISPATCHED,
                                                        ) {
                                                            swipeUpLiftAnim.snapTo(swipeUpLiftPx)
                                                        }
                                                        change.consume()
                                                    } else if (totalDy > touchSlop) {
                                                        gestureCancelled = true
                                                        break
                                                    }
                                                }
                                            } else if (dragMode == DeckDragMode.HORIZONTAL_SCRUB) {
                                                change.consume()
                                                val stepPx = resolveStepPx()
                                                val maxFocus = (latestDeckTabs.value.size - 1)
                                                    .coerceAtLeast(0)
                                                    .toFloat()
                                                rawFocus -= delta.x / stepPx
                                                val resisted = TabDeckPhysics.resistedFocus(
                                                    rawFocus = rawFocus,
                                                    maxFocus = maxFocus,
                                                    stepPx = stepPx,
                                                )
                                                interactionState.activeDeckAnimJob?.cancel()
                                                interactionState.activeDeckAnimJob = scope.launch(
                                                    start = CoroutineStart.UNDISPATCHED,
                                                ) {
                                                    focusAnim.snapTo(resisted)
                                                }
                                            } else if (dragMode == DeckDragMode.VERTICAL_CLOSE) {
                                                val nextLift = (swipeUpLiftPx + delta.y).coerceAtMost(0f)
                                                if (nextLift < 0f || swipeUpLiftPx < 0f) {
                                                    change.consume()
                                                    swipeUpLiftPx = nextLift
                                                    interactionState.activeLiftAnimJob?.cancel()
                                                    interactionState.activeLiftAnimJob = scope.launch(
                                                        start = CoroutineStart.UNDISPATCHED,
                                                    ) {
                                                        swipeUpLiftAnim.snapTo(swipeUpLiftPx)
                                                    }
                                                }
                                            }
                                        }
                                    } finally {
                                        interactionState.isGestureActive = false
                                    }

                                    when (dragMode) {
                                        DeckDragMode.HORIZONTAL_SCRUB -> {
                                            val stepPx = resolveStepPx()
                                            val latestTabs = latestDeckTabs.value
                                            val maxFocus = (latestTabs.size - 1)
                                                .coerceAtLeast(0)
                                                .toFloat()
                                            val vx = if (gestureCancelled) {
                                                0f
                                            } else {
                                                velocityTracker.calculateVelocity().x
                                            }
                                            val targetIndex = TabDeckPhysics.projectFlingTargetFocus(
                                                anchorFocus = anchorFocus,
                                                currentFocus = focusAnim.value,
                                                velocityXpxPerSec = vx,
                                                stepPx = stepPx,
                                                maxFocus = maxFocus,
                                            )
                                            focusedTabId = latestTabs.getOrNull(targetIndex)?.id
                                            val rawVelFocus = (-vx / stepPx).coerceIn(-24f, 24f)
                                            val atLowerEdgePushingOut =
                                                targetIndex == 0 && focusAnim.value <= 0f && rawVelFocus < 0f
                                            val atUpperEdgePushingOut =
                                                targetIndex == maxFocus.toInt() &&
                                                    focusAnim.value >= maxFocus &&
                                                    rawVelFocus > 0f
                                            val initialVelocityFocus = if (
                                                atLowerEdgePushingOut || atUpperEdgePushingOut
                                            ) {
                                                0f
                                            } else {
                                                rawVelFocus
                                            }
                                            interactionState.activeDeckAnimJob?.cancel()
                                            interactionState.activeDeckAnimJob = scope.launch {
                                                focusAnim.animateTo(
                                                    targetValue = targetIndex.toFloat(),
                                                    initialVelocity = initialVelocityFocus,
                                                    animationSpec = spring(
                                                        stiffness = 340f,
                                                        dampingRatio = Spring.DampingRatioNoBouncy,
                                                    ),
                                                )
                                            }
                                        }
                                        DeckDragMode.VERTICAL_CLOSE -> {
                                            val vy = if (gestureCancelled) {
                                                0f
                                            } else {
                                                velocityTracker.calculateVelocity().y
                                            }
                                            val projectedUpwardPx = -(swipeUpLiftPx + minOf(0f, vy) * 0.18f)
                                            if (!gestureCancelled &&
                                                anchorTabId != null &&
                                                projectedUpwardPx >= dismissThresholdPx
                                            ) {
                                                val closingId = anchorTabId
                                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                val exitTargetY = -(
                                                    interactionState.cardHeightPx.takeIf { it > 1f }
                                                        ?: (dismissThresholdPx * 4.5f)
                                                    ) * 1.18f
                                                var closeDispatched = false
                                                fun dispatchCloseOnce() {
                                                    if (closeDispatched) return
                                                    closeDispatched = true
                                                    if (interactionState.pendingSwipeCloseTabId == closingId) {
                                                        interactionState.pendingSwipeCloseTabId = null
                                                        interactionState.pendingSwipeCloseFlush = null
                                                    }
                                                    latestCommitCloseTab.value(closingId)
                                                }
                                                interactionState.pendingSwipeCloseTabId = closingId
                                                interactionState.pendingSwipeCloseFlush = {
                                                    interactionState.activeLiftAnimJob?.cancel()
                                                    dispatchCloseOnce()
                                                }
                                                interactionState.activeLiftAnimJob?.cancel()
                                                interactionState.activeLiftAnimJob = scope.launch {
                                                    try {
                                                        swipeUpLiftAnim.animateTo(
                                                            targetValue = exitTargetY,
                                                            animationSpec = tween(
                                                                durationMillis = 140,
                                                                easing = FastOutSlowInEasing,
                                                            ),
                                                        )
                                                    } finally {
                                                        // Card has smoothly exited off-screen at alpha 0f; commit close
                                                        // synchronously via locallyClosedIds so LaunchedEffect cleans up
                                                        // lift state only after the card is removed (zero snap-back).
                                                        dispatchCloseOnce()
                                                    }
                                                }
                                            } else {
                                                val closingId = anchorTabId
                                                interactionState.activeLiftAnimJob?.cancel()
                                                interactionState.activeLiftAnimJob = scope.launch {
                                                    try {
                                                        swipeUpLiftAnim.animateTo(
                                                            targetValue = 0f,
                                                            animationSpec = FocalMotion.tabScrubSnapSpring(),
                                                        )
                                                    } finally {
                                                        if (swipeUpTargetTabIdState.value == closingId) {
                                                            swipeUpTargetTabIdState.value = null
                                                        }
                                                    }
                                                }
                                            }
                                            // If this vertical gesture interrupted a horizontal fling, settle focus cleanly
                                            val nearestFocus = focusAnim.value.roundToInt()
                                                .coerceIn(0, (latestDeckTabs.value.size - 1).coerceAtLeast(0))
                                            if ((nearestFocus - focusAnim.value).absoluteValue > 0.01f) {
                                                interactionState.activeDeckAnimJob?.cancel()
                                                interactionState.activeDeckAnimJob = scope.launch {
                                                    focusAnim.animateTo(
                                                        targetValue = nearestFocus.toFloat(),
                                                        animationSpec = spring(
                                                            stiffness = 380f,
                                                            dampingRatio = Spring.DampingRatioNoBouncy,
                                                        ),
                                                    )
                                                }
                                            }
                                        }
                                        DeckDragMode.UNDECIDED -> {
                                            if (wasActivelyFlinging && !gestureCancelled) {
                                                val latestTabs = latestDeckTabs.value
                                                val maxIdx = (latestTabs.size - 1).coerceAtLeast(0)
                                                val nearest = focusAnim.value.roundToInt().coerceIn(0, maxIdx)
                                                focusedTabId = latestTabs.getOrNull(nearest)?.id
                                                interactionState.activeDeckAnimJob?.cancel()
                                                interactionState.activeDeckAnimJob = scope.launch {
                                                    focusAnim.animateTo(
                                                        targetValue = nearest.toFloat(),
                                                        animationSpec = spring(
                                                            stiffness = 380f,
                                                            dampingRatio = Spring.DampingRatioNoBouncy,
                                                        ),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                    ) { measurables, constraints ->
                        val cardWidthPx = (constraints.maxWidth - cardHorizontalPaddingPx * 2).coerceAtLeast(0)
                        val cardHeightPx = constraints.maxHeight.coerceAtLeast(0)
                        interactionState.cardWidthPx = cardWidthPx.coerceAtLeast(1).toFloat()
                        interactionState.cardHeightPx = cardHeightPx.coerceAtLeast(1).toFloat()
                        val cardConstraints = Constraints.fixed(width = cardWidthPx, height = cardHeightPx)
                        val indexedPlaceables = measurables.map { measurable ->
                            val idx = (measurable.layoutId as? Int) ?: 0
                            idx to measurable.measure(cardConstraints)
                        }
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            val closingIdx = latestSwipeClosingIndex.value
                            val centerX = (constraints.maxWidth - cardWidthPx) / 2
                            indexedPlaceables.forEach { (pageIndex, placeable) ->
                                val z = if (pageIndex == closingIdx && swipeUpLiftAnim.value < -0.5f) {
                                    120f
                                } else {
                                    100f - effectiveDepthProvider(pageIndex).absoluteValue * 10f
                                }
                                placeable.place(
                                    x = centerX,
                                    y = 0,
                                    zIndex = z,
                                )
                            }
                        }
                    }
                }
                        }
                    }
                }
            }

            // 3. Bottom YAB-Style Floating Dock (Bookmarks · Search Tabs · + New Tab · ✓ Done)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Left Circular Pill: Bookmarks List
                SmokedGlassBox(
                    shape = CircleShape,
                    glassTintState = dockGlassTint,
                    borderSpecular = colors.borderSpecular,
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(52.dp)
                        .shadow(
                            elevation = 14.dp,
                            shape = CircleShape,
                            ambientColor = Color.Black.copy(alpha = 0.35f),
                            spotColor = Color.Black.copy(alpha = 0.45f),
                        )
                        .clickable(onClick = onOpenBookmarks),
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Bookmark,
                        contentDescription = "Bookmarks",
                        tint = colors.inkPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }

                // Circular Pill: Search open tabs
                SmokedGlassBox(
                    shape = CircleShape,
                    glassTintState = dockGlassTint,
                    borderSpecular = colors.borderSpecular,
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(52.dp)
                        .shadow(
                            elevation = 14.dp,
                            shape = CircleShape,
                            ambientColor = Color.Black.copy(alpha = 0.35f),
                            spotColor = Color.Black.copy(alpha = 0.45f),
                        )
                        .clickable { isTabSearchOpen = true }
                        .testTag("tab_switcher_search_button"),
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Search,
                        contentDescription = "Search Tabs",
                        tint = colors.inkPrimary,
                        modifier = Modifier.size(19.dp),
                    )
                }

                // Center Wide Capsule Pill: + New Tab
                SmokedGlassBox(
                    shape = CircleShape,
                    glassTintState = dockGlassTint,
                    borderSpecular = colors.borderSpecular,
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .width(118.dp)
                        .height(52.dp)
                        .shadow(
                            elevation = 14.dp,
                            shape = CircleShape,
                            ambientColor = Color.Black.copy(alpha = 0.35f),
                            spotColor = Color.Black.copy(alpha = 0.45f),
                        )
                        .clickable { onNewSearch(isPrivateAperture) },
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Plus,
                        contentDescription = if (isPrivateAperture) "New Private Tab" else "New Tab",
                        tint = colors.inkPrimary,
                        modifier = Modifier.size(22.dp),
                    )
                }

                // Right Circular Primary Pill: ✓ Done
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .shadow(
                            elevation = 14.dp,
                            shape = CircleShape,
                            ambientColor = Color.Black.copy(alpha = 0.35f),
                            spotColor = Color.Black.copy(alpha = 0.45f),
                        )
                        .clip(CircleShape)
                        .background(colors.surfacePillActive)
                        .clickable(onClick = onDone),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Check,
                        contentDescription = "Done",
                        tint = colors.inkOnPillActive,
                        modifier = Modifier.size(21.dp),
                    )
                }
            }
        }

        // 5. Open-tab search over the whole switcher
        AnimatedVisibility(
            visible = isTabSearchOpen,
            enter = fadeIn(animationSpec = tween(130)),
            exit = fadeOut(animationSpec = tween(110)),
            modifier = Modifier.zIndex(300f),
        ) {
            BackHandler { isTabSearchOpen = false }
            TabSearchPanel(
                tabs = if (isPrivateAperture) {
                    effectivePrivateTabs
                } else {
                    searchableTabs.filterNot { it.id in locallyClosedIds }
                },
                spaces = spaces,
                selectedTabId = selectedTabId,
                isPrivate = isPrivateAperture,
                onSelectTab = onSelectTab,
                onDismiss = { isTabSearchOpen = false },
            )
        }

        // 3b. Floating Zero-Layout-Shift Drag-to-Group Indicator Pill
        AnimatedVisibility(
            visible = activeTabDrag != null,
            enter = fadeIn(animationSpec = tween(140)),
            exit = fadeOut(animationSpec = tween(120)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 56.dp)
                .zIndex(240f),
        ) {
            val targetSpace = hoveredDropSpace
            val targetDotColor = targetSpace?.let {
                SpaceAmbientPalette.fromKeyOrHex(it.id, it.ambientHex).dotColor
            }
            SmokedGlassBox(
                shape = CircleShape,
                glassTintState = dockGlassTint,
                borderSpecular = colors.borderSpecular,
                modifier = Modifier.shadow(
                    elevation = 12.dp,
                    shape = CircleShape,
                    ambientColor = Color.Black.copy(alpha = 0.35f),
                    spotColor = Color.Black.copy(alpha = 0.45f),
                ),
            ) {
                Row(
                    modifier = Modifier
                        .background(
                            if (targetSpace != null) colors.surfacePillActive else Color.Transparent,
                        )
                        .padding(horizontal = 13.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (targetDotColor != null) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(targetDotColor),
                        )
                    }
                    Text(
                        text = if (targetSpace != null) {
                            "Move to ${targetSpace.name}"
                        } else {
                            "Drag onto a group above to move"
                        },
                        style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                        color = if (targetSpace != null) colors.inkOnPillActive else colors.inkPrimary,
                    )
                }
            }
        }

        // 4. Floating Moved Confirmation Toast above the bottom dock (with 1-tap View jump)
        AnimatedVisibility(
            visible = movedBanner != null && activeTabDrag == null,
            enter = fadeIn(animationSpec = tween(160)),
            exit = fadeOut(animationSpec = tween(180)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 86.dp)
                .zIndex(220f),
        ) {
            val banner = movedBanner
            if (banner != null) {
                val dotColor = SpaceAmbientPalette.fromKeyOrHex(banner.spaceId, banner.ambientHex).dotColor
                SmokedGlassBox(
                    shape = CircleShape,
                    glassTintState = dockGlassTint,
                    borderSpecular = colors.borderSpecular,
                    modifier = Modifier.shadow(
                        elevation = 16.dp,
                        shape = CircleShape,
                        ambientColor = Color.Black.copy(alpha = 0.4f),
                        spotColor = Color.Black.copy(alpha = 0.5f),
                    ),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Text(
                            text = "Moved to ${banner.spaceName}",
                            style = typography.controlPillLabel,
                            color = colors.inkPrimary,
                        )
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(colors.surfacePillActive)
                                .clickable {
                                    movedBanner = null
                                    onTogglePrivateMode(false)
                                    onSelectSpace(banner.spaceId)
                                }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = "View",
                                style = typography.captionMetadata.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.inkOnPillActive,
                            )
                        }
                    }
                }
            }
        }

        // 4b. Floating Undo Close Tab Pill above the bottom dock
        AnimatedVisibility(
            visible = lastClosedTabTitle != null &&
                onUndoCloseTab != null &&
                activeTabDrag == null &&
                movedBanner == null,
            enter = fadeIn(animationSpec = tween(160)) +
                scaleIn(
                    initialScale = 0.92f,
                    animationSpec = FocalMotion.smartPillSpring(),
                ),
            exit = fadeOut(animationSpec = tween(160)) +
                scaleOut(
                    targetScale = 0.94f,
                    animationSpec = FocalMotion.smartPillSpring(),
                ),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 20.dp)
                .padding(bottom = 86.dp)
                .zIndex(225f),
        ) {
            val closedTitle = displayedClosedTabTitle
            if (closedTitle != null) {
                SmokedGlassBox(
                    shape = CircleShape,
                    glassTintState = dockGlassTint,
                    borderSpecular = colors.borderSpecular,
                    modifier = Modifier
                        .testTag("undo_close_tab_pill")
                        .semantics {
                            liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite
                        }
                        .shadow(
                            elevation = 16.dp,
                            shape = CircleShape,
                            ambientColor = Color.Black.copy(alpha = 0.4f),
                            spotColor = Color.Black.copy(alpha = 0.5f),
                        ),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.Undo,
                            contentDescription = null,
                            tint = colors.inkSecondary,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = "Closed · ${closedTitle.trim().ifBlank { "Tab" }}",
                            style = typography.controlPillLabel,
                            color = colors.inkPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(colors.surfacePillActive)
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onUndoCloseTab?.invoke()
                                }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = "Undo",
                                style = typography.captionMetadata.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.inkOnPillActive,
                            )
                        }
                    }
                }
            }
        }
        }

        // 5. Floating Miniature Drag Ghost Card tracking the user's finger 1:1 in zero-inset root space
        val currentDrag = activeTabDrag
        val rootBounds = sheetRootCoords?.takeIf { it.isAttached }?.boundsInRoot()
        if (currentDrag != null && rootBounds != null) {
            TabDragGhostOverlay(
                currentDrag = currentDrag,
                rootBounds = rootBounds,
                hoveredDropSpace = hoveredDropSpace,
                tabPreviews = tabPreviews,
                spaceDropTargets = spaceDropTargets,
                dragPointerInRootState = dragPointerInRootState,
                cardGlassTint = cardGlassTint,
                isPrivateAperture = isPrivateAperture,
            )
        }
    }
}
