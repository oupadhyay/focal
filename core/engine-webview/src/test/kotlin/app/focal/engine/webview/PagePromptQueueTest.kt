package app.focal.engine.webview

import android.view.View
import app.focal.engine.api.EngineSessionUiHost
import app.focal.engine.api.PagePromptRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PagePromptQueueTest {

    private class RecordingHost : EngineSessionUiHost {
        val prompts = mutableListOf<PagePromptRequest>()
        override fun onEnterFullscreen(view: View, requestExit: () -> Unit) = Unit
        override fun onExitFullscreen() = Unit
        override fun onPagePrompt(request: PagePromptRequest) {
            prompts += request
        }
    }

    private val answers = mutableListOf<String>()

    private fun PagePromptQueue.dialog(name: String): Boolean = offerDialog(
        source = "example.com",
        kind = PagePromptRequest.JavaScriptDialog.Kind.CONFIRM,
        message = name,
        defaultValue = "",
        onResult = { confirmed, _ -> answers += "$name=$confirmed" },
    )

    private fun PagePromptQueue.signIn(name: String, realm: String): Boolean = offerAuthentication(
        source = "example.com",
        realm = realm,
        isSecure = true,
        onCredentials = { user, password -> answers += "$name=$user:$password" },
        onCancel = { answers += "$name=cancelled" },
    )

    private fun RecordingHost.dialogAt(index: Int) = prompts[index] as PagePromptRequest.JavaScriptDialog

    @Test
    fun promptsShowOneAtATimeAndEachIsAnsweredOnce() {
        val host = RecordingHost()
        val queue = PagePromptQueue().apply { attach(host) }
        assertTrue(queue.dialog("a"))
        assertTrue(queue.dialog("b"))
        assertEquals(1, host.prompts.size)

        host.dialogAt(0).onResult(true, null)
        host.dialogAt(0).onResult(false, null)

        assertEquals(listOf("a=true"), answers)
        assertEquals(2, host.prompts.size)
    }

    /** Collects timers so a test decides when they fire. */
    private val timers = mutableListOf<() -> Unit>()
    private fun timedQueue() = PagePromptQueue(scheduleHostTimeout = { _, action -> timers += action })
    private fun fireTimers() = timers.toList().also { timers.clear() }.forEach { it() }

    @Test
    fun leavingTheTabCancelsEveryWaitingPromptAfterTheGracePeriod() {
        val queue = timedQueue().apply { attach(RecordingHost()) }
        queue.dialog("a")
        queue.signIn("b", realm = "r")
        queue.detach()
        assertTrue(answers.isEmpty())
        fireTimers()
        assertEquals(listOf("a=false", "b=cancelled"), answers)
        assertFalse("A background tab must be answered by the caller", queue.dialog("c"))
    }

    @Test
    fun detachAndAttachInOneTabSwitchKeepsThePrompt() {
        val host = RecordingHost()
        val queue = timedQueue().apply { attach(host) }
        queue.signIn("a", realm = "r")
        queue.detach()
        queue.attach(host)
        fireTimers()
        assertTrue(answers.isEmpty())
        assertEquals("The prompt is shown again", 2, host.prompts.size)
        (host.prompts[1] as PagePromptRequest.HttpAuthentication).onResult("u", "p")
        (host.prompts[0] as PagePromptRequest.HttpAuthentication).onCancel()
        assertEquals(listOf("a=u:p"), answers)
    }

    @Test
    fun closingTheTabCancelsAtOnce() {
        val queue = timedQueue().apply { attach(RecordingHost()) }
        queue.dialog("a")
        queue.close()
        assertEquals(listOf("a=false"), answers)
        assertFalse(queue.dialog("b"))
    }

    @Test
    fun promptBeforeTheFirstHostWaitsForIt() {
        val queue = timedQueue()
        assertTrue(queue.signIn("a", realm = "r"))
        val host = RecordingHost()
        queue.attach(host)
        assertEquals(1, host.prompts.size)
        fireTimers()
        assertTrue("The timeout must not cancel a prompt that is on screen", answers.isEmpty())
    }

    @Test
    fun promptIsCancelledWhenNoHostArrives() {
        val queue = timedQueue()
        queue.signIn("a", realm = "r")
        fireTimers()
        assertEquals(listOf("a=cancelled"), answers)
    }

    @Test
    fun thirdDialogOffersToBlockMoreUntilTheNextPage() {
        val host = RecordingHost()
        val queue = PagePromptQueue().apply { attach(host) }
        repeat(2) {
            queue.dialog("$it")
            assertNull(host.dialogAt(it).onBlockFurther)
            host.dialogAt(it).onResult(true, null)
        }
        queue.dialog("2")
        host.dialogAt(2).onBlockFurther!!.invoke()
        assertEquals("2=false", answers.last())
        assertFalse(queue.dialog("3"))
        queue.onNewPage()
        assertTrue(queue.dialog("4"))
    }

    @Test
    fun oneSignInAnswersOnlyTheSameServerArea() {
        val host = RecordingHost()
        val queue = PagePromptQueue().apply { attach(host) }
        queue.signIn("a", realm = "one")
        queue.signIn("b", realm = "two")
        queue.signIn("c", realm = "one")
        (host.prompts[0] as PagePromptRequest.HttpAuthentication).onResult("u", "p")
        assertEquals(listOf("a=u:p", "c=u:p"), answers)
        assertEquals("two", (host.prompts[1] as PagePromptRequest.HttpAuthentication).realm)
    }

    @Test
    fun fullQueueRefusesMorePrompts() {
        val queue = PagePromptQueue(maxQueued = 2).apply { attach(RecordingHost()) }
        assertTrue(queue.dialog("a"))
        assertTrue(queue.dialog("b"))
        assertFalse(queue.dialog("c"))
    }
}
