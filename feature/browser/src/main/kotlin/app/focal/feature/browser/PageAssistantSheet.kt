package app.focal.feature.browser

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.focal.ai.GroundedPageSummary
import app.focal.ai.cloud.AssistantBlock
import app.focal.ai.cloud.ParsedAssistantResponse
import app.focal.design.FocalGeometry
import app.focal.design.FocalGlyphs
import app.focal.design.FocalGroupedCard
import app.focal.design.FocalSheetGrabber
import app.focal.design.FocalTheme
import app.focal.design.consumeClicks
import app.focal.design.focalSheetEntrance
import app.focal.design.shaders.SmokedGlassBox

@Immutable
data class AssistantTurnUi(
    val id: Int,
    val question: String,
    val response: ParsedAssistantResponse = ParsedAssistantResponse.EMPTY,
    val isStreaming: Boolean = false,
    val error: String? = null,
    val engineBadge: String? = null,
)

enum class AssistantNoticeAction {
    NONE,
    RETRY,
    OPEN_AI_SETTINGS,
    OPEN_OPENROUTER_PRIVACY,
}

@Immutable
data class PageAssistantUiState(
    val pageTitle: String = "",
    val pageDomain: String = "",
    val paragraphCount: Int = 0,
    val wasTruncated: Boolean = false,
    val engineLabel: String = "On-device",
    val isCloud: Boolean = false,
    val isDeepAnalysis: Boolean = false,
    val canRunDeepAnalysis: Boolean = false,
    val geminiUsageToday: Int = 0,
    val geminiDailyLimitHint: Int = 20,
    val canToggleOneOffHydrogenFollowUp: Boolean = false,
    val useHydrogenForNextFollowUp: Boolean = false,
    val followUpPlaceholder: String = "Ask a follow-up…",
    val phase: Phase = Phase.LOADING,
    val cloudSummary: ParsedAssistantResponse? = null,
    val localSummary: GroundedPageSummary? = null,
    val notice: String? = null,
    val noticeActionLabel: String? = null,
    val noticeAction: AssistantNoticeAction = AssistantNoticeAction.NONE,
    val turns: List<AssistantTurnUi> = emptyList(),
    val suggestedQuestions: List<String> = emptyList(),
    val canAskFollowUp: Boolean = false,
    val isAnswering: Boolean = false,
    val hasConnectedProvider: Boolean = false,
    val showConnectPrompt: Boolean = false,
    val privateConsentProviderLabel: String? = null,
    val canSwitchToOnDevice: Boolean = false,
    val isCollapsedForCitation: Boolean = false,
    val activeCitationParaId: Int? = null,
) {
    enum class Phase {
        EXTRACTING,
        LOADING,
        STREAMING,
        READY,
        ERROR,
    }
}

/**
 * Screen 04 · Smoked Glass Page Summary & Grounded Follow-Up Q&A Sheet.
 *
 * Supports:
 * - Free cloud models (OpenRouter Gemma 4 31B `:free` for everyday summaries & Q&A, plus
 *   one-off Gemini 4 Hydrogen Deep Analysis to preserve the ~20/day free tier) with streaming
 *   TL;DR, structured bullets, clickable `§N` paragraph citations, and multi-turn follow-up Q&A.
 * - Instant on-device summary fallback when offline, unconfigured, or on error.
 * - Zero-leak Private tab consent: always summarizes on-device first and asks once per page.
 * - Non-destructive citation inspection: tapping a `§N` citation collapses the sheet into a compact
 *   peek bar so the user can verify the highlighted source paragraph without losing their thread.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PageAssistantSheet(
    state: PageAssistantUiState,
    onJumpToParagraph: (paraId: Int) -> Unit,
    onRestoreFromCitation: () -> Unit,
    onAskFollowUp: (String) -> Unit,
    onRetry: () -> Unit,
    onRetryTurn: (Int) -> Unit,
    onUseOnDevice: () -> Unit,
    onConsentPrivateCloudOnce: () -> Unit,
    onDeclinePrivateCloud: () -> Unit,
    onOpenAiSettings: () -> Unit,
    onOpenOpenRouterPrivacy: () -> Unit,
    onDismissConnectPrompt: () -> Unit,
    onDismiss: () -> Unit,
    onRunDeepAnalysis: () -> Unit = {},
    onToggleOneOffHydrogenFollowUp: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val sheetTint = rememberUpdatedState(colors.effectiveSheetGlass)

    if (state.isCollapsedForCitation) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            SmokedGlassBox(
                shape = CircleShape,
                glassTintState = sheetTint,
                borderSpecular = colors.borderSpecular,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("assistant_citation_peek_bar")
                    .consumeClicks(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clickable(
                            role = Role.Button,
                            onClick = onRestoreFromCitation,
                        )
                        .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Sparkles,
                        contentDescription = null,
                        tint = colors.inkPrimary,
                        modifier = Modifier.size(16.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Back to summary",
                            style = typography.bodyCompact.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.inkPrimary,
                            maxLines = 1,
                        )
                        state.activeCitationParaId?.let { paraId ->
                            Text(
                                text = "Viewing source §${paraId + 1}",
                                style = typography.captionMetadata,
                                color = colors.inkSecondary,
                                maxLines = 1,
                            )
                        }
                    }
                    Icon(
                        imageVector = FocalGlyphs.ChevronUp,
                        contentDescription = null,
                        tint = colors.inkSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.Close,
                            contentDescription = "Close summary",
                            tint = colors.inkSecondary,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            }
        }
        return
    }

    val listState = rememberLazyListState()
    var questionDraft by rememberSaveable { mutableStateOf("") }
    var previousTurnCount by remember { mutableStateOf(state.turns.size) }
    val focusManager = LocalFocusManager.current

    // Auto-scroll only when a new Q&A turn is appended (never jump on open or citation restore).
    LaunchedEffect(state.turns.size) {
        if (state.turns.size > previousTurnCount) {
            val targetIndex = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
            listState.animateScrollToItem(targetIndex)
        }
        previousTurnCount = state.turns.size
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.52f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = "Dismiss summary",
                    onClick = onDismiss,
                ),
        )
        SmokedGlassBox(
            shape = FocalGeometry.SheetOuterShape,
            glassTintState = sheetTint,
            borderSpecular = colors.borderSpecular,
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .padding(horizontal = 10.dp)
                .navigationBarsPadding()
                .imePadding()
                .padding(bottom = 10.dp)
                .testTag("page_assistant_sheet")
                .focalSheetEntrance(riseDp = 18.dp)
                .consumeClicks(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FocalSheetGrabber(modifier = Modifier.align(Alignment.CenterHorizontally))

                // Header: clickable provider badge (opens Settings › AI) + 48dp Close button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .heightIn(min = 36.dp)
                            .clip(CircleShape)
                            .background(colors.surfacePillSubtle)
                            .testTag("assistant_engine_badge")
                            .clickable(
                                role = Role.Button,
                                onClickLabel = "Open AI settings",
                                onClick = onOpenAiSettings,
                            )
                            .padding(horizontal = 11.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.Sparkles,
                            contentDescription = null,
                            tint = colors.inkPrimary,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = state.engineLabel,
                            style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                            color = colors.inkPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(
                            imageVector = FocalGlyphs.Sliders,
                            contentDescription = null,
                            tint = colors.inkSecondary,
                            modifier = Modifier.size(12.dp),
                        )
                    }

                    Spacer(Modifier.width(8.dp))

                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .testTag("assistant_close_button")
                            .clickable(role = Role.Button, onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(colors.surfacePillSubtle),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = FocalGlyphs.Close,
                                contentDescription = "Close summary",
                                tint = colors.inkSecondary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }

                // Scrollable summary + Q&A thread
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(bottom = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Page title + metadata line
                    if (state.pageTitle.isNotBlank() || state.pageDomain.isNotBlank()) {
                        item(key = "page_header") {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (state.pageTitle.isNotBlank()) {
                                    Text(
                                        text = state.pageTitle,
                                        style = typography.cardTitle.copy(fontWeight = FontWeight.SemiBold),
                                        color = colors.inkPrimary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.semantics { heading() },
                                    )
                                }
                                val meta = buildList {
                                    if (state.pageDomain.isNotBlank()) add(state.pageDomain)
                                    if (state.paragraphCount > 0) add("${state.paragraphCount} blocks")
                                    if (state.wasTruncated) add("Long page trimmed")
                                }.joinToString(" · ")
                                if (meta.isNotEmpty()) {
                                    Text(
                                        text = meta,
                                        style = typography.captionMetadata,
                                        color = colors.inkSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    // Private tab one-tap per-page cloud consent card
                    val privateProvider = state.privateConsentProviderLabel
                    if (privateProvider != null) {
                        item(key = "private_consent") {
                            FocalGroupedCard(
                                modifier = Modifier.testTag("assistant_private_consent_card"),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(
                                            imageVector = FocalGlyphs.Lock,
                                            contentDescription = null,
                                            tint = colors.inkPrimary,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = "Private tab · Send once to $privateProvider?",
                                            style = typography.bodyCompact.copy(fontWeight = FontWeight.SemiBold),
                                            color = colors.inkPrimary,
                                        )
                                    }
                                    Text(
                                        text = "Focal keeps private pages on-device unless you allow this page. Choice is never remembered.",
                                        style = typography.captionMetadata,
                                        color = colors.inkSecondary,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        AssistantActionButton(
                                            label = "Stay on-device",
                                            primary = false,
                                            onClick = onDeclinePrivateCloud,
                                            modifier = Modifier.weight(1f),
                                        )
                                        AssistantActionButton(
                                            label = "Send once",
                                            primary = true,
                                            onClick = onConsentPrivateCloudOnce,
                                            modifier = Modifier
                                                .weight(1f)
                                                .testTag("assistant_private_send_once"),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Inline status / error notice banner
                    val noticeText = state.notice
                    if (!noticeText.isNullOrBlank()) {
                        item(key = "notice_banner") {
                            FocalGroupedCard(
                                modifier = Modifier
                                    .testTag("assistant_notice_banner")
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = noticeText,
                                        style = typography.captionMetadata,
                                        color = colors.inkPrimary,
                                    )
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        val actionLabel = state.noticeActionLabel
                                        if (!actionLabel.isNullOrBlank() && state.noticeAction != AssistantNoticeAction.NONE) {
                                            AssistantSmallPill(
                                                label = actionLabel,
                                                active = true,
                                                onClick = {
                                                    when (state.noticeAction) {
                                                        AssistantNoticeAction.RETRY -> onRetry()
                                                        AssistantNoticeAction.OPEN_AI_SETTINGS -> onOpenAiSettings()
                                                        AssistantNoticeAction.OPEN_OPENROUTER_PRIVACY -> onOpenOpenRouterPrivacy()
                                                        AssistantNoticeAction.NONE -> Unit
                                                    }
                                                },
                                            )
                                        }
                                        if (state.canSwitchToOnDevice && state.isCloud) {
                                            AssistantSmallPill(
                                                label = "Use on-device",
                                                active = false,
                                                onClick = onUseOnDevice,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Primary summary area: loading skeleton, cloud blocks, or on-device bullets
                    when {
                        (state.phase == PageAssistantUiState.Phase.EXTRACTING ||
                            state.phase == PageAssistantUiState.Phase.LOADING) &&
                            state.cloudSummary == null &&
                            state.localSummary == null -> {
                            item(key = "loading_skeleton") {
                                AssistantLoadingCard(
                                    headline = when {
                                        state.phase == PageAssistantUiState.Phase.EXTRACTING -> "Reading page…"
                                        state.isDeepAnalysis -> "Running deep analysis with Hydrogen…"
                                        state.isCloud -> "Summarizing with ${state.engineLabel}…"
                                        else -> "Summarizing on-device…"
                                    },
                                    subtitle = if (state.paragraphCount > 0) {
                                        "Grounded to ${state.paragraphCount} source blocks"
                                    } else {
                                        "Extracting article structure"
                                    },
                                )
                            }
                        }

                        state.cloudSummary != null && !state.cloudSummary.isEmpty -> {
                            item(key = "cloud_summary_blocks") {
                                AssistantBlocksContent(
                                    blocks = state.cloudSummary.blocks,
                                    isStreaming = state.phase == PageAssistantUiState.Phase.STREAMING,
                                    onJumpToParagraph = onJumpToParagraph,
                                )
                            }
                        }

                        state.localSummary != null -> {
                            item(key = "local_summary_bullets") {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    state.localSummary.bullets.forEach { bullet ->
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(FocalGeometry.TileShape)
                                                .background(colors.surfacePillSubtle)
                                                .clickable(role = Role.Button) {
                                                    onJumpToParagraph(bullet.groundedParaId)
                                                }
                                                .padding(14.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = bullet.text,
                                                style = typography.bodyCompact,
                                                color = colors.inkPrimary,
                                            )
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = "Source §${bullet.groundedParaId + 1}",
                                                    style = typography.captionMetadata,
                                                    color = colors.inkSecondary,
                                                )
                                                Icon(
                                                    imageVector = FocalGlyphs.ExternalArrow,
                                                    contentDescription = "Jump to source paragraph ${bullet.groundedParaId + 1}",
                                                    tint = colors.inkSecondary,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        state.phase == PageAssistantUiState.Phase.ERROR -> {
                            item(key = "error_fallback") {
                                FocalGroupedCard {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Text(
                                            text = "Couldn't generate a summary for this page.",
                                            style = typography.bodyCompact.copy(fontWeight = FontWeight.Medium),
                                            color = colors.inkPrimary,
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            AssistantActionButton(
                                                label = "Try again",
                                                primary = true,
                                                onClick = onRetry,
                                                modifier = Modifier.weight(1f),
                                            )
                                            if (state.canSwitchToOnDevice) {
                                                AssistantActionButton(
                                                    label = "Use on-device",
                                                    primary = false,
                                                    onClick = onUseOnDevice,
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // One-off Deep Analysis upgrade card (Gemini 4 Hydrogen · ~20/day free tier)
                    if (
                        state.canRunDeepAnalysis &&
                        !state.isDeepAnalysis &&
                        state.phase == PageAssistantUiState.Phase.READY &&
                        state.privateConsentProviderLabel == null &&
                        !state.isAnswering
                    ) {
                        item(key = "deep_analysis_card") {
                            FocalGroupedCard(
                                modifier = Modifier.testTag("assistant_deep_analysis_card"),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(
                                            role = Role.Button,
                                            onClickLabel = "Run one-off deep analysis with Gemini 4 Hydrogen",
                                            onClick = onRunDeepAnalysis,
                                        )
                                        .padding(horizontal = 14.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(
                                        imageVector = FocalGlyphs.Sparkles,
                                        contentDescription = null,
                                        tint = colors.inkPrimary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "Deep analysis · Hydrogen",
                                            style = typography.bodyCompact.copy(fontWeight = FontWeight.SemiBold),
                                            color = colors.inkPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "One-off deeper reasoning · ${state.geminiUsageToday}/${state.geminiDailyLimitHint} today",
                                            style = typography.captionMetadata,
                                            color = colors.inkSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    AssistantSmallPill(
                                        label = "Run",
                                        active = true,
                                        onClick = onRunDeepAnalysis,
                                        modifier = Modifier.testTag("assistant_deep_analysis_button"),
                                    )
                                }
                            }
                        }
                    }

                    // Quiet one-time connect upsell when on-device and no cloud provider connected
                    if (state.showConnectPrompt && !state.isCloud && state.privateConsentProviderLabel == null) {
                        item(key = "connect_free_ai_card") {
                            FocalGroupedCard(
                                modifier = Modifier.testTag("assistant_connect_prompt"),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(
                                            imageVector = FocalGlyphs.Sparkles,
                                            contentDescription = null,
                                            tint = colors.inkPrimary,
                                            modifier = Modifier.size(15.dp),
                                        )
                                        Text(
                                            text = "Sharper summaries & follow-up Q&A",
                                            style = typography.bodyCompact.copy(fontWeight = FontWeight.SemiBold),
                                            color = colors.inkPrimary,
                                        )
                                    }
                                    Text(
                                        text = "Connect free OpenRouter Gemma 4 31B for everyday summaries and Gemini 4 Hydrogen for one-off deep analysis in Settings › AI. Always \$0.",
                                        style = typography.captionMetadata,
                                        color = colors.inkSecondary,
                                    )
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        AssistantSmallPill(
                                            label = "Connect",
                                            active = true,
                                            onClick = onOpenAiSettings,
                                            modifier = Modifier.testTag("assistant_connect_button"),
                                        )
                                        AssistantSmallPill(
                                            label = "Not now",
                                            active = false,
                                            onClick = onDismissConnectPrompt,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Multi-turn follow-up conversation
                    items(
                        items = state.turns,
                        key = { "turn_${it.id}" },
                    ) { turn ->
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            // User question bubble (right-aligned)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(18.dp, 18.dp, 6.dp, 18.dp))
                                        .background(colors.surfacePillActive)
                                        .padding(horizontal = 14.dp, vertical = 9.dp),
                                ) {
                                    Text(
                                        text = turn.question,
                                        style = typography.bodyCompact.copy(fontWeight = FontWeight.Medium),
                                        color = colors.inkOnPillActive,
                                    )
                                }
                            }

                            turn.engineBadge?.takeIf { it.isNotBlank() }?.let { badge ->
                                Text(
                                    text = badge,
                                    style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                                    color = colors.inkSecondary,
                                    modifier = Modifier.padding(horizontal = 4.dp),
                                )
                            }

                            // Assistant reply
                            when {
                                turn.error != null -> {
                                    FocalGroupedCard {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Text(
                                                text = turn.error,
                                                style = typography.captionMetadata,
                                                color = colors.inkSecondary,
                                                modifier = Modifier.weight(1f),
                                            )
                                            AssistantSmallPill(
                                                label = "Retry",
                                                active = true,
                                                onClick = { onRetryTurn(turn.id) },
                                            )
                                        }
                                    }
                                }

                                turn.isStreaming && turn.response.isEmpty -> {
                                    Text(
                                        text = "Thinking…",
                                        style = typography.captionMetadata,
                                        color = colors.inkSecondary,
                                        modifier = Modifier.padding(horizontal = 4.dp),
                                    )
                                }

                                else -> {
                                    AssistantBlocksContent(
                                        blocks = turn.response.blocks,
                                        isStreaming = turn.isStreaming,
                                        onJumpToParagraph = onJumpToParagraph,
                                    )
                                }
                            }
                        }
                    }

                    // Suggested follow-up question chips
                    if (state.canAskFollowUp && !state.isAnswering && state.suggestedQuestions.isNotEmpty()) {
                        item(key = "suggested_questions") {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "Ask next",
                                    style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                                    color = colors.inkSecondary,
                                )
                                LazyRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    items(state.suggestedQuestions) { suggestion ->
                                        Box(
                                            modifier = Modifier
                                                .heightIn(min = 40.dp)
                                                .clip(CircleShape)
                                                .background(colors.surfacePillSubtle)
                                                .clickable(role = Role.Button) {
                                                    onAskFollowUp(suggestion)
                                                }
                                                .padding(horizontal = 13.dp, vertical = 9.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = suggestion,
                                                style = typography.captionMetadata.copy(
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Medium,
                                                ),
                                                color = colors.inkPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Bottom pinned follow-up composer
                if (state.canAskFollowUp) {
                    val canSubmit = questionDraft.isNotBlank() && !state.isAnswering
                    val submitQuestion = {
                        val trimmed = questionDraft.trim()
                        if (trimmed.isNotEmpty() && !state.isAnswering) {
                            questionDraft = ""
                            focusManager.clearFocus()
                            onAskFollowUp(trimmed)
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(FocalGeometry.InputPillShape)
                            .background(colors.surfacePillSubtle)
                            .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (questionDraft.isEmpty()) {
                                Text(
                                    text = state.followUpPlaceholder,
                                    style = typography.bodyCompact,
                                    color = colors.inkFaint,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = questionDraft,
                                onValueChange = { questionDraft = it },
                                singleLine = true,
                                enabled = !state.isAnswering,
                                textStyle = typography.bodyCompact.copy(color = colors.inkPrimary),
                                cursorBrush = SolidColor(colors.inkPrimary),
                                keyboardOptions = KeyboardOptions(
                                    capitalization = KeyboardCapitalization.Sentences,
                                    imeAction = ImeAction.Send,
                                ),
                                keyboardActions = KeyboardActions(
                                    onSend = { submitQuestion() },
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("assistant_followup_input")
                                    .semantics {
                                        contentDescription = "Ask a follow-up question about this page"
                                    },
                            )
                        }

                        if (state.canToggleOneOffHydrogenFollowUp) {
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 34.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (state.useHydrogenForNextFollowUp) {
                                            colors.surfacePillActive
                                        } else {
                                            colors.inkPrimary.copy(alpha = 0.08f)
                                        },
                                    )
                                    .testTag("assistant_followup_hydrogen_toggle")
                                    .clickable(
                                        enabled = !state.isAnswering,
                                        role = Role.Switch,
                                        onClickLabel = "Use Gemini 4 Hydrogen for next question only",
                                        onClick = onToggleOneOffHydrogenFollowUp,
                                    )
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "1× Deep",
                                    style = typography.captionMetadata.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (state.useHydrogenForNextFollowUp) {
                                        colors.inkOnPillActive
                                    } else {
                                        colors.inkSecondary
                                    },
                                    maxLines = 1,
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .testTag("assistant_followup_send")
                                .clickable(
                                    enabled = canSubmit,
                                    role = Role.Button,
                                    onClick = submitQuestion,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (canSubmit) colors.surfacePillActive else colors.inkPrimary.copy(alpha = 0.08f),
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = FocalGlyphs.ArrowUp,
                                    contentDescription = "Send question",
                                    tint = if (canSubmit) colors.inkOnPillActive else colors.inkFaint,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                } else if (!state.hasConnectedProvider && state.privateConsentProviderLabel == null && !state.showConnectPrompt) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(FocalGeometry.InputPillShape)
                            .background(colors.surfacePillSubtle)
                            .clickable(role = Role.Button, onClick = onOpenAiSettings)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Connect free AI in Settings to ask follow-ups",
                            style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                            color = colors.inkSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            imageVector = FocalGlyphs.ChevronRight,
                            contentDescription = null,
                            tint = colors.inkSecondary,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AssistantBlocksContent(
    blocks: List<AssistantBlock>,
    isStreaming: Boolean,
    onJumpToParagraph: (Int) -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        blocks.forEach { block ->
            when (block.kind) {
                AssistantBlock.Kind.TLDR -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(FocalGeometry.TileShape)
                            .background(colors.surfacePillSubtle)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "TL;DR",
                            style = typography.captionMetadata.copy(
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.6.sp,
                            ),
                            color = colors.inkSecondary,
                        )
                        Text(
                            text = block.text,
                            style = typography.bodyCompact.copy(
                                fontSize = 15.sp,
                                lineHeight = 22.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = colors.inkPrimary,
                        )
                        if (block.citations.isNotEmpty()) {
                            CitationChipRow(block.citations, onJumpToParagraph)
                        }
                    }
                }

                AssistantBlock.Kind.HEADING -> {
                    Text(
                        text = block.text,
                        style = typography.captionMetadata.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                            letterSpacing = 0.4.sp,
                        ),
                        color = colors.inkSecondary,
                        modifier = Modifier
                            .padding(top = 4.dp, start = 2.dp)
                            .semantics { heading() },
                    )
                }

                AssistantBlock.Kind.BULLET -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(FocalGeometry.TileShape)
                            .background(colors.inkPrimary.copy(alpha = 0.055f))
                            .padding(horizontal = 13.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "•",
                                style = typography.bodyCompact.copy(fontWeight = FontWeight.Bold),
                                color = colors.inkSecondary,
                            )
                            Text(
                                text = block.text,
                                style = typography.bodyCompact.copy(lineHeight = 21.sp),
                                color = colors.inkPrimary,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (block.citations.isNotEmpty()) {
                            Box(modifier = Modifier.padding(start = 14.dp)) {
                                CitationChipRow(block.citations, onJumpToParagraph)
                            }
                        }
                    }
                }

                AssistantBlock.Kind.PARAGRAPH -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = block.text,
                            style = typography.bodyCompact.copy(lineHeight = 21.sp),
                            color = colors.inkPrimary,
                        )
                        if (block.citations.isNotEmpty()) {
                            CitationChipRow(block.citations, onJumpToParagraph)
                        }
                    }
                }
            }
        }

        if (isStreaming) {
            Text(
                text = "Streaming…",
                style = typography.captionMetadata,
                color = colors.inkSecondary,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CitationChipRow(
    citations: List<Int>,
    onJumpToParagraph: (Int) -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        citations.take(4).forEach { paraId ->
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(colors.inkPrimary.copy(alpha = 0.10f))
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "Jump to source paragraph ${paraId + 1}",
                    ) {
                        onJumpToParagraph(paraId)
                    }
                    .padding(horizontal = 9.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "§${paraId + 1}",
                    style = typography.captionMetadata.copy(fontWeight = FontWeight.Medium),
                    color = colors.inkSecondary,
                )
            }
        }
    }
}

@Composable
private fun AssistantLoadingCard(
    headline: String,
    subtitle: String,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val pulse by rememberInfiniteTransition(label = "AssistantPulse").animateFloat(
        initialValue = 0.35f,
        targetValue = 0.85f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "AssistantPulseAlpha",
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(FocalGeometry.TileShape)
            .background(colors.surfacePillSubtle)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = headline,
            style = typography.cardTitle,
            color = colors.inkPrimary,
        )
        Text(
            text = subtitle,
            style = typography.captionMetadata,
            color = colors.inkSecondary,
        )
        Spacer(Modifier.height(2.dp))
        listOf(1f, 0.86f, 0.68f).forEach { fraction ->
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .height(10.dp)
                    .alpha(pulse)
                    .clip(CircleShape)
                    .background(colors.inkPrimary.copy(alpha = 0.16f)),
            )
        }
    }
}

@Composable
private fun AssistantActionButton(
    label: String,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .background(if (primary) colors.surfacePillActive else colors.inkPrimary.copy(alpha = 0.08f))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = typography.controlPillLabel.copy(fontWeight = FontWeight.SemiBold),
            color = if (primary) colors.inkOnPillActive else colors.inkPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AssistantSmallPill(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    Box(
        modifier = modifier
            .heightIn(min = 38.dp)
            .clip(CircleShape)
            .background(if (active) colors.surfacePillActive else colors.inkPrimary.copy(alpha = 0.09f))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = typography.controlPillLabel,
            color = if (active) colors.inkOnPillActive else colors.inkPrimary,
            maxLines = 1,
        )
    }
}
