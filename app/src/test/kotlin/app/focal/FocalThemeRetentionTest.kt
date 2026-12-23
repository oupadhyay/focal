package app.focal

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import app.focal.design.FocalTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.ref.WeakReference

/** Stands for the closed tab that a discarded bottom bar captured. */
private class CapturedTab(var taps: Int = 0)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FocalThemeRetentionTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun colorChangeWhileAReaderIsDiscarded_doesNotRetainWhatTheReaderCaptured() {
        var tab by mutableIntStateOf(0)
        val captured = mutableListOf<WeakReference<CapturedTab>>()

        composeRule.setContent {
            // The colors change in the same pass that replaces the reader, as when a new tab opens
            FocalTheme(darkGlass = tab % 2 == 0) {
                key(tab) {
                    val session = CapturedTab().also { captured += WeakReference(it) }
                    ColorReader { session.taps++ }
                }
            }
        }
        repeat(TAB_CHANGES) {
            composeRule.runOnIdle { tab++ }
            composeRule.waitForIdle()
        }

        var alive = captured.size
        for (attempt in 0 until 20) {
            System.gc()
            System.runFinalization()
            alive = captured.count { it.get() != null }
            if (alive <= MAX_EXPECTED_ALIVE) break
            Thread.sleep(50)
        }
        assertTrue("$alive of ${captured.size} discarded readers are still in memory", alive <= MAX_EXPECTED_ALIVE)
    }

    @Composable
    private fun ColorReader(onTap: () -> Unit) {
        val colors = FocalTheme.colors
        Box(Modifier.size(10.dp).drawBehind { drawRect(colors.canvasBackground) }.then(TapModifier(onTap)))
    }

    private data class TapModifier(val onTap: () -> Unit) : Modifier.Element

    private companion object {
        const val TAB_CHANGES = 12
        const val MAX_EXPECTED_ALIVE = 3
    }
}
