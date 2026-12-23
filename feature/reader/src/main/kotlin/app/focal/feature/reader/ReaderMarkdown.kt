package app.focal.feature.reader

import app.focal.engine.api.ReadableDocument
import app.focal.engine.api.ReaderBlock
import app.focal.engine.api.ReaderBlockKind

/** Converts a Reader article to Markdown for notes apps. */
internal object ReaderMarkdown {

    private val inlineSyntax = Regex("""([\\`*_\[\]<])""")
    private val leadingSyntax = Regex("""^(#{1,6}(?=\s)|[-+>]|\d+(?=[.)]\s))""")

    fun format(document: ReadableDocument): String = buildString {
        append("# ").append(escape(document.title)).append("\n\n")
        document.byline?.takeIf { it.isNotBlank() }?.let { append(escape(it)).append("\n\n") }
        if (document.url.isNotBlank()) append('<').append(document.url).append(">\n\n")
        val blocks = document.effectiveBlocks
        blocks.forEachIndexed { index, block ->
            append(line(block))
            val staysInList = block.isListItem && blocks.getOrNull(index + 1)?.kind == block.kind
            append(if (staysInList) "\n" else "\n\n")
        }
    }.trimEnd() + "\n"

    private val ReaderBlock.isListItem: Boolean
        get() = kind == ReaderBlockKind.LIST_ITEM || kind == ReaderBlockKind.ORDERED_LIST_ITEM

    private fun line(block: ReaderBlock): String {
        val text = escape(block.text)
        return when (block.kind) {
            // The title is the only first-level heading.
            ReaderBlockKind.HEADING_1, ReaderBlockKind.HEADING_2 -> "## $text"
            ReaderBlockKind.HEADING_3 -> "### $text"
            ReaderBlockKind.QUOTE -> text.lines().joinToString("\n") { "> $it" }
            ReaderBlockKind.LIST_ITEM -> "- $text"
            ReaderBlockKind.ORDERED_LIST_ITEM -> "${block.orderIndex ?: 1}. $text"
            ReaderBlockKind.PARAGRAPH -> text
        }
    }

    private fun escape(raw: String): String = raw.trim().lines().joinToString("\n") { line ->
        val inline = inlineSyntax.replace(line.trim()) { "\\" + it.value }
        leadingSyntax.replace(inline) { match ->
            if (match.value.first().isDigit()) match.value + "\\" else "\\" + match.value
        }
    }
}
