package pl.rycerz.wpisnik.outbox

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.OpenedPost
import pl.rycerz.wpisnik.core.site.SiteProfile

internal class Revision(
    val destination: Destination,
    val profile: SiteProfile,
    val post: OpenedPost,
    val images: List<TreeEntry>,
)

/** Immutable opened files, outside the Git cache. A draft can name a base without copying the post on every keystroke. */
internal class RevisionStore(private val dir: Path, private val files: OutboxFiles) {
    @Serializable
    private data class Snapshot(
        val version: Int,
        val destination: Destination,
        val profile: SiteProfile,
        val entry: TreeEntry,
        val original: String,
        val images: List<TreeEntry>,
    )

    private inline fun <T> safely(block: () -> T): T? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** Persist only the identities of local images from this exact tree. Never follow a link or fetch an image. */
    @Synchronized
    fun capture(destination: Destination, profile: SiteProfile, entry: TreeEntry, bytes: ByteArray,
        tree: List<TreeEntry>): String? = safely {
        require(destination.address.isNotBlank() && destination.branch.isNotBlank())
        require(bytes.size <= MAX_BASE_BYTES && tree.singleOrNull { it.path == entry.path } == entry)
        val opened = OpenedPost.open(profile, entry, bytes)
        val images = tree.filter { it.path in opened.references && it.regular() }.sortedBy { it.path }
        require(images.distinctBy { it.path }.size == images.size)
        val snapshot = Snapshot(1, destination, profile, entry, bytes.decodeToString(throwOnInvalidSequence = true), images)
        val encoded = Json.encodeToString(snapshot).encodeToByteArray(throwOnInvalidSequence = true)
        require(encoded.size <= MAX_BASE_BYTES)
        val id = digest(encoded)
        if (Files.notExists(dir, NOFOLLOW_LINKS)) Files.createDirectory(dir)
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return null
        val path = dir.resolve(id)
        // The freshly verified bytes determine the name. A damaged regular copy may be
        // replaced atomically, but a directory, link or inaccessible path must stay untouched.
        val missing = Files.notExists(path, NOFOLLOW_LINKS)
        if (!missing && !Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        if (missing || open(id) == null) {
            if (!files.write(path.toFile(), encoded) || open(id) == null) return null
        }
        if (!files.sync(dir.toFile())) return null
        id
    }

    fun open(id: String): Revision? = safely {
        if (!validId(id) || !Files.isDirectory(dir, NOFOLLOW_LINKS)) return null
        val path = dir.resolve(id)
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        val bytes = Files.newByteChannel(path, READ, NOFOLLOW_LINKS).use { channel ->
            val length = channel.size()
            if (length !in 1..MAX_BASE_BYTES.toLong()) return null
            val buffer = ByteBuffer.allocate(length.toInt())
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0) return null
            if (channel.read(ByteBuffer.allocate(1)) != -1) return null
            buffer.array()
        }
        if (digest(bytes) != id) return null
        val saved = Json.decodeFromString<Snapshot>(bytes.decodeToString(throwOnInvalidSequence = true))
        require(saved.version == 1 && saved.destination.address.isNotBlank() && saved.destination.branch.isNotBlank())
        val post = OpenedPost.open(saved.profile, saved.entry, saved.original.encodeToByteArray(throwOnInvalidSequence = true))
        require(saved.images.all { it.path in post.references && it.regular() })
        require(saved.images.distinctBy { it.path }.size == saved.images.size)
        Revision(saved.destination, saved.profile, post, saved.images)
    }

    /** Only the first complete inventory can prove that no draft, queue entry or live editor owns a base. */
    fun prune(keep: Set<String>) {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return
        val entries = safely { files.list(dir) } ?: return
        for (path in entries) {
            val name = path.fileName.toString()
            if (name !in keep && validId(name.removeSuffix(".tmp")) && Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                files.delete(path)
            }
        }
    }

    private fun TreeEntry.regular() = mode in listOf(0x81a4, 0x81ed) && objectId.matches(blobId)

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    companion object {
        // Allow for JSON escaping and the profile around a source that fits the one MiB draft limit.
        private const val MAX_BASE_BYTES = 8 shl 20
        private val hash = Regex("[0-9a-f]{64}")
        private val objectId = Regex("[0-9a-f]{40}")
        fun validId(id: String) = hash.matches(id)
    }
}
