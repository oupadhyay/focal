package app.focal.feature.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.Immutable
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalGlyphs
import app.focal.design.FocalGroupedCard
import app.focal.design.FocalHairlineDivider
import app.focal.design.FocalSwitch
import app.focal.design.FocalTheme
import app.focal.design.FocalToggleRow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Immutable
data class AdblockFilterListUiItem(
    val id: String,
    val name: String,
    val url: String,
    val isBuiltIn: Boolean,
    val enabled: Boolean,
    val ruleCount: Int = 0,
    val lastUpdatedEpochMs: Long = 0L,
    val lastError: String? = null,
)

@Immutable
data class AdblockFiltersUiState(
    val lists: List<AdblockFilterListUiItem> = emptyList(),
    val totalActiveRules: Int = 0,
    val isRefreshing: Boolean = false,
    val statusMessage: String? = null,
) {
    val enabledCount: Int
        get() = lists.count { it.enabled }
}

@Immutable
data class PasskeyStatusUiInfo(
    val androidApiLevel: Int = 34,
    val isAndroid14OrHigher: Boolean = true,
    val webViewWebAuthnSupported: Boolean = true,
    val isActiveForRegularTabs: Boolean = true,
    val hasSetOriginPermission: Boolean = true,
    val autofillEnabled: Boolean = true,
    val summaryLabel: String = "Ready",
    val detailLabel: String = "Android Credential Manager & WebView WebAuthn active for regular tabs",
)

private fun formatFilterUpdatedTime(epochMs: Long): String {
    if (epochMs <= 0L) return "Not downloaded yet"
    val formatter = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.getDefault())
    return "Updated " + Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(formatter)
}

/**
 * Adblock Filter Lists & AMP De-AMPing sub-page inside [GlobalSettingsSheet].
 */
@Composable
internal fun AdblockFiltersSubPage(
    settings: FocalBrowserSettings,
    filtersState: AdblockFiltersUiState,
    onUpdateSettings: (FocalBrowserSettings) -> Unit,
    onToggleFilterList: (listId: String, enabled: Boolean) -> Unit,
    onAddCustomFilterList: (name: String, url: String) -> Unit,
    onRemoveCustomFilterList: (listId: String) -> Unit,
    onRefreshFilterLists: () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val focusManager = LocalFocusManager.current

    var customUrlInput by remember { mutableStateOf("") }
    var customNameInput by remember { mutableStateOf("") }

    val builtInLists = remember(filtersState.lists) {
        filtersState.lists.filter { it.isBuiltIn }
    }
    val customLists = remember(filtersState.lists) {
        filtersState.lists.filter { !it.isBuiltIn }
    }

    val normalizedUrl = customUrlInput.trim()
    val canAddCustom = normalizedUrl.startsWith("https://", ignoreCase = true) &&
        !normalizedUrl.any { it.isWhitespace() }

    val submitCustomList = {
        if (canAddCustom) {
            onAddCustomFilterList(customNameInput.trim(), normalizedUrl)
            customNameInput = ""
            customUrlInput = ""
            focusManager.clearFocus()
        }
    }

    // 1. De-AMP & Sync Actions Card
    SettingsSectionGroup(title = "Link Cleaning & Filter Engine") {
        FocalGroupedCard {
            FocalToggleRow(
                title = "Unwrap AMP Links",
                subtitle = "Redirect google.com/amp and AMP CDN links directly to canonical pages",
                icon = FocalGlyphs.Shield,
                checked = settings.deAmpEnabled,
                onCheckedChange = { checked ->
                    onUpdateSettings(settings.copy(deAmpEnabled = checked))
                },
                modifier = Modifier.testTag("settings_deamp_toggle"),
            )

            FocalHairlineDivider()

            FocalToggleRow(
                title = "Auto-Update Filter Lists",
                subtitle = "Daily refresh over Wi-Fi when battery isn't low",
                icon = FocalGlyphs.Reload,
                checked = settings.autoUpdateFilterListsEnabled,
                onCheckedChange = { checked ->
                    onUpdateSettings(settings.copy(autoUpdateFilterListsEnabled = checked))
                },
                modifier = Modifier.testTag("settings_auto_update_filters_toggle"),
            )

            FocalHairlineDivider()

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    val activeRulesLabel = if (filtersState.totalActiveRules > 0) {
                        val formatted = String.format(Locale.getDefault(), "%,d", filtersState.totalActiveRules)
                        "$formatted custom rules compiled"
                    } else {
                        "Built-in core rules active"
                    }
                    Text(
                        text = activeRulesLabel,
                        style = typography.bodyCompact.copy(fontWeight = FontWeight.Medium),
                        color = colors.inkPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = filtersState.statusMessage
                            ?: "${filtersState.enabledCount} community list${if (filtersState.enabledCount == 1) "" else "s"} enabled",
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(10.dp))
                SettingsPillButton(
                    label = if (filtersState.isRefreshing) "Updating…" else "Update Lists",
                    active = true,
                    enabled = !filtersState.isRefreshing,
                    onClick = onRefreshFilterLists,
                    modifier = Modifier.testTag("adblock_refresh_lists_button"),
                )
            }
        }
    }

    // 2. Built-in Community Lists (EasyList / EasyPrivacy / uBlock / Peter Lowe)
    if (builtInLists.isNotEmpty()) {
        SettingsSectionGroup(title = "Community Filter Lists") {
            FocalGroupedCard {
                builtInLists.forEachIndexed { index, item ->
                    if (index > 0) {
                        FocalHairlineDivider()
                    }
                    FilterListRow(
                        item = item,
                        onToggle = { enabled -> onToggleFilterList(item.id, enabled) },
                        onRemove = null,
                    )
                }
            }
        }
    }

    // 3. Custom HTTPS Filter List URLs
    SettingsSectionGroup(title = "Custom Filter Lists") {
        FocalGroupedCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.canvasBackground.copy(alpha = 0.42f))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (customUrlInput.isEmpty()) {
                            Text(
                                text = "https://example.com/filters.txt",
                                style = typography.bodyCompact,
                                color = colors.inkFaint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = customUrlInput,
                            onValueChange = { customUrlInput = it },
                            singleLine = true,
                            textStyle = typography.bodyCompact.copy(color = colors.inkPrimary),
                            cursorBrush = SolidColor(colors.inkPrimary),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(onDone = { submitCustomList() }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("adblock_custom_url_input"),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.canvasBackground.copy(alpha = 0.42f))
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(modifier = Modifier.fillMaxWidth()) {
                            if (customNameInput.isEmpty()) {
                                Text(
                                    text = "Label (optional)",
                                    style = typography.captionMetadata,
                                    color = colors.inkFaint,
                                    maxLines = 1,
                                )
                            }
                            BasicTextField(
                                value = customNameInput,
                                onValueChange = { customNameInput = it.take(40) },
                                singleLine = true,
                                textStyle = typography.captionMetadata.copy(color = colors.inkPrimary),
                                cursorBrush = SolidColor(colors.inkPrimary),
                                keyboardOptions = KeyboardOptions(
                                    capitalization = KeyboardCapitalization.Words,
                                    imeAction = ImeAction.Done,
                                ),
                                keyboardActions = KeyboardActions(onDone = { submitCustomList() }),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    SettingsPillButton(
                        label = "Add",
                        active = true,
                        enabled = canAddCustom,
                        onClick = submitCustomList,
                        modifier = Modifier.testTag("adblock_add_custom_url_button"),
                    )
                }

                Text(
                    text = "Adblock Plus / EasyList / hosts syntax over HTTPS (compiled locally in Rust).",
                    style = typography.captionMetadata,
                    color = colors.inkSecondary,
                )
            }

            customLists.forEach { item ->
                FocalHairlineDivider()
                FilterListRow(
                    item = item,
                    onToggle = { enabled -> onToggleFilterList(item.id, enabled) },
                    onRemove = { onRemoveCustomFilterList(item.id) },
                )
            }
        }
    }
}

@Composable
private fun FilterListRow(
    item: AdblockFilterListUiItem,
    onToggle: (Boolean) -> Unit,
    onRemove: (() -> Unit)?,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val subtitle = remember(item.ruleCount, item.lastUpdatedEpochMs, item.lastError, item.url) {
        when {
            !item.lastError.isNullOrBlank() -> "Error · ${item.lastError}"
            item.ruleCount > 0 -> {
                val formatted = String.format(Locale.getDefault(), "%,d", item.ruleCount)
                "$formatted rules · ${formatFilterUpdatedTime(item.lastUpdatedEpochMs)}"
            }
            item.lastUpdatedEpochMs > 0L -> formatFilterUpdatedTime(item.lastUpdatedEpochMs)
            !item.isBuiltIn -> item.url.removePrefix("https://")
            else -> "Tap Update Lists to download"
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("adblock_filter_row_${item.id}")
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.name,
                style = typography.bodyCompact.copy(
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.5.sp,
                ),
                color = colors.inkPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = typography.captionMetadata,
                color = colors.inkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (onRemove != null) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(colors.surfacePillSubtle)
                    .testTag("adblock_remove_custom_${item.id}")
                    .clickable(role = Role.Button, onClick = onRemove),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = FocalGlyphs.Close,
                    contentDescription = "Remove ${item.name}",
                    tint = colors.inkSecondary,
                    modifier = Modifier.size(12.dp),
                )
            }
        }

        FocalSwitch(
            checked = item.enabled,
            onCheckedChange = onToggle,
        )
    }
}
