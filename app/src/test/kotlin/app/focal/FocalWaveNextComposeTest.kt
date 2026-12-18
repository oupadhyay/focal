package app.focal

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.database.DownloadRecordEntity
import app.focal.database.DownloadRecordStatus
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.design.AppChromeTheme
import app.focal.design.FocalBrowserSettings
import app.focal.design.FocalTheme
import app.focal.engine.api.OriginOverrides
import app.focal.feature.reader.AdblockFilterListUiItem
import app.focal.feature.reader.AdblockFiltersUiState
import app.focal.feature.reader.GlobalSettingsSheet
import app.focal.feature.reader.PageMenuAndSiteOverridesSheet
import app.focal.feature.reader.PasskeyStatusUiInfo
import app.focal.feature.reader.SettingsSubPage
import app.focal.feature.spaces.DownloadsSheet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Compose UI verification tests covering Focal's Daily-Driver, Phase-2 Perf, and Tech-Debt UI:
 * - Live `DownloadsSheet` progress, Cancel, and Retry actions
 * - `PageMenuAndSiteOverridesSheet` Save as PDF / Print and Full-Page Screenshot actions
 * - `GlobalSettingsSheet` Spaces Manager CRUD, Adblock Filter Lists, and Passkeys Diagnostics
 * - `FocalAdaptiveSidebar` tablet/foldable Space & Tab navigation + collapse toggle
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class FocalWaveNextComposeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun downloadsSheet_displaysLiveProgressCancelAndFailedRetryActions() {
        var cancelledId: String? = null
        var retriedId: String? = null
        val now = System.currentTimeMillis()
        val runningRecord = DownloadRecordEntity(
            id = "dl-running",
            url = "https://releases.example.com/focal.apk",
            fileName = "focal-v0.1.90.apk",
            mimeType = "application/vnd.android.package-archive",
            originDomain = "releases.example.com",
            downloadManagerId = 42L,
            createdAtEpochMs = now,
            status = DownloadRecordStatus.RUNNING,
            bytesDownloaded = 5L * 1024L * 1024L,
            totalBytes = 10L * 1024L * 1024L,
        )
        val failedRecord = DownloadRecordEntity(
            id = "dl-failed",
            url = "https://cdn.example.com/report.pdf",
            fileName = "quarterly-report.pdf",
            mimeType = "application/pdf",
            originDomain = "cdn.example.com",
            downloadManagerId = 43L,
            createdAtEpochMs = now - 60_000L,
            status = DownloadRecordStatus.FAILED,
            failureReason = "Not enough storage space",
        )

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                DownloadsSheet(
                    downloads = persistentListOf(runningRecord, failedRecord),
                    onOpenDownload = {},
                    onShareDownload = {},
                    onDeleteDownload = {},
                    onClearAll = {},
                    onDismiss = {},
                    onCancelDownload = { cancelledId = it.id },
                    onRetryDownload = { retriedId = it.id },
                )
            }
        }

        composeRule.onNodeWithText("focal-v0.1.90.apk").assertIsDisplayed()
        composeRule.onNodeWithText("50%", substring = true).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Cancel focal-v0.1.90.apk").performClick()
        assertEquals("dl-running", cancelledId)

        composeRule.onNodeWithText("quarterly-report.pdf").assertIsDisplayed()
        composeRule.onNodeWithText("Not enough storage space", substring = true).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Retry quarterly-report.pdf").performClick()
        assertEquals("dl-failed", retriedId)
    }

    @Test
    fun pageMenu_exposesSaveAsPdfAndFullPageScreenshotActions() {
        var printCount = 0
        var screenshotCount = 0

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                PageMenuAndSiteOverridesSheet(
                    domain = "developer.android.com",
                    fullUrl = "https://developer.android.com/guide",
                    canGoBack = true,
                    canGoForward = false,
                    blockedCountInTab = 3L,
                    overrides = OriginOverrides(origin = "developer.android.com"),
                    onGoBack = {},
                    onGoForward = {},
                    onReload = {},
                    onCopyCleanLink = {},
                    onShareCleanLink = {},
                    onSaveBookmark = {},
                    onOpenReaderMode = {},
                    onPrintOrSavePdf = { printCount += 1 },
                    onCaptureFullPageScreenshot = { screenshotCount += 1 },
                    onUpdateSiteOverrides = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithTag("page_menu_print_pdf_row").performScrollTo().assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("page_menu_full_screenshot_row").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, printCount)
        assertEquals(1, screenshotCount)
    }

    @Test
    fun globalSettings_spacesManagerSubPage_createsReordersAndDeletesSpaces() {
        var createdTriple: Triple<String, String, Boolean>? = null
        var reorderedIds: List<String>? = null
        var deletedId: String? = null
        val now = System.currentTimeMillis()
        val initialSpaces = listOf(
            SpaceEntity("personal", "Personal", "#F4725E", sortOrder = 0, updatedAtEpochMs = now),
            SpaceEntity("work", "Work", "#94A3B8", sortOrder = 1, updatedAtEpochMs = now),
        )

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                GlobalSettingsSheet(
                    settings = FocalBrowserSettings(),
                    appTheme = AppChromeTheme.DARK,
                    currentVersionName = "0.1.90",
                    spaces = initialSpaces,
                    initialSubPage = SettingsSubPage.SpacesManager,
                    onUpdateSettings = {},
                    onUpdateAppTheme = {},
                    onCreateSpace = { name, hex, tidy -> createdTriple = Triple(name, hex, tidy) },
                    onUpdateSpace = { _, _, _, _ -> },
                    onReorderSpaces = { reorderedIds = it },
                    onDeleteSpace = { deletedId = it },
                    onClearBrowsingData = {},
                    onCheckForUpdates = {},
                    onInstallUpdate = {},
                    onDismiss = {},
                )
            }
        }

        // Reorder Work up above Personal
        composeRule.onNodeWithTag("spaces_manager_move_up_work").performClick()
        assertEquals(listOf("work", "personal"), reorderedIds)

        // Create a new Space with name & swatch
        composeRule.onNodeWithTag("spaces_manager_name_input").performScrollTo().performTextInput("Research")
        composeRule.onNodeWithTag("spaces_manager_swatch_cobalt").performScrollTo().performClick()
        composeRule.onNodeWithTag("spaces_manager_submit").performScrollTo().performClick()
        assertEquals(Triple("Research", "#60A5FA", true), createdTriple)

        // Delete Work via inline confirmation
        composeRule.onNodeWithTag("spaces_manager_delete_work").performScrollTo().performClick()
        composeRule.onNodeWithTag("spaces_manager_confirm_delete_work").performScrollTo().performClick()
        assertEquals("work", deletedId)
    }

    @Test
    fun globalSettings_adblockFiltersAndPasskeysDiagnostics_wireAllActions() {
        var updatedSettings = FocalBrowserSettings(deAmpEnabled = true, passkeysEnabled = true)
        var addedCustom: Pair<String, String>? = null
        var refreshedCount = 0
        var openedPasskeySettings = 0

        val filtersState = AdblockFiltersUiState(
            lists = listOf(
                AdblockFilterListUiItem(
                    id = "easylist",
                    name = "EasyList",
                    url = "https://easylist.to/easylist/easylist.txt",
                    isBuiltIn = true,
                    enabled = true,
                    ruleCount = 42_000,
                    lastUpdatedEpochMs = System.currentTimeMillis(),
                ),
            ),
            totalActiveRules = 42_000,
        )

        composeRule.setContent {
            var subPage by remember { mutableStateOf(SettingsSubPage.PrivacyAndSecurity) }
            var settings by remember { mutableStateOf(updatedSettings) }
            FocalTheme(darkGlass = true) {
                GlobalSettingsSheet(
                    settings = settings,
                    appTheme = AppChromeTheme.DARK,
                    currentVersionName = "0.1.90",
                    adblockFiltersState = filtersState,
                    passkeyStatus = PasskeyStatusUiInfo(
                        summaryLabel = "Ready",
                        detailLabel = "Android 14+ Credential Manager & WebView WebAuthn active",
                    ),
                    currentSubPage = subPage,
                    onSubPageChange = { subPage = it },
                    onUpdateSettings = {
                        settings = it
                        updatedSettings = it
                    },
                    onUpdateAppTheme = {},
                    onToggleFilterList = { _, _ -> },
                    onAddCustomFilterList = { name, url -> addedCustom = name to url },
                    onRemoveCustomFilterList = {},
                    onRefreshFilterLists = { refreshedCount += 1 },
                    onOpenPasskeySystemSettings = { openedPasskeySettings += 1 },
                    onClearBrowsingData = {},
                    onCheckForUpdates = {},
                    onInstallUpdate = {},
                    onDismiss = {},
                )
            }
        }

        // Verify HTTPS-First toggle updates settings (defaults to true)
        assertTrue(updatedSettings.httpsFirstEnabled)
        composeRule.onNodeWithTag("settings_https_first_toggle").scrollToIfOverflowing().performClick()
        assertFalse(updatedSettings.httpsFirstEnabled)

        // Verify Passkeys diagnostics & system settings launcher on Privacy & Security subpage
        composeRule.onNodeWithText("WebAuthn Status · Ready").scrollToIfOverflowing().assertIsDisplayed()
        composeRule.onNodeWithText("Passwords & Passkeys Settings").scrollToIfOverflowing().assertIsDisplayed().performClick()
        assertEquals(1, openedPasskeySettings)

        // Navigate into Adblock Filter Lists subpage
        composeRule.onNodeWithTag("settings_row_adblock_filters").scrollToIfOverflowing().performClick()
        composeRule.onNodeWithText("EasyList").assertIsDisplayed()
        composeRule.onNodeWithTag("adblock_refresh_lists_button").performClick()
        assertEquals(1, refreshedCount)

        composeRule.onNodeWithTag("adblock_custom_url_input")
            .scrollToIfOverflowing()
            .performTextInput("https://filters.example.org/custom.txt")
        composeRule.onNodeWithTag("adblock_add_custom_url_button").scrollToIfOverflowing().performClick()
        assertEquals("" to "https://filters.example.org/custom.txt", addedCustom)

        composeRule.onNodeWithTag("settings_deamp_toggle").scrollToIfOverflowing().performClick()
        assertFalse(updatedSettings.deAmpEnabled)

        composeRule.onNodeWithTag("settings_auto_update_filters_toggle").scrollToIfOverflowing().performClick()
        assertFalse(updatedSettings.autoUpdateFilterListsEnabled)
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.scrollToIfOverflowing():
        androidx.compose.ui.test.SemanticsNodeInteraction {
        runCatching { performScrollTo() }
        return this
    }

    @Test
    fun adaptiveSidebar_switchesSpacesTabsAndTogglesCollapsedRail() {
        var selectedSpace = "personal"
        var selectedTab: String? = "tab-1"
        var closedTab: String? = null
        var managedSpaces = false
        val now = System.currentTimeMillis()
        val spaces = persistentListOf(
            SpaceEntity("personal", "Personal", "#F4725E", sortOrder = 0, updatedAtEpochMs = now),
            SpaceEntity("work", "Work", "#94A3B8", sortOrder = 1, updatedAtEpochMs = now),
        )
        val tabs = persistentListOf(
            TabMetadataEntity(
                id = "tab-1",
                spaceId = "personal",
                url = "https://kotlinlang.org",
                domain = "kotlinlang.org",
                title = "Kotlin Docs",
                lastActiveEpochMs = now,
                createdAtEpochMs = now,
            ),
            TabMetadataEntity(
                id = "tab-2",
                spaceId = "personal",
                url = "https://developer.android.com",
                domain = "developer.android.com",
                title = "Android Developers",
                lastActiveEpochMs = now - 10_000L,
                createdAtEpochMs = now - 10_000L,
            ),
        )

        composeRule.setContent {
            var collapsed by remember { mutableStateOf(false) }
            FocalTheme(darkGlass = true) {
                FocalAdaptiveSidebar(
                    spaces = spaces,
                    activeSpaceId = selectedSpace,
                    tabCountBySpace = persistentMapOf("personal" to 2, "work" to 0),
                    displayedTabs = tabs,
                    selectedTabId = selectedTab,
                    isPrivateAperture = false,
                    privateTabCount = 0,
                    collapsed = collapsed,
                    expandedWidthDp = 264.dp,
                    onToggleCollapsed = { collapsed = !collapsed },
                    onOpenSearch = {},
                    onNewTab = {},
                    onSelectSpace = { selectedSpace = it },
                    onSelectPrivate = {},
                    onManageSpaces = { managedSpaces = true },
                    onSelectTab = { selectedTab = it },
                    onCloseTab = { closedTab = it },
                    onOpenBookmarks = {},
                    onOpenHistory = {},
                    onOpenDownloads = {},
                    onOpenSettings = {},
                )
            }
        }

        composeRule.onNodeWithTag("focal_adaptive_sidebar").assertIsDisplayed()
        composeRule.onNodeWithTag("adaptive_sidebar_space_work").performClick()
        assertEquals("work", selectedSpace)

        composeRule.onNodeWithTag("adaptive_sidebar_tab_tab-2").performClick()
        assertEquals("tab-2", selectedTab)

        composeRule.onNodeWithContentDescription("Close Android Developers").performClick()
        assertEquals("tab-2", closedTab)

        composeRule.onNodeWithTag("adaptive_sidebar_manage_spaces").performClick()
        assertTrue(managedSpaces)

        // Collapse to compact rail and expand again
        composeRule.onNodeWithTag("adaptive_sidebar_toggle").performClick()
        composeRule.onNodeWithContentDescription("Expand sidebar").assertIsDisplayed().performClick()
        composeRule.onNodeWithContentDescription("Collapse sidebar").assertIsDisplayed()
    }
}
