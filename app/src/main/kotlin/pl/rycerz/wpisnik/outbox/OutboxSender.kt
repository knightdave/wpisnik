package pl.rycerz.wpisnik.outbox

import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.HostKeyTrust
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.RemoteSpec
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.data.CredentialsUnreadable
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.LocalPhotoRef
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.open
import pl.rycerz.wpisnik.data.redirectHost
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
    private val auth: () -> Auth,                                   // throws CredentialsUnreadable
    private val postCache: (Site) -> PostCache,
    private val open: (File, RemoteSpec, HostKeyTrust) -> Publisher = Publishers::open,
    private val limits: SendLimits = SendLimits(),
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

    /** One run: its key and publisher, the ids it marked, the names it chose and how often it renamed each item. */
    private inner class Pass(private val run: Run) {
        private val started = outbox.elapsed()
        private var key: Auth? = null                 // read once per run
        private var publisher: Publisher? = null
        private var opened: Site? = null              // the record the publisher was opened for
        private var openingTip: String? = null        // the tip of this run's opening sync
        private var branch: String? = null
        private val marked = HashSet<String>()
        private val chosen = HashSet<String>()
        private val renames = HashMap<String, Int>()
        private var moves = 0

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
        private fun finish(): SendRun = if (outbox.hasReady()) SendRun.Retry else SendRun.Finished

        private fun remaining(): Long {
            val budget = try {
                limits.budget.toNanos()
            } catch (_: ArithmeticException) {
                Long.MAX_VALUE
            }
            return budget - (outbox.elapsed() - started)
        }

        /** Null: the batch is settled and the run goes on. Otherwise the run ends with that answer. */
        private fun batch(claims: List<Claim>): SendRun? {
            // An item this run marked is back (Retry was pressed meanwhile): a later run reconciles it on a fresh sync.
            claims.firstOrNull { it.id in marked }?.let {
                outbox.release(run, it.id)
                return SendRun.Retry
            }
            var site = sites.load() ?: return absentSite(claims)
            var live = sameAddress(claims, site)
            // The open publisher must still belong to the record, also when no claim is left in this batch.
            val current = opened
            if (current != null && (site.generation != current.generation || site.address != current.address)) {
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
                val same = claim.destination.branch == branch
                if (!same) hold(claim, Attention.OtherDestination, clearMark = false)
                same
            }
            if (here.isEmpty()) return null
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
                    snapshot.holds(claim) -> delivered += claim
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

        /** Claims for another address than the record's never reach the repository: OtherDestination, before anything opens. */
        private fun sameAddress(claims: List<Claim>, site: Site): List<Claim> = claims.filter { claim ->
            val same = claim.destination.address == site.address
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
         * Opens the publisher for [site] and syncs, once per run; the key is read once per run. Stale: the record named
         * another generation when the permit was taken. On the second try that ends the run with Retry, counting nothing.
         */
        private fun connect(site: Site, claims: List<Claim>, firstTry: Boolean): Connected {
            val credentials = key ?: try {
                auth().also { key = it }
            } catch (e: CredentialsUnreadable) {
                if (e.isCancellation()) throw e
                // The key is read once per run: this batch is parked, and the run ends.
                holdAll(claims, Attention.KeyUnreadable)
                return Connected.Ended(finish())
            } catch (e: Exception) {
                return Connected.Ended(endAfter(failed(e), claims, site))
            }
            val opened = try {
                // HostKeyStore.accept never pins: the background trusts only keys the user pinned.
                remote { sites.open(site, credentials, hostKeys, open) }
            } catch (failure: RemoteFailure) {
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
                openingTip = remote { opened.sync() }.tip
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

        /**
         * Marks [start] on [base], then publishes it as one commit each in one push, again after every Stale. Null: the
         * batch is settled and the run goes on; a failed publish settles the batch and ends the run.
         */
        private fun publish(site: Site, author: Identity, publisher: Publisher, base: Snapshot, start: List<Item>): SendRun? {
            var items = start
            var snapshot = base
            while (items.isNotEmpty()) {
                // After a stale write, a queued image provider may have left this batch.
                val supplied = hashSetOf<String>()
                items = items.filter { item ->
                    val claim = item.claim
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
                val removals = if (items.any { !it.claim.change?.removals.isNullOrEmpty() } &&
                    outbox.coversPendingWrites(items.first().claim.destination, items.mapTo(hashSetOf()) { it.claim.id })
                ) snapshot.removals(items, publisher, site) else emptyMap()
                // Never expand or shrink an earlier outcome to accommodate a different mixed batch.
                val unsafe = items.filter { item ->
                    item.replay && item.claim.attempt != item.claim.attemptOn(snapshot.tip, removals[item.claim.id].orEmpty())
                }
                if (unsafe.isNotEmpty()) {
                    for (item in unsafe) hold(item.claim, Attention.Uncertain(item.claim.path), clearMark = false)
                    items = items - unsafe.toSet()
                    continue
                }
                items = items.map { item ->
                    val claim = item.claim
                    marked += claim.id
                    val mark = claim.attemptOn(snapshot.tip, removals[claim.id].orEmpty())
                    val markedClaim = stored(outbox.markAttempt(run, claim.id, mark))
                    Item(markedClaim, item.payload, item.replay)
                }
                val staged = HashMap<String, String>()
                val guard = snapshot.tip.takeIf { items.any { item -> item.replay || item.claim.change != null } }
                val changes = items.map { it.change(snapshot, staged).copy(expectedTip = guard) }
                try {
                    when (val result = remote(afterPublish = true) { publisher.publish(changes, author) }) {
                        is PublishResult.Done -> {
                            deliver(site, publisher, items.map { it.claim })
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
                marked.remove(claim.id)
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
         * for the user. Every other item is marked again on the new tip by the next publish, in one write. A Stale that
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
                    claim.id != hit.id -> item
                    // Someone else just added the same picture. Rebuild with an exact reuse expectation.
                    claim.files.drop(1).any { it.path == stale.path && snapshot.matches(it) } &&
                        renames.getOrDefault(claim.id, 0) < MAX_RENAMES -> {
                        renames[claim.id] = renames.getOrDefault(claim.id, 0) + 1
                        item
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

        /** The posts are on the server: refresh the cache Home shows (a failure there changes nothing), then end each item. */
        private fun deliver(site: Site, publisher: Publisher, claims: List<Claim>) {
            try {
                val previews = claims.mapNotNull { claim ->
                    val image = claim.files.getOrNull(1) ?: return@mapNotNull null
                    val photo = image.photo ?: return@mapNotNull null
                    (claim.path to claim.blob) to LocalPhotoRef(image.path, image.blob, photo.sha256)
                }.toMap()
                postCache(site).update(publisher, site.profile, previews)
            } catch (e: Exception) {
                if (e.isCancellation()) throw e
            }
            for (claim in claims) if (!outbox.sent(run, claim.id)) storeFailed()
        }

        /** Never turns a stop into an attention. */
        private fun hold(claim: Claim, reason: Attention, clearMark: Boolean) {
            stopCheck()
            if (!outbox.attention(run, claim.id, reason, clearMark)) storeFailed()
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
                    for (claim in claims) hold(claim, outcome.reason, outcome.clearMark && claim.id !in replays)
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

        private fun outcomeOf(failure: RemoteFailure, site: Site): Outcome {
            val error = failure.error
            val refused = error is GitError.AuthRefused || error is GitError.NoSuchRepository ||
                error is GitError.PushRefused || error is GitError.Unexpected
            val current = publisher
            if (failure.afterPublish && refused && current != null && canPush(current) == false) {
                // A definite refusal proves nothing was pushed. After Unexpected the push may have landed: the mark stays.
                return Outcome.Hold(Attention.ReadOnly, clearMark = error !is GitError.Unexpected)
            }
            return when (error) {
                is GitError.NoConnection -> Outcome.Release
                is GitError.AuthRefused -> Outcome.Hold(
                    if (RemoteAddress.parse(site.address)?.kind == RemoteAddress.Kind.SSH) Attention.KeyNotOnServer
                    else Attention.SignInRefused,
                )
                is GitError.HostKeyRejected -> when (hostKeys.verdict(error.offer)) {
                    is HostKeyStore.Verdict.Changed ->
                        if (error.offer.host.length <= MAX_HOST_UNITS) Outcome.Hold(Attention.KeyChanged(error.offer.host, error.offer.port))
                        else Outcome.Count
                    HostKeyStore.Verdict.Unknown -> Outcome.Hold(Attention.ServerNotTrusted)
                    HostKeyStore.Verdict.Trusted -> Outcome.Count
                }
                is GitError.NoSuchRepository -> Outcome.Hold(Attention.NotFound)
                is GitError.NoFilter -> Outcome.Hold(Attention.NoFilter)
                is GitError.PushRefused -> Outcome.Hold(Attention.PushRefused(serverText(error.serverMessage)), clearMark = failure.afterPublish)
                is GitError.Redirected -> Outcome.Hold(Attention.Redirected(redirectHost(error.target)?.takeIf { it.length <= MAX_HOST_UNITS }))
                else -> Outcome.Count
            }
        }

        /** check() once, right after the failed publish it belongs to (the run then ends); null when it failed too. */
        private fun canPush(publisher: Publisher): Boolean? = try {
            publisher.check().canPush
        } catch (e: Exception) {
            if (e.isCancellation()) throw e
            null
        }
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

private class Snapshot(val tip: String, private val tree: Map<String, TreeEntry>) {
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
    fun holds(claim: Claim): Boolean {
        val change = claim.change ?: return claim.files.all(::matches)
        // Send again clears a mark, but an update or a copy can already be present in full.
        // Unmarked deletes still need the opened identity. Never remove a replacement post.
        if (change.delete && claim.attempt == null) return false
        if (claim.absent.any { path ->
                path in tree || paths.any { it.startsWith("$path/") }
            }) return false
        if (change.retained.any { tree[it.path] != it } || change.required.any { tree[it]?.mode != REGULAR_FILE }) return false
        return claim.files.all { file ->
            val mode = if (file.photo == null && !change.asNew) change.expected.mode else REGULAR_FILE
            tree[file.path]?.let { it.blobId == file.blob && it.mode == mode } == true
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

    fun matches(file: FileRecord): Boolean =
        tree[file.path]?.let { it.blobId == file.blob && it.mode == REGULAR_FILE } == true

    /** Nothing in the tree takes the item's own path: no entry at it, no file above it, nothing below it. */
    fun isFree(claim: Claim): Boolean = PostFile.freePath(claim.layout, claim.path, tree.keys) == claim.path
}

private sealed interface Outcome {
    class Hold(val reason: Attention, val clearMark: Boolean = false) : Outcome
    data object Release : Outcome
    data object Count : Outcome
}

/** One item of the batch being published. [replay]: it came with a mark on this run's opening tip and keeps its path. */
private class Item(val claim: Claim, val payload: List<Payload>, val replay: Boolean) {
    // A rename changes paths in the claim, never the order or the bytes of its payloads.
    fun change(snapshot: Snapshot, staged: MutableMap<String, String>): Change {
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
            for (index in claim.attempt?.removals.orEmpty()) requireOriginal(change.removals[index])
            for (path in change.required) {
                expect[path] = checkNotNull(staged[path] ?: snapshot[path]?.blobId)
                reused += path
            }
        }
        for ((index, file) in claim.files.withIndex()) {
            val data = payload[index]
            check(file.blob == data.blobId)
            if (change != null && !change.asNew && file.photo == null) {
                writeModes[file.path] = change.expected.mode
                writes[file.path] = data.bytes
            } else if (file.photo != null && (staged[file.path] == file.blob || snapshot.matches(file))) {
                expect[file.path] = file.blob
                reused += file.path
            } else {
                // Never overwrite an existing destination, including a different file from this batch.
                expect[file.path] = null
                writes[file.path] = data.bytes
                staged[file.path] = file.blob
            }
        }
        return Change(claim.message, writes, claim.absent, expect, claim.sentAt, reused,
            expectedModes = modes, writeModes = writeModes)
    }
}

/** A store write answered null or false, or the store could not read: the run ends with Retry (Decision 18). */
private class StoreFailed : Exception()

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
private fun Throwable.isCancellation(): Boolean {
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
