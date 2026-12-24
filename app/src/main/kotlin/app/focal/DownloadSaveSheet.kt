package app.focal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.focal.design.FocalGlyphs
import app.focal.design.FocalTheme
import app.focal.feature.spaces.formatDownloadByteSize

/** Asks for the name and folder of one download. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DownloadSaveSheet(
    prompt: DownloadPrompt,
    waitingCount: Int,
    rememberedFolders: List<DownloadFolder>,
    onPickFolder: (onPicked: (DownloadFolder) -> Unit) -> Unit,
    onAnswer: (DownloadPlan?) -> Unit,
    onCancelAll: () -> Unit,
) {
    val original = prompt.proposedName
    var name by remember(prompt) { mutableStateOf(TextFieldValue(original.base)) }
    var isEdited by remember(prompt) { mutableStateOf(false) }
    var folder by remember(prompt) { mutableStateOf(prompt.folder) }
    var picked by remember(prompt) { mutableStateOf<DownloadFolder?>(null) }
    val aiBase = prompt.aiName?.let { DownloadNaming.split(it).base }
    LaunchedEffect(aiBase) {
        if (aiBase != null && !isEdited) name = TextFieldValue(aiBase, TextRange(aiBase.length))
    }
    val finalName = DownloadNaming.withBase(original, name.text)
    val folders = (listOf(DownloadFolder.Downloads(), prompt.folder) + listOfNotNull(picked) + rememberedFolders).distinct()

    PromptScaffold(
        title = "Save File",
        message = listOfNotNull(
            prompt.sizeBytes.takeIf { it > 0L }?.let(::formatDownloadByteSize),
            prompt.sourceDomain.takeIf { it.isNotBlank() },
        ).joinToString(" · "),
        confirmLabel = "Save",
        cancelLabel = "Cancel",
        confirmEnabled = finalName != null,
        onConfirm = { finalName?.let { onAnswer(DownloadPlan(it, folder)) } },
        onCancel = { onAnswer(null) },
        extraLabel = if (waitingCount > 0) "Cancel all ${waitingCount + 1} downloads" else null,
        onExtra = onCancelAll,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            DownloadNameField(
                value = name,
                extension = original.extension,
                onValueChange = {
                    if (it.text != name.text) isEdited = true
                    name = it
                },
                onDone = { finalName?.let { onAnswer(DownloadPlan(it, folder)) } },
            )
            when {
                prompt.isNaming -> AiNameRow("Finding a name…", onClick = null)
                aiBase == null -> Unit
                name.text == aiBase -> AiNameRow("Named by AI. Use original") {
                    isEdited = true
                    name = TextFieldValue(original.base)
                }
                else -> AiNameRow("Use AI name: $aiBase") { name = TextFieldValue(aiBase) }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                folders.forEachIndexed { index, option ->
                    FolderChip(
                        label = option.label,
                        isSelected = option == folder,
                        onClick = { folder = option },
                        modifier = Modifier.testTag("download_folder_$index"),
                    )
                }
                FolderChip(
                    label = "Other Folder",
                    icon = FocalGlyphs.Folder,
                    isSelected = false,
                    onClick = {
                        onPickFolder {
                            picked = it
                            folder = it
                        }
                    },
                    modifier = Modifier.testTag("download_folder_other"),
                )
            }
        }
    }
}

/** Changes the name of a file that is already saved. */
@Composable
internal fun DownloadRenameSheet(
    fileName: String,
    onRename: (newName: String) -> Unit,
    onCancel: () -> Unit,
) {
    val original = remember(fileName) { DownloadNaming.split(fileName) }
    var name by remember(fileName) {
        mutableStateOf(TextFieldValue(original.base, TextRange(0, original.base.length)))
    }
    val finalName = DownloadNaming.withBase(original, name.text)
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    val confirm = { finalName?.let { if (it == fileName) onCancel() else onRename(it) } ?: Unit }

    PromptScaffold(
        title = "Rename File",
        message = "",
        confirmLabel = "Rename",
        cancelLabel = "Cancel",
        confirmEnabled = finalName != null,
        onConfirm = confirm,
        onCancel = onCancel,
    ) {
        DownloadNameField(
            value = name,
            extension = original.extension,
            onValueChange = { name = it },
            onDone = confirm,
            modifier = Modifier.focusRequester(focusRequester),
        )
    }
}

@Composable
private fun DownloadNameField(
    value: TextFieldValue,
    extension: String,
    onValueChange: (TextFieldValue) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val fieldFocus = remember { FocusRequester() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfacePillSubtle)
            .heightIn(min = 48.dp)
            .padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            maxLines = 3,
            textStyle = typography.bodyCompact.copy(color = colors.inkPrimary),
            cursorBrush = SolidColor(colors.inkPrimary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            modifier = modifier
                .weight(1f)
                .focusRequester(fieldFocus)
                .padding(vertical = 12.dp)
                .testTag("download_name_field")
                .semantics { contentDescription = "File name" },
        )
        if (extension.isNotEmpty()) {
            Text(
                text = extension,
                style = typography.bodyCompact,
                color = colors.inkSecondary,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        }
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .clickable(enabled = value.text.isNotEmpty(), role = Role.Button) {
                    onValueChange(TextFieldValue(""))
                    fieldFocus.requestFocus()
                },
            contentAlignment = Alignment.Center,
        ) {
            if (value.text.isNotEmpty()) {
                Icon(
                    imageVector = FocalGlyphs.Close,
                    contentDescription = "Clear name",
                    tint = colors.inkSecondary,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
    }
}

@Composable
private fun AiNameRow(label: String, onClick: (() -> Unit)?) {
    val colors = FocalTheme.colors
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .clickable(enabled = onClick != null, role = Role.Button) { onClick?.invoke() }
            .padding(horizontal = 4.dp, vertical = 8.dp)
            .testTag("download_ai_name"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = FocalGlyphs.Sparkles,
            contentDescription = null,
            tint = colors.inkSecondary,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = label,
            style = FocalTheme.typography.captionMetadata,
            color = colors.inkSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun FolderChip(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    val colors = FocalTheme.colors
    val ink = if (isSelected) colors.inkOnPillActive else colors.inkPrimary
    Row(
        modifier = modifier
            .heightIn(min = 40.dp)
            .clip(CircleShape)
            .background(if (isSelected) colors.surfacePillActive else colors.surfacePillSubtle)
            .semantics { selected = isSelected }
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) {
            Icon(imageVector = icon, contentDescription = null, tint = ink, modifier = Modifier.size(14.dp))
        }
        Text(
            text = label,
            style = FocalTheme.typography.controlPillLabel,
            color = ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
