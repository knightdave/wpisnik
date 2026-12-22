package pl.rycerz.wpisnik.ui.home

import androidx.lifecycle.viewModelScope
import java.io.File
import java.net.ConnectException
import java.nio.file.Path
import java.time.OffsetDateTime
import java.util.Collections
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.CheckResult
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.LfsTarget
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteSpec
import pl.rycerz.wpisnik.core.git.SyncProgress
import pl.rycerz.wpisnik.core.git.SyncResult
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.data.ChildRepository
import pl.rycerz.wpisnik.data.CredentialsUnreadable
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.RebuildWork
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.trustForTest
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.RecordingScheduler
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.outbox.Destination
import pl.rycerz.wpisnik.outbox.DiskFiles
import pl.rycerz.wpisnik.outbox.FolderProblem
import pl.rycerz.wpisnik.outbox.Outbox
import pl.rycerz.wpisnik.outbox.OutboxActions
import pl.rycerz.wpisnik.outbox.OutboxFiles
import pl.rycerz.wpisnik.outbox.QueueResult
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.ui.composer.AuthorAsk
import pl.rycerz.wpisnik.ui.composer.TestIo
import pl.rycerz.wpisnik.ui.parts.ChipKind
import pl.rycerz.wpisnik.workedExample

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    @get:Rule val tmp = TemporaryFolder()
    private class Fake(
        var files: Map<String, String>,
        var syncError: GitError? = null,
        val onSync: (Fake) -> Unit = {},
    ) : Publisher {
        override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult {
            syncError?.let { throw it }
            onSync(this)
            return SyncResult("t", true)
        }

        override fun list(prefix: String) = files.filterKeys { it.startsWith(prefix) }.map { (path, text) ->
            TreeEntry(path, Publishers.blobId(text.encodeToByteArray()), 0x81A4)
        }

        override fun read(path: String) = files[path]?.encodeToByteArray()
        override fun check(): CheckResult = error("unexpected call: check")
        override fun fetch(paths: List<String>): Map<String, ByteArray> = error("unexpected call: fetch")
        override fun publish(changes: List<Change>, author: Identity): PublishResult = error("unexpected call: publish")
        var closed = false
        override fun close() { closed = true }
    }
    private val files = mapOf(
        "src/content/post/a.md" to "---\ntitle: \"Źródło pod lasem\"\npublishDate: \"2025-11-13\"\n---\n\nWoda.\n",
        "src/content/post/b.md" to "---\ntitle: \"Ferry day\"\npublishDate: \"2 Apr 2026\"\n---\n\nBoat.\n",
    )
    private val a = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43))
    private val b = a.copy(fingerprint = "SHA256:" + "B".repeat(43))
    private val cache by lazy { PostCache(File(tmp.root, "c.json")) }
    private val keys by lazy { HostKeyStore(File(tmp.root, "hk.json")) }
    private var opens = 0
    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun resetMain() {
        // What a model leaves running (its collectors, a deadline timer) ends with the test.
        if (::m.isInitialized) m.viewModelScope.cancel()
        Dispatchers.resetMain()
    }
    private var profile: SiteProfile? = workedExample
    private lateinit var m: HomeViewModel
    private var postsAtOpen = -1
    // The test scheduler queues IO until the model is assigned.
    /** Passes dispatches on, except the one after [holdNext], which waits for [release]. */
    private class Holding(private val inner: CoroutineDispatcher) : CoroutineDispatcher() {
        private var armed = false
        private var held: Pair<CoroutineContext, Runnable>? = null
        val holding get() = held != null

        fun holdNext() {
            armed = true
        }

        fun release() {
            val (context, block) = checkNotNull(held)
            held = null
            inner.dispatch(context, block)
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (armed) {
                armed = false
                held = context to block
            } else inner.dispatch(context, block)
        }
    }

    // The outbox's elapsed clock: virtual time once a test runs in outboxTest, plus the jumps a test makes.
    private var virtualNanos: () -> Long = { 0L }
    private var jump = 0L
    private var afterNextRead: (() -> Unit)? = null // runs once, after the next read has returned its value
    // The outbox's wall clock, which its sent history is kept on: virtual time once a test runs in outboxTest.
    private var wallMillis: () -> Long = { WALL }
    private var nextId = 0x3000L
    /** Every write and deletion of the store's files, with whether it ran on [TestIo]. */
    private val changes = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
    private var duringWrite: (() -> Unit)? = null // runs once, inside the next write of the store's files
    private val recording = object : OutboxFiles by DiskFiles {
        override fun write(file: File, bytes: ByteArray): Boolean {
            changes += "write ${file.name}" to TestIo.active
            return DiskFiles.write(file, bytes).also {
                duringWrite?.let { hook ->
                    duringWrite = null
                    hook()
                }
            }
        }

        override fun delete(path: Path): Boolean {
            changes += "delete ${path.fileName}" to TestIo.active
            return DiskFiles.delete(path)
        }
    }
    private var afterTimerRead: (() -> Unit)? = null // runs once, after the next read a timer of the model makes as it waits
    private val elapsed: () -> Long = {
        (jump + virtualNanos()).also {
            afterNextRead?.let { hook ->
                afterNextRead = null
                hook()
            }
            afterTimerRead?.let { hook ->
                if (readByATimer()) {
                    afterTimerRead = null
                    hook()
                }
            }
        }
    }

    /** Whether the clock is being read by the model's wait for a deadline (a timer), not by a projection or a check. */
    private fun readByATimer(): Boolean = Thread.currentThread().stackTrace.any {
        it.className == HomeViewModel::class.java.name && it.methodName == "awaitElapsed"
    }
    private val outbox by lazy { store() }

    /** A store over the outbox folder; a second one is the store of a new process. */
    private fun store() = Outbox(File(tmp.root, "outbox"), elapsed, { "%016x".format(nextId++) }, recording) { wallMillis() }
    private val sentAt = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private val scheduler = RecordingScheduler()
    private val actions by lazy {
        OutboxActions(outbox, SiteStore(File(tmp.root, "site")), { cache }, scheduler) { sentAt }
    }
    // The author writes the model asked for, in order, and the answer the next one gets (the route writes through the
    // application's settings queue, which keeps the order the user made them in).
    private val authorWrites = mutableListOf<Identity>()
    private var authorAnswer: suspend () -> Boolean = { true }
    private val online = MutableStateFlow(true)
    /** Every call of the store's Undo the model made, with whether it ran on [TestIo]. */
    private val undoCalls = Collections.synchronizedList(mutableListOf<Boolean>())

    /** Passes dispatches on and counts those of the model's projections, which run under their own coroutine name. */
    private class Counting(private val inner: CoroutineDispatcher) : CoroutineDispatcher() {
        var projections = 0

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (context[CoroutineName]?.name == "HomeProjection") projections++
            inner.dispatch(context, block)
        }
    }

    /** Runs dispatched blocks only when told, apart from the test scheduler that runs the main thread. */
    private class Manual : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        val idle get() = queue.isEmpty()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runAll() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    /** A main dispatcher that keeps what is dispatched to it while [closed]: the main thread is busy. Delays run on time. */
    @OptIn(InternalCoroutinesApi::class)
    private class Gate(private val inner: TestDispatcher) : CoroutineDispatcher(), Delay by inner {
        var closed = false
        private val held = ArrayDeque<Pair<CoroutineContext, Runnable>>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (closed) held.addLast(context to block) else inner.dispatch(context, block)
        }

        fun open() {
            closed = false
            while (held.isNotEmpty()) held.removeFirst().let { (context, block) -> inner.dispatch(context, block) }
        }
    }

    private var counting: Counting? = null
    private val projections get() = checkNotNull(counting).projections

    private fun TestScope.vm(
        fake: Fake,
        io: CoroutineDispatcher = Counting(StandardTestDispatcher(testScheduler)).also { counting = it },
        actions: OutboxActions = this@HomeViewModelTest.actions,
        destination: Destination? = this@HomeViewModelTest.destination,
        needsLocalAccess: () -> Boolean = { false },
        recover: () -> Unit = {},
        prepareRebuild: (SyncResult) -> RebuildWork? = { null },
        open: () -> Publisher? = { fake },
    ) = HomeViewModel(
        profile = { profile },
        cache = cache,
        hostKeys = keys,
        open = {
            if (opens++ == 0) postsAtOpen = m.state.value.posts.size
            open()
        },
        siteName = "blog",
        actions = actions,
        online = online,
        destination = destination,
        needsLocalAccess = needsLocalAccess,
        recover = recover,
        prepareRebuild = prepareRebuild,
        // Handed on in the Save handler; the answer comes later, as the settings queue's would.
        saveAuthor = { author ->
            authorWrites += author
            async { authorAnswer() }
        },
        now = { wallMillis() },
        undoPost = { id ->
            undoCalls += TestIo.active
            actions.undo(id)
        },
        io = io,
    ).also { m = it }

    @Test fun listShowsFromCacheBeforeAnyNetwork() = runTest {
        cache.update(Fake(files), workedExample)
        vm(Fake(files))
        advanceUntilIdle()
        assertEquals(2, postsAtOpen)
        assertEquals(listOf("src/content/post/b.md", "src/content/post/a.md"), m.state.value.posts.map { it.path })
    }
    // Setup's Connect already fetched; the connection is gone by the time Home opens
    @Test fun firstHomeIsFilledFromTheLocalTipWhenOffline() = runTest {
        vm(Fake(files, GitError.NoConnection(null)))
        advanceUntilIdle()
        assertEquals(2, m.state.value.posts.size)
        assertNull(m.state.value.problem)
        assertEquals(2, PostCache(File(tmp.root, "c.json")).posts().size)
    }
    @Test fun firstHomePublishesLocalTipBeforeSyncAndShowsTheUpdatedTipAfterward() = runTest {
        val added = "src/content/post/c.md"
        var titlesAtSync = emptyList<String?>()
        val fake = Fake(files) { publisher ->
            titlesAtSync = m.state.value.posts.map { it.title }
            publisher.files = files + (added to "---\ntitle: Lighthouse walk\n---\n\nWind.\n")
        }
        var measured = false
        var fetched = false
        var stopped = false
        vm(fake, prepareRebuild = { result ->
            measured = !fake.closed && result.tip == "t" && cache.posts().size == 3
            val work: RebuildWork = { transfer ->
                if (fetched) {
                    m.setHomeActive(false)
                    stopped = transfer.cancelled
                } else {
                    fetched = fake.closed && !transfer.cancelled && !m.state.value.refreshing
                }
            }
            work
        })
        m.setHomeActive(true)
        advanceUntilIdle()
        assertTrue(measured)
        assertTrue(fetched)
        assertEquals(listOf("Ferry day", "Źródło pod lasem"), titlesAtSync)
        assertEquals(listOf("Ferry day", "Źródło pod lasem", "Lighthouse walk"), m.state.value.posts.map { it.title })
        assertEquals(m.state.value.posts, PostCache(File(tmp.root, "c.json")).posts())
        m.refresh()
        advanceUntilIdle()
        assertTrue(stopped)
    }

    @Test fun reloadUsesTheProfileSettingsChanged() = runTest {
        val more = files + ("src/content/tag/t.md" to "---\ntitle: \"Travel\"\n---\n")
        vm(Fake(more))
        advanceUntilIdle()
        assertEquals(2, m.state.value.posts.size)
        profile = workedExample.copy(folders = workedExample.folders.map {
            if (it.path == "src/content/tag") it.copy(listed = true) else it
        })
        m.reload()
        advanceUntilIdle()
        assertEquals(3, m.state.value.posts.size)
    }
    @Test fun missingTipKeepsOfflineRowsUntilAnAuthoritativeEmptyTreeArrives() = runTest {
        val seeded = cache.update(Fake(files), workedExample)
        val spec = RemoteSpec("https://example.invalid/blog.git", null, Auth.Password("test", charArrayOf('x')))
        var recovered = false
        vm(Fake(emptyMap())) {
            if (recovered) Fake(emptyMap())
            else {
                val missingTip = Publishers.open(File(tmp.root, "repo"), spec) { false }
                object : Publisher by missingTip {
                    override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult =
                        throw GitError.NoConnection(null)
                }
            }
        }
        advanceUntilIdle()
        assertEquals(seeded, m.state.value.posts)
        assertNull(m.state.value.problem)
        m.openSearch()
        m.onQuery("Ferry")
        advanceUntilIdle()
        assertEquals(listOf("Ferry day"), m.state.value.posts.map { it.title })
        val reopened = PostCache(File(tmp.root, "c.json"))
        assertEquals(seeded, reopened.posts())
        assertEquals(listOf("Ferry day"), reopened.search("Ferry").map { it.title })
        recovered = true
        m.closeSearch()
        m.refresh()
        advanceUntilIdle()
        assertTrue(m.state.value.posts.isEmpty())
        assertTrue(PostCache(File(tmp.root, "c.json")).posts().isEmpty())
    }

    @Test fun offlineRefreshIsQuietUntilTheWriterAsksForLocalAccess() = runTest {
        cache.update(Fake(files), workedExample)
        val failure = GitError.NoConnection(ConnectException("failed to connect to blog.lan/192.168.1.15 (port 22)"))
        for ((host, attempts) in listOf("192.168.1.15" to 0, "blog.lan" to 1)) {
            var missing = true
            var recoveries = 0
            val fake = Fake(files, failure)
            vm(fake, destination = Destination("git@$host:ola/blog.git", "main"),
                needsLocalAccess = { missing }, recover = { recoveries++ })
            advanceUntilIdle()
            assertNull(m.state.value.problem)
            assertNull(m.localAccess.step)
            assertFalse(m.state.value.refreshing)
            assertEquals(2, m.state.value.posts.size)
            fun requestAccess() {
                val before = opens
                m.userRefresh()
                advanceUntilIdle()
                assertEquals(before + attempts, opens)
                assertTrue(m.localAccess.launch())
            }
            requestAccess()
            val denied = opens
            m.localAccess.returned()
            m.localAccess.dismiss()
            advanceUntilIdle()
            assertEquals(denied, opens)
            assertEquals(0, recoveries)
            requestAccess()
            val granted = opens
            missing = false
            fake.syncError = null
            m.localAccess.returned()
            advanceUntilIdle()
            assertEquals(granted + 1, opens)
            assertEquals(1, recoveries)
            m.viewModelScope.cancel()
        }
    }
    @Test fun trustAndSignInProblemsNeverApproveAKey() = runTest {
        keys.trustForTest(a)
        val fake = Fake(files, GitError.HostKeyRejected(b))
        vm(fake)
        advanceUntilIdle()
        assertEquals(HomeProblem.KeyChanged(a, b), m.state.value.problem)
        assertEquals(HostKeyStore.Verdict.Changed(a), keys.verdict(b))
        val stranger = b.copy(host = "other.example.org")
        fake.syncError = GitError.HostKeyRejected(stranger)
        m.refresh()
        advanceUntilIdle()
        assertEquals(HomeProblem.ServerNotTrusted, m.state.value.problem)
        assertEquals(HostKeyStore.Verdict.Unknown, keys.verdict(stranger))
        fake.syncError = GitError.AuthRefused(null)
        m.refresh()
        advanceUntilIdle()
        assertEquals(HomeProblem.SignInRefused, m.state.value.problem)
        fake.syncError = GitError.Redirected("https://other.example.org/x.git?token=SENTINEL")
        m.refresh()
        advanceUntilIdle()
        assertEquals(HomeProblem.Redirected("other.example.org"), m.state.value.problem)
        assertFalse(m.state.value.toString().contains("SENTINEL"))
        fake.syncError = GitError.Unexpected(javax.net.ssl.SSLPeerUnverifiedException("SENTINEL"))
        m.refresh()
        advanceUntilIdle()
        assertEquals(HomeProblem.SecureConnectionFailed, m.state.value.problem)
        assertFalse(m.state.value.toString().contains("SENTINEL"))
        fake.syncError = GitError.NoFilter()
        m.refresh()
        advanceUntilIdle()
        assertEquals(HomeProblem.NoFilter, m.state.value.problem)
        assertEquals(2, m.state.value.posts.size)
        val failures = listOf(
            GitError.Unexpected(IllegalStateException("SENTINEL-detail")),
            GitError.Unexpected(javax.net.ssl.SSLProtocolException("SENTINEL connection reset")),
            GitError.NoSuchRepository(null),
            GitError.PushRefused("SENTINEL"),
            GitError.NotLocal("SENTINEL.md"),
        )
        for (e in failures) {
            fake.syncError = e
            m.refresh()
            advanceUntilIdle()
            assertEquals(e.toString(), HomeProblem.Failed, m.state.value.problem)
            assertFalse(m.state.value.toString().contains("SENTINEL"))
            assertEquals(2, m.state.value.posts.size)
        }
    }
    @Test fun searchFiltersWithoutNetwork() = runTest {
        vm(Fake(files))
        advanceUntilIdle()
        val before = opens
        m.openSearch()
        m.onQuery("zrodlo")
        advanceUntilIdle()
        assertEquals(listOf("src/content/post/a.md"), m.state.value.posts.map { it.path })
        m.closeSearch()
        advanceUntilIdle()
        assertEquals(2, m.state.value.posts.size)
        assertEquals(before, opens)
    }
    @Test fun cacheUpdateReachesHomeDuringSearch() = runTest {
        vm(Fake(files))
        advanceUntilIdle()
        m.openSearch()
        m.onQuery("lighthouse")
        advanceUntilIdle()
        assertTrue(m.state.value.posts.isEmpty())
        val added = "src/content/post/c.md"
        // Another writer of the shared cache, such as the outbox sender, installs a new snapshot.
        cache.update(Fake(files + (added to "---\ntitle: Lighthouse walk\n---\n\nWind.\n")), workedExample)
        advanceUntilIdle()
        assertEquals(listOf(added), m.state.value.posts.map { it.path })
        assertTrue(m.state.value.searching)
        assertEquals("lighthouse", m.state.value.query)
        m.closeSearch()
        assertEquals(3, m.state.value.posts.size)
    }
    // Only the cache's collector puts rows on the screen, and refresh opens the repository after them.
    @Test fun refreshWaitsForTheCollectorToShowTheCachedRows() = runTest {
        cache.update(Fake(files), workedExample)
        val io = Holding(StandardTestDispatcher(testScheduler))
        io.holdNext() // The collector's first read of the cache.
        vm(Fake(files), io)
        advanceUntilIdle()
        assertTrue(io.holding)
        assertTrue(m.state.value.posts.isEmpty())
        assertEquals(0, opens)
        io.release()
        advanceUntilIdle()
        assertEquals(cache.posts(), m.state.value.posts)
        assertEquals(2, postsAtOpen)
        assertEquals(1, opens)
    }

    // With a search active, refresh opens the repository only once the matches of the cache's current rows are on the screen.
    @Test fun localMatchesOfASearchAreShownBeforeRefreshOpens() = runTest {
        cache.update(Fake(files), workedExample)
        val io = Holding(StandardTestDispatcher(testScheduler))
        val added = "src/content/post/c.md"
        val newer = files + (added to "---\ntitle: \"Ferry night\"\npublishDate: \"3 Apr 2026\"\n---\n\nDeck.\n")
        val atOpen = mutableListOf<List<String>>()
        val local = Fake(files, GitError.NoConnection(null))
        vm(local, io) {
            atOpen += m.state.value.posts.map { it.path }
            local
        }
        advanceUntilIdle()
        m.openSearch()
        m.onQuery("ferry")
        advanceUntilIdle()
        assertEquals(listOf("src/content/post/b.md"), m.state.value.posts.map { it.path })
        // Another writer pushes a matching post and updates the shared cache; hold the search that filters it.
        local.files = newer
        cache.update(Fake(newer), workedExample)
        io.holdNext()
        advanceUntilIdle()
        assertTrue(io.holding)
        val opensBefore = opens
        m.refresh()
        advanceUntilIdle()
        assertEquals(opensBefore, opens)
        assertEquals(listOf("src/content/post/b.md"), m.state.value.posts.map { it.path })
        io.release()
        advanceUntilIdle()
        assertEquals(opensBefore + 1, opens)
        assertEquals(listOf(added, "src/content/post/b.md"), atOpen.last())
    }

    private val lighthouse = files + ("src/content/post/c.md" to
        "---\ntitle: \"Lighthouse walk\"\npublishDate: \"2026-04-05\"\n---\n\nWind.\n")

    // A refresh started while the query's filter runs opens the repository only with that query's rows on the screen.
    @Test fun refreshWaitsForTheRowsOfTheCurrentQuery() = runTest {
        cache.update(Fake(lighthouse), workedExample)
        val io = Holding(StandardTestDispatcher(testScheduler))
        val atOpen = mutableListOf<List<String>>()
        // No local tip: the refresh changes nothing in the cache, so the revision stays the one on the screen.
        val local = object : Publisher by Fake(lighthouse, GitError.NoConnection(null)) {
            override fun hasLocalTip() = false
        }
        vm(Fake(lighthouse), io) {
            atOpen += m.state.value.posts.map { it.path }
            local
        }
        advanceUntilIdle()
        m.openSearch()
        m.onQuery("ferry")
        advanceUntilIdle()
        assertEquals(listOf("src/content/post/b.md"), m.state.value.posts.map { it.path })
        io.holdNext()
        m.onQuery("wind")
        assertTrue(io.holding)
        val opensBefore = opens
        val changesBefore = cache.changes.value
        m.refresh()
        advanceUntilIdle()
        assertEquals(opensBefore, opens)
        assertEquals(listOf("src/content/post/b.md"), m.state.value.posts.map { it.path })
        io.release()
        advanceUntilIdle()
        assertEquals(opensBefore + 1, opens)
        assertEquals(listOf("src/content/post/c.md"), atOpen.last())
        assertEquals(changesBefore, cache.changes.value)
    }

    @Test fun closingTheSearchReleasesAWaitingRefreshWithAllRows() = runTest {
        cache.update(Fake(lighthouse), workedExample)
        val io = Holding(StandardTestDispatcher(testScheduler))
        val atOpen = mutableListOf<List<String>>()
        // No local tip: the refresh changes nothing in the cache, so the revision stays the one on the screen.
        val local = object : Publisher by Fake(lighthouse, GitError.NoConnection(null)) {
            override fun hasLocalTip() = false
        }
        vm(Fake(lighthouse), io) {
            atOpen += m.state.value.posts.map { it.path }
            local
        }
        advanceUntilIdle()
        m.openSearch()
        m.onQuery("ferry")
        advanceUntilIdle()
        io.holdNext()
        m.onQuery("wind")
        val opensBefore = opens
        m.refresh()
        advanceUntilIdle()
        assertEquals(opensBefore, opens)
        m.closeSearch()
        advanceUntilIdle()
        assertEquals(opensBefore + 1, opens)
        assertEquals(cache.posts().map { it.path }, atOpen.last())
        assertEquals(3, atOpen.last().size)
        // The filter that closing replaced never puts its rows on the screen.
        io.release()
        advanceUntilIdle()
        assertEquals(cache.posts(), m.state.value.posts)
    }

    // Rows of the older snapshot committed for a newer query do not stand in for the newer snapshot's rows.
    @Test fun refreshSyncsOnlyAfterTheRowsOfItsOwnLocalUpdate() = runTest {
        cache.update(Fake(files), workedExample)
        val io = Holding(StandardTestDispatcher(testScheduler))
        val atSync = mutableListOf<List<String>>()
        val local = Fake(files, onSync = { atSync += m.state.value.posts.map { it.path } })
        vm(local, io)
        advanceUntilIdle()
        m.openSearch()
        m.onQuery("ferry")
        advanceUntilIdle()
        assertEquals(listOf("src/content/post/b.md"), m.state.value.posts.map { it.path })
        // The local tip now holds a new post: the refresh's local update installs a new snapshot.
        local.files = lighthouse
        val syncsBefore = atSync.size
        m.refresh()
        io.holdNext() // The collector's read of that new snapshot.
        advanceUntilIdle()
        assertTrue(io.holding)
        assertEquals(syncsBefore, atSync.size)
        // Closing the search commits the rows of the older snapshot for the new query.
        m.closeSearch()
        advanceUntilIdle()
        assertEquals(syncsBefore, atSync.size)
        assertEquals(listOf("src/content/post/b.md", "src/content/post/a.md"), m.state.value.posts.map { it.path })
        io.release()
        advanceUntilIdle()
        assertEquals(syncsBefore + 1, atSync.size)
        assertEquals(listOf("src/content/post/c.md", "src/content/post/b.md", "src/content/post/a.md"), atSync.last())
    }

    @Test fun aHomeClearedWhileWaitingForTheRepositoryLeavesTheCacheAlone() = runTest {
        cache.update(Fake(files), workedExample)
        val before = cache.changes.value
        val newer = Fake(files + ("src/content/post/c.md" to "---\ntitle: Lighthouse walk\n---\n\nWind.\n"))
        var closed = false
        vm(newer) {
            // Home was cleared while this refresh waited for the repository permit.
            m.viewModelScope.cancel()
            object : Publisher by newer {
                override fun close() {
                    closed = true
                }
            }
        }
        advanceUntilIdle()
        assertTrue(closed)
        assertEquals(before, cache.changes.value)
        assertEquals(2, cache.posts().size)
    }
    // An unusable key is not "no site": the cached list stays and Fix is offered
    @Test fun unreadableKeyKeepsTheListAndAsksForFix() = runTest {
        cache.update(Fake(files), workedExample)
        vm(Fake(files)) { throw CredentialsUnreadable() }
        advanceUntilIdle()
        assertEquals(HomeProblem.KeyUnreadable, m.state.value.problem)
        assertEquals(2, m.state.value.posts.size)
    }

    /** Runs [body] with the outbox's clock on virtual time, then cancels what the model left running. */
    private fun outboxTest(body: suspend TestScope.() -> Unit) = runTest {
        virtualNanos = { testScheduler.currentTime * 1_000_000 }
        wallMillis = { WALL + testScheduler.currentTime }
        try {
            body()
        } finally {
            if (::m.isInitialized) m.viewModelScope.cancel()
        }
    }

    private val destination = Destination("git@git.example.org:ola/blog.git", "main")
    private fun draft(text: String) = PostDraft("$text\n", "src/content/post", language = "en")
    private fun unfinished(text: String) = outbox.saveDraft(null, draft(text))!!

    /** Queued now: its Undo period ends five seconds from now on the outbox's clock. */
    private fun waiting(text: String, to: Destination = destination, folders: List<ChildRepository> = emptyList()): String {
        val draft = draft(text)
        val id = outbox.saveDraft(null, draft)!!
        val queued = outbox.queue(id, draft, PostFile.prepare(workedExample, draft, sentAt), sentAt, to, emptyList(), children = folders)
        assertTrue(queued is QueueResult.Queued)
        return id
    }

    private fun writingFolder() = ChildRepository("src", "../writing.git", null, "https://git.example.org/ola/writing.git",
        null, "main", "1".repeat(40), "1".repeat(40), "saved", "slot", null)

    /** Queued, then stopped by a run with [reason]; the clock jumps past its Undo period. Make these before waiting ones. */
    private fun failed(text: String, reason: Attention, to: Destination = destination,
        folders: List<ChildRepository> = emptyList(), problem: FolderProblem? = null): String {
        val id = waiting(text, to, folders)
        jump += Outbox.UNDO_WINDOW.toNanos()
        val run = outbox.beginRun()!!
        assertEquals(listOf(id), outbox.claim(run, 20, Long.MAX_VALUE).map { it.id })
        assertTrue(outbox.attention(run, id, reason, clearMark = false, folder = problem))
        outbox.endRun(run)
        return id
    }

    @Test(timeout = 30_000) fun approvingTheDisplayedServerRetriesItsPostsAfterAnOfflineRoundTrip() = outboxTest {
        val sites = SiteStore(File(tmp.root, "site"))
        val site = Site(destination.address, destination.branch, workedExample)
        assertTrue(sites.create(site))
        val host = "https://photos.example.org"
        val target = LfsTarget(site.address, "$host/album", host)
        sites.approvedPhotos(site, target, null)
        val reason = Attention.PhotoUpload(LfsProblem.Consent, sites.photoRequest(site, target)!!)
        val first = failed("First", reason)
        val second = failed("Second", reason)
        val other = failed("Other", Attention.PhotoUpload(LfsProblem.Consent))
        val folder = writingFolder()
        val linked = reason.copy(request = reason.request!!.copy(revision = "b".repeat(36)))
        val child = failed("From the folder", linked, folders = listOf(folder), problem = FolderProblem(folder.path))
        vm(Fake(files), actions = OutboxActions(outbox, sites, { cache }, scheduler) { sentAt })
        advanceUntilIdle()
        assertEquals(RowAction.Retry, row(other).action)
        m.askForPhotos(row(child))
        val folderPrompt = m.photoPrompt.value!!
        assertEquals(folder.path, folderPrompt.folder)
        m.closePhotos(folderPrompt)
        assertEquals(RowAction.AllowPhotos, row(second).action)
        m.askForPhotos(row(second))
        val cancelled = m.photoPrompt.value!!
        assertNull(cancelled.folder)
        m.closePhotos(cancelled)
        m.confirmPhotos(cancelled)
        assertTrue(sites.approvedPhotos(site, target, null).isEmpty())
        m.askForPhotos(row(second))
        val ask = m.photoPrompt.value!!
        online.value = false
        advanceUntilIdle()
        assertTrue(ask === m.photoPrompt.value)
        online.value = true
        advanceUntilIdle()
        val lease = sites.lease(site)
        try {
            m.confirmPhotos(ask)
            advanceUntilIdle()
            assertTrue(m.photoPrompt.value!!.failed)
            assertTrue(sites.approvedPhotos(site, target, null).isEmpty())
            assertEquals(OutboxState.NeedsAttention(reason), state(second))
        } finally {
            lease.release()
        }
        val retry = m.photoPrompt.value!!
        m.confirmPhotos(retry)
        m.confirmPhotos(retry)
        advanceUntilIdle()
        assertNull(m.photoPrompt.value)
        assertEquals(setOf(host), sites.approvedPhotos(site, target, null))
        assertTrue(state(first) is OutboxState.Waiting)
        assertTrue(state(second) is OutboxState.Waiting)
        assertTrue(state(other) is OutboxState.NeedsAttention)
        assertEquals(OutboxState.NeedsAttention(linked), state(child))
    }

    @Test fun localPhotoRetryKeepsTheItemUntilPermissionIsGranted() = outboxTest {
        val reason = Attention.PhotoUpload(LfsProblem.LocalNetwork)
        val id = failed("Fog over the harbour.", reason)
        var missing = true
        vm(Fake(files), needsLocalAccess = { missing })
        advanceUntilIdle()
        m.retry(id, reason)
        advanceUntilIdle()
        assertTrue(m.localAccess.launch())
        m.localAccess.returned()
        assertTrue(m.localAccess.denied)
        assertEquals(OutboxState.NeedsAttention(reason), state(id))
        assertTrue(m.localAccess.launch())
        missing = false
        m.localAccess.returned()
        advanceUntilIdle()
        assertTrue(state(id) is OutboxState.Waiting)
    }

    @Test fun scheduledRowTurnsIntoDeliveryAtTheDeadlineAndReturnsOnClockRollback() = outboxTest {
        val post = draft("Fog over the harbour.")
        val id = outbox.saveDraft(null, post)!!
        val due = java.time.Instant.ofEpochMilli(WALL + 120_000L).atOffset(sentAt.offset)
        assertTrue(outbox.queue(id, post, PostFile.prepare(workedExample, post, due), due, destination,
            emptyList(), scheduled = true) is QueueResult.Queued)
        vm(Fake(files))
        runCurrent()
        assertEquals(R.string.send_scheduled, row(id).chipLabel)
        assertEquals(id, undo?.id)
        assertEquals(RowMenu.None, row(id).menu)
        advanceTimeBy(119_999L)
        runCurrent()
        assertNull(undo)
        assertEquals(RowTap.Edit, row(id).tap)
        assertEquals(RowMenu.EditDiscard, row(id).menu)
        assertEquals(R.string.send_scheduled, row(id).chipLabel)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(ChipKind.Sending, row(id).chip)
        wallMillis = { WALL }
        m.onResume()
        runCurrent()
        assertEquals(R.string.send_scheduled, row(id).chipLabel)
        online.value = false
        wallMillis = { WALL + 120_001L }
        m.onResume()
        runCurrent()
        assertEquals(ChipKind.Waiting, row(id).chip)
    }

    private fun row(id: String) = m.state.value.outbox.single { it.id == id }
    private val noMismatch: (String, Int) -> Boolean = { _, _ -> false }

    @Test fun outboxAndOnlineReachTheState() = outboxTest {
        File(tmp.root, "outbox").mkdirs()
        File(tmp.root, "outbox/00000000000000ff.json").writeText("{")
        val failedId = failed("Fog over the harbour.", Attention.PushRefused("Posts are closed today"))
        val draftId = unfinished("Notes from the ferry.")
        val waitingId = waiting("Rain over the old bridge.")
        vm(Fake(files))
        advanceTimeBy(1_000)
        runCurrent()
        val items = actions.items.value
        val elapsed = jump + virtualNanos()
        assertEquals(listOf(failedId, waitingId, draftId), m.state.value.outbox.map { it.id })
        assertEquals(onPhoneRows(items, true, null, noMismatch, elapsed), m.state.value.outbox)
        assertEquals(1, m.state.value.unreadable)
        assertTrue(m.state.value.online)
        assertEquals(ChipKind.Sending, row(waitingId).chip)
        assertEquals(R.string.home_sending, row(waitingId).chipLabel)

        online.value = false
        runCurrent()
        assertFalse(m.state.value.online)
        assertEquals(ChipKind.Waiting, row(waitingId).chip)
        assertEquals(R.string.home_waiting, row(waitingId).chipLabel)
        assertEquals(onPhoneRows(items, false, null, noMismatch, elapsed), m.state.value.outbox)
    }

    @Test fun rowGainsItsMenuWhenTheDeadlinePassesWithoutAnotherEmission() = outboxTest {
        val id = waiting("Rain over the old bridge.")
        val items = actions.items.value
        vm(Fake(files))
        advanceTimeBy(4_999)
        runCurrent()
        assertEquals(RowTap.None, row(id).tap)
        assertEquals(RowMenu.None, row(id).menu)
        val before = projections
        advanceTimeBy(1)
        runCurrent()
        assertSame(items, actions.items.value)
        assertEquals(RowTap.Edit, row(id).tap)
        assertEquals(RowMenu.EditDiscard, row(id).menu)
        assertEquals(before + 1, projections)
        // Nothing is left to wait for.
        advanceUntilIdle()
        assertEquals(5_000, currentTime)
        assertEquals(before + 1, projections)
    }

    @Test fun resumeReprojects() = outboxTest {
        val id = waiting("Rain over the old bridge.")
        vm(Fake(files))
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(RowMenu.None, row(id).menu)
        // The phone slept: the elapsed clock ran past the deadline, the scheduled delay did not.
        jump += Outbox.UNDO_WINDOW.toNanos()
        runCurrent()
        assertEquals(RowMenu.None, row(id).menu)
        m.onResume()
        runCurrent()
        assertEquals(RowTap.Edit, row(id).tap)
        assertEquals(RowMenu.EditDiscard, row(id).menu)
        // The projection on resume replaced the schedule: the old delay never fires.
        val before = projections
        advanceUntilIdle()
        assertEquals(1_000, currentTime)
        assertEquals(before, projections)
    }

    @Test fun problemAndMismatchChangesReproject() = outboxTest {
        keys.trustForTest(a)
        keys.accept(b)
        val keyMissing = failed("Fog over the harbour.", Attention.KeyNotOnServer)
        val keyChanged = failed("Rain over the old bridge.", Attention.KeyChanged(b.host, b.port))
        val fake = Fake(files)
        vm(fake)
        advanceUntilIdle()
        assertEquals(RowAction.Fix, row(keyMissing).action)
        assertEquals(RowAction.Settings, row(keyChanged).action)

        // The banner's Fix cures a key the server does not know; the row leaves the action to it.
        fake.syncError = GitError.AuthRefused(null)
        m.refresh()
        advanceUntilIdle()
        assertEquals(HomeProblem.SignInRefused, m.state.value.problem)
        assertNull(row(keyMissing).action)
        assertEquals(RowAction.Settings, row(keyChanged).action)
        fake.syncError = null
        m.refresh()
        advanceUntilIdle()
        assertNull(m.state.value.problem)
        assertEquals(RowAction.Fix, row(keyMissing).action)

        // Once the mismatch is gone, the row cannot offer the pin; it offers Retry (Decision 17).
        assertEquals(HostKeyStore.PinResult.PINNED, keys.pin(keys.challenge(b)!!))
        advanceUntilIdle()
        assertEquals(RowAction.Retry, row(keyChanged).action)
        assertEquals(RowAction.Fix, row(keyMissing).action)
    }

    @Test fun noScheduleWithoutADeadlineAhead() = outboxTest {
        val failedId = failed("Fog over the harbour.", Attention.Failed)
        val draftId = unfinished("Notes from the ferry.")
        val late = waiting("Rain over the old bridge.")
        // Its Undo period ended exactly when Home opens.
        jump += Outbox.UNDO_WINDOW.toNanos()
        vm(Fake(files))
        advanceUntilIdle()
        assertEquals(0, currentTime)
        assertEquals(listOf(failedId, late, draftId), m.state.value.outbox.map { it.id })
        assertEquals(RowTap.Edit, row(late).tap)
        assertEquals(RowMenu.EditDiscard, row(late).menu)
    }

    @Test fun itemsAndUnreadableChangedAfterTheStartReachTheState() = outboxTest {
        // The outbox folder cannot be listed at first: no items, nothing unreadable.
        File(tmp.root, "outbox").writeText("")
        vm(Fake(files))
        advanceUntilIdle()
        assertEquals(emptyList<OnPhoneRow>(), m.state.value.outbox)
        assertEquals(0, m.state.value.unreadable)

        // Listing succeeds on the next use and finds one record it cannot read; the list of items stays empty and equal.
        val folder = File(tmp.root, "outbox")
        assertTrue(folder.delete())
        assertTrue(folder.mkdir())
        File(folder, "00000000000000ff.json").writeText("{")
        val items = actions.items.value
        assertFalse(outbox.hasWaiting())
        assertSame(items, actions.items.value)
        runCurrent()
        assertEquals(1, m.state.value.unreadable)

        // A new item, and nothing else.
        val id = unfinished("Notes from the ferry.")
        runCurrent()
        assertEquals(listOf(id), m.state.value.outbox.map { it.id })
        assertEquals(1, m.state.value.unreadable)
    }

    @Test fun theTimerFiresAtTheNearerOfTwoDeadlines() = outboxTest {
        val first = waiting("Rain over the old bridge.") // deadline at 5 s on the outbox's clock
        jump += 2_000_000_000L
        val second = waiting("Fog over the harbour.") // deadline at 7 s
        vm(Fake(files)) // the outbox's clock reads 2 s
        advanceTimeBy(2_999)
        runCurrent()
        assertEquals(RowMenu.None, row(first).menu)
        assertEquals(RowMenu.None, row(second).menu)
        val before = projections
        advanceTimeBy(1)
        runCurrent()
        assertEquals(RowMenu.EditDiscard, row(first).menu)
        assertEquals(RowMenu.None, row(second).menu)
        assertEquals(before + 1, projections)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(RowMenu.EditDiscard, row(second).menu)
        assertEquals(before + 2, projections)
        advanceUntilIdle()
        assertEquals(5_000, currentTime)
    }

    // The collector of online misses a round trip (true, false, true) that happens while a projection runs: the
    // projection maps what was collected, so the state stays online with no further event to correct it.
    @Test fun onlineRoundTripDuringProjectionKeepsLatestState() = outboxTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val io = Manual()
        fun settle() {
            do {
                runCurrent()
                io.runAll()
                runCurrent()
            } while (!io.idle)
        }
        val id = waiting("Rain over the old bridge.")
        jump += Outbox.UNDO_WINDOW.toNanos()
        vm(Fake(files), io)
        settle()
        assertTrue(m.state.value.online)
        assertEquals(ChipKind.Sending, row(id).chip)

        m.onResume()
        runCurrent() // the projection now waits for io
        assertFalse(io.idle)
        online.value = false
        io.runAll()
        online.value = true
        settle()
        assertTrue(m.state.value.online)
        assertEquals(ChipKind.Sending, row(id).chip)
    }

    // Mapping took long enough for the deadline to pass before the rows were published: the timer is armed from the
    // deadline and the clock at that moment, so the due projection follows at once instead of after a fresh delay.
    @Test fun deadlinePassedDuringProjectionDoesNotStartAnotherFullDelay() = outboxTest {
        val id = waiting("Rain over the old bridge.") // deadline at 5 s
        vm(Fake(files))
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(RowMenu.None, row(id).menu)
        val before = projections
        // Resume's own check of the Undo offer, then the projection's clock read, then two seconds of mapping.
        afterNextRead = { afterNextRead = { jump += 2_000_000_000L } }
        m.onResume()
        runCurrent()
        assertEquals(RowMenu.EditDiscard, row(id).menu)
        assertEquals(4_000, currentTime)
        assertEquals(before + 2, projections)
        advanceUntilIdle()
        assertEquals(4_000, currentTime)
        assertEquals(before + 2, projections)
    }

    // The timer read the clock (one second left) and the main thread was busy for that second: once it is free, the
    // passed deadline is not given a fresh delay.
    @Test fun deadlineExpiresWhileMainIsQueuedAfterTimerClockRead() = outboxTest {
        val gate = Gate(StandardTestDispatcher(testScheduler))
        Dispatchers.setMain(gate)
        val id = waiting("Rain over the old bridge.") // deadline at 5 s
        vm(Fake(files))
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(RowMenu.None, row(id).menu)
        // Right after the timer has read the clock (one second left), the main thread is busy.
        afterTimerRead = { gate.closed = true }
        m.onResume()
        runCurrent()
        assertTrue(gate.closed)
        assertEquals(RowMenu.None, row(id).menu)
        val before = projections
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(RowMenu.None, row(id).menu)
        gate.open()
        runCurrent()
        assertEquals(5_000, currentTime)
        assertEquals(RowMenu.EditDiscard, row(id).menu)
        assertEquals(before + 1, projections)
        advanceUntilIdle()
        assertEquals(5_000, currentTime)
        assertEquals(before + 1, projections)
    }

    // The card's calls (Task 11b3). The io here is TestIo: it marks what it runs and can hold it, as a slow disk would.

    private fun TestScope.cardVm(): TestIo {
        val io = TestIo(StandardTestDispatcher(testScheduler))
        vm(Fake(files), io = io)
        advanceUntilIdle()
        return io
    }

    private fun state(id: String) = actions.items.value.singleOrNull { it.id == id }?.state

    /** Queued, its Undo period over: the row opens with Edit. */
    private fun editable(text: String): String = waiting(text).also { jump += Outbox.UNDO_WINDOW.toNanos() }

    /** The item [id], stopped with [from], is picked up by a run again and stopped with [to]. */
    private fun restop(id: String, from: Attention, to: Attention) {
        assertTrue(outbox.retry(id, from))
        val run = outbox.beginRun()!!
        assertTrue(outbox.claim(run, 100, Long.MAX_VALUE).any { it.id == id })
        assertTrue(outbox.attention(run, id, to, clearMark = false))
        outbox.endRun(run)
    }

    private val hook = Attention.PushRefused("hook declined")

    @Test fun workingStartsWithTheCallAndEndsWithItsAnswer() = outboxTest {
        val id = editable("Rain over the old bridge.")
        val io = cardVm()
        val opened = mutableListOf<String>()
        io.hold()
        m.edit(id) { opened += it }
        // Working from the tap on, while the store has not been asked yet.
        assertEquals(setOf(id), m.state.value.working)
        assertTrue(m.isWorking(id))
        runCurrent()
        assertEquals(setOf(id), m.state.value.working)
        assertTrue(state(id) is OutboxState.Waiting)
        io.release()
        advanceUntilIdle()
        assertEquals(OutboxState.Unfinished, state(id))
        assertEquals(listOf(id), opened)
        assertEquals(emptySet<String>(), m.state.value.working)
        assertFalse(m.isWorking(id))
    }

    @Test fun workingEndsWhenTheCallFails() = outboxTest {
        val refused = failed("Fog over the harbour.", Attention.Failed)
        val noAuthor = failed("Wind on the pier.", Attention.NoAuthor)
        val claimed = editable("Rain over the old bridge.")
        val io = cardVm()
        // The run is not confirmed: the retry changes nothing, the row stops working.
        scheduler.confirms = false
        io.hold()
        m.retry(refused, Attention.Failed)
        assertEquals(setOf(refused), m.state.value.working)
        io.release()
        advanceUntilIdle()
        assertEquals(OutboxState.NeedsAttention(Attention.Failed), state(refused))
        assertEquals(emptySet<String>(), m.state.value.working)
        scheduler.confirms = true
        // A run holds the item: Edit answers Claimed and opens nothing.
        val run = outbox.beginRun()!!
        assertEquals(listOf(claimed), outbox.claim(run, 20, Long.MAX_VALUE).map { it.id })
        val opened = mutableListOf<String>()
        m.edit(claimed) { opened += it }
        advanceUntilIdle()
        assertEquals(emptyList<String>(), opened)
        assertEquals(emptySet<String>(), m.state.value.working)
        outbox.endRun(run)
        // The author is not stored: the dialog says so, the row stops working, and nothing is retried.
        scheduler.calls.clear()
        authorAnswer = { false }
        m.openAuthor(noAuthor)
        val ask = checkNotNull(m.state.value.author)
        m.saveAuthor(ask.editId, "Ola", "ola@example.invalid")
        advanceUntilIdle()
        assertEquals(AuthorAsk(ask.editId, saving = false, failed = true), m.state.value.author)
        assertEquals(emptySet<String>(), m.state.value.working)
        assertEquals(emptyList<String>(), scheduler.calls.toList())
    }

    /** Every store call and every retry of the cure run on the io dispatcher, never on the main one. */
    @Test fun theCardsCallsRunOffTheMainThread() = outboxTest {
        val refused = failed("Fog over the harbour.", Attention.Failed)
        val unsure = failed("Rain over the old bridge.", Attention.Uncertain("src/content/post/rain.md"))
        val noAuthor = failed("Wind on the pier.", Attention.NoAuthor)
        val curable = failed("Snow at the harbour.", Attention.KeyNotOnServer)
        val draft = unfinished("Notes from the ferry.")
        val io = cardVm()
        val scheduled = mutableListOf<Boolean>()
        scheduler.onAfterSend = { scheduled += TestIo.active }
        m.retry(refused, Attention.Failed)
        advanceUntilIdle()
        m.sendAgain(unsure)
        advanceUntilIdle()
        assertTrue(state(refused) is OutboxState.Waiting)
        assertTrue(state(unsure) is OutboxState.Waiting)
        assertEquals(List(4) { true }, scheduled)
        // Edit and Discard wait for io: held there, the store is not asked.
        io.hold()
        m.discard(draft)
        runCurrent()
        assertEquals(OutboxState.Unfinished, state(draft))
        io.release()
        advanceUntilIdle()
        assertNull(state(draft))
        // The author's write, then the cure: each item it cures is retried on io.
        m.openAuthor(noAuthor)
        m.saveAuthor(checkNotNull(m.state.value.author).editId, " Ola ", " ola@example.invalid ")
        advanceUntilIdle()
        assertEquals(listOf(Identity("Ola", "ola@example.invalid")), authorWrites)
        assertNull(m.state.value.author)
        assertTrue(state(noAuthor) is OutboxState.Waiting)
        assertTrue(state(curable) is OutboxState.Waiting)
        assertEquals(List(8) { true }, scheduled)
    }

    @Test fun aSecondRequestForAWorkingRowIsIgnored() = outboxTest {
        val refused = failed("Fog over the harbour.", Attention.Failed)
        val id = editable("Rain over the old bridge.")
        val io = cardVm()
        val opened = mutableListOf<String>()
        io.hold()
        m.edit(id) { opened += it }
        m.edit(id) { opened += it }
        m.discard(id)
        m.retry(refused, Attention.Failed)
        m.retry(refused, Attention.Failed)
        m.sendAgain(refused)
        assertEquals(setOf(id, refused), m.state.value.working)
        io.release()
        advanceUntilIdle()
        assertEquals(listOf(id), opened)
        assertEquals(OutboxState.Unfinished, state(id))
        // One retry: a confirmed run, the write, one more run.
        assertEquals(listOf("afterSend PT0S", "afterSend PT0S"), scheduler.calls.toList())
        assertEquals(emptySet<String>(), m.state.value.working)
    }

    /** Retry acts on the cause: every item whose reason equals the one shown (the same kind and the same words). */
    @Test fun retryRetriesEveryItemWithAnEqualReason() = outboxTest {
        val folder = writingFolder()
        val isolated = failed("High water.", hook, folders = listOf(folder))
        val same = List(3) { failed("Fog over the harbour $it.", hook) }
        val otherWords = failed("Rain over the old bridge.", Attention.PushRefused("branch is protected"))
        val otherKind = failed("Wind on the pier.", Attention.Failed)
        val io = cardVm()
        assertEquals(hook, row(same.last()).reason)
        io.hold()
        m.retry(same.last(), row(same.last()).reason)
        assertEquals(same.toSet(), m.state.value.working)
        io.release()
        advanceUntilIdle()
        for (id in same) assertTrue(state(id) is OutboxState.Waiting)
        assertEquals(OutboxState.NeedsAttention(hook), state(isolated))
        m.retry(isolated, hook)
        advanceUntilIdle()
        assertTrue(state(isolated) is OutboxState.Waiting)
        assertEquals(OutboxState.NeedsAttention(Attention.PushRefused("branch is protected")), state(otherWords))
        assertEquals(OutboxState.NeedsAttention(Attention.Failed), state(otherKind))
        assertEquals(emptySet<String>(), m.state.value.working)
    }

    /**
     * The row was drawn with one cause and the stored cause changed before the tap reached the model: Retry acts on the
     * cause that was shown. The tapped item keeps its new cause, and so do the peers of that new cause; the items that
     * still hold the shown cause are retried.
     */
    @Test fun retryActsOnTheCauseThatWasShown() = outboxTest {
        val tapped = failed("Fog over the harbour.", hook)
        val peer = failed("Rain over the old bridge.", hook)
        val newPeer = failed("Wind on the pier.", Attention.SignInRefused)
        val local = failed("Clouds.", Attention.NoFilter)
        val other = failed("Waves.", Attention.NoFilter, destination.copy(branch = "elsewhere"))
        cardVm()
        assertTrue(m.needsDownload(local))
        assertFalse(m.needsDownload(other))
        restop(local, Attention.NoFilter, Attention.Failed)
        assertFalse(m.needsDownload(local))
        val shown = row(tapped).reason
        assertEquals(hook, shown)
        restop(tapped, hook, Attention.SignInRefused)
        m.retry(tapped, shown)
        advanceUntilIdle()
        assertEquals(OutboxState.NeedsAttention(Attention.SignInRefused), state(tapped))
        assertEquals(OutboxState.NeedsAttention(Attention.SignInRefused), state(newPeer))
        assertTrue(state(peer) is OutboxState.Waiting)
    }

    /** A cause that changes while the item's retry waits for the scheduler is not cleared: for the tapped item and a peer. */
    @Test fun aCauseThatChangesDuringTheStoreCallIsNotCleared() = outboxTest {
        val tapped = failed("Fog over the harbour.", hook)
        val peer = failed("Rain over the old bridge.", hook)
        val kept = failed("Wind on the pier.", hook)
        cardVm()
        // Each item's retry asks the scheduler first; at that moment its cause becomes another one. The item asking is the
        // oldest one still working, since each is released on its own answer.
        val changes = mapOf(tapped to Attention.SignInRefused, peer to Attention.PushRefused("branch is protected"))
        val peers = listOf(tapped, peer, kept)
        scheduler.onAfterSend = {
            val asking = peers.firstOrNull { m.isWorking(it) }
            val to = changes[asking]
            if (asking != null && to != null && state(asking) == OutboxState.NeedsAttention(hook)) restop(asking, hook, to)
        }
        m.retry(tapped, row(tapped).reason)
        advanceUntilIdle()
        assertEquals(OutboxState.NeedsAttention(Attention.SignInRefused), state(tapped))
        assertEquals(OutboxState.NeedsAttention(Attention.PushRefused("branch is protected")), state(peer))
        assertTrue(state(kept) is OutboxState.Waiting)
    }

    /** Each row works until its own answer: a row whose retry has answered takes input while the next one waits. */
    @Test fun eachRowWorksUntilItsOwnAnswer() = outboxTest {
        val peers = List(3) { failed("Fog over the harbour $it.", hook) }
        cardVm()
        val seen = mutableListOf<Set<String>>()
        scheduler.onAfterSend = { seen += m.state.value.working }
        m.retry(peers.last(), hook)
        advanceUntilIdle()
        val (a, b, c) = peers
        assertEquals(listOf(setOf(a, b, c), setOf(a, b, c), setOf(b, c), setOf(b, c), setOf(c), setOf(c)), seen)
        assertEquals(emptySet<String>(), m.state.value.working)
    }

    /** A retry never starts for an item another call holds: the cure leaves an item a manual Retry holds. */
    @Test fun theCureLeavesAnItemAManualRetryHolds() = outboxTest {
        val held = failed("Fog over the harbour.", Attention.Failed)
        val noAuthor = failed("Wind on the pier.", Attention.NoAuthor)
        val io = cardVm()
        io.holdNext()
        m.retry(held, Attention.Failed)
        m.openAuthor(noAuthor)
        m.saveAuthor(checkNotNull(m.state.value.author).editId, "Ola", "ola@example.invalid")
        advanceUntilIdle()
        // The cure ran while the manual Retry held its item: it retried the other one only.
        assertTrue(state(noAuthor) is OutboxState.Waiting)
        assertEquals(OutboxState.NeedsAttention(Attention.Failed), state(held))
        assertEquals(setOf(held), m.state.value.working)
        io.release()
        advanceUntilIdle()
        assertTrue(state(held) is OutboxState.Waiting)
        // Two retries in all, each a confirmed run and one more: nothing was retried twice, not even in vain.
        assertEquals(List(4) { "afterSend PT0S" }, scheduler.calls.toList())
        assertEquals(emptySet<String>(), m.state.value.working)
    }

    /** A retry never starts for an item another call holds: a manual Retry is ignored while the cure retries that item. */
    @Test fun aManualRetryIsIgnoredWhileTheCureHoldsTheItem() = outboxTest {
        val noAuthor = failed("Wind on the pier.", Attention.NoAuthor)
        val curing = failed("Fog over the harbour.", Attention.Failed)
        cardVm()
        var heldByTheCure = false
        scheduler.onAfterSend = {
            if (!heldByTheCure && m.isWorking(curing)) {
                heldByTheCure = true
                m.retry(curing, Attention.Failed)
            }
        }
        m.openAuthor(noAuthor)
        m.saveAuthor(checkNotNull(m.state.value.author).editId, "Ola", "ola@example.invalid")
        advanceUntilIdle()
        assertTrue("the cure held the item while it retried it", heldByTheCure)
        assertTrue(state(curing) is OutboxState.Waiting)
        assertTrue(state(noAuthor) is OutboxState.Waiting)
        assertEquals(List(4) { "afterSend PT0S" }, scheduler.calls.toList())
        assertEquals(emptySet<String>(), m.state.value.working)
    }

    /** Clearing the model starts no further retry; the one in flight answers, and every reservation ends. */
    @Test fun clearingTheModelStartsNoFurtherRetries() = outboxTest {
        val peers = List(3) { failed("Fog over the harbour $it.", hook) }
        cardVm()
        scheduler.onAfterSend = { if (scheduler.calls.size == 1) m.viewModelScope.cancel() }
        m.retry(peers.last(), hook)
        advanceUntilIdle()
        val (a, b, c) = peers
        assertTrue(state(a) is OutboxState.Waiting)
        assertEquals(OutboxState.NeedsAttention(hook), state(b))
        assertEquals(OutboxState.NeedsAttention(hook), state(c))
        assertEquals(emptySet<String>(), m.state.value.working)
    }

    /**
     * A reservation ends with its job, also when the job is cancelled before it ever started: the job ends when its
     * dispatcher next runs it, without entering its body.
     */
    @Test fun aReservationEndsWithItsJobAlsoWhenCancelledBeforeItStarts() = outboxTest {
        val first = editable("Rain over the old bridge.")
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        cardVm()
        // Dispatched but not started: the main dispatcher has not run it yet.
        m.edit(first) {}
        assertEquals(setOf(first), m.state.value.working)
        m.viewModelScope.cancel()
        runCurrent()
        assertEquals(emptySet<String>(), m.state.value.working)
        advanceUntilIdle()
        assertTrue(state(first) is OutboxState.Waiting)
    }

    /** A reservation ends with its job when the job is cancelled while it waits for io: io never runs the store's call. */
    @Test fun aReservationEndsWhenItsJobIsCancelledWhileItWaitsForIo() = outboxTest {
        val first = editable("Rain over the old bridge.")
        val io = cardVm()
        io.hold()
        m.edit(first) {}
        assertEquals(setOf(first), m.state.value.working)
        m.viewModelScope.cancel()
        io.release()
        advanceUntilIdle()
        assertEquals(emptySet<String>(), m.state.value.working)
        assertTrue(state(first) is OutboxState.Waiting)
    }

    /** An unexpected error in one item does not skip the rest of a batch, and it is not swallowed. */
    @Test fun anUnexpectedErrorDoesNotSkipTheRestAndIsNotSwallowed() {
        val error = assertThrows(IllegalStateException::class.java) {
            outboxTest {
                val peers = List(3) { failed("Fog over the harbour $it.", hook) }
                cardVm()
                scheduler.onAfterSend = { if (scheduler.calls.size == 1) throw IllegalStateException("the scheduler broke") }
                m.retry(peers.last(), hook)
                advanceUntilIdle()
                val (a, b, c) = peers
                assertEquals(OutboxState.NeedsAttention(hook), state(a))
                assertTrue(state(b) is OutboxState.Waiting)
                assertTrue(state(c) is OutboxState.Waiting)
                assertEquals(emptySet<String>(), m.state.value.working)
            }
        }
        assertEquals("the scheduler broke", error.message)
    }

    /** The author is handed on in the Save handler, at the tap: also when the model is cleared before its job ran. */
    @Test fun aSavedAuthorIsHandedOnAtTheTap() = outboxTest {
        val noAuthor = failed("Wind on the pier.", Attention.NoAuthor)
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        cardVm()
        m.openAuthor(noAuthor)
        m.saveAuthor(checkNotNull(m.state.value.author).editId, "Ola", "ola@example.invalid")
        assertEquals(listOf(Identity("Ola", "ola@example.invalid")), authorWrites)
        m.viewModelScope.cancel()
        advanceUntilIdle()
        assertEquals(listOf(Identity("Ola", "ola@example.invalid")), authorWrites)
        assertEquals(emptySet<String>(), m.state.value.working)
    }

    /**
     * The author dialog on Home: one ask at a time, keyed by its edit id; a failed save keeps it open, Cancel always
     * closes it, and a saved author closes it and retries what it cures.
     */
    @Test fun theAuthorAskOnHome() = outboxTest {
        val noAuthor = failed("Wind on the pier.", Attention.NoAuthor)
        cardVm()
        m.openAuthor(noAuthor)
        val first = checkNotNull(m.state.value.author)
        assertEquals(AuthorAsk(first.editId, saving = false, failed = false), first)
        m.openAuthor(noAuthor)
        assertEquals(first, m.state.value.author)
        // Saving, and the asking row works, until the write answers.
        val answer = CompletableDeferred<Boolean>()
        authorAnswer = { answer.await() }
        m.saveAuthor(first.editId, "Ola", "ola@example.invalid")
        advanceUntilIdle()
        assertEquals(AuthorAsk(first.editId, saving = true, failed = false), m.state.value.author)
        assertEquals(setOf(noAuthor), m.state.value.working)
        answer.complete(false)
        advanceUntilIdle()
        assertEquals(AuthorAsk(first.editId, saving = false, failed = true), m.state.value.author)
        assertEquals(OutboxState.NeedsAttention(Attention.NoAuthor), state(noAuthor))
        // A blank name or an address without an at sign is not written.
        m.saveAuthor(first.editId, " ", "ola@example.invalid")
        m.saveAuthor(first.editId, "Ola", "ola.example.invalid")
        advanceUntilIdle()
        assertEquals(1, authorWrites.size)
        m.dismissAuthor(first.editId)
        assertNull(m.state.value.author)
        m.openAuthor(noAuthor)
        val second = checkNotNull(m.state.value.author)
        assertTrue(second.editId != first.editId)
        authorAnswer = { true }
        // An answer meant for a dismissed ask changes nothing.
        m.saveAuthor(first.editId, "Ola", "ola@example.invalid")
        advanceUntilIdle()
        assertEquals(1, authorWrites.size)
        m.saveAuthor(second.editId, "Ola", "ola@example.invalid")
        advanceUntilIdle()
        assertNull(m.state.value.author)
        assertTrue(state(noAuthor) is OutboxState.Waiting)
        assertEquals(emptySet<String>(), m.state.value.working)
    }

    // Undo after Send, and the Sent mark (Task 12b).

    private val undo get() = m.state.value.undo
    private fun offer(id: String, untilMillis: Long) = UndoOffer(id, untilMillis * 1_000_000)

    /** Queued for [to] and delivered by a run, now on the wall clock: the sent history holds its path for [to]. */
    private fun delivered(text: String, to: Destination = destination): String {
        val draft = draft(text)
        val id = outbox.saveDraft(null, draft)!!
        val queued = outbox.queue(id, draft, PostFile.prepare(workedExample, draft, sentAt), sentAt, to, emptyList())
        assertTrue(queued is QueueResult.Queued)
        jump += Outbox.UNDO_WINDOW.toNanos()
        val run = outbox.beginRun()!!
        assertEquals(listOf(id), outbox.claim(run, 20, Long.MAX_VALUE).map { it.id })
        assertTrue(outbox.sent(run, id))
        outbox.endRun(run)
        return (queued as QueueResult.Queued).path
    }

    @Test fun sentMarkOnlyForTheCurrentDestination() = outboxTest {
        val here = delivered("Rain over the old bridge.")
        delivered("Fog over the harbour.", destination.copy(address = "git@git.example.org:ola/notes.git"))
        delivered("Wind on the pier.", destination.copy(branch = "drafts"))
        // The same path, sent to another branch as well: the entry for this destination marks it, the other one nothing.
        delivered("Rain over the old bridge.", destination.copy(branch = "drafts"))
        assertEquals(4, actions.sent.value.size)
        vm(Fake(files))
        runCurrent()
        assertEquals(setOf(here), m.state.value.sentPaths)
        // A site without a known branch has no destination: nothing is marked.
        m.viewModelScope.cancel()
        vm(Fake(files), destination = null)
        runCurrent()
        assertEquals(emptySet<String>(), m.state.value.sentPaths)
    }

    @Test fun lastSentMarkExpiresWithoutADiskWrite() = outboxTest {
        val hour = 3_600_000L
        val older = delivered("Rain over the old bridge.") // at 0 h on the wall clock
        advanceTimeBy(hour)
        val newer = delivered("Fog over the harbour.") // at 1 h
        val history = File(tmp.root, "outbox/sent.json")
        val written = history.readBytes()
        val entries = actions.sent.value
        vm(Fake(files))
        runCurrent()
        assertEquals(setOf(older, newer), m.state.value.sentPaths)
        changes.clear()
        advanceTimeBy(23 * hour - 1)
        runCurrent()
        assertEquals(setOf(older, newer), m.state.value.sentPaths)
        advanceTimeBy(1) // the older entry is 24 hours old
        runCurrent()
        assertEquals(setOf(newer), m.state.value.sentPaths)
        advanceTimeBy(hour - 1)
        runCurrent()
        assertEquals(setOf(newer), m.state.value.sentPaths)
        advanceTimeBy(1) // the last one too
        runCurrent()
        assertEquals(emptySet<String>(), m.state.value.sentPaths)
        // Nothing is left to wait for, and the store was neither written nor told: the marks went by time alone.
        advanceUntilIdle()
        assertEquals(25 * hour, currentTime)
        assertEquals(emptyList<Pair<String, Boolean>>(), changes.toList())
        assertTrue(written.contentEquals(history.readBytes()))
        assertSame(entries, actions.sent.value)
    }

    @Test fun twoOverlappingUndoOffers() = outboxTest {
        val first = waiting("Rain over the old bridge.") // queued at 0 s: its Undo period ends at 5 s
        vm(Fake(files))
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(offer(first, 5_000), undo)
        val second = waiting("Fog over the harbour.") // queued at 2 s: ends at 7 s
        runCurrent()
        assertEquals(offer(second, 7_000), undo)
        // The first one's period ends: the offer stays the newer one's.
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(offer(second, 7_000), undo)
        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(offer(second, 7_000), undo)
        advanceTimeBy(1)
        runCurrent()
        assertNull(undo)
        advanceUntilIdle()
        assertEquals(7_000, currentTime)
        assertNull(undo)
    }

    @Test fun rotationKeepsTheOfferDeadline() = outboxTest {
        val id = waiting("Rain over the old bridge.") // ends at 5 s
        vm(Fake(files))
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(offer(id, 5_000), undo)
        // A new model over the same store, two seconds in: the same deadline, not a fresh five seconds.
        m.viewModelScope.cancel()
        vm(Fake(files))
        runCurrent()
        assertEquals(offer(id, 5_000), undo)
        advanceTimeBy(2_999)
        runCurrent()
        assertEquals(offer(id, 5_000), undo)
        advanceTimeBy(1)
        runCurrent()
        assertNull(undo)
    }

    @Test fun processRestartHasNoOffer() = outboxTest {
        val id = waiting("Rain over the old bridge.")
        advanceTimeBy(1_000)
        // The process ends inside the Undo period: the store of the next one has no deadline for the item.
        val restarted = OutboxActions(store(), SiteStore(File(tmp.root, "site")), { cache }, scheduler) { sentAt }
        assertEquals(listOf(OutboxState.Waiting(null)), restarted.items.value.map { it.state })
        vm(Fake(files), actions = restarted)
        runCurrent()
        assertNull(undo)
        assertEquals(RowTap.Edit, row(id).tap)
    }

    @Test fun offerAbsentWhenTheDeadlineHasPassed() = outboxTest {
        val late = waiting("Rain over the old bridge.") // queued at 0 s: its period ended at 5 s
        jump += 3_000_000_000L
        val later = waiting("Fog over the harbour.") // queued at 3 s: its period ends at 8 s
        // Home shows the items at 8 s: the later period ends exactly then, the first one ended three seconds before.
        jump += Outbox.UNDO_WINDOW.toNanos()
        vm(Fake(files))
        runCurrent()
        assertNull(undo)
        assertEquals(RowTap.Edit, row(late).tap)
        assertEquals(RowTap.Edit, row(later).tap)
        advanceUntilIdle()
        assertEquals(0, currentTime)
        assertNull(undo)
    }

    /** Undo asks the store once, on the io dispatcher, and opens the same id with its answer. */
    @Test fun undoRunsOnceOffTheMainThread() = outboxTest {
        val id = waiting("Rain over the old bridge.")
        val io = TestIo(StandardTestDispatcher(testScheduler))
        vm(Fake(files), io = io)
        advanceTimeBy(1_000)
        runCurrent()
        val tapped = checkNotNull(undo)
        val opened = mutableListOf<String>()
        changes.clear()
        io.hold()
        m.undo(tapped) { opened += it }
        m.undo(tapped) { opened += it }
        assertEquals(setOf(id), m.state.value.working)
        runCurrent()
        assertTrue(state(id) is OutboxState.Waiting)
        io.release()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf(id), opened)
        assertEquals("the store's undo was called once, on io", listOf(true), undoCalls.toList())
        assertEquals(OutboxState.Unfinished, state(id))
        assertTrue(changes.isNotEmpty())
        assertTrue("the store ran on the main thread: $changes", changes.all { it.second })
        assertNull(undo)
        assertEquals(emptySet<String>(), m.state.value.working)
    }

    /** A post sent after the tapped one replaced its offer while Undo ran: the draft opens nothing. */
    @Test fun undoAnswerAfterANewerOfferOpensNothing() = outboxTest {
        val first = waiting("Rain over the old bridge.")
        val io = TestIo(StandardTestDispatcher(testScheduler))
        vm(Fake(files), io = io)
        advanceTimeBy(1_000)
        runCurrent()
        val tapped = checkNotNull(undo)
        val opened = mutableListOf<String>()
        io.hold()
        m.undo(tapped) { opened += it }
        val second = waiting("Fog over the harbour.")
        io.release()
        runCurrent()
        assertEquals(OutboxState.Unfinished, state(first))
        assertEquals(emptyList<String>(), opened)
        assertEquals(offer(second, 6_000), undo)
    }

    /** The period ended while Undo waited for the store: nothing opens, and the offer is gone at once. */
    @Test fun undoAfterThePeriodOpensNothing() = outboxTest {
        val id = waiting("Rain over the old bridge.")
        val io = TestIo(StandardTestDispatcher(testScheduler))
        vm(Fake(files), io = io)
        advanceTimeBy(4_000)
        runCurrent()
        val tapped = checkNotNull(undo)
        val opened = mutableListOf<String>()
        io.hold()
        m.undo(tapped) { opened += it }
        jump += 1_000_000_000L // the period ends while the call waits; the timer has not fired yet
        io.release()
        runCurrent()
        assertEquals(emptyList<String>(), opened)
        assertTrue(state(id) is OutboxState.Waiting)
        assertNull(undo)
        assertEquals(emptySet<String>(), m.state.value.working)
    }
    // Fix round 1: the offer and the mark at their edges.

    /** X1: mapping crossed the deadline after the clock was read for it: that reading's offer is not published. */
    @Test fun anOfferIsNeverPublishedPastItsDeadline() = outboxTest {
        waiting("Rain over the old bridge.") // its period ends at 5 s
        jump += 4_000_000_000L
        afterNextRead = { jump += 2_000_000_000L } // the projection's clock read, then two seconds of mapping
        vm(Fake(files))
        val seen = mutableListOf<UndoOffer?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { m.state.collect { seen += it.undo } }
        runCurrent()
        assertEquals(1, m.state.value.outbox.size)
        assertEquals("an offer was shown past its deadline", listOf<UndoOffer?>(null), seen.distinct())
    }

    /** X1: at the deadline the offer leaves the state at once, while the projection that follows still waits for its io. */
    @Test fun theOfferGoesAtItsDeadlineWhileTheRowsWait() = outboxTest {
        val id = waiting("Rain over the old bridge.") // its period ends at 5 s
        val io = TestIo(StandardTestDispatcher(testScheduler))
        vm(Fake(files), io = io)
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(offer(id, 5_000), undo)
        io.hold()
        m.onResume() // a projection that now waits for io, as behind a slow disk
        runCurrent()
        assertTrue(io.waiting > 0)
        advanceTimeBy(999)
        runCurrent()
        assertEquals(offer(id, 5_000), undo)
        advanceTimeBy(1)
        runCurrent()
        assertTrue("the rows' io is still held", io.waiting > 0)
        assertNull(undo)
        assertEquals(RowMenu.None, row(id).menu)
        io.release()
        runCurrent()
        assertNull(undo)
        assertEquals(RowMenu.EditDiscard, row(id).menu)
    }

    /**
     * X2: the store's order decides. Of equal deadlines the newer item is offered; an Undo of the shown one, replaced on the
     * same clock tick by a newer post while it waits, opens nothing.
     */
    @Test fun onEqualDeadlinesTheNewerItemWins() = outboxTest {
        waiting("Rain over the old bridge.")
        val second = waiting("Fog over the harbour.") // the same instant: the same deadline
        val io = TestIo(StandardTestDispatcher(testScheduler))
        vm(Fake(files), io = io)
        runCurrent()
        assertEquals(offer(second, 5_000), undo)
        val opened = mutableListOf<String>()
        io.holdNext() // the store's undo
        m.undo(checkNotNull(undo)) { opened += it }
        val third = waiting("Wind on the pier.") // still the same tick
        runCurrent()
        assertEquals(offer(third, 5_000), undo)
        io.release()
        runCurrent()
        assertEquals(OutboxState.Unfinished, state(second))
        assertEquals(emptyList<String>(), opened)
        assertEquals(emptySet<String>(), m.state.value.working)
    }

    /** X2: a newer offer shown while Undo ran keeps the answer from opening, also when that post left Waiting before it. */
    @Test fun aReplacementThatLeftBeforeTheAnswerStillCounts() = outboxTest {
        val first = waiting("Rain over the old bridge.")
        val io = TestIo(StandardTestDispatcher(testScheduler))
        vm(Fake(files), io = io)
        advanceTimeBy(1_000)
        runCurrent()
        val tapped = checkNotNull(undo)
        val opened = mutableListOf<String>()
        io.holdNext() // the store's undo
        m.undo(tapped) { opened += it }
        val second = waiting("Fog over the harbour.")
        runCurrent()
        assertEquals(offer(second, 6_000), undo)
        // The newer post is undone elsewhere before the answer: the first one is offered again.
        assertNotNull(outbox.undo(second))
        runCurrent()
        assertEquals(tapped, undo)
        io.release()
        runCurrent()
        assertEquals(OutboxState.Unfinished, state(first))
        assertEquals(emptyList<String>(), opened)
    }

    /** X4: an entry dated after the wall clock (the clock was moved back) is no mark, as the store keeps no such entry. */
    @Test fun aSentEntryFromTheFutureIsNoMark() = outboxTest {
        val hour = 3_600_000L
        delivered("Rain over the old bridge.") // at the wall clock's start
        val entries = actions.sent.value
        assertEquals(1, entries.size)
        wallMillis = { WALL - hour + testScheduler.currentTime } // then the clock is moved back an hour
        changes.clear()
        vm(Fake(files))
        runCurrent()
        assertEquals(emptySet<String>(), m.state.value.sentPaths)
        m.onResume()
        runCurrent()
        assertEquals(emptySet<String>(), m.state.value.sentPaths)
        // Nothing is waited for on its account, and the store was neither written nor told.
        advanceUntilIdle()
        assertEquals(0, currentTime)
        assertEquals(emptyList<Pair<String, Boolean>>(), changes.toList())
        assertSame(entries, actions.sent.value)
    }
    // Fix round 2.

    /**
     * The store's answer decides, not the bar: a tap inside the window that the store accepts opens the composer once,
     * under the same id, also when that answer arrives at or after the deadline (here the write takes the period's last
     * millisecond, after the store has checked the time).
     */
    @Test fun anAcceptedUndoWhoseAnswerComesAtTheDeadlineOpens() = outboxTest {
        val id = waiting("Rain over the old bridge.") // its period ends at 5 s
        val io = TestIo(StandardTestDispatcher(testScheduler))
        vm(Fake(files), io = io)
        advanceTimeBy(4_999)
        runCurrent()
        val tapped = checkNotNull(undo)
        val opened = mutableListOf<String>()
        var answeredAt = 0L
        duringWrite = { jump += 1_000_000L }
        m.undo(tapped) {
            opened += it
            answeredAt = jump + virtualNanos()
        }
        runCurrent()
        assertTrue("the answer came at or after the deadline", answeredAt - tapped.until >= 0)
        assertEquals(listOf(id), opened)
        assertEquals(listOf(true), undoCalls.toList())
        assertEquals(OutboxState.Unfinished, state(id))
        advanceUntilIdle()
        assertEquals(listOf(id), opened)
        assertNull(undo)
    }

    /**
     * V1: a tap that is already stale does nothing. A newer post is in the store and collected, but the projection that
     * would show its offer still waits for io, so the bar still shows the older offer: a tap on it neither holds the row
     * nor asks the store, and the newer offer shows once the rows arrive.
     */
    @Test fun aTapOnAnOfferAlreadyReplacedDoesNothing() = outboxTest {
        val first = waiting("Rain over the old bridge.")
        val io = TestIo(StandardTestDispatcher(testScheduler))
        vm(Fake(files), io = io)
        advanceTimeBy(1_000)
        runCurrent()
        val shown = checkNotNull(undo)
        assertEquals(first, shown.id)
        io.hold() // the rows' io is slow
        val second = waiting("Fog over the harbour.") // queued at 1 s: ends at 6 s
        runCurrent()
        assertEquals("the bar still shows the older offer", shown, undo)
        val opened = mutableListOf<String>()
        changes.clear()
        m.undo(shown) { opened += it }
        assertEquals(emptySet<String>(), m.state.value.working)
        io.release()
        runCurrent()
        assertTrue(state(first) is OutboxState.Waiting)
        assertEquals(emptyList<String>(), opened)
        assertEquals("the store was asked", emptyList<Boolean>(), undoCalls.toList())
        assertEquals(emptyList<Pair<String, Boolean>>(), changes.toList())
        assertEquals(offer(second, 6_000), undo)
    }
}

private const val WALL = 1_796_000_000_000L // the fake wall clock's start, in milliseconds
