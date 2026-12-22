package pl.rycerz.wpisnik.ui.setup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.robolectric.RuntimeEnvironment
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.ui.assertDialogTitleWhole
import pl.rycerz.wpisnik.ui.assertInsidePanel
import pl.rycerz.wpisnik.ui.actionsInLayoutOrder
import pl.rycerz.wpisnik.ui.assertNamedDialog
import pl.rycerz.wpisnik.ui.hairlines
import pl.rycerz.wpisnik.ui.assertSharedDialog
import pl.rycerz.wpisnik.ui.assertTouching
import pl.rycerz.wpisnik.ui.insetRules
import pl.rycerz.wpisnik.ui.parts.textLayout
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
import pl.rycerz.wpisnik.core.git.GitProcess
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.data.ChildRequest
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.mapping
import pl.rycerz.wpisnik.data.repoDir
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.Presets
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.ui.assertTarget48
import pl.rycerz.wpisnik.ui.assertTextsWhole
import pl.rycerz.wpisnik.ui.textFacts
import pl.rycerz.wpisnik.ui.captureWindows
import pl.rycerz.wpisnik.ui.shot
import pl.rycerz.wpisnik.ui.target
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme
import pl.rycerz.wpisnik.workedExample
import java.time.OffsetDateTime

/** A small local parent, with no network server or child checkout. */
internal fun selectedFolder(store: SiteStore, url: String = "../writing.git"): Site {
    val generation = store.newGeneration()
    val address = "git@git.example.org:ola/blog.git"
    val git = repoDir(generation).apply { mkdirs() }
    fun run(vararg args: String) = GitProcess.text(git, *args)
    run("init", "--bare", "--template=", "--object-format=sha1")
    run("config", "remote.origin.url", address)
    run("config", "wpisnik.requestedBranch", "")
    run("config", "wpisnik.branch", "main")
    val declaration = "[submodule \"Writing\"]\n path = writing\n url = $url\n branch = main\n"
    val blob = GitProcess.exec(git, listOf("git", "hash-object", "-w", "--stdin"), declaration.toByteArray()).decodeToString().trim()
    run("update-index", "--add", "--cacheinfo", "100644,$blob,.gitmodules",
        "--cacheinfo", "160000," + "1".repeat(40) + ",writing")
    run("update-ref", "refs/remotes/origin/main", run("commit-tree", run("write-tree"), "-m", "Select posts"))
    return Site(address, null, workedExample, resolvedBranch = "main", generation = generation.name)
}

@RunWith(RobolectricTestRunner::class) @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class FoldersScreenTest {
    @get:Rule val rule = createComposeRule()
    private val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private fun state(p: SiteProfile, counts: Map<String, Int>, repositories: FolderRepositories? = null) = FoldersViewModel(Site("git@git.example.org:ola/blog.git", "main", p), counts,
        { f -> PostFile.NewPost("A rainy day at the old bridge", "A rainy day at the old bridge.", listOf("travel"), f.languages.firstOrNull(), false, time, "x\n") }) { true }.apply {
            if (repositories != null) useRepositories(repositories)
        }.state.value
    private val full = state(workedExample, mapOf("src/content/post" to 6, "src/content/pleroma" to 4, "src/content/tag" to 2))
    private val emptyPlain = SiteProfile("plain", listOf(Folder("posts", true, "yaml", Presets.all.last().template, "{slug}.md", false, null, null, null, emptyList(), false)),
        "posts", MediaRule("", "", "slug-n"), null, null)
    private val choices = listOf("public/images", "public/media")
    private fun screen(s: FoldersState, listed: (String, Boolean) -> Unit = { _, _ -> }, done: () -> Unit = {}) = @Composable {
        FoldersScreen(s, choices, onBack = {}, onDefault = {}, onMedia = {}, onMediaPrefix = {}, onListed = listed, onDone = done, onDraftSwitch = { _, _ -> }) }

    @Test fun siteLinksAllowClearingAndShowInvalidInputs() {
        val m = FoldersViewModel(Site("git@git.example.org:ola/blog.git", "main", workedExample), full.counts,
            { f -> PostFile.NewPost("A rainy day", "", emptyList(), f.languages.firstOrNull(), false, time, "x\n") }) { true }
        rule.setContent {
            val state by m.state.collectAsState()
            WpisnikTheme {
                FoldersScreen(state, choices, {}, {}, {}, {}, { _, _ -> }, {}, { _, _ -> },
                    onSiteUrl = m::setSiteUrl, onPermalink = m::setPermalink)
            }
        }
        val url = rule.onNodeWithTag("public-site")
        val pattern = rule.onNodeWithTag("post-address:src/content/post")
        pattern.assertDoesNotExist()
        url.performScrollTo().assertTarget48().performTextReplacement("https://user@example.org")
        rule.target("Done").assertIsNotEnabled()
        url.performTextReplacement("https://example.org")
        pattern.performScrollTo().assertTarget48().performTextReplacement("/{title}/")
        rule.target("Done").assertIsNotEnabled()
        rule.onNodeWithTag("address-result:src/content/post").assertTextEquals(
            "Use {slug} in a path starting with /. You can also use {year}, {month} and {day}.",
        )
        pattern.performTextReplacement("/notes/{year}/{slug}/")
        rule.onNodeWithText("https://example.org/notes/2026/a-rainy-day/").performScrollTo().assertIsDisplayed()
        rule.target("Done").assertIsEnabled()
        url.performScrollTo().performTextReplacement("")
        pattern.assertDoesNotExist()
        rule.target("Done").assertIsEnabled()
    }

    private fun linkShot(name: String, bad: Boolean = false, dark: Boolean = false) {
        val profile = workedExample.copy(siteUrl = "https://blog.example.org", folders = workedExample.folders.map {
            it.copy(listed = it.path == workedExample.defaultFolder, permalink = if (bad) "/{title}/" else "/notes/{year}/{slug}/")
        })
        val s = state(profile, full.counts)
        rule.setContent { WpisnikTheme(dark = dark, dynamicColor = false) { screen(s)() } }
        rule.onNodeWithTag("address-result:src/content/post").performScrollTo().assertIsDisplayed()
        rule.captureWindows(name)
    }

    private fun childDialog(name: String, dark: Boolean = false, content: @Composable () -> Unit) {
        rule.setContent {
            WpisnikTheme(dark = dark, dynamicColor = false) {
                screen(full)()
                content()
            }
        }
        rule.captureWindows("folders-child$name")
    }

    private fun consent(name: String, address: String = "../writing.git") {
        val store = SiteStore(RuntimeEnvironment.getApplication().cacheDir.resolve("site"), {}, childFolders = true)
        val site = selectedFolder(store, address)
        val module = store.mapping(site, "writing")
        var accepted: ChildRequest? = null
        childDialog(name) { ChildAccess(site, FolderCheck("writing", false, module), {}) { accepted = it } }
        if (address.startsWith("git://")) {
            rule.onNodeWithTag("child-address").performTextReplacement("https://elsewhere.example.org/ola/writing.git")
            rule.onNodeWithText("Continue").assertIsNotEnabled()
            rule.onNodeWithTag("child-address").performTextReplacement("https://git.example.org/ola/writing.git")
            rule.onNodeWithText("Continue").performScrollTo().performClick()
            rule.onNodeWithText("Use site sign-in").assertDoesNotExist()
            rule.onNodeWithText("Use a different sign-in").performScrollTo().performClick()
            assertFalse(checkNotNull(accepted).reuse)
        } else {
            val label = if (name.isEmpty()) "Use site key" else "Użyj klucza strony"
            rule.onNodeWithText(label).performScrollTo().performClick()
            assertTrue(checkNotNull(accepted).useSiteAccess)
        }
    }

    @Test fun goldenChildConsent() = consent("")

    @Test @Config(qualifiers = "pl-w320dp-h640dp-xhdpi") fun goldenChildLarge() {
        RuntimeEnvironment.setFontScale(2f)
        consent("-pl-large")
    }

    @Test fun goldenChildAddress() = consent("-address", "git://git.example.org/ola/writing.git")

    @Test fun goldenChildAhead() = childDialog("-ahead", dark = true) { AheadQuestion(listOf("writing", "pictures"), {}, {}) }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi") fun goldenChildNested() = childDialog("-error-pl") {
        ChildAccess(Site("git@git.example.org:ola/blog.git", "main", workedExample),
            FolderCheck("writing/archive", true, nested = true), {}) {}
    }

    @Test fun goldenChildKey() {
        val address = "git@git.example.org:ola/writing.git"
        val state = AddSiteState(address, RemoteAddress.parse(address), reuseAccess = true,
            folder = "writing", branch = "main", outcome = ConnectOutcome.KeyNotOnServer)
        var picked = false
        rule.shot("folders-child-key") {
            AddSiteScreen(state, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, { picked = true }, {})
        }
        rule.onNodeWithText("Use a different key").performScrollTo().performClick()
        assertTrue(picked)
    }

    @Test fun goldenAddress() = linkShot("folders-address")
    @Test fun goldenAddressErrorDark() = linkShot("folders-address-invalid-dark", bad = true, dark = true)
    @Test @Config(qualifiers = "pl-w320dp-h640dp-xhdpi") fun goldenAddressPolishLarge() {
        RuntimeEnvironment.setFontScale(2f)
        linkShot("folders-address-pl-large")
        val pattern = rule.textFacts().single { it.text == "/notes/{year}/{slug}/" }.layout
        assertTrue("the example pattern wraps", pattern.lineCount > 1)
        assertFalse(pattern.hasVisualOverflow)
        rule.target("Gotowe").assertTarget48().assertIsDisplayed()
        rule.onNodeWithTag("public-site").performScrollTo().assertTarget48()
    }

    @Test fun golden() = rule.shot("folders") { screen(full)() }
    @Test fun goldenDark() = rule.shot("folders-dark", dark = true) { screen(full)() }
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi") fun goldenPolish() {
        rule.shot("folders-pl") { screen(full)() }
        rule.onNodeWithText("Gdzie trafiają wpisy").assertIsDisplayed()
        rule.assertTextsWhole()
    }
    // The new section at the fold covers less than one percent of this screen and the tall Draft preview.
    @Test fun goldenNoneFound() = rule.shot("folders-none-found", changeThreshold = 0.001f) { screen(state(emptyPlain, mapOf("posts" to 0)))() }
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
        val path = "writing/posts"
        val linked = emptyPlain.copy(defaultFolder = path, folders = listOf(emptyPlain.folders.single().copy(path = path)), media = workedExample.media)
        s = state(linked, mapOf(path to 0), FolderRepositories(roots = listOf("writing")))
        rule.onNodeWithText("$path\nThis folder belongs to a separate repository. This version of Wpisnik cannot use it.").assertExists()
        rule.target("Done").assertIsNotEnabled()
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
    @Test @Config(qualifiers = "w360dp-h1240dp-xhdpi") fun goldenDraftOnFullLength() = rule.shot("folders-draft-on-full", changeThreshold = 0.001f) { screen(switched())() }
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
    private var colors: ColorScheme? = null
    private fun setLight(content: @Composable () -> Unit) = rule.setContent {
        WpisnikTheme(dark = false, dynamicColor = false) { colors = MaterialTheme.colorScheme; content() }
    }
    private fun bounds(label: String): Rect = rule.target(label).fetchSemanticsNode().boundsInRoot
    private fun textBounds(text: String): Rect = rule.onNodeWithText(text).fetchSemanticsNode().boundsInRoot

    // Rules stand only between the five groups (D.16): none between two rows of one group, one inset hairline before each label.
    @Test @Config(qualifiers = "w360dp-h1240dp-xhdpi") fun rulesOnlyBetweenGroups() {
        setLight { screen(switched())() }
        val top = listOf("New posts go to", "Photos go to", "Address on the site").map(::bounds)
        fun rows(role: Role) = rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, role)).fetchSemanticsNodes().map { it.boundsInRoot }
        val listed = rows(Role.Checkbox)                                      // pleroma and tag
        val drafts = rows(Role.Switch)                                        // post and pleroma
        assertEquals(2, listed.size); assertEquals(2, drafts.size)
        assertTouching("the three rows on top", top); assertTouching("Also list posts from", listed); assertTouching("Drafts", drafts)
        val density = rule.onRoot().fetchSemanticsNode().layoutInfo.density
        val image = rule.onRoot().captureToImage()
        val rules = image.insetRules(colors!!.outlineVariant, density)
        assertEquals("one rule before each of the four labels: $rules", 4, rules.size)
        // No other hairline anywhere, inset or full width: none above the first group, none under the last.
        assertEquals(rules, image.hairlines(colors!!.outlineVariant, density))
        rules.forEach { assertEquals("each rule is 1 dp: $it", with(density) { 1.dp.roundToPx() }, it.last - it.first + 1) }
        val between = listOf(top.last() to textBounds("Also list posts from"), listed.last() to textBounds("Drafts"),
            drafts.last() to textBounds("A new post"),
            rule.onNodeWithTag("preview-draft").fetchSemanticsNode().boundsInRoot to textBounds("Open on site"))
        rules.zip(between).forEach { (line, gap) ->
            assertTrue("rule $line between ${gap.first} and ${gap.second}", line.first >= gap.first.bottom - 0.5f && line.last < gap.second.top)
        }
    }
    @Test fun groupLabelsAreHeadings() {
        setLight { screen(switched())() }
        val labels = rule.onAllNodes(isHeading()).fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].joinToString() }
        assertEquals(listOf("Also list posts from", "Drafts", "A new post", "Open on site"), labels)
        for (label in labels) {
            val node = rule.onNode(hasText(label) and isHeading()).performScrollTo()
            assertEquals(label, colors!!.primary, node.textLayout().layoutInput.style.color)
        }
        rule.onNode(hasText("Where posts go") and isHeading()).assertDoesNotExist()
    }
    // The three dialogs are the shared dialog: heading, ground, gutters, the one dialog button; each keeps what it does.
    @Test fun dialogsAreTheSharedDialog() {
        val chosen = mutableListOf<String>()
        setLight { FoldersScreen(full, choices, onBack = {}, onDefault = { chosen += "default:$it" }, onMedia = { chosen += "media:$it" },
            onMediaPrefix = { chosen += "prefix:$it" }, onListed = { _, _ -> }, onDone = {}, onDraftSwitch = { _, _ -> }) }
        fun inDialog(label: String) = rule.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))
        rule.target("New posts go to").performClick()
        rule.onNode(hasText("New posts go to") and isHeading() and hasAnyAncestor(isDialog())).assertIsDisplayed()
        rule.assertNamedDialog("New posts go to")
        assertEquals(320f, rule.assertSharedDialog(colors!!.surfaceContainerLowest), 0.5f)
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup) and hasAnyAncestor(isDialog())).assertExists()
        inDialog("Cancel").assertTarget48().performClick(); rule.onNode(isDialog()).assertDoesNotExist()
        rule.target("New posts go to").performClick(); inDialog("src/content/pleroma, 4 posts").assertTarget48().performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.target("Photos go to").performClick()
        rule.onNode(hasText("Photos go to") and isHeading() and hasAnyAncestor(isDialog())).assertIsDisplayed()
        rule.assertNamedDialog("Photos go to")
        assertEquals(320f, rule.assertSharedDialog(colors!!.surfaceContainerLowest), 0.5f)
        inDialog("OK").assertTarget48(); inDialog("Cancel").assertTarget48()
        inDialog("Another folder").performClick(); rule.onNodeWithTag("another-folder").performTextReplacement("static/uploads")
        inDialog("OK").performClick(); rule.onNode(isDialog()).assertDoesNotExist()
        rule.target("Address on the site").performClick()
        rule.onNode(hasText("Address on the site") and isHeading() and hasAnyAncestor(isDialog())).assertIsDisplayed()
        rule.assertNamedDialog("Address on the site")
        assertEquals(320f, rule.assertSharedDialog(colors!!.surfaceContainerLowest), 0.5f)
        rule.onNodeWithTag("address-prefix").performTextReplacement("/m")
        inDialog("Cancel").assertTarget48().performClick(); rule.onNode(isDialog()).assertDoesNotExist()
        rule.target("Address on the site").performClick(); rule.onNodeWithTag("address-prefix").performTextReplacement("/m")
        inDialog("OK").assertTarget48().performClick(); rule.onNode(isDialog()).assertDoesNotExist()
        assertEquals(listOf("default:src/content/pleroma", "media:static/uploads", "prefix:/m"), chosen)
    }
    // At twice the font size in Polish the title stays whole and no dialog button leaves its dialog.
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi") fun largePolishTitleAndDialogButtons() {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent { WpisnikTheme { screen(full)() } }
        val title = "Gdzie trafiają wpisy"
        val layout = rule.onNodeWithText(title).textLayout()
        assertEquals(1, layout.lineCount); assertFalse(layout.isLineEllipsized(0)); assertEquals(title.length, layout.getLineEnd(0, visibleEnd = true))
        fun inDialog(label: String) = rule.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))
        for ((row, buttons) in listOf("Nowe wpisy trafiają do" to listOf("Anuluj"), "Zdjęcia trafiają do" to listOf("Anuluj", "OK"),
            "Adres na stronie" to listOf("Anuluj", "OK"))) {
            rule.target(row).performScrollTo().performClick()
            rule.assertNamedDialog(row); rule.assertDialogTitleWhole(row)
            for (button in buttons) rule.assertInsidePanel(button)
            inDialog("Anuluj").performClick(); rule.onNode(isDialog()).assertDoesNotExist()
        }
    }
    // One order for the app's dialogs: Cancel first, the confirming action last, on one line and when they wrap.
    // Reading order follows the layout, as neither action sets its own (actionsInLayoutOrder).
    private fun mediaDialogActions(): Pair<Rect, Rect> {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent { WpisnikTheme { screen(full)() } }
        rule.target("Zdjęcia trafiają do").performScrollTo().performClick()
        rule.assertInsidePanel("Anuluj"); rule.assertInsidePanel("OK")
        rule.onNode(hasText("OK") and hasClickAction() and hasAnyAncestor(isDialog())).assertIsEnabled()
        return rule.actionsInLayoutOrder("Anuluj", "OK")
    }
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi") fun mediaDialogActionsOnOneLineCancelFirst() {
        val (cancel, ok) = mediaDialogActions()
        assertEquals("both on one row: $cancel, $ok", cancel.top, ok.top, 0.5f)
        assertTrue("Cancel left of OK: $cancel, $ok", cancel.right <= ok.left + 0.5f)
    }
    @Test @Config(qualifiers = "pl-w240dp-h560dp-xhdpi") fun mediaDialogActionsWrappedCancelAbove() {
        val (cancel, ok) = mediaDialogActions()
        assertTrue("the actions wrap onto two rows: $cancel, $ok", cancel.bottom <= ok.top + 0.5f || ok.bottom <= cancel.top + 0.5f)
        assertTrue("Cancel above OK: $cancel, $ok", cancel.bottom <= ok.top + 0.5f)
    }
    @Test fun noDraftSectionWhereTheSiteGivesEveryRule() {
        val all = workedExample.copy(folders = workedExample.folders.map { it.copy(draft = DraftRule("draft", "true", "false")) })
        rule.setContent { WpisnikTheme { screen(state(all, mapOf("src/content/post" to 6)))() } }
        rule.onNodeWithText("Drafts").assertDoesNotExist(); rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).assertCountEquals(0)
    }
}
