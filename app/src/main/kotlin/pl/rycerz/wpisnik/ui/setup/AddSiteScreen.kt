package pl.rycerz.wpisnik.ui.setup

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.delay
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.SetupStage
import pl.rycerz.wpisnik.ui.parts.BarTitle
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.Mark
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog
import pl.rycerz.wpisnik.ui.parts.WpisnikMenu
import pl.rycerz.wpisnik.ui.theme.AppBarHeight
import pl.rycerz.wpisnik.ui.theme.PostType

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddSiteScreen(
    state: AddSiteState,
    onBack: (() -> Unit)?,
    onAddress: (String) -> Unit,
    onConnect: () -> Unit,
    onApproveDownload: (Download) -> Unit,
    onCancelDownload: (Download) -> Unit,
    onTrust: (HostKeyStore.Challenge) -> Unit,
    onCancelTrust: () -> Unit,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onNewKey: () -> Unit,
    onRetryKey: () -> Unit,
    onImportKey: () -> Unit,
    onSignIn: () -> Unit,
    onOpenSettings: () -> Unit,
    onSavedCopies: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    val isSsh = state.parsed?.kind == RemoteAddress.Kind.SSH
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = {
                    BarTitle(stringResource(when {
                        state.folder != null -> R.string.child_setup
                        state.reuseAccess -> R.string.setup_refresh_files
                        state.repair -> R.string.settings_sign_in
                        else -> R.string.setup_add_site
                    }))
                },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                            Icon(BackIcon, stringResource(R.string.setup_back))
                        }
                    }
                },
                expandedHeight = AppBarHeight,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background),
            )
        },
        bottomBar = {
            Row(
                Modifier.fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                state.download?.takeIf { it.branch == null }?.let { active ->
                    TextButton(onClick = { onCancelDownload(active) }, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                        Text(stringResource(R.string.setup_cancel))
                    }
                }
                ConnectButton(state, enabled = state.canConnect) {
                    focus.clearFocus()
                    onConnect()
                }
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
                .verticalScroll(rememberScrollState()).padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (onSavedCopies != null) {
                TextButton(onClick = onSavedCopies, enabled = state.busy == null, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.copies_title))
                }
            }
            state.folder?.let { path ->
                Text(path, style = PostType.code)
                BranchLabel(state.branch)
                if (!state.reuseAccess) {
                    Text(stringResource(if (isSsh) R.string.child_key_help else R.string.child_access),
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
            // One child of the spaced column, so a hidden intro leaves no gap above the field.
            Column {
                // The first screen introduces itself (E.1): the mark and one sentence. They leave with the stock animation
                // once anything is typed or an outcome shows, so the field does not jump from under the caret.
                AnimatedVisibility(visible = state.address.isEmpty() && state.outcome == null) {
                    Column(Modifier.padding(bottom = 12.dp)) {
                        Mark(64.dp, Modifier.testTag("setup-mark"))
                        Text(
                            stringResource(R.string.setup_intro),
                            modifier = Modifier.padding(top = 16.dp),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
                OutlinedTextField(
                    value = state.address,
                    onValueChange = { onAddress(it.replace("\n", "")) }, // A long saved address wraps, so Enter could add a line.
                    modifier = Modifier.fillMaxWidth().testTag("address-field"),
                    label = { Text(stringResource(R.string.setup_repository_address)) },
                    singleLine = !state.repair && state.folder == null,
                    readOnly = state.addressLocked || state.folder != null,
                    textStyle = PostType.code,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    // While the field is empty too, not only after an address that does not parse.
                    supportingText = when {
                        state.parsed == null -> R.string.setup_clone_hint
                        state.moving -> R.string.setup_moved_help
                        else -> null
                    }?.let { { Text(stringResource(it)) } },
                )
            }
            state.signIn?.let { fields ->
                SignInFields(fields, state.busy == null, state.outcome == ConnectOutcome.SignInRefused)
            }
            val note = if (state.folder != null) when (state.outcome) {
                ConnectOutcome.KeyNotOnServer -> R.string.child_refused.takeIf { state.reuseAccess }
                ConnectOutcome.SignInRefused -> R.string.child_denied.takeIf { state.reuseAccess }
                ConnectOutcome.NotFound -> R.string.child_missing
                ConnectOutcome.ReadOnly -> R.string.child_read_only
                else -> null
            } else null
            if (note != null) NoticeText(stringResource(note))
            else SetupOutcome(state.outcome, state.parsed?.host.orEmpty(), state.repair && !state.moving, isSsh, state.folder != null, onTrust, onOpenSettings)
            if (state.canRepairAccess) {
                TextButton(onClick = onSignIn, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(when {
                        state.folder == null -> R.string.setup_sign_in
                        isSsh -> R.string.child_new_key
                        else -> R.string.child_new_login
                    }))
                }
            }
            if (state.canRetryKey) {
                TextButton(onClick = onRetryKey, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                    Text(stringResource(R.string.setup_retry))
                }
            }
            if (!state.reuseAccess && isSsh && (state.publicKey != null || state.keyUnreadable)) {
                PublicKeyCard(
                    state.publicKey, state.keyUnreadable, onCopy, onShare,
                    onNewKey.takeUnless { state.usesImportedKey },
                    onImportKey.takeIf { state.busy == null && state.keyPrompt == null },
                )
            }
        }
    }
    val outcome = state.outcome
    if (outcome is ConnectOutcome.FolderKey) {
        val title = stringResource(R.string.child_key_title)
        WpisnikDialog(onCancelTrust) {
            Column(Modifier.semantics { paneTitle = title }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                Text(outcome.request.module.path + "\n" + outcome.request.remote.url, style = PostType.codeSmall)
                Text(stringResource(R.string.child_key_description))
                Text(stringResource(R.string.child_key_saved), style = MaterialTheme.typography.labelLarge)
                Text(outcome.saved, style = PostType.codeSmall)
                Text(stringResource(R.string.child_key_current), style = MaterialTheme.typography.labelLarge)
                Text(outcome.challenge.offered.fingerprint, style = PostType.codeSmall)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    DialogButton(R.string.setup_cancel, onCancelTrust)
                    DialogButton(R.string.child_key_reconnect, { onTrust(outcome.challenge) })
                }
            }
        }
    }
    if (outcome is ConnectOutcome.TrustNeeded) {
        TrustDialog(outcome.challenge, onCopy, onCancelTrust, onTrust, state.folder?.let { state.address })
    }
    state.download?.takeIf { it.branch != null }?.let { active ->
        DownloadDialog(active, { onApproveDownload(active) }, { onCancelDownload(active) }, state.folder?.let { state.address })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DownloadDialog(active: Download, approve: () -> Unit, cancel: () -> Unit, repository: String?) {
    val bytes = active.received
    val title = stringResource(when {
        bytes != null -> R.string.setup_downloading
        repository != null -> R.string.child_download
        else -> R.string.setup_download_title
    })
    WpisnikDialog(cancel, dismissOnClickOutside = bytes == null) {
        Column(Modifier.semantics { paneTitle = title }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            if (repository != null) Text(repository, style = PostType.codeSmall)
            if (bytes == null) {
                Text(stringResource(R.string.setup_download_cost), style = MaterialTheme.typography.bodyMedium)
                Text(checkNotNull(active.branch), style = PostType.codeSmall)
            } else {
                Text(stringResource(R.string.setup_received, bytes), style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                DialogButton(R.string.setup_cancel, cancel)
                if (bytes == null) DialogButton(R.string.setup_continue, approve)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SignInFields(fields: SiteSignIn, enabled: Boolean, refused: Boolean) {
    var visible by remember(fields, enabled) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { visible = false }
    LaunchedEffect(visible) {
        if (visible) {
            delay(5_000)
            visible = false
        }
    }
    OutlinedTextField(
        state = fields.user,
        modifier = Modifier.fillMaxWidth().testTag("sign-in-user"),
        enabled = enabled,
        isError = fields.invalidUser,
        supportingText = if (fields.invalidUser) ({ Text(stringResource(R.string.setup_user_invalid)) }) else null,
        label = { Text(stringResource(R.string.setup_user)) },
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
    )
    OutlinedSecureTextField(
        state = fields.password,
        modifier = Modifier.fillMaxWidth().testTag("sign-in-secret"),
        enabled = enabled,
        isError = refused || fields.invalidSecret,
        supportingText = if (fields.invalidSecret) ({ Text(stringResource(R.string.setup_secret_invalid)) }) else null,
        label = { Text(stringResource(R.string.setup_password)) },
        textObfuscationMode = if (visible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        trailingIcon = {
            val action = stringResource(if (visible) R.string.setup_hide_password else R.string.setup_show_password)
            TextButton(
                enabled = enabled && fields.password.text.isNotEmpty(),
                onClick = { visible = !visible },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            ) {
                Text(stringResource(if (visible) R.string.setup_hide else R.string.setup_show),
                    modifier = Modifier.clearAndSetSemantics { contentDescription = action })
            }
        },
    )
}

@Composable
private fun ConnectButton(state: AddSiteState, enabled: Boolean, onConnect: () -> Unit) {
    val label = when (state.busy) {
        SetupStage.CONNECTING -> stringResource(R.string.setup_connecting, state.parsed?.host.orEmpty())
        SetupStage.READING -> stringResource(R.string.setup_reading)
        null -> stringResource(R.string.setup_connect)
    }
    Button(onClick = onConnect, enabled = enabled, modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.busy != null) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    strokeWidth = 2.dp,
                )
            }
            Text(
                label, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PublicKeyCard(
    publicKey: String?, unreadable: Boolean, onCopy: (String) -> Unit, onShare: (String) -> Unit,
    onNewKey: (() -> Unit)?, onImportKey: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.outlinedCardColors(containerColor = colors.surfaceContainerLowest),
    ) {
        Column(Modifier.padding(start = 16.dp, top = 4.dp, end = 8.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    stringResource(R.string.setup_public_key),
                    modifier = Modifier.weight(1f).padding(vertical = 8.dp),
                    style = MaterialTheme.typography.titleMedium,
                )
                if (!unreadable || onNewKey != null) KeyMenu(onImportKey)
            }
            if (unreadable) {
                Text(
                    stringResource(if (onNewKey == null) R.string.setup_import_unreadable else R.string.setup_key_unreadable),
                    modifier = Modifier.padding(end = 8.dp),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                val action = onNewKey ?: onImportKey
                TextButton(
                    onClick = { action?.invoke() },
                    enabled = action != null,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                    Text(stringResource(if (onNewKey == null) R.string.setup_own_key else R.string.setup_new_key))
                }
            } else if (publicKey != null) {
                SelectionContainer {
                    Text(
                        publicKey,
                        modifier = Modifier.padding(end = 8.dp).testTag("public-key"),
                        color = colors.onSurfaceVariant,
                        style = PostType.codeSmall,
                    )
                }
                FlowRow(
                    Modifier.padding(top = 8.dp, end = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    KeyAction(R.string.setup_copy, CopyIcon) { onCopy(publicKey) }
                    KeyAction(R.string.setup_share, ShareIcon) { onShare(publicKey) }
                }
            }
        }
    }
}

@Composable
private fun KeyMenu(onImportKey: (() -> Unit)?) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.size(48.dp)) {
            Icon(MoreIcon, stringResource(R.string.setup_more_options), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        WpisnikMenu(expanded = expanded, onDismiss = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.setup_own_key)) },
                onClick = {
                    expanded = false
                    onImportKey?.invoke()
                },
                enabled = onImportKey != null,
            )
        }
    }
}

@Composable
private fun KeyAction(@StringRes label: Int, icon: ImageVector, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // A 40 dp pill with the drawing's side padding; the button keeps a 48 dp touch target around it.
    TextButton(
        onClick = onClick,
        colors = ButtonDefaults.textButtonColors(containerColor = colors.secondaryContainer, contentColor = colors.onSecondaryContainer),
        contentPadding = PaddingValues(start = 16.dp, top = 6.dp, end = 20.dp, bottom = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(stringResource(label))
        }
    }
}

@Composable
private fun SetupOutcome(
    outcome: ConnectOutcome?,
    host: String,
    repair: Boolean,
    ssh: Boolean,
    folder: Boolean,
    onTrust: (HostKeyStore.Challenge) -> Unit,
    onOpenSettings: () -> Unit,
) {
    when (outcome) {
        null, is ConnectOutcome.Ready, is ConnectOutcome.TrustNeeded, is ConnectOutcome.FolderKey -> Unit
        is ConnectOutcome.KeyChanged -> SetupNotice(error = true) {
            KeyChangedOutcome(outcome, repair, onTrust, onOpenSettings)
        }
        ConnectOutcome.KeyNotOnServer -> NoticeText(stringResource(R.string.setup_key_not_on_server))
        ConnectOutcome.ReadOnly -> NoticeText(stringResource(if (ssh) R.string.setup_read_only else R.string.setup_https_read_only))
        ConnectOutcome.NoConnection -> NoticeText(stringResource(R.string.setup_no_connection, host))
        ConnectOutcome.SecureConnectionFailed -> NoticeText(stringResource(R.string.setup_https_failed), error = true)
        ConnectOutcome.NoFilter -> NoticeText(stringResource(R.string.setup_no_filter))
        ConnectOutcome.MissingBranch -> NoticeText(
            stringResource(if (folder) R.string.child_no_branch else R.string.setup_no_branch), error = true)
        ConnectOutcome.OtherRepository -> NoticeText(stringResource(R.string.setup_other_repository), error = true)
        ConnectOutcome.PinUnavailable -> NoticeText(stringResource(R.string.child_pin_unavailable), error = true)
        ConnectOutcome.SignInUnreadable -> NoticeText(stringResource(R.string.setup_sign_in_unreadable), error = true)
        ConnectOutcome.SignInRefused -> NoticeText(stringResource(R.string.setup_sign_in_refused), error = true)
        ConnectOutcome.NotFound -> NoticeText(stringResource(R.string.setup_not_found), error = true)
        is ConnectOutcome.Redirected -> NoticeText(
            outcome.host?.let { stringResource(R.string.setup_redirected_host, it) } ?: stringResource(R.string.setup_redirected),
            error = true,
        )
        ConnectOutcome.Failed -> NoticeText(stringResource(R.string.setup_failed), error = true)
    }
}

@Composable
private fun SetupNotice(error: Boolean = false, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(color = if (error) Color.Transparent else colors.surfaceContainerHigh, shape = MaterialTheme.shapes.medium) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = if (error) 0.dp else 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                if (error) WarningIcon else InfoIcon,
                contentDescription = null,
                tint = if (error) colors.error else colors.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            content()
        }
    }
}

@Composable
private fun NoticeText(text: String, error: Boolean = false) {
    SetupNotice(error) { OutcomeText(text, error) }
}

@Composable
private fun OutcomeText(text: String, error: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Text(
        text,
        modifier = Modifier.testTag("outcome").semantics { liveRegion = LiveRegionMode.Polite },
        color = if (error) colors.error else colors.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun KeyChangedOutcome(
    outcome: ConnectOutcome.KeyChanged,
    repair: Boolean,
    onTrust: (HostKeyStore.Challenge) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutcomeText(stringResource(R.string.setup_key_changed), error = true)
        val fingerprintStyle = PostType.codeSmall
        Text(
            outcome.pinned?.let { stringResource(R.string.setup_key_before, it.fingerprint) } ?: stringResource(R.string.setup_key_before_unreadable),
            color = colors.error,
            style = fingerprintStyle,
        )
        Text(stringResource(R.string.setup_key_now, outcome.offered.fingerprint), color = colors.error, style = fingerprintStyle)
        if (repair) {
            Text(stringResource(R.string.setup_check_in_settings), color = colors.error, style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = onOpenSettings, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                Text(stringResource(R.string.setup_settings))
            }
        } else {
            TextButton(onClick = { onTrust(outcome.challenge) }, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                Text(stringResource(R.string.setup_trust_new))
            }
        }
    }
}

// The mockups' outline icons. Text labels name the paired Copy and Share icons.
private fun setupIcon(name: String, path: String, autoMirror: Boolean = false): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = autoMirror).addPath(
        pathData = PathParser().parsePathString(path).toNodes(),
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()

private val BackIcon = setupIcon("Back", "M20 12H4M11 5l-7 7 7 7", autoMirror = true)
private val MoreIcon = setupIcon("More", "M12 5.2v.6M12 11.7v.6M12 18.2v.6")
private val CopyIcon = setupIcon("Copy", "M8 16H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v3M10 8h9a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2h-9a2 2 0 0 1-2-2v-9a2 2 0 0 1 2-2z")
private val ShareIcon = setupIcon(
    "Share",
    "M20.5 5.5a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0Z " +
        "M8.5 12a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0Z " +
        "M20.5 18.5a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0Z " +
        "M8.2 10.8l7.6-4.1M8.2 13.2l7.6 4.1",
)
private val InfoIcon = setupIcon("Info", "M21 12a9 9 0 1 0-18 0 9 9 0 1 0 18 0M12 11v5.5m0-8.8v.2")
private val WarningIcon = setupIcon("Warning", "M21 12a9 9 0 1 0-18 0 9 9 0 1 0 18 0M12 7.5V13M12 16.3v.2")
