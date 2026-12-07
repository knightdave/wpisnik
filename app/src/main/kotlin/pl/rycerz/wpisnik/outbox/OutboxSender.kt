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
 * push, and a later run reconciles a mark it finds instead of publishing again (Decision 14); a run never judges a mark it
 * made itself. An item never goes to another address or branch than the one it was queued for (15), a Draft is never
 * pushed under another draft rule (16), and only pinned host keys are trusted. [run] blocks: call it off the main thread.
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
        val run = outbox.beginRun() ?: return SendRun.Retry
        try {
            val pass = Pass(run)
            var primary: Throwable? = null
            try {
                return pass.send()
            } catch (t: Throwable) {
                primary = t
                throw t
            } finally {
                pass.close(primary)
            }
        } finally {
            outbox.endRun(run)
        }
    }

    /** One run: its publisher, the ids it marked, the names it chose and how often each item was renamed. */
    private inner class Pass(private val run: Run) {
        private val started = outbox.elapsed()
        private var publisher: Publisher? = null
        private var opened: Site? = null              // the record the publisher was opened for
        private var openingTip: String? = null        // the tip of this run's opening sync
        private var branch: String? = null
        private val marked = HashSet<String>()
        private val chosen = HashSet<String>()
        private val renames = HashMap<String, Int>()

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

        /** Retry while an item waits, else Finished. */
        private fun finish(): SendRun = if (outbox.hasWaiting()) SendRun.Retry else SendRun.Finished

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
            val current = opened
            if (current != null && (site.generation != current.generation || site.address != current.address)) {
                close(null)
                return SendRun.Retry
            }
            if (site.author == null) return holdAll(claims, Attention.NoAuthor)
            if (publisher == null) {
                when (val connected = connect(site, claims)) {
                    is Connected.Ready -> site = connected.site
                    is Connected.Held -> return holdAll(claims, connected.reason)
                    is Connected.Ended -> return connected.answer
                }
            }
            val publisher = checkNotNull(publisher)
            val author = checkNotNull(site.author)

            val here = claims.filter { claim ->
                val same = claim.destination.address == site.address && claim.destination.branch == branch
                if (!same) hold(claim, Attention.OtherDestination, clearMark = false)
                same
            }
            if (here.isEmpty()) return null
            val snapshot = try {
                snapshot(publisher)
            } catch (failure: RemoteFailure) {
                return endAfter(failure, here, site)
            }

            // The same blob at the item's own path is this post: delivered. Otherwise the tip of this run's opening sync
            // proves that an earlier run's push never landed. Anything else is kept for the user.
            val delivered = ArrayList<Claim>()
            val unmarked = ArrayList<Claim>()
            for (claim in here) {
                val attempt = claim.attempt
                when {
                    snapshot.holds(claim) -> delivered += claim
                    attempt == null -> unmarked += claim
                    attempt.base == openingTip -> unmarked += stored(outbox.clearAttempt(run, claim.id))
                    else -> hold(claim, Attention.Uncertain(attempt.path), clearMark = false)
                }
            }
            if (delivered.isNotEmpty()) deliver(site, publisher, delivered)

            val folders = site.profile.folders
            val safe = unmarked.filter { claim ->
                val rule = claim.draftRule ?: return@filter true
                val kept = folders.firstOrNull { it.path == claim.layout.folder }?.draft == rule
                if (!kept) hold(claim, Attention.DraftRuleChanged, clearMark = false)
                kept
            }

            val items = ArrayList<Item>()
            for (claim in safe) {
                val payload = try {
                    outbox.payload(run, claim)
                } catch (e: IOException) {
                    throw storeFailure(e)
                }
                // An item of this version carries exactly one file, its post.
                val bytes = payload?.singleOrNull()?.bytes
                if (bytes == null) {
                    hold(claim, Attention.Damaged, clearMark = false)
                    continue
                }
                val named = name(claim, snapshot.paths)
                if (named == null) hold(claim, Attention.NoFreeName, clearMark = false) else items += Item(named, bytes)
            }
            return publish(site, author, publisher, snapshot.tip, items)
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

        /** Opens the publisher for [site], once per run, and syncs. */
        private fun connect(site: Site, claims: List<Claim>): Connected {
            val key = try {
                auth()
            } catch (_: CredentialsUnreadable) {
                return Connected.Held(Attention.KeyUnreadable)
            } catch (e: Exception) {
                return Connected.Ended(endAfter(failed(e), claims, site))
            }
            var target = site
            val opened = try {
                remote {
                    try {
                        // HostKeyStore.accept never pins: the background trusts only keys the user pinned.
                        sites.open(target, key, hostKeys, open)
                    } catch (_: SiteStore.StaleGeneration) {
                        // Repair adopted another generation while this run waited for the repository.
                        target = sites.load() ?: return Connected.Ended(absentSite(claims))
                        if (target.author == null) return Connected.Held(Attention.NoAuthor)
                        sites.open(target, key, hostKeys, open)
                    }
                }
            } catch (failure: RemoteFailure) {
                return Connected.Ended(endAfter(failure, claims, target))
            }
            publisher = opened
            this.opened = target
            // The wait for the permit may outlast a stop: notice it before any network call.
            stopCheck()
            try {
                openingTip = remote { opened.sync() }.tip
                branch = remote { opened.syncedBranch() }
            } catch (failure: RemoteFailure) {
                return Connected.Ended(endAfter(failure, claims, target))
            }
            return Connected.Ready(target)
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
        private fun publish(site: Site, author: Identity, publisher: Publisher, base: String, start: List<Item>): SendRun? {
            var items = start
            var tip = base
            while (items.isNotEmpty()) {
                items = items.map { item ->
                    val claim = item.claim
                    marked += claim.id
                    Item(stored(outbox.markAttempt(run, claim.id, Attempt(tip, claim.path, claim.blob))), item.bytes)
                }
                val changes = items.map { item ->
                    val claim = item.claim
                    Change(claim.message, mapOf(claim.path to item.bytes), emptySet(), mapOf(claim.path to null), claim.sentAt)
                }
                try {
                    when (val result = remote(afterPublish = true) { publisher.publish(changes, author) }) {
                        is PublishResult.Done -> {
                            deliver(site, publisher, items.map { it.claim })
                            return null
                        }
                        is PublishResult.Stale -> {
                            val next = afterStale(site, publisher, items, result)
                            items = next.first
                            tip = next.second
                        }
                    }
                } catch (failure: RemoteFailure) {
                    return endAfter(failure, items.map { it.claim }, site)
                }
            }
            return null
        }

        /**
         * Stale proves nothing was pushed: every mark of the batch is cleared, also when the answer names no item of it
         * (then it counts as unexpected). On the tree listed again, an item whose own path holds its blob is delivered;
         * the stale item takes the next free name or keeps the conflict for the user. Answers the items to publish again
         * and the tip to mark them on. Throws RemoteFailure only while every item of [items] is still claimed.
         */
        private fun afterStale(site: Site, publisher: Publisher, items: List<Item>, stale: PublishResult.Stale): Pair<List<Item>, String> {
            val hit = items.getOrNull(stale.index)?.claim
            val cleared = items.map { Item(stored(outbox.clearAttempt(run, it.claim.id)), it.bytes) }
            if (hit == null || !(stale.path == hit.path || hit.path.startsWith(stale.path + "/"))) {
                throw RemoteFailure(IllegalStateException("the publisher reported a conflict outside the batch"), afterPublish = false)
            }
            val snapshot = snapshot(publisher)
            val (found, rest) = cleared.partition { snapshot.holds(it.claim) }
            if (found.isNotEmpty()) deliver(site, publisher, found.map { it.claim })
            val again = rest.mapNotNull { item ->
                if (item.claim.id != hit.id) return@mapNotNull item
                val renamed = renames.getOrDefault(hit.id, 0)
                if (stale.path == item.claim.path && renamed < MAX_RENAMES) {
                    renames[hit.id] = renamed + 1
                    val named = name(item.claim, snapshot.paths)
                    if (named == null) hold(item.claim, Attention.NoFreeName, clearMark = false)
                    named?.let { Item(it, item.bytes) }
                } else {
                    hold(item.claim, Attention.Stale(stale.path, stale.actualBlobId), clearMark = true)
                    null
                }
            }
            return again to snapshot.tip
        }

        /** The posts are on the server: refresh the cache Home shows (a failure there changes nothing), then end each item. */
        private fun deliver(site: Site, publisher: Publisher, claims: List<Claim>) {
            try {
                postCache(site).update(publisher, site.profile)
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

        /** Answers every item still claimed in the batch after [failure]; the run then ends. */
        private fun endAfter(failure: RemoteFailure, claims: List<Claim>, site: Site): SendRun = when (val outcome = outcomeOf(failure, site)) {
            is Outcome.Hold -> {
                for (claim in claims) hold(claim, outcome.reason, outcome.clearMark)
                finish()
            }
            Outcome.Release -> {
                for (claim in claims) outbox.release(run, claim.id)
                SendRun.Retry
            }
            Outcome.Count -> {
                for (claim in claims) {
                    // At the limit the store writes the count and Failed together and ends the claim.
                    val failures = outbox.countFailure(run, claim.id, MAX_FAILURES) ?: storeFailed()
                    if (failures < MAX_FAILURES) outbox.release(run, claim.id)
                }
                SendRun.Retry
            }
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
    class Ready(val site: Site) : Connected
    /** The batch's items get [reason]; nothing was opened. */
    class Held(val reason: Attention) : Connected
    /** The batch is settled. Null: the run goes on; otherwise it ends with [answer]. */
    class Ended(val answer: SendRun?) : Connected
}

/** The local tip and the tree at it, read together under the lease. */
private class Snapshot(val tip: String, private val tree: Map<String, TreeEntry>) {
    val paths: Collection<String> get() = tree.keys

    /** The item's own path holds its blob as a regular file: this post is on the server. */
    fun holds(claim: Claim): Boolean = tree[claim.path]?.let { it.blobId == claim.blob && it.mode == REGULAR_FILE } == true
}

private sealed interface Outcome {
    class Hold(val reason: Attention, val clearMark: Boolean = false) : Outcome
    data object Release : Outcome
    data object Count : Outcome
}

private class Item(val claim: Claim, val bytes: ByteArray)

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
private fun Throwable.isCancellation(): Boolean = Thread.currentThread().isInterrupted ||
    generateSequence(this) { it.cause }.take(MAX_CAUSES).any {
        it is InterruptedException || it is CancellationException || it is ClosedByInterruptException ||
            (it is InterruptedIOException && it !is SocketTimeoutException)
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
private const val MAX_HOST_UNITS = 253          // a DNS name
private const val MAX_SERVER_TEXT_UNITS = 2000
private const val MAX_CAUSES = 16
private const val NANOS_PER_MILLI = 1_000_000L
