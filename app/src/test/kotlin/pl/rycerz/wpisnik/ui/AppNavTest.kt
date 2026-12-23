package pl.rycerz.wpisnik.ui

import android.os.Looper
import android.app.Activity
import android.content.Intent
import android.provider.MediaStore
import android.graphics.Bitmap
import android.net.Uri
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
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Config
import pl.rycerz.wpisnik.MainActivity
import pl.rycerz.wpisnik.TestWpisnikApp
import pl.rycerz.wpisnik.core.git.Auth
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
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.SetupDownload
import pl.rycerz.wpisnik.data.SetupStage
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.ui.composer.ComposerViewModel
import pl.rycerz.wpisnik.ui.composer.draftLane
import pl.rycerz.wpisnik.workedExample
import org.robolectric.shadows.ShadowSystemClock
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.HostKeyTrust
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.data.SiteSetup
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.trustForTest
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.outbox.Destination
import pl.rycerz.wpisnik.outbox.Outbox
import pl.rycerz.wpisnik.outbox.QueueResult
import pl.rycerz.wpisnik.photos.ImportedPhoto
import java.time.OffsetDateTime
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicReference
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

    @Test fun missingEditorSourceOffersRetryAndVisibleClose() {
        assertTrue(app.container.siteStore.save(Site(ready.address.url, "main", workedExample)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitRoute("Home")
            scenario.onActivity { ViewModelProvider(it)[NavHolder::class.java].nav!!.go(Route.Composer(revision = "a".repeat(64))) }
            fun failed() {
                rule.waitUntil(10_000) {
                    rule.onAllNodes(hasText("Could not open this post.")).fetchSemanticsNodes().isNotEmpty()
                }
            }
            failed()
            rule.target("Retry").performClick()
            failed()
            rule.target("Close").performClick()
            awaitRoute("Home")
            assertEquals(listOf(Route.Home), scenario.nav().routes)
            assertTrue(app.container.outbox.items.value.isEmpty())
        }
    }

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

    // Import and draft writes both resume on Main. Reading the outbox alone leaves that looper paused.
    private fun awaitPhotoSave(saved: () -> Boolean) {
        rule.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            saved()
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cameraReturnsToTheSameAcknowledgedDraftAfterRecreation() {
        assertTrue(app.container.siteStore.save(Site(ready.address.url, "main", workedExample)))
        val provider = app.packageManager.resolveContentProvider(app.packageName + ".camera", 0)!!
        pl.rycerz.wpisnik.photos.CameraProvider().attachInfo(app, provider)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openComposer()
            val words = "A photo by the pier."
            rule.onNodeWithTag("composer-text").performTextInput(words)
            rule.target("Add photos").performClick()
            rule.target("Take photo").performClick()
            var code = -1
            lateinit var uri: Uri
            rule.waitUntil(10_000) {
                scenario.onActivity { activity ->
                    shadowOf(activity).nextStartedActivityForResult?.let {
                        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, it.intent.action)
                        code = it.requestCode
                        uri = requireNotNull(it.intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java))
                    }
                }
                code != -1
            }
            val before = items.single()
            assertEquals(words, before.draft.text)
            val raw = File(app.cacheDir, "captures/" + uri.lastPathSegment)
            val image = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
            image.eraseColor(0xff438268.toInt())
            raw.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            image.recycle()
            scenario.recreate()
            awaitRoute("Composer")
            scenario.onActivity { assertTrue(it.activityResultRegistry.dispatchResult(code, Activity.RESULT_OK, null)) }
            awaitPhotoSave { items.singleOrNull()?.draft?.photos?.size == 1 }
            assertFalse(raw.exists())
            assertEquals(before.id, items.single().id)
            assertEquals(words, items.single().draft.text)
            rule.onNodeWithTag("photo-edit-0").performClick()
            rule.onNodeWithTag("photo-description").performTextInput("Blue water")
            rule.target("Done").performClick()
            awaitPhotoSave { items.single().draft.photos.single().description == "Blue water" }
            rule.onNodeWithTag("photo-remove-0").performClick()
            awaitPhotoSave { items.single().draft.photos.isEmpty() }
            rule.target("Undo").performClick()
            awaitPhotoSave { items.single().draft.photos.singleOrNull()?.description == "Blue water" }
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun photoPickerUsesOnlyTheRemainingSlotsAndSingleSelectionForTheLastOne() {
        assertTrue(app.container.siteStore.save(Site(ready.address.url, "main", workedExample)))
        val outbox = app.container.outbox
        val photo = outbox.photos.save(ImportedPhoto(byteArrayOf(1, 2, 3), "webp"))!!
        val draft = PostDraft("Pier", "src/content/post", language = "en", photos = List(8) { photo })
        val id = outbox.saveDraft(null, draft)!!
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitRoute("Home")
            scenario.onActivity { ViewModelProvider(it)[NavHolder::class.java].nav!!.go(Route.Composer(id)) }
            awaitRoute("Composer")
            fun select(room: Int): Int {
                rule.waitUntil(10_000) {
                    rule.onAllNodes(hasTestTag("composer-add-photo") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                rule.target("Add photos").performClick()
                rule.target("Choose photos").performClick()
                var code = -1
                rule.waitUntil(10_000) {
                    scenario.onActivity { activity ->
                        shadowOf(activity).nextStartedActivityForResult?.let {
                            assertEquals(MediaStore.ACTION_PICK_IMAGES, it.intent.action)
                            assertEquals(room, it.intent.getIntExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 1))
                            code = it.requestCode
                        }
                    }
                    code != -1
                }
                return code
            }
            val code = select(2)
            val image = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
            val bytes = java.io.ByteArrayOutputStream()
            assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, bytes))
            image.recycle()
            val uri = Uri.parse("content://pictures/ferry")
            shadowOf(app.contentResolver).registerInputStream(uri, bytes.toByteArray().inputStream())
            scenario.onActivity {
                assertTrue(it.activityResultRegistry.dispatchResult(code, Activity.RESULT_OK, Intent().setData(uri)))
            }
            awaitPhotoSave { items.single().draft.photos.size == 9 }
            val last = select(1)
            scenario.onActivity {
                assertTrue(it.activityResultRegistry.dispatchResult(last, Activity.RESULT_CANCELED, null))
            }
            rule.waitForIdle()
            assertEquals(9, items.single().draft.photos.size)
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
                // No editor exists while the read is held.
                rule.waitForIdle()
                rule.onAllNodesWithTag("composer-text").assertCountEquals(0)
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

    /** Answers Connect for a key the phone trusts: the repository can be pushed to and filters. */
    private class Reachable(private val trust: HostKeyTrust, private val offer: HostKeyOffer) : Publisher {
        override fun check(): CheckResult {
            if (!trust.accept(offer)) throw GitError.HostKeyRejected(offer)
            return CheckResult("main", listOf("main"), canPush = true, filterSupported = true)
        }
        override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult = throw GitError.NoConnection(null)
        override fun list(prefix: String) = emptyList<TreeEntry>()
        override fun read(path: String): ByteArray? = null
        override fun fetch(paths: List<String>): Map<String, ByteArray> = error("unexpected call: fetch")
        override fun publish(changes: List<Change>, author: Identity): PublishResult = error("unexpected call: publish")
        override fun close() = Unit
    }

    /** A queued post that a run stopped with [reason]. */
    private fun stopped(text: String, reason: Attention): String {
        val outbox = app.container.outbox
        val draft = PostDraft("$text\n", "src/content/post", language = "en")
        val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
        val id = outbox.saveDraft(null, draft)!!
        val queued = outbox.queue(id, draft, PostFile.prepare(workedExample, draft, time), time,
            Destination(ready.address.url, "main"), emptyList())
        assertTrue(queued is QueueResult.Queued)
        ShadowSystemClock.advanceBy(Outbox.UNDO_WINDOW)
        val run = outbox.beginRun()!!
        assertEquals(listOf(id), outbox.claim(run, 20, Long.MAX_VALUE).map { it.id })
        assertTrue(outbox.attention(run, id, reason, clearMark = false))
        outbox.endRun(run)
        return id
    }

    private fun stateOf(id: String) = items.single { it.id == id }.state

    @Test fun editFromARefusedPhotoLeadsToTheSavedCopyAndANewName() {
        val profile = workedExample.copy(media = MediaRule("pictures", "/img", "slug-n"))
        val site = Site(ready.address.url, "main", profile)
        assertTrue(app.container.siteStore.save(site))
        val outbox = app.container.outbox
        val photo = outbox.photos.save(ImportedPhoto(byteArrayOf(3, 5, 7), "webp"))!!
        val original = PostDraft("Pier", "src/content/post", language = "en", photos = listOf(photo))
        val draft = PostPhotos.place(profile, original, 0, original.text.length).draft
        val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
        val prepared = PostFile.prepare(profile, draft, time)
        val path = prepared.photos.single().path
        val id = outbox.saveDraft(null, draft)!!
        assertTrue(outbox.queue(id, draft, prepared, time, Destination(site.address, "main"), emptyList())
            is QueueResult.Queued)
        ShadowSystemClock.advanceBy(Outbox.UNDO_WINDOW)
        val run = outbox.beginRun()!!
        assertEquals(id, outbox.claim(run, 1, Long.MAX_VALUE).single().id)
        assertTrue(outbox.attention(run, id, Attention.Stale(path, "a".repeat(40), photo = true), clearMark = false))
        outbox.endRun(run)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitRoute("Home")
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("home-attention")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("home-attention").performClick()
            rule.waitUntil(10_000) { rule.onAllNodesWithText("Edit").fetchSemanticsNodes().isNotEmpty() }
            rule.target("Edit").performClick()
            awaitRoute("Composer")
            val help = app.getString(pl.rycerz.wpisnik.R.string.photo_taken, path.substringAfterLast('/'))
            fun awaitingPhoto() = rule.waitUntil(10_000) {
                rule.onAllNodesWithText(help).fetchSemanticsNodes().isNotEmpty()
            }
            awaitingPhoto()
            scenario.recreate()
            awaitingPhoto()
            rule.onNodeWithTag("composer-text").performTextReplacement(original.text)
            rule.waitUntil(10_000) { rule.onAllNodesWithText("Put back with photos").fetchSemanticsNodes().isNotEmpty() }
            rule.target("Put back with photos").performClick()
            awaitPhotoSave { items.single().draft.photos == original.photos }
            assertEquals(original.text, items.single().draft.text)
            val updated = PostFile.prepare(profile, items.single().draft, time, used = setOf(path))
            assertTrue(updated.photos.single().path != path)
            assertEquals(photo.sha256, items.single().draft.photos.single().sha256)
        }
    }

    @Test fun missingPhotoExportRechecksTheHeldCopyAfterRotation() {
        val site = Site(ready.address.url, "main", workedExample)
        assertTrue(app.container.siteStore.save(site))
        val outbox = app.container.outbox
        val bytes = byteArrayOf(3, 5, 7)
        val photo = outbox.photos.save(ImportedPhoto(bytes, "webp"))!!
        val draft = PostDraft("Pier", "src/content/post", language = "en", photos = listOf(photo))
        val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
        val prepared = PostFile.prepare(workedExample, draft, time)
        val path = prepared.photos.single().path
        val id = outbox.saveDraft(null, draft)!!
        assertTrue(outbox.queue(id, draft, prepared, time, Destination(site.address, "main"), emptyList())
            is QueueResult.Queued)
        ShadowSystemClock.advanceBy(Outbox.UNDO_WINDOW)
        val run = outbox.beginRun()!!
        assertEquals(id, outbox.claim(run, 1, Long.MAX_VALUE).single().id)
        val reason = Attention.Stale(path, null, photo = true, missingFromPost = true)
        assertTrue(outbox.attention(run, id, reason, clearMark = false))
        outbox.endRun(run)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitRoute("Home")
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("home-attention")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("home-attention").performClick()
            rule.waitUntil(10_000) { rule.onAllNodesWithText("Save photo").fetchSemanticsNodes().isNotEmpty() }
            rule.target("Save photo").performClick()
            var code = -1
            scenario.onActivity { activity ->
                val request = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, request.intent.action)
                assertEquals(path.substringAfterLast('/'), request.intent.getStringExtra(Intent.EXTRA_TITLE))
                assertEquals("image/webp", request.intent.type)
                code = request.requestCode
            }
            scenario.recreate()
            awaitRoute("Home")
            val target = Uri.parse("content://documents/export")
            val output = java.io.ByteArrayOutputStream()
            shadowOf(app.contentResolver).registerOutputStream(target, output)
            app.grantUriPermission(app.packageName, target, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            scenario.onActivity {
                assertTrue(it.activityResultRegistry.dispatchResult(code, Activity.RESULT_OK, Intent().setData(target)))
            }
            awaitPhotoSave { output.size() == bytes.size }
            org.junit.Assert.assertArrayEquals(bytes, output.toByteArray())
            assertEquals(OutboxState.NeedsAttention(reason), stateOf(id))
        }
    }

    /** A repair that is adopted retries what it cures, on the process's own scope; a first setup retries nothing. */
    @Test fun anAdoptedRepairRetriesTheCuredItemsAFirstSetupDoesNot() {
        val c = app.container
        val offer = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43))
        c.hostKeys.trustForTest(offer)
        app.setupFactory = { cc -> SiteSetup(cc.siteStore, cc.hostKeys) { _, _, trust -> Reachable(trust, offer) } }
        val keyMissing = stopped("Fog on the pass this morning.", Attention.KeyNotOnServer)
        val elsewhere = stopped("Rain over the old bridge.", Attention.OtherDestination)
        val first = ready.copy(generation = c.siteStore.newGeneration().name)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitRoute("AddSite")
            // A first setup: Where posts go adopts the site and Home opens.
            scenario.onActivity { ViewModelProvider(it)[NavHolder::class.java].nav!!.go(Route.Folders(first)) }
            awaitRoute("Folders")
            rule.waitUntil(10_000) { rule.onAllNodes(hasText("Done") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
            rule.target("Done").performClick()
            awaitRoute("Home")
            app.awaitProcessWork()
            rule.waitForIdle()
            assertEquals(OutboxState.NeedsAttention(Attention.KeyNotOnServer), stateOf(keyMissing))
            assertEquals(emptyList<String>(), app.scheduler.calls.filter { it.startsWith("afterSend") })
            // A repair: the key is trusted, so Connect is adopted at once and a new Home opens.
            scenario.onActivity { ViewModelProvider(it)[NavHolder::class.java].nav!!.go(Route.Repair) }
            awaitRoute("Repair")
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("public-key")).fetchSemanticsNodes().isNotEmpty() }
            rule.target("Connect").performClick()
            awaitRoute("Home")
            rule.waitUntil(10_000) { stateOf(keyMissing) is OutboxState.Waiting }
            app.awaitProcessWork()
            assertEquals(OutboxState.NeedsAttention(Attention.OtherDestination), stateOf(elsewhere))
            assertEquals(listOf(Route.Home), scenario.nav().routes)
        }
    }

    @Test fun aNewAddressKeepsTheSiteAndWakesItsStoppedPost() {
        val c = app.container
        val site = Site(ready.address.url, null, workedExample, Identity("Ola", "ola@example.org"), "main")
        assertTrue(c.siteStore.save(site))
        val post = stopped("Fog on the pass this morning.", Attention.PushRefused("This repository has moved"))
        val address = "git@git.example.net:ola/blog.git"
        val generation = c.siteStore.newGeneration().name
        app.setupFactory = { cc ->
            object : SiteSetup(cc.siteStore, cc.hostKeys) {
                override fun move(original: Site, address: RemoteAddress, auth: Auth, keep: Boolean, download: SetupDownload?,
                    stage: (SetupStage) -> Unit): ConnectOutcome {
                    assertEquals(site, original)
                    assertFalse("The phone's key stays shared", keep)
                    return ready.copy(address = address, generation = generation)
                }
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitRoute("Home")
            scenario.onActivity { ViewModelProvider(it)[NavHolder::class.java].nav!!.go(Route.Repair) }
            awaitRoute("Repair")
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("public-key")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("address-field").performTextReplacement(address)
            rule.onNodeWithText("If this is the same repository", substring = true).assertExists()
            rule.target("Connect").performClick()
            awaitRoute("Home")
            rule.waitUntil(10_000) { stateOf(post) is OutboxState.Waiting }
            app.awaitProcessWork()
            assertEquals(site.copy(address = address, movedFrom = site.address, branch = "main", generation = generation), c.siteStore.load())
        }
    }

    /** Like [Reachable], and tells when its connection closes, which is the end of Connect's work with the server. */
    private class Closing(trust: HostKeyTrust, offer: HostKeyOffer, private val closed: () -> Unit) : Publisher by Reachable(trust, offer) {
        override fun close() = closed()
    }

    /** True while some thread waits for the site store's lock inside [SiteStore.update]. */
    private fun anUpdateWaitsForTheStore(): Boolean = Thread.getAllStackTraces().any { (thread, frames) ->
        thread.state == Thread.State.BLOCKED &&
            frames.any { it.className == SiteStore::class.java.name && it.methodName == "update" }
    }

    /**
     * The repair's cure is handed to the process right after the adoption is stored: Back that clears the repair entry
     * between the stored update and the return to the main thread does not lose it, and nothing navigates. Two gates
     * keep the update and its return apart: the store's lock, held until the adoption's update is seen waiting for it,
     * and the main looper, which runs the return only when this thread idles it.
     */
    @Test fun anAdoptionsCureSurvivesTheEntryClearedBeforeItsReturn() {
        val c = app.container
        val offer = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43))
        c.hostKeys.trustForTest(offer)
        val keyMissing = stopped("Fog on the pass this morning.", Attention.KeyNotOnServer)
        assertTrue(c.siteStore.save(Site(ready.address.url, "main", workedExample, generation = c.siteStore.newGeneration().name)))
        val before = c.siteStore.load()!!.generation
        // When Connect closes its connection, another thread takes the site store's lock, so the adoption's update waits.
        val taken = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        var holder: Thread? = null
        app.setupFactory = { cc ->
            SiteSetup(cc.siteStore, cc.hostKeys) { _, _, trust ->
                Closing(trust, offer) {
                    holder = thread {
                        try {
                            synchronized(cc.siteStore) {
                                taken.countDown()
                                check(release.await(30, TimeUnit.SECONDS)) { "the store was never released" }
                            }
                        } catch (t: Throwable) {
                            failure.set(t)
                        }
                    }
                    check(taken.await(10, TimeUnit.SECONDS)) { "the store's lock was not taken" }
                }
            }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitRoute("Home")
                val nav = scenario.nav()
                scenario.onActivity { nav.go(Route.Repair) }
                awaitRoute("Repair")
                rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("public-key")).fetchSemanticsNodes().isNotEmpty() }
                rule.target("Connect").performClick()
                rule.waitUntil(10_000) { taken.count == 0L }
                // The main thread hands Connect's answer to the adoption once it has arrived; its update then waits for
                // the lock.
                rule.waitUntil(10_000) {
                    rule.waitForIdle()
                    anUpdateWaitsForTheStore()
                }
                release.countDown()
                val held = checkNotNull(holder)
                held.join(10_000)
                assertFalse("the holding thread did not finish", held.isAlive)
                failure.get()?.let { throw AssertionError("the holding thread failed", it) }
                // Stored on disk. From here on this thread does not idle the main looper, so the return has not run.
                rule.waitUntil(10_000) { c.siteStore.load()?.generation != before }
                assertEquals(listOf(Route.Home, Route.Repair), nav.routes)
                // Back clears the repair entry before its return.
                assertTrue(nav.back())
                rule.waitForIdle()
                assertEquals(listOf(Route.Home), nav.routes)
                rule.waitUntil(10_000) { stateOf(keyMissing) is OutboxState.Waiting }
                app.awaitProcessWork()
            }
        } finally {
            release.countDown()
        }
    }

    /**
     * The composer writes the author through the application's settings queue: an older write waiting there does not land
     * over the newer one made in the composer.
     */
    @Test fun theComposersAuthorWriteKeepsTheUsersOrder() {
        val c = app.container
        assertTrue(c.siteStore.save(Site(ready.address.url, "main", workedExample)))
        ActivityScenario.launch(MainActivity::class.java).use {
            openComposer()
            rule.onNodeWithTag("composer-text").performTextInput("Fog on the pass this morning.")
            rule.waitUntil(10_000) { items.size == 1 }
            val slow = CountDownLatch(1)
            try {
                c.settingsStorage.submit { slow.await(30, TimeUnit.SECONDS) }
                val older = c.settingsStorage.submit { c.siteStore.update { it.copy(author = Identity("Older Name", "older@example.invalid")) } }
                // Send waits for the live check of what was typed.
                rule.waitUntil(10_000) { rule.onAllNodes(hasText("Send") and hasClickAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                rule.target("Send").performClick()
                rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("author-name")).fetchSemanticsNodes().isNotEmpty() }
                rule.onNodeWithTag("author-name").performTextInput("Ola")
                rule.onNodeWithTag("author-email").performTextInput("ola@example.invalid")
                rule.onNode(hasText("Save") and hasClickAction()).performClick()
                rule.waitForIdle()
                // The newer write waits behind the older one.
                assertNull(c.siteStore.load()!!.author)
                slow.countDown()
                rule.waitUntil(10_000) { older.isCompleted }
                assertTrue(runBlocking { older.await() })
                rule.waitUntil(10_000) { c.siteStore.load()?.author == Identity("Ola", "ola@example.invalid") }
                // The composer goes on with its Send: the post is queued and Home is back.
                awaitRoute("Home")
                assertEquals(Identity("Ola", "ola@example.invalid"), c.siteStore.load()!!.author)
            } finally {
                slow.countDown()
            }
        }
    }
}
