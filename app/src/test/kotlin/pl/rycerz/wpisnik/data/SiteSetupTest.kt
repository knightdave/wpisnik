package pl.rycerz.wpisnik.data

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import pl.rycerz.wpisnik.OfflinePublisher
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.CheckResult
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.GitProcess
import pl.rycerz.wpisnik.core.git.GitTestServer
import pl.rycerz.wpisnik.core.git.GitTransfer
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.LfsTarget
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.SiteRepoBuilder
import pl.rycerz.wpisnik.core.git.SshKeys
import pl.rycerz.wpisnik.core.git.SyncResult
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.site.folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.PostFiles
import pl.rycerz.wpisnik.outbox.Outbox
import pl.rycerz.wpisnik.outbox.OutboxActions
import pl.rycerz.wpisnik.RecordingScheduler
import pl.rycerz.wpisnik.workedExample
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.time.OffsetDateTime
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator

class SiteSetupTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout.seconds(180)
    private lateinit var server: GitTestServer
    private val key = SshKeys.generateEd25519("t")
    private lateinit var keys: HostKeyStore
    private val sites by lazy { SiteStore(File(tmp.root, "site")) }
    private val auth get() = Auth.SshKey(key.privateKey.copyOf())

    @Before fun setUp() {
        server = GitTestServer(tmp.newFolder("srv"))
        SiteRepoBuilder.build(server.root, "site")
        server.authorize(key.publicLine)
        keys = HostKeyStore(File(tmp.root, "host-keys.json"))
    }

    @After fun tearDown() = server.close()

    private fun setup() = SiteSetup(sites, keys)
    private fun gens() = File(tmp.root, "site/gen").list()?.sorted() ?: emptyList()
    private fun site(r: ConnectOutcome.Ready) = Site(
        r.address.url, null, r.profile, resolvedBranch = r.branch, generation = r.generation,
    )
    private fun ssh(repo: String = "site") = RemoteAddress.parse(server.sshUrl(repo))!!
    private fun pinServer() {
        val r = setup().connect(ssh(), auth) as ConnectOutcome.TrustNeeded
        assertEquals(HostKeyStore.PinResult.PINNED, keys.pin(r.challenge))
    }

    @Test fun connectedFolderUsesTheParentPinAfterRestart() {
        pinServer()
        SiteRepoBuilder.build(server.root, "writing", withSubmodule = true)
        val photo = ByteArray(170000) { (it % 211).toByte() }
        server.commitDirect("writing", "media/pier.jpg", photo)
        val body = "---\ntitle: Fog\ndate: 2026-03-19\n---\n\nSeawall\n\n![Pier](/media/pier.jpg)\n".encodeToByteArray()
        val pin = server.commitDirect("writing", "posts/fog.md", body)
        val tip = server.commitDirect("writing", "posts/fog.md", "Newer".encodeToByteArray())
        val config = "[submodule \"Writing\"]\n path = writing\n url = ../writing.git\n"
        val previous = server.commitDirect("site", ".gitmodules", config.encodeToByteArray())
        val env = mapOf("GIT_INDEX_FILE" to tmp.root.resolve("pin-index").absolutePath)
        fun index(vararg args: String) = GitProcess.text(server.root.resolve("site.git"), *args, env = env)
        index("read-tree", previous)
        index("update-index", "--add", "--cacheinfo", "160000,$pin,writing")
        val base = index("commit-tree", index("write-tree"), "-p", previous, "-m", "Select posts")
        index("update-ref", "refs/heads/main", base, previous)

        val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val dir = tmp.newFolder("credentials")
        fun access() = CredentialStore(dir) { aes }
        fun records(enabled: Boolean) = SiteStore(File(tmp.root, "site"), {}, credentials = access(), childFolders = enabled)
        val store = records(true)
        val setup = SiteSetup(store, keys)
        val root = setup.connectWithKey(ssh(), auth, null) {} as ConnectOutcome.Ready
        assertEquals(listOf("writing"), root.links)
        val parent = site(root).copy(credentialId = root.credentialId)
        val module = store.mapping(parent, "writing/posts")
        val request = ChildRequest(parent, module, module.destination(), true)
        fun transfer() = SetupDownload({ _, _ -> fail("Unexpected download") }, {})
        assertEquals(ConnectOutcome.Failed, SiteSetup(records(false), keys).connectChild(request, null, transfer()))
        val ready = setup.connectChild(request, null, transfer()) as ConnectOutcome.Ready
        val child = checkNotNull(ready.child)
        assertEquals(pin, child.pin)
        assertEquals(tip, child.tip)
        assertNotEquals(parent.credentialId, child.credentialId)
        assertEquals(1, ready.counts["writing/posts"])
        assertTrue(ready.links.single().startsWith("writing/"))
        val posts = ready.profile.folders.single { it.path == "writing/posts" }.copy(listed = true)
        val profile = parent.profile.copy(folders = listOf(posts), media = MediaRule("writing/media", "/media", "sha256-sharded"))
        val next = parent.copy(profile = profile, children = listOf(child))
        val disabled = records(false)
        assertFalse(disabled.create(next))
        assertFalse(disabled.create(parent.copy(profile = profile)))
        assertFalse(disabled.canChoose(parent, listOf("writing/posts")))
        assertTrue(disabled.canChoose(parent, listOf("writing2/posts")))
        assertFalse(store.adoptFolders(null, next) { false })
        assertNull(store.load())
        assertFalse(store.adoptFolders(null, next.copy(profile = profile.copy(
            media = profile.media.copy(folder = ready.links.single()),
        ))) { true })
        assertTrue(store.adoptFolders(null, next) { true })

        val cold = records(true)
        cold.sweep()
        val initial = checkNotNull(cold.load())
        assertEquals(next, initial)
        fun posts(site: Site) = PostCache(File(cold.generationDir(site), "post-cache.json"))
        val before = posts(initial)
        val path = "writing/posts/fog.md"
        // A larger parent download must retain the posts at their saved folder pins.
        fun rebuild(): ConnectOutcome.Ready {
            val parentAuth = access().auth(initial)
            val rebuilt = try {
                SiteSetup(cold, keys).rebuild(initial, parentAuth, transfer()) {}
            } finally {
                parentAuth.erase()
            }
            assertTrue(rebuilt is ConnectOutcome.Ready)
            return rebuilt as ConnectOutcome.Ready
        }
        val stage = rebuild()
        val projection = posts(initial.copy(generation = stage.generation))
        assertEquals(path, projection.search("Seawall").single().path)
        cold.discardStaged(stage)
        assertEquals(initial, cold.load())
        cold.open(initial, access().auth(initial), keys).use { before.update(it, profile) }
        assertEquals(path, before.search("Seawall").single().path)
        val box = Outbox(tmp.newFolder("outbox")) { 0L }
        val reader = PostReader(cold, box, keys, tmp.root) { error("Parent login used for a child photo") }
        val opened = reader.open(initial, path, Publishers.blobId(body))
        val revision = checkNotNull(box.revisions.open(opened))
        assertEquals(path, revision.post.entry.path)
        assertArrayEquals(photo, reader.photo(initial, revision, "writing/media/pier.jpg"))

        // A pin move invalidates only this repository. Parent drafts still have a home.
        index("update-index", "--cacheinfo", "160000,$tip,writing")
        val moved = index("commit-tree", index("write-tree"), "-p", base, "-m", "New version")
        index("update-ref", "refs/heads/main", moved, base)
        val replacementSite = rebuild()
        assertTrue(cold.adoptDownload(initial, replacementSite) { true })
        val original = checkNotNull(cold.load())
        assertEquals(initial.copy(generation = replacementSite.generation), original)
        assertEquals(moved, cold.savedTip(original))
        val cache = posts(original)
        assertEquals(path, cache.search("Seawall").single().path)
        cold.open(original, access().auth(original), keys).use {
            assertThrows(ChildChanged::class.java) { cache.update(it, profile) }
        }
        val actions = OutboxActions(box, cold, { cache }, RecordingScheduler()) { OffsetDateTime.now() }
        val draft = PostDraft("Low water", "posts")
        assertNotNull(actions.saveDraft(null, draft))
        assertNotNull(actions.saveDraft(null, draft.copy(folder = "writing/posts")))
        assertEquals(listOf("writing"), cold.unconnectedLinks(original))
        val now = cold.mapping(original, path)
        fun reuse(site: Site) = ChildRequest(site, now, now.destination(), false, useSavedAccess = true)
        // The site now trusts a different key at this endpoint. The folder still has its own pin.
        val known = HostKeyOffer("127.0.0.1", server.sshPort, "ssh-ed25519", server.hostKeyFingerprint)
        val changedKey = known.copy(fingerprint = "SHA256:" + "C".repeat(43))
        keys.trustForTest(changedKey)
        val savedAccess = reuse(original)
        var accepted = 0
        val probeKey = SiteSetup(cold, keys) { _, _, trust ->
            object : Publisher by OfflinePublisher {
                override fun check(transfer: GitTransfer): CheckResult {
                    if (!trust.accept(changedKey)) throw GitError.HostKeyRejected(changedKey)
                    accepted++
                    return CheckResult("main", listOf("main"), canPush = false, filterSupported = true)
                }
            }
        }
        val warning = probeKey.connectChild(savedAccess, null, transfer())
        assertEquals(0, accepted)
        assertTrue(warning is ConnectOutcome.FolderKey)
        val firstKey = warning as ConnectOutcome.FolderKey
        assertEquals(known.fingerprint, firstKey.saved)
        assertEquals(changedKey, firstKey.challenge.offered)
        assertEquals(HostKeyStore.PinResult.STALE, keys.pin(firstKey.challenge))
        assertEquals(ConnectOutcome.Failed, probeKey.connectChild(reuse(original), null, transfer(), firstKey))
        // A more recent observation invalidates the question even if the global pin is unchanged.
        assertTrue(keys.accept(changedKey))
        val currentKey = probeKey.connectChild(savedAccess, null, transfer(), firstKey) as ConnectOutcome.FolderKey
        assertEquals(0, accepted)
        assertEquals(ConnectOutcome.ReadOnly, probeKey.connectChild(savedAccess, null, transfer(), currentKey))
        assertEquals(1, accepted)
        assertEquals(original, cold.load())
        keys.trustForTest(known)
        server.git("writing", "config", "uploadpack.allowFilter", "false")
        var requests = 0
        val approved = SetupDownload({ choice, branch ->
            assertEquals("main", branch)
            requests++
            choice.approve()
        }, {})
        val recheck = SiteSetup(cold, keys)
        val refreshed = recheck.connectChild(reuse(original), null, approved) as ConnectOutcome.Ready
        assertEquals(1, requests)
        val replacement = checkNotNull(refreshed.child)
        assertTrue(replacement.fullTip)
        assertEquals(tip, replacement.pin)
        assertNotEquals(child.generation, replacement.generation)
        assertNotEquals(child.credentialId, replacement.credentialId)
        val saved = original.copy(children = listOf(replacement))
        assertTrue(cold.adoptFolders(original, saved) { true })
        assertFalse(cold.childDir(original, child).exists())
        assertThrows(CredentialsUnreadable::class.java) { cold.childAuth(original, child) }
        cold.open(saved, access().auth(saved), keys).use { assertEquals("Newer", it.read(path)!!.decodeToString()) }
        val remembered = recheck.connectChild(reuse(saved), null, transfer()) as ConnectOutcome.Ready
        cold.discardStaged(remembered)
        assertEquals(saved, cold.load())

        val absent = server.commitDirect("site", ".gitmodules", (config + " branch = missing\n").encodeToByteArray())
        cold.open(saved, access().auth(saved), keys).use { assertEquals(absent, it.sync().tip) }
        val missing = cold.mapping(saved, path)
        assertEquals(ConnectOutcome.MissingBranch, SiteSetup(cold, keys).connectChild(
            ChildRequest(saved, missing, missing.destination(), true), null, transfer(),
        ))

        server.commitDirect("site", ".gitmodules", config.replace("../writing.git", "https://other.example.org/writing.git").encodeToByteArray())
        cold.open(saved, access().auth(saved), keys).use {
            it.sync()
            assertThrows(ChildChanged::class.java) { cache.update(it, profile) }
        }
        assertEquals(path, cache.search("Seawall").single().path)
        assertFalse(cold.adoptFolders(saved, saved) { true })

        // A new host cannot see the previous slot, even while the old saved site is still readable.
        val changed = cold.mapping(saved, path)
        val remote = changed.destination()
        assertThrows(IllegalArgumentException::class.java) { ChildRequest(saved, changed, remote, true) }
        val fresh = ChildRequest(saved, changed, remote, false)
        val separate = Auth.Password("writer", "example".toCharArray())
        var probes = 0
        val probe = SiteSetup(cold, keys) { _, target, _ ->
            assertTrue(target.auth === separate)
            assertEquals(remote.url, target.url)
            probes++
            object : Publisher by OfflinePublisher {
                override fun check(transfer: GitTransfer) =
                    CheckResult("main", listOf("main"), canPush = true, filterSupported = false)
            }
        }
        var asked = false
        val download = SetupDownload({ choice, branch ->
            assertEquals("main", branch)
            cold.lease().release()
            asked = true
            choice.cancel()
        }, {})
        assertEquals(ConnectOutcome.Failed, probe.connectChild(fresh, separate, download))
        assertTrue(asked)
        assertEquals(1, probes)
        assertEquals(saved, cold.load())
        cold.childAuth(saved, replacement).erase()
        val parentOnly = saved.copy(profile = parent.profile, children = emptyList())
        assertTrue(cold.adoptFolders(saved, parentOnly) { true })
        assertEquals(parentOnly, cold.load())
        assertFalse(cold.childDir(saved, replacement).exists())
        assertThrows(CredentialsUnreadable::class.java) { cold.childAuth(saved, replacement) }
        access().auth(parentOnly).erase()
    }

    @Test fun firstConnectAsksForTrustThenReadsTheSite() {
        val first = setup().connect(ssh(), auth) as ConnectOutcome.TrustNeeded
        val shown = first.challenge
        assertEquals(HostKeyOffer("127.0.0.1", server.sshPort, "ssh-ed25519", server.hostKeyFingerprint), shown.offered)
        assertEquals(HostKeyStore.Verdict.Unknown, shown.previous)
        assertEquals(emptyList<String>(), gens())
        assertEquals(HostKeyStore.PinResult.PINNED, keys.pin(shown))

        val refs = server.git("site", "show-ref")
        val stages = mutableListOf<SetupStage>()
        val r = setup().connect(ssh(), auth) { stages += it } as ConnectOutcome.Ready
        assertEquals(listOf(SetupStage.CONNECTING, SetupStage.READING), stages)
        assertEquals("main", r.branch)
        assertEquals("astro", r.profile.generator)
        assertEquals("src/content/post", r.profile.defaultFolder)
        assertEquals(mapOf("src/content/post" to SiteRepoBuilder.POSTS), r.counts)
        assertEquals(listOf("public/media"), r.mediaDirs)
        assertFalse(r.profile.folders.any { it.path.startsWith("docs") })
        assertEquals("plain iso-z", r.profile.folder("src/content/post").template.first { it.kind == "date" }.style)
        assertEquals(refs, server.git("site", "show-ref"))
    }

    @Test fun unknownKeyOnServerIsKeyNotOnServer() {
        pinServer()
        assertEquals(ConnectOutcome.KeyNotOnServer, setup().connect(ssh(), Auth.SshKey(SshKeys.generateEd25519("x").privateKey)))
    }

    @Test fun readOnlyKeyIsReadOnly() {
        pinServer()
        val ro = SshKeys.generateEd25519("ro")
        server.authorize(ro.publicLine, readOnly = true)
        SiteRepoBuilder.build(server.root, "limited", allowFilter = false)
        for (repo in listOf("site", "limited")) {
            assertEquals(ConnectOutcome.ReadOnly, setup().connect(ssh(repo), Auth.SshKey(ro.privateKey)))
        }
        assertEquals(emptyList<String>(), gens())
    }

    @Test fun wrongPasswordIsSignInRefused() {
        val http = RemoteAddress(server.httpUrl("site"), RemoteAddress.Kind.HTTPS, "127.0.0.1", server.httpPort, "site")
        val password = Auth.Password(GitTestServer.WRITER, "wrong".toCharArray())
        assertEquals(ConnectOutcome.SignInRefused, setup().connect(http, password))
        val untrusted = SiteSetup(sites, keys) { _, _, _ ->
            throw GitError.Unexpected(IOException(javax.net.ssl.SSLHandshakeException("SENTINEL")))
        }
        assertEquals(ConnectOutcome.SecureConnectionFailed, untrusted.connect(http, password))
    }

    @Test fun missingRepositoryIsNotFound() {
        pinServer()
        assertEquals(ConnectOutcome.NotFound, setup().connect(ssh("nope"), auth))
    }

    @Test fun serverWithoutFilterIsNoFilter() {
        pinServer()
        SiteRepoBuilder.build(server.root, "nofilter", allowFilter = false)
        val address = ssh("nofilter")
        assertEquals(ConnectOutcome.NoFilter, setup().connect(address, auth))
        assertEquals(emptyList<String>(), gens())

        var received = 0L
        var probes = 0
        val probe = SiteSetup(sites, keys) { _, _, _ ->
            object : Publisher by OfflinePublisher {
                override fun check(transfer: GitTransfer): CheckResult {
                    probes++
                    return CheckResult("main", listOf("main"), canPush = true, filterSupported = false)
                }
            }
        }
        fun download(connection: SiteSetup, answer: (SetupDownload) -> Unit): ConnectOutcome {
            val choice = SetupDownload(ask = { request, branch ->
                assertEquals("main", branch)
                // No live publisher or permit is held while a person decides.
                sites.lease().release()
                answer(request)
            }, progress = { received = it })
            return connection.connect(address, auth, download = choice)
        }
        assertEquals(ConnectOutcome.Failed, download(probe) { it.cancel() })
        assertEquals(emptyList<String>(), gens())
        assertEquals(ConnectOutcome.Failed, download(probe) {
            assertTrue(sites.clear())
            it.approve()
        })
        assertEquals(2, probes)
        assertEquals(0L, received)
        val ready = download(setup()) { it.approve() } as ConnectOutcome.Ready
        assertTrue(received > 0)
        val saved = site(ready)
        assertTrue(sites.create(saved))
        val again = SiteStore(File(tmp.root, "site"))
        again.open(again.load()!!, auth, keys).use { assertFalse(it.syncSaved().filtered) }
    }

    @Test fun closedPortIsNoConnection() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val address = RemoteAddress.parse("ssh://git@127.0.0.1:$port/site.git")!!
        assertEquals(ConnectOutcome.NoConnection, setup().connect(address, auth))
    }

    @Test fun largePostDoesNotStopSetup() {
        pinServer()
        val big = ("---\ntitle: \"Huge\"\npublishDate: 2026-02-01T10:00:00Z\n---\n\n" + "word ".repeat(30_000)).toByteArray()
        server.commitDirect("site", "src/content/post/huge.md", big)
        server.commitDirect("site", "src/content/post/huge.mdx", big)
        server.commitDirect("site", "static/photos/deep/large.webp", big)
        server.commitDirect("site", "static/robots.txt", "User-agent: *\n".toByteArray())
        val r = setup().connect(ssh(), auth) as ConnectOutcome.Ready
        assertEquals(mapOf("src/content/post" to SiteRepoBuilder.POSTS + 2), r.counts)
        assertEquals("plain iso-z", r.profile.folder("src/content/post").template.first { it.kind == "date" }.style)
        assertEquals(listOf("public/media", "static/photos"), r.mediaDirs)
        assertTrue(sites.create(site(r)))
        sites.open(site(r), auth, keys).use {
            assertThrows(GitError.NotLocal::class.java) { it.read("src/content/post/huge.md") }
        }
    }

    @Test fun clearWaitsForARunningSetupAndItsReadyCannotBeAdoptedAfterward() {
        pinServer()
        val checking = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val latched = SiteSetup(sites, keys) { dir, remote, trust ->
            val publisher = Publishers.open(dir, remote, trust)
            object : Publisher by publisher {
                override fun check(): CheckResult {
                    checking.countDown()
                    if (!proceed.await(10, SECONDS)) error("the test never released the check")
                    return publisher.check()
                }
            }
        }
        val pool = Executors.newCachedThreadPool()
        try {
            val attempt = pool.submit(Callable { latched.connect(ssh(), auth) })
            assertTrue(checking.await(10, SECONDS))
            val generation = File(tmp.root, "site/gen").listFiles()!!.single()
            val cleared = pool.waitingForThePermit { sites.clear() }
            assertTrue(File(generation, "repo").isDirectory)
            proceed.countDown()
            val ready = attempt.get(60, SECONDS) as ConnectOutcome.Ready
            assertEquals(generation.name, ready.generation)
            assertTrue(cleared.get(10, SECONDS))
            assertFalse(generation.exists())
            assertFalse(sites.create(site(ready)))
            assertNull(sites.load())
            // A setup made after the clear is adopted as usual.
            val fresh = setup().connect(ssh(), auth) as ConnectOutcome.Ready
            assertTrue(sites.create(site(fresh)))
        } finally {
            proceed.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun aSetupCancelledWhileQueuedNeverStarts() {
        val stored = Site(server.sshUrl("site"), null, workedExample)
        assertTrue(sites.save(stored))
        val idle = OfflinePublisher
        val factoryCalls = AtomicInteger()
        val cancelled = AtomicBoolean(false)
        val queued = SiteSetup(sites, keys) { dir, remote, trust ->
            factoryCalls.incrementAndGet()
            Publishers.open(dir, remote, trust)
        }
        val pool = Executors.newCachedThreadPool()
        try {
            val user = sites.open(stored, auth, keys) { _, _, _ -> idle }
            val attempt = pool.waitingForThePermit {
                // The caller abandons the attempt through its stage callback, as the setup screen does once it is cancelled.
                queued.connect(ssh(), auth) { if (cancelled.get()) throw CancellationException("SENTINEL") }
            }
            cancelled.set(true)
            user.close()
            assertEquals(ConnectOutcome.Failed, attempt.get(10, SECONDS))
            assertEquals(0, factoryCalls.get())
            assertEquals(emptyList<String>(), gens())
            pool.submit(Callable { sites.open(stored, auth, keys) { _, _, _ -> idle } }).get(10, SECONDS).close()
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun changedKeyIsReportedWithBothFingerprints() {
        val fake = HostKeyOffer("127.0.0.1", server.sshPort, "ssh-ed25519", "SHA256:" + "A".repeat(43))
        keys.trustForTest(fake)
        val r = setup().connect(ssh(), auth) as ConnectOutcome.KeyChanged
        assertEquals(fake, r.pinned)
        assertEquals(fake.copy(fingerprint = server.hostKeyFingerprint), r.offered)
        assertEquals(r.challenge, keys.challenge(r.offered))
        assertEquals(emptyList<String>(), gens())
    }

    @Test fun attemptsWorkInTheirOwnGenerationAndTheRecordSelectsOne() {
        pinServer()
        val r1 = setup().connect(ssh(), auth) as ConnectOutcome.Ready
        assertTrue(sites.create(site(r1)))
        val g1 = sites.generationDir(sites.load()!!)
        fun snapshot() = g1.walk().filter { it.isFile }.associate { it.relativeTo(g1).path to it.readBytes().toList() }
        val before = snapshot()

        assertEquals(ConnectOutcome.NotFound, setup().connect(ssh("nope"), auth))
        assertEquals(listOf(g1.name), gens())
        val cancelled = setup().connect(ssh(), auth) {
            if (it == SetupStage.READING) throw CancellationException("SENTINEL")
        }
        assertEquals(ConnectOutcome.Failed, cancelled)
        assertEquals(listOf(g1.name), gens())
        val r2 = setup().connect(ssh(), auth) as ConnectOutcome.Ready
        assertNotEquals(r1.generation, r2.generation)
        assertEquals(before, snapshot())
        SiteStore(File(tmp.root, "site")).sweep()
        assertEquals(listOf(g1.name), gens())
    }

    @Test fun importedKeyPublishesOnlyAfterAdoptionAndReopensWithoutTheOriginalFile() {
        pinServer()
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val dir = tmp.newFolder("credentials")
        fun access() = CredentialStore(dir) { aes }
        fun records() = SiteStore(File(tmp.root, "site"), {}, credentials = access())
        val old = access().ensureSshKey()
        val previous = Site(ssh().url, null, workedExample, resolvedBranch = "main", generation = sites.newGeneration().name)
        val store = records()
        assertTrue(store.create(previous))
        val setup = SiteSetup(store, keys)
        val refused = Auth.SshKey(old.privateKey)
        try {
            assertEquals(ConnectOutcome.KeyNotOnServer, setup.connectWithKey(ssh(), refused, null) {})
        } finally {
            refused.erase()
        }
        assertEquals(listOf("ssh-key.enc"), dir.list()!!.toList())

        val imported = SshKeys.import(key.privateKey, null) as SshKeys.Imported.Ok
        val candidate = Auth.SshKey(imported.privateKey)
        val ready = try {
            setup.connectWithKey(ssh(), candidate, null) {} as ConnectOutcome.Ready
        } finally {
            candidate.erase()
        }
        val slot = checkNotNull(ready.credentialId)
        val file = File(dir, "$slot.enc")
        assertFalse(file.readBytes().decodeToString().contains("OPENSSH PRIVATE KEY"))
        assertEquals(previous, store.load())
        val current = previous.copy(generation = ready.generation, credentialId = slot)
        assertTrue(store.save(current))

        val cold = records()
        cold.sweep()
        val saved = checkNotNull(cold.load())
        val loaded = access().sshKey(saved) as CredentialStore.KeyRead.Present
        assertEquals(imported.publicLine, loaded.key.publicLine)
        loaded.key.privateKey.fill(0)
        assertThrows(CredentialsUnreadable::class.java) { access().auth(saved.copy(address = ssh("other").url)) }
        cold.open(saved, access().auth(saved), keys).use { publisher ->
            publisher.sync()
            val path = "post.md"
            val change = Change("Publish", mapOf(path to "Hello".encodeToByteArray()), emptySet(),
                mapOf(path to null), OffsetDateTime.parse("2026-03-19T13:00:00Z"))
            val result = publisher.publish(listOf(change), Identity("Ola", "ola@example.org"))
            assertTrue(result is PublishResult.Done)
            assertEquals((result as PublishResult.Done).tip, server.git("site", "rev-parse", "main"))
        }
        assertTrue(file.delete())
        assertThrows(CredentialsUnreadable::class.java) { access().auth(saved) }
    }

    private val queue by lazy { Outbox(tmp.newFolder("queue"), System::nanoTime) }
    private var day = 1L
    private fun rebuild(store: SiteStore = sites, access: (Site) -> Auth = { auth }) =
        CacheRebuild(store, queue, keys, access, CacheSize(threshold = 1)) { day * 86_400_000 }

    @Test fun savedSiteReadsItsPostsOfflineAfterRestart() {
        pinServer()
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val dir = File(tmp.root, "site")
        fun records() = SiteStore(dir, {}, credentials = CredentialStore(dir) { aes })
        val sites = records()
        val saved = site(SiteSetup(sites, keys).connect(ssh(), auth) as ConnectOutcome.Ready)
        assertTrue(sites.create(saved))
        val host = "https://photos.example.org"
        val target = LfsTarget(saved.address, "$host/album", host)
        sites.approvedPhotos(saved, target, null)
        val request = sites.photoRequest(saved, target)!!
        assertTrue(sites.allowPhotos(request, null) { it() })
        val login = Auth.Password("ola", charArrayOf('x'))
        assertTrue(sites.allowPhotos(request, login) { it() })
        val initial = sites.load()!!
        val old = sites.generationDir(initial)
        File(old, "repo/objects/obsolete").writeText("unused")
        val cache = PostCache(File(old, "post-cache.json"))
        var installed: Site? = null
        val work = sites.open(initial, auth, keys).use { p ->
            cache.update(p, initial.profile)
            val result = SyncResult(checkNotNull(p.syncedTip()), true)
            assertNull(rebuild(sites).prepare(initial, result.copy(filtered = false), cache) {})
            checkNotNull(rebuild(sites).prepare(initial, result, cache) { installed = it })
        }
        val rows = cache.posts()
        val before = cache.changes.value
        work(GitTransfer())
        val next = checkNotNull(installed)
        val fresh = sites.generationDir(next)
        assertEquals(initial.copy(generation = fresh.name, rebuiltBytes = CacheSize().measure(fresh)), next)
        assertFalse(old.exists())
        assertFalse(File(fresh, "repo/objects/obsolete").exists())
        assertEquals(before + 1, cache.changes.value)
        assertEquals(next.generation, cache.rebuiltGeneration)
        assertEquals(rows, PostCache(File(fresh, "post-cache.json")).posts())
        server.close()

        val again = records()
        again.sweep()
        val s = again.load()!!
        assertEquals(next, s)
        assertEquals(setOf(host), again.approvedPhotos(s, target, null))
        assertTrue(login.secret.contentEquals(again.photoLogin(s, target)!!.secret))
        assertNull(s.branch)
        assertEquals("main", s.resolvedBranch)
        again.open(s, auth, HostKeyStore(File(tmp.root, "host-keys.json"))).use { p ->
            val posts = PostFiles.of(p.list(PostFiles.prefix("src/content/post")), "src/content/post")
            assertEquals(SiteRepoBuilder.POSTS, posts.size)
            posts.forEach { assertNotNull(it.path, p.read(it.path)) }
        }
    }

    @Test fun aRebuildCannotOverwriteAnInterveningWriteOrRepeatAFailedTransfer() {
        pinServer()
        val saved = site(setup().connect(ssh(), auth) as ConnectOutcome.Ready)
        assertTrue(sites.create(saved))
        val cache = PostCache(File(sites.generationDir(saved), "post-cache.json"))
        val result = SyncResult(server.git("site", "rev-parse", "main"), true)
        fun attempt(during: () -> Unit): GitTransfer {
            day++
            val work = sites.open(saved, auth, keys).use {
                checkNotNull(rebuild().prepare(saved, result, cache) { fail("unexpected adoption") })
            }
            val ran = AtomicBoolean()
            server.afterResponseWrite = {
                if (ran.compareAndSet(false, true)) during()
            }
            val transfer = GitTransfer()
            try {
                work(transfer)
            } finally {
                server.afterResponseWrite = null
            }
            assertTrue(ran.get())
            assertEquals(saved.generation, sites.load()!!.generation)
            assertEquals(listOf(saved.generation), gens())
            assertNull(cache.rebuiltGeneration)
            return transfer
        }

        attempt {
            val id = checkNotNull(queue.saveDraft(null, PostDraft("Write", "src/content/post")))
            assertTrue(queue.discard(id))
        }
        assertTrue(attempt { sites.lease(saved).release() }.cancelled)
        val blocked = File(tmp.root, "site/site.json.tmp")
        attempt {
            assertTrue(blocked.mkdir())
            File(blocked, "keep").writeText("no replace")
        }
        assertTrue(File(blocked, "keep").delete())
        assertTrue(blocked.delete())
        attempt { assertTrue(sites.update { it.copy(author = Identity("Ola", "ola@example.org")) }) }
        assertEquals("Ola", sites.load()!!.author!!.name)
        assertTrue(sites.save(saved))
        server.git("site", "config", "uploadpack.allowFilter", "false")
        attempt {}
        val again = SiteStore(File(tmp.root, "site"))
        again.open(saved, auth, keys).use {
            assertNull(rebuild(again).prepare(saved, result, cache) {})
        }
    }

    @Test fun repairAfterRemoteHeadMoved() {
        pinServer()
        val r = setup().connect(ssh(), auth) as ConnectOutcome.Ready
        assertTrue(sites.create(site(r)))
        server.git("site", "symbolic-ref", "HEAD", "refs/heads/preview")

        val original = site(r)
        val cache = PostCache(File(sites.generationDir(original), "post-cache.json"))
        val work = sites.open(original, auth, keys).use { p ->
            val tip = SyncResult(checkNotNull(p.syncedTip()), true)
            checkNotNull(rebuild().prepare(original, tip, cache) { fail("followed the new default") })
        }
        work(GitTransfer())
        assertEquals(original, sites.load())
        val followed = setup().connect(ssh(), auth, sites.load()!!.branch) as ConnectOutcome.Ready
        assertEquals("preview", followed.branch)
        assertTrue(sites.update { it.copy(generation = followed.generation, resolvedBranch = followed.branch) })
        assertNull(sites.load()!!.branch)
        assertEquals(listOf(followed.generation), gens())
        val pinned = setup().connect(ssh(), auth, "main") as ConnectOutcome.Ready
        assertEquals("main", pinned.branch)
        assertEquals(ConnectOutcome.MissingBranch, setup().connect(ssh(), auth, "renamed"))
    }

    @Test fun aMovedSiteNeedsTheSamePostsAndKeepsItsBranchAndKey() {
        pinServer()
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val access = CredentialStore(tmp.newFolder("credentials")) { aes }
        val store = SiteStore(File(tmp.root, "site"), {}, credentials = access)
        val setup = SiteSetup(store, keys)
        val first = setup.connectWithKey(ssh(), auth, null) {} as ConnectOutcome.Ready
        val saved = site(first).copy(credentialId = first.credentialId)
        assertTrue(store.create(saved))
        for (name in listOf("moved", "other", "old")) {
            assertTrue(File(server.root, "site.git").copyRecursively(File(server.root, "$name.git")))
        }
        val posts = store.open(saved, access.auth(saved), keys).use {
            PostCache(File(store.generationDir(saved), "post-cache.json")).update(it, saved.profile).map { post -> post.path }
        }
        assertTrue(posts.isNotEmpty())

        // Another blog from the same template: only its posts differ.
        val env = mapOf("GIT_INDEX_FILE" to tmp.root.resolve("other-index").absolutePath,
            "GIT_WORK_TREE" to ".")
        fun index(vararg args: String) = GitProcess.text(server.root.resolve("other.git"), *args, env = env)
        index("read-tree", "main")
        for (path in posts) {
            index("update-index", "--add", "--cacheinfo", "100644," + index("rev-parse", "main:$path") + "," + path.replace(".md", "-other.md"))
            index("update-index", "--force-remove", path)
        }
        index("update-ref", "refs/heads/main", index("commit-tree", index("write-tree"), "-m", "Other"))
        assertTrue(posts.none { it in index("ls-tree", "-r", "--name-only", "main").lines() })
        assertEquals(ConnectOutcome.OtherRepository, setup.move(saved, ssh("other"), auth, keep = true, null) {})
        // The site's branch is gone, although the server still has a default one.
        server.git("old", "symbolic-ref", "HEAD", "refs/heads/preview")
        server.git("old", "update-ref", "-d", "refs/heads/main")
        assertEquals(ConnectOutcome.MissingBranch, setup.move(saved, ssh("old"), auth, keep = true, null) {})
        assertEquals(saved, store.load())
        assertEquals(listOf(saved.generation), gens())

        // A newer post, a damaged old copy and a new server whose HEAD names no branch do not stop the move.
        server.commitDirect("moved", "src/content/post/newer.md", "Newer".encodeToByteArray())
        server.git("moved", "symbolic-ref", "HEAD", "refs/heads/master")
        assertTrue(File(store.generationDir(saved), "repo/config").delete())
        val ready = setup.move(saved, ssh("moved"), auth, keep = true, null) {} as ConnectOutcome.Ready
        assertEquals("main", ready.branch)
        assertNotEquals("A saved key belongs to one address", saved.credentialId, ready.credentialId)
        val moved = saved.movedTo(ready.address.url).copy(generation = ready.generation, credentialId = ready.credentialId)
        assertTrue(store.update { moved })
        assertEquals(moved, store.load())
        assertEquals(listOf(ready.generation), gens())
        assertArrayEquals(key.privateKey, (access.auth(moved) as Auth.SshKey).privateKey)
        store.open(moved, access.auth(moved), keys).use {
            it.sync()
            assertTrue(it.list("src/content/post/newer.md").isNotEmpty())
        }

        assertEquals("main", moved.branch)
        assertEquals(saved.address, moved.repository)
        assertEquals(saved.address, moved.movedTo(ssh("other").url).repository)
        assertEquals(saved.address to null, moved.movedTo(saved.address).let { it.address to it.movedFrom })
    }

    @Test fun unexpectedErrorsCarryNoMessage() {
        for (error in listOf(
            IllegalStateException("SENTINEL-detail"), GitError.Unexpected(IOException("receive-pack probe: SENTINEL exit=1")),
            GitError.PushRefused("SENTINEL"), GitError.NotLocal("SENTINEL.md"),
        )) {
            val r = SiteSetup(sites, keys) { _, _, _ -> throw error }.connect(ssh(), auth)
            assertEquals(error.javaClass.simpleName, ConnectOutcome.Failed, r)
            assertFalse(r.toString().contains("SENTINEL"))
        }
        assertEquals(emptyList<String>(), gens())

        pinServer()
        val closeFails = SiteSetup(sites, keys) { dir, remote, trust ->
            val publisher = Publishers.open(dir, remote, trust)
            object : Publisher by publisher {
                override fun close() {
                    publisher.close()
                    throw IOException("SENTINEL")
                }
            }
        }
        assertEquals(ConnectOutcome.Failed, closeFails.connect(ssh(), auth))
        assertEquals(emptyList<String>(), gens())
    }

    @Test fun aSupersededSightingIsFailed() {
        val b = HostKeyOffer("127.0.0.1", 1, "ssh-ed25519", "SHA256:" + "B".repeat(43))
        val c = b.copy(fingerprint = "SHA256:" + "C".repeat(43))
        val r = SiteSetup(sites, keys) { _, _, trust ->
            trust.accept(b)
            trust.accept(c)
            throw GitError.HostKeyRejected(b)
        }.connect(ssh(), auth)
        assertEquals(ConnectOutcome.Failed, r)
        assertEquals(HostKeyStore.Verdict.Unknown, keys.verdict(b))

        val pinnedMeanwhile = SiteSetup(sites, keys) { _, _, _ ->
            keys.trustForTest(b)
            throw GitError.HostKeyRejected(b)
        }.connect(ssh(), auth)
        assertEquals(ConnectOutcome.Failed, pinnedMeanwhile)
        assertEquals(emptyList<String>(), gens())
    }

    @Test fun sameOfferSeenByAnotherAttemptDoesNotSupplyOurChallenge() {
        val offer = HostKeyOffer("127.0.0.1", 1, "ssh-ed25519", "SHA256:" + "B".repeat(43))
        var original: HostKeyStore.Challenge? = null
        var newer: HostKeyStore.Challenge? = null
        val accepted = mutableListOf<Boolean>()
        val result = SiteSetup(sites, keys) { _, _, trust ->
            accepted += trust.accept(offer)
            original = keys.challenge(offer)
            accepted += keys.accept(offer)
            newer = keys.challenge(offer)
            throw GitError.HostKeyRejected(offer)
        }.connect(ssh(), auth)
        assertEquals(listOf(false, false), accepted)
        assertTrue(requireNotNull(newer).observation > requireNotNull(original).observation)
        assertEquals(ConnectOutcome.Failed, result)
        assertEquals(HostKeyStore.Verdict.Unknown, keys.verdict(offer))
        assertEquals(emptyList<String>(), gens())
    }

    @Test fun redirectKeepsOnlyTheHost() {
        fun via(target: String) = SiteSetup(sites, keys) { _, _, _ ->
            throw GitError.Redirected(target)
        }.connect(ssh(), auth)
        val r = via("https://u:SENTINEL@Other.Example.org:8443/x.git/info/refs?token=SENTINEL")
        assertEquals(ConnectOutcome.Redirected("other.example.org"), r)
        assertFalse(r.toString().contains("SENTINEL"))
        assertEquals(ConnectOutcome.Redirected(null), via("https://exa mple.org/\u0007SENTINEL"))
        assertEquals(ConnectOutcome.Redirected(null), via("/relative"))
        assertEquals(emptyList<String>(), gens())
    }
}
