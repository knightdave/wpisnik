package pl.rycerz.wpisnik.ui.settings

import android.os.Bundle
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.ui.parts.CodeBlock
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.DialogButtons
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog
import pl.rycerz.wpisnik.ui.parts.keyBefore
import pl.rycerz.wpisnik.ui.parts.keyNow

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
    WpisnikDialog(title, onCancel) {
        // Both fingerprints in one block (D.15), the sentence under it in the dialog's text colour.
        CodeBlock(keyBefore(change.pinned), keyNow(change.offered), modifier = Modifier.testTag("key-fingerprints"))
        Text(
            stringResource(if (shown != null) R.string.settings_trust_warning else R.string.settings_fresh_check),
            color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        DialogButtons {
            if (shown == null) {
                DialogButton(R.string.settings_close, onCancel)
            } else {
                DialogButton(R.string.setup_cancel, onCancel)
                DialogButton(R.string.settings_trust_new, onClick = { onTrust(shown) })
            }
        }
    }
}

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
