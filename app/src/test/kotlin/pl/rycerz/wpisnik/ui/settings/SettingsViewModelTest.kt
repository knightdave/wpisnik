package pl.rycerz.wpisnik.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.RemoteAddress
import kotlinx.serialization.json.Json
import pl.rycerz.wpisnik.data.AppPrefs
import pl.rycerz.wpisnik.data.ChildRepository
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.SettingsStorageQueue
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.core.git.LfsTarget
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.trustForTest
import pl.rycerz.wpisnik.workedExample
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class SettingsViewModelTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val a = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43))
    private val b = a.copy(fingerprint = "SHA256:" + "B".repeat(43))
    private val sites by lazy {
        SiteStore(tmp.root, {}).also {
            assertTrue(it.save(Site("git@git.example.org:ola/blog.git", "main", workedExample)))
        }
    }
    private val keys by lazy {
        HostKeyStore(File(tmp.root, "hk.json")).also {
            it.trustForTest(a)
            assertFalse(it.accept(b))
        }
    }

    private val models = ViewModelStore()
    // The cures that ran; they run on the process's scope (here [background]), never inside the storage queue.
    private val cures = mutableListOf<String>()
    private val background = Held()

    @Before fun main() = Dispatchers.setMain(StandardTestDispatcher())

    @After fun resetMain() {
        models.clear()
        Dispatchers.resetMain()
    }

    private fun TestScope.vm(hostKeys: HostKeyStore = keys): SettingsViewModel {
        val factory = viewModelFactory {
            initializer {
                SettingsViewModel(
                    AppPrefs(ctx), sites, hostKeys, SettingsStorageQueue(StandardTestDispatcher(testScheduler)),
                    cure = { cures += "cure" }, background = CoroutineScope(background),
                ) { "blog" }
            }
        }
        return ViewModelProvider(models, factory)[SettingsViewModel::class.java].also { runCurrent() }
    }

    private val SettingsViewModel.loaded get() = requireNotNull(state.value)

    /** The process's scope, busy elsewhere: it keeps what is dispatched to it until [release]. */
    private class Held : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun release() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    /**
     * After a key is pinned and after the author is saved, the items a pin or an author cures are retried, once, on the
     * process's scope: neither the pin's answer nor a later write of the storage queue waits for that cure. A pin that
     * does not answer PINNED and an author that is not saved retry nothing.
     */
    @Test fun pinAndAuthorRetryCuredItems() = runTest {
        val m = vm()
        val shown = m.loaded.keyChallenge!!
        val c = b.copy(fingerprint = "SHA256:" + "C".repeat(43))
        assertFalse(keys.accept(c))
        assertEquals(HostKeyStore.PinResult.STALE, m.trustNewKey(shown).await())
        val blocker = File(tmp.root, "hk.json.tmp/child")
        assertTrue(blocker.parentFile!!.mkdir())
        assertTrue(blocker.createNewFile())
        assertEquals(HostKeyStore.PinResult.WRITE_FAILED, m.trustNewKey(m.loaded.keyChallenge!!).await())
        assertTrue(blocker.delete())
        background.release()
        assertEquals(emptyList<String>(), cures)
        // The cure is held: the pin still answers, and a later write of the queue still runs.
        assertEquals(HostKeyStore.PinResult.PINNED, m.trustNewKey(m.loaded.keyChallenge!!).await())
        m.setPhotoSize(1600)
        runCurrent()
        assertEquals(1600, AppPrefs(ctx).photoSize.value)
        assertEquals(emptyList<String>(), cures)
        background.release()
        assertEquals(listOf("cure"), cures)

        m.openAuthor()
        val edit = m.loaded.authorEdit!!
        // The site record cannot be replaced (a directory stands where its new copy is written): the save fails.
        val siteBlocker = File(tmp.root, "site.json.tmp/child")
        assertTrue(siteBlocker.parentFile!!.mkdir())
        assertTrue(siteBlocker.createNewFile())
        m.saveAuthor(edit.id, "Ola", "ola@example.invalid")
        runCurrent()
        background.release()
        assertEquals(AuthorSaveStatus.Failed, m.loaded.authorEdit!!.status)
        assertEquals(listOf("cure"), cures)
        assertTrue(siteBlocker.delete())
        assertTrue(siteBlocker.parentFile!!.delete())
        m.saveAuthor(edit.id, "Ola", "ola@example.invalid")
        runCurrent()
        assertNull(m.loaded.authorEdit)
        assertEquals(Identity("Ola", "ola@example.invalid"), sites.load()!!.author)
        assertEquals(listOf("cure"), cures)
        background.release()
        assertEquals(listOf("cure", "cure"), cures)
    }

    @Test fun stateReflectsSiteKeysAndPrefs() = runTest {
        val model = vm()
        val s = model.loaded
        assertEquals("git.example.org", s.host)
        assertEquals(RemoteAddress.Kind.SSH, s.connection)
        assertEquals(2, s.listedFolders)
        assertEquals(listOf("en", "pl"), s.languages)
        assertEquals(HostKeyStore.Mismatch(a, b), s.keyChanged)
        assertEquals(b, s.keyChallenge!!.offered)
        assertEquals(HostKeyStore.Verdict.Changed(a), s.keyChallenge!!.previous)
        assertEquals(2048, s.photoSize)
        assertEquals(50, s.photoCount)
        assertFalse(s.dynamicColor)
        assertNull(s.author)

        // An earlier SSH connection can have used the same host and port as HTTPS.
        keys.trustForTest(a.copy(port = 443))
        assertFalse(keys.accept(b.copy(port = 443)))
        assertTrue(sites.update { it.copy(address = "https://git.example.org/ola/blog.git") })
        model.reload()
        runCurrent()
        assertEquals(RemoteAddress.Kind.HTTPS, model.loaded.connection)
        assertNull(model.loaded.keyChanged)
        assertNull(model.loaded.keyChallenge)
    }
    @Test fun editsPersist() = runTest {
        val m = vm()
        m.openAuthor()
        val edit = m.loaded.authorEdit!!
        m.saveAuthor(edit.id, " ", "x")
        runCurrent()
        assertEquals(edit, m.loaded.authorEdit)
        assertNull(sites.load()!!.author)
        m.saveAuthor(edit.id, " Ola ", " ola@example.invalid ")
        runCurrent()
        assertNull(m.loaded.authorEdit)
        assertEquals(Identity("Ola", "ola@example.invalid"), SiteStore(tmp.root).load()!!.author)
        m.setPhotoSize(1600)
        runCurrent()
        assertEquals(1600, AppPrefs(ctx).photoSize.value)
        m.setPhotoCount(20)
        runCurrent()
        assertEquals(20, AppPrefs(ctx).photoCount.value)
        assertEquals(20, m.loaded.photoCount)
        m.toggleDynamicColor()
        runCurrent()
        assertTrue(AppPrefs(ctx).dynamicColor.value)
        m.toggleStartFormatted()
        runCurrent()
        assertTrue(m.loaded.startFormatted)
        assertTrue(AppPrefs(ctx).startFormatted.value)
        m.setDefaultLanguage("pl")
        runCurrent()
        assertEquals("pl", m.loaded.defaultLanguage)
        assertEquals("pl", AppPrefs(ctx).defaultLanguage.value)
    }
    @Test fun trustNewKeyReplacesOnlyTheKeyTheDialogShowed() = runTest {
        val m = vm()
        val shown = m.loaded.keyChallenge!!
        assertEquals(b, shown.offered)
        val c = b.copy(fingerprint = "SHA256:" + "C".repeat(43))
        assertFalse(keys.accept(c))   // C was seen while the dialog showed B
        assertEquals(HostKeyStore.PinResult.STALE, m.trustNewKey(shown).await())
        assertEquals(HostKeyStore.Verdict.Changed(a), keys.verdict(b))
        assertEquals(HostKeyStore.Mismatch(a, c), m.loaded.keyChanged)
        assertFalse(m.loaded.trustFailed)
        assertEquals(HostKeyStore.PinResult.PINNED, m.trustNewKey(m.loaded.keyChallenge!!).await())
        assertTrue(keys.accept(c))
        assertNull(m.loaded.keyChanged)
    }
    @Test fun unreadablePinFileIsReplacedFromTheRow() = runTest {
        val m = vm()
        File(tmp.root, "hk.json").writeText("{")
        assertFalse(keys.accept(b))
        m.reload()
        runCurrent()
        assertEquals(HostKeyStore.Mismatch(null, b), m.loaded.keyChanged)
        val shown = m.loaded.keyChallenge!!
        assertEquals(HostKeyStore.Verdict.Changed(null), shown.previous)
        assertEquals(HostKeyStore.PinResult.PINNED, m.trustNewKey(shown).await())
        assertEquals(HostKeyStore.Verdict.Trusted, keys.verdict(b))
    }
    // R3-5: a change recorded before a restart is shown, but trusting it needs a fresh sighting
    @Test fun afterARestartTrustNeedsAFreshSighting() = runTest {
        keys // The earlier process recorded Mismatch(a, b).
        val restarted = HostKeyStore(File(tmp.root, "hk.json"))
        val m = vm(restarted)
        assertEquals(HostKeyStore.Mismatch(a, b), m.loaded.keyChanged)
        assertNull(m.loaded.keyChallenge)
        assertFalse(restarted.accept(b)) // Home's refresh saw it again.
        runCurrent()
        assertEquals(b, m.loaded.keyChallenge!!.offered)
    }
    @Test fun aFailedTrustWriteIsShownAndTheSameChallengeCanBeRetried() = runTest {
        val m = vm()
        val shown = m.loaded.keyChallenge!!
        val blocker = File(tmp.root, "hk.json.tmp/child")
        assertTrue(blocker.parentFile!!.mkdir())
        assertTrue(blocker.createNewFile())
        assertEquals(HostKeyStore.PinResult.WRITE_FAILED, m.trustNewKey(shown).await())
        assertTrue(m.loaded.trustFailed)
        assertEquals(HostKeyStore.Verdict.Changed(a), keys.verdict(b))

        assertTrue(blocker.delete())
        assertEquals(HostKeyStore.PinResult.PINNED, m.trustNewKey(shown).await())
        assertFalse(m.loaded.trustFailed)
        assertEquals(HostKeyStore.Verdict.Trusted, keys.verdict(b))
    }
    @Test fun forgettingPhotoAccessDoesNotChangeTheGitConnection() = runTest {
        val site = sites.load()!!
        val host = "https://photos.example.org"
        val target = LfsTarget(site.address, "$host/album", host)
        sites.approvedPhotos(site, target, null)
        assertTrue(sites.allowPhotos(sites.photoRequest(site, target)!!, null) { it() })
        val m = vm()
        val shown = m.loaded.photos!!
        sites.approvedPhotos(site, target, setOf("https://storage.example.org"))
        m.forgetPhotos(shown)
        runCurrent()
        assertTrue(m.loaded.forgetFailed)
        assertEquals(setOf(host), m.loaded.photos!!.allowed)
        val current = m.loaded.photos!!
        m.forgetPhotos(current)
        runCurrent()
        assertFalse(m.loaded.forgetFailed)
        assertNull(m.loaded.photos)
        assertEquals(site, sites.load())

        // Load a previously connected folder with its own grant.
        val child = ChildRepository("src", "../writing.git", null, "git@git.example.org:ola/writing.git",
            null, "main", "1".repeat(40), "1".repeat(40), "b".repeat(16), "c".repeat(32), a.fingerprint)
        val grant = current.copy(connection = child.generation)
        val connected = site.copy(children = listOf(child), folderPhotos = mapOf(child.path to grant))
        File(tmp.root, "site.json").writeText(Json.encodeToString(connected))
        m.reload()
        runCurrent()
        assertEquals(grant, m.loaded.folderPhotos[child.path])
        m.forgetPhotos(shown, child.path)
        runCurrent()
        assertEquals(child.path, m.loaded.failedFolder)
        assertFalse(m.loaded.forgetFailed)
        m.forgetPhotos(grant, child.path)
        runCurrent()
        assertNull(m.loaded.failedFolder)
        assertEquals(connected.copy(folderPhotos = emptyMap()), sites.load())
    }

    @Test fun reloadShowsWhatWherePostsGoChanged() = runTest {
        val m = vm()
        assertTrue(sites.update { site ->
            site.copy(profile = site.profile.copy(folders = site.profile.folders.map { it.copy(listed = true) }))
        })
        m.reload()
        runCurrent()
        assertEquals(3, m.loaded.listedFolders)
    }
}
