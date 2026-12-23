package pl.rycerz.wpisnik.ui.setup

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.valid
import pl.rycerz.wpisnik.ui.parts.BackBar
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.DialogButtons
import pl.rycerz.wpisnik.ui.parts.GroupLabel
import pl.rycerz.wpisnik.ui.parts.GroupRule
import pl.rycerz.wpisnik.ui.parts.RadioRow
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons
import pl.rycerz.wpisnik.ui.theme.PostType

@Composable
private fun PublicLinks(
    state: FoldersState,
    enabled: Boolean,
    onSiteUrl: (String) -> Unit,
    onPermalink: (String, String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val help = MaterialTheme.typography.bodyMedium
    val keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Done)
    GroupRule()
    GroupLabel(R.string.open_on_site)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.folders_public_help), color = colors.onSurfaceVariant, style = help)
        OutlinedTextField(
            value = state.profile.siteUrl.orEmpty(),
            onValueChange = onSiteUrl,
            enabled = enabled,
            label = { Text(stringResource(R.string.folders_public_site)) },
            modifier = Modifier.fillMaxWidth().testTag("public-site"),
            keyboardOptions = keyboard,
            isError = !state.siteUrlValid,
            maxLines = 3,
        )
        if (!state.siteUrlValid) {
            Text(stringResource(R.string.folders_site_invalid), color = colors.error, style = help)
            return@Column
        }
        state.links.forEachIndexed { index, link ->
            key(link.path) {
                val label = stringResource(R.string.folders_pattern, link.path)
                // Keep a long folder path outside the field and give the field the same accessible name.
                val heading = buildAnnotatedString {
                    append(label)
                    val start = label.lastIndexOf(link.path)
                    if (start >= 0) addStyle(SpanStyle(fontFamily = PostType.code.fontFamily), start, start + link.path.length)
                }
                Text(heading, Modifier.padding(top = 8.dp).clearAndSetSemantics {}, style = MaterialTheme.typography.labelLarge)
                OutlinedTextField(
                    value = link.pattern,
                    textStyle = PostType.code,
                    onValueChange = { onPermalink(link.path, it) },
                    modifier = Modifier.fillMaxWidth().testTag("post-address:" + link.path).semantics { contentDescription = label },
                    enabled = enabled,
                    isError = !link.valid,
                    maxLines = 3,
                    keyboardOptions = keyboard,
                )
                if (index == 0 && link.valid) {
                    Text(stringResource(R.string.folders_pattern_help), color = colors.onSurfaceVariant, style = help)
                }
                if (link.day != null && link.address != null) {
                    Text(stringResource(R.string.folders_address_day, link.day),
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                }
                val result = when {
                    !link.valid -> stringResource(R.string.folders_pattern_invalid)
                    link.pattern.isEmpty() -> stringResource(R.string.folders_pattern_off)
                    else -> link.address ?: stringResource(R.string.folders_pattern_no_sample)
                }
                Text(
                    result,
                    modifier = Modifier.testTag("address-result:" + link.path),
                    color = if (link.valid) colors.onSurfaceVariant else colors.error,
                    style = if (link.address != null && link.valid) PostType.code else help,
                )
            }
        }
    }
}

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
    onSiteUrl: (String) -> Unit = {},
    onPermalink: (String, String) -> Unit = { _, _ -> },
    onCheck: (String, Boolean) -> Unit = { _, _ -> },
    resumeMedia: Boolean? = null,
    onResumed: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val profile = state.profile
    var dialog by rememberSaveable { mutableStateOf<FoldersDialog?>(null) }
    val repositories = state.repositories
    val blocked = repositories.required(profile)
    LaunchedEffect(resumeMedia) {
        if (resumeMedia != null) {
            dialog = if (resumeMedia) FoldersDialog.MEDIA else FoldersDialog.DEFAULT
            onResumed()
        }
    }
    fun inspect(path: String, media: Boolean) {
        dialog = null
        onCheck(path, media)
    }
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = { BackBar(stringResource(R.string.folders_title), onBack) },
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
                icon = WpisnikIcons.Folder,
                enabled = editingEnabled,
                headline = stringResource(R.string.folders_new_posts),
                value = folderWithCount(profile.defaultFolder, state.counts[profile.defaultFolder], posts = true),
                onClick = { dialog = FoldersDialog.DEFAULT },
            )
            MediaRows(profile.media, editingEnabled, onMedia = { dialog = FoldersDialog.MEDIA }, onAddress = { dialog = FoldersDialog.ADDRESS })
            if (state.failed) Text(stringResource(R.string.child_changed), Modifier.padding(16.dp), color = colors.error)
            if (blocked != null) {
                val required = blocked.root
                val reason = when {
                    required in repositories.nested -> R.string.child_nested
                    required in repositories.stale -> R.string.child_reload
                    else -> R.string.child_needed
                }
                val explanation = stringResource(reason)
                val notice = buildAnnotatedString {
                    withStyle(SpanStyle(fontFamily = PostType.code.fontFamily)) { appendLine(blocked.path) }
                    append(explanation)
                }
                Text(notice, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium)
                if (required !in repositories.nested && required !in repositories.stale) {
                    CheckFolder(required, editingEnabled) { inspect(required, profile.media.folder == required || profile.media.folder.startsWith("$required/")) }
                }
            }
            repositories.connected.forEach { child ->
                Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Text(child.path, style = PostType.code)
                    Text(child.address, style = PostType.codeSmall)
                    BranchLabel(child.branch)
                    if (child.tip != child.pin && child.path !in repositories.stale) {
                        Text(stringResource(R.string.child_ahead), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                CheckFolder(child.path, editingEnabled) { inspect(child.path, false) }
            }
            // A stale or no longer available folder must still be removable from the list.
            val others = profile.folders.filter {
                it.path != profile.defaultFolder && (it.listed || repositories.blocked(it.path) == null)
            }
            if (state.noneFound && blocked == null) {
                Text(
                    stringResource(R.string.folders_none_found),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else if (others.isNotEmpty()) {
                GroupRule()
                GroupLabel(R.string.folders_also_list)
                others.forEach { folder -> ListedRow(folder, state.counts[folder.path], editingEnabled, onListed) }
            }
            if (state.switchable.isNotEmpty()) {
                GroupRule()
                GroupLabel(R.string.folders_drafts)
                Text(
                    stringResource(R.string.folders_drafts_help),
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                state.switchable.forEach { path -> DraftRow(profile.folders.first { it.path == path }, editingEnabled, onDraftSwitch) }
            }
            GroupRule()
            GroupLabel(R.string.folders_new_post)
            Preview(state)
            if (state.previewNote != null) {
                Text(
                    state.previewNote,
                    modifier = Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            PublicLinks(state, editingEnabled, onSiteUrl, onPermalink)
        }
    }
    when (dialog) {
        FoldersDialog.DEFAULT -> DefaultFolderDialog(
            folders = profile.folders.filter { folder ->
                (folder.listed || folder.path == profile.defaultFolder || repositories.connected.any { it.contains(folder.path) }) &&
                    repositories.blocked(folder.path) == null
            },
            repositories = repositories,
            check = { inspect(it, false) },
            selected = profile.defaultFolder,
            counts = state.counts,
            onDismiss = { dialog = null },
            onChoose = { dialog = null; onDefault(it) },
        )
        FoldersDialog.MEDIA -> MediaFolderDialog(
            media = profile.media,
            choices = (mediaChoices + repositories.directories).distinct().filter { repositories.blocked(it) == null },
            repositories = repositories,
            check = { inspect(it, true) },
            onDismiss = { dialog = null },
            onChoose = { path ->
                val blocked = repositories.blocked(path)
                if (blocked != null) inspect(blocked, true)
                else {
                    dialog = null
                    onMedia(path)
                }
            },
        )
        FoldersDialog.ADDRESS -> AddressDialog(
            prefix = profile.media.urlPrefix,
            onDismiss = { dialog = null },
            onChoose = { dialog = null; onMediaPrefix(it) },
        )
        null -> Unit
    }
}

/** A folder path for display: the repository root is "/". */
internal fun shownPath(path: String): String = path.ifEmpty { "/" }

@Composable
private fun folderWithCount(path: String, count: Int?, posts: Boolean): String = when {
    count == null -> shownPath(path)
    posts -> pluralStringResource(R.plurals.folders_path_posts, count, shownPath(path), count)
    else -> pluralStringResource(R.plurals.folders_path_files, count, shownPath(path), count)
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
                    style = if (mono) PostType.code else MaterialTheme.typography.bodyMedium,
                )
                if (error != null) {
                    Text(error, color = colors.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        leadingContent = { Icon(icon, contentDescription = null, tint = colors.onSurfaceVariant) },
        trailingContent = { Icon(WpisnikIcons.ChevronRight, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp)) },
        colors = ListItemDefaults.colors(containerColor = colors.background),
    ) { Text(headline) }
}

@Composable
private fun MediaRows(media: MediaRule, enabled: Boolean, onMedia: () -> Unit, onAddress: () -> Unit) {
    val photos = stringResource(R.string.folders_photos)
    when {
        media.naming == BESIDE_POST -> ChoiceRow(WpisnikIcons.Image, photos, stringResource(R.string.folders_beside_post), onMedia, enabled, mono = false)
        media.folder.isEmpty() -> ChoiceRow(WpisnikIcons.Image, photos, stringResource(R.string.folders_choose_folder), onMedia, enabled, mono = false, valueIsError = true)
        else -> {
            // Check each half on its own, so the row at fault is the one that says so.
            val folderOk = MediaRule(media.folder, "/", media.naming).valid()
            val prefixOk = MediaRule("media", media.urlPrefix, media.naming).valid()
            ChoiceRow(WpisnikIcons.Image, photos, media.folder, onMedia, enabled, error = if (folderOk) null else stringResource(R.string.folders_media_invalid))
            ChoiceRow(
                WpisnikIcons.Link,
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
    ) { Text(shownPath(folder.path), style = PostType.code) }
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
    ) { Text(shownPath(folder.path), style = PostType.code) }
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
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(text, modifier = Modifier.testTag("preview"), color = colors.onSurface, style = PostType.codeSmall)
            if (state.previewDraft != null) {
                Text(
                    stringResource(R.string.folders_draft_also),
                    modifier = Modifier.padding(top = 8.dp),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(state.previewDraft, modifier = Modifier.testTag("preview-draft"), color = colors.onSurface, style = PostType.codeSmall)
            }
        }
    }
}

@Composable
private fun CheckFolder(path: String, enabled: Boolean, check: () -> Unit) {
    TextButton(onClick = check, enabled = enabled, modifier = Modifier.padding(horizontal = 8.dp).heightIn(min = 48.dp)) {
        Text(stringResource(R.string.child_refresh) + " " + path)
    }
}

@Composable
private fun RepositoryChoices(repositories: FolderRepositories, check: (String) -> Unit) {
    for (path in repositories.unconnected + repositories.nested) {
        val label = if (path in repositories.nested) R.string.child_inner else R.string.child_link
        TextButton(onClick = { check(path) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Column(Modifier.fillMaxWidth()) {
                Text(stringResource(label))
                Text(path, style = PostType.codeSmall)
            }
        }
    }
}

@Composable
private fun DefaultFolderDialog(
    folders: List<Folder>,
    repositories: FolderRepositories,
    check: (String) -> Unit,
    selected: String,
    counts: Map<String, Int>,
    onDismiss: () -> Unit,
    onChoose: (String) -> Unit,
) {
    val title = stringResource(R.string.folders_new_posts)
    WpisnikDialog(title, onDismiss) {
        Column(Modifier.selectableGroup()) {
            folders.forEach { folder ->
                RadioRow(
                    label = if (repositories.connected.any { it.path == folder.path })
                        stringResource(R.string.child_root) + " " + folder.path
                    else folderWithCount(folder.path, counts[folder.path], posts = folder.detected),
                    selected = folder.path == selected,
                    style = PostType.code,
                    onClick = { onChoose(folder.path) },
                )
            }
            repositories.directories.filter { path ->
                repositories.blocked(path) == null && folders.none { it.path == path }
            }.forEach { path ->
                RadioRow(path, selected = false, style = PostType.code) { onChoose(path) }
            }
        }
        RepositoryChoices(repositories, check)
        DialogButtons { DialogButton(R.string.setup_cancel, onClick = onDismiss) }
    }
}

@Composable
private fun MediaFolderDialog(
    media: MediaRule, choices: List<String>, repositories: FolderRepositories, check: (String) -> Unit,
    onDismiss: () -> Unit, onChoose: (String) -> Unit,
) {
    val current = media.folder.takeUnless { media.naming == BESIDE_POST }.orEmpty()
    // null: nothing chosen yet; "" with another = true: the text field.
    var choice by rememberSaveable { mutableStateOf(current.takeIf { it in choices }) }
    var another by rememberSaveable { mutableStateOf(current.isNotEmpty() && current !in choices) }
    var typed by rememberSaveable { mutableStateOf(if (another) current else "") }
    val result = if (another) typed.trim() else choice
    val title = stringResource(R.string.folders_photos)
    WpisnikDialog(title, onDismiss) {
        Column {
            Column(Modifier.selectableGroup()) {
                choices.forEach { path ->
                    val label = if (repositories.connected.any { it.path == path })
                        stringResource(R.string.child_root) + " " + path else path
                    RadioRow(label, selected = !another && choice == path, style = PostType.code) { another = false; choice = path }
                }
                RadioRow(stringResource(R.string.folders_another_folder), selected = another) { another = true }
            }
            RepositoryChoices(repositories, check)
            if (another) {
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("another-folder"),
                    label = { Text(stringResource(R.string.folders_another_folder)) },
                    singleLine = true,
                    textStyle = PostType.code,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                )
            }
        }
        DialogButtons {
            DialogButton(R.string.setup_cancel, onClick = onDismiss)
            DialogButton(R.string.folders_ok, enabled = !result.isNullOrEmpty(), onClick = { result?.let(onChoose) })
        }
    }
}

@Composable
private fun AddressDialog(prefix: String, onDismiss: () -> Unit, onChoose: (String) -> Unit) {
    var typed by rememberSaveable { mutableStateOf(prefix) }
    val title = stringResource(R.string.folders_address)
    WpisnikDialog(title, onDismiss) {
        OutlinedTextField(
            value = typed,
            onValueChange = { typed = it },
            modifier = Modifier.fillMaxWidth().testTag("address-prefix"),
            label = { Text(stringResource(R.string.folders_address)) },
            singleLine = true,
            textStyle = PostType.code,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        )
        DialogButtons {
            DialogButton(R.string.setup_cancel, onClick = onDismiss)
            DialogButton(R.string.folders_ok, onClick = { onChoose(typed) })
        }
    }
}
