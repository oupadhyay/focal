package app.focal.ai.cloud

import app.focal.ai.IndexedParagraph

/** One indexed DOM block. [tag] is the lower-case element name (`p`, `li`, `h2`, ...). */
data class PageBlock(
    val paraId: Int,
    val text: String,
    val tag: String = "p",
) {
    val isHeading: Boolean get() = tag.length == 2 && tag[0] == 'h' && tag[1] in '1'..'6'
}

/** Page snapshot handed to the cloud model, with `[pN]` ids matching `data-focal-para-id`. */
data class PageContext(
    val title: String,
    val url: String,
    val blocks: List<PageBlock>,
) {
    val validParaIds: Set<Int> by lazy { blocks.mapTo(HashSet()) { it.paraId } }

    val bodyBlocks: List<IndexedParagraph>
        get() = blocks.filterNot { it.isHeading }.map { IndexedParagraph(it.paraId, it.text) }

    val hasReadableText: Boolean get() = blocks.any { !it.isHeading && it.text.length >= 32 }
}

/**
 * Serializes a [PageContext] into a compact numbered document within a character budget.
 *
 * Headings are rendered as Markdown headings so the model sees the page's structure; every
 * block keeps its stable `[pN]` id so citations can scroll straight back to the DOM node.
 */
object PageContextFormatter {
    /** ≈ 15k tokens: comfortably inside free-tier per-minute token quotas for Gemma / Gemini. */
    const val DEFAULT_CHAR_BUDGET = 60_000

    fun format(page: PageContext, charBudget: Int = DEFAULT_CHAR_BUDGET): String {
        val sb = StringBuilder()
        sb.append("Title: ").append(page.title.ifBlank { "(untitled)" }.take(300)).append('\n')
        if (page.url.isNotBlank()) {
            sb.append("URL: ").append(page.url.take(500)).append('\n')
        }
        sb.append('\n')
        var truncated = false
        for (block in page.blocks) {
            val text = block.text.trim()
            if (text.isEmpty()) continue
            val line = if (block.isHeading) {
                val level = (block.tag[1] - '0').coerceIn(1, 4)
                "[p${block.paraId}] ${"#".repeat(level + 1)} $text\n"
            } else {
                "[p${block.paraId}] $text\n"
            }
            if (sb.length + line.length > charBudget) {
                truncated = true
                break
            }
            sb.append(line)
        }
        if (truncated) {
            sb.append("\n[Page truncated: later sections were omitted for length.]\n")
        }
        return sb.toString()
    }
}
