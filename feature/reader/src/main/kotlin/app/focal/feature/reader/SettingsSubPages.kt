package app.focal.feature.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.focal.database.SpaceEntity
import app.focal.design.AppChromeTheme
import app.focal.design.ExternalAppLinksMode
import app.focal.design.FocalAppIconVariant
import app.focal.design.FocalAppIconVectorPreview
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalGlyphs
import app.focal.design.FocalGroupedCard
import app.focal.design.FocalHairlineDivider
import app.focal.design.FocalMenuRow
import app.focal.design.FocalSwitch
import app.focal.design.FocalTheme
import app.focal.design.FocalToggleRow
import app.focal.design.SearchEnginePreset
import app.focal.design.SpaceAmbientPalette
import app.focal.design.highlightWhenSearched
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SearchEngineSubPage(
    settings: FocalBrowserSettings,
    onUpdateSettings: (FocalBrowserSettings) -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val focusManager = LocalFocusManager.current

    SettingsSectionGroup(title = "Default Search Engine") {
        FocalGroupedCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    SearchEnginePreset.entries.forEach { preset ->
                        val selected = settings.searchEngine == preset
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(
                                    if (selected) {
                                        colors.surfacePillActive
                                    } else {
                                        colors.inkPrimary.copy(alpha = 0.07f)
                                    },
                                )
                                .clickable {
                                    onUpdateSettings(settings.copy(searchEngine = preset))
                                }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = preset.displayName,
                                style = typography.controlPillLabel,
                                color = if (selected) {
                                    colors.inkOnPillActive
                                } else {
                                    colors.inkPrimary
                                },
                                maxLines = 1,
                            )
                        }
                    }
                }

                if (settings.searchEngine == SearchEnginePreset.CUSTOM) {
                    val template = settings.customSearchTemplate
                    val isValidTemplate = FocalBrowserSettings.isValidCustomTemplate(template)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.canvasBackground.copy(alpha = 0.42f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (template.isEmpty()) {
                                Text(
                                    text = "https://example.com/search?q=%s",
                                    style = typography.bodyCompact,
                                    color = colors.inkFaint,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = template,
                                onValueChange = { updated ->
                                    onUpdateSettings(settings.copy(customSearchTemplate = updated))
                                },
                                singleLine = true,
                                textStyle = typography.bodyCompact.copy(color = colors.inkPrimary),
                                cursorBrush = SolidColor(colors.inkPrimary),
                                keyboardOptions = KeyboardOptions(
                                    capitalization = KeyboardCapitalization.None,
                                    autoCorrectEnabled = false,
                                    keyboardType = KeyboardType.Uri,
                                    imeAction = ImeAction.Done,
                                ),
                                keyboardActions = KeyboardActions(
                                    onDone = { focusManager.clearFocus() },
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        if (template.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(colors.surfacePillSubtle)
                                    .clickable {
                                        onUpdateSettings(settings.copy(customSearchTemplate = ""))
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = FocalGlyphs.Close,
                                    contentDescription = "Clear custom template",
                                    tint = colors.inkSecondary,
                                    modifier = Modifier.size(11.dp),
                                )
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (isValidTemplate) {
                            Icon(
                                imageVector = FocalGlyphs.Check,
                                contentDescription = null,
                                tint = colors.inkPrimary,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                text = "Valid search template",
                                style = typography.captionMetadata,
                                color = colors.inkPrimary,
                            )
                        } else {
                            Text(
                                text = if (template.isBlank()) {
                                    "Use https://… and include %s where your query goes"
                                } else {
                                    "Must start with http(s)://, contain %s, and have no spaces"
                                },
                                style = typography.captionMetadata.copy(
                                    fontWeight = if (template.isBlank()) {
                                        FontWeight.Normal
                                    } else {
                                        FontWeight.Medium
                                    },
                                ),
                                color = colors.inkSecondary,
                            )
                        }
                    }
                }
            }
        }
    }

    SearchSuggestionsCard(settings = settings, onUpdateSettings = onUpdateSettings)
}

@Composable
private fun SearchSuggestionsCard(
    settings: FocalBrowserSettings,
    onUpdateSettings: (FocalBrowserSettings) -> Unit,
) {
    val supported = settings.searchEngine != SearchEnginePreset.PERPLEXITY &&
        settings.searchEngine != SearchEnginePreset.CUSTOM
    FocalGroupedCard {
        FocalToggleRow(
            title = "Search Suggestions",
            subtitle = if (supported) {
                "Sends what you type to ${settings.searchEngine.displayName}. Never in private tabs."
            } else {
                "Not available for ${settings.searchEngine.displayName}"
            },
            icon = FocalGlyphs.Search,
            checked = supported && settings.searchSuggestionsEnabled,
            enabled = supported,
            onCheckedChange = { onUpdateSettings(settings.copy(searchSuggestionsEnabled = it)) },
            modifier = Modifier.testTag("settings_search_suggestions"),
        )
        val canHideAi = settings.searchEngine.noAiUrlTemplate != null
        FocalToggleRow(
            title = "Hide AI Answers",
            subtitle = when {
                !canHideAi -> "Not available for ${settings.searchEngine.displayName}"
                settings.searchEngine == SearchEnginePreset.GOOGLE -> "Opens Google's Web results, which show links only"
                else -> "Uses ${settings.searchEngine.displayName}'s page without AI answers"
            },
            icon = FocalGlyphs.Sparkles,
            checked = canHideAi && settings.hideAiSearchAnswers,
            enabled = canHideAi,
            onCheckedChange = { onUpdateSettings(settings.copy(hideAiSearchAnswers = it)) },
            modifier = Modifier.testTag("settings_hide_ai_answers"),
        )
    }
}

@Composable
internal fun AppearanceSubPage(
    settings: FocalBrowserSettings,
    appTheme: AppChromeTheme,
    spaces: List<SpaceEntity>,
    onUpdateSettings: (FocalBrowserSettings) -> Unit,
    onUpdateAppTheme: (AppChromeTheme) -> Unit,
    onToggleSpaceAutoTidy: (spaceId: String, enabled: Boolean) -> Unit,
    onOpenSpacesManager: (() -> Unit)? = null,
    onOpenPageMenuSettings: () -> Unit = {},
    activeAppIcon: FocalAppIconVariant = FocalAppIconVariant.OBSIDIAN,
    onSelectAppIcon: ((FocalAppIconVariant) -> Unit)? = null,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography

    SettingsSectionGroup(title = "Chrome & Links") {
        FocalGroupedCard {
            Column(
                modifier = Modifier
                    .highlightWhenSearched("App Theme")
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier.size(20.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.Moon,
                            contentDescription = null,
                            tint = colors.inkSecondary,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    Text(
                        text = "App Theme",
                        style = typography.bodyCompact.copy(
                            fontWeight = FontWeight.Medium,
                            fontSize = 15.sp,
                            lineHeight = 20.sp,
                        ),
                        color = colors.inkPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "Tabs & menus",
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CircleShape)
                        .background(colors.surfacePillSubtle)
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    AppChromeTheme.entries.forEach { option ->
                        val selected = appTheme == option
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(CircleShape)
                                .background(
                                    if (selected) colors.surfacePillActive else Color.Transparent,
                                )
                                .clickable { onUpdateAppTheme(option) }
                                .padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = option.label,
                                style = typography.controlPillLabel,
                                color = if (selected) {
                                    colors.inkOnPillActive
                                } else {
                                    colors.inkSecondary
                                },
                            )
                        }
                    }
                }
            }

            FocalHairlineDivider()

            Column(
                modifier = Modifier
                    .highlightWhenSearched("Tab View")
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier.size(20.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = when (settings.tabSwitcherViewMode) {
                                app.focal.design.TabSwitcherViewMode.STACK -> FocalGlyphs.Stack
                                app.focal.design.TabSwitcherViewMode.GRID -> FocalGlyphs.Grid
                                app.focal.design.TabSwitcherViewMode.LIST -> FocalGlyphs.List
                            },
                            contentDescription = null,
                            tint = colors.inkSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    Text(
                        text = "Tab View",
                        style = typography.bodyCompact.copy(
                            fontWeight = FontWeight.Medium,
                            fontSize = 15.sp,
                            lineHeight = 20.sp,
                        ),
                        color = colors.inkPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "Tab switcher",
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CircleShape)
                        .background(colors.surfacePillSubtle)
                        .padding(3.dp)
                        .selectableGroup()
                        .testTag("settings_tab_view_selector"),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    app.focal.design.TabSwitcherViewMode.entries.forEach { mode ->
                        val selected = settings.tabSwitcherViewMode == mode
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(CircleShape)
                                .background(
                                    if (selected) colors.surfacePillActive else Color.Transparent,
                                )
                                .selectable(
                                    selected = selected,
                                    role = Role.RadioButton,
                                    onClick = {
                                        if (!selected) {
                                            onUpdateSettings(settings.copy(tabSwitcherViewMode = mode))
                                        }
                                    },
                                )
                                .testTag("settings_tab_view_${mode.id}")
                                .padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = mode.label,
                                style = typography.controlPillLabel,
                                color = if (selected) {
                                    colors.inkOnPillActive
                                } else {
                                    colors.inkSecondary
                                },
                            )
                        }
                    }
                }
            }

            FocalHairlineDivider()

            FocalToggleRow(
                title = "Hide Bar on Scroll",
                icon = FocalGlyphs.Sliders,
                checked = settings.fullHideBottomBarOnScroll,
                onCheckedChange = { checked ->
                    onUpdateSettings(settings.copy(fullHideBottomBarOnScroll = checked))
                },
            )

            FocalHairlineDivider()

            FocalToggleRow(
                title = "Zoom on Every Page",
                subtitle = "Pinch to zoom even on sites that block it",
                icon = FocalGlyphs.ZoomIn,
                checked = settings.zoomOnEveryPage,
                onCheckedChange = { onUpdateSettings(settings.copy(zoomOnEveryPage = it)) },
                modifier = Modifier.testTag("settings_zoom_on_every_page"),
            )

            FocalHairlineDivider()

            Column(
                modifier = Modifier
                    .highlightWhenSearched("Open Links in Apps")
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier.size(20.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.ExternalArrow,
                            contentDescription = null,
                            tint = colors.inkSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    Text(
                        text = "Open Links in Apps",
                        style = typography.bodyCompact.copy(
                            fontWeight = FontWeight.Medium,
                            fontSize = 15.sp,
                            lineHeight = 20.sp,
                        ),
                        color = colors.inkPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "Private always asks",
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CircleShape)
                        .background(colors.surfacePillSubtle)
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ExternalAppLinksMode.entries.forEach { mode ->
                        val selected = settings.externalAppLinksMode == mode
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(CircleShape)
                                .background(
                                    if (selected) colors.surfacePillActive else Color.Transparent,
                                )
                                .clickable {
                                    onUpdateSettings(settings.copy(externalAppLinksMode = mode))
                                }
                                .padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = mode.label,
                                style = typography.controlPillLabel,
                                color = if (selected) {
                                    colors.inkOnPillActive
                                } else {
                                    colors.inkSecondary
                                },
                            )
                        }
                    }
                }
            }
            FocalToggleRow(
                title = "Quick Window",
                subtitle = "Opens links from other apps without adding a tab",
                icon = FocalGlyphs.Smartphone,
                checked = settings.quickWindowForExternalLinks,
                onCheckedChange = { onUpdateSettings(settings.copy(quickWindowForExternalLinks = it)) },
                modifier = Modifier.testTag("settings_quick_window"),
            )

            FocalHairlineDivider()

            FocalToggleRow(
                title = "Automatic Picture-in-Picture",
                subtitle = "Keeps a fullscreen video playing when you leave",
                icon = FocalGlyphs.Pip,
                checked = settings.autoPictureInPicture,
                onCheckedChange = { onUpdateSettings(settings.copy(autoPictureInPicture = it)) },
                modifier = Modifier.testTag("settings_auto_pip"),
            )

            FocalHairlineDivider()

            FocalMenuRow(
                title = "Page Menu",
                subtitle = "Choose and reorder its actions",
                icon = FocalGlyphs.List,
                showChevron = true,
                onClick = onOpenPageMenuSettings,
                modifier = Modifier.testTag("settings_row_page_menu"),
            )
        }
    }

    if (onOpenSpacesManager != null) {
        SettingsSectionGroup(title = "Spaces") {
            FocalGroupedCard {
                FocalMenuRow(
                    title = "Manage Spaces",
                    subtitle = "${spaces.size} space${if (spaces.size == 1) "" else "s"} · Create, rename, tint & reorder",
                    icon = FocalGlyphs.Folder,
                    showChevron = true,
                    onClick = onOpenSpacesManager,
                    modifier = Modifier.testTag("settings_row_manage_spaces"),
                )
            }
        }
    }

    if (spaces.isNotEmpty()) {
        SettingsSectionGroup(title = "Tab Tidying") {
            FocalGroupedCard {
                Column(
                    modifier = Modifier
                        .highlightWhenSearched("Auto-Tidy by Category")
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier.size(20.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = FocalGlyphs.Clock,
                                contentDescription = null,
                                tint = colors.inkSecondary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(Modifier.width(14.dp))
                        Text(
                            text = "Auto-Tidy by Category",
                            style = typography.bodyCompact.copy(
                                fontWeight = FontWeight.Medium,
                                fontSize = 15.sp,
                                lineHeight = 20.sp,
                            ),
                            color = colors.inkPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "24h · Kept 30d",
                            style = typography.captionMetadata,
                            color = colors.inkSecondary,
                        )
                    }
                    Text(
                        text = "Idle tabs move to Tidied after 24h and stay restorable for 30 days. Turn off a category to keep its tabs open.",
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                        modifier = Modifier.padding(start = 34.dp),
                    )
                }

                spaces.forEach { space ->
                    FocalHairlineDivider()
                    val dotColor = SpaceAmbientPalette.fromKeyOrHex(space.id, space.ambientHex).dotColor
                    FocalToggleRow(
                        title = space.name,
                        subtitle = if (space.autoTidyEnabled) "Tidies after 24h" else "Kept open",
                        checked = space.autoTidyEnabled,
                        onCheckedChange = { checked ->
                            onToggleSpaceAutoTidy(space.id, checked)
                        },
                        modifier = Modifier.testTag("auto_tidy_space_row_${space.id}"),
                        leadingContent = {
                            Box(
                                modifier = Modifier.size(20.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(9.dp)
                                        .clip(CircleShape)
                                        .background(dotColor),
                                )
                            }
                        },
                    )
                }
            }
        }
    }

    if (onSelectAppIcon != null) {
        SettingsSectionGroup(title = "App Icon") {
            FocalGroupedCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 14.dp)
                        .selectableGroup()
                        .testTag("settings_app_icon_grid"),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    FocalAppIconVariant.entries.chunked(3).forEach { rowVariants ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            rowVariants.forEach { variant ->
                                val selected = activeAppIcon == variant
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(
                                            if (selected) {
                                                colors.surfacePillSubtle
                                            } else {
                                                Color.Transparent
                                            },
                                        )
                                        .border(
                                            width = if (selected) 1.5.dp else 1.dp,
                                            color = if (selected) {
                                                colors.inkPrimary.copy(alpha = 0.85f)
                                            } else {
                                                colors.borderSpecular
                                            },
                                            shape = RoundedCornerShape(16.dp),
                                        )
                                        .selectable(
                                            selected = selected,
                                            role = Role.RadioButton,
                                            onClick = {
                                                if (!selected) {
                                                    onSelectAppIcon(variant)
                                                }
                                            },
                                        )
                                        .testTag("settings_app_icon_${variant.id}")
                                        .padding(horizontal = 8.dp, vertical = 10.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(7.dp),
                                ) {
                                    Box(contentAlignment = Alignment.BottomEnd) {
                                        FocalAppIconVectorPreview(
                                            variant = variant,
                                            modifier = Modifier
                                                .size(52.dp)
                                                .border(
                                                    width = 0.75.dp,
                                                    color = colors.borderSpecular,
                                                    shape = RoundedCornerShape(14.dp),
                                                ),
                                        )
                                        if (selected) {
                                            Box(
                                                modifier = Modifier
                                                    .size(18.dp)
                                                    .clip(CircleShape)
                                                    .background(colors.surfacePillActive)
                                                    .testTag("settings_app_icon_selected_${variant.id}"),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    imageVector = FocalGlyphs.Check,
                                                    contentDescription = "Selected",
                                                    tint = colors.inkOnPillActive,
                                                    modifier = Modifier.size(11.dp),
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = variant.label,
                                        style = typography.captionMetadata.copy(
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                        ),
                                        color = if (selected) colors.inkPrimary else colors.inkSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    Text(
                        text = "Launcher icons refresh in ~1–2 seconds. When Android Themed icons are enabled, your wallpaper palette tints the icon automatically.",
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                        modifier = Modifier
                            .padding(horizontal = 2.dp)
                            .testTag("settings_app_icon_note"),
                    )
                }
            }
        }
    }
}

@Composable
internal fun PrivacyAndSecuritySubPage(
    settings: FocalBrowserSettings,
    biometricAvailable: Boolean,
    showClearedConfirmation: Boolean,
    adblockFiltersState: AdblockFiltersUiState = AdblockFiltersUiState(),
    passkeyStatus: PasskeyStatusUiInfo? = null,
    onUpdateSettings: (FocalBrowserSettings) -> Unit,
    onOpenAdblockFilters: (() -> Unit)? = null,
    onOpenPasskeySystemSettings: (() -> Unit)? = null,
    onClearBrowsingData: () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    var confirmingClearData by remember { mutableStateOf(false) }

    SettingsSectionGroup(title = "Tracking & Content Protection") {
        FocalGroupedCard {
            FocalToggleRow(
                title = "HTTPS-First Mode",
                subtitle = "Upgrade http:// links to HTTPS automatically and fall back silently if unsupported",
                icon = FocalGlyphs.Lock,
                checked = settings.httpsFirstEnabled,
                onCheckedChange = { checked ->
                    onUpdateSettings(settings.copy(httpsFirstEnabled = checked))
                },
                modifier = Modifier.testTag("settings_https_first_toggle"),
            )

            FocalHairlineDivider()

            FocalToggleRow(
                title = "Global Privacy Control",
                subtitle = "Ask sites not to sell or share your data (Sec-GPC: 1)",
                icon = FocalGlyphs.Shield,
                checked = settings.globalPrivacyControlEnabled,
                onCheckedChange = { checked ->
                    onUpdateSettings(settings.copy(globalPrivacyControlEnabled = checked))
                },
            )

            FocalHairlineDivider()

            FocalToggleRow(
                title = "Block Cookie Banners",
                subtitle = "Auto-reject and hide cookie consent popups",
                icon = FocalGlyphs.EyeOff,
                checked = settings.blockCookieBanners,
                onCheckedChange = { onUpdateSettings(settings.copy(blockCookieBanners = it)) },
                modifier = Modifier.testTag("settings_cookie_banners_toggle"),
            )

            FocalHairlineDivider()

            FocalToggleRow(
                title = "Unwrap AMP Links",
                subtitle = "Strip google.com/amp and AMP CDN wrappers automatically",
                icon = FocalGlyphs.ExternalArrow,
                checked = settings.deAmpEnabled,
                onCheckedChange = { checked ->
                    onUpdateSettings(settings.copy(deAmpEnabled = checked))
                },
            )

            if (onOpenAdblockFilters != null) {
                FocalHairlineDivider()
                val filterSubtitle = remember(adblockFiltersState) {
                    when {
                        adblockFiltersState.isRefreshing -> "Updating filter lists…"
                        adblockFiltersState.totalActiveRules > 0 -> {
                            val formatted = String.format(Locale.getDefault(), "%,d", adblockFiltersState.totalActiveRules)
                            "${adblockFiltersState.enabledCount} lists · $formatted custom rules"
                        }
                        adblockFiltersState.enabledCount > 0 -> {
                            "${adblockFiltersState.enabledCount} community lists selected"
                        }
                        else -> "EasyList, uBlock & custom filter URLs"
                    }
                }
                FocalMenuRow(
                    title = "Adblock Filter Lists",
                    subtitle = filterSubtitle,
                    icon = FocalGlyphs.Sliders,
                    showChevron = true,
                    onClick = onOpenAdblockFilters,
                    modifier = Modifier.testTag("settings_row_adblock_filters"),
                )
            }
        }
    }

    SettingsSectionGroup(title = "Passkeys & Private Aperture") {
        FocalGroupedCard {
            FocalToggleRow(
                title = "Passkeys & WebAuthn",
                subtitle = "Bridge Credential Manager for Bitwarden, 1Password & Google Password Manager",
                icon = FocalGlyphs.Lock,
                checked = settings.passkeysEnabled,
                onCheckedChange = { checked ->
                    onUpdateSettings(settings.copy(passkeysEnabled = checked))
                },
                modifier = Modifier.testTag("settings_passkeys_toggle"),
            )

            if (passkeyStatus != null) {
                FocalHairlineDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_passkeys_diagnostics")
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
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
                                text = "WebAuthn Status · ${passkeyStatus.summaryLabel}",
                                style = typography.bodyCompact.copy(fontWeight = FontWeight.Medium),
                                color = colors.inkPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = passkeyStatus.detailLabel,
                                style = typography.captionMetadata,
                                color = colors.inkSecondary,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    if (onOpenPasskeySystemSettings != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            SettingsPillButton(
                                label = "Passwords & Passkeys Settings",
                                active = false,
                                onClick = onOpenPasskeySystemSettings,
                                modifier = Modifier.testTag("settings_open_passkey_provider"),
                            )
                        }
                    }
                }
            }

            FocalHairlineDivider()

            FocalToggleRow(
                title = "Lock Private Tabs",
                subtitle = if (biometricAvailable) {
                    "Require biometrics or device lock"
                } else {
                    "Requires device lock or biometrics"
                },
                icon = FocalGlyphs.Fingerprint,
                checked = biometricAvailable && settings.biometricPrivateLockEnabled,
                enabled = biometricAvailable,
                onCheckedChange = { checked ->
                    if (biometricAvailable) {
                        onUpdateSettings(settings.copy(biometricPrivateLockEnabled = checked))
                    }
                },
            )

            FocalHairlineDivider()

            if (confirmingClearData) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("clear_browsing_data_confirm")
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Clear history, cookies, and cached site data?",
                        style = typography.bodyCompact.copy(fontWeight = FontWeight.Medium),
                        color = colors.inkPrimary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SettingsPillButton(
                            label = "Cancel",
                            active = false,
                            onClick = { confirmingClearData = false },
                        )
                        SettingsPillButton(
                            label = "Clear Data",
                            active = true,
                            onClick = {
                                confirmingClearData = false
                                onClearBrowsingData()
                            },
                            modifier = Modifier.testTag("clear_browsing_data_confirm_button"),
                        )
                    }
                }
            } else {
                FocalMenuRow(
                    title = "Clear Browsing Data",
                    subtitle = if (showClearedConfirmation) null else "History, cookies & site cache",
                    icon = FocalGlyphs.Trash,
                    showChevron = false,
                    onClick = { confirmingClearData = true },
                    trailingContent = if (showClearedConfirmation) {
                        {
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(colors.inkPrimary.copy(alpha = 0.08f))
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = FocalGlyphs.Check,
                                    contentDescription = null,
                                    tint = colors.inkPrimary,
                                    modifier = Modifier.size(12.dp),
                                )
                                Text(
                                    text = "Cleared",
                                    style = typography.controlPillLabel,
                                    color = colors.inkPrimary,
                                )
                            }
                        }
                    } else {
                        null
                    },
                )
            }
        }
    }
}

@Composable
internal fun AboutSubPage(
    settings: FocalBrowserSettings,
    currentVersionName: String,
    totalBlockedTrackers: Long,
    updateState: UpdateBannerState,
    onUpdateSettings: (FocalBrowserSettings) -> Unit,
    onCheckForUpdates: () -> Unit,
    onInstallUpdate: () -> Unit,
    onCancelUpdate: () -> Unit,
    onGrantInstallPermission: () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography

    SettingsSectionGroup(title = "Focal Updates") {
        FocalGroupedCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = FocalGlyphs.Aperture,
                                contentDescription = null,
                                tint = colors.inkSecondary,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "Focal v$currentVersionName",
                                style = typography.bodyCompact.copy(
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 15.sp,
                                    lineHeight = 20.sp,
                                ),
                                color = colors.inkPrimary,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (updateState is UpdateBannerState.UpToDate) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .testTag("settings_update_up_to_date_inline"),
                                ) {
                                    Text(
                                        text = "·",
                                        style = typography.captionMetadata,
                                        color = colors.inkSecondary.copy(alpha = 0.6f),
                                        maxLines = 1,
                                    )
                                    Icon(
                                        imageVector = FocalGlyphs.Check,
                                        contentDescription = null,
                                        tint = colors.inkSecondary,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text(
                                        text = "Up to date",
                                        style = typography.captionMetadata.copy(
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        color = colors.inkSecondary,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        if (totalBlockedTrackers > 0L) {
                            val formattedCount = remember(totalBlockedTrackers) {
                                String.format(Locale.getDefault(), "%,d", totalBlockedTrackers)
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(
                                    imageVector = FocalGlyphs.Shield,
                                    contentDescription = null,
                                    tint = colors.inkSecondary,
                                    modifier = Modifier.size(12.dp),
                                )
                                Text(
                                    text = if (totalBlockedTrackers == 1L) {
                                        "1 tracker blocked"
                                    } else {
                                        "$formattedCount trackers blocked"
                                    },
                                    style = typography.captionMetadata,
                                    color = colors.inkSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    when (updateState) {
                        UpdateBannerState.Idle -> {
                            Spacer(Modifier.width(8.dp))
                            SettingsPillButton(
                                label = "Check for Updates",
                                active = false,
                                onClick = onCheckForUpdates,
                            )
                        }

                        UpdateBannerState.Checking -> {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Checking GitHub…",
                                style = typography.controlPillLabel,
                                color = colors.inkSecondary,
                            )
                        }

                        is UpdateBannerState.UpToDate -> {
                            Spacer(Modifier.width(8.dp))
                            SettingsPillButton(
                                label = "Check Again",
                                active = false,
                                onClick = onCheckForUpdates,
                            )
                        }

                        is UpdateBannerState.Available,
                        is UpdateBannerState.Downloading,
                        is UpdateBannerState.Verifying,
                        is UpdateBannerState.PermissionRequired,
                        is UpdateBannerState.Installing,
                        is UpdateBannerState.Error,
                        -> Unit
                    }
                }

                when (updateState) {
                    UpdateBannerState.Idle,
                    UpdateBannerState.Checking,
                    is UpdateBannerState.UpToDate,
                    -> Unit

                    is UpdateBannerState.Available -> {
                        FocalHairlineDivider(insetStart = 0.dp)
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Update ${updateState.tagName}",
                                    style = typography.cardTitle,
                                    color = colors.inkPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                val metaLabel = remember(
                                    updateState.releaseName,
                                    updateState.tagName,
                                    updateState.sizeBytes,
                                ) {
                                    when {
                                        updateState.sizeBytes > 0L -> String.format(
                                            Locale.US,
                                            "%.1f MB",
                                            updateState.sizeBytes / (1024.0 * 1024.0),
                                        )
                                        updateState.releaseName.isNotBlank() &&
                                            !updateState.releaseName.equals(updateState.tagName, ignoreCase = true) -> {
                                            updateState.releaseName
                                        }
                                        else -> ""
                                    }
                                }
                                if (metaLabel.isNotBlank()) {
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = metaLabel,
                                        style = typography.captionMetadata,
                                        color = colors.inkSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }

                            val cleanNotes = remember(updateState.notes) {
                                updateState.notes
                                    .replace("**", "")
                                    .lineSequence()
                                    .map { it.trim() }
                                    .filter { it.isNotEmpty() }
                                    .joinToString(" · ")
                            }
                            if (cleanNotes.isNotBlank()) {
                                Text(
                                    text = cleanNotes,
                                    style = typography.captionMetadata,
                                    color = colors.inkSecondary,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                SettingsPillButton(
                                    label = if (updateState.isDownloading) {
                                        "Downloading…"
                                    } else {
                                        "Update Now"
                                    },
                                    active = true,
                                    enabled = !updateState.isDownloading,
                                    onClick = onInstallUpdate,
                                )
                            }
                        }
                    }

                    is UpdateBannerState.Downloading -> {
                        FocalHairlineDivider(insetStart = 0.dp)
                        val clampedProgress = updateState.progress.coerceIn(0f, 1f)
                        val percent = (clampedProgress * 100f).toInt()
                        val progressLabel = remember(
                            updateState.downloadedBytes,
                            updateState.totalBytes,
                            percent,
                        ) {
                            val dlMb = updateState.downloadedBytes / (1024.0 * 1024.0)
                            if (updateState.totalBytes > 0L) {
                                val totalMb = updateState.totalBytes / (1024.0 * 1024.0)
                                String.format(Locale.US, "%.1f / %.1f MB · %d%%", dlMb, totalMb, percent)
                            } else {
                                String.format(Locale.US, "%.1f MB", dlMb)
                            }
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_update_downloading"),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = "Downloading ${updateState.tagName}",
                                        style = typography.cardTitle,
                                        color = colors.inkPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = progressLabel,
                                        style = typography.captionMetadata,
                                        color = colors.inkSecondary,
                                        maxLines = 1,
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                SettingsPillButton(
                                    label = "Cancel",
                                    active = false,
                                    onClick = onCancelUpdate,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(CircleShape)
                                    .background(colors.surfacePillSubtle),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(clampedProgress.coerceAtLeast(0.03f))
                                        .fillMaxHeight()
                                        .clip(CircleShape)
                                        .background(colors.inkPrimary),
                                )
                            }
                        }
                    }

                    is UpdateBannerState.Verifying -> {
                        FocalHairlineDivider(insetStart = 0.dp)
                        Text(
                            text = "Verifying ${updateState.tagName} signature & SHA-256…",
                            style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                            color = colors.inkSecondary,
                        )
                    }

                    is UpdateBannerState.PermissionRequired -> {
                        FocalHairlineDivider(insetStart = 0.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_update_permission_required"),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Allow Focal to install updates once in Android Settings",
                                style = typography.captionMetadata,
                                color = colors.inkSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(10.dp))
                            SettingsPillButton(
                                label = "Allow Installs",
                                active = true,
                                onClick = onGrantInstallPermission,
                            )
                        }
                    }

                    is UpdateBannerState.Installing -> {
                        FocalHairlineDivider(insetStart = 0.dp)
                        Text(
                            text = "Installing ${updateState.tagName}…",
                            style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                            color = colors.inkPrimary,
                        )
                    }

                    is UpdateBannerState.Error -> {
                        FocalHairlineDivider(insetStart = 0.dp)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = updateState.message.ifBlank { "Update check failed" },
                                style = typography.captionMetadata,
                                color = colors.inkSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(10.dp))
                            SettingsPillButton(
                                label = "Retry",
                                active = false,
                                onClick = onCheckForUpdates,
                            )
                        }
                    }
                }

                FocalHairlineDivider(insetStart = 0.dp)

                Row(
                    modifier = Modifier
                        .highlightWhenSearched("Auto-Check for Updates")
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                onUpdateSettings(
                                    settings.copy(
                                        autoCheckUpdatesEnabled = !settings.autoCheckUpdatesEnabled,
                                    ),
                                )
                            },
                        )
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Auto-Check for Updates",
                            style = typography.cardTitle,
                            color = colors.inkPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "Checks GitHub Releases daily",
                            style = typography.captionMetadata,
                            color = colors.inkSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    FocalSwitch(
                        checked = settings.autoCheckUpdatesEnabled,
                        onCheckedChange = { checked ->
                            onUpdateSettings(settings.copy(autoCheckUpdatesEnabled = checked))
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun SettingsSectionGroup(
    title: String,
    content: @Composable () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    Column(
        modifier = Modifier
            .highlightWhenSearched(title)
            .fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = title,
            style = typography.captionMetadata,
            color = colors.inkSecondary,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        content()
    }
}

@Composable
internal fun SettingsPillButton(
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val bg = when {
        active -> colors.surfacePillActive
        else -> colors.inkPrimary.copy(alpha = 0.08f)
    }
    val textColor = when {
        !enabled && active -> colors.inkOnPillActive.copy(alpha = 0.65f)
        active -> colors.inkOnPillActive
        !enabled -> colors.inkFaint
        else -> colors.inkPrimary
    }

    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(bg)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = typography.controlPillLabel,
            color = textColor,
            maxLines = 1,
        )
    }
}
