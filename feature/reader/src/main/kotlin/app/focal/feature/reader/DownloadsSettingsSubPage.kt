package app.focal.feature.reader

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalGlyphs
import app.focal.design.FocalGroupedCard
import app.focal.design.FocalHairlineDivider
import app.focal.design.FocalMenuRow
import app.focal.design.FocalToggleRow

@Composable
internal fun DownloadsSettingsSubPage(
    settings: FocalBrowserSettings,
    aiState: AiSettingsUiState,
    folderLabel: String,
    onUpdateSettings: (FocalBrowserSettings) -> Unit,
    onChooseFolder: () -> Unit,
    onOpenAiPage: (SettingsSubPage) -> Unit,
) {
    FocalGroupedCard {
        FocalToggleRow(
            title = "Ask Before Saving",
            subtitle = "Lets you change the name and folder first",
            icon = FocalGlyphs.Download,
            checked = settings.askBeforeSaving,
            onCheckedChange = { onUpdateSettings(settings.copy(askBeforeSaving = it)) },
            modifier = Modifier.testTag("settings_ask_before_saving"),
        )
        FocalHairlineDivider()
        FocalMenuRow(
            title = "Save To",
            subtitle = folderLabel,
            icon = FocalGlyphs.Folder,
            showChevron = true,
            onClick = onChooseFolder,
            modifier = Modifier.testTag("settings_download_folder"),
        )
        if (settings.downloadFolderUri.isNotEmpty()) {
            FocalHairlineDivider()
            FocalMenuRow(
                title = "Use Downloads Folder",
                icon = FocalGlyphs.Undo,
                onClick = { onUpdateSettings(settings.copy(downloadFolderUri = "")) },
                modifier = Modifier.testTag("settings_download_folder_reset"),
            )
        }
    }

    FocalGroupedCard {
        if (aiState.hasEverydayCloudModel) {
            FocalToggleRow(
                title = "AI File Names",
                subtitle = "Sends the file name, page title and link text to your AI provider, never the file. Off in private tabs.",
                icon = FocalGlyphs.Sparkles,
                checked = settings.aiFileNames,
                onCheckedChange = { onUpdateSettings(settings.copy(aiFileNames = it)) },
                modifier = Modifier.testTag("settings_ai_file_names"),
            )
        } else {
            val onlyReservedGemini = aiState.engineModeCloud && aiState.geminiConnected
            FocalMenuRow(
                title = "AI File Names",
                subtitle = when {
                    !aiState.engineModeCloud -> "Set AI to Cloud first"
                    onlyReservedGemini -> "Gemini is reserved for Deep Analysis"
                    else -> "Connect an AI provider first"
                },
                icon = FocalGlyphs.Sparkles,
                showChevron = true,
                onClick = {
                    val needsEngine = !aiState.engineModeCloud || onlyReservedGemini
                    onOpenAiPage(if (needsEngine) SettingsSubPage.AiEngine else SettingsSubPage.AiConnections)
                },
                modifier = Modifier.testTag("settings_ai_file_names"),
            )
        }
    }
}
