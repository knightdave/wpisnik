package pl.rycerz.wpisnik.core.git

import org.apache.sshd.common.NamedResource
import org.apache.sshd.common.config.keys.loader.openssh.OpenSSHKeyPairResourceParser
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheEditor
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.dircache.InvalidPathException
import org.eclipse.jgit.errors.LargeObjectException
import org.eclipse.jgit.errors.MissingObjectException
import org.eclipse.jgit.errors.NoRemoteRepositoryException
import org.eclipse.jgit.internal.storage.file.LockFile
import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.NullProgressMonitor
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.ObjectReader
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.Ref
import org.eclipse.jgit.lib.RefUpdate
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.storage.file.FileBasedConfig
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.FilterSpec
import org.eclipse.jgit.transport.PacketLineIn
import org.eclipse.jgit.transport.RefSpec
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.transport.RemoteRefUpdate.Status
import org.eclipse.jgit.transport.SshTransport
import org.eclipse.jgit.transport.TagOpt
import org.eclipse.jgit.transport.Transport
import org.eclipse.jgit.transport.TransportHttp
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.eclipse.jgit.transport.http.HttpConnection
import org.eclipse.jgit.transport.http.JDKHttpConnection
import org.eclipse.jgit.transport.http.JDKHttpConnectionFactory
import org.eclipse.jgit.treewalk.TreeWalk
import org.eclipse.jgit.util.FS
import org.eclipse.jgit.util.IO
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.Proxy
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.security.KeyPair
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

private const val ORIGIN = "origin"
private const val WPISNIK = "wpisnik"
private const val TIP_FILTER = "blob:limit=102400"
private const val TIMEOUT_SECONDS = 30
private const val MAX_PUSH_ATTEMPTS = 3
private const val HEADS = "refs/heads/"
private fun trackingRef(branch: String) = "refs/remotes/$ORIGIN/$branch"

internal class JGitPublisher(
    dir: File,
    private val remote: RemoteSpec,
    private val trust: HostKeyTrust,
    private val replaceShallow: (Path, Path) -> Unit = { source, target ->
        Files.move(source, target, ATOMIC_MOVE, REPLACE_EXISTING)
    },
) : Publisher {
    private val uri = checkedRemote(remote)
    private val home = File(dir, "home")
    private val repo: Repository
    private val keyPair: KeyPair?

    init {
        val fs = FS.DETECTED.newInstance().setUserHome(home)
        val existing = checkCacheIdentity(dir, fs, remote)
        keyPair = (remote.auth as? Auth.SshKey)?.privateKey?.inputStream()?.use {
            OpenSSHKeyPairResourceParser.INSTANCE.loadKeyPairs(null, NamedResource.ofName("private key"), null, it).single()
        }
        repo = openCache(dir, home, fs, remote, existing)
    }

    private inner class TransportCall(received: AtomicLong) : AutoCloseable {
        val http = if (remote.auth is Auth.Password) RemoteOnlyHttp(remote.url, received) else null
        // The verifier can run on a MINA thread and outlive a timed-out probe. Its evidence belongs only to this call.
        private val keys = keyPair?.let { TrustingKeyDatabase(trust, uri) }
        private val ssh = keyPair?.let { sshFactory(home, it, checkNotNull(keys)) }
        val sshSession = ssh?.let { CountingSshFactory(it, received) }
        val rejected: HostKeyOffer? get() = keys?.rejected

        override fun close() { ssh?.close() }

        fun configure(transport: Transport) {
            transport.timeout = TIMEOUT_SECONDS
            when (val auth = remote.auth) {
                is Auth.Password -> {
                    (transport as TransportHttp).setHttpConnectionFactory(checkNotNull(http))
                    transport.credentialsProvider = UsernamePasswordCredentialsProvider(auth.user, auth.secret)
                }
                is Auth.SshKey -> {
                    (transport as SshTransport).sshSessionFactory = checkNotNull(sshSession)
                    transport.credentialsProvider = null
                }
            }
        }
    }

    private fun <T> transportCall(received: AtomicLong = AtomicLong(), block: (TransportCall) -> T): T {
        var call: TransportCall? = null
        try {
            return TransportCall(received).also { call = it }.use { current ->
                val result = block(current)
                current.http?.redirectTarget?.let { throw GitError.Redirected(it) }
                result
            }
        } catch (e: Throwable) {
            if (e !is Exception && e !is LinkageError) throw e
            throw e.toGitError(call?.rejected, call?.http?.redirectTarget)
        }
    }

    private fun advertise(received: AtomicLong = AtomicLong()): Map<String, Ref> = transportCall(received) { call ->
        Transport.open(repo, ORIGIN).use { transport ->
            call.configure(transport)
            transport.openFetch().use { it.refsMap.toMap() }
        }
    }

    private fun headBranch(refs: Map<String, Ref>): String {
        val target = refs[Constants.HEAD]?.takeIf { it.isSymbolic }?.leaf?.name
        if (target == null || !target.startsWith(HEADS) || !Repository.isValidRefName(target)) {
            throw GitError.Unexpected(IOException("remote HEAD does not name a branch"))
        }
        return target.removePrefix(HEADS)
    }

    private fun fetchFilteredTip(branch: String, received: AtomicLong): ObjectId = transportCall(received) { call ->
        val source = "$HEADS$branch"
        val destination = trackingRef(branch)
        val result = Git(repo).fetch()
            .setRemote(ORIGIN)
            .setTagOpt(TagOpt.NO_TAGS)
            .setDepth(1)
            .setRefSpecs(RefSpec("+$source:$destination"))
            .setTransportConfigCallback { transport ->
                call.configure(transport)
                transport.filterSpec = FilterSpec.fromFilterLine(TIP_FILTER)
            }
            .call()
        val advertised = result.getAdvertisedRef(source)?.objectId?.takeUnless { it == ObjectId.zeroId() }
            ?: throw IOException("fetch did not advertise the requested branch tip")
        // The pinned JGit creates an update for a depth-limited fetch even if the tip has not changed.
        val update = result.getTrackingRefUpdate(destination)
        if (update == null || update.remoteName != source || update.newObjectId != advertised) {
            throw IOException("fetch did not report the requested tracking ref update")
        }
        verifyTrackingUpdate(destination, advertised, update.result)
        advertised
    }

    private fun fetchFullTip(branch: String, received: AtomicLong): ObjectId = transportCall(received) { call ->
        val source = "$HEADS$branch"
        val destination = trackingRef(branch)
        val old = repo.exactRef(destination)?.objectId
        val tip = fetchFullTipInPrivateView(source, old, call)
        RevWalk(repo).use { walk ->
            if (walk.parseCommit(tip).parentCount != 0) throw IOException("full-tip depth boundary was not saved")
        }
        val update = repo.updateRef(destination, true).apply {
            setExpectedOldObjectId(old ?: ObjectId.zeroId())
            setNewObjectId(tip)
            isForceUpdate = true
        }
        verifyTrackingUpdate(destination, tip, update.update())
        tip
    }

    private fun isCompleteShallowTip(old: ObjectId): Boolean {
        if (old !in repo.objectDatabase.shallowCommits) return false
        return try {
            verifyFullTip(repo, old)
            true
        } catch (_: MissingObjectException) {
            false
        }
    }

    private fun fetchFullTipInPrivateView(source: String, old: ObjectId?, call: TransportCall): ObjectId =
        withPrivateObjectView("full-tip-") { view, metadata ->
            // JGit rewrites the negotiated shallow set before receiving the pack. Only objects are shared.
            view.config.fromText(repo.config.toText())
            if (view.additionalHaves.isNotEmpty()) throw IOException("full-tip fetch view has additional haves")
            if (old != null && isCompleteShallowTip(old)) {
                // Offer only the verified base, with no traversal into its unavailable history.
                Files.write(metadata.resolve(Constants.SHALLOW), Constants.encode("${old.name()}\n"))
                val base = view.updateRef("refs/heads/base").apply { setNewObjectId(old) }
                if (base.update() != RefUpdate.Result.NEW) throw IOException("could not seed private fetch ref")
            }
            val fetched = fetchCompleteTip(view, source, call)
            if (fetched in view.objectDatabase.shallowCommits) recordShallowBoundary(fetched)
            fetched
        }

    private fun <T> withPrivateObjectView(prefix: String, block: (Repository, Path) -> T): T {
        val metadata = Files.createTempDirectory(repo.directory.toPath(), prefix)
        return AutoCloseable { deletePrivateMetadata(metadata) }.use {
            // Never call create() here: this view shares the existing object database.
            FileRepositoryBuilder().setGitDir(metadata.toFile()).setBare().setFS(repo.fs)
                .setObjectDirectory(File(repo.directory, Constants.OBJECTS)).build().use { block(it, metadata) }
        }
    }

    private fun recordShallowBoundary(tip: ObjectId) {
        // Merge with the current file under the Git lock so concurrent additions survive.
        val shallow = File(repo.directory, Constants.SHALLOW)
        val lock = LockFile(shallow)
        if (!lock.lock()) throw IOException("could not lock shallow metadata")
        try {
            val boundaries = if (shallow.exists()) shallow.readLines() else emptyList()
            if (boundaries.any { !ObjectId.isId(it) }) throw IOException("invalid shallow metadata")
            if (tip.name() in boundaries) return
            // LockFile.commit() can unlink its destination on a failed rename. Keep the writer lock
            // until a single atomic move from a separate file has installed the finished boundary list.
            val staged = Files.createTempFile(shallow.toPath().parent, "shallow-", ".tmp")
            AutoCloseable { Files.deleteIfExists(staged) }.use {
                Files.newBufferedWriter(staged, Charsets.US_ASCII).use { writer ->
                    for (id in boundaries + tip.name()) {
                        writer.write(id)
                        writer.write("\n")
                    }
                }
                replaceShallow(staged, shallow.toPath())
            }
        } finally {
            lock.unlock()
        }
    }

    // Use this connection's advertised ref, but validate completeness before updating the cache ref.
    private fun fetchCompleteTip(db: Repository, source: String, call: TransportCall): ObjectId =
        Transport.open(db, ORIGIN).use { transport ->
            call.configure(transport)
            transport.tagOpt = TagOpt.NO_TAGS
            transport.setDepth(1)
            transport.openFetch(listOf(RefSpec(source))).use { fetch ->
                val ref = fetch.getRef(source)?.takeIf { it.objectId != null && it.objectId != ObjectId.zeroId() }
                    ?: throw IOException("fetch did not advertise the requested branch tip")
                fetch.fetch(NullProgressMonitor.INSTANCE, listOf(ref), emptySet())
                ref.objectId.also { verifyFullTip(db, it) }
            }
        }

    private fun verifyFullTip(db: Repository, tip: ObjectId) {
        RevWalk(db).use { walk ->
            val commit = walk.parseCommit(tip)
            if (commit.parentCount != 0) throw IOException("full-tip fetch did not establish depth one")
            TreeWalk(walk.objectReader).use { tree ->
                tree.addTree(commit.tree)
                tree.isRecursive = true
                while (tree.next()) {
                    // Subtrees are opened by the walk itself; a gitlink belongs to another repository.
                    if (tree.getFileMode(0).objectType == Constants.OBJ_BLOB) {
                        tree.objectReader.open(tree.getObjectId(0), Constants.OBJ_BLOB)
                    }
                }
            }
        }
    }

    private fun verifyTrackingUpdate(destination: String, tip: ObjectId, result: RefUpdate.Result, operation: String = "fetch") {
        when (result) {
            RefUpdate.Result.NEW, RefUpdate.Result.FAST_FORWARD, RefUpdate.Result.FORCED, RefUpdate.Result.NO_CHANGE -> Unit
            else -> throw IOException("$operation tracking ref update failed: $result")
        }
        if (repo.exactRef(destination)?.objectId != tip) {
            throw IOException("$operation did not install the advertised tip")
        }
    }

    override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult =
        sync(allowFullTip, progress, advertisedHead = null)

    private fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit, advertisedHead: String?): SyncResult {
        return SyncMeter(progress).use { meter ->
            val branch = storedBranch() ?: remote.branch ?: advertisedHead ?: headBranch(advertise(meter.begin()))
            val (tip, filtered) = try {
                fetchFilteredTip(branch, meter.begin()) to true
            } catch (e: GitError.NoFilter) {
                if (!allowFullTip) throw e
                fetchFullTip(branch, meter.begin()) to false
            }
            saveSyncState(branch, filtered)
            SyncResult(tip.name(), filtered)
        }
    }

    @Synchronized
    private fun saveSyncState(branch: String, filtered: Boolean) {
        // Stage the two values together. A failed disk write must leave live readers on the last saved state.
        val next = FileBasedConfig(File(repo.directory, "config"), repo.fs)
        next.load()
        val branchChanged = next.storeString(WPISNIK, null, "branch", branch)
        val consentChanged = next.storeString(WPISNIK, null, "allowFullTip", (!filtered).toString())
        if (branchChanged || consentChanged) {
            next.save()
            repo.config.load()
        }
    }

    private fun storedBranch(): String? = repo.config.getString(WPISNIK, null, "branch")
    private fun tip() = storedBranch()?.let { repo.exactRef(trackingRef(it))?.objectId }

    override fun list(prefix: String): List<TreeEntry> {
        val tip = tip() ?: return emptyList()
        return RevWalk(repo).use { walk ->
            TreeWalk(repo).use { tree ->
                tree.addTree(walk.parseCommit(tip).tree)
                tree.isRecursive = true
                buildList {
                    while (tree.next()) {
                        val path = tree.pathString
                        if (path.startsWith(prefix) && tree.rawPath.contentEquals(Constants.encode(path))) {
                            add(TreeEntry(path, tree.getObjectId(0).name(), tree.getRawMode(0)))
                        }
                    }
                }
            }
        }
    }

    override fun read(path: String): ByteArray? {
        if (path.isEmpty() || path.endsWith('/')) return null
        val tip = tip() ?: return null
        return RevWalk(repo).use { walk ->
            val blob = blobAt(walk.objectReader, walk.parseCommit(tip).tree, path) ?: return null
            readBlob(walk.objectReader, path, blob)
        }
    }

    override fun check(): CheckResult {
        val refs = advertise()
        val head = headBranch(refs)
        val branches = refs.keys.filter { it.startsWith(HEADS) }.map { it.removePrefix(HEADS) }.sorted()
        val filterSupported = try {
            sync(allowFullTip = false, progress = {}, advertisedHead = head)
            true
        } catch (_: GitError.NoFilter) {
            false
        }
        return CheckResult(head, branches, canPush = canPush(), filterSupported = filterSupported)
    }

    private fun canPush(): Boolean = transportCall { call ->
        try {
            if (call.http != null) {
                Transport.open(repo, ORIGIN).use { transport ->
                    call.configure(transport)
                    transport.openPush().close()
                }
                true
            } else {
                when (val probe = probeReceivePack(checkNotNull(call.sshSession), uri, repo.fs, TIMEOUT_SECONDS)) {
                    ReceiveProbe.Advertised -> true
                    is ReceiveProbe.Ended -> {
                        if (probe.reason != "timeout" && probe.stdoutBytes == 0L && probe.exit != null && probe.exit != 0 &&
                            WRITE_DENIALS.any { it.containsMatchIn(probe.stderr) }
                        ) false
                        else throw GitError.Unexpected(IOException(
                            "receive-pack probe: ${probe.reason} exit=${probe.exit}", IOException(probe.stderr, probe.failure),
                        ))
                    }
                }
            }
        } catch (e: Exception) {
            when {
                call.http?.redirectTarget != null -> throw e
                call.http?.receiveAdvertisementStatus == HttpURLConnection.HTTP_FORBIDDEN -> false
                e.causeChain().any { it is NoRemoteRepositoryException } -> throw GitError.Unexpected(e)
                else -> throw e
            }
        }
    }

    override fun fetch(paths: List<String>): Map<String, ByteArray> = gitIo {
        val tip = tip() ?: return@gitIo emptyMap()
        val blobs = linkedMapOf<String, ObjectId>()
        val missing = mutableSetOf<ObjectId>()
        RevWalk(repo).use { walk ->
            val tree = walk.parseCommit(tip).tree
            val reader = walk.objectReader
            for (path in paths) {
                val id = blobAt(reader, tree, path) ?: continue
                blobs[path] = id
                if (!repo.objectDatabase.has(id)) missing += id
            }
        }
        if (missing.isNotEmpty()) fetchMissingBlobs(missing)
        repo.newObjectReader().use { reader -> blobs.mapValues { (path, id) -> readBlob(reader, path, id) } }
    }

    private fun fetchMissingBlobs(ids: Set<ObjectId>) = transportCall { call ->
        // A want by blob ID must not offer the main repo's refs as haves.
        withPrivateObjectView("side-") { view, metadata ->
            Files.createDirectories(metadata.resolve("refs/heads"))
            Files.write(metadata.resolve(Constants.HEAD), Constants.encode("ref: refs/heads/none\n"))
            view.config.configureCacheSafety()
            view.config.save()
            if (view.additionalHaves.isNotEmpty()) throw IOException("blob fetch view has additional haves")
            Transport.open(view, uri).use { transport ->
                call.configure(transport)
                transport.tagOpt = TagOpt.NO_TAGS
                transport.filterSpec = FilterSpec.fromFilterLine(TIP_FILTER)
                transport.fetch(NullProgressMonitor.INSTANCE, ids.map { RefSpec(it.name()) })
            }
        }
    }

    override fun publish(changes: List<Change>, author: Identity): PublishResult {
        val branch = checkNotNull(storedBranch()) { "publish requires a successful sync" }
        changes.forEach(::validateWritePaths)
        val allowFullTip = repo.config.getBoolean(WPISNIK, "allowFullTip", false)
        val destination = trackingRef(branch)
        for (round in 1..MAX_PUSH_ATTEMPTS) {
            val base = checkNotNull(tip()) { "publish requires a successful sync" }
            when (val batch = gitIo { buildBatch(base, changes, author) }) {
                is Batch.Stale -> return batch.result
                is Batch.Built -> if (push(branch, base, batch.tip)) {
                    gitIo {
                        val update = repo.updateRef(destination, true).apply {
                            setExpectedOldObjectId(base)
                            setNewObjectId(batch.tip)
                        }
                        verifyTrackingUpdate(destination, batch.tip, update.update(), "push")
                    }
                    return PublishResult.Done(batch.commits, batch.tip.name(), pushes = round)
                }
            }
            if (round < MAX_PUSH_ATTEMPTS) sync(allowFullTip = allowFullTip)
        }
        throw GitError.PushRefused("the branch moved during each of $MAX_PUSH_ATTEMPTS attempts")
    }

    private sealed interface Batch {
        data class Stale(val result: PublishResult.Stale) : Batch
        data class Built(val tip: ObjectId, val commits: List<String>) : Batch
    }

    private fun buildBatch(base: ObjectId, changes: List<Change>, author: Identity): Batch =
        repo.newObjectInserter().use { ins ->
            ins.newReader().use { reader ->
                var tree = RevWalk(reader).use { it.parseCommit(base).tree.copy() }
                var parent = base
                val commits = ArrayList<String>(changes.size)
                val seed = checkedSeed(reader, tree)
                for ((i, change) in changes.withIndex()) {
                    staleChange(reader, tree, i, change)?.let { return Batch.Stale(it) }
                    val index = if (i == 0) seed else seedIndex(reader, tree)
                    applyChange(index, ins, change)
                    tree = index.writeTree(ins)
                    val who = PersonIdent(author.name, author.email, change.time.toInstant(), change.time.offset)
                    parent = ins.insert(CommitBuilder().apply {
                        setTreeId(tree)
                        setParentId(parent)
                        setAuthor(who)
                        setCommitter(who)
                        setMessage(change.message)
                    })
                    commits += parent.name()
                }
                ins.flush()
                Batch.Built(parent, commits)
            }
        }

    // True means the push succeeded, false means there is old-id evidence for a retry.
    private fun push(branch: String, base: ObjectId, next: ObjectId): Boolean {
        val target = "$HEADS$branch"
        val (update, result) = transportCall { call ->
            Transport.open(repo, ORIGIN).use { transport ->
                call.configure(transport)
                // Install the tracking ref ourselves after checking the receive result.
                val update = RemoteRefUpdate(repo, null, next, target, false, null, base)
                val result = transport.push(NullProgressMonitor.INSTANCE, listOf(update))
                update to result
            }
        }
        when (update.status) {
            Status.OK -> return true
            Status.UP_TO_DATE -> {
                // A previous attempt can install the commit remotely and fail its local tracking update.
                if (result.getAdvertisedRef(target)?.objectId != next) {
                    throw GitError.Unexpected(IOException("receive advertisement did not confirm the requested tip"))
                }
                return true
            }
            Status.REJECTED_NONFASTFORWARD, Status.REJECTED_REMOTE_CHANGED -> return false
            Status.REJECTED_OTHER_REASON -> {
                // Git reports a different spelling of the ref transaction failure across versions.
                // Do not probe a hook or policy rejection, even if another writer moved the branch.
                if ((update.message == "incorrect old value provided" || update.message == "failed to update ref") &&
                    advertise()[target]?.objectId != base
                ) return false
            }
            else -> Unit
        }
        throw GitError.PushRefused(result.messages.trimEnd().ifBlank { update.message?.takeUnless { it.isBlank() } ?: update.status.name })
    }

    override fun close() = repo.close()
}

private inline fun <T> gitIo(block: () -> T): T = try {
    block()
} catch (e: IOException) {
    throw GitError.Unexpected(e)
}

private fun deletePrivateMetadata(path: Path) {
    Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            Files.delete(file)
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
            if (exc != null) throw exc
            Files.delete(dir)
            return FileVisitResult.CONTINUE
        }
    })
}

private data class TreeValue(val id: ObjectId, val mode: FileMode)

private fun entryAt(reader: ObjectReader, tree: ObjectId, path: String): TreeValue? {
    // JGit trims trailing slashes and substitutes '?' for unpaired surrogates.
    if (path.isEmpty() || path.endsWith('/') || !Charsets.UTF_8.newEncoder().canEncode(path)) return null
    return TreeWalk.forPath(reader, path, tree)?.use { TreeValue(it.getObjectId(0), it.getFileMode(0)) }
}

private fun blobAt(reader: ObjectReader, tree: ObjectId, path: String): ObjectId? =
    entryAt(reader, tree, path)?.takeIf { it.mode.objectType == Constants.OBJ_BLOB }?.id

private fun readBlob(reader: ObjectReader, path: String, id: ObjectId): ByteArray = try {
    val loader = reader.open(id, Constants.OBJ_BLOB)
    if (!loader.isLarge) loader.getBytes(Int.MAX_VALUE) else loader.openStream().use { input ->
        val size = input.size
        if (size !in 0..Int.MAX_VALUE.toLong()) throw LargeObjectException.ExceedsByteArrayLimit()
        val bytes = try {
            ByteArray(size.toInt())
        } catch (e: OutOfMemoryError) {
            throw LargeObjectException.OutOfMemory(e)
        }
        IO.readFully(input, bytes, 0, bytes.size)
        bytes
    }
} catch (_: MissingObjectException) {
    throw GitError.NotLocal(path)
} catch (e: LargeObjectException) {
    throw GitError.Unexpected(e)
}

private fun Change.touchedPaths(): Set<String> = writes.keys + deletes

private fun parentPaths(path: String): Sequence<String> = sequence {
    var slash = path.indexOf('/')
    while (slash >= 0) {
        yield(path.substring(0, slash))
        slash = path.indexOf('/', slash + 1)
    }
}

private fun validateWritePaths(change: Change) {
    val paths = change.touchedPaths()
    val encoder = Charsets.UTF_8.newEncoder()
    for (path in paths + change.expect.keys) {
        require(encoder.canEncode(path)) { "invalid Unicode in Git path" }
    }
    for (path in paths) {
        DirCacheEntry(path) // Check the Git path, even for a delete of an absent file.
        require(parentPaths(path).none { it in paths }) { "a change touches a file and a path inside it" }
    }
}

private fun staleChange(reader: ObjectReader, tree: ObjectId, index: Int, change: Change): PublishResult.Stale? {
    for ((path, expected) in change.expect) {
        val actual = entryAt(reader, tree, path)?.id?.name()
        if (actual != expected) return PublishResult.Stale(index, path, actual)
    }
    for (path in change.touchedPaths()) {
        for (parent in parentPaths(path)) {
            val entry = entryAt(reader, tree, parent) ?: break
            if (entry.mode != FileMode.TREE) return PublishResult.Stale(index, parent, entry.id.name())
        }
        val entry = entryAt(reader, tree, path) ?: continue
        if (entry.mode == FileMode.TREE || entry.mode == FileMode.GITLINK) {
            return PublishResult.Stale(index, path, entry.id.name())
        }
    }
    return null
}

private fun seedIndex(reader: ObjectReader, tree: ObjectId): DirCache = DirCache.newInCore().apply {
    builder().apply {
        addTree(ByteArray(0), 0, reader, tree)
        finish()
    }
}

private fun checkedSeed(reader: ObjectReader, tree: ObjectId): DirCache {
    val index = try {
        seedIndex(reader, tree)
    } catch (e: InvalidPathException) {
        throw IOException("the base tree cannot be rebuilt from the index", e)
    } catch (e: IllegalStateException) {
        // DirCacheBuilder rejects duplicate and conflicting entries while finishing the seed.
        throw IOException("the base tree cannot be rebuilt from the index", e)
    }
    // DirCache.writeTree calls insert(), which the stock Formatter does not implement.
    val rebuilt = object : ObjectInserter.Formatter() {
        override fun insert(type: Int, data: ByteArray, offset: Int, length: Int): ObjectId =
            idFor(type, data, offset, length)

        override fun insert(type: Int, length: Long, input: InputStream): ObjectId = idFor(type, length, input)
    }.use { index.writeTree(it) }
    if (rebuilt != tree) throw IOException("the base tree cannot be rebuilt from the index")
    return index
}

private fun applyChange(index: DirCache, ins: ObjectInserter, change: Change) {
    val editor = index.editor()
    for (path in change.deletes) {
        if (path !in change.writes) editor.add(DirCacheEditor.DeletePath(path))
    }
    for ((path, bytes) in change.writes) {
        val id = ins.insert(Constants.OBJ_BLOB, bytes)
        editor.add(object : DirCacheEditor.PathEdit(path) {
            override fun apply(entry: DirCacheEntry) {
                if (entry.fileMode != FileMode.REGULAR_FILE && entry.fileMode != FileMode.EXECUTABLE_FILE) {
                    entry.fileMode = FileMode.REGULAR_FILE
                }
                entry.setObjectId(id)
            }
        }.apply { setReplace(false) })
    }
    editor.finish()
}

private val WRITE_DENIALS = listOf(
    Regex("(?m)^FATAL: W( \\S+)+ DENIED by "),
    Regex("(?i)has been marked as read only"),
    Regex("(?i)not allowed to push"),
    Regex("(?i)permission denied for writing"),
)

private fun checkedRemote(remote: RemoteSpec): URIish {
    IsolatedSystemReader.install()
    require(remote.branch == null || Repository.isValidRefName(HEADS + remote.branch)) { "invalid explicit branch" }
    val ssh = remote.url.startsWith("ssh://")
    if (ssh) require(remote.auth is Auth.SshKey) { "SSH requires a key" }
    else {
        require((remote.url.startsWith("http://") || remote.url.startsWith("https://")) && remote.auth is Auth.Password) {
            "HTTP(S) requires a password; other schemes are not supported"
        }
        val parsed = try { URI(remote.url) } catch (_: URISyntaxException) {
            throw IllegalArgumentException("invalid HTTP(S) URL")
        }
        require(parsed.host != null && parsed.rawUserInfo == null && parsed.rawQuery == null && parsed.rawFragment == null) {
            "HTTP(S) URL must identify a host without credentials, query or fragment"
        }
    }
    val uri = try { URIish(remote.url) } catch (_: URISyntaxException) {
        throw IllegalArgumentException("invalid remote URL")
    }
    require(uri.pass == null && (ssh || uri.user == null)) { "credentials are not allowed in the remote URL" }
    require(uri.host != null) { "missing remote host" }
    return uri
}

private fun checkCacheIdentity(dir: File, fs: FS, remote: RemoteSpec): Boolean {
    val file = File(dir, "config")
    if (file.exists()) {
        val config = FileBasedConfig(file, fs).apply { load() }
        val urls = config.getStringList("remote", ORIGIN, "url")
        val branches = config.getStringList(WPISNIK, null, "requestedBranch")
        // JGit reloads a present empty value as null. The list still has that entry.
        if (!urls.contentEquals(arrayOf(remote.url)) || branches.size != 1 || branches[0].orEmpty() != remote.branch.orEmpty()) {
            throw IllegalStateException("the directory holds the cache of another remote or branch")
        }
        return true
    }
    if (dir.exists()) {
        check(dir.listFiles()?.all { it.name == "home" && it.isDirectory } == true) { "the directory holds an unfinished cache" }
    }
    return false
}

private fun openCache(dir: File, home: File, fs: FS, remote: RemoteSpec, exists: Boolean): Repository {
    val dotSsh = File(home, ".ssh")
    if (!dotSsh.mkdirs() && !dotSsh.isDirectory) throw IOException("could not create the cache's SSH directory")
    val repo = FileRepositoryBuilder().setGitDir(dir).setBare().setFS(fs).build()
    try {
        if (!exists) repo.create(true)
        val config = repo.config
        val changed = config.configureCacheSafety()
        if (!exists) {
            config.setString("remote", ORIGIN, "url", remote.url)
            config.setString(WPISNIK, null, "requestedBranch", remote.branch.orEmpty())
        }
        if (changed || !exists) config.save()
        return repo
    } catch (e: Throwable) {
        repo.close()
        throw e
    }
}

private fun Config.configureCacheSafety(): Boolean {
    var changed = false
    fun set(section: String, key: String, value: String) {
        if (storeString(section, null, key, value)) changed = true
    }
    set("fetch", "autoGC", "false")
    set("gc", "auto", "0")
    set("gc", "autoPackLimit", "0")
    set("gc", "autoDetach", "false")
    set("http", "followRedirects", "false")
    return changed
}

private fun Config.storeString(section: String, subsection: String?, key: String, value: String): Boolean {
    if (getString(section, subsection, key) == value) return false
    setString(section, subsection, key, value)
    return true
}

/** A transport gets its own byte counter; sampling includes finished and current transports. */
private class SyncMeter(private val progress: (SyncProgress) -> Unit) : AutoCloseable {
    private var finished = 0L
    private var current = AtomicLong()
    private val stopped = CountDownLatch(1)
    private var reportFailure: Throwable? = null // Only read after joining the reporter.
    private val reporter: Thread

    init {
        progress(SyncProgress(0))
        reporter = thread(isDaemon = true, name = "wpisnik-sync-progress") {
            try {
                var last = 0L
                while (!stopped.await(250, TimeUnit.MILLISECONDS)) {
                    val count = received()
                    if (last != count) {
                        progress(SyncProgress(count))
                        last = count
                    }
                }
            } catch (e: Throwable) {
                reportFailure = e
            }
        }
    }

    @Synchronized fun begin(): AtomicLong {
        finished += current.get()
        current = AtomicLong()
        return current
    }

    @Synchronized private fun received() = finished + current.get()

    override fun close() {
        stopped.countDown()
        var interrupted = false
        try {
            while (reporter.isAlive) {
                try { reporter.join() } catch (_: InterruptedException) { interrupted = true }
            }
            progress(SyncProgress(received()))
            reportFailure?.let { throw it }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}

internal class NotSmartHttp : IOException("remote did not speak smart Git HTTP")
internal class OtherOriginRefused : IOException("HTTP connection outside the configured remote origin")

internal class RemoteOnlyHttp(remoteUrl: String, private val received: AtomicLong) : JDKHttpConnectionFactory() {
    private val origin = URI(remoteUrl).toURL()
    private val advertPath = origin.path.let { if (it.endsWith('/')) it else "$it/" } + "info/refs"
    @Volatile var redirectTarget: String? = null
        private set
    @Volatile var receiveAdvertisementStatus: Int? = null
        private set

    override fun create(url: URL): HttpConnection = Watched(sameOrigin(url))
    override fun create(url: URL, proxy: Proxy?): HttpConnection = Watched(sameOrigin(url), proxy)

    private fun sameOrigin(url: URL): URL {
        if (!origin.protocol.equals(url.protocol, ignoreCase = true) || !origin.host.equals(url.host, ignoreCase = true) ||
            origin.effectivePort() != url.effectivePort()
        ) throw OtherOriginRefused()
        redirectTarget?.let { throw GitError.Redirected(it) }
        return url
    }

    private inner class Watched : JDKHttpConnection {
        constructor(url: URL) : super(url) { setInstanceFollowRedirects(false) }
        constructor(url: URL, proxy: Proxy?) : super(url, proxy) { setInstanceFollowRedirects(false) }

        private fun advertisementService(): String? {
            if (requestMethod != "GET") return null
            if (getURL().path != advertPath) throw NotSmartHttp()
            return when (getURL().query) {
                "service=git-upload-pack" -> "git-upload-pack"
                "service=git-receive-pack" -> "git-receive-pack"
                else -> throw NotSmartHttp()
            }
        }

        override fun getResponseCode(): Int {
            val service = advertisementService()
            val code = super.getResponseCode()
            if (code in 300..399 && redirectTarget == null) {
                val location = getHeaderField("Location")
                // URI.resolve changes the existing behavior for empty and same-scheme Locations.
                redirectTarget = try { URL(getURL(), location.orEmpty()).toExternalForm() }
                catch (_: MalformedURLException) { location ?: getURL().toExternalForm() }
            }
            if (service == "git-receive-pack") receiveAdvertisementStatus = code
            return code
        }

        override fun getInputStream(): InputStream {
            val service = advertisementService()
            val advertised = service != null && getResponseCode() == HttpURLConnection.HTTP_OK
            if (advertised && contentType != "application/x-$service-advertisement") {
                val failure = NotSmartHttp()
                try { super.getInputStream().close() } catch (e: Exception) { failure.addSuppressed(e) }
                throw failure
            }
            val input = super.getInputStream()
            val body = if (advertised && service == "git-receive-pack") {
                replayValidReceiveAdvertisement(input, getHeaderField("Content-Encoding"))
            } else input
            return CountingInput(body, received)
        }

        override fun getHeaderFields(): Map<String?, List<String>> {
            val headers = super.getHeaderFields()
            return buildMap {
                val challenges = mutableListOf<String>()
                for ((name, values) in headers) {
                    if (name.equals("WWW-Authenticate", ignoreCase = true)) {
                        values.flatMapTo(challenges) { it.withoutNegotiateChallenges() }
                    } else {
                        put(name, values)
                    }
                }
                if (challenges.isNotEmpty()) put("WWW-Authenticate", challenges)
            }
        }
    }
}

private fun URL.effectivePort() = if (port == -1) defaultPort else port

// A comma outside a quoted-string starts another challenge unless followed by an auth-param (token OWS '=').
// JGit expects one challenge per value and splits the scheme at a literal space.
private fun String.withoutNegotiateChallenges(): List<String> = buildList {
    var start = 0
    var quoted = false
    var escaped = false
    fun addChallenge(end: Int) {
        val challenge = substring(start, end).trim(' ', '\t')
        val scheme = challenge.takeWhile { it.isHttpTokenChar() }
        if (scheme.isEmpty() || scheme.equals("Negotiate", ignoreCase = true)) return
        val rest = challenge.substring(scheme.length)
        if (rest.isEmpty()) add(scheme)
        else if (rest[0] == ' ' || rest[0] == '\t') add("$scheme ${rest.trimStart(' ', '\t')}")
    }
    val field = this@withoutNegotiateChallenges
    var i = 0
    while (i < field.length) {
        val c = field[i++]
        when {
            escaped -> escaped = false
            quoted && c == '\\' -> escaped = true
            c == '"' -> quoted = !quoted
            !quoted && c == ',' -> {
                val end = i - 1
                while (i < field.length && (field[i] == ',' || field[i] == ' ' || field[i] == '\t')) i++
                if (!startsAuthParam(i)) {
                    addChallenge(end)
                    start = i
                }
            }
        }
    }
    addChallenge(length)
}

private fun String.startsAuthParam(start: Int): Boolean {
    var i = start
    while (i < length && this[i].isHttpTokenChar()) i++
    if (i == start) return false
    while (i < length && (this[i] == ' ' || this[i] == '\t')) i++
    return i < length && this[i] == '='
}

private fun Char.isHttpTokenChar(): Boolean =
    this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' || this in "!#$%&'*+-.^_`|~"

private fun replayValidReceiveAdvertisement(raw: InputStream, encoding: String?): InputStream {
    val copy = ByteArrayOutputStream()
    fun inspect(decoded: InputStream) {
        val header = PacketLineIn(AdvertisementInput(decoded, MAX_ADVERTISEMENT))
        if (header.readString() != "# service=git-receive-pack") throw InvalidReceiveAdvertisement("malformed")
        while (!PacketLineIn.isEnd(header.readString())) {
            // Same service header handling as JGit: ignore the remaining header packets.
        }
        validateReceiveAdvertisement(decoded)
    }
    try {
        packetValidation(raw) { input ->
            // Bound the replay buffer as well as decoded packets (including the service header).
            val copying = object : FilterInputStream(AdvertisementInput(input, 3 * MAX_ADVERTISEMENT)) {
                override fun read(): Int = super.read().also { if (it >= 0) copy.write(it) }
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { if (it > 0) copy.write(b, off, it) }
                override fun close() = Unit // The inflater does not own the stream we will replay.
            }
            if (encoding == "gzip" || encoding == "x-gzip") GZIPInputStream(copying).use(::inspect) else inspect(copying)
        }
        return SequenceInputStream(copy.toByteArray().inputStream(), raw)
    } catch (e: Throwable) {
        try { raw.close() } catch (closeError: Exception) {
            if (closeError !== e) e.addSuppressed(closeError)
        }
        throw e
    }
}
