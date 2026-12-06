package pl.rycerz.wpisnik.outbox

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.post.PostFile.Layout
import pl.rycerz.wpisnik.outbox.OutboxState.NeedsAttention
import pl.rycerz.wpisnik.outbox.OutboxState.Sending
import pl.rycerz.wpisnik.outbox.OutboxState.Unfinished
import pl.rycerz.wpisnik.outbox.OutboxState.Waiting
import java.io.File
import java.io.IOException
import java.time.OffsetDateTime
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class OutboxTest {
    @get:Rule val tmp = TemporaryFolder()

    private val second = 1_000_000_000L
    private var now = 7L * 24 * 3600 * second // a fake elapsed clock; only differences matter
    private val dir by lazy { File(tmp.root, "outbox") }

    private val bridge = "Rain over the old bridge. The square was empty.\n\n#Bridge\n"
    private val golden = "---\ntitle: \"Rain over the old bridge\"\ndescription: \"Rain over the old bridge. The square was empty.\"\n" +
        "publishDate: \"2026-12-02T13:05:12.000Z\"\ntags: [\"bridge\", \"en\"]\nauthor: \"Ola\"\nlanguage: \"en\"\n---\n\n" +
        "Rain over the old bridge. The square was empty.\n"
    private val goldenBlob = "0fa3e2d08ae6822a5b8979ff89757196e7fb8c29"
    private val p = "src/content/post/rain-over-the-old-bridge.md"
    private val p2 = "src/content/post/rain-over-the-old-bridge-2.md"
    private val p3 = "src/content/post/rain-over-the-old-bridge-3.md"
    private val layout = Layout("src/content/post", "{slug}.md", false)
    private val sentAt = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private val destination = Destination("git@git.example.org:ola/blog.git", "main")
    private val draft = PostDraft(bridge, "src/content/post", language = "en")
    private val fixture = """{"version":1,"id":"0123456789abcdef","seq":1,"draft":{"text":"Rain over the old bridge. The square was empty.\n\n#Bridge\n","folder":"src/content/post","title":null,"description":null,"language":"en","draft":false},"queued":{"title":"Rain over the old bridge","layout":{"folder":"src/content/post","fileName":"{slug}.md","bundle":false},"renderedPath":"src/content/post/rain-over-the-old-bridge.md","path":"src/content/post/rain-over-the-old-bridge.md","sentAt":"2026-12-02T14:05:12+01:00","message":"post: Rain over the old bridge","destination":{"address":"git@git.example.org:ola/blog.git","branch":"main"},"draftRule":null,"files":[{"path":"src/content/post/rain-over-the-old-bridge.md","blob":"0fa3e2d08ae6822a5b8979ff89757196e7fb8c29"}],"attempt":null,"failures":0},"attention":null}"""
    private val all = Long.MAX_VALUE

    private fun open(at: File = dir, newId: (() -> String)? = null): Outbox =
        if (newId == null) Outbox(at) { now } else Outbox(at, { now }, newId)

    private fun prepared(renderedPath: String = p) =
        PostFile.Prepared(layout, renderedPath, golden.encodeToByteArray(), "post: Rain over the old bridge", "Rain over the old bridge", null)

    private fun Outbox.queueDraft(id: String, taken: Collection<String> = emptyList(), at: OffsetDateTime = sentAt, renderedPath: String = p) =
        queue(id, draft, prepared(renderedPath), at, destination, taken)

    /** A new draft queued at once; returns its id. */
    private fun Outbox.queued(at: OffsetDateTime = sentAt, renderedPath: String = p): String {
        val id = saveDraft(null, draft)!!
        assertTrue(queueDraft(id, at = at, renderedPath = renderedPath) is QueueResult.Queued)
        return id
    }

    private fun Outbox.item(id: String) = items.value.single { it.id == id }
    private fun record(id: String, at: File = dir) = File(at, "$id.json")
    private fun payloadDir(id: String, at: File = dir) = File(at, id)
    private fun names(at: File = dir) = at.list()!!.sorted()
    private fun isRoot() = System.getProperty("user.name") == "root"
    private fun File.create(text: String) {
        parentFile!!.mkdirs()
        writeText(text)
    }

    /** Every file and directory under [root] with its exact bytes. */
    private fun tree(root: File): Map<String, String> = root.walkTopDown().filter { it != root }.associate {
        it.relativeTo(root).path to if (it.isDirectory) "/" else String(it.readBytes(), Charsets.ISO_8859_1)
    }

    private fun Claim.fields() = listOf(id, layout, renderedPath, path, message, sentAt, destination, draftRule, attempt, blob, size)

    @Test fun recordMatchesTheFixture() {
        assertEquals(goldenBlob, Publishers.blobId(golden.encodeToByteArray()))
        val o = open { "0123456789abcdef" }
        val id = o.saveDraft(null, draft)
        assertEquals("0123456789abcdef", id)
        assertEquals(QueueResult.Queued(p), o.queueDraft(id!!))
        assertArrayEquals(fixture.encodeToByteArray(), record(id).readBytes())
        assertArrayEquals(golden.encodeToByteArray(), File(payloadDir(id), goldenBlob).readBytes())
        assertEquals(listOf(goldenBlob), names(payloadDir(id)))

        now += 5 * second
        val run = o.beginRun()!!
        o.claim(run, 20, all).single()
        val base = "1".repeat(40)
        assertNotNull(o.markAttempt(run, id, Attempt(base, p, goldenBlob)))
        val marked = fixture.replace("\"attempt\":null", "\"attempt\":{\"base\":\"$base\",\"path\":\"$p\",\"blob\":\"$goldenBlob\"}")
        assertEquals(marked, record(id).readText())
        assertTrue(o.attention(run, id, Attention.PushRefused("Posts are closed today")))
        val refused = marked.replace("\"attention\":null}", "\"attention\":{\"type\":\"push-refused\",\"message\":\"Posts are closed today\"}}")
        assertEquals(refused, record(id).readText())
        assertTrue(refused.endsWith("\"attention\":{\"type\":\"push-refused\",\"message\":\"Posts are closed today\"}}"))
    }

    @Test fun itemsSurviveANewInstance() {
        val o = open()
        val unfinished = o.saveDraft(null, draft.copy(title = "Ferry", draft = true))!!
        val waiting = o.queued()
        val marked = o.queued()
        val attention = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        val claims = o.claim(run, 20, all)
        assertEquals(listOf(waiting, marked, attention), claims.map { it.id })
        val mark = Attempt("2".repeat(40), claims[1].path, claims[1].blob)
        val markedClaim = o.markAttempt(run, marked, mark)!!
        assertTrue(o.attention(run, attention, Attention.KeyChanged("git.example.org", 22)))
        o.release(run, waiting)
        o.release(run, marked)
        o.endRun(run)
        val before = o.items.value
        assertEquals(listOf(unfinished, waiting, marked, attention), before.map { it.id })

        val again = open()
        assertEquals(before, again.items.value)
        assertEquals(listOf(Unfinished, Waiting(null), Waiting(null), NeedsAttention(Attention.KeyChanged("git.example.org", 22))),
            again.items.value.map { it.state })
        assertEquals(0, again.unreadable.value)
        assertNull(again.nanosUntilClaimable())
        assertNull(again.undo(waiting))
        val back = again.beginRun()!!
        val reclaimed = again.claim(back, 20, all)
        assertEquals(listOf(claims[0].fields(), markedClaim.fields()), reclaimed.map { it.fields() })
        assertNull(reclaimed[0].attempt)
        assertEquals(mark, reclaimed[1].attempt)
    }

    @Test fun draftIdsComeFromTheFirstSave() {
        val o = open()
        val id = o.saveDraft(null, draft)!!
        assertTrue(Regex("[0-9a-f]{16}").matches(id))
        assertEquals(id, o.saveDraft(id, draft.copy(text = "Fog over the harbour.\n")))
        assertEquals("Fog over the harbour.\n", o.item(id).draft.text)
        assertEquals(Unfinished, o.item(id).state)
        val unknown = if (id == "fedcba9876543210") "0123456789abcdef" else "fedcba9876543210"
        assertNull(o.saveDraft(unknown, draft))
        assertEquals(QueueResult.NotADraft, o.queueDraft(unknown))
        assertEquals(listOf("$id.json"), names())
        assertEquals(listOf(id), o.items.value.map { it.id })

        assertEquals(QueueResult.Queued(p), o.queueDraft(id))
        assertNull(o.saveDraft(id, draft.copy(text = "Changed after Send.\n")))
        assertEquals(draft, o.item(id).draft)
    }

    @Test fun discardThenStaleQueueCreatesNothing() {
        val o = open()
        val x = o.saveDraft(null, draft)!!
        assertTrue(o.discard(x))
        assertEquals(QueueResult.NotADraft, o.queueDraft(x))
        assertEquals(emptyList<String>(), names())
        assertTrue(o.items.value.isEmpty())

        val y = o.queued()
        assertTrue(o.hasWaiting())
        now += 5 * second
        val run = o.beginRun()!!
        o.claim(run, 20, all).single()
        assertTrue(o.sent(run, y))
        o.endRun(run)
        assertEquals(QueueResult.NotADraft, o.queueDraft(y))
        assertEquals(emptyList<String>(), names())
        assertTrue(o.items.value.isEmpty())
        assertFalse(o.hasWaiting())
        assertTrue(open().items.value.isEmpty())
    }

    @Test fun concurrentQueuesOfOneDraftQueueOnce() {
        val o = open()
        repeat(20) {
            val id = o.saveDraft(null, draft)!!
            val start = CountDownLatch(1)
            val results = Collections.synchronizedList(mutableListOf<QueueResult>())
            val threads = List(2) { thread { start.await(); results += o.queueDraft(id) } }
            start.countDown()
            threads.forEach { it.join(60_000) }
            assertEquals(2, results.size)
            assertEquals(1, results.count { it is QueueResult.Queued })
            assertEquals(1, results.count { it == QueueResult.NotADraft })
            assertEquals(listOf(goldenBlob), names(payloadDir(id)))
            assertTrue(o.discard(id))
        }
        val id = o.saveDraft(null, draft)!!
        val start = CountDownLatch(1)
        val results = Collections.synchronizedList(mutableListOf<QueueResult>())
        val threads = List(2) { thread { start.await(); results += o.queueDraft(id) } }
        start.countDown()
        threads.forEach { it.join(60_000) }
        assertEquals(setOf(QueueResult.Queued(p), QueueResult.NotADraft), results.toSet())
        assertEquals(listOf(id, "$id.json"), names())
        assertEquals(listOf(id), o.items.value.map { it.id })
        assertEquals(listOf(id), open().items.value.map { it.id })
    }

    @Test fun idsNeverReuseLeftovers() {
        val leftover = "aaaaaaaaaaaaaaaa"
        val unreadable = "bbbbbbbbbbbbbbbb"
        val staged = "cccccccccccccccc"
        val fresh = "dddddddddddddddd"
        dir.mkdirs()
        record(unreadable).writeText("{\"version\":2}")
        val ids = ArrayDeque(listOf(leftover, unreadable, staged, fresh))
        val o = open { ids.removeFirst() }
        assertEquals(1, o.unreadable.value)
        // Created after opening, which would remove a payload directory without a record.
        File(payloadDir(leftover), "x").create("kept")
        File(dir, "$staged.json.tmp").writeText("stage")

        assertEquals(fresh, o.saveDraft(null, draft))
        assertTrue(ids.isEmpty())
        assertEquals("{\"version\":2}", record(unreadable).readText())
        assertEquals("kept", File(payloadDir(leftover), "x").readText())
        assertEquals("stage", File(dir, "$staged.json.tmp").readText())
        assertFalse(record(leftover).exists())
        assertEquals(listOf(fresh), o.items.value.map { it.id })
    }

    @Test fun orderFollowsQueueOrder() {
        val o = open()
        val first = o.saveDraft(null, draft)!!
        val later = o.saveDraft(null, draft.copy(text = "Fog over the harbour.\n"))!!
        assertEquals(listOf(first, later), o.items.value.map { it.id })
        assertEquals(QueueResult.Queued("src/content/post/fog.md"), o.queueDraft(later, renderedPath = "src/content/post/fog.md"))
        assertEquals(QueueResult.Queued(p), o.queueDraft(first))
        val items = o.items.value
        assertEquals(listOf(later, first), items.map { it.id })
        assertTrue(items[0].seq < items[1].seq)
        assertEquals(items.map { it.id to it.seq }, open().items.value.map { it.id to it.seq })
    }

    @Test fun queueReservesNames() {
        val o = open()
        val a = o.saveDraft(null, draft)!!
        val b = o.saveDraft(null, draft)!!
        val c = o.saveDraft(null, draft)!!
        assertEquals(QueueResult.Queued(p), o.queueDraft(a))
        assertEquals(QueueResult.Queued(p2), o.queueDraft(b))
        assertEquals(QueueResult.Queued(p3), o.queueDraft(c, taken = listOf(p)))
        assertEquals(listOf(p, p2, p3), o.items.value.map { it.queued!!.path })
        assertEquals(setOf(p2, p3), o.reservedPaths(a))
        assertEquals(setOf(p, p2, p3), o.reservedPaths("0000000000000000"))
    }

    private fun graceRunsOnElapsedTime(at: OffsetDateTime, where: File) {
        val o = open(where)
        val id = o.saveDraft(null, draft)!!
        assertEquals(QueueResult.Queued(p), o.queueDraft(id, at = at))
        val start = now
        assertEquals(Waiting(start + 5 * second), o.item(id).state)
        assertTrue(o.hasWaiting())

        now = start + 4_900_000_000L
        val run = o.beginRun()!!
        assertEquals(emptyList<Claim>(), o.claim(run, 20, all))
        assertEquals(100_000_000L, o.nanosUntilClaimable())
        o.endRun(run)
        assertEquals(draft, o.undo(id))
        assertEquals(Unfinished, o.item(id).state)
        assertNull(o.item(id).queued)
        assertEquals(listOf("$id.json"), names(where))
        assertNull(o.undo(id))

        assertEquals(QueueResult.Queued(p), o.queueDraft(id, at = at))
        val again = now
        now = again + 5 * second
        assertNull(o.undo(id))
        assertNull(o.nanosUntilClaimable())
        val next = o.beginRun()!!
        assertEquals(listOf(id), o.claim(next, 20, all).map { it.id })
        assertEquals(Sending, o.item(id).state)
        assertEquals(at, o.item(id).queued!!.sentAt)
        o.endRun(next)
    }

    @Test fun graceRunsOnElapsedTime() = graceRunsOnElapsedTime(sentAt, dir)

    @Test fun wallClockDoesNotMatter() {
        val wall = OffsetDateTime.now()
        graceRunsOnElapsedTime(wall.minusHours(1), File(tmp.root, "past"))
        graceRunsOnElapsedTime(wall.plusHours(1), File(tmp.root, "future"))
    }

    @Test fun aNewInstanceHasNoGracePeriod() {
        val first = open()
        val id = first.queued()
        assertNotNull((first.item(id).state as Waiting).undoUntil)
        val second = open()
        assertEquals(Waiting(null), second.item(id).state)
        assertNull(second.nanosUntilClaimable())
        assertNull(second.undo(id))
        val run = second.beginRun()!!
        assertEquals(listOf(id), second.claim(run, 20, all).map { it.id })
    }

    @Test fun claimRespectsGraceAndOrderAndBounds() {
        val o = open()
        val ids = List(3) { o.queued() }
        now += 5 * second
        val late = o.queued()
        now += second
        val run = o.beginRun()!!
        assertEquals(ids.take(2), o.claim(run, 2, all).map { it.id })
        assertEquals(listOf(ids[2]), o.claim(run, 20, all).map { it.id })
        assertEquals(emptyList<Claim>(), o.claim(run, 20, all))
        assertEquals(4 * second, o.nanosUntilClaimable())
        assertTrue(o.hasWaiting())
        assertEquals(listOf(Sending, Sending, Sending, Waiting(now + 4 * second)), o.items.value.map { it.state })
        o.endRun(run)

        val size = golden.encodeToByteArray().size.toLong()
        val bounded = o.beginRun()!!
        val one = o.claim(bounded, 20, 1)
        assertEquals(listOf(ids[0]), one.map { it.id })
        assertEquals(size, one.single().size)
        assertEquals(listOf(ids[1], ids[2]), o.claim(bounded, 20, 2 * size).map { it.id })
        o.endRun(bounded)
        assertEquals(late, o.items.value.last().id)
    }

    @Test fun oneRunAtATime() {
        val o = open()
        val first = o.beginRun()!!
        assertNull(o.beginRun())
        o.endRun(first)
        val second = o.beginRun()
        assertNotNull(second)
        assertNull(o.beginRun())
    }

    @Test fun foreignTokensAreRefused() {
        val o = open()
        val id = o.queued()
        now += 5 * second
        val a = o.beginRun()!!
        val claimA = o.claim(a, 20, all).single()
        o.endRun(a)
        assertEquals(Waiting(null), o.item(id).state)
        val b = o.beginRun()!!
        val claimB = o.claim(b, 20, all).single()
        val bytes = record(id).readBytes()

        val refused = listOf<() -> Unit>(
            { o.release(a, id) },
            { o.sent(a, id) },
            { o.attention(a, id, Attention.Failed) },
            { o.repath(a, id, p2) },
            { o.markAttempt(a, id, Attempt("5".repeat(40), p, goldenBlob)) },
            { o.clearAttempt(a, id) },
            { o.countFailure(a, id) },
            { o.payload(a, claimA) },
            { o.claim(a, 20, all) },
            { o.endRun(a) },
        )
        for (call in refused) assertThrows(IllegalStateException::class.java) { call() }
        assertEquals(Sending, o.item(id).state)
        assertArrayEquals(bytes, record(id).readBytes())
        assertNull(o.beginRun())
        assertArrayEquals(golden.encodeToByteArray(), o.payload(b, claimB)!!.single().bytes)
        assertTrue(o.sent(b, id))
        o.endRun(b)
    }

    @Test fun releasedItemCanBeDiscardedNotUndone() {
        val o = open()
        val id = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        o.claim(run, 20, all).single()
        assertFalse(o.discard(id))
        assertNull(o.undo(id))
        o.release(run, id)
        assertEquals(Waiting(null), o.item(id).state)
        assertNull(o.undo(id))
        assertTrue(o.discard(id))
        assertTrue(o.items.value.isEmpty())
        assertEquals(emptyList<String>(), names())
        assertTrue(o.claim(run, 20, all).isEmpty())
    }

    @Test fun repathReturnsTheNewClaim() {
        val o = open()
        val id = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        val claim = o.claim(run, 20, all).single()
        val moved = o.repath(run, id, p2)!!
        assertEquals(p2, moved.path)
        assertEquals(p, moved.renderedPath)
        assertEquals(claim.fields().drop(4), moved.fields().drop(4))
        val payload = o.payload(run, moved)!!.single()
        assertEquals(p2, payload.path)
        assertArrayEquals(golden.encodeToByteArray(), payload.bytes)
        assertEquals(goldenBlob, payload.blobId)
        assertEquals(p2, o.item(id).queued!!.path)
        assertEquals(listOf(goldenBlob), names(payloadDir(id)))
        o.endRun(run)

        val again = open()
        assertEquals(0, again.unreadable.value)
        assertEquals(p2, again.item(id).queued!!.path)
        assertTrue(record(id).readText().contains("\"files\":[{\"path\":\"$p2\",\"blob\":\"$goldenBlob\"}]"))
    }

    @Test fun attemptMarksPersist() {
        val o = open()
        val id = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        val claim = o.claim(run, 20, all).single()
        val mark = Attempt("3".repeat(40), claim.path, claim.blob)
        assertEquals(mark, o.markAttempt(run, id, mark)!!.attempt)

        val second = open()
        val run2 = second.beginRun()!!
        assertEquals(mark, second.claim(run2, 20, all).single().attempt)
        assertNull(second.clearAttempt(run2, id)!!.attempt)
        second.endRun(run2)

        val third = open()
        val run3 = third.beginRun()!!
        assertNull(third.claim(run3, 20, all).single().attempt)
    }

    @Test fun sentRemovesTheRecordFirst() {
        assumeFalse(isRoot())
        val o = open()
        val id = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        o.claim(run, 20, all).single()
        val payload = payloadDir(id)
        assertTrue(payload.setWritable(false))
        try {
            assertTrue(o.sent(run, id))
            assertFalse(record(id).exists())
            assertTrue(File(payload, goldenBlob).exists())
            assertTrue(o.items.value.isEmpty())
        } finally {
            payload.setWritable(true)
        }
        o.endRun(run)
        assertTrue(open().items.value.isEmpty())
        assertFalse(payload.exists())
        assertEquals(emptyList<String>(), names())
    }

    @Test fun damagedPayloadNeedsAttention() {
        val o = open()
        val truncated = o.queued()
        val deleted = o.queued()
        val missing = o.queued()
        val notADirectory = o.queued()
        now += 5 * second
        assertTrue(File(payloadDir(missing), goldenBlob).delete())
        assertTrue(payloadDir(notADirectory).deleteRecursively())
        payloadDir(notADirectory).writeText(golden)
        val run = o.beginRun()!!
        val claims = o.claim(run, 20, all)
        assertEquals(listOf(truncated, deleted), claims.map { it.id })
        assertEquals(NeedsAttention(Attention.Damaged), o.item(missing).state)
        assertEquals(NeedsAttention(Attention.Damaged), o.item(notADirectory).state)
        assertTrue(record(missing).readText().endsWith("\"attention\":{\"type\":\"damaged\"}}"))

        val file = File(payloadDir(truncated), goldenBlob)
        file.writeBytes(file.readBytes().copyOf(10))
        assertNull(o.payload(run, claims[0]))
        assertTrue(File(payloadDir(deleted), goldenBlob).delete())
        assertNull(o.payload(run, claims[1]))
    }

    @Test fun retryActsOnTheSelectedItemOnly() {
        val o = open()
        val a = o.queued()
        val b = o.queued()
        val u = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        val claims = o.claim(run, 20, all)
        assertEquals(1, o.countFailure(run, a))
        assertEquals(2, o.countFailure(run, a))
        assertTrue(o.attention(run, a, Attention.KeyNotOnServer))
        assertTrue(o.attention(run, b, Attention.KeyNotOnServer))
        // Attention ends the claim: release lets go of nothing, other members refuse the item.
        o.release(run, a)
        assertThrows(IllegalStateException::class.java) { o.countFailure(run, a) }
        assertEquals(NeedsAttention(Attention.KeyNotOnServer), o.item(a).state)
        val mark = Attempt("4".repeat(40), claims[2].path, claims[2].blob)
        assertNotNull(o.markAttempt(run, u, mark))
        assertTrue(o.attention(run, u, Attention.Uncertain(claims[2].path)))
        o.endRun(run)

        assertFalse(o.sendAgain(a))
        assertTrue(o.retry(a))
        assertEquals(Waiting(null), o.item(a).state)
        assertEquals(NeedsAttention(Attention.KeyNotOnServer), o.item(b).state)
        assertFalse(o.retry(a))
        assertFalse(o.retry(u))
        assertEquals(NeedsAttention(Attention.Uncertain(claims[2].path)), o.item(u).state)
        assertTrue(o.sendAgain(u))
        assertEquals(Waiting(null), o.item(u).state)
        assertFalse(o.sendAgain(u))

        val again = open()
        assertEquals(o.items.value, again.items.value)
        val run2 = again.beginRun()!!
        val back = again.claim(run2, 20, all)
        assertEquals(listOf(a, u), back.map { it.id })
        assertNull(back[1].attempt)
        assertEquals(1, again.countFailure(run2, a))
        assertFalse(again.retry(a))
    }

    @Test fun failedWritesChangeNothing() {
        assumeFalse(isRoot())
        val o = open()
        val d = o.saveDraft(null, draft)!!
        val q = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        val claim = o.claim(run, 20, all).single()
        assertEquals(q, claim.id)
        // The payload of d can be written, its record cannot.
        assertTrue(payloadDir(d).mkdir())
        val items = o.items.value
        val disk = tree(dir)
        assertTrue(dir.setWritable(false))
        try {
            assertNull(o.saveDraft(null, draft))
            assertNull(o.saveDraft(d, draft.copy(text = "Fog over the harbour.\n")))
            assertEquals(QueueResult.WriteFailed, o.queueDraft(d))
            assertNull(o.repath(run, q, p2))
            assertNull(o.markAttempt(run, q, Attempt("6".repeat(40), p, goldenBlob)))
            assertNull(o.countFailure(run, q))
            assertFalse(o.attention(run, q, Attention.Failed))
            assertFalse(o.sent(run, q))
            assertFalse(o.discard(d))
            assertEquals(items, o.items.value)
            assertEquals(disk, tree(dir))
        } finally {
            dir.setWritable(true)
        }
        assertEquals(Sending, o.item(q).state)
        assertEquals(claim.fields(), o.repath(run, q, p)!!.fields())
        assertEquals(Unfinished, o.item(d).state)
        assertNull(o.undo(d))
        assertEquals(QueueResult.Queued(p2), o.queueDraft(d))
    }

    @Test fun unreadableRecordsKeepTheirFolder() {
        dir.mkdirs()
        fun keep(id: String, json: String) {
            record(id).writeText(json)
            File(payloadDir(id), goldenBlob).create(golden)
        }
        val files = "\"files\":[{\"path\":\"$p\",\"blob\":\"$goldenBlob\"}]"
        keep("0123456789abcdef", fixture.replace("\"version\":1", "\"version\":2"))
        keep("1111111111111111", fixture)
        keep("2222222222222222", fixture.replace("0123456789abcdef", "2222222222222222")
            .replace(files, "\"files\":[{\"path\":\"$p\",\"blob\":\"$goldenBlob\"},{\"path\":\"../x\",\"blob\":\"zz\"}]"))
        val readable = "5555555555555555"
        keep(readable, fixture.replace("0123456789abcdef", readable))
        File(payloadDir(readable), "unlisted").writeText("old")
        File(payloadDir("3333333333333333"), "x").create("orphan")
        File(dir, "4444444444444444.json.tmp").writeText("stage")
        val kept = tree(dir).filterKeys { it.substringBefore('/').substringBefore('.') in setOf("0123456789abcdef", "1111111111111111", "2222222222222222") }
        assertEquals(9, kept.size)

        val o = open()
        assertEquals(3, o.unreadable.value)
        assertEquals(listOf(readable), o.items.value.map { it.id })
        val after = tree(dir)
        assertEquals(kept, after.filterKeys { it in kept })
        assertEquals(kept.keys + setOf("$readable.json", readable, "$readable/$goldenBlob"), after.keys)

        assertFalse(o.discard("1111111111111111"))
        assertNull(o.saveDraft("0123456789abcdef", draft))
        assertEquals(QueueResult.NotADraft, o.queueDraft("2222222222222222"))
        val run = o.beginRun()!!
        assertEquals(listOf(readable), o.claim(run, 20, all).map { it.id })
        o.endRun(run)
        assertEquals(kept, tree(dir).filterKeys { it in kept })
    }

    @Test fun failedListingDeletesNothing() {
        assumeFalse(isRoot())
        dir.mkdirs()
        File(dir, "4444444444444444.json.tmp").writeText("stage")
        File(payloadDir("3333333333333333"), "x").create("orphan")
        assertTrue(dir.setReadable(false))
        val o = try {
            val o = open()
            assertNull(o.saveDraft(null, draft))
            assertTrue(o.hasWaiting())
            val run = o.beginRun()!!
            assertThrows(IOException::class.java) { o.claim(run, 20, all) }
            o.endRun(run)
            o
        } finally {
            dir.setReadable(true)
        }
        assertEquals(setOf("4444444444444444.json.tmp", "3333333333333333", "3333333333333333/x"), tree(dir).keys)
        val id = o.saveDraft(null, draft)!!
        assertEquals(listOf("$id.json"), names())
        assertFalse(o.hasWaiting())
    }
}
