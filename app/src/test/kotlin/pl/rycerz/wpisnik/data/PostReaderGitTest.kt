package pl.rycerz.wpisnik.data

import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.GitTestServer
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.SiteRepoBuilder
import pl.rycerz.wpisnik.core.git.SshKeys
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.outbox.Outbox

class PostReaderGitTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout.seconds(120)
    private lateinit var server: GitTestServer
    private lateinit var site: Site
    private val siteDir get() = File(folder.root, "site")
    private val store by lazy { SiteStore(siteDir) }
    private val keys by lazy { HostKeyStore(File(siteDir, "keys.json")) }
    private val outbox by lazy { Outbox(File(siteDir, "outbox")) { 0L } }
    private val pair = SshKeys.generateEd25519("ola@example.org")
    private val auth get() = Auth.SshKey(pair.privateKey.copyOf())
    private var requests = 0
    private val reader by lazy { PostReader(store, outbox, keys, folder.root) { requests++; auth } }
    private val path = "src/content/post/bridge.md"
    private val image = "public/media/old.jpg"
    private val bytes = "---\ntitle: Bridge\n---\n\nFog\n\n![Pier](/media/old.jpg)\n".encodeToByteArray()
    private val id = Publishers.blobId(bytes)
    private val original = ByteArray(170000) { (it % 211).toByte() }

    @Before fun setUp() {
        server = GitTestServer(folder.newFolder("remote"))
        SiteRepoBuilder.build(server.root, "site")
        server.authorize(pair.publicLine)
        assertTrue(siteDir.mkdirs())
        keys.trustForTest(HostKeyOffer("127.0.0.1", server.sshPort, "ssh-ed25519", server.hostKeyFingerprint))
        val ready = SiteSetup(store, keys).connect(RemoteAddress.parse(server.sshUrl("site"))!!, auth) as ConnectOutcome.Ready
        val profile = ready.profile.copy(media = MediaRule("public/media", "/media", "sha256-sharded"))
        site = Site(ready.address.url, null, profile, resolvedBranch = ready.branch, generation = ready.generation)
        assertTrue(store.create(site))
        server.commitDirect("site", path, bytes)
        server.commitDirect("site", image, original)
        store.open(site, auth, keys).use { it.sync() }
    }

    @After fun close() {
        if (::server.isInitialized) server.close()
    }

    @Test fun cachedPostOpensWhileThePublisherIsBusyAndDoesNotSaveADraft() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            store.open(site, auth, keys).use {
                val opened = pool.submit(Callable { reader.open(site, path, id) }).get(5, SECONDS)
                val revision = outbox.revisions.open(opened)!!
                assertEquals(path, revision.post.entry.path)
                assertEquals("Pier", revision.post.photos.single().description)
                assertTrue(outbox.items.value.isEmpty())
                assertEquals(0, requests)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun loadOnlyTheOpenedPhotoAfterItsNameIsReused() {
        val opened = reader.open(site, path, id)
        val revision = outbox.revisions.open(opened)!!
        assertEquals(0, requests)
        server.commitDirect("site", image, byteArrayOf(1, 2, 3))
        server.commitDirect("site", path, "Newer".encodeToByteArray())
        store.open(site, auth, keys).use { it.sync() }
        assertThrows(PostChanged::class.java) { reader.open(site, path, id) }
        assertNull(reader.photo(site, revision, "https://example.org/other.jpg"))
        assertEquals(0, requests)
        // A sign-in repair between opening the post and reading its photo changes the generation.
        val next = SiteSetup(store, keys).connect(RemoteAddress.parse(site.address)!!, auth) as ConnectOutcome.Ready
        assertTrue(store.save(site.copy(generation = next.generation)))
        assertArrayEquals(original, reader.photo(site, revision, image))
        var saved = false
        reader.whileCurrent(site) { saved = true }
        assertTrue(saved)
        assertEquals(1, requests)
        assertTrue(outbox.items.value.isEmpty())
        assertNull(revision.post.render(revision.post.initial))
        assertEquals("Pier", revision.post.initial.strip.single().description)
    }
}
