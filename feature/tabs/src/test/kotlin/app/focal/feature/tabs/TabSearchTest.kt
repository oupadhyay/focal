package app.focal.feature.tabs

import app.focal.database.TabMetadataEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class TabSearchTest {

    private fun tab(id: String, title: String, domain: String, space: String = "personal", active: Long = 0L) =
        TabMetadataEntity(
            id = id,
            spaceId = space,
            url = "https://$domain/path",
            domain = domain,
            title = title,
            lastActiveEpochMs = active,
            createdAtEpochMs = 0L,
        )

    private val tabs = listOf(
        tab("a", "Kotlin docs", "kotlinlang.org", active = 1L),
        tab("b", "The Kotlin repo", "github.com", space = "work", active = 3L),
        tab("c", "News", "www.bbc.co.uk", active = 2L),
    )
    private val spaces = mapOf("personal" to "Personal", "work" to "Work")

    private fun search(query: String) = TabSearch.filter(query, tabs, spaces).map { it.id }

    @Test
    fun blankQueryListsMostRecentFirst() = assertEquals(listOf("b", "c", "a"), search("  "))

    @Test
    fun titleStartRanksAboveMiddleOfTitle() = assertEquals(listOf("a", "b"), search("KOTLIN"))

    @Test
    fun everyWordMustMatch() {
        assertEquals(listOf("b"), search("kotlin work"))
        assertEquals(emptyList<String>(), search("kotlin news"))
    }

    @Test
    fun domainMatchesWithoutWww() = assertEquals(listOf("c"), search("bbc"))
}
