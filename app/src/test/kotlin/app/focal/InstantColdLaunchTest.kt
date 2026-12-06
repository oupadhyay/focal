package app.focal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import app.focal.design.AppChromeTheme
import app.focal.design.FocalAppearanceStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = FocalApplication::class, qualifiers = "w412dp-h915dp-xxhdpi")
class InstantColdLaunchTest {

    @Test
    fun instantLaunchShell_drawsDarkAndLightAndExposesQuickPins() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // Dark Smoked OLED default
        FocalAppearanceStore(context).writeTheme(AppChromeTheme.DARK)
        val darkShell = FocalInstantLaunchShellView(context) {}
        assertTrue(darkShell.isDarkAppearance)
        measureLayoutAndDraw(darkShell, 1080, 2400)
        val labels = collectTextViewLabels(darkShell)
        assertTrue("Expected GitHub pin in instant shell, found $labels", "GitHub" in labels)
        assertTrue("Expected Wikipedia pin in instant shell, found $labels", "Wikipedia" in labels)
        assertTrue("Expected IMDb pin in instant shell, found $labels", "IMDb" in labels)
        assertTrue("Expected Ars pin in instant shell, found $labels", "Ars" in labels)
        assertTrue("Expected Reddit pin in instant shell, found $labels", "Reddit" in labels)

        // Light Alabaster override
        FocalAppearanceStore(context).writeTheme(AppChromeTheme.LIGHT)
        val lightShell = FocalInstantLaunchShellView(context) {}
        assertFalse(lightShell.isDarkAppearance)
        measureLayoutAndDraw(lightShell, 1080, 2400)
    }

    @Test
    fun instantLaunchShell_capturesEarlyPinTapPrivateToggleAndTypedQuery() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var earlyCallbacks = 0
        val shell = FocalInstantLaunchShellView(context) { earlyCallbacks++ }
        measureLayoutAndDraw(shell, 1080, 2400)

        // Tap GitHub pin
        val githubLabel = findTextViewByText(shell, "GitHub")
        requireNotNull(githubLabel) { "GitHub label should exist" }
        (githubLabel.parent as View).performClick()
        assertEquals(1, earlyCallbacks)
        val pinPending = shell.consumePendingInput()
        assertEquals("https://github.com", pinPending.tappedPinUrl)
        assertTrue(pinPending.hasAnyAction)

        // Type partial query and toggle Private Aperture
        val editText = findFirstEditText(shell)
        requireNotNull(editText) { "Search EditText should exist" }
        editText.setText("rust adblock")
        val privateBtn = findByContentDescription(shell, "Private mode off")
        requireNotNull(privateBtn) { "Private button should exist" }
        privateBtn.performClick()
        assertEquals(2, earlyCallbacks)

        val typedAndPrivate = shell.consumePendingInput()
        assertEquals("rust adblock", typedAndPrivate.typedText)
        assertTrue(typedAndPrivate.privateToggled)
        assertEquals("Private mode on", privateBtn.contentDescription)

        // Submit query via IME_ACTION_GO
        editText.onEditorAction(EditorInfo.IME_ACTION_GO)
        val submitted = shell.consumePendingInput()
        assertEquals("rust adblock", submitted.submittedQuery)
    }

    private fun measureLayoutAndDraw(view: View, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        bmp.recycle()
    }

    private fun collectTextViewLabels(root: View): List<String> {
        val result = mutableListOf<String>()
        fun walk(v: View) {
            if (v is TextView && v !is EditText) {
                v.text?.toString()?.takeIf { it.isNotBlank() }?.let(result::add)
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return result
    }

    private fun findTextViewByText(root: View, text: String): TextView? {
        if (root is TextView && root.text?.toString() == text) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findTextViewByText(root.getChildAt(i), text)?.let { return it }
            }
        }
        return null
    }

    private fun findFirstEditText(root: View): EditText? {
        if (root is EditText) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findFirstEditText(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun findByContentDescription(root: View, desc: String): View? {
        if (root.contentDescription?.toString() == desc) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findByContentDescription(root.getChildAt(i), desc)?.let { return it }
            }
        }
        return null
    }
}
