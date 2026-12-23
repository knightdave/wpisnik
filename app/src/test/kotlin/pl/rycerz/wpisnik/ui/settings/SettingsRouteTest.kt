package pl.rycerz.wpisnik.ui.settings

import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import pl.rycerz.wpisnik.MainActivity
import pl.rycerz.wpisnik.OfflinePublisher
import pl.rycerz.wpisnik.TestWpisnikApp
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.SyncProgress
import pl.rycerz.wpisnik.core.git.SyncResult
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.SITE_DIR
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteSetup
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.trustForTest
import pl.rycerz.wpisnik.ui.NavHolder
import pl.rycerz.wpisnik.ui.target
import pl.rycerz.wpisnik.ui.waitFor
import pl.rycerz.wpisnik.workedExample

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = TestWpisnikApp::class, qualifiers = "w360dp-h760dp-xhdpi")
class SettingsRouteTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<TestWpisnikApp>()
    private val site = Site("git@git.example.org:sample/blog.git", null, workedExample)
    private val pinned = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43))
    private val offered = pinned.copy(fingerprint = "SHA256:" + "B".repeat(43))
    private val newer = pinned.copy(fingerprint = "SHA256:" + "C".repeat(43))

    private fun click(label: String) = rule.target(label).performScrollTo().performClick()

    private fun openSettings() {
        rule.target("Settings").performClick()
        rule.waitFor(hasText("Start with formatting on"))
    }

    private fun ActivityScenario<MainActivity>.back() = onActivity { it.onBackPressedDispatcher.onBackPressed() }

    @Test fun activityLoadsColdPreferencesOffMain() {
        assertTrue(SiteStore(File(app.filesDir, SITE_DIR)).save(site))
        val reads = AtomicInteger()
        app.beforeSettingsRead = {
            assertNotSame("preference read on Main", Looper.getMainLooper().thread, Thread.currentThread())
            reads.incrementAndGet()
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            rule.waitFor(hasTestTag("route-Home"))
            assertTrue(reads.get() > 0)
        }
    }

    @Test fun blockedCommitLeavesMainFreeAndBackKeepsOrderedEdits() {
        assertTrue(app.container.siteStore.save(site))
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val commits = AtomicInteger()
        app.beforeSettingsCommit = {
            assertNotSame("preference commit on Main", Looper.getMainLooper().thread, Thread.currentThread())
            if (commits.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS)) { "first preference commit was never released" }
            }
            true
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                rule.waitFor(hasTestTag("route-Home"))
                openSettings()
                click("Start with formatting on")
                assertTrue("first commit did not reach storage", entered.await(10, TimeUnit.SECONDS))
                click("Photo size")
                click("Medium, 1600 px")
                click("Photo size")
                click("Small, 1280 px")
                click("Dynamic color")
                click("Language")
                click("Polski")
                scenario.back()
                rule.waitFor(hasTestTag("route-Home"))
                assertEquals(1, commits.get())
            } finally {
                release.countDown()
            }
            openSettings()
            rule.waitFor(hasText("Small, 1280 px"))
            assertTrue(app.container.prefs.startFormatted.value)
            assertTrue(app.container.prefs.dynamicColor.value)
            assertEquals("pl", app.container.prefs.defaultLanguage.value)
            assertEquals(5, commits.get())
        }
    }

    @Test fun aFailedPreferenceCommitLeavesThePreviousChoiceAndCanBeRetried() {
        assertTrue(app.container.siteStore.save(site))
        val attempts = AtomicInteger()
        app.beforeSettingsCommit = { attempts.incrementAndGet() > 1 }
        ActivityScenario.launch(MainActivity::class.java).use {
            rule.waitFor(hasTestTag("route-Home"))
            openSettings()
            click("Photo size")
            click("Small, 1280 px")
            rule.waitFor(hasText("Could not save this setting. Try again."))
            assertEquals(2048, app.container.prefs.photoSize.value)
            click("Photo size")
            click("Small, 1280 px")
            rule.waitFor(hasText("Small, 1280 px"))
            rule.onNodeWithText("Could not save this setting. Try again.").assertDoesNotExist()
            assertEquals(1280, app.container.prefs.photoSize.value)
        }
    }

    @Test fun aFailedAuthorUpdateKeepsTheDraftForRetry() {
        val c = app.container
        assertTrue(c.siteStore.save(site))
        val blocker = File(c.siteDir, "site.json.tmp/child")
        assertTrue(blocker.parentFile!!.mkdir())
        assertTrue(blocker.createNewFile())
        ActivityScenario.launch(MainActivity::class.java).use {
            rule.waitFor(hasTestTag("route-Home"))
            openSettings()
            click("Author")
            rule.onNodeWithText("Name").performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("Ola")) }
            rule.onNodeWithText("Email").performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("ola@example.invalid")) }
            rule.target("Save").performClick()
            rule.waitFor(hasText("Could not save the author. Try again."))
            assertEquals(null, c.siteStore.load()!!.author)
            assertTrue(blocker.delete())
            rule.target("Save").performClick()
            rule.waitFor(hasText("Ola"))
            assertEquals("Ola", c.siteStore.load()!!.author?.name)
        }
    }

    @Test fun authorSaveSuccessClosesTheRestoredDialog() = authorSaveAcrossRecreation(fail = false)

    @Test fun authorSaveFailureKeepsTheRestoredDraftForRetry() = authorSaveAcrossRecreation(fail = true)

    private fun authorSaveAcrossRecreation(fail: Boolean) {
        val c = app.container
        assertTrue(c.siteStore.save(site))
        val blocker = if (fail) blockAuthorFile() else null
        withBlockedFirstCommit { scenario, commit ->
            openAuthorDraft("Ola", "ola@example.invalid")
            rule.target("Save").performClick()
            rule.onNodeWithText("Save").assertIsNotEnabled()

            scenario.recreate()
            rule.waitFor(hasText("Save"))
            rule.onNodeWithText("Save").assertIsNotEnabled()
            rule.onNodeWithText("Ola").assertIsNotEnabled()
            rule.onNodeWithText("ola@example.invalid").assertIsNotEnabled()
            assertEquals(null, c.siteStore.load()!!.author)
            commit.release()

            if (blocker != null) {
                rule.waitFor(hasText("Could not save the author. Try again."))
                assertEquals(null, c.siteStore.load()!!.author)
                rule.onNodeWithText("Ola").assertIsEnabled()
                rule.onNodeWithText("ola@example.invalid").assertIsEnabled()
                assertTrue(blocker.delete())
                rule.target("Save").assertIsEnabled().performClick()
            }
            waitForAuthorDialogToClose()
            rule.waitFor(hasText("Ola"))
            assertEquals("Ola", c.siteStore.load()!!.author?.name)
            assertEquals("ola@example.invalid", c.siteStore.load()!!.author?.email)
        }
    }

    @Test fun aCanceledAuthorSuccessDoesNotDismissAReplacementDraft() {
        val c = app.container
        assertTrue(c.siteStore.save(site))
        withBlockedFirstCommit { _, commit ->
            openAuthorDraft("Ola", "ola@example.invalid")
            rule.target("Save").performClick()
            rule.target("Cancel").performClick()
            waitForAuthorDialogToClose()

            chooseSmallPhotos()
            openAuthorDraft("Ada", "ada@example.invalid")
            commit.release()
            waitForSmallPhotos()
            assertEquals("Ola", c.siteStore.load()!!.author?.name)
            rule.onNodeWithText("Ada").assertIsEnabled()
            rule.onNodeWithText("ada@example.invalid").assertIsEnabled()
            rule.onNodeWithText("Could not save the author. Try again.").assertDoesNotExist()
            rule.target("Save").assertIsEnabled().performClick()
            waitForAuthorDialogToClose()
            rule.waitFor(hasText("Ada"))
            assertEquals("Ada", c.siteStore.load()!!.author?.name)
        }
    }

    @Test fun aCanceledAuthorFailureDoesNotReachTheNextDraft() {
        val c = app.container
        assertTrue(c.siteStore.save(site))
        val blocker = blockAuthorFile()
        withBlockedFirstCommit { _, commit ->
            openAuthorDraft("Ola", "ola@example.invalid")
            rule.target("Save").performClick()
            rule.target("Cancel").performClick()

            chooseSmallPhotos()
            openAuthorDraft("Ada", "ada@example.invalid")
            commit.release()
            waitForSmallPhotos()
            assertEquals(null, c.siteStore.load()!!.author)
            rule.onNodeWithText("Could not save the author. Try again.").assertDoesNotExist()
            rule.onNodeWithText("Ada").assertIsEnabled()
            rule.onNodeWithText("ada@example.invalid").assertIsEnabled()
            assertTrue(blocker.delete())
            rule.target("Save").assertIsEnabled().performClick()
            waitForAuthorDialogToClose()
            assertEquals("Ada", c.siteStore.load()!!.author?.name)
        }
    }

    @Test fun twoFormattingPressesWhileTheFirstCommitIsBlockedAreWrittenInOrder() =
        assertOrderedSwitchPresses("Start with formatting on", read = { app.container.prefs.startFormatted.value })

    @Test fun twoDynamicColorPressesWhileTheFirstCommitIsBlockedAreWrittenInOrder() =
        assertOrderedSwitchPresses("Dynamic color", read = { app.container.prefs.dynamicColor.value })

    @Test fun aFailedSecondSwitchCommitRestoresTheFirstCommittedValue() =
        assertOrderedSwitchPresses("Dynamic color", secondSucceeds = false, read = { app.container.prefs.dynamicColor.value })

    private fun assertOrderedSwitchPresses(label: String, secondSucceeds: Boolean = true, read: () -> Boolean) {
        val first = CommitGate()
        val second = CommitGate()
        val attempts = AtomicInteger()
        app.beforeSettingsCommit = {
            when (attempts.incrementAndGet()) {
                1 -> first.block()
                2 -> second.block() && secondSucceeds
                else -> error("Unexpected preference commit")
            }
        }

        assertTrue(app.container.siteStore.save(site))
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                rule.waitFor(hasTestTag("route-Home"))
                openSettings()
                rule.target(label).assertIsOff()
                click(label)
                first.awaitEntry()
                click(label)
                assertFalse(read())
                assertEquals(1, attempts.get())

                first.release()
                second.awaitEntry()
                assertTrue("The first press must commit before the second", read())
                rule.target(label).assertIsOff()

                second.release()
                if (secondSucceeds) {
                    rule.waitUntil(10_000) { !read() }
                    rule.target(label).assertIsOff()
                    rule.onNodeWithText("Could not save this setting. Try again.").assertDoesNotExist()
                } else {
                    rule.waitFor(hasText(label) and hasText("Could not save this setting. Try again."))
                    rule.target(label).assertIsOn()
                    assertTrue(read())
                }
                assertEquals(2, attempts.get())
            } finally {
                first.release()
                second.release()
            }
        }
    }

    private fun chooseSmallPhotos() {
        click("Photo size")
        click("Small, 1280 px")
    }

    private fun waitForSmallPhotos() {
        // This preference was queued after the author write in the same worker.
        rule.waitUntil(10_000) { app.container.prefs.photoSize.value == 1280 }
    }

    private fun openAuthorDraft(name: String, email: String) {
        click("Author")
        rule.onNodeWithText("Name").performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString(name)) }
        rule.onNodeWithText("Email").performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString(email)) }
    }

    private fun waitForAuthorDialogToClose() {
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Save")).fetchSemanticsNodes().isEmpty() }
    }

    private fun blockAuthorFile(): File = File(app.container.siteDir, "site.json.tmp/child").also {
        assertTrue(it.parentFile!!.mkdir())
        assertTrue(it.createNewFile())
    }

    private fun withBlockedFirstCommit(run: (ActivityScenario<MainActivity>, CommitGate) -> Unit) {
        val first = CommitGate()
        val attempts = AtomicInteger()
        app.beforeSettingsCommit = { attempts.incrementAndGet() != 1 || first.block() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                rule.waitFor(hasTestTag("route-Home"))
                openSettings()
                click("Start with formatting on")
                first.awaitEntry()
                run(scenario, first)
            } finally {
                first.release()
            }
        }
    }

    private class CommitGate {
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun block(): Boolean {
            assertNotSame("preference commit on Main", Looper.getMainLooper().thread, Thread.currentThread())
            entered.countDown()
            check(released.await(30, TimeUnit.SECONDS)) { "preference commit was never released" }
            return true
        }

        fun awaitEntry() {
            assertTrue("preference commit did not reach storage", entered.await(10, TimeUnit.SECONDS))
        }

        fun release() = released.countDown()
    }

    @Test fun languageUsesTheCurrentDefaultFolderOnReturnAndReopen() {
        val c = app.container
        assertTrue(c.siteStore.save(site))
        assertTrue(c.prefs.setDefaultLanguage("pl"))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.waitFor(hasTestTag("route-Home"))
            openSettings()
            rule.waitFor(hasText("Polski"))
            click("blog")
            rule.target("Where posts go").performClick()
            rule.waitFor(hasTestTag("route-Folders"))
            assertTrue(c.siteStore.update { current ->
                val path = "src/content/pleroma"
                current.copy(profile = current.profile.copy(
                    defaultFolder = path,
                    folders = current.profile.folders.map {
                        if (it.path == path) it.copy(languages = listOf("en")) else it
                    },
                ))
            })
            scenario.back()
            rule.waitFor(hasText("None"))
            click("Language")
            rule.onNode(hasText("None") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected))
                .assertIsSelected()
            rule.onNodeWithText("Polski").assertDoesNotExist()
            rule.target("Cancel").performClick()
            scenario.back()
            rule.waitFor(hasTestTag("route-Home"))
            openSettings()
            rule.waitFor(hasText("None"))
            assertEquals("pl", c.prefs.defaultLanguage.value)
        }
    }

    @Test fun liveHomeObservationsUpdateSettingsWithoutChangingTheDisplayedChallenge() {
        val c = app.container
        assertTrue(c.siteStore.save(site))
        c.hostKeys.trustForTest(pinned)
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val syncs = AtomicInteger()
        app.publisherFactory = {
            object : Publisher by OfflinePublisher {
                override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult {
                    if (syncs.incrementAndGet() > 1) throw GitError.NoConnection(null)
                    check(first.await(30, TimeUnit.SECONDS)) { "first observation was never released" }
                    assertFalse(c.hostKeys.accept(offered))
                    check(second.await(30, TimeUnit.SECONDS)) { "second observation was never released" }
                    assertFalse(c.hostKeys.accept(newer))
                    throw GitError.HostKeyRejected(newer)
                }
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                rule.waitFor(hasTestTag("route-Home"))
                openSettings()
                rule.onNodeWithText("The server's key changed").assertDoesNotExist()
                first.countDown()
                rule.waitFor(hasText("The server's key changed"))
                click("The server's key changed")
                rule.waitFor(hasText("Now: ${offered.fingerprint}"))
                second.countDown()
                lateinit var model: SettingsViewModel
                scenario.onActivity { activity ->
                    val owner = ViewModelProvider(activity)[NavHolder::class.java].nav!!.topOwner
                    model = ViewModelProvider(owner)[SettingsViewModel::class.java]
                }
                rule.waitUntil(10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    val state: SettingsState? = model.state.value
                    state?.keyChallenge?.offered == newer
                }
                rule.onNodeWithText("Now: ${offered.fingerprint}").assertExists()
                rule.onNodeWithText("Now: ${newer.fingerprint}").assertDoesNotExist()

                rule.target("Trust new key").performClick()
                click("The server's key changed")
                rule.waitFor(hasText("Now: ${newer.fingerprint}"))
                assertEquals(HostKeyStore.Verdict.Changed(pinned), c.hostKeys.verdict(offered))
                rule.target("Trust new key").performClick()
                rule.waitUntil(10_000) {
                    c.hostKeys.verdict(newer) == HostKeyStore.Verdict.Trusted &&
                        rule.onAllNodes(hasText("The server's key changed")).fetchSemanticsNodes().isEmpty()
                }
            } finally {
                first.countDown()
                second.countDown()
            }
        }
    }

    @Test fun repairKeepsTheWarningAfterCancelAndClearsItAfterTrustAndBack() {
        val c = app.container
        assertTrue(c.siteStore.save(site))
        c.hostKeys.trustForTest(pinned)
        app.setupFactory = { container ->
            SiteSetup(container.siteStore, container.hostKeys) { _, _, trust ->
                assertFalse(trust.accept(offered))
                throw GitError.HostKeyRejected(offered)
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.waitFor(hasTestTag("route-Home"))
            openSettings()
            click("blog")
            rule.target("Address and sign-in").performClick()
            rule.waitFor(hasTestTag("public-key"))
            rule.target("Connect").performClick()
            rule.waitFor(hasText("The server's key changed."))

            click("Settings")
            rule.waitFor(hasText("The server's key changed"))
            click("The server's key changed")
            rule.target("Cancel").performClick()
            scenario.back()
            rule.waitFor(hasTestTag("route-Repair"))
            rule.waitFor(hasText("The server's key changed."))
            assertEquals(HostKeyStore.Verdict.Changed(pinned), c.hostKeys.verdict(offered))

            click("Settings")
            rule.waitFor(hasText("The server's key changed"))
            click("The server's key changed")
            rule.target("Trust new key").performClick()
            scenario.back()
            rule.waitFor(hasTestTag("route-Repair"))
            rule.waitFor(hasTestTag("public-key"))
            rule.waitFor(hasText("Connect"))
            rule.waitUntil(10_000) {
                rule.onAllNodes(hasText("The server's key changed.")).fetchSemanticsNodes().isEmpty()
            }
            rule.target("Connect").assertIsEnabled()
            assertEquals(HostKeyStore.Verdict.Trusted, c.hostKeys.verdict(offered))
        }
    }
}
