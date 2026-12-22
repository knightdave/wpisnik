package pl.rycerz.wpisnik.ui.setup

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import pl.rycerz.wpisnik.MainActivity
import pl.rycerz.wpisnik.OfflinePublisher
import pl.rycerz.wpisnik.TestWpisnikApp
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.core.site.folder
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.CredentialsUnreadable
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.ui.NavHolder
import pl.rycerz.wpisnik.ui.Route
import pl.rycerz.wpisnik.workedExample
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class) @Config(sdk = [37], application = TestWpisnikApp::class)
class FoldersRouteTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<TestWpisnikApp>()
    private val address = "git@git.example.org:ola/blog.git"
    private val ready = ConnectOutcome.Ready(RemoteAddress.parse(address)!!, "main", workedExample,
        mapOf("src/content/post" to 6, "src/content/pleroma" to 4, "src/content/tag" to 2), listOf("public/media"), "0123456789abcdef")

    // Done and the Settings scan write and read on IO, outside the compose clock: wait for what they lead to.
    private fun waitFor(matcher: SemanticsMatcher) = rule.waitUntil(10_000) { rule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    private fun go(scenario: ActivityScenario<MainActivity>, route: Route) =
        scenario.onActivity { (it as ComponentActivity).let { a -> ViewModelProvider(a)[NavHolder::class.java].nav!!.go(route) } }
    private fun done() = rule.onNode(hasText("Done") and hasClickAction()).performClick()

    @Test fun checkingAFolderUsesASeparateKeyAndBackKeepsTheSiteKey() {
        app.childFolders = true
        val store = app.container.siteStore
        val parent = selectedFolder(store)
        val public = app.container.credentials.ensureSshKey().publicLine
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("route-AddSite"))
            go(scenario, Route.Folders(ready.copy(generation = parent.generation, links = listOf("writing"))))
            waitFor(hasText("New posts go to"))
            rule.onNodeWithText("New posts go to").performClick()
            rule.onNodeWithText("Connect repository").performScrollTo().performClick()
            waitFor(hasText("Use a different key"))
            rule.onNodeWithText("Use a different key").performScrollTo().performClick()
            waitFor(hasText("Copy"))
            val shown = rule.onAllNodes(hasText("ssh-ed25519 ", substring = true)).fetchSemanticsNodes()
            assertTrue(shown.isNotEmpty())
            rule.onNodeWithText(public).assertDoesNotExist()
            scenario.onActivity { assertTrue(nav(it).back()) }
            waitFor(hasTestTag("route-Folders"))
            assertNull(store.load())
            assertEquals(public, app.container.credentials.ensureSshKey().publicLine)
        }
    }

    @Test fun doneFromSetupAdoptsTheConnectedSiteAndGoesHome() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("route-AddSite")); go(scenario, Route.Folders(ready))
            waitFor(hasText("src/content/post, 6 posts"))
            rule.onNodeWithText("src/content/tag").performScrollTo().performClick()
            done(); waitFor(hasTestTag("route-Home"))
            val site = app.container.siteStore.load()!!
            assertEquals(Site(ready.address.url, null, workedExample.copy(folders = workedExample.folders.map { it.copy(listed = true) }),
                resolvedBranch = "main", generation = "0123456789abcdef"), site)
            scenario.onActivity { assertFalse(ViewModelProvider(it)[NavHolder::class.java].nav!!.back()) }   // Home is the only entry
        }
    }

    @Test fun systemBackAfterAdoptionStillReachesHome() = backAfterAdoption(toolbar = false)

    @Test fun toolbarBackAfterAdoptionStillReachesHome() = backAfterAdoption(toolbar = true)

    private fun backAfterAdoption(toolbar: Boolean) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("route-AddSite"))
            go(scenario, Route.Folders(ready))
            waitFor(hasText("New posts go to"))
            val store = app.container.siteStore
            val persisted = CountDownLatch(1)
            val release = CountDownLatch(1)
            // An unconfined collector resumes inline in SiteStore.save, after the rename and before Done returns.
            val observer = CoroutineScope(Dispatchers.Unconfined).launch {
                store.hasSite.first { it }
                persisted.countDown()
                check(release.await(20, TimeUnit.SECONDS))
            }
            try {
                done()
                rule.waitUntil(10_000) { persisted.count == 0L }
                if (toolbar) rule.onNode(hasContentDescription("Back") and hasClickAction()).performClick()
                else scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            } finally {
                release.countDown()
                observer.cancel()
            }
            waitFor(hasTestTag("route-Home"))
            scenario.onActivity { assertFalse(nav(it).canGoBack) }
            assertEquals(ready.generation, SiteStore(app.container.siteDir).load()?.generation)
        }
    }

    @Test fun confirmingTheCurrentPhotoFolderKeepsItsCustomAddressOnDisk() {
        val media = workedExample.media.copy(folder = "public/images", urlPrefix = "/img")
        val site = Site(address, "main", workedExample.copy(media = media))
        assertTrue(app.container.siteStore.save(site))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("route-Home"))
            go(scenario, Route.Settings)
            go(scenario, Route.Folders())
            waitFor(hasText("/img"))
            rule.onNode(hasText("Photos go to") and hasClickAction()).performClick()
            rule.onNode(hasText("OK") and hasClickAction()).performClick()
            done()
            waitFor(hasTestTag("route-Settings"))
            assertEquals(media, SiteStore(app.container.siteDir).load()!!.profile.media)
        }
    }

    @Test @Config(qualifiers = "en")
    fun changingLocaleRebuildsThePreviewAndKeepsUnsavedEdits() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("route-AddSite"))
            go(scenario, Route.Folders(ready.copy(counts = ready.counts + (workedExample.defaultFolder to 0))))
            waitFor(hasText("No posts in this folder yet. The preview uses the Astro defaults."))
            val draftSwitch = rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))[0]
            draftSwitch.performScrollTo().performClick()
            rule.onNodeWithTag("preview-draft").assertTextEquals("draft: true")
            rule.onNode(hasTestTag("preview") and hasText("A rainy day at the old bridge", substring = true)).assertExists()
            lateinit var owner: ViewModelStoreOwner
            scenario.onActivity { owner = nav(it).topOwner }
            RuntimeEnvironment.setQualifiers("+pl")
            scenario.recreate()
            waitFor(hasTestTag("route-Folders"))
            scenario.onActivity { assertSame(owner, nav(it).topOwner) }
            rule.onNodeWithTag("preview-draft").assertTextEquals("draft: true")
            rule.onNodeWithText("W tym folderze nie ma jeszcze wpisów. Podgląd używa ustawień domyślnych: Astro.").assertExists()
            val preview = hasTestTag("preview") and hasText("Deszczowy dzień przy starym moście", substring = true) and
                hasText("Plac był pusty, a kawa kosztowała dwie monety.", substring = true) and hasText("podróże", substring = true)
            rule.onNode(preview).assertExists()
            draftSwitch.performScrollTo().performClick()
            rule.onNodeWithTag("preview-draft").assertDoesNotExist()
            rule.onNode(preview).assertExists()
        }
    }

    // R4-6: the shipped route, not a spy; a no-op binding leaves draftSwitch false and fails here
    @Test fun theSwitchInTheRealRouteIsSavedByDone() {
        val app = ApplicationProvider.getApplicationContext<TestWpisnikApp>()
        val ready = ConnectOutcome.Ready(RemoteAddress.parse("git@git.example.org:ola/blog.git")!!, "main", workedExample,
            mapOf("src/content/post" to 6, "src/content/pleroma" to 4, "src/content/tag" to 2), listOf("public/media"), "0123456789abcdef")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("route-AddSite"))                                    // the container loads on IO before the stack exists
            scenario.onActivity { (it as ComponentActivity).let { a -> ViewModelProvider(a)[NavHolder::class.java].nav!!.go(Route.Folders(ready)) } }
            rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))[0].performScrollTo().assertIsOff().performClick()   // src/content/post
            rule.onNodeWithTag("preview-draft").assertTextEquals("draft: true")
            rule.onNode(hasText("Done") and hasClickAction()).performClick(); waitFor(hasTestTag("route-Home")); rule.onNodeWithTag("route-Home").assertExists()
            val post = app.container.siteStore.load()!!.profile.folder("src/content/post")
            assertTrue(post.draftSwitch); assertEquals(DraftRule("draft", "true", "false"), post.draft)
            assertNull(app.container.siteStore.load()!!.profile.folder("src/content/pleroma").draft)
        }
    }

    // R4-5 from the route: a site adopted meanwhile is never replaced, and Done stays on the screen
    @Test fun aLateDoneFromSetupKeepsTheSiteAdoptedMeanwhile() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("route-AddSite")); go(scenario, Route.Folders(ready))
            waitFor(hasText("src/content/post, 6 posts"))
            val first = Site("git@git.example.org:ola/other.git", null, workedExample, resolvedBranch = "main", generation = "fedcba9876543210")
            assertTrue(app.container.siteStore.create(first))
            done()
            // A refused write changes nothing on the screen: Home must not appear while the write has time to finish.
            assertThrows(ComposeTimeoutException::class.java) { rule.waitUntil(2_000) { rule.onAllNodes(hasTestTag("route-Home")).fetchSemanticsNodes().isNotEmpty() } }
            rule.onNodeWithTag("route-Folders").assertExists()
            assertEquals(first, app.container.siteStore.load())
        }
    }

    @Test fun doneFromSettingsChangesOnlyTheProfileAndGoesBack() {
        val author = Identity("Ola", "ola@example.org")
        assertTrue(app.container.siteStore.save(Site(address, "main", workedExample, author = author)))
        app.publisherFactory = { tree("src/content/post/a.md", "src/content/post/b/index.md", "src/content/tag/t.md", "public/images/x.png", "static/uploads/y.png") }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("route-Home")); go(scenario, Route.Settings); go(scenario, Route.Folders())
            waitFor(hasText("src/content/post, 2 posts"))                                  // counted from the local repository
            rule.onNodeWithText("1 file").assertExists()                                    // src/content/tag
            rule.onNode(hasText("Photos go to") and hasClickAction()).performClick()
            rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).assertCountEquals(4)   // three folders, Another folder
            rule.onNode(hasText("public/images") and hasClickAction()).assertExists()
            rule.onNodeWithText("static/uploads").performClick(); rule.onNode(hasText("OK") and hasClickAction()).performClick()
            rule.onNodeWithText("/uploads").assertExists()
            done(); waitFor(hasTestTag("route-Settings"))
            val stored = app.container.siteStore.load()!!
            assertEquals(author, stored.author); assertEquals("0", stored.generation); assertEquals("main", stored.branch)
            assertEquals("static/uploads", stored.profile.media.folder); assertEquals("/uploads", stored.profile.media.urlPrefix)
            assertEquals(workedExample.folders, stored.profile.folders)
        }
    }

    @Test fun anUnreadableKeyFromSettingsShowsNoCounts() {
        assertTrue(app.container.siteStore.save(Site(address, "main", workedExample)))
        app.publisherFactory = { throw CredentialsUnreadable() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("route-Home")); go(scenario, Route.Folders())
            waitFor(hasText("New posts go to"))
            rule.onNode(hasText("New posts go to") and hasText("src/content/post")).assertExists()   // the path, without a count
            rule.onNodeWithText("4 posts").assertDoesNotExist()
            rule.onNode(hasContentDescription("Back") and hasClickAction()).performClick()
            waitFor(hasTestTag("route-Home"))
            assertEquals(Site(address, "main", workedExample), app.container.siteStore.load())
        }
    }

    // Back while Done waits for the store's lock: the closed entry adopts nothing, and the write never ran on Main.
    @Test fun backWhileSetupDoneWaitsForTheStoreAdoptsNothing() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("route-AddSite")); go(scenario, Route.Folders(ready))
            waitFor(hasText("src/content/post, 6 posts"))
            whileTheStoreIsLocked(writer = "adopt") {
                rule.onNodeWithText("Done").assertIsNotEnabled()
                rule.onNodeWithText("New posts go to").assertIsNotEnabled()
                rule.onNodeWithText("Photos go to").assertIsNotEnabled()
                rule.onNodeWithText("Address on the site").assertIsNotEnabled()
                rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))[0].assertIsNotEnabled()
                rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))[0].assertIsNotEnabled()
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            }
            waitFor(hasTestTag("route-AddSite"))
            assertNull(app.container.siteStore.load())
        }
    }

    @Test fun backWhileSettingsDoneWaitsForTheStoreKeepsTheStoredProfile() {
        val site = Site(address, "main", workedExample)
        assertTrue(app.container.siteStore.save(site))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("route-Home")); go(scenario, Route.Folders())
            waitFor(hasText("New posts go to"))
            rule.onNodeWithText("src/content/tag").performScrollTo().performClick()
            whileTheStoreIsLocked(writer = "update") { scenario.onActivity { assertTrue(nav(it).back()) } }
            waitFor(hasTestTag("route-Home"))
            assertEquals(site, app.container.siteStore.load())
        }
    }

    private fun nav(activity: MainActivity) = ViewModelProvider(activity)[NavHolder::class.java].nav!!

    /** Holds the store's lock on a helper thread, taps Done, waits for the entry's [writer] to block on the lock, runs [then]. */
    private fun whileTheStoreIsLocked(writer: String, then: () -> Unit) {
        val store = app.container.siteStore
        val locked = CountDownLatch(1); val release = CountDownLatch(1)
        val holder = CompletableFuture.runAsync { synchronized(store) { locked.countDown(); check(release.await(20, TimeUnit.SECONDS)) } }
        fun waiting() = Thread.getAllStackTraces().entries.firstOrNull { (thread, trace) ->
            thread.state == Thread.State.BLOCKED && trace.any { it.className.endsWith(".FoldersEntry") && it.methodName == writer }
        }?.key
        try {
            assertTrue(locked.await(10, TimeUnit.SECONDS))
            done()
            var blocked: Thread? = null
            rule.waitUntil(10_000) { shadowOf(Looper.getMainLooper()).idle(); blocked = waiting(); blocked != null }
            assertNotSame("Done must not block Main on the store", Looper.getMainLooper().thread, blocked)
            then()
        } finally {
            release.countDown(); holder.get(5, TimeUnit.SECONDS)
        }
        // The write finishes on its worker after the lock is free; the main looper runs its continuation.
        rule.waitUntil(10_000) { shadowOf(Looper.getMainLooper()).idle(); Thread.getAllStackTraces().values.none { t -> t.any { it.className.endsWith(".FoldersEntry") } } }
    }

    private fun tree(vararg paths: String): Publisher = object : Publisher by OfflinePublisher {
        override fun list(prefix: String) = paths.filter { it.startsWith(prefix) }.map { TreeEntry(it, "0".repeat(40), 33188) /* 0o100644, a regular file */ }
    }
}
