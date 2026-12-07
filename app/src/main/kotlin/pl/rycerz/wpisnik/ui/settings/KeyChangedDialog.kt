package pl.rycerz.wpisnik.ui.settings

import android.os.Bundle
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog
import pl.rycerz.wpisnik.ui.theme.PostType

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun KeyChangedDialog(
    change: HostKeyStore.Mismatch,
    challenge: HostKeyStore.Challenge?,
    onCancel: () -> Unit,
    onTrust: (HostKeyStore.Challenge) -> Unit,
) {
    val shown = challenge?.takeIf { it.matches(change) }
    val colors = MaterialTheme.colorScheme
    val title = stringResource(R.string.settings_key_changed)
    WpisnikDialog(onCancel) {
        SettingsDialogPane(title) {
            Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            // Both fingerprints in one block (D.15), the sentence under it in the dialog's text colour.
            Surface(
                modifier = Modifier.fillMaxWidth().testTag("key-fingerprints"),
                shape = MaterialTheme.shapes.medium,
                color = colors.surfaceContainerHigh,
                contentColor = colors.onSurface,
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        change.pinned?.let { stringResource(R.string.setup_key_before, it.fingerprint) }
                            ?: stringResource(R.string.setup_key_before_unreadable),
                        style = PostType.codeSmall,
                    )
                    Text(stringResource(R.string.setup_key_now, change.offered.fingerprint), style = PostType.codeSmall)
                }
            }
            Text(
                stringResource(if (shown != null) R.string.settings_trust_warning else R.string.settings_fresh_check),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (shown == null) {
                    SettingsDialogButton(R.string.settings_close, onCancel)
                } else {
                    SettingsDialogButton(R.string.setup_cancel, onCancel)
                    SettingsDialogButton(R.string.settings_trust_new, onClick = { onTrust(shown) })
                }
            }
        }
    }
}

/**
 * The content of a Settings dialog, named by its [title] for accessibility services as a stock AlertDialog names itself,
 * with the 12 dp spacing of WpisnikDialog's own column.
 */
@Composable
internal fun SettingsDialogPane(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.semantics { paneTitle = title }, verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

@Composable
internal fun SettingsDialogButton(@StringRes label: Int, onClick: () -> Unit, enabled: Boolean = true) =
    DialogButton(label, onClick, enabled)

internal fun SettingsState.keyDialogSnapshot(): KeyDialogSnapshot? = keyChanged?.let { change ->
    KeyDialogSnapshot(change, keyChallenge?.takeIf { it.matches(change) })
}

private fun HostKeyStore.Challenge.matches(change: HostKeyStore.Mismatch): Boolean =
    offered == change.offered && previous == HostKeyStore.Verdict.Changed(change.pinned)

/** Keep the fingerprints and observation shown at opening, including across rotation. */
internal data class KeyDialogSnapshot(val change: HostKeyStore.Mismatch, val challenge: HostKeyStore.Challenge?) {
    companion object {
        val Saver = Saver<KeyDialogSnapshot?, Bundle>(
            save = { shown ->
                shown?.let {
                    Bundle().apply {
                        putBundle("offered", it.change.offered.toBundle())
                        putBundle("pinned", it.change.pinned?.toBundle())
                        it.challenge?.let { challenge -> putLong("observation", challenge.observation) }
                    }
                }
            },
            restore = { saved ->
                val offered = requireNotNull(saved.getBundle("offered")).toOffer()
                val pinned = saved.getBundle("pinned")?.toOffer()
                val challenge = if (saved.containsKey("observation")) {
                    HostKeyStore.Challenge(offered, HostKeyStore.Verdict.Changed(pinned), saved.getLong("observation"))
                } else null
                KeyDialogSnapshot(HostKeyStore.Mismatch(pinned, offered), challenge)
            },
        )
    }
}

private fun HostKeyOffer.toBundle(): Bundle = Bundle().apply {
    putString("host", host)
    putInt("port", port)
    putString("type", keyType)
    putString("fingerprint", fingerprint)
}

private fun Bundle.toOffer(): HostKeyOffer = HostKeyOffer(
    requireNotNull(getString("host")),
    getInt("port"),
    requireNotNull(getString("type")),
    requireNotNull(getString("fingerprint")),
)
