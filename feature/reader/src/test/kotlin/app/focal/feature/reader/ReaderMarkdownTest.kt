package app.focal.feature.reader

import app.focal.engine.api.ReadableDocument
import app.focal.engine.api.ReaderBlock
import app.focal.engine.api.ReaderBlockKind
import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderMarkdownTest {

    private fun document(vararg blocks: ReaderBlock, byline: String? = null) = ReadableDocument(
        url = "https://example.com/a",
        title = "Title",
        byline = byline,
        siteName = null,
        paragraphs = emptyList(),
        estimatedReadMinutes = 1,
        blocks = blocks.toList(),
    )

    @Test
    fun format_keepsHeadingsListsAndQuotes() {
        val markdown = ReaderMarkdown.format(
            document(
                ReaderBlock(ReaderBlockKind.HEADING_2, "Part"),
                ReaderBlock(ReaderBlockKind.LIST_ITEM, "one"),
                ReaderBlock(ReaderBlockKind.LIST_ITEM, "two"),
                ReaderBlock(ReaderBlockKind.ORDERED_LIST_ITEM, "third", orderIndex = 3),
                ReaderBlock(ReaderBlockKind.QUOTE, "said\nso"),
                ReaderBlock(ReaderBlockKind.PARAGRAPH, "End."),
                byline = "By A",
            ),
        )
        assertEquals(
            "# Title\n\nBy A\n\n<https://example.com/a>\n\n## Part\n\n- one\n- two\n\n3. third\n\n> said\n> so\n\nEnd.\n",
            markdown,
        )
    }

    @Test
    fun format_escapesTextThatLooksLikeMarkdown() {
        val markdown = ReaderMarkdown.format(
            document(
                ReaderBlock(ReaderBlockKind.PARAGRAPH, "use snake_case and a*b [x] <b>"),
                ReaderBlock(ReaderBlockKind.PARAGRAPH, "# not a heading"),
                ReaderBlock(ReaderBlockKind.PARAGRAPH, "1984. A novel"),
                ReaderBlock(ReaderBlockKind.PARAGRAPH, "- not a list"),
                ReaderBlock(ReaderBlockKind.PARAGRAPH, "#hashtag"),
            ),
        )
        assertEquals(
            "# Title\n\n<https://example.com/a>\n\nuse snake\\_case and a\\*b \\[x\\] \\<b>\n\n" +
                "\\# not a heading\n\n1984\\. A novel\n\n\\- not a list\n\n#hashtag\n",
            markdown,
        )
    }
}
