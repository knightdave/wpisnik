package pl.rycerz.wpisnik.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog

@Composable
internal fun ShareFailure(notice: Any, onShown: () -> Unit) {
    val host = remember { SnackbarHostState() }
    val message = stringResource(R.string.share_failed)
    LaunchedEffect(notice, host) {
        host.showSnackbar(message)
        onShown()
    }
    SnackbarHost(host, Modifier.padding(bottom = 80.dp))
}

@Composable
internal fun SharePrompt(keep: () -> Unit, open: () -> Unit) {
    val title = stringResource(R.string.share_question)
    WpisnikDialog(keep) {
        Column(Modifier.semantics { paneTitle = title }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.share_detail), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                DialogButton(R.string.share_keep, keep)
                DialogButton(R.string.share_open, open)
            }
        }
    }
}
