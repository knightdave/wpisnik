package pl.rycerz.wpisnik.ui.setup

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.valid
import pl.rycerz.wpisnik.ui.theme.AppBarHeight

private enum class FoldersDialog { DEFAULT, MEDIA, ADDRESS }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FoldersScreen(
    state: FoldersState,
    mediaChoices: List<String>,
    onBack: () -> Unit,
    onDefault: (String) -> Unit,
    onMedia: (String) -> Unit,
    onMediaPrefix: (String) -> Unit,
    onListed: (String, Boolean) -> Unit,
    onDone: () -> Unit,
    onDraftSwitch: (String, Boolean) -> Unit,
    editingEnabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val profile = state.profile
    var dialog by rememberSaveable { mutableStateOf<FoldersDialog?>(null) }
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.folders_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                        Icon(FoldersBackIcon, stringResource(R.string.setup_back))
                    }
                },
                expandedHeight = AppBarHeight,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background),
            )
        },
        bottomBar = {
            Box(
                Modifier.fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Button(onClick = onDone, enabled = editingEnabled && state.canFinish, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.folders_done))
                }
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
                .verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
        ) {
            ChoiceRow(
                icon = FolderIcon,
                enabled = editingEnabled,
                headline = stringResource(R.string.folders_new_posts),
                value = folderWithCount(profile.defaultFolder, state.counts[profile.defaultFolder], posts = true),
                onClick = { dialog = FoldersDialog.DEFAULT },
            )
            MediaRows(profile.media, editingEnabled, onMedia = { dialog = FoldersDialog.MEDIA }, onAddress = { dialog = FoldersDialog.ADDRESS })
            val others = profile.folders.filter { it.path != profile.defaultFolder }
            if (state.noneFound) {
                Text(
                    stringResource(R.string.folders_none_found),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else if (others.isNotEmpty()) {
                SectionHeader(R.string.folders_also_list)
                others.forEach { folder -> ListedRow(folder, state.counts[folder.path], editingEnabled, onListed) }
            }
            if (state.switchable.isNotEmpty()) {
                SectionHeader(R.string.folders_drafts)
                Text(
                    stringResource(R.string.folders_drafts_help),
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                state.switchable.forEach { path -> DraftRow(profile.folders.first { it.path == path }, editingEnabled, onDraftSwitch) }
            }
            SectionHeader(R.string.folders_new_post)
            Preview(state)
            if (state.previewNote != null) {
                Text(
                    state.previewNote,
                    modifier = Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
    when (dialog) {
        FoldersDialog.DEFAULT -> DefaultFolderDialog(
            folders = profile.folders.filter { it.listed || it.path == profile.defaultFolder },
            selected = profile.defaultFolder,
            counts = state.counts,
            onDismiss = { dialog = null },
            onChoose = { dialog = null; onDefault(it) },
        )
        FoldersDialog.MEDIA -> MediaFolderDialog(
            media = profile.media,
            choices = mediaChoices,
            onDismiss = { dialog = null },
            onChoose = { dialog = null; onMedia(it) },
        )
        FoldersDialog.ADDRESS -> AddressDialog(
            prefix = profile.media.urlPrefix,
            onDismiss = { dialog = null },
            onChoose = { dialog = null; onMediaPrefix(it) },
        )
        null -> Unit
    }
}

private val MonoValue @Composable get() = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)

/** A folder path for display: the repository root is "/". */
internal fun shownPath(path: String): String = path.ifEmpty { "/" }

@Composable
private fun folderWithCount(path: String, count: Int?, posts: Boolean): String = when {
    count == null -> shownPath(path)
    posts -> pluralStringResource(R.plurals.folders_path_posts, count, shownPath(path), count)
    else -> pluralStringResource(R.plurals.folders_path_files, count, shownPath(path), count)
}

@Composable
private fun SectionHeader(@StringRes text: Int) {
    Text(
        stringResource(text),
        modifier = Modifier.padding(start = 16.dp, top = 20.dp, end = 16.dp, bottom = 6.dp).semantics { heading() },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.titleSmall,
    )
}

@Composable
private fun ChoiceRow(
    icon: ImageVector,
    headline: String,
    value: String,
    onClick: () -> Unit,
    enabled: Boolean,
    mono: Boolean = true,
    error: String? = null,
    valueIsError: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    ListItem(
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        supportingContent = {
            Column {
                Text(
                    value,
                    color = if (valueIsError || error != null) colors.error else colors.onSurfaceVariant,
                    style = if (mono) MonoValue else MaterialTheme.typography.bodyMedium,
                )
                if (error != null) {
                    Text(error, color = colors.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        leadingContent = { Icon(icon, contentDescription = null, tint = colors.onSurfaceVariant) },
        trailingContent = { Icon(ChevronIcon, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp)) },
        colors = ListItemDefaults.colors(containerColor = colors.background),
    ) { Text(headline) }
    HorizontalDivider(color = colors.outlineVariant)
}

@Composable
private fun MediaRows(media: MediaRule, enabled: Boolean, onMedia: () -> Unit, onAddress: () -> Unit) {
    val photos = stringResource(R.string.folders_photos)
    when {
        media.naming == BESIDE_POST -> ChoiceRow(PhotoIcon, photos, stringResource(R.string.folders_beside_post), onMedia, enabled, mono = false)
        media.folder.isEmpty() -> ChoiceRow(PhotoIcon, photos, stringResource(R.string.folders_choose_folder), onMedia, enabled, mono = false, valueIsError = true)
        else -> {
            // Check each half on its own, so the row at fault is the one that says so.
            val folderOk = MediaRule(media.folder, "/", media.naming).valid()
            val prefixOk = MediaRule("media", media.urlPrefix, media.naming).valid()
            ChoiceRow(PhotoIcon, photos, media.folder, onMedia, enabled, error = if (folderOk) null else stringResource(R.string.folders_media_invalid))
            ChoiceRow(
                LinkIcon,
                stringResource(R.string.folders_address),
                media.urlPrefix.ifEmpty { " " },
                onAddress,
                enabled,
                error = if (prefixOk) null else stringResource(R.string.folders_address_invalid),
            )
        }
    }
}

@Composable
private fun ListedRow(folder: Folder, count: Int?, enabled: Boolean, onListed: (String, Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    ListItem(
        modifier = Modifier.toggleable(enabled = enabled, value = folder.listed, role = Role.Checkbox) { onListed(folder.path, it) },
        supportingContent = count?.let {
            {
                Text(
                    if (folder.detected) pluralStringResource(R.plurals.folders_posts, it, it)
                    else pluralStringResource(R.plurals.folders_files, it, it),
                )
            }
        },
        leadingContent = { Checkbox(enabled = enabled, checked = folder.listed, onCheckedChange = null) },
        colors = ListItemDefaults.colors(containerColor = colors.background),
    ) { Text(shownPath(folder.path), style = MonoValue) }
    HorizontalDivider(color = colors.outlineVariant)
}

@Composable
private fun DraftRow(folder: Folder, enabled: Boolean, onDraftSwitch: (String, Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val on = folder.draftSwitch
    ListItem(
        // The whole row is the switch: one focus stop named by the path and its state line, and a row-sized target.
        modifier = Modifier.toggleable(enabled = enabled, value = on, role = Role.Switch) { onDraftSwitch(folder.path, it) },
        supportingContent = {
            Text(stringResource(if (on) R.string.folders_draft_on else R.string.folders_draft_off), color = colors.onSurfaceVariant)
        },
        trailingContent = { Switch(enabled = enabled, checked = on, onCheckedChange = null) },
        colors = ListItemDefaults.colors(containerColor = colors.background),
    ) { Text(shownPath(folder.path), style = MonoValue) }
    HorizontalDivider(color = colors.outlineVariant)
}

@Composable
private fun Preview(state: FoldersState) {
    val colors = MaterialTheme.colorScheme
    val text = buildAnnotatedString {
        withStyle(SpanStyle(color = colors.onSurfaceVariant)) { append(state.previewPath) }
        if (state.previewLines.isNotEmpty()) append('\n').append(state.previewLines)
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        color = colors.surfaceContainerHigh,
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(text, modifier = Modifier.testTag("preview"), color = colors.onSurface, style = PreviewStyle)
            if (state.previewDraft != null) {
                Text(
                    stringResource(R.string.folders_draft_also),
                    modifier = Modifier.padding(top = 8.dp),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                )
                Text(state.previewDraft, modifier = Modifier.testTag("preview-draft"), color = colors.onSurface, style = PreviewStyle)
            }
        }
    }
}

private val PreviewStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 19.sp)

@Composable
private fun DefaultFolderDialog(
    folders: List<Folder>,
    selected: String,
    counts: Map<String, Int>,
    onDismiss: () -> Unit,
    onChoose: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.folders_new_posts)) },
        text = {
            Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
                folders.forEach { folder ->
                    RadioRow(
                        label = folderWithCount(folder.path, counts[folder.path], posts = folder.detected),
                        mono = true,
                        selected = folder.path == selected,
                        onClick = { onChoose(folder.path) },
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = { DialogButton(R.string.setup_cancel, onClick = onDismiss) },
    )
}

@Composable
private fun MediaFolderDialog(media: MediaRule, choices: List<String>, onDismiss: () -> Unit, onChoose: (String) -> Unit) {
    val current = media.folder.takeUnless { media.naming == BESIDE_POST }.orEmpty()
    // null: nothing chosen yet; "" with another = true: the text field.
    var choice by rememberSaveable { mutableStateOf(current.takeIf { it in choices }) }
    var another by rememberSaveable { mutableStateOf(current.isNotEmpty() && current !in choices) }
    var typed by rememberSaveable { mutableStateOf(if (another) current else "") }
    val result = if (another) typed.trim() else choice
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.folders_photos)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Column(Modifier.selectableGroup()) {
                    choices.forEach { path ->
                        RadioRow(path, mono = true, selected = !another && choice == path, onClick = { another = false; choice = path })
                    }
                    RadioRow(stringResource(R.string.folders_another_folder), mono = false, selected = another, onClick = { another = true })
                }
                if (another) {
                    OutlinedTextField(
                        value = typed,
                        onValueChange = { typed = it },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("another-folder"),
                        label = { Text(stringResource(R.string.folders_another_folder)) },
                        singleLine = true,
                        textStyle = MonoValue,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    )
                }
            }
        },
        confirmButton = { DialogButton(R.string.folders_ok, enabled = !result.isNullOrEmpty()) { result?.let(onChoose) } },
        dismissButton = { DialogButton(R.string.setup_cancel, onClick = onDismiss) },
    )
}

@Composable
private fun AddressDialog(prefix: String, onDismiss: () -> Unit, onChoose: (String) -> Unit) {
    var typed by rememberSaveable { mutableStateOf(prefix) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.folders_address)) },
        text = {
            OutlinedTextField(
                value = typed,
                onValueChange = { typed = it },
                modifier = Modifier.fillMaxWidth().testTag("address-prefix"),
                label = { Text(stringResource(R.string.folders_address)) },
                singleLine = true,
                textStyle = MonoValue,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            )
        },
        confirmButton = { DialogButton(R.string.folders_ok) { onChoose(typed) } },
        dismissButton = { DialogButton(R.string.setup_cancel, onClick = onDismiss) },
    )
}

@Composable
private fun RadioRow(label: String, mono: Boolean, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(
            label,
            modifier = Modifier.padding(start = 12.dp),
            style = if (mono) MonoValue else MaterialTheme.typography.bodyLarge,
        )
    }
}

@Composable
private fun DialogButton(@StringRes label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
        Text(stringResource(label))
    }
}

// The mockups' outline icons, as on the setup screen.
private fun foldersIcon(name: String, path: String, autoMirror: Boolean = false): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = autoMirror).addPath(
        pathData = PathParser().parsePathString(path).toNodes(),
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()

private val FoldersBackIcon = foldersIcon("Back", "M20 12H4M11 5l-7 7 7 7", autoMirror = true)
private val FolderIcon = foldersIcon("Folder", "M3 7.5a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v7.5a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z")
private const val PHOTO_FRAME = "M5.5 5h13A2.5 2.5 0 0 1 21 7.5v9a2.5 2.5 0 0 1-2.5 2.5h-13A2.5 2.5 0 0 1 3 16.5v-9A2.5 2.5 0 0 1 5.5 5z"
private const val PHOTO_SUN = "M10.1 10a1.6 1.6 0 1 0-3.2 0 1.6 1.6 0 1 0 3.2 0"
private val PhotoIcon = foldersIcon("Photo", "$PHOTO_FRAME $PHOTO_SUN M21 15.5l-5-5L7 19")
private val LinkIcon = foldersIcon(
    "Link",
    "M10 14a4 4 0 0 0 5.7 0l3-3A4 4 0 0 0 13 5.3l-1 1M14 10a4 4 0 0 0-5.7 0l-3 3A4 4 0 0 0 11 18.7l1-1",
)
private val ChevronIcon = foldersIcon("Chevron", "M9 6l6 6-6 6", autoMirror = true)
