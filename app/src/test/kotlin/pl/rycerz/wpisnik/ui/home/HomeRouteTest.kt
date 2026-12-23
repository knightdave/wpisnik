package pl.rycerz.wpisnik.ui.home

import android.view.inputmethod.EditorInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.pressBack
import java.io.File
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import pl.rycerz.wpisnik.MainActivity
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.TestWpisnikApp
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.CheckResult
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.GitTransfer
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.HostKeyTrust
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.LfsTarget
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.SiteRepoBuilder
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.SyncProgress
import pl.rycerz.wpisnik.core.git.SyncResult
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.repoDir
import pl.rycerz.wpisnik.data.trustForTest
import pl.rycerz.wpisnik.data.SiteSetup
import pl.rycerz.wpisnik.data.ChildRepository
import pl.rycerz.wpisnik.outbox.FolderProblem
import pl.rycerz.wpisnik.outbox.PairReceipt
import pl.rycerz.wpisnik.outbox.RepositoryStep
import pl.rycerz.wpisnik.outbox.bindPair
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.outbox.Destination
import pl.rycerz.wpisnik.outbox.Outbox
import pl.rycerz.wpisnik.outbox.QueueResult
import pl.rycerz.wpisnik.ui.NavHolder
import pl.rycerz.wpisnik.ui.NavState
import pl.rycerz.wpisnik.ui.Route
import pl.rycerz.wpisnik.ui.target
import pl.rycerz.wpisnik.workedExample
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasNoClickAction
import androidx.compose.ui.test.isDialog
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import pl.rycerz.wpisnik.outbox.Attempt
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.outbox.Run
import pl.rycerz.wpisnik.ui.assertNamedDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = TestWpisnikApp::class)
class HomeRouteTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<TestWpisnikApp>()
    private val address = "git@git.example.org:sample/blog.git"
    private val offer = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43))

    private class FakeSite(
        private val files: Map<String, String>,
        private val trust: HostKeyTrust,
        private val offer: HostKeyOffer,
    ) : Publisher {
        private fun hello() {
            if (!trust.accept(offer)) throw GitError.HostKeyRejected(offer)
        }

        override fun check(): CheckResult {
            hello()
            return CheckResult("main", listOf("main"), canPush = true, filterSupported = true)
        }

        override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult {
            hello()
            return SyncResult("t", true)
        }

        override fun list(prefix: String) = files.filterKeys { it.startsWith(prefix) }.map { (path, text) ->
            TreeEntry(path, Publishers.blobId(text.encodeToByteArray()), 0x81A4)
        }

        override fun read(path: String) = files[path]?.encodeToByteArray()
        override fun fetch(paths: List<String>): Map<String, ByteArray> = error("unexpected call: fetch")
        override fun publish(changes: List<Change>, author: Identity): PublishResult = error("unexpected call: publish")
        override fun close() = Unit
    }

    private fun waitFor(matcher: SemanticsMatcher) = rule.waitUntil(10_000) {
        rule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun fixFromHomeRecoversAMissingPinAndAFailedAdoptionKeepsTheSite() {
        assumeFalse(System.getProperty("user.name") == "root")
        val c = app.container
        val posts = mapOf("src/content/post/a.md" to "---\ntitle: \"Rain over the harbour\"\npublishDate: 2026-11-02T10:00:00Z\n---\n\nGrey.\n")
        app.publisherFactory = { FakeSite(posts, it.hostKeys, offer) }
        app.setupFactory = { cc -> SiteSetup(cc.siteStore, cc.hostKeys) { _, _, trust -> FakeSite(posts, trust, offer) } }
        assertTrue(c.siteStore.save(Site(address, null, workedExample, generation = c.siteStore.newGeneration().name)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Wpisnik does not know this server's key"))
            rule.onNodeWithText("Rain over the harbour").assertExists()
            val originalHome = scenario.nav().topOwner
            rule.target("Fix").performClick()
            waitFor(hasTestTag("route-Repair"))
            waitFor(hasTestTag("public-key"))
            rule.target("Connect").performClick()
            waitFor(hasText("Trust this server?"))
            rule.target("Trust").performClick()
            waitFor(hasText("Rain over the harbour"))
            assertEquals(HostKeyStore.Verdict.Trusted, c.hostKeys.verdict(offer))
            rule.onNodeWithTag("home-problem").assertDoesNotExist()
            val adopted = c.siteStore.load()!!.generation
            assertNotSame(originalHome, scenario.nav().topOwner)

            // This is the route opened by Settings' Address and sign-in item.
            scenario.onActivity { ViewModelProvider(it)[NavHolder::class.java].nav!!.go(Route.Repair) }
            waitFor(hasTestTag("public-key"))
            assertTrue(c.siteDir.setWritable(false))
            try {
                rule.target("Connect").performClick()
                waitFor(hasText("Something went wrong. Try again."))
                rule.onNodeWithTag("route-Repair").assertExists()
                assertEquals(adopted, c.siteStore.load()!!.generation)
            } finally {
                c.siteDir.setWritable(true)
            }
            rule.target("Back").performClick()
            waitFor(hasTestTag("route-Home"))
        }
    }

    @Test fun returningFromTrustWaitsForTheSubmittedPinBeforeCheckingTheServerAgain() {
        val c = app.container
        val replacement = offer.copy(fingerprint = "SHA256:" + "B".repeat(43))
        val files = mapOf("src/content/post/a.md" to "---\ntitle: Harbour notes\n---\n\nRain.\n")
        val syncs = AtomicInteger()
        val secondSync = CountDownLatch(1)
        app.publisherFactory = {
            val server = FakeSite(files, it.hostKeys, replacement)
            object : Publisher by server {
                override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult {
                    if (syncs.incrementAndGet() == 2) secondSync.countDown()
                    return server.sync(allowFullTip, progress)
                }
            }
        }
        assertTrue(c.siteStore.save(Site(address, null, workedExample)))
        c.hostKeys.trustForTest(offer)
        val pending = CountDownLatch(1)
        val release = CountDownLatch(1)
        app.beforeSettingsCommit = {
            pending.countDown()
            release.await(20, TimeUnit.SECONDS)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                waitFor(hasTestTag("home-problem"))
                rule.onNodeWithText("Harbour notes").assertExists()
                val home = scenario.nav().topOwner
                rule.onNodeWithText("Settings").performClick()
                waitFor(hasText("The server's key changed"))
                rule.target("Start with formatting on").performClick()
                assertTrue(pending.await(10, TimeUnit.SECONDS))
                rule.target("The server's key changed").performClick()
                rule.onNodeWithText("Now: " + replacement.fingerprint).assertExists()
                rule.target("Trust new key").performClick()
                rule.target("Back").performClick()
                waitFor(hasText("Harbour notes"))
                assertSame(home, scenario.nav().topOwner)
                assertFalse("Home reconnected while the pin was queued", secondSync.await(750, TimeUnit.MILLISECONDS))
                release.countDown()
                rule.waitUntil(10_000) {
                    rule.onAllNodes(hasTestTag("home-problem")).fetchSemanticsNodes().isEmpty()
                }
                assertEquals(2, syncs.get())
                assertEquals(HostKeyStore.Verdict.Trusted, c.hostKeys.verdict(replacement))
            } finally {
                release.countDown()
            }
        }
    }

    private fun ActivityScenario<MainActivity>.nav(): NavState {
        lateinit var result: NavState
        onActivity { result = ViewModelProvider(it)[NavHolder::class.java].nav!! }
        return result
    }

    @Test fun folderAdoptionStartsAFreshHomeWithLocalPostsWhileOffline() {
        val c = app.container
        val files = mapOf("src/content/post/a.md" to "---\ntitle: Harbour notes\n---\n\nRain.\n")
        val ready = ConnectOutcome.Ready(
            RemoteAddress.parse(address)!!, "main", workedExample, emptyMap(), emptyList(), c.siteStore.newGeneration().name,
        )
        val prepared = Site(address, null, workedExample, resolvedBranch = ready.branch, generation = ready.generation)
        val local = FakeSite(files, { false }, offer)
        app.publisherFactory = {
            assertEquals(prepared, it.siteStore.load())
            object : Publisher by local {
                override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult =
                    throw GitError.NoConnection(null)
            }
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasTestTag("route-AddSite"))
            val setup = scenario.nav()
            scenario.onActivity { setup.go(Route.Folders(ready)) }
            waitFor(hasTestTag("route-Folders"))
            val foldersOwner = scenario.nav().topOwner
            waitFor(hasText("Done"))
            rule.target("Done").performClick()
            waitFor(hasText("Harbour notes"))
            assertNotSame(foldersOwner, scenario.nav().topOwner)
            assertEquals(listOf("Harbour notes"), c.postCache(prepared).posts().map { it.title })
            rule.onNodeWithTag("home-problem").assertDoesNotExist()
        }
    }

    @Test @Config(qualifiers = PHONE) fun siteActionVisitsOnlyTheExplicitPublicAddress() {
        val c = app.container
        val files = mapOf("src/content/post/a.md" to "---\ntitle: Harbour notes\n---\n\nRain.\n")
        val profile = workedExample.copy(siteUrl = "https://blog.example.org/news",
            folders = workedExample.folders.map { it.copy(permalink = "/notes/{slug}/") })
        app.publisherFactory = { FakeSite(files, { true }, offer) }
        assertTrue(c.siteStore.save(Site(address, "main", profile)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Harbour notes"))
            val home = scenario.nav().topOwner
            val shadow = org.robolectric.Shadows.shadowOf(app)
            rule.target("Open on site").assertIsDisplayed()
            assertNull(shadow.peekNextStartedActivity())
            rule.target("Open on site").performClick()
            val visit = requireNotNull(shadow.nextStartedActivity)
            assertEquals(android.content.Intent.ACTION_VIEW, visit.action)
            assertTrue(visit.hasCategory(android.content.Intent.CATEGORY_BROWSABLE))
            assertEquals("https://blog.example.org/news/notes/a/", visit.dataString)
            assertNull(shadow.peekNextStartedActivity())
            assertSame(home, scenario.nav().topOwner)
            assertTrue(c.outbox.items.value.isEmpty())
        }
    }

    @Test @Config(qualifiers = PHONE) fun siteActionDeleteAsksFirstSurvivesRotationAndCanBeUndone() {
        savedSite()
        val box = app.container.outbox
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Post 12"))
            val home = scenario.nav().topOwner
            fun ask() {
                rule.onNode(hasContentDescription("Options for Post 12")).performClick()
                rule.target("Delete").performClick()
                rule.assertNamedDialog("Delete this post?")
                rule.onNodeWithText("This will remove “Post 12” from the site and may remove photos no other post uses.").assertIsDisplayed()
            }
            ask()
            pressBack()
            rule.onNode(isDialog()).assertDoesNotExist()
            assertTrue(box.items.value.isEmpty())
            ask()
            scenario.recreate()
            waitFor(hasText("Delete this post?"))
            assertTrue(box.items.value.isEmpty())
            val click = requireNotNull(rule.target("Delete").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            rule.runOnUiThread { click(); click() }
            waitFor(undo)
            val queued = box.items.value.single()
            assertTrue(queued.queued!!.deleting)
            assertEquals("Post 12", queued.queued.title)
            assertSame(home, scenario.nav().topOwner)
            rule.onNode(undo).performClick()
            rule.waitUntil(10_000) { box.items.value.none { it.queued?.deleting == true } }
            rule.waitForIdle()
            assertTrue(box.items.value.isEmpty())
            assertSame(home, scenario.nav().topOwner)
            rule.onNode(hasTestTag("composer-text")).assertDoesNotExist()
            ask()
            pressBack()
        }
    }

    @Test @Config(qualifiers = PHONE) fun siteActionDeleteAsksForAnAuthorAndNeedsAFreshConfirmation() {
        savedSite()
        assertTrue(c.siteStore.update { it.copy(author = null) })
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasText("Post 12"))
            fun requestDelete() {
                rule.onNode(hasContentDescription("Options for Post 12")).performClick()
                rule.target("Delete").performClick()
                rule.assertNamedDialog("Delete this post?")
                rule.target("Delete").performClick()
            }
            requestDelete()
            waitFor(hasText("Author"))
            pressBack()
            assertTrue(items().isEmpty())
            assertNull(c.siteStore.load()!!.author)
            requestDelete()
            waitFor(hasText("Author"))
            rule.onNodeWithTag("author-name").performTextInput("Ola")
            rule.onNodeWithTag("author-email").performTextInput("ola@example.org")
            rule.target("Save").performClick()
            waitFor(hasText("Author saved. Choose Delete again to confirm."))
            assertTrue(items().isEmpty())
            assertEquals(Identity("Ola", "ola@example.org"), c.siteStore.load()!!.author)
            rule.target("Close").performClick()
            requestDelete()
            waitFor(undo)
            assertTrue(items().single().queued!!.deleting)
        }
    }

    @Test @Config(qualifiers = PHONE) fun siteActionRefusesToDeleteAChangedPost() {
        savedSite(replaceFirst = true)
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasText("Post 12"))
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Post 01"))
            rule.onNode(hasContentDescription("Options for Post 01")).performScrollTo().performClick()
            rule.target("Delete").performClick()
            rule.target("Delete").performClick()
            waitFor(hasText("This post changed. Refresh the list and try again."))
            assertTrue(app.container.outbox.items.value.isEmpty())
        }
    }

    private fun stoppedEdit(
        delete: Boolean = false, photo: String? = null, postAlsoMissing: Boolean = false, keptPhoto: Boolean = false,
    ): Pair<String, Attention.Stale> {
        val path = "src/content/post/weather.md"
        val source = "---\ntitle: Harbour notes\nlanguage: en\n---\n\nRain.\n" +
            if (keptPhoto) "\n![Pier](/media/pier.webp)\n" else ""
        val other = source.replace("Rain.", "Different weather.")
        val siteFiles = if (postAlsoMissing) emptyMap() else mapOf(path to if (photo == null) other else source)
        app.publisherFactory = { FakeSite(siteFiles, { true }, offer) }
        assertTrue(c.siteStore.save(Site(address, "main", workedExample, Identity("Ola", "ola@example.org"))))
        val bytes = source.encodeToByteArray()
        val entry = TreeEntry(path, Publishers.blobId(bytes), 0x81a4)
        val box = c.outbox
        val dest = Destination(address, "main")
        val files = if (keptPhoto) listOf(entry, TreeEntry("public/media/pier.webp",
            Publishers.blobId("Pier".encodeToByteArray()), entry.mode)) else listOf(entry)
        val key = box.revisions.capture(dest, workedExample, entry, bytes, files)!!
        val original = box.revisions.open(key)!!.post.initial
        val words = "Fresh words." + if (photo == null) "" else "\n\n![Sail](/media/$photo)"
        val id = box.saveEdit(null, key, original.copy(draft = original.draft.copy(text = words)))!!
        val target = photo?.let { "public/media/$it" }
        assertEquals(QueueResult.Queued(path), box.queueEdit(id, queuedAt, dest, delete, setOfNotNull(target)))
        ShadowSystemClock.advanceBy(Outbox.UNDO_WINDOW)
        val run = box.beginRun()!!
        assertEquals(id, box.claim(run, 1, Long.MAX_VALUE).single().id)
        val changed = if (postAlsoMissing) Attention.Stale(path, null, existing = true)
        else Attention.Stale(target ?: path, Publishers.blobId(other.encodeToByteArray()), existing = true, actualMode = entry.mode)
        assertTrue(box.attention(run, id, changed, clearMark = true))
        box.endRun(run)
        return id to changed
    }

    @Test @Config(qualifiers = PHONE) fun siteActionDroppingChangesSurvivesRotationAndBackKeepsTheEdit() {
        val (id, changed) = stoppedEdit()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openPhone()
            waitFor(hasText("Resolve"))
            rule.target("Resolve").performClick()
            rule.target("Drop my changes").performClick()
            waitFor(hasText("Discard local changes?"))
            scenario.recreate()
            waitFor(hasText("Discard local changes?"))
            pressBack()
            waitFor(hasText("Drop my changes"))
            assertEquals(OutboxState.NeedsAttention(changed), state(id))
            assertEquals("Fresh words.", items().single().draft.text)
            rule.target("Drop my changes").performClick()
            rule.target("Discard").performClick()
            rule.waitUntil(10_000) { items().isEmpty() }
        }
    }

    @Test @Config(qualifiers = PHONE) fun siteActionPhotoConflictReopensTheSavedWords() {
        val (id, changed) = stoppedEdit(photo = "sail.webp")
        ActivityScenario.launch(MainActivity::class.java).use {
            openPhone()
            waitFor(hasText(changed.path))
            rule.onNodeWithText("Resolve").assertDoesNotExist()
            rule.target("Edit").performScrollTo().performClick()
            waitFor(hasText("Update"))
            val words = "Fresh words.\n\n![Sail](/media/sail.webp)"
            waitFor(hasText(words))
            assertEquals(OutboxState.Unfinished, state(id))
            assertEquals(words, c.outbox.loadEdit(id)!!.draft.text)
        }
    }

    @Test @Config(qualifiers = PHONE) fun siteActionCopyAsksForAuthorWithoutDroppingTheEdit() {
        val (id, changed) = stoppedEdit()
        assertTrue(c.siteStore.update { it.copy(author = null) })
        ActivityScenario.launch(MainActivity::class.java).use {
            openPhone()
            waitFor(hasText("Resolve"))
            rule.target("Resolve").performClick()
            rule.target("Keep as a new post").performClick()
            waitFor(hasText("Author") or hasText("Could not make a new post"))
            rule.onNodeWithText("Author").assertIsDisplayed()
            pressBack()
            assertEquals(OutboxState.NeedsAttention(changed), state(id))
        }
    }

    @Test @Config(qualifiers = PHONE) fun siteActionCopyRefusedBySchedulerDoesNotBlamePhotos() {
        val (id, changed) = stoppedEdit()
        app.scheduler.confirms = false
        ActivityScenario.launch(MainActivity::class.java).use {
            openPhone()
            waitFor(hasText("Resolve"))
            rule.target("Resolve").performClick()
            rule.target("Keep as a new post").performClick()
            val issue = "Could not save your choice. Check the post and try again."
            waitFor(hasText(issue) or hasText("Could not make a new post"))
            rule.onNodeWithText(issue).assertIsDisplayed()
            rule.onNodeWithText("Edit").assertDoesNotExist()
            assertEquals(OutboxState.NeedsAttention(changed), state(id))
        }
    }

    @Test @Config(qualifiers = PHONE) fun siteActionOfflineCopyExplainsRetryAndStillAllowsEditing() {
        val (id, changed) = stoppedEdit(photo = "sail.webp", postAlsoMissing = true)
        app.online.value = false
        ActivityScenario.launch(MainActivity::class.java).use {
            openPhone()
            waitFor(hasText("Resolve"))
            rule.target("Resolve").performClick()
            rule.target("Keep as a new post").performClick()
            waitFor(hasText("Check your connection and try again.", substring = true))
            assertEquals(OutboxState.NeedsAttention(changed), state(id))
            rule.target("Edit").performClick()
            awaitComposer()
            assertEquals(OutboxState.Unfinished, state(id))
        }
    }

    @Test @Config(qualifiers = PHONE) fun siteActionFailedCopyCanRecoverTextEvenIfTheOriginalIsGone() {
        val (id, changed) = stoppedEdit(photo = "sail.webp", postAlsoMissing = true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openPhone()
            fun tryCopy() {
                waitFor(hasText("Resolve"))
                rule.target("Resolve").performClick()
                rule.onNodeWithText("Overwrite the site version").assertDoesNotExist()
                rule.target("Keep as a new post").performClick()
                waitFor(hasText("Edit"))
                assertEquals(OutboxState.NeedsAttention(changed), state(id))
            }
            tryCopy()
            rule.target("Close").performClick()
            rule.onNodeWithText("Edit").assertDoesNotExist()
            tryCopy()
            scenario.recreate()
            waitFor(hasText("Edit"))
            rule.target("Edit").performClick()
            waitFor(hasText("Fresh words.\n\n![Sail](/media/sail.webp)"))
            waitFor(hasText("Update"))
            assertEquals(OutboxState.Unfinished, state(id))
        }
    }

    @Test @Config(qualifiers = PHONE) fun siteActionOverwriteKeepsTheVersionShownBeforeRotation() {
        val (id, changed) = stoppedEdit()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openPhone()
            waitFor(hasText("Resolve"))
            rule.target("Resolve").performClick()
            waitFor(hasText("Overwrite the site version"))
            pressBack()
            assertEquals(OutboxState.NeedsAttention(changed), state(id))
            rule.target("Resolve").performClick()
            scenario.recreate()
            waitFor(hasText("Overwrite the site version"))
            rule.target("Overwrite the site version").performClick()
            rule.waitUntil(10_000) { state(id) is OutboxState.Waiting }
            val run = c.outbox.beginRun()!!
            val claim = c.outbox.claim(run, 1, Long.MAX_VALUE).single()
            assertEquals(TreeEntry(changed.path, changed.actualBlobId!!, changed.actualMode!!), claim.change!!.overwrite)
            assertTrue(claim.change!!.removals.isEmpty())
            c.outbox.endRun(run)
        }
    }

    @Test @Config(qualifiers = PHONE) fun siteActionKeepingACopyGetsAFreshPathAndUndo() {
        val (id, changed) = stoppedEdit()
        ActivityScenario.launch(MainActivity::class.java).use {
            openPhone()
            waitFor(hasText("Resolve"))
            rule.target("Resolve").performClick()
            rule.target("Keep as a new post").performClick()
            waitFor(undo)
            val item = items().single()
            assertEquals(id, item.id)
            assertTrue(item.queued!!.copying)
            assertTrue(changed.path != item.queued.path)
        }
    }

    @Test @Config(qualifiers = PHONE) fun siteActionCancellingAStaleDeletionLeavesTheSiteRow() {
        val (id, _) = stoppedEdit(delete = true)
        ActivityScenario.launch(MainActivity::class.java).use {
            openPhone()
            waitFor(hasText("Resolve"))
            rule.target("Resolve").performClick()
            rule.onNodeWithText("Overwrite the site version").assertDoesNotExist()
            rule.onNodeWithText("Keep as a new post").assertDoesNotExist()
            rule.target("Cancel deletion").performClick()
            rule.waitUntil(10_000) { state(id) == null }
            rule.onNodeWithTag("nav-home").performClick()
            waitFor(hasText("Harbour notes") and hasTestTag("post-row"))
            assertTrue(items().isEmpty())
        }
    }

    @Test fun siteLinksRecomputeTheHomeTitleAfterSavingAndClearingTheAddress() {
        val c = app.container
        val files = mapOf("src/content/post/a.md" to "---\ntitle: Harbour notes\n---\n\nRain.\n")
        app.publisherFactory = { FakeSite(files, { true }, offer) }
        assertTrue(c.siteStore.save(Site(address, "main", workedExample)))
        val fallback = c.siteName(requireNotNull(c.siteStore.load()))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Harbour notes"))
            val home = scenario.nav().topOwner
            fun change(from: String, address: String, expected: String) {
                rule.target("Settings").performClick()
                waitFor(hasTestTag("route-Settings"))
                waitFor(hasText(from))
                rule.target(from).performClick()
                rule.onNodeWithText("Where posts go").performClick()
                waitFor(hasTestTag("public-site"))
                rule.onNodeWithTag("public-site").performScrollTo().performTextReplacement(address)
                if (address.isNotEmpty()) {
                    rule.onNodeWithTag("post-address:src/content/post").performScrollTo().performTextReplacement("/notes/{slug}/")
                    scenario.recreate()
                    waitFor(hasTestTag("post-address:src/content/post") and hasText("/notes/{slug}/"))
                }
                rule.target("Done").performClick()
                waitFor(hasText("Start with formatting on"))
                waitFor(hasText(expected))
                pressBack()
                waitFor(hasTestTag("route-Home"))
                waitFor(hasText(expected))
                assertSame(home, scenario.nav().topOwner)
                val profile = requireNotNull(c.siteStore.load()).profile
                assertEquals(address.ifEmpty { null }, profile.siteUrl)
                assertEquals("/notes/{slug}/", profile.folders.single { it.path == profile.defaultFolder }.permalink)
            }
            change(fallback, "https://blog.example.org/news", "blog.example.org")
            change("blog.example.org", "", fallback)
        }
    }

    @Test fun returningFromSettingsReloadsAndNewPostClosesAcrossRecreation() {
        val c = app.container
        val files = mapOf(
            "src/content/post/a.md" to "---\ntitle: Harbour notes\n---\n\nRain.\n",
            "src/content/tag/b.md" to "---\ntitle: Travel notes\n---\n\nBoats.\n",
        )
        val syncs = AtomicInteger()
        val local = FakeSite(files, { true }, offer)
        app.publisherFactory = {
            object : Publisher by local {
                override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult {
                    syncs.incrementAndGet()
                    return local.sync(allowFullTip, progress)
                }
            }
        }
        assertTrue(c.siteStore.save(Site(address, null, workedExample)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Harbour notes"))
            val home = scenario.nav().topOwner
            rule.onNodeWithText("Travel notes").assertDoesNotExist()
            rule.target("Settings").performClick()
            waitFor(hasTestTag("route-Settings"))
            val siteName = c.siteName(requireNotNull(c.siteStore.load()))
            waitFor(hasText(siteName))
            rule.target(siteName).performClick()
            rule.onNodeWithText("Where posts go").performClick()
            waitFor(hasText("New posts go to"))
            val listedFolder = rule.onNode(hasText("src/content/tag") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
            listedFolder.performScrollTo().performClick()
            listedFolder.assertIsOn()
            rule.target("Done").performClick()
            waitFor(hasText("Start with formatting on"))
            val saved = requireNotNull(c.siteStore.load())
            assertTrue("Done must persist the newly listed folder", saved.profile.folders.single { it.path == "src/content/tag" }.listed)
            pressBack()
            assertEquals("System Back must return to the original Home", Route.Home, scenario.nav().top)
            waitFor(hasTestTag("route-Home"))
            rule.waitUntil(10_000) {
                rule.onAllNodes(hasText("Harbour notes")).fetchSemanticsNodes()
                syncs.get() >= 2
            }
            waitFor(hasText("Travel notes"))
            rule.waitUntil(10_000) { syncs.get() == 2 }
            scenario.recreate()
            waitFor(hasText("Travel notes"))
            assertSame(home, scenario.nav().topOwner)
            assertEquals(2, syncs.get())

            rule.target("New post").performClick()
            waitFor(hasTestTag("composer-text") and hasSetTextAction())
            rule.onNodeWithTag("composer-text").performTextInput("Fog on the pass this morning.")
            val items = { c.outboxActions.items.value }
            // The first meaningful edit is saved at once; the rest waits for the ticker or the activity's stop.
            rule.waitUntil(10_000) { items().size == 1 }
            val draft = items().single().id
            rule.onNodeWithTag("composer-text").performTextInput(" Then the road appeared.")
            val typed = "Fog on the pass this morning. Then the road appeared."
            scenario.recreate()
            waitFor(hasTestTag("route-Composer"))
            waitFor(hasTestTag("composer-text") and hasSetTextAction())
            assertEquals(typed, rule.onNodeWithTag("composer-text").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            rule.waitUntil(10_000) { items().singleOrNull()?.draft?.text == typed }
            assertEquals("no second record", listOf(draft), items().map { it.id })
            rule.target("Close").performClick()
            waitFor(hasText("Travel notes"))
            assertSame(home, scenario.nav().topOwner)
            assertEquals(listOf(draft), items().map { it.id })
            rule.target("New post").performClick()
            waitFor(hasTestTag("route-Composer"))
            pressBack()
            waitFor(hasTestTag("route-Home"))
            assertSame(home, scenario.nav().topOwner)
            assertEquals(listOf(draft), items().map { it.id })
        }
    }

    /** A local checkout with a real tracking ref. FakeSite supplies the listing and never fetches a post. */
    private fun savedSite(replaceFirst: Boolean = false) {
        val c = app.container
        val root = c.siteStore.newGeneration()
        val repo = SiteRepoBuilder.build(root, "site")
        val dir = repoDir(root)
        assertTrue(repo.dir.renameTo(dir))
        File(dir, "config").appendText(
            "\n[remote \"origin\"]\n\turl = $address\n[wpisnik]\n\trequestedBranch = main\n\tbranch = main\n",
        )
        val ref = File(dir, "refs/remotes/origin/main")
        assertTrue(ref.parentFile!!.mkdirs())
        ref.writeText(repo.tip + "\n")
        val files = repo.posts.associate { post ->
            val extra = if (replaceFirst && post.path.endsWith("01.md")) "Something new.\n" else ""
            post.path to post.content.decodeToString() + extra
        }
        app.publisherFactory = { FakeSite(files, { true }, offer) }
        assertTrue(c.siteStore.create(Site(address, "main", workedExample, Identity("Ola", "ola@example.org"),
            generation = root.name)))
    }

    @Test fun interruptedFolderPostCanOnlyBecomeANewDraftByExplicitChoice() {
        savedSite()
        val box = c.outbox
        val draft = post("Morning ferry")
        val id = box.saveDraft(null, draft)!!
        val pin = "1".repeat(40)
        val child = ChildRepository("src", "../writing.git", null, "ssh://git@git.example.org/sample/writing.git",
            null, "main", pin, pin, "saved", "secret", "previous")
        assertTrue(box.queue(id, draft, PostFile.prepare(workedExample, draft, queuedAt), queuedAt,
            Destination(address, "main"), emptyList(), children = listOf(child)) is QueueResult.Queued)
        ShadowSystemClock.advanceBy(Outbox.UNDO_WINDOW)
        val run = box.beginRun()!!
        assertEquals(id, box.claim(run, 20, Long.MAX_VALUE).single().id)
        val claim = box.repath(run, id, "src/content/post/post-12.md")!!
        val receipt = PairReceipt("Ola", "ola@example.org", listOf(claim.blob), listOf(RepositoryStep(pin, "2".repeat(40))))
        assertNotNull(box.markAttempt(run, id, claim.bindPair("3".repeat(40), receipt)))
        assertTrue(box.attention(run, id, Attention.NoFilter, clearMark = false))
        box.endRun(run)
        c.credentials.ensureSshKey().privateKey.fill(0)
        app.setupFactory = { cc -> SiteSetup(cc.siteStore, cc.hostKeys) { _, _, _ -> throw GitError.AuthRefused(null) } }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openPhone()
            fun tap(label: String) {
                waitFor(hasText(label) and hasClickAction())
                rule.target(label).performScrollTo().performClick()
            }
            fun back() = scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            // Leaving the sign-in form must keep the original attempt on hold.
            tap("Fix")
            waitFor(hasText("The server does not know this key yet. Add it there, then connect again."))
            val download = scenario.nav().routes.last() as Route.PostAccess
            assertTrue(download.reuse)
            assertEquals(id, download.issue.id)
            tap("Sign-in")
            waitFor(hasText("Connect"))
            assertEquals(download.copy(reuse = false), scenario.nav().routes.last())
            back()
            waitFor(hasTestTag("route-Home"))
            assertEquals(OutboxState.NeedsAttention(Attention.NoFilter), state(id))
            // A successful parent download also clears ordinary download holds for that site.
            val waiting = stopped("Low tide.", Attention.NoFilter)
            app.setupFactory = { cc -> SiteSetup(cc.siteStore, cc.hostKeys) { _, _, _ ->
                FakeSite(emptyMap(), { true }, offer)
            } }
            val fix = inRow("Morning ferry", hasText("Fix"))
            waitFor(fix)
            val originalHome = scenario.nav().topOwner
            rule.onNode(fix).performScrollTo().performClick()
            rule.waitUntil(10_000) {
                rule.onAllNodes(hasTestTag("route-Home")).fetchSemanticsNodes().isNotEmpty() &&
                    scenario.nav().topOwner !== originalHome
            }
            assertTrue(checkNotNull(c.siteStore.load()).generation != download.generation)
            app.awaitProcessWork()
            assertTrue(state(waiting) is OutboxState.Waiting)
            assertTrue(box.discard(waiting))
            // The folder is no longer connected, so the exact retry still refuses this pair.
            assertEquals(OutboxState.NeedsAttention(Attention.NoFilter), state(id))
            assertTrue(box.retry(id, Attention.NoFilter))
            val check = box.beginRun()!!
            assertEquals(id, box.claim(check, 20, Long.MAX_VALUE).single().id)
            assertTrue(box.attention(check, id, Attention.SignInRefused, clearMark = false, FolderProblem("src")))
            box.endRun(check)
            openPhone()
            // The folder has disappeared. Only an explicit repair may wake this post.
            tap("Check folder")
            waitFor(hasText("Check the folder settings"))
            rule.onNodeWithText("src").assertIsDisplayed()
            tap("OK")
            back()
            tap("Read post")
            assertEquals(OutboxState.NeedsAttention(Attention.SignInRefused), state(id))
            waitFor(hasText(draft.text))
            tap("Keep a copy")
            assertTrue(box.retry(id, Attention.SignInRefused))
            val resumed = box.beginRun()!!
            assertEquals(id, box.claim(resumed, 20, Long.MAX_VALUE).single().id)
            waitFor(hasText(app.getString(R.string.copy_busy)))
            rule.onNodeWithText("Stop and keep a copy").assertDoesNotExist()
            assertTrue(box.attention(resumed, id, Attention.Failed, clearMark = false))
            box.endRun(resumed)
            tap("Keep a copy")
            scenario.recreate()
            tap("Stop and keep a copy")
            waitFor(hasText("Saved copy"))
            assertTrue(items().isEmpty())
            back()
            waitFor(hasTestTag("nav-home"))
            rule.onNodeWithTag("nav-home").performClick()
            waitFor(hasText("Post 12"))
            rule.onNodeWithText("Post 12").performClick()
            waitFor(hasText("Post reserved on this phone"))
            tap("Read saved copy")
            waitFor(hasText("Saved copy"))
            back()
            waitFor(hasText("Post 12"))
            rule.target("Settings").performClick()
            waitFor(hasTestTag("route-Settings"))
            tap("Saved copies")
            tap("Morning ferry")
            tap("Start a new draft")
            assertTrue(items().isEmpty())
            tap("Start draft")
            awaitComposer()
            assertEquals(draft.text, composerText())
            assertEquals(OutboxState.Unfinished, items().single().state)
            assertFalse(id == items().single().id)
            assertNotNull(box.posts.value[id]?.savedAt)
            assertEquals(listOf(Route.Home, Route.Composer(items().single().id)), scenario.nav().routes)
        }
    }

    @Test fun existingOpenFailureDoesNotReturnFromSettings() {
        savedSite(replaceFirst = true)
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasText("Post 12"))
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Post 01"))
            rule.onNodeWithText("Post 01").performClick()
            val message = "This post changed. Refresh the list and try again."
            waitFor(hasText(message))
            rule.target("Settings").performClick()
            waitFor(hasTestTag("route-Settings"))
            pressBack()
            waitFor(hasText("Post 01"))
            rule.onNodeWithText(message).assertDoesNotExist()
        }
    }

    @Test fun existingBackCancelsAReadBeforeItCanOpenTheEditor() {
        savedSite()
        val box = app.container.outbox
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Post 12"))
            // Hold the first edit lookup off the UI thread until after Back.
            synchronized(box) {
                rule.onNodeWithText("Post 12").performClick()
                waitFor(hasText("Opening post..."))
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                rule.onNodeWithText("Opening post...").assertDoesNotExist()
                assertEquals(Route.Home, scenario.nav().top)
            }
            rule.onNodeWithText("Post 11").performClick()
            waitFor(hasTestTag("composer-text"))
            rule.onNodeWithText("Post 11").assertIsDisplayed()
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitFor(hasText("Post 12"))
            assertTrue(box.items.value.isEmpty())
        }
    }

    @Test fun existingCacheOpensTheActualPostAndKeepsTheReadersPlace() {
        savedSite()
        val c = app.container
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Post 12"))
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Post 01"))
            rule.onNodeWithText("Post 01").performClick()
            waitFor(hasTestTag("composer-text") and hasText("This is a fixture post.", substring = true))
            rule.target("Update").assertIsNotEnabled()
            scenario.recreate()
            waitFor(hasTestTag("composer-text"))
            assertTrue(c.outbox.items.value.isEmpty())
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitFor(hasText("Post 01"))
            rule.onNodeWithText("Post 01").assertIsDisplayed()
            assertTrue(c.outbox.items.value.isEmpty())

            rule.onNodeWithText("Post 01").performClick()
            waitFor(hasTestTag("composer-text"))
            rule.onNodeWithTag("composer-text").performClick().performTextReplacement("New text.\n\n#microblog")
            rule.waitUntil(10_000) {
                rule.onAllNodes(hasText("Update") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            rule.target("Update").performClick()
            waitFor(hasTestTag("route-Home"))
            val item = c.outbox.items.value.single()
            assertTrue(item.state is OutboxState.Waiting)
            assertEquals("src/content/post/post-01.md", item.queued!!.path)
        }
    }

    @Test fun existingRowWithChangedIdentityOffersRefreshInsteadOfOpeningDifferentBytes() {
        savedSite(replaceFirst = true)
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasText("Post 12"))
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Post 01"))
            rule.onNodeWithText("Post 01").performClick()
            waitFor(hasText("This post changed. Refresh the list and try again."))
            rule.target("Refresh posts").assertIsDisplayed()
            rule.onNodeWithTag("route-Composer").assertDoesNotExist()
            assertTrue(app.container.outbox.items.value.isEmpty())
        }
    }

    @Test fun existingSiteRowReopensItsSavedEditAndKeepsSearchAfterRotation() {
        val c = app.container
        val path = "src/content/post/a.md"
        val source = "---\ntitle: Harbour notes\n---\n\nRain.\n"
        val other = "src/content/post/0.md" to "---\ntitle: Ferry day\n---\n\nBoat.\n"
        val listing = mapOf(path to source, other) +
            (1..9).associate { "src/content/post/z$it.md" to "---\ntitle: Stop $it\n---\n\nBy the lake." }
        app.publisherFactory = { FakeSite(listing, { true }, offer) }
        assertTrue(c.siteStore.save(Site(address, "main", workedExample)))
        val bytes = source.encodeToByteArray()
        val entry = TreeEntry(path, Publishers.blobId(bytes), 0x81a4)
        val box = c.outbox
        val key = box.revisions.capture(Destination(address, "main"), workedExample, entry, bytes, listOf(entry))!!
        val original = box.revisions.open(key)!!.post.initial
        val id = box.saveEdit(null, key, original.copy(draft = original.draft.copy(text = "Local words.")))!!
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Ferry day"))
            val home = scenario.nav().topOwner
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Stop 9"))
            rule.onNodeWithText("Stop 9").assertIsDisplayed()
            rule.target("Search").performClick()
            waitFor(hasText("Ferry day"))
            rule.onNodeWithTag("home-query").performTextInput("harbour")
            rule.waitUntil(10_000) { rule.onAllNodes(hasText("Ferry day")).fetchSemanticsNodes().isEmpty() }
            rule.onNodeWithTag("site-row", useUnmergedTree = true).performClick()
            waitFor(hasText("Local words.") and hasTestTag("composer-text"))
            rule.onNodeWithTag("composer-text").performClick().performTextReplacement("Fresh words.")
            scenario.recreate()
            waitFor(hasText("Fresh words.") and hasTestTag("composer-text"))
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitFor(hasText("harbour") and hasTestTag("home-query"))
            assertSame(home, scenario.nav().topOwner)
            assertEquals("Fresh words.", box.loadEdit(id)!!.draft.text)
            assertEquals(listOf(id), box.items.value.map { it.id })
            rule.onNodeWithText("Ferry day").assertDoesNotExist()
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            rule.onNodeWithTag("home-query").assertDoesNotExist()
            rule.onNodeWithText("Stop 9").assertIsDisplayed()
        }
    }

    @Test fun existingUnavailablePostCanRetryOrGoBackWithoutCreatingADraft() {
        val c = app.container
        val files = mapOf("src/content/post/a.md" to "---\ntitle: Harbour notes\n---\n\nRain.\n")
        // The listing has a row but this fixture deliberately has no local Git objects.
        app.publisherFactory = { FakeSite(files, { true }, offer) }
        assertTrue(c.siteStore.save(Site(address, "main", workedExample)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Harbour notes"))
            val home = scenario.nav().topOwner
            rule.onNodeWithText("Harbour notes").performClick()
            waitFor(hasText("Could not open this post."))
            rule.target("Retry").performClick()
            waitFor(hasText("Could not open this post."))
            // Another action finishing in the background must not stack two notices or lose its error.
            scenario.homeModel().message(R.string.home_action_failed)
            rule.waitForIdle()
            val failure = "Could not save your choice. Check the post and try again."
            rule.onNodeWithText(failure).assertDoesNotExist()
            rule.onNodeWithText("Could not open this post.").assertIsDisplayed()
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitFor(hasText(failure))
            rule.onNodeWithText("Could not open this post.").assertDoesNotExist()
            rule.target("Close").performClick()
            rule.onNodeWithText(failure).assertDoesNotExist()
            waitFor(hasText("Harbour notes"))
            assertSame(home, scenario.nav().topOwner)
            assertTrue(c.outbox.items.value.isEmpty())
        }
    }

    @Test fun searchKeepsItsQueryAcrossRecreationAndClosesOnBack() {
        val c = app.container
        val files = mapOf(
            "src/content/post/a.md" to "---\ntitle: Harbour notes\n---\n\nRain.\n",
            "src/content/post/b.md" to "---\ntitle: Ferry day\n---\n\nBoat.\n",
        )
        app.publisherFactory = { FakeSite(files, { true }, offer) }
        assertTrue(c.siteStore.save(Site(address, null, workedExample)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Ferry day"))
            rule.target("Search").performClick()
            rule.onNodeWithTag("home-query").performTextInput("harbour")
            rule.waitUntil(10_000) { rule.onAllNodes(hasText("Ferry day")).fetchSemanticsNodes().isEmpty() }

            scenario.recreate()
            waitFor(hasTestTag("home-query"))
            rule.onNodeWithText("Ferry day").assertDoesNotExist()
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitFor(hasText("Ferry day"))
            rule.onNodeWithTag("home-query").assertDoesNotExist()
        }
    }

    @Test fun reopeningSearchAfterBackAndImmediateRecreationStartsEmpty() {
        val files = mapOf("src/content/post/a.md" to "---\ntitle: Ferry day\n---\n\nBoat.\n")
        app.publisherFactory = { FakeSite(files, { true }, offer) }
        assertTrue(app.container.siteStore.save(Site(address, null, workedExample)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Ferry day"))
            rule.target("Search").performClick()
            val field = rule.onNodeWithTag("home-query")
            field.assertExists()
            lateinit var previous: MainActivity
            scenario.onActivity { activity ->
                previous = activity
                val input = checkNotNull(activity.window.decorView.findFocus()?.onCreateInputConnection(EditorInfo()))
                assertTrue(input.commitText("x", 1))
                activity.onBackPressedDispatcher.onBackPressed()
                activity.recreate()
            }
            waitFor(hasText("Ferry day"))
            scenario.onActivity { assertNotSame(previous, it) }
            field.assertDoesNotExist()
            rule.target("Search").performClick()
            assertEquals("", field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            rule.onNodeWithText("Ferry day").assertExists()
        }
    }

    @Test fun typingAfterRecreationContinuesTheRestoredQuery() {
        val c = app.container
        val files = mapOf(
            "src/content/post/a.md" to "---\ntitle: Harbour notes\n---\n\nRain.\n",
            "src/content/post/b.md" to "---\ntitle: Harbour ferry\n---\n\nBoat.\n",
        )
        app.publisherFactory = { FakeSite(files, { true }, offer) }
        assertTrue(c.siteStore.save(Site(address, null, workedExample)))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Harbour ferry"))
            rule.target("Search").performClick()
            rule.onNodeWithTag("home-query").performTextInput("harbour ")
            lateinit var oldActivity: MainActivity
            scenario.onActivity { activity ->
                oldActivity = activity
                // Robolectric reports no Activity.currentFocus here; the focused view is found from the decor view.
                val input = checkNotNull(activity.window.decorView.findFocus()?.onCreateInputConnection(EditorInfo()))
                assertTrue(input.commitText("f", 1))
                activity.recreate()
            }
            waitFor(hasTestTag("home-query"))
            scenario.onActivity { assertNotSame(oldActivity, it) }
            val field = rule.onNodeWithTag("home-query")
            field.performTextInput("e")
            assertEquals("harbour fe", field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            assertEquals(TextRange(10), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            rule.waitUntil(10_000) { rule.onAllNodes(hasText("Harbour notes")).fetchSemanticsNodes().isEmpty() }
            rule.onNodeWithText("Harbour ferry").assertExists()
        }
    }

    // The state after the main thread has run what was posted to it (a projection publishes there).
    private fun settled(model: HomeViewModel): HomeState {
        rule.waitForIdle()
        return model.state.value
    }

    // A store change on disk that nothing announces reaches Home's rows only by a new projection: resume makes one.
    @Test fun resumingTheRouteReprojects() {
        val c = app.container
        val files = mapOf("src/content/post/a.md" to "---\ntitle: Harbour notes\n---\n\nRain.\n")
        app.publisherFactory = { FakeSite(files, { true }, offer) }
        assertTrue(c.siteStore.save(Site(address, null, workedExample)))
        val draft = PostDraft("Rain over the old bridge.\n", "src/content/post", language = "en")
        val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
        val id = c.outbox.saveDraft(null, draft)!!
        val queued = c.outbox.queue(id, draft, PostFile.prepare(workedExample, draft, time), time, Destination(address, "main"),
            emptyList())
        assertTrue(queued is QueueResult.Queued)
        ShadowSystemClock.advanceBy(Outbox.UNDO_WINDOW)
        val run = c.outbox.beginRun()!!
        assertEquals(listOf(id), c.outbox.claim(run, 20, Long.MAX_VALUE).map { it.id })
        assertTrue(c.outbox.attention(run, id, Attention.KeyChanged(offer.host, offer.port), clearMark = false))
        c.outbox.endRun(run)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(hasText("Harbour notes"))
            lateinit var model: HomeViewModel
            scenario.onActivity {
                model = ViewModelProvider(ViewModelProvider(it)[NavHolder::class.java].nav!!.topOwner)[HomeViewModel::class.java]
            }
            rule.waitUntil(10_000) {
                val state = settled(model)
                !state.refreshing && state.outbox.singleOrNull()?.action == RowAction.Retry
            }
            scenario.moveToState(Lifecycle.State.STARTED) // paused
            // Projections run one at a time, in order: once the online round trip shows, any asked for before it are done.
            // The paused activity has no active Compose frame. Wait for the model's updates directly.
            fun pausedState(): HomeState {
                org.robolectric.Shadows.shadowOf(app.mainLooper).idle()
                return model.state.value
            }
            fun setOnline(online: Boolean) {
                app.online.value = online
                rule.waitUntil(10_000) { pausedState().online == online }
            }
            setOnline(false)
            setOnline(true)
            // Another store on the same files sees the key change: Home's store announces nothing.
            HostKeyStore(File(c.siteDir, "host-keys.json")).apply {
                trustForTest(offer)
                accept(offer.copy(fingerprint = "SHA256:" + "B".repeat(43)))
            }
            assertEquals(RowAction.Retry, pausedState().outbox.singleOrNull()?.action)
            scenario.moveToState(Lifecycle.State.RESUMED)
            rule.waitUntil(10_000) { settled(model).outbox.singleOrNull()?.action == RowAction.Settings }
        }
    }

    // What the card's taps, menu entries and actions do (Task 11b3). The items are made through the container's outbox,
    // the store the screen's calls reach, and every answer is waited for through the app's real io.

    private val c get() = app.container
    private val queuedAt = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private fun items() = c.outboxActions.items.value
    private fun state(id: String) = items().singleOrNull { it.id == id }?.state
    private fun post(text: String) = PostDraft("$text\n", "src/content/post", language = "en")

    /** Queued, its Undo period over. Make stopped items first: stopping one claims every claimable item. */
    private fun queued(text: String): String {
        val draft = post(text)
        val id = c.outbox.saveDraft(null, draft)!!
        val queued = c.outbox.queue(id, draft, PostFile.prepare(workedExample, draft, queuedAt), queuedAt,
            Destination(address, "main"), emptyList())
        assertTrue(queued is QueueResult.Queued)
        ShadowSystemClock.advanceBy(Outbox.UNDO_WINDOW)
        return id
    }

    /** Queued, then stopped by a run with [reason]. */
    private fun stopped(text: String, reason: Attention): String {
        val id = queued(text)
        val run = c.outbox.beginRun()!!
        assertEquals(listOf(id), c.outbox.claim(run, 20, Long.MAX_VALUE).map { it.id })
        assertTrue(c.outbox.attention(run, id, reason, clearMark = false))
        c.outbox.endRun(run)
        return id
    }

    private fun openPhone() {
        waitFor(hasTestTag("nav-phone"))
        rule.onNodeWithTag("nav-phone").performClick()
        waitFor(hasText("On this phone"))
    }

    private fun launchHome(): ActivityScenario<MainActivity> {
        assertTrue(c.siteStore.save(Site(address, null, workedExample)))
        return ActivityScenario.launch(MainActivity::class.java)
    }

    /** Home's model, read while Home is the top entry. */
    private fun ActivityScenario<MainActivity>.homeModel(): HomeViewModel {
        lateinit var model: HomeViewModel
        onActivity { model = ViewModelProvider(ViewModelProvider(it)[NavHolder::class.java].nav!!.topOwner)[HomeViewModel::class.java] }
        return model
    }

    private fun row(text: String) = hasText(text) and hasClickAction()
    private fun inRow(text: String, control: SemanticsMatcher) = control and hasClickAction() and hasAnyAncestor(hasText(text))

    private fun awaitComposer() {
        waitFor(hasTestTag("route-Composer"))
        waitFor(hasTestTag("composer-text") and hasSetTextAction())
    }

    private fun composerText() = rule.onNodeWithTag("composer-text").fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    /**
     * Every call the card started has answered, and the main thread has run what followed: an answer reaches the model
     * on the main thread, which runs what was posted to it only while the rule idles it.
     */
    private fun settle(model: HomeViewModel) = rule.waitUntil(10_000) { settled(model).working.isEmpty() }

    /**
     * How often the stack changed while [body] ran: the navigation revision advances with every push and every pop, so
     * a composer that opened and closed again by itself counts twice, and a rotation not at all.
     */
    private fun ActivityScenario<MainActivity>.stackChanges(body: () -> Unit): Long {
        val nav = nav()
        val before = nav.revision
        body()
        return nav.revision - before
    }

    /**
     * Holds the outbox's lock on another thread: the store's calls wait for it, as they would behind a slow disk. A wait
     * that times out, and anything that fails on the holding thread, fails the test.
     */
    private inner class Held {
        private val taken = CountDownLatch(1)
        private val go = CountDownLatch(1)
        @Volatile private var change: () -> Unit = {}
        private val failure = AtomicReference<Throwable?>()
        private val holder = thread {
            try {
                synchronized(c.outbox) {
                    taken.countDown()
                    check(go.await(30, TimeUnit.SECONDS)) { "the lock was never released" }
                    change()
                }
            } catch (t: Throwable) {
                failure.set(t)
            }
        }

        init {
            assertTrue("the lock was not taken", taken.await(10, TimeUnit.SECONDS))
        }

        /** Runs [under] while still holding the lock, then lets the waiting calls in. */
        fun release(under: () -> Unit = {}) {
            change = under
            go.countDown()
            holder.join(10_000)
            assertFalse("the holding thread did not finish", holder.isAlive)
            failure.get()?.let { throw AssertionError("the holding thread failed", it) }
        }
    }

    @Test @Config(qualifiers = PHONE) fun editOpensTheSameId() {
        val id = stopped("Fog on the pass this morning.", Attention.OtherDestination)
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass this morning."))
            // The action Edit of a post that was queued for another site.
            rule.target("Edit").performScrollTo().performClick()
            awaitComposer()
            assertEquals(listOf(Route.Home, Route.Composer(id)), scenario.nav().routes)
            assertEquals(listOf(id), items().map { it.id })
            assertEquals(OutboxState.Unfinished, state(id))
            assertEquals("Fog on the pass this morning.\n", composerText())
        }
    }

    @Test @Config(qualifiers = PHONE) fun tapOnAnUnfinishedRowOpensIt() {
        val id = c.outbox.saveDraft(null, post("Notes from the ferry."))!!
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Notes from the ferry."))
            rule.onNode(row("Notes from the ferry.")).performScrollTo().performClick()
            awaitComposer()
            assertEquals(listOf(Route.Home, Route.Composer(id)), scenario.nav().routes)
            assertEquals(listOf(id), items().map { it.id })
            assertEquals("Notes from the ferry.\n", composerText())
        }
    }

    @Test @Config(qualifiers = PHONE) fun editRefusedOpensNothing() {
        val claimed = queued("Fog on the pass this morning.")
        val attempted = queued("Rain over the old bridge.")
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass this morning."))
            waitFor(row("Rain over the old bridge."))
            val home = scenario.homeModel()
            // A run claims the item while Edit waits for the store, which answers Claimed.
            var run: Run? = null
            val claimedChanges = scenario.stackChanges {
            Held().apply {
                rule.onNode(inRow("Fog on the pass this morning.", hasContentDescription("More options"))).performScrollTo().performClick()
                rule.target("Edit").performClick()
                // The menu's Edit asked the store: the row works until the answer.
                assertEquals(setOf(claimed), home.state.value.working)
                release { run = c.outbox.beginRun()!!.also { assertEquals(listOf(claimed), c.outbox.claim(it, 1, Long.MAX_VALUE).map { it.id }) } }
            }
            settle(home)
            }
            assertEquals("no composer opened for a claimed item", 0L, claimedChanges)
            assertEquals(listOf(Route.Home), scenario.nav().routes)
            assertEquals(OutboxState.Sending, state(claimed))
            // The row shows the item in flight: no tap and no menu.
            rule.onNode(hasText("Fog on the pass this morning.")).assert(hasNoClickAction())
            rule.onAllNodes(inRow("Fog on the pass this morning.", hasContentDescription("More options"))).assertCountEquals(0)
            c.outbox.endRun(run!!)
            // An attempt mark is stored while Edit waits: the store answers Attempted.
            val attemptedChanges = scenario.stackChanges {
            Held().apply {
                rule.onNode(row("Rain over the old bridge.")).performScrollTo().performClick()
                assertEquals(setOf(attempted), home.state.value.working)
                release {
                    val marking = c.outbox.beginRun()!!
                    val claim = c.outbox.claim(marking, 20, Long.MAX_VALUE).single { it.id == attempted }
                    assertNotNull(c.outbox.markAttempt(marking, attempted, Attempt("7".repeat(40), claim.path, claim.blob)))
                    c.outbox.endRun(marking)
                }
            }
            settle(home)
            }
            assertEquals("no composer opened for an attempted item", 0L, attemptedChanges)
            assertEquals(listOf(Route.Home), scenario.nav().routes)
            assertTrue(items().all { it.queued != null })
            waitFor(hasText("This post may already be on the site it was queued for. Look there first, then discard it here."))
            rule.onNode(hasText("Rain over the old bridge.")).assert(hasNoClickAction())
        }
    }

    /**
     * One composer per request: a second tap on a working row, and a tap on another row whose answer comes second, never
     * open a second composer. The stack changes exactly once from before the first tap.
     */
    @Test @Config(qualifiers = PHONE) fun aSecondTapOpensOneComposer() {
        val first = queued("Fog on the pass this morning.")
        val second = queued("Rain over the old bridge.")
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass this morning."))
            waitFor(row("Rain over the old bridge."))
            val home = scenario.homeModel()
            val held = Held()
            val changes = scenario.stackChanges {
                rule.onNode(row("Fog on the pass this morning.")).performScrollTo().performClick()
                rule.onNode(row("Fog on the pass this morning.")).performScrollTo().performClick()
                assertEquals(setOf(first), home.state.value.working)
                rule.onNode(row("Rain over the old bridge.")).performScrollTo().performClick()
                assertEquals(setOf(first, second), home.state.value.working)
                held.release()
                awaitComposer()
                settle(home)
            }
            assertEquals("one push, nothing else", 1L, changes)
            val routes = scenario.nav().routes
            assertEquals(Route.Home, routes.first())
            val opened = checkNotNull((routes.last() as Route.Composer).id)
            assertTrue(opened == first || opened == second)
            assertEquals(OutboxState.Unfinished, state(opened))
            assertEquals(2, items().size)
        }
    }

    /**
     * A request made before a rotation opens its composer once, when its answer arrives after the rotation: one tap
     * only, and the stack changes exactly once from before it.
     */
    @Test @Config(qualifiers = PHONE) fun aRotatedRequestOpensOneComposer() {
        val id = queued("Fog on the pass this morning.")
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass this morning."))
            val home = scenario.homeModel()
            val held = Held()
            val changes = scenario.stackChanges {
                rule.onNode(row("Fog on the pass this morning.")).performScrollTo().performClick()
                assertEquals(setOf(id), home.state.value.working)
                scenario.recreate()
                waitFor(hasText("Fog on the pass this morning."))
                assertTrue("the request outlived the rotation", home.isWorking(id))
                held.release()
                awaitComposer()
                settle(home)
            }
            assertEquals("one push, nothing else", 1L, changes)
            assertEquals(listOf(Route.Home, Route.Composer(id)), scenario.nav().routes)
            assertEquals("Fog on the pass this morning.\n", composerText())
        }
    }

    /** The menu's Edit opens the item, as the row's tap does. */
    @Test @Config(qualifiers = PHONE) fun menuEditOpensTheItem() {
        val id = queued("Fog on the pass this morning.")
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass this morning."))
            rule.onNode(inRow("Fog on the pass this morning.", hasContentDescription("More options"))).performScrollTo().performClick()
            rule.target("Edit").performClick()
            awaitComposer()
            assertEquals(listOf(Route.Home, Route.Composer(id)), scenario.nav().routes)
            assertEquals(OutboxState.Unfinished, state(id))
            assertEquals("Fog on the pass this morning.\n", composerText())
        }
    }

    /** A late answer opens nothing while Settings is on top. */
    @Test @Config(qualifiers = PHONE) fun aLateAnswerInSettingsOpensNothing() {
        val id = queued("Fog on the pass this morning.")
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass this morning."))
            val home = scenario.homeModel()
            val held = Held()
            val changes = scenario.stackChanges {
                rule.onNode(row("Fog on the pass this morning.")).performScrollTo().performClick()
                assertEquals(setOf(id), home.state.value.working)
                rule.onNodeWithTag("nav-settings").performClick()
                waitFor(hasTestTag("route-Settings"))
                held.release()
                settle(home)
            }
            assertEquals("the push of Settings only", 1L, changes)
            assertEquals(listOf(Route.Home, Route.Settings), scenario.nav().routes)
            assertEquals(OutboxState.Unfinished, state(id))
        }
    }

    /** A request belongs to the navigation it was made in: back on Home after Settings, its late answer opens nothing. */
    @Test @Config(qualifiers = PHONE) fun aLateAnswerAfterReturningToHomeOpensNothing() {
        val id = queued("Fog on the pass this morning.")
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass this morning."))
            val home = scenario.homeModel()
            val held = Held()
            val changes = scenario.stackChanges {
                rule.onNode(row("Fog on the pass this morning.")).performScrollTo().performClick()
                assertEquals(setOf(id), home.state.value.working)
                rule.onNodeWithTag("nav-settings").performClick()
                waitFor(hasTestTag("route-Settings"))
                pressBack()
                waitFor(hasTestTag("route-Home"))
                held.release()
                settle(home)
            }
            assertEquals("the push and pop of Settings only", 2L, changes)
            assertEquals(listOf(Route.Home), scenario.nav().routes)
            // The store opened the item; the row shows it, and a new tap opens it.
            assertEquals(OutboxState.Unfinished, state(id))
        }
    }

    /** A late answer that arrives after a composer was opened and closed again opens nothing. */
    @Test @Config(qualifiers = PHONE) fun aLateAnswerAfterAComposerWasClosedOpensNothing() {
        val id = queued("Fog on the pass this morning.")
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass this morning."))
            val home = scenario.homeModel()
            val held = Held()
            val changes = scenario.stackChanges {
                rule.onNode(row("Fog on the pass this morning.")).performScrollTo().performClick()
                assertEquals(setOf(id), home.state.value.working)
                rule.target("New post").performClick()
                awaitComposer()
                rule.target("Close").performClick()
                waitFor(hasTestTag("route-Home"))
                held.release()
                settle(home)
            }
            assertEquals("the push and pop of the new post's composer only", 2L, changes)
            assertEquals(listOf(Route.Home), scenario.nav().routes)
            assertEquals(OutboxState.Unfinished, state(id))
        }
    }

    /**
     * Fix and Settings on a working row do nothing: two inputs on one row without an idle frame between them, the tap
     * that starts Edit and then the action, navigate nowhere.
     */
    @Test @Config(qualifiers = PHONE) fun fixAndSettingsOnAWorkingRowDoNothing() {
        c.hostKeys.trustForTest(offer)
        assertFalse(c.hostKeys.accept(offer.copy(fingerprint = "SHA256:" + "B".repeat(43))))
        stopped("Fog on the pass.", Attention.KeyNotOnServer)
        stopped("Rain over the old bridge.", Attention.KeyChanged(offer.host, offer.port))
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass."))
            waitFor(row("Rain over the old bridge."))
            val home = scenario.homeModel()
            val held = Held()
            val settings = hasText("Settings") and !hasContentDescription("Settings")
            for ((text, action) in listOf("Fog on the pass." to hasText("Fix"), "Rain over the old bridge." to settings)) {
                val tap = rule.onNode(row(text)).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                val press = rule.onNode(inRow(text, action)).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                rule.runOnUiThread {
                    tap()
                    press()
                }
                rule.waitForIdle()
                assertEquals("$text: the action went nowhere", listOf(Route.Home), scenario.nav().routes)
            }
            assertEquals(2, home.state.value.working.size)
            held.release()
            settle(home)
        }
    }

    /**
     * The author's writes keep the order the user made them in: an older write waiting in the application's settings
     * queue does not land over the newer one made on Home.
     */
    @Test @Config(qualifiers = PHONE) fun authorWritesKeepTheUsersOrder() {
        stopped("Fog on the pass.", Attention.NoAuthor)
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass."))
            val home = scenario.homeModel()
            val slow = CountDownLatch(1)
            try {
                c.settingsStorage.submit { slow.await(30, TimeUnit.SECONDS) }
                val older = c.settingsStorage.submit { c.siteStore.update { it.copy(author = Identity("Older Name", "older@example.invalid")) } }
                rule.target("Fix").performScrollTo().performClick()
                rule.onNodeWithTag("author-name").performTextInput("Ola")
                rule.onNodeWithTag("author-email").performTextInput("ola@example.invalid")
                rule.onNode(hasText("Save") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
                rule.waitForIdle()
                // The newer write waits behind the older one.
                assertNull(c.siteStore.load()!!.author)
                slow.countDown()
                rule.waitUntil(10_000) { older.isCompleted }
                assertTrue(runBlocking { older.await() })
                rule.waitUntil(10_000) { settled(home).author == null }
                settle(home)
                assertEquals(Identity("Ola", "ola@example.invalid"), c.siteStore.load()!!.author)
                assertEquals(listOf(Route.Home), scenario.nav().routes)
            } finally {
                slow.countDown()
            }
        }
    }

    @Test @Config(qualifiers = PHONE) fun retryRetriesEveryEqualReason() {
        val same = listOf("Fog on the pass.", "Rain over the old bridge.", "Wind on the pier.").map {
            stopped(it, Attention.PushRefused("hook declined"))
        }
        val other = stopped("Snow at the harbour.", Attention.PushRefused("branch is protected"))
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Snow at the harbour."))
            waitFor(row("Fog on the pass."))
            val home = scenario.homeModel()
            // One Retry per cause, on the newest row of each.
            rule.onAllNodes(hasText("Retry") and hasClickAction()).assertCountEquals(2)
            rule.onNode(inRow("Wind on the pier.", hasText("Retry"))).performScrollTo().performClick()
            settle(home)
            for (id in same) assertTrue("$id", state(id) is OutboxState.Waiting)
            assertEquals(OutboxState.NeedsAttention(Attention.PushRefused("branch is protected")), state(other))
            // Three retries: for each a confirmed run and one more after the write.
            assertEquals(6, app.scheduler.calls.count { it == "afterSend PT0S" })
            assertEquals(listOf(Route.Home), scenario.nav().routes)
        }
    }

    @Test @Config(qualifiers = PHONE) fun sendAgainSendsThatItem() {
        val unsure = stopped("Fog on the pass.", Attention.Uncertain("src/content/post/fog.md"))
        val other = stopped("Rain over the old bridge.", Attention.Uncertain("src/content/post/rain.md"))
        launchHome().use { scenario ->
            openPhone()
            waitFor(hasText("Fog on the pass."))
            waitFor(hasText("Rain over the old bridge."))
            val home = scenario.homeModel()
            rule.onNode(inRow("Fog on the pass.", hasText("Send again"))).performScrollTo().performClick()
            settle(home)
            assertTrue(state(unsure) is OutboxState.Waiting)
            assertEquals(OutboxState.NeedsAttention(Attention.Uncertain("src/content/post/rain.md")), state(other))
            assertEquals(listOf(Route.Home), scenario.nav().routes)
        }
    }

    @Test @Config(qualifiers = PHONE) fun discardAsksAndRechecks() {
        val kept = queued("Rain over the old bridge.")
        val gone = c.outbox.saveDraft(null, post("Notes from the ferry."))!!
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Rain over the old bridge."))
            waitFor(row("Notes from the ferry."))
            val home = scenario.homeModel()
            val confirm = hasText("Discard") and hasClickAction() and hasAnyAncestor(isDialog())
            // Confirmed: the item is gone.
            rule.onNode(inRow("Notes from the ferry.", hasContentDescription("More options"))).performScrollTo().performClick()
            rule.target("Discard").performClick()
            rule.onNode(confirm).performClick()
            settle(home)
            assertNull(state(gone))
            rule.waitUntil(10_000) { rule.onAllNodes(hasText("Notes from the ferry.")).fetchSemanticsNodes().isEmpty() }
            // A run claims the item between the confirmation and the call: the store refuses, and nothing changes.
            rule.onNode(inRow("Rain over the old bridge.", hasContentDescription("More options"))).performScrollTo().performClick()
            rule.target("Discard").performClick()
            var run: Run? = null
            Held().apply {
                rule.onNode(confirm).performClick()
                release { run = c.outbox.beginRun()!!.also { assertEquals(listOf(kept), c.outbox.claim(it, 20, Long.MAX_VALUE).map { it.id }) } }
            }
            settle(home)
            assertEquals(OutboxState.Sending, state(kept))
            c.outbox.endRun(run!!)
            rule.waitUntil(10_000) { state(kept) is OutboxState.Waiting }
            waitFor(row("Rain over the old bridge."))
            assertEquals(listOf(Route.Home), scenario.nav().routes)
        }
    }

    @Test @Config(qualifiers = PHONE) fun uncertainDiscardSaysPhoneCopy() {
        val unsure = stopped("Fog on the pass.", Attention.Uncertain("src/content/post/fog.md"))
        launchHome().use { scenario ->
            openPhone()
            waitFor(hasText("Fog on the pass."))
            val home = scenario.homeModel()
            rule.target("More options").performScrollTo().performClick()
            rule.onAllNodes(hasText("Edit") and hasClickAction()).assertCountEquals(0)
            rule.target("Discard").performClick()
            rule.onNode(hasText("This removes the copy on this phone. If the post reached your site, it stays there.")
                and hasAnyAncestor(isDialog())).assertExists()
            rule.onNode(hasText("Discard") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
            settle(home)
            assertNull(state(unsure))
            assertEquals(listOf(Route.Home), scenario.nav().routes)
        }
    }

    @Test @Config(qualifiers = PHONE) fun fixOpensRepair() {
        val other = stopped("Fog on the pass.", Attention.KeyNotOnServer)
        c.credentials.ensureSshKey().privateKey.fill(0)
        savedSite()
        val original = checkNotNull(c.siteStore.load())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass."))
            rule.target("Fix").performScrollTo().performClick()
            waitFor(hasTestTag("route-Repair"))
            assertEquals(listOf(Route.Home, Route.Repair), scenario.nav().routes)
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitFor(hasTestTag("route-Home"))
            val held = stopped("Wind on the pier.", Attention.NoFilter)
            val refused = AtomicBoolean(true)
            val attempts = AtomicInteger()
            val resume = CountDownLatch(1)
            val used = AtomicReference<ByteArray>()
            app.setupFactory = { cc -> SiteSetup(cc.siteStore, cc.hostKeys) { _, remote, _ ->
                used.set((remote.auth as Auth.SshKey).privateKey)
                object : Publisher by FakeSite(emptyMap(), { true }, offer) {
                    override fun check(transfer: GitTransfer): CheckResult {
                        if (refused.get()) throw GitError.AuthRefused(null)
                        return CheckResult("main", listOf("main"), true, false)
                    }
                    override fun sync(
                        transfer: GitTransfer, expectedBranch: String, allowFullTip: Boolean, progress: (SyncProgress) -> Unit,
                    ): SyncResult {
                        check(allowFullTip && expectedBranch == "main")
                        progress(SyncProgress(256))
                        if (attempts.incrementAndGet() == 1) check(resume.await(10, TimeUnit.SECONDS))
                        return SyncResult("t", false)
                    }
                }
            } }
            val fix = inRow("Wind on the pier.", hasText("Fix"))
            waitFor(fix)
            rule.onNode(fix).performScrollTo().performClick()
            waitFor(hasTestTag("route-Download"))
            waitFor(hasText("The server does not know this key yet. Add it there, then connect again."))
            rule.target("Sign-in").performScrollTo().performClick()
            waitFor(hasTestTag("route-Repair"))
            assertEquals(listOf(Route.Home, Route.Repair), scenario.nav().routes)
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitFor(fix)
            assertEquals(original, c.siteStore.load())
            assertEquals(OutboxState.NeedsAttention(Attention.NoFilter), state(held))
            refused.set(false)
            rule.onNode(fix).performScrollTo().performClick()
            waitFor(hasText("Download all files?"))
            try {
                rule.target("Continue").performClick()
                waitFor(hasText("256 bytes received"))
                rule.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
            } finally {
                resume.countDown()
            }
            waitFor(hasText("Connect"))
            rule.waitUntil(10_000) { used.get().all { it == 0.toByte() } }
            assertEquals(original, c.siteStore.load())
            assertEquals(OutboxState.NeedsAttention(Attention.NoFilter), state(held))
            rule.target("Connect").performClick()
            waitFor(hasText("Download all files?"))
            rule.target("Continue").performClick()
            waitFor(hasTestTag("route-Home"))
            app.awaitProcessWork()
            assertTrue(state(held) is OutboxState.Waiting)
            assertEquals(OutboxState.NeedsAttention(Attention.KeyNotOnServer), state(other))
            assertTrue(used.get().all { it == 0.toByte() })
            val saved = checkNotNull(c.siteStore.load())
            assertTrue(original.generation != saved.generation)
            assertEquals(original.copy(generation = saved.generation), saved)
        }
    }

    @Test @Config(qualifiers = PHONE) fun settingsActionOpensSettings() {
        c.hostKeys.trustForTest(offer)
        assertFalse(c.hostKeys.accept(offer.copy(fingerprint = "SHA256:" + "B".repeat(43))))
        stopped("Fog on the pass.", Attention.KeyChanged(offer.host, offer.port))
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass."))
            val action = hasText("Settings") and hasClickAction() and !hasContentDescription("Settings")
            waitFor(action)
            rule.onNode(action).performScrollTo().performClick()
            waitFor(hasTestTag("route-Settings"))
            assertEquals(listOf(Route.Home, Route.Settings), scenario.nav().routes)
        }
    }

    @Test @Config(qualifiers = PHONE) fun photoSignInKeepsTheQuestionThroughRotationAndBackClearsTheFields() {
        val site = Site(address, null, workedExample, resolvedBranch = "main")
        assertTrue(c.siteStore.create(site))
        val host = "https://photos.example.org"
        val target = LfsTarget(address, "$host/album", host)
        c.siteStore.approvedPhotos(site, target, null)
        val request = c.siteStore.photoRequest(site, target)!!
        assertTrue(c.siteStore.allowPhotos(request, null) { it() })
        val reason = Attention.PhotoUpload(LfsProblem.Access, request)
        val id = stopped("Fog on the pass.", reason)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass."))
            val home = scenario.homeModel()
            rule.target("Sign in").performScrollTo().performClick()
            rule.assertNamedDialog("Sign in for photos")
            rule.onNodeWithTag("sign-in-user").performTextInput("writer")
            rule.onNodeWithTag("sign-in-secret").performTextInput("photo")
            val fields = home.photoPrompt.value!!.fields!!
            scenario.recreate()
            waitFor(hasTestTag("sign-in-secret"))
            assertTrue(fields.complete)
            pressBack()
            rule.waitUntil(10_000) { home.photoPrompt.value == null }
            assertTrue(fields.user.text.isEmpty() && fields.password.text.isEmpty())
            assertEquals(OutboxState.NeedsAttention(reason), state(id))
            assertNull(c.siteStore.photoLogin(site, target))
            rule.target("Sign in").performScrollTo().performClick()
            rule.onNodeWithTag("sign-in-user").performTextInput("writer")
            rule.onNodeWithTag("sign-in-secret").performTextInput("photo")
            rule.target("Save and retry").performScrollTo().performClick()
            rule.waitUntil(10_000) { state(id) is OutboxState.Waiting }
            settle(home)
            assertNull(home.photoPrompt.value)
            val login = c.siteStore.photoLogin(site, target)!!
            assertEquals("writer", login.user)
            assertTrue(login.secret.contentEquals("photo".toCharArray()))
            login.secret.fill('\u0000')
        }
    }

    /** The author on Home: the shared dialog; a failed save keeps it and its values; a saved author retries what it cures. */
    @Test @Config(qualifiers = PHONE) fun authorOnHomeSavesAndRetriesCured() {
        val noAuthor = listOf("Fog on the pass.", "Rain over the old bridge.").map { stopped(it, Attention.NoAuthor) }
        val failedToo = stopped("Wind on the pier.", Attention.Failed)
        val unsure = stopped("Snow at the harbour.", Attention.Uncertain("src/content/post/snow.md"))
        launchHome().use { scenario ->
            openPhone()
            waitFor(row("Fog on the pass."))
            val home = scenario.homeModel()
            // Author's action says Fix; only the newest row of the cause carries it.
            rule.target("Fix").performScrollTo().performClick()
            rule.assertNamedDialog("Author")
            rule.onNode(hasText("Every post is saved under a name. Set yours once.") and hasAnyAncestor(isDialog())).assertExists()
            rule.onNodeWithTag("author-name").performTextInput("Ola")
            rule.onNodeWithTag("author-email").performTextInput("ola@example.invalid")
            val save = hasText("Save") and hasClickAction() and hasAnyAncestor(isDialog())
            // The site record cannot be replaced: a directory stands where its new copy is written.
            val blocker = File(c.siteDir, "site.json.tmp/child")
            assertTrue(blocker.parentFile!!.mkdir())
            assertTrue(blocker.createNewFile())
            try {
                rule.onNode(save).performClick()
                waitFor(hasText("Could not save the author. Try again."))
                settle(home)
                rule.assertNamedDialog("Author")
                assertEquals("Ola", rule.onNodeWithTag("author-name").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
                assertEquals("ola@example.invalid", rule.onNodeWithTag("author-email").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
                assertNull(c.siteStore.load()!!.author)
                for (id in noAuthor) assertEquals(OutboxState.NeedsAttention(Attention.NoAuthor), state(id))
            } finally {
                assertTrue(blocker.delete())
                assertTrue(blocker.parentFile!!.delete())
            }
            rule.onNode(save).performClick()
            rule.waitUntil(10_000) { rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
            // The cure's end is the cured items waiting again; then the one it does not cure is still as it was.
            rule.waitUntil(10_000) { (noAuthor + failedToo).all { state(it) is OutboxState.Waiting } }
            settle(home)
            assertEquals(Identity("Ola", "ola@example.invalid"), c.siteStore.load()!!.author)
            assertEquals(OutboxState.NeedsAttention(Attention.Uncertain("src/content/post/snow.md")), state(unsure))
            assertEquals(listOf(Route.Home), scenario.nav().routes)
        }
    }

    // Undo after Send (Task 12b). The item is queued through the container's outbox inside its Undo period, as Send leaves
    // it. The outbox's clock is the shadowed system clock: only a test and the frames drawn move it, never real time, so
    // the period lasts as long as a test needs it.

    /** Queued now, inside its Undo period: Home offers Undo for it. */
    private fun justSent(text: String): String {
        val draft = post(text)
        val id = c.outbox.saveDraft(null, draft)!!
        val queued = c.outbox.queue(id, draft, PostFile.prepare(workedExample, draft, queuedAt), queuedAt,
            Destination(address, "main"), emptyList())
        assertTrue(queued is QueueResult.Queued)
        return id
    }

    private val undo = hasText("Undo") and hasClickAction()

    @Test @Config(qualifiers = PHONE) fun formattingPreferenceOpensOneEditorAndRotationKeepsItsModeAndSelection() {
        assertTrue(c.prefs.setStartFormatted(true))
        launchHome().use { scenario ->
            waitFor(hasContentDescription("New post"))
            rule.target("New post").performClick()
            awaitComposer()
            rule.target("Bold").assertIsDisplayed()
            assertTrue(items().isEmpty())
            val body = rule.onNodeWithTag("composer-text")
            body.performTextInput("At the pier.")
            val select = requireNotNull(body.fetchSemanticsNode().config[SemanticsActions.SetSelection].action)
            rule.runOnIdle { assertTrue(select(11, 7, true)) }
            assertEquals("before bold", TextRange(11, 7), body.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            rule.target("Bold").performClick()
            assertEquals("At the **pier**.", composerText())
            assertEquals("after bold", TextRange(13, 9), body.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            rule.onNodeWithTag("composer-format").performClick()
            rule.target("Bold").assertDoesNotExist()
            assertEquals("before rotation", TextRange(13, 9), body.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            scenario.recreate()
            awaitComposer()
            rule.target("Bold").assertDoesNotExist()
            assertEquals(TextRange(13, 9), body.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            rule.onNodeWithTag("composer-format").performClick()
            rule.target("Bold").performClick()
            assertEquals("At the pier.", composerText())

            // Let the draft finish saving before the activity and its main looper go away.
            rule.target("Close").performClick()
            waitFor(hasTestTag("route-Home"))
            openPhone()
            waitFor(row("At the pier."))
            assertEquals(OutboxState.Unfinished, items().single().state)
        }
    }

    @Test @Config(qualifiers = PHONE) fun formattingControlsDoNotMakeAnUnfinishedPost() {
        launchHome().use {
            waitFor(hasContentDescription("New post"))
            rule.target("New post").performClick()
            awaitComposer()
            rule.target("Bold").assertDoesNotExist()
            rule.onNodeWithTag("composer-format").performClick()
            rule.target("Quote").assertIsDisplayed()
            rule.target("Close").performClick()
            waitFor(hasTestTag("route-Home"))
            assertTrue(items().isEmpty())
        }
    }

    @Test @Config(qualifiers = PHONE) fun closingWhileSavingDoesNotPromiseToCancelTheSend() {
        val saving = CountDownLatch(1)
        val finish = CountDownLatch(1)
        assertTrue(c.siteStore.save(Site(address, "main", workedExample, Identity("Ola", "ola@example.org"))))
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasContentDescription("New post"))
            rule.target("New post").performClick()
            awaitComposer()
            rule.onNodeWithTag("composer-text").performTextInput("A quiet afternoon.")
            rule.onNodeWithTag("composer-time").performClick()
            rule.onNodeWithText("In an hour").performClick()
            waitFor(hasTestTag("composer-send") and isEnabled())
            app.scheduler.onAfterSend = {
                saving.countDown()
                finish.await(30, TimeUnit.SECONDS)
            }
            try {
                rule.onNodeWithTag("composer-send").performClick()
                rule.waitUntil(10_000) {
                    rule.waitForIdle()
                    saving.count == 0L
                }
                rule.target("Close").performClick()
                rule.onNodeWithText("Remove time and close?").assertDoesNotExist()
            } finally {
                finish.countDown()
            }
            waitFor(hasText("Scheduled for later"))
        }
    }

    @Test @Config(qualifiers = PHONE) fun restoringThePhotoRequestReopensTheDraftWithTheSameExpiredTime() {
        val draft = post("Ferries in the morning.")
        val id = c.outbox.saveDraft(null, draft)!!
        val due = OffsetDateTime.now().minusMinutes(1)
        launchHome().use { scenario ->
            waitFor(hasTestTag("route-Home"))
            scenario.onActivity { activity ->
                val models = ViewModelProvider(activity)
                // Keep only what a returning activity can recover, without its navigation stack or editor.
                models[NavHolder::class.java].nav = null
                val request = pl.rycerz.wpisnik.ui.composer.PickerRequest(id, camera = false, room = 1, chosenTime = due)
                models[pl.rycerz.wpisnik.ui.composer.PhotoRequestState::class.java].start(request, null)
            }
            scenario.recreate()
            awaitComposer()
            assertEquals(due, (scenario.nav().top as Route.Composer).restoredTime)
            assertEquals(draft.text, composerText())
            rule.onNodeWithText("Choose a time at least a minute from now.").assertIsDisplayed()
            rule.onNodeWithTag("composer-send").assertIsNotEnabled()
            assertEquals(OutboxState.Unfinished, state(id))
        }
    }

    @Test @Config(qualifiers = PHONE) fun closingWithAChosenTimeRequiresAChoiceBeforeSavingWithoutIt() {
        launchHome().use { scenario ->
            waitFor(hasText("New post") or hasContentDescription("New post"))
            rule.target("New post").performClick()
            awaitComposer()
            rule.onNodeWithTag("composer-text").performTextInput("A quiet afternoon.")
            rule.onNodeWithTag("composer-time").performClick()
            rule.onNodeWithText("In an hour").performClick()
            waitFor(hasContentDescription("Remove time") or hasText("Remove time"))
            rule.target("Close").performClick()
            rule.onNodeWithText("Remove time and close?").assertIsDisplayed()
            scenario.recreate()
            // The new activity composes its route after loading the app container.
            waitFor(row("Keep editing") and isEnabled())
            rule.assertNamedDialog("Remove time and close?")
            rule.target("Keep editing").assertIsDisplayed().performClick()
            rule.onNodeWithText("Send later").assertIsDisplayed()
            assertEquals("A quiet afternoon.", composerText())
            pressBack()
            waitFor(row("Remove time and close") and isEnabled())
            rule.target("Remove time and close").assertIsDisplayed().performClick()
            waitFor(hasTestTag("route-Home"))
            assertEquals(OutboxState.Unfinished, c.outbox.items.value.single().state)
        }
    }

    @Test @Config(qualifiers = PHONE) fun scheduledRowUsesTheNewZoneAfterClockAndZoneBroadcasts() {
        val original = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
            val draft = post("Ferries in the morning.")
            val due = OffsetDateTime.now().plusDays(2)
            val id = c.outbox.saveDraft(null, draft)!!
            assertTrue(c.outbox.queue(id, draft, PostFile.prepare(workedExample, draft, due), due,
                Destination(address, "main"), emptyList(), scheduled = true) is QueueResult.Queued)
            launchHome().use { scenario ->
                openPhone()
                waitFor(hasText("around", substring = true))
                val home = scenario.homeModel()
                fun change(zone: String, action: String) {
                    scenario.onActivity {
                        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(zone))
                        it.sendBroadcast(android.content.Intent(action))
                    }
                    rule.waitUntil(10_000) {
                        settled(home).outbox.singleOrNull()?.displayZone == java.time.ZoneId.of(zone)
                    }
                }
                change("America/Los_Angeles", android.content.Intent.ACTION_TIMEZONE_CHANGED)
                waitFor(hasText("Post date on the site will be", substring = true))
                change("Asia/Tokyo", android.content.Intent.ACTION_TIME_CHANGED)
            }
        } finally {
            java.util.TimeZone.setDefault(original)
        }
    }

    @Test @Config(qualifiers = PHONE) fun siteActionRefusedAccessDoesNotBlamePhotos() {
        val (id, changed) = stoppedEdit(keptPhoto = true)
        app.publisherFactory = {
            object : Publisher by FakeSite(emptyMap(), { true }, offer) {
                override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult =
                    throw GitError.AuthRefused(null)
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            openPhone()
            waitFor(hasText("Resolve"))
            rule.target("Resolve").performClick()
            rule.target("Keep as a new post").performClick()
            val issue = "Could not read the site. Check access and try again."
            waitFor(hasText(issue) or hasText("Could not make a new post"))
            rule.onNodeWithText(issue).assertIsDisplayed()
            assertEquals(OutboxState.NeedsAttention(changed), state(id))
        }
    }

    @Test @Config(qualifiers = PHONE) fun scheduleUndoReopensWithoutATime() = reopenScheduled(undoNow = true)

    @Test @Config(qualifiers = PHONE) fun scheduleEditReopensWithoutATime() = reopenScheduled(undoNow = false)

    private fun reopenScheduled(undoNow: Boolean) {
        val text = "Fog on the pass this morning."
        val draft = post(text)
        val due = OffsetDateTime.now().plusDays(1)
        val id = c.outbox.saveDraft(null, draft)!!
        assertTrue(c.outbox.queue(id, draft, PostFile.prepare(workedExample, draft, due), due,
            Destination(address, "main"), emptyList(), scheduled = true) is QueueResult.Queued)
        if (!undoNow) ShadowSystemClock.advanceBy(Outbox.UNDO_WINDOW)
        launchHome().use {
            openPhone()
            waitFor(hasText("around", substring = true))
            if (undoNow) {
                rule.onNodeWithText("Scheduled for later").assertIsDisplayed()
                rule.onNode(undo).performClick()
            } else {
                rule.onNode(row(text)).performClick()
                rule.onNodeWithText("Keep scheduled").performClick()
                assertEquals(due, items().single().queued?.dueAt)
                rule.onNode(inRow(text, hasContentDescription("More options"))).performClick()
                rule.onNodeWithText("Edit").performClick()
                rule.onNodeWithText("Edit scheduled post?").assertIsDisplayed()
                rule.onNodeWithText("Remove time and edit").performClick()
            }
            awaitComposer()
            waitFor(hasText("Time removed. Choose a new time to send later."))
            assertEquals(OutboxState.Unfinished, state(id))
            assertNull(items().single().queued)
            assertEquals("$text\n", composerText())
            rule.onNodeWithText("Send").assertIsDisplayed()
        }
    }

    /**
     * Undo opens the same record in the composer, once: two taps before the screen draws again and a rotation while the
     * store is busy make one call and one composer. While the call runs the bar stays, its Undo busy and off.
     */
    @Test @Config(qualifiers = PHONE) fun undoReopensTheSameIdOnce() {
        val id = justSent("Fog on the pass this morning.")
        launchHome().use { scenario ->
            openPhone()
            waitFor(undo)
            val home = scenario.homeModel()
            assertEquals(id, settled(home).undo?.id)
            val changes = scenario.stackChanges {
                val held = Held()
                val click = checkNotNull(rule.onNode(undo).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
                rule.runOnUiThread {
                    click()
                    click()
                }
                rule.waitForIdle()
                assertEquals(setOf(id), home.state.value.working)
                rule.onNode(undo).assertIsNotEnabled()
                scenario.recreate()
                waitFor(hasText("Fog on the pass this morning."))
                rule.onNode(undo).assertIsNotEnabled().performClick()
                held.release()
                awaitComposer()
                settle(home)
            }
            assertEquals("one push, nothing else", 1L, changes)
            assertEquals(listOf(Route.Home, Route.Composer(id)), scenario.nav().routes)
            assertEquals(listOf(id), items().map { it.id })
            assertEquals(OutboxState.Unfinished, state(id))
            assertEquals("Fog on the pass this morning.\n", composerText())
        }
    }

    /**
     * An answer that arrives after Home was left, after the user left and came back, or after a newer post replaced the
     * offer, opens nothing.
     */
    @Test @Config(qualifiers = PHONE) fun staleUndoResultNavigatesNothing() {
        val first = justSent("Fog on the pass this morning.")
        launchHome().use { scenario ->
            waitFor(undo)
            val home = scenario.homeModel()
            val whileAway = scenario.stackChanges {
                Held().apply {
                    rule.onNode(undo).performClick()
                    rule.onNodeWithTag("nav-settings").performClick()
                    waitFor(hasTestTag("route-Settings"))
                    release()
                }
                settle(home)
            }
            assertEquals("only the user's own push to Settings", 1L, whileAway)
            assertEquals(listOf(Route.Home, Route.Settings), scenario.nav().routes)
            assertEquals(OutboxState.Unfinished, state(first))
            pressBack()
            openPhone()
            waitFor(row("Fog on the pass this morning."))
            rule.onAllNodes(undo).assertCountEquals(0)

            // Left and back on Home before the answer: the request belongs to the navigation it was made in.
            val again = justSent("Snow at the harbour.")
            rule.waitUntil(10_000) { settled(home).undo?.id == again }
            waitFor(undo)
            val afterReturn = scenario.stackChanges {
                Held().apply {
                    rule.onNode(undo).performClick()
                    rule.onNodeWithTag("nav-settings").performClick()
                    waitFor(hasTestTag("route-Settings"))
                    pressBack()
                    waitFor(hasTestTag("route-Home"))
                    release()
                }
                settle(home)
            }
            assertEquals("only the user's own push and pop", 2L, afterReturn)
            assertEquals(listOf(Route.Home), scenario.nav().routes)
            assertEquals(OutboxState.Unfinished, state(again))

            val second = justSent("Rain over the old bridge.")
            rule.waitUntil(10_000) { settled(home).undo?.id == second }
            waitFor(undo)
            // The next post is queued a second later, while Undo for this one waits for the store.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            var third: String? = null
            val replaced = scenario.stackChanges {
                Held().apply {
                    rule.onNode(undo).performClick()
                    release { third = justSent("Wind on the pier.") }
                }
                settle(home)
            }
            assertEquals("no push", 0L, replaced)
            assertEquals(listOf(Route.Home), scenario.nav().routes)
            assertEquals(OutboxState.Unfinished, state(second))
            rule.waitUntil(10_000) { settled(home).undo?.id == checkNotNull(third) }
        }
    }


    /**
     * X3: the store refuses an Undo (it cannot write) inside the window; the offer stands, and a second tap, once the store
     * can write again, opens the same record. The deadline does not move in between.
     */
    @Test @Config(qualifiers = PHONE) fun aRefusedUndoCanBeTappedAgain() {
        assumeFalse(System.getProperty("user.name") == "root")
        val id = justSent("Fog on the pass this morning.")
        launchHome().use { scenario ->
            waitFor(undo)
            val home = scenario.homeModel()
            val offer = checkNotNull(settled(home).undo)
            val folder = File(c.siteDir, "outbox")
            assertTrue(folder.setWritable(false))
            try {
                rule.onNode(undo).performClick()
                settle(home)
            } finally {
                folder.setWritable(true)
            }
            assertTrue(state(id) is OutboxState.Waiting)
            assertEquals(listOf(Route.Home), scenario.nav().routes)
            assertEquals(offer, settled(home).undo)
            val changes = scenario.stackChanges {
                rule.onNode(undo).performClick()
                awaitComposer()
                settle(home)
            }
            assertEquals("one push, nothing else", 1L, changes)
            assertTrue("the second tap came inside the same window", offer.until - c.outbox.elapsed() > 0)
            assertEquals(listOf(Route.Home, Route.Composer(id)), scenario.nav().routes)
            assertEquals(OutboxState.Unfinished, state(id))
            assertEquals("Fog on the pass this morning.\n", composerText())
        }
    }

    /** The period ends while Undo waits for the store: the store answers null, nothing opens and the offer goes. */
    @Test @Config(qualifiers = PHONE) fun undoAfterTheWindowOpensNothing() {
        val id = justSent("Fog on the pass this morning.")
        launchHome().use { scenario ->
            waitFor(undo)
            val home = scenario.homeModel()
            val changes = scenario.stackChanges {
                Held().apply {
                    rule.onNode(undo).performClick()
                    ShadowSystemClock.advanceBy(Outbox.UNDO_WINDOW)
                    release()
                }
                settle(home)
            }
            assertEquals("no push", 0L, changes)
            assertEquals(listOf(Route.Home), scenario.nav().routes)
            assertTrue(state(id) is OutboxState.Waiting)
            rule.waitUntil(10_000) { settled(home).undo == null }
            rule.onAllNodes(undo).assertCountEquals(0)
            // The row has its tap now: Edit.
            openPhone()
            waitFor(row("Fog on the pass this morning."))
        }
    }
}

/** A phone's window, for the card's route tests: its rows stand clear of the new-post button. */
private const val PHONE = "w360dp-h760dp-xhdpi"
