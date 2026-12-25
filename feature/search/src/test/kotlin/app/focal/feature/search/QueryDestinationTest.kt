package app.focal.feature.search

import app.focal.design.FocalBrowserSettings
import app.focal.design.SearchEnginePreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueryDestinationTest {

    private val settings = FocalBrowserSettings(searchEngine = SearchEnginePreset.KAGI)

    private fun paste(text: String) = pastedTextDestination(text, settings)

    @Test
    fun pastedLinksOpen() {
        assertEquals("https://example.com/a?b=c#d", paste("  https://example.com/a?b=c#d\n"))
        assertEquals("https://example.com/a", paste("https://example.com/a\nA title that was shared with it"))
        assertEquals("https://example.com/a", paste("example.com/a"))
        assertEquals("http://localhost:8080", paste("localhost:8080"))
    }

    @Test
    fun otherPastedTextIsSearchedOnOneLine() {
        assertEquals("https://kagi.com/search?q=two+lines+of+text", paste("two lines\n\n  of\ttext "))
        assertEquals("https://kagi.com/search?q=javascript%3Aalert%281%29", paste("javascript:alert(1)"))
        assertEquals("https://kagi.com/search?q=see+https%3A%2F%2Fexample.com", paste("see https://example.com"))
    }

    @Test
    fun longPastedTextIsCutAndEmptyTextDoesNothing() {
        assertTrue(paste("word ".repeat(5_000))!!.length < 1_600)
        assertNull(paste(" \n "))
    }
}
