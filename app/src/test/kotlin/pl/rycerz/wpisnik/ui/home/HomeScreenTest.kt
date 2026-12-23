package pl.rycerz.wpisnik.ui.home

import android.accessibilityservice.AccessibilityServiceInfo
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.EditorInfo
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.AccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasNoClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.MultiParagraph
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostLinkFacts
import pl.rycerz.wpisnik.data.LocalPhotoRef
import pl.rycerz.wpisnik.data.PhotoRequest
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.outbox.CopyContent
import pl.rycerz.wpisnik.outbox.CopyPhoto
import pl.rycerz.wpisnik.outbox.Destination
import pl.rycerz.wpisnik.outbox.FolderProblem
import pl.rycerz.wpisnik.outbox.FolderProgress
import pl.rycerz.wpisnik.outbox.OutboxItem
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.outbox.Queued
import pl.rycerz.wpisnik.outbox.SavedPost
import pl.rycerz.wpisnik.ui.Preview
import pl.rycerz.wpisnik.ui.TextOverlay
import pl.rycerz.wpisnik.ui.actionsInLayoutOrder
import pl.rycerz.wpisnik.ui.assertDialogTitleWhole
import pl.rycerz.wpisnik.ui.assertInsidePanel
import pl.rycerz.wpisnik.ui.assertNamedDialog
import pl.rycerz.wpisnik.ui.assertSharedDialog
import pl.rycerz.wpisnik.ui.assertTarget48
import pl.rycerz.wpisnik.ui.assertTextsWhole
import pl.rycerz.wpisnik.ui.captureWindows
import pl.rycerz.wpisnik.ui.composer.AuthorAsk
import pl.rycerz.wpisnik.ui.composer.HomePostPhoto
import pl.rycerz.wpisnik.ui.composer.PhotoPreview
import pl.rycerz.wpisnik.ui.composer.TestPhoto
import pl.rycerz.wpisnik.ui.parts.ChipKind
import pl.rycerz.wpisnik.ui.parts.textLayout
import pl.rycerz.wpisnik.ui.settings.addressLines
import pl.rycerz.wpisnik.ui.shot
import pl.rycerz.wpisnik.ui.target
import pl.rycerz.wpisnik.ui.theme.PostType
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme
import pl.rycerz.wpisnik.ui.theme.wpisnikColors
import pl.rycerz.wpisnik.workedExample

@Composable
private fun Screen(
    state: HomeState, calls: MutableList<String> = mutableListOf(), folders: List<String> = emptyList(),
    preview: PhotoPreview = { photo, modifier -> TestPhoto(photo, modifier) },
    onQuery: (String) -> Unit = {},
) {
    HomeScreen(
        state = state,
        listedFolders = folders,
        preview = preview,
        address = { if (folders.isEmpty()) null else "https://blog.example.org/post/" },
        onRefresh = { calls += "refresh" },
        onSearch = {},
        onCloseSearch = {},
        onQuery = onQuery,
        onSettings = { calls += "settings" },
        onFix = { calls += "fix" },
        onNewPost = { calls += "new" },
        today = LocalDate.of(2026, 12, 2),
        onOutboxTap = { calls += "tap" },
        onOutboxAction = { calls += "action" },
        onOutboxEdit = { calls += "edit" },
        onOutboxDiscard = { calls += "discard" },
        onAuthorSave = { _, _, _ -> calls += "author" },
        onAuthorDismiss = { calls += "author dismissed" },
        onUndo = { calls += "undo ${it.id}" },
    )
}

private fun emptyListing() = HomeState("blog.example.org", emptyList())

// The empty Polish screen also returned a single-colour window in the long suite.
// Run with its own locale from startup and keep the original comparison.
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "pl-w360dp-h760dp-xhdpi")
class HomePolishEmptyTest {
    @get:Rule val rule = createComposeRule()

    @Test fun goldenPlEmpty() {
        rule.shot("home-empty-pl") { Screen(emptyListing()) }
        rule.onNodeWithText("Nie ma jeszcze wpisów").assertIsDisplayed()
        rule.assertTextsWhole()
    }
}

// Use a fresh process with a landscape window from the start. In the portrait
// suite the same test occasionally captured only the background. The cause is unknown.
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w760dp-h360dp-land-xhdpi")
class HomeLandscapeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun goldenEmptyLandscape() {
        rule.shot("home-empty-land") { Screen(emptyListing()) }
        rule.onNodeWithText("No posts yet").assertIsDisplayed()
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class HomeScreenTest {
    @get:Rule val rule = createComposeRule()
    private fun meta(path: String, title: String, date: String, lang: String, photos: Int, draft: Boolean = false, text: String = title) =
        PostMeta(path, "0".repeat(40), title, text, Instant.parse(date).toEpochMilli(), lang, listOf(lang), photos, draft,
            link = PostLinkFacts(date))
    private val titledText = "The tyre gave up outside a village with one shop and no garage. The shop sold bread, nails and patches."
    private val draftText = "Written between two tunnels, with the window open and the tea going cold."
    private val fogRest = "We waited an hour with tea from the flask, then the road simply appeared."
    private val fogText = "Fog on the pass this morning. $fogRest"

    /** A titled post (a title of its own and one line of its text). */
    private val titled = meta("p/7.md", "Three days on the coast road, one flat tyre", "2026-11-13T12:00:00Z", "en", 2, text = titledText)

    /** A published title taken from the first sentence, without its final period. */
    private val fog = meta("p/8.md", "Fog on the pass this morning", "2026-11-12T12:00:00Z", "en", 0, text = fogText)
    private val posts = listOf(
        meta("p/1.md", "Bread from the new oven came out flat and still good", "2026-11-14T10:00:00Z", "en", 3),
        titled,
        meta("p/2.md", "Szarlotka z jabłek sąsiadki opadła, ale znikła w godzinę", "2026-11-13T10:00:00Z", "pl", 4),
        fog,
        meta("p/3.md", "A short note written on the night train", "2026-11-12T10:00:00Z", "en", 0, draft = true, text = draftText),
        meta("p/4.md", "Ślimaki zjadły sałatę, zostały same łodygi", "2026-11-11T10:00:00Z", "pl", 1, text = ""),
        meta("p/5.md", "The allotment after winter: seven snails, none in a hurry", "2026-11-07T10:00:00Z", "en", 1),
        meta("p/6.md", "Notes from a slow week in the hills", "2025-02-11T10:00:00Z", "en", 0),
    )
    private val home = HomeState("blog.example.org", posts)

    /** A post the filter left out: its title differs from its file name, so a row showing the wrong field fails. */
    private val missing =
        PostMeta("p/long-walk.md", "1".repeat(40), "A long walk to the lighthouse", "", null, null, emptyList(), 0, false, downloaded = false)
    private val pinned = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43))
    private val offered = pinned.copy(fingerprint = "SHA256:" + "B".repeat(43))

    @Test fun emptyHomeExposesRefreshWithoutADragGesture() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = emptyList()), calls) } }
        val actions = rule.onNodeWithText("No posts yet")
            .fetchSemanticsNode().config[SemanticsActions.CustomActions]
        rule.runOnIdle { check(actions.single { it.label == "Refresh posts" }.action()) }
        assertEquals(listOf("refresh"), calls)
    }

    @Test fun refreshIsAvailableOnTheSpokenPostText() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(home, calls) } }
        val actions = rule.onNodeWithText(posts.first().text)
            .fetchSemanticsNode().config[SemanticsActions.CustomActions]
        rule.runOnIdle { check(actions.single { it.label == "Refresh posts" }.action()) }
        assertEquals(listOf("refresh"), calls)
    }

    private val sections = listOf("travel", "notes", "kitchen")
    private val timeline = home.copy(posts = posts.mapIndexed { i, post ->
        val folder = sections[i % sections.size]
        post.copy(path = "$folder/$i.md", thumbnail = if (i == 0) LocalPhotoRef(
            "photos/sand.webp", "a".repeat(40), "2".repeat(64),
        ) else null)
    })

    @Test fun golden() = rule.shot("home") { Screen(timeline, folders = sections) }
    @Test fun goldenDark() = rule.shot("home-dark", dark = true) { Screen(timeline.copy(outbox = refused()), folders = sections) }
    @Test fun goldenDynamic() = rule.shot("home-dynamic") {
        val wallpaper = lightColorScheme(
            primary = Color(0xFF884400),
            background = Color(0xFFFFF0E0),
            surface = Color(0xFFFFF8F1),
            onBackground = Color(0xFF362818),
            onSurface = Color(0xFF362818),
            onSurfaceVariant = Color(0xFF645647),
            outlineVariant = Color(0xFFE4D3C4),
            tertiaryContainer = Color(0xFFE8DEF8),
            onTertiaryContainer = Color(0xFF1D192B),
        )
        MaterialTheme(colorScheme = wpisnikColors(false, wallpaper)) { Screen(home) }
    }
    @Test fun goldenEmpty() = rule.shot("home-empty") { Screen(emptyListing()) }
    @Test fun goldenSearch() = rule.shot("home-search") { Screen(timeline.copy(searching = true, query = "bread", posts = timeline.posts.take(2)), folders = sections) }
    @Test fun goldenSearchNone() = rule.shot("home-search-none") { Screen(noMatches()) }
    @Test fun goldenKeyChanged() = rule.shot("home-key-changed") {
        Screen(home.copy(problem = HomeProblem.KeyChanged(pinned, offered)))
    }
    @Test fun goldenSignInRefused() = rule.shot("home-sign-in-refused") {
        Screen(home.copy(problem = HomeProblem.SignInRefused))
    }
    @Test fun goldenNotDownloaded() = rule.shot("home-not-downloaded") {
        Screen(home.copy(posts = listOf(missing) + posts.take(2)))
    }
    @Test fun rowsAndControls() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(home, calls) } }
        rule.onNode(hasContentDescription("3 photos", substring = true)).assertIsDisplayed()
        val list = rule.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(4)
        rule.onNodeWithText("Site draft", useUnmergedTree = true).assertIsDisplayed()
        rule.onAllNodes(hasContentDescription("1 photo", substring = true)).assertCountEquals(2)
        list.performScrollToNode(hasContentDescription("11 Feb 2025", substring = true))
        rule.onNode(hasContentDescription("11 Feb 2025", substring = true)).assertIsDisplayed()
        list.performScrollToIndex(0)
        listOf("Search", "Settings", "New post").forEach { rule.target(it).assertTarget48() }
        rule.onNodeWithTag("nav-settings").assertExists()
        rule.target("New post").performClick()
        assertEquals(listOf("new"), calls)
        rule.onNodeWithText("No posts match \u201czebra\u201d").assertDoesNotExist()
    }

    @Test fun searchSpansFoldersAndClosingItRestoresTheFilteredTimeline() {
        var searching by mutableStateOf(false)
        val note = timeline.posts[0].copy(path = "travel/coast/index.md", title = "Bread from the new oven...")
        val nested = timeline.posts[1].copy(path = "travel/coast/sea.md")
        // Written half an hour after midnight. In UTC it is still the day before.
        val automatic = timeline.posts[2].copy(title = null, text = "Szarlotka... Zapach w całym domu.",
            date = Instant.parse("2026-11-12T23:30:00Z").toEpochMilli(), link = PostLinkFacts("2026-11-13T00:30:00+01:00"))
        val state = timeline.copy(posts = listOf(note, nested, automatic))
        rule.setContent {
            WpisnikTheme { Screen(state.copy(searching = searching), folders = listOf("travel", "travel/coast", "kitchen")) }
        }
        rule.onNodeWithText("K", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithText("S", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("kitchen", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithText("13 Nov  ·  kitchen  ·  PL", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Bread from the new oven...", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Szarlotka", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText(state.siteName).performClick()
        rule.onNodeWithText("travel/coast").performClick()
        rule.onNodeWithText(state.siteName).assertIsDisplayed()
        rule.onNodeWithText("travel/coast").assertIsDisplayed()
        rule.onNodeWithText("14 Nov  ·  EN", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText(state.posts[2].text).assertDoesNotExist()
        rule.onAllNodesWithTag("post-row").assertCountEquals(2)
        searching = true
        rule.onAllNodesWithTag("post-row").assertCountEquals(3)
        rule.onNodeWithText("coast  ·  14 Nov  ·  EN", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Bread from the new oven...", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Szarlotka", useUnmergedTree = true).assertIsDisplayed()
        rule.onAllNodesWithTag("post-actions").assertCountEquals(0)
        assertEquals(dp(56f), bounds("home-thumbnail").width, 0.5f)
        searching = false
        rule.onAllNodesWithTag("post-row").assertCountEquals(2)
        rule.onNodeWithText(state.siteName)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "travel/coast"))
            .performClick()
        rule.onNode(hasText("travel/coast") and hasClickAction()).assertIsSelected()
        rule.onNodeWithText("All folders").performClick()
        rule.onNodeWithText(state.posts[2].text).assertExists()
    }

    @Test fun problemActionsGoWhereTheySay() {
        val calls = mutableListOf<String>()
        var s by mutableStateOf(home)
        rule.setContent { WpisnikTheme { Screen(s, calls) } }
        // A refresh can report the problem after the cached rows have filled the screen.
        rule.runOnIdle { s = home.copy(problem = HomeProblem.NoFilter) }
        rule.target("Fix").assertIsDisplayed().assertTarget48().performClick()
        s = home.copy(problem = HomeProblem.SignInRefused)
        rule.target("Fix").assertTarget48().performClick()
        s = home.copy(problem = HomeProblem.KeyChanged(null, offered))
        rule.onNodeWithText("Before: could not be read").assertIsDisplayed()
        rule.onNode(hasText("Settings") and hasClickAction() and !hasContentDescription("Settings")).performClick()
        s = home.copy(problem = HomeProblem.Redirected("other.example.org"))
        rule.onNodeWithText("The server sent Wpisnik to another address (other.example.org).").assertIsDisplayed()
        rule.target("Retry").performClick()
        s = home.copy(problem = HomeProblem.Failed)
        rule.onNodeWithText("Could not refresh.").assertIsDisplayed()
        rule.target("Retry").performClick()
        assertEquals(listOf("fix", "fix", "settings", "refresh", "refresh"), calls)
    }
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi") fun polishPlurals() {
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = listOf(posts[5], posts[0], posts[2].copy(photos = 5)))) } }
        rule.onNode(hasContentDescription("1 zdjęcie", substring = true)).assertExists()
        rule.onNode(hasContentDescription("3 zdjęcia", substring = true)).assertExists()
        rule.onNode(hasContentDescription("5 zdjęć", substring = true)).assertExists()
    }

    private val query get() = rule.onNodeWithTag("home-query")

    private fun SemanticsNodeInteraction.assertCaret(text: String, selection: TextRange) {
        val config = fetchSemanticsNode().config
        assertEquals(text, config[SemanticsProperties.EditableText].text)
        assertEquals(selection, config[SemanticsProperties.TextSelectionRange])
    }

    private lateinit var view: View

    /** Search with the query held outside the field, as Home's model holds it across recreation. */
    private fun searchFrom(start: String): MutableState<String> {
        val held = mutableStateOf(start)
        rule.setContent {
            view = LocalView.current
            WpisnikTheme {
                Screen(home.copy(searching = true, query = held.value, posts = emptyList()), onQuery = { held.value = it })
            }
        }
        return held
    }

    @Test fun aRestoredQueryTakesTypingAtItsEndAndThenEditsNormally() {
        val held = searchFrom("bre")
        query.performTextInput("a")
        rule.waitForIdle()
        assertEquals("brea", held.value)
        query.assertCaret("brea", TextRange(4))

        query.performTextInputSelection(TextRange(1))
        query.performTextInput("x")
        query.assertCaret("bxrea", TextRange(2))
        query.performTextInputSelection(TextRange(2, 4))
        query.performTextInput("o")
        query.assertCaret("bxoa", TextRange(3))

        val input = rule.runOnIdle { checkNotNull(view.onCreateInputConnection(EditorInfo())) { "the focused field takes no input" } }
        rule.runOnIdle { input.setComposingText("ść", 1) }
        rule.waitForIdle()
        assertEquals("bxośća", held.value)
        query.assertCaret("bxośća", TextRange(5))
        rule.runOnIdle { input.setComposingText("śćx", 1) }
        rule.waitForIdle()
        assertEquals("the composing word is replaced, not added to", "bxośćxa", held.value)
        rule.runOnIdle { input.finishComposingText() }
        query.performTextInput("!")
        rule.waitForIdle()
        assertEquals("bxośćx!a", held.value)
        query.assertCaret("bxośćx!a", TextRange(7))
    }

    @Test fun clearingOrChangingTheQueryElsewherePutsTheCaretAtTheEnd() {
        val held = searchFrom("bread")
        query.performTextInputSelection(TextRange(2))
        rule.target("Clear").performClick()
        rule.waitForIdle()
        assertEquals("", held.value)
        query.assertCaret("", TextRange(0))
        query.performTextInput("z")
        rule.waitForIdle()
        assertEquals("z", held.value)

        held.value = "ferry"
        query.assertCaret("ferry", TextRange(5))
        query.performTextInput("!")
        rule.waitForIdle()
        assertEquals("ferry!", held.value)
    }

    @Test fun deletingTheJustInsertedCharacterBeforeAFrameUpdatesTheFieldAndSearch() {
        val held = searchFrom("bread")
        val input = rule.runOnIdle { checkNotNull(view.onCreateInputConnection(EditorInfo())) }
        for (selection in listOf(TextRange(5), TextRange(0, 5))) {
            query.performTextInputSelection(selection)
            rule.runOnIdle {
                input.commitText(if (selection.collapsed) "x" else "breadx", 1)
                input.deleteSurroundingText(1, 0)
            }
            rule.waitForIdle()
            query.assertCaret("bread", TextRange(5))
            assertEquals("bread", held.value)
        }
    }

    @Test fun clearingTheQueryBeforeAnEditIsRenderedKeepsItEmpty() {
        val held = searchFrom("bread")
        val input = rule.runOnIdle { checkNotNull(view.onCreateInputConnection(EditorInfo())) }
        rule.runOnIdle {
            input.commitText("x", 1)
            held.value = ""
        }
        rule.waitForIdle()
        assertEquals("", held.value)
        query.assertCaret("", TextRange(0))
    }

    @Test fun returningToAnEarlierQueryDoesNotRestoreItsOldSelection() {
        val held = searchFrom("bread")
        query.performTextInputSelection(TextRange(1, 3))
        rule.runOnIdle { held.value = "ferry" }
        query.assertCaret("ferry", TextRange(5))
        rule.runOnIdle { held.value = "bread" }
        query.assertCaret("bread", TextRange(5))
        query.performTextInput("!")
        rule.waitForIdle()
        assertEquals("bread!", held.value)
        query.assertCaret("bread!", TextRange(6))
    }

    /** Polish at 320 dp and twice the font size: the action moves under a message that keeps whole words. */
    private fun assertLargePolishBanner(problem: HomeProblem, message: String, action: String, expected: String) {
        RuntimeEnvironment.setFontScale(2f)
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(home.copy(problem = problem), calls) } }
        val banner = rule.onNodeWithTag("home-problem").fetchSemanticsNode()
        val density = banner.layoutInfo.density
        val content = banner.boundsInRoot.width - with(density) { (12.dp + 8.dp).toPx() }
        val messageNode = rule.onNode(hasText(message) and !hasClickAction())
        val text = messageNode.fetchSemanticsNode().boundsInRoot
        assertTrue("$message is ${text.width} px of $content px", text.width >= content / 2)
        val layouts = mutableListOf<TextLayoutResult>()
        messageNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        for (line in 0 until layout.lineCount - 1) {
            val end = layout.getLineEnd(line)
            assertTrue("$message breaks inside a word at $end", message[end - 1].isWhitespace() || message[end].isWhitespace())
        }
        val button = rule.onNode(hasText(action) and hasClickAction()).performScrollTo().assertIsDisplayed().assertTarget48()
        val bounds = button.fetchSemanticsNode().boundsInRoot
        val moved = messageNode.fetchSemanticsNode().boundsInRoot
        assertTrue("$action must sit under the message: $bounds, $moved", bounds.top >= moved.bottom - 1f)
        val end = rule.onNodeWithTag("home-problem").fetchSemanticsNode().boundsInRoot.right - with(density) { 8.dp.toPx() }
        assertEquals("$action aligns to the end of the banner", end, bounds.right, 1f)
        button.performClick()
        rule.runOnIdle { assertEquals(listOf(expected), calls) }
        rule.onNode(hasScrollAction()).performScrollToNode(hasText(posts.last().text))
        rule.onNodeWithText(posts.last().text).assertIsDisplayed()
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun largePolishKeyChangedBannerKeepsWholeWords() =
        assertLargePolishBanner(HomeProblem.KeyChanged(pinned, offered), "Klucz serwera się zmienił", "Ustawienia", "settings")

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun largePolishKeyUnreadableBannerKeepsWholeWords() =
        assertLargePolishBanner(HomeProblem.KeyUnreadable, "Nie udało się odczytać klucza SSH tej strony", "Napraw", "fix")

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun largePolishSignInRefusedBannerKeepsWholeWords() =
        assertLargePolishBanner(HomeProblem.SignInRefused, "Odmowa logowania", "Napraw", "fix")

    private fun assertActionBesideMessage(problem: HomeProblem, message: String, action: String) {
        rule.setContent { WpisnikTheme { Screen(home.copy(problem = problem)) } }
        val text = rule.onNode(hasText(message) and !hasClickAction()).fetchSemanticsNode().boundsInRoot
        val button = rule.onNode(hasText(action) and hasClickAction()).assertTarget48().fetchSemanticsNode().boundsInRoot
        assertTrue("$action must stay beside the message: $button, $text", button.left >= text.right && button.top < text.bottom)
    }

    @Test fun bannerActionStaysBesideTheMessageWhenThereIsRoom() =
        assertActionBesideMessage(HomeProblem.KeyChanged(pinned, offered), "The server's key changed", "Settings")

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun polishBannerActionStaysBesideTheMessageAtNormalTextSize() =
        assertActionBesideMessage(HomeProblem.KeyChanged(pinned, offered), "Klucz serwera się zmienił", "Ustawienia")

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun goldenKeyChangedLargePolish() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("home-key-changed-pl-large") { Screen(home.copy(problem = HomeProblem.KeyChanged(pinned, offered))) }
    }

    /** One full-width divider separates adjacent posts. */
    @Test fun oneDividerBetweenPosts() {
        val few = posts.take(2)
        var s by mutableStateOf(home)
        rule.setContent { WpisnikTheme { Screen(s) } }
        val states = mapOf(
            "home" to home.copy(posts = few),
            "banner" to home.copy(posts = few, problem = HomeProblem.SignInRefused),
            "search" to home.copy(posts = few, searching = true, query = "o"),
        )
        for ((name, state) in states) {
            s = state
            rule.waitForIdle()
            val rows = rule.onAllNodesWithTag("site-row", useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }.sortedBy { it.top }
            val rules = rule.onAllNodesWithTag("site-rule", useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }.sortedBy { it.top }
            val root = rule.onRoot().fetchSemanticsNode()
            val density = root.layoutInfo.density
            val hairline = with(density) { 1.dp.toPx() }
            val width = root.boundsInRoot.width
            assertEquals("$name: the whole list is on the page", few.size, rows.size)
            assertEquals("$name: one rule in each gap between two rows", rows.size - 1, rules.size)
            rules.forEachIndexed { i, line ->
                assertEquals("$name rule $i starts at the start edge", 0f, line.left, 0.5f)
                assertEquals("$name rule $i ends at the end edge", width, line.right, 0.5f)
                assertEquals("$name rule $i is a hairline", hairline, line.height, 0.5f)
                assertEquals("$name rule $i stands right under row $i", rows[i].bottom, line.top, 0.5f)
                assertEquals("$name rule $i stands right over row ${i + 1}", rows[i + 1].top, line.bottom, 0.5f)
            }
        }
    }

    @Test fun newPostButtonIsARoundedSquare() {
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(home) } }
        val button = rule.onNode(hasContentDescription("New post") and hasClickAction())
        val node = button.fetchSemanticsNode()
        val density = node.layoutInfo.density
        val side = with(density) { 56.dp.roundToPx() }
        assertEquals(side, node.layoutInfo.width)
        assertEquals(side, node.layoutInfo.height)
        val box = node.boundsInRoot
        val pixels = rule.onRoot().captureToImage().toPixelMap()
        fun at(dx: Float, dy: Float) = pixels[(box.left + with(density) { dx.dp.toPx() }).toInt(), (box.top + with(density) { dy.dp.toPx() }).toInt()]
        val container = Color(0xffc7e9e1)
        for ((x, y) in listOf(1f to 1f, 55f to 1f, 1f to 55f, 55f to 55f)) {
            assertFalse("the corner at ($x, $y) dp is the button's colour", near(at(x, y), container))
        }
        for ((x, y) in listOf(6f to 6f, 50f to 6f, 6f to 50f, 50f to 50f, 28f to 3f, 3f to 28f)) {
            assertTrue("($x, $y) dp lies inside the rounded square: ${at(x, y)}", near(at(x, y), container))
        }
    }

    private fun near(a: Color, b: Color) =
        maxOf(abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue)) <= 4f / 255f

    @Test fun excerptScalesWithThePostAndIsOmittedOnlyWhenBlank() {
        var scale by mutableStateOf(1f)
        var s by mutableStateOf(home.copy(posts = listOf(titled, posts[4])))
        rule.setContent {
            WpisnikTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, scale)) { Screen(s) }
            }
        }
        for (size in listOf(1f, 1.3f, 1.31f)) {
            scale = size
            rule.onNodeWithText(titledText, useUnmergedTree = true).assertIsDisplayed()
            rule.onNodeWithText(draftText, useUnmergedTree = true).assertIsDisplayed()
            rule.onAllNodesWithTag("post-excerpt", useUnmergedTree = true).assertCountEquals(2)
        }
        s = home.copy(posts = listOf(titled.copy(text = " \n "), fog))
        rule.onNodeWithText(checkNotNull(titled.title)).assertIsDisplayed()
        rule.onNodeWithText(fogText).assertIsDisplayed()
        rule.onNodeWithText(checkNotNull(fog.title), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText(fogRest, useUnmergedTree = true).assertIsDisplayed()
        rule.onAllNodesWithTag("post-excerpt", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun longTitleUsesTwoLinesAndKeepsItsWholeAccessibleName() {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = listOf(titled))) } }
        val layout = rule.onNode(hasText(checkNotNull(titled.title)) and
            SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).textLayout()
        assertEquals(2, layout.lineCount)
        assertTrue(layout.isLineEllipsized(1))
        rule.onNodeWithTag("post-row").assertTextEquals(checkNotNull(titled.title))
    }

    /** Polish at twice the font size on a narrow phone: the site name shrinks to stay whole on one line. */
    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun siteNameIsWholeAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        lateinit var measurer: TextMeasurer
        lateinit var style: TextStyle
        rule.setContent {
            WpisnikTheme {
                measurer = rememberTextMeasurer()
                style = MaterialTheme.typography.titleLarge.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif, fontWeight = androidx.compose.ui.text.font.FontWeight.Normal)
                Screen(home.copy(problem = HomeProblem.KeyChanged(pinned, offered)))
            }
        }
        val name = "blog.example.org"
        val node = rule.onNodeWithText(name)
        node.assertTextEquals(name)
        val layout = node.textLayout()
        // The size the title was drawn at: the step of the auto size whose one-line width is the drawn width.
        val drawn = (20 downTo 11).firstOrNull { sp ->
            abs(measurer.measure(name, style.copy(fontSize = sp.sp)).multiParagraph.width - layout.multiParagraph.maxIntrinsics()) < 1f
        }
        val at = "drawn at $drawn sp, ${layout.size.width} of ${layout.layoutInput.constraints.maxWidth} px"
        assertTrue("the drawn size is one of the auto size steps ($at)", drawn != null)
        assertEquals("one line ($at)", 1, layout.lineCount)
        assertFalse("the site name is ellipsized ($at)", layout.isLineEllipsized(0))
        assertFalse("the site name is cut ($at)", layout.hasVisualOverflow)
        assertEquals("the line ends after the name ($at)", name.length, layout.getLineEnd(0, visibleEnd = true))
    }

    /**
     * A row is one node for a screen reader: the row text carries the spoken text (row text, chip, meta items) and the
     * refresh action; the excerpt, the chip and the meta items are hidden from it.
     */
    @Test fun aRowIsOneSpokenNodeWithRefresh() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = listOf(posts[0], titled, fog, posts[4])), calls) } }
        val spoken = mapOf(
            posts[0].text to "Bread from the new oven came out flat and still good, 14 Nov, EN, 3 photos",
            checkNotNull(titled.title) to "Three days on the coast road, one flat tyre, $titledText, 13 Nov, EN, 2 photos",
            fogText to "$fogText, 12 Nov, EN",
            "A short note written on the night train" to "A short note written on the night train, $draftText, Site draft, 12 Nov, EN",
        )
        for ((text, expected) in spoken) {
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
            val rows = rule.onAllNodesWithTag("site-row", useUnmergedTree = true).fetchSemanticsNodes()
            val row = rows.single { r -> r.descendants().any { n -> SemanticsProperties.Text in n.config && n.config[SemanticsProperties.Text].any { it.text == text } } }
            val heard = row.postStops().filter { n ->
                SemanticsProperties.HideFromAccessibility !in n.config &&
                    (SemanticsProperties.Text in n.config || SemanticsProperties.ContentDescription in n.config)
            }
            val one = heard.singleOrNull() ?: error("$text is heard as ${heard.map { it.config }}")
            assertEquals("post-row", one.config[SemanticsProperties.TestTag])
            assertEquals(listOf(text), one.config[SemanticsProperties.Text].map { it.text })
            assertEquals(listOf(expected), one.config[SemanticsProperties.ContentDescription])
            // The action buttons have their own stops, apart from the post text.
            for (other in row.postStops().filter { it.id != one.id && SemanticsProperties.HideFromAccessibility !in it.config }) {
                val stops = other.config.map { it.key }.filter { key ->
                    other.config[key] is AccessibilityAction<*> || key in listOf(
                        SemanticsActions.CustomActions, SemanticsProperties.Focused, SemanticsProperties.Role,
                        SemanticsProperties.Text, SemanticsProperties.ContentDescription, SemanticsProperties.StateDescription,
                    )
                }
                assertTrue("$text: ${other.config} is a second stop through $stops", stops.isEmpty())
            }
            val refresh = one.config[SemanticsActions.CustomActions].single { it.label == "Refresh posts" }
            rule.runOnIdle { check(refresh.action()) }
        }
        assertEquals(List(spoken.size) { "refresh" }, calls)
    }

    @Test fun notDownloadedRowSpeaksItsFileNameAndChip() {
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = listOf(missing))) } }
        rule.onNodeWithTag("post-row").assertTextEquals("long-walk.md")
            .assert(hasContentDescription("long-walk.md, Not downloaded"))
        rule.onNode(hasText("Not downloaded") and SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
            .assertIsDisplayed()
    }

    /** A note longer than the row's cut ends in three dots, on the screen and in speech. */
    @Test fun aShortenedNoteSaysSoInTheRowAndInSpeech() {
        val long = "We walked the whole ridge today. " + "The wind came and went, the path kept turning back on itself. ".repeat(10)
        val note = meta("p/9.md", "We walked the whole ridge today.", "2026-11-10T10:00:00Z", "en", 0, text = long)
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = listOf(note))) } }
        val layout = rule.onNodeWithTag("post-note", useUnmergedTree = true).textLayout()
        assertEquals(6, layout.lineCount)
        assertTrue(layout.isLineEllipsized(5))
        val line = long.substring(0, 512).trimEnd() + "..."
        rule.onNodeWithTag("post-row").assertTextEquals(line).assert(hasContentDescription("$line, 10 Nov, EN"))
    }

    @Test fun newPostButtonIsNamedAndLargeEnough() {
        rule.setContent { WpisnikTheme { Screen(home) } }
        rule.onNode(hasContentDescription("New post") and hasClickAction()).assertIsDisplayed().assertTarget48()
    }

    /**
     * At twice the font size in Polish on a narrow phone, every line of every text of each row kind starts and ends inside
     * the row's two 16 dp insets. The six-line limit may end a note in an ellipsis; nothing may be cut across.
     */
    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun rowsAreWholeAcrossAtLargePolishText() {
        RuntimeEnvironment.setFontScale(2f)
        val draft = posts[4]
        val plain = fog.copy(path = "p/plain.md", title = null, text = "Powrót nad jezioro", date = null, language = null)
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = listOf(fog, titled, draft, missing, plain))) } }
        val kinds = listOf(
            listOf(checkNotNull(fog.title), fogRest, "12 lis  ·  EN"),
            listOf(checkNotNull(titled.title), "13 lis  ·  EN", "2", titledText),
            listOf(checkNotNull(draft.title), "Szkic na stronie", "12 lis  ·  EN", draftText),
            listOf("long-walk.md", "Nie pobrano"),
            listOf(plain.text),
        )
        for (texts in kinds) {
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(texts.first(), substring = true))
            rule.waitForIdle()
            val row = rule.onAllNodesWithTag("site-row", useUnmergedTree = true).fetchSemanticsNodes()
                .single { r -> r.descendants().any { it.says(texts.first()) } }
            val inset = with(row.layoutInfo.density) { 16.dp.toPx() }
            val laid = row.descendants().filter { SemanticsActions.GetTextLayoutResult in it.config }
            if (texts.first() == plain.text) {
                val menu = rule.onNode(hasTestTag("post-menu") and hasContentDescription(plain.text, substring = true))
                    .fetchSemanticsNode()
                val body = laid.single { it.says(plain.text) }
                assertTrue(body.positionInRoot.x + body.size.width <= menu.positionInRoot.x)
            }
            for (text in texts) assertTrue("${texts.first()}: \"$text\" is laid out in its row", laid.any { it.says(text) })
            for (node in laid) {
                val layouts = mutableListOf<TextLayoutResult>()
                node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
                val layout = layouts.singleOrNull() ?: error("${node.config} has no layout")
                val x = node.positionInRoot.x - row.positionInRoot.x
                for (line in 0 until layout.lineCount) {
                    val left = x + layout.getLineLeft(line)
                    val right = x + layout.getLineRight(line)
                    val what = "${node.config[SemanticsProperties.Text]} line $line spans $left..$right px of ${row.size.width}"
                    assertTrue("$what: past the start inset", left >= inset - 0.5f)
                    assertTrue("$what: past the end inset", right <= row.size.width - inset + 0.5f)
                }
            }
        }
    }

    private fun SemanticsNode.says(text: String) =
        SemanticsProperties.Text in config && config[SemanticsProperties.Text].any { it.text == text }

    /** The list, scrolled to its end: the last line of [sentence] stands whole in the list and, with [button], above it. */
    private fun assertEmptyStateScrollsWhole(headline: String, sentence: String, button: Boolean) {
        val newPost = RuntimeEnvironment.getApplication().getString(pl.rycerz.wpisnik.R.string.new_post)
        val list = rule.onNode(hasScrollToIndexAction())
        val view = list.fetchSemanticsNode().boundsInRoot
        val top = rule.onNodeWithText(headline).fetchSemanticsNode().positionInRoot.y // unclipped, so a cut top shows
        assertTrue("the headline at $top px is cut by the top of the list at ${view.top} px", top >= view.top - 0.5f)
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        rule.waitForIdle()
        val node = rule.onNodeWithText(sentence)
        val layout = node.textLayout()
        val y = node.fetchSemanticsNode().positionInRoot.y
        val last = layout.lineCount - 1
        assertFalse("the sentence is cut by an ellipsis", layout.isLineEllipsized(last))
        assertEquals("the last line ends before the sentence does", sentence.length, layout.getLineEnd(last))
        val lineTop = y + layout.getLineTop(last)
        val lineBottom = y + layout.getLineBottom(last)
        assertTrue("the last line $lineTop..$lineBottom px is above the list ${view.top} px", lineTop >= view.top - 0.5f)
        assertTrue("the last line $lineTop..$lineBottom px is past the list's end ${view.bottom} px", lineBottom <= view.bottom + 0.5f)
        if (button) {
            val fab = rule.onNode(hasContentDescription(newPost) and hasClickAction()).fetchSemanticsNode().boundsInRoot
            assertTrue("the last line ends at $lineBottom px, under the button's top ${fab.top} px", lineBottom <= fab.top + 0.5f)
        }
    }

    private val emptyHelpPl = "Napisz pierwszy przyciskiem Nowy wpis albo przeciągnij w dół, aby sprawdzić ponownie."
    private val searchHelpPl = "Wyszukiwanie obejmuje tytuły, treść i tagi wpisów zapisanych na tym telefonie."

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun goldenEmptyLargePolish() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("home-empty-pl-large") { Screen(home.copy(posts = emptyList())) }
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun emptyHomeScrollsWholeAtLargePolishText() {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = emptyList())) } }
        assertEmptyStateScrollsWhole("Nie ma jeszcze wpisów", emptyHelpPl, button = true)
    }

    @Test @Config(qualifiers = "w760dp-h360dp-xhdpi")
    fun emptyHomeScrollsWholeInLandscape() {
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = emptyList())) } }
        assertEmptyStateScrollsWhole(
            "No posts yet", "Write the first one with the New post button, or pull down to check again.", button = true,
        )
    }

    /** 360 by 400 dp: the room a keyboard leaves on a phone. */
    @Test @Config(qualifiers = "pl-w360dp-h400dp-xhdpi")
    fun goldenSearchNoneLargePolish() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("home-search-none-pl-large") { Screen(home.copy(searching = true, query = "zebra", posts = emptyList())) }
    }

    @Test @Config(qualifiers = "pl-w360dp-h400dp-xhdpi")
    fun emptySearchScrollsWholeAtLargePolishText() {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent { WpisnikTheme { Screen(home.copy(searching = true, query = "zebra", posts = emptyList())) } }
        assertEmptyStateScrollsWhole("Brak wpisów pasujących do \u201ezebra\u201d", searchHelpPl, button = false)
    }

    /** With a banner and no posts the list keeps its bottom padding, so the sentence scrolls clear of the button. */
    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun emptyHomeUnderABannerScrollsClearOfTheButton() {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = emptyList(), problem = HomeProblem.SignInRefused)) } }
        val list = rule.onNode(hasScrollToIndexAction())
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        rule.waitForIdle()
        val node = rule.onNodeWithText(emptyHelpPl)
        val layout = node.textLayout()
        val bottom = node.fetchSemanticsNode().positionInRoot.y + layout.getLineBottom(layout.lineCount - 1)
        val fab = rule.onNode(hasContentDescription("Nowy wpis") and hasClickAction()).fetchSemanticsNode().boundsInRoot
        assertTrue("the sentence ends at $bottom px, under the button's top ${fab.top} px", bottom <= fab.top + 0.5f)
    }

    /** The empty search's headline is at most 272 dp wide, like its sentence. */
    @Test fun emptySearchHeadlineIsAtMost272Wide() {
        rule.setContent { WpisnikTheme { Screen(home.copy(searching = true, query = "the ferry deck at night", posts = emptyList())) } }
        val node = rule.onNodeWithText("No posts match \u201cthe ferry deck at night\u201d").fetchSemanticsNode()
        val limit = with(node.layoutInfo.density) { 272.dp.toPx() }
        assertTrue("the headline is ${node.size.width} px wide, more than $limit", node.size.width <= limit + 0.5f)
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun goldenLargePolish() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("home-pl-large") { Screen(home) }
    }

    private fun MultiParagraph.maxIntrinsics(): Float = intrinsics.maxIntrinsicWidth

    private fun SemanticsNode.descendants(): List<SemanticsNode> = children.flatMap { listOf(it) + it.descendants() }

    /** What a screen reader can reach under this node: cleared semantics replace their children, as on a phone. */
    private fun SemanticsNode.postStops(): List<SemanticsNode> {
        val actions = children.first { it.config.getOrElseNullable(SemanticsProperties.TestTag) { null } == "post-actions" }
        val controls = (actions.reachable() + actions).map { it.id }.toSet()
        return reachable().filter { it.id !in controls }
    }

    private fun SemanticsNode.reachable(): List<SemanticsNode> =
        children.flatMap { listOf(it) + if (it.config.isClearingSemantics) emptyList() else it.reachable() }

    // The card "On this phone" (D.4, E.3). Every row comes from onPhoneRows over outbox items built here, so the pictures
    // and the checks show what the mapping gives.

    private val queuedAt = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private val queuedFor = Destination("git@git.example.org:ola/blog.git", "main")
    private val ferry = "Notes from the ferry deck"
    private val ferryText = "We crossed at seven with a deck full of bicycles and one very calm dog."
    private val bay = "Dotarliśmy do zatoki przed zmrokiem. Namiot stoi krzywo, ale widok wszystko wynagradza."
    private val valley = "No signal in the valley, so this one waits. The bakery opens at six and the whole street smells of it."
    private val tent = "Lista rzeczy do naprawy w namiocie przed zimą"
    private val hook = "remote: pre-receive hook declined: branch main is protected"
    private val discardTitle = "Discard this post?"
    private val discardText = "It exists only on this phone. This cannot be undone."
    private val discardTextPhone = "This removes the copy on this phone. If the post reached your site, it stays there."

    /** The time a picture with a Sending chip is taken at, so it shows the ring and not the animation's first frame. */
    private val ringAt = 3000L

    private fun item(seq: Long, state: OutboxState, text: String, title: String? = null, language: String? = null,
        draft: Boolean = false, attempted: Boolean = false): OutboxItem {
        val post = PostDraft(text, "src/content/post", title = title, language = language, draft = draft)
        val queued = if (state == OutboxState.Unfinished) null else
            Queued(title ?: "A note", "src/content/post/post-$seq.md", queuedAt, "post: ${title ?: "a note"}", queuedFor, attempted)
        return OutboxItem("%016x".format(0x2000 + seq), seq, post, queued, state)
    }

    private fun failed(seq: Long, reason: Attention, text: String, title: String? = null, language: String? = null, draft: Boolean = false) =
        item(seq, OutboxState.NeedsAttention(reason), text, title, language, draft)

    private fun cardRows(vararg items: OutboxItem, online: Boolean = false, problem: HomeProblem? = null) =
        onPhoneRows(items.toList(), online, problem, hasMismatch = { _, _ -> false }, elapsedNow = 0L)

    /** The four states as drawn, failed first, the waiting post with the Draft chip; offline, so the waiting post waits. */
    private fun fourStates() = cardRows(
        item(1, OutboxState.Unfinished, tent, language = "pl"),
        item(2, OutboxState.Waiting(null), valley, language = "en", draft = true),
        item(3, OutboxState.Sending, bay, language = "pl"),
        failed(4, Attention.SignInRefused, ferryText, title = ferry),
    )

    /** Three posts stopped by one cause. */
    private fun batch(problem: HomeProblem? = null) = cardRows(
        failed(1, Attention.KeyNotOnServer, valley, language = "en"),
        failed(2, Attention.KeyNotOnServer, bay, language = "pl"),
        failed(3, Attention.KeyNotOnServer, ferryText, title = ferry, language = "en"),
        problem = problem,
    )

    /** A push the server refused, with its words. */
    private fun refused() = cardRows(failed(1, Attention.PushRefused(hook), ferryText, title = ferry))

    private fun refusedAndWaiting() = cardRows(
        item(1, OutboxState.Waiting(null), valley, language = "en"),
        failed(2, Attention.PushRefused(hook), ferryText, title = ferry),
    )

    /** What Home reported through its callbacks. */
    private class CardCalls {
        val taps = mutableListOf<OnPhoneRow>()
        val actions = mutableListOf<OnPhoneRow>()
        val edits = mutableListOf<String>()
        val discards = mutableListOf<String>()
        val authors = mutableListOf<String>()
        val other = mutableListOf<String>()
        val undos = mutableListOf<UndoOffer>()
        fun none() = taps.isEmpty() && actions.isEmpty() && edits.isEmpty() && discards.isEmpty() && authors.isEmpty() && other.isEmpty() &&
            undos.isEmpty()
    }

    /** While false, Home is out of the composition, and with it every menu and dialog window it opened. */
    private var cardShown by mutableStateOf(true)

    /** Closes what a test opened, so no menu or dialog window outlives its test. */
    private fun closeCard() {
        cardShown = false
        rule.waitForIdle()
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.onAllNodes(isPopup()).assertCountEquals(0)
    }

    @Composable
    private fun CardScreen(state: HomeState, calls: CardCalls = CardCalls(), phone: Boolean = true) {
        if (!cardShown) return
        HomeScreen(
            state = state,
            phone = phone,
            onRefresh = { calls.other += "refresh" },
            onSearch = { calls.other += "search" },
            onCloseSearch = {},
            onQuery = {},
            onSettings = { calls.other += "settings" },
            onFix = { calls.other += "fix" },
            onNewPost = { calls.other += "new" },
            today = LocalDate.of(2026, 12, 2),
            onOutboxTap = { calls.taps += it },
            onOutboxAction = { calls.actions += it },
            onOutboxEdit = { calls.edits += it },
            onOutboxDiscard = { calls.discards += it },
            onAuthorSave = { id, name, email -> calls.authors += "save $id $name $email" },
            onAuthorDismiss = { calls.authors += "dismiss $it" },
            onUndo = { calls.undos += it },
            preview = { photo, modifier -> TestPhoto(photo, modifier) },
        )
    }

    /**
     * home-dynamic's wallpaper scheme plus the container roles the card uses (its ground, the waiting and sending chips,
     * the outline chips), which that scheme leaves at Material's defaults. A copy, not shared with goldenDynamic: that
     * golden draws no card, and its picture must not change when the card's roles do.
     */
    private val cardWallpaper = lightColorScheme(
        primary = Color(0xFF884400),
        background = Color(0xFFFFF0E0),
        surface = Color(0xFFFFF8F1),
        onBackground = Color(0xFF362818),
        onSurface = Color(0xFF362818),
        onSurfaceVariant = Color(0xFF645647),
        outlineVariant = Color(0xFFE4D3C4),
        tertiaryContainer = Color(0xFFE8DEF8),
        onTertiaryContainer = Color(0xFF1D192B),
        surfaceContainer = Color(0xFFF5E4D3),
        surfaceContainerHighest = Color(0xFFE6D4C2),
        primaryContainer = Color(0xFFFFDBC8),
        onPrimaryContainer = Color(0xFF6E3810),
        outline = Color(0xFF84746A),
    )

    @Test fun goldenOutbox() = rule.shot("home-outbox", atMillis = ringAt) { CardScreen(home.copy(outbox = fourStates())) }

    @Test fun goldenOutboxDark() =
        rule.shot("home-outbox-dark", dark = true, atMillis = ringAt) { CardScreen(home.copy(outbox = fourStates())) }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenOutboxLargePolish() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("home-outbox-pl-large", atMillis = ringAt) { CardScreen(home.copy(outbox = fourStates())) }
    }

    @Test fun goldenOutboxLargeEnglish() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("home-outbox-en-large") { CardScreen(home.copy(outbox = refusedAndWaiting())) }
    }

    @Test fun goldenOutboxBatch() = rule.shot("home-outbox-batch") { CardScreen(home.copy(outbox = batch())) }

    @Test fun goldenOutboxBanner() = rule.shot("home-outbox-banner") {
        CardScreen(batchWithBanner())
    }

    @Test fun goldenOutboxDynamic() = rule.shot("home-outbox-dynamic", atMillis = ringAt) {
        MaterialTheme(colorScheme = wpisnikColors(false, cardWallpaper)) { CardScreen(home.copy(outbox = fourStates())) }
    }

    private fun uploadProblem(problem: LfsProblem) = failed(1, Attention.PhotoUpload(problem), ferryText, title = ferry)
        .let { it.copy(draft = it.draft.copy(photos = listOf(DraftPhoto("1".repeat(64), "webp")))) }

    @Test fun goldenPhotoServer() = photoServer(false)

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPhotoServerPl() = photoServer(true)

    private fun photoServer(polish: Boolean) {
        if (polish) RuntimeEnvironment.setFontScale(1.5f)
        val service = "https://media.example.org:8443"
        val origin = if (polish) "https://storage.example.org" else service
        val request = PhotoRequest("a".repeat(36), service, origin)
        val prompt = mutableStateOf(PhotoPrompt("1", Attention.PhotoUpload(LfsProblem.Consent, request)))
        val site = if (polish) "Zatoka" else "The bay"
        var confirmed = 0
        rule.setContent {
            WpisnikTheme(dark = polish, dynamicColor = false) {
                val ask = prompt.value
                val item = uploadProblem(ask.reason.problem).copy(state = OutboxState.NeedsAttention(ask.reason))
                CardScreen(home.copy(outbox = cardRows(item, online = true)))
                PhotoAccessDialog(ask, site, {}, {}, { confirmed++ })
            }
        }
        rule.assertNamedDialog(if (polish) "Wysyłać zdjęcia na ten serwer?" else "Use this photo server?")
        rule.onNodeWithText(origin).assertIsDisplayed()
        rule.captureWindows(if (polish) "home-lfs-storage-pl" else "home-lfs-approve")
        rule.onNodeWithText(if (polish) "Zezwól i ponów" else "Allow and retry")
            // The next dialog reuses this button position. Capture it without a fading press.
            .performScrollTo().assertTarget48().performSemanticsAction(SemanticsActions.OnClick)
        rule.runOnIdle {
            assertEquals(1, confirmed)
            prompt.value = PhotoPrompt("1", Attention.PhotoUpload(LfsProblem.Access, request.copy(origin = service)),
                failed = polish)
        }
        rule.assertNamedDialog(if (polish) "Zaloguj się na serwer zdjęć" else "Sign in for photos")
        rule.captureWindows(if (polish) "home-lfs-login-pl" else "home-lfs-login")
        val save = rule.onNodeWithText(if (polish) "Zapisz i ponów" else "Save and retry")
        save.assertIsNotEnabled()
        rule.onNodeWithTag("sign-in-user").performScrollTo().performTextInput("writer")
        rule.onNodeWithTag("sign-in-secret").performScrollTo().performTextInput("photo")
        save.performScrollTo().assertIsEnabled().assertTarget48()

        val folder = "travel/photos"
        rule.runOnIdle { prompt.value = PhotoPrompt("2", Attention.PhotoUpload(LfsProblem.Consent, request), folder = folder) }
        rule.onNodeWithText(if (polish) "Serwer zdjęć dla folderu „travel/photos” wskazał inny adres do wysyłania plików."
            else "The folder “travel/photos” uses Git LFS for photos. Allow Wpisnik to connect to this server?").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(origin).performScrollTo().assertIsDisplayed()
        rule.runOnIdle {
            prompt.value = PhotoPrompt("2", Attention.PhotoUpload(LfsProblem.Access, request.copy(origin = service)),
                folder = folder)
        }
        rule.onNodeWithText(if (polish) "Podaj osobne dane logowania dla tego serwera. Wpisnik zapisze je na tym telefonie tylko dla folderu „travel/photos”."
            else "Use a separate sign-in for this server. Wpisnik saves it on this phone only for the folder “travel/photos”.").performScrollTo().assertIsDisplayed()
    }

    @Test fun goldenLfsMissing() {
        rule.shot("home-lfs-missing") {
            CardScreen(home.copy(outbox = cardRows(uploadProblem(LfsProblem.Missing), online = true)))
        }
        assertHomeTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenLfsAccess() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("home-lfs-access-pl", dark = true) {
            CardScreen(home.copy(outbox = cardRows(uploadProblem(LfsProblem.LocalNetwork), online = true)))
        }
        rule.assertTextsWhole()
    }

    @Test fun goldenRefused() = rule.shot("home-refused") { CardScreen(home.copy(outbox = refused())) }

    @Test fun goldenOutboxMenu() = menuShot("home-outbox-menu", dark = false)
    @Test fun goldenOutboxMenuDark() = menuShot("home-outbox-menu-dark", dark = true)
    @Test fun goldenDiscard() = discardShot("home-discard", dark = false)
    @Test fun goldenDiscardDark() = discardShot("home-discard-dark", dark = true)

    /**
     * The menu and the dialog are opened through the click action, not a press, so no pressed button shows under them.
     * The static palette, as in every golden.
     */
    private fun menuShot(name: String, dark: Boolean, polish: Boolean = false) {
        showRefusal(dark)
        rule.target(if (polish) "Więcej opcji" else "More options").performSemanticsAction(SemanticsActions.OnClick)
        rule.target(if (polish) "Usuń z telefonu" else "Discard").assertIsDisplayed()
        rule.captureWindows(name)
        if (polish) assertHomeTextsWhole()
        closeCard()
    }

    private fun discardShot(name: String, dark: Boolean, polish: Boolean = false) {
        val colors = showRefusal(dark)
        if (polish) askDiscard("Więcej opcji", "Usuń z telefonu") else askDiscard()
        val title = if (polish) "Usunąć ten wpis z telefonu?" else discardTitle
        rule.onNode(hasText(title) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        rule.captureWindows(name)
        if (polish) {
            rule.assertNamedDialog(title)
            rule.assertDialogTitleWhole(title)
            assertEquals(320f, rule.assertSharedDialog(colors.surfaceContainerLowest), 0.5f)
            for (button in listOf("Anuluj", "Usuń z telefonu")) rule.assertInsidePanel(button)
            assertHomeTextsWhole()
        }
        closeCard()
    }

    /** The only row's menu, then its Discard: the dialog asks. */
    private fun askDiscard(more: String = "More options", discard: String = "Discard") {
        rule.target(more).performSemanticsAction(SemanticsActions.OnClick)
        rule.target(discard).performSemanticsAction(SemanticsActions.OnClick)
        rule.onNode(isDialog()).assertExists()
    }

    private fun density() = rule.onRoot().fetchSemanticsNode().layoutInfo.density
    private fun dp(value: Float) = with(density()) { value.dp.toPx() }
    private fun bounds(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    @Test fun cardLabelIsHeading() {
        rule.setContent { WpisnikTheme { CardScreen(home.copy(outbox = fourStates())) } }
        val label = rule.onNode(hasText("On this phone") and isHeading()).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val card = bounds("outbox-card")
        val first = rule.onAllNodesWithTag("outbox-row", useUnmergedTree = true).fetchSemanticsNodes().minOf { it.boundsInRoot.top }
        assertTrue("the label $label heads the card $card", label.bottom <= card.top && label.bottom < first)
    }

    /** D.4 against the drawing: where the card stands, its label, a row's paddings, the rules, the dots and the action. */
    @Test fun cardStandsAsDrawn() {
        var s by mutableStateOf(home.copy(outbox = fourStates()))
        // A new Home for each case: a banner that comes later stays above the view, as the list keeps its first item.
        rule.setContent { WpisnikTheme { key(s.problem) { CardScreen(s) } } }
        val width = rule.onRoot().fetchSemanticsNode().boundsInRoot.width
        for (banner in listOf(true, false)) {
            s = home.copy(outbox = fourStates(), problem = if (banner) HomeProblem.SignInRefused else null)
            rule.waitForIdle()
            val card = bounds("outbox-card")
            val top = if (banner) bounds("home-problem").bottom + dp(12f)
                else rule.onNode(hasScrollToIndexAction()).fetchSemanticsNode().boundsInRoot.top
            assertEquals("queue under banner $banner", top, card.top, 0.5f)
            assertEquals(0f, card.left, 0.5f)
            assertEquals(width, card.right, 0.5f)
            rule.onAllNodesWithTag("site-row").assertCountEquals(0)
        }
        val card = bounds("outbox-card")
        val start = card.left + dp(16f)
        val end = card.right - dp(16f)
        val label = rule.onNode(hasText("On this phone")).fetchSemanticsNode().boundsInRoot
        assertTrue(label.bottom <= card.top)
        assertEquals("the label on the inset", start, label.left, 0.5f)
        val texts = rule.onAllNodesWithTag("outbox-row", useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }.sortedBy { it.top }
        assertEquals(4, texts.size)
        assertEquals("the first row's text 10 dp below the toolbar", card.top + dp(10f), texts[0].top, 0.5f)
        texts.forEach { assertEquals("a row's text on the inset", start, it.left, 0.5f) }
        val rules = rule.onAllNodesWithTag("outbox-rule", useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }.sortedBy { it.top }
        assertEquals("one rule between two rows", 3, rules.size)
        rules.forEachIndexed { i, line ->
            assertEquals("rule $i starts at the edge", card.left, line.left, 0.5f)
            assertEquals("rule $i ends at the edge", card.right, line.right, 0.5f)
            assertEquals("rule $i is a hairline", dp(1f), line.height, 0.5f)
            assertEquals("row ${i + 1}'s text 10 dp under rule $i", line.bottom + dp(10f), texts[i + 1].top, 0.5f)
        }
        // A 48 dp button from the row's top edge whose 24 dp icon ends on the inset. The sending row has none.
        val dots = rule.onAllNodes(hasContentDescription("More options") and hasClickAction()).fetchSemanticsNodes()
            .map { it.boundsInRoot }.sortedBy { it.top }
        assertEquals(3, dots.size)
        assertEquals("the dots from the row's top edge", texts[0].top - dp(10f), dots[0].top, 0.5f)
        dots.forEach { assertEquals("the icon ends on the inset", end, it.right - dp(12f), 0.5f) }
        // The action's label ends on the inset.
        val fix = rule.onNode(hasText("Fix") and !hasClickAction(), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals("Fix ends on the inset", end, fix.right, 1f)
        // At this size a row's text takes at most two lines.
        for (text in listOf(ferry, bay, valley, tent)) {
            assertEquals(text, 2, rule.onNode(hasText(text), useUnmergedTree = true).textLayout().layoutInput.maxLines)
        }
    }

    @Test fun deliveredPostAppearsWhenTheCardLeavesFirst() = checkDelivery(cardLeavesFirst = true)

    @Test fun deliveredPostAppearsWhenTheListingArrivesFirst() = checkDelivery(cardLeavesFirst = false)

    private fun checkDelivery(cardLeavesFirst: Boolean) {
        val delivered = posts.first().copy(path = "src/content/post/post-9.md", title = null, text = "Rain on the pier.")
        val queue = cardRows(item(9, OutboxState.Waiting(null), delivered.text))
        var state by mutableStateOf(home.copy(outbox = queue, online = false))
        rule.setContent { WpisnikTheme { CardScreen(state, phone = false) } }
        val badge = rule.onNodeWithTag("phone-count", useUnmergedTree = true)
        badge.assertIsDisplayed()
        // The outbox and post cache reach the screen through separate collectors.
        val listing = listOf(delivered) + posts
        if (cardLeavesFirst) {
            state = home.copy(sentPaths = setOf(delivered.path))
            badge.assertDoesNotExist()
            rule.onNodeWithText(posts.first().text).assertIsDisplayed()
            rule.onNodeWithText(delivered.text).assertDoesNotExist()
        } else {
            state = state.copy(posts = listing)
            badge.assertIsDisplayed()
            rule.onAllNodesWithText(delivered.text).assertCountEquals(1)
        }
        state = home.copy(posts = listing, sentPaths = setOf(delivered.path))
        badge.assertDoesNotExist()
        rule.onNodeWithText(delivered.text).assertIsDisplayed()
        rule.onNodeWithText("Sent", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun deliveryKeepsTheReadersPlaceFurtherDownTheList() {
        var state by mutableStateOf(home)
        rule.setContent { WpisnikTheme { Screen(state) } }
        rule.onNodeWithText(posts.first().text).assertIsDisplayed()
        state = home.copy(searching = true, query = "o")
        rule.waitForIdle()
        val latest = posts.first().copy(path = "p/light.md", title = null, text = "First light.")
        state = home.copy(posts = listOf(latest) + posts)
        rule.onNodeWithText(latest.text).assertIsDisplayed()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(posts.last().text))
        val before = rule.onNodeWithText(posts.last().text).fetchSemanticsNode().boundsInRoot
        val delivered = posts.first().copy(path = "p/rain.md", title = null, text = "Rain on the pier.")
        state = home.copy(posts = listOf(delivered) + posts, sentPaths = setOf(delivered.path))
        assertEquals(before, rule.onNodeWithText(posts.last().text).fetchSemanticsNode().boundsInRoot)
    }

    @Test fun failureAppearsAtTheTopWithoutInterruptingReadingOrSearch() {
        var s by mutableStateOf(home)
        var phone by mutableStateOf(false)
        rule.setContent { WpisnikTheme { CardScreen(s, phone = phone) } }
        val list = rule.onNode(hasScrollToIndexAction())
        rule.onNodeWithText(posts.first().text).assertIsDisplayed()
        phone = true
        rule.waitForIdle()
        s = home.copy(outbox = refused())
        rule.waitForIdle()
        phone = false
        rule.waitForIdle()
        assertEquals(list.fetchSemanticsNode().boundsInRoot.top, bounds("home-attention").top, 0.5f)
        s = home
        rule.waitForIdle()
        list.performScrollToNode(hasText(posts.last().text))
        val before = rule.onNodeWithText(posts.last().text).fetchSemanticsNode().boundsInRoot
        s = home.copy(outbox = refused())
        rule.waitForIdle()
        assertEquals("the post stays where it was", before, rule.onNodeWithText(posts.last().text).fetchSemanticsNode().boundsInRoot)
        s = s.copy(searching = true, query = "o")
        rule.onNodeWithTag("home-attention").assertDoesNotExist()
        rule.onNodeWithTag("nav-phone").assertIsDisplayed()
        // While a drag is in progress at the start, nothing is requested: the drag goes on and the list keeps its first item.
        s = home
        rule.waitForIdle()
        list.performScrollToIndex(0)
        val top = list.fetchSemanticsNode().boundsInRoot.top
        list.performTouchInput {
            down(center)
            moveBy(Offset(0f, viewConfiguration.touchSlop + 40f))
        }
        s = home.copy(outbox = refused())
        rule.waitForIdle()
        val first = rule.onAllNodesWithTag("site-row", useUnmergedTree = true).fetchSemanticsNodes().minOf { it.boundsInRoot.top }
        assertEquals("the first post still heads the list", top, first, 0.5f)
        list.performTouchInput { up() }
    }

    /**
     * One stop per row: its text, chip, Draft chip, language and sentence in this order. A screen reader then takes More
     * options and then the action: the order read from the accessibility traversal relations the platform is given.
     */
    @Test fun rowTextOrder() = checkRowTextOrder(
        listOf(ferry, "Key cannot publish", "Draft", "EN", "This key can read the site but not publish to it."),
        "More options", "Fix",
    )

    private fun checkRowTextOrder(expected: List<String>, moreLabel: String, fixLabel: String) {
        // A screen reader is on, so the traversal relations are written into the accessibility nodes.
        Shadows.shadowOf(RuntimeEnvironment.getApplication().getSystemService(AccessibilityManager::class.java)).apply {
            setEnabledAccessibilityServiceList(listOf(AccessibilityServiceInfo()))
            setEnabled(true)
            setTouchExplorationEnabled(true)
        }
        val shown = cardRows(failed(1, Attention.ReadOnly, ferryText, title = ferry, language = "en", draft = true))
        lateinit var host: View
        rule.setContent {
            host = LocalView.current
            WpisnikTheme { CardScreen(home.copy(outbox = shown)) }
        }
        val row = rule.onNode(hasText(ferry) and hasClickAction()).fetchSemanticsNode()
        assertEquals(expected, row.config[SemanticsProperties.Text].map { it.text })
        val more = rule.target(moreLabel).fetchSemanticsNode().id
        val fix = rule.target(fixLabel).fetchSemanticsNode().id
        val afterRow = rule.runOnIdle { traversalAfter(host, row.id) }
        assertTrue("More options $more and then Fix $fix follow the row ${row.id}: $afterRow", more in afterRow && fix in afterRow && afterRow.indexOf(more) < afterRow.indexOf(fix))
        val afterFix = rule.runOnIdle { traversalAfter(host, fix) }
        assertFalse("the row ${row.id} comes again after Fix: $afterFix", row.id in afterFix || more in afterFix)
    }

    /**
     * The nodes a screen reader visits after [from], following the traversal relations the platform's accessibility nodes
     * carry (each node names the node visited after it).
     */
    private fun traversalAfter(host: View, from: Int): List<Int> {
        val provider = checkNotNull(host.accessibilityNodeProvider) { "no accessibility nodes" }
        val after = mutableListOf<Int>()
        var id = from
        while (after.size < 1000) {
            val info = provider.createAccessibilityNodeInfo(id) ?: break
            val next = info.extras.getInt(traversalBeforeKey, Int.MIN_VALUE)
            if (next == Int.MIN_VALUE || next in after || next == from) break
            after += next
            id = next
        }
        return after
    }

    /** Where Compose writes, for tests, the node a screen reader visits after this one. */
    private val traversalBeforeKey = "android.view.accessibility.extra.EXTRA_DATA_TEST_TRAVERSALBEFORE_VAL"

    @Test fun siteRowsKeepTheirEditActionsSeparateFromThePhoneQueue() {
        var state by mutableStateOf(home.copy(posts = posts.take(2), outbox = fourStates()))
        rule.setContent { WpisnikTheme { CardScreen(state, phone = false) } }
        val rows = rule.onAllNodesWithTag("post-row").fetchSemanticsNodes()
        assertEquals(2, rows.size)
        for (row in rows) assertEquals("Edit", row.config[SemanticsActions.OnClick].label)
        rule.onAllNodesWithText("Edit").assertCountEquals(2)
        rule.onAllNodesWithTag("outbox-row", useUnmergedTree = true).assertCountEquals(0)
        rule.onNodeWithTag("nav-phone").assertTarget48()
        state = state.copy(searching = true, query = "a")
        rule.onAllNodesWithTag("post-row").assertCountEquals(2)
        rule.onAllNodesWithTag("post-menu").assertCountEquals(2)
        rule.onNodeWithText("Edit").assertDoesNotExist()
    }

    @Test fun menuItemsAndDialogButtonsAreNamed() {
        val calls = CardCalls()
        rule.setContent { WpisnikTheme { CardScreen(home.copy(outbox = refused()), calls) } }
        rule.target("More options").performClick()
        rule.target("Edit").assertIsDisplayed()
        rule.target("Discard").assertIsDisplayed().performClick()
        rule.assertNamedDialog(discardTitle)
        rule.onNode(hasText(discardText) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        val (cancel, discard) = rule.actionsInLayoutOrder("Cancel", "Discard")
        assertTrue("Cancel $cancel comes before Discard $discard", cancel.right <= discard.left || cancel.bottom <= discard.top)
        assertTrue(calls.none())
        closeCard()
    }

    @Test fun everyCardAndDialogButtonIs48Dp() {
        val calls = CardCalls()
        rule.setContent { WpisnikTheme { CardScreen(home.copy(outbox = refused()), calls) } }
        rule.target("Retry").assertTarget48()
        rule.target("More options").assertTarget48()
        assertTwoTargets("Retry")
        // A press on the lower edge of the dots opens the menu and does not reach the action.
        rule.target("More options").performTouchInput { click(Offset(width / 2f, height - 1.dp.toPx())) }
        rule.runOnIdle { assertTrue("the press reached the action: ${calls.actions}", calls.actions.isEmpty()) }
        rule.target("Edit").assertTarget48()
        rule.target("Discard").assertTarget48().performClick()
        for (button in listOf("Cancel", "Discard")) {
            rule.onNode(hasText(button) and hasClickAction() and hasAnyAncestor(isDialog())).assertTarget48()
        }
        closeCard()
    }

    /**
     * The 48 dp targets of the row's [action] and of the dots of its row (named [dotsName]) stand apart: neither covers any
     * part of the other.
     */
    private fun assertTwoTargets(action: String, dotsName: String = "More options") {
        val button = rule.target(action).fetchSemanticsNode()
        val dots = rule.onAllNodes(hasClickAction() and hasContentDescription(dotsName)).fetchSemanticsNodes()
            .filter { it.boundsInRoot.top <= button.boundsInRoot.top }.maxBy { it.boundsInRoot.top }
        assertFalse("the dots ${dots.boundsInRoot} and $action ${button.boundsInRoot} overlap", dots.boundsInRoot.overlaps(button.boundsInRoot))
        assertFalse(
            "the dots' touch area ${dots.touchBoundsInRoot} and $action's ${button.touchBoundsInRoot} overlap",
            dots.touchBoundsInRoot.overlaps(button.touchBoundsInRoot),
        )
    }

    /** The shared dialog (ui/Groups.kt), with Discard in the error colour and Cancel in the primary one. */
    @Test fun discardDialogIsTheSharedOne() {
        val scheme = showRefusal(dark = false)
        askDiscard()
        rule.assertNamedDialog(discardTitle)
        rule.assertDialogTitleWhole(discardTitle)
        assertEquals(320f, rule.assertSharedDialog(scheme.surfaceContainerLowest), 0.5f)
        for (button in listOf("Cancel", "Discard")) rule.assertInsidePanel(button)
        // The post it asks about, in the owner's face, between the title and the sentence.
        val title = rule.onNode(hasText(discardTitle) and hasAnyAncestor(isDialog())).fetchSemanticsNode().boundsInRoot
        val words = rule.onNode(hasText(ferry) and hasAnyAncestor(isDialog()), useUnmergedTree = true)
        val wordsBox = words.fetchSemanticsNode().boundsInRoot
        val sentence = rule.onNode(hasText(discardText) and hasAnyAncestor(isDialog())).fetchSemanticsNode().boundsInRoot
        assertTrue("the post's words $wordsBox stand between the title $title and the sentence $sentence", title.bottom <= wordsBox.top && wordsBox.bottom <= sentence.top)
        val wordsLayout = words.textLayout()
        assertEquals(PostType.note.fontFamily, wordsLayout.layoutInput.style.fontFamily)
        assertEquals(PostType.note.fontSize, wordsLayout.layoutInput.style.fontSize)
        assertEquals(scheme.onSurface, wordsLayout.layoutInput.style.color)
        assertEquals(2, wordsLayout.layoutInput.maxLines)
        assertEquals(TextOverflow.Ellipsis, wordsLayout.layoutInput.overflow)
        val window = rule.onNode(isDialog())
        val origin = window.fetchSemanticsNode().boundsInRoot
        val pixels = window.captureToImage().toPixelMap()
        fun inks(label: String): Set<String> {
            val box = rule.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog())).fetchSemanticsNode().boundsInRoot
            val seen = mutableSetOf<String>()
            for (x in (box.left - origin.left).toInt() until (box.right - origin.left).toInt()) {
                for (y in (box.top - origin.top).toInt() until (box.bottom - origin.top).toInt()) {
                    val c = pixels[x, y]
                    if (near(c, scheme.error)) seen += "error"
                    if (near(c, scheme.primary)) seen += "primary"
                }
            }
            return seen
        }
        assertEquals(setOf("error"), inks("Discard"))
        assertEquals(setOf("primary"), inks("Cancel"))
        closeCard()
    }

    /** No site posts and only the unreadable line: nothing to press in the card, and nothing of it under the button. */
    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun unreadableOnlyCardHasNoActionAndClearsTheButton() {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent { WpisnikTheme { CardScreen(home.copy(posts = emptyList(), unreadable = 2)) } }
        val line = "Nie udało się odczytać 2 zapisanych wpisów"
        rule.onNodeWithText(line).assertIsDisplayed()
        rule.onAllNodesWithTag("outbox-row", useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithTag("outbox-rule", useUnmergedTree = true).assertCountEquals(0)
        val card = rule.onNodeWithTag("outbox-card", useUnmergedTree = true).fetchSemanticsNode()
        for (node in listOf(card) + card.descendants()) {
            assertFalse("${node.config} in the card has a click", SemanticsActions.OnClick in node.config)
        }
        val fab = rule.onNode(hasContentDescription("Nowy wpis") and hasClickAction()).fetchSemanticsNode().boundsInRoot
        fun assertClear(text: String) {
            val nodes = rule.onAllNodesWithText(text).fetchSemanticsNodes()
            for (node in nodes) {
                val shown = node.boundsInRoot
                assertFalse("$text at $shown is under the button $fab", shown.height > 0f && shown.overlaps(fab))
            }
        }
        assertClear(line)
        val list = rule.onNode(hasScrollToIndexAction())
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        rule.waitForIdle()
        assertClear(line)
        val node = rule.onNodeWithText(line)
        val layout = node.textLayout()
        val bottom = node.fetchSemanticsNode().positionInRoot.y + layout.getLineBottom(layout.lineCount - 1)
        assertTrue("the list ends at $bottom px, under the button's top ${fab.top} px", bottom <= fab.top + 0.5f)
    }

    @Test fun emptyQueueKeepsItsOwnDestination() {
        var s by mutableStateOf(home.copy(outbox = refused(), unreadable = 1))
        rule.setContent { WpisnikTheme { CardScreen(s) } }
        rule.onNodeWithTag("outbox-card", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("1 saved post could not be read").assertIsDisplayed()
        s = home
        rule.onNodeWithTag("outbox-card", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithText("On this phone").assertIsDisplayed()
        rule.onNodeWithText("No posts on this phone").assertIsDisplayed()
        rule.onAllNodesWithTag("site-row", useUnmergedTree = true).assertCountEquals(0)
        s = home.copy(unreadable = 1)
        rule.onNodeWithTag("outbox-card", useUnmergedTree = true).assertExists()
        s = home.copy(outbox = refused())
        rule.onNodeWithTag("outbox-card", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("1 saved post could not be read").assertDoesNotExist()
    }

    @Test fun aTapReportsDraftAndEditRowsAndANoneRowHasNoClick() {
        val calls = CardCalls()
        val shown = cardRows(
            item(1, OutboxState.Unfinished, tent, language = "pl"),
            item(2, OutboxState.Waiting(null), valley, language = "en"),
            item(3, OutboxState.Sending, bay, language = "pl"),
            online = true,
        )
        val (sending, waiting, unfinished) = shown
        assertEquals(listOf(RowTap.None, RowTap.Edit, RowTap.OpenDraft), shown.map { it.tap })
        rule.setContent { WpisnikTheme { CardScreen(home.copy(outbox = shown), calls) } }
        rule.onNode(hasText(tent) and hasClickAction()).performClick()
        rule.onNode(hasText(valley) and hasClickAction()).performClick()
        val none = rule.onNode(hasText(bay)).assert(hasNoClickAction()).fetchSemanticsNode()
        assertTrue("the sending row holds no control", none.children.isEmpty())
        assertEquals(sending.text, bay)
        rule.runOnIdle { assertEquals(listOf(unfinished, waiting), calls.taps) }
        assertTrue(calls.actions.isEmpty() && calls.edits.isEmpty() && calls.discards.isEmpty() && calls.other.isEmpty())
    }

    @Test fun theMenusEditReportsTheId() {
        val calls = CardCalls()
        val shown = cardRows(item(1, OutboxState.Unfinished, tent, language = "pl"))
        rule.setContent { WpisnikTheme { CardScreen(home.copy(outbox = shown), calls) } }
        rule.target("More options").performClick()
        rule.target("Edit").performClick()
        rule.runOnIdle { assertEquals(listOf(shown.single().id), calls.edits) }
        rule.onNode(hasText("Edit") and hasClickAction()).assertDoesNotExist()
        assertTrue(calls.taps.isEmpty() && calls.discards.isEmpty() && calls.actions.isEmpty())
    }

    @Test fun discardThenCancelReportsNothing() {
        val calls = CardCalls()
        rule.setContent { WpisnikTheme { CardScreen(home.copy(outbox = refused()), calls) } }
        askDiscard()
        rule.onNode(hasText("Cancel") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.runOnIdle { assertTrue(calls.none()) }
    }

    @Test fun confirmedDiscardReportsTheIdOnce() {
        val calls = CardCalls()
        val shown = refused()
        rule.setContent { WpisnikTheme { CardScreen(home.copy(outbox = shown), calls) } }
        askDiscard()
        val confirm = rule.onNode(hasText("Discard") and hasClickAction() and hasAnyAncestor(isDialog()))
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        rule.runOnIdle {
            confirm() // a second tap before the dialog is gone
            confirm()
        }
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.runOnIdle { assertEquals(listOf(shown.single().id), calls.discards) }
        assertTrue(calls.taps.isEmpty() && calls.edits.isEmpty() && calls.actions.isEmpty())
    }

    @Test fun aPhoneOnlyRowSaysSoAndOffersNoEdit() {
        val shown = cardRows(item(1, OutboxState.Waiting(null), valley, language = "en", attempted = true))
        assertEquals(RowMenu.DiscardOnly, shown.single().menu)
        assertTrue(shown.single().phoneOnlyDiscard)
        rule.setContent { WpisnikTheme { CardScreen(home.copy(outbox = shown)) } }
        rule.target("More options").performClick()
        rule.target("Discard").assertIsDisplayed()
        rule.onNode(hasText("Edit") and hasClickAction()).assertDoesNotExist()
        rule.target("Discard").performClick()
        rule.onNode(hasText(discardTextPhone) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        rule.onNodeWithText(discardText).assertDoesNotExist()
        closeCard()
    }

    @Test fun theActionReportsItsRow() {
        val calls = CardCalls()
        val shown = refused()
        rule.setContent { WpisnikTheme { CardScreen(home.copy(outbox = shown), calls) } }
        assertEquals("at this size the server's words take at most three lines", 3, rule.onNode(hasText(hook), useUnmergedTree = true).textLayout().layoutInput.maxLines)
        rule.target("Retry").performClick()
        rule.runOnIdle { assertEquals(shown, calls.actions) }
        // The part of the button past the inset and the part of the dots above the first line take a press too.
        rule.target("Retry").performTouchInput { click(Offset(width - 4f, height / 2f)) }
        rule.runOnIdle { assertEquals(shown + shown, calls.actions) }
        rule.target("More options").performTouchInput { click(Offset(width / 2f, 9.dp.toPx())) }
        rule.target("Edit").assertIsDisplayed()
        assertTrue(calls.taps.isEmpty() && calls.edits.isEmpty() && calls.discards.isEmpty() && calls.other.isEmpty())
        closeCard()
    }

    /**
     * The question survives a recreation. It stays while its row still offers Discard, and goes, for good, when the row
     * under its id stops offering it (a waiting post that started sending) or leaves the state.
     */
    @Test fun theDialogSurvivesRestorationAndClosesWhenItsRowLeaves() {
        val calls = CardCalls()
        val restoration = StateRestorationTester(rule)
        val waiting = cardRows(item(1, OutboxState.Waiting(null), valley, language = "en"))
        val failedNow = cardRows(failed(1, Attention.Failed, valley, language = "en"))
        val sending = cardRows(item(1, OutboxState.Sending, valley, language = "en"))
        assertEquals(listOf(RowMenu.EditDiscard, RowMenu.EditDiscard, RowMenu.None), listOf(waiting, failedNow, sending).map { it.single().menu })
        var s by mutableStateOf(home.copy(outbox = waiting))
        restoration.setContent { WpisnikTheme { CardScreen(s, calls) } }
        askDiscard()
        restoration.emulateSavedInstanceStateRestore()
        rule.assertNamedDialog(discardTitle)
        // From one state that offers Discard to another: the question stays.
        s = home.copy(outbox = failedNow)
        rule.assertNamedDialog(discardTitle)
        // The same id now sends and offers no Discard: the question goes and does not come back with the menu.
        s = home.copy(outbox = sending)
        rule.onNode(isDialog()).assertDoesNotExist()
        s = home.copy(outbox = waiting)
        rule.onNodeWithTag("outbox-card", useUnmergedTree = true).assertExists()
        rule.onNode(isDialog()).assertDoesNotExist()
        // The row leaves the state: the question goes and does not come back with the row.
        askDiscard()
        s = home
        rule.onNode(isDialog()).assertDoesNotExist()
        s = home.copy(outbox = waiting)
        rule.onNodeWithTag("outbox-card", useUnmergedTree = true).assertExists()
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.runOnIdle { assertTrue(calls.none()) }
    }

    /**
     * Every chip label, the card's label and every button label in the card is laid out whole, drawn inside its own box
     * and between the card's 16 dp insets; every chip lies between the insets and every button inside the card. Row texts
     * (two lines, three above font scale 1.3) and server words are not labels. Positions are where the nodes are laid out,
     * so a row under the fold is checked too.
     */
    private fun assertCardLabelsWhole() {
        val card = rule.onNodeWithTag("outbox-card", useUnmergedTree = true).fetchSemanticsNode()
        val inner = card.box()
        val labels = card.descendants().filter {
            SemanticsActions.GetTextLayoutResult in it.config && it.config.getOrElseNullable(SemanticsProperties.TestTag) { null } != "outbox-row" &&
                it.config[SemanticsProperties.Text].single().text != hook
        }
        assertTrue(labels.isNotEmpty())
        for (node in labels) {
            val text = node.config[SemanticsProperties.Text].single().text
            val layouts = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            val layout = layouts.single()
            assertFalse("$text is cut by its height", layout.didOverflowHeight)
            assertEquals("$text is laid out whole", text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
            val box = node.parent!!.box()
            val origin = node.positionInRoot
            for (line in 0 until layout.lineCount) {
                val left = origin.x + layout.getLineLeft(line)
                val right = origin.x + layout.getLineRight(line)
                val top = origin.y + layout.getLineTop(line)
                val bottom = origin.y + layout.getLineBottom(line)
                assertTrue("$text line $line $left..$right is not inside its box $box", left >= box.left - 0.5f && right <= box.right + 0.5f)
                assertTrue("$text line $line $top..$bottom is not inside its box $box", top >= box.top - 0.5f && bottom <= box.bottom + 0.5f)
                assertTrue("$text line $line $left..$right is not between the insets of $inner", left >= inner.left + dp(16f) - 0.5f && right <= inner.right - dp(16f) + 0.5f)
            }
            // A chip stays between the insets; only a button reaches past them, by its padding.
            val parent = node.parent!!
            if (SemanticsProperties.Role !in parent.config && box.width < inner.width - 1f) {
                assertTrue("$text's chip $box is not between the insets of $inner", box.left >= inner.left + dp(16f) - 0.5f && box.right <= inner.right - dp(16f) + 0.5f)
            }
        }
        for (button in (listOf(card) + card.descendants()).filter { SemanticsActions.OnClick in it.config && SemanticsProperties.Role in it.config }) {
            val shown = button.box()
            assertTrue(
                "${button.config} $shown is not inside the card $inner",
                shown.left >= inner.left - 0.5f && shown.right <= inner.right + 0.5f && shown.top >= inner.top - 0.5f && shown.bottom <= inner.bottom + 0.5f,
            )
        }
    }

    /** Where the node is laid out, whether or not the list shows all of it. */
    private fun SemanticsNode.box() = Rect(positionInRoot, size.toSize())

    /** Polish at twice the font size: the action stands on its own line, at the end, and nothing is cut. */
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun largePolishActionStandsOnItsOwnLine() {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent { WpisnikTheme { CardScreen(home.copy(outbox = fourStates())) } }
        val chip = rule.onNode(hasText("Odmowa logowania"), useUnmergedTree = true).fetchSemanticsNode().parent!!.boundsInRoot
        val button = rule.target("Napraw").assertTarget48().fetchSemanticsNode().boundsInRoot
        assertTrue("Napraw $button stands under its chip $chip", button.top >= chip.bottom - 0.5f)
        val card = bounds("outbox-card")
        val end = card.right - dp(16f)
        val label = rule.onNode(hasText("Napraw") and !hasClickAction(), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals("Napraw ends on the inset", end, label.right, 1f)
        val others = rule.onNodeWithTag("outbox-card", useUnmergedTree = true).fetchSemanticsNode().descendants()
            .filter { SemanticsProperties.Text in it.config && it.config[SemanticsProperties.Text].single().text != "Napraw" }
        for (node in others) {
            val shown = node.boundsInRoot
            assertFalse("${node.config[SemanticsProperties.Text]} at $shown shares the line of Napraw $button", shown.top < button.bottom - dp(8f) && shown.bottom > button.top)
        }
        assertCardLabelsWhole()
        assertTwoTargets("Napraw", dotsName = "Więcej opcji")
        // Above font scale 1.3 a row's text takes up to three lines, as a site row's does.
        for (text in listOf(ferry, bay, valley, tent)) {
            assertEquals(text, 3, rule.onNode(hasText(text), useUnmergedTree = true).textLayout().layoutInput.maxLines)
        }
    }

    /** English at twice the font size: the refused chip takes two lines inside itself, the action stands under it. */
    @Test fun largeEnglishChipWrapsInsideItsChip() {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent { WpisnikTheme { CardScreen(home.copy(outbox = refusedAndWaiting())) } }
        val label = rule.onNode(hasText("The server refused the post"), useUnmergedTree = true)
        assertEquals(2, label.textLayout().lineCount)
        val chip = label.fetchSemanticsNode().parent!!.boundsInRoot
        val button = rule.target("Retry").assertTarget48().fetchSemanticsNode().boundsInRoot
        assertTrue("Retry $button stands under its chip $chip", button.top >= chip.bottom - 0.5f)
        assertCardLabelsWhole()
        assertTwoTargets("Retry")
        // The server's words, the one explanation of a refusal, are whole: up to six lines above font scale 1.3.
        val words = rule.onNode(hasText(hook), useUnmergedTree = true).textLayout()
        assertEquals(6, words.layoutInput.maxLines)
        assertFalse("the server's words overflow", words.hasVisualOverflow)
        assertEquals("the server's words are laid out whole", hook.length, words.getLineEnd(words.lineCount - 1, visibleEnd = true))
    }

    // A row whose call runs (Task 11b3): its action shows a ring in its label's place, keeps its width, takes no press
    // and is spoken as busy; its dots and its tap do nothing.

    @Test fun goldenWorking() = rule.shot("home-outbox-working", atMillis = ringAt) {
        val shown = refused()
        CardScreen(home.copy(outbox = shown, working = setOf(shown.single().id)))
    }

    @Test fun aWorkingRowIsBusyAndTakesNoPress() {
        val calls = CardCalls()
        val shown = refused()
        val row = shown.single()
        var s by mutableStateOf(home.copy(outbox = shown))
        rule.setContent { WpisnikTheme { CardScreen(s, calls) } }
        val action = rule.onNode(hasText("Retry") and hasClickAction())
        val idle = action.fetchSemanticsNode().boundsInRoot
        val busy = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate)
        action.assertIsEnabled().assert(!busy)
        rule.onNodeWithTag("outbox-working", useUnmergedTree = true).assertDoesNotExist()
        s = home.copy(outbox = shown, working = setOf(row.id))
        rule.waitForIdle()
        // The action keeps its place and width and its name; a ring stands in its label's place.
        val working = action.assertIsNotEnabled().assert(busy).fetchSemanticsNode().boundsInRoot
        assertEquals(idle, working)
        val ring = rule.onNodeWithTag("outbox-working", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val label = rule.onNode(hasText("Retry") and !hasClickAction(), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals("the ring is centred on the label", label.center.x, ring.center.x, 1f)
        assertEquals("the ring is centred on the label", label.center.y, ring.center.y, 1f)
        // The row itself is spoken as busy too.
        rule.onNode(hasText(ferry) and hasClickAction()).assertIsNotEnabled().assert(busy)
        // Nothing on the row takes a press: the action, the dots, the row.
        action.performClick()
        rule.target("More options").assertIsNotEnabled().performClick()
        rule.onNode(hasText(ferry) and hasClickAction()).performClick()
        rule.waitForIdle()
        rule.onNode(hasText("Edit") and hasClickAction()).assertDoesNotExist()
        assertTrue(calls.toString(), calls.none())
        // The call returned: everything works again.
        s = home.copy(outbox = shown)
        rule.waitForIdle()
        action.assertIsEnabled().assert(!busy).performClick()
        rule.runOnIdle { assertEquals(listOf(row), calls.actions) }
        rule.onNodeWithTag("outbox-working", useUnmergedTree = true).assertDoesNotExist()
    }

    /** A working row without an action: its dots and its tap do nothing and it is spoken as busy. */
    @Test fun aWorkingRowWithoutAnActionTakesNoPress() {
        val calls = CardCalls()
        val shown = cardRows(item(1, OutboxState.Unfinished, tent, language = "pl"))
        rule.setContent { WpisnikTheme { CardScreen(home.copy(outbox = shown, working = setOf(shown.single().id)), calls) } }
        val busy = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate)
        rule.onNode(hasText(tent) and hasClickAction()).assertIsNotEnabled().assert(busy).performClick()
        rule.target("More options").assertIsNotEnabled().performClick()
        rule.waitForIdle()
        rule.onNode(hasText("Discard") and hasClickAction()).assertDoesNotExist()
        assertTrue(calls.toString(), calls.none())
    }

    /** The author dialog on Home: the shared one with the composer's sentence, keyed by its edit id. */
    @Test fun theAuthorDialogOnHome() {
        val calls = CardCalls()
        var s by mutableStateOf(home.copy(outbox = cardRows(failed(1, Attention.NoAuthor, valley, language = "en"))))
        rule.setContent { WpisnikTheme { CardScreen(s, calls) } }
        rule.onNode(isDialog()).assertDoesNotExist()
        s = s.copy(author = AuthorAsk(7, saving = false, failed = false))
        rule.assertNamedDialog("Author")
        rule.onNode(hasText("Every post is saved under a name. Set yours once.") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        rule.onNodeWithTag("author-name").performTextInput("Ola")
        rule.onNodeWithTag("author-email").performTextInput("ola@example.invalid")
        rule.onNode(hasText("Save") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        rule.runOnIdle { assertEquals(listOf("save 7 Ola ola@example.invalid"), calls.authors) }
        // While saving, Save is off and Cancel still works.
        s = s.copy(author = AuthorAsk(7, saving = true, failed = false))
        rule.onNode(hasText("Save") and hasClickAction() and hasAnyAncestor(isDialog())).assertIsNotEnabled()
        rule.onNode(hasText("Cancel") and hasClickAction() and hasAnyAncestor(isDialog())).assertIsEnabled().performClick()
        rule.runOnIdle { assertEquals(listOf("save 7 Ola ola@example.invalid", "dismiss 7"), calls.authors) }
        // A failed save keeps what was typed.
        s = s.copy(author = AuthorAsk(7, saving = false, failed = true))
        rule.onNodeWithText("Could not save the author. Try again.").assertIsDisplayed()
        assertEquals("Ola", rule.onNodeWithTag("author-name").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        s = s.copy(author = null)
        rule.onNode(isDialog()).assertDoesNotExist()
        closeCard()
    }

    // Undo after Send, and the Sent mark (Task 12b), against look-send.html.

    private val ferryNote = "Prom spóźnił się dwie godziny. Siedzimy na nabrzeżu, jemy czereśnie z papierowej torby i nikt się nigdzie nie spieszy."
    private val undoUntil = 5_000_000_000L

    /** The post just sent, newest in the card and inside its Undo period, under [before] (failed items sort first). */
    private fun justSent(online: Boolean, vararg before: OutboxItem): HomeState {
        val sent = item(9, OutboxState.Waiting(undoUntil), ferryNote, language = "pl")
        val rows = onPhoneRows(before.toList() + sent, online, null, hasMismatch = { _, _ -> false }, elapsedNow = 0L)
        return home.copy(outbox = rows, online = online, undo = UndoOffer(sent.id, undoUntil))
    }

    private val snackbar = hasTestTag("home-snackbar")

    private fun scheduled(offer: Boolean, travel: Boolean = false): HomeState {
        val until = undoUntil.takeIf { offer }
        val post = item(9, OutboxState.Waiting(until), ferryNote, language = "pl")
        val due = queuedAt.plusDays(1).withHour(9).withMinute(0).withSecond(0)
        val ready = post.copy(queued = post.queued!!.copy(dueAt = due, sentAt = due))
        val row = onPhoneRows(listOf(ready), false, null, { _, _ -> false }, 0, queuedAt.toInstant().toEpochMilli()).single()
        val zone = java.time.ZoneId.of(if (travel) "America/New_York" else "Europe/Warsaw")
        return home.copy(outbox = listOf(row.copy(displayZone = zone)), online = false,
            undo = until?.let { UndoOffer(post.id, it, scheduled = true) })
    }

    @Test fun goldenScheduledRow() {
        rule.shot("home-scheduled") { CardScreen(scheduled(offer = true)) }
        assertUndoClear("Scheduled for later", "Undo")
        val row = rule.onNodeWithText("3 Dec around", substring = true).fetchSemanticsNode()
        assertEquals("Scheduled for later", row.config[SemanticsProperties.StateDescription])
        assertCardLabelsWhole()
    }

    @Test fun goldenScheduledAfterTravel() {
        rule.shot("home-scheduled-travel", dark = true) { CardScreen(scheduled(offer = false, travel = true)) }
        rule.onNodeWithText("UTC+01:00", substring = true).assertIsDisplayed()
        assertCardLabelsWhole()
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi", fontScale = 2f)
    fun goldenScheduledLargePolish() {
        var state by mutableStateOf(scheduled(offer = true))
        rule.shot("home-scheduled-pl-large") { CardScreen(state) }
        assertUndoClear("Zaplanowano wysyłkę", "Cofnij")
        assertCardLabelsWhole()

        state = scheduled(offer = false)
        rule.onNodeWithText("3 gru około", substring = true).performSemanticsAction(SemanticsActions.OnClick)
        rule.assertNamedDialog("Edytować wpis?")
        rule.assertDialogTitleWhole("Edytować wpis?")
        rule.captureWindows("home-edit-scheduled-pl-large")
        state = state.copy(outbox = listOf(state.outbox.single().copy(chip = ChipKind.Sending)))
        rule.onNode(isDialog()).assertDoesNotExist()
    }

    @Test fun goldenUndoOnline() {
        rule.shot("home-undo-online", atMillis = ringAt) { CardScreen(justSent(online = true)) }
        assertUndoClear("Sending", "Undo")
    }

    @Test fun goldenUndoOnlineDark() =
        rule.shot("home-undo-online-dark", dark = true, atMillis = ringAt) { CardScreen(justSent(online = true)) }

    @Test fun goldenUndoOffline() {
        rule.shot("home-undo-offline") { CardScreen(justSent(online = false)) }
        assertUndoClear("Will send when you are online", "Undo")
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenUndoLargePolish() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("home-undo-pl-large") { CardScreen(justSent(online = false)) }
        assertUndoClear("Wyśle się po połączeniu z siecią", "Cofnij")
    }

    @Test fun goldenSent() = rule.shot("home-sent") { Screen(sentListing()) }

    private fun photoListing(): HomeState {
        val pending = item(1, OutboxState.Waiting(null), "The ferry came in.", language = "en")
        val pictures = listOf(DraftPhoto("1".repeat(64), "webp"), DraftPhoto("3".repeat(64), "gif"))
        val rows = cardRows(pending.copy(draft = pending.draft.copy(photos = pictures)))
        val image = LocalPhotoRef("photos/sand.webp", "a".repeat(40), "2".repeat(64))
        val listing = listOf(posts[0].copy(thumbnail = image), posts[2], posts[3])
        return home.copy(posts = listing, outbox = rows)
    }

    @Test fun goldenPhotoPreviewsAreOnlyOnLocalRows() {
        rule.shot("home-photos") { CardScreen(photoListing()) }
        rule.onAllNodesWithTag("home-thumbnail", useUnmergedTree = true).assertCountEquals(1)
        val thumb = rule.onAllNodesWithTag("home-thumbnail", useUnmergedTree = true)[0].fetchSemanticsNode().boundsInRoot
        assertTrue(thumb.right <= rule.target("More options").fetchSemanticsNode().boundsInRoot.left)
        val count = rule.onNodeWithText("2 photos", useUnmergedTree = true).assertIsDisplayed()
        val chip = rule.onNodeWithText("Waiting for connection", useUnmergedTree = true).fetchSemanticsNode()
        assertTrue(count.fetchSemanticsNode().boundsInRoot.center.y in chip.boundsInRoot.top..chip.boundsInRoot.bottom)
        rule.onNodeWithTag("post-row").assertDoesNotExist()
    }

    @Test fun aNoteStaysInPlaceWhileItsPhotoLoads() {
        var image = CompletableDeferred<ImageBitmap>()
        val original = timeline.posts.first().copy(title = "Bread", text = "Bread. A new batch.")
        val ref = checkNotNull(original.thumbnail)
        var post by mutableStateOf(original)
        var online by mutableStateOf(false)
        var searching by mutableStateOf(false)
        val downloads = mutableListOf<String>()
        rule.setContent {
            WpisnikTheme {
                Screen(home.copy(posts = listOf(post), searching = searching), preview = { photo, modifier ->
                    HomePostPhoto(post, modifier, online) { download ->
                        if (download) downloads.add(photo.sha256)
                        if (photo.sha256 == ref.sha256) image.await() else null
                    }
                })
            }
        }
        val loading = bounds("post-note")
        rule.runOnIdle { image.complete(ImageBitmap(32, 32)) }
        rule.onNodeWithTag("home-thumbnail", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(loading, bounds("post-note"))
        // A missing file leaves the headline initial in the same slot.
        rule.runOnIdle { post = original.copy(thumbnail = ref.copy(sha256 = "3".repeat(64))) }
        rule.onNodeWithTag("home-thumbnail", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithText("B", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(loading, bounds("post-note"))
        // A local preview is useful immediately. A separate cover still takes priority when connected.
        rule.runOnIdle { post = original.copy(cover = pl.rycerz.wpisnik.core.git.TreeEntry("cover.jpg", "c".repeat(40), 0x81a4)) }
        rule.onNodeWithTag("home-thumbnail", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(downloads.isEmpty())
        rule.runOnIdle { online = true }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500)
        rule.runOnIdle { assertEquals(listOf(ref.sha256), downloads) }
        rule.runOnIdle {
            image = CompletableDeferred()
            searching = true
            online = false
            post = original.copy(text = "Bread. " + "A new batch. ".repeat(9))
        }
        val compact = bounds("post-excerpt")
        rule.runOnIdle { image.complete(ImageBitmap(32, 32)) }
        rule.onNodeWithTag("home-thumbnail", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(compact, bounds("post-excerpt"))
    }

    @Test fun goldenPhotoPreviewsDark() {
        rule.shot("home-photos-dark", dark = true) { CardScreen(photoListing(), phone = false) }
        assertEquals(dp(46f), bounds("home-thumbnail").width, 0.5f)
        rule.onNode(hasContentDescription("4 photos", substring = true)).assertIsDisplayed()
        rule.onAllNodesWithTag("home-thumbnail", useUnmergedTree = true).assertCountEquals(1)
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPhotoPreviewsPolish() {
        rule.shot("home-photos-pl") { CardScreen(photoListing()) }
        rule.onNodeWithText("2 zdjęcia", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun goldenPhotoPreviewsLarge() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("home-photos-pl-large") { CardScreen(photoListing()) }
        rule.onNodeWithTag("outbox-card").assertIsDisplayed()
        val count = rule.onNodeWithText("2 zdjęcia", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        val thumb = rule.onAllNodesWithTag("home-thumbnail", useUnmergedTree = true)[0]
        assertTrue(thumb.fetchSemanticsNode().boundsInRoot.top >= count.fetchSemanticsNode().boundsInRoot.bottom)
    }

    @Test fun photoOnlyDraftHasOneSpokenCountAndOpensForEditing() {
        val local = item(1, OutboxState.Unfinished, "")
        val photo = DraftPhoto("1".repeat(64), "webp")
        val rows = cardRows(local.copy(draft = local.draft.copy(photos = listOf(photo))))
        val calls = CardCalls()
        rule.setContent { WpisnikTheme { CardScreen(home.copy(posts = emptyList(), outbox = rows), calls) } }
        rule.onAllNodesWithText("1 photo", useUnmergedTree = true).assertCountEquals(1)
        rule.onNodeWithText("1 photo").assertIsDisplayed().performClick()
        assertEquals(rows, calls.taps)
    }

    @Test fun goldenSentDark() = rule.shot("home-sent-dark", dark = true) { Screen(sentListing()) }

    @Test fun goldenUnreadable() {
        rule.shot("home-unreadable") { CardScreen(home.copy(unreadable = 2)) }
        rule.onNodeWithTag("outbox-card").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun goldenUncertainPolishLarge() {
        RuntimeEnvironment.setFontScale(2f)
        val rows = cardRows(failed(1, Attention.Uncertain("post.md"), "Mgła nad zatoką", language = "pl"))
        rule.shot("home-uncertain-pl-large") { CardScreen(home.copy(outbox = rows)) }
        rule.target("Wyślij ponownie").performScrollTo().assertTarget48().assertIsDisplayed()
        rule.onNodeWithText("Nie wiadomo, czy wysłano", useUnmergedTree = true).assertExists()
    }

    @Test fun goldenUncertainAndDiscardOnlyMenu() {
        val rows = cardRows(failed(1, Attention.Uncertain("post.md"), "Fog on the bay"))
        val state = home.copy(outbox = rows)
        rule.shot("home-uncertain") { CardScreen(state) }
        rule.target("Send again").assertIsDisplayed()
        rule.target("More options").performSemanticsAction(SemanticsActions.OnClick)
        rule.target("Discard").assertIsDisplayed()
        rule.target("Edit").assertDoesNotExist()
        rule.captureWindows("home-uncertain-menu")
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenMissingServerPhotoPolish() {
        val problem = Attention.Stale("photos/hills-1.webp", null, photo = true, missingFromPost = true)
        val rows = cardRows(failed(1, problem, "Zielone wzgórza nad zatoką", language = "pl"))
        rule.shot("home-photo-missing-pl") { CardScreen(home.copy(outbox = rows)) }
        rule.onNodeWithText("Brak zdjęcia na stronie", useUnmergedTree = true).assertIsDisplayed()
        rule.target("Zapisz zdjęcie").assertTarget48().assertIsDisplayed()
    }

    private fun rescued(polish: Boolean = false): CopyContent {
        val title = if (polish) "Poranny prom" else "The morning ferry"
        val words = if (polish) "Przypływ już minął. Załoga odwiązuje ostatnią linę.\n\n#port"
            else "The tide has turned. The crew are untying the last rope.\n\n#harbour"
        val draft = PostDraft(words, "writing/posts", title,
            if (polish) "Pierwszy rejs po burzy" else "First crossing after the storm")
        val post = SavedPost("1", title, Destination("https://blog.example.org/site.git", "main"),
            "writing/posts/ferry.md", listOf("writing/photos"), draft, null, emptyList(), null,
            savedAt = null, sending = false, waiting = false, token = Any())
        return CopyContent(post, listOf(CopyPhoto("pier.jpg", "", size = 100, include = true),
            CopyPhoto("harbour.jpg", "")), missingBase = false)
    }

    @Test fun goldenRescueConfirmation() {
        val content = rescued()
        var confirming by mutableStateOf(false)
        var stopped = 0
        rule.shot("home-folder-rescue") {
            PostCopyScreen(content.post, content, true, false, null, {}) { confirming = true }
            if (confirming) RescueDialog(RescueQuestion(content), { confirming = false }, {}) { stopped++ }
        }
        val keep = rule.target("Keep a copy")
        keep.performScrollTo().assertTarget48().performClick()
        rule.assertNamedDialog("Stop this update?")
        rule.captureWindows("saved-copy-confirm")
        rule.target("Cancel").performClick()
        assertEquals(0, stopped)
        keep.performClick()
        rule.target("Stop and keep a copy").performScrollTo().assertTarget48().performClick()
        assertEquals(1, stopped)
    }

    @Test @Config(qualifiers = "pl-w320dp-h760dp-xhdpi")
    fun goldenRescuePolish() {
        RuntimeEnvironment.setFontScale(1.3f)
        val content = rescued(polish = true)
        rule.shot("saved-copy-pl-large", dark = true) {
            PostCopyScreen(content.post, content, false, false, null, {}) {}
        }
        rule.target("Zachowaj kopię").performScrollTo().assertIsDisplayed().assertTarget48()
        val site = Site("https://blog.example.net/site.git", "main", workedExample, movedFrom = content.post.destination.address)
        assertEquals("blog.example.net", content.post.addressLines(site).lines().first())
        assertEquals("blog.example.org", content.post.addressLines(site.copy(movedFrom = null)).lines().first())
    }

    @Test fun goldenPairPending() {
        val post = item(1, OutboxState.Sending, "The morning ferry", language = "en", attempted = true)
        val entry = post.copy(queued = post.queued!!.copy(folders = FolderProgress(listOf("writing/photos"), true)))
        val later = item(2, OutboxState.Waiting(null, behindFolder = true), "Last crossing", language = "en")
        val calls = CardCalls()
        rule.shot("home-pair-pending") { CardScreen(home.copy(outbox = cardRows(entry, later, online = true)), calls) }
        rule.target("Read post").assertTarget48().performClick()
        assertEquals(RowAction.Read, calls.actions.single().action)
        rule.onNodeWithText("Waiting for a folder update", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Updating site", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test @Config(qualifiers = "pl-w320dp-h760dp-xhdpi")
    fun goldenPairHoldPolish() {
        RuntimeEnvironment.setFontScale(1.3f)
        val post = failed(1, Attention.PushRefused("Branch protected"), "Poranny prom", language = "pl")
        val entry = post.copy(queued = post.queued!!.copy(attempted = true,
            folders = FolderProgress(listOf("writing", "photos"), true, FolderProblem("photos"))))
        rule.shot("home-pair-hold-pl") { CardScreen(home.copy(outbox = cardRows(entry))) }
        rule.target("Ponów").performScrollTo().assertTarget48().assertIsDisplayed()
    }

    @Test fun goldenMissingServerPhoto() {
        val problem = Attention.Stale("photos/hills-1.webp", null, photo = true, missingFromPost = true)
        val rows = cardRows(failed(1, problem, "Green hills above the bay"))
        rule.shot("home-photo-missing") { CardScreen(home.copy(outbox = rows)) }
        rule.onNodeWithText("Photo missing on site", useUnmergedTree = true).assertIsDisplayed()
        rule.target("Save photo").assertTarget48().assertIsDisplayed()
    }

    /**
     * The snackbar of the offer holds its [message] and [action] whole; the action is a 48 dp target; the snackbar stands
     * on the new-post button, as the stock scaffold places it, so neither it nor its action covers the button's target;
     * and it covers no target of the card.
     */
    private fun assertUndoClear(message: String, action: String) {
        val bar = rule.onNode(snackbar).fetchSemanticsNode().boundsInRoot
        val text = rule.onNode(hasText(message) and hasAnyAncestor(snackbar)).assertIsDisplayed().fetchSemanticsNode()
        val undo = rule.onNode(hasText(action) and hasClickAction() and hasAnyAncestor(snackbar)).assertIsDisplayed().assertTarget48()
            .fetchSemanticsNode()
        val fab = rule.target(RuntimeEnvironment.getApplication().getString(pl.rycerz.wpisnik.R.string.new_post)).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        text.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        val layout = layouts.single()
        // Whole: every character laid out, no line limit, nothing cut by its height or by the box, every line inside it.
        // (Not hasVisualOverflow: for a wrap-content text that also reports the paragraph being narrower than its constraint.)
        assertTrue("$message wraps", layout.layoutInput.softWrap)
        assertEquals("$message has no line limit", Int.MAX_VALUE, layout.layoutInput.maxLines)
        assertEquals("$message is laid out whole", message.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        assertFalse("$message is cut by its height", layout.didOverflowHeight)
        assertEquals("$message is not cut across", text.size.width.toFloat(), text.boundsInRoot.width, 1f)
        assertEquals("$message is not cut down", text.size.height.toFloat(), text.boundsInRoot.height, 1f)
        for (line in 0 until layout.lineCount) {
            val left = text.positionInRoot.x + layout.getLineLeft(line)
            val right = text.positionInRoot.x + layout.getLineRight(line)
            assertTrue("$message line $line spans $left..$right outside ${text.boundsInRoot}",
                left >= text.boundsInRoot.left - 0.5f && right <= text.boundsInRoot.right + 0.5f)
        }
        assertTrue("$message ends before $action", text.boundsInRoot.right <= undo.boundsInRoot.left + 0.5f)
        assertTrue("$action inside the snackbar", undo.boundsInRoot.left >= bar.left && undo.boundsInRoot.right <= bar.right + 0.5f)
        assertFalse("$action ${undo.touchBoundsInRoot} covers the button ${fab.touchBoundsInRoot}",
            undo.touchBoundsInRoot.overlaps(fab.touchBoundsInRoot))
        assertFalse("the snackbar $bar covers the button ${fab.touchBoundsInRoot}", bar.overlaps(fab.touchBoundsInRoot))
        assertTrue("the snackbar clears the docked button", bar.bottom <= fab.boundsInRoot.top)
        val card = rule.onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag("outbox-card"))).fetchSemanticsNodes()
        for (target in card) assertFalse("the snackbar $bar covers ${target.config} ${target.touchBoundsInRoot}", bar.overlaps(target.touchBoundsInRoot))
    }

    /** E.4: a named Undo with a 48 dp target while the offer holds, clear of the new-post button and of the card's last action. */
    @Test fun undoActionIsReachableWhileOffered() {
        val calls = CardCalls()
        // A refused post above the one just sent: its Retry is the card's last action.
        var s by mutableStateOf(justSent(online = true, failed(1, Attention.PushRefused(hook), ferryText, title = ferry)))
        rule.setContent { WpisnikTheme { CardScreen(s, calls) } }
        rule.onNode(hasText("Retry") and hasClickAction()).assertTarget48()
        assertUndoClear("Sending", "Undo")
        val retry = rule.target("Retry").fetchSemanticsNode().touchBoundsInRoot
        assertFalse("the snackbar covers Retry", rule.onNode(snackbar).fetchSemanticsNode().boundsInRoot.overlaps(retry))
        // Offline it says what will happen, for the same offer.
        s = s.copy(online = false)
        rule.onNode(hasText("Will send when you are online") and hasAnyAncestor(snackbar)).assertIsDisplayed()
        rule.onNode(hasText("Undo") and hasClickAction() and hasAnyAncestor(snackbar)).performClick()
        rule.runOnIdle { assertEquals(listOf(checkNotNull(s.undo)), calls.undos) }
    }

    /**
     * X3: the Undo bar is a function of the state, like the composer's message bar. A tap leaves it as it is, so after a
     * refusal that came back before the next frame Undo can be tapped again; while the item works, its action shows that
     * it is busy and takes no tap; and it goes with the offer, at once.
     */
    @Test fun theUndoBarIsDrawnFromTheState() {
        val calls = CardCalls()
        var s by mutableStateOf(justSent(online = false))
        rule.setContent { WpisnikTheme { CardScreen(s, calls) } }
        val offer = checkNotNull(s.undo)
        val action = hasText("Undo") and hasClickAction() and hasAnyAncestor(snackbar)
        rule.onNode(action).performClick()
        rule.runOnIdle { assertEquals(listOf(offer), calls.undos) }
        // The store refused at once: the state holds the same offer and was never drawn working.
        rule.onNode(action).assertIsDisplayed().assertIsEnabled().performClick()
        rule.runOnIdle { assertEquals(listOf(offer, offer), calls.undos) }
        s = s.copy(working = setOf(offer.id))
        rule.onNode(action).assertIsDisplayed().assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate))
        rule.onNode(hasTestTag("home-undo-working"), useUnmergedTree = true).assertIsDisplayed()
        rule.onNode(action).performClick()
        rule.runOnIdle { assertEquals(2, calls.undos.size) }
        s = s.copy(working = emptySet(), undo = null)
        rule.onNode(snackbar).assertDoesNotExist()
        rule.onAllNodes(hasText("Will send when you are online")).assertCountEquals(0)
    }

    /**
     * X5: a short window at twice the font size, where the bar lies over the last row's action (the dots of an unfinished
     * post) at rest. While the bar is shown the list ends its height higher, so after scrolling to the end the dots stand
     * above it and take a touch. The card is the list's last item here: a first refresh still runs, no post is cached.
     */
    @Test @Config(qualifiers = "pl-w360dp-h460dp-xhdpi")
    fun aRowActionCanBeScrolledClearOfTheBar() {
        RuntimeEnvironment.setFontScale(2f)
        val unfinished = item(1, OutboxState.Unfinished, "Mgła.", language = "pl")
        rule.setContent { WpisnikTheme { CardScreen(justSent(online = false, unfinished).copy(posts = emptyList(), refreshing = true)) } }
        val app = RuntimeEnvironment.getApplication()
        val dots = hasContentDescription(app.getString(pl.rycerz.wpisnik.R.string.setup_more_options)) and hasClickAction()
        val bar = rule.onNode(snackbar).fetchSemanticsNode().boundsInRoot
        assertTrue("the list stops above Undo", rule.onNode(hasScrollToIndexAction()).fetchSemanticsNode().boundsInRoot.bottom <= bar.top)
        repeat(3) { rule.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp() } }
        val list = rule.onNode(hasScrollToIndexAction()).fetchSemanticsNode().boundsInRoot
        val card = rule.onNodeWithTag("outbox-card", useUnmergedTree = true).fetchSemanticsNode()
        assertTrue("the end of the list stands above the bar", card.positionInRoot.y + card.size.height <= bar.top + 0.5f)
        val atEnd = rule.onNode(dots).fetchSemanticsNode().touchBoundsInRoot
        assertTrue("the dots $atEnd stand above the bar $bar", atEnd.bottom <= bar.top + 0.5f && atEnd.top >= list.top - 0.5f)
        rule.onNode(dots).performTouchInput { click() }
        rule.onNode(hasText(app.getString(pl.rycerz.wpisnik.R.string.home_discard)) and hasClickAction()).assertIsDisplayed()
        closeCard()
    }

    /** E.4: the Sent mark is read in the row's text, after the Draft chip and before the date; Edit and the text share one stop. */
    @Test fun sentMarkIsReadInTheRowText() {
        val draft = posts[4]
        val marked = setOf(posts[0].path, draft.path)
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = listOf(posts[0], draft, fog), sentPaths = marked)) } }
        val spoken = mapOf(
            posts[0].text to "Bread from the new oven came out flat and still good, Sent, 14 Nov, EN, 3 photos",
            checkNotNull(draft.title) to "A short note written on the night train, $draftText, Site draft, Sent, 12 Nov, EN",
            fogText to "$fogText, 12 Nov, EN",
        )
        for ((text, expected) in spoken) {
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
            val rows = rule.onAllNodesWithTag("site-row", useUnmergedTree = true).fetchSemanticsNodes()
            val row = rows.single { r -> r.descendants().any { it.says(text) } }
            val heard = row.postStops().filter { n ->
                SemanticsProperties.HideFromAccessibility !in n.config &&
                    (SemanticsProperties.Text in n.config || SemanticsProperties.ContentDescription in n.config)
            }
            val one = heard.singleOrNull() ?: error("$text is heard as ${heard.map { it.config }}")
            assertEquals("post-row", one.config[SemanticsProperties.TestTag])
            assertEquals(listOf(expected), one.config[SemanticsProperties.ContentDescription])
            val editable = row.postStops().single { SemanticsActions.OnClick in it.config }
            assertEquals(one.id, editable.id)
            assertEquals("Edit", editable.config[SemanticsActions.OnClick].label)
        }
        // The check: 17 dp at this font scale, before the word, which is drawn and hidden from speech.
        val checks = rule.onAllNodesWithTag("sent-check", useUnmergedTree = true).fetchSemanticsNodes().sortedBy { it.boundsInRoot.top }
        val words = rule.onAllNodes(hasText("Sent"), useUnmergedTree = true).fetchSemanticsNodes().sortedBy { it.boundsInRoot.top }
        assertEquals(2, checks.size)
        assertEquals(2, words.size)
        for ((check, word) in checks.zip(words)) {
            assertEquals(dp(17f), check.size.width.toFloat(), 0.5f)
            assertEquals(dp(17f), check.size.height.toFloat(), 0.5f)
            assertEquals("4 dp between the check and the word", check.boundsInRoot.right + dp(4f), word.boundsInRoot.left, 0.5f)
            assertTrue(generateSequence(word.parent) { it.parent }.any { it.config.isClearingSemantics })
        }
    }

    private fun noMatches() = emptyListing().copy(searching = true, query = "zebra")
    private fun sentListing() = home.copy(sentPaths = setOf(posts[0].path))
    private fun batchWithBanner() = home.copy(problem = HomeProblem.SignInRefused, outbox = batch(HomeProblem.SignInRefused))

    private fun showRefusal(dark: Boolean): ColorScheme {
        lateinit var colors: ColorScheme
        rule.setContent {
            WpisnikTheme(dark = dark, dynamicColor = false) {
                HomeTheme { colors = MaterialTheme.colorScheme }
                CardScreen(home.copy(outbox = refused()))
            }
        }
        return colors
    }

    /** Only the previews in the rows currently laid out by the list can be cut. Always check the controls in full. */
    private fun assertHomeTextsWhole(undo: Boolean = false) {
        val previews = mutableListOf<Preview>()
        fun preview(text: String, lines: Int, tag: String? = null) {
            val node = if (tag == null) hasText(text) else hasText(text) and hasTestTag(tag)
            if (rule.onAllNodes(node, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()) {
                previews += Preview(node, text, lines)
            }
        }
        for (text in listOf(titledText, draftText)) preview(text, 3, "post-excerpt")
        preview(fogRest, 6, "post-note")
        for (text in listOf(tent, ferry, valley, bay, ferryNote)) preview(text, 2, "outbox-row")
        preview(hook, 3)
        // assertUndoClear verifies the actions. Only the scrolling post text can pass behind the snackbar.
        val overlay = if (undo) TextOverlay(hasAnyAncestor(snackbar), hasTestTag("post-row")) else null
        rule.assertTextsWhole(*previews.toTypedArray(), overlay = overlay)
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPlHome() {
        rule.shot("home-pl") { Screen(home) }
        assertHomeTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPlSearchNone() {
        rule.shot("home-search-none-pl") { Screen(noMatches()) }
        assertHomeTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPlOutbox() {
        rule.shot("home-outbox-pl", atMillis = ringAt) { CardScreen(home.copy(outbox = fourStates())) }
        assertHomeTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPlOutboxBatch() {
        rule.shot("home-outbox-batch-pl") { CardScreen(home.copy(outbox = batch())) }
        assertHomeTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPlOutboxBanner() {
        rule.shot("home-outbox-banner-pl") { CardScreen(batchWithBanner()) }
        assertHomeTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPlRefused() {
        rule.shot("home-refused-pl") { CardScreen(home.copy(outbox = refused())) }
        assertHomeTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPlUndoOnline() {
        rule.shot("home-undo-online-pl", atMillis = ringAt) { CardScreen(justSent(online = true)) }
        assertUndoClear("Wysyłanie", "Cofnij")
        assertHomeTextsWhole(undo = true)
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPlUndoOffline() {
        rule.shot("home-undo-offline-pl") { CardScreen(justSent(online = false)) }
        assertUndoClear("Wyśle się po połączeniu z siecią", "Cofnij")
        assertHomeTextsWhole(undo = true)
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPlSent() {
        rule.shot("home-sent-pl") { Screen(sentListing()) }
        assertHomeTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPlOutboxMenu() = menuShot("home-outbox-menu-pl", dark = false, polish = true)

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPlDiscard() = discardShot("home-discard-pl", dark = false, polish = true)

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun rowTextOrderPolish() = checkRowTextOrder(
        listOf(ferry, "Klucz bez prawa zapisu", "Szkic", "EN", "Ten klucz pozwala odczytywać stronę, ale nie pozwala na niej publikować."),
        "Więcej opcji", "Napraw",
    )
}
