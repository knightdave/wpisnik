package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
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

    private data class S(val start: Int, val end: Int, val style: SpanStyle)

    private val order = compareBy<S>({ it.start }, { it.end }, { it.style.hashCode() })

    /**
     * Runs the transformation on a real text field buffer, as the field does on every keystroke. Asserts that the text
     * is unchanged unit for unit and that no style starts or ends inside a surrogate pair; returns the styles added.
     */
    private fun styled(text: String): List<S> {
        val state = TextFieldState(text)
        var seen = emptyList<S>()
        state.edit {
            with(markdownStyle(scheme)) { transformOutput() }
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
        assertEquals(text, expected.sortedWith(order), styled(text))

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
        assertStyles("## Rain *here*\n\nText", S(0, 14, heading), S(0, 3, mark), S(8, 14, italic), S(8, 9, mark),
            S(13, 14, mark))
        assertStyles("# Rain #", S(0, 8, heading), S(0, 2, mark), S(6, 8, mark))
        assertStyles("Rain\n====", S(0, 4, heading), S(5, 9, heading), S(5, 9, mark))
    }

    @Test fun link() {
        assertStyles("See [the bridge](https://example.org/b \"Bridge\") now", S(4, 5, mark), S(15, 48, mark))
        assertStyles("<https://example.org>", S(0, 1, mark), S(20, 21, mark))
        assertStyles("![a rose](rose.png)", S(0, 2, mark), S(8, 19, mark))
        assertStyles("[b]: https://example.org\n\nSee [b]", S(0, 24, mark), S(30, 31, mark), S(32, 33, mark))
    }

    @Test fun hashtagBlock() {
        assertStyles("Rain.\n\n#bridge #rain\n", S(7, 20, tags))
        assertStyles("#bridge #rain", S(0, 13, tags))
        assertStyles("Rain.\n\n#bridge\n#rain  \n\n", S(7, 20, tags))
        assertStyles("Rain #bridge #rain")                                  // prose, not a block
        assertStyles("# Rain\n#bridge", S(0, 6, heading), S(0, 2, mark))    // right under a heading: not set apart
        assertStyles("Rain.\n\n#bridge c++")
    }

    @Test fun otherMarks() {
        assertStyles("Use `ls -l` here", S(4, 5, mark), S(10, 11, mark))
        assertStyles("``a ` b``", S(0, 2, mark), S(7, 9, mark))
        assertStyles("> Rain\n> more", S(0, 2, mark), S(7, 9, mark))
        assertStyles("- one\n- two", S(0, 2, mark), S(6, 8, mark))
        assertStyles("1. one", S(0, 3, mark))
        assertStyles("Rain\n\n***\n\nMore", S(6, 9, mark))
        assertStyles("```kt\nval a = 1\n```", S(0, 5, mark), S(16, 19, mark))
        assertStyles("```kt\nval a = 1", S(0, 5, mark))                    // never closed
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
        assertStyles("-\t**a**", S(0, 2, mark), S(2, 7, bold), S(2, 4, mark), S(5, 7, mark))
    }

    @Test fun malformedTextGetsNoStyleAndNeverThrows() {
        for (text in listOf("", "**", "*a", "**a", "[a](", "[a]( b", "```", "> ", "<", "![", "\r", "\n\n\n", "\t",
            "\uD83D", "\uDE00", "#bridge #", "* * *x", "_\uD83D\uDE00")) {
            styled(text)
        }
        assertStyles("")
        assertStyles("**")
        assertStyles("*a")
        assertStyles("[a](")
        assertStyles("#", S(0, 1, heading), S(0, 1, mark))
        assertStyles("\u0000**x**", S(1, 6, bold), S(1, 3, mark), S(4, 6, mark))
        assertStyles("\uDE00**x**", S(1, 6, bold), S(1, 3, mark), S(4, 6, mark))
        assertStyles("a\uD83D**b**", S(2, 7, bold), S(2, 4, mark), S(5, 7, mark))
    }

    @Test fun pathologicalTextNeverThrows() {
        for (text in listOf("a".repeat(20_000), "*a ".repeat(7_000), ">".repeat(20_000) + " x", "[".repeat(20_000),
            "[a](".repeat(5_000), "**a ".repeat(5_000) + "b" + "**".repeat(5_000), "- ".repeat(10_000) + "x",
            "`".repeat(20_000), "\uD83D\uDE00".repeat(10_000), "#".repeat(20_000), "\uD83D".repeat(20_000))) {
            styled(text)
        }
    }

    /** A long post is styled in one pass; only that it finishes and leaves the text alone is asserted. */
    @Test fun longPostIsStyled() {
        val paragraph = "## Rain *over* the bridge\n\nSome **bold** words, a [link](https://example.org/rain) " +
            "and `code`, \uD83C\uDF27\uFE0F and Zo\u0301lw.\n\n> A quote\n\n- an item\n\n"
        val text = paragraph.repeat(20_000 / paragraph.length + 1) + "#bridge #rain"
        assertTrue(text.length >= 20_000)
        val spans = styled(text)
        assertEquals(S(text.length - 13, text.length, tags), spans.last { it.style == tags })
    }
}
