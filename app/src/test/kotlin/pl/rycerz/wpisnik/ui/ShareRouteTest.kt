package pl.rycerz.wpisnik.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.wpisnik.MainActivity
import pl.rycerz.wpisnik.TestWpisnikApp
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.workedExample

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = TestWpisnikApp::class)
class ShareRouteTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val app = ApplicationProvider.getApplicationContext<TestWpisnikApp>()
    private val items get() = app.container.outbox.items.value

    private fun configure() {
        assertTrue(app.container.siteStore.save(Site("git@git.example.org:ola/blog.git", "main", workedExample)))
    }

    private fun share(text: String) = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_SEND)
        .setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun ActivityScenario<MainActivity>.receive(intent: Intent) {
        onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, intent) }
    }

    private fun awaitEditor(text: String) {
        rule.waitUntil(10_000) {
            val node = rule.onAllNodes(hasTestTag("composer-text") and hasSetTextAction()).fetchSemanticsNodes().singleOrNull()
            node?.config?.getOrNull(SemanticsProperties.EditableText)?.text == text
        }
    }

    private fun awaitText(text: String) = rule.waitUntil(10_000) {
        rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun coldShareAndRotationMakeExactlyOneDraftWithoutSending() {
        configure()
        ActivityScenario.launch<MainActivity>(share("Low tide")).use { scenario ->
            awaitEditor("Low tide")
            val id = items.single().id
            scenario.recreate()
            awaitEditor("Low tide")
            assertEquals(id, items.single().id)
            assertEquals(OutboxState.Unfinished, items.single().state)
            rule.target("Close").performClick()
            rule.waitUntil(10_000) { rule.onAllNodesWithTag("route-Home").fetchSemanticsNodes().isNotEmpty() }
            scenario.recreate()
            rule.waitUntil(10_000) { rule.onAllNodesWithTag("route-Home").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(id, items.single().id)
        }
    }

    @Test fun aShareFromHistoryIsNeverImportedAgain() {
        configure()
        val intent = share("Do not replay").addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        ActivityScenario.launch<MainActivity>(intent).use {
            rule.waitUntil(10_000) { rule.onAllNodesWithTag("route-Home").fetchSemanticsNodes().isNotEmpty() }
            app.awaitProcessWork()
            assertTrue(items.isEmpty())
        }
    }

    @Test fun incomingWorkSurvivesSetupAndUsesTheChosenFolderOnFirstOpen() {
        ActivityScenario.launch<MainActivity>(share("Before setup")).use { scenario ->
            rule.waitUntil(10_000) { items.size == 1 }
            assertTrue(items.single().draft.awaitingSetup)
            scenario.recreate()
            rule.waitUntil(10_000) { rule.onAllNodesWithTag("route-AddSite").fetchSemanticsNodes().isNotEmpty() }
            val id = items.single().id
            configure()
            scenario.onActivity { ViewModelProvider(it)[NavHolder::class.java].nav!!.replaceAll(Route.Home) }
            awaitEditor("Before setup")
            rule.waitUntil(10_000) { !items.single().draft.awaitingSetup }
            assertEquals(workedExample.defaultFolder, items.single().draft.folder)
            assertEquals(id, items.single().id)
        }
    }

    @Test fun onNewIntentLetsTheUserKeepWritingOrSwitchAfterSaving() {
        configure()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.receive(share("In progress"))
            awaitEditor("In progress")
            scenario.receive(share("Other text"))
            awaitText("Open shared post?")
            scenario.recreate()
            awaitText("Open shared post?")
            rule.target("Keep writing").performClick()
            awaitEditor("In progress")
            rule.onNodeWithTag("composer-text").performTextInput(" here")
            scenario.receive(share("Third"))
            awaitText("Open shared post?")
            rule.target("Open").performClick()
            awaitEditor("Third")
            assertEquals(setOf("In progress here", "Other text", "Third"), items.map { it.draft.text }.toSet())
            assertEquals(3, items.size)
            assertTrue(items.all { it.state == OutboxState.Unfinished })
            scenario.onActivity {
                val routes = ViewModelProvider(it)[NavHolder::class.java].nav!!.routes
                assertEquals(listOf(Route.Home, Route.Composer(items.single { row -> row.draft.text == "Third" }.id)), routes)
            }
        }
    }

    @Test fun anOversizedGroupReportsFailureWithoutSavingItsCaptionOrReplacingTheEditor() {
        configure()
        ActivityScenario.launch<MainActivity>(share("Still writing")).use { scenario ->
            awaitEditor("Still writing")
            val id = items.single().id
            val photos = ArrayList(List(12) { Uri.parse("content://pictures/$it") })
            scenario.receive(share("These must stay together").setAction(Intent.ACTION_SEND_MULTIPLE)
                .setType("image/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, photos)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            awaitText("Share up to 10 photos at a time.")
            awaitEditor("Still writing")
            assertEquals(id, items.single().id)
            assertEquals("Still writing", items.single().draft.text)
            assertTrue(items.single().draft.photos.isEmpty())
        }
    }

    @Test fun aBadShareLeavesTheCurrentEditorAlone() {
        configure()
        ActivityScenario.launch<MainActivity>(share("Still here")).use { scenario ->
            awaitEditor("Still here")
            scenario.receive(share("Ignore").setType("image/*").putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///bad.jpg")))
            awaitText("No access to a photo. Share the post again.")
            awaitEditor("Still here")
            assertEquals("Still here", items.single().draft.text)
        }
    }
}
