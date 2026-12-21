package pl.rycerz.wpisnik.ui.setup

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import pl.rycerz.wpisnik.MainActivity
import pl.rycerz.wpisnik.TestWpisnikApp
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.GitTestServer
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.SshKeys
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.CredentialStore
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.SetupDownload
import pl.rycerz.wpisnik.data.SetupStage
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteSetup
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.ui.NavHolder
import pl.rycerz.wpisnik.ui.Route
import pl.rycerz.wpisnik.workedExample
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-w360dp-h760dp-xhdpi", application = TestWpisnikApp::class)
class AddSiteRouteTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val address = "git@git.example.org:ola/blog.git"
    private val offer = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43))
    private val app get() = ApplicationProvider.getApplicationContext<TestWpisnikApp>()

    private fun waitFor(matcher: SemanticsMatcher) = rule.waitUntil(10_000) {
        rule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
    }

    private fun enterSshAddress() {
        waitFor(hasTestTag("address-field"))
        rule.onNodeWithTag("address-field").performTextInput(address)
        waitFor(hasTestTag("public-key"))
    }

    /** The one node with a click action whose text or content description is [label] (the activity owns the content here). */
    private fun ComposeTestRule.target(label: String) = onNode(hasClickAction() and (hasText(label) or hasContentDescription(label)))

    /**
     * Waits for a view-model job to finish. The test thread is Robolectric's main thread: a cancelled attempt still resumes
     * on Main to complete, so the main looper is run between checks (a plain condition does not run it).
     */
    private fun waitForCompletion(job: Job) = rule.waitUntil(10_000) {
        shadowOf(Looper.getMainLooper()).idle()
        job.isCompleted
    }

    private fun MainActivity.nav() = ViewModelProvider(this)[NavHolder::class.java].nav!!

    @Test fun onlyAnApprovedLocalConnectionSurvivesTheTripToAppSettings() {
        val permission = "android.permission.ACCESS_LOCAL_NETWORK"
        shadowOf(app).denyPermissions(permission)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("address-field"))
            rule.onNodeWithTag("address-field").performTextInput("git@blog.local:ola/blog.git")
            waitFor(hasTestTag("public-key"))
            scenario.onActivity { assertNull(shadowOf(it).lastRequestedPermission) }
            rule.target("Connect").performClick()
            waitFor(hasText("Connect on the local network?"))
            scenario.recreate()
            waitFor(hasText("Continue"))
            rule.target("Continue").performClick()
            scenario.onActivity {
                val ask = checkNotNull(shadowOf(it).lastRequestedPermission)
                assertEquals(listOf(permission), ask.requestedPermissions.toList())
                it.onRequestPermissionsResult(ask.requestCode, arrayOf(permission),
                    intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED))
            }
            waitFor(hasText("Open app settings"))
            rule.target("Open app settings").performClick()
            scenario.onActivity {
                val request = checkNotNull(shadowOf(it).nextStartedActivityForResult)
                assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, request.intent.action)
                assertEquals("package:${app.packageName}", request.intent.dataString)
                shadowOf(app).grantPermissions(permission)
                assertTrue(it.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_CANCELED, null))
            }
            waitFor(hasText("Could not reach blog.local. Check the address and your connection."))
            rule.onNodeWithText("Open app settings").assertDoesNotExist()
        }
    }

    @Test fun trustDialogSurvivesRecreationAndCancelPinsNothing() {
        val app = app
        app.setupFactory = { container ->
            SiteSetup(container.siteStore, container.hostKeys) { _, _, trust ->
                trust.accept(offer)
                throw GitError.HostKeyRejected(offer)
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            enterSshAddress()
            rule.target("Connect").performClick()
            waitFor(hasText("Trust this server?"))
            scenario.recreate()
            waitFor(hasText("Trust this server?"))   // the new activity composes its route only after its container load
            rule.onNodeWithText("Trust this server?").assertIsDisplayed()
            rule.onNodeWithText(offer.fingerprint).assertIsDisplayed()
            rule.target("Cancel").performClick()
            rule.onNodeWithText("Trust this server?").assertDoesNotExist()
            assertEquals(HostKeyStore.Verdict.Unknown, app.container.hostKeys.verdict(offer))
        }
    }

    @Test fun copyAndShareCarryOnlyThePublicLine() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            enterSshAddress()
            val line = (app.container.credentials.sshKey() as CredentialStore.KeyRead.Present).key.publicLine
            rule.target("Copy").performClick()
            scenario.onActivity { activity ->
                val clip = requireNotNull(activity.getSystemService(ClipboardManager::class.java)?.primaryClip)
                assertEquals(1, clip.itemCount)
                assertEquals(line, clip.getItemAt(0).text.toString())
            }
            rule.target("Share").performClick()
            scenario.onActivity { activity ->
                val chooser = requireNotNull(shadowOf(activity).nextStartedActivity)
                assertEquals(Intent.ACTION_CHOOSER, chooser.action)
                val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
                assertEquals(Intent.ACTION_SEND, send.action)
                assertEquals("text/plain", send.type)
                assertEquals(line, send.getStringExtra(Intent.EXTRA_TEXT))
            }

            val candidate = SshKeys.generateEd25519("example")
            val expected = candidate.publicLine.substringBeforeLast(' ')
            val clipboard = checkNotNull(app.getSystemService(ClipboardManager::class.java))
            rule.target("More options").performClick()
            rule.target("Use my own key").performClick()
            rule.target("Paste key").performClick()
            // Read only on Paste. A public line was still on the clipboard while opening the dialog.
            clipboard.setPrimaryClip(ClipData.newPlainText("example", candidate.privateKey.decodeToString()))
            candidate.privateKey.fill(0)
            try {
                rule.target("Paste").performClick()
            } finally {
                clipboard.clearPrimaryClip()
            }
            rule.target("Read key").performClick()
            waitFor(hasText("Use this key?"))
            scenario.recreate()
            waitFor(hasText("Use this key?"))
            rule.onNodeWithText(SshKeys.fingerprint(expected)).assertIsDisplayed()
            rule.target("Use key").performClick()
            rule.onNodeWithText(expected).assertIsDisplayed()
            rule.target("Copy").performClick()
            assertTrue(expected == clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            rule.target("Share").performClick()
            scenario.onActivity { activity ->
                val chooser = requireNotNull(shadowOf(activity).nextStartedActivity)
                val sent = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                assertTrue(expected == sent?.getStringExtra(Intent.EXTRA_TEXT))
            }
        }
    }

    @Test fun onlyAGrantedKeyFileReachesUnlockAndCancelKeepsThePublicLine() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            enterSshAddress()
            val original = (app.container.credentials.sshKey() as CredentialStore.KeyRead.Present).key
            original.privateKey.fill(0)
            val file = Uri.parse("content://documents/selected")
            val encrypted = GitTestServer.lockedClientKey("example")
            fun select(grant: Boolean, rotate: Boolean) {
                rule.target("Choose file").performClick()
                rule.waitForIdle() // The picker launches from the next composition.
                var code = -1
                scenario.onActivity {
                    val request = requireNotNull(shadowOf(it).nextStartedActivityForResult)
                    assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.intent.action)
                    code = request.requestCode
                }
                if (rotate) {
                    scenario.recreate()
                    waitFor(hasTestTag("public-key"))
                    scenario.onActivity { assertNull(shadowOf(it).nextStartedActivityForResult) }
                }
                shadowOf(app.contentResolver).registerInputStream(file, encrypted.inputStream())
                scenario.onActivity {
                    val result = Intent().setData(file)
                    if (grant) result.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    assertTrue(it.activityResultRegistry.dispatchResult(code, Activity.RESULT_OK, result))
                }
            }
            rule.target("More options").performClick()
            rule.target("Use my own key").performClick()
            select(grant = false, rotate = false)
            waitFor(hasText("Try again") or hasText("Unlock this key"))
            rule.onNodeWithText("Unlock this key").assertDoesNotExist()
            rule.target("Try again").performClick()
            app.grantUriPermission(app.packageName, file, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            select(grant = true, rotate = true)
            waitFor(hasText("Unlock this key"))
            rule.onNodeWithText("Passphrase").performTextInput("example")
            rule.target("Unlock").performClick()
            waitFor(hasText("Use this key?"))
            rule.target("Cancel").performClick()
            rule.onNodeWithText(original.publicLine).assertIsDisplayed()
        }
    }

    @Test fun addSiteCarriesTheReadyToItsOwnFoldersEntryWithoutSavingIt() {
        val ready = fakeReady(requestedBranch = null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            enterSshAddress()
            rule.target("Connect").performClick()
            waitFor(hasTestTag("route-Folders"))
            scenario.onActivity { activity -> assertSame(ready, (activity.nav().top as Route.Folders).ready) }
            assertNull(app.container.siteStore.load())
        }
    }

    @Test fun httpsSignInSurvivesRotationAndChangesAccessOnlyOnSaveOrSuccessfulRepair() {
        val container = app.container
        val remote = RemoteAddress.parse("https://git.example.org/ola/blog.git")!!
        val finish = CountDownLatch(1)
        app.setupFactory = {
            object : SiteSetup(container.siteStore, container.hostKeys) {
                override fun connect(
                    address: RemoteAddress,
                    auth: Auth,
                    branch: String?,
                    download: SetupDownload?,
                    stage: (SetupStage) -> Unit,
                ): ConnectOutcome.Ready {
                    check(address == remote && auth is Auth.Password && auth.user == "ola" && auth.secret.isNotEmpty())
                    if (container.siteStore.load() == null && download != null) {
                        download.awaitApproval("main")
                        download.progress(123)
                        check(finish.await(15, TimeUnit.SECONDS))
                    }
                    return ConnectOutcome.Ready(remote, "main", workedExample, emptyMap(), emptyList(),
                        container.siteStore.newGeneration().name, container.credentials.stage(remote, auth))
                }
            }
        }
        fun signIn() {
            waitFor(hasTestTag("sign-in-user"))
            rule.onNodeWithTag("sign-in-user").performTextInput("ola")
            rule.onNodeWithTag("sign-in-secret").performTextInput("sample")
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("address-field"))
            rule.onNodeWithTag("address-field").performTextInput(remote.url)
            signIn()
            rule.target("Show password for 5 seconds").performClick()
            rule.target("Hide password").assertIsDisplayed()
            scenario.recreate()
            waitFor(hasContentDescription("Show password for 5 seconds"))
            rule.target("Connect").performClick()
            try {
                waitFor(hasText("Download all files?"))
                scenario.recreate()
                waitFor(hasText("Continue"))
                rule.target("Continue").performClick()
                waitFor(hasText("123 bytes received"))
                assertNull(container.siteStore.load())
            } finally {
                finish.countDown()
            }
            waitFor(hasTestTag("route-Folders"))
            assertNull(container.siteStore.load())
            waitFor(hasText("Done"))
            rule.target("Done").performClick()
            waitFor(hasTestTag("route-Home"))
            val original = checkNotNull(container.siteStore.load())
            checkNotNull(original.credentialId)
            scenario.onActivity { it.nav().go(Route.Repair) }
            signIn()
            rule.target("Connect").performClick()
            waitFor(hasTestTag("route-Home"))
            val repaired = checkNotNull(container.siteStore.load())
            assertTrue(original.credentialId != repaired.credentialId && repaired.credentialId != null)
            assertTrue(original.generation != repaired.generation)
            assertEquals(original.copy(credentialId = repaired.credentialId, generation = repaired.generation), repaired)
        }
    }

    @Test fun repairAdoptsOnlyGenerationAndResolvedBranchAndReturnsToNewHome() {
        val app = app
        val site = Site(address, "requested", workedExample)
        assertTrue(app.container.siteStore.save(site))
        val ready = fakeReady(requestedBranch = site.branch)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("route-Home"))
            var oldHome = Any()
            scenario.onActivity { activity ->
                val nav = activity.nav()
                oldHome = nav.topOwner
                nav.go(Route.Repair)
            }
            waitFor(hasTestTag("public-key"))
            rule.target("Connect").performClick()
            waitFor(hasTestTag("route-Home"))
            scenario.onActivity { activity ->
                val nav = activity.nav()
                assertNotSame(oldHome, nav.topOwner)
                assertFalse(nav.back())
            }
            assertEquals(site.copy(generation = ready.generation, resolvedBranch = ready.branch), app.container.siteStore.load())
        }
    }

    @Test fun backingOutOfRepairWhileReadingDoesNotAdoptItsGeneration() {
        val app = app
        val site = Site(address, null, workedExample)
        assertTrue(app.container.siteStore.save(site))
        val release = CountDownLatch(1)
        val ready = fakeReady(requestedBranch = null) { check(release.await(15, TimeUnit.SECONDS)) }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var repairWork: Job
                lateinit var originalHome: ViewModelStoreOwner
                try {
                    waitFor(hasTestTag("route-Home"))
                    scenario.onActivity {
                        originalHome = it.nav().topOwner
                        it.nav().go(Route.Repair)
                    }
                    waitFor(hasTestTag("public-key"))
                    rule.target("Connect").performClick()
                    waitFor(hasText("Reading your posts...") and hasClickAction())
                    scenario.onActivity {
                        val vm = ViewModelProvider(it.nav().topOwner)[AddSiteViewModel::class.java]
                        repairWork = requireNotNull(vm.viewModelScope.coroutineContext[Job])
                    }
                    rule.target("Back").performClick()
                    waitFor(hasTestTag("route-Home"))
                } finally {
                    release.countDown()
                }
                waitForCompletion(repairWork)
                rule.waitForIdle()
                scenario.onActivity { assertSame(originalHome, it.nav().topOwner) }
                assertEquals(site, app.container.siteStore.load())
                assertTrue(app.container.siteStore.generationDir(site.copy(generation = ready.generation)).isDirectory)
            }
        } finally {
            release.countDown()
        }
    }

    @Test fun connectingToACorrectedHostStartsWhileTheFirstHostIsStalled() {
        val release = CountDownLatch(1)
        val second = CountDownLatch(1)
        val otherAddress = "git@other.example.org:ola/blog.git"
        app.setupFactory = { container ->
            object : SiteSetup(container.siteStore, container.hostKeys) {
                override fun connect(
                    address: RemoteAddress,
                    auth: Auth,
                    branch: String?,
                    download: SetupDownload?,
                    stage: (SetupStage) -> Unit,
                ): ConnectOutcome {
                    if (address.host == "other.example.org") {
                        second.countDown()
                        return ConnectOutcome.NotFound
                    }
                    stage(SetupStage.READING)
                    check(release.await(30, TimeUnit.SECONDS))
                    return ConnectOutcome.Failed
                }
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                enterSshAddress()
                rule.target("Connect").performClick()
                waitFor(hasText("Reading your posts...") and hasClickAction())
                rule.onNodeWithTag("address-field").performTextClearance()
                rule.onNodeWithTag("address-field").performTextInput(otherAddress)
                waitFor(hasTestTag("public-key"))
                rule.target("Connect").performClick()
                rule.waitUntil(10_000) { second.count == 0L }
                waitFor(hasText("There is no repository at this address."))
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun backWhileRepairIsWaitingForTheSiteStoreKeepsTheOldGeneration() {
        val store = app.container.siteStore
        val site = Site(address, null, workedExample)
        assertTrue(store.save(site))
        val returnReady = CountDownLatch(1)
        fakeReady(requestedBranch = null) { check(returnReady.await(20, TimeUnit.SECONDS)) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                waitFor(hasTestTag("route-Home"))
                scenario.onActivity { it.nav().go(Route.Repair) }
                waitFor(hasTestTag("public-key"))
                rule.target("Connect").performClick()
                waitFor(hasText("Reading your posts...") and hasClickAction())
                lateinit var work: Job
                scenario.onActivity {
                    val vm = ViewModelProvider(it.nav().topOwner)[AddSiteViewModel::class.java]
                    work = requireNotNull(vm.viewModelScope.coroutineContext[Job])
                }
                val releaseStore = CountDownLatch(1)
                val lockHolder = CompletableFuture.runAsync {
                    synchronized(store) {
                        returnReady.countDown()
                        check(releaseStore.await(20, TimeUnit.SECONDS))
                    }
                }
                try {
                    var writer: Thread? = null
                    rule.waitUntil(10_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        writer = Thread.getAllStackTraces().entries.firstOrNull { (thread, trace) ->
                            thread.state == Thread.State.BLOCKED && trace.any {
                                it.className == SiteStore::class.java.name && it.methodName == "update"
                            }
                        }?.key
                        writer != null
                    }
                    assertNotSame("Repair must not block Main on the store", Looper.getMainLooper().thread, writer)
                    scenario.onActivity { assertTrue(it.nav().back()) }
                } finally {
                    releaseStore.countDown()
                    lockHolder.get(5, TimeUnit.SECONDS)
                }
                waitForCompletion(work)
                waitFor(hasTestTag("route-Home"))
                assertEquals(site, store.load())
            } finally {
                returnReady.countDown()
            }
        }
    }

    private fun fakeReady(requestedBranch: String?, afterReading: () -> Unit = {}): ConnectOutcome.Ready {
        val app = app
        val generation = app.container.siteStore.newGeneration().name
        val ready = ConnectOutcome.Ready(RemoteAddress.parse(address)!!, "resolved", workedExample, emptyMap(), emptyList(), generation)
        app.setupFactory = { container ->
            object : SiteSetup(container.siteStore, container.hostKeys) {
                override fun connect(
                    address: RemoteAddress,
                    auth: Auth,
                    branch: String?,
                    download: SetupDownload?,
                    stage: (SetupStage) -> Unit,
                ): ConnectOutcome {
                    assertEquals(ready.address, address)
                    assertEquals(requestedBranch, branch)
                    stage(SetupStage.READING)
                    afterReading()
                    return ready
                }
            }
        }
        return ready
    }
}
