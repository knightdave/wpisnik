package pl.rycerz.wpisnik.ui.setup

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.Submodule
import pl.rycerz.wpisnik.data.ChildRequest
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.childFor
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog
import pl.rycerz.wpisnik.ui.theme.PostType

/** A local selection. Nothing contacts the server until one of the access choices is confirmed. */
internal class FolderCheck(
    val path: String, val media: Boolean, val module: Submodule? = null,
    val reading: Boolean = false, val nested: Boolean = false,
)

@Composable
internal fun AheadQuestion(paths: List<String>, cancel: () -> Unit, open: () -> Unit, choosing: Boolean = false) {
    val title = stringResource(R.string.child_edit)
    WpisnikDialog(cancel) {
        DialogPane(title) {
            DialogTitle(title)
            paths.forEach { Text(it, style = PostType.code) }
            Text(stringResource(R.string.child_wait))
            DialogButtons {
                DialogButton(R.string.setup_cancel, cancel)
                DialogButton(if (choosing) R.string.child_select else R.string.child_open, open)
            }
        }
    }
}

@Composable
internal fun BranchLabel(branch: String?) {
    if (branch == null) Text(stringResource(R.string.child_default), style = MaterialTheme.typography.bodyMedium)
    else Text(stringResource(R.string.child_branch_name, branch), style = PostType.codeSmall)
}

@Composable
internal fun ChildAccess(
    site: Site, selection: FolderCheck, cancel: () -> Unit, connect: (ChildRequest) -> Unit,
) {
    val module = selection.module
    val previous = site.childFor(selection.path)
    // An unvalidated address can include accidentally pasted secrets. Keep it out of saved state.
    var typed by remember(selection) { mutableStateOf("") }
    var remote by remember(selection) {
        mutableStateOf(module?.let {
            if (it.url.startsWith("git://")) null else it.destination()
        })
    }
    val chosen = remote
    val title = stringResource(when {
        selection.reading -> R.string.child_loading
        module == null -> R.string.child_check
        chosen == null -> R.string.child_address
        else -> R.string.child_connect
    })
    WpisnikDialog(cancel) {
        DialogPane(title) {
            DialogTitle(title)
            Text(selection.path, style = PostType.code)
            when {
                selection.reading -> DialogButton(R.string.setup_cancel, cancel)
                module == null -> {
                    Text(stringResource(if (selection.nested) R.string.child_nested else R.string.child_unreadable))
                    DialogButtons { DialogButton(R.string.folders_ok, cancel) }
                }
                chosen == null -> {
                    val parsed = RemoteAddress.parse(typed)
                    val valid = parsed?.let { runCatching { module.destination(it.url) }.getOrNull() }
                    Text(module.url, style = PostType.codeSmall)
                    Text(stringResource(R.string.child_address_help))
                    OutlinedTextField(
                        value = typed, onValueChange = { typed = it }, singleLine = true,
                        label = { Text(stringResource(R.string.setup_repository_address)) },
                        modifier = Modifier.fillMaxWidth().testTag("child-address"), textStyle = PostType.codeSmall,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                        isError = typed.isNotEmpty() && valid == null,
                    )
                    if (typed.isNotEmpty() && valid == null) Text(
                        stringResource(if (parsed == null) R.string.child_invalid else R.string.child_different),
                        color = MaterialTheme.colorScheme.error,
                    )
                    DialogButtons {
                        DialogButton(R.string.setup_cancel, cancel)
                        DialogButton(R.string.child_next, { remote = valid }, enabled = valid != null)
                    }
                }
                else -> {
                    val request = ChildRequest(site, module, chosen, false)
                    val compatible = RemoteAddress.parse(site.address)?.canShareAccessWith(chosen) == true
                    val ssh = chosen.kind == RemoteAddress.Kind.SSH
                    if (previous != null && request.previous == null) {
                        Text(stringResource(R.string.child_change))
                        Text(stringResource(R.string.child_before))
                        Text(previous.address, style = PostType.codeSmall)
                        BranchLabel(previous.branch)
                        Text(stringResource(R.string.child_now))
                    } else if (previous != null && previous.pin != module.pin) {
                        Text(stringResource(R.string.child_reload))
                    }
                    Text(chosen.url, style = PostType.codeSmall)
                    BranchLabel(request.branch)
                    Text(stringResource(R.string.child_for))
                    if (!compatible && request.previous == null) Text(stringResource(R.string.child_access))
                    DialogButtons {
                        DialogButton(R.string.setup_cancel, cancel)
                        DialogButton(if (ssh) R.string.child_new_key else R.string.child_new_login, { connect(request) })
                        if (compatible) DialogButton(if (ssh) R.string.child_key else R.string.child_login, {
                            connect(ChildRequest(site, module, chosen, true))
                        })
                        if (request.previous != null) DialogButton(R.string.child_use, {
                            connect(ChildRequest(site, module, chosen, false, useSavedAccess = true))
                        })
                    }
                }
            }
        }
    }
}
