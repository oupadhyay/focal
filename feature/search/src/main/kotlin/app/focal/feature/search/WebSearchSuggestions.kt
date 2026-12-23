package app.focal.feature.search

import app.focal.design.SearchEnginePreset
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException

/**
 * Opt-in query suggestions from the selected search engine. Requests carry the typed text only: no
 * cookies, no referrer and a generic browser name. Callers must never use this for private tabs.
 */
object WebSearchSuggestions {

    /** Suggestion endpoint for [engine], or null when the engine has no public one. */
    fun endpointFor(engine: SearchEnginePreset): String? = when (engine) {
        SearchEnginePreset.DUCKDUCKGO -> "https://duckduckgo.com/ac/?type=list&q=%s"
        SearchEnginePreset.GOOGLE,
        SearchEnginePreset.GOOGLE_AI,
        -> "https://suggestqueries.google.com/complete/search?client=firefox&ie=utf-8&oe=utf-8&q=%s"
        SearchEnginePreset.BRAVE -> "https://search.brave.com/api/suggest?q=%s"
        SearchEnginePreset.KAGI -> "https://kagi.com/api/autosuggest?q=%s"
        SearchEnginePreset.PERPLEXITY,
        SearchEnginePreset.CUSTOM,
        -> null
    }

    /** False for text that is too short, too long (often pasted), or looks like an address. */
    fun isEligibleQuery(query: String): Boolean {
        val trimmed = query.trim()
        if (trimmed.length !in MIN_QUERY_LENGTH..MAX_QUERY_LENGTH) return false
        if ('\n' in trimmed || "://" in trimmed || '@' in trimmed) return false
        val isSingleWord = trimmed.none(Char::isWhitespace)
        return !(isSingleWord && trimmed.any { it == '.' || it == '/' || it == ':' })
    }

    /** Parses the shared `["query", ["one", "two"]]` format and drops the typed text itself. */
    fun parse(body: String, query: String, limit: Int = MAX_SUGGESTIONS): List<String> = try {
        val items = JSONArray(body).optJSONArray(1)
        val typed = query.trim().lowercase(Locale.ROOT)
        buildList {
            for (index in 0 until (items?.length() ?: 0)) {
                val text = (items?.opt(index) as? String)?.trim().orEmpty()
                if (text.isNotEmpty() && text.length <= MAX_QUERY_LENGTH) add(text)
            }
        }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .filter { it.lowercase(Locale.ROOT) != typed }
            .take(limit)
    } catch (_: JSONException) {
        emptyList()
    }

    /** Returns an empty list on any network or format failure, so typing is never interrupted. */
    suspend fun fetch(engine: SearchEnginePreset, query: String): List<String> {
        val template = endpointFor(engine) ?: return emptyList()
        if (!isEligibleQuery(query)) return emptyList()
        return withContext(Dispatchers.IO) {
            try {
                val address = template.replace("%s", URLEncoder.encode(query.trim(), "UTF-8"))
                val connection = URL(address).openConnection() as HttpURLConnection
                try {
                    connection.connectTimeout = TIMEOUT_MS
                    connection.readTimeout = TIMEOUT_MS
                    connection.useCaches = false
                    connection.setRequestProperty("User-Agent", GENERIC_USER_AGENT)
                    connection.setRequestProperty("Accept", "application/json")
                    if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                        emptyList()
                    } else {
                        parse(readLimited(connection), query)
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    private fun readLimited(connection: HttpURLConnection): String {
        val output = ByteArrayOutputStream()
        connection.inputStream.use { input ->
            val buffer = ByteArray(8 * 1024)
            while (output.size() < MAX_RESPONSE_BYTES) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
        }
        return output.toString("UTF-8")
    }

    const val DEBOUNCE_MS = 150L
    private const val MIN_QUERY_LENGTH = 2
    private const val MAX_QUERY_LENGTH = 100
    private const val MAX_SUGGESTIONS = 4
    private const val TIMEOUT_MS = 2_500
    private const val MAX_RESPONSE_BYTES = 64 * 1024
    private const val GENERIC_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/140.0.0.0 Mobile Safari/537.36"
}
