package pl.rycerz.wpisnik.core.git

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.security.PublicKey
import java.util.HexFormat
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.channel.ClientChannelEvent
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.SshException
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.NamedResource
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.loader.openssh.OpenSSHKeyPairResourceParser
import org.apache.sshd.common.digest.BuiltinDigests
import org.apache.sshd.common.keyprovider.KeyIdentityProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

class GitTestServerTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout.seconds(120)

    @Test fun builderMakesASiteShapedRepository() {
        val site = SiteRepoBuilder.build(tmp.newFolder("srv"), "site", withSubmodule = true)
        assertEquals(SiteRepoBuilder.POSTS, site.posts.size)
        assertEquals(SiteRepoBuilder.IMAGES, site.images.size)
        site.posts.forEach {
            assertTrue(it.path, it.path.matches(Regex("src/content/post/post-\\d{2}\\.md")))
            assertTrue(it.content.decodeToString().startsWith("---\ntitle: "))
        }
        site.images.forEach {
            assertEquals(SiteRepoBuilder.IMAGE_BYTES, it.content.size)
            val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(it.content))
            assertEquals("public/media/${sha.take(2)}/${sha.substring(2, 4)}/${sha.substring(4, 6)}/$sha.webp", it.path)
        }
        fun git(vararg args: String) = GitProcess.text(site.dir, *args)
        assertEquals(102_399, site.belowLimit.content.size)
        assertEquals(SiteRepoBuilder.BELOW_LIMIT_PATH, site.belowLimit.path)
        assertEquals(102_400, site.atLimit.content.size)
        assertEquals(SiteRepoBuilder.AT_LIMIT_PATH, site.atLimit.path)
        assertEquals(site.tip, git("rev-parse", "main"))
        assertEquals(git("rev-parse", "main^"), git("rev-parse", "preview"))
        assertEquals("4", git("rev-list", "--count", "main"))
        assertEquals("Fixture <fixture@example.invalid>", git("log", "-1", "--format=%an <%ae>", "main"))
        assertEquals("refs/heads/main", git("symbolic-ref", "HEAD"))
        assertEquals("true", git("config", "uploadpack.allowFilter"))
        assertEquals("true", git("config", "uploadpack.allowReachableSHA1InWant"))
        assertEquals(
            "160000 commit ${SiteRepoBuilder.GITLINK_ID}\t${SiteRepoBuilder.GITLINK_PATH}",
            git("ls-tree", "main", SiteRepoBuilder.GITLINK_PATH),
        )
        val noFilter = SiteRepoBuilder.build(tmp.root.resolve("srv"), "nofilter", allowFilter = false)
        val lookup = GitProcess.builder(noFilter.dir, listOf("git", "config", "--get", "uploadpack.allowFilter")).start()
        try {
            assertTrue(lookup.waitFor(5, SECONDS))
            assertEquals(1, lookup.exitValue())
        } finally {
            lookup.destroyForcibly()
        }
        val repeated = SiteRepoBuilder.build(tmp.newFolder("repeat"), "site", withSubmodule = true)
        assertEquals(site.tip, repeated.tip)
        assertNotEquals(site.images.map { it.blobId }, noFilter.images.map { it.blobId })
    }

    @Test fun httpServesFilteredCloneOnlyWithTheRightPassword() {
        GitTestServer(tmp.newFolder("srv")).use { server ->
            val site = SiteRepoBuilder.build(server.root, "site")
            val url = httpUrl(server, GitTestServer.WRITER, GitTestServer.WRITER_PASSWORD)
            val clone = tmp.root.resolve("c.git")
            GitProcess.run(null, "clone", "--bare", "--depth", "1", "--filter=blob:limit=102400", url, clone.path)
            val missing = GitProcess.text(clone, "rev-list", "--objects", "--missing=print", "main")
                .lineSequence().filter { it.startsWith('?') }.map { it.drop(1) }.toSet()
            // By size, not by suffix.
            assertEquals((site.images.map { it.blobId } + site.atLimit.blobId).toSet(), missing)
            assertTrue(server.uploadPackBodies.any { "filter blob:limit=102400" in it })
            val bad = httpUrl(server, GitTestServer.WRITER, "wrong")
            val e = assertThrows(Exception::class.java) { GitProcess.run(null, "ls-remote", bad) }
            assertTrue(e.message, e.message!!.contains("Authentication failed"))
        }
    }

    @Test fun readerMayFetchButNotPushOverHttp() {
        GitTestServer(tmp.newFolder("srv")).use { server ->
            SiteRepoBuilder.build(server.root, "site")
            val reader = httpUrl(server, GitTestServer.READER, GitTestServer.READER_PASSWORD)
            val writer = httpUrl(server, GitTestServer.WRITER, GitTestServer.WRITER_PASSWORD)
            val wt = tmp.root.resolve("wt")
            GitProcess.run(null, "clone", reader, wt.path)
            GitProcess.run(wt, "-c", "commit.gpgsign=false", "commit", "--allow-empty", "-m", "x")
            val attempts = server.pushSessions
            val endpoint = java.net.URI(server.httpUrl("site") + "/info/refs?service=git-receive-pack").toURL()
            val unauthenticated = endpoint.openConnection() as java.net.HttpURLConnection
            try {
                assertEquals(401, unauthenticated.responseCode)
            } finally {
                unauthenticated.disconnect()
            }
            assertEquals(attempts, server.pushSessions)
            val e = assertThrows(Exception::class.java) { GitProcess.run(wt, "push", reader, "HEAD:main") }
            assertTrue(e.message, e.message!!.contains("403"))
            assertEquals(attempts + 1, server.pushSessions)
            val before = server.reflogCount("site")
            GitProcess.run(wt, "push", writer, "HEAD:main")
            assertEquals(before + 1, server.reflogCount("site"))
            assertEquals(attempts + 2, server.pushSessions)
        }
    }

    @Test fun sshRunsRealUploadPackForAuthorisedKeysOnly() {
        GitTestServer(tmp.newFolder("srv")).use { server ->
            val site = SiteRepoBuilder.build(server.root, "site")
            val key = SshKeys.generateEd25519("t")
            server.authorize(key.publicLine)
            val advert = mina(server, key, "git-upload-pack '/site.git'")
            assertTrue(advert, advert.contains("refs/heads/main") && advert.contains(" filter"))
            val stranger = SshKeys.generateEd25519("x")
            val denial = assertThrows(SshException::class.java) {
                withMina(server, stranger) { _, _ -> fail("Unknown key authenticated") }
            }
            assertTrue(denial.message, denial.message.orEmpty().contains("No more authentication methods"))
            assertEquals(127, minaExit(server, key, "sh -c id"))
            assertEquals(127, minaExit(server, key, "git-upload-pack '/nested/../site.git'"))
            Files.createSymbolicLink(server.root.resolve("alias.git").toPath(), site.dir.toPath())
            assertEquals(127, minaExit(server, key, "git-upload-pack '/alias.git'"))
            val ro = SshKeys.generateEd25519("ro")
            server.authorize(ro.publicLine, readOnly = true)
            val attempts = server.pushSessions
            assertEquals(1, minaExit(server, ro, "git-receive-pack '/site.git'"))
            assertEquals(attempts + 1, server.pushSessions)
            assertEquals(server.hostKeyFingerprint, minaHostFingerprint(server, key))
        }
    }

    @Test fun standardSitesDoNotShareMutableFilesOrArrays() {
        val first = SiteRepoBuilder.build(tmp.newFolder(), "site")
        val config = first.dir.resolve("config").readText()
        first.dir.resolve("config").appendText("# local change\n")
        first.dir.resolve("HEAD").writeText("ref: refs/heads/preview\n")
        fun files(site: SiteRepo) = site.posts + site.images + site.belowLimit + site.atLimit
        val initial = files(first).map { it.content.first() }
        files(first).forEach { it.content[0]++ }

        val second = SiteRepoBuilder.build(tmp.newFolder(), "site")
        assertEquals(config, second.dir.resolve("config").readText())
        assertEquals("ref: refs/heads/main", second.dir.resolve("HEAD").readText().trim())
        assertEquals(initial, files(second).map { it.content.first() })
    }

    @Test fun siteNamesWithTheSameJavaHashGetDifferentImages() {
        val root = tmp.newFolder("sites")
        val first = SiteRepoBuilder.build(root, "Aa")
        val second = SiteRepoBuilder.build(root, "BB")
        assertNotEquals(first.images.first().blobId, second.images.first().blobId)
    }

    @Test fun concurrentHookInvocationsClaimTheSameMoveOnce() {
        GitTestServer(tmp.newFolder("srv")).use { server ->
            val site = SiteRepoBuilder.build(server.root, "site")
            val target = server.moveMainDuringNextPush("site", "README.md", "updated".toByteArray(), "fixture policy")
            val hook = site.dir.resolve("hooks/pre-receive").path
            val calls = (1..2).map { GitProcess.builder(site.dir, listOf(hook)).start() }
            try {
                for (call in calls) assertTrue(call.waitFor(5, SECONDS))
                assertEquals(listOf(0, 1), calls.map { it.exitValue() }.sorted())
                val refusal = calls.single { it.exitValue() == 1 }
                assertEquals("fixture policy", refusal.errorStream.bufferedReader().readText().trim())
                assertEquals(target, server.git("site", "rev-parse", "main"))
            } finally {
                calls.forEach { it.destroyForcibly() }
            }
        }
    }

    @Test fun receiveFaultRecordsUseMainWhenAnotherBranchSortsFirst() {
        GitTestServer(tmp.newFolder("srv")).use { server ->
            val site = SiteRepoBuilder.build(server.root, "site")
            server.git("site", "branch", "aaa", "preview")
            val key = SshKeys.generateEd25519("fixture")
            server.authorize(key.publicLine)
            val client = java.net.http.HttpClient.newHttpClient()
            val auth = "${GitTestServer.WRITER}:${GitTestServer.WRITER_PASSWORD}".toByteArray()
            val request = java.net.http.HttpRequest.newBuilder(
                java.net.URI(server.httpUrl("site") + "/info/refs?service=git-receive-pack"),
            ).header("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString(auth)).build()
            withMina(server, key) { session, _ ->
                for (fault in listOf(GitTestServer.ReceiveFault.TRUNCATED, GitTestServer.ReceiveFault.BAD_SENTINEL,
                    GitTestServer.ReceiveFault.BAD_NAME)) {
                    server.receiveFault = fault
                    val http = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, http.statusCode())
                    val service = "001f# service=git-receive-pack\n0000"
                    assertTrue(http.body().startsWith(service))
                    val payload = http.body().removePrefix(service)
                    session.createExecChannel("git-receive-pack '/site.git'").use { channel ->
                        val stdout = ByteArrayOutputStream()
                        channel.setOut(stdout)
                        channel.open().verify(5, SECONDS)
                        assertTrue(ClientChannelEvent.CLOSED in channel.waitFor(setOf(ClientChannelEvent.CLOSED), 5000))
                        assertEquals(payload, stdout.toString(Charsets.UTF_8))
                    }
                    val end = payload.take(4).toInt(16)
                    val name = if (fault == GitTestServer.ReceiveFault.BAD_SENTINEL) "capabilities^{}" else "refs/heads/main"
                    assertEquals("${site.tip} $name", payload.substring(4, end).substringBefore('\u0000'))
                    assertTrue(payload.substring(4, end).contains('\u0000'))
                    val tail = when (fault) {
                        GitTestServer.ReceiveFault.TRUNCATED -> ""
                        GitTestServer.ReceiveFault.BAD_NAME -> "0032${site.tip} main\n0000"
                        else -> "0000"
                    }
                    assertEquals(tail, payload.substring(end))
                }
            }
        }
    }

    @Test fun receiveHangupLeavesSiblingUploadChannelUsable() {
        GitTestServer(tmp.newFolder("srv")).use { server ->
            SiteRepoBuilder.build(server.root, "site")
            val key = SshKeys.generateEd25519("fixture")
            server.authorize(key.publicLine)
            server.receiveFault = GitTestServer.ReceiveFault.HANG_UP
            withMina(server, key) { session, _ ->
                session.createExecChannel("git-upload-pack '/site.git'").use { upload ->
                    upload.open().verify(5, SECONDS)
                    assertEquals(4, upload.invertedOut.readNBytes(4).size)
                    session.createExecChannel("git-receive-pack '/site.git'").use { receive ->
                        receive.open().verify(5, SECONDS)
                        assertTrue(ClientChannelEvent.CLOSED in receive.waitFor(setOf(ClientChannelEvent.CLOSED), 5000))
                    }
                    upload.invertedIn.apply { write("0000".toByteArray()); flush() }
                    assertTrue(ClientChannelEvent.CLOSED in upload.waitFor(setOf(ClientChannelEvent.CLOSED), 5000))
                    assertEquals(0, upload.exitStatus)
                }
            }
        }
    }

    @Test fun brokenReceiveFixtureFailsItsOwningTestOnBothTransports() {
        for (ssh in listOf(false, true)) {
            val server = GitTestServer(tmp.newFolder())
            val failure = assertThrows(java.io.IOException::class.java) {
                server.use {
                    SiteRepoBuilder.build(it.root, "site")
                    it.git("site", "branch", "-m", "main", "renamed")
                    it.receiveFault = GitTestServer.ReceiveFault.TRUNCATED
                    if (ssh) {
                        val key = SshKeys.generateEd25519("fixture")
                        it.authorize(key.publicLine)
                        assertEquals(128, minaExit(it, key, "git-receive-pack '/site.git'"))
                    } else {
                        val url = java.net.URI(it.httpUrl("site") + "/info/refs?service=git-receive-pack")
                        val auth = "${GitTestServer.WRITER}:${GitTestServer.WRITER_PASSWORD}".toByteArray()
                        val request = java.net.http.HttpRequest.newBuilder(url)
                            .header("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString(auth)).build()
                        assertEquals(500, java.net.http.HttpClient.newHttpClient()
                            .send(request, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode())
                    }
                }
            }
            assertTrue(failure.cause?.message.orEmpty().contains("Fixture subprocess exited"))
        }
    }

    private fun httpUrl(server: GitTestServer, user: String, password: String) =
        server.httpUrl("site").replace("://", "://$user:$password@")

    private fun mina(server: GitTestServer, key: SshKeys.Generated, command: String): String =
        withMina(server, key) { session, _ ->
            session.createExecChannel(command).use { channel ->
                channel.setErr(OutputStream.nullOutputStream())
                channel.open().verify(5, SECONDS)
                val read = FutureTask {
                    val advert = ByteArrayOutputStream()
                    val input = channel.invertedOut
                    // Read packet boundaries, not '0000' inside an object id or capabilities.
                    repeat(100) {
                        val header = input.readNBytes(4).decodeToString()
                        if (header == "0000") return@FutureTask advert.toString(Charsets.UTF_8)
                        check(header.length == 4) { "Missing advertisement flush" }
                        val size = header.toInt(16) - 4
                        check(size >= 0) { "Invalid advertisement packet" }
                        val payload = input.readNBytes(size)
                        check(payload.size == size) { "Short advertisement packet" }
                        advert.write(payload)
                    }
                    error("Too many advertisement packets")
                }
                Thread.ofVirtual().start(read)
                try {
                    read.get(5, SECONDS)
                } finally {
                    read.cancel(true)
                }
            }
        }

    private fun minaExit(server: GitTestServer, key: SshKeys.Generated, command: String): Int =
        withMina(server, key) { session, _ ->
            session.createExecChannel(command).use { channel ->
                channel.setOut(OutputStream.nullOutputStream())
                channel.setErr(OutputStream.nullOutputStream())
                channel.open().verify(5, SECONDS)
                val events = channel.waitFor(setOf(ClientChannelEvent.CLOSED), SECONDS.toMillis(5))
                check(ClientChannelEvent.CLOSED in events) { "SSH command did not finish" }
                checkNotNull(channel.exitStatus) { "SSH command did not return a status" }
            }
        }

    private fun minaHostFingerprint(server: GitTestServer, key: SshKeys.Generated): String =
        withMina(server, key) { _, hostKey -> SshKeys.fingerprint(PublicKeyEntry.toString(hostKey)) }

    private fun <T> withMina(
        server: GitTestServer, key: SshKeys.Generated, useSession: (ClientSession, PublicKey) -> T,
    ): T = SshClient.setUpDefaultClient().use { client ->
        var hostKey: PublicKey? = null
        client.serverKeyVerifier = { _, _, offered ->
            hostKey = offered
            KeyUtils.getFingerPrint(BuiltinDigests.sha256, offered) == server.hostKeyFingerprint
        }
        client.hostConfigEntryResolver = HostConfigEntryResolver.EMPTY
        client.agentFactory = null
        client.keyIdentityProvider = KeyIdentityProvider.EMPTY_KEYS_PROVIDER
        val identity = key.privateKey.inputStream().use { raw ->
            OpenSSHKeyPairResourceParser.INSTANCE.loadKeyPairs(null, NamedResource.ofName("fixture"), null, raw).single()
        }
        client.start()
        client.connect("git", "127.0.0.1", server.sshPort).verify(5, SECONDS).session.use { session ->
            session.addPublicKeyIdentity(identity)
            session.auth().verify(5, SECONDS)
            useSession(session, checkNotNull(hostKey))
        }
    }

    @Test fun gitDoesNotDiscoverAnEnclosingRepository() {
        val outer = tmp.newFolder("outer")
        val child = outer.resolve("pre-init").apply { check(mkdir()) }
        val key = "fixture.enclosing"
        GitProcess.run(outer, "init", "-q", "--template=")
        GitProcess.run(outer, "config", key, "outer-only")
        val args = listOf("git", "config", "--get", key)
        assertEquals("outer-only", GitProcess.text(outer, "config", "--get", key))
        for (dir in listOf(child, null)) {
            val builder = GitProcess.builder(dir, args)
            if (dir == null) {
                // The worker cwd is not ours to modify. Verify the explicit private cwd too.
                assertEquals(File(builder.environment().getValue("HOME")).canonicalFile, builder.directory())
            }
            val process = builder.start()
            try {
                assertTrue(process.waitFor(5, SECONDS))
                assertEquals(1, process.exitValue()) // git config: key not found, not a launch or config error.
                assertEquals("", process.inputStream.readAllBytes().decodeToString())
            } finally {
                if (process.isAlive) process.destroyForcibly().waitFor(5, SECONDS)
            }
        }
        GitProcess.run(child, "init", "-q", "--template=")
        GitProcess.run(child, "config", key, "own-repository")
        assertEquals("own-repository", GitProcess.text(child, "config", "--get", key))
        assertEquals("outer-only", GitProcess.text(outer, "config", "--get", key))
    }

    @Test fun httpBackendReapsAnOrphanBeforeFinishingTheResponse() {
        val pid = tmp.root.resolve("orphan-pid")
        fakeBackend("""
            import pathlib, subprocess, sys
            child = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(60)'], start_new_session=True)
            pathlib.Path(sys.argv[1]).write_text(str(child.pid))
            sys.stdout.write('Content-Type: text/plain\r\n\r\ncomplete')
        """, pid.path).use { server ->
            assertEquals(200 to "complete", readBackendResponse(server))
            val child = awaitFixturePid(pid)
            assertFalse("Orphan $child must already be reaped", pidAlive(child))
        }
    }

    @Test fun silentHttpBackendIsReapedWithinFiveSecondsOfTheRequest() {
        val pid = tmp.root.resolve("silent-pid")
        fakeBackend(silentBackend, pid.path).use { server ->
            val start = System.nanoTime()
            val backend = backendSocket(server).use {
                val running = awaitFixturePid(pid)
                assertTrue(pidAlive(running))
                running
            }
            assertPidGone(backend, start + SECONDS.toNanos(5))
        }
    }

    @Test fun liveHttpClientGets504IfTheBackendNeverSpeaks() {
        val pid = tmp.root.resolve("timeout-pid")
        fakeBackend(silentBackend, pid.path).use { server ->
            assertEquals(504 to "", readBackendResponse(server))
            assertFalse(pidAlive(awaitFixturePid(pid)))
        }
    }

    @Test fun closeAwaitsItsBackendTreeWithoutStoppingAnotherProcess() {
        val pid = tmp.root.resolve("owned-pid")
        val childPid = tmp.root.resolve("owned-child-pid")
        val other = GitProcess.builder(null, listOf("python3", "-I", "-c", "import time; time.sleep(90)")).start()
        try {
            fakeBackend("""
                import os, pathlib, subprocess, sys, time
                child = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(60)'], start_new_session=True)
                pathlib.Path(sys.argv[2]).write_text(str(child.pid))
                pathlib.Path(sys.argv[1]).write_text(str(os.getpid()))
                time.sleep(60)
            """, pid.path, childPid.path).use { server ->
                backendSocket(server).use {
                    val backend = awaitFixturePid(pid)
                    val child = awaitFixturePid(childPid)
                    assertTrue(pidAlive(backend))
                    assertTrue(pidAlive(child))
                    server.close()
                    assertFalse("close left backend $backend alive", pidAlive(backend))
                    assertFalse("close left child $child alive", pidAlive(child))
                    assertTrue("close stopped an unrelated process", other.isAlive)
                }
            }
        } finally {
            assertTrue(other.destroyForcibly().waitFor(5, SECONDS))
        }
    }

    @Test fun httpClientWriteCancellationIsNotABackendFailure() {
        val pid = tmp.root.resolve("cancelled-pid")
        val go = tmp.root.resolve("send-response")
        fakeBackend("""
            import os, pathlib, sys, time
            pathlib.Path(sys.argv[1]).write_text(str(os.getpid()))
            while not pathlib.Path(sys.argv[2]).exists():
                time.sleep(0.01)
            sys.stdout.buffer.write(b'Content-Type: text/plain\r\n\r\n')
            while True:
                sys.stdout.buffer.write(b'x' * 65536)
                sys.stdout.buffer.flush()
        """, pid.path, go.path).use { server ->
            val started = System.nanoTime()
            val backend = backendSocket(server).use { socket ->
                socket.setSoLinger(true, 0) // RST causes a failed response write, not just a silent read.
                awaitFixturePid(pid)
            }
            go.writeText("go")
            assertPidGone(backend, started + SECONDS.toNanos(3))
        }
    }

    @Test fun httpBackendFailureSurfacesEvenAfterA200Response() {
        val e = assertThrows(java.io.IOException::class.java) {
            fakeBackend("""
                import sys
                sys.stdout.write('Content-Type: text/plain\r\n\r\napparently successful')
                sys.stderr.write('fixture diagnostic after CGI headers\n')
                sys.exit(42)
            """).use { server ->
                assertEquals(200 to "apparently successful", readBackendResponse(server))
            }
        }
        assertTrue(e.toString(), e.message!!.contains("fixture failed"))
        assertTrue(e.cause.toString(), e.cause!!.message!!.contains("exited 42: fixture diagnostic after CGI headers"))
    }

    @Test fun httpBackendFailureBeforeHeadersReturns500WithADiagnosticAtClose() {
        val e = assertThrows(java.io.IOException::class.java) {
            fakeBackend("""
                import sys
                sys.stderr.write('fixture diagnostic before CGI headers\n')
                sys.exit(43)
            """).use { server ->
                assertEquals(500 to "", readBackendResponse(server))
            }
        }
        assertTrue(e.cause.toString(), e.cause!!.message!!.contains("exited 43: fixture diagnostic before CGI headers"))
    }

    @Test fun explicitCgiErrorStatusIsNotABackendFailure() {
        fakeBackend("""
            import sys
            sys.stdout.write('Status: 404 Not Found\r\nContent-Type: text/plain\r\n\r\nnot found')
            sys.stderr.write('fixture CGI rejection\n')
            sys.exit(1)
        """).use { server ->
            assertEquals(404 to "not found", readBackendResponse(server))
        }
    }

    @Test fun fixtureLimitsHaveDistinctErrors() {
        fakeBackend("raise AssertionError('oversize requests must not start a backend')").use { server ->
            backendSocket(server, "POST", "Content-Length: 33554433\r\n").use { socket ->
                assertTrue(socket.getInputStream().bufferedReader().readLine().contains(" 413 "))
            }
            val compressed = ByteArrayOutputStream().apply {
                java.util.zip.GZIPOutputStream(this).use { gzip ->
                    val chunk = ByteArray(1024 * 1024)
                    repeat(32) { gzip.write(chunk) }
                    gzip.write(0)
                }
            }.toByteArray()
            backendSocket(server, "POST", "Content-Encoding: gzip\r\nContent-Length: ${compressed.size}\r\n", compressed).use {
                assertTrue(it.getInputStream().bufferedReader().readLine().contains(" 413 "))
            }
        }
        val e = assertThrows(FixtureSizeLimitException::class.java) {
            GitProcess.exec(null, listOf("python3", "-I", "-c", "import sys; sys.stdout.buffer.write(bytes(67108865))"))
        }
        assertEquals("Fixture subprocess stdout exceeded 67108864 bytes", e.message)
    }

    @Test fun missingReceiveRepositoryStillChecksReaderAccessAndCountsAdvertisements() {
        GitTestServer(tmp.newFolder()).use { server ->
            val base = server.httpUrl("absent")
            fun request(user: String, password: String, post: Boolean): Int {
                val path = if (post) "/git-receive-pack" else "/info/refs?service=git-receive-pack"
                val conn = java.net.URI(base + path).toURL().openConnection() as java.net.HttpURLConnection
                conn.requestMethod = if (post) "POST" else "GET"
                conn.setRequestProperty("Authorization", "Basic " + java.util.Base64.getEncoder()
                    .encodeToString("$user:$password".toByteArray()))
                try { return conn.responseCode } finally { conn.disconnect() }
            }
            assertEquals(403, request(GitTestServer.READER, GitTestServer.READER_PASSWORD, false))
            assertEquals(403, request(GitTestServer.READER, GitTestServer.READER_PASSWORD, true))
            assertEquals(404, request(GitTestServer.WRITER, GitTestServer.WRITER_PASSWORD, false))
            assertEquals(2, server.pushSessions)
        }
    }

    @Test fun receiveAdvanceReapsItsSilentGitHelper() {
        GitTestServer(tmp.newFolder()).use { server ->
            val site = SiteRepoBuilder.build(server.root, "site")
            val hook = site.dir.resolve("hooks/reference-transaction")
            hook.parentFile.mkdirs()
            hook.writeText("#!/bin/sh\nprintf '%s' \"$$\" > helper.pid\nexec sleep 60\n")
            assertTrue(hook.setExecutable(true, true))
            server.advanceBeforeEachPush = true
            val conn = java.net.URI(server.httpUrl("site") + "/info/refs?service=git-receive-pack")
                .toURL().openConnection() as java.net.HttpURLConnection
            conn.setRequestProperty("Authorization", backendAuthorization())
            conn.readTimeout = 6000
            try {
                assertEquals(504, conn.responseCode)
                assertFalse(pidAlive(site.dir.resolve("helper.pid").readText().toLong()))
            } finally { conn.disconnect() }
        }
    }

    private val silentBackend = """
        import os, pathlib, sys, time
        pathlib.Path(sys.argv[1]).write_text(str(os.getpid()))
        time.sleep(60)
    """

    private fun fakeBackend(script: String, vararg args: String): GitTestServer {
        val root = tmp.newFolder()
        GitProcess.run(null, "init", "-q", "--bare", "--template=", root.resolve("site.git").path)
        return GitTestServer(root, listOf("python3", "-I", "-c", script.trimIndent(), *args))
    }

    private fun backendAuthorization(): String = "Basic " + java.util.Base64.getEncoder().encodeToString(
        "${GitTestServer.WRITER}:${GitTestServer.WRITER_PASSWORD}".toByteArray(),
    )

    private fun readBackendResponse(server: GitTestServer): Pair<Int, String> {
        val conn = java.net.URI.create(server.httpUrl("site") + "/info/refs?service=git-upload-pack")
            .toURL().openConnection() as java.net.HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 5_000
        conn.readTimeout = 6_000
        conn.setRequestProperty("Authorization", backendAuthorization())
        try {
            val status = conn.responseCode
            val body = (if (status >= 400) conn.errorStream else conn.inputStream)?.use { it.readAllBytes().decodeToString() }.orEmpty()
            return status to body
        } finally {
            conn.disconnect()
        }
    }

    private fun backendSocket(
        server: GitTestServer, method: String = "GET", extraHeaders: String = "", body: ByteArray = ByteArray(0),
    ): java.net.Socket {
        val endpoint = if (method == "GET") "info/refs?service=git-upload-pack" else "git-upload-pack"
        val socket = java.net.Socket("127.0.0.1", server.httpPort)
        try {
            socket.soTimeout = 6_000
            val headers = "$method /site.git/$endpoint HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
                "Authorization: ${backendAuthorization()}\r\nConnection: close\r\n$extraHeaders\r\n"
            socket.getOutputStream().apply { write(headers.toByteArray()); write(body); flush() }
            return socket
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }

    private fun awaitFixturePid(file: File): Long {
        val until = System.nanoTime() + SECONDS.toNanos(3)
        while (System.nanoTime() < until) {
            if (file.isFile) file.readText().toLongOrNull()?.let { return it }
            Thread.sleep(10)
        }
        error("Backend did not write ${file.name}")
    }

    private fun pidAlive(pid: Long): Boolean = ProcessHandle.of(pid).isPresent

    private fun assertPidGone(pid: Long, deadline: Long) {
        while (pidAlive(pid) && System.nanoTime() < deadline) Thread.sleep(10)
        assertFalse("Backend $pid was not reaped by its deadline", pidAlive(pid))
    }
}
