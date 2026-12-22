package pl.rycerz.wpisnik.data

import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.GitTransfer
import pl.rycerz.wpisnik.core.git.HostKeyTrust
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteSpec
import pl.rycerz.wpisnik.core.git.SyncResult
import pl.rycerz.wpisnik.outbox.Outbox
import java.io.File

internal typealias RebuildWork = (transfer: GitTransfer) -> Unit

/** A successful filtered sync can offer an idle repository for replacement. No periodic job. */
internal class CacheRebuild(
    private val sites: SiteStore,
    private val outbox: Outbox,
    private val trust: HostKeyTrust,
    private val access: (Site) -> Auth,
    private val size: CacheSize = CacheSize(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Called with the sync lease held. Run the returned work only after closing the publisher. */
    fun prepare(
        site: Site, result: SyncResult, cache: PostCache, installed: (Site) -> Unit,
    ): RebuildWork? {
        // A parent-only rebuild cannot recreate a pinned child projection.
        if (!result.filtered || site.children.isNotEmpty()) return null
        val branch = site.branch ?: site.resolvedBranch ?: return null
        val queue = outbox.emptyRevision() ?: return null
        val version = sites.revision
        val old = sites.generationDir(site)
        try {
            if (!size.claim(old, site.rebuiltBytes, now()) || sites.savedTip(site) != result.tip) return null
        } catch (_: Exception) {
            return null
        }
        return work@{ transfer ->
            try {
                fun stale() = sites.revision != version || outbox.emptyRevision() != queue
                if (transfer.cancelled || stale()) return@work
                val fresh = sites.newGeneration()
                try {
                    val replacement = fetch(site, fresh, branch, result, cache, transfer, ::stale) ?: return@work
                    val bytes = size.measure(fresh)
                    sites.adoptRebuild(site, version, result.tip, fresh, bytes, commit = { write ->
                        outbox.whileEmpty(queue) { !transfer.cancelled && write() }
                    }) { next ->
                        cache.adopt(replacement, next.generation)
                        installed(next)
                    }
                } finally {
                    sites.discardGeneration(fresh.name)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Exception) {
                // A failed maintenance attempt must not turn a successful refresh into a connection error.
            }
        }
    }

    private fun fetch(
        site: Site, fresh: File, branch: String, result: SyncResult,
        cache: PostCache, transfer: GitTransfer, stale: () -> Boolean,
    ): PostCache? {
        val auth = access(site)
        try {
            val remote = RemoteSpec(site.address, site.branch, auth)
            Publishers.open(repoDir(fresh), remote, trust).use { publisher ->
                val fetched = publisher.sync(transfer, branch, allowFullTip = false) {
                    if (stale()) transfer.cancel()
                }
                if (fetched != result || transfer.cancelled) return null
                val file = File(fresh, "post-cache.json")
                val replacement = cache.reproject(file, publisher, site.profile)
                return replacement.takeIf { file.isFile }
            }
        } finally {
            auth.erase()
        }
    }
}
