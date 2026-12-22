package app.focal

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.XmlResourceParser
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.database.SpaceEntity
import app.focal.design.AppChromeTheme
import app.focal.design.FocalAppIconVariant
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalTheme
import app.focal.feature.reader.GlobalSettingsSheet
import app.focal.feature.reader.SettingsSubPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class FocalAppIconManagerTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun manifest_declaresBrowserActivityAnd6UpgradeSafeLauncherAliasesWithIconsRoundIconsAndShortcuts() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pm = app.packageManager
        val pkg = app.packageName

        // 1. Concrete BrowserActivity handles APP_BROWSER, ACTION_SEND, focal-pair:// — NOT LAUNCHER and NOT http(s) ACTION_VIEW
        val browserName = BrowserActivity::class.java.name
        val browserLauncherMatches = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg),
            PackageManager.MATCH_DISABLED_COMPONENTS,
        )
        assertFalse(
            "Concrete BrowserActivity must not declare CATEGORY_LAUNCHER directly",
            browserLauncherMatches.any { it.activityInfo?.name == browserName },
        )
        assertTrue(
            "BrowserActivity must handle CATEGORY_APP_BROWSER",
            pm.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER).setPackage(pkg),
                PackageManager.MATCH_DEFAULT_ONLY,
            ).any { it.activityInfo?.name == browserName },
        )
        assertTrue(
            "BrowserActivity must handle ACTION_SEND text/plain",
            pm.queryIntentActivities(
                Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(pkg),
                PackageManager.MATCH_DEFAULT_ONLY,
            ).any { it.activityInfo?.name == browserName },
        )
        assertTrue(
            "BrowserActivity must handle focal-pair://v1",
            pm.queryIntentActivities(
                Intent(Intent.ACTION_VIEW, Uri.parse("focal-pair://v1?secret=abc")).setPackage(pkg),
                PackageManager.MATCH_DEFAULT_ONLY,
            ).any { it.activityInfo?.name == browserName },
        )

        // 2. http/https ACTION_VIEW stays strictly on FocalIntentRouterActivity
        val httpMatches = pm.queryIntentActivities(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).setPackage(pkg),
            PackageManager.MATCH_DEFAULT_ONLY,
        ).mapNotNull { it.activityInfo?.name }
        assertEquals(listOf(FocalIntentRouterActivity::class.java.name), httpMatches)

        // 3. Exactly 6 launcher aliases exist, only .MainActivity (Obsidian) enabled by default
        val enabledByDefault = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg),
            0,
        ).mapNotNull { it.activityInfo?.name }
        assertEquals(listOf(FocalAppIconVariant.OBSIDIAN.aliasClassName), enabledByDefault)

        val expectedMipmapByVariant = mapOf(
            FocalAppIconVariant.OBSIDIAN to R.mipmap.ic_launcher,
            FocalAppIconVariant.ALABASTER to R.mipmap.ic_launcher_alabaster,
            FocalAppIconVariant.APERTURE_CORAL to R.mipmap.ic_launcher_aperture_coral,
            FocalAppIconVariant.COBALT_LENS to R.mipmap.ic_launcher_cobalt_lens,
            FocalAppIconVariant.EMERALD_PRISM to R.mipmap.ic_launcher_emerald_prism,
            FocalAppIconVariant.BLUEPRINT to R.mipmap.ic_launcher_blueprint,
        )
        assertEquals(6, FocalAppIconVariant.entries.size)
        for (variant in FocalAppIconVariant.entries) {
            val info = pm.getActivityInfo(
                ComponentName(pkg, variant.aliasClassName),
                PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.GET_META_DATA,
            )
            assertEquals(
                "Alias ${variant.aliasClassName} must target BrowserActivity",
                browserName,
                info.targetActivity,
            )
            assertEquals(
                "Default enabled state for ${variant.aliasClassName}",
                variant == FocalAppIconVariant.OBSIDIAN,
                info.enabled,
            )
            val expectedIconRes = expectedMipmapByVariant.getValue(variant)
            assertEquals(
                "Alias ${variant.aliasClassName} android:icon must match variant mipmap",
                expectedIconRes,
                info.icon,
            )
            if (variant != FocalAppIconVariant.OBSIDIAN) {
                assertNotEquals(R.mipmap.ic_launcher, info.icon)
            }
            val shortcutsRes = info.metaData?.getInt("android.app.shortcuts", 0) ?: 0
            assertEquals(
                "Alias ${variant.aliasClassName} must carry @xml/shortcuts metadata",
                R.xml.shortcuts,
                shortcutsRes,
            )
        }

        // 4. shortcuts.xml targets concrete app.focal.BrowserActivity
        val targetClasses = mutableListOf<String>()
        val parser = app.resources.getXml(R.xml.shortcuts)
        try {
            var event = parser.eventType
            while (event != XmlResourceParser.END_DOCUMENT) {
                if (event == XmlResourceParser.START_TAG && parser.name == "intent") {
                    val targetClass = parser.getAttributeValue(
                        "http://schemas.android.com/apk/res/android",
                        "targetClass",
                    )
                    if (targetClass != null) targetClasses.add(targetClass)
                }
                event = parser.next()
            }
        } finally {
            parser.close()
        }
        assertEquals(listOf(browserName, browserName), targetClasses)
    }

    @Test
    fun applyVariant_enablesTargetFirstWithDontKillApp_andLeavesExactlyOneAliasEnabledAcrossAllTransitions() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pkg = app.packageName

        // 1. Verify strict enable-before-disable ordering and DONT_KILL_APP flag
        data class Call(val className: String, val state: Int, val flags: Int)
        val recorded = mutableListOf<Call>()
        val ok = FocalAppIconManager.applyVariantInternal(
            packageName = pkg,
            target = FocalAppIconVariant.BLUEPRINT,
            writer = { component, state, flags ->
                recorded += Call(component.className, state, flags)
            },
        )
        assertTrue(ok)
        assertEquals(6, recorded.size)
        assertEquals(FocalAppIconVariant.BLUEPRINT.aliasClassName, recorded[0].className)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, recorded[0].state)
        assertEquals(PackageManager.DONT_KILL_APP, recorded[0].flags)
        for (i in 1 until 6) {
            assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, recorded[i].state)
            assertEquals(PackageManager.DONT_KILL_APP, recorded[i].flags)
        }

        // 2. Apply across real Robolectric PackageManager through every alternate and back to OBSIDIAN
        assertEquals(FocalAppIconVariant.OBSIDIAN, FocalAppIconManager.getActiveVariant(app))
        val sequence = listOf(
            FocalAppIconVariant.ALABASTER,
            FocalAppIconVariant.APERTURE_CORAL,
            FocalAppIconVariant.COBALT_LENS,
            FocalAppIconVariant.EMERALD_PRISM,
            FocalAppIconVariant.BLUEPRINT,
            FocalAppIconVariant.OBSIDIAN,
        )
        for (target in sequence) {
            assertTrue(FocalAppIconManager.applyVariant(app, target))
            assertEquals(target, FocalAppIconManager.getActiveVariant(app))
            val enabledAliases = FocalAppIconVariant.entries.filter { variant ->
                app.packageManager.getComponentEnabledSetting(
                    ComponentName(pkg, variant.aliasClassName),
                ) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            }
            assertEquals(listOf(target), enabledAliases)
        }
    }

    @Test
    fun appearanceSubPage_rendersAll6AppIconsAndInvokesSelectionCallback() {
        val selectedLog = mutableListOf<FocalAppIconVariant>()
        val now = System.currentTimeMillis()
        val spaces = listOf(
            SpaceEntity("personal", "Personal", "#F4725E", 0, now, autoTidyEnabled = true),
            SpaceEntity("work", "Work", "#94A3B8", 1, now, autoTidyEnabled = true),
        )

        composeRule.setContent {
            var activeIcon by remember { mutableStateOf(FocalAppIconVariant.OBSIDIAN) }
            FocalTheme(darkGlass = true, isPrivateAperture = false) {
                GlobalSettingsSheet(
                    settings = FocalBrowserSettings(),
                    appTheme = AppChromeTheme.DARK,
                    currentVersionName = "0.3.1",
                    spaces = spaces,
                    initialSubPage = SettingsSubPage.Appearance,
                    activeAppIcon = activeIcon,
                    onSelectAppIcon = { next ->
                        selectedLog += next
                        activeIcon = next
                    },
                    onUpdateSettings = {},
                    onUpdateAppTheme = {},
                    onClearBrowsingData = {},
                    onCheckForUpdates = {},
                    onInstallUpdate = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("App Icon").performScrollTo().assertIsDisplayed()
        for (variant in FocalAppIconVariant.entries) {
            composeRule.onNodeWithTag("settings_app_icon_${variant.id}")
                .performScrollTo()
                .assertIsDisplayed()
        }
        composeRule.onNodeWithTag("settings_app_icon_obsidian").performScrollTo().assertIsSelected()
        composeRule.onNodeWithTag("settings_app_icon_selected_obsidian", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("settings_app_icon_note").performScrollTo().assertIsDisplayed()

        // Tap Blueprint and verify callback, selectable semantics, & active checkmark badge update
        composeRule.onNodeWithTag("settings_app_icon_blueprint").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(FocalAppIconVariant.BLUEPRINT), selectedLog)
        composeRule.onNodeWithTag("settings_app_icon_blueprint").performScrollTo().assertIsSelected()
        composeRule.onNodeWithTag("settings_app_icon_obsidian").performScrollTo().assertIsNotSelected()
        composeRule.onNodeWithTag("settings_app_icon_selected_blueprint", useUnmergedTree = true).assertIsDisplayed()
    }
}
