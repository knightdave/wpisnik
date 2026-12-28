package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.commonmark.node.BlockQuote
import org.commonmark.node.Code
import org.commonmark.node.Delimited
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SourceSpan
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import pl.rycerz.wpisnik.core.post.PictureGroup
import pl.rycerz.wpisnik.core.post.PostPictures
import pl.rycerz.wpisnik.core.post.PostRules
import pl.rycerz.wpisnik.ui.theme.PostType
import pl.rycerz.wpisnik.ui.theme.WpisnikTypography
import java.util.concurrent.atomic.AtomicInteger

/**
 * D.11's style-only transformation of the composer's text: it adds styles and never changes a character or the
 * selection. Bold is weight 700 and italic the italic face, each over the whole span with its delimiters; a heading's
 * lines are 20 sp, weight 700; the paragraph of hashtags at the end, as the post will publish it, is
 * [ColorScheme.primary]. The marks it colours [ColorScheme.onSurfaceVariant] are the delimiters of bold and italic, a
 * heading's `#` runs and setext underline, a link's or image's brackets with the address and title (the link text
 * keeps the field's colour, an autolink's `<` and `>`), link reference definitions, inline code's backtick runs, block
 * quote and list markers, thematic breaks and code fences. Escapes, hard line breaks, HTML and code content get no
 * style. A mark is coloured only where the text shows the delimiter at the place the parse gives; nothing is guessed.
 * A link's closing bracket and what follows it are marked only when the label's end is mapped whole. A quote mark must
 * come before the paragraph's own text, including on a line indented with a tab.
 */
/** The addresses of the pictures drawn over the text, and the density their room is measured with. */
internal data class DrawnPictures(val known: Set<String>, val density: Density)

// Keep every source offset stable for keyboards that compose a replacement over a styled word.
internal fun composerStyle(scheme: ColorScheme, formatted: Boolean, pictures: DrawnPictures): OutputTransformation =
    MarkdownStyle(scheme, formatted, pictures)

private data class MarkdownStyle(
    val scheme: ColorScheme, val formatted: Boolean, val pictures: DrawnPictures,
) : OutputTransformation {
    private val link = SpanStyle(color = scheme.primary, textDecoration = TextDecoration.Underline)
    private val mark = SpanStyle(color = scheme.onSurfaceVariant)
    private val strong = SpanStyle(fontWeight = FontWeight.Bold)
    private val emphasis = SpanStyle(fontStyle = FontStyle.Italic)
    // The heading of the text is the serif title role: 20 sp, weight 700; the field keeps its 28 sp line height.
    private val heading = SpanStyle(fontSize = WpisnikTypography.titleLarge.fontSize,
        fontWeight = WpisnikTypography.titleLarge.fontWeight)
    private val tags = SpanStyle(color = scheme.primary)

    override fun TextFieldBuffer.transformOutput() {
        val parsed = analysis(toString())
        for (span in parsed.spans) {
            val style = when (span.role) {
                MarkdownRole.Mark -> mark
                MarkdownRole.Strong -> strong
                MarkdownRole.Emphasis -> emphasis
                MarkdownRole.Heading -> heading
                MarkdownRole.Tags -> tags
            }
            addStyle(style, span.start, span.end)
        }
        if (formatted) for (span in parsed.formats) {
            if (span.kind == Format.Link) addStyle(link, span.content.start, span.content.end)
        }
        val groups = parsed.drawn(pictures.known)
        for (group in groups) makeRoom(group, PictureGrid.height(group.lines.size) + groups.gapAbove(group), pictures.density)
    }

    /**
     * The address lines keep their characters, too small to see, and their line height adds up to the drawn grid. The
     * line breaks around them go into the same paragraph, or it would add an empty line on each side.
     */
    private fun TextFieldBuffer.makeRoom(group: PictureGroup, height: Dp, density: Density) {
        val room = group.room(asCharSequence())
        val lines = (room.start until room.end).count { asCharSequence()[it] == '\n' } + 1
        // A large system font does not scale evenly. The layout measures line heights by the size of the field's letters.
        val letters = PostType.text.fontSize
        val each = letters * with(density) { height.toPx() / lines / letters.toPx() }
        addStyle(ParagraphStyle(lineHeight = each, lineHeightStyle = even), room.start, room.end)
        addStyle(hidden, room.start, room.end)
    }

    private companion object {
        val hidden = SpanStyle(color = Color.Transparent, fontSize = 0.01.sp)
        val even = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)
    }
}

/** Two groups in a row share their blank line, so the lower one brings the space of a line with it. */
internal fun List<PictureGroup>.gapAbove(group: PictureGroup): Dp =
    if (any { it.end + 2 == group.start }) 24.dp else 0.dp

/** The part of the text laid out as the grid. */
internal fun PictureGroup.room(text: CharSequence) =
    TextRange(if (hasBlankAbove(text)) start - 1 else start, if (end + 1 < text.length) end + 1 else end)

internal enum class MarkdownRole { Mark, Strong, Emphasis, Heading, Tags }

/** A style for the UTF-16 units [start] until [end] of the text; never empty, never splitting a surrogate pair. */
internal data class MarkdownSpan(val role: MarkdownRole, val start: Int, val end: Int)

/** A list item is identified by its opening line. A null entry stands for a quote. */
internal data class ParagraphLine(
    val offset: Int, val containers: List<Int?>, val heading: Boolean, val continuation: Boolean,
)

/** A block outside a line edit must keep its type, indentation and enclosing items. */
internal data class BlockShape(val type: Class<*>, val column: Int, val containers: List<Int?>)

/** One parse of the composer's text and what the editor reads from it: the styles and the hashtag block. */
internal class PostAnalysis(
    val text: String,
    val spans: List<MarkdownSpan>,
    val tags: PostRules.TagBlock,
    val formats: List<FormatSpan> = emptyList(),
    val protectedRanges: List<TextRange> = emptyList(),
    val protectedBlocks: List<TextRange> = emptyList(),
    val prefixes: List<LinePrefix> = emptyList(),
    val paragraphs: List<TextRange> = emptyList(),
    val paragraphStarts: Map<Int, Int> = emptyMap(),
    val blocks: Map<Int, ParagraphLine> = emptyMap(),
    val protectedShapes: Map<Int, BlockShape> = emptyMap(),
    private val lineStarts: IntArray = intArrayOf(),
    val pictures: List<PictureGroup> = emptyList(),
    private val document: Node? = null,
) {
    /** Where a picture can stand between two blocks. Asked only while one is dragged. */
    val gaps: List<Int> by lazy { document?.let { PostPictures.gaps(text, it) }.orEmpty() }

    // Empty list items have no paragraph, but still open on a source line.
    fun startsIn(line: Int, lines: TextRange): Boolean =
        line in lineStarts.indices && lineStarts[line] in lines.start..lines.end
}

private val styleParser = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build()

/**
 * The analysis of the text seen last, shared by the field's transformation and the tag suggestions, so a text is
 * parsed once however often it is styled, a suggestion is asked for it or its cursor moves. Only the post's text uses
 * it. Entries are immutable; two threads at worst both parse.
 */
@Volatile private var lastAnalysis: PostAnalysis? = null

/**
 * The analysis of [text], parsed only when it differs from the text seen last. Every Markdown parse of the editor's
 * styling and tag suggestions goes through [parse]; nothing else in them calls a commonmark parser or
 * [PostRules.splitHashtags]. The view model's live check is the one other parsing caller in this package: off the
 * main thread, once per checked revision (edits are debounced by 300 ms; loading schedules a check at once), it asks
 * PostRules and PostFile, which parse on their own.
 */
internal fun analysis(text: String): PostAnalysis {
    val cached = lastAnalysis
    if (cached != null && cached.text == text) return cached
    return analyze(text).also { lastAnalysis = it }
}

/** How many times the editor has called its parser; tests read it to hold the editor to one parse per text. */
internal val markdownParses = AtomicInteger()

/** The editor's only call of a Markdown parser, counted. */
private fun parse(text: String): Node {
    markdownParses.incrementAndGet()
    return styleParser.parse(text)
}

/** One parse with source spans, from which [PostRules.tagBlock] reads the hashtag block. A failure gives nothing. */
private fun analyze(text: String): PostAnalysis = try {
    val document = parse(text)
    val tags = PostRules.tagBlock(text, document)
    val finder = SpanFinder(text)
    PostAnalysis(text, finder.find(document, tags), tags, finder.formats, finder.protectedRanges,
        finder.protectedBlocks, finder.prefixes, finder.paragraphs, finder.paragraphStarts, finder.blocks, finder.protectedShapes, finder.lineStarts,
        PostPictures.groups(text, document), document)
} catch (_: RuntimeException) {
    PostAnalysis(text, emptyList(), PostRules.TagBlock(null, text.length, emptyList()))
} catch (_: StackOverflowError) {
    PostAnalysis(text, emptyList(), PostRules.TagBlock(null, text.length, emptyList()))
}

/** The styles of [text] from its [document], parsed elsewhere; tests use it to style trees they changed by hand. */
internal fun markdownSpans(text: String, document: Node): List<MarkdownSpan> =
    SpanFinder(text).find(document, PostRules.tagBlock(text, document))

private class SpanFinder(private val text: String) {
    private val out = ArrayList<MarkdownSpan>()
    val formats = ArrayList<FormatSpan>()
    val protectedRanges = ArrayList<TextRange>()
    val protectedBlocks = ArrayList<TextRange>()
    val prefixes = ArrayList<LinePrefix>()
    val paragraphs = ArrayList<TextRange>()
    val paragraphStarts = HashMap<Int, Int>()
    val blocks = HashMap<Int, ParagraphLine>()
    val protectedShapes = HashMap<Int, BlockShape>()
    private val quoteLines = ArrayList<SourceSpan>()
    private var protectedUntil = 0

    // Keep styling the source inside a picture or opaque construct, but never hide or edit its syntax.
    private fun protect(node: Node, block: Boolean = false) {
        val lines = wholeRanges(node) ?: return
        val range = TextRange(lines.first().first, lines.last().second)
        if (block) {
            protectedBlocks.add(range)
            val containers = containersOf(node)
            for (span in node.sourceSpans) {
                protectedShapes[span.lineIndex] = BlockShape(node.javaClass, span.columnIndex, containers)
            }
        } else protectedRanges.add(range)
        protectedUntil = maxOf(protectedUntil, range.end)
    }
    val lineStarts = lineStarts(text)

    fun find(document: Node, block: PostRules.TagBlock): List<MarkdownSpan> {
        walk(document)
        // A lazy continuation belongs to the quote, but any angle bracket within
        // its paragraph is literal. Wait until we have the paragraph's own span.
        for (span in quoteLines) {
            val (start, end) = range(span, whole = false) ?: continue
            quoteMarker(start, end, paragraphStarts[lineStarts[span.lineIndex]] ?: end)
        }
        prefixes.sortBy { it.start }
        // The publication rule's block: from its first token to its last.
        val paragraph = block.paragraph
        if (block.tags.isNotEmpty() && paragraph != null && paragraph.tokens.isNotEmpty()) {
            add(MarkdownRole.Tags, paragraph.tokens.first().start, paragraph.tokens.last().end)
        }
        return out
    }

    /** Pre-order walk without recursion, so no text can exhaust the stack. Each node costs its own lines only. */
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

    private fun containersOf(node: Node) = buildList<Int?> {
        var parent = node.parent
        while (parent != null) {
            when (parent) {
                is BlockQuote -> add(null)
                is ListItem -> add(parent.sourceSpans.firstOrNull()?.lineIndex ?: -1)
            }
            parent = parent.parent
        }
    }

    private fun visit(node: Node) {
        when (node) {
            is Image, is Code, is HtmlInline -> protect(node)
            is FencedCodeBlock, is IndentedCodeBlock, is HtmlBlock, is LinkReferenceDefinition,
            is ThematicBreak -> protect(node, block = true)
            is Heading, is Paragraph -> wholeRanges(node)?.let {
                paragraphs.add(TextRange(it.first().first, it.last().second))
                val containers = containersOf(node)
                // Source spans begin inside the containing list, even on a wrapped line.
                node.sourceSpans.forEachIndexed { index, span ->
                    val offset = lineStarts[span.lineIndex]
                    paragraphStarts[offset] = it[index].first
                    blocks[span.lineIndex] = ParagraphLine(offset, containers, node is Heading, index > 0)
                }
            }
        }
        when (node) {
            is Heading -> {
                val lines = ranges(node)
                for ((start, end) in lines) add(MarkdownRole.Heading, start, end)
                headingMarks(node, lines)
            }
            is StrongEmphasis -> delimited(node, MarkdownRole.Strong)
            is Emphasis -> delimited(node, MarkdownRole.Emphasis)
            is Link -> linkMarks(node, "[")
            is Image -> linkMarks(node, "![")
            is BlockQuote -> quoteLines.addAll(node.sourceSpans)
            is ListItem -> ranges(node).firstOrNull()?.let { (start, end) -> listMarker(start, end) }
            is ThematicBreak, is LinkReferenceDefinition ->
                for ((start, end) in ranges(node)) add(MarkdownRole.Mark, start, end)
            is FencedCodeBlock -> fences(node)
            is Code -> codeMarks(ranges(node))
        }
    }

    /** Bold or italic over the whole node; its delimiters marked where the text shows them at the node's two ends. */
    private fun <T> delimited(node: T, role: MarkdownRole) where T : Node, T : Delimited {
        val lines = ranges(node)
        if (lines.isEmpty()) return
        for ((start, end) in lines) add(role, start, end)
        val open = node.openingDelimiter.orEmpty()
        val close = node.closingDelimiter.orEmpty()
        val (start, firstEnd) = lines.first()
        val (lastStart, end) = lines.last()
        val opened = open.isNotEmpty() && start + open.length <= firstEnd && text.startsWith(open, start)
        val closeAt = end - close.length
        val closed = close.isNotEmpty() && closeAt >= lastStart && text.startsWith(close, closeAt) &&
            (lines.size > 1 || closeAt >= start + open.length)
        if (opened) add(MarkdownRole.Mark, start, start + open.length)
        if (closed) add(MarkdownRole.Mark, closeAt, end)
        if (opened && closed && open == close && start >= protectedUntil && start + open.length < closeAt &&
            wholeRanges(node) != null) {
            val kind = if (node is StrongEmphasis) Format.Bold else Format.Italic
            formats.add(FormatSpan(kind, TextRange(start, end), TextRange(start + open.length, closeAt)))
        }
    }

    /** An ATX heading's opening and closing `#` runs, or a setext heading's underline. */
    private fun headingMarks(node: Heading, lines: List<Pair<Int, Int>>) {
        if (lines.isEmpty()) return
        if (lines.size > 1) {
            val (start, end) = trimmed(lines.last())
            if (start >= end) return
            // An underline is a separate line. A prefix edit cannot toggle it safely.
            protectedBlocks.add(TextRange(lines.first().first, lines.last().second))
            val underline = text[start]
            if ((underline == '=' || underline == '-') && (start until end).all { text[it] == underline }) {
                add(MarkdownRole.Mark, start, end)
            }
            return
        }
        val (lineStart, lineEnd) = lines.first()
        val open = skipIndent(lineStart, lineEnd)
        var opened = open
        while (opened < lineEnd && text[opened] == '#') opened++
        if (opened - open != node.level) return
        add(MarkdownRole.Mark, open, opened)
        prefix(Format.Heading, open, opened, lineEnd)
        var end = lineEnd
        while (end > opened && (text[end - 1] == ' ' || text[end - 1] == '\t')) end--
        var close = end
        while (close > opened && text[close - 1] == '#') close--
        if (close < end && (close == opened || text[close - 1] == ' ' || text[close - 1] == '\t')) {
            add(MarkdownRole.Mark, close, end)
            val opening = prefixes.last()
            while (close > opening.end && text[close - 1].isWhitespace()) close--
            prefixes[prefixes.lastIndex] = opening.copy(suffix = TextRange(close, end))
        } else close = lineEnd
        if (text.getOrNull(opened) == ' ' && opened + 1 < close && wholeRanges(node) != null) {
            formats.add(FormatSpan(Format.Heading, TextRange(open, lineEnd), TextRange(opened + 1, close)))
        }
    }

    /**
     * A link's or image's opening bracket, then everything from the label's closing bracket on: the address and title,
     * or a reference. The closing bracket's place is certain only at the end of the label's last child when every span
     * of that child maps whole (none dropped, none cut at a line's end), or right after the opening for an empty label,
     * and only where the text has `]` there and that bracket closes the link: an address or a reference follows, or
     * the link ends. Otherwise only the opening is marked. An autolink's `<` and `>` are its only marks.
     */
    private fun linkMarks(node: Node, opener: String) {
        val lines = ranges(node)
        if (lines.isEmpty()) return
        val (start, firstEnd) = lines.first()
        val (lastStart, end) = lines.last()
        if (node is Link && start >= protectedUntil) {
            val labelEnd = node.lastChild?.let { wholeRanges(it)?.last()?.second }
            // Only a literal inline destination with a nonempty label has an unambiguous inverse.
            if (lines.size == 1 && text[start] == '[' && labelEnd != null && labelEnd > start + 1 &&
                labelEnd < end && text.substring(labelEnd, end) == "](${node.destination})" &&
                wholeRanges(node) != null) {
                formats.add(FormatSpan(Format.Link, TextRange(start, end), TextRange(start + 1, labelEnd)))
            } else protect(node)
        }
        if (node is Link && text[start] == '<') {
            add(MarkdownRole.Mark, start, start + 1)
            if (end - 1 > start && end - 1 >= lastStart && text[end - 1] == '>') add(MarkdownRole.Mark, end - 1, end)
            return
        }
        if (start + opener.length > firstEnd || !text.startsWith(opener, start)) return
        add(MarkdownRole.Mark, start, start + opener.length)
        val label = node.lastChild
        val labelEnd = if (label == null) start + opener.length else wholeRanges(label)?.last()?.second ?: return
        if (labelEnd >= text.length || text[labelEnd] != ']') return
        val after = labelEnd + 1
        if (after != end && (after >= text.length || (text[after] != '(' && text[after] != '['))) return
        for ((lineStart, lineEnd) in lines) {
            val from = maxOf(lineStart, labelEnd)
            if (from < lineEnd) add(MarkdownRole.Mark, from, lineEnd)
        }
    }

    /** The `>` that starts a quote's line; a lazy continuation line has none. */
    private fun quoteMarker(start: Int, end: Int, content: Int) {
        val at = skipIndent(start, end)
        if (at < end && at < content && text[at] == '>') {
            add(MarkdownRole.Mark, at, at + 1)
            prefix(Format.Quote, at, at + 1, end)
        }
    }

    private fun prefix(kind: Format, start: Int, after: Int, end: Int) {
        val space = after < end && (text[after] == ' ' || text[after] == '\t')
        prefixes.add(LinePrefix(kind, start, if (space) after + 1 else after))
    }

    /** A bullet (`-`, `+`, `*`) or an ordered marker (up to 9 digits, then `.` or `)`), then a space or the end. */
    private fun listMarker(start: Int, end: Int) {
        val at = skipIndent(start, end)
        if (at >= end) return
        var markerEnd = if (text[at] == '-' || text[at] == '+' || text[at] == '*') at + 1 else {
            var digits = at
            while (digits < end && digits - at < 9 && text[digits] in '0'..'9') digits++
            if (digits == at || digits >= end || (text[digits] != '.' && text[digits] != ')')) return
            digits + 1
        }
        if (markerEnd < end && text[markerEnd] != ' ' && text[markerEnd] != '\t') return
        add(MarkdownRole.Mark, at, markerEnd)
        prefix(Format.ListItem, at, markerEnd, end)
    }

    /** The opening fence line with its info string, and the closing fence when the block has one. */
    private fun fences(node: FencedCodeBlock) {
        val lines = ranges(node)
        val fence = node.fenceCharacter?.firstOrNull() ?: return
        fun fenceLine(range: Pair<Int, Int>) {
            val at = skipIndent(range.first, range.second)
            if (at < range.second && text[at] == fence) add(MarkdownRole.Mark, at, range.second)
        }
        lines.firstOrNull()?.let(::fenceLine)
        if (node.closingFenceLength != null && lines.size > 1) fenceLine(lines.last())
    }

    /** The backtick runs that open and close an inline code span, which may run over several lines; equal or none. */
    private fun codeMarks(lines: List<Pair<Int, Int>>) {
        if (lines.isEmpty()) return
        val (start, firstEnd) = lines.first()
        val (lastStart, end) = lines.last()
        var open = start
        while (open < firstEnd && text[open] == '`') open++
        var close = end
        while (close > (if (lines.size == 1) open else lastStart) && text[close - 1] == '`') close--
        if (open == start || open - start != end - close) return
        add(MarkdownRole.Mark, start, open)
        add(MarkdownRole.Mark, close, end)
    }

    /** Skip the optional indentation in a parsed block. */
    private fun skipIndent(start: Int, end: Int): Int {
        var at = start
        // A parsed block may start partway through a tab at the list margin.
        while (at < end && at - start < 3 && (text[at] == ' ' || text[at] == '\t')) at++
        return at
    }

    private fun trimmed(range: Pair<Int, Int>): Pair<Int, Int> {
        var (start, end) = range
        while (start < end && (text[start] == ' ' || text[start] == '\t')) start++
        while (end > start && (text[end - 1] == ' ' || text[end - 1] == '\t')) end--
        return start to end
    }

    private fun add(role: MarkdownRole, start: Int, end: Int) {
        val from = outsidePair(start, back = true)
        val to = outsidePair(end, back = false)
        if (from < to) out += MarkdownSpan(role, from, to)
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
    private fun ranges(node: Node): List<Pair<Int, Int>> = node.sourceSpans.mapNotNull { range(it, whole = false) }

    /**
     * A node's ranges only when every one of its spans maps whole; null when one is missing, dropped or cut. The
     * styling's contract is that the tree is the parser's own tree of the same text: a node without spans, or with a
     * span that does not fit the text, is refused, while a span that fits but is shorter than its node is not something
     * the parser emits, and is not detected.
     */
    private fun wholeRanges(node: Node): List<Pair<Int, Int>>? {
        val spans = node.sourceSpans
        if (spans.isEmpty()) return null
        return spans.map { range(it, whole = true) ?: return null }
    }

    /** One span as a range; [whole] refuses a span that reaches past its line instead of cutting it. */
    private fun range(span: SourceSpan, whole: Boolean): Pair<Int, Int>? {
        val line = span.lineIndex
        if (line < 0 || line >= lineStarts.size - 1 || span.columnIndex < 0 || span.length <= 0) return null
        val lineStart = lineStarts[line]
        val lineEnd = lineEnd(line).toLong()
        val from = lineStart.toLong() + span.columnIndex
        val to = from + span.length
        if (whole && to > lineEnd) return null
        val start = from.coerceAtMost(lineEnd).toInt()
        val end = to.coerceAtMost(lineEnd).toInt()
        return if (start < end) start to end else null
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
private fun lineStarts(text: String): IntArray {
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
