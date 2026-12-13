package pl.rycerz.wpisnik.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.WpisnikApp
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.outbox.Outbox
import pl.rycerz.wpisnik.ui.home.OnPhoneRow
import java.io.IOException

/** Only the writer chooses the destination. Never give another app a reference to a private file. */
@Composable
internal fun rememberSavePhoto(outbox: Outbox): (OnPhoneRow) -> Unit {
    val app = LocalContext.current.applicationContext as WpisnikApp
    var pending by rememberSaveable { mutableStateOf<Array<String>?>(null) }
    fun report(saved: Boolean) {
        Toast.makeText(app, if (saved) R.string.home_photo_saved else R.string.home_photo_failed,
            Toast.LENGTH_LONG).show()
    }
    fun receive(uri: Uri?) {
        val (id, path) = pending ?: return
        pending = null
        if (uri == null) return
        app.processScope.launch {
            val saved = try {
                val allowed = app.container.photoInputs.accepts(uri) &&
                    app.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
                val bytes = if (allowed) outbox.missingPhotoCopy(id, path) else null
                bytes != null && app.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } != null
            } catch (_: IOException) {
                false
            } catch (_: RuntimeException) {
                // A provider can revoke access or disappear before the stream is closed.
                false
            }
            withContext(Dispatchers.Main) { report(saved) }
        }
    }
    val webp = rememberLauncherForActivityResult(CreateDocument("image/webp"), ::receive)
    val gif = rememberLauncherForActivityResult(CreateDocument("image/gif"), ::receive)
    return save@{ row ->
        val reason = row.reason as? Attention.Stale ?: return@save
        if (!reason.missingFromPost || pending != null) return@save
        val name = reason.path.substringAfterLast('/')
        pending = arrayOf(row.id, reason.path)
        try {
            (if (name.endsWith(".gif")) gif else webp).launch(name)
        } catch (_: ActivityNotFoundException) {
            pending = null
            report(false)
        } catch (_: SecurityException) {
            pending = null
            report(false)
        }
    }
}
