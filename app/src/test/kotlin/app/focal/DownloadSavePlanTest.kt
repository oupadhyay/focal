package app.focal

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.design.FocalTheme
import app.focal.engine.api.EngineSessionEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class DownloadSavePlanTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun rename(original: String, typed: String) = DownloadNaming.withBase(DownloadNaming.split(original), typed)

    private fun ai(original: String, answer: String) = DownloadNaming.fromAiAnswer(DownloadNaming.split(original), answer)

    @Test
    fun aiAnswer_dropsTheColonOfATitle() {
        assertEquals("Lecture 12 Graphs and Networks.pdf", ai("lecture12.pdf", "Lecture 12: Graphs and Networks"))
    }

    @Test
    fun aRenameNeverChangesTheFileType() {
        assertEquals("Rent.pdf", rename("document.pdf", "Rent"))
        assertEquals("Rent.pdf", rename("document.pdf", "Rent.PDF"))
        assertEquals("Rent.txt.pdf", rename("document.pdf", "Rent.txt"))
        assertEquals("backup.tar.gz", rename("a.tar.gz", "backup"))
        assertEquals("README", rename("LICENSE", "README"))
        assertEquals(DownloadFileName("v1.2 notes", ""), DownloadNaming.split("v1.2 notes"))
        assertEquals("a_b_c.pdf", rename("x.pdf", "a/b:c"))
        assertEquals("exe.fdp.apk", rename("x.apk", "exe\u202E.fdp"))
        assertNull(rename("x.pdf", "  "))
        assertNull(rename("x.pdf", "..."))
        assertEquals(104, rename("x.pdf", "n".repeat(400))?.length)
    }

    @Test
    fun anAiAnswerIsReducedToAPlainNameOrIgnored() {
        assertEquals("Chase Statement November 2026.pdf", ai("doc-8841.pdf", "Chase Statement November 2026"))
        assertEquals("Chase Statement.pdf", ai("doc.pdf", "\"Chase Statement.pdf\"\nI chose this because…"))
        assertEquals("Focal 0.4.2.apk", ai("app.apk", "Focal 0.4.2"))
        // A page must not be able to make an app look like a document.
        assertEquals("Invoice.apk", ai("app.apk", "Invoice.pdf"))
        assertNull(ai("report.pdf", "Report"))
        assertNull(ai("doc.pdf", ""))
        assertNull(ai("doc.pdf", "https://evil.example/x"))
        assertNull(ai("doc.pdf", "I am sorry, but ".repeat(20)))
    }

    @Test
    fun foldersInsideDownloadsUseAndroidsOwnDownloader() {
        val storage = "com.android.externalstorage.documents"
        fun folder(id: String, authority: String = storage) = DownloadFolders.fromTree(authority, id, "content://tree")
        assertEquals(DownloadFolder.Downloads(), folder("primary:Download"))
        assertEquals(DownloadFolder.Downloads("Taxes/2026"), folder("primary:Download/Taxes/2026"))
        assertEquals("2026", folder("primary:Download/Taxes/2026").label)
        assertEquals(DownloadFolder.Tree("content://tree", "Work"), folder("primary:Documents/Work"))
        assertEquals(DownloadFolder.Tree("content://tree", "Downloader"), folder("primary:Downloader"))
        assertEquals(DownloadFolder.Tree("content://tree", "Download"), folder("1A2B-3C4D:Download"))
        assertEquals(DownloadFolder.Tree("content://tree", "Storage"), folder("primary:"))
    }

    @Test
    fun theProposedNameMatchesWhatTheServerSaid() {
        fun name(url: String, disposition: String? = null, mime: String? = null) =
            BrowserDownloadManager.proposeFileName(
                EngineSessionEvent.DownloadRequested(url, mime, -1L, contentDisposition = disposition),
            )
        assertEquals("Q3.pdf", name("https://a.example/get?id=1", "attachment; filename=\"Q3.pdf\"", "application/pdf"))
        assertEquals("focal.apk", name("https://a.example/focal.apk", null, "application/octet-stream"))
        assertEquals("document.pdf", name("data:application/pdf;base64,AA==", null, "application/pdf"))
    }

    @Test
    fun sheetsComeOneByOneAndCancelAllStopsTheRest() = runBlocking(Dispatchers.Unconfined) {
        val queue = DownloadPromptQueue()
        fun prompt(name: String) =
            DownloadPrompt(DownloadNaming.split(name), 0L, "", DownloadFolder.Downloads())
        val first = async(start = CoroutineStart.UNDISPATCHED) { queue.ask(prompt("1.pdf")) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { queue.ask(prompt("2.pdf")) }
        val third = async(start = CoroutineStart.UNDISPATCHED) { queue.ask(prompt("3.pdf")) }
        assertEquals("1", queue.current?.proposedName?.base)
        assertEquals(2, queue.waitingCount)

        val plan = DownloadPlan("one.pdf", DownloadFolder.Downloads())
        queue.answer(plan)
        assertEquals(plan, first.await())
        assertEquals("2", queue.current?.proposedName?.base)

        queue.cancelAll()
        assertNull(second.await())
        assertNull(third.await())
        assertNull(queue.current)
        assertEquals(0, queue.waitingCount)

        val later = async(start = CoroutineStart.UNDISPATCHED) { queue.ask(prompt("4.pdf")) }
        assertEquals("4", queue.current?.proposedName?.base)
        queue.answer(null)
        assertNull(later.await())
    }

    private fun showSheet(prompt: DownloadPrompt, onAnswer: (DownloadPlan?) -> Unit, picked: DownloadFolder? = null) {
        composeRule.setContent {
            FocalTheme {
                DownloadSaveSheet(
                    prompt = prompt,
                    waitingCount = 0,
                    rememberedFolders = listOf(DownloadFolder.Downloads("Taxes")),
                    onPickFolder = { onPicked -> picked?.let(onPicked) },
                    onAnswer = onAnswer,
                    onCancelAll = {},
                )
            }
        }
    }

    @Test
    fun theSheetReturnsTheTypedNameAndFolder() {
        var plan: DownloadPlan? = null
        val work = DownloadFolder.Tree("content://tree", "Work")
        showSheet(
            DownloadPrompt(DownloadNaming.split("doc.pdf"), 2_048L, "a.example", DownloadFolder.Downloads()),
            onAnswer = { plan = it },
            picked = work,
        )
        composeRule.onNodeWithText("2.0 KB · a.example").assertExists()
        composeRule.onNodeWithContentDescription("Clear name").performClick()
        composeRule.onNodeWithTag("download_name_field").assertIsFocused()
        composeRule.onNodeWithText("Save").assertIsNotEnabled()
        composeRule.onNodeWithTag("download_name_field").performTextReplacement("Rent")
        composeRule.onNodeWithTag("download_folder_1").performClick()
        composeRule.onNodeWithText("Save").assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(DownloadPlan("Rent.pdf", DownloadFolder.Downloads("Taxes")), plan) }
        composeRule.onNodeWithTag("download_folder_other").performClick()
        composeRule.onNodeWithText("Save").performClick()
        composeRule.runOnIdle { assertEquals(DownloadPlan("Rent.pdf", work), plan) }
    }

    @Test
    fun anAiNameFillsTheFieldButNeverReplacesTypedText() {
        var prompt by mutableStateOf(
            DownloadPrompt(DownloadNaming.split("doc.pdf"), 0L, "", DownloadFolder.Downloads()).apply { isNaming = true },
        )
        composeRule.setContent {
            FocalTheme { DownloadSaveSheet(prompt, 0, emptyList(), {}, {}, {}) }
        }
        composeRule.onNodeWithText("Finding a name…").assertExists()
        composeRule.runOnIdle {
            prompt.aiName = "November Statement.pdf"
            prompt.isNaming = false
        }
        composeRule.onNodeWithTag("download_name_field").assertTextContains("November Statement")
        composeRule.onNodeWithText("Named by AI. Use original").performClick()
        composeRule.onNodeWithTag("download_name_field").assertTextContains("doc")

        composeRule.runOnIdle {
            prompt = DownloadPrompt(DownloadNaming.split("b.pdf"), 0L, "", DownloadFolder.Downloads())
        }
        composeRule.onNodeWithTag("download_name_field").performTextReplacement("Mine")
        composeRule.runOnIdle { prompt.aiName = "Other.pdf" }
        composeRule.onNodeWithTag("download_name_field").assertTextContains("Mine")
        composeRule.onNodeWithText("Use AI name: Other").performClick()
        composeRule.onNodeWithTag("download_name_field").assertTextContains("Other")
    }
}
