package pl.rycerz.wpisnik.ui.setup

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.CredentialsUnreadable
import pl.rycerz.wpisnik.data.Site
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
            whileTheStoreIsLocked(writer = "adopt") { scenario.onActivity { assertTrue(nav(it).back()) } }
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
