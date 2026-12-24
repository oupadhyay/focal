package app.focal.feature.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.focal.design.FocalGlyphs
import app.focal.design.FocalGroupedCard
import app.focal.design.FocalHairlineDivider
import app.focal.design.FocalMenuRow
import app.focal.design.FocalTheme
import app.focal.design.FocalToggleRow

@Immutable
data class AiModelOptionUi(
    val id: String,
    val label: String,
)

@Immutable
data class AiSettingsUiState(
    val engineModeCloud: Boolean = true,
    val activeProviderId: String? = null,
    val geminiConnected: Boolean = false,
    val geminiKeyHint: String? = null,
    val geminiModelLabel: String = "Gemini 4 Hydrogen",
    val reserveGeminiForDeepAnalysis: Boolean = true,
    val geminiUsageToday: Int = 0,
    val geminiDailyLimitHint: Int = 20,
    val geminiBusy: Boolean = false,
    val geminiStatus: String? = null,
    val geminiStatusIsError: Boolean = false,
    val openRouterConnected: Boolean = false,
    val openRouterKeyHint: String? = null,
    val openRouterSelectedModelId: String = "google/gemma-4-31b-it:free",
    val openRouterPresetModels: List<AiModelOptionUi> = listOf(
        AiModelOptionUi("google/gemma-4-31b-it:free", "Gemma 4 31B"),
        AiModelOptionUi("google/gemma-4-26b-a4b-it:free", "Gemma 4 26B A4B"),
    ),
    val openRouterBusy: Boolean = false,
    val openRouterStatus: String? = null,
    val openRouterStatusIsError: Boolean = false,
    val summarySubtitle: String = "On-device only",
) {
    /** A cloud model may run without the user asking for it each time. */
    val hasEverydayCloudModel: Boolean
        get() = engineModeCloud && (openRouterConnected || (geminiConnected && !reserveGeminiForDeepAnalysis))
}

/**
 * Compact AI settings hub (`Settings › AI`) drilling into dedicated `Engine`, `Connections`,
 * and `Privacy` sub-pages.
 */
@Composable
internal fun AiSettingsHubPage(
    state: AiSettingsUiState,
    onSelectPage: (SettingsSubPage) -> Unit,
) {
    val selectedOpenRouterLabel = remember(state.openRouterSelectedModelId, state.openRouterPresetModels) {
        state.openRouterPresetModels.firstOrNull { it.id == state.openRouterSelectedModelId }?.label
            ?: state.openRouterSelectedModelId.substringAfter('/').removeSuffix(":free")
    }

    val engineSubtitle = remember(
        state.engineModeCloud,
        state.activeProviderId,
        state.openRouterConnected,
        state.geminiConnected,
        state.reserveGeminiForDeepAnalysis,
        selectedOpenRouterLabel,
    ) {
        when {
            !state.engineModeCloud -> "On-device only"
            state.openRouterConnected && (state.activeProviderId == "openrouter" || state.reserveGeminiForDeepAnalysis) ->
                "Cloud (Free) · $selectedOpenRouterLabel"
            state.geminiConnected && !state.reserveGeminiForDeepAnalysis && state.activeProviderId == "gemini" ->
                "Cloud (Free) · ${state.geminiModelLabel}"
            state.geminiConnected && state.reserveGeminiForDeepAnalysis ->
                "On-device · Hydrogen deep"
            else -> "Cloud (Free) · On-device fallback"
        }
    }

    val connectionsSubtitle = remember(
        state.openRouterConnected,
        state.geminiConnected,
        state.reserveGeminiForDeepAnalysis,
    ) {
        when {
            state.openRouterConnected && state.geminiConnected && state.reserveGeminiForDeepAnalysis ->
                "OpenRouter · Gemini (Deep)"
            state.openRouterConnected && state.geminiConnected ->
                "OpenRouter · Gemini"
            state.openRouterConnected -> "OpenRouter connected"
            state.geminiConnected && state.reserveGeminiForDeepAnalysis -> "Gemini (Deep only)"
            state.geminiConnected -> "Gemini connected"
            else -> "Connect OpenRouter or Gemini"
        }
    }

    FocalGroupedCard {
        FocalMenuRow(
            title = SettingsSubPage.AiEngine.title,
            subtitle = engineSubtitle,
            icon = FocalGlyphs.Sparkles,
            showChevron = true,
            onClick = { onSelectPage(SettingsSubPage.AiEngine) },
            modifier = Modifier.testTag("ai_settings_row_engine"),
        )

        FocalHairlineDivider()

        FocalMenuRow(
            title = SettingsSubPage.AiConnections.title,
            subtitle = connectionsSubtitle,
            icon = FocalGlyphs.Convert,
            showChevron = true,
            onClick = { onSelectPage(SettingsSubPage.AiConnections) },
            modifier = Modifier.testTag("ai_settings_row_connections"),
        )

        FocalHairlineDivider()

        FocalMenuRow(
            title = SettingsSubPage.AiPrivacy.title,
            subtitle = "Private tabs locked · KeyStore AES-256",
            icon = FocalGlyphs.Lock,
            showChevron = true,
            onClick = { onSelectPage(SettingsSubPage.AiPrivacy) },
            modifier = Modifier.testTag("ai_settings_row_privacy"),
        )
    }
}

/**
 * `Settings › AI › Engine`: controls Cloud vs On-device mode, everyday `:free` OpenRouter model
 * selection, and Gemini 4 Hydrogen Deep Analysis reservation.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AiEngineSubPage(
    state: AiSettingsUiState,
    onSetEngineModeCloud: (Boolean) -> Unit,
    onSetReserveGeminiForDeepAnalysis: (Boolean) -> Unit,
    onSelectOpenRouterModel: (String) -> Unit,
    onOpenConnections: () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val focusManager = LocalFocusManager.current

    var customModelDraft by rememberSaveable(state.openRouterSelectedModelId) {
        mutableStateOf(
            if (state.openRouterPresetModels.any { it.id == state.openRouterSelectedModelId }) {
                ""
            } else {
                state.openRouterSelectedModelId
            },
        )
    }

    // 1. Default Summarizer Engine Mode
    AiSectionGroup(title = "Summary Engine") {
        FocalGroupedCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Sparkles,
                        contentDescription = null,
                        tint = colors.inkSecondary,
                        modifier = Modifier.size(19.dp),
                    )
                    Spacer(Modifier.width(14.dp))
                    Text(
                        text = "Pinch-to-Summarize & Q&A",
                        style = typography.bodyCompact.copy(
                            fontWeight = FontWeight.Medium,
                            fontSize = 15.sp,
                            lineHeight = 20.sp,
                        ),
                        color = colors.inkPrimary,
                        modifier = Modifier.weight(1f),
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
                    listOf(true to "Cloud (Free)", false to "On-device only").forEach { (useCloud, label) ->
                        val isSelected = state.engineModeCloud == useCloud
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 38.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isSelected) colors.surfacePillActive else Color.Transparent,
                                )
                                .semantics {
                                    selected = isSelected
                                }
                                .clickable(role = Role.Tab) { onSetEngineModeCloud(useCloud) }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                style = typography.controlPillLabel,
                                color = if (isSelected) colors.inkOnPillActive else colors.inkSecondary,
                                maxLines = 1,
                            )
                        }
                    }
                }

                Text(
                    text = "Page text is only sent when you summarize or ask a follow-up. Falls back to on-device when offline.",
                    style = typography.captionMetadata,
                    color = colors.inkSecondary,
                )
            }
        }
    }

    // 2. Everyday Model (OpenRouter :free only)
    AiSectionGroup(title = "Everyday Model (OpenRouter · :free only)") {
        FocalGroupedCard(modifier = Modifier.testTag("ai_engine_model_card")) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    state.openRouterPresetModels.forEach { option ->
                        val isSelected = state.openRouterSelectedModelId == option.id
                        Box(
                            modifier = Modifier
                                .heightIn(min = 38.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isSelected) colors.surfacePillActive else colors.inkPrimary.copy(alpha = 0.08f),
                                )
                                .semantics { selected = isSelected }
                                .clickable(role = Role.RadioButton) {
                                    customModelDraft = ""
                                    onSelectOpenRouterModel(option.id)
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = option.label,
                                style = typography.controlPillLabel,
                                color = if (isSelected) colors.inkOnPillActive else colors.inkPrimary,
                                maxLines = 1,
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.canvasBackground.copy(alpha = 0.42f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (customModelDraft.isEmpty()) {
                            Text(
                                text = "Custom vendor/model:free",
                                style = typography.captionMetadata,
                                color = colors.inkFaint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = customModelDraft,
                            onValueChange = { customModelDraft = it },
                            singleLine = true,
                            textStyle = typography.captionMetadata.copy(color = colors.inkPrimary),
                            cursorBrush = SolidColor(colors.inkPrimary),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    focusManager.clearFocus()
                                    if (customModelDraft.isNotBlank()) {
                                        onSelectOpenRouterModel(customModelDraft.trim())
                                    }
                                },
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { contentDescription = "Custom free OpenRouter model ID" },
                        )
                    }
                    AiPillAction(
                        label = "Use",
                        active = false,
                        enabled = customModelDraft.isNotBlank(),
                        onClick = {
                            focusManager.clearFocus()
                            onSelectOpenRouterModel(customModelDraft.trim())
                        },
                    )
                }

                state.openRouterStatus?.takeIf { it.isNotBlank() }?.let { status ->
                    Text(
                        text = status,
                        style = typography.captionMetadata.copy(
                            fontWeight = if (state.openRouterStatusIsError) FontWeight.Medium else FontWeight.Normal,
                        ),
                        color = if (state.openRouterStatusIsError) colors.inkPrimary else colors.inkSecondary,
                    )
                }

                if (!state.openRouterConnected) {
                    AiPillAction(
                        label = "Connect OpenRouter",
                        active = false,
                        onClick = onOpenConnections,
                    )
                }
            }
        }
    }

    // 3. Deep Analysis Routing (Gemini 4 Hydrogen ~20/day)
    AiSectionGroup(title = "Deep Analysis · ${state.geminiModelLabel}") {
        FocalGroupedCard {
            FocalToggleRow(
                title = "Reserve for Deep Analysis only",
                subtitle = "Keep ~20/day free quota for one-offs; everyday summaries use OpenRouter or on-device",
                icon = FocalGlyphs.Sparkles,
                checked = state.reserveGeminiForDeepAnalysis,
                onCheckedChange = onSetReserveGeminiForDeepAnalysis,
                modifier = Modifier.testTag("ai_gemini_reserve_deep_toggle"),
            )
            FocalHairlineDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (state.geminiConnected) {
                        "${state.geminiUsageToday}/${state.geminiDailyLimitHint} deep requests used today · Resets midnight PT"
                    } else {
                        "Connect a free Google AI Studio key in Connections to unlock one-off Deep Analysis (~20/day)."
                    },
                    style = typography.captionMetadata,
                    color = colors.inkSecondary,
                )
                if (!state.geminiConnected) {
                    AiPillAction(
                        label = "Open Connections",
                        active = false,
                        onClick = onOpenConnections,
                    )
                }
            }
        }
    }
}

/**
 * `Settings › AI › Connections`: connects and manages free Google Gemini (AI Studio) and
 * OpenRouter accounts.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AiConnectionsSubPage(
    state: AiSettingsUiState,
    onSetActiveProvider: (String) -> Unit,
    onConnectGeminiKey: (String) -> Unit,
    onDisconnectGemini: () -> Unit,
    onOpenGeminiKeyPage: () -> Unit,
    onStartOpenRouterOAuth: () -> Unit,
    onConnectOpenRouterKey: (String) -> Unit,
    onDisconnectOpenRouter: () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val focusManager = LocalFocusManager.current

    var geminiKeyDraft by rememberSaveable { mutableStateOf("") }
    var openRouterKeyDraft by rememberSaveable { mutableStateOf("") }
    var showOpenRouterPasteKey by rememberSaveable { mutableStateOf(false) }
    var confirmingDisconnectGemini by remember { mutableStateOf(false) }
    var confirmingDisconnectOpenRouter by remember { mutableStateOf(false) }

    // 1. Google Gemini (Gemini 4 Hydrogen free tier — reserved for one-off Deep Analysis by default)
    AiSectionGroup(title = "Google Gemini · Deep Analysis (~20/day)") {
        FocalGroupedCard(modifier = Modifier.testTag("ai_provider_card_gemini")) {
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
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = state.geminiModelLabel,
                            style = typography.bodyCompact.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
                            color = colors.inkPrimary,
                        )
                        Text(
                            text = if (state.geminiConnected) {
                                val usagePart = "${state.geminiUsageToday}/${state.geminiDailyLimitHint} today"
                                state.geminiKeyHint?.let { "Key $it · $usagePart" } ?: "Connected · $usagePart"
                            } else {
                                "AI Studio free key · reserved for one-off deep analysis"
                            },
                            style = typography.captionMetadata,
                            color = colors.inkSecondary,
                        )
                    }
                    AiStatusChip(
                        label = when {
                            state.geminiConnected && state.reserveGeminiForDeepAnalysis -> "Deep only"
                            state.geminiConnected && state.activeProviderId == "gemini" -> "Active"
                            state.geminiConnected -> "Connected"
                            else -> "~20/day"
                        },
                        highlighted = state.geminiConnected &&
                            (state.reserveGeminiForDeepAnalysis || state.activeProviderId == "gemini"),
                    )
                }

                if (state.geminiConnected) {
                    if (confirmingDisconnectGemini) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Remove Gemini key?",
                                style = typography.captionMetadata,
                                color = colors.inkPrimary,
                                modifier = Modifier.weight(1f),
                            )
                            AiPillAction(
                                label = "Cancel",
                                active = false,
                                onClick = { confirmingDisconnectGemini = false },
                            )
                            AiPillAction(
                                label = "Remove",
                                active = true,
                                onClick = {
                                    confirmingDisconnectGemini = false
                                    onDisconnectGemini()
                                },
                            )
                        }
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (!state.reserveGeminiForDeepAnalysis && state.activeProviderId != "gemini") {
                                AiPillAction(
                                    label = "Use as everyday default",
                                    active = true,
                                    onClick = { onSetActiveProvider("gemini") },
                                )
                            }
                            AiPillAction(
                                label = "Disconnect",
                                active = false,
                                onClick = { confirmingDisconnectGemini = true },
                            )
                        }
                    }
                } else {
                    AiKeyInputField(
                        value = geminiKeyDraft,
                        onValueChange = { geminiKeyDraft = it },
                        placeholder = "Paste Google AI Studio key…",
                        contentDescriptionText = "Google AI Studio API key",
                        onSubmit = {
                            focusManager.clearFocus()
                            val key = geminiKeyDraft.trim()
                            if (key.isNotEmpty()) {
                                onConnectGeminiKey(key)
                                geminiKeyDraft = ""
                            }
                        },
                        modifier = Modifier.testTag("ai_gemini_key_input"),
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AiPillAction(
                            label = if (state.geminiBusy) "Checking…" else "Connect",
                            active = true,
                            enabled = !state.geminiBusy && geminiKeyDraft.isNotBlank(),
                            onClick = {
                                focusManager.clearFocus()
                                val key = geminiKeyDraft.trim()
                                if (key.isNotEmpty()) {
                                    onConnectGeminiKey(key)
                                    geminiKeyDraft = ""
                                }
                            },
                            modifier = Modifier.testTag("ai_gemini_connect_button"),
                        )
                        AiPillAction(
                            label = "Get free key ↗",
                            active = false,
                            onClick = onOpenGeminiKeyPage,
                            modifier = Modifier.testTag("ai_gemini_get_key_button"),
                        )
                    }
                }

                state.geminiStatus?.takeIf { it.isNotBlank() }?.let { status ->
                    Text(
                        text = status,
                        style = typography.captionMetadata.copy(
                            fontWeight = if (state.geminiStatusIsError) FontWeight.Medium else FontWeight.Normal,
                        ),
                        color = if (state.geminiStatusIsError) colors.inkPrimary else colors.inkSecondary,
                    )
                }

                Text(
                    text = "Reserved for one-off Deep Analysis (~20 req/day, resets midnight PT) on unbilled AI Studio projects. Paid Gemini models are blocked.",
                    style = typography.captionMetadata,
                    color = colors.inkSecondary,
                )
            }
        }
    }

    // 2. OpenRouter (:free models only — everyday summaries & Q&A)
    AiSectionGroup(title = "OpenRouter · Everyday Summaries (Free)") {
        FocalGroupedCard(modifier = Modifier.testTag("ai_provider_card_openrouter")) {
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
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "OpenRouter",
                            style = typography.bodyCompact.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
                            color = colors.inkPrimary,
                        )
                        Text(
                            text = if (state.openRouterConnected) {
                                state.openRouterKeyHint?.let { "Key $it" } ?: "Connected"
                            } else {
                                "Gemma 4 31B (:free) · \$0 price cap"
                            },
                            style = typography.captionMetadata,
                            color = colors.inkSecondary,
                        )
                    }
                    AiStatusChip(
                        label = when {
                            state.openRouterConnected && state.activeProviderId == "openrouter" -> "Active"
                            state.openRouterConnected -> "Connected"
                            else -> "\$0 cap"
                        },
                        highlighted = state.openRouterConnected && state.activeProviderId == "openrouter",
                    )
                }

                if (state.openRouterConnected) {
                    if (confirmingDisconnectOpenRouter) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Remove OpenRouter key?",
                                style = typography.captionMetadata,
                                color = colors.inkPrimary,
                                modifier = Modifier.weight(1f),
                            )
                            AiPillAction(
                                label = "Cancel",
                                active = false,
                                onClick = { confirmingDisconnectOpenRouter = false },
                            )
                            AiPillAction(
                                label = "Remove",
                                active = true,
                                onClick = {
                                    confirmingDisconnectOpenRouter = false
                                    onDisconnectOpenRouter()
                                },
                            )
                        }
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (state.activeProviderId != "openrouter") {
                                AiPillAction(
                                    label = "Use OpenRouter",
                                    active = true,
                                    onClick = { onSetActiveProvider("openrouter") },
                                )
                            }
                            AiPillAction(
                                label = "Disconnect",
                                active = false,
                                onClick = { confirmingDisconnectOpenRouter = true },
                            )
                        }
                    }
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AiPillAction(
                            label = if (state.openRouterBusy) "Signing in…" else "Sign in with OpenRouter",
                            active = true,
                            enabled = !state.openRouterBusy,
                            onClick = onStartOpenRouterOAuth,
                            modifier = Modifier.testTag("ai_openrouter_oauth_button"),
                        )
                        AiPillAction(
                            label = if (showOpenRouterPasteKey) "Hide key box" else "Paste key",
                            active = false,
                            onClick = { showOpenRouterPasteKey = !showOpenRouterPasteKey },
                            modifier = Modifier.testTag("ai_openrouter_paste_toggle"),
                        )
                    }

                    if (showOpenRouterPasteKey) {
                        AiKeyInputField(
                            value = openRouterKeyDraft,
                            onValueChange = { openRouterKeyDraft = it },
                            placeholder = "Paste sk-or-… key",
                            contentDescriptionText = "OpenRouter API key",
                            onSubmit = {
                                focusManager.clearFocus()
                                val key = openRouterKeyDraft.trim()
                                if (key.isNotEmpty()) {
                                    onConnectOpenRouterKey(key)
                                    openRouterKeyDraft = ""
                                }
                            },
                            modifier = Modifier.testTag("ai_openrouter_key_input"),
                        )
                        AiPillAction(
                            label = if (state.openRouterBusy) "Checking…" else "Connect key",
                            active = true,
                            enabled = !state.openRouterBusy && openRouterKeyDraft.isNotBlank(),
                            onClick = {
                                focusManager.clearFocus()
                                val key = openRouterKeyDraft.trim()
                                if (key.isNotEmpty()) {
                                    onConnectOpenRouterKey(key)
                                    openRouterKeyDraft = ""
                                }
                            },
                            modifier = Modifier.testTag("ai_openrouter_connect_button"),
                        )
                    }
                }

                state.openRouterStatus?.takeIf { it.isNotBlank() }?.let { status ->
                    Text(
                        text = status,
                        style = typography.captionMetadata.copy(
                            fontWeight = if (state.openRouterStatusIsError) FontWeight.Medium else FontWeight.Normal,
                        ),
                        color = if (state.openRouterStatusIsError) colors.inkPrimary else colors.inkSecondary,
                    )
                }
            }
        }
    }
}

/**
 * `Settings › AI › Privacy`: Private tab guardrails, hardware key sealing, and OpenRouter/Gemini
 * data-retention and ZDR disclosures with direct OpenRouter privacy settings link.
 */
@Composable
internal fun AiPrivacySubPage(
    onOpenOpenRouterPrivacyPage: () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography

    AiSectionGroup(title = "Private Tabs & Key Storage") {
        FocalGroupedCard {
            FocalToggleRow(
                title = "Ask before sending private tabs",
                subtitle = "Always on · Never remembered across pages",
                icon = FocalGlyphs.Lock,
                checked = true,
                enabled = false,
                onCheckedChange = {},
            )
            FocalHairlineDivider()
            Text(
                text = "API keys are sealed with AndroidKeyStore AES-256-GCM and excluded from device backups. Page text is only sent when you summarize or ask a follow-up.",
                style = typography.captionMetadata,
                color = colors.inkSecondary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }

    AiSectionGroup(title = "OpenRouter & Provider Retention") {
        FocalGroupedCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "OpenRouter (:free & ZDR)",
                    style = typography.bodyCompact.copy(fontWeight = FontWeight.SemiBold, fontSize = 14.sp),
                    color = colors.inkPrimary,
                )
                Text(
                    text = "Every request enforces :free and max_price = 0. Strict ZDR-only blocks some :free endpoints (Gemma 4 uses Google safety retention, no training)—adjust in OpenRouter privacy settings if needed.",
                    style = typography.captionMetadata,
                    color = colors.inkSecondary,
                )
                AiPillAction(
                    label = "OpenRouter privacy settings ↗",
                    active = false,
                    onClick = onOpenOpenRouterPrivacyPage,
                    modifier = Modifier.testTag("ai_openrouter_privacy_button"),
                )
            }
            FocalHairlineDivider(insetStart = 14.dp)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Google Gemini (AI Studio Free Tier)",
                    style = typography.bodyCompact.copy(fontWeight = FontWeight.SemiBold, fontSize = 14.sp),
                    color = colors.inkPrimary,
                )
                Text(
                    text = "Unbilled AI Studio projects are restricted to gemini-4-hydrogen (~20 req/day, resets midnight PT). Paid Gemini models are blocked.",
                    style = typography.captionMetadata,
                    color = colors.inkSecondary,
                )
            }
        }
    }
}

@Composable
private fun AiSectionGroup(
    title: String,
    content: @Composable () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    Column(
        modifier = Modifier.fillMaxWidth(),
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
private fun AiStatusChip(
    label: String,
    highlighted: Boolean,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (highlighted) colors.surfacePillActive else colors.inkPrimary.copy(alpha = 0.08f))
            .padding(horizontal = 9.dp, vertical = 4.dp),
    ) {
        Text(
            text = label,
            style = typography.captionMetadata.copy(fontWeight = FontWeight.SemiBold),
            color = if (highlighted) colors.inkOnPillActive else colors.inkSecondary,
            maxLines = 1,
        )
    }
}

@Composable
private fun AiPillAction(
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    Box(
        modifier = modifier
            .heightIn(min = 38.dp)
            .clip(CircleShape)
            .background(
                when {
                    active && enabled -> colors.surfacePillActive
                    active -> colors.inkPrimary.copy(alpha = 0.14f)
                    else -> colors.inkPrimary.copy(alpha = 0.08f)
                },
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = typography.controlPillLabel,
            color = when {
                active && enabled -> colors.inkOnPillActive
                !enabled -> colors.inkFaint
                else -> colors.inkPrimary
            },
            maxLines = 1,
        )
    }
}

@Composable
private fun AiKeyInputField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    contentDescriptionText: String,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.canvasBackground.copy(alpha = 0.42f))
            .padding(horizontal = 12.dp, vertical = 11.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) {
            Text(
                text = placeholder,
                style = typography.bodyCompact,
                color = colors.inkFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            textStyle = typography.bodyCompact.copy(color = colors.inkPrimary),
            cursorBrush = SolidColor(colors.inkPrimary),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onSubmit() }),
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = contentDescriptionText },
        )
    }
}
