package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import org.commonmark.node.Link
import org.commonmark.node.SourceSpan
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.rycerz.wpisnik.ui.theme.wpisnikColors

class MarkdownStyleTest {
    private val scheme = wpisnikColors(dark = false, dynamic = null)

    // D.11's styles, written from the brief's values.
    private val mark = SpanStyle(color = scheme.onSurfaceVariant)
    private val bold = SpanStyle(fontWeight = FontWeight.Bold)
    private val italic = SpanStyle(fontStyle = FontStyle.Italic)
    private val heading = SpanStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold)
    private val tags = SpanStyle(color = scheme.primary)

    private fun plain() = composerStyle(scheme, formatted = false, DrawnPictures(emptySet(), Density(1f)))

    private data class S(val start: Int, val end: Int, val style: SpanStyle)

    private val order = compareBy<S>({ it.start }, { it.end }, { it.style.hashCode() })

    /**
     * Runs [transformation] on a real text field buffer, as the field does on every keystroke. Asserts that the text is
     * unchanged unit for unit and that no style starts or ends inside a surrogate pair; returns the styles added.
     */
    private fun styled(text: String, transformation: OutputTransformation = plain()): List<S> {
        val state = TextFieldState(text)
        var seen = emptyList<S>()
        state.edit {
            with(transformation) { transformOutput() }
            assertEquals(text, toString())
            seen = getSpanStyles(TextRange(0, length)).map {
                val range = it.textRange
                S(range.start, range.end, it.spanStyle)
            }
        }
        val after = state.text.toString()
        assertEquals(text, after)
        assertArrayEquals(text.toCharArray(), after.toCharArray())
        for (s in seen) {
            assertTrue("$s in ${text.length}", s.start in 0 until s.end && s.end <= text.length)
            assertFalse("$s starts inside a pair", splitsPair(text, s.start))
            assertFalse("$s ends inside a pair", splitsPair(text, s.end))
        }
        return seen.sortedWith(order)
    }

    private fun splitsPair(text: String, at: Int) =
        at in 1 until text.length && text[at - 1].isHighSurrogate() && text[at].isLowSurrogate()

    private fun assertStyles(text: String, vararg expected: S) =
        assertEquals(text.take(40), expected.sortedWith(order), styled(text))

    @Test fun bold() {
        assertStyles("A **bold** word", S(2, 10, bold), S(2, 4, mark), S(8, 10, mark))
        assertStyles("__bold__", S(0, 8, bold), S(0, 2, mark), S(6, 8, mark))
    }

    @Test fun italic() {
        assertStyles("An *italic* and _this_",
            S(3, 11, italic), S(3, 4, mark), S(10, 11, mark), S(16, 22, italic), S(16, 17, mark), S(21, 22, mark))
    }

    @Test fun boldInsideItalic() {
        assertStyles("***both***", S(0, 10, italic), S(0, 1, mark), S(9, 10, mark), S(1, 9, bold), S(1, 3, mark),
            S(7, 9, mark))
    }

    @Test fun heading() {
        assertStyles("## Rain *here*\n\nText", S(0, 14, heading), S(0, 2, mark), S(8, 14, italic), S(8, 9, mark),
            S(13, 14, mark))
        assertStyles("# Rain #", S(0, 8, heading), S(0, 1, mark), S(7, 8, mark))
        assertStyles("  # x #  ", S(0, 9, heading), S(2, 3, mark), S(6, 7, mark))
        assertStyles("# Rain#", S(0, 7, heading), S(0, 1, mark))                // "Rain#" is the heading's text
        assertStyles("# #", S(0, 3, heading), S(0, 1, mark), S(2, 3, mark))      // an empty heading with a closing #
        assertStyles("Rain\n====", S(0, 4, heading), S(5, 9, heading), S(5, 9, mark))
        assertStyles("#a\n---", S(0, 2, heading), S(3, 6, heading), S(3, 6, mark))
    }

    @Test fun link() {
        assertStyles("See [the bridge](https://example.org/b \"Bridge\") now", S(4, 5, mark), S(15, 48, mark))
        assertStyles("<https://example.org>", S(0, 1, mark), S(20, 21, mark))
        assertStyles("![a rose](rose.png)", S(0, 2, mark), S(8, 19, mark))
        assertStyles("[b]: https://example.org\n\nSee [b]", S(0, 24, mark), S(30, 31, mark), S(32, 33, mark))
        assertStyles("[*a*](https://example.org)", S(0, 1, mark), S(1, 4, italic), S(1, 2, mark), S(3, 4, mark),
            S(4, 26, mark))
        assertStyles("[a\nb](https://example.org)", S(0, 1, mark), S(4, 26, mark))
        assertStyles("[a](\nhttps://example.org)", S(0, 1, mark), S(2, 4, mark), S(5, 25, mark))
    }

    @Test fun emptyLabelsAreAllMarks() {
        assertStyles("[](https://example.org)", S(0, 1, mark), S(1, 23, mark))
        assertStyles("![](rose.png)", S(0, 2, mark), S(2, 13, mark))
        assertStyles("#", S(0, 1, heading), S(0, 1, mark))
    }

    /** A label whose end no source span gives is never taken for a mark: only the opening bracket is known. */
    @Test fun anUnmappedLabelEndIsNoMark() {
        // The label ends in a hard line break, a node without a source span.
        assertStyles("[a  \n](https://example.org)", S(0, 1, mark))
    }

    @Test fun hashtagBlock() {
        assertStyles("Rain.\n\n#bridge #rain\n", S(7, 20, tags))
        assertStyles("#bridge #rain", S(0, 13, tags))
        assertStyles("Rain.\n\n#bridge\n#rain  \n\n", S(7, 20, tags))
        assertStyles("Rain #bridge #rain")                                  // prose, not a block
        assertStyles("# Rain\n#bridge", S(0, 6, heading), S(0, 1, mark))    // right under a heading: not set apart
        assertStyles("Rain.\n\n#bridge c++")
    }

    @Test fun otherMarks() {
        assertStyles("Say `hello there` now", S(4, 5, mark), S(16, 17, mark))
        assertStyles("``a ` b``", S(0, 2, mark), S(7, 9, mark))
        assertStyles("> Rain\n> more", S(0, 1, mark), S(7, 8, mark))
        assertStyles("> a\n> > b\nc", S(0, 1, mark), S(4, 5, mark), S(6, 7, mark))   // "c" continues lazily
        assertStyles("- one\n- two", S(0, 1, mark), S(6, 7, mark))
        assertStyles("- > a\n  > b", S(0, 1, mark), S(2, 3, mark), S(8, 9, mark))
        assertStyles("1. one", S(0, 2, mark))
        assertStyles("Rain\n\n***\n\nMore", S(6, 9, mark))
        assertStyles("```kt\nval a = 1\n```", S(0, 5, mark), S(16, 19, mark))
        assertStyles("```kt\nval a = 1", S(0, 5, mark))                    // never closed
    }

    /** D.11 names no style for these: they keep the field's own. */
    @Test fun escapesHardBreaksAndHtmlGetNoStyle() {
        assertStyles("\\*not italic\\* and a break  \nhere")
        assertStyles("a\\\nb")
        assertStyles("<div>\n**x**\n</div>")
        assertStyles("<b>x</b> and <i>y</i>")
    }

    @Test fun surrogatePairsAndCombiningMarks() {
        assertStyles("**Deszcz \uD83C\uDF27\uFE0F pada**", S(0, 19, bold), S(0, 2, mark), S(17, 19, mark))
        assertStyles("_Zo\u0301lw_", S(0, 7, italic), S(0, 1, mark), S(6, 7, mark))
        assertStyles("\uD83C\uDF27 [\uD83C\uDF27](https://example.org)", S(3, 4, mark), S(6, 28, mark))
        val block = "Ra\u0301in \uD83C\uDF27.\n\n#\uD835\uDC1Abc #z\u0307o\u0301\u0142w"
        assertStyles(block, S(11, block.length, tags))
    }

    @Test fun lineEndingsAndTabs() {
        assertStyles("Rain\r\n\r\n**b**", S(8, 13, bold), S(8, 10, mark), S(11, 13, mark))
        assertStyles("Rain\r**b**\r\r#bridge", S(5, 10, bold), S(5, 7, mark), S(8, 10, mark), S(12, 19, tags))
        assertStyles("-\t**a**", S(0, 1, mark), S(2, 7, bold), S(2, 4, mark), S(5, 7, mark))
    }

    @Test fun malformedText() {
        for (text in listOf("", "**", "*a", "**a", "[a](", "[a]( b", "<", "![", "\r", "\n\n\n", "\t", "\uD83D",
            "\uDE00", "#bridge #", "_\uD83D\uDE00")) {
            assertStyles(text)
        }
        assertStyles("```", S(0, 3, mark))
        assertStyles("> ", S(0, 1, mark))
        assertStyles("* * *x", S(0, 1, mark), S(2, 3, mark))
        assertStyles("\u0000**x**", S(1, 6, bold), S(1, 3, mark), S(4, 6, mark))
        assertStyles("\uDE00**x**", S(1, 6, bold), S(1, 3, mark), S(4, 6, mark))
        assertStyles("a\uD83D**b**", S(2, 7, bold), S(2, 4, mark), S(5, 7, mark))
    }

    @Test fun pathologicalText() {
        for (text in listOf("a".repeat(20_000), "*a ".repeat(7_000), "[".repeat(20_000), "[a](".repeat(5_000),
            "\uD83D\uDE00".repeat(10_000), "#".repeat(20_000), "\uD83D".repeat(20_000))) {
            assertStyles(text)
        }
        // commonmark nests containers at most 100 deep; the markers of those are known.
        assertStyles(">".repeat(20_000) + " x", *Array(100) { S(it, it + 1, mark) })
        assertStyles("- ".repeat(10_000) + "x", *Array(50) { S(2 * it, 2 * it + 1, mark) })
        assertStyles("`".repeat(20_000), S(0, 20_000, mark))                         // an opening fence
        // commonmark pairs the innermost 100 openers: bold k runs from 19 600 + 4k to 20 201 - 2k.
        val nested = "**a ".repeat(5_000) + "b" + "**".repeat(5_000)
        val expected = (0 until 100).flatMap { k ->
            val start = 19_600 + 4 * k
            val end = 20_201 - 2 * k
            listOf(S(start, end, bold), S(start, start + 2, mark), S(end - 2, end, mark))
        }
        assertEquals(300, expected.toSet().size)
        assertStyles(nested, *expected.toTypedArray())
    }

    /** One block quote of 5 000 short lines: every line's marker, in one pass over the quote's lines. */
    @Test fun longQuoteIsStyled() {
        val text = "> x\n".repeat(5_000)
        assertEquals(20_000, text.length)
        assertStyles(text, *Array(5_000) { S(4 * it, 4 * it + 1, mark) })
    }

    /** A long post is styled in one pass; only that it finishes and leaves the text alone is asserted of its time. */
    @Test fun longPostIsStyled() {
        val paragraph = "## Rain *over* the bridge\n\nSome **bold** words, a [link](https://example.org/rain) " +
            "and `code`, \uD83C\uDF27\uFE0F and Zo\u0301lw.\n\n> A quote\n\n- an item\n\n"
        val text = paragraph.repeat(20_000 / paragraph.length + 1) + "#bridge #rain"
        assertTrue(text.length >= 20_000)
        val spans = styled(text)
        assertEquals(S(text.length - 13, text.length, tags), spans.last { it.style == tags })
        val first = listOf(S(0, 25, heading), S(0, 2, mark), S(8, 14, italic), S(8, 9, mark), S(13, 14, mark),
            S(32, 40, bold), S(32, 34, mark), S(38, 40, mark), S(50, 51, mark), S(55, 82, mark), S(87, 88, mark),
            S(92, 93, mark))
        assertEquals(first.sortedWith(order), spans.filter { it.end <= 93 })
        val repeats = text.length / paragraph.length
        assertEquals(repeats, spans.count { it.style == heading })
        assertEquals(repeats, spans.count { it.style == bold })
        assertEquals(repeats, spans.count { it.style == italic })
    }

    /** One transformation kept across texts of the same length styles each by its own markup. */
    @Test fun aKeptTransformationStylesEachText() {
        val kept = plain()
        assertEquals(listOf(S(0, 6, bold), S(0, 2, mark), S(4, 6, mark)).sortedWith(order), styled("**ab** cd", kept))
        assertEquals(listOf(S(3, 9, bold), S(3, 5, mark), S(7, 9, mark)).sortedWith(order), styled("ab **cd**", kept))
        assertEquals(listOf(S(0, 6, bold), S(0, 2, mark), S(4, 6, mark)).sortedWith(order), styled("**ab** cd", kept))
        assertEquals(kept, plain())
    }

    /** Styling and suggestions share one parse of a text; a cursor move, suggestion or new instance parse nothing. */
    @Test fun oneParseServesStylingAndSuggestions() {
        val text = "Rain.\n\n#bridge #r"
        val before = markdownParses.get()
        styled(text)
        assertEquals(listOf("rain"), suggestTags(text, text.length, listOf("rain")))
        assertEquals(emptyList<String>(), suggestTags(text, 3, listOf("rain")))
        applyTag(text, text.length, "rain")
        styled(text)
        styled(text, plain())
        assertEquals(1, markdownParses.get() - before)
        styled("Other text")
        styled(text)
        assertEquals(3, markdownParses.get() - before)          // one text is kept: the other evicts it
    }

    private val parser = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build()

    private fun link(text: String) = parser.parse(text).firstChild.firstChild as Link

    private fun marks(text: String, change: (Link) -> Unit = {}): List<MarkdownSpan> {
        val document = parser.parse(text)
        change(document.firstChild.firstChild as Link)
        return markdownSpans(text, document).filter { it.role == MarkdownRole.Mark }.sortedBy { it.start }
    }

    /**
     * The label's closing bracket is marked only where its place is certain: the last child's spans map whole, and
     * the bracket closes the link (an address, a reference or the link's end follows). Here the trees are changed by
     * hand, since the parser itself maps these labels whole.
     */
    @Test fun aPartialLabelEndIsNoMark() {
        val text = "[a[b]c](u)"
        assertEquals(listOf(MarkdownSpan(MarkdownRole.Mark, 0, 1), MarkdownSpan(MarkdownRole.Mark, 6, 10)), marks(text))
        val opening = listOf(MarkdownSpan(MarkdownRole.Mark, 0, 1))
        // A partial last child that ends before the inner bracket.
        assertEquals(opening, marks(text) { it.lastChild.sourceSpans = listOf(SourceSpan.of(0, 1, 1, 3)) })
        // A span clipped at the line's end.
        assertEquals(opening, marks(text) { it.lastChild.sourceSpans = listOf(SourceSpan.of(0, 1, 1, 50)) })
        // A span on a line the text does not have, next to a whole one.
        assertEquals(opening, marks(text) {
            it.lastChild.sourceSpans = listOf(SourceSpan.of(0, 1, 1, 5), SourceSpan.of(4, 0, 30, 1))
        })
        // A last child without any span.
        assertEquals(opening, marks(text) { it.lastChild.sourceSpans = emptyList() })
        assertEquals(link(text).lastChild.sourceSpans, listOf(SourceSpan.of(0, 1, 1, 5)))
    }
}
