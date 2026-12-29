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

/** The end of the line above, or 0 when the picture starts the text. */
internal fun PictureGroup.lineAbove(text: CharSequence) = (start - if (hasBlankAbove(text)) 2 else 1).coerceAtLeast(0)

/**
 * Typing never reaches the lines behind a drawn picture. The cursor steps over them, a blank line stays on both sides,
 * and Backspace right below asks [remove] for the last picture instead of eating its address. Also applied to the
 * editor's own changes, such as a format.
 */
internal class PictureGuard(
    private val known: () -> Set<String>, private val remove: (PictureLine) -> Unit,
) : InputTransformation {
    override fun TextFieldBuffer.transformInput() {
        guard()
    }

    /** False when the edit was refused and undone. */
    private fun TextFieldBuffer.guard(): Boolean {
        val before = originalText.toString()
        var groups = analysis(before).drawn(known())
        if (groups.isEmpty()) return true
        if (changes.changeCount > 0) {
            if (!settle(before, groups)) {
                revertAllChanges()
                return false
            }
            groups = analysis(toString()).drawn(known())
        } else if (selection.collapsed && makePlace(groups)) return true
        // An edit leaves the cursor where it began. Only a key or a finger goes around a picture.
        val old = if (changes.changeCount > 0 && selection.collapsed) TextRange(originalSelection.min) else originalSelection
        selection = selection.outside(groups, toString(), old)
        return true
    }

    /** For a format. False, with nothing changed, when it is meant for a picture or would turn one into text. */
    fun TextFieldBuffer.keepPictures(): Boolean {
        val groups = analysis(originalText.toString()).drawn(known())
        val from = if (changes.changeCount > 0) changes.getOriginalRange(0).min else return true
        val kept = groups.none { from in it.start until it.end } && guard() &&
            analysis(toString()).drawn(known()).sumOf { it.lines.size } == groups.sumOf { it.lines.size }
        if (!kept) revertAllChanges()
        return kept
    }

    /** False: the edit would take a part of a group. Treats several changes as one replaced range. */
    private fun TextFieldBuffer.settle(before: String, groups: List<PictureGroup>): Boolean {
        val from = changes.getOriginalRange(0).min
        val to = changes.getOriginalRange(changes.changeCount - 1).max
        val typed = changes.getRange(changes.changeCount - 1).max
        val deletes = typed == from
        val backspace = deletes && originalSelection == TextRange(to)
        for (group in groups) {
            val apart = group.end <= from || group.start >= to
            val whole = from <= group.start && to >= group.end
            if (!apart && !whole) {
                if (backspace) remove(group.lines.last())
                return false
            }
        }
        val above = groups.lastOrNull { it.end <= from }
        val below = groups.firstOrNull { it.start >= to && it !== above }
        val kept = above?.let { toString().breaksFrom(it.end) } ?: 0
        // The blank line below a picture is its own, and Backspace there means the picture even when more lines follow.
        if (above != null && deletes && (kept < 2 || backspace && from == above.end) &&
            to <= above.end + 2 && before.startsWith("\n\n", above.end)) {
            if (backspace) remove(above.lines.last())
            return false
        }
        if (above != null && kept < 2) {
            val rest = toString().substring(above.end)
            if (!stands(above, above.start) || rest.isNotBlank() && before.startsWith("\n\n", above.end)) {
                // What is typed on the blank line below a picture becomes a paragraph of its own.
                if (from == to && toString().breaksFrom(typed) == 1) insert(typed, 1)
                insert(above.end, 2 - kept)
            }
        }
        if (below != null) {
            var start = below.start + length - before.length
            val onlyBreaks = deletes && before.substring(from, to).all { it == '\n' }
            // The break right above a picture stays when its line is deleted, or the cursor would land below the picture.
            // Only an empty line that starts the text can go for good.
            if (deletes && to == below.start && !(from == 0 && onlyBreaks)) insert(start++, 1)
            val lead = toString().take(start)
            val breaks = lead.takeLastWhile { it == '\n' }.length
            val parted = lead.isNotBlank() && below.hasBlankAbove(before)
            if (breaks < 2) {
                if (parted || !stands(below, start)) insert(start, 2 - breaks)
            } else if (selection == TextRange(start - 1)) {
                // Enter at the end of a heading right above makes a line for words. Delete gives the last such line up.
                val gaveUpLine = onlyBreaks && above?.end != start - 2
                if (gaveUpLine) selection = TextRange(start - 2) else insert(start, 1)
            }
        }
        return true
    }

    private fun TextFieldBuffer.stands(group: PictureGroup, start: Int) =
        analysis(toString()).pictures.any { it.start == start && it.lines.size == group.lines.size }

    /**
     * Above a picture that starts the text, and between two groups, there is no line to write on. Add one as soon as
     * the cursor goes there.
     */
    private fun TextFieldBuffer.makePlace(groups: List<PictureGroup>): Boolean {
        val at = selection.end
        val up = originalSelection.risesTo(at)
        if (up && groups.first().start == 0 && at <= groups.first().end) {
            insert(0, 1)
            selection = TextRange(0)
            return true
        }
        val (above, below) = groups.zipWithNext().firstOrNull { (above, below) ->
            below.start == above.end + 2 && (at == above.end + 1 || if (up) at in below.start..below.end else at in above.start..above.end)
        } ?: return false
        insert(below.start, 1)
        selection = TextRange(above.end + 1)
        return true
    }

    /** A cursor at the same place stays in front of the new line breaks. */
    private fun TextFieldBuffer.insert(at: Int, breaks: Int) {
        val cursor = selection
        replace(at, at, "\n".repeat(breaks))
        if (cursor.collapsed && cursor.end == at) selection = cursor
    }
}

private fun String.breaksFrom(at: Int) = (at until length).takeWhile { this[it] == '\n' }.size

/** A cursor and the edges of a selection go on past a picture the way they came, so a selection takes a group whole. */
internal fun TextRange.outside(groups: List<PictureGroup>, text: String, old: TextRange): TextRange {
    if (!collapsed) {
        fun edge(at: Int, was: Int): Int {
            val group = groups.firstOrNull { at in it.start + 1 until it.end } ?: return at
            // A finger can wander inside the picture. Only a key's single step off its edge turns back.
            return when {
                was == group.end -> if (at == group.end - 1) group.start else group.end
                was == group.start -> if (at == group.start + 1) group.end else group.start
                was > group.end -> group.start
                else -> group.end
            }
        }
        val range = TextRange(edge(start, old.start), edge(end, old.end))
        if (!range.collapsed) return range
    }
    var at = end
    if (old.risesTo(at)) for (group in groups.asReversed()) if (at in group.hidden(text)) {
        at = group.lineAbove(text)
    }
    for (group in groups) if (at in group.hidden(text)) at = minOf(group.end + 1, text.length)
    return TextRange(at)
}

/** The cursor comes from below [at], or a selection shrinks to its upper edge. */
private fun TextRange.risesTo(at: Int) = end > at || !collapsed && min == at

private fun PictureGroup.hidden(text: String): IntRange = (if (hasBlankAbove(text)) start - 1 else start)..end
