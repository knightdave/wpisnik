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
 * push, and a later run reconciles a mark it finds instead of publishing again (Decision 14). An item never goes to another
 * address or branch than the one it was queued for (15), a Draft is never pushed under another draft rule (16), and only
 * pinned host keys are trusted. [run] blocks: call it off the main thread.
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
     * Retry while another run is active, after a storage failure, a missing connection or an unexpected failure, and when
     * the budget ended with items still waiting. Cancellation and errors are thrown; the claims are released either way.
     */
    fun run(): SendRun {
        val run = outbox.beginRun() ?: return SendRun.Retry
        val pass = Pass(run)
        return try {
            pass.send()
        } catch (_: StoreFailed) {
            SendRun.Retry
        } finally {
            try {
                pass.close()
            } finally {
                outbox.endRun(run)
            }
        }
    }

    /** The state of one run: its publisher, the names it chose and how often each item was renamed. */
    private inner class Pass(private val run: Run) {
        private val started = outbox.elapsed()
        private var session: Session? = null
        private var site: Site? = null
        private var publisher: Publisher? = null
        private var checked = false
        private var canPush: Boolean? = null
        private val chosen = HashSet<String>()
        private val renames = HashMap<String, Int>()

        fun send(): SendRun {
            var batches = 0
            while (true) {
                if (Thread.interrupted()) throw InterruptedException("the run was stopped")
                if (batches > 0 && remaining() <= 0) return if (outbox.hasWaiting()) SendRun.Retry else SendRun.Finished
                val claims = try {
                    outbox.claim(run, limits.maxItems, limits.maxBytes)
                } catch (_: IOException) {
                    throw StoreFailed()
                }
                if (claims.isEmpty()) {
                    val wait = outbox.nanosUntilClaimable() ?: return SendRun.Finished
                    if (wait > remaining()) return SendRun.Retry
                    // Whole milliseconds, rounded up, so the grace period has passed on waking.
                    sleep(Duration.ofMillis((wait + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI))
                    continue
                }
                batches++
                if (!batch(claims)) return SendRun.Retry
            }
        }

        /** The publisher holds the site's repository permit until it is closed. A failed close cannot undo an outcome. */
        fun close() {
            try {
                publisher?.close()
            } catch (_: Exception) {
                // The permit is released even when the inner close throws.
            }
        }

        private fun remaining(): Long {
            val budget = try {
                limits.budget.toNanos()
            } catch (_: ArithmeticException) {
                Long.MAX_VALUE
            }
            return budget - (outbox.elapsed() - started)
        }

        /** False: the run ends with Retry. */
        private fun batch(claims: List<Claim>): Boolean {
            val ready = when (val current = session(claims) ?: return false) {
                is Held -> {
                    for (claim in claims) hold(claim, current.reason, clearMark = false)
                    return true
                }
                is Ready -> current
            }
            val here = claims.filter { claim ->
                val same = claim.destination.address == ready.site.address && claim.destination.branch == ready.branch
                if (!same) hold(claim, Attention.OtherDestination, clearMark = false)
                same
            }
            if (here.isEmpty()) return true
            val entries = try {
                remote { ready.publisher.list("") }
            } catch (failure: RemoteFailure) {
                return answer(failure, here)
            }

            // Reconciliation: the tip this run synced proves an earlier push never landed; its blob at its path, delivery.
            val tree = entries.associateBy { it.path }
            val delivered = ArrayList<Claim>()
            val unmarked = ArrayList<Claim>()
            for (claim in here) {
                val attempt = claim.attempt
                when {
                    attempt == null -> unmarked += claim
                    attempt.base == ready.synced -> unmarked += stored(outbox.clearAttempt(run, claim.id))
                    tree[attempt.path]?.let { it.blobId == attempt.blob && it.mode == REGULAR_FILE } == true -> delivered += claim
                    else -> hold(claim, Attention.Uncertain(attempt.path), clearMark = false)
                }
            }
            if (delivered.isNotEmpty()) deliver(ready, delivered)

            val folders = ready.site.profile.folders
            val safe = unmarked.filter { claim ->
                val rule = claim.draftRule ?: return@filter true
                val kept = folders.firstOrNull { it.path == claim.layout.folder }?.draft == rule
                if (!kept) hold(claim, Attention.DraftRuleChanged, clearMark = false)
                kept
            }

            val listed = entries.map { it.path }
            val items = ArrayList<Item>()
            for (claim in safe) {
                val payload = try {
                    outbox.payload(run, claim)
                } catch (_: IOException) {
                    throw StoreFailed()
                }
                // An item of this version carries exactly one file, its post.
                val bytes = payload?.singleOrNull()?.bytes
                if (bytes == null) {
                    hold(claim, Attention.Damaged, clearMark = false)
                    continue
                }
                val named = name(claim, listed)
                if (named == null) hold(claim, Attention.NoFreeName, clearMark = false) else items += Item(named, bytes)
            }
            return publish(ready, items)
        }

        /** The run's session, opened at its first batch and kept for the others. Null: the batch was answered, the run ends. */
        private fun session(claims: List<Claim>): Session? {
            session?.let { return it }
            val opened = try {
                connect()
            } catch (failure: RemoteFailure) {
                when (val outcome = outcomeOf(failure)) {
                    // Nothing of this run was pushed yet, so marks from earlier runs stay.
                    is Outcome.Hold -> Held(outcome.reason)
                    else -> {
                        settle(outcome, claims)
                        return null
                    }
                }
            }
            session = opened
            return opened
        }

        private fun connect(): Session {
            var current = sites.load() ?: return Held(Attention.OtherDestination)
            if (current.author == null) return Held(Attention.NoAuthor)
            site = current
            val key = try {
                auth()
            } catch (_: CredentialsUnreadable) {
                return Held(Attention.KeyUnreadable)
            } catch (e: Exception) {
                throw failed(e)
            }
            val opened = remote {
                try {
                    // HostKeyStore.accept never pins: the background trusts only keys the user pinned.
                    sites.open(current, key, hostKeys, open)
                } catch (_: SiteStore.StaleGeneration) {
                    // Repair adopted another generation while this run waited for the repository.
                    current = sites.load() ?: return Held(Attention.OtherDestination)
                    if (current.author == null) return Held(Attention.NoAuthor)
                    site = current
                    sites.open(current, key, hostKeys, open)
                }
            }
            publisher = opened
            // The wait for the permit may outlast a stop: notice it before any network call.
            if (Thread.interrupted()) throw InterruptedException("the run was stopped while it waited for the repository")
            val synced = remote { opened.sync() }
            return Ready(current, checkNotNull(current.author), opened, synced.tip, remote { opened.syncedBranch() })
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

        /** Marks, then publishes [start] as one commit each in one push, again after every Stale. False ends the run. */
        private fun publish(ready: Ready, start: List<Item>): Boolean {
            var items = start
            while (items.isNotEmpty()) {
                items = items.map { item ->
                    val claim = item.claim
                    Item(stored(outbox.markAttempt(run, claim.id, Attempt(ready.tip, claim.path, claim.blob))), item.bytes)
                }
                val changes = items.map { item ->
                    val claim = item.claim
                    Change(claim.message, mapOf(claim.path to item.bytes), emptySet(), mapOf(claim.path to null), claim.sentAt)
                }
                try {
                    when (val result = remote(afterPublish = true) { ready.publisher.publish(changes, ready.author) }) {
                        is PublishResult.Done -> {
                            ready.tip = result.tip
                            deliver(ready, items.map { it.claim })
                            return true
                        }
                        is PublishResult.Stale -> items = afterStale(ready, items, result)
                    }
                } catch (failure: RemoteFailure) {
                    return answer(failure, items.map { it.claim })
                }
            }
            return true
        }

        /**
         * Stale proves nothing was pushed. Every mark of the batch is cleared; the stale item takes the next free name, or
         * keeps the conflict for the user. Throws RemoteFailure only while every item of [items] is still claimed.
         */
        private fun afterStale(ready: Ready, items: List<Item>, stale: PublishResult.Stale): List<Item> {
            val hit = items.getOrNull(stale.index)?.claim
            if (hit == null || !(stale.path == hit.path || hit.path.startsWith(stale.path + "/"))) {
                throw RemoteFailure(IllegalStateException("the publisher reported a conflict outside the batch"), afterPublish = false)
            }
            val cleared = items.map { Item(stored(outbox.clearAttempt(run, it.claim.id)), it.bytes) }
            val listed = remote { ready.publisher.list("") }.map { it.path }
            val stuck = cleared[stale.index]
            val renamed = renames.getOrDefault(hit.id, 0)
            val next = if (stale.path == hit.path && renamed < MAX_RENAMES) {
                renames[hit.id] = renamed + 1
                val named = name(stuck.claim, listed)
                if (named == null) hold(stuck.claim, Attention.NoFreeName, clearMark = false)
                named?.let { Item(it, stuck.bytes) }
            } else {
                hold(stuck.claim, Attention.Stale(stale.path, stale.actualBlobId), clearMark = true)
                null
            }
            return cleared.mapIndexedNotNull { index, item -> if (index == stale.index) next else item }
        }

        /** The posts are on the server: refresh the cache Home shows (a failure there changes nothing), then end each item. */
        private fun deliver(ready: Ready, claims: List<Claim>) {
            try {
                postCache(ready.site).update(ready.publisher, ready.site.profile)
            } catch (e: Exception) {
                if (e.isCancellation()) throw e
            }
            for (claim in claims) if (!outbox.sent(run, claim.id)) throw StoreFailed()
        }

        private fun hold(claim: Claim, reason: Attention, clearMark: Boolean) {
            if (!outbox.attention(run, claim.id, reason, clearMark)) throw StoreFailed()
        }

        /** Answers every item still claimed in the batch after [failure]. False ends the run with Retry. */
        private fun answer(failure: RemoteFailure, claims: List<Claim>): Boolean = settle(outcomeOf(failure), claims)

        private fun settle(outcome: Outcome, claims: List<Claim>): Boolean = when (outcome) {
            is Outcome.Hold -> {
                for (claim in claims) hold(claim, outcome.reason, outcome.clearMark)
                true
            }
            Outcome.Release -> {
                for (claim in claims) outbox.release(run, claim.id)
                false
            }
            Outcome.Count -> {
                for (claim in claims) {
                    val failures = outbox.countFailure(run, claim.id) ?: throw StoreFailed()
                    if (failures >= MAX_FAILURES) hold(claim, Attention.Failed, clearMark = false) else outbox.release(run, claim.id)
                }
                false
            }
        }

        private fun outcomeOf(failure: RemoteFailure): Outcome {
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
                    if (site?.address?.let(RemoteAddress::parse)?.kind == RemoteAddress.Kind.SSH) Attention.KeyNotOnServer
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

        /** check() at most once per run; null when it failed too. */
        private fun canPush(publisher: Publisher): Boolean? {
            if (!checked) {
                checked = true
                canPush = try {
                    publisher.check().canPush
                } catch (e: Exception) {
                    if (e.isCancellation()) throw e
                    null
                }
            }
            return canPush
        }
    }
}

private sealed interface Session

/** Every item of the run gets [reason] without contacting the server. */
private class Held(val reason: Attention) : Session

/** [synced]: the tip this run synced. [tip]: the base of the next push, which moves with each push of the run. */
private class Ready(val site: Site, val author: Identity, val publisher: Publisher, val synced: String, val branch: String?) : Session {
    var tip: String = synced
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

private fun <T : Any> stored(value: T?): T = value ?: throw StoreFailed()

private fun failed(e: Exception, afterPublish: Boolean = false): Exception =
    if (e.isCancellation()) e else RemoteFailure(e, afterPublish)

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
