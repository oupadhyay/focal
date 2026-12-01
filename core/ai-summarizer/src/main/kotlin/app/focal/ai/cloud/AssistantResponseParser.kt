package app.focal.ai.cloud

/** Rendered unit of an assistant reply. Citations are stripped from [text] into [citations]. */
data class AssistantBlock(
    val kind: Kind,
    val text: String,
    val citations: List<Int> = emptyList(),
) {
    enum class Kind { TLDR, HEADING, BULLET, PARAGRAPH }
}

data class ParsedAssistantResponse(
    val blocks: List<AssistantBlock>,
    val suggestedQuestions: List<String>,
) {
    val isEmpty: Boolean get() = blocks.isEmpty()

    /** Plain-text rendering (used for copy/share and as conversation history for follow-ups). */
    fun toPlainText(): String = blocks.joinToString("\n") { block ->
        when (block.kind) {
            AssistantBlock.Kind.TLDR -> "TL;DR: ${block.text}"
            AssistantBlock.Kind.HEADING -> "\n${block.text}"
            AssistantBlock.Kind.BULLET -> "• ${block.text}"
            AssistantBlock.Kind.PARAGRAPH -> block.text
        }
    }.trim()

    companion object {
        val EMPTY = ParsedAssistantResponse(emptyList(), emptyList())
    }
}

/**
 * Tolerant, streaming-safe parser for the lightweight Markdown dialect Focal asks models to emit:
 *
 * ```
 * TL;DR: one or two sentences [p0]
 * ## Key points
 * - point [p3][p7]
 * ## Ask next
 * ? follow-up question
 * ```
 *
 * It is re-run on the whole accumulated text for every streamed chunk (replies are small), so it
 * must never throw on partial input.
 */
object AssistantResponseParser {
    private val CITATION_GROUP = Regex("""\[\s*(?:p|¶|para(?:graph)?\s*)?\d+(?:\s*[,;]\s*(?:p|¶)?\s*\d+)*\s*]""", RegexOption.IGNORE_CASE)
    private val CITATION_NUMBER = Regex("""\d+""")
    private val BULLET_PREFIX = Regex("""^(?:[-*•]|\d{1,2}[.)])\s+""")
    private val HEADING_PREFIX = Regex("""^#{1,6}\s*""")
    private val TLDR_PREFIX = Regex("""^(?:\*\*)?\s*(?:TL;?DR|TLDR|Summary)\s*(?:\*\*)?\s*[:：]\s*(?:\*\*)?""", RegexOption.IGNORE_CASE)
    private val SUGGESTION_HEADING = Regex("""^(?:ask next|follow[- ]?up(?: questions)?|suggested questions|questions to ask)\b""", RegexOption.IGNORE_CASE)
    private val MARKDOWN_EMPHASIS = Regex("""\*\*|__|`""")
    private val MULTI_SPACE = Regex("""[ \t]{2,}""")
    private val SPACE_BEFORE_PUNCT = Regex("""\s+([.,;:!?])""")

    fun parse(rawText: String, validParaIds: Set<Int>? = null): ParsedAssistantResponse {
        if (rawText.isBlank()) return ParsedAssistantResponse.EMPTY
        val blocks = mutableListOf<AssistantBlock>()
        val suggestions = mutableListOf<String>()
        var inSuggestionSection = false
        val paragraphBuffer = StringBuilder()

        fun flushParagraph() {
            if (paragraphBuffer.isNotBlank()) {
                val (text, cites) = extractCitations(paragraphBuffer.toString(), validParaIds)
                if (text.isNotBlank()) {
                    blocks += AssistantBlock(AssistantBlock.Kind.PARAGRAPH, text, cites)
                }
            }
            paragraphBuffer.setLength(0)
        }

        for (rawLine in rawText.replace("\r\n", "\n").split('\n')) {
            val line = rawLine.trim()
            if (line.isEmpty()) {
                flushParagraph()
                continue
            }

            if (line.startsWith("?")) {
                flushParagraph()
                cleanSuggestion(line.removePrefix("?"))?.let { suggestions += it }
                continue
            }

            if (HEADING_PREFIX.containsMatchIn(line) && line.startsWith("#")) {
                flushParagraph()
                val title = stripEmphasis(line.replace(HEADING_PREFIX, "")).trimEnd(':').trim()
                inSuggestionSection = SUGGESTION_HEADING.containsMatchIn(title)
                if (!inSuggestionSection && title.isNotEmpty()) {
                    blocks += AssistantBlock(AssistantBlock.Kind.HEADING, title)
                }
                continue
            }

            // Bold-only line acting as a heading (e.g. "**Key points**")
            if (line.startsWith("**") && line.endsWith("**") && line.length in 5..80 && line.split("**").size == 3) {
                flushParagraph()
                val title = stripEmphasis(line).trimEnd(':').trim()
                inSuggestionSection = SUGGESTION_HEADING.containsMatchIn(title)
                if (!inSuggestionSection && title.isNotEmpty()) {
                    blocks += AssistantBlock(AssistantBlock.Kind.HEADING, title)
                }
                continue
            }

            val tldrMatch = TLDR_PREFIX.find(line)
            if (tldrMatch != null && tldrMatch.range.first == 0) {
                flushParagraph()
                inSuggestionSection = false
                val (text, cites) = extractCitations(line.substring(tldrMatch.range.last + 1), validParaIds)
                if (text.isNotBlank()) {
                    blocks += AssistantBlock(AssistantBlock.Kind.TLDR, text, cites)
                }
                continue
            }

            val bulletMatch = BULLET_PREFIX.find(line)
            if (bulletMatch != null) {
                flushParagraph()
                val body = line.substring(bulletMatch.range.last + 1)
                if (inSuggestionSection) {
                    cleanSuggestion(body)?.let { suggestions += it }
                } else {
                    val (text, cites) = extractCitations(body, validParaIds)
                    if (text.isNotBlank()) {
                        blocks += AssistantBlock(AssistantBlock.Kind.BULLET, text, cites)
                    }
                }
                continue
            }

            if (inSuggestionSection && line.endsWith("?")) {
                cleanSuggestion(line)?.let { suggestions += it }
                continue
            }

            if (paragraphBuffer.isNotEmpty()) paragraphBuffer.append(' ')
            paragraphBuffer.append(line)
        }
        flushParagraph()

        return ParsedAssistantResponse(
            blocks = blocks,
            suggestedQuestions = suggestions.distinct().take(4),
        )
    }

    /** Removes `[p3]`, `[p3, p7]`, `[3]` style markers and returns the cleaned text + ordered ids. */
    fun extractCitations(raw: String, validParaIds: Set<Int>? = null): Pair<String, List<Int>> {
        val ids = LinkedHashSet<Int>()
        val withoutCitations = CITATION_GROUP.replace(raw) { match ->
            CITATION_NUMBER.findAll(match.value).forEach { num ->
                num.value.toIntOrNull()?.let { id ->
                    if (validParaIds == null || id in validParaIds) ids += id
                }
            }
            ""
        }
        val cleaned = stripEmphasis(withoutCitations)
            .replace(MULTI_SPACE, " ")
            .replace(SPACE_BEFORE_PUNCT, "$1")
            .trim()
        return cleaned to ids.toList()
    }

    private fun cleanSuggestion(raw: String): String? {
        val text = stripEmphasis(CITATION_GROUP.replace(raw, ""))
            .replace(BULLET_PREFIX, "")
            .replace(MULTI_SPACE, " ")
            .trim()
            .trim('"', '“', '”')
            .trim()
        if (text.length < 4) return null
        val capped = if (text.length > 120) text.take(117).trimEnd() + "…" else text
        return if (capped.endsWith("?") || capped.endsWith("…")) capped else "$capped?"
    }

    private fun stripEmphasis(raw: String): String = raw.replace(MARKDOWN_EMPHASIS, "")
}
