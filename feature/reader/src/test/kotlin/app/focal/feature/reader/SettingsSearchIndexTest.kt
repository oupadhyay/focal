package app.focal.feature.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSearchIndexTest {

    private fun titles(query: String) = SettingsSearchIndex.find(query).map { it.title }

    @Test
    fun findsBySynonymPageNameAndPartOfAWord() {
        assertEquals(listOf("Lock Private Tabs"), titles("fingerprint"))
        assertEquals(listOf("Automatic Picture-in-Picture"), titles("PiP"))
        assertTrue("App Theme" in titles("dark mode"))
        assertTrue("Clear Browsing Data" in titles("  COOKIES "))
        assertTrue("HTTPS-First Mode" in titles("privacy http"))
    }

    @Test
    fun titleMatchesComeFirst() {
        assertEquals("Search Suggestions", titles("suggest").first())
        // "Block Cookie Banners" also contains "lock".
        assertEquals("Lock Private Tabs", titles("lock").first())
        assertEquals("Adblock Filter Lists", titles("adblock").first())
    }

    @Test
    fun blankAndUnknownQueriesFindNothing() {
        assertTrue(titles("   ").isEmpty())
        assertTrue(titles("zzzz").isEmpty())
    }

    @Test
    fun noEntryIsListedTwice() {
        val keys = SettingsSearchIndex.entries.map { it.page to it.title }
        assertEquals(keys.size, keys.toSet().size)
    }
}
