package pl.rycerz.wpisnik.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog
import pl.rycerz.wpisnik.ui.setup.SignInFields
import pl.rycerz.wpisnik.ui.setup.SiteSignIn
import pl.rycerz.wpisnik.ui.theme.PostType

/** Lives with this Home entry. Never put a sign-in in saved state. */
internal data class PhotoPrompt(
    val id: String,
    val reason: Attention.PhotoUpload,
    val fields: SiteSignIn? = if (reason.problem == LfsProblem.Access) SiteSignIn() else null,
    val saving: Boolean = false,
    val failed: Boolean = false,
    val folder: String? = null,
)

@Composable
internal fun PhotoAccessDialog(
    ask: PhotoPrompt, siteName: String, onClose: () -> Unit, onRefresh: () -> Unit, onConfirm: () -> Unit,
) {
    val request = checkNotNull(ask.reason.request)
    val storage = request.service != request.origin
    val title = stringResource(if (ask.fields == null) R.string.home_lfs_ask else R.string.home_lfs_login)
    val colors = MaterialTheme.colorScheme
    WpisnikDialog(onClose, dismissOnClickOutside = !ask.saving) {
        Column(Modifier.semantics { paneTitle = title }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            val folder = ask.folder
            val help = when {
                ask.fields != null -> if (folder == null) R.string.home_lfs_login_help else R.string.home_lfs_folder_login_help
                storage -> if (folder == null) R.string.home_lfs_storage else R.string.home_lfs_folder_storage
                else -> if (folder == null) R.string.home_lfs_service else R.string.home_lfs_folder_service
            }
            Text(stringResource(help, folder ?: siteName), style = MaterialTheme.typography.bodyMedium)
            if (storage) {
                Text(request.service, style = PostType.codeSmall)
                Text(stringResource(R.string.home_lfs_to), style = MaterialTheme.typography.labelLarge)
            }
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = colors.surfaceContainerHigh) {
                Text(request.origin, Modifier.padding(16.dp), style = PostType.codeSmall)
            }
            if (ask.fields != null) {
                SignInFields(ask.fields, enabled = !ask.saving, refused = false)
            } else {
                Text(stringResource(R.string.home_lfs_hint), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium)
            }
            if (ask.failed) {
                Text(stringResource(R.string.home_lfs_failed),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = colors.error)
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                DialogButton(R.string.setup_cancel, onClose, enabled = !ask.saving)
                DialogButton(R.string.home_lfs_refresh, onRefresh, enabled = !ask.saving)
                DialogButton(if (ask.fields == null) R.string.home_lfs_allow else R.string.home_lfs_save,
                    onConfirm, enabled = !ask.saving && ask.fields?.complete != false)
            }
        }
    }
}
