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
    val entries = parent.entries.toMutableList()
    for (child in site.children) {
        revalidate(site, child, parent.commit)
        val local = Publishers.localTree(childDir(site, child), child.address, child.requestedBranch, child.pin)
        if (local.branch != child.branch) throw ChildChanged()
        local.entries.mapTo(entries) { it.copy(path = "${child.path}/${it.path}") }
    }
    return SiteTree(parent.branch, parent.commit, entries.sortedBy { it.path })
}

internal fun SiteStore.checkedFolders(site: Site): Boolean {
    val profile = site.profile
    val paths = profile.folders.filter { it.listed }.map { it.path } + profile.media.folder + profile.defaultFolder
    return permitsPaths(site, paths)
}

/** The local tree is authoritative even for a hand-entered media path or an undetected preset. */
private fun SiteStore.permitsPaths(site: Site, paths: List<String>): Boolean {
    val links = siteTree(site).entries.filter { it.mode == 0xe000 }
    return links.none { link ->
        paths.any { it == link.path || it.startsWith(link.path + "/") } && site.children.none { it.path == link.path }
    }
}

internal fun SiteStore.canChoose(site: Site, paths: List<String>? = null): Boolean {
    if (site.children.isEmpty() && !File(repoDir(generationDir(site)), "config").exists()) return true
    return try {
        if (paths == null) checkedFolders(site) else permitsPaths(site, paths)
    } catch (_: Exception) {
        false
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
