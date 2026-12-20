package pl.rycerz.wpisnik.ui.composer

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import pl.rycerz.wpisnik.outbox.Outbox
import pl.rycerz.wpisnik.outbox.OutboxActions
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.outbox.SendOutcome
import pl.rycerz.wpisnik.ui.composer.DraftSession.CloseResult
import pl.rycerz.wpisnik.ui.composer.DraftSession.RetryResult
import pl.rycerz.wpisnik.ui.composer.DraftSession.Then
import pl.rycerz.wpisnik.ui.composer.DraftSession.SendResult
import pl.rycerz.wpisnik.workedExample
import java.io.File
import java.time.OffsetDateTime
import kotlin.coroutines.CoroutineContext

/**
 * The io dispatcher of these tests. It marks the code it runs, so a fake can tell that it was called off the main
 * dispatcher, and while [hold] is on (or for the one dispatch after [holdNext]) it keeps dispatches until [release]: a
 * call that waits there is in flight for the code that made it, as a blocked disk write would be.
 */
internal class TestIo(private val inner: CoroutineDispatcher) : DraftLane(inner, inner) {
    private val held = ArrayDeque<Pair<CoroutineContext, Runnable>>()
    private var holding = false
    private var holdOne = false
    val waiting get() = held.size

    /** The live check, the one user of plain, is marked and held here too; the author write goes through the settings queue. */
    override val plain: CoroutineDispatcher get() = this

    fun hold() {
        holding = true
    }

    /** Holds only the next dispatch; later ones run. */
    fun holdNext() {
        holdOne = true
    }

    fun release() {
        holding = false
        while (held.isNotEmpty()) held.removeFirst().let { (context, block) -> inner.dispatch(context, marked(block)) }
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (holding || holdOne) {
            holdOne = false
            held.addLast(context to block)
        } else inner.dispatch(context, marked(block))
    }

    private fun marked(block: Runnable) = Runnable {
        running.set(true)
        try {
            block.run()
        } finally {
            running.set(false)
        }
    }

    companion object {
        private val running = ThreadLocal.withInitial<Boolean> { false }
        /** True inside code this dispatcher runs. */
        val active: Boolean get() = running.get() == true
    }
}

/** Records every call with the virtual time and whether it ran on [TestIo]; saves and discards can be made to fail. */
internal class FakeOutbox(private val now: () -> Long = { 0L }) : ComposerOutbox {
    data class Call(val kind: String, val id: String?, val draft: PostDraft?, val at: Long, val onIo: Boolean)

    val calls = mutableListOf<Call>()
    val drafts = mutableMapOf<String, PostDraft>()
    var failSave: (id: String?) -> Boolean = { false }
    var failDiscard = false
    var sendAnswer: (String, PostDraft) -> SendOutcome = { id, _ -> SendOutcome.Queued(id, "src/content/post/p.md") }
    private var next = 1

    val saves get() = calls.filter { it.kind == "save" }
    val sends get() = calls.filter { it.kind == "send" }

    override fun saveDraft(id: String?, draft: PostDraft): String? {
        calls += Call("save", id, draft, now(), TestIo.active)
        if (failSave(id) || (id != null && id !in drafts)) return null
        val saved = id ?: "d${next++}"
        drafts[saved] = draft
        return saved
    }

    val times = mutableListOf<OffsetDateTime?>()

    override fun send(id: String, draft: PostDraft, dueAt: OffsetDateTime?): SendOutcome {
        times += dueAt
        calls += Call("send", id, draft, now(), TestIo.active)
        return sendAnswer(id, draft)
    }

    override fun discard(id: String): Boolean {
        calls += Call("discard", id, null, now(), TestIo.active)
        return !failDiscard && drafts.remove(id) != null
    }

    override fun draft(id: String): PostDraft? {
        calls += Call("draft", id, null, now(), TestIo.active)
        return drafts[id]
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DraftSessionTest {
    @get:Rule val tmp = TemporaryFolder()

    private val folder = "src/content/post"
    private fun draft(text: String) = PostDraft(text, folder, language = "en")
    private var autoSaveFailures = 0
    private var recoveries = 0

    /** What the editor holds; the session reads it whenever it decides. */
    private var editor = draft("")

    private fun TestScope.newSession(outbox: ComposerOutbox, io: TestIo) =
        DraftSession(outbox, backgroundScope, io, { editor }, onAutoSaveFailed = { autoSaveFailures++ },
            onRecovered = { recoveries++ })

    /** An edit as the view model reports it: the editor changes, then the session is woken. */
    private fun DraftSession.edit(draft: PostDraft) {
        editor = draft
        wake()
    }

    private fun TestScope.testIo() = TestIo(StandardTestDispatcher(testScheduler))

    @Test fun continuousTypingSavesEveryThreeSeconds() = runTest {
        val fake = FakeOutbox { currentTime }
        val session = newSession(fake, testIo())
        session.start(null, draft(""))
        var typed = ""
        repeat(100) {
            typed += "a"
            session.edit(draft(typed))
            runCurrent()
            advanceTimeBy(100)
        }
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(0L, 3_000L, 6_000L, 9_000L, 12_000L), fake.saves.map { it.at })
        // Each save takes the newest revision at its start.
        assertEquals(listOf(1, 31, 61, 91, 100), fake.saves.map { it.draft!!.text.length })
        assertEquals(listOf(null, "d1", "d1", "d1", "d1"), fake.saves.map { it.id })
        assertEquals(100L, session.revision)

        // After a pause the next edit waits for the next tick (decided by looking, nothing armed by the edit).
        advanceTimeBy(4_000)
        session.edit(draft(typed + "b"))
        runCurrent()
        assertEquals(5, fake.saves.size)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(21_000L, fake.saves.last().at)
        assertEquals(typed + "b", fake.saves.last().draft!!.text)
        assertTrue(fake.calls.all { it.onIo })
    }

    @Test fun nothingIsSavedBeforeTheFirstMeaningfulEdit() = runTest {
        val fake = FakeOutbox { currentTime }
        val session = newSession(fake, testIo())
        session.start(null, draft(""))
        session.edit(draft("").copy(folder = "src/content/pleroma"))
        session.edit(draft("   \n").copy(folder = "src/content/pleroma"))
        advanceTimeBy(10_000)
        session.flush()
        runCurrent()
        assertEquals(emptyList<FakeOutbox.Call>(), fake.calls)
        session.edit(draft("   \n").copy(folder = "src/content/pleroma", title = "Bridge"))
        runCurrent()
        assertEquals(listOf(draft("   \n").copy(folder = "src/content/pleroma", title = "Bridge")), fake.saves.map { it.draft })
    }

    @Test fun olderSnapshotNeverOverwritesNewer() = runTest {
        val fake = FakeOutbox { currentTime }
        val io = testIo()
        val session = newSession(fake, io)
        session.start(null, draft(""))
        io.hold()
        session.edit(draft("v1"))
        runCurrent()
        assertEquals(1, io.waiting)                 // the first save is in flight
        advanceTimeBy(3_500)                        // its interval ends while it is still in flight
        session.edit(draft("v2"))
        runCurrent()
        session.flush()
        session.edit(draft("v3"))
        var closed: CloseResult? = null
        session.close { closed = it }
        session.edit(draft("v4"))
        runCurrent()
        assertEquals(1, io.waiting)                 // everything else waits behind the first save
        io.release()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(CloseResult.Closed, closed)
        val texts = fake.saves.map { it.draft!!.text }
        assertEquals(texts.sorted(), texts)         // never an older revision after a newer one
        assertEquals("v1", texts.first())
        assertEquals("v4", texts.last())
        assertEquals(1, fake.saves.count { it.id == null })
        assertEquals(draft("v4"), fake.drafts.getValue("d1"))
    }

    @Test fun aCancelledFinalWriteReleasesTheNextEditor() = runTest {
        val io = testIo()
        val fake = FakeOutbox { currentTime }
        val first = newSession(fake, io)
        first.start(null, draft(""))
        io.holdNext()
        first.edit(draft("Rain"))
        first.finish()
        runCurrent()
        assertEquals(1, io.waiting)
        var loaded = false
        val second = newSession(fake, io)
        second.load { loaded = true }
        runCurrent()
        assertFalse(loaded)
        io.drainingNow().single().cancel()
        io.release()
        runCurrent()
        assertTrue(loaded)
        assertTrue(io.drainingNow().isEmpty())
    }

    @Test fun twoClearsBeforeEitherLoadRunsDoNotBlockTheNextLoad() = runTest {
        val fake = FakeOutbox { currentTime }
        val io = testIo()
        val loaded = mutableListOf<String>()
        // A session whose load (one call on the lane, then the start) is asked for at once, as the view model does.
        fun opened(name: String): DraftSession {
            val session = newSession(fake, io)
            session.load {
                withContext(io) { fake.draft(name) }
                session.start(null, draft(""))
                loaded += name
            }
            return session
        }

        // Both loads, then both clears, then a third session, before the scheduler runs at all.
        val a = opened("A")
        val b = opened("B")
        a.finish()
        b.finish()
        val c = opened("C")
        runCurrent()
        assertEquals(listOf("A", "B", "C"), loaded)
        c.edit(draft("Rain"))                       // the third one is fully open: its first edit is saved
        runCurrent()
        assertEquals(listOf(FakeOutbox.Call("save", null, draft("Rain"), currentTime, true)), fake.saves)

        // The same with each clear right after its own load.
        val d = opened("D")
        d.finish()
        val e = opened("E")
        e.finish()
        opened("F")
        runCurrent()
        assertEquals(listOf("A", "B", "C", "D", "E", "F"), loaded)
    }

    @Test fun flushDuringTheFirstSaveRunsRightAfterIt() = runTest {
        val fake = FakeOutbox { currentTime }
        val io = testIo()
        val session = newSession(fake, io)
        session.start(null, draft(""))
        io.hold()
        session.edit(draft("Rain"))
        runCurrent()
        session.edit(draft(""))                     // cleared while the first save is in flight
        session.flush()
        advanceTimeBy(1_000)
        io.release()
        runCurrent()
        // The held call reaches the outbox at the release. Its answer installs the id, and the flush asked meanwhile
        // saves the cleared draft right after it, not at the end of the interval.
        assertEquals(listOf(Triple(null, "Rain", 1_000L), Triple("d1", "", 1_000L)),
            fake.saves.map { Triple(it.id, it.draft!!.text, it.at) })
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(2, fake.saves.size)
    }

    @Test fun nullForAKnownIdNeverSavesWithNullId() = runTest {
        val fake = FakeOutbox { currentTime }
        val session = newSession(fake, testIo())
        session.start(null, draft(""))
        session.edit(draft("a"))
        runCurrent()
        assertEquals("d1", session.id)
        fake.failSave = { true }
        advanceTimeBy(3_000)
        session.edit(draft("ab"))
        runCurrent()
        assertEquals(2, fake.saves.size)
        assertEquals(1, autoSaveFailures)

        // Automatic saves stop: neither the interval nor going to the background saves again.
        repeat(30) {
            advanceTimeBy(500)
            session.edit(draft("ab" + "c".repeat(it + 1)))
            runCurrent()
        }
        session.flush()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(2, fake.saves.size)

        // Explicit operations still save, always under the known id.
        var retried: RetryResult? = null
        session.retry(Then.Stay) { retried = it }
        runCurrent()
        var closed: CloseResult? = null
        session.close { closed = it }
        runCurrent()
        var sent: SendResult? = null
        session.send(editor) { sent = it }
        runCurrent()
        assertEquals(RetryResult.NotSaved, retried)
        assertEquals(CloseResult.NotSaved, closed)
        assertEquals(SendResult.NotSaved, sent)
        assertEquals(5, fake.saves.size)
        assertTrue(fake.saves.drop(1).all { it.id == "d1" })
        assertEquals(emptyList<FakeOutbox.Call>(), fake.sends)
        assertEquals("d1", session.id)
        assertEquals(0, recoveries)
    }

    @Test fun failedFirstSaveStopsAutosaveAndRetryRepeatsIt() = runTest {
        val fake = FakeOutbox { currentTime }
        val session = newSession(fake, testIo())
        fake.failSave = { true }
        session.start(null, draft(""))
        session.edit(draft("R"))
        runCurrent()
        assertEquals(1, fake.saves.size)
        assertEquals(1, autoSaveFailures)
        assertNull(session.id)
        var typed = "R"
        repeat(100) {
            typed += "a"
            session.edit(draft(typed))
            runCurrent()
            advanceTimeBy(100)
        }
        session.flush()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, fake.saves.size)

        fake.failSave = { false }
        var retried: RetryResult? = null
        session.retry(Then.Stay) { retried = it }
        runCurrent()
        assertEquals(RetryResult.Saved, retried)
        assertEquals(2, fake.saves.size)
        assertEquals(FakeOutbox.Call("save", null, draft(typed), currentTime, true), fake.saves.last())
        assertEquals("d1", session.id)
        assertEquals(1, recoveries)

        // Automatic saves run again, under the new id.
        session.edit(draft(typed + "!"))
        runCurrent()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(3, fake.saves.size)
        assertEquals("d1", fake.saves.last().id)
        assertEquals(draft(typed + "!"), fake.saves.last().draft)
        assertEquals(setOf("d1"), fake.drafts.keys)
    }

    @Test fun retryAfterAFailedFirstSaveIsOnlyOneSave() = runTest {
        val fake = FakeOutbox { currentTime }
        val session = newSession(fake, testIo())
        fake.failSave = { true }
        session.start(null, draft(""))
        session.edit(draft("R"))
        runCurrent()
        var retried: RetryResult? = null
        session.retry(Then.Stay) { retried = it }
        runCurrent()
        assertEquals(RetryResult.NotSaved, retried)
        advanceTimeBy(10_000)
        session.edit(draft("Ra"))
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(2, fake.saves.size)
        assertTrue(fake.saves.all { it.id == null })
    }

    @Test fun sendUsesTheSavedIdAndSnapshot() = runTest {
        val fake = FakeOutbox { currentTime }
        val io = testIo()
        val session = newSession(fake, io)
        session.start(null, draft(""))
        io.hold()
        session.edit(draft("Rain"))
        runCurrent()
        session.edit(draft("Rain over the old bridge."))
        var sent: SendResult? = null
        session.send(editor) { sent = it }
        runCurrent()
        assertNull(sent)
        io.release()
        runCurrent()
        val s = draft("Rain over the old bridge.")
        assertEquals(SendResult.Answered(SendOutcome.Queued("d1", "src/content/post/p.md")), sent)
        assertEquals(listOf(
            FakeOutbox.Call("save", null, draft("Rain"), currentTime, true),
            FakeOutbox.Call("save", "d1", s, currentTime, true),
            FakeOutbox.Call("send", "d1", s, currentTime, true),
        ), fake.calls)

        // The session is over: no timer, flush, close or retry writes for that id again.
        assertTrue(session.over)
        assertNull(session.id)
        session.edit(draft("Rain over the old bridge. Later."))
        session.flush()
        session.close { error("closed after Queued") }
        session.retry(Then.Stay) { error("retried after Queued") }
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(3, fake.calls.size)
    }

    @Test fun anAnswerOtherThanQueuedKeepsTheSession() = runTest {
        val fake = FakeOutbox { currentTime }
        val session = newSession(fake, testIo())
        fake.sendAnswer = { _, _ -> SendOutcome.WriteFailed }
        session.start(null, draft(""))
        session.edit(draft("Rain"))
        var sent: SendResult? = null
        session.send(editor) { sent = it }
        runCurrent()
        assertEquals(SendResult.Answered(SendOutcome.WriteFailed), sent)
        assertFalse(session.over)
        assertEquals("d1", session.id)
        advanceTimeBy(3_000)
        session.edit(draft("Rain again"))
        runCurrent()
        assertEquals(FakeOutbox.Call("save", "d1", draft("Rain again"), currentTime, true), fake.calls.last())
    }

    @Test fun blockedFirstSaveWithEditsWritesOneRecordWithTheFinalText() = runTest {
        val now = 7L * 24 * 3600 * 1_000_000_000L
        val dir = File(tmp.root, "outbox")
        val sites = SiteStore(File(tmp.root, "site"))
        assertTrue(sites.create(Site("git@git.example.org:ola/blog.git", null, workedExample,
            Identity("Ola Nowak", "ola@example.org"), resolvedBranch = "main")))
        val cache = PostCache(File(tmp.root, "post-cache.json"))
        val actions = OutboxActions(Outbox(dir) { now }, sites, { cache }, RecordingScheduler()) {
            OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
        }
        val io = testIo()
        val session = newSession(actions.asComposerOutbox(), io)
        session.start(null, draft(""))
        io.hold()
        var typed = "R"
        session.edit(draft(typed))
        runCurrent()
        repeat(60) {
            typed += "ain"[it % 3]
            session.edit(draft(typed))
            runCurrent()
            advanceTimeBy(100)
        }
        session.flush()
        runCurrent()
        assertEquals(1, io.waiting)
        assertEquals(emptyList<String>(), dir.list()!!.filter { it.endsWith(".json") })
        io.release()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()

        val records = dir.list()!!.filter { it.endsWith(".json") }
        assertEquals(1, records.size)
        val reread = Outbox(dir) { now }.items.value.single()
        assertEquals(records.single(), "${reread.id}.json")
        assertEquals(OutboxState.Unfinished, reread.state)
        assertEquals(draft(typed), reread.draft)
        assertEquals(reread.id, session.id)
    }
}
