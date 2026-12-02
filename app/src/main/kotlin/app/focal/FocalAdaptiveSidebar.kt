package app.focal

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.design.FocalGlyphs
import app.focal.design.FocalHairlineDivider
import app.focal.design.FocalMotion
import app.focal.design.FocalTheme
import app.focal.design.SiteFavicon
import app.focal.design.SpaceAmbientPalette
import app.focal.sync.PeerDevicePresence
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/**
 * Collapsible Smoked Glass Space & Tab Sidebar rendered on expanded viewports (`>= 600.dp`) —
 * unfolded foldables (including Book posture hinge alignment) and tablets.
 *
 * Strictly obeys Focal's Achromatic Smoked Glass identity: zero accent colors in chrome,
 * confining color solely to Space ambient dots.
 */
@Composable
fun FocalAdaptiveSidebar(
    spaces: ImmutableList<SpaceEntity>,
    activeSpaceId: String,
    tabCountBySpace: ImmutableMap<String, Int>,
    displayedTabs: ImmutableList<TabMetadataEntity>,
    selectedTabId: String?,
    isPrivateAperture: Boolean,
    privateTabCount: Int,
    collapsed: Boolean,
    expandedWidthDp: Dp,
    collapsedWidthDp: Dp = 56.dp,
    peerDevices: ImmutableList<PeerDevicePresence> = persistentListOf(),
    onOpenPeerTab: ((String) -> Unit)? = null,
    onToggleCollapsed: () -> Unit,
    onOpenSearch: () -> Unit,
    onNewTab: () -> Unit,
    onSelectSpace: (String) -> Unit,
    onSelectPrivate: () -> Unit,
    onManageSpaces: () -> Unit,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val targetWidth by animateDpAsState(
        targetValue = if (collapsed) collapsedWidthDp else expandedWidthDp,
        animationSpec = FocalMotion.menuSubtabSpring(),
        label = "FocalAdaptiveSidebarWidth",
    )

    Row(
        modifier = modifier
            .width(targetWidth)
            .fillMaxHeight()
            .background(
                if (isPrivateAperture) {
                    colors.surfaceGlassPrivate
                } else {
                    colors.effectiveSheetGlass
                },
            )
            .testTag("focal_adaptive_sidebar"),
    ) {
        if (collapsed) {
            CollapsedSidebarRail(
                spaces = spaces,
                activeSpaceId = activeSpaceId,
                isPrivateAperture = isPrivateAperture,
                onToggleCollapsed = onToggleCollapsed,
                onOpenSearch = onOpenSearch,
                onNewTab = onNewTab,
                onSelectSpace = onSelectSpace,
                onSelectPrivate = onSelectPrivate,
                onOpenBookmarks = onOpenBookmarks,
                onOpenSettings = onOpenSettings,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(vertical = 10.dp),
            )
        } else {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Header: Brand Aperture + Collapse Toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.Aperture,
                            contentDescription = null,
                            tint = colors.inkPrimary,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = if (isPrivateAperture) "Private" else "Focal",
                            style = typography.cardTitle,
                            color = colors.inkPrimary,
                            maxLines = 1,
                        )
                    }

                    SidebarIconPill(
                        icon = FocalGlyphs.Sidebar,
                        contentDescription = "Collapse sidebar",
                        onClick = onToggleCollapsed,
                        modifier = Modifier.testTag("adaptive_sidebar_toggle"),
                    )
                }

                // Quick Search / URL Entry Pill (`Ctrl+L`)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CircleShape)
                        .background(colors.surfacePillSubtle)
                        .testTag("adaptive_sidebar_search")
                        .clickable(role = Role.Button, onClick = onOpenSearch)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Search,
                        contentDescription = null,
                        tint = colors.inkSecondary,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = "Search or enter URL",
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }

                // Spaces List + Private Aperture + Manage Spaces
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Spaces",
                            style = typography.captionMetadata,
                            color = colors.inkFaint,
                        )
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .testTag("adaptive_sidebar_manage_spaces")
                                .clickable(role = Role.Button, onClick = onManageSpaces)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = "Manage",
                                style = typography.captionMetadata,
                                color = colors.inkSecondary,
                            )
                        }
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 196.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        spaces.forEach { space ->
                        val selected = !isPrivateAperture && space.id == activeSpaceId
                        val dotColor = SpaceAmbientPalette.fromKeyOrHex(space.id, space.ambientHex).dotColor
                        val count = tabCountBySpace[space.id] ?: 0
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selected) colors.surfacePillActive else Color.Transparent)
                                .testTag("adaptive_sidebar_space_${space.id}")
                                .clickable(role = Role.Tab) { onSelectSpace(space.id) }
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(dotColor),
                            )
                            Text(
                                text = space.name,
                                style = typography.controlPillLabel,
                                color = if (selected) colors.inkOnPillActive else colors.inkPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (count > 0) {
                                Text(
                                    text = count.toString(),
                                    style = typography.captionMetadata,
                                    color = if (selected) {
                                        colors.inkOnPillActive.copy(alpha = 0.72f)
                                    } else {
                                        colors.inkSecondary
                                    },
                                )
                            }
                        }
                    }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isPrivateAperture) colors.surfacePillActive else Color.Transparent)
                            .testTag("adaptive_sidebar_private")
                            .clickable(role = Role.Tab, onClick = onSelectPrivate)
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                            modifier = Modifier.weight(1f),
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
                }

                FocalHairlineDivider(insetStart = 4.dp)

                // Active Tabs List + New Tab Button
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Tabs (${displayedTabs.size})",
                        style = typography.captionMetadata,
                        color = colors.inkFaint,
                    )
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(colors.surfacePillSubtle)
                            .testTag("adaptive_sidebar_new_tab")
                            .clickable(role = Role.Button, onClick = onNewTab)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.Plus,
                            contentDescription = null,
                            tint = colors.inkPrimary,
                            modifier = Modifier.size(11.dp),
                        )
                        Text(
                            text = "New",
                            style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                            color = colors.inkPrimary,
                        )
                    }
                }

                var otherDevicesExpanded by remember(isPrivateAperture) { mutableStateOf(true) }
                val peersWithTabs = remember(peerDevices, isPrivateAperture) {
                    if (isPrivateAperture) emptyList() else peerDevices.filter { it.tabs.isNotEmpty() }
                }
                val totalPeerTabs = remember(peersWithTabs) { peersWithTabs.sumOf { it.tabs.size } }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(
                        items = displayedTabs,
                        key = { tab -> "sidebar_tab_${tab.id}" },
                    ) { tab ->
                        val isSelected = tab.id == selectedTabId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (isSelected) colors.surfacePillSubtle else Color.Transparent,
                                )
                                .testTag("adaptive_sidebar_tab_${tab.id}")
                                .clickable { onSelectTab(tab.id) }
                                .padding(horizontal = 8.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SiteFavicon(
                                urlOrDomain = tab.url.ifBlank { tab.domain },
                                allowNetworkFetch = !isPrivateAperture,
                                size = 16.dp,
                                cornerRadius = 4.dp,
                                isPrivate = isPrivateAperture,
                            )
                            Text(
                                text = tab.title.ifBlank { tab.domain.ifBlank { tab.url } },
                                style = typography.bodyCompact.copy(
                                    fontSize = 13.sp,
                                    fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal,
                                ),
                                color = if (isSelected) colors.inkPrimary else colors.inkSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button) { onCloseTab(tab.id) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = FocalGlyphs.Close,
                                    contentDescription = "Close ${tab.title}",
                                    tint = colors.inkFaint,
                                    modifier = Modifier.size(11.dp),
                                )
                            }
                        }
                    }

                    if (!isPrivateAperture && peersWithTabs.isNotEmpty() && onOpenPeerTab != null) {
                        item(key = "sidebar_other_devices_divider") {
                            Box(modifier = Modifier.padding(vertical = 6.dp)) {
                                FocalHairlineDivider(insetStart = 4.dp)
                            }
                        }
                        item(key = "sidebar_other_devices_header") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .testTag("adaptive_sidebar_other_devices_header")
                                    .clickable(role = Role.Button) {
                                        otherDevicesExpanded = !otherDevicesExpanded
                                    }
                                    .padding(horizontal = 6.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = FocalGlyphs.Smartphone,
                                        contentDescription = null,
                                        tint = colors.inkFaint,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = "Other Devices ($totalPeerTabs)",
                                        style = typography.captionMetadata,
                                        color = colors.inkFaint,
                                    )
                                }
                                Icon(
                                    imageVector = if (otherDevicesExpanded) {
                                        FocalGlyphs.ChevronDown
                                    } else {
                                        FocalGlyphs.ChevronRight
                                    },
                                    contentDescription = null,
                                    tint = colors.inkFaint,
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                        }
                        if (otherDevicesExpanded) {
                            peersWithTabs.forEach { peer ->
                                item(key = "sidebar_peer_header_${peer.senderId}") {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 8.dp, end = 6.dp, top = 4.dp, bottom = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(
                                            imageVector = if (peer.isDesktop) {
                                                FocalGlyphs.Laptop
                                            } else {
                                                FocalGlyphs.Smartphone
                                            },
                                            contentDescription = null,
                                            tint = colors.inkSecondary,
                                            modifier = Modifier.size(12.dp),
                                        )
                                        Text(
                                            text = peer.deviceName,
                                            style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                                            color = colors.inkSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                items(
                                    items = peer.tabs,
                                    key = { tab -> "sidebar_peer_${peer.senderId}_${tab.id}" },
                                ) { tab ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .testTag("adaptive_sidebar_peer_tab_${peer.senderId}_${tab.id}")
                                            .clickable(role = Role.Button) { onOpenPeerTab(tab.url) }
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        SiteFavicon(
                                            urlOrDomain = tab.url,
                                            allowNetworkFetch = true,
                                            size = 15.dp,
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
                                    }
                                }
                            }
                        }
                    }
                }

                FocalHairlineDivider(insetStart = 4.dp)

                // Footer Quick Utility Strip (Bookmarks · History · Downloads · Settings)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SidebarIconPill(
                        icon = FocalGlyphs.Bookmark,
                        contentDescription = "Bookmarks",
                        onClick = onOpenBookmarks,
                    )
                    SidebarIconPill(
                        icon = FocalGlyphs.Clock,
                        contentDescription = "History",
                        onClick = onOpenHistory,
                    )
                    SidebarIconPill(
                        icon = FocalGlyphs.Download,
                        contentDescription = "Downloads",
                        onClick = onOpenDownloads,
                    )
                    SidebarIconPill(
                        icon = FocalGlyphs.Sliders,
                        contentDescription = "Settings",
                        onClick = onOpenSettings,
                    )
                }
            }
        }

        // Right hairline separator between sidebar and live WebView viewport
        Box(
            modifier = Modifier
                .width(0.75.dp)
                .fillMaxHeight()
                .background(colors.borderSpecular),
        )
    }
}

@Composable
private fun CollapsedSidebarRail(
    spaces: ImmutableList<SpaceEntity>,
    activeSpaceId: String,
    isPrivateAperture: Boolean,
    onToggleCollapsed: () -> Unit,
    onOpenSearch: () -> Unit,
    onNewTab: () -> Unit,
    onSelectSpace: (String) -> Unit,
    onSelectPrivate: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SidebarIconPill(
                icon = FocalGlyphs.Sidebar,
                contentDescription = "Expand sidebar",
                onClick = onToggleCollapsed,
                modifier = Modifier.testTag("adaptive_sidebar_toggle"),
            )
            SidebarIconPill(
                icon = FocalGlyphs.Search,
                contentDescription = "Search",
                onClick = onOpenSearch,
            )
            SidebarIconPill(
                icon = FocalGlyphs.Plus,
                contentDescription = "New tab",
                onClick = onNewTab,
            )

            Spacer(Modifier.height(4.dp))

            spaces.forEach { space ->
                val selected = !isPrivateAperture && space.id == activeSpaceId
                val dotColor = SpaceAmbientPalette.fromKeyOrHex(space.id, space.ambientHex).dotColor
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(if (selected) colors.surfacePillActive else colors.surfacePillSubtle)
                        .clickable(role = Role.Tab) { onSelectSpace(space.id) },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                }
            }

            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(if (isPrivateAperture) colors.surfacePillActive else colors.surfacePillSubtle)
                    .clickable(role = Role.Tab, onClick = onSelectPrivate),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = FocalGlyphs.Aperture,
                    contentDescription = "Private Aperture",
                    tint = if (isPrivateAperture) colors.inkOnPillActive else colors.inkSecondary,
                    modifier = Modifier.size(15.dp),
                )
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SidebarIconPill(
                icon = FocalGlyphs.Bookmark,
                contentDescription = "Bookmarks",
                onClick = onOpenBookmarks,
            )
            SidebarIconPill(
                icon = FocalGlyphs.Sliders,
                contentDescription = "Settings",
                onClick = onOpenSettings,
            )
        }
    }
}

@Composable
private fun SidebarIconPill(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    Box(
        modifier = modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(colors.surfacePillSubtle)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = colors.inkPrimary,
            modifier = Modifier.size(16.dp),
        )
    }
}
