package pl.rycerz.wpisnik.outbox

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import pl.rycerz.wpisnik.RecordingScheduler
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.GitProcess
import pl.rycerz.wpisnik.core.git.GitTestServer
import pl.rycerz.wpisnik.core.git.GitTransfer
import pl.rycerz.wpisnik.core.git.LfsAccess
import pl.rycerz.wpisnik.core.git.LfsFailure
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.LfsTarget
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.HostKeyTrust
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.Preparation
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.RemoteSpec
import pl.rycerz.wpisnik.core.git.SiteRepo
import pl.rycerz.wpisnik.core.git.SiteRepoBuilder
import pl.rycerz.wpisnik.core.git.SshKeys
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.post.PostFile.Layout
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.data.ChildRequest
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.CredentialStore
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.SetupDownload
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteSetup
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.connect
import pl.rycerz.wpisnik.data.declining
import pl.rycerz.wpisnik.data.connectChild
import pl.rycerz.wpisnik.data.mapping
import pl.rycerz.wpisnik.data.open
import pl.rycerz.wpisnik.data.trustForTest
import pl.rycerz.wpisnik.outbox.OutboxState.NeedsAttention
import pl.rycerz.wpisnik.photos.ImportedPhoto
import java.io.File
import java.time.OffsetDateTime
import javax.crypto.KeyGenerator
import kotlinx.serialization.json.Json

/** The sender against a real repository over SSH, set up and adopted as the app does it. */
class OutboxSenderGitTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout.seconds(180)

    /** Thrown right after a push landed: the process ends before the sender hears of it. */
    private class Death : Error("the process ends here")

    private lateinit var server: GitTestServer
    private lateinit var repo: SiteRepo
    private lateinit var offer: HostKeyOffer
    private lateinit var site: Site
    private val key = SshKeys.generateEd25519("ola@example.org")
    private val second = 1_000_000_000L
    private var now = 7L * 24 * 3600 * second
    private val photoKey by lazy { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
    private val siteDir by lazy { File(tmp.root, "files/sites/main") }
    private val author = Identity("Ola Nowak", "ola@example.org")
    private val layout = Layout("src/content/post", "{slug}.md", false)
    private var wallClock: () -> Long = System::currentTimeMillis
    private val sentAt = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private val rain = "src/content/post/rain-over-the-old-bridge.md"
    private val fog = "src/content/post/fog-over-the-harbour.md"

    private fun post(title: String) = ("---\ntitle: \"$title\"\ndescription: \"$title.\"\npublishDate: 2026-12-02T13:05:12Z\n" +
        "tags: [\"microblog\"]\n---\n\n$title. The square was empty.\n").encodeToByteArray()

    private fun auth() = Auth.SshKey(key.privateKey.copyOf())
    private fun keys() = HostKeyStore(File(siteDir, "host-keys.json"))
    private fun main() = server.git("site", "rev-parse", "main")
    private fun serverBytes(path: String) = GitProcess.run(repo.dir, "cat-file", "blob", "main:$path")

    @Before fun setUp() {
        server = GitTestServer(tmp.newFolder("srv"))
        repo = SiteRepoBuilder.build(server.root, "site")
        server.authorize(key.publicLine)
        offer = HostKeyOffer("127.0.0.1", server.sshPort, "ssh-ed25519", server.hostKeyFingerprint)
        assertTrue(siteDir.mkdirs())
        keys().trustForTest(offer)
        val sites = SiteStore(siteDir)
        val ready = SiteSetup(sites, keys()).connect(RemoteAddress.parse(server.sshUrl("site"))!!, auth()) as ConnectOutcome.Ready
        site = Site(ready.address.url, null, ready.profile, author, ready.branch, ready.generation)
        assertTrue(sites.create(site))
    }

    @After fun tearDown() {
        if (::server.isInitialized) server.close()
    }

    private fun pin(path: String, commit: String): String {
        val env = mapOf("GIT_INDEX_FILE" to tmp.root.resolve("pin-index").absolutePath)
        fun index(vararg args: String) = GitProcess.text(repo.dir, *args, env = env)
        val tip = main()
        index("read-tree", tip)
        index("update-index", "--add", "--cacheinfo", "160000,$commit,$path")
        val next = index("commit-tree", index("write-tree"), "-p", tip, "-m", "Select folder")
        index("update-ref", "refs/heads/main", next, tip)
        return next
    }

    private fun App.selectFolder(path: String = "writing", lfs: Boolean = false, existing: Boolean = false): String {
        SiteRepoBuilder.build(server.root, path)
        if (existing) {
            server.commitDirect(path, savedImage, picture.bytes)
            server.commitDirect(path, rain, originalBytes)
        }
        if (lfs) server.commitDirect(path, ".gitattributes", "*.webp filter=lfs\n".encodeToByteArray())
        val pin = server.git(path, "rev-parse", "main")
        val config = site.children.joinToString("") { "[submodule \"${it.path}\"]\n path = ${it.path}\n url = ${it.declaredUrl}\n" } +
            "[submodule \"$path\"]\n path = $path\n url = ../$path.git\n"
        server.commitDirect("site", ".gitmodules", config.encodeToByteArray())
        pin(path, pin)
        attachFolder(path)
        return pin
    }

    private fun App.attachFolder(path: String) {
        sites.open(site, auth(), keys()).use { it.sync() }
        val module = sites.mapping(site, path)
        val request = ChildRequest(site, module, module.destination(), false)
        val ready = SiteSetup(sites, keys()).connectChild(request, auth(), SetupDownload({ _, _ -> error("download") }, {}))
            as ConnectOutcome.Ready
        val folder = site.profile.folders.single { it.path == layout.folder }.copy(path = "$path/${layout.folder}")
        val next = site.copy(children = site.children.filterNot { it.path == path } + checkNotNull(ready.child),
            profile = site.profile.copy(folders = site.profile.folders.filterNot { it.path == folder.path } +
                folder.copy(listed = true)))
        assertTrue(sites.adoptFolders(site, next) { true })
        site = next
    }

    @Test fun sitePostCanPassAChangedUnrelatedFolderWithoutChangingItsPin() {
        val app = App()
        app.selectFolder()
        val newer = server.commitDirect("writing", "note", byteArrayOf(1))
        val parent = pin("writing", newer)
        app.queue("Rain", rain)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(parent, server.git("site", "rev-parse", "main^"))
        assertEquals(newer, server.git("site", "rev-parse", "main:writing"))
        assertArrayEquals(post("Rain"), serverBytes(rain))
    }

    /** The stores one process holds. A test that simulates a new process makes a new one on the same folders. */
    private inner class App(open: (File, RemoteSpec, HostKeyTrust) -> Publisher = Publishers::open) {
        val outbox = Outbox(File(siteDir, "outbox"), { now }, now = wallClock)
        val sites = SiteStore(siteDir, {}, credentials = CredentialStore(siteDir) { photoKey })
        private val caches = HashMap<String, PostCache>()
        fun cache(site: Site): PostCache =
            caches.getOrPut(site.generation) { PostCache(File(sites.generationDir(site), "post-cache.json")) }
        val sender = OutboxSender(outbox, sites, keys(), { auth() }, ::cache, open) { now += it.toNanos() }

        fun queue(title: String, path: String, queuedAt: String = path): String {
            val draft = PostDraft("$title. The square was empty.\n", layout.folder)
            val id = outbox.saveDraft(null, draft)!!
            val prepared = PostFile.Prepared(layout, path, post(title), "post: $title", title, null)
            assertEquals(QueueResult.Queued(queuedAt), outbox.queue(id, draft, prepared, sentAt, Destination(site.address, "main"), emptyList()))
            return id
        }

        /** A row parked for the user: it keeps its name reserved but is not sent. */
        fun park(id: String) {
            val run = outbox.beginRun()!!
            try {
                outbox.claim(run, 100, Long.MAX_VALUE).single { it.id == id }
                assertTrue(outbox.attention(run, id, Attention.KeyNotOnServer, clearMark = false))
            } finally {
                outbox.endRun(run)
            }
        }

        fun state(id: String) = outbox.items.value.single { it.id == id }.state
    }

    private fun App.queueInFolder(title: String, file: String = "post.md"): String {
        val folder = "writing/${layout.folder}"
        val draft = PostDraft(title, folder)
        val id = outbox.saveDraft(null, draft)!!
        val path = "$folder/$file"
        val prepared = PostFile.Prepared(Layout(folder, "{slug}.md", false), path, post(title), "post: $title", title, null)
        assertEquals(QueueResult.Queued(path), outbox.queue(id, draft, prepared, sentAt,
            Destination(site.address, "main"), emptyList(), children = site.children))
        now += 5 * second
        return id
    }

    @Test fun revertedSiteEditUsingAnUnchangedFolderPhotoIsNotSentAgain() {
        val app = App(dying)
        val plain = site
        val pin = app.selectFolder(existing = true)
        val id = app.existingPost(delete = false, media = sharded.copy(folder = "writing/public/media"))
        val base = main()
        now += 5 * second
        assertThrows(Death::class.java) { app.sender.run() }
        assertTrue("pier" in serverBytes(rain).decodeToString())
        assertEquals(pin, server.git("site", "rev-parse", "main:writing"))
        val reverted = server.commitDirect("site", rain, originalBytes)
        // The site must be released even if this folder is no longer configured.
        assertTrue(app.sites.adoptFolders(site, plain) { true })
        site = plain
        val cold = App()
        assertEquals(SendRun.Finished, cold.sender.run())
        assertEquals(reverted, main())
        assertEquals(NeedsAttention(Attention.OtherDestination), cold.state(id))
        assertTrue(cold.outbox.items.value.single().queued!!.attempted)
        assertTrue(!cold.outbox.discard(id))
        // The site has already moved. Its old tip no longer protects a retry.
        cold.queue("Fog", fog)
        now += 5 * second
        val restart = App()
        assertTrue(restart.outbox.hasReady())
        assertEquals(SendRun.Finished, restart.sender.run())
        assertArrayEquals(post("Fog"), serverBytes(fog))
        assertArrayEquals(originalBytes, serverBytes(rain))
        assertEquals(NeedsAttention(Attention.OtherDestination), restart.state(id))

        // Even a return to the exact original tip cannot erase the observed change.
        server.git("site", "update-ref", "refs/heads/main", base, main())
        val restored = App()
        restored.attachFolder("writing")
        assertTrue(restored.outbox.retry(id, Attention.OtherDestination))
        assertEquals(SendRun.Finished, restored.sender.run())
        assertEquals(base, main())
        assertEquals(NeedsAttention(Attention.OtherDestination), restored.state(id))
    }

    @Test fun aFolderOutageWaitsWithoutBlockingTheSiteOrConflictingWithADependentEdit() {
        var unavailable = true
        val app = App { dir, remote, trust ->
            if (remote.url != site.address && unavailable) {
                unavailable = false
                throw GitError.NoConnection(null)
            }
            Publishers.open(dir, remote, trust)
        }
        val pin = app.selectFolder(existing = true)
        val media = sharded.copy(folder = "writing/public/media")
        val (provider, prepared) = app.queuePicture("A silver mast", media)
        val path = prepared.photos.single().path
        val dependent = app.existingPost(delete = false, media = media,
            extra = "\n![Mast](${path.removePrefix("writing/public")})\n")
        app.queue("Fog", fog)
        now += 5 * second
        assertEquals(SendRun.Retry, app.sender.run())
        assertArrayEquals(post("Fog"), serverBytes(fog))
        assertTrue(app.state(provider) is OutboxState.Waiting)
        assertTrue(app.state(dependent) is OutboxState.Waiting)
        assertEquals(pin, server.git("writing", "rev-parse", "main"))

        server.authorize(key.publicLine, readOnly = true)
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(NeedsAttention(Attention.ReadOnly), app.state(provider))
        assertEquals("writing", app.outbox.items.value.single { it.id == provider }.queued!!.folders!!.problem?.root)
    }

    @Test fun aFolderPasswordThatCannotBeReadIsNotCalledAKey() {
        val app = App()
        app.selectFolder()
        val https = "https://git.example.org/ola/writing.git"
        server.commitDirect("site", ".gitmodules", "[submodule \"writing\"]\n path = writing\n url = $https\n".encodeToByteArray())
        // The store refuses a folder whose access it cannot read, so write the record as a damaged phone would have it.
        site = site.copy(children = site.children.map { it.copy(address = https, declaredUrl = https, fingerprint = null) })
        File(siteDir, "site.json").writeText(Json.encodeToString(site))
        val id = app.queueInFolder("Fog")
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(NeedsAttention(Attention.SignInRefused), app.state(id))
    }

    @Test fun aNewFolderPostUsesTheNextFreeNameBeforeItsFirstPush() {
        val interrupted = App(dyingBeforeThePush)
        interrupted.selectFolder(existing = true)
        val ordinary = interrupted.queue("Fog", fog)
        now += 5 * second
        assertThrows(Death::class.java) { interrupted.sender.run() }
        val app = App()
        app.park(ordinary)
        app.queueInFolder("Rain", rain.substringAfterLast('/'))
        assertEquals(SendRun.Finished, app.sender.run())
        // A successful push on this base proves the earlier site post did not land.
        val waiting = app.outbox.items.value.single()
        assertEquals(ordinary, waiting.id)
        assertTrue(!waiting.queued!!.attempted)
        assertTrue(app.outbox.discard(ordinary))
        val writing = server.root.resolve("writing.git")
        assertArrayEquals(originalBytes, GitProcess.run(writing, "cat-file", "blob", "main:$rain"))
        assertArrayEquals(post("Rain"), GitProcess.run(writing, "cat-file", "blob",
            "main:${rain.removeSuffix(".md")}-2.md"))
        assertEquals(server.git("writing", "rev-parse", "main"), server.git("site", "rev-parse", "main:writing"))

        // A numbered photo path, unlike the post, is already part of the text.
        site = app.sites.load()!!
        val (id, prepared) = app.queuePicture("Light", MediaRule("images", "/images", "slug-n"),
            folder = "writing/${layout.folder}")
        val image = prepared.photos.single().path
        val other = byteArrayOf(8, 1, 0)
        val tip = server.commitDirect("site", image, other)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(NeedsAttention(Attention.Stale(image, Publishers.blobId(other), photo = true)), app.state(id))
        assertTrue(image in app.cache(site).knownPaths())
        assertTrue(app.outbox.edit(id) is EditResult.Opened)
        assertEquals(tip, main())
    }

    @Test fun recoveringEachPushKeepsOneFolderCommitAndOneSiteUpdate() {
        var first = true
        val before = App(interrupted(afterPush = false) {
            if (first) {
                first = false
                throw GitError.NoConnection(null)
            }
        })
        val pin = before.selectFolder()
        val parent = main()
        val id = before.queueInFolder("Rain")
        val sibling = before.queueInFolder("Later", "later.md")
        fun child() = server.git("writing", "rev-parse", "main")
        assertEquals(SendRun.Retry, before.sender.run())
        assertTrue(!first)
        assertTrue(before.state(sibling) is OutboxState.Waiting)
        assertTrue(before.outbox.discard(sibling))
        assertEquals(pin, child())
        assertEquals(parent, main())
        val afterFolder = App(dying)
        // Reconnecting names the previously resolved default branch. The saved push still belongs to it.
        assertNull(site.children.single().requestedBranch)
        afterFolder.attachFolder("writing")
        assertEquals("main", site.children.single().requestedBranch)
        assertTrue(!afterFolder.outbox.discard(id))
        assertThrows(Death::class.java) { afterFolder.sender.run() }
        val published = child()
        assertEquals(pin, server.git("writing", "rev-parse", "main^"))
        assertEquals(parent, main())
        assertArrayEquals(post("Rain"), GitProcess.run(server.root.resolve("writing.git"), "cat-file", "blob",
            "main:${layout.folder}/post.md"))

        val beforeSite = App(dyingBeforeThePush)
        assertThrows(Death::class.java) { beforeSite.sender.run() }
        assertEquals(parent, main())
        val moved = server.commitDirect("site", "note", byteArrayOf(9))
        val afterSite = App(dying)
        assertThrows(Death::class.java) { afterSite.sender.run() }
        val done = main()
        assertEquals(moved, server.git("site", "rev-parse", "main^"))
        assertEquals(published, server.git("site", "rev-parse", "main:writing"))
        assertEquals("writing", server.git("site", "diff", "--name-only", moved, done))
        val later = server.commitDirect("writing", "elsewhere", byteArrayOf(2))
        // Remote proof is enough even if the device has lost its only payload file.
        assertTrue(File(siteDir, "outbox/$id").listFiles()!!.single().delete())
        val cold = App()
        assertEquals(SendRun.Finished, cold.sender.run())
        assertTrue(cold.outbox.items.value.isEmpty())
        assertEquals(done, main())
        assertEquals(later, child())
        assertEquals(published, cold.sites.load()!!.children.single().pin)
        assertArrayEquals(byteArrayOf(9), serverBytes("note"))
    }

    @Test fun lostSiteReplyRechecksBothFoldersAndRecognisesTheSingleSiteCommit() {
        val sent = mutableListOf<String>()
        val app = App { dir, remote, trust ->
            val inner = Publishers.open(dir, remote, trust)
            object : Publisher by inner {
                override fun prepare(changes: List<Change>, author: Identity): Preparation =
                    when (val plan = inner.prepare(changes, author)) {
                        is Preparation.Stopped -> plan
                        is Preparation.Ready -> Preparation.Ready(plan.commits) {
                            val result = plan.push()
                            sent += remote.url
                            if (remote.url == site.address) throw java.io.IOException("Reply lost")
                            result
                        }
                    }
            }
        }
        val postBase = app.selectFolder()
        val mediaBase = app.selectFolder("pictures")
        val parent = main()
        val draft = PostDraft("Rain", "writing/${layout.folder}", title = "Rain", language = "en",
            photos = listOf(app.outbox.photos.save(picture)!!))
        val id = app.outbox.saveDraft(null, draft)!!
        val prepared = PostFile.prepare(site.profile.copy(media = sharded.copy(folder = "pictures/public/media")), draft, sentAt)
        assertEquals(QueueResult.Queued(prepared.renderedPath), app.outbox.queue(id, draft, prepared,
            sentAt, Destination(site.address, "main"), emptyList(), children = site.children))
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(listOf(server.sshUrl("pictures"), server.sshUrl("writing"), site.address), sent)
        assertTrue(app.outbox.items.value.isEmpty())
        assertEquals(parent, server.git("site", "rev-parse", "main^"))
        assertEquals("pictures\nwriting", server.git("site", "diff", "--name-only", parent, main()))
        for ((path, base) in listOf("writing" to postBase, "pictures" to mediaBase)) {
            assertEquals(base, server.git(path, "rev-parse", "main^"))
            assertEquals(server.git(path, "rev-parse", "main"), server.git("site", "rev-parse", "main:$path"))
        }
        assertArrayEquals(picture.bytes, GitProcess.run(server.root.resolve("pictures.git"), "cat-file", "blob",
            "main:" + prepared.photos.single().path.removePrefix("pictures/")))
        assertArrayEquals(prepared.bytes, GitProcess.run(server.root.resolve("writing.git"), "cat-file", "blob",
            "main:" + prepared.renderedPath.removePrefix("writing/")))
    }

    @Test fun folderDeletionRetainsTheOriginalPhotoAcrossAStoppedSiteUpdate() {
        val app = App()
        app.selectFolder(existing = true)
        val path = "writing/$rain"
        val target = Destination(site.address, "main")
        val key = app.sites.open(site, auth(), keys()).use { git ->
            git.sync()
            val files = git.list()
            val profile = site.profile.copy(media = sharded.copy(folder = "writing/${sharded.folder}"))
            app.outbox.revisions.capture(target, profile, files.single { it.path == path }, originalBytes, files)!!
        }
        assertEquals(QueueResult.Queued(path), app.outbox.queueDelete(key, sentAt, target, children = site.children))
        val parent = main()
        now += 5 * second
        val stopped = App(dying)
        assertThrows(Death::class.java) { stopped.sender.run() }
        assertEquals(parent, main())
        val removed = server.git("writing", "rev-parse", "main")
        assertEquals(rain, server.git("writing", "diff", "--name-only", "main^", "main"))
        val cold = App()
        assertEquals(SendRun.Finished, cold.sender.run())
        assertTrue(cold.outbox.items.value.isEmpty())
        assertEquals(removed, server.git("site", "rev-parse", "main:writing"))
        assertArrayEquals(picture.bytes, GitProcess.run(server.root.resolve("writing.git"), "cat-file", "blob", "main:$savedImage"))
    }

    @Test fun aFolderChangeCannotPromoteSomeoneElsesCommitOrFollowANewAddress() {
        val app = App()
        val pin = app.selectFolder()
        val id = app.queueInFolder("Rain")
        // A repair elsewhere should offer this post a retry, even after a restart.
        val denied = App { _, _, _ -> throw GitError.AuthRefused(null) }
        assertEquals(SendRun.Finished, denied.sender.run())
        val cold = App()
        val version = cold.outbox.items.value.single().queued!!.folders!!.revision!!
        val login = FolderRepair(id, Destination(site.address, "main"), Attention.KeyNotOnServer, null, version)
        assertEquals(NeedsAttention(login.reason), cold.state(id))
        val renewed = site.copy(generation = "renewed")
        assertFalse(cold.outbox.repaired(login, site))
        assertFalse(cold.outbox.repaired(login, renewed.copy(resolvedBranch = "other")))
        assertFalse(cold.outbox.repaired(login.copy(revision = Any()), renewed))
        assertTrue(cold.outbox.repaired(login, renewed))
        assertTrue(cold.outbox.retry(login, site.children))

        // The site may already trust a replacement key which this folder has never confirmed.
        val changedKey = offer.copy(fingerprint = "SHA256:" + "C".repeat(43))
        val rotated = App { dir, remote, trust ->
            if (remote.url != site.address) {
                keys().trustForTest(changedKey)
                throw GitError.HostKeyRejected(changedKey)
            }
            Publishers.open(dir, remote, trust)
        }
        assertEquals(SendRun.Finished, rotated.sender.run())
        val reason = Attention.KeyChanged(offer.host, offer.port)
        assertEquals(NeedsAttention(reason), rotated.state(id))
        keys().trustForTest(offer)
        val progress = rotated.outbox.items.value.single().queued!!.folders!!
        val savedSite = rotated.sites.load()!!
        val repair = FolderRepair(id, Destination(site.address, "main"), reason,
            progress.problem?.root, requireNotNull(progress.revision))
        val actions = OutboxActions(rotated.outbox, rotated.sites, rotated::cache, RecordingScheduler()) { sentAt }
        assertEquals("writing", repair.root)
        assertFalse(rotated.outbox.repaired(repair, renewed))
        assertTrue(rotated.outbox.repaired(repair, site.copy(children = site.children.map { it.copy(generation = "renewed") })))
        assertFalse(actions.retryAfterRepair(repair.copy(revision = Any()), savedSite))
        assertFalse(actions.retryAfterRepair(repair.copy(root = "elsewhere"), savedSite))
        assertFalse(actions.retryAfterRepair(repair, savedSite.copy(children = emptyList())))
        assertEquals(NeedsAttention(reason), rotated.state(id))
        assertTrue(actions.retryAfterRepair(repair, savedSite))
        val other = server.commitDirect("writing", "other", byteArrayOf(3))
        fun held(tip: String, locked: Boolean, cause: FolderProblem.Cause? = null) {
            val cold = App()
            assertEquals(SendRun.Finished, cold.sender.run())
            assertEquals(tip, main())
            val reason = (cold.state(id) as NeedsAttention).reason
            val queued = cold.outbox.items.value.single().queued!!
            assertEquals(locked, queued.attempted)
            if (cause != null) assertEquals(cause, queued.folders!!.problem?.cause)
            if (locked) assertTrue(!cold.outbox.discard(id))
            assertTrue(cold.outbox.retry(id, reason))
        }
        // The default branch was renamed. Never follow the new default or retry the missing branch blindly.
        server.git("writing", "branch", "-m", "main", "renamed")
        held(main(), false, FolderProblem.Cause.MissingBranch)
        assertEquals(other, server.git("writing", "rev-parse", "renamed"))
        server.git("writing", "branch", "-m", "renamed", "main")
        val mapping = serverBytes(".gitmodules")
        held(server.commitDirect("site", ".gitmodules", "[broken".encodeToByteArray()),
            false, FolderProblem.Cause.Destination)
        held(server.commitDirect("site", ".gitmodules", mapping), false, FolderProblem.Cause.Version)
        // The site now uses the same commit as the folder. Only the phone's settings are stale.
        held(pin("writing", other), false, FolderProblem.Cause.Destination)
        assertEquals(other, server.git("writing", "rev-parse", "main"))
        val parent = pin("writing", pin)
        server.git("writing", "update-ref", "refs/heads/main", pin, other)
        assertThrows(Death::class.java) { App(dying).sender.run() }
        val pushed = server.git("writing", "rev-parse", "main")
        val moved = server.commitDirect("writing", "later", byteArrayOf(4))
        held(parent, true)
        assertEquals(moved, server.git("writing", "rev-parse", "main"))
        server.git("writing", "update-ref", "refs/heads/main", pushed, moved)
        val unrelated = pin("writing", other)
        held(unrelated, true)
        pin("writing", pin)
        val changed = server.commitDirect("site", ".gitmodules",
            "[submodule \"writing\"]\n path = writing\n url = ../different.git\n".encodeToByteArray())
        held(changed, true)
        assertEquals(pushed, server.git("writing", "rev-parse", "main"))
    }

    private val dying = interrupted(afterPush = true)
    private val dyingBeforeThePush = interrupted(afterPush = false)

    private fun interrupted(
        afterPush: Boolean, before: () -> Unit = {},
    ): (File, RemoteSpec, HostKeyTrust) -> Publisher = { dir, remote, trust ->
        val inner = Publishers.open(dir, remote, trust)
        object : Publisher by inner {
            override fun prepare(changes: List<Change>, author: Identity): Preparation =
                when (val plan = inner.prepare(changes, author)) {
                    is Preparation.Stopped -> plan
                    is Preparation.Ready -> Preparation.Ready(plan.commits) {
                        before()
                        if (afterPush) plan.push()
                        throw Death()
                    }
                }
        }
    }

    private val picture = ImportedPhoto(byteArrayOf(3, 5, 7, 0), "webp")
    private val sharded = MediaRule("public/media", "/media", "sha256-sharded")

    private fun App.queuePicture(title: String, media: MediaRule = sharded,
        folder: String = layout.folder): Pair<String, PostFile.Prepared> {
        val draft = PostDraft(title, folder, title = title, language = "en",
            photos = listOf(outbox.photos.save(picture)!!))
        val id = outbox.saveDraft(null, draft)!!
        val prepared = PostFile.prepare(site.profile.copy(media = media), draft, sentAt)
        assertEquals(QueueResult.Queued(prepared.renderedPath), outbox.queue(id, draft, prepared,
            sentAt, Destination(site.address, "main"), emptyList(), children = site.children))
        return id to prepared
    }

    /** Keep real SSH and Git storage. Only the LFS service is supplied by the test. */
    private fun photoService(
        open: (File, RemoteSpec, HostKeyTrust) -> Publisher = Publishers::open,
        receive: LfsAccess.(Collection<ByteArray>, Long) -> Unit,
    ) = App { dir, remote, trust ->
        val inner = open(dir, remote, trust)
        object : Publisher by inner {
            override fun uploadPhotos(expectedTip: String, photos: Collection<ByteArray>, access: LfsAccess,
                transfer: GitTransfer, remainingMillis: Long) {
                assertEquals(inner.syncedTip(), expectedTip)
                access.receive(photos, remainingMillis)
            }
        }
    }

    private fun pointerFor(photo: ImportedPhoto) = ("version https://git-lfs.github.com/spec/v1\n" +
        "oid sha256:${photo.sha256}\nsize ${photo.bytes.size}\n").encodeToByteArray()

    @Test fun delayedPhotoServiceLeavesTimeForTextAndTheSharedPhotoCanLandOnlyOnce() {
        val before = server.commitDirect("site", ".gitattributes", "*.webp filter=lfs\n".encodeToByteArray())
        var waited = 0L
        val offline = photoService { _, timeout ->
            waited += timeout
            now += timeout * 1_000_000L
            throw LfsFailure(LfsProblem.Retry)
        }
        val (_, first) = offline.queuePicture("First pier")
        val (_, secondPost) = offline.queuePicture("Second pier")
        offline.queue("Fog", fog)
        now += 5 * second
        assertEquals(SendRun.Retry, offline.sender.run())
        // The small shared object gets one network allowance, including all internal retries.
        assertEquals(30_000L, waited)
        assertEquals(before, server.git("site", "rev-parse", "main~1"))
        assertArrayEquals(post("Fog"), serverBytes(fog))
        assertEquals(2, offline.outbox.items.value.size)

        val saved = mutableListOf<ByteArray>()
        val retry = photoService(dying) { objects, _ -> saved.addAll(objects) }
        assertThrows(Death::class.java) { retry.sender.run() }
        assertArrayEquals(picture.bytes, saved.single())
        assertEquals(before, server.git("site", "rev-parse", "main~3"))
        assertArrayEquals(pointerFor(picture), serverBytes(first.photos.single().path))
        for (post in listOf(first, secondPost)) assertArrayEquals(post.bytes, serverBytes(post.renderedPath))
        // A temporary replacement is not evidence that the earlier push failed. A deliberate Send again
        // after the exact pointer returned should find the existing posts without relying on today's rules.
        val path = first.photos.single().path
        server.commitDirect("site", ".gitattributes", "*.webp -filter\n".encodeToByteArray())
        server.commitDirect("site", path, picture.bytes)
        val restarted = photoService { _, _ -> error("The exact push already landed") }
        assertEquals(SendRun.Finished, restarted.sender.run())
        assertEquals(2, restarted.outbox.items.value.size)
        val next = server.commitDirect("site", path, pointerFor(picture))
        for (item in restarted.outbox.items.value) {
            assertTrue((item.state as NeedsAttention).reason is Attention.Uncertain)
            assertTrue(restarted.outbox.sendAgain(item.id))
        }
        assertEquals(SendRun.Finished, restarted.sender.run())
        assertTrue(restarted.outbox.items.value.isEmpty())
        assertEquals(next, main())
        assertArrayEquals(pointerFor(picture), serverBytes(first.photos.single().path))
    }

    @Test fun folderPhotoUsesItsOwnAttributesAndApprovalBeforeSitePost() {
        val app = App()
        val pin = app.selectFolder(lfs = true)
        val before = main()
        val folder = site.children.single()
        val host = "https://photos.example.org"
        val target = LfsTarget(folder.address, "$host/album", host)
        val draft = PostDraft("Rain", layout.folder, title = "Rain", language = "en",
            photos = listOf(app.outbox.photos.save(picture)!!))
        val id = app.outbox.saveDraft(null, draft)!!
        val prepared = PostFile.prepare(site.profile.copy(media = sharded.copy(folder = "writing/public/media")), draft, sentAt)
        assertEquals(QueueResult.Queued(prepared.renderedPath), app.outbox.queue(id, draft, prepared,
            sentAt, Destination(site.address, "main"), emptyList(), children = site.children))
        now += 5 * second
        var uploads = 0
        fun restart() = photoService { photos, _ ->
            if (host !in approvedOrigins(target, null)) throw LfsFailure(LfsProblem.Consent, target)
            assertEquals(before, main())
            assertEquals(pin, server.git("writing", "rev-parse", "main"))
            assertArrayEquals(picture.bytes, photos.single())
            uploads++
        }
        val ask = restart()
        assertEquals(SendRun.Finished, ask.sender.run())
        val reason = (ask.state(id) as NeedsAttention).reason as Attention.PhotoUpload
        assertEquals(host, reason.request?.origin)
        assertNull(ask.sites.load()!!.photoAccess)
        assertTrue(OutboxActions(ask.outbox, ask.sites, ask::cache, RecordingScheduler()) { sentAt }
            .allowPhotos(id, reason, null))
        val approved = restart()
        assertEquals(SendRun.Finished, approved.sender.run())
        assertEquals(1, uploads)
        assertTrue(approved.outbox.items.value.isEmpty())
        assertNull(approved.sites.load()!!.photoAccess)
        assertEquals(server.git("writing", "rev-parse", "main"), server.git("site", "rev-parse", "main:writing"))
        assertEquals(pin, server.git("writing", "rev-parse", "main^"))
        assertEquals(before, server.git("site", "rev-parse", "main^"))
        val photo = prepared.photos.single().path.removePrefix("writing/")
        assertArrayEquals(pointerFor(picture), GitProcess.run(server.root.resolve("writing.git"), "cat-file", "blob", "main:$photo"))
        assertArrayEquals(prepared.bytes, serverBytes(prepared.renderedPath))

        // Where posts go starts from the saved site, including the folder's photo access.
        val current = approved.sites.load()!!
        assertEquals(folder.generation, current.folderPhotos["writing"]?.connection)
        val permission = current.folderPhotos.getValue("writing")
        // A site-level action must never act on a folder, even with its current permission.
        assertFalse(approved.sites.forgetPhotos(permission))
        assertFalse(approved.sites.forgetPhotos(permission, "different"))
        assertTrue(approved.sites.forgetPhotos(permission, "writing"))
        assertEquals(current.copy(folderPhotos = emptyMap()), approved.sites.load())
        val published = current.children.single()
        assertTrue(approved.sites.approvedPhotos(current, target, null, published).isEmpty())
        val request = approved.sites.photoRequest(current, target, published)!!
        assertTrue(approved.sites.allowPhotos(request, null) { it() })
        assertFalse(approved.sites.forgetPhotos(permission, "writing"))
        val renewed = approved.sites.load()!!
        val profile = renewed.profile.copy(folders = renewed.profile.folders.filterNot { it.path.startsWith("writing/") })
        val detached = renewed.copy(profile = profile, children = emptyList())
        assertTrue(approved.sites.adoptFolders(renewed, detached) { true })
        assertEquals(detached.copy(folderPhotos = emptyMap()), approved.sites.load())
    }

    @Test fun photoUploadUsesTheApprovedServerAndItsSeparateSignInAfterRestart() {
        val before = server.commitDirect("site", ".gitattributes", "*.webp filter=lfs\n".encodeToByteArray())
        val host = "https://photos.example.org"
        val target = LfsTarget(site.address, "$host/album", host)
        val secret = java.util.UUID.randomUUID().toString().toCharArray()
        var received = 0
        fun restart() = photoService { photos, _ ->
            if (host !in approvedOrigins(target, null)) throw LfsFailure(LfsProblem.Consent, target)
            val login = credentials(target) ?: throw LfsFailure(LfsProblem.Access, target)
            try {
                assertEquals("photo-user", login.user)
                assertTrue(secret.contentEquals(login.secret))
            } finally {
                login.secret.fill('\u0000')
            }
            assertArrayEquals(picture.bytes, photos.single())
            received++
        }

        val first = restart()
        val (id, prepared) = first.queuePicture("Lighthouse")
        now += 5 * second
        for (problem in listOf(LfsProblem.Consent, LfsProblem.Access)) {
            val app = restart()
            assertEquals(SendRun.Finished, app.sender.run())
            assertEquals(before, main())
            assertEquals(0, received)
            val cold = restart()
            val reason = (cold.state(id) as NeedsAttention).reason as Attention.PhotoUpload
            assertEquals(problem, reason.problem)
            assertEquals(host, reason.request?.origin)
            val actions = OutboxActions(cold.outbox, cold.sites, cold::cache, RecordingScheduler()) { sentAt }
            val login = if (problem == LfsProblem.Access) Auth.Password("photo-user", secret.copyOf()) else null
            assertTrue(actions.allowPhotos(id, reason, login))
            login?.secret?.fill('\u0000')
        }

        val ready = restart()
        assertEquals(SendRun.Finished, ready.sender.run())
        assertEquals(1, received)
        assertTrue(ready.outbox.items.value.isEmpty())
        assertEquals(before, server.git("site", "rev-parse", "main~1"))
        assertArrayEquals(pointerFor(picture), serverBytes(prepared.photos.single().path))
        assertArrayEquals(prepared.bytes, serverBytes(prepared.renderedPath))
    }

    @Test fun uploadRefusalOnlyStopsThePostThatNeedsIt() {
        val before = server.commitDirect("site", ".gitattributes", "*.webp filter=lfs\n".encodeToByteArray())
        val interrupted = photoService(dyingBeforeThePush) { _, _ -> }
        val (id, prepared) = interrupted.queuePicture("Pier")
        now += 5 * second
        assertThrows(Death::class.java) { interrupted.sender.run() }
        val app = photoService { _, _ -> throw LfsFailure(LfsProblem.Missing) }
        app.queue("Rain", rain)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        val reason = Attention.PhotoUpload(LfsProblem.Missing)
        assertEquals(NeedsAttention(reason), app.state(id))
        assertEquals(before, server.git("site", "rev-parse", "main~1"))
        assertArrayEquals(post("Rain"), serverBytes(rain))
        val repaired = photoService { _, _ -> }
        assertTrue(repaired.outbox.retry(id, reason))
        assertEquals(SendRun.Finished, repaired.sender.run())
        assertTrue(repaired.outbox.items.value.isEmpty())
        assertArrayEquals(pointerFor(picture), serverBytes(prepared.photos.single().path))
        assertEquals(before, server.git("site", "rev-parse", "main~2"))
    }

    @Test fun scheduledPhotosKeepTheirDatesAndQueueOrderThroughAnInterruptedPush() {
        var wall = sentAt.toInstant().toEpochMilli()
        wallClock = { wall }
        val app = App { _, _, _ -> throw AssertionError("Connected for a future post") }
        val profile = site.profile.copy(media = sharded, folders = site.profile.folders.map {
            it.copy(fileName = "{yyyy}-{mm}-{dd}-{slug}.md")
        })
        site = site.copy(profile = profile)
        assertTrue(app.sites.save(site))
        val actions = OutboxActions(app.outbox, app.sites, app::cache, RecordingScheduler()) { sentAt }
        fun schedule(title: String, date: OffsetDateTime): PostFile.Prepared {
            val draft = PostDraft(title, layout.folder, title = title, language = "en",
                photos = listOf(app.outbox.photos.save(picture)!!))
            val id = actions.saveDraft(null, draft)!!
            val prepared = PostFile.prepare(profile, draft, date)
            assertEquals(SendOutcome.Queued(id, prepared.renderedPath), actions.send(id, draft, date))
            return prepared
        }
        val at = OffsetDateTime.parse("2028-04-04T00:15:00+05:30")
        val later = schedule("Later ferry", at)
        val earlier = schedule("Earlier ferry", at.minusHours(1))
        assertTrue(later.renderedPath.endsWith("2028-04-04-later-ferry.md"))
        assertTrue(earlier.renderedPath.endsWith("2028-04-03-earlier-ferry.md"))
        val before = main()
        val elapsed = now
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(elapsed, now)
        app.queue("Rain over the old bridge", rain)
        val next = App()
        assertEquals(SendRun.Finished, next.sender.run())
        assertEquals(before, server.git("site", "rev-parse", "main~1"))
        assertArrayEquals(post("Rain over the old bridge"), serverBytes(rain))
        val afterImmediate = main()
        assertTrue(next.sites.save(site.copy(author = Identity("Iga", "iga@example.org"))))
        wall = at.plusDays(2).toInstant().toEpochMilli()
        assertThrows(Death::class.java) { App(dying).sender.run() }
        val afterPush = main()
        assertEquals(afterImmediate, server.git("site", "rev-parse", "main~2"))
        assertEquals("Iga\nIga", server.git("site", "log", "-2", "--format=%an"))
        assertArrayEquals(later.bytes, GitProcess.run(repo.dir, "cat-file", "blob", "main~1:${later.renderedPath}"))
        assertArrayEquals(earlier.bytes, serverBytes(earlier.renderedPath))
        assertArrayEquals(picture.bytes, GitProcess.run(repo.dir, "cat-file", "blob", "main~1:${later.photos.single().path}"))
        val restarted = App()
        assertEquals(listOf(at, at.minusHours(1)), restarted.outbox.items.value.map { it.queued!!.dueAt })
        assertEquals(SendRun.Finished, restarted.sender.run())
        assertTrue(restarted.outbox.items.value.isEmpty())
        assertEquals(SendRun.Finished, App().sender.run())
        assertEquals(afterPush, main())
    }

    @Test fun scheduledPostNeedsAnAuthorWhenDueAndSurvivesRefusalAndRetry() {
        var wall = sentAt.toInstant().toEpochMilli()
        wallClock = { wall }
        val app = App()
        val actions = OutboxActions(app.outbox, app.sites, app::cache, RecordingScheduler()) { sentAt }
        val draft = PostDraft("Low water", layout.folder, title = "Low water", language = "en")
        val id = actions.saveDraft(null, draft)!!
        val due = sentAt.plusHours(1)
        assertTrue(actions.send(id, draft, due) is SendOutcome.Queued)
        val original = main()
        assertTrue(app.sites.save(site.copy(author = null)))
        wall = due.toInstant().toEpochMilli()
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(Attention.NoAuthor, (app.state(id) as NeedsAttention).reason)
        assertTrue(app.sites.save(site))
        assertTrue(app.outbox.retry(id, Attention.NoAuthor))
        server.rejectPushesWithHook("site", "Not today")
        assertEquals(SendRun.Finished, app.sender.run())
        val reason = (app.state(id) as NeedsAttention).reason as Attention.PushRefused
        val retry = App()
        assertTrue(retry.outbox.retry(id, reason))
        assertEquals(due, retry.outbox.items.value.single().queued!!.dueAt)
        wall--
        assertEquals(SendRun.Finished, retry.sender.run())
        assertTrue(retry.outbox.hasWaiting())
        assertEquals(original, main())
    }

    @Test fun photosUseTheSavedListingDuringAnotherPublishEvenAfterRestart() {
        val app = App()
        val profile = site.profile.copy(media = MediaRule("images", "/images", "slug-n"))
        site = site.copy(profile = profile)
        assertTrue(app.sites.save(site))
        server.commitDirect("site", "images/ferry-1.webp", byteArrayOf(2))
        app.sites.open(site, auth(), keys()).use { publisher ->
            publisher.sync()
            app.cache(site).update(publisher, profile)
        }
        val reopened = App()
        val box = reopened.outbox
        val actions = OutboxActions(box, reopened.sites, reopened::cache, RecordingScheduler()) { sentAt }
        val draft = PostDraft("Ferry", layout.folder, title = "Ferry", language = "en",
            photos = listOf(box.photos.save(picture)!!))
        val id = box.saveDraft(null, draft)!!
        val lease = reopened.sites.lease(site)
        val task = java.util.concurrent.FutureTask {
            val placed = actions.place(site, id, draft, 0, 0)
            assertTrue(actions.send(id, draft) is SendOutcome.Queued)
            placed.draft.text
        }
        try {
            Thread(task).start()
            assertTrue(task.get(5, java.util.concurrent.TimeUnit.SECONDS).contains("/images/ferry-2.webp"))
        } finally {
            lease.release()
        }
        now += 5 * second
        val run = box.beginRun()!!
        val claim = box.claim(run, 1, Long.MAX_VALUE).single()
        assertEquals("images/ferry-2.webp", claim.files.last().path)
        box.endRun(run)
    }

    @Test fun photosFollowTheRenamedBundleInOneRealCommit() {
        val stored = mutableListOf<ByteArray>()
        val app = photoService { photos, _ -> stored.addAll(photos) }
        val profile = site.profile.copy(media = MediaRule("", "", "beside-post"),
            folders = site.profile.folders.map {
                if (it.path == layout.folder) it.copy(bundle = true, fileName = "{slug}/index.md") else it
            })
        site = site.copy(profile = profile)
        assertTrue(app.sites.save(site))
        val inputs = (1..10).map { ImportedPhoto(byteArrayOf(it.toByte(), 42), "webp") }
        val draft = PostDraft("Ferry", layout.folder, title = "Ferry", language = "en",
            photos = inputs.map { app.outbox.photos.save(it)!! })
        val id = app.outbox.saveDraft(null, draft)!!
        val prepared = PostFile.prepare(profile, draft, sentAt)
        assertTrue(app.outbox.queue(id, draft, prepared, sentAt, Destination(site.address, "main"),
            emptyList()) is QueueResult.Queued)
        // Only one destination in the renamed folder uses LFS. No policy from the original path can be reused.
        val renamed = "${layout.folder}/ferry-2/index.md"
        val tracked = prepared.photos.first().atPost(renamed)
        server.commitDirect("site", ".gitattributes", "/$tracked filter=lfs\n".encodeToByteArray())
        val other = server.moveMainDuringNextPush("site", prepared.renderedPath, byteArrayOf(2))
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(other, server.git("site", "rev-parse", "main~1"))
        assertArrayEquals(inputs.first().bytes, stored.single())
        assertArrayEquals(prepared.bytes, serverBytes(renamed))
        assertArrayEquals(byteArrayOf(2), serverBytes(prepared.renderedPath))
        prepared.photos.forEachIndexed { index, photo ->
            val input = inputs[index]
            val expected = if (index == 0) pointerFor(input) else input.bytes
            assertArrayEquals(expected, serverBytes(photo.atPost(renamed)))
        }
        assertEquals(11, server.git("site", "diff", "--name-only", other, "main").lines().size)
    }

    @Test fun photosAlreadyAddedBySomeoneElseDuringThePushAreReused() {
        val app = App()
        val (_, prepared) = app.queuePicture("A silver mast")
        val path = prepared.photos.single().path
        val race = server.moveMainDuringNextPush("site", path, picture.bytes)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(race, server.git("site", "rev-parse", "main~1"))
        assertEquals(prepared.renderedPath, server.git("site", "diff", "--name-only", race, "main"))
        assertArrayEquals(picture.bytes, serverBytes(path))
        assertTrue(app.outbox.items.value.isEmpty())
    }

    @Test fun photosWithIdenticalBytesButAnExecutableModeCannotBeReused() {
        val app = App()
        val (id, prepared) = app.queuePicture("An island")
        val path = prepared.photos.single().path
        val old = server.commitDirect("site", path, picture.bytes)
        val env = mapOf("GIT_INDEX_FILE" to File(tmp.root, "mode-index").path)
        fun git(vararg args: String) = GitProcess.text(repo.dir, *args, env = env)
        git("read-tree", old)
        git("update-index", "--cacheinfo", "100755,${Publishers.blobId(picture.bytes)},$path")
        val tip = git("-c", "commit.gpgsign=false", "commit-tree", git("write-tree"), "-p", old, "-m", "Mode change")
        git("update-ref", "refs/heads/main", tip, old)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(tip, main())
        assertTrue((app.state(id) as NeedsAttention).reason is Attention.Stale)
        assertNull(app.outbox.items.value.single().curedReason())
    }

    @Test fun photosAreCommittedWithTheirPostAndReusedWithinAndAcrossPushes() {
        val app = App()
        val first = app.queuePicture("A new pier").second
        val other = app.queuePicture("A second pier").second
        val path = first.photos.single().path
        val before = main()
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(before, server.git("site", "rev-parse", "main~2"))
        assertArrayEquals(first.bytes, serverBytes(first.renderedPath))
        assertArrayEquals(other.bytes, serverBytes(other.renderedPath))
        assertArrayEquals(picture.bytes, GitProcess.run(repo.dir, "cat-file", "blob", "main~1:$path"))
        val again = App()
        val posted = again.cache(site).posts().single { it.path == first.renderedPath }
        assertEquals(picture.sha256, posted.thumbnail?.sha256)
        assertEquals(path, posted.thumbnail?.path)
        val third = again.queuePicture("Another pier").second
        now += 5 * second
        assertEquals(SendRun.Finished, again.sender.run())
        assertArrayEquals(third.bytes, serverBytes(third.renderedPath))
        assertArrayEquals(picture.bytes, serverBytes(path))
        assertEquals(1, server.git("site", "log", "--format=%H", "--", path).lines().size)
    }

    @Test fun removingAPhotoAfterAnInterruptedPushCannotTurnItsPostIntoANewDraft() {
        val first = App(dying)
        val (id, prepared) = first.queuePicture("A glass sea")
        now += 5 * second
        assertThrows(Death::class.java) { first.sender.run() }
        val old = main()
        val path = prepared.photos.single().path
        val env = mapOf("GIT_INDEX_FILE" to File(tmp.root, "removed-index").path,
            "GIT_WORK_TREE" to tmp.newFolder("fixture").absolutePath)
        fun git(vararg args: String) = GitProcess.text(repo.dir, *args, env = env)
        git("read-tree", old)
        git("update-index", "--force-remove", "--", path)
        val tip = git("-c", "commit.gpgsign=false", "commit-tree", git("write-tree"), "-p", old, "-m", "Remove photo")
        git("update-ref", "refs/heads/main", tip, old)
        val again = App()
        assertEquals(SendRun.Finished, again.sender.run())
        assertEquals(NeedsAttention(Attention.Uncertain(prepared.renderedPath)), again.state(id))
        assertTrue(again.outbox.sendAgain(id))
        assertEquals(SendRun.Finished, again.sender.run())
        val restarted = App()
        val reason = (restarted.state(id) as NeedsAttention).reason as Attention.Stale
        assertEquals(path, reason.path)
        assertNull(reason.actualBlobId)
        assertArrayEquals(picture.bytes, restarted.outbox.missingPhotoCopy(id, path))
        assertNull(restarted.outbox.missingPhotoCopy(id, prepared.renderedPath))
        assertNull(restarted.outbox.missingPhotoCopy("other", path))
        assertTrue(!restarted.outbox.retry(id, reason))
        assertEquals(EditResult.Attempted, restarted.outbox.edit(id))
        assertArrayEquals(prepared.bytes, serverBytes(prepared.renderedPath))
        assertEquals(tip, main())
    }

    @Test fun photosAreReconciledAsASetAfterAnInterruptedPush() {
        val first = App(dying)
        val (_, one) = first.queuePicture("A dark sky")
        val (id, two) = first.queuePicture("A bright sky")
        now += 5 * second
        assertThrows(Death::class.java) { first.sender.run() }
        val landed = main()
        assertArrayEquals(one.bytes, serverBytes(one.renderedPath))
        assertArrayEquals(two.bytes, serverBytes(two.renderedPath))
        val path = one.photos.single().path
        assertArrayEquals(picture.bytes, serverBytes(path))
        val changed = byteArrayOf(78, 4)
        server.commitDirect("site", path, changed)
        val tip = main()
        assertEquals(landed, server.git("site", "rev-parse", "main~1"))
        val again = App()
        assertEquals(SendRun.Finished, again.sender.run())
        assertEquals(NeedsAttention(Attention.Uncertain(two.renderedPath)), again.state(id))
        assertEquals(2, again.outbox.items.value.size)
        assertArrayEquals(changed, serverBytes(path))
        assertEquals(tip, main())

        // Explicitly clearing the ambiguous attempt must allow correction, not ask the same question forever.
        assertTrue(again.outbox.sendAgain(id))
        assertEquals(SendRun.Finished, again.sender.run())
        assertEquals(NeedsAttention(Attention.Stale(path, Publishers.blobId(changed), photo = true)), again.state(id))
        assertEquals(tip, main())
        val edit = again.outbox.edit(id) as EditResult.Opened
        assertArrayEquals(picture.bytes, again.outbox.photos.read(edit.draft.photos.single()))
    }

    @Test fun photosSurviveRefusalRestartAndRetryWithoutChangingTheServer() {
        val app = App()
        val (id, prepared) = app.queuePicture("A silver wave")
        val before = main()
        server.rejectPushesWithHook("site", "Posts are closed today")
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        val reason = (app.state(id) as NeedsAttention).reason as Attention.PushRefused
        val restarted = App()
        assertTrue(restarted.outbox.retry(id, reason))
        val run = restarted.outbox.beginRun()!!
        val queued = restarted.outbox.claim(run, 10, Long.MAX_VALUE).single()
        val payload = restarted.outbox.payload(run, queued)!!
        assertArrayEquals(prepared.bytes, payload.first().bytes)
        assertArrayEquals(picture.bytes, payload.last().bytes)
        assertEquals(prepared.photos.single().path, payload.last().path)
        restarted.outbox.endRun(run)
        assertEquals(SendRun.Finished, restarted.sender.run())
        assertTrue((restarted.state(id) as NeedsAttention).reason is Attention.PushRefused)
        assertEquals(before, main())
    }

    @Test fun aPlacedNameTakenDuringSendCanBeReplacedWithoutAnotherImport() {
        val app = App()
        site = site.copy(profile = site.profile.copy(media = MediaRule("images", "/images", "slug-n")))
        assertTrue(app.sites.save(site))
        val box = app.outbox
        val actions = OutboxActions(box, app.sites, app::cache, RecordingScheduler()) { sentAt }
        val original = PostDraft("Ferry", layout.folder, title = "Ferry", language = "en",
            photos = listOf(box.photos.save(picture)!!.copy(description = "Morning")))
        val id = box.saveDraft(null, original)!!
        val placed = actions.place(site, id, original, 0, 0).draft
        assertTrue(placed.text.contains("/images/ferry-1.webp"))
        assertEquals(id, box.saveDraft(id, placed))
        assertTrue(actions.send(id, placed) is SendOutcome.Queued)
        val path = "images/ferry-1.webp"
        val other = byteArrayOf(8, 1, 0)
        val raced = server.moveMainDuringNextPush("site", path, other)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(NeedsAttention(Attention.Stale(path, Publishers.blobId(other), photo = true)), app.state(id))
        val opened = (box.edit(id) as EditResult.Opened).draft
        val reused = opened.copy(text = original.text, photos = opened.photos.map { it.copy(placement = null) })
        assertEquals(original, reused)
        assertEquals(id, box.saveDraft(id, reused))
        assertTrue(actions.send(id, reused) is SendOutcome.Queued)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        assertTrue(box.items.value.isEmpty())
        assertArrayEquals(other, serverBytes(path))
        assertArrayEquals(picture.bytes, serverBytes("images/ferry-2.webp"))
        assertEquals(raced, server.git("site", "rev-parse", "main~1"))
    }

    @Test fun photosAreNeverOverwrittenOnAChangedTip() {
        val app = App()
        val (id, prepared) = app.queuePicture("A red sail")
        val path = prepared.photos.single().path
        val foreign = byteArrayOf(8, 1, 0)
        val raced = server.moveMainDuringNextPush("site", path, foreign)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        val conflict = Attention.Stale(path, Publishers.blobId(foreign), photo = true)
        assertEquals(NeedsAttention(conflict), app.state(id))
        val again = App()
        assertTrue(path in again.cache(site).knownPaths())
        assertEquals(NeedsAttention(conflict), again.state(id))
        assertNull(again.outbox.items.value.single().curedReason())
        assertTrue(!again.outbox.retry(id, conflict))
        assertTrue(again.outbox.edit(id) is EditResult.Opened)
        assertEquals(raced, main())
        assertArrayEquals(foreign, serverBytes(path))
        assertTrue(server.git("site", "ls-tree", "main", "--", prepared.renderedPath).isEmpty())
    }

    private val MediaRule.originalImage get() = "$folder/original.webp"
    private val savedImage = sharded.originalImage
    private val originalBytes = post("Rain over the old bridge") + "\n![Dock](/media/original.webp)\n".encodeToByteArray()

    private fun App.existingPost(
        delete: Boolean,
        remove: Boolean = false,
        source: ByteArray = originalBytes,
        media: MediaRule = sharded,
        extra: String = "",
    ): String {
        server.commitDirect("site", "docs/at-limit.md", "Index\n".encodeToByteArray())
        if (site.children.none { it.contains(media.originalImage) }) server.commitDirect("site", media.originalImage, picture.bytes)
        server.commitDirect("site", rain, source)
        val profile = site.profile.copy(media = media)
        val target = Destination(site.address, "main")
        val key = sites.open(site, auth(), keys()).use { publisher ->
            publisher.sync()
            val tree = publisher.list()
            outbox.revisions.capture(target, profile, tree.single { it.path == rain }, source, tree)!!
        }
        val original = outbox.revisions.open(key)!!.post.initial
        val draft = original.draft.copy(text = original.draft.text.replace("square", "pier") + extra)
        val edit = original.copy(draft = draft, strip = if (remove) emptyList() else original.strip)
        val id = outbox.saveEdit(null, key, edit)!!
        assertEquals(QueueResult.Queued(rain), outbox.queueEdit(id, sentAt, target, delete, children = site.children))
        return id
    }

    @Test fun anEditWaitsForItsQueuedPhotoBeforeAndAfterAnInterruptedPush() {
        server.commitDirect("site", ".gitattributes", "*.webp filter=lfs\n".encodeToByteArray())
        val first = App()
        val earlier = first.queue("Wind", "src/content/post/wind.md")
        now += 5 * second
        first.park(earlier)
        val (provider, prepared) = first.queuePicture("A silver mast")
        val path = prepared.photos.single().path
        val link = "![Mast](${path.removePrefix("public")})"
        val dependent = first.existingPost(delete = false, extra = "\n$link\n")
        val other = first.queue("Fog", fog)
        val before = main()
        now += 5 * second
        val offline = photoService { _, _ -> throw LfsFailure(LfsProblem.Retry) }
        assertEquals(SendRun.Retry, offline.sender.run())
        assertTrue(offline.state(provider) is OutboxState.Waiting)
        assertTrue(offline.state(dependent) is OutboxState.Waiting)
        assertTrue(offline.outbox.items.value.none { it.id == other })
        assertEquals(before, server.git("site", "rev-parse", "main~1"))
        val cold = photoService(dyingBeforeThePush) { _, _ -> }
        assertTrue(cold.outbox.retry(earlier, Attention.KeyNotOnServer))
        assertThrows(Death::class.java) { cold.sender.run() }
        val paused = photoService { _, _ -> throw LfsFailure(LfsProblem.Retry) }
        val frost = "src/content/post/frost.md"
        paused.queue("Frost", frost)
        now += 5 * second
        assertEquals(SendRun.Retry, paused.sender.run())
        assertTrue(paused.state(dependent) is OutboxState.Waiting)
        assertTrue(paused.state(earlier) is OutboxState.Waiting)
        assertArrayEquals(post("Frost"), serverBytes(frost))
        assertEquals(before, server.git("site", "rev-parse", "main~2"))
        val last = photoService { _, _ -> }
        assertEquals(SendRun.Finished, last.sender.run())
        assertTrue(last.outbox.items.value.isEmpty())
        assertTrue(link in serverBytes(rain).decodeToString())
        assertArrayEquals(pointerFor(picture), serverBytes(path))
        assertEquals(before, server.git("site", "rev-parse", "main~5"))
    }

    @Test fun existingUpdateCanRecoverItsWordsWhenTheSiteReplacedAPhoto() {
        val app = App()
        val id = app.existingPost(delete = false)
        val replacement = byteArrayOf(7, 6, 5)
        server.commitDirect("site", savedImage, replacement)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        val conflict = (app.state(id) as NeedsAttention).reason as Attention.Stale
        assertTrue(conflict.existing)
        assertEquals(savedImage, conflict.path)
        assertArrayEquals(originalBytes, serverBytes(rain))

        val resumed = App()
        val box = resumed.outbox
        assertTrue(box.edit(id, conflict) is EditResult.Opened)
        val edit = box.loadEdit(id)!!
        assertTrue("The pier was empty." in edit.draft.text)
        assertEquals(id, box.saveEdit(id, box.editRevision(id)!!, edit.copy(strip = emptyList())))
        assertEquals(QueueResult.Queued(rain), box.queueEdit(id, sentAt, Destination(site.address, "main")))
        now += 5 * second
        assertEquals(SendRun.Finished, resumed.sender.run())
        assertTrue(box.items.value.isEmpty())
        val updated = serverBytes(rain).decodeToString()
        assertTrue("The pier was empty." in updated)
        assertTrue("original.webp" !in updated)
        assertArrayEquals(replacement, serverBytes(savedImage))
    }

    @Test fun existingUpdateLeavesAPhotoReferencedByAnUnfinishedPost() {
        val app = App()
        app.existingPost(delete = false, remove = true)
        val draft = PostDraft("![Rain](/media/original.webp)", layout.folder)
        val draftId = app.outbox.saveDraft(null, draft)!!
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        assertArrayEquals(picture.bytes, serverBytes(savedImage))
        assertEquals(draftId, app.outbox.items.value.single().id)
        assertTrue("The pier was empty." in serverBytes(rain).decodeToString())
    }

    @Test fun existingDeleteLeavesAPhotoUsedInAQueuedPostWithinUndo() {
        val app = App()
        app.existingPost(delete = true)
        now += 5 * second
        val draft = PostDraft("![Rain](/media/original.webp)", layout.folder)
        val id = app.outbox.saveDraft(null, draft)!!
        val prepared = PostFile.Prepared(layout, fog, post("Fog") + draft.text.encodeToByteArray(), "post: Fog", "Fog", null)
        assertEquals(QueueResult.Queued(fog), app.outbox.queue(id, draft, prepared, sentAt, Destination(site.address, "main"), emptyList()))
        assertEquals(SendRun.Finished, app.sender.run())
        assertArrayEquals(picture.bytes, serverBytes(savedImage))
        assertTrue("![Rain]" in serverBytes(fog).decodeToString())
        assertEquals("", server.git("site", "ls-tree", "main", rain))
    }

    @Test fun existingSendAgainRecognisesAnUpdateThatLandedBeforeAnInterruption() {
        val app = App(dying)
        val id = app.existingPost(delete = false)
        now += 5 * second
        assertThrows(Death::class.java) { app.sender.run() }
        server.commitDirect("site", savedImage, byteArrayOf(9))
        val next = App()
        assertEquals(SendRun.Finished, next.sender.run())
        assertEquals(NeedsAttention(Attention.Uncertain(rain)), next.state(id))
        val restored = server.commitDirect("site", savedImage, picture.bytes)
        assertTrue(next.outbox.sendAgain(id))
        assertEquals(SendRun.Finished, next.sender.run())
        assertTrue(next.outbox.items.value.isEmpty())
        assertEquals(restored, main())
    }

    @Test fun existingUpdateAndCreationUseOnePushAndRemoveOnlyTheUnusedPhoto() {
        val app = App()
        val media = sharded.copy(folder = "src/public/media")
        server.commitDirect("site", "src/index.md", "Welcome to **town**.".encodeToByteArray())
        app.existingPost(delete = false, remove = true, media = media)
        app.queue("Fog over the harbour", fog)
        val before = main()
        val sessions = server.pushSessions
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(before, server.git("site", "rev-parse", "main~2"))
        assertEquals(sessions + 1, server.pushSessions)
        assertEquals("edit: Rain over the old bridge", server.git("site", "log", "-1", "--format=%s", "main~1"))
        assertEquals("", server.git("site", "ls-tree", "main~1", media.originalImage))
        assertTrue("The pier was empty." in serverBytes(rain).decodeToString())
        assertArrayEquals(post("Fog over the harbour"), serverBytes(fog))
        assertTrue(app.outbox.items.value.isEmpty())
    }

    @Test fun existingDeleteRechecksReferencesAfterAnotherWriterChangesOnlyAnSvg() {
        val app = App()
        app.existingPost(delete = true)
        now += 5 * second
        val moved = server.moveMainDuringNextPush("site", "elsewhere.svg",
            "<image href='/media/original.webp'/>".encodeToByteArray())
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(moved, server.git("site", "rev-parse", "main^"))
        assertEquals("delete: Rain over the old bridge", server.git("site", "log", "-1", "--format=%s"))
        assertEquals("", server.git("site", "ls-tree", "main", rain))
        assertArrayEquals(picture.bytes, serverBytes(savedImage))
        assertTrue(app.outbox.items.value.isEmpty())
        assertTrue(app.outbox.sent.value.isEmpty())
    }

    @Test fun existingDeleteCannotTouchAReplacementAtItsPath() {
        val app = App()
        val id = app.existingPost(delete = true)
        val replacement = post("Different post")
        val moved = server.moveMainDuringNextPush("site", rain, replacement)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(moved, main())
        assertArrayEquals(replacement, serverBytes(rain))
        assertArrayEquals(picture.bytes, serverBytes(savedImage))
        val stale = (app.state(id) as NeedsAttention).reason as Attention.Stale
        assertEquals(Publishers.blobId(replacement), stale.actualBlobId)
        assertTrue(!app.outbox.retry(id, stale))
    }

    @Test fun existingOverwriteNeedsANewDecisionForEveryNewPostAtThePath() {
        val app = App()
        val id = app.existingPost(delete = false, remove = true)
        val first = post("Upstream")
        server.commitDirect("site", rain, first)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        val warned = (app.state(id) as NeedsAttention).reason as Attention.Stale
        assertTrue(!app.outbox.overwrite(id, warned.copy(actualBlobId = null)))
        assertTrue(app.outbox.overwrite(id, warned))
        val next = post("A second change")
        val moved = server.moveMainDuringNextPush("site", rain, next)
        val again = App()
        assertEquals(SendRun.Finished, again.sender.run())
        assertEquals(moved, main())
        assertArrayEquals(next, serverBytes(rain))
        val latest = (again.state(id) as NeedsAttention).reason as Attention.Stale
        assertEquals(Publishers.blobId(next), latest.actualBlobId)
        assertTrue(!again.outbox.overwrite(id, warned))
        assertTrue(!again.outbox.dropMine(id, warned))
        assertEquals(EditResult.Gone, again.outbox.edit(id, warned))
        assertEquals(NeedsAttention(latest), again.state(id))
        assertTrue(again.outbox.overwrite(id, latest))
        val restart = App()
        assertEquals(SendRun.Finished, restart.sender.run())
        assertTrue(restart.outbox.items.value.isEmpty())
        assertEquals(moved, server.git("site", "rev-parse", "main~1"))
        assertTrue("The pier" in serverBytes(rain).decodeToString())
        // The confirmation concerned the post only, never the older revision's media.
        assertArrayEquals(picture.bytes, serverBytes(savedImage))
    }

    @Test fun existingDeleteConflictCanOnlyBeDroppedLocally() {
        val app = App()
        val id = app.existingPost(delete = true)
        val tip = server.commitDirect("site", rain, post("Someone else's post"))
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        val warned = (app.state(id) as NeedsAttention).reason as Attention.Stale
        assertTrue(!app.outbox.overwrite(id, warned))
        assertTrue(app.outbox.dropMine(id, warned))
        assertTrue(App().outbox.items.value.isEmpty())
        assertEquals(tip, main())
        assertArrayEquals(picture.bytes, serverBytes(savedImage))
    }

    @Test fun existingCoverAndOldBrokenLinkSurviveAnUnrelatedEdit() {
        val app = App()
        val source = originalBytes.decodeToString().replace("tags: ", "cover: /media/original.webp\ntags: ")
            .replace("The square", "![Old](/media/gone.webp) The square").encodeToByteArray()
        app.existingPost(delete = false, remove = true, source = source)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        assertTrue(app.outbox.items.value.isEmpty())
        val changed = serverBytes(rain).decodeToString()
        assertTrue("The pier" in changed && "![Old](/media/gone.webp)" in changed)
        assertTrue("cover: /media/original.webp" in changed && "![Dock]" !in changed)
        assertArrayEquals(picture.bytes, serverBytes(savedImage))
    }

    @Test fun existingKeepAsNewUsesFreshMetadataAndChecksSharedSourcesAtThePush() {
        val app = App()
        val source = originalBytes.decodeToString().replace("tags: ", "id: site-id\nslug: unique\ntags: ").encodeToByteArray()
        val id = app.existingPost(delete = false, source = source)
        val foreign = post("Upstream")
        val old = server.commitDirect("site", rain, foreign)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        val warned = (app.state(id) as NeedsAttention).reason as Attention.Stale
        val later = sentAt.plusDays(2)
        val destination = Destination(site.address, "main")
        fun shared() = app.sites.open(site, auth(), keys()).use { publisher ->
            assertTrue(!Thread.holdsLock(app.outbox))
            publisher.sync()
            publisher.list().associateBy { it.path }
        }
        val result = app.outbox.keepAsNew(id, warned, later, destination, setOf(rain, savedImage), ::shared) {
            error("A shared photo should not need downloading")
        } as QueueResult.Queued
        assertTrue(result.path != rain)
        val env = mapOf("GIT_INDEX_FILE" to File(tmp.root, "link-index").path)
        fun git(vararg args: String) = GitProcess.text(repo.dir, *args, env = env)
        git("read-tree", old)
        git("update-index", "--cacheinfo", "120000,${Publishers.blobId(picture.bytes)},$savedImage")
        val tip = git("-c", "commit.gpgsign=false", "commit-tree", git("write-tree"), "-p", old, "-m", "Replace with a link")
        git("update-ref", "refs/heads/main", tip, old)
        val restarted = App()
        now += 5 * second
        assertEquals(SendRun.Finished, restarted.sender.run())
        assertEquals(tip, main())
        val blocked = (restarted.state(id) as NeedsAttention).reason as Attention.Stale
        assertEquals(savedImage, blocked.path)
        assertTrue(!restarted.outbox.overwrite(id, blocked))
        assertEquals("", server.git("site", "ls-tree", "main", result.path))
        // Resolving while the path is a link also refuses, without losing the conflict.
        val refused = restarted.outbox.keepAsNew(id, blocked, later, destination, setOf(rain, savedImage), ::shared) {
            error("A link must not be read")
        }
        assertEquals(QueueResult.WriteFailed, refused)
        assertEquals(NeedsAttention(blocked), restarted.state(id))
        // Restore the exact regular file, then explicitly confirm another copy.
        server.commitDirect("site", savedImage, picture.bytes)
        val path = (restarted.outbox.keepAsNew(id, blocked, later, destination, setOf(rain, savedImage), ::shared) {
            error("A shared photo should stay where it is")
        } as QueueResult.Queued).path
        now += 5 * second
        assertEquals(SendRun.Finished, restarted.sender.run())
        assertTrue(restarted.outbox.items.value.isEmpty())
        assertArrayEquals(foreign, serverBytes(rain))
        val copy = serverBytes(path).decodeToString()
        assertTrue(copy, "2026-12-04" in copy && "2026-12-02" !in copy)
        assertTrue(copy, "site-id" !in copy && "unique" !in copy && "The pier" in copy)
        assertTrue(copy, "![Dock](/media/original.webp)" in copy)
        assertEquals(path, server.git("site", "diff", "--name-only", "main~1", "main"))
    }

    @Test fun existingKeepAsNewCopiesAnOpenedBundleBeforeReleasingItsConflict() {
        val app = App()
        val path = layout.folder + "/bridge/index.md"
        val image = layout.folder + "/bridge/photo.jpg"
        val otherImage = layout.folder + "/bridge/light.webp"
        val bytes = post("Bridge") + "\n![Dock](./photo.jpg)\n![Light](./light.webp)\n".encodeToByteArray()
        server.commitDirect("site", ".gitattributes", "*.webp filter=lfs\n".encodeToByteArray())
        server.commitDirect("site", otherImage, pointerFor(picture))
        val original = ByteArray(140000) { (it % 239).toByte() }
        server.commitDirect("site", image, original)
        server.commitDirect("site", path, bytes)
        val profile = site.profile.copy(media = MediaRule("", "", "beside-post"), folders = site.profile.folders.map {
            if (it.path == layout.folder) it.copy(bundle = true, fileName = "{slug}/index.md") else it
        })
        val target = Destination(site.address, "main")
        val key = app.sites.open(site, auth(), keys()).use { publisher ->
            publisher.sync()
            val tree = publisher.list()
            app.outbox.revisions.capture(target, profile, tree.single { it.path == path }, bytes, tree)!!
        }
        val opened = app.outbox.revisions.open(key)!!.post.initial
        val edit = opened.copy(strip = listOf(opened.strip.first().copy(description = "New description"), opened.strip.last()))
        val id = app.outbox.saveEdit(null, key, edit)!!
        assertEquals(QueueResult.Queued(path), app.outbox.queueEdit(id, sentAt, target))
        val replacement = post("Another post")
        val tip = server.commitDirect("site", path, replacement)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        val warned = (app.state(id) as NeedsAttention).reason as Attention.Stale
        val taken = setOf(path, image, otherImage)
        for (bad in listOf(null, byteArrayOf(1, 2))) {
            assertEquals(QueueResult.WriteFailed, app.outbox.keepAsNew(id, warned, sentAt, target, taken, { error("bundle") }) { bad })
            assertEquals(NeedsAttention(warned), app.state(id))
            assertEquals(edit, app.outbox.loadEdit(id))
            assertEquals(tip, main())
        }
        val copy = app.sites.open(site, auth(), keys()).use { publisher ->
            app.outbox.keepAsNew(id, warned, sentAt, target, taken, { error("bundle") }) { entry ->
                assertTrue(!Thread.holdsLock(app.outbox))
                assertTrue(entry.path == image || entry.path == otherImage)
                publisher.fetchBlob(entry, 1 shl 20)
            }
        } as QueueResult.Queued
        assertTrue(copy.path != path && copy.path.endsWith("/index.md"))
        val restarted = App()
        now += 5 * second
        assertEquals(SendRun.Finished, restarted.sender.run())
        assertTrue(restarted.outbox.items.value.isEmpty())
        val targetImage = copy.path.substringBeforeLast('/') + "/photo.jpg"
        assertArrayEquals(original, serverBytes(targetImage))
        assertArrayEquals(original, serverBytes(image))
        assertArrayEquals(replacement, serverBytes(path))
        assertTrue("![New description](./photo.jpg)" in serverBytes(copy.path).decodeToString())
        val copiedPointer = copy.path.substringBeforeLast('/') + "/light.webp"
        assertArrayEquals(pointerFor(picture), serverBytes(copiedPointer))
        assertArrayEquals(pointerFor(picture), serverBytes(otherImage))
        assertTrue("![Light](./light.webp)" in serverBytes(copy.path).decodeToString())
        assertEquals(setOf(copy.path, targetImage, copiedPointer),
            server.git("site", "diff", "--name-only", tip, "main").lines().toSet())
    }

    @Test fun existingInterruptedDeleteNeedsEveryMarkedAbsence() {
        val app = App(dying)
        val id = app.existingPost(delete = true)
        now += 5 * second
        assertThrows(Death::class.java) { app.sender.run() }
        assertEquals("", server.git("site", "ls-tree", "main", rain, savedImage))
        val tip = server.commitDirect("site", savedImage, byteArrayOf(9))
        val again = App()
        assertEquals(SendRun.Finished, again.sender.run())
        assertEquals(NeedsAttention(Attention.Uncertain(rain)), again.state(id))
        assertEquals(tip, main())
        assertArrayEquals(byteArrayOf(9), serverBytes(savedImage))
    }

    @Test fun existingUpdateSurvivesProcessDeathBeforeAndAfterPush() {
        val app = App(dyingBeforeThePush)
        app.existingPost(delete = false)
        val before = main()
        now += 5 * second
        assertThrows(Death::class.java) { app.sender.run() }
        assertEquals(before, main())
        assertThrows(Death::class.java) { App(dying).sender.run() }
        val landed = main()
        assertEquals(before, server.git("site", "rev-parse", "main^"))
        val again = App()
        assertEquals(SendRun.Finished, again.sender.run())
        assertEquals(landed, main())
        assertTrue(again.outbox.items.value.isEmpty())
        assertArrayEquals(picture.bytes, serverBytes(savedImage))
    }

    @Test fun queuedPostsGoOutAsOneCommitEachInOnePush() {
        val app = App()
        app.queue("Rain over the old bridge", rain)
        app.queue("Fog over the harbour", fog)
        now += 5 * second
        val before = main()
        val reflog = server.reflogCount("site")
        val pushes = server.pushSessions
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(reflog + 1, server.reflogCount("site"))
        assertEquals(pushes + 1, server.pushSessions)
        assertEquals(listOf("post: Fog over the harbour", "post: Rain over the old bridge"),
            server.git("site", "log", "-2", "--format=%s").lines())
        assertEquals(before, server.git("site", "rev-parse", "main~2"))
        assertEquals("Ola Nowak|ola@example.org|2026-12-02T14:05:12+01:00", server.git("site", "log", "-1", "--format=%an|%ae|%aI"))
        assertArrayEquals(post("Rain over the old bridge"), serverBytes(rain))
        assertArrayEquals(post("Fog over the harbour"), serverBytes(fog))
        assertEquals(emptyList<OutboxItem>(), app.outbox.items.value)
        assertTrue(app.cache(site).posts().map { it.path }.containsAll(listOf(rain, fog)))
    }

    @Test fun aPostQueuedBeforeTheRepositoryMovedGoesToTheNewAddress() {
        val app = App()
        app.queue("Rain over the old bridge", rain)
        now += 5 * second
        assertTrue(repo.dir.copyRecursively(File(server.root, "moved.git")))
        val ready = SiteSetup(app.sites, keys()).move(site, RemoteAddress.parse(server.sshUrl("moved"))!!, auth(), keep = false, declining()) {}
            as ConnectOutcome.Ready
        val before = main()
        assertTrue(app.sites.update { it.movedTo(ready.address.url).copy(generation = ready.generation) })

        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(before, main())
        assertEquals("post: Rain over the old bridge", server.git("moved", "log", "-1", "--format=%s"))
        assertEquals(emptyList<OutboxItem>(), app.outbox.items.value)
        // Home marks the row as sent by comparing with this.
        val moved = checkNotNull(app.sites.load())
        assertEquals(listOf(Destination(moved.repository, "main")), app.outbox.sent.value.map { it.destination })
    }

    @Test fun deathAfterThePushPublishesOnce() {
        val first = App(dying)
        val id = first.queue("Rain over the old bridge", rain)
        now += 5 * second
        assertThrows(Death::class.java) { first.sender.run() }
        val landed = main()

        val again = App()
        assertEquals(SendRun.Finished, again.sender.run())
        assertEquals(1, server.git("site", "log", "--format=%H", "--", rain).lines().size)
        assertEquals(landed, main())
        assertTrue(again.outbox.items.value.none { it.id == id })
        assertTrue(rain in again.cache(site).posts().map { it.path })
    }

    @Test fun editAfterAnUncertainPushIsNotOverwritten() {
        val first = App(dying)
        val id = first.queue("Rain over the old bridge", rain)
        now += 5 * second
        assertThrows(Death::class.java) { first.sender.run() }
        val edited = "---\ntitle: \"Rain, edited on the web\"\n---\n\nSomeone changed it.\n".encodeToByteArray()
        server.commitDirect("site", rain, edited)
        val tip = main()

        val again = App()
        assertEquals(SendRun.Finished, again.sender.run())
        assertEquals(NeedsAttention(Attention.Uncertain(rain)), again.state(id))
        assertArrayEquals(edited, serverBytes(rain))
        assertEquals(tip, main())
    }

    @Test fun fileAtTheExactPathDuringThePushIsNotOverwritten() {
        val app = App()
        val id = app.queue("Rain over the old bridge", rain)
        now += 5 * second
        val foreign = "---\ntitle: \"Rain, from another phone\"\n---\n\nAlso rain.\n".encodeToByteArray()
        val raced = server.moveMainDuringNextPush("site", rain, foreign)
        assertEquals(SendRun.Finished, app.sender.run())
        val renamed = "src/content/post/rain-over-the-old-bridge-2.md"
        assertArrayEquals(foreign, serverBytes(rain))
        assertArrayEquals(post("Rain over the old bridge"), serverBytes(renamed))
        assertEquals(raced, server.git("site", "rev-parse", "main~1"))
        assertTrue(app.outbox.items.value.none { it.id == id })
    }

    @Test fun lateReceiveIsNotPublishedTwice() {
        val app = App()
        val id = app.queue("Rain over the old bridge", rain)
        now += 5 * second
        // An earlier push of this very post lands while this run pushes: the same bytes at the same path.
        val landed = server.moveMainDuringNextPush("site", rain, post("Rain over the old bridge"))
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(landed, server.git("site", "log", "--format=%H", "--", rain))
        assertArrayEquals(post("Rain over the old bridge"), serverBytes(rain))
        assertEquals(emptyList<String>(), server.git("site", "ls-tree", "-r", "--name-only", "main").lines().filter { it.endsWith("-2.md") })
        assertTrue(app.outbox.items.value.none { it.id == id })
    }

    @Test fun lateReceiveAtAnotherReservedNameIsNotPublishedTwice() {
        // A parked row reserves p, so the post goes to p-2; its run dies in publish before anything is pushed.
        val renamed = "src/content/post/rain-over-the-old-bridge-2.md"
        val first = App(dyingBeforeThePush)
        val parked = first.queue("Rain over the old bridge, an older draft", rain)
        now += 5 * second
        first.park(parked)
        val id = first.queue("Rain over the old bridge", rain, queuedAt = renamed)
        now += 5 * second
        assertThrows(Death::class.java) { first.sender.run() }
        // The reservation of p is gone before the replay, and the earlier push of p-2 lands while the replay pushes.
        assertTrue(first.outbox.discard(parked))
        val bytes = post("Rain over the old bridge")
        val landed = server.moveMainDuringNextPush("site", renamed, bytes)
        val again = App()
        assertEquals(SendRun.Finished, again.sender.run())
        val blob = Publishers.blobId(bytes)
        val copies = server.git("site", "ls-tree", "-r", "main").lines().filter { it.split(' ', '\t')[2] == blob }
        assertEquals(listOf(renamed), copies.map { it.substringAfter('\t') })
        assertEquals(emptyList<String>(), server.git("site", "ls-tree", "-r", "--name-only", "main", rain).lines().filter { it.isNotEmpty() })
        assertEquals(landed, server.git("site", "log", "--format=%H", "--", renamed))
        assertTrue(again.outbox.items.value.none { it.id == id })
    }

    @Test fun replayCannotRecreateAPostMovedToAnotherPathBeforeThePush() {
        val first = App(dyingBeforeThePush)
        val id = first.queue("Rain over the old bridge", rain)
        now += 5 * second
        assertThrows(Death::class.java) { first.sender.run() }
        val destination = "src/content/post/moved.md"
        val bytes = post("Rain over the old bridge")
        val moved = server.moveMainDuringNextPush("site", destination, bytes)
        val again = App()
        assertEquals(SendRun.Finished, again.sender.run())
        assertEquals(moved, main())
        assertEquals(NeedsAttention(Attention.Uncertain(rain)), again.state(id))
        assertEquals("", server.git("site", "ls-tree", "main", rain))
        assertArrayEquals(bytes, serverBytes(destination))
    }

    @Test fun movedBranchIsRebuiltOnTheNewTip() {
        val app = App()
        app.queue("Rain over the old bridge", rain)
        now += 5 * second
        val raced = server.moveMainDuringNextPush("site", "README.md", "# Site fixture, moved\n".encodeToByteArray())
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(raced, server.git("site", "rev-parse", "main~1"))
        assertEquals("post: Rain over the old bridge", server.git("site", "log", "-1", "--format=%s"))
        assertArrayEquals(post("Rain over the old bridge"), serverBytes(rain))
        assertEquals(emptyList<OutboxItem>(), app.outbox.items.value)
    }

    @Test fun hookRefusalKeepsTheServerMessage() {
        val app = App()
        val id = app.queue("Rain over the old bridge", rain)
        now += 5 * second
        server.rejectPushesWithHook("site", "Posts are closed today")
        val tip = main()
        assertEquals(SendRun.Finished, app.sender.run())
        val reason = (app.state(id) as NeedsAttention).reason as Attention.PushRefused
        assertTrue(reason.message, reason.message.lines().contains("Posts are closed today"))
        assertEquals(tip, main())
    }

    @Test fun losingFilteringNeedsApprovalBeforeAColdSenderCanResume() {
        val app = App()
        val id = app.queue("Rain over the old bridge", rain)
        now += 5 * second
        val before = main()
        server.git("site", "config", "uploadpack.allowFilter", "false")
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(NeedsAttention(Attention.NoFilter), app.state(id))
        assertEquals(before, main())

        val setup = SiteSetup(app.sites, keys())
        var bytes = 0L
        fun rebuild(approve: Boolean): ConnectOutcome {
            val choice = SetupDownload({ pending, branch ->
                assertEquals("main", branch)
                if (approve) pending.approve() else pending.cancel()
            }, { bytes = it })
            return setup.rebuild(site, auth(), choice) {}
        }
        assertEquals(ConnectOutcome.Failed, rebuild(false))
        assertEquals(site, app.sites.load())
        assertEquals(0L, bytes)
        assertEquals(NeedsAttention(Attention.NoFilter), app.state(id))

        val ready = rebuild(true) as ConnectOutcome.Ready
        assertTrue(bytes > 0)
        assertTrue(!app.sites.adoptDownload(site, ready.copy(replacesTip = "0".repeat(40))) { true })
        assertTrue(!app.sites.adoptDownload(site, ready) { false })
        assertEquals(site, app.sites.load())
        assertTrue(app.sites.adoptDownload(site, ready) { true })
        val next = site.copy(generation = ready.generation)
        assertEquals(next, app.sites.load())
        assertTrue(!app.sites.generationDir(site).exists())
        OutboxActions(app.outbox, app.sites, app::cache, RecordingScheduler()) { sentAt }
            .retryDownload(Destination(site.address, "main"))
        val cold = App()
        assertEquals(SiteRepoBuilder.POSTS, cold.cache(next).posts().size)
        assertEquals(SendRun.Finished, cold.sender.run())
        assertEquals(before, server.git("site", "rev-parse", "main~1"))
        assertArrayEquals(post("Rain over the old bridge"), serverBytes(rain))
        assertTrue(cold.outbox.items.value.isEmpty())
    }

    @Test fun revokedWriteAccessIsReadOnly() {
        val app = App()
        app.queue("Rain over the old bridge", rain)
        now += 5 * second
        assertEquals(SendRun.Finished, app.sender.run())
        server.authorize(key.publicLine, readOnly = true)
        val id = app.queue("Fog over the harbour", fog)
        now += 5 * second
        val tip = main()
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(NeedsAttention(Attention.ReadOnly), app.state(id))
        assertEquals(tip, main())
    }

    @Test fun changedHostKeyIsNeverTrusted() {
        keys().trustForTest(offer.copy(fingerprint = "SHA256:" + "B".repeat(43)))
        val pins = File(siteDir, "host-keys.json")
        val before = pins.readBytes()
        val app = App()
        val id = app.queue("Rain over the old bridge", rain)
        now += 5 * second
        val tip = main()
        assertEquals(SendRun.Finished, app.sender.run())
        assertEquals(NeedsAttention(Attention.KeyChanged("127.0.0.1", server.sshPort)), app.state(id))
        assertArrayEquals(before, pins.readBytes())
        assertEquals(tip, main())
    }
}
