package pl.rycerz.wpisnik.ui.home

import android.view.View
import androidx.compose.ui.semantics.AccessibilityAction
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.text.MultiParagraph
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import org.junit.Assert.assertFalse
import pl.rycerz.wpisnik.ui.parts.textLayout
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
    private fun meta(path: String, title: String, date: String, lang: String, photos: Int, draft: Boolean = false, text: String = title) =
        PostMeta(path, "0".repeat(40), title, text, Instant.parse(date).toEpochMilli(), lang, listOf(lang), photos, draft)
    private val titledText = "The tyre gave up outside a village with one shop and no garage. The shop sold bread, nails and patches."
    private val draftText = "Written between two tunnels, with the window open and the tea going cold."
    private val fogText = "Fog on the pass this morning. We waited an hour with tea from the flask, then the road simply appeared."

    /** A titled post (a title of its own and one line of its text). */
    private val titled = meta("p/7.md", "Three days on the coast road, one flat tyre", "2026-11-13T12:00:00Z", "en", 2, text = titledText)

    /** A note whose title is only its first sentence: the row shows the text. */
    private val fog = meta("p/8.md", "Fog on the pass this morning.", "2026-11-12T12:00:00Z", "en", 0, text = fogText)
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
        Screen(home.copy(posts = listOf(missing) + posts.take(2)))
    }
    @Test fun goldenPlaceholder() = rule.shot("newpost-placeholder") { NewPostPlaceholder(onClose = {}) }
    @Test fun rowsAndControls() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(home, calls) } }
        // The chip's own label, not the hidden copy of it that tests and screen readers see on the chip.
        rule.onNode(hasText("Draft") and SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
            .assertIsDisplayed()
        rule.onNodeWithText("3 photos").assertIsDisplayed()
        rule.onAllNodesWithText("1 photo").assertCountEquals(2)
        // The two added fixture posts push the oldest post below the fold.
        rule.onNode(hasScrollAction()).performScrollToNode(hasText("11 Feb 2025"))
        rule.onNodeWithText("11 Feb 2025").assertIsDisplayed()
        listOf("Search", "Settings", "New post").forEach { rule.target(it).assertTarget48() }
        rule.onNodeWithTag("nav-settings").assertExists()
        rule.target("New post").performClick()
        assertEquals(listOf("new"), calls)
        rule.onNodeWithText("No posts match \u201czebra\u201d").assertDoesNotExist()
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
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = listOf(posts[5], posts[0], posts[2].copy(photos = 5)))) } }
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

    /** Rules stand only between site rows, 16 dp short of both edges: none above the first row, none under the last. */
    @Test fun noRuleTouchesTheEdgeOrStandsAboveTheFirstRow() {
        val few = posts.take(4)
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
            val inset = with(density) { 16.dp.toPx() }
            val hairline = with(density) { 1.dp.toPx() }
            val width = root.boundsInRoot.width
            assertEquals("$name: the whole list is on the page", few.size, rows.size)
            assertEquals("$name: one rule in each gap between two rows", rows.size - 1, rules.size)
            rules.forEachIndexed { i, line ->
                assertEquals("$name rule $i starts 16 dp from the start edge", inset, line.left, 0.5f)
                assertEquals("$name rule $i ends 16 dp from the end edge", width - inset, line.right, 0.5f)
                assertEquals("$name rule $i is a hairline", hairline, line.height, 0.5f)
                assertEquals("$name rule $i stands right under row $i", rows[i].bottom, line.top, 0.5f)
                assertEquals("$name rule $i stands right over row ${i + 1}", rows[i + 1].top, line.bottom, 0.5f)
            }
        }
    }

    /** The new-post button is a 56 dp circle: the corner of its box shows the page, its rim the container. */
    @Test fun newPostButtonIsACircle() {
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
        val container = wpisnikColors(false, null).tertiaryContainer
        // A 16 dp rounded square would cover (5, 5) dp; a 56 dp circle leaves it out and covers (10, 10) dp.
        for ((x, y) in listOf(5f to 5f, 51f to 5f, 5f to 51f, 51f to 51f)) {
            assertFalse("the corner at ($x, $y) dp is the button's colour", near(at(x, y), container))
        }
        for ((x, y) in listOf(10f to 10f, 46f to 10f, 10f to 46f, 46f to 46f, 28f to 3f, 3f to 28f)) {
            assertTrue("($x, $y) dp lies inside the circle: ${at(x, y)}", near(at(x, y), container))
        }
    }

    private fun near(a: Color, b: Color) =
        maxOf(abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue)) <= 4f / 255f

    /** The excerpt of a titled post stands up to font scale 1.3 and is left out above it, and for blank text. */
    @Test fun excerptHidesAboveScaleOnePointThree() {
        var scale by mutableStateOf(1f)
        var s by mutableStateOf(home)
        rule.setContent {
            WpisnikTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, scale)) { Screen(s) }
            }
        }
        rule.onNodeWithText(titledText).assertIsDisplayed()
        rule.onNodeWithText(draftText).assertIsDisplayed()
        rule.onAllNodesWithTag("post-excerpt", useUnmergedTree = true).assertCountEquals(2)
        scale = 1.3f
        rule.onNodeWithText(titledText).assertExists()
        scale = 1.31f
        rule.onNodeWithText(checkNotNull(titled.title)).assertExists()
        rule.onNodeWithText(titledText).assertDoesNotExist()
        rule.onAllNodesWithTag("post-excerpt", useUnmergedTree = true).assertCountEquals(0)
        scale = 1f
        s = home.copy(posts = listOf(titled.copy(text = " \n "), fog))
        rule.onNodeWithText(checkNotNull(titled.title)).assertIsDisplayed()
        rule.onNodeWithText(fogText).assertIsDisplayed()
        rule.onAllNodesWithTag("post-excerpt", useUnmergedTree = true).assertCountEquals(0)
    }

    /** Above font scale 1.3 the excerpt's line goes to the title, so a title of ordinary length is not cut. */
    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun titleTakesTheExcerptsLineAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = listOf(titled))) } }
        val layout = rule.onNode(hasText(checkNotNull(titled.title)), useUnmergedTree = true).textLayout()
        assertEquals(3, layout.lineCount)
        assertFalse(layout.hasVisualOverflow)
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
                style = MaterialTheme.typography.titleLarge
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
        rule.setContent { WpisnikTheme { Screen(home, calls) } }
        val spoken = mapOf(
            posts[0].text to "Bread from the new oven came out flat and still good, 14 Nov, EN, 3 photos",
            checkNotNull(titled.title) to "Three days on the coast road, one flat tyre, 13 Nov, EN, 2 photos",
            fogText to "$fogText, 12 Nov, EN",
            "A short note written on the night train" to "A short note written on the night train, Draft, 12 Nov, EN",
        )
        val rows = rule.onAllNodesWithTag("site-row", useUnmergedTree = true).fetchSemanticsNodes()
        for ((text, expected) in spoken) {
            val row = rows.single { r -> r.descendants().any { n -> SemanticsProperties.Text in n.config && n.config[SemanticsProperties.Text].any { it.text == text } } }
            val heard = row.reachable().filter { n ->
                SemanticsProperties.HideFromAccessibility !in n.config &&
                    (SemanticsProperties.Text in n.config || SemanticsProperties.ContentDescription in n.config)
            }
            val one = heard.singleOrNull() ?: error("$text is heard as ${heard.map { it.config }}")
            assertEquals("post-row", one.config[SemanticsProperties.TestTag])
            assertEquals(listOf(text), one.config[SemanticsProperties.Text].map { it.text })
            assertEquals(listOf(expected), one.config[SemanticsProperties.ContentDescription])
            // Neither the row container nor anything else in the row is a second stop.
            for (other in (listOf(row) + row.reachable()).filter { it.id != one.id && SemanticsProperties.HideFromAccessibility !in it.config }) {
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

    /** A note longer than the row's cut ends in an ellipsis, on the screen and in speech. */
    @Test fun aShortenedNoteSaysSoInTheRowAndInSpeech() {
        val long = "We walked the whole ridge today. " + "The wind came and went, the path kept turning back on itself. ".repeat(4)
        val note = meta("p/9.md", "We walked the whole ridge today.", "2026-11-10T10:00:00Z", "en", 0, text = long)
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = listOf(note))) } }
        val line = long.substring(0, 200).trimEnd() + "\u2026"
        rule.onNodeWithTag("post-row").assertTextEquals(line).assert(hasContentDescription("$line, 10 Nov, EN"))
    }

    @Test fun newPostButtonIsNamedAndLargeEnough() {
        rule.setContent { WpisnikTheme { Screen(home) } }
        rule.onNode(hasContentDescription("New post") and hasClickAction()).assertIsDisplayed().assertTarget48()
    }

    /**
     * At twice the font size in Polish on a narrow phone, every line of every text of each row kind starts and ends inside
     * the row's two 16 dp insets. The three-line limit may end a note in an ellipsis; nothing may be cut across.
     */
    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun rowsAreWholeAcrossAtLargePolishText() {
        RuntimeEnvironment.setFontScale(2f)
        val draft = posts[4]
        rule.setContent { WpisnikTheme { Screen(home.copy(posts = listOf(fog, titled, draft, missing))) } }
        val kinds = listOf(
            listOf(fogText, "12 lis", "EN"),
            listOf(checkNotNull(titled.title), "13 lis", "EN", "2 zdjęcia"),
            listOf(checkNotNull(draft.title), "Szkic", "12 lis", "EN"),
            listOf("long-walk.md", "Nie pobrano"),
        )
        for (texts in kinds) {
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(texts.first()))
            rule.waitForIdle()
            val row = rule.onAllNodesWithTag("site-row", useUnmergedTree = true).fetchSemanticsNodes()
                .single { r -> r.descendants().any { it.says(texts.first()) } }
            val inset = with(row.layoutInfo.density) { 16.dp.toPx() }
            val laid = row.descendants().filter { SemanticsActions.GetTextLayoutResult in it.config }
            for (text in texts) assertTrue("${texts.first()}: \"$text\" is laid out in its row", laid.any { it.says(text) })
            assertTrue("the excerpts are left out at scale 2.0", laid.none { it.says(titledText) || it.says(draftText) })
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
    fun goldenEmptyLandscape() = rule.shot("home-empty-land") { Screen(home.copy(posts = emptyList())) }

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
    private fun SemanticsNode.reachable(): List<SemanticsNode> =
        children.flatMap { listOf(it) + if (it.config.isClearingSemantics) emptyList() else it.reachable() }
}
