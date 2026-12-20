package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange

/** Capture what the toolbar was drawn for, including the direction of the selection. */
internal class FormatTarget(field: TextFieldState) {
    private val source = field.text
    val selection = field.selection
    val composing = field.composition
    val parsed = analysis(source.toString())

    private val first = source.lastIndexOfAny(charArrayOf('\r', '\n'), selection.min - 1) + 1
    private val last = source.indexOfAny(charArrayOf('\r', '\n'), maxOf(selection.min, selection.max - 1))
        .let { if (it < 0) source.length else it }
    val protectedBlock = parsed.protectedBlocks.any { it.start <= last && it.end >= first }
    private val cutsInline = parsed.protectedRanges.any {
        it.start < selection.max && it.end > selection.min && (selection.min > it.start || selection.max < it.end)
    }
    private val inline = parsed.inlineTarget(selection, TextRange(first, last))
    private val content = parsed.prefixes.filter { it.start in first until last }.maxOfOrNull { it.end } ?: first
    private val empty = selection.collapsed && (content until last).all { source[it].isWhitespace() }

    // A row of stars can become a thematic break. Do not parse candidate edits as the cursor moves.
    fun needsWord(kind: Format) = empty && (kind == Format.Bold ||
        kind == Format.Italic && content > first && source.subSequence(first, content).contains('*'))

    fun invalidSelection(kind: Format) = cutsInline ||
        (kind == Format.Bold || kind == Format.Italic || kind == Format.Link) && inline == null

    // A direct command may finish the current word. Never apply an earlier gesture to a new composition.
    fun current(field: TextFieldState): Boolean = composing == field.composition &&
        selection == field.selection && source === field.text

    fun active(format: Format) = parsed.marked(format, selection)
}
