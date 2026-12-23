package pl.rycerz.wpisnik.core.git

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.apache.sshd.common.NamedResource
import org.apache.sshd.common.config.keys.loader.openssh.OpenSSHKeyPairResourceParser
import org.eclipse.jgit.errors.MissingObjectException
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.PacketLineIn
import org.eclipse.jgit.transport.RemoteSession
import org.eclipse.jgit.transport.SshSessionFactory
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.transport.http.HttpConnection
import org.eclipse.jgit.transport.http.JDKHttpConnection
import org.eclipse.jgit.util.FS
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLStreamHandler
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipException
import kotlin.concurrent.thread

@RunWith(Parameterized::class)
class JGitPublisherReadTest(transport: String) : JGitPublisherTestBase(transport) {
    companion object { @JvmStatic @Parameterized.Parameters(name = "{0}") fun transports() = listOf("http", "ssh") }
    private fun packs(dir: File) = File(dir, "objects/pack").listFiles()?.size ?: 0
    private fun objectFiles(dir: File) = File(dir, "objects").walk().count { it.isFile }
    private fun packBytes(dir: File) = File(dir, "objects/pack").listFiles { f -> f.name.endsWith(".pack") }!!.sumOf { it.length() }
    private fun serve(handler: (HttpExchange) -> Unit) = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { x -> handler(x); x.close() }; start() }
    private fun authed(x: HttpExchange) = (x.requestHeaders.getFirst("Authorization") != null).also {   // false: answered 401 offering Negotiate and Basic
        if (!it) { x.responseHeaders.add("WWW-Authenticate", "Negotiate"); x.responseHeaders.add("WWW-Authenticate", "Basic realm=\"git\""); x.sendResponseHeaders(401, -1) } }

    /** For a rule that no transport changes: the HTTP run is enough. */
    private fun once() = assumeTrue(transport == "http")

    @Test fun syncFetchesDepthOneWithoutLargeBlobs() {
        val dir = tmp.newFolder()
        Publishers.open(dir, remote(), trustAll).use { p ->
            val seen = mutableListOf<Long>(); val mark = server.responseBytes
            val callingThread = Thread.currentThread()
            val reportThreads = mutableListOf<Thread>()
            val r = p.sync { seen += it.receivedBytes; reportThreads += Thread.currentThread() }
            assertSame(callingThread, reportThreads.first()); assertSame(callingThread, reportThreads.last())
            assertEquals(SyncResult(site.tip, filtered = true), r)
            assertEquals(listOf(site.tip), File(dir, "shallow").readLines())
            assertEquals(0L, seen.first()); assertTrue(seen.zipWithNext().all { (a, b) -> a <= b })       // Contract addition 14
            assertEquals(server.responseBytes - mark, seen.last()); assertTrue("${seen.last()}", seen.last() >= packBytes(dir))   // the fixture's bodies, all consumed (its 401s have none), the whole pack included
            repo(dir).use { db ->
                assertEquals(listOf("refs/remotes/origin/main"), db.refDatabase.refs.map { it.name })   // one branch, no tags
                site.images.forEach { assertFalse(it.path, db.objectDatabase.has(ObjectId.fromString(it.blobId))) }
                site.posts.forEach { assertTrue(it.path, db.objectDatabase.has(ObjectId.fromString(it.blobId))) }
                assertTrue(db.objectDatabase.has(ObjectId.fromString(site.belowLimit.blobId)))     // the threshold is size, not suffix
                assertFalse(db.objectDatabase.has(ObjectId.fromString(site.atLimit.blobId)))
                assertEquals(0, db.config.getInt("gc", "auto", -1))
                assertEquals(0, db.config.getInt("gc", "autopacklimit", -1))
                assertFalse(db.config.getBoolean("gc", "autodetach", true))
                assertFalse(db.config.getBoolean("fetch", "autogc", true))
                assertEquals(remote().url, db.config.getString("remote", "origin", "url"))
            }
            if (transport == "http") assertTrue(server.uploadPackBodies.any { "filter blob:limit=102400" in it })
            val again = mutableListOf<Long>(); val mark2 = server.responseBytes
            assertEquals(r, p.sync { again += it.receivedBytes })                                        // no change; depth 1 still asks for the known tip (FetchProcess)
            assertEquals(0L, again.first()); assertTrue(again.zipWithNext().all { (a, b) -> a <= b })
            assertEquals(server.responseBytes - mark2, again.last())                                     // counted afresh, a duplicate pack included
        }
    }

    @Test fun filteredFetchAndCheckRejectALockedTrackingRef() { once(); assertLockedFetchRejected(allowFullTip = false) }

    @Test fun fullTipFallbackRejectsALockedTrackingRefWithoutSavingConsent() { once(); assertLockedFetchRejected(allowFullTip = true) }

    private fun assertLockedFetchRejected(allowFullTip: Boolean) {
        val dir = tmp.newFolder()
        val dest = "refs/remotes/origin/main"
        Publishers.open(dir, remote().copy(branch = "main"), trustAll).use { p ->
            assertEquals(site.tip, p.sync().tip)
            val next = server.commitDirect("site", site.posts.first().path, "updated post\n".toByteArray())
            if (allowFullTip) server.git("site", "config", "uploadpack.allowFilter", "false")
            val lock = File(dir, "$dest.lock")
            assertTrue(lock.createNewFile())
            val before = File(dir, "config").readBytes()
            try {
                val e = assertThrows(GitError.Unexpected::class.java) { p.sync(allowFullTip) }
                assertEquals("fetch tracking ref update failed: LOCK_FAILURE", e.cause?.message)
                if (!allowFullTip) assertThrows(GitError.Unexpected::class.java) { p.check() }
                repo(dir).use { assertEquals(site.tip, it.exactRef(dest).objectId.name()) }
                assertArrayEquals(before, File(dir, "config").readBytes())
                assertTrue(dir.list()!!.none { it.startsWith("full-tip-") })
            } finally {
                assertTrue(lock.delete())
            }
            val expected = SyncResult(next, filtered = !allowFullTip)
            assertEquals(expected, p.sync(allowFullTip))
            assertEquals(expected, p.sync(allowFullTip)) // NO_CHANGE is still success with depth 1.
            repo(dir).use { assertEquals(allowFullTip, it.config.getBoolean("wpisnik", "allowFullTip", false)) }
        }
    }

    @Test fun fullTipFallbackCompletesAnUnchangedFilteredTip() { once(); assertFullTipAfterFilterLoss(advance = false) }

    @Test fun fullTipFallbackCompletesAMovedTipWithPreviouslyFilteredImages() { once(); assertFullTipAfterFilterLoss(advance = true) }

    private fun assertFullTipAfterFilterLoss(advance: Boolean) {
        val dir = tmp.newFolder()
        val partial = SiteRepoBuilder.build(server.root, "filter-loss", withSubmodule = true)
        val spec = remote("filter-loss").copy(branch = "main")
        val history = ObjectId.fromString(server.git("filter-loss", "rev-parse", "main^"))
        Publishers.open(dir, spec, trustAll).use { p ->
            assertEquals(SyncResult(partial.tip, filtered = true), p.sync())
            partial.images.forEach { assertThrows(GitError.NotLocal::class.java) { p.read(it.path) } }
        }
        val post = partial.posts.first().path
        val edited = "updated after filtering\n".toByteArray()
        val tip = if (advance) server.commitDirect("filter-loss", post, edited) else partial.tip
        for (setting in listOf("allowFilter", "allowTipSHA1InWant", "allowReachableSHA1InWant", "allowAnySHA1InWant")) {
            server.git("filter-loss", "config", "uploadpack.$setting", "false")
        }
        val start: Int
        Publishers.open(dir, spec, trustAll).use { p ->
            assertThrows(GitError.NoFilter::class.java) { p.sync() }
            partial.images.forEach { assertThrows(GitError.NotLocal::class.java) { p.read(it.path) } }
            val bytes = server.responseBytes
            start = server.uploadPackBodies.size
            val progress = mutableListOf<Long>()
            assertEquals(SyncResult(tip, filtered = false), p.sync(allowFullTip = true) { progress += it.receivedBytes })
            assertEquals(0L, progress.first())
            assertTrue(progress.zipWithNext().all { (a, b) -> a <= b })
            assertEquals(server.responseBytes - bytes, progress.last())
        }
        assertTrue(dir.list()!!.none { it.startsWith("full-tip-") })
        repo(dir).use { db ->
            assertEquals(listOf("refs/remotes/origin/main"), db.refDatabase.refs.map { it.name })
            assertTrue(db.config.getBoolean("wpisnik", "allowFullTip", false))
            assertFalse(db.objectDatabase.has(history))
            assertFalse(db.objectDatabase.has(ObjectId.fromString(checkNotNull(partial.gitlink))))
            assertTrue(tip in File(dir, "shallow").readLines())
            RevWalk(db).use { assertEquals(0, it.parseCommit(ObjectId.fromString(tip)).parentCount) }
        }
        server.close()
        Publishers.open(dir, spec, trustAll).use { p ->
            partial.images.forEach { assertArrayEquals(it.path, it.content, p.read(it.path)) }
            assertArrayEquals(partial.atLimit.content, p.read(partial.atLimit.path))
            assertArrayEquals(if (advance) edited else partial.posts.first().content, p.read(post))
            assertEquals(partial.gitlink, p.list(SiteRepoBuilder.GITLINK_PATH).single().blobId)
            assertNull(p.read(SiteRepoBuilder.GITLINK_PATH))
        }
        if (transport == "http") {
            val fetch = server.uploadPackBodies.drop(start).filter { "command=fetch" in it }
            assertEquals(fetch.toString(), 1, fetch.size)
            val packets = PacketLineIn(fetch.single().byteInputStream())
            val lines = generateSequence { packets.readString().takeUnless(PacketLineIn::isEnd) }.toList()
            assertEquals(lines.toString(), listOf("deepen 1"), lines.filter { it.startsWith("deepen ") })
            assertEquals(lines.toString(), listOf("want $tip"), lines.filter { it.startsWith("want ") })
            assertTrue(lines.toString(), lines.none { it.startsWith("have ") || it.startsWith("filter ") })
        }
    }

    @Test fun fullTipFallbackRetriesAfterShallowMetadataLock() {
        once()
        val dir = tmp.newFolder()
        Publishers.open(dir, remote(), trustAll).use { publisher ->
            val old = publisher.sync().tip
            val next = server.commitDirect("site", site.posts.first().path, "edited post".toByteArray())
            server.git("site", "config", "uploadpack.allowFilter", "false")
            val shallow = File(dir, "shallow")
            val before = shallow.readBytes()
            val lock = File(dir, "shallow.lock")
            assertTrue(lock.createNewFile())
            try {
                assertThrows(GitError.Unexpected::class.java) { publisher.sync(allowFullTip = true) }
                assertArrayEquals(before, shallow.readBytes())
                repo(dir).use { db ->
                    assertEquals(old, db.exactRef("refs/remotes/origin/main").objectId.name())
                    assertFalse(db.config.getBoolean("wpisnik", "allowFullTip", false))
                }
            } finally {
                assertTrue(lock.delete())
            }
            assertEquals(SyncResult(next, filtered = false), publisher.sync(allowFullTip = true))
            assertTrue(next in shallow.readLines())
            repo(dir).use { db ->
                RevWalk(db).use { assertEquals(0, it.parseCommit(ObjectId.fromString(next)).parentCount) }
                assertTrue(db.config.getBoolean("wpisnik", "allowFullTip", false))
            }
            assertArrayEquals(site.images.first().content, publisher.read(site.images.first().path))
        }
    }

    @Test fun completeCacheKeepsItsDepthBoundaryWhenFullSyncCannotInstallTheNextTip() {
        once()
        val dir = tmp.newFolder()
        val post = site.posts.first()
        server.git("site", "config", "uploadpack.allowFilter", "false")
        val edited = "new tip".toByteArray()
        val next: String
        Publishers.open(dir, remote(), trustAll).use { publisher ->
            assertEquals(SyncResult(site.tip, false), publisher.sync(allowFullTip = true))
            server.commitDirect("site", post.path, "intermediate".toByteArray())
            next = server.commitDirect("site", post.path, edited)
            val shallow = File(dir, "shallow")
            val before = shallow.readBytes()
            val lock = File(dir, "shallow.lock")
            assertTrue(lock.createNewFile())
            try {
                assertThrows(GitError.Unexpected::class.java) { publisher.sync(allowFullTip = true) }
                assertArrayEquals(before, shallow.readBytes())
                repo(dir).use { db ->
                    // Pack negotiation and receipt use private metadata even when the live file is locked.
                    assertTrue(db.objectDatabase.has(ObjectId.fromString(next)))
                    assertEquals(site.tip, db.exactRef("refs/remotes/origin/main").objectId.name())
                    assertEquals(setOf(ObjectId.fromString(site.tip)), db.objectDatabase.shallowCommits)
                    RevWalk(db).use { walk -> assertEquals(0, walk.parseCommit(ObjectId.fromString(site.tip)).parentCount) }
                }
            } finally {
                assertTrue(lock.delete())
            }
        }
        Publishers.open(dir, remote(), trustAll).use { publisher ->
            assertArrayEquals(post.content, publisher.read(post.path))
            assertEquals(SyncResult(next, false), publisher.sync(allowFullTip = true))
        }
        repo(dir).use { db ->
            assertEquals(next, db.exactRef("refs/remotes/origin/main").objectId.name())
            assertTrue(db.objectDatabase.shallowCommits.containsAll(listOf(site.tip, next).map(ObjectId::fromString)))
        }
    }

    @Test fun failedShallowReplacementPreservesTheReopenedCache() {
        once()
        val dir = tmp.newFolder()
        val post = site.posts.first()
        Publishers.open(dir, remote(), trustAll).use { it.sync() }
        val shallow = File(dir, "shallow")
        val before = shallow.readBytes()
        val next = server.commitDirect("site", post.path, "replacement".toByteArray())
        server.git("site", "config", "uploadpack.allowFilter", "false")
        val attempts = AtomicInteger()
        JGitPublisher(dir, remote(), trustAll) { staged, destination ->
            attempts.incrementAndGet()
            assertEquals(shallow.toPath(), destination)
            assertEquals(destination.parent, staged.parent)
            assertNotEquals(File(dir, "shallow.lock").toPath(), staged)
            assertTrue(File(dir, "shallow.lock").isFile)
            assertArrayEquals(before, shallow.readBytes())
            assertEquals(setOf(site.tip, next), Files.readAllLines(staged).toSet())
            throw AtomicMoveNotSupportedException(staged.toString(), destination.toString(), "fixture refusal")
        }.use { publisher ->
            val failure = assertThrows(GitError.Unexpected::class.java) { publisher.sync(allowFullTip = true) }
            assertTrue(failure.causeChain().any { it is AtomicMoveNotSupportedException })
        }
        assertEquals(1, attempts.get())
        assertArrayEquals(before, shallow.readBytes())
        assertFalse(File(dir, "shallow.lock").exists())
        assertTrue(dir.list()!!.none { it.startsWith("shallow-") || it.startsWith("full-tip-") })
        repo(dir).use { db ->
            assertEquals(site.tip, db.exactRef("refs/remotes/origin/main").objectId.name())
            assertEquals(setOf(ObjectId.fromString(site.tip)), db.objectDatabase.shallowCommits)
            assertFalse(db.config.getBoolean("wpisnik", "allowFullTip", false))
        }
        Publishers.open(dir, remote(), trustAll).use { publisher ->
            assertArrayEquals(post.content, publisher.read(post.path))
            assertEquals(SyncResult(next, filtered = false), publisher.sync(allowFullTip = true))
            assertArrayEquals("replacement".toByteArray(), publisher.read(post.path))
        }
        assertEquals(setOf(site.tip, next), shallow.readLines().toSet())
    }

    @Test fun listAndReadWorkWithoutWorkingTree() {
        once()
        val dir = tmp.newFolder()
        Publishers.open(dir, remote(), trustAll).use { p ->
            assertEquals(emptyList<TreeEntry>(), p.list())
            p.sync()
            val posts = p.list("src/content/post/")
            assertEquals(site.posts.map { it.path }.sorted(), posts.map { it.path }.sorted())
            posts.forEach { assertEquals(0x81A4, it.mode) }                                  // 0o100644
            assertEquals(site.posts[0].blobId, posts.first { it.path == site.posts[0].path }.blobId)
            assertArrayEquals(site.posts[0].content, p.read(site.posts[0].path))
            assertNull(p.read("src/content/post/missing.md"))
            assertNull(p.read(site.posts[0].path + "/")); assertNull(p.read(""))
            assertEquals(site.images[0].path, assertThrows(GitError.NotLocal::class.java) { p.read(site.images[0].path) }.path)
            // Contract addition 19: a legacy-encoded name (0xE9) that decodes like its UTF-8 sibling is left out, never shown under the sibling's name
            fun blob(s: String) = GitProcess.run(site.dir, "hash-object", "-w", "--stdin", stdin = s.toByteArray()).decodeToString().trim()
            val names = GitProcess.run(site.dir, "ls-tree", "main") + "100644 blob ${blob("utf8\n")}\té.md\n".toByteArray() +
                "100644 blob ${blob("legacy\n")}\t".toByteArray() + byteArrayOf(0xE9.toByte()) + ".md\n".toByteArray()
            val tree = GitProcess.run(site.dir, "mktree", stdin = names).decodeToString().trim()
            server.git("site", "update-ref", "refs/heads/main", server.git("site", "commit-tree", tree, "-p", "main", "-m", "names"))
            p.sync()
            assertEquals(listOf(blob("utf8\n")), p.list().filter { it.path == "é.md" }.map { it.blobId })
            assertArrayEquals("utf8\n".toByteArray(), p.read("é.md"))
            assertFalse(File(dir, "src").exists())
        }
    }

    @Test fun checkReportsBranchesPushAndFilter() {
        val dir = tmp.newFolder()
        Publishers.open(dir, remote(), trustAll).use { p ->
            val before = server.git("site", "for-each-ref"); val reflog = server.reflogCount("site")
            assertEquals(CheckResult("main", listOf("main", "preview"), canPush = true, filterSupported = true), p.check())
            assertEquals(before, server.git("site", "for-each-ref")); assertEquals(reflog, server.reflogCount("site"))
            assertEquals(SiteRepoBuilder.POSTS, p.list("src/content/post/").size)            // check left it synced
        }
        Publishers.open(dir, remote(), trustAll).use { assertEquals(listOf("main", "preview"), it.check().branches) }   // reopened directory
        Publishers.open(tmp.newFolder(), remote().copy(branch = "preview"), trustAll).use {   // protocol v2 narrows a branch fetch's ls-refs
            assertEquals(CheckResult("main", listOf("main", "preview"), canPush = true, filterSupported = true), it.check())
        }
    }

    @Test fun readOnlyAccessCannotPush() {
        val ro = SshKeys.generateEd25519("ro"); server.authorize(ro.publicLine, readOnly = true)
        val r = remote(user = GitTestServer.READER, password = GitTestServer.READER_PASSWORD, sshKey = ro.privateKey)
        val before = server.git("site", "for-each-ref"); val reflog = server.reflogCount("site")
        Publishers.open(tmp.newFolder(), r, trustAll).use { assertEquals(CheckResult("main", listOf("main", "preview"), canPush = false, filterSupported = true), it.check()) }
        assertEquals(before, server.git("site", "for-each-ref")); assertEquals(reflog, server.reflogCount("site"))
    }

    @Test fun brokenOrHungUpReceiveServiceIsAnErrorNotReadOnly() {
        val before = server.git("site", "for-each-ref"); val reflog = server.reflogCount("site")
        for (fault in GitTestServer.ReceiveFault.values()) {                                    // disconnect, garbage, "Permission denied", ERR, truncation, no record, bad sentinel or name, misplaced denial text, non-smart
            server.receiveFault = fault
            Publishers.open(tmp.newFolder(), remote(), trustAll).use { p ->
                val e = assertThrows(fault.name, GitError::class.java) { p.check() }             // undetermined: neither canPush answer
                if (transport == "http" && fault == GitTestServer.ReceiveFault.NOT_SMART) assertTrue(e.toString(), e is GitError.NoSuchRepository)   // as on the upload side, Contract addition 11
                assertEquals(fault.name, site.tip, p.sync().tip)                                 // upload-pack still works
            }
        }
        assertEquals(before, server.git("site", "for-each-ref")); assertEquals(reflog, server.reflogCount("site"))
    }

    // Review 3 finding 7: an empty repository's advertisement (capabilities^{}) is a complete advertisement
    @Test fun receivePackProbeAcceptsTheEmptyRepositoryForm() {
        assumeTrue(transport == "ssh")
        GitProcess.run(server.root, "init", "--bare", "-b", "main", "empty.git")
        val home = tmp.newFolder("probe-home").also { File(it, ".ssh").mkdir() }
        val kp = OpenSSHKeyPairResourceParser.INSTANCE.loadKeyPairs(null, NamedResource.ofName("k"), null, key.privateKey.inputStream()).single()
        sshFactory(home, kp, TrustingKeyDatabase(trustAll)).use { f ->
            assertEquals(ReceiveProbe.Advertised, probeReceivePack(f, URIish(server.sshUrl("empty")), FS.DETECTED, 30))
        }
        assertEquals("", server.git("empty", "for-each-ref"))
    }

    @Test fun sshProbePropagatesReadFailureAndDoesNotSendAFlush() {
        assumeTrue(transport == "ssh")
        val readTimeout = SocketTimeoutException("fixture read timeout")
        var disconnected = false
        var destroyed = false
        val session = object : RemoteSession {
            override fun disconnect() { disconnected = true }
            override fun exec(commandName: String, timeout: Int): Process = object : Process() {
                override fun getInputStream() = failingStream("00", readTimeout)
                override fun getOutputStream() = error("a failed read must not send a flush")
                override fun getErrorStream() = byteArrayOf().inputStream()
                override fun waitFor() = 0
                override fun waitFor(timeout: Long, unit: TimeUnit) = true
                override fun exitValue() = 0
                override fun destroy() { destroyed = true }
            }
        }
        val failure = assertThrows(SocketTimeoutException::class.java) {
            probeReceivePack(sshStub { session }, URIish(server.sshUrl("site")), FS.DETECTED, 5)
        }
        assertSame(readTimeout, failure)
        assertSame(readTimeout, (failure.toGitError(null, null) as GitError.NoConnection).cause)
        assertTrue(disconnected)
        assertTrue(destroyed)
    }

    @Test fun sshProbeDeadlineReturnsBeforeLateAcquisitionAndReleasesItsSession() {
        assumeTrue(transport == "ssh")
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val execs = AtomicInteger()
        val session = object : RemoteSession {
            override fun disconnect() { disconnected.countDown() }
            override fun exec(commandName: String, timeout: Int): Process {
                execs.incrementAndGet()
                error("a session acquired after the deadline must not be used")
            }
        }
        val factory = sshStub {
            entered.countDown()
            try {
                check(resume.await(10, SECONDS))
            } catch (_: InterruptedException) {
                cancelled.countDown()
                check(resume.await(10, SECONDS)) // Simulate acquisition finishing after cancellation.
            }
            session
        }
        val result = FutureTask { probeReceivePack(factory, URIish(server.sshUrl("site")), FS.DETECTED, 1) }
        thread(isDaemon = true) { result.run() }
        try {
            assertTrue(entered.await(5, SECONDS))
            assertEquals("timeout", (result.get(5, SECONDS) as ReceiveProbe.Ended).reason)
            assertTrue(cancelled.await(5, SECONDS))
            assertEquals(1L, disconnected.count)
        } finally {
            resume.countDown()
        }
        assertTrue(disconnected.await(5, SECONDS))
        assertEquals(0, execs.get())
    }

    private fun sshStub(connect: () -> RemoteSession) = object : SshSessionFactory() {
        override fun getSession(uri: URIish, credentialsProvider: CredentialsProvider?, fs: FS, tms: Int) = connect()
        override fun getType() = "test"
    }

    // Review 2 finding 3, review 3 finding 2: a redirect is never followed, at the advertisement or at the service request
    @Test fun redirectIsAnErrorAndNothingReachesTheOtherEndpoint() {
        assumeTrue(transport == "http")
        val seenByB = Collections.synchronizedList(mutableListOf<String>())
        val b = serve { x -> seenByB += "${x.requestMethod} ${x.requestURI}"; x.sendResponseHeaders(404, -1) }
        val target = "http://127.0.0.1:${b.address.port}/site.git"
        val a = serve { x ->                                                                      // the configured remote: asks for the password, then redirects
            if (authed(x)) { x.responseHeaders.add("Location", target + x.requestURI.toString().substringAfter("/site.git")); x.sendResponseHeaders(302, -1) }
        }
        try {
            val r = remote().copy(url = "http://127.0.0.1:${a.address.port}/site.git")
            val e = assertThrows(GitError.Redirected::class.java) { Publishers.open(tmp.newFolder(), r, trustAll).use { it.check() } }
            assertEquals("$target/info/refs?service=git-upload-pack", e.target)
            assertEquals(emptyList<String>(), seenByB.toList())                                   // no request, so neither a credential nor a write
        } finally { a.stop(0); b.stop(0) }
    }

    @Test fun redirectAtTheServiceRequestIsAnError() {
        assumeTrue(transport == "http")
        val advert = (URI.create(server.httpUrl("site") + "/info/refs?service=git-upload-pack").toURL().openConnection() as HttpURLConnection).run {   // the real server's v2 advertisement
            setRequestProperty("Authorization", "Basic " + Base64.getEncoder().encodeToString("${GitTestServer.WRITER}:${GitTestServer.WRITER_PASSWORD}".toByteArray()))
            setRequestProperty("Git-Protocol", "version=2"); inputStream.use { it.readBytes() } }
        val seenByB = Collections.synchronizedList(mutableListOf<String>())
        val b = serve { x -> seenByB += "${x.requestMethod} ${x.requestURI}"; x.sendResponseHeaders(404, -1) }
        val target = "http://127.0.0.1:${b.address.port}/site.git"
        val a = serve { x -> if (authed(x)) {
            if (x.requestMethod == "GET") { x.responseHeaders.add("Content-Type", "application/x-git-upload-pack-advertisement"); x.sendResponseHeaders(200, advert.size.toLong()); x.responseBody.write(advert) }
            else { x.responseHeaders.add("Location", "$target/git-upload-pack"); x.sendResponseHeaders(302, -1) }   // the service request (POST ls-refs)
        } }
        try {
            val r = remote().copy(url = "http://127.0.0.1:${a.address.port}/site.git")
            val e = assertThrows(GitError.Redirected::class.java) { Publishers.open(tmp.newFolder(), r, trustAll).use { it.check() } }
            assertEquals("$target/git-upload-pack", e.target)
            assertEquals(emptyList<String>(), seenByB.toList())
        } finally { a.stop(0); b.stop(0) }
    }

    // Review 3 finding 3: a dumb answer never starts JGit's object walk, and an alternate on another origin is never asked
    @Test fun dumbHttpAnswerIsRefusedBeforeAnyObjectOrAlternate() {
        assumeTrue(transport == "http")
        val seenByA = Collections.synchronizedList(mutableListOf<String>()); val seenByB = Collections.synchronizedList(mutableListOf<String>())
        val b = serve { x -> seenByB += "${x.requestMethod} ${x.requestURI}"; x.sendResponseHeaders(404, -1) }
        val a = serve { x -> seenByA += "${x.requestMethod} ${x.requestURI}"; if (authed(x)) {
            val body = when {
                x.requestURI.path.endsWith("/info/refs") -> "${site.tip}\trefs/heads/main\n"                                       // dumb info/refs
                x.requestURI.path.endsWith("/objects/info/http-alternates") -> "http://127.0.0.1:${b.address.port}/site.git/objects\n"
                else -> null }
            if (body == null) x.sendResponseHeaders(404, -1)
            else { val bytes = body.toByteArray(); x.responseHeaders.add("Content-Type", "text/plain"); x.sendResponseHeaders(200, bytes.size.toLong()); x.responseBody.write(bytes) }
        } }
        try {
            val dir = tmp.newFolder()
            Publishers.open(dir, remote().copy(url = "http://127.0.0.1:${a.address.port}/site.git"), trustAll).use { p ->
                assertThrows(GitError.NoSuchRepository::class.java) { p.sync() }
                assertThrows(GitError.NoSuchRepository::class.java) { p.sync(allowFullTip = true) }
                assertThrows(GitError.NoSuchRepository::class.java) { p.check() }
            }
            assertTrue(seenByA.toString(), seenByA.isNotEmpty() && seenByA.all { it.startsWith("GET ") && "/info/refs?service=git-upload-pack" in it })   // no HEAD, object, pack or alternates request
            assertEquals(emptyList<String>(), seenByB.toList()); assertEquals(0, objectFiles(dir))
        } finally { a.stop(0); b.stop(0) }
    }

    // Review 3 findings 2 and 3: the factory refuses another origin before opening, and JGit's own session accepts its connections
    @Test fun connectionsToAnotherOriginAreRefusedBeforeOpening() {
        assumeTrue(transport == "http")
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val other = serve { x -> seen += "${x.requestMethod} ${x.requestURI}"; x.sendResponseHeaders(404, -1) }
        try {
            val f = RemoteOnlyHttp("https://git.example.org/site.git", AtomicLong())
            val same = f.create(URI.create("https://git.example.org:443/site.git/info/refs?service=git-upload-pack").toURL(), Proxy.NO_PROXY)   // creating opens nothing
            assertTrue(same is JDKHttpConnection); f.newSession().configure(same, true)                 // no IllegalArgumentException (review 3 finding 2)
            for (u in listOf("https://other.example.org/site.git/info/refs", "http://git.example.org/site.git/info/refs",
                             "https://git.example.org:8443/site.git/info/refs", "http://127.0.0.1:${other.address.port}/site.git/objects/info/packs")) {
                assertThrows(u, IOException::class.java) { f.create(URI.create(u).toURL(), Proxy.NO_PROXY) }
                assertThrows(u, IOException::class.java) { f.create(URI.create(u).toURL()) }
            }
            assertEquals(emptyList<String>(), seen.toList())
            // Contract addition 20: the fixture's 401 offers Negotiate and Basic; JGit must only ever see Basic
            val site = server.httpUrl("site")
            val c = RemoteOnlyHttp(site, AtomicLong()).create(URI.create("$site/info/refs?service=git-upload-pack").toURL(), Proxy.NO_PROXY)
            c.setRequestMethod("GET"); assertEquals(401, c.responseCode)
            assertEquals(listOf("Basic realm=\"git\""), c.headerFields.filterKeys { it.equals("WWW-Authenticate", ignoreCase = true) }.values.flatten())
        } finally { other.stop(0) }
    }

    @Test fun combinedAuthFieldPreservesBasicAndItsQuotedParameters() {
        assumeTrue(transport == "http")
        val other = "Other realm=\"literal, Basic ignored\", Basic = parameter"
        val basic = "bAsIc realm=\"git, \\\"quoted\\\"\", charset = \"UTF-8\""
        val combined = "NeGoTiAtE token==, $other,\t$basic, Bearer opaque=="
        val tried = Collections.synchronizedList(mutableListOf<String>())
        val endpoint = serve { x ->
            val scheme = x.requestHeaders.getFirst("Authorization")?.substringBefore(' ')
            if (scheme == null) {
                x.responseHeaders.add("WWW-Authenticate", combined)
                x.sendResponseHeaders(401, -1)
            } else {
                tried += scheme
                x.sendResponseHeaders(404, -1)
            }
        }
        try {
            val url = "http://127.0.0.1:${endpoint.address.port}/site.git"
            // After a Basic retry the fixture's 404, not the initial auth challenge, decides the result.
            assertThrows(GitError.NoSuchRepository::class.java) {
                Publishers.open(tmp.newFolder(), remote().copy(url = url), trustAll).use { it.sync() }
            }
            assertEquals(listOf("Basic"), tried.toList())
            val connection = RemoteOnlyHttp(url, AtomicLong()).create(
                URI.create("$url/info/refs?service=git-upload-pack").toURL(), Proxy.NO_PROXY,
            )
            connection.setRequestMethod("GET")
            assertEquals(401, connection.responseCode)
            assertEquals(listOf(other, basic, "Bearer opaque=="), connection.headerFields
                .filterKeys { it.equals("WWW-Authenticate", ignoreCase = true) }.values.flatten())
        } finally {
            endpoint.stop(0)
        }
    }

    @Test fun caseVariantAuthFieldsExposeOneChallengeListToJGit() {
        assumeTrue(transport == "http")
        val basic = "Basic realm=\"git\", charset=UTF-8"
        val headers = linkedMapOf<String?, List<String>>(
            null to listOf("HTTP/1.1 401 Unauthorized"),
            "WWW-AUTHENTICATE" to listOf("Negotiate"),
            "X-Request" to listOf("one", "two"),
            "www-authenticate" to listOf("Negotiate, , ,, $basic"),
        )
        val response = mockHttpAdvertisement("git-upload-pack", "text/plain", byteArrayOf().inputStream(), headers = headers)
        val actual = response.headerFields
        assertEquals(listOf(listOf(basic)), actual.filterKeys { it.equals("WWW-Authenticate", true) }.values.toList())
        assertEquals(headers[null], actual[null])
        assertEquals(headers["X-Request"], actual["X-Request"])
    }

    @Test fun nonSmartHttpClosesTheBodyWithoutCountingItAndKeepsThePrimaryError() {
        assumeTrue(transport == "http")
        val bytes = AtomicLong()
        val closeError = IOException("fixture close failure")
        var closed = false
        val body = object : InputStream() {
            override fun read(): Int = error("the body must not be read by the publisher")
            override fun close() { closed = true; throw closeError }
        }
        val connection = mockHttpAdvertisement("git-upload-pack", "text/plain", body, bytes = bytes)
        val failure = assertThrows(NotSmartHttp::class.java) { connection.inputStream }
        assertTrue(closed)
        assertEquals(0L, bytes.get())
        assertEquals(listOf(closeError), failure.suppressed.toList())
        assertTrue(failure.toGitError(null, null) is GitError.NoSuchRepository)
    }

    @Test fun httpReceiveValidationSeparatesReadTimeoutsFromBadFraming() {
        assumeTrue(transport == "http")
        val service = "git-receive-pack"
        val contentType = "application/x-$service-advertisement"
        val header = "001f# service=$service\n0000"
        for (encoding in listOf(null, "gzip")) {
            val timeout = SocketTimeoutException("fixture read timeout")
            val body = failingStream(if (encoding == null) header + "00" else "", timeout)
            val connection = mockHttpAdvertisement(service, contentType, body, encoding)
            assertSame(timeout, assertThrows(SocketTimeoutException::class.java) { connection.inputStream })
            assertSame(timeout, (timeout.toGitError(null, null) as GitError.NoConnection).cause)
        }
        val invalidPacket = mockHttpAdvertisement(service, contentType, (header + "zzzz").byteInputStream())
        val malformed = assertThrows(IOException::class.java) { invalidPacket.inputStream }
        assertEquals("receive-pack advertisement: malformed", malformed.message)
        assertTrue(malformed.cause is IOException)
        assertTrue(malformed.toGitError(null, null) is GitError.Unexpected)
        val shortPacket = mockHttpAdvertisement(service, contentType, (header + "0008ab").byteInputStream())
        val truncated = assertThrows(IOException::class.java) { shortPacket.inputStream }
        assertEquals("receive-pack advertisement: truncated", truncated.message)
        assertTrue(truncated.cause is EOFException)
        val invalidGzip = mockHttpAdvertisement(service, contentType, "not gzip".byteInputStream(), "gzip")
        val gzip = assertThrows(IOException::class.java) { invalidGzip.inputStream }
        assertEquals("receive-pack advertisement: malformed", gzip.message)
        assertTrue(gzip.cause is ZipException)
    }

    private fun failingStream(prefix: String, failure: IOException): InputStream = object : InputStream() {
        private val data = prefix.byteInputStream()
        override fun read(): Int = data.read().takeIf { it >= 0 } ?: throw failure
    }

    private fun mockHttpAdvertisement(
        service: String, contentType: String, body: InputStream, encoding: String? = null, bytes: AtomicLong = AtomicLong(),
        headers: Map<String?, List<String>> = emptyMap(),
    ): HttpConnection {
        val origin = "http://127.0.0.1/site.git"
        val handler = object : URLStreamHandler() {
            override fun getDefaultPort() = 80
            override fun openConnection(url: URL) = object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = HTTP_OK
                override fun getHeaderFields() = headers
                override fun getContentType() = contentType
                override fun getHeaderField(name: String) = if (name.equals("Content-Encoding", true)) encoding else null
                override fun getInputStream() = body
            }
        }
        // A per-URL handler supplies a mock connection. No process-wide URL handler or socket is used.
        @Suppress("DEPRECATION")
        val request = URL(null, "$origin/info/refs?service=$service", handler)
        return RemoteOnlyHttp(origin, bytes).create(request).apply { setRequestMethod("GET") }
    }

    // Review Focus 3
    @Test fun serverWithoutFilterThrowsNoFilterBeforeDownloading() {
        val nf = SiteRepoBuilder.build(server.root, "nofilter", allowFilter = false)
        val dir = tmp.newFolder()
        Publishers.open(dir, remote("nofilter"), trustAll).use { p ->
            assertFalse(p.check().filterSupported)
            val refused = mutableListOf<Long>()
            assertThrows(GitError.NoFilter::class.java) { p.sync { refused += it.receivedBytes } }
            assertEquals(0L, refused.first()); assertTrue(refused.last() > 0)
            assertFalse(File(dir, "shallow").exists()); assertEquals(0, objectFiles(dir)); assertEquals(emptyList<TreeEntry>(), p.list())
            if (transport == "http") assertTrue(server.uploadPackBodies.toString(), server.uploadPackBodies.none { "command=fetch" in it })   // ls-refs only, no fetch request
            server.git("nofilter", "symbolic-ref", "HEAD", "refs/heads/preview")
            assertThrows(IllegalArgumentException::class.java) {
                p.sync(GitTransfer(), "main", allowFullTip = true) {}
            }
            assertFalse(p.hasFullTipConsent("preview"))
            assertEquals(0, objectFiles(dir))
            server.git("nofilter", "symbolic-ref", "HEAD", "refs/heads/main")
            val seen = mutableListOf<Long>()
            assertFalse(p.sync(GitTransfer(), "main", allowFullTip = true) { seen += it.receivedBytes }.filtered)
            assertArrayEquals(nf.images[0].content, p.read(nf.images[0].path))
            assertTrue(seen.zipWithNext().all { (a, b) -> a <= b }); assertTrue("${seen.last()}", seen.last() >= packBytes(dir) && seen.last() > 800_000)
            repo(dir).use { assertTrue(it.config.getBoolean("wpisnik", "allowFullTip", false)) }
        }
        Publishers.open(dir, remote("nofilter"), trustAll).use { reopened ->
            assertFalse(reopened.hasFullTipConsent("preview"))
            assertTrue(reopened.hasFullTipConsent("main"))
            server.git("nofilter", "config", "uploadpack.allowFilter", "true")
            assertTrue(reopened.sync(allowFullTip = true).filtered)
            assertFalse(reopened.hasFullTipConsent("main"))
        }
    }

    @Test fun cancellingAnActiveReadStopsBeforeTheServerResumes() {
        if (transport == "ssh") ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            listener.soTimeout = 5_000
            val transfer = GitTransfer()
            val withheld = remote().copy(url = "ssh://git@127.0.0.1:${listener.localPort}/site.git")
            val result = FutureTask {
                Publishers.open(tmp.newFolder(), withheld, trustAll).use { publisher ->
                    assertThrows(java.util.concurrent.CancellationException::class.java) { publisher.check(transfer) }
                }
            }
            thread(isDaemon = true) { result.run() }
            listener.accept().use { socket ->
                // Wait for the client hello but never send a server banner.
                socket.soTimeout = 5_000
                assertTrue(socket.getInputStream().bufferedReader().readLine().startsWith("SSH-"))
                transfer.cancel()
                result.get(2, SECONDS)
            }
            // Cancellation can also win just before the SSH wait is registered.
            val home = tmp.newFolder().also { File(it, ".ssh").mkdir() }
            val keyPair = OpenSSHKeyPairResourceParser.INSTANCE.loadKeyPairs(
                null, NamedResource.ofName("key"), null, key.privateKey.inputStream(),
            ).single()
            sshFactory(home, keyPair, TrustingKeyDatabase(trustAll)).use { factory ->
                val cancelled = CountingSshFactory(factory, AtomicLong(), transfer)
                assertThrows(java.util.concurrent.CancellationException::class.java) {
                    cancelled.getSession(URIish(withheld.url), null, FS.DETECTED, 1_000)
                }
                assertFalse(Thread.interrupted())
            }
        }
        server.git("site", "config", "uploadpack.allowFilter", "false")
        for (checking in listOf(true, false)) {
            val transfer = GitTransfer()
            val paused = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val start = server.responseBytes
            val dir = tmp.newFolder()
            val receiving = CountDownLatch(1)
            val reports = AtomicInteger()
            server.afterResponseWrite = { total ->
                if (checking || total - start > 64 * 1024) {
                    paused.countDown()
                    check(resume.await(10, SECONDS))
                }
            }
            val result = FutureTask {
                Publishers.open(dir, remote(), trustAll).use { publisher ->
                    assertThrows(java.util.concurrent.CancellationException::class.java) {
                        if (checking) publisher.check(transfer)
                        else publisher.sync(transfer, "main", allowFullTip = true) {
                            reports.incrementAndGet()
                            if (it.receivedBytes > 16 * 1024) receiving.countDown()
                        }
                    }
                }
            }
            thread(isDaemon = true) { result.run() }
            try {
                assertTrue("Server never reached the pause", paused.await(10, SECONDS))
                if (!checking) assertTrue("No progress while receiving", receiving.await(2, SECONDS))
                transfer.cancel()
                val count = reports.get()
                result.get(2, SECONDS)
                assertEquals(count, reports.get())
                var released = false
                assertThrows(java.util.concurrent.CancellationException::class.java) {
                    transfer.onCancel { released = true }
                }
                assertTrue(released)
                repo(dir).use { assertFalse(it.config.getBoolean("wpisnik", "allowFullTip", false)) }
            } finally {
                server.afterResponseWrite = null
                resume.countDown()
                transfer.cancel()
            }
        }
        Publishers.open(tmp.newFolder(), remote(), trustAll).use { assertFalse(it.check().filterSupported) }
    }

    @Test fun retryAfterConfigLockPersistsBranchAndFullTipConsent() {
        once()
        server.git("site", "config", "uploadpack.allowFilter", "false")
        val dir = tmp.newFolder()
        Publishers.open(dir, remote(), trustAll).use { publisher ->
            val lock = File(dir, "config.lock")
            assertTrue(lock.createNewFile())
            try {
                assertThrows(org.eclipse.jgit.errors.LockFailedException::class.java) { publisher.sync(allowFullTip = true) }
            } finally {
                assertTrue(lock.delete())
            }
            assertEquals(SyncResult(site.tip, filtered = false), publisher.sync(allowFullTip = true))
        }
        server.close()
        repo(dir).use { db ->
            assertEquals("main", db.config.getString("wpisnik", null, "branch"))
            assertTrue(db.config.getBoolean("wpisnik", "allowFullTip", false))
        }
        Publishers.open(dir, remote(), trustAll).use { publisher ->
            assertArrayEquals(site.images.first().content, publisher.read(site.images.first().path))
        }
    }

    // Review finding 20: the cache survives a restart and works without the network
    @Test fun reopenedDirectoryServesTheLastSyncedTipOffline() {
        once()
        val dir = tmp.newFolder()
        Publishers.open(dir, remote(), trustAll).use { it.sync() }
        server.close()                                                                         // the remote is gone; tearDown's close does nothing
        Publishers.open(dir, remote(), trustAll).use { p ->
            assertEquals(site.posts.map { it.path }.sorted(), p.list("src/content/post/").map { it.path }.sorted())
            assertArrayEquals(site.posts[0].content, p.read(site.posts[0].path))
            assertThrows(GitError.NoConnection::class.java) { p.sync() }
            assertArrayEquals(site.posts[0].content, p.read(site.posts[0].path))             // a failed sync keeps the cache
        }
    }

    // Review 3 finding 15: a directory is never switched to another remote or branch; open refuses and touches nothing
    @Test fun anExplicitBranchIsCachedAndAnotherRemoteOrBranchIsRefused() {
        val dir = tmp.newFolder(); val post12 = site.posts[11].path
        val preview = remote().copy(branch = "preview")
        Publishers.open(dir, preview, trustAll).use { assertEquals(server.git("site", "rev-parse", "preview"), it.sync().tip) }
        val previewBlob = server.git("site", "rev-parse", "preview:$post12")
        assertNotEquals(site.posts[11].blobId, previewBlob)                                    // commit 4 edited post 12 on main only
        Publishers.open(dir, preview, trustAll).use { assertEquals(previewBlob, it.list(post12).single().blobId) }
        fun snapshot() = dir.walk().filter { it.isFile }.associate { it.relativeTo(dir).path to it.readBytes().toList() }
        val before = snapshot(); val bodies = server.uploadPackBodies.size
        SiteRepoBuilder.build(server.root, "other")
        for (r in listOf(remote(), remote("other"), remote("other").copy(branch = "preview")))  // branch null (the remote's HEAD) is another choice too
            assertThrows(r.toString(), IllegalStateException::class.java) { Publishers.open(dir, r, trustAll).close() }
        val secret = if (transport == "http") listOf(remote().url.replace("://", "://u:p@"), remote().url + "?a=b", remote().url + "#f")
                     else listOf(remote().url.replace("://git@", "://git:p@"))                  // Contract addition 18
        val never = File(tmp.root, "never-made")
        for (u in secret) for (d in listOf(dir, never))
            assertThrows(IllegalArgumentException::class.java) { Publishers.open(d, remote().copy(url = u), trustAll).close() }
        assertFalse(never.exists())
        for (invalid in listOf("", "*")) {
            assertThrows(IllegalArgumentException::class.java) { Publishers.open(never, remote().copy(branch = invalid), trustAll).close() }
        }
        assertFalse(never.exists())
        val unbound = File(tmp.root, "unbound").also { dir.copyRecursively(it) }               // a populated cache whose identity was lost
        GitProcess.run(null, "--git-dir", unbound.path, "config", "--unset", "remote.origin.url")
        fun snap(d: File) = d.walk().filter { it.isFile }.associate { it.relativeTo(d).path to it.readBytes().toList() }
        val unboundBefore = snap(unbound)
        assertThrows(IllegalStateException::class.java) { Publishers.open(unbound, preview, trustAll).close() }
        assertEquals(unboundBefore, snap(unbound))
        assertEquals(before, snapshot()); assertEquals(bodies, server.uploadPackBodies.size)    // nothing written, deleted or sent
        Publishers.open(dir, preview, trustAll).use { assertEquals(previewBlob, it.list(post12).single().blobId) }
        val half = tmp.newFolder().also { File(it, "branches").mkdir() }                       // an initialisation that did not finish
        assertThrows(IllegalStateException::class.java) { Publishers.open(half, remote(), trustAll).close() }
        assertEquals(listOf("branches"), half.list()!!.toList())
    }

    @Test fun wrongCredentialsAreAuthRefused() {
        val r = remote(password = "wrong", sshKey = SshKeys.generateEd25519("stranger").privateKey)
        assertThrows(GitError.AuthRefused::class.java) { Publishers.open(tmp.newFolder(), r, trustAll).use { it.sync() } }
    }

    @Test fun unknownRepositoryIsNoSuchRepository() {
        assertThrows(GitError.NoSuchRepository::class.java) { Publishers.open(tmp.newFolder(), remote("nope"), trustAll).use { it.sync() } }
    }

    @Test fun unreachableHostIsNoConnection() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val url = (if (transport == "http") server.httpUrl("site") else server.sshUrl("site")).replace(Regex(":\\d+/"), ":$port/")
        assertThrows(GitError.NoConnection::class.java) { Publishers.open(tmp.newFolder(), remote().copy(url = url), trustAll).use { it.sync() } }
    }

    // Review Focus 4
    @Test fun rejectedHostKeyFetchesNothing() {
        assumeTrue(transport == "ssh")
        val dir = tmp.newFolder()
        Publishers.open(dir, remote(), HostKeyTrust { offers += it; false }).use { p ->
            val e = assertThrows(GitError.HostKeyRejected::class.java) { p.sync() }
            assertEquals(HostKeyOffer("127.0.0.1", server.sshPort, "ssh-ed25519", server.hostKeyFingerprint), e.offer)
            assertEquals(listOf(e.offer), offers)
            assertEquals(emptyList<TreeEntry>(), p.list()); assertEquals(0, packs(dir))
        }
    }

    @Test fun trustIsAskedOnEveryConnect() {
        assumeTrue(transport == "ssh")
        Publishers.open(tmp.newFolder(), remote(), trustAll).use { publisher ->
            publisher.sync()
            val afterFirstSync = offers.size
            assertTrue(afterFirstSync > 0)
            publisher.sync()
            assertTrue(offers.size > afterFirstSync)
        }
        assertEquals(setOf(HostKeyOffer("127.0.0.1", server.sshPort, "ssh-ed25519", server.hostKeyFingerprint)), offers.toSet())
    }

    @Test fun missingCommitAndTreeAreReportedWhenReadingTheCache() {
        once()
        val dir = tmp.newFolder()
        Publishers.open(dir, remote(), trustAll).use { it.sync() }
        val olderCommit = server.git("site", "rev-parse", "preview")
        val olderTree = server.git("site", "rev-parse", "preview^{tree}")
        val commitBody = GitProcess.run(site.dir, "cat-file", "commit", olderCommit)
        File(dir, "refs/remotes/origin/main").writeText("$olderCommit\n")

        fun assertMissingObject(expectedId: String) {
            Publishers.open(dir, remote(), trustAll).use { publisher ->
                val error = assertThrows(MissingObjectException::class.java) { publisher.read(site.posts.first().path) }
                assertEquals(expectedId, error.objectId.name())
            }
        }

        assertMissingObject(olderCommit)
        GitProcess.run(dir, "hash-object", "-w", "-t", "commit", "--stdin", stdin = commitBody)
        assertMissingObject(olderTree)
    }

    @Test fun overlappingSshCallsDoNotShareHostKeyRejections() {
        assumeTrue(transport == "ssh")
        val entered = List(2) { CountDownLatch(1) }
        val resume = List(2) { CountDownLatch(1) }
        val count = AtomicInteger()
        val trust = HostKeyTrust {
            val i = count.getAndIncrement()
            entered[i].countDown()
            check(resume[i].await(15, SECONDS))
            i == 1
        }
        // Both calls authenticate with the same loopback endpoint. Only the accepted one reaches upload-pack.
        Publishers.open(tmp.newFolder(), remote("absent").copy(branch = "main"), trust).use { p ->
            fun startSync() = FutureTask { runCatching { p.sync() }.exceptionOrNull() }.also { task ->
                thread(isDaemon = true) { task.run() }
            }
            val refused = startSync()
            try {
                assertTrue(entered[0].await(10, SECONDS))
                val accepted = startSync()
                assertTrue(entered[1].await(10, SECONDS))
                resume[0].countDown()
                val rejection = refused.get(10, SECONDS) as GitError.HostKeyRejected
                assertEquals(server.hostKeyFingerprint, rejection.offer.fingerprint)
                resume[1].countDown()
                val missing = accepted.get(10, SECONDS)
                assertTrue(missing.toString(), missing is GitError.NoSuchRepository)
            } finally {
                resume.forEach { it.countDown() }
            }
        }
    }

    @Test fun nothingLandsOutsideDir() {
        val dir = tmp.newFolder()
        Publishers.open(dir, remote(), trustAll).use { it.check(); it.sync() }
        assertEquals(emptyList<String>(), File(System.getProperty("user.home")).list()!!.toList())   // the test JVM's private home (Task 1)
        if (transport == "ssh") assertEquals(emptyList<String>(), File(dir, "home/.ssh").list()!!.toList())
    }
}
