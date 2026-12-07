package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.commonmark.node.BlockQuote
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import pl.rycerz.wpisnik.core.post.PostRules
import pl.rycerz.wpisnik.ui.theme.WpisnikTypography

/**
 * D.11's style-only transformation of the composer's text: it adds styles and never changes a character. Markdown
 * marks are [ColorScheme.onSurfaceVariant], bold is weight 700, italic the italic face, a heading line 20 sp and weight
 * 700, and the paragraph of hashtags at the end [ColorScheme.primary]. Link text keeps the field's colour.
 */
fun markdownStyle(scheme: ColorScheme): OutputTransformation = MarkdownStyle(scheme)

private class MarkdownStyle(private val scheme: ColorScheme) : OutputTransformation {
    private val mark = SpanStyle(color = scheme.onSurfaceVariant)
    private val strong = SpanStyle(fontWeight = FontWeight.Bold)
    private val emphasis = SpanStyle(fontStyle = FontStyle.Italic)
    // The heading of the text is the serif title role: 20 sp, weight 700; the field keeps its 28 sp line height.
    private val heading = SpanStyle(fontSize = WpisnikTypography.titleLarge.fontSize,
        fontWeight = WpisnikTypography.titleLarge.fontWeight)
    private val tags = SpanStyle(color = scheme.primary)

    /** The spans of the text styled last: a cursor move or a second layout of the same text does not parse again. */
    @Volatile private var last: Pair<String, List<MarkdownSpan>>? = null

    override fun TextFieldBuffer.transformOutput() {
        val text = toString()
        val cached = last
        val spans = if (cached != null && cached.first == text) cached.second else markdownSpans(text).also {
            last = text to it
        }
        for (span in spans) {
            val style = when (span.role) {
                MarkdownRole.Mark -> mark
                MarkdownRole.Strong -> strong
                MarkdownRole.Emphasis -> emphasis
                MarkdownRole.Heading -> heading
                MarkdownRole.Tags -> tags
            }
            addStyle(style, span.start, span.end)
        }
    }

    override fun equals(other: Any?) = other is MarkdownStyle && other.scheme == scheme

    override fun hashCode() = scheme.hashCode()
}

internal enum class MarkdownRole { Mark, Strong, Emphasis, Heading, Tags }

/** A style for the UTF-16 units [start] until [end] of the text; never empty, never splitting a surrogate pair. */
internal data class MarkdownSpan(val role: MarkdownRole, val start: Int, val end: Int)

private val styleParser = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build()

/**
 * The styles of [text] from one Markdown parse with source spans. The hashtag block is the one that
 * [PostRules.splitHashtags] finds (with a parse of its own), asked only when the last block is a paragraph holding a
 * `#`. A text that cannot be parsed gets no style.
 */
internal fun markdownSpans(text: String): List<MarkdownSpan> = try {
    SpanFinder(text).find()
} catch (_: RuntimeException) {
    emptyList()
} catch (_: StackOverflowError) {
    emptyList()
}

private class SpanFinder(private val text: String) {
    private val out = mutableListOf<MarkdownSpan>()
    private val lineStarts = lineStarts(text)

    fun find(): List<MarkdownSpan> {
        val document = styleParser.parse(text)
        walk(document)
        val last = document.lastChild
        if (last is Paragraph && ranges(last).any { (start, end) -> (start until end).any { text[it] == '#' } }) {
            hashtagBlock()
        }
        return out
    }

    /** Pre-order walk without recursion, so no text can exhaust the stack. */
    private fun walk(root: Node) {
        var node: Node = root.firstChild ?: return
        while (true) {
            visit(node)
            val child = node.firstChild
            if (child != null) {
                node = child
                continue
            }
            var up: Node = node
            while (up.next == null) {
                up = up.parent ?: return
                if (up === root) return
            }
            node = up.next
        }
    }

    private fun visit(node: Node) {
        when (node) {
            is Heading -> {
                add(MarkdownRole.Heading, ranges(node))
                marksAround(node)
            }
            is StrongEmphasis -> {
                add(MarkdownRole.Strong, ranges(node))
                marksAround(node)
            }
            is Emphasis -> {
                add(MarkdownRole.Emphasis, ranges(node))
                marksAround(node)
            }
            is Link, is Image, is BlockQuote, is ListItem -> marksAround(node)
            is ThematicBreak, is LinkReferenceDefinition -> add(MarkdownRole.Mark, ranges(node))
            is FencedCodeBlock -> {
                val lines = ranges(node)
                lines.firstOrNull()?.let { add(MarkdownRole.Mark, listOf(it)) }
                if (node.closingFenceLength != null && lines.size > 1) add(MarkdownRole.Mark, listOf(lines.last()))
            }
            is Code -> codeMarks(ranges(node))
        }
    }

    /** The backtick runs that open and close an inline code span, which may run over several lines. */
    private fun codeMarks(lines: List<Pair<Int, Int>>) {
        if (lines.isEmpty()) return
        val (start, firstEnd) = lines.first()
        var open = start
        while (open < firstEnd && text[open] == '`') open++
        val (lastStart, end) = lines.last()
        val floor = if (lines.size == 1) open else lastStart
        var close = end
        while (close > floor && text[close - 1] == '`') close--
        add(MarkdownRole.Mark, listOf(start to open, close to end))
    }

    /** What a node's source holds outside its children's: delimiters, brackets, a link's address, block markers. */
    private fun marksAround(node: Node) {
        val inner = buildList {
            var child = node.firstChild
            while (child != null) {
                addAll(ranges(child))
                child = child.next
            }
        }.sortedBy { it.first }
        for ((start, end) in ranges(node)) {
            var from = start
            for ((innerStart, innerEnd) in inner) {
                if (innerEnd <= from || innerStart >= end) continue
                if (innerStart > from) add(MarkdownRole.Mark, listOf(from to innerStart))
                from = maxOf(from, innerEnd)
            }
            if (from < end) add(MarkdownRole.Mark, listOf(from to end))
        }
    }

    /** The paragraph of hashtags at the end, without the blank lines before it and the whitespace after it. */
    private fun hashtagBlock() {
        val split = PostRules.splitHashtags(text)
        if (split.tags.isEmpty()) return
        var start = split.body.length
        while (start < text.length && text[start].isWhitespace()) start++
        var end = text.length
        while (end > start && text[end - 1].isWhitespace()) end--
        add(MarkdownRole.Tags, listOf(start to end))
    }

    private fun add(role: MarkdownRole, ranges: List<Pair<Int, Int>>) {
        for ((start, end) in ranges) {
            val from = outsidePair(start, back = true)
            val to = outsidePair(end, back = false)
            if (from < to) out += MarkdownSpan(role, from, to)
        }
    }

    /** An offset that splits a surrogate pair moves to the pair's edge, so a style covers whole characters. */
    private fun outsidePair(at: Int, back: Boolean): Int {
        val inside = at in 1 until text.length && text[at - 1].isHighSurrogate() && text[at].isLowSurrogate()
        return if (!inside) at else if (back) at - 1 else at + 1
    }

    /**
     * A node's source spans as UTF-16 ranges of the text. commonmark counts by line and by unit within the line; a span
     * on a line the text does not have is dropped, and one reaching past its line is cut at the line's end.
     */
    private fun ranges(node: Node): List<Pair<Int, Int>> = node.sourceSpans.mapNotNull { span ->
        val line = span.lineIndex
        if (line < 0 || line >= lineStarts.size - 1 || span.columnIndex < 0 || span.length <= 0) return@mapNotNull null
        val lineStart = lineStarts[line]
        val lineEnd = lineEnd(line)
        val start = (lineStart.toLong() + span.columnIndex).coerceAtMost(lineEnd.toLong()).toInt()
        val end = (start.toLong() + span.length).coerceAtMost(lineEnd.toLong()).toInt()
        if (start < end) start to end else null
    }

    /** The end of [line] without its terminator. */
    private fun lineEnd(line: Int): Int {
        var end = lineStarts[line + 1]
        if (end > lineStarts[line] && text[end - 1] == '\n') end--
        if (end > lineStarts[line] && text[end - 1] == '\r') end--
        return end
    }
}

/**
 * The offset of every line's first unit, as commonmark splits lines (\r\n, \n or \r), then the text's length. A text
 * ending in a terminator has an empty last line, as in commonmark.
 */
internal fun lineStarts(text: String): IntArray {
    val starts = ArrayList<Int>()
    starts += 0
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '\n' || c == '\r') {
            i += if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') 2 else 1
            starts += i
        } else {
            i++
        }
    }
    starts += text.length
    return starts.toIntArray()
}
