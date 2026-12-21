package pl.rycerz.wpisnik.data

import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.CheckResult
import pl.rycerz.wpisnik.core.git.HostKeyTrust
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.SyncProgress
import pl.rycerz.wpisnik.core.git.SyncResult
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.site.Field
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.SiteProfile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** Runs [block] on another thread and returns once that thread waits for a semaphore permit, the repository's one. */
internal fun <T> ExecutorService.waitingForThePermit(block: () -> T): Future<T> {
    val thread = AtomicReference<Thread>()
    val started = CountDownLatch(1)
    val future = submit(Callable {
        thread.set(Thread.currentThread())
        started.countDown()
        block()
    })
    assertTrue(started.await(10, SECONDS))
    val deadline = System.nanoTime() + SECONDS.toNanos(10)
    while (!thread.get().waitsForASemaphore()) {
        assertFalse("finished without waiting for the repository", future.isDone)
        assertTrue("never waited for the repository", System.nanoTime() < deadline)
        Thread.sleep(5)
    }
    assertFalse(future.isDone)
    return future
}

private fun Thread.waitsForASemaphore(): Boolean =
    state == Thread.State.WAITING && LockSupport.getBlocker(this)?.javaClass?.enclosingClass == Semaphore::class.java

class SiteStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val profile = SiteProfile(
        "astro",
        listOf(Folder(
            "src/content/post", true, "yaml", listOf(Field("author", "constant", "double", "Ola")),
            "{slug}.md", false, 60, null, "language", listOf("en", "pl"), true, true,
        )),
        "src/content/post", MediaRule("public/media", "/media", "sha256-sharded"), null, "/blog/{slug}/",
    )
    private val site = Site("git@git.example.org:ola/blog.git", "main", profile, Identity("Ola", "ola@example.invalid"))
    private val record get() = File(tmp.root, "site.json")
    private val stage get() = File(tmp.root, "site.json.tmp")
    private val pool = Executors.newCachedThreadPool()
    private val auth = Auth.Password("ola", charArrayOf('x'))
    private val trust = HostKeyTrust { false }

    @After fun stopThreads() {
        pool.shutdownNow()
    }

    private open class Repository : Publisher {
        val closes = AtomicInteger()
        override fun check(): CheckResult = error("unexpected call: check")
        override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult = error("unexpected call: sync")
        override fun list(prefix: String) = emptyList<TreeEntry>()
        override fun read(path: String): ByteArray? = null
        override fun fetch(paths: List<String>): Map<String, ByteArray> = error("unexpected call: fetch")
        override fun publish(changes: List<Change>, author: Identity): PublishResult = error("unexpected call: publish")
        override fun close() {
            closes.incrementAndGet()
        }
    }

    private fun SiteStore.use(site: Site, repository: Publisher = Repository()): Publisher =
        open(site, auth, trust) { _, _, _ -> repository }

    private fun stored(): SiteStore = SiteStore(tmp.root).also { assertTrue(it.save(site)) }

    @Test fun localReadDoesNotWaitForAnOpenPublisher() {
        val store = stored()
        store.use(site).use {
            val read = pool.submit(Callable { store.readGeneration(site) { it } })
            assertEquals(store.generationDir(site), read.get(5, SECONDS))
        }
        assertThrows(SiteStore.StaleGeneration::class.java) {
            store.readGeneration(site.copy(branch = "another")) { fail() }
        }
    }

    @Test fun retirementWaitsForLocalReadThenRejectsTheOldGeneration() {
        val store = stored()
        val entered = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val read = pool.submit(Callable {
            store.readGeneration(site) { dir ->
                entered.countDown()
                leave.await(10, SECONDS)
                dir
            }
        })
        assertTrue(entered.await(5, SECONDS))
        val clearing = CountDownLatch(1)
        val clear = pool.submit(Callable { clearing.countDown(); store.clear() })
        try {
            assertTrue(clearing.await(5, SECONDS))
            assertThrows(java.util.concurrent.TimeoutException::class.java) { clear.get(200, java.util.concurrent.TimeUnit.MILLISECONDS) }
        } finally {
            leave.countDown()
        }
        assertEquals(store.generationDir(site), read.get(5, SECONDS))
        assertTrue(clear.get(5, SECONDS))
        assertThrows(SiteStore.StaleGeneration::class.java) { store.readGeneration(site) { fail() } }
    }

    @Test fun repositoryUseIsExclusive() {
        val store = stored()
        val opened = CountDownLatch(1)
        val closeNow = CountDownLatch(1)
        val secondOpened = CountDownLatch(1)
        val inner = Repository()
        val first = pool.submit(Callable {
            store.use(site, inner).use {
                opened.countDown()
                check(closeNow.await(10, SECONDS))
            }
        })
        assertTrue(opened.await(10, SECONDS))
        val second = pool.waitingForThePermit {
            store.use(site).also { secondOpened.countDown() }
        }
        assertEquals(1L, secondOpened.count)
        assertEquals(0, inner.closes.get())
        closeNow.countDown()
        assertTrue(secondOpened.await(10, SECONDS))
        first.get(10, SECONDS)
        assertEquals(1, inner.closes.get())
        second.get(10, SECONDS).close()
    }

    @Test fun closeOnAnotherThreadReleasesThePermit() {
        val store = stored()
        val a = Executors.newSingleThreadExecutor()
        val b = Executors.newSingleThreadExecutor()
        try {
            val threads = mutableListOf<Thread>()
            val publisher = a.submit(Callable { threads += Thread.currentThread(); store.use(site) }).get(10, SECONDS)
            b.submit(Callable { threads += Thread.currentThread(); publisher.close() }).get(10, SECONDS)
            assertNotSame(threads[0], threads[1])
            pool.submit(Callable { store.use(site) }).get(10, SECONDS).close()
        } finally {
            a.shutdownNow()
            b.shutdownNow()
        }
    }

    @Test fun throwingCloseReleasesThePermit() {
        val store = stored()
        val failing = object : Repository() {
            override fun close() {
                super.close()
                throw IOException("SENTINEL")
            }
        }
        val first = store.use(site, failing)
        assertThrows(IOException::class.java) { first.close() }
        val second = pool.submit(Callable { store.use(site) }).get(10, SECONDS)
        first.close() // Closing again must not free the permit the second user holds.
        assertEquals(1, failing.closes.get())
        val third = pool.waitingForThePermit { store.use(site) }
        second.close()
        third.get(10, SECONDS).close()
    }

    @Test fun failedOpenReleasesThePermit() {
        val store = stored()
        val failure = IllegalStateException("SENTINEL")
        val thrown = assertThrows(IllegalStateException::class.java) {
            store.open(site, auth, trust) { _, _, _ -> throw failure }
        }
        assertSame(failure, thrown)
        assertTrue(auth.secret.all { it == '\u0000' })
        pool.submit(Callable { store.use(site) }).get(10, SECONDS).close()
    }

    @Test fun staleGenerationOpensNothing() {
        val factoryCalls = AtomicInteger()
        fun SiteStore.attempt(site: Site) = open(site, auth, trust) { _, _, _ -> factoryCalls.incrementAndGet(); Repository() }
        val empty = SiteStore(File(tmp.root, "empty"))
        assertThrows(SiteStore.StaleGeneration::class.java) { empty.attempt(site) }
        val store = stored()
        val other = site.copy(generation = "0123456789abcdef")
        assertThrows(SiteStore.StaleGeneration::class.java) { store.attempt(other) }
        assertEquals(0, factoryCalls.get())
        assertFalse(File(tmp.root, "empty").exists())
        assertFalse(File(tmp.root, "gen").exists())
        // Nothing kept the permit.
        pool.submit(Callable { store.attempt(site) }).get(10, SECONDS).close()
        assertEquals(1, factoryCalls.get())
    }

    @Test fun anUnreadableRecordFailsTheWriteInsteadOfRetiringAGenerationInUse() {
        val failNextRead = AtomicBoolean(false)
        val store = SiteStore(tmp.root, retired = {}, readRecord = { path ->
            if (failNextRead.getAndSet(false)) throw IOException("SENTINEL") else Files.readAllBytes(path)
        })
        val a = store.newGeneration()
        val b = store.newGeneration()
        assertTrue(store.save(site.copy(generation = a.name)))
        val user = store.use(store.load()!!)
        // The first read fails, the next one would succeed: the write fails at once rather than decide from the failure.
        failNextRead.set(true)
        assertFalse(pool.submit(Callable { store.save(site.copy(generation = b.name)) }).get(10, SECONDS))
        assertEquals(a.name, store.load()!!.generation)
        assertTrue(a.isDirectory)
        user.close()
        assertTrue(a.isDirectory)
        // With a readable record the adoption goes ahead and retires A.
        assertTrue(store.save(site.copy(generation = b.name)))
        assertFalse(a.exists())
        assertTrue(b.isDirectory)
    }

    @Test fun aFailedReadInsideTheRepositoryUseFailsTheWriteWithoutWaiting() {
        val failNextRead = AtomicBoolean(false)
        val store = SiteStore(tmp.root, retired = {}, readRecord = { path ->
            if (failNextRead.getAndSet(false)) throw IOException("SENTINEL") else Files.readAllBytes(path)
        })
        assertTrue(store.save(site))
        val saved = pool.submit(Callable {
            store.use(site).use {
                // A same-generation edit by the repository's own user, whose read of the record fails.
                failNextRead.set(true)
                store.save(site.copy(resolvedBranch = "main"))
            }
        }).get(10, SECONDS)
        assertFalse(saved)
        assertEquals(site, store.load())
        pool.submit(Callable { store.use(site) }).get(10, SECONDS).close()
    }

    @Test fun generationChangeAndClearWaitForTheUser() {
        val store = SiteStore(tmp.root)
        val g1 = store.newGeneration()
        val g2 = store.newGeneration()
        val g3 = store.newGeneration()
        assertTrue(store.save(site.copy(generation = g1.name)))

        val user = store.use(store.load()!!)
        val adoption = pool.waitingForThePermit { store.update { it.copy(generation = g2.name) } }
        assertTrue(g1.isDirectory)
        assertEquals(g1.name, store.load()!!.generation)
        // A write that keeps the generation does not wait for the user.
        assertTrue(pool.submit(Callable { store.update { it.copy(resolvedBranch = "main") } }).get(10, SECONDS))
        user.close()
        assertTrue(adoption.get(10, SECONDS))
        assertEquals(site.copy(resolvedBranch = "main", generation = g2.name), store.load())
        assertFalse(g1.exists())
        assertTrue(g2.isDirectory)

        val next = store.use(store.load()!!)
        val saved = pool.waitingForThePermit { store.save(site.copy(generation = g3.name)) }
        assertTrue(g2.isDirectory)
        assertEquals(g2.name, store.load()!!.generation)
        next.close()
        assertTrue(saved.get(10, SECONDS))
        assertFalse(g2.exists())

        val last = store.use(store.load()!!)
        val cleared = pool.waitingForThePermit { store.clear() }
        assertTrue(g3.isDirectory)
        assertEquals(g3.name, store.load()!!.generation)
        last.close()
        assertTrue(cleared.get(10, SECONDS))
        assertNull(store.load())
        assertFalse(g3.exists())
    }

    @Test fun siteRoundTripsAsOneFile() {
        val configured = site.copy(branch = null, resolvedBranch = "main")
        assertTrue(SiteStore(tmp.root).save(configured))
        val store = SiteStore(tmp.root)
        assertEquals(configured, store.load())
        assertFalse(record.readText().contains("rebuiltBytes"))
        assertEquals(listOf("site.json"), tmp.root.list()!!.toList())
        assertTrue(record.readText().contains("\"sha256-sharded\""))
        assertTrue(record.readText().contains("\"generation\":\"0\""))
    }

    @Test fun rebuildRequiresGrowthSpaceAndOneDurableAttemptPerDay() {
        val store = SiteStore(tmp.root)
        val generation = store.newGeneration()
        val objects = File(generation, "repo/objects")
        val pack = File(objects, "pack/old.pack")
        assertTrue(pack.parentFile!!.mkdirs())
        fun policy() = CacheSize(threshold = 10, growth = 4, reserve = 2)
        val day = 86_400_000L
        fun claim(now: Long, previous: Long? = null, free: Long = 100) =
            policy().claim(generation, previous, now, free)

        pack.writeBytes(ByteArray(9))
        assertFalse(claim(day))
        File(objects, "loose").writeText("x")
        assertEquals(10L, policy().measure(generation))
        assertFalse(claim(day, free = 11))
        assertFalse(claim(day, previous = 7))
        assertTrue(claim(day, previous = 6, free = 12))
        assertFalse(claim(day - 1))
        assertFalse(claim(2 * day - 1))
        assertTrue(claim(2 * day))

        val original = site.copy(generation = generation.name, rebuiltBytes = 10)
        assertTrue(store.save(original))
        assertEquals(original, SiteStore(tmp.root).load())
        val replacement = store.newGeneration()
        assertTrue(store.update { it.copy(generation = replacement.name) })
        assertNull(store.load()!!.rebuiltBytes)
    }

    @Test fun missingOrBrokenFileLoadsAsNoSite() {
        val store = SiteStore(tmp.root)
        stage.writeText(Json.encodeToString(site))
        assertNull(store.load())
        assertTrue(store.save(site))
        record.writeText("{not json")
        assertNull(store.load())
    }

    @Test fun malformedSiteTextCannotRetireTheStoredGeneration() {
        val store = SiteStore(tmp.root)
        val active = store.newGeneration()
        val pending = store.newGeneration()
        val original = site.copy(generation = active.name)
        assertTrue(store.save(original))
        val bytes = record.readBytes()
        val next = site.copy(generation = pending.name)
        for (invalid in listOf(
            next.copy(branch = "broken\uD800branch"),
            next.copy(author = Identity("broken\uDC00", "ola@example.invalid")),
        )) {
            assertFalse(store.save(invalid))
            assertArrayEquals(bytes, record.readBytes())
            assertEquals(original, SiteStore(tmp.root).load())
            assertTrue(active.isDirectory && pending.isDirectory)
        }
        val valid = next.copy(branch = "piszę-\uD83C\uDF31")
        assertTrue(store.save(valid))
        assertEquals(valid, SiteStore(tmp.root).load())
        assertFalse(active.exists())
        assertTrue(pending.isDirectory)
    }

    @Test fun interruptedOrFailedSaveKeepsTheOldSite() {
        assertTrue(SiteStore(tmp.root).save(site))
        stage.writeText("{\"address\":")
        assertEquals(site, SiteStore(tmp.root).load())
        // A nonempty stage directory deterministically prevents atomicWrite even as root.
        assertTrue(stage.delete())
        assertTrue(stage.mkdir())
        File(stage, "blocker").writeText("x")
        assertFalse(SiteStore(tmp.root).save(site.copy(branch = "preview")))
        assertEquals(site, SiteStore(tmp.root).load())
    }

    @Test fun addressWithASecretIsNeverStored() {
        assertFalse(SiteStore(tmp.root).save(site.copy(address = "https://SENTINEL@git.example.org/ola/blog.git")))
        assertFalse(record.exists())
        assertFalse(stage.exists())
    }

    @Test fun unknownKeysFromANewerVersionAreIgnored() {
        assertTrue(SiteStore(tmp.root).save(site))
        record.writeText(record.readText().replaceFirst("{", "{\"future\":1,"))
        assertEquals(site, SiteStore(tmp.root).load())
    }

    @Test fun generationsSurviveInterruptionAtEveryStep() {
        val store = SiteStore(tmp.root)
        val g1 = store.newGeneration()
        assertTrue(File(g1, "repo").mkdirs())
        assertTrue(store.save(site.copy(generation = g1.name)))
        val g2 = store.newGeneration()
        assertTrue(File(g2, "repo").mkdirs())
        // Restart before adoption was written.
        SiteStore(tmp.root).sweep()
        assertFalse(g2.exists())
        assertTrue(g1.isDirectory)
        assertEquals(g1.name, SiteStore(tmp.root).load()!!.generation)

        // Restart after adoption was written, before the old generation was removed.
        val g3 = store.newGeneration()
        assertTrue(atomicWrite(record, Json.encodeToString(site.copy(generation = g3.name)).toByteArray()))
        SiteStore(tmp.root).sweep()
        assertFalse(g1.exists())
        assertTrue(g3.isDirectory)

        val g4 = store.newGeneration()
        assertTrue(SiteStore(tmp.root).save(site.copy(generation = g4.name)))
        assertFalse(g3.exists())
        assertEquals(listOf(g4.name), File(tmp.root, "gen").list()!!.toList())
        record.writeText("{")
        val g5 = store.newGeneration()
        SiteStore(tmp.root).sweep()
        assertTrue(g4.isDirectory)
        assertTrue(g5.isDirectory)
    }

    @Test fun allocationRequiresARealGenerationRoot() {
        val store = SiteStore(tmp.root)
        val other = tmp.newFolder("unused")
        val root = File(tmp.root, "gen").toPath()
        Files.createSymbolicLink(root, other.toPath())
        assertThrows(IOException::class.java) { store.newGeneration() }
        assertTrue(Files.isSymbolicLink(root))
        assertTrue(other.list()!!.isEmpty())
        Files.delete(root)
        val generation = store.newGeneration()
        assertTrue(generation.isDirectory)
        assertEquals(root, generation.parentFile.toPath())
    }

    @Test fun failedAdoptionKeepsBothGenerations() {
        val store = SiteStore(tmp.root)
        val g1 = store.newGeneration()
        assertTrue(store.save(site.copy(generation = g1.name)))
        val g2 = store.newGeneration()
        assertTrue(stage.mkdir())
        File(stage, "blocker").writeText("x")
        assertFalse(store.save(site.copy(generation = g2.name)))
        assertEquals(g1.name, store.load()!!.generation)
        assertTrue(g1.isDirectory)
        assertTrue(g2.isDirectory)
    }

    @Test fun writersAreSerialized() {
        val store = SiteStore(tmp.root)
        assertTrue(store.save(site.copy(author = Identity("0", "e@example.invalid"))))
        val pool = Executors.newFixedThreadPool(8)
        try {
            (1..40).map {
                pool.submit(Callable {
                    store.update { current ->
                        val author = current.author!!
                        current.copy(author = author.copy(name = (author.name.toInt() + 1).toString()))
                    }
                })
            }.forEach { assertTrue(it.get(10, SECONDS)) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals("40", SiteStore(tmp.root).load()!!.author!!.name)
        assertFalse(SiteStore(tmp.newFolder()).update {
            fail("missing site passed to update")
            it
        })
        assertFalse(store.update { null })
        assertEquals("40", store.load()!!.author!!.name)
    }

    @Test fun createAdoptsOnlyWhereNoRecordExists() {
        val store = SiteStore(tmp.root)
        val g1 = store.newGeneration()
        val g2 = store.newGeneration()
        val first = site.copy(generation = g1.name)
        val second = site.copy(address = "git@git.example.org:ola/other.git", generation = g2.name)
        assertTrue(store.create(first))
        assertFalse(SiteStore(tmp.root).create(second))
        assertEquals(first, store.load())
        assertTrue(g1.isDirectory)
        assertTrue(g2.isDirectory)
        record.writeText("{")
        assertFalse(store.create(second))
        assertEquals("{", record.readText())
        assertTrue(g1.isDirectory)
    }

    @Test fun competingCreatesOnlyAdoptOneSite() {
        val store = SiteStore(tmp.root)
        val candidates = (1..8).map { site.copy(generation = store.newGeneration().name) }
        val pool = Executors.newFixedThreadPool(candidates.size)
        val ready = CountDownLatch(candidates.size)
        val start = CountDownLatch(1)
        try {
            val attempts = candidates.map { candidate ->
                pool.submit(Callable {
                    ready.countDown()
                    check(start.await(10, SECONDS))
                    store.create(candidate)
                })
            }
            assertTrue(ready.await(10, SECONDS))
            start.countDown()
            val adopted = candidates.zip(attempts).filter { (_, result) -> result.get(10, SECONDS) }.map { it.first }
            assertEquals(listOf(store.load()), adopted)
            assertTrue(candidates.all { store.generationDir(it).isDirectory })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun invalidGenerationIdsAreRefusedOnSaveAndLoad() {
        val dir = File(tmp.root, "site")
        val store = SiteStore(dir)
        val outside = tmp.newFolder("outside").also { File(it, "keep").writeText("x") }
        for (id in listOf("../outside", "..", ".", "", "a/b", "0123456789ABCDEF", "0123456789abcde", "0123456789abcdef0")) {
            assertFalse(id, store.save(site.copy(generation = id)))
            assertThrows(IllegalArgumentException::class.java) { store.generationDir(site.copy(generation = id)) }
        }
        val storedRecord = File(dir, "site.json")
        assertFalse(storedRecord.exists())
        val gen = store.newGeneration()
        assertTrue(gen.name.matches(Regex("[0-9a-f]{16}")))
        assertTrue(store.save(site.copy(generation = gen.name)))
        storedRecord.writeText(storedRecord.readText().replace(gen.name, "../../outside"))
        assertNull(SiteStore(dir).load())
        SiteStore(dir).sweep()
        assertTrue(File(outside, "keep").isFile)
        assertTrue(gen.isDirectory)
    }

    @Test fun failedReadIsNotTreatedAsAnAbsentRecord() {
        val store = SiteStore(tmp.root)
        val gen = store.newGeneration()
        assertTrue(record.mkdir()) // read fails even for privileged test users
        assertNull(store.load())
        assertFalse(store.create(site))
        store.sweep()
        assertTrue(gen.isDirectory)
        assertTrue(record.isDirectory)
    }

    @Test fun inaccessibleRecordDoesNotPermitAdoptionOrSweep() {
        val store = SiteStore(tmp.root)
        val gen = store.newGeneration()
        assertTrue(store.save(site.copy(generation = gen.name)))
        assertTrue(record.setReadable(false))
        try {
            assumeTrue(!record.canRead())
            assertNull(store.load())
            assertFalse(store.create(site))
            store.sweep()
            assertTrue(gen.isDirectory)
        } finally {
            assertTrue(record.setReadable(true))
        }
        assertEquals(gen.name, store.load()!!.generation)
    }

    @Test fun cleanupNeverFollowsGenerationLinksOrLinksInsideGenerations() {
        val dir = File(tmp.root, SITE_DIR)
        val outside = tmp.newFolder("outside")
        val keep = File(outside, "keep").also { it.writeText("untouched") }
        val store = SiteStore(dir)
        val current = store.newGeneration()
        val old = store.newGeneration()
        val nestedLink = File(old, "repo/objects/link")
        assertTrue(nestedLink.parentFile!!.mkdirs())
        Files.createSymbolicLink(nestedLink.toPath(), outside.toPath())
        assertThrows(IOException::class.java) { CacheSize().measure(old) }
        assertTrue(store.save(site.copy(generation = old.name)))
        assertTrue(store.save(site.copy(generation = current.name)))
        assertFalse(old.exists())
        assertTrue(current.isDirectory)
        assertEquals("untouched", keep.readText())

        assertTrue(store.update { it.copy(resolvedBranch = "main") })
        assertTrue(current.isDirectory)

        // Recreate the retired path as an orphan link, not as a directory.
        Files.createSymbolicLink(old.toPath(), outside.toPath())
        SiteStore(dir).sweep()
        assertFalse(Files.exists(old.toPath(), NOFOLLOW_LINKS))
        assertTrue(current.isDirectory)
        assertEquals("untouched", keep.readText())
    }

    @Test fun sweepWithoutRecordRemovesOrphansAndClearIsIdempotent() {
        val store = SiteStore(tmp.root)
        val orphan = store.newGeneration()
        store.sweep()
        assertFalse(orphan.exists())
        val gen = store.newGeneration()
        assertTrue(store.save(site.copy(generation = gen.name)))
        assertTrue(store.clear())
        assertNull(SiteStore(tmp.root).load())
        assertFalse(gen.exists())
        assertTrue(store.clear())
    }
}
