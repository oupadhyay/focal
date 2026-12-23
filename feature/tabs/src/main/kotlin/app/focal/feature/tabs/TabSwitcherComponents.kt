package app.focal.feature.tabs

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.design.FocalGlyphs
import app.focal.design.FocalGroupedCard
import app.focal.design.FocalHairlineDivider
import app.focal.design.FocalMotion
import app.focal.design.FocalTheme
import app.focal.design.SiteFavicon
import app.focal.design.SpaceAmbientPalette
import app.focal.sync.PeerDevicePresence
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable
internal fun TidiedTabsTray(
    visible: Boolean,
    archivedTabs: ImmutableList<TabMetadataEntity>,
    isDraggingNow: Boolean,
    onCollapseTray: () -> Unit,
    onRestoreArchivedTab: (String) -> Unit,
    onDeleteArchivedTab: (String) -> Unit,
    onClearAllArchivedTabs: () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val haptics = LocalHapticFeedback.current
    var confirmingClearAllTidied by remember(visible, archivedTabs.size) { mutableStateOf(false) }
    var showAllArchivedTabs by remember { mutableStateOf(false) }

    LaunchedEffect(visible, archivedTabs.size) {
        if (!visible || archivedTabs.size <= 8) {
            showAllArchivedTabs = false
        }
    }
    LaunchedEffect(confirmingClearAllTidied) {
        if (confirmingClearAllTidied) {
            delay(3_000L)
            confirmingClearAllTidied = false
        }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = tween(150)) +
            expandVertically(animationSpec = FocalMotion.menuSubtabSpring()),
        exit = fadeOut(animationSpec = tween(115)) +
            shrinkVertically(animationSpec = FocalMotion.menuSubtabSpring()),
    ) {
        Box(modifier = Modifier.padding(horizontal = 18.dp)) {
            FocalGroupedCard {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Tidied after 24h · Kept for 30 days",
                            style = typography.captionMetadata,
                            color = colors.inkFaint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(
                                    if (confirmingClearAllTidied) {
                                        colors.surfacePillActive
                                    } else {
                                        colors.surfacePillSubtle
                                    },
                                )
                                .testTag("tab_switcher_clear_all_tidied")
                                .clickable(
                                    enabled = !isDraggingNow,
                                    role = Role.Button,
                                ) {
                                    if (confirmingClearAllTidied) {
                                        confirmingClearAllTidied = false
                                        showAllArchivedTabs = false
                                        onCollapseTray()
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onClearAllArchivedTabs()
                                    } else {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        confirmingClearAllTidied = true
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = if (confirmingClearAllTidied) "Confirm clear" else "Clear all",
                                style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                                color = if (confirmingClearAllTidied) {
                                    colors.inkOnPillActive
                                } else {
                                    colors.inkPrimary
                                },
                                maxLines = 1,
                            )
                        }
                    }
                    val visibleArchivedTabs = if (showAllArchivedTabs) {
                        archivedTabs
                    } else {
                        archivedTabs.take(8)
                    }
                    val tidiedListScrollState = rememberScrollState()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (showAllArchivedTabs) {
                                    Modifier
                                        .heightIn(max = 260.dp)
                                        .verticalScroll(tidiedListScrollState)
                                } else {
                                    Modifier
                                },
                            ),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        visibleArchivedTabs.forEach { archived ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { onRestoreArchivedTab(archived.id) }
                                        .padding(vertical = 4.dp, horizontal = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    SiteFavicon(
                                        urlOrDomain = archived.url.ifBlank { archived.domain },
                                        allowNetworkFetch = true,
                                        size = 16.dp,
                                        cornerRadius = 4.dp,
                                    )
                                    Text(
                                        text = "${archived.domain.ifBlank { archived.url }} — ${archived.title}",
                                        style = typography.captionMetadata,
                                        color = colors.inkSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = "Restore",
                                        style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                                        color = colors.inkPrimary,
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(CircleShape)
                                        .testTag("tab_switcher_delete_tidied_${archived.id}")
                                        .clickable(role = Role.Button) {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            onDeleteArchivedTab(archived.id)
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = FocalGlyphs.Close,
                                        contentDescription = "Remove tidied tab",
                                        tint = colors.inkFaint,
                                        modifier = Modifier.size(12.dp),
                                    )
                                }
                            }
                        }
                    }
                    if (archivedTabs.size > 8) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .testTag("tab_switcher_toggle_all_tidied")
                                .clickable(role = Role.Button) {
                                    showAllArchivedTabs = !showAllArchivedTabs
                                }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = if (showAllArchivedTabs) {
                                    "Show less"
                                } else {
                                    "Show all (${archivedTabs.size})"
                                },
                                style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                                color = colors.inkSecondary,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Snoozed tabs with their return time. Tapping one brings it back now. */
@Composable
internal fun SnoozedTabsTray(
    visible: Boolean,
    snoozedTabs: ImmutableList<TabMetadataEntity>,
    formatSnoozeTime: (epochMs: Long) -> String,
    onOpenNow: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = tween(150)) +
            expandVertically(animationSpec = FocalMotion.menuSubtabSpring()),
        exit = fadeOut(animationSpec = tween(115)) +
            shrinkVertically(animationSpec = FocalMotion.menuSubtabSpring()),
    ) {
        Box(modifier = Modifier.padding(horizontal = 18.dp)) {
            FocalGroupedCard {
                Column(
                    modifier = Modifier
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Tap a tab to open it now",
                        style = typography.captionMetadata,
                        color = colors.inkFaint,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                    snoozedTabs.forEach { tab ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .testTag("tab_switcher_snoozed_${tab.id}")
                                    .clickable(role = Role.Button) { onOpenNow(tab.id) }
                                    .padding(vertical = 4.dp, horizontal = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                SiteFavicon(
                                    urlOrDomain = tab.url.ifBlank { tab.domain },
                                    allowNetworkFetch = true,
                                    size = 16.dp,
                                    cornerRadius = 4.dp,
                                )
                                Text(
                                    text = tab.title.ifBlank { tab.domain },
                                    style = typography.captionMetadata,
                                    color = colors.inkSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = tab.snoozedUntilEpochMs?.let(formatSnoozeTime).orEmpty(),
                                    style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                                    color = colors.inkPrimary,
                                    maxLines = 1,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button) { onDelete(tab.id) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = FocalGlyphs.Close,
                                    contentDescription = "Delete snoozed tab",
                                    tint = colors.inkFaint,
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun OtherDevicesTabsTray(
    visible: Boolean,
    peerDevices: ImmutableList<PeerDevicePresence>,
    onOpenPeerTab: (String) -> Unit,
    onOpenSyncSettings: (() -> Unit)?,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val peersWithTabs = remember(peerDevices) {
        peerDevices.filter { it.tabs.isNotEmpty() }
    }

    AnimatedVisibility(
        visible = visible && peersWithTabs.isNotEmpty(),
        enter = fadeIn(animationSpec = tween(150)) +
            expandVertically(animationSpec = FocalMotion.menuSubtabSpring()),
        exit = fadeOut(animationSpec = tween(115)) +
            shrinkVertically(animationSpec = FocalMotion.menuSubtabSpring()),
    ) {
        Box(
            modifier = Modifier
                .padding(horizontal = 18.dp)
                .testTag("tab_switcher_other_devices_tray"),
        ) {
            FocalGroupedCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Tabs on Other Devices",
                            style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                            color = colors.inkPrimary,
                        )
                        if (onOpenSyncSettings != null) {
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(colors.surfacePillSubtle)
                                    .testTag("tab_switcher_sync_settings_button")
                                    .clickable(role = Role.Button, onClick = onOpenSyncSettings)
                                    .padding(horizontal = 9.dp, vertical = 3.dp),
                            ) {
                                Text(
                                    text = "Sync Settings",
                                    style = typography.captionMetadata,
                                    color = colors.inkSecondary,
                                )
                            }
                        }
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        peersWithTabs.forEachIndexed { peerIdx, peer ->
                            if (peerIdx > 0) {
                                FocalHairlineDivider()
                            }
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = if (peer.isDesktop) FocalGlyphs.Laptop else FocalGlyphs.Smartphone,
                                        contentDescription = null,
                                        tint = colors.inkSecondary,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text(
                                        text = peer.deviceName,
                                        style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                                        color = colors.inkPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = "${peer.tabs.size}",
                                        style = typography.captionMetadata,
                                        color = colors.inkFaint,
                                    )
                                }

                                peer.tabs.forEach { tab ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .testTag("tab_switcher_peer_tab_${peer.senderId}_${tab.id}")
                                            .clickable(role = Role.Button) { onOpenPeerTab(tab.url) }
                                            .padding(horizontal = 4.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        SiteFavicon(
                                            urlOrDomain = tab.url,
                                            allowNetworkFetch = true,
                                            size = 16.dp,
                                            cornerRadius = 4.dp,
                                        )
                                        Text(
                                            text = tab.title.ifBlank { tab.url },
                                            style = typography.captionMetadata,
                                            color = colors.inkSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Icon(
                                            imageVector = FocalGlyphs.ExternalArrow,
                                            contentDescription = "Open tab",
                                            tint = colors.inkFaint,
                                            modifier = Modifier.size(13.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TabDragGhostOverlay(
    currentDrag: ActiveTabDragState,
    rootBounds: Rect,
    hoveredDropSpace: SpaceEntity?,
    tabPreviews: ImmutableMap<String, Bitmap>,
    spaceDropTargets: Map<String, Rect>,
    dragPointerInRootState: State<Offset>,
    cardGlassTint: State<Color>,
    isPrivateAperture: Boolean,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val density = LocalDensity.current
    val ghostWidthDp = 128.dp
    val ghostHeightDp = 168.dp
    val ghostWidthPx = with(density) { ghostWidthDp.toPx() }
    val ghostHeightPx = with(density) { ghostHeightDp.toPx() }
    val ghostScaleState = animateFloatAsState(
        targetValue = if (currentDrag.hoveredSpaceId != null) 0.78f else 0.96f,
        animationSpec = FocalMotion.smartPillSpring(),
        label = "FocalDragGhostScale",
    )
    val ghostBitmap = tabPreviews[currentDrag.tab.id]
    val ghostShape = RoundedCornerShape(20.dp)
    val ghostBorderColor = hoveredDropSpace?.let {
        SpaceAmbientPalette.fromKeyOrHex(it.id, it.ambientHex).dotColor.copy(alpha = 0.85f)
    } ?: colors.inkPrimary.copy(alpha = 0.35f)

    val minXPx = with(density) { 12.dp.toPx() }
    val maxXPx = (rootBounds.width - ghostWidthPx - minXPx).coerceAtLeast(minXPx)
    val stripBottomLocalY = spaceDropTargets.values
        .maxOfOrNull { it.bottom - rootBounds.top }
        ?: with(density) { 88.dp.toPx() }
    val minYPx = stripBottomLocalY + with(density) { 44.dp.toPx() }
    val maxYPx = (rootBounds.height - ghostHeightPx - with(density) { 24.dp.toPx() }).coerceAtLeast(minYPx)

    Box(
        modifier = Modifier
            .zIndex(300f)
            .offset {
                val pointer = dragPointerInRootState.value
                val localX = pointer.x - rootBounds.left
                val localY = pointer.y - rootBounds.top
                IntOffset(
                    x = (localX - ghostWidthPx * 0.5f).coerceIn(minXPx, maxXPx).roundToInt(),
                    y = (localY - ghostHeightPx * 0.5f).coerceIn(minYPx, maxYPx).roundToInt(),
                )
            }
            .size(width = ghostWidthDp, height = ghostHeightDp)
            .graphicsLayer {
                val scale = ghostScaleState.value
                scaleX = scale
                scaleY = scale
                alpha = 0.96f
            }
            .testTag("drag_ghost_card")
            .shadow(
                elevation = 26.dp,
                shape = ghostShape,
                ambientColor = Color.Black.copy(alpha = 0.5f),
                spotColor = Color.Black.copy(alpha = 0.6f),
            )
            .clip(ghostShape)
            .background(cardGlassTint.value)
            .border(
                width = if (currentDrag.hoveredSpaceId != null) 1.5.dp else 1.dp,
                color = ghostBorderColor,
                shape = ghostShape,
            ),
    ) {
        if (ghostBitmap != null && !ghostBitmap.isRecycled) {
            val imageBitmap = remember(ghostBitmap) { ghostBitmap.asImageBitmap() }
            Image(
                bitmap = imageBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                SiteFavicon(
                    urlOrDomain = currentDrag.tab.url.ifBlank { currentDrag.tab.domain },
                    allowNetworkFetch = !isPrivateAperture,
                    size = 32.dp,
                    cornerRadius = 8.dp,
                    isPrivate = isPrivateAperture,
                )
            }
        }

        // Compact bottom label pill on the lifted ghost card
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f)),
                    ),
                )
                .padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            SiteFavicon(
                urlOrDomain = currentDrag.tab.url.ifBlank { currentDrag.tab.domain },
                allowNetworkFetch = !isPrivateAperture,
                size = 13.dp,
                cornerRadius = 4.dp,
                isPrivate = isPrivateAperture,
            )
            Text(
                text = currentDrag.tab.title.ifBlank { currentDrag.tab.domain.ifBlank { currentDrag.tab.url } },
                style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
internal fun TabDeckCard(
    tab: TabMetadataEntity,
    pageIndex: Int,
    isFrontCard: Boolean,
    isPromotedNextCard: Boolean = false,
    isSelectedTab: Boolean,
    isPrivateAperture: Boolean,
    autoTidyEnabled: Boolean = true,
    canDragBetweenGroups: Boolean,
    isThisTabBeingDragged: Boolean,
    previewBitmap: Bitmap?,
    cardGlassTint: State<Color>,
    effectiveNowEpochMs: Long,
    dismissThresholdPx: Float,
    focusProvider: () -> Float,
    effectiveDepthProvider: (Int) -> Float = { idx -> focusProvider() - idx },
    swipeUpLiftProvider: (String) -> Float,
    onTapCard: () -> Unit,
    onCloseTab: () -> Unit,
    onLongPressDragStart: (rootPos: Offset) -> Unit,
    onLongPressDrag: (rootPos: Offset) -> Unit,
    onLongPressDragEnd: (rootPos: Offset?) -> Unit,
    onLongPressDragCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    var cardCoords by remember(tab.id) { mutableStateOf<LayoutCoordinates?>(null) }
    val latestOnLongPressDragStart = rememberUpdatedState(onLongPressDragStart)
    val latestOnLongPressDrag = rememberUpdatedState(onLongPressDrag)
    val latestOnLongPressDragEnd = rememberUpdatedState(onLongPressDragEnd)
    val latestOnLongPressDragCancel = rememberUpdatedState(onLongPressDragCancel)
    val cardShape = remember { RoundedCornerShape(26.dp) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer {
                val depth = effectiveDepthProvider(pageIndex)
                val visuals = TabDeckPhysics.computeCardVisuals(
                    depth = depth,
                    cardWidthPx = size.width,
                    density = density,
                )
                val liftY = swipeUpLiftProvider(tab.id)
                val dragDismissFraction = (-liftY / dismissThresholdPx).coerceIn(0f, 2.2f)
                val effectiveScale = visuals.scale * (1f - dragDismissFraction.coerceAtMost(1.4f) * 0.05f)

                translationX = visuals.translationX
                translationY = visuals.translationY + liftY
                scaleX = effectiveScale
                scaleY = effectiveScale
                rotationY = visuals.rotationY
                cameraDistance = 14f * density
                val liftAlpha = (1f - dragDismissFraction * 0.62f).coerceIn(0f, 1f)
                val baseAlpha = visuals.alpha * liftAlpha
                alpha = if (isThisTabBeingDragged) baseAlpha * 0.24f else baseAlpha
            },
    ) {
        // Floating Favicon + Title Header right above the card's top edge (YAB style)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceGlassSheet)
                    .border(0.5.dp, colors.borderSpecular, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                SiteFavicon(
                    urlOrDomain = tab.url.ifBlank { tab.domain },
                    allowNetworkFetch = !isPrivateAperture,
                    size = 16.dp,
                    cornerRadius = 8.dp,
                    isPrivate = isPrivateAperture,
                )
            }

            Text(
                text = tab.title.ifBlank { tab.domain.ifBlank { tab.url } },
                style = typography.bodyCompact.copy(
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.5.sp,
                ),
                color = colors.inkPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .graphicsLayer {
                        alpha = TabDeckPhysics.titleAlphaForDepth(effectiveDepthProvider(pageIndex))
                    },
            )

            if (isFrontCard || isPromotedNextCard) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .graphicsLayer {
                            alpha = TabDeckPhysics.titleAlphaForDepth(effectiveDepthProvider(pageIndex))
                        }
                        .clip(CircleShape)
                        .background(colors.surfacePillSubtle)
                        .clickable(enabled = isFrontCard, onClick = onCloseTab),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Close,
                        contentDescription = if (isFrontCard) "Close tab" else null,
                        tint = colors.inkSecondary,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }

        // Tall Portrait Live Preview Card (Tap = open/focus, Press-and-Hold = drag to Space group)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .then(if (isFrontCard) Modifier.testTag("front_tab_card") else Modifier)
                .onGloballyPositioned { coords -> cardCoords = coords }
                .shadow(
                    elevation = if (isFrontCard) 22.dp else 10.dp,
                    shape = cardShape,
                    ambientColor = Color.Black.copy(alpha = 0.45f),
                    spotColor = Color.Black.copy(alpha = 0.55f),
                )
                .clip(cardShape)
                .background(cardGlassTint.value)
                .border(
                    width = if (isSelectedTab && isFrontCard) 1.dp else 0.75.dp,
                    color = if (isSelectedTab && isFrontCard) {
                        colors.inkPrimary.copy(alpha = 0.28f)
                    } else {
                        colors.borderSpecular
                    },
                    shape = cardShape,
                )
                .drawWithContent {
                    drawContent()
                    val veilAlpha = TabDeckPhysics.computeCardVisuals(
                        depth = effectiveDepthProvider(pageIndex),
                        cardWidthPx = size.width,
                        density = density,
                    ).veilAlpha
                    if (veilAlpha > 0.005f) {
                        drawRect(color = Color.Black.copy(alpha = veilAlpha))
                    }
                }
                .clickable(onClick = onTapCard)
                .pointerInput(tab.id, isFrontCard, canDragBetweenGroups) {
                    if (!isFrontCard || !canDragBetweenGroups) return@pointerInput
                    detectTabLongPressDrag(
                        longPressTimeoutMs = 260L,
                        onDragStart = { localPos ->
                            val coords = cardCoords?.takeIf { it.isAttached } ?: return@detectTabLongPressDrag
                            latestOnLongPressDragStart.value(coords.localToRoot(localPos))
                        },
                        onDrag = { localPos ->
                            val coords = cardCoords?.takeIf { it.isAttached } ?: return@detectTabLongPressDrag
                            latestOnLongPressDrag.value(coords.localToRoot(localPos))
                        },
                        onDragEnd = { localPos ->
                            val coords = cardCoords?.takeIf { it.isAttached }
                            latestOnLongPressDragEnd.value(coords?.localToRoot(localPos))
                        },
                        onDragCancel = {
                            latestOnLongPressDragCancel.value()
                        },
                    )
                },
        ) {
            if (previewBitmap != null && !previewBitmap.isRecycled) {
                val imageBitmap = remember(previewBitmap) { previewBitmap.asImageBitmap() }
                Image(
                    bitmap = imageBitmap,
                    contentDescription = tab.title.ifBlank { tab.domain },
                    contentScale = ContentScale.Crop,
                    alignment = Alignment.TopCenter,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                OpticalFallbackTabCard(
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
internal fun TopTabGroupsStrip(
    spaces: ImmutableList<SpaceEntity>,
    activeSpaceId: String,
    tabCountBySpace: ImmutableMap<String, Int>,
    isPrivateAperture: Boolean,
    privateTabCount: Int,
    isDraggingTab: Boolean = false,
    hoveredDropSpaceId: String? = null,
    onSpacePillBoundsChanged: (spaceId: String, rectInRoot: Rect) -> Unit = { _, _ -> },
    onStripViewportBoundsChanged: (Rect) -> Unit = {},
    onSelectSpace: (String) -> Unit,
    onSelectPrivate: () -> Unit,
    onManageSpaces: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val scrollState = rememberScrollState()

    Row(
        modifier = modifier
            .onGloballyPositioned { coords ->
                onStripViewportBoundsChanged(coords.boundsInRoot())
            }
            .graphicsLayer {
                compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen
            }
            .drawWithContent {
                drawContent()
                if (scrollState.canScrollForward && size.width > 0f) {
                    drawRect(
                        brush = Brush.horizontalGradient(
                            0.0f to Color.Black,
                            0.88f to Color.Black,
                            1.0f to Color.Transparent,
                        ),
                        blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
                    )
                }
            }
            .horizontalScroll(scrollState)
            .padding(end = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        spaces.forEach { space ->
            val selected = !isPrivateAperture && space.id == activeSpaceId
            val isDropCandidate = isDraggingTab && !selected
            val isDropHovered = isDraggingTab && hoveredDropSpaceId == space.id
            val isSourceReceded = isDraggingTab && selected && hoveredDropSpaceId != null
            val dotColor = SpaceAmbientPalette.fromKeyOrHex(space.id, space.ambientHex).dotColor
            val count = tabCountBySpace[space.id] ?: 0
            val pillScale by animateFloatAsState(
                targetValue = if (isDropHovered) 1.09f else 1f,
                animationSpec = FocalMotion.smartPillSpring(),
                label = "FocalSpacePillDropScale",
            )
            val pillBg = when {
                isDropHovered -> colors.surfacePillActive
                selected && !isSourceReceded -> colors.surfacePillActive
                else -> colors.surfacePillSubtle
            }
            val pillInk = if ((selected && !isSourceReceded) || isDropHovered) {
                colors.inkOnPillActive
            } else {
                colors.inkPrimary
            }
            val countInk = if ((selected && !isSourceReceded) || isDropHovered) {
                colors.inkOnPillActive.copy(alpha = 0.72f)
            } else {
                colors.inkSecondary
            }

            Row(
                modifier = Modifier
                    .height(32.dp)
                    .onGloballyPositioned { coords ->
                        onSpacePillBoundsChanged(space.id, coords.boundsInRoot())
                    }
                    .graphicsLayer {
                        scaleX = pillScale
                        scaleY = pillScale
                        alpha = if (isSourceReceded) 0.58f else 1f
                    }
                    .clip(CircleShape)
                    .background(pillBg)
                    .then(
                        when {
                            isDropHovered -> Modifier.border(1.5.dp, dotColor.copy(alpha = 0.9f), CircleShape)
                            isDropCandidate -> Modifier.border(1.dp, dotColor.copy(alpha = 0.50f), CircleShape)
                            else -> Modifier
                        },
                    )
                    .clickable(enabled = !isDraggingTab) { onSelectSpace(space.id) }
                    .padding(horizontal = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(
                    text = space.name,
                    style = typography.controlPillLabel,
                    color = pillInk,
                    maxLines = 1,
                )
                if (count > 0) {
                    Text(
                        text = count.toString(),
                        style = typography.captionMetadata,
                        color = countInk,
                    )
                }
            }
        }

        // Private Aperture ◎ group chip (dimmed & non-droppable while moving a normal tab)
        Row(
            modifier = Modifier
                .height(32.dp)
                .graphicsLayer {
                    alpha = if (isDraggingTab) 0.35f else 1f
                }
                .clip(CircleShape)
                .background(if (isPrivateAperture) colors.surfacePillActive else colors.surfacePillSubtle)
                .clickable(enabled = !isDraggingTab, onClick = onSelectPrivate)
                .padding(horizontal = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = FocalGlyphs.Aperture,
                contentDescription = null,
                tint = if (isPrivateAperture) colors.inkOnPillActive else colors.inkSecondary,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = "Private",
                style = typography.controlPillLabel,
                color = if (isPrivateAperture) colors.inkOnPillActive else colors.inkPrimary,
                maxLines = 1,
            )
            if (privateTabCount > 0) {
                Text(
                    text = privateTabCount.toString(),
                    style = typography.captionMetadata,
                    color = if (isPrivateAperture) {
                        colors.inkOnPillActive.copy(alpha = 0.72f)
                    } else {
                        colors.inkSecondary
                    },
                )
            }
        }

        if (onManageSpaces != null) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .graphicsLayer { alpha = if (isDraggingTab) 0.35f else 1f }
                    .clip(CircleShape)
                    .background(colors.surfacePillSubtle)
                    .testTag("tab_switcher_manage_spaces")
                    .clickable(enabled = !isDraggingTab, role = Role.Button, onClick = onManageSpaces),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = FocalGlyphs.Sliders,
                    contentDescription = "Manage Spaces",
                    tint = colors.inkSecondary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

@Composable
internal fun OpticalFallbackTabCard(
    tab: TabMetadataEntity,
    nowEpochMs: Long,
    isPrivate: Boolean,
    autoTidyEnabled: Boolean = true,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.SpaceBetween,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(12.dp))

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfacePillSubtle),
                contentAlignment = Alignment.Center,
            ) {
                SiteFavicon(
                    urlOrDomain = tab.url.ifBlank { tab.domain },
                    allowNetworkFetch = !isPrivate,
                    size = 30.dp,
                    cornerRadius = 8.dp,
                )
            }
            Text(
                text = tab.title.ifBlank { tab.domain.ifBlank { tab.url } },
                style = typography.sheetTitle,
                color = colors.inkPrimary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            Text(
                text = tab.domain.ifBlank { tab.url },
                style = typography.captionMetadata,
                color = colors.inkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (tab.blockedTrackersCount > 0) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Shield,
                        contentDescription = null,
                        tint = colors.inkSecondary,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = "${tab.blockedTrackersCount} blocked",
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                    )
                }
            } else {
                Spacer(Modifier.size(1.dp))
            }

            TabTtlOrDraftBadge(
                tab = tab,
                nowEpochMs = nowEpochMs,
                isPrivate = isPrivate,
                autoTidyEnabled = autoTidyEnabled,
            )
        }
    }
}

@Composable
internal fun TabTtlOrDraftBadge(
    tab: TabMetadataEntity,
    nowEpochMs: Long,
    isPrivate: Boolean = false,
    autoTidyEnabled: Boolean = true,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography

    val icon = when {
        isPrivate -> FocalGlyphs.Aperture
        tab.hasUnsentFormDraft -> FocalGlyphs.Lock
        !autoTidyEnabled -> FocalGlyphs.Pin
        else -> FocalGlyphs.Clock
    }
    val label = when {
        isPrivate -> "Ephemeral"
        tab.hasUnsentFormDraft -> "Draft"
        !autoTidyEnabled -> "Kept"
        else -> {
            val remHours = (tab.remainingTtlMs(nowEpochMs) / (60L * 60L * 1000L)).coerceIn(1L, 24L)
            "${remHours}h"
        }
    }

    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(colors.surfacePillSubtle)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.inkSecondary,
            modifier = Modifier.size(11.dp),
        )
        Text(
            text = label,
            style = typography.captionMetadata,
            color = colors.inkSecondary,
        )
    }
}
