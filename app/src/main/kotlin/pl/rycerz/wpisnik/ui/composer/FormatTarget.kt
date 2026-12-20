package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.text.input.TextFieldState

/** Capture what the toolbar was drawn for, including the direction of the selection. */
internal class FormatTarget(field: TextFieldState) {
    private val source = field.text
    val selection = field.selection
    val composing = field.composition
    val parsed = analysis(source.toString())

    fun current(field: TextFieldState): Boolean = composing == null && field.composition == null &&
        selection == field.selection && source === field.text

    fun active(format: Format) = parsed.marked(format, selection)
}
