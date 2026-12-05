package pl.rycerz.wpisnik.ui.settings

import android.os.Bundle
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import pl.rycerz.wpisnik.ui.setup.WpisnikDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.data.HostKeyStore

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun KeyChangedDialog(
    change: HostKeyStore.Mismatch,
    challenge: HostKeyStore.Challenge?,
    onCancel: () -> Unit,
    onTrust: (HostKeyStore.Challenge) -> Unit,
) {
    val shown = challenge?.takeIf { it.matches(change) }
    WpisnikDialog(onCancel) {
        Text(
            stringResource(R.string.settings_key_changed),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmall,
        )
        val fingerprintStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
        Text(
            change.pinned?.let { stringResource(R.string.setup_key_before, it.fingerprint) }
                ?: stringResource(R.string.setup_key_before_unreadable),
            style = fingerprintStyle,
        )
        Text(stringResource(R.string.setup_key_now, change.offered.fingerprint), style = fingerprintStyle)
        Text(
            stringResource(if (shown != null) R.string.settings_trust_warning else R.string.settings_fresh_check),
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

@Composable
internal fun SettingsDialogButton(@StringRes label: Int, onClick: () -> Unit, enabled: Boolean = true) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
        Text(stringResource(label))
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
