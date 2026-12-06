package pl.rycerz.wpisnik.ui.home

import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.ui.assertTarget48
import pl.rycerz.wpisnik.ui.shot
import pl.rycerz.wpisnik.ui.target
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme
import pl.rycerz.wpisnik.ui.theme.wpisnikColors

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class HomeScreenTest {
    @get:Rule val rule = createComposeRule()
    private fun meta(path: String, title: String, date: String, lang: String, photos: Int, draft: Boolean = false) =
        PostMeta(path, "0".repeat(40), title, title, Instant.parse(date).toEpochMilli(), lang, listOf(lang), photos, draft)
    private val posts = listOf(
        meta("p/1.md", "Bread from the new oven came out flat and still good", "2026-11-14T10:00:00Z", "en", 3),
        meta("p/2.md", "Szarlotka z jabłek sąsiadki opadła, ale znikła w godzinę", "2026-11-13T10:00:00Z", "pl", 4),
        meta("p/3.md", "A short note written on the night train", "2026-11-12T10:00:00Z", "en", 0, draft = true),
        meta("p/4.md", "Ślimaki zjadły sałatę, zostały same łodygi", "2026-11-11T10:00:00Z", "pl", 1),
        meta("p/5.md", "The allotment after winter: seven snails, none in a hurry", "2026-11-07T10:00:00Z", "en", 1),
        meta("p/6.md", "Notes from a slow week in the hills", "2025-02-11T10:00:00Z", "en", 0),
    )
    private val home = HomeState("blog.example.org", posts)
    private val pinned = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43))
    private val offered = pinned.copy(fingerprint = "SHA256:" + "B".repeat(43))

    @Composable
    private fun Screen(state: HomeState, calls: MutableList<String> = mutableListOf(), onQuery: (String) -> Unit = {}) {
        HomeScreen(
            state = state,
            onRefresh = { calls += "refresh" },
            onSearch = {},
            onCloseSearch = {},
            onQuery = onQuery,
            onSettings = { calls += "settings" },
            onFix = { calls += "fix" },
            onNewPost = { calls += "new" },
            today = LocalDate.of(2026, 12, 2),
        )
    }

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

    @Test fun golden() = rule.shot("home") { Screen(home) }
    @Test fun goldenDark() = rule.shot("home-dark", dark = true) { Screen(home) }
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
    @Test fun goldenEmpty() = rule.shot("home-empty") { Screen(home.copy(posts = emptyList())) }
    @Test fun goldenSearch() = rule.shot("home-search") { Screen(home.copy(searching = true, query = "bread", posts = posts.take(1))) }
    @Test fun goldenSearchNone() = rule.shot("home-search-none") { Screen(home.copy(searching = true, query = "zebra", posts = emptyList())) }
    @Test fun goldenKeyChanged() = rule.shot("home-key-changed") {
        Screen(home.copy(problem = HomeProblem.KeyChanged(pinned, offered)))
    }
    @Test fun goldenSignInRefused() = rule.shot("home-sign-in-refused") {
        Screen(home.copy(problem = HomeProblem.SignInRefused))
    }
    @Test fun goldenNotDownloaded() = rule.shot("home-not-downloaded") {
        val missing = PostMeta("p/long-walk.md", "1".repeat(40), "long-walk.md", "", null, null, emptyList(), 0, false, downloaded = false)
        Screen(home.copy(posts = listOf(missing) + posts.take(2)))
    }
    @Test fun goldenPlaceholder() = rule.shot("newpost-placeholder") { NewPostPlaceholder(onClose = {}) }
    @Test fun rowsAndControls() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(home, calls) } }
        rule.onNodeWithText("Draft").assertIsDisplayed()
        rule.onNodeWithText("3 photos").assertIsDisplayed()
        rule.onAllNodesWithText("1 photo").assertCountEquals(2)
        rule.onNodeWithText("11 Feb 2025").assertExists()
        listOf("Search", "Settings", "New post").forEach { rule.target(it).assertTarget48() }
        rule.onNodeWithTag("nav-settings").assertExists()
        rule.target("New post").performClick()
        assertEquals(listOf("new"), calls)
        rule.onNodeWithText("No posts match \"zebra\"").assertDoesNotExist()
    }
    @Test fun problemActionsGoWhereTheySay() {
        val calls = mutableListOf<String>()
        var s by mutableStateOf(home.copy(problem = HomeProblem.SignInRefused))
        rule.setContent { WpisnikTheme { Screen(s, calls) } }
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
        assertEquals(listOf("fix", "settings", "refresh", "refresh"), calls)
    }
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi") fun polishPlurals() {
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = listOf(posts[3], posts[0], posts[1].copy(photos = 5)))) } }
        rule.onNodeWithText("1 zdjęcie").assertExists()
        rule.onNodeWithText("3 zdjęcia").assertExists()
        rule.onNodeWithText("5 zdjęć").assertExists()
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
        assertLargePolishBanner(HomeProblem.KeyUnreadable, "Nie udało się odczytać klucza tego telefonu", "Napraw", "fix")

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
}
