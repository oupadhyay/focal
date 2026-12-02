package app.focal.feature.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeculativePrefetchTest {

    private val bookmarkSuggestion = LocalSearchSuggestion.BookmarkMatch(
        bookmarkId = "bm-1",
        title = "GitHub",
        url = "https://github.com/oupadhyay/focal",
        domain = "github.com",
    )

    private val historySuggestion = LocalSearchSuggestion.HistoryMatch(
        historyId = "hist-1",
        title = "Rust Book",
        url = "https://doc.rust-lang.org/book/",
        domain = "doc.rust-lang.org",
        visitCount = 7,
    )

    private val openTabSuggestion = LocalSearchSuggestion.SwitchToTab(
        tabId = "tab-1",
        title = "Open GitHub Tab",
        url = "https://github.com/",
        domain = "github.com",
        spaceName = "Work",
        spaceAmbientHex = "#485E70",
    )

    @Test
    fun returnsNullInPrivateApertureEvenWhenTopMatchIsHttps() {
        val result = LocalSuggestionResult(
            suggestions = listOf(bookmarkSuggestion),
            inlineAutocomplete = InlineUrlAutocomplete(
                displayHost = "github.com",
                targetUrl = "https://github.com/oupadhyay/focal",
                completionSuffix = "hub.com/oupadhyay/focal",
            ),
        )
        assertNull(
            resolveSpeculativePrefetchCandidate(
                isPrivateAperture = true,
                hasActiveSiteFilter = false,
                hasInlineAnswer = false,
                result = result,
            ),
        )
    }

    @Test
    fun prefersHttpsInlineAutocompleteWhenEligible() {
        val result = LocalSuggestionResult(
            suggestions = listOf(openTabSuggestion, historySuggestion),
            inlineAutocomplete = InlineUrlAutocomplete(
                displayHost = "github.com",
                targetUrl = "https://github.com/oupadhyay/focal",
                completionSuffix = "hub.com/oupadhyay/focal",
            ),
        )
        assertEquals(
            "https://github.com/oupadhyay/focal",
            resolveSpeculativePrefetchCandidate(
                isPrivateAperture = false,
                hasActiveSiteFilter = false,
                hasInlineAnswer = false,
                result = result,
            ),
        )
    }

    @Test
    fun skipsSwitchToTabAndSelectsTopNonTabHttpsMatch() {
        val result = LocalSuggestionResult(
            suggestions = listOf(openTabSuggestion, historySuggestion),
            inlineAutocomplete = null,
        )
        assertEquals(
            "https://doc.rust-lang.org/book/",
            resolveSpeculativePrefetchCandidate(
                isPrivateAperture = false,
                hasActiveSiteFilter = false,
                hasInlineAnswer = false,
                result = result,
            ),
        )
    }

    @Test
    fun rejectsHttpOrNonWebUrlsAndSiteFilterOrInlineAnswerModes() {
        val httpOnly = LocalSuggestionResult(
            suggestions = listOf(
                LocalSearchSuggestion.HistoryMatch(
                    historyId = "h2",
                    title = "Local",
                    url = "http://example.com",
                    domain = "example.com",
                    visitCount = 2,
                ),
            ),
            inlineAutocomplete = null,
        )
        assertNull(
            resolveSpeculativePrefetchCandidate(
                isPrivateAperture = false,
                hasActiveSiteFilter = false,
                hasInlineAnswer = false,
                result = httpOnly,
            ),
        )

        val valid = LocalSuggestionResult(
            suggestions = listOf(bookmarkSuggestion),
            inlineAutocomplete = null,
        )
        assertNull(
            resolveSpeculativePrefetchCandidate(
                isPrivateAperture = false,
                hasActiveSiteFilter = true,
                hasInlineAnswer = false,
                result = valid,
            ),
        )
        assertNull(
            resolveSpeculativePrefetchCandidate(
                isPrivateAperture = false,
                hasActiveSiteFilter = false,
                hasInlineAnswer = true,
                result = valid,
            ),
        )
    }
}
