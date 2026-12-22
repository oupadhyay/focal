package app.focal

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.design.FocalTheme
import app.focal.design.TabSwitcherViewMode
import app.focal.feature.tabs.TabSwitcherSheet
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Robolectric + Native Skia Compose UI tests covering M5 Tab Switcher Views (`Stack` / `Grid` / `List`)
 * and Concept 2 animated single-row header (`Tap toggles immediately & flashes label`).
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class TabSwitcherViewsAndConcept2HeaderTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun concept2Header_cyclesViewsFlashesLabelsMutuallyExclusivelyAndOmitsSubrowWhenEmpty() {
        val now = 1_763_400_000_000L
        var latestViewMode = TabSwitcherViewMode.STACK
        val tidyEvents = mutableListOf<Pair<String, Boolean>>()
        val initialSpaces = persistentListOf(
            SpaceEntity("personal", "Personal", "#F4725E", 0, now, autoTidyEnabled = true),
            SpaceEntity("work", "Work", "#94A3B8", 1, now, autoTidyEnabled = true),
        )
        val tabs = persistentListOf(
            TabMetadataEntity(
                id = "t1",
                spaceId = "personal",
                url = "https://github.com/oupadhyay/focal",
                domain = "github.com",
                title = "Focal Browser",
                lastActiveEpochMs = now,
                createdAtEpochMs = now,
            ),
            TabMetadataEntity(
                id = "t2",
                spaceId = "personal",
                url = "https://en.wikipedia.org/wiki/Optics",
                domain = "en.wikipedia.org",
                title = "Optics — Wikipedia",
                lastActiveEpochMs = now - 10_000L,
                createdAtEpochMs = now - 10_000L,
            ),
        )

        composeRule.setContent {
            var viewMode by remember { mutableStateOf(TabSwitcherViewMode.STACK) }
            var spaces by remember { mutableStateOf<ImmutableList<SpaceEntity>>(initialSpaces) }
            var activeSpaceId by remember { mutableStateOf("personal") }
            FocalTheme(darkGlass = true) {
                TabSwitcherSheet(
                    activeTabs = tabs,
                    archivedTabs = persistentListOf(),
                    selectedTabId = "t1",
                    spaces = spaces,
                    activeSpaceId = activeSpaceId,
                    tabCountBySpace = persistentMapOf("personal" to 2),
                    nowEpochMs = now,
                    viewMode = viewMode,
                    onChangeViewMode = { next ->
                        viewMode = next
                        latestViewMode = next
                    },
                    onSelectSpace = { activeSpaceId = it },
                    onToggleSpaceAutoTidy = { spaceId, enabled ->
                        tidyEvents += spaceId to enabled
                        spaces = spaces.map { if (it.id == spaceId) it.copy(autoTidyEnabled = enabled) else it }.toImmutableList()
                    },
                    onSelectTab = {},
                    onCloseTab = {},
                    onRestoreArchivedTab = {},
                    onNewSearch = {},
                    onDone = {},
                )
            }
        }

        composeRule.waitForIdle()
        // Zero-height contextual sub-row omitted when both Tidied and Devices are empty
        composeRule.onNodeWithTag("tab_switcher_contextual_subrow").assertDoesNotExist()
        // Both header pills start collapsed (icon-only, no static label)
        composeRule.onNodeWithTag("tab_switcher_view_mode_toggle").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_switcher_auto_tidy_toggle").assertIsDisplayed()
        composeRule.onNodeWithText("Auto-tidy on").assertDoesNotExist()
        composeRule.onNodeWithText("Auto-tidy off").assertDoesNotExist()
        composeRule.onNodeWithText("View").assertDoesNotExist()

        // Tap [View] -> toggles immediately to Grid and flashes "Grid" (never literal "View")
        composeRule.onNodeWithTag("tab_switcher_view_mode_toggle").performClick()
        composeRule.waitForIdle()
        assertEquals(TabSwitcherViewMode.GRID, latestViewMode)
        composeRule.onNodeWithText("Grid").assertIsDisplayed()
        composeRule.onNodeWithText("View").assertDoesNotExist()
        composeRule.onNodeWithTag("tab_switcher_grid_view").assertIsDisplayed()

        // Tapping [Auto-tidy] while [View] is expanded collapses "Grid" immediately & flashes "Auto-tidy off"
        composeRule.onNodeWithTag("tab_switcher_auto_tidy_toggle").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("personal" to false), tidyEvents)
        composeRule.onNodeWithText("Auto-tidy off").assertIsDisplayed()
        composeRule.onNodeWithText("Grid").assertDoesNotExist()

        // Auto-collapses cleanly after ~1.8s flash timer
        composeRule.mainClock.advanceTimeBy(2_100L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Auto-tidy off").assertDoesNotExist()

        // Tap [View] -> List -> Stack cycle
        composeRule.onNodeWithTag("tab_switcher_view_mode_toggle").performClick()
        composeRule.waitForIdle()
        assertEquals(TabSwitcherViewMode.LIST, latestViewMode)
        composeRule.onNodeWithText("List").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_switcher_list_view").assertIsDisplayed()

        composeRule.onNodeWithTag("tab_switcher_view_mode_toggle").performClick()
        composeRule.waitForIdle()
        assertEquals(TabSwitcherViewMode.STACK, latestViewMode)
        composeRule.onNodeWithText("Stack").assertIsDisplayed()
        composeRule.onNodeWithTag("front_tab_card").assertIsDisplayed()

        // Switching Space immediately collapses any expanded pill
        composeRule.onNodeWithText("Work").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Stack").assertDoesNotExist()
    }

    @Test
    fun privateApertureHeader_hidesAutoTidyAndExpandsTwoTapCloseAllWithAutoRevert() {
        val now = 1_763_400_000_000L
        var closeAllCount = 0
        val privateTabs = persistentListOf(
            TabMetadataEntity(
                id = "priv-1",
                spaceId = "personal",
                url = "https://private.example/a",
                domain = "private.example",
                title = "Private Page",
                lastActiveEpochMs = now,
                createdAtEpochMs = now,
            ),
        )

        composeRule.setContent {
            var mode by remember { mutableStateOf(TabSwitcherViewMode.STACK) }
            FocalTheme(darkGlass = true, isPrivateAperture = true) {
                TabSwitcherSheet(
                    activeTabs = persistentListOf(),
                    archivedTabs = persistentListOf(),
                    selectedTabId = "priv-1",
                    spaces = persistentListOf(SpaceEntity("personal", "Personal", "#F4725E", 0, now)),
                    activeSpaceId = "personal",
                    isPrivateAperture = true,
                    privateTabs = privateTabs,
                    viewMode = mode,
                    onChangeViewMode = { mode = it },
                    onToggleSpaceAutoTidy = { _, _ -> },
                    onSelectTab = {},
                    onCloseTab = {},
                    onCloseAllPrivateTabs = { closeAllCount++ },
                    onRestoreArchivedTab = {},
                    onNewSearch = {},
                    onDone = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tab_switcher_auto_tidy_toggle").assertDoesNotExist()
        composeRule.onNodeWithTag("tab_switcher_view_mode_toggle").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_switcher_private_close_all").assertIsDisplayed()
        composeRule.onNodeWithText("Confirm Close All").assertDoesNotExist()

        // First tap expands to "Confirm Close All" without closing yet
        composeRule.onNodeWithTag("tab_switcher_private_close_all").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Confirm Close All").assertIsDisplayed()
        assertEquals(0, closeAllCount)

        // Auto-reverts after 3s without closing
        composeRule.mainClock.advanceTimeBy(3_200L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Confirm Close All").assertDoesNotExist()
        assertEquals(0, closeAllCount)

        // Two-tap confirm invokes onCloseAllPrivateTabs
        composeRule.onNodeWithTag("tab_switcher_private_close_all").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Confirm Close All").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_switcher_private_close_all").performClick()
        composeRule.waitForIdle()
        assertEquals(1, closeAllCount)
    }

    @Test
    fun gridAndListViews_supportSelectCloseSwipeCloseAndDragToSpace() {
        val now = 1_763_400_000_000L
        val selectedIds = mutableListOf<String>()
        val closedIds = mutableListOf<String>()
        val movedEvents = mutableListOf<Pair<String, String>>()
        val spaces = persistentListOf(
            SpaceEntity("personal", "Personal", "#F4725E", 0, now, autoTidyEnabled = true),
            SpaceEntity("work", "Work", "#94A3B8", 1, now, autoTidyEnabled = true),
        )
        val initialTabs = listOf(
            TabMetadataEntity("g1", "personal", "https://one.example", "one.example", "One", now, now),
            TabMetadataEntity("g2", "personal", "https://two.example", "two.example", "Two", now - 1_000L, now - 1_000L),
            TabMetadataEntity("g3", "personal", "https://three.example", "three.example", "Three", now - 2_000L, now - 2_000L),
        )

        composeRule.setContent {
            var mode by remember { mutableStateOf(TabSwitcherViewMode.GRID) }
            var tabs by remember { mutableStateOf(initialTabs.toImmutableList()) }
            FocalTheme(darkGlass = true) {
                TabSwitcherSheet(
                    activeTabs = tabs,
                    archivedTabs = persistentListOf(),
                    selectedTabId = "g1",
                    spaces = spaces,
                    activeSpaceId = "personal",
                    tabCountBySpace = persistentMapOf("personal" to tabs.size, "work" to 0),
                    nowEpochMs = now,
                    viewMode = mode,
                    onChangeViewMode = { mode = it },
                    onSelectTab = { selectedIds += it },
                    onCloseTab = { id ->
                        closedIds += id
                        tabs = tabs.filterNot { it.id == id }.toImmutableList()
                    },
                    onMoveTabToSpace = { id, targetSpaceId ->
                        movedEvents += id to targetSpaceId
                    },
                    onRestoreArchivedTab = {},
                    onNewSearch = {},
                    onDone = {},
                )
            }
        }

        composeRule.waitForIdle()
        // Grid view: selection semantics, tap-to-select, and × close
        composeRule.onNodeWithTag("tab_switcher_grid_view").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_grid_card_g1").assertIsSelected()
        composeRule.onNodeWithTag("tab_grid_card_g2").assertIsNotSelected()
        composeRule.onNodeWithTag("tab_grid_card_g2").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("g2"), selectedIds)

        composeRule.onNodeWithTag("tab_grid_close_g3").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("g3"), closedIds)
        composeRule.onNodeWithTag("tab_grid_card_g3").assertDoesNotExist()

        // Switch to List view: selection semantics, swipe-to-close, and long-press drag-to-Space
        composeRule.onNodeWithTag("tab_switcher_view_mode_toggle").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tab_switcher_list_view").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_list_row_g1").assertIsSelected()
        composeRule.onNodeWithTag("tab_list_row_g2").assertIsNotSelected()

        // Horizontal swipe-to-close on List row g2
        composeRule.onNodeWithTag("tab_list_row_g2").performTouchInput {
            swipeRight(startX = centerX - 40f, endX = right + 120f, durationMillis = 120L)
        }
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()
        assertTrue("Expected horizontal swipe on List row g2 to close g2, got $closedIds", "g2" in closedIds)

        // Long-press drag-to-Space on List row g1 onto "Work" chip
        val workBounds = composeRule.onNodeWithText("Work").fetchSemanticsNode().boundsInRoot
        val rowBounds = composeRule.onNodeWithTag("tab_list_row_g1").fetchSemanticsNode().boundsInRoot
        val deltaToWork = Offset(
            x = workBounds.center.x - rowBounds.center.x,
            y = workBounds.center.y - rowBounds.center.y,
        )
        composeRule.onNodeWithTag("tab_list_row_g1").performTouchInput {
            down(center)
            advanceEventTime(320L)
            moveBy(deltaToWork, delayMillis = 80L)
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("g1" to "work"), movedEvents)
        composeRule.onNodeWithText("Moved to Work").assertIsDisplayed()
    }
}
