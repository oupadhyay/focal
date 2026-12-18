package app.focal

import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import android.view.MotionEvent
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.browser.customtabs.CustomTabsService
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.focal.adblock.NativeAdblockController
import app.focal.design.AppChromeTheme
import app.focal.design.FocalAppearanceStore
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.webview.FocalDarkReaderEngine
import app.focal.engine.webview.WebViewSession
import app.focal.feature.search.LaunchKeyboardStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import org.junit.FixMethodOrder
import org.junit.runners.MethodSorters
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end Android Emulator verification suite running on a real KVM-accelerated API 34 device.
 *
 * Verifies:
 * 1. Search-First cold launch + real soft IME + `LaunchKeyboardStore` persisted height + native
 *    Rust `libfocal_adblock.so` JNI adblock engine blocking `doubleclick.net`.
 * 2. Dismissing Search Sheet reveals Calm Optical Launch Canvas & 3-part Smoked Glass bottom bar,
 *    and tapping the bottom bar pill re-opens Search Sheet cleanly.
 * 3. Double-space `git  ` activates `[GitHub x]` chip (with zero permanent hint banner).
 * 4. Zero-network offline inline unit conversion (`180 lbs in kg` -> `81.65 kg`) + real Android
 *    `ClipboardManager` copy and inline calculator (`48 * 1.0825` -> `51.96`).
 * 5. Real Chromium `WebView` navigation (`example.com`) with zero crashes.
 * 6. Page Menu (`Translate Page` + `Reader Mode`) & `Site Settings` toggles + Back dismissal.
 *
 * Captures full-window SurfaceFlinger screenshots (including live WebView and soft IME) to
 * `/sdcard/Android/data/app.focal/files/emulator-shots/` for visual inspection.
 */
// Deterministic order: the end-to-end flow asserts on a fresh tab set, so the network-error test
// (which persists an unreachable tab to Room) must run after it rather than in JUnit's hash order.
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
@RunWith(AndroidJUnit4::class)
class FocalEmulatorVerificationTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun endToEnd_coldLaunch_rustAdblock_searchInlineAnswers_liveWebView_andPageMenu() {
        val app = composeRule.activity.application as FocalApplication

        // 1. Cold launch opens Search-First Sheet immediately with real favicons & no hint banner
        composeRule.waitUntil(timeoutMillis = 15_000L) {
            runCatching {
                composeRule.onAllNodesWithText("GitHub").fetchSemanticsNodes().isNotEmpty() &&
                    composeRule.onAllNodesWithText("Search or enter address").fetchSemanticsNodes().isNotEmpty()
            }.getOrDefault(false)
        }
        composeRule.onNodeWithText("GitHub").assertIsDisplayed()
        composeRule.onNodeWithText("Wikipedia").assertIsDisplayed()
        composeRule.onNodeWithText("for site search", substring = true).assertDoesNotExist()

        // Verify native Rust adblock-rs engine (libfocal_adblock.so) initialized on Android x86_64
        val nativeAdblock = app.adblockController as? NativeAdblockController
        val deadline = SystemClock.uptimeMillis() + 10_000L
        while (nativeAdblock != null && !nativeAdblock.isNativeEngineActive && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(100L)
        }
        assertTrue(
            "Expected native Rust libfocal_adblock.so engine to be active on emulator",
            nativeAdblock?.isNativeEngineActive == true,
        )
        val adDecision = app.adblockController.checkNetworkRequest(
            requestUrl = "https://doubleclick.net/ads.js",
            sourceUrl = "https://example.com",
            resourceType = "script",
        )
        assertTrue("Expected native adblock-rs to block doubleclick.net", adDecision.matched)

        // Verify real Android API 34 PackageManagerService resolves Focal for GitHub Release
        // MIME-typed HTTPS downloads and browser selector intents (and ignores local file://)
        val pm = app.packageManager
        fun resolvesActivity(intent: Intent, className: String): Boolean =
            pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).any {
                it.activityInfo?.packageName == app.packageName &&
                    it.activityInfo?.name == className
            }
        val mainName = MainActivity::class.java.name
        val routerName = FocalIntentRouterActivity::class.java.name
        val githubApkUri = Uri.parse(
            "https://github.com/oupadhyay/focal/releases/download/v0.1.73/focal-arm64-v8a.apk",
        )
        assertTrue(
            "Android PackageManager must list Focal router for GitHub HTTPS APK download intents",
            resolvesActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(githubApkUri, "application/vnd.android.package-archive"),
                routerName,
            ),
        )
        assertTrue(
            "Android PackageManager must list Focal router for GitHub HTTPS octet-stream download intents",
            resolvesActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(githubApkUri, "application/octet-stream"),
                routerName,
            ),
        )
        assertTrue(
            "Android PackageManager must list MainActivity for browser selector intents",
            resolvesActivity(
                Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_BROWSER).apply {
                    data = githubApkUri
                },
                mainName,
            ),
        )
        val fileIntent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///sdcard/photo.jpg"), "image/jpeg")
        assertFalse(
            "Android PackageManager must NOT match Focal for local file:// intents",
            resolvesActivity(fileIntent, mainName) || resolvesActivity(fileIntent, routerName),
        )
        assertTrue(
            "Android PackageManager must expose FocalCustomTabsService for Custom Tabs discovery",
            pm.queryIntentServices(
                Intent(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION).setPackage(app.packageName),
                0,
            ).any { it.serviceInfo?.name == FocalCustomTabsService::class.java.name },
        )
        assertTrue(
            "Android NetworkSecurityPolicy must permit cleartext traffic for user-initiated HTTP navigation and redirects",
            NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted,
        )
        assertTrue(
            "Android NetworkSecurityPolicy must permit cleartext HTTP redirect probes to openrouter.ai",
            NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("openrouter.ai"),
        )

        // Wait for first-boot Gboard IME animation + LaunchKeyboardStore 180ms stabilize debounce
        // (uses composeRule.waitUntil so Compose's test clock advances LaunchedEffect delays)
        val keyboardStore = LaunchKeyboardStore(composeRule.activity)
        val initialImeReady = runCatching {
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                keyboardStore.readHeightPx(isLandscape = false) > 0
            }
            true
        }.getOrDefault(false)
        if (!initialImeReady) {
            // Fresh emulator boots can still be starting Gboard on first run; retry focus + IME show
            for (attempt in 1..3) {
                composeRule.onNode(hasSetTextAction()).performClick()
                composeRule.runOnUiThread {
                    val imm = composeRule.activity.getSystemService(
                        android.view.inputmethod.InputMethodManager::class.java,
                    )
                    val targetView = composeRule.activity.currentFocus
                        ?: composeRule.activity.window.decorView
                    imm?.showSoftInput(targetView, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                    androidx.core.view.WindowCompat.getInsetsController(
                        composeRule.activity.window,
                        composeRule.activity.window.decorView,
                    ).show(androidx.core.view.WindowInsetsCompat.Type.ime())
                }
                val becameReady = runCatching {
                    composeRule.waitUntil(timeoutMillis = 7_000L) {
                        keyboardStore.readHeightPx(isLandscape = false) > 0
                    }
                    true
                }.getOrDefault(false)
                if (becameReady) break
                if (attempt < 3) SystemClock.sleep(1_000L)
            }
        }
        val persistedImePx = keyboardStore.readHeightPx(isLandscape = false)
        SystemClock.sleep(250L)
        captureEmulatorScreenshot("01_emulator_cold_launch_search.png")
        assertTrue(
            "Expected LaunchKeyboardStore to persist real soft keyboard height (>0px), got $persistedImePx",
            persistedImePx > 0,
        )

        // 2. Dismiss Search Sheet via Back to verify Calm Optical Launch Canvas & 3-part bottom bar
        composeRule.runOnIdle {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithText("GitHub").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Focal").fetchSemanticsNodes().isNotEmpty()
        }
        SystemClock.sleep(450L)
        composeRule.onNodeWithText("Focal").assertIsDisplayed()
        composeRule.onNodeWithText("Search or enter address").assertIsDisplayed()
        captureEmulatorScreenshot("02_emulator_calm_canvas.png")

        // Re-open Search Sheet from bottom bar pill (exercises zero-jump persisted IME height)
        composeRule.onNodeWithText("Search or enter address").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithText("GitHub").fetchSemanticsNodes().isNotEmpty()
        }

        // 2b. Verify 1-tap inline Default Search Engine switcher right inside Search Sheet
        composeRule.onNodeWithTag("search_engine_switcher_button").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Google AI").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Default Search Engine").assertIsDisplayed()
        composeRule.onNodeWithText("Google").assertIsDisplayed()
        composeRule.onNodeWithText("Google AI").assertIsDisplayed()
        SystemClock.sleep(250L)
        captureEmulatorScreenshot("03b_emulator_search_engine_picker.png")
        composeRule.onNodeWithText("Google AI").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Default Search Engine").fetchSemanticsNodes().isEmpty()
        }

        // 3. Verify double-space "git  " activates [GitHub x] chip
        composeRule.onNode(hasSetTextAction()).performTextInput("git  ")
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            runCatching {
                composeRule.onNodeWithContentDescription("Remove GitHub filter").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        SystemClock.sleep(350L)
        captureEmulatorScreenshot("03_emulator_github_chip.png")

        // 4. Dismiss chip, verify offline inline unit conversion + real Android clipboard copy + math
        composeRule.onNodeWithContentDescription("Remove GitHub filter").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasSetTextAction()).performTextClearance()
        composeRule.onNode(hasSetTextAction()).performTextInput("180 lbs in kg")
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("81.65 kg").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("81.65 kg").assertIsDisplayed()
        SystemClock.sleep(300L)
        captureEmulatorScreenshot("04_emulator_inline_answer.png")

        // Tap inline answer card to copy directly to real Android ClipboardManager
        composeRule.onNodeWithText("81.65 kg").performClick()
        composeRule.waitForIdle()
        var copiedText: String? = null
        composeRule.runOnIdle {
            val cm = composeRule.activity.getSystemService(ClipboardManager::class.java)
            copiedText = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        }
        assertEquals("81.6466 kg", copiedText)

        // Verify offline calculator answer
        composeRule.onNode(hasSetTextAction()).performTextClearance()
        composeRule.onNode(hasSetTextAction()).performTextInput("48 * 1.0825")
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("= 51.96").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("= 51.96").assertIsDisplayed()

        // 5. Navigate to real https://example.com in Chromium WebView (verifies zero WebView crash)
        composeRule.onNode(hasSetTextAction()).performTextClearance()
        composeRule.onNode(hasSetTextAction()).performTextInput("example.com")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Go").performClick()

        composeRule.waitUntil(timeoutMillis = 20_000L) {
            composeRule.onAllNodesWithText("Go").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("example.com").fetchSemanticsNodes().isNotEmpty()
        }
        // Allow real Chromium WebView to finish painting page pixels
        SystemClock.sleep(3_000L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("example.com").assertIsDisplayed()
        val webViewportBounds = composeRule.onNodeWithTag("web_engine_viewport_host")
            .fetchSemanticsNode().boundsInRoot
        val bottomBarTabsBounds = composeRule.onNodeWithContentDescription("Open Tabs")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "WebView bottom (${webViewportBounds.bottom}) must sit cleanly above bottom bar top (${bottomBarTabsBounds.top})",
            webViewportBounds.bottom <= bottomBarTabsBounds.top + 2f,
        )
        captureEmulatorScreenshot("05_emulator_live_webview.png")

        // 5b. Pull down from top of live Chromium WebView at real 60Hz VSync cadence to verify Smoked Glass pull-to-refresh
        val instr = InstrumentationRegistry.getInstrumentation()
        val pullCx = (webViewportBounds.left + webViewportBounds.right) * 0.5f
        val pullStartY = webViewportBounds.top + (webViewportBounds.height * 0.22f)
        val pullEndY = webViewportBounds.top + (webViewportBounds.height * 0.68f)
        val pullDownTime = SystemClock.uptimeMillis()
        val pullDown = MotionEvent.obtain(pullDownTime, pullDownTime, MotionEvent.ACTION_DOWN, pullCx, pullStartY, 0)
        try {
            instr.sendPointerSync(pullDown)
        } finally {
            pullDown.recycle()
        }
        try {
            val pullSteps = 22
            for (s in 1..pullSteps) {
                SystemClock.sleep(16L)
                val now = SystemClock.uptimeMillis()
                val y = pullStartY + (pullEndY - pullStartY) * (s.toFloat() / pullSteps)
                val moveEv = MotionEvent.obtain(pullDownTime, now, MotionEvent.ACTION_MOVE, pullCx, y, 0)
                try {
                    instr.sendPointerSync(moveEv)
                } finally {
                    moveEv.recycle()
                }
            }
            SystemClock.sleep(140L)
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("pull_to_refresh_puck").assertIsDisplayed()
            captureEmulatorScreenshot("05b_emulator_pull_to_refresh.png")
        } finally {
            val pullUp = MotionEvent.obtain(
                pullDownTime,
                SystemClock.uptimeMillis(),
                MotionEvent.ACTION_UP,
                pullCx,
                pullEndY,
                0,
            )
            try {
                instr.sendPointerSync(pullUp)
            } finally {
                pullUp.recycle()
            }
        }
        SystemClock.sleep(1_400L)
        composeRule.waitForIdle()

        // 6. Open Page Menu (Actions + Bookmarks + on-device Translate Page row + Site Settings subtab)
        composeRule.onNodeWithContentDescription("Page Menu").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Translate Page").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Bookmarks").assertIsDisplayed()
        composeRule.onNodeWithText("Reader Mode").assertIsDisplayed()
        composeRule.onNodeWithText("Translate Page").assertIsDisplayed()
        composeRule.onNodeWithText("Pin").assertDoesNotExist()
        SystemClock.sleep(300L)
        captureEmulatorScreenshot("06_emulator_page_menu.png")

        composeRule.onAllNodesWithText("Site Settings")[0].performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Block Ads & Trackers").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Dark Web Pages").assertIsDisplayed()
        composeRule.onNodeWithText("Editorial Fonts").assertIsDisplayed()
        composeRule.onNodeWithText("Auto Reader Mode").assertIsDisplayed()
        composeRule.onNodeWithText("App Theme").assertIsDisplayed()
        composeRule.onNodeWithText("Dark").assertIsDisplayed()
        composeRule.onNodeWithText("Light").assertIsDisplayed()
        composeRule.onNodeWithText("System").assertIsDisplayed()
        assertEquals(
            AppChromeTheme.DARK,
            FocalAppearanceStore(composeRule.activity).readTheme(),
        )
        SystemClock.sleep(300L)
        captureEmulatorScreenshot("07_emulator_site_settings.png")

        // First Back pops Site Settings tab -> Actions tab inside Page Menu
        composeRule.runOnIdle {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Block Ads & Trackers").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Translate Page").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Translate Page").assertIsDisplayed()

        // Second Back dismisses Page Menu cleanly back to live WebView
        composeRule.runOnIdle {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Translate Page").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("example.com").assertIsDisplayed()

        // 7. Open YAB-style Stacked Tab Switcher (Dark default even from light example.com + top Space groups)
        composeRule.onNodeWithContentDescription("Open Tabs").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Personal").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Work").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Personal").assertIsDisplayed()
        composeRule.onNodeWithText("Work").assertIsDisplayed()
        composeRule.onNodeWithText("Private").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Bookmarks").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Done").assertIsDisplayed()
        SystemClock.sleep(450L)
        captureEmulatorScreenshot("07b_emulator_yab_tab_switcher.png")

        // Verify persisted tab preview in tab_thumbs_v3 captured clean WebView example.com pixels
        // (crisp WebP up to 720px wide, never blank, and never leaking TabSwitcherSheet chrome).
        // Note: example.com adapts to prefers-color-scheme: dark under Focal's dark theme, so
        // assert valid portrait dimensions, real rendered contrast, and absence of overlay chrome
        // rather than assuming a bright-white page background.
        val thumbDir = File(app.cacheDir, "tab_thumbs_v3")
        val thumbDeadline = SystemClock.uptimeMillis() + 5_000L
        var thumbFile: File? = null
        while (thumbFile == null && SystemClock.uptimeMillis() < thumbDeadline) {
            thumbFile = thumbDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".webp") && it.length() > 0L }
                ?.maxByOrNull { it.lastModified() }
            if (thumbFile == null) SystemClock.sleep(100L)
        }
        assertNotNull("Expected non-empty WebView WebP thumbnail in tab_thumbs_v3 after opening Tab Switcher", thumbFile)
        assertFalse(
            "Legacy tab_thumbs directory should not exist after v3 migration",
            File(app.cacheDir, "tab_thumbs").exists(),
        )
        assertFalse(
            "Legacy tab_thumbs_v2 directory should not exist after v3 migration",
            File(app.cacheDir, "tab_thumbs_v2").exists(),
        )
        val previewBmp = android.graphics.BitmapFactory.decodeFile(thumbFile!!.absolutePath)
        assertNotNull("Expected decodable preview WebP", previewBmp)
        try {
            val bmp = previewBmp!!
            assertTrue(
                "Expected crisp portrait thumbnail with width in 180..720, got ${bmp.width}x${bmp.height}",
                bmp.width in 180..720 && bmp.height > bmp.width,
            )
            var minLuma = 1.0
            var maxLuma = 0.0
            for (row in 0 until 24) {
                val y = (bmp.height * (row + 1)) / 25
                for (col in 0 until 16) {
                    val x = (bmp.width * (col + 1)) / 17
                    val px = bmp.getPixel(x, y)
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF
                    val luma = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
                    if (luma < minLuma) minLuma = luma
                    if (luma > maxLuma) maxLuma = luma
                }
            }
            assertTrue(
                "Expected rendered WebView page content with real contrast (spread > 0.25), got min=$minLuma max=$maxLuma",
                (maxLuma - minLuma) > 0.25,
            )
            // Verify TabSwitcherSheet's coral Personal space pill dot (#F4725E) never leaked into top strip
            var leakedCoralPixels = 0
            val topBandBottom = (bmp.height * 0.20f).toInt().coerceAtLeast(1)
            for (y in 0 until topBandBottom step 2) {
                for (x in 0 until bmp.width step 2) {
                    val px = bmp.getPixel(x, y)
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF
                    if (r > 170 && (r - b) > 70 && (r - g) > 40) {
                        leakedCoralPixels++
                    }
                }
            }
            assertEquals(
                "TabSwitcherSheet Space-pill chrome leaked into WebView preview top strip",
                0,
                leakedCoralPixels,
            )
        } finally {
            previewBmp?.recycle()
        }

        // 7b. Press-and-hold front tab card and drag onto "Work" pill to move tab between groups
        val frontCard = composeRule.onNodeWithTag("front_tab_card")
        val cardBounds = frontCard.fetchSemanticsNode().boundsInRoot
        val workBounds = composeRule.onNodeWithText("Work").fetchSemanticsNode().boundsInRoot
        val targetInCardLocal = Offset(
            x = workBounds.center.x - cardBounds.left,
            y = workBounds.center.y - cardBounds.top,
        )
        frontCard.performTouchInput {
            down(center)
            advanceEventTime(380L)
            val start = center
            for (step in 1..8) {
                advanceEventTime(25L)
                val fraction = step / 8f
                moveTo(
                    Offset(
                        x = start.x + (targetInCardLocal.x - start.x) * fraction,
                        y = start.y + (targetInCardLocal.y - start.y) * fraction,
                    ),
                )
            }
            advanceEventTime(80L)
            up()
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Moved to Work").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Moved to Work").assertIsDisplayed()
        composeRule.onNodeWithText("View").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Moved to Work").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("Example Domain").fetchSemanticsNodes().isNotEmpty()
        }
        SystemClock.sleep(350L)
        captureEmulatorScreenshot("07d_emulator_tab_moved_to_work.png")

        // 7c. Swipe up front card in Work to close, confirm zero ghost snap-back after 350ms, then Undo cleanly
        val swipeCardBounds = composeRule.onNodeWithTag("front_tab_card")
            .fetchSemanticsNode().boundsInRoot
        composeRule.onNodeWithTag("front_tab_card").performTouchInput {
            val cx = width * 0.5f
            val startY = height * 0.78f
            val endY = height * 0.08f
            down(Offset(cx, startY))
            for (step in 1..6) {
                advanceEventTime(20L)
                val t = step / 6f
                moveTo(Offset(cx, startY + (endY - startY) * t))
            }
            up()
        }
        assertTrue(swipeCardBounds.height > 0f)
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("No Tabs in Work").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Undo").fetchSemanticsNodes().isNotEmpty()
        }
        // Wait well past the old 180ms reset window to prove zero ghost card snap-back
        SystemClock.sleep(350L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("No Tabs in Work").assertIsDisplayed()
        composeRule.onNodeWithText("Undo").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithTag("front_tab_card").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Undo").fetchSemanticsNodes().isEmpty()
        }

        // 8. Open dedicated Bookmarks sheet from Tab Switcher bottom-left button (zero Pinned section)
        composeRule.onNodeWithContentDescription("Bookmarks").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Bookmarks").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("All").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Bookmarks").assertIsDisplayed()
        composeRule.onNodeWithText("Pinned").assertDoesNotExist()
        SystemClock.sleep(300L)
        captureEmulatorScreenshot("07c_emulator_bookmarks_sheet.png")

        // Dismiss Bookmarks via Back and verify clean return to WebView
        composeRule.runOnIdle {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("New Folder").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("example.com").assertIsDisplayed()

        // 9. Open Local Browsing History via Page Menu (verifies Room v3 HistoryDao logged example.com)
        composeRule.onNodeWithContentDescription("Page Menu").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("History").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Settings").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Find in Page").assertIsDisplayed()
        composeRule.onNodeWithText("Hide Elements").assertIsDisplayed()
        composeRule.onNodeWithText("History").assertIsDisplayed()
        composeRule.onNodeWithText("Downloads").assertIsDisplayed()
        composeRule.onNodeWithText("Settings").assertIsDisplayed()

        composeRule.onNodeWithText("History").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Today").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("example.com").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Today").assertIsDisplayed()
        SystemClock.sleep(300L)
        captureEmulatorScreenshot("07e_emulator_history_sheet.png")

        composeRule.runOnIdle {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Today").fetchSemanticsNodes().isEmpty()
        }

        // 10. Open Global Settings via Page Menu (compact 4-row hub -> Appearance & Tab Tidying -> Back)
        composeRule.onNodeWithContentDescription("Page Menu").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Settings").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Settings").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Privacy & Security").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Search Engine").assertIsDisplayed()
        composeRule.onNodeWithText("Appearance").assertIsDisplayed()
        composeRule.onNodeWithText("AI").assertIsDisplayed()
        composeRule.onNodeWithText("Privacy & Security").assertIsDisplayed()
        composeRule.onNodeWithText("About").assertIsDisplayed()
        SystemClock.sleep(300L)
        captureEmulatorScreenshot("07f_emulator_global_settings.png")

        // Drill into Appearance sub-page to verify Theme, Scroll-Hide, App Links, and Tab Tidying
        composeRule.onNodeWithText("Appearance").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Hide Bar on Scroll").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Hide Bar on Scroll").assertIsDisplayed()
        composeRule.onNodeWithText("Open Links in Apps").assertIsDisplayed()
        composeRule.onNodeWithText("Auto-Tidy by Category").assertIsDisplayed()
        SystemClock.sleep(300L)
        captureEmulatorScreenshot("07f2_emulator_settings_appearance.png")

        // First Back pops Appearance sub-page back to Root Settings hub
        composeRule.runOnIdle {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Search Engine").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Search Engine").assertIsDisplayed()

        // Drill into AI hub -> verify Engine, Connections, and Privacy sub-pages
        composeRule.onNodeWithText("AI").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Connections").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Engine").assertIsDisplayed()
        composeRule.onNodeWithText("Connections").assertIsDisplayed()
        composeRule.onNodeWithText("Privacy").assertIsDisplayed()
        SystemClock.sleep(250L)
        captureEmulatorScreenshot("07f3_emulator_settings_ai.png")

        // Drill into AI -> Connections and verify Gemini 4 Hydrogen & OpenRouter above the fold
        composeRule.onNodeWithText("Connections").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Gemini 4 Hydrogen").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Gemini 4 Hydrogen").assertIsDisplayed()
        composeRule.onNodeWithText("Sign in with OpenRouter").assertIsDisplayed()
        SystemClock.sleep(250L)
        captureEmulatorScreenshot("07f4_emulator_settings_ai_connections.png")

        // System Back pops Connections -> AI hub (not directly to Root!)
        composeRule.runOnIdle {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Privacy").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Privacy").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("OpenRouter privacy settings ↗").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("OpenRouter privacy settings ↗").assertIsDisplayed()
        SystemClock.sleep(250L)
        captureEmulatorScreenshot("07f5_emulator_settings_ai_privacy.png")

        // System Back pops Privacy -> AI hub -> Root Settings hub
        composeRule.runOnIdle {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Engine").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.runOnIdle {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Search Engine").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Search Engine").assertIsDisplayed()

        // Second Back dismisses Global Settings sheet cleanly
        composeRule.runOnIdle {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Search Engine").fetchSemanticsNodes().isEmpty()
        }

        // 11. Open Find in Page over live example.com WebView, search "Domain", and close cleanly
        composeRule.onNodeWithContentDescription("Page Menu").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("Find in Page").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Find in Page").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            runCatching {
                composeRule.onNodeWithTag("find_in_page_bar").assertIsDisplayed()
                composeRule.onNodeWithTag("find_in_page_input").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        composeRule.onNodeWithTag("find_in_page_input").performTextInput("Domain")
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("1/", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Domain").assertIsDisplayed()
        SystemClock.sleep(300L)
        composeRule.waitForIdle()
        captureEmulatorScreenshot("07g_emulator_find_in_page.png")

        composeRule.onNodeWithContentDescription("Close find").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithText("example.com").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("example.com").assertIsDisplayed()
    }

    @Test
    fun darkWebPages_dynamicallyDarkensLightPageAndRestoresCleanly() {
        val loadedLatch = CountDownLatch(1)
        val webViewRef = AtomicReference<WebView?>(null)
        val lightHtml = """
            <!doctype html>
            <html>
            <head>
              <meta charset="utf-8" />
              <style>
                body { background-color: #ffffff; color: #111827; margin: 0; padding: 16px; }
                #card { background-color: #f3f4f6; border: 1px solid #e5e7eb; padding: 12px; }
                #link { color: #1d4ed8; }
              </style>
            </head>
            <body>
              <svg width="24" height="24"><path id="logo" d="M0 0h24v24H0z" fill="#000000" /></svg>
              <div id="card">
                <p id="copy">Bright light article body</p>
                <a id="link" href="https://example.com">Read more</a>
                <img id="photo" src="data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7" width="10" height="10" />
              </div>
            </body>
            </html>
        """.trimIndent()

        val rootGroup = composeRule.activity.window.decorView as android.view.ViewGroup
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val wv = WebView(composeRule.activity).apply {
                settings.javaScriptEnabled = true
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        loadedLatch.countDown()
                    }
                }
            }
            webViewRef.set(wv)
            rootGroup.addView(
                wv,
                android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            wv.loadDataWithBaseURL("https://light-fixture.focal.test/", lightHtml, "text/html", "UTF-8", null)
        }
        try {
            assertTrue("Light fixture page failed to load in Chromium WebView", loadedLatch.await(15, TimeUnit.SECONDS))
            val wv = webViewRef.get()!!

            fun evalJson(script: String): JSONObject {
                val resLatch = CountDownLatch(1)
                val rawRef = AtomicReference<String>("")
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    wv.evaluateJavascript(script) { raw ->
                        rawRef.set(raw ?: "")
                        resLatch.countDown()
                    }
                }
                assertTrue("evaluateJavascript timed out", resLatch.await(10, TimeUnit.SECONDS))
                val unquoted = org.json.JSONTokener(rawRef.get()).nextValue().toString()
                return JSONObject(unquoted)
            }

            fun parseRgb(css: String): Triple<Int, Int, Int> {
                val m = Regex("""rgba?\(\s*(\d+),\s*(\d+),\s*(\d+)""").find(css)
                    ?: throw AssertionError("Unexpected CSS color: $css")
                return Triple(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            }

            // 1. Enable FocalDarkReaderEngine on bright white page
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                wv.evaluateJavascript(FocalDarkReaderEngine.buildEnableScript(), null)
            }
            // Wait 350ms to confirm dark styles STAY applied and never flash-and-revert to white
            SystemClock.sleep(350L)

            // Append a late SPA node to verify MutationObserver darkens dynamic content too
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                wv.evaluateJavascript(
                    "var d=document.createElement('div');d.id='late';d.style.backgroundColor='#ffffff';d.style.color='#000000';d.textContent='SPA';document.body.appendChild(d);",
                    null,
                )
            }
            SystemClock.sleep(160L)

            val darkProbe = evalJson(
                """
                (function() {
                  return JSON.stringify({
                    bodyBg: getComputedStyle(document.body).backgroundColor,
                    cardBg: getComputedStyle(document.getElementById('card')).backgroundColor,
                    copyColor: getComputedStyle(document.getElementById('copy')).color,
                    linkColor: getComputedStyle(document.getElementById('link')).color,
                    logoFill: getComputedStyle(document.getElementById('logo')).fill,
                    imgFilter: getComputedStyle(document.getElementById('photo')).filter,
                    lateBg: getComputedStyle(document.getElementById('late')).backgroundColor
                  });
                })();
                """.trimIndent(),
            )

            val (br, bg, bb) = parseRgb(darkProbe.getString("bodyBg"))
            assertTrue("Body background must remain dark (got ${darkProbe.getString("bodyBg")})", br < 40 && bg < 40 && bb < 40)

            val (cr, cg, cb) = parseRgb(darkProbe.getString("cardBg"))
            assertTrue("Card background must be dark charcoal (got ${darkProbe.getString("cardBg")})", cr < 55 && cg < 55 && cb < 55)

            val (tr, tg, tb) = parseRgb(darkProbe.getString("copyColor"))
            assertTrue("Body text must be crisp light (got ${darkProbe.getString("copyColor")})", tr > 180 && tg > 180 && tb > 180)

            val (lr, _, lb) = parseRgb(darkProbe.getString("linkColor"))
            assertTrue("Blue link must brighten while staying blue (got ${darkProbe.getString("linkColor")})", lb > lr && lb > 180)

            val (sr, sg, sb) = parseRgb(darkProbe.getString("logoFill"))
            assertTrue("Black SVG logo fill must lighten on dark canvas (got ${darkProbe.getString("logoFill")})", sr > 180 && sg > 180 && sb > 180)

            assertEquals("Images must never be filter-inverted", "none", darkProbe.getString("imgFilter"))

            val (mr, mg, mb) = parseRgb(darkProbe.getString("lateBg"))
            assertTrue("SPA dynamically added light div must darken via MutationObserver (got ${darkProbe.getString("lateBg")})", mr < 40 && mg < 40 && mb < 40)

            captureEmulatorScreenshot("07h_emulator_dark_web_page.png")

            // 2. Disable FocalDarkReaderEngine and verify exact original white background is restored cleanly
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                wv.evaluateJavascript(FocalDarkReaderEngine.buildDisableScript(), null)
            }
            SystemClock.sleep(150L)

            val restoredProbe = evalJson(
                """
                (function() {
                  return JSON.stringify({
                    bodyBg: getComputedStyle(document.body).backgroundColor,
                    hasBaseStyle: !!document.getElementById('${FocalDarkReaderEngine.BASE_STYLE_ID}')
                  });
                })();
                """.trimIndent(),
            )
            assertEquals("rgb(255, 255, 255)", restoredProbe.getString("bodyBg"))
            assertFalse(restoredProbe.getBoolean("hasBaseStyle"))
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                webViewRef.get()?.let { wv ->
                    rootGroup.removeView(wv)
                    wv.destroy()
                }
            }
        }
    }

    @Test
    fun networkErrorRecovery_rendersSmokedGlassCanvasAndPreservesDomain() {
        // Cold launch opens Search Sheet directly; navigate to an unreachable .invalid domain
        composeRule.waitUntil(timeoutMillis = 15_000L) {
            runCatching {
                composeRule.onAllNodesWithText("Search or enter address").fetchSemanticsNodes().isNotEmpty()
            }.getOrDefault(false)
        }
        composeRule.onNode(hasSetTextAction()).performTextInput("https://unreachable-focal-test.invalid/")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Go").performClick()

        // Verify Chromium's error triggers Focal's Smoked Glass recovery overlay (never stark chrome-error://)
        composeRule.waitUntil(timeoutMillis = 20_000L) {
            composeRule.onAllNodesWithTag("page_error_recovery_canvas").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithTag("page_error_retry_button").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("page_error_recovery_canvas").assertIsDisplayed()
        composeRule.onNodeWithTag("page_error_retry_button").assertIsDisplayed()
        composeRule.onAllNodesWithText("chrome-error", substring = true).fetchSemanticsNodes().let { nodes ->
            assertTrue("chrome-error:// URL must never leak to UI", nodes.isEmpty())
        }
        SystemClock.sleep(350L)
        captureEmulatorScreenshot("07i_emulator_network_error_recovery.png")
    }

    @Test
    fun zz_blobAndDataEncryptedPdfDownloads_saveBitForBitToMediaStore() {
        val app = composeRule.activity.application as FocalApplication
        val context = composeRule.activity

        // 0. Ensure native Rust adblock engine never blocks UIDAI myAadhaar / Tathya API endpoints
        val uidaiDecision = app.adblockController.checkNetworkRequest(
            requestUrl = "https://tathya.uidai.gov.in/downloadAadhaarService/api/aadhaar/download",
            sourceUrl = "https://myaadhaar.uidai.gov.in/",
            resourceType = "xmlhttprequest",
        )
        assertFalse(
            "Native adblock-rs must not block UIDAI Aadhaar download API",
            uidaiDecision.matched,
        )

        // Build deterministic 420 KiB encrypted-style PDF (> 384 KiB chunk size to test multi-chunk transfer)
        val header = "%PDF-1.7\n1 0 obj<</Filter/Standard/V 4/R 4>>endobj\n".toByteArray(Charsets.ISO_8859_1)
        val footer = "\n%%EOF".toByteArray(Charsets.ISO_8859_1)
        val expectedBlobPdf = ByteArray(420_000) { idx ->
            when {
                idx < header.size -> header[idx]
                idx >= 420_000 - footer.size -> footer[idx - (420_000 - footer.size)]
                else -> ((idx * 31 + 7) and 0xFF).toByte()
            }
        }
        val expectedWindowOpenPdf = "%PDF-1.6\n1 0 obj<</Encrypt 2 0 R /WindowOpen true>>endobj\n%%EOF"
            .toByteArray(Charsets.ISO_8859_1)
        val expectedDataUriPdf = "%PDF-1.7\n1 0 obj<</Encrypt 3 0 R /DataUri true>>endobj\n%%EOF"
            .toByteArray(Charsets.ISO_8859_1)

        val windowOpenB64 = Base64.getEncoder().encodeToString(expectedWindowOpenPdf)
        val dataUriB64 = Base64.getEncoder().encodeToString(expectedDataUriPdf)

        val sessionRef = AtomicReference<WebViewSession?>()
        val pageLoadedLatch = CountDownLatch(1)
        val inlineReadyQueue = LinkedBlockingQueue<EngineSessionEvent.InlineDownloadReady>()
        val downloadRequestedQueue = LinkedBlockingQueue<EngineSessionEvent.DownloadRequested>()
        val failedQueue = LinkedBlockingQueue<EngineSessionEvent.DownloadFailed>()
        val eventScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val createdUris = mutableListOf<Uri>()

        val fixtureHtml = """
            <!doctype html>
            <html>
            <head><meta charset="utf-8"><title>UIDAI Encrypted PDF Fixture</title></head>
            <body><h1>e-Aadhaar Download Fixture</h1></body>
            </html>
        """.trimIndent()

        val rootGroup = composeRule.activity.window.decorView as android.view.ViewGroup
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val created = app.browserEngine.createSession(isPrivate = false) as WebViewSession
                sessionRef.set(created)
                eventScope.launch {
                    created.events.collect { ev ->
                        when (ev) {
                            is EngineSessionEvent.PageLoaded -> pageLoadedLatch.countDown()
                            is EngineSessionEvent.InlineDownloadReady -> inlineReadyQueue.offer(ev)
                            is EngineSessionEvent.DownloadRequested -> downloadRequestedQueue.offer(ev)
                            is EngineSessionEvent.DownloadFailed -> failedQueue.offer(ev)
                            else -> Unit
                        }
                    }
                }
                rootGroup.addView(
                    created.webView,
                    android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
                created.webView.loadDataWithBaseURL(
                    "https://myaadhaar.uidai.gov.in/",
                    fixtureHtml,
                    "text/html",
                    "UTF-8",
                    null,
                )
            }

            assertTrue("UIDAI fixture page failed to load", pageLoadedLatch.await(15, TimeUnit.SECONDS))
            // Allow doc_start bridge registration to settle on main looper
            SystemClock.sleep(250L)
            val session = requireNotNull(sessionRef.get())

            // Case 1: Exact myaadhaar.uidai.gov.in pattern — 420 KiB encrypted PDF Blob + a.click() + immediate URL.revokeObjectURL()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                session.webView.evaluateJavascript(
                    """
                    (function() {
                      var hdr = "%PDF-1.7\n1 0 obj<</Filter/Standard/V 4/R 4>>endobj\n";
                      var ftr = "\n%%EOF";
                      var bytes = new Uint8Array(420000);
                      for (var i = 0; i < 420000; i++) {
                        if (i < hdr.length) bytes[i] = hdr.charCodeAt(i);
                        else if (i >= 420000 - ftr.length) bytes[i] = ftr.charCodeAt(i - (420000 - ftr.length));
                        else bytes[i] = (i * 31 + 7) & 0xFF;
                      }
                      var blob = new Blob([bytes], { type: 'application/pdf' });
                      var u = URL.createObjectURL(blob);
                      var a = document.createElement('a');
                      a.href = u;
                      a.download = 'EAadhaar_Sim_2026.pdf';
                      a.click();
                      URL.revokeObjectURL(u);
                    })();
                    """.trimIndent(),
                    null,
                )
            }

            val blobReady = inlineReadyQueue.poll(15, TimeUnit.SECONDS)
            assertNotNull("Expected InlineDownloadReady for revoked 420 KiB blob PDF (failed=${failedQueue.peek()})", blobReady)
            assertEquals("myaadhaar.uidai.gov.in", blobReady!!.originDomain)
            val blobOutcome = BrowserDownloadManager.handleInlineBlobReady(context, blobReady)
            assertTrue("Expected Completed MediaStore save for blob PDF, got $blobOutcome", blobOutcome is BrowserDownloadOutcome.Completed)
            val blobRecord = (blobOutcome as BrowserDownloadOutcome.Completed).record
            val blobContentUri = Uri.parse(blobRecord.url)
            createdUris += blobContentUri
            assertEquals("application/pdf", blobRecord.mimeType)
            assertTrue("Expected EAadhaar_Sim_2026 filename, got ${blobRecord.fileName}", blobRecord.fileName.startsWith("EAadhaar_Sim_2026"))
            val savedBlobBytes = context.contentResolver.openInputStream(blobContentUri)?.use { it.readBytes() }
            assertNotNull("Saved blob PDF content URI must be readable", savedBlobBytes)
            assertArrayEquals("Saved 420 KiB encrypted PDF bytes must match bit-for-bit", expectedBlobPdf, savedBlobBytes)

            // Case 2: Async window.open(pdfBlobUrl, '_blank') without user gesture
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                session.webView.evaluateJavascript(
                    """
                    setTimeout(function() {
                      var bin = atob('$windowOpenB64');
                      var bytes = new Uint8Array(bin.length);
                      for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
                      var blob = new Blob([bytes], { type: 'application/pdf' });
                      var u = URL.createObjectURL(blob);
                      window.open(u, '_blank');
                    }, 20);
                    """.trimIndent(),
                    null,
                )
            }

            val winOpenReady = inlineReadyQueue.poll(15, TimeUnit.SECONDS)
            assertNotNull("Expected InlineDownloadReady for async window.open(pdfBlobUrl)", winOpenReady)
            val winOpenOutcome = BrowserDownloadManager.handleInlineBlobReady(context, winOpenReady!!)
            assertTrue("Expected Completed save for window.open blob PDF, got $winOpenOutcome", winOpenOutcome is BrowserDownloadOutcome.Completed)
            val winOpenRecord = (winOpenOutcome as BrowserDownloadOutcome.Completed).record
            val winOpenUri = Uri.parse(winOpenRecord.url)
            createdUris += winOpenUri
            assertEquals("application/pdf", winOpenRecord.mimeType)
            val savedWinOpenBytes = context.contentResolver.openInputStream(winOpenUri)?.use { it.readBytes() }
            assertArrayEquals(expectedWindowOpenPdf, savedWinOpenBytes)

            // Case 3: data:application/pdf;base64,... download via <a download>
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                session.webView.evaluateJavascript(
                    """
                    (function() {
                      var a = document.createElement('a');
                      a.href = 'data:application/pdf;base64,$dataUriB64';
                      a.download = 'EAadhaar_DataUri.pdf';
                      a.click();
                    })();
                    """.trimIndent(),
                    null,
                )
            }

            val dataReq = downloadRequestedQueue.poll(15, TimeUnit.SECONDS)
            assertNotNull("Expected DownloadRequested for data:application/pdf;base64,... click", dataReq)
            assertTrue(dataReq!!.url.startsWith("data:application/pdf;base64,"))
            val dataOutcome = BrowserDownloadManager.handleDownloadRequest(
                context = context,
                event = dataReq,
                cookieProvider = { session.getCookieHeader(it) },
                isPrivateSession = false,
            )
            assertTrue("Expected Completed save for data: PDF, got $dataOutcome", dataOutcome is BrowserDownloadOutcome.Completed)
            val dataRecord = (dataOutcome as BrowserDownloadOutcome.Completed).record
            val dataUri = Uri.parse(dataRecord.url)
            createdUris += dataUri
            assertEquals("application/pdf", dataRecord.mimeType)
            assertTrue("Expected EAadhaar_DataUri filename, got ${dataRecord.fileName}", dataRecord.fileName.startsWith("EAadhaar_DataUri"))
            val savedDataBytes = context.contentResolver.openInputStream(dataUri)?.use { it.readBytes() }
            assertArrayEquals(expectedDataUriPdf, savedDataBytes)
        } finally {
            eventScope.cancel()
            createdUris.forEach { uri ->
                runCatching { context.contentResolver.delete(uri, null, null) }
            }
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                sessionRef.get()?.let { s ->
                    runCatching { rootGroup.removeView(s.webView) }
                    s.dispose()
                }
            }
        }
    }

    private fun captureEmulatorScreenshot(fileName: String) {
        composeRule.waitForIdle()
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val bitmap = uiAutomation.takeScreenshot() ?: return
        val dir = File(composeRule.activity.getExternalFilesDir(null), "emulator-shots").apply {
            mkdirs()
        }
        val outFile = File(dir, fileName)
        FileOutputStream(outFile).use { stream ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
        }
        assertTrue("Screenshot $fileName was empty", outFile.length() > 2_000L)
    }
}
