package pl.rycerz.wpisnik.photos

import android.content.ContentResolver
import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.outbox.DraftPhotos

class CameraProvider : FileProvider()

/** Keep the camera's original in a private, unbacked directory. Only its new URI is ever granted. */
internal class PhotoInputs(
    private val context: Context,
    private val files: DraftPhotos,
    private val size: () -> Int,
) {
    private val authority = context.packageName + ".camera"
    private val dir = File(context.cacheDir, "captures")
    private val token = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    fun accepts(uri: Uri): Boolean {
        val provider = uri.authority ?: return false
        return uri.scheme == ContentResolver.SCHEME_CONTENT && provider.isNotBlank() &&
            '@' !in provider && !provider.equals(authority, ignoreCase = true)
    }

    private fun capture(id: String): File? {
        if (!token.matches(id) || !Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return null
        return File(dir, "$id.jpg")
    }

    suspend fun cameraUri(id: String): Uri? = withContext(Dispatchers.IO) {
        try {
            if (!token.matches(id)) return@withContext null
            dir.mkdirs()
            val photo = capture(id) ?: return@withContext null
            if (!photo.createNewFile()) return@withContext null
            FileProvider.getUriForFile(context, authority, photo)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            capture(id)?.delete()
            null
        }
    }

    suspend fun discard(id: String) = withContext(NonCancellable + Dispatchers.IO) {
        capture(id)?.delete()
    }

    suspend fun cameraResult(id: String, ok: Boolean, existing: List<DraftPhoto>): List<DraftPhoto>? =
        try {
            if (!ok) emptyList() else import(existing, listOf {
                val path = capture(id)?.toPath()
                if (path == null || !Files.isRegularFile(path, NOFOLLOW_LINKS)) null
                else Files.newInputStream(path, NOFOLLOW_LINKS)
            })
        } finally {
            discard(id)
        }

    /** Abandoned requests only. A camera may still have the file open when our process restarts. */
    fun sweep() {
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return
        val before = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
        for (file in dir.listFiles().orEmpty()) {
            if (file == capture(file.name.removeSuffix(".jpg")) && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)
                && file.lastModified() in 1 until before) file.delete()
        }
    }

    suspend fun picked(uris: List<Uri>, existing: List<DraftPhoto>): List<DraftPhoto>? {
        if (uris.size + existing.size > PostPhotos.LIMIT || uris.any { !accepts(it) }) return null
        return import(existing, uris.map { uri -> { context.contentResolver.openInputStream(uri) } })
    }

    private suspend fun import(existing: List<DraftPhoto>, sources: List<() -> InputStream?>): List<DraftPhoto>? =
        withContext(Dispatchers.IO) {
            if (sources.size + existing.size > PostPhotos.LIMIT) return@withContext null
            val limit = size()
            val result = mutableListOf<DraftPhoto>()
            for (open in sources) {
                val encoded = PhotoImport.read(limit, open) ?: return@withContext null
                result += files.save(encoded) ?: return@withContext null
                if (!files.fits(existing + result)) return@withContext null
            }
            result
        }

    suspend fun thumbnail(photo: DraftPhoto, edge: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        val bytes = files.read(photo) ?: return@withContext null
        try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                val largest = maxOf(info.size.width, info.size.height)
                if (largest > edge) decoder.setTargetSize(
                    (info.size.width * edge / largest).coerceAtLeast(1),
                    (info.size.height * edge / largest).coerceAtLeast(1),
                )
            }.asImageBitmap()
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
