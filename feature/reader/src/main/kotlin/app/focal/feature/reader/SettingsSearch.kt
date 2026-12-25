package app.focal.feature.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.focal.design.FocalGeometry
import app.focal.design.FocalGlyphs
import app.focal.design.FocalGroupedCard
import app.focal.design.FocalHairlineDivider
import app.focal.design.FocalMenuRow
import app.focal.design.FocalTheme

/**
 * One setting that search can find. [title] is the exact title of the row on [page], because the
 * row uses it to scroll into view and glow.
 */
data class SettingsSearchEntry(
    val title: String,
    val page: SettingsSubPage,
    val keywords: String = "",
)

object SettingsSearchIndex {
    val entries: List<SettingsSearchEntry> = listOf(
        SettingsSearchEntry("Default Search Engine", SettingsSubPage.SearchEngine, "google duckduckgo brave kagi perplexity custom"),
        SettingsSearchEntry("Search Suggestions", SettingsSubPage.SearchEngine, "autocomplete typing"),
        SettingsSearchEntry("Hide AI Answers", SettingsSubPage.SearchEngine, "overview results"),
        SettingsSearchEntry("App Theme", SettingsSubPage.Appearance, "dark light mode system color"),
        SettingsSearchEntry("Tab View", SettingsSubPage.Appearance, "switcher stack grid list"),
        SettingsSearchEntry("Hide Bar on Scroll", SettingsSubPage.Appearance, "toolbar bottom address"),
        SettingsSearchEntry("Zoom on Every Page", SettingsSubPage.Appearance, "pinch magnify accessibility force enlarge"),
        SettingsSearchEntry("Open Links in Apps", SettingsSubPage.Appearance, "external youtube play store"),
        SettingsSearchEntry("Quick Window", SettingsSubPage.Appearance, "external links other apps custom tab"),
        SettingsSearchEntry("Automatic Picture-in-Picture", SettingsSubPage.Appearance, "pip video floating window"),
        SettingsSearchEntry("Page Menu", SettingsSubPage.Appearance, "customize reorder hide actions rows"),
        SettingsSearchEntry("Manage Spaces", SettingsSubPage.Appearance, "groups categories create rename"),
        SettingsSearchEntry("Auto-Tidy by Category", SettingsSubPage.Appearance, "archive close old tabs 24h"),
        SettingsSearchEntry("App Icon", SettingsSubPage.Appearance, "launcher"),
        SettingsSearchEntry("Ask Before Saving", SettingsSubPage.Downloads, "download rename file name folder prompt"),
        SettingsSearchEntry("Save To", SettingsSubPage.Downloads, "download folder location directory sd card"),
        SettingsSearchEntry("AI File Names", SettingsSubPage.Downloads, "download rename automatic"),
        SettingsSearchEntry("Engine", SettingsSubPage.Ai, "summary summarize model gemini on-device cloud"),
        SettingsSearchEntry("Connections", SettingsSubPage.Ai, "api key gemini openrouter"),
        SettingsSearchEntry("Privacy", SettingsSubPage.Ai, "ai data retention private tabs"),
        SettingsSearchEntry("HTTPS-First Mode", SettingsSubPage.PrivacyAndSecurity, "secure encryption http"),
        SettingsSearchEntry("Global Privacy Control", SettingsSubPage.PrivacyAndSecurity, "gpc do not track sell"),
        SettingsSearchEntry("Block Cookie Banners", SettingsSubPage.PrivacyAndSecurity, "consent popups"),
        SettingsSearchEntry("Unwrap AMP Links", SettingsSubPage.PrivacyAndSecurity, "google"),
        SettingsSearchEntry("Adblock Filter Lists", SettingsSubPage.PrivacyAndSecurity, "ads trackers easylist blocker"),
        SettingsSearchEntry("Auto-Update Filter Lists", SettingsSubPage.AdblockFilters, "ads wifi refresh"),
        SettingsSearchEntry("Passkeys & WebAuthn", SettingsSubPage.PrivacyAndSecurity, "password sign in bitwarden 1password"),
        SettingsSearchEntry("Lock Private Tabs", SettingsSubPage.PrivacyAndSecurity, "fingerprint biometric incognito face"),
        SettingsSearchEntry("Clear Browsing Data", SettingsSubPage.PrivacyAndSecurity, "delete history cookies cache"),
        SettingsSearchEntry("Auto-Check for Updates", SettingsSubPage.About, "version github release"),
    )

    /** Every word must match. Order: start of a title word, inside the title, then keywords. */
    fun find(query: String): List<SettingsSearchEntry> {
        val words = query.trim().lowercase().split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        return entries
            .filter { entry ->
                val text = "${entry.title} ${entry.page.title} ${entry.keywords}".lowercase()
                words.all { it in text }
            }
            .sortedBy { entry ->
                val title = entry.title.lowercase()
                when {
                    words.all { " $it" in " $title" } -> 0
                    words.all { it in title } -> 1
                    else -> 2
                }
            }
    }
}

@Composable
internal fun SettingsSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
) {
    val colors = FocalTheme.colors
    val typography = FocalTheme.typography
    val focusManager = LocalFocusManager.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(FocalGeometry.InputPillShape)
            .background(colors.surfacePillSubtle)
            .heightIn(min = 44.dp)
            .padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = FocalGlyphs.Search,
            contentDescription = null,
            tint = colors.inkSecondary,
            modifier = Modifier.size(16.dp),
        )
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text(text = "Search settings", style = typography.bodyCompact, color = colors.inkSecondary)
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = typography.bodyCompact.copy(color = colors.inkPrimary),
                cursorBrush = SolidColor(colors.inkPrimary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_search_field")
                    .semantics { contentDescription = "Search settings" },
            )
        }
        if (query.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(FocalGeometry.InputPillShape)
                    .clickable(role = Role.Button) { onQueryChange("") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = FocalGlyphs.Close,
                    contentDescription = "Clear search",
                    tint = colors.inkSecondary,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}

@Composable
internal fun SettingsSearchResults(
    query: String,
    isAvailable: (SettingsSearchEntry) -> Boolean,
    onOpen: (SettingsSearchEntry) -> Unit,
) {
    val results = remember(query) { SettingsSearchIndex.find(query) }.filter(isAvailable)
    if (results.isEmpty()) {
        Text(
            text = "No settings match \"${query.trim()}\"",
            style = FocalTheme.typography.bodyCompact,
            color = FocalTheme.colors.inkSecondary,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 12.dp),
        )
        return
    }
    FocalGroupedCard {
        results.forEachIndexed { index, entry ->
            if (index > 0) FocalHairlineDivider()
            FocalMenuRow(
                title = entry.title,
                subtitle = entry.page.title,
                showChevron = true,
                onClick = { onOpen(entry) },
                modifier = Modifier.testTag("settings_search_result_$index"),
            )
        }
    }
}
