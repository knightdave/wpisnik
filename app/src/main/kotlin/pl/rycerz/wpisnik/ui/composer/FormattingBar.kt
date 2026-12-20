package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons

@Composable
internal fun FormatButton(
    label: Int, active: Boolean, enabled: Boolean, onClick: () -> Unit,
    modifier: Modifier = Modifier, content: @Composable () -> Unit,
) {
    val name = stringResource(label)
    val colors = MaterialTheme.colorScheme
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.semantics {
            contentDescription = name
            selected = active
        },
        colors = if (active) IconButtonDefaults.iconButtonColors(
            containerColor = colors.tertiaryContainer, contentColor = colors.onTertiaryContainer,
        ) else IconButtonDefaults.iconButtonColors(contentColor = colors.primary),
        content = content,
    )
}

// These letters are the icons. The accessible action name is localised separately.
@Composable
internal fun FormatLetter(text: String) {
    Text(text, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
}

@Composable
internal fun FormattingBar(
    text: TextFieldState, enabled: Boolean, editingBody: Boolean, perform: (Format, FormatTarget) -> Unit,
) {
    val target = FormatTarget(text)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).horizontalScroll(rememberScrollState())
                .padding(horizontal = 4.dp).testTag("format-controls"),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            for (kind in Format.entries) {
                val label = when (kind) {
                    Format.Bold -> R.string.format_bold
                    Format.Italic -> R.string.format_italic
                    Format.Heading -> R.string.format_heading
                    Format.Link -> R.string.format_link
                    Format.ListItem -> R.string.format_list
                    Format.Quote -> R.string.format_quote
                }
                val active = if (editingBody) target.mark(kind) else null
                val reason = when {
                    !editingBody -> stringResource(R.string.format_focus)
                    target.protectedBlock -> stringResource(R.string.format_protected)
                    target.needsWord(kind) -> stringResource(R.string.format_word)
                    active == null -> stringResource(R.string.format_selection)
                    else -> null
                }
                FormatButton(
                    label, active == true, enabled && reason == null,
                    onClick = { perform(kind, target) },
                    modifier = Modifier.semantics { if (reason != null) stateDescription = reason },
                ) {
                    when (kind) {
                        Format.Bold -> FormatLetter("B")
                        Format.Italic -> Icon(WpisnikIcons.Italic, null)
                        Format.Heading -> FormatLetter("H")
                        Format.Link -> Icon(WpisnikIcons.Link, null)
                        Format.ListItem -> Icon(WpisnikIcons.ListItem, null)
                        Format.Quote -> Icon(WpisnikIcons.Quote, null)
                    }
                }
            }
        }
    }
}
