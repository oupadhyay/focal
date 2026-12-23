package app.focal

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.database.TabMetadataEntity
import app.focal.design.FocalTheme
import app.focal.engine.api.NavigationHistoryItem
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.PagePromptRequest
import app.focal.feature.reader.PageMenuAndSiteOverridesSheet
import app.focal.feature.reader.PageMenuTab
import app.focal.feature.tabs.TabSwitcherSheet
import kotlinx.collections.immutable.persistentListOf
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
class PagePromptAndPageMenuComposeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun promptReturnsTheEditedText() {
        val answers = mutableListOf<Pair<Boolean, String?>>()
        val request = PagePromptRequest.JavaScriptDialog(
            source = "example.com",
            kind = PagePromptRequest.JavaScriptDialog.Kind.PROMPT,
            message = "Your name?",
            defaultValue = "Ann",
            onResult = { confirmed, text -> answers += confirmed to text },
        )
        composeRule.setContent { FocalTheme { PagePromptSheet(request) { it(request) } } }
        composeRule.onNodeWithText("Your name?").assertExists()
        composeRule.onAllNodesWithText("Block more dialogs from this page").assertCountEquals(0)
        composeRule.onNodeWithTag("page_prompt_input").performTextReplacement("Bea")
        composeRule.onNodeWithText("OK").performClick()
        composeRule.runOnIdle { assertEquals(listOf<Pair<Boolean, String?>>(true to "Bea"), answers) }
    }

    @Test
    fun signInWarnsOnUnencryptedConnections() {
        var credentials = ""
        val request = PagePromptRequest.HttpAuthentication(
            source = "router.local",
            realm = "Admin",
            isSecure = false,
            onResult = { user, password -> credentials = "$user:$password" },
            onCancel = {},
        )
        composeRule.setContent { FocalTheme { PagePromptSheet(request) { it(request) } } }
        composeRule.onNodeWithText("not encrypted", substring = true).assertExists()
        composeRule.onNodeWithTag("page_auth_user").performTextInput("u")
        composeRule.onNodeWithTag("page_auth_password").performTextInput("p")
        composeRule.onNodeWithText("Sign In").performClick()
        composeRule.runOnIdle { assertEquals("u:p", credentials) }
    }

    @Test
    fun longPressOnBackListsHistoryAndReloadBecomesStop() {
        var offset = 0
        var stopped = false
        composeRule.setContent {
            FocalTheme {
                PageMenu(
                    isLoading = true,
                    onStopLoading = { stopped = true },
                    onGoToHistoryOffset = { offset = it },
                )
            }
        }
        composeRule.onNodeWithContentDescription("Stop loading").performClick()
        composeRule.onNodeWithContentDescription("Back").performTouchInput { longClick() }
        composeRule.onAllNodesWithText("Later page").assertCountEquals(0)
        composeRule.onNodeWithText("First page").performClick()
        composeRule.runOnIdle {
            assertTrue(stopped)
            assertEquals(-2, offset)
        }
    }

    @Test
    fun clearSiteDataNeedsASecondTap() {
        var cleared = 0
        composeRule.setContent {
            FocalTheme { PageMenu(tab = PageMenuTab.SITE_OVERRIDES, onClearSiteData = { cleared += 1 }) }
        }
        composeRule.onNodeWithTag("site_settings_clear_data_row").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(0, cleared) }
        composeRule.onNodeWithText("Confirm").assertExists()
        composeRule.onNodeWithTag("site_settings_clear_data_row").performClick()
        composeRule.runOnIdle { assertEquals(1, cleared) }
    }

    @Test
    fun tabSearchCoversOtherSpaces() {
        var selected = ""
        fun tab(id: String, space: String, title: String) =
            TabMetadataEntity(id, space, "https://$id.example/", "$id.example", title, 1L, 1L)
        val here = tab("here", "personal", "Here")
        val there = tab("there", "work", "Quarterly report")
        composeRule.setContent {
            FocalTheme {
                TabSwitcherSheet(
                    activeTabs = persistentListOf(here),
                    archivedTabs = persistentListOf(),
                    selectedTabId = "here",
                    searchableTabs = persistentListOf(here, there),
                    onSelectTab = { selected = it },
                    onCloseTab = {},
                    onRestoreArchivedTab = {},
                    onNewSearch = {},
                    onDone = {},
                )
            }
        }
        composeRule.onNodeWithTag("tab_switcher_search_button").performClick()
        composeRule.onNodeWithTag("tab_search_field").performTextInput("report")
        composeRule.onNodeWithText("Quarterly report").performClick()
        composeRule.runOnIdle { assertEquals("there", selected) }
    }

    @androidx.compose.runtime.Composable
    private fun PageMenu(
        tab: PageMenuTab = PageMenuTab.MENU,
        isLoading: Boolean = false,
        onStopLoading: () -> Unit = {},
        onGoToHistoryOffset: (Int) -> Unit = {},
        onClearSiteData: (() -> Unit)? = null,
    ) = PageMenuAndSiteOverridesSheet(
        domain = "example.com",
        fullUrl = "https://example.com/",
        canGoBack = true,
        canGoForward = true,
        blockedCountInTab = 0L,
        overrides = OriginOverrides(origin = "example.com"),
        initialTab = tab,
        isLoading = isLoading,
        onStopLoading = onStopLoading,
        historyProvider = {
            listOf(
                NavigationHistoryItem(-2, "First page", "https://example.com/1"),
                NavigationHistoryItem(-1, "Second page", "https://example.com/2"),
                NavigationHistoryItem(1, "Later page", "https://example.com/3"),
            )
        },
        onGoToHistoryOffset = onGoToHistoryOffset,
        onClearSiteData = onClearSiteData,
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
