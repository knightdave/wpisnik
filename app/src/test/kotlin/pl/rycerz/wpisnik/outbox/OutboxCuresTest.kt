package pl.rycerz.wpisnik.outbox

import org.junit.Assert.assertEquals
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
}
