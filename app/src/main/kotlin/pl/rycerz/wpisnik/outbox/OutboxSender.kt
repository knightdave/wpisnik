package pl.rycerz.wpisnik.outbox

import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.HostKeyTrust
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.GitTransfer
import pl.rycerz.wpisnik.core.git.LfsAccess
import pl.rycerz.wpisnik.core.git.LfsFailure
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.PhotoWrite
import pl.rycerz.wpisnik.core.git.Preparation
import pl.rycerz.wpisnik.core.git.planPhotos
import pl.rycerz.wpisnik.core.git.uploadedPhotoBlob
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.RemoteSpec
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.data.ChildRepository
import pl.rycerz.wpisnik.data.CredentialsUnreadable
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.LocalPhotoRef
import pl.rycerz.wpisnik.data.PinnedSite
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.failedLocally
import pl.rycerz.wpisnik.data.localHost
import pl.rycerz.wpisnik.data.openParent
import pl.rycerz.wpisnik.data.redirectHost
import pl.rycerz.wpisnik.data.syncSaved
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException

/** One publish holds at most [maxItems] items and [maxBytes] of payload (at least one item); a run takes batches for [budget]. */
data class SendLimits(val maxItems: Int = 20, val maxBytes: Long = 8L shl 20,
    val budget: Duration = Duration.ofMinutes(7))

sealed interface SendRun {
    data object Finished : SendRun                                  // nothing sendable is left
    data object Retry : SendRun                                     // let WorkManager run again later
}

/**
 * Sends queued posts: one commit per item, one push per batch, in queue order. Every item of a batch is marked before its
 * push, and a later run reconciles a mark it finds (Decision 14): delivered when its exact bytes are at its path, sent
 * again at that same path while the branch is still at the mark's tip, else kept for the user. An attempted item is never
 * renamed, and a run never judges a mark it made itself. An item never goes to another address or branch than the one it
 * was queued for (15), a Draft is never pushed under another draft rule (16), and only pinned host keys are trusted.
 *
 * What it guarantees about copies: it never gives one post two paths by its own choice, and it never publishes a post
 * whose exact bytes already stand at its own path as a regular file (the same bytes elsewhere, or there as a link, do not
 * count). If another writer changed the copy in place, the path is taken by other bytes and the item is kept for the
 * user. A replay applies only on the marked tip. If another writer moves the branch, check the exact outcome
 * again before making any more commits, even for an unrelated fresh post in that batch.
 *
 * [run] blocks: call it off the main thread.
 */
class OutboxSender(
    private val outbox: Outbox,
    private val sites: SiteStore,
    private val hostKeys: HostKeyStore,
    private val auth: (Site) -> Auth, // Returns an owned copy or throws CredentialsUnreadable.
    private val postCache: (Site) -> PostCache,
    private val open: (File, RemoteSpec, HostKeyTrust) -> Publisher = Publishers::open,
    private val limits: SendLimits = SendLimits(),
    private val needsLocalAccess: () -> Boolean = { false },
    private val sleep: (Duration) -> Unit = { Thread.sleep(it.toMillis()) },
) {
    /**
     * Retry while another run is active, after a storage failure, a missing connection or an unexpected failure, and
     * whenever the run ends with items still waiting. A stop (interruption, cancellation) and errors are thrown, never
     * turned into an answer; the claims are released either way.
     */
    fun run(): SendRun {
        val token = outbox.beginRun()
        if (token == null) {
            stopCheck()
            return SendRun.Retry
        }
        val answer = try {
            val pass = Pass(token)
            var primary: Throwable? = null
            try {
                pass.send()
            } catch (t: Throwable) {
                primary = t
                throw t
            } finally {
                pass.close(primary)
            }
        } finally {
            outbox.endRun(token)
        }
        // A close that only set the interrupt flag is a stop too.
        stopCheck()
        return answer
    }

    /** One run: its publisher, the ids needing a fresh run, the chosen names and the rename counts. */
    private inner class Pass(private val run: Run) {
        private val started = outbox.elapsed()
        private var publisher: Publisher? = null
        private var opened: Site? = null              // the record the publisher was opened for
        private var openingTip: String? = null        // the tip of this run's opening sync
        private var branch: String? = null
        private val needsFreshRun = HashSet<String>()
        private val chosen = HashSet<String>()
        private val renames = HashMap<String, Int>()
        private var moves = 0
        private var deferred = false
        private val waitingPhotos = hashSetOf<String>()
        private val waitingCommits = hashSetOf<String>()
        private var folderProblem: FolderProblem? = null

        fun send(): SendRun {
            val answer = try {
                batches()
            } catch (_: StoreFailed) {
                SendRun.Retry
            }
            stopCheck()
            return answer
        }

        /** Closes the publisher, which releases the repository permit. Only a stop is thrown from here. */
        fun close(primary: Throwable?) {
            val current = publisher ?: return
            publisher = null
            try {
                current.close()
            } catch (e: Exception) {
                // A failed close cannot undo an outcome, and the permit is released all the same.
                if (!e.isCancellation()) return
                if (primary != null) primary.addSuppressed(e) else throw e
            }
        }

        private fun batches(): SendRun {
            var first = true
            var recheck = false
            while (true) {
                stopCheck()
                if (!first && remaining() <= 0) return finish()
                first = false
                val claims = try {
                    outbox.claim(run, limits.maxItems, limits.maxBytes)
                } catch (e: IOException) {
                    throw storeFailure(e)
                }
                if (claims.isEmpty()) {
                    val wait = outbox.nanosUntilClaimable()
                    if (wait == null) {
                        // A grace period may have ended between claim and this read: claim once more before deciding.
                        if (recheck) return finish()
                        recheck = true
                        continue
                    }
                    recheck = false
                    if (wait > remaining()) return SendRun.Retry
                    // Whole milliseconds, rounded up, so the grace period has passed on waking.
                    sleep(Duration.ofMillis((wait + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI))
                    continue
                }
                recheck = false
                batch(claims)?.let { return it }
            }
        }

        /** Retry while a due item waits, else Finished. */
        private fun finish(): SendRun = if (deferred || outbox.hasReady()) SendRun.Retry else SendRun.Finished

        private fun remaining(): Long = budgetNanos - (outbox.elapsed() - started)

        // A server can be unavailable for an entire run. Keep time for the rest of the queue and the Git push.
        private val budgetNanos = try {
            limits.budget.toNanos()
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
        private val uploaded = HashSet<String>()
        private val failures = HashMap<Set<String>, Attention.PhotoUpload>()
        private var uploadedAt: String? = null
        private var uploadNanos = 0L

        private fun allowed(host: String) = !needsLocalAccess() || !localHost(host)

        private fun checkSite(site: Site) {
            stopCheck()
            val address = RemoteAddress.parse(site.address) ?: return
            if (!allowed(address.host)) throw LfsFailure(LfsProblem.LocalNetwork)
        }

        private fun plan(item: Item, site: Site, publisher: Publisher, snapshot: Snapshot): Item {
            val photos = linkedMapOf<String, ByteArray>()
            val copies = hashSetOf<String>()
            for ((index, file) in item.claim.files.withIndex()) {
                val photo = file.photo ?: continue
                photos[file.path] = item.payload[index].bytes
                val change = item.claim.change ?: continue
                if (change.copied.any { it.blobId == file.blob && relocated(it, change.original) == photo.url })
                    copies += file.path
            }
            val writes = publisher.planPhotos(snapshot.tree, photos, copies) { checkSite(site) }
            return item.copy(photos = writes)
        }

        private fun upload(item: Item, site: Site, publisher: Publisher, snapshot: Snapshot,
            child: ChildRepository? = null): Boolean {
            if (uploadedAt != snapshot.tip) {
                uploadedAt = snapshot.tip
                uploaded.clear()
                failures.clear()
            }
            val wanted = linkedMapOf<String, ByteArray>()
            for (photo in item.photos.values) if (photo.blob !in uploaded)
                photo.upload?.let { wanted[photo.blob] = it }
            if (wanted.isEmpty()) return true
            val available = remaining()
            // The identical group shares one failure too. Never retain a server reply or a temporary URL.
            failures[wanted.keys]?.let { return stopPhoto(item.claim, it) }
            // Allow 30 seconds for negotiation and 25 seconds per MiB. Keep a third of the run for Git.
            val transferMillis = 30_000L + wanted.values.sumOf { it.size.toLong() } * 25_000L / (1 shl 20)
            val share = minOf(available - available / 3, budgetNanos / 3 * 2 - uploadNanos)
            val allowance = minOf(transferMillis, share / NANOS_PER_MILLI)
            if (allowance <= 0) {
                defer(item.claim)
                return false
            }
            val access = LfsAccess(
                credentials = { sites.photoLogin(site, it, child) },
                approvedOrigins = { batch, actions -> sites.approvedPhotos(site, batch, actions, child) },
                deniedLocally = { host, port, failure -> needsLocalAccess() && failedLocally(host, port, failure) },
                network = ::allowed,
            )
            val before = outbox.elapsed()
            try {
                checkSite(site)
                publisher.uploadPhotos(snapshot.tip, wanted.values, access, GitTransfer(), allowance)
                stopCheck()
                uploaded.addAll(wanted.keys)
                return true
            } catch (e: LfsFailure) {
                val reason = Attention.PhotoUpload(e.problem, e.target?.let { sites.photoRequest(site, it, child) })
                failures[wanted.keys.toSet()] = reason
                return stopPhoto(item.claim, reason)
            } finally {
                uploadNanos += outbox.elapsed() - before
            }
        }

        private fun defer(claim: Claim) {
            deferred = true
            claim.attempt?.prepared?.let { waitingCommits += it.commit }
            for (file in claim.files) if (file.photo != null) waitingPhotos += file.path
        }

        private fun dependsOnDeferred(claim: Claim, snapshot: Snapshot): Boolean =
            claim.attempt?.prepared?.parent in waitingCommits ||
                claim.change?.required.orEmpty().any { it in waitingPhotos && snapshot[it] == null }

        private fun stopPhoto(claim: Claim, reason: Attention.PhotoUpload): Boolean {
            if (reason.problem == LfsProblem.Retry) countOrDefer(claim)
            else hold(claim, reason, clearMark = false)
            return false
        }

        private fun countOrDefer(claim: Claim) {
            val failures = stored(outbox.countFailure(run, claim.id, MAX_FAILURES, folderProblem))
            if (failures < MAX_FAILURES) defer(claim) else rememberHold(claim, Attention.Failed)
        }

        /** A failed photo must never keep another post from being sent. A retry stays claimed until endRun. */
        private fun withPhotos(items: List<Item>, site: Site, publisher: Publisher, snapshot: Snapshot): List<Item> =
            items.mapNotNull { item ->
                if (dependsOnDeferred(item.claim, snapshot)) {
                    defer(item.claim)
                    return@mapNotNull null
                }
                try {
                    val planned = plan(item, site, publisher, snapshot)
                    val attempt = item.claim.attempt.takeIf { item.replay }
                    when {
                        attempt != null && planned.outputs != (attempt.prepared?.blobs ?: item.claim.files.map { it.blob }) -> {
                            hold(item.claim, Attention.Uncertain(item.claim.path), clearMark = false)
                            null
                        }
                        upload(planned, site, publisher, snapshot) -> planned
                        else -> null
                    }
                } catch (e: LfsFailure) {
                    stopPhoto(item.claim, Attention.PhotoUpload(e.problem))
                    null
                } catch (e: GitError) {
                    val denied = needsLocalAccess() && RemoteAddress.parse(site.address)?.failedLocally(e) == true
                    if (denied) hold(item.claim, Attention.PhotoUpload(LfsProblem.LocalNetwork), clearMark = false)
                    else when (val outcome = outcomeOf(failed(e), site)) {
                        is Outcome.Hold -> hold(item.claim, outcome.reason, clearMark = false)
                        Outcome.Count -> countOrDefer(item.claim)
                        Outcome.Release -> defer(item.claim)
                    }
                    null
                }
            }

        // Every member of a prepared push was marked at the same tip. Publishing a prefix
        // while a later upload waits would change that tip and prevent an exact replay.
        private fun keepChainTogether(before: List<Item>, ready: List<Item>): List<Item> {
            if (waitingCommits.isEmpty()) return ready
            val postponed = waitingCommits.toMutableSet()
            for (item in before.asReversed()) {
                val receipt = item.claim.attempt?.prepared ?: continue
                if (receipt.commit in postponed) postponed += receipt.parent
            }
            return ready.filterNot { item ->
                val blocked = item.claim.attempt?.prepared?.commit in postponed
                if (blocked) defer(item.claim)
                blocked
            }
        }

        /** Null: the batch is settled and the run goes on. Otherwise the run ends with that answer. */
        private fun batch(claims: List<Claim>): SendRun? {
            folderProblem = null
            // A retry or an edit can return before this run ends. Recheck it with a fresh sync,
            // without this run's reserved names or cached photo failures.
            claims.firstOrNull { it.id in needsFreshRun }?.let {
                outbox.release(run, it.id)
                return SendRun.Retry
            }
            var site = sites.load() ?: return absentSite(claims)
            var live = sameAddress(claims, site)
            // The open publisher must still belong to the record, also when no claim is left in this batch.
            val current = opened
            if (current != null && (site.generation != current.generation || site.address != current.address ||
                    site.credentialId != current.credentialId || site.branch != current.branch ||
                    site.children != current.children)) {
                close(null)
                return SendRun.Retry
            }
            if (live.isEmpty()) return null
            if (site.author == null) return holdAll(live, Attention.NoAuthor)
            if (publisher == null) {
                var connected = connect(site, live, firstTry = true)
                if (connected == Connected.Stale) {
                    // Repair adopted another generation while this run waited for the repository: decide again on the
                    // record stored now. Local work, outside the wrapper that counts failures of the remote.
                    site = sites.load() ?: return absentSite(live)
                    live = sameAddress(live, site)
                    if (live.isEmpty()) return null
                    if (site.author == null) return holdAll(live, Attention.NoAuthor)
                    connected = connect(site, live, firstTry = false)
                }
                if (connected is Connected.Ended) return connected.answer
            }
            val publisher = checkNotNull(publisher)
            val author = checkNotNull(site.author)

            val here = live.filter { claim ->
                // The paired route records a moved site tip before checking the folder settings.
                val same = claim.destination.branch == branch && (claim.targets.isNotEmpty() ||
                    targetsFor(site.children, claim.path, claim.files, claim.change).isEmpty())
                if (!same) hold(claim, Attention.OtherDestination, clearMark = false)
                same
            }
            if (here.isEmpty()) return null
            if (here.first().targets.isNotEmpty()) return paired(here.single(), site, publisher)
            val snapshot = try {
                snapshot(publisher)
            } catch (failure: RemoteFailure) {
                return endAfter(failure, here, site)
            }

            // Delivery requires every file. An incomplete copy must not cause another copy of the post.
            // A mark on the tip of this run's opening sync is a
            // replay: that push has not landed so far, so it is sent again at its own path, never renamed. Any other mark
            // is kept for the user.
            val delivered = ArrayList<Claim>()
            val sendable = ArrayList<Claim>()
            for (claim in here) {
                val attempt = claim.attempt
                when {
                    snapshot.holds(claim) || alreadyPosted(snapshot, claim) -> delivered += claim
                    snapshot.hasPostOnly(claim) -> partial(claim, snapshot, replay = attempt != null)
                    attempt == null -> sendable += claim
                    attempt.base == openingTip && attempt.base == snapshot.tip && snapshot.canReplay(claim) -> sendable += claim
                    else -> hold(claim, Attention.Uncertain(claim.path), clearMark = false)
                }
            }
            if (delivered.isNotEmpty()) deliver(site, publisher, delivered)

            val folders = site.profile.folders
            val safe = sendable.filter { claim ->
                val rule = claim.draftRule ?: return@filter true
                val kept = folders.firstOrNull { it.path == claim.layout.folder }?.draft == rule
                if (!kept) hold(claim, Attention.DraftRuleChanged, clearMark = false)
                kept
            }

            val items = ArrayList<Item>()
            val added = hashSetOf<String>()
            for (claim in safe) {
                if (dependsOnDeferred(claim, snapshot)) {
                    defer(claim)
                    continue
                }
                val conflict = snapshot.conflict(claim, added)
                if (conflict != null) {
                    if (claim.attempt == null) hold(claim, conflict, clearMark = false)
                    else hold(claim, Attention.Uncertain(claim.path), clearMark = false)
                    continue
                }
                val payload = try {
                    outbox.payload(run, claim)
                } catch (e: IOException) {
                    throw storeFailure(e)
                }
                if (payload == null) {
                    hold(claim, Attention.Damaged, clearMark = false)
                    continue
                }
                // Still marked here means a replay (any other mark was held above): decided from this claim, kept at its path.
                if (claim.attempt != null || claim.change != null) {
                    items += Item(claim, payload, replay = claim.attempt != null)
                    for (file in claim.files.drop(1)) added += file.path
                    continue
                }
                val named = name(claim, snapshot.paths)
                if (named == null) hold(claim, Attention.NoFreeName, clearMark = false)
                else {
                    items += Item(named, payload, replay = false)
                    for (file in named.files.drop(1)) added += file.path
                }
            }
            return publish(site, author, publisher, snapshot, items)
        }

        /** Send again clears a mark. A verified photo can still be present as its exact pointer. */
        private fun alreadyPosted(snapshot: Snapshot, claim: Claim): Boolean {
            if (claim.attempt != null || claim.files.size < 2 || snapshot[claim.path]?.blobId != claim.blob) return false
            val data = try {
                outbox.payload(run, claim)
            } catch (e: IOException) {
                throw storeFailure(e)
            } ?: return false
            val outputs = claim.files.mapIndexed { index, file ->
                if (file.photo == null || snapshot.matches(file)) file.blob
                else uploadedPhotoBlob(data[index].bytes) ?: return false
            }
            return snapshot.holds(claim, outputs)
        }

        /** Remote receipt verification comes first, even if the device has lost its local payload. */
        private fun pairedItem(claim: Claim, snapshot: Snapshot): Item? {
            if (dependsOnDeferred(claim, snapshot)) {
                defer(claim)
                return null
            }
            val named = if (claim.change == null && claim.attempt == null) {
                name(claim, snapshot.paths) ?: throw PairStopped(Attention.NoFreeName)
            } else claim
            val data = try {
                outbox.payload(run, named)
            } catch (e: IOException) {
                throw storeFailure(e)
            } ?: throw PairStopped(Attention.Damaged)
            return Item(named, data, replay = named.attempt != null)
        }

        private fun paired(first: Claim, site: Site, publisher: Publisher): SendRun? {
            var claim = first
            var rejected: RepositoryStep? = null
            while (true) {
                folderProblem = null
                val pair = PairedPublish(sites, site, publisher, hostKeys, open, beforeCall = { address ->
                    stopCheck()
                    if (!allowed(requireNotNull(RemoteAddress.parse(address)).host)) throw LfsFailure(LfsProblem.LocalNetwork)
                }, persist = { attempt ->
                    needsFreshRun += claim.id
                    stored(outbox.markAttempt(run, claim.id, attempt)).also { claim = it }
                }, sitePushed = { base ->
                    retireEarlier(base, listOf(claim))
                }, upload = { child, owner, tree, item ->
                    // A matching commit id in two repositories does not imply shared LFS storage.
                    uploadedAt = null
                    folderProblem = child?.let { FolderProblem(it.path) }
                    upload(item, site, owner, tree, child).also {
                        uploadedAt = null
                        folderProblem = null
                    }
                })
                try {
                    val updated = pair.publish(claim, snapshot(publisher), rejected) { tree ->
                        pairedItem(claim, tree)?.also { claim = it.claim }
                    } ?: return null
                    deliver(updated, publisher, listOf(claim))
                    close(null)
                    opened = null
                    return null
                } catch (move: ParentMoved) {
                    if (move.rejected != null) rejected = move.rejected
                    if (++moves >= MAX_MOVES || remaining() <= 0) return SendRun.Retry
                    try {
                        remote {
                            checkSite(site)
                            publisher.syncSaved()
                        }
                    } catch (failure: RemoteFailure) {
                        return endAfter(failure, listOf(claim), site)
                    }
                } catch (stopped: PairStopped) {
                    folderProblem = FolderProblem(pair.affected?.path, stopped.causeOfHold)
                    val reason = if (claim.attempt != null && stopped.reason is Attention.Stale)
                        Attention.OtherDestination else stopped.reason
                    if (reason is Attention.Stale && reason.photo) {
                        // Only the affected folders were read. Preserve known paths from all others.
                        val cache = postCache(site)
                        synchronized(cache) { cache.rememberPaths(cache.knownPaths() + reason.path) }
                    }
                    hold(claim, reason, clearMark = false)
                    return null
                } catch (e: StoreFailed) {
                    throw e
                } catch (e: Exception) {
                    if (e.isCancellation()) throw e
                    folderProblem = if (e is IllegalArgumentException)
                        FolderProblem(pair.affected?.path, FolderProblem.Cause.Destination)
                    else pair.affected?.let { FolderProblem(it.path) }
                    if (e is IllegalArgumentException || e is CredentialsUnreadable) {
                        hold(claim, if (e is CredentialsUnreadable) unreadable(pair.affected?.address ?: site.address)
                            else Attention.OtherDestination,
                            clearMark = false)
                        return null
                    }
                    val failure = e as? RemoteFailure ?: failed(e, pair.pushing)
                    val child = pair.affected ?: return endAfter(failure, listOf(claim), site, setOf(claim.id))
                    // Only this folder is blocked. Leave a retry claimed so later posts have a turn.
                    when (val outcome = outcomeOf(failure, site, child)) {
                        is Outcome.Hold -> hold(claim, outcome.reason, clearMark = false)
                        Outcome.Release -> defer(claim)
                        Outcome.Count -> countOrDefer(claim)
                    }
                    return null
                }
            }
        }

        /** A saved password is asked for again. A saved key needs its own explanation. */
        private fun unreadable(address: String): Attention =
            if (RemoteAddress.parse(address)?.kind == RemoteAddress.Kind.HTTPS) Attention.SignInRefused else Attention.KeyUnreadable

        /** Hold claims for another address before opening either repository. */
        private fun sameAddress(claims: List<Claim>, site: Site): List<Claim> = claims.filter { claim ->
            val same = claim.destination.address == site.repository
            if (!same) hold(claim, Attention.OtherDestination, clearMark = false)
            same
        }

        /** No record: OtherDestination for this batch when it is positively absent, else the run ends with Retry. */
        private fun absentSite(claims: List<Claim>): SendRun? {
            stopCheck()
            if (!sites.recordIsAbsent()) return SendRun.Retry
            return holdAll(claims, Attention.OtherDestination)
        }

        private fun holdAll(claims: List<Claim>, reason: Attention): SendRun? {
            for (claim in claims) hold(claim, reason, clearMark = false)
            return null
        }

        /**
         * Opens a publisher with fresh credentials for [site] and syncs once. Stale: the record named
         * another generation when the permit was taken. On the second try that ends the run with Retry, counting nothing.
         */
        private fun connect(site: Site, claims: List<Claim>, firstTry: Boolean): Connected {
            val opened = try {
                // HostKeyStore.accept never pins: the background trusts only keys the user pinned.
                remote { sites.openParent(site, auth(site), hostKeys, open) }
            } catch (failure: RemoteFailure) {
                if (failure.error is CredentialsUnreadable) {
                    for (claim in claims) hold(claim, unreadable(site.address), clearMark = false, site = site)
                    return Connected.Ended(finish())
                }
                if (failure.error is SiteStore.StaleGeneration) {
                    // A second one means the record changed again or could not be read: nothing of the remote failed.
                    return if (firstTry) Connected.Stale else Connected.Ended(SendRun.Retry)
                }
                return Connected.Ended(endAfter(failure, claims, site))
            }
            publisher = opened
            this.opened = site
            // The wait for the permit may outlast a stop: notice it before any network call.
            stopCheck()
            try {
                openingTip = remote {
                    checkSite(site)
                    opened.syncSaved()
                }.tip
                branch = remote { opened.syncedBranch() }
            } catch (failure: RemoteFailure) {
                return Connected.Ended(endAfter(failure, claims, site))
            }
            return Connected.Ready
        }

        /** The local tip, read before the tree it shows, under the lease: the base of every mark made on this tree. */
        private fun snapshot(publisher: Publisher): Snapshot {
            val tip = remote { publisher.syncedTip() }
                ?: throw RemoteFailure(IllegalStateException("the repository has no synced tip"), afterPublish = false)
            return Snapshot(tip, remote { publisher.list("") }.associateBy { it.path })
        }

        /** The first free name for [claim] in this run, written to its record when it changed; null when none is free. */
        private fun name(claim: Claim, listed: Collection<String>): Claim? {
            val taken = HashSet<String>(listed)
            taken += outbox.reservedPaths(claim.id)
            taken += chosen
            val path = PostFile.freePath(claim.layout, claim.renderedPath, taken) ?: return null
            chosen += path
            return if (path == claim.path) claim else stored(outbox.repath(run, claim.id, path))
        }

        private fun withoutUnsafe(items: List<Item>, unsafe: List<Item>): List<Item> {
            for (item in unsafe) hold(item.claim, Attention.Uncertain(item.claim.path), clearMark = false)
            return items - unsafe.toSet()
        }

        /** Upload before building. Persist each exact prepared identity before sending the batch. */
        private fun publish(site: Site, author: Identity, publisher: Publisher, base: Snapshot, start: List<Item>): SendRun? {
            if (start.isEmpty()) return null
            // A replay uses the author of its prepared commit. Later work can use the current setting.
            val signer = start.first().claim.attempt?.prepared?.author ?: author
            // Two interrupted pushes can start at the same tip. A second root cannot be
            // appended to the first push without changing its identity. Claim it again afterwards.
            var parent: String? = null
            var items = start.takeWhile { item ->
                val previous = item.claim.attempt?.prepared
                val fits = (previous?.author ?: author) == signer &&
                    (parent == null || previous == null || previous.parent == parent)
                parent = previous?.commit
                fits
            }
            for (item in start.drop(items.size)) {
                chosen.remove(item.claim.path)
                outbox.release(run, item.claim.id)
            }
            var snapshot = base
            while (items.isNotEmpty()) {
                items = keepChainTogether(items, withPhotos(items, site, publisher, snapshot))
                // A failed upload or stale write may have removed a queued image provider.
                val supplied = hashSetOf<String>()
                items = items.filter { item ->
                    val claim = item.claim
                    if (dependsOnDeferred(claim, snapshot)) {
                        defer(claim)
                        return@filter false
                    }
                    val conflict = snapshot.conflict(claim, supplied)
                    if (conflict == null) {
                        claim.files.drop(1).forEach { supplied += it.path }
                        true
                    } else {
                        if (item.replay) hold(claim, Attention.Uncertain(claim.path), clearMark = false)
                        else hold(claim, conflict, clearMark = true)
                        false
                    }
                }
                if (items.isEmpty()) return null
                val removals = if (site.children.isEmpty() && items.any { !it.claim.change?.removals.isNullOrEmpty() } &&
                    outbox.coversPendingWrites(items.first().claim.destination, items.mapTo(hashSetOf()) { it.claim.id })
                ) snapshot.removals(items, publisher, site) else emptyMap()
                val marks = items.map { item ->
                    item.claim.attemptOn(snapshot.tip, removals[item.claim.id].orEmpty())
                }
                // Never expand or shrink an earlier outcome to accommodate a different mixed batch.
                val unsafe = items.filterIndexed { index, item ->
                    val old = item.claim.attempt
                    item.replay && (old?.base != snapshot.tip || old.removals != marks[index].removals)
                }
                if (unsafe.isNotEmpty()) {
                    items = withoutUnsafe(items, unsafe)
                    continue
                }
                val staged = HashMap<String, String>()
                val changes = items.mapIndexed { index, item -> item.change(snapshot, staged, marks[index]) }
                try {
                    val plan = remote { publisher.prepare(changes, signer) }
                    val result = when (plan) {
                        is Preparation.Stopped -> plan.result
                        is Preparation.Ready -> {
                            check(plan.commits.size == items.size)
                            val bound = items.mapIndexed { index, item ->
                                item.claim.bind(marks[index], item.outputs, plan.commits[index])
                            }
                            // The exact author, parent chain and object ids must all reproduce before a replay.
                            val changed = items.filterIndexed { index, item ->
                                val previous = item.claim.attempt.takeIf { item.replay }
                                previous?.prepared != null && previous != bound[index]
                            }
                            if (changed.isNotEmpty()) {
                                items = withoutUnsafe(items, changed)
                                continue
                            }
                            items = items.mapIndexed { index, item ->
                                val id = item.claim.id
                                needsFreshRun += id
                                item.copy(claim = stored(outbox.markAttempt(run, id, bound[index])))
                            }
                            remote(afterPublish = true) {
                                checkSite(site)
                                plan.push()
                            }
                        }
                    }
                    when (result) {
                        is PublishResult.Done -> {
                            val sent = items.map { it.claim }
                            retireEarlier(snapshot, sent)
                            deliver(site, publisher, sent)
                            return null
                        }
                        is PublishResult.Moved -> return reconsider(items)
                        is PublishResult.Stale -> {
                            val next = afterStale(site, publisher, items, result)
                            items = next.first
                            snapshot = next.second
                        }
                    }
                } catch (failure: RemoteFailure) {
                    val replays = items.filter { it.replay }.mapTo(HashSet()) { it.claim.id }
                    return endAfter(failure, items.map { it.claim }, site, replays)
                }
            }
            return null
        }

        /**
         * No commit in this call reached the branch. Only marks created by this call can be cleared.
         * The publisher has already synced the new tree. Reconsider the complete batch in queue order,
         * including the earlier attempts whose outcomes may be visible now. Recursion is bounded per run.
         */
        private fun reconsider(items: List<Item>): SendRun? {
            val claims = items.map { item ->
                val claim = item.claim
                needsFreshRun.remove(claim.id)
                chosen.remove(claim.path)
                if (item.replay) claim else stored(outbox.clearAttempt(run, claim.id))
            }
            if (++moves >= MAX_MOVES || remaining() <= 0) return SendRun.Retry
            return batch(claims)
        }

        /**
         * Stale proves this call pushed nothing. On the tree listed again an item whose own path holds its blob is
         * delivered. A replay is never renamed: it keeps its mark and becomes Uncertain when the Stale names it or its path
         * is taken. A new item named by the Stale has its mark cleared and takes the next free name, or keeps the conflict
         * for the user. A new neighbour loses its superseded mark before any further upload. A Stale that
         * names no item of the batch counts as unexpected; the marks this run gave new items go first. Answers the items
         * to publish again and the tip to mark them on. Throws RemoteFailure only while every item of [items] is claimed.
         */
        private fun afterStale(site: Site, publisher: Publisher, items: List<Item>, stale: PublishResult.Stale): Pair<List<Item>, Snapshot> {
            val hit = items.getOrNull(stale.index)?.claim
            if (hit == null || !hit.concerns(stale.path)) {
                for (item in items) if (!item.replay) stored(outbox.clearAttempt(run, item.claim.id))
                throw RemoteFailure(IllegalStateException("the publisher reported a conflict outside the batch"), afterPublish = false)
            }
            val snapshot = snapshot(publisher)
            val (found, rest) = items.partition { snapshot.holds(it.claim) }
            if (found.isNotEmpty()) deliver(site, publisher, found.map { it.claim })
            val again = rest.mapNotNull { item ->
                val claim = item.claim
                when {
                    snapshot.hasPostOnly(claim) -> {
                        partial(claim, snapshot, item.replay)
                        null
                    }
                    item.replay -> if (claim.id != hit.id && claim.attempt?.base == snapshot.tip && snapshot.canReplay(claim)) item else {
                        hold(claim, Attention.Uncertain(claim.path), clearMark = false)
                        null
                    }
                    claim.change != null -> {
                        if (claim.id == hit.id) {
                            hold(claim, snapshot.stale(stale.path), clearMark = true)
                            null
                        } else Item(stored(outbox.clearAttempt(run, claim.id)), item.payload, replay = false)
                    }
                    claim.id != hit.id -> item.copy(claim = stored(outbox.clearAttempt(run, claim.id)))
                    // Someone else just added the same picture. Rebuild with an exact reuse expectation.
                    claim.files.drop(1).any { it.path == stale.path && snapshot.matches(it, item.photos[it.path]?.blob ?: it.blob) } &&
                        renames.getOrDefault(claim.id, 0) < MAX_RENAMES -> {
                        renames[claim.id] = renames.getOrDefault(claim.id, 0) + 1
                        item.copy(claim = stored(outbox.clearAttempt(run, claim.id)))
                    }
                    stale.path == claim.path && renames.getOrDefault(claim.id, 0) < MAX_RENAMES -> {
                        renames[claim.id] = renames.getOrDefault(claim.id, 0) + 1
                        // The store keeps a marked item at its path: this new item's mark goes before the rename.
                        val cleared = stored(outbox.clearAttempt(run, claim.id))
                        val named = name(cleared, snapshot.paths)
                        if (named == null) hold(cleared, Attention.NoFreeName, clearMark = false)
                        named?.let { Item(it, item.payload, replay = false) }
                    }
                    else -> {
                        val photo = claim.files.drop(1).any { it.path == stale.path || it.path.startsWith(stale.path + "/") }
                        if (photo) postCache(site).rememberPaths(snapshot.paths)
                        hold(claim, Attention.Stale(stale.path, stale.actualBlobId, photo), clearMark = true)
                        null
                    }
                }
            }
            return again to snapshot
        }

        /** An earlier push might have landed. Once its mark is cleared, let the user edit the conflicting photo. */
        private fun partial(claim: Claim, snapshot: Snapshot, replay: Boolean) {
            if (replay) hold(claim, Attention.Uncertain(claim.path), clearMark = false)
            else hold(claim, snapshot.photoConflict(claim), clearMark = true)
        }

        /** Only a successful guarded push rules out deferred attempts from this base. */
        private fun retireEarlier(snapshot: Snapshot, sent: List<Claim>) {
            val retired = outbox.retireAttempts(run, snapshot.tip, sent) { claim ->
                snapshot.canReplay(claim) && !snapshot.holds(claim) && !snapshot.hasPostOnly(claim)
            }
            if (!retired) storeFailed()
        }

        /** The posts are on the server: refresh the cache Home shows (a failure there changes nothing), then end each item. */
        private fun deliver(site: Site, publisher: Publisher, claims: List<Claim>) {
            try {
                val previews = claims.mapNotNull { claim ->
                    val image = claim.files.getOrNull(1) ?: return@mapNotNull null
                    val photo = image.photo ?: return@mapNotNull null
                    (claim.path to claim.blob) to LocalPhotoRef(image.path, image.blob, photo.sha256)
                }.toMap()
                val view = if (site.children.isEmpty()) publisher else PinnedSite(sites, site, publisher)
                postCache(site).update(view, site.profile, previews)
            } catch (e: Exception) {
                if (e.isCancellation()) throw e
            }
            for (claim in claims) if (!outbox.sent(run, claim.id)) storeFailed()
        }

        /** Never turns a stop into an attention. */
        private fun hold(claim: Claim, reason: Attention, clearMark: Boolean, site: Site? = opened) {
            stopCheck()
            val problem = if (site == null || claim.targets.isEmpty()) folderProblem else when (reason) {
                Attention.SignInRefused, Attention.KeyNotOnServer, Attention.KeyUnreadable, Attention.NoFilter,
                Attention.NotFound, Attention.ServerNotTrusted, Attention.ReadOnly, is Attention.KeyChanged -> {
                    val failed = folderProblem ?: FolderProblem()
                    val generation = if (failed.root == null) site.generation
                        else site.children.find { it.path == failed.root }?.generation
                    failed.copy(generation = generation)
                }
                else -> folderProblem
            }
            if (!outbox.attention(run, claim.id, reason, clearMark, problem)) storeFailed()
            rememberHold(claim, reason)
        }

        private fun rememberHold(claim: Claim, reason: Attention) {
            // A retry must not reuse a failed upload. An older push with an uncertain result
            // can still become a new post in this run when the writer chooses Send again.
            if (reason is Attention.PhotoUpload || reason == Attention.Failed) needsFreshRun += claim.id
            // The queue reserves the name until discard. Keep it beyond that only for a possible push.
            if (claim.change == null && claim.attempt == null) chosen.remove(claim.path)
        }

        private fun <T : Any> stored(value: T?): T = value ?: storeFailed()

        private fun storeFailed(): Nothing {
            stopCheck()
            throw StoreFailed()
        }

        /** Answers every item still claimed in the batch after [failure]; the run then ends. [replays]: the batch's replays. */
        private fun endAfter(failure: RemoteFailure, claims: List<Claim>, site: Site, replays: Set<String> = emptySet()): SendRun {
            when (val outcome = outcomeOf(failure, site)) {
                is Outcome.Hold -> {
                    // A replay keeps its mark whatever the answer: its earlier push may still land.
                    for (claim in claims) hold(claim, outcome.reason, outcome.clearMark && claim.id !in replays, site)
                    return finish()
                }
                Outcome.Release -> for (claim in claims) outbox.release(run, claim.id)
                Outcome.Count -> for (claim in claims) {
                    // At the limit the store writes the count and Failed together and ends the claim.
                    val failures = outbox.countFailure(run, claim.id, MAX_FAILURES) ?: storeFailed()
                    if (failures < MAX_FAILURES) outbox.release(run, claim.id)
                }
            }
            return SendRun.Retry
        }

        private fun outcomeOf(failure: RemoteFailure, site: Site, child: ChildRepository? = null): Outcome {
            val error = failure.error
            val owner = RemoteAddress.parse(child?.address ?: site.address)
            if (error is LfsFailure) return Outcome.Hold(Attention.PhotoUpload(error.problem), clearMark = failure.afterPublish)
            if (error is GitError && needsLocalAccess() && owner?.failedLocally(error) == true)
                return Outcome.Hold(Attention.PhotoUpload(LfsProblem.LocalNetwork))
            if (child == null && failure.afterPublish && publisher?.refusesWritesAfter(error) == true) {
                // A definite refusal proves nothing was pushed. After Unexpected the push may have landed: the mark stays.
                return Outcome.Hold(Attention.ReadOnly, clearMark = error !is GitError.Unexpected)
            }
            return when (error) {
                is GitError.NoConnection -> Outcome.Release
                is GitError.AuthRefused -> Outcome.Hold(
                    if (owner?.kind == RemoteAddress.Kind.SSH) Attention.KeyNotOnServer
                    else Attention.SignInRefused,
                )
                is GitError.HostKeyRejected -> when (hostKeys.verdict(error.offer)) {
                    is HostKeyStore.Verdict.Changed ->
                        if (error.offer.host.length <= MAX_HOST_UNITS) Outcome.Hold(Attention.KeyChanged(error.offer.host, error.offer.port))
                        else Outcome.Count
                    HostKeyStore.Verdict.Unknown -> Outcome.Hold(Attention.ServerNotTrusted)
                    HostKeyStore.Verdict.Trusted ->
                        if (child?.fingerprint != null && child.fingerprint != error.offer.fingerprint &&
                            error.offer.host.length <= MAX_HOST_UNITS)
                            Outcome.Hold(Attention.KeyChanged(error.offer.host, error.offer.port))
                        else Outcome.Count
                }
                is GitError.NoSuchRepository -> Outcome.Hold(Attention.NotFound)
                is GitError.NoFilter -> Outcome.Hold(Attention.NoFilter)
                is GitError.PushRefused -> Outcome.Hold(Attention.PushRefused(serverText(error.serverMessage)), clearMark = failure.afterPublish)
                is GitError.Redirected -> Outcome.Hold(Attention.Redirected(redirectHost(error.target)?.takeIf { it.length <= MAX_HOST_UNITS }))
                else -> Outcome.Count
            }
        }
    }
}

internal fun Publisher.refusesWritesAfter(error: Exception): Boolean {
    if (error !is GitError.AuthRefused && error !is GitError.NoSuchRepository &&
        error !is GitError.PushRefused && error !is GitError.Unexpected) return false
    return try {
        !check().canPush
    } catch (e: Exception) {
        if (e.isCancellation()) throw e
        false
    }
}

private sealed interface Connected {
    data object Ready : Connected
    /** The record names another generation than the one this batch was decided on. */
    data object Stale : Connected
    /** The batch is settled and the run ends with [answer]. */
    class Ended(val answer: SendRun) : Connected
}

/** The local tip and the tree at it, read together under the lease. */
private fun Claim.concerns(path: String): Boolean {
    fun names(target: String) = target == path || target.startsWith(path + "/")
    return files.any { names(it.path) } || absent.any(::names) ||
        change?.retained.orEmpty().any { names(it.path) } || change?.required.orEmpty().any(::names)
}

internal class Snapshot(val tip: String, val tree: Map<String, TreeEntry>) {
    val paths: Set<String> get() = tree.keys

    operator fun get(path: String) = tree[path]

    fun stale(path: String) = Attention.Stale(path, tree[path]?.blobId, existing = true, actualMode = tree[path]?.mode)

    fun conflict(claim: Claim, added: Set<String>): Attention.Stale? {
        val change = claim.change ?: return null
        if (change.asNew) {
            if (!isFree(claim)) return stale(claim.path)
        } else if (tree[claim.path] != change.expected) return stale(claim.path)
        for (image in change.retained) if (tree[image.path] != image) return stale(image.path)
        for (path in change.required) if (path !in added && tree[path]?.mode != REGULAR_FILE) return stale(path)
        return null
    }

    /** A delete has no post payload. Only a marked attempt can use its complete set of absences as evidence. */
    fun holds(claim: Claim, outputs: List<String>? = claim.attempt?.prepared?.blobs): Boolean {
        val change = claim.change ?: return claim.files.withIndex().all { (i, file) ->
            matches(file, outputs?.get(i) ?: file.blob)
        }
        // Send again clears a mark, but an update or a copy can already be present in full.
        // Unmarked deletes still need the opened identity. Never remove a replacement post.
        if (change.delete && claim.attempt == null) return false
        if (claim.absent.any { path ->
                path in tree || paths.any { it.startsWith("$path/") }
            }) return false
        if (change.retained.any { tree[it.path] != it } || change.required.any { tree[it]?.mode != REGULAR_FILE }) return false
        return claim.files.withIndex().all { (i, file) ->
            val mode = if (file.photo == null && !change.asNew) change.expected.mode else REGULAR_FILE
            tree[file.path]?.let { it.blobId == (outputs?.get(i) ?: file.blob) && it.mode == mode } == true
        }
    }

    fun canReplay(claim: Claim): Boolean = if (claim.change == null || claim.change.asNew) isFree(claim)
        else tree[claim.path] == claim.change.expected

    fun hasPostOnly(claim: Claim): Boolean = claim.change == null && claim.files.firstOrNull()?.let(::matches) == true

    fun removals(items: List<Item>, publisher: Publisher, site: Site): Map<String, Set<String>> {
        val owners = linkedMapOf<TreeEntry, String>()
        for (item in items) {
            val claim = item.claim
            val absent = claim.absent
            for (candidate in claim.change?.removals.orEmpty()) {
                if (!item.replay || candidate.path in absent) owners[candidate] = claim.id
            }
        }
        if (owners.isEmpty()) return emptyMap()
        val writes = hashMapOf<String, ByteArray>()
        val deletes = hashSetOf<String>()
        val protected = hashSetOf<String>()
        for (item in items) {
            val claim = item.claim
            val payload = item.payload
            val change = claim.change
            if (change?.delete == true) deletes += claim.path
            for (entry in change?.retained.orEmpty()) protected += entry.path
            protected += change?.required.orEmpty()
            for ((index, file) in claim.files.withIndex()) writes[file.path] = payload[index].bytes
        }
        val unused = try {
            val postFolders = site.profile.folders.filter { it.listed }.map { it.path }
            unreferencedPhotos(tree, owners.keys, writes, deletes, protected, postFolders, publisher::readLocal)
        } catch (_: GitError) {
            return emptyMap()
        }
        val result = hashMapOf<String, MutableSet<String>>()
        for ((entry, id) in owners) if (entry.path in unused) result.getOrPut(id) { hashSetOf() } += entry.path
        return result
    }

    fun photoConflict(claim: Claim): Attention.Stale {
        val conflict = claim.files.first { it.photo != null && !matches(it) }
        val actual = tree[conflict.path]?.blobId
        return Attention.Stale(conflict.path, actual, photo = true, missingFromPost = actual == null)
    }

    fun matches(file: FileRecord, blob: String = file.blob): Boolean =
        tree[file.path]?.let { it.blobId == blob && it.mode == REGULAR_FILE } == true

    /** Nothing in the tree takes the item's own path: no entry at it, no file above it, nothing below it. */
    fun isFree(claim: Claim): Boolean = PostFile.freePath(claim.layout, claim.path, tree.keys) == claim.path
}

private sealed interface Outcome {
    class Hold(val reason: Attention, val clearMark: Boolean = false) : Outcome
    data object Release : Outcome
    data object Count : Outcome
}

/** One item of the batch being published. [replay]: it came with a mark on this run's opening tip and keeps its path. */
internal data class Item(
    val claim: Claim,
    val payload: List<Payload>,
    val replay: Boolean,
    val photos: Map<String, PhotoWrite> = emptyMap(),
) {
    val outputs = claim.files.map { photos[it.path]?.blob ?: it.blob }

    // A rename changes paths in the claim, never the order or the bytes of its payloads.
    fun change(snapshot: Snapshot, staged: MutableMap<String, String>, mark: Attempt): Change {
        val writes = linkedMapOf<String, ByteArray>()
        val expect = linkedMapOf<String, String?>()
        val reused = mutableSetOf<String>()
        val modes = linkedMapOf<String, Int>()
        val writeModes = linkedMapOf<String, Int>()
        fun requireOriginal(entry: TreeEntry) {
            expect[entry.path] = entry.blobId
            modes[entry.path] = entry.mode
        }
        val change = claim.change
        if (change != null) {
            if (!change.asNew) requireOriginal(change.expected)
            for (entry in change.retained) requireOriginal(entry)
            for (index in mark.removals) requireOriginal(change.removals[index])
            for (path in change.required) {
                expect[path] = checkNotNull(staged[path] ?: snapshot[path]?.blobId)
                reused += path
            }
        }
        for ((index, file) in claim.files.withIndex()) {
            val data = payload[index]
            check(file.blob == data.blobId)
            val blob = outputs[index]
            if (change != null && !change.asNew && file.photo == null) {
                writeModes[file.path] = change.expected.mode
                writes[file.path] = data.bytes
            } else if (file.photo != null && (staged[file.path] == blob || snapshot.matches(file, blob))) {
                expect[file.path] = blob
                reused += file.path
            } else {
                // Never overwrite an existing destination, including a different file from this batch.
                expect[file.path] = null
                writes[file.path] = photos[file.path]?.bytes ?: data.bytes
                staged[file.path] = blob
            }
        }
        val deletes = buildSet {
            if (change?.delete == true) add(claim.path)
            for (index in mark.removals) add(requireNotNull(change).removals[index].path)
        }
        return Change(claim.message, writes, deletes, expect, claim.sentAt, reused,
            expectedTip = snapshot.tip, expectedModes = modes, writeModes = writeModes)
    }
}

/** A store write answered null or false, or the store could not read: the run ends with Retry (Decision 18). */
internal class StoreFailed : Exception()

/** A call to the repository failed; [afterPublish] when publish threw after this run's sync. */
private class RemoteFailure(val error: Exception, val afterPublish: Boolean) : Exception(error)

private fun failed(e: Exception, afterPublish: Boolean = false): RemoteFailure =
    if (e.isCancellation()) throw e else RemoteFailure(e, afterPublish)

/** A store I/O failure ends the run with Retry, unless it is a stop. */
private fun storeFailure(e: IOException): Exception = if (e.isCancellation()) e else StoreFailed()

private fun stopCheck() {
    if (Thread.interrupted()) throw InterruptedException("the run was stopped")
}

private inline fun <T> remote(afterPublish: Boolean = false, call: () -> T): T = try {
    call()
} catch (e: Exception) {
    throw failed(e, afterPublish)
}

/** A stop of the run, never an outcome: rethrown as it is. */
internal fun Throwable.isCancellation(): Boolean {
    if (Thread.currentThread().isInterrupted) return true
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var failure: Throwable? = this
    while (failure != null && seen.add(failure)) {
        if (failure is InterruptedException || failure is CancellationException || failure is ClosedByInterruptException ||
            (failure is InterruptedIOException && failure !is SocketTimeoutException)
        ) return true
        failure = failure.cause
    }
    return false
}

/**
 * A server's refusal as stored (Decision 22): at most 2 000 UTF-16 units, cut at a code point boundary, with control
 * characters other than line feed replaced by a space. An unpaired surrogate, which no record could hold, becomes U+FFFD.
 */
private fun serverText(message: String): String = buildString {
    var i = 0
    while (i < message.length) {
        val c = message[i]
        val pair = c.isHighSurrogate() && i + 1 < message.length && message[i + 1].isLowSurrogate()
        val units = if (pair) 2 else 1
        if (length + units > MAX_SERVER_TEXT_UNITS) break
        when {
            pair -> append(c).append(message[i + 1])
            c.isSurrogate() -> append('\uFFFD')
            c != '\n' && c.isISOControl() -> append(' ')
            else -> append(c)
        }
        i += units
    }
}

private const val REGULAR_FILE = 0x81A4          // 100644 in octal, as git stores a regular file
private const val MAX_FAILURES = 5
private const val MAX_RENAMES = 3
private const val MAX_MOVES = 3
private const val MAX_HOST_UNITS = 253          // a DNS name
private const val MAX_SERVER_TEXT_UNITS = 2000
private const val NANOS_PER_MILLI = 1_000_000L
