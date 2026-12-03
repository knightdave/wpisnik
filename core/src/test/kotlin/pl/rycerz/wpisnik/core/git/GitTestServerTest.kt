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
        assertThrows(Exception::class.java) { GitProcess.text(noFilter.dir, "config", "uploadpack.allowFilter") }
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
            val e = assertThrows(Exception::class.java) { GitProcess.run(wt, "push", reader, "HEAD:main") }
            assertTrue(e.message, e.message!!.contains("403"))
            val before = server.reflogCount("site")
            GitProcess.run(wt, "push", writer, "HEAD:main")
            assertEquals(before + 1, server.reflogCount("site"))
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
            assertThrows(Exception::class.java) { mina(server, stranger, "git-upload-pack '/site.git'") }
            assertEquals(127, minaExit(server, key, "sh -c id"))
            assertEquals(127, minaExit(server, key, "git-upload-pack '/nested/../site.git'"))
            Files.createSymbolicLink(server.root.resolve("alias.git").toPath(), site.dir.toPath())
            assertEquals(127, minaExit(server, key, "git-upload-pack '/alias.git'"))
            val ro = SshKeys.generateEd25519("ro")
            server.authorize(ro.publicLine, readOnly = true)
            assertEquals(1, minaExit(server, ro, "git-receive-pack '/site.git'"))
            assertEquals(server.hostKeyFingerprint, minaHostFingerprint(server, key))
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
        withMina(server, key) { _, hostKey -> KeyUtils.getFingerPrint(BuiltinDigests.sha256, hostKey) }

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
}
