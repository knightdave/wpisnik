package pl.rycerz.wpisnik.ui.home

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performClick
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
    private fun Screen(state: HomeState, calls: MutableList<String> = mutableListOf()) {
        HomeScreen(
            state = state,
            onRefresh = { calls += "refresh" },
            onSearch = {},
            onCloseSearch = {},
            onQuery = {},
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
}
