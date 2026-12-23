package pl.rycerz.wpisnik.ui.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.ui.parts.CodeBlock
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.DialogButtons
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
    WpisnikDialog(title, onCancel) {
        if (repository != null) Text(repository, style = PostType.codeSmall)
        Text(
            stringResource(R.string.setup_trust_description, offer.host),
            color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        CodeBlock(offer.fingerprint, modifier = Modifier.testTag("fingerprint"))
        DialogButtons {
            DialogButton(R.string.setup_copy, { onCopy(offer.fingerprint) })
            Spacer(Modifier.weight(1f))
            FlowRow(horizontalArrangement = Arrangement.End) {
                DialogButton(R.string.setup_cancel, onCancel)
                DialogButton(R.string.setup_trust, { onTrust(challenge) })
            }
        }
    }
}

