package pl.rycerz.wpisnik.devicetest

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import pl.rycerz.wpisnik.core.git.GitProcess
import pl.rycerz.wpisnik.core.git.GitTestServer
import pl.rycerz.wpisnik.core.git.SiteRepoBuilder
import pl.rycerz.wpisnik.core.git.SshKeys

class DeviceChecksTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout.seconds(300)
    private lateinit var server: GitTestServer
    private lateinit var key: SshKeys.Generated
    private lateinit var ppKey: ByteArray
    private lateinit var ppPublic: String
    private var savedHome: String? = null
    private val work get() = File(tmp.root, "files/gate")

    @Before fun setUp() {
        // Simulate CheckActivity's files dir within the already isolated test JVM.
        savedHome = System.getProperty("user.home")
        val home = tmp.newFolder("files", "home")
        System.setProperty("user.home", home.path)
        key = SshKeys.generateEd25519("devicetest")
        val f = File(tmp.root, "pp")
        GitProcess.exec(null, listOf("ssh-keygen", "-q", "-t", "ed25519", "-N", "right horse", "-C", "pp", "-f", f.path))
        ppKey = f.readBytes()
        ppPublic = File(f.path + ".pub").readText().trim().substringBeforeLast(' ')
        server = GitTestServer(tmp.newFolder("srv"))
        SiteRepoBuilder.build(server.root, "site")
        SiteRepoBuilder.build(server.root, "nofilter", allowFilter = false)
        server.authorize(key.publicLine)
        server.authorize(ppPublic)
    }

    @After fun tearDown() {
        try {
            if (::server.isInitialized) server.close()
        } finally {
            val home = savedHome
            if (home == null) System.clearProperty("user.home") else System.setProperty("user.home", home)
        }
    }

    private fun config(fp: String = server.hostKeyFingerprint) = GateConfig(
        server.sshUrl("site"), server.httpUrl("site"), server.httpUrl("nofilter"),
        GitTestServer.WRITER, GitTestServer.WRITER_PASSWORD, fp, SiteRepoBuilder.POSTS, ppKey, ppPublic,
    )

    @Test fun everySharedCheckPassesAgainstRealGit() {
        val out = mutableListOf<String>()
        val log = CheckLog { out += it }
        DeviceChecks.runShared(log, config(), key.privateKey, work)

        val checks = out.filter { it.startsWith("WPISNIK-CHECK ") }
        assertEquals(out.joinToString("\n"), (2..16).toList(), checks.map { it.split(' ')[1].toInt() })
        checks.forEachIndexed { i, line ->
            val number = i + 2
            assertTrue(out.joinToString("\n"), line.startsWith("WPISNIK-CHECK $number PASS ${DeviceChecks.RUN_NAMES[number - 1]}: "))
        }
        assertEquals(17, DeviceChecks.RUN_TOTAL)
        assertEquals(DeviceChecks.RUN_TOTAL, DeviceChecks.RUN_NAMES.size)
        assertEquals(checks, out)
        assertEquals(15, log.passed)
        assertEquals(15, log.total)
        assertTrue(checks[3], "tls-negative: skipped (plain http)" in checks[3])
        assertTrue(checks[9], checks[9].endsWith("pushes=2"))
    }

    @Test fun bodyFieldsCannotSatisfyTheFrontMatterChecks() {
        val post = "---\n---\ntitle: \"Post 01\"\npublishDate: 2026-01-01T10:00:00Z\n---\n"
        server.commitDirect("site", "src/content/post/post-01.md", post.toByteArray())
        val lines = mutableListOf<String>()
        DeviceChecks.runShared(CheckLog(lines::add), config(), key.privateKey, work)
        for (number in listOf(5, 8)) {
            val result = lines.single { it.startsWith("WPISNIK-CHECK $number ") }
            assertTrue(result, " FAIL " in result && "expected title" in result)
        }
    }

    @Test fun missingFixtureImageFailsHttpSync() {
        val checkout = File(tmp.root, "edit")
        GitProcess.run(tmp.root, "clone", "--no-local", File(server.root, "site.git").path, checkout.path)
        val paths = GitProcess.text(checkout, "ls-files", "public/media").lines()
        assertEquals(3, paths.size)
        GitProcess.run(checkout, "rm", "--", paths.first())
        GitProcess.run(checkout, "commit", "-m", "remove one fixture image")
        GitProcess.run(checkout, "push", "origin", "main")
        val lines = mutableListOf<String>()
        DeviceChecks.runShared(CheckLog(lines::add), config(), key.privateKey, work)
        val result = lines.single { it.startsWith("WPISNIK-CHECK 5 ") }
        assertTrue(result, " FAIL " in result && "fixture images" in result)
    }

    @Test fun aWrongHostFingerprintFailsTheHostCheck() {
        val out = mutableListOf<String>()
        val log = CheckLog { out += it }
        DeviceChecks.runShared(log, config(fp = "SHA256:" + "B".repeat(43)), key.privateKey, work)

        assertTrue(out[0], out[0].startsWith("WPISNIK-CHECK 2 FAIL ssh-check: ") && server.hostKeyFingerprint in out[0])
        assertTrue(out.joinToString("\n"), out.any { it.startsWith("WPISNIK-CHECK 12 FAIL second-fetch: ") && "needs check 11" in it })
        assertTrue(log.passed < 15)
        assertEquals(15, log.total)
    }
}
