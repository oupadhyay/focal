package app.focal.feature.tabs

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.design.FocalGeometry
import app.focal.design.FocalGlyphs
import app.focal.design.FocalTheme
import app.focal.design.SiteFavicon
import app.focal.design.SpaceAmbientPalette
import app.focal.design.shaders.SmokedGlassBox

/**
 * Full-height open-tab search over the Tab Switcher. Results cover every Space, or private tabs only
 * while Private Aperture is active. The field sits at the bottom, above the keyboard.
 */
@Composable
internal fun TabSearchPanel(
    tabs: List<TabMetadataEntity>,
    spaces: List<SpaceEntity>,
    selectedTabId: String?,
    isPrivate: Boolean,
    onSelectTab: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    var query by remember { mutableStateOf("") }
    val spacesById = remember(spaces) { spaces.associateBy { it.id } }
    val spaceNames = remember(spaces) { spaces.associate { it.id to it.name } }
    val results = remember(query, tabs, spaceNames, isPrivate) {
        TabSearch.filter(query, tabs, if (isPrivate) emptyMap() else spaceNames)
    }
    val focusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val fieldGlass = rememberUpdatedState(colors.effectiveSheetGlass)

    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    LaunchedEffect(query) { listState.scrollToItem(0) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvasBackground)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            )
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .navigationBarsPadding()
            .imePadding()
            .testTag("tab_search_panel"),
    ) {
        if (results.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    text = if (query.isBlank()) "No open tabs" else "No open tab matches “${query.trim()}”",
                    style = typography.bodyCompact,
                    color = colors.inkSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 32.dp),
                )
            }
        } else {
            LazyColumn(
                state = listState,
                reverseLayout = true,
                contentPadding = PaddingValues(vertical = 8.dp),
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                items(results, key = { it.id }) { tab ->
                    TabSearchRow(
                        tab = tab,
                        space = if (isPrivate) null else spacesById[tab.spaceId],
                        isCurrent = tab.id == selectedTabId,
                        isPrivate = isPrivate,
                        onClick = { onSelectTab(tab.id) },
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SmokedGlassBox(
                shape = CircleShape,
                glassTintState = fieldGlass,
                borderSpecular = colors.borderSpecular,
                modifier = Modifier.weight(1f).heightIn(min = 52.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .padding(horizontal = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(11.dp),
                ) {
                    Icon(
                        imageVector = FocalGlyphs.Search,
                        contentDescription = null,
                        tint = colors.inkSecondary,
                        modifier = Modifier.size(17.dp),
                    )
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text(
                                text = if (isPrivate) "Search private tabs" else "Search all tabs",
                                style = typography.focusInput,
                                color = colors.inkFaint,
                                maxLines = 1,
                            )
                        }
                        BasicTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            textStyle = typography.focusInput.copy(color = colors.inkPrimary),
                            cursorBrush = SolidColor(colors.inkPrimary),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Go,
                            ),
                            keyboardActions = KeyboardActions(
                                onGo = { results.firstOrNull()?.let { onSelectTab(it.id) } },
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                                .semantics { contentDescription = "Search open tabs" }
                                .testTag("tab_search_field"),
                        )
                    }
                }
            }
            SmokedGlassBox(
                shape = CircleShape,
                glassTintState = fieldGlass,
                borderSpecular = colors.borderSpecular,
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onDismiss),
            ) {
                Icon(
                    imageVector = FocalGlyphs.Close,
                    contentDescription = "Close tab search",
                    tint = colors.inkPrimary,
                    modifier = Modifier.size(17.dp),
                )
            }
        }
    }
}

@Composable
private fun TabSearchRow(
    tab: TabMetadataEntity,
    space: SpaceEntity?,
    isCurrent: Boolean,
    isPrivate: Boolean,
    onClick: () -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp)
            .clip(FocalGeometry.TileShape)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("tab_search_result"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        SiteFavicon(
            urlOrDomain = tab.url.ifBlank { tab.domain },
            allowNetworkFetch = !isPrivate,
            size = 26.dp,
            cornerRadius = 7.dp,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = tab.title.ifBlank { tab.domain.ifBlank { "New Tab" } },
                style = typography.urlDomainPill,
                color = colors.inkPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = tab.domain.removePrefix("www.").ifBlank { "Start Page" },
                    style = typography.captionMetadata,
                    color = colors.inkSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (space != null) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(SpaceAmbientPalette.fromKeyOrHex(space.id, space.ambientHex).dotColor),
                    )
                    Text(
                        text = space.name,
                        style = typography.captionMetadata,
                        color = colors.inkSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (isCurrent) {
            Text(text = "Current", style = typography.captionMetadata, color = colors.inkSecondary)
        }
    }
}
