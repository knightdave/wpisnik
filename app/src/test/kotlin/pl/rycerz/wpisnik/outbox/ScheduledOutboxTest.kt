package pl.rycerz.wpisnik.outbox

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.workedExample
import java.io.File
import java.time.OffsetDateTime

class ScheduledOutboxTest {
    @get:Rule val tmp = TemporaryFolder()

    private val dir by lazy { File(tmp.root, "outbox") }
    private var elapsed = 0L
    private val time = OffsetDateTime.parse("2028-03-26T01:15:12+01:00")
    private val due = time.plusHours(2)
    private var wall = time.toInstant().toEpochMilli()
    private val draft = PostDraft("Low tide. The water is still.", "src/content/post", language = "en")
    private val destination = Destination("git@git.example.org:ola/blog.git", "main")
    private fun open() = Outbox(dir, { elapsed }, now = { wall })
    private fun file(id: String) = File(dir, "$id.json")
    private fun Outbox.claimIds(): List<String> {
        val run = beginRun()!!
        return try {
            claim(run, 10, Long.MAX_VALUE).map { it.id }
        } finally {
            endRun(run)
        }
    }

    private fun legacyRecord(): File {
        val box = open()
        val id = box.saveDraft(null, draft)!!
        val prepared = PostFile.prepare(workedExample, draft, due)
        assertTrue(box.queue(id, draft, prepared, due, destination, emptyList()) is QueueResult.Queued)
        return file(id)
    }

    @Test fun scheduledRecordsNeedTheirOwnVersionAndTheOriginalOffset() {
        val record = legacyRecord()
        val old = record.readText()
        assertFalse(old.contains("dueAt"))
        assertEquals(listOf(record.nameWithoutExtension), open().claimIds())
        val timed = old.replace("\"failures\":0", "\"failures\":0,\"dueAt\":\"$due\"")
        val versioned = timed.replace("\"version\":1", "\"version\":3")
        record.writeText(versioned)
        assertEquals(1, open().items.value.size)
        assertTrue(open().claimIds().isEmpty())
        wall = due.toInstant().toEpochMilli()
        assertEquals(listOf(record.nameWithoutExtension), open().claimIds())

        for (invalid in listOf(
            timed, old.replace("\"version\":1", "\"version\":3"),
            versioned.replace("\"dueAt\":\"$due\"", "\"dueAt\":\"2028-03-26T02:15:12Z\""),
            versioned.replace("\"draft\":false", "\"draft\":true"),
            versioned.replace("$due", "bad time"),
        )) {
            record.writeText(invalid)
            assertTrue(invalid, open().items.value.isEmpty())
            assertEquals(invalid, record.readText())
        }
    }

    @Test fun anOldVersionCannotSilentlyIgnoreATimeAndSendEarly() {
        val record = legacyRecord()
        record.writeText(record.readText().replace("\"failures\":0", "\"failures\":0,\"dueAt\":\"$due\""))
        assertTrue(open().claimIds().isEmpty())
    }

    private fun Outbox.schedule(at: OffsetDateTime, id: String = saveDraft(null, draft)!!): String {
        val prepared = PostFile.prepare(workedExample, draft, at)
        val result = queue(id, draft, prepared, at, destination, emptyList(), scheduled = true)
        assertTrue(result.toString(), result is QueueResult.Queued)
        return id
    }

    @Test fun onlyDuePostsCountTowardTheBatchAndTheyKeepQueueOrder() {
        val box = open()
        val a = box.schedule(due)
        val b = box.schedule(due.minusHours(1))
        assertTrue(box.hasWaiting())
        assertFalse(box.hasReady())
        assertNull(box.nanosUntilClaimable())
        assertEquals(due, open().items.value.first().queued!!.dueAt)
        val immediate = box.saveDraft(null, draft)!!
        box.queue(immediate, draft, PostFile.prepare(workedExample, draft, time), time, destination, emptyList())
        elapsed += Outbox.UNDO_WINDOW.toNanos()
        val run = box.beginRun()!!
        assertEquals(immediate, box.claim(run, 1, 1).single().id)
        assertTrue(box.sent(run, immediate))
        box.endRun(run)
        wall = due.minusHours(1).toInstant().toEpochMilli() - 1
        assertTrue(open().claimIds().isEmpty())
        wall++
        assertEquals(listOf(b), open().claimIds())
        wall = due.toInstant().toEpochMilli()
        assertEquals(listOf(a, b), open().claimIds())
        wall = time.toInstant().toEpochMilli()
        assertTrue(box.claimIds().isEmpty())
    }

    @Test fun undoAndDueTimeUseIndependentClocksAndEditClearsTheSchedule() {
        val box = open()
        val id = box.schedule(due)
        wall = due.toInstant().toEpochMilli()
        assertTrue(box.hasReady())
        assertEquals(Outbox.UNDO_WINDOW.toNanos(), box.nanosUntilClaimable())
        assertTrue(box.claimIds().isEmpty())
        assertEquals(draft, box.undo(id))
        assertFalse(file(id).readText().contains("dueAt"))
        assertTrue(file(id).readText().startsWith("""{"version":1,"""))
        assertSame(OutboxState.Unfinished, open().items.value.single().state)
        box.schedule(due.plusYears(20), id)
        elapsed += Outbox.UNDO_WINDOW.toNanos()
        assertNull(box.undo(id))
        assertFalse(box.hasReady())
        assertEquals(EditResult.Opened(draft), box.edit(id))
        wall = due.plusYears(21).toInstant().toEpochMilli()
        assertTrue(open().claimIds().isEmpty())
        assertNull(open().items.value.single().queued)
    }

    @Test fun theMarkProtectsTheTimeEvenForTextAlone() {
        val box = open()
        val id = box.schedule(due)
        elapsed += Outbox.UNDO_WINDOW.toNanos()
        wall = due.toInstant().toEpochMilli()
        val run = box.beginRun()!!
        box.claim(run, 1, Long.MAX_VALUE).single()
        val renamed = box.repath(run, id, "src/content/post/renamed.md")!!
        val mark = renamed.attemptOn("2".repeat(40))
        assertNotNull(mark.manifest)
        assertNotNull(box.markAttempt(run, id, mark))
        val original = file(id).readText()
        file(id).writeText(original.replace(due.toString(), due.minusHours(1).toString()))
        assertEquals(1, open().unreadable.value)
        file(id).writeText(original)
        assertTrue(box.attention(run, id, Attention.Failed, clearMark = false))
        box.endRun(run)
        val next = open()
        assertTrue(next.retry(id, Attention.Failed))
        val retry = next.beginRun()!!
        assertEquals(mark, next.claim(retry, 1, Long.MAX_VALUE).single().attempt)
        assertTrue(next.attention(retry, id, Attention.Uncertain(renamed.path), clearMark = false))
        next.endRun(retry)
        assertTrue(next.sendAgain(id))
        val queued = open().items.value.single().queued!!
        assertFalse(queued.attempted)
        assertEquals(renamed.path, queued.path)
        assertEquals(due, queued.dueAt)
        wall--
        assertTrue(open().claimIds().isEmpty())
    }

    @Test fun rejectDraftAndExpiredTimeEvenIfPayloadWritesUsedUpTheLead() {
        val files = object : OutboxFiles by DiskFiles {
            override fun write(file: File, bytes: ByteArray): Boolean {
                if (file.parentFile?.parentFile == dir) wall++
                return DiskFiles.write(file, bytes)
            }
        }
        val box = Outbox(dir, { elapsed }, { "0123456789abcdef" }, files, now = { wall })
        val id = box.saveDraft(null, draft)!!
        val before = file(id).readText()
        val prepared = PostFile.prepare(workedExample, draft, due)
        fun request(at: OffsetDateTime, post: PostDraft = draft) =
            box.queue(id, post, prepared, at, destination, emptyList(), scheduled = true)
        assertEquals(QueueResult.InvalidTime, request(due, draft.copy(draft = true)))
        assertEquals(QueueResult.InvalidTime, request(time.minusSeconds(1)))
        assertEquals(QueueResult.InvalidTime, request(time.plusMinutes(1)))
        assertEquals(before, file(id).readText())
        assertFalse(File(dir, id).exists())
        assertTrue(request(due) is QueueResult.Queued)
    }
}
