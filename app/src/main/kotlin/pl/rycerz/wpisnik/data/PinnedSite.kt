package pl.rycerz.wpisnik.data

import java.io.File
import java.io.IOException
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.Submodule
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.git.localBlob
import pl.rycerz.wpisnik.core.git.localSubmodule
import pl.rycerz.wpisnik.core.git.localTip
import pl.rycerz.wpisnik.core.git.localTree
import pl.rycerz.wpisnik.core.site.SiteProfile

internal class ChildChanged : IOException("Check the selected repository")

internal fun SiteStore.childDir(site: Site, child: ChildRepository): File =
    repoDir(generationDir(site.copy(generation = child.generation)))

/** The caller holds the lease or a short generation read lock. No network or credential reads. */
internal fun SiteStore.mapping(site: Site, folder: String): Submodule {
    check(childFolders)
    val dir = repoDir(generationDir(site))
    Publishers.localTip(dir, site.address, site.branch, checkNotNull(site.branch ?: site.resolvedBranch))
    return Publishers.localSubmodule(dir, site.address, site.branch, folder)
        ?: throw ChildChanged()
}

internal fun SiteStore.revalidate(site: Site, child: ChildRepository, tip: String? = null): Submodule {
    return try {
        val selected = mapping(site, child.path)
        if (tip != null && tip != selected.parentTip || !child.matches(selected)) throw ChildChanged()
        selected
    } catch (_: IllegalArgumentException) {
        throw ChildChanged()
    }
}

internal class SiteTree(val branch: String, val commit: String, val entries: List<TreeEntry>)

/** Keep the virtual paths used in posts, images and reservations in one namespace. */
internal fun SiteStore.siteTree(site: Site): SiteTree {
    val parent = Publishers.localTree(repoDir(generationDir(site)), site.address, site.branch)
    val expected = site.branch ?: site.resolvedBranch
    if (expected != null && parent.branch != expected) throw PostChanged()
    if (site.children.isEmpty()) return SiteTree(parent.branch, parent.commit, parent.entries)
    // Connected links are directories in the writer's view. Keeping them as files blocks every child path.
    val roots = site.children.mapTo(hashSetOf()) { it.path }
    val entries = parent.entries.filterNotTo(mutableListOf()) { it.path in roots }
    for (child in site.children) {
        revalidate(site, child, parent.commit)
        val local = Publishers.localTree(childDir(site, child), child.address, child.requestedBranch, child.pin)
        if (local.branch != child.branch) throw ChildChanged()
        local.entries.mapTo(entries) { it.copy(path = "${child.path}/${it.path}") }
    }
    return SiteTree(parent.branch, parent.commit, entries.sortedBy { it.path })
}

internal fun SiteProfile.destinations(): List<String> =
    listOf(defaultFolder, media.folder) + folders.filter { it.listed }.map { it.path }

/** Collect the boundaries before locking the outbox. Only the final prepared paths tell us
 * where a placed photo or an older edit will write, independently of today's media rule. */
internal fun SiteStore.unconnectedLinks(site: Site): List<String>? = try {
    readGeneration(site) { generation ->
        val dir = repoDir(generation)
        if (site.children.isEmpty() && !File(dir, "config").exists()) return@readGeneration emptyList()
        val parent = Publishers.localTree(dir, site.address, site.branch)
        if (parent.branch != (site.branch ?: site.resolvedBranch)) throw PostChanged()
        val blocked = parent.entries.filter { it.mode == 0xe000 }.mapTo(linkedSetOf()) { it.path }
        for (child in site.children) {
            // A moved pin or a damaged child blocks its own paths. Other repositories remain usable.
            val local = try {
                revalidate(site, child, parent.commit)
                Publishers.localTree(childDir(site, child), child.address, child.requestedBranch, child.pin)
                    .takeIf { it.branch == child.branch }
            } catch (_: Exception) {
                null
            }
            if (local == null) blocked.add(child.path)
            else {
                blocked.remove(child.path)
                for (file in local.entries) if (file.mode == 0xe000) blocked.add("${child.path}/${file.path}")
            }
        }
        blocked.toList()
    }
} catch (_: Exception) {
    null
}

/** Only a known link can rule out a local draft. Publishing also needs a readable, current tree. */
internal fun SiteStore.canChoose(
    site: Site, paths: List<String> = site.profile.destinations(), savingDraft: Boolean = false,
): Boolean {
    val dir = repoDir(generationDir(site))
    if (site.children.isEmpty() && !File(dir, "config").exists()) return true
    return try {
        val parent = Publishers.localTree(dir, site.address, site.branch)
        val links = parent.entries.filter { it.mode == 0xe000 }.map { it.path }
        if (links.any { root ->
                paths.any { it == root || it.startsWith("$root/") } && site.children.none { it.path == root }
            }) return false
        for (child in site.children) {
            val owned = paths.filter(child::contains)
            if (owned.isEmpty()) continue
            if (!savingDraft) revalidate(site, child, parent.commit)
            val tree = Publishers.localTree(childDir(site, child), child.address, child.requestedBranch, child.pin)
            if (tree.branch != child.branch) return savingDraft
            if (tree.entries.any { file ->
                    file.mode == 0xe000 && owned.any { path ->
                        val nested = child.path + "/" + file.path
                        path == nested || path.startsWith("$nested/")
                    }
                }) return false
        }
        true
    } catch (_: Exception) {
        savingDraft
    }
}

internal fun SiteStore.childBlob(site: Site, child: ChildRepository, entry: TreeEntry, limit: Int): ByteArray? {
    require(entry.path.startsWith(child.path + "/"))
    return Publishers.localBlob(childDir(site, child), child.address, child.requestedBranch,
        entry.copy(path = entry.path.removePrefix(child.path + "/")), limit)
}

/** Used only for reads while the parent publisher owns the lease. A sync invalidates this snapshot. */
internal class PinnedSite(
    private val store: SiteStore,
    private val site: Site,
    private val parent: Publisher,
) : Publisher by parent {
    private var snapshot: SiteTree? = null
    private var byPath: Map<String, TreeEntry> = emptyMap()

    private fun view(): SiteTree {
        val tip = parent.syncedTip() ?: throw ChildChanged()
        snapshot?.takeIf { it.commit == tip }?.let { return it }
        val tree = store.siteTree(site)
        if (tree.commit != tip) throw ChildChanged()
        byPath = tree.entries.associateBy { it.path }
        snapshot = tree
        return tree
    }

    override fun list(prefix: String) = view().entries.filter { it.path.startsWith(prefix) }

    override fun read(path: String): ByteArray? {
        val child = site.childFor(path) ?: return parent.read(path)
        view()
        val entry = byPath[path] ?: return null
        if (entry.mode != 0x81a4 && entry.mode != 0x81ed) return null
        return store.childBlob(site, child, entry, 1 shl 20) ?: throw GitError.NotLocal(path)
    }
}
