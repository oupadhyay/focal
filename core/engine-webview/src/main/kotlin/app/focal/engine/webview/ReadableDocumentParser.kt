package app.focal.engine.webview

import app.focal.engine.api.ReadableDocument
import app.focal.engine.api.ReaderBlock
import app.focal.engine.api.ReaderBlockKind
import java.util.Locale

/**
 * Dependency-free pure-Kotlin RFC 8259 JSON unescaper & [ReadableDocument] parser.
 *
 * Runs identically on Android runtime and pure JVM unit tests with zero `org.json.*` Android stubs
 * or external JSON dependencies.
 */
object ReadableDocumentParser {

    /**
     * Unwraps the JSON-encoded string literal returned by `WebView.evaluateJavascript(...)`.
     * Returns `"{}"` for null/blank/literal-null or malformed quoted strings.
     */
    fun unwrapEvaluateJsString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return "{}"
        val trimmed = raw.trim()
        if (trimmed.first() == '"') {
            val parser = MiniJsonParser(trimmed)
            val decoded = parser.parseStringOrNull()
            return if (decoded != null && parser.isAtEndAfterWhitespace()) decoded else "{}"
        }
        return trimmed
    }

    /**
     * Parses a raw `evaluateJavascript(FOCAL_EXTRACT_READABLE_JS)` callback payload into a
     * structured [ReadableDocument], falling back safely to legacy `paragraphs` payloads and
     * deduplicating any leading `HEADING_1` block matching the article title.
     */
    fun parse(
        rawEvalResult: String?,
        url: String,
        fallbackTitle: String,
        fallbackSiteName: String,
    ): ReadableDocument {
        val defaultTitle = fallbackTitle.ifBlank { fallbackSiteName }
        val decoded = unwrapEvaluateJsString(rawEvalResult)
        val root = MiniJsonParser(decoded).parseObjectOrNull()
            ?: return ReadableDocument(
                url = url,
                title = defaultTitle,
                byline = null,
                siteName = fallbackSiteName,
                paragraphs = emptyList(),
                estimatedReadMinutes = 1,
                blocks = emptyList(),
            )

        val rawTitle = (root["title"] as? String)?.trim().orEmpty()
        val rawByline = (root["byline"] as? String)?.trim().orEmpty()
        val rawSiteName = (root["siteName"] as? String)?.trim().orEmpty()
        val resolvedSiteName = rawSiteName.ifBlank { fallbackSiteName }
        val resolvedTitle = rawTitle.ifBlank { defaultTitle }

        val rawBlocks = (root["blocks"] as? List<*>)
            ?.mapNotNull { entry -> parseBlock(entry as? Map<*, *>) }
            .orEmpty()

        val rawParagraphs = (root["paragraphs"] as? List<*>)
            ?.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            .orEmpty()

        val dedupedBlocks = deduplicateLeadingTitleHeading(
            blocks = if (rawBlocks.isNotEmpty()) {
                rawBlocks
            } else {
                rawParagraphs.map { ReaderBlock(kind = ReaderBlockKind.PARAGRAPH, text = it) }
            },
            title = resolvedTitle,
            siteName = resolvedSiteName,
        )

        val resolvedParagraphs = if (dedupedBlocks.isNotEmpty()) {
            dedupedBlocks.map(::formatBlockAsLegacyParagraph)
        } else {
            rawParagraphs
        }

        val wordCount = dedupedBlocks.sumOf { countWords(it.text) }
        return ReadableDocument(
            url = url,
            title = resolvedTitle,
            byline = rawByline.takeIf { it.isNotBlank() },
            siteName = resolvedSiteName,
            paragraphs = resolvedParagraphs,
            estimatedReadMinutes = (wordCount / 215).coerceAtLeast(1),
            blocks = dedupedBlocks,
        )
    }

    internal fun deduplicateLeadingTitleHeading(
        blocks: List<ReaderBlock>,
        title: String,
        siteName: String?,
    ): List<ReaderBlock> {
        val first = blocks.firstOrNull() ?: return blocks
        if (first.kind != ReaderBlockKind.HEADING_1) return blocks
        return if (titlesMatch(title = title, heading = first.text, siteName = siteName)) {
            blocks.drop(1)
        } else {
            blocks
        }
    }

    internal fun titlesMatch(
        title: String,
        heading: String,
        siteName: String? = null,
    ): Boolean {
        val normHeading = normalizeTitleForCompare(heading)
        if (normHeading.isEmpty()) return false
        val normTitle = normalizeTitleForCompare(title)
        if (normTitle.isEmpty()) return false
        if (normHeading == normTitle) return true

        // Handle "Article Title | Site Name", "Article Title - Site Name", "Article Title — Site Name"
        val strippedSite = stripSiteSuffix(title, siteName)
        if (normalizeTitleForCompare(strippedSite) == normHeading) return true

        val beforeSeparator = title.split(TITLE_SEPARATOR_REGEX, limit = 2).firstOrNull().orEmpty()
        val normPrefix = normalizeTitleForCompare(beforeSeparator)
        return normPrefix.isNotEmpty() && normPrefix == normHeading
    }

    private fun stripSiteSuffix(title: String, siteName: String?): String {
        val site = siteName?.trim().orEmpty()
        if (site.isEmpty()) return title
        val lowerTitle = title.lowercase(Locale.ROOT)
        val lowerSite = site.lowercase(Locale.ROOT)
        for (sep in listOf(" | ", " - ", " – ", " — ", " · ", " : ")) {
            val suffix = sep + lowerSite
            if (lowerTitle.endsWith(suffix)) {
                return title.substring(0, title.length - suffix.length).trim()
            }
        }
        return title
    }

    private fun normalizeTitleForCompare(raw: String): String {
        val sb = StringBuilder(raw.length)
        var lastWasSpace = true
        for (ch in raw.trim().lowercase(Locale.ROOT)) {
            when {
                ch.isLetterOrDigit() -> {
                    sb.append(ch)
                    lastWasSpace = false
                }
                ch.isWhitespace() || ch == '-' || ch == '–' || ch == '—' -> {
                    if (!lastWasSpace) {
                        sb.append(' ')
                        lastWasSpace = true
                    }
                }
            }
        }
        return sb.toString().trim()
    }

    private fun parseBlock(obj: Map<*, *>?): ReaderBlock? {
        if (obj == null) return null
        val text = (obj["text"] as? String)?.trim().orEmpty()
        if (text.isEmpty()) return null
        val kind = parseBlockKind(obj["kind"] as? String)
        val rawOrder = (obj["orderIndex"] as? Number)?.toInt()
        val orderIndex = if (kind == ReaderBlockKind.ORDERED_LIST_ITEM) {
            rawOrder?.takeIf { it > 0 } ?: 1
        } else {
            null
        }
        return ReaderBlock(kind = kind, text = text, orderIndex = orderIndex)
    }

    private fun parseBlockKind(raw: String?): ReaderBlockKind =
        when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "HEADING_1", "H1" -> ReaderBlockKind.HEADING_1
            "HEADING_2", "H2" -> ReaderBlockKind.HEADING_2
            "HEADING_3", "H3", "H4" -> ReaderBlockKind.HEADING_3
            "QUOTE", "BLOCKQUOTE" -> ReaderBlockKind.QUOTE
            "LIST_ITEM", "LI" -> ReaderBlockKind.LIST_ITEM
            "ORDERED_LIST_ITEM", "OL_LI" -> ReaderBlockKind.ORDERED_LIST_ITEM
            else -> ReaderBlockKind.PARAGRAPH
        }

    private fun formatBlockAsLegacyParagraph(block: ReaderBlock): String = when (block.kind) {
        ReaderBlockKind.LIST_ITEM -> "• ${block.text}"
        ReaderBlockKind.ORDERED_LIST_ITEM -> "${block.orderIndex ?: 1}. ${block.text}"
        else -> block.text
    }

    private fun countWords(text: String): Int {
        var count = 0
        var inWord = false
        for (ch in text) {
            if (ch.isWhitespace()) {
                inWord = false
            } else if (!inWord) {
                count++
                inWord = true
            }
        }
        return count
    }

    private val TITLE_SEPARATOR_REGEX = Regex("\\s+[|\\-–—·:]\\s+")

    /**
     * Minimal RFC 8259 recursive-descent JSON parser (objects, arrays, strings with full `\uXXXX`
     * + UTF-16 surrogate support, numbers, booleans, nulls).
     */
    private class MiniJsonParser(private val input: String) {
        private var pos: Int = 0

        fun isAtEndAfterWhitespace(): Boolean {
            skipWhitespace()
            return pos == input.length
        }

        fun parseObjectOrNull(): Map<String, Any?>? {
            skipWhitespace()
            val value = parseValue(depth = 0)
            skipWhitespace()
            if (pos != input.length) return null
            @Suppress("UNCHECKED_CAST")
            return value as? Map<String, Any?>
        }

        fun parseStringOrNull(): String? {
            skipWhitespace()
            if (pos >= input.length || input[pos] != '"') return null
            return parseString()
        }

        private fun parseValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) return PARSE_ERROR
            skipWhitespace()
            if (pos >= input.length) return PARSE_ERROR
            return when (input[pos]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> parseString() ?: PARSE_ERROR
                't' -> if (consumeLiteral("true")) true else PARSE_ERROR
                'f' -> if (consumeLiteral("false")) false else PARSE_ERROR
                'n' -> if (consumeLiteral("null")) null else PARSE_ERROR
                '-', in '0'..'9' -> parseNumber()
                else -> PARSE_ERROR
            }
        }

        private fun parseObject(depth: Int): Any {
            pos++ // consume '{'
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (pos < input.length && input[pos] == '}') {
                pos++
                return map
            }
            while (pos < input.length) {
                skipWhitespace()
                if (pos >= input.length || input[pos] != '"') return PARSE_ERROR
                val key = parseString() ?: return PARSE_ERROR
                skipWhitespace()
                if (pos >= input.length || input[pos] != ':') return PARSE_ERROR
                pos++ // consume ':'
                val value = parseValue(depth)
                if (value === PARSE_ERROR) return PARSE_ERROR
                map[key] = value
                skipWhitespace()
                if (pos >= input.length) return PARSE_ERROR
                when (input[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> return PARSE_ERROR
                }
            }
            return PARSE_ERROR
        }

        private fun parseArray(depth: Int): Any {
            pos++ // consume '['
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (pos < input.length && input[pos] == ']') {
                pos++
                return list
            }
            while (pos < input.length) {
                val value = parseValue(depth)
                if (value === PARSE_ERROR) return PARSE_ERROR
                list.add(value)
                skipWhitespace()
                if (pos >= input.length) return PARSE_ERROR
                when (input[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> return PARSE_ERROR
                }
            }
            return PARSE_ERROR
        }

        private fun parseString(): String? {
            if (pos >= input.length || input[pos] != '"') return null
            pos++ // consume opening '"'
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (pos >= input.length) return null
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) return null
                                val codeUnit = parseHex4(input, pos)
                                if (codeUnit < 0) return null
                                pos += 4
                                sb.append(codeUnit.toChar())
                            }
                            else -> return null
                        }
                    }
                    ch.code < 0x20 -> return null
                    else -> sb.append(ch)
                }
            }
            return null
        }

        private fun parseNumber(): Any {
            val start = pos
            if (pos < input.length && input[pos] == '-') pos++
            if (pos >= input.length) return PARSE_ERROR
            if (input[pos] == '0') {
                pos++
            } else if (input[pos] in '1'..'9') {
                while (pos < input.length && input[pos] in '0'..'9') pos++
            } else {
                return PARSE_ERROR
            }
            var isFloating = false
            if (pos < input.length && input[pos] == '.') {
                isFloating = true
                pos++
                if (pos >= input.length || input[pos] !in '0'..'9') return PARSE_ERROR
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                isFloating = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                if (pos >= input.length || input[pos] !in '0'..'9') return PARSE_ERROR
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            val token = input.substring(start, pos)
            return if (isFloating) {
                token.toDoubleOrNull() ?: PARSE_ERROR
            } else {
                token.toLongOrNull() ?: token.toDoubleOrNull() ?: PARSE_ERROR
            }
        }

        private fun consumeLiteral(literal: String): Boolean {
            if (!input.regionMatches(pos, literal, 0, literal.length)) return false
            pos += literal.length
            return true
        }

        private fun skipWhitespace() {
            while (pos < input.length) {
                when (input[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        private fun parseHex4(src: String, offset: Int): Int {
            var value = 0
            for (i in 0 until 4) {
                val digit = when (val c = src[offset + i]) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    in 'A'..'F' -> c - 'A' + 10
                    else -> return -1
                }
                value = (value shl 4) or digit
            }
            return value
        }

        companion object {
            private const val MAX_DEPTH = 32
            private val PARSE_ERROR = Any()
        }
    }
}
