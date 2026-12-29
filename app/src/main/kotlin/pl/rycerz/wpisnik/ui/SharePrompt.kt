package pl.rycerz.wpisnik.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.data.DEFAULT_PHOTO_COUNT
import pl.rycerz.wpisnik.photos.ShareProblem
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.DialogButtons
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog

@Composable
internal fun ShareProgress() {
    Snackbar(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 80.dp)
        .semantics { liveRegion = LiveRegionMode.Polite }) { Text(stringResource(R.string.share_copying)) }
}

@Composable
internal fun ShareFailure(notice: Any, problem: ShareProblem? = null, limit: Int = DEFAULT_PHOTO_COUNT, onShown: () -> Unit) {
    val host = remember { SnackbarHostState() }
    val message = stringResource(when (problem) {
        ShareProblem.Access -> R.string.share_access
        ShareProblem.Count -> R.string.share_count
        ShareProblem.Photo -> R.string.share_photo
        ShareProblem.Total -> R.string.share_total
        ShareProblem.Save -> R.string.share_save
        ShareProblem.Invalid, null -> R.string.share_failed
    }, limit)
    LaunchedEffect(notice, host) {
        host.showSnackbar(message)
        onShown()
    }
    SnackbarHost(host, Modifier.padding(bottom = 80.dp))
}

@Composable
internal fun SharePrompt(keep: () -> Unit, open: () -> Unit) {
    val title = stringResource(R.string.share_question)
    WpisnikDialog(title, keep) {
        Text(stringResource(R.string.share_detail), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        DialogButtons {
            DialogButton(R.string.share_keep, keep)
            DialogButton(R.string.share_open, open)
        }
    }
}
