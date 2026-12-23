package app.focal

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.database.SpaceEntity
import app.focal.design.AppChromeTheme
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalTheme
import app.focal.design.PageMenuAction
import app.focal.design.PageMenuCard
import app.focal.design.PageMenuLayout
import app.focal.engine.api.OriginOverrides
import app.focal.feature.reader.GlobalSettingsSheet
import app.focal.feature.reader.PageMenuAndSiteOverridesSheet
import app.focal.feature.reader.SettingsSearchIndex
import app.focal.feature.reader.SettingsSubPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class SettingsSearchAndPageMenuLayoutComposeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var settings by mutableStateOf(FocalBrowserSettings())
    private var page = SettingsSubPage.Root
    private var session by mutableIntStateOf(0)

    private fun showSettings(initial: SettingsSubPage = SettingsSubPage.Root) {
        composeRule.setContent {
            FocalTheme {
                Box(Modifier.height(520.dp)) {
                    key(session) {
                        GlobalSettingsSheet(
                            settings = settings,
                            appTheme = AppChromeTheme.DARK,
                            currentVersionName = "1.0",
                            spaces = listOf(SpaceEntity("personal", "Personal", "#F4725E", 0, 0L, autoTidyEnabled = false)),
                            initialSubPage = initial,
                            onSubPageChange = { page = it },
                            onUpdateSettings = { settings = it },
                            onUpdateAppTheme = {},
                            onSelectAppIcon = {},
                            onCreateSpace = { _, _, _ -> },
                            onClearBrowsingData = {},
                            onCheckForUpdates = {},
                            onInstallUpdate = {},
                            onDismiss = {},
                        )
                    }
                }
            }
        }
    }

    /** Fails if a row is renamed or moved without its search entry. */
    @Test
    fun everySearchEntryOpensItsPageAndScrollsToItsRow() {
        showSettings()
        SettingsSearchIndex.entries.forEach { entry ->
            composeRule.runOnIdle { session++ }
            composeRule.onNodeWithTag("settings_search_field").performTextReplacement(entry.title)
            val row = SettingsSearchIndex.find(entry.title).indexOf(entry)
            assertTrue("${entry.title} is not found by its own title", row >= 0)
            composeRule.onNodeWithTag("settings_search_result_$row").performScrollTo().performClick()
            composeRule.mainClock.advanceTimeBy(3_000L)
            composeRule.waitForIdle()
            assertEquals(entry.title, entry.page, page)
            val matches = composeRule.onAllNodes(hasText(entry.title))
            val count = matches.fetchSemanticsNodes().size
            assertTrue("\"${entry.title}\" is not on ${entry.page}", count > 0)
            val shown = (0 until count).any { runCatching { matches[it].assertIsDisplayed() }.isSuccess }
            assertTrue("\"${entry.title}\" did not scroll into view", shown)
        }
    }

    @Test
    fun searchShowsAMessageForNoResultsAndClears() {
        showSettings()
        composeRule.onNodeWithTag("settings_search_field").performTextReplacement("zzzz")
        composeRule.onNodeWithText("No settings match \"zzzz\"").assertExists()
        composeRule.onNodeWithContentDescription("Clear search").performClick()
        composeRule.onNodeWithText("Appearance").assertExists()
    }

    @Test
    fun pageMenuEditorMovesHidesAndResetsRows() {
        showSettings(SettingsSubPage.PageMenu)
        composeRule.onNodeWithContentDescription("Move Reader Mode up").performScrollTo().performClick()
        composeRule.runOnIdle {
            assertEquals(PageMenuAction.READER_MODE, settings.pageMenuLayout.actions(PageMenuCard.PAGE).first())
        }
        composeRule.onNode(isToggleable() and hasAnyAncestor(hasTestTag("page_menu_visible_translate")))
            .performScrollTo()
            .performClick()
        composeRule.runOnIdle { assertEquals(setOf(PageMenuAction.TRANSLATE), settings.pageMenuLayout.hidden) }
        composeRule.onNodeWithTag("page_menu_layout_reset").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(PageMenuLayout(), settings.pageMenuLayout) }
        composeRule.onNodeWithTag("page_menu_layout_reset").assertDoesNotExist()
    }

    @Test
    fun pageMenuFollowsTheLayoutAndSnoozes() {
        var snoozes = 0
        val layout = PageMenuLayout()
            .withVisibility(PageMenuAction.TRANSLATE, visible = false)
            .moved(PageMenuAction.HIDE_ELEMENTS, up = true)
        composeRule.setContent {
            FocalTheme {
                PageMenuAndSiteOverridesSheet(
                    domain = "example.com",
                    fullUrl = "https://example.com/",
                    canGoBack = false,
                    canGoForward = false,
                    blockedCountInTab = 0L,
                    overrides = OriginOverrides(origin = "example.com"),
                    menuLayout = layout,
                    onSnoozeTab = { snoozes++ },
                    onGoBack = {},
                    onGoForward = {},
                    onReload = {},
                    onCopyCleanLink = {},
                    onShareCleanLink = {},
                    onSaveBookmark = {},
                    onOpenReaderMode = {},
                    onUpdateSiteOverrides = {},
                    onDismiss = {},
                )
            }
        }
        composeRule.onAllNodesWithText("Translate Page").assertCountEquals(0)
        val hideTop = composeRule.onNodeWithText("Hide Elements").fetchSemanticsNode().positionInRoot.y
        val findTop = composeRule.onNodeWithText("Find in Page").fetchSemanticsNode().positionInRoot.y
        assertTrue(hideTop < findTop)
        composeRule.onAllNodesWithText("Add to Home Screen").assertCountEquals(0)
        composeRule.onNodeWithTag("page_menu_snooze_row").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(1, snoozes) }
    }
}
