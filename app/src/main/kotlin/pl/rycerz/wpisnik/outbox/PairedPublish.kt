package pl.rycerz.wpisnik.outbox

import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.ChildDestination
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.GitTransfer
import pl.rycerz.wpisnik.core.git.GitlinkUpdate
import pl.rycerz.wpisnik.core.git.HostKeyTrust
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.MissingRemoteBranch
import pl.rycerz.wpisnik.core.git.PhotoWrite
import pl.rycerz.wpisnik.core.git.Preparation
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.REGULAR_FILE
import pl.rycerz.wpisnik.core.git.RemoteSpec
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.git.localTree
import pl.rycerz.wpisnik.core.git.planPhotos
import pl.rycerz.wpisnik.data.ChildRepository
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.childDir
import pl.rycerz.wpisnik.data.childFor
import pl.rycerz.wpisnik.data.erase
import pl.rycerz.wpisnik.data.syncSaved
import java.io.File

internal class PairStopped(val reason: Attention, val causeOfHold: FolderProblem.Cause = FolderProblem.Cause.Files) : Exception()
internal class ParentMoved(val rejected: RepositoryStep? = null) : Exception()

/** Keep the parent lease for the entire operation. Never hold the queue lock during a Git call.
 * The public site changes only when the parent commit exposes every folder at once. */
internal class PairedPublish(
    private val sites: SiteStore,
    private val site: Site,
    private val parent: Publisher,
    private val trust: HostKeyTrust,
    private val open: (File, RemoteSpec, HostKeyTrust) -> Publisher,
    private val beforeCall: (String) -> Unit,
    private val persist: (Attempt) -> Claim,
    private val sitePushed: (Snapshot) -> Unit,
    private val upload: (ChildRepository?, Publisher, Snapshot, Item) -> Boolean,
) {
    var affected: ChildRepository? = null
        private set
    var pushing = false
        private set

    private class Folder(val child: ChildRepository, val destination: ChildDestination, val publisher: Publisher,
        val tip: String, val entries: List<TreeEntry>)

    private fun checkNetwork(child: ChildRepository?) {
        affected = child
        beforeCall(child?.address ?: site.address)
    }

    private fun stop(cause: FolderProblem.Cause = FolderProblem.Cause.Version): Nothing =
        throw PairStopped(Attention.OtherDestination, cause)

    private fun Publisher.refresh(child: ChildRepository): String {
        checkNetwork(child)
        val tip = sync(GitTransfer(), child.branch, child.fullTip) {}.tip
        if (syncedBranch() != child.branch) stop()
        return tip
    }

    /** Resolve each mapping on this parent before getting any access for that folder. */
    fun publish(claim: Claim, base: Snapshot, rejected: RepositoryStep?, read: (Snapshot) -> Item?): Site? {
        // Release the site even if the folder is now unreachable. Remember the move through
        // restarts so returning to the old base cannot make an uncertain push safe to repeat.
        val mark = claim.attempt
        val old = mark?.pair
        val current = if (old != null && old.reservesSite && old.parent?.base != base.tip && old.parent != rejected)
            persist(claim.bindPair(mark.base, old.copy(siteMoved = true)))
        else claim
        if (targetsFor(site.children, claim.path, claim.files, claim.change) != claim.targets)
            stop(FolderProblem.Cause.Destination)
        checkNetwork(null)
        val modules = claim.targets.mapIndexed { i, target ->
            val child = site.children.single { it.path == target.root }
            val module = parent.submodule(base.tip, child.path) ?: stop(FolderProblem.Cause.Destination)
            val step = claim.attempt?.pair?.folders?.get(i)
            if (!child.sameRepository(module)) stop(FolderProblem.Cause.Destination)
            if (step == null && module.pin != child.pin) stop(FolderProblem.Cause.Destination)
            if (step != null && module.pin != step.base && module.pin != step.result) stop()
            child to module
        }
        val folders = mutableListOf<Folder>()
        fun connect(index: Int): Site? {
            if (index == modules.size) return finish(current, base, folders, read)
            val (child, module) = modules[index]
            checkNetwork(child)
            val auth = sites.childAuth(site, child)
            try {
                val remote = RemoteSpec(child.address, child.requestedBranch, auth)
                return open(sites.childDir(site, child), remote, child.trust(trust)).use { git ->
                    val access = try {
                        git.check()
                    } catch (error: GitError.Unexpected) {
                        if (error.cause is MissingRemoteBranch) stop(FolderProblem.Cause.MissingBranch)
                        throw error
                    }
                    if (!access.canPush) throw PairStopped(Attention.ReadOnly)
                    val destination = module.bind(module.destination(child.address), access, child.branch)
                    val tip = git.refresh(child)
                    git.cachePin(destination, GitTransfer())
                    val entries = Publishers.localTree(sites.childDir(site, child), child.address, child.requestedBranch,
                        module.pin).entries
                    folders += Folder(child, destination, git, tip, entries)
                    connect(index + 1)
                }
            } finally {
                auth.erase()
            }
        }
        return connect(0)
    }

    private fun finish(initial: Claim, base: Snapshot, folders: List<Folder>,
        read: (Snapshot) -> Item?): Site? {
        val old = initial.attempt?.pair
        val author = old?.author ?: checkNotNull(site.author)
        val tree = base.tree.toMutableMap()
        for (folder in folders) {
            tree.remove(folder.child.path)
            for (file in folder.entries) {
                val entry = file.copy(path = "${folder.child.path}/${file.path}")
                tree[entry.path] = entry
            }
        }
        checkNetwork(null)
        val snapshot = Snapshot(base.tip, tree)
        if (old != null) {
            val pins = folders.map { it.destination.module.pin }
            if (pins == old.folders.map { it.result } && snapshot.holds(initial, old.blobs))
                return adopt(folders, pins)
            if (pins != old.folders.map { it.base }) stop(FolderProblem.Cause.Files)
            // A reused photo leaves the same pin whether or not the post was published. After a
            // lost reply a newer site may have removed it. Only a definite refusal permits a rebase.
            if (old.siteMoved) stop(FolderProblem.Cause.Files)
        }
        for ((i, folder) in folders.withIndex()) {
            affected = folder.child
            val step = old?.folders?.get(i)
            if (folder.tip != folder.destination.module.pin &&
                (step == null || i > old.confirmed || folder.tip != step.result)) stop()
            if (old != null && i < old.confirmed && folder.tip != step?.result) stop()
        }

        affected = null
        val pending = read(snapshot) ?: return null
        var claim = pending.claim
        if (targetsFor(site.children, claim.path, claim.files, claim.change) != claim.targets)
            stop(FolderProblem.Cause.Destination)
        val paths = buildSet {
            add(claim.path)
            claim.files.forEach { add(it.path) }
            claim.change?.retained?.forEach { add(it.path) }
            addAll(claim.change?.required.orEmpty())
        }
        // A nested link is never a directory we can write through.
        for (entry in tree.values) if (entry.isLink && folders.none { it.child.path == entry.path } &&
            paths.any { it == entry.path || it.startsWith(entry.path + "/") }) stop(FolderProblem.Cause.Files)

        val rule = claim.draftRule
        if (rule != null && site.profile.folders.none { it.path == claim.layout.folder && it.draft == rule })
            throw PairStopped(Attention.DraftRuleChanged)
        snapshot.conflict(claim, emptySet())?.let { throw PairStopped(it) }
        if (!snapshot.canReplay(claim)) throw PairStopped(snapshot.stale(claim.path))

        val item = planPhotos(pending, base, folders) ?: return null
        if (old != null && old.blobs != item.outputs) stop()
        val mark = claim.attemptOn(claim.attempt?.base ?: base.tip)
        val change = item.change(snapshot, hashMapOf(), mark)
        for (path in change.writes.keys) {
            if (change.expect[path] != null || path !in tree) continue
            if (claim.change == null && old == null && path != claim.path)
                throw PairStopped(Attention.Stale(path, tree.getValue(path).blobId, photo = true))
            throw PairStopped(snapshot.stale(path))
        }
        val plans = folders.mapIndexed { i, folder ->
            checkNetwork(folder.child)
            if (folder.tip != folder.destination.module.pin) return@mapIndexed null
            val part = change.ownedBy(folder.child, folder.tip)
            if (part.writes.isEmpty() && part.deletes.isEmpty()) return@mapIndexed null
            val plan = folder.publisher.prepareOne(part, author)
            if (old != null && old.folders[i] != plan.step()) stop()
            plan
        }
        val steps = folders.mapIndexed { i, folder ->
            plans[i]?.step() ?: RepositoryStep(folder.destination.module.pin, folder.tip)
        }
        if (old != null && old.folders != steps) stop()
        var receipt = old ?: PairReceipt(author.name, author.email, item.outputs, steps)
        fun save(next: PairReceipt) {
            claim = persist(claim.bindPair(mark.base, next))
            receipt = next
        }
        if (old == null) save(receipt)

        val updates = mutableListOf<GitlinkUpdate>()
        for ((i, folder) in folders.withIndex()) {
            val step = steps[i]
            val plan = plans[i]
            if (plan != null) {
                verify(base, folders, steps, i)
                checkNetwork(folder.child)
                try {
                    push(plan)
                } catch (failure: Exception) {
                    if (folder.publisher.refusesWritesAfter(failure)) throw PairStopped(Attention.ReadOnly)
                    throw failure
                }
            }
            if (step.changed) {
                if (folder.publisher.refresh(folder.child) != step.result) stop()
                updates += folder.publisher.confirmGitlink(folder.destination, step.result)
            }
            if (receipt.confirmed <= i) save(receipt.copy(confirmed = i + 1))
        }

        verify(base, folders, steps, folders.size)
        val update = change.ownedBy(null, base.tip).copy(gitlinks = updates)
        if (update.writes.isEmpty() && update.deletes.isEmpty() && updates.isEmpty()) stop()
        val plan = parent.prepareOne(update, author)
        val expected = plan.step()
        if (receipt.parent?.base == base.tip && receipt.parent != expected) stop()
        save(receipt.copy(parent = expected))
        checkNetwork(null)
        try {
            push(plan)
        } catch (failure: Exception) {
            if (failure.isCancellation()) throw failure
            // A transport failure can also mean the server applied the commit and lost the reply.
            // Observe every branch again before deciding whether a new parent can be prepared.
            checkNetwork(null)
            val fresh = parent.syncSaved().tip
            for (folder in folders) folder.publisher.refresh(folder.child)
            checkNetwork(null)
            if (fresh == base.tip || failure is ParentMoved) throw failure
            throw ParentMoved()
        }
        // Only a successful push by this call excludes other prepared pushes from the same
        // base. Finding an existing result during recovery gives no such proof.
        sitePushed(base)
        // Verify the visible tree independently of the server's acknowledgement.
        val tip = parent.syncedTip() ?: stop()
        val visible = parent.list().associateByTo(linkedMapOf()) { it.path }
        for ((i, folder) in folders.withIndex()) {
            val child = folder.child
            val module = parent.submodule(tip, child.path) ?: stop()
            if (!child.sameRepository(module) || module.pin != steps[i].result) stop()
            for (entry in folder.publisher.list()) {
                val path = "${child.path}/${entry.path}"
                visible[path] = entry.copy(path = path)
            }
        }
        if (!Snapshot(tip, visible).holds(claim, receipt.blobs)) stop()
        return adopt(folders, steps.map { it.result })
    }

    private fun adopt(folders: List<Folder>, pins: List<String>): Site {
        val next = folders.mapIndexed { i, folder -> folder.child.copy(pin = pins[i], tip = folder.publisher.syncedTip()!!) }
        return sites.advancePins(site, next) ?: throw StoreFailed()
    }

    private fun verify(base: Snapshot, folders: List<Folder>, steps: List<RepositoryStep>, count: Int) {
        for ((i, folder) in folders.withIndex()) {
            val expected = if (i < count) steps[i].result else steps[i].base
            if (folder.publisher.refresh(folder.child) != expected) stop()
        }
        checkNetwork(null)
        if (parent.syncSaved().tip != base.tip) throw ParentMoved()
    }

    private fun Publisher.prepareOne(change: Change, author: Identity): Preparation.Ready {
        val plan = prepare(listOf(change), author) as? Preparation.Ready ?: stop()
        val commit = plan.commits.single()
        if (commit.parent != change.expectedTip || commit.message != change.message ||
            commit.time != change.time || commit.author != author) stop()
        for ((path, bytes) in change.writes) {
            val entry = TreeEntry(path, Publishers.blobId(bytes), change.writeModes[path] ?: REGULAR_FILE)
            if (entry !in commit.writes) stop()
        }
        if (commit.deletes.toSet() != change.deletes || commit.writes.size != change.writes.size + change.gitlinks.size) stop()
        return plan
    }

    private fun Preparation.Ready.step() = commits.single().let { RepositoryStep(it.parent, it.id) }

    private fun push(plan: Preparation.Ready) {
        pushing = true
        when (val result = plan.push()) {
            is PublishResult.Moved -> if (affected == null) throw ParentMoved(plan.step()) else stop()
            is PublishResult.Stale -> stop()
            is PublishResult.Done -> if (result.commits != listOf(plan.step().result) || result.tip != plan.step().result) stop()
        }
        pushing = false
    }

    private fun Change.ownedBy(child: ChildRepository?, tip: String): Change {
        fun owns(path: String) = site.childFor(path) == child
        fun local(path: String) = if (child == null) path else path.removePrefix(child.path + "/")
        fun <V> Map<String, V>.part() = filterKeys(::owns).mapKeys { local(it.key) }
        fun Set<String>.part() = filter(::owns).mapTo(linkedSetOf(), ::local)
        return copy(writes = writes.part(), deletes = deletes.part(), expect = expect.part(),
            requireRegular = requireRegular.part(), expectedModes = expectedModes.part(), writeModes = writeModes.part(),
            expectedTip = tip)
    }

    private fun planPhotos(item: Item, base: Snapshot, folders: List<Folder>): Item? {
        val writes = linkedMapOf<String, PhotoWrite>()
        val claim = item.claim
        for (folder in folders + listOf(null)) {
            val child = folder?.child
            val git = folder?.publisher ?: parent
            val prefix = child?.let { it.path + "/" }.orEmpty()
            val photos = linkedMapOf<String, ByteArray>()
            val copies = hashSetOf<String>()
            for ((i, file) in claim.files.withIndex()) {
                val photo = file.photo ?: continue
                if (site.childFor(file.path) != child) continue
                val local = file.path.removePrefix(prefix)
                photos[local] = item.payload[i].bytes
                val change = claim.change ?: continue
                if (change.copied.any { it.blobId == file.blob && site.childFor(it.path) == child &&
                        relocated(it, change.original) == photo.url }) copies += local
            }
            if (photos.isEmpty()) continue
            checkNetwork(child)
            val snapshot = if (folder == null) base else Snapshot(folder.tip, git.list().associateBy { it.path })
            val planned = git.planPhotos(snapshot.tree, photos, copies) { checkNetwork(child) }
            if (!upload(child, git, snapshot, item.copy(photos = planned))) return null
            planned.forEach { (path, photo) -> writes[prefix + path] = photo }
        }
        checkNetwork(null)
        return item.copy(photos = writes)
    }
}
