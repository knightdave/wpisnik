package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.placeCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.ui.parts.AuthorDialog
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons
import pl.rycerz.wpisnik.ui.parts.WpisnikMenu
import pl.rycerz.wpisnik.ui.setup.shownPath
import pl.rycerz.wpisnik.ui.theme.PostType
import java.util.Locale

/**
 * The composer (E.2): the header (D.9), one scrolling column with the title line or the opened blocks (D.10) and the
 * text (D.11), the tag suggestions (D.12) and the bottom row with Send (D.13). [gate] is the view model's input gate;
 * it stands on all three fields, which are also read-only while the editor is frozen, because the keyboard's Undo and
 * Redo do not pass an input transformation.
 */
@Composable
fun ComposerScreen(
    state: ComposerState,
    text: TextFieldState,
    title: TextFieldState,
    description: TextFieldState,
    gate: InputTransformation,
    onClose: () -> Unit,
    onFolder: (String) -> Unit,
    onLanguage: (String) -> Unit,
    onDraft: (Boolean) -> Unit,
    onToggleFields: () -> Unit,
    onSuggestion: (String) -> Unit,
    onSend: () -> Unit,
    onAuthorSave: (String, String) -> Unit,
    onAuthorDismiss: () -> Unit,
    onMessageShown: () -> Unit,
    onRetrySave: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    // The view model's gate refuses the same states; read-only also stops the keyboard's Undo and Redo.
    val frozen = !state.loaded || state.busy != null || state.author != null || state.closed
    val snackbar = remember { SnackbarHostState() }
    Messages(state.message, idle = state.busy == null, snackbar, onMessageShown, onRetrySave)
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = colors.background,
        topBar = { Header(state, onClose, onFolder, onLanguage, onDraft) },
        bottomBar = {
            Column {
                if (state.suggestions.isNotEmpty()) Suggestions(state.suggestions, onSuggestion)
                BottomRow(state, hairline = state.suggestions.isEmpty(), onSend)
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Fields(state, text, title, description, gate, frozen, onToggleFields, Modifier.padding(padding))
    }
    state.author?.let { ask ->
        AuthorDialog(
            editKey = ask.editId,
            initialName = "",
            initialEmail = "",
            saving = ask.saving,
            failed = ask.failed,
            sentence = stringResource(R.string.composer_author_help),
            onDismiss = onAuthorDismiss,
            onSave = onAuthorSave,
        )
    }
}

/**
 * Snackbars without action (D.6), except SaveFailed: it offers Retry and stays for as long as the state holds it. It is
 * shown whenever the composer is not busy, so after a Retry that did not save it comes back.
 */
@Composable
private fun Messages(
    message: ComposerMessage?,
    idle: Boolean,
    host: SnackbarHostState,
    onMessageShown: () -> Unit,
    onRetrySave: () -> Unit,
) {
    val text = message?.let { stringResource(it.text()) }
    val retry = stringResource(R.string.home_retry)
    val shown by rememberUpdatedState(onMessageShown)
    val retrySave by rememberUpdatedState(onRetrySave)
    LaunchedEffect(message, text, idle) {
        when {
            text == null -> Unit
            message == ComposerMessage.SaveFailed -> if (idle) {
                // A Retry makes the composer busy, which ends this effect; it runs again when the retry is over.
                if (host.showSnackbar(text, retry, duration = SnackbarDuration.Indefinite) == SnackbarResult.ActionPerformed) {
                    retrySave()
                }
            }
            else -> {
                host.showSnackbar(text)
                shown()
            }
        }
    }
}

private fun ComposerMessage.text(): Int = when (this) {
    ComposerMessage.CannotSendHere -> R.string.composer_cannot_send_here
    ComposerMessage.NoFreeName -> R.string.home_att_no_name_help
    ComposerMessage.SendFailed, ComposerMessage.SaveFailed -> R.string.composer_send_failed
}

/** The folder button stands when there is a folder to choose, or when the draft's folder is not a listed one (Decision 5). */
private fun ComposerState.folderShown(): Boolean = folders.isNotEmpty() && (folders.size > 1 || folder !in folders)

/** The last segment of a folder's path, `/` for the root (Decision 6). */
private fun lastSegment(path: String): String = path.trimEnd('/').substringAfterLast('/').ifEmpty { "/" }

/**
 * D.9: Close and the folder on the left, the chips on the right. When both groups do not fit on one line, the chips
 * move to a second line, where they start 16 dp from the left edge.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Header(
    state: ComposerState,
    onClose: () -> Unit,
    onFolder: (String) -> Unit,
    onLanguage: (String) -> Unit,
    onDraft: (Boolean) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp).testTag("composer-header"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.Center,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
                Icon(WpisnikIcons.Close, contentDescription = stringResource(R.string.new_post_close))
            }
            if (state.folderShown()) FolderButton(state, onFolder)
        }
        if (state.languageShown || state.visibilityShown) {
            Row(
                Modifier.padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.languageShown) LanguageChip(state, onLanguage)
                if (state.visibilityShown) VisibilityChip(state, onDraft)
            }
        }
    }
}

@Composable
private fun FolderButton(state: ComposerState, onFolder: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val segment = lastSegment(state.folder)
    val name = stringResource(R.string.composer_folder, segment)
    Box {
        TextButton(
            onClick = { open = true },
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = name },
            colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface),
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) {
            Icon(WpisnikIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            Text(segment, modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.width(4.dp))
            Icon(WpisnikIcons.ChevronDown, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        }
        WpisnikMenu(expanded = open, onDismiss = { open = false }) {
            for (path in state.folders) {
                ChoiceItem(
                    current = path == state.folder,
                    onClick = {
                        open = false
                        onFolder(path)
                    },
                ) { Text(shownPath(path), style = PostType.code) }
            }
        }
    }
}

@Composable
private fun LanguageChip(state: ComposerState, onLanguage: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val code = state.language?.uppercase(Locale.ROOT)
    val marked = ComposerField.Language in state.errors
    val word = stringResource(R.string.settings_language)
    val label = if (marked || code == null) word else code
    val name = if (marked || code == null) word else stringResource(R.string.composer_language, code)
    val required = stringResource(R.string.composer_required)
    Box {
        AssistChip(
            onClick = { open = true },
            label = { Text(label, style = MaterialTheme.typography.labelLarge) },
            modifier = Modifier.semantics {
                contentDescription = name
                if (marked) error(required)
            },
            colors = AssistChipDefaults.assistChipColors(labelColor = if (marked) colors.error else colors.onSurface),
            border = AssistChipDefaults.assistChipBorder(enabled = true, borderColor = if (marked) colors.error else colors.outline),
        )
        WpisnikMenu(expanded = open, onDismiss = { open = false }) {
            for (language in state.languages) {
                ChoiceItem(
                    current = language == state.language,
                    onClick = {
                        open = false
                        onLanguage(language)
                    },
                ) { Text(language.uppercase(Locale.ROOT)) }
            }
        }
    }
}

@Composable
private fun VisibilityChip(state: ComposerState, onDraft: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val draftWord = stringResource(R.string.home_draft)
    val label = if (state.draft) draftWord else stringResource(R.string.composer_public)
    val name = stringResource(R.string.composer_visibility, label)
    Box {
        AssistChip(
            onClick = { open = true },
            label = { Text(label, style = MaterialTheme.typography.labelLarge) },
            modifier = Modifier.semantics { contentDescription = name },
            // Only the state that needs noticing has an icon.
            leadingIcon = if (state.draft) {
                { Icon(WpisnikIcons.Draft, contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize)) }
            } else null,
            colors = AssistChipDefaults.assistChipColors(labelColor = colors.onSurface, leadingIconContentColor = colors.onSurface),
            border = AssistChipDefaults.assistChipBorder(enabled = true, borderColor = colors.outline),
        )
        WpisnikMenu(expanded = open, onDismiss = { open = false }) {
            ChoiceItem(
                current = !state.draft,
                onClick = {
                    open = false
                    onDraft(false)
                },
            ) { Text(stringResource(R.string.composer_public)) }
            ChoiceItem(
                current = state.draft,
                enabled = state.draftAllowed,
                icon = WpisnikIcons.Draft,
                onClick = {
                    open = false
                    onDraft(true)
                },
            ) {
                Column {
                    Text(draftWord)
                    if (!state.draftAllowed) {
                        // Set explicitly: left alone it would take the faint disabled colour (D.14).
                        Text(
                            stringResource(R.string.folders_draft_off),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/** A menu item that is a choice (D.14): the current one has a check, the others their own [icon] or an empty place. */
@Composable
private fun ChoiceItem(
    current: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    text: @Composable () -> Unit,
) {
    DropdownMenuItem(
        text = text,
        onClick = onClick,
        modifier = Modifier.semantics { selected = current },
        enabled = enabled,
        leadingIcon = {
            when {
                current -> Icon(WpisnikIcons.Check, contentDescription = null)
                icon != null -> Icon(icon, contentDescription = null)
                else -> Spacer(Modifier.size(24.dp))
            }
        },
    )
}

/** The scrolling column: the title line or the opened blocks, then the text. A tap below the text puts the cursor at its end. */
@Composable
private fun Fields(
    state: ComposerState,
    text: TextFieldState,
    title: TextFieldState,
    description: TextFieldState,
    gate: InputTransformation,
    frozen: Boolean,
    onToggleFields: () -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // The screen opens with the cursor in the text.
    LaunchedEffect(state.loaded) { if (state.loaded) focus.requestFocus() }
    Column(
        modifier.fillMaxSize()
            .pointerInput(text, focus) {
                detectTapGestures {
                    focus.requestFocus()
                    text.edit { placeCursorAtEnd() }
                    keyboard?.show()
                }
            }
            .verticalScroll(rememberScrollState())
            .testTag("composer-fields"),
    ) {
        if (state.fieldsOpen) {
            TitleBlock(state, title, gate, frozen, onToggleFields)
            if (state.hasDescription) DescriptionBlock(state, description, gate, frozen)
        } else {
            TitleLine(state, title, onToggleFields)
        }
        val placeholder = stringResource(R.string.composer_placeholder)
        BasicTextField(
            state = text,
            modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("composer-text"),
            readOnly = frozen,
            inputTransformation = gate,
            outputTransformation = remember(colors) { markdownStyle(colors) },
            textStyle = PostType.text.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            decorator = TextFieldDecorator { inner ->
                // The padding belongs to the field, so its touch target is never shorter than 48 dp.
                Box(Modifier.padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 14.dp)) {
                    // The field's label: shown while the text is empty, and read with the field always, as a stock
                    // text field reads its label.
                    if (text.text.isEmpty()) {
                        Text(placeholder, style = PostType.text, color = colors.onSurfaceVariant)
                    } else {
                        Box(Modifier.semantics { this.text = AnnotatedString(placeholder) })
                    }
                    inner()
                }
            },
        )
    }
}

/** D.10 closed: one button with the label, the title as it will be, and a chevron that has no name of its own. */
@Composable
private fun TitleLine(state: ComposerState, title: TextFieldState, onToggleFields: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val automatic = title.text.isBlank()
    val preview = if (automatic) state.autoTitle.ifBlank { stringResource(R.string.composer_title_auto) } else title.text.toString()
    val automaticWord = stringResource(R.string.composer_automatic)
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(onClickLabel = stringResource(R.string.composer_show_fields), role = Role.Button, onClick = onToggleFields)
                .semantics { if (automatic) stateDescription = automaticWord }
                .padding(horizontal = 16.dp)
                .testTag("composer-title-line"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.composer_title), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Text(
                preview,
                modifier = Modifier.weight(1f),
                style = PostType.note,
                color = if (automatic) colors.onSurfaceVariant else colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(12.dp))
            Icon(WpisnikIcons.ChevronDown, contentDescription = null, modifier = Modifier.size(24.dp), tint = colors.onSurfaceVariant)
        }
        HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)
    }
}

/** D.10 opened: the Title block. Its chevron is not shown while a block is marked: the blocks stay open until fixed. */
@Composable
private fun TitleBlock(
    state: ComposerState,
    title: TextFieldState,
    gate: InputTransformation,
    frozen: Boolean,
    onToggleFields: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val error = state.errors[ComposerField.Title]
    val canHide = state.errors.keys.none { it != ComposerField.Language }
    val automatic = title.text.isBlank()
    val limit = state.titleLimit
    val right = when {
        automatic -> stringResource(R.string.composer_automatic)
        limit != null -> stringResource(R.string.composer_counter, title.text.trim().length, limit)
        else -> null
    }
    Column {
        Box(Modifier.fillMaxWidth()) {
            Block(
                field = title,
                label = stringResource(R.string.composer_title),
                right = right,
                rightMarked = error is FieldError.TitleTooLong,
                error = error,
                automaticText = state.autoTitle.ifBlank { stringResource(R.string.composer_title_auto) },
                automaticLines = Int.MAX_VALUE,
                style = MaterialTheme.typography.titleLarge,
                gate = gate,
                frozen = frozen,
                padding = PaddingValues(start = 16.dp, top = 8.dp, end = if (canHide) 52.dp else 16.dp, bottom = 10.dp),
                modifier = Modifier.testTag("composer-title"),
            )
            if (canHide) {
                IconButton(onClick = onToggleFields, modifier = Modifier.align(Alignment.TopEnd).padding(end = 4.dp).size(48.dp)) {
                    Icon(
                        WpisnikIcons.ChevronUp,
                        contentDescription = stringResource(R.string.composer_hide_fields),
                        tint = colors.onSurfaceVariant,
                    )
                }
            }
        }
        BlockLine(marked = error != null)
    }
}

/** D.10 opened: the Description block; automatic text shows at most three lines until the field has focus. */
@Composable
private fun DescriptionBlock(state: ComposerState, description: TextFieldState, gate: InputTransformation, frozen: Boolean) {
    val error = state.errors[ComposerField.Description]
    var focused by remember { mutableStateOf(false) }
    Column {
        Block(
            field = description,
            label = stringResource(R.string.composer_description),
            right = if (description.text.isBlank()) stringResource(R.string.composer_automatic) else null,
            rightMarked = false,
            error = error,
            automaticText = state.autoDescription,
            automaticLines = if (focused) Int.MAX_VALUE else 3,
            style = PostType.excerpt,
            gate = gate,
            frozen = frozen,
            padding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 10.dp),
            modifier = Modifier.onFocusChanged { focused = it.isFocused }
                .testTag("composer-description"),
        )
        BlockLine(marked = error != null)
    }
}

/**
 * One opened block's field: the label line, the value, and the marked block's sentence. The label line, the sentence and
 * the block's [padding] belong to the field, so a screen reader reads them with it and the whole block takes a tap.
 */
@Composable
private fun Block(
    field: TextFieldState,
    label: String,
    right: String?,
    rightMarked: Boolean,
    error: FieldError?,
    automaticText: String,
    automaticLines: Int,
    style: TextStyle,
    gate: InputTransformation,
    frozen: Boolean,
    padding: PaddingValues,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val sentence = error?.sentence()
    BasicTextField(
        state = field,
        modifier = Modifier.fillMaxWidth().then(modifier).semantics { if (sentence != null) error(sentence) },
        readOnly = frozen,
        inputTransformation = gate,
        textStyle = style.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        decorator = TextFieldDecorator { inner ->
            Column(Modifier.padding(padding)) {
                Row(Modifier.fillMaxWidth().padding(bottom = 2.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        label,
                        modifier = Modifier.weight(1f),
                        style = typography.labelMedium,
                        color = if (error != null) colors.error else colors.onSurfaceVariant,
                    )
                    if (right != null) {
                        Text(right, style = typography.labelSmall, color = if (rightMarked) colors.error else colors.onSurfaceVariant)
                    }
                }
                Box {
                    // Clearing a field makes it automatic again: the value it will get shows in its place.
                    if (field.text.isEmpty()) {
                        Text(
                            automaticText,
                            style = style,
                            color = colors.onSurfaceVariant,
                            maxLines = automaticLines,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
                if (sentence != null) {
                    Text(sentence, modifier = Modifier.padding(top = 4.dp), style = typography.bodySmall, color = colors.error)
                }
            }
        },
    )
}

/** A block's bottom line: the hairline, or 2 dp of error while the block is marked. */
@Composable
private fun BlockLine(marked: Boolean) {
    val colors = MaterialTheme.colorScheme
    HorizontalDivider(
        thickness = if (marked) 2.dp else 1.dp,
        color = if (marked) colors.error else colors.outlineVariant,
    )
}

@Composable
private fun FieldError.sentence(): String = when (this) {
    is FieldError.TitleTooLong -> pluralStringResource(R.plurals.composer_title_limit, limit, limit)
    FieldError.Required -> stringResource(R.string.composer_required)
}

/** D.12: tags used before, in a horizontally scrolling row above the bottom row. */
@Composable
private fun Suggestions(tags: List<String>, onSuggestion: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val name = stringResource(R.string.composer_tags_used)
    Surface(color = colors.surfaceContainer) {
        Column {
            HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp)
                    .semantics { contentDescription = name }
                    .testTag("composer-suggestions"),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (tag in tags) {
                    SuggestionChip(
                        onClick = { onSuggestion(tag) },
                        label = { Text("#$tag", style = MaterialTheme.typography.labelLarge) },
                        colors = SuggestionChipDefaults.suggestionChipColors(labelColor = colors.primary),
                        border = SuggestionChipDefaults.suggestionChipBorder(enabled = true, borderColor = colors.outline),
                    )
                }
            }
        }
    }
}

/** D.13: in milestone 2 the row holds one thing, Send, at the right. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BottomRow(state: ComposerState, hairline: Boolean, onSend: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surfaceContainer) {
        Column {
            if (hairline) HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)
            FlowRow(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp)
                    .testTag("composer-bottom"),
                horizontalArrangement = Arrangement.End,
                verticalArrangement = Arrangement.Center,
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                SendButton(state, onSend)
            }
        }
    }
}

/**
 * Send, or Send as draft without its icon. From the tap until the answer it shows a progress indicator and keeps its
 * colours, so it never looks idle while sending. While a field is marked, its state names that field and why.
 */
@Composable
private fun SendButton(state: ComposerState, onSend: () -> Unit) {
    val sending = state.busy == Busy.Sending
    val label = stringResource(if (state.draft) R.string.composer_send_draft else R.string.composer_send)
    val marks = ComposerField.entries.mapNotNull { field ->
        state.errors[field]?.let { "${field.label()}: ${it.sentence()}" }
    }
    val sendingWord = stringResource(R.string.home_sending)
    val described = when {
        sending -> sendingWord
        marks.isNotEmpty() -> marks.joinToString(" ")
        else -> null
    }
    Button(
        onClick = onSend,
        enabled = state.canSend || sending,
        modifier = Modifier.testTag("composer-send").semantics { if (described != null) stateDescription = described },
        contentPadding = PaddingValues(start = 24.dp, end = if (state.draft && !sending) 24.dp else 20.dp, top = 8.dp, bottom = 8.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        if (sending) {
            Spacer(Modifier.width(8.dp))
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp).testTag("composer-sending"),
                color = LocalContentColor.current,
                strokeWidth = 2.dp,
            )
        } else if (!state.draft) {
            Spacer(Modifier.width(8.dp))
            Icon(WpisnikIcons.Send, contentDescription = null, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun ComposerField.label(): String = stringResource(
    when (this) {
        ComposerField.Title -> R.string.composer_title
        ComposerField.Description -> R.string.composer_description
        ComposerField.Language -> R.string.settings_language
    },
)
