package pl.rycerz.wpisnik.ui

import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.pressBack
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
import org.robolectric.annotation.Config
import pl.rycerz.wpisnik.MainActivity
import pl.rycerz.wpisnik.TestWpisnikApp
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.CheckResult
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.SyncProgress
import pl.rycerz.wpisnik.core.git.SyncResult
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.ui.composer.ComposerViewModel
import pl.rycerz.wpisnik.ui.composer.draftLane
import pl.rycerz.wpisnik.workedExample
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.EmptyCoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = TestWpisnikApp::class)
class AppNavTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val app = ApplicationProvider.getApplicationContext<TestWpisnikApp>()
    private val ready = ConnectOutcome.Ready(
        RemoteAddress.parse("git@git.example.org:ola/blog.git")!!,
        "main", workedExample, emptyMap(), emptyList(), "0123456789abcdef",
    )

    private class Probe : ViewModel() {
        var cleared = false
        override fun onCleared() { cleared = true }
    }

    private fun probe(nav: NavState) = ViewModelProvider(
        nav.topOwner, viewModelFactory { initializer { Probe() } },
    )[Probe::class.java]

    private fun awaitRoute(name: String) {
        rule.waitUntil(10_000) {
            rule.onAllNodesWithTag("route-$name").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun ActivityScenario<MainActivity>.nav(): NavState {
        lateinit var result: NavState
        onActivity { result = ViewModelProvider(it)[NavHolder::class.java].nav!! }
        return result
    }

    /** From Home, New post; returns once the composer has loaded and takes typing. */
    private fun openComposer() {
        awaitRoute("Home")
        rule.target("New post").performClick()
        awaitRoute("Composer")
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasTestTag("composer-text") and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private val items get() = app.container.outboxActions.items.value

    @Test fun newPostOpensComposer() {
        assertTrue(app.container.siteStore.save(Site(ready.address.url, "main", workedExample)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openComposer()
            assertEquals(listOf(Route.Home, Route.Composer()), scenario.nav().routes)
            // The site's default folder of two listed ones, and the first language it offers.
            rule.target("Folder: post").assertExists()
            rule.target("Language: EN").assertExists()
            // Nothing on the composer opens another composer, so the stack never holds two.
            rule.onAllNodes(hasText("New post") or hasContentDescription("New post")).assertCountEquals(0)
            scenario.recreate()
            awaitRoute("Composer")
            assertEquals(listOf(Route.Home, Route.Composer()), scenario.nav().routes)
            rule.onAllNodes(hasText("New post") or hasContentDescription("New post")).assertCountEquals(0)
        }
    }

    @Test fun composerBackIsHandledByTheComposer() {
        assertTrue(app.container.siteStore.save(Site(ready.address.url, "main", workedExample)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openComposer()
            val text = rule.onNodeWithTag("composer-text")
            text.performTextInput("Fog on the pass this morning.")
            // The first meaningful edit is saved at once; the next one waits for the ticker, so Back has to save it.
            rule.waitUntil(10_000) { items.size == 1 }
            text.performTextInput(" Then the road appeared.")
            val release = CountDownLatch(1)
            draftLane.dispatch(EmptyCoroutineContext) { release.await(30, TimeUnit.SECONDS) }
            try {
                pressBack()
                // Back did not pop the entry: the composer is closing and stays until its save is confirmed.
                rule.waitForIdle()
                assertEquals(listOf(Route.Home, Route.Composer()), scenario.nav().routes)
                text.assert(SemanticsMatcher.expectValue(SemanticsProperties.IsEditable, false))
            } finally {
                release.countDown()
            }
            awaitRoute("Home")
            assertEquals(listOf(Route.Home), scenario.nav().routes)
            assertEquals(OutboxState.Unfinished, items.single().state)
            assertEquals("Fog on the pass this morning. Then the road appeared.", items.single().draft.text)
            // With nothing typed, Back closes and leaves no record.
            openComposer()
            pressBack()
            awaitRoute("Home")
            assertEquals(1, items.size)
        }
    }

    @Test fun completionOnlyPopsTheTopEntry() {
        assertTrue(app.container.siteStore.save(Site(ready.address.url, "main", workedExample)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openComposer()
            rule.onNodeWithTag("composer-text").performTextInput("Fog on the pass this morning.")
            rule.waitUntil(10_000) { items.size == 1 }
            lateinit var composer: ComposerViewModel
            scenario.onActivity {
                val nav = ViewModelProvider(it)[NavHolder::class.java].nav!!
                composer = ViewModelProvider(nav.topOwner)[ComposerViewModel::class.java]
                // Not offered by the app: an entry above the composer while its close completes.
                nav.go(Route.Settings)
            }
            awaitRoute("Settings")
            scenario.onActivity { composer.close() }
            rule.waitUntil(10_000) { composer.state.value.closed }
            rule.waitForIdle()
            assertEquals(listOf(Route.Home, Route.Composer(), Route.Settings), scenario.nav().routes)
            rule.onNodeWithTag("route-Settings").assertExists()
            // Back on top, the closed composer leaves at once.
            pressBack()
            awaitRoute("Home")
            assertEquals(listOf(Route.Home), scenario.nav().routes)
            assertEquals(1, items.size)
        }
    }

    /** Serves posts from memory, for filling a post cache; it never connects. */
    private class TaggedSite(private val files: Map<String, String>) : Publisher {
        override fun check(): CheckResult = throw GitError.NoConnection(null)
        override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult = throw GitError.NoConnection(null)
        override fun list(prefix: String) = files.filterKeys { it.startsWith(prefix) }.map { (path, text) ->
            TreeEntry(path, Publishers.blobId(text.encodeToByteArray()), 0x81A4)
        }
        override fun read(path: String) = files[path]?.encodeToByteArray()
        override fun fetch(paths: List<String>): Map<String, ByteArray> = error("unexpected call: fetch")
        override fun publish(changes: List<Change>, author: Identity): PublishResult = error("unexpected call: publish")
        override fun close() = Unit
    }

    /**
     * The composer is built only once the tags used before are in memory, so a stored draft whose cursor ends a hashtag
     * offers them as soon as it shows, with no other edit, even when the cache is read slowly.
     */
    @Test fun cachedTagsAppearAfterSlowLoadWithoutAnotherEdit() {
        val c = app.container
        val site = Site(ready.address.url, "main", workedExample, generation = c.siteStore.newGeneration().name)
        assertTrue(c.siteStore.save(site))
        val posts = mapOf(
            "src/content/post/ferry.md" to "---\ntitle: \"Ferry\"\ntags: [\"prom\", \"przystan\"]\n---\n\nThe ferry was late.\n",
            "src/content/post/harbour.md" to "---\ntitle: \"Harbour\"\ntags: [\"prom\"]\n---\n\nRain over the harbour.\n",
        )
        // Written through another instance, so the container's cache still has to read its file.
        PostCache(File(c.siteStore.generationDir(site), "post-cache.json")).update(TaggedSite(posts), workedExample)
        val id = checkNotNull(c.outboxActions.saveDraft(null, PostDraft("Fog on the pass this morning.\n\n#pr", "src/content/post", language = "en")))
        val cache = c.postCache(site)
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        // The cache's first read waits for its lock, which this thread holds until released.
        thread {
            synchronized(cache) {
                reading.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
        }
        assertTrue(reading.await(10, TimeUnit.SECONDS))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitRoute("Home")
                scenario.onActivity { ViewModelProvider(it)[NavHolder::class.java].nav!!.go(Route.Composer(id)) }
                awaitRoute("Composer")
                // Time for an editor built without the tags to load its draft and look for suggestions.
                val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
                while (System.nanoTime() < end) {
                    rule.waitForIdle()
                    Thread.sleep(20)
                }
                rule.onAllNodes(hasText("#prom")).assertCountEquals(0)
                release.countDown()
                rule.waitUntil(10_000) { rule.onAllNodes(hasText("#prom") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
                rule.target("#przystan").assertExists()
                assertEquals("Fog on the pass this morning.\n\n#pr",
                    rule.onNodeWithTag("composer-text").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            }
        } finally {
            release.countDown()
        }
    }

    @Test fun delayedContainerInitializationKeepsUiResponsiveAndRoutesUnavailable() {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        app.beforeContainerCreation = {
            check(Looper.myLooper() != Looper.getMainLooper())
            started.countDown()
            check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                try {
                    rule.waitUntil(10_000) { started.count == 0L }
                    scenario.onActivity { assertNull(ViewModelProvider(it)[NavHolder::class.java].nav) }
                } finally {
                    release.countDown()
                }
                awaitRoute("AddSite")
            }
        } finally {
            release.countDown()
            app.beforeContainerCreation = null
        }
    }

    @Test fun noSiteStartsAtAddSite() {
        ActivityScenario.launch(MainActivity::class.java).use { awaitRoute("AddSite") }
    }

    @Test fun navStateIsABackStack() {
        val popped = mutableListOf<Route>()
        val nav = NavState(Route.Home) { popped += it }
        nav.go(Route.Settings)
        nav.go(Route.Folders())
        assertEquals(Route.Folders(), nav.top)
        assertTrue(nav.back())
        assertEquals(Route.Settings, nav.top)
        assertTrue(nav.back())
        assertFalse(nav.back())
        assertEquals(Route.Home, nav.top)
        nav.go(Route.Composer())
        nav.replaceAll(Route.AddSite)
        assertFalse(nav.back())
        assertEquals(Route.AddSite, nav.top)
        assertEquals(listOf(Route.Folders(), Route.Settings, Route.Composer(), Route.Home), popped)
    }

    @Test fun eachEntryHasItsOwnViewModelsClearedWhenItLeaves() {
        val popped = mutableListOf<Probe>()
        lateinit var removed: Probe
        val nav = NavState(Route.AddSite) {
            if (it is Route.Folders) {
                assertTrue(removed.cleared)
                popped += removed
            }
        }
        nav.go(Route.Folders())
        val first = probe(nav)
        assertSame(first, probe(nav))
        removed = first
        nav.back()
        assertTrue(first.cleared)
        nav.go(Route.Folders())
        assertNotSame(first, probe(nav))
        removed = probe(nav)
        nav.replaceAll(Route.Home)
        assertTrue(removed.cleared)
        assertEquals(listOf(first, removed), popped)
    }

    @Test fun holderClearsEveryStoreWhenTheActivityScopeEnds() {
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val holder = ViewModelProvider(owner, viewModelFactory { initializer { NavHolder() } })[NavHolder::class.java]
        val popped = mutableListOf<Route>()
        val nav = NavState(Route.AddSite) { popped += it }.also { holder.nav = it }
        val root = probe(nav)
        nav.go(Route.Folders(ready))
        val folders = probe(nav)
        owner.viewModelStore.clear()
        assertTrue(folders.cleared)
        assertTrue(root.cleared)
        assertNull(holder.nav)
        assertEquals(listOf(Route.Folders(ready), Route.AddSite), popped)
    }

    @Test fun returningFromBackMarksOnlyTheRevealedEntryOnce() {
        val nav = NavState(Route.Home)
        val home = nav.topOwner
        assertFalse(nav.consumeReturn(home))
        nav.go(Route.Settings)
        val settings = nav.topOwner
        assertFalse(nav.consumeReturn(settings))
        nav.go(Route.Folders())
        nav.back()
        assertSame(settings, nav.topOwner)
        assertFalse(nav.consumeReturn(home))
        assertTrue(nav.consumeReturn(settings))
        assertFalse(nav.consumeReturn(settings))
        nav.back()
        assertSame(home, nav.topOwner)
        assertTrue(nav.consumeReturn(home))
        assertFalse(nav.consumeReturn(home))
    }

    @Test fun aSetupFoldersEntryCarriesItsOwnReady() {
        val firstReady = ready.copy(counts = mapOf(ready.profile.defaultFolder to 1))
        val secondReady = ready.copy(generation = "fedcba9876543210", counts = mapOf(ready.profile.defaultFolder to 2))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitRoute("AddSite")
            lateinit var firstOwner: ViewModelStoreOwner
            scenario.onActivity { activity ->
                val nav = ViewModelProvider(activity)[NavHolder::class.java].nav!!
                nav.go(Route.Folders(firstReady))
                firstOwner = nav.topOwner
            }
            rule.onNodeWithTag("route-Folders").assertExists()
            scenario.recreate()
            awaitRoute("Folders")
            scenario.onActivity { activity ->
                val nav = ViewModelProvider(activity)[NavHolder::class.java].nav!!
                assertSame(firstOwner, nav.topOwner)
                assertSame(firstReady, (nav.top as Route.Folders).ready)
                nav.go(Route.Folders(secondReady))
                assertNotSame(firstOwner, nav.topOwner)
                assertSame(secondReady, (nav.top as Route.Folders).ready)
            }
            rule.waitUntil(10_000) { rule.onAllNodesWithText("${ready.profile.defaultFolder}, 2 posts").fetchSemanticsNodes().isNotEmpty() }
            pressBack()
            scenario.onActivity { activity ->
                val nav = ViewModelProvider(activity)[NavHolder::class.java].nav!!
                assertSame(firstReady, (nav.top as Route.Folders).ready)
            }
            rule.waitUntil(10_000) { rule.onAllNodesWithText("${ready.profile.defaultFolder}, 1 post").fetchSemanticsNodes().isNotEmpty() }
            pressBack()
            awaitRoute("AddSite")
        }
    }

    @Test fun systemBackReturnsFromSettingsAfterRecreate() {
        assertTrue(app.container.siteStore.save(Site(ready.address.url, "main", workedExample)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitRoute("Home")
            lateinit var home: Probe
            lateinit var settings: Probe
            scenario.onActivity { home = probe(ViewModelProvider(it)[NavHolder::class.java].nav!!) }
            rule.onNodeWithTag("nav-settings").performClick()
            scenario.onActivity { settings = probe(ViewModelProvider(it)[NavHolder::class.java].nav!!) }
            scenario.recreate()
            awaitRoute("Settings")
            scenario.onActivity {
                assertSame(settings, probe(ViewModelProvider(it)[NavHolder::class.java].nav!!))
                assertFalse(home.cleared)
                assertFalse(settings.cleared)
            }
            pressBack()
            awaitRoute("Home")
            scenario.onActivity {
                assertSame(home, probe(ViewModelProvider(it)[NavHolder::class.java].nav!!))
                assertTrue(settings.cleared)
            }
            rule.onNodeWithTag("nav-settings").performClick()
        }
        // Unlike rotation, a launch with a new activity scope starts from the stored site.
        ActivityScenario.launch(MainActivity::class.java).use { awaitRoute("Home") }
    }

    @Test fun unavailableRouteIsReplacedWithAnAddSiteRoot() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitRoute("AddSite")
            scenario.onActivity { ViewModelProvider(it)[NavHolder::class.java].nav!!.go(Route.Folders()) }
            rule.onNodeWithTag("route-AddSite").assertExists()
            scenario.onActivity {
                val nav = ViewModelProvider(it)[NavHolder::class.java].nav!!
                assertEquals(Route.AddSite, nav.top)
                assertFalse(nav.back())
            }
        }
    }

    @Test fun routesNeedWhatTheyShow() {
        assertEquals(Route.AddSite, guard(Route.Folders(), hasSite = false))
        assertEquals(Route.Folders(ready), guard(Route.Folders(ready), hasSite = false))
        assertEquals(Route.Folders(), guard(Route.Folders(), hasSite = true))
        assertEquals(Route.AddSite, guard(Route.AddSite, hasSite = true))
        for (route in listOf(Route.Repair, Route.Home, Route.Composer(), Route.Settings)) {
            assertEquals(Route.AddSite, guard(route, hasSite = false))
            assertEquals(route, guard(route, hasSite = true))
        }
    }
}
