package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.ui.text.TextRange
import pl.rycerz.wpisnik.core.post.PictureGroup
import pl.rycerz.wpisnik.core.post.PictureLine

/** The groups the field shows as pictures: every line belongs to a picture this editor can show. */
internal fun PostAnalysis.drawn(known: Set<String>): List<PictureGroup> =
    if (known.isEmpty()) emptyList() else pictures.filter { group -> group.lines.all { it.url in known } }

/** The blank line above is drawn with the picture. Without one the group stands right below a heading. */
internal fun PictureGroup.hasBlankAbove(text: CharSequence) = start >= 2 && text[start - 1] == '\n' && text[start - 2] == '\n'

/**
 * Typing never reaches the lines behind a drawn picture. The cursor steps over them, a blank line stays on both sides,
 * and Backspace right below asks [remove] for the last picture instead of eating its address.
 */
internal class PictureGuard(
    private val known: () -> Set<String>, private val remove: (PictureLine) -> Unit,
) : InputTransformation {
    override fun TextFieldBuffer.transformInput() {
        val before = originalText.toString()
        var groups = analysis(before).drawn(known())
        if (groups.isEmpty()) return
        if (changes.changeCount > 0) {
            if (!settle(before, groups)) {
                revertAllChanges()
                return
            }
            groups = analysis(toString()).drawn(known())
        }
        selection = selection.outside(groups, toString(), originalSelection)
    }

    /** False: the edit would take a part of a group. Treats several changes as one replaced range. */
    private fun TextFieldBuffer.settle(before: String, groups: List<PictureGroup>): Boolean {
        val from = changes.getOriginalRange(0).min
        val to = changes.getOriginalRange(changes.changeCount - 1).max
        val typed = changes.getRange(changes.changeCount - 1).max
        val deletes = typed == from
        for (group in groups) {
            val apart = group.end <= from || group.start >= to
            val whole = from <= group.start && to >= group.end
            if (!apart && !whole) {
                if (deletes) remove(group.lines.last())
                return false
            }
        }
        val above = groups.lastOrNull { it.end <= from }
        val below = groups.firstOrNull { it.start >= to && it !== above }
        val rest = above?.let { toString().substring(it.end) }.orEmpty()
        val kept = rest.takeWhile { it == '\n' }.length
        // Backspace on the blank line, or at the start of the text below it.
        if (above != null && deletes && kept < 2 && to <= above.end + 2 && before.startsWith("\n\n", above.end)) {
            remove(above.lines.last())
            return false
        }
        if (below != null) {
            val start = below.start + length - before.length
            val lead = toString().take(start)
            if (lead.isNotBlank() && !lead.endsWith("\n\n") && (below.start == 0 || below.hasBlankAbove(before))) {
                insert(start, 2 - lead.takeLastWhile { it == '\n' }.length)
            }
        }
        if (above != null && kept < 2 && rest.isNotBlank()) {
            // What is typed on the blank line below a picture becomes a paragraph of its own.
            if (from == to && toString().startsWith("\n", typed) && !toString().startsWith("\n\n", typed)) insert(typed, 1)
            insert(above.end, 2 - kept)
        }
        return true
    }

    /** A cursor at the same place stays in front of the new line breaks. */
    private fun TextFieldBuffer.insert(at: Int, breaks: Int) {
        val cursor = selection
        replace(at, at, "\n".repeat(breaks))
        if (cursor.collapsed && cursor.end == at) selection = cursor
    }
}

/** A cursor goes on past a picture the way it came. A selection takes a group whole. */
internal fun TextRange.outside(groups: List<PictureGroup>, text: String, old: TextRange): TextRange {
    if (!collapsed) {
        val low = groups.firstOrNull { min in it.start + 1 until it.end }?.start ?: min
        val high = groups.firstOrNull { max in it.start + 1 until it.end }?.end ?: max
        return if (reversed) TextRange(high, low) else TextRange(low, high)
    }
    var at = end
    if (old.min > at) for (group in groups.asReversed()) if (at in group.hidden(text)) {
        at = if (group.hasBlankAbove(text)) group.start - 2 else (group.start - 1).coerceAtLeast(0)
    }
    for (group in groups) if (at in group.hidden(text)) at = minOf(group.end + 1, text.length)
    return TextRange(at)
}

private fun PictureGroup.hidden(text: String): IntRange = (if (hasBlankAbove(text)) start - 1 else start)..end
