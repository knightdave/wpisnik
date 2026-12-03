package pl.rycerz.wpisnik.core.git

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.apache.sshd.common.NamedResource
import org.apache.sshd.common.config.keys.loader.openssh.OpenSSHKeyPairResourceParser
import org.eclipse.jgit.errors.MissingObjectException
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.transport.http.JDKHttpConnection
import org.eclipse.jgit.util.FS
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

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

    @Test fun listAndReadWorkWithoutWorkingTree() {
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
            val seen = mutableListOf<Long>()
            assertFalse(p.sync(allowFullTip = true) { seen += it.receivedBytes }.filtered)
            assertArrayEquals(nf.images[0].content, p.read(nf.images[0].path))
            assertTrue(seen.zipWithNext().all { (a, b) -> a <= b }); assertTrue("${seen.last()}", seen.last() >= packBytes(dir) && seen.last() > 800_000)
            repo(dir).use { assertTrue(it.config.getBoolean("wpisnik", "allowFullTip", false)) }
        }
    }

    // Review finding 20: the cache survives a restart and works without the network
    @Test fun reopenedDirectoryServesTheLastSyncedTipOffline() {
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

    @Test fun nothingLandsOutsideDir() {
        val dir = tmp.newFolder()
        Publishers.open(dir, remote(), trustAll).use { it.check(); it.sync() }
        assertEquals(emptyList<String>(), File(System.getProperty("user.home")).list()!!.toList())   // the test JVM's private home (Task 1)
        if (transport == "ssh") assertEquals(emptyList<String>(), File(dir, "home/.ssh").list()!!.toList())
    }
}
