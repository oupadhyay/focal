package app.focal.feature.browser

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.focal.design.FocalGlyphs
import app.focal.design.FocalMotion
import app.focal.design.FocalPalettes
import app.focal.design.FocalTheme
import app.focal.design.SiteFavicon
import app.focal.design.consumeClicks
import app.focal.design.focalSheetEntrance
import app.focal.design.shaders.LocalFocalBackdropLayer
import app.focal.design.shaders.SmokedGlassBox
import app.focal.design.shaders.hourglassPinchEffect
import app.focal.design.shaders.opticalVignetteBackground
import app.focal.design.shaders.recordFocalBackdrop
import app.focal.engine.api.ActiveMediaSessionInfo
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.PageTranslationPhase
import app.focal.engine.webview.WebEngineSurface
import app.focal.feature.media.MediaMiniPlayerDock
import app.focal.sync.SyncEvent
import java.util.Locale
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import app.focal.engine.api.PageLoadErrorKind

@Immutable
data class NetworkErrorRecoveryUi(
    val url: String,
    val domain: String,
    val effectiveKind: PageLoadErrorKind,
    val rawErrorName: String = "",
    val isPostResubmission: Boolean = false,
    val isWaitingForNetwork: Boolean = false,
    val isAutoRetrying: Boolean = false,
    val isRetryScheduled: Boolean = false,
    val attemptCount: Int = 0,
    val maxAttempts: Int = 4,
    val canGoBack: Boolean = false,
)

/**
 * Screen 01 & Screen 03 · Full-Bleed 120Hz Browser Viewport + Floating Optical Chrome.
 *
 * Strict 120Hz & Android Predictive Back guarantees:
 * 1. Left & right `24.dp` screen edges have **zero horizontal drag interceptors**, leaving
 *    `WindowInsets.systemGestures` 100% clear for Android 14–16 `PredictiveBackHandler`.
 * 2. The underlying [WebEngineSurface] reserves discrete bottom clearance above Focal's docked
 *    bottom bar (and above `WindowInsets.ime` when typing in web inputs like Google AI Mode),
 *    never resizing per-frame during 120Hz scroll.
 * 3. All gesture state (`pinchProgressState`, `scrubOffsetPxState`, `bottomChromeTranslationY`)
 *    is read strictly inside `Modifier.graphicsLayer {}`.
 */
@Composable
fun BrowserViewportScreen(
    activeSession: EngineSession?,
    tabCount: Int,
    isPrivateAperture: Boolean,
    adaptiveBottomBarDarkGlass: Boolean = FocalTheme.colors.isDarkGlass,
    /** Paints the area behind the status bar in the page's light or dark polarity (never its hue). */
    statusStripFollowsPage: Boolean = false,
    /** A page opened this tab and may write into it without ever giving it an address. */
    isPageOpenedTab: Boolean = false,
    isOverlaySheetOpen: Boolean = false,
    isInPictureInPictureMode: Boolean = false,
    backdropGraphicsLayer: GraphicsLayer = rememberGraphicsLayer(),
    continuityHandoff: SyncEvent.TabHandoffEvent?,
    mediaMiniPlayerInfo: ActiveMediaSessionInfo?,
    isMediaMiniPlayerSuppressed: Boolean = false,
    isMediaFromBackgroundTab: Boolean = false,
    pinchProgressState: MutableFloatState,
    pinchCenterYState: MutableFloatState,
    predictiveBackProgressState: FloatState,
    bottomBarScrollHideFraction: FloatState,
    onOpenSearchSheet: () -> Unit,
    onOpenTabSwitcher: () -> Unit,
    onCloseCurrentTab: () -> Unit,
    onOpenNewPrivateTab: () -> Unit,
    onOpenNewTab: (() -> Unit)? = null,
    onReopenClosedTab: (() -> Unit)? = null,
    onStepToAdjacentTab: (Int) -> Unit,
    onOpenPageMenu: () -> Unit,
    onOpenReaderMode: () -> Unit,
    onTranslatePage: () -> Unit = {},
    onPinchSnapSummarize: () -> Unit,
    onPinchSnapCancelled: () -> Unit,
    onOpenContinuityHandoff: (SyncEvent.TabHandoffEvent) -> Unit,
    onToggleMediaPlayPause: (Boolean) -> Unit,
    onCycleMediaPlaybackRate: (Float) -> Unit,
    onEnterPictureInPicture: () -> Unit,
    onFocusMediaTab: (() -> Unit)? = null,
    onDismissMediaMiniPlayer: (() -> Unit)? = null,
    fullHideBottomBarOnScroll: Boolean = true,
    isBottomBarHidden: Boolean = false,
    adaptiveSurfaceColor: Color? = null,
    isFindInPageOpen: Boolean = false,
    onFindQueryChange: (String) -> Unit = {},
    onFindNext: (Boolean) -> Unit = {},
    onCloseFindInPage: () -> Unit = {},
    onExitElementZapper: () -> Unit = {},
    onBottomChromeInsetChanged: (Int) -> Unit = {},
    historyBackPreview: Bitmap? = null,
    predictiveBackSwipeEdgeState: IntState? = null,
    pullToRefreshProgressState: FloatState? = null,
    isPullRefreshing: Boolean = false,
    openInAppLabel: String? = null,
    onOpenInApp: () -> Unit = {},
    errorRecovery: NetworkErrorRecoveryUi? = null,
    onRetryFailedLoad: () -> Unit = {},
    onCancelAutoReload: () -> Unit = {},
    onErrorGoBack: () -> Unit = {},
    hideViewportFloatingOverlays: Boolean = false,
    transitionPreviewBitmap: Bitmap? = null,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val density = LocalDensity.current
    val sessionState = key(activeSession?.sessionId) {
        activeSession?.state?.collectAsState()?.value
            ?: remember { EngineSessionState(sessionId = "empty") }
    }

    val scrubOffsetPxState = remember { mutableFloatStateOf(0f) }
    val hasLoadedWebUrl = activeSession != null &&
        (isPageOpenedTab || (sessionState.url.isNotBlank() && sessionState.url != "about:blank"))
    val effectiveErrorRecovery = errorRecovery ?: sessionState.loadError?.let { err ->
        NetworkErrorRecoveryUi(
            url = err.url,
            domain = err.domain,
            effectiveKind = err.kind,
            rawErrorName = err.rawErrorName,
            isPostResubmission = err.isPostResubmission,
            canGoBack = sessionState.canGoBack,
        )
    }
    val showingErrorOverlay = effectiveErrorRecovery != null

    val overlayDimProgressState = animateFloatAsState(
        targetValue = if (isOverlaySheetOpen) 1f else 0f,
        animationSpec = FocalMotion.smartPillSpring(),
        label = "FocalOverlayDimProgress",
    )
    val isOverlayNotFullyDimmed by remember(overlayDimProgressState) {
        derivedStateOf { overlayDimProgressState.value < 0.99f }
    }

    val deviceLang = remember { Locale.getDefault().language.lowercase() }
    val foreignLanguageDetected = remember(sessionState.pageLanguageTag, deviceLang) {
        val tag = sessionState.pageLanguageTag?.substringBefore('-')?.lowercase()
        !tag.isNullOrBlank() && tag != "und" && tag != deviceLang
    }
    val translationPhase = sessionState.translationStatus.phase
    val showTranslatePill = !showingErrorOverlay &&
        (foreignLanguageDetected || translationPhase != PageTranslationPhase.ORIGINAL)

    val pillsVisible by remember(bottomBarScrollHideFraction, isOverlaySheetOpen, showingErrorOverlay) {
        derivedStateOf { !isOverlaySheetOpen && !showingErrorOverlay && bottomBarScrollHideFraction.floatValue < 0.5f }
    }

    // Discrete bottom clearance for WebEngineSurface:
    // - Keeps fixed/sticky composers (Google AI Mode, ChatGPT, Claude, YouTube, footers) strictly
    //   above Focal's 48.dp floating bar + 12.dp bottom margin + 4.dp breathing room (`64.dp`).
    // - Steps the floating bar aside and clears `WindowInsets.ime` when typing into web fields.
    // - Uses the discrete `isBottomBarHidden` boolean (never per-frame scroll floats) for 120Hz smoothness.
    var measuredDockHeightPx by remember { mutableIntStateOf(0) }
    val navBottomPx = WindowInsets.navigationBars.getBottom(density)
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val imeThresholdPx = with(density) { 48.dp.roundToPx() }
    val isWebImeOpen = hasLoadedWebUrl &&
        !showingErrorOverlay &&
        !isOverlaySheetOpen &&
        !isFindInPageOpen &&
        !isInPictureInPictureMode &&
        imeBottomPx > navBottomPx + imeThresholdPx

    val webViewportBottomPaddingDp = when {
        isInPictureInPictureMode -> 0.dp
        isFindInPageOpen -> with(density) { maxOf(imeBottomPx, navBottomPx).toDp() } + 66.dp
        isWebImeOpen -> with(density) { imeBottomPx.toDp() }
        fullHideBottomBarOnScroll && isBottomBarHidden -> with(density) { navBottomPx.toDp() }
        else -> with(density) { navBottomPx.toDp() } + 64.dp
    }

    // Keep CSS body margin at 0 since WebEngineSurface natively clears the bottom bar & IME
    val latestOnBottomChromeInsetChanged = rememberUpdatedState(onBottomChromeInsetChanged)
    LaunchedEffect(activeSession?.sessionId, measuredDockHeightPx > 0) {
        latestOnBottomChromeInsetChanged.value(0)
    }

    // Seamless page-matched backdrop behind the floating bottom bar; keyed by sessionId so
    // switching tabs or tapping Undo snaps cleanly to the incoming page's surface color instead
    // of crossfading the outgoing tab's color strip underneath the new page.
    val targetWebBackdropColor = if (hasLoadedWebUrl && !showingErrorOverlay) {
        adaptiveSurfaceColor ?: if (adaptiveBottomBarDarkGlass) Color(0xFF0A0A0A) else Color(0xFFF6F6F8)
    } else {
        colors.canvasBackground
    }
    val animatedWebBackdropColorState = key(activeSession?.sessionId) {
        animateColorAsState(
            targetValue = targetWebBackdropColor,
            animationSpec = tween(durationMillis = 110, easing = FastOutSlowInEasing),
            label = "FocalWebViewportBackdropColor",
        )
    }

    // Brief GPU tile-settle & Undo reload cover: masks Chromium's 1-2 frame blank white/black flash
    // on WebView resume or Undo page reload using the tab's cached preview bitmap or, without one, the page's light or dark backdrop.
    // Latched: the opener link is dropped a frame before the closing tab leaves the screen.
    val openedByPage = remember(activeSession?.sessionId) { isPageOpenedTab }
    var previousSessionId by remember { mutableStateOf(activeSession?.sessionId) }
    // A page already in memory only needs to draw. One that reloads needs a preview or sampled color
    // to cover it, because a guessed color would stay up for longer and tint the bottom bar sample.
    val isReloadingTab = sessionState.isLoading && sessionState.loadProgress < 45
    val canCover = !isReloadingTab || adaptiveSurfaceColor != null ||
        transitionPreviewBitmap?.isRecycled == false
    // Starts covered on a tab switch: waiting for the effect below would expose one dark frame.
    var transitionCoverActive by remember(activeSession?.sessionId) {
        mutableStateOf(
            activeSession != null && activeSession.sessionId != previousSessionId && hasLoadedWebUrl && canCover,
        )
    }
    val validTransitionBitmap = transitionPreviewBitmap?.takeUnless { it.isRecycled }
    var latchedTransitionBitmap by remember(activeSession?.sessionId) {
        mutableStateOf(validTransitionBitmap)
    }
    if (latchedTransitionBitmap !== validTransitionBitmap) {
        latchedTransitionBitmap = validTransitionBitmap
    }
    var previousOverlayOpen by remember { mutableStateOf(isOverlaySheetOpen) }
    LaunchedEffect(activeSession?.sessionId, isOverlaySheetOpen) {
        val currentSessionId = activeSession?.sessionId
        val switchedTab = currentSessionId != null && currentSessionId != previousSessionId
        val dismissedOverlay = previousOverlayOpen && !isOverlaySheetOpen
        previousSessionId = currentSessionId
        previousOverlayOpen = isOverlaySheetOpen
        if ((switchedTab || dismissedOverlay) && currentSessionId != null && hasLoadedWebUrl && !showingErrorOverlay && canCover) {
            transitionCoverActive = true
            if (isReloadingTab) {
                kotlinx.coroutines.delay(950L)
            } else {
                // A WebView that was just attached can need several frames before it draws.
                activeSession.awaitReadyToDraw()
                kotlinx.coroutines.delay(MIN_TRANSITION_COVER_MS)
            }
            transitionCoverActive = false
        } else if (isOverlaySheetOpen || currentSessionId == null || showingErrorOverlay) {
            transitionCoverActive = false
        }
    }
    LaunchedEffect(activeSession?.sessionId, sessionState.isLoading, sessionState.loadProgress) {
        if (transitionCoverActive && sessionState.isLoading && sessionState.loadProgress >= 50) {
            kotlinx.coroutines.delay(90L)
            transitionCoverActive = false
        }
    }

    // Interactive Edge-Swipe Back Snapshot Preview (memoized ImageBitmap, zero recomposition during swipe)
    val historyBackImageBitmap = remember(historyBackPreview) {
        historyBackPreview?.takeUnless { it.isRecycled }?.asImageBitmap()
    }
    val showHistoryBackPreview by remember(
        predictiveBackProgressState,
        historyBackImageBitmap,
        isOverlaySheetOpen,
        isInPictureInPictureMode,
    ) {
        derivedStateOf {
            !isOverlaySheetOpen &&
                !isInPictureInPictureMode &&
                historyBackImageBitmap != null &&
                predictiveBackProgressState.floatValue > 0.01f
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvasBackground),
    ) {
        // Layer 0: Cached previous-page snapshot peeking beneath Layer 1 during predictive edge-swipe back
        if (showHistoryBackPreview && historyBackImageBitmap != null && historyBackPreview?.isRecycled == false) {
            Image(
                bitmap = historyBackImageBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Top),
                    )
                    .padding(bottom = webViewportBottomPaddingDp)
                    .graphicsLayer {
                        val backP = predictiveBackProgressState.floatValue.coerceIn(0f, 1f)
                        val previewScale = 0.96f + backP * 0.04f
                        scaleX = previewScale
                        scaleY = previewScale
                        alpha = (0.45f + backP * 0.55f).coerceIn(0f, 1f)
                    }
                    .testTag("history_back_preview"),
            )
        }

        // Layer 1: Full-Bleed Web Surface (direct 1x HWUI composition) OR Screen 01 Calm Optical Launch Canvas
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pinchToSummarizeDetector(
                    enabled = hasLoadedWebUrl &&
                        !showingErrorOverlay &&
                        !isInPictureInPictureMode &&
                        !isOverlaySheetOpen &&
                        !sessionState.isElementZapperActive,
                    isPageAtMinimumZoom = {
                        val t = activeSession?.telemetry?.value
                        if (t == null) {
                            true
                        } else {
                            t.currentScaleFactor <= t.minScaleFactor.coerceAtLeast(0.15f) * 1.04f
                        }
                    },
                    pinchProgressState = pinchProgressState,
                    pinchCenterYState = pinchCenterYState,
                    onSnapSummarizeCommitted = onPinchSnapSummarize,
                    onSnapCancelled = onPinchSnapCancelled,
                )
                .hourglassPinchEffect(
                    pinchProgressState = pinchProgressState,
                    pinchCenterYState = pinchCenterYState,
                )
                .graphicsLayer {
                    // Horizontal tab scrub parallax + Android 14–16 Predictive Back + subtle sheet recession
                    val scrubPx = scrubOffsetPxState.floatValue
                    val backProg = predictiveBackProgressState.floatValue.coerceIn(0f, 1f)
                    val edgeSign = if ((predictiveBackSwipeEdgeState?.intValue ?: 0) == 0) 1f else -1f
                    val showBackSlide = !isOverlaySheetOpen &&
                        !isInPictureInPictureMode &&
                        historyBackImageBitmap != null &&
                        backProg > 0.01f
                    val backSlidePx = if (showBackSlide) {
                        edgeSign * backProg * 96.dp.toPx()
                    } else {
                        0f
                    }
                    val scrubFraction = (kotlin.math.abs(scrubPx) / 88.dp.toPx()).coerceIn(0f, 1f)
                    val scrubScale = 1f - (scrubFraction * 0.06f)
                    val backScale = 1f - (backProg * 0.06f)
                    val sheetRecedeScale = 1f - (overlayDimProgressState.value * 0.025f)

                    translationX = scrubPx + backSlidePx
                    scaleX = scrubScale * backScale * sheetRecedeScale
                    scaleY = scrubScale * backScale * sheetRecedeScale
                    shadowElevation = if (showBackSlide) 16.dp.toPx() * backProg else 0f
                },
        ) {
            if ((hasLoadedWebUrl || showingErrorOverlay) && activeSession != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(
                            if (isInPictureInPictureMode) {
                                Modifier
                            } else {
                                Modifier
                                    .windowInsetsPadding(
                                        WindowInsets.safeDrawing.only(WindowInsetsSides.Top),
                                    )
                                    .padding(bottom = webViewportBottomPaddingDp)
                            },
                        )
                        // Chromium blanks a page that closes itself before Focal hears about it.
                        .drawBehind {
                            if (openedByPage || transitionCoverActive) drawRect(targetWebBackdropColor)
                        }
                        .testTag("web_engine_viewport_host"),
                ) {
                    WebEngineSurface(
                        session = activeSession,
                        modifier = Modifier.fillMaxSize(),
                    )
                    val coverBitmap = latchedTransitionBitmap?.takeUnless { it.isRecycled }
                    val coverImageBitmap = remember(coverBitmap) { coverBitmap?.asImageBitmap() }
                    AnimatedVisibility(
                        visible = transitionCoverActive &&
                            effectiveErrorRecovery == null &&
                            !isInPictureInPictureMode,
                        enter = EnterTransition.None,
                        exit = fadeOut(animationSpec = tween(durationMillis = 110, easing = FastOutSlowInEasing)),
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("web_transition_cover"),
                    ) {
                        if (coverImageBitmap != null && coverBitmap?.isRecycled == false) {
                            Image(
                                bitmap = coverImageBitmap,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                alignment = Alignment.TopCenter,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(targetWebBackdropColor),
                            )
                        }
                    }
                    if (effectiveErrorRecovery != null && !isInPictureInPictureMode) {
                        PageLoadErrorRecoveryCanvas(
                            recovery = effectiveErrorRecovery,
                            isPrivateAperture = isPrivateAperture,
                            onRetry = onRetryFailedLoad,
                            onCancelAutoReload = onCancelAutoReload,
                            onGoBack = onErrorGoBack,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                // Drawn after the web surface, which can paint outside its own bounds.
                if (statusStripFollowsPage && !isInPictureInPictureMode) {
                    val stripColor = animateColorAsState(
                        targetValue = if (adaptiveBottomBarDarkGlass) {
                            FocalPalettes.DarkSmokedOled.canvasBackground
                        } else {
                            FocalPalettes.LightAlabaster.canvasBackground
                        },
                        animationSpec = tween(durationMillis = 180),
                        label = "FocalStatusStrip",
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .windowInsetsTopHeight(WindowInsets.safeDrawing)
                            .drawBehind { drawRect(stripColor.value) }
                            .testTag("page_status_strip"),
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(
                            if (isOverlayNotFullyDimmed) {
                                Modifier.recordFocalBackdrop(backdropGraphicsLayer)
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    CalmOpticalLaunchCanvas(
                        isPrivateAperture = isPrivateAperture,
                        overlayDimProgressState = overlayDimProgressState,
                        continuityHandoff = continuityHandoff,
                        onOpenContinuityHandoff = onOpenContinuityHandoff,
                        onTapStartSearch = onOpenSearchSheet,
                    )
                }
            }
        }

        // Layer 1.4: Optical Smoked Glass Pull-to-Refresh Puck (top-center below status bar)
        if (
            pullToRefreshProgressState != null &&
            hasLoadedWebUrl &&
            !isOverlaySheetOpen &&
            !isInPictureInPictureMode &&
            !hideViewportFloatingOverlays &&
            !sessionState.isElementZapperActive
        ) {
            FocalTheme(
                darkGlass = if (showingErrorOverlay) colors.isDarkGlass else adaptiveBottomBarDarkGlass,
                isPrivateAperture = isPrivateAperture,
            ) {
                CompositionLocalProvider(LocalFocalBackdropLayer provides null) {
                    FocalPullToRefreshPuck(
                        pullProgressState = pullToRefreshProgressState,
                        isRefreshing = isPullRefreshing,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }
            }
        }

        // Layer 1.5: Element Zapper Active Floating Smoked Glass Banner (top-center)
        if (
            sessionState.isElementZapperActive &&
            !isOverlaySheetOpen &&
            !isInPictureInPictureMode &&
            !hideViewportFloatingOverlays
        ) {
            val zapperTint = rememberUpdatedState(colors.effectiveBarGlass)
            SmokedGlassBox(
                shape = CircleShape,
                glassTintState = zapperTint,
                borderSpecular = colors.borderSpecular,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                    .padding(top = 8.dp, start = 16.dp, end = 16.dp)
                    .focalSheetEntrance(riseDp = (-12).dp)
                    .shadow(
                        elevation = 14.dp,
                        shape = CircleShape,
                        ambientColor = Color.Black.copy(alpha = 0.35f),
                        spotColor = Color.Black.copy(alpha = 0.45f),
                    )
                    .testTag("element_zapper_banner")
                    .consumeClicks(),
            ) {
                Row(
                    modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = FocalGlyphs.EyeOff,
                        contentDescription = null,
                        tint = colors.inkPrimary,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = "Tap an element to hide",
                        style = typography.controlPillLabel,
                        color = colors.inkPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(colors.surfacePillActive)
                            .clickable(onClick = onExitElementZapper)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Done",
                            style = typography.controlPillLabel,
                            color = colors.inkOnPillActive,
                        )
                    }
                }
            }
        }

        // Layer 1.8: Seamless page-matched backdrop strictly within the bottom dock clearance band
        // (keeps top app chrome canvas dark on light web pages while giving the floating bottom bar
        // a continuous page-matched seat directly beneath WebEngineSurface).
        if (hasLoadedWebUrl && !isInPictureInPictureMode && webViewportBottomPaddingDp > 0.dp) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(webViewportBottomPaddingDp)
                    .drawBehind { drawRect(animatedWebBackdropColorState.value) }
                    .testTag("web_bottom_dock_backdrop"),
            )
        }

        // Layer 2: Floating Lower Dock — adapts ONLY bottom bar elements to light/dark web pages
        // Steps aside cleanly while typing in web page inputs (e.g., Google AI Mode composer)
        if (!isInPictureInPictureMode && !isFindInPageOpen && !isWebImeOpen && isOverlayNotFullyDimmed) {
            val effectiveBackdropLayer = if (hasLoadedWebUrl) null else backdropGraphicsLayer
            val dockDarkGlass = if (hasLoadedWebUrl && !showingErrorOverlay) {
                adaptiveBottomBarDarkGlass
            } else {
                colors.isDarkGlass
            }
            FocalTheme(
                darkGlass = dockDarkGlass,
                isPrivateAperture = isPrivateAperture,
            ) {
                CompositionLocalProvider(LocalFocalBackdropLayer provides effectiveBackdropLayer) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .onSizeChanged { size -> measuredDockHeightPx = size.height }
                            .navigationBarsPadding()
                            .padding(bottom = 12.dp)
                            .graphicsLayer {
                                val dimProgress = overlayDimProgressState.value
                                val scrollHideFraction = bottomBarScrollHideFraction.floatValue.coerceIn(0f, 1f)
                                val fullHideTravelPx = maxOf(
                                    92.dp.toPx(),
                                    measuredDockHeightPx.toFloat() + 12.dp.toPx(),
                                )
                                val scrollHideY = if (fullHideBottomBarOnScroll) {
                                    scrollHideFraction * fullHideTravelPx
                                } else {
                                    scrollHideFraction * 18.dp.toPx()
                                }
                                val sheetHideY = dimProgress * 28.dp.toPx()
                                val scrollAlpha = if (fullHideBottomBarOnScroll) {
                                    (1f - scrollHideFraction * 1.12f).coerceIn(0f, 1f)
                                } else {
                                    1f
                                }
                                val scrollScale = if (fullHideBottomBarOnScroll) {
                                    1f - (scrollHideFraction * 0.04f)
                                } else {
                                    1f
                                }
                                val sheetAlpha = (1f - dimProgress * 1.15f).coerceIn(0f, 1f)
                                translationY = scrollHideY + sheetHideY
                                scaleX = scrollScale
                                scaleY = scrollScale
                                alpha = scrollAlpha * sheetAlpha
                            },
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // Dock Row `8.dp` above the 3-Part Bar: Media Mini-Player (left) + Smart Pills (right)
                        val activeMedia = if (isMediaMiniPlayerSuppressed) {
                            null
                        } else {
                            mediaMiniPlayerInfo ?: sessionState.activeMedia
                        }

                        if (
                            !hideViewportFloatingOverlays &&
                            (
                                activeMedia != null ||
                                    (
                                        hasLoadedWebUrl &&
                                            (sessionState.isReaderEligible || showTranslatePill || !openInAppLabel.isNullOrBlank())
                                        )
                                )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (activeMedia != null) {
                                    MediaMiniPlayerDock(
                                        mediaInfo = activeMedia,
                                        onTogglePlayPause = onToggleMediaPlayPause,
                                        onCyclePlaybackRate = onCycleMediaPlaybackRate,
                                        onEnterPictureInPicture = onEnterPictureInPicture,
                                        isFromBackgroundTab = isMediaFromBackgroundTab,
                                        onFocusMediaTab = onFocusMediaTab,
                                        onDismiss = onDismissMediaMiniPlayer,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                } else {
                                    Spacer(Modifier.size(1.dp))
                                }

                                SmartContextualPillsRow(
                                    visible = pillsVisible && hasLoadedWebUrl,
                                    showReaderPill = sessionState.isReaderEligible,
                                    showTranslatePill = showTranslatePill,
                                    translationPhase = translationPhase,
                                    onOpenReader = onOpenReaderMode,
                                    onTriggerTranslate = onTranslatePage,
                                    openInAppLabel = openInAppLabel,
                                    onOpenInApp = onOpenInApp,
                                )
                            }
                        }

                        FocalBottomBar(
                            tabCount = tabCount,
                            domainOrHint = if (hasLoadedWebUrl) sessionState.domain else "",
                            pageUrl = if (hasLoadedWebUrl) sessionState.url else "",
                            favicon = if (hasLoadedWebUrl) sessionState.favicon else null,
                            isHttps = sessionState.isHttps,
                            isPrivateAperture = isPrivateAperture,
                            isLoading = sessionState.isLoading,
                            loadProgress = sessionState.loadProgress,
                            telemetryFlow = activeSession?.telemetry,
                            scrubOffsetPxState = scrubOffsetPxState,
                            onOpenTabSwitcher = onOpenTabSwitcher,
                            onCloseCurrentTab = onCloseCurrentTab,
                            onOpenNewPrivateTab = onOpenNewPrivateTab,
                            onOpenNewTab = onOpenNewTab,
                            onReopenClosedTab = onReopenClosedTab,
                            onTapCenterSearch = onOpenSearchSheet,
                            onStepToAdjacentTab = onStepToAdjacentTab,
                            onOpenPageMenu = onOpenPageMenu,
                        )
                    }
                }
            }
        }

        // Layer 3: Find in Page Floating Smoked Glass Bar (replaces normal bottom bar cleanly above IME)
        if (isFindInPageOpen && !isOverlaySheetOpen && !isInPictureInPictureMode) {
            val effectiveBackdropLayer = if (hasLoadedWebUrl) null else backdropGraphicsLayer
            val dockDarkGlass = if (hasLoadedWebUrl) adaptiveBottomBarDarkGlass else colors.isDarkGlass
            FocalTheme(
                darkGlass = dockDarkGlass,
                isPrivateAperture = isPrivateAperture,
            ) {
                CompositionLocalProvider(LocalFocalBackdropLayer provides effectiveBackdropLayer) {
                    FindInPageBar(
                        findState = sessionState.findInPageState,
                        onQueryChange = onFindQueryChange,
                        onFindPrevious = { onFindNext(false) },
                        onFindNext = { onFindNext(true) },
                        onClose = onCloseFindInPage,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }
    }
}

/**
 * Screen 01 · Serene Optical Launch Canvas.
 *
 * Positioned at upper-optical center (`verticalBias = -0.22f`) and faded cleanly when an overlay
 * sheet opens so it never collides with or pokes behind floating Smoked Glass sheets.
 */
@Composable
private fun CalmOpticalLaunchCanvas(
    isPrivateAperture: Boolean,
    overlayDimProgressState: State<Float>,
    continuityHandoff: SyncEvent.TabHandoffEvent?,
    onOpenContinuityHandoff: (SyncEvent.TabHandoffEvent) -> Unit,
    onTapStartSearch: () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val isFullyDimmed by remember(overlayDimProgressState) {
        derivedStateOf { overlayDimProgressState.value >= 0.99f }
    }
    val showContinuityChip by remember(overlayDimProgressState) {
        derivedStateOf { overlayDimProgressState.value < 0.5f }
    }
    val showApertureEmblem by remember(overlayDimProgressState) {
        derivedStateOf {
            val markAlpha = (1f - overlayDimProgressState.value * 1.4f).coerceIn(0f, 1f)
            markAlpha > 0.001f
        }
    }

    val backgroundModifier = if (isFullyDimmed) {
        Modifier.background(colors.canvasBackground)
    } else {
        val baseColorState = rememberUpdatedState(colors.canvasBackground)
        val bloomColorState = rememberUpdatedState(
            if (colors.isDarkGlass || isPrivateAperture) {
                Color.White.copy(alpha = 0.042f)
            } else {
                Color.Black.copy(alpha = 0.032f)
            },
        )
        Modifier.opticalVignetteBackground(
            baseColorState = baseColorState,
            bloomColorState = bloomColorState,
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(backgroundModifier)
            .clickable(
                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                indication = null,
                onClick = onTapStartSearch,
            )
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            .padding(horizontal = 24.dp, vertical = 18.dp),
    ) {
        // Optional Top E2EE Multi-Device Continuity Handoff Chip (strictly hidden in Private Aperture)
        if (continuityHandoff != null && showContinuityChip && !isPrivateAperture) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .clip(CircleShape)
                    .background(colors.surfacePillSubtle)
                    .clickable { onOpenContinuityHandoff(continuityHandoff) }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SiteFavicon(
                    urlOrDomain = continuityHandoff.url,
                    allowNetworkFetch = !isPrivateAperture,
                    size = 16.dp,
                    cornerRadius = 4.dp,
                    isPrivate = isPrivateAperture,
                )
                Text(
                    text = "${continuityHandoff.sourceDeviceName ?: "Other Device"} · ${continuityHandoff.title.ifBlank { continuityHandoff.url }}",
                    style = typography.captionMetadata,
                    color = colors.inkPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Upper-Optical Serene Aperture Emblem (recedes completely and skips composition when dimmed behind sheets)
        if (showApertureEmblem) {
            Column(
                modifier = Modifier
                    .align(BiasAlignment(horizontalBias = 0f, verticalBias = -0.22f))
                    .graphicsLayer {
                        val dimProgress = overlayDimProgressState.value
                        val markAlpha = (1f - dimProgress * 1.4f).coerceIn(0f, 1f)
                        alpha = markAlpha
                        scaleX = 1f - dimProgress * 0.06f
                        scaleY = 1f - dimProgress * 0.06f
                    }
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(colors.surfacePillSubtle),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Aperture,
                        contentDescription = null,
                        tint = colors.inkPrimary.copy(alpha = 0.85f),
                        modifier = Modifier.size(24.dp),
                    )
                }

                Text(
                    text = if (isPrivateAperture) "Private Aperture" else "Focal",
                    style = typography.sheetTitle,
                    color = colors.inkPrimary.copy(alpha = 0.88f),
                )
                if (isPrivateAperture) {
                    Text(
                        text = "Zero history · Ephemeral memory",
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                    )
                }
            }
        }
    }
}

/**
 * Calm Achromatic Smoked Glass network error & automatic recovery canvas that masks Chromium's
 * stark white `chrome-error://chromewebdata/` page while preserving full manual retry control,
 * captive-portal awareness, POST resubmission protection, and transparent auto-reload status.
 */
@Composable
fun PageLoadErrorRecoveryCanvas(
    recovery: NetworkErrorRecoveryUi,
    isPrivateAperture: Boolean,
    onRetry: () -> Unit,
    onCancelAutoReload: () -> Unit,
    onGoBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val baseColorState = rememberUpdatedState(colors.canvasBackground)
    val bloomColorState = rememberUpdatedState(
        if (colors.isDarkGlass || isPrivateAperture) {
            Color.White.copy(alpha = 0.04f)
        } else {
            Color.Black.copy(alpha = 0.03f)
        },
    )
    val cardTintState = rememberUpdatedState(colors.effectiveSheetGlass)

    val displayHost = recovery.domain.ifBlank { recovery.url }
    val headline = when {
        recovery.isPostResubmission -> "Confirm to resubmit"
        recovery.effectiveKind == PageLoadErrorKind.OFFLINE -> "You're offline"
        recovery.effectiveKind == PageLoadErrorKind.CAPTIVE_PORTAL -> "Sign in to Wi-Fi network"
        recovery.effectiveKind == PageLoadErrorKind.SSL_ERROR -> "Connection isn't private"
        recovery.effectiveKind == PageLoadErrorKind.RENDERER_CRASHED -> "Tab stopped unexpectedly"
        recovery.isAutoRetrying || recovery.isRetryScheduled -> "Reconnecting…"
        recovery.effectiveKind == PageLoadErrorKind.DNS_FAILURE -> {
            if (displayHost.isNotBlank()) "Can't find $displayHost" else "Server not found"
        }
        recovery.effectiveKind == PageLoadErrorKind.TRANSIENT_NETWORK -> "Connection interrupted"
        else -> "Page couldn't load"
    }

    val subtitle = when {
        recovery.isPostResubmission ->
            "Reloading this page may resubmit information you already entered."
        recovery.effectiveKind == PageLoadErrorKind.OFFLINE ->
            "Focal will reload this page automatically as soon as your connection returns."
        recovery.effectiveKind == PageLoadErrorKind.CAPTIVE_PORTAL ->
            "Complete Wi-Fi sign-in first. Focal will reload this page once internet access is validated."
        recovery.effectiveKind == PageLoadErrorKind.SSL_ERROR ->
            "This site's security certificate couldn't be verified. Focal blocked the connection to protect you."
        recovery.effectiveKind == PageLoadErrorKind.RENDERER_CRASHED ->
            "The web page renderer stopped responding. Reload to recover this tab."
        recovery.isAutoRetrying ->
            "Retrying automatically (attempt ${recovery.attemptCount.coerceAtLeast(1)} of ${recovery.maxAttempts})…"
        recovery.isRetryScheduled ->
            "Retrying automatically in a moment…"
        recovery.effectiveKind == PageLoadErrorKind.DNS_FAILURE ->
            "Check the address or your network connection. Focal will retry if your connection changes."
        recovery.effectiveKind == PageLoadErrorKind.TRANSIENT_NETWORK ->
            "The network dropped before the page finished loading. Focal will retry if your connection changes."
        else ->
            "The page couldn't be reached right now."
    }

    val iconVector = when (recovery.effectiveKind) {
        PageLoadErrorKind.SSL_ERROR -> FocalGlyphs.Shield
        PageLoadErrorKind.RENDERER_CRASHED -> FocalGlyphs.Aperture
        else -> FocalGlyphs.Reload
    }

    val primaryButtonLabel = when {
        recovery.isPostResubmission -> "Resubmit & Retry"
        recovery.effectiveKind == PageLoadErrorKind.RENDERER_CRASHED -> "Reload Tab"
        else -> "Retry Now"
    }

    val showCancelAuto = recovery.isAutoRetrying || recovery.isRetryScheduled

    Box(
        modifier = modifier
            .background(colors.canvasBackground)
            .opticalVignetteBackground(
                baseColorState = baseColorState,
                bloomColorState = bloomColorState,
            )
            .consumeClicks()
            .padding(horizontal = 24.dp)
            .testTag("page_error_recovery_canvas"),
        contentAlignment = BiasAlignment(horizontalBias = 0f, verticalBias = -0.12f),
    ) {
        SmokedGlassBox(
            shape = RoundedCornerShape(26.dp),
            glassTintState = cardTintState,
            borderSpecular = colors.borderSpecular,
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 380.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 22.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(colors.surfacePillSubtle)
                        .border(1.dp, colors.borderSpecular, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = iconVector,
                        contentDescription = null,
                        tint = colors.inkPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }

                Text(
                    text = headline,
                    style = typography.sheetTitle,
                    color = colors.inkPrimary,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .testTag("page_error_headline")
                        .semantics { heading() },
                )

                if (displayHost.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(colors.surfacePillSubtle)
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = displayHost,
                            style = typography.urlDomainPill,
                            color = colors.inkSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Text(
                    text = subtitle,
                    style = typography.bodyCompact,
                    color = colors.inkSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics {
                        liveRegion = LiveRegionMode.Polite
                    },
                )

                if (recovery.rawErrorName.isNotBlank()) {
                    Text(
                        text = recovery.rawErrorName,
                        style = typography.captionMetadata,
                        color = colors.inkFaint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (showCancelAuto) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .clip(CircleShape)
                                .background(colors.surfacePillSubtle)
                                .border(1.dp, colors.borderSpecular, CircleShape)
                                .clickable(role = Role.Button, onClick = onCancelAutoReload)
                                .padding(vertical = 11.dp)
                                .testTag("page_error_cancel_auto_reload"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Cancel",
                                style = typography.controlPillLabel.copy(fontWeight = FontWeight.Medium),
                                color = colors.inkPrimary,
                            )
                        }
                    } else if (recovery.canGoBack) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .clip(CircleShape)
                                .background(colors.surfacePillSubtle)
                                .border(1.dp, colors.borderSpecular, CircleShape)
                                .clickable(role = Role.Button, onClick = onGoBack)
                                .padding(vertical = 11.dp)
                                .testTag("page_error_go_back"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Go Back",
                                style = typography.controlPillLabel.copy(fontWeight = FontWeight.Medium),
                                color = colors.inkPrimary,
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(CircleShape)
                            .background(colors.surfacePillActive)
                            .clickable(role = Role.Button, onClick = onRetry)
                            .padding(vertical = 11.dp)
                            .testTag("page_error_retry_button"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = primaryButtonLabel,
                            style = typography.controlPillLabel.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.inkOnPillActive,
                        )
                    }
                }
            }
        }
    }
}

/** Suspends until the page can draw. Gives up after [MAX_TRANSITION_COVER_MS]. */
suspend fun EngineSession.awaitReadyToDraw() {
    withTimeoutOrNull(MAX_TRANSITION_COVER_MS) {
        suspendCancellableCoroutine { continuation ->
            whenReadyToDraw {
                if (continuation.isActive) continuation.resumeWith(Result.success(Unit))
            }
        }
    }
}

/** Lets the frame that follows the ready signal reach the screen before the cover fades. */
private const val MIN_TRANSITION_COVER_MS = 90L
private const val MAX_TRANSITION_COVER_MS = 1_200L
