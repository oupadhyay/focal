package app.focal.engine.webview

import app.focal.engine.api.ReadableDocument
import app.focal.engine.api.ReaderBlock
import app.focal.engine.api.ReaderBlockKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for [ReadableDocumentParser], [unwrapEvaluateJavascriptString],
 * [ReadableDocument] semantic blocks, and [FOCAL_EXTRACT_READABLE_JS] extraction invariants.
 */
class ReadableDocumentParserTest {

    @Test
    fun unwrapEvaluateJavascriptString_handlesNullBlankRawEscapesAndSurrogateEmoji() {
        assertEquals("{}", unwrapEvaluateJavascriptString(null))
        assertEquals("{}", unwrapEvaluateJavascriptString(""))
        assertEquals("{}", unwrapEvaluateJavascriptString("   "))
        assertEquals("{}", unwrapEvaluateJavascriptString("null"))
        assertEquals("""{"ok":true}""", unwrapEvaluateJavascriptString("""{"ok":true}"""))

        // Single-level WebView evaluateJavascript string literal with escaped quotes, newlines, and UTF-16 surrogate pair 😀 (\uD83D\uDE00)
        val raw = "\"{\\\"title\\\":\\\"Hello \\\\\\\"World\\\\\\\"\\\\nLine 2 \\uD83D\\uDE00\\\"}\""
        val unwrapped = unwrapEvaluateJavascriptString(raw)
        assertEquals("{\"title\":\"Hello \\\"World\\\"\\nLine 2 😀\"}", unwrapped)

        // Nested JSON \uD83D\uDE00 escape inside inner JSON decoded cleanly by ReadableDocumentParser.parse()
        val nestedSurrogateDoc = ReadableDocumentParser.parse(
            rawEvalResult = quoteAsJsString("""{"title":"Emoji \uD83D\uDE00","blocks":[{"kind":"PARAGRAPH","text":"Hello \uD83D\uDE00"}]}"""),
            url = "https://emoji.example/",
            fallbackTitle = "",
            fallbackSiteName = "emoji.example",
        )
        assertEquals("Emoji 😀", nestedSurrogateDoc.title)
        assertEquals("Hello 😀", nestedSurrogateDoc.blocks.single().text)

        // Malformed quoted string safely falls back to "{}"
        assertEquals("{}", unwrapEvaluateJavascriptString("\"unterminated\\"))
        assertEquals("{}", unwrapEvaluateJavascriptString("\"bad\\xescape\""))
    }

    @Test
    fun parse_extractsTypedSemanticBlocksDeduplicatesLeadingH1AndPopulatesLegacyParagraphs() {
        val innerJson = """
            {
              "title": "Understanding Modern Browsers — Example Tech",
              "byline": "Ada Lovelace",
              "siteName": "Example Tech",
              "blocks": [
                {"kind": "HEADING_1", "text": "Understanding Modern Browsers"},
                {"kind": "HEADING_2", "text": "Rendering Pipeline"},
                {"kind": "PARAGRAPH", "text": "Modern mobile browsers split layout, paint, and GPU compositing across dedicated threads to stay locked at 120Hz without dropping frames during gestures."},
                {"kind": "QUOTE", "text": "Simplicity is prerequisite for reliability."},
                {"kind": "HEADING_3", "text": "Key Steps"},
                {"kind": "ORDERED_LIST_ITEM", "text": "Parse HTML", "orderIndex": 1},
                {"kind": "ORDERED_LIST_ITEM", "text": "Build layout tree", "orderIndex": 2},
                {"kind": "LIST_ITEM", "text": "2 eggs"},
                {"kind": "HEADING_1", "text": "Second Major Section"}
              ]
            }
        """.trimIndent()
        val evalEncoded = quoteAsJsString(innerJson)

        val doc = ReadableDocumentParser.parse(
            rawEvalResult = evalEncoded,
            url = "https://example.tech/browsers",
            fallbackTitle = "Fallback",
            fallbackSiteName = "example.tech",
        )

        assertEquals("Understanding Modern Browsers — Example Tech", doc.title)
        assertEquals("Ada Lovelace", doc.byline)
        assertEquals("Example Tech", doc.siteName)

        // Leading H1 matching title prefix was deduplicated; later H1 is preserved
        assertEquals(8, doc.blocks.size)
        assertEquals(
            listOf(
                ReaderBlock(ReaderBlockKind.HEADING_2, "Rendering Pipeline"),
                ReaderBlock(
                    ReaderBlockKind.PARAGRAPH,
                    "Modern mobile browsers split layout, paint, and GPU compositing across dedicated threads to stay locked at 120Hz without dropping frames during gestures.",
                ),
                ReaderBlock(ReaderBlockKind.QUOTE, "Simplicity is prerequisite for reliability."),
                ReaderBlock(ReaderBlockKind.HEADING_3, "Key Steps"),
                ReaderBlock(ReaderBlockKind.ORDERED_LIST_ITEM, "Parse HTML", orderIndex = 1),
                ReaderBlock(ReaderBlockKind.ORDERED_LIST_ITEM, "Build layout tree", orderIndex = 2),
                ReaderBlock(ReaderBlockKind.LIST_ITEM, "2 eggs"),
                ReaderBlock(ReaderBlockKind.HEADING_1, "Second Major Section"),
            ),
            doc.blocks,
        )
        assertEquals(doc.blocks, doc.effectiveBlocks)
        assertEquals("1. Parse HTML", doc.paragraphs[4])
        assertEquals("2. Build layout tree", doc.paragraphs[5])
        assertEquals("• 2 eggs", doc.paragraphs[6])
        assertTrue("Structured article with >= 240 chars should be substantive", doc.isSubstantive)
        assertEquals(1, doc.estimatedReadMinutes)
    }

    @Test
    fun parse_fallsBackCleanlyToLegacyParagraphsOnlyPayloadAndPositionalConstructorCompat() {
        val legacyJson = """
            {
              "title": "Legacy Article",
              "byline": "",
              "siteName": "",
              "paragraphs": [
                "First legacy paragraph with plenty of characters to verify backward compatibility across saved tests.",
                "Second legacy paragraph ensuring substantive article length is still computed accurately without a blocks array."
              ]
            }
        """.trimIndent()

        val doc = ReadableDocumentParser.parse(
            rawEvalResult = quoteAsJsString(legacyJson),
            url = "https://legacy.example/post",
            fallbackTitle = "Fallback Title",
            fallbackSiteName = "legacy.example",
        )

        assertEquals("Legacy Article", doc.title)
        assertNull(doc.byline)
        assertEquals("legacy.example", doc.siteName)
        assertEquals(2, doc.blocks.size)
        assertTrue(doc.blocks.all { it.kind == ReaderBlockKind.PARAGRAPH })
        assertEquals(doc.paragraphs, doc.blocks.map { it.text })

        // Verify positional 6-argument constructor still compiles and derives effectiveBlocks cleanly
        val positional = ReadableDocument(
            "https://example.com/a",
            "Title",
            null,
            "example.com",
            listOf("Alpha paragraph text.", "Beta paragraph text."),
            2,
        )
        assertEquals(2, positional.effectiveBlocks.size)
        assertEquals(ReaderBlockKind.PARAGRAPH, positional.effectiveBlocks[0].kind)
        assertFalse(positional.isSubstantive)
    }

    @Test
    fun parse_handlesMalformedPayloadGracefullyAndComputesReadMinutes() {
        val broken = ReadableDocumentParser.parse(
            rawEvalResult = "not-json{",
            url = "https://broken.example/x",
            fallbackTitle = "",
            fallbackSiteName = "broken.example",
        )
        assertEquals("broken.example", broken.title)
        assertTrue(broken.blocks.isEmpty())
        assertTrue(broken.paragraphs.isEmpty())
        assertEquals(1, broken.estimatedReadMinutes)

        // ~450 words -> 2 minutes at 215 wpm
        val longText = (1..450).joinToString(" ") { "word$it" }
        val longDoc = ReadableDocumentParser.parse(
            rawEvalResult = quoteAsJsString("""{"title":"Long","blocks":[{"kind":"PARAGRAPH","text":"$longText"}]}"""),
            url = "https://long.example/read",
            fallbackTitle = "Long",
            fallbackSiteName = "long.example",
        )
        assertEquals(2, longDoc.estimatedReadMinutes)
    }

    @Test
    fun extractReadableJs_containsRequiredExtractionFixesAndBalancedSyntax() {
        val js = FOCAL_EXTRACT_READABLE_JS
        assertTrue("Must include .entry-content root candidate", js.contains(".entry-content"))
        assertTrue("Must emit typed blocks array", js.contains("blocks: blocks"))
        assertTrue("Must handle blockquote with nested p", js.contains("el.closest('blockquote')") && js.contains("kind: 'QUOTE'"))
        assertTrue("Must skip redundant p inside li", js.contains("el.closest('li')"))
        assertTrue("Must extract parent li own text without nested ul/ol duplication", js.contains("extractOwnLiText"))
        assertTrue("Must track ordered list counters with start & value support", js.contains("ORDERED_LIST_ITEM") && js.contains("orderIndex"))
        assertTrue("Must allow short list items (>= 2 chars)", js.contains("if (t.length < 2) return;"))
        assertTrue("Must deduplicate leading h1 matching title", js.contains("normResolvedTitle") && js.contains("blocks.length === 0"))
    }

    private fun quoteAsJsString(raw: String): String {
        val sb = StringBuilder(raw.length + 16)
        sb.append('"')
        for (ch in raw) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
