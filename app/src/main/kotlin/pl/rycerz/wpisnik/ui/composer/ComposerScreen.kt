package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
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
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.util.Locale
import kotlinx.coroutines.delay
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.ui.deliveryClock
import pl.rycerz.wpisnik.ui.enoughTimeFrom
import pl.rycerz.wpisnik.ui.parts.AuthorDialog
import pl.rycerz.wpisnik.ui.parts.BusyRing
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons
import pl.rycerz.wpisnik.ui.parts.WpisnikMenu
import pl.rycerz.wpisnik.ui.setup.shownPath
import pl.rycerz.wpisnik.ui.theme.PostType

/**
 * The composer (E.2): the header (D.9), one scrolling column with the title line or the opened blocks (D.10) and the
 * text (D.11), the tag suggestions (D.12) and the bottom row with Send (D.13). [gate] is the view model's input gate;
 * it stands on all three fields, which are also read-only while the editor is frozen, because the keyboard's Undo and
 * Redo do not pass an input transformation. Read-only reaches the fields a frame after the freeze, so each field also
 * refuses the hardware Undo and Redo shortcuts while [frozen] (asked when the key arrives) is true.
 */
@Composable
internal fun ComposerScreen(
    state: ComposerState,
    text: TextFieldState,
    title: TextFieldState,
    description: TextFieldState,
    gate: InputTransformation,
    frozen: () -> Boolean,
    onClose: () -> Unit,
    onFolder: (String) -> Unit,
    onLanguage: (String) -> Unit,
    onDraft: (Boolean) -> Unit,
    onToggleFields: () -> Unit,
    onSuggestion: (String) -> Unit,
    onSend: () -> Unit,
    onAuthorSave: (String, String) -> Unit,
    onAuthorDismiss: () -> Unit,
    onMessageShown: (Long) -> Unit,
    onRetrySave: () -> Unit,
    photoActions: PhotoActions = PhotoActions(),
    preview: PhotoPreview = { _, _ -> },
    originalPreview: OriginalPreview = { OriginalImage.Unavailable },
    onTime: (OffsetDateTime?) -> Unit = {},
    onToggleFormatting: () -> Unit = {},
    onFormat: (Format, FormatTarget) -> Unit = { _, _ -> },
    timeSource: @Composable () -> ZonedDateTime = { deliveryClock() },
    bodyGate: InputTransformation = gate,
) {
    val colors = MaterialTheme.colorScheme
    var sources by remember { mutableStateOf(false) }
    // Keyboard focus can move to a command. Keep its target until another text field is chosen.
    var editingBody by remember(text) { mutableStateOf(false) }
    // The view model's gate refuses the same states; read-only also stops the keyboard's Undo and Redo.
    val readOnly = !state.loaded || state.busy != null || state.author != null || state.closed
    val lock = FieldLock(gate, readOnly, frozen)
    var choosing by rememberSaveable { mutableStateOf(false) }
    val now = if (choosing || state.dueAt != null) timeSource() else null
    val expired = state.dueAt != null && !state.dueAt.enoughTimeFrom(requireNotNull(now).toInstant())
    val clockEnabled = !readOnly && !state.importing && !state.draft && !state.updating
    val keyboard = LocalSoftwareKeyboardController.current
    // With a landscape keyboard, the header and two rows of actions can fill
    // the entire window. Share rows without moving the header or its menus.
    BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
        val compact = maxHeight < 224.dp && maxWidth >= 600.dp
        val actionsWidth = maxWidth - 304.dp
        val time: @Composable () -> Unit = {
            state.dueAt?.let { due ->
                ScheduleBand(due, requireNotNull(now), expired, clockEnabled, compact) { onTime(null) }
            }
        }
        val hasTags = state.suggestions.isNotEmpty()
        val headerScroll = rememberScrollState()
        LaunchedEffect(compact, hasTags) {
            if (compact) {
                // Show suggestions as typing starts, then return to the menus once the tag is complete.
                withFrameNanos { }
                headerScroll.scrollTo(if (hasTags) headerScroll.maxValue else 0)
            }
        }
        Scaffold(
            containerColor = colors.background,
            topBar = {
                Row(
                    if (compact) Modifier.horizontalScroll(headerScroll) else Modifier,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Header(state, onClose, onFolder, onLanguage, onDraft, compact)
                    if (compact) time()
                    if (compact && hasTags) {
                        Box(Modifier.width(256.dp)) { Suggestions(state.suggestions, onSuggestion) }
                    }
                }
            },
            bottomBar = {
                Column {
                    if (!compact) {
                        if (hasTags) Suggestions(state.suggestions, onSuggestion)
                        time()
                    }
                    val formats: @Composable () -> Unit = {
                        FormattingBar(text, !readOnly, editingBody) { kind, target ->
                            if (editingBody) onFormat(kind, target)
                        }
                    }
                    if (state.formatted && state.suggestions.isEmpty() && state.dueAt == null) {
                        HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)
                    }
                    if (state.formatted && !compact) formats()
                    val inline = compact && state.formatted
                    Row(
                        Modifier.background(colors.surfaceContainer)
                            .then(if (inline) Modifier.horizontalScroll(rememberScrollState()) else Modifier),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (inline) Box(Modifier.width(304.dp)) { formats() }
                        BottomRow(
                            state, hairline = !state.formatted && state.suggestions.isEmpty() && state.dueAt == null, onSend,
                            onPhotos = { sources = true }, expired, clockEnabled,
                            compact = compact,
                            modifier = if (inline) Modifier.widthIn(min = actionsWidth).width(IntrinsicSize.Max) else Modifier,
                            onToggleFormatting = onToggleFormatting,
                            onClock = {
                                keyboard?.hide()
                                choosing = true
                            },
                        )
                    }
                }
            },
            snackbarHost = {
                if (state.message == null && state.removalId != null) RemovalBar(state.removalId, photoActions)
                else MessageBar(state.message, state.messageId, retryEnabled = state.busy == null, onRetrySave, onMessageShown)
            },
        ) { padding ->
            val density = LocalDensity.current
            val drop by rememberUpdatedState(photoActions.drop)
            val drag = remember(density) { PictureDrag(density) { source, spot -> drop(source, spot) } }
            val photosEnabled = !readOnly && !state.importing
            Fields(
                state, text, title, description, lock, bodyGate, onToggleFields, { editingBody = it }, Modifier.padding(padding), drag,
                pictures = { TextPictures(state, text, photosEnabled, drag, photoActions, preview, originalPreview, it) },
            ) {
                PhotoStrip(state, photosEnabled, drag, photoActions, preview, originalPreview)
                val warning = state.updateIssue?.sentence()
                if (warning != null || state.literalTags) {
                    Text(
                        warning ?: stringResource(R.string.composer_literal_tags),
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        color = if (warning == null) colors.onSurfaceVariant else colors.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
    if (sources) PhotoSources(photoActions, textFollows = remember { text.hasTextBelowCursor() }) { sources = false }
    if (choosing && clockEnabled) {
        ScheduleSheet(requireNotNull(now), state.dueAt, close = { choosing = false }) {
            choosing = false
            onTime(it)
        }
    }
    state.author?.let { AuthorQuestion(it, onAuthorDismiss, onAuthorSave) }
}

/** Sending needs an author. Each ask starts empty and keeps what was typed through a rotation or a failed save. */
@Composable
internal fun AuthorQuestion(ask: AuthorAsk, dismiss: () -> Unit, save: (name: String, email: String) -> Unit) = AuthorDialog(
    editKey = ask.editId,
    initialName = "",
    initialEmail = "",
    saving = ask.saving,
    failed = ask.failed,
    sentence = stringResource(R.string.composer_author_help),
    onDismiss = dismiss,
    onSave = save,
)

/** The stock snackbar's short time, before the accessibility settings lengthen it. */
private const val MESSAGE_TIME_MS = 4_000L

/**
 * The composer's one message bar (D.6), a function of the state, drawn as the stock snackbar draws in the slot above
 * the bottom row. SaveFailed has Retry, disabled while a write runs, and no time limit. Every other message has no
 * button and, after the standard short snackbar time on screen, is reported shown once, for its presentation
 * ([messageId]). The time belongs to the presentation: a new one replaces the bar and starts its own time, the same
 * message set again runs on, and a screen composed anew (a rotation) draws a message still in the state and starts its
 * time again. Time on screen is time while the route is at least started: stopping stops it, and coming back starts the
 * time again from the beginning.
 */
@Composable
private fun MessageBar(
    message: ComposerMessage?,
    messageId: Long,
    retryEnabled: Boolean,
    onRetrySave: () -> Unit,
    onMessageShown: (Long) -> Unit,
) {
    if (message == null) return
    val colors = MaterialTheme.colorScheme
    val saveFailed = message == ComposerMessage.SaveFailed
    if (!saveFailed) {
        val shown by rememberUpdatedState(onMessageShown)
        val time = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(
            MESSAGE_TIME_MS, containsIcons = false, containsText = true, containsControls = false,
        ) ?: MESSAGE_TIME_MS
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(messageId, lifecycle) {
            var counted = false
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (counted) return@repeatOnLifecycle
                delay(time)
                counted = true
                shown(messageId)
            }
        }
    }
    Snackbar(
        modifier = Modifier.padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite },
        action = if (saveFailed) {
            {
                TextButton(
                    onClick = onRetrySave,
                    enabled = retryEnabled,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = colors.inversePrimary,
                        disabledContentColor = colors.inverseOnSurface.copy(alpha = 0.38f),
                    ),
                ) { Text(stringResource(R.string.home_retry)) }
            }
        } else null,
    ) { Text(stringResource(message.text())) }
}

private fun ComposerMessage.text(): Int = when (this) {
    ComposerMessage.CannotSendHere -> R.string.composer_cannot_send_here
    ComposerMessage.InvalidTime -> R.string.composer_invalid_time
    ComposerMessage.CannotFormat -> R.string.format_selection
    ComposerMessage.DraftTimeRemoved -> R.string.send_draft_removed
    ComposerMessage.ChooseTimeAgain -> R.string.send_time_again
    ComposerMessage.NoFreeName -> R.string.home_att_no_name_help
    ComposerMessage.SendFailed -> R.string.composer_send_failed
    ComposerMessage.SaveFailed -> R.string.composer_save_failed
}

/**
 * What every field gets from the freeze: the view model's [gate], [readOnly] as composed, and [frozen], asked when a key
 * arrives, for the hardware Undo and Redo shortcuts that read-only does not stop until the next frame.
 */
private class FieldLock(val gate: InputTransformation, val readOnly: Boolean, val frozen: () -> Boolean)

/** Refuses Ctrl+Z, Ctrl+Shift+Z and Ctrl+Y before the field sees them while the editor is frozen. */
private fun Modifier.historyLock(lock: FieldLock): Modifier = onPreviewKeyEvent { event ->
    event.isCtrlPressed && (event.key == Key.Z || event.key == Key.Y) && lock.frozen()
}

/**
 * The layout ends a picture's room with an empty line for the cursor's own place below it, so Up would stay there. Goes
 * into the picture instead, where [gate] sends the cursor on. A selection takes the picture first, then goes on above
 * it, where the hidden blank line would stop it too. Shift+Down takes a grid as a whole, or its second line would.
 */
private fun Modifier.goPastPictures(text: TextFieldState, known: Set<String>, gate: InputTransformation) = onPreviewKeyEvent { event ->
    val at = text.selection
    val shift = event.isShiftPressed
    val up = event.key == Key.DirectionUp
    val body = text.text
    val groups = if ((up || shift && event.key == Key.DirectionDown) && event.type == KeyEventType.KeyDown &&
        !event.isAltPressed && !event.isCtrlPressed) analysis(body.toString()).drawn(known) else emptyList()
    val to = if (!up) groups.firstOrNull { at.end == it.start }?.let { minOf(it.end + 1, body.length) }
        else groups.firstOrNull { at.end in it.end..it.end + 1 }?.start
            ?: groups.firstOrNull { at.end in it.lineAbove(body) + 1..it.start }?.lineAbove(body)?.let { above ->
                // Without Shift the cursor stops between two neighbours.
                if (!shift && groups.any { it.end == above }) above + 1 else above
            }
    if (to != null) text.edit {
        selection = if (shift) TextRange(at.start, to) else TextRange(to)
        with(gate) { transformInput() }
    }
    to != null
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
    compact: Boolean,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().heightIn(min = if (compact) 48.dp else 56.dp)
            .padding(horizontal = 4.dp).testTag("composer-header"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.Center,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
                Icon(WpisnikIcons.Close, contentDescription = stringResource(R.string.new_post_close))
            }
            if (state.updating) {
                val segment = lastSegment(state.folder)
                val label = stringResource(R.string.composer_folder, segment)
                Row(Modifier.padding(horizontal = 8.dp).clearAndSetSemantics { contentDescription = label },
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(WpisnikIcons.Folder, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                    Text(segment, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else if (state.folderShown()) FolderButton(state, onFolder, compact)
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
private fun FolderButton(state: ComposerState, onFolder: (String) -> Unit, compact: Boolean) {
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
            // A scrolling header has no finite width to distribute among weighted children.
            Text(
                segment,
                modifier = if (compact) Modifier else Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.labelLarge,
            )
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
    lock: FieldLock,
    bodyGate: InputTransformation,
    onToggleFields: () -> Unit,
    onBodyFocus: (Boolean) -> Unit,
    modifier: Modifier,
    drag: PictureDrag,
    pictures: @Composable (Modifier) -> Unit,
    attachments: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // A site post opens for reading. Let the writer choose where to begin editing.
    LaunchedEffect(state.loaded) { if (state.loaded && !state.updating) focus.requestFocus() }
    val scroll = rememberScrollState()
    val inStrip = state.photos.count { it.placement == null } + state.originals.size
    var before by remember { mutableStateOf(inStrip) }
    // Photos on their way to the cursor pass through the strip.
    val count = if (state.busy == null) inStrip else before
    // Reveal the result below a long post without moving the cursor used by Place in text here.
    LaunchedEffect(count, state.photoIssue, state.importing, state.missingPhoto, state.takenPhoto, state.unusedPhotos) {
        val added = count > before
        before = count
        if (added || state.photoIssue != null || state.importing || state.missingPhoto != null ||
            state.takenPhoto != null || state.unusedPhotos.isNotEmpty()) {
            withFrameNanos { }
            scroll.scrollTo(scroll.maxValue)
        }
    }
    Box(modifier.fillMaxSize().onPlaced { drag.page = it }) { Column(
        Modifier.fillMaxSize()
            .pointerInput(text, focus) {
                detectTapGestures {
                    focus.requestFocus()
                    text.edit {
                        // Text after a closing picture needs a paragraph of its own.
                        if (!lock.frozen() && analysis(toString()).pictures.lastOrNull()?.end == length) append("\n\n")
                        placeCursorAtEnd()
                    }
                    keyboard?.show()
                }
            }
            .verticalScroll(scroll)
            .testTag("composer-fields"),
    ) {
        if (state.fieldsOpen || !state.hasTitle) {
            if (state.hasTitle) TitleBlock(state, title, lock, onToggleFields) { onBodyFocus(false) }
            if (state.hasDescription) DescriptionBlock(state, description, lock) { onBodyFocus(false) }
        } else {
            TitleLine(state, title, onToggleFields)
        }
        val placeholder = stringResource(R.string.composer_placeholder)
        val drawn = DrawnPictures(state.pictures.keys, LocalDensity.current)
        Box { BasicTextField(
            state = text,
            modifier = Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged { if (it.isFocused) onBodyFocus(true) }
                .historyLock(lock).goPastPictures(text, state.pictures.keys, bodyGate).testTag("composer-text"),
            readOnly = lock.readOnly,
            inputTransformation = bodyGate,
            outputTransformation = remember(colors, state.formatted, drawn) { composerStyle(colors, state.formatted, drawn) },
            onTextLayout = { drag.layout = it },
            textStyle = PostType.text.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            decorator = TextFieldDecorator { inner ->
                // The padding belongs to the field, so its touch target is never shorter than 48 dp.
                Box(Modifier.padding(bodyPadding)) {
                    // The field's label: shown while the text is empty, and read with the field always, as a stock
                    // text field reads its label.
                    if (text.text.isEmpty()) {
                        // 3 dp clear of the caret, which stands at the text's start; typed text starts at 16 dp.
                        Text(placeholder, modifier = Modifier.padding(start = 3.dp), style = PostType.text, color = colors.onSurfaceVariant)
                    } else {
                        Box(Modifier.semantics { this.text = AnnotatedString(placeholder) })
                    }
                    inner()
                }
            },
        )
        pictures(Modifier.matchParentSize().padding(bodyPadding)) }
        attachments()
    }
    DragLayer(drag, scroll) }
}

private val bodyPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)

/** The closing hashtags are no text of the post. */
private fun TextFieldState.hasTextBelowCursor(): Boolean {
    val end = analysis(text.toString()).tags.bodyEnd
    return selection.end < end && text.substring(selection.end, end).isNotBlank()
}

/** D.10 closed: one button with the label, the title as it will be, and a chevron that has no name of its own. */
@Composable
private fun TitleLine(state: ComposerState, title: TextFieldState, onToggleFields: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val automatic = title.text.isBlank()
    // Before there is a first sentence the line speaks in the app's voice; the automatic title is the owner's words.
    val hint = automatic && state.autoTitle.isBlank()
    val preview = when {
        hint && state.updating -> stringResource(R.string.composer_empty_title)
        hint -> stringResource(R.string.composer_title_auto)
        automatic -> state.autoTitle
        else -> title.text.toString()
    }
    val automaticWord = stringResource(R.string.composer_automatic)
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(onClickLabel = stringResource(R.string.composer_show_fields), role = Role.Button, onClick = onToggleFields)
                .semantics { if (automatic && (!state.updating || !hint)) stateDescription = automaticWord }
                .padding(horizontal = 16.dp)
                .testTag("composer-title-line"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.composer_title), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Text(
                preview,
                modifier = Modifier.weight(1f),
                style = if (hint) MaterialTheme.typography.bodyMedium else PostType.note,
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
    lock: FieldLock,
    onToggleFields: () -> Unit,
    onFocus: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val error = state.errors[ComposerField.Title]
    val canHide = state.errors.keys.none { it != ComposerField.Language }
    val automatic = title.text.isBlank()
    val limit = state.titleLimit
    val right = when {
        automatic && state.updating && state.autoTitle.isBlank() -> null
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
                automaticText = state.autoTitle.ifBlank { stringResource(if (state.updating) R.string.composer_empty_title else R.string.composer_title_auto) },
                automaticStyle = if (state.autoTitle.isBlank()) MaterialTheme.typography.bodyMedium else null,
                automaticLines = Int.MAX_VALUE,
                style = PostType.title.copy(fontSize = 20.sp, lineHeight = 26.sp),
                lock = lock,
                padding = PaddingValues(start = 16.dp, top = 8.dp, end = if (canHide) 52.dp else 16.dp, bottom = 10.dp),
                modifier = Modifier.onFocusChanged { if (it.isFocused) onFocus() }.testTag("composer-title"),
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
private fun DescriptionBlock(state: ComposerState, description: TextFieldState, lock: FieldLock, onFocus: () -> Unit) {
    val error = state.errors[ComposerField.Description]
    var focused by remember { mutableStateOf(false) }
    Column {
        Block(
            field = description,
            label = stringResource(R.string.composer_description),
            right = if (description.text.isBlank() && (!state.updating || state.autoDescription.isNotBlank()))
                stringResource(R.string.composer_automatic) else null,
            rightMarked = false,
            error = error,
            automaticText = state.autoDescription,
            automaticStyle = null,
            automaticLines = if (focused) Int.MAX_VALUE else 3,
            style = PostType.excerpt,
            lock = lock,
            padding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 10.dp),
            modifier = Modifier.onFocusChanged {
                focused = it.isFocused
                if (focused) onFocus()
            }.testTag("composer-description"),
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
    automaticStyle: TextStyle?,
    automaticLines: Int,
    style: TextStyle,
    lock: FieldLock,
    padding: PaddingValues,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val sentence = error?.sentence()
    BasicTextField(
        state = field,
        modifier = Modifier.fillMaxWidth().then(modifier).historyLock(lock).semantics { if (sentence != null) error(sentence) },
        readOnly = lock.readOnly,
        inputTransformation = lock.gate,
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
                    // Clearing a field makes it automatic again (white space alone too, as the post is made): the
                    // value it will get shows in its place.
                    if (field.text.isBlank()) {
                        Text(
                            automaticText,
                            style = automaticStyle ?: style,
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

@Composable
private fun UpdateIssue.sentence() = stringResource(when (this) {
    UpdateIssue.AmbiguousTags -> R.string.composer_unfinished_block
    UpdateIssue.Unsupported -> R.string.composer_unsupported_update
})

@Composable
private fun ComposerState.photoBlock(): String? = when {
    missingPhoto != null -> stringResource(R.string.photo_missing, originals.size + missingPhoto + 1)
    importing -> stringResource(R.string.photo_adding)
    else -> null
}

/** Keep Send at the right even when it needs a line of its own. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BottomRow(
    state: ComposerState,
    hairline: Boolean,
    onSend: () -> Unit,
    onPhotos: () -> Unit,
    expired: Boolean,
    clockEnabled: Boolean,
    compact: Boolean,
    modifier: Modifier,
    onToggleFormatting: () -> Unit,
    onClock: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier = modifier, color = colors.surfaceContainer) {
        Column {
            if (hairline) HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)
            val inset = if (compact) 0.dp else 4.dp
            FlowRow(
                Modifier.fillMaxWidth().heightIn(min = 48.dp + inset * 2)
                    .padding(start = 4.dp, end = 12.dp, top = inset, bottom = inset)
                    .testTag("composer-bottom"),
                horizontalArrangement = Arrangement.End,
                verticalArrangement = Arrangement.Center,
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                val photoBlock = state.photoBlock()
                IconButton(
                    onClick = onPhotos,
                    colors = IconButtonDefaults.iconButtonColors(contentColor = colors.primary),
                    enabled = state.loaded && !state.closed && state.busy == null && !state.importing &&
                        state.author == null && state.missingPhoto == null,
                    modifier = Modifier.testTag("composer-add-photo").semantics {
                        if (photoBlock != null) stateDescription = photoBlock
                    },
                ) {
                    Icon(WpisnikIcons.Image, stringResource(R.string.photo_add))
                }
                if (!state.updating) ScheduleButton(clockEnabled, state.draft, state.dueAt != null, onClock)
                val reason = if (!state.formattingAvailable) stringResource(R.string.format_mdx) else null
                FormatButton(
                    R.string.formatting, state.formatted,
                    state.formattingAvailable && state.loaded && !state.closed && state.busy == null && state.author == null,
                    onToggleFormatting, Modifier.testTag("composer-format").semantics { if (reason != null) stateDescription = reason },
                ) { FormatLetter("Aa") }
                Spacer(Modifier.weight(1f))
                SendButton(state, expired, onSend)
            }
        }
    }
}

/**
 * Send, or Send as draft without its icon. While sending it takes no tap but keeps its colours and its width: a
 * progress ring takes the icon's place, or, for Send as draft, stands centred over the label, which keeps its place
 * and stays the button's name but is not drawn. The ring is decoration; the button's state says Sending. While a field
 * is marked, the state names that field and why.
 */
@Composable
private fun SendButton(state: ComposerState, expired: Boolean, onSend: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val sending = state.busy == Busy.Sending
    val label = stringResource(when {
        state.updating -> R.string.composer_update
        state.draft -> R.string.composer_send_draft
        state.dueAt != null -> R.string.send_later
        else -> R.string.composer_send
    })
    val marks = ComposerField.entries.mapNotNull { field ->
        state.errors[field]?.let { "${field.label()}: ${it.sentence()}" }
    }
    val photoBlock = state.photoBlock()
    val sendingWord = stringResource(R.string.home_sending)
    val described = when {
        sending -> sendingWord
        expired -> stringResource(R.string.composer_invalid_time)
        state.updateIssue != null -> state.updateIssue.sentence()
        photoBlock != null -> photoBlock
        state.takenPhoto != null -> stringResource(R.string.photo_taken, state.takenPhoto)
        !state.canSend && state.photoIssue == PhotoIssue.Folder -> stringResource(R.string.photo_folder)
        marks.isNotEmpty() -> marks.joinToString(" ")
        else -> null
    }
    Button(
        onClick = onSend,
        enabled = state.canSend && !sending && !expired,
        modifier = Modifier.testTag("composer-send").semantics { if (described != null) stateDescription = described },
        colors = if (sending) {
            ButtonDefaults.buttonColors(disabledContainerColor = colors.primary, disabledContentColor = colors.onPrimary)
        } else ButtonDefaults.buttonColors(),
        contentPadding = PaddingValues(start = 24.dp, end = if (state.draft) 24.dp else 20.dp, top = 8.dp, bottom = 8.dp),
    ) {
        if (state.draft) {
            Box(contentAlignment = Alignment.Center) {
                // Not alpha: a node drawn fully transparent is left out by accessibility services.
                Text(
                    label,
                    modifier = Modifier.drawWithContent { if (!sending) drawContent() },
                    style = MaterialTheme.typography.labelLarge,
                )
                if (sending) BusyRing("composer-sending")
            }
        } else {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.width(8.dp))
            if (sending) BusyRing("composer-sending") else Icon(WpisnikIcons.Send, contentDescription = null, modifier = Modifier.size(18.dp))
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
