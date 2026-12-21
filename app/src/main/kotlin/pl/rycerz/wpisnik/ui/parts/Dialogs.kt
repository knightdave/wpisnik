package pl.rycerz.wpisnik.ui.parts

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import pl.rycerz.wpisnik.R

/** The app's dialog (D.15): on surfaceContainerLowest with extraLarge corners, scrolling at large text. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun WpisnikDialog(
    onDismiss: () -> Unit,
    dismissOnClickOutside: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = dismissOnClickOutside)
    Dialog(onDismissRequest = onDismiss, properties = properties) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            // The native dialog owns this whole strip, including the gutters beside the panel.
            if (dismissOnClickOutside) {
                Spacer(Modifier.matchParentSize().pointerInput(onDismiss) { detectTapGestures { onDismiss() } })
            }
            Surface(
                // A Dialog is its own window, so the activity's tag export does not reach it.
                modifier = Modifier.padding(horizontal = 20.dp).widthIn(max = 560.dp).fillMaxWidth()
                    .semantics { testTagsAsResourceId = true },
                shape = MaterialTheme.shapes.extraLarge,
                color = colors.surfaceContainerLowest,
                contentColor = colors.onSurface,
            ) {
                val scroll = rememberScrollState()
                Box {
                    Column(
                        modifier = Modifier.verticalScroll(scroll).padding(start = 24.dp, top = 24.dp, end = 24.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        content()
                    }
                    if (scroll.viewportSize > 0 && scroll.canScrollForward) {
                        val surface = colors.surfaceContainerLowest
                        Spacer(
                            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(48.dp)
                                .graphicsLayer {
                                    // Let the decision labels reach full contrast as the last row comes into view.
                                    val fractionLeft = ((scroll.maxValue - scroll.value) / size.height).coerceIn(0f, 1f)
                                    alpha = fractionLeft * fractionLeft
                                }
                                .background(Brush.verticalGradient(listOf(surface.copy(alpha = 0f), surface)))
                                .testTag("dialog-scroll-cue"),
                        )
                    }
                }
            }
        }
    }
}

/**
 * The author's name and email, shared by Settings and the composer (D.15). The typed values are remembered per
 * [editKey]. Opened with an empty name, the Name field takes focus. While [saving], the fields and Save are disabled and
 * Cancel still works. Save needs a name that is not blank and an email with an at sign.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AuthorDialog(
    editKey: Any,
    initialName: String,
    initialEmail: String,
    saving: Boolean,
    failed: Boolean,
    sentence: String?,
    onDismiss: () -> Unit,
    onSave: (name: String, email: String) -> Unit,
) {
    var name by rememberSaveable(editKey) { mutableStateOf(initialName) }
    var email by rememberSaveable(editKey) { mutableStateOf(initialEmail) }
    // The first focus is given once per edit, remembered as the typed values are: a recreation does not pull it back.
    var focusGiven by rememberSaveable(editKey) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val title = stringResource(R.string.settings_author)
    WpisnikDialog(onDismiss) {
        // Named by its title for accessibility services, as a stock AlertDialog names itself; 12 dp as WpisnikDialog's column.
        Column(Modifier.semantics { paneTitle = title }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                title,
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineSmall,
            )
            if (sentence != null) {
                // Balanced lines, as the headlines: no last word alone on its line.
                Text(
                    sentence,
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium.copy(lineBreak = LineBreak.Heading),
                )
            }
            val nameFocus = remember { FocusRequester() }
            OutlinedTextField(
                value = name,
                enabled = !saving,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.settings_author_name)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                modifier = Modifier.fillMaxWidth().focusRequester(nameFocus).testTag("author-name"),
            )
            // Asked here, in the dialog's own window, where the field is attached: an empty, enabled Name takes it.
            LaunchedEffect(editKey) {
                if (focusGiven) return@LaunchedEffect
                focusGiven = true
                if (name.isEmpty() && !saving) nameFocus.requestFocus()
            }
            OutlinedTextField(
                value = email,
                enabled = !saving,
                onValueChange = { email = it },
                label = { Text(stringResource(R.string.settings_author_email)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth().testTag("author-email"),
            )
            if (failed) {
                Text(stringResource(R.string.settings_author_save_failed), color = colors.error)
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                DialogButton(R.string.setup_cancel, onDismiss)
                DialogButton(
                    R.string.settings_save,
                    enabled = !saving && name.isNotBlank() && '@' in email,
                    onClick = { onSave(name, email) },
                )
            }
        }
    }
}

/** A text button at the end of a dialog, with a 48 dp touch target. */
@Composable
internal fun DialogButton(@StringRes label: Int, onClick: () -> Unit, enabled: Boolean = true) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
        Text(stringResource(label))
    }
}
