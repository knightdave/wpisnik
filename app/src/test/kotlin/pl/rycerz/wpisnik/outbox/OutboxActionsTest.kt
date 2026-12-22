package pl.rycerz.wpisnik.outbox

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.RecordingScheduler
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.LfsTarget
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.photos.ImportedPhoto
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.repoDir
import pl.rycerz.wpisnik.ui.setup.selectedFolder
import pl.rycerz.wpisnik.outbox.OutboxState.NeedsAttention
import pl.rycerz.wpisnik.outbox.OutboxState.Unfinished
import pl.rycerz.wpisnik.outbox.OutboxState.Waiting
import pl.rycerz.wpisnik.workedExample
import java.io.File
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The real file operations, except that writes fail while [fail] is set. */
private class FailingWrites : OutboxFiles by DiskFiles {
    @Volatile var fail = false

    override fun write(file: File, bytes: ByteArray): Boolean = !fail && DiskFiles.write(file, bytes)
}

class OutboxActionsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val second = 1_000_000_000L
    private var now = 7L * 24 * 3600 * second // a fake elapsed clock; only differences matter
    private val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private val address = "git@git.example.org:ola/blog.git"
    private val author = Identity("Ola Nowak", "ola@example.org")
    private val draft = PostDraft("Rain over the old bridge. The square was empty.\n\n#Bridge\n", "src/content/post", language = "en")
    private val goldenBlob = "0fa3e2d08ae6822a5b8979ff89757196e7fb8c29"
    private val p = "src/content/post/rain-over-the-old-bridge.md"
    private val p2 = "src/content/post/rain-over-the-old-bridge-2.md"
    private val p3 = "src/content/post/rain-over-the-old-bridge-3.md"

    private val dir by lazy { File(tmp.root, "outbox") }
    private val outbox by lazy { Outbox(dir) { now } }
    private val sites by lazy { SiteStore(File(tmp.root, "site")) }
    private val cacheFile by lazy { File(tmp.root, "post-cache.json") }
    private val cache by lazy { PostCache(cacheFile) }
    private val scheduler = RecordingScheduler()
    private val actions by lazy { OutboxActions(outbox, sites, { cache }, scheduler) { time } }

    private fun site(branch: String? = null, resolved: String? = "main", author: Identity? = this.author) =
        Site(address, branch, workedExample, author, resolvedBranch = resolved)

    private fun record(id: String) = File(dir, "$id.json")
    private fun names() = dir.list()!!.sorted()
    private fun state(id: String) = actions.items.value.single { it.id == id }.state
    private fun isRoot() = System.getProperty("user.name") == "root"

    /** What the record of [id] says on disk: absent, unfinished or queued. */
    private fun onDisk(id: String): String {
        val file = record(id)
        if (!file.exists()) return "absent"
        val queued = Json.parseToJsonElement(file.readText()).jsonObject.getValue("queued")
        return if (queued is JsonNull) "unfinished" else "queued"
    }

    /** Every file under the outbox with its exact bytes. */
    private fun tree(): Map<String, String> = dir.walkTopDown().filter { it.isFile }.associate {
        it.relativeTo(dir).path to String(it.readBytes(), Charsets.ISO_8859_1)
    }

    /** Rows of the post cache at [paths], as a refresh would have stored them. */
    private fun cached(vararg paths: String) {
        val rows = paths.map { PostMeta(it, "1".repeat(40), "An older post", "An older post.", null, "en", emptyList(), 0, false) }
        cacheFile.writeText("""{"facts":{},"posts":${Json.encodeToString(rows)}}""")
        assertEquals(paths.toList(), cache.posts().map { it.path })
    }

    @Test fun folderChecksDistinguishARepositoryFromAnUnreadableCache() {
        val site = selectedFolder(sites).copy(author = author)
        assertTrue(sites.create(site))
        val elsewhere = draft.copy(folder = "writing/notes")
        val changed = site.profile.copy(media = site.profile.media.copy(folder = "writing/images"))
        assertFalse(sites.update { it.copy(profile = changed) })
        assertEquals(site, sites.load())
        assertEquals(null, actions.saveDraft(null, elsewhere))
        val id = checkNotNull(actions.saveDraft(null, draft))
        assertEquals(SendOutcome.WriteFailed, actions.send(id, elsewhere))
        assertEquals(Unfinished, state(id))

        // An older edit uses the media rule from when it was opened, even after a settings change.
        val destination = Destination(address, "main")
        val source = PostFile.prepare(changed, draft, time).bytes
        val entry = TreeEntry(p, Publishers.blobId(source), 0x81a4)
        val key = checkNotNull(outbox.revisions.capture(destination, changed, entry, source, listOf(entry)))
        val base = checkNotNull(outbox.revisions.open(key)).post.initial
        val photo = checkNotNull(outbox.photos.save(ImportedPhoto(byteArrayOf(1, 2), "webp")))
        val edit = base.copy(draft = base.draft.copy(photos = listOf(photo)))
        val editing = checkNotNull(outbox.saveEdit(null, key, edit))
        assertEquals(SendOutcome.WriteFailed, actions.sendEdit(editing))
        assertEquals(Unfinished, state(editing))

        // Recreate a conflict queued before the folder became a link.
        assertTrue(outbox.queueEdit(editing, time, destination) is QueueResult.Queued)
        now += 5 * second
        val run = checkNotNull(outbox.beginRun())
        assertEquals(editing, outbox.claim(run, 1, Long.MAX_VALUE).single().id)
        val conflict = Attention.Stale(p, "2".repeat(40), existing = true, actualMode = 0x81a4)
        assertTrue(outbox.attention(run, editing, conflict, clearMark = true))
        outbox.endRun(run)
        assertEquals(SendOutcome.WriteFailed, actions.keepAsNew(editing, conflict, { emptyMap() }) { _, _ -> null })
        assertEquals(NeedsAttention(conflict), state(editing))
        assertTrue(actions.dropMine(editing, conflict))

        // Keep the text and allow settings edits if only the local copy needs repair.
        val ref = repoDir(sites.generationDir(site)).resolve("refs/remotes/origin/main")
        assertTrue(ref.delete())
        val fresh = actions.saveDraft(null, draft.copy(text = "Offline"))
        assertNotNull(fresh)
        assertTrue(sites.update { it.copy(profile = it.profile.copy(siteUrl = "https://example.org/")) })
        assertEquals(SendOutcome.WriteFailed, actions.send(id, draft))
    }

    @Test fun sendSchedulesThenQueues() {
        assertTrue(sites.create(site()))
        val id = actions.saveDraft(null, draft)!!
        val seen = mutableListOf<String>()
        scheduler.onAfterSend = { seen += onDisk(id) }
        assertEquals(SendOutcome.Queued(id, p), actions.send(id, draft))
        assertEquals(listOf("afterSend PT5S", "afterSend PT0S"), scheduler.calls)
        assertEquals(listOf("unfinished", "queued"), seen)
        assertEquals("queued", onDisk(id))
        val item = actions.items.value.single()
        assertEquals(Waiting(now + 5 * second), item.state)
        assertEquals(Queued("Rain over the old bridge", p, time, "post: Rain over the old bridge", Destination(address, "main"),
            attempted = false), item.queued)
        assertTrue(File(dir, "$id/$goldenBlob").isFile)

        // A requested branch wins over the resolved one.
        assertTrue(sites.save(site(branch = "drafts")))
        val other = actions.saveDraft(null, draft)!!
        assertEquals(SendOutcome.Queued(other, p2), actions.send(other, draft))
        assertEquals(Destination(address, "drafts"), actions.items.value.single { it.id == other }.queued!!.destination)
    }

    @Test fun sendSchedulesAgainAfterTheWrite() {
        assertTrue(sites.create(site()))
        val id = actions.saveDraft(null, draft)!!
        val seen = mutableListOf<Triple<Duration, String, OutboxState>>()
        scheduler.onAfterSend = { delay -> seen += Triple(delay, onDisk(id), state(id)) }
        assertEquals(SendOutcome.Queued(id, p), actions.send(id, draft))
        assertEquals(listOf(Triple(Duration.ofSeconds(5), "unfinished", Unfinished),
            Triple(Duration.ZERO, "queued", Waiting(now + 5 * second))), seen)
        scheduler.onAfterSend = {}

        // A refused first call: NotScheduled, and no second call.
        val refused = actions.saveDraft(null, draft)!!
        scheduler.calls.clear()
        scheduler.confirms = false
        assertEquals(SendOutcome.NotScheduled, actions.send(refused, draft))
        assertEquals(listOf("afterSend PT5S"), scheduler.calls)

        // A failed queue write: the first call only.
        scheduler.calls.clear()
        scheduler.confirms = true
        val files = FailingWrites()
        var next = 0x2000L
        val broken = Outbox(File(tmp.root, "broken"), { now }, { "%016x".format(next++) }, files)
        val brokenActions = OutboxActions(broken, sites, { cache }, scheduler) { time }
        val draftId = brokenActions.saveDraft(null, draft)!!
        files.fail = true
        assertEquals(SendOutcome.WriteFailed, brokenActions.send(draftId, draft))
        assertEquals(listOf("afterSend PT5S"), scheduler.calls)
        assertEquals(Unfinished, brokenActions.items.value.single().state)
    }

    @Test fun failedSchedulingLeavesTheDraft() {
        assertTrue(sites.create(site()))
        val id = actions.saveDraft(null, draft)!!
        val before = record(id).readBytes()
        scheduler.confirms = false
        assertEquals(SendOutcome.NotScheduled, actions.send(id, draft))
        assertEquals(listOf("afterSend PT5S"), scheduler.calls)
        assertEquals(Unfinished, state(id))
        assertArrayEquals(before, record(id).readBytes())
        assertEquals(listOf("$id.json"), names())
    }

    @Test fun sendAvoidsCachedPostsAndOtherItems() {
        assertTrue(sites.create(site()))
        cached(p)
        val first = actions.saveDraft(null, draft)!!
        assertEquals(SendOutcome.Queued(first, p2), actions.send(first, draft))
        val second = actions.saveDraft(null, draft)!!
        assertEquals(SendOutcome.Queued(second, p3), actions.send(second, draft))
    }

    @Test fun refusedNoSiteNoAuthor() {
        val empty = draft.copy(text = "#bridge\n")
        val id = actions.saveDraft(null, empty)!!
        val before = tree()

        assertEquals(SendOutcome.NoSite, actions.send(id, empty))
        assertTrue(sites.create(site(branch = null, resolved = null)))
        assertEquals(SendOutcome.NoSite, actions.send(id, empty))
        assertTrue(sites.save(site(author = null)))
        assertEquals(SendOutcome.NoAuthor, actions.send(id, empty))
        assertTrue(sites.save(site()))
        val refused = actions.send(id, empty)
        assertTrue(refused is SendOutcome.Refused)
        assertEquals(PostFile.Problem.Empty, (refused as SendOutcome.Refused).problems.first())

        assertEquals(emptyList<String>(), scheduler.calls)
        assertEquals(before, tree())
        assertEquals(Unfinished, state(id))
    }

    @Test fun unknownOrQueuedIdIsNotADraft() {
        assertTrue(sites.create(site()))
        assertEquals(SendOutcome.NotADraft, actions.send("00000000000000ff", draft))
        assertEquals(emptyList<String>(), names())
        val id = actions.saveDraft(null, draft)!!
        assertEquals(SendOutcome.Queued(id, p), actions.send(id, draft))
        val before = tree()
        assertEquals(SendOutcome.NotADraft, actions.send(id, draft))
        assertEquals(before, tree())
        // Scheduling comes first; the work enqueued for a send that then fails finds nothing and finishes. Only a
        // written record schedules once more.
        assertEquals(listOf("afterSend PT5S", "afterSend PT5S", "afterSend PT0S", "afterSend PT5S"), scheduler.calls)
    }

    @Test fun noFreeNameIsAnOutcome() {
        assertTrue(sites.create(site()))
        cached("src/content/post")
        val id = actions.saveDraft(null, draft)!!
        val before = tree()
        assertEquals(SendOutcome.NoFreeName, actions.send(id, draft))
        assertEquals(listOf("afterSend PT5S"), scheduler.calls)
        assertEquals(Unfinished, state(id))
        assertEquals(before, tree())
    }

    @Test fun writeFailureIsReported() {
        assumeFalse(isRoot())
        assertTrue(sites.create(site()))
        val id = actions.saveDraft(null, draft)!!
        val before = tree()
        assertTrue(dir.setWritable(false))
        try {
            assertEquals(SendOutcome.WriteFailed, actions.send(id, draft))
        } finally {
            dir.setWritable(true)
        }
        assertEquals(listOf("afterSend PT5S"), scheduler.calls)
        assertEquals(Unfinished, state(id))
        assertEquals(before, tree())
        assertEquals(listOf("$id.json"), names())
    }

    @Test fun onlyAConfirmedRetryOfTheDisplayedPhotoRequestGrantsAccess() {
        val original = site()
        assertTrue(sites.create(original))
        val id = actions.saveDraft(null, draft)!!
        assertTrue(actions.send(id, draft) is SendOutcome.Queued)
        val host = "https://photos.example.org"
        val target = LfsTarget(address, "$host/album", host)
        assertTrue(sites.approvedPhotos(original, target, null).isEmpty())
        val reason = Attention.PhotoUpload(LfsProblem.Consent, sites.photoRequest(original, target)!!)
        now += 5 * second
        val run = outbox.beginRun()!!
        try {
            assertEquals(id, outbox.claim(run, 1, Long.MAX_VALUE).single().id)
            assertTrue(outbox.attention(run, id, reason, clearMark = false))
        } finally {
            outbox.endRun(run)
        }
        assertFalse(record(id).readText().contains("/album"))
        assertEquals(NeedsAttention(reason), Outbox(dir) { now }.items.value.single().state)
        scheduler.confirms = false
        assertFalse(actions.allowPhotos(id, reason, null))
        scheduler.confirms = true
        assertFalse(actions.allowPhotos(id, reason.copy(request = reason.request!!.copy(origin = "$host:8443")), null))
        assertTrue(sites.approvedPhotos(original, target, null).isEmpty())
        assertEquals(NeedsAttention(reason), state(id))
        assertTrue(actions.allowPhotos(id, reason, null))
        assertEquals(Waiting(null), state(id))
        assertEquals(setOf(host), sites.approvedPhotos(original, target, null))
        assertFalse(actions.allowPhotos(id, reason, null))
    }

    @Test fun retryAndSendAgainScheduleFirst() {
        assertTrue(sites.create(site()))
        val ids = List(3) { actions.saveDraft(null, draft)!! }
        ids.forEach { assertTrue(actions.send(it, draft) is SendOutcome.Queued) }
        val (refused, uncertain, other) = ids
        now += 5 * second
        val run = outbox.beginRun()!!
        try {
            assertEquals(ids, outbox.claim(run, 10, Long.MAX_VALUE).map { it.id })
            assertTrue(outbox.attention(run, refused, Attention.PushRefused("Posts are closed today"), clearMark = true))
            assertTrue(outbox.attention(run, uncertain, Attention.Uncertain(p2), clearMark = false))
            assertTrue(outbox.attention(run, other, Attention.PushRefused("Posts are closed today"), clearMark = true))
        } finally {
            outbox.endRun(run)
        }
        scheduler.calls.clear()
        val attention = ids.map { state(it) }
        val before = tree()

        scheduler.confirms = false
        assertFalse(actions.retry(refused, Attention.PushRefused("Posts are closed today")))
        assertFalse(actions.sendAgain(uncertain))
        assertEquals(List(2) { "afterSend PT0S" }, scheduler.calls)
        assertEquals(attention, ids.map { state(it) })
        assertEquals(before, tree())

        // Confirmed: the item changes, then a second run is asked for while it is Waiting.
        scheduler.calls.clear()
        scheduler.confirms = true
        val seen = mutableListOf<OutboxState>()
        scheduler.onAfterSend = { seen += state(refused) }
        assertTrue(actions.retry(refused, Attention.PushRefused("Posts are closed today")))
        assertEquals(listOf(attention[0], Waiting(null)), seen)
        assertEquals(listOf(Waiting(null), attention[1], attention[2]), ids.map { state(it) })
        seen.clear()
        scheduler.onAfterSend = { seen += state(uncertain) }
        assertTrue(actions.sendAgain(uncertain))
        assertEquals(listOf(attention[1], Waiting(null)), seen)
        assertEquals(listOf(Waiting(null), Waiting(null), attention[2]), ids.map { state(it) })
        assertEquals(List(4) { "afterSend PT0S" }, scheduler.calls)
        assertTrue(attention[2] is NeedsAttention)
    }

    @Test fun editOpensTheQueuedDraftWithoutScheduling() {
        assertTrue(sites.create(site()))
        val drafts = List(3) { draft.copy(title = "Ferry $it") }
        val ids = drafts.map { actions.saveDraft(null, it)!! }
        ids.zip(drafts).forEach { (id, queued) -> assertTrue(actions.send(id, queued) is SendOutcome.Queued) }
        val (waiting, claimed, attempted) = ids
        now += 5 * second
        val run = outbox.beginRun()!!
        try {
            val claims = outbox.claim(run, 10, Long.MAX_VALUE).associateBy { it.id }
            val mark = claims.getValue(attempted)
            assertNotNull(outbox.markAttempt(run, attempted, Attempt("7".repeat(40), mark.path, mark.blob)))
            assertTrue(outbox.attention(run, attempted, Attention.Failed, clearMark = false))
            outbox.release(run, waiting)
            scheduler.calls.clear()
            val before = tree()

            assertEquals(EditResult.Claimed, actions.edit(claimed))
            assertEquals(EditResult.Attempted, actions.edit(attempted))
            assertEquals(EditResult.Gone, actions.edit("00000000000000ff"))
            assertEquals(before, tree())
            assertEquals(EditResult.Opened(drafts[0]), actions.edit(waiting))
        } finally {
            outbox.endRun(run)
        }
        // Edit takes the item out of the queue: no run is asked for.
        assertEquals(emptyList<String>(), scheduler.calls)
        assertEquals("unfinished", onDisk(waiting))
        assertEquals(Unfinished, state(waiting))
        assertFalse(File(dir, waiting).exists())
        assertEquals(listOf("queued", "queued"), listOf(claimed, attempted).map(::onDisk))
    }

    @Test fun sentIsTheStoresHistory() {
        assertSame(outbox.sent, actions.sent)
        assertTrue(sites.create(site()))
        val id = actions.saveDraft(null, draft)!!
        assertEquals(SendOutcome.Queued(id, p), actions.send(id, draft))
        assertEquals(emptyList<SentEntry>(), actions.sent.value)
        now += 5 * second
        val run = outbox.beginRun()!!
        try {
            outbox.claim(run, 10, Long.MAX_VALUE).single()
            assertTrue(outbox.sent(run, id))
        } finally {
            outbox.endRun(run)
        }
        val entry = actions.sent.value.single()
        assertEquals(p, entry.path)
        assertEquals(Destination(address, "main"), entry.destination)
    }

    @Test fun sendLaterNeedsConfirmationAndKeepsTheDraftIfTheChoiceExpires() {
        var wall = time.toInstant().toEpochMilli()
        val box = Outbox(dir, { now }, now = { wall })
        val api = OutboxActions(box, sites, { cache }, scheduler) { time }
        assertTrue(sites.create(site()))
        val id = api.saveDraft(null, draft)!!
        val saved = tree()
        val at = time.plusHours(2)
        assertSame(SendOutcome.InvalidTime, api.send(id, draft.copy(draft = true), at))
        assertSame(SendOutcome.InvalidTime, api.send(id, draft, time.plusSeconds(59)))
        assertTrue(scheduler.calls.isEmpty())
        scheduler.onAfterSend = { assertEquals("unfinished", onDisk(id)) }
        scheduler.confirms = false
        assertSame(SendOutcome.NotScheduled, api.send(id, draft, at))
        assertEquals(listOf("wake PT2H false"), scheduler.calls)
        assertEquals(saved, tree())
        scheduler.confirms = true
        scheduler.onAfterSend = { wall = at.minusSeconds(59).toInstant().toEpochMilli() }
        assertSame(SendOutcome.InvalidTime, api.send(id, draft, at))
        assertEquals(saved, tree())
        assertTrue(box.onWake(scheduler))
        assertEquals(2, scheduler.calls.size)
    }

    @Test fun anEarlyWakeRearmsAndAStaleOneCannotResurrectAnEditOrDiscard() {
        var wall = time.toInstant().toEpochMilli()
        fun reopen() = Outbox(dir, { now }, now = { wall })
        val box = reopen()
        val api = OutboxActions(box, sites, { cache }, scheduler) { time }
        assertTrue(sites.create(site()))
        val id = api.saveDraft(null, draft)!!
        val at = time.plusHours(2)
        assertEquals(SendOutcome.Queued(id, p), api.send(id, draft, at))
        assertEquals(listOf("wake PT2H false"), scheduler.calls)
        val again = reopen()
        wall -= 3_600_000
        again.recoverDelivery { scheduler }
        assertEquals("wake PT3H false", scheduler.calls.last())
        scheduler.confirms = false
        assertFalse(again.onWake(scheduler))
        scheduler.confirms = true
        assertTrue(again.onWake(scheduler))
        assertEquals("wake PT3H true", scheduler.calls.last())
        assertTrue(scheduler.calls.all { it.startsWith("wake ") })
        wall = at.toInstant().toEpochMilli()
        scheduler.confirms = false
        assertFalse(again.onWake(scheduler))
        assertEquals("afterSend PT0S", scheduler.calls.last())
        scheduler.confirms = true
        again.recoverDelivery { scheduler }
        assertEquals("onAppOpened", scheduler.calls.last())
        assertEquals(EditResult.Opened(draft), again.edit(id))
        scheduler.calls.clear()
        assertTrue(again.onWake(scheduler))
        assertTrue(again.discard(id))
        assertTrue(reopen().onWake(scheduler))
        assertTrue(scheduler.calls.isEmpty())
    }

    @Test fun aWakeRacingConfirmationSeesTheWriteAndCancellationWinsBeforeTheConnectedRun() {
        // The sender sees confirmation time. The racing wake sees its later wall time.
        val due = time.plusHours(2)
        val writer = Thread.currentThread()
        val box = Outbox(dir, { now }, now = {
            (if (Thread.currentThread() === writer) time else due).toInstant().toEpochMilli()
        })
        val api = OutboxActions(box, sites, { cache }, scheduler) { time }
        assertTrue(sites.create(site()))
        val id = api.saveDraft(null, draft)!!
        val entering = CountDownLatch(1)
        val handingOff = CountDownLatch(1)
        val cancelling = CountDownLatch(1)
        val wake = FutureTask {
            entering.countDown()
            box.onWake(scheduler)
        }
        val cancel = FutureTask {
            check(handingOff.await(10, TimeUnit.SECONDS))
            cancelling.countDown()
            box.discard(id)
        }
        scheduler.onAfterSend = { delay ->
            if (delay.isZero) {
                handingOff.countDown()
                check(cancelling.await(10, TimeUnit.SECONDS))
            } else {
                thread { wake.run() }
                check(entering.await(10, TimeUnit.SECONDS))
                assertTrue(Thread.holdsLock(box))
                assertFalse(wake.isDone)
            }
        }
        thread { cancel.run() }
        assertTrue(api.send(id, draft, due) is SendOutcome.Queued)
        assertTrue(wake.get(10, TimeUnit.SECONDS))
        assertTrue(cancel.get(10, TimeUnit.SECONDS))
        assertEquals(listOf("wake PT2H false", "afterSend PT0S"), scheduler.calls)
        assertFalse(box.hasReady())
        assertFalse(Outbox(dir) { now }.hasWaiting())
    }

    @Test fun anOverdueTimerHandsOffBeforeMovingOnToTheNextDeadline() {
        var wall = time.toInstant().toEpochMilli()
        val box = Outbox(dir, { now }, now = { wall })
        val api = OutboxActions(box, sites, { cache }, scheduler) { time }
        assertTrue(sites.create(site()))
        fun schedule(hours: Long) {
            val id = api.saveDraft(null, draft)!!
            assertTrue(api.send(id, draft, time.plusHours(hours)) is SendOutcome.Queued)
        }
        schedule(2)
        schedule(1)
        schedule(3)
        assertEquals(listOf("wake PT2H false", "wake PT1H false", "wake PT1H false"), scheduler.calls)
        scheduler.calls.clear()
        val start = box.wallTime()
        wall += 3_600_000
        scheduler.confirms = false
        assertFalse(box.onWake(scheduler))
        assertEquals(listOf("afterSend PT0S"), scheduler.calls)
        scheduler.calls.clear()
        box.recoverDelivery { scheduler }
        assertEquals(listOf("onAppOpened"), scheduler.calls)
        scheduler.confirms = true
        scheduler.calls.clear()
        assertTrue(box.onWake(scheduler))
        assertEquals(listOf("afterSend PT0S", "wake PT1H true"), scheduler.calls)
        scheduler.calls.clear()
        assertTrue(box.restoreAfterRun(start) { scheduler })
        assertEquals(listOf("afterSend PT0S", "wake PT1H false"), scheduler.calls)
        // The connected run saw the overdue post already. It owns any retry.
        scheduler.calls.clear()
        assertTrue(box.restoreAfterRun(box.wallTime()) { scheduler })
        assertEquals(listOf("wake PT1H false"), scheduler.calls)
    }

    @Test fun aTimerStillHandsOffWhileAnOpportunityHasThePostClaimed() {
        var wall = time.toInstant().toEpochMilli()
        val box = Outbox(dir, { now }, now = { wall })
        val api = OutboxActions(box, sites, { cache }, scheduler) { time }
        assertTrue(sites.create(site()))
        val id = api.saveDraft(null, draft)!!
        assertTrue(api.send(id, draft, time.plusHours(1)) is SendOutcome.Queued)
        wall += 3_600_000L
        now += Outbox.UNDO_WINDOW.toNanos()
        val run = box.beginRun()!!
        assertEquals(id, box.claim(run, 1, Long.MAX_VALUE).single().id)
        scheduler.calls.clear()
        assertTrue(box.onWake(scheduler))
        assertEquals(listOf("afterSend PT0S"), scheduler.calls)
        box.endRun(run)
        assertTrue(box.hasReady())
    }
}
