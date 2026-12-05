package pl.rycerz.wpisnik.ui.setup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.Presets
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.ui.assertTarget48
import pl.rycerz.wpisnik.ui.shot
import pl.rycerz.wpisnik.ui.target
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme
import pl.rycerz.wpisnik.workedExample
import java.time.OffsetDateTime

@RunWith(RobolectricTestRunner::class) @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class FoldersScreenTest {
    @get:Rule val rule = createComposeRule()
    private val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private fun state(p: SiteProfile, counts: Map<String, Int>) = FoldersViewModel(Site("git@git.example.org:ola/blog.git", "main", p), counts,
        { f -> PostFile.NewPost("A rainy day at the old bridge", "A rainy day at the old bridge.", listOf("travel"), f.languages.firstOrNull(), false, time, "x\n") }) { true }.state.value
    private val full = state(workedExample, mapOf("src/content/post" to 6, "src/content/pleroma" to 4, "src/content/tag" to 2))
    private val emptyPlain = SiteProfile("plain", listOf(Folder("posts", true, "yaml", Presets.all.last().template, "{slug}.md", false, null, null, null, emptyList(), false)),
        "posts", MediaRule("", "", "slug-n"), null, null)
    private val choices = listOf("public/images", "public/media")
    private fun screen(s: FoldersState, listed: (String, Boolean) -> Unit = { _, _ -> }, done: () -> Unit = {}) = @Composable {
        FoldersScreen(s, choices, onBack = {}, onDefault = {}, onMedia = {}, onMediaPrefix = {}, onListed = listed, onDone = done, onDraftSwitch = { _, _ -> }) }

    @Test fun golden() = rule.shot("folders") { screen(full)() }
    @Test fun goldenDark() = rule.shot("folders-dark", dark = true) { screen(full)() }
    @Test fun goldenNoneFound() = rule.shot("folders-none-found") { screen(state(emptyPlain, mapOf("posts" to 0)))() }
    @Test fun tickingAFolderAndAccessibility() {
        val calls = mutableListOf<Pair<String, Boolean>>()
        rule.setContent { WpisnikTheme { screen(full, listed = { p, l -> calls += p to l })() } }   // named: a trailing lambda would bind to done
        rule.onNodeWithText("src/content/tag").performClick(); assertEquals(listOf("src/content/tag" to true), calls)
        rule.onNodeWithText("2 files").assertExists(); rule.onNodeWithText("4 posts").assertExists()
        val checkboxes = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox)
        rule.onAllNodes(checkboxes).assertCountEquals(2)                        // pleroma and tag; the default folder has no checkbox
        rule.target("src/content/tag").assertTarget48()                         // the whole row is the checkbox's target
        rule.onAllNodes(checkboxes)[0].assertIsOn()                             // pleroma, listed
        rule.onAllNodes(checkboxes)[1].assertIsOff()                            // tag, not listed
        rule.target("New posts go to").assertTarget48(); rule.target("Back").assertTarget48()
        rule.onNodeWithText("/media").assertExists()                      // the address row beside "Photos go to"
    }
    @Test fun doneCallsBackOnlyWhenItCanFinish() {
        var done = 0; var s by mutableStateOf(full)
        rule.setContent { WpisnikTheme { screen(s, done = { done++ })() } }
        rule.target("Done").assertTarget48().performClick(); assertEquals(1, done)
        s = state(emptyPlain, mapOf("posts" to 0)); rule.target("Done").assertIsNotEnabled().performClick(); assertEquals(1, done)
        rule.onNodeWithText("Address on the site").assertDoesNotExist()                      // no address row while the folder is not known
        s = state(workedExample.copy(media = MediaRule("public/media", "//cdn.example.org/m", "sha256-sharded")), mapOf("src/content/post" to 6))
        rule.onNodeWithText("Use an address on this site that starts with /").assertExists(); rule.target("Done").assertIsNotEnabled()
        s = state(workedExample.copy(media = MediaRule("", "", "beside-post")), mapOf("src/content/post" to 6))
        rule.onNodeWithText("Next to each post").assertExists(); rule.onNodeWithText("Address on the site").assertDoesNotExist(); rule.target("Done").assertIsEnabled()
    }
    @Test fun reopenedFromSettingsATickedFolderStillCountsFiles() {
        val reopened = workedExample.copy(folders = workedExample.folders.map { if (it.path == "src/content/tag") it.copy(listed = true) else it })
        rule.setContent { WpisnikTheme { screen(state(reopened, mapOf("src/content/post" to 6, "src/content/pleroma" to 4, "src/content/tag" to 2)))() } }
        rule.onNodeWithText("2 files").assertExists()
    }
    @Test fun noneFoundExplains() {
        rule.setContent { WpisnikTheme { screen(state(emptyPlain, mapOf("posts" to 0)))() } }
        rule.onNodeWithText("No folder with posts found", substring = true).assertExists()
        rule.onNodeWithText("No posts in this folder yet. The preview uses the Plain Markdown defaults.").assertExists()
        rule.onNodeWithText("Choose a folder").assertExists(); rule.onNodeWithText("Done").assertIsNotEnabled()
    }
    @Test @Config(qualifiers = "+pl") fun polishLabelsAndPlurals() {
        rule.setContent { WpisnikTheme { screen(full)() } }
        rule.onNodeWithText("Gdzie trafiają wpisy").assertExists(); rule.target("Wstecz").assertTarget48()
        rule.onNodeWithText("src/content/post, 6 wpisów").assertExists()
        rule.onNodeWithText("4 wpisy").assertExists(); rule.onNodeWithText("2 pliki").assertExists()
        rule.onNodeWithText("Pokazuj też wpisy z").assertExists(); rule.onNodeWithText("Gotowe").assertIsEnabled()
    }
    private fun switched() = FoldersViewModel(Site("git@git.example.org:ola/blog.git", "main", workedExample),
        mapOf("src/content/post" to 6, "src/content/pleroma" to 4, "src/content/tag" to 2),
        { f -> PostFile.NewPost("A rainy day at the old bridge", "A rainy day at the old bridge.", listOf("travel"), f.languages.firstOrNull(), false, time, "x\n") }) { true }
        .also { it.setDraftSwitch("src/content/post", true) }.state.value
    @Test fun goldenDraftOn() = rule.shot("folders-draft-on") { screen(switched())() }
    @Test fun goldenDraftOnDark() = rule.shot("folders-draft-on-dark", dark = true) { screen(switched())() }
    // The whole screen at once, as the drawing shows it: the Drafts rows and the draft line in the preview together.
    @Test @Config(qualifiers = "w360dp-h1240dp-xhdpi") fun goldenDraftOnFullLength() = rule.shot("folders-draft-on-full") { screen(switched())() }
    @Test fun draftSwitchRowsAreNamedLargeEnoughAndReport() {
        val calls = mutableListOf<Pair<String, Boolean>>()
        rule.setContent { WpisnikTheme { FoldersScreen(switched(), choices, onBack = {}, onDefault = {}, onMedia = {}, onMediaPrefix = {}, onListed = { _, _ -> },
            onDone = {}, onDraftSwitch = { p, on -> calls += p to on }) } }
        val rows = rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)); rows.assertCountEquals(2)
        rows[0].performScrollTo().assertIsOn().assertTarget48(); rows[1].performScrollTo().assertIsOff().assertTarget48()   // post on, pleroma off
        rows[1].performClick(); assertEquals(listOf("src/content/pleroma" to true), calls)
        rule.onAllNodesWithText("Your site already hides drafts here").assertCountEquals(1)                 // post, on
        rule.onAllNodesWithText("A draft would be published here").assertCountEquals(1)                     // pleroma, off
        rule.onNodeWithText("Wpisnik offers Draft only where your site already hides drafts.", substring = true).assertExists()
        rule.onNodeWithTag("preview-draft").assertTextEquals("draft: true"); rule.onNodeWithText("A draft also gets:").assertExists()
    }
    // the draft line is shown only when Draft is available for the folder being previewed
    @Test fun noDraftLineWhileThePreviewedFolderHasNoDraft() {
        rule.setContent { WpisnikTheme { screen(full)() } }                       // the default folder's switch is off
        rule.onNodeWithTag("preview-draft").assertDoesNotExist(); rule.onNodeWithText("A draft also gets:").assertDoesNotExist()
        rule.onAllNodesWithText("A draft would be published here").assertCountEquals(2)
    }
    @Test fun noDraftSectionWhereTheSiteGivesEveryRule() {
        val all = workedExample.copy(folders = workedExample.folders.map { it.copy(draft = DraftRule("draft", "true", "false")) })
        rule.setContent { WpisnikTheme { screen(state(all, mapOf("src/content/post" to 6)))() } }
        rule.onNodeWithText("Drafts").assertDoesNotExist(); rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).assertCountEquals(0)
    }
}
