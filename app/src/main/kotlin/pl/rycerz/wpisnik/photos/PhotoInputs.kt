package pl.rycerz.wpisnik.photos

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.data.atomicWrite
import pl.rycerz.wpisnik.outbox.DraftPhotos

class CameraProvider : FileProvider()

enum class PhotoFailure { Read, Save, Total }

/** Keys in skipped are one-based positions in this selection, independent of the draft's numbering. */
internal data class PhotoBatch(val photos: List<DraftPhoto>, val skipped: Map<Int, PhotoFailure> = emptyMap())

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

    suspend fun cameraResult(id: String, ok: Boolean, existing: List<DraftPhoto>): PhotoBatch =
        try {
            if (!ok) PhotoBatch(emptyList()) else import(existing, listOf {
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

    private fun sources(uris: List<Uri>): List<() -> InputStream?> =
        uris.map { uri -> { if (accepts(uri)) context.contentResolver.openInputStream(uri) else null } }

    /** The picker is a set of independent choices. Keep later photos even if one cannot be copied. */
    suspend fun selection(uris: List<Uri>, existing: List<DraftPhoto>): PhotoBatch =
        import(existing, sources(uris))

    /** A shared post must stay complete. Check the entire group before opening the first stream. */
    suspend fun picked(
        uris: List<Uri>, existing: List<DraftPhoto>, failed: (PhotoFailure) -> Unit = {},
    ): List<DraftPhoto>? {
        if (uris.size + existing.size > PostPhotos.LIMIT || uris.any { !accepts(it) }) return null
        val batch = import(existing, sources(uris), stopOnError = true)
        val problem = batch.skipped.values.firstOrNull() ?: return batch.photos
        failed(problem)
        return null
    }

    private suspend fun import(
        existing: List<DraftPhoto>, sources: List<() -> InputStream?>, stopOnError: Boolean = false,
    ): PhotoBatch = withContext(Dispatchers.IO) {
        require(sources.size + existing.size <= PostPhotos.LIMIT)
        val limit = size()
        val result = mutableListOf<DraftPhoto>()
        val skipped = mutableMapOf<Int, PhotoFailure>()
        for ((index, open) in sources.withIndex()) {
            val encoded = PhotoImport.read(limit, open)
            val photo = encoded?.let(files::save)
            skipped[index + 1] = when {
                encoded == null -> PhotoFailure.Read
                photo == null -> PhotoFailure.Save
                !files.fits(existing + result + photo) -> PhotoFailure.Total
                else -> {
                    result += photo
                    continue
                }
            }
            if (stopOnError) break
        }
        PhotoBatch(result, skipped)
    }

    private val previews = File(context.cacheDir, "post-previews")
    private val localImages = Mutex()
    private val downloads = Mutex()
    private val rejected = LruCache<String, Boolean>(256)
    private val objectName = Regex("[0-9a-f]{40}")

    /** Cached previews belong only to the current listing. Never touch full draft photos here. */
    fun prunePreviews(retain: () -> Set<String>) {
        if (!Files.isDirectory(previews.toPath(), NOFOLLOW_LINKS)) return
        val cached = previews.listFiles()?.takeIf { it.isNotEmpty() } ?: return
        val keep = retain()
        val name = Regex("[0-9a-f]{40}([0-9a-f]{24})?(\\.tmp)?")
        for (file in cached) {
            if (file.name !in keep && name.matches(file.name) && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) {
                file.delete()
            }
        }
    }

    /** After delivery only. The draft's full image may go away on the next cold start. */
    @Synchronized
    fun keepPreview(photo: DraftPhoto) {
        try {
            if (!DraftPhotos.valid(photo)) return
            previews.mkdirs()
            if (!Files.isDirectory(previews.toPath(), NOFOLLOW_LINKS)) return
            val target = File(previews, photo.sha256)
            if (Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS)) return
            val image = decode(files.read(photo) ?: return, 192) ?: return
            try {
                savePreview(target, image)
            } finally {
                image.recycle()
            }
        } catch (_: SecurityException) {
            // A thumbnail is optional. Failure must not affect delivery.
        }
    }

    suspend fun homePreview(photo: DraftPhoto): ImageBitmap? = withContext(Dispatchers.IO) {
        if (!DraftPhotos.valid(photo)) return@withContext null
        (cachedPreview(photo.sha256) ?: files.read(photo)?.let { decode(it, 192) })?.asImageBitmap()
    }

    @Synchronized
    private fun savePreview(target: File, image: Bitmap) {
        val output = ByteArrayOutputStream()
        if (image.compress(Bitmap.CompressFormat.PNG, 100, output)) atomicWrite(target, output.toByteArray())
    }

    private fun cachedPreview(name: String): Bitmap? {
        val target = File(previews, name).toPath()
        return try {
            if (Files.isDirectory(previews.toPath(), NOFOLLOW_LINKS) && Files.isRegularFile(target, NOFOLLOW_LINKS) &&
                Files.size(target) in 1..262144L) {
                Files.newInputStream(target, NOFOLLOW_LINKS).use { decode(it.readBytes(), 192) }
            } else null
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /** A different version of the same file has a new id. Never remember a connection failure. */
    fun rejectPreview(entry: TreeEntry) {
        rejected.put(entry.blobId, true)
    }

    /** A slow server must not hold up the local pass on another card. */
    suspend fun postPreview(
        post: PostMeta,
        read: (TreeEntry) -> ByteArray?,
        download: Boolean = false,
        whileCurrent: (() -> Unit) -> Unit,
    ): ImageBitmap? = withContext(Dispatchers.IO) {
        val queue = if (download) downloads else localImages
        queue.withLock {
            fun picture(entry: TreeEntry): ImageBitmap? {
                ensureActive()
                if (entry.mode != 0x81A4 || !objectName.matches(entry.blobId)) return null
                if (rejected.get(entry.blobId) == true) return null
                cachedPreview(entry.blobId)?.let { return it.asImageBitmap() }
                val bytes = read(entry) ?: return null
                ensureActive()
                val bitmap = decode(bytes, 192)
                if (bitmap == null) {
                    rejectPreview(entry)
                    return null
                }
                whileCurrent {
                    previews.mkdirs()
                    if (Files.isDirectory(previews.toPath(), NOFOLLOW_LINKS)) {
                        savePreview(File(previews, entry.blobId), bitmap)
                    }
                }
                return bitmap.asImageBitmap()
            }
            post.cover?.let(::picture)
                ?: post.thumbnail?.let { homePreview(it.photo()) }
                ?: post.images.firstNotNullOfOrNull(::picture)
        }
    }

    suspend fun thumbnail(photo: DraftPhoto, edge: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        files.read(photo)?.let { decode(it, edge)?.asImageBitmap() }
    }

    internal fun originalPreview(bytes: ByteArray): ImageBitmap? = decode(bytes, 512)?.asImageBitmap()

    private fun decode(bytes: ByteArray, edge: Int): Bitmap? =
        try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val largest = maxOf(info.size.width, info.size.height)
                if (largest > edge) decoder.setTargetSize(
                    (info.size.width * edge / largest).coerceAtLeast(1),
                    (info.size.height * edge / largest).coerceAtLeast(1),
                )
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
}
