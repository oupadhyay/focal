package app.focal

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.design.FocalTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class AddToHomeScreenSheetComposeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val details = CompletableDeferred<WebAppDetails>()
    private val manifestApp = WebApp("Maple", "https://maple.test/app/", "https://maple.test/app/")
    private val added = mutableListOf<Pair<WebApp, Boolean>>()
    private var isClosed = false

    private fun show() {
        val request = HomeScreenRequest(session = null, pageUrl = "https://maple.test/app/list", title = "All homes", favicon = null)
        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                AddToHomeScreenSheet(
                    request = request,
                    onClose = { isClosed = true },
                    load = { details.await() },
                    onAdd = { app: WebApp, _: Bitmap, ownWindow: Boolean -> added += app to ownWindow },
                )
            }
        }
    }

    private fun addAndWait() {
        composeRule.onNodeWithText("Add").performClick()
        composeRule.waitUntil(5_000) { isClosed }
    }

    @Test
    fun ownWindow_startsWhereTheSiteSays_afterItsDetailsAreKnown() {
        show()
        composeRule.onNodeWithText("Add").assertIsNotEnabled()
        details.complete(WebAppDetails(manifestApp, icon = null, isMaskable = false))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home_screen_name").assertTextContains("Maple")
        addAndWait()
        assertEquals(listOf(manifestApp to true), added)
    }

    @Test
    fun page_opensTheCurrentAddress_andKeepsATypedName() {
        details.complete(WebAppDetails(manifestApp, icon = null, isMaskable = false))
        show()
        composeRule.onNodeWithTag("home_screen_own_window").performClick()
        composeRule.onNodeWithTag("home_screen_name").assertTextContains("All homes")
        composeRule.onNodeWithTag("home_screen_name").performTextReplacement("Flats")
        addAndWait()
        assertEquals("Flats", added.single().first.name)
        assertEquals("https://maple.test/app/list", added.single().first.startUrl)
        assertEquals(false, added.single().second)
    }
}
