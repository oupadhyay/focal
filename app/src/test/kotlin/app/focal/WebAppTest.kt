package app.focal

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.design.FocalBrowserSettings
import app.focal.engine.api.PageLoadError
import app.focal.engine.api.PageLoadErrorKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class WebAppTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val icon = Bitmap.createBitmap(432, 432, Bitmap.Config.ARGB_8888)
    private val maple = WebApp("Maple", "https://maple.test/app/?src=home", "https://maple.test/app/")

    private fun parse(json: String, page: String = "https://maple.test/app/list?id=4") =
        WebAppManifest.parse(json, "https://maple.test/app/m.json", page)

    @Test
    fun manifest_resolvesItsAddressesAndPrefersTheShortName() {
        val manifest = parse("""{"name":"Maple Rentals","short_name":"Maple","start_url":"./?src=home","scope":"/app/"}""")
        assertEquals("Maple", manifest?.name)
        assertEquals("https://maple.test/app/?src=home", manifest?.startUrl)
        assertEquals("https://maple.test/app/", manifest?.scope)
    }

    @Test
    fun manifest_cannotPointToAnotherSite() {
        val manifest = parse("""{"start_url":"https://evil.test/","scope":"https://evil.test/"}""")
        assertEquals("https://maple.test/app/list?id=4", manifest?.startUrl)
        assertEquals("https://maple.test/app/", manifest?.scope)
        assertNull(manifest?.name)
        assertNull(parse("<html>not found</html>"))
    }

    @Test
    fun manifest_ranksIconsAndSkipsTheOnesAndroidCannotDraw() {
        val manifest = parse(
            """{"icons":[
                {"src":"a.svg","sizes":"any"},
                {"src":"mono.png","sizes":"512x512","purpose":"monochrome"},
                {"src":"48.png","sizes":"48x48"},
                {"src":"512.png","sizes":"512x512"},
                {"src":"192.png","sizes":"96x96 192x192"},
                {"src":"mask.png","sizes":"512x512","purpose":"any maskable"},
                {"src":"data:image/png;base64,AAAA"}]}""",
        )
        assertEquals(
            listOf("mask.png", "192.png", "512.png", "48.png"),
            manifest?.icons?.map { it.url.substringAfterLast('/') },
        )
        assertEquals(true, manifest?.icons?.first()?.isMaskable)
    }

    @Test
    fun app_containsOnlyItsOwnPartOfTheSite() {
        assertTrue(maple.contains("https://maple.test/app/list"))
        assertTrue(maple.contains("https://MAPLE.test/app/"))
        assertFalse(maple.contains("https://maple.test/blog"))
        assertFalse(maple.contains("http://maple.test/app/"))
        assertFalse(maple.contains("https://maple.test.evil.test/app/"))
        assertFalse(maple.contains("https://accounts.maple.test/app/"))
        val http = WebApp("Old", "http://old.test/", WebApp.siteOf("http://old.test/a/b?c"))
        assertEquals("http://old.test/", http.scope)
        assertTrue("A move to https stays in the app", http.contains("https://old.test"))
    }

    @Test
    fun intent_keepsTheApp_andStillWorksWithoutExtras() {
        assertEquals(maple, WebApp.fromIntent(maple.toIntent(context)))
        val bare = WebApp.fromIntent(Intent(Intent.ACTION_VIEW, Uri.parse(maple.startUrl)))
        assertEquals(WebApp("maple.test", maple.startUrl, "https://maple.test/"), bare)
        assertNull(WebApp.fromIntent(Intent(Intent.ACTION_VIEW, Uri.parse("javascript:alert(1)"))))
        assertNull(WebApp.fromIntent(null))
    }

    @Test
    fun shortcuts_openTheAppWindowOrATab_andTheAppIsFoundAgain() {
        val app = FocalHomeScreenShortcut.buildAppShortcut(context, maple, icon)
        assertEquals(FocalWebAppActivity::class.java.name, app.intent?.component?.className)
        assertEquals("Maple", app.shortLabel)
        val page = FocalHomeScreenShortcut.buildPageShortcut(context, "https://maple.test/blog", "Blog", icon)
        assertEquals("Icons from before web apps keep working", "page:https://maple.test/blog", page.id)
        assertEquals(BrowserActivity::class.java.name, page.intent?.component?.className)

        assertNull(FocalHomeScreenShortcut.pinnedApp(context, maple.startUrl))
        context.getSystemService(ShortcutManager::class.java).requestPinShortcut(app, null)
        assertEquals(maple, FocalHomeScreenShortcut.pinnedApp(context, maple.startUrl))
    }

    @Test
    fun icon_fillsTheTileInItsOwnColour_andFallsBackToALetter() {
        val green = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val tile = FocalHomeScreenShortcut.renderIcon("Maple", green, isMaskable = true)
        assertEquals(Color.GREEN, tile.getPixel(2, 2))
        val letter = FocalHomeScreenShortcut.renderIcon("Maple", null, isMaskable = false)
        assertEquals(Color.rgb(24, 24, 26), letter.getPixel(2, 2))
        assertEquals(288, FocalHomeScreenShortcut.visiblePart(letter).width)
    }

    @Test
    fun savedIcons_areRemovedWithTheirApp() {
        val other = WebApp("Other", "https://other.test/", "https://other.test/")
        WebAppIcons.save(context, maple, icon, keepIds = setOf(FocalHomeScreenShortcut.appId(maple)))
        assertNotNull(WebAppIcons.load(context, maple))
        WebAppIcons.save(context, other, icon, keepIds = setOf(FocalHomeScreenShortcut.appId(other)))
        assertNotNull(WebAppIcons.load(context, other))
        assertNull(WebAppIcons.load(context, maple))
    }

    /** Compose applies a state change in a main thread task. If it is lost, no later Compose test gets idle. */
    @After
    fun applyComposeState() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun signInWindow_opensOnTopWithTheUsersSettings_andIsDisposedWhenClosed() {
        val vm = FocalCustomTabViewModel(FakeCustomTabEngine())
        val main = FakeCustomTabSession()
        val popup = FakeCustomTabSession(sessionId = "popup")
        vm.acceptPopups(main) { FocalBrowserSettings(globalPrivacyControlEnabled = false) }
        main.popupHandler?.invoke(popup)
        assertEquals(listOf(popup), vm.popups.toList())
        assertFalse(popup.gpcEnabled)
        assertNotNull("A sign-in window can open another one", popup.popupHandler)
        vm.closePopup(popup)
        assertTrue(popup.disposed)
        assertTrue(vm.popups.isEmpty())
        vm.closePopup(main)
        assertFalse("The app itself is not a popup", main.disposed)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedPage_loadsAgainOnceWhenTheConnectionReturns() = runTest {
        val network = object : ConnectivityObserver {
            override val snapshot = MutableStateFlow(NetworkSnapshot(NetworkValidationState.VALIDATED_ONLINE))
            var isObserving = false
            override fun startObserving() { isObserving = true }
            override fun stopObserving() { isObserving = false }
        }
        val session = FakeCustomTabSession()
        val job = launch { session.reloadWhenOnline(network) }
        advanceUntilIdle()
        assertFalse("Nothing to watch for while the page is fine", network.isObserving)

        session.mutableState.value = session.mutableState.value.copy(
            loadError = PageLoadError(
                url = "https://maple.test/",
                domain = "maple.test",
                errorCode = -2,
                kind = PageLoadErrorKind.OFFLINE,
                isRetryable = true,
                isAutoReloadEligible = true,
            ),
        )
        advanceUntilIdle()
        assertTrue(network.isObserving)
        assertEquals("No loop while the network says it is online", 0, session.retryCalls)
        network.snapshot.value = NetworkSnapshot(NetworkValidationState.OFFLINE)
        advanceUntilIdle()
        network.snapshot.value = NetworkSnapshot(NetworkValidationState.VALIDATED_ONLINE)
        advanceUntilIdle()
        assertEquals(1, session.retryCalls)
        assertFalse(network.isObserving)
        job.cancel()
    }
}
