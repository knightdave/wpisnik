package pl.rycerz.wpisnik.outbox

import java.io.File
import java.time.OffsetDateTime
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.RecordingScheduler
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.PreparedCommit
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.PictureSpot
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.photos.ImportedPhoto

class QueuedPhotosTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dir by lazy { tmp.newFolder("outbox") }
    private val sites by lazy { SiteStore(File(tmp.root, "site")) }
    private val at = OffsetDateTime.parse("2026-03-01T10:00:00Z")
    private val dest = Destination("git@git.example.org:ola/blog.git", "main")
    private val folder = Folder("posts", true, "yaml", emptyList(), "{slug}.md", false, null, null, null, emptyList(), false)
    private val numbered = SiteProfile("plain", listOf(folder), folder.path, MediaRule("images", "/images", "slug-n"), null, null)
    private val bundle = numbered.copy(folders = listOf(folder.copy(bundle = true, fileName = "{slug}/index.md")),
        media = MediaRule("", "", "beside-post"))
    private fun open() = Outbox(dir) { 0L }
    private fun photo(n: Int) = ImportedPhoto(byteArrayOf(77, n.toByte()), "webp")
    private fun Outbox.draft(n: Int) = PostDraft("", "posts", photos = listOf(photos.save(photo(n))!!))
    private fun actions(box: Outbox) = OutboxActions(box, sites, { PostCache(File(tmp.root, "cache")) },
        RecordingScheduler()) { at }
    private fun record(id: String) = File(dir, "$id.json")

    @Test fun preparedPushBindsTheOriginalPhotoAndThePublishedPointerAcrossRestart() {
        val box = open()
        val draft = box.draft(1)
        val id = box.saveDraft(null, draft)!!
        val post = PostFile.prepare(numbered, draft, at)
        assertTrue(box.queue(id, draft, post, at, dest, emptyList()) is QueueResult.Queued)
        assertTrue(record(id).readText().startsWith("""{"version":4,"""))
        val restarted = open()
        val run = restarted.beginRun()!!
        val claim = restarted.claim(run, 1, Long.MAX_VALUE).single()
        val base = "a".repeat(40)
        val pointer = "b".repeat(40)
        val outputs = listOf(claim.blob, pointer)
        val entries = claim.files.mapIndexed { i, file -> TreeEntry(file.path, outputs[i], 0x81a4) }
        val prepared = PreparedCommit(base, "c".repeat(40), Identity("Ada", "ada@example.org"),
            at, claim.message, entries, emptyList())
        val mark = claim.bind(claim.attemptOn(base), outputs, prepared)
        assertNotNull(restarted.markAttempt(run, id, mark))
        restarted.endRun(run)
        val original = record(id).readText()
        for (old in listOf(base, pointer, prepared.id, "ada@example.org", dest.address, claim.files.last().blob)) {
            val changed = original.replace(old, "d".repeat(old.length))
            assertNotEquals(original, changed)
            record(id).writeText(changed)
            assertEquals(1, open().unreadable.value)
            assertEquals(changed, record(id).readText())
        }
        record(id).writeText(original)
        val next = open()
        val retry = next.beginRun()!!
        val restored = next.claim(retry, 1, Long.MAX_VALUE).single()
        assertEquals(mark, restored.attempt)
        assertArrayEquals(photo(1).bytes, next.payload(retry, restored)!!.last().bytes)
    }

    // As earlier versions saved it. Another number format or digest would strand the waiting post.
    @Test fun anAttemptFromAnEarlierVersionStillMatches() {
        fun id(n: Int) = "%040x".format(n)
        val files = List(11) { i ->
            if (i == 0) FileRecord("posts/a.md", id(1))
            else FileRecord("images/a-$i.webp", id(i + 1), PhotoRecord("%064x".format(i), "/images/a-$i.webp"))
        }
        val blobs = files.joinToString(",") { "\"${it.blob}\"" }
        val json = """{"parent":"${id(20)}","commit":"${id(21)}","name":"Ada","email":"ada@example.org",""" +
            """"blobs":[$blobs],"written":2047,"checksum":"160e243e98f5ed703e4da5703cd1dd9f169b7405614ca00970ac485b031c8756"}"""
        val saved = recordJson.decodeFromString<PreparedAttempt>(json)
        val mark = Attempt(id(20), "posts/a.md", id(1), "v4:")
        assertEquals(saved.checksum, saved.digest(mark, dest, at.toString(), "post: a", files, null))
        assertTrue(saved.matches(mark, dest, at.toString(), "post: a", files, null))
        assertEquals(json, recordJson.encodeToString(saved))
    }

    @Test fun aFullPostKeepsItsPreparedPushAcrossRestart() {
        val box = open()
        val draft = PostDraft("Fjords", "posts", photos = List(PostPhotos.LIMIT) { box.photos.save(photo(it))!! })
        val id = box.saveDraft(null, draft)!!
        assertTrue(box.queue(id, draft, PostFile.prepare(numbered, draft, at), at, dest, emptyList()) is QueueResult.Queued)
        val sending = open()
        val run = sending.beginRun()!!
        val claim = sending.claim(run, 1, Long.MAX_VALUE).single()
        val base = "a".repeat(40)
        val outputs = claim.files.map { it.blob }
        // The last photo is already on the site, so this push does not write it.
        val entries = claim.files.dropLast(1).map { TreeEntry(it.path, it.blob, 0x81a4) }
        val mark = claim.bind(claim.attemptOn(base), outputs, PreparedCommit(base, "c".repeat(40),
            Identity("Ada", "ada@example.org"), at, claim.message, entries, emptyList()))
        assertNotNull(sending.markAttempt(run, id, mark))
        sending.endRun(run)
        val next = open()
        assertEquals(0, next.unreadable.value)
        assertEquals(mark, next.claim(next.beginRun()!!, 1, Long.MAX_VALUE).single().attempt)
    }

    @Test fun queuedPhotosReserveNamesAcrossOfflineRestartAndUndoPreservesContent() {
        assertTrue(sites.create(Site(dest.address, dest.branch, numbered, Identity("A", "a@example.org"))))
        val first = open()
        val a = first.draft(1)
        val one = first.saveDraft(null, a)!!
        assertTrue(actions(first).send(one, a) is SendOutcome.Queued)
        val second = open()
        val b = second.draft(2)
        val two = second.saveDraft(null, b)!!
        val actions = actions(second)
        assertTrue(actions.send(two, b) is SendOutcome.Queued)
        assertEquals(b, actions.undo(two))
        assertArrayEquals(photo(2).bytes, second.photos.read(b.photos.single()))
        assertTrue(actions.send(two, b) is SendOutcome.Queued)
        val third = open()
        val run = third.beginRun()!!
        val claims = third.claim(run, 10, Long.MAX_VALUE)
        assertEquals(listOf(one, two), claims.map { it.id })
        claims.forEachIndexed { index, claim ->
            val n = index + 1
            val files = third.payload(run, claim)!!
            assertEquals(listOf(claim.path, "images/post-$n.webp"), files.map { it.path })
            assertTrue(files.first().bytes.decodeToString().contains("![](/images/post-$n.webp)"))
            assertArrayEquals(photo(n).bytes, files.last().bytes)
        }
    }

    @Test fun aTemporarilyRemovedImageStillReservesItsNumberWhileUndoCanRestoreIt() {
        val moved = numbered.copy(media = numbered.media.copy(folder = "elsewhere"))
        assertTrue(sites.create(Site(dest.address, dest.branch, moved, Identity("A", "a@example.org"))))
        val box = open()
        val placed = PostPhotos.place(numbered, box.draft(1), listOf(0), PictureSpot.Cursor(0)).draft
        val removed = placed.copy(text = "Waiting")
        assertNotNull(box.saveDraft(null, removed))
        val b = box.draft(2)
        val id = box.saveDraft(null, b)!!
        assertTrue(actions(box).send(id, b) is SendOutcome.Queued)
        assertTrue(record(id).readText().contains("elsewhere/post-2.webp"))
        assertTrue(PostFile.prepare(numbered, removed, at).photos.isEmpty())
    }

    @Test fun tenPhotoBundleMovesTogetherWithoutRewritingBodyOrBreakingRestart() {
        val box = open()
        val draft = PostDraft("Snow", "posts", photos = (1..10).map { box.photos.save(photo(it))!! })
        val id = box.saveDraft(null, draft)!!
        val prepared = PostFile.prepare(bundle, draft, at)
        assertEquals(QueueResult.Queued("posts/snow-2/index.md"),
            box.queue(id, draft, prepared, at, dest, listOf("posts/snow/index.md")))
        val restarted = open()
        val run = restarted.beginRun()!!
        val before = restarted.claim(run, 1, 1).single()
        val files = restarted.payload(run, before)!!
        assertEquals(11, files.size)
        assertTrue(files.all { it.path.startsWith("posts/snow-2/") })
        val after = restarted.repath(run, id, "posts/snow-3/index.md")!!
        val moved = restarted.payload(run, after)!!
        assertEquals(files.map { it.blobId }, moved.map { it.blobId })
        assertTrue(moved.all { it.path.startsWith("posts/snow-3/") })
        assertArrayEquals(prepared.bytes, moved.first().bytes)
        val again = open()
        assertEquals(moved.map { it.path }.toSet(), again.reservedPaths("other"))
    }

    @Test fun aMarkedQueueCannotSilentlyChangeAPhotoDestinationAtRestart() {
        val box = open()
        val draft = box.draft(1)
        val id = box.saveDraft(null, draft)!!
        val prepared = PostFile.prepare(numbered, draft, at)
        assertTrue(box.queue(id, draft, prepared, at, dest, emptyList()) is QueueResult.Queued)
        val restarted = open()
        val run = restarted.beginRun()!!
        val claim = restarted.claim(run, 1, Long.MAX_VALUE).single()
        val attempt = claim.attemptOn("a".repeat(40))
        assertNotNull(attempt.manifest)
        assertThrows(IllegalArgumentException::class.java) {
            restarted.markAttempt(run, id, attempt.copy(manifest = null))
        }
        assertNotNull(restarted.markAttempt(run, id, attempt))
        val original = record(id).readText()
        val stored = prepared.photos.single()
        val changed = original.replace(stored.path, "images/different-1.webp")
        assertNotEquals(original, changed)
        record(id).writeText(changed)
        val broken = open()
        assertEquals(1, broken.unreadable.value)
        assertTrue(broken.items.value.isEmpty())
        assertArrayEquals(photo(1).bytes, broken.photos.read(draft.photos.single()))
        assertEquals(changed, record(id).readText())
        record(id).writeText(original)
        val repaired = open()
        assertEquals(attempt, repaired.claim(repaired.beginRun()!!, 1, Long.MAX_VALUE).single().attempt)
    }

    @Test fun aFailedPhotoWriteDoesNotReplaceTheDraftOrLeaveAPartialQueue() {
        val data = photo(1)
        val blob = Publishers.blobId(data.bytes)
        val box = Outbox(dir, { 0L }, { "2".repeat(16) }, object : OutboxFiles by DiskFiles {
            override fun write(file: File, bytes: ByteArray) = file.name != blob && DiskFiles.write(file, bytes)
        })
        val draft = box.draft(1)
        val id = box.saveDraft(null, draft)!!
        val before = record(id).readBytes()
        assertEquals(QueueResult.WriteFailed, box.queue(id, draft, PostFile.prepare(numbered, draft, at), at, dest, emptyList()))
        assertArrayEquals(before, record(id).readBytes())
        assertFalse(File(dir, id).exists())
        val again = open()
        assertEquals(OutboxState.Unfinished, again.items.value.single().state)
        assertArrayEquals(data.bytes, again.photos.read(draft.photos.single()))
    }
}
