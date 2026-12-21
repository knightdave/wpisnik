package pl.rycerz.wpisnik.ui.setup

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.WpisnikApp
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog
import pl.rycerz.wpisnik.ui.theme.PostType

@Composable
private fun ChooseKey(request: KeyPrompt.Picker, entry: KeyImport) {
    val context = LocalContext.current.applicationContext
    val chooser = rememberLauncherForActivityResult(StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) entry.file(request, null)
        else entry.file(request) {
            val data = result.data ?: return@file null
            val uri = data.data ?: return@file null
            val app = context as WpisnikApp
            val safe = data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0 &&
                app.container.photoInputs.accepts(uri) &&
                app.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
            if (safe) app.contentResolver.openInputStream(uri) else null
        }
    }
    // Keep only the launch flag across rotation. The request belongs to this setup entry.
    var launched by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(request) {
        if (!launched) {
            launched = true
            try {
                chooser.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"))
            } catch (_: RuntimeException) {
                entry.file(request) { null }
            }
        }
    }
}

/** Request plain clipboard text only in response to Paste. Never open a clipboard URI. */
private fun pastedText(context: Context): CharSequence? = try {
    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
    if (clip?.itemCount == 1) clip.getItemAt(0).text else null
} catch (_: RuntimeException) {
    null
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun KeyImportDialog(prompt: KeyPrompt, entry: KeyImport, repair: Boolean) {
    val (headingId, help) = when (prompt) {
        is KeyPrompt.Picker -> {
            key(prompt) { ChooseKey(prompt, entry) }
            return
        }
        KeyPrompt.Source -> R.string.setup_own_key to R.string.setup_import_help
        KeyPrompt.TooLarge -> R.string.setup_own_key to R.string.setup_key_limit
        KeyPrompt.Failed -> R.string.setup_own_key to R.string.setup_import_failed
        is KeyPrompt.Paste -> R.string.setup_key_paste_title to R.string.setup_key_paste_help
        is KeyPrompt.Reading -> R.string.setup_key_loading to null
        is KeyPrompt.Unlock -> R.string.setup_unlock_title to R.string.setup_unlock_help
        is KeyPrompt.Confirm -> R.string.setup_confirm_key to
            if (repair) R.string.setup_confirm_current else R.string.setup_confirm_first
    }
    val title = stringResource(headingId)
    WpisnikDialog(entry::dismiss) {
        Column(Modifier.semantics { paneTitle = title }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            if (help != null) {
                Text(stringResource(help), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium)
            }
            val passphrase = if (prompt is KeyPrompt.Unlock) remember(prompt) { TextFieldState() } else null
            if (prompt is KeyPrompt.Unlock && passphrase != null) {
                val focus = remember { FocusRequester() }
                DisposableEffect(passphrase) {
                    onDispose {
                        passphrase.clearText()
                        passphrase.undoState.clearHistory()
                    }
                }
                OutlinedSecureTextField(
                    state = passphrase,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    label = { Text(stringResource(R.string.setup_passphrase)) },
                    textObfuscationMode = TextObfuscationMode.Hidden,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    isError = prompt.wrong,
                    supportingText = if (prompt.wrong) ({
                        Text(stringResource(R.string.setup_wrong_passphrase),
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }) else null,
                )
                LaunchedEffect(passphrase) { focus.requestFocus() }
            }
            if (prompt is KeyPrompt.Paste) {
                val context = LocalContext.current
                // No editable text, selection, autofill or Undo history ever contains the clipboard value.
                OutlinedTextField(
                    value = if (prompt.filled) "••••••••" else "",
                    onValueChange = {},
                    modifier = Modifier.fillMaxWidth(),
                    readOnly = true,
                    label = { Text(stringResource(R.string.setup_private)) },
                    trailingIcon = { DialogButton(R.string.setup_paste, { entry.paste(pastedText(context)) }) },
                    textStyle = PostType.codeSmall,
                    supportingText = if (prompt.filled) ({
                        Text(stringResource(R.string.setup_pasted), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }) else null,
                )
            }
            if (prompt is KeyPrompt.Confirm) {
                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Text(prompt.fingerprint, Modifier.fillMaxWidth().padding(12.dp), style = PostType.codeSmall)
                }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                DialogButton(R.string.setup_cancel, entry::dismiss)
                when (prompt) {
                    KeyPrompt.Source -> {
                        DialogButton(R.string.setup_paste_key, entry::choosePaste)
                        DialogButton(R.string.setup_choose_key, { entry.chooseFile() })
                    }
                    is KeyPrompt.Paste -> DialogButton(R.string.setup_read_key, entry::readPaste, prompt.filled)
                    is KeyPrompt.Confirm -> DialogButton(R.string.setup_use_key, { entry.confirm(prompt) })
                    is KeyPrompt.Unlock -> if (passphrase != null) {
                        DialogButton(R.string.setup_unlock, {
                            val value = passphrase.text
                            val chars = CharArray(value.length) { value[it] }
                            passphrase.clearText()
                            passphrase.undoState.clearHistory()
                            entry.unlock(chars)
                        }, passphrase.text.isNotEmpty())
                    }
                    KeyPrompt.TooLarge, KeyPrompt.Failed -> DialogButton(R.string.setup_import_retry, {
                        entry.dismiss()
                        entry.begin()
                    })
                    is KeyPrompt.Picker, is KeyPrompt.Reading -> Unit
                }
            }
        }
    }
}
