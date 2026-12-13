package pl.rycerz.wpisnik.data

import java.io.File
import java.io.IOException
import java.nio.file.Files
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.HostKeyTrust
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteSpec
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.git.localBlob
import pl.rycerz.wpisnik.core.git.localTree
import pl.rycerz.wpisnik.outbox.Destination
import pl.rycerz.wpisnik.outbox.Outbox
import pl.rycerz.wpisnik.outbox.Revision
import pl.rycerz.wpisnik.photos.PhotoImport

internal class PostChanged : IOException()

/** Blocking reads for the editor. The site lease stays available to sync and publish. */
internal class PostReader(
    private val sites: SiteStore,
    private val outbox: Outbox,
    private val trust: HostKeyTrust,
    private val cache: File,
    private val auth: () -> Auth,
) {
    private fun tree(site: Site) = sites.readGeneration(site) {
        Publishers.localTree(repoDir(it), site.address, site.branch).also { tree ->
            val branch = site.branch ?: site.resolvedBranch
            if (branch != null && branch != tree.branch) throw PostChanged()
        }
    }

    fun current(site: Site): Map<String, TreeEntry> = tree(site).entries.associateBy { it.path }

    fun open(site: Site, path: String, blobId: String): String {
        val tree = tree(site)
        val entry = tree.entries.singleOrNull { it.path == path && it.blobId == blobId } ?: throw PostChanged()
        if (entry.mode != 0x81a4 && entry.mode != 0x81ed) throw PostChanged()
        val bytes = read(site, entry, 1 shl 20) ?: throw IOException("Post unavailable")
        return outbox.revisions.capture(Destination(site.address, tree.branch), site.profile, entry, bytes, tree.entries)
            ?: throw IOException("Could not save the opened post")
    }

    fun photo(site: Site, revision: Revision, path: String): ByteArray? {
        val destination = revision.destination
        if (destination.address != site.address || destination.branch != (site.branch ?: site.resolvedBranch)) return null
        val image = revision.images.singleOrNull { it.path == path } ?: return null
        return image(site, image)
    }

    fun image(site: Site, entry: TreeEntry): ByteArray? =
        if (entry.mode == 0x81a4) read(site, entry, PhotoImport.MAX_PHOTO) else null

    private fun read(site: Site, entry: TreeEntry, limit: Int): ByteArray? {
        val bytes = sites.readGeneration(site) {
            Publishers.localBlob(repoDir(it), site.address, site.branch, entry, limit)
        }
        if (bytes != null) return bytes
        // The temporary bare repository has no references to advertise and cannot change the
        // sender's cache. Recheck the generation after waiting for the server.
        val remote = RemoteSpec(site.address, site.branch, auth())
        val temp = Files.createTempDirectory(cache.toPath(), "object-").toFile()
        return try {
            val result = Publishers.open(temp, remote, trust).use { it.fetchBlob(entry, limit) }
            sites.readGeneration(site) { result }
        } finally {
            temp.deleteRecursively()
        }
    }
}
