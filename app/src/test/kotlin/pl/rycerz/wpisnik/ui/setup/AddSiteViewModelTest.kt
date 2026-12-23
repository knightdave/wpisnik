package pl.rycerz.wpisnik.ui.setup

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.GitTestServer
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.SiteRepoBuilder
import pl.rycerz.wpisnik.core.git.SshKeys
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.CredentialStore
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.SetupDownload
import pl.rycerz.wpisnik.data.SetupStage
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.ChildRepository
import pl.rycerz.wpisnik.data.ChildRequest
import pl.rycerz.wpisnik.data.connect
import pl.rycerz.wpisnik.data.mapping
import pl.rycerz.wpisnik.data.SiteSetup
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.open
import pl.rycerz.wpisnik.data.trustForTest
import pl.rycerz.wpisnik.workedExample
import java.io.File
import java.net.ConnectException
import java.time.OffsetDateTime
import javax.crypto.KeyGenerator

@OptIn(ExperimentalCoroutinesApi::class)
class AddSiteViewModelTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout.seconds(180)
    private val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val address = "git@git.example.org:ola/blog.git"
    private val offer = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43))
    private val unknown = HostKeyStore.Verdict.Unknown
    private val sites by lazy { SiteStore(File(tmp.root, "site")) }

    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun resetMain() = Dispatchers.resetMain()

    private fun keys() = HostKeyStore(File(tmp.root, "host-keys.json"))
    private fun newCredentials(name: String = "credentials") = CredentialStore(tmp.newFolder(name)) { aes }

    private fun refusing(keys: HostKeyStore, offer: HostKeyOffer) = SiteSetup(sites, keys) { _, _, trust ->
        trust.accept(offer)
        throw GitError.HostKeyRejected(offer)
    }

    private fun TestScope.vm(
        keys: HostKeyStore,
        setup: () -> SiteSetup,
        credentials: CredentialStore = newCredentials(),
        onReady: (ConnectOutcome.Ready) -> Unit = { error("unexpected Ready") },
        site: Site? = null,
        repaired: suspend (ConnectOutcome.Ready, String) -> Boolean = { _, _ -> error("unexpected repair") },
        io: CoroutineDispatcher = UnconfinedTestDispatcher(testScheduler),
    ) = AddSiteViewModel(credentials, keys, setup, onReady, site, repaired, io)

    private fun adopt(result: ConnectOutcome.Ready, base: String) = sites.update {
        if (it.generation != base) null else it.copy(generation = result.generation, resolvedBranch = result.branch)
    }

    @Test fun sshAddressShowsTheKeyAndTwoStepTrustReachesReady() = runTest {
        GitTestServer(tmp.newFolder("srv")).use { server ->
            SiteRepoBuilder.build(server.root, "site")
            val credentials = newCredentials()
            val keys = keys()
            var ready: ConnectOutcome.Ready? = null
            val records = SiteStore(File(tmp.root, "site"), {}, credentials = credentials)
            val model = vm(keys, { SiteSetup(records, keys) }, credentials, onReady = { ready = it })
            model.onAddress("not an address")
            assertNull(model.state.value.parsed)
            model.onAddress("https://ola:SENTINEL-pw@git.example.org/x.git")
            assertNull(model.state.value.parsed)
            assertFalse(model.state.value.toString().contains("SENTINEL"))

            model.onAddress(server.sshUrl("site"))
            advanceUntilIdle()
            val publicKey = model.state.value.publicKey!!
            assertEquals((credentials.sshKey() as CredentialStore.KeyRead.Present).key.publicLine, publicKey)
            assertFalse(model.state.value.toString().contains("OPENSSH"))
            model.connect()
            advanceUntilIdle()
            val shown = (model.state.value.outcome as ConnectOutcome.TrustNeeded).challenge
            assertEquals(server.hostKeyFingerprint, shown.offered.fingerprint)
            model.trust(shown)
            advanceUntilIdle()
            assertEquals(HostKeyStore.Verdict.Trusted, keys.verdict(shown.offered))
            assertEquals(ConnectOutcome.KeyNotOnServer, model.state.value.outcome)

            server.authorize(publicKey)
            model.connect()
            advanceUntilIdle()
            assertEquals("astro", ready!!.profile.generator)
            assertNull(model.state.value.busy)
            assertNull(ready.credentialId)

            // Require a second identity. The phone key remains readable even after this site switches.
            ready = null
            val locked = GitTestServer.lockedClientKey("example")
            model.importKey()
            val entry = model.keyImport
            entry.choosePaste()
            entry.paste(locked.decodeToString())
            entry.readPaste()
            advanceUntilIdle()
            assertFalse((model.state.value.keyPrompt as KeyPrompt.Unlock).wrong)
            val wrong = "other".toCharArray()
            entry.unlock(wrong)
            advanceUntilIdle()
            assertTrue(wrong.all { it == '\u0000' })
            assertTrue((model.state.value.keyPrompt as KeyPrompt.Unlock).wrong)
            val right = "example".toCharArray()
            entry.unlock(right)
            advanceUntilIdle()
            assertTrue(right.all { it == '\u0000' })
            val shownKey = model.state.value.keyPrompt as KeyPrompt.Confirm
            assertEquals(publicKey, model.state.value.publicKey)
            assertFalse(model.state.value.canConnect)
            entry.confirm(shownKey)
            val chosen = checkNotNull(model.state.value.publicKey)
            assertEquals(shownKey.fingerprint, SshKeys.fingerprint(chosen))
            model.connect()
            advanceUntilIdle()
            assertNull(ready)
            assertEquals(ConnectOutcome.KeyNotOnServer, model.state.value.outcome)
            server.authorize(chosen)
            model.connect()
            advanceUntilIdle()
            val verified = checkNotNull(ready)
            val saved = Site(verified.address.url, null, verified.profile, generation = verified.generation,
                credentialId = checkNotNull(verified.credentialId))
            assertTrue(records.create(saved))
            val keeper = vm(keys, { SiteSetup(records, keys) }, credentials, site = saved, repaired = { answer, _ ->
                assertEquals(saved.credentialId, answer.credentialId)
                true
            })
            advanceUntilIdle()
            assertEquals(chosen, keeper.state.value.publicKey)
            keeper.connect()
            advanceUntilIdle()
            assertNull(keeper.state.value.outcome)
            model.onAddress(address)
            advanceUntilIdle()
            assertEquals(publicKey, model.state.value.publicKey)
        }
    }

    @Test fun movingWithAnImportedKeySavesItForTheNewAddress() = runTest {
        GitTestServer(tmp.newFolder("srv")).use { server ->
            SiteRepoBuilder.build(server.root, "site")
            val credentials = newCredentials()
            val keys = keys()
            keys.trustForTest(HostKeyOffer("127.0.0.1", server.sshPort, "ssh-ed25519", server.hostKeyFingerprint))
            server.authorize(credentials.ensureSshKey().publicLine)
            val records = SiteStore(File(tmp.root, "site"), {}, credentials = credentials)
            val setup = SiteSetup(records, keys)
            val first = setup.connect(RemoteAddress.parse(server.sshUrl("site"))!!,
                Auth.SshKey(credentials.ensureSshKey().privateKey)) as ConnectOutcome.Ready
            val saved = Site(first.address.url, null, first.profile, resolvedBranch = first.branch, generation = first.generation)
            assertTrue(records.create(saved))
            assertTrue(File(server.root, "site.git").copyRecursively(File(server.root, "moved.git")))
            val own = SshKeys.generateEd25519("own")
            server.authorize(own.publicLine)

            var answer: ConnectOutcome.Ready? = null
            val model = vm(keys, { setup }, credentials, site = saved, repaired = { ready, _ ->
                answer = ready
                records.update { it.movedTo(ready.address.url).copy(generation = ready.generation, credentialId = ready.credentialId) }
            })
            model.onAddress(server.sshUrl("moved"))
            advanceUntilIdle()
            model.importKey()
            model.keyImport.choosePaste()
            model.keyImport.paste(own.privateKey.decodeToString())
            model.keyImport.readPaste()
            advanceUntilIdle()
            model.keyImport.confirm(model.state.value.keyPrompt as KeyPrompt.Confirm)
            model.connect()
            advanceUntilIdle()
            assertNull(model.state.value.outcome)
            assertNotNull(answer?.credentialId)
            val kept = credentials.sshKey(records.load()) as CredentialStore.KeyRead.Present
            assertEquals(SshKeys.fingerprint(own.publicLine), SshKeys.fingerprint(kept.key.publicLine))
        }
    }

    @Test fun keyFilesAndPasteHaveOneLimitAndAnOldChoiceCannotReplaceTheKey() = runTest {
        val model = vm(keys(), { error("no connection during import") }, io = StandardTestDispatcher(testScheduler))
        model.onAddress(address)
        advanceUntilIdle()
        val previous = model.state.value.publicKey
        val entry = model.keyImport
        model.importKey()
        val stale = entry.chooseFile()!!
        model.onAddress("git@other.example.org:ola/blog.git")
        model.importKey()
        val request = entry.chooseFile()!!
        entry.file(stale) { error("an old picker must not be read") }
        assertTrue(model.state.value.keyPrompt === request)
        entry.file(request) { ByteArray(65537).inputStream() }
        advanceUntilIdle()
        assertEquals(KeyPrompt.TooLarge, model.state.value.keyPrompt)
        entry.dismiss()
        model.importKey()
        entry.choosePaste()
        entry.paste("ą".repeat(32768))
        assertTrue((model.state.value.keyPrompt as KeyPrompt.Paste).filled)
        entry.paste("ą".repeat(32768) + "a")
        assertEquals(KeyPrompt.TooLarge, model.state.value.keyPrompt)
        entry.dismiss()
        model.importKey()
        entry.file(entry.chooseFile()!!) { throw SecurityException() }
        advanceUntilIdle()
        assertEquals(KeyPrompt.Failed, model.state.value.keyPrompt)
        entry.dismiss()

        val key = SshKeys.generateEd25519("test")
        fun choose() {
            model.importKey()
            entry.file(entry.chooseFile()!!) { key.privateKey.inputStream() }
        }
        choose()
        entry.dismiss()
        advanceUntilIdle()
        assertNull(model.state.value.keyPrompt)
        choose()
        advanceUntilIdle()
        val dropped = model.state.value.keyPrompt as KeyPrompt.Confirm
        entry.dismiss()
        choose()
        advanceUntilIdle()
        entry.confirm(dropped)
        assertEquals(previous, model.state.value.publicKey)
        entry.confirm(model.state.value.keyPrompt as KeyPrompt.Confirm)
        assertEquals(SshKeys.fingerprint(key.publicLine), SshKeys.fingerprint(model.state.value.publicKey!!))
    }

    @Test fun cancelledOrStaleTrustPinsNothingAcrossRestart() = runTest {
        val keys = keys()
        val model = vm(keys, { refusing(keys, offer) })
        model.onAddress(address)
        advanceUntilIdle()
        model.connect()
        advanceUntilIdle()
        val first = (model.state.value.outcome as ConnectOutcome.TrustNeeded).challenge
        assertEquals(offer, first.offered)
        model.dismissTrust()
        model.trust(first) // A callback from a dismissed dialog cannot authorize a pin.
        advanceUntilIdle()
        assertNull(model.state.value.outcome)
        assertEquals(unknown, keys().verdict(offer))

        model.connect()
        advanceUntilIdle()
        val shown = (model.state.value.outcome as ConnectOutcome.TrustNeeded).challenge
        val other = offer.copy(fingerprint = "SHA256:" + "B".repeat(43))
        keys.trustForTest(other) // A different observation supersedes the dialog still on screen.
        model.trust(shown)
        advanceUntilIdle()
        assertEquals(HostKeyStore.Verdict.Changed(other), keys().verdict(offer))
        val now = model.state.value.outcome as ConnectOutcome.KeyChanged
        assertEquals(other, now.pinned)
        assertEquals(offer, now.offered)
        model.trust(first)
        advanceUntilIdle()
        assertEquals(HostKeyStore.Verdict.Changed(other), keys().verdict(offer))
        assertEquals(now, model.state.value.outcome)
    }

    @Test fun firstSetupCanExplicitlyReplaceTheShownChangedKey() = runTest {
        val keys = keys()
        keys.trustForTest(offer.copy(fingerprint = "SHA256:" + "B".repeat(43)))
        var connects = 0
        val model = vm(keys, {
            connects++
            SiteSetup(sites, keys) { _, _, trust ->
                if (!trust.accept(offer)) throw GitError.HostKeyRejected(offer)
                throw GitError.AuthRefused(null)
            }
        })
        model.onAddress(address)
        advanceUntilIdle()
        model.connect()
        advanceUntilIdle()
        val change = model.state.value.outcome as ConnectOutcome.KeyChanged
        model.trust(change.challenge)
        advanceUntilIdle()
        assertEquals(HostKeyStore.Verdict.Trusted, keys().verdict(offer))
        assertEquals(ConnectOutcome.KeyNotOnServer, model.state.value.outcome)
        assertEquals(2, connects)

        // The global confirmation is not permission to change a connected folder's own key.
        val access = newCredentials("writing")
        access.ensureSshKey()
        val store = SiteStore(tmp.newFolder("folder"), {}, credentials = access)
        val parent = selectedFolder(store)
        val module = store.mapping(parent, "writing")
        val remote = module.destination()
        val folder = ChildRepository("writing", module.url, module.branch, remote.url, "main", "main",
            module.pin, module.pin, "saved", "secret", change.pinned!!.fingerprint)
        val site = parent.copy(children = listOf(folder))
        val locked = vm(keys, { error("no connection") }, access, site = site)
        locked.onAddress(address)
        assertEquals("The folder's sign-in belongs to this address", site.address, locked.state.value.address)
        val child = ChildRequest(site, module, remote, useSiteAccess = true)
        val reconnect = AddSiteViewModel(access, keys, {
            SiteSetup(store, keys) { _, _, trust ->
                if (!trust.accept(offer)) throw GitError.HostKeyRejected(offer)
                throw GitError.AuthRefused(null)
            }
        }, { error("unexpected success") }, io = UnconfinedTestDispatcher(testScheduler), child = child)
        advanceUntilIdle()
        val question = reconnect.state.value.outcome as ConnectOutcome.FolderKey
        reconnect.trust(question.challenge)
        advanceUntilIdle()
        assertEquals(ConnectOutcome.KeyNotOnServer, reconnect.state.value.outcome)
    }

    @Test fun aFailedTrustWriteIsFailedAndDoesNotConnect() = runTest {
        val keys = keys()
        var connects = 0
        val model = vm(keys, { connects++; refusing(keys, offer) })
        model.onAddress(address)
        advanceUntilIdle()
        model.connect()
        advanceUntilIdle()
        val shown = (model.state.value.outcome as ConnectOutcome.TrustNeeded).challenge
        tmp.newFolder("host-keys.json.tmp").resolve("blocker").writeText("occupied")
        model.trust(shown)
        advanceUntilIdle()
        assertEquals(ConnectOutcome.Failed, model.state.value.outcome)
        assertEquals(1, connects)
        assertEquals(unknown, keys().verdict(offer))
    }

    @Test fun readyFromAnAddressChangeOrClearedOwnerIsDropped() = runTest {
        val keys = keys()
        val io = StandardTestDispatcher(testScheduler)
        val ready = ConnectOutcome.Ready(RemoteAddress.parse(address)!!, "main", workedExample, emptyMap(), emptyList(), sites.newGeneration().name)
        val setup = {
            object : SiteSetup(sites, keys) {
                override fun connect(
                    address: RemoteAddress,
                    auth: Auth,
                    branch: String?,
                    download: SetupDownload,
                    stage: (SetupStage) -> Unit,
                ) = ready
            }
        }
        var adopted = 0
        val model = vm(keys, setup, onReady = { adopted++ }, io = io)
        model.onAddress(address)
        advanceUntilIdle()
        model.connect()
        model.onAddress("git@git.example.org:ola/other.git")
        advanceUntilIdle()
        assertEquals(0, adopted)
        assertNull(model.state.value.busy)
        assertNull(model.state.value.outcome)

        val storage = ViewModelStore()
        val gone = ViewModelProvider(storage, viewModelFactory {
            initializer { vm(keys, setup, newCredentials("gone"), onReady = { adopted++ }, io = io) }
        })[AddSiteViewModel::class.java]
        gone.onAddress(address)
        advanceUntilIdle()
        gone.connect()
        storage.clear()
        advanceUntilIdle()
        assertEquals(0, adopted)
        assertTrue(sites.generationDir(Site(address, null, workedExample, generation = ready.generation)).isDirectory)
    }

    @Test fun newerConnectWinsWhenTheOldTransportAlreadyStarted() = runTest {
        val keys = keys()
        val io = StandardTestDispatcher(testScheduler)
        val first = RemoteAddress.parse(address)!!
        val second = RemoteAddress.parse("git@git.example.org:ola/other.git")!!
        fun ready(remote: RemoteAddress) =
            ConnectOutcome.Ready(remote, "main", workedExample, emptyMap(), emptyList(), sites.newGeneration().name)
        val late = ready(first)
        val newest = ready(second)
        val adopted = mutableListOf<ConnectOutcome.Ready>()
        lateinit var model: AddSiteViewModel
        model = vm(keys, {
            object : SiteSetup(sites, keys) {
                override fun connect(
                    address: RemoteAddress,
                    auth: Auth,
                    branch: String?,
                    download: SetupDownload,
                    stage: (SetupStage) -> Unit,
                ): ConnectOutcome {
                    if (address != first) return newest
                    // Both test dispatchers run on this thread. Advance the UI while the old call is still on the stack.
                    model.onAddress(second.url)
                    model.connect()
                    stage(SetupStage.READING)
                    return late
                }
            }
        }, onReady = { adopted += it }, io = io)
        model.onAddress(first.url)
        advanceUntilIdle()
        model.connect()
        advanceUntilIdle()
        assertEquals(listOf(newest), adopted)
        assertEquals(second, model.state.value.parsed)
        assertNull(model.state.value.busy)
        assertNull(model.state.value.outcome)
    }

    @Test fun repairModeRecoversAMissingPinAndNeverTrustsAChangedKey() = runTest {
        GitTestServer(tmp.newFolder("srv")).use { server ->
            SiteRepoBuilder.build(server.root, "site")
            val credentials = newCredentials()
            val keys = keys()
            val site = Site(server.sshUrl("site"), "main", workedExample)
            assertTrue(sites.save(site))
            val model = vm(keys, { SiteSetup(sites, keys) }, credentials, site = site, repaired = ::adopt)
            advanceUntilIdle()
            assertTrue(model.state.value.repair)
            model.onAddress(address)
            assertTrue(model.state.value.moving)
            // Back at the saved address this is an ordinary sign-in again.
            model.onAddress(site.address)
            assertFalse(model.state.value.moving)

            model.connect()
            advanceUntilIdle()
            val shown = (model.state.value.outcome as ConnectOutcome.TrustNeeded).challenge
            model.trust(shown)
            advanceUntilIdle()
            assertEquals(HostKeyStore.Verdict.Trusted, keys.verdict(shown.offered))
            assertEquals(ConnectOutcome.KeyNotOnServer, model.state.value.outcome)
            server.authorize(model.state.value.publicKey!!)
            model.connect()
            advanceUntilIdle()
            val stored = sites.load()!!
            assertEquals("main", stored.branch)
            assertEquals("main", stored.resolvedBranch)
            assertTrue(File(sites.generationDir(stored), "repo").isDirectory)

            val changed = shown.offered.copy(fingerprint = "SHA256:" + "B".repeat(43))
            val next = vm(keys, { refusing(keys, changed) }, credentials, site = stored)
            advanceUntilIdle()
            next.connect()
            advanceUntilIdle()
            val change = next.state.value.outcome as ConnectOutcome.KeyChanged
            assertEquals(shown.offered, change.pinned)
            assertEquals(changed, change.offered)
            next.trust(change.challenge)
            advanceUntilIdle()
            assertEquals(HostKeyStore.Verdict.Changed(shown.offered), keys.verdict(changed))
            assertEquals(change, next.state.value.outcome)
        }
    }

    @Test fun failedOrStaleRepairAdoptionShowsFailedAndKeepsTheSite() = runTest {
        val keys = keys()
        val io = StandardTestDispatcher(testScheduler)
        val site = Site(address, "requested", workedExample, generation = sites.newGeneration().name)
        assertTrue(sites.save(site))
        val ready = ConnectOutcome.Ready(RemoteAddress.parse(address)!!, "resolved", workedExample, emptyMap(), emptyList(), sites.newGeneration().name)
        val setup = {
            object : SiteSetup(sites, keys) {
                override fun connect(
                    address: RemoteAddress,
                    auth: Auth,
                    branch: String?,
                    download: SetupDownload,
                    stage: (SetupStage) -> Unit,
                ): ConnectOutcome {
                    assertEquals(site.branch, branch)
                    return ready
                }
            }
        }
        val model = vm(keys, setup, site = site, repaired = { _, _ -> false }, io = io)
        advanceUntilIdle()
        model.connect()
        advanceUntilIdle()
        assertEquals(ConnectOutcome.Failed, model.state.value.outcome)
        assertEquals(site, sites.load())

        val next = vm(keys, setup, newCredentials("next"), site = site, repaired = ::adopt, io = io)
        advanceUntilIdle()
        next.connect()
        val winner = sites.newGeneration()
        assertTrue(File(winner, "repo").mkdirs())
        assertTrue(sites.update { it.copy(generation = winner.name) })
        advanceUntilIdle()
        assertEquals(ConnectOutcome.Failed, next.state.value.outcome)
        assertEquals(winner.name, sites.load()!!.generation)
        assertTrue(File(winner, "repo").isDirectory)
    }

    @Test fun unreadableKeyIsReplacedOnlyByTheButton() = runTest {
        val credentials = newCredentials()
        credentials.ensureSshKey()
        val file = File(tmp.root, "credentials/ssh-key.enc")
        val badBytes = ByteArray(5)
        file.writeBytes(badBytes)
        val model = vm(keys(), { error("must not connect") }, credentials)
        model.onAddress(address)
        advanceUntilIdle()
        assertTrue(model.state.value.keyUnreadable)
        assertNull(model.state.value.publicKey)
        model.connect()
        advanceUntilIdle()
        assertArrayEquals(badBytes, file.readBytes())

        val blockedStage = file.resolveSibling("ssh-key.enc.tmp")
        assertTrue(blockedStage.mkdir())
        blockedStage.resolve("blocker").writeText("occupied")
        model.newKey()
        advanceUntilIdle()
        assertEquals(ConnectOutcome.Failed, model.state.value.outcome)
        assertTrue(model.state.value.keyUnreadable)
        assertArrayEquals(badBytes, file.readBytes())
        assertTrue(blockedStage.deleteRecursively())

        model.newKey()
        advanceUntilIdle()
        assertFalse(model.state.value.keyUnreadable)
        assertNotNull(model.state.value.publicKey)

        // A missing imported key must never be replaced with a temporary identity.
        val imported = Site(address, null, workedExample, credentialId = "a".repeat(32))
        val repair = vm(keys(), { error("must not connect") }, credentials, site = imported)
        advanceUntilIdle()
        assertTrue(repair.state.value.keyUnreadable)
        repair.newKey()
        advanceUntilIdle()
        assertNull(repair.state.value.keyPrompt)
        repair.importKey()
        assertEquals(KeyPrompt.Source, repair.state.value.keyPrompt)
    }

    @Test fun repairCanRetryInitialKeyCreationWithoutReplacingAnExistingIdentity() = runTest {
        val credentials = newCredentials()
        val occupied = File(tmp.root, "credentials/ssh-key.enc.tmp")
        assertTrue(occupied.mkdir())
        val blocker = occupied.resolve("blocker").apply { writeText("busy") }
        val model = vm(keys(), { error("must not connect before the key is shown") }, credentials,
            site = Site(address, null, workedExample))
        advanceUntilIdle()
        assertTrue(model.state.value.canRetryKey)
        assertTrue(blocker.delete())
        assertTrue(occupied.delete())
        // Another caller's successful creation must survive this retry.
        val existing = credentials.ensureSshKey().let { key ->
            key.privateKey.fill(0)
            key.publicLine
        }
        model.retryKey()
        advanceUntilIdle()
        assertEquals(existing, model.state.value.publicKey)
        assertNull(model.state.value.outcome)
        assertFalse(model.state.value.canRetryKey)
    }

    @Test fun localAccessResumesOnlyTheConnectionThatAsked() = runTest {
        val keys = keys()
        var attempts = 0
        var missing = true
        val model = AddSiteViewModel(newCredentials(), keys, {
            SiteSetup(sites, keys) { _, remote, _ ->
                attempts++
                if (missing && remote.url == "https://blog.lan/site") {
                    throw GitError.NoConnection(ConnectException("failed to connect to blog.lan/192.168.1.15 (port 443)"))
                }
                throw GitError.AuthRefused(null)
            }
        }, { error("unexpected Ready") }, io = UnconfinedTestDispatcher(testScheduler), needsLocalAccess = { missing })
        fun enter(host: String) {
            model.onAddress("https://$host/site")
            val fields = checkNotNull(model.state.value.signIn)
            fields.user.setTextAndPlaceCursorAtEnd("ola")
            fields.password.setTextAndPlaceCursorAtEnd("SENTINEL")
        }
        val access = model.localAccess
        for ((host, beforeOffer) in listOf("blog.local" to 0, "blog.lan" to 1)) {
            fun requestAccess() {
                missing = true
                val before = attempts
                model.connect()
                advanceUntilIdle()
                assertEquals(before + beforeOffer, attempts)
                assertTrue(access.launch())
            }
            enter(host)
            assertNull(access.step)
            requestAccess()
            val denied = attempts
            access.returned()
            assertTrue(access.denied)
            assertEquals(denied, attempts)
            assertTrue(access.launch())
            missing = false
            access.returned()
            access.returned()
            advanceUntilIdle()
            assertEquals(denied + 1, attempts)
            assertEquals(ConnectOutcome.SignInRefused, model.state.value.outcome)

            requestAccess()
            val stale = attempts
            enter("git.example.org")
            missing = false
            access.returned()
            advanceUntilIdle()
            assertEquals(stale, attempts)
        }
        missing = true
        val before = attempts
        model.connect()
        advanceUntilIdle()
        assertEquals(before + 1, attempts)
        assertNull(access.step)
    }

    @Test fun aChangedAddressDropsTheSignInAndCancelsThePendingConnection() = runTest {
        val model = vm(keys(), { error("must not connect") }, io = StandardTestDispatcher(testScheduler))
        model.onAddress("https://git.example.org/ola/blog.git")
        model.connect()
        assertNull(model.state.value.busy)
        val fields = model.state.value.signIn!!
        fields.user.setTextAndPlaceCursorAtEnd("ola")
        fields.password.setTextAndPlaceCursorAtEnd("SENTINEL")
        assertFalse(model.state.value.toString().contains("SENTINEL"))
        model.connect()
        assertNotNull(model.state.value.busy)
        val pending = checkNotNull(model.state.value.download)
        assertNull(pending.branch)
        model.cancelDownload(pending)
        advanceUntilIdle()
        assertNull(model.state.value.busy)
        assertTrue(model.state.value.canConnect)
        model.connect()
        model.cancelDownload(pending)
        assertNotNull(model.state.value.busy)
        model.onAddress("https://git.example.org/ola/other.git")
        advanceUntilIdle()
        assertTrue(fields.password.text.isEmpty() && fields.user.text.isEmpty())
        assertFalse(fields.password.undoState.canUndo)
        assertFalse(model.state.value.canConnect)
        assertNull(model.state.value.publicKey)
        assertNull(model.state.value.busy)
        assertFalse(File(tmp.root, "credentials/ssh-key.enc").exists())
    }

    @Test fun verifiedPasswordIsAdoptedWithFoldersAndReopensForPublishing() = runTest {
        GitTestServer(tmp.newFolder("srv")).use { server ->
            SiteRepoBuilder.build(server.root, "site")
            val access = newCredentials()
            val store = SiteStore(File(tmp.root, "site"), {}, credentials = access)
            val keys = keys()
            val url = "https://git.example.org/ola/blog.git"
            // Only the test transport substitutes the loopback server after address validation.
            val setup = SiteSetup(store, keys) { dir, remote, trust ->
                check(remote.url == url)
                Publishers.open(dir, remote.copy(url = server.httpUrl("site")), trust)
            }
            var ready: ConnectOutcome.Ready? = null
            val model = vm(keys, { setup }, access, onReady = { ready = it })
            model.onAddress(url)
            val fields = model.state.value.signIn!!
            fields.user.setTextAndPlaceCursorAtEnd(GitTestServer.WRITER)
            fields.password.setTextAndPlaceCursorAtEnd("wrong")
            model.connect()
            advanceUntilIdle()
            assertEquals(ConnectOutcome.SignInRefused, model.state.value.outcome)
            assertNull(ready)
            assertTrue(File(tmp.root, "credentials").list()!!.isEmpty())
            fields.password.setTextAndPlaceCursorAtEnd(GitTestServer.WRITER_PASSWORD)
            model.connect()
            advanceUntilIdle()
            val result = checkNotNull(ready)
            assertTrue(fields.password.text.isEmpty())
            assertNull(store.load())
            val site = Site(url, null, result.profile, resolvedBranch = result.branch,
                generation = result.generation, credentialId = checkNotNull(result.credentialId))
            assertTrue(store.create(site))
            val cold = CredentialStore(File(tmp.root, "credentials")) { aes }
            val reopened = SiteStore(File(tmp.root, "site"), {}, credentials = cold)
            reopened.sweep()
            val saved = checkNotNull(reopened.load())
            val owned = cold.auth(saved) as Auth.Password
            reopened.open(saved, owned, keys) { dir, remote, trust ->
                Publishers.open(dir, remote.copy(url = server.httpUrl("site")), trust)
            }.use { publisher ->
                publisher.sync()
                val path = "post.md"
                val change = Change("Publish", mapOf(path to "Hello".encodeToByteArray()), emptySet(),
                    mapOf(path to null), OffsetDateTime.parse("2026-03-19T13:00:00Z"))
                val sent = publisher.publish(listOf(change), Identity("Ola", "ola@example.org"))
                assertTrue(sent is PublishResult.Done)
                assertEquals((sent as PublishResult.Done).tip, server.git("site", "rev-parse", "main"))
            }
            assertTrue(owned.secret.all { it == '\u0000' })
        }
    }
}
