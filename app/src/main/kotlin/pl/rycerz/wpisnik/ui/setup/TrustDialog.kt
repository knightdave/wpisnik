package pl.rycerz.wpisnik.ui.setup

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TrustDialog(challenge: HostKeyStore.Challenge, onCopy: (String) -> Unit, onCancel: () -> Unit, onTrust: (HostKeyStore.Challenge) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val offer = challenge.offered
    WpisnikDialog(onCancel) {
        Text(
            stringResource(R.string.setup_trust_title),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmall,
        )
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
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp).testTag("fingerprint"),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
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

@Composable
private fun TrustAction(@StringRes label: Int, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
        Text(stringResource(label))
    }
}
