package app.focal.feature.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalGlyphs
import app.focal.design.FocalGroupedCard
import app.focal.design.FocalHairlineDivider
import app.focal.design.FocalMenuRow
import app.focal.design.FocalSwitch
import app.focal.design.FocalTheme
import app.focal.design.PageMenuAction
import app.focal.design.PageMenuCard
import app.focal.design.PageMenuLayout

/** Lets the user hide and reorder the rows of the page menu. */
@Composable
internal fun PageMenuSettingsSubPage(
    settings: FocalBrowserSettings,
    onUpdateSettings: (FocalBrowserSettings) -> Unit,
) {
    val layout = settings.pageMenuLayout
    val update = { next: PageMenuLayout -> onUpdateSettings(settings.copy(pageMenuLayout = next)) }

    PageMenuCard.entries.forEach { card ->
        SettingsSectionGroup(title = card.title) {
            FocalGroupedCard {
                val actions = layout.actions(card)
                actions.forEachIndexed { index, action ->
                    if (index > 0) FocalHairlineDivider()
                    PageMenuActionEditor(
                        action = action,
                        visible = action !in layout.hidden,
                        canMoveUp = index > 0,
                        canMoveDown = index < actions.lastIndex,
                        onMove = { up -> update(layout.moved(action, up)) },
                        onVisibleChange = { update(layout.withVisibility(action, it)) },
                    )
                }
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Settings always stays in the menu",
            style = FocalTheme.typography.captionMetadata,
            color = FocalTheme.colors.inkSecondary,
            modifier = Modifier.weight(1f),
        )
        if (layout != PageMenuLayout()) {
            SettingsPillButton(
                label = "Reset",
                active = false,
                onClick = { update(PageMenuLayout()) },
                modifier = Modifier.testTag("page_menu_layout_reset"),
            )
        }
    }
}

@Composable
private fun PageMenuActionEditor(
    action: PageMenuAction,
    visible: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMove: (up: Boolean) -> Unit,
    onVisibleChange: (Boolean) -> Unit,
) {
    FocalMenuRow(
        title = action.title,
        icon = action.icon,
        trailingContent = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MoveButton(FocalGlyphs.ChevronUp, "Move ${action.title} up", canMoveUp) { onMove(true) }
                MoveButton(FocalGlyphs.ChevronDown, "Move ${action.title} down", canMoveDown) { onMove(false) }
                Box(
                    modifier = Modifier
                        .padding(start = 6.dp)
                        .alpha(if (action.canHide) 1f else 0.35f)
                        .testTag("page_menu_visible_${action.id}")
                        .semantics { contentDescription = "Show ${action.title}" },
                ) {
                    FocalSwitch(
                        checked = visible,
                        onCheckedChange = onVisibleChange,
                        enabled = action.canHide,
                    )
                }
            }
        },
    )
}

@Composable
private fun MoveButton(
    icon: ImageVector,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = FocalTheme.colors
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(colors.surfacePillSubtle)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = if (enabled) colors.inkPrimary else colors.inkFaint,
            modifier = Modifier.size(15.dp),
        )
    }
}
