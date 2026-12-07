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
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.data.AppPrefs
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.SettingsStorageQueue
import pl.rycerz.wpisnik.data.Site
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
        SiteStore(tmp.root).also {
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
    // Each cure, and whether it ran on the storage worker's dispatcher rather than the main one.
    private val cures = mutableListOf<Boolean>()

    @Before fun main() = Dispatchers.setMain(StandardTestDispatcher())

    @After fun resetMain() {
        models.clear()
        Dispatchers.resetMain()
    }

    private fun TestScope.vm(hostKeys: HostKeyStore = keys): SettingsViewModel {
        val storage = StandardTestDispatcher(testScheduler)
        val factory = viewModelFactory {
            initializer {
                SettingsViewModel(
                    AppPrefs(ctx), sites, hostKeys, SettingsStorageQueue(Marking(storage)),
                    cure = { cures += onWorker.get() },
                ) { "blog" }
            }
        }
        return ViewModelProvider(models, factory)[SettingsViewModel::class.java].also { runCurrent() }
    }

    private val SettingsViewModel.loaded get() = requireNotNull(state.value)

    /** Marks what it runs, so a cure can tell that it ran on the storage worker. */
    private class Marking(private val inner: CoroutineDispatcher) : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) = inner.dispatch(context, Runnable {
            onWorker.set(true)
            try {
                block.run()
            } finally {
                onWorker.set(false)
            }
        })
    }

    private companion object {
        val onWorker: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
    }

    /**
     * After a key is pinned and after the author is saved, the items a pin or an author cures are retried, once, on the
     * storage worker; a pin that does not answer PINNED and an author that is not saved retry nothing.
     */
    @Test fun pinAndAuthorRetryCuredItems() = runTest {
        val m = vm()
        val shown = m.loaded.keyChallenge!!
        val c = b.copy(fingerprint = "SHA256:" + "C".repeat(43))
        assertFalse(keys.accept(c))
        assertEquals(HostKeyStore.PinResult.STALE, m.trustNewKey(shown).await())
        assertEquals(emptyList<Boolean>(), cures)
        val blocker = File(tmp.root, "hk.json.tmp/child")
        assertTrue(blocker.parentFile!!.mkdir())
        assertTrue(blocker.createNewFile())
        assertEquals(HostKeyStore.PinResult.WRITE_FAILED, m.trustNewKey(m.loaded.keyChallenge!!).await())
        assertEquals(emptyList<Boolean>(), cures)
        assertTrue(blocker.delete())
        assertEquals(HostKeyStore.PinResult.PINNED, m.trustNewKey(m.loaded.keyChallenge!!).await())
        assertEquals(listOf(true), cures)

        m.openAuthor()
        val edit = m.loaded.authorEdit!!
        // The site record cannot be replaced: the save fails.
        assumeFalse(System.getProperty("user.name") == "root")
        assertTrue(tmp.root.setWritable(false))
        try {
            m.saveAuthor(edit.id, "Ola", "ola@example.invalid")
            runCurrent()
            assertEquals(AuthorSaveStatus.Failed, m.loaded.authorEdit!!.status)
            assertEquals(listOf(true), cures)
        } finally {
            assertTrue(tmp.root.setWritable(true))
        }
        m.saveAuthor(edit.id, "Ola", "ola@example.invalid")
        runCurrent()
        assertNull(m.loaded.authorEdit)
        assertEquals(Identity("Ola", "ola@example.invalid"), sites.load()!!.author)
        assertEquals(listOf(true, true), cures)
    }

    @Test fun stateReflectsSiteKeysAndPrefs() = runTest {
        val s = vm().loaded
        assertEquals("git.example.org", s.host)
        assertEquals(2, s.listedFolders)
        assertEquals(listOf("en", "pl"), s.languages)
        assertEquals(HostKeyStore.Mismatch(a, b), s.keyChanged)
        assertEquals(b, s.keyChallenge!!.offered)
        assertEquals(HostKeyStore.Verdict.Changed(a), s.keyChallenge!!.previous)
        assertEquals(2048, s.photoSize)
        assertFalse(s.dynamicColor)
        assertNull(s.author)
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
