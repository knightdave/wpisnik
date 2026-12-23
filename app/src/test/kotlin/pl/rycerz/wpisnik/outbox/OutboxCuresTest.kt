package pl.rycerz.wpisnik.outbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.RecordingScheduler
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.workedExample
import java.io.File
import java.time.OffsetDateTime
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class OutboxCuresTest {
    @get:Rule val tmp = TemporaryFolder()

    private val second = 1_000_000_000L
    private var now = 7L * 24 * 3600 * second
    private val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")

    @Test fun retriesOnlyCurableReasons() {
        val outbox = Outbox(File(tmp.root, "outbox")) { now }
        val sites = SiteStore(File(tmp.root, "site"))
        assertTrue(sites.create(Site("git@git.example.org:ola/blog.git", null, workedExample,
            Identity("Ola Nowak", "ola@example.org"), resolvedBranch = "main")))
        val cache = PostCache(File(tmp.root, "post-cache.json"))
        val scheduler = RecordingScheduler()
        val actions = OutboxActions(outbox, sites, { cache }, scheduler) { time }

        val reasons: List<(path: String) -> Attention> = listOf(
            { Attention.KeyNotOnServer }, { Attention.SignInRefused }, { Attention.ReadOnly },
            { Attention.KeyChanged("git.example.org", 22) }, { Attention.ServerNotTrusted },
            { Attention.Redirected("mirror.example.org") }, { Attention.PushRefused("hook declined") },
            { Attention.Stale(it, null) }, { Attention.Uncertain(it) }, { Attention.OtherDestination },
            { Attention.DraftRuleChanged }, { Attention.NoFreeName }, { Attention.NoFilter }, { Attention.NotFound },
            { Attention.KeyUnreadable }, { Attention.NoAuthor }, { Attention.Damaged }, { Attention.Failed },
        )
        // One queued item per reason, then one that stays claimed and one that stays waiting.
        val ids = (0 until reasons.size + 2).map { n ->
            val draft = PostDraft("Rain number $n over the old bridge.", "src/content/post", language = "en")
            val id = actions.saveDraft(null, draft)!!
            assertTrue(actions.send(id, draft) is SendOutcome.Queued)
            id
        }
        val unfinished = actions.saveDraft(null, PostDraft("Not sent yet.", "src/content/post"))!!
        now += 6 * second
        val run = outbox.beginRun()!!
        val claims = outbox.claim(run, maxItems = 100, maxBytes = Long.MAX_VALUE).associateBy { it.id }
        assertEquals(ids.toSet(), claims.keys)
        val sending = ids[reasons.size]
        val waiting = ids[reasons.size + 1]
        outbox.release(run, waiting)
        val stored = reasons.mapIndexed { n, reason ->
            val id = ids[n]
            val attention = reason(claims.getValue(id).path)
            assertTrue(outbox.attention(run, id, attention, clearMark = false))
            id to attention
        }
        scheduler.calls.clear()

        val destination = claims.getValue(ids.first()).destination
        actions.retryDownload(destination.copy(branch = "other"))
        actions.retryAccess(destination.copy(branch = "other"))
        assertTrue(scheduler.calls.isEmpty())
        actions.retryAccess(destination)
        val access = setOf(Attention.KeyNotOnServer, Attention.SignInRefused, Attention.ReadOnly, Attention.NoFilter,
            Attention.KeyChanged("git.example.org", 22), Attention.ServerNotTrusted, Attention.NotFound, Attention.KeyUnreadable)
        fun woken() = actions.items.value.filter { it.id in ids.take(reasons.size) && it.state == OutboxState.Waiting(null) }
            .map { it.id }.toSet()
        val cured = stored.filter { it.second in access }.map { it.first }.toSet()
        assertEquals(cured, woken())
        // At a new address the old server's own answers no longer count either.
        actions.retryAccess(destination, moved = true)
        assertEquals(cured + stored.filter { (_, it) -> it is Attention.Redirected || it is Attention.PushRefused || it == Attention.Failed }
            .map { it.first }, woken())

        val retries = scheduler.calls.size
        actions.retryDownload(destination)
        assertEquals("The sign-in repair already fetched this site", retries, scheduler.calls.size)
        actions.retryCured()

        val notCured = setOf(Attention.OtherDestination, Attention.DraftRuleChanged, Attention.NoFreeName, Attention.Damaged)
        val states = actions.items.value.associate { it.id to it.state }
        for ((id, attention) in stored) {
            val expected = if (attention is Attention.Uncertain || attention in notCured) {
                OutboxState.NeedsAttention(attention)
            } else OutboxState.Waiting(null)
            assertEquals(attention.toString(), expected, states.getValue(id))
        }
        assertEquals(OutboxState.Sending, states.getValue(sending))
        assertEquals(OutboxState.Waiting(null), states.getValue(waiting))
        assertEquals(OutboxState.Unfinished, states.getValue(unfinished))
        // Each retry asks WorkManager for a run before and after its write; nothing else was retried, not even in vain.
        assertEquals(List(2 * 13) { "afterSend PT0S" }, scheduler.calls)
        outbox.endRun(run)
    }

    @Test fun retryCuredSkipsAnItemThatChangedMeanwhile() {
        val outbox = Outbox(File(tmp.root, "outbox")) { now }
        val sites = SiteStore(File(tmp.root, "site"))
        assertTrue(sites.create(Site("git@git.example.org:ola/blog.git", null, workedExample,
            Identity("Ola Nowak", "ola@example.org"), resolvedBranch = "main")))
        val cache = PostCache(File(tmp.root, "post-cache.json"))
        val scheduler = RecordingScheduler()
        val actions = OutboxActions(outbox, sites, { cache }, scheduler) { time }
        val ids = (0 until 3).map { n ->
            val draft = PostDraft("Rain number $n over the old bridge.", "src/content/post", language = "en")
            val id = actions.saveDraft(null, draft)!!
            assertTrue(actions.send(id, draft) is SendOutcome.Queued)
            id
        }
        val (first, cured, damaged) = ids
        now += 6 * second
        val run = outbox.beginRun()!!
        assertEquals(ids.toSet(), outbox.claim(run, maxItems = 100, maxBytes = Long.MAX_VALUE).map { it.id }.toSet())
        for (id in ids) assertTrue(outbox.attention(run, id, Attention.KeyNotOnServer, clearMark = false))
        outbox.endRun(run)
        scheduler.calls.clear()

        // While the first retry waits for WorkManager, one item leaves attention and another becomes Damaged.
        var changed = false
        scheduler.onAfterSend = {
            if (!changed) {
                changed = true
                assertTrue(outbox.retry(cured, Attention.KeyNotOnServer))
                assertTrue(outbox.retry(damaged, Attention.KeyNotOnServer))
                val other = outbox.beginRun()!!
                outbox.claim(other, maxItems = 100, maxBytes = Long.MAX_VALUE)
                assertTrue(outbox.attention(other, damaged, Attention.Damaged, clearMark = false))
                outbox.endRun(other)
            }
        }
        actions.retryCured()

        val states = actions.items.value.associate { it.id to it.state }
        assertEquals(OutboxState.Waiting(null), states.getValue(first))
        assertEquals(OutboxState.Waiting(null), states.getValue(cured))
        assertEquals(OutboxState.NeedsAttention(Attention.Damaged), states.getValue(damaged))
        assertEquals(listOf("afterSend PT0S", "afterSend PT0S"), scheduler.calls)    // only the first was retried
    }

    /**
     * The cure retries with the cause it looked at: a cause that changes while that item's retry waits for WorkManager
     * (here to another curable one) is not cleared.
     */
    @Test fun retryCuredClearsOnlyTheCauseItLookedAt() {
        val outbox = Outbox(File(tmp.root, "outbox")) { now }
        val sites = SiteStore(File(tmp.root, "site"))
        assertTrue(sites.create(Site("git@git.example.org:ola/blog.git", null, workedExample,
            Identity("Ola Nowak", "ola@example.org"), resolvedBranch = "main")))
        val cache = PostCache(File(tmp.root, "post-cache.json"))
        val scheduler = RecordingScheduler()
        val actions = OutboxActions(outbox, sites, { cache }, scheduler) { time }
        val ids = (0 until 3).map { n ->
            val draft = PostDraft("Rain number $n over the old bridge.", "src/content/post", language = "en")
            val id = actions.saveDraft(null, draft)!!
            assertTrue(actions.send(id, draft) is SendOutcome.Queued)
            id
        }
        val (first, changed, last) = ids
        now += 6 * second
        val run = outbox.beginRun()!!
        assertEquals(ids.toSet(), outbox.claim(run, maxItems = 100, maxBytes = Long.MAX_VALUE).map { it.id }.toSet())
        for (id in ids) assertTrue(outbox.attention(run, id, Attention.KeyNotOnServer, clearMark = false))
        outbox.endRun(run)
        scheduler.calls.clear()
        // The second item's retry asks WorkManager first (the third request in all); meanwhile its cause becomes another.
        scheduler.onAfterSend = {
            if (scheduler.calls.size == 3) {
                // Out of attention, picked up by a run, and stopped again with another cause.
                assertTrue(outbox.retry(changed, Attention.KeyNotOnServer))
                val other = outbox.beginRun()!!
                assertTrue(outbox.claim(other, maxItems = 100, maxBytes = Long.MAX_VALUE).any { it.id == changed })
                assertTrue(outbox.attention(other, changed, Attention.SignInRefused, clearMark = false))
                outbox.endRun(other)
            }
        }
        actions.retryCured()

        val states = actions.items.value.associate { it.id to it.state }
        assertEquals(OutboxState.Waiting(null), states.getValue(first))
        assertEquals(OutboxState.NeedsAttention(Attention.SignInRefused), states.getValue(changed))
        assertEquals(OutboxState.Waiting(null), states.getValue(last))
    }

    /** An outbox whose items each stopped with the reason given, in order, with the scheduler's calls cleared. */
    private inner class Stopped(vararg reasons: Attention) {
        val outbox = Outbox(File(tmp.root, "outbox")) { now }
        val scheduler = RecordingScheduler()
        val actions: OutboxActions
        val ids: List<String>

        init {
            val sites = SiteStore(File(tmp.root, "site"))
            assertTrue(sites.create(Site("git@git.example.org:ola/blog.git", null, workedExample,
                Identity("Ola Nowak", "ola@example.org"), resolvedBranch = "main")))
            val cache = PostCache(File(tmp.root, "post-cache.json"))
            actions = OutboxActions(outbox, sites, { cache }, scheduler) { time }
            ids = reasons.indices.map { n ->
                val draft = PostDraft("Rain number $n over the old bridge.", "src/content/post", language = "en")
                val id = actions.saveDraft(null, draft)!!
                assertTrue(actions.send(id, draft) is SendOutcome.Queued)
                id
            }
            now += 6 * second
            val run = outbox.beginRun()!!
            val claims = outbox.claim(run, maxItems = 100, maxBytes = Long.MAX_VALUE).associateBy { it.id }
            assertEquals(ids.toSet(), claims.keys)
            reasons.forEachIndexed { n, reason -> assertTrue(outbox.attention(run, ids[n], reason, clearMark = false)) }
            outbox.endRun(run)
            scheduler.calls.clear()
        }

        fun state(id: String) = actions.items.value.single { it.id == id }.state
    }

    /**
     * Runs [call] on another thread, held at its first scheduler call until [Held.release]. A wait that times out, and
     * anything that fails on that thread, fails the test.
     */
    private class Held(scheduler: RecordingScheduler, call: () -> Boolean) {
        private val reached = CountDownLatch(1)
        private val go = CountDownLatch(1)
        private val failure = AtomicReference<Throwable?>()
        private val answer = AtomicReference<Boolean?>()
        private val worker = thread(start = false) {
            try {
                answer.set(call())
            } catch (t: Throwable) {
                failure.set(t)
            }
        }

        init {
            scheduler.onAfterSend = {
                if (Thread.currentThread() === worker && reached.count == 1L) {
                    reached.countDown()
                    check(go.await(10, TimeUnit.SECONDS)) { "the held call was never released" }
                }
            }
            worker.start()
            assertTrue("the held call reached the scheduler", reached.await(10, TimeUnit.SECONDS))
        }

        /** Lets the held call go on and returns its answer. */
        fun release(): Boolean? {
            go.countDown()
            worker.join(10_000)
            assertFalse("the held call did not finish", worker.isAlive)
            failure.get()?.let { throw AssertionError("the held call failed", it) }
            return answer.get()
        }
    }

    /** While a cure on the process's scope retries an item, a manual Retry of that item answers false at once. */
    @Test fun aManualRetryMakesNoSchedulerCallWhileACureHoldsTheItem() {
        val e = Stopped(Attention.KeyNotOnServer)
        val id = e.ids.single()
        val cure = Held(e.scheduler) {
            e.actions.retryCured()
            true
        }
        try {
            assertEquals(1, e.scheduler.calls.size)
            assertFalse(e.actions.retry(id, Attention.KeyNotOnServer))
            assertEquals("no scheduler call", 1, e.scheduler.calls.size)
            assertEquals("no store write", OutboxState.NeedsAttention(Attention.KeyNotOnServer), e.state(id))
        } finally {
            cure.release()
        }
        assertEquals(OutboxState.Waiting(null), e.state(id))
        assertEquals(listOf("afterSend PT0S", "afterSend PT0S"), e.scheduler.calls)
    }

    /** While a manual Retry of an item waits for the scheduler, a cure makes no scheduler call for that item. */
    @Test fun aCureMakesNoSchedulerCallWhileAManualRetryHoldsTheItem() {
        val e = Stopped(Attention.KeyNotOnServer)
        val id = e.ids.single()
        val manual = Held(e.scheduler) { e.actions.retry(id, Attention.KeyNotOnServer) }
        var answer: Boolean? = null
        try {
            e.actions.retryCured()
            assertEquals("no scheduler call", 1, e.scheduler.calls.size)
            assertEquals("no store write", OutboxState.NeedsAttention(Attention.KeyNotOnServer), e.state(id))
        } finally {
            answer = manual.release()
        }
        assertEquals(true, answer)
        assertEquals(OutboxState.Waiting(null), e.state(id))
        assertEquals(listOf("afterSend PT0S", "afterSend PT0S"), e.scheduler.calls)
    }

    /** A second Send again or Retry for an item whose Send again runs answers false at once, with no scheduler call. */
    @Test fun aSecondCallForAnItemInFlightAnswersFalseAtOnce() {
        val e = Stopped(Attention.Uncertain("src/content/post/rain.md"))
        val id = e.ids.single()
        val inner = mutableListOf<Boolean>()
        e.scheduler.onAfterSend = {
            if (e.scheduler.calls.size == 1) {
                inner += e.actions.sendAgain(id)
                inner += e.actions.retry(id, Attention.Uncertain("src/content/post/rain.md"))
                assertEquals(1, e.scheduler.calls.size)
            }
        }
        assertTrue(e.actions.sendAgain(id))
        assertEquals(listOf(false, false), inner)
        assertEquals(OutboxState.Waiting(null), e.state(id))
        assertEquals(listOf("afterSend PT0S", "afterSend PT0S"), e.scheduler.calls)
    }

    /**
     * A batch reports what it saw: when one item threw and the batch is then cancelled before the next, the
     * cancellation is thrown and carries that failure.
     */
    @Test fun aCancellationAfterAFailureCarriesThatFailure() {
        val e = Stopped(Attention.KeyNotOnServer, Attention.KeyNotOnServer)
        e.scheduler.onAfterSend = {
            when (e.scheduler.calls.size) {
                1 -> throw IllegalStateException("the scheduler broke")
                2 -> throw CancellationException("the caller was cancelled")
            }
        }
        val thrown = assertThrows(CancellationException::class.java) { e.actions.retryCured() }
        assertEquals("the caller was cancelled", thrown.message)
        assertEquals(listOf("the scheduler broke"), thrown.suppressed.map { it.message })
        assertTrue(thrown.suppressed.single() is IllegalStateException)
        for (id in e.ids) assertEquals(OutboxState.NeedsAttention(Attention.KeyNotOnServer), e.state(id))
    }
}
