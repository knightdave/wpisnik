package pl.rycerz.wpisnik

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.data.AppPrefs
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.CredentialsUnreadable
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.LocalPhotoRef
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteSetup
import pl.rycerz.wpisnik.data.open
import pl.rycerz.wpisnik.data.trustForTest
import pl.rycerz.wpisnik.data.waitingForThePermit
import java.io.File
import java.time.OffsetDateTime
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = TestWpisnikApp::class)
class AppContainerTest {
    private val app = ApplicationProvider.getApplicationContext<TestWpisnikApp>()
    private val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val site = Site("git@git.example.org:ola/blog.git", null, workedExample, resolvedBranch = "main")
    private fun container() = AppContainer(app, { aes })

    @Test fun storesLiveUnderOneSiteDirectory() {
        val c = container()
        assertEquals(File(app.filesDir, "sites/main"), c.siteDir)
        assertTrue(c.siteStore.childFolders)
        assertNull(c.openPublisher())
        c.credentials.ensureSshKey()
        assertTrue(File(c.siteDir, "credentials/ssh-key.enc").isFile)
        val offer = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43))
        c.hostKeys.trustForTest(offer)
        val pins = File(c.siteDir, "host-keys.json")
        assertTrue(pins.isFile)
        assertEquals(HostKeyStore.Verdict.Trusted, HostKeyStore(pins).verdict(offer))
    }

    @Test fun applicationSharesItsContainerAndPreferenceFlow() {
        val c = app.container
        assertSame(c, app.container)
        assertSame(c.credentials, app.container.credentials)
        assertSame(c.siteStore, app.container.siteStore)
        assertSame(c.hostKeys, app.container.hostKeys)
        val other = AppPrefs(app)
        assertSame(other.dynamicColor, c.prefs.dynamicColor)
        assertFalse(c.prefs.dynamicColor.value)
        assertTrue(other.setDynamicColor(true))
        assertTrue(c.prefs.dynamicColor.value)
        assertTrue(c.prefs.setDynamicColor(false))
        assertFalse(other.dynamicColor.value)
    }

    @Test fun testApplicationCanOverrideItsOfflineDefaults() {
        val c = app.container
        assertEquals(OffsetDateTime.parse("2026-12-02T14:05:12+01:00"), c.clock())
        assertSame(OfflinePublisher, c.openPublisher())
        assertThrows(GitError.NoConnection::class.java) { c.openPublisher()!!.check() }
        val address = RemoteAddress.parse(site.address)!!
        val auth = Auth.SshKey(c.credentials.ensureSshKey().privateKey)
        assertEquals(ConnectOutcome.NoConnection, c.siteSetup().connect(address, auth))
        val setup = SiteSetup(c.siteStore, c.hostKeys) { _, _, _ -> OfflinePublisher }
        app.setupFactory = { assertSame(c, it); setup }
        app.publisherFactory = { assertSame(c, it); null }
        assertSame(setup, c.siteSetup())
        assertNull(c.openPublisher())
    }

    @Test fun noSiteIsNullButAnUnusableKeyThrows() {
        val c = container()
        val encryptedKey = File(c.siteDir, "credentials/ssh-key.enc")
        assertNull(c.openPublisher())
        assertTrue(c.siteStore.save(site))
        assertThrows(CredentialsUnreadable::class.java) { c.openPublisher() }
        assertFalse(encryptedKey.exists())
        c.credentials.ensureSshKey()
        encryptedKey.writeBytes(ByteArray(5))
        assertThrows(CredentialsUnreadable::class.java) { c.openPublisher() }
        assertEquals(5L, encryptedKey.length())
    }

    @Test fun openPublisherKeepsTheRequestedBranchAndRepositoryGeneration() {
        val c = container()
        val generation = c.siteStore.newGeneration()
        val stored = site.copy(generation = generation.name)
        val auth = Auth.SshKey(c.credentials.ensureSshKey().privateKey)
        assertTrue(c.siteStore.save(stored))
        c.siteStore.open(stored, auth, c.hostKeys).close() // Initialize the bare local repository without a fetch.
        checkNotNull(c.openPublisher()).use { assertTrue(it.list().isEmpty()) }
        assertTrue(File(generation, "repo/config").isFile)
        assertEquals(listOf(generation.name), File(c.siteDir, "gen").list()?.toList())
    }

    @Test fun openPublisherRetriesOnceWhenTheGenerationChanges() {
        val c = container()
        val old = site.copy(generation = c.siteStore.newGeneration().name)
        val next = site.copy(generation = c.siteStore.newGeneration().name)
        assertTrue(c.siteStore.save(old))
        val auth = Auth.SshKey(c.credentials.ensureSshKey().privateKey)
        val pool = Executors.newCachedThreadPool()
        try {
            val user = c.siteStore.open(old, auth, c.hostKeys)
            // Repair waits for the repository first; Home's refresh loads the old record and waits behind it.
            val adoption = pool.waitingForThePermit { c.siteStore.save(next) }
            val refresh = pool.waitingForThePermit { c.openPublisher() }
            user.close()
            assertTrue(auth.privateKey.all { it == 0.toByte() })
            assertTrue(adoption.get(10, SECONDS))
            checkNotNull(refresh.get(10, SECONDS)).use { assertTrue(it.list().isEmpty()) }
            assertFalse(c.siteStore.generationDir(old).exists())
            assertTrue(File(c.siteStore.generationDir(next), "repo/config").isFile)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun startUpSweepsGenerationsTheRecordDoesNotName() {
        val c = container()
        val keep = c.siteStore.newGeneration()
        val stale = c.siteStore.newGeneration()
        assertTrue(c.siteStore.save(site.copy(generation = keep.name)))
        File(stale, "repo").mkdirs()
        container() // The next process constructs its container.
        assertTrue(keep.isDirectory)
        assertFalse(stale.exists())
    }

    @Test fun startupKeepsTheDeliveredPreviewButRemovesAbandonedWritesAndOtherPreviews() {
        val c = container()
        val saved = site.copy(generation = c.siteStore.newGeneration().name)
        assertTrue(c.siteStore.save(saved))
        val post = "src/content/post/bay.md"
        val image = "public/media/bay.webp"
        val blob = "---\ntitle: Bay\n---\n\n![Water](/media/bay.webp)\n".toByteArray()
        val id = Publishers.blobId(blob)
        val ref = LocalPhotoRef(image, Publishers.blobId("picture".toByteArray()), "a".repeat(64))
        val publisher = object : Publisher by OfflinePublisher {
            override fun list(prefix: String) = listOf(TreeEntry(post, id, 0x81a4), TreeEntry(image, ref.blob, 0x81a4))
                .filter { it.path.startsWith(prefix) }
            override fun read(path: String) = blob
        }
        val rows = c.postCache(saved).update(publisher, saved.profile, mapOf((post to id) to ref))
        assertEquals(ref, rows.single().thumbnail)
        val dir = File(app.cacheDir, "post-previews").apply { mkdirs() }
        val keep = File(dir, ref.sha256).apply { writeText("delivered") }
        val partial = File(dir, ref.sha256 + ".tmp").apply { writeText("unfinished") }
        val stale = File(dir, "b".repeat(64)).apply { writeText("stale") }
        assertEquals(ref, container().postCache(saved).posts().single().thumbnail)
        assertEquals("delivered", keep.readText())
        assertFalse(partial.exists())
        assertFalse(stale.exists())
    }

    @Test fun openingTheAppAddsTheTimeToADateFormatSavedEarlier() {
        val c = container()
        val dayOnly = workedExample.copy(folders = workedExample.folders.map { folder ->
            if (folder.path != "src/content/post") folder else folder.copy(template = folder.template.map {
                if (it.kind == "date") it.copy(style = "double d-mmm-yyyy") else it
            })
        })
        val saved = site.copy(generation = c.siteStore.newGeneration().name, profile = dayOnly)
        assertTrue(c.siteStore.save(saved))
        c.onAppOpened()
        assertEquals(saved, c.siteStore.load())

        fun openWithADateIn(key: String) {
            val blob = "---\ntitle: Bay\n$key: \"2024-07-12T22:17:09.476Z\"\n---\n\nWater\n".toByteArray()
            val publisher = object : Publisher by OfflinePublisher {
                override fun list(prefix: String) = listOf(TreeEntry("src/content/post/bay.md", Publishers.blobId(blob), 0x81a4))
                    .filter { it.path.startsWith(prefix) }
                override fun read(path: String) = blob
            }
            c.postCache(saved).update(publisher, saved.profile)
            c.onAppOpened()
        }
        openWithADateIn("date")
        assertEquals("It still counts as one of the newest posts", listOf("src/content/post/bay.md" to ""),
            c.postCache(saved).dates(saved.profile))
        assertEquals("New posts write publishDate, which has no time yet", saved, c.siteStore.load())
        openWithADateIn("publishDate")
        assertEquals(saved.copy(profile = workedExample), c.siteStore.load())
    }

    @Test fun postCacheFollowsTheSuppliedGenerationNotTheActiveRecord() {
        val c = container()
        val keep = site.copy(generation = c.siteStore.newGeneration().name)
        val other = site.copy(generation = c.siteStore.newGeneration().name)
        assertTrue(c.siteStore.save(keep))
        val blob = "---\ntitle: A new post\n---\n\nBody\n".toByteArray()
        val publisher = object : Publisher by OfflinePublisher {
            private val path = "src/content/post/a.md"
            override fun list(prefix: String) = listOf(TreeEntry(path, Publishers.blobId(blob), 0x81a4))
                .filter { it.path.startsWith(prefix) }
            override fun read(path: String) = blob
        }
        val posts = c.postCache(other).update(publisher, other.profile)
        assertEquals(listOf("A new post"), posts.map { it.title })
        assertTrue(File(c.siteStore.generationDir(other), "post-cache.json").isFile)
        assertEquals(posts, c.postCache(other).posts())
        assertTrue(c.postCache(keep).posts().isEmpty())
        assertFalse(File(c.siteDir, "post-cache.json").exists())
        assertTrue(c.siteStore.save(other))
        assertFalse(c.siteStore.generationDir(keep).exists())
        assertEquals(posts, container().postCache(other).posts())
    }

    @Test fun postCacheIsSharedPerGeneration() {
        val c = container()
        val a = site.copy(generation = c.siteStore.newGeneration().name)
        val b = site.copy(generation = c.siteStore.newGeneration().name)
        assertTrue(c.siteStore.save(a))
        val home = c.postCache(a)
        assertSame(home, c.postCache(a.copy(resolvedBranch = "preview")))
        val other = c.postCache(b)
        assertNotSame(home, other)
        // Looking up another generation retires nothing: A's lookup still returns Home's object, its lock and its change flow.
        val sender = c.postCache(a)
        assertSame(home, sender)
        val before = home.changes.value
        val blob = "---\ntitle: A new post\n---\n\nBody\n".toByteArray()
        val publisher = object : Publisher by OfflinePublisher {
            private val path = "src/content/post/a.md"
            override fun list(prefix: String) = listOf(TreeEntry(path, Publishers.blobId(blob), 0x81a4))
                .filter { it.path.startsWith(prefix) }
            override fun read(path: String) = blob
        }
        sender.update(publisher, a.profile)
        assertTrue(home.changes.value > before)
        assertEquals(listOf("A new post"), home.posts().map { it.title })
        // Adoption retires A, and only then is its cache dropped.
        assertTrue(c.siteStore.save(b))
        assertSame(other, c.postCache(b))
        assertNotSame(home, c.postCache(a))
        // Clear retires every generation.
        assertTrue(c.siteStore.clear())
        assertNotSame(other, c.postCache(b))
    }

    @Test fun siteNameFallsBackToRepositoryName() {
        val c = container()
        assertEquals("blog", c.siteName(site))
        assertEquals("blog.example.org", c.siteName(site.copy(profile = workedExample.copy(siteUrl = "https://blog.example.org:8443/path"))))
        assertEquals("blog", c.siteName(site.copy(profile = workedExample.copy(siteUrl = "https://invalid host/path"))))
        assertEquals("not a remote", c.siteName(site.copy(address = "not a remote")))
    }
}
