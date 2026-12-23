package app.focal.feature.tabs

import app.focal.database.TabMetadataEntity
import java.util.Locale

/**
 * On-device open-tab search used by the Tab Switcher. Every word of the query must match the title,
 * the address, or the Space name. A blank query lists every tab, most recently used first.
 */
internal object TabSearch {

    fun filter(
        query: String,
        tabs: List<TabMetadataEntity>,
        spaceNamesById: Map<String, String> = emptyMap(),
    ): List<TabMetadataEntity> {
        val words = query.lowercase(Locale.ROOT).split(WHITESPACE).filter { it.isNotEmpty() }
        if (words.isEmpty()) return tabs.sortedByDescending { it.lastActiveEpochMs }
        return tabs
            .mapNotNull { tab ->
                score(words, tab, spaceNamesById[tab.spaceId].orEmpty())?.let { tab to it }
            }
            .sortedWith(
                compareByDescending<Pair<TabMetadataEntity, Int>> { it.second }
                    .thenByDescending { it.first.lastActiveEpochMs },
            )
            .map { it.first }
    }

    private fun score(words: List<String>, tab: TabMetadataEntity, spaceName: String): Int? {
        val title = tab.title.lowercase(Locale.ROOT)
        val domain = tab.domain.lowercase(Locale.ROOT).removePrefix("www.")
        val url = tab.url.lowercase(Locale.ROOT)
        val space = spaceName.lowercase(Locale.ROOT)
        var total = 0
        for (word in words) {
            total += when {
                title.startsWith(word) || domain.startsWith(word) -> 4
                title.contains(" $word") -> 3
                title.contains(word) || domain.contains(word) -> 2
                url.contains(word) || space.contains(word) -> 1
                else -> return null
            }
        }
        return total
    }

    private val WHITESPACE = Regex("\\s+")
}
