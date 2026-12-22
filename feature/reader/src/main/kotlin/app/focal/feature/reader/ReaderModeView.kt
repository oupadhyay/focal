package app.focal.feature.reader

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.focal.design.ALLO_CRISP_OPENTYPE_FEATURES
import app.focal.design.AlloCrispDisplay
import app.focal.design.AppChromeTheme
import app.focal.design.FocalActionTile
import app.focal.design.FocalGeometry
import app.focal.design.FocalGlyphs
import app.focal.design.FocalGroupedCard
import app.focal.design.FocalHairlineDivider
import app.focal.design.FocalMenuRow
import app.focal.design.FocalSheetGrabber
import app.focal.design.FocalSwitch
import app.focal.design.FocalTheme
import app.focal.design.FocalToggleRow
import app.focal.design.ReaderPaperPalette
import app.focal.design.ReaderPaperThemeColors
import app.focal.design.SiteFavicon
import app.focal.design.SwitzerBody
import app.focal.design.consumeClicks
import app.focal.design.focalSheetEntrance
import app.focal.design.shaders.SmokedGlassBox
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.PageTranslationPhase
import app.focal.engine.api.PageTranslationStatus
import app.focal.engine.api.ReadableDocument
import app.focal.engine.api.ReaderBlock
import app.focal.engine.api.ReaderBlockKind
import app.focal.engine.api.SiteThemeMode

enum class PageMenuTab {
    MENU,
    SITE_OVERRIDES,
}

@Immutable
data class ReaderPreferences(
    val theme: ReaderPaperThemeColors = ReaderPaperPalette.Sepia,
    val useEditorialSerif: Boolean = false,
    val fontSizeSp: Int = 17,
    val lineHeightMultiplier: Float = 1.60f,
)

/**
 * Full-screen Distraction-Free 5-Theme Reader View (`Obsidian`, `Paper`, `Sepia`, `Alabaster`, `Sage`)
 * with sticky per-domain typography/theme persistence and one-tap Auto-Reader toggle.
 */
@Composable
fun ReaderModeView(
    document: ReadableDocument,
    siteDomain: String = "",
    initialPreferences: ReaderPreferences = ReaderPreferences(),
    autoReaderEnabled: Boolean = false,
    canPersistForDomain: Boolean = true,
    onPreferencesChanged: (ReaderPreferences) -> Unit = {},
    onToggleAutoReader: (Boolean) -> Unit = {},
    onCloseReader: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val typography = FocalTheme.typography
    var selectedTheme by remember(siteDomain, initialPreferences.theme.id) {
        mutableStateOf(initialPreferences.theme)
    }
    var useSerif by remember(siteDomain, initialPreferences.useEditorialSerif) {
        mutableStateOf(initialPreferences.useEditorialSerif)
    }
    var fontSizeSp by remember(siteDomain, initialPreferences.fontSizeSp) {
        mutableIntStateOf(ReaderSitePreferencesResolver.clampFontSizeSp(initialPreferences.fontSizeSp))
    }
    var lineHeightRatio by remember(siteDomain, initialPreferences.lineHeightMultiplier) {
        mutableFloatStateOf(
            ReaderSitePreferencesResolver.clampLineHeight(initialPreferences.lineHeightMultiplier),
        )
    }

    val emitUpdatedPreferences: (
        theme: ReaderPaperThemeColors,
        serif: Boolean,
        sizeSp: Int,
        lineHeight: Float,
    ) -> Unit = { theme, serif, sizeSp, lineHeight ->
        selectedTheme = theme
        useSerif = serif
        fontSizeSp = sizeSp
        lineHeightRatio = lineHeight
        onPreferencesChanged(
            ReaderPreferences(
                theme = theme,
                useEditorialSerif = serif,
                fontSizeSp = sizeSp,
                lineHeightMultiplier = lineHeight,
            ),
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(selectedTheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            .navigationBarsPadding(),
    ) {
        // Top Reader Appearance Bar
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${siteDomain.ifBlank { document.siteName ?: "Reader" }} · ${document.estimatedReadMinutes} min",
                    style = typography.captionMetadata,
                    color = selectedTheme.secondaryInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (canPersistForDomain && siteDomain.isNotBlank()) {
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(
                                    if (autoReaderEnabled) {
                                        selectedTheme.primaryInk
                                    } else {
                                        selectedTheme.primaryInk.copy(alpha = 0.08f)
                                    },
                                )
                                .clickable { onToggleAutoReader(!autoReaderEnabled) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = FocalGlyphs.Reader,
                                contentDescription = "Always use Reader on $siteDomain",
                                tint = if (autoReaderEnabled) selectedTheme.background else selectedTheme.primaryInk,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                text = if (autoReaderEnabled) "Always On" else "Always",
                                style = typography.controlPillLabel,
                                color = if (autoReaderEnabled) selectedTheme.background else selectedTheme.primaryInk,
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(selectedTheme.primaryInk.copy(alpha = 0.08f))
                            .clickable(onClick = onCloseReader)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text(
                            text = "Done",
                            style = typography.controlPillLabel,
                            color = selectedTheme.primaryInk,
                        )
                    }
                }
            }

            // 5 Paper Swatch Circles (`Obsidian`, `Paper`, `Sepia`, `Alabaster`, `Sage`) + Font Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    ReaderPaperPalette.All.forEach { swatch ->
                        val active = swatch.id == selectedTheme.id
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .semantics {
                                    contentDescription = "${swatch.label} theme"
                                    selected = active
                                }
                                .clickable(role = Role.RadioButton) {
                                    emitUpdatedPreferences(swatch, useSerif, fontSizeSp, lineHeightRatio)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(CircleShape)
                                    .background(swatch.background)
                                    .border(
                                        width = if (active) 2.dp else 0.75.dp,
                                        color = if (active) selectedTheme.primaryInk else selectedTheme.divider,
                                        shape = CircleShape,
                                    ),
                            )
                        }
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ReaderControlChip(
                        label = if (useSerif) "Serif" else "Sans",
                        theme = selectedTheme,
                        onClick = {
                            emitUpdatedPreferences(selectedTheme, !useSerif, fontSizeSp, lineHeightRatio)
                        },
                    )
                    ReaderControlChip(
                        label = "A−",
                        theme = selectedTheme,
                        onClick = {
                            val nextSize = ReaderSitePreferencesResolver.clampFontSizeSp(fontSizeSp - 1)
                            emitUpdatedPreferences(selectedTheme, useSerif, nextSize, lineHeightRatio)
                        },
                    )
                    ReaderControlChip(
                        label = "A+",
                        theme = selectedTheme,
                        onClick = {
                            val nextSize = ReaderSitePreferencesResolver.clampFontSizeSp(fontSizeSp + 1)
                            emitUpdatedPreferences(selectedTheme, useSerif, nextSize, lineHeightRatio)
                        },
                    )
                    ReaderControlChip(
                        label = String.format("%.2f×", lineHeightRatio),
                        theme = selectedTheme,
                        onClick = {
                            val nextRatio = when {
                                lineHeightRatio < 1.50f -> 1.60f
                                lineHeightRatio < 1.70f -> 1.75f
                                else -> 1.45f
                            }
                            emitUpdatedPreferences(selectedTheme, useSerif, fontSizeSp, nextRatio)
                        },
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.5.dp)
                .background(selectedTheme.divider),
        )

        val bodyFontFamily = if (useSerif) FontFamily.Serif else SwitzerBody
        val lineHeightSp = (fontSizeSp * lineHeightRatio).sp
        val blocks = document.effectiveBlocks

        // Article Body (virtualized LazyColumn with distinct semantic typography)
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(
                start = 24.dp,
                end = 24.dp,
                top = 22.dp,
                bottom = 54.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            item(key = "reader_title", contentType = "article_title") {
                val titleSizeSp = (fontSizeSp * 1.55f).sp
                val titleLineHeightSp = (fontSizeSp * 1.55f * 1.22f).sp
                Text(
                    text = document.title,
                    fontFamily = AlloCrispDisplay,
                    fontWeight = FontWeight.Bold,
                    fontSize = titleSizeSp,
                    lineHeight = titleLineHeightSp,
                    letterSpacing = (-0.02).em,
                    color = selectedTheme.primaryInk,
                    modifier = Modifier
                        .testTag("reader_article_title")
                        .padding(bottom = if (document.byline.isNullOrBlank()) 18.dp else 8.dp),
                )
            }

            val byline = document.byline
            if (!byline.isNullOrBlank()) {
                item(key = "reader_byline", contentType = "article_byline") {
                    Text(
                        text = byline,
                        style = typography.captionMetadata,
                        color = selectedTheme.secondaryInk,
                        modifier = Modifier.padding(bottom = 18.dp),
                    )
                }
            }

            itemsIndexed(
                items = blocks,
                key = { index, block -> "reader_block_${block.kind.name}_$index" },
                contentType = { _, block -> block.kind.name },
            ) { index, block ->
                val prevKind = blocks.getOrNull(index - 1)?.kind
                val nextKind = blocks.getOrNull(index + 1)?.kind
                ReaderBlockItem(
                    block = block,
                    index = index,
                    previousKind = prevKind,
                    nextKind = nextKind,
                    bodyFontFamily = bodyFontFamily,
                    fontSizeSp = fontSizeSp,
                    lineHeightSp = lineHeightSp,
                    theme = selectedTheme,
                )
            }
        }
    }
}

@Composable
private fun ReaderBlockItem(
    block: ReaderBlock,
    index: Int,
    previousKind: ReaderBlockKind?,
    nextKind: ReaderBlockKind?,
    bodyFontFamily: FontFamily,
    fontSizeSp: Int,
    lineHeightSp: androidx.compose.ui.unit.TextUnit,
    theme: ReaderPaperThemeColors,
) {
    val isListKind = block.kind == ReaderBlockKind.LIST_ITEM ||
        block.kind == ReaderBlockKind.ORDERED_LIST_ITEM
    val nextIsListKind = nextKind == ReaderBlockKind.LIST_ITEM ||
        nextKind == ReaderBlockKind.ORDERED_LIST_ITEM
    val prevIsListKind = previousKind == ReaderBlockKind.LIST_ITEM ||
        previousKind == ReaderBlockKind.ORDERED_LIST_ITEM

    when (block.kind) {
        ReaderBlockKind.HEADING_1 -> {
            val sizeSp = (fontSizeSp * 1.32f).sp
            Text(
                text = block.text,
                fontFamily = AlloCrispDisplay,
                fontWeight = FontWeight.Bold,
                fontSize = sizeSp,
                lineHeight = (fontSizeSp * 1.32f * 1.24f).sp,
                letterSpacing = (-0.015).em,
                color = theme.primaryInk,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.dp, bottom = 10.dp)
                    .testTag("reader_block_heading_1_$index"),
            )
        }

        ReaderBlockKind.HEADING_2 -> {
            val sizeSp = (fontSizeSp * 1.18f).sp
            Text(
                text = block.text,
                fontFamily = AlloCrispDisplay,
                fontWeight = FontWeight.SemiBold,
                fontSize = sizeSp,
                lineHeight = (fontSizeSp * 1.18f * 1.28f).sp,
                letterSpacing = (-0.01).em,
                color = theme.primaryInk,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 8.dp)
                    .testTag("reader_block_heading_2_$index"),
            )
        }

        ReaderBlockKind.HEADING_3 -> {
            val sizeSp = (fontSizeSp * 1.08f).sp
            Text(
                text = block.text,
                fontFamily = AlloCrispDisplay,
                fontWeight = FontWeight.Medium,
                fontSize = sizeSp,
                lineHeight = (fontSizeSp * 1.08f * 1.30f).sp,
                color = theme.primaryInk,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 6.dp)
                    .testTag("reader_block_heading_3_$index"),
            )
        }

        ReaderBlockKind.QUOTE -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 16.dp)
                    .height(IntrinsicSize.Min)
                    .clip(RoundedCornerShape(topEnd = 10.dp, bottomEnd = 10.dp))
                    .background(theme.primaryInk.copy(alpha = 0.04f))
                    .testTag("reader_block_quote_$index"),
            ) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .fillMaxHeight()
                        .background(theme.secondaryInk.copy(alpha = 0.55f)),
                )
                Text(
                    text = block.text,
                    fontFamily = bodyFontFamily,
                    fontStyle = FontStyle.Italic,
                    fontSize = fontSizeSp.sp,
                    lineHeight = lineHeightSp,
                    color = theme.primaryInk.copy(alpha = 0.88f),
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }

        ReaderBlockKind.LIST_ITEM, ReaderBlockKind.ORDERED_LIST_ITEM -> {
            val marker = if (block.kind == ReaderBlockKind.ORDERED_LIST_ITEM) {
                "${block.orderIndex ?: 1}."
            } else {
                "•"
            }
            val topPad = if (isListKind && !prevIsListKind && index > 0) 2.dp else 0.dp
            val bottomPad = if (nextIsListKind) 7.dp else 16.dp
            val tag = if (block.kind == ReaderBlockKind.ORDERED_LIST_ITEM) {
                "reader_block_ordered_list_item_$index"
            } else {
                "reader_block_list_item_$index"
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = topPad, bottom = bottomPad)
                    .testTag(tag),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = marker,
                    style = TextStyle(
                        fontFamily = bodyFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = fontSizeSp.sp,
                        lineHeight = lineHeightSp,
                        fontFeatureSettings = ALLO_CRISP_OPENTYPE_FEATURES,
                    ),
                    color = theme.secondaryInk,
                    modifier = Modifier.widthIn(min = 22.dp),
                )
                Text(
                    text = block.text,
                    fontFamily = bodyFontFamily,
                    fontSize = fontSizeSp.sp,
                    lineHeight = lineHeightSp,
                    color = theme.primaryInk,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        ReaderBlockKind.PARAGRAPH -> {
            Text(
                text = block.text,
                fontFamily = bodyFontFamily,
                fontSize = fontSizeSp.sp,
                lineHeight = lineHeightSp,
                color = theme.primaryInk,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 16.dp)
                    .testTag("reader_block_paragraph_$index"),
            )
        }
    }
}

@Composable
private fun ReaderControlChip(
    label: String,
    theme: ReaderPaperThemeColors,
    onClick: () -> Unit,
) {
    val typography = FocalTheme.typography
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(theme.primaryInk.copy(alpha = 0.06f))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = typography.captionMetadata,
            color = theme.primaryInk,
        )
    }
}

/**
 * Screen 08 · Refined Lens/YAB-grade Page Menu & Live Per-Site Settings Smoked Glass Sheet.
 *
 * Uses concentric `32.dp` outer glass, borderless tonal `FocalGroupedCard` groups with `0.5.dp`
 * inset dividers, bespoke `FocalGlyphs` vector icons, and spring-animated `FocalSwitch` toggles.
 */
@Composable
fun PageMenuAndSiteOverridesSheet(
    domain: String,
    fullUrl: String,
    favicon: Bitmap? = null,
    isPrivateAperture: Boolean = false,
    canGoBack: Boolean,
    canGoForward: Boolean,
    blockedCountInTab: Long,
    overrides: OriginOverrides,
    appTheme: AppChromeTheme = AppChromeTheme.DARK,
    translationStatus: PageTranslationStatus = PageTranslationStatus(),
    isCurrentPageBookmarked: Boolean = false,
    initialTab: PageMenuTab = PageMenuTab.MENU,
    currentTab: PageMenuTab? = null,
    onTabChange: ((PageMenuTab) -> Unit)? = null,
    onGoBack: () -> Unit,
    onGoForward: () -> Unit,
    onReload: () -> Unit,
    onCopyCleanLink: () -> Unit,
    onShareCleanLink: () -> Unit,
    onSaveBookmark: () -> Unit,
    onOpenBookmarks: () -> Unit = {},
    onOpenReaderMode: () -> Unit,
    onSummarizePage: () -> Unit = {},
    onTranslatePage: () -> Unit = {},
    onFindInPage: () -> Unit = {},
    onToggleElementZapper: () -> Unit = {},
    onOpenHistory: () -> Unit = {},
    onOpenDownloads: () -> Unit = {},
    onOpenGlobalSettings: () -> Unit = {},
    onPrintOrSavePdf: (() -> Unit)? = null,
    onCaptureFullPageScreenshot: (() -> Unit)? = null,
    onSendTabToPairedDevices: (() -> Unit)? = null,
    pairedDevicesCount: Int = 0,
    openInAppLabel: String? = null,
    onOpenInApp: () -> Unit = {},
    onResetHiddenElements: () -> Unit = {},
    onUpdateSiteOverrides: (OriginOverrides) -> Unit,
    onMutateSiteOverrides: (((OriginOverrides) -> OriginOverrides) -> Unit)? = null,
    onUpdateAppTheme: (AppChromeTheme) -> Unit = {},
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val sheetGlassTint = rememberUpdatedState(colors.effectiveSheetGlass)
    var internalActiveTab by remember(initialTab) { mutableStateOf(initialTab) }
    val activeTab = currentTab ?: internalActiveTab
    val selectTab: (PageMenuTab) -> Unit = { next ->
        internalActiveTab = next
        onTabChange?.invoke(next)
    }
    val mutateOverrides: ((OriginOverrides) -> OriginOverrides) -> Unit = { transform ->
        if (onMutateSiteOverrides != null) {
            onMutateSiteOverrides(transform)
        } else {
            onUpdateSiteOverrides(transform(overrides))
        }
    }

    val cleanUrl = fullUrl.takeIf { it.isNotBlank() && it != "about:blank" }.orEmpty()
    val hasActivePage = domain.isNotBlank() || cleanUrl.isNotBlank()
    val headerLabel = when {
        domain.isNotBlank() -> domain
        cleanUrl.isNotBlank() -> cleanUrl
        else -> "Start Page"
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        // Keep backdrop dismiss scrim as a sibling behind the sheet so clickable mergeDescendants
        // never swallows non-clickable descendant testTags (e.g., segmented pills & notes).
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.52f))
                .clickable(
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        )
        SmokedGlassBox(
            shape = FocalGeometry.SheetOuterShape,
            glassTintState = sheetGlassTint,
            borderSpecular = colors.borderSpecular,
            modifier = Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                .widthIn(max = 580.dp)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp)
                .navigationBarsPadding()
                .focalSheetEntrance(riseDp = 18.dp)
                .shadow(
                    elevation = 24.dp,
                    shape = FocalGeometry.SheetOuterShape,
                    ambientColor = Color.Black.copy(alpha = 0.45f),
                    spotColor = Color.Black.copy(alpha = 0.55f),
                )
                .consumeClicks(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                FocalSheetGrabber(
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )

                // Borderless Tonal Address & Navigation Strip
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .clip(FocalGeometry.TileShape)
                        .background(colors.surfacePillSubtle)
                        .padding(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        HeaderIconButton(
                            icon = FocalGlyphs.ArrowLeft,
                            contentDescription = "Back",
                            enabled = canGoBack,
                            onClick = onGoBack,
                        )
                        HeaderIconButton(
                            icon = FocalGlyphs.ArrowRight,
                            contentDescription = "Forward",
                            enabled = canGoForward,
                            onClick = onGoForward,
                        )
                    }

                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        if (hasActivePage) {
                            SiteFavicon(
                                urlOrDomain = cleanUrl.ifBlank { domain },
                                liveBitmap = favicon,
                                allowNetworkFetch = !isPrivateAperture,
                                size = 16.dp,
                                cornerRadius = 4.dp,
                            )
                            Spacer(Modifier.width(7.dp))
                        }
                        Text(
                            text = headerLabel,
                            style = typography.urlDomainPill,
                            color = if (hasActivePage) colors.inkPrimary else colors.inkSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        HeaderIconButton(
                            icon = FocalGlyphs.Reload,
                            contentDescription = "Reload",
                            enabled = hasActivePage,
                            onClick = onReload,
                        )
                    }
                }

                // Sleek Capsule Segmented Switcher (`Actions` · `Site Settings`)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CircleShape)
                        .background(colors.surfacePillSubtle)
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf(
                        PageMenuTab.MENU to "Actions",
                        PageMenuTab.SITE_OVERRIDES to "Site Settings",
                    ).forEach { (tab, title) ->
                        val selected = activeTab == tab
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(CircleShape)
                                .background(if (selected) colors.surfacePillActive else Color.Transparent)
                                .clickable { selectTab(tab) }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = title,
                                style = typography.controlPillLabel,
                                color = if (selected) colors.inkOnPillActive else colors.inkSecondary,
                            )
                        }
                    }
                }

                AnimatedContent(
                    targetState = activeTab,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    transitionSpec = {
                        val toSettings = targetState == PageMenuTab.SITE_OVERRIDES
                        val slideDistanceDivisor = 10
                        (
                            androidx.compose.animation.fadeIn(
                                animationSpec = androidx.compose.animation.core.tween(
                                    durationMillis = 160,
                                    easing = androidx.compose.animation.core.FastOutSlowInEasing,
                                ),
                            ) + androidx.compose.animation.slideInHorizontally(
                                animationSpec = app.focal.design.FocalMotion.menuSubtabSpring(),
                                initialOffsetX = { fullWidth ->
                                    if (toSettings) fullWidth / slideDistanceDivisor else -fullWidth / slideDistanceDivisor
                                },
                            )
                            ) togetherWith (
                            androidx.compose.animation.fadeOut(
                                animationSpec = androidx.compose.animation.core.tween(
                                    durationMillis = 110,
                                    easing = androidx.compose.animation.core.FastOutSlowInEasing,
                                ),
                            ) + androidx.compose.animation.slideOutHorizontally(
                                animationSpec = androidx.compose.animation.core.tween(
                                    durationMillis = 130,
                                    easing = androidx.compose.animation.core.FastOutSlowInEasing,
                                ),
                                targetOffsetX = { fullWidth ->
                                    if (toSettings) -fullWidth / slideDistanceDivisor else fullWidth / slideDistanceDivisor
                                },
                            )
                            ) using androidx.compose.animation.SizeTransform(
                            clip = false,
                            sizeAnimationSpec = { _, _ -> app.focal.design.FocalMotion.menuSubtabSpring() },
                        )
                    },
                    label = "FocalPageMenuSubtab",
                ) { tab ->
                    if (tab == PageMenuTab.MENU) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            // 3 Borderless Tonal Quick Action Squircles (Share · Copy · Bookmark)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                FocalActionTile(
                                    label = "Share",
                                    icon = FocalGlyphs.Share,
                                    enabled = hasActivePage,
                                    onClick = onShareCleanLink,
                                    modifier = Modifier.weight(1f),
                                )
                                FocalActionTile(
                                    label = "Copy",
                                    icon = FocalGlyphs.Copy,
                                    enabled = hasActivePage,
                                    onClick = onCopyCleanLink,
                                    modifier = Modifier.weight(1f),
                                )
                                FocalActionTile(
                                    label = if (isCurrentPageBookmarked) "Saved" else "Bookmark",
                                    icon = FocalGlyphs.Bookmark,
                                    enabled = hasActivePage,
                                    onClick = onSaveBookmark,
                                    modifier = Modifier.weight(1f),
                                )
                            }

                            // Primary Grouped Card with 0.5dp Inset Dividers (YAB / Lens style)
                            FocalGroupedCard {
                                if (hasActivePage && !openInAppLabel.isNullOrBlank()) {
                                    FocalMenuRow(
                                        title = openInAppLabel,
                                        icon = FocalGlyphs.ExternalArrow,
                                        enabled = true,
                                        showChevron = true,
                                        onClick = onOpenInApp,
                                    )
                                    FocalHairlineDivider()
                                }
                                if (hasActivePage && !isPrivateAperture && onSendTabToPairedDevices != null) {
                                    FocalMenuRow(
                                        title = "Send Tab to Devices",
                                        subtitle = if (pairedDevicesCount > 0) {
                                            "$pairedDevicesCount paired device${if (pairedDevicesCount == 1) "" else "s"}"
                                        } else {
                                            "Send to paired E2EE sync room"
                                        },
                                        icon = FocalGlyphs.Send,
                                        enabled = true,
                                        showChevron = true,
                                        onClick = onSendTabToPairedDevices,
                                        modifier = Modifier.testTag("page_menu_send_tab_row"),
                                    )
                                    FocalHairlineDivider()
                                }
                                FocalMenuRow(
                                    title = "Bookmarks",
                                    icon = FocalGlyphs.Bookmark,
                                    enabled = true,
                                    showChevron = true,
                                    onClick = onOpenBookmarks,
                                )
                                FocalHairlineDivider()
                                FocalMenuRow(
                                    title = "Reader Mode",
                                    icon = FocalGlyphs.Reader,
                                    enabled = hasActivePage,
                                    showChevron = true,
                                    onClick = onOpenReaderMode,
                                )
                                FocalHairlineDivider()
                                val translateRowTitle = when (translationStatus.phase) {
                                    PageTranslationPhase.ORIGINAL -> "Translate Page"
                                    PageTranslationPhase.DOWNLOADING_MODEL -> "Downloading Language…"
                                    PageTranslationPhase.TRANSLATING -> "Translating Page…"
                                    PageTranslationPhase.TRANSLATED -> "Show Original"
                                    PageTranslationPhase.FAILED -> "Translate Page"
                                }
                                val translateTrailing = when (translationStatus.phase) {
                                    PageTranslationPhase.ORIGINAL -> null
                                    PageTranslationPhase.DOWNLOADING_MODEL -> "Cancel"
                                    PageTranslationPhase.TRANSLATING -> "Cancel"
                                    PageTranslationPhase.TRANSLATED -> "Translated"
                                    PageTranslationPhase.FAILED -> "Retry"
                                }
                                FocalMenuRow(
                                    title = translateRowTitle,
                                    icon = FocalGlyphs.Translate,
                                    trailingLabel = translateTrailing,
                                    enabled = hasActivePage,
                                    showChevron = translationStatus.phase == PageTranslationPhase.ORIGINAL,
                                    onClick = onTranslatePage,
                                )
                                FocalHairlineDivider()
                                FocalToggleRow(
                                    title = "Desktop Site",
                                    icon = FocalGlyphs.Desktop,
                                    checked = overrides.desktopSite,
                                    onCheckedChange = {
                                        mutateOverrides { cur -> cur.copy(desktopSite = it) }
                                    },
                                )
                                FocalHairlineDivider()
                                FocalMenuRow(
                                    title = "Summarize Page",
                                    subtitle = "or pinch in",
                                    icon = FocalGlyphs.Sparkles,
                                    enabled = hasActivePage,
                                    showChevron = true,
                                    onClick = onSummarizePage,
                                    modifier = Modifier.testTag("page_menu_summarize_row"),
                                )
                            }

                            // Utility & Browser Tools Card
                            FocalGroupedCard {
                                FocalMenuRow(
                                    title = "Find in Page",
                                    icon = FocalGlyphs.Search,
                                    enabled = hasActivePage,
                                    showChevron = true,
                                    onClick = onFindInPage,
                                )
                                FocalHairlineDivider()
                                FocalMenuRow(
                                    title = "Hide Elements",
                                    icon = FocalGlyphs.EyeOff,
                                    trailingLabel = if (overrides.hiddenCssSelectors.isNotEmpty()) {
                                        "${overrides.hiddenCssSelectors.size} hidden"
                                    } else {
                                        null
                                    },
                                    enabled = hasActivePage,
                                    showChevron = true,
                                    onClick = onToggleElementZapper,
                                )
                                if (onPrintOrSavePdf != null) {
                                    FocalHairlineDivider()
                                    FocalMenuRow(
                                        title = "Save as PDF / Print",
                                        icon = FocalGlyphs.Print,
                                        enabled = hasActivePage,
                                        showChevron = true,
                                        onClick = onPrintOrSavePdf,
                                        modifier = Modifier.testTag("page_menu_print_pdf_row"),
                                    )
                                }
                                if (onCaptureFullPageScreenshot != null) {
                                    FocalHairlineDivider()
                                    FocalMenuRow(
                                        title = "Full-Page Screenshot",
                                        icon = FocalGlyphs.Image,
                                        enabled = hasActivePage,
                                        showChevron = true,
                                        onClick = onCaptureFullPageScreenshot,
                                        modifier = Modifier.testTag("page_menu_full_screenshot_row"),
                                    )
                                }
                                FocalHairlineDivider()
                                FocalMenuRow(
                                    title = "History",
                                    icon = FocalGlyphs.Clock,
                                    enabled = true,
                                    showChevron = true,
                                    onClick = onOpenHistory,
                                )
                                FocalHairlineDivider()
                                FocalMenuRow(
                                    title = "Downloads",
                                    icon = FocalGlyphs.Download,
                                    enabled = true,
                                    showChevron = true,
                                    onClick = onOpenDownloads,
                                )
                                FocalHairlineDivider()
                                FocalMenuRow(
                                    title = "Settings",
                                    icon = FocalGlyphs.Sliders,
                                    enabled = true,
                                    showChevron = true,
                                    onClick = onOpenGlobalSettings,
                                )
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            // Grouped Live Per-Site Settings Card (Accessible unified toggle rows)
                            FocalGroupedCard {
                                FocalToggleRow(
                                    title = "Block Ads & Trackers",
                                    subtitle = if (blockedCountInTab > 0) "$blockedCountInTab blocked on this page" else null,
                                    icon = FocalGlyphs.Shield,
                                    checked = overrides.blockAdsAndTrackers,
                                    onCheckedChange = {
                                        mutateOverrides { cur -> cur.copy(blockAdsAndTrackers = it) }
                                    },
                                )
                                FocalHairlineDivider()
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
                                            text = "Site Theme",
                                            style = typography.bodyCompact.copy(
                                                fontWeight = FontWeight.Medium,
                                                fontSize = 15.sp,
                                                lineHeight = 20.sp,
                                            ),
                                            color = colors.inkPrimary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = "This site",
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
                                            .testTag("site_theme_segmented_pill"),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        val siteThemeOptions = remember {
                                            listOf(
                                                Triple(SiteThemeMode.AUTO, "Auto", "site_theme_option_auto"),
                                                Triple(SiteThemeMode.LIGHT, "Light", "site_theme_option_light"),
                                                Triple(SiteThemeMode.DARK, "Dark", "site_theme_option_dark"),
                                            )
                                        }
                                        siteThemeOptions.forEach { (mode, label, tag) ->
                                            val selected = overrides.siteThemeMode == mode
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
                                                                mutateOverrides { cur ->
                                                                    if (cur.siteThemeMode == mode) {
                                                                        cur
                                                                    } else {
                                                                        cur.copy(siteThemeMode = mode)
                                                                    }
                                                                }
                                                            }
                                                        },
                                                    )
                                                    .testTag(tag)
                                                    .padding(vertical = 7.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    text = label,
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

                                    if (overrides.siteThemeMode == SiteThemeMode.LIGHT && !overrides.javascriptEnabled) {
                                        Text(
                                            text = "Full page lightening requires JavaScript. Native light mode is still requested.",
                                            style = typography.captionMetadata,
                                            color = colors.inkSecondary,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag("site_theme_js_required_note"),
                                        )
                                    }
                                }
                                FocalHairlineDivider()
                                FocalToggleRow(
                                    title = "Editorial Fonts",
                                    icon = FocalGlyphs.Typography,
                                    checked = overrides.overridePublisherFonts,
                                    onCheckedChange = {
                                        mutateOverrides { cur -> cur.copy(overridePublisherFonts = it) }
                                    },
                                )
                                FocalHairlineDivider()
                                FocalToggleRow(
                                    title = "Auto Reader Mode",
                                    icon = FocalGlyphs.Reader,
                                    checked = overrides.autoReaderMode,
                                    onCheckedChange = {
                                        mutateOverrides { cur -> cur.copy(autoReaderMode = it) }
                                    },
                                )
                                FocalHairlineDivider()
                                FocalToggleRow(
                                    title = "JavaScript",
                                    icon = FocalGlyphs.Code,
                                    checked = overrides.javascriptEnabled,
                                    onCheckedChange = {
                                        mutateOverrides { cur -> cur.copy(javascriptEnabled = it) }
                                    },
                                )
                                FocalHairlineDivider()
                                val zoomPresets = remember { listOf(85, 90, 100, 110, 125, 150) }
                                FocalMenuRow(
                                    title = "Page Zoom",
                                    icon = FocalGlyphs.Typography,
                                    trailingContent = {
                                        Row(
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .background(colors.inkPrimary.copy(alpha = 0.08f))
                                                .padding(horizontal = 2.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(40.dp)
                                                    .clip(CircleShape)
                                                    .clickable(role = Role.Button) {
                                                        mutateOverrides { cur ->
                                                            val prev = zoomPresets.lastOrNull { it < cur.pageZoomPercent }
                                                                ?: zoomPresets.first()
                                                            cur.copy(pageZoomPercent = prev)
                                                        }
                                                    },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    imageVector = FocalGlyphs.Minus,
                                                    contentDescription = "Zoom out",
                                                    tint = colors.inkPrimary,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .clip(CircleShape)
                                                    .clickable(
                                                        role = Role.Button,
                                                        onClickLabel = "Reset zoom to 100%",
                                                    ) {
                                                        mutateOverrides { cur -> cur.copy(pageZoomPercent = 100) }
                                                    }
                                                    .padding(horizontal = 6.dp, vertical = 8.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    text = "${overrides.pageZoomPercent}%",
                                                    style = typography.tabBadgeNumeral,
                                                    color = colors.inkPrimary,
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .size(40.dp)
                                                    .clip(CircleShape)
                                                    .clickable(role = Role.Button) {
                                                        mutateOverrides { cur ->
                                                            val next = zoomPresets.firstOrNull { it > cur.pageZoomPercent }
                                                                ?: zoomPresets.last()
                                                            cur.copy(pageZoomPercent = next)
                                                        }
                                                    },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    imageVector = FocalGlyphs.Plus,
                                                    contentDescription = "Zoom in",
                                                    tint = colors.inkPrimary,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                            }
                                        }
                                    },
                                )
                                if (overrides.hiddenCssSelectors.isNotEmpty()) {
                                    FocalHairlineDivider()
                                    FocalMenuRow(
                                        title = "Hidden Elements",
                                        icon = FocalGlyphs.EyeOff,
                                        trailingContent = {
                                            Box(
                                                modifier = Modifier
                                                    .clip(CircleShape)
                                                    .background(colors.inkPrimary.copy(alpha = 0.08f))
                                                    .clickable(onClick = onResetHiddenElements)
                                                    .padding(horizontal = 11.dp, vertical = 6.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    text = "Reset (${overrides.hiddenCssSelectors.size})",
                                                    style = typography.controlPillLabel,
                                                    color = colors.inkPrimary,
                                                )
                                            }
                                        },
                                    )
                                }
                            }

                            // Global App Chrome Theme Card (Tab Switcher, Bookmarks & Menus — defaults to Dark)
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
                                            .padding(3.dp)
                                            .selectableGroup()
                                            .testTag("app_theme_segmented_pill"),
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
                                                    .selectable(
                                                        selected = selected,
                                                        role = Role.RadioButton,
                                                        onClick = { onUpdateAppTheme(option) },
                                                    )
                                                    .testTag("app_theme_option_${option.id}")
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
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeaderIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = FocalTheme.colors
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) colors.inkPrimary else colors.inkFaint,
            modifier = Modifier.size(17.dp),
        )
    }
}
