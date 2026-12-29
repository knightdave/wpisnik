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
/** False when it would turn a picture of the [guard] into text. */
internal fun TextFieldState.applyFormatting(command: FormattingEdit, guard: PictureGuard? = null): Boolean {
    var applied = true
    edit {
        if (command.from != command.to || command.replacement.isNotEmpty()) {
            replace(command.from, command.to, command.replacement)
        }
        selection = command.selection
        if (guard != null) applied = with(guard) { keepPictures() }
    }
    return applied
}

private fun TextRange.touches(other: TextRange) = min <= other.max && other.min <= max

private fun TextRange.overlaps(other: TextRange) = min < other.max && other.min < max

private fun TextRange.covers(other: TextRange) = min <= other.min && other.max <= max

private fun String.validSelection(selection: TextRange): Boolean {
    if (selection.max > length) return false
    val clusters = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(this@validSelection) }
    fun boundary(i: Int) = clusters.isBoundary(i) && (i == 0 || i == length ||
        (this[i] != '\u200D' && this[i - 1] != '\u200D' && codePointAt(i) !in 0x1F3FB..0x1F3FF))
    return boundary(selection.start) && boundary(selection.end)
}

private fun TextRange.directed(a: Int, b: Int) = if (reversed) TextRange(b, a) else TextRange(a, b)

internal data class LinePrefix(val kind: Format, val start: Int, val end: Int, val suffix: TextRange? = null)

private val breaks = charArrayOf('\r', '\n')
private fun String.lineStart(at: Int) = lastIndexOfAny(breaks, at - 1) + 1
private fun String.lineEnd(at: Int) = indexOfAny(breaks, at).let { if (it < 0) length else it }

/** Treat a selection ending at the start of another line as belonging to the preceding lines. */
private fun String.selectedLines(range: TextRange): TextRange {
    val end = if (range.collapsed) range.max else range.max - 1
    return TextRange(lineStart(range.min), lineEnd(end))
}

/** Null if the selection has no safe target, otherwise whether tapping would remove a mark. */
internal fun PostAnalysis.markState(kind: Format, selection: TextRange): Boolean? {
    if (selection.max > text.length) return null
    if (kind == Format.Quote || kind == Format.ListItem || kind == Format.Heading) {
        val lines = lineTargets(kind, text.selectedLines(selection), selection.collapsed)
        return if (lines.isEmpty()) null else lines.all { it.marker != null }
    }
    val target = inlineTarget(selection, text.selectedLines(selection)) ?: return null
    return enclosingStyle(kind, target) != null
}

// Select-all on a styled word can include the punctuation of one or more enclosing styles.
private fun PostAnalysis.enclosingStyle(kind: Format, range: TextRange): FormatSpan? {
    var inner = range
    for (span in formats) {
        if (span.outer == inner && span.kind != kind && (span.kind == Format.Bold || span.kind == Format.Italic)) {
            inner = span.content
        }
    }
    return formats.lastOrNull { it.kind == kind && (it.content.covers(inner) || it.outer == inner) }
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
    val target = inlineTarget(selection, lines) ?: return null
    return inlineEdit(kind, target, selection)
}

private fun PostAnalysis.inlineTarget(selection: TextRange, lines: TextRange): TextRange? {
    var a = selection.min
    var b = selection.max
    if (!selection.collapsed) {
        // Preserve the line's own syntax even for a select-all gesture on a heading, list or quote.
        val firstEnd = text.lineEnd(lines.start)
        for (prefix in prefixes) {
            if (prefix.start !in lines.start until b) continue
            if (prefix.start >= firstEnd) return null
            a = maxOf(a, prefix.end)
            prefix.suffix?.let { b = minOf(b, it.start) }
        }
        while (a < b && text[a].isWhitespace()) a++
        while (b > a && text[b - 1].isWhitespace()) b--
        if (a >= b || paragraphs.none { it.covers(TextRange(a, b)) }) return null
    } else {
        for (prefix in prefixes) {
            if (prefix.start !in lines.start until lines.end) continue
            if (a < prefix.end || prefix.suffix?.let { a > it.start } == true) return null
        }
    }
    return TextRange(a, b)
}

private fun PostAnalysis.inlineEdit(kind: Format, target: TextRange, selection: TextRange): FormattingEdit? {
    val a = target.min
    val b = target.max
    // An entire inline (including a photo) can be carried intact inside a style, never cut in two.
    if (protectedRanges.any { it.overlaps(target) && !target.covers(it) }) return null
    val current = enclosingStyle(kind, target)
    if (current != null) {
        val start = current.outer.start
        val end = current.outer.end
        val content = current.content
        if (kind == Format.Link) {
            // Editing a link selects its address. Removing the label's punctuation would discard a URL.
            return FormattingEdit(start, start, "", TextRange(content.end + 2, end - 1))
        }
        fun shift(offset: Int) = when {
            offset < start -> offset
            offset > end -> offset - current.outer.length + content.length
            else -> start + offset.coerceIn(content.start, content.end) - content.start
        }
        return FormattingEdit(start, end, text.substring(content.start, content.end),
            selection.directed(shift(a), shift(b)))
    }
    for (span in formats) {
        if (span.kind == Format.Link && kind == Format.Link && span.outer.overlaps(target)) return null
        if (span.outer.overlaps(target) && !span.content.covers(target) && !target.covers(span.outer)) return null
    }
    val words = text.substring(a, b)
    val edit = if (kind == Format.Link) {
        if (protectedRanges.any { it.overlaps(target) && text[it.start] == '<' }) return null
        if (words.any { it == '[' || it == ']' || it == '\n' || it == '\r' }) return null
        FormattingEdit(a, b, "[$words]()", TextRange(if (a == b) a + 1 else b + 3))
    } else {
        val marks = if (kind == Format.Bold) "**" else "*"
        if (selection.collapsed && (text.getOrNull(a - 1) == '*' || text.getOrNull(a) == '*')) return null
        FormattingEdit(a, b, marks + words + marks, selection.directed(a + marks.length, b + marks.length))
    }
    // A pair on its own can turn the line into a thematic break. Never insert one in place of a style.
    if (selection.collapsed && kind == Format.Link) return edit
    val after = analysis(text.replaceRange(a, b, edit.replacement))
    if (selection.collapsed) return edit.takeUnless { after.protectedBlocks.any { it.touches(target) } }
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

private fun String.commonIndent(lines: TextRange): Int {
    var indent = Int.MAX_VALUE
    var line = lines.start
    while (line <= lines.end && indent != 0) {
        val end = lineEnd(line)
        var at = line
        while (at < end && (this[at] == ' ' || this[at] == '\t')) at++
        if (at < end) indent = minOf(indent, at - line)
        line = end + if (startsWith("\r\n", end)) 2 else 1
    }
    return if (indent == Int.MAX_VALUE) 0 else indent
}

private fun PostAnalysis.lineTargets(kind: Format, lines: TextRange, collapsed: Boolean): List<Line> {
    val markers = prefixes.filter { it.start in lines.start until lines.end }.sortedBy { it.start }
    var marker = 0
    var line = lines.start
    val targets = ArrayList<Line>()
    // A quote shifts the entire block by the same amount, retaining every level of a nested list.
    val quoteIndent = if (kind == Format.Quote) text.commonIndent(lines) else 0
    while (line <= lines.end) {
        val end = text.lineEnd(line)
        var existing: LinePrefix? = null
        var position = line
        var firstMarker = end
        // Quote encloses the list. A heading belongs inside both, after any indentation.
        while (marker < markers.size && markers[marker].start < end) {
            val part = markers[marker++]
            firstMarker = minOf(firstMarker, part.start)
            if (part.kind == kind && existing == null) existing = part
            if (kind == Format.Heading && part.kind != Format.Heading ||
                kind == Format.ListItem && part.kind == Format.Quote) position = part.end
        }
        if (kind == Format.Quote || collapsed || existing != null || (position until end).any { !text[it].isWhitespace() }) {
            val stop = if (kind == Format.Quote) minOf(line + quoteIndent, end) else end
            val base = position
            while (position < stop && (text[position] == ' ' || text[position] == '\t')) position++
            // A blank line without the outer item's indentation would split the list.
            if (kind == Format.Quote && end - line < quoteIndent && existing == null) return emptyList()
            // Count optional indentation from the enclosing block, not from column zero.
            // A tab may straddle the list margin. Inserting a mark before it can end the item.
            val start = paragraphStarts[line]
            if (start != null && position != firstMarker && position != end) {
                val limit = position
                position = start.coerceIn(base, limit)
                if ((position until limit).any { text[it] == '\t' }) return emptyList()
                val column = position
                while (position < limit && position - column < 3 && text[position] == ' ') position++
            }
            // An empty bullet cannot interrupt a paragraph until a word is typed. Keep the
            // exact placeholder toggleable in the meantime, without matching inline stars.
            if (kind == Format.ListItem && existing == null && end == position + 2 &&
                text[position] in "*+" && text[position + 1] == ' ') {
                existing = LinePrefix(kind, position, end)
            }
            targets.add(Line(position, existing))
        }
        if (end >= lines.end) break
        line = end + if (text.startsWith("\r\n", end)) 2 else 1
    }
    return targets
}

private fun PostAnalysis.bullet(at: Int): String {
    // Match the preceding item's bullet when continuing a list. A bare dash after a
    // paragraph would be its underline, so let the parser decide when it is safe.
    val start = text.lineStart(at)
    val indent = text.substring(start, at)
    var end = start
    while (end > 0) {
        end -= if (end >= 2 && text.startsWith("\r\n", end - 2)) 2 else 1
        val previous = text.lineStart(end)
        val column = previous + indent.length
        if (column < end && text.startsWith(indent, previous) && !text[column].isWhitespace()) {
            if (text[column] in "*+" && prefixes.any { it.kind == Format.ListItem && it.start == column }) {
                return "${text[column]} "
            }
            break
        }
        if (column > end && text.substring(previous, end).isNotBlank()) break
        end = previous
    }
    val candidate = analysis(text.replaceRange(at, at, "- "))
    return if (candidate.prefixes.any { it.kind == Format.ListItem && it.start == at }) "- " else "* "
}

private fun PostAnalysis.lineEdit(kind: Format, lines: TextRange, selection: TextRange): FormattingEdit? {
    val targets = lineTargets(kind, lines, selection.collapsed)
    if (targets.isEmpty()) return null
    val prefix = when (kind) {
        Format.Heading -> "## "
        Format.ListItem -> if (selection.collapsed && text.substring(targets.single().start, lines.end).isBlank()) {
            bullet(targets.single().start)
        } else "- "
        Format.Quote -> "> "
        else -> return null
    }
    for (range in protectedRanges) {
        if (range.overlaps(lines) && (range.start until range.end).any { text[it] in breaks }) return null
    }
    val remove = targets.all { it.marker != null }
    val edits = if (remove) targets.flatMap {
        val mark = requireNotNull(it.marker)
        listOfNotNull(TextRange(mark.start, mark.end), mark.suffix)
    } else targets.filter { kind == Format.Quote || it.marker == null }.map { TextRange(it.start) }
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
    // A changed margin can create a code block even if the source had none.
    val after = analysis(text.replaceRange(from, to, replacement))
    if (protectedShapes != after.protectedShapes) return null
    // An empty item below the selection can become a heading underline or ordinary text.
    if (after.blocks.keys.any { it !in blocks && !startsIn(it, lines) }) return null
    if (kind == Format.Quote) {
        // Enclose a mixed selection as a whole. A tab's width can change when
        // shifted, so verify the list and quote levels before changing the source.
        if (!remove) {
            val marks = after.prefixes.filter { it.kind == Format.Quote }.mapTo(HashSet()) { it.start }
            if (edits.indices.any { edits[it].start + it * prefix.length !in marks }) return null
        }
        for ((line, before) in blocks) {
            val next = after.blocks[line] ?: return null
            if (next.heading != before.heading) return null
            if (before.offset !in lines.start..lines.end) {
                if (before.containers.filterNotNull() != next.containers.filterNotNull()) return null
                continue
            }
            val plain = if (remove) next else before
            val quoted = if (remove) before else next
            if (quoted.wraps(plain)) continue
            // CommonMark accepts an implicit continuation of a paragraph. Making
            // its quote marker explicit need not change its parsed depth.
            if (plain.continuation && quoted.containers == plain.containers) continue
            // A single flush-left line after a bullet can start a separate quote.
            // Removing that mark must recover the same unindented continuation.
            val separate = targets.size == 1 && targets.single().start == plain.offset &&
                plain.continuation && plain.containers.singleOrNull() != null &&
                quoted.containers == listOf(null)
            if (!separate) return null
        }
    } else {
        // Only a list item opened on the edited lines can change around a
        // neighbouring paragraph. Keep its own bullets, quotes and heading.
        for ((line, before) in blocks) {
            if (before.offset in lines.start..lines.end) continue
            val next = after.blocks[line] ?: return null
            if (next.heading != before.heading) return null
            if (next.containers == before.containers) continue
            if (kind != Format.ListItem) return null
            val withItem = if (remove) before else next
            val withoutItem = if (remove) next else before
            val others = withItem.containers.filterNot { item ->
                item != null && startsIn(item, lines)
            }
            if (others != withoutItem.containers) return null
        }
    }
    return FormattingEdit(from, to, replacement, TextRange(shift(selection.start), shift(selection.end)))
}

/** One extra quote, with every original list item and quote in the same order. */
private fun ParagraphLine.wraps(original: ParagraphLine): Boolean {
    if (containers.size != original.containers.size + 1) return false
    val extra = original.containers.indices.firstOrNull { containers[it] != original.containers[it] }
        ?: original.containers.size
    return containers[extra] == null &&
        (extra until original.containers.size).all { containers[it + 1] == original.containers[it] }
}
