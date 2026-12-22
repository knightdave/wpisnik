package pl.rycerz.wpisnik.ui.setup

import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.localTree
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.childDir
import pl.rycerz.wpisnik.data.destinations
import pl.rycerz.wpisnik.data.repoDir
import pl.rycerz.wpisnik.data.revalidate
import pl.rycerz.wpisnik.data.ChildRepository
import pl.rycerz.wpisnik.data.ConnectOutcome

/** Only the local tree supplies these paths. A repository row is not a request to connect. */
data class FolderRepositories(
    val roots: List<String> = emptyList(),
    val connected: List<ChildRepository> = emptyList(),
    val nested: List<String> = emptyList(),
    val stale: Set<String> = emptySet(),
    val directories: List<String> = emptyList(),
    val enabled: Boolean = false,
) {
    val unconnected = roots.filter { path -> connected.none { it.path == path } }

    fun blocked(path: String): String? =
        (nested + unconnected + stale).firstOrNull { path == it || path.startsWith("$it/") }

    data class BlockedFolder(val path: String, val root: String)

    fun required(profile: SiteProfile): BlockedFolder? = profile.destinations().firstNotNullOfOrNull { path ->
        blocked(path)?.let { root -> BlockedFolder(path, root) }
    }

    fun selected(profile: SiteProfile): List<ChildRepository> {
        val paths = profile.destinations()
        return connected.filter { child -> paths.any(child::contains) }
    }

    fun include(ready: ConnectOutcome.Ready): FolderRepositories {
        val child = checkNotNull(ready.child)
        return copy(
            connected = connected.filterNot { it.path == child.path } + child,
            nested = nested.filterNot(child::contains) + ready.links,
            directories = directories.filterNot(child::contains) + ready.mediaDirs,
            stale = stale - child.path,
        )
    }
}

/** Settings must still offer a fresh check when the old projection can no longer be loaded. */
internal fun SiteStore.folderRepositories(site: Site, scan: FolderScan): FolderRepositories {
    val nested = mutableListOf<String>()
    val stale = mutableSetOf<String>()
    val directories = mutableSetOf<String>()
    val roots = readGeneration(site) { dir ->
        val paths = if (site.children.isEmpty() && scan.links.isNotEmpty()) scan.links else {
            runCatching { Publishers.localTree(repoDir(dir), site.address, site.branch).entries }
                .getOrNull()?.filter { it.mode == 0xe000 }?.map { it.path }.orEmpty()
        }
        for (child in site.children) {
            directories.add(child.path)
            try {
                revalidate(site, child)
                val tree = Publishers.localTree(childDir(site, child), child.address, child.requestedBranch, child.pin)
                for (file in tree.entries) {
                    val path = child.path + "/" + file.path
                    if (file.mode == 0xe000) nested.add(path)
                    var folder = path.substringBeforeLast('/')
                    while (folder != child.path && directories.add(folder)) folder = folder.substringBeforeLast('/')
                }
            } catch (_: Exception) {
                stale.add(child.path)
            }
        }
        paths
    }
    return FolderRepositories(roots, site.children, nested, stale, directories.sorted(), childFolders)
}

/** Preserve a writer's edits to previously chosen folders. A photo selection never adds a post list. */
internal fun SiteProfile.withFolders(ready: ConnectOutcome.Ready, media: Boolean): SiteProfile {
    val child = checkNotNull(ready.child)
    val existing = folders.associateBy { it.path }
    val learned = ready.profile.folders.filter { child.contains(it.path) }.associateBy { it.path }
    val root = learned[child.path] ?: ready.profile.folders.first { it.path == ready.profile.defaultFolder }
        .copy(path = child.path, detected = false)
    val additions = (learned + (child.path to root)).values.map { folder ->
        val old = existing[folder.path]
        if (old?.detected == true) old
        else folder.copy(listed = old?.listed ?: (!media && folder.detected), permalink = old?.permalink)
    }
    return copy(folders = folders.filterNot { original -> additions.any { it.path == original.path } } + additions)
}
