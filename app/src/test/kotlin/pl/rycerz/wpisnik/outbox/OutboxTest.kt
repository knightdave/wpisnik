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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.PreparedCommit
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.post.PostFile.Layout
import pl.rycerz.wpisnik.data.ChildRepository
import pl.rycerz.wpisnik.outbox.OutboxState.NeedsAttention
import pl.rycerz.wpisnik.outbox.OutboxState.Sending
import pl.rycerz.wpisnik.outbox.OutboxState.Unfinished
import pl.rycerz.wpisnik.outbox.OutboxState.Waiting
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.OffsetDateTime
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread

/** Thrown by [FaultyFiles] where a test lets the process end: the store runs no further step. */
private class Death : Error("the process ends here")

/**
 * The real file operations with exact failure points, named like "write outbox/<id>.json", "write <id>/<blob>",
 * "delete outbox/<id>.json", "delete <id>/<blob>", "delete outbox/<id>" and "sync". A failed write is atomicWrite's
 * false: the final rename did not happen and the target is as it was.
 */
private class FaultyFiles : OutboxFiles {
    val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
    @Volatile var fail: (String) -> Boolean = { false }
    @Volatile var dieBefore: (String) -> Boolean = { false }
    @Volatile var dieAfter: (String) -> Boolean = { false }
    @Volatile var failList: (Path) -> Boolean = { false }
    @Volatile var onRead: (Path) -> Unit = {}

    private fun op(name: String, action: () -> Boolean): Boolean {
        log += name
        if (dieBefore(name)) throw Death()
        if (fail(name)) return false
        return action().also { if (dieAfter(name)) throw Death() }
    }

    private fun name(path: Path) = "${path.parent.fileName}/${path.fileName}"

    override fun list(dir: Path): List<Path> {
        if (failList(dir)) throw IOException("the test refuses this listing")
        return DiskFiles.list(dir)
    }

    override fun read(file: Path): ByteArray {
        onRead(file)
        return DiskFiles.read(file)
    }

    override fun write(file: File, bytes: ByteArray) = op("write ${name(file.toPath())}") { DiskFiles.write(file, bytes) }
    override fun delete(path: Path) = op("delete ${name(path)}") { DiskFiles.delete(path) }
    override fun sync(dir: File) = op("sync") { DiskFiles.sync(dir) }
}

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

    private var nextId = 0x1000L
    private fun open(at: File = dir, newId: (() -> String)? = null, files: OutboxFiles? = null): Outbox = when {
        newId == null && files == null -> Outbox(at) { now }
        else -> Outbox(at, { now }, newId ?: { "%016x".format(nextId++) }, files ?: DiskFiles)
    }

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
        val o = open(newId = { "0123456789abcdef" })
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
        assertTrue(o.attention(run, id, Attention.PushRefused("Posts are closed today"), clearMark = true))
        // A refused push proves nothing was pushed: the same write clears the mark.
        val refused = fixture.replace("\"attention\":null}", "\"attention\":{\"type\":\"push-refused\",\"message\":\"Posts are closed today\"}}")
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
        assertTrue(o.attention(run, attention, Attention.KeyChanged("git.example.org", 22), clearMark = false))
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
        assertEquals(listOf("sent.json"), names())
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
        val o = open(newId = { ids.removeFirst() })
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
            { o.attention(a, id, Attention.Failed, clearMark = false) },
            { o.repath(a, id, p2) },
            { o.markAttempt(a, id, Attempt("5".repeat(40), p, goldenBlob)) },
            { o.clearAttempt(a, id) },
            { o.countFailure(a, id, 5) },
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
        assertEquals(listOf("sent.json"), names())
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
        assertEquals(1, o.countFailure(run, a, 5))
        assertEquals(2, o.countFailure(run, a, 5))
        assertTrue(o.attention(run, a, Attention.KeyNotOnServer, clearMark = false))
        assertTrue(o.attention(run, b, Attention.KeyNotOnServer, clearMark = false))
        // Attention ends the claim: release lets go of nothing, other members refuse the item.
        o.release(run, a)
        assertThrows(IllegalStateException::class.java) { o.countFailure(run, a, 5) }
        assertEquals(NeedsAttention(Attention.KeyNotOnServer), o.item(a).state)
        val mark = Attempt("4".repeat(40), claims[2].path, claims[2].blob)
        assertNotNull(o.markAttempt(run, u, mark))
        assertTrue(o.attention(run, u, Attention.Uncertain(claims[2].path), clearMark = false))
        o.endRun(run)

        assertFalse(o.sendAgain(a))
        assertTrue(o.retry(a, Attention.KeyNotOnServer))
        assertEquals(Waiting(null), o.item(a).state)
        assertEquals(NeedsAttention(Attention.KeyNotOnServer), o.item(b).state)
        assertFalse(o.retry(a, Attention.KeyNotOnServer))
        assertFalse(o.retry(u, Attention.Uncertain(claims[2].path)))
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
        assertEquals(1, again.countFailure(run2, a, 5))
        assertFalse(again.retry(a, Attention.KeyNotOnServer))
    }

    /**
     * Retry clears only the hold it was asked for: the cause shown when the user pressed Retry, or the one a cure looked
     * at. A cause that changed meanwhile (another kind, or the same kind with other data) stays, and so does the item.
     */
    @Test fun retryClearsOnlyTheExpectedCause() {
        val o = open()
        val other = o.queued()
        val words = o.queued()
        val same = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        o.claim(run, 20, all)
        assertTrue(o.attention(run, other, Attention.SignInRefused, clearMark = false))
        assertTrue(o.attention(run, words, Attention.PushRefused("branch is protected"), clearMark = false))
        assertTrue(o.attention(run, same, Attention.PushRefused("hook declined"), clearMark = false))
        o.endRun(run)
        val before = o.items.value
        assertFalse(o.retry(other, Attention.KeyNotOnServer))
        assertFalse(o.retry(words, Attention.PushRefused("hook declined")))
        assertEquals(before, o.items.value)
        assertTrue(o.retry(same, Attention.PushRefused("hook declined")))
        assertEquals(Waiting(null), o.item(same).state)
        assertEquals(NeedsAttention(Attention.SignInRefused), o.item(other).state)
        assertEquals(NeedsAttention(Attention.PushRefused("branch is protected")), o.item(words).state)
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
            assertNull(o.countFailure(run, q, 5))
            assertFalse(o.attention(run, q, Attention.Failed, clearMark = false))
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

    @Test fun anInterruptedFolderPushKeepsItsOwnReceiptAndCannotBeDiscarded() {
        val files = FaultyFiles()
        val outbox = open(files = files)
        val pin = "1".repeat(40)
        val tip = "2".repeat(40)
        val child = ChildRepository("src", "../writing.git", null, "ssh://git@git.example.org/ola/writing.git",
            null, "main", pin, pin, "saved", "secret", "previous")
        val earlier = outbox.queued(renderedPath = p2)
        now += 5 * second
        val initial = outbox.beginRun()!!
        assertEquals(earlier, outbox.claim(initial, 20, all).single().id)
        assertTrue(outbox.attention(initial, earlier, Attention.Failed, clearMark = false))
        outbox.endRun(initial)
        val id = outbox.saveDraft(null, draft)!!
        files.fail = { it == "sync" }
        assertEquals(QueueResult.WriteFailed, outbox.queue(id, draft, prepared(), sentAt, destination,
            emptyList(), children = listOf(child)))
        files.fail = { false }
        assertEquals(QueueResult.Queued(p), outbox.queue(id, draft, prepared(), sentAt, destination,
            emptyList(), children = listOf(child, child.copy(path = "unused"))))
        val sibling = outbox.saveDraft(null, draft)!!
        assertEquals(QueueResult.Queued(p3), outbox.queue(sibling, draft, prepared(p3), sentAt, destination,
            emptyList(), children = listOf(child)))
        now += 5 * second
        val run = outbox.beginRun()!!
        val claim = outbox.claim(run, 20, all).single()
        assertEquals(listOf("src"), claim.targets.map { it.root })
        assertNull(outbox.repath(run, id, p3))
        // The user can confirm a new host key separately without changing repository identity.
        assertEquals(claim.targets, targetsFor(listOf(child.copy(fingerprint = "confirmed")),
            claim.path, claim.files, claim.change))
        val receipt = PairReceipt("Ola", "ola@example.org", listOf(goldenBlob), listOf(RepositoryStep(pin, tip)))
        val mark = claim.bindPair("3".repeat(40), receipt)
        files.fail = { it == "sync" }
        assertNull(outbox.markAttempt(run, id, mark))
        outbox.endRun(run)
        files.fail = { false }
        assertTrue(outbox.retry(earlier, Attention.Failed))

        val cold = open()
        val next = cold.beginRun()!!
        assertEquals(Waiting(null, behindFolder = true), cold.items.value.single { it.id == sibling }.state)
        assertEquals(mark, cold.claim(next, 20, all).single().attempt)
        assertNull(cold.clearAttempt(next, id))
        val confirmed = claim.bindPair(mark.base, receipt.copy(confirmed = 1))
        assertNotNull(cold.markAttempt(next, id, confirmed))
        assertThrows(IllegalArgumentException::class.java) { cold.markAttempt(next, id, mark) }
        assertTrue(cold.attention(next, id, Attention.Failed, clearMark = true))
        // While the receipt is held a site-only post can pass, but its sibling must wait.
        val ordinary = cold.claim(next, 20, all).single()
        assertEquals(earlier, ordinary.id)
        val commit = PreparedCommit(mark.base, "5".repeat(40), Identity("Ola", "ola@example.org"),
            ordinary.sentAt, ordinary.message, listOf(TreeEntry(p2, goldenBlob, 0x81a4)), emptyList())
        val pending = ordinary.bind(ordinary.attemptOn(mark.base), listOf(goldenBlob), commit)
        assertNotNull(cold.markAttempt(next, earlier, pending))
        assertFalse(cold.hasReady())
        cold.endRun(next)
        assertFalse(cold.discard(id))
        assertFalse(cold.sendAgain(id))
        assertNull(cold.undo(id))
        assertEquals(EditResult.Attempted, cold.edit(id))
        assertTrue(cold.retry(id, Attention.Failed))
        val restarted = open()
        val resume = restarted.beginRun()!!
        assertEquals(pending, restarted.claim(resume, 20, all).single().attempt)
        assertEquals(confirmed, restarted.claim(resume, 20, all).single().attempt)

        val saved = record(id).readText()
        assertTrue(saved.contains("\"version\":6"))
        assertFalse(saved.contains("secret"))
        record(id).writeText(saved.replace(tip, "4".repeat(40)))
        assertEquals(1, open().unreadable.value)
        assertTrue(payloadDir(id).isDirectory)

        record(id).writeText(saved)
        val box = open(files = files)
        val reading = box.posts.value.getValue(id)
        assertTrue(reading.canKeep)
        val published = TreeEntry(p, goldenBlob, 0x81a4)
        val base = box.revisions.capture(destination, pl.rycerz.wpisnik.workedExample, published,
            golden.encodeToByteArray(), listOf(published))!!
        assertEquals(QueueResult.NotADraft, box.queueDelete(base, sentAt, destination))
        assertNull(box.saveEdit(null, base, box.revisions.open(base)!!.post.initial))
        val active = box.beginRun()!!
        assertEquals(earlier, box.claim(active, 20, all).single().id)
        assertEquals(id, box.claim(active, 20, all).single().id)
        assertFalse(box.posts.value.getValue(id).canKeep)
        assertFalse(box.keepCopy(reading, emptyList()))
        box.release(active, id)
        // The post is waiting again, but the original confirmation has expired.
        assertFalse(box.keepCopy(reading, emptyList()))
        val waiting = box.posts.value.getValue(id)
        files.fail = { it == rec(id) }
        assertFalse(box.keepCopy(waiting, emptyList()))
        assertEquals(saved, record(id).readText())
        files.fail = { it == "sync" }
        assertTrue(box.keepCopy(waiting, emptyList()))
        files.fail = { false }
        assertFalse(box.keepCopy(waiting, emptyList()))
        assertEquals(sibling, box.claim(active, 20, all).single().id)
        box.endRun(active)
        val archived = open()
        val copy = archived.posts.value.getValue(id)
        assertNotNull(copy.savedAt)
        assertFalse(copy.canKeep)
        assertEquals(draft, copy.draft)
        assertTrue(archived.items.value.none { it.id == id })
        assertEquals(id, archived.reservedCopy(destination, p))
        assertNull(archived.reservedCopy(destination.copy(branch = "renamed"), p))
        assertTrue(p in archived.reservedPaths(""))
        assertFalse(archived.discard(id))
        assertNull(archived.saveDraft(id, draft))
        assertFalse(archived.retry(id, Attention.Failed))
        assertTrue(record(id).readText().contains("\"version\":8"))
        assertTrue(payloadDir(id).isDirectory)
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

    // Fix round 1

    private fun rec(id: String) = "write outbox/$id.json"
    private fun gone(id: String) = listOf("delete $id/$goldenBlob", "delete outbox/$id")
    private fun fresh(at: File = dir) = open(at)

    @Test fun inlineObserverRequeueKeepsItsPayload() {
        val o = open()
        val id = o.queued()
        var requeued: QueueResult? = null
        val observer = CoroutineScope(Dispatchers.Unconfined).launch {
            o.items.collect { items ->
                if (requeued == null && items.single { it.id == id }.state == Unfinished) requeued = o.queueDraft(id)
            }
        }
        try {
            now += second
            assertEquals(draft, o.undo(id))
        } finally {
            observer.cancel()
        }
        assertEquals(QueueResult.Queued(p), requeued)
        assertEquals(Waiting(now + 5 * second), o.item(id).state)
        val again = fresh()
        val run = again.beginRun()!!
        val claim = again.claim(run, 20, all).single()
        assertArrayEquals(golden.encodeToByteArray(), again.payload(run, claim)!!.single().bytes)
    }

    @Test fun marksMustFitTheirItem() {
        val o = open()
        val id = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        val claim = o.claim(run, 20, all).single()
        val base = "7".repeat(40)
        for (bad in listOf(Attempt("not a commit", p, goldenBlob), Attempt("A".repeat(40), p, goldenBlob), Attempt(base, p2, goldenBlob),
            Attempt(base, p, "1".repeat(40)))) {
            assertThrows(bad.toString(), IllegalArgumentException::class.java) { o.markAttempt(run, id, bad) }
        }
        assertTrue(record(id).readText().contains("\"attempt\":null"))
        val mark = Attempt(base, claim.path, claim.blob)
        assertEquals(mark, o.markAttempt(run, id, mark)!!.attempt)
        assertThrows(IllegalStateException::class.java) { o.repath(run, id, p2) }
        assertEquals(p, o.item(id).queued!!.path)
        assertNull(o.clearAttempt(run, id)!!.attempt)
        assertEquals(p2, o.repath(run, id, p2)!!.path)
        assertThrows(IllegalArgumentException::class.java) { o.markAttempt(run, id, mark) }
        assertEquals(p2, o.markAttempt(run, id, Attempt(base, p2, goldenBlob))!!.attempt!!.path)
    }

    @Test fun eachRecordRuleIsCheckedAlone() {
        val id = "0123456789abcdef"
        val files = "\"files\":[{\"path\":\"$p\",\"blob\":\"$goldenBlob\"}]"
        val base = "8".repeat(40)
        val mark = "\"attempt\":{\"base\":\"$base\",\"path\":\"$p\",\"blob\":\"$goldenBlob\"}"
        val marked = fixture.replace("\"attempt\":null", mark)
        val draftOnly = fixture.substringBefore(",\"queued\":")
        val cases = listOf(
            Triple("the fixture", fixture, true),
            Triple("a valid mark", marked, true),
            Triple("the repository root as folder", fixture.replace("\"layout\":{\"folder\":\"src/content/post\"", "\"layout\":{\"folder\":\"\""), true),
            Triple("a draft", "$draftOnly,\"queued\":null,\"attention\":null}", true),
            Triple("an invalid path alone", fixture.replace(files,
                "\"files\":[{\"path\":\"$p\",\"blob\":\"$goldenBlob\"},{\"path\":\"../x\",\"blob\":\"$goldenBlob\"}]"), false),
            Triple("an invalid blob alone", fixture.replace(files,
                "\"files\":[{\"path\":\"$p\",\"blob\":\"$goldenBlob\"},{\"path\":\"src/content/post/cover.webp\",\"blob\":\"zz\"}]"), false),
            Triple("an empty folder segment", fixture.replace("\"layout\":{\"folder\":\"src/content/post\"", "\"layout\":{\"folder\":\"src//post\""), false),
            Triple("a mark with a short base", marked.replace(base, base.drop(1)), false),
            Triple("a mark on another path", marked.replace(mark, mark.replace(p, p2)), false),
            Triple("a mark with another blob", marked.replace(mark, mark.replace(goldenBlob, "1".repeat(40))), false),
            Triple("attention on a draft", "$draftOnly,\"queued\":null,\"attention\":{\"type\":\"failed\"}}", false),
            Triple("a record over 1 MiB", fixture + " ".repeat(1 shl 20), false),
        )
        for ((index, case) in cases.withIndex()) {
            val (name, json, readable) = case
            val where = File(tmp.root, "case-$index")
            record(id, where).create(json)
            File(payloadDir(id, where), goldenBlob).create(golden)
            val before = tree(where)
            val o = open(where)
            assertEquals(name, if (readable) 0 else 1, o.unreadable.value)
            assertEquals(name, if (readable) listOf(id) else emptyList<String>(), o.items.value.map { it.id })
            if (!readable) {
                assertEquals(name, before, tree(where))
                assertEquals(name, 1, open(where).unreadable.value)
                assertEquals(name, before, tree(where))
            }
        }
    }

    @Test fun oversizedRecordsAreNotWritten() {
        val o = open()
        assertNull(o.saveDraft(null, draft.copy(text = "a".repeat(1 shl 20))))
        assertEquals(emptyList<String>(), names())
        val id = o.saveDraft(null, draft)!!
        assertNull(o.saveDraft(id, draft.copy(text = "a".repeat(1 shl 20))))
        assertEquals(draft, fresh().item(id).draft)
    }

    @Test fun directoriesNamedLikeRecordsAreKept() {
        val id = "0123456789abcdef"
        File(File(dir, "$id.json"), "inside").create("kept")
        File(payloadDir(id), goldenBlob).create(golden)
        File(File(dir, "notes"), "x").create("not a payload folder")
        File(payloadDir("3333333333333333"), "x").create("orphan")
        val kept = tree(dir).filterKeys { !it.startsWith("3333333333333333") }
        repeat(2) {
            val o = open()
            assertEquals(1, o.unreadable.value)
            assertTrue(o.items.value.isEmpty())
            assertEquals(kept, tree(dir))
        }
    }

    @Test fun marksAreDurableBeforePublish() {
        val f = FaultyFiles()
        val o = open(files = f)
        val id = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        val claim = o.claim(run, 20, all).single()
        val mark = Attempt("9".repeat(40), claim.path, claim.blob)
        f.log.clear()
        assertEquals(mark, o.markAttempt(run, id, mark)!!.attempt)
        assertEquals(listOf(rec(id), "sync"), f.log)
        assertNull(o.clearAttempt(run, id)!!.attempt)

        // The rename happened, the sync did not: a storage failure, and memory says what the disk says.
        f.fail = { it == "sync" }
        assertNull(o.markAttempt(run, id, mark))
        f.fail = { false }
        o.endRun(run)
        val next = o.beginRun()!!
        assertEquals(mark, o.claim(next, 20, all).single().attempt)
        o.endRun(next)
        val again = fresh()
        val back = again.beginRun()!!
        assertEquals(mark, again.claim(back, 20, all).single().attempt)

        // A failed write changes nothing.
        f.fail = { it == rec(id) }
        val third = o.beginRun()!!
        o.claim(third, 20, all).single()
        assertNull(o.markAttempt(third, id, Attempt("c".repeat(40), claim.path, claim.blob)))
        o.endRun(third)
        val fourth = o.beginRun()!!
        assertEquals(mark, o.claim(fourth, 20, all).single().attempt)
    }

    @Test fun stopsAreSyncedBeforeCleanupAndPublish() {
        for (operation in listOf("undo", "discard", "sent", "attention", "damaged")) for (syncFails in listOf(false, true)) {
            val label = "$operation, sync fails: $syncFails"
            val f = FaultyFiles()
            val where = File(File(tmp.root, "sync-$operation-$syncFails"), "outbox")
            val o = open(where, files = f)
            val id = o.queued()
            if (operation != "undo") now += 5 * second
            val run = o.beginRun()!!
            if (operation == "sent" || operation == "attention") o.claim(run, 20, all).single()
            if (operation == "damaged") assertTrue(File(payloadDir(id, where), goldenBlob).delete())
            val seen = Collections.synchronizedList(mutableListOf<List<String>>())
            val observer = CoroutineScope(Dispatchers.Unconfined).launch { o.items.drop(1).collect { seen += f.log.toList() } }
            try {
                f.fail = { syncFails && it == "sync" }
                f.log.clear()
                val expected = when (operation) {
                    "undo" -> listOf(rec(id), "sync") + gone(id) to (o.undo(id) == draft)
                    "discard" -> listOf("delete outbox/$id.json", "sync") + gone(id) to o.discard(id)
                    "sent" -> listOf("write outbox/sent.json", "delete outbox/$id.json", "sync") + gone(id) to o.sent(run, id)
                    "attention" -> listOf(rec(id), "sync") to o.attention(run, id, Attention.KeyNotOnServer, clearMark = false)
                    else -> listOf(rec(id), "sync") to o.claim(run, 20, all).isEmpty()
                }
                assertTrue(label, expected.second)
                assertEquals(label, expected.first, f.log)
                // Every state the operation published came after all of its file operations, the sync included.
                assertTrue(label, seen.isNotEmpty() && seen.all { it == expected.first })
            } finally {
                observer.cancel()
            }
            o.endRun(run)
            val states = when (operation) {
                "undo" -> listOf(Unfinished)
                "discard", "sent" -> emptyList()
                "attention" -> listOf(NeedsAttention(Attention.KeyNotOnServer))
                else -> listOf(NeedsAttention(Attention.Damaged))
            }
            assertEquals(label, states, fresh(where).items.value.map { it.state })
        }
    }
    @Test fun eachBoundaryReadsBackConsistently() {
        var case = 0
        fun store(files: FaultyFiles): Pair<Outbox, File> {
            val where = File(File(tmp.root, "boundary-${case++}"), "outbox")
            return open(where, files = files) to where
        }
        fun dies(block: () -> Unit) = assertThrows(Death::class.java) { block() }

        // Queue: the payload is written, the record is not.
        FaultyFiles().let { f ->
            val (o, where) = store(f)
            val id = o.saveDraft(null, draft)!!
            f.dieBefore = { it == rec(id) }
            dies { o.queueDraft(id) }
            val again = fresh(where)
            assertEquals(Unfinished, again.item(id).state)
            assertEquals(listOf("$id.json"), names(where))
        }
        // Queue: the record is written; the new store has no grace period.
        FaultyFiles().let { f ->
            val (o, where) = store(f)
            val id = o.saveDraft(null, draft)!!
            f.dieAfter = { it == rec(id) }
            dies { o.queueDraft(id) }
            assertEquals(Waiting(null), fresh(where).item(id).state)
        }
        // Undo: a failed write keeps it queued, here and after a restart.
        FaultyFiles().let { f ->
            val (o, where) = store(f)
            val id = o.queued()
            f.fail = { it == rec(id) }
            assertNull(o.undo(id))
            assertEquals(Waiting(now + 5 * second), o.item(id).state)
            assertEquals(Waiting(null), fresh(where).item(id).state)
            assertEquals(listOf(goldenBlob), names(payloadDir(id, where)))
            f.fail = { false }
            assertEquals(draft, o.undo(id))
        }
        // Undo: the record is Unfinished and synced, the payload is not yet removed.
        FaultyFiles().let { f ->
            val (o, where) = store(f)
            val id = o.queued()
            f.dieBefore = { it == "delete $id/$goldenBlob" }
            dies { o.undo(id) }
            assertEquals(Unfinished, fresh(where).item(id).state)
            assertEquals(listOf("$id.json"), names(where))
        }
        // Discard and sent: the record is deleted, the payload is not yet removed.
        for (viaSent in listOf(false, true)) FaultyFiles().let { f ->
            val (o, where) = store(f)
            val id = o.queued()
            now += 5 * second
            val run = o.beginRun()!!
            if (viaSent) o.claim(run, 20, all)
            f.dieBefore = { it == "delete $id/$goldenBlob" }
            dies { if (viaSent) o.sent(run, id) else o.discard(id) }
            assertTrue(fresh(where).items.value.isEmpty())
            assertEquals(listOfNotNull("sent.json".takeIf { viaSent }), names(where))
        }
        // Mark and attention: written before the process ended.
        for (viaAttention in listOf(false, true)) FaultyFiles().let { f ->
            val (o, where) = store(f)
            val id = o.queued()
            now += 5 * second
            val run = o.beginRun()!!
            val claim = o.claim(run, 20, all).single()
            val mark = Attempt("d".repeat(40), claim.path, claim.blob)
            f.dieAfter = { it == rec(id) }
            dies { if (viaAttention) o.attention(run, id, Attention.NoAuthor, clearMark = false) else o.markAttempt(run, id, mark) }
            val again = fresh(where)
            if (viaAttention) {
                assertEquals(NeedsAttention(Attention.NoAuthor), again.item(id).state)
            } else {
                val back = again.beginRun()!!
                assertEquals(mark, again.claim(back, 20, all).single().attempt)
            }
        }
        // A failed Damaged marking after an earlier claim gives that claim back.
        FaultyFiles().let { f ->
            val (o, where) = store(f)
            val first = o.queued()
            val broken = o.queued()
            now += 5 * second
            assertTrue(File(payloadDir(broken, where), goldenBlob).delete())
            f.fail = { it == rec(broken) }
            val run = o.beginRun()!!
            assertThrows(IOException::class.java) { o.claim(run, 20, all) }
            assertEquals(listOf(Waiting(null), Waiting(null)), o.items.value.map { it.state })
            assertEquals(listOf(Waiting(null), Waiting(null)), fresh(where).items.value.map { it.state })
            f.fail = { false }
            assertEquals(listOf(first), o.claim(run, 20, all).map { it.id })
            assertEquals(NeedsAttention(Attention.Damaged), fresh(where).item(broken).state)
        }
        // Repath and failure counts: a failed write keeps the old record.
        FaultyFiles().let { f ->
            val (o, where) = store(f)
            val id = o.queued()
            now += 5 * second
            val run = o.beginRun()!!
            o.claim(run, 20, all)
            f.fail = { it == rec(id) }
            assertNull(o.repath(run, id, p2))
            assertNull(o.countFailure(run, id, 5))
            f.fail = { false }
            assertEquals(p, fresh(where).item(id).queued!!.path)
            assertEquals(1, o.countFailure(run, id, 5))
        }
    }

    @Test fun payloadReadDoesNotHoldTheLock() {
        val f = FaultyFiles()
        val o = open(files = f)
        val id = o.queued()
        val other = o.saveDraft(null, draft)!!
        now += 5 * second
        val run = o.beginRun()!!
        val claim = o.claim(run, 20, all).single()
        val reading = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        f.onRead = { if (it.fileName.toString() == goldenBlob) { reading.countDown(); proceed.await(60, SECONDS) } }
        var payload: List<Payload>? = null
        val reader = thread { payload = o.payload(run, claim) }
        try {
            assertTrue(reading.await(60, SECONDS))
            val done = CountDownLatch(1)
            thread {
                o.saveDraft(other, draft.copy(text = "Fog over the harbour.\n"))
                o.discard(other)
                o.saveDraft(null, draft)
                o.hasWaiting()
                done.countDown()
            }
            assertTrue("other operations wait for the payload read", done.await(10, SECONDS))
        } finally {
            proceed.countDown()
            reader.join(60_000)
        }
        assertArrayEquals(golden.encodeToByteArray(), payload!!.single().bytes)
        assertEquals(id, claim.id)
    }

    @Test fun markedItemWithoutItsPayloadIsStillClaimed() {
        val o = open()
        val id = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        val claim = o.claim(run, 20, all).single()
        val mark = Attempt("a".repeat(40), claim.path, claim.blob)
        assertNotNull(o.markAttempt(run, id, mark))
        o.endRun(run)
        assertTrue(payloadDir(id).deleteRecursively())

        val again = fresh()
        val next = again.beginRun()!!
        val back = again.claim(next, 20, all).single()
        assertEquals(mark, back.attempt)
        assertEquals(0L, back.size)
        assertEquals(Sending, again.item(id).state)
        assertNull(again.payload(next, back))
        assertTrue(again.sent(next, id))
    }

    @Test fun attentionStoresTheReasonAndTheSendersMarkChoiceInOneWrite() {
        val f = FaultyFiles()
        val o = open(files = f)
        val reasons = listOf(Attention.Uncertain(p), Attention.PushRefused("Posts are closed today"), Attention.Stale(p, null),
            Attention.ReadOnly, Attention.KeyNotOnServer, Attention.OtherDestination, Attention.Failed)
        for (reason in reasons) for (clearMark in listOf(false, true)) {
            val label = "$reason, clearMark = $clearMark"
            val id = o.queued()
            now += 5 * second
            val run = o.beginRun()!!
            val claim = o.claim(run, 20, all).single()
            assertNotNull(o.markAttempt(run, id, Attempt("b".repeat(40), claim.path, claim.blob)))
            f.log.clear()
            if (reason is Attention.Uncertain && clearMark) {
                // Uncertain is a mark that could not be reconciled: clearing it is refused and changes nothing.
                val bytes = record(id).readBytes()
                assertThrows(label, IllegalArgumentException::class.java) { o.attention(run, id, reason, clearMark = true) }
                assertEquals(label, emptyList<String>(), f.log)
                assertArrayEquals(label, bytes, record(id).readBytes())
                assertEquals(label, Sending, o.item(id).state)
            } else {
                assertTrue(label, o.attention(run, id, reason, clearMark))
                assertEquals(label, listOf(rec(id), "sync"), f.log)
                assertEquals(label, !clearMark, record(id).readText().contains("\"attempt\":{\"base\""))
                assertEquals(label, NeedsAttention(reason), o.item(id).state)
            }
            o.endRun(run)
            assertTrue(o.discard(id))
        }
    }

    @Test fun countFailureAtTheLimitParksTheItemInOneWrite() {
        val f = FaultyFiles()
        val o = open(files = f)
        val id = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        val claim = o.claim(run, 20, all).single()
        val mark = Attempt("c".repeat(40), claim.path, claim.blob)
        assertNotNull(o.markAttempt(run, id, mark))
        for (n in 1..4) {
            assertEquals(n, o.countFailure(run, id, 5))
            assertEquals(Sending, o.item(id).state)
        }
        // A failed write at the limit changes neither the count nor the state, and the claim stays.
        val before = record(id).readBytes()
        f.fail = { it == rec(id) }
        assertNull(o.countFailure(run, id, 5))
        assertArrayEquals(before, record(id).readBytes())
        assertEquals(Sending, o.item(id).state)
        f.fail = { false }
        f.log.clear()
        assertEquals(5, o.countFailure(run, id, 5))
        // One record write holds the count and Failed; the folder is synced as for any attention.
        assertEquals(listOf(rec(id), "sync"), f.log)
        assertEquals(NeedsAttention(Attention.Failed), o.item(id).state)
        val text = record(id).readText()
        assertTrue(text.contains("\"failures\":5"))
        assertTrue(text.contains("\"attention\":{\"type\":\"failed\"}"))
        // The claim is over; the mark stays for the next run to reconcile.
        assertThrows(IllegalStateException::class.java) { o.countFailure(run, id, 5) }
        o.endRun(run)
        val again = fresh()
        assertEquals(NeedsAttention(Attention.Failed), again.item(id).state)
        assertTrue(again.retry(id, Attention.Failed))
        val next = again.beginRun()!!
        assertEquals(mark, again.claim(next, 20, all).single().attempt)
        again.endRun(next)
    }

    @Test fun attentionAndTheFailureLimitStopTheSameWay() {
        val f = FaultyFiles()
        val o = open(files = f)
        val held = o.queued()
        val counted = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        o.claim(run, 20, all)
        repeat(4) { assertEquals(it + 1, o.countFailure(run, counted, 5)) }
        // File operations and notifications go into one list, in the order they happen.
        val watched = arrayOf(held, counted)
        val observer = CoroutineScope(Dispatchers.Unconfined).launch {
            o.items.drop(1).collect { items ->
                for (id in watched) if (items.single { it.id == id }.state == NeedsAttention(Attention.Failed)) f.log += "notify $id"
            }
        }
        /** The events of one call, with the item's id taken out and earlier stops left aside. */
        fun events(id: String, call: () -> Unit): List<String> {
            f.log.clear()
            call()
            return f.log.filter { !it.startsWith("notify ") || it == "notify $id" }.map { it.replace(id, "<id>") }
        }
        val stopped = try {
            events(held) { assertTrue(o.attention(run, held, Attention.Failed, clearMark = false)) } to
                events(counted) { assertEquals(5, o.countFailure(run, counted, 5)) }
        } finally {
            observer.cancel()
        }
        // The record write, then the folder sync, then one notification that already shows the item stopped.
        assertEquals(listOf("write outbox/<id>.json", "sync", "notify <id>"), stopped.first)
        assertEquals(stopped.first, stopped.second)
        // Both claims are over.
        for (id in listOf(held, counted)) assertThrows(IllegalStateException::class.java) { o.attention(run, id, Attention.Failed, false) }
        o.endRun(run)
    }

    @Test fun markStaysUnlessTheSenderClearsIt() {
        val o = open()
        val kept = o.queued()
        val cleared = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        val claims = o.claim(run, 20, all)
        val marks = claims.map { Attempt("e".repeat(40), it.path, it.blob) }
        for ((claim, mark) in claims.zip(marks)) assertNotNull(o.markAttempt(run, claim.id, mark))
        // Read-only after an answer that was lost: the push may have landed, so the sender keeps the mark.
        assertTrue(o.attention(run, kept, Attention.ReadOnly, clearMark = false))
        assertTrue(o.attention(run, cleared, Attention.ReadOnly, clearMark = true))
        o.endRun(run)

        val again = fresh()
        assertEquals(listOf(NeedsAttention(Attention.ReadOnly), NeedsAttention(Attention.ReadOnly)), again.items.value.map { it.state })
        assertTrue(again.retry(kept, Attention.ReadOnly))
        assertTrue(again.retry(cleared, Attention.ReadOnly))
        val next = again.beginRun()!!
        val back = again.claim(next, 20, all)
        assertEquals(listOf(kept, cleared), back.map { it.id })
        assertEquals(marks[0], back[0].attempt)
        assertNull(back[1].attempt)
    }

    @Test fun queuedRecordsLeaveRoomForTheMark() {
        val limit = (1 shl 20) - 64 * 1024
        val id = "0123456789abcdef"
        fun at(name: String) = File(File(tmp.root, name), "outbox")
        fun store(name: String) = open(at(name), newId = { id })
        fun text(length: Int) = draft.copy(text = "a".repeat(length))
        // Each letter of the text adds one byte to the record, drafted or queued.
        val probe = store("probe")
        assertEquals(id, probe.saveDraft(null, text(10)))
        val largestDraft = 10 + limit - record(id, at("probe")).length().toInt()
        assertEquals(QueueResult.Queued(p), probe.queue(id, text(10), prepared(), sentAt, destination, emptyList()))
        val largestQueued = 10 + limit - record(id, at("probe")).length().toInt()

        // The largest record queue accepts is marked, read back and stopped with a long refusal that needs escaping.
        val big = store("big")
        assertEquals(id, big.saveDraft(null, text(largestQueued)))
        assertEquals(QueueResult.Queued(p), big.queue(id, text(largestQueued), prepared(), sentAt, destination, emptyList()))
        assertEquals(limit.toLong(), record(id, at("big")).length())
        now += 5 * second
        val run = big.beginRun()!!
        val claim = big.claim(run, 20, all).single()
        val mark = Attempt("f".repeat(40), claim.path, claim.blob)
        assertEquals(mark, big.markAttempt(run, id, mark)!!.attempt)
        big.endRun(run)
        val again = open(at("big"))
        assertEquals(0, again.unreadable.value)
        val next = again.beginRun()!!
        assertEquals(mark, again.claim(next, 20, all).single().attempt)
        val refusal = "\"\\\u0001\n".repeat(500)
        assertEquals(2000, refusal.length)
        assertTrue(again.attention(next, id, Attention.PushRefused(refusal), clearMark = false))
        assertTrue(record(id, at("big")).length() > limit + 6000)
        assertEquals(NeedsAttention(Attention.PushRefused(refusal)), open(at("big")).item(id).state)

        // One byte more: queue refuses, the item stays Unfinished, no payload folder.
        val over = store("over")
        assertEquals(id, over.saveDraft(null, text(largestQueued + 1)))
        assertEquals(QueueResult.WriteFailed, over.queue(id, text(largestQueued + 1), prepared(), sentAt, destination, emptyList()))
        assertEquals(Unfinished, over.item(id).state)
        assertEquals(listOf("$id.json"), names(at("over")))
        assertEquals(Unfinished, open(at("over")).item(id).state)

        // The same boundary for saveDraft, creating and rewriting.
        val drafts = store("drafts")
        assertEquals(id, drafts.saveDraft(null, text(largestDraft)))
        assertEquals(limit.toLong(), record(id, at("drafts")).length())
        assertNull(drafts.saveDraft(id, text(largestDraft + 1)))
        assertEquals(limit.toLong(), record(id, at("drafts")).length())
        assertNull(store("drafts-over").saveDraft(null, text(largestDraft + 1)))
        assertEquals(emptyList<String>(), names(at("drafts-over")))
    }

    @Test fun queueWritesOnlyIntoARealPayloadFolder() {
        val o = open()
        // A link to a folder elsewhere, where the payload folder belongs.
        val linked = o.saveDraft(null, draft)!!
        val elsewhere = tmp.newFolder("elsewhere")
        Files.createSymbolicLink(payloadDir(linked).toPath(), elsewhere.toPath())
        assertEquals(QueueResult.WriteFailed, o.queueDraft(linked))
        assertEquals(Unfinished, o.item(linked).state)
        assertEquals(emptyList<String>(), names(elsewhere))
        // A regular file where the payload folder belongs.
        val blocked = o.saveDraft(null, draft)!!
        payloadDir(blocked).writeText("not a folder")
        assertEquals(QueueResult.WriteFailed, o.queueDraft(blocked))
        assertEquals("not a folder", payloadDir(blocked).readText())
        // A folder at the blob name.
        val odd = o.saveDraft(null, draft)!!
        assertTrue(File(payloadDir(odd), goldenBlob).mkdirs())
        assertEquals(QueueResult.WriteFailed, o.queueDraft(odd))
        assertTrue(File(payloadDir(odd), goldenBlob).isDirectory)
        // A regular file at the blob name is replaced through the atomic write.
        val replaced = o.saveDraft(null, draft)!!
        File(payloadDir(replaced), goldenBlob).create("older bytes")
        assertEquals(QueueResult.Queued(p), o.queueDraft(replaced))
        assertArrayEquals(golden.encodeToByteArray(), File(payloadDir(replaced), goldenBlob).readBytes())

        val again = fresh()
        assertEquals(listOf(Unfinished, Unfinished, Unfinished, Waiting(null)),
            listOf(linked, blocked, odd, replaced).map { again.item(it).state })
        assertTrue(Files.isSymbolicLink(payloadDir(linked).toPath()))
        assertEquals(emptyList<String>(), names(elsewhere))
        assertEquals("not a folder", payloadDir(blocked).readText())
    }

    @Test fun failedQueueRemovesOnlyWhatItCreated() {
        val f = FaultyFiles()
        val o = open(files = f)
        val id = o.saveDraft(null, draft)!!
        f.fail = { it == "write $id/$goldenBlob" }
        assertEquals(QueueResult.WriteFailed, o.queueDraft(id))
        assertFalse(payloadDir(id).exists())
        f.fail = { it == rec(id) }
        assertEquals(QueueResult.WriteFailed, o.queueDraft(id))
        assertFalse(payloadDir(id).exists())

        File(payloadDir(id), "earlier").create("left by an earlier attempt")
        assertEquals(QueueResult.WriteFailed, o.queueDraft(id))
        assertEquals(listOf("earlier"), names(payloadDir(id)))
        File(payloadDir(id), goldenBlob).writeText(golden)
        assertEquals(QueueResult.WriteFailed, o.queueDraft(id))
        assertEquals(listOf(goldenBlob, "earlier"), names(payloadDir(id)))
        assertEquals(Unfinished, o.item(id).state)
        f.fail = { false }
        fresh()
        assertFalse(payloadDir(id).exists())
    }

    @Test fun childListingFailureDeletesNothing() {
        val id = open().queued()
        File(payloadDir(id), "unlisted").writeText("old")
        File(payloadDir("3333333333333333"), "x").create("orphan")
        File(dir, "4444444444444444.json.tmp").writeText("stage")
        val before = tree(dir)
        val f = FaultyFiles()
        f.failList = { it.fileName.toString() == id }
        val o = open(files = f)
        assertEquals(listOf(id), o.items.value.map { it.id })
        assertEquals(before, tree(dir))
        fresh()
        assertEquals(setOf("$id.json", id, "$id/$goldenBlob"), tree(dir).keys)
    }

    @Test fun undoIsRefusedAfterTheDeadlineWithoutAnyWrite() {
        val o = open()
        val id = o.queued()
        val deadline = now + 5 * second
        now = deadline - 1
        assertEquals(Waiting(deadline), o.item(id).state)
        now = deadline
        // The store does not emit at expiry: the screen compares undoUntil with elapsed() and redraws then.
        assertEquals(Waiting(deadline), o.item(id).state)
        assertNull(o.undo(id))
        assertEquals(Waiting(deadline), o.item(id).state)
    }

    @Test fun rootFolderPostsQueueReopenAndClaim() {
        val root = Layout("", "{slug}.md", false)
        val atRoot = draft.copy(folder = "")
        val o = open()
        val id = o.saveDraft(null, atRoot)!!
        val prepared = PostFile.Prepared(root, "rain-over-the-old-bridge.md", golden.encodeToByteArray(), "post: Rain over the old bridge",
            "Rain over the old bridge", null)
        assertEquals(QueueResult.Queued("rain-over-the-old-bridge.md"), o.queue(id, atRoot, prepared, sentAt, destination, emptyList()))
        val again = fresh()
        assertEquals(0, again.unreadable.value)
        val run = again.beginRun()!!
        val claim = again.claim(run, 20, all).single()
        assertEquals(root, claim.layout)
        assertEquals("rain-over-the-old-bridge.md", claim.path)
        assertArrayEquals(golden.encodeToByteArray(), again.payload(run, claim)!!.single().bytes)
    }

    // Fix round 3: bounded paths

    /** A path of exactly [units] UTF-16 units in folder "p", made of [letter]. */
    private fun named(units: Int, letter: Char = '\u96e8') = "p/" + letter.toString().repeat(units - 5) + ".md"

    private fun longPrepared(renderedPath: String, folder: String = "p") = PostFile.Prepared(Layout(folder, "{slug}.md", false),
        renderedPath, golden.encodeToByteArray(), "post: Rain over the old bridge", "Rain over the old bridge", null)

    /**
     * The largest record queue accepts with a path of [units] units of [letter] takes a rename, the mark, a reopen and
     * either a Stale attention that clears the mark or a long refusal that keeps it.
     */
    private fun roomForLaterWrites(units: Int, letter: Char) {
        val limit = (1 shl 20) - 64 * 1024
        val id = "0123456789abcdef"
        val rendered = named(units, letter)
        assertEquals(units, rendered.length)
        val renamed = rendered.removeSuffix(".md") + "-2.md"
        val prepared = longPrepared(rendered)
        fun at(name: String) = File(File(tmp.root, name), "outbox")
        fun store(name: String) = open(at(name), newId = { id })
        fun text(length: Int) = draft.copy(text = "a".repeat(length), folder = "p")
        val probe = store("long-probe")
        assertEquals(id, probe.saveDraft(null, text(10)))
        assertEquals(QueueResult.Queued(rendered), probe.queue(id, text(10), prepared, sentAt, destination, emptyList()))
        val largest = 10 + limit - record(id, at("long-probe")).length().toInt()

        fun largestItem(name: String): Outbox {
            val o = store(name)
            assertEquals(id, o.saveDraft(null, text(largest)))
            assertEquals(QueueResult.Queued(rendered), o.queue(id, text(largest), prepared, sentAt, destination, emptyList()))
            assertEquals(limit.toLong(), record(id, at(name)).length())
            now += 5 * second
            val run = o.beginRun()!!
            val claim = o.claim(run, 20, all).single()
            assertEquals(renamed, o.repath(run, id, renamed)?.path)
            assertNotNull("markAttempt", o.markAttempt(run, id, Attempt("1".repeat(40), renamed, claim.blob)))
            o.endRun(run)
            return open(at(name)).also { assertEquals(0, it.unreadable.value) }
        }

        val stale = largestItem("long-stale")
        val run = stale.beginRun()!!
        assertEquals(renamed, stale.claim(run, 20, all).single().attempt!!.path)
        val conflict = Attention.Stale(renamed, "2".repeat(40))
        assertTrue(stale.attention(run, id, conflict, clearMark = true))
        assertEquals(NeedsAttention(conflict), open(at("long-stale")).item(id).state)

        val refused = largestItem("long-refused")
        val next = refused.beginRun()!!
        refused.claim(next, 20, all).single()
        val refusal = Attention.PushRefused("\"\\\u0001\n".repeat(500))
        assertEquals(2000, refusal.message.length)
        assertTrue(refused.attention(next, id, refusal, clearMark = false))
        assertEquals(NeedsAttention(refusal), open(at("long-refused")).item(id).state)
    }

    @Test fun longPathsLeaveRoomForEveryLaterWrite() = roomForLaterWrites(1024, '\u96e8')

    @Test fun queueBoundsRenderedPathAndFolderBeforeNaming() {
        val o = open()
        fun refused(prepared: PostFile.Prepared, taken: Collection<String> = emptyList()): String {
            val id = o.saveDraft(null, draft)!!
            assertEquals(QueueResult.WriteFailed, o.queue(id, draft, prepared, sentAt, destination, taken))
            assertEquals(Unfinished, o.item(id).state)
            assertFalse(payloadDir(id).exists())
            return id
        }
        val ids = listOf(
            refused(longPrepared(named(1025))),                                            // a rendered path of 1 025 units
            refused(longPrepared(named(1025)), taken = listOf("p")),                      // the same with every name blocked
            refused(longPrepared(p, folder = "f".repeat(1025))),                           // a folder of 1 025 units
            refused(longPrepared(p, folder = "f".repeat(1025)), taken = listOf("src")),   // the same with every name blocked
        )
        val accepted = o.saveDraft(null, draft)!!
        assertEquals(QueueResult.Queued(named(1024)), o.queue(accepted, draft, longPrepared(named(1024)), sentAt, destination, emptyList()))

        val again = fresh()
        assertEquals(List(4) { Unfinished }, ids.map { again.item(it).state })
        assertEquals(Waiting(null), again.item(accepted).state)
        assertEquals((ids + accepted).map { "$it.json" }.toSet() + accepted, names().toSet())
    }

    @Test fun takenNameAtTheBoundIsQueuedWithItsSuffix() {
        val o = open()
        val id = o.saveDraft(null, draft)!!
        val rendered = named(1024)
        val suffixed = rendered.removeSuffix(".md") + "-2.md"
        val next = rendered.removeSuffix(".md") + "-3.md"
        assertEquals(1026, suffixed.length)
        assertEquals(QueueResult.Queued(suffixed), o.queue(id, draft, longPrepared(rendered), sentAt, destination, listOf(rendered)))

        val again = fresh()
        assertEquals(0, again.unreadable.value)
        assertEquals(suffixed, again.item(id).queued!!.path)
        now += 5 * second
        val run = again.beginRun()!!
        val claim = again.claim(run, 20, all).single()
        assertEquals(rendered, claim.renderedPath)
        assertEquals(next, again.repath(run, id, next)!!.path)
        val mark = Attempt("3".repeat(40), next, claim.blob)
        assertEquals(mark, again.markAttempt(run, id, mark)!!.attempt)
        again.endRun(run)

        val last = fresh()
        assertEquals(0, last.unreadable.value)
        val later = last.beginRun()!!
        val back = last.claim(later, 20, all).single()
        assertEquals(next, back.path)
        assertEquals(mark, back.attempt)
    }

    @Test fun overlongPathsAreUnreadable() {
        val id = "0123456789abcdef"
        fun inFolder(units: Int) = "src/content/post/" + "a".repeat(units - 20) + ".md"
        val cases = listOf(
            Triple("path and file entry of 2 048 units", fixture.replace("\"path\":\"$p\"", "\"path\":\"${inFolder(2048)}\""), true),
            Triple("path and file entry of 2 049 units", fixture.replace("\"path\":\"$p\"", "\"path\":\"${inFolder(2049)}\""), false),
            Triple("rendered path and folder of 1 024 units", fixture.replace("\"renderedPath\":\"$p\"", "\"renderedPath\":\"${inFolder(1024)}\"")
                .replace("\"folder\":\"src/content/post\",\"fileName\"", "\"folder\":\"${"f".repeat(1024)}\",\"fileName\""), true),
            Triple("rendered path of 1 025 units", fixture.replace("\"renderedPath\":\"$p\"", "\"renderedPath\":\"${inFolder(1025)}\""), false),
            Triple("folder of 1 025 units", fixture.replace("\"folder\":\"src/content/post\",\"fileName\"",
                "\"folder\":\"${"f".repeat(1025)}\",\"fileName\""), false),
        )
        for ((index, case) in cases.withIndex()) {
            val (name, json, readable) = case
            assertTrue(name, json != fixture)
            val where = File(File(tmp.root, "paths-$index"), "outbox")
            record(id, where).create(json)
            File(payloadDir(id, where), goldenBlob).create(golden)
            val before = tree(where)
            val o = open(where)
            assertEquals(name, if (readable) 0 else 1, o.unreadable.value)
            val run = o.beginRun()!!
            assertEquals(name, if (readable) listOf(id) else emptyList<String>(), o.claim(run, 20, all).map { it.id })
            o.endRun(run)
            if (!readable) assertEquals(name, before, tree(where))
        }
    }

    /** What the record of [id] says on disk: its queued part and its attention, as JSON text. */
    private fun recordParts(id: String, at: File = dir): Pair<String, String> {
        val text = record(id, at).readText()
        val queued = text.substringAfter("\"queued\":").substringBeforeLast(",\"attention\":")
        return queued to text.substringAfterLast("\"attention\":").removeSuffix("}")
    }

    /** Collects, at each emission of [o]'s items, the file operations of [f] so far. Cancel the returned job. */
    private fun emissions(o: Outbox, f: FaultyFiles, seen: MutableList<List<String>>) =
        CoroutineScope(Dispatchers.Unconfined).launch { o.items.drop(1).collect { seen += f.log.toList() } }

    @Test fun editRewritesTheSameRecord() {
        val f = FaultyFiles()
        val o = open(files = f)
        val seen = Collections.synchronizedList(mutableListOf<List<String>>())
        val observer = emissions(o, f, seen)
        try {
            // Unfinished: opened as it is, without a write and without an emission.
            val ferry = draft.copy(title = "Ferry", text = "Fog over the harbour.\n")
            val unfinished = o.saveDraft(null, ferry)!!
            val unfinishedBytes = record(unfinished).readBytes()
            f.log.clear()
            seen.clear()
            assertEquals(EditResult.Opened(ferry), o.edit(unfinished))
            assertEquals(emptyList<String>(), f.log)
            assertEquals(emptyList<List<String>>(), seen)
            assertArrayEquals(unfinishedBytes, record(unfinished).readBytes())

            // Waiting after its grace period: the record is rewritten under the same id and seq, synced, then the payload goes.
            // The text that comes back is the one passed to queue, not the autosave before it.
            val autosaved = draft.copy(text = "Rain over the old brid\n")
            val sentFirst = draft.copy(title = "Rain at the bridge", text = "Rain over the old bridge, as sent.\n")
            val id = o.saveDraft(null, autosaved)!!
            assertTrue(o.queue(id, sentFirst, prepared(), sentAt, destination, emptyList()) is QueueResult.Queued)
            now += 5 * second
            val seq = o.item(id).seq
            assertTrue(o.item(id).state is Waiting)
            f.log.clear()
            seen.clear()
            assertEquals(EditResult.Opened(sentFirst), o.edit(id))
            val expected = listOf(rec(id), "sync") + gone(id)
            assertEquals(expected, f.log)
            // One emission, after every file operation.
            assertEquals(listOf(expected), seen)
            assertEquals(OutboxItem(id, seq, sentFirst, null, Unfinished), o.item(id))
            assertEquals("null" to "null", recordParts(id))
            assertFalse(payloadDir(id).exists())
            assertEquals(o.items.value, fresh().items.value)
            assertEquals(sentFirst, fresh().item(id).draft)

            // The name is free again, and the item is an ordinary draft: it can be saved and queued again.
            val other = o.saveDraft(null, draft)!!
            assertEquals(QueueResult.Queued(p), o.queueDraft(other))
            val autosavedAgain = draft.copy(text = "Rain ag\n")
            val sentAgain = draft.copy(title = "Rain again", text = "Rain again over the old bridge.\n", language = "pl")
            assertEquals(id, o.saveDraft(id, autosavedAgain))
            assertEquals(QueueResult.Queued(p2), o.queue(id, sentAgain, prepared(), sentAt, destination, emptyList()))
            assertFalse(o.items.value.single { it.id == id }.queued!!.attempted)

            // An item in attention whose mark the sender cleared: the attention and the failure count go with the queue.
            now += 5 * second
            val run = o.beginRun()!!
            val claims = o.claim(run, 20, all)
            assertEquals(listOf(other, id), claims.map { it.id })
            assertEquals(1, o.countFailure(run, id, 5))
            assertNotNull(o.markAttempt(run, id, Attempt("4".repeat(40), p2, goldenBlob)))
            assertTrue(o.attention(run, id, Attention.PushRefused("Posts are closed today"), clearMark = true))
            o.release(run, other)
            o.endRun(run)
            assertEquals(NeedsAttention(Attention.PushRefused("Posts are closed today")), o.item(id).state)
            assertFalse(o.item(id).queued!!.attempted)
            f.log.clear()
            seen.clear()
            assertEquals(EditResult.Opened(sentAgain), o.edit(id))
            assertEquals(listOf(listOf(rec(id), "sync") + gone(id)), seen)
            assertEquals(Unfinished, o.item(id).state)
            assertEquals("null" to "null", recordParts(id))
            assertEquals(OutboxItem(id, o.item(id).seq, sentAgain, null, Unfinished), fresh().item(id))

            // Waiting inside the Undo window: the same transition, and the deadline is gone with it.
            val early = o.queued()
            assertTrue(o.item(early).state.let { it is Waiting && it.undoUntil != null })
            assertEquals(EditResult.Opened(draft), o.edit(early))
            assertEquals(Unfinished, o.item(early).state)
            assertNull(o.undo(early))
            assertNull(o.nanosUntilClaimable())
            assertEquals(listOf("$early.json", "$id.json", other, "$other.json", "$unfinished.json").sorted(), names())
        } finally {
            observer.cancel()
        }
    }

    @Test fun editRefusesClaimedAttemptedAndUncertain() {
        val f = FaultyFiles()
        val o = open(files = f)
        val claimed = o.queued()
        val markedClaimed = o.queued()
        val attempted = o.queued()
        val replayRefused = o.queued()
        val uncertain = o.queued()
        val unmarked = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        val claims = o.claim(run, 20, all).associateBy { it.id }
        assertEquals(listOf(claimed, markedClaimed, attempted, replayRefused, uncertain, unmarked), o.items.value.map { it.id })
        for (id in listOf(markedClaimed, attempted, replayRefused, uncertain)) {
            val claim = claims.getValue(id)
            assertNotNull(o.markAttempt(run, id, Attempt("5".repeat(40), claim.path, claim.blob)))
        }
        // The mark is visible as attempted, also while claimed, and only while it is stored.
        assertTrue(o.item(markedClaimed).queued!!.attempted)
        assertFalse(o.item(claimed).queued!!.attempted)
        o.release(run, attempted)
        assertTrue(o.attention(run, replayRefused, Attention.PushRefused("Posts are closed today"), clearMark = false))
        assertTrue(o.attention(run, uncertain, Attention.Uncertain(claims.getValue(uncertain).path), clearMark = false))
        val unmarkedClaim = claims.getValue(unmarked)
        assertNotNull(o.markAttempt(run, unmarked, Attempt("5".repeat(40), unmarkedClaim.path, unmarkedClaim.blob)))
        assertTrue(o.item(unmarked).queued!!.attempted)
        assertNull(o.clearAttempt(run, unmarked)!!.attempt)
        assertFalse(o.item(unmarked).queued!!.attempted)
        o.release(run, unmarked)
        assertEquals(listOf(Sending, Sending, Waiting(null), NeedsAttention(Attention.PushRefused("Posts are closed today")),
            NeedsAttention(Attention.Uncertain(claims.getValue(uncertain).path)), Waiting(null)), o.items.value.map { it.state })
        assertEquals(listOf(false, true, true, true, true, false), o.items.value.map { it.queued!!.attempted })

        val items = o.items.value
        val disk = tree(dir)
        val seen = Collections.synchronizedList(mutableListOf<List<String>>())
        val observer = emissions(o, f, seen)
        try {
            f.log.clear()
            assertEquals(EditResult.Claimed, o.edit(claimed))
            assertEquals(EditResult.Claimed, o.edit(markedClaimed))
            assertEquals(EditResult.Attempted, o.edit(attempted))
            assertEquals(EditResult.Attempted, o.edit(replayRefused))
            assertEquals(EditResult.Uncertain, o.edit(uncertain))
            val unknown = "00000000000000ff"
            assertEquals(EditResult.Gone, o.edit(unknown))
            assertEquals(emptyList<String>(), f.log)
            assertEquals(emptyList<List<String>>(), seen)
            assertEquals(items, o.items.value)
            assertEquals(disk, tree(dir))
        } finally {
            observer.cancel()
        }

        // Released by its run, the unmarked item can be edited; the marked one stays refused until it is settled.
        o.release(run, claimed)
        o.release(run, markedClaimed)
        o.endRun(run)
        assertEquals(EditResult.Opened(draft), o.edit(claimed))
        assertEquals(EditResult.Attempted, o.edit(markedClaimed))
        assertEquals(EditResult.Opened(draft), o.edit(unmarked))
        assertEquals(listOf(Unfinished, Waiting(null), Waiting(null)),
            listOf(claimed, markedClaimed, attempted).map { o.item(it).state })
        // The marks, and with them the refusals, survive a restart.
        val again = fresh()
        assertEquals(listOf(true, true, true, true), again.items.value.mapNotNull { it.queued?.attempted })
        assertEquals(EditResult.Attempted, again.edit(markedClaimed))
        assertEquals(EditResult.Uncertain, again.edit(uncertain))
    }

    @Test fun editAndARunNeverBothHoldTheItem() {
        // The run first: it holds the item, edit changes nothing, and the run sends the post it holds.
        val o = open()
        val id = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        val claim = o.claim(run, 20, all).single()
        assertEquals(id, claim.id)
        val disk = tree(dir)
        assertEquals(EditResult.Claimed, o.edit(id))
        assertEquals(Sending, o.item(id).state)
        assertEquals(disk, tree(dir))
        assertArrayEquals(golden.encodeToByteArray(), o.payload(run, claim)!!.single().bytes)
        assertTrue(o.sent(run, id))
        o.endRun(run)
        assertEquals(EditResult.Gone, o.edit(id))

        // The edit first: a run that starts or claims just after it finds an Unfinished item and sends nothing.
        val later = o.queued()
        val soon = o.queued()
        now += 5 * second
        val next = o.beginRun()!!
        assertEquals(EditResult.Opened(draft), o.edit(later))
        assertEquals(listOf(soon), o.claim(next, 20, all).map { it.id })
        o.release(next, soon)
        assertEquals(EditResult.Opened(draft), o.edit(soon))
        assertTrue(o.claim(next, 20, all).isEmpty())
        assertNull(o.nanosUntilClaimable())
        assertFalse(o.hasWaiting())
        o.endRun(next)
        assertEquals(listOf(Unfinished, Unfinished), fresh().items.value.map { it.state })
        assertEquals(listOf("$later.json", "$soon.json", "sent.json").sorted(), names())
    }

    @Test fun editAfterAnInterruptedPayloadDeleteLeavesAnUnfinishedItem() {
        var case = 0
        for (point in listOf("record written", "synced", "payload file deleted")) {
            val f = FaultyFiles()
            val where = File(File(tmp.root, "edit-${case++}"), "outbox")
            val o = open(where, files = f)
            val id = o.queued()
            now += 5 * second
            when (point) {
                "record written" -> f.dieAfter = { it == rec(id) }
                "synced" -> f.dieBefore = { it == "delete $id/$goldenBlob" }
                else -> f.dieBefore = { it == "delete outbox/$id" }
            }
            assertThrows(point, Death::class.java) { o.edit(id) }
            // The process ended: the record already says Unfinished, the payload is still (partly) there.
            assertEquals(point, "null" to "null", recordParts(id, where))
            assertTrue(point, payloadDir(id, where).exists())
            val again = fresh(where)
            assertEquals(point, listOf(OutboxItem(id, 1, draft, null, Unfinished)), again.items.value)
            // The next open swept the payload.
            assertEquals(point, listOf("$id.json"), names(where))
            val run = again.beginRun()!!
            assertTrue(point, again.claim(run, 20, all).isEmpty())
            again.endRun(run)
            assertEquals(point, EditResult.Opened(draft), again.edit(id))
        }
    }

    @Test fun editStillOpensWhenThePayloadCannotBeDeleted() {
        var case = 0
        for (refused in listOf("payload file", "payload folder")) {
            val f = FaultyFiles()
            val where = File(File(tmp.root, "edit-delete-${case++}"), "outbox")
            val o = open(where, files = f)
            val id = o.queued()
            now += 5 * second
            f.fail = { it == if (refused == "payload file") "delete $id/$goldenBlob" else "delete outbox/$id" }
            f.log.clear()
            val seen = Collections.synchronizedList(mutableListOf<List<String>>())
            val observer = emissions(o, f, seen)
            try {
                // The record is the commit point: a payload left behind changes nothing of the answer.
                assertEquals(refused, EditResult.Opened(draft), o.edit(id))
                val removal = if (refused == "payload file") listOf("delete $id/$goldenBlob") else gone(id)
                val expected = listOf(rec(id), "sync") + removal
                assertEquals(refused, expected, f.log)
                assertEquals(refused, listOf(expected), seen)
            } finally {
                observer.cancel()
            }
            assertEquals(refused, listOf(OutboxItem(id, 1, draft, null, Unfinished)), o.items.value)
            assertTrue(refused, payloadDir(id, where).exists())
            // The next open sweeps what stayed.
            assertEquals(refused, listOf(OutboxItem(id, 1, draft, null, Unfinished)), fresh(where).items.value)
            assertEquals(refused, listOf("$id.json"), names(where))
        }
    }

    @Test fun editWriteFailureChangesNothing() {
        val f = FaultyFiles()
        val o = open(files = f)
        val waiting = o.queued()
        val attention = o.queued()
        now += 5 * second
        val run = o.beginRun()!!
        assertEquals(listOf(waiting, attention), o.claim(run, 20, all).map { it.id })
        assertTrue(o.attention(run, attention, Attention.NoAuthor, clearMark = false))
        o.endRun(run)
        // One more inside its Undo window.
        val early = o.queued()
        assertEquals(Waiting(now + 5 * second), o.item(early).state)
        val items = o.items.value
        val disk = tree(dir)
        val seen = Collections.synchronizedList(mutableListOf<List<String>>())
        val observer = emissions(o, f, seen)
        try {
            for (id in listOf(waiting, early, attention)) {
                f.fail = { it == rec(id) }
                f.log.clear()
                assertEquals(id, EditResult.WriteFailed, o.edit(id))
                assertEquals(id, listOf(rec(id)), f.log)
            }
            assertEquals(emptyList<List<String>>(), seen)
            assertEquals(items, o.items.value)
            assertEquals(disk, tree(dir))
        } finally {
            observer.cancel()
        }
        assertEquals(listOf(Waiting(null), NeedsAttention(Attention.NoAuthor), Waiting(null)), fresh().items.value.map { it.state })
        f.fail = { false }
        // The private Undo deadline survived the failed edit.
        assertEquals(draft, o.undo(early))
        for (id in listOf(waiting, attention)) assertEquals(EditResult.Opened(draft), o.edit(id))
        assertEquals(List(3) { Unfinished }, fresh().items.value.map { it.state })
    }

    @Test fun discardOfAStaleDialogTargetIsRefusedWhileClaimed() {
        val o = open()
        val id = o.queued()
        now += 5 * second
        // The dialog was opened for a Waiting item after its Undo window; a run claims it before Discard is confirmed.
        assertTrue(o.item(id).state is Waiting)
        val run = o.beginRun()!!
        o.claim(run, 20, all).single()
        val disk = tree(dir)
        val items = o.items.value
        assertFalse(o.discard(id))
        assertEquals(items, o.items.value)
        assertEquals(disk, tree(dir))
        // The run parks it: the item is unclaimed again and Discard works on it.
        assertTrue(o.attention(run, id, Attention.Failed, clearMark = false))
        assertTrue(o.discard(id))
        assertTrue(o.items.value.isEmpty())
        assertEquals(emptyList<String>(), names())
        // The dialog of an item that was sent meanwhile: nothing is left to discard.
        val sent = o.queued()
        now += 5 * second
        o.claim(run, 20, all).single()
        assertTrue(o.sent(run, sent))
        o.endRun(run)
        assertFalse(o.discard(sent))
        assertEquals(listOf("sent.json"), names())
    }

    // Task 12a: the sent history

    private val day = 24L * 3600 * 1000
    private var wall = 1_796_000_000_000L // a fake wall clock, in milliseconds
    private val elsewhere = Destination("https://git.example.org/ola/notes.git", "posts")
    private fun historyFile(at: File = dir) = File(at, "sent.json")
    private val historyWrite = "write outbox/sent.json"

    /** A store on the fake wall clock. */
    private fun history(at: File = dir, files: OutboxFiles = DiskFiles, clock: () -> Long = { wall }): Outbox =
        Outbox(at, { now }, { "%016x".format(nextId++) }, files, clock)

    private fun entries(text: String): List<SentEntry> = Json.decodeFromString<List<SentEntry>>(text)
    private fun encoded(vararg entries: SentEntry) = Json.encodeToString(entries.toList())

    /** Queues [count] items, lets their grace pass and claims them all in a new run. */
    private fun Outbox.claimedRun(count: Int): Pair<Run, List<String>> {
        val ids = List(count) { queued(renderedPath = listOf(p, "src/content/post/fog-over-the-harbour.md", "src/content/post/ferry.md")[it]) }
        now += 5 * second
        val run = beginRun()!!
        assertEquals(ids, claim(run, 20, all).map { it.id })
        return run to ids
    }

    @Test fun sentWritesHistoryBeforeDeleting() {
        val f = FaultyFiles()
        val o = history(files = f)
        val (run, ids) = o.claimedRun(2)
        val (first, second) = ids
        // Observers of the history are told only after the item's cleanup.
        val seen = Collections.synchronizedList(mutableListOf<List<String>>())
        val observer = CoroutineScope(Dispatchers.Unconfined).launch { o.sent.drop(1).collect { seen += f.log.toList() } }
        f.log.clear()
        try {
            assertTrue(o.sent(run, first))
        } finally {
            observer.cancel()
        }
        assertEquals(listOf(historyWrite, "delete outbox/$first.json", "sync") + gone(first), f.log)
        assertEquals(listOf(f.log.toList()), seen)
        val entry = SentEntry(p, destination, wall)
        assertEquals(listOf(entry), o.sent.value)
        assertEquals("""[{"path":"$p","destination":{"address":"git@git.example.org:ola/blog.git","branch":"main"},"at":$wall}]""",
            historyFile().readText())
        assertEquals(listOf(entry), history().sent.value)

        // The record's deletion fails after the history was written: the post is on the site, so the entry stays. The
        // record and the claim stay too, and the flow is the list that was written.
        val path2 = "src/content/post/fog-over-the-harbour.md"
        wall += 1000
        f.fail = { it == "delete outbox/$second.json" }
        f.log.clear()
        assertFalse(o.sent(run, second))
        assertEquals(listOf(historyWrite, "delete outbox/$second.json"), f.log)
        val both = listOf(entry, SentEntry(path2, destination, wall))
        assertEquals(both, o.sent.value)
        assertEquals(both, entries(historyFile().readText()))
        assertEquals(both, history().sent.value)
        assertTrue(record(second).exists())
        assertEquals(Sending, o.item(second).state)
        // The claim is still held: the same run sends it, and its entry is replaced, not doubled.
        f.fail = { false }
        wall += 1000
        assertTrue(o.sent(run, second))
        val last = listOf(entry, SentEntry(path2, destination, wall))
        assertEquals(last, o.sent.value)
        assertEquals(last, entries(historyFile().readText()))
        o.endRun(run)
        assertEquals(last, history().sent.value)
    }

    @Test fun sentUsesOneWallClockSample() {
        var reads = 0
        val start = wall
        // The second reading steps back: a second sample would make the new entry look like the future.
        val o = history { reads++; if (reads == 1) start else start - 10_000 }
        val (run, ids) = o.claimedRun(1)
        assertEquals(0, reads)
        assertTrue(o.sent(run, ids.single()))
        assertEquals(1, reads)
        val entry = SentEntry(p, destination, start)
        assertEquals(listOf(entry), o.sent.value)
        assertEquals(listOf(entry), entries(historyFile().readText()))
        o.endRun(run)
    }

    @Test fun throwingHistoryClockDoesNotStopDelivery() {
        val f = FaultyFiles()
        val o = history(files = f) { throw IllegalStateException("the clock is broken") }
        val (run, ids) = o.claimedRun(1)
        val id = ids.single()
        f.log.clear()
        assertTrue(o.sent(run, id))
        assertEquals(listOf("delete outbox/$id.json", "sync") + gone(id), f.log)
        assertFalse(record(id).exists())
        assertFalse(historyFile().exists())
        assertEquals(emptyList<SentEntry>(), o.sent.value)
        assertTrue(o.items.value.isEmpty())
        o.endRun(run)
        // Nor does it stop a store from opening over an existing history.
        historyFile().writeText(encoded(SentEntry(p, destination, wall - 1000)))
        val again = history { throw IllegalStateException("the clock is broken") }
        assertEquals(0, again.unreadable.value)
        assertEquals(emptyList<SentEntry>(), again.sent.value)
    }

    @Test fun oversizedHistoryWriteDropsOldest() {
        val limit = 1 shl 20
        val start = wall
        fun old(i: Int, pad: Int = 0) =
            SentEntry("src/content/post/" + "a".repeat(1900 + pad) + "-%05d.md".format(i), destination, start - 100_000 + i)
        val size = Json.encodeToString(old(0)).encodeToByteArray().size
        val count = (limit - 1) / (size + 1)   // "[" + entries joined by "," + "]" fits
        // The oldest entry takes up the slack: 10 bytes stay free, less than the newest entry needs.
        val slack = limit - (count * (size + 1) + 1)
        val stored = listOf(old(0, pad = slack - 10)) + List(count - 1) { old(it + 1) }
        dir.mkdirs()
        historyFile().writeText(Json.encodeToString(stored))
        assertEquals(limit - 10L, historyFile().length())
        val o = history()
        assertEquals(stored, o.sent.value)
        val (run, ids) = o.claimedRun(1)
        assertTrue(o.sent(run, ids.single()))
        o.endRun(run)
        val newest = SentEntry(p, destination, start)
        val written = o.sent.value
        assertTrue(historyFile().length() <= limit)
        assertEquals(newest, written.last())
        assertEquals(stored.drop(1) + newest, written)
        assertEquals(written, entries(historyFile().readText()))
        assertEquals(written, history().sent.value)
    }

    @Test fun foreignRunWritesNoHistory() {
        val f = FaultyFiles()
        val o = history(files = f)
        val id = o.queued()
        val other = o.queued()
        now += 5 * second
        val old = o.beginRun()!!
        assertEquals(listOf(id), o.claim(old, 1, all).map { it.id })
        o.endRun(old)
        val run = o.beginRun()!!
        assertEquals(listOf(id), o.claim(run, 1, all).map { it.id })
        val disk = tree(dir)
        f.log.clear()
        assertThrows(IllegalStateException::class.java) { o.sent(old, id) }
        assertThrows(IllegalStateException::class.java) { o.sent(run, other) }
        assertThrows(IllegalStateException::class.java) { o.sent(run, "ffffffffffffffff") }
        assertEquals(emptyList<String>(), f.log)
        assertEquals(disk, tree(dir))
        assertFalse(historyFile().exists())
        assertEquals(emptyList<SentEntry>(), o.sent.value)
        assertEquals(listOf(Sending, Waiting(null)), o.items.value.map { it.state })
        assertTrue(o.sent(run, id))
        assertEquals(listOf(SentEntry(p, destination, wall)), o.sent.value)
    }

    @Test fun oldAndFutureEntriesAreDropped() {
        val start = wall
        val other = "src/content/post/fog-over-the-harbour.md"
        val ferry = "src/content/post/ferry.md"
        dir.mkdirs()
        historyFile().writeText(encoded(
            SentEntry(ferry, destination, start - day),           // exactly 24 hours old: dropped
            SentEntry(p, destination, start - 3000),              // the same path and destination, older: replaced
            SentEntry(other, destination, start - day + 1),       // kept until it ages out
            SentEntry(p, elsewhere, start - 2000),                // the same path elsewhere: its own entry
            SentEntry(ferry, elsewhere, start + 1),               // in the future: dropped
            SentEntry(other, elsewhere, Long.MIN_VALUE),          // a damaged time whose age wraps: dropped
            SentEntry(p, destination, start - 1000),
            SentEntry(ferry, elsewhere, start - 5000),
        ))
        val o = history()
        val kept = listOf(SentEntry(other, destination, start - day + 1), SentEntry(ferry, elsewhere, start - 5000),
            SentEntry(p, elsewhere, start - 2000), SentEntry(p, destination, start - 1000))
        assertEquals(kept, o.sent.value)
        assertEquals(0, o.unreadable.value)

        val (run, ids) = o.claimedRun(2)
        wall = start + 2
        // Time passing alone changes nothing: the screen re-projects.
        assertEquals(kept, o.sent.value)
        assertTrue(o.sent(run, ids[0]))
        val written = listOf(SentEntry(ferry, elsewhere, start - 5000), SentEntry(p, elsewhere, start - 2000),
            SentEntry(p, destination, start + 2))
        assertEquals(written, o.sent.value)
        assertEquals(written, entries(historyFile().readText()))

        // The clock moved back: an entry after now() is dropped on the next write.
        wall = start - 1500
        assertTrue(o.sent(run, ids[1]))
        val back = listOf(SentEntry(ferry, elsewhere, start - 5000), SentEntry(p, elsewhere, start - 2000),
            SentEntry(other, destination, start - 1500))
        assertEquals(back, o.sent.value)
        assertEquals(back, entries(historyFile().readText()))
        o.endRun(run)
        assertEquals(back, history().sent.value)
        // And on open: a day later every entry is gone, the file is left for the next write.
        wall = start - 2000 + day
        assertEquals(listOf(SentEntry(other, destination, start - 1500)), history().sent.value)
    }

    @Test fun historyFailureDoesNotStopTheSend() {
        // A nonempty directory where the stage file goes.
        val o = history()
        val (run, ids) = o.claimedRun(3)
        assertTrue(o.sent(run, ids[0]))
        val entry = SentEntry(p, destination, wall)
        assertEquals(listOf(entry), o.sent.value)
        val bytes = historyFile().readBytes()
        File(File(dir, "sent.json.tmp"), "x").create("in the way")
        wall += 1000
        assertTrue(o.sent(run, ids[1]))
        assertFalse(record(ids[1]).exists())
        assertFalse(payloadDir(ids[1]).exists())
        assertEquals(listOf(entry), o.sent.value)
        assertArrayEquals(bytes, historyFile().readBytes())
        o.endRun(run)
        val again = history()
        assertEquals(listOf(entry), again.sent.value)
        assertEquals(0, again.unreadable.value)
        assertEquals(listOf(ids[2]), again.items.value.map { it.id })

        // The seam refusing that one write.
        val f = FaultyFiles()
        val where = File(File(tmp.root, "refused"), "outbox")
        val r = history(where, f)
        val (next, refused) = r.claimedRun(1)
        f.fail = { it == historyWrite }
        f.log.clear()
        assertTrue(r.sent(next, refused.single()))
        assertEquals(listOf(historyWrite, "delete outbox/${refused.single()}.json", "sync") + gone(refused.single()), f.log)
        assertEquals(emptyList<SentEntry>(), r.sent.value)
        assertEquals(emptyList<String>(), names(where))
        assertTrue(r.items.value.isEmpty())
        r.endRun(next)
    }

    @Test fun malformedHistoryIsReplaced() {
        val valid = encoded(SentEntry(p, destination, wall - 1000))
        val cases = listOf(
            "garbage" to "not a history {".encodeToByteArray(),
            "not text" to byteArrayOf(0x5b, 0xff.toByte(), 0x5d),
            "another shape" to """{"path":"$p","destination":{"address":"git@git.example.org:ola/blog.git","branch":"main"},"at":1}""".encodeToByteArray(),
            "entries of another shape" to """[{"path":"$p"}]""".encodeToByteArray(),
            "a lone surrogate" to valid.replace(".md", "\\ud800.md").encodeToByteArray(),
            "over the bound" to (valid.dropLast(1) + " ".repeat(1 shl 20) + "]").encodeToByteArray(),
        )
        for ((name, bytes) in cases) {
            val where = File(File(tmp.root, "malformed-${name.replace(' ', '-')}"), "outbox")
            where.mkdirs()
            historyFile(where).writeBytes(bytes)
            val o = history(where)
            assertEquals(name, 0, o.unreadable.value)
            assertEquals(name, emptyList<SentEntry>(), o.sent.value)
            assertArrayEquals(name, bytes, historyFile(where).readBytes())
            val run = o.beginRun()!!
            val id = o.queued()
            now += 5 * second
            o.claim(run, 20, all).single()
            assertTrue(name, o.sent(run, id))
            o.endRun(run)
            val entry = SentEntry(p, destination, wall)
            assertEquals(name, listOf(entry), o.sent.value)
            assertEquals(name, listOf(entry), entries(historyFile(where).readText()))
            assertEquals(name, listOf(entry), history(where).sent.value)
        }
    }

    @Test fun sentFileIsNotARecord() {
        dir.mkdirs()
        val text = encoded(SentEntry(p, destination, wall - 1000))
        historyFile().writeText(text)
        File(dir, "sent.json.tmp").writeText("stage")
        val entry = SentEntry(p, destination, wall - 1000)
        val first = history()
        assertEquals(0, first.unreadable.value)
        assertEquals(listOf(entry), first.sent.value)
        assertTrue(first.items.value.isEmpty())
        // Its stage file is cleaned like any other.
        assertEquals(listOf("sent.json"), names())
        val second = history()
        assertEquals(0, second.unreadable.value)
        assertEquals(listOf(entry), second.sent.value)
        assertEquals(text, historyFile().readText())
        // Even unreadable, it is never a record and never garbage.
        historyFile().writeText("{")
        repeat(2) {
            val o = history()
            assertEquals(0, o.unreadable.value)
            assertEquals(emptyList<SentEntry>(), o.sent.value)
            assertEquals("{", historyFile().readText())
        }
        assertEquals(0, open().unreadable.value)
    }

    @Test fun otherMalformedJsonStillCounts() {
        dir.mkdirs()
        historyFile().writeText(encoded(SentEntry(p, destination, wall - 1000)))
        val others = listOf("notes.json", "Sent.json", "sent.json.json", "old-sent.json", "0123456789abcdef.json")
        for (name in others) File(dir, name).writeText("{")
        val disk = tree(dir)
        repeat(2) {
            val o = history()
            assertEquals(others.size, o.unreadable.value)
            assertEquals(listOf(SentEntry(p, destination, wall - 1000)), o.sent.value)
            assertEquals(disk, tree(dir))
        }
    }
}
