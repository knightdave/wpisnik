package pl.rycerz.wpisnik.ui.home

import android.os.SystemClock
import android.view.ViewConfiguration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.data.headline
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons
import pl.rycerz.wpisnik.ui.parts.WpisnikMenu

internal fun PostMeta.name() = headline().ifBlank { path.substringAfterLast('/') }

// A saved question must not silently apply to a newer version, even after rotation.
internal fun PostMeta.question() = listOf(path, blobId)
internal fun OnPhoneRow.question(): List<String>? {
    val conflict = reason as? Attention.Stale ?: return null
    if (action != RowAction.Resolve || !conflict.existing) return null
    return listOf(id, conflict.path, conflict.actualBlobId.orEmpty(), conflict.actualMode.toString(), deleting.toString())
}

private val external = homeIcon("Open on site", "M14 4h6v6M20 4l-9 9M10 5H5v14h14v-5")
private val bin = homeIcon("Delete", "M3 6h18M10 10v7m4-7v7M8 6V3h8v3M5 6l1 15h12l1-15")

@Composable
internal fun PostMenu(
    post: PostMeta, working: Boolean, edit: () -> Unit, visit: (() -> Unit)?, delete: () -> Unit,
) {
    var open by remember(post.path, post.blobId, working) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    fun choose(action: () -> Unit) {
        if (!open || working) return
        open = false
        action()
    }
    Box(Modifier.padding(top = 4.dp, end = 4.dp)) {
        val label = stringResource(R.string.home_site_menu, post.name())
        IconButton(onClick = { open = true }, enabled = !working,
            modifier = Modifier.size(48.dp).testTag("post-menu").semantics { contentDescription = label }) {
            if (working) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Icon(WpisnikIcons.More, null, tint = colors.onSurfaceVariant)
        }
        WpisnikMenu(expanded = open, onDismiss = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.home_edit)) },
                leadingIcon = { Icon(WpisnikIcons.Pen, null) },
                onClick = { choose(edit) },
            )
            if (visit != null) DropdownMenuItem(
                text = { Text(stringResource(R.string.open_on_site)) },
                leadingIcon = { Icon(external, null) },
                onClick = { choose(visit) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.home_delete), color = colors.error) },
                leadingIcon = { Icon(bin, null, tint = colors.error) },
                onClick = { choose(delete) },
            )
        }
    }
}

@Composable
internal fun SiteLink(visit: () -> Unit) {
    var lastVisit by remember { mutableStateOf<Long?>(null) }
    TextButton(colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant), onClick = {
        val now = SystemClock.uptimeMillis()
        if (lastVisit?.let { now - it <= ViewConfiguration.getDoubleTapTimeout() } != true) {
            lastVisit = now
            visit()
        }
    }) {
        Icon(external, null, modifier = Modifier.size(18.dp))
        Text(stringResource(R.string.open_on_site), modifier = Modifier.padding(start = 6.dp), fontWeight = androidx.compose.ui.text.font.FontWeight.Normal)
    }
}

@Composable
private fun SiteQuestion(title: String, message: String, dismiss: () -> Unit, actions: @Composable () -> Unit) {
    WpisnikDialog(dismiss) {
        Column(Modifier.semantics { paneTitle = title }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            actions()
        }
    }
}

@Composable
private fun DestructiveButton(label: Int, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    MaterialTheme(colorScheme = colors.copy(primary = colors.error)) { DialogButton(label, click) }
}

@Composable
internal fun ReservedQuestion(path: String, close: () -> Unit, read: () -> Unit) {
    SiteQuestion(stringResource(R.string.copy_reserved), stringResource(R.string.copy_reserved_help), close) {
        Text(path, style = MaterialTheme.typography.bodyMedium, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            DialogButton(R.string.new_post_close, close)
            DialogButton(R.string.copy_open, read)
        }
    }
}

@Composable
internal fun DeleteQuestion(post: PostMeta, cancel: () -> Unit, confirm: () -> Unit) {
    SiteQuestion(stringResource(R.string.home_delete_title), stringResource(R.string.home_delete_text, post.name()), cancel) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            DialogButton(R.string.setup_cancel, cancel)
            DestructiveButton(R.string.home_delete, confirm)
        }
    }
}

@Composable
internal fun EditScheduledQuestion(keep: () -> Unit, edit: () -> Unit) {
    SiteQuestion(stringResource(R.string.home_edit_scheduled), stringResource(R.string.home_edit_scheduled_help), keep) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            DialogButton(R.string.home_keep_scheduled, keep)
            DialogButton(R.string.home_remove_time_edit, edit)
        }
    }
}

@Composable
internal fun CopyQuestion(close: () -> Unit, offline: Boolean, edit: () -> Unit) {
    val help = if (offline) R.string.home_copy_offline else R.string.home_copy_help
    SiteQuestion(stringResource(R.string.home_conflict_copy), stringResource(help), close) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            DialogButton(R.string.new_post_close, close)
            DialogButton(R.string.home_edit, edit)
        }
    }
}

@Composable
internal fun ResolveQuestion(row: OnPhoneRow, cancel: () -> Unit, decide: (Resolution) -> Unit) {
    var confirmingDrop by rememberSaveable(row.question()) { mutableStateOf(false) }
    if (confirmingDrop && !row.deleting) {
        DiscardDialog(
            text = row.text, phoneOnly = true, editing = true,
            onCancel = { confirmingDrop = false },
            onDiscard = {
                if (confirmingDrop) {
                    confirmingDrop = false
                    decide(Resolution.DropMine)
                }
            },
        )
        return
    }
    val message = if (row.deleting) R.string.home_changes_delete else R.string.home_changes_text
    SiteQuestion(stringResource(R.string.home_changes_title), stringResource(message, row.text), cancel) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            if (row.deleting) {
                DialogButton(R.string.home_no_delete, { decide(Resolution.DropMine) })
            } else {
                DialogButton(R.string.home_keep_as_new, { decide(Resolution.KeepAsNew) })
                DestructiveButton(R.string.home_drop_mine) { confirmingDrop = true }
                if (row.canOverwrite) DestructiveButton(R.string.home_overwrite) { decide(Resolution.Overwrite) }
            }
        }
    }
}
