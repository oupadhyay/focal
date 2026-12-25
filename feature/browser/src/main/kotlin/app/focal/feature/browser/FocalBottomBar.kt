package app.focal.feature.browser

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.focal.design.FocalGlyphs
import app.focal.design.FocalMotion
import app.focal.design.FocalTheme
import app.focal.design.GestureLeaseOwner
import app.focal.design.GestureLeaseToken
import app.focal.design.LocalGestureLeaseController
import app.focal.design.SiteFavicon
import app.focal.design.shaders.SmokedGlassBox
import app.focal.engine.api.EngineTelemetryState
import app.focal.engine.api.PageTranslationPhase
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs

private enum class CenterPillAxisLock {
    UNDECIDED,
    HORIZONTAL_TAB_SCRUB,
}

/**
 * Focal's 3-Part Floating Smoked Glass Bottom Bar (`48.dp` height):
 * - **Left Capsule (`[Tabs]`)**: Tab counter squircle (`Tap = YAB Tab Switcher`, `Long-Press = New / Private / Reopen / Close`).
 * - **Center Pill (`[Search / domain.com]`)**: Vector-locked within `10.dp` touch slop:
 *   - `Tap`: Opens Search-First Sheet above IME.
 *   - `Long-Press`: Paste and Search, or Paste and Go for a link.
 *   - `Horizontal Scrub` (`|dx| > |dy| * 1.35f`): Live horizontal tab scrubbing with haptic ticks and flick velocity physics.
 * - **Right Capsule (`[...]`)**: Opens Page Menu, Bookmarks, Reader & Per-Site Settings sheet.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FocalBottomBar(
    tabCount: Int,
    domainOrHint: String,
    pageUrl: String = "",
    favicon: Bitmap? = null,
    isHttps: Boolean,
    isPrivateAperture: Boolean,
    isLoading: Boolean,
    loadProgress: Int = 0,
    telemetryFlow: StateFlow<EngineTelemetryState>? = null,
    scrubOffsetPxState: MutableFloatState,
    onOpenTabSwitcher: () -> Unit,
    onCloseCurrentTab: () -> Unit,
    onOpenNewPrivateTab: () -> Unit,
    onTapCenterSearch: () -> Unit,
    onStepToAdjacentTab: (directionDelta: Int) -> Unit,
    onOpenPageMenu: () -> Unit,
    onOpenNewTab: (() -> Unit)? = null,
    onReopenClosedTab: (() -> Unit)? = null,
    onPasteText: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val gestureLease = LocalGestureLeaseController.current
    val scope = rememberCoroutineScope()
    val barTintState = rememberUpdatedState(colors.effectiveBarGlass)

    val latestOnTapSearch = rememberUpdatedState(onTapCenterSearch)
    val latestOnStepTab = rememberUpdatedState(onStepToAdjacentTab)
    val latestTabCount = rememberUpdatedState(tabCount)
    val latestRtlSign = rememberUpdatedState(
        if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1,
    )

    val context = LocalContext.current
    var pasteOffer by remember { mutableStateOf(PasteOffer.NONE) }
    var showPasteMenu by remember { mutableStateOf(false) }
    val latestOnLongPressSearch = rememberUpdatedState<(() -> Unit)?>(
        onPasteText?.let {
            {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                pasteOffer = readPasteOffer(context)
                showPasteMenu = true
            }
        },
    )

    var showTabQuickMenu by remember { mutableStateOf(false) }
    var scrubSettleJob by remember { mutableStateOf<Job?>(null) }

    val slopPx = with(density) { 10.dp.toPx() }
    val tabCrossingStepPx = with(density) { 68.dp.toPx() }
    val flickVelocityThresholdPxPerSec = with(density) { 360.dp.toPx() }
    val hardFlickVelocityThresholdPxPerSec = with(density) { 1400.dp.toPx() }
    val maxSettleVelocityPxPerSec = with(density) { 2400.dp.toPx() }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 1. Left Capsule: Tab Counter Squircle (`48.dp` circular glass pill)
        Box {
            val displayTabCount = tabCount.coerceAtLeast(1)
            val displayTabCountText = if (displayTabCount > 99) "99+" else displayTabCount.toString()
            SmokedGlassBox(
                shape = CircleShape,
                glassTintState = barTintState,
                borderSpecular = colors.borderSpecular,
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(48.dp)
                    .shadow(
                        elevation = 14.dp,
                        shape = CircleShape,
                        ambientColor = Color.Black.copy(alpha = 0.35f),
                        spotColor = Color.Black.copy(alpha = 0.45f),
                    )
                    .semantics {
                        contentDescription = "Open Tabs"
                        stateDescription = "$displayTabCount ${if (displayTabCount == 1) "tab" else "tabs"}"
                    }
                    .combinedClickable(
                        onClick = onOpenTabSwitcher,
                        onLongClickLabel = "Tab quick menu",
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            showTabQuickMenu = true
                        },
                    ),
            ) {
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 21.dp, minHeight = 20.dp)
                        .border(
                            width = 1.5.dp,
                            color = colors.inkPrimary.copy(alpha = 0.88f),
                            shape = RoundedCornerShape(6.dp),
                        )
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = displayTabCountText,
                        style = typography.tabBadgeNumeral,
                        color = colors.inkPrimary,
                    )
                }
            }

            BarQuickMenu(
                expanded = showTabQuickMenu,
                onDismiss = { showTabQuickMenu = false },
                items = listOfNotNull(
                    onOpenNewTab?.let { "New Tab" to it },
                    "New Private Tab" to onOpenNewPrivateTab,
                    onReopenClosedTab?.let { "Reopen Closed Tab" to it },
                    "Close Current Tab" to onCloseCurrentTab,
                ),
            )
        }

        // 2. Center Capsule: Tap = Search · Horizontal Scrub = Switch Tabs
        SmokedGlassBox(
            shape = CircleShape,
            glassTintState = barTintState,
            borderSpecular = colors.borderSpecular,
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .weight(1f)
                .height(48.dp)
                .testTag("bottom_bar_center_pill")
                .shadow(
                    elevation = 14.dp,
                    shape = CircleShape,
                    ambientColor = Color.Black.copy(alpha = 0.35f),
                    spotColor = Color.Black.copy(alpha = 0.45f),
                )
                .focusable()
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    onClick(label = "Search or enter address") {
                        latestOnTapSearch.value()
                        true
                    }
                    latestOnLongPressSearch.value?.let { openPasteMenu ->
                        onLongClick(label = "Paste menu") {
                            openPasteMenu()
                            true
                        }
                    }
                    if (latestTabCount.value > 1) {
                        customActions = listOf(
                            CustomAccessibilityAction("Next tab") {
                                latestOnStepTab.value(1)
                                true
                            },
                            CustomAccessibilityAction("Previous tab") {
                                latestOnStepTab.value(-1)
                                true
                            },
                        )
                    }
                }
                .pointerInput(
                    slopPx,
                    tabCrossingStepPx,
                    flickVelocityThresholdPxPerSec,
                    hardFlickVelocityThresholdPxPerSec,
                    maxSettleVelocityPxPerSec,
                    gestureLease,
                ) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        scrubSettleJob?.cancel()
                        scrubSettleJob = null
                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPointerInputChange(down)
                        var totalDx = 0f
                        var totalDy = 0f
                        var axisLock = CenterPillAxisLock.UNDECIDED
                        var activeLeaseToken: GestureLeaseToken? = null
                        var preempted = false
                        var longPressed = false
                        var lastEventUptimeMs = down.uptimeMillis
                        var emittedSteps = 0
                        var liftVelocityX = 0f

                        try {
                            while (true) {
                                val mayLongPress = !longPressed &&
                                    axisLock == CenterPillAxisLock.UNDECIDED &&
                                    latestOnLongPressSearch.value != null &&
                                    gestureLease?.activeOwner == null &&
                                    abs(totalDx) <= slopPx &&
                                    abs(totalDy) <= slopPx
                                val event = if (mayLongPress) {
                                    val heldMs = lastEventUptimeMs - down.uptimeMillis
                                    val remainingMs = (viewConfiguration.longPressTimeoutMillis - heldMs).coerceAtLeast(1L)
                                    withTimeoutOrNull(remainingMs) { awaitPointerEvent() }
                                } else {
                                    awaitPointerEvent()
                                }
                                if (event == null) {
                                    longPressed = true
                                    latestOnLongPressSearch.value?.invoke()
                                    continue
                                }
                                val change = event.changes.firstOrNull { it.id == down.id }
                                    ?: event.changes.firstOrNull()
                                    ?: break

                                velocityTracker.addPointerInputChange(change)
                                lastEventUptimeMs = change.uptimeMillis

                                if (!change.pressed) {
                                    break
                                }
                                if (longPressed) {
                                    change.consume()
                                    continue
                                }

                                if (
                                    axisLock != CenterPillAxisLock.UNDECIDED &&
                                    gestureLease != null &&
                                    !gestureLease.isValid(activeLeaseToken)
                                ) {
                                    preempted = true
                                    break
                                }

                                val delta = change.positionChange()
                                totalDx += delta.x
                                totalDy += delta.y

                                if (axisLock == CenterPillAxisLock.UNDECIDED) {
                                    val absDx = abs(totalDx)
                                    val absDy = abs(totalDy)
                                    if (absDx > slopPx && absDx > absDy * 1.35f) {
                                        val token = gestureLease?.tryAcquire(GestureLeaseOwner.HORIZONTAL_TAB_SCRUB)
                                        if (gestureLease == null || token != null) {
                                            activeLeaseToken = token
                                            axisLock = CenterPillAxisLock.HORIZONTAL_TAB_SCRUB
                                            change.consume()
                                        }
                                    }
                                } else {
                                    change.consume()
                                }

                                when (axisLock) {
                                    CenterPillAxisLock.HORIZONTAL_TAB_SCRUB -> {
                                        scrubOffsetPxState.floatValue = totalDx * 0.42f
                                        val targetSteps = (totalDx / tabCrossingStepPx).toInt()
                                        if (targetSteps != emittedSteps) {
                                            val stepDelta = (emittedSteps - targetSteps) * latestRtlSign.value
                                            emittedSteps = targetSteps
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            latestOnStepTab.value(stepDelta)
                                        }
                                    }
                                    CenterPillAxisLock.UNDECIDED -> Unit
                                }
                            }

                            if (!preempted && axisLock == CenterPillAxisLock.HORIZONTAL_TAB_SCRUB) {
                                val vx = velocityTracker.calculateVelocity().x
                                liftVelocityX = vx
                                val absVx = abs(vx)
                                if (emittedSteps == 0 && absVx >= flickVelocityThresholdPxPerSec) {
                                    val stepMagnitude = if (
                                        absVx >= hardFlickVelocityThresholdPxPerSec &&
                                        latestTabCount.value >= 3
                                    ) {
                                        2
                                    } else {
                                        1
                                    }
                                    val stepDelta = (if (vx > 0f) -stepMagnitude else stepMagnitude) * latestRtlSign.value
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    latestOnStepTab.value(stepDelta)
                                }
                            } else if (
                                !preempted &&
                                !longPressed &&
                                axisLock == CenterPillAxisLock.UNDECIDED &&
                                abs(totalDx) <= slopPx &&
                                abs(totalDy) <= slopPx &&
                                gestureLease?.activeOwner == null
                            ) {
                                latestOnTapSearch.value()
                            }
                        } finally {
                            val settleStart = scrubOffsetPxState.floatValue
                            val initialScrubVelocity = (liftVelocityX * 0.42f)
                                .coerceIn(-maxSettleVelocityPxPerSec, maxSettleVelocityPxPerSec)
                            if (abs(settleStart) > 0.5f || abs(initialScrubVelocity) > 10f) {
                                scrubSettleJob?.cancel()
                                scrubSettleJob = scope.launch {
                                    Animatable(settleStart).animateTo(
                                        targetValue = 0f,
                                        animationSpec = FocalMotion.tabScrubSnapSpring(),
                                        initialVelocity = initialScrubVelocity,
                                    ) {
                                        scrubOffsetPxState.floatValue = value
                                    }
                                }
                            } else {
                                scrubOffsetPxState.floatValue = 0f
                            }
                            gestureLease?.release(activeLeaseToken)
                        }
                    }
                },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                if (!isPrivateAperture && domainOrHint.isNotBlank()) {
                    SiteFavicon(
                        urlOrDomain = pageUrl.ifBlank { domainOrHint },
                        liveBitmap = favicon,
                        allowNetworkFetch = !isLoading,
                        size = 16.dp,
                        cornerRadius = 4.dp,
                    )
                } else {
                    Icon(
                        imageVector = if (isPrivateAperture) FocalGlyphs.Aperture else FocalGlyphs.Search,
                        contentDescription = if (isPrivateAperture) "Private mode" else null,
                        tint = colors.inkSecondary,
                        modifier = Modifier.size(15.dp),
                    )
                }
                if (domainOrHint.isNotBlank() && !isHttps) {
                    Icon(
                        imageVector = FocalGlyphs.Unlocked,
                        contentDescription = "Not secure",
                        tint = colors.inkSecondary,
                        modifier = Modifier.size(13.dp),
                    )
                }
                Text(
                    text = domainOrHint.ifBlank { "Search or enter address" },
                    style = typography.urlDomainPill,
                    color = if (domainOrHint.isBlank()) colors.inkSecondary else colors.inkPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Isolated sub-composable collecting volatile loadProgress overlaid at the bottom edge
            // so domain text never shifts vertically when loading starts or finishes.
            LoadProgressHairline(
                isLoading = isLoading,
                fallbackProgress = loadProgress,
                telemetryFlow = telemetryFlow,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 20.dp, vertical = 4.dp),
            )

            BarQuickMenu(
                expanded = showPasteMenu,
                onDismiss = { showPasteMenu = false },
                items = listOf(
                    pasteOffer.label to {
                        readClipboardText(context)?.let { text -> onPasteText?.invoke(text) }
                        Unit
                    },
                ),
                enabled = pasteOffer != PasteOffer.NONE,
            )
        }

        // 3. Right Capsule: Page Menu & Site Overrides (`48.dp` circular glass pill)
        SmokedGlassBox(
            shape = CircleShape,
            glassTintState = barTintState,
            borderSpecular = colors.borderSpecular,
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(48.dp)
                .shadow(
                    elevation = 14.dp,
                    shape = CircleShape,
                    ambientColor = Color.Black.copy(alpha = 0.35f),
                    spotColor = Color.Black.copy(alpha = 0.45f),
                )
                .clickable(onClick = onOpenPageMenu),
        ) {
            Icon(
                imageVector = FocalGlyphs.MoreHorizontal,
                contentDescription = "Page Menu",
                tint = colors.inkPrimary,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}

@Composable
private fun BarQuickMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    items: List<Pair<String, () -> Unit>>,
    enabled: Boolean = true,
) {
    val colors = FocalTheme.colors
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = colors.effectiveSheetGlass.copy(alpha = 1f),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(0.75.dp, colors.borderSpecular),
        shadowElevation = 12.dp,
    ) {
        items.forEach { (label, action) ->
            DropdownMenuItem(
                text = {
                    Text(
                        text = label,
                        style = FocalTheme.typography.controlPillLabel,
                        color = if (enabled) colors.inkPrimary else colors.inkFaint,
                    )
                },
                enabled = enabled,
                onClick = {
                    onDismiss()
                    action()
                },
            )
        }
    }
}

@Composable
private fun LoadProgressHairline(
    isLoading: Boolean,
    fallbackProgress: Int,
    telemetryFlow: StateFlow<EngineTelemetryState>?,
    modifier: Modifier = Modifier,
) {
    val progressFlow = remember(telemetryFlow) {
        telemetryFlow?.map { it.loadProgress }?.distinctUntilChanged()
    }
    val progressState = progressFlow
        ?.collectAsState(initial = telemetryFlow?.value?.loadProgress ?: fallbackProgress)
    val latestFallbackProgress = rememberUpdatedState(fallbackProgress)
    val isVisible by remember(isLoading, progressState) {
        derivedStateOf {
            val p = progressState?.value ?: latestFallbackProgress.value
            isLoading && p in 1..99
        }
    }
    if (isVisible) {
        val colors = FocalTheme.colors
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(1.5.dp)
                .graphicsLayer {
                    val p = progressState?.value ?: latestFallbackProgress.value
                    val fraction = (p / 100f).coerceIn(0.08f, 1f)
                    scaleX = fraction
                    transformOrigin = TransformOrigin(0f, 0.5f)
                }
                .clip(CircleShape)
                .background(colors.inkPrimary.copy(alpha = 0.65f))
                .testTag("load_progress_hairline"),
        )
    }
}

/**
 * Smart Contextual Pills (`Open in App`, `Translate`, and `Reader`) floating `8.dp` above the
 * right side of the 3-part bottom bar and collapsing smoothly on downward scroll.
 */
@Composable
fun SmartContextualPillsRow(
    visible: Boolean,
    showReaderPill: Boolean,
    showTranslatePill: Boolean,
    translationPhase: PageTranslationPhase = PageTranslationPhase.ORIGINAL,
    onOpenReader: () -> Unit,
    onTriggerTranslate: () -> Unit,
    openInAppLabel: String? = null,
    onOpenInApp: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val barTint = rememberUpdatedState(colors.effectiveBarGlass)
    val showOpenInAppPill = !openInAppLabel.isNullOrBlank()
    val translateLabel = when (translationPhase) {
        PageTranslationPhase.ORIGINAL -> "Translate"
        PageTranslationPhase.DOWNLOADING_MODEL -> "Downloading…"
        PageTranslationPhase.TRANSLATING -> "Translating…"
        PageTranslationPhase.TRANSLATED -> "Original"
        PageTranslationPhase.FAILED -> "Retry Translate"
    }

    AnimatedVisibility(
        visible = visible && (showOpenInAppPill || showReaderPill || showTranslatePill),
        enter = fadeIn(animationSpec = androidx.compose.animation.core.tween(150)) + scaleIn(
            initialScale = 0.92f,
            animationSpec = FocalMotion.smartPillSpring(),
        ),
        exit = fadeOut(animationSpec = androidx.compose.animation.core.tween(115)) + scaleOut(
            targetScale = 0.94f,
            animationSpec = FocalMotion.smartPillSpring(),
        ),
        modifier = modifier,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (showOpenInAppPill && !openInAppLabel.isNullOrBlank()) {
                SmokedGlassBox(
                    shape = CircleShape,
                    glassTintState = barTint,
                    borderSpecular = colors.borderSpecular,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(onClick = onOpenInApp)
                        .testTag("smart_pill_open_in_app"),
                ) {
                    Row(
                        modifier = Modifier
                            .padding(horizontal = 12.dp, vertical = 7.dp)
                            .widthIn(max = 200.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.ExternalArrow,
                            contentDescription = null,
                            tint = colors.inkPrimary,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = openInAppLabel,
                            style = typography.controlPillLabel,
                            color = colors.inkPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (showTranslatePill) {
                SmokedGlassBox(
                    shape = CircleShape,
                    glassTintState = barTint,
                    borderSpecular = colors.borderSpecular,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onTriggerTranslate),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.Translate,
                            contentDescription = null,
                            tint = colors.inkPrimary,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = translateLabel,
                            style = typography.controlPillLabel,
                            color = colors.inkPrimary,
                        )
                    }
                }
            }

            if (showReaderPill) {
                SmokedGlassBox(
                    shape = CircleShape,
                    glassTintState = barTint,
                    borderSpecular = colors.borderSpecular,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onOpenReader),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = FocalGlyphs.Reader,
                            contentDescription = null,
                            tint = colors.inkPrimary,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "Reader",
                            style = typography.controlPillLabel,
                            color = colors.inkPrimary,
                        )
                    }
                }
            }
        }
    }
}
