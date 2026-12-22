package pl.rycerz.wpisnik.outbox

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import org.junit.rules.Timeout
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.CheckResult
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.GitTransfer
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.LfsAccess
import pl.rycerz.wpisnik.core.git.LfsFailure
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.Preparation
import pl.rycerz.wpisnik.core.git.PreparedCommit
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.SyncProgress
import pl.rycerz.wpisnik.core.git.SyncResult
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.post.PostFile.Layout
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.data.CredentialsUnreadable
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.trustForTest
import pl.rycerz.wpisnik.outbox.OutboxState.NeedsAttention
import pl.rycerz.wpisnik.outbox.OutboxState.Sending
import pl.rycerz.wpisnik.outbox.OutboxState.Waiting
import pl.rycerz.wpisnik.photos.ImportedPhoto
import pl.rycerz.wpisnik.workedExample
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.OffsetDateTime
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class OutboxSenderTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout.seconds(60)

    /** Thrown by a publisher where a test lets the process end: nothing after it runs. */
    private class Death : Error("the process ends here")

    /**
     * A scripted publisher modelling a local ref: [tip] is what [syncedTip] reads, [tree] is the tree at it. [sync] answers
     * it; [advance] moves it as a sync, a check or a rebuild inside publish does when another writer moved the branch.
     * [publish] runs the next [script] step, or [land]s the changes as the real one does on the tip it holds. Every
     * network call is recorded in [calls].
     */
    private class FakePublisher(@Volatile var tip: String) : Publisher {
        val tree = LinkedHashMap<String, TreeEntry>()
        private val blobs = HashMap<String, ByteArray>()
        @Volatile var branch: String? = "main"
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val published: MutableList<List<Change>> = Collections.synchronizedList(mutableListOf())
        val authors: MutableList<Identity> = Collections.synchronizedList(mutableListOf())
        val script = ArrayDeque<(List<Change>) -> PublishResult>()
        @Volatile var syncFailure: Exception? = null
        @Volatile var onSync: () -> Unit = {}
        @Volatile var onCheck: () -> Unit = {}
        @Volatile var onClose: () -> Unit = {}
        @Volatile var check: () -> CheckResult = { CheckResult("main", listOf("main"), canPush = true, filterSupported = true) }
        @Volatile var closed = 0
        private var commits = 0

        fun put(path: String, bytes: ByteArray, mode: Int = REGULAR) {
            tree[path] = TreeEntry(path, Publishers.blobId(bytes), mode)
            blobs[path] = bytes
        }

        fun bytesAt(path: String): ByteArray? = blobs[path]

        private fun commit(): String = "%040x".format(++commits)

        /** Another writer changed the branch by [change], and this publisher's ref followed. */
        fun advance(change: () -> Unit = {}) {
            change()
            tip = commit()
        }

        /**
         * What the real publisher does on the tip it holds: Stale for the first change whose expect does not hold or
         * whose path has a file above it, else one commit per change, and the ref moves.
         */
        fun land(changes: List<Change>): PublishResult {
            val staged = LinkedHashMap(tree)
            for ((index, change) in changes.withIndex()) {
                for ((path, expected) in change.expect) {
                    val actual = staged[path]?.blobId
                    if (actual != expected) return PublishResult.Stale(index, path, actual)
                }
                for (path in change.writes.keys) {
                    val blocker = path.indices.filter { path[it] == '/' }.map { path.substring(0, it) }.firstOrNull { it in staged }
                    if (blocker != null) return PublishResult.Stale(index, blocker, staged.getValue(blocker).blobId)
                }
                for ((path, bytes) in change.writes) staged[path] = TreeEntry(path, Publishers.blobId(bytes), REGULAR)
            }
            val ids = changes.map { change ->
                change.writes.forEach { (path, bytes) -> put(path, bytes) }
                commit()
            }
            tip = ids.last()
            return PublishResult.Done(ids, tip, 1)
        }

        override fun syncedBranch(): String? = branch
        override fun syncedTip(): String? = tip

        override fun check(): CheckResult {
            calls += "check"
            onCheck()
            return check.invoke()
        }

        override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult {
            calls += if (allowFullTip) "sync full tip" else "sync"
            syncFailure?.let { throw it }
            onSync()
            return SyncResult(tip, true)
        }

        override fun list(prefix: String): List<TreeEntry> = tree.values.filter { it.path.startsWith(prefix) }
        override fun read(path: String): ByteArray? = blobs[path]
        override fun fetch(paths: List<String>): Map<String, ByteArray> = error("unexpected call: fetch")

        var upload: () -> Unit = { error("unexpected photo upload") }

        override fun uploadPhotos(expectedTip: String, photos: Collection<ByteArray>, access: LfsAccess,
            transfer: GitTransfer, remainingMillis: Long) {
            calls += "upload"
            upload()
        }

        override fun prepare(changes: List<Change>, author: Identity): Preparation {
            var parent = tip
            val records = changes.map { change ->
                check(change.expectedTip == tip)
                val writes = change.writes.map { (path, data) ->
                    TreeEntry(path, Publishers.blobId(data), change.writeModes[path] ?: REGULAR)
                }
                val id = Publishers.blobId(listOf(parent, author, change.time, change.message, writes, change.deletes)
                    .joinToString().encodeToByteArray())
                PreparedCommit(parent, id, author, change.time, change.message, writes, change.deletes.toList())
                    .also { parent = id }
            }
            return Preparation.Ready(records) { publish(changes, author) }
        }

        override fun publish(changes: List<Change>, author: Identity): PublishResult {
            calls += "publish"
            published += changes
            authors += author
            val step = synchronized(script) { script.removeFirstOrNull() }
            return if (step != null) step(changes) else land(changes)
        }

        override fun close() {
            closed++
            onClose()
        }
    }

    /** The real file operations, with points where a test fails one or interrupts the thread during one. */
    private class SeamFiles : OutboxFiles {
        /** True fails the write: atomicWrite's false, nothing replaced. */
        @Volatile var onWrite: (File, ByteArray) -> Boolean = { _, _ -> false }
        /** True fails the folder sync. */
        @Volatile var onSync: () -> Boolean = { false }
        @Volatile var onRead: (Path) -> Unit = {}

        override fun list(dir: Path): List<Path> = DiskFiles.list(dir)

        override fun read(file: Path): ByteArray {
            onRead(file)
            return DiskFiles.read(file)
        }

        override fun write(file: File, bytes: ByteArray): Boolean = !onWrite(file, bytes) && DiskFiles.write(file, bytes)
        override fun delete(path: Path): Boolean = DiskFiles.delete(path)
        override fun sync(dir: File): Boolean = !onSync() && DiskFiles.sync(dir)
    }

    private val second = 1_000_000_000L
    private val address = "git@git.example.org:ola/blog.git"
    private val author = Identity("Ola Nowak", "ola@example.org")
    private val layout = Layout("src/content/post", "{slug}.md", false)
    private val sentAt = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private val earlierBase = "b".repeat(40)

    private fun text(n: Int) = "Rain over the old bridge, day $n.\n"
    private fun bytes(n: Int) = "---\ntitle: \"Rain $n\"\npublishDate: \"2026-12-02T13:05:12.000Z\"\n---\n\n${text(n)}".encodeToByteArray()
    private fun blob(n: Int) = Publishers.blobId(bytes(n))
    private fun path(n: Int, suffix: String = "", folder: String = layout.folder) = "$folder/rain-$n$suffix.md"
    private fun at(n: Int): OffsetDateTime = sentAt.plusMinutes(n.toLong())
    private fun site(profile: SiteProfile = workedExample, address: String = this.address) =
        Site(address, null, profile, author, resolvedBranch = "main")
    private fun SiteProfile.withRule(rule: DraftRule?) =
        copy(folders = folders.map { if (it.path == layout.folder) it.copy(draft = rule) else it })
    private fun Change.path() = writes.keys.single()

    /** One app with its own stores in a folder of its own, a fake elapsed clock and a sleep that advances it. */
    private inner class Env(name: String, site: Site? = site(), val tip: String = "a".repeat(40)) {
        val root: File = tmp.newFolder(name)
        val dir = File(root, "outbox")
        @Volatile var now = 7L * 24 * 3600 * second
        @Volatile var clock: () -> Long = { now }
        val sleeps = mutableListOf<Duration>()
        var onSleep: () -> Unit = {}
        val files = SeamFiles()
        private var ids = 0x1000L
        val outbox = Outbox(dir, { clock() }, { "%016x".format(ids++) }, files)
        @Volatile var readSite: (Path) -> ByteArray = Files::readAllBytes
        val sites = SiteStore(File(root, "site"), {}, { readSite(it) })
        val keys = HostKeyStore(File(root, "host-keys.json"))
        val cache = PostCache(File(root, "post-cache.json"))
        val publisher = FakePublisher(tip)
        @Volatile var opened = 0
        var authFailure: Exception? = null
        var onAuth: () -> Unit = {}
        var limits = SendLimits()
        val address = site?.address ?: this@OutboxSenderTest.address

        init {
            if (site != null) assertTrue(sites.create(site))
        }

        var restricted = false
        fun sender() = OutboxSender(outbox, sites, keys, { onAuth(); authFailure?.let { throw it }; Auth.SshKey(ByteArray(0)) }, { cache },
            { _, _, _ -> opened++; publisher }, limits, { restricted }) { sleeps += it; now += it.toNanos(); onSleep() }

        /** One run; afterwards no item is claimed and the publisher it opened is closed. */
        fun run(): SendRun = sender().run().also { settled() }

        fun settled() {
            assertTrue(outbox.items.value.none { it.state == Sending })
            assertEquals(opened, publisher.closed)
        }

        fun queue(n: Int, destination: Destination = Destination(address, "main"), draftRule: DraftRule? = null,
            folder: String = layout.folder, rendered: String = path(n, folder = folder), expected: String = rendered): String {
            val draft = PostDraft(text(n), folder, draft = draftRule != null)
            val id = outbox.saveDraft(null, draft)!!
            val prepared = PostFile.Prepared(layout.copy(folder = folder), rendered, bytes(n), "post: Rain $n", "Rain $n", draftRule)
            assertEquals(QueueResult.Queued(expected), outbox.queue(id, draft, prepared, at(n), destination, emptyList()))
            return id
        }

        /** A row parked for the user: it keeps its name reserved but is not sent. */
        fun park(id: String, reason: Attention = Attention.KeyNotOnServer) {
            val run = outbox.beginRun()!!
            try {
                outbox.claim(run, 100, Long.MAX_VALUE).single { it.id == id }
                assertTrue(outbox.attention(run, id, reason, clearMark = false))
            } finally {
                outbox.endRun(run)
            }
        }

        fun queuedPastGrace(vararg ns: Int): List<String> = ns.map { queue(it) }.also { now += 5 * second }

        /** Leaves a mark as an earlier run that died during its push would have. */
        fun mark(id: String, base: String) {
            val run = outbox.beginRun()!!
            try {
                val claim = outbox.claim(run, 100, Long.MAX_VALUE).single { it.id == id }
                assertNotNull(outbox.markAttempt(run, id, Attempt(base, claim.path, claim.blob)))
            } finally {
                outbox.endRun(run)
            }
        }

        fun state(id: String) = outbox.items.value.single { it.id == id }.state
        fun gone(id: String) = outbox.items.value.none { it.id == id }
        fun record(id: String): JsonObject = Json.parseToJsonElement(File(dir, "$id.json").readText()).jsonObject
        private fun queued(id: String) = record(id).getValue("queued").jsonObject
        fun storedAttempt(id: String): Attempt? = queued(id).getValue("attempt").let { if (it is JsonNull) null else Json.decodeFromJsonElement<Attempt>(it) }

        // Check the durable push inputs before comparing the fields common to all record versions.
        fun attempt(id: String): Attempt? {
            val attempt = storedAttempt(id) ?: return null
            val plan = attempt.prepared ?: return attempt
            assertEquals(attempt.blob, plan.blobs.first())
            assertEquals(40, plan.commit.length)
            assertEquals(40, plan.parent.length)
            assertEquals(64, plan.checksum.length)
            assertTrue(attempt.manifest!!.startsWith("v4:"))
            return attempt.copy(prepared = null, manifest = attempt.manifest.removePrefix("v4:").ifEmpty { null })
        }
        fun failures(id: String) = queued(id).getValue("failures").jsonPrimitive.int
        fun pathOf(id: String) = queued(id).getValue("path").jsonPrimitive.content
        fun payload(id: String, n: Int) = File(dir, "$id/${blob(n)}").readBytes()
        fun hasAttention(id: String) = record(id).getValue("attention") !is JsonNull

        /** The user presses Retry as soon as [id] shows [state], inside the store's change, while the run goes on. */
        fun retryWhen(id: String, state: OutboxState): Job = CoroutineScope(Dispatchers.Unconfined).launch {
            outbox.items.collect { items ->
                if (items.firstOrNull { it.id == id }?.state == state) outbox.retry(id, (state as NeedsAttention).reason)
            }
        }
    }

    @Test fun existingUpdateAndFreshPostStopAfterThreeMovesThenResumeOnceInOrder() {
        val e = Env("advancing")
        val destination = Destination(e.address, "main")
        val entry = TreeEntry(path(1), blob(1), REGULAR)
        e.publisher.put(path(1), bytes(1))
        val revision = e.outbox.revisions.capture(destination, workedExample, entry, bytes(1), listOf(entry))!!
        val before = e.outbox.revisions.open(revision)!!.post.initial
        val edit = before.copy(draft = before.draft.copy(text = text(2)))
        val id = e.outbox.saveEdit(null, revision, edit)!!
        assertEquals(QueueResult.Queued(path(1)), e.outbox.queueEdit(id, sentAt, destination))
        val fresh = e.queuedPastGrace(3).single()
        repeat(3) {
            e.publisher.script += { changes ->
                assertEquals(listOf(path(1), path(3)), changes.map { it.path() })
                assertTrue(changes.all { it.expectedTip == e.publisher.tip })
                e.publisher.advance()
                PublishResult.Moved(e.publisher.tip)
            }
        }
        assertEquals(SendRun.Retry, e.run())
        assertEquals(3, e.publisher.published.size)
        assertEquals(listOf(id, fresh), e.outbox.items.value.map { it.id })
        for (item in e.outbox.items.value) {
            assertTrue(item.state is Waiting)
            assertFalse(item.queued!!.attempted)
        }
        assertArrayEquals(bytes(1), e.publisher.bytesAt(path(1)))
        assertNull(e.publisher.bytesAt(path(3)))
        assertEquals(SendRun.Finished, e.run())
        assertEquals(4, e.publisher.published.size)
        assertTrue(e.gone(id) && e.gone(fresh))
        assertTrue(text(2).trim() in e.publisher.bytesAt(path(1))!!.decodeToString())
        assertArrayEquals(bytes(3), e.publisher.bytesAt(path(3)))
    }

    @Test fun existingChangesCannotUseTheCreationPathWhenTheSourceHasGone() {
        for (delete in listOf(false, true)) {
            val e = Env("change-$delete")
            val destination = Destination(e.address, "main")
            val entry = TreeEntry(path(1), blob(1), 0x81a4)
            val revision = e.outbox.revisions.capture(destination, workedExample, entry, bytes(1), listOf(entry))!!
            val before = e.outbox.revisions.open(revision)!!.post.initial
            val edit = before.copy(draft = before.draft.copy(text = text(2)))
            val id = e.outbox.saveEdit(null, revision, edit)!!
            assertEquals(QueueResult.Queued(path(1)), e.outbox.queueEdit(id, sentAt, destination, delete))
            e.now += 5 * second
            assertEquals(SendRun.Finished, e.run())
            assertTrue(e.publisher.published.isEmpty())
            assertEquals(NeedsAttention(Attention.Stale(path(1), null, existing = true)), e.state(id))
            assertEquals(edit, e.outbox.loadEdit(id))
        }
    }

    @Test fun nothingToClaimIsFinished() {
        val e = Env("empty")
        assertEquals(SendRun.Finished, e.run())
        e.outbox.saveDraft(null, PostDraft("Fog over the harbour.\n", layout.folder))
        assertEquals(SendRun.Finished, e.run())
        assertEquals(0, e.opened)
        assertEquals(emptyList<Duration>(), e.sleeps)
    }

    @Test fun graceRunningIsWaitedFor() {
        val e = Env("grace")
        val id = e.queue(1)
        e.now += 2 * second
        assertEquals(SendRun.Finished, e.run())
        assertEquals(listOf(Duration.ofSeconds(3)), e.sleeps)
        assertEquals(listOf(path(1)), e.publisher.published.single().map { it.path() })
        assertTrue(e.gone(id))
    }

    @Test fun secondRunEndsWithRetry() {
        val e = Env("second")
        val id = e.queuedPastGrace(1).single()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        e.publisher.script += { changes ->
            inside.countDown()
            assertTrue(release.await(30, SECONDS))
            e.publisher.land(changes)
        }
        val first = AtomicReference<SendRun>()
        val running = thread { first.set(e.sender().run()) }
        try {
            assertTrue(inside.await(30, SECONDS))
            val record = e.record(id)
            assertEquals(SendRun.Retry, e.sender().run())
            assertEquals(Sending, e.state(id))
            assertEquals(record, e.record(id))
            assertEquals(1, e.opened)
            assertEquals(listOf("sync", "publish"), e.publisher.calls)
        } finally {
            release.countDown()
            running.join(30_000)
        }
        assertEquals(SendRun.Finished, first.get())
        assertTrue(e.gone(id))
        e.settled()
    }

    @Test fun oneChangePerItemInOrderAndOnePublish() {
        val e = Env("order")
        val ids = e.queuedPastGrace(1, 2, 3)
        assertEquals(SendRun.Finished, e.run())
        val changes = e.publisher.published.single()
        assertEquals(listOf(path(1), path(2), path(3)), changes.map { it.path() })
        changes.forEachIndexed { i, change ->
            val n = i + 1
            assertEquals("post: Rain $n", change.message)
            assertArrayEquals(bytes(n), change.writes.getValue(path(n)))
            assertEquals(emptySet<String>(), change.deletes)
            assertEquals(mapOf(path(n) to null), change.expect)
            assertEquals(at(n), change.time)
        }
        assertEquals(listOf(author), e.publisher.authors)
        assertEquals(listOf("sync", "publish"), e.publisher.calls)
        ids.forEach { assertTrue(e.gone(it)) }
        assertEquals(setOf(path(1), path(2), path(3)), e.cache.posts().map { it.path }.toSet())
    }

    @Test fun attemptMarksAreWrittenBeforePublish() {
        val e = Env("marks")
        val ids = e.queuedPastGrace(1, 2)
        e.publisher.script += { changes ->
            ids.forEachIndexed { i, id -> assertEquals(Attempt(e.tip, path(i + 1), blob(i + 1)), e.attempt(id)) }
            e.publisher.land(changes)
        }
        assertEquals(SendRun.Finished, e.run())
        assertEquals(1, e.publisher.published.size)
        ids.forEach { assertTrue(e.gone(it)) }
    }

    @Test fun deliveredByReconciliation() {
        val e = Env("delivered")
        val id = e.queuedPastGrace(1).single()
        e.mark(id, earlierBase)
        e.publisher.put(path(1), bytes(1))
        val changes = e.cache.changes.value
        assertEquals(SendRun.Finished, e.run())
        assertEquals(listOf("sync"), e.publisher.calls)
        assertTrue(e.gone(id))
        assertTrue(e.cache.changes.value > changes)
        assertEquals(listOf(path(1)), e.cache.posts().map { it.path })
    }

    @Test fun unpushedByReconciliation() {
        val e = Env("unpushed")
        val id = e.queuedPastGrace(1).single()
        e.mark(id, e.tip)
        assertEquals(SendRun.Finished, e.run())
        assertEquals(listOf("sync", "publish"), e.publisher.calls)
        assertEquals(listOf(path(1)), e.publisher.published.single().map { it.path() })
        assertTrue(e.gone(id))

        // A marked item is claimed without its bytes; a replay whose payload is missing is Damaged and keeps its mark.
        val f = Env("unpushed-damaged")
        val lost = f.queuedPastGrace(1).single()
        f.mark(lost, f.tip)
        assertTrue(File(f.dir, "$lost/${blob(1)}").delete())
        assertEquals(SendRun.Finished, f.run())
        assertEquals(NeedsAttention(Attention.Damaged), f.state(lost))
        assertEquals(Attempt(f.tip, path(1), blob(1)), f.attempt(lost))
        assertEquals(listOf("sync"), f.publisher.calls)
    }

    @Test fun uncertainIsKeptForTheUser() {
        val trees: List<Pair<String, (FakePublisher) -> Unit>> = listOf(
            "other-blob" to { p -> p.put(path(1), bytes(9)) },
            "absent" to { _ -> },
            "link" to { p -> p.put(path(1), bytes(1), LINK) },
        )
        for ((name, tree) in trees) {
            val e = Env(name)
            val id = e.queuedPastGrace(1).single()
            e.mark(id, earlierBase)
            tree(e.publisher)
            assertEquals(name, SendRun.Finished, e.run())
            assertEquals(name, NeedsAttention(Attention.Uncertain(path(1))), e.state(id))
            assertEquals(name, listOf("sync"), e.publisher.calls)
            assertEquals(name, path(1), e.pathOf(id))
            assertEquals(name, Attempt(earlierBase, path(1), blob(1)), e.attempt(id))
        }
    }

    @Test fun otherDestinationIsHeld() {
        val e = Env("branch")
        val unmarked = e.queuedPastGrace(1).single()
        val marked = e.queuedPastGrace(2).single()
        e.mark(marked, earlierBase)
        e.publisher.put(path(2), bytes(2))           // it would look delivered, but it is not this destination's
        e.publisher.branch = "preview"
        assertEquals(SendRun.Finished, e.run())
        assertEquals(NeedsAttention(Attention.OtherDestination), e.state(unmarked))
        assertEquals(NeedsAttention(Attention.OtherDestination), e.state(marked))
        assertEquals(Attempt(earlierBase, path(2), blob(2)), e.attempt(marked))
        assertEquals(listOf("sync"), e.publisher.calls)

        val f = Env("address")
        val other = f.queue(1, destination = Destination("git@git.example.org:ola/other.git", "main"))
        f.now += 5 * second
        assertEquals(SendRun.Finished, f.run())
        assertEquals(NeedsAttention(Attention.OtherDestination), f.state(other))
        assertEquals(emptyList<String>(), f.publisher.calls)          // another address is held before anything opens
    }

    @Test fun replacedSiteHoldsTheOldQueue() {
        val e = Env("replaced")
        val id = e.queuedPastGrace(1).single()
        assertTrue(e.sites.clear())
        assertTrue(e.sites.create(site(address = "git@git.example.org:ola/other.git")))
        assertEquals(SendRun.Finished, e.run())
        assertEquals(NeedsAttention(Attention.OtherDestination), e.state(id))
        assertFalse("publish" in e.publisher.calls)

        // Replaced while the run waits for the repository: it opens the generation now stored, once more, and decides by it.
        for ((name, address) in listOf("adopted" to address, "adopted-elsewhere" to "git@git.example.org:ola/other.git")) {
            val f = Env(name)
            val item = f.queuedPastGrace(1).single()
            var reads = 0
            f.onAuth = {
                reads++
                f.onAuth = { reads++ }
                val generation = f.sites.newGeneration().name
                assertTrue(f.sites.save(site(address = address).copy(generation = generation)))
            }
            assertEquals(name, SendRun.Finished, f.run())
            // A replacement at the same address may have adopted new credentials.
            assertEquals(name, if (address == this.address) 2 else 1, reads)
            if (address == this.address) {
                assertEquals(name, 1, f.opened)
                assertTrue(name, f.gone(item))
            } else {
                assertEquals(name, 0, f.opened)
                assertEquals(name, NeedsAttention(Attention.OtherDestination), f.state(item))
            }
        }
    }

    @Test fun draftRuleChangeHoldsADraft() {
        val rule = DraftRule("draft", "true", "false")
        val e = Env("draft", site = site(workedExample.withRule(rule)))
        val sent = e.queue(2, draftRule = rule)
        e.now += 5 * second
        assertEquals(SendRun.Finished, e.run())
        assertTrue(e.gone(sent))

        assertTrue(e.sites.update { it.copy(profile = it.profile.withRule(null)) })
        val held = e.queue(3, draftRule = rule)
        e.now += 5 * second
        assertEquals(SendRun.Finished, e.run())
        assertEquals(NeedsAttention(Attention.DraftRuleChanged), e.state(held))
        assertArrayEquals(bytes(3), e.payload(held, 3))
        assertEquals(1, e.publisher.published.size)

        assertTrue(e.sites.update { s -> s.copy(profile = s.profile.copy(folders = s.profile.folders.filter { it.path != layout.folder })) })
        val orphan = e.queue(4, draftRule = rule)
        e.now += 5 * second
        assertEquals(SendRun.Finished, e.run())
        assertEquals(NeedsAttention(Attention.DraftRuleChanged), e.state(orphan))
        assertArrayEquals(bytes(4), e.payload(orphan, 4))
        assertEquals(1, e.publisher.published.size)
    }

    @Test fun takenNameIsRepathedBeforeThePush() {
        val e = Env("taken")
        val id = e.queuedPastGrace(1).single()
        e.publisher.put(path(1), bytes(9))
        e.publisher.script += { changes ->
            assertEquals(path(1, "-2"), e.pathOf(id))
            assertEquals(Attempt(e.tip, path(1, "-2"), blob(1)), e.attempt(id))
            e.publisher.land(changes)
        }
        assertEquals(SendRun.Finished, e.run())
        val change = e.publisher.published.single().single()
        assertEquals(path(1, "-2"), change.path())
        assertEquals(mapOf(path(1, "-2") to null), change.expect)
        assertTrue(e.gone(id))
        assertArrayEquals(bytes(9), e.publisher.bytesAt(path(1)))

        // A file where the folder must be blocks every candidate: NoFreeName.
        val f = Env("no-free-name")
        val blocked = f.queuedPastGrace(1).single()
        f.publisher.put(layout.folder, "a file\n".encodeToByteArray())
        assertEquals(SendRun.Finished, f.run())
        assertEquals(NeedsAttention(Attention.NoFreeName), f.state(blocked))
        assertEquals(listOf("sync"), f.publisher.calls)
    }

    @Test fun staleOnItsOwnPathTakesTheNextName() {
        val e = Env("stale-own")
        val id = e.queuedPastGrace(1).single()
        val foreign = "Someone else's post.\n".encodeToByteArray()
        var rebuilt = ""
        e.publisher.script += { changes ->
            // Another writer took the name; the publisher synced, rebuilt on the moved tip and found it there.
            e.publisher.advance { e.publisher.put(path(1), foreign) }
            rebuilt = e.publisher.tip
            e.publisher.land(changes)
        }
        e.publisher.script += { changes ->
            // The mark on the old name was cleared before the rename, then the new name was marked on the moved tip.
            assertEquals(Attempt(rebuilt, path(1, "-2"), blob(1)), e.attempt(id))
            e.publisher.land(changes)
        }
        assertEquals(SendRun.Finished, e.run())
        assertEquals(listOf(listOf(path(1)), listOf(path(1, "-2"))), e.publisher.published.map { p -> p.map { it.path() } })
        assertTrue(e.gone(id))
        assertArrayEquals(foreign, e.publisher.bytesAt(path(1)))

        // A name that keeps being taken is renamed at most three times in a run.
        val f = Env("stale-busy")
        val busy = f.queuedPastGrace(1).single()
        repeat(4) {
            f.publisher.script += { changes ->
                f.publisher.advance { f.publisher.put(changes.single().path(), foreign) }
                f.publisher.land(changes)
            }
        }
        assertEquals(SendRun.Finished, f.run())
        assertEquals(listOf(path(1), path(1, "-2"), path(1, "-3"), path(1, "-4")),
            f.publisher.published.map { it.single().path() })
        assertEquals(NeedsAttention(Attention.Stale(path(1, "-4"), Publishers.blobId(foreign))), f.state(busy))
        assertNull(f.attempt(busy))
    }

    @Test fun staleConflictIsKeptForTheUser() {
        val e = Env("stale-conflict")
        val notes = "notes"
        val first = e.queue(1, folder = notes)              // the survivor lives outside the blocked folder
        val blocked = e.queue(2)
        e.now += 5 * second
        val file = "a file\n".encodeToByteArray()
        val blocker = Publishers.blobId(file)
        var rebuilt = ""
        e.publisher.script += { changes ->
            // Another writer put a file where the post folder must be; the rebuild on the moved tip meets it.
            e.publisher.advance { e.publisher.put("src/content", file) }
            rebuilt = e.publisher.tip
            e.publisher.land(changes)
        }
        e.publisher.script += { changes ->
            assertEquals(Attempt(rebuilt, path(1, folder = notes), blob(1)), e.attempt(first))
            assertNull(e.attempt(blocked))
            e.publisher.land(changes)
        }
        assertEquals(SendRun.Finished, e.run())
        assertEquals(listOf(listOf(path(1, folder = notes), path(2)), listOf(path(1, folder = notes))),
            e.publisher.published.map { p -> p.map { it.path() } })
        assertEquals(NeedsAttention(Attention.Stale("src/content", blocker)), e.state(blocked))
        assertNull(e.attempt(blocked))
        assertEquals(path(2), e.pathOf(blocked))
        assertTrue(e.gone(first))
        assertArrayEquals(bytes(1), e.publisher.bytesAt(path(1, folder = notes)))
        assertArrayEquals(file, e.publisher.bytesAt("src/content"))
    }

    @Test fun batchesAreBounded() {
        val e = Env("batches")
        val ids = (1..25).map { e.queue(it) }
        e.now += 5 * second
        e.limits = SendLimits(maxItems = 20)
        e.publisher.script += { changes -> e.publisher.land(changes) }
        e.publisher.script += { changes ->
            // The second batch is built on the tip the first one pushed.
            assertEquals(e.publisher.tip, e.attempt(ids[20])!!.base)
            assertTrue(e.publisher.tip != e.tip)
            e.publisher.land(changes)
        }
        assertEquals(SendRun.Finished, e.run())
        assertEquals(listOf(20, 5), e.publisher.published.map { it.size })
        assertEquals((1..25).map { path(it) }, e.publisher.published.flatten().map { it.path() })
        assertEquals(listOf("sync", "publish", "publish"), e.publisher.calls)
        assertEquals(1, e.opened)
        ids.forEach { assertTrue(e.gone(it)) }

        val f = Env("budget")
        val later = (1..25).map { f.queue(it) }
        f.now += 5 * second
        f.limits = SendLimits(maxItems = 20, budget = Duration.ofMinutes(7))
        f.publisher.script += { changes ->
            f.now += Duration.ofMinutes(7).toNanos()      // a slow push uses up the run's time
            f.publisher.land(changes)
        }
        assertEquals(SendRun.Retry, f.run())
        assertEquals(listOf(20), f.publisher.published.map { it.size })
        assertEquals(List(5) { Waiting(null) }, later.drop(20).map { f.state(it) })
        assertEquals(SendRun.Finished, f.run())
        assertEquals(listOf(20, 5), f.publisher.published.map { it.size })
        later.forEach { assertTrue(f.gone(it)) }
    }

    /** A queued item, past its grace period, whose run meets [failure] at sync or at publish. */
    private fun failing(
        name: String, failure: Exception, atSync: Boolean = false, canPush: () -> Boolean = { true },
        address: String = this.address, keys: (HostKeyStore) -> Unit = {},
    ): Triple<Env, String, SendRun> {
        val e = Env(name, site = site(address = address))
        val id = e.queuedPastGrace(1).single()
        keys(e.keys)
        e.publisher.check = { CheckResult("main", listOf("main"), canPush(), true) }
        if (atSync) e.publisher.syncFailure = failure else e.publisher.script += { throw failure }
        return Triple(e, id, e.run())
    }

    private fun assertHeld(reason: Attention, outcome: Triple<Env, String, SendRun>, mark: Boolean, checked: Boolean) {
        val (e, id, answer) = outcome
        val name = e.root.name
        assertEquals(name, SendRun.Finished, answer)
        assertEquals(name, NeedsAttention(reason), e.state(id))
        assertEquals(name, if (mark) Attempt(e.tip, path(1), blob(1)) else null, e.attempt(id))
        assertEquals(name, 0, e.failures(id))
        assertEquals(name, if (checked) 1 else 0, e.publisher.calls.count { it == "check" })
    }

    private fun assertHeldAtSync(reason: Attention, outcome: Triple<Env, String, SendRun>) {
        val (e, id, answer) = outcome
        assertEquals(e.root.name, SendRun.Finished, answer)
        assertEquals(e.root.name, NeedsAttention(reason), e.state(id))
        assertEquals(e.root.name, listOf("sync"), e.publisher.calls)
        assertNull(e.root.name, e.attempt(id))
    }

    private fun assertCounted(outcome: Triple<Env, String, SendRun>, count: Int, mark: Boolean) {
        val (e, id, answer) = outcome
        val name = e.root.name
        assertEquals(name, SendRun.Retry, answer)
        assertEquals(name, Waiting(null), e.state(id))
        assertEquals(name, count, e.failures(id))
        assertEquals(name, if (mark) Attempt(e.tip, path(1), blob(1)) else null, e.attempt(id))
    }

    @Test fun everyGitErrorHasItsOutcome() {
        val unexpected = GitError.Unexpected(IOException("the pack ended early"))
        val readOnly = { false }

        // NoConnection: released, nothing counted, retried later; a mark written for the push stays.
        assertCounted(failing("offline-sync", GitError.NoConnection(null), atSync = true), count = 0, mark = false)
        assertCounted(failing("offline-push", GitError.NoConnection(null)), count = 0, mark = true)

        // A refusal after this run's sync asks check() once; a key that cannot push is ReadOnly.
        assertHeld(Attention.ReadOnly, failing("ro-auth", GitError.AuthRefused(null), canPush = readOnly), mark = false, checked = true)
        assertHeld(Attention.ReadOnly, failing("ro-repo", GitError.NoSuchRepository(null), canPush = readOnly), mark = false, checked = true)
        assertHeld(Attention.ReadOnly, failing("ro-refused", GitError.PushRefused("denied"), canPush = readOnly), mark = false, checked = true)
        // After Unexpected the push may have landed: the mark stays for the next run to reconcile.
        assertHeld(Attention.ReadOnly, failing("ro-unexpected", unexpected, canPush = readOnly), mark = true, checked = true)

        // AuthRefused: the key over SSH, the password over HTTPS.
        assertHeld(Attention.KeyNotOnServer, failing("auth-ssh", GitError.AuthRefused(null)), mark = true, checked = true)
        val https = "https://git.example.org/ola/blog.git"
        assertHeld(Attention.SignInRefused, failing("auth-https", GitError.AuthRefused(null), address = https), mark = true, checked = true)
        assertHeldAtSync(Attention.KeyNotOnServer, failing("auth-sync", GitError.AuthRefused(null), atSync = true))

        // HostKeyRejected: the store's verdict decides; the background never pins.
        val pinned = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43))
        val other = pinned.copy(fingerprint = "SHA256:" + "B".repeat(43))
        assertHeldAtSync(Attention.KeyChanged("git.example.org", 22),
            failing("key-changed", GitError.HostKeyRejected(other), atSync = true, keys = { it.trustForTest(pinned) }))
        assertHeldAtSync(Attention.ServerNotTrusted, failing("key-unknown", GitError.HostKeyRejected(other), atSync = true))
        assertCounted(failing("key-trusted", GitError.HostKeyRejected(pinned), atSync = true, keys = { it.trustForTest(pinned) }),
            count = 1, mark = false)
        val longHost = pinned.copy(host = "h".repeat(250) + ".org")
        assertCounted(failing("key-long-host", GitError.HostKeyRejected(longHost.copy(fingerprint = other.fingerprint)), atSync = true,
            keys = { it.trustForTest(longHost) }), count = 1, mark = false)

        // NoSuchRepository; a check() that fails too keeps the original outcome.
        assertHeld(Attention.NotFound, failing("not-found", GitError.NoSuchRepository(null)), mark = true, checked = true)
        assertHeld(Attention.NotFound, failing("not-found-unchecked", GitError.NoSuchRepository(null),
            canPush = { throw GitError.NoConnection(null) }), mark = true, checked = true)

        assertHeldAtSync(Attention.NoFilter, failing("no-filter", GitError.NoFilter(), atSync = true))

        // PushRefused proves nothing was pushed; the server's text is kept, bounded and cleaned (Decision 22).
        assertHeld(Attention.PushRefused("Posts are closed today"), failing("refused", GitError.PushRefused("Posts are closed today")),
            mark = false, checked = true)
        val head = "Posts are closed\ttoday\r\nAsk Ola\u0000"
        val filler = "\u96e8".repeat(1999 - head.length)
        val long = head + filler + "\ud83c\udf27" + " and more after the bound"
        assertEquals(32, head.length)
        assertHeld(Attention.PushRefused("Posts are closed today \nAsk Ola " + filler), failing("refused-long", GitError.PushRefused(long)),
            mark = false, checked = true)

        assertHeldAtSync(Attention.Redirected("mirror.example.org"),
            failing("redirected", GitError.Redirected("https://Mirror.Example.org:8443/ola/blog.git"), atSync = true))
        assertHeldAtSync(Attention.Redirected(null),
            failing("redirected-long", GitError.Redirected("https://" + "m".repeat(250) + ".org/ola/blog.git"), atSync = true))

        // NotLocal, Unexpected and any other exception count a failure; the run retries.
        assertCounted(failing("not-local", GitError.NotLocal(path(1))), count = 1, mark = true)
        val counted = failing("unexpected", unexpected)
        assertCounted(counted, count = 1, mark = true)
        assertEquals(listOf("sync", "publish", "check"), counted.first.publisher.calls)
        assertCounted(failing("other", IllegalStateException("the cache holds another remote"), atSync = true), count = 1, mark = false)

        // A Stale that names no item of the batch, or a path outside it, still proves nothing was pushed: the marks go,
        // and the answer counts as unexpected.
        for ((name, stale) in listOf("stale-index" to PublishResult.Stale(1, path(1), null),
            "stale-path" to PublishResult.Stale(0, "src/content/pos", null))) {
            val g = Env(name)
            val item = g.queuedPastGrace(1).single()
            g.publisher.script += { stale }
            assertCounted(Triple(g, item, g.run()), count = 1, mark = false)
            assertEquals(name, listOf("sync", "publish"), g.publisher.calls)
        }

        // Four runs without a connection count nothing; one unexpected failure then counts one.
        val (e, id, _) = failing("offline-then-unexpected", GitError.NoConnection(null))
        repeat(3) { e.publisher.script += { throw GitError.NoConnection(null) } }
        e.publisher.script += { throw unexpected }
        repeat(3) { assertEquals(SendRun.Retry, e.run()) }
        assertEquals(0, e.failures(id))
        assertEquals(SendRun.Retry, e.run())
        assertEquals(1, e.failures(id))
        assertEquals(Waiting(null), e.state(id))

        // Five unexpected failures give Failed.
        val (f, failed, _) = failing("unexpected-five", unexpected)
        repeat(4) { f.publisher.script += { throw unexpected } }
        repeat(3) { assertEquals(SendRun.Retry, f.run()) }
        assertEquals(Waiting(null), f.state(failed))
        assertEquals(4, f.failures(failed))
        assertEquals(SendRun.Retry, f.run())
        assertEquals(NeedsAttention(Attention.Failed), f.state(failed))
        assertEquals(5, f.failures(failed))
        assertEquals(5, f.publisher.published.size)
    }

    @Test fun noSiteNoAuthorNoKey() {
        val cases = listOf(
            Env("no-site", site = null) to Attention.OtherDestination,
            Env("no-author", site = site().copy(author = null)) to Attention.NoAuthor,
            Env("no-key").apply { authFailure = CredentialsUnreadable() } to Attention.KeyUnreadable,
            Env("no-token", site(address = "https://git.example.org/ola/blog.git")).apply {
                authFailure = CredentialsUnreadable()
            } to Attention.SignInRefused,
        )
        for ((e, reason) in cases) {
            val id = e.queuedPastGrace(1).single()
            assertEquals(e.root.name, SendRun.Finished, e.run())
            assertEquals(e.root.name, NeedsAttention(reason), e.state(id))
            assertEquals(e.root.name, emptyList<String>(), e.publisher.calls)
            assertEquals(e.root.name, 0, e.opened)
        }
    }

    @Test fun storageFailuresEndWithRetry() {
        assumeFalse(System.getProperty("user.name") == "root")

        // markAttempt: nothing is published.
        val m = Env("mark-fails")
        val marked = m.queuedPastGrace(1).single()
        m.publisher.onSync = { assertTrue(m.dir.setWritable(false)) }
        try {
            assertEquals(SendRun.Retry, m.run())
        } finally {
            m.dir.setWritable(true)
        }
        assertEquals(listOf("sync"), m.publisher.calls)
        assertEquals(Waiting(null), m.state(marked))
        assertNull(m.attempt(marked))
        m.publisher.onSync = {}
        assertEquals(SendRun.Finished, m.run())
        assertTrue(m.gone(marked))
        assertEquals(1, m.publisher.published.size)

        // attention: the refusal is not stored, the mark stays, and the next run publishes again on the same tip.
        val a = Env("attention-fails")
        val held = a.queuedPastGrace(1).single()
        a.publisher.script += {
            assertTrue(a.dir.setWritable(false))
            throw GitError.PushRefused("Posts are closed today")
        }
        try {
            assertEquals(SendRun.Retry, a.run())
        } finally {
            a.dir.setWritable(true)
        }
        assertEquals(Waiting(null), a.state(held))
        assertEquals(Attempt(a.tip, path(1), blob(1)), a.attempt(held))
        assertEquals(SendRun.Finished, a.run())
        assertTrue(a.gone(held))
        assertEquals(2, a.publisher.published.size)

        // sent: the record stays with its mark, and the next run finds the post delivered without a new push.
        val s = Env("sent-fails")
        val sent = s.queuedPastGrace(1).single()
        s.publisher.script += { changes ->
            assertTrue(s.dir.setWritable(false))
            s.publisher.land(changes)
        }
        try {
            assertEquals(SendRun.Retry, s.run())
        } finally {
            s.dir.setWritable(true)
        }
        assertEquals(Waiting(null), s.state(sent))
        assertEquals(Attempt(s.tip, path(1), blob(1)), s.attempt(sent))
        assertEquals(SendRun.Finished, s.run())
        assertTrue(s.gone(sent))
        assertEquals(1, s.publisher.published.size)

        // The other store answers of a run end it the same way; the next run finishes the item.
        val c = Env("claim-fails")                    // claim throws: Damaged cannot be written
        val damaged = c.queuedPastGrace(1).single()
        assertTrue(File(c.dir, "$damaged/${blob(1)}").delete())
        assertTrue(c.dir.setWritable(false))
        try {
            assertEquals(SendRun.Retry, c.run())
        } finally {
            c.dir.setWritable(true)
        }
        assertEquals(0, c.opened)
        assertEquals(SendRun.Finished, c.run())
        assertEquals(NeedsAttention(Attention.Damaged), c.state(damaged))

        val p = Env("payload-fails")                  // payload throws: the bytes cannot be read, which is not Damaged
        val unread = p.queuedPastGrace(1).single()
        p.publisher.onSync = { assertTrue(File(p.dir, unread).setExecutable(false)) }
        try {
            assertEquals(SendRun.Retry, p.run())
        } finally {
            File(p.dir, unread).setExecutable(true)
        }
        assertEquals(Waiting(null), p.state(unread))
        p.publisher.onSync = {}
        assertEquals(SendRun.Finished, p.run())
        assertTrue(p.gone(unread))

        val r = Env("repath-fails")
        val moved = r.queuedPastGrace(1).single()
        r.publisher.put(path(1), bytes(9))
        r.publisher.onSync = { assertTrue(r.dir.setWritable(false)) }
        try {
            assertEquals(SendRun.Retry, r.run())
        } finally {
            r.dir.setWritable(true)
        }
        assertEquals(path(1), r.pathOf(moved))
        r.publisher.onSync = {}
        assertEquals(SendRun.Finished, r.run())
        assertEquals(listOf(path(1, "-2")), r.publisher.published.single().map { it.path() })

        val u = Env("replay-mark-fails")              // a replay keeps its mark: the new mark is not written
        val unpushed = u.queuedPastGrace(1).single()
        u.mark(unpushed, u.tip)
        u.publisher.onSync = { assertTrue(u.dir.setWritable(false)) }
        try {
            assertEquals(SendRun.Retry, u.run())
        } finally {
            u.dir.setWritable(true)
        }
        assertEquals(Attempt(u.tip, path(1), blob(1)), u.attempt(unpushed))
        u.publisher.onSync = {}
        assertEquals(SendRun.Finished, u.run())
        assertTrue(u.gone(unpushed))

        val n = Env("count-fails")
        val counted = n.queuedPastGrace(1).single()
        n.publisher.script += {
            assertTrue(n.dir.setWritable(false))
            throw GitError.Unexpected(IOException("the pack ended early"))
        }
        try {
            assertEquals(SendRun.Retry, n.run())
        } finally {
            n.dir.setWritable(true)
        }
        assertEquals(0, n.failures(counted))
        assertEquals(SendRun.Finished, n.run())
        assertTrue(n.gone(counted))
        assertEquals(2, n.publisher.published.size)

        // With the store's seam: the second mark of a batch fails after the first was written, or the folder sync after
        // the second mark's record was written. Nothing is published; the next run (tip equal to the base) clears the
        // marks and publishes once.
        fun marking(file: File, bytes: ByteArray, id: String) = file.name == "$id.json" && bytes.decodeToString().contains("\"attempt\":{")
        val w = Env("second-mark-fails")
        val (w1, w2) = w.queuedPastGrace(1, 2)
        w.files.onWrite = { file, bytes -> marking(file, bytes, w2) }
        assertEquals(SendRun.Retry, w.run())
        assertEquals(emptyList<List<Change>>(), w.publisher.published)
        assertEquals(Attempt(w.tip, path(1), blob(1)), w.attempt(w1))
        assertNull(w.attempt(w2))
        w.files.onWrite = { _, _ -> false }
        assertEquals(SendRun.Finished, w.run())
        assertEquals(listOf(listOf(path(1), path(2))), w.publisher.published.map { p -> p.map { it.path() } })
        assertTrue(w.gone(w1) && w.gone(w2))

        val y = Env("mark-sync-fails")
        val (y1, y2) = y.queuedPastGrace(1, 2)
        var armed = false
        y.files.onWrite = { file, bytes -> if (marking(file, bytes, y2)) armed = true; false }
        y.files.onSync = { armed.also { armed = false } }
        assertEquals(SendRun.Retry, y.run())
        assertEquals(emptyList<List<Change>>(), y.publisher.published)
        assertEquals(Attempt(y.tip, path(1), blob(1)), y.attempt(y1))
        assertEquals(Attempt(y.tip, path(2), blob(2)), y.attempt(y2))
        y.files.onWrite = { _, _ -> false }
        y.files.onSync = { false }
        y.publisher.script += { changes ->
            // Both are replays on the unchanged tip: each mark was replaced in one write for this push.
            assertEquals(Attempt(y.tip, path(1), blob(1)), y.attempt(y1))
            y.publisher.land(changes)
        }
        assertEquals(SendRun.Finished, y.run())
        assertEquals(listOf(listOf(path(1), path(2))), y.publisher.published.map { p -> p.map { it.path() } })
        assertTrue(y.gone(y1) && y.gone(y2))
    }

    @Test fun claimsAreReleasedAfterAnyOutcome() {
        val answered: List<Pair<String, (Env) -> Unit>> = listOf(
            "sent" to { _ -> },
            "held" to { e -> e.publisher.branch = "preview" },
            "stale" to { e -> e.publisher.script += { PublishResult.Stale(0, "src", Publishers.blobId("x".encodeToByteArray())) } },
            "offline" to { e -> e.publisher.syncFailure = GitError.NoConnection(null) },
            "counted" to { e -> e.publisher.script += { throw GitError.Unexpected(IOException("the pack ended early")) } },
            "no-site" to { e -> assertTrue(e.sites.clear()) },
        )
        for ((name, setUp) in answered) {
            val e = Env(name)
            e.queuedPastGrace(1, 2)
            setUp(e)
            e.run()
        }

        // Errors and cancellation are thrown as they are: nothing is counted, the marks stay for the next run.
        val thrown: List<Triple<String, Throwable, Boolean>> = listOf(
            Triple("error", Death(), false),
            Triple("interrupted", InterruptedException(), false),
            Triple("cancelled", CancellationException(), false),
            Triple("interrupted-cause", GitError.Unexpected(InterruptedException()), false),
            // The SSH timeout timer can interrupt a read even though WorkManager did not stop the job.
            Triple("ssh-timeout", GitError.Unexpected(InterruptedIOException().initCause(InterruptedIOException())), false),
            Triple("stopped", GitError.Unexpected(IOException("the channel was closed")), true),
        )
        for ((name, failure, stop) in thrown) {
            val e = Env(name)
            val ids = e.queuedPastGrace(1, 2)
            e.publisher.script += {
                if (stop) Thread.currentThread().interrupt()
                throw failure
            }
            val caught = assertThrows(Throwable::class.java) { e.sender().run() }
            assertEquals(name, stop, Thread.interrupted())
            assertTrue(name, caught === failure)
            e.settled()
            ids.forEach {
                assertEquals(name, Waiting(null), e.state(it))
                assertEquals(name, 0, e.failures(it))
                assertNotNull(name, e.attempt(it))
            }
            assertEquals(name, listOf("sync", "publish"), e.publisher.calls)
            // The next run holds the repository again and sends both.
            assertEquals(name, SendRun.Finished, e.run())
            ids.forEach { assertTrue(name, e.gone(it)) }
        }
    }

    @Test fun retryDuringTheRunIsNotJudgedByTheSameRun() {
        // The push of p lands, its answer is lost, and check() finds no write access: ReadOnly keeps the mark. The user
        // presses Retry at once, while the run is still going. The run must not judge that mark against its own sync.
        val e = Env("retried")
        e.limits = SendLimits(maxItems = 1)
        val id = e.queuedPastGrace(1).single()
        e.publisher.script += { changes ->
            e.publisher.land(changes)
            throw GitError.Unexpected(IOException("the answer was lost"))
        }
        val watching = AtomicReference<Job>()
        e.publisher.check = {
            watching.set(e.retryWhen(id, NeedsAttention(Attention.ReadOnly)))
            CheckResult("main", listOf("main"), canPush = false, filterSupported = true)
        }
        try {
            assertEquals(SendRun.Retry, e.run())
        } finally {
            watching.get()?.cancel()
        }
        assertEquals(Waiting(null), e.state(id))
        assertEquals(Attempt(e.tip, path(1), blob(1)), e.attempt(id))
        assertEquals(listOf(path(1)), e.publisher.published.map { it.single().path() })
        // The next run reconciles against its own sync: the blob is at p.
        e.publisher.check = { CheckResult("main", listOf("main"), canPush = true, filterSupported = true) }
        assertEquals(SendRun.Finished, e.run())
        assertTrue(e.gone(id))
        assertEquals(1, e.publisher.published.size)

        // An item this run marked comes back in a later batch of the same run: released, the run ends.
        val f = Env("retried-after-stale")
        f.limits = SendLimits(maxItems = 1)
        val (first, waiting) = f.queuedPastGrace(1, 2)
        f.publisher.script += { _ -> PublishResult.Stale(0, "src", null) }
        val retried = f.retryWhen(first, NeedsAttention(Attention.Stale("src", null)))
        try {
            assertEquals(SendRun.Retry, f.run())
        } finally {
            retried.cancel()
        }
        assertEquals(1, f.publisher.published.size)
        assertEquals(Waiting(null), f.state(first))
        assertEquals(Waiting(null), f.state(waiting))

        // No push mark yet. Access is granted while the sender waits out the next post's Undo interval.
        fun Env.queuePier(): String {
            publisher.put(".gitattributes", "*.webp filter=lfs\n".encodeToByteArray())
            publisher.upload = { throw LfsFailure(LfsProblem.LocalNetwork) }
            val photo = outbox.photos.save(ImportedPhoto(byteArrayOf(3, 5, 7), "webp"))!!
            val draft = PostDraft("Pier", layout.folder, title = "Pier", language = "en", photos = listOf(photo))
            val post = outbox.saveDraft(null, draft)!!
            val prepared = PostFile.prepare(workedExample, draft, sentAt)
            assertEquals(QueueResult.Queued(prepared.renderedPath), outbox.queue(post, draft, prepared, sentAt,
                Destination(address, "main"), emptyList()))
            now += 5 * second
            return post
        }
        val g = Env("retried-photo")
        val post = g.queuePier()
        val original = g.pathOf(post)
        val next = g.queue(2)
        g.onSleep = {
            g.publisher.upload = {}
            assertTrue(g.outbox.retry(post, Attention.PhotoUpload(LfsProblem.LocalNetwork)))
        }
        val result = g.run()
        assertEquals(original to Waiting(null), g.pathOf(post) to g.state(post))
        assertEquals(SendRun.Retry, result)
        assertEquals(Waiting(null), g.state(next))
        assertEquals(SendRun.Finished, g.run())
        assertEquals(2, g.publisher.calls.count { it == "upload" })
        assertEquals(listOf(original, path(2)), g.publisher.published.flatten().map { it.writes.keys.first() })

        // Discarding the unmarked post also frees its name for a different post in this run.
        val h = Env("discarded-photo")
        val discarded = h.queuePier()
        h.queue(2)
        h.onSleep = {
            assertEquals(NeedsAttention(Attention.PhotoUpload(LfsProblem.LocalNetwork)), h.state(discarded))
            assertTrue(h.outbox.discard(discarded))
            h.queue(3, rendered = original)
            h.now += 5 * second
        }
        assertEquals(SendRun.Finished, h.run())
        assertEquals(listOf(path(2), original), h.publisher.published.flatten().map { it.path() })
    }

    @Test fun aFailedPublishEndsTheRun() {
        val e = Env("failed-publish")
        val ids = (1..25).map { e.queue(it) }
        e.now += 5 * second
        e.limits = SendLimits(maxItems = 20)
        e.publisher.script += { throw GitError.PushRefused("Posts are closed today") }
        assertEquals(SendRun.Retry, e.run())
        assertEquals(List(20) { NeedsAttention(Attention.PushRefused("Posts are closed today")) }, ids.take(20).map { e.state(it) })
        assertEquals(List(5) { Waiting(null) }, ids.drop(20).map { e.state(it) })
        assertEquals(listOf("sync", "publish", "check"), e.publisher.calls)
    }

    @Test fun sameBlobAtThePathIsDelivered() {
        // A link holding the same blob is a taken name, as before (an exact copy is in exactCopyIsNeverPublished).
        val f = Env("same-blob-link")
        val item = f.queuedPastGrace(1).single()
        f.publisher.put(path(1), bytes(1), LINK)
        assertEquals(SendRun.Finished, f.run())
        assertEquals(listOf(path(1, "-2")), f.publisher.published.single().map { it.path() })
        assertTrue(f.gone(item))

        // Stale on its own path, and the relisted tree holds its blob there: delivered, no -2.
        val g = Env("same-blob-stale")
        val late = g.queuedPastGrace(1).single()
        g.publisher.script += { changes ->
            g.publisher.advance { g.publisher.put(path(1), bytes(1)) }    // an earlier push of this post landed late
            g.publisher.land(changes)
        }
        assertEquals(SendRun.Finished, g.run())
        assertEquals(1, g.publisher.published.size)
        assertTrue(g.gone(late))
    }

    @Test fun markBaseIsTheRealTip() {
        // A publish that answers Stale after its rebuild moved the ref: the next mark names the moved tip.
        val e = Env("moved-by-stale")
        val (first, other) = e.queuedPastGrace(1, 2)
        var moved = ""
        e.publisher.script += { changes ->
            e.publisher.advance { e.publisher.put(path(1), bytes(9)) }
            moved = e.publisher.tip
            e.publisher.land(changes)
        }
        e.publisher.script += { changes ->
            assertEquals(Attempt(moved, path(1, "-2"), blob(1)), e.attempt(first))
            assertEquals(Attempt(moved, path(2), blob(2)), e.attempt(other))
            e.publisher.land(changes)
        }
        assertEquals(SendRun.Finished, e.run())
        assertEquals(2, e.publisher.published.size)

        // check() moved the ref after a refused publish: no later mark is made on the tip from before it.
        val f = Env("moved-by-check")
        f.limits = SendLimits(maxItems = 1)
        val (refused, next) = f.queuedPastGrace(1, 2)
        f.publisher.script += { throw GitError.PushRefused("Posts are closed today") }
        f.publisher.onCheck = { f.publisher.advance { f.publisher.put("README.md", "moved\n".encodeToByteArray()) } }
        var checked = ""
        f.publisher.script += { changes ->
            assertEquals(Attempt(checked, path(2), blob(2)), f.attempt(next))
            f.publisher.land(changes)
        }
        assertEquals(SendRun.Retry, f.run())
        checked = f.publisher.tip
        f.publisher.onCheck = {}
        assertEquals(SendRun.Finished, f.run())
        assertEquals(NeedsAttention(Attention.PushRefused("Posts are closed today")), f.state(refused))
        assertTrue(f.gone(next))
    }

    @Test fun siteIsReadForEveryBatch() {
        val rule = DraftRule("draft", "true", "false")
        val e = Env("site-per-batch", site = site(workedExample.withRule(rule)))
        e.limits = SendLimits(maxItems = 1)
        val first = e.queue(1)
        val plain = e.queue(2)
        val draft = e.queue(3, draftRule = rule)
        e.now += 5 * second
        val renamed = Identity("Ola Kowalska", "ola.k@example.org")
        e.publisher.script += { changes ->
            // The author and the draft rule change while batch one pushes.
            assertTrue(e.sites.update { it.copy(author = renamed, profile = it.profile.withRule(null)) })
            e.publisher.land(changes)
        }
        assertEquals(SendRun.Finished, e.run())
        assertEquals(listOf(author, renamed), e.publisher.authors)
        assertTrue(e.gone(first) && e.gone(plain))
        assertEquals(NeedsAttention(Attention.DraftRuleChanged), e.state(draft))

        // A record that cannot be read: Retry, no attention.
        val u = Env("site-unreadable")
        val kept = u.queuedPastGrace(1).single()
        u.readSite = { throw IOException("the read failed") }
        assertEquals(SendRun.Retry, u.run())
        assertEquals(Waiting(null), u.state(kept))
        assertFalse(u.hasAttention(kept))
        assertEquals(0, u.opened)

        // A record that appears between two batches is used by the second.
        val a = Env("site-appears", site = null)
        val early = a.queuedPastGrace(1).single()
        val later = a.queue(2)
        a.onSleep = { assertTrue(a.sites.create(site())) }
        assertEquals(SendRun.Finished, a.run())
        assertEquals(NeedsAttention(Attention.OtherDestination), a.state(early))
        assertTrue(a.gone(later))
    }

    @Test fun graceEndBetweenTheTwoReads() {
        // claim reads the clock just before the grace period ends, nanosUntilClaimable just after it.
        val e = Env("grace-race")
        val id = e.queue(1)
        val deadline = e.now + 5 * second
        var late = false
        var early = 0
        e.clock = {
            if (!late && Thread.currentThread().stackTrace.any { it.methodName.startsWith("nanosUntilClaimable") }) late = true
            if (late) deadline + 1 else (deadline - 1).also { early++ }
        }
        val answer = e.run()
        assertTrue(answer.toString(), e.gone(id) || answer == SendRun.Retry)
        // The race really happened: claim read the clock before the deadline, nanosUntilClaimable after it.
        assertTrue(early > 0)
        assertTrue(late)
    }

    /** A stop leaves run() as an InterruptedException, or as the failure it caused with the thread still interrupted. */
    private fun assertStopped(thrown: Exception) {
        val interrupted = Thread.interrupted()
        assertTrue(thrown.toString(), thrown is InterruptedException || interrupted)
    }

    @Test fun stopsAreRethrown() {
        // An interrupt during the payload read.
        val p = Env("stop-payload")
        val read = p.queuedPastGrace(1).single()
        p.files.onRead = { file -> if (file.parent.fileName.toString() == read) Thread.currentThread().interrupt() }
        assertStopped(assertThrows(Exception::class.java) { p.sender().run() })
        p.settled()
        assertEquals(Waiting(null), p.state(read))
        assertFalse(p.hasAttention(read))

        // An interrupt during claim, while it writes Damaged for a lost payload.
        val c = Env("stop-claim")
        val lost = c.queuedPastGrace(1).single()
        assertTrue(File(c.dir, "$lost/${blob(1)}").delete())
        c.files.onWrite = { _, _ -> Thread.currentThread().interrupt(); false }
        assertStopped(assertThrows(Exception::class.java) { c.sender().run() })
        c.settled()
        assertEquals(Waiting(null), c.state(lost))
        assertFalse(c.hasAttention(lost))

        // An InterruptedException from closing the publisher.
        val k = Env("stop-close")
        val closing = k.queuedPastGrace(1).single()
        k.publisher.onClose = { throw InterruptedException() }
        assertThrows(InterruptedException::class.java) { k.sender().run() }
        k.settled()
        assertTrue(k.gone(closing))
        val next = k.outbox.beginRun()                         // the run ended, close or not
        assertNotNull(next)
        k.outbox.endRun(next!!)

        // A run that finds another run active, on a stopped thread.
        val b = Env("stop-busy")
        val token = b.outbox.beginRun()!!
        try {
            Thread.currentThread().interrupt()
            assertStopped(assertThrows(Exception::class.java) { b.sender().run() })
        } finally {
            Thread.interrupted()
            b.outbox.endRun(token)
        }

        // An unreadable key whose cause is a cancellation is a stop, not KeyUnreadable.
        val u = Env("stop-key")
        val keyed = u.queuedPastGrace(1).single()
        u.authFailure = CredentialsUnreadable().apply { initCause(CancellationException()) }
        val thrown = assertThrows(Exception::class.java) { u.sender().run() }
        assertTrue(thrown.toString(), thrown.cause is CancellationException)
        u.settled()
        assertEquals(Waiting(null), u.state(keyed))
        assertFalse(u.hasAttention(keyed))

        // A close that only sets the interrupt flag: run() throws after the claims are released.
        val f = Env("stop-close-flag")
        val flagged = f.queuedPastGrace(1).single()
        f.publisher.onClose = { Thread.currentThread().interrupt() }
        assertStopped(assertThrows(Exception::class.java) { f.sender().run() })
        f.settled()
        assertTrue(f.gone(flagged))
    }


    /** A parked row holds p, so the post is queued at p-2, marked on tip A, and its run dies in publish before anything lands. */
    private fun replayStart(name: String): Pair<Env, String> {
        val e = Env(name)
        val parked = e.queue(9, rendered = path(1))
        e.now += 5 * second
        e.park(parked)
        val id = e.queue(1, expected = path(1, "-2"))
        e.now += 5 * second
        e.publisher.script += { throw Death() }
        assertThrows(Death::class.java) { e.sender().run() }
        e.settled()
        assertEquals(Attempt(e.tip, path(1, "-2"), blob(1)), e.attempt(id))
        assertTrue(e.outbox.discard(parked))         // the reservation of p is gone before the replay
        return e to id
    }

    @Test fun deniedLocalPermissionDoesNotEraseAPossiblyLandedPush() {
        val e = Env("permission", site(address = "git@192.168.1.3:ola/blog.git"))
        val id = e.queuedPastGrace(1).single()
        e.publisher.script += { changes ->
            e.publisher.land(changes)
            throw Death()
        }
        assertThrows(Death::class.java) { e.sender().run() }
        val receipt = requireNotNull(e.storedAttempt(id))
        e.restricted = true
        assertEquals(SendRun.Finished, e.run())
        val reason = Attention.PhotoUpload(LfsProblem.LocalNetwork)
        assertEquals(NeedsAttention(reason), e.state(id))
        assertEquals(receipt, e.storedAttempt(id))
        assertEquals(1, e.publisher.calls.count { it.startsWith("sync") })
        e.restricted = false
        assertTrue(e.outbox.retry(id, reason))
        assertEquals(SendRun.Finished, e.run())
        assertTrue(e.gone(id))
        assertEquals(1, e.publisher.published.size)
    }

    @Test fun aNewlyReadyOlderPostDoesNotChangeTheParentOfAnInterruptedPush() {
        val e = Env("older")
        val older = e.queuedPastGrace(2).single()
        e.park(older)
        val id = e.queuedPastGrace(1).single()
        e.publisher.script += { throw Death() }
        assertThrows(Death::class.java) { e.sender().run() }
        val receipt = requireNotNull(e.storedAttempt(id))
        assertTrue(e.outbox.retry(older, Attention.KeyNotOnServer))
        e.publisher.script += { throw Death() }
        assertThrows(Death::class.java) { e.sender().run() }
        val added = requireNotNull(e.storedAttempt(older))
        assertEquals(receipt.prepared!!.commit, added.prepared!!.parent)
        e.publisher.script += { changes ->
            assertEquals(added, e.storedAttempt(older))
            assertEquals(receipt, e.storedAttempt(id))
            e.publisher.land(changes)
        }
        assertEquals(SendRun.Finished, e.run())
        assertTrue(e.gone(id) && e.gone(older))
        assertEquals(3, e.publisher.published.size)
        e.publisher.published.drop(1).forEach { changes ->
            assertEquals(listOf(path(1), path(2)), changes.map { it.path() })
        }
    }

    @Test fun twoInterruptedPushesFromTheSameTipRecoverIndependently() {
        for (differentAuthor in listOf(false, true)) {
            val e = Env("separate-$differentAuthor")
            val first = e.queuedPastGrace(1).single()
            e.publisher.script += { throw Death() }
            assertThrows(Death::class.java) { e.sender().run() }
            e.park(first)
            if (differentAuthor) assertTrue(e.sites.update { it.copy(author = Identity("Eva", "eva@example.org")) })
            val second = e.queuedPastGrace(2).single()
            e.publisher.script += { throw Death() }
            assertThrows(Death::class.java) { e.sender().run() }
            assertEquals(e.tip, e.storedAttempt(first)!!.prepared!!.parent)
            assertEquals(e.tip, e.storedAttempt(second)!!.prepared!!.parent)
            assertTrue(e.outbox.retry(first, Attention.KeyNotOnServer))
            assertEquals(SendRun.Finished, e.run())
            assertTrue(e.gone(first) && e.gone(second))
            assertEquals(listOf(path(1), path(2)), e.publisher.published.drop(2).map { it.single().path() })
        }
    }

    @Test fun aGuardedPushRetiresFailedAndAccessReceiptsButKeepsAnUncertainOne() {
        val e = Env("held-replay")
        val reasons = listOf(Attention.Failed, Attention.SignInRefused, Attention.KeyChanged("git.example.org", 22))
        val ids = e.queuedPastGrace(1, 2, 3, 4)
        e.publisher.script += { throw Death() }
        assertThrows(Death::class.java) { e.sender().run() }
        for ((id, reason) in ids.zip(reasons)) e.park(id, reason)
        val uncertain = ids.last()
        e.park(uncertain, Attention.Uncertain(path(4)))
        val receipt = requireNotNull(e.storedAttempt(uncertain))
        val other = e.queuedPastGrace(5).single()
        assertEquals(SendRun.Finished, e.run())
        assertTrue(e.gone(other))
        assertEquals(receipt, e.storedAttempt(uncertain))
        for ((id, reason) in ids.zip(reasons)) {
            assertEquals(NeedsAttention(reason), e.state(id))
            assertNull(e.storedAttempt(id))
            assertTrue(e.outbox.retry(id, reason))
        }
        assertEquals(SendRun.Finished, e.run())
        assertEquals(listOf(uncertain), e.outbox.items.value.map { it.id })
    }

    @Test fun replayGuardsTheWholeBatchButDoesNotStrandAFreshPost() {
        val (e, id) = replayStart("mixed-replay")
        val fresh = e.queuedPastGrace(2).single()
        val mark = e.attempt(id)
        e.publisher.script += { changes ->
            assertEquals(listOf(e.tip, e.tip), changes.map { it.expectedTip })
            e.publisher.advance { e.publisher.put("elsewhere.md", bytes(1)) }
            PublishResult.Moved(e.publisher.tip)
        }
        assertEquals(SendRun.Finished, e.run())
        assertEquals(NeedsAttention(Attention.Uncertain(path(1, "-2"))), e.state(id))
        assertEquals(mark, e.attempt(id))
        assertNull(e.publisher.bytesAt(path(1, "-2")))
        assertTrue(e.gone(fresh))
        assertArrayEquals(bytes(2), e.publisher.bytesAt(path(2)))
        assertEquals(3, e.publisher.published.size)
    }

    @Test fun replayKeepsItsPath() {
        // The next run opens on A: the post is published again at p-2, never at p, and is never without its mark.
        val (e, id) = replayStart("replay")
        val writes = mutableListOf<String>()
        e.files.onWrite = { file, bytes -> if (file.name == "$id.json") writes += bytes.decodeToString(); false }
        e.publisher.script += { changes ->
            assertEquals(Attempt(e.tip, path(1, "-2"), blob(1)), e.attempt(id))
            e.publisher.land(changes)
        }
        assertEquals(SendRun.Finished, e.run())
        assertEquals(listOf(listOf(path(1, "-2")), listOf(path(1, "-2"))), e.publisher.published.map { p -> p.map { it.path() } })
        assertEquals(listOf(mapOf(path(1, "-2") to null)), e.publisher.published.last().map { it.expect })
        assertTrue(writes.isNotEmpty())
        assertTrue(writes.joinToString(), writes.all { it.contains("\"attempt\":{") })
        assertTrue(e.gone(id))
        assertNull(e.publisher.bytesAt(path(1)))

        // The ref moved and p-2 holds another blob: Uncertain, the mark kept, nothing published.
        val (f, moved) = replayStart("replay-moved")
        f.publisher.advance { f.publisher.put(path(1, "-2"), bytes(9)) }
        assertEquals(SendRun.Finished, f.run())
        assertEquals(NeedsAttention(Attention.Uncertain(path(1, "-2"))), f.state(moved))
        assertEquals(Attempt(f.tip, path(1, "-2"), blob(1)), f.attempt(moved))
        assertEquals(1, f.publisher.published.size)

        // Still on A, but the path is taken when the sender looks before the push: a replay is never renamed.
        val (t, taken) = replayStart("replay-taken")
        t.publisher.put(path(1, "-2"), bytes(9))
        assertEquals(SendRun.Finished, t.run())
        assertEquals(NeedsAttention(Attention.Uncertain(path(1, "-2"))), t.state(taken))
        assertEquals(Attempt(t.tip, path(1, "-2"), blob(1)), t.attempt(taken))
        assertEquals(1, t.publisher.published.size)

        // The replay's publish answers Stale on p-2 with its own blob after a rebuild: delivered, no publish elsewhere.
        val (g, late) = replayStart("replay-late")
        g.publisher.script += { changes ->
            g.publisher.advance { g.publisher.put(path(1, "-2"), bytes(1)) }
            g.publisher.land(changes)
        }
        assertEquals(SendRun.Finished, g.run())
        assertEquals(2, g.publisher.published.size)
        assertTrue(g.gone(late))
        assertNull(g.publisher.bytesAt(path(1)))

        // A refused replay keeps its mark too: the earlier push may still land.
        val (r, refused) = replayStart("replay-refused")
        r.publisher.script += { throw GitError.PushRefused("Posts are closed today") }
        assertEquals(SendRun.Finished, r.run())
        assertEquals(NeedsAttention(Attention.PushRefused("Posts are closed today")), r.state(refused))
        assertEquals(Attempt(r.tip, path(1, "-2"), blob(1)), r.attempt(refused))
    }

    @Test fun exactCopyIsNeverPublished() {
        // A post that was never attempted, whose exact bytes another writer already put at its exact path, is on the
        // site: it is settled without a commit and Home's cache learns it.
        val e = Env("exact-copy")
        val id = e.queuedPastGrace(1).single()
        e.publisher.advance { e.publisher.put(path(1), bytes(1)) }
        val changes = e.cache.changes.value
        assertEquals(SendRun.Finished, e.run())
        assertEquals(listOf("sync"), e.publisher.calls)
        assertTrue(e.gone(id))
        assertTrue(e.cache.changes.value > changes)
        assertTrue(path(1) in e.cache.posts().map { it.path })

        // One byte different is someone else's post: the name is taken, this post goes to the next one.
        val f = Env("near-copy")
        val item = f.queuedPastGrace(1).single()
        f.publisher.put(path(1), bytes(1).copyOf().also { it[it.size - 2] = 'X'.code.toByte() })
        assertEquals(SendRun.Finished, f.run())
        assertEquals(listOf(path(1, "-2")), f.publisher.published.single().map { it.path() })
        assertTrue(f.gone(item))
    }

    @Test fun otherAddressIsHeldBeforeOpening() {
        val elsewhere = Destination("git@git.example.org:ola/other.git", "main")
        val e = Env("other-address")
        val here = e.queue(1)
        val away = e.queue(2, destination = elsewhere)
        e.now += 5 * second
        assertEquals(SendRun.Finished, e.run())
        assertEquals(NeedsAttention(Attention.OtherDestination), e.state(away))
        assertTrue(e.gone(here))
        assertEquals(listOf(listOf(path(1))), e.publisher.published.map { p -> p.map { it.path() } })

        // Only an item for another address: nothing is opened or synced.
        val f = Env("other-address-only")
        val only = f.queue(1, destination = elsewhere)
        f.now += 5 * second
        assertEquals(SendRun.Finished, f.run())
        assertEquals(NeedsAttention(Attention.OtherDestination), f.state(only))
        assertEquals(0, f.opened)
        assertEquals(emptyList<String>(), f.publisher.calls)
    }

    @Test fun storeFailureAfterStaleGenerationIsNotCounted() {
        // The record vanishes while the run waits for the repository; the second OtherDestination write fails.
        val e = Env("stale-generation-store")
        val (first, later) = e.queuedPastGrace(1, 2)
        e.onAuth = {
            e.onAuth = {}
            assertTrue(e.sites.clear())
        }
        e.files.onWrite = { file, bytes -> file.name == "$later.json" && bytes.decodeToString().contains("other-destination") }
        assertEquals(SendRun.Retry, e.run())
        assertEquals(NeedsAttention(Attention.OtherDestination), e.state(first))
        assertEquals(Waiting(null), e.state(later))
        assertEquals(0, e.failures(first))
        assertEquals(0, e.failures(later))
        assertEquals(0, e.opened)
    }

    @Test fun keyIsReadOncePerRun() {
        val e = Env("key-once")
        e.limits = SendLimits(maxItems = 1)
        val ids = e.queuedPastGrace(1, 2, 3)
        var reads = 0
        e.onAuth = { reads++ }
        e.authFailure = CredentialsUnreadable()
        assertEquals(SendRun.Retry, e.run())
        assertEquals(1, reads)
        assertEquals(listOf(NeedsAttention(Attention.KeyUnreadable), Waiting(null), Waiting(null)), ids.map { e.state(it) })
    }


    @Test fun sendAgainDuringTheRunIsANewItem() {
        // A replay is parked for DraftRuleChanged before this run marks it. While a later batch pushes, another writer
        // takes its path, the draft rule comes back and the user presses Retry: back in this run, the replay is
        // Uncertain. The user presses Send again, which clears the mark: the item is a new item now and takes the next
        // free name.
        val rule = DraftRule("draft", "true", "false")
        val e = Env("send-again", site = site(workedExample.withRule(rule)))
        e.limits = SendLimits(maxItems = 1)
        val draft = e.queue(1, draftRule = rule)
        val other = e.queue(2)
        e.now += 5 * second
        e.mark(draft, e.tip)                                     // an earlier run's mark on the tip this run opens on
        assertTrue(e.sites.update { it.copy(profile = it.profile.withRule(null)) })
        e.publisher.script += { changes ->
            e.publisher.advance { e.publisher.put(path(1), bytes(9)) }
            assertTrue(e.sites.update { it.copy(profile = it.profile.withRule(rule)) })
            assertTrue(e.outbox.retry(draft, (e.outbox.items.value.single { it.id == draft }.state as NeedsAttention).reason))
            e.publisher.land(changes)
        }
        val states = Collections.synchronizedList(mutableListOf<OutboxState>())
        val user = CoroutineScope(Dispatchers.Unconfined).launch {
            e.outbox.items.collect { items ->
                val state = items.firstOrNull { it.id == draft }?.state ?: return@collect
                if (states.lastOrNull() != state) states += state
                if (state == NeedsAttention(Attention.Uncertain(path(1)))) e.outbox.sendAgain(draft)
            }
        }
        val answer = try {
            e.run()
        } finally {
            user.cancel()
        }
        assertEquals(SendRun.Finished, answer)
        assertEquals(listOf(NeedsAttention(Attention.DraftRuleChanged), NeedsAttention(Attention.Uncertain(path(1)))),
            states.filterIsInstance<NeedsAttention>())
        assertEquals(listOf(listOf(path(2)), listOf(path(1, "-2"))), e.publisher.published.map { p -> p.map { it.path() } })
        assertTrue(e.gone(draft) && e.gone(other))
        assertArrayEquals(bytes(9), e.publisher.bytesAt(path(1)))
        assertArrayEquals(bytes(1), e.publisher.bytesAt(path(1, "-2")))
    }

    @Test fun secondStaleGenerationIsNotCounted() {
        // A real generation change makes the first open answer StaleGeneration; the record then cannot be read for the
        // second lease check, which answers StaleGeneration again.
        val e = Env("stale-twice")
        val (first, later) = e.queuedPastGrace(1, 2)
        var leaseReads = 0
        e.readSite = { path ->
            if (Thread.currentThread().stackTrace.any { it.methodName.startsWith("lease") } && ++leaseReads == 2) {
                throw IOException("the record could not be read")
            }
            Files.readAllBytes(path)
        }
        e.onAuth = {
            e.onAuth = {}
            val generation = e.sites.newGeneration().name
            assertTrue(e.sites.save(site().copy(generation = generation)))
        }
        assertEquals(SendRun.Retry, e.run())
        assertEquals(2, leaseReads)                             // the scenario really happened
        assertEquals(listOf(Waiting(null), Waiting(null)), listOf(first, later).map { e.state(it) })
        assertEquals(listOf(0, 0), listOf(first, later).map { e.failures(it) })
        assertEquals(emptyList<String>(), e.publisher.calls)
        assertEquals(0, e.opened)
    }

    @Test fun changedPublisherEndsTheRunAlsoWithNothingLeft() {
        // While batch one pushes, the record's address changes within its generation; batch two holds only a claim for
        // the old address.
        val e = Env("changed-publisher")
        e.limits = SendLimits(maxItems = 1)
        val (sent, old) = e.queuedPastGrace(1, 2)
        e.publisher.script += { changes ->
            assertTrue(e.sites.update { it.copy(address = "git@git.example.org:ola/moved.git") })
            e.publisher.land(changes)
        }
        assertEquals(SendRun.Retry, e.run())
        assertTrue(e.gone(sent))
        assertEquals(NeedsAttention(Attention.OtherDestination), e.state(old))
        assertEquals(1, e.publisher.closed)
        assertEquals(listOf("sync", "publish"), e.publisher.calls)
    }

}

private const val REGULAR = 0x81A4   // 100644 in octal: a regular file
private const val LINK = 0xA000      // 120000 in octal: a symbolic link
