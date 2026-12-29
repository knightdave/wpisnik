package pl.rycerz.wpisnik.outbox

import java.io.File
import java.time.OffsetDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.RecordingScheduler
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.PictureSpot
import pl.rycerz.wpisnik.core.post.PostEdit
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.data.ChildRepository
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.PostReader
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.photos.ImportedPhoto
import pl.rycerz.wpisnik.workedExample

class OutboxEditTest {
    @get:Rule val temp = TemporaryFolder()
    private val dir by lazy { temp.newFolder("outbox") }
    private var now = 0L
    private fun store() = Outbox(dir, { now })
    private val time = OffsetDateTime.parse("2026-04-04T00:01:02+02:00")
    private val target = Destination("git@example.org:site.git", "trunk")
    private val raw = "---\ntitle: Fog\nlanguage: en\n---\n\nPier.\n\n![A](/media/img.webp)\n".encodeToByteArray()
    private val post = TreeEntry("src/content/post/fog.md", Publishers.blobId(raw), 0x81ed)
    private val image = TreeEntry("public/media/img.webp", "a".repeat(40), 0x81a4)

    private val folderRepository = ChildRepository("src", "../writing.git", null,
        "ssh://git@example.org/writing.git", null, "main", "1".repeat(40), "1".repeat(40), "saved", "secret", null)
    private val box by lazy { store() }
    private val base by lazy {
        requireNotNull(box.revisions.capture(target, workedExample, post, raw, listOf(post, image)))
    }
    private val original by lazy { box.revisions.open(base)!!.post.initial }
    private val edit by lazy { original.copy(draft = original.draft.copy(text = original.draft.text.replace("Pier.", "At the pier."))) }
    private fun Outbox.saved(value: PostEdit = edit) = requireNotNull(saveEdit(null, base, value))

    @Test fun anEditOfTheSamePathIsNeverDuplicatedOrConvertedToACreation() {
        assertTrue(box.items.value.isEmpty())
        val id = box.saved()
        assertEquals(id, box.editId(target, post.path))
        assertNull(box.saveEdit(null, base, original))
        assertNull(box.editId(target.copy(branch = "next"), post.path))
        assertNull(box.saveDraft(id, original.draft))
        val newPost = PostFile.prepare(workedExample, edit.draft, time)
        assertEquals(QueueResult.NotADraft, box.queue(id, edit.draft, newPost, time, target, emptyList()))
        assertEquals(QueueResult.NotADraft, box.queue(id, edit.draft, newPost, time.plusYears(20),
            target, emptyList(), scheduled = true))
        val restored = store()
        assertEquals(id, restored.editId(target, post.path))
        assertEquals(edit, restored.loadEdit(id))
        assertTrue(post.path in restored.reservedPaths("other"))
        assertNull(restored.saveEdit(id, base, edit.copy(strip = edit.strip + edit.strip)))
        assertEquals(edit, restored.loadEdit(id))
    }

    @Test fun updateKeepsIdentityPayloadOriginalPhotosAndUndoAcrossTheDraftBoundary() {
        val id = box.saved()
        assertEquals(QueueResult.WriteFailed, box.queueEdit(id, time, target.copy(branch = "next")))
        assertEquals(QueueResult.Queued(post.path), box.queueEdit(id, time, target))
        assertEquals(edit.draft, box.undo(id))
        assertEquals(edit, box.loadEdit(id))
        assertEquals(QueueResult.Queued(post.path), box.queueEdit(id, time, target))
        val restart = store()
        val run = restart.beginRun()!!
        val held = restart.claim(run, 1, 2000).single()
        val change = requireNotNull(held.change)
        assertEquals(post, change.original)
        assertEquals(listOf(image), change.retained)
        assertFalse(change.delete)
        assertThrows(IllegalStateException::class.java) { restart.repath(run, id, "other.md") }
        val payload = restart.payload(run, held)!!.single()
        assertEquals(post.path, payload.path)
        assertEquals(raw.decodeToString().replace("Pier.", "At the pier."), payload.bytes.decodeToString())
        assertNotNull(restart.markAttempt(run, id, held.attemptOn("b".repeat(40))))
        restart.endRun(run)
        assertEquals(EditResult.Attempted, store().edit(id))
    }

    @Test fun deleteHasNoReplacementFileAndOnlyAMarkedSubsetOfRemovalCandidates() {
        val id = box.saved(original)
        assertEquals(QueueResult.Queued(post.path), box.queueEdit(id, time, target, delete = true))
        val cold = store()
        val run = cold.beginRun()!!
        val claim = cold.claim(run, 1, 10).single()
        val change = requireNotNull(claim.change)
        assertTrue(change.delete)
        assertEquals(listOf(image), change.removals)
        assertTrue(claim.files.isEmpty())
        assertEquals(0L, claim.size)
        assertTrue(cold.payload(run, claim)!!.isEmpty())
        val tip = "b".repeat(40)
        assertThrows(IllegalArgumentException::class.java) { claim.attemptOn(tip, setOf("unrelated.png")) }
        val attempt = claim.attemptOn(tip, setOf(image.path))
        // Pin the persisted format independently of serializer defaults.
        assertEquals("be3a3473c1e2fcaca0f892b14edce68cd737eb829aab749df00072fcc516708b", attempt.manifest)
        assertNotEquals(attempt, claim.attemptOn(tip))
        assertNotNull(cold.markAttempt(run, id, attempt))
        cold.endRun(run)
        val again = store()
        val next = again.beginRun()!!
        val held = again.claim(next, 1, 10).single()
        assertEquals(attempt, held.attempt)
        assertEquals(setOf(post.path, image.path), held.absent)
        assertTrue(again.sent(next, id))
        again.endRun(next)
        val finished = store()
        assertTrue(finished.sent.value.isEmpty())
        assertTrue(finished.items.value.isEmpty())
        assertFalse(File(dir, "revisions/$base").exists())
    }

    @Test fun alteredRemovalCandidatesCannotAuthorizeDeletingAnotherImage() {
        val id = box.saved(original)
        assertEquals(QueueResult.Queued(post.path), box.queueEdit(id, time, target, delete = true))
        val file = File(dir, "$id.json")
        val json = file.readText()
        assertTrue(image.path in json)
        file.writeText(json.replace(image.path, "public/media/other.webp"))
        val cold = store()
        val run = cold.beginRun()!!
        assertTrue(cold.claim(run, 1, 2000).isEmpty())
        assertEquals(OutboxState.NeedsAttention(Attention.Damaged), cold.items.value.single().state)
        cold.endRun(run)
    }

    @Test fun aRepeatedAttemptCannotChangeTheSavedOutcomeUntilCleared() {
        val id = box.saved(original)
        assertEquals(QueueResult.Queued(post.path), box.queueEdit(id, time, target, delete = true))
        val cold = store()
        val run = cold.beginRun()!!
        val held = cold.claim(run, 1, 2000).single()
        val tip = "b".repeat(40)
        val attempt = held.attemptOn(tip, setOf(image.path))
        repeat(2) { assertNotNull(cold.markAttempt(run, id, attempt)) }
        assertThrows(IllegalArgumentException::class.java) { cold.markAttempt(run, id, held.attemptOn(tip)) }
        assertThrows(IllegalArgumentException::class.java) {
            cold.markAttempt(run, id, attempt.copy(base = "f".repeat(40)))
        }
        cold.endRun(run)
        val next = store()
        assertEquals(attempt, next.claim(next.beginRun()!!, 1, 2000).single().attempt)
    }

    @Test fun aFailedRecordWriteLeavesTheOriginalDraftAndNoFrozenPayload() {
        val id = box.saved()
        val file = File(dir, "$id.json")
        val before = file.readBytes()
        val faults = object : OutboxFiles by DiskFiles {
            override fun write(file: File, bytes: ByteArray) =
                file.name != "$id.json" && DiskFiles.write(file, bytes)
        }
        val failed = Outbox(dir, { now }, { error("not a new draft") }, faults)
        assertEquals(QueueResult.WriteFailed, failed.queueEdit(id, time, target))
        assertArrayEquals(before, file.readBytes())
        assertFalse(File(dir, id).exists())
        val cold = store()
        assertEquals(edit, cold.loadEdit(id))
        assertEquals(QueueResult.Queued(post.path), cold.queueEdit(id, time, target))
    }

    @Test fun oldBrokenImagesDoNotBlockTextEditsOrAuthorizeNewReferences() {
        val revision = box.revisions.capture(target, workedExample, post, raw, listOf(post))!!
        val value = edit.copy(draft = edit.draft.copy(text = "\nA ![view](/media/other.webp)."))
        val id = box.saveEdit(null, revision, value)!!
        assertEquals(QueueResult.WriteFailed, box.queueEdit(id, time, target))
        assertEquals(value, box.loadEdit(id))
        assertEquals(QueueResult.Queued(post.path), box.queueEdit(id, time, target,
            used = setOf("public/media/other.webp")))
        val cold = store()
        val held = cold.claim(cold.beginRun()!!, 1, 2000).single()
        val change = held.change!!
        assertTrue(change.retained.isEmpty())
        assertTrue(change.removals.isEmpty())
        assertEquals(listOf("public/media/other.webp"), change.required)
    }

    @Test fun onlyAnActualPhotoWriteForTheSameDestinationCountsAsANewImage() {
        val imported = box.photos.save(ImportedPhoto(byteArrayOf(21, 22, 23), "webp"))!!
        val draft = original.draft.copy(photos = listOf(imported))
        val first = box.saveDraft(null, draft)!!
        val prepared = PostFile.prepare(workedExample, draft, time)
        val photo = prepared.photos.single()
        val body = "View ![bay](${photo.url})."
        val id = box.saved(edit.copy(draft = edit.draft.copy(text = body)))
        assertEquals(QueueResult.WriteFailed, box.queueEdit(id, time, target))
        assertTrue(box.queue(first, draft, prepared, time, target.copy(branch = "other"), emptyList()) is QueueResult.Queued)
        assertEquals(QueueResult.WriteFailed, box.queueEdit(id, time, target))
        assertEquals(draft, box.undo(first))
        assertTrue(box.queue(first, draft, prepared, time, target, emptyList()) is QueueResult.Queued)
        assertEquals(QueueResult.Queued(post.path), box.queueEdit(id, time, target))
        val cold = store()
        val held = cold.claim(cold.beginRun()!!, 2, 20000)
        assertEquals(listOf(first, id), held.map { it.id })
        assertEquals(listOf(held.first().files.last().path), held.last().change!!.required)
    }

    @Test fun noOpAndAnOversizedSaveKeepTheExistingRecord() {
        val id = box.saved(original)
        assertEquals(QueueResult.WriteFailed, box.queueEdit(id, time, target))
        val large = edit.copy(draft = edit.draft.copy(text = "X".repeat(1024 * 1024)))
        assertNull(box.saveEdit(id, base, large))
        val cold = store()
        assertEquals(original, cold.loadEdit(id))
        assertEquals(OutboxState.Unfinished, cold.items.value.single().state)
    }

    @Test fun oldPostsWithMoreImagesThanADraftHoldsKeepTheirTextAndFullSetOfIdentities() = runBlocking {
        val bytes = (1..PostPhotos.LIMIT + 5).associate { "public/media/$it.webp" to byteArrayOf(it.toByte()) }
        val images = bytes.map { (path, data) -> image.copy(path = path, blobId = Publishers.blobId(data)) }
        val lines = images.joinToString("\n") { "![](/media/" + it.path.substringAfterLast('/') + ")" }
        val source = "---\ntitle: Fog\n---\n\nPier.\n\n$lines\n".encodeToByteArray()
        val file = post.copy(blobId = Publishers.blobId(source))
        val revision = box.revisions.capture(target, workedExample, file, source, images + file)!!
        val initial = box.revisions.open(revision)!!.post.initial
        assertTrue(initial.strip.isEmpty())
        val value = initial.copy(draft = initial.draft.copy(title = "Lake"))
        val id = box.saveEdit(null, revision, value)!!
        assertEquals(QueueResult.Queued(post.path), box.queueEdit(id, time, target, children = listOf(folderRepository)))
        val cold = store()
        val run = cold.beginRun()!!
        val claim = cold.claim(run, 1, 2000).single()
        assertEquals(images.toSet(), claim.change!!.retained.toSet())
        assertTrue(cold.payload(run, claim)!!.single().bytes.decodeToString().endsWith("$lines\n"))
        val receipt = PairReceipt("Ola", "ola@example.org", claim.files.map { it.blob },
            listOf(RepositoryStep(folderRepository.pin, "2".repeat(40))))
        assertNotNull(cold.markAttempt(run, id, claim.bindPair("3".repeat(40), receipt)))
        cold.endRun(run)
        val sites = SiteStore(File(temp.root, "site"))
        val site = Site(target.address, target.branch, workedExample)
        assertTrue(sites.create(site))
        val actions = OutboxActions(cold, sites, { error("no sync") }, RecordingScheduler()) { time }
        val copies = SavedCopies(cold, sites, actions, { _, entry -> bytes[entry.path] }, { ImportedPhoto(it, "webp") })
        assertTrue(copies.keep(copies.read(cold.posts.value.getValue(id))))
        val saved = copies.read(cold.posts.value.getValue(id))
        assertEquals(PostPhotos.LIMIT + 5, saved.photos.count { it.available })
        assertEquals(5, saved.photos.count { !it.include })
        val space = CopyCapacity()
        repeat(7) { assertTrue(space.take(8 shl 20)) }
        assertTrue(space.take((8 shl 20) - 1))
        assertFalse(space.take(2))
        assertTrue(space.take(1))
        assertNotNull(copies.start(saved, site, value.draft.folder))
        val fresh = cold.items.value.single()
        assertEquals(value.draft.text, fresh.draft.text)
        assertEquals(PostPhotos.LIMIT, fresh.draft.photos.size)
        assertTrue(fresh.draft.photos.all { cold.photos.read(it) != null })
    }

    @Test fun deleteFromHomeRequiresPermissionToQueueAndNeverConsumesLocalWork() {
        val sites = SiteStore(File(temp.root, "site"))
        val scheduler = RecordingScheduler()
        val actions = OutboxActions(box, sites, { PostCache(File(temp.root, "cache")) }, scheduler) { time }
        assertTrue(sites.create(Site(target.address, target.branch, workedExample)))
        assertEquals(SendOutcome.NoAuthor, actions.deletePost(base))
        assertTrue(sites.update { it.copy(author = Identity("A", "a@example.org")) })
        scheduler.confirms = false
        assertEquals(SendOutcome.NotScheduled, actions.deletePost(base))
        assertTrue(box.items.value.isEmpty())
        assertNull(box.editId(target, post.path))

        scheduler.confirms = true
        scheduler.calls.clear()
        val sent = actions.deletePost(base) as SendOutcome.Queued
        assertEquals(post.path, sent.path)
        assertEquals(listOf("afterSend PT5S", "afterSend PT0S"), scheduler.calls)
        assertTrue(box.items.value.single().queued!!.deleting)
        assertEquals(SendOutcome.NotADraft, actions.deletePost(base))
        assertEquals(original.draft, actions.undo(sent.id))
        assertTrue(box.items.value.isEmpty())
        assertNull(box.loadEdit(sent.id))
        assertNull(box.editId(target, post.path))
        val another = actions.deletePost(base) as SendOutcome.Queued
        assertEquals(original.draft, actions.undo(another.id))
        val id = box.saved(edit)
        assertEquals(SendOutcome.NotADraft, actions.deletePost(base))
        assertEquals(edit, store().loadEdit(id))
    }

    @Test fun aDeleteForAnotherDestinationLeavesNothingOnThePhone() {
        val sites = SiteStore(File(temp.root, "site"))
        val actions = OutboxActions(box, sites, { PostCache(File(temp.root, "cache")) }, RecordingScheduler()) { time }
        assertTrue(sites.create(Site(target.address, "another", workedExample, author = Identity("A", "a@example.org"))))
        assertEquals(SendOutcome.WriteFailed, actions.deletePost(base))
        assertTrue(box.items.value.isEmpty())
        assertTrue(store().items.value.isEmpty())
    }

    @Test fun actionsRequireAnAuthorAndAConfirmedRunBeforeSavingAnUpdateOrDelete() {
        val sites = SiteStore(File(temp.root, "site"))
        val scheduler = RecordingScheduler()
        val actions = OutboxActions(box, sites, { PostCache(File(temp.root, "cache")) }, scheduler) { time }
        val id = box.saved()
        assertEquals(SendOutcome.NoSite, actions.sendEdit(id))
        assertTrue(sites.create(Site(target.address, target.branch, workedExample)))
        assertEquals(SendOutcome.NoAuthor, actions.sendEdit(id))
        assertTrue(scheduler.calls.isEmpty())
        assertTrue(sites.update { it.copy(author = Identity("A", "a@example.org")) })
        scheduler.confirms = false
        assertEquals(SendOutcome.NotScheduled, actions.sendEdit(id))
        assertEquals(edit, store().loadEdit(id))
        assertEquals(listOf("afterSend PT5S"), scheduler.calls)
        scheduler.confirms = true
        scheduler.calls.clear()
        assertEquals(SendOutcome.Queued(id, post.path), actions.sendEdit(id))
        assertEquals(listOf("afterSend PT5S", "afterSend PT0S"), scheduler.calls)
        assertEquals(edit.draft, actions.undo(id))
        assertEquals(edit, store().loadEdit(id))
    }

    @Test fun oldRecordsStayVersionOneAndFreshMediaBelongsToTheEdit() {
        val draft = original.draft
        val old = box.saveDraft(null, draft)!!
        val json = File(dir, "$old.json").readText()
        assertTrue("\"version\":1" in json)
        assertFalse("\"editing\"" in json)
        val data = byteArrayOf(21, 22, 23)
        val imported = box.photos.save(ImportedPhoto(data, "webp"))!!
        val withNew = edit.copy(draft = edit.draft.copy(photos = listOf(imported)))
        val id = box.saved(withNew)
        assertEquals(QueueResult.Queued(post.path), box.queueEdit(id, time, target))
        val cold = store()
        val run = cold.beginRun()!!
        val claim = cold.claim(run, 1, 2000).single()
        val payload = cold.payload(run, claim)!!
        assertEquals(listOf(image), claim.change!!.retained)
        assertEquals(2, payload.size)
        assertTrue(payload.last().path.endsWith(imported.sha256 + ".webp"))
        assertArrayEquals(data, payload.last().bytes)
        assertEquals(old, cold.saveDraft(old, draft))
        assertEquals(json, File(dir, "$old.json").readText())
    }

    @Test fun anInterruptedEditCanKeepAPhotoAttachedAgainUnderTheSameName() = runBlocking {
        val bytes = byteArrayOf(21, 22, 23)
        val photo = box.photos.save(ImportedPhoto(bytes, "webp"))!!
        val draft = original.draft.copy(photos = listOf(photo))
        val added = PostFile.prepare(workedExample, draft, time).photos.single()
        val source = raw.decodeToString().replace("/media/img.webp", added.url).encodeToByteArray()
        val file = post.copy(blobId = Publishers.blobId(source))
        val existing = image.copy(path = added.path, blobId = Publishers.blobId(bytes))
        val revision = box.revisions.capture(target, workedExample, file, source, listOf(file, existing))!!
        val opened = box.revisions.open(revision)!!.post.initial
        val edit = opened.copy(draft = opened.draft.copy(photos = listOf(photo)))
        val id = box.saveEdit(null, revision, edit)!!
        assertEquals(QueueResult.Queued(post.path), box.queueEdit(id, time, target, children = listOf(folderRepository)))
        now += 6_000_000_000L
        val run = box.beginRun()!!
        val claim = box.claim(run, 1, 2000).single()
        assertTrue(claim.change!!.retained.isEmpty())
        assertEquals(existing.blobId, claim.files.last().blob)
        val receipt = PairReceipt("Ola", "ola@example.org", claim.files.map { it.blob },
            listOf(RepositoryStep(folderRepository.pin, "2".repeat(40))))
        assertNotNull(box.markAttempt(run, id, claim.bindPair("3".repeat(40), receipt)))
        box.endRun(run)

        val sites = SiteStore(File(temp.root, "site"))
        fun reader(store: Outbox) = SavedCopies(store, sites,
            OutboxActions(store, sites, { error("no sync") }, RecordingScheduler()) { time },
            { _, _ -> error("already on the phone") }, { ImportedPhoto(it, "webp") })
        val copies = reader(box)
        val reading = copies.read(box.posts.value.getValue(id))
        assertEquals(2, reading.photos.size)
        assertTrue(copies.keep(reading))
        val cold = store()
        val saved = reader(cold).read(cold.posts.value.getValue(id))
        assertTrue(cold.items.value.isEmpty())
        assertTrue(saved.photos.all { it.available })
        assertEquals(listOf("A", photo.description), saved.photos.map { it.description })
    }

    @Test fun stoppingADeleteKeepsOnlyLocalImagesAndStartsAFreshDraftOnlyOnRequest() = runBlocking {
        val site = Site(target.address, target.branch, workedExample)
        val sites = SiteStore(File(temp.root, "site"))
        assertTrue(sites.create(site))
        val scheduler = RecordingScheduler()
        val data = byteArrayOf(21, 22, 23)
        val exact = image.copy(blobId = Publishers.blobId(data))
        val revision = box.revisions.capture(target, workedExample, post, raw, listOf(post, exact))!!
        val extra = box.photos.save(ImportedPhoto(byteArrayOf(91, 92, 93), "webp"))!!
        val placed = PostPhotos.place(workedExample, edit.draft.copy(photos = listOf(extra)), listOf(0), PictureSpot.Cursor(0)).draft
        val id = box.saveEdit(null, revision, edit.copy(draft = placed))!!
        val child = folderRepository
        val pin = child.pin
        assertEquals(QueueResult.Queued(post.path), box.queueEdit(id, time, target, delete = true, children = listOf(child)))
        now += 6_000_000_000L
        val run = box.beginRun()!!
        val claim = box.claim(run, 1, 2000).single()
        val receipt = PairReceipt("Ola", "ola@example.org", emptyList(), listOf(RepositoryStep(pin, "2".repeat(40))))
        assertNotNull(box.markAttempt(run, id, claim.bindPair("3".repeat(40), receipt)))
        assertTrue(box.attention(run, id, Attention.Failed, clearMark = false))
        box.endRun(run)

        fun copies(store: Outbox, bytes: () -> ByteArray) = SavedCopies(store, sites,
            OutboxActions(store, sites, { error("no sync") }, scheduler) { time },
            { _, entry -> assertEquals(exact, entry); bytes() }, { ImportedPhoto(it, "webp") })
        val reading = box.posts.value.getValue(id)
        assertTrue(reading.deleting)
        assertFalse(copies(box) { byteArrayOf(0) }.read(reading).photos.first().available)
        for (error in listOf(IllegalStateException(), IllegalArgumentException())) {
            assertFalse(copies(box) { throw error }.read(reading).photos.first().available)
        }
        val reader = PostReader(sites, box, HostKeyStore(File(temp.root, "keys")), temp.root) {
            error("a missing cache must not trigger sign-in")
        }
        val offlineRead = SavedCopies(box, sites,
            OutboxActions(box, sites, { error("no sync") }, scheduler) { time }, reader::cachedImage)
        assertFalse(offlineRead.read(reading).photos.first().available)
        val first = copies(box) { data }
        val checked = first.read(reading)
        assertTrue(checked.photos.all { it.available })
        val payload = File(dir, "$id/${exact.blobId}")
        payload.parentFile!!.mkdirs()
        payload.writeBytes(byteArrayOf(0))
        assertTrue(first.keep(checked))
        assertArrayEquals(data, payload.readBytes())

        val cold = store()
        val offline = copies(cold) { error("a saved copy must not need the cache") }
        val retained = offline.read(cold.posts.value.getValue(id))
        assertEquals(2, retained.photos.size)
        assertTrue(retained.photos.all { it.available })
        assertTrue(cold.items.value.isEmpty())
        assertNull(cold.saveEdit(null, revision, edit))
        assertEquals(QueueResult.NotADraft, cold.queueDelete(revision, time, target))
        val folder = edit.draft.folder
        assertNull(offline.start(retained, site, "elsewhere"))
        val fresh = offline.start(retained, site, folder)!!
        assertNotEquals(id, fresh)
        val again = store()
        val item = again.items.value.single()
        assertNull(item.queued)
        assertNull(again.editRevision(fresh))
        assertEquals(placed.text, item.draft.text)
        assertEquals(placed.photos.single(), item.draft.photos.last())
        assertEquals("A", item.draft.photos.first().description)
        assertArrayEquals(data, again.photos.read(item.draft.photos.first()))
        assertNotNull(again.posts.value.getValue(id).savedAt)
        assertTrue(scheduler.calls.isEmpty())
    }

    @Test fun queueReservesRoomForTheLargestRemovalMarkAndARefusal() {
        // The large image list is original Markdown, not a phone import. It needs no local image bytes.
        val entries = (1..8000).map { image.copy(path = "public/media/$it.webp") }
        val text = entries.joinToString("\n") { "![](/media/" + it.path.substringAfterLast('/') + ")" }
        val source = text.encodeToByteArray()
        val entry = post.copy(blobId = Publishers.blobId(source))
        val revision = box.revisions.capture(target, workedExample, entry, source, entries + entry)!!
        val small = box.revisions.open(revision)!!.post.initial.let { it.copy(draft = it.draft.copy(text = "X")) }
        val id = box.saveEdit(null, revision, small)!!
        assertEquals(QueueResult.Queued(post.path), box.queueEdit(id, time, target, delete = true))
        val file = File(dir, "$id.json")
        val room = (960 * 1024 - file.length()).toInt()
        assertTrue(room > 0)
        assertEquals(small.draft, box.undo(id))
        val larger = small.copy(draft = small.draft.copy(text = "X".repeat(room)))
        assertEquals(id, box.saveEdit(id, revision, larger))
        val before = file.readBytes()
        assertEquals(QueueResult.WriteFailed, box.queueEdit(id, time, target, delete = true))
        assertArrayEquals(before, file.readBytes())
        assertEquals(larger, store().loadEdit(id))
    }

    @Test fun aDamagedBaseNeverBecomesAnOverwriteOrAChangedPath() {
        val id = box.saved()
        File(dir, "revisions/$base").writeText("broken")
        assertEquals(QueueResult.WriteFailed, box.queueEdit(id, time, target))
        val restored = store()
        assertEquals(edit.draft, restored.items.value.single().draft)
        assertNull(restored.loadEdit(id))
        assertEquals(id, restored.editId(target, post.path))
        val wrong = restored.revisions.capture(target.copy(branch = "next"), workedExample, post, raw, listOf(post, image))
        assertNotEquals(base, wrong)
        assertNull(restored.loadEdit(id))
        assertEquals(base, restored.revisions.capture(target, workedExample, post, raw, listOf(post, image)))
        assertEquals(edit, restored.loadEdit(id))
        assertEquals(QueueResult.Queued(post.path), restored.queueEdit(id, time, target))
    }

    @Test fun deleteNamesThePublishedPostAndUndoRestoresTheChangedTitle() {
        val changed = edit.copy(draft = edit.draft.copy(title = "Lake"))
        val id = box.saved(changed)
        assertEquals(QueueResult.Queued(post.path), box.queueEdit(id, time, target, delete = true))
        val queued = box.items.value.single().queued!!
        assertEquals("Fog", queued.title)
        assertEquals("delete: Fog", queued.message)
        assertEquals(changed.draft, box.undo(id))
        assertEquals(changed, box.loadEdit(id))
    }

    @Test fun aColdInventoryKeepsLiveSourcesAndSweepsOnlyUnownedRegularCopiesAndStages() {
        val id = box.saved()
        val root = File(dir, "revisions")
        val kept = File(root, base)
        val unused = box.revisions.capture(target.copy(branch = "other"), workedExample, post, raw, listOf(post, image))!!
        val orphan = File(root, unused)
        val stage = File(root, "$base.tmp").apply { writeText("partial") }
        val unrelated = File(root, "notes").apply { writeText("keep") }
        val damaged = File(dir, "0123456789abcdef.json").apply { writeText("damaged") }
        assertEquals(1, store().unreadable.value)
        assertTrue(orphan.exists())
        assertTrue(damaged.delete())
        val cold = store()
        assertFalse(orphan.exists())
        assertFalse(stage.exists())
        assertTrue(unrelated.exists())
        assertTrue(kept.exists())
        assertEquals(edit, cold.loadEdit(id))
        assertEquals(QueueResult.Queued(post.path), cold.queueEdit(id, time, target))
        val next = store()
        assertEquals(edit, next.loadEdit(id))
        assertTrue(next.discard(id))
        store()
        assertFalse(kept.exists())
    }
}
