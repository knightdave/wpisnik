package pl.rycerz.wpisnik.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog

internal fun Context.needsLocalAccess(): Boolean = Build.VERSION.SDK_INT >= 37 &&
    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalAccessPrompt(access: LocalAccess, repository: String? = null) {
    val step = access.step ?: return
    val context = LocalContext.current
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { access.returned() }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { access.returned() }
    if (step != LocalAccess.Step.Explain && step != LocalAccess.Step.Denied) return

    val denied = access.denied
    val title = stringResource(if (denied) R.string.local_access_off else R.string.local_access_title)
    WpisnikDialog(access::dismiss) {
        Column(Modifier.semantics { paneTitle = title }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            if (repository != null) Text(repository, style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(if (denied) R.string.local_access_settings else R.string.local_access_reason),
                style = MaterialTheme.typography.bodyMedium)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                DialogButton(R.string.setup_cancel, access::dismiss)
                DialogButton(if (denied) R.string.local_open_settings else R.string.setup_continue, {
                    if (access.step != step || !access.launch()) return@DialogButton
                    try {
                        if (denied) {
                            settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null)))
                        } else if (Build.VERSION.SDK_INT >= 37) {
                            request.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                        }
                    } catch (_: ActivityNotFoundException) {
                        access.returned()
                    } catch (_: SecurityException) {
                        access.returned()
                    }
                })
            }
        }
    }
}
