package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import java.text.BreakIterator
import java.util.Locale

internal enum class Format { Bold, Italic, Heading, Link, ListItem, Quote }

/** Both ranges use offsets in the original text. A link's suffix includes the entire address. */
internal data class FormatSpan(val kind: Format, val outer: TextRange, val content: TextRange)

internal data class FormattingEdit(val from: Int, val to: Int, val replacement: String, val selection: TextRange)

/** Selection-only changes (for example visiting a link) must not replace any source text. */
internal fun TextFieldState.applyFormatting(command: FormattingEdit) = edit {
    if (command.from != command.to || command.replacement.isNotEmpty()) {
        replace(command.from, command.to, command.replacement)
    }
    selection = command.selection
}

private fun TextRange.touches(other: TextRange) = min <= other.max && other.min <= max

private fun TextRange.overlaps(other: TextRange) = min < other.max && other.min < max

private fun TextRange.covers(other: TextRange) = min <= other.min && other.max <= max

/** Source ranges to omit for display, always in order. Never hide an active delimiter. */
internal fun PostAnalysis.hiddenMarks(
    selection: TextRange,
    composing: TextRange? = null,
    mdx: Boolean = false,
): List<TextRange> {
    if (mdx || selection.max > text.length || (composing?.max ?: 0) > text.length) return emptyList()
    val marks = ArrayList<TextRange>()
    for ((_, outer, content) in formats) {
        if (outer.touches(selection) || composing != null && outer.touches(composing)) continue
        if (content.collapsed || !outer.covers(content) || outer.end > text.length) continue
        if (outer.start < content.start) marks.add(TextRange(outer.start, content.start))
        if (content.end < outer.end) marks.add(TextRange(content.end, outer.end))
    }
    marks.sortBy { it.start }
    // If two delimiters overlap we cannot map a tap back to one source position.
    for (i in 1 until marks.size) if (marks[i].start < marks[i - 1].end) return emptyList()
    return marks
}

private fun String.validSelection(selection: TextRange): Boolean {
    if (selection.max > length) return false
    val clusters = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(this@validSelection) }
    fun boundary(i: Int) = clusters.isBoundary(i) && (i == 0 || i == length ||
        (this[i] != '\u200D' && this[i - 1] != '\u200D' && codePointAt(i) !in 0x1F3FB..0x1F3FF))
    return boundary(selection.start) && boundary(selection.end)
}

private fun TextRange.directed(a: Int, b: Int) = if (reversed) TextRange(b, a) else TextRange(a, b)

internal data class LinePrefix(val kind: Format, val start: Int, val end: Int)

private val breaks = charArrayOf('\r', '\n')
private fun String.lineStart(at: Int) = lastIndexOfAny(breaks, at - 1) + 1
private fun String.lineEnd(at: Int) = indexOfAny(breaks, at).let { if (it < 0) length else it }

/** Treat a selection ending at the start of another line as belonging to the preceding lines. */
private fun String.selectedLines(range: TextRange): TextRange {
    val end = if (range.collapsed) range.max else range.max - 1
    return TextRange(lineStart(range.min), lineEnd(end))
}

internal fun PostAnalysis.marked(kind: Format, selection: TextRange): Boolean {
    if (kind == Format.Quote || kind == Format.ListItem) {
        val lines = text.selectedLines(selection)
        return prefixes.any { it.kind == kind && it.start in lines.start until lines.end }
    }
    return formats.any { it.kind == kind && it.outer.covers(selection) }
}

/** One contiguous replacement, including when a line command changes several lines. */
internal fun PostAnalysis.format(kind: Format, selection: TextRange): FormattingEdit? {
    if (!text.validSelection(selection)) return null
    val lines = text.selectedLines(selection)
    if (protectedBlocks.any { it.touches(lines) }) return null
    if (protectedRanges.any { it.overlaps(selection) && !selection.covers(it) }) return null
    if (kind == Format.Heading || kind == Format.ListItem || kind == Format.Quote) {
        return lineEdit(kind, lines, selection)
    }

    var a = selection.min
    var b = selection.max
    if (!selection.collapsed) {
        // Preserve the line's own syntax even for a select-all gesture on a heading, list or quote.
        val firstEnd = text.lineEnd(lines.start)
        for (prefix in prefixes) {
            if (prefix.start !in lines.start until b) continue
            if (prefix.start >= firstEnd) return null
            a = maxOf(a, prefix.end)
        }
        while (a < b && text[a].isWhitespace()) a++
        while (b > a && text[b - 1].isWhitespace()) b--
        if (a >= b || paragraphs.none { it.covers(TextRange(a, b)) }) return null
    } else if (prefixes.any { a in it.start until it.end }) return null
    val target = TextRange(a, b)
    // An entire inline (including a photo) can be carried intact inside a style, never cut in two.
    if (protectedRanges.any { it.overlaps(target) && !target.covers(it) }) return null
    val current = formats.lastOrNull { it.kind == kind && (it.content.covers(target) || it.outer == target) }
    if (current != null) {
        val start = current.outer.start
        val end = current.outer.end
        val content = current.content
        if (kind == Format.Link) {
            // Editing a link selects its address. Removing the label's punctuation would discard a URL.
            return FormattingEdit(start, start, "", TextRange(content.end + 2, end - 1))
        }
        fun shift(offset: Int) = start + offset.coerceIn(content.start, content.end) - content.start
        return FormattingEdit(start, end, text.substring(content.start, content.end),
            selection.directed(shift(a), shift(b)))
    }
    for (span in formats) {
        if (span.kind == Format.Link && kind == Format.Link && span.outer.overlaps(target)) return null
        if (span.outer.overlaps(target) && !span.content.covers(target) && !target.covers(span.outer)) return null
    }
    val words = text.substring(a, b)
    val edit = if (kind == Format.Link) {
        if (words.any { it == '[' || it == ']' || it == '\n' || it == '\r' }) return null
        FormattingEdit(a, b, "[$words]()", TextRange(if (a == b) a + 1 else b + 3))
    } else {
        val marks = if (kind == Format.Bold) "**" else "*"
        if (selection.collapsed && (text.getOrNull(a - 1) == '*' || text.getOrNull(a) == '*')) return null
        FormattingEdit(a, b, marks + words + marks, selection.directed(a + marks.length, b + marks.length))
    }
    // A blank pair is a typing position. Otherwise check the resulting span, including adjacent delimiters.
    if (selection.collapsed) return edit
    val after = analysis(text.replaceRange(a, b, edit.replacement))
    val wrapped = TextRange(a, a + edit.replacement.length)
    if (after.formats.any { it.kind == kind && it.outer == wrapped }) return edit
    // A triple run can make the new emphasis the outer span instead of the inner one.
    val previous = formats.lastOrNull { it.content == target && (it.kind == Format.Bold || it.kind == Format.Italic) }
        ?: return null
    if (kind != Format.Bold && kind != Format.Italic) return null
    return edit.takeIf {
        after.formats.any { it.kind == kind && it.outer.covers(wrapped) } &&
            after.formats.any { it.kind == previous.kind && it.content.covers(edit.selection) }
    }
}

private data class Line(val start: Int, val marker: LinePrefix?)

private fun PostAnalysis.lineEdit(kind: Format, lines: TextRange, selection: TextRange): FormattingEdit? {
    val prefix = when (kind) {
        Format.Heading -> "## "
        Format.ListItem -> "- "
        Format.Quote -> "> "
        else -> return null
    }
    val markers = prefixes.filter { it.kind == kind && it.start in lines.start until lines.end }
        .sortedBy { it.start }
    for (range in protectedRanges) {
        if (range.overlaps(lines) && (range.start until range.end).any { text[it] in breaks }) return null
    }
    var marker = 0
    var line = lines.start
    val targets = ArrayList<Line>()
    while (line <= lines.end) {
        val end = text.lineEnd(line)
        while (marker < markers.size && markers[marker].start < line) marker++
        val existing = markers.getOrNull(marker)?.takeIf { it.start < end }
        if (kind == Format.Quote || selection.collapsed || existing != null || (line until end).any { !text[it].isWhitespace() }) {
            targets.add(Line(line, existing))
        }
        if (end >= lines.end) break
        line = end + if (text.startsWith("\r\n", end)) 2 else 1
    }
    if (targets.isEmpty()) return null
    val remove = targets.all { it.marker != null }
    val edits = if (remove) targets.map { TextRange(it.marker!!.start, it.marker.end) }
        else targets.filter { it.marker == null }.map { TextRange(it.start) }
    val from = edits.first().start
    val to = edits.last().end
    val replacement = buildString {
        var copied = from
        for (edit in edits) {
            append(text, copied, edit.start)
            if (!remove) append(prefix)
            copied = edit.end
        }
    }
    fun shift(offset: Int): Int {
        var moved = offset
        for (edit in edits) {
            if (edit.start > offset) break
            moved += if (remove) -minOf(edit.length, offset - edit.start) else prefix.length
        }
        return moved
    }
    return FormattingEdit(from, to, replacement, TextRange(shift(selection.start), shift(selection.end)))
}
