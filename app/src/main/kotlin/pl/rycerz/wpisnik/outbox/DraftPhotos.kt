package pl.rycerz.wpisnik.outbox

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.photos.ImportedPhoto
import pl.rycerz.wpisnik.photos.PhotoImport

/** Immutable processed files, outside the Git cache and independent of a queued post's lifetime. */
internal class DraftPhotos(private val dir: Path, private val files: OutboxFiles) {
    companion object {
        const val MAX_TOTAL = 32 shl 20
        private val hash = Regex("[0-9a-f]{64}")
        fun valid(photo: DraftPhoto) = hash.matches(photo.sha256) &&
            (photo.extension == "webp" || photo.extension == "gif")
    }

    private inline fun <T> onDisk(block: () -> T): T? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    fun save(input: ImportedPhoto): DraftPhoto? = save(input, repair = false)

    fun restore(photo: DraftPhoto, bytes: ByteArray): DraftPhoto? {
        val input = ImportedPhoto(bytes, photo.extension)
        if (input.sha256 != photo.sha256) return null
        return save(input, repair = true)
    }

    @Synchronized
    private fun save(input: ImportedPhoto, repair: Boolean): DraftPhoto? = onDisk {
        val photo = DraftPhoto(input.sha256, input.extension)
        if (!valid(photo) || input.bytes.size !in 1..PhotoImport.MAX_PHOTO) return null
        if (Files.notExists(dir, NOFOLLOW_LINKS)) Files.createDirectory(dir)
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return null
        val path = dir.resolve(input.sha256)
        // A verified copy in a queued payload can repair a damaged regular file.
        val absent = Files.notExists(path, NOFOLLOW_LINKS)
        if (absent || read(photo) == null) {
            if (!absent && (!repair || !Files.isRegularFile(path, NOFOLLOW_LINKS))) return null
            if (digest(input.bytes) != photo.sha256 || !files.write(path.toFile(), input.bytes)) return null
        }
        if (!files.sync(dir.toFile())) return null
        photo
    }

    // Only stat the immutable files on draft autosave. Read and verify bytes at use, including Send.
    fun fits(photos: List<DraftPhoto>, acknowledged: List<DraftPhoto> = emptyList()): Boolean {
        if (photos.size > PostPhotos.LIMIT) return false
        val saved = acknowledged.map { it.sha256 to it.extension }.toMutableList()
        var total = 0
        for (photo in photos) {
            if (!valid(photo)) return false
            val bytes = size(dir.resolve(photo.sha256))
            if (bytes == null) {
                // Autosave can preserve an existing missing reference alongside a restored, readable photo.
                // Send, import and new drafts have no such allowance.
                if (!saved.remove(photo.sha256 to photo.extension)) return false
                continue
            }
            total += bytes
            if (total > MAX_TOTAL) return false
        }
        return true
    }

    private fun size(path: Path): Int? = onDisk {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS) || !Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        Files.size(path).takeIf { it in 1..PhotoImport.MAX_PHOTO.toLong() }?.toInt()
    }

    fun read(photo: DraftPhoto): ByteArray? = onDisk {
        if (!valid(photo)) return null
        val path = dir.resolve(photo.sha256)
        val buffer = ByteBuffer.allocate(size(path) ?: return null)
        Files.newByteChannel(path, READ, NOFOLLOW_LINKS).use { channel ->
            while (buffer.hasRemaining()) if (channel.read(buffer) <= 0) return null
            if (channel.size() != buffer.capacity().toLong()) return null
        }
        buffer.array().takeIf { digest(it) == photo.sha256 }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    /** Called only by the initial inventory, before a picker, Undo or a failed autosave can own a reference. */
    fun prune(keep: Set<String>) {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return
        val entries = onDisk { files.list(dir) } ?: return
        for (entry in entries) {
            val name = entry.fileName.toString()
            if (hash.matches(name.removeSuffix(".tmp")) && name !in keep && Files.isRegularFile(entry, NOFOLLOW_LINKS)) {
                files.delete(entry)
            }
        }
    }
}
