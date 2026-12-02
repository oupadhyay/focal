package app.focal.feature.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.focal.database.SpaceEntity
import app.focal.design.FocalGlyphs
import app.focal.design.FocalGroupedCard
import app.focal.design.FocalHairlineDivider
import app.focal.design.FocalSwitch
import app.focal.design.FocalTheme
import app.focal.design.SpaceAmbientPalette

/**
 * Custom Spaces Manager sub-page inside [GlobalSettingsSheet].
 *
 * Allows creating new Spaces, renaming, recoloring with Focal's smoked-glass swatches,
 * reordering up/down, toggling 24h Auto-Tidy, and safely deleting Spaces (with automatic
 * tab & bookmark reassignment and a 1-space minimum floor).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SpacesManagerSubPage(
    spaces: List<SpaceEntity>,
    onCreateSpace: (name: String, ambientHex: String, autoTidyEnabled: Boolean) -> Unit,
    onUpdateSpace: (spaceId: String, name: String, ambientHex: String, autoTidyEnabled: Boolean) -> Unit,
    onReorderSpaces: (orderedSpaceIds: List<String>) -> Unit,
    onDeleteSpace: (spaceId: String) -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val focusManager = LocalFocusManager.current

    var editingSpaceId by remember { mutableStateOf<String?>(null) }
    var draftName by remember { mutableStateOf("") }
    var draftHex by remember { mutableStateOf(SpaceAmbientPalette.Swatches.first().hex) }
    var draftAutoTidy by remember { mutableStateOf(true) }
    var confirmingDeleteId by remember { mutableStateOf<String?>(null) }

    val startCreate = {
        editingSpaceId = null
        draftName = ""
        draftHex = SpaceAmbientPalette.Swatches[spaces.size % SpaceAmbientPalette.Swatches.size].hex
        draftAutoTidy = true
    }

    val startEdit: (SpaceEntity) -> Unit = { space ->
        confirmingDeleteId = null
        editingSpaceId = space.id
        draftName = space.name
        draftHex = SpaceAmbientPalette.normalizeHexOrNull(space.ambientHex)
            ?: SpaceAmbientPalette.Swatches.first().hex
        draftAutoTidy = space.autoTidyEnabled
    }

    val normalizedDraftName = draftName.trim().take(24)
    val canSubmit = normalizedDraftName.isNotEmpty()
    val submitDraft = {
        if (canSubmit) {
            val targetId = editingSpaceId
            if (targetId != null) {
                onUpdateSpace(targetId, normalizedDraftName, draftHex, draftAutoTidy)
                startCreate()
            } else {
                onCreateSpace(normalizedDraftName, draftHex, draftAutoTidy)
                startCreate()
            }
            focusManager.clearFocus()
        }
    }

    // 1. Existing Spaces List (Reorder / Edit / Delete)
    SettingsSectionGroup(title = "Your Spaces (${spaces.size})") {
        FocalGroupedCard {
            if (spaces.isEmpty()) {
                Text(
                    text = "No spaces yet — create one below.",
                    style = typography.captionMetadata,
                    color = colors.inkSecondary,
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                spaces.forEachIndexed { index, space ->
                    if (index > 0) {
                        FocalHairlineDivider()
                    }
                    val dotColor = SpaceAmbientPalette.fromKeyOrHex(space.id, space.ambientHex).dotColor
                    val isConfirmingDelete = confirmingDeleteId == space.id
                    val isEditingThis = editingSpaceId == space.id
                    val canDelete = spaces.size > 1

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("spaces_manager_row_${space.id}")
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(dotColor),
                            )

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { startEdit(space) },
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = space.name,
                                    style = typography.bodyCompact.copy(
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 14.5.sp,
                                    ),
                                    color = colors.inkPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = buildString {
                                        append(if (space.autoTidyEnabled) "Auto-tidy 24h" else "Tabs kept open")
                                        if (isEditingThis) append(" · Editing")
                                    },
                                    style = typography.captionMetadata,
                                    color = colors.inkSecondary,
                                    maxLines = 1,
                                )
                            }

                            // Reorder Up / Down
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(CircleShape)
                                        .background(colors.surfacePillSubtle)
                                        .testTag("spaces_manager_move_up_${space.id}")
                                        .clickable(enabled = index > 0, role = Role.Button) {
                                            val next = spaces.map { it.id }.toMutableList()
                                            val item = next.removeAt(index)
                                            next.add(index - 1, item)
                                            onReorderSpaces(next)
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = FocalGlyphs.ChevronUp,
                                        contentDescription = "Move ${space.name} up",
                                        tint = if (index > 0) colors.inkPrimary else colors.inkFaint,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }

                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(CircleShape)
                                        .background(colors.surfacePillSubtle)
                                        .testTag("spaces_manager_move_down_${space.id}")
                                        .clickable(enabled = index < spaces.lastIndex, role = Role.Button) {
                                            val next = spaces.map { it.id }.toMutableList()
                                            val item = next.removeAt(index)
                                            next.add(index + 1, item)
                                            onReorderSpaces(next)
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = FocalGlyphs.ChevronDown,
                                        contentDescription = "Move ${space.name} down",
                                        tint = if (index < spaces.lastIndex) colors.inkPrimary else colors.inkFaint,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }

                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (isEditingThis) colors.surfacePillActive else colors.surfacePillSubtle,
                                        )
                                        .testTag("spaces_manager_edit_${space.id}")
                                        .clickable(role = Role.Button) { startEdit(space) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = FocalGlyphs.Sliders,
                                        contentDescription = "Edit ${space.name}",
                                        tint = if (isEditingThis) colors.inkOnPillActive else colors.inkSecondary,
                                        modifier = Modifier.size(13.dp),
                                    )
                                }

                                if (canDelete) {
                                    Box(
                                        modifier = Modifier
                                            .size(28.dp)
                                            .clip(CircleShape)
                                            .background(colors.surfacePillSubtle)
                                            .testTag("spaces_manager_delete_${space.id}")
                                            .clickable(role = Role.Button) {
                                                confirmingDeleteId = if (isConfirmingDelete) null else space.id
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = FocalGlyphs.Trash,
                                            contentDescription = "Delete ${space.name}",
                                            tint = colors.inkSecondary,
                                            modifier = Modifier.size(13.dp),
                                        )
                                    }
                                }
                            }
                        }

                        if (isConfirmingDelete && canDelete) {
                            val fallbackSpace = spaces.firstOrNull { it.id != space.id }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(colors.canvasBackground.copy(alpha = 0.42f))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "Delete \"${space.name}\"? Open tabs and bookmarks will move to ${fallbackSpace?.name ?: "another Space"}.",
                                    style = typography.captionMetadata,
                                    color = colors.inkSecondary,
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    SettingsPillButton(
                                        label = "Cancel",
                                        active = false,
                                        onClick = { confirmingDeleteId = null },
                                    )
                                    SettingsPillButton(
                                        label = "Delete Space",
                                        active = true,
                                        onClick = {
                                            confirmingDeleteId = null
                                            if (editingSpaceId == space.id) startCreate()
                                            onDeleteSpace(space.id)
                                        },
                                        modifier = Modifier.testTag("spaces_manager_confirm_delete_${space.id}"),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 2. Create / Edit Space Form
    SettingsSectionGroup(
        title = if (editingSpaceId != null) "Edit Space" else "Create Space",
    ) {
        FocalGroupedCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.canvasBackground.copy(alpha = 0.42f))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val selectedDot = SpaceAmbientPalette.fromKeyOrHex("", draftHex).dotColor
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(selectedDot),
                    )
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (draftName.isEmpty()) {
                            Text(
                                text = "Space name (e.g. Research, Travel)",
                                style = typography.bodyCompact,
                                color = colors.inkFaint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = draftName,
                            onValueChange = { updated -> draftName = updated.take(24) },
                            singleLine = true,
                            textStyle = typography.bodyCompact.copy(color = colors.inkPrimary),
                            cursorBrush = SolidColor(colors.inkPrimary),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Words,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(onDone = { submitDraft() }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("spaces_manager_name_input"),
                        )
                    }
                }

                // Ambient Tint Swatch Picker
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Ambient Tint",
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SpaceAmbientPalette.Swatches.forEach { swatch ->
                            val selected = draftHex.equals(swatch.hex, ignoreCase = true)
                            val dotColor = SpaceAmbientPalette.fromKeyOrHex("", swatch.hex).dotColor
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(
                                        if (selected) colors.surfacePillActive else colors.surfacePillSubtle,
                                    )
                                    .then(
                                        if (selected) {
                                            Modifier.border(1.dp, dotColor.copy(alpha = 0.85f), CircleShape)
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .testTag("spaces_manager_swatch_${swatch.label.lowercase()}")
                                    .clickable(role = Role.RadioButton) { draftHex = swatch.hex }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(9.dp)
                                        .clip(CircleShape)
                                        .background(dotColor),
                                )
                                Text(
                                    text = swatch.label,
                                    style = typography.captionMetadata.copy(
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                    color = if (selected) colors.inkOnPillActive else colors.inkPrimary,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Auto-Tidy Idle Tabs",
                            style = typography.bodyCompact.copy(fontWeight = FontWeight.Medium),
                            color = colors.inkPrimary,
                        )
                        Text(
                            text = "Archive tabs after 24 hours of inactivity",
                            style = typography.captionMetadata,
                            color = colors.inkSecondary,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    FocalSwitch(
                        checked = draftAutoTidy,
                        onCheckedChange = { draftAutoTidy = it },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (editingSpaceId != null) {
                        SettingsPillButton(
                            label = "Cancel",
                            active = false,
                            onClick = { startCreate() },
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    SettingsPillButton(
                        label = if (editingSpaceId != null) "Save Space" else "Add Space",
                        active = true,
                        enabled = canSubmit,
                        onClick = submitDraft,
                        modifier = Modifier.testTag("spaces_manager_submit"),
                    )
                }
            }
        }
    }
}
