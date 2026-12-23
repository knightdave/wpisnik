package pl.rycerz.wpisnik.outbox

import java.io.IOException
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.photos.ImportedPhoto
import pl.rycerz.wpisnik.photos.PhotoImport

internal data class CopyPhoto(
    val path: String,
    val description: String,
    val original: TreeEntry? = null,
    val added: DraftPhoto? = null,
    val inline: Boolean = false,
    val size: Int = 0,
    val include: Boolean = false,
) {
    val available get() = size > 0
}

internal data class CopyContent(val post: SavedPost, val photos: List<CopyPhoto>, val missingBase: Boolean)

/** Use the same limits as new posts. A file that does not fit leaves space for later small ones. */
internal class CopyCapacity {
    private var remaining = DraftPhotos.MAX_TOTAL
    private var slots = PostPhotos.LIMIT

    fun take(size: Int): Boolean {
        if (slots == 0 || size !in 1..remaining) return false
        remaining -= size
        slots--
        return true
    }
}

/** A local reader, independent of the publisher. Read one photo at a time and never hold
 * the queue lock across a cache read or a decode. Only explicit confirmation creates a draft. */
internal class SavedCopies(
    private val outbox: Outbox,
    private val sites: SiteStore,
    private val actions: OutboxActions,
    private val cache: (Destination, TreeEntry) -> ByteArray?,
    private val convert: suspend (ByteArray) -> ImportedPhoto? = { bytes -> PhotoImport.read { bytes.inputStream() } },
) {
    suspend fun read(post: SavedPost): CopyContent {
        val editing = post.editing
        val base = editing?.let { outbox.revisions.open(it.revision)?.takeIf(it::matches) }
        val photos = buildList {
            if (editing != null && base != null) {
                val originals = base.images.associateBy { it.path }
                val attached = mutableSetOf<String>()
                for (slot in editing.strip) {
                    val path = base.post.photos[slot.original].path
                    add(CopyPhoto(path, slot.description, originals[path]))
                    attached.add(path)
                }
                // A deletion keeps the saved words too, including any moved photo lines.
                for (path in PostPhotos.localImages(editing.original.path, base.profile.media, post.draft)) {
                    if (path in attached) continue
                    add(CopyPhoto(path, "", originals[path], inline = true))
                }
            }
            for (photo in post.draft.photos) {
                val path = post.fileFor(photo)?.path ?: photo.placement?.name ?: "${photo.sha256}.${photo.extension}"
                add(CopyPhoto(path, photo.description, added = photo))
            }
            // Without the source we cannot distinguish the strip from inline links.
            // Keep the writer's attachments ahead of these recovered originals.
            if (editing != null && base == null) {
                for (entry in post.change?.let { it.retained + it.copied + it.removals }.orEmpty()) {
                    add(CopyPhoto(entry.path, "", entry))
                }
            }
        }
        // A post can link many more pictures than a new draft can carry. Keep them all
        // locally. Give the strip and the writer's imports first choice of space in a draft.
        val capacity = CopyCapacity()
        val checked = photos.sortedBy { it.inline }.map { photo ->
            val data = bytes(post, photo)
            val size = when {
                data == null -> 0
                photo.added != null -> data.size
                else -> convert(data)?.bytes?.size ?: 0
            }
            photo.copy(size = size, include = capacity.take(size))
        }
        return CopyContent(post, checked, editing != null && base == null)
    }

    private fun SavedPost.fileFor(photo: DraftPhoto) = files.firstOrNull { it.photo?.sha256 == photo.sha256 }

    private fun bytes(post: SavedPost, photo: CopyPhoto): ByteArray? {
        photo.added?.let { added ->
            return outbox.photos.read(added) ?: post.fileFor(added)?.let {
                outbox.localPhoto(post.id, it.blob, added.sha256)
            }
        }
        val entry = photo.original ?: return null
        outbox.localPhoto(post.id, entry.blobId)?.let { return it }
        if (post.savedAt != null) return null
        return try {
            cache(post.destination, entry)?.takeIf { it.size in 1..PhotoImport.MAX_PHOTO && Publishers.blobId(it) == entry.blobId }
        } catch (_: IllegalStateException) {
            // The local repository may be missing or unfinished.
            null
        } catch (_: IllegalArgumentException) {
            // The cached object may be too large for a photo.
            null
        } catch (_: GitError) {
            null
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    suspend fun keep(shown: CopyContent): Boolean {
        val post = shown.post
        if (!post.canKeep || outbox.posts.value[post.id] != post) return false
        val current = read(post)
        if (!shown.missingBase && current.missingBase) return false
        val blobs = linkedSetOf<String>()
        for ((index, photo) in current.photos.withIndex()) {
            if (!photo.available) {
                if (shown.photos.getOrNull(index)?.available == true) return false
                continue
            }
            val entry = photo.original ?: continue
            if (!blobs.add(entry.blobId)) continue
            val data = bytes(post, photo) ?: return false
            if (!outbox.retainImage(post, entry, data)) return false
        }
        // A reattached photo can supply an original path too. Its queued file
        // already keeps these bytes alive, even when the change omits that path.
        for (file in post.files) blobs.remove(file.blob)
        return actions.keepCopy(post, blobs.toList())
    }

    suspend fun start(shown: CopyContent, site: Site, folder: String): String? {
        val post = shown.post
        if (post.savedAt == null || outbox.posts.value[post.id] != post || sites.load() != site ||
            site.profile.folders.none { it.path == folder } || read(post) != shown) return null
        val included = shown.photos.filter { it.include }
        if (!actions.canDraftIn(site, folder, included.isNotEmpty())) return null
        val sameSite = site.repository == post.destination.address && (site.branch ?: site.resolvedBranch) == post.destination.branch
        val photos = included.map { photo ->
            val data = bytes(post, photo) ?: return null
            val added = photo.added
            val stored = if (added == null) outbox.photos.save(convert(data) ?: return null) ?: return null
                else outbox.photos.restore(added, data) ?: return null
            // Preserve the text verbatim. Never apply the old site's upload rule to a new site.
            val placement = added?.placement?.takeIf { sameSite && it.rule == site.profile.media }
            stored.copy(description = photo.description, placement = placement)
        }
        if (sites.load() != site) return null
        return actions.saveDraft(null, post.draft.copy(folder = folder, photos = photos, awaitingSetup = false))
    }
}
