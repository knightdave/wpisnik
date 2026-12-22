package pl.rycerz.wpisnik.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.PHOTO_SIZES
import pl.rycerz.wpisnik.data.PhotoAccess
import pl.rycerz.wpisnik.ui.parts.AuthorDialog
import pl.rycerz.wpisnik.ui.parts.BarTitle
import pl.rycerz.wpisnik.ui.parts.GroupLabel
import pl.rycerz.wpisnik.ui.parts.GroupRule
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog
import pl.rycerz.wpisnik.ui.parts.WpisnikMenu
import pl.rycerz.wpisnik.ui.theme.AppBarHeight
import pl.rycerz.wpisnik.ui.theme.PostType
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    state: SettingsState,
    onBack: () -> Unit,
    onSignIn: () -> Unit,
    onFolders: () -> Unit,
    onTrustNewKey: (HostKeyStore.Challenge) -> Unit,
    onToggleStartFormatted: () -> Unit,
    onLanguage: (String?) -> Unit,
    onOpenAuthor: () -> Unit,
    onCancelAuthor: (Long) -> Unit,
    onSaveAuthor: (Long, String, String) -> Unit,
    onToggleDynamicColor: () -> Unit,
    onPhotoSize: (Int) -> Unit,
    keyDialogOpen: Boolean = false,
    onForgetPhotos: (PhotoAccess, String?) -> Unit = { _, _ -> },
    onSavedCopies: (() -> Unit)? = null,
) {
    var forgetting by rememberSaveable { mutableStateOf<String?>(null) }
    var folder by rememberSaveable { mutableStateOf<String?>(null) }
    var siteMenuOpen by rememberSaveable { mutableStateOf(false) }
    var dialog by rememberSaveable { mutableStateOf<SettingsDialog?>(null) }
    val isSsh = state.connection == RemoteAddress.Kind.SSH
    var keyDialog by rememberSaveable(state.connection, stateSaver = KeyDialogSnapshot.Saver) {
        mutableStateOf(if (keyDialogOpen) state.keyDialogSnapshot() else null)
    }
    val colors = MaterialTheme.colorScheme

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = { BarTitle(stringResource(R.string.setup_settings)) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                        Icon(BackIcon, stringResource(R.string.setup_back))
                    }
                },
                expandedHeight = AppBarHeight,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background),
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 16.dp),
        ) {
            GroupLabel(R.string.settings_site, first = true)
            Box(Modifier.fillMaxWidth()) {
                SettingsRow(
                    title = state.siteName,
                    detail = state.siteDetail(),
                    modifier = Modifier.clickable(role = Role.Button) { siteMenuOpen = true },
                    trailing = { Icon(ChevronIcon, contentDescription = null, tint = colors.onSurfaceVariant) },
                )
                WpisnikMenu(expanded = siteMenuOpen, onDismiss = { siteMenuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(if (isSsh) R.string.settings_sign_in else R.string.setup_sign_in)) },
                        onClick = {
                            siteMenuOpen = false
                            onSignIn()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.settings_folders)) },
                        onClick = {
                            siteMenuOpen = false
                            onFolders()
                        },
                    )
                }
            }

            state.photos?.let { access ->
                SettingsRow(
                    title = stringResource(R.string.home_lfs_forget),
                    detail = access.origins().joinToString("\n"),
                    modifier = Modifier.clickable(role = Role.Button) {
                        folder = null
                        forgetting = access.revision
                    },
                    failure = if (state.forgetFailed) stringResource(R.string.home_lfs_forget_failed) else null,
                )
            }
            for ((path, access) in state.folderPhotos) {
                SettingsRow(
                    title = stringResource(R.string.settings_forget_folder),
                    detail = (listOf(path) + access.origins()).joinToString("\n"),
                    modifier = Modifier.clickable(role = Role.Button) {
                        folder = path
                        forgetting = access.revision
                    },
                    failure = if (state.failedFolder == path) stringResource(R.string.home_lfs_forget_failed) else null,
                )
            }
            if (state.keyChanged != null) {
                SettingsRow(
                    title = stringResource(R.string.settings_key_changed),
                    detail = if (state.trustFailed) stringResource(R.string.settings_trust_failed) else null,
                    modifier = Modifier.clickable(role = Role.Button) { keyDialog = state.keyDialogSnapshot() },
                    trailing = { Icon(ChevronIcon, contentDescription = null, tint = colors.onSurfaceVariant) },
                    error = true,
                )
            }

            if (onSavedCopies != null) {
                GroupRule()
                GroupLabel(R.string.home_on_phone)
                SettingsRow(
                    title = stringResource(R.string.copies_title),
                    detail = stringResource(R.string.copies_detail),
                    modifier = Modifier.clickable(role = Role.Button, onClick = onSavedCopies),
                    trailing = { Icon(ChevronIcon, contentDescription = null, tint = colors.onSurfaceVariant) },
                )
            }
            GroupRule()
            GroupLabel(R.string.settings_writing)
            SwitchRow(
                title = stringResource(R.string.settings_start_formatted),
                detail = stringResource(if (state.shownStartFormatted) R.string.settings_format_on else R.string.settings_format_off),
                checked = state.shownStartFormatted,
                onToggle = onToggleStartFormatted,
                failure = state.saveFailure(SettingsPreference.StartFormatted),
            )
            if (state.languages.isNotEmpty()) {
                SettingsRow(
                    title = stringResource(R.string.settings_language),
                    detail = languageLabel(state.defaultLanguage),
                    failure = state.saveFailure(SettingsPreference.Language),
                    modifier = Modifier.clickable(role = Role.Button) { dialog = SettingsDialog.Language },
                )
            }
            SettingsRow(
                title = stringResource(R.string.settings_author),
                detail = state.author?.name ?: stringResource(R.string.settings_author_unset),
                modifier = Modifier.clickable(role = Role.Button, onClick = onOpenAuthor),
            )

            GroupRule()
            GroupLabel(R.string.settings_theme)
            SwitchRow(
                title = stringResource(R.string.settings_dynamic_color),
                detail = stringResource(R.string.settings_dynamic_color_detail),
                checked = state.shownDynamicColor,
                onToggle = onToggleDynamicColor,
                failure = state.saveFailure(SettingsPreference.DynamicColor),
            )

            GroupRule()
            GroupLabel(R.string.settings_photos)
            SettingsRow(
                title = stringResource(R.string.settings_photo_size),
                detail = photoSizeLabel(state.photoSize),
                failure = state.saveFailure(SettingsPreference.PhotoSize),
                modifier = Modifier.clickable(role = Role.Button) { dialog = SettingsDialog.PhotoSize },
            )
            Text(
                stringResource(R.string.settings_photo_privacy),
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }

    val path = folder
    val current = if (path == null) state.photos else state.folderPhotos[path]
    current?.takeIf { it.revision == forgetting }?.let { access ->
        val title = if (path == null) stringResource(R.string.home_lfs_forget_ask, state.siteName)
            else stringResource(R.string.settings_forget_folder_ask)
        WpisnikDialog({ forgetting = null }) {
            SettingsDialogPane(title) {
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                Text((listOfNotNull(path) + access.origins()).joinToString("\n"), style = PostType.codeSmall)
                Text(stringResource(if (path == null) R.string.home_lfs_forget_help else R.string.settings_forget_folder_help))
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    SettingsDialogButton(R.string.setup_cancel, { forgetting = null })
                    SettingsDialogButton(R.string.home_lfs_forget, {
                        forgetting = null
                        onForgetPhotos(access, path)
                    })
                }
            }
        }
    }

    val dismiss = { dialog = null }
    when (dialog) {
        SettingsDialog.Language -> ChoiceDialog(
            title = R.string.settings_language,
            choices = state.languages + listOf(null),
            selected = state.defaultLanguage,
            label = { languageLabel(it) },
            onDismiss = dismiss,
            onChoose = onLanguage,
        )
        SettingsDialog.PhotoSize -> ChoiceDialog(
            title = R.string.settings_photo_size,
            choices = PHOTO_SIZES,
            selected = state.photoSize,
            label = { photoSizeLabel(it) },
            onDismiss = dismiss,
            onChoose = onPhotoSize,
        )
        null -> Unit
    }

    state.authorEdit?.let { edit ->
        key(edit.id) {
            AuthorDialog(
                editKey = edit.id,
                initialName = edit.initial?.name.orEmpty(),
                initialEmail = edit.initial?.email.orEmpty(),
                saving = edit.status == AuthorSaveStatus.Saving,
                failed = edit.status == AuthorSaveStatus.Failed,
                sentence = null,
                onDismiss = { onCancelAuthor(edit.id) },
                onSave = { name, email -> onSaveAuthor(edit.id, name, email) },
            )
        }
    }

    keyDialog?.takeIf { isSsh }?.let { shown ->
        KeyChangedDialog(
            shown.change,
            shown.challenge,
            onCancel = { keyDialog = null },
            onTrust = {
                keyDialog = null
                onTrustNewKey(it)
            },
        )
    }
}

private enum class SettingsDialog { Language, PhotoSize }

@Composable
private fun SettingsState.siteDetail(): String? {
    val access = when (connection) {
        RemoteAddress.Kind.SSH -> stringResource(R.string.settings_ssh_key)
        RemoteAddress.Kind.HTTPS -> "HTTPS"
        null -> return null
    }
    return pluralStringResource(R.plurals.settings_site_detail, listedFolders, host, access, listedFolders)
}

@Composable
private fun SettingsRow(
    title: String,
    detail: String?,
    modifier: Modifier,
    error: Boolean = false,
    failure: String? = null,
    trailing: @Composable (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (error) colors.error else colors.onSurface, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) {
                Text(detail, color = if (error) colors.error else colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            if (failure != null) {
                Text(failure, color = colors.error, style = MaterialTheme.typography.bodyMedium)
            }
        }
        trailing?.invoke()
    }
}

@Composable
private fun SwitchRow(
    title: String,
    detail: String,
    checked: Boolean,
    onToggle: () -> Unit,
    failure: String?,
) {
    SettingsRow(
        title = title,
        detail = detail,
        failure = failure,
        modifier = Modifier.toggleable(value = checked, role = Role.Switch, onValueChange = { onToggle() }),
        trailing = { Switch(checked = checked, onCheckedChange = null) },
    )
}

@Composable
private fun SettingsState.saveFailure(preference: SettingsPreference): String? =
    if (preference in preferenceFailures) stringResource(R.string.settings_preference_save_failed) else null

@Composable
private fun languageLabel(code: String?): String {
    if (code == null) return stringResource(R.string.settings_no_language)
    val locale = Locale.forLanguageTag(code)
    return locale.getDisplayName(locale).ifBlank { code }.replaceFirstChar { it.titlecase(locale) }
}

@Composable
private fun photoSizeLabel(px: Int): String = stringResource(
    when (px) {
        1280 -> R.string.settings_photo_small
        1600 -> R.string.settings_photo_medium
        else -> R.string.settings_photo_large
    },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> ChoiceDialog(
    @StringRes title: Int,
    choices: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onDismiss: () -> Unit,
    onChoose: (T) -> Unit,
) {
    val name = stringResource(title)
    WpisnikDialog(onDismiss) {
        SettingsDialogPane(name) {
            Text(name, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            Column(Modifier.selectableGroup()) {
                for (choice in choices) {
                    val checked = choice == selected
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(selected = checked, role = Role.RadioButton, onClick = {
                                onChoose(choice)
                                onDismiss()
                            }),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = checked, onClick = null)
                        Text(label(choice), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                SettingsDialogButton(R.string.setup_cancel, onDismiss)
            }
        }
    }
}

internal val BackIcon = settingsIcon("Back", "M19,12 H5 M11,6 L5,12 L11,18")
private val ChevronIcon = settingsIcon("Chevron", "M9,6 L15,12 L9,18")

private fun settingsIcon(name: String, path: String): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = true)
        .addPath(
            pathData = PathParser().parsePathString(path).toNodes(),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ).build()
