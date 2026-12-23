package app.focal

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.design.SearchEnginePreset
import app.focal.feature.search.WebSearchSuggestions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Lives in `app` because `org.json` is only a stub in plain JVM tests. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class WebSearchSuggestionsTest {

    @Test
    fun parsesTheSharedFormatAndIgnoresExtraFields() {
        val body = """["weath",["weather","Weath","weather","weather radar",7,"  "],[],{"google:suggestsubtypes":[[512]]}]"""
        assertEquals(listOf("weather", "weather radar"), WebSearchSuggestions.parse(body, "weath"))
    }

    @Test
    fun brokenResponsesGiveNoSuggestions() {
        for (body in listOf("", "<html>", "{}", "[]", """["a"]""", """["a","b"]""")) {
            assertEquals(body, emptyList<String>(), WebSearchSuggestions.parse(body, "a"))
        }
    }

    @Test
    fun addressesAndPastedTextAreNeverSent() {
        for (query in listOf("a", "example.com", "localhost:8080", "https://a.b/c d", "me@mail.com", "x".repeat(101), "a b\nc d")) {
            assertFalse(query, WebSearchSuggestions.isEligibleQuery(query))
        }
        for (query in listOf("weather", "node.js tutorial", "what is 5:30 pst")) {
            assertTrue(query, WebSearchSuggestions.isEligibleQuery(query))
        }
    }

    @Test
    fun onlyEnginesWithAPublicEndpointAreSupported() {
        assertNull(WebSearchSuggestions.endpointFor(SearchEnginePreset.PERPLEXITY))
        assertNull(WebSearchSuggestions.endpointFor(SearchEnginePreset.CUSTOM))
        SearchEnginePreset.entries
            .filter { it != SearchEnginePreset.PERPLEXITY && it != SearchEnginePreset.CUSTOM }
            .forEach { engine ->
                val endpoint = WebSearchSuggestions.endpointFor(engine)
                assertNotNull(engine.name, endpoint)
                assertTrue(endpoint!!.startsWith("https://") && "%s" in endpoint)
            }
    }
}
