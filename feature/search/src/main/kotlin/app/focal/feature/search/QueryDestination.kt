package app.focal.feature.search

import app.focal.design.FocalBrowserSettings

private const val PLAIN_SEARCH_SENTINEL = "__FOCAL_PLAIN_SEARCH_SENTINEL__"
private const val MAX_PASTED_QUERY_LENGTH = 1_500
private val WHITESPACE = Regex("\\s+")

/** The address for [rawQuery]: the page itself, a site search, or the user's search engine. `null` if empty. */
internal fun DoubleSpaceSiteDetector.destinationFor(
    rawQuery: String,
    activeSite: SiteSearchEngine?,
    settings: FocalBrowserSettings,
): String? {
    val resolved = resolveDestinationUrl(
        rawQuery = rawQuery,
        activeSite = activeSite,
        defaultSearchUrlTemplate = PLAIN_SEARCH_SENTINEL,
    )
    return when (resolved) {
        "about:blank" -> null
        PLAIN_SEARCH_SENTINEL -> settings.buildSearchUrl(rawQuery.trim())
        else -> resolved
    }
}

/**
 * The address for text from the clipboard. A link opens even when other text follows it. Other text is
 * searched on one line and cut, because search engines refuse very long addresses.
 */
fun pastedTextDestination(text: String, settings: FocalBrowserSettings): String? {
    val words = text.trim().split(WHITESPACE)
    val first = words.first()
    val isLink = first.startsWith("https://", ignoreCase = true) || first.startsWith("http://", ignoreCase = true)
    val query = if (isLink) first else words.joinToString(" ").take(MAX_PASTED_QUERY_LENGTH)
    return DoubleSpaceSiteDetector().destinationFor(query, activeSite = null, settings = settings)
}
