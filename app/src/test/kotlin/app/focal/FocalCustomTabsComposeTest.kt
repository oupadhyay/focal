package app.focal

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.design.FocalTheme
import app.focal.engine.api.PageLoadError
import app.focal.engine.api.PageLoadErrorKind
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
class FocalCustomTabsComposeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun customTabScreen_rendersHttpsTitleDomainProgressAndDispatchesBarActions() {
        val session = FakeCustomTabSession()
        session.mutableState.value = session.mutableState.value.copy(
            url = "https://example.com/docs/intro",
            domain = "example.com",
            title = "Focal Docs",
            isHttps = true,
            isLoading = true,
            loadProgress = 45,
        )
        session.mutableTelemetry.value = session.mutableTelemetry.value.copy(loadProgress = 45)

        var closed = false
        var sharedUrl: String? = null
        var openedInFocalUrl: String? = null

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                FocalCustomTabScreen(
                    session = session,
                    fallbackUrl = "https://example.com/docs/intro",
                    onClose = { closed = true },
                    onShare = { sharedUrl = it },
                    onOpenInFocal = { openedInFocalUrl = it },
                )
            }
        }

        composeRule.onNodeWithTag("custom_tab_title").assertIsDisplayed()
        composeRule.onNodeWithText("Focal Docs").assertIsDisplayed()
        composeRule.onNodeWithTag("custom_tab_domain").assertIsDisplayed()
        composeRule.onNodeWithText("example.com").assertIsDisplayed()
        composeRule.onNodeWithTag("custom_tab_lock_icon").assertIsDisplayed()
        composeRule.onNodeWithTag("custom_tab_progress").assertIsDisplayed()

        composeRule.onNodeWithTag("custom_tab_share").performClick()
        assertEquals("https://example.com/docs/intro", sharedUrl)

        composeRule.onNodeWithTag("custom_tab_open_in_focal").performClick()
        assertEquals("https://example.com/docs/intro", openedInFocalUrl)

        composeRule.onNodeWithTag("custom_tab_close").performClick()
        assertTrue(closed)
    }

    @Test
    fun webAppScreen_hasNoBarInsideTheApp() {
        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                FocalCustomTabScreen(
                    session = FakeCustomTabSession(),
                    fallbackUrl = "https://example.com/",
                    onClose = {},
                    onShare = {},
                    onOpenInFocal = {},
                    showBar = false,
                )
            }
        }
        composeRule.onNodeWithTag("custom_tab_close").assertDoesNotExist()
        composeRule.onNodeWithTag("custom_tab_domain").assertDoesNotExist()
    }

    @Test
    fun customTabScreen_rendersUnlockedIconForHttpAndErrorCanvasWithRetry() {
        val session = FakeCustomTabSession()
        session.mutableState.value = session.mutableState.value.copy(
            url = "http://legacy.example/page",
            domain = "legacy.example",
            title = "",
            isHttps = false,
            isLoading = false,
            loadProgress = 100,
            loadError = PageLoadError(
                url = "http://legacy.example/page",
                domain = "legacy.example",
                errorCode = -6,
                rawErrorName = "net::ERR_CONNECTION_REFUSED",
                kind = PageLoadErrorKind.TRANSIENT_NETWORK,
                isRetryable = true,
                isAutoReloadEligible = true,
            ),
        )

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                FocalCustomTabScreen(
                    session = session,
                    fallbackUrl = "http://legacy.example/page",
                    onClose = {},
                    onShare = {},
                    onOpenInFocal = {},
                )
            }
        }

        composeRule.onNodeWithTag("custom_tab_unlocked_icon").assertIsDisplayed()
        composeRule.onNodeWithTag("page_error_recovery_canvas").assertIsDisplayed()
        composeRule.onNodeWithText("Retry Now").performClick()
        assertEquals(1, session.retryCalls)
    }
}
