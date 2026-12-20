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

/** One contiguous replacement, including when a line command changes several lines. */
internal fun PostAnalysis.format(kind: Format, selection: TextRange): FormattingEdit? {
    if (!text.validSelection(selection) || protectedRanges.any { it.overlaps(selection) }) return null
    if (kind == Format.Heading || kind == Format.ListItem || kind == Format.Quote) {
        return lineEdit(kind, selection)
    }
    val current = formats.lastOrNull {
        it.kind == kind && (it.content.covers(selection) || it.outer == TextRange(selection.min, selection.max))
    }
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
            TextRange(shift(selection.start), shift(selection.end)))
    }
    for (span in formats) {
        if (span.kind == Format.Link && kind == Format.Link && span.outer.overlaps(selection)) return null
        if (span.outer.overlaps(selection) && !span.content.covers(selection) && !selection.covers(span.outer)) return null
    }
    var a = selection.min
    var b = selection.max
    while (a < b && text[a].isWhitespace()) a++
    while (b > a && text[b - 1].isWhitespace()) b--
    if (a == b && !selection.collapsed) return null
    val words = text.substring(a, b)
    if (kind == Format.Link) {
        if (words.any { it == '[' || it == ']' || it == '\n' || it == '\r' }) return null
        return FormattingEdit(a, b, "[$words]()", TextRange(if (a == b) a + 1 else b + 3))
    }
    if (words.lineSequence().any { it.isBlank() } && words.isNotEmpty()) return null
    val marks = if (kind == Format.Bold) "**" else "*"
    return FormattingEdit(a, b, marks + words + marks, selection.directed(a + marks.length, b + marks.length))
}

private fun PostAnalysis.lineEdit(kind: Format, selection: TextRange): FormattingEdit? {
    val prefix = when (kind) {
        Format.Heading -> "## "
        Format.ListItem -> "- "
        Format.Quote -> "> "
        else -> return null
    }
    val breaks = charArrayOf('\r', '\n')
    var line = text.lastIndexOfAny(breaks, selection.min - 1) + 1
    val starts = ArrayList<Int>()
    do {
        starts.add(line)
        val end = text.indexOfAny(breaks, line)
        if (end < 0) break
        line = end + if (text.startsWith("\r\n", end)) 2 else 1
    } while (line < selection.max)
    val from = starts.first()
    val through = starts.last()
    if (protectedRanges.any { it.overlaps(TextRange(from, through)) }) return null
    // Remove only complete opening runs. A literal hashtag has no separating space.
    val widths = starts.map { start ->
        when {
            kind == Format.Heading -> {
                var i = start
                while (text.getOrNull(i) == '#') i++
                if (i - start in 1..6 && text.getOrNull(i) == ' ') i - start + 1 else 0
            }
            text.startsWith(prefix, start) -> prefix.length
            else -> 0
        }
    }
    val remove = widths.all { it > 0 }
    val to = through + if (remove) widths.last() else 0
    val replacement = buildString {
        var copied = from
        for ((i, start) in starts.withIndex()) {
            append(text, copied, start)
            if (!remove) append(prefix)
            copied = start + if (remove) widths[i] else 0
        }
    }
    fun shift(offset: Int): Int {
        var moved = offset
        for ((i, start) in starts.withIndex()) {
            if (start > offset) break
            moved += if (remove) -minOf(widths[i], offset - start) else prefix.length
        }
        return moved
    }
    return FormattingEdit(from, to, replacement, TextRange(shift(selection.start), shift(selection.end)))
}
