package pl.rycerz.wpisnik.core.git

import org.apache.sshd.common.NamedResource
import org.apache.sshd.common.config.keys.loader.openssh.OpenSSHKeyPairResourceParser
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.errors.MissingObjectException
import org.eclipse.jgit.errors.NoRemoteRepositoryException
import org.eclipse.jgit.internal.storage.file.LockFile
import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.NullProgressMonitor
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.Ref
import org.eclipse.jgit.lib.RefUpdate
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.storage.file.FileBasedConfig
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.FilterSpec
import org.eclipse.jgit.transport.RefSpec
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.transport.RemoteRefUpdate.Status
import org.eclipse.jgit.transport.SshTransport
import org.eclipse.jgit.transport.TagOpt
import org.eclipse.jgit.transport.Transport
import org.eclipse.jgit.transport.TransportHttp
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.eclipse.jgit.treewalk.TreeWalk
import org.eclipse.jgit.util.FS
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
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
    requestedRemote: RemoteSpec,
    private val trust: HostKeyTrust,
    private val replaceShallow: (Path, Path) -> Unit = { source, target ->
        Files.move(source, target, ATOMIC_MOVE, REPLACE_EXISTING)
    },
) : Publisher {
    private val remote = requestedRemote.copy(url = requestedRemote.url.trim())
    private val uri = checkedRemote(remote)
    private val home = File(dir, "home")
    private val repo: Repository
    private val keyPair: KeyPair?

    init {
        val fs = FS.DETECTED.newInstance().setUserHome(home)
        val existing = checkCacheIdentity(dir, fs, remote.url, remote.branch)
        keyPair = (remote.auth as? Auth.SshKey)?.privateKey?.inputStream()?.use {
            OpenSSHKeyPairResourceParser.INSTANCE.loadKeyPairs(null, NamedResource.ofName("private key"), null, it).single()
        }
        repo = openCache(dir, home, fs, remote, existing)
    }

    private inner class TransportCall(received: AtomicLong, transfer: GitTransfer?) : AutoCloseable {
        val http = if (remote.auth is Auth.Password) RemoteOnlyHttp(remote.url, received, transfer) else null
        // The verifier can run on a MINA thread and outlive a timed-out probe. Its evidence belongs only to this call.
        private val keys = keyPair?.let { TrustingKeyDatabase(trust, uri) }
        val ssh = keyPair?.let { sshFactory(home, it, checkNotNull(keys)) }
        private val sshSession = ssh?.let { CountingSshFactory(it, received, transfer) }
        val rejected: HostKeyOffer? get() = keys?.rejected

        override fun close() {
            http?.close()
            ssh?.close()
        }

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

    private fun <T> transportCall(
        received: AtomicLong = AtomicLong(), transfer: GitTransfer? = null, block: (TransportCall) -> T,
    ): T {
        transfer?.ensureActive()
        var call: TransportCall? = null
        try {
            return TransportCall(received, transfer).also { call = it }.use { current ->
                transfer?.ensureActive()
                val result = block(current)
                transfer?.ensureActive()
                current.http?.redirectTarget?.let { throw GitError.Redirected(it) }
                result
            }
        } catch (e: Throwable) {
            if (e !is Exception && e !is LinkageError) throw e
            transfer?.ensureActive()
            throw e.toGitError(call?.rejected, call?.http?.redirectTarget)
        } finally {
            transfer?.finishedCall()
        }
    }

    private fun advertise(received: AtomicLong = AtomicLong(), transfer: GitTransfer? = null): Map<String, Ref> =
        transportCall(received, transfer) { call ->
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

    private fun fetchFilteredTip(
        branch: String, received: AtomicLong, transfer: GitTransfer?,
    ): ObjectId = transportCall(received, transfer) { call ->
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

    private fun fetchFullTip(
        branch: String, received: AtomicLong, transfer: GitTransfer?,
    ): ObjectId = transportCall(received, transfer) { call ->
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

    override fun sync(
        transfer: GitTransfer, expectedBranch: String, allowFullTip: Boolean, progress: (SyncProgress) -> Unit,
    ): SyncResult = sync(allowFullTip, progress, null, transfer, expectedBranch)

    private fun sync(
        allowFullTip: Boolean,
        progress: (SyncProgress) -> Unit,
        advertisedHead: String?,
        transfer: GitTransfer? = null,
        expectedBranch: String? = null,
    ): SyncResult {
        transfer?.ensureActive()
        return SyncMeter { if (transfer?.cancelled != true) progress(it) }.use { meter ->
            val branch = storedBranch() ?: remote.branch ?: advertisedHead ?: headBranch(advertise(meter.begin(), transfer))
            require(expectedBranch == null || branch == expectedBranch)
            val (tip, filtered) = try {
                fetchFilteredTip(branch, meter.begin(), transfer) to true
            } catch (e: GitError.NoFilter) {
                if (!allowFullTip) throw e
                if (expectedBranch != null && remote.branch == null) {
                    require(headBranch(advertise(meter.begin(), transfer)) == expectedBranch)
                }
                fetchFullTip(branch, meter.begin(), transfer) to false
            }
            transfer?.ensureActive()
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

    override fun hasFullTipConsent(branch: String): Boolean =
        repo.config.getStringList(WPISNIK, null, "branch").contentEquals(arrayOf(branch)) &&
            repo.config.getStringList(WPISNIK, null, "allowFullTip").contentEquals(arrayOf("true")) &&
            hasLocalTip()

    override fun syncedBranch(): String? = storedBranch()
    override fun syncedTip(): String? = tip()?.name()

    override fun hasLocalTip(): Boolean = tip() != null

    override fun list(prefix: String): List<TreeEntry> = tip()?.let { entriesAt(repo, it, prefix) }.orEmpty()

    override fun read(path: String): ByteArray? {
        if (path.isEmpty() || path.endsWith('/')) return null
        val tip = tip() ?: return null
        return RevWalk(repo).use { walk ->
            val blob = blobAt(walk.objectReader, walk.parseCommit(tip).tree, path) ?: return null
            readBlob(walk.objectReader, path, blob)
        }
    }

    override fun check(): CheckResult = checkRemote(null)

    override fun check(transfer: GitTransfer): CheckResult = checkRemote(transfer)

    private fun checkRemote(transfer: GitTransfer?): CheckResult {
        val refs = advertise(transfer = transfer)
        val branches = refs.keys.filter { it.startsWith(HEADS) }.map { it.removePrefix(HEADS) }.sorted()
        // Once sync has resolved HEAD, a different default cannot replace the saved branch.
        val expected = storedBranch() ?: remote.branch
        if (expected != null && expected !in branches) throw GitError.Unexpected(MissingRemoteBranch())
        val head = try {
            headBranch(refs)
        } catch (error: GitError) {
            // A new bare repository can name a branch nobody pushed. That only matters when it has to be followed.
            expected ?: throw error
        }
        val filterSupported = try {
            sync(allowFullTip = false, progress = {}, advertisedHead = head, transfer = transfer)
            true
        } catch (_: GitError.NoFilter) {
            false
        }
        return CheckResult(head, branches, canPush = canPush(transfer), filterSupported = filterSupported)
    }

    private fun canPush(transfer: GitTransfer?): Boolean = transportCall(transfer = transfer) { call ->
        try {
            if (call.http != null) {
                Transport.open(repo, ORIGIN).use { transport ->
                    call.configure(transport)
                    transport.openPush().close()
                }
                true
            } else {
                when (val probe = probeReceivePack(checkNotNull(call.ssh), uri, repo.fs, TIMEOUT_SECONDS, transfer)) {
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

    override fun readLocal(entry: TreeEntry, maxBytes: Int): ByteArray? = exactBlob(entry, maxBytes, fetch = false)

    override fun fetchBlob(entry: TreeEntry, maxBytes: Int): ByteArray? = exactBlob(entry, maxBytes, fetch = true)

    private fun exactBlob(entry: TreeEntry, maxBytes: Int, fetch: Boolean): ByteArray? = gitIo {
        if (maxBytes < 0 || !entry.isFile || !ObjectId.isId(entry.blobId)) return@gitIo null
        val id = ObjectId.fromString(entry.blobId)
        if (id.name() != entry.blobId || id == ObjectId.zeroId()) return@gitIo null
        if (!repo.objectDatabase.has(id)) {
            if (!fetch) return@gitIo null
            fetchMissingBlobs(setOf(id))
        }
        repo.newObjectReader().use { reader ->
            if (reader.getObjectSize(id, Constants.OBJ_BLOB) !in 0L..maxBytes.toLong()) return@gitIo null
            val bytes = readBlob(reader, entry.path, id)
            bytes.takeIf { it.size <= maxBytes && Publishers.blobId(it) == entry.blobId }
        }
    }

    private fun fetchMissingBlobs(ids: Set<ObjectId>) = fetchExact(ids, null)

    override fun cachePin(destination: ChildDestination, transfer: GitTransfer) = gitIo {
        transfer.ensureActive()
        require(destination.remote.url == remote.url && destination.branch == storedBranch())
        val pinned = ObjectId.fromString(destination.module.pin)
        if (!repo.objectDatabase.has(pinned)) fetchExact(setOf(pinned), transfer)
        repo.open(pinned, Constants.OBJ_COMMIT)
        transfer.ensureActive()
    }

    private fun fetchExact(ids: Set<ObjectId>, pin: GitTransfer?) = transportCall(transfer = pin) { call ->
        // Never offer the main repo's refs as haves. The private view also
        // isolates the shallow boundary from the branch used for publishing.
        withPrivateObjectView("side-") { view, metadata ->
            Files.createDirectories(metadata.resolve("refs/heads"))
            Files.write(metadata.resolve(Constants.HEAD), Constants.encode("ref: refs/heads/none\n"))
            view.config.configureCacheSafety()
            view.config.save()
            if (view.additionalHaves.isNotEmpty()) throw IOException("object fetch view has additional haves")
            Transport.open(view, uri).use { transport ->
                call.configure(transport)
                transport.tagOpt = TagOpt.NO_TAGS
                transport.filterSpec = FilterSpec.fromFilterLine(TIP_FILTER)
                if (pin != null) transport.setDepth(1)
                transport.fetch(NullProgressMonitor.INSTANCE, ids.map { RefSpec(it.name()) })
            }
        }
    }

    override fun uploadPhotos(
        expectedTip: String, photos: Collection<ByteArray>, access: LfsAccess, transfer: GitTransfer,
        remainingMillis: Long,
    ) {
        require(expectedTip == syncedTip())
        val branch = checkNotNull(storedBranch())
        val config = list(".lfsconfig").singleOrNull { it.path == ".lfsconfig" }?.let {
            readPolicy(it, 64 * 1024) {
                transfer.ensureActive()
                if (!access.network(uri.host)) throw LfsFailure(LfsProblem.LocalNetwork)
            }
        }
        uploadLfs(remote, branch, home, repo.fs, keyPair, trust, access, photos, repo.config, config,
            transfer, remainingMillis)
    }

    override fun submodule(expectedTip: String, folder: String): Submodule? = gitIo {
        val base = requireNotNull(tip())
        require(base.name() == expectedTip)
        val branch = requireNotNull(storedBranch())
        val mapping = selectedSubmodule(remote.url, branch, expectedTip, folder, entriesAt(repo, base, ""), ::readLocal)
        require(tip() == base)
        mapping
    }

    override fun confirmGitlink(destination: ChildDestination, expectedCommit: String): GitlinkUpdate = gitIo {
        require(remote.url == destination.remote.url && storedBranch() == destination.branch)
        val id = requireNotNull(tip())
        require(id.name() == expectedCommit && expectedCommit != destination.module.pin)
        // A shallow walk can hide the parent. Inspect the commit's own bytes without following it.
        val raw = repo.open(id, Constants.OBJ_COMMIT).getBytes(1024 * 1024)
        val commit = RevCommit.parse(raw)
        require(commit.id == id && commit.parentCount == 1 && commit.getParent(0).name() == destination.module.pin)
        require(tip() == id)
        GitlinkUpdate(destination.module, expectedCommit)
    }

    override fun prepare(changes: List<Change>, author: Identity): Preparation {
        require(changes.isNotEmpty() && changes.all { it.expectedTip != null })
        return build(changes, author, 1)
    }

    override fun publish(changes: List<Change>, author: Identity): PublishResult {
        val guarded = changes.any { it.expectedTip != null }
        for (round in 1..MAX_PUSH_ATTEMPTS) {
            when (val plan = build(changes, author, round)) {
                is Preparation.Stopped -> return plan.result
                is Preparation.Ready -> {
                    val result = plan.push()
                    if (guarded || result !is PublishResult.Moved) return result
                }
            }
        }
        tooManyMoves()
    }

    private fun tooManyMoves(): Nothing =
        throw GitError.PushRefused("the branch moved during each of $MAX_PUSH_ATTEMPTS attempts")

    private fun build(changes: List<Change>, author: Identity, round: Int): Preparation {
        val branch = checkNotNull(storedBranch()) { "publish requires a successful sync" }
        if (changes.any { it.gitlinks.isNotEmpty() }) {
            // One logical parent change may contain several child pins and parent-owned files.
            require(changes.size == 1)
            val change = changes.single()
            for (update in change.gitlinks) {
                val module = update.module
                require(module.parentUrl == remote.url && module.parentBranch == branch)
                require(change.expectedTip == module.parentTip)
            }
        }
        changes.forEach(::validateWritePaths)
        val guards = changes.mapNotNull { it.expectedTip }.toSet()
        require(guards.size <= 1 && guards.all { ObjectId.isId(it) && ObjectId.fromString(it).name() == it })
        val base = checkNotNull(tip()) { "publish requires a successful sync" }
        if (guards.isNotEmpty() && base.name() !in guards) return Preparation.Stopped(PublishResult.Moved(base.name()))
        val batch = gitIo { buildCommitBatch(repo, base, changes, author) }
        if (batch is CommitBatch.Stale) return Preparation.Stopped(batch.result)
        check(batch is CommitBatch.Built)
        val ids = batch.commits.map { it.id }
        return Preparation.Ready(batch.commits) {
            check(branch == storedBranch())
            val current = checkNotNull(tip())
            when {
                current != base -> PublishResult.Moved(current.name())
                !push(branch, base, batch.tip) -> {
                    if (round == MAX_PUSH_ATTEMPTS) tooManyMoves()
                    val actual = sync(allowFullTip = hasFullTipConsent(branch))
                    PublishResult.Moved(actual.tip)
                }
                else -> {
                    gitIo {
                        val destination = trackingRef(branch)
                        val update = repo.updateRef(destination, true).apply {
                            setExpectedOldObjectId(base)
                            setNewObjectId(batch.tip)
                        }
                        verifyTrackingUpdate(destination, batch.tip, update.update(), "push")
                    }
                    PublishResult.Done(ids, batch.tip.name(), pushes = round)
                }
            }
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

private val WRITE_DENIALS = listOf(
    Regex("(?m)^FATAL: W( \\S+)+ DENIED by "),
    Regex("(?i)has been marked as read only"),
    Regex("(?i)not allowed to push"),
    Regex("(?i)permission denied for writing"),
)

private fun checkedRemote(remote: RemoteSpec): URIish {
    IsolatedSystemReader.install()
    val uri = requireNotNull(parseTransportAddress(remote.url, allowHttp = true)) { "invalid remote URL" }
    if (uri.scheme == "http" || uri.scheme == "https") {
        require(remote.auth is Auth.Password) { "HTTP(S) requires a password" }
    } else {
        require(remote.auth is Auth.SshKey) { "SSH requires a key" }
    }
    require(remote.branch == null || Repository.isValidRefName(HEADS + remote.branch)) { "invalid explicit branch" }
    return uri
}

private fun entriesAt(repo: Repository, tip: ObjectId, prefix: String): List<TreeEntry> {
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

private inline fun <T> readCache(dir: File, url: String, branch: String?, read: (Repository) -> T): T = gitIo {
    IsolatedSystemReader.install()
    val fs = FS.DETECTED.newInstance().setUserHome(File(dir, "home"))
    check(checkCacheIdentity(dir, fs, url.trim(), branch)) { "No local repository" }
    FileRepositoryBuilder().setGitDir(dir).setBare().setMustExist(true).setFS(fs).build().use(read)
}

/** The entries belong to a single immutable commit, even if a concurrent sync moves the ref. */
class LocalTree internal constructor(val branch: String, val entries: List<TreeEntry>, val commit: String)

/** Read only the pinned ref when a staged replacement must still match the active cache. */
fun Publishers.localTip(dir: File, url: String, branch: String?, expected: String): String =
    readCache(dir, url, branch) { repo ->
        check(branch == null || branch == expected)
        check(repo.config.getStringList(WPISNIK, null, "branch").contentEquals(arrayOf(expected)))
        checkNotNull(repo.exactRef(trackingRef(expected))?.objectId).name()
    }

fun Publishers.localTree(dir: File, url: String, branch: String?, pin: String? = null): LocalTree = readCache(dir, url, branch) { repo ->
    val resolved = checkNotNull(repo.config.getString(WPISNIK, null, "branch"))
    check(branch == null || branch == resolved)
    val tip = checkNotNull(repo.exactRef(trackingRef(resolved))?.objectId)
    val commit = if (pin == null) tip else ObjectId.fromString(pin).also {
        require(it.name() == pin)
        repo.open(it, Constants.OBJ_COMMIT)
    }
    LocalTree(resolved, entriesAt(repo, commit, ""), commit.name())
}

/** Resolve one explicitly chosen path without opening a network transport or reading a secret. */
fun Publishers.localSubmodule(dir: File, url: String, branch: String?, folder: String): Submodule? {
    val tree = localTree(dir, url, branch)
    return selectedSubmodule(url, tree.branch, tree.commit, folder, tree.entries) { entry, limit ->
        localBlob(dir, url, branch, entry, limit)
    }
}

/** Read one verified object without credentials or network access. Only a missing object needs a fetch. */
fun Publishers.localBlob(dir: File, url: String, branch: String?, entry: TreeEntry, limit: Int): ByteArray? =
    readCache(dir, url, branch) { repo ->
        require(entry.isFile && ObjectId.isId(entry.blobId))
        val id = ObjectId.fromString(entry.blobId)
        if (!repo.objectDatabase.has(id)) return@readCache null
        repo.newObjectReader().use { reader ->
            require(reader.getObjectSize(id, Constants.OBJ_BLOB) in 0L..limit.toLong())
            readBlob(reader, entry.path, id).also {
                check(it.size <= limit && blobId(it) == entry.blobId)
            }
        }
    }

private fun checkCacheIdentity(dir: File, fs: FS, url: String, branch: String?): Boolean {
    val file = File(dir, "config")
    if (file.exists()) {
        val config = FileBasedConfig(file, fs).apply { load() }
        val urls = config.getStringList("remote", ORIGIN, "url")
        val branches = config.getStringList(WPISNIK, null, "requestedBranch")
        // JGit reloads a present empty value as null. The list still has that entry.
        if (!urls.contentEquals(arrayOf(url)) || branches.size != 1 || branches[0].orEmpty() != branch.orEmpty()) {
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
    // Photos are compressed already. Looking for what they share takes half of a push's memory and finds nothing.
    // Folder listings stay below this size: storing their differences keeps a push of several posts small.
    set("core", "bigFileThreshold", "200k")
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
