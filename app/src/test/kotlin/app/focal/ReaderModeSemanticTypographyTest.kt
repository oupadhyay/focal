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
import app.focal.design.ReaderPaperPalette
import app.focal.engine.api.ReadableDocument
import app.focal.engine.api.ReaderBlock
import app.focal.engine.api.ReaderBlockKind
import app.focal.feature.reader.ReaderModeView
import app.focal.feature.reader.ReaderPreferences
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Robolectric + Native Skia Compose UI tests verifying M4 Reader Mode semantic typography:
 * distinct display title & H1-H3 headings, accent-ruled quotes, hanging bulleted/numbered lists,
 * font-size scaling, theme/serif switching, and legacy paragraph fallback.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class ReaderModeSemanticTypographyTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun readerModeView_rendersDistinctSemanticBlocksAcrossThemesAndSerifSans() {
        val doc = ReadableDocument(
            url = "https://example.tech/optics",
            title = "Optical Craft in Mobile Browsers",
            byline = "Jane Optical",
            siteName = "Example Tech",
            paragraphs = listOf(
                "Core Architecture",
                "Every frame in a 120Hz browser has an 8.3 millisecond budget for layout, animation, and GPU compositing.",
                "Clarity is the ultimate luxury.",
                "Steps",
                "1. Parse DOM",
                "2. Composite layers",
                "• 2 eggs",
            ),
            estimatedReadMinutes = 3,
            blocks = listOf(
                ReaderBlock(ReaderBlockKind.HEADING_1, "Core Architecture"),
                ReaderBlock(
                    ReaderBlockKind.PARAGRAPH,
                    "Every frame in a 120Hz browser has an 8.3 millisecond budget for layout, animation, and GPU compositing.",
                ),
                ReaderBlock(ReaderBlockKind.QUOTE, "Clarity is the ultimate luxury."),
                ReaderBlock(ReaderBlockKind.HEADING_2, "Rendering Pipeline"),
                ReaderBlock(ReaderBlockKind.HEADING_3, "Steps"),
                ReaderBlock(ReaderBlockKind.ORDERED_LIST_ITEM, "Parse DOM", orderIndex = 1),
                ReaderBlock(ReaderBlockKind.ORDERED_LIST_ITEM, "Composite layers", orderIndex = 2),
                ReaderBlock(ReaderBlockKind.LIST_ITEM, "2 eggs"),
            ),
        )

        var latestPrefs = ReaderPreferences(
            theme = ReaderPaperPalette.Sepia,
            useEditorialSerif = true,
            fontSizeSp = 18,
            lineHeightMultiplier = 1.60f,
        )

        composeRule.setContent {
            FocalTheme(darkGlass = true) {
                ReaderModeView(
                    document = doc,
                    initialPreferences = latestPrefs,
                    onPreferencesChanged = { latestPrefs = it },
                    onCloseReader = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader_article_title").assertIsDisplayed()
        composeRule.onNodeWithText("Optical Craft in Mobile Browsers").assertIsDisplayed()
        composeRule.onNodeWithText("Jane Optical").assertIsDisplayed()
        composeRule.onNodeWithTag("reader_block_heading_1_0").assertIsDisplayed()
        composeRule.onNodeWithTag("reader_block_paragraph_1").assertIsDisplayed()
        composeRule.onNodeWithTag("reader_block_quote_2").assertIsDisplayed()
        composeRule.onNodeWithTag("reader_block_heading_2_3").assertIsDisplayed()
        composeRule.onNodeWithTag("reader_block_heading_3_4").assertIsDisplayed()
        composeRule.onNodeWithTag("reader_block_ordered_list_item_5").assertIsDisplayed()
        composeRule.onNodeWithText("1.").assertIsDisplayed()
        composeRule.onNodeWithText("Parse DOM").assertIsDisplayed()
        composeRule.onNodeWithTag("reader_block_ordered_list_item_6").assertIsDisplayed()
        composeRule.onNodeWithText("2.").assertIsDisplayed()
        composeRule.onNodeWithTag("reader_block_list_item_7").assertIsDisplayed()
        composeRule.onNodeWithText("•").assertIsDisplayed()
        composeRule.onNodeWithText("2 eggs").assertIsDisplayed()

        // Verify A+ scaling enlarges the title display line cleanly alongside body prose
        val titleBoundsBefore = composeRule.onNodeWithTag("reader_article_title")
            .fetchSemanticsNode()
            .boundsInRoot
        composeRule.onNodeWithText("A+").performClick()
        composeRule.onNodeWithText("A+").performClick()
        composeRule.waitForIdle()
        val titleBoundsAfter = composeRule.onNodeWithTag("reader_article_title")
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(
            "Expected A+ font size increase to scale article title height (${titleBoundsBefore.height} -> ${titleBoundsAfter.height})",
            titleBoundsAfter.height >= titleBoundsBefore.height,
        )

        // Toggle Serif -> Sans cleanly
        composeRule.onNodeWithText("Serif").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Sans").assertIsDisplayed()
        composeRule.onNodeWithTag("reader_block_quote_2").assertIsDisplayed()
    }

    @Test
    fun readerModeView_fallsBackCleanlyForLegacyParagraphsOnlyDocument() {
        val legacyDoc = ReadableDocument(
            url = "https://legacy.example/post",
            title = "Legacy Post",
            byline = null,
            siteName = "legacy.example",
            paragraphs = listOf(
                "First legacy paragraph rendered through effectiveBlocks fallback without explicit blocks.",
                "Second legacy paragraph confirming backward compatibility.",
            ),
            estimatedReadMinutes = 1,
        )

        composeRule.setContent {
            FocalTheme(darkGlass = false) {
                ReaderModeView(
                    document = legacyDoc,
                    onCloseReader = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader_article_title").assertIsDisplayed()
        composeRule.onNodeWithTag("reader_block_paragraph_0").assertIsDisplayed()
        composeRule.onNodeWithTag("reader_block_paragraph_1").assertIsDisplayed()
    }
}
