package pl.rycerz.wpisnik.ui.setup

import androidx.annotation.StringRes
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.data.HostKeyStore

@OptIn(ExperimentalComposeUiApi::class, ExperimentalLayoutApi::class)
@Composable
fun TrustDialog(challenge: HostKeyStore.Challenge, onCopy: (String) -> Unit, onCancel: () -> Unit, onTrust: (HostKeyStore.Challenge) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val offer = challenge.offered
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            // The native dialog owns this whole strip, including the gutters beside the panel.
            Spacer(Modifier.matchParentSize().pointerInput(onCancel) { detectTapGestures { onCancel() } })
            Surface(
                // A Dialog is its own window, so the activity's tag export does not reach it.
                modifier = Modifier.padding(horizontal = 20.dp).widthIn(max = 560.dp).fillMaxWidth()
                    .semantics { testTagsAsResourceId = true },
                shape = RoundedCornerShape(28.dp),
                color = colors.surfaceContainerLowest,
                contentColor = colors.onSurface,
            ) {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()).padding(start = 24.dp, top = 24.dp, end = 24.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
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
                        shape = RoundedCornerShape(10.dp),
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
        }
    }
}

@Composable
private fun TrustAction(@StringRes label: Int, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
        Text(stringResource(label))
    }
}
