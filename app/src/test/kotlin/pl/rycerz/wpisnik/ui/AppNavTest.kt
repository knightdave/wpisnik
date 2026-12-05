package pl.rycerz.wpisnik.ui

import android.os.Looper
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.workedExample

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
        nav.go(Route.NewPost)
        nav.replaceAll(Route.AddSite)
        assertFalse(nav.back())
        assertEquals(Route.AddSite, nav.top)
        assertEquals(listOf(Route.Folders(), Route.Settings, Route.NewPost, Route.Home), popped)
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
            rule.onNodeWithTag("route-Home").assertExists()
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
        for (route in listOf(Route.Repair, Route.Home, Route.NewPost, Route.Settings)) {
            assertEquals(Route.AddSite, guard(route, hasSite = false))
            assertEquals(route, guard(route, hasSite = true))
        }
    }
}
