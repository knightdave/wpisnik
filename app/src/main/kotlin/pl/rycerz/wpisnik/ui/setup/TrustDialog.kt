package pl.rycerz.wpisnik.ui.setup

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog
import pl.rycerz.wpisnik.ui.theme.PostType

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TrustDialog(
    challenge: HostKeyStore.Challenge, onCopy: (String) -> Unit, onCancel: () -> Unit,
    onTrust: (HostKeyStore.Challenge) -> Unit, repository: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val offer = challenge.offered
    val title = stringResource(R.string.setup_trust_title)
    WpisnikDialog(onCancel) {
        DialogPane(title) {
            Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            if (repository != null) Text(repository, style = PostType.codeSmall)
            Text(
                stringResource(R.string.setup_trust_description, offer.host),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = colors.surfaceContainerHigh,
                contentColor = colors.onSurface,
            ) {
                Text(
                    offer.fingerprint,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp).testTag("fingerprint"),
                    style = PostType.codeSmall,
                )
            }
            FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TrustAction(R.string.setup_copy) { onCopy(offer.fingerprint) }
                Spacer(Modifier.weight(1f))
                FlowRow(horizontalArrangement = Arrangement.End) {
                    TrustAction(R.string.setup_cancel, onCancel)
                    TrustAction(R.string.setup_trust) { onTrust(challenge) }
                }
            }
        }
    }
}

/**
 * The content of a setup dialog, named by its [title] for accessibility services as a stock AlertDialog names itself,
 * with the 12 dp spacing of WpisnikDialog's own column.
 */
@Composable
internal fun DialogPane(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.semantics { paneTitle = title }, verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

@Composable
private fun TrustAction(@StringRes label: Int, onClick: () -> Unit) = DialogButton(label, onClick)
